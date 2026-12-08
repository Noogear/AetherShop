package com.aether.shop.plugin.storage;

import com.aether.database.annotation.BlobSize;
import com.aether.database.annotation.Column;
import com.aether.database.annotation.Id;
import com.aether.database.annotation.Index;
import com.aether.database.annotation.Table;
import org.jetbrains.annotations.Nullable;

import java.util.UUID;

/**
 * Compile-time generated SQLite WAL tables for {@code AetherShop/data/shop.db}.
 * Uses {@code WITHOUT ROWID} clustered indexes on hot KV/time-series tables to minimize disk I/O.
 */
public final class ShopTables {
    private ShopTables() {}

    @Table(value = "market_state", withoutRowId = true)
    public record MarketStateRow(
            @Id @Column(length = 96) String poolId,
            double stockUnits,
            double emaActive24h,
            @Column(defaultSql = "0") long volBuy24h,
            @Column(defaultSql = "0") long volSell24h,
            long lastUpdatedMs
    ) {}

    @Table(value = "market_candles", withoutRowId = true)
    public record MarketCandleRow(
            @Id @Column(length = 96) String poolId,
            @Id long bucketHour,
            long openBuyMinor,
            long highBuyMinor,
            long lowBuyMinor,
            long closeBuyMinor,
            long closeSellMinor,
            @Column(defaultSql = "0") long buyVol,
            @Column(defaultSql = "0") long sellVol
    ) {}

    @Table(value = "player_limits", withoutRowId = true)
    public record PlayerLimitRow(
            @Id @Column(length = 40) String ownerKey,
            @Id @Column(length = 128) String scopeKey,
            @Column(defaultSql = "0") long boughtCount,
            @Column(defaultSql = "0") long soldCount,
            long resetAtMs
    ) {}

    @Table(value = "custom_vars", withoutRowId = true)
    public record CustomVarRow(
            @Id @Column(length = 40) String ownerKey,
            @Id @Column(length = 96) String varId,
            @Column(defaultSql = "0") double numericVal,
            @Nullable @Column(length = 256) String textVal,
            long resetAtMs
    ) {}

    @Table(value = "rotations", withoutRowId = true)
    public record RotationRow(
            @Id @Column(length = 96) String rotationId,
            long nextResetMs,
            @Column(length = 2048) String payloadJson
    ) {}

    @Table(value = "contracts", withoutRowId = true)
    public record ContractRow(
            @Id @Column(length = 96) String contractId,
            @Column(length = 96) String poolId,
            @Column(length = 128) String itemKey,
            int bonusPpm,
            long quotaTotal,
            @Column(defaultSql = "0") long quotaFilled,
            long playerQuota,
            @Nullable @Column(length = 64) String extraCurrency,
            double extraPerUnit,
            long expiresAtMs
    ) {}

    @Table("player_shops")
    @Index(name = "pshop_pos", columns = {"world", "block_x", "block_y", "block_z"}, unique = true)
    @Index(name = "pshop_chunk", columns = {"world", "chunk_x", "chunk_z"})
    @Index(name = "pshop_owner", columns = {"owner_uuid"})
    @Index(name = "pshop_sig", columns = {"item_sig_hash", "trade_mode", "unit_price_minor"})
    public record PlayerShopRow(
            @Id UUID shopId,
            @Column(length = 64) String world,
            int chunkX,
            int chunkZ,
            int blockX,
            int blockY,
            int blockZ,
            UUID ownerUuid,
            @Nullable UUID islandId,
            int containerKind, // 0=VANILLA, 1=AETHER_STORAGE, 2=AETHER_REGULAR
            int tradeMode,     // 0=SELLING_TO_PLAYERS, 1=BUYING_FROM_PLAYERS
            long itemSigHash,
            @Column(length = 512) String itemSigKey,
            @Column(blob = BlobSize.LONG) byte[] itemBytes,
            @Column(length = 64) String currencyKey,
            long unitPriceMinor,
            @Column(defaultSql = "0") long cachedStock,
            @Column(length = 2048) String trustedJson,
            long createdAtMs
    ) {}

    @Table("auctions")
    @Index(name = "ah_active_exp", columns = {"status", "expires_at_ms"})
    @Index(name = "ah_sig", columns = {"status", "item_sig_hash", "current_price"})
    public record AuctionRow(
            @Id UUID auctionId,
            int mode,   // 0=BIN, 1=BID
            int status, // 0=ACTIVE, 1=SOLD, 2=EXPIRED, 3=CANCELLED
            UUID sellerUuid,
            long itemSigHash,
            @Column(length = 512) String itemSigKey,
            @Column(blob = BlobSize.LONG) byte[] itemBytes,
            @Column(length = 64) String currencyKey,
            long startPrice,
            long currentPrice,
            @Column(defaultSql = "0") long buyoutPrice,
            @Nullable UUID highestBidder,
            @Column(defaultSql = "0") int extensionsUsed,
            long createdAtMs,
            long expiresAtMs
    ) {}

    @Table("buy_orders")
    @Index(name = "bo_match", columns = {"status", "item_sig_hash", "unit_price_minor", "created_at_ms"})
    public record BuyOrderRow(
            @Id UUID orderId,
            int status, // 0=ACTIVE, 1=FILLED, 2=CANCELLED, 3=EXPIRED
            UUID buyerUuid,
            long itemSigHash,
            @Column(length = 512) String itemSigKey,
            @Column(blob = BlobSize.LONG) byte[] itemBytes,
            @Column(length = 64) String currencyKey,
            long unitPriceMinor,
            int qtyTotal,
            @Column(defaultSql = "0") int qtyFilled,
            long escrowRemaining,
            long createdAtMs,
            long expiresAtMs
    ) {}

    @Table("escrow")
    @Index(name = "escrow_owner", columns = {"owner_uuid", "status", "created_at_ms"})
    public record EscrowRow(
            @Id UUID escrowId,
            UUID ownerUuid,
            int kind, // 0=ITEM, 1=CURRENCY
            @Nullable @Column(length = 64) String currencyKey,
            @Column(defaultSql = "0") long amountMinor,
            @Nullable @Column(blob = BlobSize.LONG) byte[] itemBytes,
            @Column(defaultSql = "0") int itemQty,
            @Column(length = 64) String sourceTag,
            int status, // 0=PENDING, 1=CLAIMED
            long createdAtMs
    ) {}
}
