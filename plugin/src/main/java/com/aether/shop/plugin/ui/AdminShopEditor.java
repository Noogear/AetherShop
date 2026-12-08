package com.aether.shop.plugin.ui;

import com.aether.item.CustomItemRegistry;
import com.aether.prompt.AetherDialogs;
import com.aether.prompt.DialogAdapter.BooleanField;
import com.aether.prompt.DialogAdapter.DialogOptions;
import com.aether.prompt.DialogAdapter.FormField;
import com.aether.prompt.DialogAdapter.QuickAction;
import com.aether.prompt.DialogAdapter.SelectField;
import com.aether.prompt.DialogAdapter.SelectOption;
import com.aether.prompt.DialogAdapter.TextField;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.PricingCurve;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.text.AetherText;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.Plugin;
import org.jetbrains.annotations.Nullable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Full Paper 26.3 native {@code Dialog} Admin Workbench backend supporting:
 * <ul>
 *   <li>One-click product listing (auto-detecting vanilla/CraftEngine/IA/Nexo/AetherChests/AetherMinions items,
 *       choosing shared pool OR per-product inline exclusive value curve, auto-picking free slot);</li>
 *   <li>Instant product delisting (removal), slot relocation, shop creation &amp; deletion;</li>
 *   <li>Live curve &amp; pool parameter editing (both shared pools AND {@code inline:<shop>:<prod>} curves);</li>
 *   <li>Temporary pool promotions (with automatic anti-arbitrage sell clamping) and pool stock intervention.</li>
 * </ul>
 * All YAML writes run strictly on async threads (zero main-thread disk I/O) and immediately hot-reload.
 */
public final class AdminShopEditor {

    private final Plugin plugin;
    private final Path dataDir;
    private final MarketService market;
    private final ShopMessages messages;
    private final Runnable onCatalogMutated;
    private final Set<UUID> editModeAdmins = ConcurrentHashMap.newKeySet();

    public AdminShopEditor(
            Plugin plugin,
            Path dataDir,
            MarketService market,
            ShopMessages messages,
            Runnable onCatalogMutated
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
        this.market = Objects.requireNonNull(market, "market");
        this.messages = Objects.requireNonNull(messages, "messages");
        this.onCatalogMutated = Objects.requireNonNull(onCatalogMutated, "onCatalogMutated");
    }

    public boolean toggleEditMode(UUID adminUuid) {
        if (editModeAdmins.remove(adminUuid)) return false;
        editModeAdmins.add(adminUuid);
        return true;
    }

    public boolean isInEditMode(UUID adminUuid) {
        return editModeAdmins.contains(adminUuid);
    }

    // ==================== 1. Create / Delete Shop ====================

    public void openCreateShopDialog(Player admin, @Nullable Runnable onDone) {
        List<FormField> fields = List.of(
                new TextField("shop_id", AetherText.render("<aqua>商店 ID (英文/下划线)"), "new_shop", 32),
                new TextField("title", AetherText.render("<gold>商店标题 (支持 MiniMessage)"), "<gradient:#38bdf8:#34d399>新动态商店</gradient>", 96),
                new TextField("icon", AetherText.render("<yellow>入口图标材质 (如 EMERALD)"), "EMERALD", 48),
                new TextField("rows", AetherText.render("<gray>菜单行数 (2-6)"), "6", 4),
                new TextField("perm", AetherText.render("<gray>访问权限节点 (留空则公开)"), "", 64)
        );
        AetherDialogs.nativeDialogs().showForm(
                plugin, admin,
                AetherText.render("<green><bold>新建商店分类</bold>"),
                AetherText.render("<gray>自动生成 <white>shops/<id>.yml <gray>并立即热重载"),
                fields,
                AetherText.render("<green>确认创建"),
                AetherText.render("<red>取消"),
                DialogOptions.DEFAULT,
                values -> {
                    String rawId = String.valueOf(values.getOrDefault("shop_id", "")).trim()
                            .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-]", "_");
                    if (rawId.isBlank()) {
                        admin.sendMessage(AetherText.render("<red>商店 ID 不能为空。"));
                        return;
                    }
                    String title = String.valueOf(values.getOrDefault("title", rawId));
                    String icon = String.valueOf(values.getOrDefault("icon", "EMERALD")).trim().toUpperCase(Locale.ROOT);
                    int rows = (int) Math.clamp(parseLong(values.get("rows"), 6L), 2L, 6L);
                    String perm = String.valueOf(values.getOrDefault("perm", "")).trim();

                    Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                        try {
                            Path file = dataDir.resolve("shops").resolve(rawId + ".yml");
                            Files.createDirectories(file.getParent());
                            YamlConfiguration yml = new YamlConfiguration();
                            yml.set("shop-id", rawId);
                            yml.set("title", title);
                            yml.set("rows", rows);
                            yml.set("icon", icon);
                            yml.set("sort-order", 100);
                            if (!perm.isEmpty()) yml.set("permission", perm);
                            yml.createSection("products");
                            yml.save(file.toFile());
                            onCatalogMutated.run();
                            admin.getScheduler().run(plugin, _ -> {
                                messages.send(admin, "admin.shop-created", ShopMessages.tag("shop", rawId));
                                if (onDone != null) onDone.run();
                            }, null);
                        } catch (Exception ex) {
                            admin.getScheduler().run(plugin, _ -> admin.sendMessage(
                                    AetherText.render("<red>✖ 创建商店失败: <gray>" + ex.getMessage())), null);
                        }
                    });
                }
        );
    }

    public void deleteShop(Player admin, String shopId, @Nullable Runnable onDone) {
        AetherDialogs.nativeDialogs().showConfirm(
                plugin, admin,
                AetherText.render("<red><bold>确认删除商店</bold>"),
                AetherText.render("<gray>确定要删除商店 <white>" + shopId + " <gray>(删除对应 YAML 文件并热重载)？"),
                AetherText.render("<red>确认删除"),
                AetherText.render("<gray>取消"),
                DialogOptions.DEFAULT,
                () -> Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                    try {
                        ShopDsl.ShopSpec spec = market.catalog().shops().get(shopId);
                        Path file = (spec != null && spec.sourceFile() != null)
                                ? spec.sourceFile()
                                : dataDir.resolve("shops").resolve(shopId + ".yml");
                        Files.deleteIfExists(file);
                        onCatalogMutated.run();
                        admin.getScheduler().run(plugin, _ -> {
                            messages.send(admin, "admin.shop-deleted", ShopMessages.tag("shop", shopId));
                            if (onDone != null) onDone.run();
                        }, null);
                    } catch (Exception ex) {
                        admin.getScheduler().run(plugin, _ -> admin.sendMessage(
                                AetherText.render("<red>✖ 删除失败: <gray>" + ex.getMessage())), null);
                    }
                })
        );
    }

    // ==================== 2. One-Click Add / Remove / Move Product ====================

    /**
     * Opens the native Paper 26.3 Add-Product Dialog for any Bukkit/Custom/Aether item.
     * Supports binding an existing shared pool OR defining an exclusive per-product inline value curve!
     */
    public void openAddProductDialog(Player admin, String shopId, ItemStack sourceItem, @Nullable Runnable onDone) {
        openAddProductDialog(admin, shopId, sourceItem, onDone, false, null);
    }

    private void openAddProductDialog(Player admin, String shopId, ItemStack sourceItem,
                                      @Nullable Runnable onDone, boolean cutConfirmed, @Nullable Boolean demoteChoice) {
        if (sourceItem == null || sourceItem.getType().isAir()) {
            admin.sendMessage(AetherText.render("<red>请手持或点击背包中的有效物品进行上架！"));
            return;
        }
        ShopDsl.ShopSpec shop = market.catalog().shops().get(shopId);
        if (shop == null) {
            messages.send(admin, "shop.not-found", ShopMessages.tag("shop", shopId));
            return;
        }

        if ("emc".equals(shopId)) return;
        var emc = market.emc();
        var emcConfig = market.config().emc();
        boolean atomShop = emcConfig.enabled() && !emcConfig.exempt().contains(shopId);
        String itemKey = atomShop ? com.aether.shop.plugin.emc.BukkitRecipeScanner.itemKey(sourceItem) : null;
        var incomingCuts = new java.util.TreeSet<String>();
        List<String> downstreamListed = List.of();
        List<String> sccSiblings = List.of();
        int previewUnlockCount = 0;

        if (atomShop) {
            if (emc == null || itemKey == null) {
                admin.sendMessage(AetherText.render("<red>EMC 目录尚未就绪或无法识别该物品。"));
                return;
            }
            var eligibility = com.aether.shop.engine.emc.AtomEligibilityValidator.validate(
                    itemKey, emc.graph(), emc.graph().atoms().keySet(), emcConfig.strictRoot());
            sccSiblings = eligibility.sccSiblings();
            downstreamListed = eligibility.downstreamListedAtoms();

            switch (eligibility.status()) {
                case REJECTED_DERIVED -> {
                    showRejectedDerivedDialog(admin, shopId, sourceItem, itemKey, eligibility, emc, onDone);
                    return;
                }
                case NEEDS_SMELTING_CUT_CONFIRM -> {
                    eligibility.incoming().forEach(recipe -> incomingCuts.add(recipe.key()));
                    if (!incomingCuts.isEmpty() && !cutConfirmed) {
                        String rawKey = eligibility.incoming().stream()
                                .flatMap(r -> r.inputs().stream())
                                .flatMap(in -> in.alternatives().stream())
                                .findFirst().orElse(null);
                        var rawEntry = rawKey == null ? null : emc.items().get(rawKey);
                        List<QuickAction> quick = new ArrayList<>();
                        if (rawEntry != null) {
                            quick.add(new QuickAction("switch_raw",
                                    AetherText.render("<yellow>改上架上游原料 (" + rawKey + ")")));
                        }
                        AetherDialogs.nativeDialogs().showActionForm(
                                plugin, admin,
                                AetherText.render("<aqua><bold>Plan A · 建立独立熔炼锚点</bold>"),
                                AetherText.render("<gray>检测到 <white>" + itemKey + " <gray>可由上游矿石熔炼得到。\n"
                                        + "<gray>继续上架将自动切断 <yellow>" + incomingCuts.size() + " <gray>条上游熔炼边并持久化至 emc_overrides.yml。"),
                                List.of(), quick,
                                AetherText.render("<green>切边并继续上架"),
                                AetherText.render("<gray>取消"),
                                DialogOptions.DEFAULT.withItemPreview(sourceItem.asOne(), null),
                                (actionId, _) -> {
                                    if ("switch_raw".equals(actionId) && rawEntry != null) {
                                        openAddProductDialog(admin, shopId, rawEntry.createStack(), onDone, false, null);
                                    } else {
                                        openAddProductDialog(admin, shopId, sourceItem, onDone, true, demoteChoice);
                                    }
                                }
                        );
                        return;
                    }
                }
                default -> {}
            }

            if (demoteChoice == null && !downstreamListed.isEmpty()) {
                String joinedDown = String.join("、", downstreamListed);
                AetherDialogs.nativeDialogs().showForm(
                        plugin, admin,
                        AetherText.render("<aqua><bold>Plan A · 检测到下游熔炼原子</bold>"),
                        AetherText.render("<gray>下游产物 <yellow>" + joinedDown + " <gray>曾作为独立原子上架。\n"
                                + "<gray>降级后会将旧池偏离均衡值的库存按配方比例平滑并入新原料池，并转为自动衍生品。"),
                        List.of(new SelectField("smelting", AetherText.render("<gray>冲突处理方式"), List.of(
                                new SelectOption("demote", AetherText.render("<green>[推荐] 降级下游原子并平滑合并库存"), true),
                                new SelectOption("retain", AetherText.render("<yellow>保留下游独立锚点与现有切边"), false)))),
                        AetherText.render("<green>继续上架"),
                        AetherText.render("<gray>取消"),
                        DialogOptions.DEFAULT.withItemPreview(sourceItem.asOne(), null),
                        values -> openAddProductDialog(admin, shopId, sourceItem, onDone, cutConfirmed,
                                "demote".equals(values.get("smelting")))
                );
                return;
            }

            previewUnlockCount = emc.advice().stream()
                    .filter(a -> a.item().equals(itemKey) || emc.graph().components().getOrDefault(itemKey, java.util.Set.of(itemKey)).contains(a.item()))
                    .mapToInt(a -> a.unlocks().size())
                    .findFirst().orElse(0);
        }

        boolean demote = Boolean.TRUE.equals(demoteChoice) && !downstreamListed.isEmpty();
        final List<String> finalDownstreamListed = List.copyOf(downstreamListed);
        final int finalPreviewUnlocks = previewUnlockCount;

        ItemStack preview = sourceItem.asOne();
        DetectedItem detected = detectItemSpec(preview);
        int suggestedSlot = findNextFreeSlot(shop);
        String suggestedId = uniqueProductId(shop, detected.defaultProductId());

        List<SelectOption> modeOptions = new ArrayList<>();
        modeOptions.add(new SelectOption("INLINE:EXPONENTIAL_AMM", AetherText.render("<green>单品独立曲线: 指数做市 (EXPONENTIAL_AMM)"), true));
        modeOptions.add(new SelectOption("INLINE:LOGISTIC_SIGMOID", AetherText.render("<aqua>单品独立曲线: S型平滑 (LOGISTIC_SIGMOID)"), false));
        modeOptions.add(new SelectOption("INLINE:HYPERBOLIC", AetherText.render("<yellow>单品独立曲线: 经典双曲线 (HYPERBOLIC)"), false));
        modeOptions.add(new SelectOption("INLINE:PLAYER_SCALED", AetherText.render("<light_purple>单品独立曲线: 人数弹性 (PLAYER_SCALED)"), false));
        modeOptions.add(new SelectOption("INLINE:FLAT", AetherText.render("<white>单品静态定价 (FLAT)"), false));
        for (String poolId : market.catalog().pools().keySet()) {
            if (!poolId.startsWith("inline:") && !demote
                    && (!atomShop || emc.graph().atoms().values().stream().noneMatch(atom -> atom.pool().equals(poolId)))) {
                modeOptions.add(new SelectOption("POOL:" + poolId, AetherText.render("<gold>绑定共享池: " + poolId), false));
            }
        }

        List<FormField> fields = List.of(
                new TextField("prod_id", AetherText.render("<aqua>商品 ID"), suggestedId, 48),
                new TextField("slot", AetherText.render("<gold>菜单槽位 (0-44)"), String.valueOf(suggestedSlot), 6),
                new SelectField("pricing_mode", AetherText.render("<green>定价模式 (独立曲线 / 共享池)"), modeOptions),
                new TextField("base", AetherText.render("<gold>基准买价 (base-value)"), "100.0", 24),
                new TextField("min", AetherText.render("<yellow>保底价 (min-value)"), "20.0", 24),
                new TextField("max", AetherText.render("<red>天花板价 (max-value)"), "500.0", 24),
                new TextField("median", AetherText.render("<aqua>均衡库存 (median)"), "2000", 24),
                new TextField("spread", AetherText.render("<green>买卖点差率 (如 0.22)"), "0.22", 12),
                new BooleanField("can_buy", AetherText.render("<green>允许玩家购买"), true),
                new BooleanField("can_sell", AetherText.render("<yellow>允许玩家出售 (套用软衰减模板)"), true)
        );

        StringBuilder subtitle = new StringBuilder("<gray>支持为本商品直接生成独立价值曲线，或绑定已有共享流动性池");
        if (atomShop && finalPreviewUnlocks > 0) {
            subtitle.append("\n<green>✦ 解锁预测: 上架后将立即自动解锁 <white>+").append(finalPreviewUnlocks).append(" <green>种合成衍生品！");
        }
        if (atomShop && !sccSiblings.isEmpty()) {
            subtitle.append("\n<aqua>⇄ 同环自动衍生: <white>").append(String.join("、", sccSiblings));
        }

        DialogOptions opts = DialogOptions.DEFAULT.withItemPreview(preview,
                AetherText.render("<gray>目标商店: <aqua>" + shopId
                        + " <dark_gray>| <gray>识别类型: <white>" + (detected.provider() != null ? detected.provider() + ":" + detected.providerId() : detected.material().name())));

        AetherDialogs.nativeDialogs().showForm(
                plugin, admin,
                AetherText.render("<gradient:#34d399:#38bdf8><bold>上架新商品到 " + shopId + "</bold></gradient>"),
                AetherText.render(subtitle.toString()),
                fields,
                AetherText.render("<green>确认上架并热重载"),
                AetherText.render("<red>取消"),
                opts,
                values -> {
                    String prodId = String.valueOf(values.getOrDefault("prod_id", suggestedId)).trim()
                            .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-]", "_");
                    if (prodId.isBlank()) prodId = suggestedId;
                    int slot = (int) Math.clamp(parseLong(values.get("slot"), suggestedSlot), 0L, 44L);
                    String mode = String.valueOf(values.getOrDefault("pricing_mode", "INLINE:EXPONENTIAL_AMM"));
                    double base = Math.max(0.01, parsePositive(values.get("base"), 100.0));
                    double min = Math.max(0.01, parsePositive(values.get("min"), base * 0.2));
                    double max = Math.max(min, parsePositive(values.get("max"), base * 5.0));
                    double median = Math.max(1.0, parsePositive(values.get("median"), 2000.0));
                    double spread = Math.clamp(parsePositive(values.get("spread"), 0.22), 0.0, 0.85);
                    boolean canBuy = !(values.get("can_buy") instanceof Boolean b) || b;
                    boolean canSell = !(values.get("can_sell") instanceof Boolean b) || b;
                    final String finalProdId = prodId;

                    Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                        try {
                            if (atomShop && market.emc() != emc) throw new IllegalStateException("配方目录已更新，请重新上架");
                            if (atomShop && market.configuredCatalog().findProduct(shopId, finalProdId) != null)
                                throw new IllegalArgumentException("商品 ID 已存在");
                            Path file = shop.sourceFile() != null
                                    ? shop.sourceFile()
                                    : dataDir.resolve("shops").resolve(shopId + ".yml");
                            YamlConfiguration yml = Files.isRegularFile(file)
                                    ? YamlConfiguration.loadConfiguration(file.toFile())
                                    : new YamlConfiguration();
                            if (!yml.contains("shop-id")) yml.set("shop-id", shopId);
                            String bp = "products." + finalProdId;
                            yml.set(bp + ".slot", slot);
                            if (detected.provider() != null && detected.providerId() != null) {
                                yml.set(bp + ".item.provider", detected.provider());
                                yml.set(bp + ".item.id", detected.providerId());
                                yml.set(bp + ".item.fallback-material", detected.material().name());
                            } else {
                                yml.set(bp + ".item.material", detected.material().name());
                            }
                            if (mode.startsWith("POOL:")) {
                                yml.set(bp + ".liquidity-pool", mode.substring("POOL:".length()));
                            } else {
                                String curveName = mode.startsWith("INLINE:") ? mode.substring("INLINE:".length()) : "EXPONENTIAL_AMM";
                                yml.set(bp + ".pricing.currency", market.activeCurrencyId());
                                yml.set(bp + ".pricing.curve", curveName);
                                yml.set(bp + ".pricing.base-value", base);
                                yml.set(bp + ".pricing.min-value", min);
                                yml.set(bp + ".pricing.max-value", max);
                                yml.set(bp + ".pricing.median", median);
                                yml.set(bp + ".pricing.elasticity-k", 0.85);
                                yml.set(bp + ".pricing.spread-rate", spread);
                            }
                            yml.set(bp + ".can-buy", canBuy);
                            yml.set(bp + ".can-sell", canSell);
                            if (canBuy) {
                                yml.set(bp + ".buy-costs.mode", "ALL");
                                yml.set(bp + ".buy-costs.entries", List.of(
                                        java.util.Map.of("currency", market.activeCurrencyId(), "amount", "{pool.buy_quote}")
                                ));
                            }
                            if (canSell) {
                                yml.set(bp + ".sell-rewards.mode", "ALL");
                                boolean hasProgressive = market.catalog().templates().containsKey("progressive_sell");
                                yml.set(bp + ".sell-rewards.entries", List.of(
                                        hasProgressive
                                                ? java.util.Map.of("use", "templates/progressive_sell")
                                                : java.util.Map.of("currency", market.activeCurrencyId(), "amount", "{pool.sell_quote}")
                                ));
                            }
                            yml.save(file.toFile());

                            // Cleanly remove demoted atom entries from shops/*.yml (zero zombie pools on restart!)
                            java.util.Map<String, String> demotedFromPools = new java.util.LinkedHashMap<>();
                            if (demote) {
                                for (var s : market.configuredCatalog().shops().values()) {
                                    if (s.sourceFile() == null || !Files.isRegularFile(s.sourceFile())) continue;
                                    boolean dirty = false;
                                    YamlConfiguration sy = YamlConfiguration.loadConfiguration(s.sourceFile().toFile());
                                    for (var p : s.products().values()) {
                                        String pk = com.aether.shop.plugin.emc.BukkitRecipeScanner.itemKey(p.displayItem());
                                        if (finalDownstreamListed.contains(pk)) {
                                            if (p.liquidityPoolId() != null) demotedFromPools.put(pk, p.liquidityPoolId());
                                            sy.set("products." + p.productId(), null);
                                            dirty = true;
                                        }
                                    }
                                    if (dirty) sy.save(s.sourceFile().toFile());
                                }
                            }

                            if (!incomingCuts.isEmpty() || demote) {
                                var overrides = dataDir.resolve("settings/emc_overrides.yml");
                                com.aether.shop.plugin.emc.EmcOverridesStore.update(overrides, settings -> {
                                    var cuts = new java.util.TreeSet<>(settings.getStringList("cut-edges"));
                                    cuts.addAll(incomingCuts);
                                    if (demote) {
                                        var outputs = java.util.Set.copyOf(finalDownstreamListed);
                                        emc.cutRecipes().stream().filter(recipe -> outputs.contains(recipe.output()))
                                                .forEach(recipe -> cuts.remove(recipe.key()));
                                        for (String output : outputs) {
                                            String basePath = com.aether.shop.plugin.emc.EmcOverridesStore.path("demoted-atoms", output);
                                            settings.set(basePath + (char) 31 + "upstream", itemKey);
                                            if (demotedFromPools.containsKey(output)) {
                                                settings.set(basePath + (char) 31 + "from-pool", demotedFromPools.get(output));
                                            }
                                        }
                                    }
                                    settings.set("cut-edges", List.copyOf(cuts));
                                });
                            }
                            onCatalogMutated.run();
                            admin.getScheduler().run(plugin, _ -> {
                                messages.send(admin, "admin.product-added",
                                        ShopMessages.tag("id", finalProdId),
                                        ShopMessages.tag("shop", shopId),
                                        ShopMessages.tag("slot", slot));
                                if (atomShop && finalPreviewUnlocks > 0) {
                                    admin.sendMessage(AetherText.render("<green>✦ 已上架基础原子 <white>" + itemKey
                                            + " <green>，系统正在热推算并解锁约 <aqua>+" + finalPreviewUnlocks + " <green>种合成衍生品！"));
                                }
                                if (onDone != null) onDone.run();
                            }, null);
                        } catch (Exception ex) {
                            admin.getScheduler().run(plugin, _ -> admin.sendMessage(
                                    AetherText.render("<red>✖ 上架失败: <gray>" + ex.getMessage())), null);
                        }
                    });
                }
        );
    }

    private void showRejectedDerivedDialog(
            Player admin, String shopId, ItemStack sourceItem, String itemKey,
            com.aether.shop.engine.emc.AtomEligibilityValidator.Result eligibility,
            com.aether.shop.plugin.emc.EmcCatalog emc, @Nullable Runnable onDone) {
        StringBuilder body = new StringBuilder();
        body.append("<red>EMC 模式下仅允许上架基础原子或不可合成物！\n");
        if (!eligibility.sccSiblings().isEmpty()
                && eligibility.sccSiblings().stream().anyMatch(emc.graph().atoms()::containsKey)) {
            String anchor = eligibility.sccSiblings().stream().filter(emc.graph().atoms()::containsKey).findFirst().orElse("");
            body.append("<gray>该物品与已上架原子 <aqua>").append(anchor).append(" <gray>属于同一可逆合成环，已自动衍生无需重复上架。\n");
        } else if (eligibility.dependencyTree() != null) {
            body.append("<gray>合成依赖树:\n");
            formatTree(eligibility.dependencyTree(), "", body, new int[]{10});
        }
        List<QuickAction> quick = new ArrayList<>();
        List<String> clickableMissing = eligibility.missingRootAtoms().stream()
                .filter(k -> emc.items().containsKey(k))
                .limit(3)
                .toList();
        for (int i = 0; i < clickableMissing.size(); i++) {
            String mk = clickableMissing.get(i);
            quick.add(new QuickAction("add_" + i, AetherText.render("<green>上架缺失原子: <white>" + mk)));
        }
        AetherDialogs.nativeDialogs().showActionForm(
                plugin, admin,
                AetherText.render("<red><bold>无法直接上架衍生品: " + itemKey + "</bold>"),
                AetherText.render(body.toString().stripTrailing()),
                List.of(), quick,
                AetherText.render("<aqua>在聊天栏输出完整依赖树"),
                AetherText.render("<gray>关闭"),
                DialogOptions.DEFAULT.withItemPreview(sourceItem.asOne(), null),
                (actionId, _) -> {
                    if (actionId != null && actionId.startsWith("add_")) {
                        int idx = Integer.parseInt(actionId.substring(4));
                        if (idx >= 0 && idx < clickableMissing.size()) {
                            var entry = emc.items().get(clickableMissing.get(idx));
                            if (entry != null) {
                                openAddProductDialog(admin, shopId, entry.createStack(), onDone, false, null);
                                return;
                            }
                        }
                    }
                    admin.performCommand("ashop emc need " + itemKey);
                }
        );
    }

    private static void formatTree(com.aether.shop.engine.emc.AtomEligibilityValidator.DependencyNode node,
                                   String indent, StringBuilder sb, int[] budget) {
        if (budget[0]-- <= 0) return;
        String badge = node.listed() ? "<green>✔ 已上架"
                : (node.derived() ? "<aqua>◈ 已衍生" : (node.cuttableSmelting() ? "<yellow>⚡ 可切边熔炼" : "<red>✖ 未上架"));
        sb.append("<dark_gray>").append(indent).append("· ").append(badge).append(" <white>").append(node.item()).append("\n");
        for (var child : node.children()) {
            formatTree(child, indent + "  ", sb, budget);
        }
    }

    public void removeProduct(Player admin, String shopId, String productId, @Nullable Runnable onDone) {
        ShopDsl.ShopSpec shop = market.catalog().shops().get(shopId);
        if (shop == null) return;
        Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
            try {
                Path file = shop.sourceFile() != null
                        ? shop.sourceFile()
                        : dataDir.resolve("shops").resolve(shopId + ".yml");
                if (!Files.isRegularFile(file)) return;
                YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
                yml.set("products." + productId, null);
                yml.save(file.toFile());
                onCatalogMutated.run();
                admin.getScheduler().run(plugin, _ -> {
                    messages.send(admin, "admin.product-removed",
                            ShopMessages.tag("id", productId), ShopMessages.tag("shop", shopId));
                    if (onDone != null) onDone.run();
                }, null);
            } catch (Exception ex) {
                admin.getScheduler().run(plugin, _ -> admin.sendMessage(
                        AetherText.render("<red>✖ 下架失败: <gray>" + ex.getMessage())), null);
            }
        });
    }

    public void openMoveSlotDialog(Player admin, ShopDsl.ProductSpec prod, @Nullable Runnable onDone) {
        AetherDialogs.nativeDialogs().showTextInput(
                plugin, admin,
                AetherText.render("<aqua><bold>修改商品槽位</bold>"),
                AetherText.render("<gray>为商品 <white>" + prod.productId() + " <gray>输入新槽位 (0~44)"),
                String.valueOf(prod.slot()),
                AetherText.render("<green>移动槽位"),
                AetherText.render("<gray>取消"),
                DialogOptions.DEFAULT.withItemPreview(prod.displayItem().createStack(), null),
                raw -> {
                    int nextSlot = (int) Math.clamp(parseLong(raw, prod.slot()), 0L, 44L);
                    ShopDsl.ShopSpec shop = market.catalog().shops().get(prod.shopId());
                    if (shop == null) return;
                    Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                        try {
                            Path file = shop.sourceFile() != null
                                    ? shop.sourceFile()
                                    : dataDir.resolve("shops").resolve(prod.shopId() + ".yml");
                            YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
                            yml.set("products." + prod.productId() + ".slot", nextSlot);
                            yml.save(file.toFile());
                            onCatalogMutated.run();
                            admin.getScheduler().run(plugin, _ -> {
                                messages.send(admin, "admin.product-moved",
                                        ShopMessages.tag("id", prod.productId()), ShopMessages.tag("slot", nextSlot));
                                if (onDone != null) onDone.run();
                            }, null);
                        } catch (Exception ex) {
                            admin.getScheduler().run(plugin, _ -> admin.sendMessage(
                                    AetherText.render("<red>✖ 移动失败: <gray>" + ex.getMessage())), null);
                        }
                    });
                }
        );
    }

    // ==================== 3. Pool / Inline Curve / Promo / Stock Intervention ====================

    /** Edits either a shared liquidity pool OR a product's private inline curve seamlessly. */
    public void openPoolEditor(Player admin, String poolId, @Nullable ShopDsl.ProductSpec previewProduct) {
        ShopDsl.PoolDef def = market.catalog().pools().get(poolId);
        if (def == null) {
            messages.send(admin, "promo.pool-not-found", ShopMessages.tag("pool", poolId));
            return;
        }
        var spec = def.spec();
        double baseVal = 10.0, minVal = 1.0, maxVal = 1000.0;
        switch (spec.curve()) {
            case PricingCurve.ExponentialAmm c -> { baseVal = c.baseValue(); minVal = c.minValue(); maxVal = c.maxValue(); }
            case PricingCurve.LogisticSigmoid c -> { baseVal = (c.minValue() + c.maxValue()) * 0.5; minVal = c.minValue(); maxVal = c.maxValue(); }
            case PricingCurve.Hyperbolic c -> { baseVal = c.baseValue(); minVal = c.minValue(); maxVal = c.maxValue(); }
            case PricingCurve.Flat c -> { baseVal = c.buyValue(); minVal = c.sellValue(); maxVal = c.buyValue(); }
            case PricingCurve.PlayerScaled ps -> {
                if (ps.delegate() instanceof PricingCurve.ExponentialAmm c) { baseVal = c.baseValue(); minVal = c.minValue(); maxVal = c.maxValue(); }
            }
            default -> {}
        }
        final double initBase = baseVal;
        final double initMin = minVal;
        final double initMax = maxVal;
        String currentCurve = spec.curve().getClass().getSimpleName().toUpperCase(Locale.ROOT);
        boolean isInline = poolId.startsWith("inline:");

        List<FormField> fields = List.of(
                new SelectField("curve", AetherText.render("<aqua>价格曲线"), List.of(
                        new SelectOption("EXPONENTIAL_AMM", AetherText.render("EXPONENTIAL_AMM (指数做市)"), currentCurve.contains("EXPONENTIAL")),
                        new SelectOption("LOGISTIC_SIGMOID", AetherText.render("LOGISTIC_SIGMOID (S型平滑)"), currentCurve.contains("LOGISTIC")),
                        new SelectOption("HYPERBOLIC", AetherText.render("HYPERBOLIC (双曲线)"), currentCurve.contains("HYPERBOLIC")),
                        new SelectOption("PLAYER_SCALED", AetherText.render("PLAYER_SCALED (在线人数弹性)"), currentCurve.contains("PLAYER")),
                        new SelectOption("FLAT", AetherText.render("FLAT (静态定价)"), currentCurve.contains("FLAT"))
                )),
                new TextField("base", AetherText.render("<gold>基准价 (base-value)"), String.valueOf(initBase), 24),
                new TextField("min", AetherText.render("<yellow>保底价 (min-value)"), String.valueOf(initMin), 24),
                new TextField("max", AetherText.render("<red>天花板价 (max-value)"), String.valueOf(initMax), 24),
                new TextField("median", AetherText.render("<aqua>均衡库存 (median)"), String.valueOf(spec.baseMedian()), 24),
                new TextField("spread", AetherText.render("<green>买卖点差率 (0.0~0.85)"), String.valueOf(spec.spreadRate()), 16),
                new BooleanField("reversion", AetherText.render("<gray>开启壁钟均值回归"), spec.surplusHalfLifeSec() < 1e8)
        );

        DialogOptions opts = DialogOptions.DEFAULT.withItemPreview(
                previewProduct != null ? previewProduct.displayItem().createStack() : null,
                AetherText.render("<gray>编辑目标: <aqua>" + poolId));

        List<QuickAction> quick = previewProduct != null
                ? List.of(new QuickAction("edit_product", AetherText.render("<light_purple>编辑商品限购 / 虚拟开关 / 买卖动作")))
                : List.of();

        AetherDialogs.nativeDialogs().showActionForm(
                plugin, admin,
                AetherText.render(isInline ? "<green><bold>单品独立曲线编辑器</bold>" : "<gradient:#38bdf8:#a78bfa><bold>共享流动性池编辑器</bold></gradient>"),
                AetherText.render("<gray>异步写回 YAML 并立即热重载"),
                fields,
                quick,
                AetherText.render("<green>保存并热重载"),
                AetherText.render("<red>取消"),
                opts,
                (actionId, values) -> {
                    if ("edit_product".equals(actionId) && previewProduct != null) {
                        openProductSettingsEditor(admin, previewProduct);
                        return;
                    }
                    String curve = String.valueOf(values.getOrDefault("curve", "EXPONENTIAL_AMM"));
                    double base = parsePositive(values.get("base"), initBase);
                    double min = parsePositive(values.get("min"), initMin);
                    double max = Math.max(min, parsePositive(values.get("max"), initMax));
                    double median = Math.max(1.0, parsePositive(values.get("median"), spec.baseMedian()));
                    double spread = Math.clamp(parsePositive(values.get("spread"), spec.spreadRate()), 0.0, 0.85);
                    boolean rev = values.get("reversion") instanceof Boolean b ? b : (spec.surplusHalfLifeSec() < 1e8);

                    Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                        try {
                            Path file;
                            String secPath;
                            if (isInline) {
                                String[] parts = poolId.split(":", 3);
                                ShopDsl.ShopSpec sp = market.catalog().shops().get(parts[1]);
                                file = (sp != null && sp.sourceFile() != null)
                                        ? sp.sourceFile()
                                        : dataDir.resolve("shops").resolve(parts[1] + ".yml");
                                secPath = "products." + parts[2] + ".pricing";
                            } else {
                                file = dataDir.resolve("settings").resolve("liquidity_pools.yml");
                                secPath = "pools." + poolId;
                            }
                            Files.createDirectories(file.getParent());
                            YamlConfiguration yml = Files.isRegularFile(file)
                                    ? YamlConfiguration.loadConfiguration(file.toFile())
                                    : new YamlConfiguration();
                            ConfigurationSection sec = yml.getConfigurationSection(secPath);
                            if (sec == null) sec = yml.createSection(secPath);
                            sec.set("curve", curve);
                            sec.set("base-value", base);
                            sec.set("min-value", min);
                            sec.set("max-value", max);
                            sec.set("median", median);
                            sec.set("spread-rate", spread);
                            if (!rev) {
                                sec.set("mean-reversion.surplus-half-life", "3650d");
                                sec.set("mean-reversion.deficit-half-life", "3650d");
                            } else {
                                if (!sec.contains("mean-reversion.surplus-half-life")) sec.set("mean-reversion.surplus-half-life", "12h");
                                if (!sec.contains("mean-reversion.deficit-half-life")) sec.set("mean-reversion.deficit-half-life", "2h");
                            }
                            yml.save(file.toFile());
                            onCatalogMutated.run();
                            admin.getScheduler().run(plugin, _ -> admin.sendMessage(AetherText.render(
                                    "<green>✔ 已保存价值曲线 <aqua>" + poolId + " <green>并完成热重载！"
                            )), null);
                        } catch (Exception ex) {
                            admin.getScheduler().run(plugin, _ -> admin.sendMessage(AetherText.render(
                                    "<red>✖ 保存失败: <gray>" + ex.getMessage())), null);
                        }
                    });
                }
        );
    }

    public void openProductEditor(Player admin, ShopDsl.ProductSpec prod) {
        if (prod.liquidityPoolId() != null) {
            openPoolEditor(admin, prod.liquidityPoolId(), prod);
            return;
        }
        openProductSettingsEditor(admin, prod);
    }

    public void openProductSettingsEditor(Player admin, ShopDsl.ProductSpec prod) {
        List<FormField> fields = List.of(
                new TextField("slot", AetherText.render("<gold>菜单槽位 (0-44)"), String.valueOf(prod.slot()), 6),
                new TextField("p_buy", AetherText.render("<aqua>个人限购 (-1=无限)"), String.valueOf(prod.limits().player().maxBuy()), 16),
                new TextField("p_sell", AetherText.render("<aqua>个人限售 (-1=无限)"), String.valueOf(prod.limits().player().maxSell()), 16),
                new TextField("s_buy", AetherText.render("<gold>全服限购 (-1=无限)"), String.valueOf(prod.limits().server().maxBuy()), 16),
                new BooleanField("can_buy", AetherText.render("<green>允许购买"), prod.canBuy()),
                new BooleanField("can_sell", AetherText.render("<yellow>允许出售"), prod.canSell()),
                new BooleanField("give_item", AetherText.render("<light_purple>发放实体物品 (关闭=纯指令/虚拟权益商品)"), prod.giveItem()),
                new TextField("on_buy", AetherText.render("<green>购买动作 (多条用 ; 分隔，支持 console:/command:/tell:)"),
                        String.join("; ", prod.onBuyRaw()), 512),
                new TextField("on_sell", AetherText.render("<yellow>出售动作 (多条用 ; 分隔)"),
                        String.join("; ", prod.onSellRaw()), 512)
        );

        AetherDialogs.nativeDialogs().showForm(
                plugin, admin,
                AetherText.render("<aqua><bold>商品配置与动作编辑器</bold>"),
                AetherText.render("<gray>编辑商品: <white>" + prod.qualifiedId()
                        + "\n<dark_gray>可用变量: {player} {uuid} {amount} {price} {price_raw} {shop_id} {product_id}"),
                fields,
                AetherText.render("<green>保存并热重载"),
                AetherText.render("<red>取消"),
                DialogOptions.DEFAULT.withItemPreview(prod.displayItem().createStack(), null),
                values -> Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                    try {
                        ShopDsl.ShopSpec sp = market.catalog().shops().get(prod.shopId());
                        Path file = (sp != null && sp.sourceFile() != null)
                                ? sp.sourceFile()
                                : dataDir.resolve("shops").resolve(prod.shopId() + ".yml");
                        if (!Files.isRegularFile(file)) return;
                        YamlConfiguration yml = YamlConfiguration.loadConfiguration(file.toFile());
                        String basePath = "products." + prod.productId();
                        yml.set(basePath + ".slot", (int) Math.clamp(parseLong(values.get("slot"), prod.slot()), 0L, 44L));
                        yml.set(basePath + ".limits.player.buy", parseLong(values.get("p_buy"), prod.limits().player().maxBuy()));
                        yml.set(basePath + ".limits.player.sell", parseLong(values.get("p_sell"), prod.limits().player().maxSell()));
                        yml.set(basePath + ".limits.server.buy", parseLong(values.get("s_buy"), prod.limits().server().maxBuy()));
                        boolean giveItem = !(values.get("give_item") instanceof Boolean g) || g;
                        yml.set(basePath + ".give-item", giveItem);
                        if (values.get("can_buy") instanceof Boolean b) yml.set(basePath + ".can-buy", b);
                        if (values.get("can_sell") instanceof Boolean b) yml.set(basePath + ".can-sell", giveItem && b);
                        List<String> onBuyLines = splitActionLines(values.get("on_buy"));
                        List<String> onSellLines = splitActionLines(values.get("on_sell"));
                        yml.set(basePath + ".on-buy", onBuyLines.isEmpty() ? null : onBuyLines);
                        yml.set(basePath + ".on-sell", onSellLines.isEmpty() ? null : onSellLines);
                        yml.save(file.toFile());
                        onCatalogMutated.run();
                        admin.getScheduler().run(plugin, _ -> admin.sendMessage(AetherText.render(
                                "<green>✔ 已更新商品 <white>" + prod.qualifiedId() + " <green>并完成热重载！"
                        )), null);
                    } catch (Exception ex) {
                        admin.getScheduler().run(plugin, _ -> admin.sendMessage(AetherText.render(
                                "<red>✖ 保存失败: <gray>" + ex.getMessage())), null);
                    }
                })
        );
    }

    private static List<String> splitActionLines(@Nullable Object raw) {
        if (raw == null) return List.of();
        String s = String.valueOf(raw).trim();
        if (s.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : s.split(";")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) out.add(trimmed);
        }
        return List.copyOf(out);
    }

    public void openPromoDialog(Player admin, String poolId, @Nullable Runnable onDone) {
        var cur = market.activePromotions().get(poolId);
        String curPct = cur != null ? String.valueOf((int) Math.round(cur.buyDiscountRate() * 100.0)) : "15";
        List<FormField> fields = List.of(
                new TextField("pct", AetherText.render("<gold>买入折扣百分比 (0=关闭, 最大 80)"), curPct, 8),
                new TextField("hours", AetherText.render("<aqua>持续小时数 (0=永久)"), "4", 8),
                new TextField("label", AetherText.render("<light_purple>促销标签"), cur != null ? cur.label() : "限时特惠", 32)
        );
        AetherDialogs.nativeDialogs().showActionForm(
                plugin, admin,
                AetherText.render("<light_purple><bold>限时促销设置: " + poolId + "</bold>"),
                AetherText.render("<gray>开启买价折扣时，回收价将自动同步钳制以根除打折套利"),
                fields,
                List.of(new QuickAction("clear", AetherText.render("<red>关闭当前促销"))),
                AetherText.render("<green>应用促销"),
                AetherText.render("<gray>取消"),
                DialogOptions.DEFAULT.withColumns(1),
                (actionId, values) -> {
                    if ("clear".equals(actionId)) {
                        market.clearPoolPromotion(poolId);
                        messages.send(admin, "promo.cleared", ShopMessages.tag("pool", poolId));
                    } else {
                        double pct = Math.clamp(parsePositive(values.get("pct"), 0.0), 0.0, 80.0);
                        long hours = Math.max(0L, parseLong(values.get("hours"), 4L));
                        String label = String.valueOf(values.getOrDefault("label", "限时特惠"));
                        if (pct <= 0.0) {
                            market.clearPoolPromotion(poolId);
                            messages.send(admin, "promo.cleared", ShopMessages.tag("pool", poolId));
                        } else {
                            market.setPoolPromotion(poolId, pct / 100.0, hours * 3_600_000L, label);
                            messages.send(admin, "promo.applied",
                                    ShopMessages.tag("pool", poolId), ShopMessages.tag("pct", (int) Math.round(pct)));
                        }
                    }
                    if (onDone != null) onDone.run();
                }
        );
    }

    public void openPoolStockDialog(Player admin, String poolId, @Nullable Runnable onDone) {
        LiquidityPool pool = market.pool(poolId);
        if (pool == null) return;
        double cur = pool.effectiveStock(System.currentTimeMillis());
        double med = pool.effectiveMedian();
        AetherDialogs.nativeDialogs().showActionForm(
                plugin, admin,
                AetherText.render("<aqua><bold>市场池库存干预: " + poolId + "</bold>"),
                AetherText.render("<gray>当前有效库存: <white>" + Math.round(cur) + " <dark_gray>| <gray>均衡中位数: <gold>" + Math.round(med)),
                List.of(new TextField("stock", AetherText.render("<gold>目标库存值"), String.valueOf(Math.round(cur)), 24)),
                List.of(new QuickAction("reset", AetherText.render("<green>重置为均衡中位数 (" + Math.round(med) + ")"))),
                AetherText.render("<green>确认调整"),
                AetherText.render("<gray>取消"),
                DialogOptions.DEFAULT.withColumns(1),
                (actionId, values) -> {
                    double target = "reset".equals(actionId) ? med : Math.max(1.0, parsePositive(values.get("stock"), cur));
                    if (market.setPoolStock(poolId, target)) {
                        messages.send(admin, "admin.pool-stock-updated",
                                ShopMessages.tag("pool", poolId), ShopMessages.tag("stock", Math.round(target)));
                    }
                    if (onDone != null) onDone.run();
                }
        );
    }

    // ==================== Item Detection & Slot Helpers ====================

    private record DetectedItem(@Nullable String provider, @Nullable String providerId, Material material, String defaultProductId) {}

    private static DetectedItem detectItemSpec(ItemStack item) {
        // 1. Unified CustomItemRegistry (CraftEngine / ItemsAdder / Nexo / Oraxen / AetherChests / AetherMinions / ...)
        String customId = CustomItemRegistry.identify(item);
        if (customId != null && !customId.isBlank()) {
            int colon = customId.indexOf(':');
            if (colon > 0) {
                String prov = customId.substring(0, colon);
                String id = customId.substring(colon + 1);
                return new DetectedItem(prov, id, item.getType(), id.replaceAll("[^a-zA-Z0-9_]", "_").toLowerCase(Locale.ROOT));
            }
        }
        // 2. Vanilla material
        String matName = item.getType().name().toLowerCase(Locale.ROOT);
        return new DetectedItem(null, null, item.getType(), matName);
    }

    private static int findNextFreeSlot(ShopDsl.ShopSpec shop) {
        Set<Integer> used = new HashSet<>();
        for (ShopDsl.ProductSpec p : shop.products().values()) used.add(p.slot());
        int maxSlot = Math.max(9, (shop.rows() - 1) * 9);
        for (int s = 0; s < maxSlot; s++) {
            if (!used.contains(s)) return s;
        }
        return 0;
    }

    private static String uniqueProductId(ShopDsl.ShopSpec shop, String base) {
        if (!shop.products().containsKey(base)) return base;
        for (int i = 2; i < 1000; i++) {
            String candidate = base + "_" + i;
            if (!shop.products().containsKey(candidate)) return candidate;
        }
        return base + "_" + System.currentTimeMillis();
    }

    private static double parsePositive(Object raw, double fallback) {
        if (raw == null) return fallback;
        try {
            double v = Double.parseDouble(String.valueOf(raw).trim());
            return Double.isFinite(v) && v >= 0.0 ? v : fallback;
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static long parseLong(Object raw, long fallback) {
        if (raw == null) return fallback;
        try {
            return Long.parseLong(String.valueOf(raw).trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
