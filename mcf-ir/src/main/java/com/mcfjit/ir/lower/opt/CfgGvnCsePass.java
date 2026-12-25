package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Layer-2 Dominator-Tree Global Value Numbering &amp; Common Subexpression Elimination ({@code GVN/CSE}).
 * <p>
 * Walks the {@link DominatorTree} in pre-order with scoped expression tables keyed by SSA value versions
 * ({@link LocalSsaForm}), deduplicating identical pure expressions ({@code LocalDir}, arithmetic, comparisons,
 * {@code PURE_FUNC} queries) AND non-conflicting read-only queries/loads (e.g. {@code PRED_DAY_TIME},
 * {@code BLOCK_MATCHES}, {@code EntityField}, non-promoted {@code Score}) across straight-line code and
 * diamond CFG branches while strictly verifying zero conflicting effects via {@link EffectSummary#conflictsWith}.
 */
public final class CfgGvnCsePass {

    private CfgGvnCsePass() {}

    public record GvnResult(LoweredFunction function, int eliminatedExprs) {}

    private record ExprOccurrence(
            int defBlock,
            int defInstIdx,
            int defIntraEpoch,
            Expr expr,
            EffectSummary effect,
            boolean readsNonSsa,
            int existingLocalId, // >= 0 if already bound to a single-def local; else -1
            ValueType type
    ) {}

    private record MatSiteKey(int defBlock, int defInstIdx, Object gvnKey) {}

    private record PendingMaterialize(
            int blockId,
            int instIdx,
            StateLoc.Local local,
            Expr expr,
            boolean readsNonSsa,
            int sourceLine
    ) {
        PendingMaterialize withExpr(Expr nextExpr) {
            return new PendingMaterialize(blockId, instIdx, local, nextExpr, readsNonSsa, sourceLine);
        }
    }

    private static final class BfsScratch {
        final int[] visitEpoch;
        final int[] bfsQueue;
        int epoch;

        BfsScratch(int blockCount) {
            this.visitEpoch = new int[blockCount];
            this.bfsQueue = new int[blockCount];
        }

        int nextEpoch() {
            int e = ++epoch;
            if (e == 0) {
                Arrays.fill(visitEpoch, 0);
                e = ++epoch;
            }
            return e;
        }
    }

    public static GvnResult run(
            LoweredFunction fn,
            IrPack pack,
            EffectAnalyzer ea,
            CfgGraph cfg,
            DominatorTree dom,
            LocalSsaForm ssa
    ) {
        int n = fn.blocks().size();
        if (n == 0) return new GvnResult(fn, 0);

        // Precompute per-instruction and per-block closed EffectSummaries
        EffectSummary[][] instEffs = new EffectSummary[n][];
        EffectSummary[] blockEffs = new EffectSummary[n];
        Map<Integer, Integer> localDefCounts = new HashMap<>();

        for (int b = 0; b < n; b++) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            instEffs[b] = new EffectSummary[insts.size()];
            EffectAnalyzer.MutableEffectAcc bAcc = new EffectAnalyzer.MutableEffectAcc();
            for (int j = 0; j < insts.size(); j++) {
                LoweredInst inst = insts.get(j);
                EffectSummary e = CfgInstEffects.analyzeInst(inst, fn, pack, ea);
                instEffs[b][j] = e;
                bAcc.merge(e);
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l) {
                    localDefCounts.merge(l.id(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0) {
                    localDefCounts.merge(ii.dstLocal(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    localDefCounts.merge(flb.elemLocal(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    localDefCounts.merge(fln.elemLocal(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.ReadLastResult rlr) {
                    if (rlr.dstSuccessLocal() >= 0) localDefCounts.merge(rlr.dstSuccessLocal(), 1, Integer::sum);
                    if (rlr.dstResultLocal() >= 0) localDefCounts.merge(rlr.dstResultLocal(), 1, Integer::sum);
                }
            }
            blockEffs[b] = bAcc.build();
        }

        // Single-def original locals -> their unique defining instruction SsaValue (used for dominator-scoped alias propagation)
        Map<Integer, LocalSsaForm.SsaValue> singleDefLocalSsa = new HashMap<>();
        for (var entry : ssa.defSites().entrySet()) {
            if (entry.getValue() instanceof LocalSsaForm.DefSite.Inst
                    && entry.getKey().var() instanceof LocalSsaForm.SsaVar.LocalVar lv
                    && localDefCounts.getOrDefault(lv.localId(), 0) == 1) {
                singleDefLocalSsa.put(lv.localId(), entry.getKey());
            }
        }

        // Mutable working copy of block instructions + localTypes
        List<List<LoweredInst>> mutableBlocks = new ArrayList<>(n);
        for (int b = 0; b < n; b++) {
            mutableBlocks.add(new ArrayList<>(fn.blocks().get(b).instructions()));
        }
        Map<Integer, ValueType> localTypes = new LinkedHashMap<>(fn.localTypes());
        int origMaxLocalId = CfgInstEffects.maxLocalId(fn);
        int[] nextLocalId = new int[]{origMaxLocalId + 1};

        // Maps first-occurrence (defBlock, defInstIdx, exprKey) -> materialized StateLoc.Local
        // Keyed by defining site so sibling branches NEVER reuse an un-dominating fresh local!
        Map<MatSiteKey, StateLoc.Local> materializedLocals = new HashMap<>();
        // Materializations to insert BEFORE (blockId, instIdx) after dominator walk
        Map<Long, List<PendingMaterialize>> insertions = new LinkedHashMap<>();
        int[] eliminated = new int[1];

        // Scoped dominator-tree pre-order walk (iterative to prevent StackOverflow on huge CFGs)
        Map<Object, ExprOccurrence> activeTable = new HashMap<>();
        Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias = new HashMap<>();
        BfsScratch bfsScratch = new BfsScratch(n);
        record WalkFrame(int blockId, List<Object> addedKeys, List<LocalSsaForm.SsaValue> addedAliases,
                         List<Integer> children, int childIdx) {}
        Deque<WalkFrame> stack = new ArrayDeque<>();

        int cur = 0;
        if (cfg.isReachable(0)) {
            while (true) {
                List<Object> addedKeys = new ArrayList<>();
                List<LocalSsaForm.SsaValue> addedAliases = new ArrayList<>();
                processBlock(cur, fn, pack, cfg, dom, ssa, instEffs, blockEffs, localDefCounts,
                        singleDefLocalSsa, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                        activeTable, addedKeys, ssaAlias, addedAliases,
                        materializedLocals, insertions, eliminated, bfsScratch);

                List<Integer> kids = dom.children(cur);
                stack.push(new WalkFrame(cur, addedKeys, addedAliases, kids, 0));

                boolean movedDown = false;
                while (!stack.isEmpty()) {
                    WalkFrame top = stack.pop();
                    if (top.childIdx < top.children.size()) {
                        int nextChild = top.children.get(top.childIdx);
                        stack.push(new WalkFrame(top.blockId, top.addedKeys, top.addedAliases, top.children, top.childIdx + 1));
                        cur = nextChild;
                        movedDown = true;
                        break;
                    } else {
                        for (Object key : top.addedKeys) {
                            activeTable.remove(key);
                        }
                        for (LocalSsaForm.SsaValue aliasKey : top.addedAliases) {
                            ssaAlias.remove(aliasKey);
                        }
                    }
                }
                if (!movedDown) break;
            }
        }

        if (eliminated[0] == 0) {
            return new GvnResult(fn, 0);
        }

        // Apply pending materializations (insert WriteStateInst(freshLocal, origExpr) right before first occurrence)
        List<BasicBlock> builtBlocks = new ArrayList<>(n);
        for (int b = 0; b < n; b++) {
            List<LoweredInst> origList = mutableBlocks.get(b);
            List<LoweredInst> finalList = new ArrayList<>(origList.size() + 2);
            for (int j = 0; j < origList.size(); j++) {
                List<PendingMaterialize> pends = insertions.get(siteKey(b, j));
                if (pends != null) {
                    for (PendingMaterialize pm : pends) {
                        finalList.add(new LoweredInst.WriteStateInst(pm.local(), pm.expr(), -1, false, pm.sourceLine()));
                    }
                }
                finalList.add(origList.get(j));
            }
            builtBlocks.add(new BasicBlock(b, finalList));
        }

        LoweredFunction outFn = new LoweredFunction(
                fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                fn.promotedSlots(), localTypes,
                fn.ctxSaveSlotCount(), fn.forkLoopCount(), fn.loopCount(),
                fn.liveInCtxMask(), fn.exitBlockId(),
                builtBlocks, fn.rawTemplateLines(), fn.containsOpaqueBarrier());
        return new GvnResult(outFn, eliminated[0]);
    }

    private static void processBlock(
            int blockId,
            LoweredFunction fn,
            IrPack pack,
            CfgGraph cfg,
            DominatorTree dom,
            LocalSsaForm ssa,
            EffectSummary[][] instEffs,
            EffectSummary[] blockEffs,
            Map<Integer, Integer> localDefCounts,
            Map<Integer, LocalSsaForm.SsaValue> singleDefLocalSsa,
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int origMaxLocalId,
            int[] nextLocalId,
            Map<Object, ExprOccurrence> activeTable,
            List<Object> addedKeys,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias,
            List<LocalSsaForm.SsaValue> addedAliases,
            Map<MatSiteKey, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int[] eliminated,
            BfsScratch bfsScratch
    ) {
        List<LoweredInst> insts = mutableBlocks.get(blockId);
        for (int j = 0; j < insts.size(); j++) {
            LoweredInst inst = insts.get(j);
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(blockId, j);
            final int instIdx = j;

            // Fast whole-instruction GVN match for side-effect-free QUERY/PURE_FUNC IntrinsicInsts
            // (shares the exact same ["Q", ...] value-numbering space as Expr.Query, including ArgKind.OBJECT & ValueType.OBJECT!)
            if (inst instanceof LoweredInst.IntrinsicInst ii && isCseableQueryIntrinsic(ii)) {
                LoweredInst replaced = tryReplaceQueryIntrinsic(
                        ii, blockId, j, fn, pack, cfg, instEffs, blockEffs,
                        mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                        reads, activeTable, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch);
                if (replaced != null) {
                    insts.set(j, replaced);
                    recordLocalCopyAlias(replaced, blockId, j, ssa, reads, singleDefLocalSsa, origMaxLocalId, ssaAlias, addedAliases);
                    continue;
                }
            }

            // Check if this instruction is `WriteStateInst(Local(id), expr)` with a single-def local
            int boundLocalId = -1;
            if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l
                    && localDefCounts.getOrDefault(l.id(), 0) == 1) {
                boundLocalId = l.id();
            }
            final int finalBoundLocalId = boundLocalId;
            // Never CSE ENTITY_COUNT out of a non-counting CondBranch (preserves O(1) hasAnyEntity vs O(N) countEntities!)
            final boolean disallowEntityCountCse =
                    (inst instanceof LoweredInst.CondBranch cb && !cb.writeCountToLastResult());
            // Track intra-instruction side-effect epochs left-to-right so readsNonSsa subexpressions
            // NEVER reuse values across an intervening side-effecting subexpression or hoist above one.
            final int[] intraEpoch = new int[]{0};

            LoweredInst rewritten = CfgInstEffects.mapInstExprs(inst, rootExpr ->
                    rewriteExprGvn(rootExpr, true, finalBoundLocalId, false, disallowEntityCountCse,
                            blockId, instIdx, inst.sourceLine(), intraEpoch,
                            fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                            reads, activeTable, addedKeys, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch));
            // Also apply any same-instruction materializations (in strict inner-before-outer topological order)
            List<PendingMaterialize> sameInstMats = insertions.get(siteKey(blockId, j));
            if (sameInstMats != null) {
                for (PendingMaterialize pm : sameInstMats) {
                    Expr loadFresh = new Expr.Load(pm.local(), pm.local().type());
                    if (pm.readsNonSsa()) {
                        boolean[] stopped = new boolean[]{false};
                        rewritten = CfgInstEffects.mapInstExprs(rewritten,
                                e -> replaceExactExprBeforeSideEffect(e, pm.expr(), loadFresh, pack, stopped));
                    } else {
                        rewritten = CfgInstEffects.mapInstExprs(rewritten,
                                e -> replaceFirstExactExpr(e, pm.expr(), loadFresh));
                    }
                }
            }
            if (rewritten instanceof LoweredInst.IntrinsicInst rwii && isCseableQueryIntrinsic(rwii)) {
                if (rewritten != inst && intraEpoch[0] == 0) {
                    LoweredInst replaced = tryReplaceQueryIntrinsic(
                            rwii, blockId, j, fn, pack, cfg, instEffs, blockEffs,
                            mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                            reads, activeTable, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch);
                    if (replaced != null) {
                        rewritten = replaced;
                    }
                }
                if (rewritten instanceof LoweredInst.IntrinsicInst keptIi
                        && localDefCounts.getOrDefault(keptIi.dstLocal(), 0) == 1) {
                    Expr.Query synthetic = new Expr.Query(keptIi.desc(), keptIi.args());
                    if (!containsUnsafeDivMod(synthetic) && !OpRegistry.containsImpureRng(synthetic)) {
                        EffectSummary eff = EffectAnalyzer.analyzeExprStatic(synthetic, pack);
                        boolean readsNonSsa = readsNonSsaState(synthetic, fn, pack);
                        if (eff.isSideEffectFree() && (!readsNonSsa || intraEpoch[0] == 0)) {
                            Object key = buildGvnKey(synthetic, fn, pack, reads, origMaxLocalId, ssaAlias);
                            if (key != null && !activeTable.containsKey(key)) {
                                activeTable.put(key, new ExprOccurrence(
                                        blockId, j, 0, synthetic, eff, readsNonSsa,
                                        keptIi.dstLocal(), keptIi.desc().returnType()));
                                addedKeys.add(key);
                            }
                        }
                    }
                }
            }
            if (rewritten != inst) {
                insts.set(j, rewritten);
            }
            recordLocalCopyAlias(rewritten, blockId, j, ssa, reads, singleDefLocalSsa, origMaxLocalId, ssaAlias, addedAliases);
        }
    }

    private static void recordLocalCopyAlias(
            LoweredInst inst,
            int blockId,
            int instIdx,
            LocalSsaForm ssa,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<Integer, LocalSsaForm.SsaValue> singleDefLocalSsa,
            int origMaxLocalId,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias,
            List<LocalSsaForm.SsaValue> addedAliases
    ) {
        if (!(inst instanceof LoweredInst.WriteStateInst ws)
                || !(ws.target() instanceof StateLoc.Local dst)
                || !(ws.value() instanceof Expr.Load ld)
                || !(ld.loc() instanceof StateLoc.Local src)) {
            return;
        }
        LocalSsaForm.SsaValue dstSsa = null;
        for (LocalSsaForm.SsaValue dv : ssa.defsAt(blockId, instIdx)) {
            if (dv.var() instanceof LocalSsaForm.SsaVar.LocalVar lv && lv.localId() == dst.id()) {
                dstSsa = dv;
                break;
            }
        }
        if (dstSsa == null) return;
        LocalSsaForm.SsaValue srcSsa = reads.get(new LocalSsaForm.SsaVar.LocalVar(src.id(), src.type()));
        if (srcSsa == null) {
            if (src.id() > origMaxLocalId) {
                srcSsa = new LocalSsaForm.SsaValue(new LocalSsaForm.SsaVar.LocalVar(src.id(), src.type()), 1);
            } else {
                srcSsa = singleDefLocalSsa.get(src.id());
            }
        }
        if (srcSsa == null) return;
        LocalSsaForm.SsaValue canon = canonicalizeSsa(srcSsa, ssaAlias);
        if (canon != null && !canon.equals(dstSsa) && !ssaAlias.containsKey(dstSsa)) {
            ssaAlias.put(dstSsa, canon);
            addedAliases.add(dstSsa);
        }
    }

    private static LocalSsaForm.SsaValue canonicalizeSsa(
            LocalSsaForm.SsaValue sv,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias
    ) {
        if (sv == null || ssaAlias.isEmpty()) return sv;
        LocalSsaForm.SsaValue cur = sv;
        for (int guard = 0; guard < 32; guard++) {
            LocalSsaForm.SsaValue next = ssaAlias.get(cur);
            if (next == null || next.equals(cur)) break;
            cur = next;
        }
        return cur;
    }

    private static boolean isCseableQueryIntrinsic(LoweredInst.IntrinsicInst ii) {
        OpDesc desc = ii.desc();
        return ii.dstLocal() >= 0
                && !ii.captureResult()
                && desc.returnType() != ValueType.VOID
                && !desc.isImpureRng()
                && (desc.category() == OpDesc.OpCategory.PURE_FUNC
                        || desc.category() == OpDesc.OpCategory.QUERY);
    }

    private static LoweredInst tryReplaceQueryIntrinsic(
            LoweredInst.IntrinsicInst ii,
            int blockId,
            int instIdx,
            LoweredFunction fn,
            IrPack pack,
            CfgGraph cfg,
            EffectSummary[][] instEffs,
            EffectSummary[] blockEffs,
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int origMaxLocalId,
            int[] nextLocalId,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<Object, ExprOccurrence> activeTable,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias,
            Map<MatSiteKey, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int[] eliminated,
            BfsScratch bfsScratch
    ) {
        Expr.Query synthetic = new Expr.Query(ii.desc(), ii.args());
        if (containsUnsafeDivMod(synthetic) || OpRegistry.containsImpureRng(synthetic)) {
            return null;
        }
        EffectSummary eff = EffectAnalyzer.analyzeExprStatic(synthetic, pack);
        if (!eff.isSideEffectFree()) {
            return null;
        }
        Object key = buildGvnKey(synthetic, fn, pack, reads, origMaxLocalId, ssaAlias);
        if (key == null) {
            return null;
        }
        boolean readsNonSsa = readsNonSsaState(synthetic, fn, pack);
        ExprOccurrence prev = activeTable.get(key);
        if (prev == null) {
            return null;
        }
        if (readsNonSsa && hasConflictingPath(
                prev.defBlock(), prev.defInstIdx(), blockId, instIdx, eff, cfg, instEffs, blockEffs, bfsScratch)) {
            return null;
        }
        StateLoc.Local reuseLocal = materializeOrGetLocal(
                key, prev, blockId, instIdx, pack,
                mutableBlocks, localTypes, nextLocalId, materializedLocals, insertions, ii.sourceLine());
        if (reuseLocal == null) {
            return null;
        }
        eliminated[0]++;
        StateLoc.Local dstLoc = new StateLoc.Local(ii.dstLocal(), ii.desc().returnType());
        return new LoweredInst.WriteStateInst(dstLoc, new Expr.Load(reuseLocal, reuseLocal.type()), -1, false, ii.sourceLine());
    }

    private static Expr rewriteExprGvn(
            Expr expr,
            boolean isRootOfWriteState,
            int boundLocalId,
            boolean inConditionalRhs,
            boolean disallowEntityCountCse,
            int blockId,
            int instIdx,
            int sourceLine,
            int[] intraEpoch,
            LoweredFunction fn,
            IrPack pack,
            CfgGraph cfg,
            EffectSummary[][] instEffs,
            EffectSummary[] blockEffs,
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int origMaxLocalId,
            int[] nextLocalId,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<Object, ExprOccurrence> activeTable,
            List<Object> addedKeys,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias,
            Map<MatSiteKey, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int[] eliminated,
            BfsScratch bfsScratch
    ) {
        if (expr == null) return null;

        boolean canCseThis = isWorthCse(expr, fn)
                && !containsUnsafeDivMod(expr)
                && !(disallowEntityCountCse && containsEntityCount(expr));

        // First try to match this entire expression against an already-seen dominating expression!
        if (canCseThis) {
            EffectSummary eff = EffectAnalyzer.analyzeExprStatic(expr, pack);
            if (eff.isSideEffectFree() && !OpRegistry.containsImpureRng(expr)) {
                Object key = buildGvnKey(expr, fn, pack, reads, origMaxLocalId, ssaAlias);
                if (key != null) {
                    boolean readsNonSsa = readsNonSsaState(expr, fn, pack);
                    boolean blockedByIntraSideEffect = readsNonSsa && intraEpoch[0] > 0;
                    ExprOccurrence prev = blockedByIntraSideEffect ? null : activeTable.get(key);
                    boolean sameInstEpochConflict = prev != null
                            && prev.defBlock() == blockId
                            && prev.defInstIdx() == instIdx
                            && readsNonSsa
                            && prev.defIntraEpoch() != intraEpoch[0];
                    if (prev != null && !sameInstEpochConflict && (!readsNonSsa || !hasConflictingPath(
                            prev.defBlock(), prev.defInstIdx(), blockId, instIdx, eff, cfg, instEffs, blockEffs, bfsScratch))) {
                        StateLoc.Local reuseLocal = materializeOrGetLocal(
                                key, prev, blockId, instIdx, pack,
                                mutableBlocks, localTypes, nextLocalId, materializedLocals, insertions, sourceLine);
                        if (reuseLocal != null) {
                            eliminated[0]++;
                            return new Expr.Load(reuseLocal, reuseLocal.type());
                        }
                    }
                    // Not yet seen in dominating scope: recurse on children (marking short-circuit AND/OR RHS conditional!)
                    Expr mapped = mapChildrenGvn(expr, inConditionalRhs, disallowEntityCountCse,
                            blockId, instIdx, sourceLine, intraEpoch,
                            fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                            reads, activeTable, addedKeys, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch);
                    // NEVER record subexpressions from conditionally-evaluated short-circuit AND/OR RHS into activeTable,
                    // and NEVER record readsNonSsa expressions after an intra-instruction side effect (would hoist read above it)!
                    if (!inConditionalRhs && !blockedByIntraSideEffect && (!readsNonSsa || intraEpoch[0] == 0)) {
                        Object mappedKey = mapped == expr ? key : buildGvnKey(mapped, fn, pack, reads, origMaxLocalId, ssaAlias);
                        if (mappedKey != null && !activeTable.containsKey(mappedKey)) {
                            int existingId = isRootOfWriteState ? boundLocalId : -1;
                            activeTable.put(mappedKey, new ExprOccurrence(
                                    blockId, instIdx, intraEpoch[0], mapped, eff, readsNonSsa, existingId, mapped.type()));
                            addedKeys.add(mappedKey);
                        }
                    }
                    return mapped;
                }
            }
        }

        Expr mapped = mapChildrenGvn(expr, inConditionalRhs, disallowEntityCountCse,
                blockId, instIdx, sourceLine, intraEpoch,
                fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                reads, activeTable, addedKeys, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch);
        if (hasOwnSideEffect(expr, pack)) {
            intraEpoch[0]++;
        }
        return mapped;
    }

    private static Expr mapChildrenGvn(
            Expr expr,
            boolean inConditionalRhs,
            boolean disallowEntityCountCse,
            int blockId,
            int instIdx,
            int sourceLine,
            int[] intraEpoch,
            LoweredFunction fn,
            IrPack pack,
            CfgGraph cfg,
            EffectSummary[][] instEffs,
            EffectSummary[] blockEffs,
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int origMaxLocalId,
            int[] nextLocalId,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<Object, ExprOccurrence> activeTable,
            List<Object> addedKeys,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias,
            Map<MatSiteKey, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int[] eliminated,
            BfsScratch bfsScratch
    ) {
        if (expr instanceof Expr.Binary b && (b.op() == Expr.BinaryOp.AND || b.op() == Expr.BinaryOp.OR)) {
            Expr nl = rewriteExprGvn(b.lhs(), false, -1, inConditionalRhs, disallowEntityCountCse,
                    blockId, instIdx, sourceLine, intraEpoch,
                    fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                    reads, activeTable, addedKeys, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch);
            Expr nr = rewriteExprGvn(b.rhs(), false, -1, true, disallowEntityCountCse,
                    blockId, instIdx, sourceLine, intraEpoch,
                    fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                    reads, activeTable, addedKeys, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch);
            return (nl == b.lhs() && nr == b.rhs()) ? b : new Expr.Binary(b.op(), nl, nr, b.type());
        }
        return expr.mapChildren(child -> rewriteExprGvn(
                child, false, -1, inConditionalRhs, disallowEntityCountCse,
                blockId, instIdx, sourceLine, intraEpoch,
                fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                reads, activeTable, addedKeys, ssaAlias, materializedLocals, insertions, eliminated, bfsScratch));
    }

    private static StateLoc.Local materializeOrGetLocal(
            Object key,
            ExprOccurrence first,
            int curBlockId,
            int curInstIdx,
            IrPack pack,
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int[] nextLocalId,
            Map<MatSiteKey, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int fallbackLine
    ) {
        MatSiteKey matKey = new MatSiteKey(first.defBlock(), first.defInstIdx(), key);
        StateLoc.Local existing = materializedLocals.get(matKey);
        if (existing != null) return existing;

        if (first.existingLocalId() >= 0) {
            StateLoc.Local reuse = new StateLoc.Local(first.existingLocalId(), first.type());
            materializedLocals.put(matKey, reuse);
            return reuse;
        }

        // Apply any earlier materializations at first's site so nested CSE (inner-first OR outer-first)
        // stays in strict def-before-use topological order with ZERO double evaluation!
        long defSiteKey = siteKey(first.defBlock(), first.defInstIdx());
        List<PendingMaterialize> pends = insertions.get(defSiteKey);
        Expr effectiveExpr = first.expr();
        if (pends != null) {
            for (PendingMaterialize pm : pends) {
                Expr loadPm = new Expr.Load(pm.local(), pm.local().type());
                effectiveExpr = replaceFirstExactExpr(effectiveExpr, pm.expr(), loadPm);
            }
        }

        int firstPendHit = -1;
        if (pends != null) {
            for (int i = 0; i < pends.size(); i++) {
                if (containsExactExpr(pends.get(i).expr(), effectiveExpr)) {
                    firstPendHit = i;
                    break;
                }
            }
        }
        LoweredInst origFirstInst = mutableBlocks.get(first.defBlock()).get(first.defInstIdx());
        boolean inDefInst = first.readsNonSsa()
                ? instContainsExactExprBeforeSideEffect(origFirstInst, effectiveExpr, pack)
                : instContainsExactExpr(origFirstInst, effectiveExpr);
        boolean sameInst = (first.defBlock() == curBlockId && first.defInstIdx() == curInstIdx);
        if (firstPendHit < 0 && !inDefInst && !sameInst) {
            // Defensive fail-closed: never emit a duplicate materialization if original site can't be rewritten!
            return null;
        }

        int fid = nextLocalId[0]++;
        StateLoc.Local fresh = new StateLoc.Local(fid, first.type());
        localTypes.put(fid, first.type());
        materializedLocals.put(matKey, fresh);

        int line = origFirstInst.sourceLine() > 0 ? origFirstInst.sourceLine() : fallbackLine;
        Expr loadFresh = new Expr.Load(fresh, fresh.type());
        PendingMaterialize newPm = new PendingMaterialize(
                first.defBlock(), first.defInstIdx(), fresh, effectiveExpr, first.readsNonSsa(), line);

        if (pends == null) {
            pends = new ArrayList<>();
            insertions.put(defSiteKey, pends);
        }
        if (firstPendHit >= 0) {
            for (int i = firstPendHit; i < pends.size(); i++) {
                PendingMaterialize pm = pends.get(i);
                Expr updated = replaceFirstExactExpr(pm.expr(), effectiveExpr, loadFresh);
                if (updated != pm.expr()) {
                    pends.set(i, pm.withExpr(updated));
                }
            }
            pends.add(firstPendHit, newPm);
        } else {
            pends.add(newPm);
        }

        if (inDefInst) {
            final Expr target = effectiveExpr;
            LoweredInst updatedFirst;
            if (first.readsNonSsa()) {
                boolean[] stopped = new boolean[]{false};
                updatedFirst = CfgInstEffects.mapInstExprs(origFirstInst,
                        e -> replaceExactExprBeforeSideEffect(e, target, loadFresh, pack, stopped));
            } else {
                updatedFirst = CfgInstEffects.mapInstExprs(origFirstInst,
                        e -> replaceFirstExactExpr(e, target, loadFresh));
            }
            mutableBlocks.get(first.defBlock()).set(first.defInstIdx(), updatedFirst);
        }
        return fresh;
    }

    private static boolean hasOwnSideEffect(Expr expr, IrPack pack) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Load ld -> !ld.loc().readEffect().isSideEffectFree();
            case Expr.HasState hs -> !hs.loc().readEffect().isSideEffectFree();
            case Expr.NbtTemplate nt -> !EffectAnalyzer.analyzeNbtExpr(nt.template()).isSideEffectFree();
            case Expr.Query q -> q.desc().isImpureRng()
                    || q.desc().category() == OpDesc.OpCategory.ACTION
                    || q.desc().category() == OpDesc.OpCategory.OPAQUE
                    || q.desc().category() == OpDesc.OpCategory.MACRO_TEMPLATE
                    || !q.desc().computeEffect(q.args(), pack).isSideEffectFree();
            default -> false;
        };
    }

    private static boolean instContainsExactExprBeforeSideEffect(LoweredInst inst, Expr target, IrPack pack) {
        boolean[] found = new boolean[1];
        boolean[] stopped = new boolean[1];
        CfgInstEffects.mapInstExprs(inst, e -> {
            if (!found[0] && !stopped[0] && containsExactExprBeforeSideEffect(e, target, pack, stopped)) {
                found[0] = true;
            }
            return e;
        });
        return found[0];
    }

    private static boolean containsExactExprBeforeSideEffect(Expr root, Expr target, IrPack pack, boolean[] stopped) {
        if (root == null || stopped[0]) return false;
        if (root.equals(target)) return true;
        boolean[] found = new boolean[1];
        root.mapChildren(c -> {
            if (!found[0] && !stopped[0] && containsExactExprBeforeSideEffect(c, target, pack, stopped)) {
                found[0] = true;
            }
            return c;
        });
        if (!found[0] && !stopped[0] && hasOwnSideEffect(root, pack)) {
            stopped[0] = true;
        }
        return found[0];
    }

    private static Expr replaceExactExprBeforeSideEffect(
            Expr root,
            Expr target,
            Expr replacement,
            IrPack pack,
            boolean[] stopped
    ) {
        if (root == null || stopped[0]) return root;
        if (root.equals(target)) return replacement;
        Expr mapped = root.mapChildren(c -> replaceExactExprBeforeSideEffect(c, target, replacement, pack, stopped));
        if (!stopped[0] && hasOwnSideEffect(root, pack)) {
            stopped[0] = true;
        }
        return mapped;
    }

    private static boolean instContainsExactExpr(LoweredInst inst, Expr target) {
        boolean[] found = new boolean[1];
        CfgInstEffects.mapInstExprs(inst, e -> {
            if (!found[0] && containsExactExpr(e, target)) {
                found[0] = true;
            }
            return e;
        });
        return found[0];
    }

    private static boolean containsExactExpr(Expr root, Expr target) {
        if (root == null) return false;
        if (root.equals(target)) return true;
        boolean[] found = new boolean[1];
        root.mapChildren(c -> {
            if (!found[0] && containsExactExpr(c, target)) found[0] = true;
            return c;
        });
        return found[0];
    }

    private static boolean containsUnsafeDivMod(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Binary b -> {
                if ((b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD)
                        && !(b.rhs() instanceof Expr.Const c && c.asInt() != 0)) {
                    yield true;
                }
                yield containsUnsafeDivMod(b.lhs()) || containsUnsafeDivMod(b.rhs());
            }
            case Expr.Unary u -> containsUnsafeDivMod(u.operand());
            case Expr.InRange ir -> containsUnsafeDivMod(ir.value());
            case Expr.LocalDir ld -> containsUnsafeDivMod(ld.yaw()) || containsUnsafeDivMod(ld.pitch())
                    || containsUnsafeDivMod(ld.lx()) || containsUnsafeDivMod(ld.ly()) || containsUnsafeDivMod(ld.lz());
            case Expr.Vec3 v -> containsUnsafeDivMod(v.x()) || containsUnsafeDivMod(v.y()) || containsUnsafeDivMod(v.z());
            case Expr.Query q -> {
                for (Expr a : q.args()) if (containsUnsafeDivMod(a)) yield true;
                yield false;
            }
            default -> false;
        };
    }

    private static boolean containsEntityCount(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Query q -> {
                if (q.desc().equals(OpRegistry.ENTITY_COUNT)) yield true;
                for (Expr a : q.args()) if (containsEntityCount(a)) yield true;
                yield false;
            }
            case Expr.Unary u -> containsEntityCount(u.operand());
            case Expr.Binary b -> containsEntityCount(b.lhs()) || containsEntityCount(b.rhs());
            case Expr.InRange ir -> containsEntityCount(ir.value());
            case Expr.LocalDir ld -> containsEntityCount(ld.yaw()) || containsEntityCount(ld.pitch())
                    || containsEntityCount(ld.lx()) || containsEntityCount(ld.ly()) || containsEntityCount(ld.lz());
            case Expr.Vec3 v -> containsEntityCount(v.x()) || containsEntityCount(v.y()) || containsEntityCount(v.z());
            default -> false;
        };
    }

    private static Expr replaceFirstExactExpr(Expr root, Expr target, Expr replacement) {
        if (root == null) return null;
        if (root.equals(target)) return replacement;
        return root.mapChildren(c -> replaceFirstExactExpr(c, target, replacement));
    }

    private static boolean hasConflictingPath(
            int defBlock,
            int defInstIdx,
            int useBlock,
            int useInstIdx,
            EffectSummary readEff,
            CfgGraph cfg,
            EffectSummary[][] instEffs,
            EffectSummary[] blockEffs,
            BfsScratch bfs
    ) {
        if (defBlock == useBlock) {
            for (int k = defInstIdx; k < useInstIdx; k++) {
                if (instEffs[defBlock][k].conflictsWith(readEff)) return true;
            }
            return false;
        }
        // Tail of defBlock from defInstIdx to end
        EffectSummary[] defArr = instEffs[defBlock];
        for (int k = defInstIdx; k < defArr.length; k++) {
            if (defArr[k].conflictsWith(readEff)) return true;
        }
        // Head of useBlock before useInstIdx
        EffectSummary[] useArr = instEffs[useBlock];
        for (int k = 0; k < useInstIdx; k++) {
            if (useArr[k].conflictsWith(readEff)) return true;
        }

        // Zero-alloc backward BFS from useBlock's reachable predecessors stopping at defBlock
        int ep = bfs.nextEpoch();
        int[] vis = bfs.visitEpoch;
        int[] q = bfs.bfsQueue;
        int head = 0;
        int tail = 0;
        for (int p : cfg.normalPredecessors(useBlock)) {
            if (cfg.isReachable(p) && p != defBlock && vis[p] != ep) {
                vis[p] = ep;
                q[tail++] = p;
            }
        }
        while (head < tail) {
            int m = q[head++];
            if (blockEffs[m].conflictsWith(readEff)) return true;
            for (int p : cfg.normalPredecessors(m)) {
                if (cfg.isReachable(p) && p != defBlock && vis[p] != ep) {
                    vis[p] = ep;
                    q[tail++] = p;
                }
            }
        }
        return false;
    }

    private static boolean isWorthCse(Expr expr, LoweredFunction fn) {
        return switch (expr) {
            case Expr.Const ignored -> false;
            case Expr.MacroArg ignored -> false;
            case Expr.NbtTemplate ignored -> false;
            case Expr.Load ld -> LocalSsaForm.varForStateLoc(ld.loc(), fn) == null; // Non-register state loads (EntityField, non-promoted Score, Block, Storage)
            case Expr.HasState hs -> LocalSsaForm.varForStateLoc(hs.loc(), fn) == null;
            case Expr.LocalDir ignored -> true;
            case Expr.Vec3 ignored -> true;
            case Expr.InRange ignored -> true;
            case Expr.Unary u -> !(u.operand() instanceof Expr.Const);
            case Expr.Binary b -> !(b.lhs() instanceof Expr.Const && b.rhs() instanceof Expr.Const);
            case Expr.Query q -> !q.desc().isImpureRng()
                    && (q.desc().category() == OpDesc.OpCategory.PURE_FUNC
                        || q.desc().category() == OpDesc.OpCategory.QUERY);
        };
    }

    private static boolean readsNonSsaState(Expr expr, LoweredFunction fn, IrPack pack) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Const c -> {
                if (c.value() instanceof Expr embedded) yield readsNonSsaState(embedded, fn, pack);
                if (c.value() instanceof NbtValueExpr nbt) {
                    EffectSummary ne = com.mcfjit.ir.analysis.EffectAnalyzer.analyzeNbtExpr(nbt, pack);
                    yield ne.opaqueWorldBarrier()
                            || ne.readsBlocks()
                            || ne.storage().readAll() || !ne.storage().reads().isEmpty()
                            || ne.entities().readTypeMask() != 0L
                            || ne.entities().readFieldMask() != 0L || ne.entities().readAllTags()
                            || !ne.entities().readTags().isEmpty();
                }
                yield false;
            }
            case Expr.MacroArg ignored -> false;
            case Expr.Load ld -> LocalSsaForm.varForStateLoc(ld.loc(), fn) == null;
            case Expr.HasState hs -> LocalSsaForm.varForStateLoc(hs.loc(), fn) == null;
            case Expr.NbtTemplate ignored -> true;
            case Expr.Unary u -> readsNonSsaState(u.operand(), fn, pack);
            case Expr.Binary b -> readsNonSsaState(b.lhs(), fn, pack) || readsNonSsaState(b.rhs(), fn, pack);
            case Expr.InRange ir -> readsNonSsaState(ir.value(), fn, pack);
            case Expr.LocalDir ld -> readsNonSsaState(ld.yaw(), fn, pack) || readsNonSsaState(ld.pitch(), fn, pack)
                    || readsNonSsaState(ld.lx(), fn, pack) || readsNonSsaState(ld.ly(), fn, pack)
                    || readsNonSsaState(ld.lz(), fn, pack);
            case Expr.Vec3 v -> readsNonSsaState(v.x(), fn, pack) || readsNonSsaState(v.y(), fn, pack)
                    || readsNonSsaState(v.z(), fn, pack);
            case Expr.Query q -> {
                EffectSummary qe = q.desc().computeEffect(q.args(), pack);
                boolean nonSsaEff = qe.opaqueWorldBarrier()
                        || qe.readsBlocks() || qe.readsWorldGlobals() || qe.readsBossbar()
                        || qe.scores().readsAnyScore()
                        || qe.storage().readAll() || !qe.storage().reads().isEmpty()
                        || qe.entities().readTypeMask() != 0L
                        || qe.entities().readFieldMask() != 0L || qe.entities().readAllTags()
                        || !qe.entities().readTags().isEmpty();
                if (nonSsaEff) yield true;
                for (Expr a : q.args()) if (readsNonSsaState(a, fn, pack)) yield true;
                yield false;
            }
        };
    }

    /** Builds a canonical SSA-versioned value-numbering key for {@code expr}, or {@code null} if unkeyable. */
    private static Object buildGvnKey(
            Expr expr,
            LoweredFunction fn,
            IrPack pack,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            int origMaxLocalId,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias
    ) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Const c -> buildConstGvnKey(c, fn, pack, reads, origMaxLocalId, ssaAlias);
            case Expr.MacroArg ma -> ma;
            case Expr.Load ld -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(ld.loc(), fn);
                if (v != null) {
                    LocalSsaForm.SsaValue sv = reads.get(v);
                    if (sv == null && v instanceof LocalSsaForm.SsaVar.LocalVar lv && lv.localId() > origMaxLocalId) {
                        sv = new LocalSsaForm.SsaValue(v, 1);
                    }
                    yield canonicalizeSsa(sv, ssaAlias);
                }
                yield keyWithEntitySsa("LOAD", ld.loc(), ld.type(), reads, ssaAlias);
            }
            case Expr.HasState hs -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(hs.loc(), fn);
                if (v != null) {
                    LocalSsaForm.SsaValue sv = reads.get(v);
                    if (sv == null && v instanceof LocalSsaForm.SsaVar.LocalVar lv && lv.localId() > origMaxLocalId) {
                        sv = new LocalSsaForm.SsaValue(v, 1);
                    }
                    sv = canonicalizeSsa(sv, ssaAlias);
                    yield sv == null ? null : List.of("HAS", sv);
                }
                yield keyWithEntitySsa("HAS", hs.loc(), ValueType.BOOL, reads, ssaAlias);
            }
            case Expr.Unary u -> {
                Object ok = buildGvnKey(u.operand(), fn, pack, reads, origMaxLocalId, ssaAlias);
                yield ok == null ? null : List.of("UN", u.op(), ok, u.factor(), u.type());
            }
            case Expr.Binary b -> {
                Object lk = buildGvnKey(b.lhs(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object rk = buildGvnKey(b.rhs(), fn, pack, reads, origMaxLocalId, ssaAlias);
                if (lk == null || rk == null) yield null;
                if (b.op().isCommutative() && Integer.compare(lk.hashCode(), rk.hashCode()) > 0) {
                    Object tmp = lk; lk = rk; rk = tmp;
                }
                yield List.of("BIN", b.op(), lk, rk, b.type());
            }
            case Expr.InRange ir -> {
                Object vk = buildGvnKey(ir.value(), fn, pack, reads, origMaxLocalId, ssaAlias);
                yield vk == null ? null : List.of("RNG", vk, ir.range());
            }
            case Expr.LocalDir ld -> {
                Object ky = buildGvnKey(ld.yaw(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object kp = buildGvnKey(ld.pitch(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object kx = buildGvnKey(ld.lx(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object kly = buildGvnKey(ld.ly(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object kz = buildGvnKey(ld.lz(), fn, pack, reads, origMaxLocalId, ssaAlias);
                if (ky == null || kp == null || kx == null || kly == null || kz == null) yield null;
                yield List.of("LDIR", ld.axis(), ky, kp, kx, kly, kz);
            }
            case Expr.Vec3 v -> {
                Object kx = buildGvnKey(v.x(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object ky = buildGvnKey(v.y(), fn, pack, reads, origMaxLocalId, ssaAlias);
                Object kz = buildGvnKey(v.z(), fn, pack, reads, origMaxLocalId, ssaAlias);
                if (kx == null || ky == null || kz == null) yield null;
                yield List.of("VEC3", kx, ky, kz);
            }
            case Expr.NbtTemplate ignored -> null;
            case Expr.Query q -> {
                List<Object> parts = new ArrayList<>(q.args().size() + 3);
                parts.add("Q");
                parts.add(q.desc().name());
                // Include Ctx SSA versions read by this query (plus ABI needsLevel/needsExecutor/needsPos defense-in-depth)!
                int fineCtx = com.mcfjit.ir.analysis.ContextLivenessAnalysis.coarseToFineMask(
                        q.desc().computeEffect(q.args(), pack).ctxReadMask()
                                | com.mcfjit.ir.analysis.ContextLivenessAnalysis.opDescImplicitCtxMask(q.desc(), q.args()));
                if (fineCtx != 0) {
                    for (StateLoc.CtxSlot slot : LocalSsaForm.canonicalCtxSlots()) {
                        if ((fineCtx & com.mcfjit.ir.analysis.ContextLivenessAnalysis.slotBit(slot)) != 0) {
                            LocalSsaForm.SsaValue sv = reads.get(new LocalSsaForm.SsaVar.CtxVar(slot));
                            if (sv == null) yield null;
                            parts.add(sv);
                        }
                    }
                }
                for (Expr a : q.args()) {
                    Object ak = buildGvnKey(a, fn, pack, reads, origMaxLocalId, ssaAlias);
                    if (ak == null) yield null;
                    parts.add(ak);
                }
                yield parts;
            }
        };
    }

    private static Object buildConstGvnKey(
            Expr.Const c,
            LoweredFunction fn,
            IrPack pack,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            int origMaxLocalId,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias
    ) {
        Object val = c.value();
        if (val instanceof EntityRef.EntityLocal el) {
            LocalSsaForm.SsaValue sv = lookupLocalSsa(el.localIndex(), ValueType.ENTITY, reads, origMaxLocalId, ssaAlias);
            return sv == null ? null : List.of("CONST_EL", c, sv);
        }
        if (val instanceof Expr embedded) {
            Object ek = buildGvnKey(embedded, fn, pack, reads, origMaxLocalId, ssaAlias);
            return ek == null ? null : List.of("CONST_EXPR", ek);
        }
        if (val instanceof NbtValueExpr nbt) {
            List<Object> parts = new ArrayList<>(4);
            parts.add("CONST_NBT");
            parts.add(c);
            int fineCtx = com.mcfjit.ir.analysis.ContextLivenessAnalysis.coarseToFineMask(
                    com.mcfjit.ir.analysis.EffectAnalyzer.analyzeNbtExpr(nbt, pack).ctxReadMask());
            if (fineCtx != 0) {
                for (StateLoc.CtxSlot slot : LocalSsaForm.canonicalCtxSlots()) {
                    if ((fineCtx & com.mcfjit.ir.analysis.ContextLivenessAnalysis.slotBit(slot)) != 0) {
                        LocalSsaForm.SsaValue sv = reads.get(new LocalSsaForm.SsaVar.CtxVar(slot));
                        if (sv == null) return null;
                        parts.add(sv);
                    }
                }
            }
            boolean[] unkeyable = new boolean[1];
            IrTraversal.forEachNbtExpr(nbt, node -> {
                if (unkeyable[0]) return;
                if (node instanceof NbtValueExpr.FromEntity fe && fe.target() instanceof EntityRef.EntityLocal el) {
                    LocalSsaForm.SsaValue sv = lookupLocalSsa(el.localIndex(), ValueType.ENTITY, reads, origMaxLocalId, ssaAlias);
                    if (sv == null) unkeyable[0] = true;
                    else parts.add(sv);
                } else if (node instanceof NbtValueExpr.StringSlice ss) {
                    Object sk = buildGvnKey(ss.start(), fn, pack, reads, origMaxLocalId, ssaAlias);
                    Object ek = buildGvnKey(ss.end(), fn, pack, reads, origMaxLocalId, ssaAlias);
                    if (sk == null || ek == null) unkeyable[0] = true;
                    else {
                        parts.add(sk);
                        parts.add(ek);
                    }
                }
            });
            return unkeyable[0] ? null : parts;
        }
        return c;
    }

    private static LocalSsaForm.SsaValue lookupLocalSsa(
            int localId,
            ValueType type,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            int origMaxLocalId,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias
    ) {
        LocalSsaForm.SsaVar.LocalVar lv = new LocalSsaForm.SsaVar.LocalVar(localId, type);
        LocalSsaForm.SsaValue sv = reads.get(lv);
        if (sv == null && localId > origMaxLocalId) {
            sv = new LocalSsaForm.SsaValue(lv, 1);
        }
        return canonicalizeSsa(sv, ssaAlias);
    }

    private static Object keyWithEntitySsa(
            String tag,
            StateLoc loc,
            ValueType type,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            Map<LocalSsaForm.SsaValue, LocalSsaForm.SsaValue> ssaAlias
    ) {
        List<Object> parts = new ArrayList<>(4);
        parts.add(tag);
        parts.add(loc);
        parts.add(type);
        int fineCtx = com.mcfjit.ir.analysis.ContextLivenessAnalysis.coarseToFineMask(loc.readEffect().ctxReadMask());
        if (fineCtx != 0) {
            for (StateLoc.CtxSlot slot : LocalSsaForm.canonicalCtxSlots()) {
                if ((fineCtx & com.mcfjit.ir.analysis.ContextLivenessAnalysis.slotBit(slot)) != 0) {
                    LocalSsaForm.SsaValue sv = reads.get(new LocalSsaForm.SsaVar.CtxVar(slot));
                    if (sv == null) return null;
                    parts.add(sv);
                }
            }
        }
        boolean[] missingLocal = new boolean[1];
        IrTraversal.forEachEntityRef(loc, ref -> {
            if (ref instanceof EntityRef.EntityLocal el) {
                LocalSsaForm.SsaValue sv = canonicalizeSsa(
                        reads.get(new LocalSsaForm.SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY)), ssaAlias);
                if (sv == null) missingLocal[0] = true;
                else parts.add(sv);
            }
        });
        return missingLocal[0] ? null : parts;
    }

    private static long siteKey(int blockId, int instIdx) {
        return (((long) blockId) << 32) | (instIdx & 0xFFFFFFFFL);
    }
}
