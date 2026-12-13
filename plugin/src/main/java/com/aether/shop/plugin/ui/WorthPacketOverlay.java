package com.aether.shop.plugin.ui;

import com.aether.economy.MoneyMath128;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.market.MarketService.CachedWorthHint;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.text.AetherText;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemLore;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;
import net.kyori.adventure.text.Component;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Pure Netty-thread client-side Worth Lore packet overlay active ONLY while a player has a Sell
 * Basket open. Supports BOTH vanilla items AND custom items (CraftEngine / ItemsAdder / Nexo /
 * Oraxen / AetherChests) directly from protocol {@code CUSTOM_DATA} / {@code ITEM_MODEL} NBT!
 *
 * <p>Hard performance contract: ZERO Bukkit API, ZERO {@code event.getPlayer()}, ZERO PAPI on Netty!
 */
public final class WorthPacketOverlay extends PacketListenerAbstract implements AutoCloseable {

    private static final String[] CUSTOM_NBT_KEYS = {
            "craftengine:id", "nexo:id", "oraxen:id", "aetherchests:profile", "aetherchests:chest_profile"
    };

    private record OverlayTemplates(String worthLine, String badgeBuyOrder, String badgeContract) {}

    private static final OverlayTemplates EMPTY_TEMPLATES = new OverlayTemplates("", "", "");

    private final MarketService market;
    private final ConcurrentHashMap<UUID, Locale> activeViewerLocales = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Locale, OverlayTemplates> templatesByLocale = new ConcurrentHashMap<>();
    private volatile @Nullable ShopMessages messages;
    private volatile @Nullable PacketListenerCommon registeredHandle;
    private volatile boolean enabled;
    private volatile java.util.function.Consumer<UUID> recipeSent = _ -> {};
    public void recipeSent(java.util.function.Consumer<UUID> callback) { recipeSent = callback; }
    private volatile OverlayTemplates defaultTemplates = EMPTY_TEMPLATES;

    public WorthPacketOverlay(MarketService market, @Nullable ShopMessages messages, boolean enabled) {
        super(PacketListenerPriority.NORMAL);
        this.market = Objects.requireNonNull(market, "market");
        this.enabled = enabled;
        if (messages != null) refreshTemplates(messages);
    }

    public void refreshTemplates(ShopMessages messages) {
        this.messages = messages;
        this.defaultTemplates = loadTemplates(messages, null);
        this.templatesByLocale.clear();
        for (Locale loc : activeViewerLocales.values()) {
            templatesByLocale.computeIfAbsent(loc, l -> loadTemplates(messages, l));
        }
    }

    private static OverlayTemplates loadTemplates(ShopMessages messages, @Nullable Locale locale) {
        return new OverlayTemplates(
                messages.raw(locale, "overlay.worth-line", ""),
                messages.raw(locale, "overlay.badge-buyorder", ""),
                messages.raw(locale, "overlay.badge-contract", "")
        );
    }

    public void register() {
        if (registeredHandle != null) return;
        try {
            var api = PacketEvents.getAPI();
            if (api != null && api.isLoaded()) {
                registeredHandle = api.getEventManager().registerListener(this);
            }
        } catch (Throwable ignored) {
        }
    }

    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public void attachViewer(UUID playerUuid) { attachViewer(playerUuid, null); }
    public void attachViewer(UUID playerUuid, @Nullable Locale locale) {
        if (playerUuid == null) return;
        ShopMessages msg = this.messages;
        Locale eff = locale != null ? locale : (msg != null ? msg.bundle().defaultLocale() : Locale.ROOT);
        if (msg != null && eff != Locale.ROOT) {
            templatesByLocale.computeIfAbsent(eff, l -> loadTemplates(msg, l));
        }
        activeViewerLocales.put(playerUuid, eff);
    }
    public void detachViewer(UUID playerUuid) { if (playerUuid != null) activeViewerLocales.remove(playerUuid); }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        if (event.getPacketType() == PacketType.Play.Server.DECLARE_RECIPES) {
            var recipeUser = event.getUser();
            if (recipeUser != null) recipeSent.accept(recipeUser.getUUID());
            return;
        }
        if (!enabled || activeViewerLocales.isEmpty()) return;
        var user = event.getUser();
        if (user == null) return;
        UUID uuid = user.getUUID();
        if (uuid == null) return;
        Locale viewerLocale = activeViewerLocales.get(uuid);
        if (viewerLocale == null) return;
        OverlayTemplates tpl = templatesByLocale.getOrDefault(viewerLocale, defaultTemplates);
        if (tpl.worthLine().isEmpty()) return;

        var worth = market.worthIndex();
        Map<String, CachedWorthHint> matSnap = worth.materials();
        Map<String, CachedWorthHint> customSnap = worth.custom();
        if (matSnap.isEmpty() && customSnap.isEmpty()) return;

        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.SET_SLOT) {
            WrapperPlayServerSetSlot packet = new WrapperPlayServerSetSlot(event);
            int slot = packet.getSlot();
            if (slot >= 45 && slot < 54) return;
            ItemStack decorated = decorateIfSellable(packet.getItem(), matSnap, customSnap, tpl);
            if (decorated != null) {
                packet.setItem(decorated);
                event.markForReEncode(true);
            }
        } else if (type == PacketType.Play.Server.WINDOW_ITEMS) {
            WrapperPlayServerWindowItems packet = new WrapperPlayServerWindowItems(event);
            List<ItemStack> items = packet.getItems();
            boolean changed = false;
            for (int i = 0; i < items.size(); i++) {
                if (i >= 45 && i < 54) continue;
                ItemStack decorated = decorateIfSellable(items.get(i), matSnap, customSnap, tpl);
                if (decorated != null) {
                    items.set(i, decorated);
                    changed = true;
                }
            }
            if (changed) event.markForReEncode(true);
        }
    }

    private @Nullable ItemStack decorateIfSellable(
            @Nullable ItemStack item,
            Map<String, CachedWorthHint> matSnap,
            Map<String, CachedWorthHint> customSnap,
            OverlayTemplates tpl
    ) {
        if (item == null || item.isEmpty() || item.getAmount() <= 0) return null;
        CachedWorthHint hint = resolveHintPureNetty(item, matSnap, customSnap);
        if (hint == null || hint.unitSellMinor() <= 0L) return null;

        long stackTotal = ShopMath.multiplyClamped(hint.unitSellMinor(), item.getAmount());
        String unitStr = hint.currencySymbol() + MoneyMath128.formatMinor(hint.unitSellMinor(), hint.scale());
        String totalStr = hint.currencySymbol() + MoneyMath128.formatMinor(stackTotal, hint.scale());

        StringBuilder badge = new StringBuilder();
        if (hint.buyOrderPreferred()) badge.append(tpl.badgeBuyOrder());
        if (hint.hotContract()) badge.append(tpl.badgeContract());

        String raw = tpl.worthLine()
                .replace("{unit}", unitStr)
                .replace("{stack}", totalStr)
                .replace("{badges}", badge.toString());
        Component line = AetherText.render(raw);

        ItemStack copy = item.copy();
        List<Component> lines = new ArrayList<>();
        var existingOpt = copy.getComponent(ComponentTypes.LORE);
        if (existingOpt != null && existingOpt.isPresent()) {
            lines.addAll(existingOpt.get().getLines());
        }
        lines.add(line);
        copy.setComponent(ComponentTypes.LORE, new ItemLore(lines));
        return copy;
    }

    /** Pure protocol-level custom item & vanilla item lookup (100% Netty-safe, zero Bukkit access). */
    private static @Nullable CachedWorthHint resolveHintPureNetty(
            ItemStack item,
            Map<String, CachedWorthHint> matSnap,
            Map<String, CachedWorthHint> customSnap
    ) {
        if (!customSnap.isEmpty()) {
            // 0. Fast protocol-level custom item check via shared aether-item PacketCustomItemIdentifier
            String sharedCustomId = com.aether.item.PacketCustomItemIdentifier.identify(item);
            if (sharedCustomId != null) {
                String lowerShared = sharedCustomId.toLowerCase(Locale.ROOT);
                CachedWorthHint h = customSnap.get(lowerShared);
                if (h != null) return h;
                int colon = lowerShared.indexOf(':');
                if (colon > 0 && colon + 1 < lowerShared.length()) {
                    h = customSnap.get(lowerShared.substring(colon + 1));
                    if (h != null) return h;
                }
            }
            // 1. Inspect protocol CUSTOM_DATA (AetherChests / extra custom keys)
            var cdOpt = item.getComponent(ComponentTypes.CUSTOM_DATA);
            if (cdOpt != null && cdOpt.isPresent()) {
                NBTCompound nbt = cdOpt.get();
                CachedWorthHint found = matchCompound(nbt, customSnap);
                if (found != null) return found;
                NBTCompound pbv = nbt.getCompoundTagOrNull("PublicBukkitValues");
                if (pbv != null) {
                    found = matchCompound(pbv, customSnap);
                    if (found != null) return found;
                }
                NBTCompound ia = nbt.getCompoundTagOrNull("itemsadder");
                if (ia != null) {
                    String ns = ia.getStringTagValueOrNull("namespace");
                    String id = ia.getStringTagValueOrNull("id");
                    if (ns != null && id != null) {
                        CachedWorthHint h = customSnap.get((ns + ":" + id).toLowerCase(Locale.ROOT));
                        if (h != null) return h;
                        h = customSnap.get(("itemsadder:" + ns + ":" + id).toLowerCase(Locale.ROOT));
                        if (h != null) return h;
                    }
                }
            }
            // 2. Inspect MC 26.3 ITEM_MODEL fallback
            var modelOpt = item.getComponent(ComponentTypes.ITEM_MODEL);
            if (modelOpt != null && modelOpt.isPresent()) {
                CachedWorthHint h = customSnap.get(modelOpt.get().toString().toLowerCase(Locale.ROOT));
                if (h != null) return h;
            }
        }
        var itemType = item.getType();
        if (itemType == null || itemType.getName() == null) return null;
        return matSnap.get(itemType.getName().toString());
    }

    private static @Nullable CachedWorthHint matchCompound(NBTCompound compound, Map<String, CachedWorthHint> customSnap) {
        String chest = compound.getStringTagValueOrNull("aetherchests:chest_id");
        if (chest != null) {
            CachedWorthHint hint = customSnap.get("aetherchests:" + chest.toLowerCase(Locale.ROOT));
            if (hint != null) return hint;
        }
        for (String key : CUSTOM_NBT_KEYS) {
            String val = compound.getStringTagValueOrNull(key);
            if (val != null && !val.isBlank()) {
                String lower = val.trim().toLowerCase(Locale.ROOT);
                CachedWorthHint h = customSnap.get(lower);
                if (h != null) return h;
            }
        }
        return null;
    }

    @Override
    public void close() {
        activeViewerLocales.clear();
        templatesByLocale.clear();
        PacketListenerCommon handle = registeredHandle;
        registeredHandle = null;
        if (handle != null) {
            try {
                PacketEvents.getAPI().getEventManager().unregisterListener(handle);
            } catch (Throwable ignored) {
            }
        }
    }
}
