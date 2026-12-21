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
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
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
 * Phase 4 Domain 3 (Entity SSA Micro-Ops + Dynamic Selector Micro-Ops + IR Filter Pushdown) codegen tests:
 * <ol>
 *   <li>Reflection verification of all 11 new Phase 4 {@link OpRegistry} ops against {@link MockRuntimeOps}.</li>
 *   <li>ASM compilation + bytecode verification + execution of IR Filter Pushdown
 *       ({@link IrOp.ForEachEntity} + {@link OpRegistry#ENTITY_HAS_TAG_LOCAL} /
 *       {@link OpRegistry#ENTITY_IN_DISTANCE_LOCAL} / {@link OpRegistry#ENTITY_MATCHES_NAME_LOCAL}
 *       -> {@link OpRegistry#ENTITY_TELEPORT_LOCAL} / {@link OpRegistry#ENTITY_ROTATE_LOCAL} /
 *       {@link OpRegistry#ENTITY_TAG_LOCAL}).</li>
 *   <li>ASM compilation + execution of {@link OpRegistry#ENTITY_RESOLVE_DYN} single-entity strictness
 *       (0 matches -> null, 1 match -> entity mutated locally, 2 matches -> null!).</li>
 *   <li>ASM compilation + execution of {@link OpRegistry#SELECTOR_WITH_CLAUSE} ->
 *       {@link OpRegistry#SELECTOR_SELECT_DYN} / {@link OpRegistry#SELECTOR_HAS_ANY_DYN} /
 *       {@link OpRegistry#SELECTOR_COUNT_DYN}, plus verifying {@code SELECTOR_COUNT_DYN -> SELECTOR_HAS_ANY_DYN}
 *       optimization in non-counting boolean branches.</li>
 * </ol>
 */
class Phase4Domain3EntitySelectorMicroOpsTest {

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
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return new MutableCallSite(RuntimeAbiSpec.forMock().plainMethodType()); }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return new MutableCallSite(RuntimeAbiSpec.forMock().plainMethodType()); }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return new MutableCallSite(RuntimeAbiSpec.forMock().macroMethodType()); }
    };

    private static FusedMacroPrologueSpec makePrologue(ValueType... holeTypes) {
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

    private static McfBytecodeCompiler.CompiledFusedArtifact compileFused(
            ResourceId fnId,
            List<MacroParamSchema> params,
            List<IrOp> ops,
            ValueType... holeTypes
    ) {
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO, params, new Region(ops), ConstPool.EMPTY, fnId.path(), List.of());
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("stats", ObjectiveKind.DUMMY).addFunction(fn).build());
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(fnId), pack, new SemanticToCfgLowerer(true, true, true),
                effects, liveness, NOOP_RESOLVER, makePrologue(holeTypes));
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());
        return art;
    }

    @Test
    void mockRuntimeOpsSatisfiesFullRuntimeBridgeContractIncludingPhase4Ops() {
        EnumMap<BridgeDomain, Class<?>> domains = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            domains.put(d, MockRuntimeOps.class);
        }
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(RuntimeAbiSpec.forMock(), domains));
    }

    @Test
    void filterPushdownAndLocalEntityMicroOpsCompileUnboxedAndExecuteAccurately() {
        // ForEachEntity(@e[type=zombie]) ->
        //   If (ENTITY_HAS_TAG_LOCAL(elem, %tag) && ENTITY_IN_DISTANCE_LOCAL(elem, 0, %maxR, false, true)
        //       && ENTITY_MATCHES_NAME_LOCAL(elem, %name, false)) ->
        //     ENTITY_TELEPORT_LOCAL(elem, 10, 70, 20, 45f, 15f, true)
        //     ENTITY_ROTATE_LOCAL(elem, 90f, -10f, false, false)
        //     ENTITY_TAG_LOCAL(elem, "processed", true)
        StateLoc.Local elemLoc = new StateLoc.Local(100, ValueType.ENTITY);
        Expr.Load elemExpr = new Expr.Load(elemLoc, ValueType.ENTITY);
        Expr.MacroArg tagHole = new Expr.MacroArg("__hole_0", ValueType.STRING);
        Expr.MacroArg distHole = new Expr.MacroArg("__hole_1", ValueType.DOUBLE);
        Expr.MacroArg nameHole = new Expr.MacroArg("__hole_2", ValueType.STRING);

        Expr hasTag = new Expr.Query(OpRegistry.ENTITY_HAS_TAG_LOCAL, List.of(elemExpr, tagHole));
        Expr inDist = new Expr.Query(OpRegistry.ENTITY_IN_DISTANCE_LOCAL,
                List.of(elemExpr, Expr.Const.ofDouble(0.0), distHole, Expr.FALSE, Expr.TRUE));
        Expr nameMatch = new Expr.Query(OpRegistry.ENTITY_MATCHES_NAME_LOCAL, List.of(elemExpr, nameHole, Expr.FALSE));
        Expr cond = new Expr.Binary(Expr.BinaryOp.AND,
                new Expr.Binary(Expr.BinaryOp.AND, hasTag, inDist, ValueType.BOOL),
                nameMatch, ValueType.BOOL);

        Region actionBody = new Region(List.of(
                new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_LOCAL,
                        List.of(elemExpr, Expr.Const.ofDouble(10.0), Expr.Const.ofDouble(70.0), Expr.Const.ofDouble(20.0),
                                Expr.Const.ofFloat(45.0f), Expr.Const.ofFloat(15.0f), Expr.TRUE), -1, 1),
                new IrOp.Intrinsic(OpRegistry.ENTITY_ROTATE_LOCAL,
                        List.of(elemExpr, Expr.Const.ofFloat(90.0f), Expr.Const.ofFloat(-10.0f), Expr.FALSE, Expr.FALSE), -1, 2),
                new IrOp.Intrinsic(OpRegistry.ENTITY_TAG_LOCAL,
                        List.of(elemExpr, Expr.Const.ofString("processed"), Expr.TRUE), -1, 3)
        ));

        IrOp loop = new IrOp.ForEachEntity(
                SelectorPlan.parse("@e[type=zombie]"), null, 100,
                Region.of(new IrOp.If(cond, actionBody, Region.EMPTY, false, 1)), 1);

        var art = compileFused(
                new ResourceId("p4", "filter_pushdown_local"),
                List.of(
                        new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING),
                        new MacroParamSchema("__hole_1", MacroParamSchema.MacroParamType.DOUBLE),
                        new MacroParamSchema("__hole_2", MacroParamSchema.MacroParamType.STRING)
                ),
                List.of(loop),
                ValueType.STRING, ValueType.DOUBLE, ValueType.STRING);
        assertTrue(art.unboxedHoles(), "IR Filter Pushdown with local Entity ops MUST compile unboxed!");

        TestInvoker inv = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        MockEntity matchZombie = world.spawnEntity("minecraft:zombie", "King", 3.0, 64.0, 4.0, "boss");
        MockEntity farZombie = world.spawnEntity("minecraft:zombie", "King", 50.0, 64.0, 0.0, "boss");
        MockEntity wrongTagZombie = world.spawnEntity("minecraft:zombie", "King", 1.0, 64.0, 0.0, "minion");
        MockEntity wrongNameZombie = world.spawnEntity("minecraft:zombie", "Guard", 1.0, 64.0, 0.0, "boss");
        MockEntity matchSkeleton = world.spawnEntity("minecraft:skeleton", "King", 1.0, 64.0, 0.0, "boss");

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        assertTrue(inv.tryExecute(null, null, new Object[]{"boss", 10.0, "King"}, null, st, world, null,
                0.0, 64.0, 0.0, 0f, 0f, 0));

        // Only matchZombie (distance 5 <= 10, tag="boss", name="King", type=zombie) was mutated!
        assertEquals(10.0, matchZombie.x(), 1e-9);
        assertEquals(70.0, matchZombie.y(), 1e-9);
        assertEquals(20.0, matchZombie.z(), 1e-9);
        assertEquals(90.0f, matchZombie.yaw(), 1e-5f);
        assertEquals(-10.0f, matchZombie.pitch(), 1e-5f);
        assertTrue(matchZombie.hasTag("processed"));

        // Non-matching entities completely untouched
        assertEquals(50.0, farZombie.x(), 1e-9);
        assertFalse(farZombie.hasTag("processed"));
        assertEquals(1.0, wrongTagZombie.x(), 1e-9);
        assertFalse(wrongTagZombie.hasTag("processed"));
        assertEquals(1.0, wrongNameZombie.x(), 1e-9);
        assertFalse(wrongNameZombie.hasTag("processed"));
        assertEquals(1.0, matchSkeleton.x(), 1e-9);
        assertFalse(matchSkeleton.hasTag("processed"));
    }

    @Test
    void entityResolveDynEnforcesExactSingleEntitySemantics() {
        Expr.MacroArg targetHole = new Expr.MacroArg("__hole_0", ValueType.OBJECT);
        Expr.Query resolved = new Expr.Query(OpRegistry.ENTITY_RESOLVE_DYN, List.of(targetHole));
        IrOp tpLocal = new IrOp.Intrinsic(OpRegistry.ENTITY_TELEPORT_LOCAL,
                List.of(resolved, Expr.Const.ofDouble(99.0), Expr.Const.ofDouble(80.0), Expr.Const.ofDouble(-5.0),
                        Expr.Const.ofFloat(0f), Expr.Const.ofFloat(0f), Expr.FALSE), -1, 1);

        var art = compileFused(
                new ResourceId("p4", "resolve_dyn_single"),
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                List.of(tpLocal),
                ValueType.OBJECT);
        assertTrue(art.unboxedHoles());
        TestInvoker inv = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        MockEntity z1 = world.spawnEntity("minecraft:zombie", "z1", 0, 64, 0, "solo");
        MockEntity z2 = world.spawnEntity("minecraft:zombie", "z2", 2, 64, 0, "dup");
        MockEntity z3 = world.spawnEntity("minecraft:zombie", "z3", 4, 64, 0, "dup");

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;

        // 1 match -> teleports z1, sets lastSuccess=true, lastResult=1
        DynamicSelectorSpec soloSpec = DynamicSelectorSpec.withClause(
                SelectorPlan.parse("@e[type=zombie]"), DynamicSelectorSpec.CLAUSE_TAG, "solo", false);
        assertTrue(inv.tryExecute(null, null, new Object[]{soloSpec}, null, st, world, null, 0, 64, 0, 0f, 0f, 0));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(99.0, z1.x(), 1e-9);

        // 2 matches (no limit=1) -> returns null, sets lastSuccess=false, lastResult=0, leaves z2/z3 untouched!
        DynamicSelectorSpec dupSpec = DynamicSelectorSpec.withClause(
                SelectorPlan.parse("@e[type=zombie]"), DynamicSelectorSpec.CLAUSE_TAG, "dup", false);
        assertTrue(inv.tryExecute(null, null, new Object[]{dupSpec}, null, st, world, null, 0, 64, 0, 0f, 0f, 0));
        assertFalse(st.lastSuccess, "2 matching entities MUST fail single-entity resolution!");
        assertEquals(0, st.lastResult);
        assertEquals(2.0, z2.x(), 1e-9);
        assertEquals(4.0, z3.x(), 1e-9);

        // 0 matches -> returns null, sets lastSuccess=false, lastResult=0
        DynamicSelectorSpec noneSpec = DynamicSelectorSpec.withClause(
                SelectorPlan.parse("@e[type=zombie]"), DynamicSelectorSpec.CLAUSE_TAG, "missing", false);
        assertTrue(inv.tryExecute(null, null, new Object[]{noneSpec}, null, st, world, null, 0, 64, 0, 0f, 0f, 0));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
    }

    @Test
    void selectorWithClauseDynamicQueriesAndCountToHasAnyOptimization() {
        Expr.MacroArg tagHole = new Expr.MacroArg("__hole_0", ValueType.STRING);
        Expr.MacroArg distHole = new Expr.MacroArg("__hole_1", ValueType.DOUBLE);

        Expr base = Expr.Const.ofObj(SelectorPlan.parse("@e[type=zombie]"));
        Expr withTag = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                List.of(base, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_TAG), tagHole, Expr.FALSE));
        Expr range = new Expr.Query(OpRegistry.RANGE_MAKE_DOUBLE,
                List.of(Expr.Const.ofDouble(0.0), Expr.FALSE, distHole, Expr.TRUE));
        Expr withDist = new Expr.Query(OpRegistry.SELECTOR_WITH_CLAUSE,
                List.of(withTag, Expr.Const.ofInt(DynamicSelectorSpec.CLAUSE_DISTANCE_RANGE), range, Expr.FALSE));

        // 1. Non-counting boolean branch over SELECTOR_COUNT_DYN MUST lower in bytecode to SELECTOR_HAS_ANY_DYN!
        Expr countCond = new Expr.Query(OpRegistry.SELECTOR_COUNT_DYN, List.of(withDist));
        IrOp branch = new IrOp.If(countCond,
                Region.of(new IrOp.WriteState(
                        new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#any"), "stats", true)),
                        Expr.ONE_INT, false, 1)),
                Region.EMPTY, false, 1);

        // 2. Counting CaptureResult preserves exact SELECTOR_COUNT_DYN count!
        IrOp exactCount = new IrOp.WriteState(
                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#cnt"), "stats", true)),
                new Expr.Query(OpRegistry.SELECTOR_COUNT_DYN, List.of(withDist)), false, 2);

        var art = compileFused(
                new ResourceId("p4", "dyn_selector_queries"),
                List.of(
                        new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING),
                        new MacroParamSchema("__hole_1", MacroParamSchema.MacroParamType.DOUBLE)
                ),
                List.of(branch, exactCount),
                ValueType.STRING, ValueType.DOUBLE);
        assertTrue(art.unboxedHoles());

        // Inspect bytecode: BOTH hasAnyEntityDyn (from non-counting branch!) AND countEntitiesDyn (from #cnt) MUST be present!
        AtomicInteger hasAnyCalls = new AtomicInteger();
        AtomicInteger countCalls = new AtomicInteger();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new MethodVisitor(ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if ("hasAnyEntityDyn".equals(mName)) hasAnyCalls.incrementAndGet();
                        if ("countEntitiesDyn".equals(mName)) countCalls.incrementAndGet();
                    }
                };
            }
        }, 0);
        assertEquals(1, hasAnyCalls.get(), "Non-counting `countEntitiesDyn > 0` branch MUST optimize to `hasAnyEntityDyn`!");
        assertEquals(1, countCalls.get(), "Counting score assignment MUST call `countEntitiesDyn`!");

        TestInvoker inv = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        world.spawnEntity("minecraft:zombie", "r1", 3.0, 64.0, 0.0, "raid");
        world.spawnEntity("minecraft:zombie", "r2", 5.0, 64.0, 0.0, "raid");
        world.spawnEntity("minecraft:zombie", "r3", 25.0, 64.0, 0.0, "raid");
        world.spawnEntity("minecraft:skeleton", "r4", 2.0, 64.0, 0.0, "raid");

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;

        // radius=10 -> 2 zombies match (at x=3 and x=5; x=25 is too far; skeleton wrong type)
        world.setScore("#any", "stats", 0);
        assertTrue(inv.tryExecute(null, null, new Object[]{"raid", 10.0}, null, st, world, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, world.getScore("#any", "stats"));
        assertEquals(2, world.getScore("#cnt", "stats"));

        // Direct SELECTOR_SELECT_DYN check
        Object spec = MockRuntimeOps.selectorWithClause(
                SelectorPlan.parse("@e[type=zombie]"), DynamicSelectorSpec.CLAUSE_TAG, "raid", false);
        @SuppressWarnings("unchecked")
        List<MockEntity> selected = (List<MockEntity>) MockRuntimeOps.selectEntitiesDyn(
                world, null, 0, 64, 0, spec, true);
        assertEquals(3, selected.size());

        // radius=1 -> 0 zombies match
        world.setScore("#any", "stats", 0);
        assertTrue(inv.tryExecute(null, null, new Object[]{"raid", 1.0}, null, st, world, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(0, world.getScore("#any", "stats"));
        assertEquals(0, world.getScore("#cnt", "stats"));
    }
}
