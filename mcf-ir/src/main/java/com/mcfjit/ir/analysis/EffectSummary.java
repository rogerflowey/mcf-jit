package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.StateLoc;

import java.util.Objects;

/**
 * 6-domain orthogonal effect lattice for Orthogonal IR v2 analyses and optimization legality:
 * <ol>
 *   <li>5D Execution context ({@code ctxReadMask}, {@code ctxWriteMask})</li>
 *   <li>Scoreboards ({@link ScoreEffect}: {@code dummy} vs {@code criterion})</li>
 *   <li>Command storage ({@link StorageEffect}: keyed by {@code (ns, topKey)})</li>
 *   <li>Entities ({@link EntityEffect}: {@code typeMask x tagSet x fieldMask x lifecycle})</li>
 *   <li>World blocks ({@code readsBlocks}, {@code writesBlocks})</li>
 *   <li>Opaque world barrier &amp; control-flow return ({@code opaqueWorldBarrier}, {@code mayReturn})</li>
 * </ol>
 */
public record EffectSummary(
        int ctxReadMask,
        int ctxWriteMask,
        ScoreEffect scores,
        StorageEffect storage,
        EntityEffect entities,
        boolean readsBlocks,
        boolean writesBlocks,
        boolean opaqueWorldBarrier,
        boolean mayReturn,
        boolean readsWorldGlobals,
        boolean writesWorldGlobals,
        boolean usesRng
) {
    public EffectSummary(
            int ctxReadMask,
            int ctxWriteMask,
            ScoreEffect scores,
            StorageEffect storage,
            EntityEffect entities,
            boolean readsBlocks,
            boolean writesBlocks,
            boolean opaqueWorldBarrier,
            boolean mayReturn
    ) {
        this(ctxReadMask, ctxWriteMask, scores, storage, entities,
                readsBlocks, writesBlocks, opaqueWorldBarrier, mayReturn,
                false, false, false);
    }

    public static final EffectSummary PURE = new EffectSummary(
            0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
            false, false, false, false, false, false, false);

    /**
     * Non-mutating visual/audio client feedback ({@code particle}, {@code playsound}, static {@code tellraw}/{@code title}):
     * {@code opaqueWorldBarrier = false} and zero score/storage/entity/block reads or writes, so it does NOT break
     * {@code Mem2Reg}, {@code Loop}, {@code ForEachFusion}, or {@code RedundantFenceElim}.
     */
    public static final EffectSummary AUDIO_VISUAL_ONLY = new EffectSummary(
            StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK,
            0,
            ScoreEffect.NONE,
            StorageEffect.NONE,
            EntityEffect.NONE,
            false, false, false, false, false, false, false);

    public static final EffectSummary OPAQUE_BARRIER = new EffectSummary(
            StateLoc.CTX_ALL_MASK, 0, ScoreEffect.ALL, StorageEffect.ALL, EntityEffect.ALL,
            true, true, true, false, true, true, true);

    // === VANILLA COMMAND COVERAGE ===
    /**
     * Sound effect for a lifted Vanilla command that may synchronously invoke datapack callbacks
     * (e.g. player {@code CriteriaTriggers.INVENTORY_CHANGED}/{@code EFFECTS_CHANGED}/{@code START_RIDING_TRIGGER}
     * advancement {@code rewards.function}, or MC 1.21+ enchantment {@code post_attack} {@code run_function}).
     * <p>
     * Flushes &amp; reloads promoted scores, blocks unsound cross-op score/storage/entity/block/world-global/RNG
     * reordering or loop fusion/snapshot elimination, while preserving exact caller 5D {@code Ctx} liveness and {@code LocalDir} LICM.
     */
    public static EffectSummary callbackCapable(int ctxReadMask) {
        return new EffectSummary(ctxReadMask, 0, ScoreEffect.ALL, StorageEffect.ALL, EntityEffect.ALL,
                true, true, false, false, true, true, true);
    }

    public EffectSummary {
        Objects.requireNonNull(scores, "scores");
        Objects.requireNonNull(storage, "storage");
        Objects.requireNonNull(entities, "entities");
    }

    public EffectSummary merge(EffectSummary other) {
        if (this == PURE) return other;
        if (other == PURE) return this;
        return new EffectSummary(
                this.ctxReadMask | other.ctxReadMask,
                this.ctxWriteMask | other.ctxWriteMask,
                this.scores.merge(other.scores),
                this.storage.merge(other.storage),
                this.entities.merge(other.entities),
                this.readsBlocks || other.readsBlocks,
                this.writesBlocks || other.writesBlocks,
                this.opaqueWorldBarrier || other.opaqueWorldBarrier,
                this.mayReturn || other.mayReturn,
                this.readsWorldGlobals || other.readsWorldGlobals,
                this.writesWorldGlobals || other.writesWorldGlobals,
                this.usesRng || other.usesRng
        );
    }

    /**
     * Returns {@code true} if reordering {@code this} and {@code other} could change observable behavior.
     */
    public boolean conflictsWith(EffectSummary other) {
        if (this == PURE && other == PURE) return false;
        if (this.opaqueWorldBarrier || other.opaqueWorldBarrier) return true;
        if (this.mayReturn || other.mayReturn) return true;
        if (this.usesRng && other.usesRng) return true;
        // Context read/write conflict
        if ((this.ctxWriteMask & (other.ctxReadMask | other.ctxWriteMask)) != 0
                || (other.ctxWriteMask & this.ctxReadMask) != 0) {
            return true;
        }
        // Block conflict
        if ((this.writesBlocks && (other.readsBlocks || other.writesBlocks))
                || (other.writesBlocks && this.readsBlocks)) {
            return true;
        }
        // World-global conflict (world time, weather, etc.)
        if ((this.writesWorldGlobals && (other.readsWorldGlobals || other.writesWorldGlobals))
                || (other.writesWorldGlobals && this.readsWorldGlobals)) {
            return true;
        }
        return this.scores.conflictsWith(other.scores)
                || this.storage.conflictsWith(other.storage)
                || this.entities.conflictsWith(other.entities);
    }

    public boolean isSideEffectFree() {
        return !opaqueWorldBarrier && !mayReturn && !writesBlocks && !writesWorldGlobals && !usesRng
                && ctxWriteMask == 0
                && !scores.writesAnyScore()
                && !storage.writeAll() && storage.writes().isEmpty()
                && entities.writeFieldMask() == 0L && !entities.writeAllTags()
                && entities.writtenTags().isEmpty() && !entities.spawnsEntities() && !entities.killsEntities();
    }
}
