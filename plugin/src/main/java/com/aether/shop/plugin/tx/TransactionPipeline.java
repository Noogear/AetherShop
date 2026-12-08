package com.aether.shop.plugin.tx;

import com.aether.action.ConditionExpr;
import com.aether.action.EvalContext;
import com.aether.action.ReactionPlan;
import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.ExpenseRequest;
import com.aether.economy.ledger.FundingPolicy;
import com.aether.economy.ledger.IncomeRequest;
import com.aether.economy.ledger.RoutedTransferReceipt;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.RoutingPlan;
import com.aether.economy.pricing.PricingEngineSPI.CommittedLine;
import com.aether.economy.pricing.PricingEngineSPI.MarginalItem;
import com.aether.economy.pricing.PricingEngineSPI.TradeCommit;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.item.InventoryOps;
import com.aether.item.ItemSignature;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.api.event.PostShopTradeEvent;
import com.aether.shop.api.event.PreShopTradeEvent;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.model.TradeResult;
import com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.storage.EscrowService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Unified 2PC anti-dupe transaction pipeline for ServerShop, QuickSell, Sell Basket, and Black Market.
 *
 * <p>Guarantees:
 * <ol>
 *   <li>Preview quotes are 100% pure (zero events, zero DB writes);</li>
 *   <li>Strict ordering: BUY charges funds BEFORE granting items; SELL removes items BEFORE crediting funds;</li>
 *   <li>Exact rollback of inventory/funds on any mid-pipeline failure;</li>
 *   <li>Full-inventory overflow routes automatically into durable SQLite {@link EscrowService}.</li>
 * </ol>
 */
public final class TransactionPipeline implements AutoCloseable {
    private static final Duration LEASE = Duration.ofSeconds(10);

    public record QuickSellSummary(int soldItems, int buyOrderItems, Map<CurrencyId, Long> payouts) {}

    private final @Nullable Plugin plugin;
    private final MarketService market;
    private final EscrowService escrow;
    private final @Nullable ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final TransactionGate gate = new TransactionGate();
    private volatile @Nullable com.aether.shop.plugin.orders.BuyOrderService buyOrderService;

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
        this.plugin = plugin;
        this.market = Objects.requireNonNull(market, "market");
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.messages = messages;
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
    }

    public void setBuyOrderService(@Nullable com.aether.shop.plugin.orders.BuyOrderService buyOrderService) {
        this.buyOrderService = buyOrderService;
    }

    public TransactionGate gate() { return gate; }

    /** Pure side-effect-free quote for buying or selling a server shop product. */
    public @Nullable TradeQuote quoteServerProduct(
            ShopDsl.ProductSpec prod,
            TradeSide side,
            TxChannel channel,
            @Nullable UUID actorUuid,
            int quantity,
            boolean previewOnly
    ) {
        if (prod == null || quantity <= 0) return null;
        if (side == TradeSide.BUY && !prod.canBuy()) return null;
        if (side == TradeSide.SELL && !prod.canSell()) return null;

        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return null;
        long nowMs = System.currentTimeMillis();

        // Dynamic pool quote path
        LiquidityPool pool = market.pool(prod.liquidityPoolId());
        if (market.dynamic(prod)) {
            if (pool == null && !"emc".equals(prod.shopId())) return null;
            ItemStack proto = pool == null ? null : prod.displayItem().createStack().asOne();
            var batch = market.quoteProduct(prod, side, channel, actorUuid, proto, quantity, previewOnly);
            if (batch.lines().isEmpty()) return null;
            var line = batch.lines().getFirst();
            CurrencySpec spec = ledger.currencies().require(line.currency());
            long unitBuy = pool == null ? (side == TradeSide.BUY ? line.netMinor() / quantity : 0) : pool.unitBuyMinor(1.0, spec.scale(), nowMs);
            long unitSell = pool == null ? (side == TradeSide.SELL ? line.netMinor() / quantity : 0) : pool.unitSellMinor(1.0, spec.scale(), nowMs);
            return new TradeQuote(
                    batch.quoteId(), prod.shopId(), prod.productId(), pool == null ? null : pool.id(),
                    side, channel, actorUuid, line.acceptedQty(), line.currency(),
                    line.grossMinor(), line.channelTaxMinor(), line.netMinor(),
                    line.overflowCurrency(), line.overflowMinor(), unitBuy, unitSell, previewOnly,
                    "emc".equals(prod.shopId()) && batch.currencyTotals().size() > 1 ? batch.currencyTotals() : Map.of()
            );
        }

        // Non-pool formula/static product (e.g. Black Market, pure barter, or free claimable command reward)
        ShopDsl.EntryGroup group = side == TradeSide.BUY ? prod.buyCosts() : prod.sellRewards();
        for (ShopDsl.TradeEntry entry : group.entries()) {
            if (entry instanceof ShopDsl.CurrencyEntry ce) {
                CurrencySpec spec = ledger.currencies().find(ce.currencyKey()).orElse(null);
                if (spec == null) spec = ledger.currencies().primary();
                long minor = evaluateCurrencyEntry(prod, ce, actorUuid, quantity, spec.scale(), nowMs);
                return new TradeQuote(
                        UUID.randomUUID(), prod.shopId(), prod.productId(), null,
                        side, channel, actorUuid, quantity, spec.id(),
                        minor, 0L, minor, null, 0L,
                        side == TradeSide.BUY ? minor / Math.max(1, quantity) : 0L,
                        side == TradeSide.SELL ? minor / Math.max(1, quantity) : 0L,
                        previewOnly
                );
            }
        }
        if (!group.isEmpty() || (side == TradeSide.BUY && !prod.onBuyActions().isEmpty())) {
            CurrencySpec primary = ledger.currencies().primary();
            return new TradeQuote(
                    UUID.randomUUID(), prod.shopId(), prod.productId(), null,
                    side, channel, actorUuid, quantity, primary.id(),
                    0L, 0L, 0L, null, 0L, 0L, 0L, previewOnly
            );
        }
        return null;
    }

    /** Executes maximum legal sell for {@code prod} using {@link com.aether.shop.engine.pricing.MaxSellSolver}. */
    public TradeResult executeMaxSell(Player player, ShopDsl.ProductSpec prod, TxChannel channel) {
        if (player == null || prod == null) return TradeResult.fail("INVALID_REQUEST", null, failReason(player, "shop.fail.invalid-request"));
        int owned = InventoryOps.countMatching(player.getInventory(), prod.displayItem().signature(), false);
        int maxLegal = market.solveMaxSellable(player.getUniqueId(), prod, owned, System.currentTimeMillis());
        if (maxLegal <= 0) {
            return TradeResult.fail(owned <= 0 ? "INSUFFICIENT_ITEMS" : "LIMIT_REACHED", null,
                    failReason(player, owned <= 0 ? "shop.fail.no-sellable-item" : "shop.fail.sell-limit"));
        }
        return executeServerTrade(player, prod, TradeSide.SELL, channel, maxLegal);
    }

    /** Evaluates conditional {@link ShopDsl.LoreHint} lines for display in product menus. */
    public List<String> resolveVisibleLoreHints(Player player, ShopDsl.ProductSpec prod) {
        if (player == null || prod == null || prod.loreHints().isEmpty()) return List.of();
        long nowMs = System.currentTimeMillis();
        ProgressionSnapshot prog = market.progression().snapshotOrDefault(player.getUniqueId());
        EvalContext ctx = buildEvalContext(player, prod, prog, nowMs, null, null, 1, null, 0);
        double dailyIncomeMinor = market.getCustomVar(player.getUniqueId().toString(), "daily_sell_income", nowMs);
        int scale = prod.sellSchedule() != null ? prod.sellSchedule().primaryScale() : primaryCurrencyScale();
        double dailyIncomeMajor = dailyIncomeMinor / Math.pow(10.0, scale);
        int mainPct = 100;
        int overPct = 0;
        if (prod.sellSchedule() != null) {
            long usedMinor = (long) Math.max(0.0, dailyIncomeMinor);
            var preview = prod.sellSchedule().apply(usedMinor, 100L, prog.quotaMultiplier());
            mainPct = (int) Math.round(preview.effectiveMainRate() * 100.0);
            overPct = (int) Math.round(preview.effectiveOverflowRate() * 100.0);
        }
        List<String> lines = new ArrayList<>();
        for (ShopDsl.LoreHint hint : prod.loreHints()) {
            if (hint.compiledCondition() == null || hint.compiledCondition().test(ctx)) {
                String rendered = hint.lineMiniMessage()
                        .replace("{bracket_main_pct}", String.valueOf(mainPct))
                        .replace("{bracket_overflow_pct}", String.valueOf(overPct))
                        .replace("{daily_sell_income}", String.valueOf(Math.round(dailyIncomeMajor)))
                        .replace("{oneblock_quota_mult}", String.format(Locale.ROOT, "%.2f", prog.quotaMultiplier()));
                lines.add(rendered);
            }
        }
        return lines;
    }

    /** Executes an atomic server shop BUY or SELL transaction (must be called on the player's entity thread). */
    public TradeResult executeServerTrade(Player player, ShopDsl.ProductSpec prod, TradeSide side, TxChannel channel, int quantity) {
        if (player == null || prod == null || quantity <= 0) {
            return TradeResult.fail("INVALID_REQUEST", null, failReason(player, "shop.fail.invalid-request"));
        }
        var current = market.catalog().findProduct(prod.shopId(), prod.productId());
        if (current == null || (side == TradeSide.BUY ? !current.canBuy() : !current.canSell())) {
            return TradeResult.fail("UNAVAILABLE", null, failReason(player, "shop.fail.unavailable"));
        }
        var shop = market.catalog().shops().get(current.shopId());
        if (shop != null && shop.permission() != null && !player.hasPermission(shop.permission())) {
            return TradeResult.fail("CONDITION_FAILED", null, failReason(player, "shop.fail.permission-required"));
        }
        prod = current;
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) {
            return TradeResult.fail("ECONOMY_UNAVAILABLE", null, failReason(player, "shop.fail.economy-unavailable"));
        }
        var actorPermit = gate.tryAcquire("shop_actor", player.getUniqueId().toString(), LEASE).orElse(null);
        if (actorPermit == null) {
            return TradeResult.fail("BUSY", null, failReason(player, "shop.fail.actor-busy"));
        }
        try (actorPermit) {
            var prodPermit = gate.tryAcquire("shop_product", prod.qualifiedId(), LEASE).orElse(null);
            if (prodPermit == null) {
                return TradeResult.fail("BUSY", null, failReason(player, "shop.fail.product-busy"));
            }
            try (prodPermit) {
                return side == TradeSide.BUY
                        ? executeBuyLocked(player, prod, channel, quantity, ledger)
                        : executeSellLocked(player, prod, channel, quantity, ledger);
            }
        }
    }

    private TradeResult executeBuyLocked(Player player, ShopDsl.ProductSpec prod, TxChannel channel, int quantity, EconomyLedgerService ledger) {
        long nowMs = System.currentTimeMillis();
        UUID pid = player.getUniqueId();
        ProgressionSnapshot prog = market.progression().snapshotOrDefault(pid);

        // 1. Conditions check
        if (!checkConditions(player, prod, true, prog, nowMs)) {
            runPlan(player, prod.failActions().getOrDefault("CONDITION_FAILED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.BUY, channel, quantity, null, 0);
            return TradeResult.fail("CONDITION_FAILED", null, failReason(player, "shop.fail.condition-failed"));
        }

        // 2. Server & Player limit checks
        if (!checkLimits(pid, prod, true, quantity, nowMs)) {
            runPlan(player, prod.failActions().getOrDefault("LIMIT_REACHED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.BUY, channel, quantity, null, 0);
            return TradeResult.fail("LIMIT_REACHED", null, failReason(player, "shop.fail.buy-limit"));
        }

        // 3. Pure Quote + Cancellable PreShopTradeEvent
        long quoteEpoch = market.priceEpoch();
        TradeQuote quote = quoteServerProduct(prod, TradeSide.BUY, channel, pid, quantity, false);
        if (quote == null) {
            return TradeResult.fail("UNAVAILABLE", null, failReason(player, "shop.fail.cannot-buy"));
        }
        if (Bukkit.getServer() != null) {
            PreShopTradeEvent pre = new PreShopTradeEvent(player, quote);
            Bukkit.getPluginManager().callEvent(pre);
            if (pre.isCancelled()) {
                return TradeResult.fail("CANCELLED", quote, pre.getCancelReason());
            }
            if (pre.getPriceMultiplier() != 1.0) {
                quote = quote.withPriceMultiplier(pre.getPriceMultiplier());
            }
        }

        if ("emc".equals(prod.shopId()) && quoteEpoch != market.priceEpoch()) {
            return TradeResult.fail("BUSY", quote, failReason(player, "shop.fail.market-changed"));
        }

        // 4. Phase 1: Resolve EntryGroup mode (ALL / ANY / WEIGHTED_RANDOM) & take required item-costs atomically
        List<InventoryOps.TakeReceipt> takenBarters = new ArrayList<>();
        List<CurrencyCharge> currencyCharges = new ArrayList<>();
        List<ReactionPlan> entryPlans = new ArrayList<>();
        List<ShopDsl.TradeEntry> activeBuyEntries = selectBuyEntries(player, prod, pid, quantity, nowMs, ledger);
        collectBuyCosts(prod, activeBuyEntries, quote, pid, quantity, nowMs, ledger, currencyCharges);

        for (ShopDsl.TradeEntry entry : activeBuyEntries) {
            if (entry instanceof ShopDsl.ItemEntry ie) {
                int needed = ie.amount() * quantity;
                var take = InventoryOps.takeMatching(player.getInventory(), ie.signature(), needed, false);
                if (!take.success()) {
                    for (var prev : takenBarters) prev.rollback(player.getInventory());
                    runPlan(player, prod.failActions().getOrDefault("INSUFFICIENT_ITEMS", ReactionPlan.EMPTY),
                            prod, prog, nowMs, TradeSide.BUY, channel, quantity, quote, 0);
                    return TradeResult.fail("INSUFFICIENT_ITEMS", quote, failReason(player, "shop.fail.missing-barter"));
                }
                takenBarters.add(take);
            } else if (entry instanceof ShopDsl.ActionEntry ae) {
                if (!ae.actions().isEmpty()) entryPlans.add(ae.actions());
            }
        }

        // 5. Phase 2: Atomic multi-currency expense routing (PLAYER + Island Treasury -> TAX_SINK)
        if (!quote.currencyLegs().isEmpty() && !settleComposite(ledger, quote, pid)) {
            for (var receipt : takenBarters) receipt.rollback(player.getInventory());
            return TradeResult.fail("INSUFFICIENT_FUNDS", quote, failReason(player, "shop.fail.mixed-currency-debit"));
        }
        List<CurrencyCharge> charged = new ArrayList<>();
        for (CurrencyCharge ch : currencyCharges) {
            if (ch.amountMinor() <= 0L) continue;
            RoutedTransferReceipt receipt = ledger.routeExpense(new ExpenseRequest(
                    UUID.randomUUID(), channel, "AetherShop", ch.currency(),
                    pid, pid, null, null, ch.amountMinor(), FundingPolicy.TREASURY_FIRST,
                    true, AccountId.taxSink(channel == TxChannel.BLACK_MARKET ? "black_market" : "server_shop"),
                    false, "buy:" + prod.qualifiedId()
            ));
            if (!receipt.success()) {
                // Rollback already-charged currencies & taken barter items!
                for (CurrencyCharge prev : charged) {
                    ledger.routeIncome(new IncomeRequest(
                            UUID.randomUUID(), TxChannel.REFUND, "AetherShop", prev.currency(),
                            pid, pid, null, null, prev.amountMinor(), AccountId.systemMint("shop_rollback"),
                            false, "rollback:" + prod.qualifiedId()
                    ));
                }
                for (var prev : takenBarters) prev.rollback(player.getInventory());
                runPlan(player, prod.failActions().getOrDefault("INSUFFICIENT_FUNDS", ReactionPlan.EMPTY),
                        prod, prog, nowMs, TradeSide.BUY, channel, quantity, quote, 0);
                return TradeResult.fail("INSUFFICIENT_FUNDS", quote, failReason(player, "shop.fail.insufficient-funds"));
            }
            charged.add(ch);
        }

        // 6. Phase 3: Deliver physical item (virtual give-item: false products skip physical grant!)
        int escrowed = 0;
        if (prod.giveItem()) {
            ItemStack granted = prod.displayItem().createStack();
            int totalGrant = granted.getAmount() * quantity;
            escrowed = InventoryOps.giveOrOverflow(player.getInventory(), granted.asOne(), totalGrant);
            if (escrowed > 0) {
                escrow.depositItem(pid, granted.asOne(), escrowed, "SHOP_OVERFLOW");
            }
        }

        // 7. Commit pool volume, limits, actions, and PostShopTradeEvent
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
            EvalContext actionCtx = buildEvalContext(player, prod, prog, nowMs, TradeSide.BUY, channel, quantity, quote, escrowed);
            for (ReactionPlan plan : entryPlans) {
                plan.execute(actionCtx);
            }
            if (!prod.onBuyActions().isEmpty()) {
                prod.onBuyActions().execute(actionCtx);
            }
        }
        TradeResult result = TradeResult.ok(quote, quantity, escrowed);
        if (Bukkit.getServer() != null) {
            Bukkit.getPluginManager().callEvent(new PostShopTradeEvent(player, result));
        }
        return result;
    }

    private TradeResult executeSellLocked(Player player, ShopDsl.ProductSpec prod, TxChannel channel, int quantity, EconomyLedgerService ledger) {
        long nowMs = System.currentTimeMillis();
        UUID pid = player.getUniqueId();
        ProgressionSnapshot prog = market.progression().snapshotOrDefault(pid);

        if (!checkConditions(player, prod, false, prog, nowMs)) {
            runPlan(player, prod.failActions().getOrDefault("CONDITION_FAILED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.SELL, channel, quantity, null, 0);
            return TradeResult.fail("CONDITION_FAILED", null, failReason(player, "shop.fail.condition-failed"));
        }
        if (!checkLimits(pid, prod, false, quantity, nowMs)) {
            runPlan(player, prod.failActions().getOrDefault("LIMIT_REACHED", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.SELL, channel, quantity, null, 0);
            return TradeResult.fail("LIMIT_REACHED", null, failReason(player, "shop.fail.sell-limit"));
        }

        long quoteEpoch = market.priceEpoch();
        TradeQuote quote = quoteServerProduct(prod, TradeSide.SELL, channel, pid, quantity, false);
        if (quote == null || (quote.netMinor() <= 0L && quote.overflowMinor() <= 0L)) {
            return TradeResult.fail("UNSELLABLE", null, failReason(player, "shop.fail.unsellable"));
        }
        if (Bukkit.getServer() != null) {
            PreShopTradeEvent pre = new PreShopTradeEvent(player, quote);
            Bukkit.getPluginManager().callEvent(pre);
            if (pre.isCancelled()) {
                return TradeResult.fail("CANCELLED", quote, pre.getCancelReason());
            }
            if (pre.getPriceMultiplier() != 1.0) {
                quote = quote.withPriceMultiplier(pre.getPriceMultiplier());
            }
        }

        if ("emc".equals(prod.shopId()) && quoteEpoch != market.priceEpoch()) {
            return TradeResult.fail("BUSY", quote, failReason(player, "shop.fail.market-changed"));
        }

        // Phase 1: Take items atomically BEFORE paying funds!
        var take = InventoryOps.takeMatching(player.getInventory(), prod.displayItem().signature(), quantity, false);
        if (!take.success()) {
            runPlan(player, prod.failActions().getOrDefault("INSUFFICIENT_ITEMS", ReactionPlan.EMPTY),
                    prod, prog, nowMs, TradeSide.SELL, channel, quantity, quote, 0);
            return TradeResult.fail("INSUFFICIENT_ITEMS", quote, failReason(player, "shop.fail.insufficient-items"));
        }

        // Phase 2: Route income (main currency + optional overflow bound secondary currency; never double-pay!)
        if (!quote.currencyLegs().isEmpty()) {
            if (!settleComposite(ledger, quote, pid)) {
                take.rollback(player.getInventory());
                return TradeResult.fail("PAYOUT_FAILED", quote, failReason(player, "shop.fail.mixed-currency-credit"));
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
                    return TradeResult.fail("PAYOUT_FAILED", quote, failReason(player, "shop.fail.payout-failed"));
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

        // Phase 2b: Execute extra sell-rewards entries (ItemEntry / ActionEntry / WEIGHTED_RANDOM bonus drops)
        if (!prod.sellRewards().isEmpty()) {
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
                    if (ov > 0) escrow.depositItem(pid, bonus.asOne(), ov, "SHOP_SELL_BONUS");
                } else if (re instanceof ShopDsl.ActionEntry ae) {
                    runPlan(player, ae.actions(), prod, prog, nowMs, TradeSide.SELL, channel, quantity, quote, 0);
                }
            }
        }

        // Phase 3: Commit pool volume, limits, actions, PostShopTradeEvent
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

        runPlan(player, prod.onSellActions(), prod, prog, nowMs, TradeSide.SELL, channel, quantity, quote, 0);
        TradeResult result = TradeResult.ok(quote, quantity, 0);
        if (Bukkit.getServer() != null) {
            Bukkit.getPluginManager().callEvent(new PostShopTradeEvent(player, result));
        }
        return result;
    }

    /**
     * Batch-sells an arbitrary list of already-taken stacks (used by Sell Basket and /sell hand|all|inv).
     * Returns exact unsold remainder stacks so the caller can return them cleanly.
     */
    public QuickSellSummary settleStagedSell(
            Player player,
            TxChannel channel,
            List<ItemStack> takenStacks,
            List<ItemStack> unsoldOut
    ) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null || takenStacks.isEmpty()) {
            unsoldOut.addAll(takenStacks);
            return new QuickSellSummary(0, 0, Map.of());
        }
        UUID pid = player.getUniqueId();
        Map<CurrencyId, Long> payouts = new LinkedHashMap<>();
        int buyOrderItems = 0;

        // Priority 1: Route to player BuyOrders whenever a BuyOrder pays strictly MORE than ServerShop!
        List<ItemStack> remainingForServer = new ArrayList<>(takenStacks.size());
        var bo = this.buyOrderService;
        if (bo != null && market.config().sellBasketPreferBuyOrders()) {
            for (ItemStack s : takenStacks) {
                if (s == null || s.getType().isAir() || s.getAmount() <= 0) continue;
                ItemSignature boSig = com.aether.shop.plugin.orders.BuyOrderService.canonicalOrderSignature(s);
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
        } else {
            remainingForServer.addAll(takenStacks);
        }

        // Priority 2: Batch-sell all remaining items into dynamic ServerShop pools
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
                    runPlan(player, soldProd.onSellActions(), soldProd, prog, nowMs,
                            TradeSide.SELL, channel, line.acceptedQty(), synthetic, 0);
                }
            }
        }
        return new QuickSellSummary(totalSold, buyOrderItems, Map.copyOf(payouts));
    }

    private boolean settleComposite(EconomyLedgerService ledger, TradeQuote quote, UUID player) {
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
            RoutingPlan plan = buy ? policy.planExpense(new ExpenseRequest(tx, quote.channel(), "AetherShop", id,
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

    private record CurrencyCharge(CurrencyId currency, long amountMinor) {}

    private List<ShopDsl.TradeEntry> selectBuyEntries(Player player, ShopDsl.ProductSpec prod, UUID pid, int qty, long nowMs, EconomyLedgerService ledger) {
        ShopDsl.EntryGroup group = prod.buyCosts();
        if (group.isEmpty() || group.mode() == ShopDsl.MatchMode.ALL) {
            return group.entries();
        }
        if (group.mode() == ShopDsl.MatchMode.WEIGHTED_RANDOM) {
            var picked = group.pickWeightedRandom();
            return picked != null ? List.of(picked) : List.of();
        }
        // MatchMode.ANY: pick the first currency/item entry the buyer can actually afford!
        for (ShopDsl.TradeEntry e : group.entries()) {
            if (e instanceof ShopDsl.CurrencyEntry ce) {
                CurrencySpec spec = ledger.currencies().find(ce.currencyKey()).orElse(ledger.currencies().primary());
                long cost = ce.usesPoolBuyQuote() && prod.liquidityPoolId() != null
                        ? Math.max(0L, market.pool(prod.liquidityPoolId()).unitBuyMinor(1.0, spec.scale(), nowMs) * qty)
                        : evaluateCurrencyEntry(prod, ce, pid, qty, spec.scale(), nowMs);
                if (ledger.balanceMinor(AccountId.player(pid), spec.id()) >= cost) {
                    return List.of(e);
                }
            } else if (e instanceof ShopDsl.ItemEntry ie) {
                if (InventoryOps.countMatching(player.getInventory(), ie.signature(), false) >= ie.amount() * qty) {
                    return List.of(e);
                }
            } else if (e instanceof ShopDsl.ActionEntry) {
                return List.of(e);
            }
        }
        return List.of(group.entries().getFirst());
    }

    private void collectBuyCosts(ShopDsl.ProductSpec prod, List<ShopDsl.TradeEntry> entries, TradeQuote quote, UUID pid, int qty, long nowMs,
                                 EconomyLedgerService ledger, List<CurrencyCharge> out) {
        if (quote != null && !quote.currencyLegs().isEmpty()) return;
        boolean hasExplicitCurrency = false;
        for (ShopDsl.TradeEntry entry : entries) {
            if (entry instanceof ShopDsl.CurrencyEntry ce) {
                hasExplicitCurrency = true;
                if (ce.usesPoolBuyQuote() && prod.liquidityPoolId() != null) {
                    out.add(new CurrencyCharge(quote.currency(), quote.netMinor()));
                } else {
                    CurrencySpec spec = ledger.currencies().find(ce.currencyKey()).orElse(null);
                    if (spec == null) spec = ledger.currencies().primary();
                    long minor = evaluateCurrencyEntry(prod, ce, pid, qty, spec.scale(), nowMs);
                    if (minor > 0L) out.add(new CurrencyCharge(spec.id(), minor));
                }
            }
        }
        if (!hasExplicitCurrency && market.dynamic(prod) && quote != null && quote.netMinor() > 0L) {
            out.add(new CurrencyCharge(quote.currency(), quote.netMinor()));
        }
    }

    private long evaluateCurrencyEntry(ShopDsl.ProductSpec prod, ShopDsl.CurrencyEntry ce, @Nullable UUID actorUuid,
                                       int qty, int scale, long nowMs) {
        if (ce.compiledAmount() == null) return 0L;
        long sBuy = market.getBoughtCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
        long sSell = market.getSoldCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
        long pBuy = actorUuid != null ? market.getBoughtCount(actorUuid.toString(), prod.qualifiedId(), nowMs) : 0L;
        long pSell = actorUuid != null ? market.getSoldCount(actorUuid.toString(), prod.qualifiedId(), nowMs) : 0L;
        ProgressionSnapshot prog = actorUuid != null ? market.progression().snapshotOrDefault(actorUuid)
                : com.aether.shop.api.progression.OneBlockProgressionProvider.DEFAULT_SNAPSHOT;
        double online = Bukkit.getServer() != null ? Math.max(1, Bukkit.getOnlinePlayers().size()) : 1.0;

        // Discrete marginal sum when formula references buy/sell counters!
        double sumMajor = 0.0;
        for (int i = 0; i < qty; i++) {
            double val = ce.compiledAmount().evaluateOrDefault(0.0,
                    0.0, 0.0, 0.0, 0.0, 0.0,
                    pBuy + i, pSell + i, sBuy + i, sSell + i,
                    online, prog.currentPhaseOrder(), prog.quotaMultiplier(), 1.0);
            if (Double.isFinite(val) && val > 0.0) sumMajor += val;
        }
        return MoneyMath128.fromDouble(sumMajor, scale, Rounding.CEIL);
    }

    private boolean checkConditions(Player player, ShopDsl.ProductSpec prod, boolean buy, ProgressionSnapshot prog, long nowMs) {
        List<ConditionExpr> compiled = buy ? prod.buyConditions() : prod.sellConditions();
        if (compiled.isEmpty()) return true;
        EvalContext ctx = buildEvalContext(player, prod, prog, nowMs, buy ? TradeSide.BUY : TradeSide.SELL, null, 1, null, 0);
        for (ConditionExpr expr : compiled) {
            if (!expr.test(ctx)) return false;
        }
        return true;
    }

    private boolean checkLimits(UUID pid, ShopDsl.ProductSpec prod, boolean buy, int qty, long nowMs) {
        ShopDsl.LimitBucket server = prod.limits().server();
        long sMax = buy ? server.maxBuy() : server.maxSell();
        if (sMax >= 0L) {
            long used = buy ? market.getBoughtCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs)
                    : market.getSoldCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
            if (used + qty > sMax) return false;
        }
        ShopDsl.LimitBucket personal = prod.limits().player();
        long pMax = buy ? personal.maxBuy() : personal.maxSell();
        if (pMax >= 0L) {
            long used = buy ? market.getBoughtCount(pid.toString(), prod.qualifiedId(), nowMs)
                    : market.getSoldCount(pid.toString(), prod.qualifiedId(), nowMs);
            if (used + qty > pMax) return false;
        }
        return true;
    }

    public EvalContext buildEvalContext(
            @Nullable Player player,
            ShopDsl.ProductSpec prod,
            ProgressionSnapshot prog,
            long nowMs,
            @Nullable TradeSide side,
            @Nullable TxChannel channel,
            int quantity,
            @Nullable TradeQuote quote,
            int escrowed
    ) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        int primaryScale = primaryCurrencyScale();
        String ownerKey = player != null ? player.getUniqueId().toString() : MarketService.SERVER_OWNER_KEY;
        double dailyIncomeMinor = player != null ? market.getCustomVar(ownerKey, "daily_sell_income", nowMs) : 0.0;
        double dailyIncomeMajor = dailyIncomeMinor / Math.pow(10.0, primaryScale);

        Map<String, String> vars = new LinkedHashMap<>();
        if (player != null) vars.put("player", player.getName());
        vars.put("shop_id", prod.shopId());
        vars.put("product_id", prod.productId());
        vars.put("qualified_id", prod.qualifiedId());
        vars.put("amount", String.valueOf(quantity));
        vars.put("quantity", String.valueOf(quantity));
        vars.put("escrowed", String.valueOf(Math.max(0, escrowed)));
        if (side != null) vars.put("side", side.name());
        if (channel != null) vars.put("channel", channel.name());
        if (quote != null) {
            CurrencySpec spec = ledger != null ? ledger.currencies().find(quote.currency().key()).orElse(ledger.currencies().primary()) : null;
            int scale = spec != null ? spec.scale() : primaryScale;
            String sym = spec != null ? spec.symbol() : "";
            String rawDecimal = MoneyMath128.formatMinor(quote.netMinor(), scale);
            vars.put("currency", quote.currency().key());
            vars.put("price_minor", String.valueOf(quote.netMinor()));
            vars.put("gross_minor", String.valueOf(quote.grossMinor()));
            vars.put("price_raw", rawDecimal);
            vars.put("price", sym + rawDecimal);
            if (quote.overflowCurrency() != null && quote.overflowMinor() > 0L) {
                CurrencySpec oSpec = ledger != null ? ledger.currencies().find(quote.overflowCurrency().key()).orElse(null) : null;
                int oScale = oSpec != null ? oSpec.scale() : 0;
                vars.put("overflow_currency", quote.overflowCurrency().key());
                vars.put("overflow_amount", MoneyMath128.formatMinor(quote.overflowMinor(), oScale));
            }
        }
        vars.put("oneblock_phase_id", prog.currentPhaseId());
        vars.put("oneblock_phase_order", String.valueOf(prog.currentPhaseOrder()));
        vars.put("oneblock_quota_mult", String.valueOf(prog.quotaMultiplier()));
        vars.put("daily_sell_income", String.format(Locale.ROOT, "%.2f", dailyIncomeMajor));
        vars.put("daily_sell_income_minor", String.valueOf((long) dailyIncomeMinor));
        vars.put("server_buy_times", String.valueOf(market.getBoughtCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs)));
        vars.put("server_sell_times", String.valueOf(market.getSoldCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs)));
        vars.put("player_buy_times", player != null ? String.valueOf(market.getBoughtCount(ownerKey, prod.qualifiedId(), nowMs)) : "0");
        vars.put("player_sell_times", player != null ? String.valueOf(market.getSoldCount(ownerKey, prod.qualifiedId(), nowMs)) : "0");

        EvalContext base = EvalContext.of(plugin, player, vars);
        if (messages == null) return base;
        Locale loc = messages.resolveLocale(player);
        return EvalContext.withLangResolver(base, (key, res) ->
                messages.raw(loc, key, "").isBlank() ? null : messages.render(key, loc, res));
    }

    private String failReason(@Nullable Player player, String key) {
        if (messages == null) return key;
        String text = messages.raw(player, key);
        return (text != null && !text.isBlank()) ? text : key;
    }

    private void runPlan(
            Player player,
            @Nullable ReactionPlan plan,
            ShopDsl.ProductSpec prod,
            ProgressionSnapshot prog,
            long nowMs,
            @Nullable TradeSide side,
            @Nullable TxChannel channel,
            int quantity,
            @Nullable TradeQuote quote,
            int escrowed
    ) {
        if (plan == null || plan.isEmpty()) return;
        plan.execute(buildEvalContext(player, prod, prog, nowMs, side, channel, quantity, quote, escrowed));
    }

    private @Nullable ShopDsl.ProductSpec findQualifiedProduct(String key) {
        int colon = key.indexOf(':');
        if (colon <= 0) return null;
        String prodId = key.substring(colon + 1);
        int hash = prodId.indexOf('#');
        if (hash > 0) prodId = prodId.substring(0, hash);
        return market.catalog().findProduct(key.substring(0, colon), prodId);
    }

    private int primaryCurrencyScale() {
        EconomyLedgerService ledger = ledgerSupplier.get();
        return ledger != null ? ledger.currencies().primary().scale() : 2;
    }

    @Override
    public void close() {
        gate.close();
    }
}
