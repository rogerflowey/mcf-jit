package com.mcfjit.jit.macro;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.jit.codegen.FusedMacroPrologueSpec;
import com.mcfjit.jit.codegen.SafeClassWriter;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.objectweb.asm.Opcodes.*;

/**
 * Test-only Wave R2 2-class Phase-1 standalone {@link FusedMacroGuard} and {@link FusedMacroInvoker}
 * compiler built directly on top of {@link FusedMacroGuardCompiler#preparePhase1Emitter}.
 * <p>
 * Production code uses Wave R3 single-class unboxed fusion via {@link FusedMacroGuardCompiler.Phase1Emitter}
 * embedded directly into {@code McfBytecodeCompiler.compileFusedMacro}.
 */
public final class FusedMacroTestCompiler {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final AtomicLong CLASS_SEQ = new AtomicLong(0);
    private static final String GENERATED_CLASS_PREFIX = "com/mcfjit/jit/macro/GeneratedFusedMacroTest$";

    private static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    private static final String GUARD_IFACE = Type.getInternalName(FusedMacroGuard.class);
    private static final String INVOKER_IFACE = Type.getInternalName(FusedMacroInvoker.class);
    private static final String HELPER_INTERNAL = Type.getInternalName(FusedMacroRuntimeHelper.class);
    private static final String STATE_DESC = Type.getDescriptor(IncrementalParseState.class);
    private static final String OBJ_ARRAY_DESC = "[Ljava/lang/Object;";
    private static final String MH_INTERNAL = "java/lang/invoke/MethodHandle";
    private static final String MH_DESC = "Ljava/lang/invoke/MethodHandle;";

    private static final String GUARD_METHOD_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;"
                    + STATE_DESC + ")Z";

    private static final String INVOKER_METHOD_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;"
                    + STATE_DESC
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI)Z";

    private static final String PHASE2_INVOKE_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI[Ljava/lang/Object;)V";

    /** Compiled standalone Phase-1 guard artifact exposing raw bytecode for verification tests. */
    public record CompiledGuardArtifact<S>(
            FusedMacroGuard<S> guard,
            byte[] bytecode,
            int totalHoles,
            boolean allLinesZeroStringify
    ) {}

    /** Compiled fused Phase-1 + Phase-2 invoker artifact exposing raw bytecode for verification tests. */
    public record CompiledInvokerArtifact<S>(
            FusedMacroInvoker<S> invoker,
            byte[] bytecode,
            int totalHoles,
            boolean allLinesZeroStringify
    ) {}

    private FusedMacroTestCompiler() {}

    /** Wraps a standalone Phase-2 {@code IrFunction -> MethodHandle} lambda into an {@link IrPhase2Compiler}. */
    public static IrPhase2Compiler phase2Stub(Function<IrFunction, MethodHandle> phase2Factory) {
        Objects.requireNonNull(phase2Factory, "phase2Factory");
        return new IrPhase2Compiler() {
            @Override
            public <S> FusedMacroInvoker<S> compileFused(
                    List<FusedMacroGuardCompiler.LineSpec> lines,
                    IrFunction irFunction,
                    McArgUnpacker unpacker,
                    int maxRedirectDepth,
                    boolean writeBackLastResultToState
            ) {
                MethodHandle mh = phase2Factory.apply(irFunction);
                if (mh == null) {
                    return null;
                }
                return FusedMacroTestCompiler.<S>compileMultiLineInvoker(lines, mh, unpacker, maxRedirectDepth).invoker();
            }
        };
    }

    /** Compiles a standalone Phase-1 {@link FusedMacroGuard} for a single line. */
    public static <S> CompiledGuardArtifact<S> compileGuard(
            FusedMacroGuardCompiler.LineSpec line,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileMultiLineGuard(List.of(line), unpacker, maxRedirectDepth);
    }

    /** Compiles an atomic multi-line Phase-1 {@link FusedMacroGuard} hoisting all lines' guards together. */
    public static <S> CompiledGuardArtifact<S> compileMultiLineGuard(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        FusedMacroGuardCompiler.Phase1Emitter emitter =
                FusedMacroGuardCompiler.preparePhase1Emitter(lines, unpacker, maxRedirectDepth);
        String className = GENERATED_CLASS_PREFIX + "Guard$" + CLASS_SEQ.incrementAndGet();
        List<Object> constants = new ArrayList<>();
        IdentityHashMap<Object, Integer> constantIds = new IdentityHashMap<>();
        FusedMacroPrologueSpec.ConstEmitter constEmitter = (mv, val, desc) ->
                emitCondy(mv, constants, constantIds, val, desc);

        ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, FusedMacroTestCompiler.class.getClassLoader());
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                new String[]{GUARD_IFACE});
        emitter.emitFieldsAndCtor(cw, className);

        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "validateAndExtract", GUARD_METHOD_DESC, null, null);
        mv.visitCode();
        Label deoptLabel = new Label();
        boolean deoptReferenced = emitter.emitBoxedPhase1Body(
                mv, className, constEmitter, 1, 2, 3, 4, 5, 6, deoptLabel);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);
        if (deoptReferenced) {
            mv.visitLabel(deoptLabel);
            mv.visitInsn(ICONST_0);
            mv.visitInsn(IRETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        byte[] bytecode = cw.toByteArray();
        try {
            MethodHandles.Lookup hl = LOOKUP.defineHiddenClassWithClassData(bytecode, List.copyOf(constants), false);
            Class<?> cls = hl.lookupClass();
            MethodHandle ctor = hl.findConstructor(cls, MethodType.methodType(void.class));
            @SuppressWarnings("unchecked")
            FusedMacroGuard<S> guard = (FusedMacroGuard<S>) ctor.invoke();
            return new CompiledGuardArtifact<>(guard, bytecode, emitter.holeCount(), emitter.allLinesZeroStringify());
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden FusedMacroGuard class " + className, t);
        }
    }

    /** Compiles a fused single-line Phase-1 -> Phase-2 {@link FusedMacroInvoker}. */
    public static <S> CompiledInvokerArtifact<S> compileInvoker(
            FusedMacroGuardCompiler.LineSpec line,
            MethodHandle phase2Handle,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileMultiLineInvoker(List.of(line), phase2Handle, unpacker, maxRedirectDepth);
    }

    /** Compiles a fused atomic multi-line Phase-1 -> Phase-2 {@link FusedMacroInvoker}. */
    public static <S> CompiledInvokerArtifact<S> compileMultiLineInvoker(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            MethodHandle phase2Handle,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        Objects.requireNonNull(phase2Handle, "phase2Handle");
        MethodHandle adapted = phase2Handle.type().equals(FusedMacroInvoker.PHASE2_METHOD_TYPE)
                ? phase2Handle
                : phase2Handle.asType(FusedMacroInvoker.PHASE2_METHOD_TYPE);

        FusedMacroGuardCompiler.Phase1Emitter emitter =
                FusedMacroGuardCompiler.preparePhase1Emitter(lines, unpacker, maxRedirectDepth);
        String className = GENERATED_CLASS_PREFIX + "Invoker$" + CLASS_SEQ.incrementAndGet();
        List<Object> constants = new ArrayList<>();
        IdentityHashMap<Object, Integer> constantIds = new IdentityHashMap<>();
        FusedMacroPrologueSpec.ConstEmitter constEmitter = (mv, val, desc) ->
                emitCondy(mv, constants, constantIds, val, desc);

        ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, FusedMacroTestCompiler.class.getClassLoader());
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                new String[]{INVOKER_IFACE});
        emitter.emitFieldsAndCtor(cw, className);

        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "tryExecute", INVOKER_METHOD_DESC, null, null);
        mv.visitCode();
        Label deoptLabel = new Label();

        int holeArgsLocal = 17;
        int totalHoles = emitter.holeCount();
        if (totalHoles == 0) {
            mv.visitFieldInsn(GETSTATIC, HELPER_INTERNAL, "EMPTY_OBJECT_ARRAY", OBJ_ARRAY_DESC);
        } else {
            emitIntConst(mv, totalHoles);
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
        }
        mv.visitVarInsn(ASTORE, holeArgsLocal);

        boolean deoptReferenced = emitter.emitBoxedPhase1Body(
                mv, className, constEmitter, 1, 2, 3, holeArgsLocal, 4, 18, deoptLabel);

        emitCondy(mv, constants, constantIds, adapted, MH_DESC);
        mv.visitVarInsn(ALOAD, 5);   // execState
        mv.visitVarInsn(ALOAD, 6);   // level
        mv.visitVarInsn(ALOAD, 7);   // executor
        mv.visitVarInsn(DLOAD, 8);   // x
        mv.visitVarInsn(DLOAD, 10);  // y
        mv.visitVarInsn(DLOAD, 12);  // z
        mv.visitVarInsn(FLOAD, 14);  // yaw
        mv.visitVarInsn(FLOAD, 15);  // pitch
        mv.visitVarInsn(ILOAD, 16);  // ctxFlags
        mv.visitVarInsn(ALOAD, holeArgsLocal);
        mv.visitMethodInsn(INVOKEVIRTUAL, MH_INTERNAL, "invokeExact", PHASE2_INVOKE_DESC, false);

        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);
        if (deoptReferenced) {
            mv.visitLabel(deoptLabel);
            mv.visitInsn(ICONST_0);
            mv.visitInsn(IRETURN);
        }
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        byte[] bytecode = cw.toByteArray();
        try {
            MethodHandles.Lookup hl = LOOKUP.defineHiddenClassWithClassData(bytecode, List.copyOf(constants), false);
            Class<?> cls = hl.lookupClass();
            MethodHandle ctor = hl.findConstructor(cls, MethodType.methodType(void.class));
            @SuppressWarnings("unchecked")
            FusedMacroInvoker<S> invoker = (FusedMacroInvoker<S>) ctor.invoke();
            return new CompiledInvokerArtifact<>(invoker, bytecode, totalHoles, emitter.allLinesZeroStringify());
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden FusedMacroInvoker class " + className, t);
        }
    }

    private static void emitCondy(
            MethodVisitor mv,
            List<Object> constants,
            IdentityHashMap<Object, Integer> constantIds,
            Object value,
            String descriptor
    ) {
        Integer existing = constantIds.get(value);
        int idx;
        if (existing != null) {
            idx = existing;
        } else {
            idx = constants.size();
            constants.add(value);
            constantIds.put(value, idx);
        }
        mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, idx));
    }

    private static void emitIntConst(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) {
            mv.visitInsn(ICONST_0 + v);
        } else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
            mv.visitIntInsn(BIPUSH, v);
        } else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
            mv.visitIntInsn(SIPUSH, v);
        } else {
            mv.visitLdcInsn(v);
        }
    }
}
