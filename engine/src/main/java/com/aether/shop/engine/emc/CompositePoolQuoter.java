package com.aether.shop.engine.emc;

import com.aether.shop.engine.emc.RecipeGraphEngine.Choice;
import com.aether.shop.engine.emc.RecipeGraphEngine.Plan;
import com.aether.shop.engine.pricing.PricingCurve;

import java.util.*;

/**
 * Dynamic min-cost multi-pool quoter for EMC derived products.
 *
 * <p>Security &amp; performance guarantees:
 * <ul>
 *   <li>Zero-boxing primitive array fast path for pure-fixed {@link Plan}s (95%+ of recipes);</li>
 *   <li>Marginal choice selection evaluates against ALREADY-ACCUMULATED pool units (no stale stock on nested choices);</li>
 *   <li>Strict non-negative clamping: SELL clamps to {@code >= 0}, BUY with remainders enforces a positive floor
 *       ({@code >= 5% of gross}) so derived items can NEVER be bought for 0 or subsidize parent recipes;</li>
 *   <li>Unresolvable remainder on SELL strictly aborts ({@code null}), never silently deducts 0;</li>
 *   <li>{@link RecipeGraphEngine.DamageWear} charges proportional wear on BUY and pays strictly 0 on SELL
 *       (immune to Mending/Unbreaking exploits).</li>
 * </ul>
 */
public final class CompositePoolQuoter {
    private static final double REMAINDER_BUY_FLOOR_RATIO = 0.05;

    @FunctionalInterface
    public interface Valuation {
        double amount(String pool, double units, boolean buy);
    }

    public record Quote(String recipe, double major, Map<String, Double> units) {}
    public record BatchLine(String item, double quantity, long minor, Map<String, Double> units) {}

    private record Basis(Map<String, Double> units, double adjustment, double minFloor) {}

    private CompositePoolQuoter() {}

    public static Quote quote(List<Plan> plans, boolean buy, double quantity, Valuation value) {
        if (plans == null || plans.isEmpty() || !Double.isFinite(quantity) || quantity <= 0.0) {
            return null;
        }
        Plan bestFixed = null;
        Basis bestBasis = null;
        String bestRecipe = null;
        double lowest = Double.POSITIVE_INFINITY;

        for (Plan plan : plans) {
            if (buy ? !plan.buy() : !plan.sell()) continue;
            if (plan.isPureFixed()) {
                double total = evaluatePureFixed(plan, buy, quantity, value);
                if (Double.isFinite(total) && total < lowest) {
                    lowest = total;
                    bestFixed = plan;
                    bestBasis = null;
                    bestRecipe = plan.source();
                }
            } else {
                Basis basis = resolve(plan, buy, quantity, value, Map.of());
                if (basis == null) continue;
                double gross = evaluate(basis.units(), buy, value);
                double raw = gross + basis.adjustment();
                double total = buy
                        ? Math.max(basis.minFloor(), raw)
                        : Math.max(0.0, raw);
                if (Double.isFinite(total) && total < lowest) {
                    lowest = total;
                    bestFixed = null;
                    bestBasis = basis;
                    bestRecipe = plan.source();
                }
            }
        }
        if (bestRecipe == null) return null;
        Map<String, Double> units = bestFixed != null ? scaledFixed(bestFixed, quantity) : bestBasis.units();
        return new Quote(bestRecipe, Math.max(0.0, lowest), units);
    }

    /**
     * Quotes a single derived item applying craft buy markup ({@code >= 1.0}, CEIL) or craft sell retention
     * ({@code <= 1.0}, FLOOR) into exact minor currency units.
     */
    public static long quoteMinor(List<Plan> plans, boolean buy, double quantity, int scale,
                                  double craftBuyMarkup, double craftSellRetention, Valuation value) {
        Quote q = quote(plans, buy, quantity, value);
        if (q == null) return 0L;
        double factor = buy ? Math.max(1.0, craftBuyMarkup) : Math.clamp(craftSellRetention, 0.0, 1.0);
        return PricingCurve.roundMinor(q.major() * factor, scale, buy);
    }

    /**
     * Pure-JVM batch quoting over heterogeneous derived/atomic items sharing ONE cumulative {@code virtualShift}
     * stock cursor (zero split/merge batch arbitrage across shared atomic pools).
     */
    public static List<BatchLine> quoteBatch(
            Map<String, List<Plan>> plansByItem,
            List<Map.Entry<String, Double>> items,
            boolean buy,
            int scale,
            double craftBuyMarkup,
            double craftSellRetention,
            Map<String, Double> virtualShift,
            java.util.function.Function<String, Valuation> shiftedValuationFactory
    ) {
        List<BatchLine> out = new ArrayList<>(items.size());
        double factor = buy ? Math.max(1.0, craftBuyMarkup) : Math.clamp(craftSellRetention, 0.0, 1.0);
        Valuation val = (pool, units, isBuy) -> shiftedValuationFactory.apply(pool).amount(pool, units, isBuy);
        for (var entry : items) {
            List<Plan> plans = plansByItem.get(entry.getKey());
            if (plans == null || plans.isEmpty()) continue;
            Quote q = quote(plans, buy, entry.getValue(), val);
            if (q == null) continue;
            boolean isAtom = q.recipe().isEmpty();
            double effectiveFactor = isAtom ? 1.0 : factor;
            long minor = PricingCurve.roundMinor(q.major() * effectiveFactor, scale, buy);
            if (minor <= 0L) continue;
            q.units().forEach((pool, delta) -> virtualShift.merge(pool, buy ? -delta : delta, Double::sum));
            out.add(new BatchLine(entry.getKey(), entry.getValue(), minor, q.units()));
        }
        return out;
    }

    private static double evaluatePureFixed(Plan plan, boolean buy, double quantity, Valuation value) {
        double total = buy ? plan.energy() * quantity : 0.0;
        String[] pools = plan.fixedPools();
        double[] weights = plan.fixedWeights();
        for (int i = 0; i < pools.length; i++) {
            double v = value.amount(pools[i], weights[i] * quantity, buy);
            if (!Double.isFinite(v)) return Double.NaN;
            total += v;
        }
        return Math.max(0.0, total);
    }

    private static Map<String, Double> scaledFixed(Plan plan, double quantity) {
        String[] pools = plan.fixedPools();
        double[] weights = plan.fixedWeights();
        Map<String, Double> units = new TreeMap<>();
        for (int i = 0; i < pools.length; i++) {
            units.put(pools[i], weights[i] * quantity);
        }
        return units;
    }

    private static Basis resolve(Plan plan, boolean buy, double quantity, Valuation value, Map<String, Double> parentUnits) {
        Map<String, Double> units = new TreeMap<>();
        String[] fPools = plan.fixedPools();
        double[] fWeights = plan.fixedWeights();
        for (int i = 0; i < fPools.length; i++) {
            units.put(fPools[i], fWeights[i] * quantity);
        }
        double adjustment = buy ? plan.energy() * quantity : 0.0;

        for (Choice choice : plan.choices()) {
            double amount = quantity * choice.multiplier();
            Basis selected = null;
            double lowest = Double.POSITIVE_INFINITY;
            Map<String, Double> combinedPrior = combine(parentUnits, units);
            for (Plan route : choice.alternatives()) {
                if (buy ? !route.buy() : !route.sell()) continue;
                Basis candidate = resolve(route, buy, amount, value, combinedPrior);
                if (candidate == null) continue;
                double marginal = marginalCost(candidate, combinedPrior, buy, value);
                if (Double.isFinite(marginal) && marginal < lowest) {
                    selected = candidate;
                    lowest = marginal;
                }
            }
            if (selected == null) return null;
            selected.units().forEach((pool, weight) -> units.merge(pool, weight, Double::sum));
            adjustment += selected.adjustment();
        }

        // Durability-wear tools: charge proportional wear on BUY, pay strictly 0 on SELL (anti-Mending/Unbreaking exploit)
        if (buy && !plan.wear().isEmpty()) {
            Map<String, Double> combinedPrior = combine(parentUnits, units);
            for (Choice wear : plan.wear()) {
                double amount = quantity * wear.multiplier();
                Basis selected = null;
                double lowest = Double.POSITIVE_INFINITY;
                for (Plan route : wear.alternatives()) {
                    if (!route.buy()) continue;
                    Basis candidate = resolve(route, true, amount, value, combinedPrior);
                    if (candidate == null) continue;
                    double marginal = marginalCost(candidate, combinedPrior, true, value);
                    if (Double.isFinite(marginal) && marginal < lowest) {
                        selected = candidate;
                        lowest = marginal;
                    }
                }
                if (selected != null) {
                    selected.units().forEach((pool, weight) -> units.merge(pool, weight, Double::sum));
                    adjustment += selected.adjustment();
                }
            }
        }

        double minFloor = 0.0;
        if (!plan.returns().isEmpty()) {
            double inputGross = evaluate(units, buy, value) + adjustment;
            double totalDeduction = 0.0;
            for (Choice remainder : plan.returns()) {
                double amount = quantity * remainder.multiplier();
                double deduction = buy ? Double.POSITIVE_INFINITY : 0.0;
                boolean resolvedAny = false;
                for (Plan route : remainder.alternatives()) {
                    if (!buy && !route.buy()) continue;
                    if (buy && !route.sell()) continue;
                    Basis candidate = resolve(route, !buy, amount, value, Map.of());
                    if (candidate == null) continue;
                    double remGross = evaluate(candidate.units(), !buy, value);
                    double cost = Math.max(0.0, remGross + candidate.adjustment());
                    if (Double.isFinite(cost)) {
                        resolvedAny = true;
                        deduction = buy ? Math.min(deduction, cost) : Math.max(deduction, cost);
                    }
                }
                if (!resolvedAny || !Double.isFinite(deduction)) {
                    // On SELL, an unresolvable remainder MUST abort rather than deducting 0 (closes container exploit!)
                    if (!buy) return null;
                    deduction = 0.0;
                }
                totalDeduction += Math.max(0.0, deduction);
            }
            if (buy) {
                // Prevent $0 free-buy or negative subsidy leaking upward into parent recipes!
                minFloor = inputGross > 0.0 ? Math.max(1e-4, inputGross * REMAINDER_BUY_FLOOR_RATIO) : 0.0;
                double maxAllowedDeduction = Math.max(0.0, inputGross - minFloor);
                adjustment -= Math.min(totalDeduction, maxAllowedDeduction);
            } else {
                // Clamp adjustment so child remainder can never create a negative net contribution
                double clampedDeduction = Math.min(totalDeduction, Math.max(0.0, inputGross));
                adjustment -= clampedDeduction;
            }
        }

        return new Basis(units, adjustment, minFloor);
    }

    private static double marginalCost(Basis candidate, Map<String, Double> prior, boolean buy, Valuation value) {
        double cost = candidate.adjustment();
        for (var leg : candidate.units().entrySet()) {
            double prev = prior.getOrDefault(leg.getKey(), 0.0);
            double delta = value.amount(leg.getKey(), prev + leg.getValue(), buy)
                    - (prev == 0.0 ? 0.0 : value.amount(leg.getKey(), prev, buy));
            if (!Double.isFinite(delta)) return Double.NaN;
            cost += delta;
        }
        return buy ? Math.max(candidate.minFloor(), cost) : Math.max(0.0, cost);
    }

    private static Map<String, Double> combine(Map<String, Double> a, Map<String, Double> b) {
        if (a.isEmpty()) return b;
        if (b.isEmpty()) return a;
        Map<String, Double> out = new TreeMap<>(a);
        b.forEach((k, v) -> out.merge(k, v, Double::sum));
        return out;
    }

    private static double evaluate(Map<String, Double> units, boolean buy, Valuation value) {
        double total = 0.0;
        for (var leg : units.entrySet()) {
            double v = value.amount(leg.getKey(), leg.getValue(), buy);
            if (!Double.isFinite(v)) return Double.NaN;
            total += v;
        }
        return total;
    }
}
