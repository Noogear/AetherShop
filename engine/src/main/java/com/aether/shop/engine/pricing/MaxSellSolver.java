package com.aether.shop.engine.pricing;

import java.util.function.IntPredicate;

/**
 * Exact O(log q) maximum legal sell/buy quantity solver.
 * Tightens analytic bounds first (inventory count, server/player limit, pool cap, contract quota)
 * and then performs side-effect-free binary search for any custom non-linear constraint predicate.
 */
public final class MaxSellSolver {
    private MaxSellSolver() {}

    public static int solveMax(int availableQty, int analyticUpperBound, IntPredicate allowed) {
        int hi = Math.min(Math.max(0, availableQty), Math.max(0, analyticUpperBound));
        if (hi <= 0) return 0;
        if (allowed == null || allowed.test(hi)) {
            return hi;
        }
        int lo = 0;
        while (lo < hi) {
            int mid = lo + ((hi - lo + 1) >>> 1);
            if (allowed.test(mid)) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return lo;
    }

    /** Analytic helper for solving max affordable buy quantity given a buyer's budget in minor units. */
    public static int solveMaxAffordable(int desiredMax, long budgetMinor, java.util.function.IntToLongFunction costForQty) {
        if (desiredMax <= 0 || budgetMinor <= 0L) return 0;
        return solveMax(desiredMax, desiredMax, q -> {
            long c = costForQty.applyAsLong(q);
            return c >= 0L && c <= budgetMinor;
        });
    }
}
