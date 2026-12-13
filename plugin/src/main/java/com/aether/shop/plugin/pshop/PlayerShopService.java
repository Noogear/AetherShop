package com.aether.shop.plugin.pshop;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.TxChannel;
import com.aether.item.InventoryOps;
import com.aether.item.ItemSignature;
import com.aether.protection.ProtectionService;
import com.aether.protection.RegionIdentity;
import com.aether.protection.RegionQuotaService;
import com.aether.runtime.notify.BatchedPlayerNotifier;
import com.aether.runtime.spatial.BlockPos;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.hook.EcosystemBridges;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.storage.ShopTables;
import com.aether.shop.plugin.util.ShopMath;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Chest;
import org.bukkit.block.DoubleChest;
import org.bukkit.entity.Player;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.OptionalInt;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.Supplier;

/**
 * High-performance QuickShop-style single-item container PlayerShop engine.
 *
 * <p>Architectural guarantees:
 * <ul>
 *   <li>Dual primitive FastUtil spatial index ({@code world -> chunkKey -> shops} &amp; {@code world -> blockPos -> shop});</li>
 *   <li>Lazy chunk activation — NEVER forces chunk loading on boot, reload, browse, or island cleanup;</li>
 *   <li>Global O(log N) price-comparison index sorted by best price per {@link ItemSignature};</li>
 *   <li>100% atomic single-tx P2P ledger settlement ({@code buyer <-> owner + TAX_SINK});</li>
 *   <li>Payable-only currency enforcement &amp; island liquidation draining remaining stock into SQLite {@link EscrowService}.</li>
 * </ul>
 */
public final class PlayerShopService {

    public static final int MODE_SELLING = 0; // Shop owner sells items to customers
    public static final int MODE_BUYING = 1;  // Shop owner buys items from customers

    private static final java.time.Duration LEASE = java.time.Duration.ofSeconds(10);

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
        public long chunkKey() {
            return packChunk(chunkX, chunkZ);
        }

        public long packedBlockPos() {
            return packBlock(blockX, blockY, blockZ);
        }

        public BlockPos blockPos() {
            return new BlockPos(world, blockX, blockY, blockZ);
        }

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
            java.util.concurrent.atomic.AtomicInteger tradeCount,
            java.util.concurrent.atomic.AtomicLong totalItems,
            ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong> currencyNetMinor
    ) {
        public static OwnerSaleBatch empty() {
            return new OwnerSaleBatch(new java.util.concurrent.atomic.AtomicInteger(),
                    new java.util.concurrent.atomic.AtomicLong(), new ConcurrentHashMap<>());
        }
    }

    public interface ShopVisualListener {
        void onShopActivated(PlayerShop shop);
        void onShopUpdated(PlayerShop shop);
        void onShopDeactivated(UUID shopId);
    }

    private static final Comparator<PlayerShop> PRICE_COMPARE = (a, b) -> {
        int cmp = Integer.compare(a.tradeMode(), b.tradeMode());
        if (cmp != 0) return cmp;
        // SELLING_TO_PLAYERS: cheapest first; BUYING_FROM_PLAYERS: highest bid first
        cmp = a.tradeMode() == MODE_SELLING
                ? Long.compare(a.unitPriceMinor(), b.unitPriceMinor())
                : Long.compare(b.unitPriceMinor(), a.unitPriceMinor());
        if (cmp != 0) return cmp;
        cmp = Long.compare(a.createdAtMs(), b.createdAtMs());
        if (cmp != 0) return cmp;
        return a.shopId().compareTo(b.shopId());
    };

    private static final class WorldSpatialIndex {
        final Long2ObjectOpenHashMap<List<PlayerShop>> byChunk = new Long2ObjectOpenHashMap<>();
        final Long2ObjectOpenHashMap<PlayerShop> byBlock = new Long2ObjectOpenHashMap<>();
        final LongOpenHashSet loadedChunks = new LongOpenHashSet();
    }

    private final @Nullable Plugin plugin;
    private final ShopDatabase db;
    private final EscrowService escrow;
    private final TransactionGate gate;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final @Nullable ProtectionService protection;
    private final @Nullable RegionQuotaService quotaService;
    private final @Nullable BatchedPlayerNotifier<OwnerSaleBatch> ownerNotifier;
    private volatile ShopPluginConfig config;
    private volatile @Nullable ShopVisualListener visualListener;

    private final ConcurrentHashMap<UUID, PlayerShop> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WorldSpatialIndex> worlds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NavigableSet<PlayerShop>> byItemKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> byOwner = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> byIsland = new ConcurrentHashMap<>();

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
        this.plugin = plugin;
        this.db = Objects.requireNonNull(db, "db");
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.config = Objects.requireNonNull(config, "config");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.protection = protection;
        this.quotaService = quotaService;
        this.ownerNotifier = ownerNotifier;
        hydrateFromDatabase();
    }

    public void setConfig(ShopPluginConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public void setVisualListener(@Nullable ShopVisualListener visualListener) {
        this.visualListener = visualListener;
    }

    private void hydrateFromDatabase() throws SQLException {
        db.raw().read(s -> {
            s.repo(com.aether.shop.plugin.storage.PlayerShopRowTable.INSTANCE).findAll(row -> {
                indexInMemory(PlayerShop.fromRow(row));
            });
            return null;
        });
    }

    // ==================== Lookups & Global Price Index ====================

    public @Nullable PlayerShop get(UUID shopId) {
        return shopId == null ? null : byId.get(shopId);
    }

    public @Nullable PlayerShop findAt(String world, int x, int y, int z) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return null;
        synchronized (wi) {
            return wi.byBlock.get(packBlock(x, y, z));
        }
    }

    public @Nullable PlayerShop findAt(Block block) {
        if (block == null) return null;
        PlayerShop direct = findAt(block.getWorld().getName(), block.getX(), block.getY(), block.getZ());
        if (direct != null) return direct;
        // Also check the paired half of a vanilla DoubleChest
        Block other = otherDoubleChestBlock(block);
        if (other != null) {
            return findAt(other.getWorld().getName(), other.getX(), other.getY(), other.getZ());
        }
        return null;
    }

    public List<PlayerShop> shopsInChunk(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return List.of();
        synchronized (wi) {
            List<PlayerShop> list = wi.byChunk.get(packChunk(cx, cz));
            return list == null ? List.of() : List.copyOf(list);
        }
    }

    public List<PlayerShop> shopsByOwner(UUID ownerUuid) {
        Set<UUID> ids = byOwner.get(ownerUuid);
        if (ids == null || ids.isEmpty()) return List.of();
        List<PlayerShop> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            PlayerShop s = byId.get(id);
            if (s != null) out.add(s);
        }
        return out;
    }

    public List<PlayerShop> allShops() {
        return List.copyOf(byId.values());
    }

    public List<PlayerShop> browseByItemKey(String itemSigKey, int mode, int limit) {
        NavigableSet<PlayerShop> set = byItemKey.get(itemSigKey);
        if (set == null || set.isEmpty()) return List.of();
        List<PlayerShop> out = new ArrayList<>(Math.min(limit, set.size()));
        for (PlayerShop s : set) {
            if (s.tradeMode() == mode && (mode == MODE_BUYING || s.cachedStock() > 0L)) {
                out.add(s);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

    public List<PlayerShop> browseAll(@Nullable String searchQuery, @Nullable String currencyFilter, int modeFilter, String sortMode) {
        String q = searchQuery != null && !searchQuery.isBlank() ? searchQuery.trim().toLowerCase(Locale.ROOT) : null;
        List<PlayerShop> out = new ArrayList<>();
        for (PlayerShop s : byId.values()) {
            if (modeFilter >= 0 && s.tradeMode() != modeFilter) continue;
            if (currencyFilter != null && !currencyFilter.isBlank() && !s.currencyKey().equalsIgnoreCase(currencyFilter)) continue;
            if (q != null && !s.itemSigKey().toLowerCase(Locale.ROOT).contains(q)) continue;
            out.add(s);
        }
        Comparator<PlayerShop> cmp = switch (sortMode == null ? "PRICE_ASC" : sortMode.toUpperCase(Locale.ROOT)) {
            case "PRICE_DESC" -> Comparator.comparingLong(PlayerShop::unitPriceMinor).reversed();
            case "STOCK_DESC" -> Comparator.comparingLong(PlayerShop::cachedStock).reversed();
            case "NEWEST" -> Comparator.comparingLong(PlayerShop::createdAtMs).reversed();
            default -> Comparator.comparingLong(PlayerShop::unitPriceMinor);
        };
        out.sort(cmp.thenComparing(PlayerShop::shopId));
        return out;
    }

    public int totalShopCount() { return byId.size(); }

    // ==================== Lazy Chunk Activation (ZERO Forced Loading!) ====================

    public void onChunkLoad(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.computeIfAbsent(normalizeWorld(world), _ -> new WorldSpatialIndex());
        List<PlayerShop> shops;
        synchronized (wi) {
            long ck = packChunk(cx, cz);
            wi.loadedChunks.add(ck);
            List<PlayerShop> list = wi.byChunk.get(ck);
            shops = list == null ? List.of() : List.copyOf(list);
        }
        ShopVisualListener listener = this.visualListener;
        if (listener != null) {
            for (PlayerShop shop : shops) {
                listener.onShopActivated(shop);
            }
        }
    }

    public void onChunkUnload(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return;
        List<PlayerShop> shops;
        synchronized (wi) {
            long ck = packChunk(cx, cz);
            wi.loadedChunks.remove(ck);
            List<PlayerShop> list = wi.byChunk.get(ck);
            shops = list == null ? List.of() : List.copyOf(list);
        }
        ShopVisualListener listener = this.visualListener;
        if (listener != null) {
            for (PlayerShop shop : shops) {
                listener.onShopDeactivated(shop.shopId());
            }
        }
    }

    /** Activates holograms only for known shop chunks ALREADY loaded by the server on startup (Folia region-safe, never forces loads). */
    public void activateAlreadyLoadedChunks() {
        if (Bukkit.getServer() == null) return;
        for (var entry : worlds.entrySet()) {
            String worldName = entry.getKey();
            World w = Bukkit.getWorld(worldName);
            if (w == null) continue;
            long[] chunkKeys;
            WorldSpatialIndex wi = entry.getValue();
            synchronized (wi) {
                chunkKeys = wi.byChunk.keySet().toLongArray();
            }
            for (long ck : chunkKeys) {
                int cx = (int) (ck >> 32);
                int cz = (int) ck;
                if (plugin != null && plugin.isEnabled()) {
                    Bukkit.getRegionScheduler().execute(plugin, w, cx, cz, () -> {
                        if (w.isChunkLoaded(cx, cz)) {
                            onChunkLoad(worldName, cx, cz);
                        }
                    });
                } else if (w.isChunkLoaded(cx, cz)) {
                    onChunkLoad(worldName, cx, cz);
                }
            }
        }
    }

    // ==================== Create / Modify / Delete ====================

    public OpResult createShop(
            Player creator,
            Block containerBlock,
            ItemStack itemPrototype,
            int tradeMode,
            String currencyKey,
            long unitPriceMinor
    ) {
        if (!config.playerShopEnabled()) return OpResult.fail("DISABLED");
        if (creator == null || containerBlock == null || itemPrototype == null || itemPrototype.getType().isAir()) {
            return OpResult.fail("INVALID_ARGS");
        }
        if (unitPriceMinor <= 0L) return OpResult.fail("INVALID_PRICE");

        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return OpResult.fail("ECONOMY_UNAVAILABLE");
        CurrencySpec spec = ledger.currencies().find(currencyKey).orElse(null);
        if (spec == null || !spec.payable()) {
            return OpResult.fail("CURRENCY_NOT_PAYABLE");
        }

        if (protection != null && !protection.canCreateShop(creator, containerBlock)) {
            return OpResult.fail("NO_PERMISSION");
        }
        if (findAt(containerBlock) != null) {
            return OpResult.fail("ALREADY_EXISTS");
        }
        ShopStockContainer container = ShopStockContainer.resolve(containerBlock);
        if (container == null) {
            return OpResult.fail("NOT_A_CONTAINER");
        }

        // Check region quota (AetherSky Upgrade Tree "shop_slots") or default personal quota
        UUID islandId = EcosystemBridges.resolveIslandIdAt(containerBlock.getLocation());
        int maxSlots = config.playerShopDefaultQuota();
        if (quotaService != null) {
            RegionIdentity region = quotaService.resolveRegion(containerBlock.getLocation());
            OptionalInt resolved = quotaService.resolveQuota(region, "shop_slots");
            if (resolved.isPresent()) maxSlots = resolved.getAsInt();
        }
        if (!creator.hasPermission("aethershop.admin")) {
            int currentCount = islandId != null
                    ? byIsland.getOrDefault(islandId, Set.of()).size()
                    : byOwner.getOrDefault(creator.getUniqueId(), Set.of()).size();
            if (currentCount >= maxSlots) {
                return OpResult.fail("QUOTA_EXCEEDED");
            }
        }

        ItemStack single = itemPrototype.asOne();
        ItemSignature sig = ItemSignature.of(single, ItemSignature.MatchPolicy.EXACT);
        long initialStock = container.countMatching(sig, single);
        UUID shopId = UUID.randomUUID();
        PlayerShop shop = new PlayerShop(
                shopId,
                containerBlock.getWorld().getName(),
                containerBlock.getX() >> 4,
                containerBlock.getZ() >> 4,
                containerBlock.getX(),
                containerBlock.getY(),
                containerBlock.getZ(),
                creator.getUniqueId(),
                islandId,
                container.kind(),
                tradeMode == MODE_BUYING ? MODE_BUYING : MODE_SELLING,
                sig.fastHash64(),
                sig.canonicalKey(),
                single.serializeAsBytes(),
                spec.id().key(),
                unitPriceMinor,
                initialStock,
                Set.of(),
                System.currentTimeMillis()
        );

        indexInMemory(shop);
        db.playerShops.upsertGroupedAsync(shop.toRow());
        ShopVisualListener listener = this.visualListener;
        if (listener != null) listener.onShopActivated(shop);
        return OpResult.ok(shop, 0L, 0L, 0, 0);
    }

    /** Pure-JVM/test-friendly registration helper (bypasses live Bukkit block lookup). */
    public PlayerShop registerDirect(PlayerShop shop) {
        indexInMemory(shop);
        db.playerShops.upsertGroupedAsync(shop.toRow());
        ShopVisualListener listener = this.visualListener;
        if (listener != null) listener.onShopActivated(shop);
        return shop;
    }

    public OpResult reprice(Player actor, UUID shopId, long newUnitPriceMinor, boolean adminBypass) {
        if (newUnitPriceMinor <= 0L) return OpResult.fail("INVALID_PRICE");
        PlayerShop old = byId.get(shopId);
        if (old == null) return OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.isManager(actor.getUniqueId())) return OpResult.fail("NOT_OWNER");
        PlayerShop updated = old.withPrice(newUnitPriceMinor);
        replaceInMemory(old, updated);
        db.playerShops.upsertGroupedAsync(updated.toRow());
        ShopVisualListener listener = this.visualListener;
        if (listener != null) listener.onShopUpdated(updated);
        return OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    public OpResult toggleMode(Player actor, UUID shopId, boolean adminBypass) {
        PlayerShop old = byId.get(shopId);
        if (old == null) return OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.isManager(actor.getUniqueId())) return OpResult.fail("NOT_OWNER");
        int nextMode = old.tradeMode() == MODE_SELLING ? MODE_BUYING : MODE_SELLING;
        PlayerShop updated = old.withMode(nextMode);
        replaceInMemory(old, updated);
        db.playerShops.upsertGroupedAsync(updated.toRow());
        ShopVisualListener listener = this.visualListener;
        if (listener != null) listener.onShopUpdated(updated);
        return OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    public OpResult deleteShop(@Nullable Player actor, UUID shopId, boolean adminBypass) {
        PlayerShop existing = byId.get(shopId);
        if (existing == null) return OpResult.fail("NOT_FOUND");
        if (!adminBypass && (actor == null || !existing.isManager(actor.getUniqueId()))) {
            return OpResult.fail("NOT_OWNER");
        }
        removeFromMemory(existing);
        db.playerShops.deleteByIdGroupedAsync(shopId);
        ShopVisualListener listener = this.visualListener;
        if (listener != null) listener.onShopDeactivated(shopId);
        return OpResult.ok(existing, 0L, 0L, 0, 0);
    }

    public void updateCachedStock(UUID shopId, long actualStock) {
        PlayerShop old = byId.get(shopId);
        if (old == null || old.cachedStock() == actualStock) return;
        PlayerShop updated = old.withCachedStock(actualStock);
        replaceInMemory(old, updated);
        db.playerShops.upsertGroupedAsync(updated.toRow());
        ShopVisualListener listener = this.visualListener;
        if (listener != null) listener.onShopUpdated(updated);
    }

    /** Immediately recounts live container stock at {@code block} (region thread) and refreshes hologram if changed. */
    public void syncLiveStock(Block block) {
        if (block == null) return;
        PlayerShop shop = findAt(block);
        if (shop == null) return;
        ShopStockContainer container = ShopStockContainer.resolve(block);
        if (container == null) return;
        long actual = container.countMatching(shop.signature(), shop.prototype());
        updateCachedStock(shop.shopId(), actual);
    }

    public OpResult addTrusted(Player actor, UUID shopId, UUID targetUuid, boolean adminBypass) {
        if (targetUuid == null) return OpResult.fail("INVALID_ARGS");
        PlayerShop old = byId.get(shopId);
        if (old == null) return OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.ownerUuid().equals(actor.getUniqueId())) return OpResult.fail("NOT_OWNER");
        if (old.trustedUuids().contains(targetUuid) || old.ownerUuid().equals(targetUuid)) {
            return OpResult.ok(old, 0L, 0L, 0, 0);
        }
        Set<UUID> next = new java.util.HashSet<>(old.trustedUuids());
        next.add(targetUuid);
        PlayerShop updated = old.withTrusted(next);
        replaceInMemory(old, updated);
        db.playerShops.upsertGroupedAsync(updated.toRow());
        return OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    public OpResult removeTrusted(Player actor, UUID shopId, UUID targetUuid, boolean adminBypass) {
        if (targetUuid == null) return OpResult.fail("INVALID_ARGS");
        PlayerShop old = byId.get(shopId);
        if (old == null) return OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.ownerUuid().equals(actor.getUniqueId())) return OpResult.fail("NOT_OWNER");
        if (!old.trustedUuids().contains(targetUuid)) return OpResult.ok(old, 0L, 0L, 0, 0);
        Set<UUID> next = new java.util.HashSet<>(old.trustedUuids());
        next.remove(targetUuid);
        PlayerShop updated = old.withTrusted(next);
        replaceInMemory(old, updated);
        db.playerShops.upsertGroupedAsync(updated.toRow());
        return OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    // ==================== Atomic Trade Execution ====================

    /**
     * Executes an atomic customer trade against a PlayerShop (must be invoked on the shop block's
     * owning region thread, or synchronized with the player's entity thread on Paper).
     */
    public OpResult trade(Player shopper, UUID shopId, int quantity) {
        if (!config.playerShopEnabled()) return OpResult.fail("DISABLED");
        if (shopper == null || shopId == null || quantity <= 0) return OpResult.fail("INVALID_ARGS");

        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return OpResult.fail("ECONOMY_UNAVAILABLE");

        var actorPermit = gate.tryAcquire("shop_actor", shopper.getUniqueId().toString(), LEASE).orElse(null);
        if (actorPermit == null) return OpResult.fail("BUSY");
        try (actorPermit) {
            var shopPermit = gate.tryAcquire("pshop", shopId.toString(), LEASE).orElse(null);
            if (shopPermit == null) return OpResult.fail("BUSY");
            try (shopPermit) {
                PlayerShop shop = byId.get(shopId);
                if (shop == null) return OpResult.fail("NOT_FOUND");
                if (shop.ownerUuid().equals(shopper.getUniqueId())) return OpResult.fail("SELF_TRADE");

                World world = Bukkit.getWorld(shop.world());
                if (world == null || !world.isChunkLoaded(shop.chunkX(), shop.chunkZ())) {
                    return OpResult.fail("CHUNK_UNLOADED");
                }
                Block block = world.getBlockAt(shop.blockX(), shop.blockY(), shop.blockZ());
                if (protection != null && !protection.canTradeShop(shopper, block)) {
                    return OpResult.fail("TRADE_DENIED");
                }
                ShopStockContainer container = ShopStockContainer.resolve(block);
                if (container == null) {
                    return OpResult.fail("CONTAINER_MISSING");
                }

                CurrencySpec spec = ledger.currencies().find(shop.currencyKey()).orElse(null);
                if (spec == null || !spec.payable()) return OpResult.fail("CURRENCY_NOT_PAYABLE");

                ItemStack proto = shop.prototype();
                ItemSignature sig = shop.signature();

                if (shop.tradeMode() == MODE_SELLING) {
                    return executeCustomerBuy(shopper, shop, container, proto, sig, quantity, spec, ledger);
                } else {
                    return executeCustomerSell(shopper, shop, container, proto, sig, quantity, spec, ledger);
                }
            }
        }
    }

    private OpResult executeCustomerBuy(
            Player buyer, PlayerShop shop, ShopStockContainer container,
            ItemStack proto, ItemSignature sig, int quantity,
            CurrencySpec spec, EconomyLedgerService ledger
    ) {
        long available = container.countMatching(sig, proto);
        int actualQty = (int) Math.min(quantity, Math.min(available, Integer.MAX_VALUE));
        if (actualQty <= 0) {
            updateCachedStock(shop.shopId(), 0L);
            return OpResult.fail("OUT_OF_STOCK");
        }
        long gross = ShopMath.multiplyClamped(shop.unitPriceMinor(), actualQty);
        long taxPpm = Math.round(config.playerShopSalesTaxRate() * MoneyMath128.ONE);
        long tax = MoneyMath128.multiplyDiv(gross, taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
        long ownerNet = Math.max(0L, gross - tax);

        // Phase 1: Single-tx atomic ledger transfer (buyer -> owner + TAX_SINK)
        List<LedgerLeg> legs = new ArrayList<>(3);
        legs.add(new LedgerLeg(AccountId.player(buyer.getUniqueId()), spec.id(), -gross, true, Long.MAX_VALUE));
        if (ownerNet > 0L) {
            legs.add(new LedgerLeg(AccountId.player(shop.ownerUuid()), spec.id(), ownerNet, false, spec.maxBalanceMinor()));
        }
        if (tax > 0L) {
            legs.add(new LedgerLeg(AccountId.taxSink("player_shop"), spec.id(), tax, false, Long.MAX_VALUE));
        }
        var transfer = ledger.executeAtomic(new MultiLegTransfer(
                UUID.randomUUID(), TxChannel.PLAYER_SHOP, "AetherShop", buyer.getUniqueId(),
                legs, false, "pshop_buy:" + shop.shopId()
        ));
        if (!transfer.success()) {
            return OpResult.fail("INSUFFICIENT_FUNDS");
        }

        // Phase 2: Withdraw from container; if raced, refund immediately!
        int withdrawn = container.withdraw(sig, proto, actualQty);
        if (withdrawn < actualQty) {
            if (withdrawn > 0) container.deposit(proto, withdrawn);
            // Reverse atomic transfer
            List<LedgerLeg> rollback = new ArrayList<>(3);
            rollback.add(new LedgerLeg(AccountId.player(buyer.getUniqueId()), spec.id(), gross, false, spec.maxBalanceMinor()));
            if (ownerNet > 0L) rollback.add(new LedgerLeg(AccountId.player(shop.ownerUuid()), spec.id(), -ownerNet, false, Long.MAX_VALUE));
            if (tax > 0L) rollback.add(new LedgerLeg(AccountId.taxSink("player_shop"), spec.id(), -tax, false, Long.MAX_VALUE));
            ledger.executeAtomic(new MultiLegTransfer(
                    UUID.randomUUID(), TxChannel.REFUND, "AetherShop", buyer.getUniqueId(),
                    rollback, false, "pshop_race_rollback:" + shop.shopId()
            ));
            updateCachedStock(shop.shopId(), container.countMatching(sig, proto));
            return OpResult.fail("OUT_OF_STOCK");
        }

        // Phase 3: Give to buyer (overflow -> EscrowService)
        int escrowed = InventoryOps.giveOrOverflow(buyer.getInventory(), proto.asOne(), actualQty);
        if (escrowed > 0) {
            escrow.depositItem(buyer.getUniqueId(), proto.asOne(), escrowed, "PSHOP_OVERFLOW");
        }

        long newStock = container.countMatching(sig, proto);
        updateCachedStock(shop.shopId(), newStock);
        notifyOwner(shop.ownerUuid(), spec.id().key(), ownerNet, actualQty);
        return OpResult.ok(byId.getOrDefault(shop.shopId(), shop), gross, tax, actualQty, escrowed);
    }

    private OpResult executeCustomerSell(
            Player seller, PlayerShop shop, ShopStockContainer container,
            ItemStack proto, ItemSignature sig, int quantity,
            CurrencySpec spec, EconomyLedgerService ledger
    ) {
        long space = container.availableSpaceFor(proto);
        int actualQty = (int) Math.min(quantity, Math.min(space, Integer.MAX_VALUE));
        if (actualQty <= 0) {
            return OpResult.fail("CONTAINER_FULL");
        }
        int playerHas = InventoryOps.countMatching(seller.getInventory(), sig, false);
        actualQty = Math.min(actualQty, playerHas);
        if (actualQty <= 0) {
            return OpResult.fail("INSUFFICIENT_ITEMS");
        }

        long gross = ShopMath.multiplyClamped(shop.unitPriceMinor(), actualQty);
        long taxPpm = Math.round(config.playerShopSalesTaxRate() * MoneyMath128.ONE);
        long tax = MoneyMath128.multiplyDiv(gross, taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
        long sellerNet = Math.max(0L, gross - tax);

        // Phase 1: Take items from seller BEFORE paying
        var take = InventoryOps.takeMatching(seller.getInventory(), sig, actualQty, false);
        if (!take.success()) {
            return OpResult.fail("INSUFFICIENT_ITEMS");
        }

        // Phase 2: Deposit strictly into container (never voids excess!)
        int deposited = container.deposit(proto, actualQty);
        if (deposited < actualQty) {
            if (deposited > 0) container.withdraw(sig, proto, deposited);
            take.rollback(seller.getInventory());
            return OpResult.fail("CONTAINER_FULL");
        }

        // Phase 3: Atomic single-tx payment (owner -> seller + TAX_SINK)
        List<LedgerLeg> legs = new ArrayList<>(3);
        legs.add(new LedgerLeg(AccountId.player(shop.ownerUuid()), spec.id(), -gross, true, Long.MAX_VALUE));
        if (sellerNet > 0L) {
            legs.add(new LedgerLeg(AccountId.player(seller.getUniqueId()), spec.id(), sellerNet, false, spec.maxBalanceMinor()));
        }
        if (tax > 0L) {
            legs.add(new LedgerLeg(AccountId.taxSink("player_shop"), spec.id(), tax, false, Long.MAX_VALUE));
        }
        var transfer = ledger.executeAtomic(new MultiLegTransfer(
                UUID.randomUUID(), TxChannel.PLAYER_SHOP, "AetherShop", seller.getUniqueId(),
                legs, false, "pshop_sell:" + shop.shopId()
        ));
        if (!transfer.success()) {
            container.withdraw(sig, proto, actualQty);
            take.rollback(seller.getInventory());
            return OpResult.fail("OWNER_INSUFFICIENT_FUNDS");
        }

        long newStock = container.countMatching(sig, proto);
        updateCachedStock(shop.shopId(), newStock);
        notifyOwner(shop.ownerUuid(), spec.id().key(), -gross, actualQty);
        return OpResult.ok(byId.getOrDefault(shop.shopId(), shop), gross, tax, actualQty, 0);
    }

    // ==================== AetherSky Island Lifecycle Hooks ====================

    /**
     * Liquidates every PlayerShop belonging to a deleted or reset island:
     * removes shop records, despawns holograms, and drains any stock (from live loaded containers
     * or cached snapshot) safely into the shop owner's SQLite {@link EscrowService} mailbox.
     */
    public int liquidateIsland(UUID islandId) {
        if (islandId == null) return 0;
        Set<UUID> shopIds = byIsland.remove(islandId);
        if (shopIds == null || shopIds.isEmpty()) return 0;

        int liquidated = 0;
        for (UUID shopId : List.copyOf(shopIds)) {
            PlayerShop shop = byId.get(shopId);
            if (shop == null) continue;
            removeFromMemory(shop);
            db.playerShops.deleteByIdGroupedAsync(shopId);
            ShopVisualListener listener = this.visualListener;
            if (listener != null) listener.onShopDeactivated(shopId);

            // Drain stock safely into owner's SQLite Escrow (never force-load chunks!)
            long toEscrow = shop.cachedStock();
            if (Bukkit.getServer() != null && plugin != null) {
                World world = Bukkit.getWorld(shop.world());
                if (world != null && world.isChunkLoaded(shop.chunkX(), shop.chunkZ())) {
                    Location loc = new Location(world, shop.blockX(), shop.blockY(), shop.blockZ());
                    Bukkit.getRegionScheduler().execute(plugin, loc, () -> {
                        ShopStockContainer c = ShopStockContainer.resolve(loc.getBlock());
                        if (c != null) {
                            ItemStack proto = shop.prototype();
                            ItemSignature sig = shop.signature();
                            long count = c.countMatching(sig, proto);
                            int drain = (int) Math.min(count, Integer.MAX_VALUE);
                            if (drain > 0) {
                                int taken = c.withdraw(sig, proto, drain);
                                if (taken > 0) {
                                    escrow.depositItemBytes(shop.ownerUuid(), shop.itemBytes(), taken, "ISLAND_LIQUIDATION");
                                }
                            }
                        }
                    });
                    liquidated++;
                    continue;
                }
            }
            if (toEscrow > 0L && shop.itemBytes() != null && shop.itemBytes().length > 0) {
                int qty = (int) Math.min(toEscrow, Integer.MAX_VALUE);
                escrow.depositItemBytes(shop.ownerUuid(), shop.itemBytes(), qty, "ISLAND_LIQUIDATION");
            }
            liquidated++;
        }
        return liquidated;
    }

    public int transferIslandOwner(UUID islandId, UUID newOwnerUuid) {
        if (islandId == null || newOwnerUuid == null) return 0;
        Set<UUID> shopIds = byIsland.get(islandId);
        if (shopIds == null || shopIds.isEmpty()) return 0;
        int updatedCount = 0;
        for (UUID shopId : List.copyOf(shopIds)) {
            PlayerShop old = byId.get(shopId);
            if (old == null || old.ownerUuid().equals(newOwnerUuid)) continue;
            PlayerShop updated = old.withOwner(newOwnerUuid);
            replaceInMemory(old, updated);
            db.playerShops.upsertGroupedAsync(updated.toRow());
            ShopVisualListener listener = this.visualListener;
            if (listener != null) listener.onShopUpdated(updated);
            updatedCount++;
        }
        return updatedCount;
    }

    // ==================== Internal Index Maintenance ====================

    private void indexInMemory(PlayerShop shop) {
        byId.put(shop.shopId(), shop);
        WorldSpatialIndex wi = worlds.computeIfAbsent(normalizeWorld(shop.world()), _ -> new WorldSpatialIndex());
        synchronized (wi) {
            wi.byBlock.put(shop.packedBlockPos(), shop);
            List<PlayerShop> list = wi.byChunk.get(shop.chunkKey());
            if (list == null) {
                list = new ArrayList<>(4);
                wi.byChunk.put(shop.chunkKey(), list);
            }
            list.add(shop);
        }
        byItemKey.computeIfAbsent(shop.itemSigKey(), _ -> new ConcurrentSkipListSet<>(PRICE_COMPARE)).add(shop);
        byOwner.computeIfAbsent(shop.ownerUuid(), _ -> ConcurrentHashMap.newKeySet()).add(shop.shopId());
        if (shop.islandId() != null) {
            byIsland.computeIfAbsent(shop.islandId(), _ -> ConcurrentHashMap.newKeySet()).add(shop.shopId());
        }
    }

    private void replaceInMemory(PlayerShop oldShop, PlayerShop newShop) {
        byId.put(newShop.shopId(), newShop);
        WorldSpatialIndex wi = worlds.get(normalizeWorld(newShop.world()));
        if (wi != null) {
            synchronized (wi) {
                wi.byBlock.put(newShop.packedBlockPos(), newShop);
                List<PlayerShop> list = wi.byChunk.get(newShop.chunkKey());
                if (list != null) {
                    list.removeIf(s -> s.shopId().equals(oldShop.shopId()));
                    list.add(newShop);
                }
            }
        }
        NavigableSet<PlayerShop> set = byItemKey.get(oldShop.itemSigKey());
        if (set != null) {
            set.remove(oldShop);
            set.add(newShop);
        }
        if (!oldShop.ownerUuid().equals(newShop.ownerUuid())) {
            Set<UUID> oldSet = byOwner.get(oldShop.ownerUuid());
            if (oldSet != null) oldSet.remove(oldShop.shopId());
            byOwner.computeIfAbsent(newShop.ownerUuid(), _ -> ConcurrentHashMap.newKeySet()).add(newShop.shopId());
        }
    }

    private void removeFromMemory(PlayerShop shop) {
        byId.remove(shop.shopId());
        WorldSpatialIndex wi = worlds.get(normalizeWorld(shop.world()));
        if (wi != null) {
            synchronized (wi) {
                wi.byBlock.remove(shop.packedBlockPos());
                List<PlayerShop> list = wi.byChunk.get(shop.chunkKey());
                if (list != null) {
                    list.removeIf(s -> s.shopId().equals(shop.shopId()));
                    if (list.isEmpty()) wi.byChunk.remove(shop.chunkKey());
                }
            }
        }
        NavigableSet<PlayerShop> set = byItemKey.get(shop.itemSigKey());
        if (set != null) {
            set.remove(shop);
            if (set.isEmpty()) byItemKey.remove(shop.itemSigKey(), set);
        }
        Set<UUID> ownerSet = byOwner.get(shop.ownerUuid());
        if (ownerSet != null) ownerSet.remove(shop.shopId());
        if (shop.islandId() != null) {
            Set<UUID> islSet = byIsland.get(shop.islandId());
            if (islSet != null) islSet.remove(shop.shopId());
        }
    }

    private void notifyOwner(UUID ownerUuid, String currencyKey, long deltaMinor, int items) {
        if (ownerNotifier == null) return;
        ownerNotifier.accumulate(ownerUuid, batch -> {
            batch.tradeCount().incrementAndGet();
            batch.totalItems().addAndGet(items);
            batch.currencyNetMinor()
                    .computeIfAbsent(currencyKey, _ -> new java.util.concurrent.atomic.AtomicLong())
                    .addAndGet(deltaMinor);
        });
    }

    private static @Nullable Block otherDoubleChestBlock(Block block) {
        BlockState state = block.getState();
        if (!(state instanceof Chest chest)) return null;
        InventoryHolder holder = chest.getInventory().getHolder();
        if (!(holder instanceof DoubleChest dc)) return null;
        if (dc.getLeftSide() instanceof Chest left && !left.getBlock().equals(block)) return left.getBlock();
        if (dc.getRightSide() instanceof Chest right && !right.getBlock().equals(block)) return right.getBlock();
        return null;
    }

    private static String normalizeWorld(String world) {
        return world == null ? "" : world.toLowerCase(Locale.ROOT);
    }

    public static long packChunk(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    public static long packBlock(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }
}
