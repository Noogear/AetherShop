package com.aether.shop.plugin.pshop;

import com.aether.chests.api.chest.RegularChest;
import com.aether.chests.api.chest.StorageChest;
import com.aether.item.ItemSignature;
import com.aether.shop.plugin.hook.EcosystemBridges;
import org.bukkit.block.Block;
import org.bukkit.block.BlockState;
import org.bukkit.block.Container;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.math.BigInteger;
import java.util.Objects;

/**
 * Polymorphic backing container adapter for {@code PlayerShop}s.
 * Supports vanilla Paper containers (Chest/Barrel/TrappedChest/ShulkerBox) as well as
 * {@code AetherChests} {@link StorageChest} (infinite BigInteger storage with strict non-voiding
 * CAS deposit/withdraw) and {@link RegularChest} (multi-page custom chests).
 */
public sealed interface ShopStockContainer
        permits ShopStockContainer.VanillaBlockContainer,
                ShopStockContainer.AetherStorageChestContainer,
                ShopStockContainer.AetherRegularChestContainer {

    int KIND_VANILLA = 0;
    int KIND_AETHER_STORAGE = 1;
    int KIND_AETHER_REGULAR = 2;

    int kind();

    long countMatching(ItemSignature signature, ItemStack prototype);

    long availableSpaceFor(ItemStack prototype);

    /** Atomically withdraws up to {@code quantity} matching items; returns actual withdrawn count. */
    int withdraw(ItemSignature signature, ItemStack prototype, int quantity);

    /**
     * Atomically deposits up to {@code quantity} units without EVER voiding excess items;
     * returns the exact count actually stored.
     */
    int deposit(ItemStack prototype, int quantity);

    /** Resolves a live backing container at {@code block} (must be called on the block's region thread). */
    static @Nullable ShopStockContainer resolve(@Nullable Block block) {
        if (block == null || block.getType().isAir()) {
            return null;
        }
        Object aetherChest = EcosystemBridges.findAetherChest(block.getLocation());
        if (aetherChest != null) {
            return AetherChestFactory.wrap(aetherChest);
        }
        BlockState state = block.getState();
        if (state instanceof Container container) {
            return new VanillaBlockContainer(container.getInventory());
        }
        return null;
    }

    /** Isolated wrapper factory so optional AetherChests classes are only linked when present. */
    final class AetherChestFactory {
        private AetherChestFactory() {}

        static @Nullable ShopStockContainer wrap(Object raw) {
            if (raw instanceof StorageChest sc) {
                return new AetherStorageChestContainer(sc);
            }
            if (raw instanceof RegularChest rc) {
                return new AetherRegularChestContainer(rc);
            }
            return null;
        }
    }

    // ==================== 1. Vanilla Chest / Barrel / Shulker ====================

    final class VanillaBlockContainer implements ShopStockContainer {
        private final Inventory inventory;

        public VanillaBlockContainer(Inventory inventory) {
            this.inventory = Objects.requireNonNull(inventory, "inventory");
        }

        public Inventory inventory() { return inventory; }

        @Override public int kind() { return KIND_VANILLA; }

        @Override
        public long countMatching(ItemSignature signature, ItemStack prototype) {
            long total = 0L;
            int size = inventory.getSize();
            for (int i = 0; i < size; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack != null && !stack.getType().isAir() && matches(stack, signature, prototype)) {
                    total += stack.getAmount();
                }
            }
            return total;
        }

        @Override
        public long availableSpaceFor(ItemStack prototype) {
            int maxStack = Math.max(1, prototype.getMaxStackSize());
            long space = 0L;
            int size = inventory.getSize();
            for (int i = 0; i < size; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack == null || stack.getType().isAir()) {
                    space += maxStack;
                } else if (stack.isSimilar(prototype) && stack.getAmount() < maxStack) {
                    space += (maxStack - stack.getAmount());
                }
            }
            return space;
        }

        @Override
        public int withdraw(ItemSignature signature, ItemStack prototype, int quantity) {
            if (quantity <= 0) return 0;
            int remaining = quantity;
            int size = inventory.getSize();
            for (int i = 0; i < size && remaining > 0; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack == null || stack.getType().isAir() || !matches(stack, signature, prototype)) {
                    continue;
                }
                int take = Math.min(remaining, stack.getAmount());
                if (take >= stack.getAmount()) {
                    inventory.setItem(i, null);
                } else {
                    stack.setAmount(stack.getAmount() - take);
                    inventory.setItem(i, stack);
                }
                remaining -= take;
            }
            return quantity - remaining;
        }

        @Override
        public int deposit(ItemStack prototype, int quantity) {
            if (quantity <= 0) return 0;
            int maxStack = Math.max(1, prototype.getMaxStackSize());
            int remaining = quantity;
            int size = inventory.getSize();
            // Pass 1: top up partial matching stacks
            for (int i = 0; i < size && remaining > 0; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack != null && !stack.getType().isAir() && stack.isSimilar(prototype) && stack.getAmount() < maxStack) {
                    int add = Math.min(remaining, maxStack - stack.getAmount());
                    stack.setAmount(stack.getAmount() + add);
                    inventory.setItem(i, stack);
                    remaining -= add;
                }
            }
            // Pass 2: fill empty slots
            for (int i = 0; i < size && remaining > 0; i++) {
                ItemStack stack = inventory.getItem(i);
                if (stack == null || stack.getType().isAir()) {
                    int add = Math.min(remaining, maxStack);
                    ItemStack placed = prototype.asOne();
                    placed.setAmount(add);
                    inventory.setItem(i, placed);
                    remaining -= add;
                }
            }
            return quantity - remaining;
        }
    }

    // ==================== 2. AetherChests Infinite StorageChest ====================

    final class AetherStorageChestContainer implements ShopStockContainer {
        private static final BigInteger MAX_LONG = BigInteger.valueOf(Long.MAX_VALUE);
        private final StorageChest chest;

        public AetherStorageChestContainer(StorageChest chest) {
            this.chest = Objects.requireNonNull(chest, "chest");
        }

        public StorageChest chest() { return chest; }

        @Override public int kind() { return KIND_AETHER_STORAGE; }

        @Override
        public long countMatching(ItemSignature signature, ItemStack prototype) {
            ItemStack stored = chest.getStoredItem();
            if (stored == null || stored.getType().isAir() || !matches(stored, signature, prototype)) {
                return 0L;
            }
            BigInteger amt = chest.getAmount();
            if (amt == null || amt.signum() <= 0) return 0L;
            return amt.compareTo(MAX_LONG) >= 0 ? Long.MAX_VALUE : amt.longValue();
        }

        @Override
        public long availableSpaceFor(ItemStack prototype) {
            ItemStack stored = chest.getStoredItem();
            if (stored != null && !stored.getType().isAir() && !stored.isSimilar(prototype)) {
                return 0L;
            }
            BigInteger max = chest.getMaxAmount();
            BigInteger cur = chest.getAmount();
            if (max == null || max.signum() <= 0) {
                return Long.MAX_VALUE;
            }
            BigInteger rem = max.subtract(cur != null ? cur : BigInteger.ZERO);
            if (rem.signum() <= 0) return 0L;
            return rem.compareTo(MAX_LONG) >= 0 ? Long.MAX_VALUE : rem.longValue();
        }

        @Override
        public int withdraw(ItemSignature signature, ItemStack prototype, int quantity) {
            if (quantity <= 0) return 0;
            int taken = chest.withdrawStrictly(prototype.asOne(), quantity);
            if (taken > 0) {
                chest.refreshDisplay();
            }
            return taken;
        }

        @Override
        public int deposit(ItemStack prototype, int quantity) {
            if (quantity <= 0) return 0;
            // Strictly non-voiding atomic CAS deposit — never voids player-sold items even if voidExcess is enabled!
            int stored = chest.depositStrictly(prototype.asOne(), quantity);
            if (stored > 0) {
                chest.refreshDisplay();
            }
            return stored;
        }
    }

    // ==================== 3. AetherChests Multi-Page RegularChest ====================

    final class AetherRegularChestContainer implements ShopStockContainer {
        private final RegularChest chest;

        public AetherRegularChestContainer(RegularChest chest) {
            this.chest = Objects.requireNonNull(chest, "chest");
        }

        public RegularChest chest() { return chest; }

        @Override public int kind() { return KIND_AETHER_REGULAR; }

        @Override
        public long countMatching(ItemSignature signature, ItemStack prototype) {
            long total = 0L;
            int pages = chest.getPagesAmount();
            for (int p = 0; p < pages; p++) {
                Inventory inv = chest.getPage(p);
                if (inv == null) continue;
                int usable = Math.min(inv.getSize(), chest.getUsablePageSize(p));
                for (int i = 0; i < usable; i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack != null && !stack.getType().isAir() && matches(stack, signature, prototype)) {
                        total += stack.getAmount();
                    }
                }
            }
            return total;
        }

        @Override
        public long availableSpaceFor(ItemStack prototype) {
            int maxStack = Math.max(1, prototype.getMaxStackSize());
            long space = 0L;
            int pages = chest.getPagesAmount();
            for (int p = 0; p < pages; p++) {
                Inventory inv = chest.getPage(p);
                if (inv == null) continue;
                int usable = Math.min(inv.getSize(), chest.getUsablePageSize(p));
                for (int i = 0; i < usable; i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack == null || stack.getType().isAir()) {
                        space += maxStack;
                    } else if (stack.isSimilar(prototype) && stack.getAmount() < maxStack) {
                        space += (maxStack - stack.getAmount());
                    }
                }
            }
            return space;
        }

        @Override
        public int withdraw(ItemSignature signature, ItemStack prototype, int quantity) {
            if (quantity <= 0) return 0;
            int remaining = quantity;
            int pages = chest.getPagesAmount();
            for (int p = 0; p < pages && remaining > 0; p++) {
                Inventory inv = chest.getPage(p);
                if (inv == null) continue;
                int usable = Math.min(inv.getSize(), chest.getUsablePageSize(p));
                for (int i = 0; i < usable && remaining > 0; i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack == null || stack.getType().isAir() || !matches(stack, signature, prototype)) {
                        continue;
                    }
                    int take = Math.min(remaining, stack.getAmount());
                    if (take >= stack.getAmount()) {
                        inv.setItem(i, null);
                    } else {
                        stack.setAmount(stack.getAmount() - take);
                        inv.setItem(i, stack);
                    }
                    remaining -= take;
                }
            }
            int withdrawn = quantity - remaining;
            if (withdrawn > 0) chest.markDirty();
            return withdrawn;
        }

        @Override
        public int deposit(ItemStack prototype, int quantity) {
            if (quantity <= 0) return 0;
            int maxStack = Math.max(1, prototype.getMaxStackSize());
            int remaining = quantity;
            int pages = chest.getPagesAmount();
            // Pass 1: top up existing partial stacks
            for (int p = 0; p < pages && remaining > 0; p++) {
                Inventory inv = chest.getPage(p);
                if (inv == null) continue;
                int usable = Math.min(inv.getSize(), chest.getUsablePageSize(p));
                for (int i = 0; i < usable && remaining > 0; i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack != null && !stack.getType().isAir() && stack.isSimilar(prototype) && stack.getAmount() < maxStack) {
                        int add = Math.min(remaining, maxStack - stack.getAmount());
                        stack.setAmount(stack.getAmount() + add);
                        inv.setItem(i, stack);
                        remaining -= add;
                    }
                }
            }
            // Pass 2: empty usable slots
            for (int p = 0; p < pages && remaining > 0; p++) {
                Inventory inv = chest.getPage(p);
                if (inv == null) continue;
                int usable = Math.min(inv.getSize(), chest.getUsablePageSize(p));
                for (int i = 0; i < usable && remaining > 0; i++) {
                    ItemStack stack = inv.getItem(i);
                    if (stack == null || stack.getType().isAir()) {
                        int add = Math.min(remaining, maxStack);
                        ItemStack placed = prototype.asOne();
                        placed.setAmount(add);
                        inv.setItem(i, placed);
                        remaining -= add;
                    }
                }
            }
            int stored = quantity - remaining;
            if (stored > 0) chest.markDirty();
            return stored;
        }
    }

    private static boolean matches(ItemStack stack, ItemSignature signature, ItemStack prototype) {
        if (prototype != null && stack.isSimilar(prototype)) {
            return true;
        }
        return ItemSignature.of(stack, signature.policy()).equals(signature);
    }
}
