package com.aether.shop.plugin.emc;

import com.aether.config.yaml.YamlDocument;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.logging.Logger;

/**
 * Atomic YAML persistence for {@code settings/emc_overrides.yml} backed by {@code aether-config}
 * ({@link YamlDocument}) using ASCII US (31) separator so keys with ':' and '.' work seamlessly.
 */
public final class EmcOverridesStore {
    private static final char SEPARATOR = 31;
    private static final Set<CompletableFuture<Void>> PENDING_WRITES = ConcurrentHashMap.newKeySet();

    private EmcOverridesStore() {}

    public static String path(String... parts) { return String.join(String.valueOf(SEPARATOR), parts); }

    public static YamlDocument empty() {
        return YamlDocument.empty(SEPARATOR);
    }

    public static YamlDocument read(Path file) throws IOException {
        return YamlDocument.load(file, SEPARATOR);
    }

    public static synchronized void update(Path file, Consumer<YamlDocument> edit) throws IOException {
        YamlDocument yaml = read(file);
        edit.accept(yaml);
        yaml.saveAtomic(file);
    }

    /** Executes an atomic override update on a tracked Java 25 virtual thread (zero main-thread disk I/O). */
    public static CompletableFuture<Void> updateAsync(Path file, Consumer<YamlDocument> edit,
                                                      @Nullable Runnable onSuccess, @Nullable Logger logger) {
        CompletableFuture<Void> future = new CompletableFuture<>();
        PENDING_WRITES.add(future);
        Thread.startVirtualThread(() -> {
            try {
                update(file, edit);
                if (onSuccess != null) onSuccess.run();
                future.complete(null);
            } catch (IOException | RuntimeException ex) {
                if (logger != null) logger.warning("EMC 覆盖配置异步保存失败: " + ex.getMessage());
                future.complete(null);
            } catch (Throwable err) {
                future.completeExceptionally(err);
                throw err;
            } finally {
                PENDING_WRITES.remove(future);
            }
        });
        return future;
    }

    /** Waits for all in-flight {@link #updateAsync} virtual-thread writes to complete (prevents Windows temp-dir lock leaks). */
    public static boolean awaitPendingWrites(Duration timeout) {
        long deadlineNanos = System.nanoTime() + Math.max(0L, timeout.toNanos());
        while (!PENDING_WRITES.isEmpty()) {
            long remainingNanos = deadlineNanos - System.nanoTime();
            if (remainingNanos <= 0L) return false;
            CompletableFuture<?>[] snapshot = PENDING_WRITES.toArray(CompletableFuture[]::new);
            if (snapshot.length == 0) return true;
            try {
                CompletableFuture.allOf(snapshot).get(remainingNanos, TimeUnit.NANOSECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                return false;
            } catch (Exception ignored) {
                return PENDING_WRITES.isEmpty();
            }
        }
        return true;
    }

    public static boolean awaitPendingWrites() {
        return awaitPendingWrites(Duration.ofSeconds(5));
    }

    public static int pendingWriteCount() {
        return PENDING_WRITES.size();
    }
}
