package com.aether.shop.plugin.ui;

import com.aether.item.CustomItemRegistry;
import com.aether.shop.engine.pricing.LiquidityPool;
import com.aether.shop.engine.pricing.PricingCurve;
import com.aether.shop.plugin.config.ShopMessages;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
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
import java.util.Map;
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
    private final ShopDialogHost dialogs;
    private final Runnable onCatalogMutated;
    private final Set<UUID> editModeAdmins = ConcurrentHashMap.newKeySet();

    public AdminShopEditor(
            Plugin plugin,
            Path dataDir,
            MarketService market,
            ShopMessages messages,
            ShopDialogHost dialogs,
            Runnable onCatalogMutated
    ) {
        this.plugin = Objects.requireNonNull(plugin, "plugin");
        this.dataDir = Objects.requireNonNull(dataDir, "dataDir");
        this.market = Objects.requireNonNull(market, "market");
        this.dialogs = dialogs;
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
        dialogs.open(admin, "admin_create_shop", Map.of(), null, context -> {
                    var values = context.submission().values();
                    String rawId = String.valueOf(values.getOrDefault("shop_id", "")).trim()
                            .toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_\\-]", "_");
                    if (rawId.isBlank()) {
                        messages.send(admin, "admin.shop-id-empty");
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
                            admin.getScheduler().run(plugin, _ -> messages.send(
                                    admin, "admin.shop-create-failed", ShopMessages.tag("error", safeError(ex))), null);
                        }
                    });
                }
        );
    }

    public void deleteShop(Player admin, String shopId, @Nullable Runnable onDone) {
        dialogs.open(admin, "admin_delete_shop", Map.of("shop_id", shopId), null,
                _ -> Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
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
                        admin.getScheduler().run(plugin, _ -> messages.send(
                                admin, "admin.delete-failed", ShopMessages.tag("error", safeError(ex))), null);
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
            messages.send(admin, "admin.invalid-item");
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
                messages.send(admin, "admin.emc-not-ready");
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
                        dialogs.open(admin, "emc_cut", Map.of("item", sourceItem.asOne(), "item_id", itemKey,
                                "cut_count", incomingCuts.size(), "has_raw", rawEntry != null, "raw", rawKey == null ? "" : rawKey),
                                null, context -> {
                                    String actionId = context.variable("row.argument");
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
                String joinedDown = String.join(dialogs.raw(admin, "common.list-separator"), downstreamListed);
                dialogs.open(admin, "emc_demote", Map.of("item", sourceItem.asOne(), "downstream", joinedDown),
                        null, context -> openAddProductDialog(admin, shopId, sourceItem, onDone, cutConfirmed,
                                "demote".equals(context.submission().get("smelting", String.class)))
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

        List<com.aether.dialog.DialogRegistry.Option> modeOptions = new ArrayList<>();
        for (String poolId : market.catalog().pools().keySet()) {
            if (!poolId.startsWith("inline:") && !demote
                    && (!atomShop || emc.graph().atoms().values().stream().noneMatch(atom -> atom.pool().equals(poolId)))) {
                modeOptions.add(new com.aether.dialog.DialogRegistry.Option(
                        "POOL:" + poolId,
                        dialogs.render(admin, "ui-dialogs.admin-add-product.bind-pool", ShopMessages.tag("pool", poolId)),
                        false));
            }
        }
        var subtitle = net.kyori.adventure.text.Component.text()
                .append(dialogs.render(admin, "ui-dialogs.admin-add-product.subtitle-base"));
        if (atomShop && finalPreviewUnlocks > 0) {
            subtitle.append(net.kyori.adventure.text.Component.newline())
                    .append(dialogs.render(admin, "ui-dialogs.admin-add-product.subtitle-unlock",
                            ShopMessages.tag("count", finalPreviewUnlocks)));
        }
        if (atomShop && !sccSiblings.isEmpty()) {
            subtitle.append(net.kyori.adventure.text.Component.newline())
                    .append(dialogs.render(admin, "ui-dialogs.admin-add-product.subtitle-scc",
                            ShopMessages.tag("siblings", String.join(dialogs.raw(admin, "common.list-separator"), sccSiblings))));
        }

        String provider = detected.provider() != null ? detected.provider() + ":" + detected.providerId() : detected.material().name();
        dialogs.open(admin, "admin_add_product", Map.of("shop_id", shopId, "source_item", preview,
                "product_id", suggestedId, "slot", suggestedSlot, "pricing_options", new ShopDialogHost.DialogOptions(modeOptions),
                "provider", provider, "subtitle", subtitle.build()), null,
                context -> {
                    var values = context.submission().values();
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
                    final Locale adminLocale = messages.resolveLocale(admin);

                    Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
                        try {
                            if (atomShop && market.emc() != emc) {
                                throw new IllegalStateException(messages.raw(adminLocale, "admin.emc-catalog-updated", "admin.emc-catalog-updated"));
                            }
                            if (atomShop && market.configuredCatalog().findProduct(shopId, finalProdId) != null) {
                                throw new IllegalArgumentException(messages.raw(adminLocale, "admin.product-id-exists", "admin.product-id-exists"));
                            }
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
                                    messages.send(admin, "admin.emc-atom-added",
                                            ShopMessages.tag("item", itemKey),
                                            ShopMessages.tag("count", finalPreviewUnlocks));
                                }
                                if (onDone != null) onDone.run();
                            }, null);
                        } catch (Exception ex) {
                            admin.getScheduler().run(plugin, _ -> messages.send(
                                    admin, "admin.add-failed", ShopMessages.tag("error", safeError(ex))), null);
                        }
                    });
                }
        );
    }

    private void showRejectedDerivedDialog(
            Player admin, String shopId, ItemStack sourceItem, String itemKey,
            com.aether.shop.engine.emc.AtomEligibilityValidator.Result eligibility,
            com.aether.shop.plugin.emc.EmcCatalog emc, @Nullable Runnable onDone) {
        var body = net.kyori.adventure.text.Component.text()
                .append(dialogs.render(admin, "ui-dialogs.emc-rejected.header"));
        if (!eligibility.sccSiblings().isEmpty()
                && eligibility.sccSiblings().stream().anyMatch(emc.graph().atoms()::containsKey)) {
            String anchor = eligibility.sccSiblings().stream().filter(emc.graph().atoms()::containsKey).findFirst().orElse("");
            body.append(net.kyori.adventure.text.Component.newline())
                    .append(dialogs.render(admin, "ui-dialogs.emc-rejected.scc-note", ShopMessages.tag("anchor", anchor)));
        } else if (eligibility.dependencyTree() != null) {
            body.append(net.kyori.adventure.text.Component.newline())
                    .append(dialogs.render(admin, "ui-dialogs.emc-rejected.dep-tree"));
            formatTree(eligibility.dependencyTree(), "", body, new int[]{10}, admin);
        }
        List<String> clickableMissing = eligibility.missingRootAtoms().stream()
                .filter(k -> emc.items().containsKey(k)).limit(3).toList();
        var quick = java.util.stream.IntStream.range(0, clickableMissing.size())
                .mapToObj(index -> Map.<String, Object>of("id", "add_" + index, "item", clickableMissing.get(index))).toList();
        dialogs.open(admin, "emc_rejected", Map.of("item", sourceItem.asOne(), "item_id", itemKey,
                "details", body.build(), "buttons", new ShopDialogHost.DialogRows(quick)),
                null, context -> {
                    String actionId = context.variable("row.argument");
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

    private void formatTree(com.aether.shop.engine.emc.AtomEligibilityValidator.DependencyNode node,
                            String indent, net.kyori.adventure.text.TextComponent.Builder out, int[] budget, Player admin) {
        if (budget[0]-- <= 0) return;
        String badgeKey = node.listed() ? "ui-dialogs.emc-rejected.badge-listed"
                : (node.derived() ? "ui-dialogs.emc-rejected.badge-derived"
                : (node.cuttableSmelting() ? "ui-dialogs.emc-rejected.badge-cuttable" : "ui-dialogs.emc-rejected.badge-unlisted"));
        out.append(net.kyori.adventure.text.Component.newline())
                .append(net.kyori.adventure.text.Component.text(indent + "· ", net.kyori.adventure.text.format.NamedTextColor.DARK_GRAY))
                .append(dialogs.render(admin, badgeKey))
                .append(net.kyori.adventure.text.Component.text(" " + node.item(), net.kyori.adventure.text.format.NamedTextColor.WHITE));
        for (var child : node.children()) {
            formatTree(child, indent + "  ", out, budget, admin);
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
                admin.getScheduler().run(plugin, _ -> messages.send(
                        admin, "admin.remove-failed", ShopMessages.tag("error", safeError(ex))), null);
            }
        });
    }

    public void openMoveSlotDialog(Player admin, ShopDsl.ProductSpec prod, @Nullable Runnable onDone) {
        dialogs.open(admin, "admin_move_slot", Map.of("item", prod.displayItem().createStack(),
                "product_id", prod.productId(), "slot", prod.slot()), null, context -> {
                    int nextSlot = Math.toIntExact(context.submission().require("slot", Long.class));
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
                            admin.getScheduler().run(plugin, _ -> messages.send(
                                    admin, "admin.move-failed", ShopMessages.tag("error", safeError(ex))), null);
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

        String curveType = switch (currentCurve) {
            case "LOGISTICSIGMOID" -> "LOGISTIC_SIGMOID";
            case "HYPERBOLIC" -> "HYPERBOLIC";
            case "PLAYERSCALED" -> "PLAYER_SCALED";
            case "FLAT" -> "FLAT";
            default -> "EXPONENTIAL_AMM";
        };
        var vars = new java.util.HashMap<String, Object>(Map.of("pool", poolId, "curve", curveType,
                "base", initBase, "min", initMin, "max", initMax, "median", spec.baseMedian(),
                "spread", spec.spreadRate(), "reversion", spec.surplusHalfLifeSec() < 1e8,
                "inline", isInline, "has_product", previewProduct != null));
        if (previewProduct != null) vars.put("item", previewProduct.displayItem().createStack());
        dialogs.open(admin, "admin_pool", vars, null, context -> {
                    String actionId = context.variable("row.argument");
                    var values = context.submission().values();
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
                            admin.getScheduler().run(plugin, _ -> messages.send(
                                    admin, "admin.pool-saved", ShopMessages.tag("pool", poolId)), null);
                        } catch (Exception ex) {
                            admin.getScheduler().run(plugin, _ -> messages.send(
                                    admin, "admin.save-failed", ShopMessages.tag("error", safeError(ex))), null);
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
        var vars = Map.ofEntries(Map.entry("item", prod.displayItem().createStack()), Map.entry("product_id", prod.qualifiedId()),
                Map.entry("slot", prod.slot()), Map.entry("p_buy", prod.limits().player().maxBuy()),
                Map.entry("p_sell", prod.limits().player().maxSell()), Map.entry("s_buy", prod.limits().server().maxBuy()),
                Map.entry("can_buy", prod.canBuy()), Map.entry("can_sell", prod.canSell()), Map.entry("give_item", prod.giveItem()),
                Map.entry("on_buy", String.join("; ", prod.onBuyRaw())), Map.entry("on_sell", String.join("; ", prod.onSellRaw())));
        dialogs.open(admin, "admin_product", vars, null, context -> {
            var values = context.submission().values();
            Bukkit.getAsyncScheduler().runNow(plugin, _ -> {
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
                        admin.getScheduler().run(plugin, _ -> messages.send(
                                admin, "admin.product-updated", ShopMessages.tag("id", prod.qualifiedId())), null);
                    } catch (Exception ex) {
                        admin.getScheduler().run(plugin, _ -> messages.send(
                                admin, "admin.save-failed", ShopMessages.tag("error", safeError(ex))), null);
                    }
                });
        });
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
        String defaultLabel = dialogs.raw(admin, "ui-dialogs.admin-promo.default-label");
        dialogs.open(admin, "admin_promo", Map.of("pool", poolId, "pct", curPct,
                "label", (cur == null || cur.label() == null || cur.label().isBlank()) ? defaultLabel : cur.label()), null, context -> {
                    String actionId = context.variable("row.argument");
                    var values = context.submission().values();
                    if ("clear".equals(actionId)) {
                        market.clearPoolPromotion(poolId);
                        messages.send(admin, "promo.cleared", ShopMessages.tag("pool", poolId));
                    } else {
                        double pct = Math.clamp(parsePositive(values.get("pct"), 0.0), 0.0, 80.0);
                        long hours = Math.max(0L, parseLong(values.get("hours"), 4L));
                        String label = String.valueOf(values.getOrDefault("label", defaultLabel));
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
        dialogs.open(admin, "admin_stock", Map.of("pool", poolId, "stock", Math.round(cur), "median", Math.round(med)),
                null, context -> {
                    String actionId = context.variable("row.argument");
                    var values = context.submission().values();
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

    private static String safeError(Throwable ex) {
        return ex.getMessage() != null ? ex.getMessage() : ex.getClass().getSimpleName();
    }
}
