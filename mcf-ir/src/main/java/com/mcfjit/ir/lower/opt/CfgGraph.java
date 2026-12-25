package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.function.IntUnaryOperator;

/**
 * Immutable Layer-2 Control-Flow Graph view over a {@link LoweredFunction},
 * providing normal successors/predecessors, bailout-inclusive successors/predecessors,
 * reachability from entry block {@code 0}, and reverse postorder (RPO).
 */
public final class CfgGraph {

    private final LoweredFunction function;
    private final int blockCount;
    private final int[][] normalSuccessors;
    private final int[][] normalPredecessors;
    private final int[][] allSuccessors;
    private final int[][] allPredecessors;
    private final boolean[] reachable;
    private final int[] rpoOrder;
    private final int[] rpoIndex;

    private CfgGraph(
            LoweredFunction function,
            int[][] normalSuccessors,
            int[][] normalPredecessors,
            int[][] allSuccessors,
            int[][] allPredecessors,
            boolean[] reachable,
            int[] rpoOrder,
            int[] rpoIndex
    ) {
        this.function = function;
        this.blockCount = function.blocks().size();
        this.normalSuccessors = normalSuccessors;
        this.normalPredecessors = normalPredecessors;
        this.allSuccessors = allSuccessors;
        this.allPredecessors = allPredecessors;
        this.reachable = reachable;
        this.rpoOrder = rpoOrder;
        this.rpoIndex = rpoIndex;
    }

    public static CfgGraph build(LoweredFunction fn) {
        List<BasicBlock> blocks = fn.blocks();
        int n = blocks.size();
        int[][] normSucc = new int[n][];
        int[][] allSucc = new int[n][];
        List<List<Integer>> normPredList = new ArrayList<>(n);
        List<List<Integer>> allPredList = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            normPredList.add(new ArrayList<>(2));
            allPredList.add(new ArrayList<>(2));
        }

        for (int i = 0; i < n; i++) {
            List<LoweredInst> insts = blocks.get(i).instructions();
            int[] ns = insts.isEmpty() ? new int[0] : filterValidTargets(terminatorTargets(insts.get(insts.size() - 1)), n);
            normSucc[i] = ns;
            for (int t : ns) {
                normPredList.get(t).add(i);
            }

            List<Integer> as = new ArrayList<>(ns.length + 1);
            for (int t : ns) as.add(t);
            for (LoweredInst inst : insts) {
                int bailout = bailoutTarget(inst);
                if (bailout >= 0 && bailout < n && !as.contains(bailout)) {
                    as.add(bailout);
                }
            }
            int[] allArr = toIntArray(as);
            allSucc[i] = allArr;
            for (int t : allArr) {
                allPredList.get(t).add(i);
            }
        }

        int[][] normPred = new int[n][];
        int[][] allPred = new int[n][];
        for (int i = 0; i < n; i++) {
            normPred[i] = toIntArray(normPredList.get(i));
            allPred[i] = toIntArray(allPredList.get(i));
        }

        // Iterative DFS postorder from entry block 0 (uses normalSuccessors; bailouts only hit exitBlockId)
        boolean[] visited = new boolean[n];
        int[] postOrder = new int[n];
        int postCount = 0;
        if (n > 0) {
            Deque<Integer> stackNode = new ArrayDeque<>();
            Deque<Integer> stackIdx = new ArrayDeque<>();
            visited[0] = true;
            stackNode.push(0);
            stackIdx.push(0);
            while (!stackNode.isEmpty()) {
                int u = stackNode.peek();
                int idx = stackIdx.pop();
                int[] succs = normSucc[u];
                if (idx < succs.length) {
                    stackIdx.push(idx + 1);
                    int v = succs[idx];
                    if (!visited[v]) {
                        visited[v] = true;
                        stackNode.push(v);
                        stackIdx.push(0);
                    }
                } else {
                    stackNode.pop();
                    postOrder[postCount++] = u;
                }
            }
        }

        int[] rpo = new int[postCount];
        int[] rpoIdx = new int[n];
        Arrays.fill(rpoIdx, -1);
        for (int i = 0; i < postCount; i++) {
            int b = postOrder[postCount - 1 - i];
            rpo[i] = b;
            rpoIdx[b] = i;
        }

        return new CfgGraph(fn, normSucc, normPred, allSucc, allPred, visited, rpo, rpoIdx);
    }

    public LoweredFunction function() { return function; }
    public int blockCount() { return blockCount; }
    public int[] normalSuccessors(int blockId) { return normalSuccessors[blockId]; }
    public int[] normalPredecessors(int blockId) { return normalPredecessors[blockId]; }
    public int[] allSuccessors(int blockId) { return allSuccessors[blockId]; }
    public int[] allPredecessors(int blockId) { return allPredecessors[blockId]; }
    public boolean isReachable(int blockId) { return blockId >= 0 && blockId < blockCount && reachable[blockId]; }
    public int[] rpoOrder() { return rpoOrder; }
    public int rpoIndex(int blockId) { return blockId >= 0 && blockId < blockCount ? rpoIndex[blockId] : -1; }
    int[] rpoIndexArray() { return rpoIndex; }

    public int reachableCount() { return rpoOrder.length; }

    public static boolean isTerminator(LoweredInst inst) {
        return switch (inst) {
            case LoweredInst.Jump ignored -> true;
            case LoweredInst.CondBranch ignored -> true;
            case LoweredInst.SwitchInst ignored -> true;
            case LoweredInst.ForkLoopBegin ignored -> true;
            case LoweredInst.ForkLoopNext ignored -> true;
            case LoweredInst.BranchIfCalleeReturned ignored -> true;
            case LoweredInst.ReturnInst ignored -> true;
            case LoweredInst.ExitInst ignored -> true;
            case LoweredInst.SlotLoad ignored -> false;
            case LoweredInst.SlotFlush ignored -> false;
            case LoweredInst.CtxSave ignored -> false;
            case LoweredInst.CtxRestore ignored -> false;
            case LoweredInst.CtxMaterialize ignored -> false;
            case LoweredInst.QuotaCheck ignored -> false;
            case LoweredInst.WriteStateInst ignored -> false;
            case LoweredInst.IntrinsicInst ignored -> false;
            case LoweredInst.StoreCommit ignored -> false;
            case LoweredInst.SetLastResult ignored -> false;
            case LoweredInst.ReadLastResult ignored -> false;
            case LoweredInst.WriteLastResult ignored -> false;
            case LoweredInst.LoopMarkIter ignored -> false;
            case LoweredInst.CallInst ignored -> false;
        };
    }

    public static int bailoutTarget(LoweredInst inst) {
        return switch (inst) {
            case LoweredInst.QuotaCheck qc -> qc.bailoutBlockId();
            case LoweredInst.CallInst ci -> ci.bailoutBlockId();
            case LoweredInst.SlotLoad ignored -> -1;
            case LoweredInst.SlotFlush ignored -> -1;
            case LoweredInst.CtxSave ignored -> -1;
            case LoweredInst.CtxRestore ignored -> -1;
            case LoweredInst.CtxMaterialize ignored -> -1;
            case LoweredInst.WriteStateInst ignored -> -1;
            case LoweredInst.IntrinsicInst ignored -> -1;
            case LoweredInst.StoreCommit ignored -> -1;
            case LoweredInst.SetLastResult ignored -> -1;
            case LoweredInst.ReadLastResult ignored -> -1;
            case LoweredInst.WriteLastResult ignored -> -1;
            case LoweredInst.CondBranch ignored -> -1;
            case LoweredInst.SwitchInst ignored -> -1;
            case LoweredInst.Jump ignored -> -1;
            case LoweredInst.ForkLoopBegin ignored -> -1;
            case LoweredInst.ForkLoopNext ignored -> -1;
            case LoweredInst.LoopMarkIter ignored -> -1;
            case LoweredInst.BranchIfCalleeReturned ignored -> -1;
            case LoweredInst.ReturnInst ignored -> -1;
            case LoweredInst.ExitInst ignored -> -1;
        };
    }

    /** Returns deduplicated normal CFG successor block IDs of {@code inst} (empty for non-terminators and {@code ExitInst}). */
    public static int[] terminatorTargets(LoweredInst inst) {
        return switch (inst) {
            case LoweredInst.Jump j -> new int[]{j.targetBlockId()};
            case LoweredInst.CondBranch cb -> cb.trueBlockId() == cb.falseBlockId()
                    ? new int[]{cb.trueBlockId()}
                    : new int[]{cb.trueBlockId(), cb.falseBlockId()};
            case LoweredInst.SwitchInst sw -> {
                List<Integer> out = new ArrayList<>(sw.targetBlockIds().length + 1);
                for (int t : sw.targetBlockIds()) {
                    if (!out.contains(t)) out.add(t);
                }
                if (!out.contains(sw.defaultBlockId())) out.add(sw.defaultBlockId());
                yield toIntArray(out);
            }
            case LoweredInst.ForkLoopBegin flb -> {
                List<Integer> out = new ArrayList<>(3);
                out.add(flb.bodyBlockId());
                if (!out.contains(flb.emptyBlockId())) out.add(flb.emptyBlockId());
                if (!out.contains(flb.exitBlockId())) out.add(flb.exitBlockId());
                yield toIntArray(out);
            }
            case LoweredInst.ForkLoopNext fln -> fln.bodyBlockId() == fln.exitBlockId()
                    ? new int[]{fln.bodyBlockId()}
                    : new int[]{fln.bodyBlockId(), fln.exitBlockId()};
            case LoweredInst.BranchIfCalleeReturned br -> br.returnedBlockId() == br.noReturnBlockId()
                    ? new int[]{br.returnedBlockId()}
                    : new int[]{br.returnedBlockId(), br.noReturnBlockId()};
            case LoweredInst.ReturnInst ri -> (ri.nonPropLoopId() >= 0 && ri.nonPropLoopExitBlockId() != ri.exitBlockId())
                    ? new int[]{ri.exitBlockId(), ri.nonPropLoopExitBlockId()}
                    : new int[]{ri.exitBlockId()};
            case LoweredInst.ExitInst ignored -> new int[0];
            case LoweredInst.SlotLoad ignored -> new int[0];
            case LoweredInst.SlotFlush ignored -> new int[0];
            case LoweredInst.CtxSave ignored -> new int[0];
            case LoweredInst.CtxRestore ignored -> new int[0];
            case LoweredInst.CtxMaterialize ignored -> new int[0];
            case LoweredInst.QuotaCheck ignored -> new int[0];
            case LoweredInst.WriteStateInst ignored -> new int[0];
            case LoweredInst.IntrinsicInst ignored -> new int[0];
            case LoweredInst.StoreCommit ignored -> new int[0];
            case LoweredInst.SetLastResult ignored -> new int[0];
            case LoweredInst.ReadLastResult ignored -> new int[0];
            case LoweredInst.WriteLastResult ignored -> new int[0];
            case LoweredInst.LoopMarkIter ignored -> new int[0];
            case LoweredInst.CallInst ignored -> new int[0];
        };
    }

    /** Rewrites every block-ID reference inside {@code inst} using {@code remap}. */
    public static LoweredInst remapBlockIds(LoweredInst inst, IntUnaryOperator remap) {
        return switch (inst) {
            case LoweredInst.Jump j -> new LoweredInst.Jump(remap.applyAsInt(j.targetBlockId()), j.sourceLine());
            case LoweredInst.CondBranch cb -> new LoweredInst.CondBranch(
                    cb.cond(), remap.applyAsInt(cb.trueBlockId()), remap.applyAsInt(cb.falseBlockId()),
                    cb.writeCountToLastResult(), cb.sourceLine());
            case LoweredInst.SwitchInst sw -> {
                int[] nt = new int[sw.targetBlockIds().length];
                for (int i = 0; i < nt.length; i++) nt[i] = remap.applyAsInt(sw.targetBlockIds()[i]);
                yield new LoweredInst.SwitchInst(sw.scrutinee(), sw.keys().clone(), nt,
                        remap.applyAsInt(sw.defaultBlockId()), sw.sourceLine());
            }
            case LoweredInst.ForkLoopBegin flb -> new LoweredInst.ForkLoopBegin(
                    flb.loopId(), flb.selector(), flb.relation(), flb.elemLocal(), flb.snapshotRequired(),
                    remap.applyAsInt(flb.bodyBlockId()), remap.applyAsInt(flb.emptyBlockId()),
                    remap.applyAsInt(flb.exitBlockId()), flb.sourceLine(), flb.hoistedQuotaPerIter());
            case LoweredInst.ForkLoopNext fln -> new LoweredInst.ForkLoopNext(
                    fln.loopId(), fln.elemLocal(), remap.applyAsInt(fln.bodyBlockId()),
                    remap.applyAsInt(fln.exitBlockId()), fln.sourceLine(),
                    fln.skipReturnCheck(), fln.batchedGuards());
            case LoweredInst.BranchIfCalleeReturned br -> new LoweredInst.BranchIfCalleeReturned(
                    remap.applyAsInt(br.returnedBlockId()), remap.applyAsInt(br.noReturnBlockId()),
                    br.copyToLastResult(), br.clearStateReturn(), br.sourceLine());
            case LoweredInst.ReturnInst ri -> new LoweredInst.ReturnInst(
                    ri.value(), ri.isFail(), ri.fromLastResult(), ri.nonPropLoopId(),
                    remap.applyAsInt(ri.nonPropLoopExitBlockId()), remap.applyAsInt(ri.exitBlockId()), ri.sourceLine());
            case LoweredInst.QuotaCheck qc -> new LoweredInst.QuotaCheck(
                    qc.weight(), remap.applyAsInt(qc.bailoutBlockId()), qc.strictOnly(), qc.unconditional(), qc.sourceLine());
            case LoweredInst.CallInst ci -> new LoweredInst.CallInst(
                    ci.target(), ci.args(), ci.callSiteId(), ci.macroDesc(), ci.prepackedStaticMacroArgs(),
                    ci.captureResult(), remap.applyAsInt(ci.bailoutBlockId()), ci.sourceLine(),
                    ci.returnRunMode(), ci.calleeMayReturn());
            case LoweredInst.ExitInst ignored -> inst;
            case LoweredInst.SlotLoad ignored -> inst;
            case LoweredInst.SlotFlush ignored -> inst;
            case LoweredInst.CtxSave ignored -> inst;
            case LoweredInst.CtxRestore ignored -> inst;
            case LoweredInst.CtxMaterialize ignored -> inst;
            case LoweredInst.WriteStateInst ignored -> inst;
            case LoweredInst.IntrinsicInst ignored -> inst;
            case LoweredInst.StoreCommit ignored -> inst;
            case LoweredInst.SetLastResult ignored -> inst;
            case LoweredInst.ReadLastResult ignored -> inst;
            case LoweredInst.WriteLastResult ignored -> inst;
            case LoweredInst.LoopMarkIter lm -> new LoweredInst.LoopMarkIter(
                    lm.loopId(), lm.isFirstIter(), lm.propagateReturn(),
                    lm.loopExitBlockId() >= 0 ? remap.applyAsInt(lm.loopExitBlockId()) : -1,
                    lm.sourceLine());
        };
    }

    /**
     * Compacts a {@link LoweredFunction}'s block list by removing unreachable blocks (while preserving
     * entry block {@code 0} and {@code exitBlockId}) and remapping all target block IDs densely {@code 0..K-1}.
     */
    public static LoweredFunction compactUnreachableBlocks(LoweredFunction fn) {
        CfgGraph cfg = build(fn);
        int n = fn.blocks().size();
        boolean[] keep = new boolean[n];
        int keptCount = 0;
        Deque<Integer> keepWorklist = new ArrayDeque<>();
        for (int i = 0; i < n; i++) {
            if (cfg.isReachable(i) || i == 0 || i == fn.exitBlockId()) {
                keep[i] = true;
                keptCount++;
                keepWorklist.add(i);
            }
        }
        // Preserve non-propagating loop exit blocks (and their reachable tails) even when the loop's
        // only exit is an implicit opaque/macro /return without an explicit CFG jump to loopExitBlockId.
        while (!keepWorklist.isEmpty()) {
            int b = keepWorklist.poll();
            for (LoweredInst inst : fn.blocks().get(b).instructions()) {
                if (inst instanceof LoweredInst.LoopMarkIter lm && !lm.propagateReturn()) {
                    int exit = lm.loopExitBlockId();
                    if (exit >= 0 && exit < n && !keep[exit]) {
                        keep[exit] = true;
                        keptCount++;
                        keepWorklist.add(exit);
                    }
                }
            }
            for (int s : cfg.normalSuccessors(b)) {
                if (s >= 0 && s < n && !keep[s]) {
                    keep[s] = true;
                    keptCount++;
                    keepWorklist.add(s);
                }
            }
        }
        if (keptCount == n) return fn;

        int[] oldToNew = new int[n];
        Arrays.fill(oldToNew, -1);
        int nextId = 0;
        for (int i = 0; i < n; i++) {
            if (keep[i]) oldToNew[i] = nextId++;
        }

        List<BasicBlock> newBlocks = new ArrayList<>(keptCount);
        for (int i = 0; i < n; i++) {
            if (!keep[i]) continue;
            List<LoweredInst> orig = fn.blocks().get(i).instructions();
            List<LoweredInst> mapped = new ArrayList<>(orig.size());
            for (LoweredInst inst : orig) {
                mapped.add(remapBlockIds(inst, id -> (id >= 0 && id < n && oldToNew[id] >= 0) ? oldToNew[id] : oldToNew[fn.exitBlockId()]));
            }
            newBlocks.add(new BasicBlock(oldToNew[i], mapped));
        }
        return new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), fn.localTypes(),
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), oldToNew[fn.exitBlockId()],
                newBlocks, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
    }

    private static int[] filterValidTargets(int[] targets, int n) {
        boolean allValid = true;
        for (int t : targets) {
            if (t < 0 || t >= n) { allValid = false; break; }
        }
        if (allValid) return targets;
        List<Integer> out = new ArrayList<>(targets.length);
        for (int t : targets) if (t >= 0 && t < n) out.add(t);
        return toIntArray(out);
    }

    private static int[] toIntArray(List<Integer> list) {
        if (list.isEmpty()) return new int[0];
        int[] arr = new int[list.size()];
        for (int i = 0; i < arr.length; i++) arr[i] = list.get(i);
        return arr;
    }

    /** Returns an unmodifiable list copy of an int array for public convenience APIs. */
    public static List<Integer> toList(int[] arr) {
        if (arr.length == 0) return List.of();
        List<Integer> out = new ArrayList<>(arr.length);
        for (int v : arr) out.add(v);
        return Collections.unmodifiableList(out);
    }
}
