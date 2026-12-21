package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * 3D Minecraft coordinate expression supporting absolute, relative ({@code ~}),
 * local ({@code ^}), and structured macro parameter ({@code $(x)}) components.
 */
public record CoordExpr(CoordComponent x, CoordComponent y, CoordComponent z) {

    public enum CoordKind {
        ABSOLUTE,
        RELATIVE,
        LOCAL
    }

    public record CoordComponent(double value, CoordKind kind, String macroParam) {
        public CoordComponent {
            Objects.requireNonNull(kind, "kind");
        }

        public static CoordComponent absolute(double v) {
            return new CoordComponent(v, CoordKind.ABSOLUTE, null);
        }

        public static CoordComponent relative(double v) {
            return new CoordComponent(v, CoordKind.RELATIVE, null);
        }

        public static CoordComponent local(double v) {
            return new CoordComponent(v, CoordKind.LOCAL, null);
        }

        public static CoordComponent macro(CoordKind kind, String paramName) {
            return new CoordComponent(0.0, kind, Objects.requireNonNull(paramName));
        }

        public boolean isMacro() {
            return macroParam != null;
        }

        public static CoordComponent parse(String raw) {
            String s = raw.trim();
            CoordKind kind = CoordKind.ABSOLUTE;
            if (s.startsWith("~")) {
                kind = CoordKind.RELATIVE;
                s = s.substring(1);
            } else if (s.startsWith("^")) {
                kind = CoordKind.LOCAL;
                s = s.substring(1);
            }
            if (s.isEmpty()) {
                return new CoordComponent(0.0, kind, null);
            }
            if (s.startsWith("$(") && s.endsWith(")")) {
                return new CoordComponent(0.0, kind, s.substring(2, s.length() - 1));
            }
            return new CoordComponent(Double.parseDouble(s), kind, null);
        }
    }

    public static final CoordExpr ZERO_RELATIVE = new CoordExpr(
            CoordComponent.relative(0), CoordComponent.relative(0), CoordComponent.relative(0));

    public CoordExpr {
        Objects.requireNonNull(x, "x");
        Objects.requireNonNull(y, "y");
        Objects.requireNonNull(z, "z");
    }

    public boolean isZeroRelative() {
        return !usesMacro()
                && x.kind() == CoordKind.RELATIVE && x.value() == 0.0
                && y.kind() == CoordKind.RELATIVE && y.value() == 0.0
                && z.kind() == CoordKind.RELATIVE && z.value() == 0.0;
    }

    public boolean isPureLocal() {
        return x.kind() == CoordKind.LOCAL && y.kind() == CoordKind.LOCAL && z.kind() == CoordKind.LOCAL;
    }

    public boolean isPureRelative() {
        return x.kind() == CoordKind.RELATIVE && y.kind() == CoordKind.RELATIVE && z.kind() == CoordKind.RELATIVE;
    }

    public boolean isPureAbsolute() {
        return x.kind() == CoordKind.ABSOLUTE && y.kind() == CoordKind.ABSOLUTE && z.kind() == CoordKind.ABSOLUTE;
    }

    public boolean usesMacro() {
        return x.isMacro() || y.isMacro() || z.isMacro();
    }

    public boolean readsPosition() {
        return x.kind() != CoordKind.ABSOLUTE || y.kind() != CoordKind.ABSOLUTE || z.kind() != CoordKind.ABSOLUTE;
    }

    public boolean readsRotation() {
        return x.kind() == CoordKind.LOCAL || y.kind() == CoordKind.LOCAL || z.kind() == CoordKind.LOCAL;
    }

    /**
     * Exact Minecraft local-coordinate ({@code ^left ^up ^forward}) delta math.
     * Shared by both {@code VanillaReferenceInterpreter} and compiled bytecode to guarantee
     * zero-ULP bit-for-bit identical {@code double} coordinates.
     */
    public static double[] computeLocalDelta(float yaw, float pitch, double lx, double ly, double lz) {
        double deg2rad = Math.PI / 180.0;
        float f = (float) Math.cos((yaw + 90.0f) * deg2rad);
        float g = (float) Math.sin((yaw + 90.0f) * deg2rad);
        float h = (float) Math.cos(-pitch * deg2rad);
        float i = (float) Math.sin(-pitch * deg2rad);
        double fwdX = f * h;
        double fwdY = i;
        double fwdZ = g * h;

        if (lx == 0.0 && ly == 0.0) {
            return new double[]{fwdX * lz, fwdY * lz, fwdZ * lz};
        }

        float j = (float) Math.cos((-pitch + 90.0f) * deg2rad);
        float k = (float) Math.sin((-pitch + 90.0f) * deg2rad);

        double upX = f * j;
        double upY = k;
        double upZ = g * j;

        // Vanilla LocalCoordinates.getPosition: left = fwd.cross(up).scale(-1.0D) = up x fwd
        double leftX = fwdZ * upY - fwdY * upZ;
        double leftY = fwdX * upZ - fwdZ * upX;
        double leftZ = fwdY * upX - fwdX * upY;

        double dx = fwdX * lz + upX * ly + leftX * lx;
        double dy = fwdY * lz + upY * ly + leftY * lx;
        double dz = fwdZ * lz + upZ * ly + leftZ * lx;
        return new double[]{dx, dy, dz};
    }
}
