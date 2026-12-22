package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.BridgeDomain;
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
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Phase 1 (Micro-Op SSA + Unboxed Foundation) unit tests for `:mcf-ir` + `:mcf-jit-codegen`:
 * <ol>
 *   <li>General SSA {@link OpDesc.ArgKind#OBJECT} bytecode emission, dynamic execution, and
 *       Layer-2 {@code CfgGvnCsePass} deduplication of repeated {@link Expr.Query} and
 *       {@link IrOp.Intrinsic} micro-ops carrying {@code ValueType.OBJECT} SSA locals.</li>
 *   <li>Elimination of whole-function {@code requiresBoxedMacroArgsArray} cliff: mixed native +
 *       {@code TEMPLATE_ACTION_CMD} / {@code NbtTemplate} fused macros stay in unboxed register
 *       mode with zero upfront {@code Object[]} allocation and lazy single-allocation
 *       {@code $boxMacroArgs} materialization only on branches that actually need it.</li>
 *   <li>Per-line {@link FusedMacroPrologueSpec#writeBackLastResultToState()} writeback of
 *       {@code state.lastSuccess}/{@code state.lastResult} in both unboxed and outlined modes.</li>
 * </ol>
 */
class Phase1MicroOpFoundationTest {

    @FunctionalInterface
    public interface TestInvoker {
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

    private static final String INVOKER_INTERNAL = Type.getInternalName(TestInvoker.class);
    private static final String INVOKER_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI)Z";
    private static final String HELPER_INTERNAL = Type.getInternalName(Phase1MicroOpFoundationTest.class);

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

    /** Custom test bridge owner for unregistered {@link OpDesc.ArgKind#OBJECT} micro-ops. */
    public static final class TestMicroOps {
        static final AtomicInteger EXTRACT_CALLS = new AtomicInteger();
        static final AtomicInteger COMBINE_CALLS = new AtomicInteger();

        public static Object extractPayload(Object rawObj) {
            EXTRACT_CALLS.incrementAndGet();
            return "PAYLOAD:" + rawObj;
        }

        public static int combineObjects(Object a, Object b) {
            COMBINE_CALLS.incrementAndGet();
            int la = a == null ? 0 : a.toString().length();
            int lb = b == null ? 0 : b.toString().length();
            return la * 100 + lb;
        }
    }

    /** Custom {@link BridgeDomain#COMMAND} spy capturing lazy {@code Object[] macroArgs} identity. */
    public static final class LazySpyCommandOps {
        static final List<Object[]> CAPTURED_ARGS = new ArrayList<>();
        static final List<Object> CAPTURED_TEMPLATES = new ArrayList<>();

        public static void invokeTemplateAction(
                JitExecState state,
                MockWorld level,
                Object templateObj,
                boolean invalidatesBlockCache,
                Object[] macroArgs,
                Object fnParamNamesObj
        ) {
            CAPTURED_TEMPLATES.add(templateObj);
            CAPTURED_ARGS.add(macroArgs);
            state.lastSuccess = true;
            state.lastResult = CAPTURED_ARGS.size();
            if (invalidatesBlockCache) {
                state.invalidateBlockCache();
            }
        }
    }

    private static final CallSiteResolver NOOP_RESOLVER = new CallSiteResolver() {
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return new MutableCallSite(RuntimeAbiSpec.forMock().plainMethodType()); }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return new MutableCallSite(RuntimeAbiSpec.forMock().plainMethodType()); }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return new MutableCallSite(RuntimeAbiSpec.forMock().macroMethodType()); }
    };

    private static FusedMacroPrologueSpec makePrologueSpec(boolean writeBackLastResult, ValueType... holeTypes) {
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
            @Override public ClassLoader frameClassLoader() { return TestInvoker.class.getClassLoader(); }
            @Override public boolean writeBackLastResultToState() { return writeBackLastResult; }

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

    // =========================================================================
    // 1. General SSA OpDesc.ArgKind.OBJECT + GVN/CSE Deduplication
    // =========================================================================

    @Test
    void argKindObjectOpDescEmitsValidBytecodeExecutesDynamicallyAndDeduplicatesInGvnCse() {
        TestMicroOps.EXTRACT_CALLS.set(0);
        TestMicroOps.COMBINE_CALLS.set(0);

        // Two unregistered pure QUERY micro-ops accepting dynamic SSA ArgKind.OBJECT expressions
        OpDesc extractPayloadOp = OpDesc.builder("test.extract_payload", "extractPayload")
                .category(OpDesc.OpCategory.QUERY)
                .returnType(ValueType.OBJECT)
                .argKinds(OpDesc.ArgKind.OBJECT)
                .countsQuota(false).producesResult(false).queryCost(10)
                .effect(EffectSummary.PURE)
                .build();
        OpDesc combineObjectsOp = OpDesc.builder("test.combine_objects", "combineObjects")
                .category(OpDesc.OpCategory.QUERY)
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.OBJECT, OpDesc.ArgKind.OBJECT)
                .countsQuota(false).producesResult(false).queryCost(10)
                .effect(EffectSummary.PURE)
                .build();

        EnumMap<BridgeDomain, String> mockDomains = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            mockDomains.put(d, Type.getInternalName(MockRuntimeOps.class));
        }
        RuntimeAbiSpec customAbi = new RuntimeAbiSpec(
                Type.getInternalName(TestMicroOps.class),
                Type.getInternalName(JitExecState.class),
                Type.getInternalName(MockWorld.class),
                Type.getInternalName(MockEntity.class),
                Type.getInternalName(NbtValue.class),
                MockWorld.class,
                MockEntity.class,
                mockDomains
        );

        ResourceId fnId = new ResourceId("p1", "arg_kind_object_gvn");
        Expr.MacroArg dynHole = new Expr.MacroArg("__hole_0", ValueType.OBJECT);
        // Duplicate IntrinsicInst writing ValueType.OBJECT locals 0 and 1 from the same ArgKind.OBJECT input
        IrOp ext0 = new IrOp.Intrinsic(extractPayloadOp, List.of(dynHole), 0, 1);
        IrOp ext1 = new IrOp.Intrinsic(extractPayloadOp, List.of(dynHole), 1, 2);
        // Duplicate Expr.Query reading dynamic OBJECT locals via ArgKind.OBJECT
        Expr.Load load0 = new Expr.Load(new StateLoc.Local(0, ValueType.OBJECT), ValueType.OBJECT);
        Expr.Load load1 = new Expr.Load(new StateLoc.Local(1, ValueType.OBJECT), ValueType.OBJECT);
        Expr.Query q1 = new Expr.Query(combineObjectsOp, List.of(load0, load1));
        Expr.Query q2 = new Expr.Query(combineObjectsOp, List.of(load0, load1));

        ScoreSlot r1 = new ScoreSlot(new ScoreHolder.Named("#r1"), "pts", false);
        ScoreSlot r2 = new ScoreSlot(new ScoreHolder.Named("#r2"), "pts", false);
        IrOp w1 = new IrOp.WriteState(new StateLoc.Score(r1), q1, false, 3);
        IrOp w2 = new IrOp.WriteState(new StateLoc.Score(r2), q2, false, 4);

        IrFunction fn = new IrFunction(
                fnId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(ext0, ext1, w1, w2)),
                ConstPool.EMPTY,
                "p1/arg_kind_object_gvn",
                List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(fn).build());
        IrFunction optFn = pack.function(fnId);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(customAbi);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makePrologueSpec(false, ValueType.OBJECT));

        assertTrue(art.unboxedHoles(), "ArgKind.OBJECT micro-ops MUST compile in unboxed register mode");
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());

        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(
                art.bytecode(), art.constPool(), TestInvoker.class);
        MockWorld world = new MockWorld();
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;

        // "PAYLOAD:hello" has length 13 -> 13 * 100 + 13 = 1313
        assertTrue(invoker.tryExecute(null, null, new Object[]{"hello"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(1313, world.getScore("#r1", "pts"));
        assertEquals(1313, world.getScore("#r2", "pts"));
        assertEquals(1, TestMicroOps.EXTRACT_CALLS.get(),
                "CfgGvnCsePass MUST deduplicate repeated ArgKind.OBJECT IntrinsicInst queries!");
        assertEquals(1, TestMicroOps.COMBINE_CALLS.get(),
                "CfgGvnCsePass MUST deduplicate repeated ArgKind.OBJECT Expr.Query calls!");

        // Dynamic value changes on second call ("PAYLOAD:abc" len=11 -> 1111)
        assertTrue(invoker.tryExecute(null, null, new Object[]{"abc"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(1111, world.getScore("#r1", "pts"));
        assertEquals(1111, world.getScore("#r2", "pts"));
        assertEquals(2, TestMicroOps.EXTRACT_CALLS.get());
        assertEquals(2, TestMicroOps.COMBINE_CALLS.get());
    }

    // =========================================================================
    // 2. Eliminate Whole-Function requiresBoxedMacroArgsArray Cliff (Lazy $boxMacroArgs)
    // =========================================================================

    @Test
    void mixedUnboxedFusedMacroWithConditionalTemplateActionAndNbtTemplateStaysUnboxedAndBoxesLazilyOnce() {
        LazySpyCommandOps.CAPTURED_ARGS.clear();
        LazySpyCommandOps.CAPTURED_TEMPLATES.clear();

        RuntimeAbiSpec spyAbi = RuntimeAbiSpec.forMock()
                .withDomainOwnerClasses(Map.of(BridgeDomain.COMMAND, LazySpyCommandOps.class));

        ResourceId fnId = new ResourceId("p1", "mixed_unboxed_lazy_template");
        ScoreSlot sumSlot = new ScoreSlot(new ScoreHolder.Named("#sum"), "pts", false);

        // Native line 1: unboxed INT arithmetic
        IrOp addScore = new IrOp.WriteState(
                new StateLoc.Score(sumSlot),
                Expr.add(new Expr.Load(new StateLoc.Score(sumSlot), ValueType.INT),
                        new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                false, 1
        );
        // Native line 2: unboxed DOUBLE coordinate teleport
        IrOp tpSelf = new IrOp.Intrinsic(
                OpRegistry.ENTITY_TELEPORT,
                List.of(
                        new Expr.Const(EntityRef.SELF, ValueType.OBJECT),
                        Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE),
                                new Expr.MacroArg("__hole_1", ValueType.DOUBLE), ValueType.DOUBLE),
                        new Expr.Load(StateLoc.CTX_Y, ValueType.DOUBLE),
                        new Expr.Load(StateLoc.CTX_Z, ValueType.DOUBLE),
                        new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                        new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                        new Expr.Const(true, ValueType.BOOL)
                ),
                -1, 2
        );
        // Conditional fallback branch calling TEMPLATE_ACTION_CMD TWICE (only when __hole_0 > 0)
        IrOp tplCall1 = new IrOp.Intrinsic(
                OpRegistry.TEMPLATE_ACTION_CMD,
                List.of(
                        new Expr.Const("BLUEPRINT_1", ValueType.OBJECT),
                        new Expr.Const(false, ValueType.BOOL),
                        new Expr.Const(EffectSummary.OPAQUE_BARRIER, ValueType.OBJECT)
                ),
                -1, 3
        );
        IrOp tplCall2 = new IrOp.Intrinsic(
                OpRegistry.TEMPLATE_ACTION_CMD,
                List.of(
                        new Expr.Const("BLUEPRINT_2", ValueType.OBJECT),
                        new Expr.Const(false, ValueType.BOOL),
                        new Expr.Const(EffectSummary.OPAQUE_BARRIER, ValueType.OBJECT)
                ),
                -1, 4
        );
        IrOp condFallback = new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.GT, new Expr.MacroArg("__hole_0", ValueType.INT),
                        new Expr.Const(0, ValueType.INT), ValueType.BOOL),
                new Region(List.of(tplCall1, tplCall2)),
                Region.EMPTY,
                3
        );

        IrFunction fn = new IrFunction(
                fnId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT),
                        new MacroParamSchema("__hole_1", MacroParamSchema.MacroParamType.DOUBLE),
                        new MacroParamSchema("__hole_2", MacroParamSchema.MacroParamType.STRING)
                ),
                new Region(List.of(addScore, tpSelf, condFallback)),
                ConstPool.EMPTY,
                "p1/mixed_unboxed_lazy_template",
                List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(fn).build());
        IrFunction optFn = pack.function(fnId);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(spyAbi);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makePrologueSpec(false, ValueType.INT, ValueType.DOUBLE, ValueType.STRING));

        assertTrue(art.unboxedHoles(),
                "Phase 1: mixed native + TEMPLATE_ACTION_CMD fused macro MUST stay in unboxed register mode!");
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());

        // Inspect bytecode: tryExecute MUST have ZERO Object[] allocs & ZERO primitive boxing;
        // $boxMacroArgs helper MUST exist and be the ONLY method allocating Object[]!
        AtomicInteger tryExecObjArrays = new AtomicInteger();
        AtomicInteger tryExecBoxing = new AtomicInteger();
        AtomicInteger runFusedObjArrays = new AtomicInteger();
        AtomicBoolean sawBoxHelper = new AtomicBoolean();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ("$boxMacroArgs".equals(name)) {
                    sawBoxHelper.set(true);
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == ANEWARRAY && "java/lang/Object".equals(type)) {
                            if ("tryExecute".equals(name)) tryExecObjArrays.incrementAndGet();
                            if ("runFused".equals(name)) runFusedObjArrays.incrementAndGet();
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if ("tryExecute".equals(name) && "valueOf".equals(mName) && (
                                "java/lang/Integer".equals(owner) || "java/lang/Double".equals(owner))) {
                            tryExecBoxing.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);
        assertTrue(sawBoxHelper.get(), "Expected private static $boxMacroArgs helper for lazy materialization");
        assertEquals(0, tryExecObjArrays.get(), "Phase-1 tryExecute MUST NOT allocate Object[] upfront!");
        assertEquals(0, tryExecBoxing.get(), "Phase-1 tryExecute MUST NOT box primitives upfront!");
        assertEquals(0, runFusedObjArrays.get(), "runFused MUST delegate boxing lazily to $boxMacroArgs!");

        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(
                art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        world.setScore("#sum", "pts", 100);
        MockEntity self = world.spawnEntity("player", "p1", 1.0, 64.0, 2.0);
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;

        // Path A: fallback branch NOT taken (__hole_0 = -5 <= 0) -> zero template dispatch, zero lazy boxing!
        assertTrue(invoker.tryExecute(null, null, new Object[]{-5, 2.5, "unused"}, null, st, world, self, 1.0, 64.0, 2.0, 0f, 0f, 0));
        assertEquals(95, world.getScore("#sum", "pts"));
        assertEquals(3.5, self.x(), 1e-9);
        assertEquals(0, LazySpyCommandOps.CAPTURED_ARGS.size(), "Untaken branch MUST NOT invoke TEMPLATE_ACTION_CMD");

        // Path B: fallback branch TAKEN (__hole_0 = 10 > 0) -> lazy Object[] materialized ONCE and reused across both calls!
        assertTrue(invoker.tryExecute(null, null, new Object[]{10, 1.5, "hello"}, null, st, world, self, 3.5, 64.0, 2.0, 0f, 0f, 0));
        assertEquals(105, world.getScore("#sum", "pts"));
        assertEquals(5.0, self.x(), 1e-9);
        assertEquals(2, LazySpyCommandOps.CAPTURED_ARGS.size());
        assertEquals(List.of("BLUEPRINT_1", "BLUEPRINT_2"), LazySpyCommandOps.CAPTURED_TEMPLATES);
        assertArrayEquals(new Object[]{10, 1.5, "hello"}, LazySpyCommandOps.CAPTURED_ARGS.get(0));
        assertSame(LazySpyCommandOps.CAPTURED_ARGS.get(0), LazySpyCommandOps.CAPTURED_ARGS.get(1),
                "Lazy macroArgsSlot MUST cache and reuse the exact same Object[] across subsequent boxed ops!");

        // Also verify mixed native Score + STORAGE_ACCESS(MacroTemplateCompound) + Expr.NbtTemplate stays unboxed!
        ResourceId nbtFnId = new ResourceId("p1", "mixed_unboxed_nbt_template");
        NbtValueExpr.MacroTemplateCompound tplExpr = new NbtValueExpr.MacroTemplateCompound(Map.of(
                "staticKey", new NbtValueExpr.Literal(new NbtValue.NbtInt(7)),
                "hot", new NbtValueExpr.MacroParam("__hole_0")
        ));
        IrOp mergeStorage = new IrOp.Intrinsic(
                OpRegistry.STORAGE_ACCESS,
                List.of(
                        new Expr.Const(new ResourceId("ns", "db"), ValueType.OBJECT),
                        new Expr.Const(CompiledPath.ROOT, ValueType.OBJECT),
                        new Expr.Const(StorageOpKind.MERGE.ordinal(), ValueType.INT),
                        new Expr.Const(tplExpr, ValueType.OBJECT),
                        new Expr.Const(1.0, ValueType.DOUBLE)
                ),
                -1, 1
        );
        IrOp evalNbtLocal = new IrOp.WriteState(
                new StateLoc.Local(0, ValueType.OBJECT),
                new Expr.NbtTemplate(tplExpr),
                false, 2
        );
        IrOp bumpScore = new IrOp.WriteState(
                new StateLoc.Score(sumSlot),
                Expr.add(new Expr.Load(new StateLoc.Score(sumSlot), ValueType.INT),
                        new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                false, 3
        );
        IrFunction nbtFn = new IrFunction(
                nbtFnId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                new Region(List.of(mergeStorage, evalNbtLocal, bumpScore)),
                ConstPool.EMPTY,
                "p1/mixed_unboxed_nbt_template",
                List.of()
        );
        IrPack nbtPack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(nbtFn).build());
        IrFunction optNbtFn = nbtPack.function(nbtFnId);
        EffectAnalyzer nbtEffects = new EffectAnalyzer(nbtPack);
        ContextLivenessAnalysis nbtLiveness = new ContextLivenessAnalysis(nbtPack, nbtEffects);
        McfBytecodeCompiler.CompiledFusedArtifact nbtArt = new McfBytecodeCompiler(RuntimeAbiSpec.forMock())
                .compileFusedMacro(optNbtFn, nbtPack, new SemanticToCfgLowerer(true), nbtEffects, nbtLiveness,
                        NOOP_RESOLVER, makePrologueSpec(false, ValueType.INT));
        assertTrue(nbtArt.unboxedHoles(), "Mixed native + Expr.NbtTemplate MUST compile in unboxed register mode!");
        HiddenClassLoader.verifyBytecode(nbtArt.bytecode(), TestInvoker.class.getClassLoader());

        TestInvoker nbtInvoker = HiddenClassLoader.defineHiddenInstance(
                nbtArt.bytecode(), nbtArt.constPool(), TestInvoker.class);
        world.setScore("#sum", "pts", 10);
        assertTrue(nbtInvoker.tryExecute(null, null, new Object[]{42}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(52, world.getScore("#sum", "pts"));
        NbtValue.NbtCompound stored = world.getOrCreateStorage(new ResourceId("ns", "db"));
        assertEquals(new NbtValue.NbtInt(7), stored.get("staticKey"));
        assertEquals(new NbtValue.NbtInt(42), stored.get("hot"));
    }

    // =========================================================================
    // 3. Per-Line lastSuccess / lastResult Writeback to JitExecState
    // =========================================================================

    @Test
    void writeBackLastResultToStatePropagatesCommandSuccessAndResultInUnboxedAndOutlinedModes() {
        ScoreSlot valSlot = new ScoreSlot(new ScoreHolder.Named("#val"), "pts", false);

        // 3a. Single-line scoreboard add (`writeBackLastResultToState = true`) writes result back to JitExecState!
        ResourceId addId = new ResourceId("p1", "per_line_add");
        IrOp addOp = new IrOp.WriteState(
                new StateLoc.Score(valSlot),
                Expr.add(new Expr.Load(new StateLoc.Score(valSlot), ValueType.INT),
                        new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                false, 1
        );
        IrFunction addFn = new IrFunction(
                addId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                new Region(List.of(addOp)), ConstPool.EMPTY, "p1/per_line_add", List.of()
        );
        IrPack addPack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(addFn).build());
        IrFunction optAdd = addPack.function(addId);
        EffectAnalyzer addEff = new EffectAnalyzer(addPack);
        ContextLivenessAnalysis addLive = new ContextLivenessAnalysis(addPack, addEff);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());

        McfBytecodeCompiler.CompiledFusedArtifact wbArt = compiler.compileFusedMacro(
                optAdd, addPack, new SemanticToCfgLowerer(true), addEff, addLive, NOOP_RESOLVER,
                makePrologueSpec(true, ValueType.INT));
        assertTrue(wbArt.unboxedHoles());
        HiddenClassLoader.verifyBytecode(wbArt.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker wbInvoker = HiddenClassLoader.defineHiddenInstance(wbArt.bytecode(), wbArt.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        world.setScore("#val", "pts", 10);
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        st.lastSuccess = false;
        st.lastResult = -999;

        assertTrue(wbInvoker.tryExecute(null, null, new Object[]{15}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(25, world.getScore("#val", "pts"));
        assertTrue(st.lastSuccess, "Per-line fused macro MUST write lastSuccess=true back to JitExecState");
        assertEquals(25, st.lastResult, "Per-line fused macro MUST write exact command result (25) back to JitExecState");

        // 3b. Contrast: writeBackLastResultToState = false (whole-function default) leaves JitExecState untouched!
        McfBytecodeCompiler.CompiledFusedArtifact noWbArt = compiler.compileFusedMacro(
                optAdd, addPack, new SemanticToCfgLowerer(true), addEff, addLive, NOOP_RESOLVER,
                makePrologueSpec(false, ValueType.INT));
        TestInvoker noWbInvoker = HiddenClassLoader.defineHiddenInstance(noWbArt.bytecode(), noWbArt.constPool(), TestInvoker.class);
        st.lastSuccess = false;
        st.lastResult = 12345;
        assertTrue(noWbInvoker.tryExecute(null, null, new Object[]{5}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(30, world.getScore("#val", "pts"));
        assertFalse(st.lastSuccess, "writeBackLastResultToState=false MUST NOT overwrite state.lastSuccess");
        assertEquals(12345, st.lastResult, "writeBackLastResultToState=false MUST NOT overwrite state.lastResult");

        // 3c. Terminal `execute if score #val pts >= $(threshold)` writes (true, 1) on match and (false, 0) on mismatch!
        ResourceId condId = new ResourceId("p1", "per_line_cond");
        IrOp terminalIf = new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.GE,
                        new Expr.Load(new StateLoc.Score(valSlot), ValueType.INT),
                        new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.BOOL),
                Region.EMPTY, Region.EMPTY, 1
        );
        IrFunction condFn = new IrFunction(
                condId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                new Region(List.of(terminalIf)), ConstPool.EMPTY, "p1/per_line_cond", List.of()
        );
        IrPack condPack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(condFn).build());
        IrFunction optCond = condPack.function(condId);
        EffectAnalyzer condEff = new EffectAnalyzer(condPack);
        ContextLivenessAnalysis condLive = new ContextLivenessAnalysis(condPack, condEff);
        McfBytecodeCompiler.CompiledFusedArtifact condArt = compiler.compileFusedMacro(
                optCond, condPack, new SemanticToCfgLowerer(true), condEff, condLive, NOOP_RESOLVER,
                makePrologueSpec(true, ValueType.INT));
        HiddenClassLoader.verifyBytecode(condArt.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker condInvoker = HiddenClassLoader.defineHiddenInstance(condArt.bytecode(), condArt.constPool(), TestInvoker.class);

        st.lastSuccess = false;
        st.lastResult = -1;
        assertTrue(condInvoker.tryExecute(null, null, new Object[]{20}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertTrue(st.lastSuccess, "30 >= 20 MUST write lastSuccess=true");
        assertEquals(1, st.lastResult, "30 >= 20 MUST write lastResult=1");

        st.lastSuccess = true;
        st.lastResult = 777;
        assertTrue(condInvoker.tryExecute(null, null, new Object[]{100}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertFalse(st.lastSuccess, "30 >= 100 MUST write lastSuccess=false");
        assertEquals(0, st.lastResult, "30 >= 100 MUST write lastResult=0");

        // 3d. Outlined single-class mode (`splitBudgetBytes = 400`, `writeBackLastResultToState = true`)
        ResourceId outId = new ResourceId("p1", "per_line_outlined_wb");
        List<IrOp> manyOps = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            ScoreSlot s = new ScoreSlot(new ScoreHolder.Named("#o" + i), "pts", false);
            manyOps.add(new IrOp.WriteState(
                    new StateLoc.Score(s),
                    Expr.add(new Expr.Load(new StateLoc.Score(s), ValueType.INT),
                            new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                    false, i + 1
            ));
        }
        IrFunction outFn = new IrFunction(
                outId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                new Region(manyOps), ConstPool.EMPTY, "p1/per_line_outlined_wb", List.of()
        );
        IrPack outPack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY).addFunction(outFn).build());
        IrFunction optOut = outPack.function(outId);
        EffectAnalyzer outEff = new EffectAnalyzer(outPack);
        ContextLivenessAnalysis outLive = new ContextLivenessAnalysis(outPack, outEff);
        McfBytecodeCompiler tightCompiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock(), 400);
        McfBytecodeCompiler.CompiledFusedArtifact outArt = tightCompiler.compileFusedMacro(
                optOut, outPack, new SemanticToCfgLowerer(true), outEff, outLive, NOOP_RESOLVER,
                makePrologueSpec(true, ValueType.INT));
        assertTrue(outArt.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("region$")),
                "Expected CfgMethodOutliner region methods");
        HiddenClassLoader.verifyBytecode(outArt.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker outInvoker = HiddenClassLoader.defineHiddenInstance(outArt.bytecode(), outArt.constPool(), TestInvoker.class);

        world.setScore("#o34", "pts", 100);
        st.lastSuccess = false;
        st.lastResult = -5;
        assertTrue(outInvoker.tryExecute(null, null, new Object[]{7}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertTrue(st.lastSuccess, "Outlined fused macro with writeBackLastResultToState=true MUST set lastSuccess=true");
        assertEquals(107, st.lastResult, "Outlined fused macro MUST write final op result (107) to JitExecState");
    }
}
