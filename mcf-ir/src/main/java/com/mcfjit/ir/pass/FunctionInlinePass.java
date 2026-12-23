package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.CallGraph;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.RegionFlowUtils;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Stateless, thread-safe Layer-1 small-function inlining pass ({@code FunctionInline}).
 * <p>
 * Runs right after {@link TagDevirtualizePass} (so devirtualized single-target {@code #tag}
 * calls become eligible) and before {@link SelectorCanonicalizePass}, {@link Mem2RegAndDsePass},
 * {@link SwitchFormationPass}, {@link TailRecToLoopPass}, {@link ForEachFusionPass},
 * {@link RedundantFenceElimPass}, and {@link LicmPass}.
 * <p>
 * Soundness guarantees:
 * <ul>
 *   <li>Skipped completely when {@code strictQuota == true} to preserve exact vanilla
 *       {@code maxCommandChainLength} accounting for every {@code function} dispatch.</li>
 *   <li>Only inlines {@link IrOp.Call} targeting {@link Callee.Direct} with empty {@code args}
 *       into a {@link FunctionKind#PLAIN} callee with empty {@code params}.</li>
 *   <li>Never inlines inside {@link IrOp.CaptureResult} or {@link IrOp.Return} ({@code isRunWrapper = true})
 *       because MC 1.20.3+ result/success capture observes ONLY explicit callee {@code /return} values,
 *       not intermediate commands inside the callee.</li>
 *   <li>Never inlines recursive callees (direct self-recursion or mutual recursion cycles in
 *       {@link CallGraph}), plus enforces an active {@code inliningStack} cycle guard and bounded
 *       {@code maxInlineDepth}, callee op budget, and caller growth/hard-cap budgets.</li>
 *   <li>Verifies exact 5D {@link StateLoc.Ctx} isolation: rejects any callee with unrestored
 *       {@link StateLoc.Ctx} mutations at normal exit or at any {@link IrOp.Return}.</li>
 *   <li>Safely lowers top-level/guarded {@link IrOp.Return} (outside {@link IrOp.Loop},
 *       {@link IrOp.ForEachEntity}, {@link IrOp.CaptureResult}, and {@link IrOp.Return#runBody()})
 *       by dropping a pure trailing return or wrapping early-exit callees in a single-shot
 *       {@link IrOp.Loop} whose {@code Return} ops rewrite to {@link IrOp.LoopControl} ({@code BREAK}).</li>
 *   <li>Exhaustively alpha-renames ALL local IDs (including {@link IrOp.ForEachEntity#elemLocal()},
 *       {@link IrOp.Intrinsic#dstLocal()}, {@link StateLoc.Local}, and {@link EntityRef.EntityLocal})
 *       and copies/remaps {@link ConstPool} entries without clobbering caller {@code constId}s.</li>
 * </ul>
 */
public final class FunctionInlinePass implements IrPass {

    public static final int DEFAULT_MAX_INLINE_DEPTH = 3;
    public static final int DEFAULT_MAX_CALLEE_OPS = 28;
    public static final int DEFAULT_MAX_SINGLE_SITE_CALLEE_OPS = 48;
    public static final int DEFAULT_MAX_CALLER_OPS = 256;
    public static final int DEFAULT_MAX_CALLER_GROWTH = 128;
    public static final int DEFAULT_MAX_CALLER_HARD_CAP = 512;

    /**
     * C2-friendly single-method bytecode budgets (well below {@code McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES}
     * = 5,500 B and HotSpot C2 {@code HugeMethodLimit} = 8,000 B) so inlining never bloats a compact
     * single-method caller into an outlined multi-region spill-array CFG.
     */
    public static final int DEFAULT_MAX_CALLER_BYTES = 4200;
    public static final int DEFAULT_MAX_CALLEE_BYTES = 1200;
    public static final int DEFAULT_MAX_SINGLE_SITE_CALLEE_BYTES = 2200;
    private static final int CALL_SITE_OVERHEAD_BYTES = 70;
    private static final int EARLY_RETURN_WRAPPER_BYTES = 90;

    private final boolean strictQuota;
    private final int maxInlineDepth;
    private final int maxCalleeOps;
    private final int maxSingleSiteCalleeOps;
    private final int maxCallerOps;
    private final int maxCallerGrowth;
    private final int maxCallerHardCap;
    private final int maxCallerBytes;
    private final int maxCalleeBytes;
    private final int maxSingleSiteCalleeBytes;

    public FunctionInlinePass() {
        this(false);
    }

    public FunctionInlinePass(boolean strictQuota) {
        this(
                strictQuota,
                DEFAULT_MAX_INLINE_DEPTH,
                DEFAULT_MAX_CALLEE_OPS,
                DEFAULT_MAX_SINGLE_SITE_CALLEE_OPS,
                DEFAULT_MAX_CALLER_OPS,
                DEFAULT_MAX_CALLER_GROWTH,
                DEFAULT_MAX_CALLER_HARD_CAP
        );
    }

    public FunctionInlinePass(
            boolean strictQuota,
            int maxInlineDepth,
            int maxCalleeOps,
            int maxSingleSiteCalleeOps,
            int maxCallerOps,
            int maxCallerGrowth,
            int maxCallerHardCap
    ) {
        this(
                strictQuota,
                maxInlineDepth,
                maxCalleeOps,
                maxSingleSiteCalleeOps,
                maxCallerOps,
                maxCallerGrowth,
                maxCallerHardCap,
                DEFAULT_MAX_CALLER_BYTES,
                DEFAULT_MAX_CALLEE_BYTES,
                DEFAULT_MAX_SINGLE_SITE_CALLEE_BYTES
        );
    }

    public FunctionInlinePass(
            boolean strictQuota,
            int maxInlineDepth,
            int maxCalleeOps,
            int maxSingleSiteCalleeOps,
            int maxCallerOps,
            int maxCallerGrowth,
            int maxCallerHardCap,
            int maxCallerBytes,
            int maxCalleeBytes,
            int maxSingleSiteCalleeBytes
    ) {
        this.strictQuota = strictQuota;
        this.maxInlineDepth = Math.max(0, maxInlineDepth);
        this.maxCalleeOps = Math.max(0, maxCalleeOps);
        this.maxSingleSiteCalleeOps = Math.max(this.maxCalleeOps, maxSingleSiteCalleeOps);
        this.maxCallerOps = Math.max(0, maxCallerOps);
        this.maxCallerGrowth = Math.max(0, maxCallerGrowth);
        this.maxCallerHardCap = Math.max(this.maxCallerOps, maxCallerHardCap);
        this.maxCallerBytes = Math.max(0, maxCallerBytes);
        this.maxCalleeBytes = Math.max(0, maxCalleeBytes);
        this.maxSingleSiteCalleeBytes = Math.max(this.maxCalleeBytes, maxSingleSiteCalleeBytes);
    }

    public boolean isStrictQuota() {
        return strictQuota;
    }

    @Override
    public String name() {
        return "FunctionInline";
    }

    @Override
    public IrPack run(IrPack pack) {
        return run(pack, null);
    }

    @Override
    public IrPack run(IrPack pack, AnalysisManager analyses) {
        return runOnFunction(pack, null, analyses);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (strictQuota || maxInlineDepth <= 0 || pack == null) {
            return pack;
        }
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (!isEligibleCaller(fn)) return pack;
            SharedCache shared = new SharedCache(pack, analyses);
            IrFunction inlined = inlineFunction(fn, shared);
            if (inlined == fn) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, inlined);
            return pack.withFunctions(out);
        }

        SharedCache shared = null;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (!isEligibleCaller(fn)) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (shared == null) {
                shared = new SharedCache(pack, analyses);
            }
            IrFunction inlined = inlineFunction(fn, shared);
            if (inlined != fn) {
                anyChanged = true;
            }
            out.put(e.getKey(), inlined);
        }
        return anyChanged ? pack.withFunctions(out) : pack;
    }

    private boolean isEligibleCaller(IrFunction fn) {
        if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO) return false;
        return containsDirectZeroArgCall(fn.body());
    }

    private IrFunction inlineFunction(IrFunction caller, SharedCache shared) {
        int origCallerOps = caller.totalOpCount();
        int origCallerBytes = estimateRegionBytes(caller.body());
        if (origCallerOps >= maxCallerHardCap || origCallerBytes >= maxCallerBytes) {
            return caller;
        }
        int callerMaxOps = Math.min(maxCallerHardCap, Math.max(maxCallerOps, origCallerOps + maxCallerGrowth));
        Map<ResourceId, Integer> callerDirectCounts = countDirectCalls(caller.body());
        int nextLocalId = maxLocalIdIncludingUses(caller.body()) + 1;

        InlineContext ctx = new InlineContext(
                caller, shared, callerDirectCounts, callerMaxOps, origCallerOps, maxCallerBytes, origCallerBytes, nextLocalId);
        Set<ResourceId> inliningStack = new HashSet<>();
        inliningStack.add(caller.id());

        Region result = inlineRegion(caller.body(), 0, false, inliningStack, ctx);
        if (!ctx.changed) {
            return caller;
        }
        if (ctx.poolBuilder != null) {
            return caller.withBodyAndPool(result, ctx.poolBuilder.build());
        }
        return caller.withBody(result);
    }

    private Region inlineRegion(
            Region region,
            int inlineDepth,
            boolean insideResultCapture,
            Set<ResourceId> inliningStack,
            InlineContext ctx
    ) {
        List<IrOp> origOps = region.ops();
        if (origOps.isEmpty()) return region;

        List<IrOp> out = null;
        for (int i = 0; i < origOps.size(); i++) {
            IrOp op = origOps.get(i);
            if (op instanceof IrOp.Call call) {
                List<IrOp> inlined = null;
                if (!insideResultCapture
                        && inlineDepth < maxInlineDepth
                        && call.args().isEmpty()
                        && call.target() instanceof Callee.Direct direct) {
                    inlined = tryInlineCall(call, direct.target(), inlineDepth, inliningStack, ctx);
                }
                if (inlined != null) {
                    if (out == null) {
                        out = new ArrayList<>(origOps.size() + inlined.size());
                        for (int j = 0; j < i; j++) out.add(origOps.get(j));
                    }
                    out.addAll(inlined);
                    ctx.changed = true;
                    continue;
                }
                if (out != null) out.add(op);
                continue;
            }

            IrOp transformed;
            if (op instanceof IrOp.CaptureResult cr) {
                Region newBody = inlineRegion(cr.body(), inlineDepth, true, inliningStack, ctx);
                transformed = newBody == cr.body()
                        ? cr
                        : new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), newBody, cr.sourceLine());
            } else if (op instanceof IrOp.Return r) {
                if (r.isRunWrapper()) {
                    Region newRun = inlineRegion(r.runBody(), inlineDepth, true, inliningStack, ctx);
                    transformed = newRun == r.runBody()
                            ? r
                            : new IrOp.Return(r.value(), r.isFail(), true, newRun, r.sourceLine());
                } else {
                    transformed = r;
                }
            } else {
                transformed = op.mapRegions(child -> inlineRegion(child, inlineDepth, insideResultCapture, inliningStack, ctx));
            }

            if (transformed != op) {
                if (out == null) {
                    out = new ArrayList<>(origOps.size());
                    for (int j = 0; j < i; j++) out.add(origOps.get(j));
                }
                out.add(transformed);
            } else if (out != null) {
                out.add(op);
            }
        }
        return out == null ? region : new Region(out);
    }

    private List<IrOp> tryInlineCall(
            IrOp.Call call,
            ResourceId targetId,
            int inlineDepth,
            Set<ResourceId> inliningStack,
            InlineContext ctx
    ) {
        if (inliningStack.contains(targetId)) {
            return null;
        }
        IrFunction callee = ctx.shared.pack.function(targetId);
        if (callee == null
                || callee.kind() != FunctionKind.PLAIN
                || !callee.params().isEmpty()
                || callee.isHybridMacro()) {
            return null;
        }
        // Skip callees participating in direct or mutual recursion cycles so TailRecToLoopPass
        // and stack-depth guards stay intact and recursion never unrolls unexpectedly.
        if (ctx.shared.isRecursive(targetId)) {
            return null;
        }

        CalleeInfo info = ctx.shared.calleeInfo(callee);
        if (!info.safety().isSafe()) {
            return null;
        }

        boolean singleSiteBonus = inlineDepth == 0
                && ctx.callerDirectCounts.getOrDefault(targetId, 0) == 1
                && !info.containsLoop();
        int calleeLimit = singleSiteBonus ? maxSingleSiteCalleeOps : maxCalleeOps;
        if (info.opCount() > calleeLimit) {
            return null;
        }
        int calleeByteLimit = singleSiteBonus ? maxSingleSiteCalleeBytes : maxCalleeBytes;
        if (info.estimatedBytes() > calleeByteLimit) {
            return null;
        }

        int wrapperOverhead = info.safety().returnKind() == ReturnKind.EARLY_SAFE ? 2 : 0;
        int estimatedDelta = (info.opCount() + wrapperOverhead) - 1;
        if (ctx.currentCallerOps + estimatedDelta > ctx.callerMaxOps) {
            return null;
        }
        int wrapperByteOverhead = info.safety().returnKind() == ReturnKind.EARLY_SAFE ? EARLY_RETURN_WRAPPER_BYTES : 0;
        int estimatedByteDelta = Math.max(0, (info.estimatedBytes() + wrapperByteOverhead) - CALL_SITE_OVERHEAD_BYTES);
        if (ctx.currentCallerBytes + estimatedByteDelta > ctx.callerMaxBytes) {
            return null;
        }

        // Copy & remap ConstPool entries lazily, preserving all existing caller constIds 1-to-1.
        int[] constIdMap = copyCalleeConstPool(callee.constPool(), ctx);

        // Alpha-rename ALL local IDs in callee (including ForEachEntity.elemLocal & Intrinsic.dstLocal)
        // and remap any ConstPool references in a single exhaustive O(N) pass.
        int localOffset = ctx.nextLocalId;
        if (info.maxLocalId() >= 0) {
            ctx.nextLocalId = localOffset + info.maxLocalId() + 1;
        }
        Region remapped = (info.maxLocalId() >= 0 && localOffset != 0) || constIdMap != null
                ? remapRegion(callee.body(), localOffset, constIdMap)
                : callee.body();

        ReturnKind rk = info.safety().returnKind();
        if (rk == ReturnKind.NONE) {
            int addedOps = remapped.totalOpCount();
            if (ctx.currentCallerOps + (addedOps - 1) > ctx.callerMaxOps) {
                return null;
            }
            ctx.currentCallerOps += (addedOps - 1);
            ctx.currentCallerBytes += estimatedByteDelta;
            inliningStack.add(targetId);
            try {
                Region expanded = inlineRegion(remapped, inlineDepth + 1, false, inliningStack, ctx);
                return expanded.ops();
            } finally {
                inliningStack.remove(targetId);
            }
        }

        if (rk == ReturnKind.TRAILING_ONLY) {
            List<IrOp> rawOps = remapped.ops();
            int lastIdx = rawOps.size() - 1;
            IrOp.Return ret = (IrOp.Return) rawOps.get(lastIdx);
            List<IrOp> stripped = new ArrayList<>(rawOps.size());
            for (int i = 0; i < lastIdx; i++) {
                stripped.add(rawOps.get(i));
            }
            if (ret.isRunWrapper()) {
                stripped.addAll(ret.runBody().ops());
            }
            Region strippedRegion = new Region(stripped);
            int addedOps = strippedRegion.totalOpCount();
            if (ctx.currentCallerOps + (addedOps - 1) > ctx.callerMaxOps) {
                return null;
            }
            ctx.currentCallerOps += (addedOps - 1);
            ctx.currentCallerBytes += estimatedByteDelta;
            inliningStack.add(targetId);
            try {
                Region expanded = inlineRegion(strippedRegion, inlineDepth + 1, false, inliningStack, ctx);
                return expanded.ops();
            } finally {
                inliningStack.remove(targetId);
            }
        }

        // ReturnKind.EARLY_SAFE: rewrite every Return into LoopControl(BREAK) inside a single-shot IrOp.Loop.
        Region rewritten = rewriteReturnsToBreak(remapped);
        List<IrOp> loopOps = new ArrayList<>(rewritten.ops().size() + 1);
        loopOps.addAll(rewritten.ops());
        if (!RegionFlowUtils.regionAlwaysTerminates(rewritten)) {
            loopOps.add(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, call.sourceLine()));
        }
        Region loopBody = new Region(loopOps);
        int wrappedTotalOps = 1 + loopBody.totalOpCount();
        if (ctx.currentCallerOps + (wrappedTotalOps - 1) > ctx.callerMaxOps) {
            return null;
        }
        ctx.currentCallerOps += (wrappedTotalOps - 1);
        ctx.currentCallerBytes += estimatedByteDelta;
        inliningStack.add(targetId);
        try {
            Region expandedBody = inlineRegion(loopBody, inlineDepth + 1, false, inliningStack, ctx);
            return List.of(new IrOp.Loop(expandedBody, 1, true, call.sourceLine()));
        } finally {
            inliningStack.remove(targetId);
        }
    }

    private static int[] copyCalleeConstPool(ConstPool calleePool, InlineContext ctx) {
        if (calleePool == null || calleePool.size() == 0) {
            return null;
        }
        if (ctx.poolBuilder == null) {
            ctx.poolBuilder = ctx.caller.constPool().toBuilder();
        }
        int n = calleePool.size();
        int[] map = new int[n];
        for (int i = 0; i < n; i++) {
            Object entry = calleePool.get(i);
            if (entry == null) {
                map[i] = -1;
            } else if (entry instanceof CommandCacheSlot
                    || entry instanceof PredicateCacheSlot
                    || entry instanceof MacroTemplateSlot) {
                map[i] = ctx.poolBuilder.addUnique(entry);
            } else {
                map[i] = ctx.poolBuilder.add(entry);
            }
        }
        return map;
    }

    // ---- Shared Per-Run Caches & Context ----

    private static final class SharedCache {
        final IrPack pack;
        final CallGraph callGraph;
        final Map<ResourceId, Boolean> recursiveCache = new HashMap<>();
        final Map<ResourceId, CalleeInfo> calleeInfoCache = new HashMap<>();

        SharedCache(IrPack pack, AnalysisManager analyses) {
            this.pack = pack;
            this.callGraph = analyses != null ? analyses.callGraph(pack) : CallGraph.build(pack);
        }

        boolean isRecursive(ResourceId id) {
            Boolean cached = recursiveCache.get(id);
            if (cached != null) return cached;
            // BFS from id's outgoing edges: id is recursive iff id can reach id in >= 1 hops.
            Set<ResourceId> visited = new HashSet<>();
            Deque<ResourceId> queue = new ArrayDeque<>();
            for (ResourceId next : callGraph.calleesOf(id)) {
                if (next.equals(id)) {
                    recursiveCache.put(id, true);
                    return true;
                }
                if (visited.add(next)) {
                    queue.add(next);
                }
            }
            while (!queue.isEmpty()) {
                ResourceId cur = queue.poll();
                for (ResourceId next : callGraph.calleesOf(cur)) {
                    if (next.equals(id)) {
                        recursiveCache.put(id, true);
                        return true;
                    }
                    if (visited.add(next)) {
                        queue.add(next);
                    }
                }
            }
            recursiveCache.put(id, false);
            return false;
        }

        CalleeInfo calleeInfo(IrFunction fn) {
            return calleeInfoCache.computeIfAbsent(fn.id(), ignored -> analyzeCallee(fn));
        }
    }

    private static final class InlineContext {
        final IrFunction caller;
        final SharedCache shared;
        final Map<ResourceId, Integer> callerDirectCounts;
        final int callerMaxOps;
        int currentCallerOps;
        final int callerMaxBytes;
        int currentCallerBytes;
        int nextLocalId;
        ConstPool.Builder poolBuilder;
        boolean changed;

        InlineContext(
                IrFunction caller,
                SharedCache shared,
                Map<ResourceId, Integer> callerDirectCounts,
                int callerMaxOps,
                int origCallerOps,
                int callerMaxBytes,
                int origCallerBytes,
                int nextLocalId
        ) {
            this.caller = caller;
            this.shared = shared;
            this.callerDirectCounts = callerDirectCounts;
            this.callerMaxOps = callerMaxOps;
            this.currentCallerOps = origCallerOps;
            this.callerMaxBytes = callerMaxBytes;
            this.currentCallerBytes = origCallerBytes;
            this.nextLocalId = nextLocalId;
        }
    }

    private enum ReturnKind {
        NONE,
        TRAILING_ONLY,
        EARLY_SAFE
    }

    private record CalleeSafety(boolean isSafe, ReturnKind returnKind) {
        static final CalleeSafety UNSAFE = new CalleeSafety(false, ReturnKind.NONE);
    }

    private record CalleeInfo(int opCount, int estimatedBytes, int maxLocalId, boolean containsLoop, CalleeSafety safety) {}

    // ---- Callee Analysis: Ctx Isolation, Bytecode Size Estimation & Return Safety ----

    private static CalleeInfo analyzeCallee(IrFunction fn) {
        Region body = fn.body();
        int opCount = body.totalOpCount();
        int estBytes = estimateRegionBytes(body);
        int maxLocal = maxLocalIdIncludingUses(body);
        boolean hasLoop = containsLoop(body);
        CalleeSafety safety = analyzeSafety(body);
        return new CalleeInfo(opCount, estBytes, maxLocal, hasLoop, safety);
    }

    /**
     * Lightweight O(AST) estimated JVM bytecode size for Layer-1 IR, calibrated to
     * {@code McfBytecodeCompiler}'s lowered emission so inlining stays strictly inside a
     * single C2-friendly method without accidentally triggering multi-region CFG outlining.
     */
    public static int estimateRegionBytes(Region region) {
        if (region == null || region.isEmpty()) return 0;
        int sum = 0;
        for (IrOp op : region.ops()) {
            sum += estimateOpBytes(op);
        }
        return sum;
    }

    private static int estimateOpBytes(IrOp op) {
        return switch (op) {
            case IrOp.WriteState ws -> {
                int base;
                if (ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx) {
                    base = 18;
                } else if (ws.target() instanceof StateLoc.Score sc) {
                    base = (sc.slot().holder() instanceof ScoreHolder.Named n && !n.isWildcard()) ? 24 : 52;
                } else {
                    base = 64;
                }
                yield base + estimateExprBytes(ws.value());
            }
            case IrOp.Intrinsic intr -> {
                int s = 84;
                for (Expr a : intr.args()) s += estimateExprBytes(a);
                yield s;
            }
            case IrOp.Call c -> {
                int s = CALL_SITE_OVERHEAD_BYTES + c.args().size() * 24;
                for (Expr a : c.args()) s += estimateExprBytes(a);
                yield s;
            }
            case IrOp.If g -> {
                int s = (g.countsQuota() ? 64 : 40) + estimateExprBytes(g.cond());
                s += estimateRegionBytes(g.thenBody());
                s += estimateRegionBytes(g.elseBody());
                yield s;
            }
            case IrOp.Switch sw -> {
                int s = 48 + sw.cases().size() * 16 + estimateExprBytes(sw.scrutinee());
                for (IrOp.SwitchCase sc : sw.cases()) s += estimateRegionBytes(sc.body());
                s += estimateRegionBytes(sw.defaultBody());
                yield s;
            }
            case IrOp.ForEachEntity f -> 160 + estimateRegionBytes(f.body());
            case IrOp.Loop l -> 72 + estimateRegionBytes(l.body());
            case IrOp.CaptureResult cr -> 90 + estimateRegionBytes(cr.body());
            case IrOp.Return r -> 44 + estimateExprBytes(r.value()) + (r.isRunWrapper() ? estimateRegionBytes(r.runBody()) : 0);
            case IrOp.LoopControl ignored -> 28;
        };
    }

    private static int estimateExprBytes(Expr expr) {
        if (expr == null) return 0;
        return switch (expr) {
            case Expr.Const ignored -> 4;
            case Expr.MacroArg ignored -> 12;
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Local || ld.loc() instanceof StateLoc.Ctx) yield 8;
                if (ld.loc() instanceof StateLoc.Score sc) {
                    yield (sc.slot().holder() instanceof ScoreHolder.Named n && !n.isWildcard()) ? 10 : 38;
                }
                yield 48;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc
                        && sc.slot().holder() instanceof ScoreHolder.Named n && !n.isWildcard()) {
                    yield 18;
                }
                yield 44;
            }
            case Expr.Unary u -> 8 + estimateExprBytes(u.operand());
            case Expr.Binary b -> 10 + estimateExprBytes(b.lhs()) + estimateExprBytes(b.rhs());
            case Expr.InRange ir -> 22 + estimateExprBytes(ir.value());
            case Expr.LocalDir ld -> 64 + estimateExprBytes(ld.yaw()) + estimateExprBytes(ld.pitch())
                    + estimateExprBytes(ld.lx()) + estimateExprBytes(ld.ly()) + estimateExprBytes(ld.lz());
            case Expr.Vec3 v -> 18 + estimateExprBytes(v.x()) + estimateExprBytes(v.y()) + estimateExprBytes(v.z());
            case Expr.NbtTemplate ignored -> 52;
            case Expr.Query q -> {
                int s = 56;
                for (Expr a : q.args()) s += estimateExprBytes(a);
                yield s;
            }
        };
    }

    private static CalleeSafety analyzeSafety(Region body) {
        SafetyAcc acc = new SafetyAcc();
        Map<Integer, StateLoc.CtxSlot> cleanSavedLocals = new HashMap<>();
        EnumSet<StateLoc.CtxSlot> dirtyCtx = EnumSet.noneOf(StateLoc.CtxSlot.class);

        RegionCtxOutcome outcome = checkRegionSafety(body, false, 0, cleanSavedLocals, dirtyCtx, null, acc);
        if (acc.unsafe) {
            return CalleeSafety.UNSAFE;
        }
        // If normal fallthrough can exit with any unrestored Ctx slot, reject inlining!
        if (!outcome.alwaysExits() && !outcome.dirtyCtx().isEmpty()) {
            return CalleeSafety.UNSAFE;
        }
        if (acc.returnCount == 0) {
            return new CalleeSafety(true, ReturnKind.NONE);
        }
        List<IrOp> topOps = body.ops();
        if (acc.returnCount == 1
                && !topOps.isEmpty()
                && acc.firstReturnOp == topOps.get(topOps.size() - 1)) {
            return new CalleeSafety(true, ReturnKind.TRAILING_ONLY);
        }
        return new CalleeSafety(true, ReturnKind.EARLY_SAFE);
    }

    private static final class SafetyAcc {
        boolean unsafe;
        int returnCount;
        IrOp.Return firstReturnOp;
    }

    private record RegionCtxOutcome(
            boolean alwaysExits,
            EnumSet<StateLoc.CtxSlot> dirtyCtx,
            Map<Integer, StateLoc.CtxSlot> cleanSavedLocals
    ) {}

    /**
     * Verifies 100% exact 5D {@link StateLoc.Ctx} isolation and {@link IrOp.Return} legality
     * along every path through {@code region}.
     * <ul>
     *   <li>{@code cleanSavedLocals} tracks locals guaranteed to hold the exact function-entry
     *       value of a {@link StateLoc.CtxSlot} (captured while that slot was NOT dirty and
     *       never subsequently overwritten).</li>
     *   <li>{@code dirtyCtx} tracks {@link StateLoc.CtxSlot}s modified relative to function entry
     *       and not yet restored from a clean saved local.</li>
     *   <li>Any {@link IrOp.Return} occurring inside a non-breakable scope ({@link IrOp.Loop},
     *       {@link IrOp.ForEachEntity}, {@link IrOp.CaptureResult}, or {@link IrOp.Return#runBody()}),
     *       or while {@code dirtyCtx} is non-empty, or with a side-effecting value expression,
     *       immediately marks the callee unsafe.</li>
     * </ul>
     */
    private static RegionCtxOutcome checkRegionSafety(
            Region region,
            boolean insideNonBreakableScope,
            int loopDepth,
            Map<Integer, StateLoc.CtxSlot> entryCleanSaved,
            EnumSet<StateLoc.CtxSlot> entryDirtyCtx,
            EnumSet<StateLoc.CtxSlot> enclosingLoopEscapeDirty,
            SafetyAcc acc
    ) {
        Map<Integer, StateLoc.CtxSlot> cleanSaved = new HashMap<>(entryCleanSaved);
        EnumSet<StateLoc.CtxSlot> dirty = EnumSet.copyOf(entryDirtyCtx);

        for (IrOp op : region.ops()) {
            if (acc.unsafe) {
                return new RegionCtxOutcome(true, dirty, cleanSaved);
            }
            switch (op) {
                case IrOp.WriteState ws -> {
                    if (ws.target() instanceof StateLoc.Local l) {
                        cleanSaved.remove(l.id());
                        if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                            StateLoc.CtxSlot slot = normalizeCtxSlot(c.slot());
                            if (!dirty.contains(slot)) {
                                cleanSaved.put(l.id(), slot);
                            }
                        }
                    } else if (ws.target() instanceof StateLoc.Ctx c) {
                        StateLoc.CtxSlot slot = normalizeCtxSlot(c.slot());
                        if (ws.value() instanceof Expr.Load ld
                                && ld.loc() instanceof StateLoc.Local l
                                && cleanSaved.get(l.id()) == slot) {
                            dirty.remove(slot);
                        } else {
                            dirty.add(slot);
                        }
                    }
                }
                case IrOp.Intrinsic intr -> {
                    OpDesc desc = intr.desc();
                    EffectSummary eff = desc.computeEffect(intr.args(), null);
                    if (desc.equals(OpRegistry.OPAQUE_ACTION)
                            || desc.equals(OpRegistry.VANILLA_ACTION_CMD)
                            || desc.equals(OpRegistry.MACRO_TEMPLATE_LINE)
                            || desc.equals(OpRegistry.TEMPLATE_ACTION_CMD)
                            || eff.opaqueWorldBarrier()
                            || eff.mayReturn()) {
                        acc.unsafe = true;
                        return new RegionCtxOutcome(true, dirty, cleanSaved);
                    }
                    if (intr.dstLocal() >= 0) {
                        cleanSaved.remove(intr.dstLocal());
                    }
                }
                case IrOp.Call ignored -> {}
                case IrOp.LoopControl lc -> {
                    if (loopDepth <= 0) {
                        acc.unsafe = true;
                        return new RegionCtxOutcome(true, dirty, cleanSaved);
                    }
                    if (enclosingLoopEscapeDirty != null) {
                        enclosingLoopEscapeDirty.addAll(dirty);
                    }
                    return new RegionCtxOutcome(true, dirty, cleanSaved);
                }
                case IrOp.Return r -> {
                    if (insideNonBreakableScope || !dirty.isEmpty()) {
                        acc.unsafe = true;
                        return new RegionCtxOutcome(true, dirty, cleanSaved);
                    }
                    if (r.value() != null && Expr.mayHaveSideEffects(r.value())) {
                        acc.unsafe = true;
                        return new RegionCtxOutcome(true, dirty, cleanSaved);
                    }
                    acc.returnCount++;
                    if (acc.firstReturnOp == null) {
                        acc.firstReturnOp = r;
                    }
                    if (r.isRunWrapper()) {
                        // runBody must itself contain NO Return, NO stray LoopControl, leave Ctx balanced,
                        // AND contain no tag/dynamic function call (inlining strips Return(isRunWrapper=true),
                        // which would lose Vanilla queueFunctionsAsReturn short-circuiting on #tag members!).
                        if (containsTagOrDynamicFunctionCall(r.runBody())) {
                            acc.unsafe = true;
                            return new RegionCtxOutcome(true, dirty, cleanSaved);
                        }
                        SafetyAcc runAcc = new SafetyAcc();
                        RegionCtxOutcome runOut = checkRegionSafety(
                                r.runBody(), true, 0,
                                new HashMap<>(), EnumSet.noneOf(StateLoc.CtxSlot.class), null, runAcc);
                        if (runAcc.unsafe || runAcc.returnCount > 0 || !runOut.dirtyCtx().isEmpty()) {
                            acc.unsafe = true;
                            return new RegionCtxOutcome(true, dirty, cleanSaved);
                        }
                    }
                    // Subsequent ops in this region are unreachable after Return
                    return new RegionCtxOutcome(true, dirty, cleanSaved);
                }
                case IrOp.If g -> {
                    RegionCtxOutcome thenOut = checkRegionSafety(
                            g.thenBody(), insideNonBreakableScope, loopDepth, cleanSaved, dirty, enclosingLoopEscapeDirty, acc);
                    RegionCtxOutcome elseOut = g.elseBody().isEmpty()
                            ? new RegionCtxOutcome(false, EnumSet.copyOf(dirty), new HashMap<>(cleanSaved))
                            : checkRegionSafety(
                                    g.elseBody(), insideNonBreakableScope, loopDepth, cleanSaved, dirty, enclosingLoopEscapeDirty, acc);
                    if (acc.unsafe) return new RegionCtxOutcome(true, dirty, cleanSaved);
                    if (thenOut.alwaysExits() && elseOut.alwaysExits()) {
                        return new RegionCtxOutcome(true, dirty, cleanSaved);
                    } else if (thenOut.alwaysExits()) {
                        dirty = elseOut.dirtyCtx();
                        cleanSaved = elseOut.cleanSavedLocals();
                    } else if (elseOut.alwaysExits()) {
                        dirty = thenOut.dirtyCtx();
                        cleanSaved = thenOut.cleanSavedLocals();
                    } else {
                        dirty = unionCtx(thenOut.dirtyCtx(), elseOut.dirtyCtx());
                        cleanSaved = intersectCleanSaved(thenOut.cleanSavedLocals(), elseOut.cleanSavedLocals());
                    }
                }
                case IrOp.Switch sw -> {
                    boolean allExit = true;
                    EnumSet<StateLoc.CtxSlot> mergedDirty = EnumSet.noneOf(StateLoc.CtxSlot.class);
                    Map<Integer, StateLoc.CtxSlot> mergedClean = null;
                    for (IrOp.SwitchCase sc : sw.cases()) {
                        RegionCtxOutcome cOut = checkRegionSafety(
                                sc.body(), insideNonBreakableScope, loopDepth, cleanSaved, dirty, enclosingLoopEscapeDirty, acc);
                        if (acc.unsafe) return new RegionCtxOutcome(true, dirty, cleanSaved);
                        if (!cOut.alwaysExits()) {
                            allExit = false;
                            mergedDirty.addAll(cOut.dirtyCtx());
                            mergedClean = mergedClean == null
                                    ? new HashMap<>(cOut.cleanSavedLocals())
                                    : intersectCleanSaved(mergedClean, cOut.cleanSavedLocals());
                        }
                    }
                    RegionCtxOutcome dOut = sw.defaultBody().isEmpty()
                            ? new RegionCtxOutcome(false, EnumSet.copyOf(dirty), new HashMap<>(cleanSaved))
                            : checkRegionSafety(
                                    sw.defaultBody(), insideNonBreakableScope, loopDepth, cleanSaved, dirty, enclosingLoopEscapeDirty, acc);
                    if (acc.unsafe) return new RegionCtxOutcome(true, dirty, cleanSaved);
                    if (!dOut.alwaysExits()) {
                        allExit = false;
                        mergedDirty.addAll(dOut.dirtyCtx());
                        mergedClean = mergedClean == null
                                ? new HashMap<>(dOut.cleanSavedLocals())
                                : intersectCleanSaved(mergedClean, dOut.cleanSavedLocals());
                    }
                    if (allExit) {
                        return new RegionCtxOutcome(true, dirty, cleanSaved);
                    }
                    dirty = mergedDirty;
                    cleanSaved = mergedClean != null ? mergedClean : new HashMap<>();
                }
                case IrOp.Loop l -> {
                    // Pre-invalidate any local written anywhere in the loop body BEFORE analyzing the body,
                    // so a saved Ctx local mutated before CONTINUE cannot falsely appear clean on subsequent iterations!
                    Set<Integer> writtenLocals = collectWrittenLocals(l.body());
                    cleanSaved.keySet().removeAll(writtenLocals);
                    // Reject any Return inside an inner Loop (LoopControl(BREAK) would target the inner Loop!)
                    EnumSet<StateLoc.CtxSlot> escapeDirty = EnumSet.noneOf(StateLoc.CtxSlot.class);
                    RegionCtxOutcome bodyOut = checkRegionSafety(
                            l.body(), true, loopDepth + 1, cleanSaved, dirty, escapeDirty, acc);
                    if (acc.unsafe) return new RegionCtxOutcome(true, dirty, cleanSaved);
                    EnumSet<StateLoc.CtxSlot> nextDirty = EnumSet.copyOf(dirty);
                    nextDirty.addAll(escapeDirty);
                    if (!bodyOut.alwaysExits()) {
                        nextDirty.addAll(bodyOut.dirtyCtx());
                    }
                    dirty = nextDirty;
                }
                case IrOp.ForEachEntity f -> {
                    // Pre-invalidate locals written inside the ForEachEntity body (including elemLocal)
                    // BEFORE checking the body, since iterations share StateLoc.Local!
                    cleanSaved.remove(f.elemLocal());
                    cleanSaved.keySet().removeAll(collectWrittenLocals(f.body()));
                    // ForEachEntity automatically saves/restores ALL mutated Ctx slots on loop exit,
                    // but a Return inside ForEachEntity CANNOT be lowered to LoopControl(BREAK)!
                    checkRegionSafety(f.body(), true, 0, cleanSaved, dirty, null, acc);
                    if (acc.unsafe) return new RegionCtxOutcome(true, dirty, cleanSaved);
                }
                case IrOp.CaptureResult cr -> {
                    // Return inside CaptureResult cannot cross CaptureResult as LoopControl(BREAK).
                    RegionCtxOutcome bodyOut = checkRegionSafety(
                            cr.body(), true, 0, cleanSaved, dirty, null, acc);
                    if (acc.unsafe) return new RegionCtxOutcome(true, dirty, cleanSaved);
                    dirty = bodyOut.dirtyCtx();
                    cleanSaved = bodyOut.cleanSavedLocals();
                }
            }
        }
        return new RegionCtxOutcome(false, dirty, cleanSaved);
    }

    private static StateLoc.CtxSlot normalizeCtxSlot(StateLoc.CtxSlot slot) {
        return slot == StateLoc.CtxSlot.FLAGS ? StateLoc.CtxSlot.ANCHOR : slot;
    }

    private static boolean containsTagOrDynamicFunctionCall(Region region) {
        boolean[] found = {false};
        IrTraversal.forEachOp(region, op -> {
            if (found[0]) return;
            if (op instanceof IrOp.Call c) {
                Callee t = c.target();
                if (t instanceof Callee.Tag || t instanceof Callee.TagMacro || t instanceof Callee.DynamicTarget) {
                    found[0] = true;
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (intr.desc().equals(OpRegistry.FN_INVOKE_RESOLVED)
                        || intr.desc().equals(OpRegistry.FN_INVOKE_RESOLVED_WITH_DATA)) {
                    found[0] = true;
                }
            }
        });
        return found[0];
    }

    private static EnumSet<StateLoc.CtxSlot> unionCtx(
            EnumSet<StateLoc.CtxSlot> a, EnumSet<StateLoc.CtxSlot> b
    ) {
        EnumSet<StateLoc.CtxSlot> out = EnumSet.copyOf(a);
        out.addAll(b);
        return out;
    }

    private static Map<Integer, StateLoc.CtxSlot> intersectCleanSaved(
            Map<Integer, StateLoc.CtxSlot> a, Map<Integer, StateLoc.CtxSlot> b
    ) {
        Map<Integer, StateLoc.CtxSlot> out = new HashMap<>();
        for (var e : a.entrySet()) {
            if (b.get(e.getKey()) == e.getValue()) {
                out.put(e.getKey(), e.getValue());
            }
        }
        return out;
    }

    private static Set<Integer> collectWrittenLocals(Region region) {
        Set<Integer> out = new HashSet<>();
        IrTraversal.forEachOp(region, op -> {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                out.add(l.id());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                out.add(intr.dstLocal());
            } else if (op instanceof IrOp.ForEachEntity f) {
                out.add(f.elemLocal());
            }
        });
        return out;
    }

    // ---- Return-to-BREAK Rewriting for Safe Early-Exit Callees ----

    private static Region rewriteReturnsToBreak(Region region) {
        List<IrOp> ops = region.ops();
        if (ops.isEmpty()) return region;
        List<IrOp> out = new ArrayList<>(ops.size());
        for (IrOp op : ops) {
            if (op instanceof IrOp.Return r) {
                if (r.isRunWrapper()) {
                    out.addAll(r.runBody().ops());
                }
                out.add(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, r.sourceLine()));
                // Any subsequent ops in this region are unreachable after Return
                break;
            }
            IrOp rebuilt;
            if (op instanceof IrOp.If g) {
                rebuilt = new IrOp.If(
                        g.cond(),
                        rewriteReturnsToBreak(g.thenBody()),
                        rewriteReturnsToBreak(g.elseBody()),
                        g.countsQuota(),
                        g.sourceLine());
            } else if (op instanceof IrOp.Switch sw) {
                List<IrOp.SwitchCase> mapped = new ArrayList<>(sw.cases().size());
                for (IrOp.SwitchCase sc : sw.cases()) {
                    mapped.add(new IrOp.SwitchCase(sc.key(), rewriteReturnsToBreak(sc.body())));
                }
                rebuilt = new IrOp.Switch(sw.scrutinee(), mapped, rewriteReturnsToBreak(sw.defaultBody()), sw.sourceLine());
            } else {
                // Loop / ForEachEntity / CaptureResult are already proven Return-free by analyzeSafety!
                rebuilt = op;
            }
            out.add(rebuilt);
            if (RegionFlowUtils.alwaysTerminates(rebuilt)) {
                break;
            }
        }
        return new Region(out);
    }

    // ---- Exhaustive Single-Pass Local Alpha-Renaming & ConstPool Remapping ----

    private static Region remapRegion(Region region, int localOffset, int[] constIdMap) {
        List<IrOp> ops = region.ops();
        if (ops.isEmpty()) return region;
        List<IrOp> out = new ArrayList<>(ops.size());
        boolean changed = false;
        for (IrOp op : ops) {
            IrOp mapped = remapOp(op, localOffset, constIdMap);
            if (mapped != op) changed = true;
            out.add(mapped);
        }
        return changed ? new Region(out) : region;
    }

    private static IrOp remapOp(IrOp op, int localOffset, int[] constIdMap) {
        return switch (op) {
            case IrOp.If g -> {
                Expr nc = remapExpr(g.cond(), localOffset, constIdMap);
                Region nt = remapRegion(g.thenBody(), localOffset, constIdMap);
                Region ne = remapRegion(g.elseBody(), localOffset, constIdMap);
                yield (nc == g.cond() && nt == g.thenBody() && ne == g.elseBody())
                        ? g : new IrOp.If(nc, nt, ne, g.countsQuota(), g.sourceLine());
            }
            case IrOp.Switch sw -> {
                Expr ns = remapExpr(sw.scrutinee(), localOffset, constIdMap);
                boolean ch = ns != sw.scrutinee();
                List<IrOp.SwitchCase> cases = new ArrayList<>(sw.cases().size());
                for (IrOp.SwitchCase sc : sw.cases()) {
                    Region nb = remapRegion(sc.body(), localOffset, constIdMap);
                    if (nb != sc.body()) ch = true;
                    cases.add(nb == sc.body() ? sc : new IrOp.SwitchCase(sc.key(), nb));
                }
                Region nd = remapRegion(sw.defaultBody(), localOffset, constIdMap);
                if (nd != sw.defaultBody()) ch = true;
                yield ch ? new IrOp.Switch(ns, cases, nd, sw.sourceLine()) : sw;
            }
            case IrOp.Loop l -> {
                Region nb = remapRegion(l.body(), localOffset, constIdMap);
                yield nb == l.body() ? l : new IrOp.Loop(nb, l.quotaWeight(), l.propagateReturn(), l.sourceLine());
            }
            case IrOp.LoopControl lc -> lc;
            case IrOp.Return r -> {
                Expr nv = r.value() != null ? remapExpr(r.value(), localOffset, constIdMap) : null;
                Region nr = r.isRunWrapper() ? remapRegion(r.runBody(), localOffset, constIdMap) : r.runBody();
                yield (nv == r.value() && nr == r.runBody())
                        ? r : new IrOp.Return(nv, r.isFail(), r.isRunWrapper(), nr, r.sourceLine());
            }
            case IrOp.ForEachEntity f -> {
                int newElem = f.elemLocal() + localOffset;
                Region nb = remapRegion(f.body(), localOffset, constIdMap);
                yield (newElem == f.elemLocal() && nb == f.body())
                        ? f : new IrOp.ForEachEntity(f.selector(), f.relation(), newElem, nb, f.sourceLine());
            }
            case IrOp.CaptureResult cr -> {
                StateLoc ns = remapLoc(cr.sink(), localOffset);
                Region nb = remapRegion(cr.body(), localOffset, constIdMap);
                yield (ns == cr.sink() && nb == cr.body())
                        ? cr : new IrOp.CaptureResult(cr.mode(), ns, cr.numericType(), cr.scale(), nb, cr.sourceLine());
            }
            case IrOp.WriteState ws -> {
                StateLoc nt = remapLoc(ws.target(), localOffset);
                Expr nv = remapExpr(ws.value(), localOffset, constIdMap);
                yield (nt == ws.target() && nv == ws.value())
                        ? ws : new IrOp.WriteState(nt, nv, ws.countsQuota(), ws.sourceLine(), ws.ensurePresentSrc());
            }
            case IrOp.Call c -> {
                Callee nt = remapCallee(c.target(), localOffset);
                boolean ch = nt != c.target();
                List<Expr> na = new ArrayList<>(c.args().size());
                for (Expr a : c.args()) {
                    Expr ma = remapExpr(a, localOffset, constIdMap);
                    if (ma != a) ch = true;
                    na.add(ma);
                }
                yield ch ? new IrOp.Call(nt, na, c.callSiteId(), c.sourceLine()) : c;
            }
            case IrOp.Intrinsic intr -> {
                int newDst = intr.dstLocal() >= 0 ? intr.dstLocal() + localOffset : -1;
                boolean ch = newDst != intr.dstLocal();
                List<Expr> na = new ArrayList<>(intr.args().size());
                for (Expr a : intr.args()) {
                    Expr ma = remapExpr(a, localOffset, constIdMap);
                    if (ma != a) ch = true;
                    na.add(ma);
                }
                yield ch ? new IrOp.Intrinsic(intr.desc(), na, newDst, intr.sourceLine()) : intr;
            }
        };
    }

    private static StateLoc remapLoc(StateLoc loc, int localOffset) {
        if (loc == null || localOffset == 0) return loc;
        return switch (loc) {
            case StateLoc.Local l -> new StateLoc.Local(l.id() + localOffset, l.type());
            case StateLoc.EntityField ef -> {
                EntityRef nr = remapEntityRef(ef.entity(), localOffset);
                yield nr == ef.entity() ? ef : new StateLoc.EntityField(nr, ef.field());
            }
            case StateLoc.EntityTag et -> {
                EntityRef nr = remapEntityRef(et.entity(), localOffset);
                yield nr == et.entity() ? et : new StateLoc.EntityTag(nr, et.tag());
            }
            case StateLoc.EntityPath ep -> {
                EntityRef nr = remapEntityRef(ep.entity(), localOffset);
                yield nr == ep.entity() ? ep : new StateLoc.EntityPath(nr, ep.path());
            }
            case StateLoc.Ctx ignored -> loc;
            case StateLoc.Score ignored -> loc;
            case StateLoc.Storage ignored -> loc;
            case StateLoc.Block ignored -> loc;
            case StateLoc.BlockPath ignored -> loc;
            case StateLoc.Bossbar ignored -> loc;
        };
    }

    private static EntityRef remapEntityRef(EntityRef ref, int localOffset) {
        if (ref == null || localOffset == 0) return ref;
        return switch (ref) {
            case EntityRef.EntityLocal el -> new EntityRef.EntityLocal(el.localIndex() + localOffset, el.isSelfEntity());
            case EntityRef.Self ignored -> ref;
            case EntityRef.SingleSelector ignored -> ref;
            case EntityRef.MacroEntity ignored -> ref;
        };
    }

    private static Callee remapCallee(Callee callee, int localOffset) {
        if (callee == null || localOffset == 0) return callee;
        return switch (callee) {
            case Callee.Direct ignored -> callee;
            case Callee.Tag ignored -> callee;
            case Callee.TagMacro tm -> {
                if (tm.argEntityTarget() == null) yield tm;
                EntityRef nr = remapEntityRef(tm.argEntityTarget(), localOffset);
                yield nr == tm.argEntityTarget() ? tm
                        : new Callee.TagMacro(tm.tagId(), tm.boundArgNames(),
                                tm.argStorageNs(), tm.argStoragePath(),
                                nr, tm.argEntityPath(),
                                tm.argBlockPos(), tm.argBlockPath());
            }
            case Callee.ParamMacro pm -> {
                if (pm.argEntityTarget() == null) yield pm;
                EntityRef nr = remapEntityRef(pm.argEntityTarget(), localOffset);
                yield nr == pm.argEntityTarget() ? pm
                        : new Callee.ParamMacro(pm.target(), pm.boundArgNames(),
                                pm.argStorageNs(), pm.argStoragePath(),
                                nr, pm.argEntityPath());
            }
            case Callee.DynamicMacro dm -> {
                if (dm.argEntityTarget() == null) yield dm;
                EntityRef nr = remapEntityRef(dm.argEntityTarget(), localOffset);
                yield nr == dm.argEntityTarget() ? dm
                        : new Callee.DynamicMacro(dm.target(), dm.inlineArgNames(),
                                dm.argStorageNs(), dm.argStoragePath(),
                                nr, dm.argEntityPath());
            }
            case Callee.DynamicTarget dt -> {
                if (dt.argEntityTarget() == null) yield dt;
                EntityRef nr = remapEntityRef(dt.argEntityTarget(), localOffset);
                yield nr == dt.argEntityTarget() ? dt
                        : new Callee.DynamicTarget(dt.targetTemplate(), dt.boundArgNames(),
                                dt.argStorageNs(), dt.argStoragePath(),
                                nr, dt.argEntityPath(),
                                dt.argBlockPos(), dt.argBlockPath(),
                                dt.rawFallbackTemplate());
            }
        };
    }

    private static NbtValueExpr remapNbtExpr(NbtValueExpr nbt, int localOffset, int[] constIdMap) {
        if (nbt == null) return null;
        return switch (nbt) {
            case NbtValueExpr.Literal ignored -> nbt;
            case NbtValueExpr.FromStorage ignored -> nbt;
            case NbtValueExpr.FromBlock ignored -> nbt;
            case NbtValueExpr.MacroParam ignored -> nbt;
            case NbtValueExpr.None ignored -> nbt;
            case NbtValueExpr.FromEntity fe -> {
                EntityRef nr = remapEntityRef(fe.target(), localOffset);
                yield nr == fe.target() ? fe : new NbtValueExpr.FromEntity(nr, fe.path());
            }
            case NbtValueExpr.StringSlice ss -> {
                NbtValueExpr src = remapNbtExpr(ss.source(), localOffset, constIdMap);
                Expr st = remapExpr(ss.start(), localOffset, constIdMap);
                Expr en = remapExpr(ss.end(), localOffset, constIdMap);
                yield (src == ss.source() && st == ss.start() && en == ss.end())
                        ? ss : new NbtValueExpr.StringSlice(src, st, en);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                boolean ch = false;
                Map<String, NbtValueExpr> next = new LinkedHashMap<>(c.entries().size());
                for (var e : c.entries().entrySet()) {
                    NbtValueExpr mv = remapNbtExpr(e.getValue(), localOffset, constIdMap);
                    if (mv != e.getValue()) ch = true;
                    next.put(e.getKey(), mv);
                }
                yield ch ? new NbtValueExpr.MacroTemplateCompound(next) : c;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                boolean ch = false;
                List<NbtValueExpr> next = new ArrayList<>(l.elements().size());
                for (NbtValueExpr elem : l.elements()) {
                    NbtValueExpr mv = remapNbtExpr(elem, localOffset, constIdMap);
                    if (mv != elem) ch = true;
                    next.add(mv);
                }
                yield ch ? new NbtValueExpr.MacroTemplateList(next) : l;
            }
        };
    }

    private static PredExpr remapPredExpr(PredExpr pred, int[] constIdMap) {
        if (pred == null || constIdMap == null) return pred;
        return switch (pred) {
            case PredExpr.OpaquePredicate op -> {
                int oldId = op.constId();
                if (oldId >= 0 && oldId < constIdMap.length && constIdMap[oldId] >= 0 && constIdMap[oldId] != oldId) {
                    yield new PredExpr.OpaquePredicate(op.id(), constIdMap[oldId]);
                }
                yield op;
            }
            case PredExpr.Inverted inv -> {
                PredExpr nt = remapPredExpr(inv.term(), constIdMap);
                yield nt == inv.term() ? inv : new PredExpr.Inverted(nt);
            }
            case PredExpr.AllOf a -> {
                boolean ch = false;
                List<PredExpr> next = new ArrayList<>(a.terms().size());
                for (PredExpr t : a.terms()) {
                    PredExpr mt = remapPredExpr(t, constIdMap);
                    if (mt != t) ch = true;
                    next.add(mt);
                }
                yield ch ? new PredExpr.AllOf(next) : a;
            }
            case PredExpr.AnyOf a -> {
                boolean ch = false;
                List<PredExpr> next = new ArrayList<>(a.terms().size());
                for (PredExpr t : a.terms()) {
                    PredExpr mt = remapPredExpr(t, constIdMap);
                    if (mt != t) ch = true;
                    next.add(mt);
                }
                yield ch ? new PredExpr.AnyOf(next) : a;
            }
            case PredExpr.EntityProps ignored -> pred;
            case PredExpr.RandomChance ignored -> pred;
            case PredExpr.ValueCheck ignored -> pred;
        };
    }

    private static Expr remapExpr(Expr expr, int localOffset, int[] constIdMap) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Load ld -> {
                StateLoc nl = remapLoc(ld.loc(), localOffset);
                yield nl == ld.loc() ? ld : new Expr.Load(nl, ld.type());
            }
            case Expr.HasState hs -> {
                StateLoc nl = remapLoc(hs.loc(), localOffset);
                yield nl == hs.loc() ? hs : new Expr.HasState(nl);
            }
            case Expr.NbtTemplate nt -> {
                NbtValueExpr nn = remapNbtExpr(nt.template(), localOffset, constIdMap);
                yield nn == nt.template() ? nt : new Expr.NbtTemplate(nn);
            }
            case Expr.Const c -> {
                Object v = c.value();
                if (v instanceof EntityRef ref) {
                    EntityRef nr = remapEntityRef(ref, localOffset);
                    yield nr == ref ? c : new Expr.Const(nr, c.type());
                }
                if (v instanceof NbtValueExpr nbt) {
                    NbtValueExpr nn = remapNbtExpr(nbt, localOffset, constIdMap);
                    yield nn == nbt ? c : new Expr.Const(nn, c.type());
                }
                if (v instanceof Expr embedded) {
                    Expr ne = remapExpr(embedded, localOffset, constIdMap);
                    yield ne == embedded ? c : new Expr.Const(ne, c.type());
                }
                if (v instanceof Callee callee) {
                    Callee nc = remapCallee(callee, localOffset);
                    yield nc == callee ? c : new Expr.Const(nc, c.type());
                }
                if (v instanceof PredExpr pred) {
                    PredExpr np = remapPredExpr(pred, constIdMap);
                    yield np == pred ? c : new Expr.Const(np, c.type());
                }
                yield c;
            }
            case Expr.MacroArg ignored -> expr;
            case Expr.Unary ignored -> expr.mapChildren(ch -> remapExpr(ch, localOffset, constIdMap));
            case Expr.Binary ignored -> expr.mapChildren(ch -> remapExpr(ch, localOffset, constIdMap));
            case Expr.InRange ignored -> expr.mapChildren(ch -> remapExpr(ch, localOffset, constIdMap));
            case Expr.LocalDir ignored -> expr.mapChildren(ch -> remapExpr(ch, localOffset, constIdMap));
            case Expr.Vec3 ignored -> expr.mapChildren(ch -> remapExpr(ch, localOffset, constIdMap));
            case Expr.Query ignored -> expr.mapChildren(ch -> remapExpr(ch, localOffset, constIdMap));
        };
    }

    // ---- Utility Helpers ----

    private static boolean containsDirectZeroArgCall(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Call call
                    && call.args().isEmpty()
                    && call.target() instanceof Callee.Direct) {
                return true;
            }
            for (Region child : op.childRegions()) {
                if (containsDirectZeroArgCall(child)) return true;
            }
        }
        return false;
    }

    private static boolean containsLoop(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Loop) return true;
            for (Region child : op.childRegions()) {
                if (containsLoop(child)) return true;
            }
        }
        return false;
    }

    private static Map<ResourceId, Integer> countDirectCalls(Region region) {
        Map<ResourceId, Integer> counts = new HashMap<>();
        IrTraversal.forEachOp(region, op -> {
            if (op instanceof IrOp.Call call
                    && call.args().isEmpty()
                    && call.target() instanceof Callee.Direct d) {
                counts.merge(d.target(), 1, Integer::sum);
            }
        });
        return counts;
    }

    private static int maxLocalIdIncludingUses(Region region) {
        int max = IrTraversal.maxLocalId(region);
        Set<Integer> used = new HashSet<>();
        IrTraversal.collectUsedLocals(region, used);
        for (int id : used) {
            if (id > max) max = id;
        }
        return max;
    }
}
