package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.lang.invoke.MutableCallSite;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Phase 2 Domain 1 (Scoreboard + Function + Scalar/Range/ResourceId + Tag + Dim) micro-op SSA tests:
 * <ol>
 *   <li>Reflection verification of all 17 new {@link OpRegistry} ops against {@link MockRuntimeOps}.</li>
 *   <li>{@code CfgGvnCsePass} deduplication of repeated {@link OpRegistry#SCORE_RESOLVE_OBJECTIVE}
 *       across 3 consecutive {@code score.mutate_dyn}/{@code score.get_dyn} calls down to 1 call,
 *       while preserving static dummy-score Mem2Reg completely unchanged!</li>
 *   <li>{@code CfgGvnCsePass} deduplication of {@link OpRegistry#FN_RESOLVE} across non-barrier code
 *       and strict non-hoisting across {@link OpRegistry#FN_INVOKE_RESOLVED} ({@code OPAQUE_BARRIER}).</li>
 *   <li>Dynamic {@code score.op_dyn} (including div-by-zero), {@code CaptureResult(StateLoc.Local)} +
 *       {@code score.store_dyn}, {@code range.make_int}, {@code range.make_double}, {@code id.compose},
 *       {@code entity.tag_modify_dyn}, {@code query.resolve_level_dyn}, {@code query.level_matches_dim_dyn}.</li>
 * </ol>
 */
class Phase2Domain1MicroOpsTest {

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

    private static final CallSiteResolver NOOP_RESOLVER = new CallSiteResolver() {
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType()); }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType()); }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return new MutableCallSite(MockRuntimeOps.abiSpec().macroMethodType()); }
    };

    /** Counting spy for {@link BridgeDomain#SCORE} delegating to {@link MockRuntimeOps}. */
    public static final class CountingScoreOps {
        static final AtomicInteger RESOLVE_OBJECTIVE_CALLS = new AtomicInteger();

        public static Object resolveObjective(MockWorld level, String objName) {
            RESOLVE_OBJECTIVE_CALLS.incrementAndGet();
            return MockRuntimeOps.resolveObjective(level, objName);
        }

        public static Object resolveScoreHolder(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z, Object h) {
            return MockRuntimeOps.resolveScoreHolder(st, l, e, x, y, z, h);
        }

        public static int scoreGetDyn(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o) {
            return MockRuntimeOps.scoreGetDyn(st, l, e, x, y, z, h, o);
        }

        public static void scoreMutateDyn(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o, int opOrd, int val) {
            MockRuntimeOps.scoreMutateDyn(st, l, e, x, y, z, h, o, opOrd, val);
        }

        public static void scoreOpDyn(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z, Object dh, Object dObj, int opOrd, Object sh, Object sObj) {
            MockRuntimeOps.scoreOpDyn(st, l, e, x, y, z, dh, dObj, opOrd, sh, sObj);
        }

        public static int scoreMatchesDyn(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o, Object r) {
            return MockRuntimeOps.scoreMatchesDyn(st, l, e, x, y, z, h, o, r);
        }

        public static int scoreCompareDyn(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z, Object lh, Object lo, int cmpOrd, Object rh, Object ro) {
            return MockRuntimeOps.scoreCompareDyn(st, l, e, x, y, z, lh, lo, cmpOrd, rh, ro);
        }

        public static Object makeIntRange(int lo, boolean hasLo, int hi, boolean hasHi) {
            return MockRuntimeOps.makeIntRange(lo, hasLo, hi, hasHi);
        }

        public static Object makeDoubleRange(double lo, boolean hasLo, double hi, boolean hasHi) {
            return MockRuntimeOps.makeDoubleRange(lo, hasLo, hi, hasHi);
        }

        public static Object composeResourceId(String ns, String path, boolean isTag) {
            return MockRuntimeOps.composeResourceId(ns, path, isTag);
        }

        public static boolean hasNamedScore(MockWorld l, String h, String o) { return MockRuntimeOps.hasNamedScore(l, h, o); }
        public static int getNamedScore(MockWorld l, String h, String o) { return MockRuntimeOps.getNamedScore(l, h, o); }
        public static long getNamedScorePacked(MockWorld l, String h, String o) { return MockRuntimeOps.getNamedScorePacked(l, h, o); }
        public static void setNamedScore(MockWorld l, String h, String o, int v) { MockRuntimeOps.setNamedScore(l, h, o, v); }
        public static boolean setNamedScoreChecked(MockWorld l, String h, String o, int v) { return MockRuntimeOps.setNamedScoreChecked(l, h, o, v); }
        public static void ensureNamedScorePresent(MockWorld l, String h, String o) { MockRuntimeOps.ensureNamedScorePresent(l, h, o); }
        public static boolean hasNamedScoreSlot(MockWorld l, Object ref) { return MockRuntimeOps.hasNamedScoreSlot(l, ref); }
        public static int getNamedScoreSlot(MockWorld l, Object ref) { return MockRuntimeOps.getNamedScoreSlot(l, ref); }
        public static long getNamedScorePackedSlot(MockWorld l, Object ref) { return MockRuntimeOps.getNamedScorePackedSlot(l, ref); }
        public static void setNamedScoreSlot(MockWorld l, Object ref, int v) { MockRuntimeOps.setNamedScoreSlot(l, ref, v); }
        public static boolean setNamedScoreCheckedSlot(MockWorld l, Object ref, int v) { return MockRuntimeOps.setNamedScoreCheckedSlot(l, ref, v); }
        public static void ensureNamedScorePresentSlot(MockWorld l, Object ref) { MockRuntimeOps.ensureNamedScorePresentSlot(l, ref); }
        public static int resetNamedScoreSlot(MockWorld l, Object ref) { return MockRuntimeOps.resetNamedScoreSlot(l, ref); }
        public static void ensureEntityScorePresent(MockWorld l, MockEntity e, String o) { MockRuntimeOps.ensureEntityScorePresent(l, e, o); }
        public static boolean isObjectiveWritable(MockWorld l, String o) { return MockRuntimeOps.isObjectiveWritable(l, o); }
        public static boolean hasEntityScoreSlot(MockWorld l, MockEntity e, Object o) { return MockRuntimeOps.hasEntityScoreSlot(l, e, o); }
        public static int getEntityScoreSlot(MockWorld l, MockEntity e, Object o) { return MockRuntimeOps.getEntityScoreSlot(l, e, o); }
        public static void setEntityScoreSlot(MockWorld l, MockEntity e, Object o, int v) { MockRuntimeOps.setEntityScoreSlot(l, e, o, v); }
        public static boolean setEntityScoreCheckedSlot(MockWorld l, MockEntity e, Object o, int v) { return MockRuntimeOps.setEntityScoreCheckedSlot(l, e, o, v); }
        public static void addEntityScoreSlot(MockWorld l, MockEntity e, Object o, int d) { MockRuntimeOps.addEntityScoreSlot(l, e, o, d); }
        public static long addEntityScoreCheckedSlot(MockWorld l, MockEntity e, Object o, int d) { return MockRuntimeOps.addEntityScoreCheckedSlot(l, e, o, d); }
        public static void ensureEntityScorePresentSlot(MockWorld l, MockEntity e, Object o) { MockRuntimeOps.ensureEntityScorePresentSlot(l, e, o); }
        public static int resetEntityScoreSlot(MockWorld l, MockEntity e, Object o) { return MockRuntimeOps.resetEntityScoreSlot(l, e, o); }
        public static int enableEntityTriggerSlot(MockWorld l, MockEntity e, Object o) { return MockRuntimeOps.enableEntityTriggerSlot(l, e, o); }
        public static boolean hasSelectedScoreSlot(MockWorld l, MockEntity e, double x, double y, double z, Object sel, Object o) {
            return MockRuntimeOps.hasSelectedScoreSlot(l, e, x, y, z, sel, o);
        }
        public static int getSelectedScoreSlot(MockWorld l, MockEntity e, double x, double y, double z, Object sel, Object o) {
            return MockRuntimeOps.getSelectedScoreSlot(l, e, x, y, z, sel, o);
        }
        public static boolean isObjectiveWritableSlot(MockWorld l, Object o) { return MockRuntimeOps.isObjectiveWritableSlot(l, o); }
        public static int checkScoreMatchesSlot(MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o, Object r) {
            return MockRuntimeOps.checkScoreMatchesSlot(l, e, x, y, z, h, o, r);
        }
        public static int checkScoreCompareSlot(MockWorld l, MockEntity e, double x, double y, double z, Object lh, Object lo, int cmp, Object rh, Object ro) {
            return MockRuntimeOps.checkScoreCompareSlot(l, e, x, y, z, lh, lo, cmp, rh, ro);
        }
    }

    /** Counting spy for {@link BridgeDomain#COMMAND} delegating to {@link MockRuntimeOps}. */
    public static final class CountingCommandOps {
        static final AtomicInteger FN_RESOLVE_CALLS = new AtomicInteger();

        public static Object resolveFunctionTarget(MockWorld level, Object targetObj) {
            FN_RESOLVE_CALLS.incrementAndGet();
            return MockRuntimeOps.resolveFunctionTarget(level, targetObj);
        }

        public static void invokeResolvedFunction(JitExecState st, MockWorld l, Object rt, Object cmp, boolean hasMacroArgs) {
            MockRuntimeOps.invokeResolvedFunction(st, l, rt, cmp, hasMacroArgs);
        }

        public static void invokeResolvedFunctionWithData(
                JitExecState st, MockWorld l, Object rt, int srcKind, Object srcTarget, Object compiledPath
        ) {
            MockRuntimeOps.invokeResolvedFunctionWithData(st, l, rt, srcKind, srcTarget, compiledPath);
        }

        public static boolean evalDynamicFunctionPredicate(JitExecState st, MockWorld l, Object rt) {
            return MockRuntimeOps.evalDynamicFunctionPredicate(st, l, rt);
        }
    }

    private static FusedMacroPrologueSpec makeStringObjectPrologue(ValueType... holeTypes) {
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
            @Override public boolean writeBackLastResultToState() { return true; }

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
                    MethodVisitor mv, String genClass, ConstEmitter constEmitter,
                    ValueType[] targetTypes, int[] targetLocals, int boxedHoleArrayLocal,
                    int nextFreeLocal, Label deoptLabel
            ) {
                for (int k = 0; k < holeTypes.length; k++) {
                    mv.visitVarInsn(ALOAD, 3);
                    ExprBytecodeEmitter.pushInt(mv, k);
                    mv.visitInsn(AALOAD);
                    switch (targetTypes[k]) {
                        case INT -> {
                            mv.visitTypeInsn(CHECKCAST, "java/lang/Integer");
                            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
                            mv.visitVarInsn(ISTORE, targetLocals[k]);
                        }
                        case DOUBLE -> {
                            mv.visitTypeInsn(CHECKCAST, "java/lang/Double");
                            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false);
                            mv.visitVarInsn(DSTORE, targetLocals[k]);
                        }
                        case STRING -> {
                            mv.visitTypeInsn(CHECKCAST, "java/lang/String");
                            mv.visitVarInsn(ASTORE, targetLocals[k]);
                        }
                        default -> mv.visitVarInsn(ASTORE, targetLocals[k]);
                    }
                }
                return true;
            }
        };
    }

    @Test
    void mockRuntimeOpsSatisfiesFullRuntimeBridgeContractIncludingPhase2Ops() {
        EnumMap<BridgeDomain, Class<?>> domains = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            domains.put(d, MockRuntimeOps.class);
        }
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(MockRuntimeOps.abiSpec(), domains));
    }

    @Test
    void scoreResolveObjectiveDeduplicatesAcrossThreeConsecutiveMutationsWhileStaticMem2RegRemainsIntact() {
        CountingScoreOps.RESOLVE_OBJECTIVE_CALLS.set(0);
        RuntimeAbiSpec spyAbi = MockRuntimeOps.abiSpec()
                .withDomainOwnerClasses(Map.of(BridgeDomain.SCORE, CountingScoreOps.class));

        ResourceId fnId = new ResourceId("p2", "score_resolve_cse_and_static_mem2reg");
        Expr.MacroArg objHole = new Expr.MacroArg("__hole_0", ValueType.STRING);
        Expr.Const holderP = new Expr.Const(new ScoreHolder.Named("Alice"), ValueType.OBJECT);

        // 3 separate score.resolve_objective(%obj) queries interleaved with score.mutate_dyn + score.get_dyn
        Expr.Query objQ1 = new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objHole));
        Expr.Query objQ2 = new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objHole));
        Expr.Query objQ3 = new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objHole));

        IrOp setDyn = new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                List.of(holderP, objQ1, new Expr.Const(ScoreArithKind.SET.ordinal(), ValueType.INT), new Expr.Const(10, ValueType.INT)),
                -1, 1);
        IrOp addDyn = new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                List.of(holderP, objQ2, new Expr.Const(ScoreArithKind.ADD.ordinal(), ValueType.INT), new Expr.Const(25, ValueType.INT)),
                -1, 2);
        IrOp getDyn = new IrOp.Intrinsic(OpRegistry.SCORE_GET_DYN,
                List.of(holderP, objQ3),
                0, 3);

        // Also include static dummy-score arithmetic (must stay on Mem2Reg!)
        ScoreSlot staticSlot = new ScoreSlot(new ScoreHolder.Named("#static_acc"), "static_dummy", false);
        IrOp staticSet = new IrOp.WriteState(new StateLoc.Score(staticSlot), new Expr.Const(100, ValueType.INT), false, 4);
        IrOp staticAdd1 = new IrOp.WriteState(new StateLoc.Score(staticSlot),
                Expr.add(new Expr.Load(new StateLoc.Score(staticSlot), ValueType.INT), new Expr.Const(5, ValueType.INT), ValueType.INT),
                false, 5);
        IrOp staticAdd2 = new IrOp.WriteState(new StateLoc.Score(staticSlot),
                Expr.add(new Expr.Load(new StateLoc.Score(staticSlot), ValueType.INT),
                        new Expr.Load(new StateLoc.Local(0, ValueType.INT), ValueType.INT), ValueType.INT),
                false, 6);

        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(setDyn, addDyn, getDyn, staticSet, staticAdd1, staticAdd2)),
                ConstPool.EMPTY, "p2/score_resolve_cse_and_static_mem2reg", List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("static_dummy", ObjectiveKind.DUMMY).addFunction(fn).build());
        IrFunction optFn = pack.function(fnId);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(spyAbi);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                optFn, pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makeStringObjectPrologue(ValueType.STRING));

        assertTrue(art.unboxedHoles(), "Dynamic scoreboard micro-ops MUST stay in unboxed mode");
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());

        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);
        MockWorld world = new MockWorld();
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        world.resetPerfCounters();

        assertTrue(invoker.tryExecute(null, null, new Object[]{"dyn_hp"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(35, world.getScore("Alice", "dyn_hp"));
        assertEquals(140, world.getScore("#static_acc", "static_dummy"));
        assertEquals(1, CountingScoreOps.RESOLVE_OBJECTIVE_CALLS.get(),
                "CfgGvnCsePass MUST deduplicate 3 repeated score.resolve_objective(%obj) calls across score.mutate_dyn/get_dyn down to 1!");
    }

    @Test
    void fnResolveDeduplicatesAcrossNonBarrierCodeAndRespectsInvokeResolvedBarrier() {
        CountingCommandOps.FN_RESOLVE_CALLS.set(0);
        RuntimeAbiSpec spyAbi = MockRuntimeOps.abiSpec()
                .withDomainOwnerClasses(Map.of(BridgeDomain.COMMAND, CountingCommandOps.class));

        ResourceId calleeId = new ResourceId("p2", "callee");
        ScoreSlot outSlot = new ScoreSlot(new ScoreHolder.Named("#out"), "pts", false);
        IrFunction callee = new IrFunction(
                calleeId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        new IrOp.WriteState(new StateLoc.Score(outSlot),
                                Expr.add(new Expr.Load(new StateLoc.Score(outSlot), ValueType.INT),
                                        new Expr.Const(7, ValueType.INT), ValueType.INT),
                                false, 1)
                )),
                ConstPool.EMPTY, "p2/callee", List.of()
        );

        ResourceId fnId = new ResourceId("p2", "fn_resolve_cse");
        Expr.MacroArg fnHole = new Expr.MacroArg("__hole_0", ValueType.STRING);
        // Two resolves BEFORE any barrier -> MUST deduplicate to 1!
        IrOp res1 = new IrOp.Intrinsic(OpRegistry.FN_RESOLVE, List.of(fnHole), 0, 1);
        IrOp res2 = new IrOp.Intrinsic(OpRegistry.FN_RESOLVE, List.of(fnHole), 1, 2);
        // Invoke barrier between res2 and res3 -> res3 MUST NOT merge across OPAQUE_BARRIER!
        IrOp invoke1 = new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED,
                List.of(new Expr.Load(new StateLoc.Local(1, ValueType.OBJECT), ValueType.OBJECT),
                        new Expr.Const(null, ValueType.OBJECT),
                        Expr.FALSE),
                -1, 3);
        IrOp res3 = new IrOp.Intrinsic(OpRegistry.FN_RESOLVE, List.of(fnHole), 2, 4);
        IrOp invoke2 = new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED,
                List.of(new Expr.Load(new StateLoc.Local(2, ValueType.OBJECT), ValueType.OBJECT),
                        new Expr.Const(null, ValueType.OBJECT),
                        Expr.FALSE),
                -1, 5);

        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(res1, res2, invoke1, res3, invoke2)),
                ConstPool.EMPTY, "p2/fn_resolve_cse", List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("pts", ObjectiveKind.DUMMY)
                        .addFunction(callee).addFunction(fn).build());
        TieredJitEngine engine = new TieredJitEngine(pack);

        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(spyAbi);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(fnId), pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makeStringObjectPrologue(ValueType.STRING));

        assertTrue(art.unboxedHoles());
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());

        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);
        MockWorld world = new MockWorld();
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        st.runtimeHost = engine;

        assertTrue(invoker.tryExecute(null, null, new Object[]{"p2:callee"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(14, world.getScore("#out", "pts"));
        assertEquals(2, CountingCommandOps.FN_RESOLVE_CALLS.get(),
                "res1+res2 MUST CSE to 1 call, while res3 after FN_INVOKE_RESOLVED barrier MUST re-resolve (total = 2)!");
    }

    @Test
    void dynamicScoreOpsScalarMicroOpsAndSingleHolderGuardsExecuteCleanly() {
        ResourceId fnId = new ResourceId("p2", "dyn_score_and_scalars");
        Expr.MacroArg objHole = new Expr.MacroArg("__hole_0", ValueType.STRING);
        Expr.MacroArg loHole = new Expr.MacroArg("__hole_1", ValueType.INT);
        Expr.MacroArg tagHole = new Expr.MacroArg("__hole_2", ValueType.STRING);
        Expr.MacroArg dimHole = new Expr.MacroArg("__hole_3", ValueType.STRING);

        Expr.Const selfHolder = new Expr.Const(ScoreHolder.SELF, ValueType.OBJECT);
        Expr.Query objHandle = new Expr.Query(OpRegistry.SCORE_RESOLVE_OBJECTIVE, List.of(objHole));

        IrOp setTmp = new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                List.of(new Expr.Const(new ScoreHolder.Named("#tmp"), ValueType.OBJECT),
                        objHandle,
                        new Expr.Const(ScoreArithKind.SET.ordinal(), ValueType.INT),
                        new Expr.Const(42, ValueType.INT)),
                -1, 1);
        IrOp setSelf = new IrOp.Intrinsic(OpRegistry.SCORE_MUTATE_DYN,
                List.of(selfHolder, objHandle,
                        new Expr.Const(ScoreArithKind.SET.ordinal(), ValueType.INT),
                        new Expr.Const(42, ValueType.INT)),
                -1, 2);

        // range.make_int + score.matches_dyn
        Expr.Query rngExpr = new Expr.Query(OpRegistry.RANGE_MAKE_INT,
                List.of(loHole, new Expr.Const(true, ValueType.BOOL),
                        new Expr.Const(100, ValueType.INT), new Expr.Const(true, ValueType.BOOL)));
        Expr.Query matchesExpr = new Expr.Query(OpRegistry.QUERY_SCORE_MATCHES_DYN,
                List.of(selfHolder, objHandle, rngExpr));
        IrOp tagIfMatch = new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.GT, matchesExpr, new Expr.Const(0, ValueType.INT), ValueType.BOOL),
                new Region(List.of(
                        new IrOp.Intrinsic(OpRegistry.ENTITY_TAG_MODIFY_DYN,
                                List.of(new Expr.Const(EntityRef.SELF, ValueType.OBJECT), tagHole, new Expr.Const(true, ValueType.BOOL)),
                                -1, 3)
                )),
                Region.EMPTY, 3);

        // id.compose + query.resolve_level_dyn + query.level_matches_dim_dyn
        Expr.Query dimId = new Expr.Query(OpRegistry.ID_COMPOSE,
                List.of(new Expr.Const("minecraft", ValueType.STRING), dimHole, new Expr.Const(false, ValueType.BOOL)));
        IrOp resolveDim = new IrOp.Intrinsic(OpRegistry.RESOLVE_LEVEL_DYN, List.of(dimId), 1, 4);
        Expr.Query dimMatches = new Expr.Query(OpRegistry.LEVEL_MATCHES_DIM_DYN,
                List.of(new Expr.Load(new StateLoc.Local(1, ValueType.LEVEL), ValueType.LEVEL), dimId));
        ScoreSlot dimFlag = new ScoreSlot(new ScoreHolder.Named("#dim_ok"), "flags", false);
        IrOp markDim = new IrOp.If(dimMatches,
                new Region(List.of(new IrOp.WriteState(new StateLoc.Score(dimFlag), new Expr.Const(1, ValueType.INT), false, 5))),
                Region.EMPTY, 5);

        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING),
                        new MacroParamSchema("__hole_1", MacroParamSchema.MacroParamType.INT),
                        new MacroParamSchema("__hole_2", MacroParamSchema.MacroParamType.STRING),
                        new MacroParamSchema("__hole_3", MacroParamSchema.MacroParamType.STRING)
                ),
                new Region(List.of(setTmp, setSelf, tagIfMatch, resolveDim, markDim)),
                ConstPool.EMPTY, "p2/dyn_score_and_scalars", List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("flags", ObjectiveKind.DUMMY).addFunction(fn).build());
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec());
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(fnId), pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makeStringObjectPrologue(ValueType.STRING, ValueType.INT, ValueType.STRING, ValueType.STRING));

        assertTrue(art.unboxedHoles());
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());

        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);
        MockWorld world = new MockWorld();
        MockEntity player = world.spawnEntity("minecraft:player", "Hero", 0, 64, 0);
        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;

        assertTrue(invoker.tryExecute(null, null,
                new Object[]{"score_dyn", 10, "matched_tag", "the_nether"},
                null, st, world, player, 0, 64, 0, 0f, 0f, 0));
        assertEquals(42, world.getScore("#tmp", "score_dyn"));
        assertEquals(42, world.getScore("Hero", "score_dyn"));
        assertTrue(player.hasTag("matched_tag"));
        assertEquals(1, world.getScore("#dim_ok", "flags"));

        // Verify scalar constructors & div-by-zero behavior directly
        assertNull(MockRuntimeOps.makeIntRange(10, true, 5, true));
        assertEquals(new ScoreRange(5, 10), MockRuntimeOps.makeIntRange(5, true, 10, true));
        assertNull(MockRuntimeOps.makeDoubleRange(Double.NaN, true, 5.0, true));
        assertEquals(new DoubleRange(0.5, 2.5), MockRuntimeOps.makeDoubleRange(0.5, true, 2.5, true));
        assertNull(MockRuntimeOps.composeResourceId("BadNS", "ok", false));
        assertEquals(ResourceId.of("myns", "a/b"), MockRuntimeOps.composeResourceId("myns", "a/b", false));
        assertEquals("#myns:a/b", MockRuntimeOps.composeResourceId("myns", "a/b", true));

        world.setScore("Hero", "score_dyn", 20);
        world.setScore("#zero", "score_dyn", 0);
        MockRuntimeOps.scoreOpDyn(st, world, player, 0, 64, 0,
                "Hero", "score_dyn", ScoreArithKind.DIV.ordinal(), "#zero", "score_dyn");
        assertFalse(st.lastSuccess, "Division by zero MUST fail closed");
        assertEquals(20, world.getScore("Hero", "score_dyn"), "Division by zero MUST leave score unchanged");

        // C6 regression: multi-target / wildcard holders MUST be rejected by single-holder ops even when only 1 entity exists!
        Object multiHandle = MockRuntimeOps.resolveScoreHolder(st, world, player, 0, 64, 0,
                ScoreHolder.parse("@a"));
        assertEquals(0, MockRuntimeOps.scoreGetDyn(st, world, player, 0, 64, 0, multiHandle, "score_dyn"));
        assertFalse(st.lastSuccess, "@a MUST be rejected by single-holder scoreGetDyn even with 1 player!");
        Object wildcardHandle = MockRuntimeOps.resolveScoreHolder(st, world, player, 0, 64, 0,
                ScoreHolder.parse("*"));
        assertEquals(0, MockRuntimeOps.scoreGetDyn(st, world, player, 0, 64, 0, wildcardHandle, "score_dyn"));
        assertFalse(st.lastSuccess, "Wildcard '*' MUST be rejected by single-holder scoreGetDyn!");
        assertEquals(-1, MockRuntimeOps.scoreMatchesDyn(st, world, player, 0, 64, 0,
                multiHandle, "score_dyn", new ScoreRange(0, 100)),
                "@a MUST be rejected by single-holder scoreMatchesDyn!");
    }

    @Test
    void fnInvokeResolvedInsideForEachEntityIsolatesCalleeReturnAndSupportsWithData() {
        // C1 regression: callee runs `/return 1`; calling it via FN_INVOKE_RESOLVED inside ForEachEntity
        // over 3 zombies MUST execute all 3 iterations AND MUST NOT leak state.hasReturned to caller!
        ResourceId calleeId = new ResourceId("c1", "ret_one");
        ScoreSlot cntSlot = new ScoreSlot(new ScoreHolder.Named("#iters"), "s", false);
        ScoreSlot afterSlot = new ScoreSlot(new ScoreHolder.Named("#after_loop"), "s", false);
        IrFunction callee = new IrFunction(
                calleeId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        new IrOp.WriteState(new StateLoc.Score(cntSlot),
                                Expr.add(new Expr.Load(new StateLoc.Score(cntSlot), ValueType.INT),
                                        new Expr.Const(1, ValueType.INT), ValueType.INT),
                                false, 1),
                        new IrOp.Return(new Expr.Const(1, ValueType.INT), false, false, 2)
                )),
                ConstPool.EMPTY, "c1/ret_one", List.of()
        );

        ResourceId callerId = new ResourceId("c1", "loop_caller");
        Expr.MacroArg fnHole = new Expr.MacroArg("__hole_0", ValueType.STRING);
        IrOp resFn = new IrOp.Intrinsic(OpRegistry.FN_RESOLVE, List.of(fnHole), 0, 1);
        IrOp loopInvoke = new IrOp.ForEachEntity(
                SelectorPlan.parse("@e[type=zombie]"),
                null, 10,
                new Region(List.of(
                        new IrOp.Intrinsic(OpRegistry.FN_INVOKE_RESOLVED,
                                List.of(new Expr.Load(new StateLoc.Local(0, ValueType.OBJECT), ValueType.OBJECT),
                                        new Expr.Const(null, ValueType.OBJECT),
                                        Expr.FALSE),
                                -1, 2)
                )),
                2
        );
        IrOp markAfter = new IrOp.WriteState(new StateLoc.Score(afterSlot), new Expr.Const(77, ValueType.INT), false, 3);

        // Also test B1 FN_INVOKE_RESOLVED_WITH_DATA with storage compound -> macro callee!
        ResourceId dataCalleeId = new ResourceId("c1", "data_callee");
        ScoreSlot gotSlot = new ScoreSlot(new ScoreHolder.Named("#got"), "s", false);
        IrFunction dataCallee = new IrFunction(
                dataCalleeId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("val", MacroParamSchema.MacroParamType.INT)),
                new Region(List.of(
                        new IrOp.WriteState(new StateLoc.Score(gotSlot),
                                new Expr.MacroArg("val", ValueType.INT), false, 1)
                )),
                ConstPool.EMPTY, "c1/data_callee", List.of()
        );

        IrFunction caller = new IrFunction(
                callerId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(resFn, loopInvoke, markAfter)),
                ConstPool.EMPTY, "c1/loop_caller", List.of()
        );

        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("s", ObjectiveKind.DUMMY)
                        .addFunction(callee).addFunction(dataCallee).addFunction(caller).build());
        TieredJitEngine engine = new TieredJitEngine(pack);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec());
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(callerId), pack, new SemanticToCfgLowerer(true, true, true),
                effects, liveness, NOOP_RESOLVER, makeStringObjectPrologue(ValueType.STRING));
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        world.spawnEntity("minecraft:zombie", "z1", 0, 64, 0);
        world.spawnEntity("minecraft:zombie", "z2", 1, 64, 0);
        world.spawnEntity("minecraft:zombie", "z3", 2, 64, 0);

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        st.runtimeHost = engine;

        assertTrue(invoker.tryExecute(null, null, new Object[]{"c1:ret_one"}, null, st, world, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(3, world.getScore("#iters", "s"),
                "Callee `/return 1` MUST NOT abort caller's ForEachEntity loop early!");
        assertEquals(77, world.getScore("#after_loop", "s"),
                "Statements after ForEachEntity MUST still execute when callee ran `/return 1`!");
        assertFalse(st.hasReturned, "Callee return flag MUST NOT leak onto caller's JitExecState!");

        // Exercise FN_INVOKE_RESOLVED_WITH_DATA directly with storage compound!
        ResourceId storageId = ResourceId.of("c1", "args");
        NbtValue.NbtCompound payload = new NbtValue.NbtCompound();
        payload.put("val", new NbtValue.NbtInt(314));
        world.getOrCreateStorage(storageId).put("p", payload);
        Object resolvedDataFn = MockRuntimeOps.resolveFunctionTarget(world, dataCalleeId);
        MockRuntimeOps.invokeResolvedFunctionWithData(
                st, world, resolvedDataFn, 0, storageId, CompiledPath.parse("p"));
        assertEquals(314, world.getScore("#got", "s"),
                "FN_INVOKE_RESOLVED_WITH_DATA MUST pass storage compound args to dynamic macro callee!");
    }
}
