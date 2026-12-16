package com.aether.shop.plugin.market;

import com.aether.action.ActionRegistry;
import com.aether.database.WriteBehindBatcher;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.gui.reactive.SlotSubscriptionBus;
import com.aether.item.ItemSignature;
import com.aether.shop.api.AetherShopAPI;
import com.aether.shop.api.progression.OneBlockProgressionProvider;
import com.aether.shop.engine.emc.CompositePoolQuoter;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.MaxSellSolver;
import com.aether.shop.engine.pricing.RotationWindow;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.config.yaml.YamlDocument;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.emc.BukkitRecipeScanner;
import com.aether.shop.plugin.emc.EmcCatalog;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.storage.ShopTables;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Central dynamic market brain implementing both {@link PricingEngineSPI} (registered at
 * {@code ServicePriority.High}) and {@link AetherShopAPI}.
 *
 * <p>Delegates cohesive responsibilities to {@link MarketCatalogLifecycle}, {@link MarketRotationManager},
 * {@link MarketTradeExecutor}, and {@link WorthSnapshotBuilder}.
 */
public final class MarketService implements PricingEngineSPI, AetherShopAPI, AutoCloseable {
    public static final String SERVER_OWNER_KEY = "__SERVER__";
    private static final long HOUR_MS = 3_600_000L;

    public record CachedWorthHint(long unitSellMinor, String currencySymbol, int scale, boolean buyOrderPreferred, boolean hotContract) {}

    public record ActiveContract(
            String contractId,
            String poolId,
            String itemKey,
            int bonusPpm,
            long quotaTotal,
            long quotaFilled,
            long playerQuota,
            @Nullable String extraCurrency,
            double extraPerUnit,
            long expiresAtMs
    ) {
        public long remainingQuota() { return Math.max(0L, quotaTotal - quotaFilled); }
        public double bonusMultiplier() { return bonusPpm / (double) MoneyMath128.ONE; }
    }

    public record ActiveRotation(String rotationId, long nextResetMs, List<String> selectedProducts) {}

    public record ActivePromotion(String poolId, double buyDiscountRate, long expiresAtMs, String label) {
        public boolean isActive(long nowMs) { return expiresAtMs <= 0L || expiresAtMs > nowMs; }
    }

    public record WorthIndex(Map<ItemSignature, CachedWorthHint> signatures, Map<String, CachedWorthHint> materials,
                             Map<String, CachedWorthHint> custom) {}

    private record LimitKey(String ownerKey, String scopeKey) {}
    private record VarKey(String ownerKey, String varId) {}

    private final Path dataDir;
    private final ShopDatabase db;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Supplier<OneBlockProgressionProvider> progressionSupplier;
    private final @Nullable SlotSubscriptionBus subscriptionBus;
    private final ActionRegistry actionRegistry;
    private final @Nullable Logger logger;

    private volatile ShopPluginConfig config;
    private volatile ShopDsl.ShopCatalog catalog;
    private volatile ShopDsl.ShopCatalog configuredCatalog;
    private volatile EmcCatalog emc;
    private volatile Runnable recipeRescan = () -> {};
    private volatile Runnable recipeAccess = () -> {};
    private final Object catalogLifecycleLock = new Object();

    private final ConcurrentHashMap<String, LiquidityPool> pools = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> poolCurrencyKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ShopTables.MarketCandleRow> activeCandles = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NavigableMap<Long, ShopTables.MarketCandleRow>> candleHistory = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActivePromotion> activePromotions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<LimitKey, ShopTables.PlayerLimitRow> limitsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<VarKey, ShopTables.CustomVarRow> varsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveContract> activeContracts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveRotation> activeRotations = new ConcurrentHashMap<>();

    private final WriteBehindBatcher<String, ShopTables.MarketStateRow> dirtyPools = new WriteBehindBatcher<>();
    private final AtomicLong marketEpoch = new AtomicLong(1L);

    private final WorthSnapshotBuilder worthBuilder;
    private final MarketCatalogLifecycle catalogLifecycle;
    private final MarketRotationManager rotationManager;
    private final MarketTradeExecutor tradeExecutor;

    public MarketService(
            Path dataDir,
            ShopDatabase db,
            ShopPluginConfig config,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Supplier<OneBlockProgressionProvider> progressionSupplier,
            @Nullable SlotSubscriptionBus subscriptionBus,
            @Nullable Logger logger
    ) throws SQLException {
        this(dataDir, db, config, ledgerSupplier, progressionSupplier, subscriptionBus, ActionRegistry.createDefault(), logger);
    }

    public MarketService(
            Path dataDir,
            ShopDatabase db,
            ShopPluginConfig config,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Supplier<OneBlockProgressionProvider> progressionSupplier,
            @Nullable SlotSubscriptionBus subscriptionBus,
            @Nullable ActionRegistry actionRegistry,
            @Nullable Logger logger
    ) throws SQLException {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
        this.db = Objects.requireNonNull(db, "db");
        this.config = Objects.requireNonNull(config, "config");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.progressionSupplier = Objects.requireNonNull(progressionSupplier, "progressionSupplier");
        this.subscriptionBus = subscriptionBus;
        this.actionRegistry = actionRegistry != null ? actionRegistry : ActionRegistry.createDefault();
        this.logger = logger;

        this.worthBuilder = new WorthSnapshotBuilder(this, logger);
        this.catalogLifecycle = new MarketCatalogLifecycle(this);
        this.rotationManager = new MarketRotationManager(this);
        this.tradeExecutor = new MarketTradeExecutor(this);

        reloadCatalog(config);
        catalogLifecycle.hydrateFromDatabase();
        ensureRotationsAndContracts(System.currentTimeMillis());
        rebuildWorthSnapshot();
    }

    // ==================== Accessors & Lifecycle ====================

    public ActionRegistry actionRegistry() { return actionRegistry; }
    public EmcCatalog emc() { return emc; }
    public void recipeRescan(Runnable action) { recipeRescan = action; }
    public void rescanRecipes() { recipeRescan.run(); }
    public void recipeAccess(Runnable callback) { recipeAccess = callback; }
    public void accessRecipes() { recipeAccess.run(); }
    public ShopDsl.ShopCatalog configuredCatalog() { return configuredCatalog; }
    public ShopDsl.ShopCatalog catalog() { return catalog; }
    public ShopPluginConfig config() { return config; }
    public Map<String, LiquidityPool> pools() { return Collections.unmodifiableMap(pools); }
    public Map<String, ActiveContract> activeContracts() { return Collections.unmodifiableMap(activeContracts); }
    public Map<String, ActiveRotation> activeRotations() { return Collections.unmodifiableMap(activeRotations); }
    public Map<String, ActivePromotion> activePromotions() { return Collections.unmodifiableMap(activePromotions); }
    public WorthSnapshotBuilder worthBuilder() { return worthBuilder; }
    public WorthIndex worthIndex() { return worthBuilder.worthIndex(); }
    public Map<ItemSignature, CachedWorthHint> worthSnapshot() { return worthBuilder.worthSnapshot(); }
    public Map<String, CachedWorthHint> worthByMaterialKey() { return worthBuilder.worthByMaterialKey(); }
    public Map<String, CachedWorthHint> worthByCustomId() { return worthBuilder.worthByCustomId(); }
    public String poolCurrencyKey(String poolId) { return poolCurrencyKeys.getOrDefault(poolId, config.defaultCurrency()); }

    public @Nullable LiquidityPool pool(String poolId) {
        return poolId == null ? null : pools.get(poolId);
    }

    public boolean dynamic(ShopDsl.ProductSpec product) {
        return product.liquidityPoolId() != null || EmcCatalog.SHOP.equals(product.shopId());
    }

    public void setBestBuyOrderLookup(@Nullable Function<ItemSignature, Long> lookup) {
        worthBuilder.setBestBuyOrderLookup(lookup);
    }

    public EmcCatalog buildEmc(ShopDsl.ShopCatalog base, BukkitRecipeScanner.Scan scan,
                               ShopPluginConfig settings, YamlDocument overrides) {
        return catalogLifecycle.buildEmc(base, scan, settings, overrides);
    }

    public void publishEmc(ShopDsl.ShopCatalog base, EmcCatalog next) {
        catalogLifecycle.publishEmc(base, next);
    }

    public void reloadCatalog(ShopPluginConfig nextConfig) {
        catalogLifecycle.reloadCatalog(nextConfig);
    }

    public void flushDirtyState() {
        catalogLifecycle.flushDirtyState();
    }

    // ==================== Candles, Promotions, Stock, Rotations & Contracts ====================

    public List<ShopTables.MarketCandleRow> recentCandles(String poolId, int hours) {
        return rotationManager.recentCandles(poolId, hours);
    }

    public String renderSparkline(String poolId, int hours) {
        return rotationManager.renderSparkline(poolId, hours);
    }

    public boolean setPoolPromotion(String poolId, double buyDiscountRate, long durationMs, String label) {
        return rotationManager.setPoolPromotion(poolId, buyDiscountRate, durationMs, label);
    }

    public void clearPoolPromotion(String poolId) {
        rotationManager.clearPoolPromotion(poolId);
    }

    public boolean setPoolStock(String poolId, double newStockUnits) {
        LiquidityPool p = pools.get(poolId);
        if (p == null || !Double.isFinite(newStockUnits) || newStockUnits < 1.0) return false;
        p.setStock(newStockUnits, System.currentTimeMillis());
        markPoolDirty(p);
        bumpEpoch();
        worthBuilder.rebuildNow(Set.of(poolId));
        if (subscriptionBus != null) {
            subscriptionBus.publish("pool:" + poolId);
            subscriptionBus.publish("emc:catalog");
        }
        return true;
    }

    public int solveMaxSellable(UUID actorUuid, ShopDsl.ProductSpec prod, int inventoryCount, long nowMs) {
        if (prod == null || !prod.canSell() || inventoryCount <= 0) return 0;
        long upper = inventoryCount;
        long sMax = prod.limits().server().maxSell();
        if (sMax >= 0L) {
            long sUsed = getSoldCount(SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
            upper = Math.min(upper, Math.max(0L, sMax - sUsed));
        }
        long pMax = prod.limits().player().maxSell();
        if (pMax >= 0L && actorUuid != null) {
            long pUsed = getSoldCount(actorUuid.toString(), prod.qualifiedId(), nowMs);
            upper = Math.min(upper, Math.max(0L, pMax - pUsed));
        }
        int analyticMax = (int) Math.min(upper, Integer.MAX_VALUE);
        return MaxSellSolver.solveMax(inventoryCount, analyticMax, q -> q > 0 && q <= analyticMax);
    }

    public void ensureRotationsAndContracts(long nowMs) {
        rotationManager.ensureRotationsAndContracts(nowMs);
    }

    public @Nullable ActiveContract findActiveContract(ItemStack stack, long nowMs) {
        return rotationManager.findActiveContract(stack, nowMs);
    }

    public synchronized void sampleActivePlayers(int onlineUniquePlayers, long nowMs) {
        rotationManager.sampleActivePlayers(onlineUniquePlayers, nowMs);
    }

    // ==================== Limits & Custom Vars ====================

    public long getBoughtCount(String ownerKey, String scopeKey, long nowMs) {
        ShopTables.PlayerLimitRow row = limitsCache.get(new LimitKey(ownerKey, scopeKey));
        if (row == null || (row.resetAtMs() > 0L && row.resetAtMs() <= nowMs)) return 0L;
        return row.boughtCount();
    }

    public long getSoldCount(String ownerKey, String scopeKey, long nowMs) {
        ShopTables.PlayerLimitRow row = limitsCache.get(new LimitKey(ownerKey, scopeKey));
        if (row == null || (row.resetAtMs() > 0L && row.resetAtMs() <= nowMs)) return 0L;
        return row.soldCount();
    }

    public void incrementLimit(String ownerKey, String scopeKey, long boughtDelta, long soldDelta, long resetAtMs, long nowMs) {
        LimitKey key = new LimitKey(ownerKey, scopeKey);
        ShopTables.PlayerLimitRow updated = limitsCache.compute(key, (_, prev) -> {
            long curBuy = (prev == null || (prev.resetAtMs() > 0L && prev.resetAtMs() <= nowMs)) ? 0L : prev.boughtCount();
            long curSell = (prev == null || (prev.resetAtMs() > 0L && prev.resetAtMs() <= nowMs)) ? 0L : prev.soldCount();
            long nextReset = (prev != null && prev.resetAtMs() > nowMs) ? prev.resetAtMs() : resetAtMs;
            return new ShopTables.PlayerLimitRow(ownerKey, scopeKey, curBuy + boughtDelta, curSell + soldDelta, nextReset);
        });
        db.playerLimits.upsertGroupedAsync(updated);
    }

    public double getCustomVar(String ownerKey, String varId, long nowMs) {
        ShopTables.CustomVarRow row = varsCache.get(new VarKey(ownerKey, varId));
        if (row == null || (row.resetAtMs() > 0L && row.resetAtMs() <= nowMs)) return 0.0;
        return row.numericVal();
    }

    public void setCustomVar(String ownerKey, String varId, double value, long resetAtMs) {
        var row = new ShopTables.CustomVarRow(ownerKey, varId, value, null, resetAtMs);
        varsCache.put(new VarKey(ownerKey, varId), row);
        db.customVars.upsertGroupedAsync(row);
    }

    public long resolveResetAtMs(@Nullable String resetSpec, String shopId, long nowMs) {
        if (resetSpec == null || resetSpec.isBlank()) return 0L;
        if (resetSpec.startsWith("sync:")) {
            String rotKey = shopId + ":" + resetSpec.substring(5).trim();
            ActiveRotation rot = activeRotations.get(rotKey);
            if (rot != null) return rot.nextResetMs();
            ShopDsl.ShopSpec shop = catalog.shops().get(shopId);
            if (shop != null) {
                ShopDsl.RotationSpec rs = shop.rotations().get(resetSpec.substring(5).trim());
                if (rs != null) return rs.schedule().nextResetAfter(nowMs);
            }
            return nowMs + 12 * HOUR_MS;
        }
        return RotationWindow.parse(resetSpec).nextResetAfter(nowMs);
    }

    // ==================== PricingEngineSPI & AetherShopAPI ====================

    @Override public long priceEpoch() { return marketEpoch.get(); }
    @Override public PricingEngineSPI pricing() { return this; }
    @Override public OneBlockProgressionProvider progression() { return progressionSupplier.get(); }
    @Override public long marketEpoch() { return marketEpoch.get(); }
    @Override public String activeCurrencyId() { return config.defaultCurrency(); }

    @Override
    public MarginalBatchQuote quoteBatch(TradeSide side, TxChannel channel, @Nullable UUID actorUuid, List<MarginalItem> items) {
        accessRecipes();
        return tradeExecutor.quoteBatch(side, channel, actorUuid, items, null, true);
    }

    public MarginalBatchQuote quoteProduct(ShopDsl.ProductSpec product, TradeSide side, TxChannel channel,
                                           @Nullable UUID actor, @Nullable ItemStack stack, int quantity, boolean preview) {
        return tradeExecutor.quoteProduct(product, side, channel, actor, stack, quantity, preview);
    }

    public @Nullable CompositePoolQuoter.Quote composition(ShopDsl.ProductSpec product, long now) {
        return tradeExecutor.composition(product, now);
    }

    @Override
    public void commitTrade(TradeCommit commit) {
        tradeExecutor.commitTrade(commit);
    }

    @Override
    public Optional<PoolSnapshot> poolSnapshot(String poolId) {
        LiquidityPool p = pools.get(poolId);
        if (p == null) return Optional.empty();
        long now = System.currentTimeMillis();
        EconomyLedgerService ledger = ledgerSupplier.get();
        int scale = ledger != null ? ledger.currencies().primary().scale() : 2;
        long buy = p.unitBuyMinor(1.0, scale, now);
        long sell = p.unitSellMinor(1.0, scale, now);
        ShopTables.MarketCandleRow c = activeCandles.get(poolId);
        double pct = (c != null && c.openBuyMinor() > 0L) ? ((double) (buy - c.openBuyMinor()) / c.openBuyMinor()) * 100.0 : 0.0;
        return Optional.of(new PoolSnapshot(poolId, p.effectiveStock(now), p.effectiveMedian(), buy, sell, p.volBuy24h(), p.volSell24h(), pct));
    }

    public void scheduleWorthRebuild(@Nullable Set<String> changedPools) {
        worthBuilder.scheduleWorthRebuild(changedPools);
    }

    public void rebuildWorthSnapshot() {
        worthBuilder.rebuildNow(null);
    }

    public void shutdownWorthDebouncer() {
        worthBuilder.shutdown();
    }

    @Override
    public void close() {
        shutdownWorthDebouncer();
        com.aether.shop.plugin.emc.EmcOverridesStore.awaitPendingWrites();
    }

    // ==================== Package-Private Collaborator Hooks ====================

    Path dataDir() { return dataDir; }
    ShopDatabase db() { return db; }
    @Nullable EconomyLedgerService ledger() { return ledgerSupplier.get(); }
    @Nullable SlotSubscriptionBus subscriptionBus() { return subscriptionBus; }
    @Nullable Logger logger() { return logger; }
    Object catalogLifecycleLock() { return catalogLifecycleLock; }
    ConcurrentHashMap<String, LiquidityPool> poolsMap() { return pools; }
    ConcurrentHashMap<String, String> poolCurrencyKeys() { return poolCurrencyKeys; }
    ConcurrentHashMap<String, ShopTables.MarketCandleRow> activeCandles() { return activeCandles; }
    ConcurrentHashMap<String, NavigableMap<Long, ShopTables.MarketCandleRow>> candleHistory() { return candleHistory; }
    ConcurrentHashMap<String, ActivePromotion> activePromotionsMap() { return activePromotions; }
    ConcurrentHashMap<String, ActiveContract> activeContractsMap() { return activeContracts; }
    ConcurrentHashMap<String, ActiveRotation> activeRotationsMap() { return activeRotations; }
    WriteBehindBatcher<String, ShopTables.MarketStateRow> dirtyPools() { return dirtyPools; }
    public void setPriceChangeObserver(@Nullable java.util.function.Consumer<com.aether.shop.api.event.MarketPriceChangeEvent> observer) {
        tradeExecutor.setPriceChangeObserver(observer);
    }

    MarketRotationManager rotationManager() { return rotationManager; }
    MarketTradeExecutor tradeExecutor() { return tradeExecutor; }

    void setConfig(ShopPluginConfig nextConfig) { this.config = nextConfig; }
    void setPublishedEmc(EmcCatalog nextEmc, ShopDsl.ShopCatalog nextCatalog) { this.emc = nextEmc; this.catalog = nextCatalog; }
    void setConfiguredCatalog(ShopDsl.ShopCatalog loaded, boolean emcEnabled) {
        this.configuredCatalog = loaded;
        if (this.catalog == null || !emcEnabled) {
            this.catalog = loaded;
            this.emc = null;
        }
    }
    void putHydratedLimit(ShopTables.PlayerLimitRow row) { limitsCache.put(new LimitKey(row.ownerKey(), row.scopeKey()), row); }
    void putHydratedVar(ShopTables.CustomVarRow row) { varsCache.put(new VarKey(row.ownerKey(), row.varId()), row); }
    void bumpEpoch() { marketEpoch.incrementAndGet(); }
    long incrementAndGetEpoch() { return marketEpoch.incrementAndGet(); }
    void markPoolDirty(LiquidityPool pool) { dirtyPools.markDirty(pool.id(), stateRow(pool)); }

    static ShopTables.MarketStateRow stateRow(LiquidityPool pool) {
        return new ShopTables.MarketStateRow(pool.id(), pool.rawStock(), pool.emaActivePlayers(),
                pool.volBuy24h(), pool.volSell24h(), pool.lastUpdatedMs());
    }
}
