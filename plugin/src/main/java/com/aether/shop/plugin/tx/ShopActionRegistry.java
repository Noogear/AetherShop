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
import java.util.List;
import com.aether.action.ActionResult;
import com.aether.action.meta.RefKinds;
import java.util.function.Supplier;

public final class ShopActionRegistry {
    private ShopActionRegistry() {}

    record Change(boolean add, String key, double value, String reset) {
        static @Nullable Change parse(String payload) {
            if (payload == null) return null;
            String[] parts = payload.trim().split("\\s+", 4);
            if (parts.length < 3) return null;
            String op = parts[0].toLowerCase(Locale.ROOT);
            if (!op.equals("set") && !op.equals("add")) return null;
            try {
                double value = Double.parseDouble(parts[2]);
                return Double.isFinite(value)
                        ? new Change(op.equals("add"), parts[1], value, parts.length == 4 ? parts[3] : "") : null;
            } catch (NumberFormatException invalid) {
                return null;
            }
        }

        void apply(MarketService market, String owner) {
            long now = System.currentTimeMillis();
            long until = reset.isEmpty() ? 0L : market.resolveResetAtMs(reset, "", now);
            double next = add ? market.getCustomVar(owner, key, now) + value : value;
            if (Double.isFinite(next)) market.setCustomVar(owner, key, next, until);
        }
    }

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
        registry.registerIdempotent(ActionType.state(
                ActionKeys.of(ns, "shop_var"),
                payload -> {
                    boolean dynamic = payload.contains("{") || payload.contains("%");
                    Change fixed = dynamic ? null : Change.parse(payload);
                    return ctx -> {
                        Player player = ctx.player();
                        MarketService market = marketSupplier.get();
                        if (player != null && market != null) {
                            Change change = dynamic ? Change.parse(ctx.expand(payload)) : fixed;
                            if (change != null) change.apply(market, player.getUniqueId().toString());
                        }
                        return ActionResult.CONTINUE;
                    };
                },
                ParamSpec.select("op", true, List.of("set", "add"), "add"),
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
                ParamSpec.ref("shop", true, RefKinds.SHOP_ID)
        ));
        return registry;
    }
}
