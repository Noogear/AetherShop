package com.aether.shop.plugin.cmd;

import com.aether.economy.MoneyMath128;
import com.aether.shop.engine.pricing.EconomySimulator;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.engine.pricing.RotationWindow;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.ui.AdminShopEditor;
import com.aether.shop.plugin.ui.ShopMenus;
import com.aether.text.TagArgs;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Handles the {@code /ashop} administrative Brigadier command tree (workbench, add, promo, stock,
 * reload, edit, metrics, EMC, and economy simulation).
 */
@SuppressWarnings("UnstableApiUsage")
final class AdminSubcommandHandler {

    private final Plugin plugin;
    private final MarketService market;
    private final AdminShopEditor adminEditor;
    private final ShopMenus menus;
    private final ShopMessages messages;
    private final EmcSubcommandHandler emcHandler;
    private final Runnable reloadCallback;
    private final Function<CommandSender, Player> requirePlayer;

    AdminSubcommandHandler(
            Plugin plugin,
            MarketService market,
            AdminShopEditor adminEditor,
            ShopMenus menus,
            ShopMessages messages,
            EmcSubcommandHandler emcHandler,
            Runnable reloadCallback,
            Function<CommandSender, Player> requirePlayer
    ) {
        this.plugin = plugin;
        this.market = market;
        this.adminEditor = adminEditor;
        this.menus = menus;
        this.messages = messages;
        this.emcHandler = emcHandler;
        this.reloadCallback = reloadCallback;
        this.requirePlayer = requirePlayer;
    }

    void register(Commands cmds) {
        cmds.register(Commands.literal("ashop")
                .requires(src -> src.getSender().hasPermission("aethershop.admin"))
                .executes(ctx -> {
                    Player p = requirePlayer.apply(ctx.getSource().getSender());
                    if (p != null) menus.openAdminWorkbench(p, null, "shops");
                    return 1;
                })
                .then(Commands.literal("admin")
                        .executes(ctx -> {
                            Player p = requirePlayer.apply(ctx.getSource().getSender());
                            if (p != null) menus.openAdminWorkbench(p, null, "shops");
                            return 1;
                        })
                        .then(Commands.argument("shopId", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    market.catalog().shops().keySet().forEach(b::suggest);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> {
                                    Player p = requirePlayer.apply(ctx.getSource().getSender());
                                    if (p != null) menus.openAdminWorkbench(p, StringArgumentType.getString(ctx, "shopId"), "products");
                                    return 1;
                                })))
                .then(Commands.literal("add")
                        .then(Commands.argument("shopId", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    market.catalog().shops().keySet().forEach(b::suggest);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> {
                                    Player p = requirePlayer.apply(ctx.getSource().getSender());
                                    if (p != null) {
                                        String sid = StringArgumentType.getString(ctx, "shopId");
                                        adminEditor.openAddProductDialog(p, sid, p.getInventory().getItemInMainHand(), null);
                                    }
                                    return 1;
                                })))
                .then(Commands.literal("promo")
                        .then(Commands.argument("poolId", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    market.pools().keySet().forEach(b::suggest);
                                    return b.buildFuture();
                                })
                                .then(Commands.argument("discountPct", IntegerArgumentType.integer(0, 80))
                                        .executes(ctx -> {
                                            applyPromoCmd(ctx.getSource().getSender(),
                                                    StringArgumentType.getString(ctx, "poolId"),
                                                    IntegerArgumentType.getInteger(ctx, "discountPct"), 4);
                                            return 1;
                                        })
                                        .then(Commands.argument("hours", IntegerArgumentType.integer(0, 720))
                                                .executes(ctx -> {
                                                    applyPromoCmd(ctx.getSource().getSender(),
                                                            StringArgumentType.getString(ctx, "poolId"),
                                                            IntegerArgumentType.getInteger(ctx, "discountPct"),
                                                            IntegerArgumentType.getInteger(ctx, "hours"));
                                                    return 1;
                                                })))))
                .then(Commands.literal("stock")
                        .then(Commands.argument("poolId", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    market.pools().keySet().forEach(b::suggest);
                                    return b.buildFuture();
                                })
                                .then(Commands.argument("amount", IntegerArgumentType.integer(1, 10_000_000))
                                        .executes(ctx -> {
                                            String pid = StringArgumentType.getString(ctx, "poolId");
                                            int amt = IntegerArgumentType.getInteger(ctx, "amount");
                                            boolean ok = market.setPoolStock(pid, amt);
                                            CommandSender sender = ctx.getSource().getSender();
                                            if (ok) {
                                                messages.sendArgs(sender, "admin.pool-stock-updated", "pool", pid, "stock", amt);
                                            } else {
                                                messages.sendArgs(sender, "promo.pool-not-found", "pool", pid);
                                            }
                                            return 1;
                                        }))))
                .then(Commands.literal("reload").executes(ctx -> {
                    reloadCallback.run();
                    messages.send(ctx.getSource().getSender(), "common.reloaded");
                    return 1;
                }))
                .then(Commands.literal("edit").executes(ctx -> {
                    Player p = requirePlayer.apply(ctx.getSource().getSender());
                    if (p != null) {
                        boolean on = adminEditor.toggleEditMode(p.getUniqueId());
                        messages.send(p, on ? "admin.edit-on" : "admin.edit-off");
                    }
                    return 1;
                }))
                .then(Commands.literal("metrics").executes(ctx -> {
                    menus.sendMetricsReport(ctx.getSource().getSender());
                    return 1;
                }))
                .then(emcHandler.buildNode())
                .then(Commands.literal("simulate")
                        .then(Commands.argument("days", IntegerArgumentType.integer(1, 180))
                                .executes(ctx -> {
                                    runSimulationAsync(ctx.getSource().getSender(),
                                            IntegerArgumentType.getInteger(ctx, "days"), 100);
                                    return 1;
                                })
                                .then(Commands.argument("players", IntegerArgumentType.integer(5, 2000))
                                        .executes(ctx -> {
                                            runSimulationAsync(ctx.getSource().getSender(),
                                                    IntegerArgumentType.getInteger(ctx, "days"),
                                                    IntegerArgumentType.getInteger(ctx, "players"));
                                            return 1;
                                        }))))
                .build(), messages.raw("commands.desc.ashop", ""), List.of("aethershop"));
    }

    private void runSimulationAsync(CommandSender sender, int days, int players) {
        messages.sendArgs(sender, "admin.sim-started", "days", days, "players", players);
        List<EconomySimulator.SimPoolConfig> simPools = new ArrayList<>();
        for (var def : market.catalog().pools().values()) {
            simPools.add(new EconomySimulator.SimPoolConfig(def.spec(), 80.0, 240.0, 320.0, 25.0));
        }
        if (simPools.isEmpty()) {
            messages.send(sender, "admin.sim-no-pools");
            return;
        }
        Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
            ProgressiveSellSchedule defaultSchedule = new ProgressiveSellSchedule(
                    "daily_sell_income", 2,
                    List.of(new ProgressiveSellSchedule.Bracket(Long.MAX_VALUE, 1.0, null, 0, 0.0)),
                    RotationWindow.parse("24h")
            );
            EconomySimulator.SimConfig cfg = new EconomySimulator.SimConfig(
                    days, players, 0.25, 0.08, 2,
                    defaultSchedule, 0.12, 0.04, 0.35, 42L, simPools
            );
            EconomySimulator.SimulationReport report = EconomySimulator.simulate(cfg);
            String warnStr = report.warnings().isEmpty() ? "<green>0" : "<yellow>" + report.warnings().size();
            sender.sendMessage(messages.renderArgs(sender, "admin.sim-report",
                    "days", days,
                    "players", players,
                    "ratio", String.format(Locale.ROOT, "%.3f", report.faucetSinkRatio()),
                    "avg_net", String.format(Locale.ROOT, "%.1f", report.avgDailyNetMintMajor()),
                    "faucet", MoneyMath128.formatMinor(report.totalFaucetMinor().longValue(), 2),
                    "sink", MoneyMath128.formatMinor(report.totalSinkMinor().longValue(), 2),
                    TagArgs.parsed("warnings", warnStr)));
        });
    }

    private void applyPromoCmd(CommandSender sender, String poolId, int pct, int hours) {
        if (market.pool(poolId) == null) {
            messages.sendArgs(sender, "promo.pool-not-found", "pool", poolId);
            return;
        }
        if (pct <= 0) {
            market.clearPoolPromotion(poolId);
            messages.sendArgs(sender, "promo.cleared", "pool", poolId);
        } else {
            market.setPoolPromotion(poolId, pct / 100.0, hours * 3_600_000L, "");
            messages.sendArgs(sender, "promo.applied", "pool", poolId, "pct", pct);
        }
    }
}
