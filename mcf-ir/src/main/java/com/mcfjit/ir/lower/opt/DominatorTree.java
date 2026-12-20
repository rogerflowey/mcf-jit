package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.lower.LoweredFunction;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Cooper-Harvey-Kennedy iterative Dominator Tree &amp; Dominance Frontier over a Layer-2 {@link CfgGraph}.
 * Supports both forward dominators (rooted at entry block {@code 0}) and reverse post-dominators
 * (rooted at {@link LoweredFunction#exitBlockId()}).
 */
public final class DominatorTree {

    private final int rootBlockId;
    private final int blockCount;
    private final int[] idom;
    private final int[] tin;
    private final int[] tout;
    private final List<List<Integer>> children;
    private final List<Set<Integer>> dominanceFrontiers;
    private final boolean[] reachable;
    private final boolean postDominator;

    private DominatorTree(
            int rootBlockId,
            int blockCount,
            int[] idom,
            int[] tin,
            int[] tout,
            List<List<Integer>> children,
            List<Set<Integer>> dominanceFrontiers,
            boolean[] reachable,
            boolean postDominator
    ) {
        this.rootBlockId = rootBlockId;
        this.blockCount = blockCount;
        this.idom = idom;
        this.tin = tin;
        this.tout = tout;
        this.children = children;
        this.dominanceFrontiers = dominanceFrontiers;
        this.reachable = reachable;
        this.postDominator = postDominator;
    }

    /** Computes forward dominators rooted at entry block {@code 0}. */
    public static DominatorTree compute(LoweredFunction fn) {
        return compute(CfgGraph.build(fn));
    }

    /** Computes forward dominators rooted at entry block {@code 0}. */
    public static DominatorTree compute(CfgGraph cfg) {
        int n = cfg.blockCount();
        if (n == 0) {
            return new DominatorTree(0, 0, new int[0], new int[0], new int[0], List.of(), List.of(), new boolean[0], false);
        }
        int[][] preds = new int[n][];
        for (int i = 0; i < n; i++) preds[i] = cfg.normalPredecessors(i);
        return solve(0, n, cfg.rpoOrder(), cfg.rpoIndexArray(), preds, false);
    }

    /** Computes reverse post-dominators rooted at {@link LoweredFunction#exitBlockId()}. */
    public static DominatorTree computePostDominators(LoweredFunction fn) {
        return computePostDominators(CfgGraph.build(fn));
    }

    /** Computes reverse post-dominators rooted at {@link LoweredFunction#exitBlockId()}. */
    public static DominatorTree computePostDominators(CfgGraph cfg) {
        int n = cfg.blockCount();
        int exitId = cfg.function().exitBlockId();
        if (n == 0 || exitId < 0 || exitId >= n) {
            return new DominatorTree(exitId, n, filledNeg1(n), filledNeg1(n), filledNeg1(n),
                    emptyLists(n), emptySets(n), new boolean[n], true);
        }

        // Iterative reverse DFS postorder starting from exitId along normalPredecessors
        boolean[] visited = new boolean[n];
        int[] postOrder = new int[n];
        int postCount = 0;
        Deque<Integer> stackNode = new ArrayDeque<>();
        Deque<Integer> stackIdx = new ArrayDeque<>();
        visited[exitId] = true;
        stackNode.push(exitId);
        stackIdx.push(0);
        while (!stackNode.isEmpty()) {
            int u = stackNode.peek();
            int idx = stackIdx.pop();
            int[] revSuccs = cfg.normalPredecessors(u);
            if (idx < revSuccs.length) {
                stackIdx.push(idx + 1);
                int v = revSuccs[idx];
                if (cfg.isReachable(v) && !visited[v]) {
                    visited[v] = true;
                    stackNode.push(v);
                    stackIdx.push(0);
                }
            } else {
                stackNode.pop();
                postOrder[postCount++] = u;
            }
        }

        int[] rpo = new int[postCount];
        int[] rpoIdx = filledNeg1(n);
        for (int i = 0; i < postCount; i++) {
            int b = postOrder[postCount - 1 - i];
            rpo[i] = b;
            rpoIdx[b] = i;
        }

        // In the reversed graph, predecessors of b are b's forward normalSuccessors.
        // Any forward successor that is NOT reverse-reachable from exitId (e.g. a non-exiting infinite loop)
        // represents a path that never reaches exitId — map it to exitId so no strict post-dominator is forged!
        int[][] revPreds = new int[n][];
        for (int i = 0; i < n; i++) {
            int[] succs = cfg.normalSuccessors(i);
            boolean hasNonExiting = false;
            for (int s : succs) {
                if (!visited[s]) {
                    hasNonExiting = true;
                    break;
                }
            }
            if (!hasNonExiting) {
                revPreds[i] = succs;
            } else {
                int[] adjusted = new int[succs.length];
                for (int k = 0; k < succs.length; k++) {
                    adjusted[k] = visited[succs[k]] ? succs[k] : exitId;
                }
                revPreds[i] = adjusted;
            }
        }
        return solve(exitId, n, rpo, rpoIdx, revPreds, true);
    }

    private static DominatorTree solve(
            int root,
            int n,
            int[] rpoOrder,
            int[] rpoIndex,
            int[][] preds,
            boolean postDom
    ) {
        boolean[] reach = new boolean[n];
        for (int b : rpoOrder) reach[b] = true;

        int[] idom = filledNeg1(n);
        if (root >= 0 && root < n && reach[root]) {
            idom[root] = root;
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int b : rpoOrder) {
                if (b == root) continue;
                int newIdom = -1;
                for (int p : preds[b]) {
                    if (idom[p] != -1) {
                        newIdom = (newIdom == -1) ? p : intersect(p, newIdom, idom, rpoIndex);
                    }
                }
                if (newIdom != -1 && idom[b] != newIdom) {
                    idom[b] = newIdom;
                    changed = true;
                }
            }
        }

        // Build dominator tree children list (ordered by RPO)
        List<List<Integer>> childMut = new ArrayList<>(n);
        List<Set<Integer>> dfMut = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            childMut.add(new ArrayList<>(2));
            dfMut.add(new LinkedHashSet<>());
        }
        for (int b : rpoOrder) {
            if (b != root && idom[b] >= 0) {
                childMut.get(idom[b]).add(b);
            }
        }

        // Compute Dominance Frontiers (Cooper-Harvey-Kennedy)
        for (int b : rpoOrder) {
            int[] ps = preds[b];
            int reachPredCount = 0;
            for (int p : ps) {
                if (reach[p]) reachPredCount++;
            }
            if (reachPredCount >= 2) {
                for (int p : ps) {
                    if (!reach[p]) continue;
                    int runner = p;
                    while (runner != -1 && runner != idom[b]) {
                        dfMut.get(runner).add(b);
                        int next = idom[runner];
                        if (next == runner) break;
                        runner = next;
                    }
                }
            }
        }

        // Normalize root's idom to -1 for clean public API
        int[] publicIdom = idom.clone();
        if (root >= 0 && root < n) {
            publicIdom[root] = -1;
        }

        List<List<Integer>> childImm = new ArrayList<>(n);
        List<Set<Integer>> dfImm = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            childImm.add(List.copyOf(childMut.get(i)));
            dfImm.add(Collections.unmodifiableSet(dfMut.get(i)));
        }

        // Precompute Euler-tour entry/exit timestamps iteratively so dominates(a, b) is O(1)!
        int[] tin = filledNeg1(n);
        int[] tout = filledNeg1(n);
        if (root >= 0 && root < n && reach[root]) {
            int timer = 0;
            int[] stackNode = new int[n];
            int[] stackIdx = new int[n];
            int sp = 0;
            stackNode[sp] = root;
            stackIdx[sp] = 0;
            tin[root] = timer++;
            sp++;
            while (sp > 0) {
                int u = stackNode[sp - 1];
                int idx = stackIdx[sp - 1];
                List<Integer> kids = childImm.get(u);
                if (idx < kids.size()) {
                    stackIdx[sp - 1] = idx + 1;
                    int v = kids.get(idx);
                    tin[v] = timer++;
                    stackNode[sp] = v;
                    stackIdx[sp] = 0;
                    sp++;
                } else {
                    tout[u] = timer - 1;
                    sp--;
                }
            }
        }

        return new DominatorTree(root, n, publicIdom, tin, tout, Collections.unmodifiableList(childImm),
                Collections.unmodifiableList(dfImm), reach, postDom);
    }

    private static int intersect(int b1, int b2, int[] idom, int[] rpoIndex) {
        int f1 = b1;
        int f2 = b2;
        while (f1 != f2) {
            while (rpoIndex[f1] > rpoIndex[f2]) {
                f1 = idom[f1];
            }
            while (rpoIndex[f2] > rpoIndex[f1]) {
                f2 = idom[f2];
            }
        }
        return f1;
    }

    public int rootBlockId() { return rootBlockId; }
    public int blockCount() { return blockCount; }
    public boolean isPostDominator() { return postDominator; }

    public boolean isReachable(int blockId) {
        return blockId >= 0 && blockId < blockCount && reachable[blockId];
    }

    /** Returns the immediate dominator (or immediate post-dominator) of {@code blockId}, or {@code -1} for root/unreachable. */
    public int idom(int blockId) {
        return (blockId >= 0 && blockId < blockCount) ? idom[blockId] : -1;
    }

    /** Returns {@code true} iff {@code a} dominates (or post-dominates) {@code b} (reflexive for reachable blocks) in O(1). */
    public boolean dominates(int a, int b) {
        if (!isReachable(a) || !isReachable(b)) return false;
        int ta = tin[a];
        int tb = tin[b];
        return ta >= 0 && ta <= tb && tout[b] <= tout[a];
    }

    /** Returns {@code true} iff {@code a} strictly dominates (or post-dominates) {@code b}. */
    public boolean strictlyDominates(int a, int b) {
        return a != b && dominates(a, b);
    }

    public List<Integer> children(int blockId) {
        return (blockId >= 0 && blockId < blockCount) ? children.get(blockId) : List.of();
    }

    public Set<Integer> dominanceFrontier(int blockId) {
        return (blockId >= 0 && blockId < blockCount) ? dominanceFrontiers.get(blockId) : Set.of();
    }

    private static int[] filledNeg1(int n) {
        int[] a = new int[n];
        Arrays.fill(a, -1);
        return a;
    }

    private static List<List<Integer>> emptyLists(int n) {
        List<List<Integer>> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(List.of());
        return Collections.unmodifiableList(out);
    }

    private static List<Set<Integer>> emptySets(int n) {
        List<Set<Integer>> out = new ArrayList<>(n);
        for (int i = 0; i < n; i++) out.add(Set.of());
        return Collections.unmodifiableList(out);
    }
}
