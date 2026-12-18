package com.mcfjit.ir.model;

/**
 * Distinguishes pure {@code dummy} scoreboard objectives (promotable to JVM locals
 * between opaque barriers) from engine-driven {@code criterion} objectives
 * (e.g., {@code health}, {@code deathCount}, {@code minecraft.custom:*}, {@code trigger})
 * which MUST NOT be promoted.
 */
public enum ObjectiveKind {
    DUMMY,
    CRITERION
}
