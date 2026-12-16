package com.aether.shop.plugin.pshop;

import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.item.ItemSignature;
import com.aether.protection.ProtectionService;
import com.aether.protection.RegionIdentity;
import com.aether.protection.RegionQuotaService;
import com.aether.shop.plugin.hook.EcosystemBridges;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.PlayerShopRowTable;
import com.aether.shop.plugin.storage.ShopDatabase;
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
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

/**
 * Manages CRUD lifecycle, DB hydration, lazy chunk activation, live stock sync,
 * and AetherSky island liquidation/ownership transfer for {@link PlayerShopService}.
 */
final class PlayerShopLifecycle {

    private final @Nullable Plugin plugin;
    private final PlayerShopService service;
    private final PlayerShopSpatialIndex index;
    private final ShopDatabase db;
    private final EscrowService escrow;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final @Nullable ProtectionService protection;
    private final @Nullable RegionQuotaService quotaService;

    PlayerShopLifecycle(
            @Nullable Plugin plugin,
            PlayerShopService service,
            PlayerShopSpatialIndex index,
            ShopDatabase db,
            EscrowService escrow,
            Supplier<EconomyLedgerService> ledgerSupplier,
            @Nullable ProtectionService protection,
            @Nullable RegionQuotaService quotaService
    ) {
        this.plugin = plugin;
        this.service = service;
        this.index = index;
        this.db = db;
        this.escrow = escrow;
        this.ledgerSupplier = ledgerSupplier;
        this.protection = protection;
        this.quotaService = quotaService;
    }

    void hydrateFromDatabase() throws SQLException {
        db.raw().read(s -> {
            s.repo(PlayerShopRowTable.INSTANCE).findAll(row -> index.index(PlayerShopService.PlayerShop.fromRow(row)));
            return null;
        });
    }

    @Nullable PlayerShopService.PlayerShop findAt(@Nullable Block block) {
        if (block == null) return null;
        PlayerShopService.PlayerShop direct = index.findAt(block.getWorld().getName(), block.getX(), block.getY(), block.getZ());
        if (direct != null) return direct;
        Block other = otherDoubleChestBlock(block);
        if (other != null) {
            return index.findAt(other.getWorld().getName(), other.getX(), other.getY(), other.getZ());
        }
        return null;
    }

    void onChunkLoad(String world, int cx, int cz) {
        List<PlayerShopService.PlayerShop> shops = index.markChunkLoaded(world, cx, cz);
        PlayerShopService.ShopVisualListener listener = service.visualListener();
        if (listener != null) {
            for (PlayerShopService.PlayerShop shop : shops) {
                listener.onShopActivated(shop);
            }
        }
    }

    void onChunkUnload(String world, int cx, int cz) {
        List<PlayerShopService.PlayerShop> shops = index.markChunkUnloaded(world, cx, cz);
        PlayerShopService.ShopVisualListener listener = service.visualListener();
        if (listener != null) {
            for (PlayerShopService.PlayerShop shop : shops) {
                listener.onShopDeactivated(shop.shopId());
            }
        }
    }

    void activateAlreadyLoadedChunks() {
        if (Bukkit.getServer() == null) return;
        for (var entry : index.snapshotWorldChunkKeys().entrySet()) {
            String worldName = entry.getKey();
            World w = Bukkit.getWorld(worldName);
            if (w == null) continue;
            for (long ck : entry.getValue()) {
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

    PlayerShopService.OpResult createShop(
            Player creator,
            Block containerBlock,
            ItemStack itemPrototype,
            int tradeMode,
            String currencyKey,
            long unitPriceMinor
    ) {
        if (!service.config().playerShopEnabled()) return PlayerShopService.OpResult.fail("DISABLED");
        if (creator == null || containerBlock == null || itemPrototype == null || itemPrototype.getType().isAir()) {
            return PlayerShopService.OpResult.fail("INVALID_ARGS");
        }
        if (unitPriceMinor <= 0L) return PlayerShopService.OpResult.fail("INVALID_PRICE");

        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return PlayerShopService.OpResult.fail("ECONOMY_UNAVAILABLE");
        CurrencySpec spec = ledger.currencies().find(currencyKey).orElse(null);
        if (spec == null || !spec.payable()) {
            return PlayerShopService.OpResult.fail("CURRENCY_NOT_PAYABLE");
        }
        if (protection != null && !protection.canCreateShop(creator, containerBlock)) {
            return PlayerShopService.OpResult.fail("NO_PERMISSION");
        }
        if (findAt(containerBlock) != null) {
            return PlayerShopService.OpResult.fail("ALREADY_EXISTS");
        }
        ShopStockContainer container = ShopStockContainer.resolve(containerBlock);
        if (container == null) {
            return PlayerShopService.OpResult.fail("NOT_A_CONTAINER");
        }

        Location containerLoc = containerBlock.getLocation();
        RegionIdentity region = quotaService != null ? quotaService.resolveRegion(containerLoc) : null;
        UUID islandId = resolveIslandId(region, containerLoc);
        int maxSlots = quotaService != null
                ? quotaService.resolveEffectiveCap(region, "shop_slots",
                        service.config().playerShopDefaultQuota(), RegionQuotaService.CapMergeMode.OVERRIDE)
                : service.config().playerShopDefaultQuota();
        if (!creator.hasPermission("aethershop.admin")) {
            int currentCount = islandId != null
                    ? index.islandShopCount(islandId)
                    : index.ownerShopCount(creator.getUniqueId());
            if (currentCount >= maxSlots) {
                return PlayerShopService.OpResult.fail("QUOTA_EXCEEDED");
            }
        }

        ItemStack single = itemPrototype.asOne();
        ItemSignature sig = ItemSignature.of(single, ItemSignature.MatchPolicy.EXACT);
        long initialStock = container.countMatching(sig, single);
        PlayerShopService.PlayerShop shop = new PlayerShopService.PlayerShop(
                UUID.randomUUID(),
                containerBlock.getWorld().getName(),
                containerBlock.getX() >> 4,
                containerBlock.getZ() >> 4,
                containerBlock.getX(),
                containerBlock.getY(),
                containerBlock.getZ(),
                creator.getUniqueId(),
                islandId,
                container.kind(),
                tradeMode == PlayerShopService.MODE_BUYING ? PlayerShopService.MODE_BUYING : PlayerShopService.MODE_SELLING,
                sig.fastHash64(),
                sig.canonicalKey(),
                single.serializeAsBytes(),
                spec.id().key(),
                unitPriceMinor,
                initialStock,
                Set.of(),
                System.currentTimeMillis()
        );
        return PlayerShopService.OpResult.ok(registerDirect(shop), 0L, 0L, 0, 0);
    }

    PlayerShopService.PlayerShop registerDirect(PlayerShopService.PlayerShop shop) {
        index.index(shop);
        db.playerShops.upsertGroupedAsync(shop.toRow());
        PlayerShopService.ShopVisualListener listener = service.visualListener();
        if (listener != null) listener.onShopActivated(shop);
        return shop;
    }

    PlayerShopService.OpResult reprice(Player actor, UUID shopId, long newUnitPriceMinor, boolean adminBypass) {
        if (newUnitPriceMinor <= 0L) return PlayerShopService.OpResult.fail("INVALID_PRICE");
        PlayerShopService.PlayerShop old = index.get(shopId);
        if (old == null) return PlayerShopService.OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.isManager(actor.getUniqueId())) return PlayerShopService.OpResult.fail("NOT_OWNER");
        PlayerShopService.PlayerShop updated = old.withPrice(newUnitPriceMinor);
        commitUpdate(old, updated, true);
        return PlayerShopService.OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    PlayerShopService.OpResult toggleMode(Player actor, UUID shopId, boolean adminBypass) {
        PlayerShopService.PlayerShop old = index.get(shopId);
        if (old == null) return PlayerShopService.OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.isManager(actor.getUniqueId())) return PlayerShopService.OpResult.fail("NOT_OWNER");
        int nextMode = old.tradeMode() == PlayerShopService.MODE_SELLING
                ? PlayerShopService.MODE_BUYING : PlayerShopService.MODE_SELLING;
        PlayerShopService.PlayerShop updated = old.withMode(nextMode);
        commitUpdate(old, updated, true);
        return PlayerShopService.OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    PlayerShopService.OpResult deleteShop(@Nullable Player actor, UUID shopId, boolean adminBypass) {
        PlayerShopService.PlayerShop existing = index.get(shopId);
        if (existing == null) return PlayerShopService.OpResult.fail("NOT_FOUND");
        if (!adminBypass && (actor == null || !existing.isManager(actor.getUniqueId()))) {
            return PlayerShopService.OpResult.fail("NOT_OWNER");
        }
        index.remove(existing);
        db.playerShops.deleteByIdGroupedAsync(shopId);
        PlayerShopService.ShopVisualListener listener = service.visualListener();
        if (listener != null) listener.onShopDeactivated(shopId);
        return PlayerShopService.OpResult.ok(existing, 0L, 0L, 0, 0);
    }

    void updateCachedStock(UUID shopId, long actualStock) {
        PlayerShopService.PlayerShop old = index.get(shopId);
        if (old == null || old.cachedStock() == actualStock) return;
        commitUpdate(old, old.withCachedStock(actualStock), true);
    }

    void syncLiveStock(@Nullable Block block) {
        if (block == null) return;
        PlayerShopService.PlayerShop shop = findAt(block);
        if (shop == null) return;
        ShopStockContainer container = ShopStockContainer.resolve(block);
        if (container == null) return;
        updateCachedStock(shop.shopId(), container.countMatching(shop.signature(), shop.prototype()));
    }

    PlayerShopService.OpResult addTrusted(Player actor, UUID shopId, UUID targetUuid, boolean adminBypass) {
        if (targetUuid == null) return PlayerShopService.OpResult.fail("INVALID_ARGS");
        PlayerShopService.PlayerShop old = index.get(shopId);
        if (old == null) return PlayerShopService.OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.ownerUuid().equals(actor.getUniqueId())) return PlayerShopService.OpResult.fail("NOT_OWNER");
        if (old.trustedUuids().contains(targetUuid) || old.ownerUuid().equals(targetUuid)) {
            return PlayerShopService.OpResult.ok(old, 0L, 0L, 0, 0);
        }
        Set<UUID> next = new HashSet<>(old.trustedUuids());
        next.add(targetUuid);
        PlayerShopService.PlayerShop updated = old.withTrusted(next);
        commitUpdate(old, updated, false);
        return PlayerShopService.OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    PlayerShopService.OpResult removeTrusted(Player actor, UUID shopId, UUID targetUuid, boolean adminBypass) {
        if (targetUuid == null) return PlayerShopService.OpResult.fail("INVALID_ARGS");
        PlayerShopService.PlayerShop old = index.get(shopId);
        if (old == null) return PlayerShopService.OpResult.fail("NOT_FOUND");
        if (!adminBypass && !old.ownerUuid().equals(actor.getUniqueId())) return PlayerShopService.OpResult.fail("NOT_OWNER");
        if (!old.trustedUuids().contains(targetUuid)) return PlayerShopService.OpResult.ok(old, 0L, 0L, 0, 0);
        Set<UUID> next = new HashSet<>(old.trustedUuids());
        next.remove(targetUuid);
        PlayerShopService.PlayerShop updated = old.withTrusted(next);
        commitUpdate(old, updated, false);
        return PlayerShopService.OpResult.ok(updated, 0L, 0L, 0, 0);
    }

    int liquidateIsland(UUID islandId) {
        if (islandId == null) return 0;
        Set<UUID> shopIds = index.removeIslandShopIds(islandId);
        if (shopIds == null || shopIds.isEmpty()) return 0;

        int liquidated = 0;
        for (UUID shopId : List.copyOf(shopIds)) {
            PlayerShopService.PlayerShop shop = index.get(shopId);
            if (shop == null) continue;
            index.remove(shop);
            db.playerShops.deleteByIdGroupedAsync(shopId);
            PlayerShopService.ShopVisualListener listener = service.visualListener();
            if (listener != null) listener.onShopDeactivated(shopId);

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

    int transferIslandOwner(UUID islandId, UUID newOwnerUuid) {
        if (islandId == null || newOwnerUuid == null) return 0;
        Set<UUID> shopIds = index.islandShopIds(islandId);
        if (shopIds == null || shopIds.isEmpty()) return 0;
        int updatedCount = 0;
        for (UUID shopId : List.copyOf(shopIds)) {
            PlayerShopService.PlayerShop old = index.get(shopId);
            if (old == null || old.ownerUuid().equals(newOwnerUuid)) continue;
            commitUpdate(old, old.withOwner(newOwnerUuid), true);
            updatedCount++;
        }
        return updatedCount;
    }

    private void commitUpdate(PlayerShopService.PlayerShop oldShop, PlayerShopService.PlayerShop updated, boolean notifyVisual) {
        index.replace(oldShop, updated);
        db.playerShops.upsertGroupedAsync(updated.toRow());
        if (notifyVisual) {
            PlayerShopService.ShopVisualListener listener = service.visualListener();
            if (listener != null) listener.onShopUpdated(updated);
        }
    }

    private @Nullable UUID resolveIslandId(@Nullable RegionIdentity region, Location containerLoc) {
        if (region != null && "AetherSky".equals(region.provider())) {
            try {
                return UUID.fromString(region.id());
            } catch (IllegalArgumentException ignored) {
            }
        }
        return quotaService == null ? EcosystemBridges.resolveIslandIdAt(containerLoc) : null;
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
}
