package com.aether.shop.plugin.pshop;

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongOpenHashSet;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;

/**
 * Dual FastUtil primitive spatial index ({@code world -> chunkKey -> shops} &amp; {@code world -> blockPos -> shop})
 * plus global O(log N) price-comparison index and owner/island secondary indices for {@link PlayerShopService}.
 */
public final class PlayerShopSpatialIndex {

    static final Comparator<PlayerShopService.PlayerShop> PRICE_COMPARE = (a, b) -> {
        int cmp = Integer.compare(a.tradeMode(), b.tradeMode());
        if (cmp != 0) return cmp;
        cmp = a.tradeMode() == PlayerShopService.MODE_SELLING
                ? Long.compare(a.unitPriceMinor(), b.unitPriceMinor())
                : Long.compare(b.unitPriceMinor(), a.unitPriceMinor());
        if (cmp != 0) return cmp;
        cmp = Long.compare(a.createdAtMs(), b.createdAtMs());
        if (cmp != 0) return cmp;
        return a.shopId().compareTo(b.shopId());
    };

    private static final class WorldSpatialIndex {
        final Long2ObjectOpenHashMap<List<PlayerShopService.PlayerShop>> byChunk = new Long2ObjectOpenHashMap<>();
        final Long2ObjectOpenHashMap<PlayerShopService.PlayerShop> byBlock = new Long2ObjectOpenHashMap<>();
        final LongOpenHashSet loadedChunks = new LongOpenHashSet();
    }

    private final ConcurrentHashMap<UUID, PlayerShopService.PlayerShop> byId = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, WorldSpatialIndex> worlds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NavigableSet<PlayerShopService.PlayerShop>> byItemKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> byOwner = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> byIsland = new ConcurrentHashMap<>();

    public @Nullable PlayerShopService.PlayerShop get(@Nullable UUID shopId) {
        return shopId == null ? null : byId.get(shopId);
    }

    public PlayerShopService.PlayerShop getOrDefault(UUID shopId, PlayerShopService.PlayerShop fallback) {
        return byId.getOrDefault(shopId, fallback);
    }

    public @Nullable PlayerShopService.PlayerShop findAt(String world, int x, int y, int z) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return null;
        synchronized (wi) {
            return wi.byBlock.get(packBlock(x, y, z));
        }
    }

    public List<PlayerShopService.PlayerShop> shopsInChunk(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return List.of();
        synchronized (wi) {
            List<PlayerShopService.PlayerShop> list = wi.byChunk.get(packChunk(cx, cz));
            return list == null ? List.of() : List.copyOf(list);
        }
    }

    public List<PlayerShopService.PlayerShop> shopsByOwner(UUID ownerUuid) {
        Set<UUID> ids = byOwner.get(ownerUuid);
        if (ids == null || ids.isEmpty()) return List.of();
        List<PlayerShopService.PlayerShop> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            PlayerShopService.PlayerShop s = byId.get(id);
            if (s != null) out.add(s);
        }
        return out;
    }

    public List<PlayerShopService.PlayerShop> allShops() {
        return List.copyOf(byId.values());
    }

    public int totalShopCount() {
        return byId.size();
    }

    public int ownerShopCount(UUID ownerUuid) {
        return byOwner.getOrDefault(ownerUuid, Set.of()).size();
    }

    public int islandShopCount(UUID islandId) {
        return byIsland.getOrDefault(islandId, Set.of()).size();
    }

    public @Nullable Set<UUID> islandShopIds(UUID islandId) {
        return byIsland.get(islandId);
    }

    public @Nullable Set<UUID> removeIslandShopIds(UUID islandId) {
        return byIsland.remove(islandId);
    }

    public List<PlayerShopService.PlayerShop> browseByItemKey(String itemSigKey, int mode, int limit) {
        NavigableSet<PlayerShopService.PlayerShop> set = byItemKey.get(itemSigKey);
        if (set == null || set.isEmpty()) return List.of();
        List<PlayerShopService.PlayerShop> out = new ArrayList<>(Math.min(limit, set.size()));
        for (PlayerShopService.PlayerShop s : set) {
            if (s.tradeMode() == mode && (mode == PlayerShopService.MODE_BUYING || s.cachedStock() > 0L)) {
                out.add(s);
                if (out.size() >= limit) break;
            }
        }
        return out;
    }

    public List<PlayerShopService.PlayerShop> browseAll(
            @Nullable String searchQuery,
            @Nullable String currencyFilter,
            int modeFilter,
            String sortMode
    ) {
        String q = searchQuery != null && !searchQuery.isBlank() ? searchQuery.trim().toLowerCase(Locale.ROOT) : null;
        List<PlayerShopService.PlayerShop> out = new ArrayList<>();
        for (PlayerShopService.PlayerShop s : byId.values()) {
            if (modeFilter >= 0 && s.tradeMode() != modeFilter) continue;
            if (currencyFilter != null && !currencyFilter.isBlank() && !s.currencyKey().equalsIgnoreCase(currencyFilter)) continue;
            if (q != null && !s.itemSigKey().toLowerCase(Locale.ROOT).contains(q)) continue;
            out.add(s);
        }
        Comparator<PlayerShopService.PlayerShop> cmp = switch (sortMode == null ? "PRICE_ASC" : sortMode.toUpperCase(Locale.ROOT)) {
            case "PRICE_DESC" -> Comparator.comparingLong(PlayerShopService.PlayerShop::unitPriceMinor).reversed();
            case "STOCK_DESC" -> Comparator.comparingLong(PlayerShopService.PlayerShop::cachedStock).reversed();
            case "NEWEST" -> Comparator.comparingLong(PlayerShopService.PlayerShop::createdAtMs).reversed();
            default -> Comparator.comparingLong(PlayerShopService.PlayerShop::unitPriceMinor);
        };
        out.sort(cmp.thenComparing(PlayerShopService.PlayerShop::shopId));
        return out;
    }

    public List<PlayerShopService.PlayerShop> markChunkLoaded(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.computeIfAbsent(normalizeWorld(world), _ -> new WorldSpatialIndex());
        synchronized (wi) {
            long ck = packChunk(cx, cz);
            wi.loadedChunks.add(ck);
            List<PlayerShopService.PlayerShop> list = wi.byChunk.get(ck);
            return list == null ? List.of() : List.copyOf(list);
        }
    }

    public List<PlayerShopService.PlayerShop> markChunkUnloaded(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return List.of();
        synchronized (wi) {
            long ck = packChunk(cx, cz);
            wi.loadedChunks.remove(ck);
            List<PlayerShopService.PlayerShop> list = wi.byChunk.get(ck);
            return list == null ? List.of() : List.copyOf(list);
        }
    }

    public boolean isChunkMarkedLoaded(String world, int cx, int cz) {
        WorldSpatialIndex wi = worlds.get(normalizeWorld(world));
        if (wi == null) return false;
        synchronized (wi) {
            return wi.loadedChunks.contains(packChunk(cx, cz));
        }
    }

    public Map<String, long[]> snapshotWorldChunkKeys() {
        Map<String, long[]> out = new LinkedHashMap<>();
        for (var entry : worlds.entrySet()) {
            WorldSpatialIndex wi = entry.getValue();
            synchronized (wi) {
                if (!wi.byChunk.isEmpty()) {
                    out.put(entry.getKey(), wi.byChunk.keySet().toLongArray());
                }
            }
        }
        return out;
    }

    public void index(PlayerShopService.PlayerShop shop) {
        byId.put(shop.shopId(), shop);
        WorldSpatialIndex wi = worlds.computeIfAbsent(normalizeWorld(shop.world()), _ -> new WorldSpatialIndex());
        synchronized (wi) {
            wi.byBlock.put(shop.packedBlockPos(), shop);
            List<PlayerShopService.PlayerShop> list = wi.byChunk.get(shop.chunkKey());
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

    public void replace(PlayerShopService.PlayerShop oldShop, PlayerShopService.PlayerShop newShop) {
        byId.put(newShop.shopId(), newShop);
        WorldSpatialIndex wi = worlds.get(normalizeWorld(newShop.world()));
        if (wi != null) {
            synchronized (wi) {
                wi.byBlock.put(newShop.packedBlockPos(), newShop);
                List<PlayerShopService.PlayerShop> list = wi.byChunk.get(newShop.chunkKey());
                if (list != null) {
                    list.removeIf(s -> s.shopId().equals(oldShop.shopId()));
                    list.add(newShop);
                }
            }
        }
        NavigableSet<PlayerShopService.PlayerShop> set = byItemKey.get(oldShop.itemSigKey());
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

    public void remove(PlayerShopService.PlayerShop shop) {
        byId.remove(shop.shopId());
        WorldSpatialIndex wi = worlds.get(normalizeWorld(shop.world()));
        if (wi != null) {
            synchronized (wi) {
                wi.byBlock.remove(shop.packedBlockPos());
                List<PlayerShopService.PlayerShop> list = wi.byChunk.get(shop.chunkKey());
                if (list != null) {
                    list.removeIf(s -> s.shopId().equals(shop.shopId()));
                    if (list.isEmpty()) wi.byChunk.remove(shop.chunkKey());
                }
            }
        }
        NavigableSet<PlayerShopService.PlayerShop> set = byItemKey.get(shop.itemSigKey());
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

    public static String normalizeWorld(@Nullable String world) {
        return world == null ? "" : world.toLowerCase(Locale.ROOT);
    }

    public static long packChunk(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    public static long packBlock(int x, int y, int z) {
        return (((long) x & 0x3FFFFFFL) << 38) | (((long) z & 0x3FFFFFFL) << 12) | ((long) y & 0xFFFL);
    }
}
