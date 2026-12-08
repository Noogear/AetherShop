package com.aether.shop.plugin.tx;

import com.aether.action.Action;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.ui.ShopMenus;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.function.Supplier;

/**
 * Factory for AetherShop's isolated {@link Action.Registry} child scope.
 *
 * <p>Inherits all universal core actions from {@link Action.Registry#core()} and registers ONLY
 * AetherShop's own domain prefixes ({@code shop-var:} and {@code open-shop:}) without mutating
 * any global shared state or coupling to external plugins.
 */
public final class ShopActionRegistry {
    private ShopActionRegistry() {}

    public static Action.Registry create(
            Supplier<@Nullable MarketService> marketSupplier,
            Supplier<@Nullable ShopMenus> menusSupplier
    ) {
        Action.Registry registry = Action.Registry.core().child();
        registry.registerPrefix("shop-var", (ctx, payload) -> {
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
        });
        registry.registerPrefix("open-shop", (ctx, payload) -> {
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
        });
        return registry;
    }
}
