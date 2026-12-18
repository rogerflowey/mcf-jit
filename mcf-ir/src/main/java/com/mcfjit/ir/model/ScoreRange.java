package com.mcfjit.ir.model;

/**
 * Closed integer range for Minecraft {@code matches} expressions (e.g. {@code 1..}, {@code ..199}, {@code 0}, {@code 1..10}).
 */
public record ScoreRange(Integer min, Integer max) {

    public boolean matches(int value) {
        if (min != null && value < min) return false;
        if (max != null && value > max) return false;
        return true;
    }

    public static ScoreRange exact(int v) {
        return new ScoreRange(v, v);
    }

    public static ScoreRange atLeast(int min) {
        return new ScoreRange(min, null);
    }

    public static ScoreRange atMost(int max) {
        return new ScoreRange(null, max);
    }

    public static ScoreRange between(int min, int max) {
        return new ScoreRange(min, max);
    }

    public static ScoreRange parse(String raw) {
        String s = raw.trim();
        int dots = s.indexOf("..");
        if (dots < 0) {
            int v = Integer.parseInt(s);
            return exact(v);
        }
        String lo = s.substring(0, dots).trim();
        String hi = s.substring(dots + 2).trim();
        Integer min = lo.isEmpty() ? null : Integer.parseInt(lo);
        Integer max = hi.isEmpty() ? null : Integer.parseInt(hi);
        return new ScoreRange(min, max);
    }

    @Override
    public String toString() {
        if (min != null && min.equals(max)) return min.toString();
        return (min == null ? "" : min) + ".." + (max == null ? "" : max);
    }
}
