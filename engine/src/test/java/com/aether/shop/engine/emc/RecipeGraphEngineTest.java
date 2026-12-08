package com.aether.shop.engine.emc;

import com.aether.shop.engine.emc.RecipeGraphEngine.Atom;
import com.aether.shop.engine.emc.RecipeGraphEngine.Input;
import com.aether.shop.engine.emc.RecipeGraphEngine.Recipe;
import com.aether.shop.engine.pricing.PricingCurve;
import org.junit.jupiter.api.Test;

import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class RecipeGraphEngineTest {
    @Test
    void reversibleCompressionUsesFractionsAndAllowsOnlyOneAnchor() {
        var recipes = List.of(recipe("nuggets", "nugget", 9, new Input(1, List.of("ingot"))),
                recipe("nugget_ingot", "ingot", 1, new Input(9, List.of("nugget"))),
                recipe("block", "block", 1, new Input(9, List.of("ingot"))),
                recipe("block_ingots", "ingot", 9, new Input(1, List.of("block"))),
                new Recipe("smelt", "ingot", 1, List.of(new Input(1, List.of("raw"))), Map.of(), true, true, 0, "tools", ""));
        var open = RecipeGraphEngine.build(recipes, Map.of(), 12, 6);
        assertEquals(Set.of("nugget", "ingot", "block"), open.components().get("ingot"));
        assertEquals(AtomEligibilityValidator.Status.NEEDS_SMELTING_CUT_CONFIRM,
                AtomEligibilityValidator.validate("ingot", open, Set.of(), false).status());
        assertEquals(AtomEligibilityValidator.Status.REJECTED_DERIVED,
                AtomEligibilityValidator.validate("ingot", open, Set.of("raw"), false).status());
        var sealed = RecipeGraphEngine.build(recipes.subList(0, 4), Map.of("ingot", atom("ingot")), 12, 6);
        assertEquals(AtomEligibilityValidator.Status.REJECTED_DERIVED,
                AtomEligibilityValidator.validate("block", sealed, Set.of("ingot"), false).status());
        assertEquals(1.0 / 9, sealed.plans().get("nugget").getFirst().weights().get("ingot"));
        assertEquals(9.0, sealed.plans().get("block").getFirst().weights().get("ingot"));
    }

    @Test
    void inconsistentCycleCannotBecomeAnAnchor() {
        var recipes = List.of(recipe("duplicating_ingots", "ingot", 10, new Input(1, List.of("block"))),
                recipe("block", "block", 1, new Input(9, List.of("ingot"))));
        var graph = RecipeGraphEngine.build(recipes, Map.of(), 12, 6);
        assertEquals(AtomEligibilityValidator.Status.REJECTED_DERIVED,
                AtomEligibilityValidator.validate("ingot", graph, Set.of(), false).status());
    }

    @Test
    void choosesCheapestWoodWithoutExpandingTagCombinations() {
        List<String> logs = new ArrayList<>();
        List<String> planks = new ArrayList<>();
        List<Recipe> recipes = new ArrayList<>();
        Map<String, Atom> atoms = new HashMap<>();
        for (int i = 0; i < 11; i++) {
            String log = "log_" + i;
            String plank = "plank_" + i;
            logs.add(log);
            planks.add(plank);
            atoms.put(log, atom(log));
            recipes.add(recipe(plank, plank, 4, new Input(1, List.of(log))));
        }
        recipes.add(recipe("chest", "chest", 1, new Input(8, planks)));
        var graph = RecipeGraphEngine.build(recipes, atoms, 12, 6);
        var plans = graph.plans().get("chest");
        assertEquals(1, plans.getFirst().choices().size());
        assertEquals(11, plans.getFirst().choices().getFirst().alternatives().size());
        for (boolean buy : new boolean[]{true, false}) {
            var a = CompositePoolQuoter.quote(plans, buy, 1,
                    (key, units, side) -> units * (key.equals(logs.getFirst()) ? 1 : 20));
            assertEquals(Map.of(logs.getFirst(), 2.0), a.units());
            var b = CompositePoolQuoter.quote(plans, buy, 1,
                    (key, units, side) -> units * (key.equals(logs.getLast()) ? 1 : 20));
            assertEquals(Map.of(logs.getLast(), 2.0), b.units());
        }
    }

    @Test
    void pricesReturnedContainersAndBlocksUnverifiedPaths() {
        var atoms = Map.of("milk", atom("milk"), "bucket", atom("bucket"), "flour", atom("flour"));
        var cake = new Recipe("cake", "cake", 1, List.of(new Input(3, List.of("milk")), new Input(1, List.of("flour"))),
                Map.of("bucket", 3), false, true, 0, "food", "");
        var unsafe = new Recipe("unknown", "cake", 1, List.of(new Input(1, List.of("flour"))),
                Map.of(), false, false, 0, "food", "");
        var nested = recipe("slice", "slice", 4, new Input(1, List.of("cake")));
        var graph = RecipeGraphEngine.build(List.of(cake, nested), atoms, 12, 6);
        var sell = CompositePoolQuoter.quote(graph.plans().get("cake"), false, 1,
                (pool, units, buy) -> units * (pool.equals("bucket") ? 2 : 5));
        assertEquals(14.0, sell.major());
        assertTrue(sell.major() + 3 * 2 <= 4 * 5);
        assertEquals(Map.of("milk", 3.0, "flour", 1.0), sell.units());
        assertTrue(RecipeGraphEngine.build(List.of(cake), Map.of("milk", atom("milk"), "flour", atom("flour")), 12, 6)
                .sellBlocked().contains("cake"));
        var mixed = RecipeGraphEngine.build(List.of(cake, unsafe, nested), atoms, 12, 6);
        assertTrue(mixed.sellBlocked().containsAll(Set.of("cake", "slice")));
    }

    @Test
    void dyeCycleTerminatesAndAdvisorRanksImmediateUnlocks() {
        var atoms = Map.of("white", atom("white"), "dye", atom("dye"));
        var recipes = List.of(recipe("red", "red", 1, new Input(1, List.of("white")), new Input(1, List.of("dye"))),
                recipe("white", "white", 1, new Input(1, List.of("red")), new Input(1, List.of("dye"))),
                recipe("bed", "bed", 1, new Input(3, List.of("red")), new Input(3, List.of("wood"))),
                recipe("crate", "crate", 1, new Input(4, List.of("wood"))),
                recipe("plate", "plate", 1, new Input(1, List.of("metal")), new Input(1, List.of("wood"))));
        var graph = RecipeGraphEngine.build(recipes, atoms, 12, 6);
        assertEquals(1, graph.plans().get("red").size());
        var first = MissingAtomAdvisor.rank(graph, 12).getFirst();
        assertEquals("wood", first.item());
        assertEquals(List.of("bed", "crate"), first.unlocks());
        assertEquals(3, first.reach());
    }

    @Test
    void tenThousandMultiStepRoundTripsConserveStockAndRoundAgainstProfit() {
        var random = new SplittableRandom(882101);
        Map<String, Atom> atoms = new HashMap<>();
        Map<String, Double> stocks = new HashMap<>();
        List<Recipe> recipes = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            String key = "atom_" + i;
            atoms.put(key, atom(key));
            stocks.put(key, 800 + random.nextDouble(400));
        }
        for (int i = 0; i < 300; i++) {
            String first = "atom_" + random.nextInt(50);
            String second = i < 10 ? "atom_" + random.nextInt(50) : "out_" + random.nextInt(i);
            recipes.add(recipe("recipe_" + i, "out_" + i, 4, new Input(1, List.of(first)), new Input(1, List.of(second))));
        }
        var graph = RecipeGraphEngine.build(recipes, atoms, 12, 6);
        var market = new PricingCurve.ExponentialAmm(80, 5, 200, 0.8);
        CompositePoolQuoter.Valuation valuation = (pool, quantity, buy) -> market.tradeMajor(
                buy, stocks.get(pool), quantity, 1, 1000, 0.1, 0, 0, PricingCurve.EvalContext.EMPTY);
        var derived = graph.plans().entrySet().stream().filter(e -> !atoms.containsKey(e.getKey())).toList();
        for (int i = 0; i < 10_000; i++) {
            var plans = derived.get(random.nextInt(derived.size())).getValue();
            int quantity = random.nextInt(1, 65);
            var bought = CompositePoolQuoter.quote(plans, true, quantity, valuation);
            assertNotNull(bought);
            var before = new HashMap<String, Double>();
            bought.units().forEach((pool, units) -> before.put(pool, stocks.compute(pool, (_, stock) -> stock - units) + units));
            var sold = CompositePoolQuoter.quote(plans, false, quantity, valuation);
            assertNotNull(sold);
            assertTrue(PricingCurve.roundMinor(sold.major() * 0.95, 2, false)
                    <= PricingCurve.roundMinor(bought.major() * 1.05, 2, true));
            assertEquals(bought.units(), sold.units());
            sold.units().forEach((pool, units) -> assertEquals(before.get(pool), stocks.merge(pool, units, Double::sum), 1e-10));
        }
    }

    @Test
    void contentFingerprintDetectsEveryFieldMutationWithIdenticalKey() {
        var base = new Recipe("mod:item", "out", 1, List.of(new Input(1, List.of("a"))),
                Map.of("rem", 1), List.of(new RecipeGraphEngine.DamageWear("tool", 0.05)),
                false, true, 1.5, "tools", "grp");
        long fp = base.contentFingerprint();
        assertNotEquals(fp, new Recipe("mod:item", "out2", 1, base.inputs(), base.returns(), base.wear(), false, true, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 2, base.inputs(), base.returns(), base.wear(), false, true, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, List.of(new Input(2, List.of("a"))), base.returns(), base.wear(), false, true, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), Map.of("rem", 2), base.wear(), false, true, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), base.returns(), List.of(new RecipeGraphEngine.DamageWear("tool", 0.10)), false, true, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), base.returns(), base.wear(), true, true, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), base.returns(), base.wear(), false, false, 1.5, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), base.returns(), base.wear(), false, true, 3.0, "tools", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), base.returns(), base.wear(), false, true, 1.5, "custom", "grp").contentFingerprint());
        assertNotEquals(fp, new Recipe("mod:item", "out", 1, base.inputs(), base.returns(), base.wear(), false, true, 1.5, "tools", "grp2").contentFingerprint());
    }

    @Test
    void planABidirectionalSmeltingValidationBlocksDerivedUpstreamAndDetectsDownstream() {
        var smelt = new Recipe("smelt_iron", "iron_ingot", 1, List.of(new Input(1, List.of("raw_iron"))),
                Map.of(), true, true, 0.15, "tools", "");
        var recipes = List.of(
                recipe("raw_blk", "raw_iron_block", 1, new Input(9, List.of("raw_iron"))),
                recipe("raw_unblk", "raw_iron", 9, new Input(1, List.of("raw_iron_block"))),
                smelt,
                recipe("iron_blk", "iron_block", 1, new Input(9, List.of("iron_ingot"))),
                recipe("iron_unblk", "iron_ingot", 9, new Input(1, List.of("iron_block"))),
                recipe("pick", "iron_pickaxe", 1, new Input(3, List.of("iron_ingot")), new Input(2, List.of("stick"))),
                recipe("stick", "stick", 4, new Input(2, List.of("oak_log")))
        );

        // Direction 1: raw_iron unlisted -> iron_ingot prompts CUT_UPSTREAM with SCC sibling iron_block
        var emptyGraph = RecipeGraphEngine.build(recipes, Map.of(), 12, 6);
        var dir1 = AtomEligibilityValidator.validate("iron_ingot", emptyGraph, Set.of(), false);
        assertEquals(AtomEligibilityValidator.Status.NEEDS_SMELTING_CUT_CONFIRM, dir1.status());
        assertEquals(AtomEligibilityValidator.SmeltingDirection.CUT_UPSTREAM, dir1.smeltingDirection());
        assertTrue(dir1.sccSiblings().contains("iron_block"));

        // Direction 1 derived-upstream anti-bypass: raw_iron_block is listed -> raw_iron is DERIVED -> iron_ingot MUST be REJECTED_DERIVED!
        var rawBlockGraph = RecipeGraphEngine.build(recipes, Map.of("raw_iron_block", atom("raw_iron_block")), 12, 6);
        var blocked = AtomEligibilityValidator.validate("iron_ingot", rawBlockGraph, Set.of("raw_iron_block"), false);
        assertEquals(AtomEligibilityValidator.Status.REJECTED_DERIVED, blocked.status());

        // Direction 2: iron_ingot already listed via cut edge -> listing raw_iron detects DEMOTE_DOWNSTREAM!
        var cutTopo = RecipeGraphEngine.analyze(recipes.stream().filter(r -> r != smelt).toList(), List.of(smelt));
        var cutGraph = RecipeGraphEngine.build(cutTopo, Map.of("iron_ingot", atom("iron_ingot")), 12, 6);
        var dir2 = AtomEligibilityValidator.validate("raw_iron", cutGraph, Set.of("iron_ingot"), false);
        assertEquals(AtomEligibilityValidator.Status.NEEDS_SMELTING_CUT_CONFIRM, dir2.status());
        assertEquals(AtomEligibilityValidator.SmeltingDirection.DEMOTE_DOWNSTREAM, dir2.smeltingDirection());
        assertEquals(List.of("iron_ingot"), dir2.downstreamListedAtoms());

        // Rejected derived item provides recursive dependency tree + missingRootAtoms
        var pickReject = AtomEligibilityValidator.validate("iron_pickaxe", emptyGraph, Set.of(), false);
        assertEquals(AtomEligibilityValidator.Status.REJECTED_DERIVED, pickReject.status());
        assertNotNull(pickReject.dependencyTree());
        assertTrue(pickReject.missingRootAtoms().contains("oak_log"));
    }

    @Test
    void derivedBaseSixteenColorWoolDyeLoopConvergesWithParetoPruning() {
        Map<String, Atom> atoms = new HashMap<>();
        atoms.put("string", atom("string"));
        List<String> wools = new ArrayList<>();
        List<Recipe> recipes = new ArrayList<>();
        // wool_0 is DERIVED from 4 string (NOT an atom!)
        recipes.add(recipe("string_to_wool", "wool_0", 1, new Input(4, List.of("string"))));
        for (int i = 0; i < 16; i++) {
            wools.add("wool_" + i);
            atoms.put("dye_" + i, atom("dye_" + i));
        }
        // Full 16-color dye loop where any wool + dye_j -> wool_j
        for (int j = 0; j < 16; j++) {
            recipes.add(recipe("dye_wool_" + j, "wool_" + j, 1, new Input(1, wools), new Input(1, List.of("dye_" + j))));
        }
        recipes.add(recipe("bed", "bed", 1, new Input(3, wools), new Input(3, List.of("oak_log"))));
        atoms.put("oak_log", atom("oak_log"));

        long t0 = System.nanoTime();
        var graph = RecipeGraphEngine.build(recipes, atoms, 12, 6);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;
        assertTrue(elapsedMs < 500, "16-color #wool dye loop should converge fast, took " + elapsedMs + "ms");
        assertEquals(1, graph.plans().get("wool_0").size(), "wool_0 should keep only 4 string plan");
        for (int j = 1; j < 16; j++) {
            var plans = graph.plans().get("wool_" + j);
            assertNotNull(plans);
            assertEquals(1, plans.size(), "Pareto pruning must keep 1 minimal plan for wool_" + j);
            assertEquals(Map.of("string", 4.0, "dye_" + j, 1.0), plans.getFirst().weights());
        }
        var bedQuote = CompositePoolQuoter.quote(graph.plans().get("bed"), false, 1,
                (pool, units, buy) -> units * (pool.equals("string") ? 2.0 : 10.0));
        assertNotNull(bedQuote);
        assertEquals(Map.of("string", 12.0, "oak_log", 3.0), bedQuote.units());
    }

    @Test
    void remainderExploitHardeningFloorUnresolvableSellAndDamageWear() {
        var atoms = Map.of("milk", atom("milk"), "bucket", atom("bucket"), "flour", atom("flour"),
                "wheat", atom("wheat"), "mortar", atom("mortar"));
        var cake = new Recipe("cake", "cake", 1, List.of(new Input(3, List.of("milk")), new Input(1, List.of("flour"))),
                Map.of("bucket", 3), false, true, 0, "food", "");
        var grind = new Recipe("grind_flour", "flour", 1, List.of(new Input(1, List.of("wheat"))),
                Map.of(), List.of(new RecipeGraphEngine.DamageWear("mortar", 1.0 / 64.0)),
                false, true, 0, "food", "");
        var graph = RecipeGraphEngine.build(List.of(cake, grind), atoms, 12, 6);

        // 1. Extreme remainder spike (bucket >> milk) MUST NOT allow free/0 or negative BUY quote!
        var buySpike = CompositePoolQuoter.quote(graph.plans().get("cake"), true, 1,
                (pool, units, buy) -> units * (pool.equals("bucket") ? 50.0 : 5.0));
        assertNotNull(buySpike);
        assertTrue(buySpike.major() >= 20.0 * 0.05 - 1e-9, "BUY with expensive remainder must enforce >= 5% floor, got " + buySpike.major());

        // 2. Asymmetric prices: sell(cake) + sell(3 bucket) <= buy(3 milk + 1 flour)
        CompositePoolQuoter.Valuation asym = (pool, units, buy) -> switch (pool) {
            case "milk" -> units * (buy ? 10.0 : 7.0);
            case "flour" -> units * (buy ? 8.0 : 5.6);
            case "bucket" -> units * (buy ? 6.0 : 4.2);
            default -> units * (buy ? 10.0 : 7.0);
        };
        var cakeSell = CompositePoolQuoter.quote(graph.plans().get("cake"), false, 1, asym);
        assertNotNull(cakeSell);
        double buyInputs = asym.amount("milk", 3, true) + asym.amount("flour", 1, true);
        double sellReturned = asym.amount("bucket", 3, false);
        assertTrue(cakeSell.major() + sellReturned <= buyInputs + 1e-9,
                "Craft-and-sell with returned buckets must never profit");

        // 3. Unresolvable remainder on SELL (bucket buy=false) MUST block SELL and return null
        var unbuyableBucket = Map.of("milk", atom("milk"), "flour", atom("flour"),
                "bucket", new Atom("bucket", "bucket", false, true));
        var gBlocked = RecipeGraphEngine.build(List.of(cake), unbuyableBucket, 12, 6);
        assertTrue(gBlocked.sellBlocked().contains("cake"));
        assertTrue(gBlocked.plans().get("cake").stream().noneMatch(RecipeGraphEngine.Plan::sell));
        assertNull(CompositePoolQuoter.quote(gBlocked.plans().get("cake"), false, 1, asym));

        // 4. DamageWear charges wear on BUY (wheat + mortar/64), strictly 0 on SELL (anti-Mending exploit)
        var wearGraph = RecipeGraphEngine.build(List.of(grind), Map.of("wheat", atom("wheat"), "mortar", atom("mortar")), 12, 6);
        CompositePoolQuoter.Valuation flat = (pool, units, buy) -> units * (pool.equals("mortar") ? 640.0 : 10.0);
        var buyFlour = CompositePoolQuoter.quote(wearGraph.plans().get("flour"), true, 1, flat);
        var sellFlour = CompositePoolQuoter.quote(wearGraph.plans().get("flour"), false, 1, flat);
        assertEquals(20.0, buyFlour.major(), 1e-9);
        assertEquals(10.0, sellFlour.major(), 1e-9);
    }

    @Test
    void booleanDnfCnfConditionInheritanceComputesExactAccessRequirements() {
        var atoms = Map.of("oak", atom("oak"), "crimson", atom("crimson"), "diamond", atom("diamond"));
        var recipes = List.of(
                recipe("oak_plank", "oak_plank", 4, new Input(1, List.of("oak"))),
                recipe("crimson_plank", "crimson_plank", 4, new Input(1, List.of("crimson"))),
                recipe("chest", "chest", 1, new Input(8, List.of("oak_plank", "crimson_plank"))),
                recipe("stick", "stick", 4, new Input(2, List.of("oak_plank", "crimson_plank"))),
                recipe("diamond_sword", "diamond_sword", 1, new Input(2, List.of("diamond")), new Input(1, List.of("stick"))),
                recipe("nether_blade", "nether_blade", 1, new Input(2, List.of("diamond")), new Input(1, List.of("crimson_plank")))
        );
        var graph = RecipeGraphEngine.build(recipes, atoms, 12, 6);
        Map<String, Set<String>> conds = Map.of(
                "oak", Set.of(),
                "crimson", Set.of("oneblock_phase_order >= 2"),
                "diamond", Set.of("oneblock_phase_order >= 1")
        );
        // OR across wood types -> oak has no condition -> chest & stick require NO phase lock!
        assertEquals(Set.of(), graph.inheritConditions("chest", true, p -> conds.getOrDefault(p, Set.of())));
        // Mandatory diamond AND optional wood -> only diamond's condition is required!
        assertEquals(Set.of("oneblock_phase_order >= 1"),
                graph.inheritConditions("diamond_sword", true, p -> conds.getOrDefault(p, Set.of())));
        // Mandatory diamond AND mandatory crimson -> BOTH conditions inherited!
        assertEquals(Set.of("oneblock_phase_order >= 1", "oneblock_phase_order >= 2"),
                graph.inheritConditions("nether_blade", true, p -> conds.getOrDefault(p, Set.of())));
    }

    @Test
    void advisorExcludesAlreadyUnlockedReachAndPrefersIngotOverOreUnderPlanA() {
        var recipes = List.of(
                recipe("furnace_cobble", "furnace", 1, new Input(8, List.of("cobble"))),
                recipe("furnace_black", "furnace", 1, new Input(8, List.of("blackstone"))),
                recipe("polished", "polished_blackstone", 4, new Input(4, List.of("blackstone"))),
                new Recipe("smelt_d1", "minecraft:diamond", 1, List.of(new Input(1, List.of("minecraft:diamond_ore"))),
                        Map.of(), true, true, 0.15, "tools", ""),
                new Recipe("smelt_d2", "minecraft:diamond", 1, List.of(new Input(1, List.of("minecraft:deepslate_diamond_ore"))),
                        Map.of(), true, true, 0.15, "tools", ""),
                recipe("d_sword", "minecraft:diamond_sword", 1, new Input(2, List.of("minecraft:diamond")), new Input(1, List.of("cobble"))),
                recipe("d_pick", "minecraft:diamond_pickaxe", 1, new Input(3, List.of("minecraft:diamond")), new Input(2, List.of("cobble")))
        );
        var graph = RecipeGraphEngine.build(recipes, Map.of("cobble", atom("cobble")), 12, 6);
        var advice = MissingAtomAdvisor.rank(graph, 12, true);
        // blackstone must NOT credit already-unlocked furnace in reach!
        var blackAdvice = advice.stream().filter(a -> a.item().equals("blackstone")).findFirst().orElseThrow();
        assertEquals(List.of("polished_blackstone"), blackAdvice.unlocks());
        assertEquals(1, blackAdvice.reach());
        // Under Plan A, diamond is recommended directly instead of spamming *_ore blocks!
        assertTrue(advice.stream().anyMatch(a -> a.item().equals("minecraft:diamond")));
        assertTrue(advice.stream().noneMatch(a -> a.item().contains("_ore")));
    }

    @Test
    void tenThousandAdversarialFuzzingTradesAcrossSccsPlanksRemaindersAndBatchZeroArbitrage() {
        var rng = new SplittableRandom(20261208L);
        Map<String, Atom> atoms = new HashMap<>();
        Map<String, Double> stocks = new HashMap<>();
        List<Recipe> recipes = new ArrayList<>();

        // SCC: iron_ingot <-> iron_block <-> iron_nugget
        atoms.put("iron_ingot", atom("iron_ingot"));
        stocks.put("iron_ingot", 1000.0);
        recipes.add(recipe("iron_blk", "iron_block", 1, new Input(9, List.of("iron_ingot"))));
        recipes.add(recipe("iron_unblk", "iron_ingot", 9, new Input(1, List.of("iron_block"))));
        recipes.add(recipe("iron_nug", "iron_nugget", 9, new Input(1, List.of("iron_ingot"))));
        recipes.add(recipe("iron_unnug", "iron_ingot", 1, new Input(9, List.of("iron_nugget"))));

        // 6 woods -> #planks -> chest / hopper
        List<String> planks = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            String log = "log_" + i;
            String plank = "plank_" + i;
            atoms.put(log, atom(log));
            stocks.put(log, 600.0 + rng.nextDouble(800.0));
            planks.add(plank);
            recipes.add(recipe("p_" + i, plank, 4, new Input(1, List.of(log))));
        }
        recipes.add(recipe("chest", "chest", 1, new Input(8, planks)));
        recipes.add(recipe("hopper", "hopper", 1, new Input(5, List.of("iron_ingot")), new Input(1, List.of("chest"))));
        recipes.add(recipe("iron_door", "iron_door", 3, new Input(6, List.of("iron_ingot"))));

        // Remainder + DamageWear
        atoms.put("milk", atom("milk"));
        atoms.put("bucket", atom("bucket"));
        atoms.put("wheat", atom("wheat"));
        atoms.put("mortar", atom("mortar"));
        stocks.put("milk", 800.0);
        stocks.put("bucket", 900.0);
        stocks.put("wheat", 1100.0);
        stocks.put("mortar", 500.0);
        recipes.add(new Recipe("flour", "flour", 1, List.of(new Input(1, List.of("wheat"))),
                Map.of(), List.of(new RecipeGraphEngine.DamageWear("mortar", 0.05)), false, true, 0, "food", ""));
        recipes.add(new Recipe("cake", "cake", 1, List.of(new Input(3, List.of("milk")), new Input(1, List.of("flour"))),
                Map.of("bucket", 3), false, true, 0, "food", ""));

        var graph = RecipeGraphEngine.build(recipes, atoms, 12, 6);
        var curve = new PricingCurve.ExponentialAmm(80.0, 5.0, 300.0, 0.85);
        var milkCurve = new PricingCurve.ExponentialAmm(110.0, 75.0, 300.0, 0.85);
        var bucketCurve = new PricingCurve.ExponentialAmm(35.0, 5.0, 68.0, 0.85);
        double spread = 0.15;
        java.util.function.Function<String, PricingCurve> curveOf = pool -> switch (pool) {
            case "milk" -> milkCurve;
            case "bucket" -> bucketCurve;
            default -> curve;
        };
        CompositePoolQuoter.Valuation val = (pool, units, buy) -> curveOf.apply(pool).tradeMajor(
                buy, stocks.get(pool), units, 1.0, 1000.0, spread, 0.0, 0.0, PricingCurve.EvalContext.EMPTY);

        List<String> derivedItems = List.of("iron_block", "iron_nugget", "chest", "hopper", "iron_door", "flour", "cake");
        for (int i = 0; i < 10_000; i++) {
            int mode = rng.nextInt(4);
            int qty = rng.nextInt(1, 17);
            if (mode == 0) {
                // Attack 1: Buy derived -> immediately sell derived
                String target = derivedItems.get(rng.nextInt(derivedItems.size()));
                var plans = graph.plans().get(target);
                long buyMinor = CompositePoolQuoter.quoteMinor(plans, true, qty, 2, 1.05, 0.95, val);
                var bought = CompositePoolQuoter.quote(plans, true, qty, val);
                Map<String, Double> snap = new HashMap<>(stocks);
                bought.units().forEach((p, u) -> stocks.merge(p, -u, Double::sum));
                long sellMinor = CompositePoolQuoter.quoteMinor(plans, false, qty, 2, 1.05, 0.95, val);
                assertTrue(sellMinor <= buyMinor, "Derived round-trip arbitrage on " + target + ": sell=" + sellMinor + " buy=" + buyMinor);
                stocks.putAll(snap);
            } else if (mode == 1) {
                // Attack 2: Buy raw atoms -> craft hopper (5 iron + 2 log_k) -> sell hopper!
                String wood = "log_" + rng.nextInt(6);
                long costIron = PricingCurve.roundMinor(val.amount("iron_ingot", 5.0 * qty, true), 2, true);
                long costWood = PricingCurve.roundMinor(val.amount(wood, 2.0 * qty, true), 2, true);
                Map<String, Double> snap = new HashMap<>(stocks);
                stocks.merge("iron_ingot", -5.0 * qty, Double::sum);
                stocks.merge(wood, -2.0 * qty, Double::sum);
                long sellHopper = CompositePoolQuoter.quoteMinor(graph.plans().get("hopper"), false, qty, 2, 1.05, 0.95, val);
                assertTrue(sellHopper <= costIron + costWood, "Buy-inputs-craft-sell arbitrage on hopper!");
                stocks.putAll(snap);
            } else if (mode == 2) {
                // Attack 3: Buy cake inputs (3 milk + 1 wheat + wear) -> craft cake -> sell cake + sell 3 returned buckets!
                long buyCost = PricingCurve.roundMinor(val.amount("milk", 3.0 * qty, true), 2, true)
                        + PricingCurve.roundMinor(val.amount("wheat", 1.0 * qty, true), 2, true);
                Map<String, Double> snap = new HashMap<>(stocks);
                stocks.merge("milk", -3.0 * qty, Double::sum);
                stocks.merge("wheat", -1.0 * qty, Double::sum);
                long sellCake = CompositePoolQuoter.quoteMinor(graph.plans().get("cake"), false, qty, 2, 1.05, 0.95, val);
                long sellBuckets = PricingCurve.roundMinor(val.amount("bucket", 3.0 * qty, false), 2, false);
                assertTrue(sellCake + sellBuckets <= buyCost, "Remainder craft-sell arbitrage on cake!");
                stocks.putAll(snap);
            } else {
                // Attack 4: Heterogeneous quoteBatch with shared virtualShift (iron_door + hopper + iron_block) vs sequential
                Map<String, Double> vShift = new HashMap<>();
                var basket = List.of(Map.entry("iron_door", (double) qty), Map.entry("hopper", (double) qty), Map.entry("iron_block", 1.0));
                var batch = CompositePoolQuoter.quoteBatch(graph.plans(), basket, false, 2, 1.05, 0.95, vShift,
                        _ -> (pool, units, buy) -> curveOf.apply(pool).tradeMajor(buy, stocks.get(pool) + vShift.getOrDefault(pool, 0.0),
                                units, 1.0, 1000.0, spread, 0.0, 0.0, PricingCurve.EvalContext.EMPTY));
                long batchSum = batch.stream().mapToLong(CompositePoolQuoter.BatchLine::minor).sum();
                Map<String, Double> snap = new HashMap<>(stocks);
                long seqSum = 0L;
                for (var e : basket) {
                    var q = CompositePoolQuoter.quote(graph.plans().get(e.getKey()), false, e.getValue(), val);
                    seqSum += PricingCurve.roundMinor(q.major() * 0.95, 2, false);
                    q.units().forEach((p, u) -> stocks.merge(p, u, Double::sum));
                }
                assertEquals(seqSum, batchSum, "Shared virtualShift batch quote must exactly equal sequential execution");
                stocks.putAll(snap);
            }
            // Gently jitter stocks inside safe bounds to explore price regimes
            String jitterPool = List.copyOf(stocks.keySet()).get(rng.nextInt(stocks.size()));
            stocks.put(jitterPool, Math.clamp(stocks.get(jitterPool) + rng.nextDouble(-25.0, 25.0), 150.0, 2500.0));
        }
    }

    private static Recipe recipe(String key, String output, int count, Input... inputs) {
        return new Recipe(key, output, count, List.of(inputs), Map.of(), false, true, 0, "decor", "");
    }

    private static Atom atom(String key) { return new Atom(key, key, true, true); }
}
