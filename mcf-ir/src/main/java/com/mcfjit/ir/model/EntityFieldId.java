package com.mcfjit.ir.model;

/**
 * Canonical MC-version-independent entity field identifiers.
 * Adapters map these enum constants to version-specific getters/setters
 * (e.g., direct entity accessor methods instead of full entity NBT serialization).
 */
public enum EntityFieldId {
    POS_XYZ,
    POS_X,
    POS_Y,
    POS_Z,
    ROT_YP,
    ROT_YAW,
    ROT_PITCH,
    MOTION_XYZ,
    MOTION_X,
    MOTION_Y,
    MOTION_Z,
    HEALTH,
    ABSORPTION,
    DISPLAY_TRANSFORMATION,
    DISPLAY_INTERPOLATION,
    DISPLAY_START_INTERPOLATION,
    DISPLAY_BRIGHTNESS,
    DISPLAY_VIEW_RANGE,
    NO_GRAVITY,
    INVULNERABLE,
    SILENT,
    GLOWING,
    ON_FIRE,
    ON_GROUND,
    AIR,
    FALL_DISTANCE,
    SELECTED_ITEM_SLOT,
    NO_AI,
    CUSTOM_NAME_VISIBLE,
    CUSTOM_DATA,
    CUSTOM_MERGE,
    TAGS,
    PASSENGERS,
    // === VANILLA COMMAND COVERAGE ===
    EQUIPMENT,
    ACTIVE_EFFECTS,
    ATTRIBUTES,
    GAMEMODE,
    TEAM,
    XP;

    /**
     * Single-bit identifier for this specific enum constant (without composite expansion).
     * Useful when checking fine-grained component overlap or {@code name=} residual-merge targets.
     */
    public long singleBit() {
        return 1L << this.ordinal();
    }

    public static final long ALL_POS_MASK =
            (1L << POS_XYZ.ordinal()) | (1L << POS_X.ordinal()) | (1L << POS_Y.ordinal()) | (1L << POS_Z.ordinal());

    public static final long ALL_ROT_MASK =
            (1L << ROT_YP.ordinal()) | (1L << ROT_YAW.ordinal()) | (1L << ROT_PITCH.ordinal());

    public static final long ALL_MOTION_MASK =
            (1L << MOTION_XYZ.ordinal()) | (1L << MOTION_X.ordinal()) | (1L << MOTION_Y.ordinal()) | (1L << MOTION_Z.ordinal());

    /**
     * Returns the hierarchical bitmask of all entity fields covered by this field ID.
     * Composite fields return the bitwise OR of their component masks ({@link #POS_XYZ} &rarr; {@link #ALL_POS_MASK},
     * {@link #ROT_YP} &rarr; {@link #ALL_ROT_MASK}, {@link #MOTION_XYZ} &rarr; {@link #ALL_MOTION_MASK},
     * {@link #CUSTOM_MERGE} &rarr; {@code -1L}), guaranteeing sound alias/conflict intersection!
     */
    public long bitMask() {
        return switch (this) {
            case POS_XYZ -> ALL_POS_MASK;
            case ROT_YP -> ALL_ROT_MASK;
            case MOTION_XYZ -> ALL_MOTION_MASK;
            case CUSTOM_MERGE -> -1L;
            default -> 1L << this.ordinal();
        };
    }

    /**
     * Canonical {@link ValueType} for this entity field (single source of truth across IR, passes, and codegen).
     */
    public ValueType valueType() {
        return switch (this) {
            case POS_XYZ, MOTION_XYZ -> ValueType.VEC3;
            case POS_X, POS_Y, POS_Z,
                 MOTION_X, MOTION_Y, MOTION_Z,
                 HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE, FALL_DISTANCE -> ValueType.DOUBLE;
            case ROT_YP -> ValueType.VEC2;
            case ROT_YAW, ROT_PITCH -> ValueType.FLOAT;
            case DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, DISPLAY_BRIGHTNESS,
                 ON_FIRE, AIR, SELECTED_ITEM_SLOT, XP -> ValueType.INT;
            case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, ON_GROUND, NO_AI,
                 CUSTOM_NAME_VISIBLE -> ValueType.BOOL;
            case DISPLAY_TRANSFORMATION, CUSTOM_DATA, CUSTOM_MERGE, TAGS, PASSENGERS,
                 EQUIPMENT, ACTIVE_EFFECTS, ATTRIBUTES, GAMEMODE, TEAM -> ValueType.OBJECT;
        };
    }

    /**
     * Returns {@code true} if writes to this field may perform partial compound merges
     * rather than a complete overwrite (and therefore must NEVER be eliminated by overwrite DSE).
     */
    public boolean isPartialMerge() {
        return this == CUSTOM_MERGE || this == CUSTOM_DATA || this == DISPLAY_TRANSFORMATION;
    }

    /**
     * Returns {@code true} iff writing {@code val} to this entity field is guaranteed to be
     * non-null and type-valid at runtime (cannot silently no-op in {@code applyEntityFieldWrite}
     * due to a missing/null storage or entity source or wrong NBT container shape).
     */
    public boolean isGuaranteedOverwriteValue(Expr val) {
        if (val == null || isPartialMerge()) return false;
        return switch (this) {
            case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z,
                 ROT_YAW, ROT_PITCH, HEALTH, ABSORPTION, FALL_DISTANCE, DISPLAY_VIEW_RANGE,
                 AIR, ON_FIRE, DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION, DISPLAY_BRIGHTNESS,
                 NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, ON_GROUND, NO_AI, CUSTOM_NAME_VISIBLE ->
                    isGuaranteedNonNullScalar(val);
            case POS_XYZ, MOTION_XYZ ->
                    val instanceof Expr.Vec3
                            || (val instanceof Expr.Const c && ((c.value() instanceof double[] d && d.length == 3)
                                    || (c.value() instanceof NbtValue.NbtList nl && nl.size() == 3)));
            case ROT_YP ->
                    val instanceof Expr.Const c && ((c.value() instanceof double[] d && d.length == 2)
                            || (c.value() instanceof float[] f && f.length == 2)
                            || (c.value() instanceof NbtValue.NbtList nl && nl.size() == 2));
            case TAGS ->
                    val instanceof Expr.Const c && c.value() instanceof NbtValue.NbtList;
            default -> false;
        };
    }

    private static boolean isGuaranteedNonNullScalar(Expr val) {
        return switch (val) {
            case Expr.Const c -> c.value() instanceof Number
                    || c.value() instanceof Boolean
                    || (c.value() instanceof NbtValue nv && nv.isNumeric());
            case Expr.Unary ignored -> true;
            case Expr.Binary ignored -> true;
            case Expr.InRange ignored -> true;
            case Expr.LocalDir ignored -> true;
            case Expr.HasState ignored -> true;
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Local l) {
                    ValueType lt = l.type();
                    yield lt == ValueType.INT || lt == ValueType.BOOL
                            || lt == ValueType.DOUBLE || lt == ValueType.FLOAT;
                }
                if (ld.loc() instanceof StateLoc.Ctx c) {
                    yield c.slot() != StateLoc.CtxSlot.EXECUTOR && c.slot() != StateLoc.CtxSlot.DIM;
                }
                yield ld.loc() instanceof StateLoc.Score;
            }
            case Expr.Query q -> {
                ValueType qt = q.type();
                yield qt == ValueType.INT || qt == ValueType.BOOL
                        || qt == ValueType.DOUBLE || qt == ValueType.FLOAT;
            }
            case Expr.MacroArg ignored -> false;
            case Expr.Vec3 ignored -> false;
            case Expr.NbtTemplate ignored -> false;
        };
    }

    /**
     * Maps a canonical NBT path string (e.g. {@code "Pos"}, {@code "Pos[0]"},
     * {@code "transformation"}, {@code "interpolation_duration"}) to an {@link EntityFieldId},
     * or returns {@code null} if unrecognized.
     */
    public static EntityFieldId fromNbtPath(String path) {
        if (path == null) return null;
        return switch (path) {
            case "Pos" -> POS_XYZ;
            case "Pos[0]" -> POS_X;
            case "Pos[1]" -> POS_Y;
            case "Pos[2]" -> POS_Z;
            case "Rotation" -> ROT_YP;
            case "Rotation[0]" -> ROT_YAW;
            case "Rotation[1]" -> ROT_PITCH;
            case "Motion" -> MOTION_XYZ;
            case "Motion[0]" -> MOTION_X;
            case "Motion[1]" -> MOTION_Y;
            case "Motion[2]" -> MOTION_Z;
            case "Health" -> HEALTH;
            case "AbsorptionAmount" -> ABSORPTION;
            case "transformation", "transformation.translation" -> DISPLAY_TRANSFORMATION;
            case "interpolation_duration" -> DISPLAY_INTERPOLATION;
            case "start_interpolation" -> DISPLAY_START_INTERPOLATION;
            case "brightness" -> DISPLAY_BRIGHTNESS;
            case "view_range" -> DISPLAY_VIEW_RANGE;
            case "NoGravity" -> NO_GRAVITY;
            case "Invulnerable" -> INVULNERABLE;
            case "Silent" -> SILENT;
            case "Glowing" -> GLOWING;
            case "Fire" -> ON_FIRE;
            case "OnGround" -> ON_GROUND;
            case "Air" -> AIR;
            case "FallDistance" -> FALL_DISTANCE;
            case "SelectedItemSlot" -> SELECTED_ITEM_SLOT;
            case "NoAI" -> NO_AI;
            case "CustomNameVisible" -> CUSTOM_NAME_VISIBLE;
            case "custom_data", "data" -> CUSTOM_DATA;
            case "Tags" -> TAGS;
            case "Passengers" -> PASSENGERS;
            default -> null;
        };
    }
}
