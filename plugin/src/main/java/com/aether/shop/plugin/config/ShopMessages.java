package com.aether.shop.plugin.config;

import com.aether.config.bind.SyncMode;
import com.aether.config.bind.UnknownKeyPolicy;
import com.aether.config.core.ConfigManager;
import com.aether.config.core.ResourceProvider;
import com.aether.config.interpolate.InterpolationMode;
import com.aether.config.paper.MessageBundle;
import com.aether.config.paper.PaperDiagnostics;
import com.aether.config.yaml.YamlFormat;
import com.aether.text.AetherText;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

/**
 * Unified {@link MessageBundle} facade for AetherShop ({@code lang/zh_CN.yml}) supporting
 * hot-reloadable messages, UI strings, hologram templates, and Netty worth overlay formatting.
 */
public final class ShopMessages {

    private final ConfigManager configManager;
    private final MessageBundle bundle;

    public ShopMessages(Plugin plugin) {
        this(
                createConfigManager(),
                plugin.getDataFolder().toPath(),
                PaperDiagnostics.resourceProvider(plugin),
                "zh_CN"
        );
    }

    public ShopMessages(ConfigManager configManager, Path dataDir, ResourceProvider resources, String locale) {
        this.configManager = Objects.requireNonNull(configManager, "configManager");
        this.bundle = MessageBundle.loadDefault(configManager, dataDir, resources, locale, "lang/zh_CN.yml");
    }

    public static ShopMessages inMemory(Map<String, String> entries) {
        return new ShopMessages(createConfigManager(), MessageBundle.inMemory(entries, Locale.SIMPLIFIED_CHINESE, null));
    }

    private ShopMessages(ConfigManager cm, MessageBundle bundle) {
        this.configManager = cm;
        this.bundle = bundle;
    }

    public static ConfigManager createConfigManager() {
        return ConfigManager.builder()
                .format(YamlFormat.create())
                .syncMode(SyncMode.PATCH_MISSING)
                .unknownKeys(UnknownKeyPolicy.IGNORE)
                .strictMode(false)
                .interpolation(InterpolationMode.ENV_AND_SYS)
                .build();
    }

    public ConfigManager configManager() { return configManager; }
    public MessageBundle bundle() { return bundle; }

    public void reload() {
        bundle.reload();
    }

    public void send(CommandSender target, String key, TagResolver... resolvers) {
        if (target == null) return;
        bundle.send(target, key, resolvers);
    }

    public Component render(String key, @Nullable Locale locale, TagResolver... resolvers) {
        return bundle.render(locale != null ? locale : Locale.SIMPLIFIED_CHINESE, key, resolvers);
    }

    public Component render(String key, TagResolver... resolvers) {
        return render(key, Locale.SIMPLIFIED_CHINESE, resolvers);
    }

    /** Returns raw MiniMessage template string (useful for Netty/hologram templates with placeholders). */
    public String raw(String key, String fallback) {
        String text = bundle.raw(Locale.SIMPLIFIED_CHINESE, key);
        return (text != null && !text.isBlank()) ? text : fallback;
    }

    public static TagResolver tag(String key, Object value) {
        return Placeholder.unparsed(key, value != null ? String.valueOf(value) : "");
    }

    public static TagResolver parsedTag(String key, String miniMessage) {
        return Placeholder.parsed(key, miniMessage != null ? miniMessage : "");
    }

    public static Component renderRaw(String template, TagResolver... resolvers) {
        return AetherText.render(template, resolvers);
    }
}
