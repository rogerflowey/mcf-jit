package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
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
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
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
        public static long getNamedScorePacked(MockWorld level, String h, String o) { return MockRuntimeOps.getNamedScorePacked(level, h, o); }
        public static void setNamedScore(MockWorld level, String h, String o, int v) {
            SET_NAMED_CALLS.incrementAndGet();
            MockRuntimeOps.setNamedScore(level, h, o, v);
        }
        public static boolean setNamedScoreChecked(MockWorld level, String h, String o, int v) { return MockRuntimeOps.setNamedScoreChecked(level, h, o, v); }
        public static void ensureNamedScorePresent(MockWorld level, String h, String o) { MockRuntimeOps.ensureNamedScorePresent(level, h, o); }
        public static int resetNamedScore(MockWorld level, String h, String o) { return MockRuntimeOps.resetNamedScore(level, h, o); }
        public static boolean hasNamedScoreSlot(MockWorld level, Object ref) { return MockRuntimeOps.hasNamedScoreSlot(level, ref); }
        public static int getNamedScoreSlot(MockWorld level, Object ref) { return MockRuntimeOps.getNamedScoreSlot(level, ref); }
        public static long getNamedScorePackedSlot(MockWorld level, Object ref) { return MockRuntimeOps.getNamedScorePackedSlot(level, ref); }
        public static void setNamedScoreSlot(MockWorld level, Object ref, int v) {
            SET_NAMED_CALLS.incrementAndGet();
            MockRuntimeOps.setNamedScoreSlot(level, ref, v);
        }
        public static boolean setNamedScoreCheckedSlot(MockWorld level, Object ref, int v) { return MockRuntimeOps.setNamedScoreCheckedSlot(level, ref, v); }
        public static void ensureNamedScorePresentSlot(MockWorld level, Object ref) { MockRuntimeOps.ensureNamedScorePresentSlot(level, ref); }
        public static int resetNamedScoreSlot(MockWorld level, Object ref) { return MockRuntimeOps.resetNamedScoreSlot(level, ref); }
        public static int enableNamedTrigger(MockWorld level, String h, String o) { return MockRuntimeOps.enableNamedTrigger(level, h, o); }
        public static boolean hasEntityScore(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.hasEntityScore(level, e, o); }
        public static int getEntityScore(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.getEntityScore(level, e, o); }
        public static void setEntityScore(MockWorld level, MockEntity e, String o, int v) { MockRuntimeOps.setEntityScore(level, e, o, v); }
        public static boolean setEntityScoreChecked(MockWorld level, MockEntity e, String o, int v) { return MockRuntimeOps.setEntityScoreChecked(level, e, o, v); }
        public static void ensureEntityScorePresent(MockWorld level, MockEntity e, String o) { MockRuntimeOps.ensureEntityScorePresent(level, e, o); }
        public static int resetEntityScore(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.resetEntityScore(level, e, o); }
        public static int enableEntityTrigger(MockWorld level, MockEntity e, String o) { return MockRuntimeOps.enableEntityTrigger(level, e, o); }
        public static boolean hasSelectedScore(MockWorld level, MockEntity e, double x, double y, double z, Object sel, String o) {
            return MockRuntimeOps.hasSelectedScore(level, e, x, y, z, sel, o);
        }
        public static int getSelectedScore(MockWorld level, MockEntity e, double x, double y, double z, Object sel, String o) {
            return MockRuntimeOps.getSelectedScore(level, e, x, y, z, sel, o);
        }
        public static int checkScoreMatches(MockWorld level, MockEntity e, double x, double y, double z, Object h, String o, Object r) {
            return MockRuntimeOps.checkScoreMatches(level, e, x, y, z, h, o, r);
        }
        public static int checkScoreCompare(MockWorld level, MockEntity e, double x, double y, double z, Object lh, String lo, int cmp, Object rh, String ro) {
            return MockRuntimeOps.checkScoreCompare(level, e, x, y, z, lh, lo, cmp, rh, ro);
        }
        public static boolean isObjectiveWritable(MockWorld level, String o) { return MockRuntimeOps.isObjectiveWritable(level, o); }
        public static boolean hasEntityScoreSlot(MockWorld level, MockEntity e, Object o) { return MockRuntimeOps.hasEntityScoreSlot(level, e, o); }
        public static int getEntityScoreSlot(MockWorld level, MockEntity e, Object o) { return MockRuntimeOps.getEntityScoreSlot(level, e, o); }
        public static void setEntityScoreSlot(MockWorld level, MockEntity e, Object o, int v) { MockRuntimeOps.setEntityScoreSlot(level, e, o, v); }
        public static boolean setEntityScoreCheckedSlot(MockWorld level, MockEntity e, Object o, int v) { return MockRuntimeOps.setEntityScoreCheckedSlot(level, e, o, v); }
        public static void addEntityScoreSlot(MockWorld level, MockEntity e, Object o, int d) { MockRuntimeOps.addEntityScoreSlot(level, e, o, d); }
        public static long addEntityScoreCheckedSlot(MockWorld level, MockEntity e, Object o, int d) { return MockRuntimeOps.addEntityScoreCheckedSlot(level, e, o, d); }
        public static void ensureEntityScorePresentSlot(MockWorld level, MockEntity e, Object o) { MockRuntimeOps.ensureEntityScorePresentSlot(level, e, o); }
        public static int resetEntityScoreSlot(MockWorld level, MockEntity e, Object o) { return MockRuntimeOps.resetEntityScoreSlot(level, e, o); }
        public static int enableEntityTriggerSlot(MockWorld level, MockEntity e, Object o) { return MockRuntimeOps.enableEntityTriggerSlot(level, e, o); }
        public static boolean hasSelectedScoreSlot(MockWorld level, MockEntity e, double x, double y, double z, Object sel, Object o) {
            return MockRuntimeOps.hasSelectedScoreSlot(level, e, x, y, z, sel, o);
        }
        public static int getSelectedScoreSlot(MockWorld level, MockEntity e, double x, double y, double z, Object sel, Object o) {
            return MockRuntimeOps.getSelectedScoreSlot(level, e, x, y, z, sel, o);
        }
        public static boolean isObjectiveWritableSlot(MockWorld level, Object o) { return MockRuntimeOps.isObjectiveWritableSlot(level, o); }
        public static int checkScoreMatchesSlot(MockWorld level, MockEntity e, double x, double y, double z, Object h, Object o, Object r) {
            return MockRuntimeOps.checkScoreMatchesSlot(level, e, x, y, z, h, o, r);
        }
        public static int checkScoreCompareSlot(MockWorld level, MockEntity e, double x, double y, double z, Object lh, Object lo, int cmp, Object rh, Object ro) {
            return MockRuntimeOps.checkScoreCompareSlot(level, e, x, y, z, lh, lo, cmp, rh, ro);
        }
        public static int beginShadowSpill(JitExecState s, MockWorld l, Object meta, long dirtyF, long present) {
            return MockRuntimeOps.beginShadowSpill(s, l, meta, dirtyF, present);
        }
        public static boolean endShadowSpill(JitExecState s, MockWorld l, int seqBefore, int base) {
            return MockRuntimeOps.endShadowSpill(s, l, seqBefore, base);
        }
        public static void scoreOpComplex(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z,
                                          Object d, int op, Object rhs, Object[] ma, Object pn) {
            MockRuntimeOps.scoreOpComplex(s, l, e, x, y, z, d, op, rhs, ma, pn);
        }
        public static void scoreResetAll(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z,
                                         Object h, String o, Object[] ma, Object pn) {
            MockRuntimeOps.scoreResetAll(s, l, e, x, y, z, h, o, ma, pn);
        }
        public static Object resolveObjective(MockWorld l, String o) { return MockRuntimeOps.resolveObjective(l, o); }
        public static Object resolveScoreHolder(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z, Object h) {
            return MockRuntimeOps.resolveScoreHolder(s, l, e, x, y, z, h);
        }
        public static int scoreGetDyn(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o) {
            return MockRuntimeOps.scoreGetDyn(s, l, e, x, y, z, h, o);
        }
        public static void scoreMutateDyn(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o, int op, int v) {
            MockRuntimeOps.scoreMutateDyn(s, l, e, x, y, z, h, o, op, v);
        }
        public static void scoreOpDyn(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z, Object dh, Object dObj, int op, Object sh, Object sObj) {
            MockRuntimeOps.scoreOpDyn(s, l, e, x, y, z, dh, dObj, op, sh, sObj);
        }
        public static int scoreMatchesDyn(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z, Object h, Object o, Object r) {
            return MockRuntimeOps.scoreMatchesDyn(s, l, e, x, y, z, h, o, r);
        }
        public static int scoreCompareDyn(JitExecState s, MockWorld l, MockEntity e, double x, double y, double z, Object lh, Object lo, int cmp, Object rh, Object ro) {
            return MockRuntimeOps.scoreCompareDyn(s, l, e, x, y, z, lh, lo, cmp, rh, ro);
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

    /** Spy predicate bridge for verifying dim liveness across outlined residual predicate regions. */
    public static final class DimCapturingPredBridge {
        public static final AtomicReference<String> LAST_DIM = new AtomicReference<>();

        public static boolean evalDecodedPredicate(
                JitExecState state, MockWorld level, MockEntity exec,
                double x, double y, double z, Object compiledCondition
        ) {
            String dim = level != null ? level.dimensionId() : null;
            LAST_DIM.set(dim);
            return "minecraft:the_nether".equals(dim);
        }
    }

    /** Dummy callee method for BranchIfCalleeReturned regression tests. */
    public static void noopCallee(
            JitExecState s, MockWorld l, MockEntity e,
            double x, double y, double z, float yaw, float pitch, int flags
    ) {
        // Deliberately does NOT set state.hasReturned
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
        st.cachedChunkLevel = new Object();
        st.cachedBlockChunkSection = new Object();
        st.cachedSecX = 5;
        st.cachedCss = new Object();
        st.cachedCssLevel = new Object();
        st.cachedCssExec = new Object();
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
        assertNull(st.cachedBlockChunkSection);
        assertNull(st.cachedCss);
        assertNull(st.cachedCssLevel);
        assertNull(st.cachedCssExec);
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
        RuntimeAbiSpec mockAbi = MockRuntimeOps.abiSpec();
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
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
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
        assertTrue((boolean) pmh.invoke(new JitExecState(), new MockWorld(), null, 0.0, 64.0, 0.0));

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
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();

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
        assertFalse((boolean) mh.invoke(st, w, null, 0.0, 64.0, 0.0));
        assertEquals(0, residualCalls.get(), "Native prefix raining=false must short-circuit before residual leaf!");

        w.setRaining(true);
        assertTrue((boolean) mh.invoke(st, w, null, 0.0, 64.0, 0.0));
        assertEquals(1, residualCalls.get());

        st.lootContext = "WRONG_CTX";
        assertFalse((boolean) mh.invoke(st, w, null, 0.0, 64.0, 0.0));
        assertEquals(2, residualCalls.get());

        // 4b. Whole-tree compileDecodedResidual
        PredicateBytecodeCompiler.CompiledPredicateArtifact wholeArt =
                predCompiler.compileDecodedResidual("whole_residual", compiledLeaf);
        HiddenClassLoader.verifyBytecode(wholeArt.bytecode());
        MethodHandle wholeMh = HiddenClassLoader.defineHidden(
                wholeArt.bytecode(), wholeArt.constPool(), wholeArt.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();
        st.lootContext = "VALID_LOOT_CTX";
        assertTrue((boolean) wholeMh.invoke(st, w, null, 0.0, 64.0, 0.0));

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
        assertTrue((boolean) bigMh.invoke(new JitExecState(), pw, null, 0.0, 64.0, 0.0));
        assertEquals(1L, pw.rngCallCount(), "All 220 native terms passed -> trailing RNG evaluated once");

        // Break term #5 -> MUST short-circuit before term #220 RNG!
        pw.setScore("#p5", "s", -1);
        assertFalse((boolean) bigMh.invoke(new JitExecState(), pw, null, 0.0, 64.0, 0.0));
        assertEquals(1L, pw.rngCallCount(), "Outlined predicate MUST short-circuit before trailing RNG!");
    }

    // ---- 5. ADR-5 Generic Layer-2 CfgMethodOutliner across ALL oversized structures ----

    @Test
    void cfgMethodOutlinerSplitsGiantForEachIfSwitchCaseAndLiveLocalLoopUnderBudgetAndMatchesVanilla() {
        int budget = 1400;
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();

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

    // ---- 6. Normal-Path SlotFlush Before Observable External Calls & Zero Exception-Table Bloat ----

    @Test
    void promotedSlotsFlushBeforeObservableCallWithZeroTryCatchBloat() throws Throwable {
        OpDesc observableOp = OpDesc.builder("test.always_throw_observable_op", "alwaysThrow")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                // Observable external action triggers normal-path SlotFlush prior to invocation (no try/catch wrapper!).
                .effect(EffectSummary.OPAQUE_BARRIER)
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
                        new IrOp.Intrinsic(observableOp, List.of(), -1, 5),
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
            int[] tcCount = new int[1];
            int[] checkedTcCount = new int[1];
            new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    boolean isCheckedEntry = HiddenClassLoader.CHECKED_ENTRY_NAME.equals(name);
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                            if (isCheckedEntry) {
                                checkedTcCount[0]++;
                            } else {
                                tcCount[0]++;
                            }
                        }
                    };
                }
            }, 0);
            assertEquals(0, tcCount[0], "Compiled bytecode MUST emit zero method-wide try/catch handlers outside $runChecked!");
            assertEquals(1, checkedTcCount[0], "$runChecked bridge MUST emit exactly one try/catch(Throwable) handler!");

            MethodHandle mh = HiddenClassLoader.defineHidden(
                    art.bytecode(), art.constPool(), art.entryMethodName(), throwAbi.plainMethodType()).entryHandle();

            MockWorld w = new MockWorld();
            w.setScore("#a", "s", 0);
            w.setScore("#b", "s", 0);
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> mh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0));
            assertEquals("injected mid-function boom", ex.getMessage());
            assertEquals(111, w.getScore("#a", "s"), "Normal-path SlotFlush MUST persist #a before observable external call!");
            assertEquals(222, w.getScore("#b", "s"), "Normal-path SlotFlush MUST persist #b before observable external call!");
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

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(pingId);
            engine.compileNow(pongId);
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(pingId).bytecode());
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(pongId).bytecode());

            // Verify ZERO per-callsite try/catch handlers are emitted in ping/pong!
            for (ResourceId rid : List.of(pingId, pongId)) {
                int[] callSiteTryCatch = new int[1];
                int[] checkedTryCatch = new int[1];
                new ClassReader(engine.compiledArtifact(rid).bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
                    @Override
                    public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                        boolean isCheckedEntry = HiddenClassLoader.CHECKED_ENTRY_NAME.equals(name);
                        return new MethodVisitor(Opcodes.ASM9) {
                            @Override
                            public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                                if (isCheckedEntry) {
                                    checkedTryCatch[0]++;
                                } else {
                                    callSiteTryCatch[0]++;
                                }
                            }
                        };
                    }
                }, 0);
                assertEquals(0, callSiteTryCatch[0], rid + " MUST NOT emit per-callsite try/catch handlers outside $runChecked!");
                assertEquals(1, checkedTryCatch[0], rid + " $runChecked bridge MUST emit exactly one try/catch(Throwable) handler!");
            }

            // Configure safeStackDepth = 6 and observe exact trampoline invocation via executionContext hook!
            AtomicInteger trampolineHits = new AtomicInteger(0);
            AtomicInteger maxObservedDepth = new AtomicInteger(0);
            MockWorld jitW = new MockWorld();
            MockEntity p = jitW.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = new JitExecState();
            st.safeStackDepth = 6;
            st.executionContext = (MockRuntimeOps.HeapQueueHandler) (s, target, lvl, exec, x, y, z, yaw, pitch, flags, ma) -> {
                trampolineHits.incrementAndGet();
                maxObservedDepth.accumulateAndGet(s.callDepth, Math::max);
                assertTrue(s.callDepth >= s.safeStackDepth, "Trampoline must trigger only at callDepth >= safeStackDepth");
                // Delegate to default MockRuntimeOps fallback (temporarily clearing executionContext)
                Object savedCtx = s.executionContext;
                s.executionContext = null;
                try {
                    MockRuntimeOps.invokeHeapQueueFallback(s, target, lvl, exec, x, y, z, yaw, pitch, flags, ma);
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
            errSt.executionContext = (MockRuntimeOps.HeapQueueHandler) (s, t, l, e, x, y, z, yaw, pitch, fl, ma) -> {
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
        try (TieredJitEngine engine = new TieredJitEngine(splitPack, MockRuntimeOps.abiSpec(),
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

    // ---- 9. P0-1: Split Switch & Split Loop with enableLayer2Opt = true ----

    @Test
    void splitSwitchAndSplitLoopWorkCorrectlyWithLayer2OptEnabled() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        SemanticToCfgLowerer l2Lowerer = new SemanticToCfgLowerer(true, true, true);
        McfBytecodeCompiler tightCompiler = new McfBytecodeCompiler(abi, 600);

        // 9a. Oversized Switch with gaps + default body, compiled with enableLayer2Opt = true
        StateLoc.Score keyLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#key"), "s", true));
        StateLoc.Score outLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#out"), "s", true));
        List<IrOp.SwitchCase> cases = new ArrayList<>();
        for (int k = 0; k < 60; k++) {
            int key = k * 2; // even keys 0..118, odd keys hit default
            cases.add(new IrOp.SwitchCase(key, Region.of(
                    new IrOp.WriteState(outLoc, Expr.Const.ofInt(key + 1000), true, k + 2))));
        }
        IrFunction swFn = new IrFunction(
                ResourceId.parse("demo:split_sw_l2"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Switch(
                        new Expr.Load(keyLoc, ValueType.INT),
                        cases,
                        Region.of(new IrOp.WriteState(outLoc, Expr.Const.ofInt(-77), true, 100)),
                        1)),
                ConstPool.EMPTY);
        IrPack swPack = IrPack.builder().dummyObjective("s").addFunction(swFn).build();
        EffectAnalyzer swEffects = new EffectAnalyzer(swPack);
        ContextLivenessAnalysis swLiveness = new ContextLivenessAnalysis(swPack, swEffects);
        McfBytecodeCompiler.CompiledArtifact swArt = tightCompiler.compileFunction(
                swFn, swPack, l2Lowerer, swEffects, swLiveness, null);
        HiddenClassLoader.verifyBytecode(swArt.bytecode());
        assertTrue(swArt.methodCount() >= 3, "Expected split switch buckets, got " + swArt.methodCount());
        MethodHandle swMh = HiddenClassLoader.defineHidden(
                swArt.bytecode(), swArt.constPool(), swArt.entryMethodName(), abi.plainMethodType()).entryHandle();

        for (int k : new int[]{0, 14, 58, 118}) {
            MockWorld w = new MockWorld();
            w.setScore("#key", "s", k);
            swMh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
            assertEquals(k + 1000, w.getScore("#out", "s"),
                    "Split Switch with enableLayer2Opt=true MUST preserve matchedLoc and NOT fall into default for key=" + k);
        }
        for (int gap : new int[]{-1, 1, 59, 119, 500}) {
            MockWorld w = new MockWorld();
            w.setScore("#key", "s", gap);
            swMh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
            assertEquals(-77, w.getScore("#out", "s"), "Gap key " + gap + " must run default arm");
        }

        // 9b. Oversized Split Loop with continue/break + trailing Ctx write (materializeCtxOnExit=true) + enableLayer2Opt=true
        StateLoc.Score iterLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#iter"), "s", true));
        StateLoc.Score xCopyLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#x_final"), "s", true));
        List<IrOp> loopBody = new ArrayList<>();
        // Segment 1 (straight-line, modifies Ctx X at end -> materializeOnExit=true!)
        for (int i = 0; i < 40; i++) {
            StateLoc.Score tmp = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#t" + (i % 8)), "s", true));
            loopBody.add(new IrOp.WriteState(tmp,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(tmp, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                    false, i + 2));
        }
        loopBody.add(new IrOp.WriteState(StateLoc.CTX_X,
                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), Expr.Const.ofDouble(10.0), ValueType.DOUBLE),
                false, 50));
        // Control step (uses ctrlLoc -> returnIntIrLocal!)
        loopBody.add(new IrOp.WriteState(iterLoc,
                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                false, 51));
        loopBody.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(4), ValueType.BOOL),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 52)),
                Region.of(
                        new IrOp.WriteState(xCopyLoc, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), false, 53),
                        new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 54)),
                false, 52));
        IrFunction loopFn = new IrFunction(
                ResourceId.parse("demo:split_loop_l2"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Loop(new Region(loopBody), 1, true, 1)),
                ConstPool.EMPTY);
        IrPack loopPack = IrPack.builder().dummyObjective("s").addFunction(loopFn).build();
        EffectAnalyzer lpEffects = new EffectAnalyzer(loopPack);
        ContextLivenessAnalysis lpLiveness = new ContextLivenessAnalysis(loopPack, lpEffects);
        McfBytecodeCompiler.CompiledArtifact loopArt = tightCompiler.compileFunction(
                loopFn, loopPack, l2Lowerer, lpEffects, lpLiveness, null);
        HiddenClassLoader.verifyBytecode(loopArt.bytecode());
        assertTrue(loopArt.methodCount() >= 3, "Expected split loop helpers, got " + loopArt.methodCount());
        MethodHandle loopMh = HiddenClassLoader.defineHidden(
                loopArt.bytecode(), loopArt.constPool(), loopArt.entryMethodName(), abi.plainMethodType()).entryHandle();

        MockWorld refW = new MockWorld();
        MockWorld jitW = new MockWorld();
        new VanillaReferenceInterpreter(loopPack).execute(
                loopFn.id(), refW, null, 5.0, 64.0, 0.0, 0f, 0f, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        loopMh.invoke(new JitExecState(), jitW, null, 5.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals(4, jitW.getScore("#iter", "s"), "ctrlLoc continue/break must survive enableLayer2Opt=true");
        assertEquals(45, jitW.getScore("#x_final", "s"), "Trailing Ctx write (5 + 4*10 = 45) must survive materializeOnExit with enableLayer2Opt=true");
        refW.assertEquivalentTo(jitW);
    }

    // ---- 10. P0-2: emitExprAsBool breaks mutual recursion on MacroArg, Load(Score), Binary, Unary, LocalDir ----

    @Test
    void emitExprAsBoolHandlesMacroArgLoadScoreAndNonBranchingExprsWithoutRecursion() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        StateLoc.Score scoreCond = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#flag"), "s", true));
        StateLoc.Score hitCount = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#hits"), "s", true));

        IrFunction fn = new IrFunction(
                ResourceId.parse("demo:bool_nonbranch"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("b", MacroParamSchema.MacroParamType.ANY),
                        new MacroParamSchema("n", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        // 1. MacroArg(BOOL) directly as If condition
                        new IrOp.If(new Expr.MacroArg("b", ValueType.BOOL),
                                Region.of(new IrOp.WriteState(hitCount,
                                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(hitCount, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                        false, 1)),
                                Region.EMPTY, false, 1),
                        // 2. MacroArg(INT) directly as If condition
                        new IrOp.If(new Expr.MacroArg("n", ValueType.INT),
                                Region.of(new IrOp.WriteState(hitCount,
                                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(hitCount, ValueType.INT), Expr.Const.ofInt(2), ValueType.INT),
                                        false, 2)),
                                Region.EMPTY, false, 2),
                        // 3. Load(Score) directly as If condition
                        new IrOp.If(new Expr.Load(scoreCond, ValueType.INT),
                                Region.of(new IrOp.WriteState(hitCount,
                                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(hitCount, ValueType.INT), Expr.Const.ofInt(4), ValueType.INT),
                                        false, 3)),
                                Region.EMPTY, false, 3),
                        // 4. Non-logical arithmetic Binary(ADD) directly as EntityTag boolean value (emitExprAsBool)
                        new IrOp.WriteState(new StateLoc.EntityTag(EntityRef.SELF, "arith_true"),
                                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(scoreCond, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                false, 4),
                        // 5. Non-boolean Unary(NEG) directly as If condition
                        new IrOp.If(new Expr.Unary(Expr.UnaryOp.NEG, new Expr.Load(scoreCond, ValueType.INT), ValueType.INT),
                                Region.of(new IrOp.WriteState(hitCount,
                                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(hitCount, ValueType.INT), Expr.Const.ofInt(8), ValueType.INT),
                                        false, 5)),
                                Region.EMPTY, false, 5)),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lf = new SemanticToCfgLowerer(false, true, false).lower(fn, pack);
        McfBytecodeCompiler.CompiledArtifact art = new McfBytecodeCompiler(abi).compileLowered(lf, null);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.macroMethodType()).entryHandle();

        MockWorld w1 = new MockWorld();
        MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w1.setScore("#flag", "s", 3);
        mh.invoke(new JitExecState(), w1, p1, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{true, 5});
        assertEquals(1 + 2 + 4 + 8, w1.getScore("#hits", "s"));
        assertTrue(p1.hasTag("arith_true"));

        MockWorld w2 = new MockWorld();
        MockEntity p2 = w2.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w2.setScore("#flag", "s", 0);
        mh.invoke(new JitExecState(), w2, p2, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{false, 0});
        assertEquals(0, w2.getScore("#hits", "s"));
        assertTrue(p2.hasTag("arith_true"), "0 + 1 == 1 is truthy");
    }

    // ---- 11. P0-6 (Auditor 3): emitCondCountOntoStack preserves multi-match count after CfgGvnCsePass ----

    @Test
    void emitCondCountOntoStackPreservesMultiMatchCountAfterGvnCseAndUnloadedAbort() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:cse_counts", """
                        execute store result score #c1 s if entity @e[tag=mob]
                        execute store result score #c2 s if entity @e[tag=mob]
                        execute if data block 1000 64 1000 Foo run scoreboard players set #u_if s 1
                        execute unless data block 1000 64 1000 Foo run scoreboard players set #u_unless s 1
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("demo:cse_counts");
        IrFunction fn = pack.function(fnId);
        LoweredFunction lf = new SemanticToCfgLowerer(true, true, true).lower(fn, pack);
        McfBytecodeCompiler.CompiledArtifact art = new McfBytecodeCompiler(abi).compileLowered(lf, null);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();

        MockWorld w = new MockWorld();
        w.setChunkLoaded(1000 >> 4, 1000 >> 4, false);
        for (int i = 0; i < 5; i++) w.spawnEntity("minecraft:armor_stand", "M" + i, i, 64, 0, "mob");
        mh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals(5, w.getScore("#c1", "s"), "First entity count MUST be 5 (never clamped to 1)");
        assertEquals(5, w.getScore("#c2", "s"), "GVN/CSE-reused Local(INT) count MUST be 5 (never clamped to 1!)");
        assertEquals(0, w.getScore("#u_if", "s"), "GVN/CSE-reused unloaded tri-state -1 MUST abort execute if");
        assertEquals(0, w.getScore("#u_unless", "s"), "GVN/CSE-reused unloaded tri-state -1 MUST abort execute unless");
    }

    // ---- 12. P0-3: CfgMethodOutliner exception preserves dirty promoted slot overwritten after throw ----

    @Test
    void cfgMethodOutlinerExceptionPreservesDirtyPromotedSlotOverwrittenAfterThrowInLaterRegion() throws Throwable {
        OpDesc throwingOp = OpDesc.builder("test.always_throw_p03", "alwaysThrow")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                .effect(EffectSummary.OPAQUE_BARRIER)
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
        List<IrOp> ops = new ArrayList<>();
        // Region 0: dirty #a = 111 and #b = 222 (each referenced >= 3 times so both are promoted!)
        ops.add(new IrOp.WriteState(aLoc, Expr.Const.ofInt(100), false, 1));
        ops.add(new IrOp.WriteState(aLoc, new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(aLoc, ValueType.INT), Expr.Const.ofInt(11), ValueType.INT), false, 2));
        ops.add(new IrOp.WriteState(bLoc, Expr.Const.ofInt(200), false, 3));
        ops.add(new IrOp.WriteState(bLoc, new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(bLoc, ValueType.INT), Expr.Const.ofInt(22), ValueType.INT), false, 4));
        // Filler ops to force CfgMethodOutliner to split BEFORE the throwing block!
        for (int i = 0; i < 40; i++) {
            StateLoc.Score pad = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#pad" + i), "s", true));
            ops.add(new IrOp.WriteState(pad, Expr.Const.ofInt(i), false, 10 + i));
        }
        // Later region: throws FIRST, then unconditionally overwrites #a = 999 (so #a is NOT live-in at this region!)
        ops.add(new IrOp.Intrinsic(throwingOp, List.of(), -1, 60));
        ops.add(new IrOp.WriteState(aLoc, Expr.Const.ofInt(999), false, 61));

        IrFunction fn = new IrFunction(ResourceId.parse("demo:outliner_p03_flush"), FunctionKind.PLAIN, List.of(),
                new Region(ops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, false).lower(fn, pack);
        assertEquals(2, lowered.promotedSlots().size());

        McfBytecodeCompiler.CompiledArtifact art = new McfBytecodeCompiler(throwAbi, 500).compileOutlined(lowered, null);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(art.methodCount() >= 4, "Must outline into multiple regions, got " + art.methodCount());

        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), throwAbi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        w.setScore("#a", "s", 0);
        w.setScore("#b", "s", 0);
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> mh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0));
        assertEquals("injected mid-function boom", ex.getMessage());
        assertEquals(111, w.getScore("#a", "s"), "Dirty #a from Region 0 MUST be flushed via normal-path SlotFlush before observable call!");
        assertEquals(222, w.getScore("#b", "s"), "Dirty #b from Region 0 MUST be flushed via normal-path SlotFlush before observable call!");
    }

    // ---- 13. P0-4 & P0-8 (Auditor 3): Outlined non-prop loop opaque return + LICM preheader ----

    @Test
    void outlinedNonPropLoopOpaqueReturnAndLicmPreheaderTrapReturnCorrectly() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        StateLoc.Score iterLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#iter"), "s", true));
        StateLoc.Score afterLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#after"), "s", true));
        IrOp.Intrinsic macroRetLine = new IrOp.Intrinsic(
                OpRegistry.MACRO_TEMPLATE_LINE,
                List.of(Expr.Const.ofString("return $(v)"),
                        new Expr.Const(List.of("v"), ValueType.OBJECT),
                        new Expr.Const(EffectSummary.OPAQUE_BARRIER, ValueType.OBJECT)),
                -1, 40);

        // 13a. Outlined non-prop loop where LoopMarkIter and MACRO_TEMPLATE_LINE land in DIFFERENT regions (P0-4)
        List<IrOp> body = new ArrayList<>();
        for (int i = 0; i < 35; i++) {
            StateLoc.Score pad = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#p" + i), "s", true));
            body.add(new IrOp.WriteState(pad, Expr.Const.ofInt(i), false, i + 2));
        }
        body.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.EQ, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.BOOL),
                Region.of(macroRetLine),
                Region.EMPTY, false, 40));
        body.add(new IrOp.WriteState(iterLoc,
                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                false, 41));
        body.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(3), ValueType.BOOL),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 42)),
                Region.EMPTY, false, 42));

        IrFunction outlinedLoopFn = new IrFunction(
                ResourceId.parse("demo:outlined_nonprop"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("v", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        new IrOp.WriteState(iterLoc, Expr.Const.ofInt(0), false, 1),
                        new IrOp.Loop(new Region(body), 1, false, 1),
                        new IrOp.WriteState(afterLoc, Expr.Const.ofInt(99), false, 50)),
                ConstPool.EMPTY);
        IrPack pack1 = IrPack.builder().dummyObjective("s").addFunction(outlinedLoopFn).build();
        EffectAnalyzer ea1 = new EffectAnalyzer(pack1);
        McfBytecodeCompiler.CompiledArtifact art1ViaFn = new McfBytecodeCompiler(abi, 550).compileFunction(
                outlinedLoopFn, pack1, new SemanticToCfgLowerer(false, true, false),
                ea1, new ContextLivenessAnalysis(pack1, ea1), null);
        HiddenClassLoader.verifyBytecode(art1ViaFn.bytecode());
        assertTrue(art1ViaFn.methodCount() >= 3, "Must outline non-prop loop into multiple regions");
        MethodHandle mh1 = HiddenClassLoader.defineHidden(
                art1ViaFn.bytecode(), art1ViaFn.constPool(), art1ViaFn.entryMethodName(), abi.macroMethodType()).entryHandle();
        MockWorld w1 = new MockWorld();
        JitExecState st1 = new JitExecState();
        mh1.invoke(st1, w1, null, 0.0, 64.0, 0.0, 0f, 0f, 0, new Object[]{55});
        assertFalse(st1.hasReturned, "Outlined non-prop loop MUST trap opaque return on iter >= 1 (loopIterFlag live-in!)");
        assertEquals(99, w1.getScore("#after", "s"), "Post-loop code MUST execute after trapped return");

        // 13b. Non-prop loop with CfgLicmPass preheader inserted at end of blocks (P0-8 Auditor 3)
        StateLoc.Score dirOut = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#dx"), "s", true));
        Expr invariantLocalDir = new Expr.LocalDir(0,
                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                Expr.ZERO_DBL, Expr.ZERO_DBL, Expr.Const.ofDouble(10.0));
        IrOp.Loop licmNonPropLoop = new IrOp.Loop(
                Region.of(
                        new IrOp.WriteState(dirOut, invariantLocalDir, false, 2),
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.EQ, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.BOOL),
                                Region.of(macroRetLine),
                                Region.EMPTY, false, 3),
                        new IrOp.WriteState(iterLoc,
                                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                false, 4),
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(iterLoc, ValueType.INT), Expr.Const.ofInt(3), ValueType.BOOL),
                                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 5)),
                                Region.EMPTY, false, 5)),
                1, false, 1);
        IrFunction licmFn = new IrFunction(
                ResourceId.parse("demo:licm_nonprop"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("v", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        new IrOp.WriteState(iterLoc, Expr.Const.ofInt(0), false, 1),
                        licmNonPropLoop,
                        new IrOp.WriteState(afterLoc, Expr.Const.ofInt(99), false, 6)),
                ConstPool.EMPTY);
        IrPack pack2 = IrPack.builder().dummyObjective("s").addFunction(licmFn).build();
        SemanticToCfgLowerer l2Lowerer = new SemanticToCfgLowerer(false, true, true);
        EffectAnalyzer ea2 = new EffectAnalyzer(pack2);
        McfBytecodeCompiler.CompiledArtifact art2 = new McfBytecodeCompiler(abi).compileFunction(
                licmFn, pack2, l2Lowerer, ea2, new ContextLivenessAnalysis(pack2, ea2), null);
        HiddenClassLoader.verifyBytecode(art2.bytecode());
        // Verify CfgLicmPass actually created a preheader (entry LoopMarkIter(true) Jump no longer matches backedge target!)
        LoweredFunction optLf2 = art2.lowered();
        int entryJumpTarget = -1, backedgeJumpTarget = -1;
        for (BasicBlock bb : optLf2.blocks()) {
            List<LoweredInst> insts = bb.instructions();
            for (int i = 0; i + 1 < insts.size(); i++) {
                if (insts.get(i) instanceof LoweredInst.LoopMarkIter lm && insts.get(i + 1) instanceof LoweredInst.Jump j) {
                    if (lm.isFirstIter()) entryJumpTarget = j.targetBlockId();
                    else backedgeJumpTarget = j.targetBlockId();
                }
            }
        }
        assertNotEquals(entryJumpTarget, backedgeJumpTarget, "CfgLicmPass must have inserted a preheader before loop header");

        MethodHandle mh2 = HiddenClassLoader.defineHidden(
                art2.bytecode(), art2.constPool(), art2.entryMethodName(), abi.macroMethodType()).entryHandle();
        MockWorld w2 = new MockWorld();
        JitExecState st2 = new JitExecState();
        mh2.invoke(st2, w2, null, 0.0, 64.0, 0.0, 90f, 0f, 0, new Object[]{55});
        assertFalse(st2.hasReturned, "Non-prop loop with LICM preheader MUST trap opaque return on iter >= 1");
        assertEquals(99, w2.getScore("#after", "s"), "Post-loop code MUST run after trapped opaque return with LICM preheader");
    }

    // ---- 14. P0-5: BranchIfCalleeReturned preserves lastResult & pred.residual_condition preserves dim ----

    @Test
    void cfgMethodOutlinerBranchIfCalleeReturnedPreservesLastResultAndResidualCondPreservesDim() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();

        // 14a. BranchIfCalleeReturned takes noReturnBlockId -> MUST preserve prior lastResult=77 across regions!
        ResourceId calleeId = ResourceId.parse("demo:noop_callee");
        MethodHandle noopMh = MethodHandles.lookup().findStatic(ArchV2CodegenTest.class, "noopCallee", abi.plainMethodType());
        MutableCallSite noopCs = new MutableCallSite(noopMh);
        CallSiteResolver resolver = new CallSiteResolver() {
            @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return noopCs; }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return noopCs; }
            @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return noopCs; }
        };

        StateLoc.Score outLoc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#res"), "s", true));
        List<LoweredInst> b0 = new ArrayList<>();
        b0.add(new LoweredInst.SetLastResult(true, 77, 1));
        for (int i = 0; i < 30; i++) {
            b0.add(new LoweredInst.WriteStateInst(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#pad" + i), "s", true)),
                    Expr.Const.ofInt(i), -1, false, i + 2));
        }
        b0.add(new LoweredInst.Jump(2, 40));

        List<LoweredInst> b1Exit = List.of(new LoweredInst.ExitInst(99));
        List<LoweredInst> b2Call = List.of(
                new LoweredInst.CallInst(new Callee.Direct(calleeId), List.of(), 0, null, null, true, 1, 41),
                new LoweredInst.BranchIfCalleeReturned(3, 4, 42));
        List<LoweredInst> b3Ret = List.of(
                new LoweredInst.StoreCommit(StoreMode.RESULT, outLoc, NumericType.INT, 1.0, -1, -1, 43),
                new LoweredInst.Jump(1, 43));
        List<LoweredInst> b4NoRet = List.of(
                new LoweredInst.StoreCommit(StoreMode.RESULT, outLoc, NumericType.INT, 1.0, -1, -1, 44),
                new LoweredInst.Jump(1, 44));

        LoweredFunction brLf = new LoweredFunction(
                ResourceId.parse("demo:branch_ret_preserve"), FunctionKind.PLAIN, List.of(), "test.mcfunction",
                List.of(), Map.of(), 0, 0, 0, StateLoc.CTX_ALL_MASK, 1,
                List.of(new BasicBlock(0, b0), new BasicBlock(1, b1Exit), new BasicBlock(2, b2Call),
                        new BasicBlock(3, b3Ret), new BasicBlock(4, b4NoRet)),
                List.of(), false);
        McfBytecodeCompiler.CompiledArtifact brArt = new McfBytecodeCompiler(abi, 450).compileOutlined(brLf, resolver);
        HiddenClassLoader.verifyBytecode(brArt.bytecode());
        assertTrue(brArt.methodCount() >= 3);
        MethodHandle brMh = HiddenClassLoader.defineHidden(
                brArt.bytecode(), brArt.constPool(), brArt.entryMethodName(), abi.plainMethodType()).entryHandle();

        MockWorld w = new MockWorld();
        brMh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals(77, w.getScore("#res", "s"),
                "BranchIfCalleeReturned noReturnBlockId MUST preserve prior lastResult=77 across outlined regions!");

        // 14b. Outlined pred.residual_condition MUST mark ctxDim live-in so L_LEVEL mutation in Region 0 reaches Region 1!
        RuntimeAbiSpec predSpyAbi = abi.withDomainOwnerClasses(Map.of(BridgeDomain.PREDICATE, DimCapturingPredBridge.class));
        OpDesc residualCondOp = OpDesc.builder("pred.residual_condition", "evalDecodedPredicate")
                .category(OpDesc.OpCategory.QUERY)
                .argKinds(OpDesc.ArgKind.CONST_OBJ)
                .returnType(ValueType.BOOL)
                .countsQuota(false)
                .effect(EffectSummary.PURE)
                .build();
        List<IrOp> dimOps = new ArrayList<>();
        dimOps.add(new IrOp.WriteState(StateLoc.CTX_DIM,
                new Expr.Query(OpRegistry.RESOLVE_LEVEL, List.of(Expr.Const.ofString("minecraft:the_nether"))), false, 1));
        for (int i = 0; i < 35; i++) {
            dimOps.add(new IrOp.WriteState(
                    new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#dpad" + i), "s", true)),
                    Expr.Const.ofInt(i), false, i + 2));
        }
        dimOps.add(new IrOp.If(
                new Expr.Query(residualCondOp, List.of(Expr.Const.ofObj("decoded_marker"))),
                Region.of(new IrOp.WriteState(outLoc, Expr.Const.ofInt(123), false, 50)),
                Region.EMPTY, false, 50));
        IrFunction dimFn = new IrFunction(ResourceId.parse("demo:residual_dim"), FunctionKind.PLAIN, List.of(),
                new Region(dimOps), ConstPool.EMPTY);
        IrPack dimPack = IrPack.builder().dummyObjective("s").addFunction(dimFn).build();
        LoweredFunction dimLf = new SemanticToCfgLowerer(false, true, false).lower(dimFn, dimPack);
        McfBytecodeCompiler.CompiledArtifact dimArt = new McfBytecodeCompiler(predSpyAbi, 500).compileOutlined(dimLf, null);
        HiddenClassLoader.verifyBytecode(dimArt.bytecode());
        assertTrue(dimArt.methodCount() >= 3);
        MethodHandle dimMh = HiddenClassLoader.defineHidden(
                dimArt.bytecode(), dimArt.constPool(), dimArt.entryMethodName(), predSpyAbi.plainMethodType()).entryHandle();

        DimCapturingPredBridge.LAST_DIM.set(null);
        MockWorld dw = new MockWorld();
        dimMh.invoke(new JitExecState(), dw, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals("minecraft:the_nether", DimCapturingPredBridge.LAST_DIM.get(),
                "Outlined pred.residual_condition MUST receive updated ctxDim from Region 0!");
        assertEquals(123, dw.getScore("#res", "s"));
    }

    // ---- 15. P0-6: >16 oversized regions outlining in BOTH functions and predicates ----

    @Test
    void cfgMethodOutlinerHandlesMoreThan16OversizedRegionsInFunctionAndPredicate() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        int budget = 450;

        // 15a. 30 sequential If branches -> >20 oversized regions initially; must bisect all in parallel (not fail at refine=16!)
        StateLoc.Score acc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#acc"), "s", true));
        List<IrOp> ops = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            List<IrOp> thenOps = new ArrayList<>();
            for (int j = 0; j < 8; j++) {
                thenOps.add(new IrOp.WriteState(acc,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(acc, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                        false, i * 10 + j + 1));
            }
            ops.add(new IrOp.If(
                    new Expr.Binary(Expr.BinaryOp.GE, new Expr.Load(acc, ValueType.INT), Expr.Const.ofInt(0), ValueType.BOOL),
                    new Region(thenOps), Region.EMPTY, false, i * 10 + 1));
        }
        IrFunction manyRegionsFn = new IrFunction(ResourceId.parse("demo:many_regions"), FunctionKind.PLAIN, List.of(),
                new Region(ops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(manyRegionsFn).build();
        LoweredFunction lf = new SemanticToCfgLowerer(false, true, false).lower(manyRegionsFn, pack);
        McfBytecodeCompiler.CompiledArtifact art = new McfBytecodeCompiler(abi, budget).compileOutlined(lf, null);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(art.methodCount() > 20, "Expected >20 outlined region methods, got " + art.methodCount());
        for (var e : art.methodBytecodeSizes().entrySet()) {
            if (e.getKey().startsWith("region$")) {
                assertTrue(e.getValue() <= budget, "Region " + e.getKey() + " exceeded budget " + budget + ": " + e.getValue());
            }
        }
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        mh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals(30 * 8, w.getScore("#acc", "s"));

        // 15b. Oversized predicate with >20 regions exceeding tiny 450B budget!
        PredicateBytecodeCompiler predCompiler = new PredicateBytecodeCompiler(abi, budget);
        Expr hugePred = Expr.TRUE;
        for (int i = 0; i < 400; i++) {
            StateLoc.Score sc = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#q" + i), "s", true));
            Expr term = new Expr.Binary(Expr.BinaryOp.EQ, new Expr.Load(sc, ValueType.INT), Expr.Const.ofInt(i), ValueType.BOOL);
            hugePred = (i == 0) ? term : Expr.and(hugePred, term);
        }
        PredicateBytecodeCompiler.CompiledPredicateArtifact pArt = predCompiler.compile("many_pred_regions", hugePred);
        HiddenClassLoader.verifyBytecode(pArt.bytecode());
        assertTrue(pArt.methodCount() > 20, "Expected >20 outlined predicate methods, got " + pArt.methodCount());
        for (var e : pArt.methodBytecodeSizes().entrySet()) {
            if (e.getKey().startsWith("pred$r")) {
                assertTrue(e.getValue() <= budget, "Predicate region " + e.getKey() + " exceeded " + budget + ": " + e.getValue());
            }
        }
        MethodHandle pmh = HiddenClassLoader.defineHidden(
                pArt.bytecode(), pArt.constPool(), pArt.entryMethodName(), predCompiler.predicateMethodType()).entryHandle();
        MockWorld pw = new MockWorld();
        for (int i = 0; i < 400; i++) pw.setScore("#q" + i, "s", i);
        assertTrue((boolean) pmh.invoke(new JitExecState(), pw, null, 0.0, 64.0, 0.0));
        pw.setScore("#q399", "s", -1);
        assertFalse((boolean) pmh.invoke(new JitExecState(), pw, null, 0.0, 64.0, 0.0));
    }

    // ---- 16. P1-2 & needsExceptionSlotFlush precision ----

    @Test
    void measureMethodBytecodeSizesMatchesExactClassfileAndLeafPromotedFnSkipsTryCatch() {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();

        // 16a. Pure leaf promoted-score function & macro setting promoted score from MacroArg -> ZERO try/catch handlers!
        IrPack leafPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("demo:leaf_score", """
                        scoreboard players set #x s 10
                        scoreboard players add #x s 5
                        scoreboard players add #x s 3
                        """)
                .function("demo:leaf_macro", """
                        $scoreboard players set #m s $(v)
                        scoreboard players add #m s 1
                        scoreboard players add #m s 2
                        """)
                .build();
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi);
        for (String name : List.of("demo:leaf_score", "demo:leaf_macro")) {
            ResourceId id = ResourceId.parse(name);
            LoweredFunction lf = new SemanticToCfgLowerer(true, true, true).lower(leafPack.function(id), leafPack);
            assertEquals(1, lf.promotedSlots().size(), name + " should promote its dummy score");
            McfBytecodeCompiler.CompiledArtifact art = compiler.compileLowered(lf, null);
            HiddenClassLoader.verifyBytecode(art.bytecode());

            int[] tryCatchCount = new int[1];
            int[] checkedTryCatchCount = new int[1];
            Map<String, Integer> asmMeasured = new java.util.LinkedHashMap<>();
            new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String mName, String desc, String sig, String[] ex) {
                    boolean isCheckedEntry = HiddenClassLoader.CHECKED_ENTRY_NAME.equals(mName);
                    org.objectweb.asm.ClassWriter cw = new org.objectweb.asm.ClassWriter(0);
                    cw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "RefCheck", null, "java/lang/Object", null);
                    MethodVisitor inner = cw.visitMethod(access, mName, desc, sig, ex);
                    return new MethodVisitor(Opcodes.ASM9, inner) {
                        @Override
                        public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                            if (isCheckedEntry) {
                                checkedTryCatchCount[0]++;
                            } else {
                                tryCatchCount[0]++;
                            }
                            super.visitTryCatchBlock(start, end, handler, type);
                        }

                        @Override
                        public void visitEnd() {
                            super.visitEnd();
                            cw.visitEnd();
                            // Cross-check zero-allocation parser against single-method ClassWriter reference
                            asmMeasured.put(mName, HiddenClassLoader.measureMethodBytecodeSizes(cw.toByteArray()).get(mName));
                        }
                    };
                }
            }, 0);
            assertEquals(0, tryCatchCount[0], name + " leaf function MUST NOT emit unnecessary try/catch SlotFlush outside $runChecked!");
            assertEquals(1, checkedTryCatchCount[0], name + " $runChecked bridge MUST emit exactly one try/catch(Throwable) handler!");
            assertEquals(asmMeasured, art.methodBytecodeSizes(),
                    "Direct single-pass measureMethodBytecodeSizes MUST match exact per-method Code lengths!");
        }

        // 16b. Non-circular exact byte-length verification of HiddenClassLoader.measureMethodBytecodeSizes
        org.objectweb.asm.ClassWriter exactCw = new org.objectweb.asm.ClassWriter(0);
        exactCw.visit(Opcodes.V21, Opcodes.ACC_PUBLIC, "com/mcfjit/jit/codegen/ExactMeasureTest", null, "java/lang/Object", null);
        // Field with ConstantValue attribute to exercise field-table skipping
        exactCw.visitField(Opcodes.ACC_PRIVATE | Opcodes.ACC_STATIC | Opcodes.ACC_FINAL, "CONST_DBL", "D", null, 3.14159).visitEnd();
        // m1: RETURN -> 1 byte
        MethodVisitor m1 = exactCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m1", "()V", null, null);
        m1.visitCode(); m1.visitInsn(Opcodes.RETURN); m1.visitMaxs(0, 0); m1.visitEnd();
        // m2: ICONST_1; IRETURN -> 2 bytes
        MethodVisitor m2 = exactCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m2", "()I", null, null);
        m2.visitCode(); m2.visitInsn(Opcodes.ICONST_1); m2.visitInsn(Opcodes.IRETURN); m2.visitMaxs(1, 0); m2.visitEnd();
        // m3: ILOAD 0; ICONST_1; IADD; IRETURN -> 4 bytes
        MethodVisitor m3 = exactCw.visitMethod(Opcodes.ACC_PUBLIC | Opcodes.ACC_STATIC, "m3", "(I)I", null, null);
        m3.visitCode(); m3.visitVarInsn(Opcodes.ILOAD, 0); m3.visitInsn(Opcodes.ICONST_1);
        m3.visitInsn(Opcodes.IADD); m3.visitInsn(Opcodes.IRETURN); m3.visitMaxs(2, 1); m3.visitEnd();
        exactCw.visitEnd();
        Map<String, Integer> exactSizes = HiddenClassLoader.measureMethodBytecodeSizes(exactCw.toByteArray());
        assertEquals(Map.of("m1", 1, "m2", 2, "m3", 4), exactSizes,
                "Single-pass measureMethodBytecodeSizes MUST report exact JVM Code attribute byte lengths!");

        // 16c. Loop with external action BEFORE promoted write MUST still emit try/catch (dirty carried across backedge!)
        OpDesc visOp = OpDesc.builder("test.loop_vis_op", "alwaysThrow")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                .effect(EffectSummary.OPAQUE_BARRIER)
                .build();
        StateLoc.Score loopScore = new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#ls"), "s", true));
        IrFunction loopThrowFn = new IrFunction(
                ResourceId.parse("demo:loop_dirty_try"), FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Loop(Region.of(
                        new IrOp.Intrinsic(visOp, List.of(), -1, 1),
                        new IrOp.WriteState(loopScore,
                                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(loopScore, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                false, 2),
                        new IrOp.WriteState(loopScore,
                                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(loopScore, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                                false, 3),
                        new IrOp.If(
                                new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(loopScore, ValueType.INT), Expr.Const.ofInt(10), ValueType.BOOL),
                                Region.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 4)),
                                Region.EMPTY, false, 4)),
                        1, true, 1)),
                ConstPool.EMPTY);
        IrPack loopThrowPack = IrPack.builder().dummyObjective("s").addFunction(loopThrowFn).build();
        LoweredFunction loopThrowLf = new SemanticToCfgLowerer(true, true, false).lower(loopThrowFn, loopThrowPack);
        assertEquals(1, loopThrowLf.promotedSlots().size());
        McfBytecodeCompiler.CompiledArtifact loopThrowArt = compiler.compileLowered(loopThrowLf, null);
        int[] loopTryCatch = new int[1];
        int[] loopCheckedTryCatch = new int[1];
        new ClassReader(loopThrowArt.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                boolean isCheckedEntry = HiddenClassLoader.CHECKED_ENTRY_NAME.equals(name);
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTryCatchBlock(Label start, Label end, Label handler, String type) {
                        if (isCheckedEntry) {
                            loopCheckedTryCatch[0]++;
                        } else {
                            loopTryCatch[0]++;
                        }
                    }
                };
            }
        }, 0);
        assertEquals(0, loopTryCatch[0], "Loop carrying dirty promoted slot MUST NOT emit method-wide try/catch bloat outside $runChecked!");
        assertEquals(1, loopCheckedTryCatch[0], "Loop $runChecked bridge MUST emit exactly one try/catch(Throwable) handler!");
    }
}
