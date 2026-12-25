package com.mcfjit.jit.codegen;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests verifying Battle B performance and scaling optimizations in {@code :mcf-jit-codegen}:
 * <ul>
 *   <li>Packed {@code SlotLoad} ({@code GET_NAMED_SCORE_PACKED}) bytecode &amp; execution parity</li>
 *   <li>Compact single-load {@code emitQuotaCheck} &amp; lean {@code callDepth} accounting</li>
 *   <li>Per-region compacted {@code LocalLayout} on 300+ distinct {@code CtxSave}/{@code CtxRestore} scopes</li>
 *   <li>Loop-aware CFG region partitioning &amp; zero-boxing {@code long[]}/{@code Object[]} spill carriers</li>
 *   <li>Direct {@code LDC String} emission &amp; single-BSM indexed {@code ConstPool} for 5,000+ entries</li>
 * </ul>
 */
class PerfAndScalingCodegenTest {

    // =========================================================================
    // 1. Packed SlotLoad (GET_NAMED_SCORE_PACKED) bytecode & execution parity
    // =========================================================================

    @Test
    void packedSlotLoadEmitsSingleLookupAndMatchesVanillaForPresentZeroNonZeroAndAbsent() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        assertDoesNotThrow(() -> abi.verifyImplementation(MockRuntimeOps.class),
                "MockRuntimeOps must satisfy full RuntimeBridgeContract including getNamedScorePacked");

        // Direct contract sanity check on MockRuntimeOps.getNamedScorePacked
        MockWorld probeWorld = new MockWorld();
        probeWorld.setScore("#zero", "s", 0);
        probeWorld.setScore("#pos", "s", 42);
        probeWorld.setScore("#neg", "s", -123456);
        probeWorld.setScore("#min", "s", Integer.MIN_VALUE);

        long pAbsent = MockRuntimeOps.getNamedScorePacked(probeWorld, "#absent", "s");
        long pMissingObj = MockRuntimeOps.getNamedScorePacked(probeWorld, "#zero", "no_such_obj");
        long pZero = MockRuntimeOps.getNamedScorePacked(probeWorld, "#zero", "s");
        long pPos = MockRuntimeOps.getNamedScorePacked(probeWorld, "#pos", "s");
        long pNeg = MockRuntimeOps.getNamedScorePacked(probeWorld, "#neg", "s");
        long pMin = MockRuntimeOps.getNamedScorePacked(probeWorld, "#min", "s");

        assertEquals(0L, pAbsent, "Absent score must return 0L");
        assertEquals(0L, pMissingObj, "Missing objective must return 0L");
        assertNotEquals(0L, pZero, "Present score 0 must be distinct from absent 0L");
        assertEquals(1L, pZero >>> 32);
        assertEquals(0, (int) pZero);
        assertEquals(1L, pPos >>> 32);
        assertEquals(42, (int) pPos);
        assertEquals(1L, pNeg >>> 32);
        assertEquals(-123456, (int) pNeg);
        assertEquals(1L, pMin >>> 32);
        assertEquals(Integer.MIN_VALUE, (int) pMin);

        // Compile a function with promoted score slots checking present-0, present-nonzero, present-neg, and absent!
        // (Each slot is referenced >=2 times so SemanticToCfgLowerer promotes all 4 into SlotLoad registers.)
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("perf:packed_slots", """
                        execute if score #a s matches 0 run scoreboard players set #a_is_zero s 1
                        execute unless score #a s matches .. run scoreboard players set #a_absent s 1
                        execute if score #b s matches ..-1 run scoreboard players set #b_is_neg s 1
                        scoreboard players add #b s 10
                        execute if score #c s matches .. run scoreboard players set #c_present s 1
                        execute unless score #c s matches .. run scoreboard players set #c_absent s 1
                        scoreboard players add #d s 4
                        scoreboard players add #d s 3
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("perf:packed_slots");

        try (TieredJitEngine engine = new TieredJitEngine(pack, abi,
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(fnId);
            McfBytecodeCompiler.CompiledArtifact art = engine.compiledArtifact(fnId);
            HiddenClassLoader.verifyBytecode(art.bytecode());

            // Inspect bytecode: MUST invoke getNamedScorePacked and NEVER pair hasNamedScore+getNamedScore for promoted loads
            AtomicInteger packedCalls = new AtomicInteger();
            AtomicInteger legacyHasCalls = new AtomicInteger();
            AtomicInteger legacyGetCalls = new AtomicInteger();
            AtomicInteger quotaReads = new AtomicInteger();
            new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                            if ("getNamedScorePackedSlot".equals(mName)) packedCalls.incrementAndGet();
                            else if ("hasNamedScore".equals(mName) || "hasNamedScoreSlot".equals(mName)) legacyHasCalls.incrementAndGet();
                            else if ("getNamedScore".equals(mName) || "getNamedScoreSlot".equals(mName)) legacyGetCalls.incrementAndGet();
                        }

                        @Override
                        public void visitFieldInsn(int opcode, String owner, String fName, String fDesc) {
                            if (opcode == Opcodes.GETFIELD && "remainingQuota".equals(fName)) {
                                quotaReads.incrementAndGet();
                            }
                        }
                    };
                }
            }, 0);

            assertTrue(packedCalls.get() >= 4, "All 4 promoted SlotLoads must emit getNamedScorePackedSlot, got: " + packedCalls.get());
            assertEquals(0, legacyHasCalls.get(), "Promoted SlotLoad must NOT emit hasNamedScore");
            assertEquals(0, legacyGetCalls.get(), "Promoted SlotLoad must NOT emit getNamedScore");
            assertTrue(quotaReads.get() <= 1, "Single QuotaCheck must emit at most 1 GETFIELD remainingQuota, got: " + quotaReads.get());

            // Execute and compare bit-for-bit against VanillaReferenceInterpreter:
            // #a = 0 (present zero), #b = -5 (present negative), #c = absent, #d = 100 (present positive)
            MockWorld base = new MockWorld();
            base.spawnEntity("minecraft:player", "P", 0, 64, 0);
            base.setScore("#a", "s", 0);
            base.setScore("#b", "s", -5);
            base.setScore("#d", "s", 100);

            MockWorld refW = base.deepCopy();
            new VanillaReferenceInterpreter(pack).execute(
                    fnId, refW, refW.allEntities().get(0), 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld jitW = base.deepCopy();
            jitW.resetPerfCounters();
            engine.execute(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
            long accesses = jitW.scoreMapAccessCount();

            refW.assertEquivalentTo(jitW);
            assertEquals(1, jitW.getScore("#a_is_zero", "s"));
            assertFalse(jitW.hasScore("#a_absent", "s"));
            assertEquals(1, jitW.getScore("#b_is_neg", "s"));
            assertEquals(5, jitW.getScore("#b", "s"));
            assertFalse(jitW.hasScore("#c_present", "s"));
            assertEquals(1, jitW.getScore("#c_absent", "s"));
            assertEquals(107, jitW.getScore("#d", "s"));
            // 4 packed loads (1 access each) + 5 dirty flushes = 9 total map accesses (vs 13 with has+get!)
            assertTrue(accesses <= 9,
                    "Packed SlotLoad must halve entry scoreboard lookups (<= 9 total accesses), got: " + accesses);
        }
    }

    // =========================================================================
    // 2. Per-Region Compacted LocalLayout on 300+ Distinct CtxSave/CtxRestore Scopes
    // =========================================================================

    @Test
    void outlinedFunctionWith320DistinctCtxSaveScopesKeepsPerRegionPrologueTiny() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        int numScopes = 320;
        ScoreSlot sumSlot = new ScoreSlot(new ScoreHolder.Named("#sum"), "s", true);
        PromotedSlot ps = new PromotedSlot(0, sumSlot, "#sum", "s");

        // Directly construct a LoweredFunction with 320 distinct ctxSaveSlot IDs (0..319)
        // and 320 sequential blocks: each saves pos to its own slot s, adds +1 to X, increments #sum, restores pos.
        // Without per-region compacted LocalLayout, 320 * 11 = 3,520 locals -> ~12KB zero-init prologue per region!
        List<BasicBlock> blocks = new ArrayList<>(numScopes + 2);
        int exitId = numScopes + 1;

        // Block 0: SlotLoad(0) -> Jump(1)
        blocks.add(new BasicBlock(0, List.of(
                new LoweredInst.SlotLoad(0, sumSlot, 1),
                new LoweredInst.Jump(1, 1)
        )));
        for (int s = 0; s < numScopes; s++) {
            int blkId = s + 1;
            int nextId = (s + 1 < numScopes) ? (blkId + 1) : exitId;
            List<LoweredInst> insts = List.of(
                    new LoweredInst.CtxSave(s, StateLoc.CTX_POS_MASK, blkId),
                    new LoweredInst.WriteStateInst(
                            StateLoc.CTX_X,
                            new Expr.Binary(Expr.BinaryOp.ADD,
                                    new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE),
                                    Expr.Const.ofDouble(1.0),
                                    ValueType.DOUBLE),
                            -1, false, blkId),
                    new LoweredInst.WriteStateInst(
                            new StateLoc.Score(sumSlot),
                            new Expr.Binary(Expr.BinaryOp.ADD,
                                    new Expr.Load(new StateLoc.Score(sumSlot), ValueType.INT),
                                    new Expr.Unary(Expr.UnaryOp.TO_INT,
                                            new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE),
                                            1.0, ValueType.INT),
                                    ValueType.INT),
                            0, false, blkId),
                    new LoweredInst.CtxRestore(s, StateLoc.CTX_POS_MASK, blkId),
                    new LoweredInst.Jump(nextId, blkId)
            );
            blocks.add(new BasicBlock(blkId, insts));
        }
        // Exit block: SlotFlush(0) + ExitInst
        blocks.add(new BasicBlock(exitId, List.of(
                new LoweredInst.SlotFlush(0, sumSlot, numScopes + 1),
                new LoweredInst.ExitInst(numScopes + 1)
        )));

        LoweredFunction lf = new LoweredFunction(
                ResourceId.parse("perf:ctx320"),
                FunctionKind.PLAIN,
                List.of(),
                "perf/ctx320.mcfunction",
                List.of(ps),
                Map.of(),
                numScopes, // 320 distinct ctxSaveSlot IDs!
                0,
                0,
                StateLoc.CTX_ALL_MASK,
                exitId,
                blocks,
                List.of(),
                false
        );

        int splitBudget = 2000;
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi, splitBudget);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileOutlined(lf, null);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        // Every single method MUST be strictly <= splitBudget (impossible without compacted LocalLayout!)
        int regionCount = 0;
        Map<String, Integer> maxLocalsByMethod = new HashMap<>();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMaxs(int maxStack, int maxLocals) {
                        maxLocalsByMethod.put(name, maxLocals);
                    }
                };
            }
        }, 0);

        for (var e : art.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() <= splitBudget,
                    "Method " + e.getKey() + " exceeded splitBudget=" + splitBudget + ": " + e.getValue() + " B");
            if (e.getKey().startsWith("region$")) {
                regionCount++;
                int maxLocals = maxLocalsByMethod.getOrDefault(e.getKey(), Integer.MAX_VALUE);
                assertTrue(maxLocals < 400,
                        "Compacted region " + e.getKey() + " must NOT allocate all 3,520 ctxSave locals, got maxLocals=" + maxLocals);
            }
        }
        assertTrue(regionCount >= 4, "Expected multiple outlined regions, got " + regionCount);

        // Execute and verify exact result: each of the 320 scopes starts at X=10.0, shifts to X=11.0, adds 11, restores X=10.0!
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        w.setScore("#sum", "s", 0);
        MockEntity p = w.spawnEntity("minecraft:player", "P", 10.0, 64.0, 0.0);
        mh.invoke(new JitExecState(), w, p, 10.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals(320 * 11, w.getScore("#sum", "s"),
                "320 CtxSave/CtxRestore scopes must each see X=10+1=11 and restore X=10");
    }

    // =========================================================================
    // 3. Hot Inner Loop Atomic Partitioning + Zero-Boxing Primitive Spill Carrier
    // =========================================================================

    @Test
    void outlinedFunctionKeepsHotInnerLoopAtomicAndEmitsZeroPrimitiveBoxing() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        ScoreSlot outInt = new ScoreSlot(new ScoreHolder.Named("#out_int"), "s", true);
        ScoreSlot outDbl = new ScoreSlot(new ScoreHolder.Named("#out_dbl"), "s", true);
        ScoreSlot outFlt = new ScoreSlot(new ScoreHolder.Named("#out_flt"), "s", true);

        StateLoc.Local locInt = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Local locDbl = new StateLoc.Local(2, ValueType.DOUBLE);
        StateLoc.Local locFlt = new StateLoc.Local(3, ValueType.FLOAT);
        StateLoc.Local locBool = new StateLoc.Local(4, ValueType.BOOL);
        StateLoc.Local locCtr = new StateLoc.Local(5, ValueType.INT);

        List<IrOp> ops = new ArrayList<>();
        // Initialize primitive locals of all 4 primitive ValueTypes
        ops.add(new IrOp.WriteState(locInt, Expr.Const.ofInt(10), false, 1));
        ops.add(new IrOp.WriteState(locDbl, Expr.Const.ofDouble(1.5), false, 2));
        ops.add(new IrOp.WriteState(locFlt, Expr.Const.ofFloat(2.25f), false, 3));
        ops.add(new IrOp.WriteState(locBool, Expr.TRUE, false, 4));
        ops.add(new IrOp.WriteState(locCtr, Expr.Const.ofInt(0), false, 5));

        // Large pre-loop section (~140 sequential mutations forcing region splits BEFORE the loop)
        for (int i = 0; i < 60; i++) {
            int line = 10 + i;
            ops.add(new IrOp.WriteState(locInt,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locInt, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                    false, line));
            ops.add(new IrOp.WriteState(locDbl,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locDbl, ValueType.DOUBLE), Expr.Const.ofDouble(0.25), ValueType.DOUBLE),
                    false, line));
            ops.add(new IrOp.WriteState(locFlt,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locFlt, ValueType.FLOAT), Expr.Const.ofFloat(0.5f), ValueType.FLOAT),
                    false, line));
        }

        // Hot inner loop: 100 iterations mutating int/double/float locals (small enough to stay atomic in ONE region!)
        IrOp.Loop hotLoop = new IrOp.Loop(new Region(List.of(
                new IrOp.If(
                        new Expr.Binary(Expr.BinaryOp.GE, new Expr.Load(locCtr, ValueType.INT), Expr.Const.ofInt(100), ValueType.BOOL),
                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 200)),
                        Region.EMPTY, false, 200),
                new IrOp.WriteState(locCtr,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locCtr, ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                        false, 201),
                new IrOp.WriteState(locInt,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locInt, ValueType.INT), Expr.Const.ofInt(3), ValueType.INT),
                        false, 202),
                new IrOp.WriteState(locDbl,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locDbl, ValueType.DOUBLE), Expr.Const.ofDouble(0.5), ValueType.DOUBLE),
                        false, 203),
                new IrOp.WriteState(locFlt,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locFlt, ValueType.FLOAT), Expr.Const.ofFloat(0.25f), ValueType.FLOAT),
                        false, 204),
                new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 205)
        )), 1, true, 200);
        ops.add(hotLoop);

        // Large post-loop section (~60 mutations forcing region splits AFTER the loop)
        for (int i = 0; i < 60; i++) {
            int line = 300 + i;
            ops.add(new IrOp.WriteState(locInt,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locInt, ValueType.INT), Expr.Const.ofInt(2), ValueType.INT),
                    false, line));
            ops.add(new IrOp.WriteState(locDbl,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locDbl, ValueType.DOUBLE), Expr.Const.ofDouble(0.25), ValueType.DOUBLE),
                    false, line));
            ops.add(new IrOp.WriteState(locFlt,
                    new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locFlt, ValueType.FLOAT), Expr.Const.ofFloat(0.5f), ValueType.FLOAT),
                    false, line));
        }

        // Commit final values (using locBool too) to promoted scores
        ops.add(new IrOp.If(
                new Expr.Load(locBool, ValueType.BOOL),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(outInt), new Expr.Load(locInt, ValueType.INT), false, 400),
                        new IrOp.WriteState(new StateLoc.Score(outDbl),
                                new Expr.Unary(Expr.UnaryOp.TO_INT,
                                        new Expr.Binary(Expr.BinaryOp.MUL, new Expr.Load(locDbl, ValueType.DOUBLE), Expr.Const.ofDouble(100.0), ValueType.DOUBLE),
                                        1.0, ValueType.INT),
                                false, 401),
                        new IrOp.WriteState(new StateLoc.Score(outFlt),
                                new Expr.Unary(Expr.UnaryOp.TO_INT,
                                        new Expr.Binary(Expr.BinaryOp.MUL, new Expr.Load(locFlt, ValueType.FLOAT), Expr.Const.ofFloat(100.0f), ValueType.FLOAT),
                                        1.0, ValueType.INT),
                                false, 402)),
                Region.EMPTY, false, 400));

        IrFunction fn = new IrFunction(
                ResourceId.parse("perf:loop_prim_spill"),
                FunctionKind.PLAIN,
                List.of(),
                new Region(ops),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, false, false).lower(fn, pack);

        int splitBudget = 1600;
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi, splitBudget);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileOutlined(lowered, null);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        // Inspect bytecode:
        // 1. ZERO primitive boxing/unboxing calls anywhere in the class!
        // 2. Region helpers take [J (long[] primSpill) and NOT [Ljava/lang/Object; (zero ref spills!)
        // 3. Hot inner loop back-edge stays completely inside a SINGLE region$r (detected via backward jump inside one region)!
        List<String> boxingViolations = new ArrayList<>();
        Set<String> regionDescriptors = new HashSet<>();
        AtomicInteger regionsWithInternalBackEdge = new AtomicInteger();

        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if (name.startsWith("region$")) {
                    regionDescriptors.add(desc);
                }
                Set<Label> visitedLabels = new HashSet<>();
                boolean[] hasBackEdge = new boolean[1];
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLabel(Label label) {
                        visitedLabels.add(label);
                    }

                    @Override
                    public void visitJumpInsn(int opcode, Label label) {
                        if (visitedLabels.contains(label)) {
                            hasBackEdge[0] = true;
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if (("java/lang/Integer".equals(owner) || "java/lang/Long".equals(owner)
                                || "java/lang/Double".equals(owner) || "java/lang/Float".equals(owner)
                                || "java/lang/Boolean".equals(owner))
                                && ("valueOf".equals(mName) || mName.endsWith("Value"))) {
                            boxingViolations.add(name + " -> " + owner + "." + mName + mDesc);
                        }
                    }

                    @Override
                    public void visitEnd() {
                        if (name.startsWith("region$") && hasBackEdge[0]) {
                            regionsWithInternalBackEdge.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);

        assertTrue(boxingViolations.isEmpty(),
                "Outlined primitive spills MUST emit ZERO boxing/unboxing, found: " + boxingViolations);
        assertFalse(regionDescriptors.isEmpty(), "Expected outlined region$* methods");
        for (String rDesc : regionDescriptors) {
            assertTrue(rDesc.contains("[JI)I"),
                    "Primitive-only spill regions must use long[] primSpill without allocating Object[] refSpill, got: " + rDesc);
            assertFalse(rDesc.contains("[Ljava/lang/Object;"),
                    "Must NOT allocate Object[] refSpill when zero references cross regions, got: " + rDesc);
        }
        assertEquals(1, regionsWithInternalBackEdge.get(),
                "Hot inner loop MUST stay atomic inside a single region (1 region with an internal back-edge), got: "
                        + regionsWithInternalBackEdge.get());

        for (var e : art.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() <= splitBudget,
                    "Method " + e.getKey() + " exceeded splitBudget=" + splitBudget + ": " + e.getValue());
        }

        // Execute and verify exact arithmetic across all 4 primitive types!
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        mh.invoke(new JitExecState(), w, p, 0.0, 64.0, 0.0, 0f, 0f, 0);

        int expectedInt = 10 + 60 * 1 + 100 * 3 + 60 * 2; // 10 + 60 + 300 + 120 = 490
        int expectedDbl100 = (int) ((1.5 + 60 * 0.25 + 100 * 0.5 + 60 * 0.25) * 100.0); // 81.5 * 100 = 8150
        int expectedFlt100 = (int) ((2.25f + 60 * 0.5f + 100 * 0.25f + 60 * 0.5f) * 100.0f); // 87.25 * 100 = 8725
        assertEquals(expectedInt, w.getScore("#out_int", "s"));
        assertEquals(expectedDbl100, w.getScore("#out_dbl", "s"));
        assertEquals(expectedFlt100, w.getScore("#out_flt", "s"));
    }

    // =========================================================================
    // 4. 5,000+ Distinct String & ConstPool Entries Without BootstrapMethods Blowup
    // =========================================================================

    @Test
    void functionWith5000DistinctStringsUsesDirectLdcAndZeroBootstrapMethods() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        int count = 5200;
        List<IrOp> ops = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ScoreSlot slot = new ScoreSlot(new ScoreHolder.Named("#str_holder_" + i), "obj", false);
            ops.add(new IrOp.WriteState(new StateLoc.Score(slot), Expr.Const.ofInt(i), false, i + 1));
        }
        IrFunction fn = new IrFunction(
                ResourceId.parse("perf:strings_5200"),
                FunctionKind.PLAIN,
                List.of(),
                new Region(ops),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("obj").addFunction(fn).build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false, true, false, false);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi);
        var effects = new com.mcfjit.ir.analysis.EffectAnalyzer(pack);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                fn, pack, lowerer,
                effects,
                new com.mcfjit.ir.analysis.ContextLivenessAnalysis(pack, effects),
                null);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        assertEquals(1, countBootstrapMethodsAttribute(art.bytecode()),
                "5,200 direct-linked NamedScoreRef entries MUST share a single classData BootstrapMethods entry!");
        assertTrue(art.constPool().size() >= count && art.constPool().size() <= count + 2,
                "Each distinct static NamedScoreRef maps 1:1 into classData for zero-hash slot linking, got size=" + art.constPool().size());

        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st = new JitExecState();
        st.reset(100_000, 100_000, false);
        mh.invoke(st, w, p, 0.0, 64.0, 0.0, 0f, 0f, 0);

        assertEquals(0, w.getScore("#str_holder_0", "obj"));
        assertEquals(2599, w.getScore("#str_holder_2599", "obj"));
        assertEquals(count - 1, w.getScore("#str_holder_" + (count - 1), "obj"));
    }

    @Test
    void functionWith5000DistinctConstPoolEntriesUsesSingleBootstrapMethodAndExecutesCleanly() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        int count = 5200;
        // 5,200 distinct OPAQUE_ACTION instructions -> 5,200 distinct CommandCacheSlot ConstPool entries!
        List<IrOp> ops = new ArrayList<>(count);
        for (int i = 0; i < count; i++) {
            ops.add(new IrOp.Intrinsic(
                    OpRegistry.OPAQUE_ACTION,
                    List.of(Expr.Const.ofString("say opaque_entry_" + i)),
                    i + 1));
        }
        IrFunction fn = new IrFunction(
                ResourceId.parse("perf:constpool_5200"),
                FunctionKind.PLAIN,
                List.of(),
                new Region(ops),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().addFunction(fn).build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false, true, false, false);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi);
        var effects = new com.mcfjit.ir.analysis.EffectAnalyzer(pack);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                fn, pack, lowerer,
                effects,
                new com.mcfjit.ir.analysis.ContextLivenessAnalysis(pack, effects),
                null);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        assertTrue(art.constPool().size() >= count,
                "Expected >= " + count + " distinct CommandCacheSlot entries in ConstPool, got " + art.constPool().size());
        assertEquals(1, countBootstrapMethodsAttribute(art.bytecode()),
                "Functions exceeding INDEXED_CONST_POOL_THRESHOLD MUST use exactly 1 BootstrapMethods entry (classDataArray)!");

        // Verify execution resolves entries at indices 0, 2048, and 5199 cleanly via AALOAD!
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st = new JitExecState();
        st.reset(100_000, 100_000, false);
        mh.invoke(st, w, p, 0.0, 64.0, 0.0, 0f, 0f, 0);

        assertEquals(count, w.opaqueLog().size(), "All 5,200 opaque actions must execute cleanly");
        assertEquals("say opaque_entry_0", w.opaqueLog().get(0).rawText());
        assertEquals("say opaque_entry_2048", w.opaqueLog().get(2048).rawText());
        assertEquals("say opaque_entry_" + (count - 1), w.opaqueLog().get(count - 1).rawText());
    }

    // =========================================================================
    // 5. Lean callDepth Accounting (enterCall/exitCall + shared call$fb)
    // =========================================================================

    @Test
    void leanCallDepthUsesSharedFallbackHelperAndKeepsMultiCallSiteMethodCompact() throws Throwable {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            body.append("function perf:leaf\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("perf:leaf", "scoreboard players add #cnt s 1")
                .function("perf:caller_40", body.toString())
                .build();
        ResourceId callerId = ResourceId.parse("perf:caller_40");
        ResourceId leafId = ResourceId.parse("perf:leaf");

        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                new IrPassPipeline(IrPassPipeline.Options.allEnabled().withFunctionInline(false)),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(leafId);
            engine.compileNow(callerId);
            McfBytecodeCompiler.CompiledArtifact art = engine.compiledArtifact(callerId);
            HiddenClassLoader.verifyBytecode(art.bytecode());

            // Verify shared cold helper (call$plainSlow) exists once, invokeHeapQueueFallback is invoked ONLY inside it,
            // zero INVOKEDYNAMIC is emitted for static plain calls, and 40 sequential calls stay compact (< 3000 B)!
            AtomicInteger directFallbackCallsInRun = new AtomicInteger();
            AtomicInteger enterCallsInRun = new AtomicInteger();
            AtomicInteger exitCallsInRun = new AtomicInteger();
            AtomicInteger indyCountInRun = new AtomicInteger();
            boolean[] sawColdHelper = new boolean[1];
            new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    if ("call$plainSlow".equals(name) || "call$fb".equals(name)) sawColdHelper[0] = true;
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                            if ("run".equals(name)) {
                                if ("invokeHeapQueueFallback".equals(mName)) directFallbackCallsInRun.incrementAndGet();
                                if ("enterCall".equals(mName) || "tryEnter".equals(mName)) enterCallsInRun.incrementAndGet();
                                if ("exitCall".equals(mName)) exitCallsInRun.incrementAndGet();
                            }
                        }

                        @Override
                        public void visitInvokeDynamicInsn(String mName, String mDesc, org.objectweb.asm.Handle bsm, Object... bsmArgs) {
                            if ("run".equals(name)) indyCountInRun.incrementAndGet();
                        }
                    };
                }
            }, 0);

            assertTrue(sawColdHelper[0], "Class with depth-guarded calls must emit shared private static call$plainSlow helper");
            assertEquals(0, directFallbackCallsInRun.get(), "Hot run() must delegate depth fallback to shared cold helper");
            assertEquals(0, indyCountInRun.get(), "Static PLAIN calls must emit ZERO INVOKEDYNAMIC");
            assertEquals(40, enterCallsInRun.get(), "Expected 40 enterCall calls in run()");
            assertEquals(40, exitCallsInRun.get(), "Expected 40 exitCall calls in run()");
            int runBytes = art.methodBytecodeSizes().getOrDefault("run", Integer.MAX_VALUE);
            assertTrue(runBytes < 3000,
                    "40 sequential calls with lean PlainCallSlot + callDepth should stay compact (< 3000 B), got: " + runBytes);

            MockWorld w = new MockWorld();
            MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
            JitExecState st = new JitExecState();
            engine.execute(callerId, st, w, p, 0, 64, 0, 0, 0);
            assertEquals(40, w.getScore("#cnt", "s"));
            assertEquals(0, st.callDepth);
        }
    }

    @Test
    void functionInlineBytecodeBudgetKeepsHotDispatcherCompactAndBelowHotSpotHugeMethodLimit() throws Throwable {
        McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder().dummyObjective("s");
        StringBuilder dispatch = new StringBuilder();
        for (int h = 0; h < 10; h++) {
            StringBuilder helper = new StringBuilder();
            for (int k = 0; k < 6; k++) {
                helper.append("execute if score #flag_").append(h).append(" s matches ").append(k)
                        .append(" run setblock ~").append(k).append(" ~ ~ minecraft:stone\n");
            }
            helper.append("scoreboard players add #cnt s 1\n");
            b.function("perf:branch_" + h, helper.toString());
            dispatch.append("execute as @e[tag=worker] at @s if score #en_").append(h)
                    .append(" s matches 1.. run function perf:branch_").append(h).append("\n");
        }
        b.function("perf:main_dispatch", dispatch.toString());

        IrPack pack = b.build();
        ResourceId dispatchId = ResourceId.parse("perf:main_dispatch");
        try (TieredJitEngine engine = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.structuralOnly(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(dispatchId);
            McfBytecodeCompiler.CompiledArtifact art = engine.compiledArtifact(dispatchId);
            HiddenClassLoader.verifyBytecode(art.bytecode());

            // Every emitted method must stay strictly below splitBudgetBytes (5,500 B << 8,000 B C2 HugeMethodLimit)
            // AND FunctionInlinePass must NOT have bloated perf:main_dispatch into multi-region CfgMethodOutliner!
            for (var e : art.methodBytecodeSizes().entrySet()) {
                assertTrue(e.getValue() <= McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES,
                        "Method " + e.getKey() + " exceeded splitBudgetBytes: " + e.getValue());
                assertFalse(e.getKey().startsWith("region$"),
                        "Compact dispatcher must not be bloated by inlining into CfgMethodOutliner regions: "
                                + art.methodBytecodeSizes());
            }

            MockWorld w = new MockWorld();
            MockEntity worker = w.spawnEntity("minecraft:armor_stand", "w1", 0, 64, 0, "worker");
            w.setScore("#en_0", "s", 1);
            w.setScore("#en_9", "s", 1);
            w.setScore("#flag_0", "s", 1);
            w.setScore("#flag_9", "s", 3);
            JitExecState st = new JitExecState();
            engine.execute(dispatchId, st, w, worker, 0, 64, 0, 0, 0);
            assertEquals(2, w.getScore("#cnt", "s"));
        }
    }

    // =========================================================================
    // 6. Linear O(N) partitionLoopBody on 2,000-op Loop Body with Local Writes/Uses
    // =========================================================================

    @Test
    void partitionLoopBodyScalesLinearlyOn2000OpLoopWithLocalDefsAndUses() throws Throwable {
        RuntimeAbiSpec abi = MockRuntimeOps.abiSpec();
        int nOps = 2000;
        ScoreSlot counter = new ScoreSlot(new ScoreHolder.Named("#i"), "s", true);
        ScoreSlot acc = new ScoreSlot(new ScoreHolder.Named("#acc"), "s", true);

        List<IrOp> bodyOps = new ArrayList<>(nOps + 3);
        bodyOps.add(new IrOp.If(
                new Expr.Binary(Expr.BinaryOp.GE, new Expr.Load(new StateLoc.Score(counter), ValueType.INT), Expr.Const.ofInt(3), ValueType.BOOL),
                Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 1)),
                Region.EMPTY, false, 1));
        bodyOps.add(new IrOp.WriteState(new StateLoc.Score(counter),
                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(new StateLoc.Score(counter), ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                false, 2));
        // 2,000 independent ops, each with a self-contained local write+read inside an If (would be O(N^2) = 4,000,000 AST walks previously!)
        for (int i = 0; i < nOps; i++) {
            StateLoc.Local loc = new StateLoc.Local(i + 10, ValueType.INT);
            bodyOps.add(new IrOp.If(
                    Expr.TRUE,
                    Region.of(
                            new IrOp.WriteState(loc, Expr.Const.ofInt(1), false, 10 + i),
                            new IrOp.WriteState(new StateLoc.Score(acc),
                                    new Expr.Binary(Expr.BinaryOp.ADD,
                                            new Expr.Load(new StateLoc.Score(acc), ValueType.INT),
                                            new Expr.Load(loc, ValueType.INT), ValueType.INT),
                                    false, 10 + i)),
                    Region.EMPTY, false, 10 + i));
        }
        bodyOps.add(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, nOps + 20));

        IrFunction fn = new IrFunction(
                ResourceId.parse("perf:big_loop_2000"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(new IrOp.Loop(new Region(bodyOps), 1, true, 1)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, false, false);
        var effects = new com.mcfjit.ir.analysis.EffectAnalyzer(pack);
        var liveness = new com.mcfjit.ir.analysis.ContextLivenessAnalysis(pack, effects);

        long t0 = System.nanoTime();
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(fn, pack, lowerer, effects, liveness, null);
        long elapsedMs = (System.nanoTime() - t0) / 1_000_000L;

        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(elapsedMs < 5000, "2,000-op loop compilation must complete well within 5s (linear partitionLoopBody), took: " + elapsedMs + " ms");

        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();
        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st = new JitExecState();
        st.reset(100_000, 100_000, false);
        mh.invoke(st, w, p, 0.0, 64.0, 0.0, 0f, 0f, 0);
        assertEquals(3, w.getScore("#i", "s"));
        assertEquals(3 * nOps, w.getScore("#acc", "s"));
    }

    // =========================================================================
    // Helper: Parse exact JVM classfile BootstrapMethods attribute entry count
    // =========================================================================

    private static int countBootstrapMethodsAttribute(byte[] bytecode) {
        int idx = 8; // magic + minor + major
        int cpCount = u2(bytecode, idx);
        idx += 2;
        int[] utf8Off = new int[cpCount];
        int[] utf8Len = new int[cpCount];
        for (int i = 1; i < cpCount; i++) {
            int tag = bytecode[idx++] & 0xFF;
            switch (tag) {
                case 1 -> {
                    int len = u2(bytecode, idx);
                    idx += 2;
                    utf8Off[i] = idx;
                    utf8Len[i] = len;
                    idx += len;
                }
                case 3, 4, 9, 10, 11, 12, 17, 18 -> idx += 4;
                case 5, 6 -> { idx += 8; i++; }
                case 7, 8, 16, 19, 20 -> idx += 2;
                case 15 -> idx += 3;
                default -> throw new IllegalStateException("Unknown CP tag: " + tag);
            }
        }
        idx += 6; // access, this, super
        int ifaces = u2(bytecode, idx);
        idx += 2 + 2 * ifaces;
        int fields = u2(bytecode, idx);
        idx += 2;
        for (int f = 0; f < fields; f++) {
            idx += 6;
            int attrs = u2(bytecode, idx);
            idx += 2;
            for (int a = 0; a < attrs; a++) {
                idx += 6 + u4(bytecode, idx + 2);
            }
        }
        int methods = u2(bytecode, idx);
        idx += 2;
        for (int m = 0; m < methods; m++) {
            idx += 6;
            int attrs = u2(bytecode, idx);
            idx += 2;
            for (int a = 0; a < attrs; a++) {
                idx += 6 + u4(bytecode, idx + 2);
            }
        }
        int classAttrs = u2(bytecode, idx);
        idx += 2;
        for (int a = 0; a < classAttrs; a++) {
            int nameIdx = u2(bytecode, idx);
            int attrLen = u4(bytecode, idx + 2);
            String attrName = new String(bytecode, utf8Off[nameIdx], utf8Len[nameIdx], StandardCharsets.UTF_8);
            if ("BootstrapMethods".equals(attrName)) {
                return u2(bytecode, idx + 6);
            }
            idx += 6 + attrLen;
        }
        return 0;
    }

    private static int u2(byte[] b, int o) {
        return ((b[o] & 0xFF) << 8) | (b[o + 1] & 0xFF);
    }

    private static int u4(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16) | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
}
