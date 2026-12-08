package com.aether.shop.engine.pricing;

import com.aether.economy.ledger.CurrencyId;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EconomySimulatorTest {

    @Test
    void thirtyDayOneBlockSimulationConvergesWithUnifiedWalletsAndHealthyFaucetSink() {
        var diamondPool = new LiquidityPool.Spec(
                "mineral_diamond",
                new PricingCurve.ExponentialAmm(120.0, 25.0, 600.0, 0.85),
                2000.0, 0.22,
                12 * 3600.0, 2 * 3600.0,
                LiquidityPool.AdaptivePlayersConfig.DEFAULT,
                ChannelPolicy.defaultMatrix()
        );
        var cobblePool = new LiquidityPool.Spec(
                "bulk_cobble",
                new PricingCurve.LogisticSigmoid(0.20, 4.0, 1.0),
                25_000.0, 0.25,
                24 * 3600.0, 3 * 3600.0,
                LiquidityPool.AdaptivePlayersConfig.DEFAULT,
                ChannelPolicy.defaultMatrix()
        );

        var schedule = ProgressiveSellSchedule.oneBlockDefault(2, new CurrencyId(1, "stardust"), 0);
        var cfg = new EconomySimulator.SimConfig(
                30, 50, 0.30, 0.15, 2, schedule,
                0.28, 0.03, 0.35, 1337L,
                List.of(
                        new EconomySimulator.SimPoolConfig(diamondPool, 12.0, 30.0, 20.0, 4.0),
                        new EconomySimulator.SimPoolConfig(cobblePool, 400.0, 2500.0, 1800.0, 120.0)
                )
        );

        var report = EconomySimulator.simulate(cfg);
        assertEquals(30, report.days());
        assertTrue(report.totalFaucetMinor().signum() > 0);
        assertTrue(report.totalSinkMinor().signum() > 0);
        assertTrue(report.faucetSinkRatio() > 0.70 && report.faucetSinkRatio() < 1.35,
                "Expected balanced Faucet/Sink ratio, got " + report.faucetSinkRatio() + " warnings=" + report.warnings());
        assertEquals(2, report.poolQuantiles().size());
        var dQuantiles = report.poolQuantiles().get("mineral_diamond");
        assertTrue(dQuantiles.p10UnitSellMinor() <= dQuantiles.p50UnitSellMinor());
        assertTrue(dQuantiles.p50UnitSellMinor() <= dQuantiles.p90UnitSellMinor());
    }
}
