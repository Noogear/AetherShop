package com.aether.shop.plugin.market;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.CommittedLine;
import com.aether.economy.pricing.PricingEngineSPI.MarginalBatchQuote;
import com.aether.economy.pricing.PricingEngineSPI.MarginalItem;
import com.aether.economy.pricing.PricingEngineSPI.MarginalLineQuote;
import com.aether.economy.pricing.PricingEngineSPI.TradeCommit;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import com.aether.runtime.PaperRuntime;
import com.aether.shop.api.event.MarketPriceChangeEvent;
import com.aether.shop.engine.emc.CompositePoolQuoter;
import com.aether.shop.engine.pricing.ChannelPolicy;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.PricingCurve;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.emc.EmcCatalog;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Executes dynamic liquidity-pool quoting, EMC recipe-derived composition quoting,
 * deadlock-free ordered multi-pool trade commits, and async {@link MarketPriceChangeEvent} firing.
 */
final class MarketTradeExecutor {
    private static final Pattern PHASE_CONDITION =
            Pattern.compile("oneblock_phase_order\\s*(>=|<=|==|>|<)\\s*(\\d+)");

    private record RoutedLine(String product, String baseProductId, int quantity, Map<String, Double> deltas) {}
    private record QuotedRoutes(TradeSide side, TxChannel channel, @Nullable UUID actor, List<RoutedLine> lines) {}
    record DerivedQuote(CurrencySpec currency, long gross, long net, Map<String, Double> deltas,
                        Map<CurrencyId, Long> currencyLegs) {}
    private record LegTotal(double gross, double net) {
        LegTotal plus(LegTotal other) { return new LegTotal(gross + other.gross, net + other.net); }
    }
    private record PriceChangeNotice(String poolId, long oldBuy, long newBuy, long oldSell, long newSell, double rawStock) {}

    private final MarketService market;
    private volatile @Nullable java.util.function.Consumer<MarketPriceChangeEvent> priceChangeObserver;
    private final Cache<UUID, QuotedRoutes> quotedRoutes = Caffeine.newBuilder()
            .maximumSize(16_384).expireAfterWrite(5, TimeUnit.MINUTES).build();

    void setPriceChangeObserver(@Nullable java.util.function.Consumer<MarketPriceChangeEvent> observer) {
        this.priceChangeObserver = observer;
    }

    MarketTradeExecutor(MarketService market) {
        this.market = market;
    }

    MarginalBatchQuote quoteProduct(ShopDsl.ProductSpec product, TradeSide side, TxChannel channel,
                                    @Nullable UUID actor, @Nullable ItemStack stack, int quantity, boolean preview) {
        if (!EmcCatalog.SHOP.equals(product.shopId())) {
            return quoteBatch(side, channel, actor, List.of(new MarginalItem(0, Objects.requireNonNull(stack), quantity)),
                    product, !preview);
        }
        UUID id = UUID.randomUUID();
        long epoch = market.priceEpoch();
        var current = market.catalog().findProduct(product.shopId(), product.productId());
        if (current != null && quantity > 0 && (side == TradeSide.BUY ? current.canBuy() : current.canSell())) {
            EconomyLedgerService ledger = market.ledger();
            CurrencyRegistry currencies = ledger != null ? ledger.currencies() : MarketCatalogLifecycle.defaultFallbackRegistry();
            long nowMs = System.currentTimeMillis();
            var priced = quoteDerived(current, side, channel, quantity, currencies, nowMs, Map.of(), true);
            if (priced != null && priced.net() > 0L) {
                long finalNet = priced.net();
                CurrencyId overflowCurr = null;
                long overflowMinor = 0L;
                Map<CurrencyId, Long> finalLegs = new LinkedHashMap<>(priced.currencyLegs());

                if (side == TradeSide.SELL && actor != null && current.sellSchedule() != null
                        && priced.currency().id().equals(currencies.primary().id())
                        && finalLegs.size() == 1) {
                    ProgressiveSellSchedule schedule = current.sellSchedule();
                    double quotaMult = market.progression().snapshotOrDefault(actor).quotaMultiplier();
                    long used = (long) market.getCustomVar(actor.toString(), schedule.trackerVar(), nowMs);
                    var split = schedule.apply(used, finalNet, quotaMult);
                    finalNet = split.mainPayoutMinor();
                    finalLegs.put(priced.currency().id(), finalNet);
                    if (split.overflowCurrency() != null && split.overflowPayoutMinor() > 0L) {
                        overflowCurr = split.overflowCurrency();
                        overflowMinor = split.overflowPayoutMinor();
                        finalLegs.merge(overflowCurr, overflowMinor, Long::sum);
                    }
                }

                if (finalNet > 0L || overflowMinor > 0L) {
                    if (!preview) {
                        quotedRoutes.put(id, new QuotedRoutes(side, channel, actor,
                                List.of(new RoutedLine(current.qualifiedId(), current.productId(), quantity, priced.deltas()))));
                    }
                    var line = new MarginalLineQuote(0, current.qualifiedId(), priced.currency().id(), quantity,
                            priced.gross(), Math.max(0L, priced.gross() - priced.net()), finalNet, overflowCurr, overflowMinor);
                    return new MarginalBatchQuote(id, side, channel, epoch, List.of(line),
                            finalLegs.getOrDefault(currencies.primary().id(), 0L), Collections.unmodifiableMap(finalLegs));
                }
            }
        }
        return new MarginalBatchQuote(id, side, channel, epoch, List.of(), 0L, Map.of());
    }

    MarginalBatchQuote quoteBatch(TradeSide side, TxChannel channel, @Nullable UUID actorUuid,
                                  List<MarginalItem> items, @Nullable ShopDsl.ProductSpec product, boolean remember) {
        long captured = market.priceEpoch();
        if (items == null || items.isEmpty()) {
            return new MarginalBatchQuote(UUID.randomUUID(), side, channel, captured, List.of(), 0L, Map.of());
        }
        EconomyLedgerService ledger = market.ledger();
        CurrencyRegistry currencies = ledger != null ? ledger.currencies() : MarketCatalogLifecycle.defaultFallbackRegistry();
        long nowMs = System.currentTimeMillis();

        Map<String, Double> virtualStockDelta = new HashMap<>();
        Map<String, Long> virtualDailyUsed = new HashMap<>();
        double quotaMult = actorUuid != null
                ? market.progression().snapshotOrDefault(actorUuid).quotaMultiplier()
                : 1.0;

        List<MarginalLineQuote> lines = new ArrayList<>(items.size());
        Map<CurrencyId, Long> currencyTotals = new LinkedHashMap<>();
        long primaryTotalNet = 0L;
        CurrencyId primaryId = currencies.primary().id();

        List<RoutedLine> routes = new ArrayList<>();
        for (MarginalItem item : items) {
            if (item == null || item.quantity() <= 0 || item.prototype().getType().isAir()) continue;
            ShopDsl.ProductSpec prod = product == null ? bestMatchingProduct(item.prototype(), side)
                    : market.catalog().findProduct(product.shopId(), product.productId());
            if (prod == null || (side == TradeSide.BUY ? !prod.canBuy() : !prod.canSell())) continue;
            if (product == null && !allowsBatch(prod, side, actorUuid)) continue;
            if (EmcCatalog.SHOP.equals(prod.shopId())) {
                primaryTotalNet += appendDerivedBatchLine(prod, item, side, channel, actorUuid, product, remember,
                        currencies, primaryId, nowMs, quotaMult, virtualStockDelta, virtualDailyUsed,
                        lines, currencyTotals, routes);
                continue;
            }
            primaryTotalNet += appendPoolBatchLine(prod, item, side, channel, actorUuid, currencies, primaryId,
                    nowMs, quotaMult, virtualStockDelta, virtualDailyUsed, lines, currencyTotals);
        }
        UUID id = UUID.randomUUID();
        if (!routes.isEmpty()) quotedRoutes.put(id, new QuotedRoutes(side, channel, actorUuid, List.copyOf(routes)));
        return new MarginalBatchQuote(id, side, channel, captured, lines, primaryTotalNet, currencyTotals);
    }

    private long appendDerivedBatchLine(
            ShopDsl.ProductSpec prod, MarginalItem item, TradeSide side, TxChannel channel, @Nullable UUID actorUuid,
            @Nullable ShopDsl.ProductSpec explicitProduct, boolean remember, CurrencyRegistry currencies,
            CurrencyId primaryId, long nowMs, double quotaMult, Map<String, Double> virtualStockDelta,
            Map<String, Long> virtualDailyUsed, List<MarginalLineQuote> lines, Map<CurrencyId, Long> currencyTotals,
            List<RoutedLine> routes
    ) {
        var priced = quoteDerived(prod, side, channel, item.quantity(), currencies, nowMs, virtualStockDelta, false);
        if (priced == null || priced.net() <= 0L) return 0L;
        var currency = priced.currency().id();
        long channelTax = Math.max(0L, priced.gross() - priced.net());
        long finalMainNet = priced.net();
        CurrencyId overflowCurr = null;
        long overflowMinor = 0L;

        if (side == TradeSide.SELL && actorUuid != null && prod.sellSchedule() != null && currency.equals(primaryId)) {
            ProgressiveSellSchedule schedule = prod.sellSchedule();
            String varId = schedule.trackerVar();
            long used = virtualDailyUsed.computeIfAbsent(varId,
                    k -> (long) market.getCustomVar(actorUuid.toString(), k, nowMs));
            var split = schedule.apply(used, finalMainNet, quotaMult);
            finalMainNet = split.mainPayoutMinor();
            virtualDailyUsed.put(varId, split.newUsedPrimaryMinor());
            if (split.overflowCurrency() != null && split.overflowPayoutMinor() > 0L) {
                overflowCurr = split.overflowCurrency();
                overflowMinor = split.overflowPayoutMinor();
            }
        }
        if (finalMainNet <= 0L && overflowMinor <= 0L) return 0L;

        String quoteKey = explicitProduct == null ? prod.qualifiedId() + "#" + item.slot() + "." + lines.size()
                : prod.qualifiedId();
        lines.add(new MarginalLineQuote(item.slot(), quoteKey, currency, item.quantity(),
                priced.gross(), channelTax, finalMainNet, overflowCurr, overflowMinor));
        long primaryAdded = 0L;
        if (finalMainNet > 0L) {
            currencyTotals.merge(currency, finalMainNet, Long::sum);
            if (currency.equals(primaryId)) primaryAdded += finalMainNet;
        }
        if (overflowCurr != null && overflowMinor > 0L) {
            currencyTotals.merge(overflowCurr, overflowMinor, Long::sum);
        }
        priced.deltas().forEach((id, delta) -> virtualStockDelta.merge(id, delta, Double::sum));
        if (remember) routes.add(new RoutedLine(quoteKey, prod.productId(), item.quantity(), priced.deltas()));
        return primaryAdded;
    }

    private long appendPoolBatchLine(
            ShopDsl.ProductSpec prod, MarginalItem item, TradeSide side, TxChannel channel, @Nullable UUID actorUuid,
            CurrencyRegistry currencies, CurrencyId primaryId, long nowMs, double quotaMult,
            Map<String, Double> virtualStockDelta, Map<String, Long> virtualDailyUsed,
            List<MarginalLineQuote> lines, Map<CurrencyId, Long> currencyTotals
    ) {
        LiquidityPool pool = market.pool(prod.liquidityPoolId());
        if (pool == null) return 0L;

        String currKey = market.poolCurrencyKey(pool.id());
        CurrencySpec currSpec = currencies.find(currKey).orElse(currencies.primary());
        double baseStock = pool.effectiveStock(nowMs);
        double shiftedStock = baseStock + virtualStockDelta.getOrDefault(pool.id(), 0.0);
        double effMedian = pool.effectiveMedian();
        var cp = ChannelPolicy.resolve(pool.spec().channelPolicies(), channel);
        double step = cp.stockImpact();
        PricingCurve.EvalContext evalCtx = new PricingCurve.EvalContext(0, 0, 0, 0, pool.emaActivePlayers(), 0, nowMs);

        if (side == TradeSide.BUY) {
            if (step > 0 && pool.spec().curve().maxBuyable(shiftedStock, step) < item.quantity()) return 0L;
            long cost = pool.spec().curve().quoteBuyMinor(shiftedStock, item.quantity(), step, effMedian,
                    currSpec.scale(), 1.0, pool.promoBuyDiscount(), evalCtx);
            if (cost <= 0L) return 0L;
            virtualStockDelta.merge(pool.id(), -(item.quantity() * step), Double::sum);
            lines.add(new MarginalLineQuote(item.slot(), prod.qualifiedId(), currSpec.id(), item.quantity(),
                    cost, 0L, cost, null, 0L));
            currencyTotals.merge(currSpec.id(), cost, Long::sum);
            return currSpec.id().equals(primaryId) ? cost : 0L;
        }

        long gross = pool.spec().curve().quoteSellMinor(shiftedStock, item.quantity(), step, effMedian,
                currSpec.scale(), pool.spec().spreadRate(), 1.0,
                pool.promoBuyDiscount(), 0.0, evalCtx);
        long afterChannel = pool.spec().curve().quoteSellMinor(shiftedStock, item.quantity(), step, effMedian,
                currSpec.scale(), pool.spec().spreadRate(), 1.0,
                pool.promoBuyDiscount(), cp.extraTaxRate(), evalCtx);
        if (afterChannel <= 0L) return 0L;
        long channelTax = Math.max(0L, gross - afterChannel);

        long bonusAdded = 0L;
        CurrencyId extraCurrId = null;
        long extraMinor = 0L;
        MarketService.ActiveContract contract = market.findActiveContract(item.prototype(), nowMs);
        if (contract != null && contract.poolId().equals(pool.id())) {
            long playerRem = actorUuid == null ? contract.playerQuota()
                    : Math.max(0L, contract.playerQuota() - market.getSoldCount(actorUuid.toString(), "contract:" + contract.contractId(), nowMs));
            int boostedQty = (int) Math.min(item.quantity(), Math.min(contract.remainingQuota(), playerRem));
            if (boostedQty > 0 && contract.bonusMultiplier() > 1.0) {
                double boostedPart = ((double) afterChannel * boostedQty / item.quantity()) * (contract.bonusMultiplier() - 1.0);
                bonusAdded = Math.max(0L, (long) Math.floor(boostedPart));
                if (contract.extraCurrency() != null && contract.extraPerUnit() > 0.0) {
                    CurrencySpec es = currencies.find(contract.extraCurrency()).orElse(null);
                    if (es != null) {
                        extraCurrId = es.id();
                        extraMinor = MoneyMath128.fromDouble(boostedQty * contract.extraPerUnit(), es.scale(), Rounding.FLOOR);
                    }
                }
            }
        }
        long preBracketNet = afterChannel + bonusAdded;
        long finalMainNet = preBracketNet;
        CurrencyId overflowCurr = extraCurrId;
        long overflowMinor = extraMinor;
        ProgressiveSellSchedule schedule = prod.sellSchedule();
        if (schedule != null && actorUuid != null) {
            String varId = schedule.trackerVar();
            long used = virtualDailyUsed.computeIfAbsent(varId,
                    k -> (long) market.getCustomVar(actorUuid.toString(), k, nowMs));
            var split = schedule.apply(used, preBracketNet, quotaMult);
            finalMainNet = split.mainPayoutMinor();
            virtualDailyUsed.put(varId, split.newUsedPrimaryMinor());
            if (split.overflowCurrency() != null && split.overflowPayoutMinor() > 0L) {
                if (overflowCurr == null || overflowCurr.equals(split.overflowCurrency())) {
                    overflowCurr = split.overflowCurrency();
                    overflowMinor += split.overflowPayoutMinor();
                }
            }
        }

        virtualStockDelta.merge(pool.id(), item.quantity() * step, Double::sum);
        lines.add(new MarginalLineQuote(item.slot(), prod.qualifiedId(), currSpec.id(), item.quantity(),
                gross, channelTax, finalMainNet, overflowCurr, overflowMinor));
        long primaryAdded = 0L;
        if (finalMainNet > 0L) {
            currencyTotals.merge(currSpec.id(), finalMainNet, Long::sum);
            if (currSpec.id().equals(primaryId)) primaryAdded += finalMainNet;
        }
        if (overflowCurr != null && overflowMinor > 0L) {
            currencyTotals.merge(overflowCurr, overflowMinor, Long::sum);
        }
        return primaryAdded;
    }

    private boolean allowsBatch(ShopDsl.ProductSpec product, TradeSide side, @Nullable UUID actor) {
        var conditions = side == TradeSide.BUY ? product.buyConditionRaw() : product.sellConditionRaw();
        if (conditions.isEmpty()) return true;
        if (actor == null) return false;
        int order = market.progression().snapshotOrDefault(actor).currentPhaseOrder();
        for (String condition : conditions) {
            String trimmed = condition.trim();
            if (trimmed.startsWith("permission:")) {
                String perm = trimmed.substring("permission:".length()).trim();
                if (perm.isEmpty()) continue;
                if (Bukkit.getServer() == null) return false;
                var online = Bukkit.getPlayer(actor);
                if (online == null || !online.hasPermission(perm)) return false;
                continue;
            }
            var match = PHASE_CONDITION.matcher(trimmed);
            if (!match.matches()) return false;
            int required;
            try { required = Integer.parseInt(match.group(2)); } catch (NumberFormatException ex) { return false; }
            if (!switch (match.group(1)) {
                case ">=" -> order >= required;
                case "<=" -> order <= required;
                case "==" -> order == required;
                case ">" -> order > required;
                default -> order < required;
            }) return false;
        }
        return true;
    }

    @Nullable CompositePoolQuoter.Quote composition(ShopDsl.ProductSpec product, long now) {
        var curEmc = market.emc();
        if (curEmc == null) return null;
        var plans = curEmc.products().get(product.productId());
        if (plans == null) return null;
        var sell = CompositePoolQuoter.quote(plans, false, 1,
                (id, units, buy) -> atomValue(id, units, buy, TxChannel.MANUAL_GUI, now, Map.of(), true));
        return sell != null ? sell : CompositePoolQuoter.quote(plans, true, 1,
                (id, units, buy) -> atomValue(id, units, buy, TxChannel.MANUAL_GUI, now, Map.of(), true));
    }

    @Nullable DerivedQuote quoteDerived(ShopDsl.ProductSpec product, TradeSide side, TxChannel channel,
                                        int quantity, CurrencyRegistry currencies, long now, Map<String, Double> virtual,
                                        boolean allowMixed) {
        var curEmc = market.emc();
        if (curEmc == null) return null;
        var plans = curEmc.products().get(product.productId());
        if (plans == null) return null;
        boolean buy = side == TradeSide.BUY;
        var route = CompositePoolQuoter.quote(plans, buy, quantity,
                (id, units, legBuy) -> atomValue(id, units, legBuy, channel, now, virtual, true));
        if (route == null || route.units().isEmpty() || !(route.major() > 0)) return null;
        String firstCurrency = market.poolCurrencyKey(route.units().keySet().iterator().next());
        boolean mixed = route.units().keySet().stream().anyMatch(id -> !firstCurrency.equals(market.poolCurrencyKey(id)));
        if (mixed) return allowMixed ? quoteMixed(route, buy, channel, currencies, now, virtual) : null;
        var currency = currencies.find(firstCurrency).orElse(currencies.primary());
        var deltas = new TreeMap<String, Double>();
        double tax = 0;
        for (var leg : route.units().entrySet()) {
            var policy = ChannelPolicy.resolve(market.pool(leg.getKey()).spec().channelPolicies(), channel);
            deltas.put(leg.getKey(), (buy ? -1 : 1) * leg.getValue() * policy.stockImpact());
            if (!buy && policy.extraTaxRate() > 0) {
                tax += atomValue(leg.getKey(), leg.getValue(), false, channel, now, virtual, false)
                        * policy.extraTaxRate();
            }
        }
        double multiplier = buy ? market.config().emc().markup() : market.config().emc().retention();
        long net = PricingCurve.roundMinor(route.major() * multiplier, currency.scale(), buy);
        return new DerivedQuote(currency, PricingCurve.roundMinor((route.major() + tax) * multiplier, currency.scale(), buy),
                net, deltas, Map.of(currency.id(), net));
    }

    private @Nullable DerivedQuote quoteMixed(CompositePoolQuoter.Quote route, boolean buy, TxChannel channel,
                                              CurrencyRegistry currencies, long now, Map<String, Double> virtual) {
        Map<String, Double> deltas = new TreeMap<>();
        Map<CurrencySpec, LegTotal> amounts = new LinkedHashMap<>();
        double multiplier = buy ? market.config().emc().markup() : market.config().emc().retention();
        for (var leg : route.units().entrySet()) {
            var currency = currencies.find(market.poolCurrencyKey(leg.getKey())).orElse(null);
            if (currency == null) return null;
            double gross = atomValue(leg.getKey(), leg.getValue(), buy, channel, now, virtual, false);
            double net = buy ? gross : atomValue(leg.getKey(), leg.getValue(), false, channel, now, virtual, true);
            amounts.merge(currency, new LegTotal(gross, net), LegTotal::plus);
            var cp = ChannelPolicy.resolve(market.pool(leg.getKey()).spec().channelPolicies(), channel);
            deltas.put(leg.getKey(), (buy ? -1 : 1) * leg.getValue() * cp.stockImpact());
        }
        Map<CurrencyId, Long> totals = new LinkedHashMap<>();
        CurrencySpec primary = null;
        long primaryGross = 0;
        long primaryNet = 0;
        for (var amount : amounts.entrySet()) {
            var currency = amount.getKey();
            long net = PricingCurve.roundMinor(amount.getValue().net() * multiplier, currency.scale(), buy);
            if (net <= 0) continue;
            totals.put(currency.id(), net);
            if (primary == null || currency.equals(currencies.primary())) {
                primary = currency;
                primaryNet = net;
                primaryGross = PricingCurve.roundMinor(amount.getValue().gross() * multiplier, currency.scale(), buy);
            }
        }
        return primary == null ? null : new DerivedQuote(primary, primaryGross, primaryNet, deltas, totals);
    }

    private double atomValue(String id, double units, boolean buy, TxChannel channel, long now,
                             Map<String, Double> virtual, boolean tax) {
        var pool = market.pool(id);
        if (pool == null) return Double.NaN;
        var spec = pool.spec();
        var policy = ChannelPolicy.resolve(spec.channelPolicies(), channel);
        double stock = pool.effectiveStock(now) + virtual.getOrDefault(id, 0.0);
        double impact = policy.stockImpact();
        if (buy && impact > 0 && spec.curve().maxBuyable(stock, units * impact) < 1) return Double.POSITIVE_INFINITY;
        return spec.curve().tradeMajor(buy, stock, units, impact, pool.effectiveMedian(), spec.spreadRate(),
                pool.promoBuyDiscount(), tax ? policy.extraTaxRate() : 0,
                new PricingCurve.EvalContext(0, 0, 0, 0, pool.emaActivePlayers(), 0, now));
    }

    void commitTrade(TradeCommit commit) {
        if (commit == null || commit.lines().isEmpty()) return;
        long nowMs = System.currentTimeMillis();
        EconomyLedgerService ledger = market.ledger();
        int primaryScale = ledger != null ? ledger.currencies().primary().scale() : 2;
        var quoted = quotedRoutes.asMap().remove(commit.quoteId());
        List<RoutedLine> routes = quoted != null && quoted.side() == commit.side() && quoted.channel() == commit.channel()
                && Objects.equals(quoted.actor(), commit.actorUuid()) ? new ArrayList<>(quoted.lines()) : new ArrayList<>();

        List<LiquidityPool> touchedPools = collectTouchedPools(commit, routes);
        Set<String> changed = new HashSet<>();
        Set<String> changedShops = new HashSet<>();
        List<PriceChangeNotice> priceChanges = new ArrayList<>();
        boolean[] anyPoolChanged = {false};

        LiquidityPool.withOrderedLocks(touchedPools, () -> {
            for (CommittedLine line : commit.lines()) {
                if (line.productOrPoolKey().startsWith(EmcCatalog.SHOP + ":")) {
                    commitDerivedLine(commit, line, routes, primaryScale, nowMs, changed, priceChanges, anyPoolChanged);
                    continue;
                }
                commitDirectLine(commit, line, primaryScale, nowMs, changed, changedShops, priceChanges, anyPoolChanged);
            }
        });

        if (anyPoolChanged[0]) {
            long nextEpoch = market.incrementAndGetEpoch();
            for (var pc : priceChanges) {
                firePriceChange(pc.poolId(), pc.oldBuy(), pc.newBuy(), pc.oldSell(), pc.newSell(), pc.rawStock(), nextEpoch);
            }
            if (market.subscriptionBus() != null) {
                changed.forEach(id -> market.subscriptionBus().publish("pool:" + id));
                changedShops.forEach(sid -> market.subscriptionBus().publish("shop:" + sid));
                market.subscriptionBus().publish("emc:catalog");
            }
            market.scheduleWorthRebuild(changed);
        }
    }

    private List<LiquidityPool> collectTouchedPools(TradeCommit commit, List<RoutedLine> routes) {
        List<LiquidityPool> touchedPools = new ArrayList<>();
        for (CommittedLine line : commit.lines()) {
            if (line.productOrPoolKey().startsWith(EmcCatalog.SHOP + ":")) {
                for (RoutedLine r : routes) {
                    if (r.product().equals(line.productOrPoolKey())) {
                        for (String pid : r.deltas().keySet()) {
                            LiquidityPool p = market.pool(pid);
                            if (p != null) touchedPools.add(p);
                        }
                    }
                }
            } else {
                ShopDsl.ProductSpec prod = resolveProductOrPool(line.productOrPoolKey());
                LiquidityPool p = prod != null ? market.pool(prod.liquidityPoolId()) : market.pool(line.productOrPoolKey());
                if (p != null) touchedPools.add(p);
            }
        }
        return touchedPools;
    }

    private void commitDerivedLine(
            TradeCommit commit, CommittedLine line, List<RoutedLine> routes, int primaryScale, long nowMs,
            Set<String> changed, List<PriceChangeNotice> priceChanges, boolean[] anyPoolChanged
    ) {
        var it = routes.iterator();
        String baseProdId = stripQuoteSuffix(line.productOrPoolKey().substring((EmcCatalog.SHOP + ":").length()));
        while (it.hasNext()) {
            RoutedLine route = it.next();
            if (!route.product().equals(line.productOrPoolKey()) || route.quantity() < line.quantity()) continue;
            it.remove();
            baseProdId = route.baseProductId();
            double ratio = (double) line.quantity() / route.quantity();
            for (var leg : route.deltas().entrySet()) {
                LiquidityPool target = market.pool(leg.getKey());
                if (target == null) continue;
                double scaledDelta = leg.getValue() * ratio;
                double scaledAtomVol = Math.abs(scaledDelta);
                long oldBuy = target.unitBuyMinor(1.0, primaryScale, nowMs);
                long oldSell = target.unitSellMinor(1.0, primaryScale, nowMs);
                target.commitDelta(scaledDelta, commit.side() == TradeSide.BUY, scaledAtomVol, nowMs);
                long newBuy = target.unitBuyMinor(1.0, primaryScale, nowMs);
                long newSell = target.unitSellMinor(1.0, primaryScale, nowMs);
                market.markPoolDirty(target);
                long vol = Math.max(1L, Math.round(scaledAtomVol));
                market.rotationManager().updateCandle(target.id(), nowMs, newBuy, newSell,
                        commit.side() == TradeSide.BUY ? vol : 0L,
                        commit.side() == TradeSide.SELL ? vol : 0L);
                changed.add(target.id());
                if (oldBuy != newBuy || oldSell != newSell) {
                    priceChanges.add(new PriceChangeNotice(target.id(), oldBuy, newBuy, oldSell, newSell, target.rawStock()));
                }
            }
            anyPoolChanged[0] = true;
            break;
        }
        if (commit.side() == TradeSide.SELL && commit.actorUuid() != null && line.grossMinor() > 0L) {
            ShopDsl.ProductSpec derivedProd = market.catalog().findProduct(EmcCatalog.SHOP, baseProdId);
            if (derivedProd != null && derivedProd.sellSchedule() != null) {
                String varId = derivedProd.sellSchedule().trackerVar();
                double prev = market.getCustomVar(commit.actorUuid().toString(), varId, nowMs);
                long nextReset = derivedProd.sellSchedule().resetWindow().nextResetAfter(nowMs);
                market.setCustomVar(commit.actorUuid().toString(), varId, prev + line.grossMinor(), nextReset);
            }
        }
    }

    private void commitDirectLine(
            TradeCommit commit, CommittedLine line, int primaryScale, long nowMs,
            Set<String> changed, Set<String> changedShops, List<PriceChangeNotice> priceChanges, boolean[] anyPoolChanged
    ) {
        ShopDsl.ProductSpec prod = resolveProductOrPool(line.productOrPoolKey());
        LiquidityPool pool = prod != null ? market.pool(prod.liquidityPoolId()) : market.pool(line.productOrPoolKey());
        if (pool != null) {
            long oldBuy = pool.unitBuyMinor(1.0, primaryScale, nowMs);
            long oldSell = pool.unitSellMinor(1.0, primaryScale, nowMs);
            if (commit.side() == TradeSide.BUY) {
                pool.commitBuy(line.quantity(), 1.0, commit.channel(), nowMs);
            } else {
                pool.commitSell(line.quantity(), 1.0, commit.channel(), nowMs);
            }
            long newBuy = pool.unitBuyMinor(1.0, primaryScale, nowMs);
            long newSell = pool.unitSellMinor(1.0, primaryScale, nowMs);
            market.markPoolDirty(pool);
            market.rotationManager().updateCandle(pool.id(), nowMs, newBuy, newSell,
                    commit.side() == TradeSide.BUY ? line.quantity() : 0L,
                    commit.side() == TradeSide.SELL ? line.quantity() : 0L);
            anyPoolChanged[0] = true;
            changed.add(pool.id());
            if (prod != null) changedShops.add(prod.shopId());
            if (oldBuy != newBuy || oldSell != newSell) {
                priceChanges.add(new PriceChangeNotice(pool.id(), oldBuy, newBuy, oldSell, newSell, pool.rawStock()));
            }
        }
        if (commit.side() == TradeSide.SELL && prod != null && commit.actorUuid() != null) {
            if (prod.sellSchedule() != null && line.grossMinor() > 0L) {
                String varId = prod.sellSchedule().trackerVar();
                double prev = market.getCustomVar(commit.actorUuid().toString(), varId, nowMs);
                long nextReset = prod.sellSchedule().resetWindow().nextResetAfter(nowMs);
                market.setCustomVar(commit.actorUuid().toString(), varId, prev + line.grossMinor(), nextReset);
            }
            if (prod.liquidityPoolId() != null) {
                market.rotationManager().recordContractFill(prod.liquidityPoolId(), commit.actorUuid(), line.quantity(), nowMs);
            }
        }
    }

    private void firePriceChange(String poolId, long oldBuy, long newBuy, long oldSell, long newSell, double stock, long epoch) {
        var observer = this.priceChangeObserver;
        if (observer != null) {
            observer.accept(new MarketPriceChangeEvent(poolId, oldBuy, newBuy, oldSell, newSell, stock, epoch));
        }
        if (Bukkit.getServer() == null) return;
        try {
            PaperRuntime.callEventAsync(null,
                    () -> new MarketPriceChangeEvent(poolId, oldBuy, newBuy, oldSell, newSell, stock, epoch));
        } catch (Throwable ignored) {
        }
    }

    private @Nullable ShopDsl.ProductSpec bestMatchingProduct(ItemStack stack, TradeSide side) {
        List<ShopDsl.ProductSpec> matches = market.catalog().findMatching(stack);
        for (ShopDsl.ProductSpec p : matches) {
            if (side == TradeSide.BUY && p.canBuy()) return p;
            if (side == TradeSide.SELL && p.canSell()) return p;
        }
        return null;
    }

    private @Nullable ShopDsl.ProductSpec resolveProductOrPool(String key) {
        int colon = key.indexOf(':');
        if (colon > 0) {
            return market.catalog().findProduct(key.substring(0, colon), key.substring(colon + 1));
        }
        return null;
    }

    private static String stripQuoteSuffix(String id) {
        int hash = id.indexOf('#');
        return hash > 0 ? id.substring(0, hash) : id;
    }
}
