package com.mcfjit.ir.lower;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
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

    private final boolean enableSlotPromotion;
    private final boolean enableSnapshotElimination;
    private final boolean enableLayer2Opt;
    private final boolean strictQuota;
    private final boolean captureTopLevelResult;

    public SemanticToCfgLowerer() {
        this(true, true, false, false, false);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion) {
        this(enableSlotPromotion, true, false, false, false);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion, boolean enableSnapshotElimination) {
        this(enableSlotPromotion, enableSnapshotElimination, false, false, false);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion, boolean enableSnapshotElimination, boolean enableLayer2Opt) {
        this(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, false, false);
    }

    public SemanticToCfgLowerer(
            boolean enableSlotPromotion,
            boolean enableSnapshotElimination,
            boolean enableLayer2Opt,
            boolean strictQuota
    ) {
        this(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, strictQuota, false);
    }

    public SemanticToCfgLowerer(
            boolean enableSlotPromotion,
            boolean enableSnapshotElimination,
            boolean enableLayer2Opt,
            boolean strictQuota,
            boolean captureTopLevelResult
    ) {
        this.enableSlotPromotion = enableSlotPromotion;
        this.enableSnapshotElimination = enableSnapshotElimination;
        this.enableLayer2Opt = enableLayer2Opt;
        this.strictQuota = strictQuota;
        this.captureTopLevelResult = captureTopLevelResult;
    }

    public SemanticToCfgLowerer withStrictQuota(boolean strictQuota) {
        return this.strictQuota == strictQuota
                ? this
                : new SemanticToCfgLowerer(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, strictQuota, captureTopLevelResult);
    }

    public SemanticToCfgLowerer withCaptureTopLevelResult(boolean captureTopLevelResult) {
        return this.captureTopLevelResult == captureTopLevelResult
                ? this
                : new SemanticToCfgLowerer(enableSlotPromotion, enableSnapshotElimination, enableLayer2Opt, strictQuota, captureTopLevelResult);
    }

    public boolean isStrictQuota() {
        return strictQuota;
    }

    public boolean isCaptureTopLevelResult() {
        return captureTopLevelResult;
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
        List<PromotedSlot> promoted = new ArrayList<>();
        Map<ScoreSlot, Integer> promotedMap = new LinkedHashMap<>();
        if (enableSlotPromotion && fn.kind() != FunctionKind.DYNAMIC_MACRO) {
            List<ScoreSlot> candidates = PromotedSlotAnalyzer.analyzePromotableSlots(fn, pack);
            for (ScoreSlot slot : candidates) {
                if (promoted.size() >= 64) break;
                int idx = promoted.size();
                String holderName = ((ScoreHolder.Named) slot.holder()).name();
                promoted.add(new PromotedSlot(idx, slot, holderName, slot.objective()));
                promotedMap.put(slot, idx);
            }
        }

        Builder ctx = new Builder(fn, pack, promoted, promotedMap, effects, liveness, snapshots,
                enableSnapshotElimination, strictQuota, captureTopLevelResult);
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

        return new LoweredFunction(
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
    }

    private record ActiveStore(StoreMode mode, StateLoc sink, NumericType numType, double scale, int promotedIdx, int boundCtxSaveSlot, int sourceLine) {}
    private record LoopTarget(int loopId, int headerBlockId, int exitBlockId, boolean propagateReturn) {}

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

        final List<List<LoweredInst>> blocks = new ArrayList<>();
        final Deque<ActiveStore> activeStores = new ArrayDeque<>();
        final Deque<List<ActiveStore>> detachedReturnRunStores = new ArrayDeque<>();
        final Deque<LoopTarget> loopStack = new ArrayDeque<>();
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
                boolean captureTopLevelResult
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
            boolean needResult = !activeStores.isEmpty() || insideReturnRun || captureTopLevelResult;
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
                    emit(new LoweredInst.QuotaCheck(l.quotaWeight(), exitBlockId, false, false, line));

                    loopStack.push(new LoopTarget(loopId, headerBlock, exitBlock, l.propagateReturn()));
                    lowerRegion(l.body(), false);
                    loopStack.pop();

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
                        if (hasAnyStores || insideReturnRun || captureTopLevelResult) {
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
                    boolean snap = !enableSnapshotElimination || snapshots.requiresSnapshot(f);

                    if (saveMask != 0) {
                        emit(new LoweredInst.CtxSave(saveSlot, saveMask, line));
                    }
                    int bodyBlock = newBlock();
                    int emptyBlock = newBlock();
                    int exitBlock = newBlock();

                    emit(new LoweredInst.ForkLoopBegin(loopId, f.selector(), f.relation(), f.elemLocal(),
                            snap, bodyBlock, emptyBlock, exitBlock, line));

                    setCurrent(emptyBlock);
                    // MC 1.20.3+ BuildContexts.execute: 0-entity fork never fires outer store callbacks and
                    // must not clobber prior fork iterations' lastSuccess/lastResult (IrOp.Return already
                    // initialized (false, 0) on entry for FallthroughTask).
                    emit(new LoweredInst.Jump(exitBlock, line));

                    setCurrent(bodyBlock);
                    lowerRegion(f.body(), insideReturnRun);
                    if (!isTerminated()) {
                        if (restorePerIterMask != 0) {
                            emit(new LoweredInst.CtxRestore(saveSlot, restorePerIterMask, line));
                        }
                        emit(new LoweredInst.ForkLoopNext(loopId, f.elemLocal(), bodyBlock, exitBlock, line));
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

                    MacroCallDesc desc = null;
                    Object[] prepacked = null;
                    switch (call.target()) {
                        case Callee.Direct ignored -> {}
                        case Callee.Tag ignored -> {}
                        case Callee.ParamMacro pm -> {
                            IrFunction callee = pack.function(pm.target());
                            List<String> targetParams = callee != null
                                    ? callee.params().stream().map(MacroParamSchema::name).toList()
                                    : pm.boundArgNames();
                            boolean borrowSafe = isMacroStorageBorrowSafe(
                                    pm.argStorageNs(), pm.argStoragePath(), pm.target(), false, pack, effects);
                            desc = new MacroCallDesc(pm.target(), pm.boundArgNames(), call.args(),
                                    pm.argStorageNs(), pm.argStoragePath(), pm.argEntityTarget(), pm.argEntityPath(),
                                    targetParams, false, null, null, borrowSafe);
                            if (pm.argStorageNs() == null && pm.argEntityTarget() == null && !targetParams.isEmpty()) {
                                prepacked = tryPrepackConstantMacroArgs(pm.boundArgNames(), call.args(), targetParams);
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

                    emit(new LoweredInst.CallInst(call.target(), call.args(), call.callSiteId(),
                            desc, prepacked, needResult, exitBlockId, line, insideReturnRun));
                    emitLoadMask(reloadMask, line);
                    if (needResult) emitCalleeReturnCommit(line, insideReturnRun);
                }
                case IrOp.Intrinsic intr -> {
                    for (Expr a : intr.args()) recordExprLocals(a);
                    if (intr.dstLocal() >= 0) recordLocal(intr.dstLocal(), intr.desc().returnType());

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
                    emit(new LoweredInst.IntrinsicInst(desc, intr.args(), intr.dstLocal(), cap, line, intrReturnRun));

                    emitLoadMask(reloadMask, line);
                    if (cap) emitStoreCommits(line);
                }
            }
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
