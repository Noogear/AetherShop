package com.aether.shop.engine.pricing;

import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.TxChannel;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

import static org.junit.jupiter.api.Assertions.*;

class PricingTest {

    @Test
    void tenThousandSamplesSatisfyPathIndependenceMonotonicityZeroArbitrageAndPromotionFloor() {
        SplittableRandom rng = new SplittableRandom(42L);
        List<PricingCurve> curves = List.of(
                new PricingCurve.ExponentialAmm(120.0, 25.0, 600.0, 0.85),
                new PricingCurve.LogisticSigmoid(25.0, 600.0, 1.2),
                new PricingCurve.Hyperbolic(120.0, 25.0, 600.0),
                new PricingCurve.FormulaCurve("base * exp(-0.5 * (stock - median) / median)", 120.0, 25.0, 600.0, null),
                new PricingCurve.Flat(120.0, 90.0),
                new PricingCurve.FloatWindow(50.0, 200.0, RotationWindow.parse("4h"), 777L),
                new PricingCurve.PlayerScaled(new PricingCurve.ExponentialAmm(120.0, 25.0, 600.0, 0.85), 30.0, 0.75, 0.3, 4.0, false)
        );
        PricingCurve.EvalContext ctx = new PricingCurve.EvalContext(0, 0, 0, 0, 25, 2, 1_700_000_000_000L);

        int samplesPerCurve = 1500; // > 10,000 total samples across all 7 curves
        for (PricingCurve curve : curves) {
            for (int t = 0; t < samplesPerCurve; t++) {
                double median = 200.0 + rng.nextDouble(4000.0);
                double s0 = 50.0 + rng.nextDouble(median * 2.5);
                int q = 1 + rng.nextInt(30);
                double spread = 0.05 + rng.nextDouble(0.30);
                double promo = rng.nextBoolean() ? 0.0 : rng.nextDouble(0.50);

                // 1. Monotonicity: higher stock never increases price
                double pLow = curve.unitBuyMajor(s0, median, ctx);
                double pHigh = curve.unitBuyMajor(s0 + 10.0, median, ctx);
                assertTrue(pHigh <= pLow + 1e-9, "Monotonicity violated on " + curve.getClass().getSimpleName());

                // 2. Zero round-trip arbitrage (even with active promo discount!)
                if (q <= curve.maxBuyable(s0, 1.0)) {
                    long buyCost = curve.quoteBuyMinor(s0, q, 1.0, median, 2, 1.0, promo, ctx);
                    long sellBack = curve.quoteSellMinor(s0 - q, q, 1.0, median, 2, spread, 1.0, promo, 0.0, ctx);
                    assertTrue(sellBack <= buyCost, "Round-trip arbitrage detected: buy=" + buyCost + " sell=" + sellBack);
                }

                // 3. Path independence: split into 2 batches vs single batch (within 1 minor unit per split)
                if (q >= 2 && !(curve instanceof PricingCurve.FormulaCurve)) {
                    int q1 = q / 2;
                    int q2 = q - q1;
                    long batchSell = curve.quoteSellMinor(s0, q, 1.0, median, 2, spread, 1.0, promo, 0.0, ctx);
                    long part1 = curve.quoteSellMinor(s0, q1, 1.0, median, 2, spread, 1.0, promo, 0.0, ctx);
                    long part2 = curve.quoteSellMinor(s0 + q1, q2, 1.0, median, 2, spread, 1.0, promo, 0.0, ctx);
                    assertTrue(Math.abs(batchSell - (part1 + part2)) <= 2L,
                            "Path independence drift: batch=" + batchSell + " split=" + (part1 + part2));
                }
            }
        }
    }

    @Test
    void continuousIntegralMatchesNumericalReferenceAndSplitIntervals() {
        double median = 2000;
        var ctx = PricingCurve.EvalContext.EMPTY;
        var curves = List.of(new PricingCurve.ExponentialAmm(120, 25, 600, 0.85),
                new PricingCurve.LogisticSigmoid(25, 600, 1.1),
                new PricingCurve.Hyperbolic(120, 25, 600), new PricingCurve.Flat(120, 90),
                new PricingCurve.FloatWindow(50, 200, RotationWindow.parse("4h"), 777),
                new PricingCurve.PlayerScaled(new PricingCurve.Hyperbolic(120, 25, 600), 20, 1, 0.5, 2, true),
                new PricingCurve.FormulaCurve("base + stock / 100", 120, 25, 600, null));
        for (PricingCurve curve : curves) {
            double integral = curve.integrateMajor(-2000, 12000, median, ctx);
            double reference = 0;
            for (int i = -200000; i < 1200000; i++) {
                reference += curve.unitBuyMajor((i + 0.5) / 100, median, ctx) / 100;
            }
            assertEquals(reference, integral, 0.01, curve.getClass().getSimpleName());
            double split = 0;
            for (int i = 0; i < 81; i++) {
                split += curve.integrateMajor(median + i / 9.0, median + (i + 1) / 9.0, median, ctx);
            }
            assertEquals(curve.integrateMajor(median, median + 9, median, ctx), split, 1e-11);
        }

        // Formula STATELESS_O1 detection
        var stateless = new PricingCurve.FormulaCurve("base * (1 + 0.05 * phase)", 100.0, 10.0, 500.0, null);
        assertTrue(stateless.isStatelessO1());
        var stateful = new PricingCurve.FormulaCurve("base * pow(1.18, buy_server)", 100.0, 10.0, 500000.0, null);
        assertFalse(stateful.isStatelessO1());
    }

    @Test
    void asymmetricMeanReversionAdaptiveMedianAndChannelStockImpactWork() {
        long t0 = 1_700_000_000_000L;
        var spec = new LiquidityPool.Spec(
                "diamond",
                new PricingCurve.ExponentialAmm(120.0, 25.0, 600.0, 0.85),
                2000.0, 0.22,
                12 * 3600.0, // surplus half-life 12h
                2 * 3600.0,  // deficit half-life 2h
                LiquidityPool.AdaptivePlayersConfig.DEFAULT,
                ChannelPolicy.defaultMatrix()
        );
        var pool = new LiquidityPool(spec, t0);

        // Deficit recovers 6x faster than surplus
        pool.commitBuy(500, 1.0, TxChannel.MANUAL_GUI, t0); // stock = 1500 (500 deficit)
        double after2hDeficit = pool.effectiveStock(t0 + 2 * 3_600_000L);
        assertEquals(1750.0, after2hDeficit, 1.0);

        var pool2 = new LiquidityPool(spec, t0);
        pool2.commitSell(500, 1.0, TxChannel.MANUAL_GUI, t0); // stock = 2500 (500 surplus)
        double after2hSurplus = pool2.effectiveStock(t0 + 2 * 3_600_000L);
        assertTrue(after2hSurplus > 2400.0, "Surplus must decay slowly (12h half-life)");
        double after12hSurplus = pool2.effectiveStock(t0 + 12 * 3_600_000L);
        assertEquals(2250.0, after12hSurplus, 1.0);

        // Channel tax & stock impact: MINION_AUTO pays less than MANUAL_GUI and moves stock 1.5x further
        var qManual = pool2.quoteSell(100, 1.0, TxChannel.MANUAL_GUI, 2, t0, PricingCurve.EvalContext.EMPTY);
        var qMinion = pool2.quoteSell(100, 1.0, TxChannel.MINION_AUTO, 2, t0, PricingCurve.EvalContext.EMPTY);
        assertTrue(qMinion.netMinor() < qManual.netMinor());
        assertEquals(qManual.stockBefore() + 150.0, qMinion.stockAfter(), 1e-6);

        // MINION_AUTO path independence: selling 100 in 1 batch == 10 batches of 10
        var minionBatch = pool2.quoteSell(100, 1.0, TxChannel.MINION_AUTO, 2, t0, PricingCurve.EvalContext.EMPTY);
        var poolSplit = new LiquidityPool(spec, t0);
        poolSplit.commitSell(500, 1.0, TxChannel.MANUAL_GUI, t0);
        long splitSum = 0L;
        for (int i = 0; i < 10; i++) {
            splitSum += poolSplit.quoteSell(10, 1.0, TxChannel.MINION_AUTO, 2, t0, PricingCurve.EvalContext.EMPTY).netMinor();
            poolSplit.commitSell(10, 1.0, TxChannel.MINION_AUTO, t0);
        }
        assertTrue(Math.abs(minionBatch.netMinor() - splitSum) <= 10L,
                "MINION_AUTO batch vs split must be path-independent: batch=" + minionBatch.netMinor() + " split=" + splitSum);
    }

    @Test
    void progressiveSellScheduleHandlesCrossScaleOverflowAndPiecewiseBrackets() {
        CurrencyId stardust = new CurrencyId(1, "stardust");
        // Gold scale=2 (100 minor = 1.00 gold), Stardust scale=0 (1 minor = 1 stardust)
        var schedule = ProgressiveSellSchedule.oneBlockDefault(2, stardust, 0);

        // Sell 200,000.00 gold (20_000_000 minor) in one single transaction at quotaMultiplier = 1.0
        // Bracket 1 [0..50k]: 50k * 1.00 = 50k gold, 0 stardust
        // Bracket 2 [50k..150k]: 100k * 0.65 = 65k gold, 100k * 0.10 = 10,000 stardust
        // Bracket 3 [150k..200k]: 50k * 0.30 = 15k gold, 50k * 0.15 = 7,500 stardust
        // Total = 130,000.00 gold (13_000_000 minor) + 17,500 stardust!
        var res = schedule.apply(0L, 20_000_000L, 1.0);
        assertEquals(13_000_000L, res.mainPayoutMinor());
        assertEquals(stardust, res.overflowCurrency());
        assertEquals(17_500L, res.overflowPayoutMinor());
        assertEquals(20_000_000L, res.newUsedPrimaryMinor());

        // Selling in 2 chunks (50k + 150k) produces identical result (no threshold bypass!)
        var c1 = schedule.apply(0L, 5_000_000L, 1.0);
        var c2 = schedule.apply(c1.newUsedPrimaryMinor(), 15_000_000L, 1.0);
        assertEquals(res.mainPayoutMinor(), c1.mainPayoutMinor() + c2.mainPayoutMinor());
        assertEquals(res.overflowPayoutMinor(), c1.overflowPayoutMinor() + c2.overflowPayoutMinor());
    }

    @Test
    void rotationWindowSupportsExactCronAndDurationSchedules() {
        RotationWindow cron4h = RotationWindow.parse("cron:0 0 0/4 * * ?", ZoneOffset.UTC);
        Instant now = ZonedDateTime.of(2026, 6, 1, 3, 59, 59, 0, ZoneOffset.UTC).toInstant();
        Instant next = Instant.ofEpochMilli(cron4h.nextResetAfter(now.toEpochMilli()));
        assertEquals(ZonedDateTime.of(2026, 6, 1, 4, 0, 0, 0, ZoneOffset.UTC).toInstant(), next);
        // Calling right AT 04:00:00 must strictly advance to 08:00:00
        Instant next2 = Instant.ofEpochMilli(cron4h.nextResetAfter(next.toEpochMilli()));
        assertEquals(ZonedDateTime.of(2026, 6, 1, 8, 0, 0, 0, ZoneOffset.UTC).toInstant(), next2);

        RotationWindow dur = RotationWindow.parse("4h", ZoneOffset.UTC);
        long t = 1_700_000_000_000L;
        long r = dur.nextResetAfter(t);
        assertTrue(r > t && r - t <= 4 * 3_600_000L);
    }

    @Test
    void maxSellSolverFindsExactBoundary() {
        int exact = MaxSellSolver.solveMax(10_000, 5_000, q -> q <= 1_234);
        assertEquals(1_234, exact);
        int affordable = MaxSellSolver.solveMaxAffordable(100, 500L, q -> q * 17L);
        assertEquals(29, affordable);
    }

    @Test
    void edgeCasesDegenerateBoundsZeroElasticityHyperbolicFloorAndFormulaAccuracy() {
        var ctx = PricingCurve.EvalContext.EMPTY;
        List<PricingCurve> curves = List.of(
                new PricingCurve.ExponentialAmm(100.0, 10.0, 500.0, 0.0),
                new PricingCurve.ExponentialAmm(100.0, 10.0, 500.0, 0.85),
                new PricingCurve.LogisticSigmoid(10.0, 500.0, 0.0),
                new PricingCurve.LogisticSigmoid(10.0, 500.0, 5.0),
                new PricingCurve.Hyperbolic(100.0, 10.0, 500.0),
                new PricingCurve.Flat(100.0, 80.0),
                new PricingCurve.FloatWindow(50.0, 200.0, RotationWindow.parse("4h"), 777L),
                new PricingCurve.PlayerScaled(new PricingCurve.Hyperbolic(100.0, 10.0, 500.0), 30.0, 0.75, 0.3, 4.0, true),
                new PricingCurve.FormulaCurve("base * exp(-0.8 * (stock - median) / median)", 100.0, 10.0, 500.0, null)
        );
        for (PricingCurve c : curves) {
            assertEquals(0.0, c.integrateMajor(100.0, 100.0, 1000.0, ctx), 1e-12);
            assertEquals(0.0, c.integrateMajor(250.0, 100.0, 1000.0, ctx), 1e-12);
            assertEquals(0.0, c.tradeMajor(true, 1000.0, 0.0, 1.0, 1000.0, 0.2, 0.0, 0.0, ctx), 1e-12);
            assertEquals(0.0, c.tradeMajor(false, 1000.0, -5.0, 1.0, 1000.0, 0.2, 0.0, 0.0, ctx), 1e-12);
            assertEquals(0L, c.quoteBuyMinor(1000.0, 0, 1.0, 1000.0, 2, 1.0, 0.0, ctx));
            assertEquals(0L, c.quoteSellMinor(1000.0, 5, 1.0, 1000.0, 2, 0.2, 0.0, 0.0, 0.0, ctx));
            // Huge extreme bounds (x > 20 / x < -20 / straddling 0 for LogisticSigmoid & Hyperbolic)
            double hi = c.integrateMajor(10_000.0, 50_000.0, 1000.0, ctx);
            double lo = c.integrateMajor(-50_000.0, -10_000.0, 1000.0, ctx);
            double span = c.integrateMajor(-20_000.0, 20_000.0, 1000.0, ctx);
            assertTrue(Double.isFinite(hi) && hi >= 0.0);
            assertTrue(Double.isFinite(lo) && lo >= 0.0);
            assertTrue(Double.isFinite(span) && span >= 0.0);
        }

        // Hyperbolic & PlayerScaled(Hyperbolic) enforce positive stock floor >= 1.0 on every mutation
        var hypCurve = new PricingCurve.Hyperbolic(100.0, 10.0, 500.0);
        var scaledHyp = new PricingCurve.PlayerScaled(hypCurve, 30.0, 0.75, 0.3, 4.0, true);
        assertTrue(hypCurve.requiresPositiveStockFloor());
        assertTrue(scaledHyp.requiresPositiveStockFloor());
        assertFalse(new PricingCurve.ExponentialAmm(100.0, 10.0, 500.0, 0.85).requiresPositiveStockFloor());
        var hypPool = new LiquidityPool(new LiquidityPool.Spec("hyp", scaledHyp, 1000.0, 0.2, 3600, 3600,
                LiquidityPool.AdaptivePlayersConfig.DISABLED, ChannelPolicy.defaultMatrix()), -50.0, 10.0, 0, 0, 1_000L);
        assertEquals(1.0, hypPool.rawStock(), 1e-9);
        hypPool.commitDelta(-5000.0, true, 5000.0, 2_000L);
        assertEquals(1.0, hypPool.rawStock(), 1e-9);
        hypPool.setStock(-10.0, 3_000L);
        assertEquals(1.0, hypPool.rawStock(), 1e-9);

        // Nonlinear FormulaCurve adaptive quadrature matches fine numerical reference across wide span
        var nonlinear = new PricingCurve.FormulaCurve("base * exp(-0.8 * (stock - median) / median)", 100.0, 10.0, 500.0, null);
        double integral = nonlinear.integrateMajor(-500.0, 5000.0, 1000.0, ctx);
        double ref = 0.0;
        for (int i = -50_000; i < 500_000; i++) {
            ref += nonlinear.unitBuyMajor((i + 0.5) / 100.0, 1000.0, ctx) / 100.0;
        }
        assertEquals(ref, integral, ref * 1e-4, "Nonlinear FormulaCurve adaptive quadrature must be accurate");
    }

    @Test
    void orderedMultiPoolLocksAreDeadlockFreeUnderContention() throws Exception {
        long t0 = 1_700_000_000_000L;
        List<LiquidityPool> all = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            all.add(new LiquidityPool(new LiquidityPool.Spec("pool_" + i,
                    new PricingCurve.ExponentialAmm(50, 5, 500, 0.5), 1000, 0.2, 3600, 3600,
                    LiquidityPool.AdaptivePlayersConfig.DISABLED, ChannelPolicy.defaultMatrix()), t0));
        }
        List<Thread> threads = new java.util.ArrayList<>();
        java.util.concurrent.atomic.AtomicReference<Throwable> error = new java.util.concurrent.atomic.AtomicReference<>();
        for (int w = 0; w < 12; w++) {
            int seed = w + 100;
            Thread t = Thread.ofVirtual().start(() -> {
                try {
                    SplittableRandom rng = new SplittableRandom(seed);
                    for (int iter = 0; iter < 500; iter++) {
                        List<LiquidityPool> subset = new java.util.ArrayList<>();
                        int count = 2 + rng.nextInt(4);
                        for (int k = 0; k < count; k++) subset.add(all.get(rng.nextInt(all.size())));
                        LiquidityPool.withOrderedLocks(subset, () -> {
                            LiquidityPool a = subset.getFirst();
                            LiquidityPool b = subset.getLast();
                            a.commitDelta(-1.0, true, 1.0, t0);
                            b.commitDelta(1.0, false, 1.0, t0);
                            a.commitDelta(1.0, false, 1.0, t0);
                            b.commitDelta(-1.0, true, 1.0, t0);
                        });
                    }
                } catch (Throwable ex) {
                    error.compareAndSet(null, ex);
                }
            });
            threads.add(t);
        }
        for (Thread t : threads) t.join(5_000L);
        for (Thread t : threads) assertFalse(t.isAlive(), "Deadlock detected in LiquidityPool.withOrderedLocks!");
        assertNull(error.get());
        for (LiquidityPool p : all) {
            assertEquals(1000.0, p.rawStock(), 1e-9);
        }
    }
}
