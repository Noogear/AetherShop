package com.aether.shop.plugin.tx;

import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.IncomeRequest;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.CommittedLine;
import com.aether.economy.pricing.PricingEngineSPI.MarginalItem;
import com.aether.economy.pricing.PricingEngineSPI.TradeCommit;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.item.ItemSignature;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Batch-settles staged item stacks (used by Sell Basket and {@code /sell hand|all|inv}),
 * prioritizing higher-paying player {@link BuyOrderService} bids before dynamic ServerShop pools.
 */
final class StagedSellSettler {

    private final MarketService market;
    private final ServerShopQuoter quoter;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final Supplier<@Nullable BuyOrderService> buyOrderSupplier;

    StagedSellSettler(
            MarketService market,
            ServerShopQuoter quoter,
            Supplier<EconomyLedgerService> ledgerSupplier,
            Supplier<@Nullable BuyOrderService> buyOrderSupplier
    ) {
        this.market = market;
        this.quoter = quoter;
        this.ledgerSupplier = ledgerSupplier;
        this.buyOrderSupplier = buyOrderSupplier;
    }

    TransactionPipeline.QuickSellSummary settleStagedSell(
            Player player,
            TxChannel channel,
            List<ItemStack> takenStacks,
            List<ItemStack> unsoldOut
    ) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null || takenStacks.isEmpty()) {
            unsoldOut.addAll(takenStacks);
            return new TransactionPipeline.QuickSellSummary(0, 0, Map.of());
        }
        UUID pid = player.getUniqueId();
        Map<CurrencyId, Long> payouts = new LinkedHashMap<>();
        List<ItemStack> remainingForServer = new ArrayList<>(takenStacks.size());
        int buyOrderItems = routeToBuyOrders(pid, takenStacks, remainingForServer, payouts);

        List<MarginalItem> batchItems = new ArrayList<>(remainingForServer.size());
        for (int i = 0; i < remainingForServer.size(); i++) {
            ItemStack s = remainingForServer.get(i);
            if (s != null && !s.getType().isAir() && s.getAmount() > 0) {
                batchItems.add(new MarginalItem(i, s.asOne(), s.getAmount()));
            }
        }
        int totalSold = buyOrderItems;
        if (!batchItems.isEmpty()) {
            var quote = market.quoteBatch(TradeSide.SELL, channel, pid, batchItems);
            boolean[] soldSlots = new boolean[remainingForServer.size()];
            List<CommittedLine> commits = new ArrayList<>();
            Map<CurrencyId, Long> serverPayouts = new LinkedHashMap<>();

            for (var line : quote.lines()) {
                if (line.acceptedQty() <= 0 || (line.netMinor() <= 0L && line.overflowMinor() <= 0L)) continue;
                soldSlots[line.slot()] = true;
                totalSold += line.acceptedQty();
                if (line.netMinor() > 0L) {
                    serverPayouts.merge(line.currency(), line.netMinor(), Long::sum);
                    payouts.merge(line.currency(), line.netMinor(), Long::sum);
                }
                if (line.overflowCurrency() != null && line.overflowMinor() > 0L) {
                    serverPayouts.merge(line.overflowCurrency(), line.overflowMinor(), Long::sum);
                    payouts.merge(line.overflowCurrency(), line.overflowMinor(), Long::sum);
                }
                commits.add(new CommittedLine(line.productOrPoolKey(), line.acceptedQty(),
                        line.grossMinor(), line.netMinor(), line.overflowCurrency(), line.overflowMinor()));
            }

            for (int i = 0; i < remainingForServer.size(); i++) {
                if (!soldSlots[i]) unsoldOut.add(remainingForServer.get(i));
            }
            if (!serverPayouts.isEmpty()) {
                for (var e : serverPayouts.entrySet()) {
                    ledger.routeIncome(new IncomeRequest(
                            UUID.randomUUID(), channel, "AetherShop", e.getKey(),
                            pid, pid, null, null, e.getValue(), AccountId.systemMint("quick_sell"),
                            false, "quick_sell"
                    ));
                }
                market.commitTrade(new TradeCommit(quote.quoteId(), TradeSide.SELL, channel, pid, commits));
                long nowMs = System.currentTimeMillis();
                ProgressionSnapshot prog = market.progression().snapshotOrDefault(pid);
                for (var line : quote.lines()) {
                    if (line.acceptedQty() <= 0 || (line.netMinor() <= 0L && line.overflowMinor() <= 0L)) continue;
                    ShopDsl.ProductSpec soldProd = findQualifiedProduct(line.productOrPoolKey());
                    if (soldProd == null || soldProd.onSellActions().isEmpty()) continue;
                    TradeQuote synthetic = new TradeQuote(
                            quote.quoteId(), soldProd.shopId(), soldProd.productId(), soldProd.liquidityPoolId(),
                            TradeSide.SELL, channel, pid, line.acceptedQty(), line.currency(),
                            line.grossMinor(), line.channelTaxMinor(), line.netMinor(),
                            line.overflowCurrency(), line.overflowMinor(), 0L, 0L, false
                    );
                    quoter.runPlan(player, soldProd.onSellActions(), soldProd, prog, nowMs,
                            TradeSide.SELL, channel, line.acceptedQty(), synthetic, 0);
                }
            }
        }
        return new TransactionPipeline.QuickSellSummary(totalSold, buyOrderItems, Map.copyOf(payouts));
    }

    private int routeToBuyOrders(
            UUID pid, List<ItemStack> takenStacks, List<ItemStack> remainingForServer, Map<CurrencyId, Long> payouts
    ) {
        BuyOrderService bo = buyOrderSupplier.get();
        if (bo == null || !market.config().sellBasketPreferBuyOrders()) {
            remainingForServer.addAll(takenStacks);
            return 0;
        }
        int buyOrderItems = 0;
        for (ItemStack s : takenStacks) {
            if (s == null || s.getType().isAir() || s.getAmount() <= 0) continue;
            ItemSignature boSig = BuyOrderService.canonicalOrderSignature(s);
            long bestBo = bo.bestUnitPriceMinor(boSig);
            if (bestBo > 0L) {
                var hint = market.worthSnapshot().get(boSig);
                long serverUnit = (hint != null && !hint.buyOrderPreferred()) ? hint.unitSellMinor() : 0L;
                if (bestBo > serverUnit) {
                    var fill = bo.fillMatching(pid, s, s.getAmount(), market.config().defaultCurrency(), serverUnit + 1L);
                    if (fill.totalFilled() > 0) {
                        buyOrderItems += fill.totalFilled();
                        fill.sellerNetPayouts().forEach((c, amt) -> payouts.merge(c, amt, Long::sum));
                        int left = s.getAmount() - fill.totalFilled();
                        if (left > 0) {
                            ItemStack rem = s.clone();
                            rem.setAmount(left);
                            remainingForServer.add(rem);
                        }
                        continue;
                    }
                }
            }
            remainingForServer.add(s);
        }
        return buyOrderItems;
    }

    private @Nullable ShopDsl.ProductSpec findQualifiedProduct(String key) {
        int colon = key.indexOf(':');
        if (colon <= 0) return null;
        String prodId = key.substring(colon + 1);
        int hash = prodId.indexOf('#');
        if (hash > 0) prodId = prodId.substring(0, hash);
        return market.catalog().findProduct(key.substring(0, colon), prodId);
    }
}
