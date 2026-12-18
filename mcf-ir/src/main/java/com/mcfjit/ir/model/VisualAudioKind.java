package com.mcfjit.ir.model;

/**
 * Non-mutating client visual / audio feedback commands ({@code particle}, {@code playsound},
 * {@code tellraw}, {@code title}) whose effect has {@code opaqueWorldBarrier = false}
 * so they do not break {@code SlotPromotion}, {@code TailLoop}, {@code ForkScopeFusion},
 * or {@code EntityFieldBatchWrite}.
 */
public enum VisualAudioKind {
    PARTICLE,
    PLAYSOUND,
    TELLRAW,
    TITLE,
    // === VANILLA COMMAND COVERAGE ===
    STOPSOUND,
    SAY,
    ME,
    MSG,
    TEAMMSG;

    public static VisualAudioKind fromVerb(String verb) {
        if (verb == null) return null;
        return switch (verb) {
            case "particle" -> PARTICLE;
            case "playsound" -> PLAYSOUND;
            case "tellraw" -> TELLRAW;
            case "title" -> TITLE;
            // === VANILLA COMMAND COVERAGE ===
            case "stopsound" -> STOPSOUND;
            case "say" -> SAY;
            case "me" -> ME;
            case "msg", "tell", "w" -> MSG;
            case "teammsg", "tm" -> TEAMMSG;
            default -> null;
        };
    }
}
