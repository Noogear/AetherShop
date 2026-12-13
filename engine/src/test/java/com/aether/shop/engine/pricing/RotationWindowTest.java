package com.aether.shop.engine.pricing;

import org.junit.jupiter.api.Test;

import java.time.ZoneOffset;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies shorthand duration parsing, strict-future Cron matching, and window bucket stability in {@link RotationWindow}.
 */
class RotationWindowTest {

    @Test
    void shorthandDurationsAndDailyWindowAdvanceMonotonically() {
        RotationWindow w4h = RotationWindow.parse("4h", ZoneOffset.UTC);
        assertFalse(w4h.isCron());
        long t0 = ZonedDateTime.of(2026, 5, 1, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        long next = w4h.nextResetAfter(t0);
        assertTrue(next > t0);
        assertEquals(t0 + 4 * 3_600_000L, next);
        assertEquals(w4h.windowIndexAt(t0), w4h.windowIndexAt(t0 + 3_600_000L));
        assertNotEquals(w4h.windowIndexAt(t0), w4h.windowIndexAt(next));

        RotationWindow daily = RotationWindow.parse("daily", ZoneOffset.UTC);
        assertEquals(86_400_000L, daily.nextResetAfter(t0) - t0);
    }

    @Test
    void cronExpressionAlwaysReturnsStrictFutureInstant() {
        RotationWindow cron = RotationWindow.parse("cron:0 0 0,12 * * ?", ZoneOffset.UTC);
        assertTrue(cron.isCron());
        long exactNoon = ZonedDateTime.of(2026, 5, 1, 12, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        long next = cron.nextResetAfter(exactNoon);
        assertTrue(next > exactNoon, "Cron nextResetAfter must be strictly greater than now");
        long expectedMidnight = ZonedDateTime.of(2026, 5, 2, 0, 0, 0, 0, ZoneOffset.UTC).toInstant().toEpochMilli();
        assertEquals(expectedMidnight, next);
    }

    @Test
    void rejectsInvalidSpecs() {
        assertThrows(IllegalArgumentException.class, () -> RotationWindow.parse(""));
        assertThrows(IllegalArgumentException.class, () -> RotationWindow.parse("0h"));
        assertThrows(IllegalArgumentException.class, () -> RotationWindow.parse("10x"));
    }
}
