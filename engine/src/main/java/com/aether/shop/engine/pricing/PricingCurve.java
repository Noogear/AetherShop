package com.aether.shop.engine.pricing;

import com.aether.economy.MoneyMath128;
import com.aether.math.FormulaSpec;
import org.jetbrains.annotations.Nullable;

import java.util.Objects;
import java.util.Set;

public interface PricingCurve {

    /** Summary bounds exposed to admin editors and diagnostics without instanceof switches. */
    record CurveBounds(double baseValue, double minValue, double maxValue) {}

    /** Canonical YAML type identifier for this pricing curve (e.g. {@code EXPONENTIAL_AMM}). */
    String typeId();

    default CurveBounds editorBounds() {
        return new CurveBounds(10.0, 1.0, 1000.0);
    }

    /** Optional dynamic context variables for formula and player-scaled curves. */
    record EvalContext(
            double buyPlayer,
            double sellPlayer,
            double buyServer,
            double sellServer,
            double onlinePlayers,
            double oneBlockPhase,
            long nowMs
    ) {
        public static final EvalContext EMPTY = new EvalContext(0, 0, 0, 0, 1, 0, 0L);
    }

    /** Instantaneous unit buy price (in major units) at given pool stock. */
    double unitBuyMajor(double stock, double median, EvalContext ctx);

    /** Integral over an ascending interval of continuous pool stock. */
    double integrateMajor(double low, double high, double median, EvalContext ctx);

    default double tradeMajor(boolean buy, double stock, double units, double impact,
                              double median, double spread, double discount, double tax, EvalContext ctx) {
        if (!Double.isFinite(units) || units <= 0.0 || !Double.isFinite(impact) || impact < 0.0
                || !Double.isFinite(stock) || !Double.isFinite(median) || median <= 0.0) {
            return 0.0;
        }
        double safeSpread = Math.clamp(spread, 0.0, 1.0);
        double safeDiscount = Math.clamp(discount, 0.0, 1.0);
        double safeTax = Math.clamp(tax, 0.0, 1.0);
        double shift = units * impact;
        double end = buy ? stock - shift : stock + shift;
        double value = shift == 0.0 || end == stock
                ? units * unitBuyMajor(stock, median, ctx)
                : integrateMajor(Math.min(stock, end), Math.max(stock, end), median, ctx) / impact;
        return Math.max(0.0, value * (1.0 - safeDiscount) * (buy ? 1.0 : (1.0 - safeSpread) * (1.0 - safeTax)));
    }

    public static long roundMinor(double major, int scale, boolean buy) {
        if (!Double.isFinite(major) || major <= 0.0) return 0L;
        double minor = major * MoneyMath128.pow10(scale);
        if (!Double.isFinite(minor) || minor <= 0.0) return 0L;
        if (minor >= (double) Long.MAX_VALUE) return Long.MAX_VALUE;
        return Math.max(0L, (long) (buy ? Math.ceil(minor - 1e-9) : Math.floor(minor + 1e-9)));
    }

    /** Whether pool stock must stay strictly >= 1.0 (Hyperbolic and wrappers around it). */
    default boolean requiresPositiveStockFloor() {
        return false;
    }

    /** Maximum number of items buyable given current stock and per-item step size. */
    default int maxBuyable(double currentStock, double stepUnits) {
        return Integer.MAX_VALUE;
    }

    default long quoteBuyMinor(double stock, int quantity, double step, double median,
                               int scale, double units, double discount, EvalContext ctx) {
        if (quantity <= 0 || !Double.isFinite(units) || units <= 0.0 || !Double.isFinite(step) || step < 0.0) {
            return 0L;
        }
        return roundMinor(tradeMajor(true, stock, quantity * units, step / units, median, 0.0, discount, 0.0, ctx),
                scale, true);
    }

    default long quoteSellMinor(double stock, int quantity, double step, double median,
                                int scale, double spread, double units, double discount,
                                double tax, EvalContext ctx) {
        if (quantity <= 0 || !Double.isFinite(units) || units <= 0.0 || !Double.isFinite(step) || step < 0.0) {
            return 0L;
        }
        return roundMinor(tradeMajor(false, stock, quantity * units, step / units, median, spread, discount, tax, ctx),
                scale, false);
    }

    record ExponentialAmm(double baseValue, double minValue, double maxValue, double elasticityK) implements PricingCurve {
        public ExponentialAmm {
            if (!Double.isFinite(baseValue) || baseValue <= 0.0) throw new IllegalArgumentException("baseValue must be > 0");
            if (!Double.isFinite(minValue) || minValue <= 0.0) throw new IllegalArgumentException("minValue must be > 0");
            if (!Double.isFinite(maxValue) || maxValue < minValue) throw new IllegalArgumentException("maxValue < minValue");
            if (!Double.isFinite(elasticityK) || elasticityK < 0.0) throw new IllegalArgumentException("elasticityK < 0");
        }

        @Override public String typeId() { return "EXPONENTIAL_AMM"; }
        @Override public CurveBounds editorBounds() { return new CurveBounds(baseValue, minValue, maxValue); }

        @Override
        public double unitBuyMajor(double stock, double median, EvalContext ctx) {
            double raw = baseValue * Math.exp(-elasticityK * (stock - median) / median);
            return Math.clamp(raw, minValue, maxValue);
        }

        @Override
        public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            if (!Double.isFinite(low) || !Double.isFinite(high) || low >= high || median <= 0.0) return 0.0;
            double rate = elasticityK / median;
            if (rate == 0.0) return (high - low) * Math.clamp(baseValue, minValue, maxValue);
            double upper = Math.clamp(median - (Math.log(maxValue) - Math.log(baseValue)) / rate, low, high);
            double lower = Math.clamp(median - (Math.log(minValue) - Math.log(baseValue)) / rate, upper, high);
            double width = lower - upper;
            double x = rate * width;
            double mid = width == 0.0 ? 0.0 : unitBuyMajor(upper, median, ctx)
                    * (x == 0.0 ? width : -Math.expm1(-x) / rate);
            return (upper - low) * maxValue + mid + (high - lower) * minValue;
        }
    }

    record LogisticSigmoid(double minValue, double maxValue, double elasticityK) implements PricingCurve {
        public LogisticSigmoid {
            if (!Double.isFinite(minValue) || minValue <= 0.0) throw new IllegalArgumentException("minValue <= 0");
            if (!Double.isFinite(maxValue) || maxValue < minValue) throw new IllegalArgumentException("maxValue < minValue");
            if (!Double.isFinite(elasticityK) || elasticityK < 0.0) throw new IllegalArgumentException("elasticityK < 0");
        }

        @Override public String typeId() { return "LOGISTIC_SIGMOID"; }
        @Override public CurveBounds editorBounds() { return new CurveBounds((minValue + maxValue) * 0.5, minValue, maxValue); }

        @Override
        public double unitBuyMajor(double stock, double median, EvalContext ctx) {
            return minValue + (maxValue - minValue) * sigmoid(-elasticityK * (stock - median) / median);
        }

        @Override
        public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            if (!Double.isFinite(low) || !Double.isFinite(high) || low >= high || median <= 0.0) return 0.0;
            double width = high - low;
            double rate = elasticityK / median;
            double x = rate * width;
            if (x == 0.0) return width * unitBuyMajor(low, median, ctx);
            double a = (low - median) * rate;
            double b = (high - median) * rate;
            double area = x <= 20 ? Math.log1p(sigmoid(-b) * Math.expm1(x))
                    : a >= 0 ? softplus(-a) - softplus(-b)
                    : b <= 0 ? x - (softplus(b) - softplus(a))
                    : -a + softplus(a) - softplus(-b);
            return width * minValue + (maxValue - minValue) * Math.clamp(area / rate, 0.0, width);
        }

        private static double sigmoid(double x) {
            if (x >= 0.0) {
                double e = Math.exp(-x);
                return 1.0 / (1.0 + e);
            }
            double e = Math.exp(x);
            return e / (1.0 + e);
        }

        private static double softplus(double x) {
            return x > 0.0 ? x + Math.log1p(Math.exp(-x)) : Math.log1p(Math.exp(x));
        }
    }

    record Hyperbolic(double baseValue, double minValue, double maxValue) implements PricingCurve {
        public Hyperbolic {
            if (!Double.isFinite(baseValue) || baseValue <= 0.0) throw new IllegalArgumentException("baseValue <= 0");
            if (!Double.isFinite(minValue) || minValue <= 0.0) throw new IllegalArgumentException("minValue <= 0");
            if (!Double.isFinite(maxValue) || maxValue < minValue) throw new IllegalArgumentException("maxValue < minValue");
        }

        @Override public String typeId() { return "HYPERBOLIC"; }
        @Override public CurveBounds editorBounds() { return new CurveBounds(baseValue, minValue, maxValue); }

        @Override
        public boolean requiresPositiveStockFloor() {
            return true;
        }

        @Override
        public int maxBuyable(double currentStock, double stepUnits) {
            if (currentStock <= 1.0 || stepUnits <= 0.0) return 0;
            return (int) Math.min(Integer.MAX_VALUE, Math.floor((currentStock - 1.0) / stepUnits));
        }

        @Override
        public double unitBuyMajor(double stock, double median, EvalContext ctx) {
            double raw = (median * baseValue) / Math.max(1.0, stock);
            return Math.clamp(raw, minValue, maxValue);
        }

        @Override
        public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            if (!Double.isFinite(low) || !Double.isFinite(high) || low >= high || median <= 0.0) return 0.0;
            double numerator = median * baseValue;
            double start = Math.clamp(Math.max(1.0, numerator / maxValue), low, high);
            double stop = Math.clamp(numerator / minValue, start, high);
            double middle = stop > start ? numerator * Math.log1p((stop - start) / start) : 0.0;
            return (start - low) * Math.clamp(numerator, minValue, maxValue) + middle + (high - stop) * minValue;
        }
    }

    // ==================== 4. FORMULA (Java 25 Hidden Class via aether-math + STATELESS_O1) ====================

    final class FormulaCurve implements PricingCurve {
        public static final String[] VARS = {
                "base", "stock", "median", "buy_player", "sell_player",
                "buy_server", "sell_server", "online", "phase"
        };
        private static final Set<String> STATEFUL_VARS = Set.of(
                "stock", "buy_player", "sell_player", "buy_server", "sell_server"
        );

        private final FormulaSpec spec;
        private final double baseValue;
        private final double minValue;
        private final double maxValue;
        private final boolean statelessO1;
        private final boolean dependsOnStock;
        private final @Nullable FormulaSpec maxSellSpec;

        public FormulaCurve(String expression, double baseValue, double minValue, double maxValue,
                            @Nullable String maxSellExpression) {
            this.spec = FormulaSpec.compile(expression, VARS);
            this.baseValue = baseValue;
            this.minValue = minValue;
            this.maxValue = maxValue;
            boolean stateful = false;
            boolean usesStock = false;
            for (String v : spec.referencedVariables()) {
                if (STATEFUL_VARS.contains(v)) stateful = true;
                if ("stock".equals(v)) usesStock = true;
            }
            this.statelessO1 = !stateful;
            this.dependsOnStock = usesStock;
            this.maxSellSpec = (maxSellExpression != null && !maxSellExpression.isBlank())
                    ? FormulaSpec.compile(maxSellExpression, VARS) : null;
        }

        @Override public String typeId() { return "FORMULA"; }
        @Override public CurveBounds editorBounds() { return new CurveBounds(baseValue, minValue, maxValue); }

        public boolean isStatelessO1() { return statelessO1; }
        public FormulaSpec spec() { return spec; }
        public @Nullable FormulaSpec maxSellSpec() { return maxSellSpec; }

        @Override
        public double unitBuyMajor(double stock, double median, EvalContext ctx) {
            double val = spec.evaluateOrDefault(baseValue,
                    baseValue, stock, median, ctx.buyPlayer(), ctx.sellPlayer(),
                    ctx.buyServer(), ctx.sellServer(), ctx.onlinePlayers(), ctx.oneBlockPhase());
            return Math.clamp(val, minValue, maxValue);
        }

        @Override
        public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            if (!Double.isFinite(low) || !Double.isFinite(high) || low >= high || median <= 0.0) return 0.0;
            double width = high - low;
            if (!dependsOnStock) return unitBuyMajor(low, median, ctx) * width;
            double panelLimit = Math.max(1.0, median * 0.5);
            if (width <= panelLimit) return quadrature(low, high, median, ctx);
            int panels = Math.clamp((int) Math.ceil(width / panelLimit), 2, 16);
            double step = width / panels;
            double total = 0.0;
            double a = low;
            for (int i = 0; i < panels; i++) {
                double b = (i == panels - 1) ? high : a + step;
                total += quadrature(a, b, median, ctx);
                a = b;
            }
            return total;
        }

        private double quadrature(double low, double high, double median, EvalContext ctx) {
            double radius = (high - low) * 0.5;
            double center = low + radius;
            double inner = radius * 0.3399810435848563;
            double outer = radius * 0.8611363115940526;
            return radius * (0.6521451548625461 * (unitBuyMajor(center - inner, median, ctx)
                    + unitBuyMajor(center + inner, median, ctx))
                    + 0.3478548451374539 * (unitBuyMajor(center - outer, median, ctx)
                    + unitBuyMajor(center + outer, median, ctx)));
        }
    }

    // ==================== 5. FLAT ====================

    record Flat(double buyValue, double sellValue) implements PricingCurve {
        public Flat {
            if (!Double.isFinite(buyValue) || buyValue < 0.0) throw new IllegalArgumentException("Invalid buyValue");
            if (!Double.isFinite(sellValue) || sellValue < 0.0) throw new IllegalArgumentException("Invalid sellValue");
            if (buyValue > 0.0 && sellValue > buyValue) sellValue = buyValue;
        }

        @Override public String typeId() { return "FLAT"; }
        @Override public CurveBounds editorBounds() { return new CurveBounds(buyValue, sellValue, buyValue); }

        @Override public double unitBuyMajor(double stock, double median, EvalContext ctx) { return buyValue; }
        @Override
        public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            if (!Double.isFinite(low) || !Double.isFinite(high) || low >= high) return 0.0;
            return buyValue * (high - low);
        }

        @Override
        public double tradeMajor(boolean buy, double stock, double units, double impact,
                                 double median, double spread, double discount, double tax, EvalContext ctx) {
            if (!Double.isFinite(units) || units <= 0.0) return 0.0;
            double safeSpread = Math.clamp(spread, 0.0, 1.0);
            double safeDiscount = Math.clamp(discount, 0.0, 1.0);
            double safeTax = Math.clamp(tax, 0.0, 1.0);
            if (buy) return units * buyValue * (1.0 - safeDiscount);
            double cap = buyValue == 0.0 || safeDiscount == 0.0 ? sellValue : buyValue * (1.0 - safeDiscount) * (1.0 - safeSpread);
            return units * Math.min(sellValue, cap) * (1.0 - safeTax);
        }
    }

    // ==================== 6. FLOAT_WINDOW ====================

    record FloatWindow(double minValue, double maxValue, RotationWindow window, long seed) implements PricingCurve {
        public FloatWindow {
            Objects.requireNonNull(window, "window");
            if (!Double.isFinite(minValue) || minValue <= 0.0 || maxValue < minValue) {
                throw new IllegalArgumentException("Invalid float window bounds");
            }
        }

        private double sampledPrice(long nowMs) {
            long bucket = window.windowIndexAt(nowMs);
            long z = bucket ^ (seed * 0x9E3779B97F4A7C15L);
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            z = z ^ (z >>> 31);
            double u = (z >>> 11) * 0x1.0p-53;
            return minValue + (maxValue - minValue) * u;
        }

        @Override public String typeId() { return "FLOAT_WINDOW"; }
        @Override public CurveBounds editorBounds() { return new CurveBounds((minValue + maxValue) * 0.5, minValue, maxValue); }

        @Override public double unitBuyMajor(double stock, double median, EvalContext ctx) { return sampledPrice(ctx.nowMs()); }
        @Override public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            if (!Double.isFinite(low) || !Double.isFinite(high) || low >= high) return 0.0;
            return sampledPrice(ctx.nowMs()) * (high - low);
        }
    }

    // ==================== 7. PLAYER_SCALED ====================

    record PlayerScaled(PricingCurve delegate, double refPlayers, double exponent,
                        double minMult, double maxMult, boolean scalePrice) implements PricingCurve {
        public PlayerScaled {
            Objects.requireNonNull(delegate, "delegate");
            if (refPlayers <= 0.0 || minMult <= 0.0 || maxMult < minMult) {
                throw new IllegalArgumentException("Invalid PlayerScaled parameters");
            }
        }

        @Override public String typeId() { return "PLAYER_SCALED"; }
        @Override public CurveBounds editorBounds() { return delegate.editorBounds(); }

        private double factor(EvalContext ctx) {
            double players = Math.max(1.0, ctx.onlinePlayers());
            return Math.clamp(Math.pow(players / refPlayers, exponent), minMult, maxMult);
        }

        @Override
        public double unitBuyMajor(double stock, double median, EvalContext ctx) {
            double f = factor(ctx);
            return scalePrice
                    ? delegate.unitBuyMajor(stock, median, ctx) * f
                    : delegate.unitBuyMajor(stock, median * f, ctx);
        }

        @Override
        public double integrateMajor(double low, double high, double median, EvalContext ctx) {
            double f = factor(ctx);
            return scalePrice ? delegate.integrateMajor(low, high, median, ctx) * f
                    : delegate.integrateMajor(low, high, median * f, ctx);
        }

        @Override
        public double tradeMajor(boolean buy, double stock, double units, double impact,
                                 double median, double spread, double discount, double tax, EvalContext ctx) {
            double f = factor(ctx);
            return scalePrice ? delegate.tradeMajor(buy, stock, units, impact, median, spread, discount, tax, ctx) * f
                    : delegate.tradeMajor(buy, stock, units, impact, median * f, spread, discount, tax, ctx);
        }

        @Override
        public boolean requiresPositiveStockFloor() {
            return delegate.requiresPositiveStockFloor();
        }

        @Override
        public int maxBuyable(double currentStock, double stepUnits) {
            return delegate.maxBuyable(currentStock, stepUnits);
        }
    }
}
