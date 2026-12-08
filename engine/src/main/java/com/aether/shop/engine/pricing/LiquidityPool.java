package com.aether.shop.engine.pricing;

import com.aether.economy.ledger.TxChannel;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * Dynamic liquidity pool protected by an explicit fine-grained {@link ReentrantLock}.
 *
 * <p>Multi-pool EMC derived trades acquire pool locks in strict lexicographical {@code poolId}
 * order via {@link #withOrderedLocks(Collection, Supplier)} — completely deadlock-free and
 * avoiding any global market lock contention.
 */
public final class LiquidityPool {
    private static final double LN2 = Math.log(2.0);
    private static final double EMA_WINDOW_SEC = 86_400.0;

    public record AdaptivePlayersConfig(boolean enabled, double refPlayers, double exponent, double minMult, double maxMult) {
        public static final AdaptivePlayersConfig DEFAULT = new AdaptivePlayersConfig(true, 30.0, 0.75, 0.3, 4.0);
        public static final AdaptivePlayersConfig DISABLED = new AdaptivePlayersConfig(false, 30.0, 0.75, 1.0, 1.0);

        public AdaptivePlayersConfig {
            if (refPlayers <= 0.0 || minMult <= 0.0 || maxMult < minMult || !Double.isFinite(exponent)) {
                throw new IllegalArgumentException("Invalid AdaptivePlayersConfig");
            }
        }
    }

    public record Spec(
            String poolId,
            PricingCurve curve,
            double baseMedian,
            double spreadRate,
            double surplusHalfLifeSec,
            double deficitHalfLifeSec,
            AdaptivePlayersConfig adaptivePlayers,
            Map<TxChannel, ChannelPolicy> channelPolicies
    ) {
        public Spec {
            Objects.requireNonNull(poolId, "poolId");
            Objects.requireNonNull(curve, "curve");
            if (poolId.isBlank()) throw new IllegalArgumentException("Blank poolId");
            if (!Double.isFinite(baseMedian) || baseMedian <= 0.0) throw new IllegalArgumentException("baseMedian <= 0");
            if (!Double.isFinite(spreadRate) || spreadRate < 0.0 || spreadRate >= 1.0) throw new IllegalArgumentException("Invalid spreadRate");
            if (surplusHalfLifeSec <= 0.0 || deficitHalfLifeSec <= 0.0) throw new IllegalArgumentException("Half-lives must be > 0");
            adaptivePlayers = adaptivePlayers == null ? AdaptivePlayersConfig.DISABLED : adaptivePlayers;
            channelPolicies = channelPolicies == null ? ChannelPolicy.defaultMatrix() : Map.copyOf(channelPolicies);
        }
    }

    public record PoolQuote(
            long grossMinor,
            long channelTaxMinor,
            long netMinor,
            double stockBefore,
            double stockAfter,
            double effectiveMedian
    ) {}

    private final Spec spec;
    private final ReentrantLock lock = new ReentrantLock();
    private double stockUnits;
    private double emaActivePlayers;
    private long lastUpdatedMs;
    private long lastEmaSampleMs;
    private long volBuy24h;
    private long volSell24h;
    private volatile double promoBuyDiscount;

    public LiquidityPool(Spec spec, long nowMs) {
        this(spec, spec.baseMedian(), spec.adaptivePlayers().refPlayers(), 0L, 0L, nowMs);
    }

    public LiquidityPool(Spec spec, double initialStock, double initialEmaPlayers,
                         long volBuy24h, long volSell24h, long lastUpdatedMs) {
        this.spec = Objects.requireNonNull(spec, "spec");
        this.stockUnits = spec.curve().requiresPositiveStockFloor() ? Math.max(1.0, initialStock) : initialStock;
        this.emaActivePlayers = Math.max(1.0, initialEmaPlayers);
        this.volBuy24h = Math.max(0L, volBuy24h);
        this.volSell24h = Math.max(0L, volSell24h);
        this.lastUpdatedMs = lastUpdatedMs;
        this.lastEmaSampleMs = lastUpdatedMs;
    }

    /** Executes {@code action} while holding all distinct pools' {@link ReentrantLock}s in sorted {@code poolId} order. */
    public static <T> T withOrderedLocks(Collection<LiquidityPool> pools, Supplier<T> action) {
        if (pools == null || pools.isEmpty()) return action.get();
        if (pools.size() == 1) {
            LiquidityPool single = pools.iterator().next();
            if (single == null) return action.get();
            single.lock.lock();
            try {
                return action.get();
            } finally {
                single.lock.unlock();
            }
        }
        List<LiquidityPool> ordered = new ArrayList<>(pools.size());
        for (LiquidityPool p : pools) {
            if (p != null) ordered.add(p);
        }
        if (ordered.isEmpty()) return action.get();
        ordered.sort(Comparator.comparing(LiquidityPool::id));
        List<LiquidityPool> acquired = new ArrayList<>(ordered.size());
        LiquidityPool prev = null;
        try {
            for (LiquidityPool p : ordered) {
                if (prev != null && prev.id().equals(p.id())) continue;
                p.lock.lock();
                acquired.add(p);
                prev = p;
            }
            return action.get();
        } finally {
            for (int i = acquired.size() - 1; i >= 0; i--) {
                acquired.get(i).lock.unlock();
            }
        }
    }

    public static void withOrderedLocks(Collection<LiquidityPool> pools, Runnable action) {
        withOrderedLocks(pools, () -> {
            action.run();
            return null;
        });
    }

    public Spec spec() { return spec; }
    public String id() { return spec.poolId(); }
    public ReentrantLock lock() { return lock; }

    public double rawStock() {
        lock.lock();
        try { return stockUnits; } finally { lock.unlock(); }
    }

    public double emaActivePlayers() {
        lock.lock();
        try { return emaActivePlayers; } finally { lock.unlock(); }
    }

    public long lastUpdatedMs() {
        lock.lock();
        try { return lastUpdatedMs; } finally { lock.unlock(); }
    }

    public long volBuy24h() {
        lock.lock();
        try { return volBuy24h; } finally { lock.unlock(); }
    }

    public long volSell24h() {
        lock.lock();
        try { return volSell24h; } finally { lock.unlock(); }
    }

    public double promoBuyDiscount() { return promoBuyDiscount; }
    public void setPromoBuyDiscount(double discount) {
        this.promoBuyDiscount = Math.clamp(discount, 0.0, 0.95);
    }

    /** Updates 24h exponential moving average of active players. */
    public void recordActivePlayers(int onlineUniquePlayers, long nowMs) {
        lock.lock();
        try {
            double sample = Math.max(1.0, onlineUniquePlayers);
            if (lastEmaSampleMs <= 0L || nowMs <= lastEmaSampleMs) {
                this.emaActivePlayers = sample;
                this.lastEmaSampleMs = nowMs;
                return;
            }
            double dtSec = (nowMs - lastEmaSampleMs) / 1000.0;
            double alpha = -Math.expm1(-dtSec / EMA_WINDOW_SEC);
            this.emaActivePlayers = emaActivePlayers + alpha * (sample - emaActivePlayers);
            this.lastEmaSampleMs = nowMs;
        } finally {
            lock.unlock();
        }
    }

    public double effectiveMedian() {
        lock.lock();
        try {
            return effectiveMedianUnlocked();
        } finally {
            lock.unlock();
        }
    }

    private double effectiveMedianUnlocked() {
        AdaptivePlayersConfig ap = spec.adaptivePlayers();
        if (!ap.enabled()) {
            return spec.baseMedian();
        }
        double mult = Math.clamp(Math.pow(Math.max(1.0, emaActivePlayers) / ap.refPlayers(), ap.exponent()),
                ap.minMult(), ap.maxMult());
        return spec.baseMedian() * mult;
    }

    /** Asymmetric continuous-time Ornstein-Uhlenbeck wall-clock reversion without mutating state. */
    public double effectiveStock(long nowMs) {
        lock.lock();
        try {
            return effectiveStockUnlocked(nowMs);
        } finally {
            lock.unlock();
        }
    }

    private double effectiveStockUnlocked(long nowMs) {
        double m = effectiveMedianUnlocked();
        double dtSec = Math.max(0.0, (nowMs - lastUpdatedMs) / 1000.0);
        if (dtSec == 0.0 || stockUnits == m) {
            return stockUnits;
        }
        double halfLife = stockUnits > m ? spec.surplusHalfLifeSec() : spec.deficitHalfLifeSec();
        return m + (stockUnits - m) * Math.exp(-LN2 * dtSec / halfLife);
    }

    public long unitBuyMinor(double units, int scale, long nowMs) {
        return quoteBuy(1, units, TxChannel.MANUAL_GUI, scale, nowMs, PricingCurve.EvalContext.EMPTY).netMinor();
    }

    public long unitSellMinor(double units, int scale, long nowMs) {
        return quoteSell(1, units, TxChannel.MANUAL_GUI, scale, nowMs, PricingCurve.EvalContext.EMPTY).netMinor();
    }

    /** Pure side-effect-free buy quote. */
    public PoolQuote quoteBuy(int quantity, double units,
                              TxChannel channel, int scale, long nowMs, PricingCurve.EvalContext ctx) {
        lock.lock();
        try {
            double m = effectiveMedianUnlocked();
            double s0 = effectiveStockUnlocked(nowMs);
            if (quantity <= 0 || !Double.isFinite(units) || units <= 0.0) {
                return new PoolQuote(0L, 0L, 0L, s0, s0, m);
            }
            ChannelPolicy cp = ChannelPolicy.resolve(spec.channelPolicies(), channel);
            double step = units * cp.stockImpact();
            PricingCurve.EvalContext effCtx = withOnline(ctx, emaActivePlayers, nowMs);
            long total = spec.curve().quoteBuyMinor(s0, quantity, step, m, scale, units, promoBuyDiscount, effCtx);
            double sAfter = s0 - quantity * step;
            return new PoolQuote(total, 0L, total, s0, sAfter, m);
        } finally {
            lock.unlock();
        }
    }

    /** Pure side-effect-free sell quote with channel extra tax, stock impact, promotion clamp, and spread. */
    public PoolQuote quoteSell(int quantity, double units,
                               TxChannel channel, int scale, long nowMs, PricingCurve.EvalContext ctx) {
        lock.lock();
        try {
            double m = effectiveMedianUnlocked();
            double s0 = effectiveStockUnlocked(nowMs);
            if (quantity <= 0 || !Double.isFinite(units) || units <= 0.0) {
                return new PoolQuote(0L, 0L, 0L, s0, s0, m);
            }
            ChannelPolicy cp = ChannelPolicy.resolve(spec.channelPolicies(), channel);
            double step = units * cp.stockImpact();
            PricingCurve.EvalContext effCtx = withOnline(ctx, emaActivePlayers, nowMs);
            long gross = spec.curve().quoteSellMinor(s0, quantity, step, m, scale, spec.spreadRate(),
                    units, promoBuyDiscount, 0.0, effCtx);
            long net = spec.curve().quoteSellMinor(s0, quantity, step, m, scale, spec.spreadRate(),
                    units, promoBuyDiscount, cp.extraTaxRate(), effCtx);
            long tax = Math.max(0L, gross - net);
            double sAfter = s0 + quantity * step;
            return new PoolQuote(gross, tax, net, s0, sAfter, m);
        } finally {
            lock.unlock();
        }
    }

    /** Commits a buy trade into the pool (decreases stock) and advances wall-clock timestamp. */
    public double commitBuy(int quantity, double units, TxChannel channel, long nowMs) {
        lock.lock();
        try {
            if (quantity <= 0 || !Double.isFinite(units) || units <= 0.0) return effectiveStockUnlocked(nowMs);
            ChannelPolicy cp = ChannelPolicy.resolve(spec.channelPolicies(), channel);
            double step = units * cp.stockImpact();
            double s0 = effectiveStockUnlocked(nowMs);
            double next = s0 - quantity * step;
            if (spec.curve().requiresPositiveStockFloor()) {
                next = Math.max(1.0, next);
            }
            this.stockUnits = next;
            this.lastUpdatedMs = Math.max(this.lastUpdatedMs, nowMs);
            this.volBuy24h += Math.max(1L, Math.round(quantity * units));
            return next;
        } finally {
            lock.unlock();
        }
    }

    /** Commits a sell trade into the pool (increases stock) and advances wall-clock timestamp. */
    public double commitSell(int quantity, double units, TxChannel channel, long nowMs) {
        lock.lock();
        try {
            if (quantity <= 0 || !Double.isFinite(units) || units <= 0.0) return effectiveStockUnlocked(nowMs);
            ChannelPolicy cp = ChannelPolicy.resolve(spec.channelPolicies(), channel);
            double step = units * cp.stockImpact();
            double s0 = effectiveStockUnlocked(nowMs);
            double next = s0 + quantity * step;
            this.stockUnits = next;
            this.lastUpdatedMs = Math.max(this.lastUpdatedMs, nowMs);
            this.volSell24h += Math.max(1L, Math.round(quantity * units));
            return next;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Commits an arbitrary signed continuous stock delta (used by multi-atom EMC derived trades),
     * enforcing positive-stock-floor invariants and scaled atomic volume tracking.
     */
    public double commitDelta(double delta, boolean buy, double scaledAtomUnits, long nowMs) {
        lock.lock();
        try {
            double s0 = effectiveStockUnlocked(nowMs);
            if (!Double.isFinite(delta) || delta == 0.0) return s0;
            double next = s0 + delta;
            if (spec.curve().requiresPositiveStockFloor()) {
                next = Math.max(1.0, next);
            }
            this.stockUnits = next;
            this.lastUpdatedMs = Math.max(this.lastUpdatedMs, nowMs);
            long vol = (Double.isFinite(scaledAtomUnits) && scaledAtomUnits > 0.0)
                    ? Math.max(1L, Math.round(scaledAtomUnits)) : 0L;
            if (buy) volBuy24h += vol;
            else volSell24h += vol;
            return next;
        } finally {
            lock.unlock();
        }
    }

    /** Direct stock override (e.g., admin set-stock or Plan A demotion stock transfer). */
    public double setStock(double nextStock, long nowMs) {
        lock.lock();
        try {
            if (!Double.isFinite(nextStock)) return stockUnits;
            this.stockUnits = spec.curve().requiresPositiveStockFloor() ? Math.max(1.0, nextStock) : nextStock;
            this.lastUpdatedMs = Math.max(this.lastUpdatedMs, nowMs);
            return this.stockUnits;
        } finally {
            lock.unlock();
        }
    }

    public int maxBuyable(double units, TxChannel channel, long nowMs) {
        lock.lock();
        try {
            if (!Double.isFinite(units) || units <= 0.0) return 0;
            ChannelPolicy cp = ChannelPolicy.resolve(spec.channelPolicies(), channel);
            double step = units * cp.stockImpact();
            return step <= 0.0 ? Integer.MAX_VALUE : spec.curve().maxBuyable(effectiveStockUnlocked(nowMs), step);
        } finally {
            lock.unlock();
        }
    }

    private static PricingCurve.EvalContext withOnline(PricingCurve.EvalContext ctx, double emaPlayers, long nowMs) {
        if (ctx.onlinePlayers() > 0 && ctx.nowMs() == nowMs) return ctx;
        return new PricingCurve.EvalContext(ctx.buyPlayer(), ctx.sellPlayer(), ctx.buyServer(), ctx.sellServer(),
                ctx.onlinePlayers() > 0 ? ctx.onlinePlayers() : emaPlayers, ctx.oneBlockPhase(), nowMs);
    }
}
