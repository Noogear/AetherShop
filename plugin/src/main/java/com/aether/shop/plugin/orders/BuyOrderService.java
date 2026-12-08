package com.aether.shop.plugin.orders;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.TxChannel;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.item.ItemSignature;
import com.aether.loop.TickWheel;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.storage.BuyOrderRowTable;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.storage.ShopTables;
import com.aether.shop.plugin.util.ShopMath;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;
import java.util.function.Supplier;

/**
 * Escrow-funded persistent Buy-Order Book (Bazaar-style reverse auction).
 *
 * <p>Orders are indexed in a price-time priority {@link NavigableSet} sorted
 * {@code unitPriceMinor DESC, createdAtMs ASC}. Integrates seamlessly with {@code /sell},
 * Sell Basket, and {@code MarketService.worthSnapshot()} so sellers automatically receive the
 * highest price across BuyOrders and ServerShop.
 */
public final class BuyOrderService {

    public static final int STATUS_ACTIVE = 0;
    public static final int STATUS_FILLED = 1;
    public static final int STATUS_CANCELLED = 2;
    public static final int STATUS_EXPIRED = 3;

    private static final Duration LEASE = Duration.ofSeconds(10);

    public record BuyOrder(
            UUID orderId,
            int status,
            UUID buyerUuid,
            long itemSigHash,
            String itemSigKey,
            byte[] itemBytes,
            String currencyKey,
            long unitPriceMinor,
            int qtyTotal,
            int qtyFilled,
            long escrowRemaining,
            long createdAtMs,
            long expiresAtMs
    ) {
        public boolean isActive() { return status == STATUS_ACTIVE && qtyRemaining() > 0; }
        public int qtyRemaining() { return Math.max(0, qtyTotal - qtyFilled); }

        public ItemStack prototype() {
            return itemBytes != null && itemBytes.length > 0
                    ? ItemStack.deserializeBytes(itemBytes)
                    : new ItemStack(org.bukkit.Material.BARRIER);
        }

        public ShopTables.BuyOrderRow toRow() {
            return new ShopTables.BuyOrderRow(
                    orderId, status, buyerUuid, itemSigHash, itemSigKey, itemBytes,
                    currencyKey, unitPriceMinor, qtyTotal, qtyFilled, escrowRemaining,
                    createdAtMs, expiresAtMs
            );
        }

        public static BuyOrder fromRow(ShopTables.BuyOrderRow r) {
            return new BuyOrder(
                    r.orderId(), r.status(), r.buyerUuid(), r.itemSigHash(), r.itemSigKey(),
                    r.itemBytes(), r.currencyKey(), r.unitPriceMinor(), r.qtyTotal(), r.qtyFilled(),
                    r.escrowRemaining(), r.createdAtMs(), r.expiresAtMs()
            );
        }
    }

    public record OrderResult(boolean success, String code, @Nullable BuyOrder order, long escrowMinor) {
        public static OrderResult fail(String code) { return new OrderResult(false, code, null, 0L); }
        public static OrderResult ok(BuyOrder order, long escrowMinor) { return new OrderResult(true, "OK", order, escrowMinor); }
    }

    public record FillReport(int totalFilled, Map<CurrencyId, Long> sellerNetPayouts, long totalTaxMinor) {
        public static final FillReport EMPTY = new FillReport(0, Map.of(), 0L);
    }

    /** Highest unit price first, then earliest created order (strict price-time priority). */
    private static final Comparator<BuyOrder> PRICE_DESC_TIME_ASC = (a, b) -> {
        int cmp = Long.compare(b.unitPriceMinor(), a.unitPriceMinor());
        if (cmp != 0) return cmp;
        cmp = Long.compare(a.createdAtMs(), b.createdAtMs());
        if (cmp != 0) return cmp;
        return a.orderId().compareTo(b.orderId());
    };

    public interface FillNotifier {
        void onOrderFilled(UUID buyerUuid, int qtyFilled);
    }

    private final ShopDatabase db;
    private final EscrowService escrow;
    private final TransactionGate gate;
    private final TickWheel tickWheel;
    private final Object wheelLock;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private volatile ShopPluginConfig config;
    private volatile @Nullable Runnable onBookChanged;
    private volatile @Nullable FillNotifier fillNotifier;

    private final ConcurrentHashMap<UUID, BuyOrder> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, NavigableSet<BuyOrder>> bookByItemKey = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> byBuyer = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TickWheel.TimerHandle> expiryHandles = new ConcurrentHashMap<>();

    public BuyOrderService(
            ShopDatabase db,
            EscrowService escrow,
            TransactionGate gate,
            TickWheel tickWheel,
            Object wheelLock,
            ShopPluginConfig config,
            Supplier<EconomyLedgerService> ledgerSupplier
    ) throws SQLException {
        this.db = Objects.requireNonNull(db, "db");
        this.escrow = Objects.requireNonNull(escrow, "escrow");
        this.gate = Objects.requireNonNull(gate, "gate");
        this.tickWheel = Objects.requireNonNull(tickWheel, "tickWheel");
        this.wheelLock = Objects.requireNonNull(wheelLock, "wheelLock");
        this.config = Objects.requireNonNull(config, "config");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        hydrateActive();
    }

    public void setConfig(ShopPluginConfig config) {
        this.config = Objects.requireNonNull(config, "config");
    }

    public void setOnBookChanged(@Nullable Runnable callback) {
        this.onBookChanged = callback;
    }

    public void setFillNotifier(@Nullable FillNotifier fillNotifier) {
        this.fillNotifier = fillNotifier;
    }

    private void hydrateActive() throws SQLException {
        long now = System.currentTimeMillis();
        List<UUID> overdue = new ArrayList<>();
        db.raw().read(s -> {
            s.select(BuyOrderRowTable.INSTANCE)
                    .where(BuyOrderRowTable.STATUS.eq(STATUS_ACTIVE))
                    .forEach(row -> {
                        BuyOrder o = BuyOrder.fromRow(row);
                        indexOrder(o);
                        if (o.expiresAtMs() <= now) {
                            overdue.add(o.orderId());
                        } else {
                            scheduleExpiry(o.orderId(), o.expiresAtMs() - now);
                        }
                    });
            return null;
        });
        for (UUID id : overdue) {
            expireOrder(id);
        }
    }

    /**
     * Produces a canonical order-book key that seamlessly aligns plain vanilla items with
     * {@link ItemSignature#forMaterial} ({@code m:minecraft:...}) while keeping enchanted/custom
     * items strictly separated via {@link ItemSignature.MatchPolicy#EXACT}.
     */
    public static ItemSignature canonicalOrderSignature(ItemStack stack) {
        ItemSignature exact = ItemSignature.of(stack, ItemSignature.MatchPolicy.EXACT);
        if (exact.canonicalKey().startsWith("v:")) {
            return ItemSignature.forMaterial(stack.getType());
        }
        return exact;
    }

    // ==================== O(1) Lookups & Queries ====================

    public @Nullable BuyOrder get(UUID orderId) {
        return orderId == null ? null : active.get(orderId);
    }

    /** O(1) best active bid unit price for {@code sig} (wired directly into {@code MarketService.worthSnapshot()}). */
    public long bestUnitPriceMinor(ItemSignature sig) {
        if (sig == null) return 0L;
        NavigableSet<BuyOrder> set = bookByItemKey.get(sig.canonicalKey());
        if (set == null || set.isEmpty()) return 0L;
        for (BuyOrder o : set) {
            if (o.isActive()) return o.unitPriceMinor();
        }
        return 0L;
    }

    public List<BuyOrder> activeByBuyer(UUID buyerUuid) {
        Set<UUID> ids = byBuyer.get(buyerUuid);
        if (ids == null || ids.isEmpty()) return List.of();
        List<BuyOrder> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            BuyOrder o = active.get(id);
            if (o != null && o.isActive()) out.add(o);
        }
        out.sort(Comparator.comparingLong(BuyOrder::createdAtMs).reversed());
        return out;
    }

    public List<BuyOrder> query(QueryFilterState filter) {
        QueryFilterState f = filter != null ? filter : QueryFilterState.DEFAULT;
        String q = f.searchQuery() != null ? f.searchQuery().toLowerCase(Locale.ROOT) : null;
        List<BuyOrder> out = new ArrayList<>();
        for (BuyOrder o : active.values()) {
            if (!o.isActive()) continue;
            if (f.currencyKey() != null && !o.currencyKey().equalsIgnoreCase(f.currencyKey())) continue;
            if (q != null && !o.itemSigKey().toLowerCase(Locale.ROOT).contains(q)) continue;
            out.add(o);
        }
        Comparator<BuyOrder> cmp = switch (f.sortMode().toUpperCase(Locale.ROOT)) {
            case "PRICE_ASC" -> Comparator.comparingLong(BuyOrder::unitPriceMinor);
            case "QTY_DESC" -> Comparator.comparingInt(BuyOrder::qtyRemaining).reversed();
            case "NEWEST" -> Comparator.comparingLong(BuyOrder::createdAtMs).reversed();
            default -> Comparator.comparingLong(BuyOrder::unitPriceMinor).reversed();
        };
        out.sort(cmp.thenComparing(BuyOrder::orderId));
        return out;
    }

    public int activeCount() { return active.size(); }

    // ==================== Create Order (Escrow-Backed) ====================

    public OrderResult createOrder(
            UUID buyerUuid,
            ItemStack prototype,
            String currencyKey,
            long unitPriceMinor,
            int qtyTotal,
            int durationHours,
            boolean bypassCap
    ) {
        if (prototype == null || prototype.getType().isAir()) return OrderResult.fail("INVALID_ITEM");
        ItemStack single = prototype.asOne();
        ItemSignature sig = canonicalOrderSignature(single);
        long durationMs = Math.max(1L, durationHours > 0 ? durationHours : config.buyOrdersDefaultDurationHours()) * 3_600_000L;
        return createOrderFromBytes(
                buyerUuid, sig.fastHash64(), sig.canonicalKey(), single.serializeAsBytes(),
                currencyKey, unitPriceMinor, qtyTotal, durationMs, bypassCap
        );
    }

    /** Pure-JVM / programmatic order creator backed by atomic escrow reservation. */
    public OrderResult createOrderFromBytes(
            UUID buyerUuid,
            long sigHash,
            String sigKey,
            byte[] singleItemBytes,
            String currencyKey,
            long unitPriceMinor,
            int qtyTotal,
            long durationMs,
            boolean bypassCap
    ) {
        if (!config.buyOrdersEnabled()) return OrderResult.fail("DISABLED");
        if (buyerUuid == null || singleItemBytes == null || singleItemBytes.length == 0
                || unitPriceMinor <= 0L || qtyTotal <= 0) {
            return OrderResult.fail("INVALID_ARGS");
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return OrderResult.fail("ECONOMY_UNAVAILABLE");
        CurrencySpec spec = ledger.currencies().find(currencyKey).orElse(null);
        if (spec == null || !spec.payable()) return OrderResult.fail("CURRENCY_NOT_PAYABLE");

        if (!bypassCap && activeByBuyer(buyerUuid).size() >= config.buyOrdersMaxActivePerPlayer()) {
            return OrderResult.fail("MAX_ORDERS_REACHED");
        }

        long escrowTotal = ShopMath.multiplyClamped(unitPriceMinor, qtyTotal);
        if (escrowTotal <= 0L || escrowTotal == Long.MAX_VALUE) {
            return OrderResult.fail("OVERFLOW");
        }

        UUID orderId = UUID.randomUUID();
        var tx = ledger.executeAtomic(new MultiLegTransfer(
                UUID.randomUUID(), TxChannel.BUY_ORDER, "AetherShop", buyerUuid,
                List.of(
                        new LedgerLeg(AccountId.player(buyerUuid), spec.id(), -escrowTotal, true, Long.MAX_VALUE),
                        new LedgerLeg(AccountId.escrow(orderId), spec.id(), escrowTotal, false, Long.MAX_VALUE)
                ),
                false, "bo_create:" + orderId
        ));
        if (!tx.success()) {
            return OrderResult.fail("INSUFFICIENT_FUNDS");
        }

        long now = System.currentTimeMillis();
        long dur = Math.max(1_000L, durationMs);
        BuyOrder order = new BuyOrder(
                orderId, STATUS_ACTIVE, buyerUuid, sigHash, sigKey, singleItemBytes,
                spec.id().key(), unitPriceMinor, qtyTotal, 0, escrowTotal, now, now + dur
        );
        indexOrder(order);
        db.buyOrders.upsertAsync(order.toRow());
        scheduleExpiry(orderId, dur);
        notifyBookChanged();
        return OrderResult.ok(order, escrowTotal);
    }

    // ==================== Price-Time Priority Matching ====================

    /**
     * Fills active BuyOrders matching {@code itemSigKey} from highest unit price down to
     * {@code minUnitPriceMinor} (inclusive). Caller must have already taken {@code maxQty} items
     * from the seller; returns exact filled quantity so caller can route remainder to ServerShop
     * or return to inventory.
     */
    public FillReport fillMatching(
            UUID sellerUuid,
            String itemSigKey,
            byte[] singleItemBytes,
            int maxQty,
            @Nullable String requiredCurrencyKey,
            long minUnitPriceMinor
    ) {
        if (!config.buyOrdersEnabled() || sellerUuid == null || itemSigKey == null || maxQty <= 0) {
            return FillReport.EMPTY;
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return FillReport.EMPTY;

        NavigableSet<BuyOrder> book = bookByItemKey.get(itemSigKey);
        if (book == null || book.isEmpty()) return FillReport.EMPTY;

        int remaining = maxQty;
        int totalFilled = 0;
        long totalTax = 0L;
        Map<CurrencyId, Long> payouts = new LinkedHashMap<>();
        long now = System.currentTimeMillis();
        boolean anyMutated = false;

        // Snapshot candidates in DESC price order
        List<BuyOrder> candidates = new ArrayList<>(book);
        for (BuyOrder cand : candidates) {
            if (remaining <= 0) break;
            if (cand.unitPriceMinor() < minUnitPriceMinor) break; // Sorted DESC: none below can qualify!
            if (cand.buyerUuid().equals(sellerUuid)) continue;
            if (requiredCurrencyKey != null && !cand.currencyKey().equalsIgnoreCase(requiredCurrencyKey)) continue;

            var permit = gate.tryAcquire("buy_order", cand.orderId().toString(), LEASE).orElse(null);
            if (permit == null) continue;
            try (permit) {
                BuyOrder cur = active.get(cand.orderId());
                if (cur == null || !cur.isActive() || now >= cur.expiresAtMs()) continue;
                int fill = Math.min(remaining, cur.qtyRemaining());
                if (fill <= 0) continue;

                CurrencySpec spec = ledger.currencies().find(cur.currencyKey()).orElse(null);
                if (spec == null) continue;

                long gross = ShopMath.multiplyClamped(cur.unitPriceMinor(), fill);
                if (gross > cur.escrowRemaining()) {
                    fill = (int) Math.min(fill, cur.escrowRemaining() / Math.max(1L, cur.unitPriceMinor()));
                    if (fill <= 0) continue;
                    gross = ShopMath.multiplyClamped(cur.unitPriceMinor(), fill);
                }

                long taxPpm = Math.round(config.buyOrdersMarketTaxRate() * MoneyMath128.ONE);
                long tax = MoneyMath128.multiplyDiv(gross, taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
                long sellerNet = Math.max(0L, gross - tax);

                List<LedgerLeg> legs = new ArrayList<>(3);
                legs.add(new LedgerLeg(AccountId.escrow(cur.orderId()), spec.id(), -gross, true, Long.MAX_VALUE));
                if (sellerNet > 0L) {
                    legs.add(new LedgerLeg(AccountId.player(sellerUuid), spec.id(), sellerNet, false, spec.maxBalanceMinor()));
                }
                if (tax > 0L) {
                    legs.add(new LedgerLeg(AccountId.taxSink("buy_order"), spec.id(), tax, false, Long.MAX_VALUE));
                }
                var tx = ledger.executeAtomic(new MultiLegTransfer(
                        UUID.randomUUID(), TxChannel.BUY_ORDER, "AetherShop", sellerUuid,
                        legs, false, "bo_fill:" + cur.orderId()
                ));
                if (!tx.success()) continue;

                int nextFilled = cur.qtyFilled() + fill;
                long nextEscrow = Math.max(0L, cur.escrowRemaining() - gross);
                int nextStatus = nextFilled >= cur.qtyTotal() ? STATUS_FILLED : STATUS_ACTIVE;
                BuyOrder updated = new BuyOrder(
                        cur.orderId(), nextStatus, cur.buyerUuid(), cur.itemSigHash(), cur.itemSigKey(),
                        cur.itemBytes(), cur.currencyKey(), cur.unitPriceMinor(), cur.qtyTotal(),
                        nextFilled, nextEscrow, cur.createdAtMs(), cur.expiresAtMs()
                );

                if (nextStatus == STATUS_FILLED) {
                    removeActive(cur);
                } else {
                    replaceActive(cur, updated);
                }
                db.buyOrders.upsertAsync(updated.toRow());
                escrow.depositItemBytes(cur.buyerUuid(), singleItemBytes, fill, "BUY_ORDER_FILL");
                FillNotifier fn = this.fillNotifier;
                if (fn != null) fn.onOrderFilled(cur.buyerUuid(), fill);

                remaining -= fill;
                totalFilled += fill;
                totalTax += tax;
                if (sellerNet > 0L) payouts.merge(spec.id(), sellerNet, Long::sum);
                anyMutated = true;
            }
        }

        if (anyMutated) notifyBookChanged();
        return totalFilled == 0 ? FillReport.EMPTY : new FillReport(totalFilled, Map.copyOf(payouts), totalTax);
    }

    /** Convenience overload matching a live Bukkit {@link ItemStack} against the order book. */
    public FillReport fillMatching(UUID sellerUuid, ItemStack prototype, int maxQty,
                                   @Nullable String requiredCurrencyKey, long minUnitPriceMinor) {
        if (prototype == null || prototype.getType().isAir() || maxQty <= 0) return FillReport.EMPTY;
        ItemStack single = prototype.asOne();
        ItemSignature sig = canonicalOrderSignature(single);
        return fillMatching(sellerUuid, sig.canonicalKey(), single.serializeAsBytes(), maxQty, requiredCurrencyKey, minUnitPriceMinor);
    }

    // ==================== Cancel & Expiry Refund ====================

    public OrderResult cancelOrder(UUID actorUuid, UUID orderId, boolean adminBypass) {
        if (orderId == null) return OrderResult.fail("INVALID_ARGS");
        return closeOrderAndRefund(actorUuid, orderId, STATUS_CANCELLED, adminBypass);
    }

    public void expireOrder(UUID orderId) {
        closeOrderAndRefund(null, orderId, STATUS_EXPIRED, true);
    }

    private OrderResult closeOrderAndRefund(@Nullable UUID actorUuid, UUID orderId, int targetStatus, boolean bypassOwner) {
        var permit = gate.tryAcquire("buy_order", orderId.toString(), LEASE).orElse(null);
        if (permit == null) {
            if (targetStatus == STATUS_EXPIRED) scheduleExpiry(orderId, 1_000L);
            return OrderResult.fail("BUSY");
        }
        try (permit) {
            BuyOrder cur = active.get(orderId);
            if (cur == null || !cur.isActive()) return OrderResult.fail("NOT_ACTIVE");
            if (!bypassOwner && !cur.buyerUuid().equals(actorUuid)) return OrderResult.fail("NOT_OWNER");

            long refund = cur.escrowRemaining();
            if (refund > 0L) {
                EconomyLedgerService ledger = ledgerSupplier.get();
                if (ledger == null) {
                    if (targetStatus == STATUS_EXPIRED) scheduleExpiry(orderId, 5_000L);
                    return OrderResult.fail("ECONOMY_UNAVAILABLE");
                }
                CurrencySpec spec = ledger.currencies().find(cur.currencyKey()).orElse(null);
                if (spec != null) {
                    var tx = ledger.executeAtomic(new MultiLegTransfer(
                            UUID.randomUUID(), TxChannel.REFUND, "AetherShop",
                            actorUuid != null ? actorUuid : cur.buyerUuid(),
                            List.of(
                                    new LedgerLeg(AccountId.escrow(orderId), spec.id(), -refund, true, Long.MAX_VALUE),
                                    new LedgerLeg(AccountId.player(cur.buyerUuid()), spec.id(), refund, false, spec.maxBalanceMinor())
                            ),
                            false, "bo_refund:" + orderId
                    ));
                    if (!tx.success()) {
                        if (targetStatus == STATUS_EXPIRED) scheduleExpiry(orderId, 5_000L);
                        return OrderResult.fail("REFUND_FAILED");
                    }
                }
            }

            BuyOrder closed = new BuyOrder(
                    cur.orderId(), targetStatus, cur.buyerUuid(), cur.itemSigHash(), cur.itemSigKey(),
                    cur.itemBytes(), cur.currencyKey(), cur.unitPriceMinor(), cur.qtyTotal(),
                    cur.qtyFilled(), 0L, cur.createdAtMs(), cur.expiresAtMs()
            );
            removeActive(cur);
            db.buyOrders.upsertAsync(closed.toRow());
            notifyBookChanged();
            return OrderResult.ok(closed, refund);
        }
    }

    // ==================== Internal Index Helpers ====================

    private void indexOrder(BuyOrder order) {
        active.put(order.orderId(), order);
        bookByItemKey.computeIfAbsent(order.itemSigKey(), _ -> new ConcurrentSkipListSet<>(PRICE_DESC_TIME_ASC)).add(order);
        byBuyer.computeIfAbsent(order.buyerUuid(), _ -> ConcurrentHashMap.newKeySet()).add(order.orderId());
    }

    private void replaceActive(BuyOrder oldOrder, BuyOrder newOrder) {
        active.put(newOrder.orderId(), newOrder);
        NavigableSet<BuyOrder> set = bookByItemKey.get(oldOrder.itemSigKey());
        if (set != null) {
            set.remove(oldOrder);
            set.add(newOrder);
        }
    }

    private void removeActive(BuyOrder order) {
        active.remove(order.orderId());
        NavigableSet<BuyOrder> set = bookByItemKey.get(order.itemSigKey());
        if (set != null) {
            set.remove(order);
            if (set.isEmpty()) bookByItemKey.remove(order.itemSigKey(), set);
        }
        Set<UUID> buyerSet = byBuyer.get(order.buyerUuid());
        if (buyerSet != null) buyerSet.remove(order.orderId());
        TickWheel.TimerHandle handle = expiryHandles.remove(order.orderId());
        if (handle != null) handle.cancel();
    }

    private void scheduleExpiry(UUID orderId, long delayMs) {
        long ticks = Math.max(1L, (delayMs + 49L) / 50L);
        synchronized (wheelLock) {
            TickWheel.TimerHandle old = expiryHandles.remove(orderId);
            if (old != null) old.cancel();
            TickWheel.TimerHandle next = tickWheel.schedule(() -> expireOrder(orderId), ticks);
            expiryHandles.put(orderId, next);
        }
    }

    private void notifyBookChanged() {
        Runnable cb = this.onBookChanged;
        if (cb != null) cb.run();
    }
}
