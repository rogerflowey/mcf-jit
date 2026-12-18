package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Single field mutation entry inside an {@link IrOp.EntityFieldBatchWrite}.
 */
public record FieldWriteEntry(EntityFieldId field, ValueExpr value) {
    public FieldWriteEntry {
        Objects.requireNonNull(field, "field");
        Objects.requireNonNull(value, "value");
    }
}
