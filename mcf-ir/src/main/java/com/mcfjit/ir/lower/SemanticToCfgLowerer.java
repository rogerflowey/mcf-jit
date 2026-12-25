package com.mcfjit.ir.lower;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.CallGraph;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.RegionSizeEstimator;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Lowers an optimized Orthogonal IR v2 {@link IrFunction} into a Layer-2 {@link LoweredFunction} CFG:
 * <ul>
 *   <li>Promotes barrier-free {@code dummy} named {@link ScoreSlot}s to JVM local {@code int} registers
 *       (strictly excluding {@code criterion} objectives)</li>
 *   <li>Reads {@code snapshotRequired} strictly from {@link SelectorAliasAnalysis.SnapshotAnalysis} metadata</li>
 *   <li>Drives barrier flushing, reloading, and lazy {@link LoweredInst.CtxMaterialize} directly from
 *       declarative {@link OpDesc} + {@link EffectSummary} — ZERO per-command switch cases!</li>
 *   <li>Lowers generic {@link IrOp.Loop} + {@link IrOp.LoopControl}, generic {@link IrOp.Switch},
 *       {@link IrOp.ForEachEntity}, and exact MC 1.20.3+ lexical {@link IrOp.CaptureResult} stacks</li>
 * </ul>
 */
public final class SemanticToCfgLowerer {

    /**
     * Descriptor stored in {@code ConstPool} for Layer-2 native indirect dynamic function dispatch
     * ({@link Callee.DynamicTarget}) with pre-resolved caller macro parameter slot indices.
     */
    public record DynamicTargetCallDesc(
            ResourceIdTemplate targetTemplate,
            int[] targetParamSlots,
            List<String> boundArgNames,
            List<Expr> boundArgExprs,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            CoordExpr argBlockPos,
            CompiledPath argBlockPath,
            String rawFallbackTemplate
    ) {
        public DynamicTargetCallDesc {
            targetParamSlots = targetParamSlots == null ? new int[0] : targetParamSlots.clone();
            boundArgNames = List.copyOf(boundArgNames == null ? List.of() : boundArgNames);
            boundArgExprs = List.copyOf(boundArgExprs == null ? List.of() : boundArgExprs);
        }

        public boolean hasMacroArgs() {
            return !boundArgNames.isEmpty() || argStorageNs != null
                    || argEntityTarget != null || argBlockPos != null;
        }
    }

    /**
     * Descriptor stored in {@code ConstPool} for macro invocation sites.
     */
    public record MacroCallDesc(
            ResourceId target,
            List<String> boundArgNames,
            List<Expr> boundArgExprs,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            List<String> targetParamNames,
            boolean isTag,
            CoordExpr argBlockPos,
            CompiledPath argBlockPath,
            boolean argStorageBorrowSafe
    ) {
        public MacroCallDesc(
                ResourceId target,
                List<String> boundArgNames,
                List<Expr> boundArgExprs,
                ResourceId argStorageNs,
                CompiledPath argStoragePath,
                EntityRef argEntityTarget,
                CompiledPath argEntityPath,
                List<String> targetParamNames
        ) {
            this(target, boundArgNames, boundArgExprs, argStorageNs, argStoragePath,
                    argEntityTarget, argEntityPath, targetParamNames, false, null, null, false);
        }

        public MacroCallDesc(
                ResourceId target,
                List<String> boundArgNames,
                List<Expr> boundArgExprs,
                ResourceId argStorageNs,
                CompiledPath argStoragePath,
                EntityRef argEntityTarget,
                CompiledPath argEntityPath,
                List<String> targetParamNames,
                boolean isTag,
                CoordExpr argBlockPos,
                CompiledPath argBlockPath
        ) {
            this(target, boundArgNames, boundArgExprs, argStorageNs, argStoragePath,
                    argEntityTarget, argEntityPath, targetParamNames, isTag, argBlockPos, argBlockPath, false);
        }
    }

    /**
     * Prepacks macro argument expressions into a constant {@code Object[]} array matching {@code targetParams}
     * if every bound expression is an {@link Expr.Const}; returns {@code null} if any bound argument is dynamic.
     */
    public static Object[] tryPrepackConstantMacroArgs(
            List<String> boundNames,
            List<Expr> boundExprs,
            List<String> targetParams
    ) {
        Map<String, Expr> byName = new LinkedHashMap<>();
        for (int i = 0; i < boundNames.size() && i < boundExprs.size(); i++) {
            byName.put(boundNames.get(i), boundExprs.get(i));
        }
        Object[] out = new Object[targetParams.size()];
        for (int i = 0; i < targetParams.size(); i++) {
            Expr v = byName.get(targetParams.get(i));
            if (v == null) {
                out[i] = null;
            } else if (v instanceof Expr.Const c) {
                out[i] = c.value();
            } else {
                return null;
            }
        }
        return out;
    }

    static final int MAX_INLINE_DEPTH = 5;
    static final int MAX_CALLEE_OPS = 80;
    static final int MAX_SINGLE_SITE_CALLEE_OPS = 160;
    static final int MAX_LOOP_SINGLE_CALLER_OPS = 120;
    static final int MAX_TOTAL_INLINED_OPS = 360;
    static final int MAX_TOTAL_BLOCKS = 220;
    static final int MAX_TAG_DEVIRT_TARGETS = 16;

    /**
     * Bytecode-size-driven Layer-2 inlining ceiling (well below {@code DEFAULT_SPLIT_BUDGET_BYTES = 5,500 B}
     * and HotSpot C2 {@code HugeMethodLimit = 8,000 B}) so single-method callers can inline larger
     * single-caller / loop-hot helpers without accidentally tipping into {@code CfgMethodOutliner} spill arrays.
     */
    static final int MAX_COMBINED_INLINE_BYTES = 4500;
    static final int MAX_CALLEE_BYTES = 1800;
    static final int MAX_SINGLE_SITE_CALLEE_BYTES = 3000;
    static final int MAX_LOOP_SINGLE_CALLER_BYTES = 2400;
    static final int CALL_SITE_SAVED_BYTES = 70;
    static final int MAX_OUTLINED_CALLER_LEAF_OPS = 24;
    static final int MAX_OUTLINED_CALLER_LEAF_BYTES = 500;

    private final boolean enableSlotPromotion;
    private final boolean enableSnapshotElimination;
    private final boolean enableLayer2Opt;
    private final boolean strictQuota;
    private final boolean captureTopLevelResult;
    private final boolean enableCfgInlining;

    public SemanticToCfgLowerer() {
        this(true, true, false, false, false, false);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion) {
        this(enableSlotPromotion, true, false, false, false, false);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion, boolean enableSnapshotElimination) {
        this(enableSlotPromotion, enableSnapshotElimination, false, false, false, false);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion, boolean enableSnapshotElimination, boolean enableLayer2Opt) {
        this(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, false, false, false);
    }

    public SemanticToCfgLowerer(
            boolean enableSlotPromotion,
            boolean enableSnapshotElimination,
            boolean enableLayer2Opt,
            boolean strictQuota
    ) {
        this(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, strictQuota, false, false);
    }

    public SemanticToCfgLowerer(
            boolean enableSlotPromotion,
            boolean enableSnapshotElimination,
            boolean enableLayer2Opt,
            boolean strictQuota,
            boolean captureTopLevelResult
    ) {
        this(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, strictQuota, captureTopLevelResult, false);
    }

    public SemanticToCfgLowerer(
            boolean enableSlotPromotion,
            boolean enableSnapshotElimination,
            boolean enableLayer2Opt,
            boolean strictQuota,
            boolean captureTopLevelResult,
            boolean enableCfgInlining
    ) {
        this.enableSlotPromotion = enableSlotPromotion;
        this.enableSnapshotElimination = enableSnapshotElimination;
        this.enableLayer2Opt = enableLayer2Opt;
        this.strictQuota = strictQuota;
        this.captureTopLevelResult = captureTopLevelResult;
        this.enableCfgInlining = enableCfgInlining;
    }

    public SemanticToCfgLowerer withStrictQuota(boolean strictQuota) {
        return this.strictQuota == strictQuota
                ? this
                : new SemanticToCfgLowerer(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt,
                        strictQuota, captureTopLevelResult, enableCfgInlining);
    }

    public SemanticToCfgLowerer withCaptureTopLevelResult(boolean captureTopLevelResult) {
        return this.captureTopLevelResult == captureTopLevelResult
                ? this
                : new SemanticToCfgLowerer(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt,
                        strictQuota, captureTopLevelResult, enableCfgInlining);
    }

    public SemanticToCfgLowerer withCfgInlining(boolean enableCfgInlining) {
        return this.enableCfgInlining == enableCfgInlining
                ? this
                : new SemanticToCfgLowerer(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt,
                        strictQuota, captureTopLevelResult, enableCfgInlining);
    }

    public boolean isStrictQuota() {
        return strictQuota;
    }

    public boolean isCaptureTopLevelResult() {
        return captureTopLevelResult;
    }

    public boolean isCfgInliningEnabled() {
        return enableCfgInlining;
    }

    public LoweredFunction lower(IrFunction fn, IrPack pack) {
        return lower(fn, pack, new AnalysisManager());
    }

    public LoweredFunction lower(IrFunction fn, IrPack pack, AnalysisManager analyses) {
        AnalysisManager am = analyses != null ? analyses : new AnalysisManager();
        EffectAnalyzer effects = am.effects(pack);
        ContextLivenessAnalysis liveness = am.contextLiveness(pack);
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects);
        LoweredFunction raw = lowerRaw(fn, pack, effects, liveness, snapshots);
        return enableLayer2Opt
                ? CfgSsaOptimizer.optimize(raw, pack, am, CfgSsaOptimizer.Options.allEnabled()).function()
                : raw;
    }

    public LoweredFunction lowerOptimized(IrFunction fn, IrPack pack) {
        return lowerOptimized(fn, pack, new AnalysisManager(), CfgSsaOptimizer.Options.allEnabled());
    }

    public LoweredFunction lowerOptimized(IrFunction fn, IrPack pack, AnalysisManager analyses) {
        return lowerOptimized(fn, pack, analyses, CfgSsaOptimizer.Options.allEnabled());
    }

    public LoweredFunction lowerOptimized(
            IrFunction fn,
            IrPack pack,
            AnalysisManager analyses,
            CfgSsaOptimizer.Options optOptions
    ) {
        AnalysisManager am = analyses != null ? analyses : new AnalysisManager();
        EffectAnalyzer effects = am.effects(pack);
        ContextLivenessAnalysis liveness = am.contextLiveness(pack);
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects);
        LoweredFunction raw = lowerRaw(fn, pack, effects, liveness, snapshots);
        return CfgSsaOptimizer.optimize(raw, pack, am, optOptions).function();
    }

    public LoweredFunction lower(
            IrFunction fn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness
    ) {
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects);
        return lower(fn, pack, effects, liveness, snapshots);
    }

    public LoweredFunction lower(
            IrFunction fn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots
    ) {
        LoweredFunction raw = lowerRaw(fn, pack, effects, liveness, snapshots);
        if (!enableLayer2Opt) {
            return raw;
        }
        AnalysisManager am = new AnalysisManager();
        if (pack != null) {
            am.prepopulate(pack, effects, liveness);
        }
        return CfgSsaOptimizer.optimize(raw, pack, am, CfgSsaOptimizer.Options.allEnabled()).function();
    }

    /**
     * Lowers {@code fn} to a Layer-2 CFG with full slot promotion and snapshot elimination,
     * skipping {@link CfgSsaOptimizer} (used for already-partitioned split chunks so compilation
     * does not re-run 5 SSA passes per chunk).
     */
    public LoweredFunction lowerWithoutLayer2Opt(
            IrFunction fn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots
    ) {
        return lowerRaw(fn, pack, effects, liveness, snapshots);
    }

    private LoweredFunction lowerRaw(
            IrFunction fn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots
    ) {
        boolean effectiveCfgInlining = enableCfgInlining && !strictQuota && pack != null
                && fn.kind() != FunctionKind.DYNAMIC_MACRO;
        List<PromotedSlot> promoted = new ArrayList<>();
        Map<ScoreSlot, Integer> promotedMap = new LinkedHashMap<>();
        if (enableSlotPromotion && fn.kind() != FunctionKind.DYNAMIC_MACRO) {
            List<ScoreSlot> candidates = PromotedSlotAnalyzer.analyzePromotableSlots(fn, pack, effectiveCfgInlining);
            for (ScoreSlot slot : candidates) {
                if (promoted.size() >= 64) break;
                int idx = promoted.size();
                String holderName = ((ScoreHolder.Named) slot.holder()).name();
                promoted.add(new PromotedSlot(idx, slot, holderName, slot.objective()));
                promotedMap.put(slot, idx);
            }
        }

        Builder ctx = new Builder(fn, pack, promoted, promotedMap, effects, liveness, snapshots,
                enableSnapshotElimination, strictQuota, captureTopLevelResult, effectiveCfgInlining);
        int entryId = ctx.newBlock();
        int exitId = ctx.newBlock();
        ctx.exitBlockId = exitId;

        ctx.setCurrent(entryId);
        // Must-def-before-use SlotLoad elimination: skip hasNamedScore + getNamedScore at entry for
        // any promoted slot whose first access in the straight-line prefix is an unconditional WriteState!
        long mustDefMask = computeMustDefBeforeUseMask(fn.body(), promoted, promotedMap, pack, effects);
        for (PromotedSlot p : promoted) {
            if ((mustDefMask & (1L << p.promotedIdx())) == 0L) {
                ctx.emit(new LoweredInst.SlotLoad(p.promotedIdx(), p.slot(), 0));
            }
        }

        ctx.lowerRegion(fn.body(), false);

        if (!ctx.isTerminated()) {
            ctx.emit(new LoweredInst.Jump(exitId));
        }

        ctx.setCurrent(exitId);
        for (PromotedSlot p : promoted) {
            ctx.emit(new LoweredInst.SlotFlush(p.promotedIdx(), p.slot(), 0));
        }
        ctx.emit(new LoweredInst.ExitInst(0));

        List<BasicBlock> builtBlocks = new ArrayList<>(ctx.blocks.size());
        for (int i = 0; i < ctx.blocks.size(); i++) {
            builtBlocks.add(new BasicBlock(i, ctx.blocks.get(i)));
        }

        LoweredFunction built = new LoweredFunction(
                fn.id(),
                fn.kind(),
                fn.params(),
                fn.sourceFile(),
                promoted,
                ctx.localTypes,
                ctx.maxCtxSaveSlotCount,
                ctx.maxForkLoopCount,
                ctx.nextLoopId,
                liveness.liveInMask(fn.id()),
                exitId,
                builtBlocks,
                fn.rawTemplateLines(),
                ctx.containsOpaqueBarrier
        );
        return ctx.inlinedAny ? CfgGraph.compactUnreachableBlocks(built) : built;
    }

    /**
     * Resolves a known plain-only {@code #tag} eligible for Layer-2 CFG devirtualization,
     * or returns {@code null} if unknown, oversized, or containing any non-plain/missing member.
     */
    static List<ResourceId> resolveDevirtPlainTagTargets(ResourceId tagId, IrPack pack) {
        if (pack == null || !pack.isTagKnown(tagId)) return null;
        List<ResourceId> targets = pack.tagTargets(tagId);
        if (targets.size() > MAX_TAG_DEVIRT_TARGETS) return null;
        for (ResourceId tid : targets) {
            IrFunction member = pack.function(tid);
            if (member == null || member.kind() != FunctionKind.PLAIN) {
                return null;
            }
        }
        return targets;
    }

    /**
     * Checks whether {@code targetId} (either plain direct call or pure inline-arg {@code STRUCTURED_MACRO})
     * is eligible for Layer-2 CFG inlining under the current recursion stack, op-cost, and bytecode-size budgets.
     */
    static IrFunction checkInlinableCallee(
            ResourceId targetId,
            Callee.ParamMacro paramMacro,
            List<Expr> callArgs,
            IrPack pack,
            CallGraph callGraph,
            Set<ResourceId> activeInlineStack,
            int currentDepth,
            boolean insideLoopOrFork,
            int totalInlinedOpsSoFar,
            int currentEstimatedBytes,
            boolean callerStartedOversized
    ) {
        if (pack == null || targetId == null || currentDepth >= MAX_INLINE_DEPTH) return null;
        if (activeInlineStack.contains(targetId)) return null;
        IrFunction callee = pack.function(targetId);
        if (callee == null) return null;
        if (callGraph != null && callGraph.isSelfRecursive(targetId)) return null;
        if (regionHasNonPropLoop(callee.body())) return null;
        if (regionHasDirectOpaqueBarrier(callee.body(), pack)) return null;

        int opCount = weightedInlineCost(callee.body());
        int calleeBytes = RegionSizeEstimator.estimateRegionBytes(callee.body());
        int deltaBytes = Math.max(0, calleeBytes - CALL_SITE_SAVED_BYTES);

        if (callerStartedOversized) {
            if (opCount > MAX_OUTLINED_CALLER_LEAF_OPS
                    || calleeBytes > MAX_OUTLINED_CALLER_LEAF_BYTES
                    || totalInlinedOpsSoFar + opCount > MAX_TOTAL_INLINED_OPS) {
                return null;
            }
        } else {
            boolean singleCaller = callGraph != null && callGraph.callersOf(targetId).size() <= 1;
            int opLimit = !insideLoopOrFork && singleCaller
                    ? MAX_SINGLE_SITE_CALLEE_OPS
                    : (insideLoopOrFork && singleCaller ? MAX_LOOP_SINGLE_CALLER_OPS : MAX_CALLEE_OPS);
            int byteLimit = !insideLoopOrFork && singleCaller
                    ? MAX_SINGLE_SITE_CALLEE_BYTES
                    : (insideLoopOrFork && singleCaller ? MAX_LOOP_SINGLE_CALLER_BYTES : MAX_CALLEE_BYTES);
            if (opCount > opLimit
                    || calleeBytes > byteLimit
                    || totalInlinedOpsSoFar + opCount > MAX_TOTAL_INLINED_OPS
                    || currentEstimatedBytes + deltaBytes > MAX_COMBINED_INLINE_BYTES) {
                return null;
            }
        }

        if (paramMacro == null) {
            return callee.kind() == FunctionKind.PLAIN ? callee : null;
        }
        return isPureSubstitutableMacro(callee, paramMacro, callArgs) ? callee : null;
    }

    static int estimatedInlineByteDelta(Region calleeBody) {
        return Math.max(0, RegionSizeEstimator.estimateRegionBytes(calleeBody) - CALL_SITE_SAVED_BYTES);
    }

    /**
     * Bytecode-size-weighted inlining cost estimator for a callee region.
     * Prevents inlining call-heavy hub functions (e.g. a batch dispatcher with 20 macro calls
     * invoked 6 times) that would bloat the caller past HotSpot C2's inlining / outliner cliffs
     * while keeping leaf/arithmetic/selector/predicate helpers compact and eagerly inlinable.
     */
    static int weightedInlineCost(Region region) {
        int cost = 0;
        for (IrOp op : region.ops()) {
            cost += switch (op) {
                case IrOp.Call c -> (c.target() instanceof Callee.DynamicMacro
                        || c.target() instanceof Callee.TagMacro
                        || c.target() instanceof Callee.DynamicTarget) ? 10 : 6;
                case IrOp.ForEachEntity ignored -> 4;
                case IrOp.Loop ignored -> 4;
                case IrOp.Intrinsic ignored -> 2;
                default -> 1;
            };
            for (Region child : op.childRegions()) {
                cost += weightedInlineCost(child);
            }
        }
        return cost;
    }

    private static boolean regionHasNonPropLoop(Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Loop l && !l.propagateReturn()) {
                return true;
            }
            for (Region child : op.childRegions()) {
                if (regionHasNonPropLoop(child)) return true;
            }
        }
        return false;
    }

    /**
     * Rejects Layer-2 CFG inlining of callees directly executing an opaque world barrier
     * ({@code OPAQUE_ACTION}, {@code MACRO_TEMPLATE_LINE}, or any intrinsic with
     * {@link EffectSummary#opaqueWorldBarrier()}) so fault isolation (blacklisting only the
     * faulting callee while keeping innocent callers compiled) is strictly preserved.
     * Known non-barrier {@code VANILLA_ACTION_CMD}s derived by {@code OperandEffectDeriver}
     * remain fully eligible for Layer-2 CFG inlining!
     */
    public static boolean regionHasDirectOpaqueBarrier(Region region, IrPack pack) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Intrinsic intr) {
                OpDesc desc = intr.desc();
                if (desc == OpRegistry.CALL_FUNCTION_PRED
                        && !intr.args().isEmpty()
                        && intr.args().get(0) instanceof Expr.Const con
                        && con.value() instanceof Callee predCallee
                        && resolvePredPlainTargets(predCallee, pack) != null) {
                    continue;
                }
                if (desc == OpRegistry.OPAQUE_ACTION
                        || desc == OpRegistry.MACRO_TEMPLATE_LINE
                        || desc.computeEffect(intr.args(), pack).opaqueWorldBarrier()) {
                    return true;
                }
            }
            for (Region child : op.childRegions()) {
                if (regionHasDirectOpaqueBarrier(child, pack)) return true;
            }
        }
        return false;
    }

    private static List<ResourceId> resolvePredPlainTargets(Callee predCallee, IrPack pack) {
        if (pack == null) return null;
        if (predCallee instanceof Callee.Direct d) {
            IrFunction fnTarget = pack.function(d.target());
            return (fnTarget != null && fnTarget.kind() == FunctionKind.PLAIN) ? List.of(d.target()) : null;
        }
        if (predCallee instanceof Callee.Tag t) {
            return resolveDevirtPlainTagTargets(t.tagId(), pack);
        }
        return null;
    }

    private static boolean isPureSubstitutableMacro(
            IrFunction callee,
            Callee.ParamMacro pm,
            List<Expr> callArgs
    ) {
        if (callee.kind() != FunctionKind.STRUCTURED_MACRO) return false;
        if (pm.argStorageNs() != null || pm.argEntityTarget() != null) return false;
        if (callee.params().isEmpty() || callArgs == null || pm.boundArgNames().size() != callArgs.size()) {
            return false;
        }
        Map<String, Expr> boundByName = new HashMap<>(pm.boundArgNames().size() * 2);
        for (int i = 0; i < pm.boundArgNames().size(); i++) {
            Expr arg = callArgs.get(i);
            if (arg == null) return false;
            boundByName.put(pm.boundArgNames().get(i), arg);
        }
        Set<String> usedParamNames = new HashSet<>(callee.params().size() * 2);
        for (MacroParamSchema p : callee.params()) {
            if (!boundByName.containsKey(p.name())) return false;
            usedParamNames.add(p.name());
        }
        for (var e : boundByName.entrySet()) {
            if (!usedParamNames.contains(e.getKey()) && Expr.mayHaveSideEffects(e.getValue())) {
                return false;
            }
        }
        return checkPureSubstitutableRegion(callee.body(), boundByName);
    }

    private static boolean checkPureSubstitutableRegion(Region region, Map<String, Expr> boundByName) {
        for (IrOp op : region.ops()) {
            switch (op) {
                case IrOp.If g -> {
                    if (!checkPureSubstitutableExpr(g.cond(), boundByName)
                            || !checkPureSubstitutableRegion(g.thenBody(), boundByName)
                            || !checkPureSubstitutableRegion(g.elseBody(), boundByName)) {
                        return false;
                    }
                }
                case IrOp.Switch sw -> {
                    if (!checkPureSubstitutableExpr(sw.scrutinee(), boundByName)
                            || !checkPureSubstitutableRegion(sw.defaultBody(), boundByName)) {
                        return false;
                    }
                    for (IrOp.SwitchCase sc : sw.cases()) {
                        if (!checkPureSubstitutableRegion(sc.body(), boundByName)) return false;
                    }
                }
                case IrOp.Loop l -> {
                    if (!checkPureSubstitutableRegion(l.body(), boundByName)) return false;
                }
                case IrOp.LoopControl ignored -> {}
                case IrOp.Return r -> {
                    if (r.value() != null && !checkPureSubstitutableExpr(r.value(), boundByName)) return false;
                    if (r.isRunWrapper() && !checkPureSubstitutableRegion(r.runBody(), boundByName)) return false;
                }
                case IrOp.ForEachEntity f -> {
                    if (!checkPureSubstitutableRegion(f.body(), boundByName)) return false;
                }
                case IrOp.CaptureResult cr -> {
                    if (locNeedsRawMacroArray(cr.sink()) || !checkPureSubstitutableRegion(cr.body(), boundByName)) {
                        return false;
                    }
                }
                case IrOp.WriteState ws -> {
                    if (locNeedsRawMacroArray(ws.target())
                            || (ws.ensurePresentSrc() != null && payloadNeedsRawMacroArray(ws.ensurePresentSrc()))
                            || !checkPureSubstitutableExpr(ws.value(), boundByName)) {
                        return false;
                    }
                }
                case IrOp.Call c -> {
                    if (c.target() instanceof Callee.DynamicMacro
                            || c.target() instanceof Callee.DynamicTarget
                            || c.target() instanceof Callee.TagMacro) {
                        return false;
                    }
                    if (c.target() instanceof Callee.ParamMacro nestedPm) {
                        if (nestedPm.argStoragePath() != null && nestedPm.argStoragePath().hasDynamicSegments()) return false;
                        if (nestedPm.argEntityTarget() != null && payloadNeedsRawMacroArray(nestedPm.argEntityTarget())) return false;
                        if (nestedPm.argEntityPath() != null && nestedPm.argEntityPath().hasDynamicSegments()) return false;
                    }
                    for (Expr a : c.args()) {
                        if (!checkPureSubstitutableExpr(a, boundByName)) return false;
                    }
                }
                case IrOp.Intrinsic intr -> {
                    OpDesc desc = intr.desc();
                    if (desc == OpRegistry.MACRO_TEMPLATE_LINE || desc == OpRegistry.TEMPLATE_ACTION_CMD) {
                        return false;
                    }
                    for (Expr a : intr.args()) {
                        if (!checkPureSubstitutableExpr(a, boundByName)) return false;
                    }
                }
            }
        }
        return true;
    }

    private static boolean checkPureSubstitutableExpr(Expr expr, Map<String, Expr> boundByName) {
        if (expr == null) return true;
        return switch (expr) {
            case Expr.MacroArg ma -> {
                Expr bound = boundByName.get(ma.paramName());
                yield bound != null && bound.type() == ma.type();
            }
            case Expr.Const c -> {
                Object v = c.value();
                if (v instanceof Expr embedded) yield checkPureSubstitutableExpr(embedded, boundByName);
                yield !payloadNeedsRawMacroArray(v);
            }
            case Expr.Load ld -> !locNeedsRawMacroArray(ld.loc());
            case Expr.HasState hs -> !locNeedsRawMacroArray(hs.loc());
            case Expr.NbtTemplate nt -> !payloadNeedsRawMacroArray(nt.template())
                    && checkNbtExprSubstitutable(nt.template(), boundByName);
            case Expr.Unary u -> checkPureSubstitutableExpr(u.operand(), boundByName);
            case Expr.Binary b -> checkPureSubstitutableExpr(b.lhs(), boundByName)
                    && checkPureSubstitutableExpr(b.rhs(), boundByName);
            case Expr.InRange ir -> checkPureSubstitutableExpr(ir.value(), boundByName);
            case Expr.LocalDir ld -> checkPureSubstitutableExpr(ld.yaw(), boundByName)
                    && checkPureSubstitutableExpr(ld.pitch(), boundByName)
                    && checkPureSubstitutableExpr(ld.lx(), boundByName)
                    && checkPureSubstitutableExpr(ld.ly(), boundByName)
                    && checkPureSubstitutableExpr(ld.lz(), boundByName);
            case Expr.Vec3 v -> checkPureSubstitutableExpr(v.x(), boundByName)
                    && checkPureSubstitutableExpr(v.y(), boundByName)
                    && checkPureSubstitutableExpr(v.z(), boundByName);
            case Expr.Query q -> {
                if (q.desc() == OpRegistry.MACRO_TEMPLATE_LINE || q.desc() == OpRegistry.TEMPLATE_ACTION_CMD) {
                    yield false;
                }
                for (Expr a : q.args()) {
                    if (!checkPureSubstitutableExpr(a, boundByName)) yield false;
                }
                yield true;
            }
        };
    }

    private static boolean checkNbtExprSubstitutable(NbtValueExpr nbt, Map<String, Expr> boundByName) {
        if (nbt == null) return true;
        return switch (nbt) {
            case NbtValueExpr.StringSlice ss -> checkNbtExprSubstitutable(ss.source(), boundByName)
                    && checkPureSubstitutableExpr(ss.start(), boundByName)
                    && checkPureSubstitutableExpr(ss.end(), boundByName);
            case NbtValueExpr.MacroTemplateCompound c -> {
                for (NbtValueExpr v : c.entries().values()) {
                    if (!checkNbtExprSubstitutable(v, boundByName)) yield false;
                }
                yield true;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                for (NbtValueExpr v : l.elements()) {
                    if (!checkNbtExprSubstitutable(v, boundByName)) yield false;
                }
                yield true;
            }
            case NbtValueExpr.MacroParam ignored -> false;
            default -> true;
        };
    }

    private static boolean locNeedsRawMacroArray(StateLoc loc) {
        if (loc == null) return false;
        return switch (loc) {
            case StateLoc.Score sc -> payloadNeedsRawMacroArray(sc.slot());
            case StateLoc.Storage st -> st.path() != null && st.path().hasDynamicSegments();
            case StateLoc.EntityField ef -> payloadNeedsRawMacroArray(ef.entity());
            case StateLoc.EntityTag et -> payloadNeedsRawMacroArray(et.entity());
            case StateLoc.EntityPath ep -> payloadNeedsRawMacroArray(ep.entity())
                    || (ep.path() != null && ep.path().hasDynamicSegments());
            case StateLoc.Block bl -> payloadNeedsRawMacroArray(bl.pos());
            case StateLoc.BlockPath bp -> payloadNeedsRawMacroArray(bp.pos())
                    || (bp.path() != null && bp.path().hasDynamicSegments());
            case StateLoc.Local ignored -> false;
            case StateLoc.Ctx ignored -> false;
            case StateLoc.Bossbar ignored -> false;
        };
    }

    private static boolean payloadNeedsRawMacroArray(Object payload) {
        if (payload == null
                || payload instanceof String
                || payload instanceof Number
                || payload instanceof Boolean
                || payload instanceof Enum<?>
                || payload instanceof ResourceId
                || payload instanceof BlockMatcher
                || payload instanceof NbtValue
                || payload instanceof DoubleRange
                || payload instanceof ScoreRange
                || payload instanceof SelectorPlan
                || payload instanceof EntityRef.Self
                || payload instanceof EntityRef.SingleSelector
                || payload instanceof EntityRef.EntityLocal
                || payload instanceof ScoreHolder.Named
                || payload instanceof ScoreHolder.SelfEntity
                || payload instanceof ScoreHolder.Selected
                || payload instanceof NbtValueExpr.Literal
                || payload instanceof NbtValueExpr.None
                || payload instanceof Callee.Direct
                || payload instanceof Callee.Tag
                || payload instanceof PredExpr) {
            return false;
        }
        if (payload instanceof CompiledPath cp) return cp.hasDynamicSegments();
        if (payload instanceof CoordExpr ce) return ce.x().isMacro() || ce.y().isMacro() || ce.z().isMacro();
        if (payload instanceof ScoreSlot ss) return ss.hasDynamicObjective() || payloadNeedsRawMacroArray(ss.holder());
        if (payload instanceof NbtValueExpr.FromStorage fs) return fs.path() != null && fs.path().hasDynamicSegments();
        if (payload instanceof NbtValueExpr.FromEntity fe) {
            return payloadNeedsRawMacroArray(fe.target()) || (fe.path() != null && fe.path().hasDynamicSegments());
        }
        if (payload instanceof NbtValueExpr.FromBlock fb) {
            return payloadNeedsRawMacroArray(fb.pos()) || (fb.path() != null && fb.path().hasDynamicSegments());
        }
        if (payload instanceof NbtValueExpr.StringSlice ss) return payloadNeedsRawMacroArray(ss.source());
        if (payload instanceof NbtValueExpr.MacroTemplateCompound c) {
            for (NbtValueExpr v : c.entries().values()) {
                if (payloadNeedsRawMacroArray(v)) return true;
            }
            return false;
        }
        if (payload instanceof NbtValueExpr.MacroTemplateList l) {
            for (NbtValueExpr v : l.elements()) {
                if (payloadNeedsRawMacroArray(v)) return true;
            }
            return false;
        }
        // Fail closed for ResourceIdTemplate, MacroEntity, MacroHolder, MacroParam, or any unknown payload
        return true;
    }

    private static boolean mayTriggerOpaqueReturn(OpDesc desc, List<Expr> args, IrPack pack) {
        if (desc == OpRegistry.OPAQUE_ACTION || desc == OpRegistry.MACRO_TEMPLATE_LINE) {
            return true;
        }
        if (desc == OpRegistry.VANILLA_ACTION_CMD || desc == OpRegistry.TEMPLATE_ACTION_CMD) {
            EffectSummary eff = desc.computeEffect(args, pack);
            return eff.opaqueWorldBarrier() || eff.mayReturn();
        }
        return false;
    }

    private record ActiveStore(StoreMode mode, StateLoc sink, NumericType numType, double scale, int promotedIdx, int boundCtxSaveSlot, int sourceLine) {}
    private record LoopTarget(int loopId, int headerBlockId, int exitBlockId, boolean propagateReturn, int headerQuotaIdx) {}
    private record InlineFrame(ResourceId fnId, int rawReturnBlockId, boolean needReturnValues) {}

    /**
     * Computes a 64-bit bitmask of promoted slots guaranteed to be unconditionally overwritten
     * by a top-level {@link IrOp.WriteState} before any possible read, branch, call, or barrier.
     * Sound even under {@code strictQuota} bailouts because {@code dirtyMask} starts at {@code 0L}.
     */
    private static long computeMustDefBeforeUseMask(
            Region body, List<PromotedSlot> promoted, Map<ScoreSlot, Integer> promotedMap, IrPack pack, EffectAnalyzer effects
    ) {
        if (promotedMap.isEmpty()) return 0L;
        long seenRead = 0L;
        long mustDef = 0L;
        for (IrOp op : body.ops()) {
            if (op instanceof IrOp.WriteState ws) {
                seenRead |= collectExprScoreReadsMask(ws.value(), promoted, promotedMap, pack);
                if (ws.ensurePresentSrc() != null) {
                    Integer eIdx = promotedMap.get(ws.ensurePresentSrc());
                    if (eIdx != null) seenRead |= (1L << eIdx);
                }
                if (ws.target() instanceof StateLoc.Score sc) {
                    Integer idx = promotedMap.get(sc.slot());
                    if (idx != null) {
                        long bit = 1L << idx;
                        if ((seenRead & bit) == 0L) {
                            mustDef |= bit;
                        }
                    }
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                String n = intr.desc().name();
                if (n.equals("score.div") || n.equals("score.mod") || n.equals("score.get")
                        || n.equals("score.reset") || n.equals("score.enable") || n.equals("score.swap")
                        || n.equals("score.ensure_present")) {
                    for (Expr a : intr.args()) {
                        if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                            Integer idx = promotedMap.get(ss);
                            if (idx != null) seenRead |= (1L << idx);
                        } else {
                            seenRead |= collectExprScoreReadsMask(a, promoted, promotedMap, pack);
                        }
                    }
                } else if (intr.desc().category() == OpDesc.OpCategory.FENCE) {
                    // Entity sync fences never read scoreboards
                } else if (intr.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO) {
                    // Dynamic text components (e.g. tellraw with {"score":...}) DO read scoreboards!
                    if (effects.analyzeOp(intr).scores().readsAnyScore()) {
                        break;
                    }
                } else {
                    break;
                }
            } else {
                // Control-flow, call, fork, or capture boundary: stop straight-line prefix scan
                break;
            }
        }
        return mustDef;
    }

    private static long collectExprScoreReadsMask(
            Expr expr, List<PromotedSlot> promoted, Map<ScoreSlot, Integer> promotedMap, IrPack pack
    ) {
        if (expr == null) return 0L;
        return switch (expr) {
            case Expr.Const ignored -> 0L;
            case Expr.MacroArg ignored -> 0L;
            case Expr.NbtTemplate nt -> collectNbtScoreReadsMask(nt.template(), promoted, promotedMap, pack);
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Score sc) {
                    Integer idx = promotedMap.get(sc.slot());
                    if (idx != null) yield (1L << idx);
                }
                yield ld.loc().readEffect(pack).scoreFlushMask(promoted, pack);
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc) {
                    Integer idx = promotedMap.get(sc.slot());
                    if (idx != null) yield (1L << idx);
                }
                yield hs.loc().readEffect(pack).scoreFlushMask(promoted, pack);
            }
            case Expr.Unary u -> collectExprScoreReadsMask(u.operand(), promoted, promotedMap, pack);
            case Expr.Binary b -> collectExprScoreReadsMask(b.lhs(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(b.rhs(), promoted, promotedMap, pack);
            case Expr.InRange ir -> collectExprScoreReadsMask(ir.value(), promoted, promotedMap, pack);
            case Expr.LocalDir ld -> collectExprScoreReadsMask(ld.yaw(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(ld.pitch(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(ld.lx(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(ld.ly(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(ld.lz(), promoted, promotedMap, pack);
            case Expr.Vec3 v -> collectExprScoreReadsMask(v.x(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(v.y(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(v.z(), promoted, promotedMap, pack);
            case Expr.Query q -> {
                long m = q.desc().computeEffect(q.args(), pack).scoreFlushMask(promoted, pack);
                for (Expr a : q.args()) m |= collectExprScoreReadsMask(a, promoted, promotedMap, pack);
                yield m;
            }
        };
    }

    private static long collectNbtScoreReadsMask(
            NbtValueExpr nbt, List<PromotedSlot> promoted, Map<ScoreSlot, Integer> promotedMap, IrPack pack
    ) {
        if (nbt == null) return 0L;
        return switch (nbt) {
            case NbtValueExpr.StringSlice ss -> collectNbtScoreReadsMask(ss.source(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(ss.start(), promoted, promotedMap, pack)
                    | collectExprScoreReadsMask(ss.end(), promoted, promotedMap, pack);
            case NbtValueExpr.MacroTemplateCompound c -> {
                long m = 0L;
                for (NbtValueExpr v : c.entries().values()) m |= collectNbtScoreReadsMask(v, promoted, promotedMap, pack);
                yield m;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                long m = 0L;
                for (NbtValueExpr v : l.elements()) m |= collectNbtScoreReadsMask(v, promoted, promotedMap, pack);
                yield m;
            }
            case NbtValueExpr.FromEntity fe -> EffectAnalyzer.entityRefResolutionEffect(fe.target()).scoreFlushMask(promoted, pack);
            case NbtValueExpr.Literal ignored -> 0L;
            case NbtValueExpr.FromStorage ignored -> 0L;
            case NbtValueExpr.FromBlock ignored -> 0L;
            case NbtValueExpr.MacroParam ignored -> 0L;
            case NbtValueExpr.None ignored -> 0L;
        };
    }

    private static final class Builder {
        final IrFunction fn;
        final IrPack pack;
        final List<PromotedSlot> promoted;
        final Map<ScoreSlot, Integer> promotedMap;
        final EffectAnalyzer effects;
        final ContextLivenessAnalysis liveness;
        final SelectorAliasAnalysis.SnapshotAnalysis snapshots;
        final boolean enableSnapshotElimination;
        final boolean strictQuota;
        final boolean captureTopLevelResult;
        final boolean enableCfgInlining;
        final CallGraph callGraph;

        final List<List<LoweredInst>> blocks = new ArrayList<>();
        final Deque<ActiveStore> activeStores = new ArrayDeque<>();
        final Deque<List<ActiveStore>> detachedReturnRunStores = new ArrayDeque<>();
        final Deque<LoopTarget> loopStack = new ArrayDeque<>();
        final Deque<InlineFrame> inlineStack = new ArrayDeque<>();
        final Set<ResourceId> activeInlineFns = new HashSet<>();
        final Map<Integer, ValueType> localTypes = new LinkedHashMap<>();

        // Lexical scope-stack recycling for ctxSaveSlots and forkLoopIds (Cliff 2):
        // sequential sibling scopes reuse slots, keeping JVM local frame counts O(nestingDepth) instead of O(N)!
        final Deque<Integer> freeCtxSaveSlots = new ArrayDeque<>();
        final Deque<Integer> freeForkLoopIds = new ArrayDeque<>();
        int maxCtxSaveSlotCount = 0;
        int maxForkLoopCount = 0;

        int currentBlock = -1;
        int exitBlockId = -1;
        int nextLoopId = 0;
        int nextSyntheticLocalId = 0;
        int enclosingLoopDepth = 0;
        int forkLoopDepth = 0;
        int totalInlinedOps = 0;
        int estimatedMethodBytes = 0;
        final boolean callerStartedOversized;
        boolean inlinedAny = false;
        boolean containsOpaqueBarrier = false;

        int acquireCtxSaveSlot() {
            return freeCtxSaveSlots.isEmpty() ? maxCtxSaveSlotCount++ : freeCtxSaveSlots.pop();
        }

        void releaseCtxSaveSlot(int slot) {
            if (slot >= 0) freeCtxSaveSlots.push(slot);
        }

        int acquireForkLoopId() {
            return freeForkLoopIds.isEmpty() ? maxForkLoopCount++ : freeForkLoopIds.pop();
        }

        void releaseForkLoopId(int loopId) {
            if (loopId >= 0) freeForkLoopIds.push(loopId);
        }

        Builder(
                IrFunction fn,
                IrPack pack,
                List<PromotedSlot> promoted,
                Map<ScoreSlot, Integer> promotedMap,
                EffectAnalyzer effects,
                ContextLivenessAnalysis liveness,
                SelectorAliasAnalysis.SnapshotAnalysis snapshots,
                boolean enableSnapshotElimination,
                boolean strictQuota,
                boolean captureTopLevelResult,
                boolean enableCfgInlining
        ) {
            this.fn = fn;
            this.pack = pack;
            this.promoted = promoted;
            this.promotedMap = promotedMap;
            this.effects = effects;
            this.liveness = liveness;
            this.snapshots = snapshots;
            this.enableSnapshotElimination = enableSnapshotElimination;
            this.strictQuota = strictQuota;
            this.captureTopLevelResult = captureTopLevelResult;
            this.enableCfgInlining = enableCfgInlining;
            this.callGraph = (enableCfgInlining && pack != null) ? CallGraph.build(pack) : null;
            if (fn.id() != null) {
                this.activeInlineFns.add(fn.id());
            }
            this.estimatedMethodBytes = enableCfgInlining ? RegionSizeEstimator.estimateRegionBytes(fn.body()) : 0;
            this.callerStartedOversized = this.estimatedMethodBytes > MAX_COMBINED_INLINE_BYTES;
            this.nextSyntheticLocalId = findMaxLocalId(fn.body()) + 1;
        }

        private static int findMaxLocalId(Region region) {
            int max = -1;
            for (IrOp op : region.ops()) {
                if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                    max = Math.max(max, l.id());
                } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                    max = Math.max(max, intr.dstLocal());
                } else if (op instanceof IrOp.ForEachEntity f) {
                    max = Math.max(max, f.elemLocal());
                }
                for (Region child : op.childRegions()) {
                    max = Math.max(max, findMaxLocalId(child));
                }
            }
            Set<Integer> used = new HashSet<>();
            IrTraversal.collectUsedLocals(region, used);
            for (int id : used) {
                max = Math.max(max, id);
            }
            return max;
        }

        int allocSyntheticLocal(ValueType type) {
            int id = nextSyntheticLocalId++;
            recordLocal(id, type);
            return id;
        }

        void recordLocal(int id, ValueType type) {
            if (id >= 0 && type != ValueType.VOID) {
                localTypes.putIfAbsent(id, type);
            }
        }

        void recordExprLocals(Expr expr) {
            if (expr == null) return;
            switch (expr) {
                case Expr.Load ld -> {
                    if (ld.loc() instanceof StateLoc.Local l) recordLocal(l.id(), l.type());
                }
                case Expr.HasState hs -> {
                    if (hs.loc() instanceof StateLoc.Local l) recordLocal(l.id(), l.type());
                }
                case Expr.Unary u -> recordExprLocals(u.operand());
                case Expr.Binary b -> { recordExprLocals(b.lhs()); recordExprLocals(b.rhs()); }
                case Expr.InRange ir -> recordExprLocals(ir.value());
                case Expr.LocalDir ld -> {
                    recordExprLocals(ld.yaw()); recordExprLocals(ld.pitch());
                    recordExprLocals(ld.lx()); recordExprLocals(ld.ly()); recordExprLocals(ld.lz());
                }
                case Expr.Vec3 v -> { recordExprLocals(v.x()); recordExprLocals(v.y()); recordExprLocals(v.z()); }
                case Expr.Query q -> {
                    for (Expr a : q.args()) recordExprLocals(a);
                }
                case Expr.NbtTemplate nt -> IrTraversal.forEachNbtExpr(nt.template(), n -> {
                    if (n instanceof NbtValueExpr.StringSlice ss) {
                        recordExprLocals(ss.start());
                        recordExprLocals(ss.end());
                    }
                });
                case Expr.Const ignored -> {}
                case Expr.MacroArg ignored -> {}
            }
        }

        int newBlock() {
            int id = blocks.size();
            blocks.add(new ArrayList<>());
            return id;
        }

        void setCurrent(int blockId) { this.currentBlock = blockId; }
        void emit(LoweredInst inst) { blocks.get(currentBlock).add(inst); }

        boolean isTerminated() {
            List<LoweredInst> list = blocks.get(currentBlock);
            return !list.isEmpty() && CfgGraph.isTerminator(list.get(list.size() - 1));
        }

        int promotedIdx(ScoreSlot slot) { return promotedMap.getOrDefault(slot, -1); }

        long allPromotedMask() {
            int n = promoted.size();
            if (n <= 0) return 0L;
            return n >= 64 ? -1L : ((1L << n) - 1L);
        }

        void emitFlushMask(long mask, int line) {
            if (mask == 0L || promoted.isEmpty()) return;
            for (PromotedSlot p : promoted) {
                int idx = p.promotedIdx();
                if (idx >= 64 || (mask & (1L << idx)) != 0L) {
                    emit(new LoweredInst.SlotFlush(idx, p.slot(), line));
                }
            }
        }

        void emitLoadMask(long mask, int line) {
            if (mask == 0L || promoted.isEmpty()) return;
            for (PromotedSlot p : promoted) {
                int idx = p.promotedIdx();
                if (idx >= 64 || (mask & (1L << idx)) != 0L) {
                    emit(new LoweredInst.SlotLoad(idx, p.slot(), line));
                }
            }
        }

        void emitFlushAll(int line) {
            emitFlushMask(allPromotedMask(), line);
        }

        void emitLoadAll(int line) {
            emitLoadMask(allPromotedMask(), line);
        }

        void emitStoreCommits(int line) {
            emitStoreCommitList(activeStores, line);
        }

        void emitStoreCommitList(Iterable<ActiveStore> stores, int line) {
            for (ActiveStore s : stores) {
                long flushMask = 0L;
                long reloadMask = 0L;
                if (s.promotedIdx() < 0 && !promoted.isEmpty()) {
                    EffectSummary sinkEff = s.sink().writeEffect(pack);
                    flushMask = sinkEff.scoreFlushMask(promoted, pack);
                    reloadMask = sinkEff.scoreReloadMask(promoted, pack);
                }
                emitFlushMask(flushMask, line);
                emit(new LoweredInst.StoreCommit(s.mode(), s.sink(), s.numType(), s.scale(), s.promotedIdx(), s.boundCtxSaveSlot(), line));
                emitLoadMask(reloadMask, line);
            }
        }

        void emitFailureCommits(int line, boolean insideReturnRun) {
            if (!activeStores.isEmpty() || insideReturnRun || captureTopLevelResult) {
                emit(new LoweredInst.SetLastResult(false, 0, line));
                if (!activeStores.isEmpty()) {
                    emitStoreCommits(line);
                }
            }
        }

        LoopTarget activeNonPropLoop() {
            for (LoopTarget lt : loopStack) {
                if (!lt.propagateReturn()) return lt;
            }
            return null;
        }

        void lowerRegion(Region region, boolean insideReturnRun) {
            for (IrOp op : region.ops()) {
                if (isTerminated()) break;
                lowerOp(op, insideReturnRun);
            }
        }

        void lowerOp(IrOp op, boolean insideReturnRun) {
            boolean topLevelCapture = inlineStack.isEmpty() && captureTopLevelResult;
            boolean needResult = !activeStores.isEmpty() || insideReturnRun || topLevelCapture;
            int line = op.sourceLine();

            switch (op) {
                case IrOp.If g -> {
                    recordExprLocals(g.cond());
                    if (!promoted.isEmpty()) {
                        emitFlushMask(exprScoreFlushMask(g.cond()), line);
                    }
                    if (strictQuota && g.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    boolean terminalGuard = g.thenBody().isEmpty() && g.elseBody().isEmpty();
                    int thenBlock = newBlock();
                    int elseBlock = newBlock();
                    int mergeBlock = newBlock();

                    boolean isBlocksMatch = g.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.BLOCKS_MATCH);
                    StateLoc.Local blocksCountLoc = null;
                    if (isBlocksMatch) {
                        // P1-35 contract: >= 0 succeeds with result = matchedCount (including 0 for all-air masked),
                        // -1 mismatches, <= -2 errors (fails).
                        int tmpId = allocSyntheticLocal(ValueType.INT);
                        blocksCountLoc = new StateLoc.Local(tmpId, ValueType.INT);
                        emit(new LoweredInst.WriteStateInst(blocksCountLoc, g.cond(), -1, false, line));
                        Expr geZero = new Expr.Binary(Expr.BinaryOp.GE,
                                new Expr.Load(blocksCountLoc, ValueType.INT), Expr.Const.ofInt(0), ValueType.BOOL);
                        emit(new LoweredInst.CondBranch(geZero, thenBlock, elseBlock, false, line));
                    } else {
                        emit(new LoweredInst.CondBranch(g.cond(), thenBlock, elseBlock, terminalGuard && needResult, line));
                    }

                    setCurrent(thenBlock);
                    if (terminalGuard) {
                        if (needResult) {
                            if (blocksCountLoc != null) {
                                int capId = allocSyntheticLocal(ValueType.INT);
                                StateLoc.Local capLoc = new StateLoc.Local(capId, ValueType.INT);
                                emit(new LoweredInst.WriteStateInst(capLoc,
                                        new Expr.Load(blocksCountLoc, ValueType.INT), -1, true, line));
                            }
                            emitStoreCommits(line);
                        }
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    } else {
                        lowerRegion(g.thenBody(), insideReturnRun);
                        if (!isTerminated()) emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(elseBlock);
                    if (!g.elseBody().isEmpty()) {
                        lowerRegion(g.elseBody(), insideReturnRun);
                        if (!isTerminated()) emit(new LoweredInst.Jump(mergeBlock, line));
                    } else {
                        if (terminalGuard && needResult) {
                            // Terminal `execute store ... if/unless <cond>` fails with ERROR_CONDITIONAL_FAILED -> commits 0!
                            emit(new LoweredInst.SetLastResult(false, 0, line));
                            emitStoreCommits(line);
                        }
                        // Non-terminal empty fork does NOT overwrite lastSuccess/lastResult: under `return run`,
                        // IrOp.Return already initialized (false, 0) on entry, so skipping here preserves any
                        // earlier succeeding iteration in an enclosing ForEachEntity fork!
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(mergeBlock);
                }
                case IrOp.Switch sw -> {
                    recordExprLocals(sw.scrutinee());
                    if (!promoted.isEmpty()) {
                        emitFlushMask(exprScoreFlushMask(sw.scrutinee()), line);
                    }
                    if (strictQuota) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    int n = sw.cases().size();
                    int[] keys = new int[n];
                    int[] targetBlocks = new int[n];
                    for (int k = 0; k < n; k++) {
                        keys[k] = sw.cases().get(k).key();
                        targetBlocks[k] = newBlock();
                    }
                    int defaultBlock = newBlock();
                    int mergeBlock = newBlock();

                    emit(new LoweredInst.SwitchInst(sw.scrutinee(), keys, targetBlocks, defaultBlock, line));

                    for (int k = 0; k < n; k++) {
                        setCurrent(targetBlocks[k]);
                        lowerRegion(sw.cases().get(k).body(), insideReturnRun);
                        if (!isTerminated()) emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(defaultBlock);
                    if (!sw.defaultBody().isEmpty()) {
                        lowerRegion(sw.defaultBody(), insideReturnRun);
                        if (!isTerminated()) emit(new LoweredInst.Jump(mergeBlock, line));
                    } else {
                        // Do not clobber lastSuccess/lastResult (IrOp.Return already initialized (false, 0) on entry).
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(mergeBlock);
                }
                case IrOp.Loop l -> {
                    int loopId = nextLoopId++;
                    int headerBlock = newBlock();
                    int exitBlock = newBlock();

                    emit(new LoweredInst.LoopMarkIter(loopId, true, l.propagateReturn(), exitBlock, line));
                    emit(new LoweredInst.Jump(headerBlock, line));

                    setCurrent(headerBlock);
                    // Fast-mode batched quota check once per loop iteration (skipped when strictQuota=true)
                    int headerQuotaIdx = blocks.get(headerBlock).size();
                    emit(new LoweredInst.QuotaCheck(l.quotaWeight(), exitBlockId, false, false, line));

                    loopStack.push(new LoopTarget(loopId, headerBlock, exitBlock, l.propagateReturn(), headerQuotaIdx));
                    enclosingLoopDepth++;
                    try {
                        lowerRegion(l.body(), false);
                    } finally {
                        enclosingLoopDepth--;
                        loopStack.pop();
                    }

                    if (!isTerminated()) {
                        emit(new LoweredInst.Jump(exitBlock, line));
                    }
                    setCurrent(exitBlock);
                }
                case IrOp.LoopControl lc -> {
                    LoopTarget target = loopStack.peek();
                    if (target == null) return;
                    if (strictQuota && lc.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    if (lc.kind() == IrOp.ControlKind.CONTINUE) {
                        emit(new LoweredInst.LoopMarkIter(target.loopId(), false, target.propagateReturn(), target.exitBlockId(), line));
                        emit(new LoweredInst.Jump(target.headerBlockId(), line));
                    } else {
                        emit(new LoweredInst.Jump(target.exitBlockId(), line));
                    }
                }
                case IrOp.Return r -> {
                    recordExprLocals(r.value());
                    if (!promoted.isEmpty() && r.value() != null) {
                        emitFlushMask(exprScoreFlushMask(r.value()), line);
                    }
                    if (strictQuota) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    InlineFrame inlineFrame = inlineStack.peek();
                    if (inlineFrame != null) {
                        if (r.isRunWrapper()) {
                            List<ActiveStore> savedStores = activeStores.isEmpty() ? List.of() : new ArrayList<>(activeStores);
                            activeStores.clear();
                            if (!savedStores.isEmpty()) {
                                detachedReturnRunStores.push(savedStores);
                            }
                            emit(new LoweredInst.SetLastResult(false, 0, line));
                            lowerRegion(r.runBody(), true);
                            if (!savedStores.isEmpty()) {
                                detachedReturnRunStores.pop();
                                for (int k = savedStores.size() - 1; k >= 0; k--) {
                                    activeStores.push(savedStores.get(k));
                                }
                            }
                            if (!isTerminated()) {
                                if (!activeStores.isEmpty()) {
                                    emitStoreCommits(line);
                                }
                                emit(new LoweredInst.Jump(inlineFrame.rawReturnBlockId(), line));
                            }
                        } else {
                            Expr retVal = r.value();
                            boolean hasAnyStores = !activeStores.isEmpty() || !detachedReturnRunStores.isEmpty();
                            if (hasAnyStores || inlineFrame.needReturnValues() || insideReturnRun
                                    || (retVal != null && Expr.mayHaveSideEffects(retVal))) {
                                if (r.isFail()) {
                                    emit(new LoweredInst.SetLastResult(false, 0, line));
                                } else if (retVal instanceof Expr.Const c) {
                                    emit(new LoweredInst.SetLastResult(true, c.asInt(), line));
                                } else if (retVal != null) {
                                    emit(new LoweredInst.WriteLastResult(Expr.TRUE, retVal, line));
                                } else {
                                    emit(new LoweredInst.SetLastResult(true, 0, line));
                                }
                                if (hasAnyStores) {
                                    emitStoreCommits(line);
                                    for (List<ActiveStore> detached : detachedReturnRunStores) {
                                        emitStoreCommitList(detached, line);
                                    }
                                }
                            }
                            emit(new LoweredInst.Jump(inlineFrame.rawReturnBlockId(), line));
                        }
                        break;
                    }
                    LoopTarget nonProp = activeNonPropLoop();
                    int nonPropId = nonProp != null ? nonProp.loopId() : -1;
                    int nonPropExit = nonProp != null ? nonProp.exitBlockId() : exitBlockId;
                    if (r.isRunWrapper()) {
                        // Detach outer activeStores during runBody so inner ops/failures do not fire
                        // outer store callbacks prematurely; commit once right before ReturnInst.
                        List<ActiveStore> savedStores = activeStores.isEmpty() ? List.of() : new ArrayList<>(activeStores);
                        activeStores.clear();
                        if (!savedStores.isEmpty()) {
                            detachedReturnRunStores.push(savedStores);
                        }
                        emit(new LoweredInst.SetLastResult(false, 0, line));
                        lowerRegion(r.runBody(), true);
                        if (!savedStores.isEmpty()) {
                            detachedReturnRunStores.pop();
                            for (int k = savedStores.size() - 1; k >= 0; k--) {
                                activeStores.push(savedStores.get(k));
                            }
                        }
                        if (!isTerminated()) {
                            if (!activeStores.isEmpty()) {
                                emitStoreCommits(line);
                            }
                            emit(new LoweredInst.ReturnInst(null, false, true, nonPropId, nonPropExit, exitBlockId, line));
                        }
                    } else {
                        Expr retVal = r.value();
                        boolean hasAnyStores = !activeStores.isEmpty() || !detachedReturnRunStores.isEmpty();
                        if (hasAnyStores || insideReturnRun || topLevelCapture) {
                            if (r.isFail()) {
                                emit(new LoweredInst.SetLastResult(false, 0, line));
                            } else if (retVal instanceof Expr.Const c) {
                                emit(new LoweredInst.SetLastResult(true, c.asInt(), line));
                            } else if (retVal != null) {
                                int tmpId = allocSyntheticLocal(ValueType.INT);
                                StateLoc.Local tmpLoc = new StateLoc.Local(tmpId, ValueType.INT);
                                emit(new LoweredInst.WriteStateInst(tmpLoc, retVal, -1, true, line));
                                retVal = new Expr.Load(tmpLoc, ValueType.INT);
                            } else {
                                emit(new LoweredInst.SetLastResult(true, 0, line));
                            }
                            if (hasAnyStores) {
                                emitStoreCommits(line);
                                for (List<ActiveStore> detached : detachedReturnRunStores) {
                                    emitStoreCommitList(detached, line);
                                }
                            }
                        }
                        emit(new LoweredInst.ReturnInst(retVal, r.isFail(), false, nonPropId, nonPropExit, exitBlockId, line));
                    }
                }
                case IrOp.ForEachEntity f -> {
                    recordLocal(f.elemLocal(), ValueType.ENTITY);
                    if (f.relation() == null && !promoted.isEmpty()) {
                        long selFlushMask = EffectAnalyzer.selectorReadEffect(f.selector()).scoreFlushMask(promoted, pack);
                        emitFlushMask(selFlushMask, line);
                    }
                    int loopId = acquireForkLoopId();
                    EffectSummary bodyEff = effects.analyzeRegion(f.body());
                    int saveMask = bodyEff.ctxWriteMask();
                    int saveSlot = saveMask != 0 ? acquireCtxSaveSlot() : -1;
                    int bodyLiveIn = liveness.liveInRegion(f.body());
                    // Restore per-iteration ONLY Ctx slots that the body BOTH reads before writing AND writes
                    int restorePerIterMask = saveMask & bodyLiveIn;
                    boolean snap = !enableSnapshotElimination
                            || (inlineStack.isEmpty()
                                    ? snapshots.requiresSnapshot(f)
                                    : SelectorAliasAnalysis.requiresSnapshot(f, effects));

                    if (saveMask != 0) {
                        emit(new LoweredInst.CtxSave(saveSlot, saveMask, line));
                    }
                    int bodyBlock = newBlock();
                    int emptyBlock = newBlock();
                    int exitBlock = newBlock();

                    int beginBlockId = currentBlock;
                    int beginInstIdx = blocks.get(beginBlockId).size();
                    emit(new LoweredInst.ForkLoopBegin(loopId, f.selector(), f.relation(), f.elemLocal(),
                            snap, bodyBlock, emptyBlock, exitBlock, line));

                    setCurrent(emptyBlock);
                    // MC 1.20.3+ BuildContexts.execute: 0-entity fork never fires outer store callbacks and
                    // must not clobber prior fork iterations' lastSuccess/lastResult (IrOp.Return already
                    // initialized (false, 0) on entry for FallthroughTask).
                    emit(new LoweredInst.Jump(exitBlock, line));

                    setCurrent(bodyBlock);
                    int bodyEndBlockExclusive;
                    forkLoopDepth++;
                    try {
                        lowerRegion(f.body(), insideReturnRun);
                    } finally {
                        forkLoopDepth--;
                    }
                    bodyEndBlockExclusive = blocks.size();
                    if (!isTerminated()) {
                        ForkBodyGuardInfo guardInfo = analyzeForkLoopBodyForHoisting(bodyBlock, bodyEndBlockExclusive);
                        if (guardInfo.hoistedQuotaPerIter >= 0) {
                            if (guardInfo.hoistedQuotaPerIter == 1 && guardInfo.removableQuotaInstIdx >= 0) {
                                blocks.get(bodyBlock).remove(guardInfo.removableQuotaInstIdx);
                            }
                            LoweredInst.ForkLoopBegin orig = (LoweredInst.ForkLoopBegin) blocks.get(beginBlockId).get(beginInstIdx);
                            blocks.get(beginBlockId).set(beginInstIdx, new LoweredInst.ForkLoopBegin(
                                    orig.loopId(), orig.selector(), orig.relation(), orig.elemLocal(),
                                    orig.snapshotRequired(), orig.bodyBlockId(), orig.emptyBlockId(),
                                    orig.exitBlockId(), orig.sourceLine(), guardInfo.hoistedQuotaPerIter));
                        }
                        if (restorePerIterMask != 0) {
                            emit(new LoweredInst.CtxRestore(saveSlot, restorePerIterMask, line));
                        }
                        emit(new LoweredInst.ForkLoopNext(loopId, f.elemLocal(), bodyBlock, exitBlock, line,
                                !guardInfo.bodyMayReturn, guardInfo.hoistedQuotaPerIter >= 0));
                    }

                    setCurrent(exitBlock);
                    if (saveMask != 0) {
                        emit(new LoweredInst.CtxRestore(saveSlot, saveMask, line));
                        releaseCtxSaveSlot(saveSlot);
                    }
                    releaseForkLoopId(loopId);
                }
                case IrOp.CaptureResult cr -> {
                    int pIdx = (cr.sink() instanceof StateLoc.Score sc) ? promotedIdx(sc.slot()) : -1;
                    int boundSlot = -1;
                    if (pIdx < 0) {
                        int sinkCtxMask = cr.sink().writeEffect().ctxReadMask();
                        if (sinkCtxMask != 0) {
                            int saveMask = sinkCtxMask
                                    | StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK | StateLoc.CTX_DIM_MASK;
                            boundSlot = acquireCtxSaveSlot();
                            emit(new LoweredInst.CtxSave(boundSlot, saveMask, line));
                        }
                    }
                    activeStores.push(new ActiveStore(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), pIdx, boundSlot, line));
                    lowerRegion(cr.body(), insideReturnRun);
                    activeStores.pop();
                    if (boundSlot >= 0) {
                        releaseCtxSaveSlot(boundSlot);
                    }
                }
                case IrOp.WriteState ws -> {
                    recordExprLocals(ws.value());
                    long valFlushMask = promoted.isEmpty() ? 0L : exprScoreFlushMask(ws.value());
                    if (ws.target() instanceof StateLoc.Local l) {
                        emitFlushMask(valFlushMask, line);
                        recordLocal(l.id(), l.type());
                        emit(new LoweredInst.WriteStateInst(ws.target(), ws.value(), -1, false, line));
                        return;
                    }
                    if (ws.target() instanceof StateLoc.Ctx) {
                        emitFlushMask(valFlushMask, line);
                        emit(new LoweredInst.WriteStateInst(ws.target(), ws.value(), -1, false, line));
                        return;
                    }
                    if (strictQuota && ws.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    int dstProm = (ws.target() instanceof StateLoc.Score sc) ? promotedIdx(sc.slot()) : -1;
                    long targetFlushMask = 0L;
                    long targetReloadMask = 0L;
                    if (dstProm < 0 && !promoted.isEmpty()) {
                        EffectSummary targetEff = ws.target().writeEffect(pack);
                        targetFlushMask = targetEff.scoreFlushMask(promoted, pack);
                        targetReloadMask = targetEff.scoreReloadMask(promoted, pack);
                    }
                    emitFlushMask(valFlushMask | targetFlushMask, line);
                    if (ws.ensurePresentSrc() != null && ws.target() instanceof StateLoc.Score dstSc) {
                        List<Expr> ensureArgs = dstProm >= 0
                                ? List.of(Expr.Const.ofObj(ws.ensurePresentSrc()))
                                : List.of(Expr.Const.ofObj(ws.ensurePresentSrc()), Expr.Const.ofObj(dstSc.slot()));
                        emit(new LoweredInst.IntrinsicInst(OpRegistry.SCORE_ENSURE_PRESENT,
                                ensureArgs, -1, false, line));
                    }
                    emit(new LoweredInst.WriteStateInst(ws.target(), ws.value(), dstProm, needResult, line));
                    emitLoadMask(targetReloadMask, line);
                    if (needResult) {
                        emitStoreCommits(line);
                    }
                }
                case IrOp.Call call -> {
                    for (Expr a : call.args()) recordExprLocals(a);
                    if (enableCfgInlining && tryLowerCallInlinedOrDevirt(call, needResult, insideReturnRun, topLevelCapture)) {
                        return;
                    }
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                    long flushMask = 0L;
                    long reloadMask = 0L;
                    if (!promoted.isEmpty()) {
                        if (effects == null || call.target() instanceof Callee.DynamicMacro
                                || call.target() instanceof Callee.DynamicTarget) {
                            flushMask = allPromotedMask();
                            reloadMask = allPromotedMask();
                        } else {
                            EffectSummary callEff = effects.analyzeOp(call);
                            flushMask = callEff.scoreFlushMask(promoted, pack);
                            reloadMask = callEff.scoreReloadMask(promoted, pack);
                            for (Expr a : call.args()) {
                                flushMask |= exprScoreFlushMask(a);
                            }
                        }
                    }
                    emitFlushMask(flushMask, line);

                    Callee effectiveTarget = call.target();
                    MacroCallDesc desc = null;
                    Object[] prepacked = null;
                    switch (call.target()) {
                        case Callee.Direct ignored -> {}
                        case Callee.Tag ignored -> {}
                        case Callee.ParamMacro pm -> {
                            IrFunction callee = pack.function(pm.target());
                            if (callee == null) {
                                // Fail-closed soundness: without the callee's authoritative MacroParamSchema
                                // (e.g. closure truncation or oversized/missing callee), NEVER guess
                                // targetParamNames from pm.boundArgNames() (which drops storage/entity args
                                // or scrambles argument order). Demote safely to Callee.DynamicMacro so the
                                // runtime builds the exact CompoundTag and binds against the real schema.
                                containsOpaqueBarrier = true;
                                emit(new LoweredInst.CtxMaterialize(line));
                                effectiveTarget = new Callee.DynamicMacro(
                                        pm.target(), pm.boundArgNames(),
                                        pm.argStorageNs(), pm.argStoragePath(),
                                        pm.argEntityTarget(), pm.argEntityPath());
                                boolean borrowSafe = isMacroStorageBorrowSafe(
                                        pm.argStorageNs(), pm.argStoragePath(), pm.target(), false, pack, effects);
                                desc = new MacroCallDesc(pm.target(), pm.boundArgNames(), call.args(),
                                        pm.argStorageNs(), pm.argStoragePath(), pm.argEntityTarget(), pm.argEntityPath(),
                                        List.of(), false, null, null, borrowSafe);
                            } else {
                                List<String> targetParams = callee.params().stream().map(MacroParamSchema::name).toList();
                                boolean borrowSafe = isMacroStorageBorrowSafe(
                                        pm.argStorageNs(), pm.argStoragePath(), pm.target(), false, pack, effects);
                                desc = new MacroCallDesc(pm.target(), pm.boundArgNames(), call.args(),
                                        pm.argStorageNs(), pm.argStoragePath(), pm.argEntityTarget(), pm.argEntityPath(),
                                        targetParams, false, null, null, borrowSafe);
                                if (pm.argStorageNs() == null && pm.argEntityTarget() == null && !targetParams.isEmpty()) {
                                    prepacked = tryPrepackConstantMacroArgs(pm.boundArgNames(), call.args(), targetParams);
                                }
                            }
                        }
                        case Callee.DynamicMacro dm -> {
                            containsOpaqueBarrier = true;
                            emit(new LoweredInst.CtxMaterialize(line));
                            desc = new MacroCallDesc(dm.target(), dm.inlineArgNames(), call.args(),
                                    dm.argStorageNs(), dm.argStoragePath(), dm.argEntityTarget(), dm.argEntityPath(), List.of());
                        }
                        case Callee.TagMacro tm -> {
                            emit(new LoweredInst.CtxMaterialize(line));
                            boolean borrowSafe = isMacroStorageBorrowSafe(
                                    tm.argStorageNs(), tm.argStoragePath(), tm.tagId(), true, pack, effects);
                            desc = new MacroCallDesc(tm.tagId(), tm.boundArgNames(), call.args(),
                                    tm.argStorageNs(), tm.argStoragePath(), tm.argEntityTarget(), tm.argEntityPath(),
                                    List.of(), true, tm.argBlockPos(), tm.argBlockPath(), borrowSafe);
                        }
                        case Callee.DynamicTarget dt -> {
                            containsOpaqueBarrier = true;
                            emit(new LoweredInst.CtxMaterialize(line));
                        }
                    }

                    boolean calleeMayRet = effects == null || effects.calleeMaySetReturn(call.target());
                    emit(new LoweredInst.CallInst(effectiveTarget, call.args(), call.callSiteId(),
                            desc, prepacked, needResult && calleeMayRet, exitBlockId, line,
                            insideReturnRun, calleeMayRet));
                    emitLoadMask(reloadMask, line);
                    if (needResult && calleeMayRet) emitCalleeReturnCommit(line, insideReturnRun);
                }
                case IrOp.Intrinsic intr -> {
                    for (Expr a : intr.args()) recordExprLocals(a);
                    if (intr.dstLocal() >= 0) recordLocal(intr.dstLocal(), intr.desc().returnType());

                    if (enableCfgInlining
                            && intr.desc() == OpRegistry.CALL_FUNCTION_PRED
                            && intr.dstLocal() >= 0
                            && !intr.args().isEmpty()
                            && intr.args().get(0) instanceof Expr.Const con
                            && con.value() instanceof Callee predCallee
                            && tryLowerCallFunctionPred(predCallee, intr.dstLocal(), line, insideReturnRun, topLevelCapture)) {
                        return;
                    }

                    OpDesc desc = intr.desc();
                    if (strictQuota && desc.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }

                    EffectSummary eff = effects.analyzeOp(intr);
                    boolean isPromotedScoreIntr = isDirectPromotedScoreIntrinsic(intr);
                    long flushMask = 0L;
                    long reloadMask = 0L;

                    if (eff.opaqueWorldBarrier()) {
                        containsOpaqueBarrier = true;
                        flushMask = allPromotedMask();
                        reloadMask = allPromotedMask();
                    } else if (!isPromotedScoreIntr && !promoted.isEmpty()) {
                        flushMask = eff.scoreFlushMask(promoted, pack);
                        reloadMask = eff.scoreReloadMask(promoted, pack);
                    }
                    if (!promoted.isEmpty() && flushMask != allPromotedMask()) {
                        for (Expr arg : intr.args()) {
                            flushMask |= exprScoreFlushMask(arg);
                        }
                    }

                    emitFlushMask(flushMask, line);
                    if (desc.materializeCtx()) emit(new LoweredInst.CtxMaterialize(line));

                    if ((desc == OpRegistry.SCORE_DIV || desc == OpRegistry.SCORE_MOD)
                            && intr.args().size() >= 2
                            && intr.args().get(0) instanceof Expr.Const cDst && cDst.value() instanceof ScoreSlot dstSlot
                            && intr.args().get(1) instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sc
                            && !sc.slot().equals(dstSlot)) {
                        int dstPromIdx = promotedIdx(dstSlot);
                        List<Expr> ensureArgs = dstPromIdx >= 0
                                ? List.of(Expr.Const.ofObj(sc.slot()))
                                : List.of(Expr.Const.ofObj(sc.slot()), Expr.Const.ofObj(dstSlot));
                        emit(new LoweredInst.IntrinsicInst(OpRegistry.SCORE_ENSURE_PRESENT,
                                ensureArgs, -1, false, line));
                    }
                    boolean cap = needResult && desc.producesResult();
                    boolean intrReturnRun = insideReturnRun
                            && (desc == OpRegistry.FN_INVOKE_RESOLVED || desc == OpRegistry.FN_INVOKE_RESOLVED_WITH_DATA);
                    InlineFrame activeInline = inlineStack.peek();
                    boolean explicitRet = activeInline != null && mayTriggerOpaqueReturn(desc, intr.args(), pack);
                    emit(new LoweredInst.IntrinsicInst(desc, intr.args(), intr.dstLocal(), cap, line, intrReturnRun, explicitRet));

                    emitLoadMask(reloadMask, line);
                    if (cap) emitStoreCommits(line);
                    if (explicitRet) {
                        int contBlock = newBlock();
                        if (detachedReturnRunStores.isEmpty()) {
                            emit(new LoweredInst.BranchIfCalleeReturned(
                                    activeInline.rawReturnBlockId(), contBlock, activeInline.needReturnValues(), true, line));
                        } else {
                            int commitDetachedBlock = newBlock();
                            emit(new LoweredInst.BranchIfCalleeReturned(
                                    commitDetachedBlock, contBlock, true, true, line));
                            setCurrent(commitDetachedBlock);
                            for (List<ActiveStore> detached : detachedReturnRunStores) {
                                emitStoreCommitList(detached, line);
                            }
                            emit(new LoweredInst.Jump(activeInline.rawReturnBlockId(), line));
                        }
                        setCurrent(contBlock);
                    }
                }
            }
        }

        // ---- Layer-2 Lowering-Time CFG Inlining, Multi-Target Tag Devirtualization & Predicate Lowering ----

        private boolean canInlineNow() {
            return enableCfgInlining
                    && inlineStack.size() < MAX_INLINE_DEPTH
                    && blocks.size() < MAX_TOTAL_BLOCKS;
        }

        private IrFunction findInlinableCallee(ResourceId targetId, Callee.ParamMacro pm, List<Expr> callArgs) {
            if (!canInlineNow()) return null;
            boolean inLoopOrFork = enclosingLoopDepth > 0 || forkLoopDepth > 0;
            return checkInlinableCallee(
                    targetId, pm, callArgs, pack, callGraph, activeInlineFns,
                    inlineStack.size(), inLoopOrFork, totalInlinedOps,
                    estimatedMethodBytes, callerStartedOversized);
        }

        private boolean tryLowerCallInlinedOrDevirt(
                IrOp.Call call,
                boolean needResult,
                boolean insideReturnRun,
                boolean topLevelCapture
        ) {
            int line = call.sourceLine();
            if (call.target() instanceof Callee.Direct d) {
                IrFunction callee = findInlinableCallee(d.target(), null, null);
                if (callee == null) return false;
                lowerSingleInlinedCall(callee, null, needResult, insideReturnRun, topLevelCapture, line);
                return true;
            }
            if (call.target() instanceof Callee.ParamMacro pm) {
                IrFunction callee = findInlinableCallee(pm.target(), pm, call.args());
                if (callee == null) return false;
                Map<String, Expr> subst = evaluateAndBuildMacroSubst(callee, pm, call.args(), line);
                lowerSingleInlinedCall(callee, subst, needResult, insideReturnRun, topLevelCapture, line);
                return true;
            }
            if (call.target() instanceof Callee.Tag t) {
                List<ResourceId> targets = resolveDevirtPlainTagTargets(t.tagId(), pack);
                if (targets == null) return false;
                lowerDevirtTagCall(targets, call.callSiteId(), needResult, insideReturnRun, topLevelCapture, line);
                return true;
            }
            return false;
        }

        private Map<String, Expr> evaluateAndBuildMacroSubst(
                IrFunction callee,
                Callee.ParamMacro pm,
                List<Expr> callArgs,
                int line
        ) {
            Map<String, Expr> boundByName = new HashMap<>(pm.boundArgNames().size() * 2);
            for (int i = 0; i < pm.boundArgNames().size(); i++) {
                boundByName.put(pm.boundArgNames().get(i), callArgs.get(i));
            }
            Map<String, Expr> subst = new HashMap<>(callee.params().size() * 2);
            for (MacroParamSchema p : callee.params()) {
                Expr rawArg = boundByName.get(p.name());
                if (rawArg instanceof Expr.Const) {
                    subst.put(p.name(), rawArg);
                } else {
                    recordExprLocals(rawArg);
                    if (!promoted.isEmpty()) {
                        emitFlushMask(exprScoreFlushMask(rawArg), line);
                    }
                    int argLocalId = allocSyntheticLocal(rawArg.type());
                    StateLoc.Local argLoc = new StateLoc.Local(argLocalId, rawArg.type());
                    emit(new LoweredInst.WriteStateInst(argLoc, rawArg, -1, false, line));
                    subst.put(p.name(), new Expr.Load(argLoc, rawArg.type()));
                }
            }
            return subst;
        }

        private void lowerSingleInlinedCall(
                IrFunction callee,
                Map<String, Expr> macroSubst,
                boolean needResult,
                boolean insideReturnRun,
                boolean topLevelCapture,
                int line
        ) {
            boolean preserveLR = insideReturnRun || topLevelCapture;
            int savedSucc = -1;
            int savedVal = -1;
            if (preserveLR) {
                savedSucc = allocSyntheticLocal(ValueType.BOOL);
                savedVal = allocSyntheticLocal(ValueType.INT);
                emit(new LoweredInst.ReadLastResult(savedSucc, savedVal, line));
            }

            // Inside an IrOp.Loop's unconditional header block (non-strictQuota, outside ForEachEntity),
            // fold the inlined helper's quota cost into the loop header's batched QuotaCheck so tight
            // tail-rec loops calling pure helpers avoid a redundant per-iteration QuotaCheck & DSE barrier.
            boolean foldedLoopQuota = false;
            if (!strictQuota && forkLoopDepth == 0 && !loopStack.isEmpty()) {
                LoopTarget enclosingLoop = loopStack.peek();
                if (currentBlock == enclosingLoop.headerBlockId() && enclosingLoop.headerQuotaIdx() >= 0) {
                    List<LoweredInst> hdrInsts = blocks.get(enclosingLoop.headerBlockId());
                    if (enclosingLoop.headerQuotaIdx() < hdrInsts.size()
                            && hdrInsts.get(enclosingLoop.headerQuotaIdx()) instanceof LoweredInst.QuotaCheck hdrQc) {
                        int addedWeight = Math.max(1, callee.body().totalOpCount());
                        hdrInsts.set(enclosingLoop.headerQuotaIdx(), new LoweredInst.QuotaCheck(
                                hdrQc.weight() + addedWeight, hdrQc.bailoutBlockId(),
                                hdrQc.strictOnly(), hdrQc.unconditional(), hdrQc.sourceLine()));
                        foldedLoopQuota = true;
                    }
                }
            }
            if (!foldedLoopQuota) {
                emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
            }

            // Straight-line fast path: when caller doesn't capture results or preserve lastResult,
            // and the callee has no Ctx writes and no direct Return / opaque-return exit, inline
            // straight into currentBlock with zero trampoline blocks or jumps.
            if (!needResult && !preserveLR) {
                if (collectDirectCtxWriteMask(callee.body()) == 0
                        && !regionHasDirectReturnOrOpaqueReturn(callee.body(), pack)) {
                    lowerInlinedBody(callee, macroSubst, -1, -1, false, line);
                    return;
                }
                int mergeBlock = newBlock();
                lowerInlinedBody(callee, macroSubst, mergeBlock, mergeBlock, false, line);
                setCurrent(mergeBlock);
                return;
            }

            int retBlock = newBlock();
            int noRetBlock = newBlock();
            int mergeBlock = newBlock();

            lowerInlinedBody(callee, macroSubst, retBlock, noRetBlock, needResult, line);

            setCurrent(retBlock);
            if (needResult) {
                emitStoreCommits(line);
                if (!insideReturnRun) {
                    emit(new LoweredInst.QuotaCheck(0, exitBlockId, false, true, line));
                }
            }
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(noRetBlock);
            if (preserveLR) {
                emit(new LoweredInst.WriteLastResult(
                        new Expr.Load(new StateLoc.Local(savedSucc, ValueType.BOOL), ValueType.BOOL),
                        new Expr.Load(new StateLoc.Local(savedVal, ValueType.INT), ValueType.INT),
                        line));
            }
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(mergeBlock);
        }

        private void lowerDevirtTagCall(
                List<ResourceId> targets,
                int callSiteId,
                boolean needResult,
                boolean insideReturnRun,
                boolean topLevelCapture,
                int line
        ) {
            if (targets.isEmpty()) {
                emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                return;
            }
            if (targets.size() == 1) {
                ResourceId only = targets.get(0);
                IrFunction callee = findInlinableCallee(only, null, null);
                if (callee != null) {
                    lowerSingleInlinedCall(callee, null, needResult, insideReturnRun, topLevelCapture, line);
                } else {
                    emitDirectCallMember(only, callSiteId, needResult, insideReturnRun, line);
                }
                return;
            }

            inlinedAny = true;
            boolean anyMemberMayReturn = false;
            if (needResult) {
                for (ResourceId tid : targets) {
                    if (effects == null || effects.calleeMaySetReturn(tid)) {
                        anyMemberMayReturn = true;
                        break;
                    }
                }
            }
            if (!needResult || !anyMemberMayReturn) {
                for (ResourceId tid : targets) {
                    IrFunction callee = findInlinableCallee(tid, null, null);
                    if (callee != null) {
                        int afterMember = newBlock();
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                        lowerInlinedBody(callee, null, afterMember, afterMember, false, line);
                        setCurrent(afterMember);
                    } else {
                        emitDirectCallMember(tid, callSiteId, false, false, line);
                    }
                }
                return;
            }

            boolean preserveLR = insideReturnRun || topLevelCapture;
            int savedSucc = -1;
            int savedVal = -1;
            if (preserveLR) {
                savedSucc = allocSyntheticLocal(ValueType.BOOL);
                savedVal = allocSyntheticLocal(ValueType.INT);
                emit(new LoweredInst.ReadLastResult(savedSucc, savedVal, line));
            }

            if (insideReturnRun) {
                int tagRetBlock = newBlock();
                int tagMergeBlock = newBlock();
                for (ResourceId tid : targets) {
                    int nextMember = newBlock();
                    emitMemberCallBranching(tid, callSiteId, tagRetBlock, nextMember, true, line);
                    setCurrent(nextMember);
                }
                // No member returned -> restore saved (lastSuccess, lastResult)
                emit(new LoweredInst.WriteLastResult(
                        new Expr.Load(new StateLoc.Local(savedSucc, ValueType.BOOL), ValueType.BOOL),
                        new Expr.Load(new StateLoc.Local(savedVal, ValueType.INT), ValueType.INT),
                        line));
                emit(new LoweredInst.Jump(tagMergeBlock, line));

                setCurrent(tagRetBlock);
                if (!activeStores.isEmpty()) {
                    emitStoreCommits(line);
                }
                emit(new LoweredInst.Jump(tagMergeBlock, line));

                setCurrent(tagMergeBlock);
                return;
            }

            // Normal mode with needResult: execute all tag members and aggregate (anyRet, anySucc |= s, sumVal += v)
            int anyRetId = allocSyntheticLocal(ValueType.BOOL);
            int accSuccId = allocSyntheticLocal(ValueType.BOOL);
            int accValId = allocSyntheticLocal(ValueType.INT);
            StateLoc.Local anyRetLoc = new StateLoc.Local(anyRetId, ValueType.BOOL);
            StateLoc.Local accSuccLoc = new StateLoc.Local(accSuccId, ValueType.BOOL);
            StateLoc.Local accValLoc = new StateLoc.Local(accValId, ValueType.INT);
            emit(new LoweredInst.WriteStateInst(anyRetLoc, Expr.FALSE, -1, false, line));
            emit(new LoweredInst.WriteStateInst(accSuccLoc, Expr.FALSE, -1, false, line));
            emit(new LoweredInst.WriteStateInst(accValLoc, Expr.ZERO_INT, -1, false, line));

            int tmpSuccId = allocSyntheticLocal(ValueType.BOOL);
            int tmpValId = allocSyntheticLocal(ValueType.INT);
            StateLoc.Local tmpSuccLoc = new StateLoc.Local(tmpSuccId, ValueType.BOOL);
            StateLoc.Local tmpValLoc = new StateLoc.Local(tmpValId, ValueType.INT);

            for (ResourceId tid : targets) {
                int memberRet = newBlock();
                int memberAfter = newBlock();
                emitMemberCallBranching(tid, callSiteId, memberRet, memberAfter, true, line);

                setCurrent(memberRet);
                emit(new LoweredInst.ReadLastResult(tmpSuccId, tmpValId, line));
                emit(new LoweredInst.WriteStateInst(anyRetLoc, Expr.TRUE, -1, false, line));
                emit(new LoweredInst.WriteStateInst(accSuccLoc,
                        new Expr.Binary(Expr.BinaryOp.OR,
                                new Expr.Load(accSuccLoc, ValueType.BOOL),
                                new Expr.Load(tmpSuccLoc, ValueType.BOOL),
                                ValueType.BOOL),
                        -1, false, line));
                emit(new LoweredInst.WriteStateInst(accValLoc,
                        new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(accValLoc, ValueType.INT),
                                new Expr.Load(tmpValLoc, ValueType.INT),
                                ValueType.INT),
                        -1, false, line));
                emit(new LoweredInst.Jump(memberAfter, line));

                setCurrent(memberAfter);
            }

            int commitBlock = newBlock();
            int noCommitBlock = newBlock();
            int mergeBlock = newBlock();
            emit(new LoweredInst.CondBranch(new Expr.Load(anyRetLoc, ValueType.BOOL),
                    commitBlock, noCommitBlock, false, line));

            setCurrent(commitBlock);
            emit(new LoweredInst.WriteLastResult(
                    new Expr.Load(accSuccLoc, ValueType.BOOL),
                    new Expr.Load(accValLoc, ValueType.INT),
                    line));
            emitStoreCommits(line);
            emit(new LoweredInst.QuotaCheck(0, exitBlockId, false, true, line));
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(noCommitBlock);
            if (preserveLR) {
                emit(new LoweredInst.WriteLastResult(
                        new Expr.Load(new StateLoc.Local(savedSucc, ValueType.BOOL), ValueType.BOOL),
                        new Expr.Load(new StateLoc.Local(savedVal, ValueType.INT), ValueType.INT),
                        line));
            }
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(mergeBlock);
        }

        private boolean tryLowerCallFunctionPred(
                Callee predCallee,
                int dstLocal,
                int line,
                boolean insideReturnRun,
                boolean topLevelCapture
        ) {
            List<ResourceId> targets;
            if (predCallee instanceof Callee.Direct d) {
                IrFunction fnTarget = pack.function(d.target());
                if (fnTarget == null || fnTarget.kind() != FunctionKind.PLAIN) return false;
                targets = List.of(d.target());
            } else if (predCallee instanceof Callee.Tag t) {
                targets = resolveDevirtPlainTagTargets(t.tagId(), pack);
                if (targets == null) return false;
            } else {
                return false;
            }

            inlinedAny = true;
            StateLoc.Local dstLoc = new StateLoc.Local(dstLocal, ValueType.BOOL);
            emit(new LoweredInst.WriteStateInst(dstLoc, Expr.FALSE, -1, false, line));
            if (targets.isEmpty()) {
                return true;
            }

            boolean preserveLR = !activeStores.isEmpty() || insideReturnRun || topLevelCapture;
            int savedSucc = -1;
            int savedVal = -1;
            if (preserveLR) {
                savedSucc = allocSyntheticLocal(ValueType.BOOL);
                savedVal = allocSyntheticLocal(ValueType.INT);
                emit(new LoweredInst.ReadLastResult(savedSucc, savedVal, line));
            }

            int predDoneBlock = newBlock();
            int retValLocal = allocSyntheticLocal(ValueType.INT);
            StateLoc.Local retValLoc = new StateLoc.Local(retValLocal, ValueType.INT);

            for (ResourceId tid : targets) {
                int memberRet = newBlock();
                int nextMember = newBlock();
                emitMemberCallBranching(tid, -1, memberRet, nextMember, true, line);

                setCurrent(memberRet);
                emit(new LoweredInst.ReadLastResult(-1, retValLocal, line));
                emit(new LoweredInst.WriteStateInst(dstLoc,
                        new Expr.Binary(Expr.BinaryOp.NE,
                                new Expr.Load(retValLoc, ValueType.INT),
                                Expr.ZERO_INT,
                                ValueType.BOOL),
                        -1, false, line));
                emit(new LoweredInst.Jump(predDoneBlock, line));

                setCurrent(nextMember);
            }
            emit(new LoweredInst.Jump(predDoneBlock, line));

            setCurrent(predDoneBlock);
            if (preserveLR) {
                emit(new LoweredInst.WriteLastResult(
                        new Expr.Load(new StateLoc.Local(savedSucc, ValueType.BOOL), ValueType.BOOL),
                        new Expr.Load(new StateLoc.Local(savedVal, ValueType.INT), ValueType.INT),
                        line));
            }
            return true;
        }

        /**
         * Emits either an inlined body or a direct {@link LoweredInst.CallInst} for a single plain target
         * {@code tid}, transferring control to {@code onReturnBlock} (with callee's return result in
         * {@code lastSuccess}/{@code lastResult} when {@code needReturnValues}) or {@code onNoReturnBlock}.
         */
        private void emitMemberCallBranching(
                ResourceId tid,
                int callSiteId,
                int onReturnBlock,
                int onNoReturnBlock,
                boolean needReturnValues,
                int line
        ) {
            IrFunction callee = findInlinableCallee(tid, null, null);
            emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
            if (callee != null) {
                lowerInlinedBody(callee, null, onReturnBlock, onNoReturnBlock, needReturnValues, line);
                return;
            }
            Callee.Direct direct = new Callee.Direct(tid);
            long flushMask = 0L;
            long reloadMask = 0L;
            if (!promoted.isEmpty()) {
                EffectSummary callEff = effects != null ? effects.functionEffect(tid) : EffectSummary.OPAQUE_BARRIER;
                flushMask = callEff.scoreFlushMask(promoted, pack);
                reloadMask = callEff.scoreReloadMask(promoted, pack);
            }
            boolean calleeMayRet = effects == null || effects.calleeMaySetReturn(tid);
            emitFlushMask(flushMask, line);
            emit(new LoweredInst.CallInst(direct, List.of(), callSiteId, null, null,
                    calleeMayRet, exitBlockId, line, false, calleeMayRet));
            emitLoadMask(reloadMask, line);
            if (calleeMayRet) {
                emit(new LoweredInst.BranchIfCalleeReturned(
                        onReturnBlock, onNoReturnBlock, needReturnValues, true, line));
            } else {
                emit(new LoweredInst.Jump(onNoReturnBlock, line));
            }
        }

        private void emitDirectCallMember(
                ResourceId tid,
                int callSiteId,
                boolean needResult,
                boolean insideReturnRun,
                int line
        ) {
            Callee.Direct direct = new Callee.Direct(tid);
            emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
            long flushMask = 0L;
            long reloadMask = 0L;
            if (!promoted.isEmpty()) {
                EffectSummary callEff = effects != null ? effects.functionEffect(tid) : EffectSummary.OPAQUE_BARRIER;
                flushMask = callEff.scoreFlushMask(promoted, pack);
                reloadMask = callEff.scoreReloadMask(promoted, pack);
            }
            boolean calleeMayRet = effects == null || effects.calleeMaySetReturn(tid);
            emitFlushMask(flushMask, line);
            emit(new LoweredInst.CallInst(direct, List.of(), callSiteId, null, null,
                    needResult && calleeMayRet, exitBlockId, line, insideReturnRun, calleeMayRet));
            emitLoadMask(reloadMask, line);
            if (needResult && calleeMayRet) emitCalleeReturnCommit(line, insideReturnRun);
        }

        private void lowerInlinedBody(
                IrFunction callee,
                Map<String, Expr> macroSubst,
                int onReturnBlock,
                int onNoReturnBlock,
                boolean needReturnValues,
                int line
        ) {
            inlinedAny = true;
            totalInlinedOps += weightedInlineCost(callee.body());
            estimatedMethodBytes += estimatedInlineByteDelta(callee.body());

            int calleeMaxLocal = findMaxLocalId(callee.body());
            int localOffset = calleeMaxLocal >= 0 ? nextSyntheticLocalId : 0;
            if (calleeMaxLocal >= 0) {
                nextSyntheticLocalId += (calleeMaxLocal + 1);
            }
            Region preparedBody = remapAndSubstRegion(callee.body(), localOffset, macroSubst);

            int ctxSaveMask = collectDirectCtxWriteMask(preparedBody);
            int ctxSaveSlot = ctxSaveMask != 0 ? acquireCtxSaveSlot() : -1;
            if (ctxSaveMask != 0) {
                emit(new LoweredInst.CtxSave(ctxSaveSlot, ctxSaveMask, line));
            }

            int rawRetBlock = ctxSaveMask != 0 ? newBlock() : onReturnBlock;
            int rawNoRetBlock = ctxSaveMask != 0 ? newBlock() : onNoReturnBlock;

            // Isolate caller's activeStores, detachedReturnRunStores, and loopStack from the inlined callee frame
            List<ActiveStore> savedStores = activeStores.isEmpty() ? List.of() : new ArrayList<>(activeStores);
            activeStores.clear();
            List<List<ActiveStore>> savedDetached = detachedReturnRunStores.isEmpty()
                    ? List.of() : new ArrayList<>(detachedReturnRunStores);
            detachedReturnRunStores.clear();
            List<LoopTarget> savedLoops = loopStack.isEmpty() ? List.of() : new ArrayList<>(loopStack);
            loopStack.clear();

            inlineStack.push(new InlineFrame(callee.id(), rawRetBlock, needReturnValues));
            activeInlineFns.add(callee.id());
            try {
                lowerRegion(preparedBody, false);
                if (rawNoRetBlock >= 0 && !isTerminated()) {
                    emit(new LoweredInst.Jump(rawNoRetBlock, line));
                }
            } finally {
                activeInlineFns.remove(callee.id());
                inlineStack.pop();
                for (int i = savedLoops.size() - 1; i >= 0; i--) loopStack.push(savedLoops.get(i));
                for (int i = savedDetached.size() - 1; i >= 0; i--) detachedReturnRunStores.push(savedDetached.get(i));
                for (int i = savedStores.size() - 1; i >= 0; i--) activeStores.push(savedStores.get(i));
            }

            if (ctxSaveMask != 0) {
                setCurrent(rawRetBlock);
                emit(new LoweredInst.CtxRestore(ctxSaveSlot, ctxSaveMask, line));
                emit(new LoweredInst.Jump(onReturnBlock, line));

                if (rawNoRetBlock != rawRetBlock) {
                    setCurrent(rawNoRetBlock);
                    emit(new LoweredInst.CtxRestore(ctxSaveSlot, ctxSaveMask, line));
                    emit(new LoweredInst.Jump(onNoReturnBlock, line));
                }
                releaseCtxSaveSlot(ctxSaveSlot);
            }
        }

        private static boolean regionHasDirectReturnOrOpaqueReturn(Region region, IrPack pack) {
            for (IrOp op : region.ops()) {
                if (op instanceof IrOp.Return) {
                    return true;
                }
                if (op instanceof IrOp.Intrinsic intr && mayTriggerOpaqueReturn(intr.desc(), intr.args(), pack)) {
                    return true;
                }
                for (Region child : op.childRegions()) {
                    if (regionHasDirectReturnOrOpaqueReturn(child, pack)) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static int collectDirectCtxWriteMask(Region region) {
            int mask = 0;
            for (IrOp op : region.ops()) {
                if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                    mask |= c.slot().ctxMask();
                }
                for (Region child : op.childRegions()) {
                    mask |= collectDirectCtxWriteMask(child);
                }
            }
            return mask;
        }

        private static Region remapAndSubstRegion(Region region, int localOffset, Map<String, Expr> macroSubst) {
            if (localOffset == 0 && (macroSubst == null || macroSubst.isEmpty())) return region;
            List<IrOp> ops = region.ops();
            if (ops.isEmpty()) return region;
            List<IrOp> out = new ArrayList<>(ops.size());
            boolean changed = false;
            for (IrOp op : ops) {
                IrOp mapped = remapAndSubstOp(op, localOffset, macroSubst);
                if (mapped != op) changed = true;
                out.add(mapped);
            }
            return changed ? new Region(out) : region;
        }

        private static IrOp remapAndSubstOp(IrOp op, int localOffset, Map<String, Expr> macroSubst) {
            return switch (op) {
                case IrOp.If g -> {
                    Expr nc = remapAndSubstExpr(g.cond(), localOffset, macroSubst);
                    Region nt = remapAndSubstRegion(g.thenBody(), localOffset, macroSubst);
                    Region ne = remapAndSubstRegion(g.elseBody(), localOffset, macroSubst);
                    yield (nc == g.cond() && nt == g.thenBody() && ne == g.elseBody())
                            ? g : new IrOp.If(nc, nt, ne, g.countsQuota(), g.sourceLine());
                }
                case IrOp.Switch sw -> {
                    Expr ns = remapAndSubstExpr(sw.scrutinee(), localOffset, macroSubst);
                    boolean ch = ns != sw.scrutinee();
                    List<IrOp.SwitchCase> cases = new ArrayList<>(sw.cases().size());
                    for (IrOp.SwitchCase sc : sw.cases()) {
                        Region nb = remapAndSubstRegion(sc.body(), localOffset, macroSubst);
                        if (nb != sc.body()) ch = true;
                        cases.add(nb == sc.body() ? sc : new IrOp.SwitchCase(sc.key(), nb));
                    }
                    Region nd = remapAndSubstRegion(sw.defaultBody(), localOffset, macroSubst);
                    if (nd != sw.defaultBody()) ch = true;
                    yield ch ? new IrOp.Switch(ns, cases, nd, sw.sourceLine()) : sw;
                }
                case IrOp.Loop l -> {
                    Region nb = remapAndSubstRegion(l.body(), localOffset, macroSubst);
                    yield nb == l.body() ? l : new IrOp.Loop(nb, l.quotaWeight(), l.propagateReturn(), l.sourceLine());
                }
                case IrOp.LoopControl lc -> lc;
                case IrOp.Return r -> {
                    Expr nv = r.value() != null ? remapAndSubstExpr(r.value(), localOffset, macroSubst) : null;
                    Region nr = r.isRunWrapper() ? remapAndSubstRegion(r.runBody(), localOffset, macroSubst) : r.runBody();
                    yield (nv == r.value() && nr == r.runBody())
                            ? r : new IrOp.Return(nv, r.isFail(), r.isRunWrapper(), nr, r.sourceLine());
                }
                case IrOp.ForEachEntity f -> {
                    int newElem = f.elemLocal() + localOffset;
                    Region nb = remapAndSubstRegion(f.body(), localOffset, macroSubst);
                    yield (newElem == f.elemLocal() && nb == f.body())
                            ? f : new IrOp.ForEachEntity(f.selector(), f.relation(), newElem, nb, f.sourceLine());
                }
                case IrOp.CaptureResult cr -> {
                    StateLoc ns = remapLoc(cr.sink(), localOffset);
                    Region nb = remapAndSubstRegion(cr.body(), localOffset, macroSubst);
                    yield (ns == cr.sink() && nb == cr.body())
                            ? cr : new IrOp.CaptureResult(cr.mode(), ns, cr.numericType(), cr.scale(), nb, cr.sourceLine());
                }
                case IrOp.WriteState ws -> {
                    StateLoc nt = remapLoc(ws.target(), localOffset);
                    Expr nv = remapAndSubstExpr(ws.value(), localOffset, macroSubst);
                    yield (nt == ws.target() && nv == ws.value())
                            ? ws : new IrOp.WriteState(nt, nv, ws.countsQuota(), ws.sourceLine(), ws.ensurePresentSrc());
                }
                case IrOp.Call c -> {
                    Callee nt = remapCallee(c.target(), localOffset);
                    boolean ch = nt != c.target();
                    List<Expr> na = new ArrayList<>(c.args().size());
                    for (Expr a : c.args()) {
                        Expr ma = remapAndSubstExpr(a, localOffset, macroSubst);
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
                        Expr ma = remapAndSubstExpr(a, localOffset, macroSubst);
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

        private static NbtValueExpr remapAndSubstNbt(NbtValueExpr nbt, int localOffset, Map<String, Expr> macroSubst) {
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
                    NbtValueExpr src = remapAndSubstNbt(ss.source(), localOffset, macroSubst);
                    Expr st = remapAndSubstExpr(ss.start(), localOffset, macroSubst);
                    Expr en = remapAndSubstExpr(ss.end(), localOffset, macroSubst);
                    yield (src == ss.source() && st == ss.start() && en == ss.end())
                            ? ss : new NbtValueExpr.StringSlice(src, st, en);
                }
                case NbtValueExpr.MacroTemplateCompound c -> {
                    boolean ch = false;
                    Map<String, NbtValueExpr> next = new LinkedHashMap<>(c.entries().size());
                    for (var e : c.entries().entrySet()) {
                        NbtValueExpr mv = remapAndSubstNbt(e.getValue(), localOffset, macroSubst);
                        if (mv != e.getValue()) ch = true;
                        next.put(e.getKey(), mv);
                    }
                    yield ch ? new NbtValueExpr.MacroTemplateCompound(next) : c;
                }
                case NbtValueExpr.MacroTemplateList l -> {
                    boolean ch = false;
                    List<NbtValueExpr> next = new ArrayList<>(l.elements().size());
                    for (NbtValueExpr elem : l.elements()) {
                        NbtValueExpr mv = remapAndSubstNbt(elem, localOffset, macroSubst);
                        if (mv != elem) ch = true;
                        next.add(mv);
                    }
                    yield ch ? new NbtValueExpr.MacroTemplateList(next) : l;
                }
            };
        }

        private static Expr remapAndSubstExpr(Expr expr, int localOffset, Map<String, Expr> macroSubst) {
            if (expr == null) return null;
            return switch (expr) {
                case Expr.MacroArg ma -> {
                    if (macroSubst != null) {
                        Expr sub = macroSubst.get(ma.paramName());
                        if (sub != null) yield sub;
                    }
                    yield ma;
                }
                case Expr.Load ld -> {
                    StateLoc nl = remapLoc(ld.loc(), localOffset);
                    yield nl == ld.loc() ? ld : new Expr.Load(nl, ld.type());
                }
                case Expr.HasState hs -> {
                    StateLoc nl = remapLoc(hs.loc(), localOffset);
                    yield nl == hs.loc() ? hs : new Expr.HasState(nl);
                }
                case Expr.NbtTemplate nt -> {
                    NbtValueExpr nn = remapAndSubstNbt(nt.template(), localOffset, macroSubst);
                    yield nn == nt.template() ? nt : new Expr.NbtTemplate(nn);
                }
                case Expr.Const c -> {
                    Object v = c.value();
                    if (v instanceof EntityRef ref) {
                        EntityRef nr = remapEntityRef(ref, localOffset);
                        yield nr == ref ? c : new Expr.Const(nr, c.type());
                    }
                    if (v instanceof NbtValueExpr nbt) {
                        NbtValueExpr nn = remapAndSubstNbt(nbt, localOffset, macroSubst);
                        yield nn == nbt ? c : new Expr.Const(nn, c.type());
                    }
                    if (v instanceof Expr embedded) {
                        Expr ne = remapAndSubstExpr(embedded, localOffset, macroSubst);
                        yield ne == embedded ? c : new Expr.Const(ne, c.type());
                    }
                    if (v instanceof Callee callee) {
                        Callee nc = remapCallee(callee, localOffset);
                        yield nc == callee ? c : new Expr.Const(nc, c.type());
                    }
                    yield c;
                }
                case Expr.Unary ignored -> expr.mapChildren(ch -> remapAndSubstExpr(ch, localOffset, macroSubst));
                case Expr.Binary ignored -> expr.mapChildren(ch -> remapAndSubstExpr(ch, localOffset, macroSubst));
                case Expr.InRange ignored -> expr.mapChildren(ch -> remapAndSubstExpr(ch, localOffset, macroSubst));
                case Expr.LocalDir ignored -> expr.mapChildren(ch -> remapAndSubstExpr(ch, localOffset, macroSubst));
                case Expr.Vec3 ignored -> expr.mapChildren(ch -> remapAndSubstExpr(ch, localOffset, macroSubst));
                case Expr.Query ignored -> expr.mapChildren(ch -> remapAndSubstExpr(ch, localOffset, macroSubst));
            };
        }

        private record ForkBodyGuardInfo(boolean bodyMayReturn, int hoistedQuotaPerIter, int removableQuotaInstIdx) {}

        /**
         * Inspects the lowered blocks {@code [bodyBlock .. bodyEndExclusive - 1]} of a {@link IrOp.ForEachEntity}
         * loop to determine:
         * <ol>
         *   <li>Whether the body can ever set {@code state.hasReturned = true} (eliding per-iter return check)</li>
         *   <li>Whether {@code remainingForks} and (optionally) a sole leading {@code QuotaCheck(1)} can be
         *       hoisted out of the loop into {@link LoweredInst.ForkLoopBegin} with 100% bit-exact exhaustion semantics</li>
         * </ol>
         */
        private ForkBodyGuardInfo analyzeForkLoopBodyForHoisting(int bodyBlock, int bodyEndExclusive) {
            boolean bodyMayReturn = false;
            boolean canBatch = !strictQuota;
            int totalQuotaChecks = 0;
            int soleQuotaBlock = -1;
            int soleQuotaIdx = -1;
            LoweredInst.QuotaCheck soleQuota = null;

            for (int b = bodyBlock; b < bodyEndExclusive; b++) {
                // Skip emptyBlock and exitBlock (allocated right after bodyBlock, before inner blocks)
                if (b == bodyBlock + 1 || b == bodyBlock + 2) continue;
                List<LoweredInst> insts = blocks.get(b);
                for (int i = 0; i < insts.size(); i++) {
                    LoweredInst inst = insts.get(i);
                    if (inst instanceof LoweredInst.ReturnInst) {
                        bodyMayReturn = true;
                        canBatch = false;
                    } else if (inst instanceof LoweredInst.BranchIfCalleeReturned br) {
                        bodyMayReturn = true;
                        canBatch = false;
                    } else if (inst instanceof LoweredInst.CallInst ci) {
                        if (ci.calleeMayReturn()) {
                            bodyMayReturn = true;
                        }
                        canBatch = false;
                    } else if (inst instanceof LoweredInst.ForkLoopBegin
                            || inst instanceof LoweredInst.ForkLoopNext
                            || inst instanceof LoweredInst.LoopMarkIter) {
                        canBatch = false;
                    } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
                        OpDesc desc = ii.desc();
                        if (mayTriggerOpaqueReturn(desc, ii.args(), pack)) {
                            bodyMayReturn = true;
                            canBatch = false;
                        } else if (mayMutateExecutionBudget(desc)
                                || desc.computeEffect(ii.args(), pack).opaqueWorldBarrier()) {
                            canBatch = false;
                        }
                    } else if (inst instanceof LoweredInst.QuotaCheck qc) {
                        totalQuotaChecks++;
                        if (totalQuotaChecks == 1) {
                            soleQuotaBlock = b;
                            soleQuotaIdx = i;
                            soleQuota = qc;
                        } else {
                            canBatch = false;
                        }
                    } else if (canBatch) {
                        if (!targetsStayWithinForkBody(inst, bodyBlock, bodyEndExclusive)) {
                            canBatch = false;
                        }
                    }
                }
            }

            if (!canBatch || bodyMayReturn) {
                return new ForkBodyGuardInfo(bodyMayReturn, -1, -1);
            }
            if (totalQuotaChecks == 0) {
                return new ForkBodyGuardInfo(false, 0, -1);
            }
            if (totalQuotaChecks == 1
                    && soleQuotaBlock == bodyBlock
                    && soleQuota != null
                    && soleQuota.weight() == 1
                    && !soleQuota.strictOnly()) {
                List<LoweredInst> entryInsts = blocks.get(bodyBlock);
                boolean purePrefix = true;
                for (int i = 0; i < soleQuotaIdx; i++) {
                    LoweredInst pre = entryInsts.get(i);
                    if (pre instanceof LoweredInst.CtxSave) {
                        continue;
                    }
                    if (pre instanceof LoweredInst.WriteStateInst ws
                            && (ws.target() instanceof StateLoc.Ctx || ws.target() instanceof StateLoc.Local)
                            && !ws.captureResult()
                            && !Expr.mayHaveSideEffects(ws.value())
                            && (effects == null || !effects.analyzeExpr(ws.value()).mutatesState())) {
                        continue;
                    }
                    purePrefix = false;
                    break;
                }
                if (purePrefix) {
                    return new ForkBodyGuardInfo(false, 1, soleQuotaIdx);
                }
            }
            return new ForkBodyGuardInfo(false, -1, -1);
        }

        private static boolean mayMutateExecutionBudget(OpDesc desc) {
            return desc == OpRegistry.VANILLA_ACTION_CMD
                    || desc == OpRegistry.TEMPLATE_ACTION_CMD
                    || desc == OpRegistry.ANNOTATED_OPAQUE_CMD
                    || desc == OpRegistry.OPAQUE_ACTION
                    || desc == OpRegistry.MACRO_TEMPLATE_LINE
                    || desc == OpRegistry.ENTITY_KILL
                    || desc == OpRegistry.ITEM_ENTITY_OP
                    || desc == OpRegistry.FN_INVOKE_RESOLVED
                    || desc == OpRegistry.FN_INVOKE_RESOLVED_WITH_DATA
                    || desc == OpRegistry.CALL_FUNCTION_PRED
                    || desc == OpRegistry.QUERY_CALL_FUNCTION_DYN;
        }

        private static boolean targetsStayWithinForkBody(LoweredInst inst, int bodyBlock, int bodyEndExclusive) {
            return switch (inst) {
                case LoweredInst.Jump j -> isForkBodyBlock(j.targetBlockId(), bodyBlock, bodyEndExclusive);
                case LoweredInst.CondBranch cb ->
                        isForkBodyBlock(cb.trueBlockId(), bodyBlock, bodyEndExclusive)
                                && isForkBodyBlock(cb.falseBlockId(), bodyBlock, bodyEndExclusive);
                case LoweredInst.SwitchInst sw -> {
                    if (!isForkBodyBlock(sw.defaultBlockId(), bodyBlock, bodyEndExclusive)) yield false;
                    for (int t : sw.targetBlockIds()) {
                        if (!isForkBodyBlock(t, bodyBlock, bodyEndExclusive)) yield false;
                    }
                    yield true;
                }
                default -> true;
            };
        }

        private static boolean isForkBodyBlock(int blockId, int bodyBlock, int bodyEndExclusive) {
            return blockId >= bodyBlock && blockId < bodyEndExclusive
                    && blockId != bodyBlock + 1 && blockId != bodyBlock + 2;
        }

        private boolean isDirectPromotedScoreIntrinsic(IrOp.Intrinsic intr) {
            String n = intr.desc().name();
            if (!n.equals("score.get") && !n.equals("score.reset") && !n.equals("score.enable")
                    && !n.equals("score.div") && !n.equals("score.mod") && !n.equals("score.swap")
                    && !n.equals("score.ensure_present")) {
                return false;
            }
            if (intr.args().isEmpty() || !(intr.args().get(0) instanceof Expr.Const c) || !(c.value() instanceof ScoreSlot s)) {
                return false;
            }
            if (s.holder() instanceof ScoreHolder.Selected || s.holder() instanceof ScoreHolder.MacroHolder
                    || (s.holder() instanceof ScoreHolder.Named n1 && n1.isWildcard())) return false;
            if (n.equals("score.swap") && intr.args().size() >= 2
                    && intr.args().get(1) instanceof Expr.Const c2 && c2.value() instanceof ScoreSlot s2) {
                if (s2.holder() instanceof ScoreHolder.Selected || s2.holder() instanceof ScoreHolder.MacroHolder
                        || (s2.holder() instanceof ScoreHolder.Named n2 && n2.isWildcard())) return false;
            }
            return true;
        }

        private void emitCalleeReturnCommit(int line, boolean insideReturnRun) {
            int retBlock = newBlock();
            int noRetBlock = newBlock();
            int mergeBlock = newBlock();
            emit(new LoweredInst.BranchIfCalleeReturned(retBlock, noRetBlock, line));

            setCurrent(retBlock);
            emitStoreCommits(line);
            if (!insideReturnRun) {
                emit(new LoweredInst.QuotaCheck(0, exitBlockId, false, true, line));
            }
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(noRetBlock);
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(mergeBlock);
        }

        private long exprScoreFlushMask(Expr expr) {
            if (expr == null || promoted.isEmpty()) return 0L;
            return switch (expr) {
                case Expr.Const ignored -> 0L;
                case Expr.MacroArg ignored -> 0L;
                case Expr.Load ld -> (ld.loc() instanceof StateLoc.Score sc && promotedMap.containsKey(sc.slot()))
                        ? 0L
                        : ld.loc().readEffect(pack).scoreFlushMask(promoted, pack);
                case Expr.HasState hs -> (hs.loc() instanceof StateLoc.Score sc && promotedMap.containsKey(sc.slot()))
                        ? 0L
                        : hs.loc().readEffect(pack).scoreFlushMask(promoted, pack);
                case Expr.NbtTemplate nt -> EffectAnalyzer.analyzeNbtExpr(nt.template(), pack).scoreFlushMask(promoted, pack);
                case Expr.Unary u -> exprScoreFlushMask(u.operand());
                case Expr.Binary b -> {
                    if ((b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD)
                            && !(b.rhs() instanceof Expr.Const c && c.asInt() != 0)) {
                        yield allPromotedMask();
                    }
                    yield exprScoreFlushMask(b.lhs()) | exprScoreFlushMask(b.rhs());
                }
                case Expr.InRange ir -> exprScoreFlushMask(ir.value());
                case Expr.LocalDir ld -> exprScoreFlushMask(ld.yaw())
                        | exprScoreFlushMask(ld.pitch())
                        | exprScoreFlushMask(ld.lx())
                        | exprScoreFlushMask(ld.ly())
                        | exprScoreFlushMask(ld.lz());
                case Expr.Vec3 v -> exprScoreFlushMask(v.x())
                        | exprScoreFlushMask(v.y())
                        | exprScoreFlushMask(v.z());
                case Expr.Query q -> {
                    if (q.desc().equals(OpRegistry.PREDICATE_EVAL)
                            || q.desc().equals(OpRegistry.PREDICATE_EVAL_INLINE)
                            || q.desc().equals(OpRegistry.CALL_FUNCTION_PRED)) {
                        yield allPromotedMask();
                    }
                    long m = q.desc().computeEffect(q.args(), pack).scoreFlushMask(promoted, pack);
                    for (Expr a : q.args()) {
                        m |= exprScoreFlushMask(a);
                    }
                    yield m;
                }
            };
        }
        private static boolean isMacroStorageBorrowSafe(
                ResourceId argStorageNs,
                CompiledPath argStoragePath,
                ResourceId target,
                boolean isTag,
                IrPack pack,
                EffectAnalyzer effects
        ) {
            if (argStorageNs == null || target == null || pack == null || effects == null) {
                return false;
            }
            StorageEffect srcRead = StorageEffect.read(
                    argStorageNs, argStoragePath == null ? CompiledPath.ROOT : argStoragePath);
            if (isTag) {
                List<ResourceId> targets = pack.tagTargets(target);
                if (targets == null || targets.isEmpty()) {
                    return false;
                }
                for (int i = 0; i < targets.size(); i++) {
                    ResourceId tid = targets.get(i);
                    if (pack.function(tid) == null) {
                        return false;
                    }
                    EffectSummary eff = effects.functionEffect(tid);
                    if (eff.opaqueWorldBarrier() || eff.storage().conflictsWith(srcRead)) {
                        return false;
                    }
                }
                return true;
            }
            if (pack.function(target) == null) {
                return false;
            }
            EffectSummary eff = effects.functionEffect(target);
            return !eff.opaqueWorldBarrier() && !eff.storage().conflictsWith(srcRead);
        }
    }
}
