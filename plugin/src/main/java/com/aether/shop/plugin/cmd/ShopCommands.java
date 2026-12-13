package com.aether.shop.plugin.cmd;

import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.ui.AdminShopEditor;
import com.aether.shop.plugin.ui.SellBasketService;
import com.aether.shop.plugin.ui.ShopMenus;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import io.papermc.paper.command.brigadier.Commands;
import io.papermc.paper.plugin.lifecycle.event.types.LifecycleEvents;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * Paper 26.3 native Brigadier commands facade for the entire AetherShop ecosystem:
 * {@code /shop}, {@code /sell}, {@code /pshop}, {@code /ah}, {@code /order}, {@code /escrow}, {@code /ashop}.
 *
 * <p>Delegates trade execution to {@link PlayerTradeCommandHandler}, EMC commands to
 * {@link EmcSubcommandHandler}, and admin commands to {@link AdminSubcommandHandler}.
 */
@SuppressWarnings("UnstableApiUsage")
public final class ShopCommands {

    private final Plugin plugin;
    private final MarketService market;
    private final PlayerShopService playerShops;
    private final EscrowService escrow;
    private final SellBasketService sellBasket;
    private final ShopMenus menus;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    private final PlayerTradeCommandHandler tradeHandler;
    private final AdminSubcommandHandler adminHandler;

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
        Objects.requireNonNull(pipeline, "pipeline");
        this.playerShops = Objects.requireNonNull(playerShops, "playerShops");
        Objects.requireNonNull(auctions, "auctions");
        Objects.requireNonNull(buyOrders, "buyOrders");
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.sellBasket = Objects.requireNonNull(sellBasket, "sellBasket");
        Objects.requireNonNull(adminEditor, "adminEditor");
        this.menus = Objects.requireNonNull(menus, "menus");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        Objects.requireNonNull(reloadCallback, "reloadCallback");

        this.tradeHandler = new PlayerTradeCommandHandler(market, pipeline, auctions, buyOrders, escrow, messages, ledgerSupplier);
        var emcHandler = new EmcSubcommandHandler(plugin, market, pipeline, menus, messages, ledgerSupplier, reloadCallback);
        this.adminHandler = new AdminSubcommandHandler(plugin, market, adminEditor, menus, messages, emcHandler, reloadCallback, this::requirePlayer);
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
            adminHandler.register(cmds);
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
                    if (p != null) tradeHandler.quickSellHand(p);
                    return 1;
                }))
                .then(Commands.literal("all").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) tradeHandler.quickSellInventory(p);
                    return 1;
                }))
                .then(Commands.literal("inv").executes(ctx -> {
                    Player p = requirePlayer(ctx.getSource().getSender());
                    if (p != null) tradeHandler.quickSellInventory(p);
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
                                "price", EmcSubcommandHandler.formatCurrencyAmount(ledger, s.currencyKey(), s.unitPriceMinor()),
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
                                    if (p != null) tradeHandler.createAuctionFromCmd(p, StringArgumentType.getString(ctx, "price"), null, 0);
                                    return 1;
                                })
                                .then(Commands.argument("buyout", StringArgumentType.word())
                                        .executes(ctx -> {
                                            Player p = requirePlayer(ctx.getSource().getSender());
                                            if (p != null) tradeHandler.createAuctionFromCmd(p,
                                                    StringArgumentType.getString(ctx, "price"),
                                                    StringArgumentType.getString(ctx, "buyout"), 0);
                                            return 1;
                                        })
                                        .then(Commands.argument("hours", IntegerArgumentType.integer(1, 168))
                                                .executes(ctx -> {
                                                    Player p = requirePlayer(ctx.getSource().getSender());
                                                    if (p != null) tradeHandler.createAuctionFromCmd(p,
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
                                            if (p != null) tradeHandler.createOrderFromCmd(p,
                                                    StringArgumentType.getString(ctx, "unitPrice"),
                                                    IntegerArgumentType.getInteger(ctx, "qty"), 0);
                                            return 1;
                                        })
                                        .then(Commands.argument("hours", IntegerArgumentType.integer(1, 336))
                                                .executes(ctx -> {
                                                    Player p = requirePlayer(ctx.getSource().getSender());
                                                    if (p != null) tradeHandler.createOrderFromCmd(p,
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

    private Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player p) return p;
        messages.send(sender, "common.player-only");
        return null;
    }
}
