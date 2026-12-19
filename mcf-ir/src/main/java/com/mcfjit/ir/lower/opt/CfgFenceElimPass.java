package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * Layer-2 Post-Dominator Redundant Synchronization Fence Elimination ({@code CfgFenceElimPass}).
 * <p>
 * Eliminates any {@code ENTITY_SYNC} / {@code ENTITY_LOCAL_SYNC} fence in block {@code B} that is
 * post-dominated (either later in {@code B} OR in a strict post-dominator block {@code P} via
 * {@link DominatorTree#computePostDominators(CfgGraph)}) by another sync fence on the exact same
 * entity target, provided ZERO instructions on ANY path between the two fences block the fence
 * according to {@link EffectSummary#blocksFence(EntityEffect)} (no observers, no dirty-field reads,
 * no calls/returns, and no executor/local rebinding).
 */
public final class CfgFenceElimPass {

    private CfgFenceElimPass() {}

    public record FenceElimResult(LoweredFunction function, int eliminatedFences) {}

    public static FenceElimResult run(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            CfgGraph cfg,
            DominatorTree postDom
    ) {
        int n = fn.blocks().size();
        if (n == 0) return new FenceElimResult(fn, 0);

        boolean anyFence = false;
        for (int b : cfg.rpoOrder()) {
            for (LoweredInst inst : fn.blocks().get(b).instructions()) {
                if (extractSyncTarget(inst) != null) {
                    anyFence = true;
                    break;
                }
            }
            if (anyFence) break;
        }
        if (!anyFence) return new FenceElimResult(fn, 0);

        EffectSummary[][] instEffs = new EffectSummary[n][];
        for (int b = 0; b < n; b++) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            instEffs[b] = new EffectSummary[insts.size()];
            for (int j = 0; j < insts.size(); j++) {
                instEffs[b][j] = CfgInstEffects.analyzeInst(insts.get(j), fn, pack, ea);
            }
        }

        int eliminated = 0;
        List<BasicBlock> rebuiltBlocks = new ArrayList<>(n);

        for (int b = 0; b < n; b++) {
            BasicBlock bb = fn.blocks().get(b);
            if (!cfg.isReachable(b)) {
                rebuiltBlocks.add(bb);
                continue;
            }
            List<LoweredInst> insts = bb.instructions();
            boolean[] drop = new boolean[insts.size()];
            long pendingFieldMask = 0L;
            Object pendingTarget = null;
            boolean blockHasMultiPreds = cfg.normalPredecessors(b).length > 0;

            for (int i = 0; i < insts.size(); i++) {
                LoweredInst inst = insts.get(i);
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.EntityField ef) {
                    Object key = entityKeyOfRef(ef.entity());
                    if (!Objects.equals(key, pendingTarget)) {
                        pendingTarget = key;
                        pendingFieldMask = 0L;
                    }
                    pendingFieldMask |= ef.field().bitMask();
                    continue;
                }
                Object syncTarget = extractSyncTarget(inst);
                if (syncTarget != null) {
                    long dirtyMask = Objects.equals(syncTarget, pendingTarget)
                            ? pendingFieldMask
                            : (blockHasMultiPreds ? -1L : 0L);
                    if (dirtyMask == 0L && !Objects.equals(syncTarget, pendingTarget)) {
                        dirtyMask = -1L; // Conservative when preceding write wasn't directly observed in this block
                    }
                    EntityEffect dirty = EntityEffect.writeFields(-1L, dirtyMask, !EntityRef.SELF.equals(syncTarget));
                    if (isRedundantFence(b, i, syncTarget, dirty, fn, cfg, postDom, instEffs)) {
                        drop[i] = true;
                        eliminated++;
                    } else {
                        pendingTarget = null;
                        pendingFieldMask = 0L;
                    }
                }
            }

            boolean anyDropped = false;
            for (boolean d : drop) if (d) { anyDropped = true; break; }
            if (!anyDropped) {
                rebuiltBlocks.add(bb);
            } else {
                List<LoweredInst> kept = new ArrayList<>(insts.size());
                for (int i = 0; i < insts.size(); i++) {
                    if (!drop[i]) kept.add(insts.get(i));
                }
                rebuiltBlocks.add(new BasicBlock(b, kept));
            }
        }

        if (eliminated == 0) return new FenceElimResult(fn, 0);

        LoweredFunction outFn = new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), fn.localTypes(),
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                rebuiltBlocks, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
        return new FenceElimResult(outFn, eliminated);
    }

    private static boolean isRedundantFence(
            int blockId,
            int syncIdx,
            Object syncTarget,
            EntityEffect initialDirty,
            LoweredFunction fn,
            CfgGraph cfg,
            DominatorTree postDom,
            EffectSummary[][] instEffs
    ) {
        List<LoweredInst> insts = fn.blocks().get(blockId).instructions();
        EntityEffect[] dirtyRef = new EntityEffect[]{initialDirty};

        // 1. Check remainder of the same block first (intra-block fast path)
        for (int j = syncIdx + 1; j < insts.size(); j++) {
            LoweredInst next = insts.get(j);
            Object nextSync = extractSyncTarget(next);
            if (nextSync != null) {
                if (Objects.equals(nextSync, syncTarget)) return true;
                continue;
            }
            if (instBlocksFenceOrRebindsTarget(next, instEffs[blockId][j], syncTarget, dirtyRef)) {
                return false;
            }
        }

        // 2. Cross-block post-dominator check: find closest strict post-dominator P containing a matching sync
        int pd = postDom.idom(blockId);
        int targetPostDom = -1;
        int targetSyncIdx = -1;
        while (pd != -1) {
            List<LoweredInst> pdInsts = fn.blocks().get(pd).instructions();
            for (int k = 0; k < pdInsts.size(); k++) {
                Object pdSync = extractSyncTarget(pdInsts.get(k));
                if (Objects.equals(pdSync, syncTarget)) {
                    targetPostDom = pd;
                    targetSyncIdx = k;
                    break;
                }
            }
            if (targetPostDom >= 0) break;
            pd = postDom.idom(pd);
        }
        if (targetPostDom < 0) return false;

        // 3. Verify EVERY block/instruction on ANY path from blockId's successors up to (targetPostDom, targetSyncIdx)
        //    is free of fence blockers and target rebindings!
        Deque<Integer> worklist = new ArrayDeque<>();
        Set<Integer> visited = new HashSet<>();
        for (int succ : cfg.normalSuccessors(blockId)) {
            if (visited.add(succ)) worklist.addLast(succ);
        }
        if (worklist.isEmpty()) return false;

        // Accumulate conservative dirty mask across all intermediate blocks first so blocksFence checks worst-case dirty fields
        Set<Integer> regionBlocks = new HashSet<>();
        Deque<Integer> scan = new ArrayDeque<>(worklist);
        while (!scan.isEmpty()) {
            int m = scan.removeFirst();
            if (m == targetPostDom) continue;
            if (!regionBlocks.add(m)) continue;
            // If any path escapes to exitBlockId or loops back to blockId without reaching targetPostDom -> reject!
            int[] succs = cfg.normalSuccessors(m);
            if (succs.length == 0) return false;
            for (int s : succs) {
                if (s == blockId) return false;
                if (s != targetPostDom && !regionBlocks.contains(s)) {
                    scan.addLast(s);
                }
            }
        }

        // Pre-accumulate all dirty field writes on syncTarget across the intermediate region (order-independent soundness!)
        for (int m : regionBlocks) {
            for (LoweredInst inst : fn.blocks().get(m).instructions()) {
                if (inst instanceof LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.EntityField ef
                        && Objects.equals(entityKeyOfRef(ef.entity()), syncTarget)) {
                    dirtyRef[0] = dirtyRef[0].merge(EntityEffect.writeFields(
                            -1L, ef.field().bitMask(), !EntityRef.SELF.equals(syncTarget)));
                }
            }
        }
        List<LoweredInst> pdInsts = fn.blocks().get(targetPostDom).instructions();
        for (int k = 0; k < targetSyncIdx; k++) {
            LoweredInst inst = pdInsts.get(k);
            if (inst instanceof LoweredInst.WriteStateInst ws
                    && ws.target() instanceof StateLoc.EntityField ef
                    && Objects.equals(entityKeyOfRef(ef.entity()), syncTarget)) {
                dirtyRef[0] = dirtyRef[0].merge(EntityEffect.writeFields(
                        -1L, ef.field().bitMask(), !EntityRef.SELF.equals(syncTarget)));
            }
        }

        // Verify all instructions in intermediate blocks and prefix of targetPostDom
        for (int m : regionBlocks) {
            List<LoweredInst> mInsts = fn.blocks().get(m).instructions();
            for (int j = 0; j < mInsts.size(); j++) {
                LoweredInst inst = mInsts.get(j);
                Object ms = extractSyncTarget(inst);
                if (Objects.equals(ms, syncTarget)) continue;
                if (instBlocksFenceOrRebindsTarget(inst, instEffs[m][j], syncTarget, dirtyRef)) {
                    return false;
                }
            }
        }
        for (int k = 0; k < targetSyncIdx; k++) {
            LoweredInst inst = pdInsts.get(k);
            if (instBlocksFenceOrRebindsTarget(inst, instEffs[targetPostDom][k], syncTarget, dirtyRef)) {
                return false;
            }
        }
        return true;
    }

    private static boolean instBlocksFenceOrRebindsTarget(
            LoweredInst inst,
            EffectSummary eff,
            Object syncTarget,
            EntityEffect[] dirtyRef
    ) {
        return switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (ws.target() instanceof StateLoc.EntityField ef) {
                    EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(ws.value(), null);
                    if (valEff.blocksFence(dirtyRef[0])) yield true;
                    if (Objects.equals(entityKeyOfRef(ef.entity()), syncTarget)) {
                        dirtyRef[0] = dirtyRef[0].merge(EntityEffect.writeFields(
                                -1L, ef.field().bitMask(), !EntityRef.SELF.equals(syncTarget)));
                    }
                    yield false;
                }
                if (ws.target().equals(StateLoc.CTX_EXECUTOR) && EntityRef.SELF.equals(syncTarget)) {
                    // Rebinding EXECUTOR changes @s unless it's a pure no-op copy; conservative across CFG!
                    if (ws.value() instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR)) yield false;
                    yield true;
                }
                if (ws.target() instanceof StateLoc.Local l && Integer.valueOf(l.id()).equals(syncTarget)) {
                    yield true; // Target entity local overwritten!
                }
                yield eff.blocksFence(dirtyRef[0]);
            }
            case LoweredInst.IntrinsicInst ii -> {
                if (ii.dstLocal() >= 0 && Integer.valueOf(ii.dstLocal()).equals(syncTarget)) yield true;
                yield eff.blocksFence(dirtyRef[0]);
            }
            case LoweredInst.CtxRestore cr -> (cr.mask() & StateLoc.CTX_EXECUTOR_MASK) != 0 && EntityRef.SELF.equals(syncTarget);
            case LoweredInst.CallInst ignored -> true;
            case LoweredInst.ReturnInst ignored -> true;
            case LoweredInst.ExitInst ignored -> true;
            case LoweredInst.StoreCommit ignored -> true;
            case LoweredInst.ForkLoopBegin ignored -> true;
            case LoweredInst.ForkLoopNext ignored -> true;
            case LoweredInst.BranchIfCalleeReturned ignored -> true;
            case LoweredInst.CondBranch cb -> EffectAnalyzer.analyzeExprStatic(cb.cond(), null).blocksFence(dirtyRef[0]);
            case LoweredInst.SwitchInst sw -> EffectAnalyzer.analyzeExprStatic(sw.scrutinee(), null).blocksFence(dirtyRef[0]);
            case LoweredInst.SlotLoad ignored -> false;
            case LoweredInst.SlotFlush ignored -> false;
            case LoweredInst.CtxSave ignored -> false;
            case LoweredInst.CtxMaterialize ignored -> false;
            case LoweredInst.QuotaCheck ignored -> false;
            case LoweredInst.SetLastResult ignored -> false;
            case LoweredInst.Jump ignored -> false;
            case LoweredInst.LoopMarkIter ignored -> false;
        };
    }

    private static Object extractSyncTarget(LoweredInst inst) {
        if (!(inst instanceof LoweredInst.IntrinsicInst ii) || !ii.desc().isFence() || ii.args().isEmpty()) {
            return null;
        }
        if (ii.desc().equals(OpRegistry.ENTITY_SYNC)
                && ii.args().get(0) instanceof Expr.Const c && c.value() instanceof EntityRef ref) {
            return entityKeyOfRef(ref);
        }
        if (ii.desc().equals(OpRegistry.ENTITY_LOCAL_SYNC)
                && ii.args().get(0) instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l) {
            return Integer.valueOf(l.id());
        }
        return null;
    }

    private static Object entityKeyOfRef(EntityRef ref) {
        return switch (ref) {
            case EntityRef.Self ignored -> EntityRef.SELF;
            case EntityRef.EntityLocal el -> Integer.valueOf(el.localIndex());
            case EntityRef.MacroEntity me -> "MACRO:" + me.paramName();
            case EntityRef.SingleSelector ignored -> null;
        };
    }
}
