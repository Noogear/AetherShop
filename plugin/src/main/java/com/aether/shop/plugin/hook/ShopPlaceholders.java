package com.aether.shop.plugin.hook;

import com.aether.common.format.NumberFormatConfig;
import com.aether.common.format.NumberFormatter;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.hook.placeholder.AetherPlaceholders;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.text.placeholder.registry.CachePolicy;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.function.Supplier;

/**
 * Exports all AetherShop PlaceholderAPI variables via {@link AetherPlaceholders} ({@code %aethershop_*%}):
 * buy/sell prices, raw prices, pool stock, 24h % change, 24h sparkline, personal escrow count,
 * daily sell income, OneBlock phase, and global market counts.
 */
public final class ShopPlaceholders {
    private static final NumberFormatter GROUPED = NumberFormatter.of(NumberFormatConfig.DEFAULT);

    private ShopPlaceholders() {}

    public static @Nullable AutoCloseable register(
            Plugin plugin,
            MarketService market,
            PlayerShopService playerShops,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            EscrowService escrow,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        try {
            var expansion = AetherPlaceholders.register(plugin, "aethershop", true);
            expansion.module("", "AetherShop")
                    .pattern("buy_raw_{pool}", CachePolicy.global(1_000L), (_, args) -> {
                        String pid = args.stringAt(0);
                        LiquidityPool p = market.pool(pid);
                        if (p == null) return "0";
                        CurrencySpec spec = findCurrency(ledgerSupplier.get(), market.poolCurrencyKey(pid));
                        int scale = spec != null ? spec.scale() : 2;
                        return MoneyMath128.formatMinor(p.unitBuyMinor(1.0, scale, System.currentTimeMillis()), scale);
                    })
                    .pattern("sell_raw_{pool}", CachePolicy.global(1_000L), (_, args) -> {
                        String pid = args.stringAt(0);
                        LiquidityPool p = market.pool(pid);
                        if (p == null) return "0";
                        CurrencySpec spec = findCurrency(ledgerSupplier.get(), market.poolCurrencyKey(pid));
                        int scale = spec != null ? spec.scale() : 2;
                        return MoneyMath128.formatMinor(p.unitSellMinor(1.0, scale, System.currentTimeMillis()), scale);
                    })
                    .pattern("buy_{pool}", CachePolicy.global(1_000L), (_, args) -> {
                        String pid = args.stringAt(0);
                        LiquidityPool p = market.pool(pid);
                        if (p == null) return "0";
                        CurrencySpec spec = findCurrency(ledgerSupplier.get(), market.poolCurrencyKey(pid));
                        int scale = spec != null ? spec.scale() : 2;
                        String sym = spec != null ? spec.symbol() : "";
                        return sym + GROUPED.formatMinor(p.unitBuyMinor(1.0, scale, System.currentTimeMillis()), scale);
                    })
                    .pattern("sell_{pool}", CachePolicy.global(1_000L), (_, args) -> {
                        String pid = args.stringAt(0);
                        LiquidityPool p = market.pool(pid);
                        if (p == null) return "0";
                        CurrencySpec spec = findCurrency(ledgerSupplier.get(), market.poolCurrencyKey(pid));
                        int scale = spec != null ? spec.scale() : 2;
                        String sym = spec != null ? spec.symbol() : "";
                        return sym + GROUPED.formatMinor(p.unitSellMinor(1.0, scale, System.currentTimeMillis()), scale);
                    })
                    .pattern("stock_{pool}", CachePolicy.global(1_000L), (_, args) -> {
                        LiquidityPool p = market.pool(args.stringAt(0));
                        return p != null ? String.valueOf(Math.round(p.effectiveStock(System.currentTimeMillis()))) : "0";
                    })
                    .pattern("change_{pool}", CachePolicy.global(5_000L), (_, args) -> market.poolSnapshot(args.stringAt(0))
                            .map(s -> String.format(Locale.ROOT, "%+.1f%%", s.changePercent24h()))
                            .orElse("0.0%"))
                    .pattern("sparkline_{pool}", CachePolicy.global(5_000L), (_, args) -> market.renderSparkline(args.stringAt(0), 24))
                    .player("escrow_count", CachePolicy.none(), ctx ->
                            ctx.player() != null ? String.valueOf(escrow.pendingCount(ctx.player().getUniqueId())) : "0")
                    .player("daily_sell_income", CachePolicy.none(), ctx -> {
                        if (ctx.player() == null) return "0";
                        double val = market.getCustomVar(ctx.player().getUniqueId().toString(), "daily_sell_income", System.currentTimeMillis());
                        return String.valueOf(Math.round(val));
                    })
                    .player("phase", CachePolicy.none(), ctx ->
                            ctx.player() != null ? market.progression().snapshotOrDefault(ctx.player().getUniqueId()).currentPhaseId() : "plains")
                    .global("contracts_active", CachePolicy.global(5_000L), _ -> String.valueOf(market.activeContracts().size()))
                    .global("pshops_total", CachePolicy.global(5_000L), _ -> String.valueOf(playerShops.totalShopCount()))
                    .global("auctions_total", CachePolicy.global(5_000L), _ -> String.valueOf(auctions.activeCount()))
                    .global("buyorders_total", CachePolicy.global(5_000L), _ -> String.valueOf(buyOrders.activeCount()))
                    .register();
            return () -> AetherPlaceholders.runtime(plugin).hub().unregisterOwner(plugin);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static @Nullable CurrencySpec findCurrency(@Nullable EconomyLedgerService ledger, String key) {
        if (ledger == null) return null;
        return ledger.currencies().find(key).orElse(ledger.currencies().primary());
    }
}
