package com.aether.shop.engine.emc;

import java.util.*;
import java.util.function.Function;

/**
 * Pure-JVM ProjectE/EMC-inspired dynamic recipe graph engine (zero Bukkit dependencies).
 *
 * <ul>
 *   <li>Full content-based 64-bit recipe fingerprinting (detects in-place recipe mutations);</li>
 *   <li>Tarjan SCC condensation on deterministic reversible unary edges with exact ratio consistency check;</li>
 *   <li>Double-buffered order-independent Bellman-Ford relaxation with per-branch cycle checks and Pareto pruning;</li>
 *   <li>3-layer remainder representation ({@code returns} + {@link DamageWear} + {@code safeSell}) with strict
 *       {@code sellBlocked} propagation and enforcement on every {@link Plan};</li>
 *   <li>Zero-boxing pre-sorted primitive {@code fixedPools}/{@code fixedWeights} arrays on hot paths;</li>
 *   <li>Exact Boolean DNF/CNF condition inheritance across mandatory inputs vs optional {@link Choice} slots.</li>
 * </ul>
 */
public final class RecipeGraphEngine {

    public record Input(int count, List<String> alternatives) {
        public Input {
            if (count <= 0 || alternatives == null || alternatives.isEmpty()) {
                throw new IllegalArgumentException("Invalid recipe input");
            }
            alternatives = alternatives.stream().distinct().sorted().toList();
        }
    }

    /** Durability-wear tool consumed fractionally on BUY and conservatively ignored (0 credit) on SELL. */
    public record DamageWear(String item, double wearRatio) {
        public DamageWear {
            if (item == null || item.isBlank() || !Double.isFinite(wearRatio) || wearRatio <= 0.0 || wearRatio > 1.0) {
                throw new IllegalArgumentException("Invalid DamageWear: " + item + " ratio=" + wearRatio);
            }
        }
    }

    public record Recipe(
            String key,
            String output,
            int count,
            List<Input> inputs,
            Map<String, Integer> returns,
            List<DamageWear> wear,
            boolean cooking,
            boolean safeSell,
            double energy,
            String category,
            String group
    ) {
        public Recipe(String key, String output, int count, List<Input> inputs, Map<String, Integer> returns,
                      boolean cooking, boolean safeSell, double energy, String category, String group) {
            this(key, output, count, inputs, returns, List.of(), cooking, safeSell, energy, category, group);
        }

        public Recipe {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(output, "output");
            if (count <= 0 || inputs == null || inputs.isEmpty() || !Double.isFinite(energy) || energy < 0.0
                    || (returns != null && returns.values().stream().anyMatch(c -> c == null || c <= 0))) {
                throw new IllegalArgumentException("Invalid recipe output: " + key);
            }
            inputs = List.copyOf(inputs);
            returns = returns == null ? Map.of() : Collections.unmodifiableMap(new TreeMap<>(returns));
            wear = wear == null ? List.of() : wear.stream().sorted(Comparator.comparing(DamageWear::item)).toList();
            category = category == null ? "" : category;
            group = group == null ? "" : group;
        }

        /** Strong 64-bit content fingerprint covering EVERY recipe field so in-place modifications are never missed. */
        public long contentFingerprint() {
            long h = 0xCBF29CE484222325L;
            h = mixStr(h, key);
            h = mixStr(h, output);
            h = mixLong(h, count);
            h = mixLong(h, cooking ? 1L : 0L);
            h = mixLong(h, safeSell ? 1L : 0L);
            h = mixLong(h, Double.doubleToLongBits(energy));
            h = mixStr(h, category);
            h = mixStr(h, group);
            for (Input in : inputs) {
                h = mixLong(h, in.count());
                for (String alt : in.alternatives()) h = mixStr(h, alt);
                h = mixLong(h, 0x55AA55AAL);
            }
            for (var e : returns.entrySet()) {
                h = mixStr(h, e.getKey());
                h = mixLong(h, e.getValue());
            }
            for (DamageWear dw : wear) {
                h = mixStr(h, dw.item());
                h = mixLong(h, Double.doubleToLongBits(dw.wearRatio()));
            }
            return splitMix64(h);
        }

        public boolean isSelfLoop() {
            return inputs.size() == 1 && inputs.getFirst().alternatives().size() == 1
                    && inputs.getFirst().alternatives().getFirst().equals(output);
        }
    }

    public record Atom(String item, String pool, boolean buy, boolean sell) {}

    public record Choice(double multiplier, List<Plan> alternatives) {
        public Choice {
            alternatives = List.copyOf(alternatives);
        }
    }

    /**
     * Compiled cost plan for a single recipe route.
     *
     * <p>Stores pre-sorted primitive {@link #fixedPools()} / {@link #fixedWeights()} arrays so fixed-basis
     * quotes (the 95%+ common path) evaluate with zero {@code Map} iteration and zero {@code Double} boxing.
     */
    public static final class Plan {
        private final String source;
        private final String[] fixedPools;
        private final double[] fixedWeights;
        private final Map<String, Double> weightsView;
        private final List<Choice> choices;
        private final List<Choice> returns;
        private final List<Choice> wear;
        private final double energy;
        private final boolean buy;
        private final boolean sell;
        private final int depth;
        private final Set<String> ancestors;
        private final Set<String> pools;
        private final int cachedHash;

        public Plan(String source, Map<String, Double> weights, List<Choice> choices, List<Choice> returns,
                    List<Choice> wear, double energy, boolean buy, boolean sell, int depth,
                    Set<String> ancestors, Set<String> pools) {
            this.source = Objects.requireNonNull(source, "source");
            TreeMap<String, Double> sorted = new TreeMap<>();
            if (weights != null) {
                weights.forEach((k, v) -> {
                    if (k != null && v != null && Double.isFinite(v) && v > 0.0) sorted.put(k, v);
                });
            }
            this.fixedPools = new String[sorted.size()];
            this.fixedWeights = new double[sorted.size()];
            int idx = 0;
            for (var e : sorted.entrySet()) {
                this.fixedPools[idx] = e.getKey();
                this.fixedWeights[idx] = e.getValue();
                idx++;
            }
            this.weightsView = Collections.unmodifiableMap(sorted);
            this.choices = choices == null ? List.of() : List.copyOf(choices);
            this.returns = returns == null ? List.of() : List.copyOf(returns);
            this.wear = wear == null ? List.of() : List.copyOf(wear);
            this.energy = energy;
            this.buy = buy;
            this.sell = sell;
            this.depth = depth;
            this.ancestors = ancestors == null ? Set.of() : Set.copyOf(ancestors);
            this.pools = pools == null ? Set.of() : Set.copyOf(pools);
            this.cachedHash = computeHash();
        }

        public Plan(String source, Map<String, Double> weights, List<Choice> choices, List<Choice> returns,
                    double energy, boolean buy, boolean sell, int depth, Set<String> ancestors, Set<String> pools) {
            this(source, weights, choices, returns, List.of(), energy, buy, sell, depth, ancestors, pools);
        }

        public String source() { return source; }
        public String[] fixedPools() { return fixedPools; }
        public double[] fixedWeights() { return fixedWeights; }
        public Map<String, Double> weights() { return weightsView; }
        public List<Choice> choices() { return choices; }
        public List<Choice> returns() { return returns; }
        public List<Choice> wear() { return wear; }
        public double energy() { return energy; }
        public boolean buy() { return buy; }
        public boolean sell() { return sell; }
        public int depth() { return depth; }
        public Set<String> ancestors() { return ancestors; }
        public Set<String> pools() { return pools; }
        public boolean isPureFixed() { return choices.isEmpty() && returns.isEmpty() && wear.isEmpty(); }

        public double fixedWeight(String pool) {
            int pos = Arrays.binarySearch(fixedPools, pool);
            return pos >= 0 ? fixedWeights[pos] : 0.0;
        }

        public Plan withSell(boolean nextSell) {
            if (this.sell == nextSell) return this;
            return new Plan(source, weightsView, choices, returns, wear, energy, buy, nextSell, depth, ancestors, pools);
        }

        private int computeHash() {
            int h = source.hashCode();
            h = 31 * h + Arrays.hashCode(fixedPools);
            h = 31 * h + Arrays.hashCode(fixedWeights);
            h = 31 * h + choices.hashCode();
            h = 31 * h + returns.hashCode();
            h = 31 * h + wear.hashCode();
            h = 31 * h + Double.hashCode(energy);
            h = 31 * h + (buy ? 1 : 0);
            h = 31 * h + (sell ? 1 : 0);
            return h;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Plan other)) return false;
            return buy == other.buy && sell == other.sell && depth == other.depth
                    && Double.compare(energy, other.energy) == 0
                    && source.equals(other.source)
                    && Arrays.equals(fixedPools, other.fixedPools)
                    && Arrays.equals(fixedWeights, other.fixedWeights)
                    && choices.equals(other.choices)
                    && returns.equals(other.returns)
                    && wear.equals(other.wear);
        }

        @Override
        public int hashCode() {
            return cachedHash;
        }
    }

    public record Topology(
            Map<String, List<Recipe>> incoming,
            Map<String, List<Recipe>> consumers,
            Map<String, Set<String>> components,
            Set<String> unsafeOutputs,
            Map<String, List<Recipe>> allCookingByInput
    ) {
        public Topology(Map<String, List<Recipe>> incoming, Map<String, List<Recipe>> consumers,
                        Map<String, Set<String>> components, Set<String> unsafeOutputs) {
            this(incoming, consumers, components, unsafeOutputs, Map.of());
        }

        public Topology {
            incoming = Map.copyOf(incoming);
            consumers = Map.copyOf(consumers);
            components = Map.copyOf(components);
            unsafeOutputs = Set.copyOf(unsafeOutputs);
            allCookingByInput = allCookingByInput == null ? Map.of() : Map.copyOf(allCookingByInput);
        }
    }

    public record Snapshot(
            Map<String, Atom> atoms,
            Map<String, List<Plan>> plans,
            Topology topology,
            Map<String, Set<String>> affected,
            Set<String> sellBlocked
    ) {
        public Snapshot {
            atoms = Map.copyOf(atoms);
            plans = Map.copyOf(plans);
            affected = Map.copyOf(affected);
            sellBlocked = Set.copyOf(sellBlocked);
        }

        public Map<String, List<Recipe>> incoming() { return topology.incoming(); }
        public Map<String, Set<String>> components() { return topology.components(); }

        /**
         * Exact Boolean DNF/CNF condition inheritance:
         * <ul>
         *   <li>Mandatory inputs inside a {@link Plan} combine via logical {@code AND} (set union);</li>
         *   <li>Alternative routes inside a {@link Choice} or across multiple {@link Plan}s combine via
         *       logical {@code OR} (set intersection — only conditions required by EVERY valid path!).</li>
         * </ul>
         */
        public Set<String> inheritConditions(String item, boolean buySide, Function<String, Set<String>> poolConditions) {
            List<Plan> itemPlans = plans.get(item);
            if (itemPlans == null || itemPlans.isEmpty()) return Set.of();
            Set<String> intersection = null;
            for (Plan plan : itemPlans) {
                if (buySide ? !plan.buy() : !plan.sell()) continue;
                Set<String> planConds = planConditions(plan, buySide, poolConditions);
                if (intersection == null) {
                    intersection = new LinkedHashSet<>(planConds);
                } else {
                    intersection.retainAll(planConds);
                }
                if (intersection.isEmpty()) return Set.of();
            }
            return intersection == null ? Set.of() : Collections.unmodifiableSet(intersection);
        }

        private static Set<String> planConditions(Plan plan, boolean buySide, Function<String, Set<String>> poolConditions) {
            Set<String> required = new LinkedHashSet<>();
            for (String pool : plan.fixedPools()) {
                Set<String> c = poolConditions.apply(pool);
                if (c != null) required.addAll(c);
            }
            for (Choice choice : plan.choices()) {
                Set<String> choiceCommon = null;
                for (Plan alt : choice.alternatives()) {
                    if (buySide && !alt.buy()) continue;
                    Set<String> altConds = planConditions(alt, buySide, poolConditions);
                    if (choiceCommon == null) choiceCommon = new LinkedHashSet<>(altConds);
                    else choiceCommon.retainAll(altConds);
                    if (choiceCommon.isEmpty()) break;
                }
                if (choiceCommon != null) required.addAll(choiceCommon);
            }
            return required;
        }
    }

    private RecipeGraphEngine() {}

    public static Snapshot build(List<Recipe> recipes, Map<String, Atom> atoms, int maxDepth, int maxPlans) {
        return build(analyze(recipes), atoms, maxDepth, maxPlans);
    }

    public static Topology analyze(List<Recipe> recipes) {
        return analyze(recipes, List.of());
    }

    /**
     * Builds recipe topology plus an index of ALL cooking edges (including Plan A cut cooking edges)
     * so {@link AtomEligibilityValidator} can detect Direction ② upgrades (listing {@code raw_iron} when
     * {@code iron_ingot} was previously cut and listed).
     */
    public static Topology analyze(List<Recipe> activeRecipes, List<Recipe> extraCutCookingRecipes) {
        List<Recipe> ordered = activeRecipes.stream()
                .filter(r -> !r.isSelfLoop())
                .sorted(Comparator.comparing(Recipe::key))
                .toList();
        Map<String, List<Recipe>> incoming = new HashMap<>();
        Map<String, LinkedHashSet<Recipe>> consumersSet = new HashMap<>();
        Map<String, Set<String>> reversible = new HashMap<>();
        Set<String> sellBlocked = new HashSet<>();
        Map<String, LinkedHashSet<Recipe>> cookingByInputSet = new HashMap<>();

        for (Recipe recipe : ordered) {
            incoming.computeIfAbsent(recipe.output(), _ -> new ArrayList<>()).add(recipe);
            for (Input input : recipe.inputs()) {
                for (String item : input.alternatives()) {
                    consumersSet.computeIfAbsent(item, _ -> new LinkedHashSet<>()).add(recipe);
                    if (recipe.cooking()) {
                        cookingByInputSet.computeIfAbsent(item, _ -> new LinkedHashSet<>()).add(recipe);
                    }
                }
            }
            for (String ret : recipe.returns().keySet()) {
                consumersSet.computeIfAbsent(ret, _ -> new LinkedHashSet<>()).add(recipe);
            }
            for (DamageWear dw : recipe.wear()) {
                consumersSet.computeIfAbsent(dw.item(), _ -> new LinkedHashSet<>()).add(recipe);
            }
            if (!recipe.safeSell()) sellBlocked.add(recipe.output());
            if (unary(recipe)) {
                String src = recipe.inputs().getFirst().alternatives().getFirst();
                reversible.computeIfAbsent(src, _ -> new HashSet<>()).add(recipe.output());
            }
        }
        if (extraCutCookingRecipes != null) {
            for (Recipe recipe : extraCutCookingRecipes) {
                if (!recipe.cooking() || recipe.isSelfLoop()) continue;
                for (Input input : recipe.inputs()) {
                    for (String item : input.alternatives()) {
                        cookingByInputSet.computeIfAbsent(item, _ -> new LinkedHashSet<>()).add(recipe);
                    }
                }
            }
        }

        Map<String, List<Recipe>> consumers = new HashMap<>(consumersSet.size());
        consumersSet.forEach((k, v) -> consumers.put(k, List.copyOf(v)));

        Map<String, Set<String>> components = new Components(reversible).find();
        for (var component : new HashSet<>(components.values())) {
            if (component.size() > 1 && !consistentRatios(component, consumers)) {
                component.forEach(components::remove);
            }
        }
        incoming.replaceAll((_, value) -> List.copyOf(value));
        Map<String, List<Recipe>> allCookingByInput = new HashMap<>(cookingByInputSet.size());
        cookingByInputSet.forEach((k, v) -> allCookingByInput.put(k, List.copyOf(v)));
        return new Topology(incoming, consumers, components, sellBlocked, allCookingByInput);
    }

    public static Snapshot build(Topology topology, Map<String, Atom> atoms, int maxDepth, int maxPlans) {
        int safeDepth = Math.max(1, maxDepth);
        int safePlans = Math.max(1, maxPlans);
        Map<String, List<Plan>> plans = new HashMap<>();
        Set<String> sellBlocked = new HashSet<>(topology.unsafeOutputs());
        var consumers = topology.consumers();

        atoms.forEach((item, atom) -> plans.put(item, List.of(new Plan("", Map.of(atom.pool(), 1.0), List.of(),
                List.of(), List.of(), 0.0, atom.buy(), atom.sell(), 0, Set.of(item), Set.of(atom.pool())))));

        Set<Recipe> pending = new LinkedHashSet<>();
        for (String item : new TreeSet<>(atoms.keySet())) {
            pending.addAll(consumers.getOrDefault(item, List.of()));
        }

        // Double-buffered order-independent relaxation: read from previous pass snapshot, merge after pass
        for (int depth = 1; depth <= safeDepth && !pending.isEmpty(); depth++) {
            Map<String, List<Plan>> readView = snapshotCopy(plans);
            Map<String, List<Plan>> proposals = new LinkedHashMap<>();
            for (Recipe recipe : pending) {
                if (atoms.containsKey(recipe.output())) continue;
                Plan plan = buildPlan(recipe, readView, depth);
                if (plan != null) {
                    proposals.computeIfAbsent(recipe.output(), _ -> new ArrayList<>()).add(plan);
                }
            }
            Set<Recipe> next = new LinkedHashSet<>();
            for (var entry : proposals.entrySet()) {
                String output = entry.getKey();
                List<Plan> existing = plans.computeIfAbsent(output, _ -> new ArrayList<>());
                boolean changed = false;
                for (Plan plan : entry.getValue()) {
                    if (existing.contains(plan)) continue;
                    // Reject if any existing route (same or different recipe) dominates this candidate
                    if (existing.stream().anyMatch(old -> dominates(old, plan))) continue;
                    boolean removedOld = existing.removeIf(old -> dominates(plan, old));
                    if (!removedOld) {
                        // Replace same-source route ONLY if not strictly worse
                        existing.removeIf(old -> old.source().equals(plan.source()) && !dominates(old, plan));
                    }
                    if (existing.size() >= safePlans) {
                        // Over-budget routes block sell recovery so a dropped cheaper route can never be exploited
                        sellBlocked.add(output);
                        continue;
                    }
                    existing.add(plan);
                    changed = true;
                }
                if (changed) {
                    existing.sort(Comparator.comparingInt(Plan::depth)
                            .thenComparingInt(p -> p.choices().size())
                            .thenComparing(Plan::source));
                    next.addAll(consumers.getOrDefault(output, List.of()));
                }
            }
            pending = next;
        }

        // Audit every incoming recipe for unpriced or non-buyable remainders (anti-arbitrage closure)
        topology.incoming().forEach((output, recipes) -> {
            if (atoms.containsKey(output)) return;
            for (var recipe : recipes) {
                if (recipe.returns().isEmpty()) continue;
                // Only block if all inputs of this recipe are craftable/available (otherwise recipe cannot be executed)
                boolean inputsCraftable = recipe.inputs().stream().allMatch(in ->
                        in.alternatives().stream().anyMatch(plans::containsKey));
                if (!inputsCraftable) continue;
                for (String retItem : recipe.returns().keySet()) {
                    List<Plan> retPlans = plans.get(retItem);
                    if (retPlans == null || retPlans.isEmpty() || retPlans.stream().noneMatch(Plan::buy)) {
                        sellBlocked.add(output);
                        break;
                    }
                }
            }
        });

        // Also block outputs that have at least one reachable sell=false recipe alongside a sell=true recipe
        plans.forEach((output, routes) -> {
            if (atoms.containsKey(output)) return;
            boolean hasSellFalse = false;
            boolean hasSellTrue = false;
            for (Plan p : routes) {
                if (p.sell()) hasSellTrue = true;
                else hasSellFalse = true;
            }
            if (hasSellFalse && hasSellTrue) {
                sellBlocked.add(output);
            }
        });

        // Transitively propagate sellBlocked to every non-atom consumer
        var unsafe = new ArrayDeque<>(sellBlocked);
        while (!unsafe.isEmpty()) {
            String cur = unsafe.removeFirst();
            for (Recipe consumer : consumers.getOrDefault(cur, List.of())) {
                if (!atoms.containsKey(consumer.output()) && sellBlocked.add(consumer.output())) {
                    unsafe.addLast(consumer.output());
                }
            }
        }

        // Hard invariant: enforce sell=false directly on every Plan of a sellBlocked output!
        Map<String, List<Plan>> finalPlans = new HashMap<>(plans.size());
        plans.forEach((item, routes) -> {
            if (sellBlocked.contains(item)) {
                finalPlans.put(item, routes.stream().map(p -> p.withSell(false)).toList());
            } else {
                finalPlans.put(item, List.copyOf(routes));
            }
        });

        Map<String, Set<String>> affected = new HashMap<>();
        finalPlans.forEach((item, routes) -> routes.forEach(route -> route.pools().forEach(pool ->
                affected.computeIfAbsent(pool, _ -> new TreeSet<>()).add(item))));
        affected.replaceAll((_, value) -> Set.copyOf(value));
        return new Snapshot(atoms, finalPlans, topology, affected, sellBlocked);
    }

    private static Map<String, List<Plan>> snapshotCopy(Map<String, List<Plan>> src) {
        Map<String, List<Plan>> copy = new HashMap<>(src.size() * 2);
        src.forEach((k, v) -> copy.put(k, List.copyOf(v)));
        return copy;
    }

    static boolean unary(Recipe recipe) {
        return !recipe.cooking() && recipe.returns().isEmpty() && recipe.wear().isEmpty()
                && recipe.safeSell() && recipe.energy() == 0.0
                && recipe.inputs().size() == 1 && recipe.inputs().getFirst().alternatives().size() == 1
                && !recipe.inputs().getFirst().alternatives().getFirst().equals(recipe.output());
    }

    private static boolean consistentRatios(Set<String> component, Map<String, List<Recipe>> consumers) {
        Map<String, Double> logWeights = new HashMap<>();
        var pending = new ArrayDeque<String>();
        String start = component.iterator().next();
        pending.add(start);
        logWeights.put(start, 0.0);
        while (!pending.isEmpty()) {
            String item = pending.removeFirst();
            for (Recipe recipe : consumers.getOrDefault(item, List.of())) {
                if (!unary(recipe) || !component.contains(recipe.output())) continue;
                double weight = logWeights.get(item) + Math.log((double) recipe.inputs().getFirst().count() / recipe.count());
                Double previous = logWeights.putIfAbsent(recipe.output(), weight);
                if (previous == null) pending.addLast(recipe.output());
                else if (Math.abs(previous - weight) > 1e-9) return false;
            }
        }
        return true;
    }

    private static Plan buildPlan(Recipe recipe, Map<String, List<Plan>> known, int limit) {
        Map<String, Double> fixed = new HashMap<>();
        Map<List<Plan>, Double> options = new LinkedHashMap<>();
        List<Choice> returns = new ArrayList<>();
        List<Choice> wearChoices = new ArrayList<>();
        Set<String> mandatoryAncestors = new HashSet<>();
        mandatoryAncestors.add(recipe.output());
        Set<String> pools = new HashSet<>();
        boolean buy = true;
        boolean sell = recipe.safeSell();
        int depth = 0;
        double energy = recipe.energy() / recipe.count();

        for (Input input : recipe.inputs()) {
            List<Plan> routes = alternatives(known, input.alternatives(), recipe.output(), limit);
            if (routes.isEmpty()) return null;
            double multiplier = (double) input.count() / recipe.count();
            buy &= routes.stream().anyMatch(Plan::buy);
            sell &= routes.stream().allMatch(Plan::sell);
            for (Plan route : routes) {
                pools.addAll(route.pools());
                depth = Math.max(depth, route.depth());
            }
            if (routes.size() == 1) {
                Plan route = routes.getFirst();
                mandatoryAncestors.addAll(route.ancestors());
                if (route.returns().isEmpty() && route.wear().isEmpty()) {
                    String[] rPools = route.fixedPools();
                    double[] rWeights = route.fixedWeights();
                    for (int i = 0; i < rPools.length; i++) {
                        fixed.merge(rPools[i], rWeights[i] * multiplier, Double::sum);
                    }
                    route.choices().forEach(choice -> options.merge(choice.alternatives(), choice.multiplier() * multiplier, Double::sum));
                    energy += route.energy() * multiplier;
                } else {
                    options.merge(routes, multiplier, Double::sum);
                }
            } else {
                // Only intersect ancestors across choice alternatives so one cyclic branch never poisons clean branches!
                Set<String> commonAncestors = null;
                for (Plan route : routes) {
                    if (commonAncestors == null) commonAncestors = new HashSet<>(route.ancestors());
                    else commonAncestors.retainAll(route.ancestors());
                    if (commonAncestors.isEmpty()) break;
                }
                if (commonAncestors != null) mandatoryAncestors.addAll(commonAncestors);
                options.merge(routes, multiplier, Double::sum);
            }
        }

        for (var remainder : recipe.returns().entrySet()) {
            List<Plan> routes = alternatives(known, List.of(remainder.getKey()), recipe.output(), limit);
            if (routes.isEmpty()) {
                sell = false;
                continue;
            }
            sell &= routes.stream().anyMatch(Plan::buy) && routes.stream().allMatch(Plan::buy);
            returns.add(new Choice((double) remainder.getValue() / recipe.count(), routes));
            for (Plan route : routes) {
                pools.addAll(route.pools());
                depth = Math.max(depth, route.depth());
            }
        }

        for (DamageWear dw : recipe.wear()) {
            List<Plan> routes = alternatives(known, List.of(dw.item()), recipe.output(), limit);
            if (routes.isEmpty()) continue; // Tool not priced -> 0 extra buy wear; sell is already 0 for wear!
            List<Plan> buyable = routes.stream().filter(Plan::buy).toList();
            if (!buyable.isEmpty()) {
                wearChoices.add(new Choice(dw.wearRatio() / recipe.count(), buyable));
                for (Plan route : buyable) {
                    pools.addAll(route.pools());
                    depth = Math.max(depth, route.depth());
                }
            }
        }

        List<Choice> choices = options.entrySet().stream()
                .map(e -> new Choice(e.getValue(), e.getKey()))
                .toList();
        return new Plan(recipe.key(), fixed, choices, returns, wearChoices, energy, buy, sell,
                depth + 1, mandatoryAncestors, pools);
    }

    private static List<Plan> alternatives(Map<String, List<Plan>> known, List<String> items, String output, int limit) {
        List<Plan> raw = new ArrayList<>();
        for (String item : items) {
            for (Plan plan : known.getOrDefault(item, List.of())) {
                if (plan.depth() < limit && !plan.ancestors().contains(output)) {
                    raw.add(plan);
                }
            }
        }
        if (raw.size() <= 1) return List.copyOf(raw);
        // Pareto-prune dominated alternatives right inside the ChoiceSlot (kills #wool dye loops instantly!)
        List<Plan> pruned = new ArrayList<>(raw.size());
        for (Plan candidate : raw) {
            if (pruned.contains(candidate)) continue;
            if (pruned.stream().anyMatch(existing -> dominates(existing, candidate))) continue;
            pruned.removeIf(existing -> dominates(candidate, existing));
            pruned.add(candidate);
        }
        pruned.sort(Comparator.comparingInt(Plan::depth)
                .thenComparingInt(p -> p.choices().size())
                .thenComparing(Plan::source));
        return List.copyOf(pruned);
    }

    /**
     * Returns {@code true} iff {@code a} is guaranteed to cost <= {@code b} under ALL possible market states
     * and carries at least equal buy/sell eligibility.
     */
    static boolean dominates(Plan a, Plan b) {
        if ((!a.buy() && b.buy()) || (!a.sell() && b.sell())) return false;
        if (!a.returns().isEmpty() || !b.returns().isEmpty() || !a.wear().isEmpty() || !b.wear().isEmpty()) {
            return a.choices().equals(b.choices()) && a.returns().equals(b.returns()) && a.wear().equals(b.wear())
                    && Arrays.equals(a.fixedPools(), b.fixedPools()) && Arrays.equals(a.fixedWeights(), b.fixedWeights())
                    && Double.compare(a.energy(), b.energy()) == 0 && a.depth() <= b.depth();
        }
        if (a.choices().equals(b.choices())
                && Arrays.equals(a.fixedPools(), b.fixedPools())
                && Arrays.equals(a.fixedWeights(), b.fixedWeights())
                && a.energy() <= b.energy() + 1e-12) {
            return a.depth() <= b.depth() || a.energy() < b.energy() - 1e-12;
        }
        // Pure-fixed plan A strictly dominates B (even if B has extra choices!) whenever A.energy <= B.energy
        // and every pool weight in A <= B's fixed weight for that pool (since B's choices add >= 0 cost).
        if (!a.choices().isEmpty()) return false;
        if (a.energy() > b.energy() + 1e-12) return false;
        String[] aPools = a.fixedPools();
        double[] aWeights = a.fixedWeights();
        for (int i = 0; i < aPools.length; i++) {
            if (aWeights[i] > b.fixedWeight(aPools[i]) + 1e-12) return false;
        }
        return true;
    }

    private static long mixStr(long h, String s) {
        if (s == null) return mixLong(h, 0L);
        for (int i = 0; i < s.length(); i++) {
            h ^= s.charAt(i);
            h *= 0x100000001B3L;
        }
        return h ^ 0xFFL;
    }

    private static long mixLong(long h, long v) {
        h ^= v;
        h *= 0x100000001B3L;
        return h;
    }

    public static long splitMix64(long z) {
        z += 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }

    private static final class Components {
        private final Map<String, Set<String>> edges;
        private final Map<String, Set<String>> result = new HashMap<>();
        private final Map<String, Integer> indices = new HashMap<>();
        private final Map<String, Integer> lows = new HashMap<>();
        private final ArrayDeque<String> stack = new ArrayDeque<>();
        private final Set<String> active = new HashSet<>();

        Components(Map<String, Set<String>> edges) { this.edges = edges; }

        Map<String, Set<String>> find() {
            for (String item : edges.keySet()) if (!indices.containsKey(item)) visit(item);
            return result;
        }

        private void visit(String item) {
            int index = indices.size();
            indices.put(item, index);
            lows.put(item, index);
            stack.push(item);
            active.add(item);
            for (String next : edges.getOrDefault(item, Set.of())) {
                if (!indices.containsKey(next)) {
                    visit(next);
                    lows.merge(item, lows.get(next), Math::min);
                } else if (active.contains(next)) {
                    lows.merge(item, indices.get(next), Math::min);
                }
            }
            if (lows.get(item) == index) {
                Set<String> members = new HashSet<>();
                String member;
                do {
                    member = stack.pop();
                    active.remove(member);
                    members.add(member);
                } while (!member.equals(item));
                Set<String> group = Set.copyOf(members);
                members.forEach(key -> result.put(key, group));
            }
        }
    }
}
