package com.aether.shop.plugin.emc;

import com.aether.item.CustomItemRegistry;
import com.aether.item.ItemSignature;
import com.aether.runtime.PaperMaterials;
import com.aether.shop.engine.emc.RecipeGraphEngine;
import com.aether.shop.engine.emc.RecipeGraphEngine.DamageWear;
import com.aether.shop.engine.emc.RecipeGraphEngine.Input;
import com.aether.config.yaml.YamlDocument;
import com.aether.shop.plugin.dsl.ShopDsl;
import org.bukkit.Bukkit;
import org.bukkit.Keyed;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.inventory.*;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Logger;

/**
 * Paper 26.3 main-thread safe recipe scanner with:
 * <ul>
 *   <li>Per-entry {@code try/catch (Throwable)} crash isolation (protecting against broken 26.3 NMS recipes);</li>
 *   <li>Full {@link RecipeChoice} support ({@code ItemTypeChoice}, {@code MaterialChoice}, {@code ExactChoice},
 *       safe skip of opaque {@code PredicateChoice}, reflective unwrap of Craftorithm {@code CustomRecipeChoice});</li>
 *   <li>3-layer remainder anti-exploit defense (vanilla {@code ItemType.getCraftingRemainingItem()},
 *       Craftorithm/CraftEngine adapters + {@code recipe-remainders} overrides, and Layer-3 zero-trust
 *       durable-tool guard with startup owner warnings);</li>
 *   <li>5-level vanilla datapack categorization ({@code emc_overrides} -> Datapack Tags -> Custom mode ->
 *       {@code CraftingBookCategory}/{@code CookingBookCategory} -> {@code ItemType.getCreativeCategory()});</li>
 *   <li>Full content-based 64-bit recipe fingerprinting and pluggable {@link ExternalRecipeProvider} SPI.</li>
 * </ul>
 */
@SuppressWarnings({"UnstableApiUsage", "removal"})
public final class BukkitRecipeScanner {

    /** Optional SPI for custom workstation recipe plugins that do not register into Bukkit's RecipeManager. */
    @FunctionalInterface
    public interface ExternalRecipeProvider {
        List<RecipeGraphEngine.Recipe> provide(EmcConfig config, YamlDocument overrides,
                                               Map<String, ShopDsl.ItemEntry> discoveredItems);
    }

    public record Scan(List<RecipeGraphEngine.Recipe> recipes, Map<String, ShopDsl.ItemEntry> items,
                       long fingerprint, List<RecipeGraphEngine.Recipe> cutRecipes) {}

    private record Option(String item, Material material, @Nullable ItemStack prototype) {
        ItemStack sample() { return prototype == null ? new ItemStack(material) : prototype.asOne(); }
    }

    private static final List<ExternalRecipeProvider> EXTERNAL_PROVIDERS = new CopyOnWriteArrayList<>();

    private BukkitRecipeScanner() {}

    public static void registerExternalProvider(ExternalRecipeProvider provider) {
        if (provider != null && !EXTERNAL_PROVIDERS.contains(provider)) EXTERNAL_PROVIDERS.add(provider);
    }

    public static void clearExternalProviders() {
        EXTERNAL_PROVIDERS.clear();
    }

    public static Scan scan(EmcConfig config, YamlDocument overrides, Logger logger) {
        List<RecipeGraphEngine.Recipe> recipes = new ArrayList<>();
        List<RecipeGraphEngine.Recipe> cutRecipes = new ArrayList<>();
        Map<String, ShopDsl.ItemEntry> items = new HashMap<>();
        Map<String, String> categories = categories(config);
        var vanillaRemainders = new EnumMap<Material, Optional<String>>(Material.class);
        var craftorithm = CraftorithmRemainders.connect(logger);
        List<String> layer3BlockedKeys = new ArrayList<>();
        long fingerprint = 0L;
        var iterator = Bukkit.recipeIterator();
        var cuts = Set.copyOf(overrides.getStringList("cut-edges"));
        int failures = 0;

        while (iterator.hasNext()) {
            try {
                var recipe = normalize(iterator.next(), config, overrides, categories, items,
                        craftorithm, vanillaRemainders, layer3BlockedKeys);
                if (recipe == null) continue;
                boolean isCut = cuts.contains(recipe.key());
                if (isCut) cutRecipes.add(recipe);
                else recipes.add(recipe);
                long fp = recipe.contentFingerprint();
                fingerprint ^= RecipeGraphEngine.splitMix64(isCut ? ~fp : fp);
            } catch (VirtualMachineError fatal) {
                throw fatal;
            } catch (Throwable ex) {
                if (logger != null) logger.fine("EMC 跳过无法读取的配方 " + ex);
                if (++failures >= 64) {
                    if (logger != null) logger.warning("EMC 配方迭代器连续读取失败，保留上次目录");
                    throw new IllegalStateException("Repeated recipe iterator failure", ex);
                }
                continue;
            }
            failures = 0;
        }

        for (ExternalRecipeProvider provider : EXTERNAL_PROVIDERS) {
            try {
                for (var recipe : provider.provide(config, overrides, items)) {
                    if (recipe == null || recipe.isSelfLoop()) continue;
                    boolean isCut = cuts.contains(recipe.key());
                    if (isCut) cutRecipes.add(recipe);
                    else recipes.add(recipe);
                    long fp = recipe.contentFingerprint();
                    fingerprint ^= RecipeGraphEngine.splitMix64(isCut ? ~fp : fp);
                }
            } catch (Throwable ex) {
                if (logger != null) logger.warning("EMC 外部配方提供者异常: " + ex.getMessage());
            }
        }

        if (!layer3BlockedKeys.isEmpty() && logger != null) {
            int sampleSize = Math.min(8, layer3BlockedKeys.size());
            logger.warning("EMC 三层防刷钱安全拦截: 共 " + layer3BlockedKeys.size()
                    + " 条第三方含耐久工具配方已默认设为禁卖 (can-sell=false)，示例: "
                    + String.join(", ", layer3BlockedKeys.subList(0, sampleSize))
                    + "；审核确认安全后可通过 /ashop emc override <物品> sell true 或 settings/emc_overrides.yml 放行。");
        }

        long finalFp = fingerprint ^ RecipeGraphEngine.splitMix64(recipes.size() * 31L + cutRecipes.size());
        return new Scan(List.copyOf(recipes), Map.copyOf(items), finalFp, List.copyOf(cutRecipes));
    }

    private static @Nullable RecipeGraphEngine.Recipe normalize(
            Recipe recipe, EmcConfig config, YamlDocument overrides,
            Map<String, String> categories, Map<String, ShopDsl.ItemEntry> items,
            @Nullable CraftorithmRemainders craftorithm,
            Map<Material, Optional<String>> vanillaRemainders,
            List<String> layer3BlockedKeys) throws ReflectiveOperationException {
        if (!(recipe instanceof Keyed keyed) || recipe instanceof ComplexRecipe) return null;
        String key = keyed.getKey().asString();
        boolean customRecipe = !keyed.getKey().getNamespace().equals("minecraft");
        if ((!config.custom() && customRecipe) || config.recipes().contains(key)
                || config.namespaces().contains(keyed.getKey().getNamespace())) return null;

        ItemStack result = recipe.getResult();
        if (result == null || result.getType().isAir() || result.getAmount() <= 0) return null;
        String output = itemKey(result);
        boolean brewingRecipe = recipe instanceof BrewingRecipe;
        ItemSignature exactResultSig = null;
        if (output == null && brewingRecipe && config.brewing() && potion(result.getType())) {
            exactResultSig = ItemSignature.of(result, ItemSignature.MatchPolicy.EXACT);
            output = exactKey(exactResultSig);
        }
        if (output == null || config.items().contains(output)
                || (!config.custom() && !output.startsWith("minecraft:") && !brewingRecipe)) return null;

        List<RecipeChoice> slots = new ArrayList<>();
        String book = "";
        String group = "";
        switch (recipe) {
            case ShapedRecipe shaped -> {
                var choices = shaped.getChoiceMap();
                for (String row : shaped.getShape()) {
                    for (char ch : row.toCharArray()) {
                        if (ch == ' ') continue;
                        RecipeChoice c = choices.get(ch);
                        if (isPresentChoice(c)) slots.add(c);
                    }
                }
                book = shaped.getCategory() != null ? shaped.getCategory().name() : "";
                group = nullToEmpty(shaped.getGroup());
            }
            case ShapelessRecipe shapeless -> {
                for (RecipeChoice c : shapeless.getChoiceList()) {
                    if (isPresentChoice(c)) slots.add(c);
                }
                book = shapeless.getCategory() != null ? shapeless.getCategory().name() : "";
                group = nullToEmpty(shapeless.getGroup());
            }
            case CookingRecipe<?> cooking -> {
                if (isPresentChoice(cooking.getInputChoice())) slots.add(cooking.getInputChoice());
                book = cooking.getCategory() != null ? cooking.getCategory().name() : "";
                group = nullToEmpty(cooking.getGroup());
            }
            case StonecuttingRecipe cutting -> {
                if (isPresentChoice(cutting.getInputChoice())) slots.add(cutting.getInputChoice());
                book = "BUILDING";
            }
            case SmithingTransformRecipe smithing -> {
                if (isPresentChoice(smithing.getTemplate())) slots.add(smithing.getTemplate());
                if (isPresentChoice(smithing.getBase())) slots.add(smithing.getBase());
                if (isPresentChoice(smithing.getAddition())) slots.add(smithing.getAddition());
                book = "EQUIPMENT";
            }
            case BrewingRecipe brewing when config.brewing() -> {
                if (isPresentChoice(brewing.getInput())) slots.add(brewing.getInput());
                if (isPresentChoice(brewing.getIngredient())) slots.add(brewing.getIngredient());
                book = "FOOD";
            }
            default -> { return null; }
        }
        if (slots.isEmpty()) return null;

        // Honor explicit server-owner audit override `derived-overrides.<output>.can-sell: true`
        String sellOverridePath = EmcOverridesStore.path("derived-overrides", output, "can-sell");
        boolean ownerExplicitlyApprovedSell = overrides.contains(sellOverridePath) && overrides.getBoolean(sellOverridePath, false);

        Map<List<String>, Integer> groups = new LinkedHashMap<>();
        Map<String, Integer> returns = new TreeMap<>();
        Map<String, Double> wearMap = new TreeMap<>();
        boolean safe = ownerExplicitlyApprovedSell
                || !customRecipe
                || !"DENY_ALL_CUSTOM_SELL".equalsIgnoreCase(config.sellPolicy());
        boolean hitLayer3ToolGuard = false;

        var rules = new HashMap<String, Map<?, ?>>();
        overrides.getMapList(EmcOverridesStore.path("recipe-remainders", key)).forEach(row -> {
            if (row.get("ingredient") instanceof String item) rules.put(item, row);
        });
        boolean crafting = recipe instanceof CraftingRecipe;
        List<?> craftRules = crafting && craftorithm != null ? craftorithm.rules(keyed.getKey()) : List.of();
        Map<RecipeChoice, Integer> repeated = new LinkedHashMap<>();
        for (RecipeChoice slot : slots) repeated.merge(slot, 1, Integer::sum);

        for (var slot : repeated.entrySet()) {
            var alternatives = choices(slot.getKey(), config.custom(), brewingRecipe);
            if (alternatives.isEmpty()) return null;
            Map<String, Integer> slotReturns = new HashMap<>();
            int returnedOptions = 0;
            int firstCount = -1;
            boolean keep = false;
            double damageWearRatio = 0.0;
            String damageItem = null;

            for (Option option : alternatives) {
                if (option.material() == null) return null;
                String remainder = null;
                int count = 1;
                var effect = craftRules.isEmpty() ? null : craftorithm.effect(craftRules, option.sample());
                if (rules.containsKey(option.item())) {
                    var rule = rules.get(option.item());
                    switch (String.valueOf(rule.get("action")).toUpperCase(Locale.ROOT)) {
                        case "KEEP" -> keep = true;
                        case "DAMAGE" -> {
                            int dmg = rule.get("damage") instanceof Number n ? Math.max(1, n.intValue()) : 1;
                            int maxDur = Math.max(1, option.material().getMaxDurability());
                            damageWearRatio = Math.clamp((double) dmg / maxDur, 1e-4, 1.0);
                            damageItem = option.item();
                            keep = true;
                        }
                        case "REPLACE" -> {
                            remainder = rule.get("returned") instanceof String id ? id : null;
                            if (rule.get("count") instanceof Number n) count = Math.clamp(n.intValue(), 1, 64);
                            if (remainder == null) safe = false;
                        }
                        default -> safe = false;
                    }
                } else if (effect != null) {
                    safe &= effect.verified();
                    if (effect.keep()) {
                        keep = true;
                    } else if (effect.damagePerCraft() > 0) {
                        int maxDur = Math.max(1, option.material().getMaxDurability());
                        damageWearRatio = Math.clamp((double) effect.damagePerCraft() / maxDur, 1e-4, 1.0);
                        damageItem = option.item();
                        keep = true;
                    }
                    if (effect.replacement() != null && !effect.replacement().getType().isAir()) {
                        remainder = itemKey(effect.replacement());
                        if (remainder == null) safe = false;
                        count = effect.replacement().getAmount();
                    }
                } else {
                    // Layer 2b: CraftEngine custom item craft-remainder check
                    if (!option.item().startsWith("minecraft:") && option.prototype() != null) {
                        remainder = CraftorithmRemainders.probeCraftEngineRemainder(option.sample());
                    }
                    // Layer 3: Zero-trust durable tool safeguard on unknown third-party recipes
                    if (remainder == null && customRecipe && !ownerExplicitlyApprovedSell
                            && !"ALLOW_ALL".equalsIgnoreCase(config.sellPolicy())
                            && option.material().getMaxDurability() > 0) {
                        safe = false;
                        hitLayer3ToolGuard = true;
                    }
                    // Layer 1: Vanilla Paper 26.3 CraftingRemainingItem
                    if (remainder == null && crafting && option.item().startsWith("minecraft:")) {
                        remainder = vanillaRemainders.computeIfAbsent(option.material(), material -> {
                            ItemType type = material.asItemType();
                            ItemType remaining = type == null ? null : type.getCraftingRemainingItem();
                            return Optional.ofNullable(remaining == null ? null : remaining.key().asString());
                        }).orElse(null);
                    }
                }
                if (remainder != null) {
                    returnedOptions++;
                    if (firstCount == -1) firstCount = count;
                    else if (count != firstCount) safe = false;
                    slotReturns.put(remainder, count);
                }
                // Index BOTH vanilla AND custom ingredient items so admin:emc / /ashop emc need work for custom roots!
                items.putIfAbsent(option.item(), toItemEntry(option.item(), option.material(), option.prototype()));
            }
            if (keep && alternatives.size() == 1) {
                if (damageItem != null && damageWearRatio > 0.0) {
                    wearMap.merge(damageItem, Math.min(1.0, damageWearRatio * slot.getValue()),
                            (a, b) -> Math.min(1.0, a + b));
                }
                continue;
            }
            if (keep) safe = false;
            if (slotReturns.size() == 1 && returnedOptions == alternatives.size()) {
                returns.merge(slotReturns.keySet().iterator().next(), firstCount * slot.getValue(), Integer::sum);
            } else if (!slotReturns.isEmpty()) {
                safe = false;
            }
            var ids = alternatives.stream().map(Option::item).distinct().sorted().toList();
            groups.merge(ids, slot.getValue(), Integer::sum);
        }

        if (groups.isEmpty() || (groups.size() == 1 && groups.keySet().iterator().next().contains(output))) return null;
        if (hitLayer3ToolGuard) layer3BlockedKeys.add(key);

        var inputs = groups.entrySet().stream().map(e -> new Input(e.getValue(), e.getKey())).toList();
        var wearList = wearMap.entrySet().stream().map(e -> new DamageWear(e.getKey(), e.getValue())).toList();

        ShopDsl.ItemEntry displayItem = exactResultSig != null
                ? new ShopDsl.ItemEntry(null, null, result.getType(), null, 1,
                ItemSignature.MatchPolicy.EXACT, 1.0, result.asOne(), exactResultSig)
                : toItemEntry(output, result.getType(), result);
        items.putIfAbsent(output, displayItem);

        String category = overrides.getString(EmcOverridesStore.path("derived-overrides", output, "category"),
                categories.getOrDefault(output, classify(output, result.getType(), book, config)));
        boolean cooking = recipe instanceof CookingRecipe<?>;
        return new RecipeGraphEngine.Recipe(key, output, result.getAmount(), inputs, returns, wearList, cooking,
                safe, cooking ? config.energy() : 0.0, category, group);
    }

    private static boolean isPresentChoice(@Nullable RecipeChoice choice) {
        return choice != null && !choice.equals(RecipeChoice.empty());
    }

    private static List<Option> choices(RecipeChoice choice, boolean custom, boolean brewing) throws ReflectiveOperationException {
        return switch (choice) {
            case null -> List.of();
            case RecipeChoice.MaterialChoice materials -> materials.getChoices().stream()
                    .filter(mat -> mat != null && !mat.isAir())
                    .map(mat -> new Option(mat.key().asString(), mat, null)).toList();
            case RecipeChoice.ItemTypeChoice types -> types.itemTypes().resolve(Registry.ITEM).stream()
                    .map(type -> type == null ? null : Map.entry(type.key().asString(), PaperMaterials.fromKey(type.key())))
                    .filter(entry -> entry != null && entry.getValue() != null && !entry.getValue().isAir())
                    .map(entry -> new Option(entry.getKey(), entry.getValue(), null)).toList();
            case RecipeChoice.ExactChoice exact -> {
                var result = new ArrayList<Option>();
                for (ItemStack stack : exact.getChoices()) {
                    if (stack == null || stack.getType().isAir()) continue;
                    String key = itemKey(stack);
                    if (key == null && brewing && potion(stack.getType())) {
                        key = exactKey(ItemSignature.of(stack, ItemSignature.MatchPolicy.EXACT));
                    }
                    if (key == null || (!custom && !key.startsWith("minecraft:") && !brewing)) yield List.of();
                    result.add(new Option(key, stack.getType(), stack));
                }
                yield result;
            }
            case RecipeChoice.PredicateChoice ignored -> List.of();
            default -> {
                try {
                    var unwrapped = choice.getClass().getMethod("bukkitChoice").invoke(choice);
                    yield unwrapped instanceof RecipeChoice inner && inner != choice ? choices(inner, custom, brewing) : List.of();
                } catch (NoSuchMethodException ignored) {
                    yield List.of();
                }
            }
        };
    }

    public static @Nullable String itemKey(ItemStack stack) {
        if (stack == null || stack.getType().isAir()) return null;
        if (!stack.hasItemMeta()) return stack.getType().key().asString();
        return CustomItemRegistry.identify(stack);
    }

    public static String itemKey(ShopDsl.ItemEntry item) {
        if (item.matchPolicy() == ItemSignature.MatchPolicy.EXACT) {
            return exactKey(item.signature());
        }
        return item.provider() == null || item.provider().isBlank()
                ? item.material().key().asString()
                : CustomItemRegistry.normalizeId(item.provider() + ":" + item.providerId());
    }

    private static boolean potion(Material material) {
        return material == Material.POTION || material == Material.SPLASH_POTION || material == Material.LINGERING_POTION;
    }

    private static String exactKey(ItemSignature signature) {
        return "exact:" + Long.toUnsignedString(signature.fastHash64(), 16);
    }

    private static ShopDsl.ItemEntry toItemEntry(String key, Material material, @Nullable ItemStack prototype) {
        if (key.startsWith("minecraft:")) {
            return new ShopDsl.ItemEntry(null, null, material, null, 1,
                    ItemSignature.MatchPolicy.CUSTOM_ID, 1.0, null, ItemSignature.forMaterial(material));
        }
        if (key.startsWith("exact:") && prototype != null) {
            ItemSignature sig = ItemSignature.of(prototype, ItemSignature.MatchPolicy.EXACT);
            return new ShopDsl.ItemEntry(null, null, material, null, 1,
                    ItemSignature.MatchPolicy.EXACT, 1.0, prototype.asOne(), sig);
        }
        int colon = key.indexOf(':');
        String prov = colon > 0 ? key.substring(0, colon) : "custom";
        String pid = colon > 0 ? key.substring(colon + 1) : key;
        ItemSignature sig = ItemSignature.forCustomId(CustomItemRegistry.normalizeId(prov + ":" + pid));
        return new ShopDsl.ItemEntry(prov, pid, material, null, 1,
                ItemSignature.MatchPolicy.CUSTOM_ID, 1.0, prototype == null ? null : prototype.asOne(), sig);
    }

    private static Map<String, String> categories(EmcConfig config) {
        var result = new HashMap<String, String>();
        if (!config.categoryTags().isEmpty()) {
            for (var tag : Bukkit.getTags("items", Material.class)) {
                String category = config.categoryTags().get(tag.getKey().asString());
                if (category != null) {
                    tag.getValues().forEach(mat -> result.merge(mat.key().asString(), category,
                            (a, b) -> a.compareTo(b) < 0 ? a : b));
                }
            }
        }
        return result;
    }

    public static String classify(String output, Material material, String book, EmcConfig config) {
        if (!output.startsWith("minecraft:") && !output.startsWith("exact:") && !config.customFollowsBook()) {
            return config.customCategory();
        }
        return switch (book == null ? "" : book) {
            case "BUILDING", "BLOCKS" -> "building";
            case "REDSTONE" -> "redstone";
            case "EQUIPMENT" -> "tools";
            case "FOOD" -> "food";
            default -> {
                ItemType type = material == null ? null : material.asItemType();
                CreativeCategory creative = type == null ? null : type.getCreativeCategory();
                yield switch (creative) {
                    case null -> "decor";
                    case FOOD -> "food";
                    case REDSTONE, TRANSPORTATION -> "redstone";
                    case TOOLS, COMBAT -> "tools";
                    case BUILDING_BLOCKS -> "building";
                    default -> "decor";
                };
            }
        };
    }

    private static String nullToEmpty(@Nullable String s) {
        return s == null ? "" : s;
    }
}
