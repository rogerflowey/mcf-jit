package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Alias analysis for entity selectors on Orthogonal IR v2:
 * <ol>
 *   <li>Produces an external {@link SnapshotAnalysis} metadata map determining whether each
 *       {@link IrOp.ForEachEntity} requires snapshotting its matched entity list — NEVER mutating
 *       or baking analysis flags into the {@link IrOp.ForEachEntity} AST node!</li>
 *   <li>Verifies legality of fusing two adjacent {@link IrOp.ForEachEntity} loops without violating
 *       selector-membership or cross-entity data dependencies.</li>
 * </ol>
 */
public final class SelectorAliasAnalysis {

    private SelectorAliasAnalysis() {}

    /**
     * Pure analysis metadata map: maps each {@link IrOp.ForEachEntity} instance (by identity)
     * to whether snapshotting is required before iteration.
     */
    public static final class SnapshotAnalysis {
        private final IdentityHashMap<IrOp.ForEachEntity, Boolean> map;
        private final int totalLoops;
        private final int snapshotEliminated;

        private SnapshotAnalysis(IdentityHashMap<IrOp.ForEachEntity, Boolean> map, int totalLoops, int snapshotEliminated) {
            this.map = map;
            this.totalLoops = totalLoops;
            this.snapshotEliminated = snapshotEliminated;
        }

        public boolean requiresSnapshot(IrOp.ForEachEntity loop) {
            Boolean v = map.get(loop);
            return v == null || v;
        }

        public int totalLoops() { return totalLoops; }
        public int snapshotEliminatedCount() { return snapshotEliminated; }
        public Map<IrOp.ForEachEntity, Boolean> asMap() { return Collections.unmodifiableMap(map); }
    }

    /**
     * Computes {@link SnapshotAnalysis} for every {@link IrOp.ForEachEntity} across an entire {@link IrPack}.
     */
    public static SnapshotAnalysis analyzeSnapshots(IrPack pack, EffectAnalyzer effects) {
        IdentityHashMap<IrOp.ForEachEntity, Boolean> map = new IdentityHashMap<>();
        int[] counts = new int[2]; // [total, eliminated]
        for (IrFunction fn : pack.functions().values()) {
            if (fn.kind() != FunctionKind.DYNAMIC_MACRO) {
                walkRegion(fn.body(), effects, map, counts);
            }
        }
        return new SnapshotAnalysis(map, counts[0], counts[1]);
    }

    /**
     * Computes {@link SnapshotAnalysis} for a single {@link IrFunction}.
     */
    public static SnapshotAnalysis analyzeFunctionSnapshots(IrFunction fn, EffectAnalyzer effects) {
        IdentityHashMap<IrOp.ForEachEntity, Boolean> map = new IdentityHashMap<>();
        int[] counts = new int[2];
        walkRegion(fn.body(), effects, map, counts);
        return new SnapshotAnalysis(map, counts[0], counts[1]);
    }

    private static void walkRegion(
            Region region,
            EffectAnalyzer effects,
            IdentityHashMap<IrOp.ForEachEntity, Boolean> map,
            int[] counts
    ) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.ForEachEntity f) {
                boolean snap = requiresSnapshot(f, effects);
                map.put(f, snap);
                counts[0]++;
                if (!snap) counts[1]++;
            }
            for (Region child : op.childRegions()) {
                walkRegion(child, effects, map, counts);
            }
        }
    }

    public static boolean requiresSnapshot(IrOp.ForEachEntity loop, EffectAnalyzer effects) {
        return requiresSnapshot(loop.selector(), loop.relation(), effects.analyzeRegion(loop.body()));
    }

    public static boolean requiresSnapshot(SelectorPlan selector, EffectSummary bodyEffects) {
        if (selector.isSelfOnly()) return false;
        if (bodyEffects.opaqueWorldBarrier()) return true;

        EntityEffect ent = bodyEffects.entities();
        if (ent.killsEntities()) return true;
        if (ent.spawnsEntities() && (ent.writeTypeMask() & selector.entityTypeMask()) != 0L) return true;

        int flags = selector.extraFilterFlags();
        // Predicate, advancements, or unrecognized opaque filters may depend on any mutable state.
        if ((flags & (SelectorPlan.FILTER_PREDICATE | SelectorPlan.FILTER_ADVANCEMENTS | SelectorPlan.FILTER_OPAQUE)) != 0) {
            if (!bodyEffects.isSideEffectFree()) return true;
        }

        // NBT filter reads arbitrary entity NBT fields and tags!
        if ((flags & SelectorPlan.FILTER_NBT) != 0) {
            if (ent.writeFieldMask() != 0L || ent.writeAllTags() || !ent.writtenTags().isEmpty()) {
                return true;
            }
        }

        if (selector.readsTags()) {
            if (ent.writeAllTags()) return true;
            if ((flags & SelectorPlan.FILTER_ANY_TAG) != 0 && !ent.writtenTags().isEmpty()) return true;
            if (!Collections.disjoint(ent.writtenTags(), selector.requiredTags())
                    || !Collections.disjoint(ent.writtenTags(), selector.excludedTags())) {
                return true;
            }
        }

        if (selector.usesPosition() && (ent.writeFieldMask() & EntityFieldId.ALL_POS_MASK) != 0L) {
            return true;
        }
        if ((flags & SelectorPlan.FILTER_ROTATION) != 0 && (ent.writeFieldMask() & EntityFieldId.ALL_ROT_MASK) != 0L) {
            return true;
        }
        if ((flags & SelectorPlan.FILTER_GAMEMODE) != 0 && (ent.writeFieldMask() & EntityFieldId.GAMEMODE.bitMask()) != 0L) {
            return true;
        }
        if ((flags & SelectorPlan.FILTER_TEAM) != 0 && (ent.writeFieldMask() & EntityFieldId.TEAM.bitMask()) != 0L) {
            return true;
        }
        if ((flags & SelectorPlan.FILTER_LEVEL) != 0 && (ent.writeFieldMask() & EntityFieldId.XP.bitMask()) != 0L) {
            return true;
        }
        if (selector.namedTarget() != null && selector.base() != SelectorPlan.SelectorBase.NAMED_ENTITY
                && (ent.writeFieldMask() & EntityFieldId.CUSTOM_MERGE.bitMask()) != 0L) {
            return true;
        }

        if (selector.readsScores()) {
            for (String obj : selector.scoreFilters().keySet()) {
                if (bodyEffects.scores().writesObjective(obj)) {
                    return true;
                }
            }
        }

        return false;
    }

    private static boolean mutatesRelationMembership(EntityRelation relation, EffectSummary bodyEffects) {
        if (bodyEffects.opaqueWorldBarrier()) return true;
        EntityEffect ent = bodyEffects.entities();
        if (ent.spawnsEntities() || ent.killsEntities()) return true;
        if (relation == EntityRelation.PASSENGERS
                || relation == EntityRelation.VEHICLE
                || relation == EntityRelation.CONTROLLER) {
            return (ent.writeFieldMask() & EntityFieldId.PASSENGERS.bitMask()) != 0L;
        }
        // Other relations (attacker, leasher, origin, owner, target) can be mutated by arbitrary entity field writes.
        return ent.writeFieldMask() != 0L;
    }

    public static boolean requiresSnapshot(SelectorPlan selector, EntityRelation relation, EffectSummary bodyEffects) {
        if (relation != null) {
            if (!relation.isMultiTarget()) return false;
            return mutatesRelationMembership(relation, bodyEffects);
        }
        return requiresSnapshot(selector, bodyEffects);
    }

    /**
     * Strictly verifies whether two adjacent {@link IrOp.ForEachEntity} loops can be fused:
     * {@code for e: A(e); for e: B(e);} &rarr; {@code for e: { A(e); B(e); }}.
     */
    public static boolean canFuseForEach(
            IrOp.ForEachEntity first,
            EffectSummary firstEffects,
            IrOp.ForEachEntity second,
            EffectSummary secondEffects
    ) {
        if (!Objects.equals(first.relation(), second.relation())) return false;
        if (!first.selector().equals(second.selector())) return false;

        // Random selectors (@r / sort=random) or potentially non-deterministic predicate/opaque selectors
        // may yield different entities on the two separate commands -> NEVER fuse!
        if (first.relation() == null
                && (first.selector().isRandom()
                        || first.selector().hasPredicateFilter()
                        || first.selector().hasOpaqueFilter())) {
            return false;
        }

        if (firstEffects.opaqueWorldBarrier() || secondEffects.opaqueWorldBarrier()) return false;
        if (firstEffects.mayReturn() || secondEffects.mayReturn()) return false;

        if (first.relation() != null) {
            if (mutatesRelationMembership(first.relation(), firstEffects)
                    || mutatesRelationMembership(first.relation(), secondEffects)) {
                return false;
            }
        } else {
            if (requiresSnapshot(first.selector(), null, firstEffects)) return false;
            if (requiresSnapshot(second.selector(), null, secondEffects)) return false;
        }

        if (firstEffects.scores().conflictsCrossEntity(secondEffects.scores())) return false;
        if (firstEffects.storage().conflictsWith(secondEffects.storage())) return false;

        if ((firstEffects.writesBlocks() && (secondEffects.readsBlocks() || secondEffects.writesBlocks()))
                || (secondEffects.writesBlocks() && firstEffects.readsBlocks())) {
            return false;
        }

        EntityEffect e1 = firstEffects.entities();
        EntityEffect e2 = secondEffects.entities();
        if (e1.touchesNonSelfEntities() || e2.touchesNonSelfEntities()) {
            return false;
        }

        // If first mutates any Ctx slot (other than EXECUTOR which second rebinds if it's `as`)
        // that second reads live-in, check that first doesn't clobber second's expected outer Ctx.
        int firstNonExecCtxWrite = firstEffects.ctxWriteMask() & ~StateLoc.CTX_EXECUTOR_MASK;
        if ((firstNonExecCtxWrite & secondEffects.ctxReadMask()) != 0) {
            return false;
        }

        // If first writes @s POS/ROT and second reads POS/ROT via Ctx (e.g. second had outer Ctx), reject
        // unless second explicitly overwrote Ctx from @s (in which case secondEffects.ctxReadMask() does NOT have POS/ROT!).
        boolean firstWritesPos = (e1.writeFieldMask() & EntityFieldId.ALL_POS_MASK) != 0;
        boolean firstWritesRot = (e1.writeFieldMask() & EntityFieldId.ALL_ROT_MASK) != 0;
        if (firstWritesPos && (secondEffects.ctxReadMask() & StateLoc.CTX_POS_MASK) != 0) return false;
        if (firstWritesRot && (secondEffects.ctxReadMask() & StateLoc.CTX_ROT_MASK) != 0) return false;

        return true;
    }
}
