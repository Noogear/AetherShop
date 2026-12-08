package com.aether.shop.api.event;

import com.aether.shop.api.model.TradeResult;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** Post-commit trade event fired strictly after atomic settlement succeeds (never on preview). */
public final class PostShopTradeEvent extends Event {
    private static final HandlerList HANDLERS = new HandlerList();

    private final @Nullable Player player;
    private final TradeResult result;

    public PostShopTradeEvent(@Nullable Player player, TradeResult result) {
        super(false);
        this.player = player;
        this.result = Objects.requireNonNull(result, "result");
    }

    public @Nullable Player getPlayer() { return player; }
    public TradeResult getResult() { return result; }
    @Override public @NotNull HandlerList getHandlers() { return HANDLERS; }
    public static HandlerList getHandlerList() { return HANDLERS; }
}
