package com.aether.shop.plugin.ui;

import com.aether.economy.MoneyMath128;
import com.aether.config.paper.MessageBundle;
import com.aether.hook.DeferredPluginHook;
import com.aether.item.PacketCustomItemIdentifier;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.market.MarketService.CachedWorthHint;
import com.aether.shop.plugin.util.ShopMath;
import com.aether.text.AetherText;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.retrooper.packetevents.PacketEvents;
import com.github.retrooper.packetevents.event.PacketListenerAbstract;
import com.github.retrooper.packetevents.event.PacketListenerCommon;
import com.github.retrooper.packetevents.event.PacketListenerPriority;
import com.github.retrooper.packetevents.event.PacketSendEvent;
import com.github.retrooper.packetevents.protocol.component.ComponentTypes;
import com.github.retrooper.packetevents.protocol.component.builtin.item.ItemLore;
import com.github.retrooper.packetevents.protocol.item.ItemStack;
import com.github.retrooper.packetevents.protocol.item.type.ItemType;
import com.github.retrooper.packetevents.protocol.nbt.NBTCompound;
import com.github.retrooper.packetevents.protocol.packettype.PacketType;
import com.github.retrooper.packetevents.protocol.packettype.PacketTypeCommon;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerSetSlot;
import com.github.retrooper.packetevents.wrapper.play.server.WrapperPlayServerWindowItems;
import net.kyori.adventure.text.Component;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure Netty-thread client-side Worth Lore packet overlay active ONLY while a player has a Sell
 * Basket open. Supports BOTH vanilla items AND custom items (CraftEngine / AetherChests) directly
 * from protocol {@code CUSTOM_DATA} / {@code ITEM_MODEL} NBT!
 *
 * <p>Hard performance contract: ZERO Bukkit API, ZERO {@code event.getPlayer()}, ZERO PAPI on Netty!
 */
public final class WorthPacketOverlay extends PacketListenerAbstract implements AutoCloseable {

    private record OverlayTemplates(String worthLine, String badgeBuyOrder, String badgeContract) {}

    private record WorthLineKey(
            Locale locale,
            long unitSellMinor,
            int amount,
            int scale,
            String currencySymbol,
            byte badgeFlags,
            long templateVersion
    ) {}

    private static final class TemplatesSnapshot {
        final @Nullable MessageBundle messages;
        final OverlayTemplates defaultTemplates;
        final ConcurrentHashMap<Locale, OverlayTemplates> byLocale = new ConcurrentHashMap<>();
        final long version;

        TemplatesSnapshot(@Nullable MessageBundle messages, OverlayTemplates defaultTemplates, long version) {
            this.messages = messages;
            this.defaultTemplates = defaultTemplates != null ? defaultTemplates : EMPTY_TEMPLATES;
            this.version = version;
        }

        OverlayTemplates templatesFor(@Nullable Locale locale) {
            if (locale == null || Locale.ROOT.equals(locale)) {
                return defaultTemplates;
            }
            OverlayTemplates cached = byLocale.get(locale);
            if (cached != null) {
                return cached;
            }
            OverlayTemplates loaded = messages != null ? loadTemplates(messages, locale) : defaultTemplates;
            OverlayTemplates existing = byLocale.putIfAbsent(locale, loaded);
            return existing != null ? existing : loaded;
        }
    }

    private static final OverlayTemplates EMPTY_TEMPLATES = new OverlayTemplates("", "", "");
    private static final CachedWorthHint NO_MAT_HINT = new CachedWorthHint(0L, "", 0, false, false);

    private static final class MatHintCache {
        private final Map<String, CachedWorthHint> snapshot;
        private final ConcurrentHashMap<ItemType, CachedWorthHint> byType = new ConcurrentHashMap<>();

        MatHintCache(Map<String, CachedWorthHint> snapshot) {
            this.snapshot = snapshot;
        }

        @Nullable CachedWorthHint lookup(ItemType type) {
            CachedWorthHint cached = byType.get(type);
            if (cached != null) {
                return cached == NO_MAT_HINT ? null : cached;
            }
            var name = type.getName();
            CachedWorthHint resolved = name != null ? snapshot.get(name.toString()) : null;
            byType.put(type, resolved != null ? resolved : NO_MAT_HINT);
            return resolved;
        }
    }

    private final MarketService market;
    private final ConcurrentHashMap<UUID, Locale> activeViewerLocales = new ConcurrentHashMap<>();
    private final AtomicLong templateVersion = new AtomicLong();
    private final Cache<WorthLineKey, Component> lineCache = Caffeine.newBuilder()
            .maximumSize(4_096)
            .build();
    private volatile TemplatesSnapshot templatesSnapshot = new TemplatesSnapshot(null, EMPTY_TEMPLATES, 0L);
    private volatile @Nullable PacketListenerCommon registeredHandle;
    private volatile @Nullable AutoCloseable deferredHook;
    private volatile boolean enabled;
    private volatile java.util.function.Consumer<UUID> recipeSent = _ -> {};
    private volatile MatHintCache matHintCache = new MatHintCache(Map.of());

    public WorthPacketOverlay(MarketService market, @Nullable MessageBundle messages, boolean enabled) {
        super(PacketListenerPriority.NORMAL);
        this.market = Objects.requireNonNull(market, "market");
        this.enabled = enabled;
        if (messages != null) refreshTemplates(messages);
    }

    public void recipeSent(java.util.function.Consumer<UUID> callback) { recipeSent = callback; }

    public void refreshTemplates(MessageBundle messages) {
        Objects.requireNonNull(messages, "messages");
        long version = templateVersion.incrementAndGet();
        TemplatesSnapshot next = new TemplatesSnapshot(messages, loadTemplates(messages, null), version);
        for (Locale loc : java.util.Set.copyOf(activeViewerLocales.values())) {
            if (loc != null && !Locale.ROOT.equals(loc)) {
                next.byLocale.put(loc, loadTemplates(messages, loc));
            }
        }
        this.templatesSnapshot = next;
        lineCache.invalidateAll();
    }

    private static OverlayTemplates loadTemplates(MessageBundle messages, @Nullable Locale locale) {
        return new OverlayTemplates(
                messages.raw(locale, "overlay.worth-line", ""),
                messages.raw(locale, "overlay.badge-buyorder", ""),
                messages.raw(locale, "overlay.badge-contract", "")
        );
    }

    public void register(Plugin plugin) {
        if (deferredHook != null) return;
        deferredHook = DeferredPluginHook.whenEnabled(plugin, "packetevents", this::register, this::unregisterListener);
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

    private void unregisterListener() {
        PacketListenerCommon handle = registeredHandle;
        registeredHandle = null;
        if (handle != null) {
            try {
                var api = PacketEvents.getAPI();
                if (api != null) api.getEventManager().unregisterListener(handle);
            } catch (Throwable ignored) {
            }
        }
    }

    public void setEnabled(boolean enabled) { this.enabled = enabled; }
    public void attachViewer(UUID playerUuid) { attachViewer(playerUuid, null); }
    public void attachViewer(UUID playerUuid, @Nullable Locale locale) {
        if (playerUuid == null) return;
        TemplatesSnapshot snapshot = this.templatesSnapshot;
        Locale eff = locale != null ? locale : (snapshot.messages != null ? snapshot.messages.defaultLocale() : Locale.ROOT);
        snapshot.templatesFor(eff);
        activeViewerLocales.put(playerUuid, eff);
    }
    public void detachViewer(UUID playerUuid) { if (playerUuid != null) activeViewerLocales.remove(playerUuid); }

    @Override
    public void onPacketSend(PacketSendEvent event) {
        PacketTypeCommon type = event.getPacketType();
        if (type == PacketType.Play.Server.DECLARE_RECIPES) {
            var recipeUser = event.getUser();
            if (recipeUser != null) recipeSent.accept(recipeUser.getUUID());
            return;
        }
        if (type != PacketType.Play.Server.SET_SLOT && type != PacketType.Play.Server.WINDOW_ITEMS) {
            return;
        }
        if (!enabled || activeViewerLocales.isEmpty()) return;
        var user = event.getUser();
        if (user == null) return;
        UUID uuid = user.getUUID();
        if (uuid == null) return;
        Locale viewerLocale = activeViewerLocales.get(uuid);
        if (viewerLocale == null) return;
        TemplatesSnapshot snapshot = this.templatesSnapshot;
        OverlayTemplates tpl = snapshot.templatesFor(viewerLocale);
        if (tpl.worthLine().isEmpty()) return;
        long templateVersion = snapshot.version;

        var worth = market.worthIndex();
        Map<String, CachedWorthHint> matSnap = worth.materials();
        Map<String, CachedWorthHint> customSnap = worth.custom();
        if (matSnap.isEmpty() && customSnap.isEmpty()) return;
        MatHintCache matCache = matHintCache(matSnap);

        if (type == PacketType.Play.Server.SET_SLOT) {
            WrapperPlayServerSetSlot packet = new WrapperPlayServerSetSlot(event);
            int slot = packet.getSlot();
            if (packet.getWindowId() > 0 && slot >= 45 && slot < 54) return;
            if (decorateIfSellable(packet.getItem(), customSnap, matCache, tpl, viewerLocale, templateVersion)) {
                event.markForReEncode(true);
            }
        } else {
            WrapperPlayServerWindowItems packet = new WrapperPlayServerWindowItems(event);
            boolean containerWindow = packet.getWindowId() > 0;
            List<ItemStack> items = packet.getItems();
            boolean changed = false;
            for (int i = 0; i < items.size(); i++) {
                if (containerWindow && i >= 45 && i < 54) continue;
                if (decorateIfSellable(items.get(i), customSnap, matCache, tpl, viewerLocale, templateVersion)) {
                    changed = true;
                }
            }
            if (changed) event.markForReEncode(true);
        }
    }

    private MatHintCache matHintCache(Map<String, CachedWorthHint> matSnap) {
        MatHintCache cache = this.matHintCache;
        if (cache.snapshot == matSnap) return cache;
        MatHintCache next = new MatHintCache(matSnap);
        this.matHintCache = next;
        return next;
    }

    private boolean decorateIfSellable(
            @Nullable ItemStack item,
            Map<String, CachedWorthHint> customSnap,
            MatHintCache matCache,
            OverlayTemplates tpl,
            Locale viewerLocale,
            long templateVersion
    ) {
        if (item == null || item.isEmpty() || item.getAmount() <= 0) return false;
        CachedWorthHint hint = resolveHintPureNetty(item, customSnap, matCache);
        if (hint == null || hint.unitSellMinor() <= 0L) return false;

        int amount = item.getAmount();
        byte badgeFlags = (byte) ((hint.buyOrderPreferred() ? 1 : 0) | (hint.hotContract() ? 2 : 0));
        WorthLineKey key = new WorthLineKey(
                viewerLocale, hint.unitSellMinor(), amount, hint.scale(), hint.currencySymbol(), badgeFlags, templateVersion
        );
        Component line = lineCache.get(key, k -> {
            long stackTotal = ShopMath.multiplyClamped(k.unitSellMinor(), k.amount());
            String unitStr = k.currencySymbol() + MoneyMath128.formatMinor(k.unitSellMinor(), k.scale());
            String totalStr = k.currencySymbol() + MoneyMath128.formatMinor(stackTotal, k.scale());

            StringBuilder badge = new StringBuilder();
            if ((k.badgeFlags() & 1) != 0) badge.append(tpl.badgeBuyOrder());
            if ((k.badgeFlags() & 2) != 0) badge.append(tpl.badgeContract());

            String raw = tpl.worthLine()
                    .replace("{unit}", unitStr)
                    .replace("{stack}", totalStr)
                    .replace("{badges}", badge.toString());
            return AetherText.render(k.locale(), raw);
        });
        if (line == null) return false;

        // WINDOW_ITEMS / SET_SLOT stacks are freshly decoded per event, so decorate in place.
        List<Component> lines = new ArrayList<>();
        var existingOpt = item.getComponent(ComponentTypes.LORE);
        if (existingOpt != null && existingOpt.isPresent()) {
            lines.addAll(existingOpt.get().getLines());
        }
        lines.add(line);
        item.setComponent(ComponentTypes.LORE, new ItemLore(lines));
        return true;
    }

    /** Pure protocol-level custom item & vanilla item lookup (100% Netty-safe, zero Bukkit access). */
    private static @Nullable CachedWorthHint resolveHintPureNetty(
            ItemStack item,
            Map<String, CachedWorthHint> customSnap,
            MatHintCache matCache
    ) {
        if (!customSnap.isEmpty()) {
            var cdOpt = item.getComponent(ComponentTypes.CUSTOM_DATA);
            if (cdOpt != null && cdOpt.isPresent()) {
                NBTCompound nbt = cdOpt.get();
                PacketCustomItemIdentifier.IdentifiedCustomItem identified =
                        PacketCustomItemIdentifier.identifyCompound(nbt);
                if (identified != null) {
                    String canonical = identified.canonicalKey();
                    CachedWorthHint h = customSnap.get(canonical);
                    if (h != null) return h;
                    int colon = canonical.indexOf(':');
                    if (colon > 0 && colon + 1 < canonical.length()) {
                        h = customSnap.get(canonical.substring(colon + 1));
                        if (h != null) return h;
                    }
                }
            }
            // MC 26.3 ITEM_MODEL fallback
            var modelOpt = item.getComponent(ComponentTypes.ITEM_MODEL);
            if (modelOpt != null && modelOpt.isPresent()) {
                CachedWorthHint h = customSnap.get(modelOpt.get().toString().toLowerCase(Locale.ROOT));
                if (h != null) return h;
            }
        }
        var itemType = item.getType();
        if (itemType == null) return null;
        return matCache.lookup(itemType);
    }

    @Override
    public void close() {
        activeViewerLocales.clear();
        templatesSnapshot = new TemplatesSnapshot(null, EMPTY_TEMPLATES, templateVersion.incrementAndGet());
        lineCache.invalidateAll();
        AutoCloseable hook = deferredHook;
        deferredHook = null;
        if (hook != null) {
            try {
                hook.close();
            } catch (Exception ignored) {
            }
        }
        unregisterListener();
    }
}
