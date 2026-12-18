package com.mcfjit.ir.model;

public enum CompareOp {
    LT("<"),
    LE("<="),
    EQ("="),
    GE(">="),
    GT(">");

    private final String symbol;

    CompareOp(String symbol) {
        this.symbol = symbol;
    }

    public String symbol() {
        return symbol;
    }

    public boolean test(int lhs, int rhs) {
        return switch (this) {
            case LT -> lhs < rhs;
            case LE -> lhs <= rhs;
            case EQ -> lhs == rhs;
            case GE -> lhs >= rhs;
            case GT -> lhs > rhs;
        };
    }

    public static CompareOp parse(String op) {
        return switch (op.trim()) {
            case "<" -> LT;
            case "<=" -> LE;
            case "=" -> EQ;
            case ">=" -> GE;
            case ">" -> GT;
            default -> throw new IllegalArgumentException("Unknown score comparison operator: " + op);
        };
    }
}
