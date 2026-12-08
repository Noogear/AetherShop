package com.aether.shop.api.event;

import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;

import java.util.Objects;

/** Async-safe event published whenever a dynamic liquidity pool's price changes. */
public final class MarketPriceChangeEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final String poolId;
    private final long oldBuyMinor;
    private final long newBuyMinor;
    private final long oldSellMinor;
    private final long newSellMinor;
    private final double stockUnits;
    private final long epoch;

    public MarketPriceChangeEvent(String poolId, long oldBuyMinor, long newBuyMinor,
                                  long oldSellMinor, long newSellMinor, double stockUnits, long epoch) {
        super(true);
        this.poolId = Objects.requireNonNull(poolId, "poolId");
        this.oldBuyMinor = oldBuyMinor;
        this.newBuyMinor = newBuyMinor;
        this.oldSellMinor = oldSellMinor;
        this.newSellMinor = newSellMinor;
        this.stockUnits = stockUnits;
        this.epoch = epoch;
    }

    public String poolId() { return poolId; }
    public long oldBuyMinor() { return oldBuyMinor; }
    public long newBuyMinor() { return newBuyMinor; }
    public long oldSellMinor() { return oldSellMinor; }
    public long newSellMinor() { return newSellMinor; }
    public double stockUnits() { return stockUnits; }
    public long epoch() { return epoch; }

    @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
