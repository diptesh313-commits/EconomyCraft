package com.reazip.economycraft;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketPriceEngineTest {
    private static final String ENTRY_KEY = "minecraft:stone";
    private static final double DELTA = 1.0e-9;

    @TempDir
    Path tempDir;

    private Field configInstanceField;
    private EconomyConfig originalConfig;
    private EconomyConfig testConfig;

    @BeforeEach
    void installTestConfig() throws ReflectiveOperationException {
        configInstanceField = EconomyConfig.class.getDeclaredField("INSTANCE");
        configInstanceField.setAccessible(true);
        originalConfig = (EconomyConfig) configInstanceField.get(null);

        testConfig = new EconomyConfig();
        EconomyConfig.MarketPricing market = testConfig.marketPricing;
        market.enabled = true;
        market.buyEnabled = true;
        market.sellEnabled = true;
        market.historyMinutes = 60;
        market.updateMinutes = 5;
        market.targetBuyVolumePerHour = 64;
        market.targetSellVolumePerHour = 64;
        market.minMultiplier = 0.5;
        market.maxMultiplier = 3.0;
        market.maxChangePerUpdate = 0.05;
        market.recoveryPerUpdate = 0.02;
        market.minimumSpread = 0.10;

        configInstanceField.set(null, testConfig);
    }

    @AfterEach
    void restoreConfig() throws IllegalAccessException {
        if (configInstanceField != null) {
            configInstanceField.set(null, originalConfig);
        }
    }

    @Test
    void buyAndSellMultipliersMoveIndependently() {
        MarketPriceEngine engine = new MarketPriceEngine(tempDir);

        engine.recordBuy(ENTRY_KEY, 128);
        engine.refresh();

        assertEquals(1.05, engine.getBuyMultiplier(ENTRY_KEY), DELTA);
        assertEquals(1.0, engine.getSellMultiplier(ENTRY_KEY), DELTA);

        engine.recordSell(ENTRY_KEY, 128);
        engine.refresh();

        assertTrue(engine.getBuyMultiplier(ENTRY_KEY) > 1.05);
        assertTrue(engine.getSellMultiplier(ENTRY_KEY) < 1.0);
    }

    @Test
    void disabledBuySideDoesNotRecordOrChangeBuyMultiplier() {
        testConfig.marketPricing.buyEnabled = false;
        MarketPriceEngine engine = new MarketPriceEngine(tempDir);

        engine.recordBuy(ENTRY_KEY, 128);
        engine.recordSell(ENTRY_KEY, 128);
        engine.refresh();

        assertEquals(1.0, engine.getBuyMultiplier(ENTRY_KEY), DELTA);
        assertTrue(engine.getSellMultiplier(ENTRY_KEY) < 1.0);
    }

    @Test
    void multiplierChangeIsLimitedPerRefresh() {
        MarketPriceEngine engine = new MarketPriceEngine(tempDir);

        engine.recordBuy(ENTRY_KEY, 128);
        engine.refresh();

        assertEquals(1.05, engine.getBuyMultiplier(ENTRY_KEY), DELTA);
    }

    @Test
    void minimumSpreadLimitsSellPriceAndDisabledModeLeavesItAlone() {
        MarketPriceEngine engine = new MarketPriceEngine(tempDir);

        assertEquals(90L, engine.enforceMinimumSpread(100L, 100L));

        testConfig.marketPricing.enabled = false;
        assertEquals(95L, engine.enforceMinimumSpread(100L, 95L));
        assertEquals(1.0, engine.getBuyMultiplier(ENTRY_KEY), DELTA);
        assertEquals(1.0, engine.getSellMultiplier(ENTRY_KEY), DELTA);
    }

    @Test
    void transactionsOutsideRollingHistoryWindowAreIgnored() throws Exception {
        long oldTimestamp = System.currentTimeMillis() - 2 * 60 * 60 * 1000L;
        String state = """
                {
                  "transactions": [
                    {
                      "entryKey": "minecraft:stone",
                      "side": "BUY",
                      "quantity": 128,
                      "timestampMs": %d
                    }
                  ],
                  "buyMultipliers": {},
                  "sellMultipliers": {},
                  "lastRefreshMs": 0
                }
                """.formatted(oldTimestamp);
        Files.writeString(tempDir.resolve("market_transactions.json"), state, StandardCharsets.UTF_8);

        MarketPriceEngine engine = new MarketPriceEngine(tempDir);
        engine.refresh();

        assertEquals(1.0, engine.getBuyMultiplier(ENTRY_KEY), DELTA);
    }

    @Test
    void refreshIntervalAndRecoveryBehaveAsConfigured() throws Exception {
        long recentRefresh = System.currentTimeMillis();
        String state = """
                {
                  "transactions": [],
                  "buyMultipliers": {"minecraft:stone": 1.25},
                  "sellMultipliers": {},
                  "lastRefreshMs": %d
                }
                """.formatted(recentRefresh);
        Files.writeString(tempDir.resolve("market_transactions.json"), state, StandardCharsets.UTF_8);

        MarketPriceEngine engine = new MarketPriceEngine(tempDir);

        engine.maybeRefresh();
        assertEquals(1.25, engine.getBuyMultiplier(ENTRY_KEY), DELTA,
                "maybeRefresh must respect the configured five-minute interval");

        engine.refresh();
        assertEquals(1.245, engine.getBuyMultiplier(ENTRY_KEY), DELTA,
                "a forced refresh with no recent volume should recover toward 1.0");
    }

    @Test
    void multipliersSurvivePersistenceAndReload() {
        MarketPriceEngine engine = new MarketPriceEngine(tempDir);
        engine.recordBuy(ENTRY_KEY, 128);
        engine.recordSell(ENTRY_KEY, 128);
        engine.refresh();
        engine.flush();

        MarketPriceEngine reloaded = new MarketPriceEngine(tempDir);

        assertEquals(engine.getBuyMultiplier(ENTRY_KEY), reloaded.getBuyMultiplier(ENTRY_KEY), DELTA);
        assertEquals(engine.getSellMultiplier(ENTRY_KEY), reloaded.getSellMultiplier(ENTRY_KEY), DELTA);
    }
}
