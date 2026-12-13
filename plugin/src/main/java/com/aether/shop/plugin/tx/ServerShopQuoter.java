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
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.item.InventoryOps;
import com.aether.shop.api.model.TradeQuote;
import com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Pure quoting, condition/limit evaluation, lore-hint resolution, and {@link EvalContext}
 * construction for {@link TransactionPipeline}.
 */
final class ServerShopQuoter {
    record CurrencyCharge(CurrencyId currency, long amountMinor) {}

    private final @Nullable Plugin plugin;
    private final MarketService market;
    private final @Nullable ShopMessages messages;
    private final Supplier<EconomyLedgerService> ledgerSupplier;

    ServerShopQuoter(
            @Nullable Plugin plugin,
            MarketService market,
            @Nullable ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) {
        this.plugin = plugin;
        this.market = market;
        this.messages = messages;
        this.ledgerSupplier = ledgerSupplier;
    }

    @Nullable TradeQuote quoteServerProduct(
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

        ShopDsl.EntryGroup group = side == TradeSide.BUY ? prod.buyCosts() : prod.sellRewards();
        for (ShopDsl.TradeEntry entry : group.entries()) {
            if (entry instanceof ShopDsl.CurrencyEntry ce) {
                CurrencySpec spec = ledger.currencies().find(ce.currencyKey()).orElse(ledger.currencies().primary());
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

    List<String> resolveVisibleLoreHints(Player player, ShopDsl.ProductSpec prod) {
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

    List<ShopDsl.TradeEntry> selectBuyEntries(Player player, ShopDsl.ProductSpec prod, UUID pid, int qty, long nowMs, EconomyLedgerService ledger) {
        ShopDsl.EntryGroup group = prod.buyCosts();
        if (group.isEmpty() || group.mode() == ShopDsl.MatchMode.ALL) {
            return group.entries();
        }
        if (group.mode() == ShopDsl.MatchMode.WEIGHTED_RANDOM) {
            var picked = group.pickWeightedRandom();
            return picked != null ? List.of(picked) : List.of();
        }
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

    void collectBuyCosts(ShopDsl.ProductSpec prod, List<ShopDsl.TradeEntry> entries, TradeQuote quote, UUID pid, int qty, long nowMs,
                         EconomyLedgerService ledger, List<CurrencyCharge> out) {
        if (quote != null && !quote.currencyLegs().isEmpty()) return;
        boolean hasExplicitCurrency = false;
        for (ShopDsl.TradeEntry entry : entries) {
            if (entry instanceof ShopDsl.CurrencyEntry ce) {
                hasExplicitCurrency = true;
                if (ce.usesPoolBuyQuote() && prod.liquidityPoolId() != null) {
                    out.add(new CurrencyCharge(quote.currency(), quote.netMinor()));
                } else {
                    CurrencySpec spec = ledger.currencies().find(ce.currencyKey()).orElse(ledger.currencies().primary());
                    long minor = evaluateCurrencyEntry(prod, ce, pid, qty, spec.scale(), nowMs);
                    if (minor > 0L) out.add(new CurrencyCharge(spec.id(), minor));
                }
            }
        }
        if (!hasExplicitCurrency && market.dynamic(prod) && quote != null && quote.netMinor() > 0L) {
            out.add(new CurrencyCharge(quote.currency(), quote.netMinor()));
        }
    }

    long evaluateCurrencyEntry(ShopDsl.ProductSpec prod, ShopDsl.CurrencyEntry ce, @Nullable UUID actorUuid,
                               int qty, int scale, long nowMs) {
        if (ce.compiledAmount() == null) return 0L;
        long sBuy = market.getBoughtCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
        long sSell = market.getSoldCount(MarketService.SERVER_OWNER_KEY, prod.qualifiedId(), nowMs);
        long pBuy = actorUuid != null ? market.getBoughtCount(actorUuid.toString(), prod.qualifiedId(), nowMs) : 0L;
        long pSell = actorUuid != null ? market.getSoldCount(actorUuid.toString(), prod.qualifiedId(), nowMs) : 0L;
        ProgressionSnapshot prog = actorUuid != null ? market.progression().snapshotOrDefault(actorUuid)
                : com.aether.shop.api.progression.OneBlockProgressionProvider.DEFAULT_SNAPSHOT;
        double online = Bukkit.getServer() != null ? Math.max(1, Bukkit.getOnlinePlayers().size()) : 1.0;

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

    boolean checkConditions(Player player, ShopDsl.ProductSpec prod, boolean buy, ProgressionSnapshot prog, long nowMs) {
        List<ConditionExpr> compiled = buy ? prod.buyConditions() : prod.sellConditions();
        if (compiled.isEmpty()) return true;
        EvalContext ctx = buildEvalContext(player, prod, prog, nowMs, buy ? TradeSide.BUY : TradeSide.SELL, null, 1, null, 0);
        for (ConditionExpr expr : compiled) {
            if (!expr.test(ctx)) return false;
        }
        return true;
    }

    boolean checkLimits(UUID pid, ShopDsl.ProductSpec prod, boolean buy, int qty, long nowMs) {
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

    EvalContext buildEvalContext(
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

    String failReason(@Nullable Player player, String key) {
        if (messages == null) return key;
        String text = messages.raw(player, key);
        return (text != null && !text.isBlank()) ? text : key;
    }

    void runPlan(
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

    private int primaryCurrencyScale() {
        EconomyLedgerService ledger = ledgerSupplier.get();
        return ledger != null ? ledger.currencies().primary().scale() : 2;
    }
}
