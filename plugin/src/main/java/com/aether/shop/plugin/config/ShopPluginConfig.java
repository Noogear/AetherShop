package com.aether.shop.plugin.config;

import com.aether.economy.ledger.TxChannel;
import com.aether.shop.engine.pricing.ChannelPolicy;
import com.aether.shop.plugin.emc.EmcConfig;
import com.aether.shop.plugin.progression.RuleBasedProgressionProvider.PhaseRule;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Strongly typed configuration loaded from {@code AetherShop/config.yml}. */
public record ShopPluginConfig(
        String defaultCurrency,
        EmcConfig emc,
        Map<TxChannel, ChannelPolicy> channelPolicies,
        List<PhaseRule> progressionPhases,
        boolean worthOverlayEnabled,
        boolean sellBasketPreferBuyOrders,
        boolean playerShopEnabled,
        int playerShopDefaultQuota,
        double playerShopSalesTaxRate,
        double playerShopHologramViewDistance,
        boolean playerShopAllowHopperInput,
        boolean auctionEnabled,
        int auctionMaxActivePerPlayer,
        double auctionListingFeeRate,
        double auctionSalesTaxRate,
        double auctionMinBidIncrementRate,
        int auctionDefaultDurationHours,
        int auctionAntiSnipeWindowSec,
        int auctionAntiSnipeExtendSec,
        int auctionMaxAntiSnipeExtensions,
        boolean buyOrdersEnabled,
        int buyOrdersMaxActivePerPlayer,
        double buyOrdersMarketTaxRate,
        int buyOrdersDefaultDurationHours
) {
    public static ShopPluginConfig defaults() {
        return new ShopPluginConfig(
                "coins",
                EmcConfig.load(new YamlConfiguration()),
                ChannelPolicy.defaultMatrix(),
                List.of(
                        new PhaseRule("plains", 0, "", 1.0),
                        new PhaseRule("underground", 1, "aethershop.phase.underground", 1.25),
                        new PhaseRule("nether", 2, "aethershop.phase.nether", 1.60),
                        new PhaseRule("end", 3, "aethershop.phase.end", 2.00)
                ),
                true, true,
                true, 12, 0.02, 24.0, true,
                true, 10, 0.02, 0.05, 0.05, 48, 120, 60, 10,
                true, 15, 0.03, 72
        );
    }

    public static ShopPluginConfig load(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return defaults();
        }
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
        ShopPluginConfig d = defaults();

        String defaultCurrency = yml.getString("default-currency", d.defaultCurrency());
        Map<TxChannel, ChannelPolicy> policies = new EnumMap<>(TxChannel.class);
        policies.putAll(ChannelPolicy.defaultMatrix());
        ConfigurationSection cpSec = yml.getConfigurationSection("channel-policies");
        if (cpSec != null) {
            for (String key : cpSec.getKeys(false)) {
                try {
                    TxChannel ch = TxChannel.valueOf(key.trim().toUpperCase(Locale.ROOT));
                    ConfigurationSection sub = cpSec.getConfigurationSection(key);
                    if (sub != null) {
                        double tax = Math.clamp(sub.getDouble("extra-tax", 0.0), 0.0, 0.95);
                        double impact = Math.max(0.0, sub.getDouble("stock-impact", 1.0));
                        policies.put(ch, new ChannelPolicy(tax, impact));
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
        }

        List<PhaseRule> phases = new ArrayList<>();
        for (Map<?, ?> raw : yml.getMapList("progression.phases")) {
            String id = String.valueOf(raw.get("id"));
            int order = raw.get("order") instanceof Number n ? n.intValue() : 0;
            String perm = raw.get("permission") != null ? String.valueOf(raw.get("permission")) : "";
            double mult = raw.get("quota-multiplier") instanceof Number n ? n.doubleValue() : 1.0;
            if (!id.isBlank()) {
                phases.add(new PhaseRule(id, order, perm, Math.max(0.1, mult)));
            }
        }
        if (phases.isEmpty()) phases = d.progressionPhases();

        return new ShopPluginConfig(
                defaultCurrency,
                EmcConfig.load(yml),
                Map.copyOf(policies),
                List.copyOf(phases),
                yml.getBoolean("sell-basket.worth-overlay-enabled", d.worthOverlayEnabled()),
                yml.getBoolean("sell-basket.prefer-buy-orders", d.sellBasketPreferBuyOrders()),
                yml.getBoolean("player-shop.enabled", d.playerShopEnabled()),
                Math.max(1, yml.getInt("player-shop.default-slot-quota", d.playerShopDefaultQuota())),
                Math.clamp(yml.getDouble("player-shop.sales-tax-rate", d.playerShopSalesTaxRate()), 0.0, 0.50),
                Math.max(8.0, yml.getDouble("player-shop.hologram-view-distance", d.playerShopHologramViewDistance())),
                yml.getBoolean("player-shop.allow-hopper-input", d.playerShopAllowHopperInput()),
                yml.getBoolean("auction-house.enabled", d.auctionEnabled()),
                Math.max(1, yml.getInt("auction-house.max-active-per-player", d.auctionMaxActivePerPlayer())),
                Math.clamp(yml.getDouble("auction-house.listing-fee-rate", d.auctionListingFeeRate()), 0.0, 0.50),
                Math.clamp(yml.getDouble("auction-house.sales-tax-rate", d.auctionSalesTaxRate()), 0.0, 0.50),
                Math.clamp(yml.getDouble("auction-house.min-bid-increment-rate", d.auctionMinBidIncrementRate()), 0.01, 1.0),
                Math.max(1, yml.getInt("auction-house.default-duration-hours", d.auctionDefaultDurationHours())),
                Math.max(0, yml.getInt("auction-house.anti-snipe-window-seconds", d.auctionAntiSnipeWindowSec())),
                Math.max(0, yml.getInt("auction-house.anti-snipe-extend-seconds", d.auctionAntiSnipeExtendSec())),
                Math.max(0, yml.getInt("auction-house.max-anti-snipe-extensions", d.auctionMaxAntiSnipeExtensions())),
                yml.getBoolean("buy-orders.enabled", d.buyOrdersEnabled()),
                Math.max(1, yml.getInt("buy-orders.max-active-per-player", d.buyOrdersMaxActivePerPlayer())),
                Math.clamp(yml.getDouble("buy-orders.market-tax-rate", d.buyOrdersMarketTaxRate()), 0.0, 0.50),
                Math.max(1, yml.getInt("buy-orders.default-duration-hours", d.buyOrdersDefaultDurationHours()))
        );
    }
}
