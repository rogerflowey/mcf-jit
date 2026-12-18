package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles Layer-2 {@link LoweredFunction}s (from Orthogonal IR v2) into Java 21 JVM bytecode via OW2 ASM.
 * <p>
 * Key Orthogonal IR v2 improvements:
 * <ul>
 *   <li><b>Table-driven {@link OpRegistry} emission</b>: ANY {@link OpDesc} compiles automatically via
 *       {@link #emitGenericOpDescCall} — ZERO changes needed here when adding new MC commands!</li>
 *   <li><b>Unified unboxed {@link Expr} emission</b>: compiles arithmetic, comparisons, {@link Expr.LocalDir},
 *       state loads, macro args, and declarative queries directly onto the JVM operand stack</li>
 *   <li><b>ZERO {@code remapConstPool} boilerplate</b>: constants are interned lazily into the class's shared {@link ConstPool.Builder}</li>
 *   <li><b>Live-local-safe method splitting</b>: splits oversized functions &amp; huge generic {@link IrOp.Switch}es
 *       cleanly below {@link #splitBudgetBytes} (&lt; 5,500 B &ll; C2 HugeMethodLimit=8,000 B)</li>
 *   <li><b>ZERO {@code net.minecraft.*} references</b> — 100% mediated by {@link RuntimeAbiSpec}</li>
 * </ul>
 */
public final class McfBytecodeCompiler {

    public static final int DEFAULT_SPLIT_BUDGET_BYTES = 5500;

    private static final AtomicInteger CLASS_SEQ = new AtomicInteger(1);

    private static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    private static final Handle CALLSITE_BSM = new Handle(
            H_INVOKESTATIC,
            Type.getInternalName(CallSiteBootstrap.class),
            "linkCallSite",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;I)Ljava/lang/invoke/CallSite;",
            false
    );

    // Fixed parameter JVM local slots
    private static final int L_STATE    = 0;
    private static final int L_LEVEL    = 1;
    private static final int L_EXECUTOR = 2;
    private static final int L_X        = 3; // double (3, 4)
    private static final int L_Y        = 5; // double (5, 6)
    private static final int L_Z        = 7; // double (7, 8)
    private static final int L_YAW      = 9; // float
    private static final int L_PITCH    = 10; // float
    private static final int L_FLAGS    = 11; // int
    private static final int L_DIM      = 12; // String
    private static final int L_MACRO    = 13; // Object[] (only present for STRUCTURED_MACRO)

    public record CompiledArtifact(
            ResourceId functionId,
            String classInternalName,
            String entryMethodName,
            boolean isMacro,
            byte[] bytecode,
            ConstPool constPool,
            LoweredFunction lowered,
            int methodCount,
            Map<String, Integer> methodBytecodeSizes
    ) {}

    private final RuntimeAbiSpec abi;
    private final int splitBudgetBytes;

    public McfBytecodeCompiler(RuntimeAbiSpec abi) {
        this(abi, DEFAULT_SPLIT_BUDGET_BYTES);
    }

    public McfBytecodeCompiler(RuntimeAbiSpec abi, int splitBudgetBytes) {
        this.abi = abi;
        this.splitBudgetBytes = Math.max(400, splitBudgetBytes);
    }

    public RuntimeAbiSpec abi() { return abi; }
    public int splitBudgetBytes() { return splitBudgetBytes; }

    public CompiledArtifact compileLowered(LoweredFunction lowered, CallSiteResolver resolver) {
        boolean isMacro = lowered.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(lowered.id());

        ConstPool.Builder pool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(lowered.sourceFile(), null);

        emitLoweredMethod(cw, entryName, methodDesc, isMacro, lowered, pool, resolver);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(lowered.id(), className, entryName, isMacro, bytes, pool.build(), lowered, sizes.size(), sizes);
    }

    public CompiledArtifact compileFunction(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            CallSiteResolver resolver
    ) {
        return compileFunction(fn, pack, lowerer, effects, liveness,
                SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects), resolver);
    }

    public CompiledArtifact compileFunction(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver
    ) {
        if (fn.body().ops().size() > 160) {
            return compileSplitFunction(fn, pack, lowerer, effects, liveness, snapshots, resolver, null,
                    fn.body().ops().size() * 44);
        }

        LoweredFunction full = lowerer.lower(fn, pack, effects, liveness, snapshots);

        if (fn.body().ops().size() >= 2) {
            try {
                CompiledArtifact single = compileLowered(full, resolver);
                int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
                if (entrySize <= splitBudgetBytes) {
                    return single;
                }
                return compileSplitFunction(fn, pack, lowerer, effects, liveness, snapshots, resolver, full, entrySize);
            } catch (MethodTooLargeException tooLarge) {
                return compileSplitFunction(fn, pack, lowerer, effects, liveness, snapshots, resolver, full,
                        Math.max(tooLarge.getCodeSize(), fn.body().ops().size() * 120));
            }
        }

        // Single-op function (e.g., giant Switch, guarded Switch, or giant ForEachEntity/If)
        try {
            CompiledArtifact single = compileLowered(full, resolver);
            int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
            if (entrySize <= splitBudgetBytes) {
                return single;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to switch/wrapper splitting
        }

        // Unwrap `Switch` or `If(guard, Switch)` or `If(outerGuard, If(HasState, Switch))`!
        if (fn.body().ops().size() == 1) {
            IrOp root = fn.body().ops().get(0);
            if (root instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                return compileSplitSwitch(fn, null, sw, pack, lowerer, effects, liveness, snapshots, resolver, full);
            }
            if (root instanceof IrOp.If g && g.elseBody().isEmpty() && g.thenBody().ops().size() == 1) {
                IrOp inner = g.thenBody().ops().get(0);
                if (inner instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                    return compileSplitSwitch(fn, g.cond(), sw, pack, lowerer, effects, liveness, snapshots, resolver, full);
                }
                if (inner instanceof IrOp.If g2 && g2.elseBody().isEmpty() && g2.thenBody().ops().size() == 1
                        && g2.thenBody().ops().get(0) instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                    Expr combinedGuard = Expr.and(g.cond(), g2.cond());
                    return compileSplitSwitch(fn, combinedGuard, sw, pack, lowerer, effects, liveness, snapshots, resolver, full);
                }
            }
        }
        return compileLowered(full, resolver);
    }

    // ---- Generic Oversized Switch Range-Partitioned Binary Dispatch ----

    private CompiledArtifact compileSplitSwitch(
            IrFunction fn,
            Expr optionalGuard,
            IrOp.Switch sw,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        List<List<IrOp.SwitchCase>> buckets = new ArrayList<>();
        int initSize = Math.max(1, Math.min(48, sw.cases().size() / 2));
        for (int i = 0; i < sw.cases().size(); i += initSize) {
            buckets.add(sw.cases().subList(i, Math.min(sw.cases().size(), i + initSize)));
        }

        List<LoweredFunction> loweredBuckets = new ArrayList<>();
        List<int[]> bucketRanges = new ArrayList<>();
        for (int b = 0; b < buckets.size(); b++) {
            List<IrOp.SwitchCase> slice = buckets.get(b);
            IrOp.Switch subSw = new IrOp.Switch(sw.scrutinee(), slice, Region.EMPTY, sw.sourceLine());
            LoweredFunction lf = lowerer.lower(fn.withBody(Region.of(subSw)), pack, effects, liveness, snapshots);
            if (slice.size() > 1) {
                boolean oversized;
                try {
                    CompiledArtifact probe = compileLowered(lf, resolver);
                    int sz = probe.methodBytecodeSizes().getOrDefault(probe.entryMethodName(), 0);
                    oversized = sz > splitBudgetBytes;
                } catch (MethodTooLargeException tooLarge) {
                    oversized = true;
                }
                if (oversized) {
                    int mid = slice.size() / 2;
                    buckets.set(b, slice.subList(0, mid));
                    buckets.add(b + 1, slice.subList(mid, slice.size()));
                    b--;
                    continue;
                }
            }
            loweredBuckets.add(lf);
            bucketRanges.add(new int[]{slice.get(0).key(), slice.get(slice.size() - 1).key()});
        }

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        ConstPool.Builder sharedPool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(fn.sourceFile(), null);

        List<String> bucketNames = new ArrayList<>(loweredBuckets.size());
        for (int i = 0; i < loweredBuckets.size(); i++) {
            String name = "chunk$sw$" + i;
            emitLoweredMethod(cw, name, methodDesc, isMacro, loweredBuckets.get(i), sharedPool, resolver);
            bucketNames.add(name);
        }

        // Emit entry method: check optional guard, evaluate scrutinee once, binary-search buckets!
        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, entryName, methodDesc, null, null);
        mv.visitCode();
        LocalLayout layout = new LocalLayout(isMacro, dummyLf);
        int paramNamesCid = sharedPool.add(fn.params().stream().map(MacroParamSchema::name).toList());
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, dummyLf, layout, sharedPool, resolver, new Label[0], isMacro, paramNamesCid);

        Label exitLbl = new Label();
        if (optionalGuard != null) {
            Label passLbl = new Label();
            emitBranchOnExpr(emitCtx, optionalGuard, passLbl, exitLbl);
            mv.visitLabel(passLbl);
        }

        int valLocal = layout.scratchInt0;
        emitExprAsInt(emitCtx, sw.scrutinee());
        mv.visitVarInsn(ISTORE, valLocal);

        emitBinaryBucketDispatch(mv, className, methodDesc, isMacro, valLocal, bucketNames, bucketRanges, 0, bucketNames.size() - 1, exitLbl);

        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
    }

    private static void emitBinaryBucketDispatch(
            MethodVisitor mv, String className, String methodDesc, boolean isMacro, int valLocal,
            List<String> bucketNames, List<int[]> bucketRanges, int lo, int hi, Label exitLbl
    ) {
        if (lo > hi) {
            mv.visitJumpInsn(GOTO, exitLbl);
            return;
        }
        if (lo == hi) {
            int[] range = bucketRanges.get(lo);
            mv.visitVarInsn(ILOAD, valLocal);
            pushInt(mv, range[0]);
            mv.visitJumpInsn(IF_ICMPLT, exitLbl);
            mv.visitVarInsn(ILOAD, valLocal);
            pushInt(mv, range[1]);
            mv.visitJumpInsn(IF_ICMPGT, exitLbl);
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, bucketNames.get(lo), methodDesc, false);
            mv.visitJumpInsn(GOTO, exitLbl);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int splitKey = bucketRanges.get(mid)[1];
        Label rightLbl = new Label();
        mv.visitVarInsn(ILOAD, valLocal);
        pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinaryBucketDispatch(mv, className, methodDesc, isMacro, valLocal, bucketNames, bucketRanges, lo, mid, exitLbl);
        mv.visitLabel(rightLbl);
        emitBinaryBucketDispatch(mv, className, methodDesc, isMacro, valLocal, bucketNames, bucketRanges, mid + 1, hi, exitLbl);
    }

    // ---- Live-Local-Safe Straight-Line Method Splitting ----

    private static List<IrOp> expandLargeSwitches(List<IrOp> ops, int maxPerBucket) {
        List<IrOp> out = new ArrayList<>(ops.size());
        for (IrOp op : ops) {
            if (op instanceof IrOp.Switch sw && sw.cases().size() > maxPerBucket) {
                addRangeGuardedBuckets(null, sw, maxPerBucket, out);
            } else if (op instanceof IrOp.If g && g.elseBody().isEmpty() && g.thenBody().ops().size() == 1) {
                IrOp inner = g.thenBody().ops().get(0);
                if (inner instanceof IrOp.Switch sw && sw.cases().size() > maxPerBucket) {
                    addRangeGuardedBuckets(g.cond(), sw, maxPerBucket, out);
                } else if (inner instanceof IrOp.If g2 && g2.elseBody().isEmpty() && g2.thenBody().ops().size() == 1
                        && g2.thenBody().ops().get(0) instanceof IrOp.Switch sw && sw.cases().size() > maxPerBucket) {
                    addRangeGuardedBuckets(Expr.and(g.cond(), g2.cond()), sw, maxPerBucket, out);
                } else {
                    out.add(op);
                }
            } else {
                out.add(op);
            }
        }
        return out;
    }

    private static void addRangeGuardedBuckets(Expr outerGuard, IrOp.Switch sw, int maxPerBucket, List<IrOp> out) {
        List<IrOp.SwitchCase> cases = sw.cases();
        for (int i = 0; i < cases.size(); i += maxPerBucket) {
            List<IrOp.SwitchCase> sub = cases.subList(i, Math.min(cases.size(), i + maxPerBucket));
            Expr rangeCheck = new Expr.InRange(sw.scrutinee(), ScoreRange.between(sub.get(0).key(), sub.get(sub.size() - 1).key()));
            Expr cond = outerGuard != null ? Expr.and(outerGuard, rangeCheck) : rangeCheck;
            IrOp subSw = new IrOp.Switch(sw.scrutinee(), sub, Region.EMPTY, sw.sourceLine());
            out.add(new IrOp.If(cond, Region.of(subSw), Region.EMPTY, false, sw.sourceLine()));
        }
    }

    /**
     * Symbolic replay state + live-in analysis enabling live-local-safe, Ctx-replayable top-level
     * method splitting even when {@code Mem2RegAndDsePass} hoisted entry {@code Ctx} snapshots
     * (e.g. {@code Local(50) = Load(Ctx.X)}) or deduplicated constant {@code Ctx} writes across thousands of ops!
     */
    private record SplitPlan(
            List<int[]> unitRanges,
            Map<Integer, Map<StateLoc, Expr>> symAtBoundary,
            Map<Integer, ValueType> localDefTypes,
            int maxLocalId
    ) {}

    private static final StateLoc.CtxSlot[] TRACKED_CTX_SLOTS = {
            StateLoc.CtxSlot.EXECUTOR, StateLoc.CtxSlot.X, StateLoc.CtxSlot.Y, StateLoc.CtxSlot.Z,
            StateLoc.CtxSlot.YAW, StateLoc.CtxSlot.PITCH, StateLoc.CtxSlot.DIM, StateLoc.CtxSlot.ANCHOR
    };

    @SuppressWarnings("unchecked")
    private static SplitPlan buildReplayableSplitPlan(List<IrOp> allOps, ContextLivenessAnalysis liveness) {
        int n = allOps.size();
        // Fast O(N) path for functions with NO top-level Local/Ctx writes or local-producing Intrinsics
        // (e.g., 6,108-op neural-network scoreboard functions): every boundary is cleanly splittable with ZERO maps!
        boolean hasTopLevelLocalOrCtx = false;
        for (int i = 0; i < n; i++) {
            IrOp op = allOps.get(i);
            if ((op instanceof IrOp.WriteState ws && (ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx))
                    || (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0)) {
                hasTopLevelLocalOrCtx = true;
                break;
            }
        }
        if (!hasTopLevelLocalOrCtx) {
            List<int[]> trivialUnits = new ArrayList<>(n);
            for (int i = 0; i < n; i++) trivialUnits.add(new int[]{i, i + 1});
            return new SplitPlan(trivialUnits, null, Map.of(), 0);
        }

        // Pass 1: Backward exact live-in at every top-level boundary 0..n (structural sharing for O(N) heap!)
        Set<Integer>[] liveLocalsAt = new Set[n + 1];
        int[] liveCtxAt = new int[n + 1];
        liveLocalsAt[n] = Set.of();
        liveCtxAt[n] = 0;
        Set<Integer> scratchUsed = new HashSet<>(8);
        for (int i = n - 1; i >= 0; i--) {
            IrOp op = allOps.get(i);
            Set<Integer> prev = liveLocalsAt[i + 1];
            int killed = -1;
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                killed = l.id();
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                killed = intr.dstLocal();
            }
            scratchUsed.clear();
            collectOpFreeUsedLocals(op, scratchUsed);
            if (scratchUsed.isEmpty() && (killed < 0 || !prev.contains(killed))) {
                liveLocalsAt[i] = prev;
            } else {
                Set<Integer> liveL = new HashSet<>(prev.size() + scratchUsed.size() + 2);
                liveL.addAll(prev);
                if (killed >= 0) liveL.remove(killed);
                liveL.addAll(scratchUsed);
                liveLocalsAt[i] = liveL.isEmpty() ? Set.of() : liveL;
            }
            liveCtxAt[i] = liveness.transferOpFine(op, liveCtxAt[i + 1]);
        }

        // Pass 2 (fused with split-boundary discovery): Forward symbolic state with dead-local pruning!
        // Pruning locals not in liveLocalsAt[i+1] bounds sym.size() to O(live locals + 8 Ctx slots) instead of
        // growing O(N) across thousands of execute-positioned save/restore locals (preventing O(N^2) heap OOM!).
        Map<StateLoc, Expr> sym = new HashMap<>(16);
        for (StateLoc.CtxSlot s : TRACKED_CTX_SLOTS) {
            StateLoc.Ctx c = new StateLoc.Ctx(s);
            sym.put(c, new Expr.Load(c, s.valueType()));
        }
        Map<Integer, ValueType> localDefTypes = new HashMap<>();
        int maxLocalId = 0;

        List<int[]> unitRanges = new ArrayList<>();
        Map<Integer, Map<StateLoc, Expr>> symAtBoundary = new HashMap<>();
        Map<StateLoc, Expr> lastSavedSym = Map.of();
        int start = 0;

        for (int i = 0; i < n; i++) {
            IrOp op = allOps.get(i);
            maxLocalId = Math.max(maxLocalId, findMaxLocalIdOp(op));
            switch (op) {
                case IrOp.WriteState ws -> {
                    if (ws.target() instanceof StateLoc.Local l) {
                        localDefTypes.put(l.id(), l.type());
                        Expr folded = Mem2RegAndDsePass.foldExpr(substSymExpr(ws.value(), sym));
                        if (folded != null && replayExprCost(folded, 0) <= 16) sym.put(l, folded);
                        else sym.remove(l);
                    } else if (ws.target() instanceof StateLoc.Ctx c) {
                        StateLoc.Ctx key = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CTX_ANCHOR : c;
                        Expr folded = Mem2RegAndDsePass.foldExpr(substSymExpr(ws.value(), sym));
                        if (folded != null && replayExprCost(folded, 0) <= 16) sym.put(key, folded);
                        else sym.remove(key);
                    }
                }
                case IrOp.Intrinsic intr -> {
                    if (intr.dstLocal() >= 0) {
                        localDefTypes.put(intr.dstLocal(), intr.desc().returnType());
                        sym.remove(new StateLoc.Local(intr.dstLocal(), intr.desc().returnType()));
                    }
                }
                case IrOp.ForEachEntity f -> {
                    // ForEachEntity restores all 5D Ctx on exit; only invalidate locals written inside body
                    Set<Integer> writtenLocals = new HashSet<>();
                    collectAllWrittenLocals(f.body(), writtenLocals);
                    if (!writtenLocals.isEmpty()) {
                        sym.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Local l && writtenLocals.contains(l.id()));
                    }
                }
                default -> {
                    Set<Integer> writtenLocals = new HashSet<>();
                    int[] writtenFineCtx = new int[1];
                    collectAllWrittenState(op, writtenLocals, writtenFineCtx);
                    boolean lexicallyScoped = (op instanceof IrOp.If) || (op instanceof IrOp.Switch) || (op instanceof IrOp.CaptureResult);
                    int invalidateCtx = lexicallyScoped ? (writtenFineCtx[0] & ~liveCtxAt[i + 1]) : writtenFineCtx[0];
                    if (!writtenLocals.isEmpty() || invalidateCtx != 0) {
                        sym.entrySet().removeIf(e -> {
                            if (e.getKey() instanceof StateLoc.Local l) return writtenLocals.contains(l.id());
                            if (e.getKey() instanceof StateLoc.Ctx c) {
                                return (ContextLivenessAnalysis.slotBit(c.slot()) & invalidateCtx) != 0;
                            }
                            return false;
                        });
                    }
                }
            }

            // Immediately prune dead locals not live at boundary (i + 1) so sym never grows unboundedly!
            int boundary = i + 1;
            Set<Integer> nextLive = liveLocalsAt[boundary];
            if (nextLive.isEmpty()) {
                sym.keySet().removeIf(k -> k instanceof StateLoc.Local);
            } else {
                sym.keySet().removeIf(k -> k instanceof StateLoc.Local l && !nextLive.contains(l.id()));
            }

            if (boundary < n) {
                boolean canSplit = true;
                for (int lid : nextLive) {
                    ValueType vt = localDefTypes.get(lid);
                    if (vt == null || !sym.containsKey(new StateLoc.Local(lid, vt))) {
                        canSplit = false;
                        break;
                    }
                }
                if (canSplit) {
                    int liveC = liveCtxAt[boundary];
                    for (StateLoc.CtxSlot s : TRACKED_CTX_SLOTS) {
                        if ((liveC & ContextLivenessAnalysis.slotBit(s)) != 0
                                && !sym.containsKey(new StateLoc.Ctx(s))) {
                            canSplit = false;
                            break;
                        }
                    }
                }
                if (canSplit) {
                    unitRanges.add(new int[]{start, boundary});
                    start = boundary;
                    if (!sym.equals(lastSavedSym)) {
                        lastSavedSym = Map.copyOf(sym);
                    }
                    symAtBoundary.put(boundary, lastSavedSym);
                }
            }
        }
        unitRanges.add(new int[]{start, n});
        return new SplitPlan(unitRanges, symAtBoundary, localDefTypes, maxLocalId);
    }

    private static List<IrOp> materializeChunkWithPrologue(
            List<IrOp> allOps,
            int startIdx,
            int endIdx,
            SplitPlan plan,
            ContextLivenessAnalysis liveness
    ) {
        List<IrOp> slice = allOps.subList(startIdx, endIdx);
        if (startIdx == 0 || plan.symAtBoundary() == null) {
            return slice;
        }
        Map<StateLoc, Expr> sym = plan.symAtBoundary().get(startIdx);
        if (sym == null) {
            return slice;
        }

        // Compute ONLY the free locals & fine Ctx slots actually read by THIS chunk!
        Set<Integer> chunkFreeLocals = new LinkedHashSet<>();
        for (int i = endIdx - 1; i >= startIdx; i--) {
            IrOp op = allOps.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                chunkFreeLocals.remove(l.id());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                chunkFreeLocals.remove(intr.dstLocal());
            }
            collectOpFreeUsedLocals(op, chunkFreeLocals);
        }
        int chunkLiveCtx = liveness.fineLiveInRegion(new Region(slice), 0);

        List<StateLoc.Local> neededLocals = new ArrayList<>();
        for (int lid : chunkFreeLocals) {
            ValueType vt = plan.localDefTypes().get(lid);
            if (vt != null && sym.containsKey(new StateLoc.Local(lid, vt))) {
                neededLocals.add(new StateLoc.Local(lid, vt));
            }
        }
        List<StateLoc.Ctx> neededCtx = new ArrayList<>();
        for (StateLoc.CtxSlot s : TRACKED_CTX_SLOTS) {
            if ((chunkLiveCtx & ContextLivenessAnalysis.slotBit(s)) != 0) {
                StateLoc.Ctx c = new StateLoc.Ctx(s);
                Expr e = sym.get(c);
                if (e != null && !e.equals(new Expr.Load(c, s.valueType()))) {
                    neededCtx.add(c);
                }
            }
        }
        if (neededLocals.isEmpty() && neededCtx.isEmpty()) {
            return slice;
        }

        // Save any entry Ctx slot that is BOTH modified by neededCtx AND read by any prologue expression
        Set<StateLoc.Ctx> ctxWrites = new LinkedHashSet<>(neededCtx);
        Set<StateLoc.Ctx> clobberedReads = new LinkedHashSet<>();
        for (StateLoc.Local l : neededLocals) collectExprCtxReads(sym.get(l), ctxWrites, clobberedReads);
        for (StateLoc.Ctx c : neededCtx) collectExprCtxReads(sym.get(c), ctxWrites, clobberedReads);

        List<IrOp> out = new ArrayList<>(clobberedReads.size() + neededLocals.size() + neededCtx.size() + slice.size());
        Map<StateLoc, Expr> tmpMap = new HashMap<>();
        int nextTmp = plan.maxLocalId() + 1;
        for (StateLoc.Ctx c : clobberedReads) {
            StateLoc.Local tmp = new StateLoc.Local(nextTmp++, c.slot().valueType());
            out.add(new IrOp.WriteState(tmp, new Expr.Load(c, c.slot().valueType()), false, 0));
            tmpMap.put(c, new Expr.Load(tmp, tmp.type()));
        }
        for (StateLoc.Local l : neededLocals) {
            Expr rhs = tmpMap.isEmpty() ? sym.get(l) : substPartialExpr(sym.get(l), tmpMap);
            out.add(new IrOp.WriteState(l, rhs, false, 0));
        }
        for (StateLoc.Ctx c : neededCtx) {
            Expr rhs = tmpMap.isEmpty() ? sym.get(c) : substPartialExpr(sym.get(c), tmpMap);
            out.add(new IrOp.WriteState(c, rhs, false, 0));
        }
        out.addAll(slice);
        return out;
    }

    private static Expr substPartialExpr(Expr expr, Map<StateLoc, Expr> partial) {
        if (expr == null) return null;
        if (expr instanceof Expr.Load ld) {
            StateLoc key = (ld.loc() instanceof StateLoc.Ctx c && c.slot() == StateLoc.CtxSlot.FLAGS)
                    ? StateLoc.CTX_ANCHOR : ld.loc();
            Expr rep = partial.get(key);
            return rep != null ? rep : expr;
        }
        return expr.mapChildren(child -> substPartialExpr(child, partial));
    }

    private static Expr substSymExpr(Expr expr, Map<StateLoc, Expr> sym) {
        if (expr == null) return null;
        if (expr instanceof Expr.Load ld) {
            StateLoc key = (ld.loc() instanceof StateLoc.Ctx c && c.slot() == StateLoc.CtxSlot.FLAGS)
                    ? StateLoc.CTX_ANCHOR : ld.loc();
            Expr rep = sym.get(key);
            return rep != null ? rep : null;
        }
        return switch (expr) {
            case Expr.Const ignored -> expr;
            case Expr.MacroArg ignored -> expr;
            case Expr.Unary u -> {
                Expr s = substSymExpr(u.operand(), sym);
                yield s == null ? null : new Expr.Unary(u.op(), s, u.factor(), u.type());
            }
            case Expr.Binary b -> {
                Expr sl = substSymExpr(b.lhs(), sym);
                Expr sr = substSymExpr(b.rhs(), sym);
                yield (sl == null || sr == null) ? null : new Expr.Binary(b.op(), sl, sr, b.type());
            }
            case Expr.LocalDir ld -> {
                Expr y = substSymExpr(ld.yaw(), sym), p = substSymExpr(ld.pitch(), sym);
                Expr lx = substSymExpr(ld.lx(), sym), ly = substSymExpr(ld.ly(), sym), lz = substSymExpr(ld.lz(), sym);
                yield (y == null || p == null || lx == null || ly == null || lz == null)
                        ? null : new Expr.LocalDir(ld.axis(), y, p, lx, ly, lz);
            }
            default -> null;
        };
    }

    private static int replayExprCost(Expr expr, int acc) {
        if (expr == null || acc > 16) return 100;
        return switch (expr) {
            case Expr.Const ignored -> acc + 1;
            case Expr.MacroArg ignored -> acc + 1;
            case Expr.Load ld -> ld.loc() instanceof StateLoc.Ctx ? acc + 1 : 100;
            case Expr.Unary u -> replayExprCost(u.operand(), acc + 1);
            case Expr.Binary b -> replayExprCost(b.rhs(), replayExprCost(b.lhs(), acc + 1));
            case Expr.LocalDir ld -> replayExprCost(ld.lz(), replayExprCost(ld.ly(),
                    replayExprCost(ld.lx(), replayExprCost(ld.pitch(), replayExprCost(ld.yaw(), acc + 1)))));
            default -> 100;
        };
    }

    private static void collectExprCtxReads(Expr expr, Set<StateLoc.Ctx> filter, Set<StateLoc.Ctx> out) {
        if (expr == null) return;
        switch (expr) {
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Ctx c) {
                    StateLoc.Ctx key = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CTX_ANCHOR : c;
                    if (filter.contains(key)) out.add(key);
                }
            }
            case Expr.Unary u -> collectExprCtxReads(u.operand(), filter, out);
            case Expr.Binary b -> { collectExprCtxReads(b.lhs(), filter, out); collectExprCtxReads(b.rhs(), filter, out); }
            case Expr.LocalDir ld -> {
                collectExprCtxReads(ld.yaw(), filter, out); collectExprCtxReads(ld.pitch(), filter, out);
                collectExprCtxReads(ld.lx(), filter, out); collectExprCtxReads(ld.ly(), filter, out);
                collectExprCtxReads(ld.lz(), filter, out);
            }
            default -> {}
        }
    }

    private static void collectAllWrittenLocals(Region r, Set<Integer> out) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) out.add(l.id());
            if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) out.add(intr.dstLocal());
            if (op instanceof IrOp.ForEachEntity f) out.add(f.elemLocal());
            for (Region child : op.childRegions()) collectAllWrittenLocals(child, out);
        }
    }

    private static void collectAllWrittenState(IrOp op, Set<Integer> locals, int[] fineCtx) {
        if (op instanceof IrOp.WriteState ws) {
            if (ws.target() instanceof StateLoc.Local l) locals.add(l.id());
            else if (ws.target() instanceof StateLoc.Ctx c) fineCtx[0] |= ContextLivenessAnalysis.slotBit(c.slot());
        } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
            locals.add(intr.dstLocal());
        } else if (op instanceof IrOp.ForEachEntity f) {
            locals.add(f.elemLocal());
            collectAllWrittenLocals(f.body(), locals);
            return;
        }
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) collectAllWrittenState(c, locals, fineCtx);
        }
    }

    private static int findMaxLocalIdOp(IrOp op) {
        int max = 0;
        if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) max = Math.max(max, l.id());
        if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) max = Math.max(max, intr.dstLocal());
        if (op instanceof IrOp.ForEachEntity f) max = Math.max(max, f.elemLocal());
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) max = Math.max(max, findMaxLocalIdOp(c));
        }
        return max;
    }

    private static void collectOpFreeUsedLocals(IrOp op, Set<Integer> out) {
        switch (op) {
            case IrOp.ForEachEntity f -> {
                Set<Integer> bodyFree = new HashSet<>();
                collectRegionFreeUsedLocals(f.body(), bodyFree);
                bodyFree.remove(f.elemLocal());
                out.addAll(bodyFree);
            }
            case IrOp.If g -> {
                collectExprLocals(g.cond(), out);
                collectRegionFreeUsedLocals(g.thenBody(), out);
                collectRegionFreeUsedLocals(g.elseBody(), out);
            }
            case IrOp.Switch sw -> {
                collectExprLocals(sw.scrutinee(), out);
                for (IrOp.SwitchCase sc : sw.cases()) collectRegionFreeUsedLocals(sc.body(), out);
                collectRegionFreeUsedLocals(sw.defaultBody(), out);
            }
            case IrOp.Loop l -> collectRegionFreeUsedLocals(l.body(), out);
            case IrOp.Return r -> {
                if (r.value() != null) collectExprLocals(r.value(), out);
                if (r.isRunWrapper()) collectRegionFreeUsedLocals(r.runBody(), out);
            }
            case IrOp.CaptureResult cr -> {
                collectLocLocals(cr.sink(), out);
                collectRegionFreeUsedLocals(cr.body(), out);
            }
            case IrOp.WriteState ws -> { collectLocLocals(ws.target(), out); collectExprLocals(ws.value(), out); }
            case IrOp.Call c -> { for (Expr a : c.args()) collectExprLocals(a, out); }
            case IrOp.Intrinsic intr -> { for (Expr a : intr.args()) collectExprLocals(a, out); }
            case IrOp.LoopControl ignored -> {}
        }
    }

    private static void collectRegionFreeUsedLocals(Region r, Set<Integer> out) {
        Set<Integer> live = new HashSet<>();
        List<IrOp> ops = r.ops();
        // Ignore unreachable statements after any unconditional terminator (even on unoptimized IR!)
        int effectiveLen = ops.size();
        for (int i = 0; i < ops.size(); i++) {
            if (Mem2RegAndDsePass.alwaysTerminates(ops.get(i))) {
                effectiveLen = i + 1;
                break;
            }
        }
        for (int i = effectiveLen - 1; i >= 0; i--) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) live.remove(l.id());
            else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) live.remove(intr.dstLocal());
            collectOpFreeUsedLocals(op, live);
        }
        out.addAll(live);
    }

    private static List<IrOp> truncateAtTopLevelTerminator(List<IrOp> ops) {
        for (int i = 0; i < ops.size(); i++) {
            if (Mem2RegAndDsePass.alwaysTerminates(ops.get(i))) {
                return (i + 1 < ops.size()) ? ops.subList(0, i + 1) : ops;
            }
        }
        return ops;
    }

    private CompiledArtifact compileSplitFunction(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered,
            int estimatedTotalSize
    ) {
        List<IrOp> allOps = truncateAtTopLevelTerminator(expandLargeSwitches(fn.body().ops(), 40));
        SplitPlan plan = buildReplayableSplitPlan(allOps, liveness);
        List<int[]> units = plan.unitRanges();

        if (units.size() <= 1) {
            LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
            return compileLowered(lf, resolver);
        }

        int targetChunks = Math.max(2, (int) Math.ceil((double) estimatedTotalSize / (splitBudgetBytes * 0.62)));
        int unitsPerChunk = Math.max(1, (int) Math.ceil((double) units.size() / targetChunks));

        List<int[]> chunkUnitSpans = new ArrayList<>();
        for (int i = 0; i < units.size(); i += unitsPerChunk) {
            chunkUnitSpans.add(new int[]{i, Math.min(units.size(), i + unitsPerChunk)});
        }

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        // Single-pass emit + targeted bisect ONLY for any chunk that actually exceeds splitBudgetBytes
        // (reusing already-lowered chunks that did NOT need splitting!)
        List<LoweredFunction> loweredChunks = new ArrayList<>(chunkUnitSpans.size());
        for (int c = 0; c < chunkUnitSpans.size(); c++) loweredChunks.add(null);

        for (int attempt = 0; attempt < 16; attempt++) {
            for (int c = 0; c < chunkUnitSpans.size(); c++) {
                if (loweredChunks.get(c) == null) {
                    int uStart = chunkUnitSpans.get(c)[0];
                    int uEnd = chunkUnitSpans.get(c)[1];
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    IrFunction subFn = fn.withBody(new Region(chunkOps));
                    loweredChunks.set(c, lowerer.lower(subFn, pack, effects, liveness, snapshots));
                }
            }

            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource(fn.sourceFile(), null);

            List<String> currentLevelNames = new ArrayList<>(loweredChunks.size());
            int oversizedIdx = -1;
            for (int i = 0; i < loweredChunks.size(); i++) {
                String chunkName = "chunk$" + i;
                try {
                    emitLoweredMethod(cw, chunkName, methodDesc, isMacro, loweredChunks.get(i), sharedPool, resolver);
                } catch (MethodTooLargeException tooLarge) {
                    oversizedIdx = i;
                    break;
                }
                currentLevelNames.add(chunkName);
            }

            if (oversizedIdx >= 0) {
                int uStart = chunkUnitSpans.get(oversizedIdx)[0];
                int uEnd = chunkUnitSpans.get(oversizedIdx)[1];
                if (uEnd - uStart > 1) {
                    int uMid = (uStart + uEnd) >>> 1;
                    chunkUnitSpans.set(oversizedIdx, new int[]{uStart, uMid});
                    chunkUnitSpans.add(oversizedIdx + 1, new int[]{uMid, uEnd});
                    loweredChunks.set(oversizedIdx, null);
                    loweredChunks.add(oversizedIdx + 1, null);
                    continue;
                }
            }

            int maxFanout = 80;
            int levelIdx = 0;
            while (currentLevelNames.size() > maxFanout) {
                List<String> nextLevel = new ArrayList<>();
                for (int start = 0; start < currentLevelNames.size(); start += maxFanout) {
                    int end = Math.min(currentLevelNames.size(), start + maxFanout);
                    String groupName = "group$" + levelIdx + "$" + (start / maxFanout);
                    emitDispatcherMethod(cw, ACC_PRIVATE | ACC_STATIC, className, groupName, methodDesc, isMacro,
                            currentLevelNames.subList(start, end));
                    nextLevel.add(groupName);
                }
                currentLevelNames = nextLevel;
                levelIdx++;
            }

            emitDispatcherMethod(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, methodDesc, isMacro, currentLevelNames);
            cw.visitEnd();

            byte[] bytes;
            try {
                bytes = cw.toByteArray();
            } catch (MethodTooLargeException tooLarge) {
                boolean splitAny = false;
                for (int c = chunkUnitSpans.size() - 1; c >= 0; c--) {
                    int uStart = chunkUnitSpans.get(c)[0], uEnd = chunkUnitSpans.get(c)[1];
                    if (uEnd - uStart > 1) {
                        int uMid = (uStart + uEnd) >>> 1;
                        chunkUnitSpans.set(c, new int[]{uStart, uMid});
                        chunkUnitSpans.add(c + 1, new int[]{uMid, uEnd});
                        loweredChunks.set(c, null);
                        loweredChunks.add(c + 1, null);
                        splitAny = true;
                    }
                }
                if (splitAny) continue;
                throw tooLarge;
            }

            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            boolean splitAny = false;
            for (int c = chunkUnitSpans.size() - 1; c >= 0; c--) {
                int sz = sizes.getOrDefault("chunk$" + c, 0);
                int uStart = chunkUnitSpans.get(c)[0], uEnd = chunkUnitSpans.get(c)[1];
                if (sz > splitBudgetBytes && uEnd - uStart > 1) {
                    int pieces = Math.max(2, (int) Math.ceil((double) sz / (splitBudgetBytes * 0.65)));
                    int step = Math.max(1, (uEnd - uStart) / pieces);
                    chunkUnitSpans.remove(c);
                    loweredChunks.remove(c);
                    int ins = c;
                    for (int u = uStart; u < uEnd; u += step) {
                        chunkUnitSpans.add(ins, new int[]{u, Math.min(uEnd, u + step)});
                        loweredChunks.add(ins, null);
                        ins++;
                    }
                    splitAny = true;
                }
            }
            if (!splitAny) {
                return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
            }
        }
        throw new IllegalStateException("Exceeded max split attempts for " + fn.id());
    }

    private void emitDispatcherMethod(
            ClassWriter cw, int access, String className, String methodName,
            String methodDesc, boolean isMacro, List<String> targets
    ) {
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        Label exitLbl = new Label();
        for (int i = 0; i < targets.size(); i++) {
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, targets.get(i), methodDesc, false);
            if (i + 1 < targets.size()) {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "hasReturned", "Z");
                mv.visitJumpInsn(IFNE, exitLbl);
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingQuota", "I");
                mv.visitJumpInsn(IFLE, exitLbl);
            }
        }
        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    // ---- Core Method Bytecode Emission ----

    private void emitLoweredMethod(
            ClassWriter cw, String methodName, String methodDesc, boolean isMacro,
            LoweredFunction lf, ConstPool.Builder pool, CallSiteResolver resolver
    ) {
        int access = methodName.startsWith("chunk$") ? (ACC_PRIVATE | ACC_STATIC) : (ACC_PUBLIC | ACC_STATIC);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();

        LocalLayout layout = new LocalLayout(isMacro, lf);
        List<String> paramNames = lf.params().stream().map(MacroParamSchema::name).toList();
        int paramNamesConstId = pool.add(paramNames);

        // Pre-initialize all tracking & IR locals so ASM COMPUTE_FRAMES always has consistent stackmap types
        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, layout.lastSuccess);
        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, layout.lastResult);
        mv.visitInsn(LCONST_0); mv.visitVarInsn(LSTORE, layout.dirtyMask);
        mv.visitInsn(LCONST_0); mv.visitVarInsn(LSTORE, layout.presentMask);
        for (int i = 0; i < lf.promotedSlots().size(); i++) {
            mv.visitInsn(ICONST_0);
            mv.visitVarInsn(ISTORE, layout.promotedSlot(i));
        }
        for (var e : layout.irLocals.entrySet()) {
            LocalSlotInfo info = e.getValue();
            switch (info.type()) {
                case INT, BOOL -> { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, info.jvmSlot()); }
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, info.jvmSlot()); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, info.jvmSlot()); }
                default -> { mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, info.jvmSlot()); }
            }
        }

        Label[] blockLabels = new Label[lf.blocks().size()];
        for (int i = 0; i < blockLabels.length; i++) blockLabels[i] = new Label();

        MethodEmitCtx ctx = new MethodEmitCtx(mv, lf, layout, pool, resolver, blockLabels, isMacro, paramNamesConstId);
        int lastEmittedLine = -1;

        List<BasicBlock> blocks = lf.blocks();
        for (int bi = 0; bi < blocks.size(); bi++) {
            BasicBlock block = blocks.get(bi);
            int nextBlockId = (bi + 1 < blocks.size()) ? blocks.get(bi + 1).id() : -1;
            mv.visitLabel(blockLabels[block.id()]);
            for (LoweredInst inst : block.instructions()) {
                if (inst instanceof LoweredInst.Jump j && j.targetBlockId() == nextBlockId) {
                    continue; // Fallthrough jump elision!
                }
                if (inst.sourceLine() > 0 && inst.sourceLine() != lastEmittedLine) {
                    Label lineLbl = new Label();
                    mv.visitLabel(lineLbl);
                    mv.visitLineNumber(inst.sourceLine(), lineLbl);
                    lastEmittedLine = inst.sourceLine();
                }
                emitInst(ctx, inst);
            }
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private void emitInst(MethodEmitCtx c, LoweredInst inst) {
        MethodVisitor mv = c.mv;
        switch (inst) {
            case LoweredInst.SlotLoad sl -> emitSlotLoad(c, sl.promotedIdx());
            case LoweredInst.SlotFlush sf -> emitSlotFlush(c, sf.promotedIdx());
            case LoweredInst.CtxSave cs -> emitCtxSave(c, cs.saveSlot(), cs.mask());
            case LoweredInst.CtxRestore cr -> emitCtxRestore(c, cr.saveSlot(), cr.mask());
            case LoweredInst.CtxMaterialize ignored -> emitCtxMaterialize(c);
            case LoweredInst.QuotaCheck qc -> emitQuotaCheck(c, qc);
            case LoweredInst.WriteStateInst ws -> emitWriteState(c, ws);
            case LoweredInst.IntrinsicInst ii -> emitIntrinsic(c, ii);
            case LoweredInst.StoreCommit sc -> emitStoreCommit(c, sc);
            case LoweredInst.SetLastResult slr -> {
                pushInt(mv, slr.success() ? 1 : 0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                pushInt(mv, slr.result()); mv.visitVarInsn(ISTORE, c.layout.lastResult);
            }
            case LoweredInst.CondBranch cb -> emitCondBranch(c, cb);
            case LoweredInst.SwitchInst sw -> emitSwitchInst(c, sw);
            case LoweredInst.Jump j -> mv.visitJumpInsn(GOTO, c.blockLabels[j.targetBlockId()]);
            case LoweredInst.ForkLoopBegin flb -> emitForkLoopBegin(c, flb);
            case LoweredInst.ForkLoopNext fln -> emitForkLoopNext(c, fln);
            case LoweredInst.LoopMarkIter lm -> {
                mv.visitInsn(lm.isFirstIter() ? ICONST_0 : ICONST_1);
                mv.visitVarInsn(ISTORE, c.layout.loopIterFlag(lm.loopId()));
            }
            case LoweredInst.CallInst ci -> emitCall(c, ci);
            case LoweredInst.BranchIfCalleeReturned br -> emitBranchIfCalleeReturned(c, br);
            case LoweredInst.ReturnInst ri -> emitReturnInst(c, ri);
            case LoweredInst.ExitInst ignored -> mv.visitInsn(RETURN);
        }
    }

    // ---- SlotLoad / SlotFlush (64-bit presentMask + dirtyMask) ----

    private void emitSlotLoad(MethodEmitCtx c, int idx) {
        MethodVisitor mv = c.mv;
        PromotedSlot ps = c.lf.promotedSlots().get(idx);
        int hCid = c.pool.add(ps.holderName());
        int oCid = c.pool.add(ps.objective());
        long bit = 1L << idx;
        Label notPresent = new Label();
        Label done = new Label();

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(~bit); mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.dirtyMask);

        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, hCid, "Ljava/lang/String;");
        emitConstDynamic(mv, oCid, "Ljava/lang/String;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasNamedScore",
                "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z", false);
        mv.visitJumpInsn(IFEQ, notPresent);

        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        mv.visitLdcInsn(bit); mv.visitInsn(LOR);
        mv.visitVarInsn(LSTORE, c.layout.presentMask);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, hCid, "Ljava/lang/String;");
        emitConstDynamic(mv, oCid, "Ljava/lang/String;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getNamedScore",
                "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(idx));
        mv.visitJumpInsn(GOTO, done);

        mv.visitLabel(notPresent);
        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        mv.visitLdcInsn(~bit); mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.presentMask);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(idx));

        mv.visitLabel(done);
    }

    private void emitSlotFlush(MethodEmitCtx c, int idx) {
        MethodVisitor mv = c.mv;
        PromotedSlot ps = c.lf.promotedSlots().get(idx);
        int hCid = c.pool.add(ps.holderName());
        int oCid = c.pool.add(ps.objective());
        long bit = 1L << idx;
        Label skip = new Label();

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(bit); mv.visitInsn(LAND);
        mv.visitInsn(LCONST_0); mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, skip);

        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, hCid, "Ljava/lang/String;");
        emitConstDynamic(mv, oCid, "Ljava/lang/String;");
        mv.visitVarInsn(ILOAD, c.layout.promotedSlot(idx));
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setNamedScore",
                "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)V", false);

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(~bit); mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.dirtyMask);

        mv.visitLabel(skip);
    }

    private void emitMarkPromotedWritten(MethodEmitCtx c, int idx) {
        long bit = 1L << idx;
        c.mv.visitVarInsn(LLOAD, c.layout.presentMask);
        c.mv.visitLdcInsn(bit); c.mv.visitInsn(LOR);
        c.mv.visitVarInsn(LSTORE, c.layout.presentMask);

        c.mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        c.mv.visitLdcInsn(bit); c.mv.visitInsn(LOR);
        c.mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
    }

    // ---- Ctx Save / Restore / Materialize & Quota ----

    private void emitCtxSave(MethodEmitCtx c, int saveSlot, int mask) {
        MethodVisitor mv = c.mv;
        int base = c.layout.ctxSaveBase(saveSlot);
        if ((mask & StateLoc.CTX_EXECUTOR_MASK) != 0) { mv.visitVarInsn(ALOAD, L_EXECUTOR); mv.visitVarInsn(ASTORE, base); }
        if ((mask & StateLoc.CTX_POS_MASK) != 0) {
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DSTORE, base + 1);
            mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DSTORE, base + 3);
            mv.visitVarInsn(DLOAD, L_Z); mv.visitVarInsn(DSTORE, base + 5);
        }
        if ((mask & StateLoc.CTX_ROT_MASK) != 0) {
            mv.visitVarInsn(FLOAD, L_YAW); mv.visitVarInsn(FSTORE, base + 7);
            mv.visitVarInsn(FLOAD, L_PITCH); mv.visitVarInsn(FSTORE, base + 8);
        }
        if ((mask & StateLoc.CTX_ANCHOR_MASK) != 0) { mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitVarInsn(ISTORE, base + 9); }
        if ((mask & StateLoc.CTX_DIM_MASK) != 0) { mv.visitVarInsn(ALOAD, L_DIM); mv.visitVarInsn(ASTORE, base + 10); }
    }

    private void emitCtxRestore(MethodEmitCtx c, int saveSlot, int mask) {
        MethodVisitor mv = c.mv;
        int base = c.layout.ctxSaveBase(saveSlot);
        if ((mask & StateLoc.CTX_EXECUTOR_MASK) != 0) { mv.visitVarInsn(ALOAD, base); mv.visitVarInsn(ASTORE, L_EXECUTOR); }
        if ((mask & StateLoc.CTX_POS_MASK) != 0) {
            mv.visitVarInsn(DLOAD, base + 1); mv.visitVarInsn(DSTORE, L_X);
            mv.visitVarInsn(DLOAD, base + 3); mv.visitVarInsn(DSTORE, L_Y);
            mv.visitVarInsn(DLOAD, base + 5); mv.visitVarInsn(DSTORE, L_Z);
        }
        if ((mask & StateLoc.CTX_ROT_MASK) != 0) {
            mv.visitVarInsn(FLOAD, base + 7); mv.visitVarInsn(FSTORE, L_YAW);
            mv.visitVarInsn(FLOAD, base + 8); mv.visitVarInsn(FSTORE, L_PITCH);
        }
        if ((mask & StateLoc.CTX_ANCHOR_MASK) != 0) { mv.visitVarInsn(ILOAD, base + 9); mv.visitVarInsn(ISTORE, L_FLAGS); }
        if ((mask & StateLoc.CTX_DIM_MASK) != 0) { mv.visitVarInsn(ALOAD, base + 10); mv.visitVarInsn(ASTORE, L_DIM); }
    }

    private void emitCtxMaterialize(MethodEmitCtx c) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(DLOAD, L_X); mv.visitFieldInsn(PUTFIELD, st, "matX", "D");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(DLOAD, L_Y); mv.visitFieldInsn(PUTFIELD, st, "matY", "D");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(DLOAD, L_Z); mv.visitFieldInsn(PUTFIELD, st, "matZ", "D");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(FLOAD, L_YAW); mv.visitFieldInsn(PUTFIELD, st, "matYaw", "F");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(FLOAD, L_PITCH); mv.visitFieldInsn(PUTFIELD, st, "matPitch", "F");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ALOAD, L_EXECUTOR); mv.visitFieldInsn(PUTFIELD, st, "matExecutor", "Ljava/lang/Object;");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ALOAD, L_LEVEL); mv.visitFieldInsn(PUTFIELD, st, "matLevel", "Ljava/lang/Object;");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitFieldInsn(PUTFIELD, st, "matAnchor", "I");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ALOAD, L_DIM); mv.visitFieldInsn(PUTFIELD, st, "matDimension", "Ljava/lang/String;");
    }

    private void emitQuotaCheck(MethodEmitCtx c, LoweredInst.QuotaCheck qc) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        Label skip = new Label();
        if (!qc.unconditional()) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "strictQuota", "Z");
            mv.visitJumpInsn(qc.strictOnly() ? IFEQ : IFNE, skip);
        }
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[qc.bailoutBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        pushInt(mv, qc.weight());
        mv.visitInsn(ISUB);
        mv.visitFieldInsn(PUTFIELD, st, "remainingQuota", "I");
        mv.visitLabel(skip);
    }

    // ---- Unified WriteState Emission (Local / Ctx / Score / EntityField / EntityTag / Storage) ----

    private void emitWriteState(MethodEmitCtx c, LoweredInst.WriteStateInst ws) {
        MethodVisitor mv = c.mv;
        switch (ws.target()) {
            case StateLoc.Local l -> {
                LocalSlotInfo info = c.layout.irLocals.get(l.id());
                if (info == null) return;
                emitExprToType(c, ws.value(), info.type());
                emitStoreLocal(mv, info);
            }
            case StateLoc.Ctx ctxLoc -> {
                switch (ctxLoc.slot()) {
                    case EXECUTOR -> { emitExprToType(c, ws.value(), ValueType.ENTITY); mv.visitVarInsn(ASTORE, L_EXECUTOR); }
                    case X -> { emitExprAsDouble(c, ws.value()); mv.visitVarInsn(DSTORE, L_X); }
                    case Y -> { emitExprAsDouble(c, ws.value()); mv.visitVarInsn(DSTORE, L_Y); }
                    case Z -> { emitExprAsDouble(c, ws.value()); mv.visitVarInsn(DSTORE, L_Z); }
                    case YAW -> { emitExprAsFloat(c, ws.value()); mv.visitVarInsn(FSTORE, L_YAW); }
                    case PITCH -> { emitExprAsFloat(c, ws.value()); mv.visitVarInsn(FSTORE, L_PITCH); }
                    case DIM -> { emitExprAsString(c, ws.value()); mv.visitVarInsn(ASTORE, L_DIM); }
                    case ANCHOR, FLAGS -> {
                        mv.visitVarInsn(ILOAD, L_FLAGS);
                        pushInt(mv, ~1); mv.visitInsn(IAND);
                        emitExprAsInt(c, ws.value());
                        mv.visitInsn(ICONST_1); mv.visitInsn(IAND);
                        mv.visitInsn(IOR);
                        mv.visitVarInsn(ISTORE, L_FLAGS);
                    }
                }
            }
            case StateLoc.Score sc -> {
                if (ws.targetPromotedIdx() >= 0) {
                    int slotLocal = c.layout.promotedSlot(ws.targetPromotedIdx());
                    // Fast IINC specialization for `slot = slot + smallConst` or `slot - smallConst`!
                    if (tryEmitPromotedIinc(c, sc, ws.value(), slotLocal)) {
                        emitMarkPromotedWritten(c, ws.targetPromotedIdx());
                    } else {
                        emitExprAsInt(c, ws.value());
                        mv.visitVarInsn(ISTORE, slotLocal);
                        emitMarkPromotedWritten(c, ws.targetPromotedIdx());
                    }
                    if (ws.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                } else {
                    emitExprAsInt(c, ws.value());
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                    emitWriteNonPromotedScore(c, sc.slot(), c.layout.scratchInt0);
                    if (ws.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
            }
            case StateLoc.EntityField ef -> {
                int fieldCid = c.pool.add(ef.field());
                boolean isDirectEntity = (ef.entity() instanceof EntityRef.Self) || (ef.entity() instanceof EntityRef.EntityLocal);
                if (isDirectEntity && ws.value() instanceof Expr.Const con) {
                    // Ultra-fast path: zero selector resolution, zero Expr eval, NO sync!
                    emitPushDirectEntityRef(c, ef.entity());
                    emitConstDynamic(mv, fieldCid, "Ljava/lang/Object;");
                    emitConstDynamic(mv, c.pool.add(con.value()), "Ljava/lang/Object;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "writeEntityLocalConstFieldNoSync",
                            "(" + abi.entityDesc() + "Ljava/lang/Object;Ljava/lang/Object;)V", false);
                } else if (isDirectEntity) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitPushDirectEntityRef(c, ef.entity());
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
                    emitConstDynamic(mv, fieldCid, "Ljava/lang/Object;");
                    emitConstDynamic(mv, c.pool.add(ws.value()), "Ljava/lang/Object;");
                    emitMacroArgsOrNull(c);
                    emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "writeEntityLocalFieldNoSync",
                            "(" + abi.levelDesc() + abi.entityDesc() + abi.entityDesc()
                                    + "DDDLjava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
                } else {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
                    emitConstDynamic(mv, c.pool.add(ef.entity()), "Ljava/lang/Object;");
                    emitConstDynamic(mv, fieldCid, "Ljava/lang/Object;");
                    emitConstDynamic(mv, c.pool.add(ws.value()), "Ljava/lang/Object;");
                    emitMacroArgsOrNull(c);
                    emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "writeEntityFieldNoSync",
                            "(" + abi.levelDesc() + abi.entityDesc()
                                    + "DDDLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
                }
            }
            case StateLoc.EntityTag et -> {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
                emitConstDynamic(mv, c.pool.add(et.entity()), "Ljava/lang/Object;");
                emitConstDynamic(mv, c.pool.add(et.tag()), "Ljava/lang/String;");
                emitExprAsBool(c, ws.value());
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "modifyTag",
                        "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                                + "DDDLjava/lang/Object;Ljava/lang/String;Z)V", false);
                if (ws.captureResult()) emitCopyStateLastResultToLocals(c);
            }
            default -> {}
        }
    }

    private boolean tryEmitPromotedIinc(MethodEmitCtx c, StateLoc.Score dst, Expr val, int slotLocal) {
        if (val instanceof Expr.Binary b && (b.op() == Expr.BinaryOp.ADD || b.op() == Expr.BinaryOp.SUB)
                && b.lhs() instanceof Expr.Load ld && ld.loc().equals(dst)
                && b.rhs() instanceof Expr.Const con) {
            int delta = b.op() == Expr.BinaryOp.ADD ? con.asInt() : -con.asInt();
            if (delta >= Short.MIN_VALUE && delta <= Short.MAX_VALUE) {
                c.mv.visitIincInsn(slotLocal, delta);
                return true;
            }
        }
        return false;
    }

    private void emitPushDirectEntityRef(MethodEmitCtx c, EntityRef ref) {
        if (ref instanceof EntityRef.Self) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
        } else if (ref instanceof EntityRef.EntityLocal el) {
            LocalSlotInfo info = c.layout.irLocals.get(el.localIndex());
            c.mv.visitVarInsn(ALOAD, info.jvmSlot());
            if (!abi.entityInternalName().equals("java/lang/Object")) {
                c.mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
            }
        }
    }

    // ---- Declarative Table-Driven Intrinsic Emission (OpRegistry!) ----

    private void emitIntrinsic(MethodEmitCtx c, LoweredInst.IntrinsicInst ii) {
        String name = ii.desc().name();
        // Fast-path inline bytecode for promoted/simple Score intrinsics (ZERO HashMap calls for promoted slots!)
        if (name.equals("score.get") || name.equals("score.reset") || name.equals("score.enable")
                || name.equals("score.div") || name.equals("score.mod") || name.equals("score.swap")) {
            emitScoreIntrinsicFast(c, ii);
            return;
        }
        // Fast-path for `entity.sync(Self)` -> single `syncEntityLocal(L_EXECUTOR)` call (ZERO selector resolution!)
        if (name.equals("entity.sync") && ii.args().size() == 1
                && ii.args().get(0) instanceof Expr.Const con && con.value() instanceof EntityRef.Self) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "syncEntityLocal",
                    "(" + abi.entityDesc() + ")V", false);
            return;
        }

        // 100% Generic Table-Driven OpDesc Invocation (works for EVERY built-in AND custom OpDesc!)
        emitGenericOpDescCall(c, ii.desc(), ii.args());

        // If an opaque/macro-template command executed `/return ...`, exit the enclosing function immediately!
        if (ii.desc() == OpRegistry.OPAQUE_ACTION || ii.desc() == OpRegistry.MACRO_TEMPLATE_LINE) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "hasReturned", "Z");
            c.mv.visitJumpInsn(IFNE, c.blockLabels[c.lf.exitBlockId()]);
        }

        ValueType ret = ii.desc().returnType();
        if (ret != ValueType.VOID) {
            if (ii.dstLocal() >= 0 && c.layout.irLocals.containsKey(ii.dstLocal())) {
                emitStoreLocal(c.mv, c.layout.irLocals.get(ii.dstLocal()));
            } else {
                c.mv.visitInsn(ret.isWideJvmSlot() ? POP2 : POP);
            }
        }
        if (ii.captureResult()) {
            emitCopyStateLastResultToLocals(c);
        }
    }

    /**
     * Emits an {@code INVOKESTATIC} call directly from an {@link OpDesc}'s declarative specification!
     * Adding a new MC command or test intrinsic in {@link OpRegistry} works automatically with ZERO
     * changes to {@code McfBytecodeCompiler}.
     */
    private void emitGenericOpDescCall(MethodEmitCtx c, OpDesc desc, List<Expr> args) {
        MethodVisitor mv = c.mv;
        StringBuilder sig = new StringBuilder("(");

        if (desc.needsState()) { mv.visitVarInsn(ALOAD, L_STATE); sig.append(abi.execStateDesc()); }
        if (desc.needsLevel()) { mv.visitVarInsn(ALOAD, L_LEVEL); sig.append(abi.levelDesc()); }
        if (desc.needsExecutor()) { mv.visitVarInsn(ALOAD, L_EXECUTOR); sig.append(abi.entityDesc()); }
        if (desc.needsPos()) {
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
            sig.append("DDD");
        }

        List<OpDesc.ArgKind> kinds = desc.argKinds();
        for (int i = 0; i < kinds.size(); i++) {
            Expr arg = args.get(i);
            switch (kinds.get(i)) {
                case INT -> { emitExprAsInt(c, arg); sig.append("I"); }
                case DOUBLE -> { emitExprAsDouble(c, arg); sig.append("D"); }
                case FLOAT -> { emitExprAsFloat(c, arg); sig.append("F"); }
                case BOOL -> { emitExprAsBool(c, arg); sig.append("Z"); }
                case STRING -> { emitExprAsString(c, arg); sig.append("Ljava/lang/String;"); }
                case ENTITY -> { emitExprToType(c, arg, ValueType.ENTITY); sig.append(abi.entityDesc()); }
                case CONST_OBJ -> {
                    Object payload = (arg instanceof Expr.Const con) ? con.value() : arg;
                    emitConstDynamic(mv, c.pool.add(payload), "Ljava/lang/Object;");
                    sig.append("Ljava/lang/Object;");
                }
            }
        }

        if (desc.needsMacroContext()) {
            emitMacroArgsOrNull(c);
            emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
            sig.append("[Ljava/lang/Object;Ljava/lang/Object;");
        }

        sig.append(")").append(jvmReturnDesc(desc.returnType()));
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), desc.abiMethodName(), sig.toString(), false);
    }

    private String jvmReturnDesc(ValueType type) {
        return switch (type) {
            case VOID -> "V";
            case INT -> "I";
            case DOUBLE -> "D";
            case FLOAT -> "F";
            case BOOL -> "Z";
            case STRING -> "Ljava/lang/String;";
            case ENTITY -> abi.entityDesc();
            default -> "Ljava/lang/Object;";
        };
    }

    private void emitScoreIntrinsicFast(MethodEmitCtx c, LoweredInst.IntrinsicInst ii) {
        MethodVisitor mv = c.mv;
        ScoreSlot slot = (ScoreSlot) ((Expr.Const) ii.args().get(0)).value();
        int pIdx = c.lf.promotedIndexOf(slot);
        boolean isSelf = slot.holder() instanceof ScoreHolder.SelfEntity;
        String name = ii.desc().name();

        switch (name) {
            case "score.get" -> {
                if (!ii.captureResult()) return;
                Label unset = new Label(), done = new Label();
                if (pIdx >= 0) {
                    mv.visitVarInsn(LLOAD, c.layout.presentMask);
                    mv.visitLdcInsn(1L << pIdx); mv.visitInsn(LAND); mv.visitInsn(LCONST_0); mv.visitInsn(LCMP);
                    mv.visitJumpInsn(IFEQ, unset);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx)); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                } else {
                    emitHasScoreSlot(c, slot);
                    mv.visitJumpInsn(IFEQ, unset);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    emitReadScoreSlot(c, slot); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(unset);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                mv.visitLabel(done);
            }
            case "score.reset" -> {
                if (pIdx >= 0) {
                    long bit = 1L << pIdx;
                    mv.visitVarInsn(LLOAD, c.layout.presentMask); mv.visitLdcInsn(~bit); mv.visitInsn(LAND); mv.visitVarInsn(LSTORE, c.layout.presentMask);
                    mv.visitVarInsn(LLOAD, c.layout.dirtyMask); mv.visitLdcInsn(~bit); mv.visitInsn(LAND); mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                }
                mv.visitVarInsn(ALOAD, L_LEVEL);
                if (isSelf) {
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resetEntityScore",
                            "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
                } else {
                    emitConstDynamic(mv, c.pool.add(((ScoreHolder.Named) slot.holder()).name()), "Ljava/lang/String;");
                    emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resetNamedScore",
                            "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
                }
                if (ii.captureResult()) {
                    mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                } else mv.visitInsn(POP);
            }
            case "score.enable" -> {
                mv.visitVarInsn(ALOAD, L_LEVEL);
                if (isSelf) {
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "enableEntityTrigger",
                            "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
                } else {
                    emitConstDynamic(mv, c.pool.add(((ScoreHolder.Named) slot.holder()).name()), "Ljava/lang/String;");
                    emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "enableNamedTrigger",
                            "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
                }
                if (ii.captureResult()) {
                    mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                } else mv.visitInsn(POP);
            }
            case "score.div", "score.mod" -> {
                Expr rhsArg = ii.args().get(1);
                // Fast branchless path when divisor is a compile-time non-zero constant (e.g., pool_nn `/= 1111`!)
                if (rhsArg instanceof Expr.Const con && con.asInt() != 0) {
                    if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                    else emitReadScoreSlot(c, slot);
                    pushInt(mv, con.asInt());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math",
                            name.equals("score.div") ? "floorDiv" : "floorMod", "(II)I", false);
                    if (pIdx >= 0) {
                        if (ii.captureResult()) {
                            mv.visitInsn(DUP);
                            mv.visitVarInsn(ISTORE, c.layout.lastResult);
                            mv.visitInsn(ICONST_1);
                            mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        }
                        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                        emitMarkPromotedWritten(c, pIdx);
                    } else {
                        mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                        emitWriteNonPromotedScore(c, slot, c.layout.scratchInt0);
                        if (ii.captureResult()) {
                            mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                            mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                        }
                    }
                    break;
                }
                emitExprAsInt(c, rhsArg);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt1);
                Label zero = new Label(), done = new Label();
                mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                mv.visitJumpInsn(IFEQ, zero);
                if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                else emitReadScoreSlot(c, slot);
                mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math",
                        name.equals("score.div") ? "floorDiv" : "floorMod", "(II)I", false);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                if (pIdx >= 0) {
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                    emitMarkPromotedWritten(c, pIdx);
                } else {
                    emitWriteNonPromotedScore(c, slot, c.layout.scratchInt0);
                }
                if (ii.captureResult()) {
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(zero);
                if (ii.captureResult()) {
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitLabel(done);
            }
            case "score.swap" -> {
                ScoreSlot slotB = (ScoreSlot) ((Expr.Const) ii.args().get(1)).value();
                int pIdxB = c.lf.promotedIndexOf(slotB);
                if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                else emitReadScoreSlot(c, slot);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0); // oldA

                if (pIdxB >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdxB));
                else emitReadScoreSlot(c, slotB);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt1); // oldB

                if (pIdx >= 0) {
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                    mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                    emitMarkPromotedWritten(c, pIdx);
                } else emitWriteNonPromotedScore(c, slot, c.layout.scratchInt1);

                if (pIdxB >= 0) {
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdxB));
                    emitMarkPromotedWritten(c, pIdxB);
                } else emitWriteNonPromotedScore(c, slotB, c.layout.scratchInt0);

                if (ii.captureResult()) {
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt1); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
            }
        }
    }

    // ---- StoreCommit ----

    private void emitStoreCommit(MethodEmitCtx c, LoweredInst.StoreCommit sc) {
        MethodVisitor mv = c.mv;
        int valLocal = sc.mode() == StoreMode.SUCCESS ? c.layout.lastSuccess : c.layout.lastResult;
        if (sc.promotedIdx() >= 0) {
            mv.visitVarInsn(ILOAD, valLocal);
            mv.visitVarInsn(ISTORE, c.layout.promotedSlot(sc.promotedIdx()));
            emitMarkPromotedWritten(c, sc.promotedIdx());
            return;
        }
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, c.pool.add(sc.sink()), "Ljava/lang/Object;");
        emitConstDynamic(mv, c.pool.add(sc.numericType()), "Ljava/lang/Object;");
        mv.visitLdcInsn(sc.scale());
        mv.visitVarInsn(ILOAD, valLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "commitStoreSink",
                "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;DI)V", false);
    }

    // ---- Branching & Generic Switch (TABLESWITCH / LOOKUPSWITCH) ----

    private void emitCondBranch(MethodEmitCtx c, LoweredInst.CondBranch cb) {
        Label trueLbl = c.blockLabels[cb.trueBlockId()];
        Label falseLbl = c.blockLabels[cb.falseBlockId()];
        if (cb.writeCountToLastResult()) {
            // Terminal `execute if/unless <cond>`: preserve exact entity/items match count!
            emitCondCountOntoStack(c, cb.cond());
            c.mv.visitInsn(DUP);
            c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
            c.mv.visitJumpInsn(IFEQ, falseLbl);
            c.mv.visitInsn(ICONST_1);
            c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
            c.mv.visitJumpInsn(GOTO, trueLbl);
            return;
        }
        emitBranchOnExpr(c, cb.cond(), trueLbl, falseLbl);
    }

    private void emitCondCountOntoStack(MethodEmitCtx c, Expr cond) {
        if (cond instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
            Label isZero = new Label(), done = new Label();
            emitCondCountOntoStack(c, u.operand());
            c.mv.visitJumpInsn(IFEQ, isZero);
            c.mv.visitInsn(ICONST_0); c.mv.visitJumpInsn(GOTO, done);
            c.mv.visitLabel(isZero);
            c.mv.visitInsn(ICONST_1);
            c.mv.visitLabel(done);
            return;
        }
        if (cond instanceof Expr.Query q && q.type() == ValueType.INT) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            return;
        }
        Label t = new Label(), f = new Label(), done = new Label();
        emitBranchOnExpr(c, cond, t, f);
        c.mv.visitLabel(t); c.mv.visitInsn(ICONST_1); c.mv.visitJumpInsn(GOTO, done);
        c.mv.visitLabel(f); c.mv.visitInsn(ICONST_0);
        c.mv.visitLabel(done);
    }

    private void emitBranchOnExpr(MethodEmitCtx c, Expr expr, Label onTrue, Label onFalse) {
        MethodVisitor mv = c.mv;
        switch (expr) {
            case Expr.Const con -> mv.visitJumpInsn(GOTO, con.asBool() ? onTrue : onFalse);
            case Expr.Unary u when u.op() == Expr.UnaryOp.NOT -> emitBranchOnExpr(c, u.operand(), onFalse, onTrue);
            case Expr.Unary u when u.op() == Expr.UnaryOp.NOT_NULL -> {
                emitExprToType(c, u.operand(), ValueType.OBJECT);
                mv.visitJumpInsn(IFNONNULL, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case Expr.Unary u when u.op() == Expr.UnaryOp.IS_NULL -> {
                emitExprToType(c, u.operand(), ValueType.OBJECT);
                mv.visitJumpInsn(IFNULL, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case Expr.Binary b when b.op() == Expr.BinaryOp.AND -> {
                Label next = new Label();
                emitBranchOnExpr(c, b.lhs(), next, onFalse);
                mv.visitLabel(next);
                emitBranchOnExpr(c, b.rhs(), onTrue, onFalse);
            }
            case Expr.Binary b when b.op() == Expr.BinaryOp.OR -> {
                Label next = new Label();
                emitBranchOnExpr(c, b.lhs(), onTrue, next);
                mv.visitLabel(next);
                emitBranchOnExpr(c, b.rhs(), onTrue, onFalse);
            }
            case Expr.Binary b when b.op().isComparison() -> {
                if (b.lhs().type() == ValueType.STRING || b.rhs().type() == ValueType.STRING) {
                    emitExprAsString(c, b.lhs());
                    emitExprAsString(c, b.rhs());
                    mv.visitMethodInsn(INVOKESTATIC, "java/util/Objects", "equals", "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                    mv.visitJumpInsn(b.op() == Expr.BinaryOp.EQ ? IFNE : IFEQ, onTrue);
                    mv.visitJumpInsn(GOTO, onFalse);
                // === PREDICATE IR V2 ===
                } else if (b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                    emitExprAsDouble(c, b.lhs());
                    emitExprAsDouble(c, b.rhs());
                    mv.visitInsn((b.op() == Expr.BinaryOp.LT || b.op() == Expr.BinaryOp.LE) ? DCMPG : DCMPL);
                    mv.visitJumpInsn(switch (b.op()) {
                        case EQ -> IFEQ;
                        case NE -> IFNE;
                        case LT -> IFLT;
                        case LE -> IFLE;
                        case GT -> IFGT;
                        case GE -> IFGE;
                        default -> IFEQ;
                    }, onTrue);
                    mv.visitJumpInsn(GOTO, onFalse);
                } else if (b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                    emitExprAsFloat(c, b.lhs());
                    emitExprAsFloat(c, b.rhs());
                    mv.visitInsn((b.op() == Expr.BinaryOp.LT || b.op() == Expr.BinaryOp.LE) ? FCMPG : FCMPL);
                    mv.visitJumpInsn(switch (b.op()) {
                        case EQ -> IFEQ;
                        case NE -> IFNE;
                        case LT -> IFLT;
                        case LE -> IFLE;
                        case GT -> IFGT;
                        case GE -> IFGE;
                        default -> IFEQ;
                    }, onTrue);
                    mv.visitJumpInsn(GOTO, onFalse);
                } else {
                    emitExprAsInt(c, b.lhs());
                    emitExprAsInt(c, b.rhs());
                    int op = switch (b.op()) {
                        case EQ -> IF_ICMPEQ;
                        case NE -> IF_ICMPNE;
                        case LT -> IF_ICMPLT;
                        case LE -> IF_ICMPLE;
                        case GT -> IF_ICMPGT;
                        case GE -> IF_ICMPGE;
                        default -> IF_ICMPEQ;
                    };
                    mv.visitJumpInsn(op, onTrue);
                    mv.visitJumpInsn(GOTO, onFalse);
                }
            }
            case Expr.InRange ir -> {
                Integer min = ir.range().min();
                Integer max = ir.range().max();
                if (min == null && max == null) {
                    emitExprAsInt(c, ir.value());
                    mv.visitInsn(POP);
                    mv.visitJumpInsn(GOTO, onTrue);
                } else if (min != null && min.equals(max)) {
                    emitExprAsInt(c, ir.value());
                    pushInt(mv, min);
                    mv.visitJumpInsn(IF_ICMPEQ, onTrue);
                    mv.visitJumpInsn(GOTO, onFalse);
                } else if (min == null) {
                    emitExprAsInt(c, ir.value());
                    pushInt(mv, max);
                    mv.visitJumpInsn(IF_ICMPGT, onFalse);
                    mv.visitJumpInsn(GOTO, onTrue);
                } else if (max == null) {
                    emitExprAsInt(c, ir.value());
                    pushInt(mv, min);
                    mv.visitJumpInsn(IF_ICMPLT, onFalse);
                    mv.visitJumpInsn(GOTO, onTrue);
                } else {
                    emitExprAsInt(c, ir.value());
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    pushInt(mv, min);
                    mv.visitJumpInsn(IF_ICMPLT, onFalse);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    pushInt(mv, max);
                    mv.visitJumpInsn(IF_ICMPGT, onFalse);
                    mv.visitJumpInsn(GOTO, onTrue);
                }
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc) {
                    int pIdx = c.lf.promotedIndexOf(sc.slot());
                    if (pIdx >= 0) {
                        mv.visitVarInsn(LLOAD, c.layout.presentMask);
                        mv.visitLdcInsn(1L << pIdx);
                        mv.visitInsn(LAND);
                        mv.visitInsn(LCONST_0);
                        mv.visitInsn(LCMP);
                        mv.visitJumpInsn(IFNE, onTrue);
                        mv.visitJumpInsn(GOTO, onFalse);
                        return;
                    }
                }
                emitHasStateOntoStack(c, hs.loc());
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case Expr.Query q -> {
                emitGenericOpDescCall(c, q.desc(), q.args());
                mv.visitJumpInsn(q.type() == ValueType.INT ? IFGT : IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            default -> {
                emitExprAsBool(c, expr);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
        }
    }

    private void emitSwitchInst(MethodEmitCtx c, LoweredInst.SwitchInst sw) {
        MethodVisitor mv = c.mv;
        Label defaultLbl = c.blockLabels[sw.defaultBlockId()];
        int[] keys = sw.keys();
        if (keys.length == 0) {
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }
        emitExprAsInt(c, sw.scrutinee());

        Label[] caseLbls = new Label[keys.length];
        for (int i = 0; i < keys.length; i++) caseLbls[i] = c.blockLabels[sw.targetBlockIds()[i]];

        int min = keys[0];
        int max = keys[keys.length - 1];
        long span = (long) max - (long) min + 1L;
        if (span > 0 && span <= (long) keys.length * 2L && span <= 4096L) {
            Label[] table = new Label[(int) span];
            Arrays.fill(table, defaultLbl);
            for (int i = 0; i < keys.length; i++) table[keys[i] - min] = caseLbls[i];
            mv.visitTableSwitchInsn(min, max, defaultLbl, table);
        } else {
            mv.visitLookupSwitchInsn(defaultLbl, keys, caseLbls);
        }
    }

    // ---- ForEachEntity Loops ----

    private void emitForkLoopBegin(MethodEmitCtx c, LoweredInst.ForkLoopBegin flb) {
        MethodVisitor mv = c.mv;
        int base = c.layout.forkLoopBase(flb.loopId());
        int listSlot = base, idxSlot = base + 1, sizeSlot = base + 2;

        if (flb.relation() != null) {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(mv, c.pool.add(flb.relation()), "Ljava/lang/Object;");
            mv.visitInsn(flb.snapshotRequired() ? ICONST_1 : ICONST_0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resolveEntityRelation",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;Z)Ljava/util/List;", false);
        } else {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(mv, c.pool.add(flb.selector()), "Ljava/lang/Object;");
            mv.visitInsn(flb.snapshotRequired() ? ICONST_1 : ICONST_0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "selectEntities",
                    "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Z)Ljava/util/List;", false);
        }
        mv.visitInsn(DUP);
        mv.visitVarInsn(ASTORE, listSlot);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "size", "()I", true);
        mv.visitInsn(DUP);
        mv.visitVarInsn(ISTORE, sizeSlot);
        mv.visitJumpInsn(IFEQ, c.blockLabels[flb.emptyBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingForks", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[flb.exitBlockId()]);

        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, idxSlot);
        emitLoadForkElement(c, listSlot, idxSlot, flb.elemLocal());
        mv.visitJumpInsn(GOTO, c.blockLabels[flb.bodyBlockId()]);
    }

    private void emitForkLoopNext(MethodEmitCtx c, LoweredInst.ForkLoopNext fln) {
        MethodVisitor mv = c.mv;
        int base = c.layout.forkLoopBase(fln.loopId());
        int listSlot = base, idxSlot = base + 1, sizeSlot = base + 2;
        String st = abi.execStateInternalName();

        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
        mv.visitJumpInsn(IFNE, c.blockLabels[fln.exitBlockId()]);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[fln.exitBlockId()]);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "remainingForks", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[fln.exitBlockId()]);

        mv.visitIincInsn(idxSlot, 1);
        mv.visitVarInsn(ILOAD, idxSlot);
        mv.visitVarInsn(ILOAD, sizeSlot);
        mv.visitJumpInsn(IF_ICMPGE, c.blockLabels[fln.exitBlockId()]);

        emitLoadForkElement(c, listSlot, idxSlot, fln.elemLocal());
        mv.visitJumpInsn(GOTO, c.blockLabels[fln.bodyBlockId()]);
    }

    private void emitLoadForkElement(MethodEmitCtx c, int listSlot, int idxSlot, int elemLocal) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingForks", "I");
        mv.visitInsn(ICONST_1); mv.visitInsn(ISUB);
        mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "remainingForks", "I");

        mv.visitVarInsn(ALOAD, listSlot);
        mv.visitVarInsn(ILOAD, idxSlot);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true);
        if (!abi.entityInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
        }
        mv.visitVarInsn(ASTORE, c.layout.irLocals.get(elemLocal).jvmSlot());
    }

    // ---- Unified Inter-Function / #Tag / Macro Calls via INVOKEDYNAMIC ----

    private void emitCall(MethodEmitCtx c, LoweredInst.CallInst ci) {
        MethodVisitor mv = c.mv;
        emitClearStateReturn(c);

        switch (ci.target()) {
            case Callee.Direct d -> {
                MutableCallSite mcs = c.resolver.resolveDirectCallSite(d.target());
                int csCid = c.pool.addUnique(mcs);
                pushMethodParams(mv, false);
                mv.visitInvokeDynamicInsn("call_" + sanitizeName(d.target().path()), abi.plainMethodDesc(), CALLSITE_BSM, csCid);
            }
            case Callee.Tag t -> {
                MutableCallSite mcs = c.resolver.resolveTagCallSite(t.tagId());
                int csCid = c.pool.addUnique(mcs);
                pushMethodParams(mv, false);
                mv.visitInvokeDynamicInsn("tag_" + sanitizeName(t.tagId().path()), abi.plainMethodDesc(), CALLSITE_BSM, csCid);
            }
            case Callee.ParamMacro pm -> {
                MutableCallSite mcs = c.resolver.resolveMacroCallSite(pm.target());
                int csCid = c.pool.addUnique(mcs);
                if (ci.prepackedStaticMacroArgs() != null) {
                    int staticCid = c.pool.addUnique(ci.prepackedStaticMacroArgs());
                    pushMethodParams(mv, false);
                    emitConstDynamic(mv, staticCid, "[Ljava/lang/Object;");
                    mv.visitInvokeDynamicInsn("macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), CALLSITE_BSM, csCid);
                } else {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
                    emitConstDynamic(mv, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
                    emitMacroArgsOrNull(c);
                    emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "extractMacroArgs",
                            "(" + abi.levelDesc() + abi.entityDesc()
                                    + "DDDLjava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)[Ljava/lang/Object;", false);
                    mv.visitVarInsn(ASTORE, c.layout.scratchRef0);

                    pushMethodParams(mv, false);
                    mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
                    mv.visitTypeInsn(CHECKCAST, "[Ljava/lang/Object;");
                    mv.visitInvokeDynamicInsn("macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), CALLSITE_BSM, csCid);
                }
            }
            case Callee.DynamicMacro dm -> {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitVarInsn(ALOAD, L_LEVEL);
                emitConstDynamic(mv, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
                emitMacroArgsOrNull(c);
                emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeDynamicMacro",
                        "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
            }
            case Callee.TagMacro tm -> {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitVarInsn(ALOAD, L_LEVEL);
                emitConstDynamic(mv, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
                emitMacroArgsOrNull(c);
                emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeTagMacro",
                        "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
            }
        }
        if (!ci.captureResult()) emitClearStateReturn(c);
    }

    private void emitBranchIfCalleeReturned(MethodEmitCtx c, LoweredInst.BranchIfCalleeReturned br) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
        mv.visitJumpInsn(IFEQ, c.blockLabels[br.noReturnBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "returnSuccess", "Z");
        mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "returnValue", "I");
        mv.visitVarInsn(ISTORE, c.layout.lastResult);
        emitClearStateReturn(c);
        mv.visitJumpInsn(GOTO, c.blockLabels[br.returnedBlockId()]);
    }

    private void emitReturnInst(MethodEmitCtx c, LoweredInst.ReturnInst ri) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();

        if (ri.nonPropLoopId() >= 0) {
            int iterFlagSlot = c.layout.loopIterFlag(ri.nonPropLoopId());
            Label doOuterReturn = new Label();
            mv.visitVarInsn(ILOAD, iterFlagSlot);
            mv.visitJumpInsn(IFEQ, doOuterReturn);
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_0); mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(GOTO, c.blockLabels[ri.exitBlockId()]);
            mv.visitLabel(doOuterReturn);
        }

        mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_1); mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");

        if (ri.fromLastResult()) {
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, c.layout.lastSuccess); mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, c.layout.lastResult); mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        } else if (ri.isFail()) {
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_0); mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_0); mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        } else {
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_1); mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); emitExprAsInt(c, ri.value()); mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        }
        mv.visitJumpInsn(GOTO, c.blockLabels[ri.exitBlockId()]);
    }

    // ---- Unified Unboxed Expression Emitters ----

    private void emitExprToType(MethodEmitCtx c, Expr expr, ValueType targetType) {
        switch (targetType) {
            case INT -> emitExprAsInt(c, expr);
            case DOUBLE -> emitExprAsDouble(c, expr);
            case FLOAT -> emitExprAsFloat(c, expr);
            case BOOL -> emitExprAsBool(c, expr);
            case STRING -> emitExprAsString(c, expr);
            case ENTITY -> emitExprAsEntity(c, expr);
            default -> emitExprAsObject(c, expr);
        }
    }

    private void emitExprAsInt(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr == null) { mv.visitInsn(ICONST_0); return; }
        switch (expr) {
            case Expr.Const con -> pushInt(mv, con.asInt());
            case Expr.MacroArg ma -> {
                emitMacroArgsOrNull(c);
                pushInt(mv, c.lf.paramIndex(ma.paramName()));
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsInt", "([Ljava/lang/Object;I)I", false);
            }
            case Expr.Load ld -> emitLoadAsInt(c, ld.loc());
            case Expr.HasState hs -> emitHasStateOntoStack(c, hs.loc());
            case Expr.Unary u -> {
                switch (u.op()) {
                    case NEG -> { emitExprAsInt(c, u.operand()); mv.visitInsn(INEG); }
                    case TO_INT -> {
                        if (u.operand().type() == ValueType.DOUBLE) { emitExprAsDouble(c, u.operand()); mv.visitInsn(D2I); }
                        else if (u.operand().type() == ValueType.FLOAT) { emitExprAsFloat(c, u.operand()); mv.visitInsn(F2I); }
                        else emitExprAsInt(c, u.operand());
                    }
                    default -> emitExprAsBool(c, expr);
                }
            }
            case Expr.Binary b -> {
                if (b.op().isComparison() || b.op().isLogical()) {
                    emitExprAsBool(c, b);
                } else {
                    emitExprAsInt(c, b.lhs());
                    emitExprAsInt(c, b.rhs());
                    switch (b.op()) {
                        case ADD -> mv.visitInsn(IADD);
                        case SUB -> mv.visitInsn(ISUB);
                        case MUL -> mv.visitInsn(IMUL);
                        case FLOOR_DIV -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floorDiv", "(II)I", false);
                        case FLOOR_MOD -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floorMod", "(II)I", false);
                        case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
                        case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
                        case BIT_AND -> mv.visitInsn(IAND);
                        case BIT_OR -> mv.visitInsn(IOR);
                        default -> mv.visitInsn(IADD);
                    }
                }
            }
            case Expr.Query q -> emitGenericOpDescCall(c, q.desc(), q.args());
            default -> emitExprAsBool(c, expr);
        }
    }

    private void emitExprAsDouble(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr == null) { mv.visitInsn(DCONST_0); return; }
        switch (expr) {
            case Expr.Const con -> mv.visitLdcInsn(con.asDouble());
            case Expr.MacroArg ma -> {
                emitMacroArgsOrNull(c);
                pushInt(mv, c.lf.paramIndex(ma.paramName()));
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsDouble", "([Ljava/lang/Object;I)D", false);
            }
            case Expr.Load ld -> emitLoadAsDouble(c, ld.loc());
            case Expr.Unary u -> {
                switch (u.op()) {
                    case NEG -> { emitExprAsDouble(c, u.operand()); mv.visitInsn(DNEG); }
                    case FLOOR -> {
                        emitExprAsDouble(c, u.operand());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floor", "(D)D", false);
                    }
                    case SCALE -> {
                        emitExprAsDouble(c, u.operand());
                        mv.visitLdcInsn(u.factor());
                        mv.visitInsn(DMUL);
                    }
                    case TO_DOUBLE -> {
                        if (u.operand().type() == ValueType.INT) { emitExprAsInt(c, u.operand()); mv.visitInsn(I2D); }
                        else if (u.operand().type() == ValueType.FLOAT) { emitExprAsFloat(c, u.operand()); mv.visitInsn(F2D); }
                        else emitExprAsDouble(c, u.operand());
                    }
                    default -> { emitExprAsDouble(c, u.operand()); }
                }
            }
            case Expr.Binary b -> {
                emitExprAsDouble(c, b.lhs());
                emitExprAsDouble(c, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(DADD);
                    case SUB -> mv.visitInsn(DSUB);
                    case MUL -> mv.visitInsn(DMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(DD)D", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(DD)D", false);
                    default -> mv.visitInsn(DADD);
                }
            }
            case Expr.LocalDir ld -> emitLocalDirComponent(c, ld);
            case Expr.Query q -> emitGenericOpDescCall(c, q.desc(), q.args());
            default -> { emitExprAsInt(c, expr); mv.visitInsn(I2D); }
        }
    }

    /**
     * Emits pure exact Minecraft local-coordinate delta component matching {@link CoordExpr#computeLocalDelta}
     * bit-for-bit using JVM {@code Math.cos}/{@code Math.sin} intrinsics.
     * Generic {@code LicmPass} automatically hoists this out of rotation-invariant loops!
     */
    private void emitLocalDirComponent(MethodEmitCtx c, Expr.LocalDir ld) {
        MethodVisitor mv = c.mv;
        double deg2rad = Math.PI / 180.0;
        boolean pureForward = ld.lx() instanceof Expr.Const cx && cx.asDouble() == 0.0
                && ld.ly() instanceof Expr.Const cy && cy.asDouble() == 0.0;
        if (pureForward) {
            if (ld.axis() == 1) {
                // dy = ((double)(float)Math.sin(-pitch * deg2rad)) * lz
                emitExprAsFloat(c, ld.pitch());
                mv.visitInsn(FNEG); mv.visitInsn(F2D); mv.visitLdcInsn(deg2rad); mv.visitInsn(DMUL);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "sin", "(D)D", false);
                mv.visitInsn(D2F); mv.visitInsn(F2D);
                emitExprAsDouble(c, ld.lz()); mv.visitInsn(DMUL);
                return;
            }
            // axis 0: ((double)(cos((yaw+90)*deg2rad) * cos(-pitch*deg2rad))) * lz
            // axis 2: ((double)(sin((yaw+90)*deg2rad) * cos(-pitch*deg2rad))) * lz
            emitExprAsFloat(c, ld.yaw());
            mv.visitLdcInsn(90.0f); mv.visitInsn(FADD); mv.visitInsn(F2D); mv.visitLdcInsn(deg2rad); mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", ld.axis() == 0 ? "cos" : "sin", "(D)D", false);
            mv.visitInsn(D2F);
            emitExprAsFloat(c, ld.pitch());
            mv.visitInsn(FNEG); mv.visitInsn(F2D); mv.visitLdcInsn(deg2rad); mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "cos", "(D)D", false);
            mv.visitInsn(D2F);
            mv.visitInsn(FMUL);
            mv.visitInsn(F2D);
            emitExprAsDouble(c, ld.lz());
            mv.visitInsn(DMUL);
            return;
        }
        emitExprAsFloat(c, ld.yaw());
        emitExprAsFloat(c, ld.pitch());
        emitExprAsDouble(c, ld.lx());
        emitExprAsDouble(c, ld.ly());
        emitExprAsDouble(c, ld.lz());
        mv.visitMethodInsn(INVOKESTATIC, Type.getInternalName(CoordExpr.class), "computeLocalDelta", "(FFDDD)[D", false);
        pushInt(mv, ld.axis());
        mv.visitInsn(DALOAD);
    }

    private void emitExprAsFloat(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr == null) { mv.visitInsn(FCONST_0); return; }
        switch (expr) {
            case Expr.Const con -> mv.visitLdcInsn(con.asFloat());
            case Expr.MacroArg ma -> {
                emitMacroArgsOrNull(c);
                pushInt(mv, c.lf.paramIndex(ma.paramName()));
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsFloat", "([Ljava/lang/Object;I)F", false);
            }
            case Expr.Load ld -> emitLoadAsFloat(c, ld.loc());
            case Expr.Unary u when u.op() == Expr.UnaryOp.NEG -> { emitExprAsFloat(c, u.operand()); mv.visitInsn(FNEG); }
            case Expr.Unary u when u.op() == Expr.UnaryOp.TO_FLOAT -> {
                if (u.operand().type() == ValueType.DOUBLE) { emitExprAsDouble(c, u.operand()); mv.visitInsn(D2F); }
                else if (u.operand().type() == ValueType.INT) { emitExprAsInt(c, u.operand()); mv.visitInsn(I2F); }
                else emitExprAsFloat(c, u.operand());
            }
            case Expr.Binary b -> {
                emitExprAsFloat(c, b.lhs());
                emitExprAsFloat(c, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(FADD);
                    case SUB -> mv.visitInsn(FSUB);
                    case MUL -> mv.visitInsn(FMUL);
                    default -> mv.visitInsn(FADD);
                }
            }
            case Expr.Query q -> {
                emitGenericOpDescCall(c, q.desc(), q.args());
                if (q.type() == ValueType.DOUBLE) mv.visitInsn(D2F);
                else if (q.type() == ValueType.INT) mv.visitInsn(I2F);
            }
            default -> { emitExprAsDouble(c, expr); mv.visitInsn(D2F); }
        }
    }

    private void emitExprAsBool(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr instanceof Expr.Const con) { mv.visitInsn(con.asBool() ? ICONST_1 : ICONST_0); return; }
        if (expr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l) {
            mv.visitVarInsn(ILOAD, c.layout.irLocals.get(l.id()).jvmSlot());
            return;
        }
        Label t = new Label(), f = new Label(), done = new Label();
        emitBranchOnExpr(c, expr, t, f);
        mv.visitLabel(t); mv.visitInsn(ICONST_1); mv.visitJumpInsn(GOTO, done);
        mv.visitLabel(f); mv.visitInsn(ICONST_0);
        mv.visitLabel(done);
    }

    private void emitExprAsString(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr instanceof Expr.Const con) {
            emitConstDynamic(mv, c.pool.add(String.valueOf(con.value())), "Ljava/lang/String;");
            return;
        }
        if (expr instanceof Expr.MacroArg ma) {
            emitMacroArgsOrNull(c);
            pushInt(mv, c.lf.paramIndex(ma.paramName()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsString", "([Ljava/lang/Object;I)Ljava/lang/String;", false);
            return;
        }
        if (expr instanceof Expr.Load ld) {
            if (ld.loc().equals(StateLoc.CTX_DIM)) { mv.visitVarInsn(ALOAD, L_DIM); return; }
            if (ld.loc() instanceof StateLoc.Local l) {
                mv.visitVarInsn(ALOAD, c.layout.irLocals.get(l.id()).jvmSlot());
                mv.visitTypeInsn(CHECKCAST, "java/lang/String");
                return;
            }
        }
        emitExprAsObject(c, expr);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
    }

    private void emitExprAsEntity(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr instanceof Expr.Load ld) {
            if (ld.loc().equals(StateLoc.CTX_EXECUTOR)) { mv.visitVarInsn(ALOAD, L_EXECUTOR); return; }
            if (ld.loc() instanceof StateLoc.Local l) {
                mv.visitVarInsn(ALOAD, c.layout.irLocals.get(l.id()).jvmSlot());
                if (!abi.entityInternalName().equals("java/lang/Object")) {
                    mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
                }
                return;
            }
        }
        mv.visitInsn(ACONST_NULL);
    }

    private void emitExprAsObject(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr instanceof Expr.Load ld) {
            if (ld.loc().equals(StateLoc.CTX_EXECUTOR)) { mv.visitVarInsn(ALOAD, L_EXECUTOR); return; }
            if (ld.loc().equals(StateLoc.CTX_DIM)) { mv.visitVarInsn(ALOAD, L_DIM); return; }
            if (ld.loc() instanceof StateLoc.Local l) {
                LocalSlotInfo info = c.layout.irLocals.get(l.id());
                if (info.type() == ValueType.INT || info.type() == ValueType.BOOL) {
                    mv.visitVarInsn(ILOAD, info.jvmSlot());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                } else if (info.type() == ValueType.DOUBLE) {
                    mv.visitVarInsn(DLOAD, info.jvmSlot());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                } else if (info.type() == ValueType.FLOAT) {
                    mv.visitVarInsn(FLOAD, info.jvmSlot());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                } else {
                    mv.visitVarInsn(ALOAD, info.jvmSlot());
                }
                return;
            }
        }
        if (expr instanceof Expr.Const con) {
            emitConstDynamic(mv, c.pool.add(con.value()), "Ljava/lang/Object;");
            return;
        }
        if (expr instanceof Expr.MacroArg ma) {
            emitMacroArgsOrNull(c);
            pushInt(mv, c.lf.paramIndex(ma.paramName()));
            mv.visitInsn(AALOAD);
            return;
        }
        mv.visitInsn(ACONST_NULL);
    }

    // ---- StateLoc Load & HasState Helpers ----

    private void emitLoadAsInt(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        switch (loc) {
            case StateLoc.Local l -> mv.visitVarInsn(ILOAD, c.layout.irLocals.get(l.id()).jvmSlot());
            case StateLoc.Ctx ctx -> {
                if (ctx.slot() == StateLoc.CtxSlot.ANCHOR || ctx.slot() == StateLoc.CtxSlot.FLAGS) {
                    mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitInsn(ICONST_1); mv.visitInsn(IAND);
                } else mv.visitInsn(ICONST_0);
            }
            case StateLoc.Score sc -> {
                int pIdx = c.lf.promotedIndexOf(sc.slot());
                if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                else emitReadScoreSlot(c, sc.slot());
            }
            default -> mv.visitInsn(ICONST_0);
        }
    }

    private void emitLoadAsDouble(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        switch (loc) {
            case StateLoc.Local l -> {
                LocalSlotInfo info = c.layout.irLocals.get(l.id());
                if (info.type() == ValueType.DOUBLE) mv.visitVarInsn(DLOAD, info.jvmSlot());
                else if (info.type() == ValueType.FLOAT) { mv.visitVarInsn(FLOAD, info.jvmSlot()); mv.visitInsn(F2D); }
                else { mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitInsn(I2D); }
            }
            case StateLoc.Ctx ctx -> {
                switch (ctx.slot()) {
                    case X -> mv.visitVarInsn(DLOAD, L_X);
                    case Y -> mv.visitVarInsn(DLOAD, L_Y);
                    case Z -> mv.visitVarInsn(DLOAD, L_Z);
                    default -> mv.visitInsn(DCONST_0);
                }
            }
            case StateLoc.EntityField ef -> {
                emitPushDirectEntityRef(c, ef.entity());
                String getter = switch (ef.field()) {
                    case POS_X -> "getEntityX";
                    case POS_Y -> "getEntityY";
                    case POS_Z -> "getEntityZ";
                    default -> null;
                };
                if (getter != null) {
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), getter, "(" + abi.entityDesc() + ")D", false);
                } else {
                    mv.visitInsn(POP); mv.visitInsn(DCONST_0);
                }
            }
            case StateLoc.Score sc -> { emitLoadAsInt(c, sc); mv.visitInsn(I2D); }
            default -> mv.visitInsn(DCONST_0);
        }
    }

    private void emitLoadAsFloat(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        switch (loc) {
            case StateLoc.Local l -> {
                LocalSlotInfo info = c.layout.irLocals.get(l.id());
                if (info.type() == ValueType.FLOAT) mv.visitVarInsn(FLOAD, info.jvmSlot());
                else if (info.type() == ValueType.DOUBLE) { mv.visitVarInsn(DLOAD, info.jvmSlot()); mv.visitInsn(D2F); }
                else { mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitInsn(I2F); }
            }
            case StateLoc.Ctx ctx -> {
                switch (ctx.slot()) {
                    case YAW -> mv.visitVarInsn(FLOAD, L_YAW);
                    case PITCH -> mv.visitVarInsn(FLOAD, L_PITCH);
                    default -> mv.visitInsn(FCONST_0);
                }
            }
            case StateLoc.EntityField ef -> {
                emitPushDirectEntityRef(c, ef.entity());
                String getter = ef.field() == EntityFieldId.ROT_YAW ? "getEntityYaw" : "getEntityPitch";
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), getter, "(" + abi.entityDesc() + ")F", false);
            }
            default -> mv.visitInsn(FCONST_0);
        }
    }

    private void emitHasStateOntoStack(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        switch (loc) {
            case StateLoc.Score sc -> {
                int pIdx = c.lf.promotedIndexOf(sc.slot());
                if (pIdx >= 0) {
                    Label yes = new Label(), done = new Label();
                    mv.visitVarInsn(LLOAD, c.layout.presentMask);
                    mv.visitLdcInsn(1L << pIdx); mv.visitInsn(LAND); mv.visitInsn(LCONST_0); mv.visitInsn(LCMP);
                    mv.visitJumpInsn(IFNE, yes);
                    mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                    mv.visitLabel(yes); mv.visitInsn(ICONST_1);
                    mv.visitLabel(done);
                } else {
                    emitHasScoreSlot(c, sc.slot());
                }
            }
            case StateLoc.Storage st -> {
                mv.visitVarInsn(ALOAD, L_LEVEL);
                emitConstDynamic(mv, c.pool.add(st.ns()), "Ljava/lang/Object;");
                emitConstDynamic(mv, c.pool.add(st.path()), "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "storageExists",
                        "(" + abi.levelDesc() + "Ljava/lang/Object;Ljava/lang/Object;)Z", false);
            }
            case StateLoc.EntityPath ep -> {
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
                emitConstDynamic(mv, c.pool.add(ep.entity()), "Ljava/lang/Object;");
                emitConstDynamic(mv, c.pool.add(ep.path()), "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "entityDataExists",
                        "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;)Z", false);
            }
            default -> mv.visitInsn(ICONST_1);
        }
    }

    private void emitHasScoreSlot(MethodEmitCtx c, ScoreSlot slot) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.Named n) {
            emitConstDynamic(c.mv, c.pool.add(n.name()), "Ljava/lang/String;");
            emitConstDynamic(c.mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z", false);
        } else {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(c.mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)Z", false);
        }
    }

    private void emitReadScoreSlot(MethodEmitCtx c, ScoreSlot slot) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.Named n) {
            emitConstDynamic(c.mv, c.pool.add(n.name()), "Ljava/lang/String;");
            emitConstDynamic(c.mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
        } else {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(c.mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
        }
    }

    private void emitWriteNonPromotedScore(MethodEmitCtx c, ScoreSlot slot, int valueLocal) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.SelfEntity) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(c.mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            c.mv.visitVarInsn(ILOAD, valueLocal);
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;I)V", false);
        } else {
            emitConstDynamic(c.mv, c.pool.add(((ScoreHolder.Named) slot.holder()).name()), "Ljava/lang/String;");
            emitConstDynamic(c.mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            c.mv.visitVarInsn(ILOAD, valueLocal);
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)V", false);
        }
    }

    private static void emitStoreLocal(MethodVisitor mv, LocalSlotInfo info) {
        switch (info.type()) {
            case INT, BOOL -> mv.visitVarInsn(ISTORE, info.jvmSlot());
            case DOUBLE -> mv.visitVarInsn(DSTORE, info.jvmSlot());
            case FLOAT -> mv.visitVarInsn(FSTORE, info.jvmSlot());
            default -> mv.visitVarInsn(ASTORE, info.jvmSlot());
        }
    }

    // ---- Utility & Local Liveness Helpers ----

    private static void collectLocLocals(StateLoc loc, Set<Integer> out) {
        if (loc instanceof StateLoc.EntityField ef && ef.entity() instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
        else if (loc instanceof StateLoc.EntityTag et && et.entity() instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
        else if (loc instanceof StateLoc.EntityPath ep && ep.entity() instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
    }

    private static void collectExprLocals(Expr e, Set<Integer> out) {
        if (e == null) return;
        switch (e) {
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Local l) out.add(l.id());
                else collectLocLocals(ld.loc(), out);
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Local l) out.add(l.id());
                else collectLocLocals(hs.loc(), out);
            }
            case Expr.Const con -> { if (con.value() instanceof EntityRef.EntityLocal el) out.add(el.localIndex()); }
            case Expr.Unary u -> collectExprLocals(u.operand(), out);
            case Expr.Binary b -> { collectExprLocals(b.lhs(), out); collectExprLocals(b.rhs(), out); }
            case Expr.InRange ir -> collectExprLocals(ir.value(), out);
            case Expr.LocalDir ld -> {
                collectExprLocals(ld.yaw(), out); collectExprLocals(ld.pitch(), out);
                collectExprLocals(ld.lx(), out); collectExprLocals(ld.ly(), out); collectExprLocals(ld.lz(), out);
            }
            case Expr.Vec3 v -> { collectExprLocals(v.x(), out); collectExprLocals(v.y(), out); collectExprLocals(v.z(), out); }
            case Expr.NbtTemplate nt -> collectNbtExprLocals(nt.template(), out);
            case Expr.Query q -> { for (Expr a : q.args()) collectExprLocals(a, out); }
            default -> {}
        }
    }

    private static void collectNbtExprLocals(NbtValueExpr expr, Set<Integer> out) {
        if (expr == null) return;
        switch (expr) {
            case NbtValueExpr.FromEntity fe -> {
                if (fe.target() instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                for (NbtValueExpr v : c.entries().values()) collectNbtExprLocals(v, out);
            }
            case NbtValueExpr.MacroTemplateList l -> {
                for (NbtValueExpr v : l.elements()) collectNbtExprLocals(v, out);
            }
            default -> {}
        }
    }

    private void emitClearStateReturn(MethodEmitCtx c) {
        c.mv.visitVarInsn(ALOAD, L_STATE);
        c.mv.visitInsn(ICONST_0);
        c.mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "hasReturned", "Z");
    }

    private void emitCopyStateLastResultToLocals(MethodEmitCtx c) {
        String st = abi.execStateInternalName();
        c.mv.visitVarInsn(ALOAD, L_STATE); c.mv.visitFieldInsn(GETFIELD, st, "lastSuccess", "Z"); c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
        c.mv.visitVarInsn(ALOAD, L_STATE); c.mv.visitFieldInsn(GETFIELD, st, "lastResult", "I"); c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
    }

    private void emitMacroArgsOrNull(MethodEmitCtx c) {
        if (c.isMacro) c.mv.visitVarInsn(ALOAD, L_MACRO);
        else c.mv.visitInsn(ACONST_NULL);
    }

    private static void emitConstDynamic(MethodVisitor mv, int constId, String descriptor) {
        mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, constId));
    }

    private static void pushMethodParams(MethodVisitor mv, boolean includeMacroArgs) {
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
        mv.visitVarInsn(FLOAD, L_YAW); mv.visitVarInsn(FLOAD, L_PITCH);
        mv.visitVarInsn(ILOAD, L_FLAGS);
        mv.visitVarInsn(ALOAD, L_DIM);
        if (includeMacroArgs) mv.visitVarInsn(ALOAD, L_MACRO);
    }

    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(BIPUSH, v);
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) mv.visitIntInsn(SIPUSH, v);
        else mv.visitLdcInsn(v);
    }

    private static String makeClassName(ResourceId id) {
        return HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "Gen$" + sanitizeName(id.namespace()) + "$" + sanitizeName(id.path())
                + "$" + CLASS_SEQ.getAndIncrement();
    }

    private static String sanitizeName(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            sb.append(Character.isJavaIdentifierPart(ch) ? ch : '_');
        }
        return sb.toString();
    }

    private record LocalSlotInfo(int jvmSlot, ValueType type) {}

    private static final class MethodEmitCtx {
        final MethodVisitor mv;
        final LoweredFunction lf;
        final LocalLayout layout;
        final ConstPool.Builder pool;
        final CallSiteResolver resolver;
        final Label[] blockLabels;
        final boolean isMacro;
        final int paramNamesConstId;

        MethodEmitCtx(MethodVisitor mv, LoweredFunction lf, LocalLayout layout, ConstPool.Builder pool,
                      CallSiteResolver resolver, Label[] blockLabels, boolean isMacro, int paramNamesConstId) {
            this.mv = mv; this.lf = lf; this.layout = layout; this.pool = pool;
            this.resolver = resolver; this.blockLabels = blockLabels;
            this.isMacro = isMacro; this.paramNamesConstId = paramNamesConstId;
        }
    }

    private static final class LocalLayout {
        final int lastSuccess;
        final int lastResult;
        final int dirtyMask;
        final int presentMask;
        final int promotedBase;
        final Map<Integer, LocalSlotInfo> irLocals = new LinkedHashMap<>();
        final int ctxSaveStart;
        final int forkStart;
        final int loopFlagStart;
        final int scratchInt0;
        final int scratchInt1;
        final int scratchRef0;

        LocalLayout(boolean isMacro, LoweredFunction lf) {
            int next = isMacro ? (L_MACRO + 1) : (L_DIM + 1);
            this.lastSuccess = next++;
            this.lastResult = next++;
            this.dirtyMask = next; next += 2;
            this.presentMask = next; next += 2;
            this.promotedBase = next; next += lf.promotedSlots().size();
            for (var e : lf.localTypes().entrySet()) {
                ValueType vt = e.getValue();
                irLocals.put(e.getKey(), new LocalSlotInfo(next, vt));
                next += vt.isWideJvmSlot() ? 2 : 1;
            }
            this.ctxSaveStart = next; next += lf.ctxSaveSlotCount() * 11;
            this.forkStart = next; next += lf.forkLoopCount() * 3;
            this.loopFlagStart = next; next += lf.loopCount();
            this.scratchInt0 = next++;
            this.scratchInt1 = next++;
            this.scratchRef0 = next++;
        }

        int promotedSlot(int idx) { return promotedBase + idx; }
        int ctxSaveBase(int saveSlot) { return ctxSaveStart + saveSlot * 11; }
        int forkLoopBase(int loopId) { return forkStart + loopId * 3; }
        int loopIterFlag(int loopId) { return loopFlagStart + loopId; }
    }

    private static final class SafeClassWriter extends ClassWriter {
        SafeClassWriter() { super(COMPUTE_FRAMES); }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            try { return super.getCommonSuperClass(type1, type2); }
            catch (RuntimeException ex) { return "java/lang/Object"; }
        }
    }
}
