package com.aether.shop.engine.pricing;

import com.aether.economy.MoneyMath128;
import com.aether.economy.MoneyMath128.Rounding;
import com.aether.economy.ledger.CurrencyId;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Objects;

/**
 * Piecewise-integrated personal progressive sell soft-decay schedule with scale-safe secondary
 * bound currency conversion (e.g. {@code gold -> stardust}).
 *
 * <p>Because each sale is integrated across bracket thresholds {@code [usedBefore, usedBefore + gross]},
 * players cannot bypass soft decay by saving a single huge bulk sale right below a threshold.
 */
public final class ProgressiveSellSchedule {

    public record Bracket(
            long uptoPrimaryMinor, // Long.MAX_VALUE for infinity
            double mainRate,       // e.g. 1.00, 0.65, 0.30, 0.10
            @Nullable CurrencyId overflowCurrency,
            int overflowCurrencyScale,
            double overflowRate    // fraction of primary MAJOR value converted into overflow currency MAJOR units
    ) {
        public Bracket {
            if (uptoPrimaryMinor <= 0L) throw new IllegalArgumentException("uptoPrimaryMinor must be > 0");
            if (!Double.isFinite(mainRate) || mainRate < 0.0 || mainRate > 2.0) throw new IllegalArgumentException("Invalid mainRate");
            if (!Double.isFinite(overflowRate) || overflowRate < 0.0 || overflowRate > 10.0) throw new IllegalArgumentException("Invalid overflowRate");
            if (overflowCurrency != null && (overflowCurrencyScale < 0 || overflowCurrencyScale > 9)) {
                throw new IllegalArgumentException("Invalid overflowCurrencyScale");
            }
        }
    }

    public record SplitResult(
            long mainPayoutMinor,
            @Nullable CurrencyId overflowCurrency,
            long overflowPayoutMinor,
            long newUsedPrimaryMinor,
            double effectiveMainRate,
            double effectiveOverflowRate
    ) {}

    private final String trackerVar;
    private final int primaryScale;
    private final List<Bracket> brackets;
    private final RotationWindow resetWindow;

    public ProgressiveSellSchedule(String trackerVar, int primaryScale, List<Bracket> brackets, RotationWindow resetWindow) {
        this.trackerVar = Objects.requireNonNull(trackerVar, "trackerVar");
        this.primaryScale = primaryScale;
        this.brackets = List.copyOf(Objects.requireNonNull(brackets, "brackets"));
        this.resetWindow = Objects.requireNonNull(resetWindow, "resetWindow");
        if (this.brackets.isEmpty()) throw new IllegalArgumentException("At least one bracket required");
    }

    public String trackerVar() { return trackerVar; }
    public int primaryScale() { return primaryScale; }
    public List<Bracket> brackets() { return brackets; }
    public RotationWindow resetWindow() { return resetWindow; }

    /**
     * Integrates {@code grossPrimaryMinor} across personal progressive brackets starting at {@code usedPrimaryMinor},
     * scaling all bracket thresholds by {@code quotaMultiplier} (from {@code OneBlockProgressionProvider}).
     */
    public SplitResult apply(long usedPrimaryMinor, long grossPrimaryMinor, double quotaMultiplier) {
        if (grossPrimaryMinor <= 0L) {
            return new SplitResult(0L, null, 0L, Math.max(0L, usedPrimaryMinor), 1.0, 0.0);
        }
        double mult = Math.max(0.1, Double.isFinite(quotaMultiplier) ? quotaMultiplier : 1.0);
        long cursor = Math.max(0L, usedPrimaryMinor);
        long remaining = grossPrimaryMinor;

        long mainTotalMinor = 0L;
        CurrencyId overflowCurrency = null;
        double overflowMajorAcc = 0.0;
        int overflowScale = 0;

        for (Bracket bracket : brackets) {
            if (remaining <= 0L) break;
            long scaledCap = bracket.uptoPrimaryMinor() == Long.MAX_VALUE
                    ? Long.MAX_VALUE
                    : scaleCap(bracket.uptoPrimaryMinor(), mult);
            if (cursor >= scaledCap) {
                continue;
            }
            long room = scaledCap == Long.MAX_VALUE ? remaining : Math.min(remaining, scaledCap - cursor);
            if (room <= 0L) continue;

            long mainSlice = (long) Math.floor(room * bracket.mainRate() + 1e-9);
            mainTotalMinor = addClamped(mainTotalMinor, mainSlice);

            if (bracket.overflowCurrency() != null && bracket.overflowRate() > 0.0) {
                if (overflowCurrency == null) {
                    overflowCurrency = bracket.overflowCurrency();
                    overflowScale = bracket.overflowCurrencyScale();
                }
                if (overflowCurrency.equals(bracket.overflowCurrency())) {
                    // Convert primary minor -> primary major -> overflow major cleanly across differing scales
                    double primaryMajor = (double) room / (double) MoneyMath128.pow10(primaryScale);
                    overflowMajorAcc += primaryMajor * bracket.overflowRate();
                }
            }
            cursor = addClamped(cursor, room);
            remaining -= room;
        }

        // If any amount remained beyond finite last bracket, apply last bracket rates
        if (remaining > 0L) {
            Bracket last = brackets.getLast();
            long mainSlice = (long) Math.floor(remaining * last.mainRate() + 1e-9);
            mainTotalMinor = addClamped(mainTotalMinor, mainSlice);
            if (last.overflowCurrency() != null && last.overflowRate() > 0.0) {
                if (overflowCurrency == null) {
                    overflowCurrency = last.overflowCurrency();
                    overflowScale = last.overflowCurrencyScale();
                }
                if (overflowCurrency.equals(last.overflowCurrency())) {
                    double primaryMajor = (double) remaining / (double) MoneyMath128.pow10(primaryScale);
                    overflowMajorAcc += primaryMajor * last.overflowRate();
                }
            }
            cursor = addClamped(cursor, remaining);
        }

        long overflowMinor = (overflowCurrency != null && overflowMajorAcc > 0.0)
                ? MoneyMath128.fromDouble(overflowMajorAcc, overflowScale, Rounding.FLOOR)
                : 0L;
        if (overflowMinor <= 0L) {
            overflowCurrency = null;
        }
        double effMain = (double) mainTotalMinor / (double) grossPrimaryMinor;
        double primaryMajorGross = (double) grossPrimaryMinor / (double) MoneyMath128.pow10(primaryScale);
        double effOverflow = primaryMajorGross > 0.0 ? overflowMajorAcc / primaryMajorGross : 0.0;
        return new SplitResult(mainTotalMinor, overflowCurrency, overflowMinor, cursor, effMain, effOverflow);
    }

    /** Returns the instantaneous main-rate and overflow-rate at {@code usedPrimaryMinor} for UI lore hints. */
    public Bracket activeBracketAt(long usedPrimaryMinor, double quotaMultiplier) {
        double mult = Math.max(0.1, Double.isFinite(quotaMultiplier) ? quotaMultiplier : 1.0);
        long pos = Math.max(0L, usedPrimaryMinor);
        for (Bracket b : brackets) {
            long cap = b.uptoPrimaryMinor() == Long.MAX_VALUE ? Long.MAX_VALUE : scaleCap(b.uptoPrimaryMinor(), mult);
            if (pos < cap) return b;
        }
        return brackets.getLast();
    }

    public static ProgressiveSellSchedule oneBlockDefault(int primaryScale, @Nullable CurrencyId stardust, int stardustScale) {
        long p = MoneyMath128.pow10(primaryScale);
        return new ProgressiveSellSchedule(
                "daily_sell_income",
                primaryScale,
                List.of(
                        new Bracket(50_000L * p, 1.00, null, 0, 0.0),
                        new Bracket(150_000L * p, 0.65, stardust, stardustScale, 0.10),
                        new Bracket(350_000L * p, 0.30, stardust, stardustScale, 0.15),
                        new Bracket(Long.MAX_VALUE, 0.10, stardust, stardustScale, 0.20)
                ),
                RotationWindow.parse("cron:0 0 0 * * ?")
        );
    }

    private static long scaleCap(long baseCap, double mult) {
        double v = baseCap * mult;
        return (!Double.isFinite(v) || v >= (double) Long.MAX_VALUE) ? Long.MAX_VALUE : Math.max(1L, Math.round(v));
    }

    private static long addClamped(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }
}
