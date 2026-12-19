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
import java.util.Comparator;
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
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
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

        // Single-op function (e.g., giant Switch, guarded Switch, or giant Loop)
        try {
            CompiledArtifact single = compileLowered(full, resolver);
            int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
            if (entrySize <= splitBudgetBytes) {
                return single;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to switch/loop splitting
        }

        if (fn.body().ops().size() == 1) {
            IrOp root = fn.body().ops().get(0);
            SwitchWrapper swWrap = extractSwitchWrapper(root);
            if (swWrap != null) {
                return compileSplitSwitch(fn, swWrap, pack, lowerer, effects, liveness, snapshots, resolver, full);
            }
            if (root instanceof IrOp.Loop loop) {
                CompiledArtifact splitLoop = tryCompileSplitLoop(fn, loop, pack, lowerer, effects, liveness, snapshots, resolver, full);
                if (splitLoop != null) {
                    return splitLoop;
                }
            }
        }
        return compileLowered(full, resolver);
    }

    private record SwitchWrapper(Expr guard, boolean guardCountsQuota, IrOp.Switch sw, int guardLine) {}

    private static SwitchWrapper extractSwitchWrapper(IrOp root) {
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
                Expr combinedGuard = Expr.and(g.cond(), g2.cond());
                return new SwitchWrapper(combinedGuard, g.countsQuota(), sw, g.sourceLine());
            }
        }
        return null;
    }

    // ---- Generic Oversized Switch Range-Partitioned Binary Dispatch ----

    private CompiledArtifact compileSplitSwitch(
            IrFunction fn,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        ConstPool.Builder sharedPool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(fn.sourceFile(), null);

        emitSplitSwitchIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "chunk$sw$",
                methodDesc, isMacro, fn, List.of(), swWrap, pack, lowerer, effects, liveness, snapshots, resolver, sharedPool);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
    }

    private CompiledArtifact compileSplitSwitch(
            IrFunction fn,
            List<IrOp> prologueOps,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        ConstPool.Builder sharedPool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(fn.sourceFile(), null);

        emitSplitSwitchIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "chunk$sw$",
                methodDesc, isMacro, fn, prologueOps, swWrap, pack, lowerer, effects, liveness, snapshots, resolver, sharedPool);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
    }

    /**
     * Emits an oversized {@link IrOp.Switch} (optionally preceded by pure replayable prologue ops and an outer guard)
     * as a binary-search bucket dispatcher inside {@code cw}:
     * <ul>
     *   <li>Evaluates the scrutinee ONCE into a local and passes it to at most ONE bucket helper method</li>
     *   <li>Charges switch quota ONCE in the dispatcher (never duplicated per bucket)</li>
     *   <li>Preserves {@code sw.defaultBody()} for BOTH out-of-range keys AND in-range gap keys</li>
     *   <li>Exclusively dispatches to one bucket so mutating the scrutinee in case A can NEVER fall through to case B</li>
     * </ul>
     */
    private void emitSplitSwitchIntoClass(
            ClassWriter cw,
            int access,
            String className,
            String methodName,
            String helperPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            List<IrOp> prologueOps,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool
    ) {
        IrOp.Switch sw = swWrap.sw();
        List<IrOp.SwitchCase> sortedCases = new ArrayList<>(sw.cases());
        sortedCases.sort(Comparator.comparingInt(IrOp.SwitchCase::key));

        int maxLoc = findMaxLocalIdOp(sw);
        for (IrOp p : prologueOps) maxLoc = Math.max(maxLoc, findMaxLocalIdOp(p));
        int scrutParamLocalId = maxLoc + 1;
        int matchedFlagLocalId = maxLoc + 2;

        List<List<IrOp.SwitchCase>> buckets = new ArrayList<>();
        int initSize = Math.max(1, Math.min(48, sortedCases.size() / 2));
        for (int i = 0; i < sortedCases.size(); i += initSize) {
            buckets.add(sortedCases.subList(i, Math.min(sortedCases.size(), i + initSize)));
        }

        String bucketDesc = methodDesc.substring(0, methodDesc.length() - 2) + "I)Z";
        List<LoweredFunction> loweredBuckets = new ArrayList<>();
        List<int[]> bucketRanges = new ArrayList<>();
        for (int b = 0; b < buckets.size(); b++) {
            List<IrOp.SwitchCase> slice = buckets.get(b);
            LoweredFunction lf = lowerSwitchBucket(fn, prologueOps, sw.sourceLine(), slice,
                    scrutParamLocalId, matchedFlagLocalId, pack, lowerer, effects, liveness, snapshots);
            if (slice.size() > 1) {
                boolean oversized;
                try {
                    int sz = probeHelperBytecodeSize(bucketDesc, isMacro, lf, resolver, scrutParamLocalId, matchedFlagLocalId);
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

        List<String> bucketNames = new ArrayList<>(loweredBuckets.size());
        for (int i = 0; i < loweredBuckets.size(); i++) {
            String name = helperPrefix + i;
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, name, bucketDesc, isMacro, loweredBuckets.get(i),
                    sharedPool, resolver, scrutParamLocalId, matchedFlagLocalId, false);
            bucketNames.add(name);
        }

        String defaultMethodName = null;
        if (!sw.defaultBody().isEmpty()) {
            defaultMethodName = helperPrefix + "default";
            List<IrOp> defOps = new ArrayList<>(prologueOps.size() + sw.defaultBody().ops().size());
            defOps.addAll(prologueOps);
            defOps.addAll(sw.defaultBody().ops());
            LoweredFunction defLf = lowerer.lower(fn.withBody(new Region(defOps)), pack, effects, liveness, snapshots);
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, defaultMethodName, methodDesc, isMacro, defLf,
                    sharedPool, resolver, -1, -1, false);
        }

        // Emit dispatcher method: replay prologue (if any), check guard, charge quota ONCE, evaluate scrutinee ONCE, binary-search!
        Map<Integer, ValueType> dispLocals = new LinkedHashMap<>();
        boolean prologueModifiesCtx = false;
        for (IrOp p : prologueOps) {
            if (p instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Local l) dispLocals.put(l.id(), l.type());
                else if (ws.target() instanceof StateLoc.Ctx) prologueModifiesCtx = true;
            }
        }
        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), dispLocals, prologueModifiesCtx ? 1 : 0, 0, 0, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        LocalLayout layout = new LocalLayout(isMacro, dummyLf, -1);
        int paramNamesCid = sharedPool.add(fn.params().stream().map(MacroParamSchema::name).toList());
        Label exitLbl = new Label();
        Label defaultLbl = defaultMethodName != null ? new Label() : exitLbl;
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, dummyLf, layout, sharedPool, resolver, new Label[]{exitLbl}, isMacro, paramNamesCid, -1, false);

        // Zero-init any prologue locals used in dispatcher guard/scrutinee
        for (var e : layout.irLocals.entrySet()) {
            LocalSlotInfo info = e.getValue();
            switch (info.type()) {
                case INT, BOOL -> { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, info.jvmSlot()); }
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, info.jvmSlot()); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, info.jvmSlot()); }
                default -> { mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, info.jvmSlot()); }
            }
        }
        if (prologueModifiesCtx) {
            emitCtxSave(emitCtx, 0, StateLoc.CTX_ALL_MASK);
        }
        for (IrOp p : prologueOps) {
            if (p instanceof IrOp.WriteState ws) {
                emitWriteState(emitCtx, new LoweredInst.WriteStateInst(ws.target(), ws.value(), -1, false, ws.sourceLine()));
            }
        }

        if (swWrap.guard() != null) {
            if (swWrap.guardCountsQuota()) {
                emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, swWrap.guardLine()));
            }
            Label passLbl = new Label();
            emitBranchOnExpr(emitCtx, swWrap.guard(), passLbl, exitLbl);
            mv.visitLabel(passLbl);
        }

        // Charge the switch's quota ONCE!
        emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, sw.sourceLine()));

        int valLocal = layout.scratchInt0;
        emitExprAsInt(emitCtx, sw.scrutinee());
        mv.visitVarInsn(ISTORE, valLocal);

        // Restore entry Ctx before invoking bucket/default helpers so their own prologue replay computes identical Ctx ONCE!
        if (prologueModifiesCtx) {
            emitCtxRestore(emitCtx, 0, StateLoc.CTX_ALL_MASK);
        }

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

    private LoweredFunction lowerSwitchBucket(
            IrFunction fn,
            List<IrOp> prologueOps,
            int sourceLine,
            List<IrOp.SwitchCase> slice,
            int scrutParamLocalId,
            int matchedFlagLocalId,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots
    ) {
        StateLoc.Local scrutLoc = new StateLoc.Local(scrutParamLocalId, ValueType.INT);
        StateLoc.Local matchedLoc = new StateLoc.Local(matchedFlagLocalId, ValueType.BOOL);
        IrOp setMatched = new IrOp.WriteState(matchedLoc, Expr.TRUE, false, sourceLine);
        IrOp setUnmatched = new IrOp.WriteState(matchedLoc, Expr.FALSE, false, sourceLine);
        IrOp.Switch subSw = new IrOp.Switch(new Expr.Load(scrutLoc, ValueType.INT), slice, Region.of(setUnmatched), sourceLine);
        List<IrOp> bodyOps = new ArrayList<>(prologueOps.size() + 2);
        bodyOps.addAll(prologueOps);
        bodyOps.add(setMatched);
        bodyOps.add(subSw);
        LoweredFunction lf = lowerer.lower(fn.withBody(new Region(bodyOps)), pack, effects, liveness, snapshots);
        return stripEntrySwitchQuota(lf);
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
        return new LoweredFunction(lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), lf.localTypes(), lf.ctxSaveSlotCount(), lf.forkLoopCount(),
                lf.loopCount(), lf.liveInCtxMask(), lf.exitBlockId(), newBlocks,
                lf.rawTemplateLines(), lf.containsOpaqueBarrier());
    }

    private int probeHelperBytecodeSize(
            String desc, boolean isMacro, LoweredFunction lf, CallSiteResolver resolver,
            int extraIntParamIrLocal, int returnIntIrLocal
    ) {
        ConstPool.Builder pool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, "com/mcfjit/jit/gen/Probe$Tmp", null, "java/lang/Object", null);
        emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "probe", desc, isMacro, lf, pool, resolver,
                extraIntParamIrLocal, returnIntIrLocal, false);
        cw.visitEnd();
        return HiddenClassLoader.measureMethodBytecodeSizes(cw.toByteArray()).getOrDefault("probe", 0);
    }

    private static void emitBinaryBucketDispatch(
            MethodVisitor mv, String className, String bucketDesc, boolean isMacro, int valLocal,
            List<String> bucketNames, List<int[]> bucketRanges, int lo, int hi, Label defaultLbl, Label exitLbl
    ) {
        if (lo > hi) {
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }
        if (lo == hi) {
            int[] range = bucketRanges.get(lo);
            mv.visitVarInsn(ILOAD, valLocal);
            pushInt(mv, range[0]);
            mv.visitJumpInsn(IF_ICMPLT, defaultLbl);
            mv.visitVarInsn(ILOAD, valLocal);
            pushInt(mv, range[1]);
            mv.visitJumpInsn(IF_ICMPGT, defaultLbl);
            pushMethodParams(mv, isMacro);
            mv.visitVarInsn(ILOAD, valLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, bucketNames.get(lo), bucketDesc, false);
            mv.visitJumpInsn(IFNE, exitLbl);
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int splitKey = bucketRanges.get(mid)[1];
        Label rightLbl = new Label();
        mv.visitVarInsn(ILOAD, valLocal);
        pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges, lo, mid, defaultLbl, exitLbl);
        mv.visitLabel(rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges, mid + 1, hi, defaultLbl, exitLbl);
    }

    // ---- Oversized Loop Body Splitting (Codex P1 #14) ----

    private record LoopStep(
            boolean isCtrlStep,
            List<IrOp> ops,
            boolean modifiesCtx
    ) {}

    private CompiledArtifact tryCompileSplitLoop(
            IrFunction fn,
            IrOp.Loop loop,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        List<IrOp> bodyOps = loop.body().ops();
        if (bodyOps.size() < 2) return null;
        // Require no live IR locals crossing step boundaries inside the loop body
        List<LoopStep> steps = partitionLoopBody(bodyOps);
        if (steps == null || steps.size() < 2) return null;

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        ConstPool.Builder sharedPool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(fn.sourceFile(), null);

        emitSplitLoopIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "loop$",
                methodDesc, isMacro, fn, loop, steps, pack, lowerer, effects, liveness, snapshots, resolver, sharedPool);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
    }

    private static List<LoopStep> partitionLoopBody(List<IrOp> bodyOps) {
        int n = bodyOps.size();
        // Check backward liveness of IR locals across bodyOps: if any IR local is live across a loop-body
        // statement boundary (or across the loop backedge), don't split across that boundary!
        Set<Integer> anyFree = new HashSet<>();
        for (IrOp op : bodyOps) collectOpFreeUsedLocals(op, anyFree);
        Set<Integer> anyWritten = new HashSet<>();
        collectAllWrittenLocals(new Region(bodyOps), anyWritten);
        if (!anyFree.isEmpty() && !anyWritten.isEmpty()) {
            // Check if any local written in one op is read by another op
            for (int i = 0; i < n; i++) {
                Set<Integer> w = new HashSet<>();
                collectAllWrittenLocals(Region.of(bodyOps.get(i)), w);
                if (w.isEmpty()) continue;
                for (int j = 0; j < n; j++) {
                    if (j == i) continue;
                    Set<Integer> u = new HashSet<>();
                    collectOpFreeUsedLocals(bodyOps.get(j), u);
                    for (int lid : w) {
                        if (u.contains(lid)) return null;
                    }
                }
            }
        }

        List<LoopStep> steps = new ArrayList<>();
        List<IrOp> curRun = new ArrayList<>();
        int curRunCtxMask = 0;
        for (IrOp op : bodyOps) {
            boolean hasCtrl = opContainsLoopControl(op);
            int modCtx = opMayModifyOutgoingCtxMask(op);
            if (hasCtrl) {
                if (!curRun.isEmpty()) {
                    steps.add(new LoopStep(false, List.copyOf(curRun), curRunCtxMask != 0));
                    curRun.clear();
                    curRunCtxMask = 0;
                }
                steps.add(new LoopStep(true, List.of(op), modCtx != 0 || opWritesAnyCtx(op)));
            } else {
                curRun.add(op);
                curRunCtxMask |= modCtx;
            }
        }
        if (!curRun.isEmpty()) {
            steps.add(new LoopStep(false, List.copyOf(curRun), curRunCtxMask != 0));
        }
        return steps;
    }

    private static boolean opContainsLoopControl(IrOp op) {
        if (op instanceof IrOp.LoopControl) return true;
        if (op instanceof IrOp.Loop) return false; // inner Loop owns its own LoopControls
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) {
                if (opContainsLoopControl(c)) return true;
            }
        }
        return false;
    }

    private static boolean opWritesAnyCtx(IrOp op) {
        if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx) return true;
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) if (opWritesAnyCtx(c)) return true;
        }
        return false;
    }

    private void emitSplitLoopIntoClass(
            ClassWriter cw,
            int access,
            String className,
            String methodName,
            String helperPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            IrOp.Loop loop,
            List<LoopStep> steps,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool
    ) {
        String intRetDesc = methodDesc.substring(0, methodDesc.length() - 1) + "I";
        record EmittedStep(boolean isCtrl, List<String> chunkNames, boolean reloadCtx) {}
        List<EmittedStep> emitted = new ArrayList<>(steps.size());
        int seq = 0;

        for (LoopStep step : steps) {
            if (!step.isCtrlStep()) {
                List<String> chunkNames = emitStraightLineChunksIntoClass(
                        cw, className, helperPrefix + "seg$" + (seq++) + "$",
                        methodDesc, isMacro, fn, step.ops(), step.modifiesCtx(),
                        pack, lowerer, effects, liveness, snapshots, resolver, sharedPool);
                emitted.add(new EmittedStep(false, chunkNames, step.modifiesCtx()));
            } else {
                IrOp ctrlOp = step.ops().get(0);
                int ctrlLocalId = findMaxLocalIdOp(ctrlOp) + 1;
                StateLoc.Local ctrlLoc = new StateLoc.Local(ctrlLocalId, ValueType.INT);
                IrOp rewritten = rewriteLoopControlsToCode(ctrlOp, ctrlLoc);
                IrOp.Loop wrapperLoop = new IrOp.Loop(
                        Region.of(rewritten, new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, ctrlOp.sourceLine())),
                        1, true, ctrlOp.sourceLine());
                Region ctrlRegion = Region.of(
                        new IrOp.WriteState(ctrlLoc, Expr.ZERO_INT, false, ctrlOp.sourceLine()),
                        wrapperLoop);
                LoweredFunction ctrlLf = stripSyntheticLoopQuota(
                        lowerer.lower(fn.withBody(ctrlRegion), pack, effects, liveness, snapshots));
                String ctrlName = helperPrefix + "ctrl$" + (seq++);
                emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, ctrlName, intRetDesc, isMacro, ctrlLf,
                        sharedPool, resolver, -1, ctrlLocalId, step.modifiesCtx());
                emitted.add(new EmittedStep(true, List.of(ctrlName), step.modifiesCtx()));
            }
        }

        // Emit loop driver method!
        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), Map.of(), 0, 0, 1, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        LocalLayout layout = new LocalLayout(isMacro, dummyLf, -1);
        int iterFlagSlot = layout.loopIterFlag(0);
        int ctrlTmpSlot = layout.scratchInt0;
        String st = abi.execStateInternalName();

        Label headerLbl = new Label();
        Label afterLoopLbl = new Label();
        Label exitLbl = new Label();
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, dummyLf, layout, sharedPool, resolver, new Label[]{exitLbl}, isMacro, 0, -1, false);

        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, iterFlagSlot);

        mv.visitLabel(headerLbl);
        emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(loop.quotaWeight(), 0, false, false, loop.sourceLine()));

        for (EmittedStep es : emitted) {
            if (!es.isCtrl()) {
                for (String cname : es.chunkNames()) {
                    pushMethodParams(mv, isMacro);
                    mv.visitMethodInsn(INVOKESTATIC, className, cname, methodDesc, false);
                    if (es.reloadCtx()) emitReloadCtxFromMaterialized(mv);
                    emitCheckLoopReturnAndQuota(mv, st, loop.propagateReturn(), iterFlagSlot, afterLoopLbl, exitLbl);
                }
            } else {
                pushMethodParams(mv, isMacro);
                mv.visitMethodInsn(INVOKESTATIC, className, es.chunkNames().get(0), intRetDesc, false);
                mv.visitVarInsn(ISTORE, ctrlTmpSlot);
                if (es.reloadCtx()) emitReloadCtxFromMaterialized(mv);
                emitCheckLoopReturnAndQuota(mv, st, loop.propagateReturn(), iterFlagSlot, afterLoopLbl, exitLbl);
                Label notContinue = new Label();
                mv.visitVarInsn(ILOAD, ctrlTmpSlot);
                mv.visitInsn(ICONST_1);
                mv.visitJumpInsn(IF_ICMPNE, notContinue);
                mv.visitInsn(ICONST_1);
                mv.visitVarInsn(ISTORE, iterFlagSlot);
                mv.visitJumpInsn(GOTO, headerLbl);
                mv.visitLabel(notContinue);
                mv.visitVarInsn(ILOAD, ctrlTmpSlot);
                mv.visitInsn(ICONST_2);
                mv.visitJumpInsn(IF_ICMPEQ, afterLoopLbl);
            }
        }
        mv.visitJumpInsn(GOTO, afterLoopLbl);

        mv.visitLabel(afterLoopLbl);
        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private List<String> emitStraightLineChunksIntoClass(
            ClassWriter cw,
            String className,
            String chunkPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            List<IrOp> ops,
            boolean materializeOnExit,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool
    ) {
        int chunkOpsCount = Math.max(1, Math.min(80, Math.max(1, splitBudgetBytes / 60)));
        List<int[]> spans = new ArrayList<>();
        for (int i = 0; i < ops.size(); i += chunkOpsCount) {
            spans.add(new int[]{i, Math.min(ops.size(), i + chunkOpsCount)});
        }
        List<String> names = new ArrayList<>();
        int idx = 0;
        for (int s = 0; s < spans.size(); s++) {
            int lo = spans.get(s)[0], hi = spans.get(s)[1];
            List<IrOp> slice = ops.subList(lo, hi);
            LoweredFunction lf = lowerer.lower(fn.withBody(new Region(slice)), pack, effects, liveness, snapshots);
            if (hi - lo > 1) {
                boolean oversized;
                try {
                    int sz = probeHelperBytecodeSize(methodDesc, isMacro, lf, resolver, -1, -1);
                    oversized = sz > splitBudgetBytes;
                } catch (MethodTooLargeException tooLarge) {
                    oversized = true;
                }
                if (oversized) {
                    int mid = (lo + hi) >>> 1;
                    spans.set(s, new int[]{lo, mid});
                    spans.add(s + 1, new int[]{mid, hi});
                    s--;
                    continue;
                }
            }
            String name = chunkPrefix + (idx++);
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, name, methodDesc, isMacro, lf,
                    sharedPool, resolver, -1, -1, materializeOnExit);
            names.add(name);
        }
        // Collapse > 80 chunks via dispatcher tree if huge (keeps loopDriver tiny!)
        int maxFanout = 80;
        int lvl = 0;
        while (names.size() > maxFanout && !materializeOnExit) {
            List<String> nextLevel = new ArrayList<>();
            for (int start = 0; start < names.size(); start += maxFanout) {
                int end = Math.min(names.size(), start + maxFanout);
                String groupName = chunkPrefix + "g" + lvl + "$" + (start / maxFanout);
                emitDispatcherMethod(cw, ACC_PRIVATE | ACC_STATIC, className, groupName, methodDesc, isMacro,
                        names.subList(start, end));
                nextLevel.add(groupName);
            }
            names = nextLevel;
            lvl++;
        }
        return names;
    }

    private static IrOp rewriteLoopControlsToCode(IrOp op, StateLoc.Local ctrlLoc) {
        if (op instanceof IrOp.Loop) return op;
        if (op instanceof IrOp.LoopControl lc) {
            int code = lc.kind() == IrOp.ControlKind.CONTINUE ? 1 : 2;
            // Preserve LoopControl's quota charge via countsQuota on the WriteState? No, WriteState(Local) ignores countsQuota;
            // keep countsQuota on the BREAK LoopControl!
            return new IrOp.If(Expr.TRUE, Region.of(
                    new IrOp.WriteState(ctrlLoc, Expr.Const.ofInt(code), false, lc.sourceLine()),
                    new IrOp.LoopControl(IrOp.ControlKind.BREAK, lc.countsQuota(), lc.sourceLine())
            ), Region.EMPTY, false, lc.sourceLine());
        }
        return op.mapRegions(r -> {
            List<IrOp> out = new ArrayList<>(r.ops().size());
            for (IrOp child : r.ops()) out.add(rewriteLoopControlsToCode(child, ctrlLoc));
            return new Region(out);
        });
    }

    private void emitReloadCtxFromMaterialized(MethodVisitor mv) {
        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matX", "D"); mv.visitVarInsn(DSTORE, L_X);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matY", "D"); mv.visitVarInsn(DSTORE, L_Y);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matZ", "D"); mv.visitVarInsn(DSTORE, L_Z);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matYaw", "F"); mv.visitVarInsn(FSTORE, L_YAW);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matPitch", "F"); mv.visitVarInsn(FSTORE, L_PITCH);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matExecutor", "Ljava/lang/Object;");
        if (!abi.entityInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
        }
        mv.visitVarInsn(ASTORE, L_EXECUTOR);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matAnchor", "I"); mv.visitVarInsn(ISTORE, L_FLAGS);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matDimension", "Ljava/lang/String;"); mv.visitVarInsn(ASTORE, L_DIM);
    }

    private static void emitCheckLoopReturnAndQuota(
            MethodVisitor mv, String st, boolean propagateReturn, int iterFlagSlot, Label afterLoopLbl, Label exitLbl
    ) {
        Label notReturned = new Label();
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
        mv.visitJumpInsn(IFEQ, notReturned);
        if (propagateReturn) {
            mv.visitJumpInsn(GOTO, exitLbl);
        } else {
            mv.visitVarInsn(ILOAD, iterFlagSlot);
            mv.visitJumpInsn(IFEQ, exitLbl);
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(GOTO, afterLoopLbl);
        }
        mv.visitLabel(notReturned);
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, exitLbl);
    }

    // ---- Live-Local-Safe Straight-Line Method Splitting ----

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
        // Fast O(N) path ONLY when there are NO Local reads/writes and NO Ctx writes anywhere (including nested regions!)
        // (e.g., 6,108-op neural-network scoreboard functions): every boundary is cleanly splittable with ZERO maps!
        if (!hasAnyLocalOrCtx(allOps)) {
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
            if (op instanceof IrOp.WriteState ws) {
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
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (intr.dstLocal() >= 0) {
                    localDefTypes.put(intr.dstLocal(), intr.desc().returnType());
                    sym.remove(new StateLoc.Local(intr.dstLocal(), intr.desc().returnType()));
                }
            } else if (op instanceof IrOp.ForEachEntity f) {
                // ForEachEntity restores all 5D Ctx on exit; only invalidate locals written inside body
                Set<Integer> writtenLocals = new HashSet<>();
                collectAllWrittenLocals(f.body(), writtenLocals);
                if (!writtenLocals.isEmpty()) {
                    sym.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Local l && writtenLocals.contains(l.id()));
                }
            } else {
                Set<Integer> writtenLocals = new HashSet<>();
                int[] writtenFineCtx = new int[1];
                collectAllWrittenState(op, writtenLocals, writtenFineCtx);
                // Invalidate ANY Ctx slot that may actually differ on fallthrough exit (provably restored
                // lexical execute-positioned saves remain valid; un-restored conditional writes ALWAYS invalidate!).
                int invalidateCtx = opMayModifyOutgoingCtxMask(op);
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
        if (expr instanceof Expr.Const || expr instanceof Expr.MacroArg) return expr;
        if (expr instanceof Expr.Unary u) {
            Expr s = substSymExpr(u.operand(), sym);
            return s == null ? null : new Expr.Unary(u.op(), s, u.factor(), u.type());
        }
        if (expr instanceof Expr.Binary b) {
            Expr sl = substSymExpr(b.lhs(), sym);
            Expr sr = substSymExpr(b.rhs(), sym);
            return (sl == null || sr == null) ? null : new Expr.Binary(b.op(), sl, sr, b.type());
        }
        if (expr instanceof Expr.LocalDir ld) {
            Expr y = substSymExpr(ld.yaw(), sym), p = substSymExpr(ld.pitch(), sym);
            Expr lx = substSymExpr(ld.lx(), sym), ly = substSymExpr(ld.ly(), sym), lz = substSymExpr(ld.lz(), sym);
            return (y == null || p == null || lx == null || ly == null || lz == null)
                    ? null : new Expr.LocalDir(ld.axis(), y, p, lx, ly, lz);
        }
        return null;
    }

    private static int replayExprCost(Expr expr, int acc) {
        if (expr == null || acc > 16) return 100;
        if (expr instanceof Expr.Const || expr instanceof Expr.MacroArg) return acc + 1;
        if (expr instanceof Expr.Load ld) return ld.loc() instanceof StateLoc.Ctx ? acc + 1 : 100;
        if (expr instanceof Expr.Unary u) return replayExprCost(u.operand(), acc + 1);
        if (expr instanceof Expr.Binary b) return replayExprCost(b.rhs(), replayExprCost(b.lhs(), acc + 1));
        if (expr instanceof Expr.LocalDir ld) {
            return replayExprCost(ld.lz(), replayExprCost(ld.ly(),
                    replayExprCost(ld.lx(), replayExprCost(ld.pitch(), replayExprCost(ld.yaw(), acc + 1)))));
        }
        return 100;
    }

    private static void collectExprCtxReads(Expr expr, Set<StateLoc.Ctx> filter, Set<StateLoc.Ctx> out) {
        if (expr == null) return;
        if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Ctx c) {
                StateLoc.Ctx key = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CTX_ANCHOR : c;
                if (filter.contains(key)) out.add(key);
            }
        } else if (expr instanceof Expr.Unary u) {
            collectExprCtxReads(u.operand(), filter, out);
        } else if (expr instanceof Expr.Binary b) {
            collectExprCtxReads(b.lhs(), filter, out); collectExprCtxReads(b.rhs(), filter, out);
        } else if (expr instanceof Expr.LocalDir ld) {
            collectExprCtxReads(ld.yaw(), filter, out); collectExprCtxReads(ld.pitch(), filter, out);
            collectExprCtxReads(ld.lx(), filter, out); collectExprCtxReads(ld.ly(), filter, out);
            collectExprCtxReads(ld.lz(), filter, out);
        }
    }

    private static boolean hasAnyLocalOrCtx(List<IrOp> ops) {
        Set<Integer> scratch = new HashSet<>(4);
        for (IrOp op : ops) {
            if (opHasLocalOrCtx(op, scratch)) return true;
        }
        return false;
    }

    private static boolean opHasLocalOrCtx(IrOp op, Set<Integer> scratch) {
        if (op instanceof IrOp.WriteState ws) {
            if (ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx) return true;
        } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
            return true;
        }
        scratch.clear();
        collectOpFreeUsedLocals(op, scratch);
        if (!scratch.isEmpty()) return true;
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) {
                if (opHasLocalOrCtx(c, scratch)) return true;
            }
        }
        return false;
    }

    /**
     * Computes a sound 8-bit fine-grained {@code CtxSlot} mask of context slots whose values may differ
     * on fallthrough exit of {@code op} compared to entry. Lexically saved/restored scopes (like parsed
     * {@code execute positioned ~1 ~ ~}) and always-terminating branches return {@code 0}, whereas
     * un-restored conditional writes (e.g. {@code If(cond) { Ctx.X = 20 }}) ALWAYS report the written bit!
     */
    private static int opMayModifyOutgoingCtxMask(IrOp op) {
        if (op instanceof IrOp.WriteState ws) {
            return (ws.target() instanceof StateLoc.Ctx c) ? ContextLivenessAnalysis.slotBit(c.slot()) : 0;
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
        if (op instanceof IrOp.CaptureResult cr) return regionMayModifyOutgoingCtxMask(cr.body());
        if (op instanceof IrOp.Loop l) {
            int[] fineCtx = new int[1];
            collectAllWrittenState(l, new HashSet<>(), fineCtx);
            return fineCtx[0];
        }
        return 0;
    }

    private static int regionMayModifyOutgoingCtxMask(Region r) {
        if (r.isEmpty() || Mem2RegAndDsePass.regionAlwaysTerminates(r)) return 0;
        int modifiedMask = 0;
        Map<StateLoc.CtxSlot, Integer> savedEntryLocal = null;
        for (IrOp op : r.ops()) {
            if (Mem2RegAndDsePass.alwaysTerminates(op)) return 0;
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                if (savedEntryLocal != null) {
                    int lid = l.id();
                    savedEntryLocal.values().removeIf(v -> v == lid);
                }
                if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                    StateLoc.CtxSlot slot = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CtxSlot.ANCHOR : c.slot();
                    if ((modifiedMask & ContextLivenessAnalysis.slotBit(slot)) == 0) {
                        if (savedEntryLocal == null) savedEntryLocal = new HashMap<>(4);
                        savedEntryLocal.putIfAbsent(slot, l.id());
                    }
                }
                continue;
            }
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                StateLoc.CtxSlot slot = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CtxSlot.ANCHOR : c.slot();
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
                collectAllWrittenState(op, writtenLocals, new int[1]);
                if (!writtenLocals.isEmpty()) {
                    savedEntryLocal.values().removeIf(writtenLocals::contains);
                }
            }
            modifiedMask |= opMayModifyOutgoingCtxMask(op);
        }
        return modifiedMask;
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
        if (op instanceof IrOp.ForEachEntity f) {
            Set<Integer> bodyFree = new HashSet<>();
            collectRegionFreeUsedLocals(f.body(), bodyFree);
            bodyFree.remove(f.elemLocal());
            out.addAll(bodyFree);
        } else if (op instanceof IrOp.If g) {
            collectExprLocals(g.cond(), out);
            collectRegionFreeUsedLocals(g.thenBody(), out);
            collectRegionFreeUsedLocals(g.elseBody(), out);
        } else if (op instanceof IrOp.Switch sw) {
            collectExprLocals(sw.scrutinee(), out);
            for (IrOp.SwitchCase sc : sw.cases()) collectRegionFreeUsedLocals(sc.body(), out);
            collectRegionFreeUsedLocals(sw.defaultBody(), out);
        } else if (op instanceof IrOp.Loop l) {
            collectRegionFreeUsedLocals(l.body(), out);
        } else if (op instanceof IrOp.Return r) {
            if (r.value() != null) collectExprLocals(r.value(), out);
            if (r.isRunWrapper()) collectRegionFreeUsedLocals(r.runBody(), out);
        } else if (op instanceof IrOp.CaptureResult cr) {
            collectLocLocals(cr.sink(), out);
            collectRegionFreeUsedLocals(cr.body(), out);
        } else if (op instanceof IrOp.WriteState ws) {
            collectLocLocals(ws.target(), out); collectExprLocals(ws.value(), out);
        } else if (op instanceof IrOp.Call c) {
            for (Expr a : c.args()) collectExprLocals(a, out);
        } else if (op instanceof IrOp.Intrinsic intr) {
            for (Expr a : intr.args()) collectExprLocals(a, out);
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

    private static LoweredFunction stripSyntheticLoopQuota(LoweredFunction lf) {
        List<BasicBlock> blocks = lf.blocks();
        if (blocks.size() < 2) return lf;
        BasicBlock hdr = blocks.get(1);
        List<LoweredInst> insts = hdr.instructions();
        if (insts.isEmpty() || !(insts.get(0) instanceof LoweredInst.QuotaCheck qc) || qc.strictOnly()) {
            return lf;
        }
        List<BasicBlock> newBlocks = new ArrayList<>(blocks);
        newBlocks.set(1, new BasicBlock(hdr.id(), insts.subList(1, insts.size())));
        return new LoweredFunction(lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), lf.localTypes(), lf.ctxSaveSlotCount(), lf.forkLoopCount(),
                lf.loopCount(), lf.liveInCtxMask(), lf.exitBlockId(), newBlocks,
                lf.rawTemplateLines(), lf.containsOpaqueBarrier());
    }

    private record TrailingSwitch(List<IrOp> prologue, SwitchWrapper swWrap) {}

    private static TrailingSwitch extractTrailingSwitchUnit(List<IrOp> ops) {
        if (ops.isEmpty()) return null;
        SwitchWrapper swWrap = extractSwitchWrapper(ops.get(ops.size() - 1));
        if (swWrap == null) return null;
        List<IrOp> prologue = ops.subList(0, ops.size() - 1);
        for (IrOp p : prologue) {
            if (!(p instanceof IrOp.WriteState ws)
                    || !(ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx)) {
                return null;
            }
            if (replayExprCost(ws.value(), 0) >= 100) {
                return null;
            }
        }
        return new TrailingSwitch(prologue, swWrap);
    }

    private static boolean canSpecialSplitUnit(List<IrOp> chunkOps) {
        if (extractTrailingSwitchUnit(chunkOps) != null) return true;
        if (chunkOps.size() == 1 && chunkOps.get(0) instanceof IrOp.Loop loop) {
            List<LoopStep> steps = partitionLoopBody(loop.body().ops());
            return steps != null && steps.size() >= 2;
        }
        return false;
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
        List<IrOp> allOps = truncateAtTopLevelTerminator(fn.body().ops());
        SplitPlan plan = buildReplayableSplitPlan(allOps, liveness);
        List<int[]> units = plan.unitRanges();

        if (units.size() <= 1) {
            TrailingSwitch ts = extractTrailingSwitchUnit(allOps);
            if (ts != null) {
                return compileSplitSwitch(fn, ts.prologue(), ts.swWrap(), pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
            }
            if (allOps.size() == 1 && allOps.get(0) instanceof IrOp.Loop loop) {
                CompiledArtifact splitLoop = tryCompileSplitLoop(fn, loop, pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
                if (splitLoop != null) return splitLoop;
            }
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
        List<Boolean> specialSplit = new ArrayList<>(chunkUnitSpans.size());
        for (int c = 0; c < chunkUnitSpans.size(); c++) {
            loweredChunks.add(null);
            specialSplit.add(false);
        }

        for (int attempt = 0; attempt < 16; attempt++) {
            for (int c = 0; c < chunkUnitSpans.size(); c++) {
                if (!specialSplit.get(c) && loweredChunks.get(c) == null) {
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
            cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource(fn.sourceFile(), null);

            List<String> currentLevelNames = new ArrayList<>(chunkUnitSpans.size());
            int oversizedIdx = -1;
            for (int i = 0; i < chunkUnitSpans.size(); i++) {
                String chunkName = "chunk$" + i;
                if (specialSplit.get(i)) {
                    int uStart = chunkUnitSpans.get(i)[0];
                    int uEnd = chunkUnitSpans.get(i)[1];
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    TrailingSwitch ts = extractTrailingSwitchUnit(chunkOps);
                    if (ts != null) {
                        emitSplitSwitchIntoClass(cw, ACC_PRIVATE | ACC_STATIC, className, chunkName, chunkName + "$sw$",
                                methodDesc, isMacro, fn, ts.prologue(), ts.swWrap(), pack, lowerer, effects, liveness, snapshots, resolver, sharedPool);
                    } else if (chunkOps.size() == 1 && chunkOps.get(0) instanceof IrOp.Loop loop) {
                        List<LoopStep> steps = partitionLoopBody(loop.body().ops());
                        if (steps != null && steps.size() >= 2) {
                            emitSplitLoopIntoClass(cw, ACC_PRIVATE | ACC_STATIC, className, chunkName, chunkName + "$loop$",
                                    methodDesc, isMacro, fn, loop, steps, pack, lowerer, effects, liveness, snapshots, resolver, sharedPool);
                        } else {
                            LoweredFunction lf = loweredChunks.get(i) != null
                                    ? loweredChunks.get(i)
                                    : lowerer.lower(fn.withBody(new Region(chunkOps)), pack, effects, liveness, snapshots);
                            emitLoweredMethod(cw, chunkName, methodDesc, isMacro, lf, sharedPool, resolver);
                        }
                    } else {
                        LoweredFunction lf = loweredChunks.get(i) != null
                                ? loweredChunks.get(i)
                                : lowerer.lower(fn.withBody(new Region(chunkOps)), pack, effects, liveness, snapshots);
                        emitLoweredMethod(cw, chunkName, methodDesc, isMacro, lf, sharedPool, resolver);
                    }
                    currentLevelNames.add(chunkName);
                    continue;
                }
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
                    specialSplit.set(oversizedIdx, false);
                    specialSplit.add(oversizedIdx + 1, false);
                    continue;
                } else if (!specialSplit.get(oversizedIdx)) {
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    if (canSpecialSplitUnit(chunkOps)) {
                        specialSplit.set(oversizedIdx, true);
                        continue;
                    }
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
                        specialSplit.set(c, false);
                        specialSplit.add(c + 1, false);
                        splitAny = true;
                    } else if (!specialSplit.get(c)) {
                        int opStart = units.get(uStart)[0];
                        int opEnd = units.get(uEnd - 1)[1];
                        List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                        if (canSpecialSplitUnit(chunkOps)) {
                            specialSplit.set(c, true);
                            splitAny = true;
                        }
                    }
                }
                if (splitAny) continue;
                throw tooLarge;
            }

            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            boolean splitAny = false;
            for (int c = chunkUnitSpans.size() - 1; c >= 0; c--) {
                if (specialSplit.get(c)) continue;
                int sz = sizes.getOrDefault("chunk$" + c, 0);
                int uStart = chunkUnitSpans.get(c)[0], uEnd = chunkUnitSpans.get(c)[1];
                if (sz > splitBudgetBytes && uEnd - uStart > 1) {
                    int pieces = Math.max(2, (int) Math.ceil((double) sz / (splitBudgetBytes * 0.65)));
                    int step = Math.max(1, (uEnd - uStart) / pieces);
                    chunkUnitSpans.remove(c);
                    loweredChunks.remove(c);
                    specialSplit.remove(c);
                    int ins = c;
                    for (int u = uStart; u < uEnd; u += step) {
                        chunkUnitSpans.add(ins, new int[]{u, Math.min(uEnd, u + step)});
                        loweredChunks.add(ins, null);
                        specialSplit.add(ins, false);
                        ins++;
                    }
                    splitAny = true;
                } else if (sz > splitBudgetBytes) {
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    if (canSpecialSplitUnit(chunkOps)) {
                        specialSplit.set(c, true);
                        splitAny = true;
                    }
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
        emitLoweredMethod(cw, access, methodName, methodDesc, isMacro, lf, pool, resolver, -1, -1, false);
    }

    private void emitLoweredMethod(
            ClassWriter cw, int access, String methodName, String methodDesc, boolean isMacro,
            LoweredFunction lf, ConstPool.Builder pool, CallSiteResolver resolver,
            int extraIntParamIrLocal, int returnIntIrLocal, boolean materializeCtxOnExit
    ) {
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();

        LocalLayout layout = new LocalLayout(isMacro, lf, extraIntParamIrLocal);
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
            if (e.getKey() == extraIntParamIrLocal) continue; // Already passed in as JVM parameter!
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

        MethodEmitCtx ctx = new MethodEmitCtx(mv, lf, layout, pool, resolver, blockLabels, isMacro,
                paramNamesConstId, returnIntIrLocal, materializeCtxOnExit);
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
        if (inst instanceof LoweredInst.SlotLoad sl) { emitSlotLoad(c, sl.promotedIdx()); }
        else if (inst instanceof LoweredInst.SlotFlush sf) { emitSlotFlush(c, sf.promotedIdx()); }
        else if (inst instanceof LoweredInst.CtxSave cs) { emitCtxSave(c, cs.saveSlot(), cs.mask()); }
        else if (inst instanceof LoweredInst.CtxRestore cr) { emitCtxRestore(c, cr.saveSlot(), cr.mask()); }
        else if (inst instanceof LoweredInst.CtxMaterialize) { emitCtxMaterialize(c); }
        else if (inst instanceof LoweredInst.QuotaCheck qc) { emitQuotaCheck(c, qc); }
        else if (inst instanceof LoweredInst.WriteStateInst ws) { emitWriteState(c, ws); }
        else if (inst instanceof LoweredInst.IntrinsicInst ii) { emitIntrinsic(c, ii); }
        else if (inst instanceof LoweredInst.StoreCommit sc) { emitStoreCommit(c, sc); }
        else if (inst instanceof LoweredInst.SetLastResult slr) {
            pushInt(mv, slr.success() ? 1 : 0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
            pushInt(mv, slr.result()); mv.visitVarInsn(ISTORE, c.layout.lastResult);
        } else if (inst instanceof LoweredInst.CondBranch cb) { emitCondBranch(c, cb); }
        else if (inst instanceof LoweredInst.SwitchInst sw) { emitSwitchInst(c, sw); }
        else if (inst instanceof LoweredInst.Jump j) { mv.visitJumpInsn(GOTO, c.blockLabels[j.targetBlockId()]); }
        else if (inst instanceof LoweredInst.ForkLoopBegin flb) { emitForkLoopBegin(c, flb); }
        else if (inst instanceof LoweredInst.ForkLoopNext fln) { emitForkLoopNext(c, fln); }
        else if (inst instanceof LoweredInst.LoopMarkIter lm) {
            mv.visitInsn(lm.isFirstIter() ? ICONST_0 : ICONST_1);
            mv.visitVarInsn(ISTORE, c.layout.loopIterFlag(lm.loopId()));
        } else if (inst instanceof LoweredInst.CallInst ci) { emitCall(c, ci); }
        else if (inst instanceof LoweredInst.BranchIfCalleeReturned br) { emitBranchIfCalleeReturned(c, br); }
        else if (inst instanceof LoweredInst.ReturnInst ri) { emitReturnInst(c, ri); }
        else if (inst instanceof LoweredInst.ExitInst) {
            if (c.materializeCtxOnExit) {
                emitCtxMaterialize(c);
            }
            if (c.returnIntIrLocal >= 0) {
                LocalSlotInfo retInfo = c.layout.irLocals.get(c.returnIntIrLocal);
                if (retInfo != null) mv.visitVarInsn(ILOAD, retInfo.jvmSlot());
                else mv.visitInsn(ICONST_0);
                mv.visitInsn(IRETURN);
            } else {
                mv.visitInsn(RETURN);
            }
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
        StateLoc target = ws.target();
        if (target instanceof StateLoc.Local l) {
            LocalSlotInfo info = c.layout.irLocals.get(l.id());
            if (info == null) return;
            emitExprToType(c, ws.value(), info.type());
            emitStoreLocal(mv, info);
        } else if (target instanceof StateLoc.Ctx ctxLoc) {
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
        } else if (target instanceof StateLoc.Score sc) {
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
                if (ws.captureResult()) {
                    emitWriteNonPromotedScoreWithResult(c, sc.slot(), c.layout.scratchInt0);
                } else {
                    emitWriteNonPromotedScore(c, sc.slot(), c.layout.scratchInt0);
                }
            }
        } else if (target instanceof StateLoc.EntityField ef) {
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
        } else if (target instanceof StateLoc.EntityTag et) {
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

        // Static callsite inline-cache slots for leaf/opaque/visual commands (zero trim(), zero map lookup!)
        if (ii.desc() == OpRegistry.ANNOTATED_OPAQUE_CMD
                && ii.args().size() >= 2
                && ii.args().get(0) instanceof Expr.Const c0 && c0.value() instanceof String rawCmd) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            emitConstDynamic(c.mv, c.pool.add(new CommandCacheSlot(rawCmd)), "Ljava/lang/Object;");
            emitExprAsBool(c, ii.args().get(1));
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeAnnotatedCommand",
                    "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;Z)V", false);
            if (ii.captureResult()) {
                emitCopyStateLastResultToLocals(c);
            }
            return;
        }
        if (ii.desc() == OpRegistry.OPAQUE_ACTION
                && !ii.args().isEmpty()
                && ii.args().get(0) instanceof Expr.Const c0 && c0.value() instanceof String rawCmd) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            emitConstDynamic(c.mv, c.pool.add(new CommandCacheSlot(rawCmd)), "Ljava/lang/Object;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeOpaque",
                    "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;)V", false);
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "hasReturned", "Z");
            c.mv.visitJumpInsn(IFNE, c.blockLabels[c.lf.exitBlockId()]);
            if (ii.captureResult()) {
                emitCopyStateLastResultToLocals(c);
            }
            return;
        }
        if (ii.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO
                && "invokeVisualAudio".equals(ii.desc().abiMethodName())
                && ii.args().size() >= 2
                && ii.args().get(1) instanceof Expr.Const c1 && c1.value() instanceof String rawCmd) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            emitExprAsInt(c, ii.args().get(0));
            emitConstDynamic(c.mv, c.pool.add(new CommandCacheSlot(rawCmd)), "Ljava/lang/Object;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeVisualAudio",
                    "(" + abi.execStateDesc() + abi.levelDesc() + "ILjava/lang/Object;)V", false);
            if (ii.captureResult()) {
                emitCopyStateLastResultToLocals(c);
            }
            return;
        }
        // Static compile-time pre-split MacroTemplateSlot inline cache for hot macro template lines!
        if (ii.desc() == OpRegistry.MACRO_TEMPLATE_LINE
                && ii.args().size() >= 2
                && ii.args().get(0) instanceof Expr.Const c0 && c0.value() instanceof String rawTemplate) {
            List<String> fnParamNames = c.lf.params().stream().map(MacroParamSchema::name).toList();
            MacroTemplateSlot slot = new MacroTemplateSlot(rawTemplate, fnParamNames);
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            emitConstDynamic(c.mv, c.pool.addUnique(slot), "Ljava/lang/Object;");
            Object lineParamsPayload = (ii.args().get(1) instanceof Expr.Const c1) ? c1.value() : ii.args().get(1);
            emitConstDynamic(c.mv, c.pool.add(lineParamsPayload), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c);
            emitConstDynamic(c.mv, c.paramNamesConstId, "Ljava/lang/Object;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeMacroTemplateLine",
                    "(" + abi.execStateDesc() + abi.levelDesc()
                            + "Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "hasReturned", "Z");
            c.mv.visitJumpInsn(IFNE, c.blockLabels[c.lf.exitBlockId()]);
            if (ii.captureResult()) {
                emitCopyStateLastResultToLocals(c);
            }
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

        // Static callsite inline-cache slots for inline & named predicate checks (zero map lookup per tick!)
        if (desc == OpRegistry.PREDICATE_EVAL_INLINE
                && args.size() == 1
                && args.get(0) instanceof Expr.Const con && con.value() instanceof String leafJson) {
            emitConstDynamic(mv, c.pool.add(new PredicateCacheSlot(leafJson)), "Ljava/lang/Object;");
            sig.append("Ljava/lang/Object;)").append(jvmReturnDesc(desc.returnType()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), desc.abiMethodName(), sig.toString(), false);
            return;
        }
        if (desc == OpRegistry.PREDICATE_EVAL
                && args.size() == 1
                && args.get(0) instanceof Expr.Const con && con.value() instanceof ResourceId predId) {
            emitConstDynamic(mv, c.pool.add(new PredicateCacheSlot(predId)), "Ljava/lang/Object;");
            sig.append("Ljava/lang/Object;)").append(jvmReturnDesc(desc.returnType()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), desc.abiMethodName(), sig.toString(), false);
            return;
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
                        if (ii.captureResult()) {
                            emitWriteNonPromotedScoreWithResult(c, slot, c.layout.scratchInt0);
                        } else {
                            emitWriteNonPromotedScore(c, slot, c.layout.scratchInt0);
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
                    if (ii.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                } else if (ii.captureResult()) {
                    emitWriteNonPromotedScoreWithResult(c, slot, c.layout.scratchInt0);
                } else {
                    emitWriteNonPromotedScore(c, slot, c.layout.scratchInt0);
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
                boolean isSelfB = slotB.holder() instanceof ScoreHolder.SelfEntity;
                if (pIdx >= 0 && pIdxB >= 0) {
                    mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                    mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdxB));
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt1);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                    mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                    emitMarkPromotedWritten(c, pIdx);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdxB));
                    emitMarkPromotedWritten(c, pIdxB);
                    if (ii.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, c.layout.scratchInt1); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                    break;
                }
                // At least one operand is non-promoted (possibly read-only or missing):
                // verify BOTH operands are writable & non-null BEFORE mutating either score!
                Label fail = new Label(), done = new Label();
                if (isSelf || isSelfB) {
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    mv.visitJumpInsn(IFNULL, fail);
                }
                if (pIdx < 0) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "isObjectiveWritable",
                            "(" + abi.levelDesc() + "Ljava/lang/String;)Z", false);
                    mv.visitJumpInsn(IFEQ, fail);
                }
                if (pIdxB < 0 && (pIdx >= 0 || !slotB.objective().equals(slot.objective()))) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitConstDynamic(mv, c.pool.add(slotB.objective()), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "isObjectiveWritable",
                            "(" + abi.levelDesc() + "Ljava/lang/String;)Z", false);
                    mv.visitJumpInsn(IFEQ, fail);
                }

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
                mv.visitJumpInsn(GOTO, done);

                mv.visitLabel(fail);
                if (ii.captureResult()) {
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitLabel(done);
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
        if (sc.boundCtxSaveSlot() >= 0) {
            int base = c.layout.ctxSaveBase(sc.boundCtxSaveSlot());
            mv.visitVarInsn(ALOAD, base);
            mv.visitVarInsn(DLOAD, base + 1);
            mv.visitVarInsn(DLOAD, base + 3);
            mv.visitVarInsn(DLOAD, base + 5);
        } else {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
        }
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
            // Terminal `execute if/unless <cond>`: preserve exact entity/items/blocks match count!
            // Treat <= 0 (including tri-state -1 error sentinel) as failure (lastResult=0, lastSuccess=0).
            Label fail = new Label();
            emitCondCountOntoStack(c, cb.cond());
            c.mv.visitInsn(DUP);
            c.mv.visitJumpInsn(IFLE, fail);
            c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
            c.mv.visitInsn(ICONST_1);
            c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
            c.mv.visitJumpInsn(GOTO, trueLbl);
            c.mv.visitLabel(fail);
            c.mv.visitInsn(POP);
            c.mv.visitInsn(ICONST_0);
            c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
            c.mv.visitInsn(ICONST_0);
            c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
            c.mv.visitJumpInsn(GOTO, falseLbl);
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
        if (expr instanceof Expr.Const con) {
            mv.visitJumpInsn(GOTO, con.asBool() ? onTrue : onFalse);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
            emitBranchOnExpr(c, u.operand(), onFalse, onTrue);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT_NULL) {
            emitExprToType(c, u.operand(), ValueType.OBJECT);
            mv.visitJumpInsn(IFNONNULL, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.IS_NULL) {
            emitExprToType(c, u.operand(), ValueType.OBJECT);
            mv.visitJumpInsn(IFNULL, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.AND) {
            Label next = new Label();
            emitBranchOnExpr(c, b.lhs(), next, onFalse);
            mv.visitLabel(next);
            emitBranchOnExpr(c, b.rhs(), onTrue, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.OR) {
            Label next = new Label();
            emitBranchOnExpr(c, b.lhs(), onTrue, next);
            mv.visitLabel(next);
            emitBranchOnExpr(c, b.rhs(), onTrue, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op().isComparison()) {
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
        } else if (expr instanceof Expr.InRange ir) {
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
        } else if (expr instanceof Expr.HasState hs) {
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
        } else if (expr instanceof Expr.Query q) {
            if (q.desc().equals(OpRegistry.ENTITY_COUNT) && !q.args().isEmpty()) {
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X);
                mv.visitVarInsn(DLOAD, L_Y);
                mv.visitVarInsn(DLOAD, L_Z);
                Expr arg0 = q.args().get(0);
                Object payload = (arg0 instanceof Expr.Const con) ? con.value() : arg0;
                emitConstDynamic(mv, c.pool.add(payload), "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasAnyEntity",
                        "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
                return;
            }
            emitGenericOpDescCall(c, q.desc(), q.args());
            switch (q.type()) {
                case INT -> { mv.visitJumpInsn(IFGT, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case BOOL -> { mv.visitJumpInsn(IFNE, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitInsn(FCMPL); mv.visitJumpInsn(IFNE, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitInsn(DCMPL); mv.visitJumpInsn(IFNE, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case VOID -> mv.visitJumpInsn(GOTO, onFalse);
                default -> { mv.visitJumpInsn(IFNONNULL, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
            }
        } else {
            emitExprAsBool(c, expr);
            mv.visitJumpInsn(IFNE, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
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

        Callee target = ci.target();
        if (target instanceof Callee.Direct d) {
            MutableCallSite mcs = c.resolver.resolveDirectCallSite(d.target());
            int csCid = c.pool.addUnique(mcs);
            pushMethodParams(mv, false);
            mv.visitInvokeDynamicInsn("call_" + sanitizeName(d.target().path()), abi.plainMethodDesc(), CALLSITE_BSM, csCid);
        } else if (target instanceof Callee.Tag t) {
            MutableCallSite mcs = c.resolver.resolveTagCallSite(t.tagId());
            int csCid = c.pool.addUnique(mcs);
            pushMethodParams(mv, false);
            mv.visitInvokeDynamicInsn("tag_" + sanitizeName(t.tagId().path()), abi.plainMethodDesc(), CALLSITE_BSM, csCid);
        } else if (target instanceof Callee.ParamMacro pm) {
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
        } else if (target instanceof Callee.DynamicMacro) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            emitConstDynamic(mv, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c);
            emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeDynamicMacro",
                    "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
        } else if (target instanceof Callee.TagMacro) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            emitConstDynamic(mv, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c);
            emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeTagMacro",
                    "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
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
            mv.visitJumpInsn(GOTO, c.blockLabels[ri.nonPropLoopExitBlockId()]);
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

    private static void convertStackType(MethodVisitor mv, ValueType from, ValueType to) {
        if (from == to) return;
        if (from == ValueType.VOID) {
            switch (to) {
                case INT, BOOL -> mv.visitInsn(ICONST_0);
                case DOUBLE -> mv.visitInsn(DCONST_0);
                case FLOAT -> mv.visitInsn(FCONST_0);
                default -> mv.visitInsn(ACONST_NULL);
            }
            return;
        }
        switch (to) {
            case INT -> {
                switch (from) {
                    case INT, BOOL -> {}
                    case FLOAT -> mv.visitInsn(F2I);
                    case DOUBLE -> mv.visitInsn(D2I);
                    default -> { mv.visitInsn(POP); mv.visitInsn(ICONST_0); }
                }
            }
            case FLOAT -> {
                switch (from) {
                    case FLOAT -> {}
                    case INT, BOOL -> mv.visitInsn(I2F);
                    case DOUBLE -> mv.visitInsn(D2F);
                    default -> { mv.visitInsn(POP); mv.visitInsn(FCONST_0); }
                }
            }
            case DOUBLE -> {
                switch (from) {
                    case DOUBLE -> {}
                    case INT, BOOL -> mv.visitInsn(I2D);
                    case FLOAT -> mv.visitInsn(F2D);
                    default -> { mv.visitInsn(POP); mv.visitInsn(DCONST_0); }
                }
            }
            case BOOL -> {
                switch (from) {
                    case BOOL -> {}
                    case INT -> {
                        Label t = new Label(), done = new Label();
                        mv.visitJumpInsn(IFNE, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                    case FLOAT -> {
                        Label t = new Label(), done = new Label();
                        mv.visitInsn(FCONST_0); mv.visitInsn(FCMPL);
                        mv.visitJumpInsn(IFNE, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                    case DOUBLE -> {
                        Label t = new Label(), done = new Label();
                        mv.visitInsn(DCONST_0); mv.visitInsn(DCMPL);
                        mv.visitJumpInsn(IFNE, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                    default -> {
                        Label t = new Label(), done = new Label();
                        mv.visitJumpInsn(IFNONNULL, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                }
            }
            default -> {}
        }
    }

    private void emitExprAsInt(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr == null) { mv.visitInsn(ICONST_0); return; }
        if (expr instanceof Expr.Const con) {
            pushInt(mv, con.asInt());
        } else if (expr instanceof Expr.MacroArg ma) {
            emitMacroArgsOrNull(c);
            pushInt(mv, c.lf.paramIndex(ma.paramName()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsInt", "([Ljava/lang/Object;I)I", false);
        } else if (expr instanceof Expr.Load ld) {
            emitLoadAsInt(c, ld.loc());
        } else if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc());
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> {
                    if (u.type() == ValueType.DOUBLE || u.operand().type() == ValueType.DOUBLE) {
                        emitExprAsDouble(c, u.operand()); mv.visitInsn(DNEG); mv.visitInsn(D2I);
                    } else if (u.type() == ValueType.FLOAT || u.operand().type() == ValueType.FLOAT) {
                        emitExprAsFloat(c, u.operand()); mv.visitInsn(FNEG); mv.visitInsn(F2I);
                    } else {
                        emitExprAsInt(c, u.operand()); mv.visitInsn(INEG);
                    }
                }
                case FLOOR, SCALE, TO_DOUBLE -> { emitExprAsDouble(c, u); mv.visitInsn(D2I); }
                case TO_FLOAT -> { emitExprAsFloat(c, u); mv.visitInsn(F2I); }
                case TO_INT -> {
                    if (u.operand().type() == ValueType.DOUBLE) { emitExprAsDouble(c, u.operand()); mv.visitInsn(D2I); }
                    else if (u.operand().type() == ValueType.FLOAT) { emitExprAsFloat(c, u.operand()); mv.visitInsn(F2I); }
                    else emitExprAsInt(c, u.operand());
                }
                default -> emitExprAsBool(c, expr);
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitExprAsBool(c, b);
            } else if (b.type() == ValueType.DOUBLE || b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                emitExprAsDouble(c, b);
                mv.visitInsn(D2I);
            } else if (b.type() == ValueType.FLOAT || b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                emitExprAsFloat(c, b);
                mv.visitInsn(F2I);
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
        } else if (expr instanceof Expr.LocalDir ld) {
            emitLocalDirComponent(c, ld); mv.visitInsn(D2I);
        } else if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.INT);
        } else {
            emitExprAsBool(c, expr);
        }
    }

    private void emitExprAsDouble(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr == null) { mv.visitInsn(DCONST_0); return; }
        if (expr instanceof Expr.Const con) {
            mv.visitLdcInsn(con.asDouble());
        } else if (expr instanceof Expr.MacroArg ma) {
            emitMacroArgsOrNull(c);
            pushInt(mv, c.lf.paramIndex(ma.paramName()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsDouble", "([Ljava/lang/Object;I)D", false);
        } else if (expr instanceof Expr.Load ld) {
            emitLoadAsDouble(c, ld.loc());
        } else if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc()); mv.visitInsn(I2D);
        } else if (expr instanceof Expr.Unary u) {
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
                    if (u.operand().type() == ValueType.INT || u.operand().type() == ValueType.BOOL) {
                        emitExprAsInt(c, u.operand()); mv.visitInsn(I2D);
                    } else if (u.operand().type() == ValueType.FLOAT) {
                        emitExprAsFloat(c, u.operand()); mv.visitInsn(F2D);
                    } else {
                        emitExprAsDouble(c, u.operand());
                    }
                }
                case TO_INT -> { emitExprAsInt(c, u); mv.visitInsn(I2D); }
                case TO_FLOAT -> { emitExprAsFloat(c, u); mv.visitInsn(F2D); }
                case NOT, IS_NULL, NOT_NULL -> { emitExprAsBool(c, u); mv.visitInsn(I2D); }
                default -> emitExprAsDouble(c, u.operand());
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitExprAsBool(c, b); mv.visitInsn(I2D);
            } else if (b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD
                    || b.op() == Expr.BinaryOp.BIT_AND || b.op() == Expr.BinaryOp.BIT_OR) {
                emitExprAsInt(c, b); mv.visitInsn(I2D);
            } else {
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
        } else if (expr instanceof Expr.LocalDir ld) {
            emitLocalDirComponent(c, ld);
        } else if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.DOUBLE);
        } else {
            emitExprAsInt(c, expr); mv.visitInsn(I2D);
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
        if (expr instanceof Expr.Const con) {
            mv.visitLdcInsn(con.asFloat());
        } else if (expr instanceof Expr.MacroArg ma) {
            emitMacroArgsOrNull(c);
            pushInt(mv, c.lf.paramIndex(ma.paramName()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsFloat", "([Ljava/lang/Object;I)F", false);
        } else if (expr instanceof Expr.Load ld) {
            emitLoadAsFloat(c, ld.loc());
        } else if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc()); mv.visitInsn(I2F);
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> { emitExprAsFloat(c, u.operand()); mv.visitInsn(FNEG); }
                case TO_FLOAT -> {
                    if (u.operand().type() == ValueType.DOUBLE) { emitExprAsDouble(c, u.operand()); mv.visitInsn(D2F); }
                    else if (u.operand().type() == ValueType.INT || u.operand().type() == ValueType.BOOL) {
                        emitExprAsInt(c, u.operand()); mv.visitInsn(I2F);
                    } else {
                        emitExprAsFloat(c, u.operand());
                    }
                }
                case TO_INT -> { emitExprAsInt(c, u); mv.visitInsn(I2F); }
                case FLOOR, SCALE, TO_DOUBLE -> { emitExprAsDouble(c, u); mv.visitInsn(D2F); }
                case NOT, IS_NULL, NOT_NULL -> { emitExprAsBool(c, u); mv.visitInsn(I2F); }
                default -> emitExprAsFloat(c, u.operand());
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitExprAsBool(c, b); mv.visitInsn(I2F);
            } else if (b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD
                    || b.op() == Expr.BinaryOp.BIT_AND || b.op() == Expr.BinaryOp.BIT_OR) {
                emitExprAsInt(c, b); mv.visitInsn(I2F);
            } else {
                emitExprAsFloat(c, b.lhs());
                emitExprAsFloat(c, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(FADD);
                    case SUB -> mv.visitInsn(FSUB);
                    case MUL -> mv.visitInsn(FMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(FF)F", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(FF)F", false);
                    default -> mv.visitInsn(FADD);
                }
            }
        } else if (expr instanceof Expr.LocalDir ld) {
            emitLocalDirComponent(c, ld); mv.visitInsn(D2F);
        } else if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.FLOAT);
        } else {
            emitExprAsDouble(c, expr); mv.visitInsn(D2F);
        }
    }

    private void emitExprAsBool(MethodEmitCtx c, Expr expr) {
        MethodVisitor mv = c.mv;
        if (expr instanceof Expr.Const con) { mv.visitInsn(con.asBool() ? ICONST_1 : ICONST_0); return; }
        if (expr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l) {
            LocalSlotInfo info = c.layout.irLocals.get(l.id());
            if (info != null) {
                switch (info.type()) {
                    case BOOL -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); return; }
                    case INT -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); convertStackType(mv, ValueType.INT, ValueType.BOOL); return; }
                    case FLOAT -> { mv.visitVarInsn(FLOAD, info.jvmSlot()); convertStackType(mv, ValueType.FLOAT, ValueType.BOOL); return; }
                    case DOUBLE -> { mv.visitVarInsn(DLOAD, info.jvmSlot()); convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL); return; }
                    default -> { mv.visitVarInsn(ALOAD, info.jvmSlot()); convertStackType(mv, ValueType.OBJECT, ValueType.BOOL); return; }
                }
            }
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
        if (expr instanceof Expr.Query q && q.type() == ValueType.STRING) {
            emitGenericOpDescCall(c, q.desc(), q.args());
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
        if (expr instanceof Expr.Query q && q.type() == ValueType.ENTITY) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            return;
        }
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
        if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            switch (q.type()) {
                case INT -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                case BOOL -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
                case DOUBLE -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                case FLOAT -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                case VOID -> mv.visitInsn(ACONST_NULL);
                default -> {}
            }
            return;
        }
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
        if (loc instanceof StateLoc.Local l) {
            LocalSlotInfo info = c.layout.irLocals.get(l.id());
            if (info == null) { mv.visitInsn(ICONST_0); return; }
            switch (info.type()) {
                case INT, BOOL -> mv.visitVarInsn(ILOAD, info.jvmSlot());
                case FLOAT -> { mv.visitVarInsn(FLOAD, info.jvmSlot()); mv.visitInsn(F2I); }
                case DOUBLE -> { mv.visitVarInsn(DLOAD, info.jvmSlot()); mv.visitInsn(D2I); }
                default -> mv.visitInsn(ICONST_0);
            }
        } else if (loc instanceof StateLoc.Ctx ctx) {
            switch (ctx.slot()) {
                case ANCHOR, FLAGS -> { mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); }
                case X -> { mv.visitVarInsn(DLOAD, L_X); mv.visitInsn(D2I); }
                case Y -> { mv.visitVarInsn(DLOAD, L_Y); mv.visitInsn(D2I); }
                case Z -> { mv.visitVarInsn(DLOAD, L_Z); mv.visitInsn(D2I); }
                case YAW -> { mv.visitVarInsn(FLOAD, L_YAW); mv.visitInsn(F2I); }
                case PITCH -> { mv.visitVarInsn(FLOAD, L_PITCH); mv.visitInsn(F2I); }
                default -> mv.visitInsn(ICONST_0);
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            switch (ef.field()) {
                case POS_X, POS_Y, POS_Z -> { emitLoadAsDouble(c, ef); mv.visitInsn(D2I); }
                case ROT_YAW, ROT_PITCH -> { emitLoadAsFloat(c, ef); mv.visitInsn(F2I); }
                default -> mv.visitInsn(ICONST_0);
            }
        } else if (loc instanceof StateLoc.Score sc) {
            int pIdx = c.lf.promotedIndexOf(sc.slot());
            if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
            else emitReadScoreSlot(c, sc.slot());
        } else {
            mv.visitInsn(ICONST_0);
        }
    }

    private void emitLoadAsDouble(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        if (loc instanceof StateLoc.Local l) {
            LocalSlotInfo info = c.layout.irLocals.get(l.id());
            if (info == null) { mv.visitInsn(DCONST_0); return; }
            switch (info.type()) {
                case DOUBLE -> mv.visitVarInsn(DLOAD, info.jvmSlot());
                case FLOAT -> { mv.visitVarInsn(FLOAD, info.jvmSlot()); mv.visitInsn(F2D); }
                case INT, BOOL -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitInsn(I2D); }
                default -> mv.visitInsn(DCONST_0);
            }
        } else if (loc instanceof StateLoc.Ctx ctx) {
            switch (ctx.slot()) {
                case X -> mv.visitVarInsn(DLOAD, L_X);
                case Y -> mv.visitVarInsn(DLOAD, L_Y);
                case Z -> mv.visitVarInsn(DLOAD, L_Z);
                case YAW -> { mv.visitVarInsn(FLOAD, L_YAW); mv.visitInsn(F2D); }
                case PITCH -> { mv.visitVarInsn(FLOAD, L_PITCH); mv.visitInsn(F2D); }
                case ANCHOR, FLAGS -> { mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitInsn(I2D); }
                default -> mv.visitInsn(DCONST_0);
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            if (ef.field() == EntityFieldId.ROT_YAW || ef.field() == EntityFieldId.ROT_PITCH) {
                emitLoadAsFloat(c, ef);
                mv.visitInsn(F2D);
                return;
            }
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
        } else if (loc instanceof StateLoc.Score sc) {
            emitLoadAsInt(c, sc); mv.visitInsn(I2D);
        } else {
            mv.visitInsn(DCONST_0);
        }
    }

    private void emitLoadAsFloat(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        if (loc instanceof StateLoc.Local l) {
            LocalSlotInfo info = c.layout.irLocals.get(l.id());
            if (info == null) { mv.visitInsn(FCONST_0); return; }
            switch (info.type()) {
                case FLOAT -> mv.visitVarInsn(FLOAD, info.jvmSlot());
                case DOUBLE -> { mv.visitVarInsn(DLOAD, info.jvmSlot()); mv.visitInsn(D2F); }
                case INT, BOOL -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitInsn(I2F); }
                default -> mv.visitInsn(FCONST_0);
            }
        } else if (loc instanceof StateLoc.Ctx ctx) {
            switch (ctx.slot()) {
                case YAW -> mv.visitVarInsn(FLOAD, L_YAW);
                case PITCH -> mv.visitVarInsn(FLOAD, L_PITCH);
                case X -> { mv.visitVarInsn(DLOAD, L_X); mv.visitInsn(D2F); }
                case Y -> { mv.visitVarInsn(DLOAD, L_Y); mv.visitInsn(D2F); }
                case Z -> { mv.visitVarInsn(DLOAD, L_Z); mv.visitInsn(D2F); }
                case ANCHOR, FLAGS -> { mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitInsn(I2F); }
                default -> mv.visitInsn(FCONST_0);
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            if (ef.field() == EntityFieldId.POS_X || ef.field() == EntityFieldId.POS_Y || ef.field() == EntityFieldId.POS_Z) {
                emitLoadAsDouble(c, ef);
                mv.visitInsn(D2F);
                return;
            }
            if (ef.field() == EntityFieldId.ROT_YAW || ef.field() == EntityFieldId.ROT_PITCH) {
                emitPushDirectEntityRef(c, ef.entity());
                String getter = ef.field() == EntityFieldId.ROT_YAW ? "getEntityYaw" : "getEntityPitch";
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), getter, "(" + abi.entityDesc() + ")F", false);
            } else {
                mv.visitInsn(FCONST_0);
            }
        } else if (loc instanceof StateLoc.Score sc) {
            emitLoadAsInt(c, sc); mv.visitInsn(I2F);
        } else {
            mv.visitInsn(FCONST_0);
        }
    }

    private void emitHasStateOntoStack(MethodEmitCtx c, StateLoc loc) {
        MethodVisitor mv = c.mv;
        if (loc instanceof StateLoc.Score sc) {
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
        } else if (loc instanceof StateLoc.Storage st) {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            emitConstDynamic(mv, c.pool.add(st.ns()), "Ljava/lang/Object;");
            emitConstDynamic(mv, c.pool.add(st.path()), "Ljava/lang/Object;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "storageExists",
                    "(" + abi.levelDesc() + "Ljava/lang/Object;Ljava/lang/Object;)Z", false);
        } else if (loc instanceof StateLoc.EntityPath ep) {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(mv, c.pool.add(ep.entity()), "Ljava/lang/Object;");
            emitConstDynamic(mv, c.pool.add(ep.path()), "Ljava/lang/Object;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "entityDataExists",
                    "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;)Z", false);
        } else {
            mv.visitInsn(ICONST_1);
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

    private void emitWriteNonPromotedScoreWithResult(MethodEmitCtx c, ScoreSlot slot, int valueLocal) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.SelfEntity) {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            mv.visitVarInsn(ILOAD, valueLocal);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setEntityScoreChecked",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;I)Z", false);
        } else {
            emitConstDynamic(mv, c.pool.add(((ScoreHolder.Named) slot.holder()).name()), "Ljava/lang/String;");
            emitConstDynamic(mv, c.pool.add(slot.objective()), "Ljava/lang/String;");
            mv.visitVarInsn(ILOAD, valueLocal);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setNamedScoreChecked",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)Z", false);
        }
        Label okLbl = new Label(), doneLbl = new Label();
        mv.visitJumpInsn(IFNE, okLbl);
        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
        mv.visitJumpInsn(GOTO, doneLbl);
        mv.visitLabel(okLbl);
        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
        mv.visitVarInsn(ILOAD, valueLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
        mv.visitLabel(doneLbl);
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
        if (e instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Local l) out.add(l.id());
            else collectLocLocals(ld.loc(), out);
        } else if (e instanceof Expr.HasState hs) {
            if (hs.loc() instanceof StateLoc.Local l) out.add(l.id());
            else collectLocLocals(hs.loc(), out);
        } else if (e instanceof Expr.Const con) {
            if (con.value() instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
        } else if (e instanceof Expr.Unary u) {
            collectExprLocals(u.operand(), out);
        } else if (e instanceof Expr.Binary b) {
            collectExprLocals(b.lhs(), out); collectExprLocals(b.rhs(), out);
        } else if (e instanceof Expr.InRange ir) {
            collectExprLocals(ir.value(), out);
        } else if (e instanceof Expr.LocalDir ld) {
            collectExprLocals(ld.yaw(), out); collectExprLocals(ld.pitch(), out);
            collectExprLocals(ld.lx(), out); collectExprLocals(ld.ly(), out); collectExprLocals(ld.lz(), out);
        } else if (e instanceof Expr.Vec3 v) {
            collectExprLocals(v.x(), out); collectExprLocals(v.y(), out); collectExprLocals(v.z(), out);
        } else if (e instanceof Expr.NbtTemplate nt) {
            collectNbtExprLocals(nt.template(), out);
        } else if (e instanceof Expr.Query q) {
            for (Expr a : q.args()) collectExprLocals(a, out);
        }
    }

    private static void collectNbtExprLocals(NbtValueExpr expr, Set<Integer> out) {
        if (expr == null) return;
        if (expr instanceof NbtValueExpr.FromEntity fe) {
            if (fe.target() instanceof EntityRef.EntityLocal el) out.add(el.localIndex());
        } else if (expr instanceof NbtValueExpr.MacroTemplateCompound c) {
            for (NbtValueExpr v : c.entries().values()) collectNbtExprLocals(v, out);
        } else if (expr instanceof NbtValueExpr.MacroTemplateList l) {
            for (NbtValueExpr v : l.elements()) collectNbtExprLocals(v, out);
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
        final int returnIntIrLocal;
        final boolean materializeCtxOnExit;

        MethodEmitCtx(MethodVisitor mv, LoweredFunction lf, LocalLayout layout, ConstPool.Builder pool,
                      CallSiteResolver resolver, Label[] blockLabels, boolean isMacro, int paramNamesConstId,
                      int returnIntIrLocal, boolean materializeCtxOnExit) {
            this.mv = mv; this.lf = lf; this.layout = layout; this.pool = pool;
            this.resolver = resolver; this.blockLabels = blockLabels;
            this.isMacro = isMacro; this.paramNamesConstId = paramNamesConstId;
            this.returnIntIrLocal = returnIntIrLocal;
            this.materializeCtxOnExit = materializeCtxOnExit;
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

        LocalLayout(boolean isMacro, LoweredFunction lf, int extraIntParamIrLocal) {
            int next = isMacro ? (L_MACRO + 1) : (L_DIM + 1);
            if (extraIntParamIrLocal >= 0) {
                irLocals.put(extraIntParamIrLocal, new LocalSlotInfo(next, ValueType.INT));
                next++;
            }
            this.lastSuccess = next++;
            this.lastResult = next++;
            this.dirtyMask = next; next += 2;
            this.presentMask = next; next += 2;
            this.promotedBase = next; next += lf.promotedSlots().size();
            for (var e : lf.localTypes().entrySet()) {
                if (e.getKey() == extraIntParamIrLocal) continue;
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
