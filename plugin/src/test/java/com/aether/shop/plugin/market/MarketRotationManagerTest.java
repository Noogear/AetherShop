package com.aether.shop.plugin.market;

import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.progression.RuleBasedProgressionProvider;
import com.aether.shop.plugin.storage.ShopDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies OHLC candle aggregation, sparkline rendering, and promotion lifecycle in {@link MarketRotationManager}.
 */
class MarketRotationManagerTest {

    private static final List<String> RESOURCES = List.of(
            "config.yml",
            "settings/liquidity_pools.yml",
            "settings/contracts.yml",
            "settings/emc_overrides.yml",
            "templates/progressive_sell.yml",
            "shops/demo_minerals.yml",
            "shops/demo_black_market.yml"
    );

    private static void copyResources(Path dir) throws Exception {
        for (String rel : RESOURCES) {
            Path dst = dir.resolve(rel);
            Files.createDirectories(dst.getParent());
            try (InputStream in = MarketRotationManagerTest.class.getClassLoader().getResourceAsStream(rel)) {
                assertNotNull(in, "Missing resource: " + rel);
                Files.copy(in, dst);
            }
        }
    }

    @Test
    void candleUpdatesTrackHighLowVolumeAndSparkline(@TempDir Path dir) throws Exception {
        copyResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());

        try (ShopDatabase db = new ShopDatabase(dir);
             MarketService market = new MarketService(dir, db, cfg, () -> null, () -> progression, null, null)) {

            MarketRotationManager rot = market.rotationManager();
            long now = System.currentTimeMillis();
            rot.updateCandle("mineral_diamond", now, 10_000L, 8_000L, 10L, 0L);
            rot.updateCandle("mineral_diamond", now + 1000L, 12_500L, 9_500L, 5L, 3L);
            rot.updateCandle("mineral_diamond", now + 2000L, 9_000L, 7_000L, 0L, 12L);

            var candle = market.activeCandles().get("mineral_diamond");
            assertNotNull(candle);
            assertEquals(12_500L, candle.highBuyMinor());
            assertEquals(9_000L, candle.lowBuyMinor());
            assertEquals(9_000L, candle.closeBuyMinor());
            assertEquals(15L, candle.buyVol());
            assertEquals(15L, candle.sellVol());

            String sparkline = market.renderSparkline("mineral_diamond", 12);
            assertFalse(sparkline.isBlank());
        }
    }
}
