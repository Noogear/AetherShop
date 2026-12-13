package com.aether.shop.plugin.pshop;

import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.item.ItemSignature;
import com.aether.protection.ProtectionService;
import com.aether.protection.RegionQuotaService;
import com.aether.runtime.notify.BatchedPlayerNotifier;
import com.aether.runtime.spatial.BlockPos;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.storage.ShopTables;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * High-performance QuickShop-style single-item container PlayerShop engine.
 *
 * <p>Delegates spatial/price indexing to {@link PlayerShopSpatialIndex}, CRUD &amp; island lifecycle to
 * {@link PlayerShopLifecycle}, and atomic P2P settlement to {@link PlayerShopTransactionOps}.
 */
public final class PlayerShopService {

    public static final int MODE_SELLING = 0; // Shop owner sells items to customers
    public static final int MODE_BUYING = 1;  // Shop owner buys items from customers

    public record PlayerShop(
            UUID shopId,
            String world,
            int chunkX,
            int chunkZ,
            int blockX,
            int blockY,
            int blockZ,
            UUID ownerUuid,
            @Nullable UUID islandId,
            int containerKind,
            int tradeMode,
            long itemSigHash,
            String itemSigKey,
            byte[] itemBytes,
            String currencyKey,
            long unitPriceMinor,
            long cachedStock,
            Set<UUID> trustedUuids,
            long createdAtMs
    ) {
        public long chunkKey() { return packChunk(chunkX, chunkZ); }
        public long packedBlockPos() { return packBlock(blockX, blockY, blockZ); }
        public BlockPos blockPos() { return new BlockPos(world, blockX, blockY, blockZ); }

        public ItemStack prototype() {
            return itemBytes != null && itemBytes.length > 0
                    ? ItemStack.deserializeBytes(itemBytes)
                    : new ItemStack(org.bukkit.Material.BARRIER);
        }

        public ItemSignature signature() {
            return new ItemSignature(itemSigHash, itemSigKey, ItemSignature.MatchPolicy.EXACT);
        }

        public boolean isManager(UUID uuid) {
            return ownerUuid.equals(uuid) || trustedUuids.contains(uuid);
        }

        public PlayerShop withPrice(long newPrice) {
            return new PlayerShop(shopId, world, chunkX, chunkZ, blockX, blockY, blockZ, ownerUuid, islandId,
                    containerKind, tradeMode, itemSigHash, itemSigKey, itemBytes, currencyKey, newPrice,
                    cachedStock, trustedUuids, createdAtMs);
        }

        public PlayerShop withMode(int newMode) {
            return new PlayerShop(shopId, world, chunkX, chunkZ, blockX, blockY, blockZ, ownerUuid, islandId,
                    containerKind, newMode, itemSigHash, itemSigKey, itemBytes, currencyKey, unitPriceMinor,
                    cachedStock, trustedUuids, createdAtMs);
        }

        public PlayerShop withCachedStock(long stock) {
            return new PlayerShop(shopId, world, chunkX, chunkZ, blockX, blockY, blockZ, ownerUuid, islandId,
                    containerKind, tradeMode, itemSigHash, itemSigKey, itemBytes, currencyKey, unitPriceMinor,
                    Math.max(0L, stock), trustedUuids, createdAtMs);
        }

        public PlayerShop withOwner(UUID nextOwner) {
            return new PlayerShop(shopId, world, chunkX, chunkZ, blockX, blockY, blockZ, nextOwner, islandId,
                    containerKind, tradeMode, itemSigHash, itemSigKey, itemBytes, currencyKey, unitPriceMinor,
                    cachedStock, trustedUuids, createdAtMs);
        }

        public PlayerShop withTrusted(Set<UUID> nextTrusted) {
            return new PlayerShop(shopId, world, chunkX, chunkZ, blockX, blockY, blockZ, ownerUuid, islandId,
                    containerKind, tradeMode, itemSigHash, itemSigKey, itemBytes, currencyKey, unitPriceMinor,
                    cachedStock, Set.copyOf(nextTrusted), createdAtMs);
        }

        public ShopTables.PlayerShopRow toRow() {
            StringBuilder sb = new StringBuilder();
            for (UUID u : trustedUuids) {
                if (!sb.isEmpty()) sb.append(',');
                sb.append(u);
            }
            return new ShopTables.PlayerShopRow(
                    shopId, world, chunkX, chunkZ, blockX, blockY, blockZ, ownerUuid, islandId,
                    containerKind, tradeMode, itemSigHash, itemSigKey, itemBytes, currencyKey,
                    unitPriceMinor, cachedStock, sb.toString(), createdAtMs
            );
        }

        public static PlayerShop fromRow(ShopTables.PlayerShopRow row) {
            Set<UUID> trusted = ConcurrentHashMap.newKeySet();
            if (row.trustedJson() != null && !row.trustedJson().isBlank()) {
                for (String token : row.trustedJson().split(",")) {
                    try {
                        String t = token.trim();
                        if (!t.isEmpty()) trusted.add(UUID.fromString(t));
                    } catch (IllegalArgumentException ignored) {}
                }
            }
            return new PlayerShop(
                    row.shopId(), row.world(), row.chunkX(), row.chunkZ(), row.blockX(), row.blockY(), row.blockZ(),
                    row.ownerUuid(), row.islandId(), row.containerKind(), row.tradeMode(),
                    row.itemSigHash(), row.itemSigKey(), row.itemBytes(), row.currencyKey(),
                    row.unitPriceMinor(), row.cachedStock(), Set.copyOf(trusted), row.createdAtMs()
            );
        }
    }

    public record OpResult(boolean success, String code, @Nullable PlayerShop shop, long grossMinor, long taxMinor, int qty, int escrowed) {
        public static OpResult fail(String code) { return new OpResult(false, code, null, 0L, 0L, 0, 0); }
        public static OpResult ok(PlayerShop shop, long gross, long tax, int qty, int escrowed) {
            return new OpResult(true, "OK", shop, gross, tax, qty, escrowed);
        }
    }

    public record OwnerSaleBatch(
            AtomicInteger tradeCount,
            AtomicLong totalItems,
            ConcurrentHashMap<String, AtomicLong> currencyNetMinor
    ) {
        public static OwnerSaleBatch empty() {
            return new OwnerSaleBatch(new AtomicInteger(), new AtomicLong(), new ConcurrentHashMap<>());
        }
    }

    public interface ShopVisualListener {
        void onShopActivated(PlayerShop shop);
        void onShopUpdated(PlayerShop shop);
        void onShopDeactivated(UUID shopId);
    }

    private volatile ShopPluginConfig config;
    private volatile @Nullable ShopVisualListener visualListener;

    private final PlayerShopSpatialIndex spatialIndex = new PlayerShopSpatialIndex();
    private final PlayerShopLifecycle lifecycle;
    private final PlayerShopTransactionOps txOps;

    public PlayerShopService(
            @Nullable Plugin plugin,
            ShopDatabase db,
            EscrowService escrow,
            TransactionGate gate,
            ShopPluginConfig config,
            Supplier<EconomyLedgerService> ledgerSupplier,
            @Nullable ProtectionService protection,
            @Nullable RegionQuotaService quotaService,
            @Nullable BatchedPlayerNotifier<OwnerSaleBatch> ownerNotifier
    ) throws SQLException {
        Objects.requireNonNull(db, "db");
        Objects.requireNonNull(escrow, "escrow");
        Objects.requireNonNull(gate, "gate");
        this.config = Objects.requireNonNull(config, "config");
        Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.lifecycle = new PlayerShopLifecycle(plugin, this, spatialIndex, db, escrow, ledgerSupplier, protection, quotaService);
        this.txOps = new PlayerShopTransactionOps(this, spatialIndex, escrow, gate, ledgerSupplier, protection, ownerNotifier);
        this.lifecycle.hydrateFromDatabase();
    }

    public void setConfig(ShopPluginConfig config) { this.config = Objects.requireNonNull(config, "config"); }
    public void setVisualListener(@Nullable ShopVisualListener visualListener) { this.visualListener = visualListener; }
    public PlayerShopSpatialIndex spatialIndex() { return spatialIndex; }
    ShopPluginConfig config() { return config; }
    @Nullable ShopVisualListener visualListener() { return visualListener; }

    // ==================== Lookups & Global Price Index ====================

    public @Nullable PlayerShop get(UUID shopId) { return spatialIndex.get(shopId); }
    public @Nullable PlayerShop findAt(String world, int x, int y, int z) { return spatialIndex.findAt(world, x, y, z); }
    public @Nullable PlayerShop findAt(Block block) { return lifecycle.findAt(block); }
    public List<PlayerShop> shopsInChunk(String world, int cx, int cz) { return spatialIndex.shopsInChunk(world, cx, cz); }
    public List<PlayerShop> shopsByOwner(UUID ownerUuid) { return spatialIndex.shopsByOwner(ownerUuid); }
    public List<PlayerShop> allShops() { return spatialIndex.allShops(); }
    public List<PlayerShop> browseByItemKey(String itemSigKey, int mode, int limit) { return spatialIndex.browseByItemKey(itemSigKey, mode, limit); }
    public List<PlayerShop> browseAll(@Nullable String searchQuery, @Nullable String currencyFilter, int modeFilter, String sortMode) {
        return spatialIndex.browseAll(searchQuery, currencyFilter, modeFilter, sortMode);
    }
    public int totalShopCount() { return spatialIndex.totalShopCount(); }

    // ==================== Lazy Chunk Activation & Lifecycle ====================

    public void onChunkLoad(String world, int cx, int cz) { lifecycle.onChunkLoad(world, cx, cz); }
    public void onChunkUnload(String world, int cx, int cz) { lifecycle.onChunkUnload(world, cx, cz); }
    public void activateAlreadyLoadedChunks() { lifecycle.activateAlreadyLoadedChunks(); }

    public OpResult createShop(Player creator, Block containerBlock, ItemStack itemPrototype,
                               int tradeMode, String currencyKey, long unitPriceMinor) {
        return lifecycle.createShop(creator, containerBlock, itemPrototype, tradeMode, currencyKey, unitPriceMinor);
    }

    public PlayerShop registerDirect(PlayerShop shop) { return lifecycle.registerDirect(shop); }
    public OpResult reprice(Player actor, UUID shopId, long newUnitPriceMinor, boolean adminBypass) { return lifecycle.reprice(actor, shopId, newUnitPriceMinor, adminBypass); }
    public OpResult toggleMode(Player actor, UUID shopId, boolean adminBypass) { return lifecycle.toggleMode(actor, shopId, adminBypass); }
    public OpResult deleteShop(@Nullable Player actor, UUID shopId, boolean adminBypass) { return lifecycle.deleteShop(actor, shopId, adminBypass); }
    public void updateCachedStock(UUID shopId, long actualStock) { lifecycle.updateCachedStock(shopId, actualStock); }
    public void syncLiveStock(Block block) { lifecycle.syncLiveStock(block); }
    public OpResult addTrusted(Player actor, UUID shopId, UUID targetUuid, boolean adminBypass) { return lifecycle.addTrusted(actor, shopId, targetUuid, adminBypass); }
    public OpResult removeTrusted(Player actor, UUID shopId, UUID targetUuid, boolean adminBypass) { return lifecycle.removeTrusted(actor, shopId, targetUuid, adminBypass); }

    // ==================== Atomic Trade & Island Hooks ====================

    public OpResult trade(Player shopper, UUID shopId, int quantity) { return txOps.trade(shopper, shopId, quantity); }
    public int liquidateIsland(UUID islandId) { return lifecycle.liquidateIsland(islandId); }
    public int transferIslandOwner(UUID islandId, UUID newOwnerUuid) { return lifecycle.transferIslandOwner(islandId, newOwnerUuid); }

    public static long packChunk(int cx, int cz) { return PlayerShopSpatialIndex.packChunk(cx, cz); }
    public static long packBlock(int x, int y, int z) { return PlayerShopSpatialIndex.packBlock(x, y, z); }
}
