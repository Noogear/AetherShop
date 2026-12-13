package com.aether.shop.plugin.cmd;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.item.InventoryOps;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.tx.TransactionPipeline;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.text.TagArgs;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * Executes player trade CLI actions invoked by {@link ShopCommands}: quick-sell hand/inventory,
 * {@code /ah sell}, and {@code /order create}.
 */
final class PlayerTradeCommandHandler {

    private final MarketService market;
    private final TransactionPipeline pipeline;
    private final AuctionHouseService auctions;
    private final BuyOrderService buyOrders;
    private final EscrowService escrow;
    private final ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    PlayerTradeCommandHandler(
            MarketService market,
            TransactionPipeline pipeline,
            AuctionHouseService auctions,
            BuyOrderService buyOrders,
            EscrowService escrow,
            ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.market = market;
        this.pipeline = pipeline;
        this.auctions = auctions;
        this.buyOrders = buyOrders;
        this.escrow = escrow;
        this.messages = messages;
        this.ledgerSupplier = ledgerSupplier;
    }

    void quickSellHand(Player player) {
        ItemStack hand = player.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) {
            messages.send(player, "shop.hold-item-to-sell");
            return;
        }
        ItemStack taken = hand.clone();
        player.getInventory().setItemInMainHand(null);
        List<ItemStack> unsold = new ArrayList<>();
        var summary = pipeline.settleStagedSell(player, TxChannel.QUICK_SELL, List.of(taken), unsold);
        returnUnsold(player, unsold);
        sendQuickSellMessage(player, summary);
    }

    void quickSellInventory(Player player) {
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
        returnUnsold(player, unsold);
        sendQuickSellMessage(player, summary);
    }

    private void returnUnsold(Player player, List<ItemStack> unsold) {
        for (ItemStack rem : unsold) {
            int ov = InventoryOps.giveOrOverflow(player.getInventory(), rem.asOne(), rem.getAmount());
            if (ov > 0) escrow.depositItem(player.getUniqueId(), rem.asOne(), ov, "QUICK_SELL_UNSOLD");
        }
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

    void createAuctionFromCmd(Player player, String priceRaw, @Nullable String buyoutRaw, int hours) {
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

    void createOrderFromCmd(Player player, String priceRaw, int qty, int hours) {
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
}
