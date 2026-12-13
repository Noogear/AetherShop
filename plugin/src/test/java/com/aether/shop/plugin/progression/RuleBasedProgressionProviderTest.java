package com.aether.shop.plugin.progression;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies deterministic phase sorting, fallback defaults, and live rule reload in {@link RuleBasedProgressionProvider}.
 */
class RuleBasedProgressionProviderTest {

    @Test
    void sortsPhasesByOrderAndReloadsCleanly() {
        RuleBasedProgressionProvider provider = new RuleBasedProgressionProvider(List.of(
                new RuleBasedProgressionProvider.PhaseRule("nether", 2, "shop.phase.nether", 2.0),
                new RuleBasedProgressionProvider.PhaseRule("plains", 0, "", 1.0),
                new RuleBasedProgressionProvider.PhaseRule("cave", 1, "shop.phase.cave", 1.5)
        ));

        assertEquals("aethershop:rule_based", provider.providerId());
        assertTrue(provider.snapshot(null).isEmpty());

        var snap = provider.snapshot(UUID.randomUUID()).orElseThrow();
        assertEquals("plains", snap.currentPhaseId());
        assertEquals(0, snap.currentPhaseOrder());
        assertEquals(1.0, snap.quotaMultiplier(), 1e-9);
        assertTrue(snap.unlockedPhases().contains("plains"));

        // Empty reload falls back to safe default plains phase
        provider.reload(List.of());
        var fallback = provider.snapshot(UUID.randomUUID()).orElseThrow();
        assertEquals("plains", fallback.currentPhaseId());
        assertEquals(1.0, fallback.quotaMultiplier(), 1e-9);
    }
}
