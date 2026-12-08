package com.aether.shop.plugin.pshop;

import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.hologram.HologramDisplayOptions;
import com.aether.hologram.HologramManager;
import com.aether.hologram.InteractionHologram;
import com.aether.hologram.ItemHologram;
import com.aether.hologram.TextHologram;
import com.aether.packet.PacketInteractionRouter;
import com.aether.packet.PaperChunkVisibilityBridge;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.text.AetherText;
import io.github.retrooper.packetevents.util.SpigotConversionUtil;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

    private final HologramManager holograms;
    private final PacketInteractionRouter<UUID> interactionRouter;
    private final @Nullable PaperChunkVisibilityBridge.Handle bridgeHandle;
    private final Supplier<EconomyLedgerService> ledgerSupplier;
    private final ShopMessages messages;
    private final double viewDistance;
    private final ConcurrentHashMap<UUID, ShopVisualSet> active = new ConcurrentHashMap<>();
    private volatile float currentSpinYaw = 0.0f;

    public PlayerShopHologramManager(
            Plugin plugin,
            double viewDistance,
            ShopMessages messages,
            Supplier<EconomyLedgerService> ledgerSupplier,
            PacketInteractionRouter.ClickHandler<UUID> clickHandler
    ) {
        Objects.requireNonNull(plugin, "plugin");
        this.viewDistance = Math.max(8.0, viewDistance);
        this.messages = Objects.requireNonNull(messages, "messages");
        this.ledgerSupplier = Objects.requireNonNull(ledgerSupplier, "ledgerSupplier");
        this.holograms = new HologramManager();
        this.holograms.configureVisibility(this.viewDistance, 1.5, 4.0);
        PaperChunkVisibilityBridge bridge = PaperChunkVisibilityBridge.sharedOrLocal(plugin);
        this.bridgeHandle = this.holograms.attach(plugin, bridge);
        this.interactionRouter = PacketInteractionRouter.sharedOrLocal(plugin, 180L, clickHandler);
    }

    @Override
    public void onShopActivated(PlayerShopService.PlayerShop shop) {
        if (shop == null) return;
        UUID id = shop.shopId();
        onShopDeactivated(id);

        double cx = shop.blockX() + 0.5;
        double cy = shop.blockY();
        double cz = shop.blockZ() + 0.5;
        String prefix = "pshop:" + id + ":";

        HologramDisplayOptions textOpts = HologramDisplayOptions.DEFAULT
                .withScale(0.75f)
                .withBackground(0x88101420);
        TextHologram text = new TextHologram(
                prefix + "text", holograms.allocateEntityId(),
                shop.world(), cx, cy + 1.85, cz, textOpts, formatText(shop)
        );
        text.viewDistance(viewDistance);

        HologramDisplayOptions itemOpts = HologramDisplayOptions.DEFAULT
                .withScale(0.55f)
                .withBillboard((byte) 1);
        ItemStack bukkitProto = shop.prototype();
        var peItem = SpigotConversionUtil.fromBukkitItemStack(bukkitProto);
        ItemHologram item = new ItemHologram(
                prefix + "item", holograms.allocateEntityId(),
                shop.world(), cx, cy + 1.32, cz, itemOpts, peItem, (byte) 7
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
        if (active.isEmpty()) return;
        float nextYaw = (currentSpinYaw + (float) (Math.PI / 4.0)) % (float) (Math.PI * 2.0);
        currentSpinYaw = nextYaw;
        var dispatcher = holograms.dispatcher();
        for (ShopVisualSet set : active.values()) {
            if (!set.item().viewers().isEmpty()) {
                set.item().spinYaw(nextYaw, interpolationTicks, dispatcher);
            }
        }
    }

    private Component formatText(PlayerShopService.PlayerShop shop) {
        boolean selling = shop.tradeMode() == PlayerShopService.MODE_SELLING;
        String modeTag = selling
                ? messages.raw("hologram.mode-sell", "<#34d399><bold>出售</bold>")
                : messages.raw("hologram.mode-buy", "<#fbbf24><bold>收购</bold>");
        String itemName = resolveItemName(shop.prototype());
        String priceStr = formatCurrency(shop.currencyKey(), shop.unitPriceMinor());
        String outOfStock = messages.raw("hologram.out-of-stock", "<red>缺货");
        String stockStr = selling
                ? (shop.cachedStock() > 0 ? "<green>" + shop.cachedStock() : outOfStock)
                : "<aqua>" + shop.cachedStock();
        String ownerName = resolveOwnerName(shop.ownerUuid());
        String tpl = messages.raw("hologram.shop-lines",
                "{mode_tag} <white>{item}</white>\n<gold>{price}</gold> <gray>/ 个  <dark_gray>|  <gray>库存: {stock}\n<dark_gray>店主: <gray>{owner}  <dark_gray>[左键速购 · 右键选量]");
        String rendered = tpl
                .replace("{mode_tag}", modeTag)
                .replace("{item}", escape(itemName))
                .replace("{price}", priceStr)
                .replace("{stock}", stockStr)
                .replace("{owner}", escape(ownerName));
        return AetherText.render(rendered);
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

    private static String resolveItemName(ItemStack stack) {
        if (stack.hasItemMeta() && stack.getItemMeta().hasDisplayName()) {
            Component dn = stack.getItemMeta().displayName();
            if (dn != null) return PlainTextComponentSerializer.plainText().serialize(dn);
        }
        return stack.getType().name().toLowerCase(java.util.Locale.ROOT).replace('_', ' ');
    }

    private static String resolveOwnerName(UUID ownerUuid) {
        if (Bukkit.getServer() == null) return ownerUuid.toString().substring(0, 8);
        OfflinePlayer op = Bukkit.getOfflinePlayer(ownerUuid);
        String name = op.getName();
        return name != null && !name.isBlank() ? name : ownerUuid.toString().substring(0, 8);
    }

    private static String escape(String s) {
        return s.replace("<", "\\<");
    }

    @Override
    public void close() {
        for (UUID id : java.util.List.copyOf(active.keySet())) {
            onShopDeactivated(id);
        }
        holograms.clear();
        interactionRouter.close();
        if (bridgeHandle != null) {
            bridgeHandle.close();
        }
    }
}
