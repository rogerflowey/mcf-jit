package com.mcfjit.ir.lower;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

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
            CompiledPath argBlockPath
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
                    argEntityTarget, argEntityPath, targetParamNames, false, null, null);
        }
    }

    private final boolean enableSlotPromotion;
    private final boolean enableSnapshotElimination;

    public SemanticToCfgLowerer() {
        this(true, true);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion) {
        this(enableSlotPromotion, true);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion, boolean enableSnapshotElimination) {
        this.enableSlotPromotion = enableSlotPromotion;
        this.enableSnapshotElimination = enableSnapshotElimination;
    }

    public LoweredFunction lower(IrFunction fn, IrPack pack) {
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SelectorAliasAnalysis.SnapshotAnalysis snapshots = SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects);
        return lower(fn, pack, effects, liveness, snapshots);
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
        List<PromotedSlot> promoted = new ArrayList<>();
        Map<ScoreSlot, Integer> promotedMap = new LinkedHashMap<>();
        if (enableSlotPromotion && fn.kind() != FunctionKind.DYNAMIC_MACRO) {
            List<ScoreSlot> candidates = Mem2RegAndDsePass.analyzePromotableSlots(fn, pack);
            for (ScoreSlot slot : candidates) {
                if (promoted.size() >= 64) break;
                int idx = promoted.size();
                String holderName = ((ScoreHolder.Named) slot.holder()).name();
                promoted.add(new PromotedSlot(idx, slot, holderName, slot.objective()));
                promotedMap.put(slot, idx);
            }
        }

        Builder ctx = new Builder(fn, pack, promoted, promotedMap, effects, liveness, snapshots, enableSnapshotElimination);
        int entryId = ctx.newBlock();
        int exitId = ctx.newBlock();
        ctx.exitBlockId = exitId;

        ctx.setCurrent(entryId);
        // Must-def-before-use SlotLoad elimination: skip hasNamedScore + getNamedScore at entry for
        // any promoted slot whose first access in the straight-line prefix is an unconditional WriteState!
        long mustDefMask = computeMustDefBeforeUseMask(fn.body(), promotedMap, effects);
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
                ctx.nextCtxSaveSlot,
                ctx.nextForkLoopId,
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
    private static long computeMustDefBeforeUseMask(Region body, Map<ScoreSlot, Integer> promotedMap, EffectAnalyzer effects) {
        if (promotedMap.isEmpty()) return 0L;
        long seenRead = 0L;
        long mustDef = 0L;
        for (IrOp op : body.ops()) {
            if (op instanceof IrOp.WriteState ws) {
                seenRead |= collectExprScoreReadsMask(ws.value(), promotedMap);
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
                        || n.equals("score.reset") || n.equals("score.enable") || n.equals("score.swap")) {
                    for (Expr a : intr.args()) {
                        if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                            Integer idx = promotedMap.get(ss);
                            if (idx != null) seenRead |= (1L << idx);
                        } else {
                            seenRead |= collectExprScoreReadsMask(a, promotedMap);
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

    private static long collectExprScoreReadsMask(Expr expr, Map<ScoreSlot, Integer> promotedMap) {
        if (expr == null) return 0L;
        return switch (expr) {
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Score sc) {
                    Integer idx = promotedMap.get(sc.slot());
                    yield idx != null ? (1L << idx) : 0L;
                }
                yield 0L;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc) {
                    Integer idx = promotedMap.get(sc.slot());
                    yield idx != null ? (1L << idx) : 0L;
                }
                yield 0L;
            }
            case Expr.Unary u -> collectExprScoreReadsMask(u.operand(), promotedMap);
            case Expr.Binary b -> collectExprScoreReadsMask(b.lhs(), promotedMap)
                    | collectExprScoreReadsMask(b.rhs(), promotedMap);
            case Expr.InRange ir -> collectExprScoreReadsMask(ir.value(), promotedMap);
            case Expr.LocalDir ld -> collectExprScoreReadsMask(ld.yaw(), promotedMap)
                    | collectExprScoreReadsMask(ld.pitch(), promotedMap)
                    | collectExprScoreReadsMask(ld.lx(), promotedMap)
                    | collectExprScoreReadsMask(ld.ly(), promotedMap)
                    | collectExprScoreReadsMask(ld.lz(), promotedMap);
            case Expr.Vec3 v -> collectExprScoreReadsMask(v.x(), promotedMap)
                    | collectExprScoreReadsMask(v.y(), promotedMap)
                    | collectExprScoreReadsMask(v.z(), promotedMap);
            case Expr.Query q -> {
                long m = 0L;
                for (Expr a : q.args()) m |= collectExprScoreReadsMask(a, promotedMap);
                yield m;
            }
            default -> 0L;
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

        final List<List<LoweredInst>> blocks = new ArrayList<>();
        final Deque<ActiveStore> activeStores = new ArrayDeque<>();
        final Deque<LoopTarget> loopStack = new ArrayDeque<>();
        final Map<Integer, ValueType> localTypes = new LinkedHashMap<>();

        int currentBlock = -1;
        int exitBlockId = -1;
        int nextCtxSaveSlot = 0;
        int nextForkLoopId = 0;
        int nextLoopId = 0;
        boolean containsOpaqueBarrier = false;

        Builder(
                IrFunction fn,
                IrPack pack,
                List<PromotedSlot> promoted,
                Map<ScoreSlot, Integer> promotedMap,
                EffectAnalyzer effects,
                ContextLivenessAnalysis liveness,
                SelectorAliasAnalysis.SnapshotAnalysis snapshots,
                boolean enableSnapshotElimination
        ) {
            this.fn = fn;
            this.pack = pack;
            this.promoted = promoted;
            this.promotedMap = promotedMap;
            this.effects = effects;
            this.liveness = liveness;
            this.snapshots = snapshots;
            this.enableSnapshotElimination = enableSnapshotElimination;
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
                case Expr.Query q -> { for (Expr a : q.args()) recordExprLocals(a); }
                default -> {}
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
            if (list.isEmpty()) return false;
            LoweredInst last = list.get(list.size() - 1);
            return last instanceof LoweredInst.Jump
                    || last instanceof LoweredInst.CondBranch
                    || last instanceof LoweredInst.SwitchInst
                    || last instanceof LoweredInst.ForkLoopBegin
                    || last instanceof LoweredInst.ForkLoopNext
                    || last instanceof LoweredInst.BranchIfCalleeReturned
                    || last instanceof LoweredInst.ReturnInst
                    || last instanceof LoweredInst.ExitInst;
        }

        int promotedIdx(ScoreSlot slot) { return promotedMap.getOrDefault(slot, -1); }

        void emitFlushAll(int line) {
            for (PromotedSlot p : promoted) emit(new LoweredInst.SlotFlush(p.promotedIdx(), p.slot(), line));
        }

        void emitLoadAll(int line) {
            for (PromotedSlot p : promoted) emit(new LoweredInst.SlotLoad(p.promotedIdx(), p.slot(), line));
        }

        void emitStoreCommits(int line) {
            for (ActiveStore s : activeStores) {
                emit(new LoweredInst.StoreCommit(s.mode(), s.sink(), s.numType(), s.scale(), s.promotedIdx(), s.boundCtxSaveSlot(), line));
            }
        }

        void emitFailureCommits(int line) {
            if (!activeStores.isEmpty()) {
                emit(new LoweredInst.SetLastResult(false, 0, line));
                emitStoreCommits(line);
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
            boolean needResult = !activeStores.isEmpty() || insideReturnRun;
            int line = op.sourceLine();

            switch (op) {
                case IrOp.If g -> {
                    recordExprLocals(g.cond());
                    if (exprNeedsScoreFlush(g.cond()) && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    if (g.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    boolean terminalGuard = g.thenBody().isEmpty() && g.elseBody().isEmpty();
                    int thenBlock = newBlock();
                    int elseBlock = newBlock();
                    int mergeBlock = newBlock();

                    emit(new LoweredInst.CondBranch(g.cond(), thenBlock, elseBlock, terminalGuard && needResult, line));

                    setCurrent(thenBlock);
                    if (terminalGuard) {
                        if (needResult) emitStoreCommits(line);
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
                        if (needResult) {
                            emit(new LoweredInst.SetLastResult(false, 0, line));
                            emitStoreCommits(line);
                        }
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(mergeBlock);
                }
                case IrOp.Switch sw -> {
                    recordExprLocals(sw.scrutinee());
                    if (exprNeedsScoreFlush(sw.scrutinee()) && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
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
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(mergeBlock);
                }
                case IrOp.Loop l -> {
                    int loopId = nextLoopId++;
                    int headerBlock = newBlock();
                    int exitBlock = newBlock();

                    emit(new LoweredInst.LoopMarkIter(loopId, true, line));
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
                    if (lc.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    if (lc.kind() == IrOp.ControlKind.CONTINUE) {
                        emit(new LoweredInst.LoopMarkIter(target.loopId(), false, line));
                        emit(new LoweredInst.Jump(target.headerBlockId(), line));
                    } else {
                        emit(new LoweredInst.Jump(target.exitBlockId(), line));
                    }
                }
                case IrOp.Return r -> {
                    recordExprLocals(r.value());
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    LoopTarget nonProp = activeNonPropLoop();
                    int nonPropId = nonProp != null ? nonProp.loopId() : -1;
                    int nonPropExit = nonProp != null ? nonProp.exitBlockId() : exitBlockId;
                    if (r.isRunWrapper()) {
                        emit(new LoweredInst.SetLastResult(false, 0, line));
                        lowerRegion(r.runBody(), true);
                        if (!isTerminated()) {
                            emit(new LoweredInst.ReturnInst(null, false, true, nonPropId, nonPropExit, exitBlockId, line));
                        }
                    } else {
                        if (!activeStores.isEmpty()) {
                            if (r.isFail()) {
                                emit(new LoweredInst.SetLastResult(false, 0, line));
                            } else if (r.value() instanceof Expr.Const c) {
                                emit(new LoweredInst.SetLastResult(true, c.asInt(), line));
                            }
                            emitStoreCommits(line);
                        }
                        emit(new LoweredInst.ReturnInst(r.value(), r.isFail(), false, nonPropId, nonPropExit, exitBlockId, line));
                    }
                }
                case IrOp.ForEachEntity f -> {
                    recordLocal(f.elemLocal(), ValueType.ENTITY);
                    if (f.relation() == null && f.selector().readsScores() && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    int loopId = nextForkLoopId++;
                    int saveSlot = nextCtxSaveSlot++;
                    EffectSummary bodyEff = effects.analyzeRegion(f.body());
                    int saveMask = bodyEff.ctxWriteMask();
                    int bodyLiveIn = liveness.liveInRegion(f.body());
                    // Restore per-iteration ONLY Ctx slots that the body BOTH reads before writing AND writes
                    // (e.g. `as @e[...] positioned ~1 ~ ~` restores X; `as @e[...] at @s` needs ZERO per-iter restore!)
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
                    emitFailureCommits(line);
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
                    }
                }
                case IrOp.CaptureResult cr -> {
                    int pIdx = (cr.sink() instanceof StateLoc.Score sc) ? promotedIdx(sc.slot()) : -1;
                    int boundSlot = -1;
                    if (pIdx < 0) {
                        int sinkCtxMask = cr.sink().writeEffect().ctxReadMask();
                        if ((sinkCtxMask & (StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK)) != 0) {
                            boundSlot = nextCtxSaveSlot++;
                            emit(new LoweredInst.CtxSave(boundSlot, StateLoc.CTX_EXECUTOR_MASK | StateLoc.CTX_POS_MASK, line));
                        }
                    }
                    activeStores.push(new ActiveStore(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), pIdx, boundSlot, line));
                    lowerRegion(cr.body(), insideReturnRun);
                    activeStores.pop();
                }
                case IrOp.WriteState ws -> {
                    recordExprLocals(ws.value());
                    if (ws.target() instanceof StateLoc.Local l) {
                        recordLocal(l.id(), l.type());
                        emit(new LoweredInst.WriteStateInst(ws.target(), ws.value(), -1, false, line));
                        return;
                    }
                    if (ws.target() instanceof StateLoc.Ctx) {
                        emit(new LoweredInst.WriteStateInst(ws.target(), ws.value(), -1, false, line));
                        return;
                    }
                    if (ws.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    if (exprNeedsScoreFlush(ws.value()) && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    int dstProm = (ws.target() instanceof StateLoc.Score sc) ? promotedIdx(sc.slot()) : -1;
                    emit(new LoweredInst.WriteStateInst(ws.target(), ws.value(), dstProm, needResult, line));
                    if (needResult) {
                        if (ws.target() instanceof StateLoc.EntityField) {
                            emit(new LoweredInst.SetLastResult(true, 1, line));
                        }
                        emitStoreCommits(line);
                    }
                }
                case IrOp.Call call -> {
                    for (Expr a : call.args()) recordExprLocals(a);
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                    emitFlushAll(line);

                    MacroCallDesc desc = null;
                    Object[] prepacked = null;
                    if (call.target() instanceof Callee.ParamMacro pm) {
                        IrFunction callee = pack.function(pm.target());
                        List<String> targetParams = callee != null
                                ? callee.params().stream().map(MacroParamSchema::name).toList()
                                : pm.boundArgNames();
                        desc = new MacroCallDesc(pm.target(), pm.boundArgNames(), call.args(),
                                pm.argStorageNs(), pm.argStoragePath(), pm.argEntityTarget(), pm.argEntityPath(), targetParams);
                        if (pm.argStorageNs() == null && pm.argEntityTarget() == null && !targetParams.isEmpty()) {
                            prepacked = tryPrepackConstantMacroArgs(pm.boundArgNames(), call.args(), targetParams);
                        }
                    } else if (call.target() instanceof Callee.DynamicMacro dm) {
                        containsOpaqueBarrier = true;
                        emit(new LoweredInst.CtxMaterialize(line));
                        desc = new MacroCallDesc(dm.target(), dm.inlineArgNames(), call.args(),
                                dm.argStorageNs(), dm.argStoragePath(), dm.argEntityTarget(), dm.argEntityPath(), List.of());
                    } else if (call.target() instanceof Callee.TagMacro tm) {
                        emit(new LoweredInst.CtxMaterialize(line));
                        desc = new MacroCallDesc(tm.tagId(), tm.boundArgNames(), call.args(),
                                tm.argStorageNs(), tm.argStoragePath(), tm.argEntityTarget(), tm.argEntityPath(),
                                List.of(), true, tm.argBlockPos(), tm.argBlockPath());
                    }

                    emit(new LoweredInst.CallInst(call.target(), call.args(), call.callSiteId(),
                            desc, prepacked, needResult, exitBlockId, line));
                    emitLoadAll(line);
                    if (needResult) emitCalleeReturnCommit(line);
                }
                case IrOp.Intrinsic intr -> {
                    for (Expr a : intr.args()) recordExprLocals(a);
                    if (intr.dstLocal() >= 0) recordLocal(intr.dstLocal(), intr.desc().returnType());

                    OpDesc desc = intr.desc();
                    if (desc.countsQuota()) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }

                    EffectSummary eff = effects.analyzeOp(intr);
                    boolean isPromotedScoreIntr = isDirectPromotedScoreIntrinsic(intr);
                    boolean needsFlush = false;
                    boolean needsReload = false;

                    if (eff.opaqueWorldBarrier()) {
                        containsOpaqueBarrier = true;
                        needsFlush = !promoted.isEmpty();
                        needsReload = !promoted.isEmpty();
                    } else if (!isPromotedScoreIntr && !promoted.isEmpty()) {
                        if (eff.scores().readsAnyScore() || eff.scores().writesAnyScore()) {
                            needsFlush = true;
                            needsReload = eff.scores().writesAnyScore();
                        }
                    }

                    if (needsFlush) emitFlushAll(line);
                    if (desc.materializeCtx()) emit(new LoweredInst.CtxMaterialize(line));

                    boolean cap = needResult && desc.producesResult();
                    emit(new LoweredInst.IntrinsicInst(desc, intr.args(), intr.dstLocal(), cap, line));

                    if (needsReload) emitLoadAll(line);
                    if (cap) emitStoreCommits(line);
                }
            }
        }

        private boolean isDirectPromotedScoreIntrinsic(IrOp.Intrinsic intr) {
            String n = intr.desc().name();
            if (!n.equals("score.get") && !n.equals("score.reset") && !n.equals("score.enable")
                    && !n.equals("score.div") && !n.equals("score.mod") && !n.equals("score.swap")) {
                return false;
            }
            if (intr.args().isEmpty() || !(intr.args().get(0) instanceof Expr.Const c) || !(c.value() instanceof ScoreSlot s)) {
                return false;
            }
            if (s.holder() instanceof ScoreHolder.Selected || s.holder() instanceof ScoreHolder.MacroHolder) return false;
            if (n.equals("score.swap") && intr.args().size() >= 2
                    && intr.args().get(1) instanceof Expr.Const c2 && c2.value() instanceof ScoreSlot s2) {
                if (s2.holder() instanceof ScoreHolder.Selected || s2.holder() instanceof ScoreHolder.MacroHolder) return false;
            }
            return true;
        }

        private void emitCalleeReturnCommit(int line) {
            int retBlock = newBlock();
            int noRetBlock = newBlock();
            int mergeBlock = newBlock();
            emit(new LoweredInst.BranchIfCalleeReturned(retBlock, noRetBlock, line));

            setCurrent(retBlock);
            emitStoreCommits(line);
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(noRetBlock);
            emit(new LoweredInst.Jump(mergeBlock, line));

            setCurrent(mergeBlock);
        }

        private static Object[] tryPrepackConstantMacroArgs(List<String> boundNames, List<Expr> boundExprs, List<String> targetParams) {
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

        private static boolean exprNeedsScoreFlush(Expr expr) {
            if (expr == null) return false;
            return switch (expr) {
                case Expr.Query q -> {
                    if (q.desc().equals(OpRegistry.PREDICATE_EVAL)
                            || q.desc().equals(OpRegistry.PREDICATE_EVAL_INLINE)) yield true;
                    if (q.desc().equals(OpRegistry.ENTITY_COUNT)
                            && !q.args().isEmpty()
                            && q.args().get(0) instanceof Expr.Const c
                            && c.value() instanceof SelectorPlan sp && sp.readsScores()) {
                        yield true;
                    }
                    yield q.args().stream().anyMatch(Builder::exprNeedsScoreFlush);
                }
                case Expr.Unary u -> exprNeedsScoreFlush(u.operand());
                case Expr.Binary b -> exprNeedsScoreFlush(b.lhs()) || exprNeedsScoreFlush(b.rhs());
                case Expr.InRange ir -> exprNeedsScoreFlush(ir.value());
                default -> false;
            };
        }
    }
}
