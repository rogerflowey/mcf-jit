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
 * Phase 3 Domain 2 (Read-Only NBT Navigation Micro-Ops + Multi-Hop {@code CfgGvnCsePass} {@code ssaAlias} CSE) tests:
 * <ol>
 *   <li>Reflection verification of the 6 read-only NBT {@link OpRegistry} ops against {@link MockRuntimeOps}.</li>
 *   <li>{@code CfgGvnCsePass} single-pass deduplication of {@code nbt.storage_root("ns:db")} + {@code nbt.get_key("players")}
 *       + {@code nbt.get_key(%uuid)} across 3 consecutive reads ({@code .hp}/{@code .mp}/{@code .atk}) down to
 *       <b>1</b> root lookup and <b>5</b> {@code nbt.get_key} calls (including multi-hop {@code StateLoc.Local} aliases!).</li>
 *   <li>Strict soundness: {@code CfgGvnCsePass} refuses to reuse navigated tags across an intervening
 *       {@link OpRegistry#STORAGE_ACCESS} write.</li>
 *   <li>Negative indexing ({@code nbt.get_index}), {@code nbt.tag_to_scaled_int} scale/non-numeric parity,
 *       and static-key {@link NbtValueExpr.MacroTemplateCompound} + {@link NbtValueExpr.MacroTemplateList}.</li>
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

        static void reset() {
            STORAGE_ROOT_CALLS.set(0);
            GET_KEY_CALLS.set(0);
            GET_INDEX_CALLS.set(0);
        }

        public static Object getStorageRoot(MockWorld level, Object storageIdObj) {
            STORAGE_ROOT_CALLS.incrementAndGet();
            return MockRuntimeOps.getStorageRoot(level, storageIdObj);
        }

        public static Object getEntityRoot(MockWorld level, MockEntity target) {
            return MockRuntimeOps.getEntityRoot(level, target);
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

        public static void storageAccess(JitExecState st, MockWorld l, MockEntity e, double x, double y, double z,
                                         Object ns, Object path, int opOrd, Object val, double scale, Object[] ma, Object pn) {
            MockRuntimeOps.storageAccess(st, l, e, x, y, z, ns, path, opOrd, val, scale, ma, pn);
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

        // Soundness check: intervening STORAGE_ACCESS write MUST prevent reusing pre-write tag!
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
        IrOp writeHp = new IrOp.Intrinsic(OpRegistry.STORAGE_ACCESS,
                List.of(
                        dbConst,
                        Expr.Const.ofObj(CompiledPath.parse("players.alice.hp")),
                        Expr.Const.ofInt(StorageOpKind.SET.ordinal()),
                        Expr.Const.ofObj(new NbtValueExpr.Literal(new NbtValue.NbtInt(999))),
                        Expr.Const.ofDouble(1.0)
                ),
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
        assertEquals(2, CountingNbtOps.STORAGE_ROOT_CALLS.get(),
                "CfgGvnCsePass MUST NOT hoist post-write nbt.storage_root across STORAGE_ACCESS write!");
    }

    @Test
    void singlePassCfgGvnCsePropagatesMultiHopSsaAliasesThroughLocalWrites() {
        // C7 regression: multi-hop Local copies (`root2 = root1`, `players2 = get_key(root2, "players")`)
        // MUST deduplicate in a SINGLE CfgGvnCsePass invocation!
        CountingNbtOps.reset();
        RuntimeAbiSpec spyAbi = RuntimeAbiSpec.forMock()
                .withDomainOwnerClasses(Map.of(BridgeDomain.NBT, CountingNbtOps.class));
        ResourceId dbId = new ResourceId("ns", "db");
        Expr.Const dbConst = Expr.Const.ofObj(dbId);
        Expr.MacroArg uuidHole = new Expr.MacroArg("__hole_0", ValueType.STRING);

        StateLoc.Local root1 = new StateLoc.Local(10, ValueType.OBJECT);
        StateLoc.Local root2 = new StateLoc.Local(11, ValueType.OBJECT);
        StateLoc.Local p1 = new StateLoc.Local(12, ValueType.OBJECT);
        StateLoc.Local p2 = new StateLoc.Local(13, ValueType.OBJECT);
        StateLoc.Local u1 = new StateLoc.Local(14, ValueType.OBJECT);
        StateLoc.Local u2 = new StateLoc.Local(15, ValueType.OBJECT);

        List<IrOp> ops = List.of(
                new IrOp.WriteState(root1, new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(dbConst)), false, 1),
                new IrOp.WriteState(p1, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(root1, ValueType.OBJECT), Expr.Const.ofString("players"))), false, 1),
                new IrOp.WriteState(u1, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(p1, ValueType.OBJECT), uuidHole)), false, 1),
                new IrOp.CaptureResult(StoreMode.RESULT,
                        new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#hp"), "stats", true)),
                        NumericType.INT, 1.0,
                        Region.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                                List.of(new Expr.Query(OpRegistry.NBT_GET_KEY,
                                                List.of(new Expr.Load(u1, ValueType.OBJECT), Expr.Const.ofString("hp"))),
                                        Expr.Const.ofDouble(1.0), Expr.FALSE), -1, 1)), 1),
                // Independent second chain stored through distinct locals — single-pass ssaAlias MUST merge all 3 hops!
                new IrOp.WriteState(root2, new Expr.Query(OpRegistry.NBT_STORAGE_ROOT, List.of(dbConst)), false, 2),
                new IrOp.WriteState(p2, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(root2, ValueType.OBJECT), Expr.Const.ofString("players"))), false, 2),
                new IrOp.WriteState(u2, new Expr.Query(OpRegistry.NBT_GET_KEY,
                        List.of(new Expr.Load(p2, ValueType.OBJECT), uuidHole)), false, 2),
                new IrOp.CaptureResult(StoreMode.RESULT,
                        new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#mp"), "stats", true)),
                        NumericType.INT, 1.0,
                        Region.of(new IrOp.Intrinsic(OpRegistry.NBT_TAG_TO_SCALED_INT,
                                List.of(new Expr.Query(OpRegistry.NBT_GET_KEY,
                                                List.of(new Expr.Load(u2, ValueType.OBJECT), Expr.Const.ofString("mp"))),
                                        Expr.Const.ofDouble(1.0), Expr.FALSE), -1, 2)), 2)
        );

        ResourceId fnId = new ResourceId("p3", "multihop_alias_cse");
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                new Region(ops), ConstPool.EMPTY, "p3/multihop_alias_cse", List.of()
        );
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().objectiveKind("stats", ObjectiveKind.DUMMY).addFunction(fn).build());
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(spyAbi);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(fnId), pack, new SemanticToCfgLowerer(true, true, true),
                effects, liveness, NOOP_RESOLVER, makePrologue(ValueType.STRING));
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());
        TestInvoker inv = HiddenClassLoader.defineHiddenInstance(art.bytecode(), art.constPool(), TestInvoker.class);

        MockWorld world = new MockWorld();
        NbtValue.NbtCompound alice = new NbtValue.NbtCompound();
        alice.put("hp", new NbtValue.NbtInt(75));
        alice.put("mp", new NbtValue.NbtInt(30));
        NbtValue.NbtCompound players = new NbtValue.NbtCompound();
        players.put("alice", alice);
        world.getOrCreateStorage(dbId).put("players", players);

        JitExecState st = new JitExecState();
        st.remainingQuota = 1000;
        assertTrue(inv.tryExecute(null, null, new Object[]{"alice"}, null, st, world, null, 0, 0, 0, 0f, 0f, 0));
        assertEquals(75, world.getScore("#hp", "stats"));
        assertEquals(30, world.getScore("#mp", "stats"));
        assertEquals(1, CountingNbtOps.STORAGE_ROOT_CALLS.get(),
                "Multi-hop Local chain MUST deduplicate storage_root to 1!");
        assertEquals(4, CountingNbtOps.GET_KEY_CALLS.get(),
                "Multi-hop Local chain MUST deduplicate players + %uuid hops (1 players + 1 uuid + 2 leaves = 4)!");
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
    void negativeIndexingScaledIntAndStaticKeySnbtTemplates() {
        MockWorld world = new MockWorld();
        JitExecState st = new JitExecState();

        // Negative indexing & tag_to_scaled_int (with/without scale, non-numeric failure with scale)
        NbtValue.NbtList arr = new NbtValue.NbtList(List.of(
                new NbtValue.NbtInt(10),
                new NbtValue.NbtString("hello"),
                new NbtValue.NbtDouble(2.75)
        ));
        assertEquals(new NbtValue.NbtDouble(2.75), MockRuntimeOps.nbtGetIndex(arr, -1));
        assertNull(MockRuntimeOps.nbtGetIndex(arr, -4));
        assertTrue(MockRuntimeOps.nbtTagExists(MockRuntimeOps.nbtGetIndex(arr, 0)));
        assertFalse(MockRuntimeOps.nbtTagExists(MockRuntimeOps.nbtGetIndex(arr, -4)));

        assertEquals(27, MockRuntimeOps.nbtTagToScaledInt(st, MockRuntimeOps.nbtGetIndex(arr, -1), 10.0, true));
        assertTrue(st.lastSuccess);
        assertEquals(27, st.lastResult);

        // String length succeeds WITHOUT scale, fails WITH scale (exact Vanilla parity!)
        assertEquals(5, MockRuntimeOps.nbtTagToScaledInt(st, MockRuntimeOps.nbtGetIndex(arr, 1), 1.0, false));
        assertTrue(st.lastSuccess);
        assertEquals(0, MockRuntimeOps.nbtTagToScaledInt(st, MockRuntimeOps.nbtGetIndex(arr, 1), 1.0, true));
        assertFalse(st.lastSuccess);

        // Static-key MacroTemplateCompound + MacroTemplateList via evalNbtTemplate
        Map<String, NbtValueExpr> staticMap = new LinkedHashMap<>();
        staticMap.put("staticKey", new NbtValueExpr.Literal(new NbtValue.NbtInt(2)));
        staticMap.put("vals", new NbtValueExpr.MacroTemplateList(List.of(
                new NbtValueExpr.MacroParam("a"),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(9))
        )));
        NbtValueExpr.MacroTemplateCompound cmpExpr = new NbtValueExpr.MacroTemplateCompound(staticMap);
        Object evalObj = MockRuntimeOps.evalNbtTemplate(
                world, null, 0, 0, 0, cmpExpr, new Object[]{42}, List.of("a"));
        assertInstanceOf(NbtValue.NbtCompound.class, evalObj);
        NbtValue.NbtCompound resCmp = (NbtValue.NbtCompound) evalObj;
        assertEquals(new NbtValue.NbtInt(2), resCmp.get("staticKey"));
        assertEquals(new NbtValue.NbtList(List.of(new NbtValue.NbtInt(42), new NbtValue.NbtInt(9))), resCmp.get("vals"));
    }
}
