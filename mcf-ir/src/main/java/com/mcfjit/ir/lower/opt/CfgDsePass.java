package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.ShadowSpillPolicy;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Layer-2 Worklist-Driven Fixed-Point Dead Store Elimination ({@code CfgDsePass}) built on the closed
 * {@link EffectSummary} lattice and compact per-block BitSet / 64-bit mask summaries.
 * <p>
 * Eliminates:
 * <ul>
 *   <li>Dead {@link StateLoc.Local} writes and dead pure {@link LoweredInst.IntrinsicInst}s</li>
 *   <li>Dead fine-grained 8-bit 5D {@link StateLoc.Ctx} writes, dead {@link LoweredInst.CtxRestore}s,
 *       and dead/orphaned {@link LoweredInst.CtxSave}s (exact per-slot liveness, fully compatible with recycled slots!)</li>
 *   <li>Must-overwritten dead dummy {@link StateLoc.Score} writes (respecting {@link EffectSummary#conflictsWith},
 *       {@link LoweredInst.SlotFlush}, {@link LoweredInst.CallInst}, {@link LoweredInst.StoreCommit},
 *       {@link LoweredInst.QuotaCheck}, and {@code captureResult})</li>
 *   <li>Redundant clean {@link LoweredInst.SlotFlush}es proven unmodified on ALL paths (including loops/joins/bailouts)</li>
 *   <li>Dead {@link LoweredInst.SlotLoad}s proven unread before overwrite/exit AND clean prior to load</li>
 *   <li>Must-overwritten dead non-partial {@link StateLoc.EntityField} writes before sync (respecting composite
 *       {@link EntityFieldId#bitMask()} and {@link EffectSummary#blocksFence})</li>
 * </ul>
 * Strictly preserves {@code strictQuota} barriers, {@code observableIo}, {@code writesBossbar}, {@code usesRng},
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
        return run(fn, pack, ea, ctxLiveness, null);
    }

    public static DseResult run(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            ContextLivenessAnalysis ctxLiveness,
            CfgGraph initialCfg
    ) {
        LoweredFunction current = fn;
        int totalEliminated = 0;

        for (int iter = 0; iter < 4; iter++) {
            CfgGraph cfg = (iter == 0 && initialCfg != null) ? initialCfg : CfgGraph.build(current);
            int[] elimThisRound = new int[1];
            LoweredFunction next = runSingleIteration(current, pack, ea, ctxLiveness, cfg, elimThisRound);
            int idDrop = eliminateIdentityCtxRestores(next, elimThisRound);
            if (idDrop > 0) {
                next = applyDropIdentityCtxRestores(next, elimThisRound);
            }
            totalEliminated += elimThisRound[0];
            current = next;
            if (elimThisRound[0] == 0) break;
        }
        return new DseResult(current, totalEliminated);
    }

    private static int eliminateIdentityCtxRestores(LoweredFunction fn, int[] unused) {
        // Quick presence check: any WriteState(Ctx, Load(Local))?
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.Ctx
                        && ws.value() instanceof Expr.Load ld
                        && ld.loc() instanceof StateLoc.Local) {
                    return 1;
                }
            }
        }
        return 0;
    }

    /**
     * Eliminates dead identity Ctx save/restore cycles ({@code s = Load(Ctx(S)); ...; Ctx(S) = Load(s)})
     * where {@code s} has a single definition in the function ({@code WriteState(Local(s), Load(Ctx(S)))})
     * and ZERO instructions on ANY path from {@code (defBlock, defIdx)} to {@code (useBlock, useIdx)}
     * write {@code Ctx(S)}. Breaking the self-restore cycle lets the next DSE iteration drop the dead save!
     */
    private static LoweredFunction applyDropIdentityCtxRestores(LoweredFunction fn, int[] elimCounter) {
        int n = fn.blocks().size();
        // Record every local definition count + single Ctx-save definition site
        Map<Integer, int[]> singleCtxSaveDef = new HashMap<>(); // localId -> {blockId, instIdx, ctxSlotBit}
        Set<Integer> multiDefLocals = new HashSet<>();

        for (int b = 0; b < n; b++) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            for (int j = 0; j < insts.size(); j++) {
                LoweredInst inst = insts.get(j);
                int defId = -1;
                int savedCtxBit = 0;
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l) {
                    defId = l.id();
                    if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                        savedCtxBit = ContextLivenessAnalysis.slotBit(c.slot());
                    }
                } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0) {
                    defId = ii.dstLocal();
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    defId = flb.elemLocal();
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    defId = fln.elemLocal();
                } else if (inst instanceof LoweredInst.ReadLastResult rlr) {
                    if (rlr.dstSuccessLocal() >= 0) {
                        multiDefLocals.add(rlr.dstSuccessLocal());
                        singleCtxSaveDef.remove(rlr.dstSuccessLocal());
                    }
                    if (rlr.dstResultLocal() >= 0) {
                        multiDefLocals.add(rlr.dstResultLocal());
                        singleCtxSaveDef.remove(rlr.dstResultLocal());
                    }
                    continue;
                }
                if (defId >= 0) {
                    if (multiDefLocals.contains(defId)) continue;
                    if (singleCtxSaveDef.containsKey(defId) || savedCtxBit == 0) {
                        singleCtxSaveDef.remove(defId);
                        multiDefLocals.add(defId);
                    } else {
                        singleCtxSaveDef.put(defId, new int[]{b, j, savedCtxBit});
                    }
                }
            }
        }
        if (singleCtxSaveDef.isEmpty()) return fn;

        CfgGraph cfg = CfgGraph.build(fn);
        List<BasicBlock> rebuilt = new ArrayList<>(n);
        int dropped = 0;
        for (int b = 0; b < n; b++) {
            BasicBlock bb = fn.blocks().get(b);
            List<LoweredInst> insts = bb.instructions();
            boolean[] drop = null;
            for (int j = 0; j < insts.size(); j++) {
                if (insts.get(j) instanceof LoweredInst.WriteStateInst ws
                        && !ws.captureResult()
                        && ws.target() instanceof StateLoc.Ctx c
                        && ws.value() instanceof Expr.Load ld
                        && ld.loc() instanceof StateLoc.Local l) {
                    int[] def = singleCtxSaveDef.get(l.id());
                    int slotBit = ContextLivenessAnalysis.slotBit(c.slot());
                    if (def != null && def[2] == slotBit
                            && ctxUnmodifiedBetween(fn, cfg, def[0], def[1], b, j, slotBit)) {
                        if (drop == null) drop = new boolean[insts.size()];
                        drop[j] = true;
                        dropped++;
                    }
                }
            }
            if (drop == null) {
                rebuilt.add(bb);
            } else {
                List<LoweredInst> kept = new ArrayList<>(insts.size());
                for (int j = 0; j < insts.size(); j++) {
                    if (!drop[j]) kept.add(insts.get(j));
                }
                rebuilt.add(new BasicBlock(b, kept));
            }
        }
        if (dropped == 0) return fn;
        elimCounter[0] += dropped;
        return new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), fn.localTypes(),
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                rebuilt, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
    }

    private static boolean ctxUnmodifiedBetween(
            LoweredFunction fn, CfgGraph cfg, int defBlock, int defIdx, int useBlock, int useIdx, int slotBit
    ) {
        if (defBlock == useBlock) {
            if (defIdx >= useIdx) return false;
            List<LoweredInst> insts = fn.blocks().get(defBlock).instructions();
            for (int k = defIdx + 1; k < useIdx; k++) {
                if (instWritesCtxSlot(insts.get(k), slotBit)) return false;
            }
            return true;
        }
        // Check prefix of useBlock [0 .. useIdx - 1]
        List<LoweredInst> useInsts = fn.blocks().get(useBlock).instructions();
        for (int k = 0; k < useIdx; k++) {
            if (instWritesCtxSlot(useInsts.get(k), slotBit)) return false;
        }
        // Check suffix of defBlock [defIdx + 1 .. end]
        List<LoweredInst> defInsts = fn.blocks().get(defBlock).instructions();
        for (int k = defIdx + 1; k < defInsts.size(); k++) {
            if (instWritesCtxSlot(defInsts.get(k), slotBit)) return false;
        }
        // Backward DFS over predecessors from useBlock; every path must terminate at defBlock without hitting entry 0
        Deque<Integer> stack = new ArrayDeque<>();
        Set<Integer> visited = new HashSet<>();
        for (int p : cfg.allPredecessors(useBlock)) {
            if (p == defBlock) continue;
            if (visited.add(p)) stack.push(p);
        }
        while (!stack.isEmpty()) {
            int cur = stack.pop();
            if (cur == 0 && defBlock != 0) return false; // Path bypassed defBlock!
            if (cur == useBlock) return false; // Loop back-edge around useBlock without passing defBlock
            List<LoweredInst> curInsts = fn.blocks().get(cur).instructions();
            for (int k = 0; k < curInsts.size(); k++) {
                if (instWritesCtxSlot(curInsts.get(k), slotBit)) return false;
            }
            int[] preds = cfg.allPredecessors(cur);
            if (preds.length == 0) return false;
            for (int p : preds) {
                if (p == defBlock) continue;
                if (visited.add(p)) stack.push(p);
            }
        }
        return true;
    }

    private static boolean instWritesCtxSlot(LoweredInst inst, int slotBit) {
        if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Ctx c) {
            return ContextLivenessAnalysis.slotBit(c.slot()) == slotBit;
        }
        if (inst instanceof LoweredInst.CtxRestore cr) {
            return (ContextLivenessAnalysis.coarseToFineMask(cr.mask()) & slotBit) != 0;
        }
        return false;
    }

    private record BailoutSummary(int targetBlockId, long keepMask, long setMask) {}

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
        int[] rpo = cfg.rpoOrder();
        if (rpo.length == 0) return fn;

        int promCount = fn.promotedSlots().size();
        boolean hasPromoted = promCount > 0 && promCount <= 64;
        int saveSlotCount = Math.max(0, fn.ctxSaveSlotCount());

        // 0. Precompute per-instruction closed EffectSummaries, dense local bit map, and tracked dummy score table
        EffectSummary[][] instEffs = new EffectSummary[n][];
        Map<Integer, Integer> localToBit = new HashMap<>();
        for (Integer lid : fn.localTypes().keySet()) {
            localToBit.putIfAbsent(lid, localToBit.size());
        }
        Map<ScoreSlot, Integer> trackedScoreToId = new LinkedHashMap<>();
        Set<Integer> nonPropLoopExits = null;
        Set<Integer> tmpLocals = new HashSet<>(8);

        for (int b : rpo) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            int len = insts.size();
            EffectSummary[] effArr = new EffectSummary[len];
            instEffs[b] = effArr;
            for (int j = 0; j < len; j++) {
                LoweredInst inst = insts.get(j);
                effArr[j] = CfgInstEffects.analyzeInst(inst, fn, pack, ea);

                if (inst instanceof LoweredInst.WriteStateInst ws) {
                    if (ws.target() instanceof StateLoc.Local l) {
                        localToBit.putIfAbsent(l.id(), localToBit.size());
                    } else if (ws.target() instanceof StateLoc.Score sc
                            && !ws.captureResult()
                            && sc.slot().isPromotableNamedDummy(pack)) {
                        trackedScoreToId.putIfAbsent(sc.slot(), trackedScoreToId.size());
                    }
                } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0) {
                    localToBit.putIfAbsent(ii.dstLocal(), localToBit.size());
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    localToBit.putIfAbsent(flb.elemLocal(), localToBit.size());
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    localToBit.putIfAbsent(fln.elemLocal(), localToBit.size());
                } else if (inst instanceof LoweredInst.ReadLastResult rlr) {
                    if (rlr.dstSuccessLocal() >= 0) localToBit.putIfAbsent(rlr.dstSuccessLocal(), localToBit.size());
                    if (rlr.dstResultLocal() >= 0) localToBit.putIfAbsent(rlr.dstResultLocal(), localToBit.size());
                } else if (inst instanceof LoweredInst.ReturnInst ri && ri.nonPropLoopId() >= 0) {
                    if (nonPropLoopExits == null) nonPropLoopExits = new HashSet<>(2);
                    nonPropLoopExits.add(ri.nonPropLoopExitBlockId());
                }
                tmpLocals.clear();
                CfgInstEffects.collectUsedLocals(inst, tmpLocals);
                for (Integer lid : tmpLocals) {
                    localToBit.putIfAbsent(lid, localToBit.size());
                }
            }
        }
        int numLocals = localToBit.size();
        int scoreCount = trackedScoreToId.size();
        ScoreSlot[] trackedScores = new ScoreSlot[scoreCount];
        ScoreEffect.DummyKey[] trackedKeys = new ScoreEffect.DummyKey[scoreCount];
        for (var e : trackedScoreToId.entrySet()) {
            trackedScores[e.getValue()] = e.getKey();
            trackedKeys[e.getValue()] = ScoreEffect.DummyKey.fromSlot(e.getKey());
        }

        // 1. Forward may-be-dirty dataflow for promoted slots (exact 64-bit long bitmask, bailout-inclusive!)
        //    Shadow-spill barrier SlotFlush/SlotLoad are conditional on callbackSeq drain -> MUST NOT clear mayDirty!
        boolean[][] shadowSlotInsts = hasPromoted ? new boolean[n][] : null;
        long[][] shadowLoadFlushMasks = hasPromoted ? new long[n][] : null;
        if (hasPromoted) {
            for (int b : rpo) {
                List<LoweredInst> insts = fn.blocks().get(b).instructions();
                boolean[] marked = ShadowSpillPolicy.markShadowSpillSlotInsts(insts);
                shadowSlotInsts[b] = marked;
                if (marked != null) {
                    shadowLoadFlushMasks[b] = ShadowSpillPolicy.shadowSlotLoadWindowFlushMasks(insts);
                }
            }
        }
        long[][] dirtyBeforeInst = null;
        if (hasPromoted) {
            dirtyBeforeInst = computeMayDirtyBeforeInst(fn, cfg, rpo, instEffs, nonPropLoopExits, shadowSlotInsts);
            if (dirtyBeforeInst == null) return fn; // Unconverged -> fail closed
        }

        // 2. Build compact per-block backward summaries & run unified backward worklist:
        //    (JVM locals BitSet + 8-bit fine Ctx mask + 64-bit promoted liveness + CtxSave per-slot liveness)
        BitSet[] locUse = new BitSet[n];
        BitSet[] locKill = new BitSet[n];
        int[] ctxUse = new int[n];
        int[] ctxKill = new int[n];
        long[] promUse = hasPromoted ? new long[n] : null;
        long[] promKill = hasPromoted ? new long[n] : null;
        int[][] saveUse = saveSlotCount > 0 ? new int[n][] : null;
        int[][] saveKill = saveSlotCount > 0 ? new int[n][] : null;

        for (int b : rpo) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            BitSet lu = new BitSet(numLocals);
            BitSet lk = new BitSet(numLocals);
            int cu = 0, ck = 0;
            long pu = 0L, pk = 0L;
            int[] su = saveSlotCount > 0 ? new int[saveSlotCount] : null;
            int[] sk = saveSlotCount > 0 ? new int[saveSlotCount] : null;

            for (int j = insts.size() - 1; j >= 0; j--) {
                LoweredInst inst = insts.get(j);
                // Clean SlotFlush is a proven runtime no-op (will be dropped in step 4) -> must NOT keep promoted slot live!
                if (hasPromoted && inst instanceof LoweredInst.SlotFlush sf
                        && (dirtyBeforeInst[b][j] & (1L << sf.promotedIdx())) == 0L) {
                    continue;
                }

                // Backward KILL first, then GEN
                if (inst instanceof LoweredInst.WriteStateInst ws) {
                    if (ws.target() instanceof StateLoc.Local l) {
                        int bit = localToBit.get(l.id());
                        lk.set(bit);
                        lu.clear(bit);
                    } else if (ws.target() instanceof StateLoc.Ctx c) {
                        int bit = ContextLivenessAnalysis.slotBit(c.slot());
                        ck |= bit;
                        cu &= ~bit;
                    }
                    if (hasPromoted && ws.targetPromotedIdx() >= 0) {
                        long pbit = 1L << ws.targetPromotedIdx();
                        pk |= pbit;
                        pu &= ~pbit;
                    }
                } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    if (ii.dstLocal() >= 0) {
                        int bit = localToBit.get(ii.dstLocal());
                        lk.set(bit);
                        lu.clear(bit);
                    }
                    if (hasPromoted && "score.reset".equals(ii.desc().name())
                            && !ii.args().isEmpty()
                            && ii.args().get(0) instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                        int pIdx = fn.promotedIndexOf(ss);
                        if (pIdx >= 0) {
                            long pbit = 1L << pIdx;
                            pk |= pbit;
                            pu &= ~pbit;
                        }
                    }
                } else if (inst instanceof LoweredInst.CtxRestore cr) {
                    int fine = ContextLivenessAnalysis.coarseToFineMask(cr.mask());
                    ck |= fine;
                    cu &= ~fine;
                    if (su != null && cr.saveSlot() >= 0 && cr.saveSlot() < saveSlotCount) {
                        su[cr.saveSlot()] |= (cr.mask() & StateLoc.CTX_ALL_MASK);
                    }
                } else if (inst instanceof LoweredInst.CtxSave cs) {
                    if (sk != null && cs.saveSlot() >= 0 && cs.saveSlot() < saveSlotCount) {
                        int m = cs.mask() & StateLoc.CTX_ALL_MASK;
                        sk[cs.saveSlot()] |= m;
                        su[cs.saveSlot()] &= ~m;
                    }
                } else if (inst instanceof LoweredInst.StoreCommit sc) {
                    if (hasPromoted && sc.promotedIdx() >= 0) {
                        long pbit = 1L << sc.promotedIdx();
                        pk |= pbit;
                        pu &= ~pbit;
                    }
                    if (su != null && sc.boundCtxSaveSlot() >= 0 && sc.boundCtxSaveSlot() < saveSlotCount) {
                        su[sc.boundCtxSaveSlot()] |= StateLoc.CTX_ALL_MASK;
                    }
                } else if (inst instanceof LoweredInst.SlotLoad sl) {
                    if (hasPromoted) {
                        boolean isShadow = shadowSlotInsts[b] != null && shadowSlotInsts[b][j];
                        if (!isShadow) {
                            long pbit = 1L << sl.promotedIdx();
                            pk |= pbit;
                            pu &= ~pbit;
                        }
                    }
                } else if (inst instanceof LoweredInst.SlotFlush sf) {
                    if (hasPromoted) {
                        pu |= (1L << sf.promotedIdx());
                    }
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    int bit = localToBit.get(flb.elemLocal());
                    lk.set(bit);
                    lu.clear(bit);
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    int bit = localToBit.get(fln.elemLocal());
                    lk.set(bit);
                    lu.clear(bit);
                } else if (inst instanceof LoweredInst.ReadLastResult rlr) {
                    if (rlr.dstSuccessLocal() >= 0) {
                        int bit = localToBit.get(rlr.dstSuccessLocal());
                        lk.set(bit);
                        lu.clear(bit);
                    }
                    if (rlr.dstResultLocal() >= 0) {
                        int bit = localToBit.get(rlr.dstResultLocal());
                        lk.set(bit);
                        lu.clear(bit);
                    }
                }

                // GEN uses
                tmpLocals.clear();
                CfgInstEffects.collectUsedLocals(inst, tmpLocals);
                for (Integer lid : tmpLocals) {
                    lu.set(localToBit.get(lid));
                }
                cu |= CfgInstEffects.fineCtxReads(inst, pack, ctxLiveness);
                if (hasPromoted) {
                    pu |= collectInstPromotedReads(inst, fn);
                }
            }

            locUse[b] = lu;
            locKill[b] = lk;
            ctxUse[b] = cu;
            ctxKill[b] = ck;
            if (hasPromoted) {
                promUse[b] = pu;
                promKill[b] = pk;
            }
            if (saveSlotCount > 0) {
                saveUse[b] = su;
                saveKill[b] = sk;
            }
        }

        BitSet[] liveLocIn = new BitSet[n];
        int[] liveCtxIn = new int[n];
        long[] livePromIn = hasPromoted ? new long[n] : null;
        int[][] liveSaveIn = saveSlotCount > 0 ? new int[n][] : null;
        for (int b : rpo) {
            liveLocIn[b] = new BitSet(numLocals);
            if (saveSlotCount > 0) liveSaveIn[b] = new int[saveSlotCount];
        }

        Deque<Integer> worklist = new ArrayDeque<>(rpo.length);
        boolean[] inQueue = new boolean[n];
        for (int r = rpo.length - 1; r >= 0; r--) {
            int b = rpo[r];
            worklist.addLast(b);
            inQueue[b] = true;
        }

        BitSet scratchLoc = new BitSet(numLocals);
        int[] scratchSave = saveSlotCount > 0 ? new int[saveSlotCount] : null;
        int maxPops = Math.max(512, n * 32);
        int pops = 0;
        while (!worklist.isEmpty()) {
            if (pops++ >= maxPops) return fn; // Unconverged -> fail closed!
            int b = worklist.removeFirst();
            inQueue[b] = false;

            scratchLoc.clear();
            int outCtx = 0;
            long outProm = 0L;
            if (saveSlotCount > 0) java.util.Arrays.fill(scratchSave, 0);

            for (int succ : cfg.normalSuccessors(b)) {
                if (!cfg.isReachable(succ)) continue;
                scratchLoc.or(liveLocIn[succ]);
                outCtx |= liveCtxIn[succ];
                if (hasPromoted) outProm |= livePromIn[succ];
                if (saveSlotCount > 0) {
                    int[] sIn = liveSaveIn[succ];
                    for (int k = 0; k < saveSlotCount; k++) scratchSave[k] |= sIn[k];
                }
            }

            scratchLoc.andNot(locKill[b]);
            scratchLoc.or(locUse[b]);
            int newCtxIn = (outCtx & ~ctxKill[b]) | ctxUse[b];
            long newPromIn = hasPromoted ? ((outProm & ~promKill[b]) | promUse[b]) : 0L;

            boolean blockChanged = false;
            if (newCtxIn != liveCtxIn[b]) {
                liveCtxIn[b] = newCtxIn;
                blockChanged = true;
            }
            if (hasPromoted && newPromIn != livePromIn[b]) {
                livePromIn[b] = newPromIn;
                blockChanged = true;
            }
            if (!scratchLoc.equals(liveLocIn[b])) {
                liveLocIn[b].clear();
                liveLocIn[b].or(scratchLoc);
                blockChanged = true;
            }
            if (saveSlotCount > 0) {
                int[] curSIn = liveSaveIn[b];
                int[] su = saveUse[b];
                int[] sk = saveKill[b];
                for (int k = 0; k < saveSlotCount; k++) {
                    int ns = (scratchSave[k] & ~sk[k]) | su[k];
                    if (ns != curSIn[k]) {
                        curSIn[k] = ns;
                        blockChanged = true;
                    }
                }
            }

            if (blockChanged) {
                for (int pred : cfg.normalPredecessors(b)) {
                    if (cfg.isReachable(pred) && !inQueue[pred]) {
                        inQueue[pred] = true;
                        worklist.addLast(pred);
                    }
                }
            }
        }

        // 3. Worklist backward MUST-OVERWRITE analysis for dummy Score slots (BitSet summary, skipped if scoreCount == 0!)
        BitSet[] mustOverScoreIn = null;
        if (scoreCount > 0) {
            BitSet[] scoreGen = new BitSet[n];
            BitSet[] scoreKill = new BitSet[n];
            for (int b : rpo) {
                BitSet sg = new BitSet(scoreCount);
                BitSet sk = new BitSet(scoreCount);
                List<LoweredInst> insts = fn.blocks().get(b).instructions();
                EffectSummary[] effArr = instEffs[b];
                for (int j = insts.size() - 1; j >= 0; j--) {
                    summarizeMustOverwriteScores(insts.get(j), effArr[j], pack,
                            trackedScoreToId, trackedScores, trackedKeys, sk, sg);
                }
                scoreGen[b] = sg;
                scoreKill[b] = sk;
            }

            mustOverScoreIn = new BitSet[n];
            boolean[] initScore = new boolean[n];
            for (int r = rpo.length - 1; r >= 0; r--) {
                int b = rpo[r];
                mustOverScoreIn[b] = new BitSet(scoreCount);
                worklist.addLast(b);
                inQueue[b] = true;
            }

            BitSet scratchScore = new BitSet(scoreCount);
            int maxScorePops = Math.max(512, n * 16);
            int scorePops = 0;
            while (!worklist.isEmpty()) {
                if (scorePops++ >= maxScorePops) return fn; // Unconverged -> fail closed!
                int b = worklist.removeFirst();
                inQueue[b] = false;

                int[] succs = cfg.normalSuccessors(b);
                scratchScore.clear();
                boolean hasInitSucc = false;
                for (int s : succs) {
                    if (!cfg.isReachable(s) || !initScore[s]) continue;
                    if (!hasInitSucc) {
                        scratchScore.or(mustOverScoreIn[s]);
                        hasInitSucc = true;
                    } else {
                        scratchScore.and(mustOverScoreIn[s]);
                    }
                }

                scratchScore.andNot(scoreKill[b]);
                scratchScore.or(scoreGen[b]);

                if (!initScore[b] || !scratchScore.equals(mustOverScoreIn[b])) {
                    initScore[b] = true;
                    mustOverScoreIn[b].clear();
                    mustOverScoreIn[b].or(scratchScore);
                    for (int pred : cfg.normalPredecessors(b)) {
                        if (cfg.isReachable(pred) && !inQueue[pred]) {
                            inQueue[pred] = true;
                            worklist.addLast(pred);
                        }
                    }
                }
            }
        }

        // 4. Single backward sweep + single compaction pass per modified block (ZERO ArrayList.remove shifts!)
        List<BasicBlock> rebuiltBlocks = new ArrayList<>(n);
        BitSet liveLoc = new BitSet(numLocals);
        BitSet mustOverScores = scoreCount > 0 ? new BitSet(scoreCount) : null;
        int[] liveSave = saveSlotCount > 0 ? new int[saveSlotCount] : null;
        Map<EntityRef, Long> overwrittenEntityMasks = new HashMap<>();

        for (int b = 0; b < n; b++) {
            BasicBlock origBlock = fn.blocks().get(b);
            if (!cfg.isReachable(b)) {
                rebuiltBlocks.add(origBlock);
                continue;
            }

            List<LoweredInst> orig = origBlock.instructions();
            int len = orig.size();
            EffectSummary[] effArr = instEffs[b];

            // Compute block-out states directly from converged successor in-states
            liveLoc.clear();
            int liveCtx = 0;
            long liveProm = 0L;
            if (saveSlotCount > 0) java.util.Arrays.fill(liveSave, 0);
            if (scoreCount > 0) mustOverScores.clear();

            int[] succs = cfg.normalSuccessors(b);
            boolean hasScoreSucc = false;
            for (int succ : succs) {
                if (!cfg.isReachable(succ)) continue;
                liveLoc.or(liveLocIn[succ]);
                liveCtx |= liveCtxIn[succ];
                if (hasPromoted) liveProm |= livePromIn[succ];
                if (saveSlotCount > 0) {
                    int[] sIn = liveSaveIn[succ];
                    for (int k = 0; k < saveSlotCount; k++) liveSave[k] |= sIn[k];
                }
                if (scoreCount > 0) {
                    if (!hasScoreSucc) {
                        mustOverScores.or(mustOverScoreIn[succ]);
                        hasScoreSucc = true;
                    } else {
                        mustOverScores.and(mustOverScoreIn[succ]);
                    }
                }
            }
            overwrittenEntityMasks.clear();

            boolean[] drop = new boolean[len];
            int blockDropped = 0;

            for (int j = len - 1; j >= 0; j--) {
                LoweredInst inst = orig.get(j);
                EffectSummary eff = effArr[j];

                if (inst instanceof LoweredInst.SlotFlush sf) {
                    if (hasPromoted && (dirtyBeforeInst[b][j] & (1L << sf.promotedIdx())) == 0L) {
                        drop[j] = true;
                        blockDropped++;
                        continue;
                    }
                    if (hasPromoted) liveProm |= (1L << sf.promotedIdx());
                    if (scoreCount > 0) {
                        Integer sid = trackedScoreToId.get(sf.slot());
                        if (sid != null) mustOverScores.clear(sid);
                    }
                    continue;
                } else if (inst instanceof LoweredInst.SlotLoad sl) {
                    if (hasPromoted) {
                        long pbit = 1L << sl.promotedIdx();
                        boolean isShadow = shadowSlotInsts[b] != null && shadowSlotInsts[b][j];
                        boolean drainedByShadowFlush = isShadow
                                && shadowLoadFlushMasks[b] != null
                                && (shadowLoadFlushMasks[b][j] & pbit) != 0L;
                        if ((liveProm & pbit) == 0L
                                && ((dirtyBeforeInst[b][j] & pbit) == 0L || drainedByShadowFlush)) {
                            drop[j] = true;
                            blockDropped++;
                            continue;
                        }
                        if (!isShadow) {
                            liveProm &= ~pbit;
                        }
                    }
                    continue;
                } else if (inst instanceof LoweredInst.CtxSave cs) {
                    int s = cs.saveSlot();
                    int m = cs.mask() & StateLoc.CTX_ALL_MASK;
                    if (s >= 0 && s < saveSlotCount && (liveSave[s] & m) == 0) {
                        drop[j] = true;
                        blockDropped++;
                        continue;
                    }
                    if (s >= 0 && s < saveSlotCount) {
                        liveSave[s] &= ~m;
                    }
                    liveCtx |= ContextLivenessAnalysis.coarseToFineMask(cs.mask());
                    continue;
                } else if (inst instanceof LoweredInst.CtxRestore cr) {
                    int fine = ContextLivenessAnalysis.coarseToFineMask(cr.mask());
                    if ((liveCtx & fine) == 0) {
                        drop[j] = true;
                        blockDropped++;
                        continue;
                    }
                    liveCtx &= ~fine;
                    if (cr.saveSlot() >= 0 && cr.saveSlot() < saveSlotCount) {
                        liveSave[cr.saveSlot()] |= (cr.mask() & StateLoc.CTX_ALL_MASK);
                    }
                    if ((cr.mask() & StateLoc.CTX_EXECUTOR_MASK) != 0) {
                        overwrittenEntityMasks.clear();
                    }
                    continue;
                } else if (inst instanceof LoweredInst.WriteStateInst ws) {
                    EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(ws.value(), pack);
                    boolean pureVal = valEff.isSideEffectFree() && !OpRegistry.containsImpureRng(ws.value());

                    if (ws.target() instanceof StateLoc.Local l) {
                        int lbit = localToBit.get(l.id());
                        if (!ws.captureResult() && !liveLoc.get(lbit) && pureVal) {
                            drop[j] = true;
                            blockDropped++;
                            continue;
                        }
                        liveLoc.clear(lbit);
                        removeTrackedEntityLocal(overwrittenEntityMasks, l.id());
                        if (eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else if (ws.target() instanceof StateLoc.Ctx c) {
                        int bit = ContextLivenessAnalysis.slotBit(c.slot());
                        if ((liveCtx & bit) == 0 && pureVal) {
                            drop[j] = true;
                            blockDropped++;
                            continue;
                        }
                        liveCtx &= ~bit;
                        if (c.equals(StateLoc.CTX_EXECUTOR) || eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else if (ws.target() instanceof StateLoc.Score sc) {
                        Integer sid = scoreCount > 0 ? trackedScoreToId.get(sc.slot()) : null;
                        if (!ws.captureResult() && sid != null && pureVal && mustOverScores.get(sid)) {
                            drop[j] = true;
                            blockDropped++;
                            continue;
                        }
                        if (hasPromoted && ws.targetPromotedIdx() >= 0) {
                            liveProm &= ~(1L << ws.targetPromotedIdx());
                        }
                        if (eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else if (ws.target() instanceof StateLoc.EntityField ef) {
                        boolean trackable = isTrackableEntityRef(ef.entity());
                        boolean fullOverwrite = !ef.field().isPartialMerge();
                        boolean guaranteedOverwrite = fullOverwrite && ef.field().isGuaranteedOverwriteValue(ws.value());
                        long fieldBits = ef.field().bitMask();
                        Long laterMask = trackable ? overwrittenEntityMasks.get(ef.entity()) : null;
                        if (trackable && !ws.captureResult() && fullOverwrite && pureVal
                                && laterMask != null && (laterMask & fieldBits) == fieldBits) {
                            drop[j] = true;
                            blockDropped++;
                            continue;
                        }
                        if (trackable && !ws.captureResult() && guaranteedOverwrite) {
                            overwrittenEntityMasks.merge(ef.entity(), fieldBits, (a, c2) -> a | c2);
                        }
                        if (!trackable || !fullOverwrite || ws.captureResult()
                                || valEff.blocksFence(ALL_ENTITY_DIRTY)
                                || eff.blocksFence(ALL_ENTITY_DIRTY)) {
                            overwrittenEntityMasks.clear();
                        }
                    } else {
                        overwrittenEntityMasks.clear();
                    }
                } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    int dstBit = ii.dstLocal() >= 0 ? localToBit.get(ii.dstLocal()) : -1;
                    if (dstBit >= 0 && ii.desc().isPure() && !ii.captureResult()
                            && !liveLoc.get(dstBit) && eff.isSideEffectFree()) {
                        drop[j] = true;
                        blockDropped++;
                        continue;
                    }
                    if (dstBit >= 0) {
                        liveLoc.clear(dstBit);
                        removeTrackedEntityLocal(overwrittenEntityMasks, ii.dstLocal());
                    }
                    if (hasPromoted && "score.reset".equals(ii.desc().name())
                            && !ii.args().isEmpty()
                            && ii.args().get(0) instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                        int pIdx = fn.promotedIndexOf(ss);
                        if (pIdx >= 0) liveProm &= ~(1L << pIdx);
                    }
                    if (ii.desc().isFence() || eff.blocksFence(ALL_ENTITY_DIRTY)
                            || eff.mayReturn() || mayTriggerOpaqueReturn(ii.desc())) {
                        overwrittenEntityMasks.clear();
                    }
                } else if (inst instanceof LoweredInst.StoreCommit sc) {
                    if (hasPromoted && sc.promotedIdx() >= 0) {
                        liveProm &= ~(1L << sc.promotedIdx());
                    }
                    if (sc.boundCtxSaveSlot() >= 0 && sc.boundCtxSaveSlot() < saveSlotCount) {
                        liveSave[sc.boundCtxSaveSlot()] |= StateLoc.CTX_ALL_MASK;
                    }
                    overwrittenEntityMasks.clear();
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    liveLoc.clear(localToBit.get(flb.elemLocal()));
                    overwrittenEntityMasks.clear();
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    liveLoc.clear(localToBit.get(fln.elemLocal()));
                    overwrittenEntityMasks.clear();
                } else if (inst instanceof LoweredInst.ReadLastResult rlr) {
                    int sBit = rlr.dstSuccessLocal() >= 0 ? localToBit.get(rlr.dstSuccessLocal()) : -1;
                    int rBit = rlr.dstResultLocal() >= 0 ? localToBit.get(rlr.dstResultLocal()) : -1;
                    boolean sLive = sBit >= 0 && liveLoc.get(sBit);
                    boolean rLive = rBit >= 0 && liveLoc.get(rBit);
                    if (!sLive && !rLive) {
                        drop[j] = true;
                        blockDropped++;
                        continue;
                    }
                    if (sBit >= 0) liveLoc.clear(sBit);
                    if (rBit >= 0) liveLoc.clear(rBit);
                } else if (inst instanceof LoweredInst.CallInst || inst instanceof LoweredInst.ReturnInst
                        || inst instanceof LoweredInst.ExitInst || inst instanceof LoweredInst.QuotaCheck
                        || inst instanceof LoweredInst.BranchIfCalleeReturned) {
                    overwrittenEntityMasks.clear();
                } else if (eff.blocksFence(ALL_ENTITY_DIRTY)) {
                    overwrittenEntityMasks.clear();
                }

                // Kept instruction: apply backward GEN updates
                tmpLocals.clear();
                CfgInstEffects.collectUsedLocals(inst, tmpLocals);
                for (Integer lid : tmpLocals) {
                    liveLoc.set(localToBit.get(lid));
                }
                liveCtx |= CfgInstEffects.fineCtxReads(inst, pack, ctxLiveness);
                if (hasPromoted) {
                    liveProm |= collectInstPromotedReads(inst, fn);
                }
                if (scoreCount > 0) {
                    transferMustOverwriteScoresBitSet(inst, eff, pack,
                            trackedScoreToId, trackedScores, trackedKeys, mustOverScores);
                }
            }

            if (blockDropped == 0) {
                rebuiltBlocks.add(origBlock);
            } else {
                List<LoweredInst> kept = new ArrayList<>(len - blockDropped);
                for (int j = 0; j < len; j++) {
                    if (!drop[j]) kept.add(orig.get(j));
                }
                rebuiltBlocks.add(new BasicBlock(b, kept));
                elimCounter[0] += blockDropped;
            }
        }

        if (elimCounter[0] == 0) return fn;

        return new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), fn.localTypes(),
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                rebuiltBlocks, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
    }

    // ---- Forward May-Be-Dirty Analysis for Promoted Slots ----

    private static long[][] computeMayDirtyBeforeInst(
            LoweredFunction fn,
            CfgGraph cfg,
            int[] rpo,
            EffectSummary[][] instEffs,
            Set<Integer> nonPropLoopExits,
            boolean[][] shadowSlotInsts
    ) {
        int n = fn.blocks().size();
        int exitId = fn.exitBlockId();
        long[] blockClear = new long[n];
        long[] blockSet = new long[n];
        BailoutSummary[][] blockBailouts = new BailoutSummary[n][];

        for (int b : rpo) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            EffectSummary[] effArr = instEffs[b];
            boolean[] shadowArr = shadowSlotInsts != null ? shadowSlotInsts[b] : null;
            long clearMask = 0L;
            long setMask = 0L;
            Map<Integer, long[]> bailMap = null; // target -> [keepMask, setMask]

            for (int j = 0; j < insts.size(); j++) {
                LoweredInst inst = insts.get(j);
                boolean isShadow = shadowArr != null && shadowArr[j];
                // Record bailout edges BEFORE inst modifies dirtyMask
                if (inst instanceof LoweredInst.QuotaCheck qc) {
                    bailMap = addBailout(bailMap, qc.bailoutBlockId(), ~clearMask, setMask);
                } else if (inst instanceof LoweredInst.CallInst ci) {
                    bailMap = addBailout(bailMap, ci.bailoutBlockId(), ~clearMask, setMask);
                } else if (inst instanceof LoweredInst.IntrinsicInst ii
                        && !ii.explicitReturnCheck()
                        && (effArr[j].opaqueWorldBarrier() || mayTriggerOpaqueReturn(ii.desc()))) {
                    bailMap = addBailout(bailMap, exitId, ~clearMask, setMask);
                    if (nonPropLoopExits != null) {
                        for (int npExit : nonPropLoopExits) {
                            bailMap = addBailout(bailMap, npExit, ~clearMask, setMask);
                        }
                    }
                }

                // Update block dirty summary
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.targetPromotedIdx() >= 0) {
                    long bit = 1L << ws.targetPromotedIdx();
                    setMask |= bit;
                    clearMask &= ~bit;
                } else if (inst instanceof LoweredInst.StoreCommit sc && sc.promotedIdx() >= 0) {
                    long bit = 1L << sc.promotedIdx();
                    setMask |= bit;
                    clearMask &= ~bit;
                } else if (inst instanceof LoweredInst.SlotLoad sl) {
                    if (!isShadow) {
                        long bit = 1L << sl.promotedIdx();
                        clearMask |= bit;
                        setMask &= ~bit;
                    }
                } else if (inst instanceof LoweredInst.SlotFlush sf) {
                    if (!isShadow) {
                        long bit = 1L << sf.promotedIdx();
                        clearMask |= bit;
                        setMask &= ~bit;
                    }
                } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    String dname = ii.desc().name();
                    if (dname.equals("score.reset")) {
                        if (!ii.args().isEmpty() && ii.args().get(0) instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                            int pIdx = fn.promotedIndexOf(ss);
                            if (pIdx >= 0) {
                                long bit = 1L << pIdx;
                                if (!ii.captureResult()) {
                                    // Deferred promoted reset sets dirtyMask=1, presentMask=0
                                    setMask |= bit;
                                    clearMask &= ~bit;
                                } else {
                                    clearMask |= bit;
                                    setMask &= ~bit;
                                }
                            }
                        }
                    } else if (dname.equals("score.div") || dname.equals("score.mod") || dname.equals("score.swap")
                            || dname.equals("score.ensure_present")) {
                        for (Expr a : ii.args()) {
                            if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                                int pIdx = fn.promotedIndexOf(ss);
                                if (pIdx >= 0) {
                                    long bit = 1L << pIdx;
                                    setMask |= bit;
                                    clearMask &= ~bit;
                                }
                            }
                        }
                    }
                }
            }

            blockClear[b] = clearMask;
            blockSet[b] = setMask;
            if (bailMap != null) {
                BailoutSummary[] arr = new BailoutSummary[bailMap.size()];
                int k = 0;
                for (var e : bailMap.entrySet()) {
                    arr[k++] = new BailoutSummary(e.getKey(), e.getValue()[0], e.getValue()[1]);
                }
                blockBailouts[b] = arr;
            }
        }

        long[] mayDirtyIn = new long[n];
        boolean[] visited = new boolean[n];
        boolean[] inQueue = new boolean[n];
        Deque<Integer> queue = new ArrayDeque<>(rpo.length);

        visited[0] = true;
        inQueue[0] = true;
        queue.addLast(0);

        int maxPops = Math.max(512, n * 68);
        int pops = 0;
        while (!queue.isEmpty()) {
            if (pops++ >= maxPops) return null;
            int b = queue.removeFirst();
            inQueue[b] = false;

            long in = mayDirtyIn[b];
            long out = (in & ~blockClear[b]) | blockSet[b];
            for (int s : cfg.normalSuccessors(b)) {
                if (s < 0 || s >= n) continue;
                long next = mayDirtyIn[s] | out;
                if (!visited[s] || next != mayDirtyIn[s]) {
                    visited[s] = true;
                    mayDirtyIn[s] = next;
                    if (!inQueue[s]) {
                        inQueue[s] = true;
                        queue.addLast(s);
                    }
                }
            }
            BailoutSummary[] bails = blockBailouts[b];
            if (bails != null) {
                for (BailoutSummary bs : bails) {
                    int t = bs.targetBlockId();
                    if (t < 0 || t >= n) continue;
                    long bDirty = (in & bs.keepMask()) | bs.setMask();
                    long next = mayDirtyIn[t] | bDirty;
                    if (!visited[t] || next != mayDirtyIn[t]) {
                        visited[t] = true;
                        mayDirtyIn[t] = next;
                        if (!inQueue[t]) {
                            inQueue[t] = true;
                            queue.addLast(t);
                        }
                    }
                }
            }
        }

        long[][] beforeInst = new long[n][];
        for (int b : rpo) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            boolean[] shadowArr = shadowSlotInsts != null ? shadowSlotInsts[b] : null;
            int len = insts.size();
            long[] arr = new long[len];
            long cur = mayDirtyIn[b];
            for (int j = 0; j < len; j++) {
                arr[j] = cur;
                cur = stepMayDirty(insts.get(j), fn, cur, shadowArr != null && shadowArr[j]);
            }
            beforeInst[b] = arr;
        }
        return beforeInst;
    }

    private static Map<Integer, long[]> addBailout(
            Map<Integer, long[]> map, int target, long keepMask, long setMask
    ) {
        if (target < 0) return map;
        if (map == null) map = new HashMap<>(2);
        long[] cur = map.get(target);
        if (cur == null) {
            map.put(target, new long[]{keepMask, setMask});
        } else {
            cur[0] |= keepMask;
            cur[1] |= setMask;
        }
        return map;
    }

    private static boolean mayTriggerOpaqueReturn(OpDesc desc) {
        return desc == OpRegistry.OPAQUE_ACTION
                || desc == OpRegistry.MACRO_TEMPLATE_LINE
                || desc == OpRegistry.VANILLA_ACTION_CMD
                || desc == OpRegistry.TEMPLATE_ACTION_CMD;
    }

    private static long stepMayDirty(LoweredInst inst, LoweredFunction fn, long cur, boolean isShadow) {
        if (inst instanceof LoweredInst.WriteStateInst ws && ws.targetPromotedIdx() >= 0) {
            return cur | (1L << ws.targetPromotedIdx());
        }
        if (inst instanceof LoweredInst.StoreCommit sc && sc.promotedIdx() >= 0) {
            return cur | (1L << sc.promotedIdx());
        }
        if (inst instanceof LoweredInst.SlotLoad sl) {
            return isShadow ? cur : (cur & ~(1L << sl.promotedIdx()));
        }
        if (inst instanceof LoweredInst.SlotFlush sf) {
            return isShadow ? cur : (cur & ~(1L << sf.promotedIdx()));
        }
        if (inst instanceof LoweredInst.IntrinsicInst ii) {
            String dname = ii.desc().name();
            if (dname.equals("score.reset")) {
                if (!ii.args().isEmpty() && ii.args().get(0) instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                    int pIdx = fn.promotedIndexOf(ss);
                    if (pIdx >= 0) {
                        return !ii.captureResult() ? (cur | (1L << pIdx)) : (cur & ~(1L << pIdx));
                    }
                }
            } else if (dname.equals("score.div") || dname.equals("score.mod") || dname.equals("score.swap")
                    || dname.equals("score.ensure_present")) {
                for (Expr a : ii.args()) {
                    if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                        int pIdx = fn.promotedIndexOf(ss);
                        if (pIdx >= 0) cur |= (1L << pIdx);
                    }
                }
            }
        }
        return cur;
    }

    // ---- Promoted Score Register Read Collector ----

    private static long collectInstPromotedReads(LoweredInst inst, LoweredFunction fn) {
        return switch (inst) {
            case LoweredInst.WriteStateInst ws -> collectExprPromotedReads(ws.value(), fn);
            case LoweredInst.IntrinsicInst ii -> {
                long m = 0L;
                String dname = ii.desc().name();
                boolean readsSlotConst = dname.equals("score.get") || dname.equals("score.div")
                        || dname.equals("score.mod") || dname.equals("score.swap")
                        || dname.equals("score.ensure_present")
                        || dname.equals("score.op_complex");
                for (Expr a : ii.args()) {
                    if (readsSlotConst && a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                        int pIdx = fn.promotedIndexOf(ss);
                        if (pIdx >= 0) m |= (1L << pIdx);
                    } else {
                        m |= collectExprPromotedReads(a, fn);
                    }
                }
                yield m;
            }
            case LoweredInst.CondBranch cb -> collectExprPromotedReads(cb.cond(), fn);
            case LoweredInst.SwitchInst sw -> collectExprPromotedReads(sw.scrutinee(), fn);
            case LoweredInst.CallInst ci -> {
                long m = 0L;
                for (Expr a : ci.args()) m |= collectExprPromotedReads(a, fn);
                yield m;
            }
            case LoweredInst.ReturnInst ri -> collectExprPromotedReads(ri.value(), fn);
            case LoweredInst.SlotFlush ignored -> 0L; // handled explicitly based on dirtyBeforeInst
            case LoweredInst.SlotLoad ignored -> 0L;
            case LoweredInst.CtxSave ignored -> 0L;
            case LoweredInst.CtxRestore ignored -> 0L;
            case LoweredInst.CtxMaterialize ignored -> 0L;
            case LoweredInst.QuotaCheck ignored -> 0L;
            case LoweredInst.StoreCommit ignored -> 0L;
            case LoweredInst.SetLastResult ignored -> 0L;
            case LoweredInst.ReadLastResult ignored -> 0L;
            case LoweredInst.WriteLastResult wlr ->
                    collectExprPromotedReads(wlr.success(), fn) | collectExprPromotedReads(wlr.result(), fn);
            case LoweredInst.Jump ignored -> 0L;
            case LoweredInst.ForkLoopBegin ignored -> 0L;
            case LoweredInst.ForkLoopNext ignored -> 0L;
            case LoweredInst.LoopMarkIter ignored -> 0L;
            case LoweredInst.BranchIfCalleeReturned ignored -> 0L;
            case LoweredInst.ExitInst ignored -> 0L;
        };
    }

    private static long collectExprPromotedReads(Expr expr, LoweredFunction fn) {
        if (expr == null) return 0L;
        return switch (expr) {
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Score sc) {
                    int pIdx = fn.promotedIndexOf(sc.slot());
                    if (pIdx >= 0) yield (1L << pIdx);
                }
                yield 0L;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc) {
                    int pIdx = fn.promotedIndexOf(sc.slot());
                    if (pIdx >= 0) yield (1L << pIdx);
                }
                yield 0L;
            }
            case Expr.Const c -> {
                if (c.value() instanceof Expr embedded) yield collectExprPromotedReads(embedded, fn);
                if (c.value() instanceof NbtValueExpr nbt) yield collectNbtPromotedReads(nbt, fn);
                yield 0L;
            }
            case Expr.NbtTemplate nt -> collectNbtPromotedReads(nt.template(), fn);
            case Expr.Unary u -> collectExprPromotedReads(u.operand(), fn);
            case Expr.Binary b -> collectExprPromotedReads(b.lhs(), fn) | collectExprPromotedReads(b.rhs(), fn);
            case Expr.InRange ir -> collectExprPromotedReads(ir.value(), fn);
            case Expr.LocalDir ld -> collectExprPromotedReads(ld.yaw(), fn)
                    | collectExprPromotedReads(ld.pitch(), fn)
                    | collectExprPromotedReads(ld.lx(), fn)
                    | collectExprPromotedReads(ld.ly(), fn)
                    | collectExprPromotedReads(ld.lz(), fn);
            case Expr.Vec3 v -> collectExprPromotedReads(v.x(), fn)
                    | collectExprPromotedReads(v.y(), fn)
                    | collectExprPromotedReads(v.z(), fn);
            case Expr.Query q -> {
                long m = 0L;
                for (Expr a : q.args()) m |= collectExprPromotedReads(a, fn);
                yield m;
            }
            case Expr.MacroArg ignored -> 0L;
        };
    }

    private static long collectNbtPromotedReads(NbtValueExpr nbt, LoweredFunction fn) {
        if (nbt == null) return 0L;
        return switch (nbt) {
            case NbtValueExpr.StringSlice ss -> collectNbtPromotedReads(ss.source(), fn)
                    | collectExprPromotedReads(ss.start(), fn)
                    | collectExprPromotedReads(ss.end(), fn);
            case NbtValueExpr.MacroTemplateCompound c -> {
                long m = 0L;
                for (NbtValueExpr v : c.entries().values()) m |= collectNbtPromotedReads(v, fn);
                yield m;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                long m = 0L;
                for (NbtValueExpr v : l.elements()) m |= collectNbtPromotedReads(v, fn);
                yield m;
            }
            case NbtValueExpr.Literal ignored -> 0L;
            case NbtValueExpr.FromStorage ignored -> 0L;
            case NbtValueExpr.FromEntity ignored -> 0L;
            case NbtValueExpr.FromBlock ignored -> 0L;
            case NbtValueExpr.MacroParam ignored -> 0L;
            case NbtValueExpr.None ignored -> 0L;
        };
    }

    // ---- Must-Overwrite Dummy Score Summary & Transfer (BitSet) ----

    private static void summarizeMustOverwriteScores(
            LoweredInst inst,
            EffectSummary eff,
            IrPack pack,
            Map<ScoreSlot, Integer> trackedScoreToId,
            ScoreSlot[] trackedScores,
            ScoreEffect.DummyKey[] trackedKeys,
            BitSet kill,
            BitSet gen
    ) {
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (ws.target() instanceof StateLoc.Score sc) {
                    Integer sid = trackedScoreToId.get(sc.slot());
                    if (sid != null) {
                        if (!ws.captureResult()) {
                            gen.set(sid);
                            kill.set(sid);
                        } else {
                            kill.set(sid);
                            gen.clear(sid);
                        }
                    }
                }
                EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(ws.value(), pack);
                killConflictingInSummary(valEff, trackedScores, trackedKeys, kill, gen, false);
                if (!(ws.target() instanceof StateLoc.Score sc && sc.slot().isPromotableNamedDummy(pack))) {
                    killConflictingInSummary(ws.target().writeEffect(pack), trackedScores, trackedKeys, kill, gen, false);
                }
            }
            case LoweredInst.SlotFlush sf -> {
                Integer sid = trackedScoreToId.get(sf.slot());
                if (sid != null) {
                    kill.set(sid);
                    gen.clear(sid);
                }
            }
            case LoweredInst.CallInst ignored -> { kill.set(0, trackedScores.length); gen.clear(); }
            case LoweredInst.StoreCommit ignored -> { kill.set(0, trackedScores.length); gen.clear(); }
            case LoweredInst.ReturnInst ignored -> { kill.set(0, trackedScores.length); gen.clear(); }
            case LoweredInst.ExitInst ignored -> { kill.set(0, trackedScores.length); gen.clear(); }
            case LoweredInst.QuotaCheck ignored -> { kill.set(0, trackedScores.length); gen.clear(); }
            case LoweredInst.IntrinsicInst ii -> {
                if (eff.mayReturn() || mayTriggerOpaqueReturn(ii.desc())) {
                    kill.set(0, trackedScores.length);
                    gen.clear();
                } else if (eff.opaqueWorldBarrier() || eff.scores().readsAnyScore() || eff.scores().writesAnyScore()) {
                    killConflictingInSummary(eff, trackedScores, trackedKeys, kill, gen, ii.captureResult());
                }
            }
            case LoweredInst.CondBranch ignored -> killConflictingInSummary(eff, trackedScores, trackedKeys, kill, gen, false);
            case LoweredInst.SwitchInst ignored -> killConflictingInSummary(eff, trackedScores, trackedKeys, kill, gen, false);
            case LoweredInst.ForkLoopBegin ignored -> killConflictingInSummary(eff, trackedScores, trackedKeys, kill, gen, false);
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult ignored -> {}
            case LoweredInst.WriteLastResult ignored ->
                    killConflictingInSummary(eff, trackedScores, trackedKeys, kill, gen, false);
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.ForkLoopNext ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
        }
    }

    private static void killConflictingInSummary(
            EffectSummary eff,
            ScoreSlot[] trackedScores,
            ScoreEffect.DummyKey[] trackedKeys,
            BitSet kill,
            BitSet gen,
            boolean includeWrites
    ) {
        if (eff == null) return;
        ScoreEffect se = eff.scores();
        if (eff.opaqueWorldBarrier() || eff.mayReturn() || se.dummyReadAll() || se.dummyWriteAll()
                || se.criterionReadAll() || se.criterionWriteAll()) {
            kill.set(0, trackedScores.length);
            gen.clear();
            return;
        }
        if (se == ScoreEffect.NONE) return;
        boolean checkReads = !se.dummyReads().isEmpty() || !se.criterionReads().isEmpty();
        boolean checkWrites = includeWrites && (!se.dummyWrites().isEmpty() || !se.criterionWrites().isEmpty());
        if (!checkReads && !checkWrites) return;
        for (int id = 0; id < trackedScores.length; id++) {
            if (scoreConflicts(se, trackedScores[id], trackedKeys[id], checkReads, checkWrites)) {
                kill.set(id);
                gen.clear(id);
            }
        }
    }

    private static void transferMustOverwriteScoresBitSet(
            LoweredInst inst,
            EffectSummary eff,
            IrPack pack,
            Map<ScoreSlot, Integer> trackedScoreToId,
            ScoreSlot[] trackedScores,
            ScoreEffect.DummyKey[] trackedKeys,
            BitSet mustOverwritten
    ) {
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (ws.target() instanceof StateLoc.Score sc) {
                    Integer sid = trackedScoreToId.get(sc.slot());
                    if (sid != null) {
                        if (!ws.captureResult()) mustOverwritten.set(sid);
                        else mustOverwritten.clear(sid);
                    }
                }
                EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(ws.value(), pack);
                removeConflictingScoresBitSet(valEff, trackedScores, trackedKeys, mustOverwritten, false);
                if (!(ws.target() instanceof StateLoc.Score sc && sc.slot().isPromotableNamedDummy(pack))) {
                    removeConflictingScoresBitSet(ws.target().writeEffect(pack), trackedScores, trackedKeys, mustOverwritten, false);
                }
            }
            case LoweredInst.SlotFlush sf -> {
                Integer sid = trackedScoreToId.get(sf.slot());
                if (sid != null) mustOverwritten.clear(sid);
            }
            case LoweredInst.CallInst ignored -> mustOverwritten.clear();
            case LoweredInst.StoreCommit ignored -> mustOverwritten.clear();
            case LoweredInst.ReturnInst ignored -> mustOverwritten.clear();
            case LoweredInst.ExitInst ignored -> mustOverwritten.clear();
            case LoweredInst.QuotaCheck ignored -> mustOverwritten.clear();
            case LoweredInst.IntrinsicInst ii -> {
                if (eff.mayReturn() || mayTriggerOpaqueReturn(ii.desc())) {
                    mustOverwritten.clear();
                } else if (eff.opaqueWorldBarrier() || eff.scores().readsAnyScore() || eff.scores().writesAnyScore()) {
                    removeConflictingScoresBitSet(eff, trackedScores, trackedKeys, mustOverwritten, ii.captureResult());
                }
            }
            case LoweredInst.CondBranch ignored -> removeConflictingScoresBitSet(eff, trackedScores, trackedKeys, mustOverwritten, false);
            case LoweredInst.SwitchInst ignored -> removeConflictingScoresBitSet(eff, trackedScores, trackedKeys, mustOverwritten, false);
            case LoweredInst.ForkLoopBegin ignored -> removeConflictingScoresBitSet(eff, trackedScores, trackedKeys, mustOverwritten, false);
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult ignored -> {}
            case LoweredInst.WriteLastResult ignored ->
                    removeConflictingScoresBitSet(eff, trackedScores, trackedKeys, mustOverwritten, false);
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.ForkLoopNext ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
        }
    }

    private static void removeConflictingScoresBitSet(
            EffectSummary eff,
            ScoreSlot[] trackedScores,
            ScoreEffect.DummyKey[] trackedKeys,
            BitSet mustOverwritten,
            boolean includeWrites
    ) {
        if (mustOverwritten.isEmpty() || eff == null) return;
        ScoreEffect se = eff.scores();
        if (eff.opaqueWorldBarrier() || eff.mayReturn() || se.dummyReadAll() || se.dummyWriteAll()
                || se.criterionReadAll() || se.criterionWriteAll()) {
            mustOverwritten.clear();
            return;
        }
        if (se == ScoreEffect.NONE) return;
        boolean checkReads = !se.dummyReads().isEmpty() || !se.criterionReads().isEmpty();
        boolean checkWrites = includeWrites && (!se.dummyWrites().isEmpty() || !se.criterionWrites().isEmpty());
        if (!checkReads && !checkWrites) return;
        for (int id = mustOverwritten.nextSetBit(0); id >= 0; id = mustOverwritten.nextSetBit(id + 1)) {
            if (scoreConflicts(se, trackedScores[id], trackedKeys[id], checkReads, checkWrites)) {
                mustOverwritten.clear(id);
            }
        }
    }

    private static boolean scoreConflicts(
            ScoreEffect se,
            ScoreSlot slot,
            ScoreEffect.DummyKey key,
            boolean checkReads,
            boolean checkWrites
    ) {
        if (checkReads) {
            if (!se.criterionReads().isEmpty() && se.criterionReads().contains(slot.objective())) {
                return true;
            }
            if (!se.dummyReads().isEmpty() && se.aliasesDummyRead(key)) {
                return true;
            }
        }
        if (checkWrites) {
            if (!se.criterionWrites().isEmpty() && se.criterionWrites().contains(slot.objective())) {
                return true;
            }
            if (!se.dummyWrites().isEmpty() && se.aliasesDummyWrite(key)) {
                return true;
            }
        }
        return false;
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
}
