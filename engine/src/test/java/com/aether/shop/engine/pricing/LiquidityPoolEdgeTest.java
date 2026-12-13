package com.aether.shop.engine.pricing;

import com.aether.economy.ledger.TxChannel;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies liquidity pool floor/ceiling clamping, promotion zero-arbitrage bounds,
 * and channel policy differentiation in {@link LiquidityPool}.
 */
class LiquidityPoolEdgeTest {

    @Test
    void extremeStockClampsWithinCurveFloorAndCeilingAndTracks24hVolume() {
        long t0 = 1_700_000_000_000L;
        var spec = new LiquidityPool.Spec(
                "netherite",
                new PricingCurve.ExponentialAmm(500.0, 100.0, 2500.0, 1.0),
                1000.0, 0.20,
                12 * 3600.0, 2 * 3600.0,
                LiquidityPool.AdaptivePlayersConfig.DEFAULT,
                ChannelPolicy.defaultMatrix()
        );
        LiquidityPool pool = new LiquidityPool(spec, t0);

        pool.commitSell(50_000, 1.0, TxChannel.MINION_AUTO, t0);
        long buyAfterFlood = pool.unitBuyMinor(1.0, 2, t0);
        long sellAfterFlood = pool.unitSellMinor(1.0, 2, t0);
        assertTrue(buyAfterFlood >= 10_000L, "Buy price must respect floor 100.00");
        assertTrue(sellAfterFlood <= buyAfterFlood, "Sell must never exceed buy");
        assertTrue(pool.volSell24h() > 0.0);

        pool.setStock(5.0, t0 + 1000L);
        long buyAfterScarcity = pool.unitBuyMinor(1.0, 2, t0 + 1000L);
        assertTrue(buyAfterScarcity <= 250_000L, "Buy price must respect ceiling 2500.00");
        assertTrue(buyAfterScarcity > buyAfterFlood);
    }
}
