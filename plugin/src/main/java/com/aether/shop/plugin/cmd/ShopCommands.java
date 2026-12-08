package com.aether.shop.plugin.cmd;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.item.InventoryOps;
import com.aether.shop.engine.pricing.EconomySimulator;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.ui.AdminShopEditor;
import com.aether.shop.plugin.ui.SellBasketService;
import com.aether.shop.plugin.ui.ShopMenus;
import com.aether.text.TagArgs;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.Bukkit;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Paper 26.3 native Brigadier commands for the entire AetherShop ecosystem:
 * {@code /shop}, {@code /sell}, {@code /pshop}, {@code /ah}, {@code /order}, {@code /escrow}, {@code /ashop}.
 */
@SuppressWarnings("UnstableApiUsage")
public final class ShopCommands {

    private final Plugin plugin;
    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final PlayerShopService playerShops;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final SellBasketService sellBasket;
    private final AdminShopEditor adminEditor;
    private final ShopMenus menus;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Runnable reloadCallback;

    public ShopCommands(
            Plugin plugin,
            MarketService market,
            TransactionPipeline pipeline,
            PlayerShopService playerShops,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            EscrowService escrow,
            SellBasketService sellBasket,
            AdminShopEditor adminEditor,
            ShopMenus menus,
            ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Runnable reloadCallback
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.market = Objects.requireNonNull(market, "market");
        this.pipeline = Objects.requireNonNull(pipeline, "pipeline");
        this.playerShops = Objects.requireNonNull(playerShops, "playerShops");
        this.auctions = Objects.requireNonNull(auctions, "auctions");
        this.buyOrders = Objects.requireNonNull(buyOrders, "buyOrders");
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.sellBasket = Objects.requireNonNull(sellBasket, "sellBasket");
        this.adminEditor = Objects.requireNonNull(adminEditor, "adminEditor");
        this.menus = Objects.requireNonNull(menus, "menus");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.reloadCallback = Objects.requireNonNull(reloadCallback, "reloadCallback");
    }

    public void register() {
        plugin.getLifecycleManager().registerEventHandler(LifecycleEvents.COMMANDS, event -> {
            Commands cmds = event.registrar();
            registerShop(cmds);
            registerSell(cmds);
            registerPShop(cmds);
            registerAuction(cmds);
            registerOrder(cmds);
            registerEscrow(cmds);
            registerAdmin(cmds);
        });
    }

    private void registerShop(Commands cmds) {
        cmds.register(Commands.literal("shop")
                .requires(src -> src.getSender().hasPermission("aethershop.shop"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openHub(p);
                    return 1;
                })
                .then(Commands.literal("emc").executes(ctx -> {
                    if (ctx.getSource().getSender() instanceof Player p) menus.openServerShop(p, "emc");
                    return 1;
                }))
                .then(Commands.literal("contracts").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openContracts(p);
                    return 1;
                }))
                .then(Commands.literal("history").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openHistoryAndTrends(p, "history");
                    return 1;
                }))
                .then(Commands.literal("trends").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openHistoryAndTrends(p, "trends");
                    return 1;
                }))
                .then(Commands.argument("shopId", StringArgumentType.word())
                        .suggests((ctx, b) -> {
                            market.catalog().shops().keySet().forEach(b::suggest);
                            return b.buildFuture();
                        })
                        .executes(ctx -> {
                            Player p = requirePlayer(ctx.getSource().getSender());
                            if (p != null) menus.openServerShop(p, StringArgumentType.getString(ctx, "shopId"));
                            return 1;
                        }))
                .build(), messages.raw("commands.desc.shop", ""), List.of("store", "market"));
    }

    private void registerSell(Commands cmds) {
        cmds.register(Commands.literal("sell")
                .requires(src -> src.getSender().hasPermission("aethershop.sell"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) sellBasket.open(p);
                    return 1;
                })
                .then(Commands.literal("basket").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) sellBasket.open(p);
                    return 1;
                }))
                .then(Commands.literal("hand").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) quickSellHand(p);
                    return 1;
                }))
                .then(Commands.literal("all").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) quickSellInventory(p);
                    return 1;
                }))
                .then(Commands.literal("inv").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) quickSellInventory(p);
                    return 1;
                }))
                .build(), messages.raw("commands.desc.sell", ""), List.of("sellgui"));
    }

    private void registerPShop(Commands cmds) {
        cmds.register(Commands.literal("pshop")
                .requires(src -> src.getSender().hasPermission("aethershop.pshop"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openPlayerShopBrowser(p, QueryFilterState.DEFAULT);
                    return 1;
                })
                .then(Commands.literal("browse").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openPlayerShopBrowser(p, QueryFilterState.DEFAULT);
                    return 1;
                }))
                .then(Commands.literal("list").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p == null) return 1;
                    var list = playerShops.shopsByOwner(p.getUniqueId());
                    EconomyLedgerService ledger = ledgerSupplier.get();
                    p.sendMessage(messages.renderArgs(p, "pshop.list-header", "count", list.size()));
                    for (var s : list) {
                        p.sendMessage(messages.renderArgs(p, "pshop.list-entry",
                                "id", s.shopId().toString().substring(0, 8),
                                "world", s.world(),
                                "x", s.blockX(),
                                "y", s.blockY(),
                                "z", s.blockZ(),
                                "price", formatCurrencyAmount(ledger, s.currencyKey(), s.unitPriceMinor()),
                                "stock", s.cachedStock()));
                    }
                    return 1;
                }))
                .build(), messages.raw("commands.desc.pshop", ""), List.of("playershop", "chestshop"));
    }

    private void registerAuction(Commands cmds) {
        cmds.register(Commands.literal("ah")
                .requires(src -> src.getSender().hasPermission("aethershop.auction"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openAuctionBrowser(p, QueryFilterState.DEFAULT, false);
                    return 1;
                })
                .then(Commands.literal("browse").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openAuctionBrowser(p, QueryFilterState.DEFAULT, false);
                    return 1;
                }))
                .then(Commands.literal("my").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openAuctionBrowser(p, QueryFilterState.DEFAULT, true);
                    return 1;
                }))
                .then(Commands.literal("sell")
                        .then(Commands.argument("price", StringArgumentType.word())
                                .executes(ctx -> {
                                    Player p = requirePlayer(ctx.getSource().getSender());
                                    if (p != null) createAuctionFromCmd(p, StringArgumentType.getString(ctx, "price"), null, 0);
                                    return 1;
                                })
                                .then(Commands.argument("buyout", StringArgumentType.word())
                                        .executes(ctx -> {
                                            Player p = requirePlayer(ctx.getSource().getSender());
                                            if (p != null) createAuctionFromCmd(p,
                                                    StringArgumentType.getString(ctx, "price"),
                                                    StringArgumentType.getString(ctx, "buyout"), 0);
                                            return 1;
                                        })
                                        .then(Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                .executes(ctx -> {
                                                    Player p = requirePlayer(ctx.getSource().getSender());
                                                    if (p != null) createAuctionFromCmd(p,
                                                            StringArgumentType.getString(ctx, "price"),
                                                            StringArgumentType.getString(ctx, "buyout"),
                                                            IntegerArgumentType.getInteger(ctx, "hours"));
                                                    return 1;
                                                })))))
                .build(), messages.raw("commands.desc.ah", ""), List.of("auction", "auctionhouse"));
    }

    private void registerOrder(Commands cmds) {
        cmds.register(Commands.literal("order")
                .requires(src -> src.getSender().hasPermission("aethershop.order"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openBuyOrderBrowser(p, QueryFilterState.DEFAULT, false);
                    return 1;
                })
                .then(Commands.literal("browse").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openBuyOrderBrowser(p, QueryFilterState.DEFAULT, false);
                    return 1;
                }))
                .then(Commands.literal("my").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openBuyOrderBrowser(p, QueryFilterState.DEFAULT, true);
                    return 1;
                }))
                .then(Commands.literal("create")
                        .then(Commands.argument("unitPrice", StringArgumentType.word())
                                .then(Commands.argument("qty", IntegerArgumentType.integer(1, 100_000))
                                        .executes(ctx -> {
                                            Player p = requirePlayer(ctx.getSource().getSender());
                                            if (p != null) createOrderFromCmd(p,
                                                    StringArgumentType.getString(ctx, "unitPrice"),
                                                    IntegerArgumentType.getInteger(ctx, "qty"), 0);
                                            return 1;
                                        })
                                        .then(Commands.argument("hours", IntegerArgumentType.integer(1, 336))
                                                .executes(ctx -> {
                                                    Player p = requirePlayer(ctx.getSource().getSender());
                                                    if (p != null) createOrderFromCmd(p,
                                                            StringArgumentType.getString(ctx, "unitPrice"),
                                                            IntegerArgumentType.getInteger(ctx, "qty"),
                                                            IntegerArgumentType.getInteger(ctx, "hours"));
                                                    return 1;
                                                })))))
                .build(), messages.raw("commands.desc.order", ""), List.of("buyorder", "bo"));
    }

    private void registerEscrow(Commands cmds) {
        cmds.register(Commands.literal("escrow")
                .requires(src -> src.getSender().hasPermission("aethershop.escrow"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openEscrowMailbox(p);
                    return 1;
                })
                .then(Commands.literal("claim").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) {
                        var out = escrow.claimAll(p, ledgerSupplier.get());
                        messages.sendArgs(p, "escrow.claimed-all",
                                "items", out.claimedItems(),
                                "currencies", out.claimedCurrenciesCount(),
                                "remaining", out.remainingEntries());
                    }
                    return 1;
                }))
                .build(), messages.raw("commands.desc.escrow", ""), List.of("mailbox"));
    }

    private com.mojang.brigadier.builder.LiteralArgumentBuilder<io.papermc.paper.command.brigadier.CommandSourceStack> emcCommands() {
        return Commands.literal("emc")
                .then(Commands.literal("status").executes(ctx -> {
                    CommandSender sender = ctx.getSource().getSender();
                    var emc = market.emc();
                    if (emc == null) {
                        String state = messages.raw(sender, market.config().emc().enabled() ? "emc.state-loading" : "emc.state-disabled");
                        messages.sendArgs(sender, "emc.status-unavailable", "state", state);
                        return 1;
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
                    return 1;
                }))
                .then(Commands.literal("add").then(Commands.argument("item", StringArgumentType.greedyString()).executes(ctx -> {
                    String key = normalizeEmcKey(StringArgumentType.getString(ctx, "item"));
                    if (key == null || !(ctx.getSource().getSender() instanceof Player player)) return 0;
                    menus.addEmcAtom(player, key);
                    return 1;
                })))
                .then(Commands.literal("missing").executes(ctx -> emcMissing(ctx.getSource().getSender(), 1))
                        .then(Commands.argument("page", IntegerArgumentType.integer(1)).executes(ctx ->
                                emcMissing(ctx.getSource().getSender(), IntegerArgumentType.getInteger(ctx, "page")))))
                .then(Commands.literal("need").executes(ctx -> emcItem(ctx.getSource().getSender(), "hand", false))
                        .then(Commands.argument("item", StringArgumentType.greedyString()).executes(ctx ->
                                emcItem(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "item"), false))))
                .then(Commands.literal("inspect").executes(ctx -> emcItem(ctx.getSource().getSender(), "hand", true))
                        .then(Commands.argument("item", StringArgumentType.greedyString()).executes(ctx ->
                                emcItem(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "item"), true))))
                .then(Commands.literal("rescan").executes(ctx -> {
                    market.rescanRecipes();
                    messages.send(ctx.getSource().getSender(), "emc.rescan-scheduled");
                    return 1;
                }))
                .then(Commands.literal("blacklist")
                        .then(Commands.literal("add").then(Commands.argument("key", StringArgumentType.greedyString()).executes(ctx ->
                                emcBlacklist(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "key"), true))))
                        .then(Commands.literal("remove").then(Commands.argument("key", StringArgumentType.greedyString()).executes(ctx ->
                                emcBlacklist(ctx.getSource().getSender(), StringArgumentType.getString(ctx, "key"), false)))))
                .then(Commands.literal("override").then(Commands.argument("change", StringArgumentType.greedyString())
                        .executes(ctx -> {
                            var args = StringArgumentType.getString(ctx, "change").trim().split("\\s+");
                            if (args.length != 3 || !List.of("buy", "sell").contains(args[1])
                                    || !List.of("true", "false").contains(args[2])) {
                                messages.send(ctx.getSource().getSender(), "emc.override-usage");
                                return 0;
                            }
                            return emcOverride(ctx.getSource().getSender(), args[0], args[1], Boolean.parseBoolean(args[2]));
                        })));
    }

    private int emcMissing(CommandSender sender, int page) {
        var emc = market.emc();
        if (emc == null) return 0;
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
                line = line.clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/ashop emc add " + row.item()));
            }
            sender.sendMessage(line);
        }
        return 1;
    }

    private int emcItem(CommandSender sender, String key, boolean inspect) {
        var emc = market.emc();
        if (emc == null) return 0;
        if (key.equals("hand")) {
            if (!(sender instanceof Player player)) return 0;
            key = com.aether.shop.plugin.emc.BukkitRecipeScanner.itemKey(player.getInventory().getItemInMainHand());
        } else key = normalizeEmcKey(key);
        if (key == null) return 0;
        if (!inspect) {
            sender.sendMessage(messages.renderArgs(sender, "emc.need-header", "key", key));
            sendIngredients(sender, emc, key, "", new java.util.HashSet<>(), new int[]{60});
            return 1;
        }
        var product = emc.catalog().findProduct("emc", key);
        if (product == null) {
            messages.sendArgs(sender, "emc.inspect-none", "key", key);
            return 0;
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
            for (var side : com.aether.economy.pricing.PricingEngineSPI.TradeSide.values()) {
                var quote = pipeline.quoteServerProduct(product, side, TxChannel.MANUAL_GUI, player.getUniqueId(), 1, true);
                if (quote != null) {
                    String formatted = formatQuoteSummary(ledger, quote);
                    sender.sendMessage(messages.renderArgs(sender,
                            side == com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY ? "emc.inspect-buy" : "emc.inspect-sell",
                            "price", formatted));
                }
            }
        }
        sender.sendMessage(messages.renderArgs(sender, "emc.inspect-conditions",
                "buy", product.buyConditionRaw(),
                "sell", product.sellConditionRaw()));
        return 1;
    }

    private String formatQuoteSummary(@Nullable EconomyLedgerService ledger, com.aether.shop.api.model.TradeQuote quote) {
        if (!quote.currencyLegs().isEmpty()) {
            return quote.currencyLegs().entrySet().stream()
                    .map(e -> formatCurrencyAmount(ledger, e.getKey().key(), e.getValue()))
                    .collect(java.util.stream.Collectors.joining(" + "));
        }
        return formatCurrencyAmount(ledger, quote.currency().key(), quote.netMinor());
    }

    private String formatCurrencyAmount(@Nullable EconomyLedgerService ledger, String currKey, long minor) {
        if (ledger == null) return currKey + " " + minor;
        var spec = ledger.currencies().find(currKey).orElse(ledger.currencies().primary());
        return spec.symbol() + com.aether.economy.MoneyMath128.formatMinor(minor, spec.scale());
    }

    private String describeEmcPlan(com.aether.shop.engine.emc.RecipeGraphEngine.Plan plan, int depth) {
        if (depth >= 4) return plan.source();
        return plan.weights() + (plan.choices().isEmpty() ? "" : plan.choices().stream()
                .map(choice -> choice.multiplier() + " × " + choice.alternatives().stream()
                        .map(route -> describeEmcPlan(route, depth + 1)).toList())
                .toList().toString());
    }

    private void sendIngredients(CommandSender sender, com.aether.shop.plugin.emc.EmcCatalog emc,
                                 String key, String indent, java.util.Set<String> seen, int[] remaining) {
        if (remaining[0]-- <= 0 || !seen.add(key)) return;
        boolean atom = emc.graph().atoms().containsKey(key);
        boolean derived = !atom && emc.graph().plans().containsKey(key);
        String badgeKey = atom ? "emc.badge-atom" : (derived ? "emc.badge-derived" : "emc.badge-missing");
        var line = messages.renderArgs(sender, "emc.need-node",
                "indent", indent,
                "badge", messages.render(sender, badgeKey),
                "key", key);
        if (!atom && !derived && emc.items().containsKey(key) && key.matches("[a-z0-9_.:/-]+")) {
            line = line.clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/ashop emc add " + key));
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

    private int emcBlacklist(CommandSender sender, String raw, boolean add) {
        String explicit = raw.startsWith("recipe/") ? "recipes" : raw.startsWith("item/") ? "items" : null;
        String key = normalizeEmcKey(explicit == null ? raw : raw.substring(raw.indexOf('/') + 1));
        if (key == null) return 0;
        var emc = market.emc();
        var path = plugin.getDataFolder().toPath().resolve("config.yml");
        return updateEmcYamlAsync(sender, path, yaml -> {
            String target = explicit;
            if (target == null) {
                if (!add) {
                    if (yaml.getStringList("emc-mode.blacklist-recipes").contains(key)) target = "recipes";
                    else target = "items";
                } else {
                    target = emc != null && emc.graph().incoming().values().stream()
                            .flatMap(List::stream).anyMatch(recipe -> recipe.key().equals(key)) ? "recipes" : "items";
                }
            }
            String setting = "emc-mode.blacklist-" + target;
            var list = new java.util.TreeSet<>(yaml.getStringList(setting));
            if (add) list.add(key); else list.remove(key);
            yaml.set(setting, List.copyOf(list));
        });
    }

    private int emcOverride(CommandSender sender, String raw, String side, boolean allow) {
        String key = normalizeEmcKey(raw);
        if (key == null) return 0;
        var file = plugin.getDataFolder().toPath().resolve("settings/emc_overrides.yml");
        com.aether.shop.plugin.emc.EmcOverridesStore.updateAsync(file,
                yaml -> yaml.set(com.aether.shop.plugin.emc.EmcOverridesStore.path("derived-overrides", key, "can-" + side), allow),
                () -> {
                    reloadCallback.run();
                    messages.sendArgs(sender, "emc.override-updated", "key", key, "side", side, "allow", allow);
                },
                plugin.getLogger());
        return 1;
    }

    private int updateEmcYamlAsync(CommandSender sender, java.nio.file.Path file,
                                   java.util.function.Consumer<org.bukkit.configuration.file.YamlConfiguration> change) {
        Thread.startVirtualThread(() -> {
            var yaml = new org.bukkit.configuration.file.YamlConfiguration();
            try {
                if (java.nio.file.Files.exists(file)) yaml.load(file.toFile());
                change.accept(yaml);
                yaml.save(file.toFile());
                reloadCallback.run();
                messages.send(sender, "emc.config-saved");
            } catch (java.io.IOException | org.bukkit.configuration.InvalidConfigurationException ex) {
                messages.sendArgs(sender, "emc.config-save-failed",
                        "error", ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName());
            }
        });
        return 1;
    }

    private static String normalizeEmcKey(String key) {
        key = key.toLowerCase(Locale.ROOT);
        if (!key.matches("[a-z0-9_.-]+(?::[a-z0-9_./-]+){0,2}")) return null;
        return key.contains(":") ? key : "minecraft:" + key;
    }

    private void registerAdmin(Commands cmds) {
        cmds.register(Commands.literal("ashop")
                .requires(src -> src.getSender().hasPermission("aethershop.admin"))
                .executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) menus.openAdminWorkbench(p, null, "shops");
                    return 1;
                })
                .then(Commands.literal("admin")
                        .executes(ctx -> {
                            Player p = requirePlayer(ctx.getSource().getSender());
                            if (p != null) menus.openAdminWorkbench(p, null, "shops");
                            return 1;
                        })
                        .then(Commands.argument("shopId", StringArgumentType.word())
                                .suggests((ctx, b) -> {
                                    market.catalog().shops().keySet().forEach(b::suggest);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> {
                                    Player p = requirePlayer(ctx.getSource().getSender());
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
                                    Player p = requirePlayer(ctx.getSource().getSender());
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
                    Player p = requirePlayer(ctx.getSource().getSender());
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
                .then(emcCommands())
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

    // ==================== Command Implementations ====================

    private void quickSellHand(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            messages.send(player, "shop.hold-item-to-sell");
            return;
        }
        ItemStack taken = hand.clone();
        player.getInventory().setItemInMainHand(null);
        List<ItemStack> unsold = new ArrayList<>();
        var summary = pipeline.settleStagedSell(player, TxChannel.QUICK_SELL, List.of(taken), unsold);
        for (ItemStack rem : unsold) {
            int ov = InventoryOps.giveOrOverflow(player.getInventory(), rem.asOne(), rem.getAmount());
            if (ov > 0) escrow.depositItem(player.getUniqueId(), rem.asOne(), ov, "QUICK_SELL_UNSOLD");
        }
        sendQuickSellMessage(player, summary);
    }

    private void quickSellInventory(Player player) {
        var inv = player.getInventory();
        List<ItemStack> taken = new ArrayList<>();
        for (int i = 0; i < 36; i++) {
            ItemStack s = inv.getItem(i);
            if (s == null || s.getType().isAir()) continue;
            if (market.catalog().findMatching(s).stream().anyMatch(ShopDsl.ProductSpec::canSell)
                    || buyOrders.bestUnitPriceMinor(BuyOrderService.canonicalOrderSignature(s)) > 0L) {
                taken.add(s.clone());
                inv.setItem(i, null);
            }
        }
        if (taken.isEmpty()) {
            messages.send(player, "shop.quick-sell-empty");
            return;
        }
        List<ItemStack> unsold = new ArrayList<>();
        var summary = pipeline.settleStagedSell(player, TxChannel.QUICK_SELL, taken, unsold);
        for (ItemStack rem : unsold) {
            int ov = InventoryOps.giveOrOverflow(player.getInventory(), rem.asOne(), rem.getAmount());
            if (ov > 0) escrow.depositItem(player.getUniqueId(), rem.asOne(), ov, "QUICK_SELL_UNSOLD");
        }
        sendQuickSellMessage(player, summary);
    }

    private void sendQuickSellMessage(Player player, TransactionPipeline.QuickSellSummary summary) {
        if (summary.soldItems() <= 0) {
            messages.send(player, "shop.quick-sell-failed");
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        StringBuilder sb = new StringBuilder();
        for (var e : summary.payouts().entrySet()) {
            if (!sb.isEmpty()) sb.append(" <dark_gray>+ ");
            CurrencySpec spec = ledger != null ? ledger.currencies().find(e.getKey().key()).orElse(null) : null;
            String sym = spec != null ? spec.symbol() : "";
            int scale = spec != null ? spec.scale() : 2;
            sb.append("<gold>").append(sym).append(MoneyMath128.formatMinor(e.getValue(), scale));
        }
        String bo = summary.buyOrderItems() > 0
                ? messages.raw(player, "shop.quick-sell-bo-note").replace("{bo_count}", String.valueOf(summary.buyOrderItems()))
                : "";
        messages.sendArgs(player, "shop.quick-sell-done",
                "count", summary.soldItems(),
                TagArgs.parsed("payout", sb.toString()),
                TagArgs.parsed("bo_note", bo));
    }

    private void createAuctionFromCmd(Player player, String priceRaw, String buyoutRaw, int hours) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(null);
        if (primary == null) return;
        var pOpt = ShopMath.parsePriceMinor(priceRaw, primary.scale());
        if (pOpt.isEmpty() || pOpt.getAsLong() <= 0L) {
            messages.sendArgs(player, "auction.invalid-price", "input", priceRaw);
            return;
        }
        int mode = buyoutRaw != null ? AuctionHouseService.MODE_BID : AuctionHouseService.MODE_BIN;
        long buyoutMinor = 0L;
        if (buyoutRaw != null && !"none".equalsIgnoreCase(buyoutRaw) && !"0".equals(buyoutRaw)) {
            var bOpt = ShopMath.parsePriceMinor(buyoutRaw, primary.scale());
            if (bOpt.isEmpty() || bOpt.getAsLong() <= 0L) {
                messages.sendArgs(player, "auction.invalid-buyout", "input", buyoutRaw);
                return;
            }
            buyoutMinor = bOpt.getAsLong();
        }
        var res = auctions.createFromMainHand(player, mode, primary.id().key(), pOpt.getAsLong(), buyoutMinor, hours);
        if (res.success()) {
            messages.sendArgs(player, "auction.created-cmd",
                    "mode", messages.raw(player, mode == AuctionHouseService.MODE_BIN ? "auction.mode-bin" : "auction.mode-bid"),
                    "fee", primary.symbol() + MoneyMath128.formatMinor(res.taxMinor(), primary.scale()));
        } else {
            messages.sendArgs(player, "auction.create-failed", "code", res.code());
        }
    }

    private void createOrderFromCmd(Player player, String priceRaw, int qty, int hours) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            messages.send(player, "buyorder.hold-item");
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(null);
        if (primary == null) return;
        var pOpt = ShopMath.parsePriceMinor(priceRaw, primary.scale());
        if (pOpt.isEmpty() || pOpt.getAsLong() <= 0L) {
            messages.sendArgs(player, "buyorder.invalid-price", "input", priceRaw);
            return;
        }
        var res = buyOrders.createOrder(player.getUniqueId(), hand.asOne(), primary.id().key(),
                pOpt.getAsLong(), qty, hours, player.hasPermission("aethershop.admin"));
        if (res.success()) {
            messages.sendArgs(player, "buyorder.created",
                    "escrow", primary.symbol() + MoneyMath128.formatMinor(res.escrowMinor(), primary.scale()));
        } else {
            messages.sendArgs(player, "buyorder.create-failed", "code", res.code());
        }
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
                    com.aether.shop.engine.pricing.RotationWindow.parse("24h")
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

    private Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player p) return p;
        messages.send(sender, "common.player-only");
        return null;
    }
}
