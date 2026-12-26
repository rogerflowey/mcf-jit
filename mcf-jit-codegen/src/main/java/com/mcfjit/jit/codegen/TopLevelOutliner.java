package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.RegionFlowUtils;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.mcfjit.jit.codegen.McfBytecodeCompiler.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Lightweight Layer-1 Top-Level Outliner for oversized straight-line/unrolled functions
 * and giant multi-way {@link IrOp.Switch} statements.
 * <p>
 * Complements the general Layer-2 {@link CfgMethodOutliner} by handling the two most common
 * giant-function shapes in real Minecraft datapacks WITHOUT paying monolithic CFG/SSA
 * compilation cost or runtime {@code primSpill}/{@code refSpill}/{@code disp$} trampoline overhead:
 * <ol>
 *   <li><b>Linear top-level chunking</b> ({@code ops.size() > LINEAR_SPLIT_OP_THRESHOLD} or
 *       oversized multi-op functions): finds exact split-safe op boundaries where no IR
 *       {@link StateLoc.Local} is live and outgoing 5D {@link StateLoc.Ctx} matches function
 *       entry, lowers/optimizes each ~80–120 op chunk independently in {@code O(N)} total time
 *       with its own 64-slot scoreboard register promotion budget, and emits direct sequential
 *       {@code INVOKESTATIC} calls checking {@code hasReturned} / {@code remainingQuota}.</li>
 *   <li><b>Direct range-partitioned {@link IrOp.Switch} outlining</b>: splits giant top-level
 *       switches (e.g. 256-way score switches) into balanced binary-range-dispatched bucket
 *       methods with zero spill arrays and zero trampoline loop.</li>
 * </ol>
 * Any shape that cannot be cleanly split within {@code splitBudgetBytes} (e.g. a single giant
 * {@code Loop}, {@code ForEachEntity}, {@code If}, or persistent cross-chunk {@code Ctx}/{@code Local}
 * state) returns {@code null} and falls back transparently to {@link CfgMethodOutliner}.
 */
final class TopLevelOutliner {

    /**
     * Functions with more top-level {@link IrOp}s than this threshold bypass monolithic
     * lowering and attempt linear chunking first to guarantee {@code O(N)} compile time.
     */
    static final int LINEAR_SPLIT_OP_THRESHOLD = 160;

    private static final int MAX_DISPATCHER_FANOUT = 80;

    private record SwitchWrapper(Expr guard, boolean guardCountsQuota, IrOp.Switch sw, int guardLine) {}

    private record PreparedChunk(
            int unitStart,
            int unitEnd,
            LoweredFunction lowered,
            Map<Integer, int[]> nonPropMap,
            SwitchWrapper switchWrapper,
            List<PreparedSwitchBucket> switchBuckets,
            LoweredFunction switchDefaultLowered,
            Map<Integer, int[]> switchDefaultNonProp,
            int scrutLocalId,
            int matchedLocalId
    ) {}

    private record PreparedSwitchBucket(
            LoweredFunction lowered,
            Map<Integer, int[]> nonPropMap,
            int minKey,
            int maxKey
    ) {}

    private TopLevelOutliner() {}

    /**
     * Attempts to compile {@code fn} via top-level linear chunking or direct switch outlining.
     * Returns {@code null} if {@code fn} cannot be outlined within {@code splitBudgetBytes}
     * (caller must then fall back to {@link CfgMethodOutliner}).
     */
    static CompiledArtifact tryCompile(
            McfBytecodeCompiler compiler,
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction existingFullLowered
    ) {
        List<IrOp> allOps = truncateAtTopLevelTerminator(fn.body().ops());
        if (allOps.isEmpty()) {
            return null;
        }

        List<int[]> units = findCleanUnitRanges(allOps);
        if (units.isEmpty()) {
            return null;
        }

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        RuntimeAbiSpec abi = compiler.abi();
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());
        int splitBudget = compiler.splitBudgetBytes();

        // Single-unit function: only worth outlining here if it is a direct oversized Switch!
        if (units.size() == 1) {
            if (allOps.size() != 1) {
                return null;
            }
            SwitchWrapper swWrap = extractSwitchWrapper(allOps.get(0));
            if (swWrap == null) {
                return null;
            }
            return compileStandaloneSplitSwitch(
                    compiler, fn, swWrap, pack, lowerer, effects, liveness, snapshots,
                    resolver, existingFullLowered, className, entryName, methodDesc, isMacro, splitBudget);
        }

        // Multi-unit linear chunking: propagate top-level dummy score constants across chunk
        // boundaries (e.g. `#div = 1111` set once at top and read across 60 chunks -> C2 magic IMUL)
        // without deleting any WriteState (100% sound under strictQuota and early returns).
        allOps = propagateLinearScoreConstants(allOps, pack, effects);

        // Predict indexed const pool for large functions to avoid a 2nd full ClassWriter pass
        boolean useIndexed = allOps.size() > 400;
        int targetOpsPerChunk = Math.max(24, Math.min(200, splitBudget / 28));

        List<int[]> initialSpans = buildInitialUnitSpans(allOps, units, targetOpsPerChunk);
        if (initialSpans.size() < 2) {
            int mid = units.size() >>> 1;
            initialSpans = new ArrayList<>(2);
            initialSpans.add(new int[]{0, mid});
            initialSpans.add(new int[]{mid, units.size()});
        }

        for (int poolPass = 0; poolPass < 2; poolPass++) {
            List<PreparedChunk> chunks = prepareLinearChunks(
                    compiler, fn, allOps, units, initialSpans, pack, lowerer, effects, liveness, snapshots,
                    resolver, methodDesc, isMacro, splitBudget, useIndexed);
            if (chunks == null) {
                return null;
            }

            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, useIndexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    entryInterfaces(isMacro));
            cw.visitSource(fn.sourceFile(), null);

            List<String> chunkMethodNames = new ArrayList<>(chunks.size());
            try {
                for (int i = 0; i < chunks.size(); i++) {
                    PreparedChunk ch = chunks.get(i);
                    String cname = "chunk$" + i;
                    if (ch.switchWrapper() != null) {
                        emitPreparedSwitchIntoClass(
                                compiler, cw, ACC_PRIVATE | ACC_STATIC, className, cname, cname + "$sw$",
                                methodDesc, isMacro, fn, ch, lowerer.isStrictQuota(), resolver, sharedPool, classState);
                    } else {
                        compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, cname, methodDesc, isMacro,
                                ch.lowered(), sharedPool, resolver, -1, -1, false, ch.nonPropMap(), classState);
                    }
                    chunkMethodNames.add(cname);
                }

                emitChunkDispatcherHierarchy(
                        cw, abi, className, entryName, methodDesc, isMacro, chunkMethodNames);
                emitEntryBridges(cw, className, entryName, methodDesc, isMacro, abi);
                compiler.emitPendingClassHelpers(cw, classState);
                cw.visitEnd();
            } catch (MethodTooLargeException tooLarge) {
                return null;
            }

            byte[] bytes = cw.toByteArray();
            if (!useIndexed && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                useIndexed = true;
                initialSpans = new ArrayList<>(chunks.size());
                for (PreparedChunk ch : chunks) {
                    initialSpans.add(new int[]{ch.unitStart(), ch.unitEnd()});
                }
                continue;
            }

            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!allWithinBudget(sizes, splitBudget)) {
                if (poolPass == 0) {
                    // Tightly bisect any method that barely crossed splitBudget under final pool layout
                    List<int[]> refined = new ArrayList<>(chunks.size() + 4);
                    boolean splitAny = false;
                    for (int i = 0; i < chunks.size(); i++) {
                        PreparedChunk ch = chunks.get(i);
                        int sz = sizes.getOrDefault("chunk$" + i, 0);
                        if (sz > splitBudget && ch.unitEnd() - ch.unitStart() > 1) {
                            int mid = (ch.unitStart() + ch.unitEnd()) >>> 1;
                            refined.add(new int[]{ch.unitStart(), mid});
                            refined.add(new int[]{mid, ch.unitEnd()});
                            splitAny = true;
                        } else {
                            refined.add(new int[]{ch.unitStart(), ch.unitEnd()});
                        }
                    }
                    if (splitAny) {
                        initialSpans = refined;
                        continue;
                    }
                }
                return null;
            }

            return new CompiledArtifact(
                    fn.id(), className, entryName, isMacro, bytes, sharedPool.build(),
                    existingFullLowered, sizes.size(), sizes);
        }
        return null;
    }

    // =========================================================================
    // 1. Standalone Direct Switch Outlining
    // =========================================================================

    private static CompiledArtifact compileStandaloneSplitSwitch(
            McfBytecodeCompiler compiler,
            IrFunction fn,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction existingFullLowered,
            String className,
            String entryName,
            String methodDesc,
            boolean isMacro,
            int splitBudget
    ) {
        boolean useIndexed = swWrap.sw().cases().size() > 200;
        for (int pass = 0; pass < 2; pass++) {
            PreparedChunk prepared = prepareSwitchUnit(
                    compiler, fn, swWrap, 0, 1, pack, lowerer, effects, liveness, snapshots,
                    resolver, methodDesc, isMacro, splitBudget, useIndexed);
            if (prepared == null) {
                return null;
            }

            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, useIndexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    entryInterfaces(isMacro));
            cw.visitSource(fn.sourceFile(), null);

            try {
                emitPreparedSwitchIntoClass(
                        compiler, cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "sw$",
                        methodDesc, isMacro, fn, prepared, lowerer.isStrictQuota(), resolver, sharedPool, classState);
                emitEntryBridges(cw, className, entryName, methodDesc, isMacro, compiler.abi());
                compiler.emitPendingClassHelpers(cw, classState);
                cw.visitEnd();
            } catch (MethodTooLargeException tooLarge) {
                return null;
            }

            byte[] bytes = cw.toByteArray();
            if (!useIndexed && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                useIndexed = true;
                continue;
            }

            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!allWithinBudget(sizes, splitBudget)) {
                return null;
            }
            return new CompiledArtifact(
                    fn.id(), className, entryName, isMacro, bytes, sharedPool.build(),
                    existingFullLowered, sizes.size(), sizes);
        }
        return null;
    }

    // =========================================================================
    // 2. Linear Chunk Preparation & Per-Chunk Cheap Probing
    // =========================================================================

    private static final int MAX_PROMOTED_SLOTS_PER_CHUNK = 60;

    private static List<int[]> buildInitialUnitSpans(List<IrOp> allOps, List<int[]> units, int targetOpsPerChunk) {
        List<int[]> spans = new ArrayList<>();
        int spanStart = 0;
        int accOps = 0;
        Map<ScoreSlot, Integer> chunkScoreFreq = new HashMap<>(64);
        int promotableCount = 0;
        List<ScoreSlot> unitScoreRefs = new ArrayList<>(16);
        for (int u = 0; u < units.size(); u++) {
            int lo = units.get(u)[0];
            int hi = units.get(u)[1];
            int uOps = hi - lo;
            unitScoreRefs.clear();
            for (int i = lo; i < hi; i++) {
                IrTraversal.forEachStateLocInOp(allOps.get(i), loc -> {
                    if (loc instanceof StateLoc.Score sc && sc.slot().holder() instanceof ScoreHolder.Named) {
                        unitScoreRefs.add(sc.slot());
                    }
                });
            }
            if (u > spanStart && (accOps + uOps > targetOpsPerChunk
                    || promotableCount >= MAX_PROMOTED_SLOTS_PER_CHUNK)) {
                spans.add(new int[]{spanStart, u});
                spanStart = u;
                accOps = 0;
                chunkScoreFreq.clear();
                promotableCount = 0;
            }
            accOps += uOps;
            for (ScoreSlot ss : unitScoreRefs) {
                int next = chunkScoreFreq.getOrDefault(ss, 0) + 1;
                chunkScoreFreq.put(ss, next);
                if (next == 3) promotableCount++;
            }
        }
        if (spanStart < units.size()) {
            spans.add(new int[]{spanStart, units.size()});
        }
        return spans;
    }

    /**
     * Single linear O(N) forward pass propagating unconditionally assigned integer constants on
     * named dummy-objective {@link ScoreSlot}s across future chunk boundaries. Never removes or
     * reorders writes, so it is 100% sound under both {@code strictQuota} and early returns.
     */
    private static List<IrOp> propagateLinearScoreConstants(
            List<IrOp> ops, IrPack pack, EffectAnalyzer effects
    ) {
        if (pack == null || ops.size() < 2) return ops;
        Map<ScoreSlot, Integer> knownConst = new HashMap<>(32);
        List<IrOp> out = null;

        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            IrOp rewritten = knownConst.isEmpty() ? op : substituteScoreConstantsOp(op, knownConst);
            if (rewritten != op && out == null) {
                out = new ArrayList<>(ops.size());
                for (int j = 0; j < i; j++) out.add(ops.get(j));
            }
            if (out != null) out.add(rewritten);

            if (rewritten instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Score sc) {
                    ScoreSlot slot = sc.slot();
                    if (slot.holder() instanceof ScoreHolder.Named named
                            && !named.isWildcard()
                            && pack.isDummyObjective(slot.objective())) {
                        if (ws.value() instanceof Expr.Const con && con.value() instanceof Integer iv) {
                            knownConst.put(slot, iv);
                        } else {
                            knownConst.remove(slot);
                        }
                    } else if (!knownConst.isEmpty()) {
                        // Wildcard or entity score write may alias any holder in same objective
                        String obj = slot.objective();
                        knownConst.keySet().removeIf(k -> k.objective().equals(obj));
                    }
                }
            } else if (!knownConst.isEmpty()) {
                EffectSummary eff = effects != null ? effects.analyzeOp(rewritten) : EffectSummary.OPAQUE_BARRIER;
                if (eff.opaqueWorldBarrier() || eff.scores().dummyWriteAll()) {
                    knownConst.clear();
                } else if (eff.scores().writesAnyScore()) {
                    knownConst.keySet().removeIf(k -> eff.scores().aliasesDummyWrite(ScoreEffect.DummyKey.fromSlot(k)));
                }
            }
        }
        return out != null ? out : ops;
    }

    private static IrOp substituteScoreConstantsOp(IrOp op, Map<ScoreSlot, Integer> knownConst) {
        if (op instanceof IrOp.WriteState ws) {
            Expr newVal = substituteScoreConstantsExpr(ws.value(), knownConst);
            ScoreSlot newEnsure = ws.ensurePresentSrc();
            if (newEnsure != null && knownConst.containsKey(newEnsure)) {
                newEnsure = null; // Already unconditionally defined in this function
            }
            if (newVal == ws.value() && newEnsure == ws.ensurePresentSrc()) return ws;
            return new IrOp.WriteState(ws.target(), newVal, ws.countsQuota(), ws.sourceLine(), newEnsure);
        }
        if (op instanceof IrOp.If g) {
            Expr newCond = substituteScoreConstantsExpr(g.cond(), knownConst);
            if (newCond == g.cond()) return g;
            return new IrOp.If(newCond, g.thenBody(), g.elseBody(), g.countsQuota(), g.sourceLine());
        }
        if (op instanceof IrOp.Switch sw) {
            Expr newScrut = substituteScoreConstantsExpr(sw.scrutinee(), knownConst);
            if (newScrut == sw.scrutinee()) return sw;
            return new IrOp.Switch(newScrut, sw.cases(), sw.defaultBody(), sw.sourceLine());
        }
        return op;
    }

    private static Expr substituteScoreConstantsExpr(Expr expr, Map<ScoreSlot, Integer> knownConst) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Score sc) {
                    Integer v = knownConst.get(sc.slot());
                    if (v != null) yield Expr.Const.ofInt(v);
                }
                yield ld;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc && knownConst.containsKey(sc.slot())) {
                    yield Expr.TRUE;
                }
                yield hs;
            }
            case Expr.Unary u -> {
                Expr no = substituteScoreConstantsExpr(u.operand(), knownConst);
                yield no == u.operand() ? u : new Expr.Unary(u.op(), no, u.factor(), u.type());
            }
            case Expr.Binary b -> {
                Expr nl = substituteScoreConstantsExpr(b.lhs(), knownConst);
                Expr nr = substituteScoreConstantsExpr(b.rhs(), knownConst);
                yield (nl == b.lhs() && nr == b.rhs()) ? b : new Expr.Binary(b.op(), nl, nr, b.type());
            }
            case Expr.InRange ir -> {
                Expr nv = substituteScoreConstantsExpr(ir.value(), knownConst);
                yield nv == ir.value() ? ir : new Expr.InRange(nv, ir.range());
            }
            default -> expr;
        };
    }

    private static List<PreparedChunk> prepareLinearChunks(
            McfBytecodeCompiler compiler,
            IrFunction fn,
            List<IrOp> allOps,
            List<int[]> units,
            List<int[]> initialSpans,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            String methodDesc,
            boolean isMacro,
            int splitBudget,
            boolean useIndexed
    ) {
        List<int[]> queue = new ArrayList<>(initialSpans);
        List<PreparedChunk> out = new ArrayList<>(queue.size());
        int probeBudget = Math.max(300, splitBudget - 64);

        for (int i = 0; i < queue.size(); i++) {
            int uStart = queue.get(i)[0];
            int uEnd = queue.get(i)[1];
            int opStart = units.get(uStart)[0];
            int opEnd = units.get(uEnd - 1)[1];
            List<IrOp> slice = allOps.subList(opStart, opEnd);
            Region chunkRegion = new Region(slice);
            IrFunction chunkFn = fn.withBody(chunkRegion);
            LoweredFunction lf = lowerer.lower(chunkFn, pack, effects, liveness, snapshots);
            Map<Integer, int[]> nonProp = computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(chunkRegion));

            int sz = probeSingleMethodSize(compiler, methodDesc, isMacro, lf, resolver, -1, -1, nonProp, useIndexed);
            if (sz >= 0 && sz <= probeBudget) {
                out.add(new PreparedChunk(uStart, uEnd, lf, nonProp, null, null, null, null, -1, -1));
                continue;
            }

            if (uEnd - uStart > 1) {
                int pieces = sz > 0
                        ? Math.max(2, (int) Math.ceil((double) sz / Math.max(256.0, splitBudget * 0.65)))
                        : 2;
                int count = uEnd - uStart;
                pieces = Math.min(pieces, count);
                int baseStep = count / pieces;
                int rem = count % pieces;
                queue.remove(i);
                int cursor = uStart;
                int ins = i;
                for (int p = 0; p < pieces; p++) {
                    int len = baseStep + (p < rem ? 1 : 0);
                    queue.add(ins++, new int[]{cursor, cursor + len});
                    cursor += len;
                }
                i--;
                continue;
            }

            // Indivisible single unit exceeded splitBudget -> try direct Switch outlining if applicable
            if (slice.size() == 1) {
                SwitchWrapper swWrap = extractSwitchWrapper(slice.get(0));
                if (swWrap != null) {
                    PreparedChunk swChunk = prepareSwitchUnit(
                            compiler, fn, swWrap, uStart, uEnd, pack, lowerer, effects, liveness, snapshots,
                            resolver, methodDesc, isMacro, splitBudget, useIndexed);
                    if (swChunk != null) {
                        out.add(swChunk);
                        continue;
                    }
                }
            }
            return null;
        }
        return out;
    }

    // =========================================================================
    // 3. Direct Switch Bucket Preparation & Emission
    // =========================================================================

    static SwitchWrapper extractSwitchWrapper(IrOp root) {
        if (root instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
            return new SwitchWrapper(null, false, sw, sw.sourceLine());
        }
        if (root instanceof IrOp.If g && g.elseBody().isEmpty() && g.thenBody().ops().size() == 1) {
            IrOp inner = g.thenBody().ops().get(0);
            if (inner instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                return new SwitchWrapper(g.cond(), g.countsQuota(), sw, g.sourceLine());
            }
            if (inner instanceof IrOp.If g2 && g2.elseBody().isEmpty() && g2.thenBody().ops().size() == 1
                    && !g2.countsQuota()
                    && g2.thenBody().ops().get(0) instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                return new SwitchWrapper(Expr.and(g.cond(), g2.cond()), g.countsQuota(), sw, g.sourceLine());
            }
        }
        return null;
    }

    private static PreparedChunk prepareSwitchUnit(
            McfBytecodeCompiler compiler,
            IrFunction fn,
            SwitchWrapper swWrap,
            int uStart,
            int uEnd,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            String methodDesc,
            boolean isMacro,
            int splitBudget,
            boolean useIndexed
    ) {
        IrOp.Switch sw = swWrap.sw();
        List<IrOp.SwitchCase> sorted = new ArrayList<>(sw.cases());
        sorted.sort(Comparator.comparingInt(IrOp.SwitchCase::key));
        for (int i = 1; i < sorted.size(); i++) {
            if (sorted.get(i).key() == sorted.get(i - 1).key()) {
                return null; // Duplicate keys -> let CfgMethodOutliner handle conservatively
            }
        }

        int maxLocal = findMaxLocalIdOp(sw);
        if (swWrap.guard() != null) {
            maxLocal = Math.max(maxLocal, findMaxLocalIdExpr(swWrap.guard()));
        }
        int scrutLocalId = maxLocal + 1;
        int matchedLocalId = maxLocal + 2;

        String bucketDesc = methodDesc.replace(")V", "I)I");
        int probeBudget = Math.max(300, splitBudget - 64);
        int initBucketSize = Math.min(64, Math.max(8, splitBudget / 90));

        List<List<IrOp.SwitchCase>> queue = new ArrayList<>();
        for (int i = 0; i < sorted.size(); i += initBucketSize) {
            queue.add(sorted.subList(i, Math.min(sorted.size(), i + initBucketSize)));
        }

        List<PreparedSwitchBucket> buckets = new ArrayList<>(queue.size());
        StateLoc.Local scrutLoc = new StateLoc.Local(scrutLocalId, ValueType.INT);
        StateLoc.Local matchedLoc = new StateLoc.Local(matchedLocalId, ValueType.BOOL);
        IrOp setMatched = new IrOp.WriteState(matchedLoc, Expr.TRUE, false, sw.sourceLine());
        IrOp setUnmatched = new IrOp.WriteState(matchedLoc, Expr.FALSE, false, sw.sourceLine());

        for (int b = 0; b < queue.size(); b++) {
            List<IrOp.SwitchCase> slice = queue.get(b);
            IrOp.Switch subSw = new IrOp.Switch(
                    new Expr.Load(scrutLoc, ValueType.INT), slice, Region.of(setUnmatched), sw.sourceLine());
            Region bucketRegion = Region.of(setMatched, subSw);
            // Skip Layer-2 DSE so synthetic matchedLoc writes (read at ExitInst via returnIntIrLocal) are preserved.
            LoweredFunction rawBucket = lowerer.lowerWithoutLayer2Opt(
                    fn.withBody(bucketRegion), pack, effects, liveness, snapshots);
            LoweredFunction lf = stripEntrySwitchQuota(rawBucket);
            Map<Integer, int[]> nonProp = computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(bucketRegion));

            int sz = probeSingleMethodSize(
                    compiler, bucketDesc, isMacro, lf, resolver, scrutLocalId, matchedLocalId, nonProp, useIndexed);
            if (sz >= 0 && sz <= probeBudget) {
                buckets.add(new PreparedSwitchBucket(lf, nonProp, slice.get(0).key(), slice.get(slice.size() - 1).key()));
                continue;
            }
            if (slice.size() <= 1) {
                return null; // Oversized single case -> let CfgMethodOutliner outline it
            }
            int mid = slice.size() >>> 1;
            queue.set(b, slice.subList(0, mid));
            queue.add(b + 1, slice.subList(mid, slice.size()));
            b--;
        }

        LoweredFunction defaultLf = null;
        Map<Integer, int[]> defaultNonProp = null;
        if (!sw.defaultBody().isEmpty()) {
            defaultLf = lowerer.lower(fn.withBody(sw.defaultBody()), pack, effects, liveness, snapshots);
            defaultNonProp = computeNonPropLoopsFromLowered(defaultLf, collectNonPropLoopIds(sw.defaultBody()));
            int defSz = probeSingleMethodSize(
                    compiler, methodDesc, isMacro, defaultLf, resolver, -1, -1, defaultNonProp, useIndexed);
            if (defSz < 0 || defSz > probeBudget) {
                return null;
            }
        }

        return new PreparedChunk(
                uStart, uEnd, null, null, swWrap, buckets, defaultLf, defaultNonProp, scrutLocalId, matchedLocalId);
    }

    private static void emitPreparedSwitchIntoClass(
            McfBytecodeCompiler compiler,
            ClassWriter cw,
            int access,
            String className,
            String methodName,
            String helperPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            PreparedChunk ch,
            boolean strictQuota,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool,
            ClassEmitState classState
    ) {
        String bucketDesc = methodDesc.replace(")V", "I)I");
        List<PreparedSwitchBucket> buckets = ch.switchBuckets();
        List<String> bucketNames = new ArrayList<>(buckets.size());
        int[][] bucketRanges = new int[buckets.size()][2];
        for (int i = 0; i < buckets.size(); i++) {
            PreparedSwitchBucket b = buckets.get(i);
            String bName = helperPrefix + i;
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, bName, bucketDesc, isMacro,
                    b.lowered(), sharedPool, resolver, ch.scrutLocalId(), ch.matchedLocalId(), false,
                    b.nonPropMap(), classState);
            bucketNames.add(bName);
            bucketRanges[i][0] = b.minKey();
            bucketRanges[i][1] = b.maxKey();
        }

        String defaultMethodName = null;
        if (ch.switchDefaultLowered() != null) {
            defaultMethodName = helperPrefix + "default";
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, defaultMethodName, methodDesc, isMacro,
                    ch.switchDefaultLowered(), sharedPool, resolver, -1, -1, false,
                    ch.switchDefaultNonProp(), classState);
        }

        SwitchWrapper swWrap = ch.switchWrapper();
        IrOp.Switch sw = swWrap.sw();
        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        MethodEmitCtx.LocalLayout layout = new MethodEmitCtx.LocalLayout(isMacro, dummyLf, -1, 0);
        int paramNamesCid = sharedPool.add(fn.params().stream().map(MacroParamSchema::name).toList());
        Label exitLbl = new Label();
        Label defaultLbl = defaultMethodName != null ? new Label() : exitLbl;
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, compiler.abi(), dummyLf, layout, sharedPool, resolver,
                new Label[]{exitLbl}, isMacro, paramNamesCid, -1, false, Map.of(), classState);

        if (swWrap.guard() != null) {
            if (strictQuota && swWrap.guardCountsQuota()) {
                compiler.emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, swWrap.guardLine()));
            }
            Label passLbl = new Label();
            ExprBytecodeEmitter.emitBranchOnExpr(emitCtx, swWrap.guard(), passLbl, exitLbl);
            mv.visitLabel(passLbl);
        }

        if (strictQuota) {
            compiler.emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, sw.sourceLine()));
        }

        int valLocal = layout.scratchInt0;
        ExprBytecodeEmitter.emitExprAsInt(emitCtx, sw.scrutinee());
        mv.visitVarInsn(ISTORE, valLocal);

        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges,
                0, bucketNames.size() - 1, defaultLbl, exitLbl);

        if (defaultMethodName != null) {
            mv.visitLabel(defaultLbl);
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, defaultMethodName, methodDesc, false);
        }

        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitBinaryBucketDispatch(
            MethodVisitor mv, String className, String bucketDesc, boolean isMacro, int valLocal,
            List<String> names, int[][] ranges, int lo, int hi, Label defaultLbl, Label exitLbl
    ) {
        if (lo == hi) {
            int minKey = ranges[lo][0];
            int maxKey = ranges[lo][1];
            if (maxKey == minKey) {
                mv.visitVarInsn(ILOAD, valLocal);
                ExprBytecodeEmitter.pushInt(mv, minKey);
                mv.visitJumpInsn(IF_ICMPNE, defaultLbl);
            } else {
                mv.visitVarInsn(ILOAD, valLocal);
                ExprBytecodeEmitter.pushInt(mv, minKey);
                mv.visitJumpInsn(IF_ICMPLT, defaultLbl);
                mv.visitVarInsn(ILOAD, valLocal);
                ExprBytecodeEmitter.pushInt(mv, maxKey);
                mv.visitJumpInsn(IF_ICMPGT, defaultLbl);
            }
            pushMethodParams(mv, isMacro);
            mv.visitVarInsn(ILOAD, valLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, names.get(lo), bucketDesc, false);
            mv.visitJumpInsn(IFEQ, defaultLbl);
            mv.visitJumpInsn(GOTO, exitLbl);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int pivotMax = ranges[mid][1];
        Label rightLbl = new Label();
        mv.visitVarInsn(ILOAD, valLocal);
        ExprBytecodeEmitter.pushInt(mv, pivotMax);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, names, ranges, lo, mid, defaultLbl, exitLbl);
        mv.visitLabel(rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, names, ranges, mid + 1, hi, defaultLbl, exitLbl);
    }

    private static LoweredFunction stripEntrySwitchQuota(LoweredFunction lf) {
        List<BasicBlock> blocks = lf.blocks();
        if (blocks.isEmpty()) return lf;
        BasicBlock entry = blocks.get(0);
        List<LoweredInst> insts = entry.instructions();
        int swIdx = -1;
        for (int i = insts.size() - 1; i >= 0; i--) {
            if (insts.get(i) instanceof LoweredInst.SwitchInst) {
                swIdx = i;
                break;
            }
        }
        if (swIdx <= 0 || !(insts.get(swIdx - 1) instanceof LoweredInst.QuotaCheck)) {
            return lf;
        }
        List<LoweredInst> trimmed = new ArrayList<>(insts.size() - 1);
        for (int i = 0; i < insts.size(); i++) {
            if (i != swIdx - 1) trimmed.add(insts.get(i));
        }
        List<BasicBlock> newBlocks = new ArrayList<>(blocks);
        newBlocks.set(0, new BasicBlock(entry.id(), trimmed));
        return new LoweredFunction(
                lf.id(), lf.kind(), lf.params(), lf.sourceFile(), lf.promotedSlots(), lf.localTypes(),
                lf.ctxSaveSlotCount(), lf.forkLoopCount(), lf.loopCount(), lf.liveInCtxMask(),
                lf.exitBlockId(), newBlocks, lf.rawTemplateLines(), lf.containsOpaqueBarrier());
    }

    // =========================================================================
    // 4. Direct Sequential Chunk Dispatcher (Zero Spill / Zero Trampoline)
    // =========================================================================

    private static void emitChunkDispatcherHierarchy(
            ClassWriter cw,
            RuntimeAbiSpec abi,
            String className,
            String entryName,
            String methodDesc,
            boolean isMacro,
            List<String> targets
    ) {
        List<String> current = targets;
        int lvl = 0;
        while (current.size() > MAX_DISPATCHER_FANOUT) {
            List<String> next = new ArrayList<>((current.size() + MAX_DISPATCHER_FANOUT - 1) / MAX_DISPATCHER_FANOUT);
            for (int start = 0; start < current.size(); start += MAX_DISPATCHER_FANOUT) {
                int end = Math.min(current.size(), start + MAX_DISPATCHER_FANOUT);
                String gName = "chunk$g" + lvl + "$" + (start / MAX_DISPATCHER_FANOUT);
                emitDispatcherMethod(cw, ACC_PRIVATE | ACC_STATIC, abi, className, gName, methodDesc, isMacro,
                        current.subList(start, end));
                next.add(gName);
            }
            current = next;
            lvl++;
        }
        emitDispatcherMethod(cw, ACC_PUBLIC | ACC_STATIC, abi, className, entryName, methodDesc, isMacro, current);
    }

    private static void emitDispatcherMethod(
            ClassWriter cw,
            int access,
            RuntimeAbiSpec abi,
            String className,
            String methodName,
            String methodDesc,
            boolean isMacro,
            List<String> targets
    ) {
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        Label exitLbl = new Label();
        String st = abi.execStateInternalName();
        for (int i = 0; i < targets.size(); i++) {
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, targets.get(i), methodDesc, false);
            if (i + 1 < targets.size()) {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
                mv.visitJumpInsn(IFNE, exitLbl);
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
                mv.visitJumpInsn(IFLE, exitLbl);
            }
        }
        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // =========================================================================
    // 5. Cheap Size Probing (ClassWriter(0) — zero frame computation)
    // =========================================================================

    private static int probeSingleMethodSize(
            McfBytecodeCompiler compiler,
            String methodDesc,
            boolean isMacro,
            LoweredFunction lf,
            CallSiteResolver resolver,
            int extraIntParamIrLocal,
            int returnIntIrLocal,
            Map<Integer, int[]> nonPropMap,
            boolean useIndexedConstPool
    ) {
        try {
            ClassWriter probeCw = new ClassWriter(0);
            probeCw.visit(V21, ACC_PUBLIC | ACC_FINAL, "com/mcfjit/jit/generated/$Probe", null, "java/lang/Object", null);
            ClassEmitState st = new ClassEmitState("com/mcfjit/jit/generated/$Probe", useIndexedConstPool);
            compiler.emitLoweredMethod(probeCw, ACC_PRIVATE | ACC_STATIC, "$p", methodDesc, isMacro,
                    lf, ConstPool.builder(), resolver, extraIntParamIrLocal, returnIntIrLocal, false, nonPropMap, st);
            probeCw.visitEnd();
            return HiddenClassLoader.measureMethodBytecodeSizes(probeCw.toByteArray()).getOrDefault("$p", 0);
        } catch (MethodTooLargeException tooLarge) {
            return -1;
        }
    }

    private static boolean allWithinBudget(Map<String, Integer> sizes, int splitBudget) {
        for (int sz : sizes.values()) {
            if (sz > splitBudget) return false;
        }
        return true;
    }

    // =========================================================================
    // 6. Exact Split-Safe Top-Level Boundary Analysis (Zero Symbolic Replay)
    // =========================================================================

    private static List<IrOp> truncateAtTopLevelTerminator(List<IrOp> ops) {
        for (int i = 0; i < ops.size(); i++) {
            if (RegionFlowUtils.alwaysTerminates(ops.get(i))) {
                return ops.subList(0, i + 1);
            }
        }
        return ops;
    }

    /**
     * Partitions {@code ops} into minimal contiguous atomic ranges {@code [start, end)} such that
     * at every boundary {@code end} between ranges:
     * <ol>
     *   <li>No IR {@link StateLoc.Local} defined earlier is live in {@code ops[end..n-1]}.</li>
     *   <li>Every 5D {@link StateLoc.Ctx} slot equals its function-entry value (accounting for
     *       {@code wrapCtxWrites} save-to-local / modify / restore-from-local pairs).</li>
     * </ol>
     */
    static List<int[]> findCleanUnitRanges(List<IrOp> ops) {
        int n = ops.size();
        if (n <= 1) {
            return n == 0 ? List.of() : List.of(new int[]{0, 1});
        }

        // Backward liveness of IR locals at each boundary 0..n
        @SuppressWarnings("unchecked")
        Set<Integer>[] liveLocalsAt = new Set[n + 1];
        liveLocalsAt[n] = Set.of();
        Set<Integer> live = new HashSet<>();
        for (int i = n - 1; i >= 0; i--) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                live.remove(l.id());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                live.remove(intr.dstLocal());
            } else if (op instanceof IrOp.CaptureResult cr && cr.sink() instanceof StateLoc.Local l) {
                live.remove(l.id());
            }
            collectOpFreeUsedLocals(op, live);
            liveLocalsAt[i] = live.isEmpty() ? Set.of() : Set.copyOf(live);
        }

        // Forward scan tracking net outgoing Ctx mutations + entry-value save locals
        List<int[]> units = new ArrayList<>();
        int start = 0;
        int modifiedCtxMask = 0;
        Map<StateLoc.CtxSlot, Integer> savedEntryLocal = null;

        for (int i = 0; i < n; i++) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                if (savedEntryLocal != null) {
                    int lid = l.id();
                    savedEntryLocal.values().removeIf(v -> v == lid);
                }
                if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                    StateLoc.CtxSlot slot = canonicalCtxSlot(c.slot());
                    if ((modifiedCtxMask & ContextLivenessAnalysis.slotBit(slot)) == 0) {
                        if (savedEntryLocal == null) savedEntryLocal = new HashMap<>(4);
                        savedEntryLocal.putIfAbsent(slot, l.id());
                    }
                }
            } else if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                StateLoc.CtxSlot slot = canonicalCtxSlot(c.slot());
                int bit = ContextLivenessAnalysis.slotBit(slot);
                if (savedEntryLocal != null
                        && ws.value() instanceof Expr.Load ld
                        && ld.loc() instanceof StateLoc.Local l
                        && Integer.valueOf(l.id()).equals(savedEntryLocal.get(slot))) {
                    modifiedCtxMask &= ~bit;
                } else {
                    modifiedCtxMask |= bit;
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (intr.dstLocal() >= 0 && savedEntryLocal != null) {
                    int lid = intr.dstLocal();
                    savedEntryLocal.values().removeIf(v -> v == lid);
                }
            } else {
                if (savedEntryLocal != null && !savedEntryLocal.isEmpty()) {
                    Set<Integer> writtenLocals = new HashSet<>();
                    collectAllWrittenLocalsOp(op, writtenLocals);
                    if (!writtenLocals.isEmpty()) {
                        savedEntryLocal.values().removeIf(writtenLocals::contains);
                    }
                }
                modifiedCtxMask |= opMayModifyOutgoingCtxMask(op);
            }

            int boundary = i + 1;
            if (boundary < n && modifiedCtxMask == 0 && liveLocalsAt[boundary].isEmpty()) {
                units.add(new int[]{start, boundary});
                start = boundary;
                if (savedEntryLocal != null) {
                    savedEntryLocal.clear();
                }
            }
        }
        units.add(new int[]{start, n});
        return units;
    }

    private static StateLoc.CtxSlot canonicalCtxSlot(StateLoc.CtxSlot slot) {
        return slot == StateLoc.CtxSlot.FLAGS ? StateLoc.CtxSlot.ANCHOR : slot;
    }

    private static int opMayModifyOutgoingCtxMask(IrOp op) {
        if (op instanceof IrOp.WriteState ws) {
            return (ws.target() instanceof StateLoc.Ctx c)
                    ? ContextLivenessAnalysis.slotBit(canonicalCtxSlot(c.slot())) : 0;
        }
        if (op instanceof IrOp.If g) {
            return regionMayModifyOutgoingCtxMask(g.thenBody()) | regionMayModifyOutgoingCtxMask(g.elseBody());
        }
        if (op instanceof IrOp.Switch sw) {
            int mask = regionMayModifyOutgoingCtxMask(sw.defaultBody());
            for (IrOp.SwitchCase sc : sw.cases()) {
                mask |= regionMayModifyOutgoingCtxMask(sc.body());
            }
            return mask;
        }
        if (op instanceof IrOp.CaptureResult cr) {
            return regionMayModifyOutgoingCtxMask(cr.body());
        }
        if (op instanceof IrOp.Loop l) {
            return collectAllWrittenCtxMask(l.body());
        }
        // ForEachEntity saves & restores its own iteration context around the loop
        return 0;
    }

    private static int regionMayModifyOutgoingCtxMask(Region r) {
        if (r.isEmpty() || RegionFlowUtils.regionAlwaysTerminates(r)) return 0;
        int modifiedMask = 0;
        Map<StateLoc.CtxSlot, Integer> savedEntryLocal = null;
        for (IrOp op : r.ops()) {
            if (RegionFlowUtils.alwaysTerminates(op)) return 0;
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                if (savedEntryLocal != null) {
                    int lid = l.id();
                    savedEntryLocal.values().removeIf(v -> v == lid);
                }
                if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                    StateLoc.CtxSlot slot = canonicalCtxSlot(c.slot());
                    if ((modifiedMask & ContextLivenessAnalysis.slotBit(slot)) == 0) {
                        if (savedEntryLocal == null) savedEntryLocal = new HashMap<>(4);
                        savedEntryLocal.putIfAbsent(slot, l.id());
                    }
                }
                continue;
            }
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                StateLoc.CtxSlot slot = canonicalCtxSlot(c.slot());
                int bit = ContextLivenessAnalysis.slotBit(slot);
                if (savedEntryLocal != null
                        && ws.value() instanceof Expr.Load ld
                        && ld.loc() instanceof StateLoc.Local l
                        && Integer.valueOf(l.id()).equals(savedEntryLocal.get(slot))) {
                    modifiedMask &= ~bit;
                } else {
                    modifiedMask |= bit;
                }
                continue;
            }
            if (savedEntryLocal != null && !savedEntryLocal.isEmpty()) {
                Set<Integer> writtenLocals = new HashSet<>();
                collectAllWrittenLocalsOp(op, writtenLocals);
                if (!writtenLocals.isEmpty()) {
                    savedEntryLocal.values().removeIf(writtenLocals::contains);
                }
            }
            modifiedMask |= opMayModifyOutgoingCtxMask(op);
        }
        return modifiedMask;
    }

    private static int collectAllWrittenCtxMask(Region r) {
        int mask = 0;
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                mask |= ContextLivenessAnalysis.slotBit(canonicalCtxSlot(c.slot()));
            } else if (!(op instanceof IrOp.ForEachEntity)) {
                for (Region child : op.childRegions()) {
                    mask |= collectAllWrittenCtxMask(child);
                }
            }
        }
        return mask;
    }

    private static void collectAllWrittenLocalsOp(IrOp op, Set<Integer> out) {
        if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
            out.add(l.id());
        } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
            out.add(intr.dstLocal());
        } else if (op instanceof IrOp.ForEachEntity f) {
            out.add(f.elemLocal());
        } else if (op instanceof IrOp.CaptureResult cr && cr.sink() instanceof StateLoc.Local l) {
            out.add(l.id());
        }
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) {
                collectAllWrittenLocalsOp(c, out);
            }
        }
    }

    private static void collectOpFreeUsedLocals(IrOp op, Set<Integer> out) {
        switch (op) {
            case IrOp.If g -> {
                collectRegionFreeUsedLocals(g.thenBody(), out);
                collectRegionFreeUsedLocals(g.elseBody(), out);
                collectExprLocals(g.cond(), out);
            }
            case IrOp.Switch sw -> {
                collectRegionFreeUsedLocals(sw.defaultBody(), out);
                for (IrOp.SwitchCase sc : sw.cases()) collectRegionFreeUsedLocals(sc.body(), out);
                collectExprLocals(sw.scrutinee(), out);
            }
            case IrOp.Loop l -> collectRegionFreeUsedLocals(l.body(), out);
            case IrOp.ForEachEntity f -> {
                Set<Integer> inner = new HashSet<>();
                collectRegionFreeUsedLocals(f.body(), inner);
                inner.remove(f.elemLocal());
                out.addAll(inner);
            }
            case IrOp.CaptureResult cr -> {
                if (!(cr.sink() instanceof StateLoc.Local)) {
                    collectStateLocLocals(cr.sink(), out);
                }
                collectRegionFreeUsedLocals(cr.body(), out);
            }
            case IrOp.WriteState ws -> {
                if (!(ws.target() instanceof StateLoc.Local)) {
                    collectStateLocLocals(ws.target(), out);
                }
                collectExprLocals(ws.value(), out);
            }
            case IrOp.Call call -> {
                IrTraversal.forEachStateLocInOp(call, loc -> collectStateLocLocals(loc, out));
                IrTraversal.forEachEntityRef(call.target(), ref -> collectEntityRefLocal(ref, out));
                for (Expr a : call.args()) collectExprLocals(a, out);
            }
            case IrOp.Intrinsic intr -> {
                IrTraversal.forEachStateLocInOp(intr, loc -> collectStateLocLocals(loc, out));
                for (Expr a : intr.args()) collectExprLocals(a, out);
            }
            case IrOp.Return ret -> {
                if (ret.value() != null) collectExprLocals(ret.value(), out);
            }
            case IrOp.LoopControl ignored -> {}
        }
    }

    private static void collectRegionFreeUsedLocals(Region r, Set<Integer> out) {
        Set<Integer> local = new HashSet<>();
        List<IrOp> ops = r.ops();
        for (int i = ops.size() - 1; i >= 0; i--) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                local.remove(l.id());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                local.remove(intr.dstLocal());
            } else if (op instanceof IrOp.CaptureResult cr && cr.sink() instanceof StateLoc.Local l) {
                local.remove(l.id());
            }
            collectOpFreeUsedLocals(op, local);
        }
        out.addAll(local);
    }

    private static void collectExprLocals(Expr expr, Set<Integer> out) {
        if (expr == null) return;
        IrTraversal.forEachStateLocInExpr(expr, loc -> collectStateLocLocals(loc, out));
        IrTraversal.forEachEntityRef(expr, ref -> collectEntityRefLocal(ref, out));
    }

    private static void collectStateLocLocals(StateLoc loc, Set<Integer> out) {
        if (loc instanceof StateLoc.Local l) {
            out.add(l.id());
        } else {
            IrTraversal.forEachEntityRef(loc, ref -> collectEntityRefLocal(ref, out));
        }
    }

    private static void collectEntityRefLocal(EntityRef ref, Set<Integer> out) {
        if (ref instanceof EntityRef.EntityLocal el) {
            out.add(el.localIndex());
        }
    }

    private static int findMaxLocalIdOp(IrOp op) {
        int max = -1;
        Set<Integer> used = new HashSet<>();
        collectOpFreeUsedLocals(op, used);
        collectAllWrittenLocalsOp(op, used);
        for (int id : used) {
            if (id > max) max = id;
        }
        return max;
    }

    private static int findMaxLocalIdExpr(Expr expr) {
        Set<Integer> used = new HashSet<>();
        collectExprLocals(expr, used);
        int max = -1;
        for (int id : used) {
            if (id > max) max = id;
        }
        return max;
    }
}
