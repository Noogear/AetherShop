package com.aether.shop.plugin.cmd;

import com.aether.command.AetherCommands;
import com.aether.command.annotation.Arg;
import com.aether.command.annotation.Command;
import com.aether.command.annotation.Sub;
import com.aether.command.argument.SuggestionSource;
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
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

/**
 * {@code aether-command} facade for the entire AetherShop ecosystem:
 * {@code /shop}, {@code /sell}, {@code /pshop}, {@code /ah}, {@code /order}, {@code /escrow}, {@code /ashop}.
 */
public final class ShopCommands implements AutoCloseable {
    private static final String OWNER = "aethershop";

    private final AetherCommands commands;
    private final MarketService market;
    private final PlayerShopService playerShops;
    private final EscrowService escrow;
    private final SellBasketService sellBasket;
    private final ShopMenus menus;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    private final PlayerTradeCommandHandler tradeHandler;
    private final AdminSubcommandHandler adminHandler;
    private final EmcSubcommandHandler emcHandler;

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
        Objects.requireNonNull(plugin, "plugin");
        this.commands = AetherCommands.create(plugin);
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
        this.emcHandler = new EmcSubcommandHandler(plugin, market, pipeline, menus, messages, ledgerSupplier, reloadCallback);
        this.adminHandler = new AdminSubcommandHandler(plugin, market, adminEditor, menus, messages, reloadCallback, this::requirePlayer);
    }

    public void register() {
        commands.registerSuggester(OWNER, "shops", SuggestionSource.strings(_ -> List.copyOf(market.catalog().shops().keySet())));
        commands.registerSuggester(OWNER, "pools", SuggestionSource.strings(_ -> List.copyOf(market.pools().keySet())));

        commands.register(OWNER, new ShopRoot());
        commands.register(OWNER, new SellRoot());
        commands.register(OWNER, new PShopRoot());
        commands.register(OWNER, new AuctionRoot());
        commands.register(OWNER, new OrderRoot());
        commands.register(OWNER, new EscrowRoot());

        commands.defineRootSlot(
                "ashop", "ashop", List.of("aethershop"),
                messages.raw("commands.desc.ashop", ""),
                "aethershop.admin", false, 8, OWNER, Map.of()
        );
        commands.attachToSlot("ashop", OWNER, adminHandler);
        commands.attachToSlot("ashop", OWNER, emcHandler);
        commands.attachToLifecycle();
    }

    @Override
    public void close() {
        commands.unregisterOwner(OWNER);
    }

    @Command(name = "shop", aliases = {"store", "market"}, permission = "aethershop.shop")
    public final class ShopRoot {
        @Sub("")
        public void open(CommandSender sender, @Arg(value = "shopId", optional = true, suggest = "shops") @Nullable String shopId) {
            Player p = requirePlayer(sender);
            if (p == null) return;
            if (shopId == null || shopId.isBlank()) menus.openHub(p);
            else menus.openServerShop(p, shopId);
        }

        @Sub("emc")
        public void emc(CommandSender sender) {
            if (sender instanceof Player p) menus.openServerShop(p, "emc");
        }

        @Sub("contracts")
        public void contracts(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openContracts(p);
        }

        @Sub("history")
        public void history(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openHistoryAndTrends(p, "history");
        }

        @Sub("trends")
        public void trends(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openHistoryAndTrends(p, "trends");
        }
    }

    @Command(name = "sell", aliases = {"sellgui"}, permission = "aethershop.sell")
    public final class SellRoot {
        @Sub("")
        public void open(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) sellBasket.open(p);
        }

        @Sub("basket")
        public void basket(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) sellBasket.open(p);
        }

        @Sub("hand")
        public void hand(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) tradeHandler.quickSellHand(p);
        }

        @Sub(value = "all", aliases = {"inv"})
        public void all(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) tradeHandler.quickSellInventory(p);
        }
    }

    @Command(name = "pshop", aliases = {"playershop", "chestshop"}, permission = "aethershop.pshop")
    public final class PShopRoot {
        @Sub("")
        public void open(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openPlayerShopBrowser(p, QueryFilterState.DEFAULT);
        }

        @Sub("browse")
        public void browse(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openPlayerShopBrowser(p, QueryFilterState.DEFAULT);
        }

        @Sub("list")
        public void list(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p == null) return;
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
        }
    }

    @Command(name = "ah", aliases = {"auction", "auctionhouse"}, permission = "aethershop.auction")
    public final class AuctionRoot {
        @Sub("")
        public void open(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openAuctionBrowser(p, QueryFilterState.DEFAULT, false);
        }

        @Sub("browse")
        public void browse(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openAuctionBrowser(p, QueryFilterState.DEFAULT, false);
        }

        @Sub("my")
        public void my(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openAuctionBrowser(p, QueryFilterState.DEFAULT, true);
        }

        @Sub("sell")
        public void sell(
                CommandSender sender,
                @Arg("price") String price,
                @Arg(value = "buyout", optional = true) @Nullable String buyout,
                @Arg(value = "hours", optional = true, min = 1, max = 168) @Nullable Integer hours
        ) {
            Player p = requirePlayer(sender);
            if (p != null) tradeHandler.createAuctionFromCmd(p, price, buyout, hours != null ? hours : 0);
        }
    }

    @Command(name = "order", aliases = {"buyorder", "bo"}, permission = "aethershop.order")
    public final class OrderRoot {
        @Sub("")
        public void open(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openBuyOrderBrowser(p, QueryFilterState.DEFAULT, false);
        }

        @Sub("browse")
        public void browse(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openBuyOrderBrowser(p, QueryFilterState.DEFAULT, false);
        }

        @Sub("my")
        public void my(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openBuyOrderBrowser(p, QueryFilterState.DEFAULT, true);
        }

        @Sub("create")
        public void create(
                CommandSender sender,
                @Arg("unitPrice") String unitPrice,
                @Arg(value = "qty", min = 1, max = 100_000) int qty,
                @Arg(value = "hours", optional = true, min = 1, max = 336) @Nullable Integer hours
        ) {
            Player p = requirePlayer(sender);
            if (p != null) tradeHandler.createOrderFromCmd(p, unitPrice, qty, hours != null ? hours : 0);
        }
    }

    @Command(name = "escrow", aliases = {"mailbox"}, permission = "aethershop.escrow")
    public final class EscrowRoot {
        @Sub("")
        public void open(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) menus.openEscrowMailbox(p);
        }

        @Sub("claim")
        public void claim(CommandSender sender) {
            Player p = requirePlayer(sender);
            if (p != null) {
                var out = escrow.claimAll(p, ledgerSupplier.get());
                messages.sendArgs(p, "escrow.claimed-all",
                        "items", out.claimedItems(),
                        "currencies", out.claimedCurrenciesCount(),
                        "remaining", out.remainingEntries());
            }
        }
    }

    private @Nullable Player requirePlayer(CommandSender sender) {
        if (sender instanceof Player p) return p;
        messages.send(sender, "common.player-only");
        return null;
    }
}
