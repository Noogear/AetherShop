package com.aether.shop.api.model;

import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.TxChannel;
import com.aether.economy.pricing.PricingEngineSPI.TradeSide;
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/** Pure side-effect-free quote produced by AetherShop's TransactionPipeline. */
public record TradeQuote(
        UUID quoteId,
        String shopId,
        String productId,
        @Nullable String poolId,
        TradeSide side,
        TxChannel channel,
        @Nullable UUID actorUuid,
        int quantity,
        CurrencyId currency,
        long grossMinor,
        long channelTaxMinor,
        long netMinor,
        @Nullable CurrencyId overflowCurrency,
        long overflowMinor,
        long unitBuyMinor,
        long unitSellMinor,
        boolean previewOnly,
        Map<CurrencyId, Long> currencyLegs
) {
    public TradeQuote(UUID quoteId, String shopId, String productId, @Nullable String poolId,
                      TradeSide side, TxChannel channel, @Nullable UUID actorUuid, int quantity,
                      CurrencyId currency, long grossMinor, long channelTaxMinor, long netMinor,
                      @Nullable CurrencyId overflowCurrency, long overflowMinor, long unitBuyMinor,
                      long unitSellMinor, boolean previewOnly) {
        this(quoteId, shopId, productId, poolId, side, channel, actorUuid, quantity,
                currency, grossMinor, channelTaxMinor, netMinor, overflowCurrency, overflowMinor,
                unitBuyMinor, unitSellMinor, previewOnly, Map.of());
    }
    public TradeQuote {
        Objects.requireNonNull(quoteId, "quoteId");
        Objects.requireNonNull(shopId, "shopId");
        Objects.requireNonNull(productId, "productId");
        Objects.requireNonNull(side, "side");
        Objects.requireNonNull(channel, "channel");
        Objects.requireNonNull(currency, "currency");
        currencyLegs = Map.copyOf(currencyLegs);
        if (quantity < 0) throw new IllegalArgumentException("Negative quantity");
    }

    public TradeQuote withNetMinor(long updatedNetMinor) {
        return new TradeQuote(quoteId, shopId, productId, poolId, side, channel, actorUuid,
                quantity, currency, grossMinor, channelTaxMinor, Math.max(0L, updatedNetMinor),
                overflowCurrency, overflowMinor, unitBuyMinor, unitSellMinor, previewOnly, currencyLegs);
    }

    public TradeQuote withPriceMultiplier(double multiplier) {
        boolean buy = side == TradeSide.BUY;
        long amount = Math.max(0L, (long) (buy ? Math.ceil(netMinor * multiplier) : Math.floor(netMinor * multiplier)));
        if (currencyLegs.isEmpty()) return withNetMinor(amount);
        var adjusted = new java.util.LinkedHashMap<CurrencyId, Long>();
        currencyLegs.forEach((key, value) -> {
            var scaled = (long) (buy ? Math.ceil(value * multiplier) : Math.floor(value * multiplier));
            if (scaled > 0) adjusted.put(key, scaled);
        });
        return new TradeQuote(quoteId, shopId, productId, poolId, side, channel, actorUuid, quantity, currency,
                grossMinor, channelTaxMinor, amount, overflowCurrency, overflowMinor, unitBuyMinor, unitSellMinor,
                previewOnly, adjusted);
    }
}
