package com.aether.shop.api;

import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.shop.api.progression.OneBlockProgressionProvider;
import org.jetbrains.annotations.Nullable;

import java.util.Optional;

/** Public service entrypoint registered in Bukkit {@code ServicesManager} by AetherShop. */
public interface AetherShopAPI {
    record PoolSnapshot(
            String poolId,
            double stockUnits,
            double effectiveMedian,
            long unitBuyMinor,
            long unitSellMinor,
            long volBuy24h,
            long volSell24h,
            double changePercent24h
    ) {}

    PricingEngineSPI pricing();

    OneBlockProgressionProvider progression();

    Optional<PoolSnapshot> poolSnapshot(String poolId);

    long marketEpoch();

    @Nullable String activeCurrencyId();
}
