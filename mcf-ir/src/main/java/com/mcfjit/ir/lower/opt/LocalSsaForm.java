package com.mcfjit.ir.lower.opt;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.model.*;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Local-SSA construction (Cytron et al. iterated dominance-frontier {@code Phi} placement + dominator-tree
 * renaming) over a Layer-2 {@link LoweredFunction} CFG.
 * <p>
 * Tracks three register-level state domains in SSA form:
 * <ol>
 *   <li>JVM locals ({@link StateLoc.Local})</li>
 *   <li>Fine-grained 5D execution context slots ({@link StateLoc.Ctx})</li>
 *   <li>Register-promoted dummy scoreboard slots ({@code targetPromotedIdx >= 0})</li>
 * </ol>
 * Provides exact def-use chains, {@link PhiNode}s, and per-instruction reaching {@link SsaValue} lookups
 * consumed by SCCP, GVN/CSE, CFG LICM, and {@link com.mcfjit.ir.verify.IrVerifier}.
 */
public final class LocalSsaForm {

    public sealed interface SsaVar permits SsaVar.LocalVar, SsaVar.CtxVar, SsaVar.PromotedScoreVar {
        record LocalVar(int localId, ValueType type) implements SsaVar {
            public LocalVar { Objects.requireNonNull(type, "type"); }
        }
        record CtxVar(StateLoc.CtxSlot slot) implements SsaVar {
            public CtxVar {
                Objects.requireNonNull(slot, "slot");
                if (slot == StateLoc.CtxSlot.FLAGS) slot = StateLoc.CtxSlot.ANCHOR;
            }
        }
        record PromotedScoreVar(int promotedIdx) implements SsaVar {}
    }

    public record SsaValue(SsaVar var, int version) {
        public SsaValue { Objects.requireNonNull(var, "var"); }
    }

    public record InstSite(int blockId, int instIdx) {}

    public sealed interface DefSite permits DefSite.Entry, DefSite.Phi, DefSite.Inst {
        record Entry(SsaVar var) implements DefSite {}
        record Phi(PhiNode phi) implements DefSite {}
        record Inst(int blockId, int instIdx) implements DefSite {}
    }

    public sealed interface UseSite permits UseSite.PhiUse, UseSite.InstUse {
        record PhiUse(PhiNode phi, int predBlockId) implements UseSite {}
        record InstUse(int blockId, int instIdx) implements UseSite {}
    }

    public static final class PhiNode {
        private final int blockId;
        private final SsaVar var;
        private SsaValue result;
        private final Map<Integer, SsaValue> incoming = new LinkedHashMap<>();

        PhiNode(int blockId, SsaVar var) {
            this.blockId = blockId;
            this.var = var;
        }

        public int blockId() { return blockId; }
        public SsaVar var() { return var; }
        public SsaValue result() { return result; }
        public Map<Integer, SsaValue> incoming() { return Collections.unmodifiableMap(incoming); }

        void setResult(SsaValue result) { this.result = result; }
        void putIncoming(int predBlockId, SsaValue val) { incoming.put(predBlockId, val); }
    }

    private final LoweredFunction function;
    private final CfgGraph cfg;
    private final DominatorTree domTree;
    private final List<List<PhiNode>> phisByBlock;
    private final Map<SsaValue, DefSite> defSites;
    private final Map<SsaValue, List<UseSite>> usesOf;
    private final Map<InstSite, Map<SsaVar, SsaValue>> reachingReads;
    private final Map<InstSite, List<SsaValue>> instDefs;

    private LocalSsaForm(
            LoweredFunction function,
            CfgGraph cfg,
            DominatorTree domTree,
            List<List<PhiNode>> phisByBlock,
            Map<SsaValue, DefSite> defSites,
            Map<SsaValue, List<UseSite>> usesOf,
            Map<InstSite, Map<SsaVar, SsaValue>> reachingReads,
            Map<InstSite, List<SsaValue>> instDefs
    ) {
        this.function = function;
        this.cfg = cfg;
        this.domTree = domTree;
        this.phisByBlock = phisByBlock;
        this.defSites = defSites;
        this.usesOf = usesOf;
        this.reachingReads = reachingReads;
        this.instDefs = instDefs;
    }

    public static LocalSsaForm build(LoweredFunction fn) {
        CfgGraph cfg = CfgGraph.build(fn);
        return build(fn, cfg, DominatorTree.compute(cfg));
    }

    public static LocalSsaForm build(LoweredFunction fn, CfgGraph cfg, DominatorTree dom) {
        int n = fn.blocks().size();
        Map<SsaVar, Set<Integer>> defBlocks = new LinkedHashMap<>();
        Set<SsaVar> allVars = new LinkedHashSet<>();

        // Canonical 8 fine Ctx vars always exist (entry-defined from caller)
        for (StateLoc.CtxSlot slot : canonicalCtxSlots()) {
            allVars.add(new SsaVar.CtxVar(slot));
        }
        // Promoted score vars
        for (int i = 0; i < fn.promotedSlots().size(); i++) {
            allVars.add(new SsaVar.PromotedScoreVar(i));
        }

        // 1. Collect all variable defs per reachable block
        for (int b : cfg.rpoOrder()) {
            List<LoweredInst> insts = fn.blocks().get(b).instructions();
            for (LoweredInst inst : insts) {
                for (SsaVar v : definedVars(inst, fn)) {
                    allVars.add(v);
                    defBlocks.computeIfAbsent(v, k -> new LinkedHashSet<>()).add(b);
                }
                for (SsaVar v : readVars(inst, fn)) {
                    allVars.add(v);
                }
            }
        }

        // 2. Iterated dominance frontier Phi placement (Cytron et al.)
        List<Map<SsaVar, PhiNode>> phiMapByBlock = new ArrayList<>(n);
        for (int i = 0; i < n; i++) phiMapByBlock.add(new LinkedHashMap<>());

        for (var entry : defBlocks.entrySet()) {
            SsaVar var = entry.getKey();
            Set<Integer> defs = entry.getValue();
            Set<Integer> hasPhi = new HashSet<>();
            Deque<Integer> worklist = new ArrayDeque<>(defs);
            Set<Integer> inWork = new HashSet<>(defs);

            while (!worklist.isEmpty()) {
                int x = worklist.removeFirst();
                for (int y : dom.dominanceFrontier(x)) {
                    if (cfg.isReachable(y) && hasPhi.add(y)) {
                        phiMapByBlock.get(y).put(var, new PhiNode(y, var));
                        if (inWork.add(y)) {
                            worklist.addLast(y);
                        }
                    }
                }
            }
        }

        // 3. Dominator-tree pre-order renaming
        Map<SsaVar, Integer> nextVersion = new HashMap<>();
        Map<SsaVar, Deque<SsaValue>> stacks = new HashMap<>();
        Map<SsaValue, DefSite> defSites = new LinkedHashMap<>();
        Map<SsaValue, List<UseSite>> usesOf = new LinkedHashMap<>();
        Map<InstSite, Map<SsaVar, SsaValue>> reachingReads = new HashMap<>();
        Map<InstSite, List<SsaValue>> instDefs = new HashMap<>();

        for (SsaVar v : allVars) {
            SsaValue v0 = new SsaValue(v, 0);
            nextVersion.put(v, 1);
            Deque<SsaValue> st = new ArrayDeque<>();
            st.push(v0);
            stacks.put(v, st);
            defSites.put(v0, new DefSite.Entry(v));
        }

        if (n > 0 && cfg.isReachable(0)) {
            renameBlock(0, fn, cfg, dom, phiMapByBlock, nextVersion, stacks, defSites, usesOf, reachingReads, instDefs);
        }

        List<List<PhiNode>> phisImm = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            phisImm.add(List.copyOf(phiMapByBlock.get(i).values()));
        }

        Map<SsaValue, List<UseSite>> usesImm = new LinkedHashMap<>();
        usesOf.forEach((k, v) -> usesImm.put(k, List.copyOf(v)));

        return new LocalSsaForm(
                fn, cfg, dom,
                Collections.unmodifiableList(phisImm),
                Collections.unmodifiableMap(defSites),
                Collections.unmodifiableMap(usesImm),
                Collections.unmodifiableMap(reachingReads),
                Collections.unmodifiableMap(instDefs));
    }

    private static void renameBlock(
            int blockId,
            LoweredFunction fn,
            CfgGraph cfg,
            DominatorTree dom,
            List<Map<SsaVar, PhiNode>> phiMapByBlock,
            Map<SsaVar, Integer> nextVersion,
            Map<SsaVar, Deque<SsaValue>> stacks,
            Map<SsaValue, DefSite> defSites,
            Map<SsaValue, List<UseSite>> usesOf,
            Map<InstSite, Map<SsaVar, SsaValue>> reachingReads,
            Map<InstSite, List<SsaValue>> instDefs
    ) {
        // Explicit iterative stack frame avoids StackOverflow on very deep dominator trees (e.g. 5,000 straight-line blocks)!
        record Frame(int blockId, List<SsaVar> pushedVars, List<Integer> children, int childIdx) {}
        Deque<Frame> callStack = new ArrayDeque<>();

        int cur = blockId;
        while (true) {
            List<SsaVar> pushed = new ArrayList<>();

            // 3a. Rename Phi results in cur
            for (PhiNode phi : phiMapByBlock.get(cur).values()) {
                SsaValue fresh = pushFresh(phi.var(), nextVersion, stacks, pushed);
                phi.setResult(fresh);
                defSites.put(fresh, new DefSite.Phi(phi));
            }

            // 3b. Rename reads & defs of each instruction in cur
            List<LoweredInst> insts = fn.blocks().get(cur).instructions();
            for (int idx = 0; idx < insts.size(); idx++) {
                LoweredInst inst = insts.get(idx);
                InstSite site = new InstSite(cur, idx);

                List<SsaVar> reads = readVars(inst, fn);
                if (!reads.isEmpty()) {
                    Map<SsaVar, SsaValue> readMap = new LinkedHashMap<>();
                    for (SsaVar rv : reads) {
                        Deque<SsaValue> st = stacks.get(rv);
                        if (st != null && !st.isEmpty()) {
                            SsaValue val = st.peek();
                            if (readMap.put(rv, val) == null) {
                                usesOf.computeIfAbsent(val, k -> new ArrayList<>()).add(new UseSite.InstUse(cur, idx));
                            }
                        }
                    }
                    if (!readMap.isEmpty()) {
                        reachingReads.put(site, Collections.unmodifiableMap(readMap));
                    }
                }

                List<SsaVar> defs = definedVars(inst, fn);
                if (!defs.isEmpty()) {
                    List<SsaValue> vals = new ArrayList<>(defs.size());
                    for (SsaVar dv : defs) {
                        SsaValue fresh = pushFresh(dv, nextVersion, stacks, pushed);
                        vals.add(fresh);
                        defSites.put(fresh, new DefSite.Inst(cur, idx));
                    }
                    instDefs.put(site, List.copyOf(vals));
                }
            }

            // 3c. Fill Phi incoming operands in normal CFG successors
            for (int succ : cfg.normalSuccessors(cur)) {
                for (PhiNode phi : phiMapByBlock.get(succ).values()) {
                    Deque<SsaValue> st = stacks.get(phi.var());
                    SsaValue val = (st != null && !st.isEmpty()) ? st.peek() : new SsaValue(phi.var(), 0);
                    phi.putIncoming(cur, val);
                    usesOf.computeIfAbsent(val, k -> new ArrayList<>()).add(new UseSite.PhiUse(phi, cur));
                }
            }

            List<Integer> kids = dom.children(cur);
            callStack.push(new Frame(cur, pushed, kids, 0));

            // Advance to next child or pop finished frames
            boolean movedDown = false;
            while (!callStack.isEmpty()) {
                Frame top = callStack.pop();
                if (top.childIdx < top.children.size()) {
                    int nextChild = top.children.get(top.childIdx);
                    callStack.push(new Frame(top.blockId, top.pushedVars, top.children, top.childIdx + 1));
                    cur = nextChild;
                    movedDown = true;
                    break;
                } else {
                    for (int i = top.pushedVars.size() - 1; i >= 0; i--) {
                        stacks.get(top.pushedVars.get(i)).pop();
                    }
                }
            }
            if (!movedDown) break;
        }
    }

    private static SsaValue pushFresh(
            SsaVar var,
            Map<SsaVar, Integer> nextVersion,
            Map<SsaVar, Deque<SsaValue>> stacks,
            List<SsaVar> pushed
    ) {
        int ver = nextVersion.getOrDefault(var, 1);
        nextVersion.put(var, ver + 1);
        SsaValue val = new SsaValue(var, ver);
        stacks.computeIfAbsent(var, k -> new ArrayDeque<>()).push(val);
        pushed.add(var);
        return val;
    }

    public static List<StateLoc.CtxSlot> canonicalCtxSlots() {
        return List.of(
                StateLoc.CtxSlot.EXECUTOR,
                StateLoc.CtxSlot.X,
                StateLoc.CtxSlot.Y,
                StateLoc.CtxSlot.Z,
                StateLoc.CtxSlot.YAW,
                StateLoc.CtxSlot.PITCH,
                StateLoc.CtxSlot.DIM,
                StateLoc.CtxSlot.ANCHOR
        );
    }

    public static SsaVar varForStateLoc(StateLoc loc, LoweredFunction fn) {
        return switch (loc) {
            case StateLoc.Local l -> new SsaVar.LocalVar(l.id(), l.type());
            case StateLoc.Ctx c -> new SsaVar.CtxVar(c.slot());
            case StateLoc.Score sc -> {
                int idx = fn.promotedIndexOf(sc.slot());
                yield idx >= 0 ? new SsaVar.PromotedScoreVar(idx) : null;
            }
            case StateLoc.Storage ignored -> null;
            case StateLoc.EntityField ignored -> null;
            case StateLoc.EntityTag ignored -> null;
            case StateLoc.EntityPath ignored -> null;
            case StateLoc.Block ignored -> null;
            case StateLoc.BlockPath ignored -> null;
            case StateLoc.Bossbar ignored -> null;
        };
    }

    public static List<SsaVar> definedVars(LoweredInst inst, LoweredFunction fn) {
        return switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                if (ws.targetPromotedIdx() >= 0) {
                    yield List.of(new SsaVar.PromotedScoreVar(ws.targetPromotedIdx()));
                }
                SsaVar v = varForStateLoc(ws.target(), fn);
                yield v != null ? List.of(v) : List.of();
            }
            case LoweredInst.IntrinsicInst ii -> {
                List<SsaVar> out = new ArrayList<>(2);
                if (ii.dstLocal() >= 0 && ii.desc().returnType() != ValueType.VOID) {
                    out.add(new SsaVar.LocalVar(ii.dstLocal(), ii.desc().returnType()));
                }
                String n = ii.desc().name();
                if (n.equals("score.div") || n.equals("score.mod") || n.equals("score.reset")
                        || n.equals("score.swap") || n.equals("score.ensure_present")) {
                    for (Expr a : ii.args()) {
                        if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                            int pIdx = fn.promotedIndexOf(ss);
                            if (pIdx >= 0) out.add(new SsaVar.PromotedScoreVar(pIdx));
                        }
                    }
                }
                yield out;
            }
            case LoweredInst.SlotLoad sl -> List.of(new SsaVar.PromotedScoreVar(sl.promotedIdx()));
            case LoweredInst.StoreCommit sc -> sc.promotedIdx() >= 0
                    ? List.of(new SsaVar.PromotedScoreVar(sc.promotedIdx()))
                    : List.of();
            case LoweredInst.CtxRestore cr -> {
                int fine = ContextLivenessAnalysis.coarseToFineMask(cr.mask());
                List<SsaVar> out = new ArrayList<>();
                for (StateLoc.CtxSlot slot : canonicalCtxSlots()) {
                    if ((fine & ContextLivenessAnalysis.slotBit(slot)) != 0) {
                        out.add(new SsaVar.CtxVar(slot));
                    }
                }
                yield out;
            }
            case LoweredInst.ForkLoopBegin flb -> List.of(new SsaVar.LocalVar(flb.elemLocal(), ValueType.ENTITY));
            case LoweredInst.ForkLoopNext fln -> List.of(new SsaVar.LocalVar(fln.elemLocal(), ValueType.ENTITY));
            case LoweredInst.SlotFlush ignored -> List.of();
            case LoweredInst.CtxSave ignored -> List.of();
            case LoweredInst.CtxMaterialize ignored -> List.of();
            case LoweredInst.QuotaCheck ignored -> List.of();
            case LoweredInst.SetLastResult ignored -> List.of();
            case LoweredInst.ReadLastResult rlr -> {
                List<SsaVar> out = new ArrayList<>(2);
                if (rlr.dstSuccessLocal() >= 0) out.add(new SsaVar.LocalVar(rlr.dstSuccessLocal(), ValueType.BOOL));
                if (rlr.dstResultLocal() >= 0) out.add(new SsaVar.LocalVar(rlr.dstResultLocal(), ValueType.INT));
                yield out;
            }
            case LoweredInst.WriteLastResult ignored -> List.of();
            case LoweredInst.CondBranch ignored -> List.of();
            case LoweredInst.SwitchInst ignored -> List.of();
            case LoweredInst.Jump ignored -> List.of();
            case LoweredInst.LoopMarkIter ignored -> List.of();
            case LoweredInst.CallInst ignored -> List.of();
            case LoweredInst.BranchIfCalleeReturned ignored -> List.of();
            case LoweredInst.ReturnInst ignored -> List.of();
            case LoweredInst.ExitInst ignored -> List.of();
        };
    }

    public static List<SsaVar> readVars(LoweredInst inst, LoweredFunction fn) {
        Set<SsaVar> out = new LinkedHashSet<>();
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                collectTargetReadVars(ws.target(), fn, out);
                collectExprReadVars(ws.value(), fn, out);
            }
            case LoweredInst.IntrinsicInst ii -> {
                for (Expr a : ii.args()) {
                    collectExprReadVars(a, fn, out);
                    if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                        int pIdx = fn.promotedIndexOf(ss);
                        if (pIdx >= 0) out.add(new SsaVar.PromotedScoreVar(pIdx));
                    }
                }
                addCtxReads(ContextLivenessAnalysis.coarseToFineMask(
                        ii.desc().computeEffect(ii.args(), null).ctxReadMask()
                                | ContextLivenessAnalysis.opDescImplicitCtxMask(ii.desc(), ii.args())), out);
            }
            case LoweredInst.CondBranch cb -> collectExprReadVars(cb.cond(), fn, out);
            case LoweredInst.SwitchInst sw -> collectExprReadVars(sw.scrutinee(), fn, out);
            case LoweredInst.ReturnInst ri -> collectExprReadVars(ri.value(), fn, out);
            case LoweredInst.CallInst ci -> {
                for (Expr a : ci.args()) collectExprReadVars(a, fn, out);
                collectCalleeReadVars(ci.target(), out);
                addCtxReads(ContextLivenessAnalysis.BIT_ALL, out);
            }
            case LoweredInst.SlotFlush sf -> out.add(new SsaVar.PromotedScoreVar(sf.promotedIdx()));
            case LoweredInst.CtxSave cs -> addCtxReads(ContextLivenessAnalysis.coarseToFineMask(cs.mask()), out);
            case LoweredInst.CtxMaterialize ignored -> addCtxReads(ContextLivenessAnalysis.BIT_ALL, out);
            case LoweredInst.StoreCommit sc -> collectTargetReadVars(sc.sink(), fn, out);
            case LoweredInst.ForkLoopBegin flb -> {
                int fine = flb.relation() != null
                        ? ContextLivenessAnalysis.BIT_EXECUTOR
                        : ContextLivenessAnalysis.coarseToFineMask(
                                com.mcfjit.ir.analysis.EffectAnalyzer.selectorReadEffect(flb.selector()).ctxReadMask());
                addCtxReads(fine, out);
            }
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.QuotaCheck ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult ignored -> {}
            case LoweredInst.WriteLastResult wlr -> {
                collectExprReadVars(wlr.success(), fn, out);
                collectExprReadVars(wlr.result(), fn, out);
            }
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.ForkLoopNext ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
            case LoweredInst.ExitInst ignored -> {}
        }
        return new ArrayList<>(out);
    }

    private static void collectTargetReadVars(StateLoc loc, LoweredFunction fn, Set<SsaVar> out) {
        IrTraversal.forEachEntityRef(loc, ref -> {
            if (ref instanceof EntityRef.EntityLocal el) {
                out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
            }
        });
        if (!(loc instanceof StateLoc.Local) && !(loc instanceof StateLoc.Ctx)) {
            addCtxReads(ContextLivenessAnalysis.coarseToFineMask(loc.writeEffect().ctxReadMask()), out);
        }
    }

    private static void collectCalleeReadVars(Callee callee, Set<SsaVar> out) {
        IrTraversal.forEachEntityRef(callee, ref -> {
            if (ref instanceof EntityRef.EntityLocal el) {
                out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
            }
        });
    }

    private static void collectExprReadVars(Expr expr, LoweredFunction fn, Set<SsaVar> out) {
        if (expr == null) return;
        IrTraversal.forEachExpr(expr, e -> {
            switch (e) {
                case Expr.Load ld -> {
                    SsaVar v = varForStateLoc(ld.loc(), fn);
                    if (v != null) out.add(v);
                    else addCtxReads(ContextLivenessAnalysis.coarseToFineMask(ld.loc().readEffect().ctxReadMask()), out);
                    IrTraversal.forEachEntityRef(ld.loc(), ref -> {
                        if (ref instanceof EntityRef.EntityLocal el) {
                            out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
                        }
                    });
                }
                case Expr.HasState hs -> {
                    SsaVar v = varForStateLoc(hs.loc(), fn);
                    if (v != null) out.add(v);
                    else addCtxReads(ContextLivenessAnalysis.coarseToFineMask(hs.loc().readEffect().ctxReadMask()), out);
                    IrTraversal.forEachEntityRef(hs.loc(), ref -> {
                        if (ref instanceof EntityRef.EntityLocal el) {
                            out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
                        }
                    });
                }
                case Expr.Const c -> {
                    if (c.value() instanceof EntityRef.EntityLocal el) {
                        out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
                    } else if (c.value() instanceof Expr embedded) {
                        collectExprReadVars(embedded, fn, out);
                    } else if (c.value() instanceof NbtValueExpr nbt) {
                        addCtxReads(ContextLivenessAnalysis.coarseToFineMask(
                                com.mcfjit.ir.analysis.EffectAnalyzer.analyzeNbtExpr(nbt).ctxReadMask()), out);
                        IrTraversal.forEachNbtExpr(nbt, node -> {
                            if (node instanceof NbtValueExpr.FromEntity fe && fe.target() instanceof EntityRef.EntityLocal el) {
                                out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
                            } else if (node instanceof NbtValueExpr.StringSlice ss) {
                                collectExprReadVars(ss.start(), fn, out);
                                collectExprReadVars(ss.end(), fn, out);
                            }
                        });
                    }
                }
                case Expr.NbtTemplate nt -> {
                    addCtxReads(ContextLivenessAnalysis.coarseToFineMask(
                            com.mcfjit.ir.analysis.EffectAnalyzer.analyzeNbtExpr(nt.template()).ctxReadMask()), out);
                    IrTraversal.forEachEntityRef(nt.template(), ref -> {
                        if (ref instanceof EntityRef.EntityLocal el) {
                            out.add(new SsaVar.LocalVar(el.localIndex(), ValueType.ENTITY));
                        }
                    });
                }
                case Expr.Query q -> addCtxReads(ContextLivenessAnalysis.coarseToFineMask(
                        q.desc().computeEffect(q.args(), null).ctxReadMask()
                                | ContextLivenessAnalysis.opDescImplicitCtxMask(q.desc(), q.args())), out);
                case Expr.MacroArg ignored -> {}
                case Expr.Unary ignored -> {}
                case Expr.Binary ignored -> {}
                case Expr.InRange ignored -> {}
                case Expr.LocalDir ignored -> {}
                case Expr.Vec3 ignored -> {}
            }
        });
    }

    private static void addCtxReads(int fineMask, Set<SsaVar> out) {
        if (fineMask == 0) return;
        for (StateLoc.CtxSlot slot : canonicalCtxSlots()) {
            if ((fineMask & ContextLivenessAnalysis.slotBit(slot)) != 0) {
                out.add(new SsaVar.CtxVar(slot));
            }
        }
    }

    public LoweredFunction function() { return function; }
    public CfgGraph cfg() { return cfg; }
    public DominatorTree dominatorTree() { return domTree; }
    public List<PhiNode> phisInBlock(int blockId) {
        return (blockId >= 0 && blockId < phisByBlock.size()) ? phisByBlock.get(blockId) : List.of();
    }
    public Map<SsaValue, DefSite> defSites() { return defSites; }
    public DefSite defSiteOf(SsaValue val) { return defSites.get(val); }
    public List<UseSite> usesOf(SsaValue val) { return usesOf.getOrDefault(val, List.of()); }
    public Map<SsaVar, SsaValue> reachingReadsAt(int blockId, int instIdx) {
        return reachingReads.getOrDefault(new InstSite(blockId, instIdx), Map.of());
    }
    public SsaValue reachingValueAt(int blockId, int instIdx, SsaVar var) {
        return reachingReadsAt(blockId, instIdx).get(var);
    }
    public List<SsaValue> defsAt(int blockId, int instIdx) {
        return instDefs.getOrDefault(new InstSite(blockId, instIdx), List.of());
    }
}
