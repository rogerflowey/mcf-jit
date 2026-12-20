package com.mcfjit.ir.model;

/**
 * Closed floating-point range for Minecraft double-bound expressions (e.g. {@code execute if stopwatch <id> 1.5..5.0}).
 */
public record DoubleRange(Double min, Double max) {

    public boolean matches(double value) {
        if (Double.isNaN(value)) return false;
        if (min != null && value < min) return false;
        if (max != null && value > max) return false;
        return true;
    }

    public static DoubleRange exact(double v) {
        return new DoubleRange(v, v);
    }

    public static DoubleRange atLeast(double min) {
        return new DoubleRange(min, null);
    }

    public static DoubleRange atMost(double max) {
        return new DoubleRange(null, max);
    }

    public static DoubleRange between(double min, double max) {
        return new DoubleRange(min, max);
    }

    @Override
    public String toString() {
        if (min != null && min.equals(max)) return min.toString();
        return (min == null ? "" : min) + ".." + (max == null ? "" : max);
    }
}
