package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Layer-2 Fixed-Point Backward Dead Store Elimination ({@code CfgDsePass}) built on the closed
 * {@link EffectSummary} lattice.
 * <p>
 * Iterates backward liveness &amp; must-overwrite dataflow fixed points over the full CFG:
 * <ul>
 *   <li>Dead {@link StateLoc.Local} writes and dead pure {@link LoweredInst.IntrinsicInst}s</li>
 *   <li>Dead fine-grained 8-bit 5D {@link StateLoc.Ctx} writes, dead {@link LoweredInst.CtxRestore}s,
 *       and orphaned {@link LoweredInst.CtxSave}s</li>
 *   <li>Must-overwritten dead dummy {@link StateLoc.Score} writes (respecting {@link EffectSummary#conflictsWith},
 *       {@link LoweredInst.SlotFlush}, {@link LoweredInst.CallInst}, {@link LoweredInst.StoreCommit}, and {@code captureResult})</li>
 *   <li>Must-overwritten dead non-partial {@link StateLoc.EntityField} writes before sync (respecting composite
 *       {@link EntityFieldId#bitMask()} and {@link EffectSummary#blocksFence})</li>
 * </ul>
 * Strictly preserves {@code observableIo} (chat/title/sound/particle), {@code writesBossbar}, {@code usesRng},
 * {@code writesBlocks}, {@code writesWorldGlobals}, and partial-merge entity writes.
 */
public final class CfgDsePass {

    private static final EntityEffect ALL_ENTITY_DIRTY = EntityEffect.writeFields(-1L, -1L, true);

    private CfgDsePass() {}

    public record DseResult(LoweredFunction function, int eliminatedInsts) {}

    public static DseResult run(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            ContextLivenessAnalysis ctxLiveness
    ) {
        LoweredFunction current = fn;
        int totalEliminated = 0;

        for (int iter = 0; iter < 4; iter++) {
            CfgGraph cfg = CfgGraph.build(current);
            int[] elimThisRound = new int[1];
            LoweredFunction next = runSingleIteration(current, pack, ea, ctxLiveness, cfg, elimThisRound);
            totalEliminated += elimThisRound[0];
            current = next;
            if (elimThisRound[0] == 0) break;
        }
        return new DseResult(current, totalEliminated);
    }

    private static LoweredFunction runSingleIteration(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            ContextLivenessAnalysis ctxLiveness,
            CfgGraph cfg,
            int[] elimCounter
    ) {
        int n = fn.blocks().size();
        if (n == 0) return fn;

        // 1. Fixed-point backward liveness for JVM locals & fine-grained 8-bit Ctx slots across full CFG
        @SuppressWarnings("unchecked")
        Set<Integer>[] liveLocalsIn = new Set[n];
        @SuppressWarnings("unchecked")
        Set<Integer>[] liveLocalsOut = new Set[n];
        int[] liveCtxIn = new int[n];
        int[] liveCtxOut = new int[n];

        for (int i = 0; i < n; i++) {
            liveLocalsIn[i] = new HashSet<>();
            liveLocalsOut[i] = new HashSet<>();
        }

        boolean changed = true;
        int guard = 0;
        int[] rpo = cfg.rpoOrder();
        while (changed && guard++ < Math.max(64, n * 4)) {
            changed = false;
            for (int r = rpo.length - 1; r >= 0; r--) {
                int b = rpo[r];
                Set<Integer> outLoc = new HashSet<>();
                int outCtx = 0;
                for (int succ : cfg.normalSuccessors(b)) {
                    outLoc.addAll(liveLocalsIn[succ]);
                    outCtx |= liveCtxIn[succ];
                }
                liveLocalsOut[b] = outLoc;
                liveCtxOut[b] = outCtx;

                Set<Integer> curLoc = new HashSet<>(outLoc);
                int curCtx = outCtx;
                List<LoweredInst> insts = fn.blocks().get(b).instructions();
                for (int j = insts.size() - 1; j >= 0; j--) {
                    LoweredInst inst = insts.get(j);
                    // Kill defined locals/ctx
                    if (inst instanceof LoweredInst.WriteStateInst ws) {
                        if (ws.target() instanceof StateLoc.Local l) curLoc.remove(l.id());
                        else if (ws.target() instanceof StateLoc.Ctx c) curCtx &= ~ContextLivenessAnalysis.slotBit(c.slot());
                    } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0) {
                        curLoc.remove(ii.dstLocal());
                    } else if (inst instanceof LoweredInst.CtxRestore cr) {
                        curCtx &= ~ContextLivenessAnalysis.coarseToFineMask(cr.mask());
                    } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                        curLoc.remove(flb.elemLocal());
                    } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                        curLoc.remove(fln.elemLocal());
                    }
                    // Gen used locals/ctx
                    CfgInstEffects.collectUsedLocals(inst, curLoc);
                    curCtx |= CfgInstEffects.fineCtxReads(inst, pack, ctxLiveness);
                }

                if (curCtx != liveCtxIn[b] || !curLoc.equals(liveLocalsIn[b])) {
                    liveCtxIn[b] = curCtx;
                    liveLocalsIn[b] = curLoc;
                    changed = true;
                }
            }
        }
        if (changed) return fn; // Unconverged liveness fixed point -> fail closed!

        // 2. Fixed-point backward MUST-OVERWRITE analysis for dummy Score slots across CFG
        @SuppressWarnings("unchecked")
        Set<ScoreSlot>[] mustOverwriteScoreIn = new Set[n];
        @SuppressWarnings("unchecked")
        Set<ScoreSlot>[] mustOverwriteScoreOut = new Set[n];
        boolean[] initializedScoreIn = new boolean[n];
        for (int i = 0; i < n; i++) {
            mustOverwriteScoreIn[i] = new HashSet<>();
            mustOverwriteScoreOut[i] = new HashSet<>();
        }

        EffectSummary[][] instEffs = new EffectSummary[n][];
        for (int b = 0; b < n; b++) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            instEffs[b] = new EffectSummary[insts.size()];
            for (int j = 0; j < insts.size(); j++) {
                instEffs[b][j] = CfgInstEffects.analyzeInst(insts.get(j), fn, pack, ea);
            }
        }

        changed = true;
        guard = 0;
        while (changed && guard++ < Math.max(32, n * 2)) {
            changed = false;
            for (int r = rpo.length - 1; r >= 0; r--) {
                int b = rpo[r];
                int[] succs = cfg.normalSuccessors(b);
                Set<ScoreSlot> outScores;
                if (succs.length == 0) {
                    outScores = new HashSet<>();
                } else {
                    outScores = null;
                    for (int s : succs) {
                        if (!initializedScoreIn[s]) continue;
                        if (outScores == null) outScores = new HashSet<>(mustOverwriteScoreIn[s]);
                        else outScores.retainAll(mustOverwriteScoreIn[s]);
                    }
                    if (outScores == null) outScores = new HashSet<>();
                }
                mustOverwriteScoreOut[b] = outScores;

                Set<ScoreSlot> cur = new HashSet<>(outScores);
                List<LoweredInst> insts = fn.blocks().get(b).instructions();
                for (int j = insts.size() - 1; j >= 0; j--) {
                    transferMustOverwriteScores(insts.get(j), instEffs[b][j], pack, cur);
                }

                if (!initializedScoreIn[b] || !cur.equals(mustOverwriteScoreIn[b])) {
                    initializedScoreIn[b] = true;
                    mustOverwriteScoreIn[b] = cur;
                    changed = true;
                }
            }
        }
        if (changed) return fn; // Unconverged must-overwrite fixed point -> fail closed!

        // 3. Sweep each reachable block backwards eliminating dead instructions!
        List<List<LoweredInst>> rebuiltBlocks = new ArrayList<>(n);
        for (int b = 0; b < n; b++) {
            List<LoweredInst> orig = fn.blocks().get(b).instructions();
            if (!cfg.isReachable(b)) {
                rebuiltBlocks.add(new ArrayList<>(orig));
                continue;
            }
            Set<Integer> liveLoc = new HashSet<>(liveLocalsOut[b]);
            int liveCtx = liveCtxOut[b];
            Set<ScoreSlot> mustOverScores = new HashSet<>(mustOverwriteScoreOut[b]);
            // Track intra-block overwritten EntityFields (map from EntityRef -> written full-overwrite field bitmask)
            Map<EntityRef, Long> overwrittenEntityMasks = new HashMap<>();

            boolean[] drop = new boolean[orig.size()];
            for (int j = orig.size() - 1; j >= 0; j--) {
                LoweredInst inst = orig.get(j);
                EffectSummary eff = instEffs[b][j];

                if (inst instanceof LoweredInst.WriteStateInst ws) {
                    EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(ws.value(), pack);
                    boolean pureVal = valEff.isSideEffectFree() && !OpRegistry.containsImpureRng(ws.value());

                    if (ws.target() instanceof StateLoc.Local l) {
                        if (!liveLoc.contains(l.id()) && pureVal) {
                            drop[j] = true;
                            elimCounter[0]++;
                            continue;
                        }
                        liveLoc.remove(l.id());
                        removeTrackedEntityLocal(overwrittenEntityMasks, l.id());
                        if (eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else if (ws.target() instanceof StateLoc.Ctx c) {
                        int bit = ContextLivenessAnalysis.slotBit(c.slot());
                        if ((liveCtx & bit) == 0 && pureVal) {
                            drop[j] = true;
                            elimCounter[0]++;
                            continue;
                        }
                        liveCtx &= ~bit;
                        if (c.equals(StateLoc.CTX_EXECUTOR) || eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else if (ws.target() instanceof StateLoc.Score sc) {
                        boolean dummyNamed = sc.slot().isPromotableNamedDummy(pack);
                        if (!ws.captureResult() && dummyNamed && pureVal && mustOverScores.contains(sc.slot())) {
                            drop[j] = true;
                            elimCounter[0]++;
                            continue;
                        }
                        if (eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else if (ws.target() instanceof StateLoc.EntityField ef) {
                        boolean trackable = isTrackableEntityRef(ef.entity());
                        boolean fullOverwrite = !ef.field().isPartialMerge();
                        long fieldBits = ef.field().bitMask();
                        Long laterMask = trackable ? overwrittenEntityMasks.get(ef.entity()) : null;
                        if (trackable && !ws.captureResult() && fullOverwrite && pureVal
                                && laterMask != null && (laterMask & fieldBits) == fieldBits) {
                            drop[j] = true;
                            elimCounter[0]++;
                            continue;
                        }
                        // Backward transfer order: apply write GEN first, THEN apply value/target read KILL!
                        if (trackable && !ws.captureResult() && fullOverwrite) {
                            overwrittenEntityMasks.merge(ef.entity(), fieldBits, (a, c2) -> a | c2);
                        }
                        if (!trackable || !fullOverwrite
                                || valEff.blocksFence(ALL_ENTITY_DIRTY)
                                || eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else {
                        overwrittenEntityMasks.clear();
                    }
                } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    if (ii.dstLocal() >= 0 && ii.desc().isPure() && !ii.captureResult()
                            && !liveLoc.contains(ii.dstLocal()) && eff.isSideEffectFree()) {
                        drop[j] = true;
                        elimCounter[0]++;
                        continue;
                    }
                    if (ii.dstLocal() >= 0) {
                        liveLoc.remove(ii.dstLocal());
                        removeTrackedEntityLocal(overwrittenEntityMasks, ii.dstLocal());
                    }
                    if (ii.desc().isFence() || eff.blocksFence(ALL_ENTITY_DIRTY)) {
                        overwrittenEntityMasks.clear();
                    }
                } else if (inst instanceof LoweredInst.CtxRestore cr) {
                    int fine = ContextLivenessAnalysis.coarseToFineMask(cr.mask());
                    if ((liveCtx & fine) == 0) {
                        drop[j] = true;
                        elimCounter[0]++;
                        continue;
                    }
                    liveCtx &= ~fine;
                    if ((cr.mask() & StateLoc.CTX_EXECUTOR_MASK) != 0) {
                        overwrittenEntityMasks.clear();
                    }
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    liveLoc.remove(flb.elemLocal());
                    overwrittenEntityMasks.clear();
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    liveLoc.remove(fln.elemLocal());
                    overwrittenEntityMasks.clear();
                } else if (inst instanceof LoweredInst.CallInst || inst instanceof LoweredInst.ReturnInst
                        || inst instanceof LoweredInst.ExitInst || inst instanceof LoweredInst.StoreCommit
                        || inst instanceof LoweredInst.QuotaCheck || inst instanceof LoweredInst.BranchIfCalleeReturned) {
                    overwrittenEntityMasks.clear();
                } else if (eff.blocksFence(ALL_ENTITY_DIRTY)) {
                    overwrittenEntityMasks.clear();
                }

                // Kept instruction: update backward state
                CfgInstEffects.collectUsedLocals(inst, liveLoc);
                liveCtx |= CfgInstEffects.fineCtxReads(inst, pack, ctxLiveness);
                transferMustOverwriteScores(inst, eff, pack, mustOverScores);
            }

            List<LoweredInst> kept = new ArrayList<>(orig.size());
            for (int j = 0; j < orig.size(); j++) {
                if (!drop[j]) kept.add(orig.get(j));
            }
            rebuiltBlocks.add(kept);
        }

        // 4. Prune orphaned CtxSave instructions whose saveSlot is no longer referenced by any CtxRestore or StoreCommit!
        Set<Integer> usedCtxSaveSlots = new HashSet<>();
        for (List<LoweredInst> list : rebuiltBlocks) {
            for (LoweredInst inst : list) {
                if (inst instanceof LoweredInst.CtxRestore cr) usedCtxSaveSlots.add(cr.saveSlot());
                else if (inst instanceof LoweredInst.StoreCommit sc && sc.boundCtxSaveSlot() >= 0) {
                    usedCtxSaveSlots.add(sc.boundCtxSaveSlot());
                }
            }
        }
        for (List<LoweredInst> list : rebuiltBlocks) {
            for (int j = list.size() - 1; j >= 0; j--) {
                if (list.get(j) instanceof LoweredInst.CtxSave cs && !usedCtxSaveSlots.contains(cs.saveSlot())) {
                    list.remove(j);
                    elimCounter[0]++;
                }
            }
        }

        if (elimCounter[0] == 0) return fn;

        List<BasicBlock> built = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            built.add(new BasicBlock(i, rebuiltBlocks.get(i)));
        }
        return new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), fn.localTypes(),
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                built, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
    }

    private static void transferMustOverwriteScores(
            LoweredInst inst,
            EffectSummary eff,
            IrPack pack,
            Set<ScoreSlot> mustOverwritten
    ) {
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (ws.target() instanceof StateLoc.Score sc) {
                    boolean dummyNamed = sc.slot().isPromotableNamedDummy(pack);
                    if (!ws.captureResult() && dummyNamed) {
                        mustOverwritten.add(sc.slot());
                    } else if (ws.captureResult()) {
                        mustOverwritten.remove(sc.slot());
                    }
                }
                EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(ws.value(), pack);
                removeConflictingScores(valEff, mustOverwritten);
                if (!(ws.target() instanceof StateLoc.Score sc && sc.slot().isPromotableNamedDummy(pack))) {
                    removeConflictingScores(ws.target().writeEffect(pack), mustOverwritten);
                }
            }
            case LoweredInst.SlotFlush sf -> mustOverwritten.remove(sf.slot());
            case LoweredInst.CallInst ignored -> mustOverwritten.clear();
            case LoweredInst.StoreCommit ignored -> mustOverwritten.clear();
            case LoweredInst.ReturnInst ignored -> mustOverwritten.clear();
            case LoweredInst.ExitInst ignored -> mustOverwritten.clear();
            case LoweredInst.QuotaCheck ignored -> mustOverwritten.clear();
            case LoweredInst.IntrinsicInst ii -> {
                if (eff.opaqueWorldBarrier() || eff.scores().readsAnyScore() || eff.scores().writesAnyScore()) {
                    removeConflictingScores(eff, mustOverwritten);
                }
            }
            case LoweredInst.CondBranch ignored -> removeConflictingScores(eff, mustOverwritten);
            case LoweredInst.SwitchInst ignored -> removeConflictingScores(eff, mustOverwritten);
            case LoweredInst.ForkLoopBegin ignored -> removeConflictingScores(eff, mustOverwritten);
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.ForkLoopNext ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
        }
    }

    private static boolean isTrackableEntityRef(EntityRef ref) {
        return ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal;
    }

    private static void removeTrackedEntityLocal(Map<EntityRef, Long> overwrittenEntityMasks, int localId) {
        if (!overwrittenEntityMasks.isEmpty()) {
            overwrittenEntityMasks.keySet().removeIf(
                    ref -> ref instanceof EntityRef.EntityLocal el && el.localIndex() == localId);
        }
    }

    private static void removeConflictingScores(EffectSummary eff, Set<ScoreSlot> mustOverwritten) {
        if (mustOverwritten.isEmpty()) return;
        if (eff.opaqueWorldBarrier() || eff.scores().dummyReadAll() || eff.scores().dummyWriteAll()
                || eff.scores().criterionReadAll() || eff.scores().criterionWriteAll()) {
            mustOverwritten.clear();
            return;
        }
        ScoreEffect se = eff.scores();
        if (se == ScoreEffect.NONE) return;
        mustOverwritten.removeIf(slot -> {
            if (!se.criterionReads().isEmpty() && se.criterionReads().contains(slot.objective())) {
                return true;
            }
            ScoreEffect.DummyKey k = ScoreEffect.DummyKey.fromSlot(slot);
            for (ScoreEffect.DummyKey r : se.dummyReads()) {
                if (r.aliases(k)) return true;
            }
            return false;
        });
    }
}
