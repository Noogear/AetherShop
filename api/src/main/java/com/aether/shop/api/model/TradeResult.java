package com.aether.shop.api.model;

import org.jetbrains.annotations.Nullable;

import java.util.Objects;

/** Immutable execution outcome of a shop transaction. */
public record TradeResult(
        boolean success,
        String statusCode,
        @Nullable TradeQuote quote,
        int actualQuantity,
        int escrowedItems,
        @Nullable String message
) {
    public TradeResult {
        Objects.requireNonNull(statusCode, "statusCode");
    }

    public static TradeResult ok(TradeQuote quote, int actualQuantity, int escrowedItems) {
        return new TradeResult(true, "OK", quote, actualQuantity, escrowedItems, null);
    }

    public static TradeResult fail(String statusCode, @Nullable TradeQuote quote, @Nullable String message) {
        return new TradeResult(false, statusCode, quote, 0, 0, message);
    }
}
