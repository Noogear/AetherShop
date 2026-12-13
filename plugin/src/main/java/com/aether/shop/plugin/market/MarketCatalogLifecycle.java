package com.aether.shop.plugin.market;

import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.emc.BukkitRecipeScanner;
import com.aether.shop.plugin.emc.EmcCatalog;
import com.aether.shop.plugin.emc.EmcOverridesStore;
import com.aether.shop.plugin.storage.ContractRowTable;
import com.aether.shop.plugin.storage.CustomVarRowTable;
import com.aether.shop.plugin.storage.MarketCandleRowTable;
import com.aether.shop.plugin.storage.MarketStateRowTable;
import com.aether.shop.plugin.storage.PlayerLimitRowTable;
import com.aether.shop.plugin.storage.RotationRowTable;
import com.aether.shop.plugin.storage.ShopTables;
import org.bukkit.configuration.file.YamlConfiguration;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * Handles catalog loading, database hydration, EMC publication/demotion migration, and write-behind pool flushing
 * for {@link MarketService}.
 */
final class MarketCatalogLifecycle {
    private static final long HOUR_MS = 3_600_000L;

    private final MarketService market;

    MarketCatalogLifecycle(MarketService market) {
        this.market = market;
    }

    EmcCatalog buildEmc(ShopDsl.ShopCatalog base, BukkitRecipeScanner.Scan scan,
                        ShopPluginConfig settings, YamlConfiguration overrides) {
        return EmcCatalog.build(base, scan, settings.emc(), overrides, market.actionRegistry(), market.logger());
    }

    void publishEmc(ShopDsl.ShopCatalog base, EmcCatalog next) {
        synchronized (market.catalogLifecycleLock()) {
            if (base != market.configuredCatalog()) return;
            applyDemotions(next);
            market.setPublishedEmc(next, next.catalog());
            market.bumpEpoch();
            market.rebuildWorthSnapshot();
            if (market.subscriptionBus() != null) market.subscriptionBus().publish("emc:catalog");
        }
    }

    private void applyDemotions(EmcCatalog next) {
        if (next.demotions().isEmpty()) return;
        long now = System.currentTimeMillis();
        Map<String, LiquidityPool> changed = new LinkedHashMap<>();
        Set<String> removed = new HashSet<>();
        Set<String> completedKeys = new HashSet<>();
        for (var entry : next.demotions().entrySet()) {
            var migration = entry.getValue();
            var from = market.poolsMap().get(migration.fromPool());
            var to = changed.getOrDefault(migration.toPool(), market.poolsMap().get(migration.toPool()));
            if (from == null || to == null) continue;
            double stock = to.effectiveStock(now) + (from.effectiveStock(now) - from.effectiveMedian()) * migration.units();
            if (!Double.isFinite(stock)) throw new IllegalStateException("Invalid EMC migration stock");
            if (to.spec().curve().requiresPositiveStockFloor()) {
                stock = Math.max(1.0, stock);
            }
            var replacement = new LiquidityPool(to.spec(), stock, to.emaActivePlayers(), to.volBuy24h(), to.volSell24h(), now);
            replacement.setPromoBuyDiscount(to.promoBuyDiscount());
            changed.put(to.id(), replacement);
            removed.add(from.id());
            completedKeys.add(entry.getKey());
        }
        if (removed.isEmpty()) return;
        try {
            market.db().raw().transaction(session -> {
                var repo = session.repo(MarketStateRowTable.INSTANCE);
                for (var pool : changed.values()) repo.upsert(MarketService.stateRow(pool));
                for (var id : removed) repo.deleteById(id);
                return null;
            });
        } catch (SQLException ex) {
            throw new IllegalStateException("EMC pool migration could not be saved", ex);
        }
        for (var id : removed) {
            market.poolsMap().remove(id);
            market.activePromotionsMap().remove(id);
            market.dirtyPools().remove(id);
        }
        changed.forEach((id, pool) -> {
            market.poolsMap().put(id, pool);
            market.dirtyPools().remove(id);
        });
        Path overridesFile = market.dataDir().resolve("settings/emc_overrides.yml");
        if (!completedKeys.isEmpty() && Files.isRegularFile(overridesFile)) {
            EmcOverridesStore.updateAsync(overridesFile, settings -> {
                for (String outKey : completedKeys) {
                    settings.set(EmcOverridesStore.path("demoted-atoms", outKey), null);
                }
            }, null, market.logger());
        }
    }

    void reloadCatalog(ShopPluginConfig nextConfig) {
        synchronized (market.catalogLifecycleLock()) {
            market.setConfig(Objects.requireNonNull(nextConfig, "nextConfig"));
            EconomyLedgerService ledger = market.ledger();
            CurrencyRegistry reg = ledger != null ? ledger.currencies() : defaultFallbackRegistry();
            ShopDsl.ShopCatalog loaded = ShopDsl.loadAll(
                    market.dataDir(), reg, nextConfig.channelPolicies(), nextConfig.defaultCurrency(),
                    market.actionRegistry(), market.logger()
            );
            market.setConfiguredCatalog(loaded, nextConfig.emc().enabled());

            long now = System.currentTimeMillis();
            var curEmc = market.emc();
            for (var e : loaded.pools().entrySet()) {
                String id = e.getKey();
                ShopDsl.PoolDef def = e.getValue();
                market.poolCurrencyKeys().put(id, def.currencyKey());
                if (curEmc != null && curEmc.demotions().values().stream().anyMatch(demotion -> demotion.fromPool().equals(id))) {
                    continue;
                }
                market.poolsMap().compute(id, (_, prev) -> {
                    if (prev == null) return new LiquidityPool(def.spec(), now);
                    var updated = new LiquidityPool(def.spec(), prev.effectiveStock(now), prev.emaActivePlayers(),
                            prev.volBuy24h(), prev.volSell24h(), now);
                    updated.setPromoBuyDiscount(prev.promoBuyDiscount());
                    return updated;
                });
            }
            market.bumpEpoch();
            market.rebuildWorthSnapshot();
        }
    }

    void hydrateFromDatabase() throws SQLException {
        long now = System.currentTimeMillis();
        market.db().raw().read(s -> {
            s.repo(MarketStateRowTable.INSTANCE).findAll(row -> {
                ShopDsl.PoolDef def = market.catalog().pools().get(row.poolId());
                if (def != null) {
                    market.poolsMap().put(row.poolId(), new LiquidityPool(
                            def.spec(), row.stockUnits(), row.emaActive24h(),
                            row.volBuy24h(), row.volSell24h(), row.lastUpdatedMs()
                    ));
                }
            });
            s.repo(PlayerLimitRowTable.INSTANCE).findAll(row -> {
                if (row.resetAtMs() > now || row.resetAtMs() == 0L) {
                    market.putHydratedLimit(row);
                }
            });
            s.repo(CustomVarRowTable.INSTANCE).findAll(row -> {
                if (row.resetAtMs() > now || row.resetAtMs() == 0L) {
                    market.putHydratedVar(row);
                }
            });
            s.repo(ContractRowTable.INSTANCE).findAll(row -> {
                if (row.expiresAtMs() > now) {
                    market.activeContractsMap().put(row.contractId(), new MarketService.ActiveContract(
                            row.contractId(), row.poolId(), row.itemKey(), row.bonusPpm(),
                            row.quotaTotal(), row.quotaFilled(), row.playerQuota(),
                            row.extraCurrency(), row.extraPerUnit(), row.expiresAtMs()
                    ));
                }
            });
            s.repo(RotationRowTable.INSTANCE).findAll(row -> {
                if (row.nextResetMs() > now) {
                    List<String> selected = row.payloadJson().isBlank()
                            ? List.of()
                            : List.of(row.payloadJson().split(","));
                    market.activeRotationsMap().put(row.rotationId(),
                            new MarketService.ActiveRotation(row.rotationId(), row.nextResetMs(), selected));
                }
            });
            long minHour = (now / HOUR_MS) - 24L;
            s.repo(MarketCandleRowTable.INSTANCE).findAll(row -> {
                if (row.bucketHour() >= minHour) {
                    var hist = market.candleHistory().computeIfAbsent(row.poolId(), _ -> new ConcurrentSkipListMap<>());
                    hist.put(row.bucketHour(), row);
                    ShopTables.MarketCandleRow prev = market.activeCandles().get(row.poolId());
                    if (prev == null || row.bucketHour() >= prev.bucketHour()) {
                        market.activeCandles().put(row.poolId(), row);
                    }
                }
            });
            return null;
        });
    }

    void flushDirtyState() {
        synchronized (market.catalogLifecycleLock()) {
            var pending = market.dirtyPools().drainAll();
            if (pending.isEmpty()) return;
            try {
                market.db().marketState.upsertBatch(pending.values());
            } catch (SQLException ex) {
                market.dirtyPools().restoreMissing(pending);
                if (market.logger() != null) market.logger().warning("Failed flushing market state: " + ex.getMessage());
            }
        }
    }

    static CurrencyRegistry defaultFallbackRegistry() {
        return new CurrencyRegistry(List.of(new CurrencySpec(
                new CurrencyId(0, "coins"), "Coins", "⛁", 2, 0L, Long.MAX_VALUE, true, true, 0, true, null
        )));
    }
}
