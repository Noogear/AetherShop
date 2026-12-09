package com.aether.shop.plugin.storage;

import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.TxChannel;
import com.aether.item.InventoryOps;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Unified durable SQLite Escrow mailbox shared across ServerShop (overflow / Sell Basket disconnect),
 * PlayerShop (island liquidation / offline stock return), AuctionHouse (wins &amp; expired items),
 * and BuyOrders (filled deliveries). Zero main-thread file I/O or {@code player.saveData()} hacks.
 */
public final class EscrowService {
    public static final int KIND_ITEM = 0;
    public static final int KIND_CURRENCY = 1;
    public static final int STATUS_PENDING = 0;
    public static final int STATUS_CLAIMED = 1;

    public record ClaimOutcome(int claimedItems, int remainingEntries, long claimedCurrenciesCount) {}

    private final ShopDatabase db;
    private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<ShopTables.EscrowRow>> pendingCache = new ConcurrentHashMap<>();

    public EscrowService(ShopDatabase db) throws SQLException {
        this.db = Objects.requireNonNull(db, "db");
        hydratePending();
    }

    private void hydratePending() throws SQLException {
        db.raw().read(s -> {
            s.select(EscrowRowTable.INSTANCE)
                    .where(EscrowRowTable.STATUS.eq(STATUS_PENDING))
                    .orderBy(EscrowRowTable.CREATED_AT_MS, false)
                    .forEach(row -> pendingCache.computeIfAbsent(row.ownerUuid(), _ -> new CopyOnWriteArrayList<>()).add(row));
            return null;
        });
    }

    /** Durably enqueues an item delivery into the owner's escrow mailbox. */
    public UUID depositItem(UUID ownerUuid, ItemStack prototype, int quantity, String sourceTag) {
        Objects.requireNonNull(ownerUuid, "ownerUuid");
        Objects.requireNonNull(prototype, "prototype");
        if (quantity <= 0 || prototype.getType().isAir()) {
            throw new IllegalArgumentException("Invalid escrow item quantity: " + quantity);
        }
        ItemStack single = prototype.asOne();
        return depositItemBytes(ownerUuid, single.serializeAsBytes(), quantity, sourceTag);
    }

    /** Pure-JVM/serialized overload useful for offline liquidation and unit tests. */
    public UUID depositItemBytes(UUID ownerUuid, byte[] singleItemBytes, int quantity, String sourceTag) {
        UUID id = UUID.randomUUID();
        var row = new ShopTables.EscrowRow(
                id, ownerUuid, KIND_ITEM, null, 0L, singleItemBytes, quantity,
                sourceTag == null ? "ESCROW" : sourceTag, STATUS_PENDING, System.currentTimeMillis()
        );
        pendingCache.computeIfAbsent(ownerUuid, _ -> new CopyOnWriteArrayList<>()).add(row);
        db.escrow.insertGroupedAsync(row);
        return id;
    }

    /** Durably enqueues a currency claim into escrow (funds held in {@code AccountId.escrow(escrowId)}). */
    public UUID depositCurrency(UUID ownerUuid, String currencyKey, long amountMinor, String sourceTag) {
        UUID id = UUID.randomUUID();
        var row = new ShopTables.EscrowRow(
                id, ownerUuid, KIND_CURRENCY, currencyKey, amountMinor, null, 0,
                sourceTag == null ? "ESCROW" : sourceTag, STATUS_PENDING, System.currentTimeMillis()
        );
        pendingCache.computeIfAbsent(ownerUuid, _ -> new CopyOnWriteArrayList<>()).add(row);
        db.escrow.insertGroupedAsync(row);
        return id;
    }

    public List<ShopTables.EscrowRow> pendingFor(UUID ownerUuid) {
        var list = pendingCache.get(ownerUuid);
        return list == null ? List.of() : List.copyOf(list);
    }

    public int pendingCount(UUID ownerUuid) {
        var list = pendingCache.get(ownerUuid);
        return list == null ? 0 : list.size();
    }

    /** Claims a single escrow row onto an online player (must be called on the player's entity thread). */
    public boolean claimOne(Player player, UUID escrowId, @Nullable EconomyLedgerService ledger) {
        var list = pendingCache.get(player.getUniqueId());
        if (list == null) return false;
        ShopTables.EscrowRow target = null;
        for (ShopTables.EscrowRow r : list) {
            if (r.escrowId().equals(escrowId)) {
                target = r;
                break;
            }
        }
        if (target == null) return false;
        return claimRow(player, list, target, ledger);
    }

    /** Claims as many pending escrow entries as fit in the player's inventory (entity thread). */
    public ClaimOutcome claimAll(Player player, @Nullable EconomyLedgerService ledger) {
        var list = pendingCache.get(player.getUniqueId());
        if (list == null || list.isEmpty()) {
            return new ClaimOutcome(0, 0, 0L);
        }
        int claimedItems = 0;
        long claimedCurrencies = 0L;
        List<ShopTables.EscrowRow> snapshot = new ArrayList<>(list);
        for (ShopTables.EscrowRow row : snapshot) {
            if (claimRow(player, list, row, ledger)) {
                if (row.kind() == KIND_ITEM) claimedItems += row.itemQty();
                else claimedCurrencies++;
            }
        }
        return new ClaimOutcome(claimedItems, list.size(), claimedCurrencies);
    }

    private boolean claimRow(Player player, CopyOnWriteArrayList<ShopTables.EscrowRow> list,
                             ShopTables.EscrowRow row, @Nullable EconomyLedgerService ledger) {
        if (!list.remove(row)) {
            return false;
        }
        if (row.kind() == KIND_ITEM) {
            if (row.itemBytes() == null || row.itemBytes().length == 0 || row.itemQty() <= 0) {
                markClaimed(row);
                return true;
            }
            ItemStack proto = ItemStack.deserializeBytes(row.itemBytes());
            int overflow = InventoryOps.giveOrOverflow(player.getInventory(), proto, row.itemQty());
            if (overflow == 0) {
                markClaimed(row);
                return true;
            }
            if (overflow < row.itemQty()) {
                // Partially delivered: persist reduced remaining quantity cleanly
                var updated = new ShopTables.EscrowRow(
                        row.escrowId(), row.ownerUuid(), KIND_ITEM, null, 0L,
                        row.itemBytes(), overflow, row.sourceTag(), STATUS_PENDING, row.createdAtMs()
                );
                list.add(updated);
                db.escrow.upsertGroupedAsync(updated);
                return true;
            }
            // Inventory completely full — put back without touching DB
            list.add(row);
            return false;
        }
        if (row.kind() == KIND_CURRENCY) {
            if (ledger == null || row.currencyKey() == null || row.amountMinor() <= 0L) {
                list.add(row);
                return false;
            }
            CurrencySpec spec = ledger.currencies().find(row.currencyKey()).orElse(null);
            if (spec == null) {
                list.add(row);
                return false;
            }
            var res = ledger.executeAtomic(new MultiLegTransfer(
                    UUID.randomUUID(), TxChannel.REFUND, "AetherShop", player.getUniqueId(),
                    List.of(
                            new LedgerLeg(AccountId.escrow(row.escrowId()), spec.id(), -row.amountMinor(), true, Long.MAX_VALUE),
                            new LedgerLeg(AccountId.player(player.getUniqueId()), spec.id(), row.amountMinor(), false, spec.maxBalanceMinor())
                    ),
                    false, "escrow_claim:" + row.sourceTag()
            ));
            if (res.success()) {
                markClaimed(row);
                return true;
            }
            list.add(row);
            return false;
        }
        return false;
    }

    private void markClaimed(ShopTables.EscrowRow row) {
        var claimed = new ShopTables.EscrowRow(
                row.escrowId(), row.ownerUuid(), row.kind(), row.currencyKey(), row.amountMinor(),
                row.itemBytes(), row.itemQty(), row.sourceTag(), STATUS_CLAIMED, row.createdAtMs()
        );
        db.escrow.upsertGroupedAsync(claimed);
    }
}
