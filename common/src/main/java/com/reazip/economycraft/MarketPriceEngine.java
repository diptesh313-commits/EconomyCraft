package com.reazip.economycraft;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParseException;
import com.mojang.logging.LogUtils;
import org.slf4j.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * Tracks successful server-shop purchases and sales and calculates independent,
 * per-price-entry buy and sell multipliers from a rolling transaction window.
 *
 * <p>The caller is responsible for recording only completed transactions and
 * for passing {@link PriceRegistry.PriceEntry#key()} as the entry key. Using the
 * price-entry key (rather than only the item identifier) keeps custom variants
 * separate.</p>
 */
public final class MarketPriceEngine {
    private static final Logger LOGGER = LogUtils.getLogger();
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String FILE_NAME = "market_transactions.json";
    private static final long MIN_REFRESH_INTERVAL_MS = TimeUnit.SECONDS.toMillis(1);

    private final Path file;
    private final Deque<Transaction> history = new ArrayDeque<>();
    private final Map<String, Double> buyMultipliers = new HashMap<>();
    private final Map<String, Double> sellMultipliers = new HashMap<>();

    private long lastRefreshMs;
    private boolean dirty;

    public MarketPriceEngine(Path dataDir) {
        this.file = dataDir.resolve(FILE_NAME);
        load();
    }

    /** Records a completed purchase from the server shop. */
    public synchronized void recordBuy(String entryKey, long quantity) {
        record(entryKey, Side.BUY, quantity);
    }

    /** Records a completed sale to the server shop. */
    public synchronized void recordSell(String entryKey, long quantity) {
        record(entryKey, Side.SELL, quantity);
    }

    private void record(String entryKey, Side side, long quantity) {
        if (entryKey == null || entryKey.isBlank() || quantity <= 0) return;

        EconomyConfig.MarketPricing config = EconomyConfig.get().marketPricing;
        if (!config.enabled) return;
        if (side == Side.BUY && !config.buyEnabled) return;
        if (side == Side.SELL && !config.sellEnabled) return;

        long now = System.currentTimeMillis();
        history.addLast(new Transaction(entryKey, side, quantity, now));
        pruneHistory(now, config.historyMinutes);
        dirty = true;
    }

    /**
     * Recalculates multipliers when the configured interval has elapsed.
     * Call periodically from the server thread.
     */
    public synchronized void maybeRefresh() {
        EconomyConfig.MarketPricing config = EconomyConfig.get().marketPricing;
        if (!config.enabled) return;

        long now = System.currentTimeMillis();
        long interval = TimeUnit.MINUTES.toMillis(Math.max(1, config.updateMinutes));
        if (lastRefreshMs != 0L && now - lastRefreshMs < Math.max(MIN_REFRESH_INTERVAL_MS, interval)) return;
        refresh(now, config);
    }

    /** Forces a market multiplier refresh, regardless of the configured interval. */
    public synchronized void refresh() {
        EconomyConfig.MarketPricing config = EconomyConfig.get().marketPricing;
        if (!config.enabled) return;
        refresh(System.currentTimeMillis(), config);
    }

    private void refresh(long now, EconomyConfig.MarketPricing config) {
        pruneHistory(now, config.historyMinutes);

        Map<String, Long> buyVolumes = new HashMap<>();
        Map<String, Long> sellVolumes = new HashMap<>();
        for (Transaction transaction : history) {
            Map<String, Long> target = transaction.side == Side.BUY ? buyVolumes : sellVolumes;
            target.merge(transaction.entryKey, transaction.quantity, MarketPriceEngine::saturatedAdd);
        }

        Set<String> keys = new HashSet<>();
        keys.addAll(buyVolumes.keySet());
        keys.addAll(sellVolumes.keySet());
        keys.addAll(buyMultipliers.keySet());
        keys.addAll(sellMultipliers.keySet());

        double targetBuy = Math.max(1.0, config.targetBuyVolumePerHour)
                * Math.max(1, config.historyMinutes) / 60.0;
        double targetSell = Math.max(1.0, config.targetSellVolumePerHour)
                * Math.max(1, config.historyMinutes) / 60.0;

        for (String key : keys) {
            long bought = buyVolumes.getOrDefault(key, 0L);
            long sold = sellVolumes.getOrDefault(key, 0L);

            if (config.buyEnabled) {
                double current = buyMultipliers.getOrDefault(key, 1.0);
                double desired = bought > 0
                        ? pressureMultiplier(bought / targetBuy, false)
                        : recoverTowardOne(current, config.recoveryPerUpdate);
                buyMultipliers.put(key, stepToward(current, desired, config.maxChangePerUpdate,
                        config.minMultiplier, config.maxMultiplier));
            } else {
                buyMultipliers.put(key, 1.0);
            }

            if (config.sellEnabled) {
                double current = sellMultipliers.getOrDefault(key, 1.0);
                double desired = sold > 0
                        ? pressureMultiplier(sold / targetSell, true)
                        : recoverTowardOne(current, config.recoveryPerUpdate);
                sellMultipliers.put(key, stepToward(current, desired, config.maxChangePerUpdate,
                        config.minMultiplier, config.maxMultiplier));
            } else {
                sellMultipliers.put(key, 1.0);
            }
        }

        lastRefreshMs = now;
        dirty = true;
    }

    /*
     * A quarter-strength response prevents volume spikes from causing abrupt
     * price targets. High purchase volume raises buy prices; high sale volume
     * lowers sell payouts. The update itself is separately rate-limited.
     */
    private static double pressureMultiplier(double volumeRatio, boolean inverse) {
        double ratio = Math.clamp(volumeRatio, 0.0, 100.0);
        double demandFactor = Math.max(0.05, 1.0 + (ratio - 1.0) * 0.25);
        return inverse ? 1.0 / demandFactor : demandFactor;
    }

    private static double recoverTowardOne(double current, double recovery) {
        double amount = Math.clamp(recovery, 0.0, 1.0);
        return current + (1.0 - current) * amount;
    }

    private static double stepToward(double current, double desired, double maxChange,
                                     double minimum, double maximum) {
        double low = Math.max(0.01, Math.min(minimum, maximum));
        double high = Math.max(low, Math.max(minimum, maximum));
        double safeCurrent = Math.clamp(current, low, high);
        double safeDesired = Math.clamp(desired, low, high);
        double allowedChange = safeCurrent * Math.clamp(maxChange, 0.0, 1.0);
        double delta = Math.clamp(safeDesired - safeCurrent, -allowedChange, allowedChange);
        return Math.clamp(safeCurrent + delta, low, high);
    }

    private void pruneHistory(long now, int historyMinutes) {
        long cutoff = now - TimeUnit.MINUTES.toMillis(Math.max(1, historyMinutes));
        while (!history.isEmpty() && history.peekFirst().timestampMs < cutoff) {
            history.removeFirst();
            dirty = true;
        }
    }

    public synchronized double getBuyMultiplier(String entryKey) {
        if (!EconomyConfig.get().marketPricing.enabled || !EconomyConfig.get().marketPricing.buyEnabled) return 1.0;
        return buyMultipliers.getOrDefault(entryKey, 1.0);
    }

    public synchronized double getSellMultiplier(String entryKey) {
        if (!EconomyConfig.get().marketPricing.enabled || !EconomyConfig.get().marketPricing.sellEnabled) return 1.0;
        return sellMultipliers.getOrDefault(entryKey, 1.0);
    }

    public long applyBuyMultiplier(String entryKey, long basePrice) {
        return applyMultiplier(basePrice, getBuyMultiplier(entryKey));
    }

    public long applySellMultiplier(String entryKey, long basePrice) {
        return applyMultiplier(basePrice, getSellMultiplier(entryKey));
    }

    private static long applyMultiplier(long basePrice, double multiplier) {
        if (basePrice <= 0) return basePrice;
        double value = basePrice * multiplier;
        if (!Double.isFinite(value) || value >= EconomyManager.ABSOLUTE_MAX_BALANCE) {
            return EconomyManager.ABSOLUTE_MAX_BALANCE;
        }
        return Math.clamp(Math.round(value), 1L, EconomyManager.ABSOLUTE_MAX_BALANCE);
    }

    /** Enforces the configured minimum gap between effective buy and sell prices. */
        public long enforceMinimumSpread(long effectiveBuyPrice, long effectiveSellPrice) {
        EconomyConfig.MarketPricing config = EconomyConfig.get().marketPricing;

        if (!config.enabled || effectiveBuyPrice <= 0 || effectiveSellPrice <= 0) {
            return effectiveSellPrice;
        }

        double spread = Math.clamp(config.minimumSpread, 0.0, 1.0);
        long maximumSell = Math.max(
                0L,
                (long) Math.floor(effectiveBuyPrice * (1.0 - spread))
        );

        return Math.min(effectiveSellPrice, maximumSell);
        }

    /** Persists transaction history and calculated multipliers when state changed. */
    public synchronized void flush() {
        if (!dirty) return;
        try {
            Path parent = file.getParent();
            if (parent != null) Files.createDirectories(parent);

            PersistedState state = new PersistedState();
            state.transactions = new ArrayList<>(history);
            state.buyMultipliers = new HashMap<>(buyMultipliers);
            state.sellMultipliers = new HashMap<>(sellMultipliers);
            state.lastRefreshMs = lastRefreshMs;

            Path temporary = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(temporary, GSON.toJson(state), StandardCharsets.UTF_8);
            try {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (IOException atomicMoveNotSupported) {
                Files.move(temporary, file, StandardCopyOption.REPLACE_EXISTING);
            }
            dirty = false;
        } catch (IOException ex) {
            LOGGER.error("[EconomyCraft] Failed to save market pricing data to {}", file, ex);
        }
    }

    private void load() {
        if (Files.notExists(file)) return;
        try {
            String json = Files.readString(file, StandardCharsets.UTF_8);
            PersistedState state = GSON.fromJson(json, PersistedState.class);
            if (state == null) return;

            if (state.transactions != null) {
                long cutoff = System.currentTimeMillis() - TimeUnit.MINUTES.toMillis(
                        Math.max(1, EconomyConfig.get().marketPricing.historyMinutes));
                for (Transaction transaction : state.transactions) {
                    if (transaction == null || transaction.entryKey == null || transaction.side == null
                            || transaction.quantity <= 0 || transaction.timestampMs < cutoff) continue;
                    history.addLast(transaction);
                }
            }
            if (state.buyMultipliers != null) {
                state.buyMultipliers.forEach((key, value) -> putLoadedMultiplier(buyMultipliers, key, value));
            }
            if (state.sellMultipliers != null) {
                state.sellMultipliers.forEach((key, value) -> putLoadedMultiplier(sellMultipliers, key, value));
            }
            lastRefreshMs = Math.max(0L, state.lastRefreshMs);
        } catch (IOException | JsonParseException ex) {
            LOGGER.error("[EconomyCraft] Failed to load market pricing data from {}", file, ex);
        }
    }

    private static void putLoadedMultiplier(Map<String, Double> target, String key, Double value) {
        if (key == null || key.isBlank() || value == null || !Double.isFinite(value) || value <= 0.0) return;
        target.put(key, Math.clamp(value, 0.01, 100.0));
    }

    private static long saturatedAdd(long a, long b) {
        if (Long.MAX_VALUE - a < b) return Long.MAX_VALUE;
        return a + b;
    }

    private enum Side { BUY, SELL }

    private static final class Transaction {
        private String entryKey;
        private Side side;
        private long quantity;
        private long timestampMs;

        private Transaction(String entryKey, Side side, long quantity, long timestampMs) {
            this.entryKey = entryKey;
            this.side = side;
            this.quantity = quantity;
            this.timestampMs = timestampMs;
        }
    }

    private static final class PersistedState {
        private List<Transaction> transactions = new ArrayList<>();
        private Map<String, Double> buyMultipliers = new HashMap<>();
        private Map<String, Double> sellMultipliers = new HashMap<>();
        private long lastRefreshMs;
    }
}
