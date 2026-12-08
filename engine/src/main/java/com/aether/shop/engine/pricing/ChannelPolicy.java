package com.aether.shop.engine.pricing;

import com.aether.economy.ledger.TxChannel;

import java.util.EnumMap;
import java.util.Map;

/**
 * Channel-aware tax and dynamic pool stock-impact multipliers.
 * P2P channels exert zero stock impact on server liquidity pools.
 */
public record ChannelPolicy(double extraTaxRate, double stockImpact) {
    public static final ChannelPolicy DEFAULT_MANUAL = new ChannelPolicy(0.0, 1.0);
    public static final ChannelPolicy DEFAULT_SELL_CHEST = new ChannelPolicy(0.10, 1.25);
    public static final ChannelPolicy DEFAULT_MINION_AUTO = new ChannelPolicy(0.15, 1.50);
    public static final ChannelPolicy ZERO_IMPACT_P2P = new ChannelPolicy(0.0, 0.0);

    public ChannelPolicy {
        if (!Double.isFinite(extraTaxRate) || extraTaxRate < 0.0 || extraTaxRate >= 1.0) {
            throw new IllegalArgumentException("extraTaxRate must be in [0, 1): " + extraTaxRate);
        }
        if (!Double.isFinite(stockImpact) || stockImpact < 0.0) {
            throw new IllegalArgumentException("stockImpact must be >= 0: " + stockImpact);
        }
    }

    public static Map<TxChannel, ChannelPolicy> defaultMatrix() {
        EnumMap<TxChannel, ChannelPolicy> map = new EnumMap<>(TxChannel.class);
        map.put(TxChannel.MANUAL_GUI, DEFAULT_MANUAL);
        map.put(TxChannel.QUICK_SELL, DEFAULT_MANUAL);
        map.put(TxChannel.SELL_BASKET, DEFAULT_MANUAL);
        map.put(TxChannel.DEMAND_CONTRACT, DEFAULT_MANUAL);
        map.put(TxChannel.BLACK_MARKET, DEFAULT_MANUAL);
        map.put(TxChannel.SELL_CHEST, DEFAULT_SELL_CHEST);
        map.put(TxChannel.MINION_AUTO, DEFAULT_MINION_AUTO);
        map.put(TxChannel.PLAYER_SHOP, ZERO_IMPACT_P2P);
        map.put(TxChannel.AUCTION_BIN, ZERO_IMPACT_P2P);
        map.put(TxChannel.AUCTION_BID, ZERO_IMPACT_P2P);
        map.put(TxChannel.BUY_ORDER, ZERO_IMPACT_P2P);
        return Map.copyOf(map);
    }

    public static ChannelPolicy resolve(Map<TxChannel, ChannelPolicy> matrix, TxChannel channel) {
        if (matrix != null) {
            ChannelPolicy policy = matrix.get(channel);
            if (policy != null) return policy;
        }
        return switch (channel) {
            case SELL_CHEST -> DEFAULT_SELL_CHEST;
            case MINION_AUTO -> DEFAULT_MINION_AUTO;
            case PLAYER_SHOP, AUCTION_BIN, AUCTION_BID, BUY_ORDER -> ZERO_IMPACT_P2P;
            default -> DEFAULT_MANUAL;
        };
    }
}
