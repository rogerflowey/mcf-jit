package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Schema for a single macro parameter {@code $(name)}.
 */
public record MacroParamSchema(String name, MacroParamType type) {

    public enum MacroParamType {
        INT,
        DOUBLE,
        FLOAT,
        STRING,
        RESOURCE_ID,
        NBT,
        ANY
    }

    public MacroParamSchema {
        Objects.requireNonNull(name, "name");
        Objects.requireNonNull(type, "type");
    }
}
