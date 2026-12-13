package com.aether.shop.plugin.tx;

import com.aether.action.EvalContext;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.item.InventoryOps;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.model.TradeResult;
import com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.storage.EscrowService;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Unified 2PC anti-dupe transaction pipeline for ServerShop, QuickSell, Sell Basket, and Black Market.
 *
 * <p>Delegates pure quoting &amp; context evaluation to {@link ServerShopQuoter}, atomic buy/sell settlement
 * to {@link ServerShopSettlementOps}, and batch staged selling to {@link StagedSellSettler}.
 */
public final class TransactionPipeline implements AutoCloseable {
    private static final Duration LEASE = Duration.ofSeconds(10);

    public record QuickSellSummary(int soldItems, int buyOrderItems, Map<CurrencyId, Long> payouts) {}

    private final MarketService market;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final TransactionGate gate = new TransactionGate();
    private volatile @Nullable BuyOrderService buyOrderService;

    private final ServerShopQuoter quoter;
    private final ServerShopSettlementOps settlementOps;
    private final StagedSellSettler stagedSellSettler;

    public TransactionPipeline(MarketService market, EscrowService escrow, Supplier<EconomyLedgerService> ledgerSupplier) {
        this(null, market, escrow, null, ledgerSupplier);
    }

    public TransactionPipeline(
            @Nullable Plugin plugin,
            MarketService market,
            EscrowService escrow,
            @Nullable ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.market = Objects.requireNonNull(market, "market");
        Objects.requireNonNull(escrow, "escrow");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.quoter = new ServerShopQuoter(plugin, market, messages, ledgerSupplier);
        this.settlementOps = new ServerShopSettlementOps(market, escrow, quoter);
        this.stagedSellSettler = new StagedSellSettler(market, quoter, ledgerSupplier, () -> this.buyOrderService);
    }

    public void setBuyOrderService(@Nullable BuyOrderService buyOrderService) {
        this.buyOrderService = buyOrderService;
    }

    public TransactionGate gate() { return gate; }

    public @Nullable TradeQuote quoteServerProduct(
            ShopDsl.ProductSpec prod, TradeSide side, TxChannel channel,
            @Nullable UUID actorUuid, int quantity, boolean previewOnly
    ) {
        return quoter.quoteServerProduct(prod, side, channel, actorUuid, quantity, previewOnly);
    }

    public TradeResult executeMaxSell(Player player, ShopDsl.ProductSpec prod, TxChannel channel) {
        if (player == null || prod == null) {
            return TradeResult.fail("INVALID_REQUEST", null, quoter.failReason(player, "shop.fail.invalid-request"));
        }
        int owned = InventoryOps.countMatching(player.getInventory(), prod.displayItem().signature(), false);
        int maxLegal = market.solveMaxSellable(player.getUniqueId(), prod, owned, System.currentTimeMillis());
        if (maxLegal <= 0) {
            return TradeResult.fail(owned <= 0 ? "INSUFFICIENT_ITEMS" : "LIMIT_REACHED", null,
                    quoter.failReason(player, owned <= 0 ? "shop.fail.no-sellable-item" : "shop.fail.sell-limit"));
        }
        return executeServerTrade(player, prod, TradeSide.SELL, channel, maxLegal);
    }

    public List<String> resolveVisibleLoreHints(Player player, ShopDsl.ProductSpec prod) {
        return quoter.resolveVisibleLoreHints(player, prod);
    }

    public TradeResult executeServerTrade(Player player, ShopDsl.ProductSpec prod, TradeSide side, TxChannel channel, int quantity) {
        if (player == null || prod == null || quantity <= 0) {
            return TradeResult.fail("INVALID_REQUEST", null, quoter.failReason(player, "shop.fail.invalid-request"));
        }
        var current = market.catalog().findProduct(prod.shopId(), prod.productId());
        if (current == null || (side == TradeSide.BUY ? !current.canBuy() : !current.canSell())) {
            return TradeResult.fail("UNAVAILABLE", null, quoter.failReason(player, "shop.fail.unavailable"));
        }
        var shop = market.catalog().shops().get(current.shopId());
        if (shop != null && shop.permission() != null && !player.hasPermission(shop.permission())) {
            return TradeResult.fail("CONDITION_FAILED", null, quoter.failReason(player, "shop.fail.permission-required"));
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) {
            return TradeResult.fail("ECONOMY_UNAVAILABLE", null, quoter.failReason(player, "shop.fail.economy-unavailable"));
        }
        var actorPermit = gate.tryAcquire("shop_actor", player.getUniqueId().toString(), LEASE).orElse(null);
        if (actorPermit == null) {
            return TradeResult.fail("BUSY", null, quoter.failReason(player, "shop.fail.actor-busy"));
        }
        try (actorPermit) {
            var prodPermit = gate.tryAcquire("shop_product", current.qualifiedId(), LEASE).orElse(null);
            if (prodPermit == null) {
                return TradeResult.fail("BUSY", null, quoter.failReason(player, "shop.fail.product-busy"));
            }
            try (prodPermit) {
                return side == TradeSide.BUY
                        ? settlementOps.executeBuyLocked(player, current, channel, quantity, ledger)
                        : settlementOps.executeSellLocked(player, current, channel, quantity, ledger);
            }
        }
    }

    public QuickSellSummary settleStagedSell(
            Player player, TxChannel channel, List<ItemStack> takenStacks, List<ItemStack> unsoldOut
    ) {
        return stagedSellSettler.settleStagedSell(player, channel, takenStacks, unsoldOut);
    }

    public EvalContext buildEvalContext(
            @Nullable Player player, ShopDsl.ProductSpec prod, ProgressionSnapshot prog, long nowMs,
            @Nullable TradeSide side, @Nullable TxChannel channel, int quantity,
            @Nullable TradeQuote quote, int escrowed
    ) {
        return quoter.buildEvalContext(player, prod, prog, nowMs, side, channel, quantity, quote, escrowed);
    }

    @Override
    public void close() {
        gate.close();
    }
}
