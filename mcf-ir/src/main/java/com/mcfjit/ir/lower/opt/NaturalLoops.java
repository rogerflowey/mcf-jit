package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Natural loop discovery over a Layer-2 {@link CfgGraph} and {@link DominatorTree}.
 * <p>
 * Uniformly identifies natural loops from BOTH lowered {@code IrOp.Loop} loops AND lowered
 * {@code IrOp.ForEachEntity} ({@code ForkLoopBegin}/{@code ForkLoopNext}) loops, computing
 * body blocks, entry predecessors, exit blocks, nesting hierarchy, and innermost-first ordering!
 */
public final class NaturalLoops {

    public static final class NaturalLoop {
        private final int headerBlockId;
        private final Set<Integer> bodyBlocks;
        private final Set<Integer> backEdgeSources;
        private final Set<Integer> entryPredecessors;
        private final Set<Integer> exitBlocks;
        private final boolean forkLoop;
        private final int forkElemLocal;
        private int depth;
        private NaturalLoop parent;

        private NaturalLoop(
                int headerBlockId,
                Set<Integer> bodyBlocks,
                Set<Integer> backEdgeSources,
                Set<Integer> entryPredecessors,
                Set<Integer> exitBlocks,
                boolean forkLoop,
                int forkElemLocal
        ) {
            this.headerBlockId = headerBlockId;
            this.bodyBlocks = Collections.unmodifiableSet(bodyBlocks);
            this.backEdgeSources = Collections.unmodifiableSet(backEdgeSources);
            this.entryPredecessors = Collections.unmodifiableSet(entryPredecessors);
            this.exitBlocks = Collections.unmodifiableSet(exitBlocks);
            this.forkLoop = forkLoop;
            this.forkElemLocal = forkElemLocal;
        }

        public int headerBlockId() { return headerBlockId; }
        public Set<Integer> bodyBlocks() { return bodyBlocks; }
        public Set<Integer> backEdgeSources() { return backEdgeSources; }
        public Set<Integer> entryPredecessors() { return entryPredecessors; }
        public Set<Integer> exitBlocks() { return exitBlocks; }
        public boolean isForkLoop() { return forkLoop; }
        public int forkElemLocal() { return forkElemLocal; }
        public int depth() { return depth; }
        public NaturalLoop parent() { return parent; }

        public boolean contains(int blockId) { return bodyBlocks.contains(blockId); }
    }

    private final List<NaturalLoop> loops;
    private final List<NaturalLoop> loopsInnermostFirst;
    private final Map<Integer, NaturalLoop> loopByHeader;
    private final NaturalLoop[] innermostLoopOfBlock;

    private NaturalLoops(
            List<NaturalLoop> loops,
            List<NaturalLoop> loopsInnermostFirst,
            Map<Integer, NaturalLoop> loopByHeader,
            NaturalLoop[] innermostLoopOfBlock
    ) {
        this.loops = loops;
        this.loopsInnermostFirst = loopsInnermostFirst;
        this.loopByHeader = loopByHeader;
        this.innermostLoopOfBlock = innermostLoopOfBlock;
    }

    public static NaturalLoops compute(LoweredFunction fn) {
        CfgGraph cfg = CfgGraph.build(fn);
        return compute(cfg, DominatorTree.compute(cfg));
    }

    public static NaturalLoops compute(CfgGraph cfg, DominatorTree dom) {
        int n = cfg.blockCount();
        // Group all back-edges u -> h (where h dominates u) by header h
        Map<Integer, Set<Integer>> backEdgesByHeader = new LinkedHashMap<>();
        for (int u : cfg.rpoOrder()) {
            for (int v : cfg.normalSuccessors(u)) {
                if (dom.dominates(v, u)) {
                    backEdgesByHeader.computeIfAbsent(v, k -> new LinkedHashSet<>()).add(u);
                }
            }
        }

        if (backEdgesByHeader.isEmpty()) {
            return new NaturalLoops(List.of(), List.of(), Map.of(), new NaturalLoop[n]);
        }

        List<BasicBlock> blocks = cfg.function().blocks();
        List<NaturalLoop> built = new ArrayList<>(backEdgesByHeader.size());
        Map<Integer, NaturalLoop> byHeader = new LinkedHashMap<>();

        for (var entry : backEdgesByHeader.entrySet()) {
            int header = entry.getKey();
            Set<Integer> latches = entry.getValue();

            // Backward DFS from each latch stopping at header
            Set<Integer> body = new LinkedHashSet<>();
            body.add(header);
            Deque<Integer> worklist = new ArrayDeque<>();
            for (int u : latches) {
                if (body.add(u)) {
                    worklist.push(u);
                }
            }
            while (!worklist.isEmpty()) {
                int cur = worklist.pop();
                for (int p : cfg.normalPredecessors(cur)) {
                    if (cfg.isReachable(p) && body.add(p)) {
                        worklist.push(p);
                    }
                }
            }

            Set<Integer> entryPreds = new LinkedHashSet<>();
            for (int p : cfg.normalPredecessors(header)) {
                if (cfg.isReachable(p) && !body.contains(p)) {
                    entryPreds.add(p);
                }
            }

            Set<Integer> exits = new LinkedHashSet<>();
            for (int b : body) {
                for (int s : cfg.normalSuccessors(b)) {
                    if (!body.contains(s)) {
                        exits.add(s);
                    }
                }
            }

            // Detect lowered ForEachEntity fork loop (ForkLoopBegin -> header, ForkLoopNext -> header)
            boolean isFork = false;
            int forkElem = -1;
            for (int u : latches) {
                List<LoweredInst> insts = blocks.get(u).instructions();
                if (!insts.isEmpty() && insts.get(insts.size() - 1) instanceof LoweredInst.ForkLoopNext fln
                        && fln.bodyBlockId() == header) {
                    isFork = true;
                    forkElem = fln.elemLocal();
                    break;
                }
            }

            NaturalLoop loop = new NaturalLoop(header, body, latches, entryPreds, exits, isFork, forkElem);
            built.add(loop);
            byHeader.put(header, loop);
        }

        // Establish loop nesting hierarchy (strict subset containment)
        for (NaturalLoop inner : built) {
            NaturalLoop bestParent = null;
            for (NaturalLoop outer : built) {
                if (outer == inner) continue;
                if (outer.bodyBlocks().contains(inner.headerBlockId())
                        && outer.bodyBlocks().size() > inner.bodyBlocks().size()) {
                    if (bestParent == null || outer.bodyBlocks().size() < bestParent.bodyBlocks().size()) {
                        bestParent = outer;
                    }
                }
            }
            inner.parent = bestParent;
        }
        for (NaturalLoop loop : built) {
            int d = 1;
            NaturalLoop cur = loop.parent;
            while (cur != null) {
                d++;
                cur = cur.parent;
            }
            loop.depth = d;
        }

        List<NaturalLoop> innermostFirst = new ArrayList<>(built);
        innermostFirst.sort(Comparator.comparingInt(NaturalLoop::depth).reversed()
                .thenComparingInt(l -> l.bodyBlocks().size()));

        NaturalLoop[] innermostByBlock = new NaturalLoop[n];
        for (NaturalLoop loop : innermostFirst) {
            for (int b : loop.bodyBlocks()) {
                if (innermostByBlock[b] == null) {
                    innermostByBlock[b] = loop;
                }
            }
        }

        return new NaturalLoops(
                List.copyOf(built),
                List.copyOf(innermostFirst),
                Collections.unmodifiableMap(byHeader),
                innermostByBlock);
    }

    public List<NaturalLoop> loops() { return loops; }
    public List<NaturalLoop> loopsInnermostFirst() { return loopsInnermostFirst; }
    public boolean isEmpty() { return loops.isEmpty(); }
    public NaturalLoop loopForHeader(int headerBlockId) { return loopByHeader.get(headerBlockId); }
    public NaturalLoop innermostLoopOf(int blockId) {
        return (blockId >= 0 && blockId < innermostLoopOfBlock.length) ? innermostLoopOfBlock[blockId] : null;
    }
    public int loopDepthOf(int blockId) {
        NaturalLoop l = innermostLoopOf(blockId);
        return l == null ? 0 : l.depth();
    }
}
