package com.aether.shop.plugin.market;

import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.item.ItemSignature;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.emc.EmcCatalog;
import com.aether.shop.plugin.emc.EmcOverridesStore;
import org.bukkit.Bukkit;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.logging.Logger;

/**
 * Maintains the immutable Netty-safe {@link MarketService.WorthIndex} snapshot with
 * O(1) dirty-pool marking and &ge;250ms asynchronous debounced incremental rebuilds.
 */
public final class WorthSnapshotBuilder {
    public static final long DEFAULT_DEBOUNCE_MS = 250L;

    private final MarketService market;
    private final @Nullable Logger logger;
    private final long debounceMs;

    private final Object worthRebuildLock = new Object();
    private volatile MarketService.WorthIndex worth = new MarketService.WorthIndex(Map.of(), Map.of(), Map.of());
    private volatile @Nullable Function<ItemSignature, Long> bestBuyOrderLookup;
    private volatile boolean forceAsyncDebounce;

    private final Set<String> pendingWorthPools = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean worthFullRebuildPending = new AtomicBoolean();
    private final AtomicBoolean worthRebuildScheduled = new AtomicBoolean();
    private final AtomicLong rebuildCount = new AtomicLong();
    private final AtomicLong dirtyMarkCount = new AtomicLong();
    private final ScheduledExecutorService worthDebouncer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("AetherShop-Worth").factory());

    public WorthSnapshotBuilder(MarketService market, @Nullable Logger logger) {
        this(market, logger, DEFAULT_DEBOUNCE_MS);
    }

    public WorthSnapshotBuilder(MarketService market, @Nullable Logger logger, long debounceMs) {
        this.market = market;
        this.logger = logger;
        this.debounceMs = Math.max(1L, debounceMs);
    }

    public MarketService.WorthIndex worthIndex() { return worth; }
    public Map<ItemSignature, MarketService.CachedWorthHint> worthSnapshot() { return worth.signatures(); }
    public Map<String, MarketService.CachedWorthHint> worthByMaterialKey() { return worth.materials(); }
    public Map<String, MarketService.CachedWorthHint> worthByCustomId() { return worth.custom(); }
    public long rebuildCount() { return rebuildCount.get(); }
    public long dirtyMarkCount() { return dirtyMarkCount.get(); }
    public long debounceMs() { return debounceMs; }
    public int pendingPoolCount() { return pendingWorthPools.size(); }
    public boolean isRebuildScheduled() { return worthRebuildScheduled.get(); }

    public void setForceAsyncDebounce(boolean forceAsyncDebounce) {
        this.forceAsyncDebounce = forceAsyncDebounce;
    }

    public void setBestBuyOrderLookup(@Nullable Function<ItemSignature, Long> lookup) {
        this.bestBuyOrderLookup = lookup;
        rebuildNow(null);
    }

    /** Coalesces rapid trade-driven worth updates into a single debounced async rebuild (sync in headless tests unless forced). */
    public void scheduleWorthRebuild(@Nullable Set<String> changedPools) {
        if (Bukkit.getServer() == null && !forceAsyncDebounce) {
            rebuildNow(changedPools);
            return;
        }
        markDirtyAndSchedule(changedPools);
    }

    /** Always performs O(1) dirty marking and schedules a debounced async rebuild (never blocks caller on worthRebuildLock). */
    public void markDirtyAndSchedule(@Nullable Set<String> changedPools) {
        dirtyMarkCount.incrementAndGet();
        if (changedPools == null || changedPools.isEmpty()) {
            worthFullRebuildPending.set(true);
        } else {
            pendingWorthPools.addAll(changedPools);
        }
        if (worthRebuildScheduled.compareAndSet(false, true) && !worthDebouncer.isShutdown()) {
            worthDebouncer.schedule(this::drainScheduledWorthRebuild, debounceMs, TimeUnit.MILLISECONDS);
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
            rebuildNow(full ? null : batch);
        } catch (Throwable ex) {
            if (logger != null) logger.warning("Debounced worth snapshot rebuild failed: " + ex.getMessage());
        }
    }

    /** Rebuilds the immutable read-only worth snapshot (incremental when {@code changedPools} is tracked in EMC graph). */
    public void rebuildNow(@Nullable Set<String> changedPools) {
        synchronized (worthRebuildLock) {
            var curEmc = market.emc();
            var curCatalog = market.catalog();
            if (curCatalog == null) return;
            boolean incremental = changedPools != null && curEmc != null
                    && changedPools.stream().allMatch(curEmc.graph().affected()::containsKey);
            Set<String> affected = new HashSet<>();
            if (incremental) {
                for (String pool : changedPools) {
                    affected.addAll(curEmc.graph().affected().getOrDefault(pool, Set.of()));
                }
            }
            EconomyLedgerService ledger = market.ledger();
            CurrencyRegistry currencies = ledger != null ? ledger.currencies() : MarketCatalogLifecycle.defaultFallbackRegistry();
            long now = System.currentTimeMillis();
            Map<ItemSignature, MarketService.CachedWorthHint> map = incremental ? new HashMap<>(worth.signatures()) : new HashMap<>();
            Map<String, MarketService.CachedWorthHint> matMap = incremental ? new HashMap<>(worth.materials()) : new HashMap<>();
            Map<String, MarketService.CachedWorthHint> customMap = incremental ? new HashMap<>(worth.custom()) : new HashMap<>();
            var boLookup = this.bestBuyOrderLookup;

            List<ShopDsl.ProductSpec> toEval = collectProductsToEvaluate(
                    curCatalog, curEmc, incremental, changedPools, affected, map, matMap, customMap);

            for (ShopDsl.ProductSpec prod : toEval) {
                LiquidityPool pool = market.pool(prod.liquidityPoolId());
                var derived = EmcCatalog.SHOP.equals(prod.shopId())
                        ? market.tradeExecutor().quoteDerived(prod, TradeSide.SELL, TxChannel.MANUAL_GUI, 1, currencies, now, Map.of(), false)
                        : null;
                if (pool == null && derived == null) continue;
                CurrencySpec spec = derived == null
                        ? currencies.find(market.poolCurrencyKey(pool.id())).orElse(currencies.primary())
                        : derived.currency();
                long serverSell = derived == null ? pool.unitSellMinor(1.0, spec.scale(), now) : derived.net();
                ItemSignature sig = prod.displayItem().signature();
                boolean hot = market.activeContractsMap().values().stream()
                        .anyMatch(c -> c.expiresAtMs() > now && c.remainingQuota() > 0L && c.itemKey().equals(sig.canonicalKey()));
                long bestBo = boLookup != null ? boLookup.apply(sig) : 0L;
                long effective = Math.max(serverSell, bestBo);
                if (effective > 0L) {
                    var hint = new MarketService.CachedWorthHint(effective, spec.symbol(), spec.scale(), bestBo > serverSell, hot);
                    var prev = map.get(sig);
                    if (prev == null || effective > prev.unitSellMinor()) {
                        map.put(sig, hint);
                    }
                    indexByMaterialOrCustom(prod, hint, effective, matMap, customMap);
                }
            }
            this.worth = new MarketService.WorthIndex(Map.copyOf(map), Map.copyOf(matMap), Map.copyOf(customMap));
            rebuildCount.incrementAndGet();
        }
    }

    private static List<ShopDsl.ProductSpec> collectProductsToEvaluate(
            ShopDsl.ShopCatalog curCatalog,
            @Nullable EmcCatalog curEmc,
            boolean incremental,
            @Nullable Set<String> changedPools,
            Set<String> affected,
            Map<ItemSignature, MarketService.CachedWorthHint> map,
            Map<String, MarketService.CachedWorthHint> matMap,
            Map<String, MarketService.CachedWorthHint> customMap
    ) {
        if (incremental && curEmc != null && changedPools != null) {
            List<ShopDsl.ProductSpec> toEval = new ArrayList<>(affected.size() + changedPools.size());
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
            return toEval;
        }
        List<ShopDsl.ProductSpec> toEval = new ArrayList<>();
        for (ShopDsl.ShopSpec shop : curCatalog.shops().values()) {
            for (ShopDsl.ProductSpec p : shop.products().values()) {
                if (p.canSell() && p.giveItem()) toEval.add(p);
            }
        }
        return toEval;
    }

    private static void indexByMaterialOrCustom(
            ShopDsl.ProductSpec prod,
            MarketService.CachedWorthHint hint,
            long effective,
            Map<String, MarketService.CachedWorthHint> matMap,
            Map<String, MarketService.CachedWorthHint> customMap
    ) {
        String prov = prod.displayItem().provider();
        String pid = prod.displayItem().providerId();
        if (prod.displayItem().matchPolicy() == ItemSignature.MatchPolicy.EXACT && prod.displayItem().prototype() != null) {
            return;
        }
        if (prov == null || prov.isBlank()) {
            String matKey = prod.displayItem().material().key().asString();
            var prevMat = matMap.get(matKey);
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

    public void shutdown() {
        worthDebouncer.shutdownNow();
        try {
            worthDebouncer.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
        }
        EmcOverridesStore.awaitPendingWrites(Duration.ofSeconds(5));
    }
}
