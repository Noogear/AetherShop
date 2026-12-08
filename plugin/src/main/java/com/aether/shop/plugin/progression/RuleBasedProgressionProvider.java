package com.aether.shop.plugin.progression;

import com.aether.shop.api.progression.OneBlockProgressionProvider;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;

import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Built-in default {@link OneBlockProgressionProvider} mapping configurable permission nodes
 * (e.g. {@code aethershop.phase.underground}) to ordered OneBlock phases and quota multipliers.
 * Automatically overridden at {@code ServicePriority.High} if a native {@code AetherOneBlock} addon loads.
 */
public final class RuleBasedProgressionProvider implements OneBlockProgressionProvider {

    public record PhaseRule(String id, int order, String permission, double quotaMultiplier) {}

    private volatile List<PhaseRule> phases;

    public RuleBasedProgressionProvider(List<PhaseRule> phases) {
        reload(phases);
    }

    public void reload(List<PhaseRule> nextPhases) {
        if (nextPhases == null || nextPhases.isEmpty()) {
            this.phases = List.of(new PhaseRule("plains", 0, "", 1.0));
        } else {
            this.phases = nextPhases.stream()
                    .sorted(Comparator.comparingInt(PhaseRule::order))
                    .toList();
        }
    }

    @Override
    public String providerId() {
        return "aethershop:rule_based";
    }

    @Override
    public Optional<ProgressionSnapshot> snapshot(UUID playerUuid) {
        if (playerUuid == null) return Optional.empty();
        List<PhaseRule> rules = this.phases;
        Player player = Bukkit.getServer() != null ? Bukkit.getPlayer(playerUuid) : null;
        PhaseRule highest = rules.getFirst();
        Set<String> unlocked = new LinkedHashSet<>();
        unlocked.add(highest.id());

        if (player != null) {
            for (PhaseRule rule : rules) {
                boolean has = rule.permission() == null || rule.permission().isBlank()
                        || player.hasPermission(rule.permission());
                if (has) {
                    unlocked.add(rule.id());
                    if (rule.order() >= highest.order()) {
                        highest = rule;
                    }
                }
            }
        }
        return Optional.of(new ProgressionSnapshot(
                highest.id(), highest.order(), 0L, unlocked, highest.quotaMultiplier()
        ));
    }
}
