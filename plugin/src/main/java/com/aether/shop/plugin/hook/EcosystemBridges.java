package com.aether.shop.plugin.hook;

import com.aether.chests.api.AetherChestsAPI;
import com.aether.chests.api.chest.AetherChest;
import com.aether.chests.api.chest.RegularChest;
import com.aether.chests.api.chest.StorageChest;
import com.aether.hook.DeferredPluginHook;
import com.aether.item.CustomItemRegistry;
import com.aether.sky.api.AetherSkyAPI;
import com.aether.sky.api.event.IslandPostDeleteEvent;
import com.aether.sky.api.event.IslandPostResetEvent;
import com.aether.sky.api.event.IslandTransferOwnerEvent;
import com.aether.sky.api.island.Island;
import com.aether.text.AetherText;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Isolated optional bridges for PlayerShop backing storage (AetherChests) and island lifecycle
 * (AetherSky), plus unified {@link CustomItemRegistry} item resolution. Never couples to external
 * item/pet/minion plugin APIs directly.
 */
public final class EcosystemBridges {
    private EcosystemBridges() {}

    public static boolean isEnabled(String pluginName) {
        return Bukkit.getServer() != null && Bukkit.getPluginManager().isPluginEnabled(pluginName);
    }

    /**
     * Resolves an item via AetherLib's unified {@link CustomItemRegistry} (CraftEngine,
     * AetherChests, AetherMinions, etc.) with vanilla {@link Material} fallback.
     */
    public static @Nullable ItemStack createProviderItem(
            @Nullable String provider,
            @Nullable String id,
            Material fallbackMaterial,
            @Nullable String displayNameMiniMessage
    ) {
        ItemStack created = null;
        if (provider != null && !provider.isBlank() && id != null && !id.isBlank()) {
            String p = provider.trim().toLowerCase(Locale.ROOT);
            String trimmedId = id.trim();
            String spec = ("custom".equals(p) || CustomItemRegistry.hasPrefix(trimmedId))
                    ? trimmedId
                    : (p + ":" + trimmedId);
            created = CustomItemRegistry.build(spec);
        }
        if (created == null || created.getType().isAir()) {
            Material mat = (fallbackMaterial != null && !fallbackMaterial.isAir()) ? fallbackMaterial : Material.STONE;
            created = new ItemStack(mat);
        }
        if (displayNameMiniMessage != null && !displayNameMiniMessage.isBlank()) {
            var meta = created.getItemMeta();
            if (meta != null) {
                meta.displayName(AetherText.render(displayNameMiniMessage));
                created.setItemMeta(meta);
            }
        }
        return created;
    }

    public static @Nullable Object findAetherChest(Location location) {
        if (location == null || !isEnabled("AetherChests")) return null;
        return ChestsHook.getBackingChest(location);
    }

    public static @Nullable UUID resolveIslandIdAt(Location location) {
        if (location == null || !isEnabled("AetherSky")) return null;
        return SkyHook.islandIdAt(location);
    }

    /** Safely teleports a shopper to a player shop location, respecting AetherSky bans and island locks. */
    public static boolean canTeleportToShop(Player shopper, Location target) {
        if (shopper == null || target == null) return false;
        if (!isEnabled("AetherSky")) return true;
        return SkyHook.canVisit(shopper, target);
    }

    public static void teleportSafely(Player player, Location target) {
        if (player == null || target == null) return;
        if (isEnabled("AetherSky") && SkyHook.teleportSafe(player, target)) {
            return;
        }
        player.teleportAsync(target);
    }

    /** Registers AetherSky island lifecycle listeners (delete, reset, transfer) with deferred hook support. */
    public static AutoCloseable registerSkyLifecycleListener(
            Plugin plugin,
            Consumer<UUID> onIslandLiquidate,
            BiConsumer<UUID, UUID> onIslandTransferOwner
    ) {
        AtomicReference<@Nullable Listener> registered = new AtomicReference<>();
        AutoCloseable hook = DeferredPluginHook.whenEnabled(plugin, "AetherSky", () -> {
            if (registered.get() == null) {
                Listener listener = SkyHook.register(plugin, onIslandLiquidate, onIslandTransferOwner);
                if (!registered.compareAndSet(null, listener)) {
                    HandlerList.unregisterAll(listener);
                }
            }
        }, () -> {
            Listener prev = registered.getAndSet(null);
            if (prev != null) {
                HandlerList.unregisterAll(prev);
            }
        });
        return () -> {
            try {
                hook.close();
            } finally {
                Listener prev = registered.getAndSet(null);
                if (prev != null) {
                    HandlerList.unregisterAll(prev);
                }
            }
        };
    }

    // ==================== Isolated Inner Hook Classes (lazy classloading) ====================

    private static final class ChestsHook {
        static @Nullable AetherChest getBackingChest(Location loc) {
            try {
                AetherChest backing = AetherChestsAPI.resolveValidBackingChest(loc);
                return (backing instanceof StorageChest || backing instanceof RegularChest) ? backing : null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final class SkyHook {
        static @Nullable UUID islandIdAt(Location loc) {
            try {
                if (!AetherSkyAPI.isAvailable()) return null;
                return AetherSkyAPI.spatial().getIslandAt(loc).map(Island::id).orElse(null);
            } catch (Throwable ignored) {
                return null;
            }
        }

        static boolean canVisit(Player shopper, Location loc) {
            try {
                if (!AetherSkyAPI.isAvailable()) return true;
                if (!AetherSkyAPI.worlds().isIslandWorld(loc.getWorld().getName())) return true;
                if (AetherSkyAPI.get().isBypassing(shopper)) return true;
                Island island = AetherSkyAPI.spatial().getIslandAt(loc).orElse(null);
                if (island == null) return true;
                UUID pid = shopper.getUniqueId();
                if (island.membership().isTrusted(pid)) return true;
                return !island.membership().isBanned(pid);
            } catch (Throwable ignored) {
                return true;
            }
        }

        static boolean teleportSafe(Player player, Location loc) {
            try {
                if (!AetherSkyAPI.isAvailable()) return false;
                AetherSkyAPI.teleports().teleportSafe(player, com.aether.sky.api.island.IslandPoint.of(loc));
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        static Listener register(Plugin plugin, Consumer<UUID> onLiquidate, BiConsumer<UUID, UUID> onTransfer) {
            Listener listener = new Listener() {
                @EventHandler(priority = EventPriority.MONITOR)
                public void onDelete(IslandPostDeleteEvent event) {
                    onLiquidate.accept(event.island().id());
                }

                @EventHandler(priority = EventPriority.MONITOR)
                public void onReset(IslandPostResetEvent event) {
                    onLiquidate.accept(event.island().id());
                }

                @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
                public void onTransfer(IslandTransferOwnerEvent event) {
                    onTransfer.accept(event.island().id(), event.newOwner());
                }
            };
            Bukkit.getPluginManager().registerEvents(listener, plugin);
            return listener;
        }
    }
}
