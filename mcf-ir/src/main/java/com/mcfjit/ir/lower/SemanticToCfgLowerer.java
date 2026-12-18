package com.mcfjit.ir.lower;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.ScoreSsaAndPromotionPass;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Lowers an optimized Layer-1 {@link IrFunction} into a Layer-2 {@link LoweredFunction} CFG:
 * <ul>
 *   <li>Promotes {@code dummy} named {@link ScoreSlot}s to JVM local {@code int} registers
 *       (strictly excluding {@code criterion} objectives)</li>
 *   <li>Emits {@link LoweredInst.SlotLoad} at entry and after barriers; emits
 *       {@link LoweredInst.SlotFlush} before opaque barriers, inter-function calls,
 *       selector score queries, and on function exit / quota bailout</li>
 *   <li>Emits lazy {@link LoweredInst.CtxMaterialize} strictly before {@link IrOp.OpaqueCmd}
 *       and {@link IrOp.CallDynamicMacro}</li>
 *   <li>Lowers lexical {@link IrOp.StoreScope} stacks with exact MC 1.20.3+ semantics</li>
 *   <li>Hoists invariant local step vectors for {@link IrOp.TailLoop} when body does not write {@code ROT}</li>
 * </ul>
 */
public final class SemanticToCfgLowerer {

    /**
     * Descriptor stored in {@link ConstPool} for macro invocation sites.
     */
    public record MacroCallDesc(
            ResourceId target,
            Map<String, ValueExpr> boundArgs,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            List<String> targetParamNames
    ) {
        public MacroCallDesc(ResourceId target, Map<String, ValueExpr> boundArgs,
                             ResourceId argStorageNs, CompiledPath argStoragePath,
                             List<String> targetParamNames) {
            this(target, boundArgs, argStorageNs, argStoragePath, null, null, targetParamNames);
        }
    }

    private final boolean enableSlotPromotion;

    public SemanticToCfgLowerer() {
        this(true);
    }

    public SemanticToCfgLowerer(boolean enableSlotPromotion) {
        this.enableSlotPromotion = enableSlotPromotion;
    }

    public LoweredFunction lower(IrFunction fn, IrPack pack) {
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        return lower(fn, pack, effects, liveness);
    }

    public LoweredFunction lower(
            IrFunction fn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness
    ) {
        ConstPool.Builder pool = fn.constPool().toBuilder();

        // Determine promotable dummy slots (strictly excluding criterion objectives!)
        List<PromotedSlot> promoted = new ArrayList<>();
        Map<ScoreSlot, Integer> promotedMap = new LinkedHashMap<>();
        if (enableSlotPromotion && fn.kind() != FunctionKind.DYNAMIC_MACRO) {
            List<ScoreSlot> candidates = ScoreSsaAndPromotionPass.analyzePromotableSlots(fn, pack);
            for (ScoreSlot slot : candidates) {
                if (promoted.size() >= 64) break; // 64-bit dirtyMask covers up to 64 promoted slots per function
                int idx = promoted.size();
                String holderName = ((ScoreHolder.Named) slot.holder()).name();
                int hCid = pool.add(holderName);
                int oCid = pool.add(slot.objective());
                promoted.add(new PromotedSlot(idx, slot, holderName, slot.objective(), hCid, oCid));
                promotedMap.put(slot, idx);
            }
        }

        Builder ctx = new Builder(fn, pack, pool, promoted, promotedMap, effects);
        int entryId = ctx.newBlock();
        int exitId = ctx.newBlock();
        ctx.exitBlockId = exitId;

        // Entry block: load promoted slots once
        ctx.setCurrent(entryId);
        for (PromotedSlot p : promoted) {
            ctx.emit(new LoweredInst.SlotLoad(p.promotedIdx(), p.slot(), 0));
        }

        // Lower body
        ctx.lowerRegion(fn.body(), false);

        // Fallthrough jumps to exit block
        if (!ctx.isTerminated()) {
            ctx.emit(new LoweredInst.Jump(exitId));
        }

        // Exit block: flush all promoted slots cleanly (handles normal exit, /return, AND quota bailout!)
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
                pool.build(),
                fn.sourceFile(),
                promoted,
                ctx.maxTempLocal + 1,
                ctx.nextCtxSaveSlot,
                ctx.nextForkLoopId,
                ctx.nextTailLoopId,
                liveness.liveInMask(fn.id()),
                exitId,
                builtBlocks,
                fn.rawTemplateLines(),
                ctx.containsOpaqueBarrier
        );
    }

    private record ActiveStore(StoreMode mode, StoreTarget target, int promotedIdx, int targetConstId, int sourceLine) {}

    private static final class Builder {
        final IrFunction fn;
        final IrPack pack;
        final ConstPool.Builder pool;
        final List<PromotedSlot> promoted;
        final Map<ScoreSlot, Integer> promotedMap;
        final EffectAnalyzer effects;

        final List<List<LoweredInst>> blocks = new ArrayList<>();
        final Deque<ActiveStore> activeStores = new ArrayDeque<>();
        int currentBlock = -1;
        int exitBlockId = -1;
        int maxTempLocal = 0;
        int nextCtxSaveSlot = 0;
        int nextForkLoopId = 0;
        int nextTailLoopId = 0;
        int activeNonPropTailLoopId = -1;
        boolean containsOpaqueBarrier = false;

        Builder(
                IrFunction fn,
                IrPack pack,
                ConstPool.Builder pool,
                List<PromotedSlot> promoted,
                Map<ScoreSlot, Integer> promotedMap,
                EffectAnalyzer effects
        ) {
            this.fn = fn;
            this.pack = pack;
            this.pool = pool;
            this.promoted = promoted;
            this.promotedMap = promotedMap;
            this.effects = effects;
        }

        int newBlock() {
            int id = blocks.size();
            blocks.add(new ArrayList<>());
            return id;
        }

        void setCurrent(int blockId) {
            this.currentBlock = blockId;
        }

        void emit(LoweredInst inst) {
            blocks.get(currentBlock).add(inst);
        }

        boolean isTerminated() {
            List<LoweredInst> list = blocks.get(currentBlock);
            if (list.isEmpty()) return false;
            LoweredInst last = list.get(list.size() - 1);
            return last instanceof LoweredInst.Jump
                    || last instanceof LoweredInst.CondBranch
                    || last instanceof LoweredInst.ScoreSwitchInst
                    || last instanceof LoweredInst.ForkLoopBegin
                    || last instanceof LoweredInst.ForkLoopNext
                    || last instanceof LoweredInst.TailLoopBegin
                    || last instanceof LoweredInst.TailLoopStep
                    || last instanceof LoweredInst.BranchIfCalleeReturned
                    || last instanceof LoweredInst.ReturnInst
                    || last instanceof LoweredInst.ExitInst;
        }

        int promotedIdx(ScoreSlot slot) {
            return promotedMap.getOrDefault(slot, -1);
        }

        void emitFlushAll(int line) {
            for (PromotedSlot p : promoted) {
                emit(new LoweredInst.SlotFlush(p.promotedIdx(), p.slot(), line));
            }
        }

        void emitLoadAll(int line) {
            for (PromotedSlot p : promoted) {
                emit(new LoweredInst.SlotLoad(p.promotedIdx(), p.slot(), line));
            }
        }

        void emitStoreCommits(int line) {
            // Active stores fire from innermost to outermost (matches MC callback chaining!)
            for (ActiveStore s : activeStores) {
                emit(new LoweredInst.StoreCommit(s.mode(), s.target(), s.promotedIdx(), s.targetConstId(), line));
            }
        }

        void emitFailureCommits(int line) {
            if (!activeStores.isEmpty()) {
                emit(new LoweredInst.SetLastResult(false, 0, line));
                emitStoreCommits(line);
            }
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
                case IrOp.CtxScope c -> {
                    int mask = c.delta().writtenCtxMask();
                    if (mask == 0) {
                        lowerRegion(c.body(), insideReturnRun);
                        return;
                    }
                    int saveSlot = nextCtxSaveSlot++;
                    int deltaCid = pool.add(c.delta());
                    emit(new LoweredInst.CtxSave(saveSlot, mask, line));
                    emit(new LoweredInst.CtxApplyDelta(c.delta(), deltaCid, line));
                    lowerRegion(c.body(), insideReturnRun);
                    if (!isTerminated()) {
                        emit(new LoweredInst.CtxRestore(saveSlot, mask, line));
                    }
                }
                case IrOp.ForkScope f -> {
                    // If selector filters by scores, flush promoted scores so selector sees up-to-date values
                    if (f.onRelation() == null && f.selector().readsScores() && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    int loopId = nextForkLoopId++;
                    int saveSlot = nextCtxSaveSlot++;
                    int saveMask = CtxDelta.CTX_EXECUTOR | (f.atEntity() ? (CtxDelta.CTX_POS | CtxDelta.CTX_ROT | CtxDelta.CTX_DIM) : 0);
                    int selCid = pool.add(f.selector());
                    int relCid = f.onRelation() != null ? pool.add(f.onRelation()) : -1;

                    emit(new LoweredInst.CtxSave(saveSlot, saveMask, line));
                    int bodyBlock = newBlock();
                    int emptyBlock = newBlock();
                    int exitBlock = newBlock();

                    emit(new LoweredInst.ForkLoopBegin(loopId, f.selector(), selCid, f.atEntity(), f.snapshotRequired(),
                            f.onRelation(), relCid, bodyBlock, emptyBlock, exitBlock, line));

                    // Empty branch: 0 entities matched -> fire outer StoreScope failure if any
                    setCurrent(emptyBlock);
                    emitFailureCommits(line);
                    emit(new LoweredInst.Jump(exitBlock, line));

                    // Body branch
                    setCurrent(bodyBlock);
                    lowerRegion(f.body(), insideReturnRun);
                    if (!isTerminated()) {
                        emit(new LoweredInst.ForkLoopNext(loopId, f.atEntity(), bodyBlock, exitBlock, line));
                    }

                    // Exit branch
                    setCurrent(exitBlock);
                    emit(new LoweredInst.CtxRestore(saveSlot, saveMask, line));
                }
                case IrOp.GuardScope g -> {
                    // Flush promoted scores if condition uses selector with scores or opaque predicate
                    if (condNeedsScoreFlush(g.cond()) && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    boolean terminalGuard = g.thenBody().isEmpty() && g.elseBody().isEmpty();
                    int condCid = pool.add(g.cond());
                    int thenBlock = newBlock();
                    int elseBlock = newBlock();
                    int mergeBlock = newBlock();

                    emit(new LoweredInst.CondBranch(g.cond(), condCid, g.negated(), thenBlock, elseBlock, terminalGuard && needResult, line));

                    // Then branch
                    setCurrent(thenBlock);
                    if (terminalGuard) {
                        if (needResult) {
                            emitStoreCommits(line);
                        }
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    } else {
                        lowerRegion(g.thenBody(), insideReturnRun);
                        if (!isTerminated()) {
                            emit(new LoweredInst.Jump(mergeBlock, line));
                        }
                    }

                    // Else branch
                    setCurrent(elseBlock);
                    if (!g.elseBody().isEmpty()) {
                        lowerRegion(g.elseBody(), insideReturnRun);
                        if (!isTerminated()) {
                            emit(new LoweredInst.Jump(mergeBlock, line));
                        }
                    } else {
                        // Condition failed -> notify any OUTER StoreScope (or return run) with (false, 0)!
                        if (needResult) {
                            emit(new LoweredInst.SetLastResult(false, 0, line));
                            emitStoreCommits(line);
                        }
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(mergeBlock);
                }
                case IrOp.StoreScope s -> {
                    int pIdx = (s.target() instanceof StoreTarget.ScoreTarget st) ? promotedIdx(st.slot()) : -1;
                    int tCid = pool.add(s.target());
                    activeStores.push(new ActiveStore(s.mode(), s.target(), pIdx, tCid, line));
                    lowerRegion(s.body(), insideReturnRun);
                    activeStores.pop();
                }
                case IrOp.TailLoop t -> {
                    int loopId = nextTailLoopId++;
                    EffectSummary bodyEff = effects.analyzeRegion(t.body());
                    // Hoist local step vector `^lx ^ly ^lz` if stepDelta is pure local AND body does NOT write ROT!
                    boolean hoistLocal = t.stepDelta().isPureLocalStep() && (bodyEff.ctxWriteMask() & CtxDelta.CTX_ROT) == 0;
                    int deltaCid = pool.add(t.stepDelta());

                    int bodyBlock = newBlock();
                    int condBlock = newBlock();
                    int stepBlock = newBlock();
                    int exitBlock = newBlock();

                    emit(new LoweredInst.TailLoopBegin(loopId, t.stepDelta(), deltaCid, hoistLocal, t.blockQuotaWeight(), bodyBlock, exitBlock, line));

                    setCurrent(bodyBlock);
                    // Fast-mode batched quota check once per loop iteration (skipped when strictQuota=true, which checks per-command)
                    emit(new LoweredInst.QuotaCheck(t.blockQuotaWeight(), exitBlockId, false, false, line));
                    int prevNonProp = activeNonPropTailLoopId;
                    if (!t.propagateReturn()) activeNonPropTailLoopId = loopId;
                    lowerRegion(t.body(), false);
                    activeNonPropTailLoopId = prevNonProp;
                    if (!isTerminated()) {
                        emit(new LoweredInst.Jump(condBlock, line));
                    }

                    setCurrent(condBlock);
                    if (condNeedsScoreFlush(t.continueCond()) && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    // Strict mode counts the tail guard check (if present)
                    if (!(t.continueCond() instanceof CondExpr.AlwaysTrue)) {
                        emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    }
                    int condCid = pool.add(t.continueCond());
                    emit(new LoweredInst.CondBranch(t.continueCond(), condCid, false, stepBlock, exitBlock, false, line));

                    setCurrent(stepBlock);
                    // Strict mode counts the recursive CallDirect(self) command itself!
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    emit(new LoweredInst.TailLoopStep(loopId, t.stepDelta(), deltaCid, hoistLocal, t.blockQuotaWeight(), bodyBlock, exitBlock, line));

                    setCurrent(exitBlock);
                }
                case IrOp.ScoreSwitch sw -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    int pIdx = promotedIdx(sw.slot());
                    int hCid = (sw.slot().holder() instanceof ScoreHolder.Named n) ? pool.add(n.name()) : -1;
                    int oCid = pool.add(sw.slot().objective());

                    int caseCount = sw.cases().size();
                    int[] keys = new int[caseCount];
                    int[] targetBlocks = new int[caseCount];
                    for (int k = 0; k < caseCount; k++) {
                        keys[k] = sw.cases().get(k).key();
                        targetBlocks[k] = newBlock();
                    }
                    int defaultBlock = newBlock();
                    int mergeBlock = newBlock();

                    emit(new LoweredInst.ScoreSwitchInst(sw.slot(), pIdx, hCid, oCid, keys, targetBlocks, defaultBlock, line));

                    for (int k = 0; k < caseCount; k++) {
                        setCurrent(targetBlocks[k]);
                        lowerRegion(sw.cases().get(k).body(), insideReturnRun);
                        if (!isTerminated()) {
                            emit(new LoweredInst.Jump(mergeBlock, line));
                        }
                    }

                    setCurrent(defaultBlock);
                    if (!sw.defaultBody().isEmpty()) {
                        lowerRegion(sw.defaultBody(), insideReturnRun);
                        if (!isTerminated()) {
                            emit(new LoweredInst.Jump(mergeBlock, line));
                        }
                    } else {
                        emit(new LoweredInst.Jump(mergeBlock, line));
                    }

                    setCurrent(mergeBlock);
                }
                case IrOp.ScoreOp s -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    boolean touchesSelector = (s.dst().holder() instanceof ScoreHolder.Selected)
                            || (s.rhs() instanceof ScoreOperand.SlotRef sr && sr.slot().holder() instanceof ScoreHolder.Selected);
                    if (touchesSelector && !promoted.isEmpty()) {
                        emitFlushAll(line);
                    }
                    int dstProm = promotedIdx(s.dst());
                    int rhsProm = (s.rhs() instanceof ScoreOperand.SlotRef sr) ? promotedIdx(sr.slot()) : -1;
                    int dstObjCid = pool.add(s.dst().objective());
                    int dstHoldCid = (s.dst().holder() instanceof ScoreHolder.Named n) ? pool.add(n.name()) : -1;
                    int rhsObjCid = -1;
                    int rhsHoldCid = -1;
                    if (s.rhs() instanceof ScoreOperand.SlotRef sr) {
                        rhsObjCid = pool.add(sr.slot().objective());
                        if (sr.slot().holder() instanceof ScoreHolder.Named n) {
                            rhsHoldCid = pool.add(n.name());
                        }
                    }
                    int opDescCid = pool.add(s);
                    emit(new LoweredInst.ScoreArith(
                            s.dst(), dstProm, s.op(), s.rhs(), rhsProm,
                            dstObjCid, dstHoldCid, rhsObjCid, rhsHoldCid, opDescCid,
                            needResult, line));
                    if (touchesSelector && !promoted.isEmpty()) {
                        emitLoadAll(line);
                    }
                    if (needResult) {
                        emitStoreCommits(line);
                    }
                }
                case IrOp.StorageOp st -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    int nsCid = pool.add(st.ns());
                    int pathCid = pool.add(st.path());
                    int valCid = pool.add(st.value());
                    emit(new LoweredInst.StorageAccess(st.ns(), nsCid, st.path(), pathCid, st.op(), st.value(), valCid, st.scale(), needResult, line));
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.EntityFieldRead r -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    maxTempLocal = Math.max(maxTempLocal, r.dstLocal());
                    int tCid = pool.add(r.target());
                    int fCid = pool.add(r.field());
                    emit(new LoweredInst.EntityRead(r.target(), tCid, r.field(), fCid, r.dstLocal(), r.scale(), needResult, line));
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.EntityFieldWrite w -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    if (valueReadsNonPromotedScores(w.value())) emitFlushAll(line);
                    int tCid = pool.add(w.target());
                    int fCid = pool.add(w.field());
                    int vCid = pool.add(w.value());
                    emit(new LoweredInst.EntityWrite(w.target(), tCid, w.field(), fCid, w.value(), vCid, line));
                    if (needResult) {
                        emit(new LoweredInst.SetLastResult(true, 1, line));
                        emitStoreCommits(line);
                    }
                }
                case IrOp.EntityFieldBatchWrite bw -> {
                    // Preserve exact vanilla quota count when strictQuota=true (each fused write was a command)
                    emit(new LoweredInst.QuotaCheck(bw.writes().size(), exitBlockId, true, false, line));
                    int tCid = pool.add(bw.target());
                    int wCid = pool.add(bw.writes());
                    emit(new LoweredInst.EntityBatchWrite(bw.target(), tCid, bw.writes(), wCid, line));
                    if (needResult) {
                        emit(new LoweredInst.SetLastResult(true, 1, line));
                        emitStoreCommits(line);
                    }
                }
                case IrOp.BlockQuery bq -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    maxTempLocal = Math.max(maxTempLocal, bq.dstLocal());
                    int pCid = pool.add(bq.pos());
                    int mCid = pool.add(bq.matcher());
                    emit(new LoweredInst.BlockCheck(bq.pos(), bq.matcher(), pCid, mCid, bq.dstLocal(), line));
                }
                case IrOp.PredicateEval pe -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    maxTempLocal = Math.max(maxTempLocal, pe.dstLocal());
                    int pCid = pool.add(pe.pred());
                    emit(new LoweredInst.PredCheck(pe.pred(), pCid, pe.dstLocal(), line));
                }
                case IrOp.TeleportOp tp -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    int tCid = pool.add(tp.target());
                    int pCid = pool.add(tp.pos());
                    int rCid = tp.rot() != null ? pool.add(tp.rot()) : -1;
                    emit(new LoweredInst.TeleportInst(tp.target(), tCid, tp.pos(), tp.rot(), pCid, rCid, needResult, line));
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.TagOp tag -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    int tCid = pool.add(tag.target());
                    int tagCid = pool.add(tag.tag());
                    emit(new LoweredInst.TagInst(tag.target(), tCid, tag.tag(), tagCid, tag.add(), needResult, line));
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.CallDirect c -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                    emitFlushAll(line);
                    int tCid = pool.add(c.target());
                    emit(new LoweredInst.DirectCall(c.target(), c.callSiteId(), tCid, needResult, exitBlockId, line));
                    emitLoadAll(line);
                    if (needResult) emitCalleeReturnCommit(line);
                }
                case IrOp.CallTag ct -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                    emitFlushAll(line);
                    int tCid = pool.add(ct.tagId());
                    emit(new LoweredInst.TagCall(ct.tagId(), ct.callSiteId(), tCid, needResult, exitBlockId, line));
                    emitLoadAll(line);
                    if (needResult) emitCalleeReturnCommit(line);
                }
                case IrOp.CallParamMacro cm -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                    emitFlushAll(line);
                    IrFunction callee = pack.function(cm.target());
                    List<String> paramNames = callee != null
                            ? callee.params().stream().map(MacroParamSchema::name).toList()
                            : List.copyOf(cm.boundArgs().keySet());
                    int descCid = pool.add(new MacroCallDesc(cm.target(), cm.boundArgs(),
                            cm.argStorageNs(), cm.argStoragePath(), cm.argEntityTarget(), cm.argEntityPath(), paramNames));
                    // Static inline-compound monomorphization: if ALL bound args are compile-time constants
                    // and there is no storage/entity source, pre-pack Object[] directly in ConstPool (zero runtime parsing/alloc)!
                    int staticArgsCid = -1;
                    if (cm.argStorageNs() == null && cm.argEntityTarget() == null && !paramNames.isEmpty()) {
                        Object[] prepacked = tryPrepackConstantMacroArgs(cm.boundArgs(), paramNames);
                        if (prepacked != null) {
                            staticArgsCid = pool.addUnique(prepacked);
                        }
                    }
                    emit(new LoweredInst.ParamMacroInvoke(cm.target(), cm.boundArgs(),
                            cm.argStorageNs(), cm.argStoragePath(), cm.argEntityTarget(), cm.argEntityPath(),
                            descCid, staticArgsCid, cm.callSiteId(), needResult, exitBlockId, line));
                    emitLoadAll(line);
                    if (needResult) emitCalleeReturnCommit(line);
                }
                case IrOp.CallDynamicMacro dm -> {
                    containsOpaqueBarrier = true;
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, false, true, line));
                    emitFlushAll(line);
                    emit(new LoweredInst.CtxMaterialize(line));
                    int descCid = pool.add(new MacroCallDesc(dm.target(), dm.inlineArgs(),
                            dm.argStorageNs(), dm.argStoragePath(), dm.argEntityTarget(), dm.argEntityPath(), List.of()));
                    emit(new LoweredInst.DynamicMacroInvoke(dm.target(), dm.argStorageNs(), dm.argStoragePath(),
                            dm.argEntityTarget(), dm.argEntityPath(), dm.inlineArgs(), descCid, dm.callSiteId(), needResult, exitBlockId, line));
                    emitLoadAll(line);
                    if (needResult) emitCalleeReturnCommit(line);
                }
                case IrOp.VisualAudioCmd va -> {
                    // Non-mutating particle/playsound/tellraw/title:
                    // ONLY materialize scalarized 5D context — strictly ZERO SlotFlush / SlotLoad!
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    emit(new LoweredInst.CtxMaterialize(line));
                    int aCid = pool.add(va.rawText());
                    emit(new LoweredInst.VisualAudioInvoke(va.kind(), aCid, va.rawText(), needResult, line));
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.MacroOpaqueLine mol -> {
                    boolean barrier = mol.conservativeEffects().opaqueWorldBarrier();
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    if (barrier) {
                        containsOpaqueBarrier = true;
                        emitFlushAll(line);
                    }
                    emit(new LoweredInst.CtxMaterialize(line));
                    int tCid = pool.add(mol.rawTemplate());
                    int pCid = pool.add(mol.paramNames());
                    emit(new LoweredInst.MacroOpaqueInvoke(tCid, mol.rawTemplate(), pCid, barrier, needResult, line));
                    if (barrier) {
                        emitLoadAll(line);
                    }
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.OpaqueCmd o -> {
                    containsOpaqueBarrier = true;
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    // Strictly flush all promoted scoreboard slots AND materialize scalarized 5D context before OpaqueCmd!
                    emitFlushAll(line);
                    emit(new LoweredInst.CtxMaterialize(line));
                    int aCid = pool.add(o.rawText());
                    emit(new LoweredInst.OpaqueInvoke(aCid, o.rawText(), needResult, line));
                    // Reload promoted scoreboard slots in case OpaqueCmd mutated scoreboards!
                    emitLoadAll(line);
                    if (needResult) emitStoreCommits(line);
                }
                case IrOp.ReturnOp r -> {
                    emit(new LoweredInst.QuotaCheck(1, exitBlockId, true, false, line));
                    if (r.isRunWrapper()) {
                        // Execute wrapped command(s), capture result/success, then return that from enclosing function!
                        emit(new LoweredInst.SetLastResult(false, 0, line));
                        lowerRegion(r.runBody(), true);
                        if (!isTerminated()) {
                            emit(new LoweredInst.ReturnInst(null, -1, false, true, activeNonPropTailLoopId, exitBlockId, line));
                        }
                    } else {
                        int vCid = r.value() != null ? pool.add(r.value()) : -1;
                        if (!activeStores.isEmpty()) {
                            if (r.isFail()) {
                                emit(new LoweredInst.SetLastResult(false, 0, line));
                            } else if (r.value() instanceof ValueExpr.IntConst ic) {
                                emit(new LoweredInst.SetLastResult(true, ic.value(), line));
                            }
                            emitStoreCommits(line);
                        }
                        emit(new LoweredInst.ReturnInst(r.value(), vCid, r.isFail(), false, activeNonPropTailLoopId, exitBlockId, line));
                    }
                }
            }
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

        private static Object[] tryPrepackConstantMacroArgs(Map<String, ValueExpr> boundArgs, List<String> targetParams) {
            Object[] out = new Object[targetParams.size()];
            for (int i = 0; i < targetParams.size(); i++) {
                ValueExpr v = boundArgs.get(targetParams.get(i));
                if (v == null) {
                    out[i] = null;
                } else if (v instanceof ValueExpr.IntConst ic) {
                    out[i] = ic.value();
                } else if (v instanceof ValueExpr.DoubleConst dc) {
                    out[i] = dc.value();
                } else if (v instanceof ValueExpr.BoolConst bc) {
                    out[i] = bc.value();
                } else if (v instanceof ValueExpr.StringConst sc) {
                    out[i] = sc.value();
                } else if (v instanceof ValueExpr.NbtConst nc) {
                    out[i] = nc.value();
                } else {
                    return null;
                }
            }
            return out;
        }

        private static boolean condNeedsScoreFlush(CondExpr c) {
            return switch (c) {
                case CondExpr.EntityExists ee -> ee.selector().readsScores();
                case CondExpr.PredicateRef ignored -> true;
                case CondExpr.Not n -> condNeedsScoreFlush(n.inner());
                case CondExpr.And a -> a.terms().stream().anyMatch(Builder::condNeedsScoreFlush);
                case CondExpr.Or o -> o.terms().stream().anyMatch(Builder::condNeedsScoreFlush);
                default -> false;
            };
        }

        private static boolean valueReadsNonPromotedScores(ValueExpr v) {
            return v instanceof ValueExpr.ScoreVal sv && !sv.slot().isPromotableNamedDummy();
        }
    }
}
