package com.aether.shop.plugin;

import com.aether.action.Action;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.EconomyReports;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.gui.reactive.SlotSubscriptionBus;
import com.aether.loop.ShardedEventLoop;
import com.aether.protection.ProtectionService;
import com.aether.protection.RegionQuotaService;
import com.aether.runtime.notify.BatchedPlayerNotifier;
import com.aether.shop.api.AetherShopAPI;
import com.aether.shop.api.progression.OneBlockProgressionProvider;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.cmd.ShopCommands;
import com.aether.shop.plugin.config.ShopMessages;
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
import com.aether.shop.plugin.ui.ShopMenus;
import com.aether.shop.plugin.ui.WorthPacketOverlay;
import com.aether.text.TagArgs;
import com.aether.kernel.AetherPlugin;
import com.aether.kernel.ModuleContext;
import com.aether.kernel.ModuleGraph;
import com.aether.kernel.ReloadPrepared;
import com.aether.runtime.hub.AetherServices;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * AetherShop — Modern Paper 26.3 / Java 25 OneBlock Dynamic Economy &amp; Shop Ecosystem.
 *
 * <p>Powered by {@link AetherPlugin} microkernel with DAG module lifecycle, atomic two-phase
 * hot-reload, {@link com.aether.runtime.scheduler.ScopedScheduler}, lock-free {@link AetherServices},
 * and unified {@link com.aether.runtime.diagnostics.DiagnosticsRegistry} telemetry.
 */
public final class AetherShopPlugin extends AetherPlugin {

    private static final List<String> DEFAULT_RESOURCES = List.of(
            "config.yml", "settings/emc_overrides.yml", "menus/emc_catalog.yml",
            "settings/liquidity_pools.yml",
            "settings/contracts.yml",
            "templates/progressive_sell.yml",
            "shops/demo_minerals.yml",
            "shops/demo_black_market.yml"
    );

    private @Nullable ShardedEventLoop expiryLoop;

    private @Nullable ShopDatabase database;
    private @Nullable ShopMessages shopMessages;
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
    private @Nullable com.aether.shop.plugin.ui.ShopDialogHost dialogs;
    private ShopPluginConfig activeConfig;

    @Override
    protected void installModules(ModuleGraph graph) {
        graph.addModule("configuration", this::startConfiguration);
        graph.addModule("storage", this::startStorage, "configuration");
        graph.addModule("market", this::startMarket, "storage");
        graph.addModule("commerce", this::startCommerce, "market");
        graph.addModule("playershops", this::startPlayerShops, "commerce");
        graph.addModule("interface", this::startInterface, "playershops");
        graph.addModule("tasks", this::startTasks, "interface");
    }

    private void startConfiguration(ModuleContext ctx) {
        saveDefaultResourcesIfMissing();
        Path dataDir = getDataFolder().toPath();
        this.activeConfig = ShopPluginConfig.load(dataDir.resolve("config.yml"));
        this.shopMessages = new ShopMessages(this);
        this.dialogs = ctx.track(new com.aether.shop.plugin.ui.ShopDialogHost(this, shopMessages.bundle()));
        this.dialogs.reload();
        ctx.onClose(() -> { dialogs = null; shopMessages = null; });
        ctx.onReload(() -> {
            ShopPluginConfig next = ShopPluginConfig.load(dataDir.resolve("config.yml"));
            return ReloadPrepared.of(
                    () -> this.activeConfig = next,
                    () -> {
                        if (shopMessages != null) shopMessages.reload();
                        if (dialogs != null) dialogs.reload();
                    }
            );
        });
    }

    private void startStorage(ModuleContext ctx) throws Exception {
        Path dataDir = getDataFolder().toPath();
        this.database = ctx.track(new ShopDatabase(dataDir));
        this.escrowService = new EscrowService(database);
        this.defaultProgression = new RuleBasedProgressionProvider(activeConfig.progressionPhases());
        ctx.registerService(OneBlockProgressionProvider.class, defaultProgression, ServicePriority.Low);
        this.subscriptionBus = new SlotSubscriptionBus(this, 3L);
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

    private void startMarket(ModuleContext ctx) throws Exception {
        Path dataDir = getDataFolder().toPath();
        Action.Registry shopActions = ShopActionRegistry.create(
                () -> this.marketService, () -> this.shopMenus);
        this.marketService = new MarketService(
                dataDir, database, activeConfig,
                this::resolveLedger, this::resolveProgression,
                subscriptionBus, shopActions, getLogger()
        );
        ctx.onClose(() -> {
            marketService.flushDirtyState();
            marketService.shutdownWorthDebouncer();
            marketService = null;
        });
        ctx.registerService(PricingEngineSPI.class, marketService, ServicePriority.High);
        ctx.registerService(AetherShopAPI.class, marketService, ServicePriority.Normal);
        this.transactionPipeline = ctx.track(new TransactionPipeline(this, marketService, escrowService, shopMessages, this::resolveLedger));
        ctx.onClose(() -> transactionPipeline = null);
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (marketService != null) {
                marketService.reloadCatalog(activeConfig);
                marketService.rescanRecipes();
            }
        }, () -> {}));
    }

    private void startCommerce(ModuleContext ctx) throws Exception {
        this.expiryLoop = new ShardedEventLoop(0, 1, "AetherShop-Expiry", null,
                ex -> getLogger().warning("Expiry task error: " + ex.getMessage()));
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
                p.getScheduler().run(this, _ -> shopMessages.send(p, "notify.buyorder-filled", ShopMessages.tag("qty", qtyFilled)), null);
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
            public void onSold(java.util.UUID sellerUuid, java.util.UUID buyerUuid, String currencyKey, long sellerNetMinor) {
                String payout = formatMoney(currencyKey, sellerNetMinor);
                notifyOnline(sellerUuid, "notify.auction-sold", ShopMessages.tag("payout", payout));
                notifyOnline(buyerUuid, "notify.auction-won");
            }
            @Override
            public void onOutbid(java.util.UUID prevBidderUuid, String currencyKey, long refundMinor) {
                notifyOnline(prevBidderUuid, "notify.auction-outbid", ShopMessages.tag("refund", formatMoney(currencyKey, refundMinor)));
            }
            @Override
            public void onExpired(java.util.UUID sellerUuid) {
                notifyOnline(sellerUuid, "notify.auction-expired");
            }
        });
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (auctionHouseService != null) auctionHouseService.setConfig(activeConfig);
            if (buyOrderService != null) buyOrderService.setConfig(activeConfig);
        }, () -> {}));
    }

    private void startPlayerShops(ModuleContext ctx) throws Exception {
        ProtectionService protection = ProtectionService.sharedOrLocal(this, getSLF4JLogger(), "aethershop.admin");
        RegionQuotaService quotaService = new RegionQuotaService();
        this.ownerNotifier = ctx.track(new BatchedPlayerNotifier<>(
                this,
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
                this, database, escrowService, transactionPipeline.gate(),
                activeConfig, this::resolveLedger, protection, quotaService, ownerNotifier
        );
        PlayerShopListener pshopListener = new PlayerShopListener(this, playerShopService, marketService, shopMessages, dialogs, this::resolveLedger);
        this.hologramManager = ctx.track(new PlayerShopHologramManager(
                this, activeConfig.playerShopHologramViewDistance(), shopMessages, this::resolveLedger, pshopListener::onHologramInteract
        ));
        this.playerShopService.setVisualListener(hologramManager);
        ctx.registerListener(pshopListener);

        EcosystemBridges.registerSkyLifecycleListener(
                this,
                islandId -> {
                    int n = playerShopService.liquidateIsland(islandId);
                    if (n > 0) getLogger().info("Liquidated " + n + " player shops for deleted/reset island " + islandId + " into Escrow.");
                },
                (islandId, newOwner) -> playerShopService.transferIslandOwner(islandId, newOwner)
        );
        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (playerShopService != null) playerShopService.setConfig(activeConfig);
        }, () -> {}));
    }

    private void startInterface(ModuleContext ctx) {
        Path dataDir = getDataFolder().toPath();
        this.worthOverlay = ctx.track(new WorthPacketOverlay(marketService, shopMessages, activeConfig.worthOverlayEnabled()));
        var discovery = new com.aether.shop.plugin.emc.LateRecipeDiscoveryCoordinator(this, marketService, dataDir);
        this.worthOverlay.recipeSent(discovery::recipesSent);
        discovery.request();
        this.worthOverlay.register();

        this.sellBasketService = ctx.track(new SellBasketService(
                this, marketService, transactionPipeline, buyOrderService, escrowService, worthOverlay, shopMessages, this::resolveLedger
        ));
        this.adminEditor = new AdminShopEditor(this, dataDir, marketService, shopMessages, dialogs, this::reloadPlugin);
        this.shopMenus = new ShopMenus(
                this, marketService, transactionPipeline, playerShopService,
                auctionHouseService, buyOrderService, escrowService,
                sellBasketService, adminEditor, subscriptionBus, shopMessages, dialogs,
                this::resolveLedger, this::resolveReports, this::reloadPlugin
        );
        ctx.registerListener(shopMenus);

        AutoCloseable placeholderHandle = ShopPlaceholders.register(
                this, marketService, playerShopService, auctionHouseService, buyOrderService, escrowService, this::resolveLedger
        );
        if (placeholderHandle != null) ctx.track(placeholderHandle);

        new ShopCommands(
                this, marketService, transactionPipeline, playerShopService,
                auctionHouseService, buyOrderService, escrowService,
                sellBasketService, adminEditor, shopMenus, shopMessages,
                this::resolveLedger, this::reloadPlugin
        ).register();

        ctx.onReload(() -> ReloadPrepared.of(() -> {
            if (worthOverlay != null) {
                worthOverlay.setEnabled(activeConfig.worthOverlayEnabled());
                if (shopMessages != null) worthOverlay.refreshTemplates(shopMessages);
            }
        }, () -> {
            if (shopMenus != null) shopMenus.reloadMenus();
        }));
    }

    private void startTasks(ModuleContext ctx) {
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

        sched.runGlobalTimer(_ -> {
            if (hologramManager != null) hologramManager.advanceItemSpin(10);
        }, 20L, 10L);

        sched.runGlobalLater(() -> {
            if (!isEnabled()) return;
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

        getLogger().info("AetherShop enabled: pools=" + marketService.pools().size()
                + ", shops=" + marketService.catalog().shops().size()
                + ", playerShops=" + playerShopService.totalShopCount()
                + ", auctions=" + auctionHouseService.activeCount()
                + ", buyOrders=" + buyOrderService.activeCount());
    }

    public void reloadPlugin() {
        var report = reloader().reloadSync();
        if (report instanceof com.aether.kernel.ReloadReport.Failure fail) {
            throw new IllegalStateException("AetherShop reload failed in module '" + fail.failedModuleId() + "': " + fail.message(), fail.cause());
        }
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
        Path dataDir = getDataFolder().toPath();
        for (String id : com.aether.shop.plugin.ui.ShopDialogHost.IDS) {
            String resource = "dialogs/shop/" + id + ".yml";
            if (!Files.exists(dataDir.resolve(resource))) saveResource(resource, false);
        }
        for (String rel : DEFAULT_RESOURCES) {
            if (!Files.exists(dataDir.resolve(rel))) {
                saveResource(rel, false);
            }
        }
    }

    private void notifyOnline(java.util.UUID playerUuid, String msgKey, net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... tags) {
        if (playerUuid == null || shopMessages == null) return;
        var p = Bukkit.getPlayer(playerUuid);
        if (p != null && p.isOnline()) {
            p.getScheduler().run(this, _ -> shopMessages.send(p, msgKey, tags), null);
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
