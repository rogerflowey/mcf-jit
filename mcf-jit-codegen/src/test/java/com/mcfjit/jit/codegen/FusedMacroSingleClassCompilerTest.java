package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Wave R3 unit tests for {@link McfBytecodeCompiler#compileFusedMacro}:
 * <ul>
 *   <li><b>Unboxed Register Mode</b>: proves ONE single unloadable HiddenClass implementing the
 *       target interface, ZERO {@code ANEWARRAY java/lang/Object}, ZERO {@code MethodHandle.invokeExact},
 *       ZERO primitive boxing ({@code Integer.valueOf}/{@code Double.valueOf}/{@code Float.valueOf}),
 *       ZERO {@code macroArgAs*} helper calls, exact edge-case preservation ({@code Integer.MIN_VALUE},
 *       {@code -1}), and zero-side-effect deopt!</li>
 *   <li><b>Boxed Single-Class Mode</b>: proves IR ops requiring {@code Object[]} (e.g.
 *       {@code ScoreHolder.MacroHolder}) still compile into ONE single HiddenClass with direct
 *       intra-class {@code INVOKESTATIC} and zero {@code MethodHandle}.</li>
 *   <li><b>Outlined Single-Class Mode</b>: proves oversized macro functions exceeding
 *       {@code splitBudgetBytes} outline via {@link CfgMethodOutliner} inside the SAME single
 *       HiddenClass while passing OW2 ASM {@code CheckClassAdapter.verify}.</li>
 * </ul>
 */
class FusedMacroSingleClassCompilerTest {

    @FunctionalInterface
    public interface TestFusedInvoker {
        boolean tryExecute(
                Object source,
                Object permKey,
                Object[] rawArgs,
                Object parseState,
                Object execState,
                Object level,
                Object executor,
                double x, double y, double z,
                float yaw, float pitch,
                int ctxFlags
        );
    }

    private static final String INVOKER_INTERNAL = Type.getInternalName(TestFusedInvoker.class);
    private static final String INVOKER_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI)Z";
    private static final String HELPER_INTERNAL = Type.getInternalName(FusedMacroSingleClassCompilerTest.class);

    public static long extractTestInt(Object raw) {
        if (raw instanceof Integer i) {
            return i.intValue() & 0xFFFFFFFFL;
        }
        return -1L;
    }

    public static double extractTestDouble(Object raw) {
        if (raw instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : Double.NaN;
        }
        return Double.NaN;
    }

    public static float extractTestFloat(Object raw) {
        if (raw instanceof Number n) {
            float f = n.floatValue();
            return Float.isFinite(f) ? f : Float.NaN;
        }
        return Float.NaN;
    }

    private static final CallSiteResolver NOOP_RESOLVER = new CallSiteResolver() {
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType()); }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType()); }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return new MutableCallSite(MockRuntimeOps.abiSpec().macroMethodType()); }
    };

    private static FusedMacroPrologueSpec makePrologueSpec(ValueType... holeTypes) {
        return new FusedMacroPrologueSpec() {
            @Override public String interfaceInternalName() { return INVOKER_INTERNAL; }
            @Override public String entryMethodName() { return "tryExecute"; }
            @Override public String entryMethodDesc() { return INVOKER_DESC; }
            @Override public int execStateLocal() { return 5; }
            @Override public int levelLocal() { return 6; }
            @Override public int executorLocal() { return 7; }
            @Override public int xLocal() { return 8; }
            @Override public int yLocal() { return 10; }
            @Override public int zLocal() { return 12; }
            @Override public int yawLocal() { return 14; }
            @Override public int pitchLocal() { return 15; }
            @Override public int flagsLocal() { return 16; }
            @Override public int firstFreeLocal() { return 17; }
            @Override public int holeCount() { return holeTypes.length; }
            @Override public ValueType holeStorageType(int holeIndex) { return holeTypes[holeIndex]; }
            @Override public ClassLoader frameClassLoader() { return TestFusedInvoker.class.getClassLoader(); }

            @Override
            public void emitFieldsAndCtor(ClassWriter cw, String genClass) {
                MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                mv.visitInsn(RETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
            }

            @Override
            public boolean emitPhase1Body(
                    MethodVisitor mv,
                    String genClass,
                    ConstEmitter constEmitter,
                    ValueType[] targetTypes,
                    int[] targetLocals,
                    int boxedHoleArrayLocal,
                    int nextFreeLocal,
                    Label deoptLabel
            ) {
                mv.visitVarInsn(ALOAD, 3);
                mv.visitJumpInsn(IFNULL, deoptLabel);
                mv.visitVarInsn(ALOAD, 3);
                mv.visitInsn(ARRAYLENGTH);
                ExprBytecodeEmitter.pushInt(mv, holeTypes.length);
                mv.visitJumpInsn(IF_ICMPLT, deoptLabel);

                int next = nextFreeLocal;
                for (int k = 0; k < holeTypes.length; k++) {
                    mv.visitVarInsn(ALOAD, 3);
                    ExprBytecodeEmitter.pushInt(mv, k);
                    mv.visitInsn(AALOAD);
                    if (targetTypes != null && targetLocals != null) {
                        switch (targetTypes[k]) {
                            case INT -> {
                                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractTestInt", "(Ljava/lang/Object;)J", false);
                                int tmp = next;
                                next += 2;
                                mv.visitVarInsn(LSTORE, tmp);
                                mv.visitVarInsn(LLOAD, tmp);
                                mv.visitInsn(LCONST_0);
                                mv.visitInsn(LCMP);
                                mv.visitJumpInsn(IFLT, deoptLabel);
                                mv.visitVarInsn(LLOAD, tmp);
                                mv.visitInsn(L2I);
                                mv.visitVarInsn(ISTORE, targetLocals[k]);
                            }
                            case DOUBLE -> {
                                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractTestDouble", "(Ljava/lang/Object;)D", false);
                                mv.visitVarInsn(DSTORE, targetLocals[k]);
                                mv.visitVarInsn(DLOAD, targetLocals[k]);
                                mv.visitVarInsn(DLOAD, targetLocals[k]);
                                mv.visitInsn(DCMPL);
                                mv.visitJumpInsn(IFNE, deoptLabel);
                            }
                            case FLOAT -> {
                                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractTestFloat", "(Ljava/lang/Object;)F", false);
                                mv.visitVarInsn(FSTORE, targetLocals[k]);
                                mv.visitVarInsn(FLOAD, targetLocals[k]);
                                mv.visitVarInsn(FLOAD, targetLocals[k]);
                                mv.visitInsn(FCMPL);
                                mv.visitJumpInsn(IFNE, deoptLabel);
                            }
                            case STRING -> {
                                int tmp = next++;
                                mv.visitVarInsn(ASTORE, tmp);
                                mv.visitVarInsn(ALOAD, tmp);
                                mv.visitTypeInsn(INSTANCEOF, "java/lang/String");
                                mv.visitJumpInsn(IFEQ, deoptLabel);
                                mv.visitVarInsn(ALOAD, tmp);
                                mv.visitTypeInsn(CHECKCAST, "java/lang/String");
                                mv.visitVarInsn(ASTORE, targetLocals[k]);
                            }
                            default -> {
                                int tmp = next++;
                                mv.visitVarInsn(ASTORE, tmp);
                                mv.visitVarInsn(ALOAD, tmp);
                                mv.visitJumpInsn(IFNULL, deoptLabel);
                                mv.visitVarInsn(ALOAD, tmp);
                                mv.visitVarInsn(ASTORE, targetLocals[k]);
                            }
                        }
                    } else {
                        int tmp = next++;
                        mv.visitVarInsn(ASTORE, tmp);
                        mv.visitVarInsn(ALOAD, tmp);
                        mv.visitJumpInsn(IFNULL, deoptLabel);
                        mv.visitVarInsn(ALOAD, boxedHoleArrayLocal);
                        ExprBytecodeEmitter.pushInt(mv, k);
                        mv.visitVarInsn(ALOAD, tmp);
                        mv.visitInsn(AASTORE);
                    }
                }
                return true;
            }
        };
    }

    @Test
    void unboxedSingleClassFusionHasZeroObjectArrayZeroBoxingZeroMethodHandleAndExactParity() {
        ResourceId fnId = new ResourceId("test", "fused_unboxed");
        ScoreSlot accSlot = new ScoreSlot(new ScoreHolder.Named("#acc"), "pts", false);
        IrOp addScore = new IrOp.WriteState(
                new StateLoc.Score(accSlot),
                Expr.add(new Expr.Load(new StateLoc.Score(accSlot), ValueType.INT),
                        new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                false, 1
        );
        IrOp tpSelf = new IrOp.Intrinsic(
                OpRegistry.ENTITY_TELEPORT,
                List.of(
                        new Expr.Const(EntityRef.SELF, ValueType.OBJECT),
                        Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE),
                                new Expr.MacroArg("__hole_1", ValueType.DOUBLE), ValueType.DOUBLE),
                        new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE),
                        new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE),
                        new Expr.MacroArg("__hole_2", ValueType.FLOAT),
                        new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                        new Expr.Const(true, ValueType.BOOL)
                ),
                -1, 2
        );
        IrFunction fn = new IrFunction(
                fnId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT),
                        new MacroParamSchema("__hole_1", MacroParamSchema.MacroParamType.DOUBLE),
                        new MacroParamSchema("__hole_2", MacroParamSchema.MacroParamType.FLOAT)
                ),
                new Region(List.of(addScore, tpSelf)),
                ConstPool.EMPTY,
                "test/fused_unboxed",
                List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(fn).build());
        IrFunction optFn = pack.function(fnId);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec());
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makePrologueSpec(ValueType.INT, ValueType.DOUBLE, ValueType.FLOAT));

        assertTrue(art.unboxedHoles(), "Pure native score + tp macro MUST compile in unboxed register mode");
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestFusedInvoker.class.getClassLoader());

        // Inspect raw JVM bytecode to PROVE zero Object[] allocation, zero boxing, zero MethodHandle, zero macroArgAs*!
        AtomicInteger objectArrayAllocs = new AtomicInteger();
        AtomicInteger boxingCalls = new AtomicInteger();
        AtomicInteger mhCalls = new AtomicInteger();
        AtomicInteger macroArgHelperCalls = new AtomicInteger();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == ANEWARRAY && "java/lang/Object".equals(type)) {
                            objectArrayAllocs.incrementAndGet();
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if ("java/lang/invoke/MethodHandle".equals(owner)) {
                            mhCalls.incrementAndGet();
                        }
                        if ("valueOf".equals(mName) && (
                                "java/lang/Integer".equals(owner)
                                        || "java/lang/Double".equals(owner)
                                        || "java/lang/Float".equals(owner)
                                        || "java/lang/Boolean".equals(owner))) {
                            boxingCalls.incrementAndGet();
                        }
                        if (mName.startsWith("macroArgAs")) {
                            macroArgHelperCalls.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);

        assertEquals(0, objectArrayAllocs.get(), "Unboxed fused HiddenClass MUST NOT allocate Object[]!");
        assertEquals(0, boxingCalls.get(), "Unboxed fused HiddenClass MUST NOT box primitives!");
        assertEquals(0, mhCalls.get(), "Single-class fusion MUST NOT invoke MethodHandle.invokeExact!");
        assertEquals(0, macroArgHelperCalls.get(), "Unboxed Phase-2 MUST read JVM local registers directly!");

        TestFusedInvoker invoker = HiddenClassLoader.defineHiddenInstance(
                art.bytecode(), art.constPool(), TestFusedInvoker.class);

        MockWorld world = new MockWorld();
        world.setScore("#acc", "pts", 10);
        MockEntity self = world.spawnEntity("player", "p1", 1.0, 64.0, 2.0);
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;

        assertTrue(invoker.tryExecute(null, null, new Object[]{25, 3.5, 45.0f}, null, st, world, self, 1.0, 64.0, 2.0, 0f, 0f, 0));
        assertEquals(35, world.getScore("#acc", "pts"));
        assertEquals(4.5, self.x(), 1e-9);
        assertEquals(45.0f, self.yaw(), 1e-6f);

        // Lossless negative / Integer.MIN_VALUE edge cases (sentinel -1L must NOT collide with int -1 or MIN_VALUE!)
        world.setScore("#acc", "pts", 0);
        assertTrue(invoker.tryExecute(null, null, new Object[]{-1, 0.0, 0.0f}, null, st, world, self, 0.0, 64.0, 0.0, 0f, 0f, 0));
        assertEquals(-1, world.getScore("#acc", "pts"));
        world.setScore("#acc", "pts", 0);
        assertTrue(invoker.tryExecute(null, null, new Object[]{Integer.MIN_VALUE, 0.0, 0.0f}, null, st, world, self, 0.0, 64.0, 0.0, 0f, 0f, 0));
        assertEquals(Integer.MIN_VALUE, world.getScore("#acc", "pts"));

        // Invalid input deopts with ZERO side effects!
        world.setScore("#acc", "pts", 100);
        assertFalse(invoker.tryExecute(null, null, new Object[]{"bad_int", 9.0, 10.0f}, null, st, world, self, 0.0, 64.0, 0.0, 0f, 0f, 0));
        assertFalse(invoker.tryExecute(null, null, new Object[]{5, Double.NaN, 10.0f}, null, st, world, self, 0.0, 64.0, 0.0, 0f, 0f, 0));
        assertEquals(100, world.getScore("#acc", "pts"), "Deopt MUST cause zero side effects");
    }

    @Test
    void boxedAndOutlinedMacroFunctionsStillCompileIntoSingleHiddenClassWithoutMethodHandle() {
        // Build an oversized function (forcing CfgMethodOutliner with splitBudgetBytes=400) that also uses MacroHolder
        ResourceId fnId = new ResourceId("test", "fused_outlined_boxed");
        List<IrOp> ops = new ArrayList<>();
        ScoreSlot macroSlot = new ScoreSlot(new ScoreHolder.MacroHolder("__hole_0"), "pts", false);
        ops.add(new IrOp.Intrinsic(
                OpRegistry.SCORE_OP_COMPLEX,
                List.of(
                        new Expr.Const(macroSlot, ValueType.OBJECT),
                        new Expr.Const(ScoreArithKind.SET.ordinal(), ValueType.INT),
                        new Expr.Const(
                                new Expr.Load(new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#seed"), "pts", false)), ValueType.INT),
                                ValueType.OBJECT)
                ),
                -1, 1
        ));
        for (int i = 0; i < 40; i++) {
            ScoreSlot s = new ScoreSlot(new ScoreHolder.Named("#c" + i), "pts", false);
            ops.add(new IrOp.WriteState(
                    new StateLoc.Score(s),
                    Expr.add(new Expr.Load(new StateLoc.Score(s), ValueType.INT),
                            new Expr.MacroArg("__hole_1", ValueType.INT), ValueType.INT),
                    false, i + 2
            ));
        }

        IrFunction fn = new IrFunction(
                fnId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING),
                        new MacroParamSchema("__hole_1", MacroParamSchema.MacroParamType.INT)
                ),
                new Region(ops),
                ConstPool.EMPTY,
                "test/fused_outlined_boxed",
                List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(fn).build());
        IrFunction optFn = pack.function(fnId);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true);

        // Tight budget=400 forces CfgMethodOutliner inside the SAME single HiddenClass!
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec(), 400);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makePrologueSpec(ValueType.STRING, ValueType.INT));

        assertFalse(art.unboxedHoles(), "MacroHolder requires boxed Object[] mode");
        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("region$")),
                "Expected CfgMethodOutliner region methods inside the single HiddenClass, got: " + art.methodBytecodeSizes().keySet());
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestFusedInvoker.class.getClassLoader());

        TestFusedInvoker invoker = HiddenClassLoader.defineHiddenInstance(
                art.bytecode(), art.constPool(), TestFusedInvoker.class);

        MockWorld world = new MockWorld();
        world.setScore("#seed", "pts", 7);
        for (int i = 0; i < 40; i++) {
            world.setScore("#c" + i, "pts", i);
        }
        JitExecState st = new JitExecState();
        st.remainingQuota = 10_000;

        assertTrue(invoker.tryExecute(null, null, new Object[]{"#target", 10}, null, st, world, null, 0, 0, 0, 0, 0, 0));
        assertEquals(7, world.getScore("#target", "pts"));
        assertEquals(10, world.getScore("#c0", "pts"));
        assertEquals(49, world.getScore("#c39", "pts"));
        assertFalse(invoker.tryExecute(null, null, new Object[]{null, 10}, null, st, world, null, 0, 0, 0, 0, 0, 0));
        assertEquals(49, world.getScore("#c39", "pts"), "Deopt must not mutate scores");
    }

    private static FusedMacroPrologueSpec makeOversizedPhase1Spec(int nopCount) {
        return new FusedMacroPrologueSpec() {
            @Override public String interfaceInternalName() { return INVOKER_INTERNAL; }
            @Override public String entryMethodName() { return "tryExecute"; }
            @Override public String entryMethodDesc() { return INVOKER_DESC; }
            @Override public ClassLoader frameClassLoader() { return TestFusedInvoker.class.getClassLoader(); }
            @Override public int holeCount() { return 1; }
            @Override public ValueType holeStorageType(int holeIndex) { return ValueType.INT; }
            @Override public int execStateLocal() { return 5; }
            @Override public int levelLocal() { return 6; }
            @Override public int executorLocal() { return 7; }
            @Override public int xLocal() { return 8; }
            @Override public int yLocal() { return 10; }
            @Override public int zLocal() { return 12; }
            @Override public int yawLocal() { return 14; }
            @Override public int pitchLocal() { return 15; }
            @Override public int flagsLocal() { return 16; }
            @Override public int firstFreeLocal() { return 17; }

            @Override
            public void emitFieldsAndCtor(ClassWriter cw, String genClass) {
                MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                mv.visitInsn(RETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
            }

            @Override
            public boolean emitPhase1Body(
                    MethodVisitor mv, String className, ConstEmitter consts,
                    ValueType[] holeTypes, int[] holeLocals, int boxedArrayLocal,
                    int firstScratchLocal, Label deoptLabel
            ) {
                for (int i = 0; i < nopCount; i++) {
                    mv.visitInsn(NOP);
                }
                if (boxedArrayLocal >= 0) {
                    mv.visitInsn(ICONST_1);
                    mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
                    mv.visitInsn(DUP);
                    mv.visitInsn(ICONST_0);
                    mv.visitInsn(ICONST_1);
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                    mv.visitInsn(AASTORE);
                    mv.visitVarInsn(ASTORE, boxedArrayLocal);
                } else {
                    mv.visitInsn(ICONST_1);
                    mv.visitVarInsn(ISTORE, holeLocals[0]);
                }
                return false;
            }
        };
    }

    @Test
    void oversizedPhase1PrologueDeclinesCleanlyBelowC2HugeMethodLimit() {
        ResourceId fnId = new ResourceId("test", "fused_phase1_oversized");
        ScoreSlot acc = new ScoreSlot(new ScoreHolder.Named("#acc"), "pts", false);
        IrOp addScore = new IrOp.WriteState(
                new StateLoc.Score(acc),
                Expr.add(new Expr.Load(new StateLoc.Score(acc), ValueType.INT),
                        new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                false, 1
        );
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                new Region(List.of(addScore)),
                ConstPool.EMPTY, "test/fused_phase1_oversized", List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(fn).build());
        IrFunction optFn = pack.function(fnId);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec());

        // 1. Just past MAX_FUSED_PHASE1_ENTRY_BYTES (7,800 B < C2 HugeMethodLimit 8,000 B) -> graceful null!
        McfBytecodeCompiler.CompiledFusedArtifact overC2 = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makeOversizedPhase1Spec(McfBytecodeCompiler.MAX_FUSED_PHASE1_ENTRY_BYTES + 200));
        assertNull(overC2, "Phase-1 entry > MAX_FUSED_PHASE1_ENTRY_BYTES must decline cleanly (return null)");

        // 2. Past 64 KB JVM MethodTooLargeException limit -> graceful null instead of crashing!
        McfBytecodeCompiler.CompiledFusedArtifact over64k = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makeOversizedPhase1Spec(66_000));
        assertNull(over64k, "Phase-1 entry > 64 KB must catch MethodTooLargeException and return null");

        // 3. Well within MAX_FUSED_PHASE1_ENTRY_BYTES -> still compiles cleanly!
        McfBytecodeCompiler.CompiledFusedArtifact normal = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makeOversizedPhase1Spec(200));
        assertNotNull(normal);
        assertTrue(normal.methodBytecodeSizes().get("tryExecute") <= McfBytecodeCompiler.MAX_FUSED_PHASE1_ENTRY_BYTES);
    }
}
