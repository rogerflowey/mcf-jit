package com.mcfjit.ir.lower;

import java.util.List;
import java.util.Objects;

/**
 * Single basic block in a {@link LoweredFunction}'s CFG.
 */
public record BasicBlock(int id, List<LoweredInst> instructions) {
    public BasicBlock {
        instructions = List.copyOf(Objects.requireNonNull(instructions, "instructions"));
    }
}
