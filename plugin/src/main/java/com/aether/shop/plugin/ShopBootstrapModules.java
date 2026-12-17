package com.aether.shop.plugin;

import com.aether.action.Action;
import com.aether.config.bind.SyncMode;
import com.aether.config.bind.UnknownKeyPolicy;
import com.aether.config.core.ConfigManager;
import com.aether.config.interpolate.InterpolationMode;
import com.aether.config.paper.MessageBundle;
import com.aether.config.paper.PaperDiagnostics;
import com.aether.config.yaml.YamlFormat;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.EconomyReports;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.gui.reactive.SlotSubscriptionBus;
import com.aether.item.CustomContentReloadBridge;
import com.aether.kernel.ComponentContext;
import com.aether.kernel.ComponentLifecycle;
import com.aether.kernel.ReloadPrepared;
import com.aether.loop.ShardedEventLoop;
import com.aether.protection.ProtectionService;
import com.aether.protection.RegionQuotaService;
import com.aether.runtime.hub.AetherServices;
import com.aether.runtime.notify.BatchedPlayerNotifier;
import com.aether.shop.api.AetherShopAPI;
import com.aether.shop.api.progression.OneBlockProgressionProvider;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.cmd.ShopCommands;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.hook.EcosystemBridges;
import com.aether.shop.plugin.hook.ShopPlaceholders;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.progression.RuleBasedProgressionProvider;
import com.aether.shop.plugin.pshop.PlayerShopHologramManager;
import com.aether.shop.plugin.pshop.PlayerShopListener;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.tx.ShopActionRegistry;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.ui.AdminShopEditor;
import com.aether.shop.plugin.ui.SellBasketService;
import com.aether.shop.plugin.ui.ShopDialogHost;
import com.aether.shop.plugin.ui.ShopMenus;
import com.aether.shop.plugin.ui.WorthPacketOverlay;
import com.aether.text.TagArgs;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * Kernel module implementations for {@link AetherShopPlugin}, keeping the plugin entrypoint thin (&lt;60 lines).
 */
final class ShopBootstrapModules implements ComponentLifecycle.Loadable,
        ComponentLifecycle.Enableable, ComponentLifecycle.PostEnableable {

    private static final List<String> DEFAULT_RESOURCES = List.of(
            "config.yml", "settings/emc_overrides.yml", "menus/emc_catalog.yml",
            "settings/liquidity_pools.yml",
            "settings/contracts.yml",
            "templates/progressive_sell.yml",
            "shops/demo_minerals.yml",
            "shops/demo_black_market.yml"
    );

    private final AetherShopPlugin plugin;

    private @Nullable ShardedEventLoop expiryLoop;
    private @Nullable ShopDatabase database;
    private @Nullable ConfigManager configManager;
    private @Nullable MessageBundle shopMessages;
    private @Nullable EscrowService escrowService;
    private @Nullable RuleBasedProgressionProvider defaultProgression;
    private @Nullable SlotSubscriptionBus subscriptionBus;
    private @Nullable MarketService marketService;
    private @Nullable TransactionPipeline transactionPipeline;
    private @Nullable BuyOrderService buyOrderService;
    private @Nullable AuctionHouseService auctionHouseService;
    private @Nullable BatchedPlayerNotifier<PlayerShopService.OwnerSaleBatch> ownerNotifier;
    private @Nullable PlayerShopService playerShopService;
    private @Nullable PlayerShopHologramManager hologramManager;
    private @Nullable WorthPacketOverlay worthOverlay;
    private @Nullable SellBasketService sellBasketService;
    private @Nullable AdminShopEditor adminEditor;
    private @Nullable ShopMenus shopMenus;
    private @Nullable ShopDialogHost dialogs;
    private ShopPluginConfig activeConfig;

    ShopBootstrapModules(AetherShopPlugin plugin) {
        this.plugin = plugin;
    }

    static ConfigManager createConfigManager() {
        return ConfigManager.builder()
                .format(YamlFormat.create())
                .syncMode(SyncMode.PATCH_MISSING)
                .unknownKeys(UnknownKeyPolicy.IGNORE)
                .strictMode(false)
                .interpolation(InterpolationMode.ENV_AND_SYS)
                .build();
    }

    @Override
    public void load(ComponentContext ctx) throws Exception {
        startConfiguration(ctx);
        startStorage(ctx);
        startMarket(ctx);
    }

    @Override
    public void enable(ComponentContext ctx) throws Exception {
        startCommerce(ctx);
        startPlayerShops(ctx);
        startInterface(ctx);
    }

    @Override
    public void postEnable(ComponentContext ctx) {
        startTasks(ctx);
    }

    void startConfiguration(ComponentContext ctx) {
        saveDefaultResourcesIfMissing();
        Path dataDir = plugin.getDataFolder().toPath();
        this.activeConfig = ShopPluginConfig.load(dataDir.resolve("config.yml"));
        this.configManager = createConfigManager();
        this.shopMessages = MessageBundle.loadDefault(
                configManager, dataDir, PaperDiagnostics.resourceProvider(plugin),
                "zh_CN", "lang/zh_CN.yml", "lang/en_US.yml"
        );
        this.dialogs = ctx.track(new ShopDialogHost(plugin, shopMessages));
        this.dialogs.reload();
        ctx.onClose(() -> { dialogs = null; shopMessages = null; configManager = null; });
        ctx.onReload(() -> {
            ShopPluginConfig next = ShopPluginConfig.load(dataDir.resolve("config.yml"));
            return ReloadPrepared.of(
                    () -> {
                        this.activeConfig = next;
                        if (shopMessages != null) shopMessages.reload();
                        if (worthOverlay != null) {
                            worthOverlay.setEnabled(next.worthOverlayEnabled());
                            worthOverlay.refreshTemplates(shopMessages);
                        }
                    },
                    () -> {
                        if (dialogs != null) dialogs.reload();
                    }
            );
        });
    }

    void startStorage(ComponentContext ctx) throws Exception {
        Path dataDir = plugin.getDataFolder().toPath();
        this.database = ctx.track(new ShopDatabase(dataDir));
        this.escrowService = new EscrowService(database);
        this.defaultProgression = new RuleBasedProgressionProvider(activeConfig.progressionPhases());
        ctx.register(OneBlockProgressionProvider.class, defaultProgression, ServicePriority.Low);
        ctx.exportToBukkit(OneBlockProgressionProvider.class, defaultProgression, ServicePriority.Low);
        this.subscriptionBus = new SlotSubscriptionBus(plugin, 3L);
        ctx.onClose(() -> {
            subscriptionBus.clear();
            subscriptionBus = null;
            escrowService = null;
            database = null;
        });
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (defaultProgression != null) defaultProgression.reload(activeConfig.progressionPhases());
        }, () -> {}));
    }

    void startMarket(ComponentContext ctx) throws Exception {
        Path dataDir = plugin.getDataFolder().toPath();
        com.aether.action.ActionRegistry shopActions = ShopActionRegistry.bind(
                plugin, () -> this.marketService, () -> this.shopMenus);
        ctx.onClose(() -> shopActions.unregisterAll(plugin));
        this.marketService = new MarketService(
                dataDir, database, activeConfig,
                this::resolveLedger, this::resolveProgression,
                subscriptionBus, shopActions, plugin.getLogger()
        );
        ctx.onClose(() -> {
            marketService.flushDirtyState();
            marketService.shutdownWorthDebouncer();
            marketService = null;
        });
        ctx.register(PricingEngineSPI.class, marketService, ServicePriority.High);
        ctx.exportToBukkit(PricingEngineSPI.class, marketService, ServicePriority.High);
        ctx.register(AetherShopAPI.class, marketService, ServicePriority.Normal);
        ctx.exportToBukkit(AetherShopAPI.class, marketService, ServicePriority.Normal);
        this.transactionPipeline = ctx.track(new TransactionPipeline(plugin, marketService, escrowService, shopMessages, this::resolveLedger));
        ctx.onClose(() -> transactionPipeline = null);
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (marketService != null) {
                marketService.reloadCatalog(activeConfig);
                marketService.rescanRecipes();
            }
        }, () -> {}));
    }

    void startCommerce(ComponentContext ctx) throws Exception {
        this.expiryLoop = new ShardedEventLoop(0, 1, "AetherShop-Expiry", null,
                ex -> plugin.getLogger().warning("Expiry task error: " + ex.getMessage()));
        this.expiryLoop.start();
        ctx.onClose(() -> {
            expiryLoop.shutdown(2000L);
            expiryLoop = null;
        });

        this.buyOrderService = new BuyOrderService(
                database, escrowService, transactionPipeline.gate(),
                expiryLoop, activeConfig, this::resolveLedger
        );
        this.buyOrderService.setOnBookChanged(marketService::rebuildWorthSnapshot);
        this.buyOrderService.setFillNotifier((buyerUuid, qtyFilled) -> {
            var p = Bukkit.getPlayer(buyerUuid);
            if (p != null && p.isOnline() && shopMessages != null) {
                p.getScheduler().run(plugin, _ -> shopMessages.send(p, "notify.buyorder-filled", MessageBundle.unparsed("qty", qtyFilled)), null);
            }
        });
        this.marketService.setBestBuyOrderLookup(buyOrderService::bestUnitPriceMinor);
        this.transactionPipeline.setBuyOrderService(buyOrderService);

        this.auctionHouseService = new AuctionHouseService(
                database, escrowService, transactionPipeline.gate(),
                expiryLoop, activeConfig, this::resolveLedger
        );
        this.auctionHouseService.setNotifier(new AuctionHouseService.AuctionNotifier() {
            @Override
            public void onSold(UUID sellerUuid, UUID buyerUuid, String currencyKey, long sellerNetMinor) {
                String payout = formatMoney(currencyKey, sellerNetMinor);
                notifyOnline(sellerUuid, "notify.auction-sold", MessageBundle.unparsed("payout", payout));
                notifyOnline(buyerUuid, "notify.auction-won");
            }
            @Override
            public void onOutbid(UUID prevBidderUuid, String currencyKey, long refundMinor) {
                notifyOnline(prevBidderUuid, "notify.auction-outbid", MessageBundle.unparsed("refund", formatMoney(currencyKey, refundMinor)));
            }
            @Override
            public void onExpired(UUID sellerUuid) {
                notifyOnline(sellerUuid, "notify.auction-expired");
            }
        });
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (auctionHouseService != null) auctionHouseService.setConfig(activeConfig);
            if (buyOrderService != null) buyOrderService.setConfig(activeConfig);
        }, () -> {}));
    }

    void startPlayerShops(ComponentContext ctx) throws Exception {
        ProtectionService protection = ProtectionService.sharedOrLocal(plugin, plugin.getSLF4JLogger(), "aethershop.admin");
        RegionQuotaService quotaService = RegionQuotaService.shared(plugin);
        this.ownerNotifier = ctx.track(new BatchedPlayerNotifier<>(
                plugin,
                PlayerShopService.OwnerSaleBatch::empty,
                b -> b.tradeCount().get() > 0,
                (owner, batch) -> {
                    EconomyLedgerService ledger = resolveLedger();
                    StringBuilder sb = new StringBuilder();
                    batch.currencyNetMinor().forEach((ck, atomic) -> {
                        long val = atomic.get();
                        if (val == 0L) return;
                        if (!sb.isEmpty()) sb.append(", ");
                        CurrencySpec spec = ledger != null ? ledger.currencies().find(ck).orElse(null) : null;
                        String sym = spec != null ? spec.symbol() : "";
                        int scale = spec != null ? spec.scale() : 2;
                        sb.append(val > 0 ? "<green>+" : "<red>-")
                          .append(sym).append(MoneyMath128.formatMinor(Math.abs(val), scale));
                    });
                    if (shopMessages != null) {
                        shopMessages.send(owner, "notify.pshop-digest", TagArgs.of(
                                "trades", batch.tradeCount().get(),
                                "items", batch.totalItems().get(),
                                TagArgs.parsed("net", sb.toString())
                        ));
                    }
                }
        ));
        this.ownerNotifier.start(200L);

        this.playerShopService = new PlayerShopService(
                plugin, database, escrowService, transactionPipeline.gate(),
                activeConfig, this::resolveLedger, protection, quotaService, ownerNotifier
        );
        PlayerShopListener pshopListener = new PlayerShopListener(plugin, playerShopService, marketService, shopMessages, dialogs, this::resolveLedger);
        this.hologramManager = ctx.track(new PlayerShopHologramManager(
                plugin, activeConfig.playerShopHologramViewDistance(), shopMessages, this::resolveLedger, pshopListener::onHologramInteract
        ));
        this.playerShopService.setVisualListener(hologramManager);
        ctx.registerListener(pshopListener);

        ctx.track(EcosystemBridges.registerSkyLifecycleListener(
                plugin,
                islandId -> {
                    int n = playerShopService.liquidateIsland(islandId);
                    if (n > 0) plugin.getLogger().info("Liquidated " + n + " player shops for deleted/reset island " + islandId + " into Escrow.");
                },
                (islandId, newOwner) -> playerShopService.transferIslandOwner(islandId, newOwner)
        ));
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (playerShopService != null) playerShopService.setConfig(activeConfig);
        }, () -> {}));
    }

    void startInterface(ComponentContext ctx) {
        Path dataDir = plugin.getDataFolder().toPath();
        this.worthOverlay = ctx.track(new WorthPacketOverlay(marketService, shopMessages, activeConfig.worthOverlayEnabled()));
        var discovery = new com.aether.shop.plugin.emc.LateRecipeDiscoveryCoordinator(plugin, marketService, dataDir);
        this.worthOverlay.recipeSent(discovery::recipesSent);
        discovery.request();
        this.worthOverlay.register(plugin);
        ctx.track(CustomContentReloadBridge.attach(plugin, _ -> discovery.request(true)));

        this.sellBasketService = ctx.track(new SellBasketService(
                plugin, marketService, transactionPipeline, buyOrderService, escrowService, worthOverlay, shopMessages, this::resolveLedger
        ));
        this.adminEditor = new AdminShopEditor(plugin, dataDir, marketService, shopMessages, dialogs, plugin::reloadPlugin);
        this.shopMenus = new ShopMenus(
                plugin, marketService, transactionPipeline, playerShopService,
                auctionHouseService, buyOrderService, escrowService,
                sellBasketService, adminEditor, subscriptionBus, configManager, shopMessages, dialogs,
                this::resolveLedger, this::resolveReports, plugin::reloadPlugin
        );
        ctx.registerListener(shopMenus);

        AutoCloseable placeholderHandle = ShopPlaceholders.register(
                plugin, marketService, playerShopService, auctionHouseService, buyOrderService, escrowService, this::resolveLedger
        );
        if (placeholderHandle != null) ctx.track(placeholderHandle);

        ctx.track(new ShopCommands(
                plugin, marketService, transactionPipeline, playerShopService,
                auctionHouseService, buyOrderService, escrowService,
                sellBasketService, adminEditor, shopMenus, shopMessages,
                this::resolveLedger, plugin::reloadPlugin
        )).register();

        ctx.onReload(() -> ReloadPrepared.of(() -> {
        }, () -> {
            if (shopMenus != null) shopMenus.reloadMenus();
        }));
    }

    void startTasks(ComponentContext ctx) {
        var sched = ctx.scheduler();
        sched.runAsyncTimer(_ -> {
            if (marketService != null) marketService.flushDirtyState();
        }, 5L, 5L, TimeUnit.SECONDS);

        sched.runAsyncTimer(_ -> {
            if (marketService != null) marketService.ensureRotationsAndContracts(System.currentTimeMillis());
        }, 60L, 60L, TimeUnit.SECONDS);

        sched.runGlobalTimer(_ -> {
            if (marketService != null) {
                marketService.sampleActivePlayers(Bukkit.getOnlinePlayers().size(), System.currentTimeMillis());
            }
        }, 18_000L, 18_000L);

        // 20-tick initial delay / 10-tick period (1s / 0.5s) on async scheduler; Netty flush coalescing
        // happens per viewer inside advanceItemSpin via PacketDispatcher.runInFrame.
        sched.runAsyncTimer(_ -> {
            if (hologramManager != null) hologramManager.advanceItemSpin(10);
        }, 1_000L, 500L, TimeUnit.MILLISECONDS);

        sched.runGlobalLater(() -> {
            if (!plugin.isEnabled()) return;
            if (playerShopService != null) {
                playerShopService.activateAlreadyLoadedChunks();
            }
        }, 20L);

        ctx.registerDiagnostics("economy", () -> {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("pools", marketService == null ? 0 : marketService.pools().size());
            m.put("shops", marketService == null ? 0 : marketService.catalog().shops().size());
            m.put("playerShops", playerShopService == null ? 0 : playerShopService.totalShopCount());
            m.put("auctions", auctionHouseService == null ? 0 : auctionHouseService.activeCount());
            m.put("buyOrders", buyOrderService == null ? 0 : buyOrderService.activeCount());
            return m;
        });

        plugin.getLogger().info("AetherShop enabled: pools=" + marketService.pools().size()
                + ", shops=" + marketService.catalog().shops().size()
                + ", playerShops=" + playerShopService.totalShopCount()
                + ", auctions=" + auctionHouseService.activeCount()
                + ", buyOrders=" + buyOrderService.activeCount());
    }

    private @Nullable EconomyLedgerService resolveLedger() {
        return AetherServices.find(EconomyLedgerService.class);
    }

    private @Nullable EconomyReports resolveReports() {
        return AetherServices.find(EconomyReports.class);
    }

    private OneBlockProgressionProvider resolveProgression() {
        OneBlockProgressionProvider provider = AetherServices.find(OneBlockProgressionProvider.class);
        return provider != null ? provider : (defaultProgression != null ? defaultProgression : new RuleBasedProgressionProvider(List.of()));
    }

    private void saveDefaultResourcesIfMissing() {
        Path dataDir = plugin.getDataFolder().toPath();
        for (String id : ShopDialogHost.IDS) {
            String resource = "dialogs/shop/" + id + ".yml";
            if (!Files.exists(dataDir.resolve(resource))) plugin.saveResource(resource, false);
        }
        for (String rel : DEFAULT_RESOURCES) {
            if (!Files.exists(dataDir.resolve(rel))) {
                plugin.saveResource(rel, false);
            }
        }
    }

    private void notifyOnline(UUID playerUuid, String msgKey, TagResolver... tags) {
        if (playerUuid == null || shopMessages == null) return;
        var p = Bukkit.getPlayer(playerUuid);
        if (p != null && p.isOnline()) {
            p.getScheduler().run(plugin, _ -> shopMessages.send(p, msgKey, tags), null);
        }
    }

    private String formatMoney(String currencyKey, long minor) {
        EconomyLedgerService ledger = resolveLedger();
        if (ledger != null) {
            CurrencySpec spec = ledger.currencies().find(currencyKey).orElse(null);
            if (spec != null) return spec.symbol() + MoneyMath128.formatMinor(minor, spec.scale());
        }
        return MoneyMath128.formatMinor(minor, 2);
    }
}
