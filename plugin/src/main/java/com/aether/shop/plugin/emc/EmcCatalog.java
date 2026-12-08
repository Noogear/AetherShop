package com.aether.shop.plugin.emc;

import com.aether.action.Action;
import com.aether.action.ConditionExpr;
import com.aether.action.ReactionPlan;
import com.aether.shop.engine.emc.AtomEligibilityValidator;
import com.aether.shop.engine.emc.MissingAtomAdvisor;
import com.aether.shop.engine.emc.RecipeGraphEngine;
import com.aether.shop.engine.emc.RecipeGraphEngine.Atom;
import com.aether.shop.engine.emc.RecipeGraphEngine.Plan;
import com.aether.shop.engine.emc.RecipeGraphEngine.Recipe;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.plugin.dsl.ShopDsl;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.*;
import java.util.logging.Logger;

/**
 * Immutable compiled EMC derived catalog published atomically into {@code MarketService}.
 */
public record EmcCatalog(
        ShopDsl.ShopCatalog catalog,
        RecipeGraphEngine.Snapshot graph,
        Map<String, List<Plan>> products,
        Map<String, String> categories,
        Map<String, ShopDsl.ItemEntry> items,
        long fingerprint,
        int recipeCount,
        long buildNanos,
        List<MissingAtomAdvisor.Advice> advice,
        List<Recipe> cutRecipes,
        Map<String, Demotion> demotions
) {
    public record Demotion(String fromPool, String toPool, double units) {}
    public static final String SHOP = "emc";

    public static EmcCatalog build(ShopDsl.ShopCatalog base, BukkitRecipeScanner.Scan scan,
                                   EmcConfig config, YamlConfiguration overrides, Logger logger) {
        return build(base, scan, config, overrides, Action.Registry.core(), logger);
    }

    public static EmcCatalog build(ShopDsl.ShopCatalog base, BukkitRecipeScanner.Scan scan,
                                   EmcConfig config, YamlConfiguration overrides,
                                   Action.Registry actionRegistry, Logger logger) {
        Action.Registry actions = actionRegistry != null ? actionRegistry : Action.Registry.core();
        long start = System.nanoTime();
        if (!config.enabled()) {
            var empty = RecipeGraphEngine.build(List.of(), Map.of(), 1, 1);
            return new EmcCatalog(base, empty, Map.of(), Map.of(), Map.of(), 0L, 0, 0L, List.of(), List.of(), Map.of());
        }

        var metadata = RecipeGraphEngine.analyze(scan.recipes(), scan.cutRecipes());
        Map<String, Atom> atoms = new HashMap<>();
        Map<String, String> demoted = new TreeMap<>();
        Map<String, String> demotedPools = new HashMap<>();
        var demotionSettings = overrides.getConfigurationSection("demoted-atoms");
        if (demotionSettings != null) {
            for (String key : demotionSettings.getKeys(false)) {
                if (demotionSettings.isString(key)) {
                    demoted.put(key, demotionSettings.getString(key));
                } else if (demotionSettings.isConfigurationSection(key)) {
                    var sub = demotionSettings.getConfigurationSection(key);
                    if (sub != null) {
                        String upstream = sub.getString("upstream");
                        if (upstream != null && !upstream.isBlank()) demoted.put(key, upstream);
                        String fromPool = sub.getString("from-pool");
                        if (fromPool != null && !fromPool.isBlank()) demotedPools.put(key, fromPool);
                    }
                }
            }
        }

        Map<String, ShopDsl.ProductSpec> byPool = new HashMap<>();
        Map<String, String> poolPermissions = new HashMap<>();
        Map<String, ShopDsl.ShopSpec> shops = new LinkedHashMap<>();
        Map<String, ShopDsl.ItemEntry> items = new HashMap<>(scan.items());

        for (var shop : base.shops().values()) {
            if (SHOP.equals(shop.shopId())) continue;
            if (config.exempt().contains(shop.shopId())) {
                shops.put(shop.shopId(), shop);
                continue;
            }
            Map<String, ShopDsl.ProductSpec> accepted = new LinkedHashMap<>();
            for (var product : shop.products().values()) {
                // Virtual command/privilege products (give-item: false) stay in their shop and do not enter the EMC crafting graph
                if (!product.giveItem()) {
                    accepted.put(product.productId(), product);
                    continue;
                }
                String key = BukkitRecipeScanner.itemKey(product.displayItem());
                String pool = product.liquidityPoolId();
                if (demoted.containsKey(key) && pool != null) {
                    demotedPools.put(key, pool);
                    continue;
                }
                var eligibility = AtomEligibilityValidator.validate(key, metadata, Map.of(), atoms.keySet(), true);
                if (pool == null || !base.pools().containsKey(pool) || byPool.containsKey(pool)
                        || eligibility.status() == AtomEligibilityValidator.Status.REJECTED_DERIVED) {
                    if (logger != null) logger.warning("EMC 跳过无效原子 " + product.qualifiedId() + " (" + key + ")");
                    continue;
                }
                accepted.put(product.productId(), product);
                byPool.put(pool, product);
                if (shop.permission() != null && !shop.permission().isBlank()) poolPermissions.put(pool, shop.permission());
                items.putIfAbsent(key, product.displayItem());
                atoms.put(key, new Atom(key, pool, product.canBuy(), product.canSell()));
            }
            shops.put(shop.shopId(), new ShopDsl.ShopSpec(shop.shopId(), shop.titleMiniMessage(), shop.sourceFile(),
                    shop.rows(), shop.iconMaterial(), shop.permission(), shop.sortOrder(), shop.description(),
                    shop.customMenuId(), shop.rotations(), Collections.unmodifiableMap(accepted)));
        }

        var graph = RecipeGraphEngine.build(metadata, atoms, config.depth(), config.plans());
        Map<String, Demotion> transfers = new LinkedHashMap<>();
        demoted.forEach((output, input) -> {
            String from = demotedPools.get(output);
            Atom to = atoms.get(input);
            if (from == null || to == null || from.equals(to.pool())) return;
            var cookingEdge = graph.incoming().getOrDefault(output, List.of()).stream()
                    .filter(recipe -> recipe.cooking() && recipe.inputs().size() == 1
                            && recipe.inputs().getFirst().alternatives().contains(input))
                    .findFirst()
                    .or(() -> metadata.allCookingByInput().getOrDefault(input, List.of()).stream()
                            .filter(recipe -> output.equals(recipe.output()) && recipe.inputs().size() == 1)
                            .findFirst());
            cookingEdge.ifPresent(recipe -> transfers.put(output,
                    new Demotion(from, to.pool(), (double) recipe.inputs().getFirst().count() / recipe.count())));
        });

        // Precompute per-pool buy & sell condition sets for exact DNF/CNF inheritance
        Map<String, Set<String>> poolBuyConds = new HashMap<>();
        Map<String, Set<String>> poolSellConds = new HashMap<>();
        byPool.forEach((poolId, prod) -> {
            Set<String> b = new LinkedHashSet<>(prod.buyConditionRaw());
            String perm = poolPermissions.get(poolId);
            if (perm != null && !perm.isBlank()) b.add("permission:" + perm);
            poolBuyConds.put(poolId, b);
            poolSellConds.put(poolId, new LinkedHashSet<>(prod.sellConditionRaw()));
        });

        var produced = new HashMap<String, List<Plan>>();
        var categories = new HashMap<String, String>();
        Map<String, ShopDsl.ProductSpec> derived = new LinkedHashMap<>();
        var recipes = new HashMap<String, Recipe>();
        scan.recipes().forEach(recipe -> recipes.put(recipe.key(), recipe));

        var keys = graph.plans().keySet().stream()
                .filter(k -> !atoms.containsKey(k))
                .sorted(Comparator.comparing((String k) -> safeGroup(graph, recipes, k))
                        .thenComparingInt(k -> graph.plans().get(k).stream().mapToInt(Plan::depth).min().orElse(0))
                        .thenComparing(Comparator.naturalOrder()))
                .toList();

        for (String key : keys) {
            var item = items.get(key);
            if (item == null) continue;
            var plans = graph.plans().get(key);
            var currency = new HashSet<String>();
            ProgressiveSellSchedule inheritedSchedule = null;
            for (Plan plan : plans) {
                for (String pool : plan.pools()) {
                    var def = base.pools().get(pool);
                    if (def != null) currency.add(def.currencyKey());
                    var srcProd = byPool.get(pool);
                    if (inheritedSchedule == null && srcProd != null && srcProd.sellSchedule() != null) {
                        inheritedSchedule = srcProd.sellSchedule();
                    }
                }
            }
            // Mixed-currency alternatives require explicit exchange rate; keep single deterministic multi-currency plans
            if (currency.size() > 1 && (plans.size() != 1 || !plans.getFirst().choices().isEmpty()
                    || !plans.getFirst().returns().isEmpty() || plans.getFirst().energy() != 0.0)) {
                continue;
            }
            boolean buy = overrides.getBoolean(EmcOverridesStore.path("derived-overrides", key, "can-buy"), true)
                    && plans.stream().anyMatch(Plan::buy);
            boolean sell = overrides.getBoolean(EmcOverridesStore.path("derived-overrides", key, "can-sell"), true)
                    && !graph.sellBlocked().contains(key)
                    && plans.stream().allMatch(Plan::sell);
            if (!buy && !sell) continue;

            // Exact Boolean DNF/CNF condition inheritance (mandatory inputs AND, alternative branches OR!)
            List<String> buyRaw = List.copyOf(graph.inheritConditions(key, true, pool -> poolBuyConds.getOrDefault(pool, Set.of())));
            List<String> sellRaw = List.copyOf(graph.inheritConditions(key, false, pool -> poolSellConds.getOrDefault(pool, Set.of())));
            List<ConditionExpr> buyCompiled = buyRaw.stream()
                    .map(actions::compileCondition)
                    .toList();
            List<ConditionExpr> sellCompiled = sellRaw.stream()
                    .map(actions::compileCondition)
                    .toList();

            var product = new ShopDsl.ProductSpec(
                    SHOP, key, -1, item, null, buy, sell, true,
                    ShopDsl.EntryGroup.EMPTY, ShopDsl.EntryGroup.EMPTY,
                    buyRaw, sellRaw, buyCompiled, sellCompiled,
                    List.of(), List.of(), ReactionPlan.EMPTY, ReactionPlan.EMPTY, Map.of(), List.of(),
                    ShopDsl.LimitSpec.UNLIMITED, inheritedSchedule
            );
            derived.put(key, product);
            produced.put(key, plans);
            Recipe rep = representative(graph, recipes, key);
            categories.put(key, rep != null && !rep.category().isBlank() ? rep.category() : "decor");
        }

        for (var atom : atoms.keySet()) categories.put(atom, "atoms");
        shops.put(SHOP, new ShopDsl.ShopSpec(
                SHOP,
                "<gradient:#38bdf8:#c084fc><bold>动态合成总目录</bold></gradient>",
                null, 6, Material.CRAFTING_TABLE,
                null, Integer.MIN_VALUE,
                List.of("<gray>自动推算全服原版与自定义合成产物", "<dark_gray>· 买卖实时双向联动底层原材料池"),
                "emc_catalog", Map.of(), Collections.unmodifiableMap(derived)
        ));

        var advice = MissingAtomAdvisor.rank(graph, config.depth(), !config.strictRoot());
        return new EmcCatalog(
                ShopDsl.replaceShops(base, shops), graph, Map.copyOf(produced),
                Map.copyOf(categories), Map.copyOf(items), scan.fingerprint(),
                scan.recipes().size(), System.nanoTime() - start, advice,
                scan.cutRecipes(), Collections.unmodifiableMap(transfers)
        );
    }

    private static Recipe representative(RecipeGraphEngine.Snapshot graph, Map<String, Recipe> recipes, String key) {
        List<Plan> list = graph.plans().get(key);
        if (list == null || list.isEmpty()) return null;
        return recipes.get(list.getFirst().source());
    }

    private static String safeGroup(RecipeGraphEngine.Snapshot graph, Map<String, Recipe> recipes, String key) {
        Recipe r = representative(graph, recipes, key);
        return r == null || r.group() == null ? "" : r.group();
    }
}
