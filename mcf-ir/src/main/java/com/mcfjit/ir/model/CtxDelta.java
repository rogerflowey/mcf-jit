package com.mcfjit.ir.model;

/**
 * Structured representation of context modifications in a {@code CtxScope} or {@code TailLoop} step.
 */
public record CtxDelta(
        CoordExpr positioned,
        EntityRef positionedAs,
        RotExpr rotated,
        EntityRef rotatedAs,
        AnchorKind anchored,
        int alignMask,
        ResourceId dimension,
        EntityRef executorOverride,
        EntityRef atEntity
) {
    public enum AnchorKind {
        FEET(0),
        EYES(1);

        private final int flagBit;

        AnchorKind(int flagBit) {
            this.flagBit = flagBit;
        }

        public int flagBit() {
            return flagBit;
        }
    }

    public static final int CTX_EXECUTOR = 1 << 0;
    public static final int CTX_POS      = 1 << 1;
    public static final int CTX_ROT      = 1 << 2;
    public static final int CTX_DIM      = 1 << 3;
    public static final int CTX_ANCHOR   = 1 << 4;
    public static final int CTX_ALL      = 0x1F;

    public static final int ALIGN_X = 1 << 0;
    public static final int ALIGN_Y = 1 << 1;
    public static final int ALIGN_Z = 1 << 2;

    public static final CtxDelta NONE = new CtxDelta(null, null, null, null, null, 0, null, null, null);

    public static CtxDelta positioned(CoordExpr coord) {
        return new CtxDelta(coord, null, null, null, null, 0, null, null, null);
    }

    public static CtxDelta positionedAs(EntityRef ref) {
        return new CtxDelta(null, ref, null, null, null, 0, null, null, null);
    }

    public static CtxDelta rotated(RotExpr rot) {
        return new CtxDelta(null, null, rot, null, null, 0, null, null, null);
    }

    public static CtxDelta rotatedAs(EntityRef ref) {
        return new CtxDelta(null, null, null, ref, null, 0, null, null, null);
    }

    public static CtxDelta anchored(AnchorKind kind) {
        return new CtxDelta(null, null, null, null, kind, 0, null, null, null);
    }

    public static CtxDelta aligned(int alignMask) {
        return new CtxDelta(null, null, null, null, null, alignMask, null, null, null);
    }

    public static CtxDelta inDimension(ResourceId dim) {
        return new CtxDelta(null, null, null, null, null, 0, dim, null, null);
    }

    public static CtxDelta atEntity(EntityRef ref) {
        return new CtxDelta(null, null, null, null, null, 0, null, null, ref);
    }

    public static CtxDelta asExecutor(EntityRef ref) {
        return new CtxDelta(null, null, null, null, null, 0, null, ref, null);
    }

    public boolean isNoOp() {
        return (positioned == null || positioned.isZeroRelative())
                && positionedAs == null
                && (rotated == null || rotated.isZeroRelative())
                && rotatedAs == null
                && anchored == null
                && alignMask == 0
                && dimension == null
                && executorOverride == null
                && atEntity == null;
    }

    public boolean isPureLocalStep() {
        return positioned != null && positioned.isPureLocal() && !positioned.usesMacro()
                && positionedAs == null && rotated == null && rotatedAs == null
                && anchored == null && alignMask == 0 && dimension == null
                && executorOverride == null && atEntity == null;
    }

    public boolean isOnlyAtSelf() {
        return atEntity instanceof EntityRef.Self
                && positioned == null && positionedAs == null
                && rotated == null && rotatedAs == null
                && anchored == null && alignMask == 0
                && dimension == null && executorOverride == null;
    }

    public int writtenCtxMask() {
        int m = 0;
        if (positioned != null && !positioned.isZeroRelative()) m |= CTX_POS;
        if (positionedAs != null) m |= CTX_POS;
        if (alignMask != 0) m |= CTX_POS;
        if (rotated != null && !rotated.isZeroRelative()) m |= CTX_ROT;
        if (rotatedAs != null) m |= CTX_ROT;
        if (anchored != null) m |= CTX_ANCHOR;
        if (dimension != null) m |= CTX_DIM;
        if (executorOverride != null) m |= CTX_EXECUTOR;
        if (atEntity != null) m |= CTX_POS | CTX_ROT | CTX_DIM;
        return m;
    }

    public int readCtxMask() {
        int m = 0;
        if (positioned != null) {
            if (positioned.readsPosition()) m |= CTX_POS;
            if (positioned.readsRotation()) m |= CTX_ROT | CTX_ANCHOR;
        }
        if (positionedAs instanceof EntityRef.Self) m |= CTX_EXECUTOR;
        if (rotated != null && rotated.readsRotation()) m |= CTX_ROT;
        if (rotatedAs instanceof EntityRef.Self) m |= CTX_EXECUTOR;
        if (alignMask != 0) m |= CTX_POS;
        if (atEntity instanceof EntityRef.Self) m |= CTX_EXECUTOR;
        return m;
    }

    /**
     * Attempts to compose {@code this} followed by {@code next} into a single {@link CtxDelta},
     * or returns {@code null} if ordering semantics require separate steps.
     */
    public CtxDelta tryCompose(CtxDelta next) {
        if (this.isNoOp()) return next;
        if (next.isNoOp()) return this;
        // Pure relative positioned + pure relative positioned
        if (this.isOnlyPositioned() && next.isOnlyPositioned()
                && this.positioned.isPureRelative() && next.positioned.isPureRelative()
                && !this.positioned.usesMacro() && !next.positioned.usesMacro()) {
            return CtxDelta.positioned(new CoordExpr(
                    CoordExpr.CoordComponent.relative(this.positioned.x().value() + next.positioned.x().value()),
                    CoordExpr.CoordComponent.relative(this.positioned.y().value() + next.positioned.y().value()),
                    CoordExpr.CoordComponent.relative(this.positioned.z().value() + next.positioned.z().value())
            ));
        }
        // Disjoint orthogonal fields (e.g. anchored + positioned, or rotated + positioned if positioned is not local)
        if ((this.writtenCtxMask() & next.writtenCtxMask()) == 0
                && (this.writtenCtxMask() & next.readCtxMask()) == 0) {
            return new CtxDelta(
                    next.positioned != null ? next.positioned : this.positioned,
                    next.positionedAs != null ? next.positionedAs : this.positionedAs,
                    next.rotated != null ? next.rotated : this.rotated,
                    next.rotatedAs != null ? next.rotatedAs : this.rotatedAs,
                    next.anchored != null ? next.anchored : this.anchored,
                    this.alignMask | next.alignMask,
                    next.dimension != null ? next.dimension : this.dimension,
                    next.executorOverride != null ? next.executorOverride : this.executorOverride,
                    next.atEntity != null ? next.atEntity : this.atEntity
            );
        }
        return null;
    }

    public boolean isOnlyPositioned() {
        return positioned != null && positionedAs == null && rotated == null && rotatedAs == null
                && anchored == null && alignMask == 0 && dimension == null
                && executorOverride == null && atEntity == null;
    }

    public static int parseAlignMask(String axes) {
        int m = 0;
        for (int i = 0; i < axes.length(); i++) {
            switch (axes.charAt(i)) {
                case 'x' -> m |= ALIGN_X;
                case 'y' -> m |= ALIGN_Y;
                case 'z' -> m |= ALIGN_Z;
                default -> throw new IllegalArgumentException("Invalid align axis: " + axes.charAt(i));
            }
        }
        return m;
    }
}
