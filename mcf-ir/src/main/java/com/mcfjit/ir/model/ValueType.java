package com.mcfjit.ir.model;

/**
 * Canonical value types for unified IR v2 {@link Expr} nodes, {@link StateLoc.Local} slots,
 * and declarative {@link OpDesc} signatures.
 */
public enum ValueType {
    VOID,
    INT,
    DOUBLE,
    FLOAT,
    BOOL,
    STRING,
    ENTITY,
    LEVEL,
    NBT,
    VEC3,
    VEC2,
    OBJECT;

    public boolean isNumeric() {
        return this == INT || this == DOUBLE || this == FLOAT;
    }

    public boolean isWideJvmSlot() {
        return this == DOUBLE;
    }
}
