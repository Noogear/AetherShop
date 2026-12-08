package com.aether.shop.plugin.util;

import com.aether.common.MoneyParser;
import com.aether.economy.MoneyMath128;

import java.util.OptionalLong;

/** Overflow-safe minor-unit arithmetic and user price-input parsing helpers. */
public final class ShopMath {
    private ShopMath() {}

    public static long multiplyClamped(long unitMinor, long qty) {
        if (unitMinor <= 0L || qty <= 0L) return 0L;
        if (unitMinor > Long.MAX_VALUE / qty) return Long.MAX_VALUE;
        return unitMinor * qty;
    }

    public static long addClamped(long a, long b) {
        if (b > 0L && a > Long.MAX_VALUE - b) return Long.MAX_VALUE;
        if (b < 0L && a < Long.MIN_VALUE - b) return Long.MIN_VALUE;
        return a + b;
    }

    public static OptionalLong parsePriceMinor(String raw, int scale) {
        if (raw == null || raw.isBlank()) return OptionalLong.empty();
        MoneyParser.Result res = MoneyParser.parse(raw.trim(), scale, 0L, 1L, Long.MAX_VALUE);
        return res.valid() ? OptionalLong.of(res.amount()) : OptionalLong.empty();
    }

    public static String fmt(long minor, int scale, String symbol) {
        return (symbol != null ? symbol : "") + MoneyMath128.formatMinor(minor, scale);
    }
}
