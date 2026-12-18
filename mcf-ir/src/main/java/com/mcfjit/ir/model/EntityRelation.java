package com.mcfjit.ir.model;

/**
 * Canonical Minecraft {@code execute on <relation>} entity relations.
 */
public enum EntityRelation {
    ATTACKER(false),
    CONTROLLER(false),
    LEASHER(false),
    ORIGIN(false),
    OWNER(false),
    PASSENGERS(true),
    TARGET(false),
    VEHICLE(false);

    private final boolean multiTarget;

    EntityRelation(boolean multiTarget) {
        this.multiTarget = multiTarget;
    }

    public boolean isMultiTarget() {
        return multiTarget;
    }

    public static EntityRelation parse(String raw) {
        if (raw == null) throw new IllegalArgumentException("null relation");
        return switch (raw.trim().toLowerCase()) {
            case "attacker" -> ATTACKER;
            case "controller" -> CONTROLLER;
            case "leasher" -> LEASHER;
            case "origin" -> ORIGIN;
            case "owner" -> OWNER;
            case "passengers" -> PASSENGERS;
            case "target" -> TARGET;
            case "vehicle" -> VEHICLE;
            default -> throw new IllegalArgumentException("Unknown execute on relation: " + raw);
        };
    }
}
