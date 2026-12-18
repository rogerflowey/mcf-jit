package com.mcfjit.ir.model;

import java.util.List;
import java.util.Objects;

/**
 * Immutable ordered sequence of {@link IrOp} instructions forming a lexical scope body.
 */
public record Region(List<IrOp> ops) {

    public static final Region EMPTY = new Region(List.of());

    public Region {
        ops = List.copyOf(Objects.requireNonNull(ops, "ops"));
    }

    public static Region of(IrOp... ops) {
        return new Region(List.of(ops));
    }

    public boolean isEmpty() {
        return ops.isEmpty();
    }

    public int size() {
        return ops.size();
    }

    /**
     * Recursively counts all {@link IrOp} nodes in this region and all nested child regions.
     */
    public int totalOpCount() {
        int count = ops.size();
        for (IrOp op : ops) {
            for (Region child : op.childRegions()) {
                count += child.totalOpCount();
            }
        }
        return count;
    }
}
