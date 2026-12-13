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
import java.util.Set;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Hard SLA §7 benchmark & regression test: rapid bursts of market trade updates must perform
 * O(1) dirty marking without blocking callers and coalesce into &ge;250ms debounced async rebuilds.
 */
class MarketWorthDebounceBenchmarkTest {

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
            try (InputStream in = MarketWorthDebounceBenchmarkTest.class.getClassLoader().getResourceAsStream(rel)) {
                assertNotNull(in, "Missing resource: " + rel);
                Files.copy(in, dst);
            }
        }
    }

    @Test
    void fiveHundredRapidDirtyMarksCoalesceIntoSingleDebouncedAsyncRebuild(@TempDir Path dir) throws Exception {
        copyResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());

        try (ShopDatabase db = new ShopDatabase(dir);
             MarketService market = new MarketService(dir, db, cfg, () -> null, () -> progression, null, null)) {

            WorthSnapshotBuilder builder = market.worthBuilder();
            assertTrue(builder.debounceMs() >= 250L, "Default debounce window must be >= 250ms");
            builder.setForceAsyncDebounce(true);
            long baseRebuilds = builder.rebuildCount();

            long startNanos = System.nanoTime();
            for (int i = 0; i < 500; i++) {
                builder.scheduleWorthRebuild(Set.of("mineral_diamond", "bulk_cobble"));
            }
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNanos);

            assertEquals(500L, builder.dirtyMarkCount());
            assertTrue(elapsedMs < 200L, "500 O(1) dirty marks must stay non-blocking (<200ms), was " + elapsedMs + "ms");
            assertEquals(baseRebuilds, builder.rebuildCount(),
                    "Rebuild must NOT have fired synchronously before the 250ms debounce window");

            // Wait for the debounced async rebuild to complete
            long deadline = System.currentTimeMillis() + 2_000L;
            while (builder.rebuildCount() <= baseRebuilds && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }

            long deltaRebuilds = builder.rebuildCount() - baseRebuilds;
            assertTrue(deltaRebuilds >= 1 && deltaRebuilds <= 2,
                    "500 burst marks must coalesce into 1..2 debounced rebuilds, actual=" + deltaRebuilds);
            assertEquals(0, builder.pendingPoolCount(), "Pending pool set must be drained after rebuild");
        }
    }
}
