package com.aether.shop.engine.emc;

import com.aether.shop.engine.emc.RecipeGraphEngine.Recipe;
import com.aether.shop.engine.emc.RecipeGraphEngine.Snapshot;

import java.util.*;

/**
 * Computes the Missing Atom Leverage Radar ranking every unlisted base atom by:
 * {@code score = immediateUnlocks * 5 + transitiveReach} (strictly excluding already-unlocked outputs!).
 */
public final class MissingAtomAdvisor {
    public record Advice(String item, List<String> unlocks, int reach) {
        public long score() { return unlocks.size() * 5L + reach; }
    }

    private MissingAtomAdvisor() {}

    public static List<Advice> rank(Snapshot graph, int depth) {
        return rank(graph, depth, true);
    }

    public static List<Advice> rank(Snapshot graph, int depth, boolean allowSmeltingCut) {
        var recipes = graph.incoming().values().stream().flatMap(List::stream).toList();
        var active = graph.plans().keySet();
        var roots = new TreeSet<String>();
        Set<String> suppressedRawOres = new HashSet<>();

        for (Recipe recipe : recipes) {
            for (var input : recipe.inputs()) {
                for (String item : input.alternatives()) {
                    if (active.contains(item)) continue;
                    Set<String> component = graph.components().getOrDefault(item, Set.of(item));
                    List<Recipe> ext = component.stream()
                            .flatMap(k -> graph.incoming().getOrDefault(k, List.of()).stream())
                            .filter(edge -> !(RecipeGraphEngine.unary(edge)
                                    && component.contains(edge.inputs().getFirst().alternatives().getFirst())))
                            .toList();
                    if (ext.isEmpty()) {
                        roots.add(canonicalRepresentative(component));
                    } else if (allowSmeltingCut && ext.stream().allMatch(Recipe::cooking)) {
                        // In Plan A, if an unlisted ingot/gem is only produced by smelting unlisted ores (*_ore),
                        // recommend the practical ingot/gem directly instead of spamming deepslate_diamond_ore!
                        boolean allInputsOreBlocks = ext.stream()
                                .flatMap(e -> e.inputs().stream())
                                .flatMap(in -> in.alternatives().stream())
                                .allMatch(src -> !active.contains(src) && isOreBlock(src));
                        if (allInputsOreBlocks) {
                            roots.add(canonicalRepresentative(component));
                            ext.stream()
                                    .flatMap(e -> e.inputs().stream())
                                    .flatMap(in -> in.alternatives().stream())
                                    .forEach(suppressedRawOres::add);
                        }
                    }
                }
            }
        }
        roots.removeAll(suppressedRawOres);

        var rootList = List.copyOf(roots);
        var candidateByItem = new HashMap<String, BitSet>();
        var reachedByItem = new HashMap<String, BitSet>();
        for (int i = 0; i < rootList.size(); i++) {
            var bits = new BitSet(rootList.size());
            bits.set(i);
            String root = rootList.get(i);
            Set<String> comp = graph.components().getOrDefault(root, Set.of(root));
            for (String member : comp) {
                if (active.contains(member)) continue;
                candidateByItem.put(member, (BitSet) bits.clone());
                reachedByItem.put(member, (BitSet) bits.clone());
            }
        }

        var consumers = graph.topology().consumers();
        Set<Recipe> pending = new LinkedHashSet<>();
        for (String root : roots) {
            for (String member : graph.components().getOrDefault(root, Set.of(root))) {
                pending.addAll(consumers.getOrDefault(member, List.of()));
            }
        }

        for (int pass = 0; pass < Math.max(1, depth) && !pending.isEmpty(); pass++) {
            Set<Recipe> next = new LinkedHashSet<>();
            for (Recipe recipe : pending) {
                // Skip outputs already unlocked — never credit missing roots for already-active items!
                if (active.contains(recipe.output())) continue;
                BitSet unlock = null;
                BitSet reach = new BitSet(rootList.size());
                for (var input : recipe.inputs()) {
                    BitSet options = new BitSet(rootList.size());
                    boolean ready = false;
                    for (String item : input.alternatives()) {
                        if (active.contains(item)) {
                            ready = true;
                        } else {
                            BitSet available = candidateByItem.get(item);
                            if (available != null) options.or(available);
                            BitSet exposed = reachedByItem.get(item);
                            if (exposed != null) reach.or(exposed);
                        }
                    }
                    if (!ready) {
                        if (unlock == null) unlock = options;
                        else unlock.and(options);
                    }
                }
                boolean changed = false;
                if (!reach.isEmpty()) {
                    changed |= merge(reachedByItem, recipe.output(), reach);
                }
                if (unlock != null && !unlock.isEmpty()) {
                    changed |= merge(candidateByItem, recipe.output(), unlock);
                }
                if (changed) next.addAll(consumers.getOrDefault(recipe.output(), List.of()));
            }
            pending = next;
        }

        var unlocks = new ArrayList<List<String>>(rootList.size());
        for (int i = 0; i < rootList.size(); i++) unlocks.add(new ArrayList<>());
        candidateByItem.forEach((key, bits) -> bits.stream().forEach(index -> {
            if (!key.equals(rootList.get(index))) unlocks.get(index).add(key);
        }));
        int[] reachCounts = new int[rootList.size()];
        reachedByItem.forEach((key, bits) -> bits.stream().forEach(index -> {
            if (!key.equals(rootList.get(index))) reachCounts[index]++;
        }));

        var result = new ArrayList<Advice>(rootList.size());
        for (int i = 0; i < rootList.size(); i++) {
            Collections.sort(unlocks.get(i));
            result.add(new Advice(rootList.get(i), List.copyOf(unlocks.get(i)), reachCounts[i]));
        }
        result.sort(Comparator.comparingLong(Advice::score).reversed().thenComparing(Advice::item));
        return List.copyOf(result);
    }

    /** Picks primary item (e.g. {@code iron_ingot} over {@code iron_block}/{@code iron_nugget}, {@code diamond} over {@code diamond_block}). */
    static String canonicalRepresentative(Set<String> component) {
        if (component.size() == 1) return component.iterator().next();
        return component.stream()
                .min(Comparator.comparingInt(MissingAtomAdvisor::repPriority)
                        .thenComparingInt(String::length)
                        .thenComparing(Comparator.naturalOrder()))
                .orElseGet(() -> Collections.min(component));
    }

    private static int repPriority(String key) {
        if (key.endsWith("_ingot")) return 0;
        if (key.endsWith("_block") || key.endsWith("_nugget") || key.endsWith("hay_block")) return 2;
        return 1;
    }

    private static boolean isOreBlock(String key) {
        return key.endsWith("_ore") || key.endsWith("_ore_block");
    }

    private static boolean merge(Map<String, BitSet> byItem, String key, BitSet extra) {
        BitSet bits = byItem.computeIfAbsent(key, _ -> new BitSet());
        int previous = bits.cardinality();
        bits.or(extra);
        return bits.cardinality() != previous;
    }
}
