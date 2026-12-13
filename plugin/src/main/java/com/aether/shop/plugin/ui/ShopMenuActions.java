package com.aether.shop.plugin.ui;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.gui.menu.MenuModule;
import com.aether.gui.menu.MenuRegistry;
import com.aether.item.InventoryOps;
import com.aether.item.ItemSignature;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopTables;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.text.AetherText;
import com.aether.text.TagArgs;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Declarative {@link MenuModule} registering all AetherShop click actions and native GUI dialogs.
 */
final class ShopMenuActions implements MenuModule {

    private final ShopMenus menus;
    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final PlayerShopService playerShops;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final SellBasketService sellBasket;
    private final AdminShopEditor adminEditor;
    private final ShopMessages messages;
    private final ShopDialogHost dialogs;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Runnable reloadPluginCallback;
    private final ShopMenuFormatting fmt;

    ShopMenuActions(
            ShopMenus menus,
            MarketService market,
            TransactionPipeline pipeline,
            PlayerShopService playerShops,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            EscrowService escrow,
            SellBasketService sellBasket,
            AdminShopEditor adminEditor,
            ShopMessages messages,
            ShopDialogHost dialogs,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Runnable reloadPluginCallback,
            ShopMenuFormatting fmt
    ) {
        this.menus = menus;
        this.market = market;
        this.pipeline = pipeline;
        this.playerShops = playerShops;
        this.auctions = auctions;
        this.buyOrders = buyOrders;
        this.escrow = escrow;
        this.sellBasket = sellBasket;
        this.adminEditor = adminEditor;
        this.messages = messages;
        this.dialogs = dialogs;
        this.ledgerSupplier = ledgerSupplier;
        this.reloadPluginCallback = reloadPluginCallback;
        this.fmt = fmt;
    }

    @Override
    public void register(MenuRegistry reg) {
        reg.registerAction("open-hub", ctx -> { menus.openHub(ctx.player()); });
        reg.registerAction("open-server-shop", ctx -> {
            String sid = ctx.get(ShopMenus.KEY_SHOP_ID);
            if (sid != null) menus.openServerShop(ctx.player(), sid);
        });
        reg.registerAction("open-basket", ctx -> { sellBasket.open(ctx.player()); });
        reg.registerAction("open-contracts", ctx -> { menus.openContracts(ctx.player()); });
        reg.registerAction("open-pshops", ctx -> { menus.openPlayerShopBrowser(ctx.player(), menus.stateOf(ctx.player()).pshopFilter); });
        reg.registerAction("open-auctions", ctx -> { menus.openAuctionBrowser(ctx.player(), menus.stateOf(ctx.player()).auctionFilter, false); });
        reg.registerAction("open-buyorders", ctx -> { menus.openBuyOrderBrowser(ctx.player(), menus.stateOf(ctx.player()).orderFilter, false); });
        reg.registerAction("open-escrow", ctx -> { menus.openEscrowMailbox(ctx.player()); });
        reg.registerAction("open-history", ctx -> { menus.openHistoryAndTrends(ctx.player(), "trends"); });
        reg.registerAction("open-admin", ctx -> { menus.openAdminWorkbench(ctx.player(), null, "shops"); });
        reg.registerAction("open-admin-shop", ctx -> { menus.openAdminWorkbench(ctx.player(), ctx.get(ShopMenus.KEY_SHOP_ID), "products"); });

        reg.registerAction("product-click", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(ShopMenus.KEY_PRODUCT);
            if (prod == null) return;
            Player player = ctx.player();
            if (!"emc".equals(prod.shopId()) && player.hasPermission("aethershop.admin")
                    && adminEditor.isInEditMode(player.getUniqueId())) {
                player.closeInventory();
                adminEditor.openProductEditor(player, prod);
                return;
            }
            ShopDsl.ShopSpec shop = market.catalog().shops().get(prod.shopId());
            TxChannel ch = (shop != null && !shop.rotations().isEmpty()) ? TxChannel.BLACK_MARKET : TxChannel.MANUAL_GUI;
            String kind = ctx.arg(0, "LEFT").toUpperCase(Locale.ROOT);
            switch (kind) {
                case "LEFT" -> {
                    fmt.reportTradeResult(player, pipeline.executeServerTrade(player, prod, TradeSide.BUY, ch, 1), true);
                    ShopMenus.bumpSession(ctx);
                }
                case "SHIFT_LEFT" -> {
                    if ("emc".equals(ctx.get(ShopMenus.KEY_SHOP_ID))) {
                        fmt.reportTradeResult(player, pipeline.executeServerTrade(player, prod, TradeSide.BUY, ch, 64), true);
                        ShopMenus.bumpSession(ctx);
                    } else openProductQuantityDialog(player, prod, ch, TradeSide.BUY, ctx.get(ShopMenus.KEY_SHOP_ID), null);
                }
                case "DROP" -> {
                    String retShop = ctx.get(ShopMenus.KEY_SHOP_ID);
                    String retTab = "emc".equals(retShop) ? (market.emc() != null ? market.emc().categories().getOrDefault(
                            com.aether.shop.plugin.emc.BukkitRecipeScanner.itemKey(prod.displayItem()), "atoms") : "atoms") : null;
                    openProductQuantityDialog(player, prod, ch, prod.canBuy() ? TradeSide.BUY : TradeSide.SELL, retShop, retTab);
                }
                case "MIDDLE" -> {
                    var priced = market.composition(prod, System.currentTimeMillis());
                    if (priced != null && !priced.units().isEmpty()) sendPoolTrend(player, priced.units().keySet().iterator().next());
                    else if (prod.liquidityPoolId() != null) sendPoolTrend(player, prod.liquidityPoolId());
                }
                case "RIGHT" -> {
                    fmt.reportTradeResult(player, pipeline.executeServerTrade(player, prod, TradeSide.SELL, ch, 1), false);
                    ShopMenus.bumpSession(ctx);
                }
                case "SHIFT_RIGHT" -> {
                    fmt.reportTradeResult(player, pipeline.executeMaxSell(player, prod, ch), false);
                    ShopMenus.bumpSession(ctx);
                }
            }
        });

        reg.registerAction("pshop-tp", ctx -> {
            PlayerShopService.PlayerShop shop = ctx.get(ShopMenus.KEY_PSHOP);
            if (shop != null) menus.teleportToPlayerShop(ctx.player(), shop);
        });

        reg.registerAction("auction-click", ctx -> {
            AuctionHouseService.Auction a = ctx.get(ShopMenus.KEY_AUCTION);
            if (a == null) return;
            Player p = ctx.player();
            String side = ctx.arg(0, "LEFT");
            if ("RIGHT".equalsIgnoreCase(side) && ShopMenuFormatting.isPreviewableContainer(a.itemStack())) {
                menus.openContainerPreview(p, a.itemStack());
                return;
            }
            if (menus.stateOf(p).auctionMine) {
                var res = auctions.cancelListing(p.getUniqueId(), a.auctionId(), p.hasPermission("aethershop.admin"));
                if (res.success()) messages.send(p, "auction.cancelled");
                else messages.sendArgs(p, "auction.cancel-failed", "code", res.code());
                ShopMenus.bumpSession(ctx);
                return;
            }
            if (a.mode() == AuctionHouseService.MODE_BIN) {
                var res = auctions.buyNow(p.getUniqueId(), a.auctionId());
                if (res.success()) messages.send(p, "auction.bought");
                else messages.sendArgs(p, "auction.buy-failed", "code", res.code());
                ShopMenus.bumpSession(ctx);
            } else {
                openBidDialog(p, a);
            }
        });

        reg.registerAction("auction-create-dialog", ctx -> { openCreateAuctionDialog(ctx.player()); });

        reg.registerAction("buyorder-click", ctx -> {
            BuyOrderService.BuyOrder o = ctx.get(ShopMenus.KEY_BUYORDER);
            if (o == null) return;
            Player p = ctx.player();
            if (menus.stateOf(p).orderMine) {
                var res = buyOrders.cancelOrder(p.getUniqueId(), o.orderId(), p.hasPermission("aethershop.admin"));
                if (res.success()) messages.send(p, "buyorder.cancelled");
                else messages.sendArgs(p, "buyorder.cancel-failed", "code", res.code());
                ShopMenus.bumpSession(ctx);
            } else {
                fillOrderFromInventory(p, o);
                ShopMenus.bumpSession(ctx);
            }
        });

        reg.registerAction("buyorder-create-dialog", ctx -> { openCreateBuyOrderDialog(ctx.player()); });

        reg.registerAction("escrow-claim-one", ctx -> {
            ShopTables.EscrowRow r = ctx.get(ShopMenus.KEY_ESCROW);
            if (r == null) return;
            boolean ok = escrow.claimOne(ctx.player(), r.escrowId(), ledgerSupplier.get());
            messages.send(ctx.player(), ok ? "escrow.claimed-one" : "escrow.inventory-full");
            ShopMenus.bumpSession(ctx);
        });

        reg.registerAction("escrow-claim-all", ctx -> {
            var out = escrow.claimAll(ctx.player(), ledgerSupplier.get());
            messages.sendArgs(ctx.player(), "escrow.claimed-all",
                    "items", out.claimedItems(),
                    "currencies", out.claimedCurrenciesCount(),
                    "remaining", out.remainingEntries());
            ShopMenus.bumpSession(ctx);
        });

        registerFilterActions(reg);
        registerAdminActions(reg);
    }

    private void registerFilterActions(MenuRegistry reg) {
        reg.registerAction("filter-search", ctx -> {
            String target = ctx.arg(0, "pshop");
            Player p = ctx.player();
            ShopMenus.ViewerState st = menus.stateOf(p);
            String cur = switch (target) {
                case "auction" -> st.auctionFilter.searchQuery();
                case "buyorder" -> st.orderFilter.searchQuery();
                default -> st.pshopFilter.searchQuery();
            };
            dialogs.open(p, "filter_search", Map.of("initial", cur == null ? "" : cur), null,
                    form -> {
                        String q = form.submission().require("query", String.class);
                        switch (target) {
                            case "auction" -> menus.openAuctionBrowser(p, st.auctionFilter.withSearch(q), st.auctionMine);
                            case "buyorder" -> menus.openBuyOrderBrowser(p, st.orderFilter.withSearch(q), st.orderMine);
                            default -> menus.openPlayerShopBrowser(p, st.pshopFilter.withSearch(q));
                        }
                    }
            );
        });

        reg.registerAction("filter-cat", ctx -> {
            String target = ctx.arg(0, "pshop");
            ShopMenus.ViewerState st = menus.stateOf(ctx.player());
            if ("auction".equals(target)) {
                String c = st.auctionFilter.category();
                st.auctionFilter = st.auctionFilter.withCategory(c == null ? "BIN" : ("BIN".equals(c) ? "BID" : null));
            } else {
                String c = st.pshopFilter.category();
                st.pshopFilter = st.pshopFilter.withCategory(c == null ? "SELL" : ("SELL".equals(c) ? "BUY" : null));
            }
            ShopMenus.bumpSession(ctx);
        });

        reg.registerAction("filter-sort", ctx -> {
            String target = ctx.arg(0, "pshop");
            ShopMenus.ViewerState st = menus.stateOf(ctx.player());
            switch (target) {
                case "auction" -> {
                    String next = switch (st.auctionFilter.sortMode()) {
                        case "PRICE_ASC" -> "PRICE_DESC";
                        case "PRICE_DESC" -> "ENDING_SOON";
                        case "ENDING_SOON" -> "PREMIUM_ASC";
                        case "PREMIUM_ASC" -> "NEWEST";
                        default -> "PRICE_ASC";
                    };
                    st.auctionFilter = st.auctionFilter.withSort(next);
                }
                case "buyorder" -> {
                    String next = "PRICE_DESC".equals(st.orderFilter.sortMode()) ? "QTY_DESC" : "PRICE_DESC";
                    st.orderFilter = st.orderFilter.withSort(next);
                }
                default -> {
                    String next = switch (st.pshopFilter.sortMode()) {
                        case "PRICE_ASC" -> "PRICE_DESC";
                        case "PRICE_DESC" -> "STOCK_DESC";
                        default -> "PRICE_ASC";
                    };
                    st.pshopFilter = st.pshopFilter.withSort(next);
                }
            }
            ShopMenus.bumpSession(ctx);
        });

        reg.registerAction("filter-mine", ctx -> {
            String target = ctx.arg(0, "auction");
            ShopMenus.ViewerState st = menus.stateOf(ctx.player());
            if ("buyorder".equals(target)) st.orderMine = !st.orderMine;
            else st.auctionMine = !st.auctionMine;
            ShopMenus.bumpSession(ctx);
        });
    }

    private void registerAdminActions(MenuRegistry reg) {
        reg.registerAction("admin-select-shop", ctx -> {
            String sid = ctx.get(ShopMenus.KEY_SHOP_ID);
            if (sid != null) menus.openAdminWorkbench(ctx.player(), sid, "products");
        });
        reg.registerAction("admin-create-shop", ctx -> {
            adminEditor.openCreateShopDialog(ctx.player(), () -> menus.openAdminWorkbench(ctx.player(), null, "shops"));
        });
        reg.registerAction("admin-delete-shop", ctx -> {
            String sid = ctx.get(ShopMenus.KEY_SHOP_ID);
            if (sid != null) adminEditor.deleteShop(ctx.player(), sid, () -> menus.openAdminWorkbench(ctx.player(), null, "shops"));
        });
        reg.registerAction("admin-add-hand-product", ctx -> {
            Player p = ctx.player();
            String sid = menus.stateOf(p).adminSelectedShop;
            ItemStack hand = p.getInventory().getItemInMainHand();
            adminEditor.openAddProductDialog(p, sid, hand, () -> menus.openAdminWorkbench(p, sid, "products"));
        });
        reg.registerAction("admin-edit-product", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(ShopMenus.KEY_PRODUCT);
            if (prod != null) adminEditor.openProductEditor(ctx.player(), prod);
        });
        reg.registerAction("admin-move-product", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(ShopMenus.KEY_PRODUCT);
            if (prod != null) adminEditor.openMoveSlotDialog(ctx.player(), prod, () -> menus.openAdminWorkbench(ctx.player(), prod.shopId(), "products"));
        });
        reg.registerAction("admin-remove-product", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(ShopMenus.KEY_PRODUCT);
            if (prod != null) adminEditor.removeProduct(ctx.player(), prod.shopId(), prod.productId(), () -> ShopMenus.bumpSession(ctx));
        });
        reg.registerAction("admin-edit-pool", ctx -> {
            String pid = ctx.get(ShopMenus.KEY_POOL_ID);
            if (pid != null) adminEditor.openPoolEditor(ctx.player(), pid, null);
        });
        reg.registerAction("admin-promo-pool", ctx -> {
            String pid = ctx.get(ShopMenus.KEY_POOL_ID);
            if (pid != null) adminEditor.openPromoDialog(ctx.player(), pid, () -> ShopMenus.bumpSession(ctx));
        });
        reg.registerAction("admin-stock-pool", ctx -> {
            String pid = ctx.get(ShopMenus.KEY_POOL_ID);
            if (pid != null) adminEditor.openPoolStockDialog(ctx.player(), pid, () -> ShopMenus.bumpSession(ctx));
        });
        reg.registerAction("admin-mod-cycle", ctx -> {
            ShopMenus.ViewerState st = menus.stateOf(ctx.player());
            st.adminModFilter = switch (st.adminModFilter) {
                case "ALL" -> "PSHOP";
                case "PSHOP" -> "AUCTION";
                case "AUCTION" -> "BUYORDER";
                default -> "ALL";
            };
            ShopMenus.bumpSession(ctx);
        });
        reg.registerAction("admin-mod-remove", ctx -> {
            ShopMenuFormatting.ModEntry me = ctx.get(ShopMenus.KEY_MOD_ENTRY);
            if (me == null) return;
            Player p = ctx.player();
            switch (me.kind()) {
                case PSHOP -> playerShops.deleteShop(p, me.id(), true);
                case AUCTION -> auctions.cancelListing(p.getUniqueId(), me.id(), true);
                case BUYORDER -> buyOrders.cancelOrder(p.getUniqueId(), me.id(), true);
            }
            messages.send(p, "admin.mod-removed");
            ShopMenus.bumpSession(ctx);
        });
        reg.registerAction("emc-search", ctx -> {
            Player player = ctx.player();
            dialogs.open(player, "emc_search", Map.of(), null,
                    form -> menus.openServerShop(player, "emc", form.submission().require("query", String.class).strip().toLowerCase(Locale.ROOT)));
        });
        reg.registerAction("emc-advice", ctx -> {
            var emc = market.emc();
            String key = ctx.get(ShopMenus.KEY_EMC_ADVICE);
            if (emc == null || key == null) return;
            String view = menus.stateOf(ctx.player()).adminEmcView;
            if ("MISSING".equals(view)) {
                menus.addEmcAtom(ctx.player(), key);
            } else if ("DERIVED".equals(view)) {
                ctx.player().performCommand("ashop emc inspect " + key);
            } else {
                messages.sendArgs(ctx.player(), "emc.cut-or-blacklist-entry", "key", key);
            }
        });
        reg.registerAction("emc-detail", ctx -> {
            var emc = market.emc();
            String key = ctx.get(ShopMenus.KEY_EMC_ADVICE);
            if (emc == null || key == null) return;
            String view = menus.stateOf(ctx.player()).adminEmcView;
            if ("MISSING".equals(view)) {
                Player player = ctx.player();
                String sep = messages.raw(player, "common.list-separator");
                emc.advice().stream().filter(advice -> advice.item().equals(key)).findFirst().ifPresent(advice ->
                        messages.sendArgs(player, "emc.advice-detail",
                                "key", key,
                                "count", advice.unlocks().size(),
                                "items", String.join(sep, advice.unlocks().stream().limit(20).toList()),
                                TagArgs.parsed("more", advice.unlocks().size() > 20 ? " <dark_gray>..." : "")));
            } else {
                ctx.player().performCommand("ashop emc need " + key);
            }
        });
        reg.registerAction("admin-tab", ctx -> { menus.stateOf(ctx.player()).adminActiveTab = ctx.arg(0, "shops"); });
        reg.registerAction("emc-admin-cycle", ctx -> {
            ShopMenus.ViewerState vs = menus.stateOf(ctx.player());
            vs.adminActiveTab = "emc";
            vs.adminEmcView = switch (vs.adminEmcView) {
                case "MISSING" -> "DERIVED";
                case "DERIVED" -> "CUTS";
                default -> "MISSING";
            };
            ShopMenus.bumpSession(ctx);
        });
        reg.registerAction("emc-admin-stats", ctx -> { ctx.player().performCommand("ashop emc status"); });
        reg.registerAction("emc-rescan", ctx -> {
            market.rescanRecipes();
            messages.send(ctx.player(), "emc.rescan-scheduled");
        });
        reg.registerAction("admin-reload", ctx -> {
            reloadPluginCallback.run();
            messages.send(ctx.player(), "common.reloaded");
            ShopMenus.bumpSession(ctx);
        });
        reg.registerAction("admin-metrics", ctx -> {
            ctx.player().closeInventory();
            menus.sendMetricsReport(ctx.player());
        });
    }

    private void openCreateAuctionDialog(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            messages.send(player, "auction.hold-item");
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(ledger.currencies().primary());

        dialogs.open(player, "create_auction", Map.of("item", hand.clone(),
                "hours", market.config().auctionDefaultDurationHours(), "scale", primary.scale(),
                "cap", primary.maxBalanceMinor()), null, context -> {
                    var values = context.submission();
                    int mode = "BID".equals(values.get("mode", String.class))
                            ? AuctionHouseService.MODE_BID : AuctionHouseService.MODE_BIN;
                    long price = values.require("price", Long.class);
                    Long buyout = values.get("buyout", Long.class);
                    int hours = Math.toIntExact(values.require("hours", Long.class));
                    var res = auctions.createFromMainHand(player, mode, primary.id().key(), price, buyout == null ? 0L : buyout, hours);
                    if (res.success()) {
                        messages.sendArgs(player, "auction.created-gui", "fee", ShopMenuFormatting.fmtCurrency(ledger, primary.id().key(), res.taxMinor()));
                    } else {
                        messages.sendArgs(player, "auction.create-failed", "code", res.code());
                    }
                    menus.openAuctionBrowser(player, menus.stateOf(player).auctionFilter, false);
                }
        );
    }

    private void openCreateBuyOrderDialog(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            messages.send(player, "buyorder.hold-item-gui");
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(ledger.currencies().primary());

        dialogs.open(player, "create_buy_order", Map.of("item", hand.asOne(),
                "hours", market.config().buyOrdersDefaultDurationHours(), "currency_scale", primary.scale(),
                "price_limit", primary.maxBalanceMinor()), null, context -> {
                    var values = context.submission();
                    long price = values.require("price", Long.class);
                    int qty = Math.toIntExact(values.require("qty", Long.class));
                    int hours = Math.toIntExact(values.require("hours", Long.class));
                    var res = buyOrders.createOrder(player.getUniqueId(), hand.asOne(), primary.id().key(),
                            price, qty, hours, player.hasPermission("aethershop.admin"));
                    if (res.success()) {
                        messages.sendArgs(player, "buyorder.created", "escrow", ShopMenuFormatting.fmtCurrency(ledger, primary.id().key(), res.escrowMinor()));
                    } else {
                        messages.sendArgs(player, "buyorder.create-failed", "code", res.code());
                    }
                    menus.openBuyOrderBrowser(player, menus.stateOf(player).orderFilter, false);
                }
        );
    }

    private void openProductQuantityDialog(Player player, ShopDsl.ProductSpec prod, TxChannel ch, TradeSide defaultSide,
                                           @Nullable String returnShopId, @Nullable String returnEmcTab) {
        String retShop = returnShopId != null ? returnShopId : prod.shopId();
        Runnable reopen = () -> {
            if ("emc".equals(retShop)) menus.openServerShop(player, "emc", "", returnEmcTab != null ? returnEmcTab : "atoms");
            else menus.openServerShop(player, retShop);
        };
        dialogs.open(player, "trade_quantity", Map.of("item", prod.displayItem().createStack(),
                "two_sides", prod.canBuy() && prod.canSell(), "side", defaultSide.name(),
                "heading", dialogs.render(player, defaultSide == TradeSide.BUY
                        ? "ui-dialogs.trade-quantity.title-buy" : "ui-dialogs.trade-quantity.title-sell")),
                reopen, context -> {
                    var values = context.submission().values();
                    String actionId = context.variable("row.argument");
                    TradeSide chosenSide = defaultSide;
                    if (prod.canBuy() && prod.canSell() && values.get("side") != null) {
                        chosenSide = "SELL".equals(String.valueOf(values.get("side"))) ? TradeSide.SELL : TradeSide.BUY;
                    }
                    int qty = switch (actionId) {
                        case "q1" -> 1;
                        case "q16" -> 16;
                        case "q64" -> 64;
                        case "q256" -> 256;
                        default -> values.get("qty") instanceof Number n ? Math.max(1, n.intValue()) : 1;
                    };
                    fmt.reportTradeResult(player, pipeline.executeServerTrade(player, prod, chosenSide, ch, qty), chosenSide == TradeSide.BUY);
                    reopen.run();
                }
        );
    }

    private void openBidDialog(Player player, AuctionHouseService.Auction a) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        int scale = ShopMenuFormatting.currencyScale(ledger, a.currencyKey());
        long minBid = auctions.minimumNextBid(a);
        String minStr = MoneyMath128.formatMinor(minBid, scale);
        dialogs.open(player, "bid", Map.of("item", a.itemStack(), "minimum", minBid, "initial", minStr, "scale", scale,
                "has_buyout", a.buyoutPrice() > 0L, "buyout", MoneyMath128.formatMinor(a.buyoutPrice(), scale)),
                () -> menus.openAuctionBrowser(player, menus.stateOf(player).auctionFilter, false), context -> {
                    String actionId = context.variable("row.argument");
                    if ("buyout".equals(actionId)) {
                        var res = auctions.buyNow(player.getUniqueId(), a.auctionId());
                        if (res.success()) messages.send(player, "auction.buyout-success");
                        else messages.sendArgs(player, "auction.buyout-failed", "code", res.code());
                        menus.openAuctionBrowser(player, menus.stateOf(player).auctionFilter, false);
                        return;
                    }
                    long bidMinor = "min".equals(actionId) ? minBid : context.submission().require("bid", Long.class);
                    var res = auctions.placeBid(player.getUniqueId(), a.auctionId(), bidMinor);
                    if (res.success()) {
                        messages.sendArgs(player, "auction.bid-success",
                                TagArgs.parsed("extended", res.extended() ? messages.raw(player, "auction.bid-extended") : ""));
                    } else {
                        messages.sendArgs(player, "auction.bid-failed", "code", res.code());
                    }
                    menus.openAuctionBrowser(player, menus.stateOf(player).auctionFilter, false);
                }
        );
    }

    private void fillOrderFromInventory(Player player, BuyOrderService.BuyOrder order) {
        ItemStack proto = order.prototype();
        ItemSignature sig = BuyOrderService.canonicalOrderSignature(proto);
        int has = InventoryOps.countMatching(player.getInventory(), sig, false);
        if (has <= 0) {
            messages.send(player, "buyorder.no-matching-items");
            return;
        }
        int qty = Math.min(has, order.qtyRemaining());
        var take = InventoryOps.takeMatching(player.getInventory(), sig, qty, false);
        if (!take.success()) return;
        var report = buyOrders.fillMatching(player.getUniqueId(), proto, qty, order.currencyKey(), order.unitPriceMinor());
        int unfilled = qty - report.totalFilled();
        if (unfilled > 0) {
            int ov = InventoryOps.giveOrOverflow(player.getInventory(), proto.asOne(), unfilled);
            if (ov > 0) escrow.depositItem(player.getUniqueId(), proto.asOne(), ov, "BUY_ORDER_UNFILLED");
        }
        if (report.totalFilled() > 0) {
            long net = report.sellerNetPayouts().values().stream().mapToLong(Long::longValue).sum();
            messages.sendArgs(player, "buyorder.filled",
                    "qty", report.totalFilled(),
                    "payout", ShopMenuFormatting.fmtCurrency(ledgerSupplier.get(), order.currencyKey(), net));
        }
    }

    private void sendPoolTrend(Player viewer, String pool) {
        viewer.sendMessage(AetherText.render("<gray>" + pool + " <aqua>" + market.renderSparkline(pool, 24)));
        menus.openHistoryAndTrends(viewer, "trends");
    }
}
