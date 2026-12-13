package com.aether.shop.plugin.ui;

import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.EconomyReports;
import com.aether.economy.ledger.TxChannel;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuModule;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopTables;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * Declarative {@link MenuModule} registering all AetherShop {@link MenuDataSource} providers.
 */
final class ShopMenuDataSources implements MenuModule {

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    private final ShopMenus menus;
    private final MarketService market;
    private final PlayerShopService playerShops;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final AdminShopEditor adminEditor;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final ShopMenuFormatting fmt;

    ShopMenuDataSources(
            ShopMenus menus,
            MarketService market,
            PlayerShopService playerShops,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            EscrowService escrow,
            AdminShopEditor adminEditor,
            ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier,
            ShopMenuFormatting fmt
    ) {
        this.menus = menus;
        this.market = market;
        this.playerShops = playerShops;
        this.auctions = auctions;
        this.buyOrders = buyOrders;
        this.escrow = escrow;
        this.adminEditor = adminEditor;
        this.messages = messages;
        this.ledgerSupplier = ledgerSupplier;
        this.fmt = fmt;
    }

    @Override
    public void register(MenuRegistry reg) {
        reg.registerDataSource("shop:categories", MenuDataSource.<ShopDsl.ShopSpec>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> market.catalog().shops().values().stream()
                        .filter(s -> s.permission() == null || viewer.hasPermission(s.permission()))
                        .sorted(Comparator.comparingInt(ShopDsl.ShopSpec::sortOrder))
                        .toList()),
                (viewer, session, shop) -> EntryData.builder(session)
                        .prototype(new ItemStack(shop.iconMaterial()))
                        .attr(ShopMenus.KEY_SHOP_ID, shop.shopId())
                        .parsedVar("shop_title", fmt.resolveShopTitle(viewer, shop))
                        .parsedVar("shop_desc", fmt.resolveShopDesc(viewer, shop))
                        .var("product_count", shop.products().size())
                        .parsedVar("shop_type", messages.raw(viewer, shop.rotations().isEmpty() ? "ui-menus.hub.type-dynamic" : "ui-menus.hub.type-black-market"))
                        .build()
        ));

        reg.registerDataSource("shop:products", MenuDataSource.<ShopDsl.ProductSpec>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> visibleProductsFor(session.get(ShopMenus.KEY_SHOP_ID))),
                (viewer, session, prod) -> {
                    ShopDsl.ShopSpec shop = market.catalog().shops().get(prod.shopId());
                    TxChannel ch = (shop != null && !shop.rotations().isEmpty()) ? TxChannel.BLACK_MARKET : TxChannel.MANUAL_GUI;
                    boolean editing = viewer.hasPermission("aethershop.admin") && adminEditor.isInEditMode(viewer.getUniqueId());
                    String loreBlock = fmt.buildProductLoreBlock(viewer, prod, ch, editing);
                    return EntryData.builder(session)
                            .prototype(prod.displayItem().createStack())
                            .attr(ShopMenus.KEY_PRODUCT, prod)
                            .parsedVar("product_lore", loreBlock)
                            .build();
                }
        ));

        for (String tab : ShopMenus.EMC_TABS) {
            reg.registerDataSource("emc:" + tab, MenuDataSource.<ShopDsl.ProductSpec>ofSignal(
                    (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> emcProducts(tab, session.get(ShopMenus.KEY_EMC_SEARCH), viewer)),
                    (viewer, session, product) -> EntryData.builder(session)
                            .prototype(product.displayItem().createStack())
                            .attr(ShopMenus.KEY_PRODUCT, product)
                            .parsedVar("product_lore", fmt.buildProductLoreBlock(viewer, product, TxChannel.MANUAL_GUI, false))
                            .build()));
        }
        reg.registerDataSource("admin:emc", MenuDataSource.<ShopMenuFormatting.AdminEmcCard>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> fmt.buildAdminEmcCards(viewer, menus.stateOf(viewer).adminEmcView)),
                (viewer, session, card) -> EntryData.builder(session)
                        .prototype(card.icon())
                        .attr(ShopMenus.KEY_EMC_ADVICE, card.key())
                        .parsedVar("emc_card_title", card.title())
                        .parsedVar("emc_card_lore", card.lore())
                        .build()));

        reg.registerDataSource("shop:contracts", MenuDataSource.<MarketService.ActiveContract>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    long now = System.currentTimeMillis();
                    return market.activeContracts().values().stream().filter(c -> c.expiresAtMs() > now).toList();
                }),
                (viewer, session, c) -> {
                    long now = System.currentTimeMillis();
                    long remH = Math.max(0L, (c.expiresAtMs() - now) / 3_600_000L);
                    long remM = Math.max(0L, ((c.expiresAtMs() - now) % 3_600_000L) / 60_000L);
                    Material mat = ShopMenuFormatting.resolveMaterialFromItemKey(c.itemKey());
                    String extra = (c.extraCurrency() != null && c.extraPerUnit() > 0.0)
                            ? fmt.rawFmt(viewer, "ui-menus.contracts.extra-line",
                                    "amount", c.extraPerUnit(), "currency", ShopMenuFormatting.mmEscape(c.extraCurrency()))
                            : "";
                    return EntryData.builder(session)
                            .prototype(new ItemStack(mat))
                            .var("item_name", mat.name())
                            .var("pool_id", c.poolId())
                            .var("bonus_pct", (int) Math.round((c.bonusMultiplier() - 1.0) * 100.0))
                            .var("filled", c.quotaFilled())
                            .var("total", c.quotaTotal())
                            .var("player_quota", c.playerQuota())
                            .parsedVar("extra_line", extra)
                            .var("remaining", fmt.rawFmt(viewer, "common.time-hm", "hours", remH, "minutes", remM))
                            .build();
                }
        ));

        reg.registerDataSource("shop:pshops", MenuDataSource.<PlayerShopService.PlayerShop>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    QueryFilterState f = menus.stateOf(viewer).pshopFilter;
                    int mode = "BUY".equalsIgnoreCase(f.category()) ? PlayerShopService.MODE_BUYING
                            : ("SELL".equalsIgnoreCase(f.category()) ? PlayerShopService.MODE_SELLING : -1);
                    return playerShops.browseAll(f.searchQuery(), f.currencyKey(), mode, f.sortMode());
                }),
                (viewer, session, shop) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    boolean selling = shop.tradeMode() == PlayerShopService.MODE_SELLING;
                    String compareLine = "";
                    if (selling) {
                        long serverBuy = fmt.estimateServerBuyMinor(shop.prototype());
                        if (serverBuy > shop.unitPriceMinor() && serverBuy > 0L) {
                            int pct = (int) Math.round(((double) (serverBuy - shop.unitPriceMinor()) / serverBuy) * 100.0);
                            if (pct >= 1) compareLine = fmt.rawFmt(viewer, "ui-menus.pshop.compare-cheaper", "pct", pct);
                        }
                    }
                    return EntryData.builder(session)
                            .prototype(shop.prototype())
                            .attr(ShopMenus.KEY_PSHOP, shop)
                            .parsedVar("mode_badge", messages.raw(viewer, selling ? "ui-menus.pshop.badge-sell" : "ui-menus.pshop.badge-buy"))
                            .var("price", ShopMenuFormatting.fmtCurrency(ledger, shop.currencyKey(), shop.unitPriceMinor()))
                            .parsedVar("compare_line", compareLine)
                            .var("stock", shop.cachedStock())
                            .var("owner", ShopMenuFormatting.resolvePlayerName(shop.ownerUuid()))
                            .var("world", shop.world())
                            .var("x", shop.blockX()).var("y", shop.blockY()).var("z", shop.blockZ())
                            .build();
                }
        ));

        reg.registerDataSource("shop:auctions", MenuDataSource.<AuctionHouseService.Auction>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    ShopMenus.ViewerState vs = menus.stateOf(viewer);
                    List<AuctionHouseService.Auction> list = vs.auctionMine
                            ? auctions.activeBySeller(viewer.getUniqueId())
                            : new ArrayList<>(auctions.query(vs.auctionFilter));
                    if (!vs.auctionMine && "PREMIUM_ASC".equalsIgnoreCase(vs.auctionFilter.sortMode())) {
                        list.sort(Comparator.comparingDouble(fmt::auctionPremiumRatio));
                    }
                    return list;
                }),
                (viewer, session, a) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    boolean mine = menus.stateOf(viewer).auctionMine;
                    ItemStack proto = a.itemStack();
                    boolean previewable = ShopMenuFormatting.isPreviewableContainer(proto);
                    StringBuilder pb = new StringBuilder();
                    if (a.mode() == AuctionHouseService.MODE_BIN) {
                        pb.append(fmt.rawFmt(viewer, "ui-menus.auction.price-bin",
                                "price", ShopMenuFormatting.fmtCurrency(ledger, a.currencyKey(), a.startPrice())));
                    } else {
                        pb.append(fmt.rawFmt(viewer, "ui-menus.auction.price-bid",
                                "price", ShopMenuFormatting.fmtCurrency(ledger, a.currencyKey(), a.currentPrice()),
                                "min_bid", ShopMenuFormatting.fmtCurrency(ledger, a.currencyKey(), auctions.minimumNextBid(a))));
                        if (a.buyoutPrice() > 0L) {
                            pb.append(fmt.rawFmt(viewer, "ui-menus.auction.price-buyout",
                                    "price", ShopMenuFormatting.fmtCurrency(ledger, a.currencyKey(), a.buyoutPrice())));
                        }
                    }
                    String premiumLine = fmt.formatAuctionPremiumLine(viewer, a, proto);
                    long remMin = Math.max(1L, a.remainingMs(System.currentTimeMillis()) / 60_000L);
                    String remStr = remMin >= 60
                            ? fmt.rawFmt(viewer, "common.time-hm", "hours", remMin / 60, "minutes", remMin % 60)
                            : fmt.rawFmt(viewer, "common.time-m", "minutes", remMin);
                    String actionHint = messages.raw(viewer, mine
                            ? "ui-menus.auction.hint-cancel"
                            : (a.mode() == AuctionHouseService.MODE_BIN ? "ui-menus.auction.hint-buy" : "ui-menus.auction.hint-bid"));
                    String previewHint = previewable ? messages.raw(viewer, "ui-menus.auction.hint-preview") : "";
                    return EntryData.builder(session)
                            .prototype(proto)
                            .attr(ShopMenus.KEY_AUCTION, a)
                            .parsedVar("price_block", pb.toString())
                            .parsedVar("premium_line", premiumLine)
                            .var("remaining", remStr)
                            .parsedVar("action_hint", actionHint)
                            .parsedVar("preview_hint", previewHint)
                            .build();
                }
        ));

        reg.registerDataSource("shop:buyorders", MenuDataSource.<BuyOrderService.BuyOrder>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    ShopMenus.ViewerState vs = menus.stateOf(viewer);
                    return vs.orderMine ? buyOrders.activeByBuyer(viewer.getUniqueId()) : buyOrders.query(vs.orderFilter);
                }),
                (viewer, session, o) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    boolean mine = menus.stateOf(viewer).orderMine;
                    return EntryData.builder(session)
                            .prototype(o.prototype())
                            .attr(ShopMenus.KEY_BUYORDER, o)
                            .var("price", ShopMenuFormatting.fmtCurrency(ledger, o.currencyKey(), o.unitPriceMinor()))
                            .var("remaining", o.qtyRemaining())
                            .var("total", o.qtyTotal())
                            .var("escrow", ShopMenuFormatting.fmtCurrency(ledger, o.currencyKey(), o.escrowRemaining()))
                            .parsedVar("action_hint", messages.raw(viewer, mine
                                    ? "ui-menus.buyorder.hint-cancel"
                                    : "ui-menus.buyorder.hint-fill"))
                            .build();
                }
        ));

        reg.registerDataSource("shop:escrow", MenuDataSource.<ShopTables.EscrowRow>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> escrow.pendingFor(viewer.getUniqueId())),
                (viewer, session, r) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    ItemStack proto = (r.kind() == EscrowService.KIND_ITEM && r.itemBytes() != null && r.itemBytes().length > 0)
                            ? ItemStack.deserializeBytes(r.itemBytes())
                            : new ItemStack(Material.GOLD_NUGGET);
                    String amtLabel = r.kind() == EscrowService.KIND_ITEM
                            ? "x" + r.itemQty()
                            : ShopMenuFormatting.fmtCurrency(ledger, r.currencyKey() != null ? r.currencyKey() : market.activeCurrencyId(), r.amountMinor());
                    return EntryData.builder(session)
                            .prototype(proto)
                            .attr(ShopMenus.KEY_ESCROW, r)
                            .var("amount_label", amtLabel)
                            .var("source_tag", r.sourceTag())
                            .build();
                }
        ));

        reg.registerDataSource("shop:trends", MenuDataSource.<LiquidityPool>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    List<LiquidityPool> list = new ArrayList<>(market.pools().values());
                    list.sort(Comparator.comparingDouble((LiquidityPool p) -> Math.abs(
                            market.poolSnapshot(p.id()).map(s -> s.changePercent24h()).orElse(0.0))).reversed());
                    return list;
                }),
                (viewer, session, pool) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    String currKey = market.poolCurrencyKey(pool.id());
                    long now = System.currentTimeMillis();
                    int scale = ShopMenuFormatting.currencyScale(ledger, currKey);
                    long buy = pool.unitBuyMinor(1.0, scale, now);
                    long sell = pool.unitSellMinor(1.0, scale, now);
                    double pct = market.poolSnapshot(pool.id()).map(s -> s.changePercent24h()).orElse(0.0);
                    String badge = pct > 0.1 ? String.format(Locale.ROOT, "<red>▲ +%.1f%%", pct)
                            : (pct < -0.1 ? String.format(Locale.ROOT, "<green>▼ %.1f%%", pct) : "<gray>● 0.0%");
                    var promo = market.activePromotions().get(pool.id());
                    String promoLine = (promo != null && promo.isActive(now))
                            ? fmt.rawFmt(viewer, "ui-menus.history.promo-line",
                                    "pct", (int) Math.round(promo.buyDiscountRate() * 100.0),
                                    "label", ShopMenuFormatting.mmEscape(fmt.resolvePromoLabel(viewer, promo)))
                            : "";
                    return EntryData.builder(session)
                            .var("pool_id", pool.id())
                            .parsedVar("change_badge", badge)
                            .var("buy_price", ShopMenuFormatting.fmtCurrency(ledger, currKey, buy))
                            .var("sell_price", ShopMenuFormatting.fmtCurrency(ledger, currKey, sell))
                            .var("sparkline", market.renderSparkline(pool.id(), 24))
                            .var("stock", Math.round(pool.effectiveStock(now)))
                            .var("median", Math.round(pool.effectiveMedian()))
                            .parsedVar("promo_line", promoLine)
                            .build();
                }
        ));

        reg.registerDataSource("shop:history", MenuDataSource.<EconomyReports.LedgerEntry>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    List<EconomyReports.LedgerEntry> h = session.get(ShopMenus.KEY_HISTORY_LIST);
                    if (h == null) return List.of();
                    synchronized (h) { return List.copyOf(h); }
                }),
                (viewer, session, entry) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    String currKey = entry.currency().key();
                    String sign = entry.deltaMinor() >= 0L ? "<green>+" : "<red>-";
                    return EntryData.builder(session)
                            .parsedVar("channel_badge", "<aqua>[" + entry.channel().name() + "]")
                            .parsedVar("delta_str", sign + ShopMenuFormatting.fmtCurrency(ledger, currKey, Math.abs(entry.deltaMinor())))
                            .var("time_str", TIME_FMT.format(Instant.ofEpochMilli(entry.timestampMs())))
                            .var("balance_after", ShopMenuFormatting.fmtCurrency(ledger, currKey, entry.balanceAfterMinor()))
                            .var("note", entry.note() != null ? entry.note() : "-")
                            .build();
                }
        ));

        reg.registerDataSource("shop:preview_contents", MenuDataSource.<ItemStack>ofList(
                (viewer, session) -> {
                    List<ItemStack> items = session.get(ShopMenus.KEY_PREVIEW_ITEMS);
                    return items != null ? items : List.of();
                },
                (viewer, session, item) -> EntryData.builder(session).prototype(item.clone()).build()
        ));

        reg.registerDataSource("admin:shops", MenuDataSource.<ShopDsl.ShopSpec>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> market.catalog().shops().values().stream()
                        .filter(s -> !com.aether.shop.plugin.emc.EmcCatalog.SHOP.equals(s.shopId()))
                        .toList()),
                (viewer, session, shop) -> EntryData.builder(session)
                        .prototype(new ItemStack(shop.iconMaterial()))
                        .attr(ShopMenus.KEY_SHOP_ID, shop.shopId())
                        .parsedVar("shop_title", fmt.resolveShopTitle(viewer, shop))
                        .var("shop_id", shop.shopId())
                        .var("product_count", shop.products().size())
                        .var("rows", shop.rows())
                        .build()
        ));

        reg.registerDataSource("admin:products", MenuDataSource.<ShopDsl.ProductSpec>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> {
                    String sid = menus.stateOf(viewer).adminSelectedShop;
                    ShopDsl.ShopSpec shop = market.catalog().shops().get(sid);
                    if (shop == null) return List.of();
                    return shop.products().values().stream()
                            .sorted(Comparator.comparingInt(ShopDsl.ProductSpec::slot))
                            .toList();
                }),
                (viewer, session, prod) -> {
                    String src = prod.liquidityPoolId() == null
                            ? messages.raw(viewer, "ui-menus.admin.pricing-static")
                            : (prod.liquidityPoolId().startsWith("inline:")
                                    ? messages.raw(viewer, "ui-menus.admin.pricing-inline")
                                    : fmt.rawFmt(viewer, "ui-menus.admin.pricing-pool", "pool", prod.liquidityPoolId()));
                    return EntryData.builder(session)
                            .prototype(prod.displayItem().createStack())
                            .attr(ShopMenus.KEY_PRODUCT, prod)
                            .var("prod_id", prod.productId())
                            .var("slot", prod.slot())
                            .var("pricing_source", src)
                            .build();
                }
        ));

        reg.registerDataSource("admin:pools", MenuDataSource.<LiquidityPool>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> List.copyOf(market.pools().values())),
                (viewer, session, pool) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    String currKey = market.poolCurrencyKey(pool.id());
                    long now = System.currentTimeMillis();
                    int scale = ShopMenuFormatting.currencyScale(ledger, currKey);
                    var promo = market.activePromotions().get(pool.id());
                    String promoLine = (promo != null && promo.isActive(now))
                            ? fmt.rawFmt(viewer, "ui-menus.admin.pool-promo-line",
                                    "pct", (int) Math.round(promo.buyDiscountRate() * 100.0),
                                    "label", ShopMenuFormatting.mmEscape(fmt.resolvePromoLabel(viewer, promo)))
                            : "";
                    return EntryData.builder(session)
                            .attr(ShopMenus.KEY_POOL_ID, pool.id())
                            .var("pool_id", pool.id())
                            .var("curve_type", pool.spec().curve().getClass().getSimpleName())
                            .var("sparkline", market.renderSparkline(pool.id(), 24))
                            .var("buy_price", ShopMenuFormatting.fmtCurrency(ledger, currKey, pool.unitBuyMinor(1.0, scale, now)))
                            .var("sell_price", ShopMenuFormatting.fmtCurrency(ledger, currKey, pool.unitSellMinor(1.0, scale, now)))
                            .var("stock", Math.round(pool.effectiveStock(now)))
                            .var("median", Math.round(pool.effectiveMedian()))
                            .parsedVar("promo_line", promoLine)
                            .build();
                }
        ));

        reg.registerDataSource("admin:moderation", MenuDataSource.<ShopMenuFormatting.ModEntry>ofSignal(
                (viewer, session) -> ShopMenus.refreshSignal(session).map(_ -> fmt.buildModerationList(viewer, menus.stateOf(viewer).adminModFilter)),
                (viewer, session, entry) -> EntryData.builder(session)
                        .prototype(entry.icon())
                        .attr(ShopMenus.KEY_MOD_ENTRY, entry)
                        .parsedVar("mod_type", messages.raw(viewer, entry.kind().langKey()))
                        .var("owner", ShopMenuFormatting.resolvePlayerName(entry.ownerUuid()))
                        .var("price", entry.priceStr())
                        .var("detail", entry.detail())
                        .build()
        ));
    }

    private List<ShopDsl.ProductSpec> emcProducts(String tab, @Nullable String search, Player viewer) {
        var emc = market.emc();
        if (emc == null) return List.of();
        var products = new ArrayList<ShopDsl.ProductSpec>();
        for (var shop : emc.catalog().shops().values()) {
            if (shop.permission() != null && !viewer.hasPermission(shop.permission())) continue;
            for (var product : shop.products().values()) {
                String key = com.aether.shop.plugin.emc.BukkitRecipeScanner.itemKey(product.displayItem());
                String category = emc.categories().get(key);
                if (category == null) continue;
                if ("search".equals(tab)) {
                    if (search == null || search.isBlank()) continue;
                    if (search.startsWith("=")) {
                        if (key.equals(search.substring(1))) products.add(product);
                    } else if (key.contains(search) || product.productId().toLowerCase(Locale.ROOT).contains(search)
                            || product.displayItem().displayName() != null
                            && product.displayItem().displayName().toLowerCase(Locale.ROOT).contains(search)
                            || product.displayItem().provider() != null && net.kyori.adventure.text.serializer.plain
                            .PlainTextComponentSerializer.plainText().serialize(product.displayItem().createStack().displayName())
                            .toLowerCase(Locale.ROOT).contains(search)) products.add(product);
                } else if (category.equals(tab) || "custom".equals(tab) && !ShopMenus.EMC_TABS.contains(category)) {
                    products.add(product);
                }
            }
        }
        return products;
    }

    private List<ShopDsl.ProductSpec> visibleProductsFor(@Nullable String shopId) {
        if (shopId == null) return List.of();
        ShopDsl.ShopSpec shop = market.catalog().shops().get(shopId);
        if (shop == null) return List.of();
        if (shop.rotations().isEmpty()) {
            return shop.products().values().stream()
                    .sorted(Comparator.comparingInt(ShopDsl.ProductSpec::slot))
                    .toList();
        }
        List<ShopDsl.ProductSpec> out = new ArrayList<>();
        for (ShopDsl.RotationSpec rot : shop.rotations().values()) {
            var activeRot = market.activeRotations().get(shop.shopId() + ":" + rot.rotationId());
            if (activeRot == null) continue;
            for (String pid : activeRot.selectedProducts()) {
                ShopDsl.ProductSpec p = shop.products().get(pid);
                if (p != null) out.add(p);
            }
        }
        return out;
    }
}
