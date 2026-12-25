package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.Region;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pure IR/CFG analyzer for non-propagating loop discovery (used by codegen to trap early returns
 * from opaque/macro calls inside {@code Loop(propagateReturn=false)} scopes and branch cleanly
 * to the enclosing loop's post-exit block).
 */
public final class NonPropLoopAnalyzer {

    private NonPropLoopAnalyzer() {}

    /** Collects the sequential loop IDs of every {@link IrOp.Loop} with {@code propagateReturn == false}. */
    public static Set<Integer> collectNonPropLoopIds(Region root) {
        Set<Integer> ids = new HashSet<>();
        int[] seq = new int[]{0};
        collectNonPropLoopIdsRec(root, seq, ids);
        return ids;
    }

    private static void collectNonPropLoopIdsRec(Region r, int[] seq, Set<Integer> out) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Loop l) {
                int id = seq[0]++;
                if (!l.propagateReturn()) out.add(id);
                collectNonPropLoopIdsRec(l.body(), seq, out);
            } else {
                for (Region child : op.childRegions()) {
                    collectNonPropLoopIdsRec(child, seq, out);
                }
            }
        }
    }

    /**
     * Maps each lowered CFG block inside a non-propagating loop to {@code int[]{loopId, exitBlockId}},
     * with inner loops overwriting outer loops so nested traps exit the innermost enclosing scope.
     */
    public static Map<Integer, int[]> computeNonPropLoopsFromLowered(
            LoweredFunction lf, Set<Integer> knownNonPropLoopIds
    ) {
        if (lf.loopCount() <= 0) return Map.of();
        Map<Integer, Integer> loopExitFromReturns = new HashMap<>();
        Set<Integer> nonPropFromInsts = new HashSet<>();
        for (BasicBlock b : lf.blocks()) {
            for (LoweredInst inst : b.instructions()) {
                if (inst instanceof LoweredInst.ReturnInst ri && ri.nonPropLoopId() >= 0) {
                    loopExitFromReturns.putIfAbsent(ri.nonPropLoopId(), ri.nonPropLoopExitBlockId());
                } else if (inst instanceof LoweredInst.LoopMarkIter lm && !lm.propagateReturn()) {
                    nonPropFromInsts.add(lm.loopId());
                    if (lm.loopExitBlockId() >= 0) {
                        loopExitFromReturns.putIfAbsent(lm.loopId(), lm.loopExitBlockId());
                    }
                }
            }
        }
        Set<Integer> nonPropLoops = new HashSet<>(knownNonPropLoopIds);
        nonPropLoops.addAll(nonPropFromInsts);
        nonPropLoops.addAll(loopExitFromReturns.keySet());
        if (nonPropLoops.isEmpty()) return Map.of();

        int n = lf.blocks().size();
        int[] entryTargetOfLoop = new int[lf.loopCount()];
        int[] backedgeTargetOfLoop = new int[lf.loopCount()];
        Arrays.fill(entryTargetOfLoop, -1);
        Arrays.fill(backedgeTargetOfLoop, -1);
        List<List<Integer>> backedgesOfLoop = new ArrayList<>(lf.loopCount());
        for (int i = 0; i < lf.loopCount(); i++) backedgesOfLoop.add(new ArrayList<>());

        // Build predecessor edges & find loop headers and backedge blocks
        List<List<Integer>> preds = new ArrayList<>(n);
        List<List<Integer>> succs = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            preds.add(new ArrayList<>());
            succs.add(new ArrayList<>());
        }
        for (int b = 0; b < n; b++) {
            List<LoweredInst> insts = lf.blocks().get(b).instructions();
            for (int i = 0; i < insts.size(); i++) {
                LoweredInst inst = insts.get(i);
                if (inst instanceof LoweredInst.LoopMarkIter lm && i + 1 < insts.size()
                        && insts.get(i + 1) instanceof LoweredInst.Jump j) {
                    if (lm.isFirstIter()) {
                        entryTargetOfLoop[lm.loopId()] = j.targetBlockId();
                    } else {
                        backedgesOfLoop.get(lm.loopId()).add(b);
                        backedgeTargetOfLoop[lm.loopId()] = j.targetBlockId();
                    }
                }
                addSuccs(inst, b, succs, preds);
            }
        }

        Map<Integer, int[]> blockToNonProp = new HashMap<>();
        // Process outer-to-inner (ascending loopId) so inner loops overwrite outer loops!
        List<Integer> sortedIds = new ArrayList<>(nonPropLoops);
        sortedIds.sort(Integer::compareTo);
        for (int loopId : sortedIds) {
            if (loopId < 0 || loopId >= lf.loopCount()) continue;
            // Always prefer backedge target as the true loop header so CfgLicmPass preheaders inserted
            // on the LoopMarkIter(isFirstIter=true) entry edge never masquerade as the loop header!
            int hdr = backedgeTargetOfLoop[loopId];
            if (hdr < 0) {
                hdr = resolveLoopHeaderFromEntry(lf, entryTargetOfLoop[loopId]);
            }
            if (hdr < 0 || hdr >= n) continue;

            // Compute natural loop blocks (backedge reverse BFS to real hdr)
            Set<Integer> loopBody = new HashSet<>();
            loopBody.add(hdr);
            Deque<Integer> q = new ArrayDeque<>();
            for (int be : backedgesOfLoop.get(loopId)) {
                if (loopBody.add(be)) q.add(be);
            }
            while (!q.isEmpty()) {
                int cur = q.poll();
                for (int p : preds.get(cur)) {
                    if (loopBody.add(p)) q.add(p);
                }
            }

            Integer exitBlk = loopExitFromReturns.get(loopId);
            if (exitBlk == null) {
                // Collect ALL structural exit targets leaving loopBody (excluding function exitBlockId)
                LinkedHashSet<Integer> exitTargets = new LinkedHashSet<>();
                for (int b : loopBody) {
                    for (int s : succs.get(b)) {
                        if (!loopBody.contains(s) && s != lf.exitBlockId()) {
                            exitTargets.add(s);
                        }
                    }
                }
                if (exitTargets.size() == 1) {
                    exitBlk = exitTargets.iterator().next();
                } else if (exitTargets.size() > 1) {
                    exitBlk = findCommonLoopExit(exitTargets, loopBody, lf.exitBlockId(), succs);
                }
            }
            // Only for unreferenced orphan exit blocks (loops whose ONLY exit is an implicit opaque/macro
            // return with zero explicit CFG predecessors): verify preds is empty so compacted live blocks
            // at hdr + 1 are never mistaken for the loop exit!
            if (exitBlk == null && hdr + 1 < n && !loopBody.contains(hdr + 1)
                    && (hdr + 1) != lf.exitBlockId() && preds.get(hdr + 1).isEmpty()) {
                exitBlk = hdr + 1;
            }
            if (exitBlk == null) exitBlk = lf.exitBlockId();

            // Also include any blocks inside the loop reachable from hdr before exitBlk / lf.exitBlockId()
            // (covers break/early-exit paths inside the loop body!)
            Deque<Integer> fq = new ArrayDeque<>();
            fq.add(hdr);
            Set<Integer> fullBody = new HashSet<>();
            fullBody.add(hdr);
            while (!fq.isEmpty()) {
                int cur = fq.poll();
                for (int s : succs.get(cur)) {
                    if (s == exitBlk || s == lf.exitBlockId()) continue;
                    if (fullBody.add(s)) fq.add(s);
                }
            }
            int[] pair = new int[]{loopId, exitBlk};
            for (int b : fullBody) {
                blockToNonProp.put(b, pair);
            }
        }
        return blockToNonProp;
    }

    /**
     * Resolves the real loop header from a {@code LoopMarkIter(isFirstIter=true); Jump(target)} edge,
     * stepping past any pure straight-line {@code CfgLicmPass} preheader block(s) into the header's
     * leading {@link LoweredInst.QuotaCheck}.
     */
    private static int resolveLoopHeaderFromEntry(LoweredFunction lf, int startBlockId) {
        int n = lf.blocks().size();
        int cur = startBlockId;
        Set<Integer> seen = new HashSet<>();
        while (cur >= 0 && cur < n && seen.add(cur)) {
            List<LoweredInst> insts = lf.blocks().get(cur).instructions();
            if (insts.isEmpty() || insts.get(0) instanceof LoweredInst.QuotaCheck) {
                return cur;
            }
            LoweredInst last = insts.get(insts.size() - 1);
            if (!(last instanceof LoweredInst.Jump j)) {
                return cur;
            }
            int next = j.targetBlockId();
            if (next < 0 || next >= n) return cur;
            boolean purePreheader = true;
            for (int i = 0; i < insts.size() - 1; i++) {
                LoweredInst li = insts.get(i);
                if (!(li instanceof LoweredInst.WriteStateInst || li instanceof LoweredInst.IntrinsicInst)) {
                    purePreheader = false;
                    break;
                }
            }
            if (!purePreheader) return cur;
            List<LoweredInst> nextInsts = lf.blocks().get(next).instructions();
            if (!nextInsts.isEmpty() && nextInsts.get(0) instanceof LoweredInst.QuotaCheck) {
                return next;
            }
            cur = next;
        }
        return startBlockId;
    }

    /**
     * When a natural loop has multiple exit targets (e.g. a break branch {@code stmt; Jump(exit)}
     * plus a direct edge to {@code exit}), returns the earliest common post-exit convergence block.
     */
    private static int findCommonLoopExit(
            Set<Integer> exitTargets, Set<Integer> loopBody, int fnExitId, List<List<Integer>> succs
    ) {
        List<Map<Integer, Integer>> distMaps = new ArrayList<>(exitTargets.size());
        Set<Integer> common = null;
        for (int t : exitTargets) {
            Map<Integer, Integer> dist = new HashMap<>();
            Deque<Integer> bfs = new ArrayDeque<>();
            dist.put(t, 0);
            bfs.add(t);
            while (!bfs.isEmpty()) {
                int u = bfs.poll();
                int d = dist.get(u);
                for (int s : succs.get(u)) {
                    if (s == fnExitId || loopBody.contains(s)) continue;
                    if (!dist.containsKey(s)) {
                        dist.put(s, d + 1);
                        bfs.add(s);
                    }
                }
            }
            distMaps.add(dist);
            if (common == null) {
                common = new LinkedHashSet<>(dist.keySet());
            } else {
                common.retainAll(dist.keySet());
            }
        }
        if (common != null && !common.isEmpty()) {
            int best = -1;
            int bestScore = Integer.MAX_VALUE;
            for (int candidate : common) {
                int sumDist = 0;
                for (Map<Integer, Integer> dm : distMaps) {
                    sumDist += dm.get(candidate);
                }
                if (sumDist < bestScore) {
                    bestScore = sumDist;
                    best = candidate;
                }
            }
            if (best >= 0) return best;
        }
        return exitTargets.iterator().next();
    }

    private static void addSuccs(LoweredInst inst, int b, List<List<Integer>> succs, List<List<Integer>> preds) {
        if (inst instanceof LoweredInst.Jump j) {
            linkEdge(b, j.targetBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.CondBranch cb) {
            linkEdge(b, cb.trueBlockId(), succs, preds);
            linkEdge(b, cb.falseBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.SwitchInst sw) {
            linkEdge(b, sw.defaultBlockId(), succs, preds);
            for (int t : sw.targetBlockIds()) linkEdge(b, t, succs, preds);
        } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
            linkEdge(b, flb.bodyBlockId(), succs, preds);
            linkEdge(b, flb.emptyBlockId(), succs, preds);
            linkEdge(b, flb.exitBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
            linkEdge(b, fln.bodyBlockId(), succs, preds);
            linkEdge(b, fln.exitBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.BranchIfCalleeReturned br) {
            linkEdge(b, br.returnedBlockId(), succs, preds);
            linkEdge(b, br.noReturnBlockId(), succs, preds);
        }
    }

    private static void linkEdge(int from, int to, List<List<Integer>> succs, List<List<Integer>> preds) {
        if (to >= 0 && to < succs.size()) {
            succs.get(from).add(to);
            preds.get(to).add(from);
        }
    }
}
