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
import com.aether.shop.plugin.ui.AdminShopEditor;
import com.aether.shop.plugin.ui.SellBasketService;
import com.aether.shop.plugin.ui.ShopMenus;
import com.aether.text.AetherText;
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
                .build(), "打开 AetherShop 经济交易中心", List.of("store", "market"));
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
                .build(), "打开出售回收篮或快捷出售物品", List.of("sellgui"));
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
                    p.sendMessage(AetherText.render("<green>你当前拥有 <white>" + list.size() + " <green>个箱子商店:"));
                    for (var s : list) {
                        p.sendMessage(AetherText.render(
                                "<dark_gray> - <white>" + s.shopId().toString().substring(0, 8)
                                + " <gray>@ " + s.world() + " (" + s.blockX() + "," + s.blockY() + "," + s.blockZ() + ")"
                                + " <gold>" + s.unitPriceMinor() + " <dark_gray>| 库存: " + s.cachedStock()
                        ));
                    }
                    return 1;
                }))
                .build(), "玩家箱子商店全服比价与管理", List.of("playershop", "chestshop"));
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
                .build(), "全服拍卖行 (BIN / 防狙击竞拍)", List.of("auction", "auctionhouse"));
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
                .build(), "玩家求购订单簿 (BuyOrders)", List.of("buyorder", "bo"));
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
                        p.sendMessage(AetherText.render(
                                "<green>✔ 已领取 <white>" + out.claimedItems() + " <green>件物品与 <white>"
                                + out.claimedCurrenciesCount() + " <green>笔资金（剩余: " + out.remainingEntries() + "）"
                        ));
                    }
                    return 1;
                }))
                .build(), "领取拍卖、求购与退还的托管物品/资金", List.of("mailbox"));
    }

    private com.mojang.brigadier.builder.LiteralArgumentBuilder<io.papermc.paper.command.brigadier.CommandSourceStack> emcCommands() {
        return Commands.literal("emc")
                .then(Commands.literal("status").executes(ctx -> {
                    var emc = market.emc();
                    if (emc == null) {
                        ctx.getSource().getSender().sendMessage(AetherText.render(
                                "<yellow>EMC 模式: <white>" + (market.config().emc().enabled() ? "正在后台加载..." : "已停用")));
                        return 1;
                    }
                    long custom = emc.products().keySet().stream().filter(key -> !key.startsWith("minecraft:")).count();
                    ctx.getSource().getSender().sendMessage(AetherText.render(
                            "<gradient:#38bdf8:#c084fc><bold>═══ EMC 动态配方图谱状态 ═══</bold></gradient>\n"
                            + "<gray>捕获配方: <white>" + emc.recipeCount()
                            + " <dark_gray>| <gray>基础原子: <green>" + emc.graph().atoms().size()
                            + " <dark_gray>| <gray>切边数: <yellow>" + emc.cutRecipes().size() + "\n"
                            + "<gray>自动衍生: <aqua>" + (emc.products().size() - custom) + " <gray>(原版) + <light_purple>" + custom + " <gray>(自定义)\n"
                            + "<gray>构建耗时: <white>" + String.format(Locale.ROOT, "%.2f ms", emc.buildNanos() / 1_000_000.0)
                            + " <dark_gray>| <gray>64位指纹: <white>" + Long.toUnsignedString(emc.fingerprint(), 16)));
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
                    ctx.getSource().getSender().sendMessage(AetherText.render("<aqua>✔ 已安排 EMC 全服合成表强制热重扫。"));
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
                                ctx.getSource().getSender().sendMessage("/ashop emc override <item> <buy|sell> <true|false>");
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
        sender.sendMessage(AetherText.render("<gradient:#38bdf8:#34d399><bold>═══ 缺失基础原子高杠杆推荐 · 第 " + page + " 页 ═══</bold></gradient>"));
        for (var row : advice.subList(start, Math.min(advice.size(), start + 10))) {
            var line = AetherText.render("<yellow>▸ <white>" + row.item()
                    + " <dark_gray>| <green>立即解锁 +" + row.unlocks().size()
                    + " <dark_gray>| <aqua>总关联 " + row.reach()
                    + " <dark_gray>· <gray>" + String.join("、", row.unlocks().stream().limit(5).toList()));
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
            sender.sendMessage(AetherText.render("<aqua><bold>▸ 依赖树反查: <white>" + key + " <dark_gray>(点击红色未上架项可直接上架)"));
            sendIngredients(sender, emc, key, "", new java.util.HashSet<>(), new int[]{60});
            return 1;
        }
        var product = emc.catalog().findProduct("emc", key);
        if (product == null) {
            sender.sendMessage(AetherText.render("<yellow>该物品当前没有自动衍生商品（可用 /ashop emc need " + key + " 查看缺失原子）。"));
            return 0;
        }
        sender.sendMessage(AetherText.render("<aqua><bold>═══ EMC 衍生品详情: <white>" + key + " <aqua>═══"));
        for (var plan : emc.products().get(key)) {
            sender.sendMessage(AetherText.render("<dark_gray>· <aqua>" + plan.source() + " <gray>→ <white>" + describeEmcPlan(plan, 1)));
        }
        var route = market.composition(product, System.currentTimeMillis());
        if (route != null) {
            sender.sendMessage(AetherText.render("<green>当前最优路径: <white>" + route.recipe() + " <gray>· " + route.units()));
        }
        if (sender instanceof Player player) {
            var ledger = ledgerSupplier.get();
            for (var side : com.aether.economy.pricing.PricingEngineSPI.TradeSide.values()) {
                var quote = pipeline.quoteServerProduct(product, side, TxChannel.MANUAL_GUI, player.getUniqueId(), 1, true);
                if (quote != null) {
                    String formatted = formatQuoteSummary(ledger, quote);
                    sender.sendMessage(AetherText.render((side == com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY
                            ? "<green>官服买价: <gold>" : "<yellow>官服回收: <gold>") + formatted));
                }
            }
        }
        sender.sendMessage(AetherText.render("<gray>购买条件: <yellow>" + product.buyConditionRaw()
                + " <dark_gray>| <gray>回收条件: <yellow>" + product.sellConditionRaw()));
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
        String badge = atom ? "<green>✔ [原子] " : (derived ? "<aqua>◈ [已衍生] " : "<red>✖ [缺失] ");
        var line = AetherText.render("<dark_gray>" + indent + badge + "<white>" + key);
        if (!atom && !derived && emc.items().containsKey(key) && key.matches("[a-z0-9_.:/-]+")) {
            line = line.clickEvent(net.kyori.adventure.text.event.ClickEvent.runCommand("/ashop emc add " + key));
        }
        sender.sendMessage(line);
        if (atom) return;
        for (var recipe : emc.graph().incoming().getOrDefault(key, List.of())) {
            if (remaining[0]-- <= 0) return;
            sender.sendMessage(AetherText.render("<dark_gray>" + indent + "  └ 配方: <gray>" + recipe.key()));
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
                    sender.sendMessage(AetherText.render("<green>✔ 已更新 <white>" + key + " <gray>(can-" + side + "=" + allow + ")<green>，正在重建 EMC 目录。"));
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
                sender.sendMessage(AetherText.render("<green>✔ EMC 配置已保存，正在热重建目录。"));
            } catch (java.io.IOException | org.bukkit.configuration.InvalidConfigurationException ex) {
                sender.sendMessage(AetherText.render("<red>✖ EMC 配置保存失败: <gray>" + ex.getMessage()));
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
                                            ctx.getSource().getSender().sendMessage(AetherText.render(ok
                                                    ? "<green>✔ 已将市场池 <aqua>" + pid + " <green>实时库存调整为 <gold>" + amt
                                                    : "<red>找不到市场池: " + pid));
                                            return 1;
                                        }))))
                .then(Commands.literal("reload").executes(ctx -> {
                    reloadCallback.run();
                    ctx.getSource().getSender().sendMessage(AetherText.render("<green>✔ AetherShop 配置与动态池已热重载。"));
                    return 1;
                }))
                .then(Commands.literal("edit").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) {
                        boolean on = adminEditor.toggleEditMode(p.getUniqueId());
                        p.sendMessage(AetherText.render(on
                                ? "<light_purple>✔ 已开启在线商店编辑模式！打开任意 /shop 点击商品即可通过 Paper Dialog 实时调参。"
                                : "<gray>已关闭在线商店编辑模式。"));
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
                .build(), "AetherShop 管理员工具 (重载/编辑/审计/模拟)", List.of("aethershop"));
    }

    // ==================== Command Implementations ====================

    private void quickSellHand(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            player.sendMessage(AetherText.render("<red>请手持要出售的物品。"));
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
            player.sendMessage(AetherText.render("<yellow>背包中没有可出售的物品。"));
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
            player.sendMessage(AetherText.render("<red>该物品当前不可出售或已达收购上限。"));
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
        String bo = summary.buyOrderItems() > 0 ? " <aqua>(含 " + summary.buyOrderItems() + " 件高价求购成交)" : "";
        player.sendMessage(AetherText.render("<green>✔ 快捷出售成功！共 <white>" + summary.soldItems() + " <green>件，实得 " + sb + bo));
    }

    private void createAuctionFromCmd(Player player, String priceRaw, String buyoutRaw, int hours) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(null);
        if (primary == null) return;
        var pOpt = ShopMath.parsePriceMinor(priceRaw, primary.scale());
        if (pOpt.isEmpty() || pOpt.getAsLong() <= 0L) {
            player.sendMessage(AetherText.render("<red>无效价格: " + priceRaw));
            return;
        }
        int mode = buyoutRaw != null ? AuctionHouseService.MODE_BID : AuctionHouseService.MODE_BIN;
        long buyoutMinor = 0L;
        if (buyoutRaw != null && !"none".equalsIgnoreCase(buyoutRaw) && !"0".equals(buyoutRaw)) {
            var bOpt = ShopMath.parsePriceMinor(buyoutRaw, primary.scale());
            if (bOpt.isEmpty() || bOpt.getAsLong() <= 0L) {
                player.sendMessage(AetherText.render("<red>无效秒杀价: " + buyoutRaw));
                return;
            }
            buyoutMinor = bOpt.getAsLong();
        }
        var res = auctions.createFromMainHand(player, mode, primary.id().key(), pOpt.getAsLong(), buyoutMinor, hours);
        if (res.success()) {
            player.sendMessage(AetherText.render(
                    "<green>✔ 上架拍卖成功！模式: <aqua>" + (mode == AuctionHouseService.MODE_BIN ? "一口价" : "竞拍")
                    + " <gray>| 上架手续费: <gold>" + primary.symbol() + MoneyMath128.formatMinor(res.taxMinor(), primary.scale())
            ));
        } else {
            player.sendMessage(AetherText.render("<red>✖ 上架失败: <gray>" + res.code()));
        }
    }

    private void createOrderFromCmd(Player player, String priceRaw, int qty, int hours) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            player.sendMessage(AetherText.render("<red>请手持要发布求购单的样本物品。"));
            return;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return;
        CurrencySpec primary = ledger.currencies().find(market.activeCurrencyId()).orElse(null);
        if (primary == null) return;
        var pOpt = ShopMath.parsePriceMinor(priceRaw, primary.scale());
        if (pOpt.isEmpty() || pOpt.getAsLong() <= 0L) {
            player.sendMessage(AetherText.render("<red>无效单价: " + priceRaw));
            return;
        }
        var res = buyOrders.createOrder(player.getUniqueId(), hand.asOne(), primary.id().key(),
                pOpt.getAsLong(), qty, hours, player.hasPermission("aethershop.admin"));
        if (res.success()) {
            player.sendMessage(AetherText.render(
                    "<green>✔ 求购单发布成功！已托管担保资金 <gold>" + primary.symbol()
                    + MoneyMath128.formatMinor(res.escrowMinor(), primary.scale())
            ));
        } else {
            player.sendMessage(AetherText.render("<red>✖ 发布求购单失败: <gray>" + res.code()));
        }
    }

    private void runSimulationAsync(CommandSender sender, int days, int players) {
        sender.sendMessage(AetherText.render("<aqua>⏳ 正在后台执行 " + days + " 天 / " + players + " 人单方块经济压力模拟..."));
        List<EconomySimulator.SimPoolConfig> simPools = new ArrayList<>();
        for (var def : market.catalog().pools().values()) {
            simPools.add(new EconomySimulator.SimPoolConfig(def.spec(), 80.0, 240.0, 320.0, 25.0));
        }
        if (simPools.isEmpty()) {
            sender.sendMessage(AetherText.render("<red>当前没有配置流动性池可供模拟。"));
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
            sender.sendMessage(AetherText.render(
                    "<gradient:#38bdf8:#34d399><bold>═══ " + days + " 天经济压力测试报告 (" + players + "人) ═══</bold></gradient>\n"
                    + "<gray>印钞/回收比: <white>" + String.format(Locale.ROOT, "%.3f", report.faucetSinkRatio())
                    + " <dark_gray>| <gray>日均净发行: <white>" + String.format(Locale.ROOT, "%.1f", report.avgDailyNetMintMajor()) + "\n"
                    + "<gray>总发行 (Faucet): <green>" + MoneyMath128.formatMinor(report.totalFaucetMinor().longValue(), 2)
                    + " <dark_gray>| <gray>总回收 (Sink): <red>" + MoneyMath128.formatMinor(report.totalSinkMinor().longValue(), 2)
                    + " <dark_gray>| <gray>预警数: " + (report.warnings().isEmpty() ? "<green>0" : "<yellow>" + report.warnings().size())
            ));
        });
    }

    private void applyPromoCmd(CommandSender sender, String poolId, int pct, int hours) {
        if (market.pool(poolId) == null) {
            sender.sendMessage(AetherText.render("<red>找不到市场池: <white>" + poolId));
            return;
        }
        if (pct <= 0) {
            market.clearPoolPromotion(poolId);
            sender.sendMessage(AetherText.render("<gray>已关闭市场池 <aqua>" + poolId + " <gray>的限时促销。"));
        } else {
            market.setPoolPromotion(poolId, pct / 100.0, hours * 3_600_000L, "限时特惠");
            sender.sendMessage(AetherText.render("<light_purple>✦ 已为市场池 <aqua>" + poolId + " <light_purple>开启 <gold>-" + pct + "% <light_purple>促销（卖价已同步防套利钳制）！"));
        }
    }

    private static Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player p) return p;
        sender.sendMessage(AetherText.render("<red>该指令仅限玩家执行。"));
        return null;
    }
}
