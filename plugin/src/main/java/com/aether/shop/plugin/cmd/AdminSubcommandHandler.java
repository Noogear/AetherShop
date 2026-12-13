package com.aether.shop.plugin.cmd;

import com.aether.command.annotation.Arg;
import com.aether.command.annotation.Sub;
import com.aether.economy.MoneyMath128;
import com.aether.shop.engine.pricing.EconomySimulator;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.engine.pricing.RotationWindow;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.ui.AdminShopEditor;
import com.aether.shop.plugin.ui.ShopMenus;
import com.aether.text.TagArgs;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Handles the {@code /ashop} administrative command tree attached via {@code aether-command}
 * (workbench, add, promo, stock, reload, edit, metrics, and economy simulation).
 */
public final class AdminSubcommandHandler {

    private final Plugin plugin;
    private final MarketService market;
    private final AdminShopEditor adminEditor;
    private final ShopMenus menus;
    private final ShopMessages messages;
    private final Runnable reloadCallback;
    private final Function<CommandSender, Player> requirePlayer;

    AdminSubcommandHandler(
            Plugin plugin,
            MarketService market,
            AdminShopEditor adminEditor,
            ShopMenus menus,
            ShopMessages messages,
            Runnable reloadCallback,
            Function<CommandSender, Player> requirePlayer
    ) {
        this.plugin = plugin;
        this.market = market;
        this.adminEditor = adminEditor;
        this.menus = menus;
        this.messages = messages;
        this.reloadCallback = reloadCallback;
        this.requirePlayer = requirePlayer;
    }

    @Sub("")
    public void root(CommandSender sender) {
        Player p = requirePlayer.apply(sender);
        if (p != null) menus.openAdminWorkbench(p, null, "shops");
    }

    @Sub("admin")
    public void admin(CommandSender sender, @Arg(value = "shopId", optional = true, suggest = "shops") @Nullable String shopId) {
        Player p = requirePlayer.apply(sender);
        if (p == null) return;
        if (shopId == null || shopId.isBlank()) menus.openAdminWorkbench(p, null, "shops");
        else menus.openAdminWorkbench(p, shopId, "products");
    }

    @Sub("add")
    public void add(CommandSender sender, @Arg(value = "shopId", suggest = "shops") String shopId) {
        Player p = requirePlayer.apply(sender);
        if (p != null) {
            adminEditor.openAddProductDialog(p, shopId, p.getInventory().getItemInMainHand(), null);
        }
    }

    @Sub("promo")
    public void promo(
            CommandSender sender,
            @Arg(value = "poolId", suggest = "pools") String poolId,
            @Arg(value = "discountPct", min = 0, max = 80) int discountPct,
            @Arg(value = "hours", optional = true, min = 0, max = 720) @Nullable Integer hours
    ) {
        applyPromoCmd(sender, poolId, discountPct, hours != null ? hours : 4);
    }

    @Sub("stock")
    public void stock(
            CommandSender sender,
            @Arg(value = "poolId", suggest = "pools") String poolId,
            @Arg(value = "amount", min = 1, max = 10_000_000) int amount
    ) {
        boolean ok = market.setPoolStock(poolId, amount);
        if (ok) {
            messages.sendArgs(sender, "admin.pool-stock-updated", "pool", poolId, "stock", amount);
        } else {
            messages.sendArgs(sender, "promo.pool-not-found", "pool", poolId);
        }
    }

    @Sub("reload")
    public void reload(CommandSender sender) {
        reloadCallback.run();
        messages.send(sender, "common.reloaded");
    }

    @Sub("edit")
    public void edit(CommandSender sender) {
        Player p = requirePlayer.apply(sender);
        if (p != null) {
            boolean on = adminEditor.toggleEditMode(p.getUniqueId());
            messages.send(p, on ? "admin.edit-on" : "admin.edit-off");
        }
    }

    @Sub("metrics")
    public void metrics(CommandSender sender) {
        menus.sendMetricsReport(sender);
    }

    @Sub("simulate")
    public void simulate(
            CommandSender sender,
            @Arg(value = "days", min = 1, max = 180) int days,
            @Arg(value = "players", optional = true, min = 5, max = 2000) @Nullable Integer players
    ) {
        runSimulationAsync(sender, days, players != null ? players : 100);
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
