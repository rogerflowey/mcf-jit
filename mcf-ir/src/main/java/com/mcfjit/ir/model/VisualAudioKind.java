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
    TITLE;

    public static VisualAudioKind fromVerb(String verb) {
        if (verb == null) return null;
        return switch (verb) {
            case "particle" -> PARTICLE;
            case "playsound" -> PLAYSOUND;
            case "tellraw" -> TELLRAW;
            case "title" -> TITLE;
            default -> null;
        };
    }
}
