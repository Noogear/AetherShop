package com.aether.shop.plugin.pshop;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies FastUtil primitive block/chunk spatial packing, negative coordinate support,
 * price-ordered item browsing, and owner/island secondary index cleanup in {@link PlayerShopSpatialIndex}.
 */
class PlayerShopSpatialIndexTest {

    private static final byte[] DUMMY = "ITEM".getBytes(StandardCharsets.UTF_8);

    private static PlayerShopService.PlayerShop shop(
            UUID owner, UUID island, String world, int x, int y, int z,
            String itemKey, int mode, long unitPrice, long stock, long createdAt
    ) {
        return new PlayerShopService.PlayerShop(
                UUID.randomUUID(), world, x >> 4, z >> 4, x, y, z,
                owner, island, 0, mode, itemKey.hashCode(), itemKey, DUMMY,
                "coins", unitPrice, stock, java.util.Set.of(), createdAt
        );
    }

    @Test
    void indexesNegativeCoordinatesChunksAndPriceOrdering() {
        PlayerShopSpatialIndex idx = new PlayerShopSpatialIndex();
        UUID ownerA = UUID.randomUUID();
        UUID ownerB = UUID.randomUUID();
        UUID island = UUID.randomUUID();

        var expensive = shop(ownerA, island, "SkyWorld", -17, -40, -33, "minecraft:diamond",
                PlayerShopService.MODE_SELLING, 5000L, 64L, 100L);
        var cheap = shop(ownerB, island, "skyworld", -18, -40, -34, "minecraft:diamond",
                PlayerShopService.MODE_SELLING, 2500L, 16L, 200L);
        var emptyStock = shop(ownerB, null, "skyworld", 10, 64, 10, "minecraft:diamond",
                PlayerShopService.MODE_SELLING, 100L, 0L, 50L);

        idx.index(expensive);
        idx.index(cheap);
        idx.index(emptyStock);

        assertEquals(3, idx.totalShopCount());
        assertEquals(1, idx.ownerShopCount(ownerA));
        assertEquals(2, idx.ownerShopCount(ownerB));
        assertEquals(2, idx.islandShopCount(island));

        // Exact block lookup works across negative coordinates & case-insensitive world names
        assertEquals(expensive.shopId(), idx.findAt("skyworld", -17, -40, -33).shopId());
        assertEquals(cheap.shopId(), idx.findAt("SKYWORLD", -18, -40, -34).shopId());

        // Chunk lookup groups both (-17,-33) and (-18,-34) into chunk (-2, -3)
        List<PlayerShopService.PlayerShop> inChunk = idx.shopsInChunk("skyworld", -17 >> 4, -33 >> 4);
        assertEquals(2, inChunk.size());

        // Price browsing excludes zero-stock SELLING shops and sorts ascending by price
        List<PlayerShopService.PlayerShop> browsed = idx.browseByItemKey("minecraft:diamond", PlayerShopService.MODE_SELLING, 10);
        assertEquals(List.of(cheap.shopId(), expensive.shopId()),
                browsed.stream().map(PlayerShopService.PlayerShop::shopId).toList());

        // Remove cleans up cleanly from all secondary structures
        idx.remove(cheap);
        assertNull(idx.findAt("skyworld", -18, -40, -34));
        assertEquals(2, idx.totalShopCount());
        assertEquals(1, idx.islandShopCount(island));
    }
}
