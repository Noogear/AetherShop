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
import com.aether.runtime.notify.BatchedPlayerNotifier;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.util.ShopMath;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Executes atomic single-tx P2P customer BUY and SELL trades against a container-backed {@link PlayerShopService.PlayerShop}.
 */
final class PlayerShopTransactionOps {
    private static final Duration LEASE = Duration.ofSeconds(10);

    private final PlayerShopService service;
    private final PlayerShopSpatialIndex index;
    private final EscrowService escrow;
    private final TransactionGate gate;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final @Nullable ProtectionService protection;
    private final @Nullable BatchedPlayerNotifier<PlayerShopService.OwnerSaleBatch> ownerNotifier;

    PlayerShopTransactionOps(
            PlayerShopService service,
            PlayerShopSpatialIndex index,
            EscrowService escrow,
            TransactionGate gate,
            Supplier<EconomyLedgerService> ledgerSupplier,
            @Nullable ProtectionService protection,
            @Nullable BatchedPlayerNotifier<PlayerShopService.OwnerSaleBatch> ownerNotifier
    ) {
        this.service = service;
        this.index = index;
        this.escrow = escrow;
        this.gate = gate;
        this.ledgerSupplier = ledgerSupplier;
        this.protection = protection;
        this.ownerNotifier = ownerNotifier;
    }

    PlayerShopService.OpResult trade(Player shopper, UUID shopId, int quantity) {
        if (!service.config().playerShopEnabled()) return PlayerShopService.OpResult.fail("DISABLED");
        if (shopper == null || shopId == null || quantity <= 0) return PlayerShopService.OpResult.fail("INVALID_ARGS");

        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger == null) return PlayerShopService.OpResult.fail("ECONOMY_UNAVAILABLE");

        var actorPermit = gate.tryAcquire("shop_actor", shopper.getUniqueId().toString(), LEASE).orElse(null);
        if (actorPermit == null) return PlayerShopService.OpResult.fail("BUSY");
        try (actorPermit) {
            var shopPermit = gate.tryAcquire("pshop", shopId.toString(), LEASE).orElse(null);
            if (shopPermit == null) return PlayerShopService.OpResult.fail("BUSY");
            try (shopPermit) {
                PlayerShopService.PlayerShop shop = index.get(shopId);
                if (shop == null) return PlayerShopService.OpResult.fail("NOT_FOUND");
                if (shop.ownerUuid().equals(shopper.getUniqueId())) return PlayerShopService.OpResult.fail("SELF_TRADE");

                World world = Bukkit.getWorld(shop.world());
                if (world == null || !world.isChunkLoaded(shop.chunkX(), shop.chunkZ())) {
                    return PlayerShopService.OpResult.fail("CHUNK_UNLOADED");
                }
                Block block = world.getBlockAt(shop.blockX(), shop.blockY(), shop.blockZ());
                if (protection != null && !protection.canTradeShop(shopper, block)) {
                    return PlayerShopService.OpResult.fail("TRADE_DENIED");
                }
                ShopStockContainer container = ShopStockContainer.resolve(block);
                if (container == null) return PlayerShopService.OpResult.fail("CONTAINER_MISSING");

                CurrencySpec spec = ledger.currencies().find(shop.currencyKey()).orElse(null);
                if (spec == null || !spec.payable()) return PlayerShopService.OpResult.fail("CURRENCY_NOT_PAYABLE");

                ItemStack proto = shop.prototype();
                ItemSignature sig = shop.signature();
                return shop.tradeMode() == PlayerShopService.MODE_SELLING
                        ? executeCustomerBuy(shopper, shop, container, proto, sig, quantity, spec, ledger)
                        : executeCustomerSell(shopper, shop, container, proto, sig, quantity, spec, ledger);
            }
        }
    }

    private PlayerShopService.OpResult executeCustomerBuy(
            Player buyer, PlayerShopService.PlayerShop shop, ShopStockContainer container,
            ItemStack proto, ItemSignature sig, int quantity,
            CurrencySpec spec, EconomyLedgerService ledger
    ) {
        long available = container.countMatching(sig, proto);
        int actualQty = (int) Math.min(quantity, Math.min(available, Integer.MAX_VALUE));
        if (actualQty <= 0) {
            service.updateCachedStock(shop.shopId(), 0L);
            return PlayerShopService.OpResult.fail("OUT_OF_STOCK");
        }
        long gross = ShopMath.multiplyClamped(shop.unitPriceMinor(), actualQty);
        long taxPpm = Math.round(service.config().playerShopSalesTaxRate() * MoneyMath128.ONE);
        long tax = MoneyMath128.multiplyDiv(gross, taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
        long ownerNet = Math.max(0L, gross - tax);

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
            return PlayerShopService.OpResult.fail("INSUFFICIENT_FUNDS");
        }

        int withdrawn = container.withdraw(sig, proto, actualQty);
        if (withdrawn < actualQty) {
            if (withdrawn > 0) container.deposit(proto, withdrawn);
            List<LedgerLeg> rollback = new ArrayList<>(3);
            rollback.add(new LedgerLeg(AccountId.player(buyer.getUniqueId()), spec.id(), gross, false, spec.maxBalanceMinor()));
            if (ownerNet > 0L) rollback.add(new LedgerLeg(AccountId.player(shop.ownerUuid()), spec.id(), -ownerNet, false, Long.MAX_VALUE));
            if (tax > 0L) rollback.add(new LedgerLeg(AccountId.taxSink("player_shop"), spec.id(), -tax, false, Long.MAX_VALUE));
            ledger.executeAtomic(new MultiLegTransfer(
                    UUID.randomUUID(), TxChannel.REFUND, "AetherShop", buyer.getUniqueId(),
                    rollback, false, "pshop_race_rollback:" + shop.shopId()
            ));
            service.updateCachedStock(shop.shopId(), container.countMatching(sig, proto));
            return PlayerShopService.OpResult.fail("OUT_OF_STOCK");
        }

        int escrowed = InventoryOps.giveOrOverflow(buyer.getInventory(), proto.asOne(), actualQty);
        if (escrowed > 0) {
            escrow.depositItem(buyer.getUniqueId(), proto.asOne(), escrowed, "PSHOP_OVERFLOW");
        }

        service.updateCachedStock(shop.shopId(), container.countMatching(sig, proto));
        notifyOwner(shop.ownerUuid(), spec.id().key(), ownerNet, actualQty);
        return PlayerShopService.OpResult.ok(index.getOrDefault(shop.shopId(), shop), gross, tax, actualQty, escrowed);
    }

    private PlayerShopService.OpResult executeCustomerSell(
            Player seller, PlayerShopService.PlayerShop shop, ShopStockContainer container,
            ItemStack proto, ItemSignature sig, int quantity,
            CurrencySpec spec, EconomyLedgerService ledger
    ) {
        long space = container.availableSpaceFor(proto);
        int actualQty = (int) Math.min(quantity, Math.min(space, Integer.MAX_VALUE));
        if (actualQty <= 0) {
            return PlayerShopService.OpResult.fail("CONTAINER_FULL");
        }
        int playerHas = InventoryOps.countMatching(seller.getInventory(), sig, false);
        actualQty = Math.min(actualQty, playerHas);
        if (actualQty <= 0) {
            return PlayerShopService.OpResult.fail("INSUFFICIENT_ITEMS");
        }

        long gross = ShopMath.multiplyClamped(shop.unitPriceMinor(), actualQty);
        long taxPpm = Math.round(service.config().playerShopSalesTaxRate() * MoneyMath128.ONE);
        long tax = MoneyMath128.multiplyDiv(gross, taxPpm, MoneyMath128.ONE, Rounding.FLOOR);
        long sellerNet = Math.max(0L, gross - tax);

        var take = InventoryOps.takeMatching(seller.getInventory(), sig, actualQty, false);
        if (!take.success()) {
            return PlayerShopService.OpResult.fail("INSUFFICIENT_ITEMS");
        }

        int deposited = container.deposit(proto, actualQty);
        if (deposited < actualQty) {
            if (deposited > 0) container.withdraw(sig, proto, deposited);
            take.rollback(seller.getInventory());
            return PlayerShopService.OpResult.fail("CONTAINER_FULL");
        }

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
            return PlayerShopService.OpResult.fail("OWNER_INSUFFICIENT_FUNDS");
        }

        service.updateCachedStock(shop.shopId(), container.countMatching(sig, proto));
        notifyOwner(shop.ownerUuid(), spec.id().key(), -gross, actualQty);
        return PlayerShopService.OpResult.ok(index.getOrDefault(shop.shopId(), shop), gross, tax, actualQty, 0);
    }

    private void notifyOwner(UUID ownerUuid, String currencyKey, long deltaMinor, int items) {
        if (ownerNotifier == null) return;
        ownerNotifier.accumulate(ownerUuid, batch -> {
            batch.tradeCount().incrementAndGet();
            batch.totalItems().addAndGet(items);
            batch.currencyNetMinor()
                    .computeIfAbsent(currencyKey, _ -> new AtomicLong())
                    .addAndGet(deltaMinor);
        });
    }
}
