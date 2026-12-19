package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive verification of Wave 1 Track 1C (Architecture v2):
 * <ul>
 *   <li>ADR-3 &amp; ADR-7 {@link JitExecState} fields &amp; {@link JitExecState#scrub()}</li>
 *   <li>ADR-4 Multi-owner {@link RuntimeAbiSpec} &amp; {@link RuntimeBridgeContract#verifyImplementation}</li>
 *   <li>ADR-8 Shared {@link com.mcfjit.jit.codegen.ExprBytecodeEmitter} bug fixes &amp; decoded residual predicates</li>
 *   <li>ADR-5 Generic Layer-2 {@code CfgMethodOutliner} on giant {@code ForEachEntity}/{@code If}/{@code SwitchCase}/{@code Loop}/{@code Predicate}</li>
 *   <li>ADR-3 Zero-cost JVM exception-table {@code SlotFlush} &amp; safe {@code callDepth} stack-depth trampoline</li>
 *   <li>P0 Java 21 ({@code V21}) bytecode target &amp; lean {@link HiddenClassLoader.LoadedClass}</li>
 * </ul>
 */
public class ArchV2CodegenTest {

    // ---- Helper multi-owner SCORE bridge for ADR-4 verification ----
    public static final class SplitScoreBridge {
        public static final AtomicInteger SET_NAMED_CALLS = new AtomicInteger(0);

        public static boolean hasNamedScore(MockWorld level, String h, String o) { return MockRuntimeOps.hasNamedScore(level, h, o); }
        public static int getNamedScore(MockWorld level, String h, String o) { return MockRuntimeOps.getNamedScore(level, h, o); }
        public static void setNamedScore(MockWorld level, String h, String o, int v) {
            SET_NAMED_CALLS.incrementAndGet();
            MockRuntimeOps.setNamedScore(level, h, o, v);
        }
        public static boolean setNamedScoreChecked(MockWorld level, String h, String o, int v) { return MockRuntimeOps.setNamedScoreChecked(level, h, o, v); }
        public static int resetNamedScore(MockWorld level, String h, String o) { return MockRuntimeOps.resetNamedScore(level, h, o); }
        public static int enableNamedTrigger(MockWorld level, String h, String o) { return MockRuntimeOps.enableNamedTrigger(level, h, o); }
        public static boolean hasEntityScore(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.hasEntityScore(level, e, o); }
        public static int getEntityScore(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.getEntityScore(level, e, o); }
        public static void setEntityScore(MockWorld level, MockEntity e, String o, int v) { MockRuntimeOps.setEntityScore(level, e, o, v); }
        public static boolean setEntityScoreChecked(MockWorld level, MockEntity e, String o, int v) { return MockRuntimeOps.setEntityScoreChecked(level, e, o, v); }
        public static int resetEntityScore(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.resetEntityScore(level, e, o); }
        public static int enableEntityTrigger(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.enableEntityTrigger(level, e, o); }
        public static boolean isObjectiveWritable(MockWorld level, String o) { return MockRuntimeOps.isObjectiveWritable(level, o); }
        public static void scoreOpComplex(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z,
                                          Object d, int op, Object rhs, Object[] ma, Object pn) {
            MockRuntimeOps.scoreOpComplex(s, l, e, x, y, z, d, op, rhs, ma, pn);
        }
        public static void scoreResetAll(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z,
                                         Object h, String o, Object[] ma, Object pn) {
            MockRuntimeOps.scoreResetAll(s, l, e, x, y, z, h, o, ma, pn);
        }
    }

    /** Broken bridge class for negative verification tests (missing methods & wrong NBT return type). */
    public static final class BrokenBridge {
        public static Object customNbtReturnOp() { return null; } // Wrong return type: Object instead of NbtValue!
    }

    /** Throwing bridge for testing ADR-3 zero-cost JVM exception-table SlotFlush. */
    public static final class ThrowingActionBridge {
        public static void alwaysThrow(JitExecState state, MockWorld level) {
            throw new IllegalStateException("injected mid-function boom");
        }
        public static NbtValue customNbtReturnOp() {
            return new NbtValue.NbtInt(7);
        }
    }

    // ---- 1. ADR-3 & ADR-7 JitExecState upgrade & scrub() ----

    @Test
    void jitExecStateScrubClearsAllObjectReferencesAndResetsDepthAndForkCap() {
        JitExecState st = new JitExecState();
        st.reset(1234, 77, true);
        assertEquals(1234, st.remainingQuota);
        assertEquals(77, st.remainingForks);
        assertEquals(77, st.forkLimit);
        assertEquals(0, st.callDepth);
        assertEquals(JitExecState.DEFAULT_SAFE_STACK_DEPTH, st.safeStackDepth);
        assertEquals(256, JitExecState.DEFAULT_SAFE_STACK_DEPTH);

        // Populate EVERY object slot
        st.callDepth = 19;
        st.safeStackDepth = 12;
        st.runtimeHost = new Object();
        st.baseSource = new Object();
        st.executionContext = new Object();
        st.lootContext = new Object();
        st.reusableResultCallback = new Object();
        st.reusableFrameControl = new Object();
        st.matExecutor = new Object();
        st.matLevel = new Object();
        st.matDimension = "minecraft:the_end";
        st.cachedChunkLevel = new Object();
        st.cachedChunkSection = new Object();
        st.cachedSecX = 5;
        st.cachedCss = new Object();
        st.cachedCssLevel = new Object();
        st.cachedCssExec = new Object();
        st.cachedCssDim = "minecraft:the_nether";
        st.cachedCssCustomName = new Object();

        st.scrub();

        assertNull(st.runtimeHost);
        assertNull(st.baseSource);
        assertNull(st.executionContext);
        assertNull(st.lootContext);
        assertNull(st.reusableResultCallback);
        assertNull(st.reusableFrameControl);
        assertNull(st.matExecutor);
        assertNull(st.matLevel);
        assertNull(st.cachedChunkLevel);
        assertNull(st.cachedChunkSection);
        assertNull(st.cachedCss);
        assertNull(st.cachedCssLevel);
        assertNull(st.cachedCssExec);
        assertNull(st.cachedCssDim);
        assertNull(st.cachedCssCustomName);
        assertEquals(0, st.callDepth);
        assertEquals(JitExecState.DEFAULT_SAFE_STACK_DEPTH, st.safeStackDepth);
        assertEquals(0, st.forkLimit);
        assertEquals(0, st.remainingQuota);
        assertEquals(Integer.MIN_VALUE, st.cachedSecX);
    }

    // ---- 2. ADR-4 Multi-Owner RuntimeAbiSpec & RuntimeBridgeContract.verifyImplementation ----

    @Test
    void multiOwnerRuntimeAbiSpecAndBridgeContractVerifyImplementationWorkAndCatchNbtDrift() throws Throwable {
        // 2a. Single-owner MockRuntimeOps passes full reflective contract verification
        RuntimeAbiSpec mockAbi = RuntimeAbiSpec.forMock();
        assertDoesNotThrow(() -> mockAbi.verifyImplementation(MockRuntimeOps.class));

        // 2b. Multi-owner spec routing BridgeDomain.SCORE -> SplitScoreBridge
        Map<BridgeDomain, Class<?>> domainClasses = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) domainClasses.put(d, MockRuntimeOps.class);
        domainClasses.put(BridgeDomain.SCORE, SplitScoreBridge.class);

        RuntimeAbiSpec multiAbi = mockAbi.withDomainOwnerClasses(domainClasses);
        assertEquals(Type.getInternalName(SplitScoreBridge.class), multiAbi.ownerFor(BridgeDomain.SCORE));
        assertEquals(Type.getInternalName(MockRuntimeOps.class), multiAbi.ownerFor(BridgeDomain.ENTITY));
        assertDoesNotThrow(() -> multiAbi.verifyImplementation(domainClasses));

        // Compile a function using multiAbi and verify ASM bytecode invokes SplitScoreBridge for scores
        // and MockRuntimeOps for entities, targeting Java 21 (Opcodes.V21)!
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:multi_owner", """
                        scoreboard players set #x s 10
                        scoreboard players add #x s 5
                        tag @s add tagged
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("demo:multi_owner");
        SplitScoreBridge.SET_NAMED_CALLS.set(0);
        try (TieredJitEngine engine = new TieredJitEngine(pack, multiAbi, IrPassPipeline.allEnabled(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            HiddenClassLoader.LoadedClass loaded = engine.compileNow(fnId);
            McfBytecodeCompiler.CompiledArtifact art = engine.compiledArtifact(fnId);
            HiddenClassLoader.verifyBytecode(art.bytecode());

            // Verify V21 classfile version & lean LoadedClass size tracking
            int[] classVersion = new int[1];
            Set<String> invokedOwners = new HashSet<>();
            new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public void visit(int version, int access, String name, String sig, String sup, String[] ifaces) {
                    classVersion[0] = version;
                }

                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                            if (opcode == Opcodes.INVOKESTATIC) invokedOwners.add(owner);
                        }
                    };
                }
            }, 0);
            assertEquals(Opcodes.V21, classVersion[0], "Generated bytecode MUST target Java 21 (V21)");
            assertTrue(invokedOwners.contains(Type.getInternalName(SplitScoreBridge.class)),
                    "SCORE domain calls must route to SplitScoreBridge");
            assertTrue(invokedOwners.contains(Type.getInternalName(MockRuntimeOps.class)),
                    "ENTITY domain calls must route to MockRuntimeOps");
            assertEquals(art.bytecode().length, loaded.bytecodeSize());
            assertEquals(art.constPool().size(), loaded.constPoolSize());

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            engine.execute(fnId, new JitExecState(), w, p, 0, 64, 0, 0, 0);
            assertEquals(15, w.getScore("#x", "s"));
            assertTrue(p.hasTag("tagged"));
            assertTrue(SplitScoreBridge.SET_NAMED_CALLS.get() >= 1);
        }

        // 2c. Verify ValueType.NBT descriptor uses abi.nbtDesc() (NOT java/lang/Object) and catches mismatch!
        OpDesc nbtOp = OpDesc.builder("custom.nbt_probe", "customNbtReturnOp")
                .category(OpDesc.OpCategory.PURE_FUNC)
                .returnType(ValueType.NBT)
                .countsQuota(false)
                .effect(EffectSummary.PURE)
                .build();
        assertEquals("()" + mockAbi.nbtDesc(), RuntimeBridgeContract.descriptorForOp(nbtOp, mockAbi),
                "ValueType.NBT return MUST map to abi.nbtDesc() (fixing Object vs Tag drift)");

        RuntimeAbiSpec brokenAbi = new RuntimeAbiSpec(
                Type.getInternalName(BrokenBridge.class),
                mockAbi.execStateInternalName(), mockAbi.levelInternalName(),
                mockAbi.entityInternalName(), mockAbi.nbtInternalName(),
                MockWorld.class, MockEntity.class);
        Map<BridgeDomain, Class<?>> brokenDomains = new EnumMap<>(BridgeDomain.class);
        for (BridgeDomain d : BridgeDomain.values()) brokenDomains.put(d, BrokenBridge.class);
        List<String> errs = RuntimeBridgeContract.findVerificationErrors(brokenAbi, brokenDomains, List.of(nbtOp));
        assertTrue(errs.stream().anyMatch(e -> e.contains("customNbtReturnOp") && e.contains(mockAbi.nbtDesc())),
                "Verifier must catch ValueType.NBT Object vs NbtValue mismatch, got: " + errs);
        assertThrows(IllegalStateException.class, () -> brokenAbi.verifyImplementation(BrokenBridge.class));
    }

    // ---- 3. ADR-8 Shared ExprBytecodeEmitter Bug Fixes ----

    @Test
    void sharedExprBytecodeEmitterFixesFloatMinMaxIntBinaryCycleBoolBoxingResetEnableAndOpaqueStoreReturn() throws Throwable {
        RuntimeAbiSpec abi = RuntimeAbiSpec.forMock();
        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(abi);

        // 3a. FLOAT MIN / MAX in standalone PredicateBytecodeCompiler (previously fell into FADD!)
        Expr floatMinGt = new Expr.Binary(Expr.BinaryOp.EQ,
                new Expr.Binary(Expr.BinaryOp.MIN, Expr.Const.ofFloat(2.5f), Expr.Const.ofFloat(1.25f), ValueType.FLOAT),
                Expr.Const.ofFloat(1.25f),
                ValueType.BOOL);
        Expr floatMaxEq = new Expr.Binary(Expr.BinaryOp.EQ,
                new Expr.Binary(Expr.BinaryOp.MAX, Expr.Const.ofFloat(2.5f), Expr.Const.ofFloat(4.75f), ValueType.FLOAT),
                Expr.Const.ofFloat(4.75f),
                ValueType.BOOL);
        // 3b. Mixed DOUBLE operand inside FLOOR_DIV / FLOOR_MOD / BIT_AND / BIT_OR (previously infinite recursion!)
        Expr mixedFloorDiv = new Expr.Binary(Expr.BinaryOp.EQ,
                new Expr.Binary(Expr.BinaryOp.FLOOR_DIV, Expr.Const.ofDouble(17.9), Expr.Const.ofInt(5), ValueType.INT),
                Expr.Const.ofInt(3),
                ValueType.BOOL);
        Expr mixedBitOr = new Expr.Binary(Expr.BinaryOp.EQ,
                new Expr.Binary(Expr.BinaryOp.BIT_OR, Expr.Const.ofFloat(4.0f), Expr.Const.ofInt(1), ValueType.INT),
                Expr.Const.ofInt(5),
                ValueType.BOOL);
        Expr combined = Expr.and(Expr.and(floatMinGt, floatMaxEq), Expr.and(mixedFloorDiv, mixedBitOr));

        PredicateBytecodeCompiler.CompiledPredicateArtifact pArt = predCompiler.compile("emitter_fixes", combined);
        HiddenClassLoader.verifyBytecode(pArt.bytecode());
        MethodHandle pmh = HiddenClassLoader.defineHidden(
                pArt.bytecode(), pArt.constPool(), pArt.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();
        assertTrue((boolean) pmh.invoke(new JitExecState(), new MockWorld(), null, 0.0, 64.0, 0.0, "minecraft:overworld"));

        // 3c. score.reset / score.enable with null executor MUST report lastSuccess=0 (NOT unconditional 1!)
        IrPack resetPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:reset_null", """
                        execute store success score #r_ok s run scoreboard players reset @s s
                        execute store success score #e_ok s run scoreboard players enable @s trig
                        """)
                .build();
        try (TieredJitEngine engine = new TieredJitEngine(resetPack, abi, IrPassPipeline.allEnabled(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            ResourceId fnId = ResourceId.parse("demo:reset_null");
            engine.compileNow(fnId);
            MockWorld w = new MockWorld();
            engine.execute(fnId, new JitExecState(), w, null, 0, 64, 0, 0, 0);
            assertEquals(0, w.getScore("#r_ok", "s"), "score.reset on null @s MUST report success=0");
            assertEquals(0, w.getScore("#e_ok", "s"), "score.enable on null @s MUST report success=0");
        }

        // 3d. Bool local boxed in emitExprAsObject -> String.valueOf(Boolean) == "true" (NOT "1"!)
        StateLoc.Local bLoc = new StateLoc.Local(1, ValueType.BOOL);
        StateLoc.Score outLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#ok"), "s", true));
        IrFunction boolBoxFn = new IrFunction(
                ResourceId.parse("demo:bool_box"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(bLoc, Expr.TRUE, false, 1),
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.EQ,
                                        new Expr.Load(bLoc, ValueType.BOOL),
                                        Expr.Const.ofString("true"),
                                        ValueType.BOOL),
                                Region.of(new IrOp.WriteState(outLoc, Expr.Const.ofInt(1), true, 2)),
                                Region.EMPTY, false, 2)),
                ConstPool.EMPTY);
        IrPack boolPack = IrPack.builder().dummyObjective("s").addFunction(boolBoxFn).build();
        try (TieredJitEngine engine = new TieredJitEngine(boolPack, abi, IrPassPipeline.none(),
                false, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            ResourceId fnId = ResourceId.parse("demo:bool_box");
            engine.compileNow(fnId);
            MockWorld w = new MockWorld();
            engine.execute(fnId, new JitExecState(), w, null, 0, 64, 0, 0, 0);
            assertEquals(1, w.getScore("#ok", "s"), "BOOL local boxed to Object must be Boolean.TRUE (\"true\"), not Integer 1");
        }

        // 3e. MACRO_TEMPLATE_LINE early return wrapped in CaptureResult MUST execute StoreCommit before returning!
        StateLoc.Score capturedLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#captured"), "s", true));
        StateLoc.Score unreachLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#unreachable"), "s", true));
        IrOp.Intrinsic macroRetTemplate = new IrOp.Intrinsic(
                OpRegistry.MACRO_TEMPLATE_LINE,
                List.of(Expr.Const.ofString("return $(val)"),
                        new Expr.Const(List.of("val"), ValueType.OBJECT),
                        new Expr.Const(EffectSummary.OPAQUE_BARRIER, ValueType.OBJECT)),
                -1, 1);
        IrFunction macroStoreRetFn = new IrFunction(
                ResourceId.parse("demo:macro_store_ret"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("val", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        new IrOp.CaptureResult(StoreMode.RESULT, capturedLoc, NumericType.INT, 1.0,
                                Region.of(macroRetTemplate), 1),
                        new IrOp.WriteState(unreachLoc, Expr.Const.ofInt(1), true, 2)),
                ConstPool.EMPTY);
        IrPack macroStoreRetPack = IrPack.builder().dummyObjective("s").addFunction(macroStoreRetFn).build();
        try (TieredJitEngine engine = new TieredJitEngine(macroStoreRetPack, abi, IrPassPipeline.none(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            ResourceId fnId = ResourceId.parse("demo:macro_store_ret");
            engine.compileNow(fnId);
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            engine.executeMacro(fnId, st, w, null, 0, 64, 0, 0, 0, new Object[]{77});
            assertTrue(st.hasReturned);
            assertEquals(77, st.returnValue);
            assertEquals(77, w.getScore("#captured", "s"),
                    "StoreCommit after MACRO_TEMPLATE_LINE return MUST run before returning!");
            assertEquals(0, w.getScore("#unreachable", "s"));
        }

        // 3f. MACRO_TEMPLATE_LINE early return inside a non-propagating Loop (iteration >= 1) traps return!
        StateLoc.Score iterLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#iter"), "s", true));
        StateLoc.Score afterLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#after"), "s", true));
        IrOp.Intrinsic macroRetLine = new IrOp.Intrinsic(
                OpRegistry.MACRO_TEMPLATE_LINE,
                List.of(Expr.Const.ofString("return $(v)"),
                        new Expr.Const(List.of("v"), ValueType.OBJECT),
                        new Expr.Const(EffectSummary.OPAQUE_BARRIER, ValueType.OBJECT)),
                -1, 3);
        IrOp.Loop nonPropMacroLoop = new IrOp.Loop(
                Region.of(
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.EQ, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.BOOL),
                                Region.of(macroRetLine),
                                Region.EMPTY, false, 2),
                        new IrOp.WriteState(iterLoc,
                                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                true, 4),
                        new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 5)),
                1, false, 1);
        IrFunction nonPropMacroFn = new IrFunction(
                ResourceId.parse("demo:nonprop_macro_loop"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("v", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        new IrOp.WriteState(iterLoc, Expr.Const.ofInt(0), true, 1),
                        nonPropMacroLoop,
                        new IrOp.WriteState(afterLoc, Expr.Const.ofInt(99), true, 6)),
                ConstPool.EMPTY);
        IrPack nonPropPack = IrPack.builder().dummyObjective("s").addFunction(nonPropMacroFn).build();
        try (TieredJitEngine engine = new TieredJitEngine(nonPropPack, abi, IrPassPipeline.none(),
                false, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            ResourceId fnId = ResourceId.parse("demo:nonprop_macro_loop");
            engine.compileNow(fnId);
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            engine.executeMacro(fnId, st, w, null, 0, 64, 0, 0, 0, new Object[]{55});
            assertFalse(st.hasReturned, "Non-propagating loop must suppress MACRO_TEMPLATE_LINE return on iter >= 1");
            assertEquals(99, w.getScore("#after", "s"), "Code after non-propagating loop must still run!");
        }
    }

    // ---- 4. ADR-8 Decoded Residual Predicate Leaves + Oversized Predicate CFG Outlining ----

    @Test
    void predicateCompilerSupportsDecodedResidualLeavesInClassDataAndOutlinesGiantPredicates() throws Throwable {
        RuntimeAbiSpec abi = RuntimeAbiSpec.forMock();

        // 4a. Hybrid native + compile-time decoded residual leaf using state.lootContext
        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(abi);
        AtomicInteger residualCalls = new AtomicInteger(0);
        Predicate<Object> compiledLeaf = ctx -> {
            residualCalls.incrementAndGet();
            return "VALID_LOOT_CTX".equals(ctx);
        };
        Expr hybrid = PredicateLowerer.lowerInline("""
                [
                  {"condition": "minecraft:weather_check", "raining": true},
                  {"condition": "mod:exotic_loot_leaf"}
                ]
                """).expr();

        PredicateBytecodeCompiler.CompiledPredicateArtifact art =
                predCompiler.compile("hybrid_decoded", hybrid, json -> json.contains("exotic_loot_leaf") ? compiledLeaf : null);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        // Verify bytecode calls evalDecodedPredicate (NOT evalPredicateInline!)
        String rawBytes = new String(art.bytecode(), StandardCharsets.ISO_8859_1);
        assertTrue(rawBytes.contains("evalDecodedPredicate"), "Decoded residual leaf MUST emit evalDecodedPredicate");
        assertFalse(rawBytes.contains("evalPredicateInline"), "Decoded residual leaf must NOT emit string re-parse path");

        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();

        MockWorld w = new MockWorld();
        w.setRaining(false);
        JitExecState st = new JitExecState();
        st.lootContext = "VALID_LOOT_CTX";
        assertFalse((boolean) mh.invoke(st, w, null, 0.0, 64.0, 0.0, "minecraft:overworld"));
        assertEquals(0, residualCalls.get(), "Native prefix raining=false must short-circuit before residual leaf!");

        w.setRaining(true);
        assertTrue((boolean) mh.invoke(st, w, null, 0.0, 64.0, 0.0, "minecraft:overworld"));
        assertEquals(1, residualCalls.get());

        st.lootContext = "WRONG_CTX";
        assertFalse((boolean) mh.invoke(st, w, null, 0.0, 64.0, 0.0, "minecraft:overworld"));
        assertEquals(2, residualCalls.get());

        // 4b. Whole-tree compileDecodedResidual
        PredicateBytecodeCompiler.CompiledPredicateArtifact wholeArt =
                predCompiler.compileDecodedResidual("whole_residual", compiledLeaf);
        HiddenClassLoader.verifyBytecode(wholeArt.bytecode());
        MethodHandle wholeMh = HiddenClassLoader.defineHidden(
                wholeArt.bytecode(), wholeArt.constPool(), wholeArt.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();
        st.lootContext = "VALID_LOOT_CTX";
        assertTrue((boolean) wholeMh.invoke(st, w, null, 0.0, 64.0, 0.0, "minecraft:overworld"));

        // 4c. Giant 220-term AND predicate outlined below tiny splitBudgetBytes=900 with exact RNG short-circuiting!
        PredicateBytecodeCompiler smallBudgetCompiler = new PredicateBytecodeCompiler(abi, 900);
        Expr bigPred = Expr.TRUE;
        for (int i = 0; i < 220; i++) {
            StateLoc.Score sc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#p" + i), "s", true));
            Expr term = new Expr.Binary(Expr.BinaryOp.GE, new Expr.Load(sc, ValueType.INT), Expr.Const.ofInt(i), ValueType.BOOL);
            bigPred = (i == 0) ? term : Expr.and(bigPred, term);
        }
        // Append an IMPURE_RNG check at the very end to prove exact short-circuit ordering!
        bigPred = Expr.and(bigPred, new Expr.Query(OpRegistry.PRED_RANDOM_CHANCE, List.of(Expr.Const.ofFloat(1.0f))));

        PredicateBytecodeCompiler.CompiledPredicateArtifact bigArt = smallBudgetCompiler.compile("giant_pred", bigPred);
        HiddenClassLoader.verifyBytecode(bigArt.bytecode());
        assertTrue(bigArt.methodCount() >= 3, "Giant predicate MUST outline into multiple regions, got " + bigArt.methodCount());
        for (var e : bigArt.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() <= 900, "Outlined predicate method " + e.getKey() + " exceeded 900B: " + e.getValue());
        }

        MethodHandle bigMh = HiddenClassLoader.defineHidden(
                bigArt.bytecode(), bigArt.constPool(), bigArt.entryMethodName(), smallBudgetCompiler.predicateMethodType()).entryHandle();
        MockWorld pw = new MockWorld();
        for (int i = 0; i < 220; i++) pw.setScore("#p" + i, "s", i);
        assertTrue((boolean) bigMh.invoke(new JitExecState(), pw, null, 0.0, 64.0, 0.0, "minecraft:overworld"));
        assertEquals(1L, pw.rngCallCount(), "All 220 native terms passed -> trailing RNG evaluated once");

        // Break term #5 -> MUST short-circuit before term #220 RNG!
        pw.setScore("#p5", "s", -1);
        assertFalse((boolean) bigMh.invoke(new JitExecState(), pw, null, 0.0, 64.0, 0.0, "minecraft:overworld"));
        assertEquals(1L, pw.rngCallCount(), "Outlined predicate MUST short-circuit before trailing RNG!");
    }

    // ---- 5. ADR-5 Generic Layer-2 CfgMethodOutliner across ALL oversized structures ----

    @Test
    void cfgMethodOutlinerSplitsGiantForEachIfSwitchCaseAndLiveLocalLoopUnderBudgetAndMatchesVanilla() {
        int budget = 1400;
        RuntimeAbiSpec abi = RuntimeAbiSpec.forMock();

        // 5a. Giant single ForEachEntity (150 ops inside a single `as @e[tag=bot]`)
        List<IrOp> forEachBody = new ArrayList<>();
        StateLoc.Score totalScore = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#total"), "s", true));
        for (int i = 0; i < 120; i++) {
            forEachBody.add(new IrOp.WriteState(totalScore,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(totalScore, ValueType.INT), Expr.Const.ofInt((i % 5) + 1), ValueType.INT),
                    true, i + 1));
        }
        IrFunction giantForEach = new IrFunction(
                ResourceId.parse("demo:giant_foreach"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.ForEachEntity(SelectorPlan.parse("@e[tag=bot]"), null, 1, new Region(forEachBody), 1)),
                ConstPool.EMPTY);

        // 5b. Giant single If branch (120 ops inside thenBody)
        List<IrOp> ifBody = new ArrayList<>();
        for (int i = 0; i < 120; i++) {
            StateLoc.Score sc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#if" + (i % 10)), "s", true));
            ifBody.add(new IrOp.WriteState(sc,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(sc, ValueType.INT), Expr.Const.ofInt(i + 1), ValueType.INT),
                    true, i + 1));
        }
        IrFunction giantIf = new IrFunction(
                ResourceId.parse("demo:giant_if"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.If(
                        new Expr.Binary(Expr.BinaryOp.EQ, new Expr.Load(totalScore, ValueType.INT), Expr.Const.ofInt(1), ValueType.BOOL),
                        new Region(ifBody), Region.EMPTY, true, 1)),
                ConstPool.EMPTY);

        // 5c. Giant single SwitchCase (case 1 has 120 ops!)
        IrFunction giantSwitchCase = new IrFunction(
                ResourceId.parse("demo:giant_sw_case"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Switch(
                        new Expr.Load(totalScore, ValueType.INT),
                        List.of(
                                new IrOp.SwitchCase(1, new Region(ifBody)),
                                new IrOp.SwitchCase(2, Region.of(new IrOp.WriteState(totalScore, Expr.Const.ofInt(99), true, 200)))
                        ),
                        Region.EMPTY, 1)),
                ConstPool.EMPTY);

        // 5d. Giant Loop with live IR local carried across statement boundaries & iterations!
        StateLoc.Local accLoc = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Local cntLoc = new StateLoc.Local(2, ValueType.INT);
        List<IrOp> loopOps = new ArrayList<>();
        for (int i = 0; i < 360; i++) {
            loopOps.add(new IrOp.WriteState(accLoc,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(accLoc, ValueType.INT), Expr.Const.ofInt((i % 7) + 1), ValueType.INT),
                    false, i + 2));
        }
        loopOps.add(new IrOp.WriteState(cntLoc,
                new Expr.Binary(Expr.BinaryOp.SUB, new Expr.Load(cntLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                false, 105));
        loopOps.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.GT, new Expr.Load(cntLoc, ValueType.INT), Expr.Const.ofInt(0), ValueType.BOOL),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 106)),
                Region.EMPTY, false, 106));
        IrFunction giantLiveLocalLoop = new IrFunction(
                ResourceId.parse("demo:giant_live_loop"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(accLoc, Expr.Const.ofInt(0), false, 1),
                        new IrOp.WriteState(cntLoc, Expr.Const.ofInt(4), false, 1),
                        new IrOp.Loop(new Region(loopOps), 1, true, 1),
                        new IrOp.WriteState(totalScore, new Expr.Load(accLoc, ValueType.INT), true, 110)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(giantForEach)
                .addFunction(giantIf)
                .addFunction(giantSwitchCase)
                .addFunction(giantLiveLocalLoop)
                .build();

        try (TieredJitEngine engine = new TieredJitEngine(pack, abi, IrPassPipeline.none(),
                true, budget, 1, true)) {
            for (ResourceId fnId : List.of(
                    giantForEach.id(), giantIf.id(), giantSwitchCase.id(), giantLiveLocalLoop.id())) {
                engine.compileNow(fnId);
                McfBytecodeCompiler.CompiledArtifact art = engine.compiledArtifact(fnId);
                HiddenClassLoader.verifyBytecode(art.bytecode());
                assertTrue(art.methodCount() > 1, fnId + " MUST outline into multiple methods");
                for (var e : art.methodBytecodeSizes().entrySet()) {
                    assertTrue(e.getValue() <= budget,
                            fnId + " method " + e.getKey() + " exceeded " + budget + "B: " + e.getValue()
                                    + " (all=" + art.methodBytecodeSizes() + ")");
                }

                // Differential execution against VanillaReferenceInterpreter!
                MockWorld refW = new MockWorld();
                refW.spawnEntity("minecraft:player", "P", 0, 64, 0);
                for (int b = 0; b < 4; b++) refW.spawnEntity("minecraft:armor_stand", "B" + b, b, 64, 0, "bot");
                refW.setScore("#total", "s", 1);
                MockWorld jitW = refW.deepCopy();

                new VanillaReferenceInterpreter(pack).execute(
                        fnId, refW, refW.allEntities().get(0), 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                engine.execute(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
            }
        }
    }

    // ---- 6. ADR-3 Zero-Cost JVM Exception Table SlotFlush (Single Method & Outlined CFG!) ----

    @Test
    void zeroCostExceptionTableSlotFlushPersistsPromotedSlotsOnThrownException() throws Throwable {
        OpDesc throwingOp = OpDesc.builder("test.always_throw_op", "alwaysThrow")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                // Deliberately declare score-independent effect so compiler keeps promoted slots dirty across the call!
                .effect(EffectSummary.AUDIO_VISUAL_ONLY)
                .build();

        RuntimeAbiSpec throwAbi = new RuntimeAbiSpec(
                Type.getInternalName(ThrowingActionBridge.class),
                Type.getInternalName(JitExecState.class),
                Type.getInternalName(MockWorld.class),
                Type.getInternalName(MockEntity.class),
                Type.getInternalName(NbtValue.class),
                MockWorld.class,
                MockEntity.class
        ).withDomainOwnerClasses(Map.of(
                BridgeDomain.SCORE, MockRuntimeOps.class,
                BridgeDomain.SELECTOR, MockRuntimeOps.class,
                BridgeDomain.ENTITY, MockRuntimeOps.class,
                BridgeDomain.BLOCK, MockRuntimeOps.class,
                BridgeDomain.NBT, MockRuntimeOps.class,
                BridgeDomain.COMMAND, MockRuntimeOps.class,
                BridgeDomain.PREDICATE, MockRuntimeOps.class
        ));

        StateLoc.Score aLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#a"), "s", true));
        StateLoc.Score bLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#b"), "s", true));

        // Access each slot >= 3 times so Mem2RegAndDsePass promotes BOTH #a and #b into JVM registers!
        IrFunction fn = new IrFunction(
                ResourceId.parse("demo:throw_flush"), FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(aLoc, Expr.Const.ofInt(100), false, 1),
                        new IrOp.WriteState(aLoc, new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(aLoc, ValueType.INT), Expr.Const.ofInt(11), ValueType.INT), false, 2),
                        new IrOp.WriteState(bLoc, Expr.Const.ofInt(200), false, 3),
                        new IrOp.WriteState(bLoc, new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(bLoc, ValueType.INT), Expr.Const.ofInt(22), ValueType.INT), false, 4),
                        new IrOp.Intrinsic(throwingOp, List.of(), -1, 5),
                        new IrOp.WriteState(aLoc, Expr.Const.ofInt(999), false, 6),
                        new IrOp.WriteState(bLoc, Expr.Const.ofInt(999), false, 7)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, pack);
        assertEquals(2, lowered.promotedSlots().size(), "Both #a and #b must be promoted to registers");

        // Test BOTH normal single-method compilation AND CfgMethodOutliner compilation!
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(throwAbi);
        for (McfBytecodeCompiler.CompiledArtifact art : List.of(
                compiler.compileLowered(lowered, null),
                compiler.compileOutlined(lowered, null))) {
            HiddenClassLoader.verifyBytecode(art.bytecode());
            MethodHandle mh = HiddenClassLoader.defineHidden(
                    art.bytecode(), art.constPool(), art.entryMethodName(), throwAbi.plainMethodType()).entryHandle();

            MockWorld w = new MockWorld();
            w.setScore("#a", "s", 0);
            w.setScore("#b", "s", 0);
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> mh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld"));
            assertEquals("injected mid-function boom", ex.getMessage());
            assertEquals(111, w.getScore("#a", "s"), "Dirty promoted slot #a MUST be flushed on exception unwind!");
            assertEquals(222, w.getScore("#b", "s"), "Dirty promoted slot #b MUST be flushed on exception unwind!");
        }
    }

    // ---- 7. ADR-3 Safe Stack-Depth Trampoline Guard on Non-Tail Recursion ----

    @Test
    void safeStackDepthGuardTrampolinesDeepMutualRecursionAndRestoresDepthOnException() {
        // Mutual non-tail recursion: ping -> pong -> ping -> ... with work AFTER the recursive call
        // so TailRecToLoop cannot eliminate it!
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("d")
                .function("demo:ping", """
                        scoreboard players add #depth d 1
                        execute if score #depth d matches ..24 run function demo:pong
                        scoreboard players add #unwind d 1
                        """)
                .function("demo:pong", """
                        scoreboard players add #depth d 1
                        execute if score #depth d matches ..24 run function demo:ping
                        scoreboard players add #unwind d 1
                        """)
                .build();

        ResourceId pingId = ResourceId.parse("demo:ping");
        ResourceId pongId = ResourceId.parse("demo:pong");

        MockWorld refW = new MockWorld();
        refW.spawnEntity("minecraft:player", "P", 0, 64, 0);
        new VanillaReferenceInterpreter(pack).execute(
                pingId, refW, refW.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        try (TieredJitEngine engine = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(pingId);
            engine.compileNow(pongId);
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(pingId).bytecode());
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(pongId).bytecode());

            // Configure safeStackDepth = 6 and observe exact trampoline invocation via executionContext hook!
            AtomicInteger trampolineHits = new AtomicInteger(0);
            AtomicInteger maxObservedDepth = new AtomicInteger(0);
            MockWorld jitW = new MockWorld();
            MockEntity p = jitW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = new JitExecState();
            st.safeStackDepth = 6;
            st.executionContext = (MockRuntimeOps.HeapQueueHandler) (s, target, lvl, exec, x, y, z, yaw, pitch, flags, dim, ma) -> {
                trampolineHits.incrementAndGet();
                maxObservedDepth.accumulateAndGet(s.callDepth, Math::max);
                assertTrue(s.callDepth >= s.safeStackDepth, "Trampoline must trigger only at callDepth >= safeStackDepth");
                // Delegate to default MockRuntimeOps fallback (temporarily clearing executionContext)
                Object savedCtx = s.executionContext;
                s.executionContext = null;
                try {
                    MockRuntimeOps.invokeHeapQueueFallback(s, target, lvl, exec, x, y, z, yaw, pitch, flags, dim, ma);
                } finally {
                    s.executionContext = savedCtx;
                }
            };

            engine.execute(pingId, st, jitW, p, 0, 64, 0, 0, 0);

            assertEquals(1, trampolineHits.get(), "Deep recursion past safeStackDepth=6 MUST trampoline once to heap queue!");
            assertEquals(6, maxObservedDepth.get(), "JVM callDepth must be capped at safeStackDepth=6!");
            assertEquals(0, st.callDepth, "callDepth MUST return to 0 after normal completion!");
            refW.assertEquivalentTo(jitW);
            assertEquals(25, jitW.getScore("#depth", "d"));
            assertEquals(25, jitW.getScore("#unwind", "d"));

            // Also test exception unwind restores callDepth to 0!
            JitExecState errSt = new JitExecState();
            errSt.safeStackDepth = 4;
            errSt.executionContext = (MockRuntimeOps.HeapQueueHandler) (s, t, l, e, x, y, z, yaw, pitch, fl, d, ma) -> {
                throw new IllegalStateException("trampoline_fail");
            };
            MockWorld errW = new MockWorld();
            MockEntity ep = errW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            RuntimeException wrapped = assertThrows(RuntimeException.class,
                    () -> engine.execute(pingId, errSt, errW, ep, 0, 64, 0, 0, 0));
            assertEquals("trampoline_fail", wrapped.getCause().getMessage());
            assertEquals(0, errSt.callDepth, "callDepth MUST unwind back to 0 even when callee throws!");
        }
    }

    // ---- 8. stripSyntheticLoopQuota checks real loop header block (NOT exit block blocks.get(1)) ----

    @Test
    void stripSyntheticLoopQuotaTargetsRealLoopHeaderBlockNotExitBlock() {
        StateLoc.Score counter = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#c"), "s", true));
        IrOp.Loop loop = new IrOp.Loop(
                Region.of(
                        new IrOp.WriteState(counter, Expr.Const.ofInt(1), false, 1),
                        new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 2)),
                7, true, 1);
        IrFunction fn = new IrFunction(ResourceId.parse("demo:strip_hdr"), FunctionKind.PLAIN, List.of(),
                Region.of(loop), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(false).lower(fn, pack);

        // Verify block 1 is indeed exitBlockId and real header is block 2 with a non-strict QuotaCheck!
        assertEquals(1, lowered.exitBlockId());
        long headerQuotasBefore = lowered.blocks().get(2).instructions().stream()
                .filter(i -> i instanceof com.mcfjit.ir.lower.LoweredInst.QuotaCheck qc && !qc.strictOnly())
                .count();
        assertEquals(1, headerQuotasBefore, "Expected 1 non-strict QuotaCheck on real loop header block 2");

        // Compile via split loop path (triggering stripSyntheticLoopQuota) and verify non-strict quota is NOT double-charged!
        List<IrOp> bigLoopBody = new ArrayList<>();
        for (int i = 0; i < 60; i++) {
            bigLoopBody.add(new IrOp.WriteState(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#s" + i), "s", true)),
                    Expr.Const.ofInt(i), true, i + 1));
        }
        bigLoopBody.add(new IrOp.If(Expr.TRUE,
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 70)),
                Region.EMPTY, false, 70));
        IrFunction splitLoopFn = new IrFunction(ResourceId.parse("demo:split_loop_quota"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Loop(new Region(bigLoopBody), 5, true, 1)), ConstPool.EMPTY);
        IrPack splitPack = IrPack.builder().dummyObjective("s").addFunction(splitLoopFn).build();
        try (TieredJitEngine engine = new TieredJitEngine(splitPack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.none(), false, 600, 1, true)) {
            engine.compileNow(splitLoopFn.id());
            MockWorld w = new MockWorld();
            JitExecState st = new JitExecState();
            st.reset(100, 100, false); // fast-mode quota: 1 loop iter charges 5 (NOT 5 + 1 = 6!)
            engine.execute(splitLoopFn.id(), st, w, null, 0, 64, 0, 0, 0);
            assertEquals(95, st.remainingQuota,
                    "Synthetic wrapper loop QuotaCheck MUST be stripped from real header block (debit exactly 5, not 6!)");
        }
    }
}
