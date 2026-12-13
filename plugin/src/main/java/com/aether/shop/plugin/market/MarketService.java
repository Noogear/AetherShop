package com.aether.shop.plugin.market;

import com.aether.action.Action;
import com.aether.database.WriteBehindBatcher;
import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.gui.reactive.SlotSubscriptionBus;
import com.aether.item.ItemSignature;
import com.aether.shop.api.AetherShopAPI;
import com.aether.shop.api.event.MarketPriceChangeEvent;
import com.aether.shop.api.progression.OneBlockProgressionProvider;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.MaxSellSolver;
import com.aether.shop.engine.pricing.PricingCurve;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.engine.emc.CompositePoolQuoter;
import com.aether.shop.engine.emc.RecipeGraphEngine;
import com.aether.shop.engine.pricing.ChannelPolicy;
import com.aether.shop.plugin.emc.EmcCatalog;
import com.aether.shop.plugin.emc.BukkitRecipeScanner;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.configuration.file.YamlConfiguration;
import java.util.concurrent.TimeUnit;
import com.aether.shop.engine.pricing.RotationWindow;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.storage.CustomVarRowTable;
import com.aether.shop.plugin.storage.MarketCandleRowTable;
import com.aether.shop.plugin.storage.PlayerLimitRowTable;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.storage.ShopTables;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Central dynamic market brain implementing both {@link PricingEngineSPI} (registered at
 * {@code ServicePriority.High}) and {@link AetherShopAPI}.
 *
 * <p>Owns live {@link LiquidityPool}s, lazy write-behind persistence into {@code shop.db},
 * bid/ask hourly OHLCV candles, 24h active-player EMA median adaptation, lazy personal limits &amp;
 * custom variables, Demand Contracts, Black Market rotations, recipe-derived pricing,
 * and the immutable Netty-safe {@link CachedWorthHint} snapshot.
 */
public final class MarketService implements PricingEngineSPI, AetherShopAPI {
    public static final String SERVER_OWNER_KEY = "__SERVER__";
    private static final long HOUR_MS = 3_600_000L;
    private static final java.util.regex.Pattern PHASE_CONDITION =
            java.util.regex.Pattern.compile("oneblock_phase_order\\s*(>=|<=|==|>|<)\\s*(\\d+)");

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

    private record LimitKey(String ownerKey, String scopeKey) {}
    private record VarKey(String ownerKey, String varId) {}

    private final Path dataDir;
    private final ShopDatabase db;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Supplier<OneBlockProgressionProvider> progressionSupplier;
    private final @Nullable SlotSubscriptionBus subscriptionBus;
    private final Action.Registry actionRegistry;
    private final @Nullable Logger logger;

    private volatile ShopPluginConfig config;
    private volatile ShopDsl.ShopCatalog catalog;
    private volatile ShopDsl.ShopCatalog configuredCatalog;
    private volatile EmcCatalog emc;
    private volatile Runnable recipeRescan = () -> {};
    private volatile Runnable recipeAccess = () -> {};
    private final Object catalogLifecycleLock = new Object();
    private final Object worthRebuildLock = new Object();
    private final com.github.benmanes.caffeine.cache.Cache<UUID, QuotedRoutes> quotedRoutes = Caffeine.newBuilder()
            .maximumSize(16_384).expireAfterWrite(5, TimeUnit.MINUTES).build();

    private record RoutedLine(String product, String baseProductId, int quantity, Map<String, Double> deltas) {}
    private record QuotedRoutes(TradeSide side, TxChannel channel, @Nullable UUID actor, List<RoutedLine> lines) {}
    private record DerivedQuote(CurrencySpec currency, long gross, long net, Map<String, Double> deltas,
                                Map<CurrencyId, Long> currencyLegs) {}
    private record LegTotal(double gross, double net) {
        LegTotal plus(LegTotal other) { return new LegTotal(gross + other.gross, net + other.net); }
    }

    public EmcCatalog emc() { return emc; }
    public void recipeRescan(Runnable action) { recipeRescan = action; }
    public void rescanRecipes() { recipeRescan.run(); }
    public void recipeAccess(Runnable callback) { recipeAccess = callback; }
    public void accessRecipes() { recipeAccess.run(); }
    public ShopDsl.ShopCatalog configuredCatalog() { return configuredCatalog; }
    public boolean dynamic(ShopDsl.ProductSpec product) {
        return product.liquidityPoolId() != null || EmcCatalog.SHOP.equals(product.shopId());
    }

    public EmcCatalog buildEmc(ShopDsl.ShopCatalog base, BukkitRecipeScanner.Scan scan,
                               ShopPluginConfig settings, YamlConfiguration overrides) {
        return EmcCatalog.build(base, scan, settings.emc(), overrides, actionRegistry, logger);
    }

    public void publishEmc(ShopDsl.ShopCatalog base, EmcCatalog next) {
        synchronized (catalogLifecycleLock) {
            if (base != configuredCatalog) return;
            applyDemotions(next);
            emc = next;
            catalog = next.catalog();
            bumpEpoch();
            rebuildWorthSnapshot();
            if (subscriptionBus != null) subscriptionBus.publish("emc:catalog");
        }
    }

    private void applyDemotions(EmcCatalog next) {
        if (next.demotions().isEmpty()) return;
        long now = System.currentTimeMillis();
        Map<String, LiquidityPool> changed = new LinkedHashMap<>();
        Set<String> removed = new java.util.HashSet<>();
        Set<String> completedKeys = new java.util.HashSet<>();
        for (var entry : next.demotions().entrySet()) {
            var migration = entry.getValue();
            var from = pools.get(migration.fromPool());
            var to = changed.getOrDefault(migration.toPool(), pools.get(migration.toPool()));
            if (from == null || to == null) continue;
            double stock = to.effectiveStock(now) + (from.effectiveStock(now) - from.effectiveMedian()) * migration.units();
            if (!Double.isFinite(stock)) throw new IllegalStateException("Invalid EMC migration stock");
            if (to.spec().curve().requiresPositiveStockFloor()) {
                stock = Math.max(1.0, stock);
            }
            var replacement = new LiquidityPool(to.spec(), stock, to.emaActivePlayers(), to.volBuy24h(), to.volSell24h(), now);
            replacement.setPromoBuyDiscount(to.promoBuyDiscount());
            changed.put(to.id(), replacement);
            removed.add(from.id());
            completedKeys.add(entry.getKey());
        }
        if (removed.isEmpty()) return;
        try {
            db.raw().transaction(session -> {
                var repo = session.repo(com.aether.shop.plugin.storage.MarketStateRowTable.INSTANCE);
                for (var pool : changed.values()) repo.upsert(stateRow(pool));
                for (var id : removed) repo.deleteById(id);
                return null;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("EMC pool migration could not be saved", ex);
        }
        for (var id : removed) {
            pools.remove(id);
            activePromotions.remove(id);
            dirtyPools.remove(id);
        }
        changed.forEach((id, pool) -> {
            pools.put(id, pool);
            dirtyPools.remove(id);
        });
        Path overridesFile = dataDir.resolve("settings/emc_overrides.yml");
        if (!completedKeys.isEmpty() && java.nio.file.Files.isRegularFile(overridesFile)) {
            com.aether.shop.plugin.emc.EmcOverridesStore.updateAsync(overridesFile, settings -> {
                for (String outKey : completedKeys) {
                    settings.set(com.aether.shop.plugin.emc.EmcOverridesStore.path("demoted-atoms", outKey), null);
                }
            }, null, logger);
        }
    }

    public record ActivePromotion(String poolId, double buyDiscountRate, long expiresAtMs, String label) {
        public boolean isActive(long nowMs) { return expiresAtMs <= 0L || expiresAtMs > nowMs; }
    }

    private final ConcurrentHashMap<String, LiquidityPool> pools = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> poolCurrencyKeys = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ShopTables.MarketCandleRow> activeCandles = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, java.util.NavigableMap<Long, ShopTables.MarketCandleRow>> candleHistory = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActivePromotion> activePromotions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<LimitKey, ShopTables.PlayerLimitRow> limitsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<VarKey, ShopTables.CustomVarRow> varsCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveContract> activeContracts = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ActiveRotation> activeRotations = new ConcurrentHashMap<>();

    private final WriteBehindBatcher<String, ShopTables.MarketStateRow> dirtyPools = new WriteBehindBatcher<>();
    private final AtomicLong marketEpoch = new AtomicLong(1L);
    public record WorthIndex(Map<ItemSignature, CachedWorthHint> signatures, Map<String, CachedWorthHint> materials,
                             Map<String, CachedWorthHint> custom) {}
    private volatile WorthIndex worth = new WorthIndex(Map.of(), Map.of(), Map.of());
    private volatile @Nullable java.util.function.Function<ItemSignature, Long> bestBuyOrderLookup;

    public MarketService(
            Path dataDir,
            ShopDatabase db,
            ShopPluginConfig config,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Supplier<OneBlockProgressionProvider> progressionSupplier,
            @Nullable SlotSubscriptionBus subscriptionBus,
            @Nullable Logger logger
    ) throws SQLException {
        this(dataDir, db, config, ledgerSupplier, progressionSupplier, subscriptionBus, Action.Registry.core(), logger);
    }

    public MarketService(
            Path dataDir,
            ShopDatabase db,
            ShopPluginConfig config,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Supplier<OneBlockProgressionProvider> progressionSupplier,
            @Nullable SlotSubscriptionBus subscriptionBus,
            @Nullable Action.Registry actionRegistry,
            @Nullable Logger logger
    ) throws SQLException {
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
        this.db = Objects.requireNonNull(db, "db");
        this.config = Objects.requireNonNull(config, "config");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.progressionSupplier = Objects.requireNonNull(progressionSupplier, "progressionSupplier");
        this.subscriptionBus = subscriptionBus;
        this.actionRegistry = actionRegistry != null ? actionRegistry : Action.Registry.core();
        this.logger = logger;

        reloadCatalog(config);
        hydrateFromDatabase();
        ensureRotationsAndContracts(System.currentTimeMillis());
        rebuildWorthSnapshot();
    }

    public Action.Registry actionRegistry() { return actionRegistry; }

    public void setBestBuyOrderLookup(@Nullable java.util.function.Function<ItemSignature, Long> lookup) {
        this.bestBuyOrderLookup = lookup;
        rebuildWorthSnapshot();
    }

    public ShopDsl.ShopCatalog catalog() { return catalog; }
    public ShopPluginConfig config() { return config; }
    public Map<String, LiquidityPool> pools() { return Collections.unmodifiableMap(pools); }
    public Map<String, ActiveContract> activeContracts() { return Collections.unmodifiableMap(activeContracts); }
    public Map<String, ActiveRotation> activeRotations() { return Collections.unmodifiableMap(activeRotations); }
    public Map<String, ActivePromotion> activePromotions() { return Collections.unmodifiableMap(activePromotions); }
    public WorthIndex worthIndex() { return worth; }
    public Map<ItemSignature, CachedWorthHint> worthSnapshot() { return worth.signatures(); }
    public Map<String, CachedWorthHint> worthByMaterialKey() { return worth.materials(); }
    public Map<String, CachedWorthHint> worthByCustomId() { return worth.custom(); }
    public String poolCurrencyKey(String poolId) { return poolCurrencyKeys.getOrDefault(poolId, config.defaultCurrency()); }

    public @Nullable LiquidityPool pool(String poolId) {
        return poolId == null ? null : pools.get(poolId);
    }

    public void reloadCatalog(ShopPluginConfig nextConfig) {
        synchronized (catalogLifecycleLock) {
            this.config = Objects.requireNonNull(nextConfig, "nextConfig");
            EconomyLedgerService ledger = ledgerSupplier.get();
            CurrencyRegistry reg = ledger != null ? ledger.currencies() : defaultFallbackRegistry();
            ShopDsl.ShopCatalog loaded = ShopDsl.loadAll(dataDir, reg, nextConfig.channelPolicies(), nextConfig.defaultCurrency(), actionRegistry, logger);
            this.configuredCatalog = loaded;
            if (catalog == null || !nextConfig.emc().enabled()) {
                catalog = loaded;
                emc = null;
            }

            long now = System.currentTimeMillis();
            for (var e : loaded.pools().entrySet()) {
                String id = e.getKey();
                ShopDsl.PoolDef def = e.getValue();
                poolCurrencyKeys.put(id, def.currencyKey());
                if (emc != null && emc.demotions().values().stream().anyMatch(demotion -> demotion.fromPool().equals(id))) continue;
                pools.compute(id, (_, prev) -> {
                    if (prev == null) return new LiquidityPool(def.spec(), now);
                    var updated = new LiquidityPool(def.spec(), prev.effectiveStock(now), prev.emaActivePlayers(),
                            prev.volBuy24h(), prev.volSell24h(), now);
                    updated.setPromoBuyDiscount(prev.promoBuyDiscount());
                    return updated;
                });
            }
            bumpEpoch();
            rebuildWorthSnapshot();
        }
    }

    private void hydrateFromDatabase() throws SQLException {
        long now = System.currentTimeMillis();
        db.raw().read(s -> {
            s.repo(com.aether.shop.plugin.storage.MarketStateRowTable.INSTANCE).findAll(row -> {
                ShopDsl.PoolDef def = catalog.pools().get(row.poolId());
                if (def != null) {
                    pools.put(row.poolId(), new LiquidityPool(
                            def.spec(), row.stockUnits(), row.emaActive24h(),
                            row.volBuy24h(), row.volSell24h(), row.lastUpdatedMs()
                    ));
                }
            });
            s.repo(PlayerLimitRowTable.INSTANCE).findAll(row -> {
                if (row.resetAtMs() > now || row.resetAtMs() == 0L) {
                    limitsCache.put(new LimitKey(row.ownerKey(), row.scopeKey()), row);
                }
            });
            s.repo(CustomVarRowTable.INSTANCE).findAll(row -> {
                if (row.resetAtMs() > now || row.resetAtMs() == 0L) {
                    varsCache.put(new VarKey(row.ownerKey(), row.varId()), row);
                }
            });
            s.repo(com.aether.shop.plugin.storage.ContractRowTable.INSTANCE).findAll(row -> {
                if (row.expiresAtMs() > now) {
                    activeContracts.put(row.contractId(), new ActiveContract(
                            row.contractId(), row.poolId(), row.itemKey(), row.bonusPpm(),
                            row.quotaTotal(), row.quotaFilled(), row.playerQuota(),
                            row.extraCurrency(), row.extraPerUnit(), row.expiresAtMs()
                    ));
                }
            });
            s.repo(com.aether.shop.plugin.storage.RotationRowTable.INSTANCE).findAll(row -> {
                if (row.nextResetMs() > now) {
                    List<String> selected = row.payloadJson().isBlank()
                            ? List.of()
                            : List.of(row.payloadJson().split(","));
                    activeRotations.put(row.rotationId(), new ActiveRotation(row.rotationId(), row.nextResetMs(), selected));
                }
            });
            long minHour = (now / HOUR_MS) - 24L;
            s.repo(MarketCandleRowTable.INSTANCE).findAll(row -> {
                if (row.bucketHour() >= minHour) {
                    var hist = candleHistory.computeIfAbsent(row.poolId(), _ -> new java.util.concurrent.ConcurrentSkipListMap<>());
                    hist.put(row.bucketHour(), row);
                    ShopTables.MarketCandleRow prev = activeCandles.get(row.poolId());
                    if (prev == null || row.bucketHour() >= prev.bucketHour()) {
                        activeCandles.put(row.poolId(), row);
                    }
                }
            });
            return null;
        });
    }

    /** Returns up to {@code hours} recent hourly OHLCV candles for sparkline & trend inspection (O(1) memory). */
    public List<ShopTables.MarketCandleRow> recentCandles(String poolId, int hours) {
        var hist = candleHistory.get(poolId);
        if (hist == null || hist.isEmpty()) return List.of();
        long minHour = (System.currentTimeMillis() / HOUR_MS) - Math.max(1, hours);
        return List.copyOf(hist.tailMap(minHour, true).values());
    }

    /** Renders an 8-level Unicode sparkline (▁▂▃▄▅▆▇█) of recent buy prices for GUI lore & PAPI. */
    public String renderSparkline(String poolId, int hours) {
        List<ShopTables.MarketCandleRow> candles = recentCandles(poolId, hours);
        if (candles.isEmpty()) return "▅▅▅▅▅▅";
        long min = Long.MAX_VALUE, max = Long.MIN_VALUE;
        for (var c : candles) {
            min = Math.min(min, c.closeBuyMinor());
            max = Math.max(max, c.closeBuyMinor());
        }
        char[] bars = {'▁', '▂', '▃', '▄', '▅', '▆', '▇', '█'};
        StringBuilder sb = new StringBuilder(candles.size());
        long span = Math.max(1L, max - min);
        for (var c : candles) {
            int idx = (max == min) ? 4 : (int) Math.min(7L, ((c.closeBuyMinor() - min) * 7L) / span);
            sb.append(bars[Math.max(0, idx)]);
        }
        return sb.toString();
    }

    /** Applies a temporary buy promotion discount on a pool (automatically clamps sell payout below discounted buy!). */
    public boolean setPoolPromotion(String poolId, double buyDiscountRate, long durationMs, String label) {
        LiquidityPool p = pools.get(poolId);
        if (p == null) return false;
        double clamped = Math.clamp(buyDiscountRate, 0.0, 0.80);
        long exp = durationMs > 0L ? System.currentTimeMillis() + durationMs : 0L;
        if (clamped <= 0.0) {
            clearPoolPromotion(poolId);
            return true;
        }
        p.setPromoBuyDiscount(clamped);
        activePromotions.put(poolId, new ActivePromotion(poolId, clamped, exp, label == null ? "" : label));
        bumpEpoch();
        rebuildWorthSnapshot(Set.of(poolId));
        if (subscriptionBus != null) {
            subscriptionBus.publish("pool:" + poolId);
            subscriptionBus.publish("emc:catalog");
        }
        return true;
    }

    public void clearPoolPromotion(String poolId) {
        activePromotions.remove(poolId);
        LiquidityPool p = pools.get(poolId);
        if (p != null) {
            p.setPromoBuyDiscount(0.0);
            bumpEpoch();
            rebuildWorthSnapshot(Set.of(poolId));
            if (subscriptionBus != null) {
                subscriptionBus.publish("pool:" + poolId);
                subscriptionBus.publish("emc:catalog");
            }
        }
    }

    /** Admin intervention: manually adjusts a pool's live stock (with immediate persistence & GUI refresh). */
    public boolean setPoolStock(String poolId, double newStockUnits) {
        LiquidityPool p = pools.get(poolId);
        if (p == null || !Double.isFinite(newStockUnits) || newStockUnits < 1.0) return false;
        long now = System.currentTimeMillis();
        p.setStock(newStockUnits, now);
        markPoolDirty(p);
        bumpEpoch();
        rebuildWorthSnapshot(Set.of(poolId));
        if (subscriptionBus != null) {
            subscriptionBus.publish("pool:" + poolId);
            subscriptionBus.publish("emc:catalog");
        }
        return true;
    }

    /** Uses {@link MaxSellSolver} to compute the exact legal maximum sellable quantity across all limits. */
    public int solveMaxSellable(UUID actorUuid, ShopDsl.ProductSpec prod, int inventoryCount, long nowMs) {
        if (prod == null || !prod.canSell() || inventoryCount <= 0) return 0;
        long upper = inventoryCount;
        long sMax = prod.limits().server().maxSell();
        if (sMax >= 0L) {
            long sUsed = getSoldCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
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

    /** Refreshes expired promotions, embedded shop rotations, and Demand Contracts. */
    public void ensureRotationsAndContracts(long nowMs) {
        // 0. Expire finished pool promotions cleanly
        for (var e : List.copyOf(activePromotions.entrySet())) {
            if (!e.getValue().isActive(nowMs)) {
                clearPoolPromotion(e.getKey());
            }
        }
        // 1. Embedded shop rotations (Black Market, etc.)
        for (ShopDsl.ShopSpec shop : catalog.shops().values()) {
            for (ShopDsl.RotationSpec rot : shop.rotations().values()) {
                String fullId = shop.shopId() + ":" + rot.rotationId();
                ActiveRotation cur = activeRotations.get(fullId);
                if (cur == null || cur.nextResetMs() <= nowMs) {
                    List<String> picked = pickWeightedNoReplacement(rot.entries(), rot.pickCount());
                    long nextReset = rot.schedule().nextResetAfter(nowMs);
                    ActiveRotation next = new ActiveRotation(fullId, nextReset, picked);
                    activeRotations.put(fullId, next);
                    db.rotations.upsertGroupedAsync(new ShopTables.RotationRow(fullId, nextReset, String.join(",", picked)));
                    if (subscriptionBus != null) subscriptionBus.publish("shop:" + shop.shopId());
                }
            }
        }

        // 2. Server Hot Demand Contracts
        ShopDsl.ContractsSpec cSpec = catalog.contracts();
        if (cSpec != null && !cSpec.candidates().isEmpty()) {
            boolean needsRoll = activeContracts.isEmpty()
                    || activeContracts.values().stream().allMatch(c -> c.expiresAtMs() <= nowMs);
            if (needsRoll) {
                activeContracts.clear();
                long expiresAt = cSpec.schedule().nextResetAfter(nowMs);
                List<ShopDsl.ContractCandidateSpec> poolList = new ArrayList<>(cSpec.candidates());
                int count = Math.min(cSpec.activeCount(), poolList.size());
                for (int i = 0; i < count && !poolList.isEmpty(); i++) {
                    double totalW = 0.0;
                    double[] weights = new double[poolList.size()];
                    for (int j = 0; j < poolList.size(); j++) {
                        ShopDsl.ContractCandidateSpec cand = poolList.get(j);
                        LiquidityPool lp = pool(cand.poolId());
                        double med = lp != null ? lp.effectiveMedian() : 1000.0;
                        double stk = lp != null ? Math.max(1.0, lp.effectiveStock(nowMs)) : 1000.0;
                        double w = Math.max(0.1, cand.weightFormula().evaluateOrDefault(10.0, med, stk));
                        weights[j] = w;
                        totalW += w;
                    }
                    double r = ThreadLocalRandom.current().nextDouble(totalW);
                    double acc = 0.0;
                    int chosen = 0;
                    for (int j = 0; j < weights.length; j++) {
                        acc += weights[j];
                        if (r <= acc) { chosen = j; break; }
                    }
                    ShopDsl.ContractCandidateSpec c = poolList.remove(chosen);
                    String cid = c.poolId() + ":" + c.item().material().name() + ":" + expiresAt;
                    int bonusPpm = (int) Math.round(c.bonusMultiplier() * MoneyMath128.ONE);
                    ActiveContract ac = new ActiveContract(
                            cid, c.poolId(), c.item().signature().canonicalKey(),
                            bonusPpm, c.serverQuota(), 0L, c.playerQuota(),
                            c.extraCurrency(), c.extraPerUnit(), expiresAt
                    );
                    activeContracts.put(cid, ac);
                    db.contracts.upsertGroupedAsync(new ShopTables.ContractRow(
                            cid, ac.poolId(), ac.itemKey(), ac.bonusPpm(), ac.quotaTotal(), 0L,
                            ac.playerQuota(), ac.extraCurrency(), ac.extraPerUnit(), ac.expiresAtMs()
                    ));
                }
                bumpEpoch();
                rebuildWorthSnapshot();
            }
        }
    }

    public @Nullable ActiveContract findActiveContract(ItemStack stack, long nowMs) {
        if (stack == null || stack.getType().isAir() || activeContracts.isEmpty()) return null;
        String key = ItemSignature.of(stack, ItemSignature.MatchPolicy.CUSTOM_ID).canonicalKey();
        for (ActiveContract c : activeContracts.values()) {
            if (c.expiresAtMs() > nowMs && c.remainingQuota() > 0L && c.itemKey().equals(key)) {
                return c;
            }
        }
        return null;
    }

    /** Samples online player count for 24h EMA adaptive median scaling (called every 15 minutes). */
    public synchronized void sampleActivePlayers(int onlineUniquePlayers, long nowMs) {
        for (LiquidityPool pool : pools.values()) {
            pool.recordActivePlayers(onlineUniquePlayers, nowMs);
            markPoolDirty(pool);
        }
        bumpEpoch();
        rebuildWorthSnapshot();
    }

    // ==================== Limits & Custom Vars (Lazy Write — Zero Read Bloat!) ====================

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

    // ==================== PricingEngineSPI (ABI v3 — ServicePriority.High) ====================

    @Override
    public long priceEpoch() {
        return marketEpoch.get();
    }

    @Override
    public MarginalBatchQuote quoteBatch(TradeSide side, TxChannel channel, @Nullable UUID actorUuid, List<MarginalItem> items) {
        accessRecipes();
        return quoteBatch(side, channel, actorUuid, items, null, true);
    }

    public MarginalBatchQuote quoteProduct(ShopDsl.ProductSpec product, TradeSide side, TxChannel channel,
                                           @Nullable UUID actor, @Nullable ItemStack stack, int quantity, boolean preview) {
        if (!EmcCatalog.SHOP.equals(product.shopId())) {
            return quoteBatch(side, channel, actor, List.of(new MarginalItem(0, Objects.requireNonNull(stack), quantity)),
                    product, !preview);
        }
        UUID id = UUID.randomUUID();
        long epoch = marketEpoch.get();
        var current = catalog.findProduct(product.shopId(), product.productId());
        if (current != null && quantity > 0 && (side == TradeSide.BUY ? current.canBuy() : current.canSell())) {
            EconomyLedgerService ledger = ledgerSupplier.get();
            CurrencyRegistry currencies = ledger != null ? ledger.currencies() : defaultFallbackRegistry();
            long nowMs = System.currentTimeMillis();
            var priced = quoteDerived(current, side, channel, quantity, currencies, nowMs, Map.of(), true);
            if (priced != null && priced.net() > 0L) {
                long finalNet = priced.net();
                CurrencyId overflowCurr = null;
                long overflowMinor = 0L;
                Map<CurrencyId, Long> finalLegs = new LinkedHashMap<>(priced.currencyLegs());

                // Enforce inherited ProgressiveSellSchedule on derived SELL (closes soft-cap bypass exploit!)
                if (side == TradeSide.SELL && actor != null && current.sellSchedule() != null
                        && priced.currency().id().equals(currencies.primary().id())
                        && finalLegs.size() == 1) {
                    ProgressiveSellSchedule schedule = current.sellSchedule();
                    double quotaMult = progressionSupplier.get().snapshotOrDefault(actor).quotaMultiplier();
                    long used = (long) getCustomVar(actor.toString(), schedule.trackerVar(), nowMs);
                    var split = schedule.apply(used, finalNet, quotaMult);
                    finalNet = split.mainPayoutMinor();
                    finalLegs.put(priced.currency().id(), finalNet);
                    if (split.overflowCurrency() != null && split.overflowPayoutMinor() > 0L) {
                        overflowCurr = split.overflowCurrency();
                        overflowMinor = split.overflowPayoutMinor();
                        finalLegs.merge(overflowCurr, overflowMinor, Long::sum);
                    }
                }

                if (finalNet > 0L || overflowMinor > 0L) {
                    if (!preview) quotedRoutes.put(id, new QuotedRoutes(side, channel, actor,
                            List.of(new RoutedLine(current.qualifiedId(), current.productId(), quantity, priced.deltas()))));
                    var line = new MarginalLineQuote(0, current.qualifiedId(), priced.currency().id(), quantity,
                            priced.gross(), Math.max(0L, priced.gross() - priced.net()), finalNet, overflowCurr, overflowMinor);
                    return new MarginalBatchQuote(id, side, channel, epoch, List.of(line),
                            finalLegs.getOrDefault(currencies.primary().id(), 0L), Collections.unmodifiableMap(finalLegs));
                }
            }
        }
        return new MarginalBatchQuote(id, side, channel, epoch, List.of(), 0L, Map.of());
    }

    private MarginalBatchQuote quoteBatch(TradeSide side, TxChannel channel, @Nullable UUID actorUuid,
                                          List<MarginalItem> items, @Nullable ShopDsl.ProductSpec product, boolean remember) {
        long captured = marketEpoch.get();
        if (items == null || items.isEmpty()) {
            return new MarginalBatchQuote(UUID.randomUUID(), side, channel, captured, List.of(), 0L, Map.of());
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        CurrencyRegistry currencies = ledger != null ? ledger.currencies() : defaultFallbackRegistry();
        long nowMs = System.currentTimeMillis();

        // Track virtual stock shifts across items sharing the same pool inside this single batch!
        Map<String, Double> virtualStockDelta = new HashMap<>();
        // Track virtual personal progressive usage across items inside this batch!
        Map<String, Long> virtualDailyUsed = new HashMap<>();
        double quotaMult = actorUuid != null
                ? progressionSupplier.get().snapshotOrDefault(actorUuid).quotaMultiplier()
                : 1.0;

        List<MarginalLineQuote> lines = new ArrayList<>(items.size());
        Map<CurrencyId, Long> currencyTotals = new LinkedHashMap<>();
        long primaryTotalNet = 0L;
        CurrencyId primaryId = currencies.primary().id();

        List<RoutedLine> routes = new ArrayList<>();
        for (MarginalItem item : items) {
            if (item == null || item.quantity() <= 0 || item.prototype().getType().isAir()) continue;
            ShopDsl.ProductSpec prod = product == null ? bestMatchingProduct(item.prototype(), side)
                    : catalog.findProduct(product.shopId(), product.productId());
            if (prod == null || (side == TradeSide.BUY ? !prod.canBuy() : !prod.canSell())) continue;
            if (product == null && !allowsBatch(prod, side, actorUuid)) continue;
            if (EmcCatalog.SHOP.equals(prod.shopId())) {
                var priced = quoteDerived(prod, side, channel, item.quantity(), currencies, nowMs, virtualStockDelta, false);
                if (priced == null || priced.net() <= 0L) continue;
                var currency = priced.currency().id();
                long channelTax = Math.max(0L, priced.gross() - priced.net());
                long finalMainNet = priced.net();
                CurrencyId overflowCurr = null;
                long overflowMinor = 0L;

                // Apply inherited ProgressiveSellSchedule across batch (shared virtualDailyUsed with atomic products!)
                if (side == TradeSide.SELL && actorUuid != null && prod.sellSchedule() != null
                        && currency.equals(primaryId)) {
                    ProgressiveSellSchedule schedule = prod.sellSchedule();
                    String varId = schedule.trackerVar();
                    long used = virtualDailyUsed.computeIfAbsent(varId,
                            k -> (long) getCustomVar(actorUuid.toString(), k, nowMs));
                    var split = schedule.apply(used, finalMainNet, quotaMult);
                    finalMainNet = split.mainPayoutMinor();
                    virtualDailyUsed.put(varId, split.newUsedPrimaryMinor());
                    if (split.overflowCurrency() != null && split.overflowPayoutMinor() > 0L) {
                        overflowCurr = split.overflowCurrency();
                        overflowMinor = split.overflowPayoutMinor();
                    }
                }
                if (finalMainNet <= 0L && overflowMinor <= 0L) continue;

                String quoteKey = product == null ? prod.qualifiedId() + "#" + item.slot() + "." + lines.size()
                        : prod.qualifiedId();
                lines.add(new MarginalLineQuote(item.slot(), quoteKey, currency, item.quantity(),
                        priced.gross(), channelTax, finalMainNet, overflowCurr, overflowMinor));
                if (finalMainNet > 0L) {
                    currencyTotals.merge(currency, finalMainNet, Long::sum);
                    if (currency.equals(primaryId)) primaryTotalNet += finalMainNet;
                }
                if (overflowCurr != null && overflowMinor > 0L) {
                    currencyTotals.merge(overflowCurr, overflowMinor, Long::sum);
                }
                priced.deltas().forEach((id, delta) -> virtualStockDelta.merge(id, delta, Double::sum));
                if (remember) routes.add(new RoutedLine(quoteKey, prod.productId(), item.quantity(), priced.deltas()));
                continue;
            }
            LiquidityPool pool = pool(prod.liquidityPoolId());
            if (pool == null) continue;

            String currKey = poolCurrencyKeys.getOrDefault(pool.id(), config.defaultCurrency());
            CurrencySpec currSpec = currencies.find(currKey).orElse(null);
            if (currSpec == null) currSpec = currencies.primary();

            double baseStock = pool.effectiveStock(nowMs);
            double shiftedStock = baseStock + virtualStockDelta.getOrDefault(pool.id(), 0.0);
            double effMedian = pool.effectiveMedian();
            var cp = com.aether.shop.engine.pricing.ChannelPolicy.resolve(pool.spec().channelPolicies(), channel);
            double step = cp.stockImpact();
            PricingCurve.EvalContext evalCtx = new PricingCurve.EvalContext(0, 0, 0, 0, pool.emaActivePlayers(), 0, nowMs);

            if (side == TradeSide.BUY) {
                if (step > 0 && pool.spec().curve().maxBuyable(shiftedStock, step) < item.quantity()) continue;
                long cost = pool.spec().curve().quoteBuyMinor(shiftedStock, item.quantity(), step, effMedian,
                        currSpec.scale(), 1.0, pool.promoBuyDiscount(), evalCtx);
                if (cost <= 0L) continue;
                virtualStockDelta.merge(pool.id(), -(item.quantity() * step), Double::sum);
                lines.add(new MarginalLineQuote(item.slot(), prod.qualifiedId(), currSpec.id(), item.quantity(),
                        cost, 0L, cost, null, 0L));
                currencyTotals.merge(currSpec.id(), cost, Long::sum);
                if (currSpec.id().equals(primaryId)) primaryTotalNet += cost;
            } else {
                long gross = pool.spec().curve().quoteSellMinor(shiftedStock, item.quantity(), step, effMedian,
                        currSpec.scale(), pool.spec().spreadRate(), 1.0,
                        pool.promoBuyDiscount(), 0.0, evalCtx);
                long afterChannel = pool.spec().curve().quoteSellMinor(shiftedStock, item.quantity(), step, effMedian,
                        currSpec.scale(), pool.spec().spreadRate(), 1.0,
                        pool.promoBuyDiscount(), cp.extraTaxRate(), evalCtx);
                if (afterChannel <= 0L) continue;
                long channelTax = Math.max(0L, gross - afterChannel);

                // Apply Demand Contract bonus if active & quota remaining
                long bonusAdded = 0L;
                CurrencyId extraCurrId = null;
                long extraMinor = 0L;
                ActiveContract contract = findActiveContract(item.prototype(), nowMs);
                if (contract != null && contract.poolId().equals(pool.id())) {
                    long playerRem = actorUuid == null ? contract.playerQuota()
                            : Math.max(0L, contract.playerQuota() - getSoldCount(actorUuid.toString(), "contract:" + contract.contractId(), nowMs));
                    int boostedQty = (int) Math.min(item.quantity(), Math.min(contract.remainingQuota(), playerRem));
                    if (boostedQty > 0 && contract.bonusMultiplier() > 1.0) {
                        double boostedPart = ((double) afterChannel * boostedQty / item.quantity()) * (contract.bonusMultiplier() - 1.0);
                        bonusAdded = Math.max(0L, (long) Math.floor(boostedPart));
                        if (contract.extraCurrency() != null && contract.extraPerUnit() > 0.0) {
                            CurrencySpec es = currencies.find(contract.extraCurrency()).orElse(null);
                            if (es != null) {
                                extraCurrId = es.id();
                                extraMinor = MoneyMath128.fromDouble(boostedQty * contract.extraPerUnit(), es.scale(), Rounding.FLOOR);
                            }
                        }
                    }
                }
                long preBracketNet = afterChannel + bonusAdded;

                // Apply Personal Progressive Sell Schedule (piecewise integrated across all items in batch!)
                long finalMainNet = preBracketNet;
                CurrencyId overflowCurr = extraCurrId;
                long overflowMinor = extraMinor;
                ProgressiveSellSchedule schedule = prod.sellSchedule();
                if (schedule != null && actorUuid != null) {
                    String varId = schedule.trackerVar();
                    long used = virtualDailyUsed.computeIfAbsent(varId,
                            k -> (long) getCustomVar(actorUuid.toString(), k, nowMs));
                    var split = schedule.apply(used, preBracketNet, quotaMult);
                    finalMainNet = split.mainPayoutMinor();
                    virtualDailyUsed.put(varId, split.newUsedPrimaryMinor());
                    if (split.overflowCurrency() != null && split.overflowPayoutMinor() > 0L) {
                        if (overflowCurr == null || overflowCurr.equals(split.overflowCurrency())) {
                            overflowCurr = split.overflowCurrency();
                            overflowMinor += split.overflowPayoutMinor();
                        }
                    }
                }

                virtualStockDelta.merge(pool.id(), item.quantity() * step, Double::sum);
                lines.add(new MarginalLineQuote(
                        item.slot(), prod.qualifiedId(), currSpec.id(), item.quantity(),
                        gross, channelTax, finalMainNet, overflowCurr, overflowMinor
                ));
                if (finalMainNet > 0L) {
                    currencyTotals.merge(currSpec.id(), finalMainNet, Long::sum);
                    if (currSpec.id().equals(primaryId)) primaryTotalNet += finalMainNet;
                }
                if (overflowCurr != null && overflowMinor > 0L) {
                    currencyTotals.merge(overflowCurr, overflowMinor, Long::sum);
                }
            }
        }
        UUID id = UUID.randomUUID();
        if (!routes.isEmpty()) quotedRoutes.put(id, new QuotedRoutes(side, channel, actorUuid, List.copyOf(routes)));
        return new MarginalBatchQuote(id, side, channel, captured, lines, primaryTotalNet, currencyTotals);
    }

    private boolean allowsBatch(ShopDsl.ProductSpec product, TradeSide side, @Nullable UUID actor) {
        var conditions = side == TradeSide.BUY ? product.buyConditionRaw() : product.sellConditionRaw();
        if (conditions.isEmpty()) return true;
        if (actor == null) return false;
        int order = progression().snapshotOrDefault(actor).currentPhaseOrder();
        for (String condition : conditions) {
            String trimmed = condition.trim();
            if (trimmed.startsWith("permission:")) {
                String perm = trimmed.substring("permission:".length()).trim();
                if (perm.isEmpty()) continue;
                if (Bukkit.getServer() == null) return false;
                var online = Bukkit.getPlayer(actor);
                if (online == null || !online.hasPermission(perm)) return false;
                continue;
            }
            var match = PHASE_CONDITION.matcher(trimmed);
            if (!match.matches()) return false;
            int required;
            try { required = Integer.parseInt(match.group(2)); } catch (NumberFormatException ex) { return false; }
            if (!switch (match.group(1)) {
                case ">=" -> order >= required;
                case "<=" -> order <= required;
                case "==" -> order == required;
                case ">" -> order > required;
                default -> order < required;
            }) return false;
        }
        return true;
    }

    public @Nullable CompositePoolQuoter.Quote composition(ShopDsl.ProductSpec product, long now) {
        var curEmc = emc;
        if (curEmc == null) return null;
        var plans = curEmc.products().get(product.productId());
        if (plans == null) return null;
        var sell = CompositePoolQuoter.quote(plans, false, 1,
                (id, units, buy) -> atomValue(id, units, buy, TxChannel.MANUAL_GUI, now, Map.of(), true));
        return sell != null ? sell : CompositePoolQuoter.quote(plans, true, 1,
                (id, units, buy) -> atomValue(id, units, buy, TxChannel.MANUAL_GUI, now, Map.of(), true));
    }

    private @Nullable DerivedQuote quoteDerived(ShopDsl.ProductSpec product, TradeSide side, TxChannel channel,
                                               int quantity, CurrencyRegistry currencies, long now, Map<String, Double> virtual,
                                               boolean allowMixed) {
        if (emc == null) return null;
        var plans = emc.products().get(product.productId());
        if (plans == null) return null;
        boolean buy = side == TradeSide.BUY;
        var route = CompositePoolQuoter.quote(plans, buy, quantity,
                (id, units, legBuy) -> atomValue(id, units, legBuy, channel, now, virtual, true));
        if (route == null || route.units().isEmpty() || !(route.major() > 0)) return null;
        String firstCurrency = poolCurrencyKey(route.units().keySet().iterator().next());
        boolean mixed = route.units().keySet().stream().anyMatch(id -> !firstCurrency.equals(poolCurrencyKey(id)));
        if (mixed) return allowMixed ? quoteMixed(route, buy, channel, currencies, now, virtual) : null;
        var currency = currencies.find(firstCurrency).orElse(currencies.primary());
        var deltas = new java.util.TreeMap<String, Double>();
        double tax = 0;
        for (var leg : route.units().entrySet()) {
            var policy = ChannelPolicy.resolve(pools.get(leg.getKey()).spec().channelPolicies(), channel);
            deltas.put(leg.getKey(), (buy ? -1 : 1) * leg.getValue() * policy.stockImpact());
            if (!buy && policy.extraTaxRate() > 0) {
                tax += atomValue(leg.getKey(), leg.getValue(), false, channel, now, virtual, false)
                        * policy.extraTaxRate();
            }
        }
        double multiplier = buy ? config.emc().markup() : config.emc().retention();
        long net = PricingCurve.roundMinor(route.major() * multiplier, currency.scale(), buy);
        return new DerivedQuote(currency, PricingCurve.roundMinor((route.major() + tax) * multiplier, currency.scale(), buy),
                net, deltas, Map.of(currency.id(), net));
    }

    private @Nullable DerivedQuote quoteMixed(CompositePoolQuoter.Quote route, boolean buy, TxChannel channel,
                                              CurrencyRegistry currencies, long now, Map<String, Double> virtual) {
        Map<String, Double> deltas = new java.util.TreeMap<>();
        Map<CurrencySpec, LegTotal> amounts = new LinkedHashMap<>();
        double multiplier = buy ? config.emc().markup() : config.emc().retention();
        for (var leg : route.units().entrySet()) {
            var currency = currencies.find(poolCurrencyKey(leg.getKey())).orElse(null);
            if (currency == null) return null;
            double gross = atomValue(leg.getKey(), leg.getValue(), buy, channel, now, virtual, false);
            double net = buy ? gross : atomValue(leg.getKey(), leg.getValue(), false, channel, now, virtual, true);
            amounts.merge(currency, new LegTotal(gross, net), LegTotal::plus);
            var cp = ChannelPolicy.resolve(pools.get(leg.getKey()).spec().channelPolicies(), channel);
            deltas.put(leg.getKey(), (buy ? -1 : 1) * leg.getValue() * cp.stockImpact());
        }
        Map<CurrencyId, Long> totals = new LinkedHashMap<>();
        CurrencySpec primary = null;
        long primaryGross = 0;
        long primaryNet = 0;
        for (var amount : amounts.entrySet()) {
            var currency = amount.getKey();
            long net = PricingCurve.roundMinor(amount.getValue().net() * multiplier, currency.scale(), buy);
            if (net <= 0) continue;
            totals.put(currency.id(), net);
            if (primary == null || currency.equals(currencies.primary())) {
                primary = currency;
                primaryNet = net;
                primaryGross = PricingCurve.roundMinor(amount.getValue().gross() * multiplier, currency.scale(), buy);
            }
        }
        return primary == null ? null : new DerivedQuote(primary, primaryGross, primaryNet, deltas, totals);
    }

    private double atomValue(String id, double units, boolean buy, TxChannel channel, long now,
                             Map<String, Double> virtual, boolean tax) {
        var pool = pools.get(id);
        if (pool == null) return Double.NaN;
        var spec = pool.spec();
        var policy = ChannelPolicy.resolve(spec.channelPolicies(), channel);
        double stock = pool.effectiveStock(now) + virtual.getOrDefault(id, 0.0);
        double impact = policy.stockImpact();
        if (buy && impact > 0 && spec.curve().maxBuyable(stock, units * impact) < 1) return Double.POSITIVE_INFINITY;
        return spec.curve().tradeMajor(buy, stock, units, impact, pool.effectiveMedian(), spec.spreadRate(),
                pool.promoBuyDiscount(), tax ? policy.extraTaxRate() : 0,
                new PricingCurve.EvalContext(0, 0, 0, 0, pool.emaActivePlayers(), 0, now));
    }

    @Override
    public void commitTrade(TradeCommit commit) {
        if (commit == null || commit.lines().isEmpty()) return;
        long nowMs = System.currentTimeMillis();
        EconomyLedgerService ledger = ledgerSupplier.get();
        int primaryScale = ledger != null ? ledger.currencies().primary().scale() : 2;
        var quoted = quotedRoutes.asMap().remove(commit.quoteId());
        List<RoutedLine> routes = quoted != null && quoted.side() == commit.side() && quoted.channel() == commit.channel()
                && Objects.equals(quoted.actor(), commit.actorUuid()) ? new ArrayList<>(quoted.lines()) : new ArrayList<>();

        // Pre-resolve every LiquidityPool touched by this commit so we can acquire locks in strict sorted poolId order!
        List<LiquidityPool> touchedPools = new ArrayList<>();
        for (CommittedLine line : commit.lines()) {
            if (line.productOrPoolKey().startsWith(EmcCatalog.SHOP + ":")) {
                for (RoutedLine r : routes) {
                    if (r.product().equals(line.productOrPoolKey())) {
                        for (String pid : r.deltas().keySet()) {
                            LiquidityPool p = pool(pid);
                            if (p != null) touchedPools.add(p);
                        }
                    }
                }
            } else {
                ShopDsl.ProductSpec prod = resolveProductOrPool(line.productOrPoolKey());
                LiquidityPool p = prod != null ? pool(prod.liquidityPoolId()) : pool(line.productOrPoolKey());
                if (p != null) touchedPools.add(p);
            }
        }

        record PriceChangeNotice(String poolId, long oldBuy, long newBuy, long oldSell, long newSell, double rawStock) {}
        Set<String> changed = new HashSet<>();
        Set<String> changedShops = new HashSet<>();
        List<PriceChangeNotice> priceChanges = new ArrayList<>();
        boolean[] anyPoolChanged = {false};

        LiquidityPool.withOrderedLocks(touchedPools, () -> {
            for (CommittedLine line : commit.lines()) {
                if (line.productOrPoolKey().startsWith(EmcCatalog.SHOP + ":")) {
                    var it = routes.iterator();
                    String baseProdId = stripQuoteSuffix(line.productOrPoolKey().substring((EmcCatalog.SHOP + ":").length()));
                    while (it.hasNext()) {
                        RoutedLine route = it.next();
                        if (!route.product().equals(line.productOrPoolKey()) || route.quantity() < line.quantity()) continue;
                        it.remove();
                        baseProdId = route.baseProductId();
                        double ratio = (double) line.quantity() / route.quantity();
                        for (var leg : route.deltas().entrySet()) {
                            LiquidityPool target = pool(leg.getKey());
                            if (target == null) continue;
                            double scaledDelta = leg.getValue() * ratio;
                            double scaledAtomVol = Math.abs(scaledDelta);
                            long oldBuy = target.unitBuyMinor(1.0, primaryScale, nowMs);
                            long oldSell = target.unitSellMinor(1.0, primaryScale, nowMs);
                            target.commitDelta(scaledDelta, commit.side() == TradeSide.BUY, scaledAtomVol, nowMs);
                            long newBuy = target.unitBuyMinor(1.0, primaryScale, nowMs);
                            long newSell = target.unitSellMinor(1.0, primaryScale, nowMs);
                            markPoolDirty(target);
                            long vol = Math.max(1L, Math.round(scaledAtomVol));
                            updateCandle(target.id(), nowMs, newBuy, newSell,
                                    commit.side() == TradeSide.BUY ? vol : 0L,
                                    commit.side() == TradeSide.SELL ? vol : 0L);
                            changed.add(target.id());
                            if (oldBuy != newBuy || oldSell != newSell) {
                                priceChanges.add(new PriceChangeNotice(target.id(), oldBuy, newBuy, oldSell, newSell, target.rawStock()));
                            }
                        }
                        anyPoolChanged[0] = true;
                        break;
                    }
                    // Update personal progressive sell tracker on derived SELL (closes soft-cap bypass exploit!)
                    if (commit.side() == TradeSide.SELL && commit.actorUuid() != null && line.grossMinor() > 0L) {
                        ShopDsl.ProductSpec derivedProd = catalog.findProduct(EmcCatalog.SHOP, baseProdId);
                        if (derivedProd != null && derivedProd.sellSchedule() != null) {
                            String varId = derivedProd.sellSchedule().trackerVar();
                            double prev = getCustomVar(commit.actorUuid().toString(), varId, nowMs);
                            long nextReset = derivedProd.sellSchedule().resetWindow().nextResetAfter(nowMs);
                            setCustomVar(commit.actorUuid().toString(), varId, prev + line.grossMinor(), nextReset);
                        }
                    }
                    continue;
                }

                ShopDsl.ProductSpec prod = resolveProductOrPool(line.productOrPoolKey());
                LiquidityPool pool = prod != null ? pool(prod.liquidityPoolId()) : pool(line.productOrPoolKey());
                if (pool != null) {
                    long oldBuy = pool.unitBuyMinor(1.0, primaryScale, nowMs);
                    long oldSell = pool.unitSellMinor(1.0, primaryScale, nowMs);
                    if (commit.side() == TradeSide.BUY) {
                        pool.commitBuy(line.quantity(), 1.0, commit.channel(), nowMs);
                    } else {
                        pool.commitSell(line.quantity(), 1.0, commit.channel(), nowMs);
                    }
                    long newBuy = pool.unitBuyMinor(1.0, primaryScale, nowMs);
                    long newSell = pool.unitSellMinor(1.0, primaryScale, nowMs);
                    markPoolDirty(pool);
                    updateCandle(pool.id(), nowMs, newBuy, newSell,
                            commit.side() == TradeSide.BUY ? line.quantity() : 0L,
                            commit.side() == TradeSide.SELL ? line.quantity() : 0L);
                    anyPoolChanged[0] = true;
                    changed.add(pool.id());
                    if (prod != null) changedShops.add(prod.shopId());
                    if (oldBuy != newBuy || oldSell != newSell) {
                        priceChanges.add(new PriceChangeNotice(pool.id(), oldBuy, newBuy, oldSell, newSell, pool.rawStock()));
                    }
                }

                // Update personal progressive tracker & contract quota on SELL
                if (commit.side() == TradeSide.SELL && prod != null && commit.actorUuid() != null) {
                    if (prod.sellSchedule() != null && line.grossMinor() > 0L) {
                        String varId = prod.sellSchedule().trackerVar();
                        double prev = getCustomVar(commit.actorUuid().toString(), varId, nowMs);
                        long nextReset = prod.sellSchedule().resetWindow().nextResetAfter(nowMs);
                        setCustomVar(commit.actorUuid().toString(), varId, prev + line.grossMinor(), nextReset);
                    }
                    for (ActiveContract c : activeContracts.values()) {
                        if (c.expiresAtMs() > nowMs && c.poolId().equals(prod.liquidityPoolId()) && c.remainingQuota() > 0L) {
                            long take = Math.min(c.remainingQuota(), line.quantity());
                            ActiveContract updated = new ActiveContract(
                                    c.contractId(), c.poolId(), c.itemKey(), c.bonusPpm(),
                                    c.quotaTotal(), c.quotaFilled() + take, c.playerQuota(),
                                    c.extraCurrency(), c.extraPerUnit(), c.expiresAtMs()
                            );
                            activeContracts.put(c.contractId(), updated);
                            db.contracts.upsertGroupedAsync(new ShopTables.ContractRow(
                                    updated.contractId(), updated.poolId(), updated.itemKey(), updated.bonusPpm(),
                                    updated.quotaTotal(), updated.quotaFilled(), updated.playerQuota(),
                                    updated.extraCurrency(), updated.extraPerUnit(), updated.expiresAtMs()
                            ));
                            incrementLimit(commit.actorUuid().toString(), "contract:" + c.contractId(), 0L, take, c.expiresAtMs(), nowMs);
                            break;
                        }
                    }
                }
            }
        });

        if (anyPoolChanged[0]) {
            long nextEpoch = marketEpoch.incrementAndGet();
            for (var pc : priceChanges) {
                firePriceChange(pc.poolId(), pc.oldBuy(), pc.newBuy(), pc.oldSell(), pc.newSell(), pc.rawStock(), nextEpoch);
            }
            if (subscriptionBus != null) {
                changed.forEach(id -> subscriptionBus.publish("pool:" + id));
                changedShops.forEach(sid -> subscriptionBus.publish("shop:" + sid));
                subscriptionBus.publish("emc:catalog");
            }
            scheduleWorthRebuild(changed);
        }
    }

    private final java.util.Set<String> pendingWorthPools = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.atomic.AtomicBoolean worthFullRebuildPending = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.atomic.AtomicBoolean worthRebuildScheduled = new java.util.concurrent.atomic.AtomicBoolean();
    private final java.util.concurrent.ScheduledExecutorService worthDebouncer =
            java.util.concurrent.Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("AetherShop-Worth").factory());

    /** Coalesces rapid trade-driven worth updates into a single 250ms debounced async rebuild (sync in headless tests). */
    public void scheduleWorthRebuild(@Nullable Set<String> changedPools) {
        if (Bukkit.getServer() == null) {
            rebuildWorthSnapshot(changedPools);
            return;
        }
        if (changedPools == null || changedPools.isEmpty()) {
            worthFullRebuildPending.set(true);
        } else {
            pendingWorthPools.addAll(changedPools);
        }
        if (worthRebuildScheduled.compareAndSet(false, true)) {
            worthDebouncer.schedule(this::drainScheduledWorthRebuild, 250L, java.util.concurrent.TimeUnit.MILLISECONDS);
        }
    }

    private void drainScheduledWorthRebuild() {
        worthRebuildScheduled.set(false);
        boolean full = worthFullRebuildPending.getAndSet(false);
        Set<String> batch = null;
        if (!full) {
            batch = new HashSet<>();
            var it = pendingWorthPools.iterator();
            while (it.hasNext()) {
                String id = it.next();
                it.remove();
                batch.add(id);
            }
            if (batch.isEmpty()) return;
        } else {
            pendingWorthPools.clear();
        }
        try {
            rebuildWorthSnapshot(full ? null : batch);
        } catch (Throwable ex) {
            if (logger != null) logger.warning("Debounced worth snapshot rebuild failed: " + ex.getMessage());
        }
    }

    public void shutdownWorthDebouncer() {
        worthDebouncer.shutdownNow();
    }

    private static String stripQuoteSuffix(String id) {
        int hash = id.indexOf('#');
        return hash > 0 ? id.substring(0, hash) : id;
    }

    // ==================== AetherShopAPI ====================

    @Override public PricingEngineSPI pricing() { return this; }
    @Override public OneBlockProgressionProvider progression() { return progressionSupplier.get(); }
    @Override public long marketEpoch() { return marketEpoch.get(); }
    @Override public String activeCurrencyId() { return config.defaultCurrency(); }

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

    /** Flushes dirty dynamic pool snapshots to {@code shop.db} via {@link WriteBehindBatcher}. */
    public void flushDirtyState() {
        synchronized (catalogLifecycleLock) {
            var pending = dirtyPools.drainAll();
            if (pending.isEmpty()) return;
            try {
                db.marketState.upsertBatch(pending.values());
            } catch (SQLException ex) {
                dirtyPools.restoreMissing(pending);
                if (logger != null) logger.warning("Failed flushing market state: " + ex.getMessage());
            }
        }
    }

    /** Rebuilds the immutable read-only worth snapshot read by Netty packet overlay (zero Bukkit/PAPI on Netty!). */
    public void rebuildWorthSnapshot() { rebuildWorthSnapshot(null); }

    private void rebuildWorthSnapshot(@Nullable Set<String> changedPools) {
        synchronized (worthRebuildLock) {
            var curEmc = this.emc;
            var curCatalog = this.catalog;
            boolean incremental = changedPools != null && curEmc != null
                    && changedPools.stream().allMatch(curEmc.graph().affected()::containsKey);
            Set<String> affected = new HashSet<>();
            if (incremental) {
                for (String pool : changedPools) affected.addAll(curEmc.graph().affected().getOrDefault(pool, Set.of()));
            }
            EconomyLedgerService ledger = ledgerSupplier.get();
            CurrencyRegistry currencies = ledger != null ? ledger.currencies() : defaultFallbackRegistry();
            long now = System.currentTimeMillis();
            Map<ItemSignature, CachedWorthHint> map = incremental ? new HashMap<>(worth.signatures()) : new HashMap<>();
            Map<String, CachedWorthHint> matMap = incremental ? new HashMap<>(worth.materials()) : new HashMap<>();
            Map<String, CachedWorthHint> customMap = incremental ? new HashMap<>(worth.custom()) : new HashMap<>();
            var boLookup = this.bestBuyOrderLookup;

            List<ShopDsl.ProductSpec> toEval;
            if (incremental) {
                toEval = new ArrayList<>(affected.size() + changedPools.size());
                for (String key : affected) {
                    var item = curEmc.items().get(key);
                    if (item != null) map.remove(item.signature());
                    if (key.startsWith("minecraft:")) matMap.remove(key);
                    else if (!key.startsWith("exact:")) customMap.remove(key);
                }
                ShopDsl.ShopSpec emcShop = curCatalog.shops().get(EmcCatalog.SHOP);
                if (emcShop != null) {
                    for (String key : affected) {
                        ShopDsl.ProductSpec p = emcShop.products().get(key);
                        if (p != null && p.canSell()) toEval.add(p);
                    }
                }
                for (ShopDsl.ShopSpec shop : curCatalog.shops().values()) {
                    if (EmcCatalog.SHOP.equals(shop.shopId())) continue;
                    for (ShopDsl.ProductSpec p : shop.products().values()) {
                        if (p.canSell() && p.liquidityPoolId() != null && changedPools.contains(p.liquidityPoolId())) {
                            toEval.add(p);
                        }
                    }
                }
            } else {
                toEval = new ArrayList<>();
                for (ShopDsl.ShopSpec shop : curCatalog.shops().values()) {
                    for (ShopDsl.ProductSpec p : shop.products().values()) {
                        if (p.canSell() && p.giveItem()) toEval.add(p);
                    }
                }
            }

            for (ShopDsl.ProductSpec prod : toEval) {
                LiquidityPool pool = pool(prod.liquidityPoolId());
                var derived = EmcCatalog.SHOP.equals(prod.shopId())
                        ? quoteDerived(prod, TradeSide.SELL, TxChannel.MANUAL_GUI, 1, currencies, now, Map.of(), false) : null;
                if (pool == null && derived == null) continue;
                CurrencySpec spec = derived == null ? currencies.find(poolCurrencyKey(pool.id())).orElse(currencies.primary())
                        : derived.currency();
                long serverSell = derived == null ? pool.unitSellMinor(1.0, spec.scale(), now) : derived.net();
                ItemSignature sig = prod.displayItem().signature();
                boolean hot = activeContracts.values().stream()
                        .anyMatch(c -> c.expiresAtMs() > now && c.remainingQuota() > 0L && c.itemKey().equals(sig.canonicalKey()));
                long bestBo = boLookup != null ? boLookup.apply(sig) : 0L;
                long effective = Math.max(serverSell, bestBo);
                if (effective > 0L) {
                    CachedWorthHint hint = new CachedWorthHint(effective, spec.symbol(), spec.scale(), bestBo > serverSell, hot);
                    CachedWorthHint prev = map.get(sig);
                    if (prev == null || effective > prev.unitSellMinor()) {
                        map.put(sig, hint);
                    }
                    String prov = prod.displayItem().provider();
                    String pid = prod.displayItem().providerId();
                    if (prod.displayItem().matchPolicy() == ItemSignature.MatchPolicy.EXACT && prod.displayItem().prototype() != null) continue;
                    if (prov == null || prov.isBlank()) {
                        String matKey = prod.displayItem().material().key().asString();
                        CachedWorthHint prevMat = matMap.get(matKey);
                        if (prevMat == null || effective > prevMat.unitSellMinor()) {
                            matMap.put(matKey, hint);
                        }
                    } else if (pid != null && !pid.isBlank()) {
                        String normFull = (prov.trim() + ":" + pid.trim()).toLowerCase(Locale.ROOT);
                        String bare = pid.trim().toLowerCase(Locale.ROOT);
                        customMap.merge(normFull, hint, (a, b) -> b.unitSellMinor() > a.unitSellMinor() ? b : a);
                        customMap.merge(bare, hint, (a, b) -> b.unitSellMinor() > a.unitSellMinor() ? b : a);
                    }
                }
            }
            this.worth = new WorthIndex(Map.copyOf(map), Map.copyOf(matMap), Map.copyOf(customMap));
        }
    }

    private void bumpEpoch() {
        marketEpoch.incrementAndGet();
    }

    private void markPoolDirty(LiquidityPool pool) {
        dirtyPools.markDirty(pool.id(), stateRow(pool));
    }

    private static ShopTables.MarketStateRow stateRow(LiquidityPool pool) {
        return new ShopTables.MarketStateRow(pool.id(), pool.rawStock(), pool.emaActivePlayers(),
                pool.volBuy24h(), pool.volSell24h(), pool.lastUpdatedMs());
    }

    private void updateCandle(String poolId, long nowMs, long buyMinor, long sellMinor, long buyVol, long sellVol) {
        long bucket = nowMs / HOUR_MS;
        ShopTables.MarketCandleRow next = activeCandles.compute(poolId, (_, prev) -> {
            if (prev == null || prev.bucketHour() != bucket) {
                return new ShopTables.MarketCandleRow(poolId, bucket, buyMinor, buyMinor, buyMinor, buyMinor, sellMinor, buyVol, sellVol);
            }
            return new ShopTables.MarketCandleRow(
                    poolId, bucket, prev.openBuyMinor(),
                    Math.max(prev.highBuyMinor(), buyMinor),
                    Math.min(prev.lowBuyMinor(), buyMinor),
                    buyMinor, sellMinor,
                    prev.buyVol() + buyVol, prev.sellVol() + sellVol
            );
        });
        var hist = candleHistory.computeIfAbsent(poolId, _ -> new java.util.concurrent.ConcurrentSkipListMap<>());
        hist.put(bucket, next);
        long pruneBefore = bucket - 30L;
        hist.headMap(pruneBefore, false).clear();
        db.marketCandles.upsertGroupedAsync(next);
    }

    private void firePriceChange(String poolId, long oldBuy, long newBuy, long oldSell, long newSell, double stock, long epoch) {
        if (Bukkit.getServer() == null) return;
        try {
            com.aether.runtime.PaperRuntime.callEventAsync(null,
                    () -> new MarketPriceChangeEvent(poolId, oldBuy, newBuy, oldSell, newSell, stock, epoch));
        } catch (Throwable ignored) {
        }
    }

    private @Nullable ShopDsl.ProductSpec bestMatchingProduct(ItemStack stack, TradeSide side) {
        List<ShopDsl.ProductSpec> matches = catalog.findMatching(stack);
        for (ShopDsl.ProductSpec p : matches) {
            if (side == TradeSide.BUY && p.canBuy()) return p;
            if (side == TradeSide.SELL && p.canSell()) return p;
        }
        return null;
    }

    private @Nullable ShopDsl.ProductSpec resolveProductOrPool(String key) {
        int colon = key.indexOf(':');
        if (colon > 0) {
            return catalog.findProduct(key.substring(0, colon), key.substring(colon + 1));
        }
        return null;
    }

    private static List<String> pickWeightedNoReplacement(List<ShopDsl.RotationEntry> entries, int pickCount) {
        List<ShopDsl.RotationEntry> remaining = new ArrayList<>(entries);
        List<String> out = new ArrayList<>(Math.min(pickCount, remaining.size()));
        for (int i = 0; i < pickCount && !remaining.isEmpty(); i++) {
            double total = 0.0;
            for (var e : remaining) total += Math.max(0.01, e.weight());
            double r = ThreadLocalRandom.current().nextDouble(total);
            double acc = 0.0;
            int idx = 0;
            for (int j = 0; j < remaining.size(); j++) {
                acc += Math.max(0.01, remaining.get(j).weight());
                if (r <= acc) { idx = j; break; }
            }
            out.add(remaining.remove(idx).productId());
        }
        return List.copyOf(out);
    }

    private static CurrencyRegistry defaultFallbackRegistry() {
        return new CurrencyRegistry(List.of(new CurrencySpec(
                new CurrencyId(0, "coins"), "Coins", "⛁", 2, 0L, Long.MAX_VALUE, true, true, 0, true, null
        )));
    }
}
