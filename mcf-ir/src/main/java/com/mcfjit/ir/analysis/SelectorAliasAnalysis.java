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
            if (bodyEffects.mutatesState()) return true;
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
                && (ent.writeFieldMask() & EntityFieldId.CUSTOM_MERGE.singleBit()) != 0L) {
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

        if (firstEffects.conflictsCrossEntity(secondEffects)) return false;

        if (first.relation() != null) {
            if (mutatesRelationMembership(first.relation(), firstEffects)
                    || mutatesRelationMembership(first.relation(), secondEffects)) {
                return false;
            }
        } else {
            if (requiresSnapshot(first.selector(), null, firstEffects)) return false;
            if (requiresSnapshot(second.selector(), null, secondEffects)) return false;
        }

        EntityEffect e1 = firstEffects.entities();

        // If first net-clobbers any Ctx slot (ignoring balanced save/restore scopes such as `at @s`)
        // that second reads live-in, reject fusion so first cannot clobber second's expected outer Ctx
        // (e.g. `as @e` + `at @e`).
        // Valid `as @e` + `as @e` and `as @e at @s` + `as @e at @s` fusions work because
        // EffectAnalyzer.analyzeRegionStatic clears CTX_EXECUTOR from secondEffects.ctxReadMask()
        // and netClobberedCtxMask clears balanced save/restore slots.
        if ((netClobberedCtxMask(first.body(), firstEffects) & secondEffects.ctxReadMask()) != 0) {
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

    /**
     * O(|secondEffects|) variant of {@link #canFuseForEach} operating directly against a mutable
     * {@link EffectAnalyzer.MutableEffectAcc} for the accumulated fused prefix (eliminates O(K^2)
     * region re-analysis and immutable set copies in {@code ForEachFusionPass}).
     */
    public static boolean canFuseForEachAcc(
            IrOp.ForEachEntity first,
            EffectAnalyzer.MutableEffectAcc firstAcc,
            IrOp.ForEachEntity second,
            EffectSummary secondEffects
    ) {
        return canFuseForEachAcc(first, firstAcc, firstAcc.ctxWriteMask, second, secondEffects);
    }

    public static boolean canFuseForEachAcc(
            IrOp.ForEachEntity first,
            EffectAnalyzer.MutableEffectAcc firstAcc,
            int firstNetCtxClobberMask,
            IrOp.ForEachEntity second,
            EffectSummary secondEffects
    ) {
        if (!Objects.equals(first.relation(), second.relation())) return false;
        if (!first.selector().equals(second.selector())) return false;

        if (first.relation() == null
                && (first.selector().isRandom()
                        || first.selector().hasPredicateFilter()
                        || first.selector().hasOpaqueFilter())) {
            return false;
        }

        if (firstAcc.conflictsCrossEntity(secondEffects)) return false;

        if (first.relation() != null) {
            if (mutatesRelationMembershipAcc(first.relation(), firstAcc)
                    || mutatesRelationMembership(first.relation(), secondEffects)) {
                return false;
            }
        } else {
            if (requiresSnapshotAcc(first.selector(), firstAcc)) return false;
            if (requiresSnapshot(second.selector(), null, secondEffects)) return false;
        }

        if ((firstNetCtxClobberMask & secondEffects.ctxReadMask()) != 0) {
            return false;
        }

        long firstWriteFields = firstAcc.entityAll ? -1L : firstAcc.entWriteFieldMask;
        boolean firstWritesPos = (firstWriteFields & EntityFieldId.ALL_POS_MASK) != 0;
        boolean firstWritesRot = (firstWriteFields & EntityFieldId.ALL_ROT_MASK) != 0;
        if (firstWritesPos && (secondEffects.ctxReadMask() & StateLoc.CTX_POS_MASK) != 0) return false;
        if (firstWritesRot && (secondEffects.ctxReadMask() & StateLoc.CTX_ROT_MASK) != 0) return false;

        return true;
    }

    /**
     * Computes the coarse 5D Ctx mask that {@code body} may leave modified on normal exit,
     * excluding slots proven to be saved before modification into an immutable local and
     * unconditionally restored from that local before region exit (e.g., {@code execute ... at @s}).
     */
    public static int netClobberedCtxMask(Region body, EffectSummary bodyEff) {
        int coarseWrites = bodyEff.ctxWriteMask();
        if (coarseWrites == 0 || bodyEff.mayReturn()) {
            return coarseWrites;
        }
        int[] saveLocal = new int[8];
        java.util.Arrays.fill(saveLocal, -1);
        int writtenFine = 0;
        int restoredFine = 0;

        for (IrOp op : body.ops()) {
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Local loc) {
                    int id = loc.id();
                    for (int s = 0; s < 8; s++) {
                        if (saveLocal[s] == id) saveLocal[s] = -1;
                    }
                    if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                        int idx = c.slot().ordinal();
                        int bit = 1 << idx;
                        if ((writtenFine & bit) == 0 || (restoredFine & bit) != 0) {
                            saveLocal[idx] = id;
                        }
                    }
                } else if (ws.target() instanceof StateLoc.Ctx c) {
                    int idx = c.slot().ordinal();
                    int bit = 1 << idx;
                    writtenFine |= bit;
                    if (ws.value() instanceof Expr.Load ld
                            && ld.loc() instanceof StateLoc.Local loc
                            && loc.id() == saveLocal[idx]) {
                        restoredFine |= bit;
                    } else {
                        restoredFine &= ~bit;
                    }
                }
            } else if (op instanceof IrOp.LoopControl) {
                return coarseWrites;
            } else {
                invalidateWrittenSaveLocals(op, saveLocal);
                if (!(op instanceof IrOp.ForEachEntity)) {
                    writtenFine |= 0xFF;
                    restoredFine = 0;
                }
            }
        }
        int clobberedFine = ContextLivenessAnalysis.coarseToFineMask(coarseWrites) & ~restoredFine;
        return ContextLivenessAnalysis.fineToCoarseMask(clobberedFine);
    }

    private static void invalidateWrittenSaveLocals(IrOp op, int[] saveLocal) {
        if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local loc) {
            int id = loc.id();
            for (int s = 0; s < 8; s++) if (saveLocal[s] == id) saveLocal[s] = -1;
        } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
            int id = intr.dstLocal();
            for (int s = 0; s < 8; s++) if (saveLocal[s] == id) saveLocal[s] = -1;
        } else if (op instanceof IrOp.ForEachEntity fe) {
            int id = fe.elemLocal();
            for (int s = 0; s < 8; s++) if (saveLocal[s] == id) saveLocal[s] = -1;
        }
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) {
                invalidateWrittenSaveLocals(c, saveLocal);
            }
        }
    }

    private static boolean mutatesRelationMembershipAcc(EntityRelation relation, EffectAnalyzer.MutableEffectAcc acc) {
        if (acc.opaqueWorldBarrier || acc.entityAll || acc.entSpawns || acc.entKills) return true;
        if (relation == EntityRelation.PASSENGERS
                || relation == EntityRelation.VEHICLE
                || relation == EntityRelation.CONTROLLER) {
            return (acc.entWriteFieldMask & EntityFieldId.PASSENGERS.bitMask()) != 0L;
        }
        return acc.entWriteFieldMask != 0L;
    }

    private static boolean requiresSnapshotAcc(SelectorPlan selector, EffectAnalyzer.MutableEffectAcc acc) {
        if (selector.isSelfOnly()) return false;
        if (acc.opaqueWorldBarrier || acc.entityAll || acc.entKills) return true;
        if (acc.entSpawns && (acc.entWriteTypeMask & selector.entityTypeMask()) != 0L) return true;

        int flags = selector.extraFilterFlags();
        if ((flags & (SelectorPlan.FILTER_PREDICATE | SelectorPlan.FILTER_ADVANCEMENTS | SelectorPlan.FILTER_OPAQUE)) != 0) {
            if (acc.mutatesState()) return true;
        }
        if ((flags & SelectorPlan.FILTER_NBT) != 0) {
            if (acc.entWriteFieldMask != 0L || acc.entWriteAllTags
                    || (acc.entWrittenTags != null && !acc.entWrittenTags.isEmpty())) {
                return true;
            }
        }
        if (selector.readsTags()) {
            if (acc.entWriteAllTags) return true;
            if (acc.entWrittenTags != null && !acc.entWrittenTags.isEmpty()) {
                if ((flags & SelectorPlan.FILTER_ANY_TAG) != 0) return true;
                for (String tag : selector.requiredTags()) {
                    if (acc.entWrittenTags.contains(tag)) return true;
                }
                for (String tag : selector.excludedTags()) {
                    if (acc.entWrittenTags.contains(tag)) return true;
                }
            }
        }
        if (selector.usesPosition() && (acc.entWriteFieldMask & EntityFieldId.ALL_POS_MASK) != 0L) return true;
        if ((flags & SelectorPlan.FILTER_ROTATION) != 0 && (acc.entWriteFieldMask & EntityFieldId.ALL_ROT_MASK) != 0L) return true;
        if ((flags & SelectorPlan.FILTER_GAMEMODE) != 0 && (acc.entWriteFieldMask & EntityFieldId.GAMEMODE.bitMask()) != 0L) return true;
        if ((flags & SelectorPlan.FILTER_TEAM) != 0 && (acc.entWriteFieldMask & EntityFieldId.TEAM.bitMask()) != 0L) return true;
        if ((flags & SelectorPlan.FILTER_LEVEL) != 0 && (acc.entWriteFieldMask & EntityFieldId.XP.bitMask()) != 0L) return true;
        if (selector.namedTarget() != null && selector.base() != SelectorPlan.SelectorBase.NAMED_ENTITY
                && (acc.entWriteFieldMask & EntityFieldId.CUSTOM_MERGE.singleBit()) != 0L) {
            return true;
        }
        if (selector.readsScores()) {
            for (String obj : selector.scoreFilters().keySet()) {
                if (acc.writesObjective(obj)) return true;
            }
        }
        return false;
    }
}
