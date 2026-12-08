package com.aether.shop.plugin;

import com.aether.economy.ledger.AccountId;
import com.aether.economy.ledger.CurrencyId;
import com.aether.economy.ledger.CurrencyRegistry;
import com.aether.economy.ledger.CurrencySpec;
import com.aether.economy.ledger.EconomyError;
import com.aether.economy.ledger.EconomyLedgerService;
import com.aether.economy.ledger.ExpenseRequest;
import com.aether.economy.ledger.FundingPolicy;
import com.aether.economy.ledger.IncomeRequest;
import com.aether.economy.ledger.IslandRoutingPolicyProvider;
import com.aether.economy.ledger.LedgerLeg;
import com.aether.economy.ledger.MacroSnapshot;
import com.aether.economy.ledger.MultiLegTransfer;
import com.aether.economy.ledger.RoutedTransferReceipt;
import com.aether.economy.ledger.TransferReceipt;
import com.aether.economy.ledger.TxChannel;
import com.aether.item.ItemSignature;
import com.aether.loop.ShardedEventLoopGroup;
import com.aether.runtime.tx.TransactionGate;
import com.aether.shop.engine.emc.RecipeGraphEngine.Input;
import com.aether.shop.engine.emc.RecipeGraphEngine.Recipe;
import com.aether.shop.plugin.emc.BukkitRecipeScanner.Scan;
import com.aether.shop.plugin.emc.BukkitRecipeScanner;
import org.bukkit.configuration.file.YamlConfiguration;
import com.aether.shop.plugin.auction.AuctionHouseService;
import com.aether.shop.plugin.config.ShopPluginConfig;
import com.aether.shop.plugin.dsl.ShopDsl;
import com.aether.shop.plugin.market.MarketService;
import com.aether.shop.plugin.orders.BuyOrderService;
import com.aether.shop.plugin.progression.RuleBasedProgressionProvider;
import com.aether.shop.plugin.pshop.PlayerShopService;
import com.aether.shop.plugin.storage.EscrowService;
import com.aether.shop.plugin.storage.ShopDatabase;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end integration tests for AetherShop :plugin backed by real SQLite WAL ({@link ShopDatabase})
 * and a strict zero-sum atomic {@link EconomyLedgerService} test ledger.
 */
class ShopPluginTest {

    private static final List<String> RESOURCES = List.of(
            "config.yml",
            "settings/liquidity_pools.yml",
            "settings/contracts.yml",
            "settings/emc_overrides.yml",
            "templates/progressive_sell.yml",
            "shops/demo_minerals.yml",
            "shops/demo_black_market.yml"
    );

    private static final byte[] DUMMY_ITEM_BYTES = "AETHER_TEST_DIAMOND_BYTES".getBytes(StandardCharsets.UTF_8);

    private static void copyShippedResources(Path dir) throws Exception {
        for (String rel : RESOURCES) {
            Path dst = dir.resolve(rel);
            Files.createDirectories(dst.getParent());
            try (InputStream in = ShopPluginTest.class.getClassLoader().getResourceAsStream(rel)) {
                assertNotNull(in, "Missing shipped default resource: " + rel);
                Files.copy(in, dst);
            }
        }
    }

    @Test
    void shippedSkeletonConfigsLoadWithZeroDiagnosticsAndTemplatesResolved(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        assertEquals("coins", cfg.defaultCurrency());
        assertTrue(cfg.emc().enabled());

        InMemoryLedger ledger = new InMemoryLedger();
        ShopDsl.ShopCatalog catalog = ShopDsl.loadAll(
                dir, ledger.currencies(), cfg.channelPolicies(), cfg.defaultCurrency(), null
        );
        assertTrue(catalog.diagnostics().isEmpty(), "Unexpected diagnostics: " + catalog.diagnostics());
        assertTrue(catalog.pools().containsKey("mineral_diamond"));
        assertTrue(catalog.pools().containsKey("bulk_cobble"));
        assertTrue(catalog.templates().containsKey("progressive_sell"));
        assertNotNull(catalog.shops().get("demo_minerals"));
        assertNotNull(catalog.shops().get("demo_black_market"));
        assertNotNull(catalog.contracts());
        assertFalse(catalog.contracts().candidates().isEmpty());

        var diamond = catalog.findProduct("demo_minerals", "diamond");
        assertNotNull(diamond);
        assertEquals("mineral_diamond", diamond.liquidityPoolId());
        assertNotNull(diamond.sellSchedule(), "Template progressive_sell should attach ProgressiveSellSchedule");

        // Verify per-product inline exclusive value curve (PLAYER_SCALED + per-pool channel-policies override!)
        var emerald = catalog.findProduct("demo_minerals", "emerald");
        assertNotNull(emerald);
        assertEquals("inline:demo_minerals:emerald", emerald.liquidityPoolId());
        var emeraldPool = catalog.pools().get("inline:demo_minerals:emerald");
        assertNotNull(emeraldPool, "Inline pricing section must synthesize dedicated LiquidityPool");
        assertInstanceOf(com.aether.shop.engine.pricing.PricingCurve.PlayerScaled.class, emeraldPool.spec().curve());
        assertEquals(0.20, emeraldPool.spec().channelPolicies().get(TxChannel.MINION_AUTO).extraTaxRate(), 1e-6);

        var mineralsShop = catalog.shops().get("demo_minerals");
        assertEquals(6, mineralsShop.rows());
        assertEquals(org.bukkit.Material.DIAMOND_PICKAXE, mineralsShop.iconMaterial());
        assertEquals(10, mineralsShop.sortOrder());

        var blackMarket = catalog.shops().get("demo_black_market");
        assertFalse(blackMarket.rotations().isEmpty(), "Black market should define embedded rotation pools");
        var dragonUnlock = catalog.findProduct("demo_black_market", "dragon_pet_unlock");
        assertNotNull(dragonUnlock);
        assertFalse(dragonUnlock.giveItem(), "Decoupled pet unlock must use give-item: false + console command");
        assertFalse(dragonUnlock.onBuyActions().isEmpty());
        var minionT3 = catalog.findProduct("demo_black_market", "miner_minion_t3");
        assertNotNull(minionT3);
        assertTrue(minionT3.onBuyActions().instructionCount() >= 3, "Nested chance:20% block must compile into ReactionPlan bytecode");
    }

    @Test
    void allElevenDeclarativeMenusAndLangValidateWithZeroErrors(@TempDir Path dir) throws Exception {
        com.aether.config.core.ResourceProvider provider = path -> ShopPluginTest.class.getClassLoader().getResourceAsStream(path);
        var cm = com.aether.shop.plugin.config.ShopMessages.createConfigManager();
        var messages = new com.aether.shop.plugin.config.ShopMessages(cm, dir, provider, "zh_CN");
        assertFalse(messages.raw("ui-menus.hub.title", "").isBlank());
        assertFalse(messages.raw("hologram.shop-lines", "").isBlank());

        var registry = new com.aether.gui.menu.MenuRegistry();
        registry.bindMessages(messages.bundle());
        com.aether.shop.plugin.ui.ShopMenus.registerForValidation(registry);

        var loader = new com.aether.gui.menu.MenuDirectoryLoader(
                dir.resolve("menus"), cm, registry, provider, com.aether.shop.plugin.ui.ShopMenus.DEFAULT_MENU_RESOURCES
        );
        var report = loader.loadAll(true);
        assertTrue(report.errors().isEmpty(), "Declarative menu parse errors: " + report.errors());
        assertEquals(11, report.menuIds().size(), "Expected all 11 declarative menus to load");

        var lint = registry.validateMenus();
        assertTrue(lint.isEmpty(), "Declarative menu lint warnings/errors: " + lint);
    }

    @Test
    void promotionsStockInterventionSparklineAndMaxSellSolverWork(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        InMemoryLedger ledger = new InMemoryLedger();
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());
        try (ShopDatabase db = new ShopDatabase(dir)) {
            MarketService market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);
            long now = System.currentTimeMillis();
            var pool = market.pool("mineral_diamond");
            assertNotNull(pool);
            long baseBuy = pool.unitBuyMinor(1.0, 2, now);

            // Apply 30% buy promo -> buy drops, AND sell stays strictly below discounted buy!
            assertTrue(market.setPoolPromotion("mineral_diamond", 0.30, 60_000L, "大促"));
            long promoBuy = pool.unitBuyMinor(1.0, 2, now);
            long promoSell = pool.unitSellMinor(1.0, 2, now);
            assertTrue(promoBuy < baseBuy, "Promotion must discount buy price");
            assertTrue(promoSell < promoBuy, "Anti-arbitrage invariant: sell must stay strictly below promo buy");
            market.clearPoolPromotion("mineral_diamond");

            // Admin stock intervention -> lower stock raises buy price
            assertTrue(market.setPoolStock("mineral_diamond", 500.0));
            assertTrue(market.pool("mineral_diamond").unitBuyMinor(1.0, 2, System.currentTimeMillis()) > baseBuy);

            // Sparkline & MaxSellSolver
            assertFalse(market.renderSparkline("mineral_diamond", 24).isBlank());
            var diamond = market.catalog().findProduct("demo_minerals", "diamond");
            assertEquals(100, market.solveMaxSellable(UUID.randomUUID(), diamond, 100, System.currentTimeMillis()));
        }
    }

    @Test
    void escrowPersistsAcrossDatabaseRestart(@TempDir Path dir) throws Exception {
        UUID player = UUID.randomUUID();
        UUID itemEscrowId;
        UUID moneyEscrowId;
        try (ShopDatabase db = new ShopDatabase(dir)) {
            EscrowService escrow = new EscrowService(db);
            itemEscrowId = escrow.depositItemBytes(player, DUMMY_ITEM_BYTES, 64, "TEST_ITEM");
            moneyEscrowId = escrow.depositCurrency(player, "coins", 50_000L, "TEST_CURRENCY");
            assertEquals(2, escrow.pendingCount(player));
        }

        // Reopen database fresh -> verify full SQLite WAL durability
        try (ShopDatabase db2 = new ShopDatabase(dir)) {
            EscrowService escrow2 = new EscrowService(db2);
            assertEquals(2, escrow2.pendingCount(player));
            var rows = escrow2.pendingFor(player);
            assertTrue(rows.stream().anyMatch(r -> r.escrowId().equals(itemEscrowId) && r.itemQty() == 64));
            assertTrue(rows.stream().anyMatch(r -> r.escrowId().equals(moneyEscrowId) && r.amountMinor() == 50_000L));
        }
    }

    @Test
    void marketServicePublishesDerivedAndRollsContracts(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        ShopPluginConfig cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        InMemoryLedger ledger = new InMemoryLedger();
        RuleBasedProgressionProvider progression = new RuleBasedProgressionProvider(cfg.progressionPhases());

        try (ShopDatabase db = new ShopDatabase(dir)) {
            MarketService market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);

            assertFalse(market.activeRotations().isEmpty(), "Black market rotation should initialize");
            assertFalse(market.activeContracts().isEmpty(), "Demand contracts should roll on startup");

            var base = market.configuredCatalog();
            var diamond = base.findProduct("demo_minerals", "diamond");
            var block = new ShopDsl.ItemEntry(null, null, org.bukkit.Material.DIAMOND_BLOCK, null, 1,
                    ItemSignature.MatchPolicy.CUSTOM_ID, 1);
            var recipe = new Recipe("minecraft:diamond_block", "minecraft:diamond_block", 1,
                    List.of(new Input(9, List.of(BukkitRecipeScanner.itemKey(diamond.displayItem())))),
                    Map.of(), false, true, 0, "decor", "");
            var scan = new Scan(List.of(recipe), Map.of(recipe.output(), block), 123L, List.of());
            market.publishEmc(base, market.buildEmc(base, scan, cfg, new YamlConfiguration()));
            var derived = market.catalog().findProduct("emc", recipe.output());
            assertNotNull(derived);
            assertEquals(diamond.buyConditionRaw(), derived.buyConditionRaw());
            assertEquals(9.0, market.composition(derived, System.currentTimeMillis()).units().get("mineral_diamond"));
            assertTrue(market.worthByMaterialKey().containsKey("minecraft:diamond_block"));
            assertEquals(123L, market.emc().fingerprint());

            // Sample active players & flush dirty pool state to SQLite
            market.sampleActivePlayers(60, System.currentTimeMillis());
            market.flushDirtyState();
            assertTrue(market.pool("mineral_diamond").emaActivePlayers() > 0.0);
        }
    }

    @Test
    void smeltingDemotionTransfersStockOnceAndRemovesOldPool(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        Files.writeString(dir.resolve("shops/demo_minerals.yml"), """

                  raw_iron:
                    item: { material: RAW_IRON }
                    pricing: { currency: coins, curve: FLAT, buy-value: 18, sell-value: 15, median: 2000 }
                    can-buy: true
                    can-sell: true
                """, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);
        var cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        var ledger = new InMemoryLedger();
        var progression = new RuleBasedProgressionProvider(cfg.progressionPhases());
        String oldPool = "inline:demo_minerals:iron_ingot";
        String newPool = "inline:demo_minerals:raw_iron";
        var iron = "minecraft:iron_ingot";
        var raw = "minecraft:raw_iron";
        var ore = new Recipe("minecraft:iron_from_raw", iron, 1, List.of(new Input(1, List.of(raw))),
                Map.of(), true, true, 0, "tools", "");
        var item = new ShopDsl.ItemEntry(null, null, org.bukkit.Material.IRON_INGOT, null, 1,
                ItemSignature.MatchPolicy.CUSTOM_ID, 1);
        var complete = new Scan(List.of(ore), Map.of(iron, item), 2L, List.of());
        var overrides = new YamlConfiguration();
        overrides.set("demoted-atoms." + iron, raw);
        double after;
        try (ShopDatabase db = new ShopDatabase(dir)) {
            var market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);
            var base = market.configuredCatalog();
            var sealed = new Scan(List.of(), Map.of(iron, item), 1L, List.of(ore));
            market.publishEmc(base, market.buildEmc(base, sealed, cfg, new YamlConfiguration()));
            assertNotNull(market.catalog().findProduct("demo_minerals", "iron_ingot"));
            assertTrue(market.setPoolStock(oldPool, 2040));
            market.publishEmc(base, market.buildEmc(base, complete, cfg, overrides));
            assertNull(market.pool(oldPool));
            assertNotNull(market.catalog().findProduct("emc", iron));
            after = market.pool(newPool).rawStock();
            assertEquals(2040, after, 0.1);
            market.publishEmc(base, market.buildEmc(base, complete, cfg, overrides));
            assertEquals(after, market.pool(newPool).rawStock(), 0.001);
            market.flushDirtyState();
        }
        try (ShopDatabase db = new ShopDatabase(dir)) {
            var market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);
            var base = market.configuredCatalog();
            market.publishEmc(base, market.buildEmc(base, complete, cfg, overrides));
            assertNull(market.pool(oldPool));
            assertEquals(after, market.pool(newPool).rawStock(), 0.1);
        }
    }

    @Test
    void fixedRecipeQuotesSeparateCurrencyLegs(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        Path shop = dir.resolve("shops/demo_minerals.yml");
        Files.writeString(shop, Files.readString(shop).replace("currency: coins, curve: EXPONENTIAL_AMM, base-value: 18",
                "currency: stardust, curve: EXPONENTIAL_AMM, base-value: 18"));
        var cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        var ledger = new InMemoryLedger();
        var progression = new RuleBasedProgressionProvider(cfg.progressionPhases());
        try (ShopDatabase db = new ShopDatabase(dir)) {
            var market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);
            var base = market.configuredCatalog();
            var key = "minecraft:piston";
            var item = new ShopDsl.ItemEntry(null, null, org.bukkit.Material.PISTON, null, 1,
                    ItemSignature.MatchPolicy.CUSTOM_ID, 1);
            var recipe = new Recipe("minecraft:piston", key, 1,
                    List.of(new Input(1, List.of("minecraft:iron_ingot")), new Input(2, List.of("minecraft:oak_log"))),
                    Map.of(), false, true, 0, "redstone", "");
            market.publishEmc(base, market.buildEmc(base, new Scan(List.of(recipe), Map.of(key, item), 1, List.of()),
                    cfg, new YamlConfiguration()));
            var product = market.catalog().findProduct("emc", key);
            assertNotNull(product);
            var side = com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY;
            var quote = market.quoteProduct(product, side, TxChannel.MANUAL_GUI, null, null, 1, true);
            assertEquals(1, quote.lines().size());
            assertEquals(java.util.Set.of("coins", "stardust"), quote.currencyTotals().keySet().stream()
                    .map(CurrencyId::key).collect(java.util.stream.Collectors.toSet()));
        }
    }

    @Test
    void lateCustomRecipeHotSwapPopulatesCustomCategoryAndNettyWorthByCustomId(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        var cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        var ledger = new InMemoryLedger();
        var progression = new RuleBasedProgressionProvider(cfg.progressionPhases());
        try (ShopDatabase db = new ShopDatabase(dir)) {
            var market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);
            var base = market.configuredCatalog();
            // Initial boot scan before custom plugin registers late recipes
            market.publishEmc(base, market.buildEmc(base, new Scan(List.of(), Map.of(), 10L, List.of()),
                    cfg, new YamlConfiguration()));
            assertNull(market.catalog().findProduct("emc", "craftengine:ruby_blade"));
            assertFalse(market.worthByCustomId().containsKey("craftengine:ruby_blade"));

            // Late custom recipe arrives 40 ticks later (e.g. CraftEngine / Craftorithm)
            var rubyBladeEntry = new ShopDsl.ItemEntry("craftengine", "ruby_blade", org.bukkit.Material.DIAMOND_SWORD,
                    null, 1, ItemSignature.MatchPolicy.CUSTOM_ID, 1);
            var lateRecipe = new Recipe("craftengine:ruby_blade", "craftengine:ruby_blade", 1,
                    List.of(new Input(2, List.of("minecraft:diamond")), new Input(1, List.of("minecraft:oak_log"))),
                    Map.of(), false, true, 0, "custom", "");
            var lateScan = new Scan(List.of(lateRecipe), Map.of("craftengine:ruby_blade", rubyBladeEntry),
                    lateRecipe.contentFingerprint(), List.of());
            market.publishEmc(base, market.buildEmc(base, lateScan, cfg, new YamlConfiguration()));

            assertNotEquals(10L, market.emc().fingerprint());
            assertNotNull(market.catalog().findProduct("emc", "craftengine:ruby_blade"));
            assertEquals("custom", market.emc().categories().get("craftengine:ruby_blade"));
            assertTrue(market.worthByCustomId().containsKey("craftengine:ruby_blade"),
                    "Netty worthByCustomId must expose full provider:id custom key");
            assertTrue(market.worthByCustomId().containsKey("ruby_blade"),
                    "Netty worthByCustomId must expose bare custom id");
            assertTrue(market.worthByCustomId().get("craftengine:ruby_blade").unitSellMinor() > 0L);
        }
    }

    @Test
    void derivedSellEnforcesInheritedProgressiveScheduleAndUpdatesAtomicPoolsAndWorth(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        var cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        var ledger = new InMemoryLedger();
        var progression = new RuleBasedProgressionProvider(cfg.progressionPhases());
        UUID player = UUID.randomUUID();
        try (ShopDatabase db = new ShopDatabase(dir)) {
            var market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, null);
            var base = market.configuredCatalog();
            var blockEntry = new ShopDsl.ItemEntry(null, null, org.bukkit.Material.DIAMOND_BLOCK, null, 1,
                    ItemSignature.MatchPolicy.CUSTOM_ID, 1);
            var recipe = new Recipe("minecraft:diamond_block", "minecraft:diamond_block", 1,
                    List.of(new Input(9, List.of("minecraft:diamond"))), Map.of(), false, true, 0, "decor", "");
            var scan = new Scan(List.of(recipe), Map.of(recipe.output(), blockEntry), recipe.contentFingerprint(), List.of());
            market.publishEmc(base, market.buildEmc(base, scan, cfg, new YamlConfiguration()));

            var derived = market.catalog().findProduct("emc", "minecraft:diamond_block");
            assertNotNull(derived);
            assertNotNull(derived.sellSchedule(), "Derived product must inherit ProgressiveSellSchedule from diamond atom");

            long now = System.currentTimeMillis();
            double stockBefore = market.pool("mineral_diamond").rawStock();
            long worthBefore = market.worthByMaterialKey().get("minecraft:diamond_block").unitSellMinor();
            // Seed daily_sell_income at 49,900.00 coins (just 100 coins below soft-cap bracket!)
            market.setCustomVar(player.toString(), "daily_sell_income", 4_990_000.0, now + 86_400_000L);

            var quote = market.quoteProduct(derived, com.aether.economy.pricing.PricingEngineSPI.TradeSide.SELL,
                    TxChannel.MANUAL_GUI, player, null, 10, false);
            assertEquals(1, quote.lines().size());
            var line = quote.lines().getFirst();
            assertTrue(line.netMinor() < line.grossMinor(), "Derived SELL must obey progressive soft-cap decay!");
            assertNotNull(line.overflowCurrency(), "Overflow past 50k threshold must pay secondary currency (stardust)");
            assertTrue(line.overflowMinor() > 0L);

            long epochBefore = market.marketEpoch();
            market.commitTrade(new com.aether.economy.pricing.PricingEngineSPI.TradeCommit(
                    quote.quoteId(), com.aether.economy.pricing.PricingEngineSPI.TradeSide.SELL,
                    TxChannel.MANUAL_GUI, player,
                    List.of(new com.aether.economy.pricing.PricingEngineSPI.CommittedLine(
                            line.productOrPoolKey(), 10, line.grossMinor(), line.netMinor(),
                            line.overflowCurrency(), line.overflowMinor()))
            ));
            assertTrue(market.marketEpoch() > epochBefore);
            assertEquals(stockBefore + 90.0, market.pool("mineral_diamond").rawStock(), 0.05);
            assertEquals(90L, market.pool("mineral_diamond").volSell24h());
            assertTrue(market.getCustomVar(player.toString(), "daily_sell_income", System.currentTimeMillis()) > 4_990_000.0,
                    "Derived SELL must increment personal daily_sell_income");
            long worthAfter = market.worthByMaterialKey().get("minecraft:diamond_block").unitSellMinor();
            assertTrue(worthAfter < worthBefore, "Incremental worth snapshot must lower derived sell hint after large sell");

            // Owner override can-sell: false blocks selling while keeping buy enabled
            var overrides = new YamlConfiguration();
            overrides.options().pathSeparator((char) 31);
            overrides.set(com.aether.shop.plugin.emc.EmcOverridesStore.path("derived-overrides", "minecraft:diamond_block", "can-sell"), false);
            market.publishEmc(base, market.buildEmc(base, scan, cfg, overrides));
            var blockedSell = market.catalog().findProduct("emc", "minecraft:diamond_block");
            assertNotNull(blockedSell);
            assertTrue(blockedSell.canBuy());
            assertFalse(blockedSell.canSell());
        }
    }

    @Test
    void virtualCommandProductReactionPlanChanceReturnAndScopedRegistryWork(@TempDir Path dir) throws Exception {
        copyShippedResources(dir);
        Files.writeString(dir.resolve("shops/demo_minerals.yml"), """

                  vip_crate_keys:
                    slot: 20
                    item: { material: NETHER_STAR, display-name: "<gold>抽奖钥匙礼包" }
                    give-item: false
                    can-buy: true
                    buy-costs:
                      mode: ALL
                      entries:
                        - { currency: coins, amount: "250" }
                    conditions:
                      buy: ["oneblock_phase_order >= 1"]
                    on-buy:
                      - "test-capture: give {shop_id}:{product_id} qty={amount} price={price_raw} cur={currency}"
                      - condition: "{amount} >= 3"
                        actions:
                          - "test-capture: bulk_bonus"
                          - condition: "chance:100%"
                            actions:
                              - "test-capture: lucky_hit"
                            deny:
                              - "test-capture: impossible"
                        deny:
                          - "test-capture: single_buy"
                          - "return"
                      - condition: "chance:0%"
                        actions:
                          - "test-capture: never_runs"
                        deny:
                          - "test-capture: after_branch"

                  free_daily_kit:
                    slot: 21
                    item: { material: CHEST, display-name: "<aqua>每日免费补给" }
                    give-item: false
                    can-buy: true
                    on-buy:
                      - "test-capture: free_claim"
                """, StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.APPEND);

        // Verify core registry is immutable and domain registries stay isolated
        assertThrows(UnsupportedOperationException.class,
                () -> com.aether.action.Action.Registry.core().registerPrefix("leak", (c, p) -> {}));

        List<String> captured = new java.util.ArrayList<>();
        var cfg = ShopPluginConfig.load(dir.resolve("config.yml"));
        var ledger = new InMemoryLedger();
        var progression = new RuleBasedProgressionProvider(cfg.progressionPhases());
        var messages = com.aether.shop.plugin.config.ShopMessages.inMemory(Map.of("shop.buy-success", "<green>OK"));
        try (ShopDatabase db = new ShopDatabase(dir)) {
            MarketService[] marketRef = new MarketService[1];
            com.aether.action.Action.Registry shopActions = com.aether.shop.plugin.tx.ShopActionRegistry.create(
                    () -> marketRef[0], () -> null);
            shopActions.registerPrefix("test-capture", (ctx, payload) -> captured.add(payload));
            // Sibling registry must NOT see AetherShop's domain prefixes!
            com.aether.action.Action.Registry siblingActions = com.aether.action.Action.Registry.core().child();
            assertSame(com.aether.action.Action.NOOP, siblingActions.compile("open-shop: demo_minerals"));
            assertSame(com.aether.action.Action.NOOP, siblingActions.compile("shop-var: set k 1"));
            assertSame(com.aether.action.Action.NOOP, siblingActions.compile("test-capture: leaked"));
            assertNotSame(com.aether.action.Action.NOOP, shopActions.compile("open-shop: demo_minerals"));

            var market = new MarketService(dir, db, cfg, () -> ledger, () -> progression, null, shopActions, null);
            marketRef[0] = market;
            var escrow = new EscrowService(db);
            try (var pipeline = new com.aether.shop.plugin.tx.TransactionPipeline(null, market, escrow, messages, () -> ledger)) {
                var base = market.configuredCatalog();
                // Virtual products stay in their shop, never register as EMC atoms, and never match physical Nether Stars
                market.publishEmc(base, market.buildEmc(base, new Scan(List.of(), Map.of(), 99L, List.of()),
                        cfg, new YamlConfiguration()));
                var vip = market.catalog().findProduct("demo_minerals", "vip_crate_keys");
                assertNotNull(vip);
                assertFalse(vip.giveItem());
                assertTrue(vip.canBuy());
                assertFalse(vip.canSell());
                assertFalse(market.catalog().byPlainMaterial().containsKey(org.bukkit.Material.NETHER_STAR),
                        "Virtual give-item:false product must not pollute physical material lookup");
                assertFalse(market.emc().graph().atoms().containsKey("minecraft:nether_star"),
                        "Virtual give-item:false product must not enter EMC atom graph");

                // Free claimable command product quotes with 0 minor instead of null
                var freeKit = market.catalog().findProduct("demo_minerals", "free_daily_kit");
                assertNotNull(freeKit);
                var freeQuote = pipeline.quoteServerProduct(freeKit, com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY,
                        TxChannel.MANUAL_GUI, UUID.randomUUID(), 1, true);
                assertNotNull(freeQuote);
                assertEquals(0L, freeQuote.netMinor());

                // Bare-variable condition: fails at phase 0, passes at phase 1!
                var phase0 = new com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot("start", 0, 0L, Set.of(), 1.0);
                var phase1 = new com.aether.shop.api.progression.OneBlockProgressionProvider.ProgressionSnapshot("underground", 1, 100L, Set.of("underground"), 1.0);
                long now = System.currentTimeMillis();
                var ctx0 = pipeline.buildEvalContext(null, vip, phase0, now,
                        com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY, TxChannel.MANUAL_GUI, 3, null, 0);
                var ctx1 = pipeline.buildEvalContext(null, vip, phase1, now,
                        com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY, TxChannel.MANUAL_GUI, 3, null, 0);
                assertFalse(vip.buyConditions().getFirst().test(ctx0), "Phase 0 must fail oneblock_phase_order >= 1");
                assertTrue(vip.buyConditions().getFirst().test(ctx1), "Phase 1 must pass oneblock_phase_order >= 1");

                // Progressive sell lore-hint bare arithmetic expression (daily_sell_income >= 50000 * oneblock_quota_mult)
                var diamond = market.catalog().findProduct("demo_minerals", "diamond");
                assertNotNull(diamond);
                assertFalse(diamond.loreHints().isEmpty());
                var hintCond = diamond.loreHints().getFirst().compiledCondition();
                assertNotNull(hintCond);
                assertFalse(hintCond.test(com.aether.action.EvalContext.of(null, null,
                        Map.of("daily_sell_income", "40000.00", "oneblock_quota_mult", "1.0"))));
                assertTrue(hintCond.test(com.aether.action.EvalContext.of(null, null,
                        Map.of("daily_sell_income", "60000.00", "oneblock_quota_mult", "1.0"))));

                // Qty=3: enters outer actions -> nested chance:100% -> chance:0% deny!
                var quote3 = pipeline.quoteServerProduct(vip, com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY,
                        TxChannel.MANUAL_GUI, UUID.randomUUID(), 3, true);
                assertNotNull(quote3);
                assertEquals(75_000L, quote3.netMinor());
                var execCtx3 = pipeline.buildEvalContext(null, vip, phase1, now,
                        com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY, TxChannel.MANUAL_GUI, 3, quote3, 0);
                assertNotNull(execCtx3.resolveLangKey("shop.buy-success"), "EvalContext must resolve ShopMessages lang keys");
                vip.onBuyActions().execute(execCtx3);
                assertEquals(List.of(
                        "give demo_minerals:vip_crate_keys qty=3 price=750.00 cur=coins",
                        "bulk_bonus",
                        "lucky_hit",
                        "after_branch"
                ), captured);

                // Qty=1: enters deny branch and hits 'return', short-circuiting after_branch!
                captured.clear();
                var quote1 = pipeline.quoteServerProduct(vip, com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY,
                        TxChannel.MANUAL_GUI, UUID.randomUUID(), 1, true);
                assertNotNull(quote1);
                var execCtx1 = pipeline.buildEvalContext(null, vip, phase1, now,
                        com.aether.economy.pricing.PricingEngineSPI.TradeSide.BUY, TxChannel.MANUAL_GUI, 1, quote1, 0);
                vip.onBuyActions().execute(execCtx1);
                assertEquals(List.of(
                        "give demo_minerals:vip_crate_keys qty=1 price=250.00 cur=coins",
                        "single_buy"
                ), captured);
            }
        }
    }

    @Test
    void buyOrderBookMatchesHighestPriceFirstTaxesAndRefundsCancel(@TempDir Path dir) throws Exception {
        InMemoryLedger ledger = new InMemoryLedger();
        ShopPluginConfig cfg = ShopPluginConfig.defaults();
        UUID buyerLow = UUID.randomUUID();
        UUID buyerHigh = UUID.randomUUID();
        UUID seller = UUID.randomUUID();
        ledger.mintPlayer(buyerLow, "coins", 100_000L);
        ledger.mintPlayer(buyerHigh, "coins", 100_000L);

        ItemSignature sig = ItemSignature.forMaterial(org.bukkit.Material.DIAMOND);
        try (ShopDatabase db = new ShopDatabase(dir);
             TransactionGate gate = new TransactionGate();
             ShardedEventLoopGroup loops = new ShardedEventLoopGroup("ShopOrderTest", 1, null, null)) {
            loops.startAll();
            EscrowService escrow = new EscrowService(db);
            BuyOrderService bo = new BuyOrderService(db, escrow, gate, loops.primaryShard(), cfg, () -> ledger);

            var rLow = bo.createOrderFromBytes(buyerLow, sig.fastHash64(), sig.canonicalKey(),
                    DUMMY_ITEM_BYTES, "coins", 1_000L, 10, 3_600_000L, false);
            var rHigh = bo.createOrderFromBytes(buyerHigh, sig.fastHash64(), sig.canonicalKey(),
                    DUMMY_ITEM_BYTES, "coins", 1_500L, 5, 3_600_000L, false);
            assertTrue(rLow.success());
            assertTrue(rHigh.success());

            // Reject non-payable bound currency!
            var rBound = bo.createOrderFromBytes(buyerLow, sig.fastHash64(), sig.canonicalKey(),
                    DUMMY_ITEM_BYTES, "stardust", 100L, 5, 3_600_000L, false);
            assertFalse(rBound.success());
            assertEquals("CURRENCY_NOT_PAYABLE", rBound.code());

            // O(1) best bid price should be 1500
            assertEquals(1_500L, bo.bestUnitPriceMinor(sig));
            assertEquals(100_000L - 10_000L, ledger.balanceMinor(AccountId.player(buyerLow), ledger.coinsId()));
            assertEquals(100_000L - 7_500L, ledger.balanceMinor(AccountId.player(buyerHigh), ledger.coinsId()));

            // Seller supplies 7 units -> 5 fill at 1500 (7500 gross) + 2 fill at 1000 (2000 gross) = 9500 gross
            var report = bo.fillMatching(seller, sig.canonicalKey(), DUMMY_ITEM_BYTES, 7, "coins", 1_000L);
            assertEquals(7, report.totalFilled());
            long expectedTax = (long) Math.floor(7_500L * cfg.buyOrdersMarketTaxRate())
                    + (long) Math.floor(2_000L * cfg.buyOrdersMarketTaxRate());
            assertEquals(expectedTax, report.totalTaxMinor());
            assertEquals(9_500L - expectedTax, ledger.balanceMinor(AccountId.player(seller), ledger.coinsId()));
            assertEquals(expectedTax, ledger.balanceMinor(AccountId.taxSink("buy_order"), ledger.coinsId()));

            // Buyers received items durably in EscrowService
            assertEquals(1, escrow.pendingCount(buyerHigh));
            assertEquals(5, escrow.pendingFor(buyerHigh).getFirst().itemQty());
            assertEquals(1, escrow.pendingCount(buyerLow));
            assertEquals(2, escrow.pendingFor(buyerLow).getFirst().itemQty());

            // High order is now filled -> best bid drops to 1000!
            assertEquals(1_000L, bo.bestUnitPriceMinor(sig));

            // Cancel remaining low order (8 units * 1000 = 8000 remaining escrow) -> exact refund!
            var cancel = bo.cancelOrder(buyerLow, rLow.order().orderId(), false);
            assertTrue(cancel.success());
            assertEquals(8_000L, cancel.escrowMinor());
            assertEquals(100_000L - 2_000L, ledger.balanceMinor(AccountId.player(buyerLow), ledger.coinsId()));
            assertEquals(0L, bo.bestUnitPriceMinor(sig));
        }
    }

    @Test
    void auctionHouseSupportsBinAntiSnipeBiddingSelfGuardAndTickWheelSettlement(@TempDir Path dir) throws Exception {
        InMemoryLedger ledger = new InMemoryLedger();
        ShopPluginConfig cfg = ShopPluginConfig.defaults();
        UUID seller = UUID.randomUUID();
        UUID bidderA = UUID.randomUUID();
        UUID bidderB = UUID.randomUUID();
        ledger.mintPlayer(seller, "coins", 50_000L);
        ledger.mintPlayer(bidderA, "coins", 50_000L);
        ledger.mintPlayer(bidderB, "coins", 50_000L);

        ItemSignature sig = ItemSignature.forMaterial(org.bukkit.Material.NETHERITE_INGOT);
        try (ShopDatabase db = new ShopDatabase(dir);
             TransactionGate gate = new TransactionGate();
             ShardedEventLoopGroup loops = new ShardedEventLoopGroup("ShopAuctionTest", 1, null, null)) {
            loops.startAll();
            EscrowService escrow = new EscrowService(db);
            AuctionHouseService ah = new AuctionHouseService(db, escrow, gate, loops.primaryShard(), cfg, () -> ledger);

            // 1. BIN test
            var binCreate = ah.createListingFromBytes(seller, sig.fastHash64(), sig.canonicalKey(),
                    DUMMY_ITEM_BYTES, AuctionHouseService.MODE_BIN, "coins", 10_000L, 10_000L, 60_000L);
            assertTrue(binCreate.success());
            assertEquals(200L, binCreate.taxMinor()); // 2% listing fee

            var binBuy = ah.buyNow(bidderA, binCreate.auction().auctionId());
            assertTrue(binBuy.success());
            assertEquals(500L, binBuy.taxMinor()); // 5% sales tax
            assertEquals(40_000L, ledger.balanceMinor(AccountId.player(bidderA), ledger.coinsId()));
            assertEquals(50_000L - 200L + 9_500L, ledger.balanceMinor(AccountId.player(seller), ledger.coinsId()));
            assertEquals(1, escrow.pendingCount(bidderA));

            // 2. BID + Anti-Snipe + Self-outbid guard + TickWheel settlement
            // Duration 2000ms is inside anti-snipe window (120s) -> bid will trigger anti-snipe extension!
            var bidCreate = ah.createListingFromBytes(seller, sig.fastHash64(), sig.canonicalKey(),
                    DUMMY_ITEM_BYTES, AuctionHouseService.MODE_BID, "coins", 1_000L, 0L, 2_000L);
            assertTrue(bidCreate.success());
            UUID aid = bidCreate.auction().auctionId();

            var bid1 = ah.placeBid(bidderA, aid, 1_000L);
            assertTrue(bid1.success());
            assertTrue(bid1.extended(), "Bid inside anti-snipe window must extend expiry");
            assertEquals(1, bid1.auction().extensionsUsed());
            assertEquals(39_000L, ledger.balanceMinor(AccountId.player(bidderA), ledger.coinsId()));
            assertEquals(1_000L, ledger.balanceMinor(AccountId.escrow(aid), ledger.coinsId()));

            // Self-outbid guard must reject bidderA spamming bids to extend timer
            var selfBid = ah.placeBid(bidderA, aid, 2_000L);
            assertFalse(selfBid.success());
            assertEquals("ALREADY_HIGHEST_BIDDER", selfBid.code());

            // BidderB outbids at 1_500 -> bidderA atomically refunded 1_000 in the same tx!
            var bid2 = ah.placeBid(bidderB, aid, 1_500L);
            assertTrue(bid2.success());
            assertEquals(40_000L, ledger.balanceMinor(AccountId.player(bidderA), ledger.coinsId()), "Outbid player refunded atomically");
            assertEquals(48_500L, ledger.balanceMinor(AccountId.player(bidderB), ledger.coinsId()));
            assertEquals(1_500L, ledger.balanceMinor(AccountId.escrow(aid), ledger.coinsId()));

            // Short-duration auction expiry via Netty MPSC ShardedEventLoop scheduler
            var expCreate = ah.createListingFromBytes(seller, sig.fastHash64(), sig.canonicalKey(),
                    DUMMY_ITEM_BYTES, AuctionHouseService.MODE_BIN, "coins", 500L, 500L, 1_000L);
            assertTrue(expCreate.success());
            long waitDeadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(3);
            while (ah.get(expCreate.auction().auctionId()) != null && System.nanoTime() < waitDeadline) {
                Thread.sleep(25L);
            }
            assertNull(ah.get(expCreate.auction().auctionId()), "Expired auction must settle via expiry scheduler");
            assertEquals(1, escrow.pendingCount(seller), "Unsold expired auction item must return to seller Escrow");
        }
    }

    @Test
    void playerShopSpatialIndexComparisonAndIslandLiquidationToEscrow(@TempDir Path dir) throws Exception {
        InMemoryLedger ledger = new InMemoryLedger();
        ShopPluginConfig cfg = ShopPluginConfig.defaults();
        UUID ownerA = UUID.randomUUID();
        UUID ownerB = UUID.randomUUID();
        UUID newOwnerB = UUID.randomUUID();
        UUID islandA = UUID.randomUUID();
        UUID islandB = UUID.randomUUID();
        ItemSignature sig = ItemSignature.forMaterial(org.bukkit.Material.IRON_INGOT);

        try (ShopDatabase db = new ShopDatabase(dir); TransactionGate gate = new TransactionGate()) {
            EscrowService escrow = new EscrowService(db);
            PlayerShopService pshops = new PlayerShopService(
                    null, db, escrow, gate, cfg, () -> ledger, null, null, null
            );

            var shopA1 = new PlayerShopService.PlayerShop(
                    UUID.randomUUID(), "sky_world", 1, 2, 20, 64, 35,
                    ownerA, islandA, 0, PlayerShopService.MODE_SELLING,
                    sig.fastHash64(), sig.canonicalKey(), DUMMY_ITEM_BYTES,
                    "coins", 250L, 128L, Set.of(), System.currentTimeMillis()
            );
            var shopA2 = new PlayerShopService.PlayerShop(
                    UUID.randomUUID(), "sky_world", 1, 2, 21, 64, 35,
                    ownerA, islandA, 0, PlayerShopService.MODE_SELLING,
                    sig.fastHash64(), sig.canonicalKey(), DUMMY_ITEM_BYTES,
                    "coins", 180L, 64L, Set.of(), System.currentTimeMillis() + 1
            );
            var shopB = new PlayerShopService.PlayerShop(
                    UUID.randomUUID(), "sky_world", 10, 10, 162, 64, 165,
                    ownerB, islandB, 1, PlayerShopService.MODE_SELLING,
                    sig.fastHash64(), sig.canonicalKey(), DUMMY_ITEM_BYTES,
                    "coins", 200L, 500L, Set.of(), System.currentTimeMillis() + 2
            );
            pshops.registerDirect(shopA1);
            pshops.registerDirect(shopA2);
            pshops.registerDirect(shopB);

            // Spatial O(1) lookup & chunk index
            assertEquals(shopA1.shopId(), pshops.findAt("sky_world", 20, 64, 35).shopId());
            assertEquals(2, pshops.shopsInChunk("sky_world", 1, 2).size());

            // Global comparison index must sort cheapest first: 180 -> 200 -> 250
            var cheapest = pshops.browseByItemKey(sig.canonicalKey(), PlayerShopService.MODE_SELLING, 10);
            assertEquals(List.of(180L, 200L, 250L), cheapest.stream().map(PlayerShopService.PlayerShop::unitPriceMinor).toList());

            // Island owner transfer
            assertEquals(1, pshops.transferIslandOwner(islandB, newOwnerB));
            assertEquals(newOwnerB, pshops.get(shopB.shopId()).ownerUuid());

            // Island liquidation -> removes all shops on islandA AND drains cached stock (128 + 64 = 192) into ownerA's SQLite Escrow!
            assertEquals(2, pshops.liquidateIsland(islandA));
            assertNull(pshops.findAt("sky_world", 20, 64, 35));
            assertEquals(1, pshops.totalShopCount());
            int escrowedTotal = escrow.pendingFor(ownerA).stream().mapToInt(r -> r.itemQty()).sum();
            assertEquals(192, escrowedTotal, "Liquidated island shop stock must be safely escrowed");
        }
    }

    // ==================== Deterministic Strict Zero-Sum Test Ledger ====================

    private static final class InMemoryLedger implements EconomyLedgerService {
        private final CurrencySpec coins = new CurrencySpec(
                new CurrencyId(0, "coins"), "Coins", "⛁", 2, 0L, Long.MAX_VALUE, true, true, 0, true, null
        );
        private final CurrencySpec stardust = new CurrencySpec(
                new CurrencyId(1, "stardust"), "Stardust", "✦", 0, 0L, Long.MAX_VALUE, false, false, 0, false, null
        );
        private final CurrencyRegistry registry = new CurrencyRegistry(List.of(coins, stardust));
        private final ConcurrentHashMap<String, Long> balances = new ConcurrentHashMap<>();
        private final AtomicLong seq = new AtomicLong(1L);

        CurrencyId coinsId() { return coins.id(); }

        void mintPlayer(UUID player, String key, long amount) {
            CurrencySpec s = registry.require(key);
            balances.merge(acctKey(AccountId.player(player), s.id()), amount, Long::sum);
        }

        @Override public CurrencyRegistry currencies() { return registry; }

        @Override
        public long balanceMinor(AccountId account, CurrencyId currency) {
            return balances.getOrDefault(acctKey(account, currency), 0L);
        }

        @Override
        public synchronized TransferReceipt executeAtomic(MultiLegTransfer transfer) {
            Map<CurrencyId, Long> sums = new java.util.HashMap<>();
            for (LedgerLeg leg : transfer.legs()) {
                sums.merge(leg.currency(), leg.deltaMinor(), Long::sum);
                if (leg.checkBalance()) {
                    long cur = balanceMinor(leg.account(), leg.currency());
                    if (cur + leg.deltaMinor() < 0L) {
                        return TransferReceipt.rejected(transfer.txId(), EconomyError.INSUFFICIENT_FUNDS);
                    }
                }
            }
            for (long s : sums.values()) {
                if (s != 0L) {
                    return TransferReceipt.rejected(transfer.txId(), EconomyError.UNBALANCED);
                }
            }
            long[] post = new long[transfer.legs().size()];
            for (int i = 0; i < transfer.legs().size(); i++) {
                LedgerLeg leg = transfer.legs().get(i);
                post[i] = balances.merge(acctKey(leg.account(), leg.currency()), leg.deltaMinor(), Long::sum);
            }
            return TransferReceipt.ok(transfer.txId(), post);
        }

        @Override
        public java.util.concurrent.CompletionStage<TransferReceipt> submit(MultiLegTransfer transfer) {
            return java.util.concurrent.CompletableFuture.completedFuture(executeAtomic(transfer));
        }

        @Override
        public <T> java.util.concurrent.CompletionStage<T> transact(com.aether.economy.ledger.LedgerWork<T> work) {
            return java.util.concurrent.CompletableFuture.failedFuture(new UnsupportedOperationException());
        }

        @Override
        public MacroSnapshot macroSnapshot(CurrencyId currency) {
            return new MacroSnapshot(currency, 0L, 0L, 0L, 0L, Map.of());
        }

        private static String acctKey(AccountId a, CurrencyId c) {
            return a.type() + ":" + a.ownerKey() + ":" + c.key();
        }
    }
}
