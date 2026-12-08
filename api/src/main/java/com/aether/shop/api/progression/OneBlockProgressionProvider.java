package com.aether.shop.api.progression;

import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Decoupled OneBlock progression SPI.
 * AetherShop ships with a built-in {@code RuleBasedProgressionProvider}; a native
 * {@code AetherOneBlock} addon can override it at {@code ServicePriority.High}.
 */
public interface OneBlockProgressionProvider {
    ProgressionSnapshot DEFAULT_SNAPSHOT = new ProgressionSnapshot("plains", 0, 0L, Set.of("plains"), 1.0);

    record ProgressionSnapshot(
            String currentPhaseId,
            int currentPhaseOrder,
            long totalBlocksBroken,
            Set<String> unlockedPhases,
            double quotaMultiplier
    ) {
        public ProgressionSnapshot {
            unlockedPhases = Set.copyOf(unlockedPhases);
            if (currentPhaseId == null || currentPhaseId.isBlank() || currentPhaseOrder < 0 || totalBlocksBroken < 0L
                    || !Double.isFinite(quotaMultiplier) || quotaMultiplier <= 0.0) {
                throw new IllegalArgumentException("Invalid OneBlock progression snapshot");
            }
        }
    }

    String providerId();

    Optional<ProgressionSnapshot> snapshot(UUID playerUuid);

    default ProgressionSnapshot snapshotOrDefault(UUID playerUuid) {
        return snapshot(playerUuid).orElse(DEFAULT_SNAPSHOT);
    }
}
