package com.aether.shop.plugin.tx;

import com.aether.action.EvalContext;
import com.aether.action.ReactionPlan;
import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.ExpenseRequest;
import com.aether.economy.ledger.FundingPolicy;
import com.aether.economy.ledger.IncomeRequest;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.RoutedTransferReceipt;
import com.aether.economy.ledger.RoutingPlan;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.CommittedLine;
import com.aether.economy.pricing.PricingEngineSPI.TradeCommit;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.item.InventoryOps;
import com.aether.shop.api.event.PostShopTradeEvent;
import com.aether.shop.api.event.PreShopTradeEvent;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.model.TradeResult;
import com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.storage.EscrowService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/**
 * Executes 2PC locked BUY and SELL settlements (including multi-currency composite atomic settlement
 * and full-inventory {@link EscrowService} overflow routing) for {@link TransactionPipeline}.
 */
final class ServerShopSettlementOps {

    private final MarketService market;
    private final EscrowService escrow;
    private final ServerShopQuoter quoter;

    ServerShopSettlementOps(MarketService market, EscrowService escrow, ServerShopQuoter quoter) {
        this.market = market;
        this.escrow = escrow;
        this.quoter = quoter;
    }

    TradeResult executeBuyLocked(Player player, ShopDsl.ProductSpec prod, TxChannel channel, int quantity, EconomyLedgerService ledger) {
        long nowMs = System.currentTimeMillis();
        UUID pid = player.getUniqueId();
        ProgressionSnapshot prog = market.progression().snapshotOrDefault(pid);

        if (!quoter.checkConditions(player, prod, true, prog, nowMs)) {
            quoter.runPlan(player, prod.failActions().getOrDefault("CONDITION_FAILED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.BUY, channel, quantity, null, 0);
            return TradeResult.fail("CONDITION_FAILED", null, quoter.failReason(player, "shop.fail.condition-failed"));
        }
        if (!quoter.checkLimits(pid, prod, true, quantity, nowMs)) {
            quoter.runPlan(player, prod.failActions().getOrDefault("LIMIT_REACHED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.BUY, channel, quantity, null, 0);
            return TradeResult.fail("LIMIT_REACHED", null, quoter.failReason(player, "shop.fail.buy-limit"));
        }

        long quoteEpoch = market.priceEpoch();
        TradeQuote quote = quoter.quoteServerProduct(prod, TradeSide.BUY, channel, pid, quantity, false);
        if (quote == null) {
            return TradeResult.fail("UNAVAILABLE", null, quoter.failReason(player, "shop.fail.cannot-buy"));
        }
        if (Bukkit.getServer() != null) {
            PreShopTradeEvent pre = new PreShopTradeEvent(player, quote);
            Bukkit.getPluginManager().callEvent(pre);
            if (pre.isCancelled()) return TradeResult.fail("CANCELLED", quote, pre.getCancelReason());
            if (pre.getPriceMultiplier() != 1.0) quote = quote.withPriceMultiplier(pre.getPriceMultiplier());
        }
        if ("emc".equals(prod.shopId()) && quoteEpoch != market.priceEpoch()) {
            return TradeResult.fail("BUSY", quote, quoter.failReason(player, "shop.fail.market-changed"));
        }

        List<InventoryOps.TakeReceipt> takenBarters = new ArrayList<>();
        List<ServerShopQuoter.CurrencyCharge> currencyCharges = new ArrayList<>();
        List<ReactionPlan> entryPlans = new ArrayList<>();
        List<ShopDsl.TradeEntry> activeBuyEntries = quoter.selectBuyEntries(player, prod, pid, quantity, nowMs, ledger);
        quoter.collectBuyCosts(prod, activeBuyEntries, quote, pid, quantity, nowMs, ledger, currencyCharges);

        for (ShopDsl.TradeEntry entry : activeBuyEntries) {
            if (entry instanceof ShopDsl.ItemEntry ie) {
                var take = InventoryOps.takeMatching(player.getInventory(), ie.signature(), ie.amount() * quantity, false);
                if (!take.success()) {
                    for (var prev : takenBarters) prev.rollback(player.getInventory());
                    quoter.runPlan(player, prod.failActions().getOrDefault("INSUFFICIENT_ITEMS", ReactionPlan.EMPTY),
                            prod, prog, nowMs, TradeSide.BUY, channel, quantity, quote, 0);
                    return TradeResult.fail("INSUFFICIENT_ITEMS", quote, quoter.failReason(player, "shop.fail.missing-barter"));
                }
                takenBarters.add(take);
            } else if (entry instanceof ShopDsl.ActionEntry ae && !ae.actions().isEmpty()) {
                entryPlans.add(ae.actions());
            }
        }

        if (!quote.currencyLegs().isEmpty() && !settleComposite(ledger, quote, pid)) {
            for (var receipt : takenBarters) receipt.rollback(player.getInventory());
            return TradeResult.fail("INSUFFICIENT_FUNDS", quote, quoter.failReason(player, "shop.fail.mixed-currency-debit"));
        }
        List<ServerShopQuoter.CurrencyCharge> charged = new ArrayList<>();
        for (ServerShopQuoter.CurrencyCharge ch : currencyCharges) {
            if (ch.amountMinor() <= 0L) continue;
            RoutedTransferReceipt receipt = ledger.routeExpense(new ExpenseRequest(
                    UUID.randomUUID(), channel, "AetherShop", ch.currency(),
                    pid, pid, null, null, ch.amountMinor(), FundingPolicy.TREASURY_FIRST,
                    true, AccountId.taxSink(channel == TxChannel.BLACK_MARKET ? "black_market" : "server_shop"),
                    false, "buy:" + prod.qualifiedId()
            ));
            if (!receipt.success()) {
                for (ServerShopQuoter.CurrencyCharge prev : charged) {
                    ledger.routeIncome(new IncomeRequest(
                            UUID.randomUUID(), TxChannel.REFUND, "AetherShop", prev.currency(),
                            pid, pid, null, null, prev.amountMinor(), AccountId.systemMint("shop_rollback"),
                            false, "rollback:" + prod.qualifiedId()
                    ));
                }
                for (var prev : takenBarters) prev.rollback(player.getInventory());
                quoter.runPlan(player, prod.failActions().getOrDefault("INSUFFICIENT_FUNDS", ReactionPlan.EMPTY),
                        prod, prog, nowMs, TradeSide.BUY, channel, quantity, quote, 0);
                return TradeResult.fail("INSUFFICIENT_FUNDS", quote, quoter.failReason(player, "shop.fail.insufficient-funds"));
            }
            charged.add(ch);
        }

        int escrowed = 0;
        if (prod.giveItem()) {
            ItemStack granted = prod.displayItem().createStack();
            int totalGrant = granted.getAmount() * quantity;
            escrowed = InventoryOps.giveOrOverflow(player.getInventory(), granted.asOne(), totalGrant);
            if (escrowed > 0) escrow.depositItem(pid, granted.asOne(), escrowed, "SHOP_OVERFLOW");
        }

        if (market.dynamic(prod)) {
            market.commitTrade(new TradeCommit(quote.quoteId(), TradeSide.BUY, channel, pid, List.of(
                    new CommittedLine(prod.qualifiedId(), quantity, quote.grossMinor(), quote.netMinor(), null, 0L)
            )));
        }
        long serverReset = market.resolveResetAtMs(prod.limits().server().resetSpec(), prod.shopId(), nowMs);
        long playerReset = market.resolveResetAtMs(prod.limits().player().resetSpec(), prod.shopId(), nowMs);
        market.incrementLimit(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), quantity, 0L, serverReset, nowMs);
        market.incrementLimit(pid.toString(), prod.qualifiedId(), quantity, 0L, playerReset, nowMs);

        if (!entryPlans.isEmpty() || !prod.onBuyActions().isEmpty()) {
            EvalContext actionCtx = quoter.buildEvalContext(player, prod, prog, nowMs, TradeSide.BUY, channel, quantity, quote, escrowed);
            for (ReactionPlan plan : entryPlans) plan.execute(actionCtx);
            if (!prod.onBuyActions().isEmpty()) prod.onBuyActions().execute(actionCtx);
        }
        TradeResult result = TradeResult.ok(quote, quantity, escrowed);
        if (Bukkit.getServer() != null) Bukkit.getPluginManager().callEvent(new PostShopTradeEvent(player, result));
        return result;
    }

    TradeResult executeSellLocked(Player player, ShopDsl.ProductSpec prod, TxChannel channel, int quantity, EconomyLedgerService ledger) {
        long nowMs = System.currentTimeMillis();
        UUID pid = player.getUniqueId();
        ProgressionSnapshot prog = market.progression().snapshotOrDefault(pid);

        if (!quoter.checkConditions(player, prod, false, prog, nowMs)) {
            quoter.runPlan(player, prod.failActions().getOrDefault("CONDITION_FAILED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.SELL, channel, quantity, null, 0);
            return TradeResult.fail("CONDITION_FAILED", null, quoter.failReason(player, "shop.fail.condition-failed"));
        }
        if (!quoter.checkLimits(pid, prod, false, quantity, nowMs)) {
            quoter.runPlan(player, prod.failActions().getOrDefault("LIMIT_REACHED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.SELL, channel, quantity, null, 0);
            return TradeResult.fail("LIMIT_REACHED", null, quoter.failReason(player, "shop.fail.sell-limit"));
        }

        long quoteEpoch = market.priceEpoch();
        TradeQuote quote = quoter.quoteServerProduct(prod, TradeSide.SELL, channel, pid, quantity, false);
        if (quote == null || (quote.netMinor() <= 0L && quote.overflowMinor() <= 0L)) {
            return TradeResult.fail("UNSELLABLE", null, quoter.failReason(player, "shop.fail.unsellable"));
        }
        if (Bukkit.getServer() != null) {
            PreShopTradeEvent pre = new PreShopTradeEvent(player, quote);
            Bukkit.getPluginManager().callEvent(pre);
            if (pre.isCancelled()) return TradeResult.fail("CANCELLED", quote, pre.getCancelReason());
            if (pre.getPriceMultiplier() != 1.0) quote = quote.withPriceMultiplier(pre.getPriceMultiplier());
        }
        if ("emc".equals(prod.shopId()) && quoteEpoch != market.priceEpoch()) {
            return TradeResult.fail("BUSY", quote, quoter.failReason(player, "shop.fail.market-changed"));
        }

        var take = InventoryOps.takeMatching(player.getInventory(), prod.displayItem().signature(), quantity, false);
        if (!take.success()) {
            quoter.runPlan(player, prod.failActions().getOrDefault("INSUFFICIENT_ITEMS", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.SELL, channel, quantity, quote, 0);
            return TradeResult.fail("INSUFFICIENT_ITEMS", quote, quoter.failReason(player, "shop.fail.insufficient-items"));
        }

        if (!quote.currencyLegs().isEmpty()) {
            if (!settleComposite(ledger, quote, pid)) {
                take.rollback(player.getInventory());
                return TradeResult.fail("PAYOUT_FAILED", quote, quoter.failReason(player, "shop.fail.mixed-currency-credit"));
            }
        } else {
            if (quote.netMinor() > 0L) {
                var res = ledger.routeIncome(new IncomeRequest(
                        UUID.randomUUID(), channel, "AetherShop", quote.currency(),
                        pid, pid, null, null, quote.netMinor(), AccountId.systemMint("server_shop"),
                        false, "sell:" + prod.qualifiedId()
                ));
                if (!res.success()) {
                    take.rollback(player.getInventory());
                    return TradeResult.fail("PAYOUT_FAILED", quote, quoter.failReason(player, "shop.fail.payout-failed"));
                }
            }
            if (quote.overflowCurrency() != null && quote.overflowMinor() > 0L) {
                ledger.routeIncome(new IncomeRequest(
                        UUID.randomUUID(), channel, "AetherShop", quote.overflowCurrency(),
                        pid, pid, null, null, quote.overflowMinor(), AccountId.systemMint("server_shop_overflow"),
                        false, "sell_overflow:" + prod.qualifiedId()
                ));
            }
        }

        grantExtraSellRewards(player, prod, prog, nowMs, channel, quantity, quote);

        if (market.dynamic(prod)) {
            market.commitTrade(new TradeCommit(quote.quoteId(), TradeSide.SELL, channel, pid, List.of(
                    new CommittedLine(prod.qualifiedId(), quantity, quote.grossMinor(), quote.netMinor(),
                            quote.overflowCurrency(), quote.overflowMinor())
            )));
        }
        long serverReset = market.resolveResetAtMs(prod.limits().server().resetSpec(), prod.shopId(), nowMs);
        long playerReset = market.resolveResetAtMs(prod.limits().player().resetSpec(), prod.shopId(), nowMs);
        market.incrementLimit(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), 0L, quantity, serverReset, nowMs);
        market.incrementLimit(pid.toString(), prod.qualifiedId(), 0L, quantity, playerReset, nowMs);

        quoter.runPlan(player, prod.onSellActions(), prod, prog, nowMs, TradeSide.SELL, channel, quantity, quote, 0);
        TradeResult result = TradeResult.ok(quote, quantity, 0);
        if (Bukkit.getServer() != null) Bukkit.getPluginManager().callEvent(new PostShopTradeEvent(player, result));
        return result;
    }

    private void grantExtraSellRewards(
            Player player, ShopDsl.ProductSpec prod, ProgressionSnapshot prog,
            long nowMs, TxChannel channel, int quantity, TradeQuote quote
    ) {
        if (prod.sellRewards().isEmpty()) return;
        List<ShopDsl.TradeEntry> rewardEntries = switch (prod.sellRewards().mode()) {
            case ALL -> prod.sellRewards().entries();
            case ANY -> List.of(prod.sellRewards().entries().getFirst());
            case WEIGHTED_RANDOM -> {
                var picked = prod.sellRewards().pickWeightedRandom();
                yield picked != null ? List.of(picked) : List.of();
            }
        };
        for (ShopDsl.TradeEntry re : rewardEntries) {
            if (re instanceof ShopDsl.ItemEntry ie) {
                ItemStack bonus = ie.createStack();
                int ov = InventoryOps.giveOrOverflow(player.getInventory(), bonus.asOne(), ie.amount() * quantity);
                if (ov > 0) escrow.depositItem(player.getUniqueId(), bonus.asOne(), ov, "SHOP_SELL_BONUS");
            } else if (re instanceof ShopDsl.ActionEntry ae) {
                quoter.runPlan(player, ae.actions(), prod, prog, nowMs, TradeSide.SELL, channel, quantity, quote, 0);
            }
        }
    }

    boolean settleComposite(EconomyLedgerService ledger, TradeQuote quote, UUID player) {
        List<LedgerLeg> legs = new ArrayList<>();
        List<Runnable> callbacks = new ArrayList<>();
        var policy = ledger.routingPolicy();
        UUID tx = UUID.randomUUID();
        boolean buy = quote.side() == TradeSide.BUY;
        String note = (buy ? "buy:" : "sell:") + quote.productId();
        var system = buy ? AccountId.taxSink("server_shop") : AccountId.systemMint("server_shop");
        var wallet = AccountId.player(player);
        for (var currency : quote.currencyLegs().entrySet()) {
            var id = currency.getKey();
            long amount = currency.getValue();
            if (amount <= 0) continue;
            if (policy == null) {
                legs.add(new LedgerLeg(wallet, id, buy ? -amount : amount, buy, ledger.currencies().require(id).maxBalanceMinor()));
                legs.add(new LedgerLeg(system, id, buy ? amount : -amount, false, Long.MAX_VALUE));
                continue;
            }
            RoutingPlan plan = buy
                    ? policy.planExpense(new ExpenseRequest(tx, quote.channel(), "AetherShop", id,
                    player, player, null, null, amount, FundingPolicy.TREASURY_FIRST, true, system, false, note), ledger)
                    : policy.planIncome(new IncomeRequest(tx, quote.channel(), "AetherShop", id, player, player,
                    null, null, amount, system, false, note), ledger);
            if (!plan.allowed()) return false;
            legs.addAll(plan.legs());
            if (plan.onCommitted() != null) callbacks.add(plan.onCommitted());
        }
        if (legs.isEmpty()) return true;
        if (!ledger.executeAtomic(new MultiLegTransfer(tx, quote.channel(), "AetherShop", player, legs, false, note)).success()) {
            return false;
        }
        callbacks.forEach(Runnable::run);
        return true;
    }
}
