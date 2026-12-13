package com.aether.shop.plugin.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies durable SQLite persistence and re-hydration across restart for {@link EscrowService}.
 */
class ShopEscrowServiceTest {

    @Test
    void depositsPersistAcrossDatabaseReopen(@TempDir Path dir) throws Exception {
        UUID playerId = UUID.randomUUID();
        byte[] payload = "DIAMOND_STACK_BYTES".getBytes(StandardCharsets.UTF_8);

        try (ShopDatabase db = new ShopDatabase(dir)) {
            EscrowService escrow = new EscrowService(db);
            UUID itemId = escrow.depositItemBytes(playerId, payload, 48, "AUCTION_WIN");
            UUID curId = escrow.depositCurrency(playerId, "coins", 25_000L, "BUY_ORDER_REFUND");
            assertNotNull(itemId);
            assertNotNull(curId);
            assertEquals(2, escrow.pendingFor(playerId).size());
        }

        // Reopen DB and verify both escrow records hydrated cleanly
        try (ShopDatabase db2 = new ShopDatabase(dir)) {
            EscrowService hydrated = new EscrowService(db2);
            var rows = hydrated.pendingFor(playerId);
            assertEquals(2, rows.size());
            assertTrue(rows.stream().anyMatch(r -> r.kind() == EscrowService.KIND_ITEM && r.itemQty() == 48));
            assertTrue(rows.stream().anyMatch(r -> r.kind() == EscrowService.KIND_CURRENCY && r.amountMinor() == 25_000L));
        }
    }
}
