package com.aether.shop.plugin.market;

import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.CommittedLine;
import com.aether.economy.pricing.PricingEngineSPI.TradeCommit;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.shop.api.event.MarketPriceChangeEvent;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.progression.RuleBasedProgressionProvider;
import com.aether.shop.plugin.storage.ShopDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * P0-20 regression test: verifies {@link MarketPriceChangeEvent} is fired asynchronously
 * with accurate old/new buy/sell prices, stock, and monotonically rising epoch on dynamic pool trades.
 */
class MarketPriceChangeEventFireTest {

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
            try (InputStream in = MarketPriceChangeEventFireTest.class.getClassLoader().getResourceAsStream(rel)) {
                assertNotNull(in, "Missing resource: " + rel);
                Files.copy(in, dst);
            }
        }
    }

    @Test
    void commitTradeFiresAsyncMarketPriceChangeEventWithAccuratePricesAndEpoch(@TempDir Path dir) throws Exception {
        copyResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());

        try (ShopDatabase db = new ShopDatabase(dir);
             MarketService market = new MarketService(dir, db, cfg, () -> null, () -> progression, null, null)) {

            CopyOnWriteArrayList<MarketPriceChangeEvent> events = new CopyOnWriteArrayList<>();
            market.setPriceChangeObserver(events::add);

            var pool = market.pool("mineral_diamond");
            assertNotNull(pool);
            long beforeEpoch = market.marketEpoch();
            long beforeBuy = pool.unitBuyMinor(1.0, 2, System.currentTimeMillis());

            // Commit a large BUY on mineral_diamond -> stock falls, buy price rises -> event fires
            market.commitTrade(new TradeCommit(
                    UUID.randomUUID(), TradeSide.BUY, TxChannel.MANUAL_GUI, UUID.randomUUID(),
                    List.of(new CommittedLine("demo_minerals:diamond", 128, 0L, 0L, null, 0L))
            ));

            assertEquals(1, events.size(), "Expected exactly 1 MarketPriceChangeEvent");
            MarketPriceChangeEvent evt = events.getFirst();
            assertTrue(evt.isAsynchronous(), "MarketPriceChangeEvent must always be asynchronous");
            assertEquals("mineral_diamond", evt.poolId());
            assertEquals(beforeBuy, evt.oldBuyMinor());
            assertTrue(evt.newBuyMinor() > evt.oldBuyMinor(), "Buying must push buy price upward");
            assertTrue(evt.epoch() > beforeEpoch, "Market epoch must advance on price change");

            // Commit a SELL on mineral_diamond -> stock rises, price falls -> second event fires
            market.commitTrade(new TradeCommit(
                    UUID.randomUUID(), TradeSide.SELL, TxChannel.MANUAL_GUI, UUID.randomUUID(),
                    List.of(new CommittedLine("demo_minerals:diamond", 256, 0L, 0L, null, 0L))
            ));

            assertEquals(2, events.size());
            MarketPriceChangeEvent sellEvt = events.get(1);
            assertTrue(sellEvt.newBuyMinor() < sellEvt.oldBuyMinor(), "Selling must push buy price downward");
            assertTrue(sellEvt.epoch() > evt.epoch());
        }
    }

    @Test
    void unknownPoolCommitDoesNotFireSpuriousEvent(@TempDir Path dir) throws Exception {
        copyResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());

        try (ShopDatabase db = new ShopDatabase(dir);
             MarketService market = new MarketService(dir, db, cfg, () -> null, () -> progression, null, null)) {

            CopyOnWriteArrayList<MarketPriceChangeEvent> events = new CopyOnWriteArrayList<>();
            market.setPriceChangeObserver(events::add);

            market.commitTrade(new TradeCommit(
                    UUID.randomUUID(), TradeSide.BUY, TxChannel.MANUAL_GUI, UUID.randomUUID(),
                    List.of(new CommittedLine("nonexistent_pool", 10, 0L, 0L, null, 0L))
            ));

            assertTrue(events.isEmpty(), "Unknown pool commit must not fire MarketPriceChangeEvent");
        }
    }
}
