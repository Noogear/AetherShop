package com.aether.shop.plugin.tx;

import com.aether.action.ActionKeys;
import com.aether.action.ActionRegistry;
import com.aether.action.ActionType;
import com.aether.action.meta.ActionRole;
import com.aether.action.meta.ParamSpec;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.ui.ShopMenus;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.function.Supplier;

public final class ShopActionRegistry {
    private ShopActionRegistry() {}

    public static ActionRegistry create(
            Supplier<@Nullable MarketService> marketSupplier,
            Supplier<@Nullable ShopMenus> menusSupplier
    ) {
        return bind(null, marketSupplier, menusSupplier);
    }

    public static ActionRegistry bind(
            @Nullable Plugin owner,
            Supplier<@Nullable MarketService> marketSupplier,
            Supplier<@Nullable ShopMenus> menusSupplier
    ) {
        ActionRegistry registry = ActionRegistry.sharedOrLocal(owner);
        String ns = owner != null ? ActionKeys.normalizeNamespace(owner.getName()) : "aethershop";
        registry.registerIdempotent(ActionType.simple(
                ActionKeys.of(ns, "shop_var"),
                ActionRole.STATE,
                (ctx, payload) -> {
                    Player p = ctx.player();
                    MarketService market = marketSupplier.get();
                    if (p == null || market == null || payload == null || payload.isBlank()) return;
                    String[] parts = payload.trim().split("\\s+");
                    if (parts.length < 3) return;
                    String op = parts[0].toLowerCase(Locale.ROOT);
                    String varId = parts[1].trim();
                    double num;
                    try {
                        num = Double.parseDouble(parts[2].trim());
                        if (!Double.isFinite(num)) return;
                    } catch (NumberFormatException ex) {
                        return;
                    }
                    String resetSpec = parts.length >= 4 ? parts[3].trim() : null;
                    long nowMs = System.currentTimeMillis();
                    long resetAt = (resetSpec != null && !resetSpec.isBlank())
                            ? market.resolveResetAtMs(resetSpec, "", nowMs) : 0L;
                    String ownerKey = p.getUniqueId().toString();
                    if ("set".equals(op)) {
                        market.setCustomVar(ownerKey, varId, num, resetAt);
                    } else if ("add".equals(op) || "inc".equals(op)) {
                        double prev = market.getCustomVar(ownerKey, varId, nowMs);
                        market.setCustomVar(ownerKey, varId, prev + num, resetAt);
                    }
                },
                ParamSpec.string("op", true),
                ParamSpec.string("var", true),
                ParamSpec.decimal("value", true, 1.0, null, null),
                ParamSpec.string("reset", false)
        ));
        registry.registerIdempotent(ActionType.simple(
                ActionKeys.of(ns, "open_shop"),
                ActionRole.UI,
                (ctx, payload) -> {
                    Player p = ctx.player();
                    ShopMenus menus = menusSupplier.get();
                    var plugin = ctx.plugin();
                    if (p == null || menus == null || payload == null || payload.isBlank()) return;
                    String shopId = payload.trim();
                    if (plugin != null && plugin.isEnabled()) {
                        p.getScheduler().run(plugin, _ -> {
                            if (p.isOnline()) menus.openServerShop(p, shopId);
                        }, null);
                    } else {
                        menus.openServerShop(p, shopId);
                    }
                },
                ParamSpec.string("shop", true)
        ));
        return registry;
    }
}
