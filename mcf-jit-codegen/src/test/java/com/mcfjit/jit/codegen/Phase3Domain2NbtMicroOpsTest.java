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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Phase 3 Domain 2 (NBT Navigation/Construction Micro-Ops + {@link NbtPathChain} + SNBT Completion) tests:
 * <ol>
 *   <li>Reflection verification of all 15 new Phase 3 {@link OpRegistry} ops against {@link MockRuntimeOps}.</li>
 *   <li>{@code CfgGvnCsePass} deduplication of {@code nbt.storage_root("ns:db")} + {@code nbt.get_key("players")}
 *       + {@code nbt.get_key(%uuid)} across 3 consecutive reads ({@code .hp}/{@code .mp}/{@code .atk}) down to
 *       <b>1</b> root lookup and <b>1</b> shared prefix traversal!</li>
 *   <li>Strict soundness: {@code CfgGvnCsePass} refuses to reuse navigated tags across an intervening
 *       {@link OpRegistry#NBT_STORAGE_PUT_KEY} / {@link OpRegistry#NBT_APPLY_PATH_MODIFY} write.</li>
 *   <li>Negative indexing ({@code nbt.get_index}), {@code nbt.tag_to_scaled_int} scale/non-numeric parity,
 *       {@code nbt.path_push} + {@code nbt.build_path_dyn}, dynamic compound keys, and typed arrays.</li>
 * </ol>
 */
class Phase3Domain2NbtMicroOpsTest {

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

    /** Counting spy for {@link BridgeDomain#NBT} delegating to {@link MockRuntimeOps}. */
    public static final class CountingNbtOps {
        static final AtomicInteger STORAGE_ROOT_CALLS = new AtomicInteger();
        static final AtomicInteger GET_KEY_CALLS = new AtomicInteger();
        static final AtomicInteger GET_INDEX_CALLS = new AtomicInteger();
        static final AtomicInteger PUT_KEY_CALLS = new AtomicInteger();

        static void reset() {
            STORAGE_ROOT_CALLS.set(0);
            GET_KEY_CALLS.set(0);
            GET_INDEX_CALLS.set(0);
            PUT_KEY_CALLS.set(0);
        }

        public static Object getStorageRoot(MockWorld level, Object storageIdObj) {
            STORAGE_ROOT_CALLS.incrementAndGet();
            return MockRuntimeOps.getStorageRoot(level, storageIdObj);
        }

        public static Object getEntityRoot(MockWorld level, MockEntity target) {
            return MockRuntimeOps.getEntityRoot(level, target);
        }

        public static Object getBlockRoot(MockWorld level, double x, double y, double z) {
            return MockRuntimeOps.getBlockRoot(level, x, y, z);
        }

        public static Object nbtGetKey(Object parentTag, String key) {
            GET_KEY_CALLS.incrementAndGet();
            return MockRuntimeOps.nbtGetKey(parentTag, key);
        }

        public static Object nbtGetIndex(Object parentTag, int index) {
            GET_INDEX_CALLS.incrementAndGet();
            return MockRuntimeOps.nbtGetIndex(parentTag, index);
        }

        public static int nbtTagToScaledInt(JitExecState st, Object tagOrNull, double scale, boolean hasScale) {
            return MockRuntimeOps.nbtTagToScaledInt(st, tagOrNull, scale, hasScale);
        }

        public static boolean nbtTagExists(Object tagOrNull) {
            return MockRuntimeOps.nbtTagExists(tagOrNull);
        }

        public static void nbtStoragePutKey(JitExecState st, MockWorld l, Object ns, Object p, String k, Object v) {
            PUT_KEY_CALLS.incrementAndGet();
            MockRuntimeOps.nbtStoragePutKey(st, l, ns, p, k, v);
        }

        public static void nbtStorageRemoveKey(JitExecState st, MockWorld l, Object ns, Object p, String k) {
            MockRuntimeOps.nbtStorageRemoveKey(st, l, ns, p, k);
        }

        public static int nbtApplyPathRead(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z,
                                           int kind, Object target, Object path, double scale, boolean hasScale) {
            return MockRuntimeOps.nbtApplyPathRead(st, l, e, x, y, z, kind, target, path, scale, hasScale);
        }

        public static int nbtApplyPathExists(MockWorld l, MockEntity e, double x, double y, double z,
                                             int kind, Object target, Object path) {
            return MockRuntimeOps.nbtApplyPathExists(l, e, x, y, z, kind, target, path);
        }

        public static void nbtApplyPathModify(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z,
                                              int kind, Object target, Object path, int opOrd, int idx, Object val) {
            MockRuntimeOps.nbtApplyPathModify(st, l, e, x, y, z, kind, target, path, opOrd, idx, val);
        }

        public static void nbtStoreDyn(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z,
                                       int kind, Object target, Object path, int numOrd, double scale, int intVal) {
            MockRuntimeOps.nbtStoreDyn(st, l, e, x, y, z, kind, target, path, numOrd, scale, intVal);
        }

        public static Object nbtPathPush(Object prev, int segKind, Object p, Object s) {
            return MockRuntimeOps.nbtPathPush(prev, segKind, p, s);
        }

        public static Object buildDynamicNbtPath(Object tail) {
            return MockRuntimeOps.buildDynamicNbtPath(tail);
        }

        public static Object evalNbtTemplate(MockWorld l, MockEntity e, double x, double y, double z,
                                             Object tpl, Object[] args, Object params) {
            return MockRuntimeOps.evalNbtTemplate(l, e, x, y, z, tpl, args, params);
        }

        public static void commitStoreSink(MockWorld l, MockEntity e, double x, double y, double z,
                                           Object sink, Object numType, double scale, int val) {
            MockRuntimeOps.commitStoreSink(l, e, x, y, z, sink, numType, scale, val);
        }

        public static void commitStoreSink(MockWorld l, MockEntity e, double x, double y, double z,
                                           Object sink, Object numType, double scale, int val, Object[] a, Object p) {
            MockRuntimeOps.commitStoreSink(l, e, x, y, z, sink, numType, scale, val, a, p);
        }
    }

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

    @Test
    void mockRuntimeOpsSatisfiesFullRuntimeBridgeContractIncludingPhase3Ops() {
        EnumMap<BridgeDomain, Class<?>> domains = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) {
            domains.put(d, MockRuntimeOps.class);
        }
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(RuntimeAbiSpec.forMock(), domains));
    }

    @Test
    void nbtPrefixCseDeduplicatesAcrossThreeConsecutiveReadsAndRefusesReuseAcrossWrite() {
        CountingNbtOps.reset();
        RuntimeAbiSpec spyAbi = RuntimeAbiSpec.forMock()
                .withDomainOwnerClasses(Map.of(BridgeDomain.NBT, CountingNbtOps.class));

        ResourceId dbId = new ResourceId("ns", "db");
        Expr.Const dbConst = Expr.Const.ofObj(dbId);
        Expr.MacroArg uuidHole = new Expr.MacroArg("__hole_0", ValueType.STRING);

        // Build 3 consecutive `execute store result score #<stat> stats run data get storage ns:db players.$(uuid).<stat>`
        // Each line constructs an independent prefix query tree: nbt.get_key(nbt.get_key(nbt.storage_root(ns:db), "players"), %uuid)
        List<IrOp> readOps = List.of(
                makeCaptureStatRead(dbConst, uuidHole, "hp", "#hp", 1),
                makeCaptureStatRead(dbConst, uuidHole, "mp", "#mp", 2),
                makeCaptureStatRead(dbConst, uuidHole, "atk", "#atk", 3)
        );

        ResourceId readFnId = new ResourceId("p3", "three_stat_reads");
        IrFunction readFn = new IrFunction(
                readFnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(readOps), ConstPool.EMPTY, "p3/three_stat_reads", List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("stats", ObjectiveKind.DUMMY).addFunction(readFn).build());
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(spyAbi);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(readFnId), pack, lowerer, effects, liveness, NOOP_RESOLVER,
                makePrologue(ValueType.STRING));

        assertTrue(art.unboxedHoles(), "Dynamic NBT key navigation MUST compile in unboxed mode");
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker invoker = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        NbtValue.NbtCompound aliceStats = new NbtValue.NbtCompound();
        aliceStats.put("hp", new NbtValue.NbtInt(120));
        aliceStats.put("mp", new NbtValue.NbtInt(45));
        aliceStats.put("atk", new NbtValue.NbtInt(18));
        NbtValue.NbtCompound players = new NbtValue.NbtCompound();
        players.put("alice", aliceStats);
        world.getOrCreateStorage(dbId).put("players", players);

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        assertTrue(invoker.tryExecute(null, null, new Object[]{"alice"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));

        assertEquals(120, world.getScore("#hp", "stats"));
        assertEquals(45, world.getScore("#mp", "stats"));
        assertEquals(18, world.getScore("#atk", "stats"));
        assertEquals(1, CountingNbtOps.STORAGE_ROOT_CALLS.get(),
                "CfgGvnCsePass MUST deduplicate 3 nbt.storage_root(ns:db) calls down to 1!");
        // Without CSE: 3 lines * 3 keys ("players", %uuid, leaf) = 9 nbtGetKey calls.
        // With CSE: 1 ("players") + 1 (%uuid) + 3 (.hp/.mp/.atk) = 5 nbtGetKey calls!
        assertEquals(5, CountingNbtOps.GET_KEY_CALLS.get(),
                "CfgGvnCsePass MUST share players.$(uuid) prefix across .hp/.mp/.atk (5 nbtGetKey calls instead of 9)!");

        // Soundness check: intervening nbt.storage_put_key write MUST prevent reusing pre-write tag!
        CountingNbtOps.reset();
        Expr.Query preRoot = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(dbConst));
        Expr.Query prePlayers = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(preRoot, Expr.Const.ofString("players")));
        Expr.Query prePlayer = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(prePlayers, uuidHole));
        IrOp readBefore = new IrOp.CaptureResult(StoreMode.RESULT,
                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#before"), "stats", true)),
                NumericType.INT, 1.0,
                Region.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                        List.of(new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(prePlayer, Expr.Const.ofString("hp"))),
                                Expr.Const.ofDouble(1.0), Expr.FALSE), -1, 1)), 1);
        IrOp writeHp = new IrOp.Intrinsic(OpRegistry.NBT_STORAGE_PUT_KEY,
                List.of(dbConst, prePlayer, Expr.Const.ofString("hp"), Expr.Const.ofNbt(new NbtValue.NbtInt(999))),
                -1, 2);
        IrOp readAfter = makeCaptureStatRead(dbConst, uuidHole, "hp", "#after", 3);

        ResourceId writeFnId = new ResourceId("p3", "read_write_read");
        IrFunction writeFn = new IrFunction(
                writeFnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(readBefore, writeHp, readAfter)), ConstPool.EMPTY, "p3/read_write_read", List.of()
        );
        IrPack pack2 = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("stats", ObjectiveKind.DUMMY).addFunction(writeFn).build());
        EffectAnalyzer effects2 = new EffectAnalyzer(pack2);
        ContextLivenessAnalysis liveness2 = new ContextLivenessAnalysis(pack2, effects2);
        McfBytecodeCompiler.CompiledFusedArtifact art2 = compiler.compileFusedMacro(
                pack2.function(writeFnId), pack2, new SemanticToCfgLowerer(true, true, true),
                effects2, liveness2, NOOP_RESOLVER, makePrologue(ValueType.STRING));
        HiddenClassLoader.verifyBytecode(art2.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker inv2 = HiddenClassLoader.defineHiddenInstance(art2.bytecode(), art2.constPool(), TestInvoker.class);

        assertTrue(inv2.tryExecute(null, null, new Object[]{"alice"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(120, world.getScore("#before", "stats"));
        assertEquals(999, world.getScore("#after", "stats"),
                "Post-write read MUST observe newly written value 999 (never stale CSE'd tag!)");
        assertEquals(1, CountingNbtOps.PUT_KEY_CALLS.get());
        assertEquals(2, CountingNbtOps.STORAGE_ROOT_CALLS.get(),
                "CfgGvnCsePass MUST NOT hoist post-write nbt.storage_root across nbt.storage_put_key!");
    }

    private static IrOp makeCaptureStatRead(Expr.Const dbConst, Expr.MacroArg uuidHole, String leafKey, String holder, int line) {
        Expr root = new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(dbConst));
        Expr players = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(root, Expr.Const.ofString("players")));
        Expr player = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(players, uuidHole));
        Expr leaf = new Expr.Query(OpRegistry.NBT_GET_KEY, List.of(player, Expr.Const.ofString(leafKey)));
        IrOp readOp = new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                List.of(leaf, Expr.Const.ofDouble(1.0), Expr.FALSE), -1, line);
        return new IrOp.CaptureResult(StoreMode.RESULT,
                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named(holder), "stats", true)),
                NumericType.INT, 1.0, Region.of(readOp), line);
    }

    @Test
    void negativeIndexingScaledIntPathChainDynamicKeysAndTypedArrays() {
        MockWorld world = new MockWorld();
        JitExecState st = new JitExecState();
        ResourceId ns = ResourceId.of("p3", "bag");

        // Negative indexing & tag_to_scaled_int (with/without scale, non-numeric failure with scale)
        NbtValue.NbtList arr = new NbtValue.NbtList(List.of(
                new NbtValue.NbtInt(10),
                new NbtValue.NbtString("hello"),
                new NbtValue.NbtDouble(2.75)
        ));
        assertEquals(new NbtValue.NbtDouble(2.75), MockRuntimeOps.nbtGetIndex(arr, -1));
        assertNull(MockRuntimeOps.nbtGetIndex(arr, -4));

        assertEquals(27, MockRuntimeOps.nbtTagToScaledInt(st, MockRuntimeOps.nbtGetIndex(arr, -1), 10.0, true));
        assertTrue(st.lastSuccess);
        assertEquals(27, st.lastResult);

        // String length succeeds WITHOUT scale, fails WITH scale (exact Vanilla parity!)
        assertEquals(5, MockRuntimeOps.nbtTagToScaledInt(st, MockRuntimeOps.nbtGetIndex(arr, 1), 1.0, false));
        assertTrue(st.lastSuccess);
        assertEquals(0, MockRuntimeOps.nbtTagToScaledInt(st, MockRuntimeOps.nbtGetIndex(arr, 1), 1.0, true));
        assertFalse(st.lastSuccess);

        // NbtPathChain push + build + apply_path_modify/read/exists
        Object c1 = MockRuntimeOps.nbtPathPush(null, NbtPathChain.SEG_STATIC,
                NbtPathChain.StaticSegment.fieldKey("items", false), null);
        Object c2 = MockRuntimeOps.nbtPathPush(c1, NbtPathChain.SEG_INDEX, 0, null);
        Object builtPath = MockRuntimeOps.buildDynamicNbtPath(c2);
        assertInstanceOf(CompiledPath.class, builtPath);

        world.getOrCreateStorage(ns).put("items", new NbtValue.NbtList(List.of(new NbtValue.NbtInt(77))));
        assertEquals(1, MockRuntimeOps.nbtApplyPathExists(world, null, 0, 0, 0, 0, ns, builtPath));
        assertEquals(77, MockRuntimeOps.nbtApplyPathRead(st, world, null, 0, 0, 0, 0, ns, builtPath, 1.0, false));
        assertTrue(st.lastSuccess);

        // Dynamic compound keys & typed arrays via evalNbtTemplate
        Map<String, NbtValueExpr> staticMap = new LinkedHashMap<>();
        staticMap.put("staticKey", new NbtValueExpr.Literal(new NbtValue.NbtInt(2)));
        NbtValueExpr.MacroTemplateTypedArray intArrExpr = new NbtValueExpr.MacroTemplateTypedArray('I', List.of(
                new NbtValueExpr.MacroParam("a"),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(9))
        ));
        NbtValueExpr.MacroTemplateCompound dynCmp = new NbtValueExpr.MacroTemplateCompound(
                staticMap,
                List.of(new NbtValueExpr.DynamicEntry("k", intArrExpr))
        );
        Object evalObj = MockRuntimeOps.evalNbtTemplate(
                world, null, 0, 0, 0, dynCmp, new Object[]{"scores", 42}, List.of("k", "a"));
        assertInstanceOf(NbtValue.NbtCompound.class, evalObj);
        NbtValue.NbtCompound resCmp = (NbtValue.NbtCompound) evalObj;
        assertEquals(new NbtValue.NbtInt(2), resCmp.get("staticKey"));
        assertEquals(new NbtValue.NbtIntArray(new int[]{42, 9}), resCmp.get("scores"));

        NbtValueExpr.MacroTemplateTypedArray byteArrExpr = new NbtValueExpr.MacroTemplateTypedArray('B', List.of(
                new NbtValueExpr.Literal(new NbtValue.NbtByte((byte) 1)),
                new NbtValueExpr.MacroParam("b")
        ));
        Object byteEval = MockRuntimeOps.evalNbtTemplate(
                world, null, 0, 0, 0, byteArrExpr, new Object[]{5}, List.of("b"));
        assertInstanceOf(NbtValue.NbtList.class, byteEval);
        assertTrue(((NbtValue.NbtList) byteEval).isByteArray());

        NbtValueExpr.MacroTemplateTypedArray longArrExpr = new NbtValueExpr.MacroTemplateTypedArray('L', List.of(
                new NbtValueExpr.MacroParam("c"),
                new NbtValueExpr.Literal(new NbtValue.NbtLong(20L))
        ));
        Object longEval = MockRuntimeOps.evalNbtTemplate(
                world, null, 0, 0, 0, longArrExpr, new Object[]{100L}, List.of("c"));
        assertInstanceOf(NbtValue.NbtList.class, longEval);
        assertTrue(((NbtValue.NbtList) longEval).isLongArray());
    }
}
