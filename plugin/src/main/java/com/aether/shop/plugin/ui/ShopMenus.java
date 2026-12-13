package com.aether.shop.plugin.ui;

import com.aether.config.paper.PaperDiagnostics;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.EconomyReports;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.gui.menu.ActionContext;
import com.aether.gui.menu.AetherSignal;
import com.aether.gui.menu.ContextKey;
import com.aether.gui.menu.DeclarativeMenuHost;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.menu.MenuSession;
import com.aether.gui.menu.MutableAetherSignal;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.gui.reactive.SlotSubscriptionBus;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.config.core.ConfigManager;
import com.aether.config.paper.MessageBundle;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.hook.EcosystemBridges;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopTables;
import com.aether.shop.plugin.tx.TransactionPipeline;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Thin declarative GUI facade powering all 10 hot-reloadable AetherShop {@code menus/*.yml} screens.
 * Data sources, click actions/dialogs, and formatting helpers are cleanly decomposed into
 * {@link ShopMenuDataSources}, {@link ShopMenuActions}, and {@link ShopMenuFormatting}.
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class ShopMenus implements Listener {

    public static final List<String> DEFAULT_MENU_RESOURCES = List.of(
            "menus/hub.yml",
            "menus/server_shop.yml", "menus/emc_catalog.yml",
            "menus/contracts.yml",
            "menus/pshop_browser.yml",
            "menus/auction_house.yml",
            "menus/buy_orders.yml",
            "menus/escrow.yml",
            "menus/history.yml",
            "menus/admin_workbench.yml",
            "menus/container_preview.yml"
    );

    static final List<String> EMC_TABS = List.of("atoms", "building", "redstone", "tools", "food", "decor", "custom", "search");

    public static final List<String> SOURCE_IDS = List.of(
            "shop:categories", "shop:products", "shop:contracts", "shop:pshops",
            "shop:auctions", "shop:buyorders", "shop:escrow", "shop:trends",
            "shop:history", "shop:preview_contents",
            "admin:shops", "admin:products", "admin:pools", "admin:moderation", "admin:emc",
            "emc:atoms", "emc:building", "emc:redstone", "emc:tools", "emc:food", "emc:decor", "emc:custom", "emc:search"
    );

    public static final List<String> ACTION_IDS = List.of(
            "open-hub", "open-server-shop", "open-basket", "open-contracts",
            "open-pshops", "open-auctions", "open-buyorders", "open-escrow",
            "open-history", "open-admin", "open-admin-shop",
            "product-click", "pshop-tp", "auction-click", "auction-create-dialog",
            "buyorder-click", "buyorder-create-dialog", "escrow-claim-one", "escrow-claim-all",
            "filter-search", "filter-cat", "filter-sort", "filter-mine",
            "admin-select-shop", "admin-create-shop", "admin-delete-shop",
            "admin-add-hand-product", "admin-edit-product", "admin-move-product", "admin-remove-product",
            "admin-edit-pool", "admin-promo-pool", "admin-stock-pool",
            "admin-mod-cycle", "admin-mod-remove", "admin-tab", "emc-search", "emc-advice", "emc-detail",
            "emc-rescan", "emc-admin-cycle", "emc-admin-stats", "admin-reload", "admin-metrics"
    );

    static final ContextKey<MutableAetherSignal<Integer>> KEY_REFRESH = (ContextKey) ContextKey.of("shop:refresh", MutableAetherSignal.class);
    static final ContextKey<String> KEY_SHOP_ID = ContextKey.of("shop:shop_id", String.class);
    static final ContextKey<ShopDsl.ProductSpec> KEY_PRODUCT = ContextKey.of("shop:product", ShopDsl.ProductSpec.class);
    static final ContextKey<PlayerShopService.PlayerShop> KEY_PSHOP = ContextKey.of("shop:pshop", PlayerShopService.PlayerShop.class);
    static final ContextKey<AuctionHouseService.Auction> KEY_AUCTION = ContextKey.of("shop:auction", AuctionHouseService.Auction.class);
    static final ContextKey<BuyOrderService.BuyOrder> KEY_BUYORDER = ContextKey.of("shop:buyorder", BuyOrderService.BuyOrder.class);
    static final ContextKey<ShopTables.EscrowRow> KEY_ESCROW = ContextKey.of("shop:escrow_row", ShopTables.EscrowRow.class);
    static final ContextKey<List<ItemStack>> KEY_PREVIEW_ITEMS = (ContextKey) ContextKey.of("shop:preview_items", List.class);
    static final ContextKey<List<EconomyReports.LedgerEntry>> KEY_HISTORY_LIST = (ContextKey) ContextKey.of("shop:history_list", List.class);
    static final ContextKey<String> KEY_EMC_SEARCH = ContextKey.of("shop:emc_search", String.class);
    static final ContextKey<String> KEY_EMC_ADVICE = ContextKey.of("shop:emc_advice", String.class);
    static final ContextKey<String> KEY_POOL_ID = ContextKey.of("shop:pool_id", String.class);
    static final ContextKey<ShopMenuFormatting.ModEntry> KEY_MOD_ENTRY = ContextKey.of("shop:mod_entry", ShopMenuFormatting.ModEntry.class);

    private enum BottomMode { CLICK_TO_SEARCH, ADMIN_PICK_PRODUCT }
    private record ActiveBottomContext(BottomMode mode, @Nullable String targetShopId, @Nullable MutableAetherSignal<Integer> refreshSignal) {}

    static final class ViewerState {
        volatile QueryFilterState pshopFilter = QueryFilterState.DEFAULT;
        volatile QueryFilterState auctionFilter = QueryFilterState.DEFAULT;
        volatile boolean auctionMine = false;
        volatile QueryFilterState orderFilter = QueryFilterState.DEFAULT.withSort("PRICE_DESC");
        volatile boolean orderMine = false;
        volatile String adminSelectedShop = "";
        volatile String adminModFilter = "ALL";
        volatile String adminEmcView = "MISSING";
        volatile String adminActiveTab = "shops";
    }

    private final Plugin plugin;
    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final PlayerShopService playerShops;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final AdminShopEditor adminEditor;
    private final SlotSubscriptionBus subscriptionBus;
    private final MessageBundle messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Supplier<EconomyReports> reportsSupplier;
    private final ShopMenuFormatting fmt;

    private final DeclarativeMenuHost menuHost;
    private final ConcurrentHashMap<UUID, ViewerState> viewerStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, List<AutoCloseable>> viewerSubscriptions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, ActiveBottomContext> activeBottomContexts = new ConcurrentHashMap<>();

    public ShopMenus(
            Plugin plugin,
            MarketService market,
            TransactionPipeline pipeline,
            PlayerShopService playerShops,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            EscrowService escrow,
            SellBasketService sellBasket,
            AdminShopEditor adminEditor,
            SlotSubscriptionBus subscriptionBus,
            ConfigManager configManager,
            MessageBundle messages,
            ShopDialogHost dialogs,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Supplier<EconomyReports> reportsSupplier,
            Runnable reloadPluginCallback
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.market = Objects.requireNonNull(market, "market");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.playerShops = Objects.requireNonNull(playerShops, "playerShops");
        this.auctions = Objects.requireNonNull(auctions, "auctions");
        this.buyOrders = Objects.requireNonNull(buyOrders, "buyOrders");
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.adminEditor = Objects.requireNonNull(adminEditor, "adminEditor");
        this.subscriptionBus = Objects.requireNonNull(subscriptionBus, "subscriptionBus");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.reportsSupplier = Objects.requireNonNull(reportsSupplier, "reportsSupplier");
        Objects.requireNonNull(sellBasket, "sellBasket");
        Objects.requireNonNull(reloadPluginCallback, "reloadPluginCallback");

        this.fmt = new ShopMenuFormatting(market, pipeline, playerShops, auctions, buyOrders, messages, ledgerSupplier);
        var dataSources = new ShopMenuDataSources(this, market, playerShops, auctions, buyOrders, escrow, adminEditor, messages, ledgerSupplier, fmt);
        var actions = new ShopMenuActions(this, market, pipeline, playerShops, auctions, buyOrders, escrow, sellBasket, adminEditor, messages, dialogs, ledgerSupplier, reloadPluginCallback, fmt);

        this.menuHost = DeclarativeMenuHost.builder(plugin)
                .setupSparrowUi()
                .messages(messages, messages::resolveLocale)
                .menusDirectory(
                        plugin.getDataFolder().toPath().resolve("menus"),
                        Objects.requireNonNull(configManager, "configManager"),
                        PaperDiagnostics.resourceProvider(plugin),
                        DEFAULT_MENU_RESOURCES
                )
                .install(dataSources, actions)
                .buildAndLoad();
    }

    public static void registerForValidation(MenuRegistry registry) {
        registry.registerValidationStubs(SOURCE_IDS, ACTION_IDS);
    }

    public DeclarativeMenuHost menuHost() { return menuHost; }

    public void reloadMenus() {
        menuHost.reload();
    }

    public void openHub(Player player) {
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    sink.var("contracts_count", market.activeContracts().size());
                    sink.var("pshop_count", playerShops.totalShopCount());
                    sink.var("auction_count", auctions.activeCount());
                    sink.var("buyorder_count", buyOrders.activeCount());
                    sink.var("escrow_count", escrow.pendingCount(p.getUniqueId()));
                    sink.var("is_admin", p.hasPermission("aethershop.admin"));
                })
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        activeBottomContexts.put(player.getUniqueId(), new ActiveBottomContext(BottomMode.CLICK_TO_SEARCH, null, refresh));
        menuHost.open("hub", player, session);
    }

    public void openServerShop(Player player, String shopId) {
        openServerShop(player, shopId, "", "atoms");
    }

    void openServerShop(Player player, String shopId, String search) {
        openServerShop(player, shopId, search, search.isBlank() ? "atoms" : "search");
    }

    void openServerShop(Player player, String shopId, String search, String initialEmcTab) {
        if ("emc".equals(shopId)) market.accessRecipes();
        ShopDsl.ShopSpec shop = market.catalog().shops().get(shopId);
        if (shop == null) {
            messages.send(player, "shop.not-found", MessageBundle.unparsed("shop", shopId));
            return;
        }
        if (shop.permission() != null && !player.hasPermission(shop.permission())) {
            messages.send(player, "shop.no-permission", MessageBundle.unparsed("shop", shopId));
            return;
        }
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);

        List<AutoCloseable> subs = new ArrayList<>();
        Runnable bump = () -> refresh.set(refresh.get() + 1);
        subs.add(subscriptionBus.subscribe("shop:" + shopId, player.getUniqueId(), bump));
        if ("emc".equals(shopId)) subs.add(subscriptionBus.subscribe("emc:catalog", player.getUniqueId(), bump));
        for (ShopDsl.ProductSpec p : shop.products().values()) {
            if (p.liquidityPoolId() != null) {
                subs.add(subscriptionBus.subscribe("pool:" + p.liquidityPoolId(), player.getUniqueId(), bump));
            }
        }
        viewerSubscriptions.put(player.getUniqueId(), subs);

        String tab = (initialEmcTab != null && !initialEmcTab.isBlank()) ? initialEmcTab : (search.isBlank() ? "atoms" : "search");
        MenuSession session = MenuSession.builder()
                .attr(KEY_SHOP_ID, shopId)
                .attr(KEY_EMC_SEARCH, search)
                .initialTab(tab)
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .parsedVar("shop_title", fmt.resolveShopTitle(player, shop))
                .var("is_admin", player.hasPermission("aethershop.admin"))
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        activeBottomContexts.put(player.getUniqueId(), new ActiveBottomContext(BottomMode.CLICK_TO_SEARCH, shopId, refresh));
        String menuId = (shop.customMenuId() != null && menuHost.menuSpec(shop.customMenuId()) != null)
                ? shop.customMenuId() : "server_shop";
        menuHost.open(menuId, player, session);
    }

    public void openContracts(Player player) {
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("contracts", player, session);
    }

    public void openPlayerShopBrowser(Player player, QueryFilterState filter) {
        ViewerState st = stateOf(player);
        st.pshopFilter = filter != null ? filter : QueryFilterState.DEFAULT;
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    QueryFilterState f = stateOf(p).pshopFilter;
                    sink.var("search_label", f.searchQuery() != null ? f.searchQuery() : messages.raw(p, "common.none"));
                    sink.var("filter_label", f.category() != null ? fmt.localizeFilter(p, f.category()) : messages.raw(p, "common.all"));
                    sink.var("sort_label", fmt.localizeSort(p, f.sortMode()));
                })
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("pshop_browser", player, session);
    }

    public void openAuctionBrowser(Player player, QueryFilterState filter, boolean mineOnly) {
        ViewerState st = stateOf(player);
        st.auctionFilter = filter != null ? filter : QueryFilterState.DEFAULT;
        st.auctionMine = mineOnly;
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    ViewerState vs = stateOf(p);
                    sink.var("search_label", vs.auctionFilter.searchQuery() != null ? vs.auctionFilter.searchQuery() : messages.raw(p, "common.none"));
                    sink.var("filter_label", vs.auctionFilter.category() != null ? fmt.localizeFilter(p, vs.auctionFilter.category()) : messages.raw(p, "common.all"));
                    sink.var("sort_label", fmt.localizeSort(p, vs.auctionFilter.sortMode()));
                    sink.var("view_label", messages.raw(p, vs.auctionMine ? "ui-menus.auction.view-mine" : "ui-menus.auction.view-all"));
                })
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("auction_house", player, session);
    }

    public void openBuyOrderBrowser(Player player, QueryFilterState filter, boolean mineOnly) {
        ViewerState st = stateOf(player);
        st.orderFilter = filter != null ? filter : QueryFilterState.DEFAULT.withSort("PRICE_DESC");
        st.orderMine = mineOnly;
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    ViewerState vs = stateOf(p);
                    sink.var("search_label", vs.orderFilter.searchQuery() != null ? vs.orderFilter.searchQuery() : messages.raw(p, "common.none"));
                    sink.var("sort_label", fmt.localizeSort(p, vs.orderFilter.sortMode()));
                    sink.var("view_label", messages.raw(p, vs.orderMine ? "ui-menus.buyorder.view-mine" : "ui-menus.buyorder.view-all"));
                })
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("buy_orders", player, session);
    }

    public void openEscrowMailbox(Player player) {
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> sink.var("escrow_count", escrow.pendingCount(p.getUniqueId())))
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("escrow", player, session);
    }

    public void openHistoryAndTrends(Player player, String initialTab) {
        clearViewerSession(player.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        List<EconomyReports.LedgerEntry> holder = new ArrayList<>();
        EconomyReports reports = reportsSupplier.get();
        if (reports != null) {
            reports.playerHistory(player.getUniqueId(), 0, 45).thenAccept(entries -> {
                if (entries != null && !entries.isEmpty()) {
                    synchronized (holder) {
                        holder.clear();
                        holder.addAll(entries);
                    }
                    player.getScheduler().run(plugin, _ -> refresh.set(refresh.get() + 1), null);
                }
            });
        }
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .attr(KEY_HISTORY_LIST, holder)
                .signal(refresh)
                .initialTab(initialTab != null ? initialTab : "trends")
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("history", player, session);
    }

    public void addEmcAtom(Player admin, String key) {
        var emc = market.emc();
        var item = emc == null ? null : emc.items().get(key);
        if (item == null) return;
        String shop = stateOf(admin).adminSelectedShop;
        if (shop.isBlank() || "emc".equals(shop) || market.config().emc().exempt().contains(shop)) {
            shop = market.configuredCatalog().shops().keySet().stream()
                    .filter(id -> !"emc".equals(id) && !market.config().emc().exempt().contains(id)).findFirst().orElse("");
        }
        if (!shop.isBlank()) adminEditor.openAddProductDialog(admin, shop, item.createStack(), null);
    }

    public void openAdminWorkbench(Player admin, @Nullable String selectedShopId, @Nullable String initialTab) {
        if (!admin.hasPermission("aethershop.admin")) {
            messages.send(admin, "common.no-permission");
            return;
        }
        ViewerState st = stateOf(admin);
        if (selectedShopId != null && !selectedShopId.isBlank() && !"emc".equals(selectedShopId)) {
            st.adminSelectedShop = selectedShopId;
        } else if (st.adminSelectedShop.isBlank() || "emc".equals(st.adminSelectedShop)) {
            st.adminSelectedShop = market.catalog().shops().keySet().stream()
                    .filter(id -> !"emc".equals(id)).findFirst().orElse("");
        }

        clearViewerSession(admin.getUniqueId());
        MutableAetherSignal<Integer> refresh = AetherSignal.of(0);
        String tab = (initialTab != null && !initialTab.isBlank())
                ? initialTab
                : (selectedShopId != null ? "products" : "shops");
        st.adminActiveTab = tab;

        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .initialTab(tab)
                .liveVars((p, sink) -> {
                    ViewerState vs = stateOf(p);
                    sink.var("admin_shop", vs.adminSelectedShop.isBlank() ? messages.raw(p, "ui-menus.admin.shop-unselected") : vs.adminSelectedShop);
                    sink.var("filter_label", fmt.localizeModFilter(p, vs.adminModFilter));
                    sink.var("emc_view_label", messages.raw(p, switch (vs.adminEmcView) {
                        case "DERIVED" -> "ui-menus.admin.emc-view-derived";
                        case "CUTS" -> "ui-menus.admin.emc-view-cuts";
                        default -> "ui-menus.admin.emc-view-missing";
                    }));
                })
                .sessionEndHandler(_ -> clearViewerSession(admin.getUniqueId()))
                .build();
        viewerSubscriptions.put(admin.getUniqueId(), List.of(subscriptionBus.subscribe("emc:catalog",
                admin.getUniqueId(), () -> refresh.set(refresh.get() + 1))));
        activeBottomContexts.put(admin.getUniqueId(),
                new ActiveBottomContext(BottomMode.ADMIN_PICK_PRODUCT, st.adminSelectedShop, refresh));
        menuHost.open("admin_workbench", admin, session);
    }

    public void openContainerPreview(Player player, ItemStack containerItem) {
        List<ItemStack> contents = ShopMenuFormatting.extractContainerContents(containerItem);
        MenuSession session = MenuSession.builder()
                .attr(KEY_PREVIEW_ITEMS, contents)
                .build();
        menuHost.open("container_preview", player, session);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBottomInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        ActiveBottomContext bctx = activeBottomContexts.get(player.getUniqueId());
        if (bctx == null) return;
        int topSize = event.getView().getTopInventory().getSize();
        if (event.getRawSlot() < topSize) return;
        ItemStack clicked = event.getCurrentItem();
        if (clicked == null || clicked.getType().isAir()) return;

        event.setCancelled(true);
        if (bctx.mode() == BottomMode.ADMIN_PICK_PRODUCT && player.hasPermission("aethershop.admin")) {
            ItemStack sample = clicked.asOne();
            if (event.isRightClick() || "emc".equals(stateOf(player).adminActiveTab)) {
                String k = com.aether.shop.plugin.emc.BukkitRecipeScanner.itemKey(sample);
                if (k != null) {
                    player.getScheduler().run(plugin, _ -> player.performCommand("ashop emc need " + k), null);
                    return;
                }
            }
            String targetShop = stateOf(player).adminSelectedShop;
            if (targetShop == null || targetShop.isBlank() || "emc".equals(targetShop)) {
                messages.send(player, "admin.select-shop-first");
                return;
            }
            player.getScheduler().run(plugin, _ ->
                    adminEditor.openAddProductDialog(player, targetShop, sample,
                            () -> openAdminWorkbench(player, targetShop, "products")), null);
            return;
        }

        boolean wantSell = event.isRightClick();
        ItemStack probe = clicked.asOne();
        player.getScheduler().run(plugin, _ -> handleDirectionalClickToSearch(player, probe, wantSell), null);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID id = event.getPlayer().getUniqueId();
        clearViewerSession(id);
        viewerStates.remove(id);
    }

    private void handleDirectionalClickToSearch(Player player, ItemStack item, boolean wantSell) {
        List<ShopDsl.ProductSpec> matches = market.catalog().findMatching(item);
        ShopDsl.ProductSpec best = null;
        long bestPrice = wantSell ? -1L : Long.MAX_VALUE;
        for (ShopDsl.ProductSpec prod : matches) {
            if (wantSell && !prod.canSell()) continue;
            if (!wantSell && !prod.canBuy()) continue;
            TradeQuote q = pipeline.quoteServerProduct(prod, wantSell ? TradeSide.SELL : TradeSide.BUY,
                    TxChannel.MANUAL_GUI, player.getUniqueId(), 1, true);
            if (q == null || q.netMinor() <= 0L) continue;
            if ((wantSell && q.netMinor() > bestPrice) || (!wantSell && q.netMinor() < bestPrice)) {
                bestPrice = q.netMinor();
                best = prod;
            }
        }
        if (best != null) {
            messages.send(player, wantSell ? "shop.click-search-sell" : "shop.click-search-buy",
                    MessageBundle.unparsed("shop", best.shopId()));
            if ("emc".equals(best.shopId())) openServerShop(player, best.shopId(), "=" + best.productId());
            else openServerShop(player, best.shopId());
            return;
        }
        messages.send(player, "shop.click-search-pshop");
        String matKey = item.getType().name().toLowerCase(Locale.ROOT);
        openPlayerShopBrowser(player, QueryFilterState.DEFAULT
                .withSearch(matKey)
                .withCategory(wantSell ? "BUY" : "SELL"));
    }

    public void teleportToPlayerShop(Player player, PlayerShopService.PlayerShop shop) {
        World w = Bukkit.getWorld(shop.world());
        if (w == null) return;
        Location target = new Location(w, shop.blockX() + 0.5, shop.blockY() + 1.0, shop.blockZ() + 0.5);
        if (!EcosystemBridges.canTeleportToShop(player, target)) {
            messages.send(player, "pshop.tp-blocked");
            return;
        }
        player.closeInventory();
        EcosystemBridges.teleportSafely(player, target);
        messages.send(player, "pshop.tp-success");
    }

    public void sendMetricsReport(CommandSender sender) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        EconomyReports reports = reportsSupplier.get();
        sender.sendMessage(messages.render(sender, "admin.metrics-header"));
        sender.sendMessage(messages.renderArgs(sender, "admin.metrics-counts",
                "pools", market.pools().size(),
                "pshops", playerShops.totalShopCount(),
                "auctions", auctions.activeCount(),
                "buyorders", buyOrders.activeCount()));
        if (ledger != null && reports != null) {
            CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(null);
            if (primary != null) {
                reports.snapshot(primary.id(), Instant.now().minus(24, ChronoUnit.HOURS)).thenAccept(snap -> {
                    long faucet = snap.channels().values().stream().mapToLong(f -> f.faucet().longValue()).sum();
                    long sink = snap.channels().values().stream().mapToLong(f -> f.sink().longValue()).sum();
                    long p2p = snap.channels().values().stream().mapToLong(f -> f.p2p().longValue()).sum();
                    String sym = primary.symbol();
                    int scale = primary.scale();
                    sender.sendMessage(messages.renderArgs(sender, "admin.metrics-currency",
                            "currency", primary.displayName(),
                            "supply", sym + MoneyMath128.formatMinor(snap.supply().longValue(), scale),
                            "faucet", sym + MoneyMath128.formatMinor(faucet, scale),
                            "sink", sym + MoneyMath128.formatMinor(sink, scale),
                            "p2p", sym + MoneyMath128.formatMinor(p2p, scale)));
                });
            }
        }
    }

    ViewerState stateOf(Player p) {
        return viewerStates.computeIfAbsent(p.getUniqueId(), _ -> new ViewerState());
    }

    static AetherSignal<Integer> refreshSignal(MenuSession session) {
        MutableAetherSignal<Integer> sig = session.get(KEY_REFRESH);
        return sig != null ? sig : AetherSignal.of(0);
    }

    static void bumpSession(ActionContext ctx) {
        MutableAetherSignal<Integer> sig = ctx.get(KEY_REFRESH);
        if (sig != null) sig.set(sig.get() + 1);
    }

    private void clearViewerSession(UUID playerId) {
        activeBottomContexts.remove(playerId);
        List<AutoCloseable> list = viewerSubscriptions.remove(playerId);
        if (list != null) {
            for (AutoCloseable c : list) {
                try { c.close(); } catch (Exception ignored) {}
            }
        }
    }
}
