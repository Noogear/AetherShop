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
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.plugin.ServicePriority;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * AetherShop — Modern Paper 26.3 / Java 25 OneBlock Dynamic Economy &amp; Shop Ecosystem.
 *
 * <p>Unifies Dynamic ServerShop (Shared Liquidity Pools, 7 pricing curves, recipe-derived pricing,
 * Demand Contracts, Black Market rotations), QuickShop-style PlayerShops (with AetherChests &amp;
 * AetherSky lifecycle integration), Anti-Snipe AuctionHouse, Escrow-funded BuyOrders, Sell Basket
 * with Netty Worth Overlay, and Paper 26.3 native Dialog editing into one cohesive architecture.
 */
public final class AetherShopPlugin extends JavaPlugin {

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
    private @Nullable AutoCloseable placeholderHandle;

    private @Nullable ScheduledTask flushTask;
    private @Nullable ScheduledTask rotationTask;
    private @Nullable ScheduledTask emaSampleTask;
    private @Nullable ScheduledTask hologramSpinTask;

    @Override
    public void onEnable() {
        try {
            saveDefaultResourcesIfMissing();
            Path dataDir = getDataFolder().toPath();
            ShopPluginConfig config = ShopPluginConfig.load(dataDir.resolve("config.yml"));
            this.shopMessages = new ShopMessages(this);
            this.dialogs = new com.aether.shop.plugin.ui.ShopDialogHost(this, shopMessages.bundle());
            this.dialogs.reload();
            Action.Registry shopActions = ShopActionRegistry.create(
                    () -> this.marketService, () -> this.shopMenus);

            // 1. Dedicated SQLite WAL database & unified Escrow mailbox
            this.database = new ShopDatabase(dataDir);
            this.escrowService = new EscrowService(database);

            // 2. Default rule-based OneBlockProgressionProvider (ServicePriority.Low so external OneBlock plugins override)
            this.defaultProgression = new RuleBasedProgressionProvider(config.progressionPhases());
            getServer().getServicesManager().register(
                    OneBlockProgressionProvider.class, defaultProgression, this, ServicePriority.Low
            );

            // 3. Reactive GUI subscription bus (3-tick debounced zero-polling updates)
            this.subscriptionBus = new SlotSubscriptionBus(this, 3L);

            // 4. Central Dynamic Market brain -> registered as PricingEngineSPI (High) & AetherShopAPI
            this.marketService = new MarketService(
                    dataDir, database, config,
                    this::resolveLedger, this::resolveProgression,
                    subscriptionBus, shopActions, getLogger()
            );
            getServer().getServicesManager().register(PricingEngineSPI.class, marketService, this, ServicePriority.High);
            getServer().getServicesManager().register(AetherShopAPI.class, marketService, this, ServicePriority.Normal);

            // 5. 2PC Anti-Dupe Transaction Pipeline
            this.transactionPipeline = new TransactionPipeline(this, marketService, escrowService, shopMessages, this::resolveLedger);

            // 6. BuyOrders & AuctionHouse sharing one idle-parking Netty MPSC expiry shard (zero 20Hz polling)
            this.expiryLoop = new ShardedEventLoop(0, 1, "AetherShop-Expiry", null,
                    ex -> getLogger().warning("Expiry task error: " + ex.getMessage()));
            this.expiryLoop.start();
            this.buyOrderService = new BuyOrderService(
                    database, escrowService, transactionPipeline.gate(),
                    expiryLoop, config, this::resolveLedger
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
                    expiryLoop, config, this::resolveLedger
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

            // 7. PlayerShop Engine + Protection + Quota + Batched Owner Notifier + Zero-Entity Holograms
            ProtectionService protection = ProtectionService.sharedOrLocal(this, getSLF4JLogger(), "aethershop.admin");
            RegionQuotaService quotaService = new RegionQuotaService();
            this.ownerNotifier = new BatchedPlayerNotifier<>(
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
            );
            this.ownerNotifier.start(200L); // 10-second batched digest

            this.playerShopService = new PlayerShopService(
                    this, database, escrowService, transactionPipeline.gate(),
                    config, this::resolveLedger, protection, quotaService, ownerNotifier
            );
            PlayerShopListener pshopListener = new PlayerShopListener(this, playerShopService, marketService, shopMessages, dialogs, this::resolveLedger);
            this.hologramManager = new PlayerShopHologramManager(
                    this, config.playerShopHologramViewDistance(), shopMessages, this::resolveLedger, pshopListener::onHologramInteract
            );
            this.playerShopService.setVisualListener(hologramManager);
            getServer().getPluginManager().registerEvents(pshopListener, this);

            // 8. Wire AetherSky island deletion/reset/transfer lifecycle hooks cleanly
            EcosystemBridges.registerSkyLifecycleListener(
                    this,
                    islandId -> {
                        int n = playerShopService.liquidateIsland(islandId);
                        if (n > 0) getLogger().info("Liquidated " + n + " player shops for deleted/reset island " + islandId + " into Escrow.");
                    },
                    (islandId, newOwner) -> playerShopService.transferIslandOwner(islandId, newOwner)
            );

            // 9. Netty Worth Overlay + Sell Basket + Online Dialog Editor + DeclarativeMenuHost Menus + Brigadier Commands + PAPI
            this.worthOverlay = new WorthPacketOverlay(marketService, shopMessages, config.worthOverlayEnabled());
            var discovery = new com.aether.shop.plugin.emc.LateRecipeDiscoveryCoordinator(this, marketService, dataDir);
            this.worthOverlay.recipeSent(discovery::recipesSent);
            discovery.request();
            this.worthOverlay.register();

            this.sellBasketService = new SellBasketService(
                    this, marketService, transactionPipeline, buyOrderService, escrowService, worthOverlay, shopMessages, this::resolveLedger
            );
            this.adminEditor = new AdminShopEditor(this, dataDir, marketService, shopMessages, dialogs, this::reloadPlugin);
            this.shopMenus = new ShopMenus(
                    this, marketService, transactionPipeline, playerShopService,
                    auctionHouseService, buyOrderService, escrowService,
                    sellBasketService, adminEditor, subscriptionBus, shopMessages, dialogs,
                    this::resolveLedger, this::resolveReports, this::reloadPlugin
            );
            getServer().getPluginManager().registerEvents(shopMenus, this);

            this.placeholderHandle = ShopPlaceholders.register(
                    this, marketService, playerShopService, auctionHouseService, buyOrderService, escrowService, this::resolveLedger
            );

            new ShopCommands(
                    this, marketService, transactionPipeline, playerShopService,
                    auctionHouseService, buyOrderService, escrowService,
                    sellBasketService, adminEditor, shopMenus, shopMessages,
                    this::resolveLedger, this::reloadPlugin
            ).register();

            // 10. Start async state flush, rotation check, and 15m EMA sampler
            this.flushTask = Bukkit.getAsyncScheduler().runAtFixedRate(this, _ -> {
                if (marketService != null) marketService.flushDirtyState();
            }, 5L, 5L, TimeUnit.SECONDS);

            this.rotationTask = Bukkit.getAsyncScheduler().runAtFixedRate(this, _ -> {
                if (marketService != null) marketService.ensureRotationsAndContracts(System.currentTimeMillis());
            }, 60L, 60L, TimeUnit.SECONDS);

            this.emaSampleTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, _ -> {
                if (marketService != null) {
                    marketService.sampleActivePlayers(Bukkit.getOnlinePlayers().size(), System.currentTimeMillis());
                }
            }, 18_000L, 18_000L); // 15 minutes

            // Gentle 10-tick interpolated spin for active 3D PlayerShop floating items (only when viewers are nearby)
            this.hologramSpinTask = Bukkit.getGlobalRegionScheduler().runAtFixedRate(this, _ -> {
                if (hologramManager != null) hologramManager.advanceItemSpin(10);
            }, 20L, 10L);

            // Activate holograms for already-loaded chunks.
            Bukkit.getGlobalRegionScheduler().runDelayed(this, _ -> {
                if (!isEnabled()) return;
                if (playerShopService != null) {
                    playerShopService.activateAlreadyLoadedChunks();
                }
            }, 20L);

            getLogger().info("AetherShop enabled: pools=" + marketService.pools().size()
                    + ", shops=" + marketService.catalog().shops().size()
                    + ", playerShops=" + playerShopService.totalShopCount()
                    + ", auctions=" + auctionHouseService.activeCount()
                    + ", buyOrders=" + buyOrderService.activeCount());
        } catch (Exception ex) {
            getLogger().severe("Failed to enable AetherShop: " + ex.getMessage());
            ex.printStackTrace();
            getServer().getPluginManager().disablePlugin(this);
        }
    }

    public void reloadPlugin() {
        Path dataDir = getDataFolder().toPath();
        ShopPluginConfig next = ShopPluginConfig.load(dataDir.resolve("config.yml"));
        if (shopMessages != null) shopMessages.reload();
        if (defaultProgression != null) defaultProgression.reload(next.progressionPhases());
        if (marketService != null) {
            marketService.reloadCatalog(next);
            marketService.rescanRecipes();
        }
        if (playerShopService != null) playerShopService.setConfig(next);
        if (auctionHouseService != null) auctionHouseService.setConfig(next);
        if (buyOrderService != null) buyOrderService.setConfig(next);
        if (worthOverlay != null) {
            worthOverlay.setEnabled(next.worthOverlayEnabled());
            if (shopMessages != null) worthOverlay.refreshTemplates(shopMessages);
        }
        if (shopMenus != null) shopMenus.reloadMenus();
        if (dialogs != null) dialogs.reload();
    }

    @Override
    public void onDisable() {
        if (dialogs != null) {
            dialogs.close();
            dialogs = null;
        }
        if (expiryLoop != null) {
            expiryLoop.shutdown(2000L);
            expiryLoop = null;
        }
        cancelTask(flushTask);
        cancelTask(rotationTask);
        cancelTask(emaSampleTask);
        cancelTask(hologramSpinTask);

        if (placeholderHandle != null) {
            try { placeholderHandle.close(); } catch (Exception ignored) {}
            placeholderHandle = null;
        }
        getServer().getServicesManager().unregisterAll(this);

        if (sellBasketService != null) sellBasketService.close();
        if (worthOverlay != null) worthOverlay.close();
        if (hologramManager != null) hologramManager.close();
        if (ownerNotifier != null) ownerNotifier.close();
        if (subscriptionBus != null) subscriptionBus.clear();
        if (transactionPipeline != null) transactionPipeline.close();
        if (marketService != null) marketService.flushDirtyState();
        if (database != null) database.close();
    }

    private @Nullable EconomyLedgerService resolveLedger() {
        var rsp = getServer().getServicesManager().getRegistration(EconomyLedgerService.class);
        return rsp != null ? rsp.getProvider() : null;
    }

    private @Nullable EconomyReports resolveReports() {
        var rsp = getServer().getServicesManager().getRegistration(EconomyReports.class);
        return rsp != null ? rsp.getProvider() : null;
    }

    private OneBlockProgressionProvider resolveProgression() {
        var rsp = getServer().getServicesManager().getRegistration(OneBlockProgressionProvider.class);
        return rsp != null ? rsp.getProvider() : (defaultProgression != null ? defaultProgression : new RuleBasedProgressionProvider(List.of()));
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

    private static void cancelTask(@Nullable ScheduledTask task) {
        if (task != null) {
            try { task.cancel(); } catch (Throwable ignored) {}
        }
    }
}
