package com.aether.shop.plugin.ui;

import com.aether.config.paper.PaperDiagnostics;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.EconomyReports;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.gui.menu.ActionContext;
import com.aether.gui.menu.ContextKey;
import com.aether.gui.menu.DeclarativeMenuHost;
import com.aether.gui.menu.EntryData;
import com.aether.gui.menu.MenuDataSource;
import com.aether.gui.menu.MenuRegistry;
import com.aether.gui.menu.MenuSession;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.gui.reactive.SlotSubscriptionBus;
import com.aether.item.InventoryOps;
import com.aether.item.ItemSignature;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.model.TradeResult;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.hook.EcosystemBridges;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopTables;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.text.AetherText;
import com.aether.text.TagArgs;
import net.momirealms.sparrow.ui.state.MutableSignal;
import net.momirealms.sparrow.ui.state.Signal;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.World;
import org.bukkit.block.ShulkerBox;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BlockStateMeta;
import org.bukkit.inventory.meta.BundleMeta;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 100% {@code AetherLib} {@link DeclarativeMenuHost} + SparrowUI + {@link ShopMessages} GUI engine
 * powering all 10 hot-reloadable {@code menus/*.yml} screens (ZERO raw {@code Bukkit.createInventory}):
 * <ul>
 *   <li>{@code hub}, {@code server_shop}, {@code contracts}, {@code pshop_browser}, {@code auction_house},
 *       {@code buy_orders}, {@code escrow}, {@code history} (Personal History + 24h Market Trends),
 *       {@code admin_workbench} (4-Tab Add/Remove/Move/Curve/Promo/Moderation Workbench),
 *       and {@code container_preview} (Shulker Box + MC 26.3 Bundle Read-Only Viewer).</li>
 * </ul>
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

    private static final List<String> EMC_TABS = List.of("atoms", "building", "redstone", "tools", "food", "decor", "custom", "search");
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

    private static final DateTimeFormatter TIME_FMT =
            DateTimeFormatter.ofPattern("MM-dd HH:mm").withZone(ZoneId.systemDefault());

    // Strongly-typed MenuSession ContextKeys
    private static final ContextKey<MutableSignal<Integer>> KEY_REFRESH = (ContextKey) ContextKey.of("shop:refresh", MutableSignal.class);
    private static final ContextKey<String> KEY_SHOP_ID = ContextKey.of("shop:shop_id", String.class);
    private static final ContextKey<ShopDsl.ProductSpec> KEY_PRODUCT = ContextKey.of("shop:product", ShopDsl.ProductSpec.class);
    private static final ContextKey<PlayerShopService.PlayerShop> KEY_PSHOP = ContextKey.of("shop:pshop", PlayerShopService.PlayerShop.class);
    private static final ContextKey<AuctionHouseService.Auction> KEY_AUCTION = ContextKey.of("shop:auction", AuctionHouseService.Auction.class);
    private static final ContextKey<BuyOrderService.BuyOrder> KEY_BUYORDER = ContextKey.of("shop:buyorder", BuyOrderService.BuyOrder.class);
    private static final ContextKey<ShopTables.EscrowRow> KEY_ESCROW = ContextKey.of("shop:escrow_row", ShopTables.EscrowRow.class);
    private static final ContextKey<List<ItemStack>> KEY_PREVIEW_ITEMS = (ContextKey) ContextKey.of("shop:preview_items", List.class);
    private static final ContextKey<List<EconomyReports.LedgerEntry>> KEY_HISTORY_LIST = (ContextKey) ContextKey.of("shop:history_list", List.class);
    private static final ContextKey<String> KEY_EMC_SEARCH = ContextKey.of("shop:emc_search", String.class);
    private static final ContextKey<String> KEY_EMC_ADVICE = ContextKey.of("shop:emc_advice", String.class);
    private static final ContextKey<String> KEY_POOL_ID = ContextKey.of("shop:pool_id", String.class);
    private static final ContextKey<ModEntry> KEY_MOD_ENTRY = ContextKey.of("shop:mod_entry", ModEntry.class);

    private enum ModKind {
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

    private record ModEntry(ModKind kind, UUID id, UUID ownerUuid, String priceStr, String detail, ItemStack icon) {}

    private enum BottomMode { CLICK_TO_SEARCH, ADMIN_PICK_PRODUCT }
    private record ActiveBottomContext(BottomMode mode, @Nullable String targetShopId, @Nullable MutableSignal<Integer> refreshSignal) {}

    private static final class ViewerState {
        volatile QueryFilterState pshopFilter = QueryFilterState.DEFAULT;
        volatile QueryFilterState auctionFilter = QueryFilterState.DEFAULT;
        volatile boolean auctionMine = false;
        volatile QueryFilterState orderFilter = QueryFilterState.DEFAULT.withSort("PRICE_DESC");
        volatile boolean orderMine = false;
        volatile String adminSelectedShop = "";
        volatile String adminModFilter = "ALL"; // ALL, PSHOP, AUCTION, BUYORDER
        volatile String adminEmcView = "MISSING"; // MISSING, DERIVED, CUTS
        volatile String adminActiveTab = "shops";
    }

    private final Plugin plugin;
    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final PlayerShopService playerShops;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final SellBasketService sellBasket;
    private final AdminShopEditor adminEditor;
    private final SlotSubscriptionBus subscriptionBus;
    private final ShopMessages messages;
    private final ShopDialogHost dialogs;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Supplier<EconomyReports> reportsSupplier;
    private final Runnable reloadPluginCallback;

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
            ShopMessages messages,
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
        this.sellBasket = Objects.requireNonNull(sellBasket, "sellBasket");
        this.adminEditor = Objects.requireNonNull(adminEditor, "adminEditor");
        this.subscriptionBus = Objects.requireNonNull(subscriptionBus, "subscriptionBus");
        this.dialogs = dialogs;
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.reportsSupplier = Objects.requireNonNull(reportsSupplier, "reportsSupplier");
        this.reloadPluginCallback = Objects.requireNonNull(reloadPluginCallback, "reloadPluginCallback");

        this.menuHost = DeclarativeMenuHost.builder(plugin)
                .setupSparrowUi()
                .messages(messages.bundle(), messages.bundle()::resolveLocale)
                .menusDirectory(
                        plugin.getDataFolder().toPath().resolve("menus"),
                        messages.configManager(),
                        PaperDiagnostics.resourceProvider(plugin),
                        DEFAULT_MENU_RESOURCES
                )
                .install(this::registerDataSources, this::registerActions)
                .buildAndLoad();
    }

    /** Headless validation helper used by JUnit 5 tests to lint all 10 declarative YAML menus. */
    public static void registerForValidation(MenuRegistry registry) {
        registry.registerValidationStubs(SOURCE_IDS, ACTION_IDS);
    }

    public DeclarativeMenuHost menuHost() { return menuHost; }

    public void reloadMenus() {
        menuHost.reload();
    }

    // ==================== Public Menu Entry Points ====================

    public void openHub(Player player) {
        clearViewerSession(player.getUniqueId());
        MutableSignal<Integer> refresh = Signal.of(0);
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

    private void openServerShop(Player player, String shopId, String search) {
        openServerShop(player, shopId, search, search.isBlank() ? "atoms" : "search");
    }

    private void openServerShop(Player player, String shopId, String search, String initialEmcTab) {
        if ("emc".equals(shopId)) market.accessRecipes();
        ShopDsl.ShopSpec shop = market.catalog().shops().get(shopId);
        if (shop == null) {
            messages.send(player, "shop.not-found", ShopMessages.tag("shop", shopId));
            return;
        }
        if (shop.permission() != null && !player.hasPermission(shop.permission())) {
            messages.send(player, "shop.no-permission", ShopMessages.tag("shop", shopId));
            return;
        }
        clearViewerSession(player.getUniqueId());
        MutableSignal<Integer> refresh = Signal.of(0);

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
                .parsedVar("shop_title", resolveShopTitle(player, shop))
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
        MutableSignal<Integer> refresh = Signal.of(0);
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
        MutableSignal<Integer> refresh = Signal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    QueryFilterState f = stateOf(p).pshopFilter;
                    sink.var("search_label", f.searchQuery() != null ? f.searchQuery() : messages.raw(p, "common.none"));
                    sink.var("filter_label", f.category() != null ? localizeFilter(p, f.category()) : messages.raw(p, "common.all"));
                    sink.var("sort_label", localizeSort(p, f.sortMode()));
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
        MutableSignal<Integer> refresh = Signal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    ViewerState vs = stateOf(p);
                    sink.var("search_label", vs.auctionFilter.searchQuery() != null ? vs.auctionFilter.searchQuery() : messages.raw(p, "common.none"));
                    sink.var("filter_label", vs.auctionFilter.category() != null ? localizeFilter(p, vs.auctionFilter.category()) : messages.raw(p, "common.all"));
                    sink.var("sort_label", localizeSort(p, vs.auctionFilter.sortMode()));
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
        MutableSignal<Integer> refresh = Signal.of(0);
        MenuSession session = MenuSession.builder()
                .attr(KEY_REFRESH, refresh)
                .signal(refresh)
                .liveVars((p, sink) -> {
                    ViewerState vs = stateOf(p);
                    sink.var("search_label", vs.orderFilter.searchQuery() != null ? vs.orderFilter.searchQuery() : messages.raw(p, "common.none"));
                    sink.var("sort_label", localizeSort(p, vs.orderFilter.sortMode()));
                    sink.var("view_label", messages.raw(p, vs.orderMine ? "ui-menus.buyorder.view-mine" : "ui-menus.buyorder.view-all"));
                })
                .sessionEndHandler(_ -> clearViewerSession(player.getUniqueId()))
                .build();
        menuHost.open("buy_orders", player, session);
    }

    public void openEscrowMailbox(Player player) {
        clearViewerSession(player.getUniqueId());
        MutableSignal<Integer> refresh = Signal.of(0);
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
        MutableSignal<Integer> refresh = Signal.of(0);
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

    /** Opens the dedicated 4-Tab Admin Workbench (Add/Remove/Move Products, Inline Curves, Promos, Moderation). */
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
        MutableSignal<Integer> refresh = Signal.of(0);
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
                    sink.var("filter_label", localizeModFilter(p, vs.adminModFilter));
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

    /** Opens read-only preview GUI for BOTH Shulker Boxes AND MC 26.3 Bundles! */
    public void openContainerPreview(Player player, ItemStack containerItem) {
        List<ItemStack> contents = extractContainerContents(containerItem);
        MenuSession session = MenuSession.builder()
                .attr(KEY_PREVIEW_ITEMS, contents)
                .build();
        menuHost.open("container_preview", player, session);
    }

    // ==================== Declarative DataSources Registration ====================

    private void registerDataSources(MenuRegistry reg) {
        // 1. Hub shop categories
        reg.registerDataSource("shop:categories", MenuDataSource.<ShopDsl.ShopSpec>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> market.catalog().shops().values().stream()
                        .filter(s -> s.permission() == null || viewer.hasPermission(s.permission()))
                        .sorted(Comparator.comparingInt(ShopDsl.ShopSpec::sortOrder))
                        .toList()),
                (viewer, session, shop) -> EntryData.builder(session)
                        .prototype(new ItemStack(shop.iconMaterial()))
                        .attr(KEY_SHOP_ID, shop.shopId())
                        .parsedVar("shop_title", resolveShopTitle(viewer, shop))
                        .parsedVar("shop_desc", resolveShopDesc(viewer, shop))
                        .var("product_count", shop.products().size())
                        .parsedVar("shop_type", messages.raw(viewer, shop.rotations().isEmpty() ? "ui-menus.hub.type-dynamic" : "ui-menus.hub.type-black-market"))
                        .build()
        ));

        // 2. ServerShop products (with live prices, 24h sparklines, promotions, AND conditional lore-hints!)
        reg.registerDataSource("shop:products", MenuDataSource.<ShopDsl.ProductSpec>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> visibleProductsFor(session.get(KEY_SHOP_ID))),
                (viewer, session, prod) -> {
                    ShopDsl.ShopSpec shop = market.catalog().shops().get(prod.shopId());
                    TxChannel ch = (shop != null && !shop.rotations().isEmpty()) ? TxChannel.BLACK_MARKET : TxChannel.MANUAL_GUI;
                    boolean editing = viewer.hasPermission("aethershop.admin") && adminEditor.isInEditMode(viewer.getUniqueId());
                    String loreBlock = buildProductLoreBlock(viewer, prod, ch, editing);
                    return EntryData.builder(session)
                            .prototype(prod.displayItem().createStack())
                            .attr(KEY_PRODUCT, prod)
                            .parsedVar("product_lore", loreBlock)
                            .build();
                }
        ));

        for (String tab : EMC_TABS) {
            reg.registerDataSource("emc:" + tab, MenuDataSource.<ShopDsl.ProductSpec>ofSignal(
                    (viewer, session) -> refreshSignal(session).map(_ -> emcProducts(tab, session.get(KEY_EMC_SEARCH), viewer)),
                    (viewer, session, product) -> EntryData.builder(session)
                            .prototype(product.displayItem().createStack())
                            .attr(KEY_PRODUCT, product)
                            .parsedVar("product_lore", buildProductLoreBlock(viewer, product, TxChannel.MANUAL_GUI, false))
                            .build()));
        }
        reg.registerDataSource("admin:emc", MenuDataSource.<AdminEmcCard>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> buildAdminEmcCards(viewer, stateOf(viewer).adminEmcView)),
                (viewer, session, card) -> EntryData.builder(session)
                        .prototype(card.icon())
                        .attr(KEY_EMC_ADVICE, card.key())
                        .parsedVar("emc_card_title", card.title())
                        .parsedVar("emc_card_lore", card.lore())
                        .build()));

        // 3. Active Demand Contracts
        reg.registerDataSource("shop:contracts", MenuDataSource.<MarketService.ActiveContract>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    long now = System.currentTimeMillis();
                    return market.activeContracts().values().stream().filter(c -> c.expiresAtMs() > now).toList();
                }),
                (viewer, session, c) -> {
                    long now = System.currentTimeMillis();
                    long remH = Math.max(0L, (c.expiresAtMs() - now) / 3_600_000L);
                    long remM = Math.max(0L, ((c.expiresAtMs() - now) % 3_600_000L) / 60_000L);
                    Material mat = resolveMaterialFromItemKey(c.itemKey());
                    String extra = (c.extraCurrency() != null && c.extraPerUnit() > 0.0)
                            ? rawFmt(viewer, "ui-menus.contracts.extra-line",
                                    "amount", c.extraPerUnit(), "currency", mmEscape(c.extraCurrency()))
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
                            .var("remaining", rawFmt(viewer, "common.time-hm", "hours", remH, "minutes", remM))
                            .build();
                }
        ));

        // 4. PlayerShop Comparison Browser
        reg.registerDataSource("shop:pshops", MenuDataSource.<PlayerShopService.PlayerShop>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    QueryFilterState f = stateOf(viewer).pshopFilter;
                    int mode = "BUY".equalsIgnoreCase(f.category()) ? PlayerShopService.MODE_BUYING
                            : ("SELL".equalsIgnoreCase(f.category()) ? PlayerShopService.MODE_SELLING : -1);
                    return playerShops.browseAll(f.searchQuery(), f.currencyKey(), mode, f.sortMode());
                }),
                (viewer, session, shop) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    boolean selling = shop.tradeMode() == PlayerShopService.MODE_SELLING;
                    String compareLine = "";
                    if (selling) {
                        long serverBuy = estimateServerBuyMinor(shop.prototype());
                        if (serverBuy > shop.unitPriceMinor() && serverBuy > 0L) {
                            int pct = (int) Math.round(((double) (serverBuy - shop.unitPriceMinor()) / serverBuy) * 100.0);
                            if (pct >= 1) compareLine = rawFmt(viewer, "ui-menus.pshop.compare-cheaper", "pct", pct);
                        }
                    }
                    return EntryData.builder(session)
                            .prototype(shop.prototype())
                            .attr(KEY_PSHOP, shop)
                            .parsedVar("mode_badge", messages.raw(viewer, selling ? "ui-menus.pshop.badge-sell" : "ui-menus.pshop.badge-buy"))
                            .var("price", fmtCurrency(ledger, shop.currencyKey(), shop.unitPriceMinor()))
                            .parsedVar("compare_line", compareLine)
                            .var("stock", shop.cachedStock())
                            .var("owner", resolvePlayerName(shop.ownerUuid()))
                            .var("world", shop.world())
                            .var("x", shop.blockX()).var("y", shop.blockY()).var("z", shop.blockZ())
                            .build();
                }
        ));

        // 5. AuctionHouse (with relative-to-server premium % sorting + Shulker & Bundle preview hints)
        reg.registerDataSource("shop:auctions", MenuDataSource.<AuctionHouseService.Auction>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    ViewerState vs = stateOf(viewer);
                    List<AuctionHouseService.Auction> list = vs.auctionMine
                            ? auctions.activeBySeller(viewer.getUniqueId())
                            : new ArrayList<>(auctions.query(vs.auctionFilter));
                    if (!vs.auctionMine && "PREMIUM_ASC".equalsIgnoreCase(vs.auctionFilter.sortMode())) {
                        list.sort(Comparator.comparingDouble(this::auctionPremiumRatio));
                    }
                    return list;
                }),
                (viewer, session, a) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    boolean mine = stateOf(viewer).auctionMine;
                    ItemStack proto = a.itemStack();
                    boolean previewable = isPreviewableContainer(proto);
                    StringBuilder pb = new StringBuilder();
                    if (a.mode() == AuctionHouseService.MODE_BIN) {
                        pb.append(rawFmt(viewer, "ui-menus.auction.price-bin",
                                "price", fmtCurrency(ledger, a.currencyKey(), a.startPrice())));
                    } else {
                        pb.append(rawFmt(viewer, "ui-menus.auction.price-bid",
                                "price", fmtCurrency(ledger, a.currencyKey(), a.currentPrice()),
                                "min_bid", fmtCurrency(ledger, a.currencyKey(), auctions.minimumNextBid(a))));
                        if (a.buyoutPrice() > 0L) {
                            pb.append(rawFmt(viewer, "ui-menus.auction.price-buyout",
                                    "price", fmtCurrency(ledger, a.currencyKey(), a.buyoutPrice())));
                        }
                    }
                    String premiumLine = formatAuctionPremiumLine(viewer, a, proto);
                    long remMin = Math.max(1L, a.remainingMs(System.currentTimeMillis()) / 60_000L);
                    String remStr = remMin >= 60
                            ? rawFmt(viewer, "common.time-hm", "hours", remMin / 60, "minutes", remMin % 60)
                            : rawFmt(viewer, "common.time-m", "minutes", remMin);
                    String actionHint = messages.raw(viewer, mine
                            ? "ui-menus.auction.hint-cancel"
                            : (a.mode() == AuctionHouseService.MODE_BIN ? "ui-menus.auction.hint-buy" : "ui-menus.auction.hint-bid"));
                    String previewHint = previewable ? messages.raw(viewer, "ui-menus.auction.hint-preview") : "";
                    return EntryData.builder(session)
                            .prototype(proto)
                            .attr(KEY_AUCTION, a)
                            .parsedVar("price_block", pb.toString())
                            .parsedVar("premium_line", premiumLine)
                            .var("remaining", remStr)
                            .parsedVar("action_hint", actionHint)
                            .parsedVar("preview_hint", previewHint)
                            .build();
                }
        ));

        // 6. BuyOrders Book
        reg.registerDataSource("shop:buyorders", MenuDataSource.<BuyOrderService.BuyOrder>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    ViewerState vs = stateOf(viewer);
                    return vs.orderMine ? buyOrders.activeByBuyer(viewer.getUniqueId()) : buyOrders.query(vs.orderFilter);
                }),
                (viewer, session, o) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    boolean mine = stateOf(viewer).orderMine;
                    return EntryData.builder(session)
                            .prototype(o.prototype())
                            .attr(KEY_BUYORDER, o)
                            .var("price", fmtCurrency(ledger, o.currencyKey(), o.unitPriceMinor()))
                            .var("remaining", o.qtyRemaining())
                            .var("total", o.qtyTotal())
                            .var("escrow", fmtCurrency(ledger, o.currencyKey(), o.escrowRemaining()))
                            .parsedVar("action_hint", messages.raw(viewer, mine
                                    ? "ui-menus.buyorder.hint-cancel"
                                    : "ui-menus.buyorder.hint-fill"))
                            .build();
                }
        ));

        // 7. Escrow Mailbox
        reg.registerDataSource("shop:escrow", MenuDataSource.<ShopTables.EscrowRow>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> escrow.pendingFor(viewer.getUniqueId())),
                (viewer, session, r) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    ItemStack proto = (r.kind() == EscrowService.KIND_ITEM && r.itemBytes() != null && r.itemBytes().length > 0)
                            ? ItemStack.deserializeBytes(r.itemBytes())
                            : new ItemStack(Material.GOLD_NUGGET);
                    String amtLabel = r.kind() == EscrowService.KIND_ITEM
                            ? "x" + r.itemQty()
                            : fmtCurrency(ledger, r.currencyKey() != null ? r.currencyKey() : market.activeCurrencyId(), r.amountMinor());
                    return EntryData.builder(session)
                            .prototype(proto)
                            .attr(KEY_ESCROW, r)
                            .var("amount_label", amtLabel)
                            .var("source_tag", r.sourceTag())
                            .build();
                }
        ));

        // 8. 24h Market Trends (Sparklines & % Change Leaderboard)
        reg.registerDataSource("shop:trends", MenuDataSource.<LiquidityPool>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    List<LiquidityPool> list = new ArrayList<>(market.pools().values());
                    list.sort(Comparator.comparingDouble((LiquidityPool p) -> Math.abs(
                            market.poolSnapshot(p.id()).map(s -> s.changePercent24h()).orElse(0.0))).reversed());
                    return list;
                }),
                (viewer, session, pool) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    String currKey = market.poolCurrencyKey(pool.id());
                    long now = System.currentTimeMillis();
                    int scale = currencyScale(ledger, currKey);
                    long buy = pool.unitBuyMinor(1.0, scale, now);
                    long sell = pool.unitSellMinor(1.0, scale, now);
                    double pct = market.poolSnapshot(pool.id()).map(s -> s.changePercent24h()).orElse(0.0);
                    String badge = pct > 0.1 ? String.format(Locale.ROOT, "<red>▲ +%.1f%%", pct)
                            : (pct < -0.1 ? String.format(Locale.ROOT, "<green>▼ %.1f%%", pct) : "<gray>● 0.0%");
                    var promo = market.activePromotions().get(pool.id());
                    String promoLine = (promo != null && promo.isActive(now))
                            ? rawFmt(viewer, "ui-menus.history.promo-line",
                                    "pct", (int) Math.round(promo.buyDiscountRate() * 100.0),
                                    "label", mmEscape(resolvePromoLabel(viewer, promo)))
                            : "";
                    return EntryData.builder(session)
                            .var("pool_id", pool.id())
                            .parsedVar("change_badge", badge)
                            .var("buy_price", fmtCurrency(ledger, currKey, buy))
                            .var("sell_price", fmtCurrency(ledger, currKey, sell))
                            .var("sparkline", market.renderSparkline(pool.id(), 24))
                            .var("stock", Math.round(pool.effectiveStock(now)))
                            .var("median", Math.round(pool.effectiveMedian()))
                            .parsedVar("promo_line", promoLine)
                            .build();
                }
        ));

        // 9. Personal Transaction History (EconomyReports.playerHistory)
        reg.registerDataSource("shop:history", MenuDataSource.<EconomyReports.LedgerEntry>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    List<EconomyReports.LedgerEntry> h = session.get(KEY_HISTORY_LIST);
                    if (h == null) return List.of();
                    synchronized (h) { return List.copyOf(h); }
                }),
                (viewer, session, entry) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    String currKey = entry.currency().key();
                    String sign = entry.deltaMinor() >= 0L ? "<green>+" : "<red>-";
                    return EntryData.builder(session)
                            .parsedVar("channel_badge", "<aqua>[" + entry.channel().name() + "]")
                            .parsedVar("delta_str", sign + fmtCurrency(ledger, currKey, Math.abs(entry.deltaMinor())))
                            .var("time_str", TIME_FMT.format(Instant.ofEpochMilli(entry.timestampMs())))
                            .var("balance_after", fmtCurrency(ledger, currKey, entry.balanceAfterMinor()))
                            .var("note", entry.note() != null ? entry.note() : "-")
                            .build();
                }
        ));

        // 10. Read-Only Container Contents Preview (Shulker Box & MC 26.3 Bundle)
        reg.registerDataSource("shop:preview_contents", MenuDataSource.<ItemStack>ofList(
                (viewer, session) -> {
                    List<ItemStack> items = session.get(KEY_PREVIEW_ITEMS);
                    return items != null ? items : List.of();
                },
                (viewer, session, item) -> EntryData.builder(session).prototype(item.clone()).build()
        ));

        // 11-15. Admin Workbench 5 Tabs (Shops, Products, Pools & Promos, Player Market Moderation, EMC Radar)
        reg.registerDataSource("admin:shops", MenuDataSource.<ShopDsl.ShopSpec>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> market.catalog().shops().values().stream()
                        .filter(s -> !com.aether.shop.plugin.emc.EmcCatalog.SHOP.equals(s.shopId()))
                        .toList()),
                (viewer, session, shop) -> EntryData.builder(session)
                        .prototype(new ItemStack(shop.iconMaterial()))
                        .attr(KEY_SHOP_ID, shop.shopId())
                        .parsedVar("shop_title", resolveShopTitle(viewer, shop))
                        .var("shop_id", shop.shopId())
                        .var("product_count", shop.products().size())
                        .var("rows", shop.rows())
                        .build()
        ));

        reg.registerDataSource("admin:products", MenuDataSource.<ShopDsl.ProductSpec>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> {
                    String sid = stateOf(viewer).adminSelectedShop;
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
                                    : rawFmt(viewer, "ui-menus.admin.pricing-pool", "pool", prod.liquidityPoolId()));
                    return EntryData.builder(session)
                            .prototype(prod.displayItem().createStack())
                            .attr(KEY_PRODUCT, prod)
                            .var("prod_id", prod.productId())
                            .var("slot", prod.slot())
                            .var("pricing_source", src)
                            .build();
                }
        ));

        reg.registerDataSource("admin:pools", MenuDataSource.<LiquidityPool>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> List.copyOf(market.pools().values())),
                (viewer, session, pool) -> {
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    String currKey = market.poolCurrencyKey(pool.id());
                    long now = System.currentTimeMillis();
                    int scale = currencyScale(ledger, currKey);
                    var promo = market.activePromotions().get(pool.id());
                    String promoLine = (promo != null && promo.isActive(now))
                            ? rawFmt(viewer, "ui-menus.admin.pool-promo-line",
                                    "pct", (int) Math.round(promo.buyDiscountRate() * 100.0),
                                    "label", mmEscape(resolvePromoLabel(viewer, promo)))
                            : "";
                    return EntryData.builder(session)
                            .attr(KEY_POOL_ID, pool.id())
                            .var("pool_id", pool.id())
                            .var("curve_type", pool.spec().curve().getClass().getSimpleName())
                            .var("sparkline", market.renderSparkline(pool.id(), 24))
                            .var("buy_price", fmtCurrency(ledger, currKey, pool.unitBuyMinor(1.0, scale, now)))
                            .var("sell_price", fmtCurrency(ledger, currKey, pool.unitSellMinor(1.0, scale, now)))
                            .var("stock", Math.round(pool.effectiveStock(now)))
                            .var("median", Math.round(pool.effectiveMedian()))
                            .parsedVar("promo_line", promoLine)
                            .build();
                }
        ));

        reg.registerDataSource("admin:moderation", MenuDataSource.<ModEntry>ofSignal(
                (viewer, session) -> refreshSignal(session).map(_ -> buildModerationList(viewer, stateOf(viewer).adminModFilter)),
                (viewer, session, entry) -> EntryData.builder(session)
                        .prototype(entry.icon())
                        .attr(KEY_MOD_ENTRY, entry)
                        .parsedVar("mod_type", messages.raw(viewer, entry.kind().langKey()))
                        .var("owner", resolvePlayerName(entry.ownerUuid()))
                        .var("price", entry.priceStr())
                        .var("detail", entry.detail())
                        .build()
        ));
    }

    // ==================== Declarative Actions Registration ====================

    private void registerActions(MenuRegistry reg) {
        reg.registerAction("open-hub", ctx -> { openHub(ctx.player()); });
        reg.registerAction("open-server-shop", ctx -> {
            String sid = ctx.get(KEY_SHOP_ID);
            if (sid != null) openServerShop(ctx.player(), sid);
        });
        reg.registerAction("open-basket", ctx -> { sellBasket.open(ctx.player()); });
        reg.registerAction("open-contracts", ctx -> { openContracts(ctx.player()); });
        reg.registerAction("open-pshops", ctx -> { openPlayerShopBrowser(ctx.player(), stateOf(ctx.player()).pshopFilter); });
        reg.registerAction("open-auctions", ctx -> { openAuctionBrowser(ctx.player(), stateOf(ctx.player()).auctionFilter, false); });
        reg.registerAction("open-buyorders", ctx -> { openBuyOrderBrowser(ctx.player(), stateOf(ctx.player()).orderFilter, false); });
        reg.registerAction("open-escrow", ctx -> { openEscrowMailbox(ctx.player()); });
        reg.registerAction("open-history", ctx -> { openHistoryAndTrends(ctx.player(), "trends"); });
        reg.registerAction("open-admin", ctx -> { openAdminWorkbench(ctx.player(), null, "shops"); });
        reg.registerAction("open-admin-shop", ctx -> { openAdminWorkbench(ctx.player(), ctx.get(KEY_SHOP_ID), "products"); });

        // ServerShop product click (uses MaxSellSolver on Shift+Right-Click!)
        reg.registerAction("product-click", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(KEY_PRODUCT);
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
                    reportTradeResult(player, pipeline.executeServerTrade(player, prod, TradeSide.BUY, ch, 1), true);
                    bumpSession(ctx);
                }
                case "SHIFT_LEFT" -> {
                    if ("emc".equals(ctx.get(KEY_SHOP_ID))) {
                        reportTradeResult(player, pipeline.executeServerTrade(player, prod, TradeSide.BUY, ch, 64), true);
                        bumpSession(ctx);
                    } else openProductQuantityDialog(player, prod, ch, TradeSide.BUY, ctx.get(KEY_SHOP_ID), null);
                }
                case "DROP" -> {
                    String retShop = ctx.get(KEY_SHOP_ID);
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
                    reportTradeResult(player, pipeline.executeServerTrade(player, prod, TradeSide.SELL, ch, 1), false);
                    bumpSession(ctx);
                }
                case "SHIFT_RIGHT" -> {
                    // Exact O(log q) MaxSellSolver maximum legal sell!
                    reportTradeResult(player, pipeline.executeMaxSell(player, prod, ch), false);
                    bumpSession(ctx);
                }
            }
        });

        reg.registerAction("pshop-tp", ctx -> {
            PlayerShopService.PlayerShop shop = ctx.get(KEY_PSHOP);
            if (shop != null) teleportToPlayerShop(ctx.player(), shop);
        });

        reg.registerAction("auction-click", ctx -> {
            AuctionHouseService.Auction a = ctx.get(KEY_AUCTION);
            if (a == null) return;
            Player p = ctx.player();
            String side = ctx.arg(0, "LEFT");
            if ("RIGHT".equalsIgnoreCase(side) && isPreviewableContainer(a.itemStack())) {
                openContainerPreview(p, a.itemStack());
                return;
            }
            if (stateOf(p).auctionMine) {
                var res = auctions.cancelListing(p.getUniqueId(), a.auctionId(), p.hasPermission("aethershop.admin"));
                if (res.success()) messages.send(p, "auction.cancelled");
                else messages.sendArgs(p, "auction.cancel-failed", "code", res.code());
                bumpSession(ctx);
                return;
            }
            if (a.mode() == AuctionHouseService.MODE_BIN) {
                var res = auctions.buyNow(p.getUniqueId(), a.auctionId());
                if (res.success()) messages.send(p, "auction.bought");
                else messages.sendArgs(p, "auction.buy-failed", "code", res.code());
                bumpSession(ctx);
            } else {
                openBidDialog(p, a);
            }
        });

        // Pure-GUI Auction Creation Dialog (no CLI required!)
        reg.registerAction("auction-create-dialog", ctx -> { openCreateAuctionDialog(ctx.player()); });

        reg.registerAction("buyorder-click", ctx -> {
            BuyOrderService.BuyOrder o = ctx.get(KEY_BUYORDER);
            if (o == null) return;
            Player p = ctx.player();
            if (stateOf(p).orderMine) {
                var res = buyOrders.cancelOrder(p.getUniqueId(), o.orderId(), p.hasPermission("aethershop.admin"));
                if (res.success()) messages.send(p, "buyorder.cancelled");
                else messages.sendArgs(p, "buyorder.cancel-failed", "code", res.code());
                bumpSession(ctx);
            } else {
                fillOrderFromInventory(p, o);
                bumpSession(ctx);
            }
        });

        // Pure-GUI BuyOrder Creation Dialog (no CLI required!)
        reg.registerAction("buyorder-create-dialog", ctx -> { openCreateBuyOrderDialog(ctx.player()); });

        reg.registerAction("escrow-claim-one", ctx -> {
            ShopTables.EscrowRow r = ctx.get(KEY_ESCROW);
            if (r == null) return;
            boolean ok = escrow.claimOne(ctx.player(), r.escrowId(), ledgerSupplier.get());
            messages.send(ctx.player(), ok ? "escrow.claimed-one" : "escrow.inventory-full");
            bumpSession(ctx);
        });

        reg.registerAction("escrow-claim-all", ctx -> {
            var out = escrow.claimAll(ctx.player(), ledgerSupplier.get());
            messages.sendArgs(ctx.player(), "escrow.claimed-all",
                    "items", out.claimedItems(),
                    "currencies", out.claimedCurrenciesCount(),
                    "remaining", out.remainingEntries());
            bumpSession(ctx);
        });

        // Unified Search / Filter / Sort / Mine Actions
        reg.registerAction("filter-search", ctx -> {
            String target = ctx.arg(0, "pshop");
            Player p = ctx.player();
            ViewerState st = stateOf(p);
            String cur = switch (target) {
                case "auction" -> st.auctionFilter.searchQuery();
                case "buyorder" -> st.orderFilter.searchQuery();
                default -> st.pshopFilter.searchQuery();
            };
            dialogs.open(p, "filter_search", Map.of("initial", cur == null ? "" : cur), null,
                    form -> {
                        String q = form.submission().require("query", String.class);
                        switch (target) {
                            case "auction" -> openAuctionBrowser(p, st.auctionFilter.withSearch(q), st.auctionMine);
                            case "buyorder" -> openBuyOrderBrowser(p, st.orderFilter.withSearch(q), st.orderMine);
                            default -> openPlayerShopBrowser(p, st.pshopFilter.withSearch(q));
                        }
                    }
            );
        });

        reg.registerAction("filter-cat", ctx -> {
            String target = ctx.arg(0, "pshop");
            ViewerState st = stateOf(ctx.player());
            if ("auction".equals(target)) {
                String c = st.auctionFilter.category();
                st.auctionFilter = st.auctionFilter.withCategory(c == null ? "BIN" : ("BIN".equals(c) ? "BID" : null));
            } else {
                String c = st.pshopFilter.category();
                st.pshopFilter = st.pshopFilter.withCategory(c == null ? "SELL" : ("SELL".equals(c) ? "BUY" : null));
            }
            bumpSession(ctx);
        });

        reg.registerAction("filter-sort", ctx -> {
            String target = ctx.arg(0, "pshop");
            ViewerState st = stateOf(ctx.player());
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
            bumpSession(ctx);
        });

        reg.registerAction("filter-mine", ctx -> {
            String target = ctx.arg(0, "auction");
            ViewerState st = stateOf(ctx.player());
            if ("buyorder".equals(target)) st.orderMine = !st.orderMine;
            else st.auctionMine = !st.auctionMine;
            bumpSession(ctx);
        });

        // Admin Workbench Actions
        reg.registerAction("admin-select-shop", ctx -> {
            String sid = ctx.get(KEY_SHOP_ID);
            if (sid != null) openAdminWorkbench(ctx.player(), sid, "products");
        });
        reg.registerAction("admin-create-shop", ctx -> {
            adminEditor.openCreateShopDialog(ctx.player(), () -> openAdminWorkbench(ctx.player(), null, "shops"));
        });
        reg.registerAction("admin-delete-shop", ctx -> {
            String sid = ctx.get(KEY_SHOP_ID);
            if (sid != null) adminEditor.deleteShop(ctx.player(), sid, () -> openAdminWorkbench(ctx.player(), null, "shops"));
        });
        reg.registerAction("admin-add-hand-product", ctx -> {
            Player p = ctx.player();
            String sid = stateOf(p).adminSelectedShop;
            ItemStack hand = p.getInventory().getItemInMainHand();
            adminEditor.openAddProductDialog(p, sid, hand, () -> openAdminWorkbench(p, sid, "products"));
        });
        reg.registerAction("admin-edit-product", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(KEY_PRODUCT);
            if (prod != null) adminEditor.openProductEditor(ctx.player(), prod);
        });
        reg.registerAction("admin-move-product", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(KEY_PRODUCT);
            if (prod != null) adminEditor.openMoveSlotDialog(ctx.player(), prod, () -> openAdminWorkbench(ctx.player(), prod.shopId(), "products"));
        });
        reg.registerAction("admin-remove-product", ctx -> {
            ShopDsl.ProductSpec prod = ctx.get(KEY_PRODUCT);
            if (prod != null) adminEditor.removeProduct(ctx.player(), prod.shopId(), prod.productId(), () -> bumpSession(ctx));
        });
        reg.registerAction("admin-edit-pool", ctx -> {
            String pid = ctx.get(KEY_POOL_ID);
            if (pid != null) adminEditor.openPoolEditor(ctx.player(), pid, null);
        });
        reg.registerAction("admin-promo-pool", ctx -> {
            String pid = ctx.get(KEY_POOL_ID);
            if (pid != null) adminEditor.openPromoDialog(ctx.player(), pid, () -> bumpSession(ctx));
        });
        reg.registerAction("admin-stock-pool", ctx -> {
            String pid = ctx.get(KEY_POOL_ID);
            if (pid != null) adminEditor.openPoolStockDialog(ctx.player(), pid, () -> bumpSession(ctx));
        });
        reg.registerAction("admin-mod-cycle", ctx -> {
            ViewerState st = stateOf(ctx.player());
            st.adminModFilter = switch (st.adminModFilter) {
                case "ALL" -> "PSHOP";
                case "PSHOP" -> "AUCTION";
                case "AUCTION" -> "BUYORDER";
                default -> "ALL";
            };
            bumpSession(ctx);
        });
        reg.registerAction("admin-mod-remove", ctx -> {
            ModEntry me = ctx.get(KEY_MOD_ENTRY);
            if (me == null) return;
            Player p = ctx.player();
            switch (me.kind()) {
                case PSHOP -> playerShops.deleteShop(p, me.id(), true);
                case AUCTION -> auctions.cancelListing(p.getUniqueId(), me.id(), true);
                case BUYORDER -> buyOrders.cancelOrder(p.getUniqueId(), me.id(), true);
            }
            messages.send(p, "admin.mod-removed");
            bumpSession(ctx);
        });
        reg.registerAction("emc-search", ctx -> {
            Player player = ctx.player();
            dialogs.open(player, "emc_search", Map.of(), null,
                    form -> openServerShop(player, "emc", form.submission().require("query", String.class).strip().toLowerCase(Locale.ROOT)));
        });
        reg.registerAction("emc-advice", ctx -> {
            var emc = market.emc();
            String key = ctx.get(KEY_EMC_ADVICE);
            if (emc == null || key == null) return;
            String view = stateOf(ctx.player()).adminEmcView;
            if ("MISSING".equals(view)) {
                addEmcAtom(ctx.player(), key);
            } else if ("DERIVED".equals(view)) {
                ctx.player().performCommand("ashop emc inspect " + key);
            } else {
                messages.sendArgs(ctx.player(), "emc.cut-or-blacklist-entry", "key", key);
            }
        });
        reg.registerAction("emc-detail", ctx -> {
            var emc = market.emc();
            String key = ctx.get(KEY_EMC_ADVICE);
            if (emc == null || key == null) return;
            String view = stateOf(ctx.player()).adminEmcView;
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
        reg.registerAction("admin-tab", ctx -> {
            stateOf(ctx.player()).adminActiveTab = ctx.arg(0, "shops");
        });
        reg.registerAction("emc-admin-cycle", ctx -> {
            ViewerState vs = stateOf(ctx.player());
            vs.adminActiveTab = "emc";
            vs.adminEmcView = switch (vs.adminEmcView) {
                case "MISSING" -> "DERIVED";
                case "DERIVED" -> "CUTS";
                default -> "MISSING";
            };
            bumpSession(ctx);
        });
        reg.registerAction("emc-admin-stats", ctx -> {
            ctx.player().performCommand("ashop emc status");
        });
        reg.registerAction("emc-rescan", ctx -> {
            market.rescanRecipes();
            messages.send(ctx.player(), "emc.rescan-scheduled");
        });
        reg.registerAction("admin-reload", ctx -> {
            reloadPluginCallback.run();
            messages.send(ctx.player(), "common.reloaded");
            bumpSession(ctx);
        });
        reg.registerAction("admin-metrics", ctx -> {
            ctx.player().closeInventory();
            sendMetricsReport(ctx.player());
        });
    }

    // ==================== Smart Bottom-Inventory Listener (Directional Click-to-Search + 1-Click Admin Add) ====================

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBottomInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        ActiveBottomContext bctx = activeBottomContexts.get(player.getUniqueId());
        if (bctx == null) return;
        int topSize = event.getView().getTopInventory().getSize();
        if (event.getRawSlot() < topSize) return; // Upper SparrowUI pane handles itself!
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

        // Directional Click-to-Search: Left-Click = cheapest Buy shop, Right-Click = highest Sell shop!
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
                    ShopMessages.tag("shop", best.shopId()));
            if ("emc".equals(best.shopId())) openServerShop(player, best.shopId(), "=" + best.productId());
            else openServerShop(player, best.shopId());
            return;
        }
        // Fallback: open PlayerShop comparison filtered to SELL (if buying) or BUY (if selling)!
        messages.send(player, "shop.click-search-pshop");
        String matKey = item.getType().name().toLowerCase(Locale.ROOT);
        openPlayerShopBrowser(player, QueryFilterState.DEFAULT
                .withSearch(matKey)
                .withCategory(wantSell ? "BUY" : "SELL"));
    }

    // ==================== Pure-GUI Dialogs (Auction Create, BuyOrder Create, Bid, Quantity) ====================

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
                        messages.sendArgs(player, "auction.created-gui", "fee", fmtCurrency(ledger, primary.id().key(), res.taxMinor()));
                    } else {
                        messages.sendArgs(player, "auction.create-failed", "code", res.code());
                    }
                    openAuctionBrowser(player, stateOf(player).auctionFilter, false);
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
                        messages.sendArgs(player, "buyorder.created", "escrow", fmtCurrency(ledger, primary.id().key(), res.escrowMinor()));
                    } else {
                        messages.sendArgs(player, "buyorder.create-failed", "code", res.code());
                    }
                    openBuyOrderBrowser(player, stateOf(player).orderFilter, false);
                }
        );
    }

    private void openProductQuantityDialog(Player player, ShopDsl.ProductSpec prod, TxChannel ch, TradeSide defaultSide,
                                           @Nullable String returnShopId, @Nullable String returnEmcTab) {
        String retShop = returnShopId != null ? returnShopId : prod.shopId();
        Runnable reopen = () -> {
            if ("emc".equals(retShop)) openServerShop(player, "emc", "", returnEmcTab != null ? returnEmcTab : "atoms");
            else openServerShop(player, retShop);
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
                    reportTradeResult(player, pipeline.executeServerTrade(player, prod, chosenSide, ch, qty), chosenSide == TradeSide.BUY);
                    reopen.run();
                }
        );
    }

    private void openBidDialog(Player player, AuctionHouseService.Auction a) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        int scale = currencyScale(ledger, a.currencyKey());
        long minBid = auctions.minimumNextBid(a);
        String minStr = MoneyMath128.formatMinor(minBid, scale);
        dialogs.open(player, "bid", Map.of("item", a.itemStack(), "minimum", minBid, "initial", minStr, "scale", scale,
                "has_buyout", a.buyoutPrice() > 0L, "buyout", MoneyMath128.formatMinor(a.buyoutPrice(), scale)),
                () -> openAuctionBrowser(player, stateOf(player).auctionFilter, false), context -> {
                    String actionId = context.variable("row.argument");
                    if ("buyout".equals(actionId)) {
                        var res = auctions.buyNow(player.getUniqueId(), a.auctionId());
                        if (res.success()) messages.send(player, "auction.buyout-success");
                        else messages.sendArgs(player, "auction.buyout-failed", "code", res.code());
                        openAuctionBrowser(player, stateOf(player).auctionFilter, false);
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
                    openAuctionBrowser(player, stateOf(player).auctionFilter, false);
                }
        );
    }

    // ==================== Helpers & Reports ====================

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
                    "payout", fmtCurrency(ledgerSupplier.get(), order.currencyKey(), net));
        }
    }

    private void sendPoolTrend(Player viewer, String pool) {
        viewer.sendMessage(AetherText.render("<gray>" + pool + " <aqua>" + market.renderSparkline(pool, 24)));
        openHistoryAndTrends(viewer, "trends");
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
                } else if (category.equals(tab) || "custom".equals(tab) && !EMC_TABS.contains(category)) {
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

    private record AdminEmcCard(String key, ItemStack icon, String title, String lore) {}

    private List<AdminEmcCard> buildAdminEmcCards(Player viewer, String view) {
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

    private String buildProductLoreBlock(Player player, ShopDsl.ProductSpec prod, TxChannel ch, boolean editing) {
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
        // Evaluate and append conditional DSL lore-hints!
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

    private String resolveFriendlyPhaseHint(Player player, List<String> buyConds, int playerPhase) {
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

    private List<ModEntry> buildModerationList(Player viewer, String filter) {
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

    private double auctionPremiumRatio(AuctionHouseService.Auction a) {
        ItemStack stack = a.itemStack();
        long serverUnit = estimateServerBuyMinor(stack);
        if (serverUnit <= 0L) return Double.MAX_VALUE;
        long refTotal = ShopMath.multiplyClamped(serverUnit, Math.max(1, stack.getAmount()));
        return refTotal <= 0L ? Double.MAX_VALUE : (double) a.currentPrice() / (double) refTotal;
    }

    private String formatAuctionPremiumLine(Player viewer, AuctionHouseService.Auction a, ItemStack stack) {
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

    private static boolean isPreviewableContainer(ItemStack stack) {
        if (stack == null || stack.getType().isAir() || !stack.hasItemMeta()) return false;
        var meta = stack.getItemMeta();
        if (meta instanceof BlockStateMeta bsm && bsm.getBlockState() instanceof ShulkerBox) return true;
        return meta instanceof BundleMeta;
    }

    private static List<ItemStack> extractContainerContents(ItemStack stack) {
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

    private void reportTradeResult(Player player, TradeResult res, boolean buy) {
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

    private long estimateServerBuyMinor(ItemStack stack) {
        for (ShopDsl.ProductSpec p : market.catalog().findMatching(stack)) {
            if (p.canBuy()) {
                TradeQuote q = pipeline.quoteServerProduct(p, TradeSide.BUY, TxChannel.MANUAL_GUI, null, 1, true);
                if (q != null && q.netMinor() > 0L) return q.netMinor();
            }
        }
        return 0L;
    }

    private ViewerState stateOf(Player p) {
        return viewerStates.computeIfAbsent(p.getUniqueId(), _ -> new ViewerState());
    }

    private static Signal<Integer> refreshSignal(MenuSession session) {
        MutableSignal<Integer> sig = session.get(KEY_REFRESH);
        return sig != null ? sig : Signal.of(0);
    }

    private static void bumpSession(ActionContext ctx) {
        MutableSignal<Integer> sig = ctx.get(KEY_REFRESH);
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

    private static String formatQuote(@Nullable EconomyLedgerService ledger, TradeQuote quote) {
        if (quote.currencyLegs().isEmpty()) return fmtCurrency(ledger, quote.currency().key(), quote.netMinor());
        return quote.currencyLegs().entrySet().stream()
                .sorted(Comparator.comparing(entry -> entry.getKey().key()))
                .map(entry -> fmtCurrency(ledger, entry.getKey().key(), entry.getValue()))
                .collect(java.util.stream.Collectors.joining(" + "));
    }

    private static String fmtCurrency(@Nullable EconomyLedgerService ledger, String key, long minor) {
        if (ledger != null) {
            CurrencySpec spec = ledger.currencies().find(key).orElse(null);
            if (spec != null) return spec.symbol() + MoneyMath128.formatMinor(minor, spec.scale());
        }
        return MoneyMath128.formatMinor(minor, 2) + " " + key;
    }

    private static int currencyScale(@Nullable EconomyLedgerService ledger, String key) {
        if (ledger != null) {
            CurrencySpec spec = ledger.currencies().find(key).orElse(null);
            if (spec != null) return spec.scale();
        }
        return 2;
    }

    private static String resolvePlayerName(UUID uuid) {
        if (Bukkit.getServer() == null) return uuid.toString().substring(0, 8);
        OfflinePlayer op = Bukkit.getOfflinePlayer(uuid);
        String name = op.getName();
        return (name != null && !name.isBlank()) ? name : uuid.toString().substring(0, 8);
    }

    private String resolveShopTitle(Player viewer, ShopDsl.ShopSpec shop) {
        return com.aether.shop.plugin.emc.EmcCatalog.SHOP.equals(shop.shopId())
                ? messages.raw(viewer, "ui-menus.emc.hub-title")
                : shop.titleMiniMessage();
    }

    private String resolveShopDesc(Player viewer, ShopDsl.ShopSpec shop) {
        if (com.aether.shop.plugin.emc.EmcCatalog.SHOP.equals(shop.shopId())) {
            return messages.raw(viewer, "ui-menus.emc.hub-desc");
        }
        return shop.description().isEmpty()
                ? messages.raw(viewer, "ui-menus.hub.default-desc")
                : String.join("\n", shop.description());
    }

    private String resolvePromoLabel(Player viewer, MarketService.ActivePromotion promo) {
        return (promo.label() == null || promo.label().isBlank())
                ? messages.raw(viewer, "promo.default-label")
                : promo.label();
    }

    private String localizeSort(Player viewer, String sortMode) {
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

    private String localizeFilter(Player viewer, String category) {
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

    private String localizeModFilter(Player viewer, String filter) {
        String key = switch (filter.toUpperCase(Locale.ROOT)) {
            case "PSHOP" -> "common.filters.pshop";
            case "AUCTION" -> "common.filters.auction";
            case "BUYORDER" -> "common.filters.buyorder";
            default -> "common.all";
        };
        String text = messages.raw(viewer, key);
        return text.isEmpty() ? filter : text;
    }

    private String rawFmt(Player viewer, String key, Object... pairs) {
        String text = messages.raw(viewer, key);
        for (int i = 0; i + 1 < pairs.length; i += 2) {
            text = text.replace("{" + pairs[i] + "}", String.valueOf(pairs[i + 1]));
        }
        return text;
    }

    private static String mmEscape(@Nullable String s) {
        return s == null ? "" : s.replace("<", "\\<");
    }

    private static Material resolveMaterialFromItemKey(String key) {
        if (key == null) return Material.PAPER;
        String clean = key.replace("m:minecraft:", "").replace("v:minecraft:", "").toUpperCase(Locale.ROOT);
        Material m = Material.matchMaterial(clean);
        return m != null ? m : Material.PAPER;
    }
}
