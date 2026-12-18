package com.mcfjit.ir.model;

/**
 * Classification of a lifted {@code .mcfunction}.
 * <ul>
 *   <li>{@link #PLAIN}: no {@code $} macro lines.</li>
 *   <li>{@link #STRUCTURED_MACRO}: all {@code $(param)} placeholders occur strictly in value/argument positions,
 *       so the function compiles to a parameterized JVM method with zero runtime string concatenation or re-parsing.</li>
 *   <li>{@link #DYNAMIC_MACRO}: at least one {@code $(param)} occurs in a structural/command/selector position
 *       and requires runtime template expansion + caching.</li>
 * </ul>
 */
public enum FunctionKind {
    PLAIN,
    STRUCTURED_MACRO,
    DYNAMIC_MACRO
}
