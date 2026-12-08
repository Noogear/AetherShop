package com.aether.shop.engine.emc;

import com.aether.shop.engine.emc.RecipeGraphEngine.Plan;
import com.aether.shop.engine.emc.RecipeGraphEngine.Recipe;
import com.aether.shop.engine.emc.RecipeGraphEngine.Snapshot;
import com.aether.shop.engine.emc.RecipeGraphEngine.Topology;

import java.util.*;

/**
 * Enforces the EMC mode invariant ("server owners may only list base atoms or uncraftable items")
 * with full Plan A bidirectional smelting conflict resolution:
 * <ul>
 *   <li>Direction ① ({@link SmeltingDirection#CUT_UPSTREAM}): listing {@code iron_ingot} while upstream
 *       {@code raw_iron} is neither listed nor derived -> prompts to cut smelting edges;</li>
 *   <li>Direction ② ({@link SmeltingDirection#DEMOTE_DOWNSTREAM}): listing {@code raw_iron} while downstream
 *       {@code iron_ingot} is already listed -> prompts to demote {@code iron_ingot} into derived (with smooth
 *       stock transfer) OR keep the cut;</li>
 *   <li>Full recursive {@link DependencyNode} tree + deduplicated {@code missingRootAtoms} for 1-click GUI onboarding.</li>
 * </ul>
 */
public final class AtomEligibilityValidator {
    public enum Status { ALLOWED_PURE_ROOT, ALLOWED_SCC_ANCHOR, NEEDS_SMELTING_CUT_CONFIRM, REJECTED_DERIVED }
    public enum SmeltingDirection { NONE, CUT_UPSTREAM, DEMOTE_DOWNSTREAM }

    public record DependencyNode(
            String item,
            boolean listed,
            boolean derived,
            boolean cuttableSmelting,
            List<DependencyNode> children
    ) {}

    public record Result(
            Status status,
            SmeltingDirection smeltingDirection,
            List<Recipe> incoming,
            List<String> downstreamListedAtoms,
            List<String> missingRootAtoms,
            List<String> sccSiblings,
            DependencyNode dependencyTree
    ) {
        public Result(Status status, List<Recipe> incoming) {
            this(status, SmeltingDirection.NONE, incoming, List.of(), List.of(), List.of(), null);
        }
    }

    private AtomEligibilityValidator() {}

    public static Result validate(String item, Snapshot graph, Set<String> listed, boolean strictRoot) {
        return validate(item, graph.topology(), graph.plans(), listed, strictRoot);
    }

    public static Result validate(String item, Topology graph, Set<String> listed, boolean strictRoot) {
        return validate(item, graph, Map.of(), listed, strictRoot);
    }

    public static Result validate(String item, Topology graph, Map<String, List<Plan>> activePlans,
                                  Set<String> listed, boolean strictRoot) {
        Set<String> component = graph.components().getOrDefault(item, Set.of(item));
        List<String> siblings = component.stream().filter(k -> !k.equals(item)).sorted().toList();
        var incoming = component.stream().sorted()
                .flatMap(key -> graph.incoming().getOrDefault(key, List.of()).stream())
                .filter(recipe -> !internal(recipe, component))
                .toList();

        // Already listed or same SCC already anchored
        if (component.stream().anyMatch(listed::contains)) {
            DependencyNode tree = buildTree(item, graph, activePlans, listed, new HashSet<>(), 0);
            return new Result(Status.REJECTED_DERIVED, SmeltingDirection.NONE, incoming,
                    List.of(), collectMissingRoots(tree), siblings, tree);
        }

        // Direction ②: pure root / SCC anchor, but downstream cooking leads to an already-listed atom (e.g. raw_iron -> iron_ingot)
        if (incoming.isEmpty()) {
            List<String> downstreamListed = findDownstreamCookedAtoms(component, graph, listed);
            if (!strictRoot && !downstreamListed.isEmpty()) {
                return new Result(Status.NEEDS_SMELTING_CUT_CONFIRM, SmeltingDirection.DEMOTE_DOWNSTREAM,
                        List.of(), downstreamListed, List.of(), siblings, null);
            }
            return new Result(component.size() > 1 ? Status.ALLOWED_SCC_ANCHOR : Status.ALLOWED_PURE_ROOT,
                    SmeltingDirection.NONE, List.of(), List.of(), List.of(), siblings, null);
        }

        // Direction ①: all external incoming recipes are cooking AND no upstream input is listed OR already derived!
        if (!strictRoot && incoming.stream().allMatch(Recipe::cooking)
                && incoming.stream()
                .flatMap(recipe -> recipe.inputs().stream())
                .flatMap(input -> input.alternatives().stream())
                .noneMatch(in -> listed.contains(in) || activePlans.containsKey(in))) {
            // Also record any downstream cooked atoms in case of 3-stage smelting chain
            List<String> downstreamListed = findDownstreamCookedAtoms(component, graph, listed);
            return new Result(Status.NEEDS_SMELTING_CUT_CONFIRM, SmeltingDirection.CUT_UPSTREAM,
                    incoming, downstreamListed, List.of(), siblings, null);
        }

        DependencyNode tree = buildTree(item, graph, activePlans, listed, new HashSet<>(), 0);
        return new Result(Status.REJECTED_DERIVED, SmeltingDirection.NONE, incoming,
                List.of(), collectMissingRoots(tree), siblings, tree);
    }

    private static List<String> findDownstreamCookedAtoms(Set<String> startComponent, Topology graph, Set<String> listed) {
        Set<String> visited = new HashSet<>(startComponent);
        Deque<String> queue = new ArrayDeque<>(startComponent);
        Set<String> found = new TreeSet<>();
        while (!queue.isEmpty()) {
            String cur = queue.removeFirst();
            List<Recipe> cookingEdges = new ArrayList<>(graph.allCookingByInput().getOrDefault(cur, List.of()));
            for (Recipe c : graph.consumers().getOrDefault(cur, List.of())) {
                if (c.cooking() && !cookingEdges.contains(c)) cookingEdges.add(c);
            }
            for (Recipe edge : cookingEdges) {
                String out = edge.output();
                Set<String> outComp = graph.components().getOrDefault(out, Set.of(out));
                for (String member : outComp) {
                    if (listed.contains(member)) {
                        found.add(member);
                    }
                    if (visited.add(member)) {
                        queue.addLast(member);
                    }
                }
            }
        }
        return List.copyOf(found);
    }

    private static DependencyNode buildTree(String item, Topology graph, Map<String, List<Plan>> activePlans,
                                            Set<String> listed, Set<String> stack, int depth) {
        boolean isListed = listed.contains(item);
        boolean isDerived = !isListed && activePlans.containsKey(item);
        if (isListed || depth >= 5 || !stack.add(item)) {
            return new DependencyNode(item, isListed, isDerived, false, List.of());
        }
        Set<String> component = graph.components().getOrDefault(item, Set.of(item));
        List<Recipe> ext = component.stream().sorted()
                .flatMap(k -> graph.incoming().getOrDefault(k, List.of()).stream())
                .filter(r -> !internal(r, component))
                .toList();
        if (ext.isEmpty()) {
            stack.remove(item);
            return new DependencyNode(item, false, isDerived, false, List.of());
        }
        boolean cuttable = ext.stream().allMatch(Recipe::cooking);
        // Pick the simplest representative recipe (fewest inputs)
        Recipe best = ext.stream().min(Comparator.comparingInt(r -> r.inputs().size())).orElse(ext.getFirst());
        List<DependencyNode> children = new ArrayList<>();
        Set<String> seenChild = new HashSet<>();
        for (var input : best.inputs()) {
            // Prefer already-listed/derived alternative if any, otherwise first alternative
            String chosen = input.alternatives().stream()
                    .filter(alt -> listed.contains(alt) || activePlans.containsKey(alt))
                    .findFirst()
                    .orElse(input.alternatives().getFirst());
            if (seenChild.add(chosen)) {
                children.add(buildTree(chosen, graph, activePlans, listed, stack, depth + 1));
            }
        }
        stack.remove(item);
        return new DependencyNode(item, false, isDerived, cuttable, List.copyOf(children));
    }

    private static List<String> collectMissingRoots(DependencyNode root) {
        if (root == null) return List.of();
        Set<String> missing = new LinkedHashSet<>();
        collectMissing(root, missing, true);
        return List.copyOf(missing);
    }

    private static void collectMissing(DependencyNode node, Set<String> out, boolean isRoot) {
        if (node.listed()) return;
        if (node.children().isEmpty()) {
            if (!isRoot) out.add(node.item());
            return;
        }
        for (DependencyNode child : node.children()) {
            collectMissing(child, out, false);
        }
    }

    private static boolean internal(Recipe recipe, Set<String> component) {
        return RecipeGraphEngine.unary(recipe)
                && component.contains(recipe.inputs().getFirst().alternatives().getFirst());
    }
}
