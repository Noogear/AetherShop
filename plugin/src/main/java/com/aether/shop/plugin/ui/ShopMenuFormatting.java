package com.aether.shop.plugin.ui;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.runtime.hub.AetherServices;
import com.aether.runtime.PlayerIdentityCache;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.model.TradeResult;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.util.ShopMath;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.ShulkerBox;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Pure presentation, lore projection, moderation listing, and currency formatting helpers
 * backing {@link ShopMenus}, {@link ShopMenuDataSources}, and {@link ShopMenuActions}.
 */
final class ShopMenuFormatting {

    enum ModKind {
        PSHOP("ui-menus.admin.mod-kind.pshop"),
        AUCTION("ui-menus.admin.mod-kind.auction"),
        BUYORDER("ui-menus.admin.mod-kind.buyorder");

        private final String langKey;

        ModKind(String langKey) {
            this.langKey = langKey;
        }

        String langKey() {
            return langKey;
        }
    }

    record ModEntry(ModKind kind, UUID id, UUID ownerUuid, String priceStr, String detail, ItemStack icon) {}

    record AdminEmcCard(String key, ItemStack icon, String title, String lore) {}

    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final PlayerShopService playerShops;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    ShopMenuFormatting(
            MarketService market,
            TransactionPipeline pipeline,
            PlayerShopService playerShops,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.market = market;
        this.pipeline = pipeline;
        this.playerShops = playerShops;
        this.auctions = auctions;
        this.buyOrders = buyOrders;
        this.messages = messages;
        this.ledgerSupplier = ledgerSupplier;
    }

    List<AdminEmcCard> buildAdminEmcCards(Player viewer, String view) {
        var emc = market.emc();
        if (emc == null) return List.of();
        List<AdminEmcCard> out = new ArrayList<>();
        if ("DERIVED".equals(view)) {
            ShopDsl.ShopSpec emcShop = emc.catalog().shops().get(com.aether.shop.plugin.emc.EmcCatalog.SHOP);
            if (emcShop != null) {
                for (var prod : emcShop.products().values()) {
                    String cat = emc.categories().getOrDefault(prod.productId(), "decor");
                    String buyStatus = messages.raw(viewer, prod.canBuy() ? "ui-menus.admin.emc-card-can-buy" : "ui-menus.admin.emc-card-no-buy");
                    String sellStatus = messages.raw(viewer, prod.canSell() ? "ui-menus.admin.emc-card-can-sell" : "ui-menus.admin.emc-card-no-sell");
                    out.add(new AdminEmcCard(
                            prod.productId(),
                            prod.displayItem().createStack(),
                            "<aqua>" + mmEscape(prod.productId()),
                            rawFmt(viewer, "ui-menus.admin.emc-card-derived-lore",
                                    "category", mmEscape(cat),
                                    "buy_status", buyStatus,
                                    "sell_status", sellStatus)
                    ));
                }
            }
            return out;
        }
        if ("CUTS".equals(view)) {
            for (var cut : emc.cutRecipes()) {
                out.add(new AdminEmcCard(
                        cut.key(),
                        new ItemStack(Material.SHEARS),
                        rawFmt(viewer, "ui-menus.admin.emc-card-cut-title", "key", mmEscape(cut.key())),
                        rawFmt(viewer, "ui-menus.admin.emc-card-cut-lore", "output", mmEscape(cut.output()))
                ));
            }
            for (String bi : market.config().emc().items()) {
                out.add(new AdminEmcCard(bi, new ItemStack(Material.BARRIER),
                        rawFmt(viewer, "ui-menus.admin.emc-card-bl-item-title", "key", mmEscape(bi)),
                        messages.raw(viewer, "ui-menus.admin.emc-card-bl-item-lore")));
            }
            for (String br : market.config().emc().recipes()) {
                out.add(new AdminEmcCard(br, new ItemStack(Material.BARRIER),
                        rawFmt(viewer, "ui-menus.admin.emc-card-bl-recipe-title", "key", mmEscape(br)),
                        messages.raw(viewer, "ui-menus.admin.emc-card-bl-recipe-lore")));
            }
            return out;
        }
        String sep = messages.raw(viewer, "common.list-separator");
        String none = messages.raw(viewer, "common.none");
        for (var advice : emc.advice()) {
            var item = emc.items().get(advice.item());
            String samples = advice.unlocks().isEmpty() ? none
                    : mmEscape(String.join(sep, advice.unlocks().stream().limit(4).toList()));
            out.add(new AdminEmcCard(
                    advice.item(),
                    item == null ? new ItemStack(Material.PAPER) : item.createStack(),
                    "<gold><bold>" + mmEscape(advice.item()) + "</bold>",
                    rawFmt(viewer, "ui-menus.admin.emc-card-advice-lore",
                            "unlocks", advice.unlocks().size(),
                            "reach", advice.reach(),
                            "samples", samples)
            ));
        }
        return out;
    }

    String buildProductLoreBlock(Player player, ShopDsl.ProductSpec prod, TxChannel ch, boolean editing) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        boolean isEmcDerived = "emc".equals(prod.shopId());
        List<String> lines = new ArrayList<>();
        lines.add("");
        if (prod.canBuy()) {
            TradeQuote buyQ = pipeline.quoteServerProduct(prod, TradeSide.BUY, ch, player.getUniqueId(), 1, true);
            if (buyQ != null) {
                String markupHint = "";
                if (isEmcDerived && market.config().emc().markup() > 1.0001) {
                    int pct = (int) Math.round((market.config().emc().markup() - 1.0) * 100.0);
                    markupHint = rawFmt(player, "ui-menus.server-shop.markup-hint", "pct", pct);
                }
                String priceLabel = (buyQ.netMinor() == 0L && buyQ.currencyLegs().isEmpty())
                        ? messages.raw(player, prod.buyCosts().isEmpty() ? "ui-menus.server-shop.price-free" : "ui-menus.server-shop.price-barter")
                        : "<gold>" + formatQuote(ledger, buyQ);
                lines.add(rawFmt(player, "ui-menus.server-shop.buy-price", "price", priceLabel, "markup", markupHint));
            }
        }
        if (!prod.giveItem()) {
            lines.add(messages.raw(player, "ui-menus.server-shop.virtual-product"));
        }
        if (prod.canSell()) {
            TradeQuote sellQ = pipeline.quoteServerProduct(prod, TradeSide.SELL, ch, player.getUniqueId(), 1, true);
            if (sellQ != null) {
                String retHint = "";
                if (isEmcDerived && market.config().emc().retention() < 0.9999) {
                    int pct = (int) Math.round(market.config().emc().retention() * 100.0);
                    retHint = rawFmt(player, "ui-menus.server-shop.retention-hint", "pct", pct);
                }
                lines.add(rawFmt(player, "ui-menus.server-shop.sell-price",
                        "price", formatQuote(ledger, sellQ), "retention", retHint));
            }
        }
        if (prod.liquidityPoolId() != null) {
            LiquidityPool pool = market.pool(prod.liquidityPoolId());
            if (pool != null) {
                long now = System.currentTimeMillis();
                double stock = pool.effectiveStock(now);
                double median = pool.effectiveMedian();
                String trend = messages.raw(player, stock < median * 0.9
                        ? "ui-menus.server-shop.trend-scarce"
                        : (stock > median * 1.1 ? "ui-menus.server-shop.trend-surplus" : "ui-menus.server-shop.trend-balanced"));
                lines.add(rawFmt(player, "ui-menus.server-shop.trend-line",
                        "trend", trend, "sparkline", market.renderSparkline(pool.id(), 12)));
                var promo = market.activePromotions().get(pool.id());
                if (promo != null && promo.isActive(now)) {
                    lines.add(rawFmt(player, "ui-menus.server-shop.promo-line",
                            "label", mmEscape(resolvePromoLabel(player, promo)),
                            "pct", (int) Math.round(promo.buyDiscountRate() * 100.0)));
                }
            }
        }
        if (isEmcDerived) {
            var route = market.composition(prod, System.currentTimeMillis());
            if (route != null) {
                lines.add(rawFmt(player, "ui-menus.server-shop.emc-composition-header", "recipe", mmEscape(route.recipe())));
                var emc = market.emc();
                route.units().forEach((poolId, weight) -> {
                    String item = emc == null ? poolId : emc.graph().atoms().values().stream()
                            .filter(atom -> atom.pool().equals(poolId)).map(atom -> atom.item()).findFirst().orElse(poolId);
                    var snap = market.poolSnapshot(poolId).orElse(null);
                    String pctBadge = "<gray>━ 0.0%";
                    if (snap != null) {
                        double pct = snap.changePercent24h();
                        if (pct > 0.05) pctBadge = String.format(Locale.ROOT, "<red>▲ +%.1f%%", pct);
                        else if (pct < -0.05) pctBadge = String.format(Locale.ROOT, "<green>▼ %.1f%%", pct);
                    }
                    lines.add("<dark_gray>  · <white>" + mmEscape(item) + " <gray>×" + String.format(Locale.ROOT, "%.4g", weight)
                            + " " + pctBadge + " <aqua>" + market.renderSparkline(poolId, 8));
                });
                lines.add(rawFmt(player, "ui-menus.server-shop.emc-composition-footer", "count", route.units().size()));
            }
            if (!prod.buyConditionRaw().isEmpty()) {
                int playerPhase = market.progression().snapshotOrDefault(player.getUniqueId()).currentPhaseOrder();
                lines.add(resolveFriendlyPhaseHint(player, prod.buyConditionRaw(), playerPhase));
            }
        }
        lines.addAll(pipeline.resolveVisibleLoreHints(player, prod));
        long now = System.currentTimeMillis();
        if (prod.limits().player().maxBuy() > 0L) {
            long used = market.getBoughtCount(player.getUniqueId().toString(), prod.qualifiedId(), now);
            lines.add(rawFmt(player, "ui-menus.server-shop.limit-player-buy",
                    "used", used, "max", prod.limits().player().maxBuy()));
        }
        if (prod.limits().server().maxBuy() > 0L) {
            long used = market.getBoughtCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), now);
            lines.add(rawFmt(player, "ui-menus.server-shop.limit-server-stock",
                    "remaining", Math.max(0L, prod.limits().server().maxBuy() - used),
                    "max", prod.limits().server().maxBuy()));
        }
        lines.add("");
        if (editing) {
            lines.add(messages.raw(player, "ui-menus.server-shop.edit-mode-hint"));
        } else if (!isEmcDerived) {
            if (prod.canBuy()) lines.add(messages.raw(player, "ui-menus.server-shop.controls-buy"));
            if (prod.canSell()) lines.add(messages.raw(player, "ui-menus.server-shop.controls-sell"));
        }
        return String.join("\n", lines);
    }

    String resolveFriendlyPhaseHint(Player player, List<String> buyConds, int playerPhase) {
        int maxReqPhase = -1;
        for (String c : buyConds) {
            String t = c.trim();
            if (t.startsWith("oneblock_phase_order") && t.contains(">=")) {
                try {
                    maxReqPhase = Math.max(maxReqPhase, Integer.parseInt(t.substring(t.indexOf(">=") + 2).trim()));
                } catch (NumberFormatException ignored) {}
            }
        }
        if (maxReqPhase >= 0) {
            final int requiredPhase = maxReqPhase;
            String phaseName = market.config().progressionPhases().stream()
                    .filter(r -> r.order() == requiredPhase).map(r -> r.id()).findFirst()
                    .orElseGet(() -> rawFmt(player, "ui-menus.server-shop.phase-fallback", "phase", requiredPhase));
            if (playerPhase < requiredPhase) {
                return rawFmt(player, "ui-menus.server-shop.phase-locked", "phase", mmEscape(phaseName));
            }
            return rawFmt(player, "ui-menus.server-shop.phase-unlocked", "phase", mmEscape(phaseName));
        }
        String sep = messages.raw(player, "common.list-separator");
        return rawFmt(player, "ui-menus.server-shop.buy-conditions", "conditions", mmEscape(String.join(sep, buyConds)));
    }

    List<ModEntry> buildModerationList(Player viewer, String filter) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        List<ModEntry> out = new ArrayList<>();
        if ("ALL".equals(filter) || "PSHOP".equals(filter)) {
            for (var s : playerShops.allShops()) {
                out.add(new ModEntry(ModKind.PSHOP, s.shopId(), s.ownerUuid(),
                        fmtCurrency(ledger, s.currencyKey(), s.unitPriceMinor()),
                        rawFmt(viewer, "ui-menus.admin.mod-detail-pshop",
                                "world", s.world(), "x", s.blockX(), "y", s.blockY(), "z", s.blockZ(),
                                "stock", s.cachedStock()),
                        s.prototype()));
            }
        }
        if ("ALL".equals(filter) || "AUCTION".equals(filter)) {
            for (var a : auctions.query(QueryFilterState.DEFAULT)) {
                out.add(new ModEntry(ModKind.AUCTION, a.auctionId(), a.sellerUuid(),
                        fmtCurrency(ledger, a.currencyKey(), a.currentPrice()),
                        messages.raw(viewer, a.mode() == AuctionHouseService.MODE_BIN
                                ? "ui-menus.admin.mod-detail-bin" : "ui-menus.admin.mod-detail-bid"),
                        a.itemStack()));
            }
        }
        if ("ALL".equals(filter) || "BUYORDER".equals(filter)) {
            for (var o : buyOrders.query(QueryFilterState.DEFAULT)) {
                out.add(new ModEntry(ModKind.BUYORDER, o.orderId(), o.buyerUuid(),
                        fmtCurrency(ledger, o.currencyKey(), o.unitPriceMinor()),
                        rawFmt(viewer, "ui-menus.admin.mod-detail-buyorder",
                                "remaining", o.qtyRemaining(), "total", o.qtyTotal()),
                        o.prototype()));
            }
        }
        return out;
    }

    double auctionPremiumRatio(AuctionHouseService.Auction a) {
        ItemStack stack = a.itemStack();
        long serverUnit = estimateServerBuyMinor(stack);
        if (serverUnit <= 0L) return Double.MAX_VALUE;
        long refTotal = ShopMath.multiplyClamped(serverUnit, Math.max(1, stack.getAmount()));
        return refTotal <= 0L ? Double.MAX_VALUE : (double) a.currentPrice() / (double) refTotal;
    }

    String formatAuctionPremiumLine(Player viewer, AuctionHouseService.Auction a, ItemStack stack) {
        long serverUnit = estimateServerBuyMinor(stack);
        if (serverUnit <= 0L) return "";
        long refTotal = ShopMath.multiplyClamped(serverUnit, Math.max(1, stack.getAmount()));
        if (refTotal <= 0L) return "";
        double pct = ((double) (a.currentPrice() - refTotal) / refTotal) * 100.0;
        if (pct <= -1.0) {
            return rawFmt(viewer, "ui-menus.auction.premium-below", "pct", String.format(Locale.ROOT, "%.1f", Math.abs(pct)));
        }
        if (pct >= 1.0) {
            return rawFmt(viewer, "ui-menus.auction.premium-above", "pct", String.format(Locale.ROOT, "%.1f", pct));
        }
        return messages.raw(viewer, "ui-menus.auction.premium-near");
    }

    static boolean isPreviewableContainer(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) return false;
        var meta = stack.getItemMeta();
        if (meta instanceof BlockStateMeta bsm && bsm.getBlockState() instanceof ShulkerBox) return true;
        return meta instanceof BundleMeta;
    }

    static List<ItemStack> extractContainerContents(ItemStack stack) {
        if (stack == null || !stack.hasItemMeta()) return List.of();
        var meta = stack.getItemMeta();
        List<ItemStack> out = new ArrayList<>();
        if (meta instanceof BlockStateMeta bsm && bsm.getBlockState() instanceof ShulkerBox box) {
            for (ItemStack s : box.getInventory().getContents()) {
                if (s != null && !s.getType().isAir()) out.add(s.clone());
            }
        } else if (meta instanceof BundleMeta bm) {
            for (ItemStack s : bm.getItems()) {
                if (s != null && !s.getType().isAir()) out.add(s.clone());
            }
        }
        return out;
    }

    void reportTradeResult(Player player, TradeResult res, boolean buy) {
        if (!res.success()) {
            messages.send(player, "shop.trade-failed",
                    ShopMessages.tag("code", res.statusCode()),
                    ShopMessages.tag("reason", res.message() != null ? res.message() : ""));
            return;
        }
        TradeQuote q = res.quote();
        String priceStr = q != null ? formatQuote(ledgerSupplier.get(), q) : "0";
        String overflow = res.escrowedItems() > 0
                ? rawFmt(player, "shop.overflow-escrow", "count", res.escrowedItems())
                : "";
        messages.send(player, buy ? "shop.buy-success" : "shop.sell-success",
                ShopMessages.tag("qty", res.actualQuantity()),
                ShopMessages.tag("price", priceStr),
                ShopMessages.parsedTag("overflow", overflow));
    }

    long estimateServerBuyMinor(ItemStack stack) {
        for (ShopDsl.ProductSpec p : market.catalog().findMatching(stack)) {
            if (p.canBuy()) {
                TradeQuote q = pipeline.quoteServerProduct(p, TradeSide.BUY, TxChannel.MANUAL_GUI, null, 1, true);
                if (q != null && q.netMinor() > 0L) return q.netMinor();
            }
        }
        return 0L;
    }

    static String formatQuote(@Nullable EconomyLedgerService ledger, TradeQuote quote) {
        if (quote.currencyLegs().isEmpty()) return fmtCurrency(ledger, quote.currency().key(), quote.netMinor());
        return quote.currencyLegs().entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().key()))
                .map(entry -> fmtCurrency(ledger, entry.getKey().key(), entry.getValue()))
                .collect(java.util.stream.Collectors.joining(" + "));
    }

    static String fmtCurrency(@Nullable EconomyLedgerService ledger, String key, long minor) {
        if (ledger != null) {
            CurrencySpec spec = ledger.currencies().find(key).orElse(null);
            if (spec != null) return spec.symbol() + MoneyMath128.formatMinor(minor, spec.scale());
        }
        return MoneyMath128.formatMinor(minor, 2) + " " + key;
    }

    static int currencyScale(@Nullable EconomyLedgerService ledger, String key) {
        if (ledger != null) {
            CurrencySpec spec = ledger.currencies().find(key).orElse(null);
            if (spec != null) return spec.scale();
        }
        return 2;
    }

    static String resolvePlayerName(UUID uuid) {
        if (Bukkit.getServer() == null) return uuid.toString().substring(0, 8);
        PlayerIdentityCache cache = AetherServices.find(PlayerIdentityCache.class);
        if (cache != null) {
            return cache.nameOrShortUuid(uuid);
        }
        OfflinePlayer op = Bukkit.getOfflinePlayer(uuid);
        String name = op.getName();
        return (name != null && !name.isBlank()) ? name : uuid.toString().substring(0, 8);
    }

    String resolveShopTitle(Player viewer, ShopDsl.ShopSpec shop) {
        return com.aether.shop.plugin.emc.EmcCatalog.SHOP.equals(shop.shopId())
                ? messages.raw(viewer, "ui-menus.emc.hub-title")
                : shop.titleMiniMessage();
    }

    String resolveShopDesc(Player viewer, ShopDsl.ShopSpec shop) {
        if (com.aether.shop.plugin.emc.EmcCatalog.SHOP.equals(shop.shopId())) {
            return messages.raw(viewer, "ui-menus.emc.hub-desc");
        }
        return shop.description().isEmpty()
                ? messages.raw(viewer, "ui-menus.hub.default-desc")
                : String.join("\n", shop.description());
    }

    String resolvePromoLabel(Player viewer, MarketService.ActivePromotion promo) {
        return (promo.label() == null || promo.label().isBlank())
                ? messages.raw(viewer, "promo.default-label")
                : promo.label();
    }

    String localizeSort(Player viewer, String sortMode) {
        if (sortMode == null) return "";
        String key = switch (sortMode.toUpperCase(Locale.ROOT)) {
            case "PRICE_ASC" -> "common.sort-modes.price-asc";
            case "PRICE_DESC" -> "common.sort-modes.price-desc";
            case "STOCK_DESC" -> "common.sort-modes.stock-desc";
            case "ENDING_SOON" -> "common.sort-modes.ending-soon";
            case "PREMIUM_ASC" -> "common.sort-modes.premium-asc";
            case "NEWEST" -> "common.sort-modes.newest";
            case "QTY_DESC" -> "common.sort-modes.qty-desc";
            default -> null;
        };
        if (key == null) return sortMode;
        String text = messages.raw(viewer, key);
        return text.isEmpty() ? sortMode : text;
    }

    String localizeFilter(Player viewer, String category) {
        String key = switch (category.toUpperCase(Locale.ROOT)) {
            case "SELL" -> "common.filters.sell";
            case "BUY" -> "common.filters.buy";
            case "BIN" -> "common.filters.bin";
            case "BID" -> "common.filters.bid";
            default -> null;
        };
        if (key == null) return category;
        String text = messages.raw(viewer, key);
        return text.isEmpty() ? category : text;
    }

    String localizeModFilter(Player viewer, String filter) {
        String key = switch (filter.toUpperCase(Locale.ROOT)) {
            case "PSHOP" -> "common.filters.pshop";
            case "AUCTION" -> "common.filters.auction";
            case "BUYORDER" -> "common.filters.buyorder";
            default -> "common.all";
        };
        String text = messages.raw(viewer, key);
        return text.isEmpty() ? filter : text;
    }

    String rawFmt(Player viewer, String key, Object... pairs) {
        String text = messages.raw(viewer, key);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            text = text.replace("{" + pairs[i] + "}", String.valueOf(pairs[i + 1]));
        }
        return text;
    }

    static String mmEscape(@Nullable String s) {
        return s == null ? "" : s.replace("<", "\\<");
    }

    static Material resolveMaterialFromItemKey(String key) {
        if (key == null) return Material.PAPER;
        String clean = key.replace("m:minecraft:", "").replace("v:minecraft:", "").toUpperCase(Locale.ROOT);
        Material m = Material.matchMaterial(clean);
        return m != null ? m : Material.PAPER;
    }
}
