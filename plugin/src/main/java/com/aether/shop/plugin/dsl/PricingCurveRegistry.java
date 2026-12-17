package com.aether.shop.plugin.dsl;

import com.aether.config.yaml.YamlDocument;
import com.aether.registry.RegistrationHandle;
import com.aether.registry.SchemaDescriptor;
import com.aether.registry.SchemaDescriptor.FieldDescriptor;
import com.aether.registry.SchemaDescriptor.ParamKind;
import com.aether.registry.TypeBuilder;
import com.aether.shop.engine.pricing.PricingCurve;
import com.aether.shop.engine.pricing.RotationWindow;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.function.Function;

/**
 * Open {@link TypeBuilder}-driven pricing curve registry publishing self-describing
 * {@link SchemaDescriptor} metadata for all built-in and addon pricing curves.
 */
public final class PricingCurveRegistry {

    public record CurveBuildInput(
            String poolId,
            YamlDocument section,
            double baseValue,
            double minValue,
            double maxValue,
            double elasticityK,
            double spreadRate,
            PricingCurveRegistry registry
    ) {}

    private static final PricingCurveRegistry DEFAULTS = new PricingCurveRegistry();

    private final TypeBuilder<CurveBuildInput, PricingCurve> builder = new TypeBuilder<>();

    public PricingCurveRegistry() {
        registerBuiltins();
    }

    public static PricingCurveRegistry defaults() {
        return DEFAULTS;
    }

    private void registerBuiltins() {
        register("EXPONENTIAL_AMM",
                in -> new PricingCurve.ExponentialAmm(in.baseValue(), in.minValue(), in.maxValue(), in.elasticityK()),
                curveSchema("EXPONENTIAL_AMM", List.of(), "Exponential AMM bonding curve", List.of(
                        FieldDescriptor.number("base-value", false, 100.0, 0.01, null),
                        FieldDescriptor.number("min-value", false, 10.0, 0.01, null),
                        FieldDescriptor.number("max-value", false, 500.0, 0.01, null),
                        FieldDescriptor.number("elasticity-k", false, 0.85, 0.0, null)
                )));

        register("LOGISTIC_SIGMOID",
                in -> new PricingCurve.LogisticSigmoid(in.minValue(), in.maxValue(), Math.max(0.01, in.elasticityK())),
                curveSchema("LOGISTIC_SIGMOID", List.of("SIGMOID"), "Bounded logistic sigmoid curve", List.of(
                        FieldDescriptor.number("min-value", false, 10.0, 0.01, null),
                        FieldDescriptor.number("max-value", false, 500.0, 0.01, null),
                        FieldDescriptor.number("elasticity-k", false, 0.85, 0.01, null)
                )),
                "SIGMOID");

        register("HYPERBOLIC",
                in -> new PricingCurve.Hyperbolic(in.baseValue(), in.minValue(), in.maxValue()),
                curveSchema("HYPERBOLIC", List.of(), "Constant-product hyperbolic curve", List.of(
                        FieldDescriptor.number("base-value", false, 100.0, 0.01, null),
                        FieldDescriptor.number("min-value", false, 10.0, 0.01, null),
                        FieldDescriptor.number("max-value", false, 500.0, 0.01, null)
                )));

        register("FORMULA",
                in -> new PricingCurve.FormulaCurve(
                        in.section().getString("formula", "base"),
                        in.baseValue(), in.minValue(), in.maxValue(),
                        in.section().getString("max-sell-formula", null)),
                curveSchema("FORMULA", List.of(), "Compiled Java 25 math formula curve", List.of(
                        FieldDescriptor.formula("formula", true, "base"),
                        FieldDescriptor.formula("max-sell-formula", false, null),
                        FieldDescriptor.number("base-value", false, 100.0, 0.01, null),
                        FieldDescriptor.number("min-value", false, 10.0, 0.01, null),
                        FieldDescriptor.number("max-value", false, 500.0, 0.01, null)
                )));

        register("FLAT",
                in -> new PricingCurve.Flat(
                        in.baseValue(),
                        in.section().getDouble("sell-value", in.baseValue() * (1.0 - in.spreadRate()))),
                curveSchema("FLAT", List.of(), "Fixed buy/sell flat pricing", List.of(
                        FieldDescriptor.number("base-value", false, 100.0, 0.0, null),
                        FieldDescriptor.number("sell-value", false, null, 0.0, null)
                )));

        register("FLOAT_WINDOW",
                in -> new PricingCurve.FloatWindow(
                        in.minValue(), in.maxValue(),
                        RotationWindow.parse(in.section().getString("window-schedule", "4h")),
                        in.poolId().hashCode()),
                curveSchema("FLOAT_WINDOW", List.of(), "Deterministic periodic floating window", List.of(
                        FieldDescriptor.number("min-value", false, 10.0, 0.01, null),
                        FieldDescriptor.number("max-value", false, 500.0, 0.01, null),
                        FieldDescriptor.of("window-schedule", ParamKind.DURATION, false).withDefault("4h")
                )));

        register("PLAYER_SCALED",
                in -> {
                    YamlDocument s = in.section();
                    String delName = s.getString("delegate-curve", "EXPONENTIAL_AMM").trim().toUpperCase(Locale.ROOT);
                    if ("PLAYER_SCALED".equals(delName)) delName = "EXPONENTIAL_AMM";
                    PricingCurve delegate = in.registry().build(delName, in);
                    double ref = Math.max(1.0, s.getDouble("player-scale.ref-players", s.getDouble("ref-players", 30.0)));
                    double exp = s.getDouble("player-scale.exponent", s.getDouble("exponent", 0.5));
                    double minM = Math.max(0.05, s.getDouble("player-scale.min-mult", s.getDouble("min-mult", 0.5)));
                    double maxM = Math.max(minM, s.getDouble("player-scale.max-mult", s.getDouble("max-mult", 3.0)));
                    boolean scalePrice = s.getBoolean("player-scale.scale-price", s.getBoolean("scale-price", true));
                    return new PricingCurve.PlayerScaled(delegate, ref, exp, minM, maxM, scalePrice);
                },
                curveSchema("PLAYER_SCALED", List.of(), "Online-player scaled wrapper curve", List.of(
                        FieldDescriptor.string("delegate-curve", false, "EXPONENTIAL_AMM"),
                        FieldDescriptor.number("player-scale.ref-players", false, 30.0, 1.0, null),
                        FieldDescriptor.number("player-scale.exponent", false, 0.5, null, null),
                        FieldDescriptor.number("player-scale.min-mult", false, 0.5, 0.05, null),
                        FieldDescriptor.number("player-scale.max-mult", false, 3.0, 0.05, null),
                        FieldDescriptor.bool("player-scale.scale-price", false, true)
                )));
    }

    public RegistrationHandle register(
            String primaryKey,
            Function<CurveBuildInput, PricingCurve> factory,
            @Nullable SchemaDescriptor schema,
            String... aliases
    ) {
        return builder.register(Objects.requireNonNull(factory, "factory"), schema, primaryKey, aliases);
    }

    public PricingCurve build(@Nullable String curveName, CurveBuildInput input) {
        return builder.buildOrDefault(curveName, input,
                in -> new PricingCurve.ExponentialAmm(in.baseValue(), in.minValue(), in.maxValue(), in.elasticityK()));
    }

    public PricingCurve build(
            String poolId, String curveName, YamlDocument section,
            double baseVal, double minVal, double maxVal, double k, double spread
    ) {
        return build(curveName, new CurveBuildInput(poolId, section, baseVal, minVal, maxVal, k, spread, this));
    }

    public List<SchemaDescriptor> schemas() {
        return builder.schemas();
    }

    public TypeBuilder<CurveBuildInput, PricingCurve> typeBuilder() {
        return builder;
    }

    public int unregisterOwner(@Nullable String owner) {
        return builder.unregisterOwner(owner);
    }

    private static SchemaDescriptor curveSchema(String id, List<String> aliases, String summary, List<FieldDescriptor> fields) {
        return SchemaDescriptor.builder(id)
                .aliases(aliases)
                .category("pricing_curve")
                .owner("aethershop")
                .summary(summary)
                .fields(fields)
                .build();
    }
}
