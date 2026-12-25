package com.mcfjit.ir.verify;

import com.mcfjit.ir.analysis.RegionFlowUtils;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.lower.opt.LocalSsaForm;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Structural &amp; Soundness Verifier for both Layer-1 ({@link IrFunction}/{@link IrPack}) and
 * Layer-2 ({@link LoweredFunction} CFG + {@link LocalSsaForm}) Orthogonal IR v2 (ADR-5).
 * <p>
 * Catches malformed IR invariants immediately at pass/lowering boundaries:
 * <ul>
 *   <li><b>Layer-1</b>: {@code LoopControl} strictly inside enclosing {@code Loop} (never crossing
 *       {@code ForEachEntity}/{@code CaptureResult}/{@code Return.runBody}), strictly ascending unique
 *       {@code Switch} keys, {@code Intrinsic}/{@code Query} arg count &amp; {@code CONST_OBJ} / return-type
 *       contracts matching {@link OpDesc}, {@link StateLoc.Local} type consistency across all defs &amp; uses,
 *       and definite-initialization dominance for {@link EntityRef.EntityLocal}.</li>
 *   <li><b>Layer-2</b>: dense block IDs, valid terminator placement &amp; target block bounds,
 *       {@code SwitchInst} sorted keys, CFG reachability/predecessor consistency, promoted slot
 *       bounds &amp; index alignment, {@code CtxSave}/{@code ForkLoop}/{@code LoopMarkIter} slot bounds,
 *       {@code EntityLocal} dominance via {@link DominatorTree}, and SSA dominance / {@code Phi} predecessor alignment.</li>
 * </ul>
 */
public final class IrVerifier {

    private IrVerifier() {}

    public record Violation(String scope, String message) {
        public Violation {
            Objects.requireNonNull(scope, "scope");
            Objects.requireNonNull(message, "message");
        }

        @Override
        public String toString() {
            return "[" + scope + "] " + message;
        }
    }

    public record VerificationResult(List<Violation> violations) {
        public VerificationResult {
            violations = List.copyOf(Objects.requireNonNull(violations, "violations"));
        }

        public boolean isValid() {
            return violations.isEmpty();
        }

        public void throwIfInvalid() {
            if (!violations.isEmpty()) {
                throw new IrVerificationException(violations);
            }
        }
    }

    public static final class IrVerificationException extends IllegalStateException {
        private final List<Violation> violations;

        public IrVerificationException(List<Violation> violations) {
            super(formatMessage(violations));
            this.violations = List.copyOf(violations);
        }

        public List<Violation> violations() {
            return violations;
        }

        private static String formatMessage(List<Violation> violations) {
            StringBuilder sb = new StringBuilder("IR verification failed with ")
                    .append(violations.size()).append(" violation(s):");
            int limit = Math.min(20, violations.size());
            for (int i = 0; i < limit; i++) {
                sb.append("\n  - ").append(violations.get(i));
            }
            if (violations.size() > limit) {
                sb.append("\n  ... and ").append(violations.size() - limit).append(" more");
            }
            return sb.toString();
        }
    }

    // ---- Public Verification Entrypoints ----

    public static VerificationResult verifyPack(IrPack pack) {
        Objects.requireNonNull(pack, "pack");
        List<Violation> violations = new ArrayList<>();
        for (IrFunction fn : pack.functions().values()) {
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) continue;
            verifyFunctionInto(fn, violations);
        }
        return new VerificationResult(violations);
    }

    public static VerificationResult verifyFunction(IrFunction fn) {
        Objects.requireNonNull(fn, "fn");
        List<Violation> violations = new ArrayList<>();
        if (fn.kind() != FunctionKind.DYNAMIC_MACRO) {
            verifyFunctionInto(fn, violations);
        }
        return new VerificationResult(violations);
    }

    public static VerificationResult verifyLowered(LoweredFunction fn) {
        return verifyLowered(fn, true);
    }

    public static VerificationResult verifyLowered(LoweredFunction fn, boolean checkSsaDominance) {
        Objects.requireNonNull(fn, "fn");
        List<Violation> violations = new ArrayList<>();
        if (fn.kind() != FunctionKind.DYNAMIC_MACRO) {
            verifyLoweredInto(fn, checkSsaDominance, violations);
        }
        return new VerificationResult(violations);
    }

    public static VerificationResult verifySsaForm(LocalSsaForm ssa) {
        Objects.requireNonNull(ssa, "ssa");
        List<Violation> violations = new ArrayList<>();
        verifySsaFormInto(ssa, violations);
        return new VerificationResult(violations);
    }

    public static void assertValid(IrPack pack) {
        verifyPack(pack).throwIfInvalid();
    }

    public static void assertValid(IrFunction fn) {
        verifyFunction(fn).throwIfInvalid();
    }

    public static void assertValid(LoweredFunction fn) {
        verifyLowered(fn, true).throwIfInvalid();
    }

    public static void assertValid(LocalSsaForm ssa) {
        verifySsaForm(ssa).throwIfInvalid();
    }

    // ---- Layer-1 Verification Implementation ----

    private static void verifyFunctionInto(IrFunction fn, List<Violation> violations) {
        String scope = fn.id().toString();
        Map<Integer, ValueType> localTypes = new HashMap<>();
        Set<Integer> defEntityLocals = new HashSet<>();
        verifyRegion(fn.body(), scope, false, localTypes, defEntityLocals, violations);
    }

    /**
     * Verifies a Layer-1 {@link Region}, returning the set of definitely-defined {@code ENTITY} locals
     * upon normal fallthrough out of {@code region}.
     */
    private static Set<Integer> verifyRegion(
            Region region,
            String scope,
            boolean inDirectLoopScope,
            Map<Integer, ValueType> localTypes,
            Set<Integer> entryEntityLocals,
            List<Violation> violations
    ) {
        Set<Integer> currentEntityLocals = new HashSet<>(entryEntityLocals);
        for (IrOp op : region.ops()) {
            switch (op) {
                case IrOp.If g -> {
                    verifyExpr(g.cond(), scope, localTypes, currentEntityLocals, violations);
                    Set<Integer> thenOut = verifyRegion(g.thenBody(), scope, inDirectLoopScope,
                            localTypes, currentEntityLocals, violations);
                    Set<Integer> elseOut = verifyRegion(g.elseBody(), scope, inDirectLoopScope,
                            localTypes, currentEntityLocals, violations);
                    boolean thenTerms = RegionFlowUtils.regionAlwaysTerminates(g.thenBody());
                    boolean elseTerms = !g.elseBody().isEmpty() && RegionFlowUtils.regionAlwaysTerminates(g.elseBody());
                    if (thenTerms && !elseTerms) {
                        currentEntityLocals = elseOut;
                    } else if (!thenTerms && elseTerms) {
                        currentEntityLocals = thenOut;
                    } else if (!thenTerms && !elseTerms) {
                        thenOut.retainAll(elseOut);
                        currentEntityLocals = thenOut;
                    }
                }
                case IrOp.Switch sw -> {
                    verifyExpr(sw.scrutinee(), scope, localTypes, currentEntityLocals, violations);
                    if (sw.scrutinee().type() != ValueType.INT) {
                        violations.add(new Violation(scope, "Switch scrutinee must have type INT, got " + sw.scrutinee().type()
                                + " at line " + sw.sourceLine()));
                    }
                    List<IrOp.SwitchCase> cases = sw.cases();
                    for (int i = 1; i < cases.size(); i++) {
                        int prevKey = cases.get(i - 1).key();
                        int curKey = cases.get(i).key();
                        if (curKey <= prevKey) {
                            violations.add(new Violation(scope, "Switch keys must be strictly ascending & unique: "
                                    + prevKey + " followed by " + curKey + " at line " + sw.sourceLine()));
                        }
                    }
                    Set<Integer> mergedOut = null;
                    for (IrOp.SwitchCase sc : cases) {
                        Set<Integer> branchOut = verifyRegion(sc.body(), scope, inDirectLoopScope,
                                localTypes, currentEntityLocals, violations);
                        if (!RegionFlowUtils.regionAlwaysTerminates(sc.body())) {
                            if (mergedOut == null) mergedOut = new HashSet<>(branchOut);
                            else mergedOut.retainAll(branchOut);
                        }
                    }
                    Set<Integer> defOut = verifyRegion(sw.defaultBody(), scope, inDirectLoopScope,
                            localTypes, currentEntityLocals, violations);
                    if (sw.defaultBody().isEmpty() || !RegionFlowUtils.regionAlwaysTerminates(sw.defaultBody())) {
                        if (mergedOut == null) mergedOut = new HashSet<>(defOut);
                        else mergedOut.retainAll(defOut);
                    }
                    if (mergedOut != null) {
                        currentEntityLocals = mergedOut;
                    }
                }
                case IrOp.Loop l -> {
                    // Loop body executes inside direct loop scope; definitions inside body do not dominate entry
                    verifyRegion(l.body(), scope, true, localTypes, currentEntityLocals, violations);
                }
                case IrOp.LoopControl lc -> {
                    if (!inDirectLoopScope) {
                        violations.add(new Violation(scope, "LoopControl(" + lc.kind()
                                + ") is not directly enclosed by a Loop (or crosses ForEachEntity/CaptureResult/Return boundary) at line "
                                + lc.sourceLine()));
                    }
                }
                case IrOp.Return r -> {
                    if (r.value() != null) {
                        verifyExpr(r.value(), scope, localTypes, currentEntityLocals, violations);
                    }
                    if (r.isRunWrapper()) {
                        verifyRegion(r.runBody(), scope, false, localTypes, currentEntityLocals, violations);
                    }
                }
                case IrOp.ForEachEntity f -> {
                    if (f.elemLocal() < 0) {
                        violations.add(new Violation(scope, "ForEachEntity elemLocal must be >= 0, got "
                                + f.elemLocal() + " at line " + f.sourceLine()));
                    } else {
                        checkLocalType(f.elemLocal(), ValueType.ENTITY, scope, "ForEachEntity elemLocal", f.sourceLine(), localTypes, violations);
                    }
                    Set<Integer> bodyEntities = new HashSet<>(currentEntityLocals);
                    if (f.elemLocal() >= 0) bodyEntities.add(f.elemLocal());
                    // LoopControl inside ForEachEntity cannot legally break/continue an outer Loop!
                    verifyRegion(f.body(), scope, false, localTypes, bodyEntities, violations);
                }
                case IrOp.CaptureResult cr -> {
                    verifyStateLocUse(cr.sink(), scope, cr.sourceLine(), localTypes, currentEntityLocals, violations);
                    verifyRegion(cr.body(), scope, false, localTypes, currentEntityLocals, violations);
                }
                case IrOp.WriteState ws -> {
                    verifyExpr(ws.value(), scope, localTypes, currentEntityLocals, violations);
                    if (ws.target() instanceof StateLoc.Local l) {
                        if (l.id() < 0) {
                            violations.add(new Violation(scope, "StateLoc.Local id must be >= 0, got " + l.id()
                                    + " at line " + ws.sourceLine()));
                        } else {
                            checkLocalType(l.id(), l.type(), scope, "WriteState target", ws.sourceLine(), localTypes, violations);
                            if (l.type() == ValueType.ENTITY) {
                                currentEntityLocals.add(l.id());
                            }
                        }
                    } else {
                        verifyStateLocUse(ws.target(), scope, ws.sourceLine(), localTypes, currentEntityLocals, violations);
                    }
                }
                case IrOp.Call c -> {
                    Set<Integer> liveEntities = currentEntityLocals;
                    IrTraversal.forEachEntityRef(c.target(), ref ->
                            verifyEntityRefDominance(ref, scope, c.sourceLine(), localTypes, liveEntities, violations));
                    for (Expr arg : c.args()) {
                        verifyExpr(arg, scope, localTypes, currentEntityLocals, violations);
                    }
                }
                case IrOp.Intrinsic intr -> {
                    verifyOpDescContract(intr.desc(), intr.args(), intr.dstLocal(), false, scope, intr.sourceLine(), violations);
                    for (Expr arg : intr.args()) {
                        verifyExpr(arg, scope, localTypes, currentEntityLocals, violations);
                    }
                    if (intr.dstLocal() >= 0 && intr.desc().returnType() != ValueType.VOID) {
                        checkLocalType(intr.dstLocal(), intr.desc().returnType(), scope,
                                "Intrinsic(" + intr.desc().name() + ") dstLocal", intr.sourceLine(), localTypes, violations);
                        if (intr.desc().returnType() == ValueType.ENTITY) {
                            currentEntityLocals.add(intr.dstLocal());
                        }
                    }
                }
            }
        }
        return currentEntityLocals;
    }

    private static void verifyOpDescContract(
            OpDesc desc,
            List<Expr> args,
            int dstLocal,
            boolean isExprQuery,
            String scope,
            int line,
            List<Violation> violations
    ) {
        if (!desc.acceptsArgCount(args.size())) {
            violations.add(new Violation(scope, (isExprQuery ? "Query " : "Intrinsic ")
                    + desc.name() + " expects " + desc.minArgCount()
                    + (desc.metadataArgCount() > 0 ? ".." + desc.maxArgCount() : "")
                    + " args, got " + args.size() + " at line " + line));
        }
        if (isExprQuery && desc.returnType() == ValueType.VOID) {
            violations.add(new Violation(scope, "Expr.Query " + desc.name() + " must have non-VOID returnType at line " + line));
        }
        if (!isExprQuery && dstLocal >= 0 && desc.returnType() == ValueType.VOID) {
            violations.add(new Violation(scope, "Intrinsic " + desc.name()
                    + " binds dstLocal=" + dstLocal + " but has VOID returnType at line " + line));
        }
        List<OpDesc.ArgKind> kinds = desc.argKinds();
        int checkCount = Math.min(kinds.size(), args.size());
        for (int i = 0; i < checkCount; i++) {
            Expr arg = args.get(i);
            if (arg == null) {
                violations.add(new Violation(scope, desc.name() + " arg[" + i + "] is null at line " + line));
                continue;
            }
            if (kinds.get(i) == OpDesc.ArgKind.CONST_OBJ && !(arg instanceof Expr.Const)) {
                violations.add(new Violation(scope, desc.name() + " arg[" + i + "] has ArgKind.CONST_OBJ but got "
                        + arg.getClass().getSimpleName() + " at line " + line));
            }
        }
    }

    private static void verifyExpr(
            Expr expr,
            String scope,
            Map<Integer, ValueType> localTypes,
            Set<Integer> defEntityLocals,
            List<Violation> violations
    ) {
        if (expr == null) return;
        switch (expr) {
            case Expr.Const c -> {
                if (c.value() == null && (c.type() == ValueType.INT || c.type() == ValueType.DOUBLE
                        || c.type() == ValueType.FLOAT || c.type() == ValueType.BOOL)) {
                    violations.add(new Violation(scope, "Expr.Const has null value for primitive type " + c.type()));
                }
                if (c.value() instanceof EntityRef ref) {
                    verifyEntityRefDominance(ref, scope, 0, localTypes, defEntityLocals, violations);
                } else if (c.value() instanceof NbtValueExpr nbt) {
                    verifyNbtExpr(nbt, scope, localTypes, defEntityLocals, violations);
                } else if (c.value() instanceof Expr embedded) {
                    verifyExpr(embedded, scope, localTypes, defEntityLocals, violations);
                }
            }
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Local l && l.type() != ld.type()) {
                    violations.add(new Violation(scope, "Expr.Load type " + ld.type()
                            + " mismatches StateLoc.Local(" + l.id() + ", " + l.type() + ")"));
                }
                verifyStateLocUse(ld.loc(), scope, 0, localTypes, defEntityLocals, violations);
            }
            case Expr.HasState hs -> verifyStateLocUse(hs.loc(), scope, 0, localTypes, defEntityLocals, violations);
            case Expr.MacroArg ignored -> {}
            case Expr.Unary u -> verifyExpr(u.operand(), scope, localTypes, defEntityLocals, violations);
            case Expr.Binary b -> {
                verifyExpr(b.lhs(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(b.rhs(), scope, localTypes, defEntityLocals, violations);
            }
            case Expr.InRange ir -> verifyExpr(ir.value(), scope, localTypes, defEntityLocals, violations);
            case Expr.LocalDir ld -> {
                verifyExpr(ld.yaw(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(ld.pitch(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(ld.lx(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(ld.ly(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(ld.lz(), scope, localTypes, defEntityLocals, violations);
            }
            case Expr.Vec3 v -> {
                verifyExpr(v.x(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(v.y(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(v.z(), scope, localTypes, defEntityLocals, violations);
            }
            case Expr.NbtTemplate nt -> verifyNbtExpr(nt.template(), scope, localTypes, defEntityLocals, violations);
            case Expr.Query q -> {
                verifyOpDescContract(q.desc(), q.args(), -1, true, scope, 0, violations);
                for (Expr a : q.args()) {
                    verifyExpr(a, scope, localTypes, defEntityLocals, violations);
                }
            }
        }
    }

    private static void verifyNbtExpr(
            NbtValueExpr nbt,
            String scope,
            Map<Integer, ValueType> localTypes,
            Set<Integer> defEntityLocals,
            List<Violation> violations
    ) {
        if (nbt == null) return;
        switch (nbt) {
            case NbtValueExpr.FromEntity fe -> verifyEntityRefDominance(fe.target(), scope, 0, localTypes, defEntityLocals, violations);
            case NbtValueExpr.StringSlice ss -> {
                verifyNbtExpr(ss.source(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(ss.start(), scope, localTypes, defEntityLocals, violations);
                verifyExpr(ss.end(), scope, localTypes, defEntityLocals, violations);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                for (NbtValueExpr v : c.entries().values()) verifyNbtExpr(v, scope, localTypes, defEntityLocals, violations);
            }
            case NbtValueExpr.MacroTemplateList l -> {
                for (NbtValueExpr v : l.elements()) verifyNbtExpr(v, scope, localTypes, defEntityLocals, violations);
            }
            case NbtValueExpr.Literal ignored -> {}
            case NbtValueExpr.FromStorage ignored -> {}
            case NbtValueExpr.FromBlock ignored -> {}
            case NbtValueExpr.MacroParam ignored -> {}
            case NbtValueExpr.None ignored -> {}
        }
    }

    private static void verifyStateLocUse(
            StateLoc loc,
            String scope,
            int line,
            Map<Integer, ValueType> localTypes,
            Set<Integer> defEntityLocals,
            List<Violation> violations
    ) {
        switch (loc) {
            case StateLoc.Local l -> {
                if (l.id() < 0) {
                    violations.add(new Violation(scope, "StateLoc.Local id must be >= 0, got " + l.id()));
                } else {
                    checkLocalType(l.id(), l.type(), scope, "StateLoc.Local use", line, localTypes, violations);
                }
            }
            case StateLoc.EntityField ef -> verifyEntityRefDominance(ef.entity(), scope, line, localTypes, defEntityLocals, violations);
            case StateLoc.EntityTag et -> verifyEntityRefDominance(et.entity(), scope, line, localTypes, defEntityLocals, violations);
            case StateLoc.EntityPath ep -> verifyEntityRefDominance(ep.entity(), scope, line, localTypes, defEntityLocals, violations);
            case StateLoc.Ctx ignored -> {}
            case StateLoc.Score ignored -> {}
            case StateLoc.Storage ignored -> {}
            case StateLoc.Block ignored -> {}
            case StateLoc.BlockPath ignored -> {}
            case StateLoc.Bossbar ignored -> {}
        }
    }

    private static void verifyEntityRefDominance(
            EntityRef ref,
            String scope,
            int line,
            Map<Integer, ValueType> localTypes,
            Set<Integer> defEntityLocals,
            List<Violation> violations
    ) {
        if (ref instanceof EntityRef.EntityLocal el) {
            if (el.localIndex() < 0) {
                violations.add(new Violation(scope, "EntityRef.EntityLocal index must be >= 0, got "
                        + el.localIndex() + " at line " + line));
                return;
            }
            checkLocalType(el.localIndex(), ValueType.ENTITY, scope, "EntityRef.EntityLocal", line, localTypes, violations);
            if (!defEntityLocals.contains(el.localIndex())) {
                violations.add(new Violation(scope, "EntityRef.EntityLocal(" + el.localIndex()
                        + ") used without dominating ENTITY definition at line " + line));
            }
        }
    }

    private static void checkLocalType(
            int localId,
            ValueType type,
            String scope,
            String context,
            int line,
            Map<Integer, ValueType> localTypes,
            List<Violation> violations
    ) {
        if (type == ValueType.VOID) {
            violations.add(new Violation(scope, context + " Local(" + localId + ") cannot have type VOID at line " + line));
            return;
        }
        ValueType prev = localTypes.putIfAbsent(localId, type);
        if (prev != null && prev != type) {
            violations.add(new Violation(scope, "Local(" + localId + ") type mismatch in " + context
                    + ": previously " + prev + ", now " + type + " at line " + line));
        }
    }

    // ---- Layer-2 Verification Implementation ----

    private static void verifyLoweredInto(LoweredFunction fn, boolean checkSsaDominance, List<Violation> violations) {
        String scope = fn.id() + "[CFG]";
        List<BasicBlock> blocks = fn.blocks();
        int n = blocks.size();
        if (n == 0) {
            violations.add(new Violation(scope, "LoweredFunction must have at least 1 basic block"));
            return;
        }
        if (fn.exitBlockId() < 0 || fn.exitBlockId() >= n) {
            violations.add(new Violation(scope, "Invalid exitBlockId=" + fn.exitBlockId() + " for blockCount=" + n));
        }

        // 1. Promoted slot table invariants
        List<PromotedSlot> promoted = fn.promotedSlots();
        if (promoted.size() > 64) {
            violations.add(new Violation(scope, "promotedSlots exceeds 64-bit mask limit: " + promoted.size()));
        }
        Set<ScoreSlot> seenPromoted = new HashSet<>();
        for (int i = 0; i < promoted.size(); i++) {
            PromotedSlot p = promoted.get(i);
            if (p.promotedIdx() != i) {
                violations.add(new Violation(scope, "PromotedSlot at index " + i + " has mismatched promotedIdx=" + p.promotedIdx()));
            }
            if (!seenPromoted.add(p.slot())) {
                violations.add(new Violation(scope, "Duplicate PromotedSlot for " + p.slot()));
            }
        }

        // 2. Per-block structural & instruction invariants
        for (int i = 0; i < n; i++) {
            BasicBlock bb = blocks.get(i);
            if (bb.id() != i) {
                violations.add(new Violation(scope, "BasicBlock at index " + i + " has mismatched id=" + bb.id()));
            }
            List<LoweredInst> insts = bb.instructions();
            if (insts.isEmpty()) {
                violations.add(new Violation(scope, "BasicBlock B" + i + " is empty (missing terminator)"));
                continue;
            }
            for (int j = 0; j < insts.size(); j++) {
                LoweredInst inst = insts.get(j);
                boolean isLast = (j == insts.size() - 1);
                boolean isTerm = CfgGraph.isTerminator(inst);
                if (isTerm && !isLast) {
                    violations.add(new Violation(scope, "Terminator " + inst.getClass().getSimpleName()
                            + " appears before end of B" + i + " (at inst " + j + "/" + insts.size() + ")"));
                }
                if (isLast && !isTerm) {
                    violations.add(new Violation(scope, "BasicBlock B" + i + " does not end with a terminator (ends with "
                            + inst.getClass().getSimpleName() + ")"));
                }
                verifyLoweredInst(inst, i, n, fn, violations);
            }
        }

        if (fn.exitBlockId() >= 0 && fn.exitBlockId() < n) {
            List<LoweredInst> exitInsts = blocks.get(fn.exitBlockId()).instructions();
            if (exitInsts.isEmpty() || !(exitInsts.get(exitInsts.size() - 1) instanceof LoweredInst.ExitInst)) {
                violations.add(new Violation(scope, "Exit block B" + fn.exitBlockId() + " must terminate with ExitInst"));
            }
        }

        // Abort CFG/SSA graph checks if block targets were out of bounds
        if (!violations.isEmpty()) {
            boolean hasBoundsErr = violations.stream().anyMatch(v -> v.message().contains("out-of-bounds block target"));
            if (hasBoundsErr) return;
        }

        // 3. CFG consistency, DominatorTree & EntityLocal dominance, and LocalSsaForm checks
        CfgGraph cfg = CfgGraph.build(fn);
        DominatorTree dom = DominatorTree.compute(cfg);

        // Verify localTypes consistency & EntityLocal dominance across reachable blocks
        Map<Integer, Set<Integer>> entityDefBlocks = new HashMap<>();
        for (int b : cfg.rpoOrder()) {
            for (LoweredInst inst : blocks.get(b).instructions()) {
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l
                        && l.type() == ValueType.ENTITY) {
                    entityDefBlocks.computeIfAbsent(l.id(), k -> new HashSet<>()).add(b);
                } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0
                        && ii.desc().returnType() == ValueType.ENTITY) {
                    entityDefBlocks.computeIfAbsent(ii.dstLocal(), k -> new HashSet<>()).add(b);
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    entityDefBlocks.computeIfAbsent(flb.elemLocal(), k -> new HashSet<>()).add(b);
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    entityDefBlocks.computeIfAbsent(fln.elemLocal(), k -> new HashSet<>()).add(b);
                }
            }
        }

        for (int b : cfg.rpoOrder()) {
            Set<Integer> definedEarlierInBlock = new HashSet<>();
            List<LoweredInst> insts = blocks.get(b).instructions();
            for (int j = 0; j < insts.size(); j++) {
                LoweredInst inst = insts.get(j);
                Set<Integer> usedEntityLocals = collectInstEntityLocalUses(inst);
                for (int elId : usedEntityLocals) {
                    ValueType lt = fn.localTypes().get(elId);
                    if (lt != ValueType.ENTITY) {
                        violations.add(new Violation(scope, "EntityLocal(" + elId + ") used in B" + b
                                + " has localTypes entry " + lt + " (expected ENTITY)"));
                    }
                    if (!definedEarlierInBlock.contains(elId)) {
                        // Must be strictly dominated by at least one defining block (e.g. ForkLoopBegin dominates body!)
                        Set<Integer> defBs = entityDefBlocks.getOrDefault(elId, Set.of());
                        boolean dominated = false;
                        for (int db : defBs) {
                            if (dom.strictlyDominates(db, b)) {
                                dominated = true;
                                break;
                            }
                        }
                        if (!dominated) {
                            violations.add(new Violation(scope, "EntityLocal(" + elId + ") used in B" + b
                                    + "[" + j + "] is not dominated by any ENTITY definition"));
                        }
                    }
                }
                // Record entity defs after checking uses in the same instruction
                if (inst instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Local l
                        && l.type() == ValueType.ENTITY) {
                    definedEarlierInBlock.add(l.id());
                } else if (inst instanceof LoweredInst.IntrinsicInst ii && ii.dstLocal() >= 0
                        && ii.desc().returnType() == ValueType.ENTITY) {
                    definedEarlierInBlock.add(ii.dstLocal());
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    definedEarlierInBlock.add(flb.elemLocal());
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    definedEarlierInBlock.add(fln.elemLocal());
                }
            }
        }

        if (checkSsaDominance) {
            LocalSsaForm ssa = LocalSsaForm.build(fn, cfg, dom);
            verifySsaFormInto(ssa, violations);
        }
    }

    private static void verifyLoweredInst(
            LoweredInst inst,
            int blockId,
            int blockCount,
            LoweredFunction fn,
            List<Violation> violations
    ) {
        String scope = fn.id() + "[CFG:B" + blockId + "]";
        switch (inst) {
            case LoweredInst.SlotLoad sl -> checkPromotedRef(sl.promotedIdx(), sl.slot(), fn, scope, "SlotLoad", violations);
            case LoweredInst.SlotFlush sf -> checkPromotedRef(sf.promotedIdx(), sf.slot(), fn, scope, "SlotFlush", violations);
            case LoweredInst.CtxSave cs -> {
                if (cs.saveSlot() < 0 || cs.saveSlot() >= fn.ctxSaveSlotCount()) {
                    violations.add(new Violation(scope, "CtxSave saveSlot=" + cs.saveSlot()
                            + " out of range [0," + fn.ctxSaveSlotCount() + ")"));
                }
            }
            case LoweredInst.CtxRestore cr -> {
                if (cr.saveSlot() < 0 || cr.saveSlot() >= fn.ctxSaveSlotCount()) {
                    violations.add(new Violation(scope, "CtxRestore saveSlot=" + cr.saveSlot()
                            + " out of range [0," + fn.ctxSaveSlotCount() + ")"));
                }
            }
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.QuotaCheck qc -> checkBlockTarget(qc.bailoutBlockId(), blockCount, scope, "QuotaCheck.bailout", violations);
            case LoweredInst.WriteStateInst ws -> {
                if (ws.targetPromotedIdx() >= 0) {
                    if (!(ws.target() instanceof StateLoc.Score sc)) {
                        violations.add(new Violation(scope, "WriteStateInst targetPromotedIdx=" + ws.targetPromotedIdx()
                                + " requires StateLoc.Score target, got " + ws.target()));
                    } else {
                        checkPromotedRef(ws.targetPromotedIdx(), sc.slot(), fn, scope, "WriteStateInst", violations);
                    }
                }
                if (ws.target() instanceof StateLoc.Local l) {
                    checkLoweredLocalType(l.id(), l.type(), fn, scope, violations);
                }
                checkLoweredExprLocals(ws.value(), fn, scope, violations);
            }
            case LoweredInst.IntrinsicInst ii -> {
                verifyOpDescContract(ii.desc(), ii.args(), ii.dstLocal(), false, scope, ii.sourceLine(), violations);
                if (ii.dstLocal() >= 0 && ii.desc().returnType() != ValueType.VOID) {
                    checkLoweredLocalType(ii.dstLocal(), ii.desc().returnType(), fn, scope, violations);
                }
                for (Expr a : ii.args()) checkLoweredExprLocals(a, fn, scope, violations);
                if (ii.explicitReturnCheck()) {
                    List<LoweredInst> blkInsts = fn.blocks().get(blockId).instructions();
                    if (blkInsts.isEmpty() || !(blkInsts.get(blkInsts.size() - 1) instanceof LoweredInst.BranchIfCalleeReturned)) {
                        violations.add(new Violation(scope, "IntrinsicInst(" + ii.desc().name()
                                + ") with explicitReturnCheck=true must terminate block with BranchIfCalleeReturned"));
                    }
                }
            }
            case LoweredInst.StoreCommit sc -> {
                if (sc.promotedIdx() >= 0) {
                    if (!(sc.sink() instanceof StateLoc.Score ss)) {
                        violations.add(new Violation(scope, "StoreCommit promotedIdx=" + sc.promotedIdx()
                                + " requires StateLoc.Score sink, got " + sc.sink()));
                    } else {
                        checkPromotedRef(sc.promotedIdx(), ss.slot(), fn, scope, "StoreCommit", violations);
                    }
                }
                if (sc.boundCtxSaveSlot() >= fn.ctxSaveSlotCount()) {
                    violations.add(new Violation(scope, "StoreCommit boundCtxSaveSlot=" + sc.boundCtxSaveSlot()
                            + " >= ctxSaveSlotCount=" + fn.ctxSaveSlotCount()));
                }
            }
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult rlr -> {
                if (rlr.dstSuccessLocal() < 0 && rlr.dstResultLocal() < 0) {
                    violations.add(new Violation(scope, "ReadLastResult must bind at least one destination local"));
                }
                if (rlr.dstSuccessLocal() >= 0) {
                    checkLoweredLocalType(rlr.dstSuccessLocal(), ValueType.BOOL, fn, scope, violations);
                }
                if (rlr.dstResultLocal() >= 0) {
                    checkLoweredLocalType(rlr.dstResultLocal(), ValueType.INT, fn, scope, violations);
                }
            }
            case LoweredInst.WriteLastResult wlr -> {
                checkLoweredExprLocals(wlr.success(), fn, scope, violations);
                checkLoweredExprLocals(wlr.result(), fn, scope, violations);
            }
            case LoweredInst.CondBranch cb -> {
                checkBlockTarget(cb.trueBlockId(), blockCount, scope, "CondBranch.true", violations);
                checkBlockTarget(cb.falseBlockId(), blockCount, scope, "CondBranch.false", violations);
                checkLoweredExprLocals(cb.cond(), fn, scope, violations);
            }
            case LoweredInst.SwitchInst sw -> {
                if (sw.keys().length != sw.targetBlockIds().length) {
                    violations.add(new Violation(scope, "SwitchInst keys.length=" + sw.keys().length
                            + " != targetBlockIds.length=" + sw.targetBlockIds().length));
                }
                for (int i = 1; i < sw.keys().length; i++) {
                    if (sw.keys()[i] <= sw.keys()[i - 1]) {
                        violations.add(new Violation(scope, "SwitchInst keys must be strictly ascending: "
                                + sw.keys()[i - 1] + " then " + sw.keys()[i]));
                    }
                }
                for (int t : sw.targetBlockIds()) checkBlockTarget(t, blockCount, scope, "SwitchInst.target", violations);
                checkBlockTarget(sw.defaultBlockId(), blockCount, scope, "SwitchInst.default", violations);
                checkLoweredExprLocals(sw.scrutinee(), fn, scope, violations);
            }
            case LoweredInst.Jump j -> checkBlockTarget(j.targetBlockId(), blockCount, scope, "Jump", violations);
            case LoweredInst.ForkLoopBegin flb -> {
                if (flb.loopId() < 0 || flb.loopId() >= fn.forkLoopCount()) {
                    violations.add(new Violation(scope, "ForkLoopBegin loopId=" + flb.loopId()
                            + " out of range [0," + fn.forkLoopCount() + ")"));
                }
                checkLoweredLocalType(flb.elemLocal(), ValueType.ENTITY, fn, scope, violations);
                checkBlockTarget(flb.bodyBlockId(), blockCount, scope, "ForkLoopBegin.body", violations);
                checkBlockTarget(flb.emptyBlockId(), blockCount, scope, "ForkLoopBegin.empty", violations);
                checkBlockTarget(flb.exitBlockId(), blockCount, scope, "ForkLoopBegin.exit", violations);
            }
            case LoweredInst.ForkLoopNext fln -> {
                if (fln.loopId() < 0 || fln.loopId() >= fn.forkLoopCount()) {
                    violations.add(new Violation(scope, "ForkLoopNext loopId=" + fln.loopId()
                            + " out of range [0," + fn.forkLoopCount() + ")"));
                }
                checkLoweredLocalType(fln.elemLocal(), ValueType.ENTITY, fn, scope, violations);
                checkBlockTarget(fln.bodyBlockId(), blockCount, scope, "ForkLoopNext.body", violations);
                checkBlockTarget(fln.exitBlockId(), blockCount, scope, "ForkLoopNext.exit", violations);
            }
            case LoweredInst.LoopMarkIter lm -> {
                if (lm.loopId() < 0 || lm.loopId() >= fn.loopCount()) {
                    violations.add(new Violation(scope, "LoopMarkIter loopId=" + lm.loopId()
                            + " out of range [0," + fn.loopCount() + ")"));
                }
            }
            case LoweredInst.CallInst ci -> {
                checkBlockTarget(ci.bailoutBlockId(), blockCount, scope, "CallInst.bailout", violations);
                for (Expr a : ci.args()) checkLoweredExprLocals(a, fn, scope, violations);
                if (ci.macroDesc() != null && !ci.macroDesc().boundArgExprs().equals(ci.args())) {
                    violations.add(new Violation(scope, "CallInst macroDesc.boundArgExprs "
                            + ci.macroDesc().boundArgExprs() + " does not match CallInst.args " + ci.args()));
                }
            }
            case LoweredInst.BranchIfCalleeReturned br -> {
                checkBlockTarget(br.returnedBlockId(), blockCount, scope, "BranchIfCalleeReturned.returned", violations);
                checkBlockTarget(br.noReturnBlockId(), blockCount, scope, "BranchIfCalleeReturned.noReturn", violations);
            }
            case LoweredInst.ReturnInst ri -> {
                checkBlockTarget(ri.exitBlockId(), blockCount, scope, "ReturnInst.exit", violations);
                if (ri.nonPropLoopId() >= 0) {
                    if (ri.nonPropLoopId() >= fn.loopCount()) {
                        violations.add(new Violation(scope, "ReturnInst nonPropLoopId=" + ri.nonPropLoopId()
                                + " >= loopCount=" + fn.loopCount()));
                    }
                    checkBlockTarget(ri.nonPropLoopExitBlockId(), blockCount, scope, "ReturnInst.nonPropLoopExit", violations);
                }
                checkLoweredExprLocals(ri.value(), fn, scope, violations);
            }
            case LoweredInst.ExitInst ignored -> {}
        }
    }

    private static void checkPromotedRef(
            int idx,
            ScoreSlot slot,
            LoweredFunction fn,
            String scope,
            String kind,
            List<Violation> violations
    ) {
        if (idx < 0 || idx >= fn.promotedSlots().size()) {
            violations.add(new Violation(scope, kind + " promotedIdx=" + idx
                    + " out of range [0," + fn.promotedSlots().size() + ")"));
            return;
        }
        ScoreSlot expected = fn.promotedSlots().get(idx).slot();
        if (!expected.equals(slot)) {
            violations.add(new Violation(scope, kind + " promotedIdx=" + idx
                    + " refers to " + slot + " but promotedSlots[" + idx + "] is " + expected));
        }
    }

    private static void checkBlockTarget(int target, int blockCount, String scope, String label, List<Violation> violations) {
        if (target < 0 || target >= blockCount) {
            violations.add(new Violation(scope, label + " has out-of-bounds block target B" + target
                    + " (blockCount=" + blockCount + ")"));
        }
    }

    private static void checkLoweredLocalType(int localId, ValueType expected, LoweredFunction fn, String scope, List<Violation> violations) {
        ValueType recorded = fn.localTypes().get(localId);
        if (recorded == null) {
            violations.add(new Violation(scope, "Local(" + localId + ") not registered in LoweredFunction.localTypes"));
        } else if (recorded != expected) {
            violations.add(new Violation(scope, "Local(" + localId + ") type mismatch: localTypes has "
                    + recorded + ", instruction uses " + expected));
        }
    }

    private static void checkLoweredExprLocals(Expr expr, LoweredFunction fn, String scope, List<Violation> violations) {
        if (expr == null) return;
        IrTraversal.forEachExpr(expr, e -> {
            if (e instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l) {
                checkLoweredLocalType(l.id(), l.type(), fn, scope, violations);
            } else if (e instanceof Expr.HasState hs && hs.loc() instanceof StateLoc.Local l) {
                checkLoweredLocalType(l.id(), l.type(), fn, scope, violations);
            } else if (e instanceof Expr.Query q) {
                verifyOpDescContract(q.desc(), q.args(), -1, true, scope, 0, violations);
            }
        });
    }

    private static Set<Integer> collectInstEntityLocalUses(LoweredInst inst) {
        Set<Integer> out = new HashSet<>();
        switch (inst) {
            case LoweredInst.WriteStateInst ws -> {
                IrTraversal.forEachEntityRef(ws.target(), ref -> {
                    if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                });
                IrTraversal.forEachEntityRef(ws.value(), ref -> {
                    if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                });
            }
            case LoweredInst.IntrinsicInst ii -> {
                for (Expr a : ii.args()) {
                    IrTraversal.forEachEntityRef(a, ref -> {
                        if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                    });
                }
            }
            case LoweredInst.StoreCommit sc -> IrTraversal.forEachEntityRef(sc.sink(), ref -> {
                if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
            });
            case LoweredInst.CondBranch cb -> IrTraversal.forEachEntityRef(cb.cond(), ref -> {
                if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
            });
            case LoweredInst.SwitchInst sw -> IrTraversal.forEachEntityRef(sw.scrutinee(), ref -> {
                if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
            });
            case LoweredInst.CallInst ci -> {
                IrTraversal.forEachEntityRef(ci.target(), ref -> {
                    if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                });
                for (Expr a : ci.args()) {
                    IrTraversal.forEachEntityRef(a, ref -> {
                        if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                    });
                }
            }
            case LoweredInst.ReturnInst ri -> IrTraversal.forEachEntityRef(ri.value(), ref -> {
                if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
            });
            case LoweredInst.SlotLoad ignored -> {}
            case LoweredInst.SlotFlush ignored -> {}
            case LoweredInst.CtxSave ignored -> {}
            case LoweredInst.CtxRestore ignored -> {}
            case LoweredInst.CtxMaterialize ignored -> {}
            case LoweredInst.QuotaCheck ignored -> {}
            case LoweredInst.SetLastResult ignored -> {}
            case LoweredInst.ReadLastResult ignored -> {}
            case LoweredInst.WriteLastResult wlr -> {
                IrTraversal.forEachEntityRef(wlr.success(), ref -> {
                    if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                });
                IrTraversal.forEachEntityRef(wlr.result(), ref -> {
                    if (ref instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
                });
            }
            case LoweredInst.Jump ignored -> {}
            case LoweredInst.ForkLoopBegin ignored -> {}
            case LoweredInst.ForkLoopNext ignored -> {}
            case LoweredInst.LoopMarkIter ignored -> {}
            case LoweredInst.BranchIfCalleeReturned ignored -> {}
            case LoweredInst.ExitInst ignored -> {}
        }
        return out;
    }

    // ---- SSA Dominance & Phi Consistency Verification ----

    private static void verifySsaFormInto(LocalSsaForm ssa, List<Violation> violations) {
        String scope = ssa.function().id() + "[SSA]";
        CfgGraph cfg = ssa.cfg();
        DominatorTree dom = ssa.dominatorTree();

        // 1. Every Phi node in reachable block B must have exact 1-to-1 incoming entries for reachable normal predecessors
        for (int b : cfg.rpoOrder()) {
            Set<Integer> expectedPreds = new HashSet<>();
            for (int p : cfg.normalPredecessors(b)) {
                if (cfg.isReachable(p)) expectedPreds.add(p);
            }
            for (LocalSsaForm.PhiNode phi : ssa.phisInBlock(b)) {
                if (phi.result() == null) {
                    violations.add(new Violation(scope, "Phi in B" + b + " for " + phi.var() + " has null result"));
                    continue;
                }
                if (!phi.incoming().keySet().equals(expectedPreds)) {
                    violations.add(new Violation(scope, "Phi in B" + b + " for " + phi.var()
                            + " has incoming preds " + phi.incoming().keySet() + ", expected " + expectedPreds));
                }
                for (var entry : phi.incoming().entrySet()) {
                    int pred = entry.getKey();
                    LocalSsaForm.SsaValue inVal = entry.getValue();
                    verifySsaDefDominatesBlock(inVal, pred, ssa, dom, scope, "Phi incoming from B" + pred + " into B" + b, violations);
                }
            }
        }

        // 2. Every instruction use must be dominated by its defining block/instruction
        for (int b : cfg.rpoOrder()) {
            int instCount = ssa.function().blocks().get(b).instructions().size();
            for (int j = 0; j < instCount; j++) {
                Map<LocalSsaForm.SsaVar, LocalSsaForm.SsaValue> reads = ssa.reachingReadsAt(b, j);
                for (LocalSsaForm.SsaValue val : reads.values()) {
                    LocalSsaForm.DefSite def = ssa.defSiteOf(val);
                    if (def == null) {
                        violations.add(new Violation(scope, "SSA value " + val + " used at B" + b + "[" + j + "] has no DefSite"));
                        continue;
                    }
                    switch (def) {
                        case LocalSsaForm.DefSite.Entry ignored -> {}
                        case LocalSsaForm.DefSite.Phi p -> {
                            if (!dom.dominates(p.phi().blockId(), b)) {
                                violations.add(new Violation(scope, "Phi def " + val + " in B" + p.phi().blockId()
                                        + " does not dominate use in B" + b + "[" + j + "]"));
                            }
                        }
                        case LocalSsaForm.DefSite.Inst di -> {
                            if (di.blockId() == b) {
                                if (di.instIdx() >= j) {
                                    violations.add(new Violation(scope, "Same-block def " + val + " at B" + b + "[" + di.instIdx()
                                            + "] does not precede use at B" + b + "[" + j + "]"));
                                }
                            } else if (!dom.dominates(di.blockId(), b)) {
                                violations.add(new Violation(scope, "Inst def " + val + " in B" + di.blockId()
                                        + " does not dominate use in B" + b + "[" + j + "]"));
                            }
                        }
                    }
                }
            }
        }
    }

    private static void verifySsaDefDominatesBlock(
            LocalSsaForm.SsaValue val,
            int targetBlock,
            LocalSsaForm ssa,
            DominatorTree dom,
            String scope,
            String context,
            List<Violation> violations
    ) {
        LocalSsaForm.DefSite def = ssa.defSiteOf(val);
        if (def == null) {
            violations.add(new Violation(scope, context + ": SSA value " + val + " has no DefSite"));
            return;
        }
        switch (def) {
            case LocalSsaForm.DefSite.Entry ignored -> {}
            case LocalSsaForm.DefSite.Phi p -> {
                if (!dom.dominates(p.phi().blockId(), targetBlock)) {
                    violations.add(new Violation(scope, context + ": Phi def " + val + " in B" + p.phi().blockId()
                            + " does not dominate B" + targetBlock));
                }
            }
            case LocalSsaForm.DefSite.Inst di -> {
                if (!dom.dominates(di.blockId(), targetBlock)) {
                    violations.add(new Violation(scope, context + ": Inst def " + val + " in B" + di.blockId()
                            + " does not dominate B" + targetBlock));
                }
            }
        }
    }
}
