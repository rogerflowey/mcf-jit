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
        DIM(CTX_DIM_MASK, ValueType.LEVEL),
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
        return switch (this) {
            case Local l -> l.type();
            case Ctx c -> c.slot().valueType();
            case Score ignored -> ValueType.INT;
            case Storage ignored -> ValueType.NBT;
            case EntityField ef -> ef.field().valueType();
            case EntityTag ignored -> ValueType.BOOL;
            case EntityPath ignored -> ValueType.NBT;
            case Block ignored -> ValueType.OBJECT;
            case BlockPath ignored -> ValueType.NBT;
            case Bossbar ignored -> ValueType.INT;
        };
    }

    /**
     * Computes the exact compositional {@link EffectSummary} of reading this state location,
     * automatically merging full operand-driven selector read effects for {@link EntityRef} and {@link ScoreHolder}.
     */
    default EffectSummary readEffect() {
        return readEffect(null);
    }

    /**
     * Computes the exact compositional {@link EffectSummary} of reading this state location under
     * {@code pack}'s authoritative scoreboard objective kinds, automatically merging full
     * operand-driven selector read effects for {@link EntityRef} and {@link ScoreHolder}.
     */
    default EffectSummary readEffect(IrPack pack) {
        return switch (this) {
            case Local ignored -> EffectSummary.PURE;
            case Ctx c -> new EffectSummary(c.slot().ctxMask(), 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case Score s -> EffectAnalyzer.scoreHolderResolutionEffect(s.slot().holder())
                    .merge(new EffectSummary(0, 0, ScoreEffect.readSlot(s.slot(), pack), StorageEffect.NONE, EntityEffect.NONE,
                            false, false, false, false));
            case Storage st -> new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.read(st.ns(), st.path()),
                    EntityEffect.NONE, false, false, false, false);
            case EntityField ef -> {
                long tMask = EffectAnalyzer.entityRefTypeMask(ef.entity());
                boolean nonSelf = EffectAnalyzer.isNonSelf(ef.entity());
                EntityEffect ee = (ef.field().bitMask() & EntityFieldId.TAGS.bitMask()) != 0L
                        ? EntityEffect.readSelector(tMask, java.util.Set.of(), true, ef.field().bitMask(), nonSelf)
                        : EntityEffect.readFields(tMask, ef.field().bitMask(), nonSelf);
                yield EffectAnalyzer.entityRefResolutionEffect(ef.entity())
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            }
            case EntityTag et -> EffectAnalyzer.entityRefResolutionEffect(et.entity())
                    .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE,
                            EntityEffect.readSelector(EffectAnalyzer.entityRefTypeMask(et.entity()),
                                    java.util.Set.of(et.tag()), 0L, EffectAnalyzer.isNonSelf(et.entity())),
                            false, false, false, false));
            case EntityPath ep -> {
                long tMask = EffectAnalyzer.entityRefTypeMask(ep.entity());
                boolean nonSelf = EffectAnalyzer.isNonSelf(ep.entity());
                boolean readsTags = ep.path().isEmpty() || "Tags".equals(ep.path().topKey()) || "*".equals(ep.path().topKey());
                EntityEffect ee = readsTags
                        ? EntityEffect.readSelector(tMask, java.util.Set.of(), true, -1L, nonSelf)
                        : EntityEffect.readFields(tMask, -1L, nonSelf);
                yield EffectAnalyzer.entityRefResolutionEffect(ep.entity())
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            }
            case Block b -> {
                int ctx = CTX_DIM_MASK;
                if (b.pos().readsPosition()) ctx |= CTX_POS_MASK;
                if (b.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
                yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        true, false, false, false);
            }
            case BlockPath bp -> {
                int ctx = CTX_DIM_MASK;
                if (bp.pos().readsPosition()) ctx |= CTX_POS_MASK;
                if (bp.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
                yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        true, false, false, false);
            }
            case Bossbar ignored -> EffectSummary.READ_BOSSBAR;
        };
    }

    /**
     * Computes the exact compositional {@link EffectSummary} of writing this state location,
     * automatically merging full operand-driven selector read effects for {@link EntityRef} and {@link ScoreHolder}.
     */
    default EffectSummary writeEffect() {
        return writeEffect(null);
    }

    /**
     * Computes the exact compositional {@link EffectSummary} of writing this state location under
     * {@code pack}'s authoritative scoreboard objective kinds, automatically merging full
     * operand-driven selector read effects for {@link EntityRef} and {@link ScoreHolder}.
     */
    default EffectSummary writeEffect(IrPack pack) {
        return switch (this) {
            case Local ignored -> EffectSummary.PURE;
            case Ctx c -> new EffectSummary(0, c.slot().ctxMask(), ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                    false, false, false, false);
            case Score s -> EffectAnalyzer.scoreHolderResolutionEffect(s.slot().holder())
                    .merge(new EffectSummary(0, 0, ScoreEffect.writeSlot(s.slot(), pack), StorageEffect.NONE, EntityEffect.NONE,
                            false, false, false, false));
            case Storage st -> new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.write(st.ns(), st.path()),
                    EntityEffect.NONE, false, false, false, false);
            case EntityField ef -> {
                long tMask = EffectAnalyzer.entityRefTypeMask(ef.entity());
                boolean nonSelf = EffectAnalyzer.isNonSelf(ef.entity());
                EntityEffect ee = (ef.field().bitMask() & EntityFieldId.TAGS.bitMask()) != 0L
                        ? EntityEffect.writeFieldsAndAllTags(tMask, ef.field().bitMask(), nonSelf)
                        : EntityEffect.writeFields(tMask, ef.field().bitMask(), nonSelf);
                yield EffectAnalyzer.entityRefResolutionEffect(ef.entity())
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            }
            case EntityTag et -> EffectAnalyzer.entityRefResolutionEffect(et.entity())
                    .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE,
                            EntityEffect.writeTag(EffectAnalyzer.entityRefTypeMask(et.entity()),
                                    et.tag(), EffectAnalyzer.isNonSelf(et.entity())),
                            false, false, false, false));
            case EntityPath ep -> {
                long tMask = EffectAnalyzer.entityRefTypeMask(ep.entity());
                boolean nonSelf = EffectAnalyzer.isNonSelf(ep.entity());
                boolean touchesTags = ep.path().isEmpty() || "Tags".equals(ep.path().topKey()) || "*".equals(ep.path().topKey());
                EntityEffect ee = touchesTags
                        ? EntityEffect.writeFieldsAndAllTags(tMask, -1L, nonSelf)
                        : EntityEffect.writeFields(tMask, -1L, nonSelf);
                yield EffectAnalyzer.entityRefResolutionEffect(ep.entity())
                        .merge(new EffectSummary(0, 0, ScoreEffect.NONE, StorageEffect.NONE, ee,
                                false, false, false, false));
            }
            case Block b -> {
                int ctx = CTX_DIM_MASK;
                if (b.pos().readsPosition()) ctx |= CTX_POS_MASK;
                if (b.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
                yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        false, true, false, false);
            }
            case BlockPath bp -> {
                int ctx = CTX_DIM_MASK;
                if (bp.pos().readsPosition()) ctx |= CTX_POS_MASK;
                if (bp.pos().readsRotation()) ctx |= CTX_ROT_MASK | CTX_ANCHOR_MASK;
                yield new EffectSummary(ctx, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
                        false, true, false, false);
            }
            case Bossbar ignored -> EffectSummary.WRITE_BOSSBAR;
        };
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
