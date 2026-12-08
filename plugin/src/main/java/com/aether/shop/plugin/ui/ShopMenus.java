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
import com.aether.prompt.AetherDialogs;
import com.aether.prompt.DialogAdapter.DialogOptions;
import com.aether.prompt.DialogAdapter.FormField;
import com.aether.prompt.DialogAdapter.NumberRangeField;
import com.aether.prompt.DialogAdapter.QuickAction;
import com.aether.prompt.DialogAdapter.SelectField;
import com.aether.prompt.DialogAdapter.SelectOption;
import com.aether.prompt.DialogAdapter.TextField;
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

    private record ModEntry(String kind, UUID id, UUID ownerUuid, String priceStr, String detail, ItemStack icon) {}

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
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.reportsSupplier = Objects.requireNonNull(reportsSupplier, "reportsSupplier");
        this.reloadPluginCallback = Objects.requireNonNull(reloadPluginCallback, "reloadPluginCallback");

        this.menuHost = DeclarativeMenuHost.builder(plugin)
                .setupSparrowUi()
                .messages(messages.bundle(), Player::locale)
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
                .parsedVar("shop_title", shop.titleMiniMessage())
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
                    sink.var("search_label", f.searchQuery() != null ? f.searchQuery() : "无");
                    sink.var("filter_label", f.category() != null ? f.category() : "全部");
                    sink.var("sort_label", f.sortMode());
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
                    sink.var("search_label", vs.auctionFilter.searchQuery() != null ? vs.auctionFilter.searchQuery() : "无");
                    sink.var("filter_label", vs.auctionFilter.category() != null ? vs.auctionFilter.category() : "全部");
                    sink.var("sort_label", vs.auctionFilter.sortMode());
                    sink.var("view_label", vs.auctionMine ? "我的拍品" : "全服拍品");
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
                    sink.var("search_label", vs.orderFilter.searchQuery() != null ? vs.orderFilter.searchQuery() : "无");
                    sink.var("sort_label", vs.orderFilter.sortMode());
                    sink.var("view_label", vs.orderMine ? "我的求购单" : "全服求购单");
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
                    sink.var("admin_shop", vs.adminSelectedShop.isBlank() ? "未选择" : vs.adminSelectedShop);
                    sink.var("filter_label", vs.adminModFilter);
                    sink.var("emc_view_label", switch (vs.adminEmcView) {
                        case "DERIVED" -> "已推导衍生品总览";
                        case "CUTS" -> "熔炼切边与黑名单";
                        default -> "缺失原子高杠杆榜";
                    });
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
                        .parsedVar("shop_title", shop.titleMiniMessage())
                        .parsedVar("shop_desc", shop.description().isEmpty() ? "<gray>动态供需与自由配置市场" : String.join("\n", shop.description()))
                        .var("product_count", shop.products().size())
                        .parsedVar("shop_type", shop.rotations().isEmpty() ? "<aqua>动态官服市场" : "<light_purple>定时轮换黑市")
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
                (viewer, session) -> refreshSignal(session).map(_ -> buildAdminEmcCards(stateOf(viewer).adminEmcView)),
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
                            ? "<light_purple>额外奖励: <white>+" + c.extraPerUnit() + " " + c.extraCurrency() + " / 个\n" : "";
                    return EntryData.builder(session)
                            .prototype(new ItemStack(mat))
                            .var("item_name", mat.name())
                            .var("pool_id", c.poolId())
                            .var("bonus_pct", (int) Math.round((c.bonusMultiplier() - 1.0) * 100.0))
                            .var("filled", c.quotaFilled())
                            .var("total", c.quotaTotal())
                            .var("player_quota", c.playerQuota())
                            .parsedVar("extra_line", extra)
                            .var("remaining", remH + "小时 " + remM + "分")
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
                            if (pct >= 1) compareLine = "<green>✦ 比官服低 " + pct + "%\n";
                        }
                    }
                    return EntryData.builder(session)
                            .prototype(shop.prototype())
                            .attr(KEY_PSHOP, shop)
                            .parsedVar("mode_badge", selling ? "<green><bold>[出售]</bold>" : "<yellow><bold>[收购]</bold>")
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
                        pb.append("<green><bold>[一口价 BIN]</bold> <gold>").append(fmtCurrency(ledger, a.currencyKey(), a.startPrice()));
                    } else {
                        pb.append("<yellow><bold>[竞拍 BID]</bold> <gray>当前价: <gold>").append(fmtCurrency(ledger, a.currencyKey(), a.currentPrice()))
                          .append("\n<gray>最低加价至: <yellow>").append(fmtCurrency(ledger, a.currencyKey(), auctions.minimumNextBid(a)));
                        if (a.buyoutPrice() > 0L) {
                            pb.append("\n<green>秒杀价: <gold>").append(fmtCurrency(ledger, a.currencyKey(), a.buyoutPrice()));
                        }
                    }
                    String premiumLine = formatAuctionPremiumLine(a, proto);
                    long remMin = Math.max(1L, a.remainingMs(System.currentTimeMillis()) / 60_000L);
                    String remStr = remMin >= 60 ? (remMin / 60) + "小时 " + (remMin % 60) + "分" : remMin + "分钟";
                    String actionHint = mine
                            ? "<red>▶ 左键下架 (无出价时退回 /escrow)"
                            : (a.mode() == AuctionHouseService.MODE_BIN ? "<green>▶ 左键一口价购买" : "<yellow>▶ 左键出价/秒杀");
                    String previewHint = previewable ? "\n<light_purple>✦ 右键预览内部物品 (潜影盒/收纳袋只读)" : "";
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
                            .parsedVar("action_hint", mine
                                    ? "<red>▶ 点击撤销订单并全额退还担保资金"
                                    : "<green>▶ 点击用背包内匹配物品立即供货成交")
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
                            ? "<light_purple>✦ 限时促销: -" + (int) Math.round(promo.buyDiscountRate() * 100.0) + "% (" + promo.label() + ")" : "";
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
                        .parsedVar("shop_title", shop.titleMiniMessage())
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
                    String src = prod.liquidityPoolId() == null ? "静态/公式"
                            : (prod.liquidityPoolId().startsWith("inline:") ? "单品独立曲线" : "共享池: " + prod.liquidityPoolId());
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
                            ? "<light_purple>✦ 促销中: -" + (int) Math.round(promo.buyDiscountRate() * 100.0) + "% (" + promo.label() + ")\n" : "";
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
                (viewer, session) -> refreshSignal(session).map(_ -> buildModerationList(stateOf(viewer).adminModFilter)),
                (viewer, session, entry) -> EntryData.builder(session)
                        .prototype(entry.icon())
                        .attr(KEY_MOD_ENTRY, entry)
                        .parsedVar("mod_type", entry.kind())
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
                p.sendMessage(AetherText.render(res.success()
                        ? "<yellow>✔ 已下架拍品，物品已退回至 /escrow。"
                        : "<red>✖ 下架失败: <gray>" + res.code()));
                bumpSession(ctx);
                return;
            }
            if (a.mode() == AuctionHouseService.MODE_BIN) {
                var res = auctions.buyNow(p.getUniqueId(), a.auctionId());
                p.sendMessage(AetherText.render(res.success()
                        ? "<green>✔ 购买成功！请通过 <white>/escrow <green>领取拍品。"
                        : "<red>✖ 购买失败: <gray>" + res.code()));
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
                p.sendMessage(AetherText.render(res.success()
                        ? "<yellow>✔ 已撤销求购单，剩余担保资金已即时退还！"
                        : "<red>✖ 撤销失败: " + res.code()));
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
            ctx.player().sendMessage(AetherText.render(ok ? "<green>✔ 领取成功！" : "<yellow>背包空间不足，请清理后再试。"));
            bumpSession(ctx);
        });

        reg.registerAction("escrow-claim-all", ctx -> {
            var out = escrow.claimAll(ctx.player(), ledgerSupplier.get());
            ctx.player().sendMessage(AetherText.render(
                    "<green>✔ 已领取 <white>" + out.claimedItems() + " <green>件物品与 <white>"
                    + out.claimedCurrenciesCount() + " <green>笔资金（剩余待领: " + out.remainingEntries() + "）"
            ));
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
            AetherDialogs.nativeDialogs().showTextInput(
                    plugin, p,
                    AetherText.render("<aqua><bold>关键词搜索</bold>"),
                    AetherText.render("<gray>输入物品英文名/ID关键词（留空清除筛选）"),
                    cur != null ? cur : "",
                    AetherText.render("<green>搜索"),
                    AetherText.render("<gray>取消"),
                    DialogOptions.DEFAULT,
                    q -> {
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
                case "<green>箱子商店" -> playerShops.deleteShop(p, me.id(), true);
                case "<gold>拍卖行" -> auctions.cancelListing(p.getUniqueId(), me.id(), true);
                case "<aqua>求购单" -> buyOrders.cancelOrder(p.getUniqueId(), me.id(), true);
            }
            p.sendMessage(AetherText.render("<yellow>✔ 已强制下架目标条目并安全结算退回至托管邮箱。"));
            bumpSession(ctx);
        });
        reg.registerAction("emc-search", ctx -> {
            Player player = ctx.player();
            AetherDialogs.nativeDialogs().showTextInput(plugin, player, AetherText.render("<aqua>查找合成商品"),
                    AetherText.render("<gray>输入材质名、展示名称或物品 ID"), "",
                    AetherText.render("<green>搜索"), AetherText.render("<gray>取消"), DialogOptions.DEFAULT,
                    query -> openServerShop(player, "emc", query.strip().toLowerCase(Locale.ROOT)));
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
                ctx.player().sendMessage(AetherText.render("<gray>切边/黑名单条目: <white>" + key));
            }
        });
        reg.registerAction("emc-detail", ctx -> {
            var emc = market.emc();
            String key = ctx.get(KEY_EMC_ADVICE);
            if (emc == null || key == null) return;
            String view = stateOf(ctx.player()).adminEmcView;
            if ("MISSING".equals(view)) {
                emc.advice().stream().filter(advice -> advice.item().equals(key)).findFirst().ifPresent(advice ->
                        ctx.player().sendMessage(AetherText.render("<aqua><bold>" + key + "</bold> <gray>上架后立即解锁 <green>"
                                + advice.unlocks().size() + " <gray>件: <white>"
                                + String.join("、", advice.unlocks().stream().limit(20).toList())
                                + (advice.unlocks().size() > 20 ? " <dark_gray>..." : ""))));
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
            ctx.player().sendMessage(AetherText.render("<aqua>✔ 已安排 EMC 全服合成表强制热重扫。"));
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
                player.sendMessage(AetherText.render("<yellow>请先在【商店管理】标签页左键选择一个目标商店。"));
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
            player.sendMessage(AetherText.render("<red>请先在主手持要上架拍卖的物品！"));
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(ledger.currencies().primary());

        List<FormField> fields = List.of(
                new SelectField("mode", AetherText.render("<aqua>拍卖模式"), List.of(
                        new SelectOption("BIN", AetherText.render("<green>一口价 (BIN)"), true),
                        new SelectOption("BID", AetherText.render("<yellow>防狙击竞拍 (BID)"), false)
                )),
                new TextField("price", AetherText.render("<gold>一口价 / 起拍价 (支持 10k / 1万)"), "1000", 32),
                new TextField("buyout", AetherText.render("<green>竞拍秒杀价 (仅竞拍有效，0=无秒杀)"), "0", 32),
                new TextField("hours", AetherText.render("<aqua>上架时长 (小时, 1-168)"), String.valueOf(market.config().auctionDefaultDurationHours()), 8)
        );
        AetherDialogs.nativeDialogs().showForm(
                plugin, player,
                AetherText.render("<gold><bold>上架物品至全服拍卖行</bold>"),
                AetherText.render("<gray>将上架主手当前持有的整组物品"),
                fields,
                AetherText.render("<green>确认上架"),
                AetherText.render("<gray>取消"),
                DialogOptions.DEFAULT.withItemPreview(hand.clone(), null),
                values -> {
                    int mode = "BID".equalsIgnoreCase(String.valueOf(values.get("mode")))
                            ? AuctionHouseService.MODE_BID : AuctionHouseService.MODE_BIN;
                    var pOpt = ShopMath.parsePriceMinor(String.valueOf(values.getOrDefault("price", "0")), primary.scale());
                    if (pOpt.isEmpty()) {
                        player.sendMessage(AetherText.render("<red>无效价格！"));
                        return;
                    }
                    long buyout = 0L;
                    String bRaw = String.valueOf(values.getOrDefault("buyout", "0")).trim();
                    if (!bRaw.equals("0") && !bRaw.isEmpty()) {
                        var bOpt = ShopMath.parsePriceMinor(bRaw, primary.scale());
                        if (bOpt.isPresent()) buyout = bOpt.getAsLong();
                    }
                    int hours = market.config().auctionDefaultDurationHours();
                    try { hours = Math.clamp(Integer.parseInt(String.valueOf(values.getOrDefault("hours", hours)).trim()), 1, 168); }
                    catch (NumberFormatException ignored) {}

                    var res = auctions.createFromMainHand(player, mode, primary.id().key(), pOpt.getAsLong(), buyout, hours);
                    player.sendMessage(AetherText.render(res.success()
                            ? "<green>✔ 上架拍卖成功！上架费: <gold>" + fmtCurrency(ledger, primary.id().key(), res.taxMinor())
                            : "<red>✖ 上架失败: <gray>" + res.code()));
                    openAuctionBrowser(player, stateOf(player).auctionFilter, false);
                }
        );
    }

    private void openCreateBuyOrderDialog(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            player.sendMessage(AetherText.render("<red>请先在主手持目标样本物品（不会消耗该物品）！"));
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(ledger.currencies().primary());

        List<FormField> fields = List.of(
                new TextField("price", AetherText.render("<gold>收购单价 (支持 10k / 1万)"), "100", 32),
                new TextField("qty", AetherText.render("<aqua>收购总数量 (1-100000)"), "64", 12),
                new TextField("hours", AetherText.render("<gray>有效期 (小时, 1-336)"), String.valueOf(market.config().buyOrdersDefaultDurationHours()), 8)
        );
        AetherDialogs.nativeDialogs().showForm(
                plugin, player,
                AetherText.render("<aqua><bold>发布玩家求购订单</bold>"),
                AetherText.render("<gray>总预算将由系统安全托管担保，撤单或过期全额原路退还"),
                fields,
                AetherText.render("<green>确认发布"),
                AetherText.render("<gray>取消"),
                DialogOptions.DEFAULT.withItemPreview(hand.asOne(), null),
                values -> {
                    var pOpt = ShopMath.parsePriceMinor(String.valueOf(values.getOrDefault("price", "0")), primary.scale());
                    if (pOpt.isEmpty()) {
                        player.sendMessage(AetherText.render("<red>无效单价！"));
                        return;
                    }
                    int qty = 64;
                    int hours = market.config().buyOrdersDefaultDurationHours();
                    try { qty = Math.clamp(Integer.parseInt(String.valueOf(values.getOrDefault("qty", "64")).trim()), 1, 100_000); }
                    catch (NumberFormatException ignored) {}
                    try { hours = Math.clamp(Integer.parseInt(String.valueOf(values.getOrDefault("hours", hours)).trim()), 1, 336); }
                    catch (NumberFormatException ignored) {}

                    var res = buyOrders.createOrder(player.getUniqueId(), hand.asOne(), primary.id().key(),
                            pOpt.getAsLong(), qty, hours, player.hasPermission("aethershop.admin"));
                    player.sendMessage(AetherText.render(res.success()
                            ? "<green>✔ 求购单发布成功！已托管担保资金 <gold>" + fmtCurrency(ledger, primary.id().key(), res.escrowMinor())
                            : "<red>✖ 发布失败: <gray>" + res.code()));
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
        List<FormField> fields = new ArrayList<>();
        if (prod.canBuy() && prod.canSell()) {
            fields.add(new SelectField("side", AetherText.render("<aqua>交易方向"), List.of(
                    new SelectOption("BUY", AetherText.render("<green>购买 (从官服买入)"), defaultSide == TradeSide.BUY),
                    new SelectOption("SELL", AetherText.render("<yellow>出售 (卖给官服回收)"), defaultSide == TradeSide.SELL)
            )));
        }
        fields.add(new NumberRangeField("qty", AetherText.render("<aqua>选择数量"), 1f, 576f, 16f, 1f));
        List<QuickAction> presets = List.of(
                new QuickAction("q1", AetherText.render("<white>x1")),
                new QuickAction("q16", AetherText.render("<white>x16")),
                new QuickAction("q64", AetherText.render("<gold>x64")),
                new QuickAction("q256", AetherText.render("<aqua>x256"))
        );
        AetherDialogs.nativeDialogs().showActionForm(
                plugin, player,
                AetherText.render(defaultSide == TradeSide.BUY ? "<green><bold>自定义数量交易</bold>" : "<yellow><bold>自定义数量交易</bold>"),
                AetherText.render("<gray>严格解析连续边际积分计价，零大单套利"),
                fields, presets,
                AetherText.render("<green>确认交易"),
                AetherText.render("<gray>返回商店"),
                DialogOptions.DEFAULT.withColumns(4).withItemPreview(prod.displayItem().createStack(), null)
                        .withOnCancel(reopen),
                (actionId, values) -> {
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
        List<QuickAction> quick = new ArrayList<>();
        quick.add(new QuickAction("min", AetherText.render("<yellow>最低加价 (" + minStr + ")")));
        if (a.buyoutPrice() > 0L) {
            quick.add(new QuickAction("buyout", AetherText.render("<green>直接秒杀 (" + MoneyMath128.formatMinor(a.buyoutPrice(), scale) + ")")));
        }
        AetherDialogs.nativeDialogs().showActionForm(
                plugin, player,
                AetherText.render("<gold><bold>参与竞拍出价</bold>"),
                AetherText.render("<gray>防狙击自动延时 · 被超价时冻结资金瞬间原路退还"),
                List.of(new TextField("bid", AetherText.render("<gold>出价金额"), minStr, 32)),
                quick,
                AetherText.render("<green>确认出价"),
                AetherText.render("<gray>返回"),
                DialogOptions.DEFAULT.withColumns(2).withItemPreview(a.itemStack(), null)
                        .withOnCancel(() -> openAuctionBrowser(player, stateOf(player).auctionFilter, false)),
                (actionId, values) -> {
                    if ("buyout".equals(actionId)) {
                        var res = auctions.buyNow(player.getUniqueId(), a.auctionId());
                        player.sendMessage(AetherText.render(res.success()
                                ? "<green>✔ 秒杀成功！请前往 <white>/escrow <green>领取拍品。"
                                : "<red>✖ 秒杀失败: " + res.code()));
                        openAuctionBrowser(player, stateOf(player).auctionFilter, false);
                        return;
                    }
                    long bidMinor = minBid;
                    if (!"min".equals(actionId)) {
                        var parsed = ShopMath.parsePriceMinor(String.valueOf(values.getOrDefault("bid", minStr)), scale);
                        if (parsed.isEmpty()) {
                            player.sendMessage(AetherText.render("<red>无效出价金额。"));
                            return;
                        }
                        bidMinor = parsed.getAsLong();
                    }
                    var res = auctions.placeBid(player.getUniqueId(), a.auctionId(), bidMinor);
                    player.sendMessage(AetherText.render(res.success()
                            ? "<green>✔ 出价成功！" + (res.extended() ? " <aqua>(触发防狙击自动延时!)" : "")
                            : "<red>✖ 出价失败: <gray>" + res.code()));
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
            player.sendMessage(AetherText.render("<red>你无法传送到该岛屿商店（已被封禁或岛屿已锁定）。"));
            return;
        }
        player.closeInventory();
        EcosystemBridges.teleportSafely(player, target);
        player.sendMessage(AetherText.render("<green>✔ 已传送至目标箱子商店！"));
    }

    public void sendMetricsReport(CommandSender sender) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        EconomyReports reports = reportsSupplier.get();
        sender.sendMessage(AetherText.render("<gradient:#38bdf8:#34d399><bold>═══ AetherShop 宏观经济实时报告 ═══</bold></gradient>"));
        sender.sendMessage(AetherText.render(
                "<gray>流动性池: <white>" + market.pools().size()
                + " <dark_gray>| <gray>箱子商店: <white>" + playerShops.totalShopCount()
                + " <dark_gray>| <gray>拍卖行: <white>" + auctions.activeCount()
                + " <dark_gray>| <gray>求购单: <white>" + buyOrders.activeCount()
        ));
        if (ledger != null && reports != null) {
            CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(null);
            if (primary != null) {
                reports.snapshot(primary.id(), Instant.now().minus(24, ChronoUnit.HOURS)).thenAccept(snap -> {
                    long faucet = snap.channels().values().stream().mapToLong(f -> f.faucet().longValue()).sum();
                    long sink = snap.channels().values().stream().mapToLong(f -> f.sink().longValue()).sum();
                    long p2p = snap.channels().values().stream().mapToLong(f -> f.p2p().longValue()).sum();
                    String sym = primary.symbol();
                    int scale = primary.scale();
                    sender.sendMessage(AetherText.render(
                            "<gold>[" + primary.displayName() + " 24h] <gray>M2总供应: <white>" + sym + MoneyMath128.formatMinor(snap.supply().longValue(), scale)
                            + " <dark_gray>| <green>印钞: +" + sym + MoneyMath128.formatMinor(faucet, scale)
                            + " <dark_gray>| <red>回收: -" + sym + MoneyMath128.formatMinor(sink, scale)
                            + " <dark_gray>| <aqua>P2P流通: " + sym + MoneyMath128.formatMinor(p2p, scale)
                    ));
                });
            }
        }
    }

    private void fillOrderFromInventory(Player player, BuyOrderService.BuyOrder order) {
        ItemStack proto = order.prototype();
        ItemSignature sig = BuyOrderService.canonicalOrderSignature(proto);
        int has = InventoryOps.countMatching(player.getInventory(), sig, false);
        if (has <= 0) {
            player.sendMessage(AetherText.render("<red>你的背包中没有匹配的物品可供货。"));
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
            player.sendMessage(AetherText.render("<green>✔ 供货成功！成交 <white>x" + report.totalFilled()
                    + " <gray>| 实得 <gold>" + fmtCurrency(ledgerSupplier.get(), order.currencyKey(), net)));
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

    private List<AdminEmcCard> buildAdminEmcCards(String view) {
        var emc = market.emc();
        if (emc == null) return List.of();
        List<AdminEmcCard> out = new ArrayList<>();
        if ("DERIVED".equals(view)) {
            ShopDsl.ShopSpec emcShop = emc.catalog().shops().get(com.aether.shop.plugin.emc.EmcCatalog.SHOP);
            if (emcShop != null) {
                for (var prod : emcShop.products().values()) {
                    String cat = emc.categories().getOrDefault(prod.productId(), "decor");
                    String status = (prod.canBuy() ? "<green>可买" : "<red>禁买") + " <dark_gray>/ " + (prod.canSell() ? "<yellow>可卖" : "<red>禁卖");
                    out.add(new AdminEmcCard(
                            prod.productId(),
                            prod.displayItem().createStack(),
                            "<aqua>" + prod.productId(),
                            "<gray>分类: <white>" + cat + " <dark_gray>| " + status + "\n<yellow>左键详情 · 右键查看依赖树"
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
                        "<yellow>✂ 切边: <white>" + cut.key(),
                        "<gray>输出: <white>" + cut.output() + "\n<dark_gray>由 Plan A 熔炼切边规则维护"
                ));
            }
            for (String bi : market.config().emc().items()) {
                out.add(new AdminEmcCard(bi, new ItemStack(Material.BARRIER),
                        "<red>✖ 黑名单物品: <white>" + bi, "<gray>已从 EMC 自动衍生中屏蔽"));
            }
            for (String br : market.config().emc().recipes()) {
                out.add(new AdminEmcCard(br, new ItemStack(Material.BARRIER),
                        "<red>✖ 黑名单配方: <white>" + br, "<gray>已从 EMC 配方扫描中屏蔽"));
            }
            return out;
        }
        for (var advice : emc.advice()) {
            var item = emc.items().get(advice.item());
            String samples = advice.unlocks().isEmpty() ? "无"
                    : String.join("、", advice.unlocks().stream().limit(4).toList());
            out.add(new AdminEmcCard(
                    advice.item(),
                    item == null ? new ItemStack(Material.PAPER) : item.createStack(),
                    "<gold><bold>" + advice.item() + "</bold>",
                    "<gray>立即解锁: <green>+" + advice.unlocks().size() + " <dark_gray>| <gray>总关联: <aqua>" + advice.reach()
                            + "\n<dark_gray>示例: <gray>" + samples
                            + "\n<yellow>左键上架原子 · 右键看完整清单"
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
                    markupHint = " <dark_gray>(含 +" + pct + "% 加工费)";
                }
                String priceLabel = (buyQ.netMinor() == 0L && buyQ.currencyLegs().isEmpty())
                        ? (prod.buyCosts().isEmpty() ? "<aqua>免费领取" : "<gold>以物易物")
                        : "<gold>" + formatQuote(ledger, buyQ);
                lines.add("<green>买入价: " + priceLabel + markupHint);
            }
        }
        if (!prod.giveItem()) {
            lines.add("<light_purple>✦ 虚拟权益/指令商品 <dark_gray>(购买自动生效，不占背包)");
        }
        if (prod.canSell()) {
            TradeQuote sellQ = pipeline.quoteServerProduct(prod, TradeSide.SELL, ch, player.getUniqueId(), 1, true);
            if (sellQ != null) {
                String retHint = "";
                if (isEmcDerived && market.config().emc().retention() < 0.9999) {
                    int pct = (int) Math.round(market.config().emc().retention() * 100.0);
                    retHint = " <dark_gray>(" + pct + "% 原料折算)";
                }
                lines.add("<yellow>回收价: <gold>" + formatQuote(ledger, sellQ) + retHint);
            }
        }
        if (prod.liquidityPoolId() != null) {
            LiquidityPool pool = market.pool(prod.liquidityPoolId());
            if (pool != null) {
                long now = System.currentTimeMillis();
                double stock = pool.effectiveStock(now);
                double median = pool.effectiveMedian();
                String trend = stock < median * 0.9 ? "<red>▲ 稀缺溢价" : (stock > median * 1.1 ? "<aqua>▼ 供应充裕" : "<gray>● 供需均衡");
                lines.add("<dark_gray>行情: " + trend + " <aqua>" + market.renderSparkline(pool.id(), 12));
                var promo = market.activePromotions().get(pool.id());
                if (promo != null && promo.isActive(now)) {
                    lines.add("<light_purple>✦ " + promo.label() + " (-" + (int) Math.round(promo.buyDiscountRate() * 100.0) + "%)");
                }
            }
        }
        if (isEmcDerived) {
            var route = market.composition(prod, System.currentTimeMillis());
            if (route != null) {
                lines.add("<gray>▸ 实时最优材料构成 <dark_gray>(" + route.recipe() + ")");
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
                    lines.add("<dark_gray>  · <white>" + item + " <gray>×" + String.format(Locale.ROOT, "%.4g", weight)
                            + " " + pctBadge + " <aqua>" + market.renderSparkline(poolId, 8));
                });
                lines.add("<dark_gray>▸ 买卖将实时同步影响上述 " + route.units().size() + " 个原材料池");
            }
            if (!prod.buyConditionRaw().isEmpty()) {
                int playerPhase = market.progression().snapshotOrDefault(player.getUniqueId()).currentPhaseOrder();
                lines.add(resolveFriendlyPhaseHint(prod.buyConditionRaw(), playerPhase));
            }
        }
        // Evaluate and append conditional DSL lore-hints!
        lines.addAll(pipeline.resolveVisibleLoreHints(player, prod));
        long now = System.currentTimeMillis();
        if (prod.limits().player().maxBuy() > 0L) {
            long used = market.getBoughtCount(player.getUniqueId().toString(), prod.qualifiedId(), now);
            lines.add("<gray>个人限购: <white>" + used + " / " + prod.limits().player().maxBuy());
        }
        if (prod.limits().server().maxBuy() > 0L) {
            long used = market.getBoughtCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), now);
            lines.add("<gray>全服库存: <white>" + Math.max(0L, prod.limits().server().maxBuy() - used) + " / " + prod.limits().server().maxBuy());
        }
        lines.add("");
        if (editing) {
            lines.add("<light_purple><bold>[编辑模式] 点击打开在线 Dialog 编辑器</bold>");
        } else if (!isEmcDerived) {
            if (prod.canBuy()) lines.add("<dark_gray>▸ <green>左键买 x1 <dark_gray>| <green>Shift+左键选量");
            if (prod.canSell()) lines.add("<dark_gray>▸ <yellow>右键卖 x1 <dark_gray>| <yellow>Shift+右键精确最大可卖");
        }
        return String.join("\n", lines);
    }

    private String resolveFriendlyPhaseHint(List<String> buyConds, int playerPhase) {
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
                    .filter(r -> r.order() == requiredPhase).map(r -> r.id()).findFirst().orElse("阶段 " + requiredPhase);
            if (playerPhase < requiredPhase) {
                return "<red>🔒 需推进单方块至 <yellow>[" + phaseName + "] <red>解锁购买（继承自原材料）";
            }
            return "<green>✔ 已解锁单方块阶段条件 <dark_gray>(" + phaseName + ")";
        }
        return "<gray>购买条件: <yellow>" + String.join("、", buyConds);
    }

    private List<ModEntry> buildModerationList(String filter) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        List<ModEntry> out = new ArrayList<>();
        if ("ALL".equals(filter) || "PSHOP".equals(filter)) {
            for (var s : playerShops.allShops()) {
                out.add(new ModEntry("<green>箱子商店", s.shopId(), s.ownerUuid(),
                        fmtCurrency(ledger, s.currencyKey(), s.unitPriceMinor()),
                        s.world() + " (" + s.blockX() + "," + s.blockY() + "," + s.blockZ() + ") 库存:" + s.cachedStock(),
                        s.prototype()));
            }
        }
        if ("ALL".equals(filter) || "AUCTION".equals(filter)) {
            for (var a : auctions.query(QueryFilterState.DEFAULT)) {
                out.add(new ModEntry("<gold>拍卖行", a.auctionId(), a.sellerUuid(),
                        fmtCurrency(ledger, a.currencyKey(), a.currentPrice()),
                        a.mode() == AuctionHouseService.MODE_BIN ? "BIN" : "BID",
                        a.itemStack()));
            }
        }
        if ("ALL".equals(filter) || "BUYORDER".equals(filter)) {
            for (var o : buyOrders.query(QueryFilterState.DEFAULT)) {
                out.add(new ModEntry("<aqua>求购单", o.orderId(), o.buyerUuid(),
                        fmtCurrency(ledger, o.currencyKey(), o.unitPriceMinor()),
                        "剩余 " + o.qtyRemaining() + "/" + o.qtyTotal(),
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

    private String formatAuctionPremiumLine(AuctionHouseService.Auction a, ItemStack stack) {
        long serverUnit = estimateServerBuyMinor(stack);
        if (serverUnit <= 0L) return "";
        long refTotal = ShopMath.multiplyClamped(serverUnit, Math.max(1, stack.getAmount()));
        if (refTotal <= 0L) return "";
        double pct = ((double) (a.currentPrice() - refTotal) / refTotal) * 100.0;
        return pct <= -1.0
                ? String.format(Locale.ROOT, "<green>✦ 低于官价 %.1f%%\n", Math.abs(pct))
                : (pct >= 1.0 ? String.format(Locale.ROOT, "<red>▲ 溢价官服 +%.1f%%\n", pct) : "<gray>● 贴近官服价\n");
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
                ? messages.raw("shop.overflow-escrow", " <yellow>(溢出 {count} 件已存入 /escrow)")
                        .replace("{count}", String.valueOf(res.escrowedItems()))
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

    private static Material resolveMaterialFromItemKey(String key) {
        if (key == null) return Material.PAPER;
        String clean = key.replace("m:minecraft:", "").replace("v:minecraft:", "").toUpperCase(Locale.ROOT);
        Material m = Material.matchMaterial(clean);
        return m != null ? m : Material.PAPER;
    }
}
