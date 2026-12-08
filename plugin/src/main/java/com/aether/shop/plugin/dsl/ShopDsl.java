package com.aether.shop.plugin.dsl;

import com.aether.action.Action;
import com.aether.action.ConditionExpr;
import com.aether.action.ReactionPlan;
import com.aether.action.ReactionSpec;
import com.aether.economy.MoneyMath128;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.TxChannel;
import com.aether.item.ItemSignature;
import com.aether.math.FormulaSpec;
import com.aether.shop.engine.pricing.ChannelPolicy;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.PricingCurve;
import com.aether.shop.engine.pricing.ProgressiveSellSchedule;
import com.aether.shop.engine.pricing.RotationWindow;
import com.aether.shop.plugin.hook.EcosystemBridges;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ThreadLocalRandom;
import java.util.logging.Logger;

/**
 * UltimateShop-grade compiled shop configuration DSL:
 * <ul>
 *   <li>Symmetric {@link TradeEntry} ({@link CurrencyEntry}, {@link ItemEntry}, {@link ActionEntry});</li>
 *   <li>Compound {@link EntryGroup} supporting {@code ALL}, {@code ANY}, and {@code WEIGHTED_RANDOM};</li>
 *   <li>Immutable deep-copied templates ({@code use: templates/xxx}) with {@link ProgressiveSellSchedule};</li>
 *   <li>Compiled {@link FormulaSpec}, {@link ConditionExpr}, {@link Action}, and readable conditional {@link LoreHint}s;</li>
 *   <li>Embedded {@link RotationSpec} pools (Cron / Duration) and O(1) {@link ItemSignature} reverse catalog index.</li>
 * </ul>
 */
public final class ShopDsl {
    public static final String[] COST_FORMULA_VARS = {
            "pool_buy", "pool_sell", "base", "stock", "median",
            "player_buy_times", "player_sell_times", "server_buy_times", "server_sell_times",
            "online", "oneblock_phase_order", "oneblock_quota_mult", "qty"
    };

    public enum MatchMode { ALL, ANY, WEIGHTED_RANDOM }

    public sealed interface TradeEntry permits CurrencyEntry, ItemEntry, ActionEntry {
        double weight();
    }

    public record CurrencyEntry(
            String currencyKey,
            String rawAmountExpr,
            boolean usesPoolBuyQuote,
            boolean usesPoolSellQuote,
            @Nullable FormulaSpec compiledAmount,
            @Nullable ProgressiveSellSchedule progressiveSchedule,
            double weight
    ) implements TradeEntry {}

    public record ItemEntry(
            @Nullable String provider,
            @Nullable String providerId,
            Material material,
            @Nullable String displayName,
            int amount,
            ItemSignature.MatchPolicy matchPolicy,
            double weight,
            @Nullable ItemStack prototype,
            @Nullable ItemSignature precomputedSignature
    ) implements TradeEntry {
        public ItemEntry(@Nullable String provider, @Nullable String providerId, Material material,
                         @Nullable String displayName, int amount, ItemSignature.MatchPolicy matchPolicy, double weight) {
            this(provider, providerId, material, displayName, amount, matchPolicy, weight, null, null);
        }

        public ItemEntry(@Nullable String provider, @Nullable String providerId, Material material,
                         @Nullable String displayName, int amount, ItemSignature.MatchPolicy matchPolicy, double weight,
                         @Nullable ItemStack prototype) {
            this(provider, providerId, material, displayName, amount, matchPolicy, weight, prototype, null);
        }

        public ItemStack createStack() {
            ItemStack s = prototype == null ? EcosystemBridges.createProviderItem(provider, providerId, material, displayName)
                    : prototype.clone();
            if (s == null) s = new ItemStack(material != null ? material : Material.STONE);
            s.setAmount(Math.max(1, Math.min(s.getMaxStackSize(), amount)));
            return s;
        }

        public ItemSignature signature() {
            if (precomputedSignature != null) return precomputedSignature;
            if (prototype != null && matchPolicy == ItemSignature.MatchPolicy.EXACT) return ItemSignature.of(prototype, matchPolicy);
            if (provider == null || provider.isBlank()) {
                return ItemSignature.forMaterial(material);
            }
            return ItemSignature.forCustomId(com.aether.item.CustomItemRegistry.normalizeId(provider + ":" + providerId));
        }
    }

    public record ActionEntry(ReactionPlan actions, double weight) implements TradeEntry {}

    public record EntryGroup(MatchMode mode, List<TradeEntry> entries) {
        public static final EntryGroup EMPTY = new EntryGroup(MatchMode.ALL, List.of());

        public EntryGroup {
            mode = mode == null ? MatchMode.ALL : mode;
            entries = entries == null ? List.of() : List.copyOf(entries);
        }

        public boolean isEmpty() { return entries.isEmpty(); }

        public @Nullable TradeEntry pickWeightedRandom() {
            if (entries.isEmpty()) return null;
            double total = 0.0;
            for (TradeEntry e : entries) total += Math.max(0.01, e.weight());
            double roll = ThreadLocalRandom.current().nextDouble(total);
            double acc = 0.0;
            for (TradeEntry e : entries) {
                acc += Math.max(0.01, e.weight());
                if (roll <= acc) return e;
            }
            return entries.getLast();
        }
    }

    public record LoreHint(String rawCondition, @Nullable ConditionExpr compiledCondition, String lineMiniMessage) {}

    public record LimitBucket(long maxBuy, long maxSell, @Nullable String resetSpec) {
        public static final LimitBucket UNLIMITED = new LimitBucket(-1L, -1L, null);
    }

    public record LimitSpec(LimitBucket server, LimitBucket player) {
        public static final LimitSpec UNLIMITED = new LimitSpec(LimitBucket.UNLIMITED, LimitBucket.UNLIMITED);
    }

    public record RotationEntry(String productId, double weight) {}

    public record RotationSpec(
            String shopId,
            String rotationId,
            RotationWindow schedule,
            List<Integer> slots,
            int pickCount,
            List<RotationEntry> entries
    ) {}

    public record ProductSpec(
            String shopId,
            String productId,
            int slot,
            ItemEntry displayItem,
            @Nullable String liquidityPoolId,
            boolean canBuy,
            boolean canSell,
            boolean giveItem,
            EntryGroup buyCosts,
            EntryGroup sellRewards,
            List<String> buyConditionRaw,
            List<String> sellConditionRaw,
            List<ConditionExpr> buyConditions,
            List<ConditionExpr> sellConditions,
            List<String> onBuyRaw,
            List<String> onSellRaw,
            ReactionPlan onBuyActions,
            ReactionPlan onSellActions,
            Map<String, ReactionPlan> failActions,
            List<LoreHint> loreHints,
            LimitSpec limits,
            @Nullable ProgressiveSellSchedule sellSchedule
    ) {
        public String qualifiedId() { return shopId + ":" + productId; }
    }

    public record ShopSpec(
            String shopId,
            String titleMiniMessage,
            @Nullable Path sourceFile,
            int rows,
            Material iconMaterial,
            @Nullable String permission,
            int sortOrder,
            List<String> description,
            @Nullable String customMenuId,
            Map<String, RotationSpec> rotations,
            Map<String, ProductSpec> products
    ) {}

    public record ContractCandidateSpec(
            String poolId,
            ItemEntry item,
            double bonusMultiplier,
            long serverQuota,
            long playerQuota,
            @Nullable String extraCurrency,
            double extraPerUnit,
            FormulaSpec weightFormula
    ) {}

    public record ContractsSpec(
            RotationWindow schedule,
            int activeCount,
            List<ContractCandidateSpec> candidates
    ) {}

    public record TemplateSpec(
            String id,
            String currencyKey,
            @Nullable ProgressiveSellSchedule progressiveSchedule,
            List<LoreHint> loreHints
    ) {}

    public record PoolDef(LiquidityPool.Spec spec, String currencyKey) {}

    public record ShopCatalog(
            Map<String, PoolDef> pools,
            Map<String, TemplateSpec> templates,
            Map<String, ShopSpec> shops,
            @Nullable ContractsSpec contracts,
            Map<ItemSignature, List<ProductSpec>> byItemSignature,
            Map<Material, List<ProductSpec>> byPlainMaterial,
            List<String> diagnostics
    ) {
        public @Nullable ProductSpec findProduct(String shopId, String productId) {
            ShopSpec s = shops.get(shopId);
            return s == null ? null : s.products().get(productId);
        }

        /** O(1) lookup for /sell, Sell Basket, and Click-to-Search. */
        public List<ProductSpec> findMatching(ItemStack stack) {
            if (stack == null || stack.getType().isAir()) return List.of();
            if (stack.getType() == Material.POTION || stack.getType() == Material.SPLASH_POTION
                    || stack.getType() == Material.LINGERING_POTION) {
                var brewing = byItemSignature.get(ItemSignature.of(stack, ItemSignature.MatchPolicy.EXACT));
                if (brewing != null) return brewing;
            }
            ItemSignature exact = ItemSignature.of(stack, ItemSignature.MatchPolicy.CUSTOM_ID);
            List<ProductSpec> found = byItemSignature.get(exact);
            if (found != null && !found.isEmpty()) return found;
            if (exact.canonicalKey().startsWith("c:")) return List.of();
            List<ProductSpec> plain = byPlainMaterial.get(stack.getType());
            return plain != null ? plain : List.of();
        }
    }

    private ShopDsl() {}

    public static ShopCatalog loadAll(
            Path dataDir,
            CurrencyRegistry currencies,
            Map<TxChannel, ChannelPolicy> globalChannelPolicies,
            String defaultCurrencyKey,
            @Nullable Logger logger
    ) {
        return loadAll(dataDir, currencies, globalChannelPolicies, defaultCurrencyKey, Action.Registry.core(), logger);
    }

    public static ShopCatalog loadAll(
            Path dataDir,
            CurrencyRegistry currencies,
            Map<TxChannel, ChannelPolicy> globalChannelPolicies,
            String defaultCurrencyKey,
            @Nullable Action.Registry actionRegistry,
            @Nullable Logger logger
    ) {
        Action.Registry actions = actionRegistry != null ? actionRegistry : Action.Registry.core();
        List<String> diagnostics = new ArrayList<>();
        Map<String, PoolDef> pools = loadPools(dataDir.resolve("settings/liquidity_pools.yml"), globalChannelPolicies, defaultCurrencyKey, diagnostics);
        Map<String, TemplateSpec> templates = loadTemplates(dataDir.resolve("templates"), currencies, defaultCurrencyKey, actions, diagnostics);
        Map<String, ShopSpec> shops = loadShops(dataDir.resolve("shops"), pools, templates, globalChannelPolicies, defaultCurrencyKey, actions, diagnostics);
        ContractsSpec contracts = loadContracts(dataDir.resolve("settings/contracts.yml"), diagnostics);

        if (logger != null) {
            for (String d : diagnostics) {
                logger.warning("[AetherShop DSL] " + d);
            }
        }
        return replaceShops(new ShopCatalog(pools, templates, shops, contracts, Map.of(), Map.of(), diagnostics), shops);
    }

    public static ShopCatalog replaceShops(ShopCatalog base, Map<String, ShopSpec> shops) {
        Map<ItemSignature, List<ProductSpec>> bySig = new HashMap<>();
        Map<Material, List<ProductSpec>> byMat = new HashMap<>();
        for (ShopSpec shop : shops.values()) {
            for (ProductSpec prod : shop.products().values()) {
                // Virtual command/privilege products (give-item: false) never index against physical inventory stacks
                if (!prod.giveItem()) continue;
                ItemSignature sig = prod.displayItem().signature();
                bySig.computeIfAbsent(sig, _ -> new ArrayList<>()).add(prod);
                if (prod.displayItem().provider() == null && prod.displayItem().prototype() == null && prod.displayItem().material() != null) {
                    byMat.computeIfAbsent(prod.displayItem().material(), _ -> new ArrayList<>()).add(prod);
                }
            }
        }
        bySig.replaceAll((_, products) -> List.copyOf(products));
        byMat.replaceAll((_, products) -> List.copyOf(products));
        return new ShopCatalog(Map.copyOf(base.pools()), Map.copyOf(base.templates()),
                Collections.unmodifiableMap(new LinkedHashMap<>(shops)), base.contracts(),
                Map.copyOf(bySig), Map.copyOf(byMat), List.copyOf(base.diagnostics()));
    }

    private static Map<String, PoolDef> loadPools(Path file, Map<TxChannel, ChannelPolicy> globalChannels,
                                                  String defaultCurrency, List<String> diags) {
        Map<String, PoolDef> out = new LinkedHashMap<>();
        if (!Files.isRegularFile(file)) return out;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
        ConfigurationSection poolsSec = yml.getConfigurationSection("pools");
        if (poolsSec == null) return out;

        for (String poolId : poolsSec.getKeys(false)) {
            ConfigurationSection s = poolsSec.getConfigurationSection(poolId);
            if (s == null) continue;
            try {
                out.put(poolId, parsePoolSection(poolId, s, globalChannels, defaultCurrency));
            } catch (Exception ex) {
                diags.add("Failed to load pool '" + poolId + "': " + ex.getMessage());
            }
        }
        return out;
    }

    /** Parses a full liquidity pool definition (used for both shared pools and per-product inline curves). */
    public static PoolDef parsePoolSection(
            String poolId,
            ConfigurationSection s,
            Map<TxChannel, ChannelPolicy> globalChannels,
            String defaultCurrency
    ) {
        String currencyKey = s.getString("currency", defaultCurrency);
        String curveName = s.getString("curve", "EXPONENTIAL_AMM").trim().toUpperCase(Locale.ROOT);
        double baseVal = s.getDouble("base-value", 10.0);
        double minVal = s.getDouble("min-value", Math.max(0.01, baseVal * 0.2));
        double maxVal = s.getDouble("max-value", Math.max(minVal, baseVal * 5.0));
        double median = Math.max(1.0, s.getDouble("median", 2000.0));
        double k = Math.max(0.0, s.getDouble("elasticity-k", 0.85));
        double spread = Math.clamp(s.getDouble("spread-rate", 0.22), 0.0, 0.95);

        PricingCurve curve = buildCurve(poolId, curveName, s, baseVal, minVal, maxVal, k, spread);

        double surplusSec = RotationWindow.parseDurationMs(s.getString("mean-reversion.surplus-half-life", "12h")) / 1000.0;
        double deficitSec = RotationWindow.parseDurationMs(s.getString("mean-reversion.deficit-half-life", "2h")) / 1000.0;

        LiquidityPool.AdaptivePlayersConfig adaptive = LiquidityPool.AdaptivePlayersConfig.DEFAULT;
        ConfigurationSection ap = s.getConfigurationSection("adaptive-players");
        if (ap != null) {
            adaptive = new LiquidityPool.AdaptivePlayersConfig(
                    ap.getBoolean("enabled", true),
                    Math.max(1.0, ap.getDouble("ref-players", 30.0)),
                    ap.getDouble("exponent", 0.75),
                    Math.max(0.05, ap.getDouble("min-mult", 0.3)),
                    Math.max(0.5, ap.getDouble("max-mult", 4.0))
            );
        }

        // Per-pool channel-policies override merged cleanly on top of global channel matrix
        Map<TxChannel, ChannelPolicy> effectiveChannels = globalChannels;
        ConfigurationSection cpSec = s.getConfigurationSection("channel-policies");
        if (cpSec != null && !cpSec.getKeys(false).isEmpty()) {
            Map<TxChannel, ChannelPolicy> merged = new java.util.EnumMap<>(TxChannel.class);
            if (globalChannels != null) merged.putAll(globalChannels);
            for (String key : cpSec.getKeys(false)) {
                try {
                    TxChannel ch = TxChannel.valueOf(key.trim().toUpperCase(Locale.ROOT));
                    ConfigurationSection sub = cpSec.getConfigurationSection(key);
                    if (sub != null) {
                        double tax = Math.clamp(sub.getDouble("extra-tax", 0.0), 0.0, 0.95);
                        double impact = Math.max(0.0, sub.getDouble("stock-impact", 1.0));
                        merged.put(ch, new ChannelPolicy(tax, impact));
                    }
                } catch (IllegalArgumentException ignored) {
                }
            }
            effectiveChannels = Map.copyOf(merged);
        }

        return new PoolDef(new LiquidityPool.Spec(
                poolId, curve, median, spread, surplusSec, deficitSec, adaptive, effectiveChannels
        ), currencyKey);
    }

    private static PricingCurve buildCurve(
            String poolId, String curveName, ConfigurationSection s,
            double baseVal, double minVal, double maxVal, double k, double spread
    ) {
        return switch (curveName) {
            case "LOGISTIC_SIGMOID", "SIGMOID" -> new PricingCurve.LogisticSigmoid(minVal, maxVal, Math.max(0.01, k));
            case "HYPERBOLIC" -> new PricingCurve.Hyperbolic(baseVal, minVal, maxVal);
            case "FORMULA" -> new PricingCurve.FormulaCurve(
                    s.getString("formula", "base"), baseVal, minVal, maxVal, s.getString("max-sell-formula", null));
            case "FLAT" -> new PricingCurve.Flat(baseVal, s.getDouble("sell-value", baseVal * (1.0 - spread)));
            case "FLOAT_WINDOW" -> new PricingCurve.FloatWindow(
                    minVal, maxVal, RotationWindow.parse(s.getString("window-schedule", "4h")), poolId.hashCode());
            case "PLAYER_SCALED" -> {
                String delName = s.getString("delegate-curve", "EXPONENTIAL_AMM").trim().toUpperCase(Locale.ROOT);
                if ("PLAYER_SCALED".equals(delName)) delName = "EXPONENTIAL_AMM";
                PricingCurve delegate = buildCurve(poolId, delName, s, baseVal, minVal, maxVal, k, spread);
                double ref = Math.max(1.0, s.getDouble("player-scale.ref-players", s.getDouble("ref-players", 30.0)));
                double exp = s.getDouble("player-scale.exponent", s.getDouble("exponent", 0.5));
                double minM = Math.max(0.05, s.getDouble("player-scale.min-mult", s.getDouble("min-mult", 0.5)));
                double maxM = Math.max(minM, s.getDouble("player-scale.max-mult", s.getDouble("max-mult", 3.0)));
                boolean scalePrice = s.getBoolean("player-scale.scale-price", s.getBoolean("scale-price", true));
                yield new PricingCurve.PlayerScaled(delegate, ref, exp, minM, maxM, scalePrice);
            }
            default -> new PricingCurve.ExponentialAmm(baseVal, minVal, maxVal, k);
        };
    }

    private static Map<String, TemplateSpec> loadTemplates(Path dir, CurrencyRegistry currencies,
                                                           String defaultCurrency, Action.Registry actions,
                                                           List<String> diags) {
        Map<String, TemplateSpec> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        try (var stream = Files.list(dir)) {
            for (Path p : stream.filter(f -> f.toString().endsWith(".yml")).sorted().toList()) {
                String id = p.getFileName().toString().replaceFirst("\\.yml$", "");
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(p.toFile());
                String currencyKey = yml.getString("currency", defaultCurrency);
                CurrencySpec primary = currencies.find(currencyKey).orElse(null);
                int primaryScale = primary != null ? primary.scale() : 2;

                ProgressiveSellSchedule schedule = null;
                ConfigurationSection pb = yml.getConfigurationSection("progressive-brackets");
                if (pb != null) {
                    String tracker = pb.getString("tracker-var", "daily_sell_income");
                    RotationWindow reset = RotationWindow.parse(pb.getString("reset-schedule", "cron:0 0 0 * * ?"));
                    List<ProgressiveSellSchedule.Bracket> brackets = new ArrayList<>();
                    long pFactor = MoneyMath128.pow10(primaryScale);
                    for (Map<?, ?> raw : pb.getMapList("brackets")) {
                        String uptoStr = raw.get("upto") != null ? String.valueOf(raw.get("upto")).trim() : "INF";
                        long uptoMinor = uptoStr.equalsIgnoreCase("INF") || uptoStr.equalsIgnoreCase("INFINITY")
                                ? Long.MAX_VALUE
                                : Math.max(1L, Math.round(Double.parseDouble(uptoStr) * pFactor));
                        double mainRate = raw.get("main-rate") instanceof Number n ? n.doubleValue() : 1.0;
                        String overKey = raw.get("overflow-currency") != null ? String.valueOf(raw.get("overflow-currency")) : null;
                        double overRate = raw.get("overflow-rate") instanceof Number n ? n.doubleValue() : 0.0;
                        CurrencySpec overSpec = overKey != null ? currencies.find(overKey).orElse(null) : null;
                        CurrencyId overId = overSpec != null ? overSpec.id() : null;
                        int overScale = overSpec != null ? overSpec.scale() : 0;
                        brackets.add(new ProgressiveSellSchedule.Bracket(uptoMinor, mainRate, overId, overScale, overRate));
                    }
                    if (!brackets.isEmpty()) {
                        schedule = new ProgressiveSellSchedule(tracker, primaryScale, brackets, reset);
                    }
                }
                List<LoreHint> hints = parseLoreHints(yml.getMapList("lore-hints"), actions, diags, "templates/" + id);
                out.put("templates/" + id, new TemplateSpec("templates/" + id, currencyKey, schedule, hints));
                out.put(id, new TemplateSpec("templates/" + id, currencyKey, schedule, hints));
            }
        } catch (IOException ex) {
            diags.add("Failed scanning templates directory: " + ex.getMessage());
        }
        return out;
    }

    private static Map<String, ShopSpec> loadShops(Path dir, Map<String, PoolDef> pools,
                                                   Map<String, TemplateSpec> templates,
                                                   Map<TxChannel, ChannelPolicy> globalChannels,
                                                   String defaultCurrency, Action.Registry actions,
                                                   List<String> diags) {
        Map<String, ShopSpec> out = new LinkedHashMap<>();
        if (!Files.isDirectory(dir)) return out;
        try (var stream = Files.list(dir)) {
            List<ShopSpec> parsed = new ArrayList<>();
            for (Path p : stream.filter(f -> f.toString().endsWith(".yml")).sorted().toList()) {
                ShopSpec spec = loadSingleShop(p, pools, templates, globalChannels, defaultCurrency, actions, diags);
                if (spec != null) parsed.add(spec);
            }
            parsed.sort(java.util.Comparator.comparingInt(ShopSpec::sortOrder).thenComparing(ShopSpec::shopId));
            for (ShopSpec s : parsed) out.put(s.shopId(), s);
        } catch (IOException ex) {
            diags.add("Failed scanning shops directory: " + ex.getMessage());
        }
        return out;
    }

    public static @Nullable ShopSpec loadSingleShop(Path file, Map<String, PoolDef> pools,
                                                    Map<String, TemplateSpec> templates,
                                                    Map<TxChannel, ChannelPolicy> globalChannels,
                                                    String defaultCurrency, List<String> diags) {
        return loadSingleShop(file, pools, templates, globalChannels, defaultCurrency, Action.Registry.core(), diags);
    }

    public static @Nullable ShopSpec loadSingleShop(Path file, Map<String, PoolDef> pools,
                                                    Map<String, TemplateSpec> templates,
                                                    Map<TxChannel, ChannelPolicy> globalChannels,
                                                    String defaultCurrency, Action.Registry actions,
                                                    List<String> diags) {
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
        String shopId = yml.getString("shop-id", file.getFileName().toString().replaceFirst("\\.yml$", ""));
        String title = yml.getString("title", "<aqua>" + shopId);
        int rows = Math.clamp(yml.getInt("rows", 6), 2, 6);
        String iconStr = yml.getString("icon", null);
        Material iconMat = iconStr != null ? Material.matchMaterial(iconStr.trim().toUpperCase(Locale.ROOT)) : null;
        String permission = yml.getString("permission", null);
        if (permission != null && permission.isBlank()) permission = null;
        int sortOrder = yml.getInt("sort-order", 100);
        List<String> description = yml.getStringList("description");
        String customMenuId = yml.getString("menu-id", null);
        if (customMenuId != null && customMenuId.isBlank()) customMenuId = null;

        Map<String, RotationSpec> rotations = new LinkedHashMap<>();
        ConfigurationSection rotSec = yml.getConfigurationSection("rotations");
        if (rotSec != null) {
            for (String rotId : rotSec.getKeys(false)) {
                ConfigurationSection rs = rotSec.getConfigurationSection(rotId);
                if (rs == null) continue;
                try {
                    RotationWindow win = RotationWindow.parse(rs.getString("schedule", "12h"));
                    List<Integer> slots = rs.getIntegerList("slots");
                    int pickCount = Math.max(1, rs.getInt("pick-count", Math.max(1, slots.size())));
                    List<RotationEntry> entries = new ArrayList<>();
                    for (Map<?, ?> raw : rs.getMapList("entries")) {
                        String pid = raw.get("product") != null ? String.valueOf(raw.get("product")) : "";
                        double w = raw.get("weight") instanceof Number n ? n.doubleValue() : 10.0;
                        if (!pid.isBlank()) entries.add(new RotationEntry(pid, Math.max(0.01, w)));
                    }
                    rotations.put(rotId, new RotationSpec(shopId, rotId, win, List.copyOf(slots), pickCount, List.copyOf(entries)));
                } catch (Exception ex) {
                    diags.add(shopId + ".rotations." + rotId + ": " + ex.getMessage());
                }
            }
        }

        Map<String, ProductSpec> products = new LinkedHashMap<>();
        ConfigurationSection prodsSec = yml.getConfigurationSection("products");
        int autoSlot = 10;
        if (prodsSec != null) {
            for (String prodId : prodsSec.getKeys(false)) {
                ConfigurationSection ps = prodsSec.getConfigurationSection(prodId);
                if (ps == null) continue;
                try {
                    int slot = ps.contains("slot") ? ps.getInt("slot") : autoSlot++;
                    ItemEntry displayItem = parseItemEntry(ps.getConfigurationSection("item"), 1, 1.0, diags, shopId + "." + prodId);
                    String poolId = ps.getString("liquidity-pool", null);
                    // Per-product inline exclusive value curve! Synthesizes a private dynamic LiquidityPool automatically.
                    ConfigurationSection inlinePricing = ps.getConfigurationSection("pricing");
                    if (poolId == null && inlinePricing != null) {
                        poolId = "inline:" + shopId + ":" + prodId;
                        pools.put(poolId, parsePoolSection(poolId, inlinePricing, globalChannels, defaultCurrency));
                    } else if (poolId != null && !pools.containsKey(poolId)) {
                        diags.add(shopId + "." + prodId + " references unknown liquidity-pool '" + poolId + "'");
                    }
                    String path = shopId + "." + prodId;
                    List<LoreHint> mergedHints = new ArrayList<>(parseLoreHints(ps.getMapList("lore-hints"), actions, diags, path));
                    ProgressiveSellSchedule[] resolvedSchedule = new ProgressiveSellSchedule[1];
                    EntryGroup buyCosts = parseEntryGroup(ps.get("buy-costs"), templates, defaultCurrency,
                            true, mergedHints, resolvedSchedule, actions, diags, path + ".buy-costs");
                    EntryGroup sellRewards = parseEntryGroup(ps.get("sell-rewards"), templates, defaultCurrency,
                            false, mergedHints, resolvedSchedule, actions, diags, path + ".sell-rewards");

                    List<ReactionSpec> onBuySpecs = parseReactionSpecs(ps.get("on-buy"), diags, path + ".on-buy");
                    List<ReactionSpec> onSellSpecs = parseReactionSpecs(ps.get("on-sell"), diags, path + ".on-sell");
                    ReactionPlan onBuy = compileReactionPlan(onBuySpecs, actions, diags, path + ".on-buy");
                    ReactionPlan onSell = compileReactionPlan(onSellSpecs, actions, diags, path + ".on-sell");

                    boolean giveItem = ps.getBoolean("give-item", true);
                    boolean canBuy = ps.contains("can-buy") ? ps.getBoolean("can-buy") : (!buyCosts.isEmpty() || !onBuy.isEmpty());
                    boolean canSell = ps.contains("can-sell") ? ps.getBoolean("can-sell") : (giveItem && !sellRewards.isEmpty());
                    if (!giveItem && canSell) {
                        diags.add(path + ": virtual product (give-item: false) cannot enable can-sell; forced to false");
                        canSell = false;
                    }

                    List<String> buyCondRaw = ps.getStringList("conditions.buy");
                    List<String> sellCondRaw = ps.getStringList("conditions.sell");
                    List<ConditionExpr> buyConds = compileConditions(buyCondRaw, actions, diags, path + ".conditions.buy");
                    List<ConditionExpr> sellConds = compileConditions(sellCondRaw, actions, diags, path + ".conditions.sell");

                    List<String> onBuyRaw = extractRawLines(onBuySpecs);
                    List<String> onSellRaw = extractRawLines(onSellSpecs);

                    Map<String, ReactionPlan> failActions = new LinkedHashMap<>();
                    ConfigurationSection failSec = ps.getConfigurationSection("fail-actions");
                    if (failSec != null) {
                        for (String code : failSec.getKeys(false)) {
                            List<ReactionSpec> failSpecs = parseReactionSpecs(failSec.get(code), diags, path + ".fail-actions." + code);
                            ReactionPlan plan = compileReactionPlan(failSpecs, actions, diags, path + ".fail-actions." + code);
                            if (!plan.isEmpty()) {
                                failActions.put(code.trim().toUpperCase(Locale.ROOT), plan);
                            }
                        }
                    }

                    LimitSpec limits = parseLimits(ps.getConfigurationSection("limits"));
                    products.put(prodId, new ProductSpec(
                            shopId, prodId, slot, displayItem, poolId,
                            canBuy, canSell, giveItem, buyCosts, sellRewards,
                            List.copyOf(buyCondRaw), List.copyOf(sellCondRaw),
                            buyConds, sellConds, onBuyRaw, onSellRaw,
                            onBuy, onSell,
                            Collections.unmodifiableMap(failActions), List.copyOf(mergedHints),
                            limits, resolvedSchedule[0]
                    ));
                } catch (Exception ex) {
                    diags.add(shopId + "." + prodId + ": " + ex.getMessage());
                }
            }
        }
        Material resolvedIcon = (iconMat != null && iconMat != Material.AIR && iconMat != Material.CAVE_AIR && iconMat != Material.VOID_AIR)
                ? iconMat : (rotations.isEmpty() ? Material.DIAMOND_PICKAXE : Material.ENDER_EYE);
        return new ShopSpec(
                shopId, title, file, rows, resolvedIcon, permission, sortOrder,
                List.copyOf(description), customMenuId,
                Collections.unmodifiableMap(rotations), Collections.unmodifiableMap(products)
        );
    }

    private static @Nullable ContractsSpec loadContracts(Path file, List<String> diags) {
        if (!Files.isRegularFile(file)) return null;
        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
        ConfigurationSection cs = yml.getConfigurationSection("contracts");
        if (cs == null) return null;
        RotationWindow schedule = RotationWindow.parse(cs.getString("rotation-schedule", "cron:0 0 0/4 * * ?"));
        int activeCount = Math.max(1, cs.getInt("active-count", 2));
        List<ContractCandidateSpec> list = new ArrayList<>();
        for (Map<?, ?> raw : cs.getMapList("candidates")) {
            try {
                String pool = String.valueOf(raw.get("pool"));
                ItemEntry item = parseItemMap(raw.get("item") instanceof Map<?, ?> m ? m : Map.of(), 1, 1.0);
                double bonus = raw.get("bonus-multiplier") instanceof Number n ? n.doubleValue() : 1.30;
                long sQuota = raw.get("server-quota") instanceof Number n ? n.longValue() : 5000L;
                long pQuota = raw.get("player-quota") instanceof Number n ? n.longValue() : 512L;
                String extraCurr = null;
                double extraPer = 0.0;
                if (raw.get("extra-reward") instanceof Map<?, ?> er) {
                    extraCurr = er.get("currency") != null ? String.valueOf(er.get("currency")) : null;
                    extraPer = er.get("per-unit") instanceof Number n ? n.doubleValue() : 0.0;
                }
                String wf = raw.get("weight-formula") != null ? String.valueOf(raw.get("weight-formula")) : "10";
                FormulaSpec compiledWf = FormulaSpec.compile(wf, "median", "stock");
                list.add(new ContractCandidateSpec(pool, item, bonus, sQuota, pQuota, extraCurr, extraPer, compiledWf));
            } catch (Exception ex) {
                diags.add("settings/contracts.yml candidate error: " + ex.getMessage());
            }
        }
        return new ContractsSpec(schedule, activeCount, List.copyOf(list));
    }

    private static EntryGroup parseEntryGroup(
            @Nullable Object rawNode,
            Map<String, TemplateSpec> templates,
            String defaultCurrency,
            boolean isBuySide,
            List<LoreHint> hintSink,
            ProgressiveSellSchedule[] scheduleOut,
            Action.Registry actions,
            List<String> diags,
            String path
    ) {
        if (rawNode == null) return EntryGroup.EMPTY;
        MatchMode mode = MatchMode.ALL;
        List<?> rawList;
        if (rawNode instanceof ConfigurationSection sec) {
            try {
                mode = MatchMode.valueOf(sec.getString("mode", "ALL").trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                mode = MatchMode.ALL;
            }
            rawList = sec.getList("entries", List.of());
        } else if (rawNode instanceof Map<?, ?> map) {
            Object m = map.get("mode");
            if (m != null) {
                try {
                    mode = MatchMode.valueOf(String.valueOf(m).trim().toUpperCase(Locale.ROOT));
                } catch (IllegalArgumentException ignored) {}
            }
            rawList = map.get("entries") instanceof List<?> l ? l : List.of();
        } else if (rawNode instanceof List<?> list) {
            rawList = list;
        } else {
            return EntryGroup.EMPTY;
        }

        List<TradeEntry> entries = new ArrayList<>();
        for (Object item : rawList) {
            if (!(item instanceof Map<?, ?> map)) continue;
            double weight = map.get("weight") instanceof Number n ? n.doubleValue() : 1.0;

            // Template reference (immutable deep copy!)
            if (map.containsKey("use")) {
                String ref = String.valueOf(map.get("use")).trim();
                TemplateSpec tpl = templates.get(ref);
                if (tpl == null) {
                    diags.add(path + ": unknown template '" + ref + "'");
                    continue;
                }
                if (tpl.progressiveSchedule() != null && scheduleOut[0] == null) {
                    scheduleOut[0] = tpl.progressiveSchedule();
                }
                hintSink.addAll(tpl.loreHints());
                entries.add(new CurrencyEntry(
                        tpl.currencyKey(),
                        isBuySide ? "{pool.buy_quote}" : "{pool.sell_quote}",
                        isBuySide, !isBuySide, null, tpl.progressiveSchedule(), weight
                ));
                continue;
            }

            if (map.containsKey("currency")) {
                String curr = String.valueOf(map.get("currency")).trim();
                String amt = map.get("amount") != null ? String.valueOf(map.get("amount")).trim() : (isBuySide ? "{pool.buy_quote}" : "{pool.sell_quote}");
                boolean pBuy = amt.contains("{pool.buy_quote}");
                boolean pSell = amt.contains("{pool.sell_quote}");
                FormulaSpec compiled = null;
                if (!pBuy && !pSell) {
                    String normalized = amt.replace("{server.buy_times}", "server_buy_times")
                            .replace("{server.sell_times}", "server_sell_times")
                            .replace("{player.buy_times}", "player_buy_times")
                            .replace("{player.sell_times}", "player_sell_times");
                    try {
                        compiled = FormulaSpec.compile(normalized, COST_FORMULA_VARS);
                    } catch (Exception ex) {
                        diags.add(path + ": invalid formula '" + amt + "': " + ex.getMessage());
                    }
                }
                entries.add(new CurrencyEntry(curr.isBlank() ? defaultCurrency : curr, amt, pBuy, pSell, compiled, null, weight));
                continue;
            }

            if (map.containsKey("item")) {
                int amt = map.get("amount") instanceof Number n ? Math.max(1, n.intValue()) : 1;
                if (map.get("item") instanceof Map<?, ?> im) {
                    entries.add(parseItemMap(im, amt, weight));
                }
                continue;
            }

            if (map.containsKey("actions")) {
                List<ReactionSpec> specs = parseReactionSpecs(map.get("actions"), diags, path + ".actions");
                ReactionPlan plan = compileReactionPlan(specs, actions, diags, path + ".actions");
                if (!plan.isEmpty()) {
                    entries.add(new ActionEntry(plan, weight));
                }
            }
        }
        return new EntryGroup(mode, entries);
    }

    private static ItemEntry parseItemEntry(@Nullable ConfigurationSection sec, int amount, double weight, List<String> diags, String path) {
        if (sec == null) {
            diags.add(path + ": missing item section");
            return new ItemEntry(null, null, Material.STONE, null, amount, ItemSignature.MatchPolicy.CUSTOM_ID, weight);
        }
        Map<String, Object> map = new HashMap<>();
        for (String k : sec.getKeys(false)) map.put(k, sec.get(k));
        return parseItemMap(map, amount, weight);
    }

    private static ItemEntry parseItemMap(Map<?, ?> map, int amount, double weight) {
        String provider = map.get("provider") != null ? String.valueOf(map.get("provider")).trim() : null;
        String id = map.get("id") != null ? String.valueOf(map.get("id")).trim() : null;
        String matStr = map.get("material") != null ? String.valueOf(map.get("material"))
                : (map.get("fallback-material") != null ? String.valueOf(map.get("fallback-material")) : "STONE");
        Material mat = Material.matchMaterial(matStr.trim().toUpperCase(Locale.ROOT));
        if (mat == null || mat == Material.AIR || mat == Material.CAVE_AIR || mat == Material.VOID_AIR) {
            mat = Material.STONE;
        }
        String displayName = map.get("display-name") != null ? String.valueOf(map.get("display-name")) : null;
        ItemSignature.MatchPolicy policy = ItemSignature.MatchPolicy.CUSTOM_ID;
        if (map.get("match-policy") != null) {
            try {
                policy = ItemSignature.MatchPolicy.valueOf(String.valueOf(map.get("match-policy")).trim().toUpperCase(Locale.ROOT));
            } catch (IllegalArgumentException ignored) {}
        }
        return new ItemEntry(provider, id, mat, displayName, Math.max(1, amount), policy, weight);
    }

    private static List<LoreHint> parseLoreHints(List<Map<?, ?>> rawList, Action.Registry actions, List<String> diags, String path) {
        List<LoreHint> out = new ArrayList<>();
        for (Map<?, ?> raw : rawList) {
            String when = raw.get("when") != null ? String.valueOf(raw.get("when")).trim() : "";
            String line = raw.get("line") != null ? String.valueOf(raw.get("line")) : "";
            if (line.isBlank()) continue;
            ConditionExpr compiled = null;
            if (!when.isBlank()) {
                try {
                    compiled = actions.compileCondition(when);
                } catch (Exception ex) {
                    diags.add(path + ".lore-hints invalid when '" + when + "': " + ex.getMessage());
                }
            }
            out.add(new LoreHint(when, compiled, line));
        }
        return out;
    }

    private static List<ConditionExpr> compileConditions(List<String> lines, Action.Registry actions, List<String> diags, String path) {
        List<ConditionExpr> out = new ArrayList<>(lines.size());
        for (String line : lines) {
            if (line == null || line.isBlank()) continue;
            try {
                out.add(actions.compileCondition(line));
            } catch (Exception ex) {
                diags.add(path + " invalid condition '" + line + "': " + ex.getMessage());
            }
        }
        return List.copyOf(out);
    }

    private static List<ReactionSpec> parseReactionSpecs(@Nullable Object raw, List<String> diags, String path) {
        if (raw == null) return List.of();
        try {
            return ReactionSpec.parseObject(raw);
        } catch (Exception ex) {
            diags.add(path + " invalid reaction spec: " + ex.getMessage());
            return List.of();
        }
    }

    private static ReactionPlan compileReactionPlan(List<ReactionSpec> specs, Action.Registry actions, List<String> diags, String path) {
        if (specs.isEmpty()) return ReactionPlan.EMPTY;
        try {
            return actions.compilePlan(specs);
        } catch (Exception ex) {
            diags.add(path + " invalid reaction plan: " + ex.getMessage());
            return ReactionPlan.EMPTY;
        }
    }

    private static List<String> extractRawLines(List<ReactionSpec> specs) {
        if (specs.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(specs.size());
        for (ReactionSpec spec : specs) {
            if (spec instanceof ReactionSpec.ActionLine line && !line.raw().isEmpty()) {
                out.add(line.raw());
            }
        }
        return List.copyOf(out);
    }

    private static LimitSpec parseLimits(@Nullable ConfigurationSection sec) {
        if (sec == null) return LimitSpec.UNLIMITED;
        LimitBucket server = parseLimitBucket(sec.getConfigurationSection("server"));
        LimitBucket player = parseLimitBucket(sec.getConfigurationSection("player"));
        return new LimitSpec(server, player);
    }

    private static LimitBucket parseLimitBucket(@Nullable ConfigurationSection sec) {
        if (sec == null) return LimitBucket.UNLIMITED;
        long buy = sec.contains("buy") ? sec.getLong("buy", -1L) : -1L;
        long sell = sec.contains("sell") ? sec.getLong("sell", -1L) : -1L;
        String reset = sec.getString("reset", null);
        return new LimitBucket(buy, sell, reset);
    }
}
