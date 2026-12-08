package com.aether.shop.plugin.emc;

import org.bukkit.configuration.ConfigurationSection;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record EmcConfig(boolean enabled, double markup, double retention, double energy, boolean strictRoot,
                        boolean custom, boolean brewing, String sellPolicy, int depth, int plans, boolean packetSentinel,
                        List<Integer> backoff, List<String> events, Set<String> exempt, Set<String> items,
                        Set<String> recipes, Set<String> namespaces, String customCategory,
                        boolean customFollowsBook, Map<String, String> categoryTags) {
    public static EmcConfig load(ConfigurationSection config) {
        var tags = new HashMap<String, String>();
        config.getMapList("emc-mode.category-tag-rules").forEach(row -> {
            if (row.get("tag") instanceof String tag && row.get("category") instanceof String category)
                tags.put(tag.replaceFirst("^#", ""), category);
        });
        var backoff = config.getIntegerList("emc-mode.late-scan-backoff-seconds");
        return new EmcConfig(
                config.getBoolean("emc-mode.enabled", true),
                bounded(config.getDouble("emc-mode.craft-buy-markup", 1.05), 1, 100, 1.05),
                bounded(config.getDouble("emc-mode.craft-sell-retention", 0.95), 0, 1, 0.95),
                bounded(config.getDouble("emc-mode.cooking-energy-fee", 0), 0, 1e12, 0),
                "STRICT_ROOT".equalsIgnoreCase(config.getString("emc-mode.smelting-conflict-policy")),
                config.getBoolean("emc-mode.include-custom-recipes", true),
                config.getBoolean("emc-mode.include-brewing-recipes", false),
                config.getString("emc-mode.non-vanilla-recipe-sell-policy", "DENY_IF_HAS_TOOL_OR_CUSTOM_REMAINDER"),
                Math.clamp(config.getInt("emc-mode.max-craft-depth", 12), 1, 32),
                Math.clamp(config.getInt("emc-mode.max-pareto-plans", 6), 1, 32),
                config.getBoolean("emc-mode.packet-recipe-sentinel", true),
                config.contains("emc-mode.late-scan-backoff-seconds") ? List.copyOf(backoff) : List.of(2, 8, 25),
                List.copyOf(config.getStringList("emc-mode.reload-trigger-events")),
                config.contains("emc-mode.exempt-shops") ? Set.copyOf(config.getStringList("emc-mode.exempt-shops"))
                        : Set.of("demo_black_market"),
                Set.copyOf(config.getStringList("emc-mode.blacklist-items")),
                Set.copyOf(config.getStringList("emc-mode.blacklist-recipes")),
                Set.copyOf(config.getStringList("emc-mode.blacklist-namespaces")),
                config.getString("emc-mode.custom-category-id", "custom"),
                "FOLLOW_RECIPE_BOOK".equalsIgnoreCase(config.getString("emc-mode.custom-category-mode")),
                Map.copyOf(tags));
    }

    private static double bounded(double value, double low, double high, double fallback) {
        return Double.isFinite(value) ? Math.clamp(value, low, high) : fallback;
    }
}
