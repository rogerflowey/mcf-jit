package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;

/**
 * Alias analysis for entity selectors:
 * <ol>
 *   <li>Determines whether a {@link IrOp.ForkScope} requires snapshotting its matched entity list
 *       before iteration ({@code snapshotRequired}) or can safely iterate the indexed bucket directly.</li>
 *   <li>Determines whether two adjacent {@link IrOp.ForkScope}s can be legally fused without violating
 *       selector-membership or cross-entity data dependencies.</li>
 * </ol>
 */
public final class SelectorAliasAnalysis {

    private SelectorAliasAnalysis() {}

    /**
     * Returns {@code true} if executing a body with {@code bodyEffects} could mutate the membership
     * or ordering of {@code selector} while iterating.
     */
    public static boolean requiresSnapshot(SelectorPlan selector, EffectSummary bodyEffects) {
        if (selector.isSelfOnly()) return false;
        if (bodyEffects.opaqueWorldBarrier()) return true;

        EntityEffect ent = bodyEffects.entities();
        if (ent.spawnsEntities() || ent.killsEntities()) return true;

        // Tag-filtered selector invalidated if body writes any matching tag (or wildcard tags)
        if (selector.readsTags()) {
            if (ent.writeAllTags()) return true;
            if (!Collections.disjoint(ent.writtenTags(), selector.requiredTags())
                    || !Collections.disjoint(ent.writtenTags(), selector.excludedTags())) {
                return true;
            }
        }

        // Distance / nearest / furthest selector invalidated if body modifies entity positions
        if (selector.usesPosition() && (ent.writeFieldMask() & EntityFieldId.ALL_POS_MASK) != 0) {
            return true;
        }

        // Score-filtered selector invalidated if body writes any filtered objective
        if (selector.readsScores()) {
            for (String obj : selector.scoreFilters().keySet()) {
                if (bodyEffects.scores().writesObjective(obj)) {
                    return true;
                }
            }
        }

        return false;
    }

    public static boolean requiresSnapshot(SelectorPlan selector, EntityRelation onRelation, EffectSummary bodyEffects) {
        if (onRelation != null) {
            if (!onRelation.isMultiTarget()) return false;
            return bodyEffects.opaqueWorldBarrier() || bodyEffects.entities().spawnsEntities() || bodyEffects.entities().killsEntities();
        }
        return requiresSnapshot(selector, bodyEffects);
    }

    /**
     * Strictly verifies whether two adjacent {@link IrOp.ForkScope} loops can be fused:
     * {@code for e: A(e); for e: B(e);} &rarr; {@code for e: { A(e); B(e); }}.
     */
    public static boolean canFuseForkScopes(
            IrOp.ForkScope first,
            EffectSummary firstEffects,
            IrOp.ForkScope second,
            EffectSummary secondEffects
    ) {
        // Must iterate identical entity set (or relation)
        if (!java.util.Objects.equals(first.onRelation(), second.onRelation())) return false;
        if (!first.selector().equals(second.selector())) return false;
        if (first.atEntity() != second.atEntity()) {
            // Promoting an atEntity=false loop into an adjacent atEntity=true loop is sound iff
            // the atEntity=false body never reads POS, ROT, or DIM!
            int atBits = CtxDelta.CTX_POS | CtxDelta.CTX_ROT | CtxDelta.CTX_DIM;
            if (!first.atEntity() && (firstEffects.ctxReadMask() & atBits) != 0) return false;
            if (!second.atEntity() && (secondEffects.ctxReadMask() & atBits) != 0) return false;
        }

        // No barriers or early returns
        if (firstEffects.opaqueWorldBarrier() || secondEffects.opaqueWorldBarrier()) return false;
        if (firstEffects.mayReturn() || secondEffects.mayReturn()) return false;

        // Neither body may mutate selector membership/order (rejects tag mutation, spawn/kill, distance pos mutation, etc.)
        if (requiresSnapshot(first.selector(), first.onRelation(), firstEffects)) return false;
        if (requiresSnapshot(second.selector(), second.onRelation(), secondEffects)) return false;

        // No cross-entity shared scoreboard hazards (note: @s-only dummy scores on e1 vs e2 do NOT conflict!)
        if (firstEffects.scores().conflictsCrossEntity(secondEffects.scores())) return false;

        // No storage hazards
        if (firstEffects.storage().conflictsWith(secondEffects.storage())) return false;

        // No world block hazards
        if ((firstEffects.writesBlocks() && (secondEffects.readsBlocks() || secondEffects.writesBlocks()))
                || (secondEffects.writesBlocks() && firstEffects.readsBlocks())) {
            return false;
        }

        // Entity cross-entity hazards:
        // If either body touches non-@s entities, moving B(e1) before A(e2) could alias across entities!
        EntityEffect e1 = firstEffects.entities();
        EntityEffect e2 = secondEffects.entities();
        if (e1.touchesNonSelfEntities() || e2.touchesNonSelfEntities()) {
            return false;
        }

        // If fused loop uses atEntity=true and first mutates @s position/rotation while second reads POS/ROT context,
        // fusing would give second the stale pre-first `at` coordinates instead of post-first coordinates!
        if (first.atEntity() || second.atEntity()) {
            boolean firstWritesPos = (e1.writeFieldMask() & EntityFieldId.ALL_POS_MASK) != 0;
            boolean firstWritesRot = (e1.writeFieldMask() & EntityFieldId.ALL_ROT_MASK) != 0;
            if (firstWritesPos && (secondEffects.ctxReadMask() & CtxDelta.CTX_POS) != 0) return false;
            if (firstWritesRot && (secondEffects.ctxReadMask() & CtxDelta.CTX_ROT) != 0) return false;
        }

        return true;
    }
}
