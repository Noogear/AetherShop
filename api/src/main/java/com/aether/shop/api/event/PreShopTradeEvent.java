package com.aether.shop.api.event;

import com.aether.shop.api.model.TradeQuote;
import org.bukkit.entity.Player;
import org.bukkit.event.Cancellable;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/**
 * Cancellable pre-trade event fired ONLY for real transactions (never for preview quotes).
 * Listeners may cancel the trade or adjust the price multiplier (e.g. VIP boosters/events).
 */
public final class PreShopTradeEvent extends Event implements Cancellable {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final TradeQuote quote;
    private double priceMultiplier = 1.0;
    private boolean cancelled;
    private @Nullable String cancelReason;

    public PreShopTradeEvent(@Nullable Player player, TradeQuote quote) {
        super(false);
        this.player = player;
        this.quote = Objects.requireNonNull(quote, "quote");
    }

    public @Nullable Player getPlayer() { return player; }
    public TradeQuote getQuote() { return quote; }
    public double getPriceMultiplier() { return priceMultiplier; }
    public void setPriceMultiplier(double multiplier) {
        if (!Double.isFinite(multiplier) || multiplier < 0.0) {
            throw new IllegalArgumentException("Invalid multiplier: " + multiplier);
        }
        this.priceMultiplier = multiplier;
    }

    public @Nullable String getCancelReason() { return cancelReason; }
    public void setCancelReason(@Nullable String cancelReason) { this.cancelReason = cancelReason; }

    @Override public boolean isCancelled() { return cancelled; }
    @Override public void setCancelled(boolean cancel) { this.cancelled = cancel; }
    @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
