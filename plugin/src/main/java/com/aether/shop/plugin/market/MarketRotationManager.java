package com.aether.shop.plugin.market;

import com.aether.economy.MoneyMath128;
import com.aether.item.ItemSignature;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.storage.ShopTables;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Manages embedded shop rotations (Black Market), Demand Contracts, temporary pool promotions,
 * 24h EMA active-player sampling, and hourly OHLCV candles/sparklines for {@link MarketService}.
 */
final class MarketRotationManager {
    private static final long HOUR_MS = 3_600_000L;

    private final MarketService market;

    MarketRotationManager(MarketService market) {
        this.market = market;
    }

    List<ShopTables.MarketCandleRow> recentCandles(String poolId, int hours) {
        var hist = market.candleHistory().get(poolId);
        if (hist == null || hist.isEmpty()) return List.of();
        long minHour = (System.currentTimeMillis() / HOUR_MS) - Math.max(1, hours);
        return List.copyOf(hist.tailMap(minHour, true).values());
    }

    String renderSparkline(String poolId, int hours) {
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

    void updateCandle(String poolId, long nowMs, long buyMinor, long sellMinor, long buyVol, long sellVol) {
        long bucket = nowMs / HOUR_MS;
        ShopTables.MarketCandleRow next = market.activeCandles().compute(poolId, (_, prev) -> {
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
        var hist = market.candleHistory().computeIfAbsent(poolId, _ -> new ConcurrentSkipListMap<>());
        hist.put(bucket, next);
        long pruneBefore = bucket - 30L;
        hist.headMap(pruneBefore, false).clear();
        market.db().marketCandles.upsertGroupedAsync(next);
    }

    boolean setPoolPromotion(String poolId, double buyDiscountRate, long durationMs, String label) {
        LiquidityPool p = market.poolsMap().get(poolId);
        if (p == null) return false;
        double clamped = Math.clamp(buyDiscountRate, 0.0, 0.80);
        long exp = durationMs > 0L ? System.currentTimeMillis() + durationMs : 0L;
        if (clamped <= 0.0) {
            clearPoolPromotion(poolId);
            return true;
        }
        p.setPromoBuyDiscount(clamped);
        market.activePromotionsMap().put(poolId, new MarketService.ActivePromotion(poolId, clamped, exp, label == null ? "" : label));
        market.bumpEpoch();
        market.worthBuilder().rebuildNow(Set.of(poolId));
        if (market.subscriptionBus() != null) {
            market.subscriptionBus().publish("pool:" + poolId);
            market.subscriptionBus().publish("emc:catalog");
        }
        return true;
    }

    void clearPoolPromotion(String poolId) {
        market.activePromotionsMap().remove(poolId);
        LiquidityPool p = market.poolsMap().get(poolId);
        if (p != null) {
            p.setPromoBuyDiscount(0.0);
            market.bumpEpoch();
            market.worthBuilder().rebuildNow(Set.of(poolId));
            if (market.subscriptionBus() != null) {
                market.subscriptionBus().publish("pool:" + poolId);
                market.subscriptionBus().publish("emc:catalog");
            }
        }
    }

    void ensureRotationsAndContracts(long nowMs) {
        for (var e : List.copyOf(market.activePromotionsMap().entrySet())) {
            if (!e.getValue().isActive(nowMs)) {
                clearPoolPromotion(e.getKey());
            }
        }
        for (ShopDsl.ShopSpec shop : market.catalog().shops().values()) {
            for (ShopDsl.RotationSpec rot : shop.rotations().values()) {
                String fullId = shop.shopId() + ":" + rot.rotationId();
                MarketService.ActiveRotation cur = market.activeRotationsMap().get(fullId);
                if (cur == null || cur.nextResetMs() <= nowMs) {
                    List<String> picked = pickWeightedNoReplacement(rot.entries(), rot.pickCount());
                    long nextReset = rot.schedule().nextResetAfter(nowMs);
                    MarketService.ActiveRotation next = new MarketService.ActiveRotation(fullId, nextReset, picked);
                    market.activeRotationsMap().put(fullId, next);
                    market.db().rotations.upsertGroupedAsync(new ShopTables.RotationRow(fullId, nextReset, String.join(",", picked)));
                    if (market.subscriptionBus() != null) market.subscriptionBus().publish("shop:" + shop.shopId());
                }
            }
        }
        rollDemandContractsIfNeeded(nowMs);
    }

    private void rollDemandContractsIfNeeded(long nowMs) {
        ShopDsl.ContractsSpec cSpec = market.catalog().contracts();
        if (cSpec == null || cSpec.candidates().isEmpty()) return;
        boolean needsRoll = market.activeContractsMap().isEmpty()
                || market.activeContractsMap().values().stream().allMatch(c -> c.expiresAtMs() <= nowMs);
        if (!needsRoll) return;

        market.activeContractsMap().clear();
        long expiresAt = cSpec.schedule().nextResetAfter(nowMs);
        List<ShopDsl.ContractCandidateSpec> poolList = new ArrayList<>(cSpec.candidates());
        int count = Math.min(cSpec.activeCount(), poolList.size());
        for (int i = 0; i < count && !poolList.isEmpty(); i++) {
            double totalW = 0.0;
            double[] weights = new double[poolList.size()];
            for (int j = 0; j < poolList.size(); j++) {
                ShopDsl.ContractCandidateSpec cand = poolList.get(j);
                LiquidityPool lp = market.pool(cand.poolId());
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
            MarketService.ActiveContract ac = new MarketService.ActiveContract(
                    cid, c.poolId(), c.item().signature().canonicalKey(),
                    bonusPpm, c.serverQuota(), 0L, c.playerQuota(),
                    c.extraCurrency(), c.extraPerUnit(), expiresAt
            );
            market.activeContractsMap().put(cid, ac);
            market.db().contracts.upsertGroupedAsync(new ShopTables.ContractRow(
                    cid, ac.poolId(), ac.itemKey(), ac.bonusPpm(), ac.quotaTotal(), 0L,
                    ac.playerQuota(), ac.extraCurrency(), ac.extraPerUnit(), ac.expiresAtMs()
            ));
        }
        market.bumpEpoch();
        market.rebuildWorthSnapshot();
    }

    @Nullable MarketService.ActiveContract findActiveContract(ItemStack stack, long nowMs) {
        if (stack == null || stack.getType().isAir() || market.activeContractsMap().isEmpty()) return null;
        String key = ItemSignature.of(stack, ItemSignature.MatchPolicy.CUSTOM_ID).canonicalKey();
        for (MarketService.ActiveContract c : market.activeContractsMap().values()) {
            if (c.expiresAtMs() > nowMs && c.remainingQuota() > 0L && c.itemKey().equals(key)) {
                return c;
            }
        }
        return null;
    }

    void recordContractFill(String liquidityPoolId, UUID actorUuid, int quantity, long nowMs) {
        for (MarketService.ActiveContract c : market.activeContractsMap().values()) {
            if (c.expiresAtMs() > nowMs && c.poolId().equals(liquidityPoolId) && c.remainingQuota() > 0L) {
                long take = Math.min(c.remainingQuota(), quantity);
                MarketService.ActiveContract updated = new MarketService.ActiveContract(
                        c.contractId(), c.poolId(), c.itemKey(), c.bonusPpm(),
                        c.quotaTotal(), c.quotaFilled() + take, c.playerQuota(),
                        c.extraCurrency(), c.extraPerUnit(), c.expiresAtMs()
                );
                market.activeContractsMap().put(c.contractId(), updated);
                market.db().contracts.upsertGroupedAsync(new ShopTables.ContractRow(
                        updated.contractId(), updated.poolId(), updated.itemKey(), updated.bonusPpm(),
                        updated.quotaTotal(), updated.quotaFilled(), updated.playerQuota(),
                        updated.extraCurrency(), updated.extraPerUnit(), updated.expiresAtMs()
                ));
                market.incrementLimit(actorUuid.toString(), "contract:" + c.contractId(), 0L, take, c.expiresAtMs(), nowMs);
                break;
            }
        }
    }

    void sampleActivePlayers(int onlineUniquePlayers, long nowMs) {
        for (LiquidityPool pool : market.poolsMap().values()) {
            pool.recordActivePlayers(onlineUniquePlayers, nowMs);
            market.markPoolDirty(pool);
        }
        market.bumpEpoch();
        market.rebuildWorthSnapshot();
    }

    static List<String> pickWeightedNoReplacement(List<ShopDsl.RotationEntry> entries, int pickCount) {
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
}
