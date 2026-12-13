package com.aether.shop.plugin.emc;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies atomic YAML overrides with colon/dot keys and Windows-safe async virtual-thread draining
 * in {@link EmcOverridesStore}.
 */
class EmcOverridesStoreTest {

    @Test
    void atomicUpdatePreservesColonKeysAndAsyncWritesDrainCleanly(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("settings/emc_overrides.yml");

        EmcOverridesStore.update(file, yaml -> {
            yaml.set(EmcOverridesStore.path("overrides", "minecraft:diamond", "buy"), 123.45);
            yaml.set(EmcOverridesStore.path("overrides", "ce:custom.gem", "sell"), 67.89);
        });

        var loaded = EmcOverridesStore.read(file);
        assertEquals(123.45, loaded.getDouble(EmcOverridesStore.path("overrides", "minecraft:diamond", "buy")), 1e-9);
        assertEquals(67.89, loaded.getDouble(EmcOverridesStore.path("overrides", "ce:custom.gem", "sell")), 1e-9);

        AtomicInteger callbacks = new AtomicInteger();
        List<CompletableFuture<Void>> futures = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final int idx = i;
            futures.add(EmcOverridesStore.updateAsync(file, yaml ->
                    yaml.set(EmcOverridesStore.path("overrides", "item:" + idx), idx * 10),
                    callbacks::incrementAndGet, null));
        }

        CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new)).join();
        assertTrue(EmcOverridesStore.awaitPendingWrites(Duration.ofSeconds(5)));
        assertEquals(0, EmcOverridesStore.pendingWriteCount());
        assertEquals(6, callbacks.get());

        var after = EmcOverridesStore.read(file);
        for (int i = 0; i < 6; i++) {
            assertEquals(i * 10, after.getInt(EmcOverridesStore.path("overrides", "item:" + i)));
        }
    }
}
