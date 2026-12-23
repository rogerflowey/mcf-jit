package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.ShadowSpillPolicy;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.jit.abi.ShadowSpillMeta;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.lang.invoke.MutableCallSite;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles Layer-2 {@link LoweredFunction}s (from Orthogonal IR v2) into Java 21 ({@code V21}) JVM bytecode via OW2 ASM.
 * <p>
 * Architecture v2 highlights:
 * <ul>
 *   <li><b>Single-source-of-truth {@link RuntimeBridgeContract} &amp; multi-owner {@link RuntimeAbiSpec}</b> (ADR-4)</li>
 *   <li><b>Shared {@link ExprBytecodeEmitter}</b> converged with {@link PredicateBytecodeCompiler} (ADR-8)</li>
 *   <li><b>Zero-cost JVM exception-table {@code SlotFlush}</b> &amp; <b>safe stack-depth trampoline guard</b> (ADR-3)</li>
 *   <li><b>Generic Layer-2 CFG Region Outliner ({@link CfgMethodOutliner})</b> splitting ANY oversized
 *       {@code ForEachEntity}, {@code If}, {@code SwitchCase}, {@code Loop} with live locals, or giant block
 *       cleanly below {@link #splitBudgetBytes} (&lt; 5,500 B &ll; C2 HugeMethodLimit=8,000 B) (ADR-5)</li>
 *   <li><b>ZERO {@code net.minecraft.*} references</b></li>
 * </ul>
 */
public final class McfBytecodeCompiler {

    public static final int DEFAULT_SPLIT_BUDGET_BYTES = 5500;

    private static final AtomicInteger CLASS_SEQ = new AtomicInteger(1);

    private static final Handle CALLSITE_BSM = new Handle(
            H_INVOKESTATIC,
            Type.getInternalName(CallSiteBootstrap.class),
            "linkCallSite",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;I)Ljava/lang/invoke/CallSite;",
            false
    );

    // Fixed parameter JVM local slots (package-private for CfgMethodOutliner)
    static final int L_STATE    = 0;
    static final int L_LEVEL    = 1;
    static final int L_EXECUTOR = 2;
    static final int L_X        = 3; // double (3, 4)
    static final int L_Y        = 5; // double (5, 6)
    static final int L_Z        = 7; // double (7, 8)
    static final int L_YAW      = 9; // float
    static final int L_PITCH    = 10; // float
    static final int L_FLAGS    = 11; // int
    static final int L_MACRO    = 12; // Object[] (only present for STRUCTURED_MACRO)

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

    /**
     * Result of Wave R3 single-class fused Parse+IR compilation ({@link #compileFusedMacro}):
     * ONE unloadable HiddenClass implementing {@link FusedMacroPrologueSpec#interfaceInternalName()}
     * with Phase-1 guards/extraction directly invoking Phase-2 IR-ASM via intra-class {@code INVOKESTATIC}
     * (zero {@code MethodHandle.invokeExact}, and when {@code unboxedHoles == true}: zero {@code Object[]}
     * allocation and zero primitive boxing!).
     */
    public record CompiledFusedArtifact(
            ResourceId functionId,
            String classInternalName,
            String entryMethodName,
            byte[] bytecode,
            ConstPool constPool,
            LoweredFunction lowered,
            boolean unboxedHoles,
            int methodCount,
            Map<String, Integer> methodBytecodeSizes
    ) {}

    private static final int MAX_UNBOXED_HOLE_PARAMS = 32;
    private static final Object[] EMPTY_HOLE_ARRAY = new Object[0];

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
        return compileLoweredWithNonProp(lowered, resolver, computeNonPropLoopsFromLowered(lowered, Set.of()));
    }

    /**
     * Explicitly compiles {@code lowered} via the generic Layer-2 {@link CfgMethodOutliner}.
     */
    public CompiledArtifact compileOutlined(LoweredFunction lowered, CallSiteResolver resolver) {
        boolean isMacro = lowered.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String className = makeClassName(lowered.id());
        return CfgMethodOutliner.compileOutlinedFunction(
                this, lowered, resolver, className, entryName, isMacro, splitBudgetBytes,
                computeNonPropLoopsFromLowered(lowered, Set.of()));
    }

    private CompiledArtifact compileLoweredSingle(
            LoweredFunction lowered, CallSiteResolver resolver, Map<Integer, int[]> nonPropMap
    ) {
        boolean isMacro = lowered.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(lowered.id());

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder pool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource(lowered.sourceFile(), null);

            emitLoweredMethod(cw, ACC_PUBLIC | ACC_STATIC, entryName, methodDesc, isMacro, lowered, pool, resolver,
                    -1, -1, false, nonPropMap, classState);
            emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!indexed && sizes.getOrDefault(entryName, 0) <= splitBudgetBytes
                    && pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            return new CompiledArtifact(lowered.id(), className, entryName, isMacro, bytes, pool.build(), lowered, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private CompiledArtifact compileLoweredWithNonProp(
            LoweredFunction lowered, CallSiteResolver resolver, Map<Integer, int[]> nonPropMap
    ) {
        try {
            CompiledArtifact single = compileLoweredSingle(lowered, resolver, nonPropMap);
            int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
            if (entrySize <= splitBudgetBytes) {
                return single;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to generic Layer-2 CFG Region Outliner!
        }
        boolean isMacro = lowered.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String className = makeClassName(lowered.id());
        return CfgMethodOutliner.compileOutlinedFunction(
                this, lowered, resolver, className, entryName, isMacro, splitBudgetBytes, nonPropMap);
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
        Set<Integer> nonPropLoopIds = collectNonPropLoopIds(fn.body());

        if (fn.body().ops().size() > 160) {
            CompiledArtifact split = compileSplitFunction(fn, pack, lowerer, effects, liveness, snapshots, resolver, null,
                    fn.body().ops().size() * 44, nonPropLoopIds);
            return ensureWithinSplitBudget(split, fn, pack, lowerer, effects, liveness, snapshots, resolver, nonPropLoopIds);
        }

        LoweredFunction full = lowerer.lower(fn, pack, effects, liveness, snapshots);
        Map<Integer, int[]> fullNonProp = computeNonPropLoopsFromLowered(full, nonPropLoopIds);

        if (fn.body().ops().size() >= 2) {
            try {
                CompiledArtifact single = compileLoweredSingle(full, resolver, fullNonProp);
                int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
                if (entrySize <= splitBudgetBytes) {
                    return single;
                }
                CompiledArtifact split = compileSplitFunction(fn, pack, lowerer, effects, liveness, snapshots, resolver,
                        full, entrySize, nonPropLoopIds);
                return ensureWithinSplitBudget(split, fn, pack, lowerer, effects, liveness, snapshots, resolver, nonPropLoopIds);
            } catch (MethodTooLargeException tooLarge) {
                CompiledArtifact split = compileSplitFunction(fn, pack, lowerer, effects, liveness, snapshots, resolver, full,
                        Math.max(tooLarge.getCodeSize(), fn.body().ops().size() * 120), nonPropLoopIds);
                return ensureWithinSplitBudget(split, fn, pack, lowerer, effects, liveness, snapshots, resolver, nonPropLoopIds);
            }
        }

        // Single-op function (e.g., giant Switch, guarded Switch, giant Loop, giant ForEachEntity, giant If)
        try {
            CompiledArtifact single = compileLoweredSingle(full, resolver, fullNonProp);
            int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
            if (entrySize <= splitBudgetBytes) {
                return single;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to switch/loop/CFG outlining
        }

        if (fn.body().ops().size() == 1) {
            IrOp root = fn.body().ops().get(0);
            SwitchWrapper swWrap = extractSwitchWrapper(root);
            if (swWrap != null) {
                try {
                    CompiledArtifact swArt = compileSplitSwitch(fn, swWrap, pack, lowerer, effects, liveness, snapshots, resolver, full);
                    if (allMethodsWithinBudget(swArt)) return swArt;
                } catch (MethodTooLargeException ignored) {
                    // Giant single switch case -> fall through to generic CFG Region Outliner!
                }
            }
            if (root instanceof IrOp.Loop loop) {
                try {
                    CompiledArtifact splitLoop = tryCompileSplitLoop(fn, loop, pack, lowerer, effects, liveness, snapshots, resolver, full);
                    if (splitLoop != null && allMethodsWithinBudget(splitLoop)) {
                        return splitLoop;
                    }
                } catch (MethodTooLargeException ignored) {
                    // Fall through to generic CFG Region Outliner!
                }
            }
        }
        // Generic Layer-2 CFG Region Outliner handles ALL remaining oversized structures (ForEachEntity, If, Loop with live locals, giant SwitchCase)!
        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String className = makeClassName(fn.id());
        return CfgMethodOutliner.compileOutlinedFunction(
                this, full, resolver, className, entryName, isMacro, splitBudgetBytes, fullNonProp);
    }

    // =========================================================================
    // Wave R3: Single-Class Unboxed Parse+IR Fusion Compiler
    // =========================================================================

    /**
     * Compiles a Tier-4 fused macro shape into ONE single unloadable HiddenClass containing BOTH
     * the Phase-1 guard/extraction prologue ({@code prologueSpec}) AND the Phase-2 Orthogonal IR v2
     * CFG bytecode ({@code fn}).
     * <p>
     * Automatically selects **Unboxed Register Mode** (ZERO {@code Object[]} allocation, ZERO
     * primitive boxing, direct {@code ILOAD}/{@code DLOAD}/{@code FLOAD}/{@code ALOAD} hole reads)
     * whenever the lowered IR does not require a runtime {@code Object[]} macro-args array and fits
     * within {@link #splitBudgetBytes}; otherwise falls back seamlessly to **Single-Class Boxed
     * Mode** (including {@link CfgMethodOutliner} for oversized functions), STILL in ONE HiddenClass
     * with direct intra-class {@code INVOKESTATIC} and zero {@code MethodHandle.invokeExact}.
     */
    public CompiledFusedArtifact compileFusedMacro(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            CallSiteResolver resolver,
            FusedMacroPrologueSpec prologueSpec
    ) {
        return compileFusedMacro(
                fn, pack, lowerer, effects, liveness,
                SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects),
                resolver, prologueSpec);
    }

    public CompiledFusedArtifact compileFusedMacro(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            FusedMacroPrologueSpec prologueSpec
    ) {
        Objects.requireNonNull(fn, "fn");
        Objects.requireNonNull(prologueSpec, "prologueSpec");

        boolean writeBackLastResult = prologueSpec.writeBackLastResultToState();
        SemanticToCfgLowerer effectiveLowerer = writeBackLastResult
                ? lowerer.withCaptureTopLevelResult(true) : lowerer;

        Set<Integer> nonPropLoopIds = collectNonPropLoopIds(fn.body());
        LoweredFunction full = effectiveLowerer.lower(fn, pack, effects, liveness, snapshots);
        Map<Integer, int[]> fullNonProp = computeNonPropLoopsFromLowered(full, nonPropLoopIds);

        int holeCount = prologueSpec.holeCount();
        ValueType[] holeTypes = new ValueType[holeCount];
        for (int k = 0; k < holeCount; k++) {
            holeTypes[k] = normalizeHoleStorageType(prologueSpec.holeStorageType(k));
        }

        boolean eligibleUnboxed = holeCount <= MAX_UNBOXED_HOLE_PARAMS
                && fn.body().ops().size() <= 160
                && !hasIncompatibleUnboxedMacroArg(full, holeTypes);

        if (eligibleUnboxed) {
            boolean needsLazyMacroArray = needsLazyMacroArgsArray(full);
            try {
                CompiledFusedArtifact unboxed = compileFusedSingleUnboxed(
                        full, resolver, fullNonProp, prologueSpec, holeTypes, needsLazyMacroArray, writeBackLastResult);
                int bodySize = unboxed.methodBytecodeSizes().getOrDefault("runFused", 0);
                int entrySize = unboxed.methodBytecodeSizes().getOrDefault(prologueSpec.entryMethodName(), 0);
                if (bodySize <= splitBudgetBytes && entrySize <= 60_000) {
                    return unboxed;
                }
            } catch (MethodTooLargeException ignored) {
                // Fall through to boxed / outlined single-class emission
            }
        }

        try {
            CompiledFusedArtifact boxed = compileFusedSingleBoxed(
                    full, resolver, fullNonProp, prologueSpec, writeBackLastResult);
            int bodySize = boxed.methodBytecodeSizes().getOrDefault("runMacro", 0);
            if (bodySize <= splitBudgetBytes) {
                return boxed;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to generic Layer-2 CFG Region Outliner inside the SAME HiddenClass!
        }

        String className = makeClassName(fn.id());
        CompiledArtifact outlined = CfgMethodOutliner.compileOutlinedFunction(
                this, full, resolver, className, "runMacro", true, splitBudgetBytes, fullNonProp, prologueSpec);
        return new CompiledFusedArtifact(
                fn.id(), className, prologueSpec.entryMethodName(),
                outlined.bytecode(), outlined.constPool(), full,
                false, outlined.methodCount(), outlined.methodBytecodeSizes());
    }

    private CompiledFusedArtifact compileFusedSingleUnboxed(
            LoweredFunction lowered,
            CallSiteResolver resolver,
            Map<Integer, int[]> nonPropMap,
            FusedMacroPrologueSpec spec,
            ValueType[] holeTypes,
            boolean needsLazyMacroArray,
            boolean writeBackLastResult
    ) {
        String className = makeClassName(lowered.id());
        String runFusedDesc = buildUnboxedFusedDesc(abi.plainMethodDesc(), holeTypes);
        String boxHelperDesc = (needsLazyMacroArray && holeTypes.length > 0)
                ? buildBoxMacroArgsHelperDesc(holeTypes) : null;

        int holeCount = holeTypes.length;
        EmitTargetContext.LocalSlot[] runFusedHoleSlots = new EmitTargetContext.LocalSlot[holeCount];
        int paramNext = L_FLAGS + 1;
        for (int k = 0; k < holeCount; k++) {
            runFusedHoleSlots[k] = new EmitTargetContext.LocalSlot(paramNext, holeTypes[k]);
            paramNext += holeTypes[k].isWideJvmSlot() ? 2 : 1;
        }
        int extraParamSlots = paramNext - (L_FLAGS + 1);

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder pool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, spec.frameClassLoader());
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    new String[]{spec.interfaceInternalName()});
            cw.visitSource(lowered.sourceFile(), null);

            spec.emitFieldsAndCtor(cw, className);
            emitFusedUnboxedTryExecuteMethod(cw, className, "runFused", runFusedDesc, spec, holeTypes, pool, classState);
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "runFused", runFusedDesc, false, lowered,
                    pool, resolver, -1, -1, false, nonPropMap, classState, extraParamSlots, runFusedHoleSlots,
                    needsLazyMacroArray, boxHelperDesc, writeBackLastResult);
            if (boxHelperDesc != null) {
                emitBoxMacroArgsHelper(cw, holeTypes, boxHelperDesc);
            }
            emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!indexed && sizes.getOrDefault("runFused", 0) <= splitBudgetBytes
                    && pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            return new CompiledFusedArtifact(
                    lowered.id(), className, spec.entryMethodName(),
                    bytes, pool.build(), lowered, true, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private CompiledFusedArtifact compileFusedSingleBoxed(
            LoweredFunction lowered,
            CallSiteResolver resolver,
            Map<Integer, int[]> nonPropMap,
            FusedMacroPrologueSpec spec,
            boolean writeBackLastResult
    ) {
        String className = makeClassName(lowered.id());
        String runMacroDesc = abi.macroMethodDesc();

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder pool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, spec.frameClassLoader());
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    new String[]{spec.interfaceInternalName()});
            cw.visitSource(lowered.sourceFile(), null);

            spec.emitFieldsAndCtor(cw, className);
            emitFusedBoxedTryExecuteMethod(cw, className, "runMacro", runMacroDesc, spec, pool, classState);
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "runMacro", runMacroDesc, true, lowered,
                    pool, resolver, -1, -1, false, nonPropMap, classState, 0, null,
                    false, null, writeBackLastResult);
            emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!indexed && sizes.getOrDefault("runMacro", 0) <= splitBudgetBytes
                    && pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            return new CompiledFusedArtifact(
                    lowered.id(), className, spec.entryMethodName(),
                    bytes, pool.build(), lowered, false, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private void emitFusedUnboxedTryExecuteMethod(
            ClassWriter cw,
            String className,
            String phase2MethodName,
            String phase2MethodDesc,
            FusedMacroPrologueSpec spec,
            ValueType[] holeTypes,
            ConstPool.Builder pool,
            ClassEmitState classState
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, spec.entryMethodName(), spec.entryMethodDesc(), null, null);
        mv.visitCode();
        Label deoptLabel = new Label();

        int holeCount = holeTypes.length;
        int[] holeLocals = new int[holeCount];
        int nextLocal = spec.firstFreeLocal();
        for (int k = 0; k < holeCount; k++) {
            holeLocals[k] = nextLocal;
            nextLocal += holeTypes[k].isWideJvmSlot() ? 2 : 1;
        }

        FusedMacroPrologueSpec.ConstEmitter constEmitter = makePhase1ConstEmitter(pool, classState);
        boolean deoptRef = spec.emitPhase1Body(
                mv, className, constEmitter, holeTypes, holeLocals, -1, nextLocal, deoptLabel);

        emitPushFusedContextArgs(mv, spec);
        for (int k = 0; k < holeCount; k++) {
            switch (holeTypes[k]) {
                case INT, BOOL -> mv.visitVarInsn(ILOAD, holeLocals[k]);
                case DOUBLE -> mv.visitVarInsn(DLOAD, holeLocals[k]);
                case FLOAT -> mv.visitVarInsn(FLOAD, holeLocals[k]);
                default -> mv.visitVarInsn(ALOAD, holeLocals[k]);
            }
        }
        mv.visitMethodInsn(INVOKESTATIC, className, phase2MethodName, phase2MethodDesc, false);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);
        if (deoptRef) {
            mv.visitLabel(deoptLabel);
            mv.visitInsn(ICONST_0);
            mv.visitInsn(IRETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    void emitFusedBoxedTryExecuteMethod(
            ClassWriter cw,
            String className,
            String phase2MethodName,
            String phase2MethodDesc,
            FusedMacroPrologueSpec spec,
            ConstPool.Builder pool,
            ClassEmitState classState
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, spec.entryMethodName(), spec.entryMethodDesc(), null, null);
        mv.visitCode();
        Label deoptLabel = new Label();

        int holeCount = spec.holeCount();
        int holeArrayLocal = spec.firstFreeLocal();
        FusedMacroPrologueSpec.ConstEmitter constEmitter = makePhase1ConstEmitter(pool, classState);
        if (holeCount == 0) {
            constEmitter.emitConst(mv, EMPTY_HOLE_ARRAY, "[Ljava/lang/Object;");
        } else {
            ExprBytecodeEmitter.pushInt(mv, holeCount);
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
        }
        mv.visitVarInsn(ASTORE, holeArrayLocal);

        boolean deoptRef = spec.emitPhase1Body(
                mv, className, constEmitter, null, null, holeArrayLocal, holeArrayLocal + 1, deoptLabel);

        emitPushFusedContextArgs(mv, spec);
        mv.visitVarInsn(ALOAD, holeArrayLocal);
        mv.visitMethodInsn(INVOKESTATIC, className, phase2MethodName, phase2MethodDesc, false);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);
        if (deoptRef) {
            mv.visitLabel(deoptLabel);
            mv.visitInsn(ICONST_0);
            mv.visitInsn(IRETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private void emitPushFusedContextArgs(MethodVisitor mv, FusedMacroPrologueSpec spec) {
        mv.visitVarInsn(ALOAD, spec.execStateLocal());
        if (!"java/lang/Object".equals(abi.execStateInternalName())) {
            mv.visitTypeInsn(CHECKCAST, abi.execStateInternalName());
        }
        mv.visitVarInsn(ALOAD, spec.levelLocal());
        if (!"java/lang/Object".equals(abi.levelInternalName())) {
            mv.visitTypeInsn(CHECKCAST, abi.levelInternalName());
        }
        mv.visitVarInsn(ALOAD, spec.executorLocal());
        if (!"java/lang/Object".equals(abi.entityInternalName())) {
            mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
        }
        mv.visitVarInsn(DLOAD, spec.xLocal());
        mv.visitVarInsn(DLOAD, spec.yLocal());
        mv.visitVarInsn(DLOAD, spec.zLocal());
        mv.visitVarInsn(FLOAD, spec.yawLocal());
        mv.visitVarInsn(FLOAD, spec.pitchLocal());
        mv.visitVarInsn(ILOAD, spec.flagsLocal());
    }

    private static FusedMacroPrologueSpec.ConstEmitter makePhase1ConstEmitter(
            ConstPool.Builder pool, ClassEmitState classState
    ) {
        IdentityHashMap<Object, Integer> identityIds = new IdentityHashMap<>();
        boolean indexed = classState != null && classState.useIndexedConstPool;
        return (mv, value, descriptor) -> {
            Integer existing = identityIds.get(value);
            int id;
            if (existing != null) {
                id = existing;
            } else {
                id = pool.addUnique(value);
                identityIds.put(value, id);
            }
            ExprBytecodeEmitter.emitConstDynamic(mv, id, descriptor, indexed);
        };
    }

    private static ValueType normalizeHoleStorageType(ValueType vt) {
        if (vt == null) {
            return ValueType.OBJECT;
        }
        return switch (vt) {
            case INT, BOOL, DOUBLE, FLOAT, STRING -> vt;
            default -> ValueType.OBJECT;
        };
    }

    private static String buildUnboxedFusedDesc(String plainMethodDesc, ValueType[] holeTypes) {
        int closeParen = plainMethodDesc.lastIndexOf(')');
        StringBuilder sb = new StringBuilder(plainMethodDesc.length() + holeTypes.length * 18);
        sb.append(plainMethodDesc, 0, closeParen);
        for (ValueType vt : holeTypes) {
            switch (vt) {
                case INT -> sb.append('I');
                case BOOL -> sb.append('Z');
                case DOUBLE -> sb.append('D');
                case FLOAT -> sb.append('F');
                case STRING -> sb.append("Ljava/lang/String;");
                default -> sb.append("Ljava/lang/Object;");
            }
        }
        sb.append(plainMethodDesc, closeParen, plainMethodDesc.length());
        return sb.toString();
    }

    private static String buildBoxMacroArgsHelperDesc(ValueType[] holeTypes) {
        StringBuilder sb = new StringBuilder(holeTypes.length * 18 + 24);
        sb.append('(');
        for (ValueType vt : holeTypes) {
            switch (vt) {
                case INT -> sb.append('I');
                case BOOL -> sb.append('Z');
                case DOUBLE -> sb.append('D');
                case FLOAT -> sb.append('F');
                case STRING -> sb.append("Ljava/lang/String;");
                default -> sb.append("Ljava/lang/Object;");
            }
        }
        sb.append(")[Ljava/lang/Object;");
        return sb.toString();
    }

    private static void emitBoxMacroArgsHelper(ClassWriter cw, ValueType[] holeTypes, String boxHelperDesc) {
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "$boxMacroArgs", boxHelperDesc, null, null);
        mv.visitCode();
        ExprBytecodeEmitter.pushInt(mv, holeTypes.length);
        mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
        int paramSlot = 0;
        for (int k = 0; k < holeTypes.length; k++) {
            mv.visitInsn(DUP);
            ExprBytecodeEmitter.pushInt(mv, k);
            switch (holeTypes[k]) {
                case INT -> {
                    mv.visitVarInsn(ILOAD, paramSlot);
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                    paramSlot += 1;
                }
                case BOOL -> {
                    mv.visitVarInsn(ILOAD, paramSlot);
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
                    paramSlot += 1;
                }
                case DOUBLE -> {
                    mv.visitVarInsn(DLOAD, paramSlot);
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                    paramSlot += 2;
                }
                case FLOAT -> {
                    mv.visitVarInsn(FLOAD, paramSlot);
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                    paramSlot += 1;
                }
                default -> {
                    mv.visitVarInsn(ALOAD, paramSlot);
                    paramSlot += 1;
                }
            }
            mv.visitInsn(AASTORE);
        }
        mv.visitInsn(ARETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * Checks whether any {@link Expr.MacroArg} in {@code lf} requires runtime string/object-to-primitive
     * coercion that cannot be read directly from unboxed {@code holeTypes[]}.
     */
    private static boolean hasIncompatibleUnboxedMacroArg(LoweredFunction lf, ValueType[] holeTypes) {
        for (BasicBlock block : lf.blocks()) {
            for (LoweredInst inst : block.instructions()) {
                if (instHasIncompatibleUnboxedMacroArg(inst, lf, holeTypes)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean instHasIncompatibleUnboxedMacroArg(LoweredInst inst, LoweredFunction lf, ValueType[] holeTypes) {
        if (inst instanceof LoweredInst.WriteStateInst ws) {
            boolean expectStr = ws.target() instanceof StateLoc.Local l && l.type() == ValueType.STRING;
            return exprHasIncompatibleUnboxedMacroArg(ws.value(), lf, holeTypes, expectStr);
        }
        if (inst instanceof LoweredInst.IntrinsicInst ii) {
            List<OpDesc.ArgKind> kinds = ii.desc().argKinds();
            List<Expr> args = ii.args();
            for (int i = 0; i < args.size(); i++) {
                boolean expectStr = i < kinds.size() && kinds.get(i) == OpDesc.ArgKind.STRING;
                if (exprHasIncompatibleUnboxedMacroArg(args.get(i), lf, holeTypes, expectStr)) return true;
            }
            return false;
        }
        if (inst instanceof LoweredInst.CondBranch cb) {
            return exprHasIncompatibleUnboxedMacroArg(cb.cond(), lf, holeTypes, false);
        }
        if (inst instanceof LoweredInst.SwitchInst sw) {
            return exprHasIncompatibleUnboxedMacroArg(sw.scrutinee(), lf, holeTypes, false);
        }
        if (inst instanceof LoweredInst.CallInst ci) {
            for (Expr a : ci.args()) {
                if (exprHasIncompatibleUnboxedMacroArg(a, lf, holeTypes, false)) return true;
            }
            return false;
        }
        if (inst instanceof LoweredInst.ReturnInst ri) {
            return exprHasIncompatibleUnboxedMacroArg(ri.value(), lf, holeTypes, false);
        }
        return false;
    }

    private static boolean exprHasIncompatibleUnboxedMacroArg(
            Expr e, LoweredFunction lf, ValueType[] holeTypes, boolean expectString
    ) {
        if (e == null) return false;
        if (e instanceof Expr.MacroArg ma) {
            int idx = lf.paramIndex(ma.paramName());
            if (idx < 0 || idx >= holeTypes.length) {
                return true;
            }
            ValueType storage = holeTypes[idx];
            if (storage == ValueType.OBJECT || storage == ValueType.STRING) {
                if (ma.type() == ValueType.INT
                        || ma.type() == ValueType.DOUBLE
                        || ma.type() == ValueType.FLOAT
                        || ma.type() == ValueType.BOOL) {
                    return true;
                }
            }
            if (expectString || ma.type() == ValueType.STRING) {
                // Only STRING and INT preserve 100% Vanilla MacroFunction.stringify parity without runtime helper
                // (DOUBLE/FLOAT need DecimalFormat trimming, BOOL may come from ByteTag, OBJECT may be StringTag/Tag).
                return storage != ValueType.STRING && storage != ValueType.INT;
            }
            return false;
        }
        if (e instanceof Expr.Const con) {
            if (con.value() instanceof Expr embedded) {
                return exprHasIncompatibleUnboxedMacroArg(embedded, lf, holeTypes, false);
            }
            if (con.value() instanceof NbtValueExpr nbt) {
                return nbtExprHasIncompatibleUnboxedMacroArg(nbt, lf, holeTypes);
            }
            return false;
        }
        if (e instanceof Expr.NbtTemplate nt) {
            return nbtExprHasIncompatibleUnboxedMacroArg(nt.template(), lf, holeTypes);
        }
        if (e instanceof Expr.Unary u) {
            return exprHasIncompatibleUnboxedMacroArg(u.operand(), lf, holeTypes, false);
        }
        if (e instanceof Expr.Binary b) {
            boolean strCmp = b.op().isComparison()
                    && (b.lhs().type() == ValueType.STRING || b.rhs().type() == ValueType.STRING);
            return exprHasIncompatibleUnboxedMacroArg(b.lhs(), lf, holeTypes, strCmp)
                    || exprHasIncompatibleUnboxedMacroArg(b.rhs(), lf, holeTypes, strCmp);
        }
        if (e instanceof Expr.InRange ir) {
            return exprHasIncompatibleUnboxedMacroArg(ir.value(), lf, holeTypes, false);
        }
        if (e instanceof Expr.LocalDir ld) {
            return exprHasIncompatibleUnboxedMacroArg(ld.yaw(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(ld.pitch(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(ld.lx(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(ld.ly(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(ld.lz(), lf, holeTypes, false);
        }
        if (e instanceof Expr.Vec3 v) {
            return exprHasIncompatibleUnboxedMacroArg(v.x(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(v.y(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(v.z(), lf, holeTypes, false);
        }
        if (e instanceof Expr.Query q) {
            List<OpDesc.ArgKind> kinds = q.desc().argKinds();
            List<Expr> args = q.args();
            for (int i = 0; i < args.size(); i++) {
                boolean argStr = i < kinds.size() && kinds.get(i) == OpDesc.ArgKind.STRING;
                if (exprHasIncompatibleUnboxedMacroArg(args.get(i), lf, holeTypes, argStr)) return true;
            }
        }
        return false;
    }

    private static boolean nbtExprHasIncompatibleUnboxedMacroArg(
            NbtValueExpr nbt, LoweredFunction lf, ValueType[] holeTypes
    ) {
        if (nbt == null) return false;
        if (nbt instanceof NbtValueExpr.StringSlice ss) {
            return nbtExprHasIncompatibleUnboxedMacroArg(ss.source(), lf, holeTypes)
                    || exprHasIncompatibleUnboxedMacroArg(ss.start(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(ss.end(), lf, holeTypes, false);
        }
        if (nbt instanceof NbtValueExpr.MacroTemplateCompound c) {
            for (NbtValueExpr v : c.entries().values()) {
                if (nbtExprHasIncompatibleUnboxedMacroArg(v, lf, holeTypes)) return true;
            }
            return false;
        }
        if (nbt instanceof NbtValueExpr.MacroTemplateList l) {
            for (NbtValueExpr v : l.elements()) {
                if (nbtExprHasIncompatibleUnboxedMacroArg(v, lf, holeTypes)) return true;
            }
            return false;
        }
        return false;
    }

    /**
     * Sound fail-closed check deciding whether ANY instruction in {@code lf} may materialize a
     * runtime {@code Object[]} macro-args array on demand (e.g. {@code TEMPLATE_ACTION_CMD},
     * {@code MACRO_TEMPLATE_LINE}, {@code MacroHolder}/{@code MacroEntity}/{@code NbtValueExpr.MacroParam},
     * or indirect/dynamic macro calls). When {@code true} in unboxed register mode, {@code runFused}
     * keeps Phase 1 and all native IR lines 100% unboxed and materializes the {@code Object[]}
     * lazily once via {@code $boxMacroArgs} strictly on paths that reach such an instruction!
     */
    private static boolean needsLazyMacroArgsArray(LoweredFunction lf) {
        for (BasicBlock block : lf.blocks()) {
            for (LoweredInst inst : block.instructions()) {
                if (instNeedsLazyMacroArgs(inst)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean opDescCallNeedsMacroArray(OpDesc desc, List<Expr> args) {
        if (!desc.needsMacroContext()) {
            return false;
        }
        if (desc == OpRegistry.TEMPLATE_ACTION_CMD || desc == OpRegistry.MACRO_TEMPLATE_LINE) {
            return true;
        }
        for (Expr arg : args) {
            if (arg instanceof Expr.Const con && payloadNeedsMacroArray(con.value())) {
                return true;
            }
        }
        return false;
    }

    private static boolean instNeedsLazyMacroArgs(LoweredInst inst) {
        if (inst instanceof LoweredInst.WriteStateInst ws) {
            return locNeedsMacroArray(ws.target()) || exprNeedsLazyMacroArray(ws.value());
        }
        if (inst instanceof LoweredInst.IntrinsicInst ii) {
            if (opDescCallNeedsMacroArray(ii.desc(), ii.args())) {
                return true;
            }
            for (Expr arg : ii.args()) {
                if (exprNeedsLazyMacroArray(arg)) {
                    return true;
                }
            }
            return false;
        }
        if (inst instanceof LoweredInst.StoreCommit sc) {
            return locNeedsMacroArray(sc.sink());
        }
        if (inst instanceof LoweredInst.CondBranch cb) {
            return exprNeedsLazyMacroArray(cb.cond());
        }
        if (inst instanceof LoweredInst.SwitchInst sw) {
            return exprNeedsLazyMacroArray(sw.scrutinee());
        }
        if (inst instanceof LoweredInst.CallInst ci) {
            if (ci.target() instanceof Callee.DynamicTarget) {
                return true;
            }
            if (ci.target() instanceof Callee.DynamicMacro || ci.target() instanceof Callee.TagMacro) {
                if (macroCallDescNeedsCallerArgs(ci.macroDesc(), ci.target())) {
                    return true;
                }
            }
            if (ci.target() instanceof Callee.ParamMacro pm) {
                boolean directBound = ci.prepackedStaticMacroArgs() != null
                        || (pm.argStorageNs() == null && pm.argEntityTarget() == null
                                && ci.macroDesc() != null && ci.macroDesc().argBlockPos() == null);
                if (!directBound && macroCallDescNeedsCallerArgs(ci.macroDesc(), pm)) {
                    return true;
                }
            }
            for (Expr a : ci.args()) {
                if (exprNeedsLazyMacroArray(a)) {
                    return true;
                }
            }
            return false;
        }
        if (inst instanceof LoweredInst.ReturnInst ri) {
            return exprNeedsLazyMacroArray(ri.value());
        }
        return false;
    }

    private static boolean exprNeedsLazyMacroArray(Expr e) {
        if (e == null) {
            return false;
        }
        if (e instanceof Expr.NbtTemplate nt) {
            return payloadNeedsMacroArray(nt.template());
        }
        if (e instanceof Expr.Load ld) {
            return locNeedsMacroArray(ld.loc());
        }
        if (e instanceof Expr.HasState hs) {
            return locNeedsMacroArray(hs.loc());
        }
        if (e instanceof Expr.Unary u) {
            return exprNeedsLazyMacroArray(u.operand());
        }
        if (e instanceof Expr.Binary b) {
            return exprNeedsLazyMacroArray(b.lhs()) || exprNeedsLazyMacroArray(b.rhs());
        }
        if (e instanceof Expr.InRange ir) {
            return exprNeedsLazyMacroArray(ir.value());
        }
        if (e instanceof Expr.LocalDir ld) {
            return exprNeedsLazyMacroArray(ld.yaw())
                    || exprNeedsLazyMacroArray(ld.pitch())
                    || exprNeedsLazyMacroArray(ld.lx())
                    || exprNeedsLazyMacroArray(ld.ly())
                    || exprNeedsLazyMacroArray(ld.lz());
        }
        if (e instanceof Expr.Vec3 v) {
            return exprNeedsLazyMacroArray(v.x())
                    || exprNeedsLazyMacroArray(v.y())
                    || exprNeedsLazyMacroArray(v.z());
        }
        if (e instanceof Expr.Query q) {
            if (opDescCallNeedsMacroArray(q.desc(), q.args())) {
                return true;
            }
            for (Expr a : q.args()) {
                if (exprNeedsLazyMacroArray(a)) {
                    return true;
                }
            }
        }
        return false;
    }

    static boolean locNeedsMacroArray(StateLoc loc) {
        if (loc instanceof StateLoc.Score sc) {
            return payloadNeedsMacroArray(sc.slot());
        }
        if (loc instanceof StateLoc.Storage st) {
            return payloadNeedsMacroArray(st.path());
        }
        if (loc instanceof StateLoc.EntityField ef) {
            return payloadNeedsMacroArray(ef.entity());
        }
        if (loc instanceof StateLoc.EntityTag et) {
            return payloadNeedsMacroArray(et.entity());
        }
        if (loc instanceof StateLoc.EntityPath ep) {
            return payloadNeedsMacroArray(ep.entity()) || payloadNeedsMacroArray(ep.path());
        }
        if (loc instanceof StateLoc.BlockPath bp) {
            return payloadNeedsMacroArray(bp.path());
        }
        return false;
    }

    static boolean payloadNeedsMacroArray(Object payload) {
        if (payload == null
                || payload instanceof String
                || payload instanceof Number
                || payload instanceof Boolean
                || payload instanceof Enum<?>
                || payload instanceof ResourceId
                || payload instanceof BlockMatcher
                || payload instanceof NbtValue
                || payload instanceof DoubleRange
                || payload instanceof ScoreRange
                || payload instanceof SelectorPlan
                || payload instanceof EntityRef.Self
                || payload instanceof EntityRef.SingleSelector
                || payload instanceof EntityRef.EntityLocal
                || payload instanceof ScoreHolder.Named
                || payload instanceof ScoreHolder.SelfEntity
                || payload instanceof ScoreHolder.Selected
                || payload instanceof NbtValueExpr.Literal
                || payload instanceof NbtValueExpr.None) {
            return false;
        }
        if (payload instanceof CompiledPath cp) {
            return cp.hasDynamicSegments();
        }
        if (payload instanceof CoordExpr ce) {
            return ce.x().isMacro() || ce.y().isMacro() || ce.z().isMacro();
        }
        if (payload instanceof ResourceIdTemplate
                || payload instanceof EntityRef.MacroEntity
                || payload instanceof ScoreHolder.MacroHolder
                || payload instanceof NbtValueExpr.MacroParam) {
            return true;
        }
        if (payload instanceof ScoreSlot ss) {
            return ss.hasDynamicObjective() || payloadNeedsMacroArray(ss.holder());
        }
        if (payload instanceof NbtValueExpr.FromStorage fs) {
            return payloadNeedsMacroArray(fs.path());
        }
        if (payload instanceof NbtValueExpr.FromEntity fe) {
            return payloadNeedsMacroArray(fe.target()) || payloadNeedsMacroArray(fe.path());
        }
        if (payload instanceof NbtValueExpr.FromBlock fb) {
            return payloadNeedsMacroArray(fb.path());
        }
        if (payload instanceof NbtValueExpr.MacroTemplateCompound c) {
            for (NbtValueExpr v : c.entries().values()) {
                if (payloadNeedsMacroArray(v)) {
                    return true;
                }
            }
            return false;
        }
        if (payload instanceof NbtValueExpr.MacroTemplateList l) {
            for (NbtValueExpr v : l.elements()) {
                if (payloadNeedsMacroArray(v)) {
                    return true;
                }
            }
            return false;
        }
        // Fail closed on any unrecognized payload type (e.g. ParameterizedChainBlueprint)
        return true;
    }

    static boolean macroCallDescNeedsCallerArgs(
            SemanticToCfgLowerer.MacroCallDesc desc,
            Callee callee
    ) {
        if (callee instanceof Callee.ParamMacro pm) {
            if (payloadNeedsMacroArray(pm.argStoragePath())
                    || payloadNeedsMacroArray(pm.argEntityTarget())
                    || payloadNeedsMacroArray(pm.argEntityPath())) {
                return true;
            }
        } else if (callee instanceof Callee.DynamicMacro dm) {
            if (payloadNeedsMacroArray(dm.argStoragePath())
                    || payloadNeedsMacroArray(dm.argEntityTarget())
                    || payloadNeedsMacroArray(dm.argEntityPath())) {
                return true;
            }
        } else if (callee instanceof Callee.TagMacro tm) {
            if (payloadNeedsMacroArray(tm.argStoragePath())
                    || payloadNeedsMacroArray(tm.argEntityTarget())
                    || payloadNeedsMacroArray(tm.argEntityPath())
                    || payloadNeedsMacroArray(tm.argBlockPos())
                    || payloadNeedsMacroArray(tm.argBlockPath())) {
                return true;
            }
        }
        if (desc == null) {
            return false;
        }
        return payloadNeedsMacroArray(desc.argStoragePath())
                || payloadNeedsMacroArray(desc.argEntityTarget())
                || payloadNeedsMacroArray(desc.argEntityPath())
                || payloadNeedsMacroArray(desc.argBlockPos())
                || payloadNeedsMacroArray(desc.argBlockPath());
    }

    private boolean allMethodsWithinBudget(CompiledArtifact art) {
        if (art == null) return false;
        for (int sz : art.methodBytecodeSizes().values()) {
            if (sz > splitBudgetBytes) return false;
        }
        return true;
    }

    private CompiledArtifact ensureWithinSplitBudget(
            CompiledArtifact candidate,
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            Set<Integer> nonPropLoopIds
    ) {
        if (candidate != null && allMethodsWithinBudget(candidate)) {
            return candidate;
        }
        LoweredFunction full = (candidate != null && candidate.lowered() != null)
                ? candidate.lowered()
                : lowerer.lower(fn, pack, effects, liveness, snapshots);
        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String className = makeClassName(fn.id());
        return CfgMethodOutliner.compileOutlinedFunction(
                this, full, resolver, className, entryName, isMacro, splitBudgetBytes,
                computeNonPropLoopsFromLowered(full, nonPropLoopIds));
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
        return compileSplitSwitch(fn, List.of(), swWrap, pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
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

        boolean startIndexed = swWrap.sw().cases().size() > 1024;
        for (int pass = 0; pass < 2; pass++) {
            boolean indexed = startIndexed || pass == 1;
            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource(fn.sourceFile(), null);

            emitSplitSwitchIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "chunk$sw$",
                    methodDesc, isMacro, fn, prologueOps, swWrap, pack, lowerer, effects, liveness, snapshots,
                    resolver, sharedPool, classState);
            emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            if (!indexed && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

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
            ConstPool.Builder sharedPool,
            ClassEmitState classState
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
        AnalysisManager syntheticAm = new AnalysisManager();
        List<LoweredFunction> loweredBuckets = new ArrayList<>();
        List<Set<Integer>> bucketNonPropIds = new ArrayList<>();
        List<int[]> bucketRanges = new ArrayList<>();
        for (int b = 0; b < buckets.size(); b++) {
            List<IrOp.SwitchCase> slice = buckets.get(b);
            LoweredFunction lf = lowerSwitchBucket(fn, prologueOps, sw.sourceLine(), slice,
                    scrutParamLocalId, matchedFlagLocalId, pack, lowerer, effects, liveness, snapshots, syntheticAm);
            if (slice.size() > 1) {
                boolean oversized;
                try {
                    int sz = probeHelperBytecodeSize(bucketDesc, isMacro, lf, resolver,
                            scrutParamLocalId, matchedFlagLocalId, classState.useIndexedConstPool);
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
            IrOp.Switch sliceSw = new IrOp.Switch(Expr.ZERO_INT, slice, Region.EMPTY, sw.sourceLine());
            bucketNonPropIds.add(collectNonPropLoopIds(Region.of(sliceSw)));
            bucketRanges.add(new int[]{slice.get(0).key(), slice.get(slice.size() - 1).key()});
        }

        List<String> bucketNames = new ArrayList<>(loweredBuckets.size());
        for (int i = 0; i < loweredBuckets.size(); i++) {
            String name = helperPrefix + i;
            LoweredFunction blf = loweredBuckets.get(i);
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, name, bucketDesc, isMacro, blf,
                    sharedPool, resolver, scrutParamLocalId, matchedFlagLocalId, false,
                    computeNonPropLoopsFromLowered(blf, bucketNonPropIds.get(i)), classState);
            bucketNames.add(name);
        }

        String defaultMethodName = null;
        if (!sw.defaultBody().isEmpty()) {
            defaultMethodName = helperPrefix + "default";
            List<IrOp> defOps = new ArrayList<>(prologueOps.size() + sw.defaultBody().ops().size());
            defOps.addAll(prologueOps);
            defOps.addAll(sw.defaultBody().ops());
            Region defRegion = new Region(defOps);
            LoweredFunction defLf = lowerer.lower(fn.withBody(defRegion), pack, effects, liveness, snapshots);
            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, defaultMethodName, methodDesc, isMacro, defLf,
                    sharedPool, resolver, -1, -1, false,
                    computeNonPropLoopsFromLowered(defLf, collectNonPropLoopIds(defRegion)), classState);
        }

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
        LocalLayout layout = new LocalLayout(isMacro, dummyLf, -1, 0);
        int paramNamesCid = sharedPool.add(fn.params().stream().map(MacroParamSchema::name).toList());
        Label exitLbl = new Label();
        Label defaultLbl = defaultMethodName != null ? new Label() : exitLbl;
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, abi, dummyLf, layout, sharedPool, resolver,
                new Label[]{exitLbl}, isMacro, paramNamesCid, -1, false, Map.of(), classState);

        for (var e : layout.irLocals.entrySet()) {
            EmitTargetContext.LocalSlot info = e.getValue();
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
            if (lowerer.isStrictQuota() && swWrap.guardCountsQuota()) {
                emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, swWrap.guardLine()));
            }
            Label passLbl = new Label();
            ExprBytecodeEmitter.emitBranchOnExpr(emitCtx, swWrap.guard(), passLbl, exitLbl);
            mv.visitLabel(passLbl);
        }

        if (lowerer.isStrictQuota()) {
            emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, sw.sourceLine()));
        }

        int valLocal = layout.scratchInt0;
        ExprBytecodeEmitter.emitExprAsInt(emitCtx, sw.scrutinee());
        mv.visitVarInsn(ISTORE, valLocal);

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

    private static LoweredFunction lowerWithoutLayer2Opt(
            SemanticToCfgLowerer lowerer,
            IrFunction subFn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            AnalysisManager am
    ) {
        if (pack != null) {
            return lowerer.lowerOptimized(subFn, pack, am, CfgSsaOptimizer.Options.none());
        }
        return new SemanticToCfgLowerer(true, true, false, lowerer.isStrictQuota())
                .lower(subFn, null, effects, liveness, snapshots);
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
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            AnalysisManager syntheticAm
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
        // Disable Layer-2 DSE so synthetic matchedLoc writes (read only by ExitInst via returnIntIrLocal) are never deleted!
        LoweredFunction lf = lowerWithoutLayer2Opt(
                lowerer, fn.withBody(new Region(bodyOps)), pack, effects, liveness, snapshots, syntheticAm);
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
            int extraIntParamIrLocal, int returnIntIrLocal, boolean useIndexedConstPool
    ) {
        ConstPool.Builder pool = ConstPool.builder();
        String probeClassName = "com/mcfjit/jit/gen/Probe$Tmp";
        ClassEmitState classState = new ClassEmitState(probeClassName, useIndexedConstPool);
        ClassWriter cw = new SafeClassWriter(0);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, probeClassName, null, "java/lang/Object", null);
        emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "probe", desc, isMacro, lf, pool, resolver,
                extraIntParamIrLocal, returnIntIrLocal, false, Map.of(), classState);
        emitPendingClassHelpers(cw, classState);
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
            ExprBytecodeEmitter.pushInt(mv, range[0]);
            mv.visitJumpInsn(IF_ICMPLT, defaultLbl);
            mv.visitVarInsn(ILOAD, valLocal);
            ExprBytecodeEmitter.pushInt(mv, range[1]);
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
        ExprBytecodeEmitter.pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges, lo, mid, defaultLbl, exitLbl);
        mv.visitLabel(rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges, mid + 1, hi, defaultLbl, exitLbl);
    }

    // ---- Oversized Loop Body Splitting ----

    private record LoopStep(boolean isCtrlStep, List<IrOp> ops, boolean modifiesCtx) {}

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
        List<LoopStep> steps = partitionLoopBody(bodyOps);
        if (steps == null || steps.size() < 2) return null;

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource(fn.sourceFile(), null);

            emitSplitLoopIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "loop$",
                    methodDesc, isMacro, fn, loop, steps, pack, lowerer, effects, liveness, snapshots,
                    resolver, sharedPool, classState);
            emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            if (!indexed && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private static List<LoopStep> partitionLoopBody(List<IrOp> bodyOps) {
        int n = bodyOps.size();
        // O(total AST) local data-dependency check:
        // Every split loop helper (`loop$seg$*` / `loop$ctrl$*`) initializes all IR locals to 0/null at entry,
        // so reject splitting if ANY op free-uses a local without defining it first inside that op
        // (covers cross-op dependencies, same-op loop-carried locals like `L0 = L0 + 1`, and read-only pre-loop locals).
        Set<Integer> scratch = new HashSet<>();
        for (int i = 0; i < n; i++) {
            scratch.clear();
            collectOpFreeUsedLocals(bodyOps.get(i), scratch);
            if (!scratch.isEmpty()) {
                return null;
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
        if (op instanceof IrOp.Loop) return false;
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
            ConstPool.Builder sharedPool,
            ClassEmitState classState
    ) {
        String intRetDesc = methodDesc.substring(0, methodDesc.length() - 1) + "I";
        record EmittedStep(boolean isCtrl, List<String> chunkNames, boolean reloadCtx) {}
        List<EmittedStep> emitted = new ArrayList<>(steps.size());
        AnalysisManager syntheticAm = new AnalysisManager();
        int seq = 0;

        for (LoopStep step : steps) {
            if (!step.isCtrlStep()) {
                List<String> chunkNames = emitStraightLineChunksIntoClass(
                        cw, className, helperPrefix + "seg$" + (seq++) + "$",
                        methodDesc, isMacro, fn, step.ops(), step.modifiesCtx(),
                        pack, lowerer, effects, liveness, snapshots, resolver, sharedPool, classState);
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
                // Disable Layer-2 DSE/LICM so synthetic ctrlLoc writes and trailing Ctx writes (materialized on ExitInst) are never deleted!
                LoweredFunction ctrlLf = stripSyntheticLoopQuota(
                        lowerWithoutLayer2Opt(lowerer, fn.withBody(ctrlRegion), pack, effects, liveness, snapshots, syntheticAm));
                String ctrlName = helperPrefix + "ctrl$" + (seq++);
                emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, ctrlName, intRetDesc, isMacro, ctrlLf,
                        sharedPool, resolver, -1, ctrlLocalId, step.modifiesCtx(),
                        computeNonPropLoopsFromLowered(ctrlLf, collectNonPropLoopIds(ctrlRegion)), classState);
                emitted.add(new EmittedStep(true, List.of(ctrlName), step.modifiesCtx()));
            }
        }

        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), Map.of(), 0, 0, 1, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        LocalLayout layout = new LocalLayout(isMacro, dummyLf, -1, 0);
        int iterFlagSlot = layout.loopIterFlag(0);
        int ctrlTmpSlot = layout.scratchInt0;
        String st = abi.execStateInternalName();

        Label headerLbl = new Label();
        Label afterLoopLbl = new Label();
        Label exitLbl = new Label();
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, abi, dummyLf, layout, sharedPool, resolver,
                new Label[]{exitLbl}, isMacro, 0, -1, false, Map.of(), classState);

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
            ConstPool.Builder sharedPool,
            ClassEmitState classState
    ) {
        int chunkOpsCount = Math.max(1, Math.min(80, Math.max(1, splitBudgetBytes / 60)));
        List<int[]> spans = new ArrayList<>();
        for (int i = 0; i < ops.size(); i += chunkOpsCount) {
            spans.add(new int[]{i, Math.min(ops.size(), i + chunkOpsCount)});
        }
        List<String> names = new ArrayList<>();
        AnalysisManager syntheticAm = materializeOnExit ? new AnalysisManager() : null;
        int idx = 0;
        for (int s = 0; s < spans.size(); s++) {
            int lo = spans.get(s)[0], hi = spans.get(s)[1];
            List<IrOp> slice = ops.subList(lo, hi);
            // When materializeOnExit=true, disable Layer-2 DSE so trailing StateLoc.Ctx writes (materialized at ExitInst) are preserved!
            LoweredFunction lf = materializeOnExit
                    ? lowerWithoutLayer2Opt(lowerer, fn.withBody(new Region(slice)), pack, effects, liveness, snapshots, syntheticAm)
                    : lowerer.lower(fn.withBody(new Region(slice)), pack, effects, liveness, snapshots);
            if (hi - lo > 1) {
                boolean oversized;
                try {
                    int sz = probeHelperBytecodeSize(methodDesc, isMacro, lf, resolver, -1, -1, classState.useIndexedConstPool);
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
                    sharedPool, resolver, -1, -1, materializeOnExit,
                    computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(new Region(slice))), classState);
            names.add(name);
        }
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
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matLevel", "Ljava/lang/Object;");
        if (!abi.levelInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, abi.levelInternalName());
        }
        mv.visitVarInsn(ASTORE, L_LEVEL);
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
        if (!hasAnyLocalOrCtx(allOps)) {
            List<int[]> trivialUnits = new ArrayList<>(n);
            for (int i = 0; i < n; i++) trivialUnits.add(new int[]{i, i + 1});
            return new SplitPlan(trivialUnits, null, Map.of(), 0);
        }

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
                Set<Integer> writtenLocals = new HashSet<>();
                collectAllWrittenLocals(f.body(), writtenLocals);
                if (!writtenLocals.isEmpty()) {
                    sym.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Local l && writtenLocals.contains(l.id()));
                }
            } else {
                Set<Integer> writtenLocals = new HashSet<>();
                int[] writtenFineCtx = new int[1];
                collectAllWrittenState(op, writtenLocals, writtenFineCtx);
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
            List<IrOp> allOps, int startIdx, int endIdx, SplitPlan plan, ContextLivenessAnalysis liveness
    ) {
        List<IrOp> slice = allOps.subList(startIdx, endIdx);
        if (startIdx == 0 || plan.symAtBoundary() == null) {
            return slice;
        }
        Map<StateLoc, Expr> sym = plan.symAtBoundary().get(startIdx);
        if (sym == null) {
            return slice;
        }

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
            return sym.get(key);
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

    /**
     * Strips the synthetic fast-mode batched {@link LoweredInst.QuotaCheck} from the real loop
     * header block (found via the entry block's {@link LoweredInst.LoopMarkIter} + {@link LoweredInst.Jump},
     * NOT the exit block {@code blocks.get(1)}!).
     */
    static LoweredFunction stripSyntheticLoopQuota(LoweredFunction lf) {
        List<BasicBlock> blocks = lf.blocks();
        if (blocks.isEmpty()) return lf;

        // Locate the true loop header block jumped to after LoopMarkIter(0, true) in entry block 0
        int hdrBlockId = -1;
        List<LoweredInst> entryInsts = blocks.get(0).instructions();
        for (int i = 0; i + 1 < entryInsts.size(); i++) {
            if (entryInsts.get(i) instanceof LoweredInst.LoopMarkIter lm && lm.isFirstIter()
                    && entryInsts.get(i + 1) instanceof LoweredInst.Jump j) {
                hdrBlockId = j.targetBlockId();
                break;
            }
        }
        if (hdrBlockId < 0 || hdrBlockId >= blocks.size() || hdrBlockId == lf.exitBlockId()) {
            return lf;
        }
        BasicBlock hdr = blocks.get(hdrBlockId);
        List<LoweredInst> insts = hdr.instructions();
        if (insts.isEmpty() || !(insts.get(0) instanceof LoweredInst.QuotaCheck qc) || qc.strictOnly()) {
            return lf;
        }
        List<BasicBlock> newBlocks = new ArrayList<>(blocks);
        newBlocks.set(hdrBlockId, new BasicBlock(hdr.id(), insts.subList(1, insts.size())));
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
            int estimatedTotalSize,
            Set<Integer> nonPropLoopIds
    ) {
        List<IrOp> allOps = truncateAtTopLevelTerminator(fn.body().ops());
        // Run whole-function Layer-1 Mem2Reg+DSE uniformly ONCE before splitting any oversized function
        // into chunks so cross-chunk score propagation & dead-store elimination fire before outlining barriers.
        if (pack != null && !allOps.isEmpty()) {
            var preSplitAm = new com.mcfjit.ir.analysis.AnalysisManager()
                    .prepopulate(pack, effects, liveness);
            IrPack preSplitPack = new com.mcfjit.ir.pass.Mem2RegAndDsePass(lowerer.isStrictQuota())
                    .runOnFunction(pack, fn.id(), preSplitAm);
            IrFunction preSplitFn = preSplitPack.function(fn.id());
            if (preSplitFn != null && preSplitFn != fn) {
                fn = preSplitFn;
                pack = preSplitPack;
                allOps = truncateAtTopLevelTerminator(fn.body().ops());
                effects = preSplitAm.effects(pack);
                liveness = preSplitAm.contextLiveness(pack);
                snapshots = preSplitAm.snapshots(pack);
                fullLowered = null;
                nonPropLoopIds = collectNonPropLoopIds(fn.body());
            }
        }
        SplitPlan plan = buildReplayableSplitPlan(allOps, liveness);
        List<int[]> units = plan.unitRanges();

        if (units.size() <= 1) {
            TrailingSwitch ts = extractTrailingSwitchUnit(allOps);
            if (ts != null) {
                try {
                    CompiledArtifact swArt = compileSplitSwitch(fn, ts.prologue(), ts.swWrap(), pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
                    if (allMethodsWithinBudget(swArt)) return swArt;
                } catch (MethodTooLargeException ignored) {}
            }
            if (allOps.size() == 1 && allOps.get(0) instanceof IrOp.Loop loop) {
                try {
                    CompiledArtifact splitLoop = tryCompileSplitLoop(fn, loop, pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
                    if (splitLoop != null && allMethodsWithinBudget(splitLoop)) return splitLoop;
                } catch (MethodTooLargeException ignored) {}
            }
            LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
            return compileLoweredWithNonProp(lf, resolver, computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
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

        List<LoweredFunction> loweredChunks = new ArrayList<>(chunkUnitSpans.size());
        List<Boolean> specialSplit = new ArrayList<>(chunkUnitSpans.size());
        for (int c = 0; c < chunkUnitSpans.size(); c++) {
            loweredChunks.add(null);
            specialSplit.add(false);
        }

        boolean useIndexedConstPool = false;
        boolean finalPass = false;
        for (int attempt = 0; attempt < 20; attempt++) {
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
            ClassEmitState classState = new ClassEmitState(className, useIndexedConstPool);
            ClassWriter cw = finalPass ? new SafeClassWriter() : new SafeClassWriter(0);
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource(fn.sourceFile(), null);

            List<String> currentLevelNames = new ArrayList<>(chunkUnitSpans.size());
            int oversizedIdx = -1;
            for (int i = 0; i < chunkUnitSpans.size(); i++) {
                String chunkName = "chunk$" + i;
                if (specialSplit.get(i)) {
                    try {
                        int uStart = chunkUnitSpans.get(i)[0];
                        int uEnd = chunkUnitSpans.get(i)[1];
                        int opStart = units.get(uStart)[0];
                        int opEnd = units.get(uEnd - 1)[1];
                        List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                        TrailingSwitch ts = extractTrailingSwitchUnit(chunkOps);
                        if (ts != null) {
                            emitSplitSwitchIntoClass(cw, ACC_PRIVATE | ACC_STATIC, className, chunkName, chunkName + "$sw$",
                                    methodDesc, isMacro, fn, ts.prologue(), ts.swWrap(), pack, lowerer, effects, liveness, snapshots,
                                    resolver, sharedPool, classState);
                        } else if (chunkOps.size() == 1 && chunkOps.get(0) instanceof IrOp.Loop loop) {
                            List<LoopStep> steps = partitionLoopBody(loop.body().ops());
                            if (steps != null && steps.size() >= 2) {
                                emitSplitLoopIntoClass(cw, ACC_PRIVATE | ACC_STATIC, className, chunkName, chunkName + "$loop$",
                                        methodDesc, isMacro, fn, loop, steps, pack, lowerer, effects, liveness, snapshots,
                                        resolver, sharedPool, classState);
                            } else {
                                LoweredFunction lf = loweredChunks.get(i) != null
                                        ? loweredChunks.get(i)
                                        : lowerer.lower(fn.withBody(new Region(chunkOps)), pack, effects, liveness, snapshots);
                                emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, chunkName, methodDesc, isMacro, lf,
                                        sharedPool, resolver, -1, -1, false,
                                        computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(new Region(chunkOps))), classState);
                            }
                        } else {
                            LoweredFunction lf = loweredChunks.get(i) != null
                                    ? loweredChunks.get(i)
                                    : lowerer.lower(fn.withBody(new Region(chunkOps)), pack, effects, liveness, snapshots);
                            emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, chunkName, methodDesc, isMacro, lf,
                                    sharedPool, resolver, -1, -1, false,
                                    computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(new Region(chunkOps))), classState);
                        }
                    } catch (MethodTooLargeException tooLarge) {
                        LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
                        return CfgMethodOutliner.compileOutlinedFunction(
                                this, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                                computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
                    }
                    currentLevelNames.add(chunkName);
                    continue;
                }
                try {
                    LoweredFunction chunkLf = loweredChunks.get(i);
                    int uStart = chunkUnitSpans.get(i)[0], uEnd = chunkUnitSpans.get(i)[1];
                    List<IrOp> chunkOps = allOps.subList(units.get(uStart)[0], units.get(uEnd - 1)[1]);
                    emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, chunkName, methodDesc, isMacro, chunkLf,
                            sharedPool, resolver, -1, -1, false,
                            computeNonPropLoopsFromLowered(chunkLf, collectNonPropLoopIds(new Region(chunkOps))), classState);
                } catch (MethodTooLargeException tooLarge) {
                    oversizedIdx = i;
                    break;
                }
                currentLevelNames.add(chunkName);
            }

            if (oversizedIdx >= 0) {
                finalPass = false;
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
                // Single unit exceeds JVM 64KB and cannot special-split -> fall back to generic CFG Region Outliner!
                LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
                return CfgMethodOutliner.compileOutlinedFunction(
                        this, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                        computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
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
            emitPendingClassHelpers(cw, classState);
            cw.visitEnd();

            byte[] bytes;
            try {
                bytes = cw.toByteArray();
            } catch (MethodTooLargeException tooLarge) {
                finalPass = false;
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
                LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
                return CfgMethodOutliner.compileOutlinedFunction(
                        this, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                        computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
            }

            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!finalPass && !useIndexedConstPool
                    && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                useIndexedConstPool = true;
                continue;
            }
            if (finalPass) {
                return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
            }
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
                finalPass = true;
            }
        }
        LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
        return CfgMethodOutliner.compileOutlinedFunction(
                this, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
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

    // ---- Core Method Bytecode Emission (with Zero-Cost Exception Table SlotFlush!) ----

    void emitLocalZeroInits(MethodVisitor mv, LoweredFunction lf, LocalLayout layout, int extraIntParamIrLocal) {
        if (layout.lastSuccess >= 0) { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, layout.lastSuccess); }
        if (layout.lastResult >= 0)  { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, layout.lastResult); }
        if (layout.dirtyMask >= 0)   { mv.visitInsn(LCONST_0); mv.visitVarInsn(LSTORE, layout.dirtyMask); }
        if (layout.presentMask >= 0) { mv.visitInsn(LCONST_0); mv.visitVarInsn(LSTORE, layout.presentMask); }
        for (int i = 0; i < layout.promotedSlots.length; i++) {
            int slot = layout.promotedSlots[i];
            if (slot >= 0) {
                mv.visitInsn(ICONST_0);
                mv.visitVarInsn(ISTORE, slot);
            }
        }
        for (var e : layout.irLocals.entrySet()) {
            if (e.getKey() == extraIntParamIrLocal) continue;
            EmitTargetContext.LocalSlot info = e.getValue();
            switch (info.type()) {
                case INT, BOOL -> { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, info.jvmSlot()); }
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, info.jvmSlot()); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, info.jvmSlot()); }
                default -> { mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, info.jvmSlot()); }
            }
        }
        for (int s = 0; s < layout.ctxSaveBases.length; s++) {
            int base = layout.ctxSaveBases[s];
            if (base >= 0) {
                mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, base);
                mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, base + 1);
                mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, base + 3);
                mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, base + 5);
                mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, base + 7);
                mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, base + 8);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, base + 9);
                mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, base + 10);
            }
        }
        for (int f = 0; f < layout.forkBases.length; f++) {
            int base = layout.forkBases[f];
            if (base >= 0) {
                mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, base);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, base + 1);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, base + 2);
            }
        }
        for (int l = 0; l < layout.loopFlags.length; l++) {
            int slot = layout.loopFlags[l];
            if (slot >= 0) {
                mv.visitInsn(ICONST_0);
                mv.visitVarInsn(ISTORE, slot);
            }
        }
        if (layout.lazyMacroArgsSlot >= 0) {
            mv.visitInsn(ACONST_NULL);
            mv.visitTypeInsn(CHECKCAST, "[Ljava/lang/Object;");
            mv.visitVarInsn(ASTORE, layout.lazyMacroArgsSlot);
        }
    }

    void emitLoweredMethod(
            ClassWriter cw, int access, String methodName, String methodDesc, boolean isMacro,
            LoweredFunction lf, ConstPool.Builder pool, CallSiteResolver resolver,
            int extraIntParamIrLocal, int returnIntIrLocal, boolean materializeCtxOnExit,
            Map<Integer, int[]> nonPropLoopByBlock, ClassEmitState classState
    ) {
        emitLoweredMethod(cw, access, methodName, methodDesc, isMacro, lf, pool, resolver,
                extraIntParamIrLocal, returnIntIrLocal, materializeCtxOnExit, nonPropLoopByBlock,
                classState, 0, null, false, null, false);
    }

    void emitLoweredMethod(
            ClassWriter cw, int access, String methodName, String methodDesc, boolean isMacro,
            LoweredFunction lf, ConstPool.Builder pool, CallSiteResolver resolver,
            int extraIntParamIrLocal, int returnIntIrLocal, boolean materializeCtxOnExit,
            Map<Integer, int[]> nonPropLoopByBlock, ClassEmitState classState,
            int reservedExtraParamSlots, EmitTargetContext.LocalSlot[] unboxedMacroArgs,
            boolean needsLazyMacroArray, String boxHelperDesc, boolean writeBackLastResultOnExit
    ) {
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();

        boolean allocLazySlot = needsLazyMacroArray && boxHelperDesc != null;
        LocalLayout layout = new LocalLayout(isMacro, lf, extraIntParamIrLocal, reservedExtraParamSlots, allocLazySlot);
        List<String> paramNames = lf.params().stream().map(MacroParamSchema::name).toList();
        int paramNamesConstId = pool.add(paramNames);

        emitLocalZeroInits(mv, lf, layout, extraIntParamIrLocal);

        Label[] blockLabels = new Label[lf.blocks().size()];
        for (int i = 0; i < blockLabels.length; i++) blockLabels[i] = new Label();

        MethodEmitCtx ctx = new MethodEmitCtx(mv, abi, lf, layout, pool, resolver, blockLabels, isMacro,
                paramNamesConstId, returnIntIrLocal, materializeCtxOnExit, nonPropLoopByBlock, classState,
                unboxedMacroArgs, needsLazyMacroArray, boxHelperDesc, writeBackLastResultOnExit);

        // Emit clean basic blocks with ZERO method-wide try/catch wrappers so HotSpot C2
        // register allocation (PhaseChaitin) never sees artificial whole-method exception edges;
        // normal-path SlotFlush before observable calls/actions is already guaranteed by lowering/Mem2Reg.
        int[] lastEmittedLine = new int[]{-1};
        List<BasicBlock> blocks = lf.blocks();
        for (int bi = 0; bi < blocks.size(); bi++) {
            BasicBlock block = blocks.get(bi);
            int nextBlockId = (bi + 1 < blocks.size()) ? blocks.get(bi + 1).id() : -1;
            mv.visitLabel(blockLabels[block.id()]);
            emitBlockInstructions(ctx, block, nextBlockId, lastEmittedLine);
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    /**
     * Emits all instructions in {@code block}, deferring {@code OPAQUE_ACTION}/{@code MACRO_TEMPLATE_LINE}
     * early-return checks until AFTER any immediately following {@code SlotLoad*} / {@code StoreCommit*}
     * instructions and honoring non-propagating loops!
     */
    boolean emitBlockInstructions(
            MethodEmitCtx ctx, BasicBlock block, int nextBlockId, int[] lastEmittedLine
    ) {
        MethodVisitor mv = ctx.mv;
        List<LoweredInst> insts = block.instructions();
        boolean emittedAny = false;
        boolean pendingOpaqueReturn = false;

        for (int i = 0; i < insts.size(); i++) {
            LoweredInst inst = insts.get(i);

            if (pendingOpaqueReturn
                    && !(inst instanceof LoweredInst.SlotLoad)
                    && !(inst instanceof LoweredInst.StoreCommit)) {
                emitDeferredOpaqueReturnCheck(ctx, block.id());
                pendingOpaqueReturn = false;
                emittedAny = true;
            }

            // Stage 3B: Lower contiguous [SlotFlush*] -> [CtxMaterialize?] -> barrierInst -> [SlotLoad*]
            // windows using pooled zero-allocation Shadow Spill Frame + callbackSeq optimistic reload guard.
            ShadowSpillPolicy.BarrierWindow win = (ctx.layout.dirtyMask >= 0
                    && ctx.layout.presentMask >= 0
                    && ctx.layout.shadowSeqLocal >= 0
                    && ctx.layout.shadowBaseLocal >= 0)
                    ? ShadowSpillPolicy.matchWindowAt(insts, i)
                    : null;
            if (win != null) {
                emitShadowSpillBarrier(ctx, insts, win, lastEmittedLine);
                emittedAny = true;
                LoweredInst.IntrinsicInst bi = (LoweredInst.IntrinsicInst) insts.get(win.barrierIdx());
                if (mayTriggerOpaqueReturn(bi.desc())) {
                    pendingOpaqueReturn = true;
                }
                i = win.endExclusive() - 1;
                continue;
            }

            if (inst instanceof LoweredInst.Jump j && j.targetBlockId() == nextBlockId) {
                continue; // Fallthrough jump elision!
            }
            if (inst.sourceLine() > 0 && inst.sourceLine() != lastEmittedLine[0]) {
                Label lineLbl = new Label();
                mv.visitLabel(lineLbl);
                mv.visitLineNumber(inst.sourceLine(), lineLbl);
                lastEmittedLine[0] = inst.sourceLine();
            }
            emitInst(ctx, inst);
            emittedAny = true;

            if (inst instanceof LoweredInst.IntrinsicInst ii && mayTriggerOpaqueReturn(ii.desc())) {
                pendingOpaqueReturn = true;
            }
        }

        if (pendingOpaqueReturn) {
            emitDeferredOpaqueReturnCheck(ctx, block.id());
            emittedAny = true;
        }
        return emittedAny;
    }

    static boolean mayTriggerOpaqueReturn(OpDesc desc) {
        return desc == OpRegistry.OPAQUE_ACTION
                || desc == OpRegistry.MACRO_TEMPLATE_LINE
                || desc == OpRegistry.VANILLA_ACTION_CMD
                || desc == OpRegistry.TEMPLATE_ACTION_CMD;
    }

    private void emitDeferredOpaqueReturnCheck(MethodEmitCtx c, int blockId) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        int[] np = c.nonPropLoopByBlock != null ? c.nonPropLoopByBlock.get(blockId) : null;
        if (np != null && np[0] >= 0) {
            int nonPropLoopId = np[0];
            int nonPropExitBlockId = np[1];
            Label notReturned = new Label();
            Label doOuterReturn = new Label();
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(IFEQ, notReturned);
            mv.visitVarInsn(ILOAD, c.layout.loopIterFlag(nonPropLoopId));
            mv.visitJumpInsn(IFEQ, doOuterReturn);
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(GOTO, c.blockLabels[nonPropExitBlockId]);
            mv.visitLabel(doOuterReturn);
            mv.visitJumpInsn(GOTO, c.blockLabels[c.lf.exitBlockId()]);
            mv.visitLabel(notReturned);
        } else {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(IFNE, c.blockLabels[c.lf.exitBlockId()]);
        }
    }

    static boolean instHasExternalCallOrAction(LoweredInst inst) {
        if (inst instanceof LoweredInst.CallInst
                || inst instanceof LoweredInst.IntrinsicInst
                || inst instanceof LoweredInst.ForkLoopBegin
                || inst instanceof LoweredInst.ForkLoopNext) {
            return true;
        }
        if (inst instanceof LoweredInst.StoreCommit sc && sc.promotedIdx() < 0) return true;
        if (inst instanceof LoweredInst.WriteStateInst ws) {
            if (!(ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx
                    || (ws.target() instanceof StateLoc.Score && ws.targetPromotedIdx() >= 0))) {
                return true;
            }
            if (exprMayThrowOrCall(ws.value(), null)) return true;
        }
        if (inst instanceof LoweredInst.CondBranch cb && exprMayThrowOrCall(cb.cond(), null)) return true;
        if (inst instanceof LoweredInst.SwitchInst sw && exprMayThrowOrCall(sw.scrutinee(), null)) return true;
        if (inst instanceof LoweredInst.ReturnInst ri && !ri.fromLastResult() && !ri.isFail()
                && exprMayThrowOrCall(ri.value(), null)) {
            return true;
        }
        return false;
    }

    private static boolean exprMayThrowOrCall(Expr e, LoweredFunction lf) {
        if (e == null) return false;
        if (e instanceof Expr.Query || e instanceof Expr.MacroArg || e instanceof Expr.NbtTemplate) return true;
        if (e instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Local || ld.loc() instanceof StateLoc.Ctx) return false;
            if (lf != null && ld.loc() instanceof StateLoc.Score sc && lf.promotedIndexOf(sc.slot()) >= 0) return false;
            return true;
        }
        if (e instanceof Expr.HasState hs) {
            if (hs.loc() instanceof StateLoc.Local) return false;
            if (lf != null && hs.loc() instanceof StateLoc.Score sc && lf.promotedIndexOf(sc.slot()) >= 0) return false;
            return true;
        }
        if (e instanceof Expr.Unary u) return exprMayThrowOrCall(u.operand(), lf);
        if (e instanceof Expr.Binary b) {
            if ((b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD)
                    && !(b.rhs() instanceof Expr.Const rc && rc.value() instanceof Number n && n.intValue() != 0)) {
                return true;
            }
            return exprMayThrowOrCall(b.lhs(), lf) || exprMayThrowOrCall(b.rhs(), lf);
        }
        if (e instanceof Expr.InRange ir) return exprMayThrowOrCall(ir.value(), lf);
        if (e instanceof Expr.LocalDir ld) {
            return exprMayThrowOrCall(ld.yaw(), lf) || exprMayThrowOrCall(ld.pitch(), lf)
                    || exprMayThrowOrCall(ld.lx(), lf) || exprMayThrowOrCall(ld.ly(), lf)
                    || exprMayThrowOrCall(ld.lz(), lf);
        }
        if (e instanceof Expr.Vec3 v) {
            return exprMayThrowOrCall(v.x(), lf) || exprMayThrowOrCall(v.y(), lf)
                    || exprMayThrowOrCall(v.z(), lf);
        }
        return false;
    }

    void emitInst(MethodEmitCtx c, LoweredInst inst) {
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
            ExprBytecodeEmitter.pushInt(mv, slr.success() ? 1 : 0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
            ExprBytecodeEmitter.pushInt(mv, slr.result()); mv.visitVarInsn(ISTORE, c.layout.lastResult);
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
            if (c.writeBackLastResultOnExit) {
                String st = abi.execStateInternalName();
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitVarInsn(ILOAD, c.layout.lastSuccess);
                mv.visitFieldInsn(PUTFIELD, st, "lastSuccess", "Z");
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitVarInsn(ILOAD, c.layout.lastResult);
                mv.visitFieldInsn(PUTFIELD, st, "lastResult", "I");
            }
            if (c.returnIntIrLocal >= 0) {
                EmitTargetContext.LocalSlot retInfo = c.layout.irLocals.get(c.returnIntIrLocal);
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
        long bit = 1L << idx;
        Label notPresent = new Label();
        Label done = new Label();

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(~bit); mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.dirtyMask);

        // Single packed lookup: (1L << 32) | (val & 0xFFFFFFFFL) if present, 0L if absent.
        // Low 32 bits are exact value when present and 0 when absent.
        mv.visitVarInsn(ALOAD, L_LEVEL);
        ExprBytecodeEmitter.emitStringConst(c, ps.holderName());
        ExprBytecodeEmitter.emitStringConst(c, ps.objective());
        RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.GET_NAMED_SCORE_PACKED);

        mv.visitInsn(DUP2);
        mv.visitInsn(L2I);
        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(idx));
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, notPresent);

        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        mv.visitLdcInsn(bit); mv.visitInsn(LOR);
        mv.visitVarInsn(LSTORE, c.layout.presentMask);
        mv.visitJumpInsn(GOTO, done);

        mv.visitLabel(notPresent);
        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        mv.visitLdcInsn(~bit); mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.presentMask);

        mv.visitLabel(done);
    }

    private void emitEnsureScorePresent(MethodEmitCtx c, ScoreSlot slot, int pIdx, ScoreSlot dstGuard) {
        MethodVisitor mv = c.mv;
        Label alreadyPresent = new Label();
        if (dstGuard != null) {
            // Vanilla ScoreboardCommand validates target holders (@s) and destination objective writability
            // BEFORE calling getOrCreatePlayerScore(src, srcObj, false).
            if (dstGuard.holder() instanceof ScoreHolder.SelfEntity) {
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitJumpInsn(IFNULL, alreadyPresent);
            }
            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitStringConst(c, dstGuard.objective());
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.IS_OBJECTIVE_WRITABLE);
            mv.visitJumpInsn(IFEQ, alreadyPresent);
        }
        if (pIdx >= 0) {
            long bit = 1L << pIdx;
            mv.visitVarInsn(LLOAD, c.layout.presentMask);
            mv.visitLdcInsn(bit);
            mv.visitInsn(LAND);
            mv.visitInsn(LCONST_0);
            mv.visitInsn(LCMP);
            mv.visitJumpInsn(IFNE, alreadyPresent);
            mv.visitInsn(ICONST_0);
            mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
            emitMarkPromotedWritten(c, pIdx);
        } else {
            // Use read-only-capable ensure*ScorePresent (Vanilla getOrCreatePlayerScore(src, srcObj, false))
            // so read-only source objectives (e.g. health / deathCount) are materialized to 0 as in Vanilla.
            mv.visitVarInsn(ALOAD, L_LEVEL);
            if (slot.holder() instanceof ScoreHolder.SelfEntity) {
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.ENSURE_ENTITY_SCORE_PRESENT);
            } else if (slot.holder() instanceof ScoreHolder.Named n) {
                ExprBytecodeEmitter.emitStringConst(c, n.name());
                ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.ENSURE_NAMED_SCORE_PRESENT);
            }
        }
        mv.visitLabel(alreadyPresent);
    }

    void emitSlotFlush(MethodEmitCtx c, int idx) {
        MethodVisitor mv = c.mv;
        PromotedSlot ps = c.lf.promotedSlots().get(idx);
        long bit = 1L << idx;
        Label skip = new Label();

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(bit); mv.visitInsn(LAND);
        mv.visitInsn(LCONST_0); mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, skip);

        if (c.hasDeferredPromotedReset && c.layout.presentMask >= 0) {
            Label doReset = new Label();
            Label afterWrite = new Label();

            mv.visitVarInsn(LLOAD, c.layout.presentMask);
            mv.visitLdcInsn(bit); mv.visitInsn(LAND);
            mv.visitInsn(LCONST_0); mv.visitInsn(LCMP);
            mv.visitJumpInsn(IFEQ, doReset);

            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitStringConst(c, ps.holderName());
            ExprBytecodeEmitter.emitStringConst(c, ps.objective());
            mv.visitVarInsn(ILOAD, c.layout.promotedSlot(idx));
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE);
            mv.visitJumpInsn(GOTO, afterWrite);

            mv.visitLabel(doReset);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitStringConst(c, ps.holderName());
            ExprBytecodeEmitter.emitStringConst(c, ps.objective());
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.RESET_NAMED_SCORE);
            mv.visitInsn(POP);

            mv.visitLabel(afterWrite);
        } else {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitStringConst(c, ps.holderName());
            ExprBytecodeEmitter.emitStringConst(c, ps.objective());
            mv.visitVarInsn(ILOAD, c.layout.promotedSlot(idx));
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE);
        }

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(~bit); mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.dirtyMask);

        mv.visitLabel(skip);
    }

    /**
     * Emits a Stage 3B Shadow Spill Frame around a contiguous barrier window
     * {@code [SlotFlush*(F)] -> [CtxMaterialize?] -> barrierInst -> [SlotLoad*(R)]}:
     * <ul>
     *   <li>Fast path (no callback): zero Scoreboard writes mid-function, zero {@code SlotLoad}s,
     *       {@code dirtyMask} and promoted JVM registers stay intact across the barrier.</li>
     *   <li>Cold path (callback / external scoreboard access / drain): {@code MixinScoreboard} or
     *       {@code MixinServerFunctionManager} flushes pending dirty values (and dirty resets) in exact
     *       outer-to-inner WAW order and bumps {@code state.callbackSeq}; {@code endShadowSpill} returns
     *       {@code true}, clearing {@code dirtyMask &= ~F} and executing {@code emitSlotLoad} for {@code R}.</li>
     * </ul>
     */
    private void emitShadowSpillBarrier(
            MethodEmitCtx c,
            List<LoweredInst> insts,
            ShadowSpillPolicy.BarrierWindow win,
            int[] lastEmittedLine
    ) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        long flushMask = win.flushMask();
        long reloadMask = win.reloadMask();

        ShadowSpillMeta meta = ShadowSpillMeta.create(c.lf.promotedSlots(), flushMask, reloadMask);
        int metaConstId = c.pool.add(meta);

        // 1. int seqBefore = state.callbackSeq;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "callbackSeq", "I");
        mv.visitVarInsn(ISTORE, c.layout.shadowSeqLocal);

        // 2. int base = beginShadowSpill(state, level, meta, dirtyMask & F, presentMask);
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        ExprBytecodeEmitter.emitConst(c, metaConstId, "Ljava/lang/Object;");
        if (flushMask == 0L) {
            mv.visitInsn(LCONST_0);
        } else {
            mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
            if (flushMask != -1L) {
                mv.visitLdcInsn(flushMask);
                mv.visitInsn(LAND);
            }
        }
        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.BEGIN_SHADOW_SPILL);
        mv.visitVarInsn(ISTORE, c.layout.shadowBaseLocal);

        // 3. Populate state.spillVals[off + j] when base >= 0 (off=base) or base == -4 (off=0 + spill$eager!)
        if (flushMask != 0L) {
            int[] flushIndices = meta.flushSlotIndices();
            Label useZeroOff = new Label();
            Label storeLoop = new Label();
            Label afterSpillStore = new Label();

            mv.visitVarInsn(ILOAD, c.layout.shadowBaseLocal);
            mv.visitInsn(DUP);
            mv.visitJumpInsn(IFLT, useZeroOff);
            mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
            mv.visitJumpInsn(GOTO, storeLoop);

            mv.visitLabel(useZeroOff);
            ExprBytecodeEmitter.pushInt(mv, -4);
            mv.visitJumpInsn(IF_ICMPNE, afterSpillStore);
            mv.visitInsn(ICONST_0);
            mv.visitVarInsn(ISTORE, c.layout.scratchInt0);

            mv.visitLabel(storeLoop);
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "spillVals", "[I");
            mv.visitVarInsn(ASTORE, c.layout.scratchRef0);
            for (int j = 0; j < flushIndices.length; j++) {
                mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
                mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                if (j > 0) {
                    ExprBytecodeEmitter.pushInt(mv, j);
                    mv.visitInsn(IADD);
                }
                mv.visitVarInsn(ILOAD, c.layout.promotedSlot(flushIndices[j]));
                mv.visitInsn(IASTORE);
            }
            // Fast path: base >= 0 -> done; cold eager fallback: base == -4 -> call shared spill$eager helper!
            mv.visitVarInsn(ILOAD, c.layout.shadowBaseLocal);
            mv.visitJumpInsn(IFGE, afterSpillStore);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            ExprBytecodeEmitter.emitConst(c, metaConstId, "Ljava/lang/Object;");
            mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
            if (flushMask != -1L) {
                mv.visitLdcInsn(flushMask);
                mv.visitInsn(LAND);
            }
            mv.visitVarInsn(LLOAD, c.layout.presentMask);
            mv.visitMethodInsn(INVOKESTATIC, c.classState.className, "spill$eager", spillEagerHelperDesc(), false);
            c.classState.needsSpillEagerHelper = true;

            mv.visitLabel(afterSpillStore);
        }

        // 4. Optional CtxMaterialize + barrierInst
        if (win.ctxMaterializeIdx() >= 0) {
            LoweredInst cm = insts.get(win.ctxMaterializeIdx());
            if (cm.sourceLine() > 0 && cm.sourceLine() != lastEmittedLine[0]) {
                Label lineLbl = new Label();
                mv.visitLabel(lineLbl);
                mv.visitLineNumber(cm.sourceLine(), lineLbl);
                lastEmittedLine[0] = cm.sourceLine();
            }
            emitCtxMaterialize(c);
        }
        LoweredInst barrierInst = insts.get(win.barrierIdx());
        if (barrierInst.sourceLine() > 0 && barrierInst.sourceLine() != lastEmittedLine[0]) {
            Label lineLbl = new Label();
            mv.visitLabel(lineLbl);
            mv.visitLineNumber(barrierInst.sourceLine(), lineLbl);
            lastEmittedLine[0] = barrierInst.sourceLine();
        }
        emitInst(c, barrierInst);

        // 5. if (endShadowSpill(state, level, seqBefore, base)) { dirtyMask &= ~F; emitSlotLoad(R); }
        Label afterReload = new Label();
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ILOAD, c.layout.shadowSeqLocal);
        mv.visitVarInsn(ILOAD, c.layout.shadowBaseLocal);
        RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.END_SHADOW_SPILL);
        mv.visitJumpInsn(IFEQ, afterReload);

        if (flushMask != 0L) {
            mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
            mv.visitLdcInsn(~flushMask);
            mv.visitInsn(LAND);
            mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
        }
        long rm = reloadMask;
        while (rm != 0L) {
            int idx = Long.numberOfTrailingZeros(rm);
            rm &= (rm - 1L);
            emitSlotLoad(c, idx);
        }

        mv.visitLabel(afterReload);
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
        if ((mask & StateLoc.CTX_DIM_MASK) != 0) { mv.visitVarInsn(ALOAD, L_LEVEL); mv.visitVarInsn(ASTORE, base + 10); }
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
        if ((mask & StateLoc.CTX_DIM_MASK) != 0) {
            mv.visitVarInsn(ALOAD, base + 10);
            if (!abi.levelInternalName().equals("java/lang/Object")) {
                mv.visitTypeInsn(CHECKCAST, abi.levelInternalName());
            }
            mv.visitVarInsn(ASTORE, L_LEVEL);
        }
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
    }

    private void emitQuotaCheck(MethodEmitCtx c, LoweredInst.QuotaCheck qc) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        Label skip = qc.unconditional() ? null : new Label();
        if (skip != null) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "strictQuota", "Z");
            mv.visitJumpInsn(qc.strictOnly() ? IFEQ : IFNE, skip);
        }
        // Single GETFIELD remainingQuota: DUP state & value, pop both only on cold bailout path.
        Label ok = new Label();
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitInsn(DUP);
        mv.visitJumpInsn(IFGT, ok);
        mv.visitInsn(POP2);
        mv.visitJumpInsn(GOTO, c.blockLabels[qc.bailoutBlockId()]);

        mv.visitLabel(ok);
        ExprBytecodeEmitter.pushInt(mv, qc.weight());
        mv.visitInsn(ISUB);
        mv.visitFieldInsn(PUTFIELD, st, "remainingQuota", "I");
        if (skip != null) {
            mv.visitLabel(skip);
        }
    }

    // ---- Unified WriteState Emission ----

    private void emitWriteState(MethodEmitCtx c, LoweredInst.WriteStateInst ws) {
        MethodVisitor mv = c.mv;
        StateLoc target = ws.target();
        if (target instanceof StateLoc.Local l) {
            EmitTargetContext.LocalSlot info = c.layout.irLocals.get(l.id());
            if (info == null) return;
            ExprBytecodeEmitter.emitExprToType(c, ws.value(), info.type());
            emitStoreLocal(mv, info);
            if (ws.captureResult() && (info.type() == ValueType.INT || info.type() == ValueType.BOOL)) {
                mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitVarInsn(ISTORE, c.layout.lastResult);
            }
        } else if (target instanceof StateLoc.Ctx ctxLoc) {
            switch (ctxLoc.slot()) {
                case EXECUTOR -> { ExprBytecodeEmitter.emitExprToType(c, ws.value(), ValueType.ENTITY); mv.visitVarInsn(ASTORE, L_EXECUTOR); }
                case X -> { ExprBytecodeEmitter.emitExprAsDouble(c, ws.value()); mv.visitVarInsn(DSTORE, L_X); }
                case Y -> { ExprBytecodeEmitter.emitExprAsDouble(c, ws.value()); mv.visitVarInsn(DSTORE, L_Y); }
                case Z -> { ExprBytecodeEmitter.emitExprAsDouble(c, ws.value()); mv.visitVarInsn(DSTORE, L_Z); }
                case YAW -> { ExprBytecodeEmitter.emitExprAsFloat(c, ws.value()); mv.visitVarInsn(FSTORE, L_YAW); }
                case PITCH -> { ExprBytecodeEmitter.emitExprAsFloat(c, ws.value()); mv.visitVarInsn(FSTORE, L_PITCH); }
                case DIM -> { ExprBytecodeEmitter.emitExprAsLevel(c, ws.value()); mv.visitVarInsn(ASTORE, L_LEVEL); }
                case ANCHOR, FLAGS -> {
                    mv.visitVarInsn(ILOAD, L_FLAGS);
                    ExprBytecodeEmitter.pushInt(mv, ~1); mv.visitInsn(IAND);
                    ExprBytecodeEmitter.emitExprAsInt(c, ws.value());
                    mv.visitInsn(ICONST_1); mv.visitInsn(IAND);
                    mv.visitInsn(IOR);
                    mv.visitVarInsn(ISTORE, L_FLAGS);
                }
            }
        } else if (target instanceof StateLoc.Score sc) {
            if (ws.targetPromotedIdx() >= 0) {
                int slotLocal = c.layout.promotedSlot(ws.targetPromotedIdx());
                if (tryEmitPromotedIinc(c, sc, ws.value(), slotLocal)) {
                    emitMarkPromotedWritten(c, ws.targetPromotedIdx());
                } else {
                    ExprBytecodeEmitter.emitExprAsInt(c, ws.value());
                    mv.visitVarInsn(ISTORE, slotLocal);
                    emitMarkPromotedWritten(c, ws.targetPromotedIdx());
                }
                if (ws.captureResult()) {
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
            } else {
                ExprBytecodeEmitter.emitExprAsInt(c, ws.value());
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                if (ws.captureResult()) {
                    emitWriteNonPromotedScoreWithResult(c, sc.slot(), c.layout.scratchInt0);
                } else {
                    emitWriteNonPromotedScore(c, sc.slot(), c.layout.scratchInt0);
                }
            }
        } else if (target instanceof StateLoc.EntityField ef) {
            EntityFieldId field = ef.field();
            boolean isDirectEntity = (ef.entity() instanceof EntityRef.Self) || (ef.entity() instanceof EntityRef.EntityLocal);
            boolean primitiveVal = isGuaranteedPrimitiveValue(c, ws.value());
            RuntimeBridgeContract.MethodSpec spec = null;

            if (primitiveVal) {
                switch (field) {
                    case POS_X, POS_Y, POS_Z, MOTION_X, MOTION_Y, MOTION_Z -> {
                        if (isDirectEntity) {
                            ExprBytecodeEmitter.emitPushDirectEntityRef(c, ef.entity());
                            ExprBytecodeEmitter.pushInt(mv, field.ordinal());
                            ExprBytecodeEmitter.emitExprAsDouble(c, ws.value());
                            spec = RuntimeBridgeContract.WRITE_ENTITY_LOCAL_FIELD_DOUBLE;
                        } else {
                            emitIndirectEntityFieldPrefix(c, ef);
                            ExprBytecodeEmitter.emitExprAsDouble(c, ws.value());
                            emitMacroContextArgs(c, payloadNeedsMacroArray(ef.entity()));
                            spec = RuntimeBridgeContract.WRITE_ENTITY_FIELD_DOUBLE;
                        }
                    }
                    case ROT_YAW, ROT_PITCH, HEALTH, ABSORPTION, FALL_DISTANCE, DISPLAY_VIEW_RANGE -> {
                        if (isDirectEntity) {
                            ExprBytecodeEmitter.emitPushDirectEntityRef(c, ef.entity());
                            ExprBytecodeEmitter.pushInt(mv, field.ordinal());
                            ExprBytecodeEmitter.emitExprAsFloat(c, ws.value());
                            spec = RuntimeBridgeContract.WRITE_ENTITY_LOCAL_FIELD_FLOAT;
                        } else {
                            emitIndirectEntityFieldPrefix(c, ef);
                            ExprBytecodeEmitter.emitExprAsFloat(c, ws.value());
                            emitMacroContextArgs(c, payloadNeedsMacroArray(ef.entity()));
                            spec = RuntimeBridgeContract.WRITE_ENTITY_FIELD_FLOAT;
                        }
                    }
                    case AIR, ON_FIRE, DISPLAY_INTERPOLATION, DISPLAY_START_INTERPOLATION,
                         DISPLAY_BRIGHTNESS, SELECTED_ITEM_SLOT -> {
                        if (isDirectEntity) {
                            ExprBytecodeEmitter.emitPushDirectEntityRef(c, ef.entity());
                            ExprBytecodeEmitter.pushInt(mv, field.ordinal());
                            ExprBytecodeEmitter.emitExprAsInt(c, ws.value());
                            spec = RuntimeBridgeContract.WRITE_ENTITY_LOCAL_FIELD_INT;
                        } else {
                            emitIndirectEntityFieldPrefix(c, ef);
                            ExprBytecodeEmitter.emitExprAsInt(c, ws.value());
                            emitMacroContextArgs(c, payloadNeedsMacroArray(ef.entity()));
                            spec = RuntimeBridgeContract.WRITE_ENTITY_FIELD_INT;
                        }
                    }
                    case NO_GRAVITY, INVULNERABLE, SILENT, GLOWING, ON_GROUND, NO_AI, CUSTOM_NAME_VISIBLE -> {
                        if (isDirectEntity) {
                            ExprBytecodeEmitter.emitPushDirectEntityRef(c, ef.entity());
                            ExprBytecodeEmitter.pushInt(mv, field.ordinal());
                            ExprBytecodeEmitter.emitExprAsBool(c, ws.value());
                            spec = RuntimeBridgeContract.WRITE_ENTITY_LOCAL_FIELD_BOOL;
                        } else {
                            emitIndirectEntityFieldPrefix(c, ef);
                            ExprBytecodeEmitter.emitExprAsBool(c, ws.value());
                            emitMacroContextArgs(c, payloadNeedsMacroArray(ef.entity()));
                            spec = RuntimeBridgeContract.WRITE_ENTITY_FIELD_BOOL;
                        }
                    }
                    default -> {}
                }
            }

            if (spec == null) {
                if (isDirectEntity) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    ExprBytecodeEmitter.emitPushDirectEntityRef(c, ef.entity());
                    ExprBytecodeEmitter.pushInt(mv, field.ordinal());
                    ExprBytecodeEmitter.emitExprAsObject(c, ws.value());
                    spec = RuntimeBridgeContract.WRITE_ENTITY_LOCAL_FIELD_OBJ;
                } else {
                    emitIndirectEntityFieldPrefix(c, ef);
                    ExprBytecodeEmitter.emitExprAsObject(c, ws.value());
                    emitMacroContextArgs(c, payloadNeedsMacroArray(ef.entity()));
                    spec = RuntimeBridgeContract.WRITE_ENTITY_FIELD_OBJ;
                }
            }

            RuntimeBridgeContract.emitCall(mv, abi, spec);
            if (ws.captureResult()) {
                mv.visitInsn(DUP);
                mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                mv.visitVarInsn(ISTORE, c.layout.lastResult);
            } else {
                mv.visitInsn(POP);
            }
        } else if (target instanceof StateLoc.EntityTag et) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(et.entity()), "Ljava/lang/Object;");
            ExprBytecodeEmitter.emitStringConst(c, et.tag());
            ExprBytecodeEmitter.emitExprAsBool(c, ws.value());
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.MODIFY_TAG);
            if (ws.captureResult()) emitCopyStateLastResultToLocals(c);
        }
    }

    private static boolean isGuaranteedPrimitiveValue(MethodEmitCtx c, Expr expr) {
        if (expr == null) return false;
        ValueType vt = expr.type();
        if (vt != ValueType.INT && vt != ValueType.DOUBLE && vt != ValueType.FLOAT && vt != ValueType.BOOL) {
            return false;
        }
        if (expr instanceof Expr.NbtTemplate) return false;
        if (expr instanceof Expr.MacroArg ma && ma.type() == ValueType.BOOL) return false;
        if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Storage || ld.loc() instanceof StateLoc.EntityPath || ld.loc() instanceof StateLoc.BlockPath) {
                return false;
            }
            if (ld.loc() instanceof StateLoc.Local l) {
                EmitTargetContext.LocalSlot info = c.irLocal(l.id());
                if (info == null) return false;
                ValueType lt = info.type();
                return lt == ValueType.INT || lt == ValueType.DOUBLE || lt == ValueType.FLOAT || lt == ValueType.BOOL;
            }
        }
        return true;
    }

    private void emitIndirectEntityFieldPrefix(MethodEmitCtx c, StateLoc.EntityField ef) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        ExprBytecodeEmitter.emitConst(c, c.pool.add(ef.entity()), "Ljava/lang/Object;");
        ExprBytecodeEmitter.pushInt(mv, ef.field().ordinal());
    }

    private void emitMacroContextArgs(MethodEmitCtx c, boolean needed) {
        ExprBytecodeEmitter.emitMacroArgsOrNull(c, needed);
        ExprBytecodeEmitter.emitConst(c, c.paramNamesConstId, "Ljava/lang/Object;");
    }

    private static void emitBoundArgValuesArray(MethodEmitCtx c, List<Expr> argExprs) {
        MethodVisitor mv = c.mv;
        if (argExprs == null || argExprs.isEmpty()) {
            mv.visitInsn(ACONST_NULL);
            return;
        }
        ExprBytecodeEmitter.pushInt(mv, argExprs.size());
        mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
        for (int i = 0; i < argExprs.size(); i++) {
            mv.visitInsn(DUP);
            ExprBytecodeEmitter.pushInt(mv, i);
            ExprBytecodeEmitter.emitExprAsObject(c, argExprs.get(i));
            mv.visitInsn(AASTORE);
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

    // ---- Declarative Table-Driven Intrinsic Emission ----

    private void emitIntrinsic(MethodEmitCtx c, LoweredInst.IntrinsicInst ii) {
        String name = ii.desc().name();
        if (name.equals("score.get") || name.equals("score.reset") || name.equals("score.enable")
                || name.equals("score.div") || name.equals("score.mod") || name.equals("score.swap")
                || name.equals("score.ensure_present")) {
            emitScoreIntrinsicFast(c, ii);
            return;
        }
        if (name.equals("entity.sync") && ii.args().size() == 1
                && ii.args().get(0) instanceof Expr.Const con && con.value() instanceof EntityRef.Self) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.SYNC_ENTITY_LOCAL);
            return;
        }

        if (ii.desc() == OpRegistry.ANNOTATED_OPAQUE_CMD
                && ii.args().size() >= 2
                && ii.args().get(0) instanceof Expr.Const c0 && c0.value() instanceof String rawCmd) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(new CommandCacheSlot(rawCmd)), "Ljava/lang/Object;");
            ExprBytecodeEmitter.emitExprAsBool(c, ii.args().get(1));
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.INVOKE_ANNOTATED_COMMAND_SLOT);
            if (ii.captureResult()) emitCopyStateLastResultToLocals(c);
            return;
        }
        if (ii.desc() == OpRegistry.OPAQUE_ACTION
                && !ii.args().isEmpty()
                && ii.args().get(0) instanceof Expr.Const c0 && c0.value() instanceof String rawCmd) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(new CommandCacheSlot(rawCmd)), "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.INVOKE_OPAQUE);
            if (ii.captureResult()) emitCopyStateLastResultToLocals(c);
            // Note: early-return check on state.hasReturned is deferred by emitBlockInstructions until AFTER SlotLoad/StoreCommit!
            return;
        }
        if (ii.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO
                && "invokeVisualAudio".equals(ii.desc().abiMethodName())
                && ii.args().size() >= 2
                && ii.args().get(1) instanceof Expr.Const c1 && c1.value() instanceof String rawCmd) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitExprAsInt(c, ii.args().get(0));
            ExprBytecodeEmitter.emitConst(c, c.pool.add(new CommandCacheSlot(rawCmd)), "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.INVOKE_VISUAL_AUDIO);
            if (ii.captureResult()) emitCopyStateLastResultToLocals(c);
            return;
        }
        if (ii.desc() == OpRegistry.MACRO_TEMPLATE_LINE
                && ii.args().size() >= 2
                && ii.args().get(0) instanceof Expr.Const c0 && c0.value() instanceof String rawTemplate) {
            List<String> fnParamNames = c.lf.params().stream().map(MacroParamSchema::name).toList();
            MacroTemplateSlot slot = new MacroTemplateSlot(rawTemplate, fnParamNames);
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitConst(c, c.pool.addUnique(slot), "Ljava/lang/Object;");
            Object lineParamsPayload = (ii.args().get(1) instanceof Expr.Const c1) ? c1.value() : ii.args().get(1);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(lineParamsPayload), "Ljava/lang/Object;");
            ExprBytecodeEmitter.emitMacroArgsOrNull(c);
            ExprBytecodeEmitter.emitConst(c, c.paramNamesConstId, "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.INVOKE_MACRO_TEMPLATE_LINE);
            if (ii.captureResult()) emitCopyStateLastResultToLocals(c);
            // Note: early-return check on state.hasReturned is deferred by emitBlockInstructions until AFTER SlotLoad/StoreCommit!
            return;
        }

        boolean markReturnRunTag = ii.returnRunMode()
                && (ii.desc() == OpRegistry.FN_INVOKE_RESOLVED || ii.desc() == OpRegistry.FN_INVOKE_RESOLVED_WITH_DATA);
        if (markReturnRunTag) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitInsn(ICONST_1);
            c.mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "returnRunTagCall", "Z");
        }

        ExprBytecodeEmitter.emitGenericOpDescCall(c, ii.desc(), ii.args());

        if (markReturnRunTag) {
            c.mv.visitVarInsn(ALOAD, L_STATE);
            c.mv.visitInsn(ICONST_0);
            c.mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "returnRunTagCall", "Z");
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
                    ExprBytecodeEmitter.emitHasScoreSlot(c, slot);
                    mv.visitJumpInsn(IFEQ, unset);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    ExprBytecodeEmitter.emitReadScoreSlot(c, slot); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(unset);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                mv.visitLabel(done);
            }
            case "score.reset" -> {
                if (pIdx >= 0 && !ii.captureResult()) {
                    // Stage 3B: Defer promoted reset (present=0, dirty=1, val=0); flushed as resetNamedScore on exit or spill drain!
                    long bit = 1L << pIdx;
                    mv.visitVarInsn(LLOAD, c.layout.presentMask); mv.visitLdcInsn(~bit); mv.visitInsn(LAND); mv.visitVarInsn(LSTORE, c.layout.presentMask);
                    mv.visitVarInsn(LLOAD, c.layout.dirtyMask); mv.visitLdcInsn(bit); mv.visitInsn(LOR); mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                    break;
                }
                if (pIdx >= 0) {
                    long bit = 1L << pIdx;
                    mv.visitVarInsn(LLOAD, c.layout.presentMask); mv.visitLdcInsn(~bit); mv.visitInsn(LAND); mv.visitVarInsn(LSTORE, c.layout.presentMask);
                    mv.visitVarInsn(LLOAD, c.layout.dirtyMask); mv.visitLdcInsn(~bit); mv.visitInsn(LAND); mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.promotedSlot(pIdx));
                }
                mv.visitVarInsn(ALOAD, L_LEVEL);
                if (isSelf) {
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                    RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.RESET_ENTITY_SCORE);
                } else {
                    ExprBytecodeEmitter.emitStringConst(c, ((ScoreHolder.Named) slot.holder()).name());
                    ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                    RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.RESET_NAMED_SCORE);
                }
                emitCapturePositiveCountResult(c, ii.captureResult());
            }
            case "score.enable" -> {
                mv.visitVarInsn(ALOAD, L_LEVEL);
                if (isSelf) {
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                    RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.ENABLE_ENTITY_TRIGGER);
                } else {
                    ExprBytecodeEmitter.emitStringConst(c, ((ScoreHolder.Named) slot.holder()).name());
                    ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                    RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.ENABLE_NAMED_TRIGGER);
                }
                emitCapturePositiveCountResult(c, ii.captureResult());
            }
            case "score.ensure_present" -> {
                ScoreSlot dstGuard = (ii.args().size() >= 2
                        && ii.args().get(1) instanceof Expr.Const cd
                        && cd.value() instanceof ScoreSlot ds) ? ds : null;
                emitEnsureScorePresent(c, slot, pIdx, dstGuard);
            }
            case "score.div", "score.mod" -> {
                Expr rhsArg = ii.args().get(1);
                if (rhsArg instanceof Expr.Const con && con.asInt() != 0) {
                    if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                    else ExprBytecodeEmitter.emitReadScoreSlot(c, slot);
                    ExprBytecodeEmitter.pushInt(mv, con.asInt());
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
                        if (ii.captureResult()) emitWriteNonPromotedScoreWithResult(c, slot, c.layout.scratchInt0);
                        else emitWriteNonPromotedScore(c, slot, c.layout.scratchInt0);
                    }
                    break;
                }
                ExprBytecodeEmitter.emitExprAsInt(c, rhsArg);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt1);
                Label zero = new Label(), done = new Label();
                mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                mv.visitJumpInsn(IFEQ, zero);
                if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                else ExprBytecodeEmitter.emitReadScoreSlot(c, slot);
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
                emitEnsureScorePresent(c, slot, pIdx, pIdx >= 0 ? null : slot);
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
                Label fail = new Label(), done = new Label();
                if (isSelf || isSelfB) {
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    mv.visitJumpInsn(IFNULL, fail);
                }
                if (pIdx < 0) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    ExprBytecodeEmitter.emitStringConst(c, slot.objective());
                    RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.IS_OBJECTIVE_WRITABLE);
                    mv.visitJumpInsn(IFEQ, fail);
                }
                if (pIdxB < 0 && (pIdx >= 0 || !slotB.objective().equals(slot.objective()))) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    ExprBytecodeEmitter.emitStringConst(c, slotB.objective());
                    RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.IS_OBJECTIVE_WRITABLE);
                    mv.visitJumpInsn(IFEQ, fail);
                }

                if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                else ExprBytecodeEmitter.emitReadScoreSlot(c, slot);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);

                if (pIdxB >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdxB));
                else ExprBytecodeEmitter.emitReadScoreSlot(c, slotB);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt1);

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

    /** Captures a count returned by {@code reset*Score}/{@code enable*Trigger} with {@code lastSuccess = count > 0}. */
    private static void emitCapturePositiveCountResult(MethodEmitCtx c, boolean captureResult) {
        MethodVisitor mv = c.mv;
        if (!captureResult) {
            mv.visitInsn(POP);
            return;
        }
        mv.visitInsn(DUP);
        mv.visitVarInsn(ISTORE, c.layout.lastResult);
        Label ok = new Label(), done = new Label();
        mv.visitJumpInsn(IFGT, ok);
        mv.visitInsn(ICONST_0);
        mv.visitJumpInsn(GOTO, done);
        mv.visitLabel(ok);
        mv.visitInsn(ICONST_1);
        mv.visitLabel(done);
        mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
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
        int localEntitySlot = -1;
        if (sc.sink() instanceof StateLoc.EntityField ef && ef.entity() instanceof EntityRef.EntityLocal el) {
            EmitTargetContext.LocalSlot info = c.layout.irLocals.get(el.localIndex());
            if (info != null) localEntitySlot = info.jvmSlot();
        } else if (sc.sink() instanceof StateLoc.EntityPath ep && ep.entity() instanceof EntityRef.EntityLocal el) {
            EmitTargetContext.LocalSlot info = c.layout.irLocals.get(el.localIndex());
            if (info != null) localEntitySlot = info.jvmSlot();
        }
        if (sc.boundCtxSaveSlot() >= 0) {
            int base = c.layout.ctxSaveBase(sc.boundCtxSaveSlot());
            mv.visitVarInsn(ALOAD, base + 10);
            if (!abi.levelInternalName().equals("java/lang/Object")) {
                mv.visitTypeInsn(CHECKCAST, abi.levelInternalName());
            }
            mv.visitVarInsn(ALOAD, localEntitySlot >= 0 ? localEntitySlot : base);
            mv.visitVarInsn(DLOAD, base + 1);
            mv.visitVarInsn(DLOAD, base + 3);
            mv.visitVarInsn(DLOAD, base + 5);
        } else {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, localEntitySlot >= 0 ? localEntitySlot : L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
        }
        ExprBytecodeEmitter.emitConst(c, c.pool.add(sc.sink()), "Ljava/lang/Object;");
        ExprBytecodeEmitter.emitConst(c, c.pool.add(sc.numericType()), "Ljava/lang/Object;");
        mv.visitLdcInsn(sc.scale());
        mv.visitVarInsn(ILOAD, valLocal);
        ExprBytecodeEmitter.emitMacroArgsOrNull(c, locNeedsMacroArray(sc.sink()));
        ExprBytecodeEmitter.emitParamNamesOrEmpty(c);
        RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.COMMIT_STORE_SINK);
    }

    // ---- Branching & Switch ----

    private void emitCondBranch(MethodEmitCtx c, LoweredInst.CondBranch cb) {
        Label trueLbl = c.blockLabels[cb.trueBlockId()];
        Label falseLbl = c.blockLabels[cb.falseBlockId()];
        if (cb.writeCountToLastResult()) {
            Label fail = new Label();
            ExprBytecodeEmitter.emitCondCountOntoStack(c, cb.cond());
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
        ExprBytecodeEmitter.emitBranchOnExpr(c, cb.cond(), trueLbl, falseLbl);
    }

    private void emitSwitchInst(MethodEmitCtx c, LoweredInst.SwitchInst sw) {
        MethodVisitor mv = c.mv;
        Label defaultLbl = c.blockLabels[sw.defaultBlockId()];
        int[] keys = sw.keys();
        if (keys.length == 0) {
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }
        ExprBytecodeEmitter.emitExprAsInt(c, sw.scrutinee());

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
            ExprBytecodeEmitter.emitConst(c, c.pool.add(flb.relation()), "Ljava/lang/Object;");
            mv.visitInsn(flb.snapshotRequired() ? ICONST_1 : ICONST_0);
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.RESOLVE_ENTITY_RELATION);
        } else {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(flb.selector()), "Ljava/lang/Object;");
            mv.visitInsn(flb.snapshotRequired() ? ICONST_1 : ICONST_0);
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SELECT_ENTITIES);
        }
        mv.visitInsn(DUP);
        mv.visitVarInsn(ASTORE, listSlot);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "size", "()I", true);
        mv.visitInsn(DUP);
        mv.visitVarInsn(ISTORE, sizeSlot);
        mv.visitJumpInsn(IFEQ, c.blockLabels[flb.emptyBlockId()]);

        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[flb.exitBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingForks", "I");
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

    // ---- Inter-Function / #Tag / Macro Calls with ADR-3 Safe Stack-Depth Trampoline ----

    private void emitCall(MethodEmitCtx c, LoweredInst.CallInst ci) {
        MethodVisitor mv = c.mv;
        emitClearStateReturn(c);

        Callee target = ci.target();
        boolean markReturnRunTag = ci.returnRunMode()
                && (target instanceof Callee.Tag || target instanceof Callee.TagMacro || target instanceof Callee.DynamicTarget);
        if (markReturnRunTag) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_1);
            mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "returnRunTagCall", "Z");
        }
        if (target instanceof Callee.Direct d) {
            MutableCallSite mcs = c.resolver.resolveDirectCallSite(d.target());
            int csCid = c.pool.add(mcs);
            int targetCid = c.pool.add(d);
            emitDepthGuardedInvokeDynamic(c, targetCid, false, -1, -1,
                    "call_" + sanitizeName(d.target().path()), abi.plainMethodDesc(), csCid);
        } else if (target instanceof Callee.Tag t) {
            MutableCallSite mcs = c.resolver.resolveTagCallSite(t.tagId());
            int csCid = c.pool.add(mcs);
            int targetCid = c.pool.add(t);
            emitDepthGuardedInvokeDynamic(c, targetCid, false, -1, -1,
                    "tag_" + sanitizeName(t.tagId().path()), abi.plainMethodDesc(), csCid);
        } else if (target instanceof Callee.ParamMacro pm) {
            MutableCallSite mcs = c.resolver.resolveMacroCallSite(pm.target());
            int csCid = c.pool.add(mcs);
            int targetCid = c.pool.add(pm);
            if (ci.prepackedStaticMacroArgs() != null) {
                int staticCid = c.pool.addUnique(ci.prepackedStaticMacroArgs());
                emitDepthGuardedInvokeDynamic(c, targetCid, true, staticCid, -1,
                        "macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), csCid);
            } else if (pm.argStorageNs() == null && pm.argEntityTarget() == null
                    && ci.macroDesc() != null && ci.macroDesc().argBlockPos() == null) {
                List<String> targetParams = ci.macroDesc().targetParamNames();
                List<String> boundNames = ci.macroDesc().boundArgNames();
                List<Expr> boundExprs = ci.args();
                ExprBytecodeEmitter.pushInt(mv, targetParams.size());
                mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
                for (int i = 0; i < targetParams.size(); i++) {
                    int bIdx = boundNames.indexOf(targetParams.get(i));
                    if (bIdx >= 0 && bIdx < boundExprs.size()) {
                        mv.visitInsn(DUP);
                        ExprBytecodeEmitter.pushInt(mv, i);
                        ExprBytecodeEmitter.emitExprAsObject(c, boundExprs.get(bIdx));
                        mv.visitInsn(AASTORE);
                    }
                }
                mv.visitVarInsn(ASTORE, c.layout.scratchRef0);

                emitDepthGuardedInvokeDynamic(c, targetCid, true, -1, c.layout.scratchRef0,
                        "macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), csCid);
            } else {
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
                ExprBytecodeEmitter.emitConst(c, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
                emitBoundArgValuesArray(c, ci.args());
                ExprBytecodeEmitter.emitMacroArgsOrNull(c, macroCallDescNeedsCallerArgs(ci.macroDesc(), pm));
                ExprBytecodeEmitter.emitConst(c, c.paramNamesConstId, "Ljava/lang/Object;");
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.EXTRACT_MACRO_ARGS);
                mv.visitVarInsn(ASTORE, c.layout.scratchRef0);

                emitDepthGuardedInvokeDynamic(c, targetCid, true, -1, c.layout.scratchRef0,
                        "macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), csCid);
            }
        } else if (target instanceof Callee.DynamicMacro) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
            emitBoundArgValuesArray(c, ci.args());
            ExprBytecodeEmitter.emitMacroArgsOrNull(c, macroCallDescNeedsCallerArgs(ci.macroDesc(), target));
            ExprBytecodeEmitter.emitConst(c, c.paramNamesConstId, "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.INVOKE_DYNAMIC_MACRO);
        } else if (target instanceof Callee.TagMacro) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(ci.macroDesc()), "Ljava/lang/Object;");
            emitBoundArgValuesArray(c, ci.args());
            ExprBytecodeEmitter.emitMacroArgsOrNull(c, macroCallDescNeedsCallerArgs(ci.macroDesc(), target));
            ExprBytecodeEmitter.emitConst(c, c.paramNamesConstId, "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.INVOKE_TAG_MACRO);
        } else if (target instanceof Callee.DynamicTarget dt) {
            List<String> callerParamNames = c.lf.params().stream().map(MacroParamSchema::name).toList();
            int[] targetParamSlots = dt.targetTemplate().resolveParamSlots(callerParamNames);
            SemanticToCfgLowerer.DynamicTargetCallDesc dynDesc = new SemanticToCfgLowerer.DynamicTargetCallDesc(
                    dt.targetTemplate(), targetParamSlots, dt.boundArgNames(), ci.args(),
                    dt.argStorageNs(), dt.argStoragePath(), dt.argEntityTarget(), dt.argEntityPath(),
                    dt.argBlockPos(), dt.argBlockPath(), dt.rawFallbackTemplate());
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            ExprBytecodeEmitter.emitConst(c, c.pool.add(dynDesc), "Ljava/lang/Object;");
            ExprBytecodeEmitter.emitMacroArgsOrNull(c);
            ExprBytecodeEmitter.emitConst(c, c.paramNamesConstId, "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.INVOKE_DYNAMIC_FUNCTION_CALL);
        }
        if (markReturnRunTag) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "returnRunTagCall", "Z");
        }
        if (!ci.captureResult()) {
            emitClearStateReturn(c);
            if (ci.bailoutBlockId() >= 0) {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingQuota", "I");
                mv.visitJumpInsn(IFLE, c.blockLabels[ci.bailoutBlockId()]);
            }
        } else if (ci.bailoutBlockId() >= 0) {
            // Preserve callee return capture if callee executed /return on its final quota unit;
            // otherwise bail out immediately when remainingQuota <= 0.
            Label keepGoing = new Label();
            String st = abi.execStateInternalName();
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(IFNE, keepGoing);
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
            mv.visitJumpInsn(IFLE, c.blockLabels[ci.bailoutBlockId()]);
            mv.visitLabel(keepGoing);
        }
    }

    private void emitDepthGuardedInvokeDynamic(
            MethodEmitCtx c, int targetCid, boolean isMacroCall, int staticMacroCid, int localMacroArgsSlot,
            String indyName, String indyDesc, int csCid
    ) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        c.classState.needsCallFallback = true;

        Label fallbackLbl = new Label();
        Label afterCallLbl = new Label();

        // Push callee arguments ONCE (shared across both hot INVOKEDYNAMIC and cold call$fb fallback!)
        pushMethodParams(mv, false);
        if (isMacroCall) {
            if (staticMacroCid >= 0) {
                ExprBytecodeEmitter.emitConst(c, staticMacroCid, "[Ljava/lang/Object;");
            } else {
                mv.visitVarInsn(ALOAD, localMacroArgsSlot);
                mv.visitTypeInsn(CHECKCAST, "[Ljava/lang/Object;");
            }
        }

        // Compact single-load depth guard + increment (inlined by C2; exception unwind restores at outer entrypoint)
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitMethodInsn(INVOKEVIRTUAL, st, "enterCall", "()Z", false);
        mv.visitJumpInsn(IFEQ, fallbackLbl);

        mv.visitInvokeDynamicInsn(indyName, indyDesc, CALLSITE_BSM, csCid);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitMethodInsn(INVOKEVIRTUAL, st, "exitCall", "()V", false);
        mv.visitJumpInsn(GOTO, afterCallLbl);

        // Cold heap-queue trampoline fallback via shared class-local helper (~6 bytes per callsite!)
        mv.visitLabel(fallbackLbl);
        if (!isMacroCall) {
            mv.visitInsn(ACONST_NULL);
        }
        ExprBytecodeEmitter.emitConst(c, targetCid, "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, c.classState.className, "call$fb", callFallbackHelperDesc(), false);

        mv.visitLabel(afterCallLbl);
    }

    private String callFallbackHelperDesc() {
        return "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                + "DDDFFI[Ljava/lang/Object;Ljava/lang/Object;)V";
    }

    private String spillEagerHelperDesc() {
        return "(" + abi.levelDesc() + "[ILjava/lang/Object;JJ)V";
    }

    static boolean hasDeferredPromotedReset(LoweredFunction lf) {
        if (lf.promotedSlots().isEmpty()) return false;
        for (BasicBlock b : lf.blocks()) {
            for (LoweredInst inst : b.instructions()) {
                if (inst instanceof LoweredInst.IntrinsicInst ii
                        && !ii.captureResult()
                        && "score.reset".equals(ii.desc().name())
                        && !ii.args().isEmpty()
                        && ii.args().get(0) instanceof Expr.Const con
                        && con.value() instanceof ScoreSlot ss
                        && lf.promotedIndexOf(ss) >= 0) {
                    return true;
                }
            }
        }
        return false;
    }

    void emitPendingClassHelpers(ClassWriter cw, ClassEmitState classState) {
        if (classState.needsCallFallback) {
            MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "call$fb", callFallbackHelperDesc(), null, null);
            mv.visitCode();
            // Params: 0=state, 1=level, 2=exec, 3..4=x, 5..6=y, 7..8=z, 9=yaw, 10=pitch, 11=flags, 12=macroArgs, 13=target
            mv.visitVarInsn(ALOAD, 0);
            mv.visitVarInsn(ALOAD, 13);
            mv.visitVarInsn(ALOAD, 1);
            mv.visitVarInsn(ALOAD, 2);
            mv.visitVarInsn(DLOAD, 3);
            mv.visitVarInsn(DLOAD, 5);
            mv.visitVarInsn(DLOAD, 7);
            mv.visitVarInsn(FLOAD, 9);
            mv.visitVarInsn(FLOAD, 10);
            mv.visitVarInsn(ILOAD, 11);
            mv.visitVarInsn(ALOAD, 12);
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.INVOKE_HEAP_QUEUE_FALLBACK);
            mv.visitInsn(RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }
        if (classState.needsSpillEagerHelper) {
            emitSpillEagerHelper(cw);
        }
    }

    private void emitSpillEagerHelper(ClassWriter cw) {
        String metaOwner = Type.getInternalName(ShadowSpillMeta.class);
        String psOwner = Type.getInternalName(PromotedSlot.class);
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, "spill$eager", spillEagerHelperDesc(), null, null);
        mv.visitCode();
        // Params: 0=level, 1=int[] vals, 2=Object metaObj, 3..4=long dirty, 5..6=long present
        // Locals: 7=PromotedSlot[] slots, 8=int[] indices, 9=int j, 10=int len, 11..12=long bit, 13=PromotedSlot ps
        mv.visitVarInsn(ALOAD, 2);
        mv.visitTypeInsn(CHECKCAST, metaOwner);
        mv.visitInsn(DUP);
        mv.visitMethodInsn(INVOKEVIRTUAL, metaOwner, "flushSlots", "()[L" + psOwner + ";", false);
        mv.visitVarInsn(ASTORE, 7);
        mv.visitMethodInsn(INVOKEVIRTUAL, metaOwner, "flushSlotIndices", "()[I", false);
        mv.visitVarInsn(ASTORE, 8);

        mv.visitVarInsn(ALOAD, 7);
        mv.visitInsn(ARRAYLENGTH);
        mv.visitVarInsn(ISTORE, 10);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, 9);

        Label loopHdr = new Label();
        Label loopNext = new Label();
        Label loopExit = new Label();

        mv.visitLabel(loopHdr);
        mv.visitVarInsn(ILOAD, 9);
        mv.visitVarInsn(ILOAD, 10);
        mv.visitJumpInsn(IF_ICMPGE, loopExit);

        // long bit = 1L << indices[j];
        mv.visitInsn(LCONST_1);
        mv.visitVarInsn(ALOAD, 8);
        mv.visitVarInsn(ILOAD, 9);
        mv.visitInsn(IALOAD);
        mv.visitInsn(LSHL);
        mv.visitVarInsn(LSTORE, 11);

        // if ((dirty & bit) == 0L) continue;
        mv.visitVarInsn(LLOAD, 3);
        mv.visitVarInsn(LLOAD, 11);
        mv.visitInsn(LAND);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, loopNext);

        mv.visitVarInsn(ALOAD, 7);
        mv.visitVarInsn(ILOAD, 9);
        mv.visitInsn(AALOAD);
        mv.visitVarInsn(ASTORE, 13);

        Label doReset = new Label();
        mv.visitVarInsn(LLOAD, 5);
        mv.visitVarInsn(LLOAD, 11);
        mv.visitInsn(LAND);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, doReset);

        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 13);
        mv.visitMethodInsn(INVOKEVIRTUAL, psOwner, "holderName", "()Ljava/lang/String;", false);
        mv.visitVarInsn(ALOAD, 13);
        mv.visitMethodInsn(INVOKEVIRTUAL, psOwner, "objective", "()Ljava/lang/String;", false);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ILOAD, 9);
        mv.visitInsn(IALOAD);
        RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE);
        mv.visitJumpInsn(GOTO, loopNext);

        mv.visitLabel(doReset);
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 13);
        mv.visitMethodInsn(INVOKEVIRTUAL, psOwner, "holderName", "()Ljava/lang/String;", false);
        mv.visitVarInsn(ALOAD, 13);
        mv.visitMethodInsn(INVOKEVIRTUAL, psOwner, "objective", "()Ljava/lang/String;", false);
        RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.RESET_NAMED_SCORE);
        mv.visitInsn(POP);

        mv.visitLabel(loopNext);
        mv.visitIincInsn(9, 1);
        mv.visitJumpInsn(GOTO, loopHdr);

        mv.visitLabel(loopExit);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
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

        if (ri.fromLastResult()) {
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_1); mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, c.layout.lastSuccess); mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, c.layout.lastResult); mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        } else if (ri.isFail()) {
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_1); mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_0); mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_0); mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        } else {
            ExprBytecodeEmitter.emitExprAsInt(c, ri.value());
            mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_1); mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitInsn(ICONST_1); mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        }
        mv.visitJumpInsn(GOTO, c.blockLabels[ri.exitBlockId()]);
    }

    private void emitWriteNonPromotedScore(MethodEmitCtx c, ScoreSlot slot, int valueLocal) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.SelfEntity) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            ExprBytecodeEmitter.emitStringConst(c, slot.objective());
            c.mv.visitVarInsn(ILOAD, valueLocal);
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.SET_ENTITY_SCORE);
        } else {
            ExprBytecodeEmitter.emitStringConst(c, ((ScoreHolder.Named) slot.holder()).name());
            ExprBytecodeEmitter.emitStringConst(c, slot.objective());
            c.mv.visitVarInsn(ILOAD, valueLocal);
            RuntimeBridgeContract.emitCall(c.mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE);
        }
    }

    private void emitWriteNonPromotedScoreWithResult(MethodEmitCtx c, ScoreSlot slot, int valueLocal) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.SelfEntity) {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            ExprBytecodeEmitter.emitStringConst(c, slot.objective());
            mv.visitVarInsn(ILOAD, valueLocal);
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_ENTITY_SCORE_CHECKED);
        } else {
            ExprBytecodeEmitter.emitStringConst(c, ((ScoreHolder.Named) slot.holder()).name());
            ExprBytecodeEmitter.emitStringConst(c, slot.objective());
            mv.visitVarInsn(ILOAD, valueLocal);
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE_CHECKED);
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

    private static void emitStoreLocal(MethodVisitor mv, EmitTargetContext.LocalSlot info) {
        switch (info.type()) {
            case INT, BOOL -> mv.visitVarInsn(ISTORE, info.jvmSlot());
            case DOUBLE -> mv.visitVarInsn(DSTORE, info.jvmSlot());
            case FLOAT -> mv.visitVarInsn(FSTORE, info.jvmSlot());
            default -> mv.visitVarInsn(ASTORE, info.jvmSlot());
        }
    }

    // ---- Non-Propagating Loop Metadata Discovery (for Opaque/Macro Early-Return Trapping) ----

    private static Set<Integer> collectNonPropLoopIds(Region root) {
        Set<Integer> ids = new HashSet<>();
        int[] seq = new int[]{0};
        collectNonPropLoopIdsRec(root, seq, ids);
        return ids;
    }

    private static void collectNonPropLoopIdsRec(Region r, int[] seq, Set<Integer> out) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Loop l) {
                int id = seq[0]++;
                if (!l.propagateReturn()) out.add(id);
                collectNonPropLoopIdsRec(l.body(), seq, out);
            } else {
                for (Region child : op.childRegions()) {
                    collectNonPropLoopIdsRec(child, seq, out);
                }
            }
        }
    }

    private static Map<Integer, int[]> computeNonPropLoopsFromLowered(
            LoweredFunction lf, Set<Integer> knownNonPropLoopIds
    ) {
        if (lf.loopCount() <= 0) return Map.of();
        Map<Integer, Integer> loopExitFromReturns = new HashMap<>();
        Set<Integer> nonPropFromInsts = new HashSet<>();
        for (BasicBlock b : lf.blocks()) {
            for (LoweredInst inst : b.instructions()) {
                if (inst instanceof LoweredInst.ReturnInst ri && ri.nonPropLoopId() >= 0) {
                    loopExitFromReturns.putIfAbsent(ri.nonPropLoopId(), ri.nonPropLoopExitBlockId());
                } else if (inst instanceof LoweredInst.LoopMarkIter lm && !lm.propagateReturn()) {
                    nonPropFromInsts.add(lm.loopId());
                    if (lm.loopExitBlockId() >= 0) {
                        loopExitFromReturns.putIfAbsent(lm.loopId(), lm.loopExitBlockId());
                    }
                }
            }
        }
        Set<Integer> nonPropLoops = new HashSet<>(knownNonPropLoopIds);
        nonPropLoops.addAll(nonPropFromInsts);
        nonPropLoops.addAll(loopExitFromReturns.keySet());
        if (nonPropLoops.isEmpty()) return Map.of();

        int n = lf.blocks().size();
        int[] entryTargetOfLoop = new int[lf.loopCount()];
        int[] backedgeTargetOfLoop = new int[lf.loopCount()];
        Arrays.fill(entryTargetOfLoop, -1);
        Arrays.fill(backedgeTargetOfLoop, -1);
        List<List<Integer>> backedgesOfLoop = new ArrayList<>(lf.loopCount());
        for (int i = 0; i < lf.loopCount(); i++) backedgesOfLoop.add(new ArrayList<>());

        // Build predecessor edges & find loop headers and backedge blocks
        List<List<Integer>> preds = new ArrayList<>(n);
        List<List<Integer>> succs = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            preds.add(new ArrayList<>());
            succs.add(new ArrayList<>());
        }
        for (int b = 0; b < n; b++) {
            List<LoweredInst> insts = lf.blocks().get(b).instructions();
            for (int i = 0; i < insts.size(); i++) {
                LoweredInst inst = insts.get(i);
                if (inst instanceof LoweredInst.LoopMarkIter lm && i + 1 < insts.size()
                        && insts.get(i + 1) instanceof LoweredInst.Jump j) {
                    if (lm.isFirstIter()) {
                        entryTargetOfLoop[lm.loopId()] = j.targetBlockId();
                    } else {
                        backedgesOfLoop.get(lm.loopId()).add(b);
                        backedgeTargetOfLoop[lm.loopId()] = j.targetBlockId();
                    }
                }
                addSuccs(inst, b, succs, preds);
            }
        }

        Map<Integer, int[]> blockToNonProp = new HashMap<>();
        // Process outer-to-inner (ascending loopId) so inner loops overwrite outer loops!
        List<Integer> sortedIds = new ArrayList<>(nonPropLoops);
        sortedIds.sort(Integer::compareTo);
        for (int loopId : sortedIds) {
            if (loopId < 0 || loopId >= lf.loopCount()) continue;
            // Always prefer backedge target as the true loop header so CfgLicmPass preheaders inserted
            // on the LoopMarkIter(isFirstIter=true) entry edge never masquerade as the loop header!
            int hdr = backedgeTargetOfLoop[loopId];
            if (hdr < 0) {
                hdr = resolveLoopHeaderFromEntry(lf, entryTargetOfLoop[loopId]);
            }
            if (hdr < 0 || hdr >= n) continue;

            // Compute natural loop blocks (backedge reverse BFS to real hdr)
            Set<Integer> loopBody = new HashSet<>();
            loopBody.add(hdr);
            Deque<Integer> q = new ArrayDeque<>();
            for (int be : backedgesOfLoop.get(loopId)) {
                if (loopBody.add(be)) q.add(be);
            }
            while (!q.isEmpty()) {
                int cur = q.poll();
                for (int p : preds.get(cur)) {
                    if (loopBody.add(p)) q.add(p);
                }
            }

            Integer exitBlk = loopExitFromReturns.get(loopId);
            if (exitBlk == null) {
                // Collect ALL structural exit targets leaving loopBody (excluding function exitBlockId)
                LinkedHashSet<Integer> exitTargets = new LinkedHashSet<>();
                for (int b : loopBody) {
                    for (int s : succs.get(b)) {
                        if (!loopBody.contains(s) && s != lf.exitBlockId()) {
                            exitTargets.add(s);
                        }
                    }
                }
                if (exitTargets.size() == 1) {
                    exitBlk = exitTargets.iterator().next();
                } else if (exitTargets.size() > 1) {
                    exitBlk = findCommonLoopExit(exitTargets, loopBody, lf.exitBlockId(), succs);
                }
            }
            // Only for unreferenced orphan exit blocks (loops whose ONLY exit is an implicit opaque/macro
            // return with zero explicit CFG predecessors): verify preds is empty so compacted live blocks
            // at hdr + 1 are never mistaken for the loop exit!
            if (exitBlk == null && hdr + 1 < n && !loopBody.contains(hdr + 1)
                    && (hdr + 1) != lf.exitBlockId() && preds.get(hdr + 1).isEmpty()) {
                exitBlk = hdr + 1;
            }
            if (exitBlk == null) exitBlk = lf.exitBlockId();

            // Also include any blocks inside the loop reachable from hdr before exitBlk / lf.exitBlockId()
            // (covers break/early-exit paths inside the loop body!)
            Deque<Integer> fq = new ArrayDeque<>();
            fq.add(hdr);
            Set<Integer> fullBody = new HashSet<>();
            fullBody.add(hdr);
            while (!fq.isEmpty()) {
                int cur = fq.poll();
                for (int s : succs.get(cur)) {
                    if (s == exitBlk || s == lf.exitBlockId()) continue;
                    if (fullBody.add(s)) fq.add(s);
                }
            }
            int[] pair = new int[]{loopId, exitBlk};
            for (int b : fullBody) {
                blockToNonProp.put(b, pair);
            }
        }
        return blockToNonProp;
    }

    /**
     * Resolves the real loop header from a {@code LoopMarkIter(isFirstIter=true); Jump(target)} edge,
     * stepping past any pure straight-line {@code CfgLicmPass} preheader block(s) into the header's
     * leading {@link LoweredInst.QuotaCheck}.
     */
    private static int resolveLoopHeaderFromEntry(LoweredFunction lf, int startBlockId) {
        int n = lf.blocks().size();
        int cur = startBlockId;
        Set<Integer> seen = new HashSet<>();
        while (cur >= 0 && cur < n && seen.add(cur)) {
            List<LoweredInst> insts = lf.blocks().get(cur).instructions();
            if (insts.isEmpty() || insts.get(0) instanceof LoweredInst.QuotaCheck) {
                return cur;
            }
            LoweredInst last = insts.get(insts.size() - 1);
            if (!(last instanceof LoweredInst.Jump j)) {
                return cur;
            }
            int next = j.targetBlockId();
            if (next < 0 || next >= n) return cur;
            boolean purePreheader = true;
            for (int i = 0; i < insts.size() - 1; i++) {
                LoweredInst li = insts.get(i);
                if (!(li instanceof LoweredInst.WriteStateInst || li instanceof LoweredInst.IntrinsicInst)) {
                    purePreheader = false;
                    break;
                }
            }
            if (!purePreheader) return cur;
            List<LoweredInst> nextInsts = lf.blocks().get(next).instructions();
            if (!nextInsts.isEmpty() && nextInsts.get(0) instanceof LoweredInst.QuotaCheck) {
                return next;
            }
            cur = next;
        }
        return startBlockId;
    }

    /**
     * When a natural loop has multiple exit targets (e.g. a break branch {@code stmt; Jump(exit)}
     * plus a direct edge to {@code exit}), returns the earliest common post-exit convergence block.
     */
    private static int findCommonLoopExit(
            Set<Integer> exitTargets, Set<Integer> loopBody, int fnExitId, List<List<Integer>> succs
    ) {
        List<Map<Integer, Integer>> distMaps = new ArrayList<>(exitTargets.size());
        Set<Integer> common = null;
        for (int t : exitTargets) {
            Map<Integer, Integer> dist = new HashMap<>();
            Deque<Integer> bfs = new ArrayDeque<>();
            dist.put(t, 0);
            bfs.add(t);
            while (!bfs.isEmpty()) {
                int u = bfs.poll();
                int d = dist.get(u);
                for (int s : succs.get(u)) {
                    if (s == fnExitId || loopBody.contains(s)) continue;
                    if (!dist.containsKey(s)) {
                        dist.put(s, d + 1);
                        bfs.add(s);
                    }
                }
            }
            distMaps.add(dist);
            if (common == null) {
                common = new LinkedHashSet<>(dist.keySet());
            } else {
                common.retainAll(dist.keySet());
            }
        }
        if (common != null && !common.isEmpty()) {
            int best = -1;
            int bestScore = Integer.MAX_VALUE;
            for (int candidate : common) {
                int sumDist = 0;
                for (Map<Integer, Integer> dm : distMaps) {
                    sumDist += dm.get(candidate);
                }
                if (sumDist < bestScore) {
                    bestScore = sumDist;
                    best = candidate;
                }
            }
            if (best >= 0) return best;
        }
        return exitTargets.iterator().next();
    }

    private static void addSuccs(LoweredInst inst, int b, List<List<Integer>> succs, List<List<Integer>> preds) {
        if (inst instanceof LoweredInst.Jump j) {
            linkEdge(b, j.targetBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.CondBranch cb) {
            linkEdge(b, cb.trueBlockId(), succs, preds);
            linkEdge(b, cb.falseBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.SwitchInst sw) {
            linkEdge(b, sw.defaultBlockId(), succs, preds);
            for (int t : sw.targetBlockIds()) linkEdge(b, t, succs, preds);
        } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
            linkEdge(b, flb.bodyBlockId(), succs, preds);
            linkEdge(b, flb.emptyBlockId(), succs, preds);
            linkEdge(b, flb.exitBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
            linkEdge(b, fln.bodyBlockId(), succs, preds);
            linkEdge(b, fln.exitBlockId(), succs, preds);
        } else if (inst instanceof LoweredInst.BranchIfCalleeReturned br) {
            linkEdge(b, br.returnedBlockId(), succs, preds);
            linkEdge(b, br.noReturnBlockId(), succs, preds);
        }
    }

    private static void linkEdge(int from, int to, List<List<Integer>> succs, List<List<Integer>> preds) {
        if (to >= 0 && to < succs.size()) {
            succs.get(from).add(to);
            preds.get(to).add(from);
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
            else if (con.value() instanceof Expr embedded) collectExprLocals(embedded, out);
            else if (con.value() instanceof NbtValueExpr nbt) collectNbtExprLocals(nbt, out);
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
        } else if (expr instanceof NbtValueExpr.StringSlice ss) {
            collectNbtExprLocals(ss.source(), out);
            collectExprLocals(ss.start(), out);
            collectExprLocals(ss.end(), out);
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

    static void pushMethodParams(MethodVisitor mv, boolean includeMacroArgs) {
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, L_Z);
        mv.visitVarInsn(FLOAD, L_YAW); mv.visitVarInsn(FLOAD, L_PITCH);
        mv.visitVarInsn(ILOAD, L_FLAGS);
        if (includeMacroArgs) mv.visitVarInsn(ALOAD, L_MACRO);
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

    static final class MethodEmitCtx implements EmitTargetContext {
        final MethodVisitor mv;
        final RuntimeAbiSpec abi;
        final LoweredFunction lf;
        final LocalLayout layout;
        final ConstPool.Builder pool;
        final CallSiteResolver resolver;
        final Label[] blockLabels;
        final boolean isMacro;
        final int paramNamesConstId;
        final int returnIntIrLocal;
        final boolean materializeCtxOnExit;
        final Map<Integer, int[]> nonPropLoopByBlock;
        final ClassEmitState classState;
        final EmitTargetContext.LocalSlot[] unboxedMacroArgs;
        final boolean needsLazyMacroArray;
        final String boxHelperDesc;
        final boolean writeBackLastResultOnExit;
        final boolean hasDeferredPromotedReset;

        MethodEmitCtx(MethodVisitor mv, RuntimeAbiSpec abi, LoweredFunction lf, LocalLayout layout,
                      ConstPool.Builder pool, CallSiteResolver resolver, Label[] blockLabels,
                      boolean isMacro, int paramNamesConstId, int returnIntIrLocal,
                      boolean materializeCtxOnExit, Map<Integer, int[]> nonPropLoopByBlock,
                      ClassEmitState classState) {
            this(mv, abi, lf, layout, pool, resolver, blockLabels, isMacro, paramNamesConstId,
                    returnIntIrLocal, materializeCtxOnExit, nonPropLoopByBlock, classState, null, false, null, false);
        }

        MethodEmitCtx(MethodVisitor mv, RuntimeAbiSpec abi, LoweredFunction lf, LocalLayout layout,
                      ConstPool.Builder pool, CallSiteResolver resolver, Label[] blockLabels,
                      boolean isMacro, int paramNamesConstId, int returnIntIrLocal,
                      boolean materializeCtxOnExit, Map<Integer, int[]> nonPropLoopByBlock,
                      ClassEmitState classState, EmitTargetContext.LocalSlot[] unboxedMacroArgs,
                      boolean needsLazyMacroArray, String boxHelperDesc, boolean writeBackLastResultOnExit) {
            this.mv = mv; this.abi = abi; this.lf = lf; this.layout = layout;
            this.pool = pool; this.resolver = resolver; this.blockLabels = blockLabels;
            this.isMacro = isMacro; this.paramNamesConstId = paramNamesConstId;
            this.returnIntIrLocal = returnIntIrLocal;
            this.materializeCtxOnExit = materializeCtxOnExit;
            this.nonPropLoopByBlock = nonPropLoopByBlock;
            this.classState = classState;
            this.unboxedMacroArgs = unboxedMacroArgs;
            this.needsLazyMacroArray = needsLazyMacroArray;
            this.boxHelperDesc = boxHelperDesc;
            this.writeBackLastResultOnExit = writeBackLastResultOnExit;
            this.hasDeferredPromotedReset = hasDeferredPromotedReset(lf);
        }

        @Override public MethodVisitor mv() { return mv; }
        @Override public RuntimeAbiSpec abi() { return abi; }
        @Override public ConstPool.Builder pool() { return pool; }
        @Override public int stateSlot() { return L_STATE; }
        @Override public int levelSlot() { return L_LEVEL; }
        @Override public int executorSlot() { return L_EXECUTOR; }
        @Override public int xSlot() { return L_X; }
        @Override public int ySlot() { return L_Y; }
        @Override public int zSlot() { return L_Z; }
        @Override public int yawSlot() { return L_YAW; }
        @Override public int pitchSlot() { return L_PITCH; }
        @Override public int flagsSlot() { return L_FLAGS; }
        @Override public int macroArgsSlot() { return isMacro ? L_MACRO : -1; }
        @Override public void emitLoadMacroArgsOrNull(boolean needed) {
            if (isMacro) {
                mv.visitVarInsn(ALOAD, L_MACRO);
                return;
            }
            if (!needed || !needsLazyMacroArray) {
                mv.visitInsn(ACONST_NULL);
                return;
            }
            if (unboxedMacroArgs == null || unboxedMacroArgs.length == 0) {
                ExprBytecodeEmitter.emitConst(this, pool.addUnique(EMPTY_HOLE_ARRAY), "[Ljava/lang/Object;");
                return;
            }
            int lazySlot = layout.lazyMacroArgsSlot;
            if (lazySlot < 0 || boxHelperDesc == null) {
                mv.visitInsn(ACONST_NULL);
                return;
            }
            Label haveArr = new Label();
            mv.visitVarInsn(ALOAD, lazySlot);
            mv.visitJumpInsn(IFNONNULL, haveArr);
            for (EmitTargetContext.LocalSlot hs : unboxedMacroArgs) {
                switch (hs.type()) {
                    case INT, BOOL -> mv.visitVarInsn(ILOAD, hs.jvmSlot());
                    case DOUBLE -> mv.visitVarInsn(DLOAD, hs.jvmSlot());
                    case FLOAT -> mv.visitVarInsn(FLOAD, hs.jvmSlot());
                    default -> mv.visitVarInsn(ALOAD, hs.jvmSlot());
                }
            }
            mv.visitMethodInsn(INVOKESTATIC, classState.className, "$boxMacroArgs", boxHelperDesc, false);
            mv.visitVarInsn(ASTORE, lazySlot);
            mv.visitLabel(haveArr);
            mv.visitVarInsn(ALOAD, lazySlot);
        }
        @Override public int scratchIntSlot() { return layout.scratchInt0; }
        @Override public int paramNamesConstId() { return paramNamesConstId; }
        @Override public int paramIndex(String paramName) { return lf.paramIndex(paramName); }
        @Override public LocalSlot unboxedMacroArg(int paramIndex) {
            return (unboxedMacroArgs != null && paramIndex >= 0 && paramIndex < unboxedMacroArgs.length)
                    ? unboxedMacroArgs[paramIndex] : null;
        }
        @Override public int promotedIndexOf(ScoreSlot slot) { return lf.promotedIndexOf(slot); }
        @Override public int promotedLocalSlot(int promotedIdx) { return layout.promotedSlot(promotedIdx); }
        @Override public int presentMaskSlot() { return layout.presentMask; }
        @Override public LocalSlot irLocal(int irLocalId) { return layout.irLocals.get(irLocalId); }
        @Override public boolean useIndexedConstPool() { return classState != null && classState.useIndexedConstPool; }
        @Override public boolean allowDirectLdcString(String s) { return classState == null || classState.allowDirectLdcString(s); }
    }

    static final class LocalLayout {
        final int lastSuccess;
        final int lastResult;
        final int dirtyMask;
        final int presentMask;
        final int[] promotedSlots;
        final Map<Integer, EmitTargetContext.LocalSlot> irLocals = new LinkedHashMap<>();
        final int[] ctxSaveBases;
        final int[] forkBases;
        final int[] loopFlags;
        final int scratchInt0;
        final int scratchInt1;
        final int scratchRef0;
        final int shadowSeqLocal;
        final int shadowBaseLocal;
        final int lazyMacroArgsSlot;

        LocalLayout(boolean isMacro, LoweredFunction lf, int extraIntParamIrLocal, int reservedExtraParamSlots) {
            this(isMacro, lf, extraIntParamIrLocal, reservedExtraParamSlots, false);
        }

        LocalLayout(boolean isMacro, LoweredFunction lf, int extraIntParamIrLocal, int reservedExtraParamSlots, boolean allocLazyMacroArgsSlot) {
            int next = (isMacro ? (L_MACRO + 1) : (L_FLAGS + 1)) + reservedExtraParamSlots;
            if (extraIntParamIrLocal >= 0) {
                irLocals.put(extraIntParamIrLocal, new EmitTargetContext.LocalSlot(next, ValueType.INT));
                next++;
            }
            this.lastSuccess = next++;
            this.lastResult = next++;
            this.dirtyMask = next; next += 2;
            this.presentMask = next; next += 2;

            int pCount = lf.promotedSlots().size();
            this.promotedSlots = new int[pCount];
            for (int i = 0; i < pCount; i++) {
                this.promotedSlots[i] = next++;
            }
            for (var e : lf.localTypes().entrySet()) {
                if (e.getKey() == extraIntParamIrLocal) continue;
                ValueType vt = e.getValue();
                irLocals.put(e.getKey(), new EmitTargetContext.LocalSlot(next, vt));
                next += vt.isWideJvmSlot() ? 2 : 1;
            }
            int csCount = lf.ctxSaveSlotCount();
            this.ctxSaveBases = new int[csCount];
            for (int s = 0; s < csCount; s++) {
                this.ctxSaveBases[s] = next;
                next += 11;
            }
            int fCount = lf.forkLoopCount();
            this.forkBases = new int[fCount];
            for (int f = 0; f < fCount; f++) {
                this.forkBases[f] = next;
                next += 3;
            }
            int lCount = lf.loopCount();
            this.loopFlags = new int[lCount];
            for (int l = 0; l < lCount; l++) {
                this.loopFlags[l] = next++;
            }
            this.scratchInt0 = next++;
            this.scratchInt1 = next++;
            this.scratchRef0 = next++;
            if (pCount > 0) {
                this.shadowSeqLocal = next++;
                this.shadowBaseLocal = next++;
            } else {
                this.shadowSeqLocal = -1;
                this.shadowBaseLocal = -1;
            }
            this.lazyMacroArgsSlot = allocLazyMacroArgsSlot ? next++ : -1;
        }

        /**
         * Builds a compacted region-local {@link LocalLayout} allocating dense JVM local indices
         * ONLY for the variables actually read or written inside a single outlined CFG region.
         */
        static LocalLayout compactedForRegion(
                boolean isMacro,
                LoweredFunction lf,
                int reservedExtraParamSlots,
                boolean needLastSuccess,
                boolean needLastResult,
                boolean needDirtyMask,
                boolean needPresentMask,
                boolean[] needPromoted,
                Set<Integer> needIrLocals,
                boolean[] needCtxSave,
                boolean[] needFork,
                boolean[] needLoopFlag
        ) {
            return new LocalLayout(isMacro, lf, reservedExtraParamSlots,
                    needLastSuccess, needLastResult, needDirtyMask, needPresentMask,
                    needPromoted, needIrLocals, needCtxSave, needFork, needLoopFlag);
        }

        private LocalLayout(
                boolean isMacro,
                LoweredFunction lf,
                int reservedExtraParamSlots,
                boolean needLastSuccess,
                boolean needLastResult,
                boolean needDirtyMask,
                boolean needPresentMask,
                boolean[] needPromoted,
                Set<Integer> needIrLocals,
                boolean[] needCtxSave,
                boolean[] needFork,
                boolean[] needLoopFlag
        ) {
            int next = (isMacro ? (L_MACRO + 1) : (L_FLAGS + 1)) + reservedExtraParamSlots;
            this.lastSuccess = needLastSuccess ? next++ : -1;
            this.lastResult = needLastResult ? next++ : -1;
            if (needDirtyMask) { this.dirtyMask = next; next += 2; } else { this.dirtyMask = -1; }
            if (needPresentMask) { this.presentMask = next; next += 2; } else { this.presentMask = -1; }

            int pCount = lf.promotedSlots().size();
            this.promotedSlots = new int[pCount];
            for (int i = 0; i < pCount; i++) {
                this.promotedSlots[i] = (i < needPromoted.length && needPromoted[i]) ? next++ : -1;
            }
            for (var e : lf.localTypes().entrySet()) {
                if (!needIrLocals.contains(e.getKey())) continue;
                ValueType vt = e.getValue();
                irLocals.put(e.getKey(), new EmitTargetContext.LocalSlot(next, vt));
                next += vt.isWideJvmSlot() ? 2 : 1;
            }
            int csCount = lf.ctxSaveSlotCount();
            this.ctxSaveBases = new int[csCount];
            for (int s = 0; s < csCount; s++) {
                if (s < needCtxSave.length && needCtxSave[s]) {
                    this.ctxSaveBases[s] = next;
                    next += 11;
                } else {
                    this.ctxSaveBases[s] = -1;
                }
            }
            int fCount = lf.forkLoopCount();
            this.forkBases = new int[fCount];
            for (int f = 0; f < fCount; f++) {
                if (f < needFork.length && needFork[f]) {
                    this.forkBases[f] = next;
                    next += 3;
                } else {
                    this.forkBases[f] = -1;
                }
            }
            int lCount = lf.loopCount();
            this.loopFlags = new int[lCount];
            for (int l = 0; l < lCount; l++) {
                this.loopFlags[l] = (l < needLoopFlag.length && needLoopFlag[l]) ? next++ : -1;
            }
            this.scratchInt0 = next++;
            this.scratchInt1 = next++;
            this.scratchRef0 = next++;
            if (needDirtyMask || needPresentMask) {
                this.shadowSeqLocal = next++;
                this.shadowBaseLocal = next++;
            } else {
                this.shadowSeqLocal = -1;
                this.shadowBaseLocal = -1;
            }
            this.lazyMacroArgsSlot = -1;
        }

        int promotedSlot(int idx) {
            int slot = promotedSlots[idx];
            if (slot < 0) throw new IllegalStateException("Unallocated region-local promoted slot: " + idx);
            return slot;
        }

        int ctxSaveBase(int saveSlot) {
            int base = ctxSaveBases[saveSlot];
            if (base < 0) throw new IllegalStateException("Unallocated region-local ctxSave slot: " + saveSlot);
            return base;
        }

        int forkLoopBase(int loopId) {
            int base = forkBases[loopId];
            if (base < 0) throw new IllegalStateException("Unallocated region-local forkLoop: " + loopId);
            return base;
        }

        int loopIterFlag(int loopId) {
            int slot = loopFlags[loopId];
            if (slot < 0) throw new IllegalStateException("Unallocated region-local loopFlag: " + loopId);
            return slot;
        }
    }
}
