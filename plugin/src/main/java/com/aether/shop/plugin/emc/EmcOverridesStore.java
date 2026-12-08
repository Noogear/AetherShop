package com.aether.shop.plugin.emc;

import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.YamlConfiguration;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.function.Consumer;
import java.util.logging.Logger;

/** Atomic YAML persistence for {@code settings/emc_overrides.yml} using ASCII US (31) separator so keys with ':' and '.' work seamlessly. */
public final class EmcOverridesStore {
    private static final char SEPARATOR = 31;
    private EmcOverridesStore() {}

    public static String path(String... parts) { return String.join(String.valueOf(SEPARATOR), parts); }

    public static YamlConfiguration read(Path file) throws IOException, InvalidConfigurationException {
        var yaml = new YamlConfiguration();
        yaml.options().pathSeparator(SEPARATOR);
        if (Files.exists(file)) yaml.load(file.toFile());
        return yaml;
    }

    public static synchronized void update(Path file, Consumer<YamlConfiguration> edit)
            throws IOException, InvalidConfigurationException {
        var yaml = read(file);
        edit.accept(yaml);
        Files.createDirectories(file.getParent());
        Path temporary = Files.createTempFile(file.getParent(), "emc-", ".yml");
        try {
            yaml.save(temporary.toFile());
            Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /** Executes an atomic override update on a Java 25 virtual thread (zero main-thread disk I/O). */
    public static void updateAsync(Path file, Consumer<YamlConfiguration> edit,
                                   @Nullable Runnable onSuccess, @Nullable Logger logger) {
        Thread.startVirtualThread(() -> {
            try {
                update(file, edit);
                if (onSuccess != null) onSuccess.run();
            } catch (IOException | InvalidConfigurationException | RuntimeException ex) {
                if (logger != null) logger.warning("EMC 覆盖配置异步保存失败: " + ex.getMessage());
            }
        });
    }
}
