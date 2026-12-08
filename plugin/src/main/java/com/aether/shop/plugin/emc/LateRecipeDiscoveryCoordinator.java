package com.aether.shop.plugin.emc;

import com.aether.shop.engine.emc.RecipeGraphEngine;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.ServerLoadEvent;
import org.bukkit.plugin.Plugin;

import java.io.IOException;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 5-layer zero-blindspot late recipe discovery &amp; hot-swap coordinator:
 * <ol>
 *   <li>L0: {@link ServerLoadEvent};</li>
 *   <li>L1: Cold-start self-destructing backoff fingerprint probes ({@code [2s, 8s, 25s]}) + first-access lazy guard;</li>
 *   <li>L2: PacketEvents {@code DECLARE_RECIPES} passive protocol sentinel (ignores 3s join window, 10-tick debounce);</li>
 *   <li>L3: Configurable zero-hard-dep reflective soft event hooks ({@code reload-trigger-events});</li>
 *   <li>L4: Manual {@code /ashop emc rescan} &amp; atom add/remove triggers.</li>
 * </ol>
 */
public final class LateRecipeDiscoveryCoordinator implements Listener {
    private final Plugin plugin;
    private final MarketService market;
    private final Path overrides;
    private final AtomicBoolean queued = new AtomicBoolean();
    private final AtomicBoolean forcePending = new AtomicBoolean();
    private final Set<String> events = new HashSet<>();
    private final ConcurrentHashMap<UUID, Long> joins = new ConcurrentHashMap<>();
    private final AtomicBoolean lazy = new AtomicBoolean();
    private volatile long lastScan;
    private volatile ShopPluginConfig scannedConfig;
    private volatile long fingerprint;
    private volatile long generation;

    public LateRecipeDiscoveryCoordinator(Plugin plugin, MarketService market, Path dataDir) {
        this.plugin = plugin;
        this.market = market;
        this.overrides = dataDir.resolve("settings/emc_overrides.yml");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        market.recipeRescan(() -> request(true));
        market.recipeAccess(this::access);
        registerEvents();
    }

    @EventHandler
    public void onLoad(ServerLoadEvent event) {
        request(true);
        for (int seconds : market.config().emc().backoff()) {
            if (seconds > 0) {
                Bukkit.getGlobalRegionScheduler().runDelayed(plugin, _ -> request(false), seconds * 20L);
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        joins.put(event.getPlayer().getUniqueId(), System.currentTimeMillis());
        access();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) { joins.remove(event.getPlayer().getUniqueId()); }

    public void access() {
        if (System.currentTimeMillis() - lastScan > 5000L && lazy.compareAndSet(false, true)) {
            request(false);
        }
    }

    public void recipesSent(UUID player) {
        Long joined = player == null ? null : joins.get(player);
        if (joined != null && System.currentTimeMillis() - joined >= 3000L && market.config().emc().packetSentinel()) {
            request(false);
        }
    }

    public void request() {
        request(false);
    }

    public void request(boolean force) {
        if (!plugin.isEnabled() || !market.config().emc().enabled()) return;
        if (force) forcePending.set(true);
        if (!queued.compareAndSet(false, true)) return;
        Bukkit.getGlobalRegionScheduler().runDelayed(plugin, _ -> {
            queued.set(false);
            boolean forced = forcePending.getAndSet(false);
            scan(forced);
        }, 10L);
    }

    private void scan(boolean force) {
        var config = market.config();
        if (!config.emc().enabled()) return;
        registerEvents();
        var base = market.configuredCatalog();
        try {
            var settings = EmcOverridesStore.read(overrides);
            var found = BukkitRecipeScanner.scan(config.emc(), settings, plugin.getLogger());
            var cuts = new TreeSet<>(settings.getStringList("cut-edges"));
            if (!config.emc().strictRoot() && addCookingCuts(base, config, found, cuts, settings)) {
                // Apply updated cuts immediately in-memory AND persist asynchronously off main thread!
                List<String> updatedList = List.copyOf(cuts);
                settings.set("cut-edges", updatedList);
                found = BukkitRecipeScanner.scan(config.emc(), settings, plugin.getLogger());
                EmcOverridesStore.updateAsync(overrides, yaml -> {
                    var diskCuts = new TreeSet<>(yaml.getStringList("cut-edges"));
                    diskCuts.addAll(updatedList);
                    yaml.set("cut-edges", List.copyOf(diskCuts));
                }, null, plugin.getLogger());
            }
            lastScan = System.currentTimeMillis();
            long nextFingerprint = found.fingerprint() ^ RecipeGraphEngine.splitMix64(settings.saveToString().hashCode());
            if (!force && config == scannedConfig && market.emc() != null && nextFingerprint == fingerprint
                    && market.emc().fingerprint() == found.fingerprint()) {
                return;
            }
            scannedConfig = config;
            fingerprint = nextFingerprint;
            long ticket = ++generation;
            var captured = found;
            var capturedSettings = settings;
            Thread.startVirtualThread(() -> {
                try {
                    var next = market.buildEmc(base, captured, config, capturedSettings);
                    if (ticket == generation && plugin.isEnabled()) market.publishEmc(base, next);
                } catch (RuntimeException ex) {
                    plugin.getLogger().warning("EMC 构建失败 " + ex.getMessage());
                }
            });
        } catch (IOException | org.bukkit.configuration.InvalidConfigurationException | RuntimeException ex) {
            plugin.getLogger().warning("EMC 配方扫描失败 " + ex.getMessage());
        }
    }

    /**
     * Plan A auto-cut for YAML-configured atoms: expands each configured atom to its full SCC component
     * so listing e.g. {@code gold_ingot} also auto-cuts SCC sibling smelting edges ({@code gold_nugget_from_smelting}).
     */
    private boolean addCookingCuts(ShopDsl.ShopCatalog base, ShopPluginConfig config,
                                   BukkitRecipeScanner.Scan source, Set<String> cuts,
                                   org.bukkit.configuration.file.YamlConfiguration settings) {
        var configured = new HashSet<String>();
        base.shops().values().stream()
                .filter(shop -> !config.emc().exempt().contains(shop.shopId()) && !EmcCatalog.SHOP.equals(shop.shopId()))
                .flatMap(shop -> shop.products().values().stream())
                .filter(product -> product.liquidityPoolId() != null)
                .forEach(product -> configured.add(BukkitRecipeScanner.itemKey(product.displayItem())));
        if (configured.isEmpty()) return false;

        var topology = RecipeGraphEngine.analyze(source.recipes(), source.cutRecipes());
        var configuredComponents = new HashSet<String>();
        for (String atomKey : configured) {
            if (settings.contains(EmcOverridesStore.path("demoted-atoms", atomKey))) continue;
            configuredComponents.addAll(topology.components().getOrDefault(atomKey, Set.of(atomKey)));
        }

        boolean changed = false;
        for (var recipe : source.recipes()) {
            if (!recipe.cooking()) continue;
            if (!configuredComponents.contains(recipe.output())) continue;
            if (settings.contains(EmcOverridesStore.path("demoted-atoms", recipe.output()))) continue;
            boolean upstreamConfigured = recipe.inputs().stream()
                    .flatMap(input -> input.alternatives().stream())
                    .anyMatch(configured::contains);
            if (!upstreamConfigured && cuts.add(recipe.key())) {
                changed = true;
            }
        }
        return changed;
    }

    private void registerEvents() {
        for (String name : market.config().emc().events()) {
            if (events.contains(name)) continue;
            for (Plugin provider : Bukkit.getPluginManager().getPlugins()) {
                if (!provider.isEnabled()) continue;
                try {
                    var type = Class.forName(name, false, provider.getClass().getClassLoader()).asSubclass(Event.class);
                    Bukkit.getPluginManager().registerEvent(type, this, EventPriority.MONITOR, (_, _) -> request(false), plugin);
                    events.add(name);
                    break;
                } catch (ClassNotFoundException | LinkageError | RuntimeException ignored) {}
            }
        }
    }
}
