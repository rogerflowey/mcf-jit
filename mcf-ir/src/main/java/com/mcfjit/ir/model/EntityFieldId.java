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

    public long bitMask() {
        return 1L << this.ordinal();
    }

    /**
     * Returns {@code true} if writes to this field may perform partial compound merges
     * rather than a complete overwrite (and therefore must NEVER be eliminated by overwrite DSE).
     */
    public boolean isPartialMerge() {
        return this == CUSTOM_MERGE || this == CUSTOM_DATA || this == DISPLAY_TRANSFORMATION;
    }

    public static final long ALL_POS_MASK =
            POS_XYZ.bitMask() | POS_X.bitMask() | POS_Y.bitMask() | POS_Z.bitMask();

    public static final long ALL_ROT_MASK =
            ROT_YP.bitMask() | ROT_YAW.bitMask() | ROT_PITCH.bitMask();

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
