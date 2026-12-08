package com.aether.shop.engine.pricing;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.TxChannel;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.SplittableRandom;

/**
 * Pure-JVM offline Monte Carlo OneBlock economy simulator.
 *
 * <p>Simulates multi-day player archetypes (casual / grinder / automated minion &amp; sell-chest whale)
 * sharing unified per-player progressive decay trackers across ALL pools, plus channel taxes,
 * asymmetric OU mean reversion, demand contracts, P2P circulation, and rotating black-market sinks.
 */
public final class EconomySimulator {

    public record SimPoolConfig(
            LiquidityPool.Spec spec,
            double dailyManualItemsPerPlayer,
            double dailySellChestItemsPerWhale,
            double dailyMinionItemsPerWhale,
            double dailyBuyItemsPerPlayer
    ) {}

    public record SimConfig(
            int days,
            int totalPlayers,
            double grinderShare,
            double whaleShare,
            int primaryScale,
            ProgressiveSellSchedule progressiveSchedule,
            double blackMarketSinkRatioPerDay,
            double p2pTaxRate,
            double p2pVolumeShare,
            long seed,
            List<SimPoolConfig> pools
    ) {
        public SimConfig {
            if (days <= 0 || totalPlayers <= 0) throw new IllegalArgumentException("days and totalPlayers must be > 0");
            pools = List.copyOf(Objects.requireNonNull(pools, "pools"));
        }
    }

    public record PoolPriceQuantiles(
            String poolId,
            long initialUnitSellMinor,
            long p10UnitSellMinor,
            long p50UnitSellMinor,
            long p90UnitSellMinor,
            long finalUnitSellMinor
    ) {}

    public record SimulationReport(
            int days,
            int totalPlayers,
            BigInteger totalFaucetMinor,
            BigInteger totalSinkMinor,
            double faucetSinkRatio,
            double avgDailyNetMintMajor,
            Map<String, PoolPriceQuantiles> poolQuantiles,
            List<String> warnings
    ) {}

    private EconomySimulator() {}

    public static SimulationReport simulate(SimConfig cfg) {
        SplittableRandom rng = new SplittableRandom(cfg.seed());
        long startMs = 1_700_000_000_000L;
        int stepsPerDay = 24;
        long stepMs = 3_600_000L;
        double scalePow = MoneyMath128.pow10(cfg.primaryScale());

        List<LiquidityPool> livePools = new ArrayList<>(cfg.pools().size());
        Map<String, long[]> priceHistory = new LinkedHashMap<>();
        long[] initialPrices = new long[cfg.pools().size()];
        for (int i = 0; i < cfg.pools().size(); i++) {
            LiquidityPool pool = new LiquidityPool(cfg.pools().get(i).spec(), startMs);
            pool.recordActivePlayers(cfg.totalPlayers(), startMs);
            livePools.add(pool);
            initialPrices[i] = pool.unitSellMinor(1.0, cfg.primaryScale(), startMs);
            priceHistory.put(pool.id(), new long[cfg.days() * stepsPerDay]);
        }

        int whales = Math.max(1, (int) Math.round(cfg.totalPlayers() * cfg.whaleShare()));
        int grinders = Math.max(1, (int) Math.round(cfg.totalPlayers() * cfg.grinderShare()));
        int casuals = Math.max(0, cfg.totalPlayers() - whales - grinders);

        // Unified per-player state across ALL pools (fixes per-pool tracker exploit)
        long[] playerBalances = new long[cfg.totalPlayers()];
        long[] playerDailyUsed = new long[cfg.totalPlayers()];
        double[] playerQuotaMult = new double[cfg.totalPlayers()];
        for (int p = 0; p < cfg.totalPlayers(); p++) {
            playerQuotaMult[p] = p < whales ? 1.6 : (p < whales + grinders ? 1.3 : 1.0);
        }

        BigInteger totalFaucet = BigInteger.ZERO;
        BigInteger totalSink = BigInteger.ZERO;

        int tick = 0;
        for (int day = 0; day < cfg.days(); day++) {
            Arrays.fill(playerDailyUsed, 0L);

            for (int hour = 0; hour < stepsPerDay; hour++) {
                long nowMs = startMs + (day * (long) stepsPerDay + hour) * stepMs;
                int activeNow = Math.max(1, (int) Math.round(cfg.totalPlayers() * (0.45 + 0.55 * rng.nextDouble())));

                for (int pi = 0; pi < livePools.size(); pi++) {
                    LiquidityPool pool = livePools.get(pi);
                    SimPoolConfig pCfg = cfg.pools().get(pi);
                    pool.recordActivePlayers(activeNow, nowMs);

                    // Players sell into server pool (manual, sell chest, minion) & buy from server pool
                    for (int p = 0; p < cfg.totalPlayers(); p++) {
                        boolean isWhale = p < whales;
                        boolean isGrinder = !isWhale && p < whales + grinders;
                        double activityMult = isWhale ? 2.2 : (isGrinder ? 1.4 : 0.6);

                        // Manual sell (reduced by P2P circulation diversion)
                        double p2pDivert = Math.clamp(cfg.p2pVolumeShare(), 0.0, 0.85);
                        int manualQty = poissonLike(rng, pCfg.dailyManualItemsPerPlayer() * activityMult * (1.0 - p2pDivert) / stepsPerDay);
                        if (manualQty > 0) {
                            var quote = pool.quoteSell(manualQty, 1.0, TxChannel.MANUAL_GUI, cfg.primaryScale(), nowMs, PricingCurve.EvalContext.EMPTY);
                            pool.commitSell(manualQty, 1.0, TxChannel.MANUAL_GUI, nowMs);
                            var split = cfg.progressiveSchedule().apply(playerDailyUsed[p], quote.netMinor(), playerQuotaMult[p]);
                            playerDailyUsed[p] = split.newUsedPrimaryMinor();
                            playerBalances[p] = addClamped(playerBalances[p], split.mainPayoutMinor());
                            totalFaucet = totalFaucet.add(BigInteger.valueOf(split.mainPayoutMinor()));
                        }

                        // Automated whale machines (SELL_CHEST & MINION_AUTO)
                        if (isWhale) {
                            int chestQty = poissonLike(rng, pCfg.dailySellChestItemsPerWhale() * (1.0 - p2pDivert) / stepsPerDay);
                            if (chestQty > 0) {
                                var q = pool.quoteSell(chestQty, 1.0, TxChannel.SELL_CHEST, cfg.primaryScale(), nowMs, PricingCurve.EvalContext.EMPTY);
                                pool.commitSell(chestQty, 1.0, TxChannel.SELL_CHEST, nowMs);
                                var split = cfg.progressiveSchedule().apply(playerDailyUsed[p], q.netMinor(), playerQuotaMult[p]);
                                playerDailyUsed[p] = split.newUsedPrimaryMinor();
                                playerBalances[p] = addClamped(playerBalances[p], split.mainPayoutMinor());
                                totalFaucet = totalFaucet.add(BigInteger.valueOf(split.mainPayoutMinor()));
                            }
                            int minionQty = poissonLike(rng, pCfg.dailyMinionItemsPerWhale() * (1.0 - p2pDivert) / stepsPerDay);
                            if (minionQty > 0) {
                                var q = pool.quoteSell(minionQty, 1.0, TxChannel.MINION_AUTO, cfg.primaryScale(), nowMs, PricingCurve.EvalContext.EMPTY);
                                pool.commitSell(minionQty, 1.0, TxChannel.MINION_AUTO, nowMs);
                                var split = cfg.progressiveSchedule().apply(playerDailyUsed[p], q.netMinor(), playerQuotaMult[p]);
                                playerDailyUsed[p] = split.newUsedPrimaryMinor();
                                playerBalances[p] = addClamped(playerBalances[p], split.mainPayoutMinor());
                                totalFaucet = totalFaucet.add(BigInteger.valueOf(split.mainPayoutMinor()));
                            }
                        }

                        // Server shop purchases (currency sink)
                        int buyQty = poissonLike(rng, pCfg.dailyBuyItemsPerPlayer() * activityMult / stepsPerDay);
                        if (buyQty > 0 && playerBalances[p] > 0L) {
                            int allowedBuy = Math.min(buyQty, pool.maxBuyable(1.0, TxChannel.MANUAL_GUI, nowMs));
                            if (allowedBuy > 0) {
                                var bq = pool.quoteBuy(allowedBuy, 1.0, TxChannel.MANUAL_GUI, cfg.primaryScale(), nowMs, PricingCurve.EvalContext.EMPTY);
                                if (bq.netMinor() > 0L && bq.netMinor() <= playerBalances[p]) {
                                    pool.commitBuy(allowedBuy, 1.0, TxChannel.MANUAL_GUI, nowMs);
                                    playerBalances[p] -= bq.netMinor();
                                    totalSink = totalSink.add(BigInteger.valueOf(bq.netMinor()));
                                }
                            }
                        }
                    }

                    priceHistory.get(pool.id())[tick] = pool.unitSellMinor(1.0, cfg.primaryScale(), nowMs);
                }
                tick++;
            }

            // End-of-day rotating Black Market + P2P marketplace tax sinks
            double sinkRatio = Math.clamp(cfg.blackMarketSinkRatioPerDay(), 0.0, 0.90);
            for (int p = 0; p < cfg.totalPlayers(); p++) {
                long bal = playerBalances[p];
                if (bal <= 0L) continue;
                long bmSpend = Math.round(bal * sinkRatio * (0.7 + 0.6 * rng.nextDouble()));
                long p2pTax = Math.round(bal * Math.clamp(cfg.p2pVolumeShare() * cfg.p2pTaxRate(), 0.0, 0.25));
                long totalOut = Math.min(bal, bmSpend + p2pTax);
                playerBalances[p] -= totalOut;
                totalSink = totalSink.add(BigInteger.valueOf(totalOut));
            }
        }

        Map<String, PoolPriceQuantiles> quantiles = new LinkedHashMap<>();
        List<String> warnings = new ArrayList<>();
        for (int i = 0; i < livePools.size(); i++) {
            String id = livePools.get(i).id();
            long[] series = priceHistory.get(id);
            long finalPrice = series[series.length - 1];
            long[] sorted = series.clone();
            Arrays.sort(sorted);
            long p10 = sorted[(int) (sorted.length * 0.10)];
            long p50 = sorted[(int) (sorted.length * 0.50)];
            long p90 = sorted[(int) (sorted.length * 0.90)];
            quantiles.put(id, new PoolPriceQuantiles(id, initialPrices[i], p10, p50, p90, finalPrice));
            if (initialPrices[i] > 0L && p50 < initialPrices[i] * 0.30) {
                warnings.add("Pool '" + id + "' median price collapsed >70% (consider increasing median or lowering surplus half-life)");
            }
        }

        double ratio = totalSink.signum() == 0
                ? (totalFaucet.signum() == 0 ? 1.0 : Double.POSITIVE_INFINITY)
                : totalFaucet.doubleValue() / totalSink.doubleValue();
        double dailyNetMint = (totalFaucet.subtract(totalSink).doubleValue() / scalePow) / cfg.days();

        if (ratio > 1.35) {
            warnings.add(String.format("High inflation risk: Faucet/Sink=%.2f (>1.35). Strengthen Black Market sinks or progressive decay.", ratio));
        } else if (ratio < 0.70) {
            warnings.add(String.format("Deflation risk: Faucet/Sink=%.2f (<0.70). Reduce sinks or increase base prices/contracts.", ratio));
        }

        return new SimulationReport(cfg.days(), cfg.totalPlayers(), totalFaucet, totalSink, ratio, dailyNetMint, quantiles, List.copyOf(warnings));
    }

    private static int poissonLike(SplittableRandom rng, double mean) {
        if (mean <= 0.0) return 0;
        if (mean < 20.0) {
            double L = Math.exp(-mean);
            int k = 0;
            double p = 1.0;
            do {
                k++;
                p *= rng.nextDouble();
            } while (p > L);
            return k - 1;
        }
        double std = Math.sqrt(mean);
        double sample = mean + rng.nextGaussian() * std;
        return Math.max(0, (int) Math.round(sample));
    }

    private static long addClamped(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
