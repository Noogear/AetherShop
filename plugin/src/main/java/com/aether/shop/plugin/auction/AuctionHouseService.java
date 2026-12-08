package com.aether.shop.plugin.auction;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.TxChannel;
import com.aether.gui.reactive.QueryFilterState;
import com.aether.item.InventoryOps;
import com.aether.item.ItemSignature;
import com.aether.loop.TickWheel;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.storage.AuctionRowTable;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopDatabase;
import com.aether.shop.plugin.storage.ShopTables;
import com.aether.shop.plugin.util.ShopMath;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * High-performance Auction House supporting BIN (Buy-It-Now) and Anti-Snipe timed bidding.
 *
 * <p>Guarantees:
 * <ul>
 *   <li>Single {@link TickWheel} expiry driver (zero 1Hz polling sweeps);</li>
 *   <li>Atomic single-tx {@code ESCROW(auctionId)} outbid replacement &amp; settlement (zero double-refund or fund loss);</li>
 *   <li>Anti-snipe extension with self-outbid guard and hard extension cap;</li>
 *   <li>Non-refundable listing fee &amp; sales tax routed directly to {@code TAX_SINK};</li>
 *   <li>All wins, cancellations, and expiries delivered durably via SQLite {@link EscrowService}.</li>
 * </ul>
 */
public final class AuctionHouseService {

    public static final int MODE_BIN = 0;
    public static final int MODE_BID = 1;

    public static final int STATUS_ACTIVE = 0;
    public static final int STATUS_SOLD = 1;
    public static final int STATUS_EXPIRED = 2;
    public static final int STATUS_CANCELLED = 3;

    private static final Duration LEASE = Duration.ofSeconds(10);

    public record Auction(
            UUID auctionId,
            int mode,
            int status,
            UUID sellerUuid,
            long itemSigHash,
            String itemSigKey,
            byte[] itemBytes,
            String currencyKey,
            long startPrice,
            long currentPrice,
            long buyoutPrice,
            @Nullable UUID highestBidder,
            int extensionsUsed,
            long createdAtMs,
            long expiresAtMs
    ) {
        public boolean isActive() { return status == STATUS_ACTIVE; }
        public long remainingMs(long nowMs) { return Math.max(0L, expiresAtMs - nowMs); }

        public ItemStack itemStack() {
            return itemBytes != null && itemBytes.length > 0
                    ? ItemStack.deserializeBytes(itemBytes)
                    : new ItemStack(org.bukkit.Material.BARRIER);
        }

        public ShopTables.AuctionRow toRow() {
            return new ShopTables.AuctionRow(
                    auctionId, mode, status, sellerUuid, itemSigHash, itemSigKey, itemBytes,
                    currencyKey, startPrice, currentPrice, buyoutPrice, highestBidder,
                    extensionsUsed, createdAtMs, expiresAtMs
            );
        }

        public static Auction fromRow(ShopTables.AuctionRow r) {
            return new Auction(
                    r.auctionId(), r.mode(), r.status(), r.sellerUuid(), r.itemSigHash(), r.itemSigKey(),
                    r.itemBytes(), r.currencyKey(), r.startPrice(), r.currentPrice(), r.buyoutPrice(),
                    r.highestBidder(), r.extensionsUsed(), r.createdAtMs(), r.expiresAtMs()
            );
        }
    }

    public record AuctionResult(boolean success, String code, @Nullable Auction auction, long paidMinor, long taxMinor, boolean extended) {
        public static AuctionResult fail(String code) { return new AuctionResult(false, code, null, 0L, 0L, false); }
        public static AuctionResult ok(Auction auction, long paid, long tax, boolean extended) {
            return new AuctionResult(true, "OK", auction, paid, tax, extended);
        }
    }

    public interface AuctionNotifier {
        void onSold(UUID sellerUuid, UUID buyerUuid, String currencyKey, long sellerNetMinor);
        void onOutbid(UUID previousBidderUuid, String currencyKey, long refundMinor);
        void onExpired(UUID sellerUuid);
    }

    private final ShopDatabase db;
    private final EscrowService escrow;
    private final TransactionGate gate;
    private final TickWheel tickWheel;
    private final Object wheelLock;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private volatile ShopPluginConfig config;
    private volatile @Nullable AuctionNotifier notifier;

    private final ConcurrentHashMap<UUID, Auction> active = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Set<UUID>> bySeller = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, TickWheel.TimerHandle> expiryHandles = new ConcurrentHashMap<>();

    public AuctionHouseService(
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

    public void setNotifier(@Nullable AuctionNotifier notifier) {
        this.notifier = notifier;
    }

    private void hydrateActive() throws SQLException {
        long now = System.currentTimeMillis();
        List<UUID> overdue = new ArrayList<>();
        db.raw().read(s -> {
            s.select(AuctionRowTable.INSTANCE)
                    .where(AuctionRowTable.STATUS.eq(STATUS_ACTIVE))
                    .forEach(row -> {
                        Auction a = Auction.fromRow(row);
                        active.put(a.auctionId(), a);
                        bySeller.computeIfAbsent(a.sellerUuid(), _ -> ConcurrentHashMap.newKeySet()).add(a.auctionId());
                        if (a.expiresAtMs() <= now) {
                            overdue.add(a.auctionId());
                        } else {
                            scheduleExpiry(a.auctionId(), a.expiresAtMs() - now);
                        }
                    });
            return null;
        });
        for (UUID id : overdue) {
            settleExpired(id);
        }
    }

    // ==================== Queries ====================

    public @Nullable Auction get(UUID auctionId) {
        return auctionId == null ? null : active.get(auctionId);
    }

    public List<Auction> activeBySeller(UUID sellerUuid) {
        Set<UUID> ids = bySeller.get(sellerUuid);
        if (ids == null || ids.isEmpty()) return List.of();
        List<Auction> out = new ArrayList<>(ids.size());
        for (UUID id : ids) {
            Auction a = active.get(id);
            if (a != null && a.isActive()) out.add(a);
        }
        out.sort(Comparator.comparingLong(Auction::expiresAtMs));
        return out;
    }

    public List<Auction> query(QueryFilterState filter) {
        QueryFilterState f = filter != null ? filter : QueryFilterState.DEFAULT;
        String q = f.searchQuery() != null ? f.searchQuery().toLowerCase(Locale.ROOT) : null;
        List<Auction> out = new ArrayList<>();
        for (Auction a : active.values()) {
            if (!a.isActive()) continue;
            if (f.currencyKey() != null && !a.currencyKey().equalsIgnoreCase(f.currencyKey())) continue;
            if ("BIN".equalsIgnoreCase(f.category()) && a.mode() != MODE_BIN) continue;
            if ("BID".equalsIgnoreCase(f.category()) && a.mode() != MODE_BID) continue;
            if (q != null && !a.itemSigKey().toLowerCase(Locale.ROOT).contains(q)) continue;
            out.add(a);
        }
        Comparator<Auction> cmp = switch (f.sortMode().toUpperCase(Locale.ROOT)) {
            case "PRICE_DESC" -> Comparator.comparingLong(Auction::currentPrice).reversed();
            case "ENDING_SOON" -> Comparator.comparingLong(Auction::expiresAtMs);
            case "NEWEST" -> Comparator.comparingLong(Auction::createdAtMs).reversed();
            default -> Comparator.comparingLong(Auction::currentPrice);
        };
        out.sort(cmp.thenComparing(Auction::auctionId));
        return out;
    }

    public int activeCount() { return active.size(); }

    // ==================== Create Listing ====================

    /** Creates an auction listing from the player's currently held main-hand ItemStack (entity thread). */
    public AuctionResult createFromMainHand(
            Player seller,
            int mode,
            String currencyKey,
            long startPriceMinor,
            long buyoutPriceMinor,
            int durationHours
    ) {
        if (seller == null) return AuctionResult.fail("INVALID_ARGS");
        ItemStack hand = seller.getInventory().getItemInMainHand();
        if (hand == null || hand.getType().isAir()) return AuctionResult.fail("NO_ITEM_IN_HAND");
        ItemStack taken = hand.clone();
        ItemSignature sig = ItemSignature.of(taken, ItemSignature.MatchPolicy.EXACT);
        byte[] bytes = taken.serializeAsBytes();

        // Take item BEFORE charging/publishing; rollback on any failure!
        seller.getInventory().setItemInMainHand(null);
        long durationMs = Math.max(1L, durationHours > 0 ? durationHours : config.auctionDefaultDurationHours()) * 3_600_000L;
        AuctionResult res = createListingInternal(
                seller.getUniqueId(), sig.fastHash64(), sig.canonicalKey(), bytes, taken.getAmount(),
                mode, currencyKey, startPriceMinor, buyoutPriceMinor, durationMs,
                seller.hasPermission("aethershop.admin")
        );
        if (!res.success()) {
            // Exact rollback to player inventory (or escrow if hand slot somehow changed)
            int overflow = InventoryOps.giveOrOverflow(seller.getInventory(), taken.asOne(), taken.getAmount());
            if (overflow > 0) {
                escrow.depositItem(seller.getUniqueId(), taken.asOne(), overflow, "AUCTION_CREATE_ROLLBACK");
            }
        }
        return res;
    }

    /** Pure-JVM / programmatic listing creator for taken serialized item bytes (ideal for tests & custom integrations). */
    public AuctionResult createListingFromBytes(
            UUID sellerUuid,
            long sigHash,
            String sigKey,
            byte[] itemBytes,
            int mode,
            String currencyKey,
            long startPriceMinor,
            long buyoutPriceMinor,
            long durationMs
    ) {
        return createListingInternal(
                sellerUuid, sigHash, sigKey, itemBytes, 1,
                mode, currencyKey, startPriceMinor, buyoutPriceMinor, durationMs, false
        );
    }

    private AuctionResult createListingInternal(
            UUID sellerUuid,
            long sigHash,
            String sigKey,
            byte[] itemBytes,
            int ignoredQty,
            int mode,
            String currencyKey,
            long startPriceMinor,
            long buyoutPriceMinor,
            long durationMs,
            boolean bypassCap
    ) {
        if (!config.auctionEnabled()) return AuctionResult.fail("DISABLED");
        if (sellerUuid == null || itemBytes == null || itemBytes.length == 0 || startPriceMinor <= 0L) {
            return AuctionResult.fail("INVALID_ARGS");
        }
        int normalizedMode = mode == MODE_BID ? MODE_BID : MODE_BIN;
        long normalizedBuyout = normalizedMode == MODE_BID ? Math.max(0L, buyoutPriceMinor) : startPriceMinor;
        if (normalizedMode == MODE_BID && normalizedBuyout > 0L && normalizedBuyout <= startPriceMinor) {
            return AuctionResult.fail("BUYOUT_MUST_EXCEED_START");
        }
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return AuctionResult.fail("ECONOMY_UNAVAILABLE");
        CurrencySpec spec = ledger.currencies().find(currencyKey).orElse(null);
        if (spec == null || !spec.payable()) return AuctionResult.fail("CURRENCY_NOT_PAYABLE");

        if (!bypassCap && activeBySeller(sellerUuid).size() >= config.auctionMaxActivePerPlayer()) {
            return AuctionResult.fail("MAX_LISTINGS_REACHED");
        }

        // Charge non-refundable listing fee -> TAX_SINK("auction_listing")
        long feePpm = Math.round(config.auctionListingFeeRate() * MoneyMath128.ONE);
        long listingFee = MoneyMath128.multiplyDiv(startPriceMinor, feePpm, MoneyMath128.ONE, Rounding.CEIL);
        if (listingFee > 0L) {
            var feeTx = ledger.executeAtomic(new MultiLegTransfer(
                    UUID.randomUUID(), normalizedMode == MODE_BIN ? TxChannel.AUCTION_BIN : TxChannel.AUCTION_BID,
                    "AetherShop", sellerUuid,
                    List.of(
                            new LedgerLeg(AccountId.player(sellerUuid), spec.id(), -listingFee, true, Long.MAX_VALUE),
                            new LedgerLeg(AccountId.taxSink("auction_listing"), spec.id(), listingFee, false, Long.MAX_VALUE)
                    ),
                    false, "ah_listing_fee"
            ));
            if (!feeTx.success()) {
                return AuctionResult.fail("INSUFFICIENT_LISTING_FEE");
            }
        }

        long now = System.currentTimeMillis();
        long dur = Math.max(1_000L, durationMs);
        UUID id = UUID.randomUUID();
        Auction auction = new Auction(
                id, normalizedMode, STATUS_ACTIVE, sellerUuid, sigHash, sigKey, itemBytes,
                spec.id().key(), startPriceMinor, startPriceMinor, normalizedBuyout,
                null, 0, now, now + dur
        );
        active.put(id, auction);
        bySeller.computeIfAbsent(sellerUuid, _ -> ConcurrentHashMap.newKeySet()).add(id);
        db.auctions.upsertAsync(auction.toRow());
        scheduleExpiry(id, dur);
        return AuctionResult.ok(auction, listingFee, listingFee, false);
    }

    // ==================== Buy-It-Now / Buyout ====================

    public AuctionResult buyNow(UUID buyerUuid, UUID auctionId) {
        if (!config.auctionEnabled()) return AuctionResult.fail("DISABLED");
        if (buyerUuid == null || auctionId == null) return AuctionResult.fail("INVALID_ARGS");
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return AuctionResult.fail("ECONOMY_UNAVAILABLE");

        var permit = gate.tryAcquire("auction", auctionId.toString(), LEASE).orElse(null);
        if (permit == null) return AuctionResult.fail("BUSY");
        try (permit) {
            Auction a = active.get(auctionId);
            if (a == null || !a.isActive()) return AuctionResult.fail("NOT_ACTIVE");
            if (System.currentTimeMillis() >= a.expiresAtMs()) {
                return AuctionResult.fail("EXPIRED");
            }
            if (a.sellerUuid().equals(buyerUuid)) return AuctionResult.fail("SELF_TRADE");
            long price = a.mode() == MODE_BIN ? a.startPrice() : a.buyoutPrice();
            if (price <= 0L) return AuctionResult.fail("NO_BUYOUT");

            CurrencySpec spec = ledger.currencies().find(a.currencyKey()).orElse(null);
            if (spec == null) return AuctionResult.fail("UNKNOWN_CURRENCY");

            long taxPpm = Math.round(config.auctionSalesTaxRate() * MoneyMath128.ONE);
            long tax = MoneyMath128.multiplyDiv(price, taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
            long sellerNet = Math.max(0L, price - tax);

            // Single atomic tx: buyer pays price, previous highest bidder (if any) refunded from escrow, seller + tax credited!
            List<LedgerLeg> legs = new ArrayList<>(5);
            legs.add(new LedgerLeg(AccountId.player(buyerUuid), spec.id(), -price, true, Long.MAX_VALUE));
            if (a.highestBidder() != null && a.currentPrice() > 0L) {
                legs.add(new LedgerLeg(AccountId.escrow(auctionId), spec.id(), -a.currentPrice(), true, Long.MAX_VALUE));
                legs.add(new LedgerLeg(AccountId.player(a.highestBidder()), spec.id(), a.currentPrice(), false, spec.maxBalanceMinor()));
            }
            if (sellerNet > 0L) {
                legs.add(new LedgerLeg(AccountId.player(a.sellerUuid()), spec.id(), sellerNet, false, spec.maxBalanceMinor()));
            }
            if (tax > 0L) {
                legs.add(new LedgerLeg(AccountId.taxSink("auction_sale"), spec.id(), tax, false, Long.MAX_VALUE));
            }
            var tx = ledger.executeAtomic(new MultiLegTransfer(
                    UUID.randomUUID(), TxChannel.AUCTION_BIN, "AetherShop", buyerUuid,
                    legs, false, "ah_buy:" + auctionId
            ));
            if (!tx.success()) {
                return AuctionResult.fail("INSUFFICIENT_FUNDS");
            }

            Auction sold = new Auction(
                    a.auctionId(), a.mode(), STATUS_SOLD, a.sellerUuid(), a.itemSigHash(), a.itemSigKey(),
                    a.itemBytes(), a.currencyKey(), a.startPrice(), price, a.buyoutPrice(),
                    buyerUuid, a.extensionsUsed(), a.createdAtMs(), a.expiresAtMs()
            );
            removeActive(auctionId, a.sellerUuid());
            db.auctions.upsertAsync(sold.toRow());
            deliverAuctionItemToEscrow(buyerUuid, a.itemBytes(), "AUCTION_WIN");
            AuctionNotifier n = this.notifier;
            if (n != null) {
                if (a.highestBidder() != null && a.currentPrice() > 0L) {
                    n.onOutbid(a.highestBidder(), a.currencyKey(), a.currentPrice());
                }
                n.onSold(a.sellerUuid(), buyerUuid, a.currencyKey(), sellerNet);
            }
            return AuctionResult.ok(sold, price, tax, false);
        }
    }

    // ==================== Anti-Snipe Bidding ====================

    public long minimumNextBid(Auction a) {
        if (a.highestBidder() == null) return a.startPrice();
        long incPpm = Math.round(config.auctionMinBidIncrementRate() * MoneyMath128.ONE);
        long minInc = Math.max(1L, MoneyMath128.multiplyDiv(a.currentPrice(), incPpm, MoneyMath128.ONE, Rounding.CEIL));
        return ShopMath.addClamped(a.currentPrice(), minInc);
    }

    public AuctionResult placeBid(UUID bidderUuid, UUID auctionId, long bidMinor) {
        if (!config.auctionEnabled()) return AuctionResult.fail("DISABLED");
        if (bidderUuid == null || auctionId == null || bidMinor <= 0L) return AuctionResult.fail("INVALID_ARGS");
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return AuctionResult.fail("ECONOMY_UNAVAILABLE");

        var permit = gate.tryAcquire("auction", auctionId.toString(), LEASE).orElse(null);
        if (permit == null) return AuctionResult.fail("BUSY");
        try (permit) {
            Auction a = active.get(auctionId);
            if (a == null || !a.isActive()) return AuctionResult.fail("NOT_ACTIVE");
            long now = System.currentTimeMillis();
            if (now >= a.expiresAtMs()) return AuctionResult.fail("EXPIRED");
            if (a.mode() != MODE_BID) return AuctionResult.fail("NOT_BID_AUCTION");
            if (a.sellerUuid().equals(bidderUuid)) return AuctionResult.fail("SELF_TRADE");
            // Anti self-outbid snipe guard!
            if (bidderUuid.equals(a.highestBidder())) return AuctionResult.fail("ALREADY_HIGHEST_BIDDER");

            long minBid = minimumNextBid(a);
            if (bidMinor < minBid) return AuctionResult.fail("BID_TOO_LOW");

            // If bid meets/exceeds buyout price, trigger instant buyout cleanly
            if (a.buyoutPrice() > 0L && bidMinor >= a.buyoutPrice()) {
                permit.close();
                return buyNow(bidderUuid, auctionId);
            }

            CurrencySpec spec = ledger.currencies().find(a.currencyKey()).orElse(null);
            if (spec == null) return AuctionResult.fail("UNKNOWN_CURRENCY");

            // Single atomic tx: debit new bidder, refund previous highest bidder, credit escrow net difference!
            List<LedgerLeg> legs = new ArrayList<>(3);
            legs.add(new LedgerLeg(AccountId.player(bidderUuid), spec.id(), -bidMinor, true, Long.MAX_VALUE));
            if (a.highestBidder() != null && a.currentPrice() > 0L) {
                long netEscrowDelta = bidMinor - a.currentPrice();
                legs.add(new LedgerLeg(AccountId.player(a.highestBidder()), spec.id(), a.currentPrice(), false, spec.maxBalanceMinor()));
                if (netEscrowDelta != 0L) {
                    legs.add(new LedgerLeg(AccountId.escrow(auctionId), spec.id(), netEscrowDelta, netEscrowDelta < 0L, Long.MAX_VALUE));
                }
            } else {
                legs.add(new LedgerLeg(AccountId.escrow(auctionId), spec.id(), bidMinor, false, Long.MAX_VALUE));
            }

            var tx = ledger.executeAtomic(new MultiLegTransfer(
                    UUID.randomUUID(), TxChannel.AUCTION_BID, "AetherShop", bidderUuid,
                    legs, false, "ah_bid:" + auctionId
            ));
            if (!tx.success()) {
                return AuctionResult.fail("INSUFFICIENT_FUNDS");
            }

            // Anti-Snipe Extension
            long newExpires = a.expiresAtMs();
            int newExt = a.extensionsUsed();
            boolean extended = false;
            long windowMs = config.auctionAntiSnipeWindowSec() * 1_000L;
            long extendMs = config.auctionAntiSnipeExtendSec() * 1_000L;
            if (windowMs > 0L && extendMs > 0L
                    && (a.expiresAtMs() - now) <= windowMs
                    && newExt < config.auctionMaxAntiSnipeExtensions()) {
                newExpires = a.expiresAtMs() + extendMs;
                newExt++;
                extended = true;
            }

            Auction updated = new Auction(
                    a.auctionId(), a.mode(), STATUS_ACTIVE, a.sellerUuid(), a.itemSigHash(), a.itemSigKey(),
                    a.itemBytes(), a.currencyKey(), a.startPrice(), bidMinor, a.buyoutPrice(),
                    bidderUuid, newExt, a.createdAtMs(), newExpires
            );
            active.put(auctionId, updated);
            db.auctions.upsertAsync(updated.toRow());
            if (extended) {
                scheduleExpiry(auctionId, Math.max(50L, newExpires - now));
            }
            AuctionNotifier n = this.notifier;
            if (n != null && a.highestBidder() != null && a.currentPrice() > 0L) {
                n.onOutbid(a.highestBidder(), a.currencyKey(), a.currentPrice());
            }
            return AuctionResult.ok(updated, bidMinor, 0L, extended);
        }
    }

    // ==================== Cancel & TickWheel Expiry Settlement ====================

    public AuctionResult cancelListing(UUID actorUuid, UUID auctionId, boolean adminBypass) {
        if (auctionId == null) return AuctionResult.fail("INVALID_ARGS");
        var permit = gate.tryAcquire("auction", auctionId.toString(), LEASE).orElse(null);
        if (permit == null) return AuctionResult.fail("BUSY");
        try (permit) {
            Auction a = active.get(auctionId);
            if (a == null || !a.isActive()) return AuctionResult.fail("NOT_ACTIVE");
            if (!adminBypass && !a.sellerUuid().equals(actorUuid)) return AuctionResult.fail("NOT_OWNER");
            if (!adminBypass && a.highestBidder() != null) return AuctionResult.fail("HAS_BIDS");

            if (a.highestBidder() != null && a.currentPrice() > 0L) {
                EconomyLedgerService ledger = ledgerSupplier.get();
                if (ledger != null) {
                    CurrencySpec spec = ledger.currencies().find(a.currencyKey()).orElse(null);
                    if (spec != null) {
                        ledger.executeAtomic(new MultiLegTransfer(
                                UUID.randomUUID(), TxChannel.REFUND, "AetherShop", actorUuid,
                                List.of(
                                        new LedgerLeg(AccountId.escrow(auctionId), spec.id(), -a.currentPrice(), true, Long.MAX_VALUE),
                                        new LedgerLeg(AccountId.player(a.highestBidder()), spec.id(), a.currentPrice(), false, spec.maxBalanceMinor())
                                ),
                                false, "ah_admin_cancel_refund:" + auctionId
                        ));
                    }
                }
            }

            Auction cancelled = new Auction(
                    a.auctionId(), a.mode(), STATUS_CANCELLED, a.sellerUuid(), a.itemSigHash(), a.itemSigKey(),
                    a.itemBytes(), a.currencyKey(), a.startPrice(), a.currentPrice(), a.buyoutPrice(),
                    a.highestBidder(), a.extensionsUsed(), a.createdAtMs(), a.expiresAtMs()
            );
            removeActive(auctionId, a.sellerUuid());
            db.auctions.upsertAsync(cancelled.toRow());
            deliverAuctionItemToEscrow(a.sellerUuid(), a.itemBytes(), "AUCTION_CANCELLED");
            return AuctionResult.ok(cancelled, 0L, 0L, false);
        }
    }

    /** Settles an expired auction (invoked by the shared {@link TickWheel} or startup recovery). */
    public void settleExpired(UUID auctionId) {
        var permit = gate.tryAcquire("auction", auctionId.toString(), LEASE).orElse(null);
        if (permit == null) {
            scheduleExpiry(auctionId, 1_000L);
            return;
        }
        try (permit) {
            Auction a = active.get(auctionId);
            if (a == null || !a.isActive()) return;
            long now = System.currentTimeMillis();
            if (now < a.expiresAtMs()) {
                // Extended by anti-snipe while handle was firing; reschedule exact remaining time
                scheduleExpiry(auctionId, a.expiresAtMs() - now);
                return;
            }

            if (a.highestBidder() != null && a.currentPrice() > 0L) {
                EconomyLedgerService ledger = ledgerSupplier.get();
                if (ledger == null) {
                    scheduleExpiry(auctionId, 5_000L);
                    return;
                }
                CurrencySpec spec = ledger.currencies().find(a.currencyKey()).orElse(null);
                if (spec == null) return;

                long taxPpm = Math.round(config.auctionSalesTaxRate() * MoneyMath128.ONE);
                long tax = MoneyMath128.multiplyDiv(a.currentPrice(), taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
                long sellerNet = Math.max(0L, a.currentPrice() - tax);

                List<LedgerLeg> legs = new ArrayList<>(3);
                legs.add(new LedgerLeg(AccountId.escrow(auctionId), spec.id(), -a.currentPrice(), true, Long.MAX_VALUE));
                if (sellerNet > 0L) {
                    legs.add(new LedgerLeg(AccountId.player(a.sellerUuid()), spec.id(), sellerNet, false, spec.maxBalanceMinor()));
                }
                if (tax > 0L) {
                    legs.add(new LedgerLeg(AccountId.taxSink("auction_sale"), spec.id(), tax, false, Long.MAX_VALUE));
                }
                var tx = ledger.executeAtomic(new MultiLegTransfer(
                        UUID.randomUUID(), TxChannel.AUCTION_BID, "AetherShop", a.highestBidder(),
                        legs, false, "ah_settle:" + auctionId
                ));
                if (!tx.success()) {
                    scheduleExpiry(auctionId, 5_000L);
                    return;
                }

                Auction sold = new Auction(
                        a.auctionId(), a.mode(), STATUS_SOLD, a.sellerUuid(), a.itemSigHash(), a.itemSigKey(),
                        a.itemBytes(), a.currencyKey(), a.startPrice(), a.currentPrice(), a.buyoutPrice(),
                        a.highestBidder(), a.extensionsUsed(), a.createdAtMs(), a.expiresAtMs()
                );
                removeActive(auctionId, a.sellerUuid());
                db.auctions.upsertAsync(sold.toRow());
                deliverAuctionItemToEscrow(a.highestBidder(), a.itemBytes(), "AUCTION_WIN");
                AuctionNotifier n = this.notifier;
                if (n != null) n.onSold(a.sellerUuid(), a.highestBidder(), a.currencyKey(), sellerNet);
            } else {
                Auction expired = new Auction(
                        a.auctionId(), a.mode(), STATUS_EXPIRED, a.sellerUuid(), a.itemSigHash(), a.itemSigKey(),
                        a.itemBytes(), a.currencyKey(), a.startPrice(), a.currentPrice(), a.buyoutPrice(),
                        null, a.extensionsUsed(), a.createdAtMs(), a.expiresAtMs()
                );
                removeActive(auctionId, a.sellerUuid());
                db.auctions.upsertAsync(expired.toRow());
                deliverAuctionItemToEscrow(a.sellerUuid(), a.itemBytes(), "AUCTION_EXPIRED");
                AuctionNotifier n = this.notifier;
                if (n != null) n.onExpired(a.sellerUuid());
            }
        }
    }

    private void deliverAuctionItemToEscrow(UUID ownerUuid, byte[] rawItemBytes, String tag) {
        if (Bukkit.getServer() != null) {
            try {
                ItemStack stack = ItemStack.deserializeBytes(rawItemBytes);
                escrow.depositItem(ownerUuid, stack.asOne(), Math.max(1, stack.getAmount()), tag);
                return;
            } catch (Throwable ignored) {}
        }
        escrow.depositItemBytes(ownerUuid, rawItemBytes, 1, tag);
    }

    private void removeActive(UUID auctionId, UUID sellerUuid) {
        active.remove(auctionId);
        Set<UUID> set = bySeller.get(sellerUuid);
        if (set != null) set.remove(auctionId);
        TickWheel.TimerHandle handle = expiryHandles.remove(auctionId);
        if (handle != null) handle.cancel();
    }

    private void scheduleExpiry(UUID auctionId, long delayMs) {
        long ticks = Math.max(1L, (delayMs + 49L) / 50L);
        synchronized (wheelLock) {
            TickWheel.TimerHandle old = expiryHandles.remove(auctionId);
            if (old != null) old.cancel();
            TickWheel.TimerHandle next = tickWheel.schedule(() -> settleExpired(auctionId), ticks);
            expiryHandles.put(auctionId, next);
        }
    }
}
