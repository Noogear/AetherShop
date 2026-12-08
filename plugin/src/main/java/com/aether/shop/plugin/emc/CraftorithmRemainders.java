package com.aether.shop.plugin.emc;

import org.bukkit.Bukkit;
import org.bukkit.NamespacedKey;
import org.bukkit.inventory.ItemStack;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.logging.Logger;

/**
 * Zero-hard-dependency reflective adapters for third-party custom recipe remainders:
 * <ul>
 *   <li><b>Craftorithm</b> ({@code RemainderManager}): distinguishes {@code KEEP}, {@code DAMAGE(n)}, and {@code REPLACE};</li>
 *   <li><b>CraftEngine</b>: inspects custom item {@code craftRemainder} definitions when installed.</li>
 * </ul>
 */
final class CraftorithmRemainders {
    record Effect(boolean keep, int damagePerCraft, @Nullable ItemStack replacement, boolean verified) {}

    private static final String PACKAGE = "pers.yufiria.craftorithm.recipe.remainder.";
    private final Object manager;
    private final Method rules;
    private final Method matches;
    private final Method action;
    private final Method replace;
    private final @Nullable Field damageField;
    private final @Nullable Method damageMethod;

    private CraftorithmRemainders(ClassLoader loader) throws ReflectiveOperationException {
        var managerType = Class.forName(PACKAGE + "RemainderManager", false, loader);
        manager = managerType.getField("INSTANCE").get(null);
        rules = managerType.getMethod("getRules", NamespacedKey.class);
        var ruleType = Class.forName(PACKAGE + "RemainderRule", false, loader);
        matches = ruleType.getMethod("matches", ItemStack.class);
        action = ruleType.getMethod("action");
        replace = Class.forName(PACKAGE + "impl.ReplaceRemainderAction", false, loader)
                .getMethod("createRemainder", ItemStack.class);

        Field df = null;
        Method dm = null;
        try {
            Class<?> dmgType = Class.forName(PACKAGE + "impl.DamageRemainderAction", false, loader);
            for (String mName : List.of("damage", "amount", "getDamage", "getAmount")) {
                try {
                    dm = dmgType.getMethod(mName);
                    break;
                } catch (NoSuchMethodException ignored) {}
            }
            if (dm == null) {
                for (String fName : List.of("damage", "amount")) {
                    try {
                        df = dmgType.getDeclaredField(fName);
                        df.setAccessible(true);
                        break;
                    } catch (NoSuchFieldException ignored) {}
                }
            }
        } catch (ClassNotFoundException ignored) {}
        this.damageField = df;
        this.damageMethod = dm;
    }

    static @Nullable CraftorithmRemainders connect(Logger logger) {
        var plugin = Bukkit.getPluginManager().getPlugin("Craftorithm");
        if (plugin == null || !plugin.isEnabled()) return null;
        try {
            return new CraftorithmRemainders(plugin.getClass().getClassLoader());
        } catch (ReflectiveOperationException | LinkageError ex) {
            logger.fine("EMC 无法读取 Craftorithm 剩余物规则 " + ex);
            return null;
        }
    }

    List<?> rules(NamespacedKey key) throws ReflectiveOperationException {
        Object res = rules.invoke(manager, key);
        return res instanceof List<?> list ? list : List.of();
    }

    @Nullable Effect effect(List<?> recipeRules, ItemStack ingredient) throws ReflectiveOperationException {
        if (recipeRules == null || recipeRules.isEmpty() || ingredient == null) return null;
        for (Object rule : recipeRules) {
            if (rule == null || !Boolean.TRUE.equals(matches.invoke(rule, ingredient))) continue;
            Object handler = action.invoke(rule);
            if (handler == null) return new Effect(false, 0, null, false);
            return switch (handler.getClass().getName()) {
                case PACKAGE + "impl.KeepRemainderAction" -> new Effect(true, 0, null, true);
                case PACKAGE + "impl.DamageRemainderAction" -> new Effect(false, readDamage(handler), null, true);
                case PACKAGE + "impl.ReplaceRemainderAction" -> {
                    var returned = (ItemStack) replace.invoke(handler, ingredient);
                    yield new Effect(false, 0, returned, returned != null && !returned.getType().isAir());
                }
                default -> new Effect(false, 0, null, false);
            };
        }
        return null;
    }

    private int readDamage(Object handler) {
        try {
            if (damageMethod != null && damageMethod.invoke(handler) instanceof Number n) {
                return Math.max(1, n.intValue());
            }
            if (damageField != null && damageField.get(handler) instanceof Number n) {
                return Math.max(1, n.intValue());
            }
        } catch (Throwable ignored) {}
        return 1;
    }

    /** Reflective CraftEngine item craft-remainder probe (zero hard dependency). */
    static @Nullable String probeCraftEngineRemainder(ItemStack sample) {
        if (sample == null || sample.getType().isAir()) return null;
        var ce = Bukkit.getPluginManager().getPlugin("CraftEngine");
        if (ce == null || !ce.isEnabled()) return null;
        try {
            ClassLoader cl = ce.getClass().getClassLoader();
            Class<?> api = Class.forName("net.momirealms.craftengine.bukkit.api.CraftEngineItems", false, cl);
            Object customItem = api.getMethod("byItemStack", ItemStack.class).invoke(null, sample);
            if (customItem == null) return null;
            for (String methodName : List.of("craftRemainder", "getCraftRemainder", "settings")) {
                try {
                    Object res = customItem.getClass().getMethod(methodName).invoke(customItem);
                    if (res == null) continue;
                    if ("settings".equals(methodName)) {
                        try {
                            res = res.getClass().getMethod("craftRemainder").invoke(res);
                        } catch (NoSuchMethodException ignored) {
                            continue;
                        }
                    }
                    if (res == null) continue;
                    String id = res.toString();
                    if (!id.isBlank()) return id.contains(":") ? id : "craftengine:" + id;
                } catch (NoSuchMethodException ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }
}
