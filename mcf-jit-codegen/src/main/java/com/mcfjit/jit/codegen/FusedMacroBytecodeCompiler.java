package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.NonPropLoopAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;

import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/**
 * Package-private collaborator for Wave R3 single-class unboxed/boxed fused macro compilation
 * ({@link McfBytecodeCompiler#compileFusedMacro}) and conservative unboxed/lazy macro-args analysis.
 */
final class FusedMacroBytecodeCompiler {

    static final int MAX_UNBOXED_HOLE_PARAMS = 32;
    static final Object[] EMPTY_HOLE_ARRAY = new Object[0];

    private FusedMacroBytecodeCompiler() {}

    static McfBytecodeCompiler.CompiledFusedArtifact compileFusedMacro(
            McfBytecodeCompiler compiler,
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

        Set<Integer> nonPropLoopIds = NonPropLoopAnalyzer.collectNonPropLoopIds(fn.body());
        LoweredFunction full = effectiveLowerer.lower(fn, pack, effects, liveness, snapshots);
        Map<Integer, int[]> fullNonProp = NonPropLoopAnalyzer.computeNonPropLoopsFromLowered(full, nonPropLoopIds);

        int holeCount = prologueSpec.holeCount();
        ValueType[] holeTypes = new ValueType[holeCount];
        for (int k = 0; k < holeCount; k++) {
            holeTypes[k] = normalizeHoleStorageType(prologueSpec.holeStorageType(k));
        }

        int splitBudgetBytes = compiler.splitBudgetBytes();
        boolean eligibleUnboxed = holeCount <= MAX_UNBOXED_HOLE_PARAMS
                && fn.body().ops().size() <= 160
                && !hasIncompatibleUnboxedMacroArg(full, holeTypes);

        if (eligibleUnboxed) {
            boolean needsLazyMacroArray = needsLazyMacroArgsArray(full);
            try {
                McfBytecodeCompiler.CompiledFusedArtifact unboxed = compileFusedSingleUnboxed(
                        compiler, full, resolver, fullNonProp, prologueSpec, holeTypes,
                        needsLazyMacroArray, writeBackLastResult);
                int entrySize = unboxed.methodBytecodeSizes().getOrDefault(prologueSpec.entryMethodName(), 0);
                if (entrySize > McfBytecodeCompiler.MAX_FUSED_PHASE1_ENTRY_BYTES) {
                    return null;
                }
                int bodySize = unboxed.methodBytecodeSizes().getOrDefault("runFused", 0);
                if (bodySize <= splitBudgetBytes) {
                    return unboxed;
                }
            } catch (MethodTooLargeException ignored) {
                // Fall through to boxed / outlined single-class emission
            }
        }

        try {
            McfBytecodeCompiler.CompiledFusedArtifact boxed = compileFusedSingleBoxed(
                    compiler, full, resolver, fullNonProp, prologueSpec, writeBackLastResult);
            int entrySize = boxed.methodBytecodeSizes().getOrDefault(prologueSpec.entryMethodName(), 0);
            if (entrySize > McfBytecodeCompiler.MAX_FUSED_PHASE1_ENTRY_BYTES) {
                return null;
            }
            int bodySize = boxed.methodBytecodeSizes().getOrDefault("runMacro", 0);
            if (bodySize <= splitBudgetBytes) {
                return boxed;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to generic Layer-2 CFG Region Outliner inside the SAME HiddenClass!
        }

        String className = McfBytecodeCompiler.makeClassName(fn.id());
        try {
            McfBytecodeCompiler.CompiledArtifact outlined = CfgMethodOutliner.compileOutlinedFunction(
                    compiler, full, resolver, className, "runMacro", true, splitBudgetBytes, fullNonProp, prologueSpec);
            int entrySize = outlined.methodBytecodeSizes().getOrDefault(prologueSpec.entryMethodName(), 0);
            if (entrySize > McfBytecodeCompiler.MAX_FUSED_PHASE1_ENTRY_BYTES) {
                return null;
            }
            return new McfBytecodeCompiler.CompiledFusedArtifact(
                    fn.id(), className, prologueSpec.entryMethodName(),
                    outlined.bytecode(), outlined.constPool(), full,
                    false, outlined.methodCount(), outlined.methodBytecodeSizes());
        } catch (MethodTooLargeException ignored) {
            // Phase-1 prologue exceeded the 64 KB JVM method limit -> decline single-class fusion cleanly
            return null;
        }
    }

    private static McfBytecodeCompiler.CompiledFusedArtifact compileFusedSingleUnboxed(
            McfBytecodeCompiler compiler,
            LoweredFunction lowered,
            CallSiteResolver resolver,
            Map<Integer, int[]> nonPropMap,
            FusedMacroPrologueSpec spec,
            ValueType[] holeTypes,
            boolean needsLazyMacroArray,
            boolean writeBackLastResult
    ) {
        RuntimeAbiSpec abi = compiler.abi();
        String className = McfBytecodeCompiler.makeClassName(lowered.id());
        String runFusedDesc = buildUnboxedFusedDesc(abi.plainMethodDesc(), holeTypes);
        String boxHelperDesc = (needsLazyMacroArray && holeTypes.length > 0)
                ? buildBoxMacroArgsHelperDesc(holeTypes) : null;

        int holeCount = holeTypes.length;
        EmitTargetContext.LocalSlot[] runFusedHoleSlots = new EmitTargetContext.LocalSlot[holeCount];
        int paramNext = McfBytecodeCompiler.L_FLAGS + 1;
        for (int k = 0; k < holeCount; k++) {
            runFusedHoleSlots[k] = new EmitTargetContext.LocalSlot(paramNext, holeTypes[k]);
            paramNext += holeTypes[k].isWideJvmSlot() ? 2 : 1;
        }
        int extraParamSlots = paramNext - (McfBytecodeCompiler.L_FLAGS + 1);

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder pool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, spec.frameClassLoader());
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    new String[]{spec.interfaceInternalName()});
            cw.visitSource(lowered.sourceFile(), null);

            spec.emitFieldsAndCtor(cw, className);
            emitFusedUnboxedTryExecuteMethod(
                    abi, cw, className, "runFused", runFusedDesc, spec, holeTypes, pool, classState);
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "runFused", runFusedDesc, false, lowered,
                    pool, resolver, -1, -1, false, nonPropMap, classState, extraParamSlots, runFusedHoleSlots,
                    needsLazyMacroArray, boxHelperDesc, writeBackLastResult);
            if (boxHelperDesc != null) {
                emitBoxMacroArgsHelper(cw, holeTypes, boxHelperDesc);
            }
            compiler.emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!indexed && sizes.getOrDefault("runFused", 0) <= compiler.splitBudgetBytes()
                    && pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            return new McfBytecodeCompiler.CompiledFusedArtifact(
                    lowered.id(), className, spec.entryMethodName(),
                    bytes, pool.build(), lowered, true, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private static McfBytecodeCompiler.CompiledFusedArtifact compileFusedSingleBoxed(
            McfBytecodeCompiler compiler,
            LoweredFunction lowered,
            CallSiteResolver resolver,
            Map<Integer, int[]> nonPropMap,
            FusedMacroPrologueSpec spec,
            boolean writeBackLastResult
    ) {
        RuntimeAbiSpec abi = compiler.abi();
        String className = McfBytecodeCompiler.makeClassName(lowered.id());
        String runMacroDesc = abi.macroMethodDesc();

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder pool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, spec.frameClassLoader());
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    new String[]{spec.interfaceInternalName()});
            cw.visitSource(lowered.sourceFile(), null);

            spec.emitFieldsAndCtor(cw, className);
            emitFusedBoxedTryExecuteMethod(abi, cw, className, "runMacro", runMacroDesc, spec, pool, classState);
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "runMacro", runMacroDesc, true, lowered,
                    pool, resolver, -1, -1, false, nonPropMap, classState, 0, null,
                    false, null, writeBackLastResult);
            compiler.emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!indexed && sizes.getOrDefault("runMacro", 0) <= compiler.splitBudgetBytes()
                    && pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            return new McfBytecodeCompiler.CompiledFusedArtifact(
                    lowered.id(), className, spec.entryMethodName(),
                    bytes, pool.build(), lowered, false, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private static void emitFusedUnboxedTryExecuteMethod(
            RuntimeAbiSpec abi,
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

        emitPushFusedContextArgs(abi, mv, spec);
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

    static void emitFusedBoxedTryExecuteMethod(
            RuntimeAbiSpec abi,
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

        emitPushFusedContextArgs(abi, mv, spec);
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

    private static void emitPushFusedContextArgs(RuntimeAbiSpec abi, MethodVisitor mv, FusedMacroPrologueSpec spec) {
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

    // ---- Unboxed Hole Compatibility & Lazy Macro-Args Array Analysis ----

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

    private static boolean instHasIncompatibleUnboxedMacroArg(
            LoweredInst inst, LoweredFunction lf, ValueType[] holeTypes
    ) {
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
        if (inst instanceof LoweredInst.WriteLastResult wlr) {
            return exprHasIncompatibleUnboxedMacroArg(wlr.success(), lf, holeTypes, false)
                    || exprHasIncompatibleUnboxedMacroArg(wlr.result(), lf, holeTypes, false);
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
     * or indirect/dynamic macro calls).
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
        if (inst instanceof LoweredInst.WriteLastResult wlr) {
            return exprNeedsLazyMacroArray(wlr.success()) || exprNeedsLazyMacroArray(wlr.result());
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
}
