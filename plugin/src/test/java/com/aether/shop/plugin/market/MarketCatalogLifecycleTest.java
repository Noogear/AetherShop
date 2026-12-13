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
 * Verifies pool snapshot integrity, promotion anti-arbitrage enforcement, and epoch progression
 * in {@link MarketCatalogLifecycle} &amp; {@link MarketService}.
 */
class MarketCatalogLifecycleTest {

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
            try (InputStream in = MarketCatalogLifecycleTest.class.getClassLoader().getResourceAsStream(rel)) {
                assertNotNull(in, "Missing resource: " + rel);
                Files.copy(in, dst);
            }
        }
    }

    @Test
    void poolSnapshotsAndPromotionsAdvanceMarketEpoch(@TempDir Path dir) throws Exception {
        copyResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());

        try (ShopDatabase db = new ShopDatabase(dir);
             MarketService market = new MarketService(dir, db, cfg, () -> null, () -> progression, null, null)) {

            assertTrue(market.poolSnapshot("missing_pool").isEmpty());
            var before = market.poolSnapshot("mineral_diamond").orElseThrow();
            assertTrue(before.unitBuyMinor() >= before.unitSellMinor());
            long epochBefore = market.marketEpoch();

            assertTrue(market.setPoolPromotion("mineral_diamond", 0.25, 30_000L, "FlashSale"));
            assertTrue(market.marketEpoch() > epochBefore);
            var duringPromo = market.poolSnapshot("mineral_diamond").orElseThrow();
            assertTrue(duringPromo.unitBuyMinor() < before.unitBuyMinor());
            assertTrue(duringPromo.unitSellMinor() < duringPromo.unitBuyMinor());

            market.clearPoolPromotion("mineral_diamond");
            var afterClear = market.poolSnapshot("mineral_diamond").orElseThrow();
            assertEquals(before.unitBuyMinor(), afterClear.unitBuyMinor());
        }
    }
}
