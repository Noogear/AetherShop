package com.aether.shop.plugin.cmd;

import com.aether.command.annotation.Arg;
import com.aether.command.annotation.Sub;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.engine.emc.RecipeGraphEngine;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.config.ShopYamlDoc;
import com.aether.shop.plugin.emc.BukkitRecipeScanner;
import com.aether.shop.plugin.emc.EmcCatalog;
import com.aether.shop.plugin.emc.EmcOverridesStore;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.ui.ShopMenus;
import net.kyori.adventure.text.event.ClickEvent;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Handles the {@code /ashop emc ...} subcommand tree via {@code aether-command}
 * (status, add, missing, need, inspect, rescan, blacklist, override).
 */
public final class EmcSubcommandHandler {

    private final Plugin plugin;
    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final ShopMenus menus;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Runnable reloadCallback;

    EmcSubcommandHandler(
            Plugin plugin,
            MarketService market,
            TransactionPipeline pipeline,
            ShopMenus menus,
            ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Runnable reloadCallback
    ) {
        this.plugin = plugin;
        this.market = market;
        this.pipeline = pipeline;
        this.menus = menus;
        this.messages = messages;
        this.ledgerSupplier = ledgerSupplier;
        this.reloadCallback = reloadCallback;
    }

    @Sub("emc status")
    public void status(CommandSender sender) {
        var emc = market.emc();
        if (emc == null) {
            String state = messages.raw(sender, market.config().emc().enabled() ? "emc.state-loading" : "emc.state-disabled");
            messages.sendArgs(sender, "emc.status-unavailable", "state", state);
            return;
        }
        long custom = emc.products().keySet().stream().filter(key -> !key.startsWith("minecraft:")).count();
        sender.sendMessage(messages.renderArgs(sender, "emc.status-report",
                "recipes", emc.recipeCount(),
                "atoms", emc.graph().atoms().size(),
                "cuts", emc.cutRecipes().size(),
                "vanilla", emc.products().size() - custom,
                "custom", custom,
                "build_ms", String.format(Locale.ROOT, "%.2f", emc.buildNanos() / 1_000_000.0),
                "fingerprint", Long.toUnsignedString(emc.fingerprint(), 16)));
    }

    @Sub("emc add")
    public void add(CommandSender sender, @Arg(value = "item", greedy = true) String item) {
        String key = normalizeEmcKey(item);
        if (key == null || !(sender instanceof Player player)) return;
        menus.addEmcAtom(player, key);
    }

    @Sub("emc missing")
    public void missing(CommandSender sender, @Arg(value = "page", optional = true, min = 1) @Nullable Integer page) {
        emcMissing(sender, page != null ? page : 1);
    }

    @Sub("emc need")
    public void need(CommandSender sender, @Arg(value = "item", optional = true, greedy = true) @Nullable String item) {
        emcItem(sender, item == null || item.isBlank() ? "hand" : item, false);
    }

    @Sub("emc inspect")
    public void inspect(CommandSender sender, @Arg(value = "item", optional = true, greedy = true) @Nullable String item) {
        emcItem(sender, item == null || item.isBlank() ? "hand" : item, true);
    }

    @Sub("emc rescan")
    public void rescan(CommandSender sender) {
        market.rescanRecipes();
        messages.send(sender, "emc.rescan-scheduled");
    }

    @Sub("emc blacklist add")
    public void blacklistAdd(CommandSender sender, @Arg(value = "key", greedy = true) String key) {
        emcBlacklist(sender, key, true);
    }

    @Sub("emc blacklist remove")
    public void blacklistRemove(CommandSender sender, @Arg(value = "key", greedy = true) String key) {
        emcBlacklist(sender, key, false);
    }

    @Sub("emc override")
    public void override(CommandSender sender, @Arg(value = "change", greedy = true) String change) {
        var args = change.trim().split("\\s+");
        if (args.length != 3 || !List.of("buy", "sell").contains(args[1])
                || !List.of("true", "false").contains(args[2])) {
            messages.send(sender, "emc.override-usage");
            return;
        }
        emcOverride(sender, args[0], args[1], Boolean.parseBoolean(args[2]));
    }

    private void emcMissing(CommandSender sender, int page) {
        var emc = market.emc();
        if (emc == null) return;
        var advice = emc.advice();
        int start = (int) Math.min((page - 1L) * 10, advice.size());
        String sep = messages.raw(sender, "common.list-separator");
        sender.sendMessage(messages.renderArgs(sender, "emc.missing-header", "page", page));
        for (var row : advice.subList(start, Math.min(advice.size(), start + 10))) {
            var line = messages.renderArgs(sender, "emc.missing-entry",
                    "item", row.item(),
                    "unlocks", row.unlocks().size(),
                    "reach", row.reach(),
                    "samples", String.join(sep, row.unlocks().stream().limit(5).toList()));
            if (emc.items().containsKey(row.item()) && row.item().matches("[a-z0-9_.:/-]+")) {
                line = line.clickEvent(ClickEvent.runCommand("/ashop emc add " + row.item()));
            }
            sender.sendMessage(line);
        }
    }

    private void emcItem(CommandSender sender, String key, boolean inspect) {
        var emc = market.emc();
        if (emc == null) return;
        if (key.equals("hand")) {
            if (!(sender instanceof Player player)) return;
            key = BukkitRecipeScanner.itemKey(player.getInventory().getItemInMainHand());
        } else key = normalizeEmcKey(key);
        if (key == null) return;
        if (!inspect) {
            sender.sendMessage(messages.renderArgs(sender, "emc.need-header", "key", key));
            sendIngredients(sender, emc, key, "", new HashSet<>(), new int[]{60});
            return;
        }
        var product = emc.catalog().findProduct("emc", key);
        if (product == null) {
            messages.sendArgs(sender, "emc.inspect-none", "key", key);
            return;
        }
        sender.sendMessage(messages.renderArgs(sender, "emc.inspect-header", "key", key));
        for (var plan : emc.products().get(key)) {
            sender.sendMessage(messages.renderArgs(sender, "emc.inspect-plan",
                    "source", plan.source(),
                    "plan", describeEmcPlan(plan, 1)));
        }
        var route = market.composition(product, System.currentTimeMillis());
        if (route != null) {
            sender.sendMessage(messages.renderArgs(sender, "emc.inspect-route",
                    "recipe", route.recipe(),
                    "units", route.units()));
        }
        if (sender instanceof Player player) {
            var ledger = ledgerSupplier.get();
            for (var side : PricingEngineSPI.TradeSide.values()) {
                var quote = pipeline.quoteServerProduct(product, side, TxChannel.MANUAL_GUI, player.getUniqueId(), 1, true);
                if (quote != null) {
                    String formatted = formatQuoteSummary(ledger, quote);
                    sender.sendMessage(messages.renderArgs(sender,
                            side == PricingEngineSPI.TradeSide.BUY ? "emc.inspect-buy" : "emc.inspect-sell",
                            "price", formatted));
                }
            }
        }
        sender.sendMessage(messages.renderArgs(sender, "emc.inspect-conditions",
                "buy", product.buyConditionRaw(),
                "sell", product.sellConditionRaw()));
    }

    private String formatQuoteSummary(@Nullable EconomyLedgerService ledger, TradeQuote quote) {
        if (!quote.currencyLegs().isEmpty()) {
            return quote.currencyLegs().entrySet().stream()
                    .map(e -> formatCurrencyAmount(ledger, e.getKey().key(), e.getValue()))
                    .collect(Collectors.joining(" + "));
        }
        return formatCurrencyAmount(ledger, quote.currency().key(), quote.netMinor());
    }

    static String formatCurrencyAmount(@Nullable EconomyLedgerService ledger, String currKey, long minor) {
        if (ledger == null) return currKey + " " + minor;
        var spec = ledger.currencies().find(currKey).orElse(ledger.currencies().primary());
        return spec.symbol() + MoneyMath128.formatMinor(minor, spec.scale());
    }

    private String describeEmcPlan(RecipeGraphEngine.Plan plan, int depth) {
        if (depth >= 4) return plan.source();
        return plan.weights() + (plan.choices().isEmpty() ? "" : plan.choices().stream()
                .map(choice -> choice.multiplier() + " × " + choice.alternatives().stream()
                        .map(route -> describeEmcPlan(route, depth + 1)).toList())
                .toList().toString());
    }

    private void sendIngredients(CommandSender sender, EmcCatalog emc,
                                 String key, String indent, Set<String> seen, int[] remaining) {
        if (remaining[0]-- <= 0 || !seen.add(key)) return;
        boolean atom = emc.graph().atoms().containsKey(key);
        boolean derived = !atom && emc.graph().plans().containsKey(key);
        String badgeKey = atom ? "emc.badge-atom" : (derived ? "emc.badge-derived" : "emc.badge-missing");
        var line = messages.renderArgs(sender, "emc.need-node",
                "indent", indent,
                "badge", messages.render(sender, badgeKey),
                "key", key);
        if (!atom && !derived && emc.items().containsKey(key) && key.matches("[a-z0-9_.:/-]+")) {
            line = line.clickEvent(ClickEvent.runCommand("/ashop emc add " + key));
        }
        sender.sendMessage(line);
        if (atom) return;
        for (var recipe : emc.graph().incoming().getOrDefault(key, List.of())) {
            if (remaining[0]-- <= 0) return;
            sender.sendMessage(messages.renderArgs(sender, "emc.need-recipe",
                    "indent", indent,
                    "recipe", recipe.key()));
            for (var group : recipe.inputs()) for (String item : group.alternatives()) {
                sendIngredients(sender, emc, item, indent + "    ", seen, remaining);
            }
        }
    }

    private void emcBlacklist(CommandSender sender, String raw, boolean add) {
        String explicit = raw.startsWith("recipe/") ? "recipes" : raw.startsWith("item/") ? "items" : null;
        String key = normalizeEmcKey(explicit == null ? raw : raw.substring(raw.indexOf('/') + 1));
        if (key == null) return;
        var emc = market.emc();
        var path = plugin.getDataFolder().toPath().resolve("config.yml");
        updateEmcYamlAsync(sender, path, yaml -> {
            String target = explicit;
            if (target == null) {
                if (!add) {
                    target = yaml.getStringList("emc-mode.blacklist-recipes").contains(key) ? "recipes" : "items";
                } else {
                    target = emc != null && emc.graph().incoming().values().stream()
                            .flatMap(List::stream).anyMatch(recipe -> recipe.key().equals(key)) ? "recipes" : "items";
                }
            }
            String setting = "emc-mode.blacklist-" + target;
            var list = new TreeSet<>(yaml.getStringList(setting));
            if (add) list.add(key); else list.remove(key);
            yaml.set(setting, List.copyOf(list));
        });
    }

    private void emcOverride(CommandSender sender, String raw, String side, boolean allow) {
        String key = normalizeEmcKey(raw);
        if (key == null) return;
        var file = plugin.getDataFolder().toPath().resolve("settings/emc_overrides.yml");
        EmcOverridesStore.updateAsync(file,
                yaml -> yaml.set(EmcOverridesStore.path("derived-overrides", key, "can-" + side), allow),
                () -> {
                    reloadCallback.run();
                    messages.sendArgs(sender, "emc.override-updated", "key", key, "side", side, "allow", allow);
                },
                plugin.getLogger());
    }

    private void updateEmcYamlAsync(CommandSender sender, Path file, Consumer<ShopYamlDoc> change) {
        Thread.startVirtualThread(() -> {
            try {
                ShopYamlDoc yaml = ShopYamlDoc.load(file);
                change.accept(yaml);
                yaml.saveAtomic(file);
                reloadCallback.run();
                messages.send(sender, "emc.config-saved");
            } catch (IOException ex) {
                messages.sendArgs(sender, "emc.config-save-failed",
                        "error", ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            }
        });
    }

    static @Nullable String normalizeEmcKey(String key) {
        key = key.toLowerCase(Locale.ROOT);
        if (!key.matches("[a-z0-9_.-]+(?::[a-z0-9_./-]+){0,2}")) return null;
        return key.contains(":") ? key : "minecraft:" + key;
    }
}
