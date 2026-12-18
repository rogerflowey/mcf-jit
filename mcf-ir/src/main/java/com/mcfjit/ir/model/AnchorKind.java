package com.mcfjit.ir.model;

/**
 * Minecraft execution context anchor ({@code feet} vs {@code eyes}).
 */
public enum AnchorKind {
    FEET(0),
    EYES(1);

    private final int flagBit;

    AnchorKind(int flagBit) {
        this.flagBit = flagBit;
    }

    public int flagBit() {
        return flagBit;
    }

    public static AnchorKind fromFlagBit(int flags) {
        return (flags & 1) == 1 ? EYES : FEET;
    }
}
