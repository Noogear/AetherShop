package com.aether.shop.plugin.ui;

import com.aether.action.ActionResult;
import com.aether.config.paper.MessageBundle;
import com.aether.dialog.DeclarativeDialogHost;
import com.aether.dialog.DialogActionContext;
import com.aether.dialog.DialogModule;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

public final class ShopDialogHost implements AutoCloseable {
    public static final Set<String> IDS = Set.of("admin_delete_shop", "admin_add_product", "trade_quantity",
            "create_buy_order", "filter_search", "emc_search", "create_auction", "bid",
            "pshop_create", "pshop_trade", "pshop_manage", "pshop_trust", "admin_create_shop",
            "emc_cut", "emc_demote", "emc_rejected", "admin_move_slot", "admin_pool", "admin_product",
            "admin_promo", "admin_stock");

    private final Plugin plugin;
    private final MessageBundle messages;
    private final DeclarativeDialogHost host;

    public ShopDialogHost(Plugin plugin, MessageBundle messages) {
        this.plugin = plugin;
        this.messages = messages;
        host = DialogModule.host(plugin, plugin.getDataFolder().toPath().resolve("dialogs/shop"), messages);
        IDS.forEach(host.registry()::requireDialog);
        host.registry().registerActionHandle("shop:submit", context -> {
            var callback = context.value("submit");
            if (!(callback instanceof Submit submit)) {
                return ActionResult.fail("MISSING_FORM", "ui-dialogs.common.expired-text");
            }
            return submit.run(context);
        });
        host.registry().registerActionHandle("shop:cancel", context -> {
            if (context.value("cancel") instanceof Runnable cancel) cancel.run();
            return ActionResult.CONTINUE;
        });
        host.registry().registerOptionSourceHandle("shop:pricing-modes", context -> {
            var options = context.value("pricing_options");
            if (!(options instanceof DialogOptions snapshot)) return java.util.List.of();
            return snapshot.values();
        });
        host.registry().registerOptionSourceHandle("shop:currencies", context -> {
            if (context.value("options") instanceof DialogOptions snapshot) return snapshot.values();
            return java.util.List.of();
        });
        host.registry().registerDataSourceHandle("shop:quick-buttons", context -> {
            if (context.value("buttons") instanceof DialogRows snapshot) return snapshot.rows();
            return java.util.List.of();
        });
    }

    public record DialogOptions(java.util.List<com.aether.dialog.DialogRegistry.Option> values) {
        public DialogOptions { values = java.util.List.copyOf(values); }
    }

    public record DialogRows(java.util.List<Map<String, Object>> rows) {
        public DialogRows { rows = java.util.List.copyOf(rows); }
    }

    @FunctionalInterface
    private interface Submit {
        ActionResult run(DialogActionContext context);
    }

    public net.kyori.adventure.text.Component render(Player player, String key,
                                                     net.kyori.adventure.text.minimessage.tag.resolver.TagResolver... resolvers) {
        if (messages == null) return net.kyori.adventure.text.Component.translatable(key);
        return messages.render(messages.resolveLocale(player), key, resolvers);
    }

    public String raw(Player player, String key) {
        if (messages == null) return key;
        return messages.raw(messages.resolveLocale(player), key);
    }

    public void reload() {
        var diagnostics = host.reload();
        if (diagnostics.hasErrors()) plugin.getLogger().warning(diagnostics.formatAll());
        if (IDS.stream().anyMatch(id -> host.registry().compiled(id) == null)) {
            throw new IllegalStateException("Failed to load AetherShop dialog definitions\n" + diagnostics.formatAll());
        }
    }

    public void open(Player player, String id, Map<String, ?> values, Runnable cancel,
                     Consumer<DialogActionContext> callback) {
        var args = new HashMap<String, Object>(values);
        if (cancel != null) args.put("cancel", cancel);
        args.put("submit", (Submit) context -> {
            callback.accept(context);
            return ActionResult.CONTINUE;
        });
        if (!host.open(player, id, args)) throw new IllegalStateException("Unknown AetherShop dialog: " + id);
    }

    @Override public void close() { host.close(); }
}
