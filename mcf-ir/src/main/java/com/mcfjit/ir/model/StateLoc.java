package com.mcfjit.ir.model;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;

import java.util.Objects;

/**
 * Unified addressable state location across JVM locals, the 5D Minecraft execution context,
 * scoreboards, command storage, entity fields/tags/NBT paths, and world blocks.
 * <p>
 * Every state read ({@link Expr.Load}, {@link Expr.HasState}), state write ({@link IrOp.WriteState}),
 * and store sink ({@link IrOp.CaptureResult}) targets a {@link StateLoc}, allowing effect analysis,
 * Mem2Reg, DSE, and LICM to operate uniformly across all domains.
 */
public sealed interface StateLoc permits
        StateLoc.Local,
        StateLoc.Ctx,
        StateLoc.Score,
        StateLoc.Storage,
        StateLoc.EntityField,
        StateLoc.EntityTag,
        StateLoc.EntityPath,
        StateLoc.Block,
        // === VANILLA COMMAND COVERAGE ===
        StateLoc.BlockPath,
        StateLoc.Bossbar {

    // 5D Execution Context bitmasks
    int CTX_EXECUTOR_MASK = 1 << 0;
    int CTX_POS_MASK      = 1 << 1;
    int CTX_ROT_MASK      = 1 << 2;
    int CTX_DIM_MASK      = 1 << 3;
    int CTX_ANCHOR_MASK   = 1 << 4;
    int CTX_ALL_MASK      = 0x1F;

    int ALIGN_X = 1 << 0;
    int ALIGN_Y = 1 << 1;
    int ALIGN_Z = 1 << 2;

    enum CtxSlot {
        EXECUTOR(CTX_EXECUTOR_MASK, ValueType.ENTITY),
        X(CTX_POS_MASK, ValueType.DOUBLE),
        Y(CTX_POS_MASK, ValueType.DOUBLE),
        Z(CTX_POS_MASK, ValueType.DOUBLE),
        YAW(CTX_ROT_MASK, ValueType.FLOAT),
        PITCH(CTX_ROT_MASK, ValueType.FLOAT),
        DIM(CTX_DIM_MASK, ValueType.STRING),
        ANCHOR(CTX_ANCHOR_MASK, ValueType.INT),
        FLAGS(CTX_ANCHOR_MASK, ValueType.INT);

        private final int ctxMask;
        private final ValueType valueType;

        CtxSlot(int ctxMask, ValueType valueType) {
            this.ctxMask = ctxMask;
            this.valueType = valueType;
        }

        public int ctxMask() { return ctxMask; }
        public ValueType valueType() { return valueType; }
    }

    Ctx CTX_EXECUTOR = new Ctx(CtxSlot.EXECUTOR);
    Ctx CTX_X        = new Ctx(CtxSlot.X);
    Ctx CTX_Y        = new Ctx(CtxSlot.Y);
    Ctx CTX_Z        = new Ctx(CtxSlot.Z);
    Ctx CTX_YAW      = new Ctx(CtxSlot.YAW);
    Ctx CTX_PITCH    = new Ctx(CtxSlot.PITCH);
    Ctx CTX_DIM      = new Ctx(CtxSlot.DIM);
    Ctx CTX_ANCHOR   = new Ctx(CtxSlot.ANCHOR);
    Ctx CTX_FLAGS    = new Ctx(CtxSlot.FLAGS);

    record Local(int id, ValueType type) implements StateLoc {
        public Local {
            Objects.requireNonNull(type, "type");
        }
    }

    record Ctx(CtxSlot slot) implements StateLoc {
        public Ctx { Objects.requireNonNull(slot, "slot"); }
    }

    record Score(ScoreSlot slot) implements StateLoc {
        public Score { Objects.requireNonNull(slot, "slot"); }
    }

    record Storage(ResourceId ns, CompiledPath path) implements StateLoc {
        public Storage {
            Objects.requireNonNull(ns, "ns");
            Objects.requireNonNull(path, "path");
        }
    }

    record EntityField(EntityRef entity, EntityFieldId field) implements StateLoc {
        public EntityField {
            Objects.requireNonNull(entity, "entity");
            Objects.requireNonNull(field, "field");
        }
    }

    record EntityTag(EntityRef entity, String tag) implements StateLoc {
        public EntityTag {
            Objects.requireNonNull(entity, "entity");
            Objects.requireNonNull(tag, "tag");
        }
    }

    record EntityPath(EntityRef entity, CompiledPath path) implements StateLoc {
        public EntityPath {
            Objects.requireNonNull(entity, "entity");
            Objects.requireNonNull(path, "path");
        }
    }

    record Block(CoordExpr pos) implements StateLoc {
        public Block { Objects.requireNonNull(pos, "pos"); }
    }

    // === VANILLA COMMAND COVERAGE ===
    record BlockPath(CoordExpr pos, CompiledPath path) implements StateLoc {
        public BlockPath {
            Objects.requireNonNull(pos, "pos");
            Objects.requireNonNull(path, "path");
        }
    }

    record Bossbar(ResourceId id, boolean isMax) implements StateLoc {
        public Bossbar { Objects.requireNonNull(id, "id"); }
    }

    /**
     * Returns the canonical {@link ValueType} stored at this location.
     */
    default ValueType valueType() {
        if (this instanceof Local l) return l.type();
        if (this instanceof Ctx c) return c.slot().valueType();
        if (this instanceof Score) return ValueType.INT;
        if (this instanceof Storage) return ValueType.NBT;
        if (this instanceof EntityField ef) {
            return switch (ef.field()) {
                case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z, HEALTH, ABSORPTION, DISPLAY_VIEW_RANGE -> ValueType.DOUBLE;
                case ROT_YAW, ROT_PITCH -> ValueType.FLOAT;
                case DISPLAY_INTERPOLATION, DISPLAY_BRIGHTNESS, ON_FIRE -> ValueType.INT;
                case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, CUSTOM_NAME_VISIBLE -> ValueType.BOOL;
                case POS_XYZ, MOTION_XYZ -> ValueType.VEC3;
                case ROT_YP -> ValueType.VEC2;
                default -> ValueType.OBJECT;
            };
        }
        if (this instanceof EntityTag) return ValueType.BOOL;
        if (this instanceof EntityPath) return ValueType.NBT;
        if (this instanceof Block) return ValueType.OBJECT;
        if (this instanceof BlockPath) return ValueType.NBT;
        if (this instanceof Bossbar) return ValueType.INT;
        throw new IllegalStateException("Unhandled StateLoc: " + this);
    }

    /**
     * Computes the exact 6-domain {@link EffectSummary} of reading this state location.
     */
    default EffectSummary readEffect() {
        if (this instanceof Local) return EffectSummary.PURE;
        if (this instanceof Ctx c) {
            return new EffectSummary(c.slot().ctxMask(), 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
        }
        if (this instanceof Score s) {
            return new EffectSummary(
                    EffectAnalyzer.scoreHolderCtxRead(s.slot().holder()), 0,
                    ScoreEffect.readSlot(s.slot()), StorageEffect.NONE,
                    EffectAnalyzer.scoreHolderEntityEffect(s.slot().holder()),
                    false, false, false, false);
        }
        if (this instanceof Storage st) {
            return new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.read(st.ns(), st.path()),
                    EntityEffect.NONE, false, false, false, false);
        }
        if (this instanceof EntityField ef) {
            return new EffectSummary(
                    EffectAnalyzer.entityRefCtxRead(ef.entity()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(ef.entity()), ef.field().bitMask(), EffectAnalyzer.isNonSelf(ef.entity())),
                    false, false, false, false);
        }
        if (this instanceof EntityTag et) {
            return new EffectSummary(
                    EffectAnalyzer.entityRefCtxRead(et.entity()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readSelector(EffectAnalyzer.entityRefTypeMask(et.entity()), java.util.Set.of(et.tag()), 0L, EffectAnalyzer.isNonSelf(et.entity())),
                    false, false, false, false);
        }
        if (this instanceof EntityPath ep) {
            if (ep.entity() instanceof EntityRef.SingleSelector ss) {
                EffectSummary selEff = EffectAnalyzer.selectorReadEffect(ss.selector());
                EntityEffect ee = selEff.entities().merge(
                        EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(ep.entity()), -1L, EffectAnalyzer.isNonSelf(ep.entity())));
                return new EffectSummary(
                        selEff.ctxReadMask() | EffectAnalyzer.entityRefCtxRead(ep.entity()),
                        0, selEff.scores(), selEff.storage(), ee,
                        selEff.readsBlocks(), false, selEff.opaqueWorldBarrier(), false,
                        selEff.readsWorldGlobals(), false, selEff.usesRng());
            }
            return new EffectSummary(
                    EffectAnalyzer.entityRefCtxRead(ep.entity()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.readFields(EffectAnalyzer.entityRefTypeMask(ep.entity()), -1L, EffectAnalyzer.isNonSelf(ep.entity())),
                    false, false, false, false);
        }
        if (this instanceof Block b) {
            int ctx = CTX_DIM_MASK;
            if (b.pos().readsPosition()) ctx |= CTX_POS_MASK;
            if (b.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
            return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false);
        }
        if (this instanceof BlockPath bp) {
            int ctx = CTX_DIM_MASK;
            if (bp.pos().readsPosition()) ctx |= CTX_POS_MASK;
            if (bp.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
            return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    true, false, false, false);
        }
        if (this instanceof Bossbar) return EffectSummary.PURE;
        throw new IllegalStateException("Unhandled StateLoc: " + this);
    }

    /**
     * Computes the exact 6-domain {@link EffectSummary} of writing this state location.
     */
    default EffectSummary writeEffect() {
        if (this instanceof Local) return EffectSummary.PURE;
        if (this instanceof Ctx c) {
            return new EffectSummary(0, c.slot().ctxMask(), ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
        }
        if (this instanceof Score s) {
            return new EffectSummary(
                    EffectAnalyzer.scoreHolderCtxRead(s.slot().holder()), 0,
                    ScoreEffect.writeSlot(s.slot()), StorageEffect.NONE,
                    EffectAnalyzer.scoreHolderEntityEffect(s.slot().holder()),
                    false, false, false, false);
        }
        if (this instanceof Storage st) {
            return new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.write(st.ns(), st.path()),
                    EntityEffect.NONE, false, false, false, false);
        }
        if (this instanceof EntityField ef) {
            long tMask = EffectAnalyzer.entityRefTypeMask(ef.entity());
            boolean nonSelf = EffectAnalyzer.isNonSelf(ef.entity());
            EntityEffect ee = (ef.field() == EntityFieldId.TAGS)
                    ? EntityEffect.writeFieldsAndAllTags(tMask, ef.field().bitMask(), nonSelf)
                    : EntityEffect.writeFields(tMask, ef.field().bitMask(), nonSelf);
            return new EffectSummary(
                    EffectAnalyzer.entityRefCtxRead(ef.entity()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    ee, false, false, false, false);
        }
        if (this instanceof EntityTag et) {
            return new EffectSummary(
                    EffectAnalyzer.entityRefCtxRead(et.entity()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.writeTag(EffectAnalyzer.entityRefTypeMask(et.entity()), et.tag(), EffectAnalyzer.isNonSelf(et.entity())),
                    false, false, false, false);
        }
        if (this instanceof EntityPath ep) {
            return new EffectSummary(
                    EffectAnalyzer.entityRefCtxRead(ep.entity()), 0, ScoreEffect.NONE, StorageEffect.NONE,
                    EntityEffect.writeFields(EffectAnalyzer.entityRefTypeMask(ep.entity()), -1L, EffectAnalyzer.isNonSelf(ep.entity())),
                    false, false, false, false);
        }
        if (this instanceof Block b) {
            int ctx = CTX_DIM_MASK;
            if (b.pos().readsPosition()) ctx |= CTX_POS_MASK;
            if (b.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
            return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, true, false, false);
        }
        if (this instanceof BlockPath bp) {
            int ctx = CTX_DIM_MASK;
            if (bp.pos().readsPosition()) ctx |= CTX_POS_MASK;
            if (bp.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
            return new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, true, false, false);
        }
        if (this instanceof Bossbar) return EffectSummary.PURE;
        throw new IllegalStateException("Unhandled StateLoc: " + this);
    }

    static int parseAlignMask(String axes) {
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
