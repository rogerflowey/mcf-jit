package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.ShadowSpillPolicy;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.function.Function;

/**
 * Profile-guided Tier-2 Call-Cluster planner for {@link FunctionKind#PLAIN} call trees.
 * <p>
 * Selects a bounded cluster of static {@code PLAIN} functions rooted at a hot entry {@code R}
 * so all intra-cluster {@code Callee.Direct} edges compile as intra-HiddenClass
 * {@code private static} + {@code INVOKESTATIC} calls (ZERO {@code INVOKEDYNAMIC},
 * {@code MutableCallSite}, {@code SwitchPoint}, {@code LambdaForm}, or per-edge {@code $runChecked},
 * even in HotSpot C1 Tier-3!).
 * <p>
 * Hard soundness &amp; resource guardrails:
 * <ul>
 *   <li>Only {@link FunctionKind#PLAIN} functions are clustered; macros, blacklisted/failed slots,
 *       oversized functions, and any callee directly containing {@code OPAQUE_ACTION},
 *       {@code MACRO_TEMPLATE_LINE}, or an {@code opaqueWorldBarrier} intrinsic remain external
 *       {@code INDY} edges.</li>
 *   <li>Cluster member count capped at {@link #maxClusterFns()} (default {@value #DEFAULT_MAX_CLUSTER_FNS}).</li>
 *   <li>Estimated merged {@link ConstPool} capped at {@link #maxClusterConstPoolEst()}
 *       (default {@value #DEFAULT_MAX_CLUSTER_CONST_POOL_EST}, strictly below {@code 2048} so
 *       {@code @Stable ConstantDynamic} is never degraded).</li>
 * </ul>
 */
public final class ClusterPlanner {

    public static final int DEFAULT_MAX_CLUSTER_FNS = 96;
    public static final int DEFAULT_MAX_CLUSTER_CONST_POOL_EST = 1600;
    public static final int DEFAULT_MAX_MEMBER_OPS = 600;
    public static final int DEFAULT_MAX_CLUSTER_TOTAL_OPS = 4800;
    public static final long DEFAULT_MIN_ROOT_INVOCATIONS_FOR_COLD_PRUNING = 16L;

    /** Eligibility &amp; profile callback provided by runtime (decoupled from runtime/MC types). */
    public interface MemberEligibility {
        MemberEligibility ALLOW_ALL = new MemberEligibility() {
            @Override public boolean isEligible(ResourceId fnId) { return true; }
            @Override public long invocationCount(ResourceId fnId) { return 0L; }
        };

        /** Returns {@code true} iff {@code fnId} is eligible (not failed/blacklisted). */
        boolean isEligible(ResourceId fnId);

        /** Profiled invocation count used to prioritize hot callees over cold branches. */
        long invocationCount(ResourceId fnId);
    }

    /** Immutable planned call-cluster ready for {@code ClusterBytecodeCompiler}. */
    public record ClusterPlan(
            ResourceId rootId,
            List<ResourceId> members,
            Map<ResourceId, Integer> memberIndexById,
            List<LoweredFunction> loweredMembers,
            int estimatedConstPoolSize,
            int intraClusterCallEdges
    ) {
        public ClusterPlan {
            Objects.requireNonNull(rootId, "rootId");
            members = List.copyOf(Objects.requireNonNull(members, "members"));
            memberIndexById = Map.copyOf(Objects.requireNonNull(memberIndexById, "memberIndexById"));
            loweredMembers = List.copyOf(Objects.requireNonNull(loweredMembers, "loweredMembers"));
            if (members.isEmpty() || !members.get(0).equals(rootId)) {
                throw new IllegalArgumentException("ClusterPlan members[0] must be rootId");
            }
            if (members.size() != loweredMembers.size()) {
                throw new IllegalArgumentException("members and loweredMembers must match in length");
            }
        }

        public int size() {
            return members.size();
        }
    }

    private final int maxClusterFns;
    private final int maxClusterConstPoolEst;
    private final int maxMemberOps;
    private final int maxClusterTotalOps;
    private final long minRootInvocationsForColdPruning;

    public ClusterPlanner() {
        this(DEFAULT_MAX_CLUSTER_FNS, DEFAULT_MAX_CLUSTER_CONST_POOL_EST,
                DEFAULT_MAX_MEMBER_OPS, DEFAULT_MAX_CLUSTER_TOTAL_OPS,
                DEFAULT_MIN_ROOT_INVOCATIONS_FOR_COLD_PRUNING);
    }

    public ClusterPlanner(int maxClusterFns, int maxClusterConstPoolEst, int maxMemberOps) {
        this(maxClusterFns, maxClusterConstPoolEst, maxMemberOps,
                Math.max(Math.max(16, maxMemberOps), DEFAULT_MAX_CLUSTER_TOTAL_OPS),
                DEFAULT_MIN_ROOT_INVOCATIONS_FOR_COLD_PRUNING);
    }

    public ClusterPlanner(
            int maxClusterFns,
            int maxClusterConstPoolEst,
            int maxMemberOps,
            int maxClusterTotalOps,
            long minRootInvocationsForColdPruning
    ) {
        this.maxClusterFns = Math.max(1, maxClusterFns);
        this.maxClusterConstPoolEst = Math.max(32, maxClusterConstPoolEst);
        this.maxMemberOps = Math.max(16, maxMemberOps);
        this.maxClusterTotalOps = Math.max(16, maxClusterTotalOps);
        this.minRootInvocationsForColdPruning = Math.max(1L, minRootInvocationsForColdPruning);
    }

    public int maxClusterFns() { return maxClusterFns; }
    public int maxClusterConstPoolEst() { return maxClusterConstPoolEst; }
    public int maxMemberOps() { return maxMemberOps; }
    public int maxClusterTotalOps() { return maxClusterTotalOps; }
    public long minRootInvocationsForColdPruning() { return minRootInvocationsForColdPruning; }

    /**
     * Returns {@code true} iff {@code lowered} contains at least one non-inlined static
     * {@link Callee.Direct} call instruction eligible for intra-cluster {@code INVOKESTATIC} linking.
     */
    public static boolean hasNonInlinedStaticDirectCalls(LoweredFunction lowered) {
        if (lowered == null) return false;
        for (BasicBlock block : lowered.blocks()) {
            for (LoweredInst inst : block.instructions()) {
                if (inst instanceof LoweredInst.CallInst ci && ci.target() instanceof Callee.Direct) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Collects every scoreboard objective assumed to be {@link ObjectiveKind#DUMMY} directly inside
     * {@code lf} (including promoted slots, all lowered instructions, and any functions already
     * inlined into {@code lf}), WITHOUT walking into un-clustered external {@code CallInst} targets.
     */
    public static void collectAssumedDummyObjectives(LoweredFunction lf, IrPack pack, Set<String> out) {
        if (lf == null || out == null) return;
        for (PromotedSlot ps : lf.promotedSlots()) {
            if (ps != null && ps.objective() != null && (pack == null || pack.isDummyObjective(ps.objective()))) {
                out.add(ps.objective());
            }
        }
        for (BasicBlock block : lf.blocks()) {
            for (LoweredInst inst : block.instructions()) {
                switch (inst) {
                    case LoweredInst.SlotLoad sl ->
                            IrTraversal.collectAssumedDummyObjectivesFromStateLoc(new StateLoc.Score(sl.slot()), pack, out);
                    case LoweredInst.SlotFlush sf ->
                            IrTraversal.collectAssumedDummyObjectivesFromStateLoc(new StateLoc.Score(sf.slot()), pack, out);
                    case LoweredInst.WriteStateInst ws -> {
                        IrTraversal.collectAssumedDummyObjectivesFromStateLoc(ws.target(), pack, out);
                        IrTraversal.collectAssumedDummyObjectivesFromExpr(ws.value(), pack, out);
                    }
                    case LoweredInst.IntrinsicInst ii ->
                            IrTraversal.collectAssumedDummyObjectivesFromIntrinsic(ii.desc(), ii.args(), pack, out);
                    case LoweredInst.StoreCommit sc ->
                            IrTraversal.collectAssumedDummyObjectivesFromStateLoc(sc.sink(), pack, out);
                    case LoweredInst.WriteLastResult wlr -> {
                        IrTraversal.collectAssumedDummyObjectivesFromExpr(wlr.success(), pack, out);
                        IrTraversal.collectAssumedDummyObjectivesFromExpr(wlr.result(), pack, out);
                    }
                    case LoweredInst.CondBranch cb ->
                            IrTraversal.collectAssumedDummyObjectivesFromExpr(cb.cond(), pack, out);
                    case LoweredInst.SwitchInst sw ->
                            IrTraversal.collectAssumedDummyObjectivesFromExpr(sw.scrutinee(), pack, out);
                    case LoweredInst.ForkLoopBegin flb -> {
                        if (flb.selector() != null) {
                            IrTraversal.collectAssumedDummyObjectivesFromSelector(flb.selector(), pack, out);
                        }
                    }
                    case LoweredInst.CallInst ci -> {
                        IrTraversal.collectAssumedDummyObjectivesFromCallee(ci.target(), pack, out);
                        for (Expr a : ci.args()) {
                            IrTraversal.collectAssumedDummyObjectivesFromExpr(a, pack, out);
                        }
                    }
                    case LoweredInst.ReturnInst ri ->
                            IrTraversal.collectAssumedDummyObjectivesFromExpr(ri.value(), pack, out);
                    case LoweredInst.CtxSave ignored -> {}
                    case LoweredInst.CtxRestore ignored -> {}
                    case LoweredInst.CtxMaterialize ignored -> {}
                    case LoweredInst.QuotaCheck ignored -> {}
                    case LoweredInst.SetLastResult ignored -> {}
                    case LoweredInst.ReadLastResult ignored -> {}
                    case LoweredInst.Jump ignored -> {}
                    case LoweredInst.ForkLoopNext ignored -> {}
                    case LoweredInst.LoopMarkIter ignored -> {}
                    case LoweredInst.BranchIfCalleeReturned ignored -> {}
                    case LoweredInst.ExitInst ignored -> {}
                }
            }
        }
    }

    /** Convenience overload lowering candidates via {@code lowerer} on demand. */
    public ClusterPlan plan(
            ResourceId rootId,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            MemberEligibility eligibility
    ) {
        Objects.requireNonNull(lowerer, "lowerer");
        return plan(rootId, pack, id -> {
            IrFunction fn = pack.function(id);
            if (fn == null || fn.kind() != FunctionKind.PLAIN) return null;
            SelectorAliasAnalysis.SnapshotAnalysis snaps =
                    SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects);
            return lowerer.lower(fn, pack, effects, liveness, snaps);
        }, eligibility);
    }

    /**
     * Plans a Tier-2 Call-Cluster rooted at {@code rootId}, lowering candidates lazily via {@code lowerFn}.
     * Returns {@code null} if {@code rootId} is ineligible or has zero intra-cluster static call edges.
     */
    public ClusterPlan plan(
            ResourceId rootId,
            IrPack pack,
            Function<ResourceId, LoweredFunction> lowerFn,
            MemberEligibility eligibility
    ) {
        Objects.requireNonNull(rootId, "rootId");
        Objects.requireNonNull(pack, "pack");
        Objects.requireNonNull(lowerFn, "lowerFn");
        MemberEligibility elig = eligibility != null ? eligibility : MemberEligibility.ALLOW_ALL;

        IrFunction rootIr = pack.function(rootId);
        if (rootIr == null || rootIr.kind() != FunctionKind.PLAIN || !elig.isEligible(rootId)) {
            return null;
        }
        LoweredFunction rootLf = lowerFn.apply(rootId);
        if (rootLf == null || !hasNonInlinedStaticDirectCalls(rootLf)) {
            return null;
        }

        Set<Object> sharedConsts = new HashSet<>(256);
        int[] nonDedupTotal = new int[]{0};
        int rootEst = estimateAdditionalConstPoolEntries(rootLf, sharedConsts, nonDedupTotal, true);
        if (rootEst > maxClusterConstPoolEst) {
            return null;
        }

        List<ResourceId> members = new ArrayList<>();
        List<LoweredFunction> loweredMembers = new ArrayList<>();
        Map<ResourceId, Integer> memberIndexById = new LinkedHashMap<>();
        members.add(rootId);
        loweredMembers.add(rootLf);
        memberIndexById.put(rootId, 0);
        int totalConstEst = rootEst;
        int totalOps = rootIr.totalOpCount();

        long rootInvocations = elig.invocationCount(rootId);
        boolean pruneColdBranches = rootInvocations >= minRootInvocationsForColdPruning;

        Set<ResourceId> seen = new HashSet<>();
        seen.add(rootId);

        PriorityQueue<Candidate> queue = new PriorityQueue<>(CANDIDATE_ORDER);
        enqueueDirectCallees(rootLf, 1, seen, elig, pruneColdBranches, queue);

        while (!queue.isEmpty() && members.size() < maxClusterFns) {
            Candidate cand = queue.poll();
            ResourceId cid = cand.id;
            if (memberIndexById.containsKey(cid) || !elig.isEligible(cid)) {
                continue;
            }
            if (pruneColdBranches && cand.invocations <= 0L) {
                continue;
            }
            IrFunction cIr = pack.function(cid);
            if (cIr == null || cIr.kind() != FunctionKind.PLAIN) {
                continue;
            }
            int memberOps = cIr.totalOpCount();
            if (memberOps > maxMemberOps || totalOps + memberOps > maxClusterTotalOps) {
                continue;
            }
            if (SemanticToCfgLowerer.regionHasDirectOpaqueBarrier(cIr.body(), pack)) {
                continue;
            }
            LoweredFunction cLf = lowerFn.apply(cid);
            if (cLf == null) {
                continue;
            }
            // Double-check lowered CFG does not contain a direct opaque barrier intrinsic
            if (loweredHasDirectOpaqueBarrier(cLf, pack)) {
                continue;
            }

            // Probe merged ConstPool contribution without mutating sharedConsts until accepted
            Set<Object> probeDelta = new HashSet<>(32);
            int probeNonDedup = collectConstKeys(cLf, sharedConsts, probeDelta);
            int candidateEst = sharedConsts.size() + probeDelta.size() + nonDedupTotal[0] + probeNonDedup
                    + marginForMembers(members.size() + 1);
            if (candidateEst > maxClusterConstPoolEst) {
                continue;
            }

            sharedConsts.addAll(probeDelta);
            nonDedupTotal[0] += probeNonDedup;
            totalConstEst = candidateEst;
            totalOps += memberOps;

            int idx = members.size();
            members.add(cid);
            loweredMembers.add(cLf);
            memberIndexById.put(cid, idx);

            enqueueDirectCallees(cLf, cand.depth + 1, seen, elig, pruneColdBranches, queue);
        }

        int intraEdges = countIntraClusterEdges(loweredMembers, memberIndexById);
        if (intraEdges <= 0) {
            return null;
        }
        return new ClusterPlan(rootId, members, memberIndexById, loweredMembers, totalConstEst, intraEdges);
    }

    private record Candidate(ResourceId id, int depth, long invocations) {}

    private static final Comparator<Candidate> CANDIDATE_ORDER = (a, b) -> {
        int cmp = Long.compare(b.invocations, a.invocations);
        if (cmp != 0) return cmp;
        cmp = Integer.compare(a.depth, b.depth);
        if (cmp != 0) return cmp;
        return compareResourceIds(a.id, b.id);
    };

    private static int compareResourceIds(ResourceId a, ResourceId b) {
        int cmp = a.namespace().compareTo(b.namespace());
        return cmp != 0 ? cmp : a.path().compareTo(b.path());
    }

    private static void enqueueDirectCallees(
            LoweredFunction lf,
            int depth,
            Set<ResourceId> seen,
            MemberEligibility elig,
            boolean pruneColdBranches,
            PriorityQueue<Candidate> queue
    ) {
        for (BasicBlock block : lf.blocks()) {
            for (LoweredInst inst : block.instructions()) {
                if (inst instanceof LoweredInst.CallInst ci && ci.target() instanceof Callee.Direct d) {
                    ResourceId target = d.target();
                    long inv = elig.invocationCount(target);
                    if (pruneColdBranches && inv <= 0L) {
                        continue;
                    }
                    if (seen.add(target)) {
                        queue.add(new Candidate(target, depth, inv));
                    }
                }
            }
        }
    }

    private static boolean loweredHasDirectOpaqueBarrier(LoweredFunction lf, IrPack pack) {
        for (BasicBlock block : lf.blocks()) {
            for (LoweredInst inst : block.instructions()) {
                if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    OpDesc desc = ii.desc();
                    if (desc == OpRegistry.OPAQUE_ACTION
                            || desc == OpRegistry.MACRO_TEMPLATE_LINE
                            || desc.computeEffect(ii.args(), pack).opaqueWorldBarrier()) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static int countIntraClusterEdges(
            List<LoweredFunction> loweredMembers,
            Map<ResourceId, Integer> memberIndexById
    ) {
        int count = 0;
        for (LoweredFunction lf : loweredMembers) {
            for (BasicBlock block : lf.blocks()) {
                for (LoweredInst inst : block.instructions()) {
                    if (inst instanceof LoweredInst.CallInst ci
                            && ci.target() instanceof Callee.Direct d
                            && memberIndexById.containsKey(d.target())) {
                        count++;
                    }
                }
            }
        }
        return count;
    }

    private static int marginForMembers(int memberCount) {
        // Reserve modest headroom for shared paramNames / runtime helpers / call sites
        return 8 + memberCount * 2;
    }

    private static int estimateAdditionalConstPoolEntries(
            LoweredFunction lf,
            Set<Object> sharedConsts,
            int[] nonDedupTotal,
            boolean commit
    ) {
        Set<Object> delta = new HashSet<>(32);
        int nonDedup = collectConstKeys(lf, sharedConsts, delta);
        if (commit) {
            sharedConsts.addAll(delta);
            nonDedupTotal[0] += nonDedup;
            return sharedConsts.size() + nonDedupTotal[0] + marginForMembers(1);
        }
        return sharedConsts.size() + delta.size() + nonDedupTotal[0] + nonDedup + marginForMembers(1);
    }

    private record NamedScoreKey(String holder, String objective) {}
    private record CallSiteMarker(Callee target) {}

    /**
     * Collects estimated deduplicated {@link ConstPool} keys not yet in {@code existing} into {@code delta},
     * and returns the count of non-deduplicated entries (e.g. {@code ShadowSpillMeta}, prepacked static args).
     */
    private static int collectConstKeys(LoweredFunction lf, Set<Object> existing, Set<Object> delta) {
        int nonDedup = 0;
        for (PromotedSlot ps : lf.promotedSlots()) {
            addConstKey(new NamedScoreKey(ps.holderName(), ps.objective()), existing, delta);
        }
        for (BasicBlock block : lf.blocks()) {
            List<LoweredInst> insts = block.instructions();
            for (int i = 0; i < insts.size(); i++) {
                LoweredInst inst = insts.get(i);
                if (!lf.promotedSlots().isEmpty()) {
                    ShadowSpillPolicy.BarrierWindow win = ShadowSpillPolicy.matchWindowAt(insts, i);
                    if (win != null) {
                        nonDedup++; // ShadowSpillMeta entry
                    }
                }
                if (inst instanceof LoweredInst.WriteStateInst ws) {
                    collectLocConstKeys(ws.target(), existing, delta);
                    collectExprConstKeys(ws.value(), existing, delta);
                } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                    for (Expr a : ii.args()) {
                        collectExprConstKeys(a, existing, delta);
                    }
                } else if (inst instanceof LoweredInst.StoreCommit sc) {
                    if (sc.promotedIdx() < 0) {
                        addConstKey(sc.sink(), existing, delta);
                        addConstKey(sc.numericType(), existing, delta);
                    }
                } else if (inst instanceof LoweredInst.CondBranch cb) {
                    collectExprConstKeys(cb.cond(), existing, delta);
                } else if (inst instanceof LoweredInst.SwitchInst sw) {
                    collectExprConstKeys(sw.scrutinee(), existing, delta);
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    if (flb.relation() != null) addConstKey(flb.relation(), existing, delta);
                    if (flb.selector() != null) addConstKey(flb.selector(), existing, delta);
                } else if (inst instanceof LoweredInst.CallInst ci) {
                    addConstKey(ci.target(), existing, delta);
                    addConstKey(new CallSiteMarker(ci.target()), existing, delta);
                    if (ci.macroDesc() != null) addConstKey(ci.macroDesc(), existing, delta);
                    if (ci.prepackedStaticMacroArgs() != null) nonDedup++;
                    if (ci.target() instanceof Callee.DynamicTarget) nonDedup++;
                    for (Expr a : ci.args()) {
                        collectExprConstKeys(a, existing, delta);
                    }
                } else if (inst instanceof LoweredInst.ReturnInst ri) {
                    collectExprConstKeys(ri.value(), existing, delta);
                } else if (inst instanceof LoweredInst.WriteLastResult wlr) {
                    collectExprConstKeys(wlr.success(), existing, delta);
                    collectExprConstKeys(wlr.result(), existing, delta);
                }
            }
        }
        return nonDedup;
    }

    private static void addConstKey(Object key, Set<Object> existing, Set<Object> delta) {
        if (key != null && !existing.contains(key)) {
            delta.add(key);
        }
    }

    private static void collectScoreSlotConstKey(ScoreSlot slot, Set<Object> existing, Set<Object> delta) {
        if (slot == null) return;
        if (slot.holder() instanceof ScoreHolder.Named named) {
            addConstKey(new NamedScoreKey(named.name(), slot.objective()), existing, delta);
        } else {
            addConstKey(slot, existing, delta);
        }
    }

    private static void collectLocConstKeys(StateLoc loc, Set<Object> existing, Set<Object> delta) {
        if (loc instanceof StateLoc.Score sc) {
            collectScoreSlotConstKey(sc.slot(), existing, delta);
        } else if (loc instanceof StateLoc.Storage st) {
            addConstKey(st.ns(), existing, delta);
            addConstKey(st.path(), existing, delta);
        } else if (loc instanceof StateLoc.EntityField ef) {
            addConstKey(ef.entity(), existing, delta);
            addConstKey(ef.field(), existing, delta);
        } else if (loc instanceof StateLoc.EntityTag et) {
            addConstKey(et.entity(), existing, delta);
        } else if (loc instanceof StateLoc.EntityPath ep) {
            addConstKey(ep.entity(), existing, delta);
            addConstKey(ep.path(), existing, delta);
        } else if (loc instanceof StateLoc.BlockPath bp) {
            addConstKey(bp.pos(), existing, delta);
            addConstKey(bp.path(), existing, delta);
        }
    }

    private static void collectExprConstKeys(Expr e, Set<Object> existing, Set<Object> delta) {
        if (e == null) return;
        if (e instanceof Expr.Const con) {
            Object v = con.value();
            if (v != null
                    && !(v instanceof String)
                    && !(v instanceof Integer)
                    && !(v instanceof Boolean)
                    && !(v instanceof Double)
                    && !(v instanceof Float)) {
                addConstKey(v, existing, delta);
            }
        } else if (e instanceof Expr.Load ld) {
            collectLocConstKeys(ld.loc(), existing, delta);
        } else if (e instanceof Expr.HasState hs) {
            collectLocConstKeys(hs.loc(), existing, delta);
        } else if (e instanceof Expr.Unary u) {
            collectExprConstKeys(u.operand(), existing, delta);
        } else if (e instanceof Expr.Binary b) {
            collectExprConstKeys(b.lhs(), existing, delta);
            collectExprConstKeys(b.rhs(), existing, delta);
        } else if (e instanceof Expr.InRange ir) {
            collectExprConstKeys(ir.value(), existing, delta);
            addConstKey(ir.range(), existing, delta);
        } else if (e instanceof Expr.LocalDir ld) {
            collectExprConstKeys(ld.yaw(), existing, delta);
            collectExprConstKeys(ld.pitch(), existing, delta);
            collectExprConstKeys(ld.lx(), existing, delta);
            collectExprConstKeys(ld.ly(), existing, delta);
            collectExprConstKeys(ld.lz(), existing, delta);
        } else if (e instanceof Expr.Vec3 v) {
            collectExprConstKeys(v.x(), existing, delta);
            collectExprConstKeys(v.y(), existing, delta);
            collectExprConstKeys(v.z(), existing, delta);
        } else if (e instanceof Expr.NbtTemplate nt) {
            addConstKey(nt.template(), existing, delta);
        } else if (e instanceof Expr.Query q) {
            for (Expr a : q.args()) {
                collectExprConstKeys(a, existing, delta);
            }
        }
    }
}
