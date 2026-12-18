package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * 2D Minecraft rotation expression {@code (yaw, pitch)}, supporting relative {@code ~}
 * and structured macro parameter {@code $(rot)} components.
 */
public record RotExpr(RotComponent yaw, RotComponent pitch) {

    public record RotComponent(float value, boolean relative, String macroParam) {
        public static RotComponent absolute(float v) { return new RotComponent(v, false, null); }
        public static RotComponent relative(float v) { return new RotComponent(v, true, null); }
        public static RotComponent macro(boolean relative, String param) {
            return new RotComponent(0.0f, relative, Objects.requireNonNull(param));
        }

        public boolean isMacro() { return macroParam != null; }

        public static RotComponent parse(String raw) {
            String s = raw.trim();
            boolean rel = false;
            if (s.startsWith("~")) {
                rel = true;
                s = s.substring(1);
            }
            if (s.isEmpty()) return new RotComponent(0.0f, rel, null);
            if (s.startsWith("$(") && s.endsWith(")")) {
                return new RotComponent(0.0f, rel, s.substring(2, s.length() - 1));
            }
            return new RotComponent(Float.parseFloat(s), rel, null);
        }
    }

    public static final RotExpr ZERO_RELATIVE = new RotExpr(RotComponent.relative(0f), RotComponent.relative(0f));

    public RotExpr {
        Objects.requireNonNull(yaw, "yaw");
        Objects.requireNonNull(pitch, "pitch");
    }

    public boolean isZeroRelative() {
        return !usesMacro() && yaw.relative() && yaw.value() == 0.0f && pitch.relative() && pitch.value() == 0.0f;
    }

    public boolean usesMacro() {
        return yaw.isMacro() || pitch.isMacro();
    }

    public boolean readsRotation() {
        return yaw.relative() || pitch.relative();
    }
}
