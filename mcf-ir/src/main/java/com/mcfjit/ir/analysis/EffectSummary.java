package com.mcfjit.ir.analysis;

import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.model.EntityFieldId;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.StateLoc;

import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Closed, compositional orthogonal effect lattice for Orthogonal IR v2 analyses and optimization legality:
 * <ol>
 *   <li>5D Execution context ({@code ctxReadMask}, {@code ctxWriteMask})</li>
 *   <li>Scoreboards ({@link ScoreEffect}: {@code dummy} vs {@code criterion})</li>
 *   <li>Command storage ({@link StorageEffect}: keyed by {@code (ns, topKey)})</li>
 *   <li>Entities ({@link EntityEffect}: {@code typeMask x tagSet x fieldMask x lifecycle})</li>
 *   <li>World blocks ({@code readsBlocks}, {@code writesBlocks}), world globals, RNG, and bossbars</li>
 *   <li>Observable client I/O ({@code observableIo}: chat/title/sound/particle ordering), opaque world barrier, &amp; control-flow return</li>
 * </ol>
 * <p>
 * Passes MUST query legality via the centralized relational methods on this record
 * ({@link #conflictsWith(EffectSummary)}, {@link #conflictsCrossEntity(EffectSummary)},
 * {@link #blocksFence(EntityEffect)}, {@link #requiresScoreFlush(Set)}, {@link #requiresScoreReload(Set)})
 * instead of manually deconstructing individual fields.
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
        boolean usesRng,
        boolean readsBossbar,
        boolean writesBossbar,
        boolean observableIo
) {
    /** Backward-compatible 9-argument telescoping constructor. */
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
                false, false, false, false, false, false);
    }

    /** Backward-compatible 12-argument telescoping constructor. */
    public EffectSummary(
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
        this(ctxReadMask, ctxWriteMask, scores, storage, entities,
                readsBlocks, writesBlocks, opaqueWorldBarrier, mayReturn,
                readsWorldGlobals, writesWorldGlobals, usesRng,
                false, false, false);
    }

    public static final EffectSummary PURE = new EffectSummary(
            0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
            false, false, false, false, false, false, false, false, false, false);

    /**
     * Non-mutating visual/audio client feedback ({@code particle}, {@code playsound}, static {@code tellraw}/{@code title}):
     * {@code opaqueWorldBarrier = false} and zero score/storage/entity/block/bossbar reads or writes,
     * while {@code observableIo = true} preserves observable chat/title/sound/particle ordering and prevents DSE/hoisting.
     */
    public static final EffectSummary AUDIO_VISUAL_ONLY = new EffectSummary(
            StateLoc.CTX_POS_MASK | StateLoc.CTX_ROT_MASK | StateLoc.CTX_DIM_MASK | StateLoc.CTX_EXECUTOR_MASK,
            0,
            ScoreEffect.NONE,
            StorageEffect.NONE,
            EntityEffect.NONE,
            false, false, false, false, false, false, false, false, false, true);

    public static final EffectSummary READ_BOSSBAR = new EffectSummary(
            0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
            false, false, false, false, false, false, false, true, false, false);

    public static final EffectSummary WRITE_BOSSBAR = new EffectSummary(
            0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
            false, false, false, false, false, false, false, false, true, false);

    /**
     * Effect of {@link com.mcfjit.ir.model.StoreMode#COUNT_SUCCESS}: increments
     * {@code JitExecState.successCount} without touching scoreboards, storage, entities, or blocks,
     * while setting {@code observableIo = true} so optimizers never hoist, reorder, or eliminate it.
     */
    public static final EffectSummary COUNT_SUCCESS = new EffectSummary(
            0, 0, ScoreEffect.NONE, StorageEffect.NONE, EntityEffect.NONE,
            false, false, false, false, false, false, false, false, false, true);

    public static final EffectSummary OPAQUE_BARRIER = new EffectSummary(
            StateLoc.CTX_ALL_MASK, 0, ScoreEffect.ALL, StorageEffect.ALL, EntityEffect.ALL,
            true, true, true, false, true, true, true, true, true, true);

    // === VANILLA COMMAND COVERAGE ===
    /**
     * Sound effect for a lifted Vanilla command that may synchronously invoke datapack callbacks
     * (e.g. player {@code CriteriaTriggers.INVENTORY_CHANGED}/{@code EFFECTS_CHANGED}/{@code START_RIDING_TRIGGER}
     * advancement {@code rewards.function}, or MC 1.21+ enchantment {@code post_attack} {@code run_function}).
     * <p>
     * Flushes &amp; reloads promoted scores, blocks unsound cross-op score/storage/entity/block/world-global/bossbar/RNG/IO
     * reordering or loop fusion/snapshot elimination, while preserving exact caller 5D {@code Ctx} liveness and {@code LocalDir} LICM.
     */
    public static EffectSummary callbackCapable(int ctxReadMask) {
        return new EffectSummary(ctxReadMask, 0, ScoreEffect.ALL, StorageEffect.ALL, EntityEffect.ALL,
                true, true, false, false, true, true, true, true, true, true);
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
                this.usesRng || other.usesRng,
                this.readsBossbar || other.readsBossbar,
                this.writesBossbar || other.writesBossbar,
                this.observableIo || other.observableIo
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
        if (this.observableIo && other.observableIo) return true;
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
        // Bossbar conflict
        if ((this.writesBossbar && (other.readsBossbar || other.writesBossbar))
                || (other.writesBossbar && this.readsBossbar)) {
            return true;
        }
        return this.scores.conflictsWith(other.scores)
                || this.storage.conflictsWith(other.storage)
                || this.entities.conflictsWith(other.entities);
    }

    /**
     * Centralized cross-entity conflict query for {@code ForEachEntity} loop fusion:
     * returns {@code true} if interleaving {@code this(e1)} and {@code other(e2)} across distinct
     * entities {@code e1 != e2} could change observable behavior.
     */
    public boolean conflictsCrossEntity(EffectSummary other) {
        if (this == PURE && other == PURE) return false;
        if (this.opaqueWorldBarrier || other.opaqueWorldBarrier) return true;
        if (this.mayReturn || other.mayReturn) return true;
        if (this.usesRng && other.usesRng) return true;
        if (this.observableIo && other.observableIo) return true;
        if ((this.writesBlocks && (other.readsBlocks || other.writesBlocks))
                || (other.writesBlocks && this.readsBlocks)) {
            return true;
        }
        if ((this.writesWorldGlobals && (other.readsWorldGlobals || other.writesWorldGlobals))
                || (other.writesWorldGlobals && this.readsWorldGlobals)) {
            return true;
        }
        if ((this.writesBossbar && (other.readsBossbar || other.writesBossbar))
                || (other.writesBossbar && this.readsBossbar)) {
            return true;
        }
        if (this.scores.conflictsCrossEntity(other.scores)) return true;
        if (this.storage.conflictsWith(other.storage)) return true;
        if (this.entities.touchesNonSelfEntities() || other.entities.touchesNonSelfEntities()) return true;
        if (this.entities.spawnsEntities() || this.entities.killsEntities()
                || other.entities.spawnsEntities() || other.entities.killsEntities()) {
            return true;
        }
        return false;
    }

    /**
     * Centralized synchronization-fence legality query: returns {@code true} if an operation with
     * {@code this} effect may observe or be affected by unflushed entity mutations described by {@code dirty},
     * meaning a pending {@code ENTITY_SYNC} fence MUST NOT be eliminated across this operation.
     */
    public boolean blocksFence(EntityEffect dirty) {
        if (dirty == null || dirty == EntityEffect.NONE) return false;
        if (this.opaqueWorldBarrier || this.mayReturn) return true;
        if (this.entities.spawnsEntities() || this.entities.killsEntities()) return true;

        long dirtyFields = dirty.writeFieldMask();
        long dirtyTypes = dirty.writeTypeMask();
        if (dirtyTypes != 0L && (this.entities.readTypeMask() & dirtyTypes) != 0L) {
            if ((this.entities.readFieldMask() & dirtyFields) != 0L) {
                return true;
            }
            boolean dirtyWritesTags = dirty.writeAllTags() || !dirty.writtenTags().isEmpty()
                    || (dirtyFields & EntityFieldId.TAGS.bitMask()) != 0L;
            if (dirtyWritesTags) {
                if (this.entities.readAllTags()) return true;
                if (dirty.writeAllTags() || (dirtyFields & EntityFieldId.TAGS.bitMask()) != 0L) {
                    if (!this.entities.readTags().isEmpty()) return true;
                } else if (!Collections.disjoint(this.entities.readTags(), dirty.writtenTags())) {
                    return true;
                }
            }
        }

        // Observable client I/O (particle/playsound/tellraw/title) depends on entity position/rotation rendering/context
        if (this.observableIo && (dirtyFields & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) != 0L) {
            return true;
        }
        return false;
    }

    /**
     * Centralized register-promotion barrier query: returns {@code true} if an operation with {@code this}
     * effect may read or write any scoreboard slot aliasing {@code promotedSlots}, requiring a
     * {@code SlotFlush} before execution.
     */
    public boolean requiresScoreFlush(Set<ScoreSlot> promotedSlots) {
        return requiresScoreFlush(promotedSlots, null);
    }

    public boolean requiresScoreFlush(Set<ScoreSlot> promotedSlots, IrPack pack) {
        if (promotedSlots == null || promotedSlots.isEmpty()) return false;
        if (this.opaqueWorldBarrier) return true;
        if (this.scores == ScoreEffect.NONE) return false;
        if (this.scores.dummyReadAll() || this.scores.dummyWriteAll()) return true;
        for (ScoreSlot slot : promotedSlots) {
            if (slotRequiresFlush(slot, pack)) return true;
        }
        return false;
    }

    /**
     * Centralized register-promotion reload query: returns {@code true} if an operation with {@code this}
     * effect may mutate any scoreboard slot aliasing {@code promotedSlots}, requiring a
     * {@code SlotLoad} after execution.
     */
    public boolean requiresScoreReload(Set<ScoreSlot> promotedSlots) {
        return requiresScoreReload(promotedSlots, null);
    }

    public boolean requiresScoreReload(Set<ScoreSlot> promotedSlots, IrPack pack) {
        if (promotedSlots == null || promotedSlots.isEmpty()) return false;
        if (this.opaqueWorldBarrier) return true;
        if (this.scores == ScoreEffect.NONE) return false;
        if (this.scores.dummyWriteAll()) return true;
        for (ScoreSlot slot : promotedSlots) {
            if (slotRequiresReload(slot, pack)) return true;
        }
        return false;
    }

    /**
     * Returns a 64-bit bitmask of promoted slots in {@code promoted} that MUST be flushed via
     * {@code SlotFlush} before executing an operation with {@code this} effect.
     * Bit {@code (1L << p.promotedIdx())} is set iff slot {@code p} may be read or written.
     * If {@code promoted.size() > 64} and any slot conflicts (or on full-clobber), conservatively returns {@code -1L}.
     */
    public long scoreFlushMask(List<PromotedSlot> promoted) {
        return scoreFlushMask(promoted, null);
    }

    public long scoreFlushMask(List<PromotedSlot> promoted, IrPack pack) {
        if (promoted == null || promoted.isEmpty()) return 0L;
        if (this.opaqueWorldBarrier) return allPromotedMask(promoted);
        if (this.scores == ScoreEffect.NONE) return 0L;
        if (this.scores.dummyReadAll() || this.scores.dummyWriteAll()) return allPromotedMask(promoted);
        int n = promoted.size();
        if (n > 64) {
            for (int i = 0; i < n; i++) {
                if (slotRequiresFlush(promoted.get(i).slot(), pack)) return -1L;
            }
            return 0L;
        }
        long mask = 0L;
        for (int i = 0; i < n; i++) {
            PromotedSlot p = promoted.get(i);
            if (slotRequiresFlush(p.slot(), pack)) {
                int idx = p.promotedIdx();
                if (idx < 0 || idx >= 64) return -1L;
                mask |= (1L << idx);
            }
        }
        return mask;
    }

    /**
     * Returns a 64-bit bitmask of promoted slots in {@code promoted} that MUST be reloaded via
     * {@code SlotLoad} after executing an operation with {@code this} effect.
     * Bit {@code (1L << p.promotedIdx())} is set iff slot {@code p} may be mutated.
     * If {@code promoted.size() > 64} and any slot conflicts (or on full-clobber), conservatively returns {@code -1L}.
     */
    public long scoreReloadMask(List<PromotedSlot> promoted) {
        return scoreReloadMask(promoted, null);
    }

    public long scoreReloadMask(List<PromotedSlot> promoted, IrPack pack) {
        if (promoted == null || promoted.isEmpty()) return 0L;
        if (this.opaqueWorldBarrier) return allPromotedMask(promoted);
        if (this.scores == ScoreEffect.NONE) return 0L;
        if (this.scores.dummyWriteAll()) return allPromotedMask(promoted);
        int n = promoted.size();
        if (n > 64) {
            for (int i = 0; i < n; i++) {
                if (slotRequiresReload(promoted.get(i).slot(), pack)) return -1L;
            }
            return 0L;
        }
        long mask = 0L;
        for (int i = 0; i < n; i++) {
            PromotedSlot p = promoted.get(i);
            if (slotRequiresReload(p.slot(), pack)) {
                int idx = p.promotedIdx();
                if (idx < 0 || idx >= 64) return -1L;
                mask |= (1L << idx);
            }
        }
        return mask;
    }

    private boolean slotRequiresFlush(ScoreSlot slot, IrPack pack) {
        if (slot.isDummy(pack)) {
            ScoreEffect.DummyKey key = ScoreEffect.DummyKey.fromSlot(slot);
            return this.scores.aliasesDummyRead(key) || this.scores.aliasesDummyWrite(key);
        }
        return this.scores.criterionReadAll() || this.scores.criterionWriteAll()
                || this.scores.criterionReads().contains(slot.objective())
                || this.scores.criterionWrites().contains(slot.objective());
    }

    private boolean slotRequiresReload(ScoreSlot slot, IrPack pack) {
        if (slot.isDummy(pack)) {
            ScoreEffect.DummyKey key = ScoreEffect.DummyKey.fromSlot(slot);
            return this.scores.aliasesDummyWrite(key);
        }
        return this.scores.criterionWriteAll()
                || this.scores.criterionWrites().contains(slot.objective());
    }

    private static long allPromotedMask(List<PromotedSlot> promoted) {
        int n = promoted.size();
        if (n >= 64) return -1L;
        long mask = 0L;
        for (int i = 0; i < n; i++) {
            int idx = promoted.get(i).promotedIdx();
            if (idx < 0 || idx >= 64) return -1L;
            mask |= (1L << idx);
        }
        return mask;
    }

    /**
     * Returns {@code true} if this operation mutates any state (excluding pure observable client I/O).
     */
    public boolean mutatesState() {
        return opaqueWorldBarrier || mayReturn || writesBlocks || writesWorldGlobals || writesBossbar || usesRng
                || ctxWriteMask != 0
                || scores.writesAnyScore()
                || storage.writeAll() || !storage.writes().isEmpty()
                || entities.writeFieldMask() != 0L || entities.writeAllTags()
                || !entities.writtenTags().isEmpty() || entities.spawnsEntities() || entities.killsEntities();
    }

    public boolean isSideEffectFree() {
        return !mutatesState() && !observableIo;
    }
}
