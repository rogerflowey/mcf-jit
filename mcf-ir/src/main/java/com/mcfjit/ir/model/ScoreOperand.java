package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Right-hand operand for a {@code ScoreOp}.
 */
public sealed interface ScoreOperand permits
        ScoreOperand.ConstInt,
        ScoreOperand.SlotRef,
        ScoreOperand.MacroParam,
        ScoreOperand.None {

    None NONE = new None();

    record ConstInt(int value) implements ScoreOperand {}

    record SlotRef(ScoreSlot slot) implements ScoreOperand {
        public SlotRef { Objects.requireNonNull(slot, "slot"); }
    }

    record MacroParam(String paramName) implements ScoreOperand {
        public MacroParam { Objects.requireNonNull(paramName, "paramName"); }
    }

    record None() implements ScoreOperand {}
}
