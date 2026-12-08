package com.aether.shop.engine.pricing;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.BitSet;
import java.util.Locale;
import java.util.Objects;

/**
 * Deterministic reset schedule supporting both shorthand durations ({@code 30m}, {@code 4h}, {@code 12h}, {@code 7d})
 * and standard 5- or 6-field Cron expressions ({@code cron:0 0 0,12 * * ?}, {@code cron:0 0 0/4 * * ?}).
 * Always returns a strict future instant ({@code > now}) without truncation-to-minute bugs.
 */
public final class RotationWindow {
    private final String spec;
    private final ZoneId zone;
    private final long fixedDurationMs;
    private final CronMatcher cron;

    private RotationWindow(String spec, ZoneId zone, long fixedDurationMs, CronMatcher cron) {
        this.spec = spec;
        this.zone = zone;
        this.fixedDurationMs = fixedDurationMs;
        this.cron = cron;
    }

    public static RotationWindow parse(String rawSpec) {
        return parse(rawSpec, ZoneId.systemDefault());
    }

    public static RotationWindow parse(String rawSpec, ZoneId zone) {
        Objects.requireNonNull(rawSpec, "spec");
        Objects.requireNonNull(zone, "zone");
        String trimmed = rawSpec.trim();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("Empty rotation schedule");
        }
        String lower = trimmed.toLowerCase(Locale.ROOT);
        if (lower.startsWith("cron:")) {
            String expr = trimmed.substring(5).trim();
            return new RotationWindow(trimmed, zone, 0L, CronMatcher.parse(expr));
        }
        if (lower.equals("daily") || lower.equals("1d")) {
            return new RotationWindow(trimmed, zone, Duration.ofDays(1).toMillis(), null);
        }
        long durationMs = parseDurationMs(lower);
        if (durationMs <= 0L) {
            throw new IllegalArgumentException("Invalid rotation duration: " + rawSpec);
        }
        return new RotationWindow(trimmed, zone, durationMs, null);
    }

    public String spec() {
        return spec;
    }

    public boolean isCron() {
        return cron != null;
    }

    /** Returns the strict next trigger timestamp in epoch millis ({@code > nowMs}). */
    public long nextResetAfter(long nowMs) {
        if (cron != null) {
            return cron.nextAfter(Instant.ofEpochMilli(nowMs), zone).toEpochMilli();
        }
        long period = fixedDurationMs;
        long next = ((Math.floorDiv(nowMs, period)) + 1L) * period;
        return next <= nowMs ? nowMs + period : next;
    }

    /** Returns a stable bucket identifier for the window currently containing {@code nowMs}. */
    public long windowIndexAt(long nowMs) {
        if (cron != null) {
            return nextResetAfter(nowMs);
        }
        return Math.floorDiv(nowMs, fixedDurationMs);
    }

    public static long parseDurationMs(String raw) {
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.endsWith("ms")) {
            return Long.parseLong(s.substring(0, s.length() - 2).trim());
        }
        char unit = s.charAt(s.length() - 1);
        long value = Long.parseLong(s.substring(0, s.length() - 1).trim());
        if (value <= 0L) throw new IllegalArgumentException("Non-positive duration: " + raw);
        return switch (unit) {
            case 's' -> Duration.ofSeconds(value).toMillis();
            case 'm' -> Duration.ofMinutes(value).toMillis();
            case 'h' -> Duration.ofHours(value).toMillis();
            case 'd' -> Duration.ofDays(value).toMillis();
            case 'w' -> Duration.ofDays(value * 7L).toMillis();
            default -> throw new IllegalArgumentException("Unknown duration unit in: " + raw);
        };
    }

    private static final class CronMatcher {
        private final BitSet seconds;
        private final BitSet minutes;
        private final BitSet hours;
        private final BitSet daysOfMonth;
        private final BitSet months;
        private final BitSet daysOfWeek; // 1=Mon..7=Sun (ISO)
        private final boolean anyDom;
        private final boolean anyDow;

        private CronMatcher(BitSet seconds, BitSet minutes, BitSet hours,
                            BitSet daysOfMonth, BitSet months, BitSet daysOfWeek,
                            boolean anyDom, boolean anyDow) {
            this.seconds = seconds;
            this.minutes = minutes;
            this.hours = hours;
            this.daysOfMonth = daysOfMonth;
            this.months = months;
            this.daysOfWeek = daysOfWeek;
            this.anyDom = anyDom;
            this.anyDow = anyDow;
        }

        static CronMatcher parse(String expr) {
            String[] parts = expr.trim().split("\\s+");
            if (parts.length != 5 && parts.length != 6) {
                throw new IllegalArgumentException("Cron must have 5 or 6 fields: " + expr);
            }
            int off = parts.length == 6 ? 1 : 0;
            BitSet sec = off == 1 ? parseField(parts[0], 0, 59, false) : singleBit(0);
            BitSet min = parseField(parts[off], 0, 59, false);
            BitSet hr = parseField(parts[off + 1], 0, 23, false);
            String domStr = parts[off + 2];
            BitSet dom = parseField(domStr, 1, 31, false);
            BitSet mon = parseField(parts[off + 3], 1, 12, false);
            String dowStr = parts[off + 4];
            BitSet dow = parseField(dowStr, 0, 7, true);
            boolean anyDom = domStr.equals("*") || domStr.equals("?");
            boolean anyDow = dowStr.equals("*") || dowStr.equals("?");
            return new CronMatcher(sec, min, hr, dom, mon, dow, anyDom, anyDow);
        }

        Instant nextAfter(Instant now, ZoneId zone) {
            ZonedDateTime t = now.atZone(zone).truncatedTo(ChronoUnit.SECONDS).plusSeconds(1);
            int maxYear = t.getYear() + 5;
            while (t.getYear() <= maxYear) {
                int month = t.getMonthValue();
                if (!months.get(month)) {
                    int nextMonth = months.nextSetBit(month + 1);
                    t = nextMonth < 0
                            ? t.withYear(t.getYear() + 1).withMonth(months.nextSetBit(1)).withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0)
                            : t.withMonth(nextMonth).withDayOfMonth(1).withHour(0).withMinute(0).withSecond(0);
                    continue;
                }
                if (!matchesDay(t)) {
                    t = t.plusDays(1).withHour(0).withMinute(0).withSecond(0);
                    continue;
                }
                int hour = t.getHour();
                if (!hours.get(hour)) {
                    int nextHour = hours.nextSetBit(hour + 1);
                    t = nextHour < 0
                            ? t.plusDays(1).withHour(0).withMinute(0).withSecond(0)
                            : t.withHour(nextHour).withMinute(0).withSecond(0);
                    continue;
                }
                int minute = t.getMinute();
                if (!minutes.get(minute)) {
                    int nextMin = minutes.nextSetBit(minute + 1);
                    t = nextMin < 0
                            ? t.plusHours(1).withMinute(0).withSecond(0)
                            : t.withMinute(nextMin).withSecond(0);
                    continue;
                }
                int second = t.getSecond();
                if (!seconds.get(second)) {
                    int nextSec = seconds.nextSetBit(second + 1);
                    t = nextSec < 0
                            ? t.plusMinutes(1).withSecond(0)
                            : t.withSecond(nextSec);
                    continue;
                }
                return t.toInstant();
            }
            throw new IllegalStateException("Cron expression never triggers within 5 years");
        }

        private boolean matchesDay(ZonedDateTime t) {
            boolean domMatch = daysOfMonth.get(t.getDayOfMonth());
            boolean dowMatch = daysOfWeek.get(t.getDayOfWeek().getValue());
            if (anyDom && anyDow) return true;
            if (anyDom) return dowMatch;
            if (anyDow) return domMatch;
            return domMatch || dowMatch;
        }

        private static BitSet singleBit(int v) {
            BitSet bs = new BitSet(60);
            bs.set(v);
            return bs;
        }

        private static BitSet parseField(String field, int min, int max, boolean dayOfWeek) {
            BitSet bs = new BitSet(max + 2);
            if (field.equals("*") || field.equals("?")) {
                if (dayOfWeek) {
                    for (int i = 1; i <= 7; i++) bs.set(i);
                } else {
                    bs.set(min, max + 1);
                }
                return bs;
            }
            for (String token : field.split(",")) {
                int step = 1;
                String range = token;
                int slash = token.indexOf('/');
                if (slash >= 0) {
                    range = token.substring(0, slash);
                    step = Integer.parseInt(token.substring(slash + 1));
                    if (step <= 0) throw new IllegalArgumentException("Invalid cron step: " + field);
                }
                int start;
                int end;
                if (range.equals("*") || range.equals("?")) {
                    start = min;
                    end = max;
                } else {
                    int dash = range.indexOf('-');
                    if (dash >= 0) {
                        start = Integer.parseInt(range.substring(0, dash));
                        end = Integer.parseInt(range.substring(dash + 1));
                    } else {
                        start = Integer.parseInt(range);
                        end = slash >= 0 ? max : start;
                    }
                }
                if (start < min || end > max || start > end) {
                    throw new IllegalArgumentException("Cron range out of bounds [" + min + "," + max + "]: " + field);
                }
                for (int v = start; v <= end; v += step) {
                    if (dayOfWeek) {
                        // Normalize 0 and 7 both to ISO Sunday (7)
                        bs.set(v == 0 ? 7 : v);
                    } else {
                        bs.set(v);
                    }
                }
            }
            if (bs.isEmpty()) throw new IllegalArgumentException("Empty cron field: " + field);
            return bs;
        }
    }
}
