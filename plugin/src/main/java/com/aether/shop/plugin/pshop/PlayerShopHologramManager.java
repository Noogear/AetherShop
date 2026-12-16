package com.aether.shop.plugin.pshop;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.hologram.HologramDisplayOptions;
import com.aether.hologram.HologramManager;
import com.aether.hologram.InteractionHologram;
import com.aether.hologram.ItemHologram;
import com.aether.hologram.TextHologram;
import com.aether.item.GuiItems;
import com.aether.packet.EntityIdAllocator;
import com.aether.packet.PacketDispatcher;
import com.aether.packet.PacketInteractionRouter;
import com.aether.packet.PaperChunkVisibilityBridge;
import com.aether.runtime.PlayerIdentityCache;
import com.aether.config.paper.MessageBundle;
import com.aether.text.TagArgs;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;

import java.util.List;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * Zero-world-entity packet hologram manager for {@link PlayerShopService}.
 *
 * <p>Each active (chunk-loaded) PlayerShop renders 3 pure packet entities:
 * <ol>
 *   <li>Floating {@link TextHologram} with mode badge, item name, price, and cached stock;</li>
 *   <li>Floating {@link ItemHologram} hovering above the chest;</li>
 *   <li>Clickable {@link InteractionHologram} bound to a shared {@link PacketInteractionRouter}.</li>
 * </ol>
 * Strictly event-driven — zero 1Hz polling! Updates occur solely on chunk load/unload, shop
 * create/delete, trade, reprice, or mode toggle.
 */
public final class PlayerShopHologramManager implements PlayerShopService.ShopVisualListener, AutoCloseable {

    private record ShopVisualSet(String textId, String itemId, String hitId, TextHologram text, ItemHologram item, InteractionHologram hit) {}

    private static final HologramDisplayOptions TEXT_OPTIONS = HologramDisplayOptions.DEFAULT
            .withScale(0.75f)
            .withBackground(0x88101420);
    private static final HologramDisplayOptions ITEM_OPTIONS = HologramDisplayOptions.DEFAULT
            .withScale(0.55f)
            .withBillboard((byte) 1);
    private static final float SPIN_STEP = (float) (Math.PI / 4.0);
    private static final float FULL_TURN = (float) (Math.PI * 2.0);

    private final HologramManager holograms;
    private final PaperChunkVisibilityBridge.Handle visibilityHandle;
    private final PacketInteractionRouter<UUID> interactionRouter;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final MessageBundle messages;
    private final PlayerIdentityCache identityCache;
    private final double viewDistance;
    private final ConcurrentHashMap<UUID, ShopVisualSet> active = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile float currentSpinYaw = 0.0f;

    public PlayerShopHologramManager(
            Plugin plugin,
            double viewDistance,
            MessageBundle messages,
            Supplier<EconomyLedgerService> ledgerSupplier,
            PacketInteractionRouter.ClickHandler<UUID> clickHandler
    ) {
        Objects.requireNonNull(plugin, "plugin");
        this.viewDistance = Math.max(8.0, viewDistance);
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.identityCache = PlayerIdentityCache.sharedOrLocal(plugin);
        this.holograms = new HologramManager(
                new EntityIdAllocator(),
                PacketDispatcher.sharedOrLocal(plugin)
        );
        this.holograms.configureVisibility(this.viewDistance, 1.5, 4.0);
        this.visibilityHandle = this.holograms.attach(plugin, PaperChunkVisibilityBridge.sharedOrLocal(plugin));
        this.interactionRouter = PacketInteractionRouter.sharedOrLocal(plugin, 180L, clickHandler);
    }

    @Override
    public void onShopActivated(PlayerShopService.PlayerShop shop) {
        if (shop == null || closed.get()) return;
        UUID id = shop.shopId();
        onShopDeactivated(id);

        double cx = shop.blockX() + 0.5;
        double cy = shop.blockY();
        double cz = shop.blockZ() + 0.5;
        String prefix = "pshop:" + id + ":";

        TextHologram text = new TextHologram(
                prefix + "text", holograms.allocateEntityId(),
                shop.world(), cx, cy + 1.85, cz, TEXT_OPTIONS, formatText(shop)
        );
        text.viewDistance(viewDistance);

        ItemStack bukkitProto = shop.prototype();
        var peItem = SpigotConversionUtil.fromBukkitItemStack(bukkitProto);
        ItemHologram item = new ItemHologram(
                prefix + "item", holograms.allocateEntityId(),
                shop.world(), cx, cy + 1.32, cz, ITEM_OPTIONS, peItem, (byte) 7
        );
        item.viewDistance(viewDistance);

        InteractionHologram hit = new InteractionHologram(
                prefix + "hit", holograms.allocateEntityId(),
                shop.world(), cx, cy + 1.0, cz, 0.9f, 1.2f, true
        ).bindRouter(interactionRouter, id);
        hit.viewDistance(viewDistance);

        holograms.register(text);
        holograms.register(item);
        holograms.register(hit);
        active.put(id, new ShopVisualSet(text.id(), item.id(), hit.id(), text, item, hit));
    }

    @Override
    public void onShopUpdated(PlayerShopService.PlayerShop shop) {
        if (shop == null) return;
        ShopVisualSet set = active.get(shop.shopId());
        if (set == null) {
            return;
        }
        set.text().setText(formatText(shop), holograms.dispatcher());
    }

    @Override
    public void onShopDeactivated(UUID shopId) {
        ShopVisualSet set = active.remove(shopId);
        if (set == null) return;
        holograms.unregister(set.textId());
        holograms.unregister(set.itemId());
        holograms.unregister(set.hitId());
    }

    /** Gently advances client-side interpolated yaw rotation ONLY for active shops that currently have viewers. */
    public void advanceItemSpin(int interpolationTicks) {
        if (closed.get() || active.isEmpty()) return;
        float nextYaw = (currentSpinYaw + SPIN_STEP) % FULL_TURN;
        currentSpinYaw = nextYaw;
        var dispatcher = holograms.dispatcher();
        int interpTicks = Math.max(1, interpolationTicks);
        float half = nextYaw * 0.5f;
        var rotation = new com.github.retrooper.packetevents.util.Quaternion4f(
                0.0f, (float) Math.sin(half), 0.0f, (float) Math.cos(half));
        var nextOptions = ITEM_OPTIONS
                .withInterpolation(interpTicks, ITEM_OPTIONS.teleportDuration())
                .withYawSpinRadians(nextYaw);
        dispatcher.runInFrame(() -> {
            for (ShopVisualSet set : active.values()) {
                ItemHologram item = set.item();
                if (!item.isDestroyed() && !item.viewers().isEmpty()) {
                    item.spinYaw(nextOptions, rotation, dispatcher);
                }
            }
        });
    }

    private Component formatText(PlayerShopService.PlayerShop shop) {
        boolean selling = shop.tradeMode() == PlayerShopService.MODE_SELLING;
        Component modeTag = messages.render(selling ? "hologram.mode-sell" : "hologram.mode-buy");
        Component stockComp = selling
                ? (shop.cachedStock() > 0
                        ? Component.text(shop.cachedStock(), NamedTextColor.GREEN)
                        : messages.render("hologram.out-of-stock"))
                : Component.text(shop.cachedStock(), NamedTextColor.AQUA);
        return messages.render("hologram.shop-lines", TagArgs.of(
                "mode_tag", modeTag,
                "item", GuiItems.resolveItemName(shop.prototype()),
                "price", formatCurrency(shop.currencyKey(), shop.unitPriceMinor()),
                "stock", stockComp,
                "owner", resolveOwnerName(shop.ownerUuid())
        ));
    }

    private String formatCurrency(String currencyKey, long minor) {
        EconomyLedgerService ledger = ledgerSupplier.get();
        if (ledger != null) {
            CurrencySpec spec = ledger.currencies().find(currencyKey).orElse(null);
            if (spec != null) {
                return spec.symbol() + MoneyMath128.formatMinor(minor, spec.scale());
            }
        }
        return MoneyMath128.formatMinor(minor, 2) + " " + currencyKey;
    }

    private String resolveOwnerName(UUID ownerUuid) {
        if (Bukkit.getServer() == null) return ownerUuid.toString().substring(0, 8);
        return identityCache.nameOrShortUuid(ownerUuid);
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) return;
        for (UUID id : List.copyOf(active.keySet())) {
            onShopDeactivated(id);
        }
        try {
            visibilityHandle.close();
        } catch (Exception ignored) {
        }
        holograms.clear();
        interactionRouter.close();
    }
}
