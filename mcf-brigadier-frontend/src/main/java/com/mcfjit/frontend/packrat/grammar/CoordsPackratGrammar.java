package com.mcfjit.frontend.packrat.grammar;

import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.RotExpr;

import java.util.Objects;
import java.util.Optional;

/**
 * Pure-functional Packrat grammars for Minecraft 3D coordinates ({@code Vec3} / {@code BlockPos}),
 * 2D coordinates ({@code Vec2}), and 2D rotations ({@code Rotation}).
 * <p>
 * Each coordinate axis is its own memoized {@link NamedRule} ({@code worldCoord} / {@code caretCoord}),
 * so editing a single axis in {@code ~$(dx) ~ ~$(dz)} reuses the two unchanged axes in O(1).
 * Enforces the Vanilla invariant that local ({@code ^}) and world ({@code ~}/absolute) coordinates
 * cannot be mixed in a {@code Vec3}.
 */
public final class CoordsPackratGrammar {

    public static final Atom<SingleCoord> WORLD_COORD = Atom.of("coords:world_coord");
    public static final Atom<SingleCoord> CARET_COORD = Atom.of("coords:caret_coord");
    public static final Atom<ParsedVec3> VEC3 = Atom.of("coords:vec3");
    public static final Atom<ParsedVec2> VEC2 = Atom.of("coords:vec2");
    public static final Atom<ParsedRotation> ROTATION = Atom.of("coords:rotation");

    private static final Atom<SingleCoord> AXIS_X = Atom.of("coords:axis_x");
    private static final Atom<SingleCoord> AXIS_Y = Atom.of("coords:axis_y");
    private static final Atom<SingleCoord> AXIS_Z = Atom.of("coords:axis_z");
    private static final Atom<Boolean> IS_LOCAL = Atom.of("coords:is_local");
    private static final Atom<SingleCoord> TOP_WORLD_COORD = Atom.of("coords:top_world_coord");
    private static final Atom<SingleCoord> TOP_CARET_COORD = Atom.of("coords:top_caret_coord");
    private static final Atom<ParsedVec3> TOP_VEC3 = Atom.of("coords:top_vec3");
    private static final Atom<ParsedVec2> TOP_VEC2 = Atom.of("coords:top_vec2");
    private static final Atom<ParsedRotation> TOP_ROTATION = Atom.of("coords:top_rotation");

    private CoordsPackratGrammar() {
    }

    /**
     * A single parsed coordinate axis.
     *
     * @param value      numeric coordinate value ({@code 0.0} for bare {@code ~} or {@code ^})
     * @param relative   {@code true} for {@code ~}-prefixed world-relative coordinates
     * @param local      {@code true} for {@code ^}-prefixed local coordinates
     * @param hasDecimal {@code true} if the parsed numeric literal included a decimal point {@code '.'}
     */
    public record SingleCoord(double value, boolean relative, boolean local, boolean hasDecimal) {
        public SingleCoord {
            if (relative && local) {
                throw new IllegalArgumentException("Coordinate cannot be both relative (~) and local (^)");
            }
            if (!Double.isFinite(value)) {
                throw new IllegalArgumentException("Coordinate value must be finite, got " + value);
            }
        }

        /** True iff this axis was parsed without a decimal point and fits in a 32-bit integer. */
        public boolean isIntegerCoord() {
            return !hasDecimal
                    && value >= Integer.MIN_VALUE
                    && value <= Integer.MAX_VALUE
                    && value == Math.rint(value);
        }

        /**
         * Converts this axis into an IR {@link CoordExpr.CoordComponent}, optionally applying
         * Vanilla {@code centerCorrect} ({@code +0.5} for dotless absolute coordinates only).
         */
        public CoordExpr.CoordComponent toCoordComponent(boolean centerCorrect) {
            if (local) {
                return CoordExpr.CoordComponent.local(value);
            }
            if (relative) {
                return CoordExpr.CoordComponent.relative(value);
            }
            double resolved = (centerCorrect && !hasDecimal) ? value + 0.5 : value;
            return CoordExpr.CoordComponent.absolute(resolved);
        }
    }

    /** Parsed 3D coordinates enforcing no mixing between local ({@code ^}) and world axes. */
    public record ParsedVec3(SingleCoord x, SingleCoord y, SingleCoord z, boolean local) {
        public ParsedVec3 {
            Objects.requireNonNull(x, "x");
            Objects.requireNonNull(y, "y");
            Objects.requireNonNull(z, "z");
            if (local) {
                if (!x.local() || !y.local() || !z.local()) {
                    throw new IllegalArgumentException("Local Vec3 requires all axes to be local (^)");
                }
            } else if (x.local() || y.local() || z.local()) {
                throw new IllegalArgumentException("World Vec3 cannot contain local (^) axes");
            }
        }

        /**
         * Returns {@code true} if all axes satisfy Vanilla {@code BlockPosArgument} integer rules
         * (local {@code ^} and relative {@code ~} coordinates allow decimals; only absolute axes require integers).
         */
        public boolean isValidIntCoords() {
            if (local) {
                return true;
            }
            return (x.relative() || x.isIntegerCoord())
                    && (y.relative() || y.isIntegerCoord())
                    && (z.relative() || z.isIntegerCoord());
        }

        /** Converts to {@link CoordExpr} with no center correction and no integer restriction. */
        public CoordExpr toCoordExpr() {
            return toCoordExpr(false, false);
        }

        /** Converts to {@link CoordExpr}, optionally applying Vanilla X/Z center correction (never Y). */
        public CoordExpr toCoordExpr(boolean centerCorrect) {
            return toCoordExpr(centerCorrect, false);
        }

        /**
         * Converts to {@link CoordExpr}, applying Vanilla {@code centerCorrect} (dotless absolute
         * X and Z get {@code +0.5}; Y is never centered) and optional {@code intCoords} validation
         * (rejecting non-integer world coordinates while still allowing decimal local {@code ^} coords).
         *
         * @throws IllegalArgumentException if {@code intCoords} is {@code true} and a world axis has decimals
         */
        public CoordExpr toCoordExpr(boolean centerCorrect, boolean intCoords) {
            if (intCoords && !isValidIntCoords()) {
                throw new IllegalArgumentException("Non-integer coordinates rejected when intCoords=true: " + this);
            }
            if (local) {
                return new CoordExpr(
                        CoordExpr.CoordComponent.local(x.value()),
                        CoordExpr.CoordComponent.local(y.value()),
                        CoordExpr.CoordComponent.local(z.value())
                );
            }
            return new CoordExpr(
                    x.toCoordComponent(centerCorrect),
                    y.toCoordComponent(false),
                    z.toCoordComponent(centerCorrect)
            );
        }

        /** Non-throwing variant of {@link #toCoordExpr(boolean, boolean)}. */
        public Optional<CoordExpr> tryToCoordExpr(boolean centerCorrect, boolean intCoords) {
            if (intCoords && !isValidIntCoords()) {
                return Optional.empty();
            }
            return Optional.of(toCoordExpr(centerCorrect, false));
        }
    }

    /** Parsed 2D world coordinates ({@code x z}; local {@code ^} coordinates are disallowed). */
    public record ParsedVec2(SingleCoord x, SingleCoord z) {
        public ParsedVec2 {
            Objects.requireNonNull(x, "x");
            Objects.requireNonNull(z, "z");
            if (x.local() || z.local()) {
                throw new IllegalArgumentException("Vec2 cannot contain local (^) coordinates");
            }
        }

        public double resolvedX(boolean centerCorrect) {
            return (!x.relative() && centerCorrect && !x.hasDecimal()) ? x.value() + 0.5 : x.value();
        }

        public double resolvedZ(boolean centerCorrect) {
            return (!z.relative() && centerCorrect && !z.hasDecimal()) ? z.value() + 0.5 : z.value();
        }

        /**
         * Returns {@code true} if both axes satisfy Vanilla {@code ColumnPosArgument} integer rules
         * (relative {@code ~} coordinates allow decimals; only absolute axes require integers).
         */
        public boolean isValidIntCoords() {
            return (x.relative() || x.isIntegerCoord())
                    && (z.relative() || z.isIntegerCoord());
        }
    }

    /** Parsed 2D rotation ({@code yaw pitch}; local {@code ^} coordinates are disallowed). */
    public record ParsedRotation(SingleCoord yaw, SingleCoord pitch) {
        public ParsedRotation {
            Objects.requireNonNull(yaw, "yaw");
            Objects.requireNonNull(pitch, "pitch");
            if (yaw.local() || pitch.local()) {
                throw new IllegalArgumentException("Rotation cannot contain local (^) coordinates");
            }
        }

        public RotExpr toRotExpr() {
            return new RotExpr(
                    yaw.relative()
                            ? RotExpr.RotComponent.relative((float) yaw.value())
                            : RotExpr.RotComponent.absolute((float) yaw.value()),
                    pitch.relative()
                            ? RotExpr.RotComponent.relative((float) pitch.value())
                            : RotExpr.RotComponent.absolute((float) pitch.value())
            );
        }
    }

    /** Handles to the installed coordinate rules in a {@link Dictionary}. */
    public record CoordsRules<S extends TrackedInput>(
            NamedRule<S, SingleCoord> worldCoordRule,
            NamedRule<S, SingleCoord> caretCoordRule,
            NamedRule<S, ParsedVec3> vec3Rule,
            NamedRule<S, ParsedVec2> vec2Rule,
            NamedRule<S, ParsedRotation> rotationRule
    ) {
    }

    /** Installs (idempotently) all coordinate rules into {@code dict}. */
    public static <S extends TrackedInput> CoordsRules<S> install(Dictionary<S> dict) {
        Objects.requireNonNull(dict, "dict");
        if (GrammarSupport.isBound(dict, VEC3)) {
            return new CoordsRules<>(
                    dict.getOrThrow(WORLD_COORD),
                    dict.getOrThrow(CARET_COORD),
                    dict.getOrThrow(VEC3),
                    dict.getOrThrow(VEC2),
                    dict.getOrThrow(ROTATION)
            );
        }

        NamedRule<S, SingleCoord> worldCoordRule = dict.put(WORLD_COORD, worldCoordRule());
        NamedRule<S, SingleCoord> caretCoordRule = dict.put(CARET_COORD, caretCoordRule());

        Term<S> sp = StringTerms.character(' ');

        NamedRule<S, ParsedVec3> vec3Rule = dict.put(
                VEC3,
                Term.alternative(
                        Term.sequence(
                                Term.named(caretCoordRule, AXIS_X),
                                Term.cut(),
                                sp,
                                Term.named(caretCoordRule, AXIS_Y),
                                sp,
                                Term.named(caretCoordRule, AXIS_Z),
                                Term.marker(IS_LOCAL, Boolean.TRUE)
                        ),
                        Term.sequence(
                                Term.named(worldCoordRule, AXIS_X),
                                sp,
                                Term.named(worldCoordRule, AXIS_Y),
                                sp,
                                Term.named(worldCoordRule, AXIS_Z),
                                Term.marker(IS_LOCAL, Boolean.FALSE)
                        )
                ),
                scope -> new ParsedVec3(
                        scope.getOrThrow(AXIS_X),
                        scope.getOrThrow(AXIS_Y),
                        scope.getOrThrow(AXIS_Z),
                        scope.getOrThrow(IS_LOCAL)
                )
        );

        NamedRule<S, ParsedVec2> vec2Rule = dict.put(
                VEC2,
                Term.sequence(
                        Term.named(worldCoordRule, AXIS_X),
                        sp,
                        Term.named(worldCoordRule, AXIS_Z)
                ),
                scope -> new ParsedVec2(scope.getOrThrow(AXIS_X), scope.getOrThrow(AXIS_Z))
        );

        NamedRule<S, ParsedRotation> rotationRule = dict.put(
                ROTATION,
                Term.sequence(
                        Term.named(worldCoordRule, AXIS_X),
                        sp,
                        Term.named(worldCoordRule, AXIS_Y)
                ),
                scope -> {
                    SingleCoord yaw = scope.getOrThrow(AXIS_X);
                    SingleCoord pitch = scope.getOrThrow(AXIS_Y);
                    if (!Float.isFinite((float) yaw.value()) || !Float.isFinite((float) pitch.value())) {
                        return null;
                    }
                    return new ParsedRotation(yaw, pitch);
                }
        );

        return new CoordsRules<>(worldCoordRule, caretCoordRule, vec3Rule, vec2Rule, rotationRule);
    }

    public static <S extends TrackedInput> Grammar<S, SingleCoord> createWorldCoordGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        CoordsRules<S> rules = install(dict);
        NamedRule<S, SingleCoord> top = dict.put(
                TOP_WORLD_COORD,
                Term.sequence(Term.named(rules.worldCoordRule(), TOP_WORLD_COORD), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_WORLD_COORD)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, SingleCoord> createCaretCoordGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        CoordsRules<S> rules = install(dict);
        NamedRule<S, SingleCoord> top = dict.put(
                TOP_CARET_COORD,
                Term.sequence(Term.named(rules.caretCoordRule(), TOP_CARET_COORD), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_CARET_COORD)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, ParsedVec3> createVec3Grammar() {
        Dictionary<S> dict = new Dictionary<>();
        CoordsRules<S> rules = install(dict);
        NamedRule<S, ParsedVec3> top = dict.put(
                TOP_VEC3,
                Term.sequence(Term.named(rules.vec3Rule(), TOP_VEC3), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_VEC3)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, ParsedVec2> createVec2Grammar() {
        Dictionary<S> dict = new Dictionary<>();
        CoordsRules<S> rules = install(dict);
        NamedRule<S, ParsedVec2> top = dict.put(
                TOP_VEC2,
                Term.sequence(Term.named(rules.vec2Rule(), TOP_VEC2), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_VEC2)
        );
        return new Grammar<>(dict, top);
    }

    public static <S extends TrackedInput> Grammar<S, ParsedRotation> createRotationGrammar() {
        Dictionary<S> dict = new Dictionary<>();
        CoordsRules<S> rules = install(dict);
        NamedRule<S, ParsedRotation> top = dict.put(
                TOP_ROTATION,
                Term.sequence(Term.named(rules.rotationRule(), TOP_ROTATION), StringTerms.eof()),
                scope -> scope.getOrThrow(TOP_ROTATION)
        );
        return new Grammar<>(dict, top);
    }

    // ---- Axis Rules ----

    private static <S extends TrackedInput> Rule<S, SingleCoord> worldCoordRule() {
        return state -> {
            S input = state.input();
            if (!input.canRead()) {
                return null;
            }
            int start = input.cursor();
            if (input.consumeChar('~')) {
                if (!input.canRead() || input.peek() == ' ') {
                    return new SingleCoord(0.0, true, false, false);
                }
                GrammarSupport.ParsedDouble num = GrammarSupport.readBrigadierDouble(input);
                if (num == null || (input.canRead() && input.peek() != ' ')) {
                    input.setCursor(start);
                    return null;
                }
                return new SingleCoord(num.value(), true, false, num.hasDecimal());
            }
            GrammarSupport.ParsedDouble num = GrammarSupport.readBrigadierDouble(input);
            if (num == null || (input.canRead() && input.peek() != ' ')) {
                input.setCursor(start);
                return null;
            }
            return new SingleCoord(num.value(), false, false, num.hasDecimal());
        };
    }

    private static <S extends TrackedInput> Rule<S, SingleCoord> caretCoordRule() {
        return Rule.startingWith(new char[]{'^'}, false, state -> {
            S input = state.input();
            int start = input.cursor();
            if (!input.consumeChar('^')) {
                return null;
            }
            if (!input.canRead() || input.peek() == ' ') {
                return new SingleCoord(0.0, false, true, false);
            }
            GrammarSupport.ParsedDouble num = GrammarSupport.readBrigadierDouble(input);
            if (num == null || (input.canRead() && input.peek() != ' ')) {
                input.setCursor(start);
                return null;
            }
            return new SingleCoord(num.value(), false, true, num.hasDecimal());
        });
    }
}
