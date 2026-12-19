package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
            Expr expr,
            EffectSummary effect,
            boolean readsNonSsa,
            int existingLocalId, // >= 0 if already bound to a single-def local; else -1
            ValueType type
    ) {}

    private record PendingMaterialize(int blockId, int instIdx, StateLoc.Local local, Expr expr, int sourceLine) {}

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
            EffectSummary bAcc = EffectSummary.PURE;
            for (int j = 0; j < insts.size(); j++) {
                LoweredInst inst = insts.get(j);
                EffectSummary e = CfgInstEffects.analyzeInst(inst, fn, pack, ea);
                instEffs[b][j] = e;
                bAcc = bAcc.merge(e);
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l) {
                    localDefCounts.merge(l.id(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0) {
                    localDefCounts.merge(ii.dstLocal(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    localDefCounts.merge(flb.elemLocal(), 1, Integer::sum);
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    localDefCounts.merge(fln.elemLocal(), 1, Integer::sum);
                }
            }
            blockEffs[b] = bAcc;
        }

        // Mutable working copy of block instructions + localTypes
        List<List<LoweredInst>> mutableBlocks = new ArrayList<>(n);
        for (int b = 0; b < n; b++) {
            mutableBlocks.add(new ArrayList<>(fn.blocks().get(b).instructions()));
        }
        Map<Integer, ValueType> localTypes = new LinkedHashMap<>(fn.localTypes());
        int origMaxLocalId = CfgInstEffects.maxLocalId(fn);
        int[] nextLocalId = new int[]{origMaxLocalId + 1};

        // Maps first-occurrence (block, inst, exprKey) -> materialized StateLoc.Local
        Map<Object, StateLoc.Local> materializedLocals = new HashMap<>();
        // Materializations to insert BEFORE (blockId, instIdx) after dominator walk
        Map<Long, List<PendingMaterialize>> insertions = new LinkedHashMap<>();
        int[] eliminated = new int[1];

        // Scoped dominator-tree pre-order walk (iterative to prevent StackOverflow on huge CFGs)
        Map<Object, ExprOccurrence> activeTable = new HashMap<>();
        record WalkFrame(int blockId, List<Object> addedKeys, List<Integer> children, int childIdx) {}
        Deque<WalkFrame> stack = new ArrayDeque<>();

        int cur = 0;
        if (cfg.isReachable(0)) {
            while (true) {
                List<Object> addedKeys = new ArrayList<>();
                processBlock(cur, fn, pack, cfg, dom, ssa, instEffs, blockEffs, localDefCounts,
                        mutableBlocks, localTypes, origMaxLocalId, nextLocalId, activeTable, addedKeys,
                        materializedLocals, insertions, eliminated);

                List<Integer> kids = dom.children(cur);
                stack.push(new WalkFrame(cur, addedKeys, kids, 0));

                boolean movedDown = false;
                while (!stack.isEmpty()) {
                    WalkFrame top = stack.pop();
                    if (top.childIdx < top.children.size()) {
                        int nextChild = top.children.get(top.childIdx);
                        stack.push(new WalkFrame(top.blockId, top.addedKeys, top.children, top.childIdx + 1));
                        cur = nextChild;
                        movedDown = true;
                        break;
                    } else {
                        for (Object key : top.addedKeys) {
                            activeTable.remove(key);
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
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int origMaxLocalId,
            int[] nextLocalId,
            Map<Object, ExprOccurrence> activeTable,
            List<Object> addedKeys,
            Map<Object, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int[] eliminated
    ) {
        List<LoweredInst> insts = mutableBlocks.get(blockId);
        for (int j = 0; j < insts.size(); j++) {
            LoweredInst inst = insts.get(j);
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(blockId, j);
            final int instIdx = j;

            // Check if this instruction is `WriteStateInst(Local(id), expr)` with a single-def local
            int boundLocalId = -1;
            if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l
                    && localDefCounts.getOrDefault(l.id(), 0) == 1) {
                boundLocalId = l.id();
            }
            final int finalBoundLocalId = boundLocalId;

            LoweredInst rewritten = CfgInstEffects.mapInstExprs(inst, rootExpr ->
                    rewriteExprGvn(rootExpr, true, finalBoundLocalId, blockId, instIdx, inst.sourceLine(),
                            fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                            reads, activeTable, addedKeys, materializedLocals, insertions, eliminated));
            // Also apply any same-instruction materializations (e.g. `Add(E, E)` inside one instruction)
            List<PendingMaterialize> sameInstMats = insertions.get(siteKey(blockId, j));
            if (sameInstMats != null) {
                for (PendingMaterialize pm : sameInstMats) {
                    Expr loadFresh = new Expr.Load(pm.local(), pm.local().type());
                    rewritten = CfgInstEffects.mapInstExprs(rewritten,
                            e -> replaceFirstExactExpr(e, pm.expr(), loadFresh));
                }
            }
            if (rewritten != inst) {
                insts.set(j, rewritten);
            }
        }
    }

    private static Expr rewriteExprGvn(
            Expr expr,
            boolean isRootOfWriteState,
            int boundLocalId,
            int blockId,
            int instIdx,
            int sourceLine,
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
            Map<Object, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int[] eliminated
    ) {
        if (expr == null) return null;

        // First try to match this entire expression against an already-seen dominating expression!
        if (isWorthCse(expr, fn)) {
            EffectSummary eff = EffectAnalyzer.analyzeExprStatic(expr, pack);
            if (eff.isSideEffectFree() && !OpRegistry.containsImpureRng(expr)) {
                Object key = buildGvnKey(expr, fn, reads, origMaxLocalId);
                if (key != null) {
                    boolean readsNonSsa = readsNonSsaState(expr, fn);
                    ExprOccurrence prev = activeTable.get(key);
                    if (prev != null && (!readsNonSsa || !hasConflictingPath(
                            prev.defBlock(), prev.defInstIdx(), blockId, instIdx, eff, cfg, instEffs, blockEffs))) {
                        StateLoc.Local reuseLocal = materializeOrGetLocal(
                                key, prev, mutableBlocks, localTypes, nextLocalId, materializedLocals, insertions, sourceLine);
                        eliminated[0]++;
                        return new Expr.Load(reuseLocal, reuseLocal.type());
                    }
                    // Not yet seen in dominating scope: record it (after recursing on children so subexprs can also CSE)
                    Expr mapped = expr.mapChildren(child -> rewriteExprGvn(
                            child, false, -1, blockId, instIdx, sourceLine,
                            fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                            reads, activeTable, addedKeys, materializedLocals, insertions, eliminated));
                    Object mappedKey = mapped == expr ? key : buildGvnKey(mapped, fn, reads, origMaxLocalId);
                    if (mappedKey != null && !activeTable.containsKey(mappedKey)) {
                        int existingId = isRootOfWriteState ? boundLocalId : -1;
                        activeTable.put(mappedKey, new ExprOccurrence(
                                blockId, instIdx, mapped, eff, readsNonSsa, existingId, mapped.type()));
                        addedKeys.add(mappedKey);
                    }
                    return mapped;
                }
            }
        }

        return expr.mapChildren(child -> rewriteExprGvn(
                child, false, -1, blockId, instIdx, sourceLine,
                fn, pack, cfg, instEffs, blockEffs, mutableBlocks, localTypes, origMaxLocalId, nextLocalId,
                reads, activeTable, addedKeys, materializedLocals, insertions, eliminated));
    }

    private static StateLoc.Local materializeOrGetLocal(
            Object key,
            ExprOccurrence first,
            List<List<LoweredInst>> mutableBlocks,
            Map<Integer, ValueType> localTypes,
            int[] nextLocalId,
            Map<Object, StateLoc.Local> materializedLocals,
            Map<Long, List<PendingMaterialize>> insertions,
            int fallbackLine
    ) {
        StateLoc.Local existing = materializedLocals.get(key);
        if (existing != null) return existing;

        if (first.existingLocalId() >= 0) {
            StateLoc.Local reuse = new StateLoc.Local(first.existingLocalId(), first.type());
            materializedLocals.put(key, reuse);
            return reuse;
        }

        // Allocate a fresh single-assignment local, insert `fresh = first.expr` right before first's instruction,
        // and replace `first.expr` inside first's instruction with `Load(fresh)`!
        int fid = nextLocalId[0]++;
        StateLoc.Local fresh = new StateLoc.Local(fid, first.type());
        localTypes.put(fid, first.type());
        materializedLocals.put(key, fresh);

        LoweredInst origFirstInst = mutableBlocks.get(first.defBlock()).get(first.defInstIdx());
        int line = origFirstInst.sourceLine() > 0 ? origFirstInst.sourceLine() : fallbackLine;
        insertions.computeIfAbsent(siteKey(first.defBlock(), first.defInstIdx()), k -> new ArrayList<>())
                .add(new PendingMaterialize(first.defBlock(), first.defInstIdx(), fresh, first.expr(), line));

        Expr loadFresh = new Expr.Load(fresh, fresh.type());
        LoweredInst updatedFirst = CfgInstEffects.mapInstExprs(origFirstInst,
                e -> replaceFirstExactExpr(e, first.expr(), loadFresh));
        mutableBlocks.get(first.defBlock()).set(first.defInstIdx(), updatedFirst);
        return fresh;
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
            EffectSummary[] blockEffs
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

        // Backward BFS from useBlock's reachable predecessors stopping at defBlock
        Deque<Integer> queue = new ArrayDeque<>();
        Set<Integer> visited = new HashSet<>();
        for (int p : cfg.normalPredecessors(useBlock)) {
            if (cfg.isReachable(p) && p != defBlock && visited.add(p)) {
                queue.addLast(p);
            }
        }
        while (!queue.isEmpty()) {
            int m = queue.removeFirst();
            if (blockEffs[m].conflictsWith(readEff)) return true;
            for (int p : cfg.normalPredecessors(m)) {
                if (cfg.isReachable(p) && p != defBlock && visited.add(p)) {
                    queue.addLast(p);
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

    private static boolean readsNonSsaState(Expr expr, LoweredFunction fn) {
        if (expr == null) return false;
        return switch (expr) {
            case Expr.Const ignored -> false;
            case Expr.MacroArg ignored -> false;
            case Expr.Load ld -> LocalSsaForm.varForStateLoc(ld.loc(), fn) == null;
            case Expr.HasState hs -> LocalSsaForm.varForStateLoc(hs.loc(), fn) == null;
            case Expr.NbtTemplate ignored -> true;
            case Expr.Unary u -> readsNonSsaState(u.operand(), fn);
            case Expr.Binary b -> readsNonSsaState(b.lhs(), fn) || readsNonSsaState(b.rhs(), fn);
            case Expr.InRange ir -> readsNonSsaState(ir.value(), fn);
            case Expr.LocalDir ld -> readsNonSsaState(ld.yaw(), fn) || readsNonSsaState(ld.pitch(), fn)
                    || readsNonSsaState(ld.lx(), fn) || readsNonSsaState(ld.ly(), fn) || readsNonSsaState(ld.lz(), fn);
            case Expr.Vec3 v -> readsNonSsaState(v.x(), fn) || readsNonSsaState(v.y(), fn) || readsNonSsaState(v.z(), fn);
            case Expr.Query q -> {
                EffectSummary qe = q.desc().computeEffect(q.args(), null);
                boolean nonSsaEff = qe.readsBlocks() || qe.readsWorldGlobals() || qe.readsBossbar()
                        || qe.scores().readsAnyScore()
                        || qe.storage().readAll() || !qe.storage().reads().isEmpty()
                        || qe.entities().readFieldMask() != 0L || qe.entities().readAllTags()
                        || !qe.entities().readTags().isEmpty();
                if (nonSsaEff) yield true;
                for (Expr a : q.args()) if (readsNonSsaState(a, fn)) yield true;
                yield false;
            }
        };
    }

    /** Builds a canonical SSA-versioned value-numbering key for {@code expr}, or {@code null} if unkeyable. */
    private static Object buildGvnKey(
            Expr expr,
            LoweredFunction fn,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads,
            int origMaxLocalId
    ) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Const c -> c;
            case Expr.MacroArg ma -> ma;
            case Expr.Load ld -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(ld.loc(), fn);
                if (v != null) {
                    LocalSsaForm.SsaValue sv = reads.get(v);
                    if (sv == null && v instanceof LocalSsaForm.SsaVar.LocalVar lv && lv.localId() > origMaxLocalId) {
                        yield new LocalSsaForm.SsaValue(v, 1);
                    }
                    yield sv;
                }
                yield keyWithEntitySsa("LOAD", ld.loc(), ld.type(), reads);
            }
            case Expr.HasState hs -> {
                LocalSsaForm.SsaVar v = LocalSsaForm.varForStateLoc(hs.loc(), fn);
                if (v != null) {
                    LocalSsaForm.SsaValue sv = reads.get(v);
                    if (sv == null && v instanceof LocalSsaForm.SsaVar.LocalVar lv && lv.localId() > origMaxLocalId) {
                        sv = new LocalSsaForm.SsaValue(v, 1);
                    }
                    yield sv == null ? null : List.of("HAS", sv);
                }
                yield keyWithEntitySsa("HAS", hs.loc(), ValueType.BOOL, reads);
            }
            case Expr.Unary u -> {
                Object ok = buildGvnKey(u.operand(), fn, reads, origMaxLocalId);
                yield ok == null ? null : List.of("UN", u.op(), ok, u.factor(), u.type());
            }
            case Expr.Binary b -> {
                Object lk = buildGvnKey(b.lhs(), fn, reads, origMaxLocalId);
                Object rk = buildGvnKey(b.rhs(), fn, reads, origMaxLocalId);
                if (lk == null || rk == null) yield null;
                if (b.op().isCommutative() && Integer.compare(lk.hashCode(), rk.hashCode()) > 0) {
                    Object tmp = lk; lk = rk; rk = tmp;
                }
                yield List.of("BIN", b.op(), lk, rk, b.type());
            }
            case Expr.InRange ir -> {
                Object vk = buildGvnKey(ir.value(), fn, reads, origMaxLocalId);
                yield vk == null ? null : List.of("RNG", vk, ir.range());
            }
            case Expr.LocalDir ld -> {
                Object ky = buildGvnKey(ld.yaw(), fn, reads, origMaxLocalId);
                Object kp = buildGvnKey(ld.pitch(), fn, reads, origMaxLocalId);
                Object kx = buildGvnKey(ld.lx(), fn, reads, origMaxLocalId);
                Object kly = buildGvnKey(ld.ly(), fn, reads, origMaxLocalId);
                Object kz = buildGvnKey(ld.lz(), fn, reads, origMaxLocalId);
                if (ky == null || kp == null || kx == null || kly == null || kz == null) yield null;
                yield List.of("LDIR", ld.axis(), ky, kp, kx, kly, kz);
            }
            case Expr.Vec3 v -> {
                Object kx = buildGvnKey(v.x(), fn, reads, origMaxLocalId);
                Object ky = buildGvnKey(v.y(), fn, reads, origMaxLocalId);
                Object kz = buildGvnKey(v.z(), fn, reads, origMaxLocalId);
                if (kx == null || ky == null || kz == null) yield null;
                yield List.of("VEC3", kx, ky, kz);
            }
            case Expr.NbtTemplate ignored -> null;
            case Expr.Query q -> {
                List<Object> parts = new ArrayList<>(q.args().size() + 3);
                parts.add("Q");
                parts.add(q.desc().name());
                // Include Ctx SSA versions read by this query!
                int fineCtx = com.mcfjit.ir.analysis.ContextLivenessAnalysis.coarseToFineMask(
                        q.desc().computeEffect(q.args(), null).ctxReadMask());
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
                    Object ak = buildGvnKey(a, fn, reads, origMaxLocalId);
                    if (ak == null) yield null;
                    parts.add(ak);
                }
                yield parts;
            }
        };
    }

    private static Object keyWithEntitySsa(
            String tag,
            StateLoc loc,
            ValueType type,
            Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads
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
                LocalSsaForm.SsaValue sv = reads.get(new LocalSsaForm.SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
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
