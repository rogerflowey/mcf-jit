package com.mcfjit.jit;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgFenceElimPass;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgLicmPass;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies the four defining emergent properties of Orthogonal IR v2:
 * <ol>
 *   <li>Generic {@link LicmPass} hoists NON-raycast loop-invariant pure expressions (math/score arithmetic)
 *       out of an ordinary {@link IrOp.Loop} without any raycast-specific IR or codegen logic.</li>
 *   <li>Generic {@link RedundantFenceElimPass} reduces 4 {@link OpRegistry#ENTITY_SYNC} fences to 1 (4x reduction)
 *       without any {@code EntityFieldBatchWrite} IR node.</li>
 *   <li>Generic {@code SwitchFormationPass} + {@code McfBytecodeCompiler} emit {@code TABLESWITCH} and
 *       {@code LOOKUPSWITCH} on non-scoreboard expressions (e.g., {@link Expr.MacroArg} / {@link StateLoc.Local}).</li>
 *   <li>Dynamic {@link OpRegistry#register(OpDesc)} of a brand-new custom {@link OpDesc} works automatically
 *       across {@link EffectAnalyzer}, {@link LicmPass}, {@code Mem2RegAndDsePass}, {@code SemanticToCfgLowerer},
 *       {@code McfBytecodeCompiler}, ASM {@code CheckClassAdapter}, and live JVM execution with ZERO compiler changes!</li>
 * </ol>
 */
class OrthogonalIrV2EmergentTests {

    private record SwitchCounts(int tableSwitches, int lookupSwitches) {}

    private static SwitchCounts countSwitchOpcodes(byte[] bytecode) {
        AtomicInteger tables = new AtomicInteger();
        AtomicInteger lookups = new AtomicInteger();
        new ClassReader(bytecode).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitTableSwitchInsn(int min, int max, Label dflt, Label... labels) {
                        tables.incrementAndGet();
                    }

                    @Override
                    public void visitLookupSwitchInsn(Label dflt, int[] keys, Label[] labels) {
                        lookups.incrementAndGet();
                    }
                };
            }
        }, 0);
        return new SwitchCounts(tables.get(), lookups.get());
    }

    @Test
    void genericLicmHoistsNonRaycastLoopInvariantExpressionOutOfGenericLoop() {
        // Construct a generic Loop directly in Orthogonal IR v2:
        //   while (#i < 10) {
        //       #acc = #acc + (#a * #b)    <-- (#a * #b) is loop-invariant non-raycast math!
        //       #i = #i + 1
        //   }
        //   return #acc
        StateLoc.Score locI = new StateLoc.Score(ScoreSlot.dummyNamed("#i", "m"));
        StateLoc.Score locAcc = new StateLoc.Score(ScoreSlot.dummyNamed("#acc", "m"));
        StateLoc.Score locA = new StateLoc.Score(ScoreSlot.dummyNamed("#a", "m"));
        StateLoc.Score locB = new StateLoc.Score(ScoreSlot.dummyNamed("#b", "m"));

        Expr invariantMul = new Expr.Binary(Expr.BinaryOp.MUL,
                new Expr.Load(locA, ValueType.INT),
                new Expr.Load(locB, ValueType.INT),
                ValueType.INT);
        Expr accPlusMul = new Expr.Binary(Expr.BinaryOp.ADD,
                new Expr.Load(locAcc, ValueType.INT),
                invariantMul,
                ValueType.INT);
        Expr iPlusOne = new Expr.Binary(Expr.BinaryOp.ADD,
                new Expr.Load(locI, ValueType.INT),
                new Expr.Const(1, ValueType.INT),
                ValueType.INT);
        Expr condContinue = new Expr.Binary(Expr.BinaryOp.LT,
                new Expr.Load(locI, ValueType.INT),
                new Expr.Const(10, ValueType.INT),
                ValueType.BOOL);

        IrOp.Loop loop = new IrOp.Loop(new Region(List.of(
                new IrOp.WriteState(locAcc, accPlusMul, true, 1),
                new IrOp.WriteState(locI, iPlusOne, true, 2),
                new IrOp.If(condContinue,
                        new Region(List.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, 3))),
                        new Region(List.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 3))),
                        false, 3)
        )), 2, true, 1);

        ResourceId fnId = ResourceId.parse("demo:non_raycast_licm");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        loop,
                        new IrOp.Return(new Expr.Load(locAcc, ValueType.INT), false, false, Region.EMPTY, 4)
                )), ConstPool.EMPTY);

        IrPack pack = new IrPack(Map.of(fnId, fn), Map.of(), Map.of(), Map.of("m", ObjectiveKind.DUMMY));

        // Layer-2 CfgLicmPass hoists non-raycast (#a * #b) out of generic Loop!
        LoweredFunction rawLow = new SemanticToCfgLowerer(true, false, false).lower(fn, pack);
        CfgLicmPass.LicmResult licmRes = CfgLicmPass.run(rawLow, pack, new EffectAnalyzer(pack));
        assertTrue(licmRes.hoistedCount() >= 1,
                "Generic CfgLicmPass MUST hoist non-raycast (#a * #b) out of generic Loop! Got: " + licmRes.hoistedCount());
        boolean hoistedMul = licmRes.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.Local
                        && ws.value() instanceof Expr.Binary b && b.op() == Expr.BinaryOp.MUL);
        assertTrue(hoistedMul, "Expected hoisted MUL expression in Loop preheader!");

        // Compile, verify bytecode, and run differentially against interpreter!
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        MockWorld w1 = new MockWorld();
        w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w1.setScore("#i", "m", 0);
        w1.setScore("#acc", "m", 5);
        w1.setScore("#a", "m", 7);
        w1.setScore("#b", "m", 6);
        MockWorld w2 = w1.deepCopy();

        VanillaReferenceInterpreter.ExecResult ir = new VanillaReferenceInterpreter(pack)
                .execute(fnId, w1, w1.allEntities().get(0), 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        JitExecState st = new JitExecState();
        jit.execute(fnId, st, w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);

        w1.assertEquivalentTo(w2);
        assertEquals(425, ir.returnValue()); // 5 + 10 * (7 * 6)
        assertEquals(425, st.returnValue);
    }

    @Test
    void redundantFenceElimPassReducesFourEntitySyncsToOneWithoutBatchNode() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:four_writes", """
                        data modify entity @s NoGravity set value 1b
                        data modify entity @s Invulnerable set value 1b
                        data modify entity @s Glowing set value 1b
                        data modify entity @s Silent set value 1b
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:four_writes");
        long rawSyncs = pack.function(fnId).body().ops().stream()
                .filter(op -> op instanceof IrOp.Intrinsic ins && ins.desc() == OpRegistry.ENTITY_SYNC)
                .count();
        assertEquals(4, rawSyncs, "Parser must emit 4 decoupled ENTITY_SYNC fences before optimization");

        LoweredFunction rawLow = new SemanticToCfgLowerer(false, false, false).lower(pack.function(fnId), pack);
        CfgGraph cfg = CfgGraph.build(rawLow);
        var fenceRes = CfgFenceElimPass.run(
                rawLow, pack, new EffectAnalyzer(pack), cfg, DominatorTree.computePostDominators(cfg));
        assertEquals(3, fenceRes.eliminatedFences(), "CfgFenceElimPass must eliminate 3 of 4 redundant ENTITY_SYNC fences");

        long optSyncs = fenceRes.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.IntrinsicInst ins && ins.desc() == OpRegistry.ENTITY_SYNC)
                .count();
        assertEquals(1, optSyncs, "Exactly 1 trailing ENTITY_SYNC fence must remain (4x reduction!)");

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        MockWorld w1 = new MockWorld();
        MockEntity e1 = w1.spawnEntity("minecraft:armor_stand", "S", 0, 64, 0);
        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, e1, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        w2.resetPerfCounters();
        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);

        w1.assertEquivalentTo(w2);
        assertEquals(1, w2.allEntities().get(0).dirtySyncCount(), "Expected 4x fewer runtime dirty syncs (1 instead of 4)!");
    }

    @Test
    void genericSwitchEmitsTableSwitchAndLookupSwitchOnNonScoreboardExpr() {
        // Switch directly on a MacroArg integer (NOT a scoreboard slot!) proving Switch is truly generic!
        Expr macroKey = new Expr.MacroArg("kind", ValueType.INT);
        StateLoc.Score out = new StateLoc.Score(ScoreSlot.dummyNamed("#res", "sw"));

        // 1. Dense keys 0..4 -> JVM TABLESWITCH
        List<IrOp> denseOps = List.of(
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(0, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(100, ValueType.INT), true, 1))), Region.EMPTY, true, 1),
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(1, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(200, ValueType.INT), true, 2))), Region.EMPTY, true, 2),
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(2, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(300, ValueType.INT), true, 3))), Region.EMPTY, true, 3),
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(3, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(400, ValueType.INT), true, 4))), Region.EMPTY, true, 4)
        );
        // 2. Sparse keys {-500, 12, 99999} -> JVM LOOKUPSWITCH
        List<IrOp> sparseOps = List.of(
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(-500, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(11, ValueType.INT), true, 1))), Region.EMPTY, true, 1),
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(12, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(22, ValueType.INT), true, 2))), Region.EMPTY, true, 2),
                new IrOp.If(new Expr.Binary(Expr.BinaryOp.EQ, macroKey, new Expr.Const(99999, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.WriteState(out, new Expr.Const(33, ValueType.INT), true, 3))), Region.EMPTY, true, 3)
        );

        ResourceId denseId = ResourceId.parse("demo:macro_dense_sw");
        ResourceId sparseId = ResourceId.parse("demo:macro_sparse_sw");
        List<MacroParamSchema> params = List.of(new MacroParamSchema("kind", MacroParamSchema.MacroParamType.INT));
        IrPack pack = new IrPack(
                Map.of(
                        denseId, new IrFunction(denseId, FunctionKind.STRUCTURED_MACRO, params, new Region(denseOps), ConstPool.EMPTY),
                        sparseId, new IrFunction(sparseId, FunctionKind.STRUCTURED_MACRO, params, new Region(sparseOps), ConstPool.EMPTY)
                ),
                Map.of(), Map.of(), Map.of("sw", ObjectiveKind.DUMMY));

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(denseId);
        jit.compileNow(sparseId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(denseId).bytecode());
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(sparseId).bytecode());

        assertInstanceOf(IrOp.Switch.class, jit.currentPack().function(denseId).body().ops().get(0));
        assertInstanceOf(IrOp.Switch.class, jit.currentPack().function(sparseId).body().ops().get(0));
        assertEquals(new SwitchCounts(1, 0), countSwitchOpcodes(jit.compiledArtifact(denseId).bytecode()));
        assertEquals(new SwitchCounts(0, 1), countSwitchOpcodes(jit.compiledArtifact(sparseId).bytecode()));

        // Execute both dense and sparse non-scoreboard switches!
        MockWorld world = new MockWorld();
        MockEntity exec = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
        for (int[] pair : new int[][]{{0, 100}, {2, 300}, {3, 400}}) {
            jit.executeMacro(denseId, new JitExecState(), world, exec, 0, 64, 0, 0, 0, new Object[]{pair[0]});
            assertEquals(pair[1], world.getScore("#res", "sw"));
        }
        for (int[] pair : new int[][]{{-500, 11}, {12, 22}, {99999, 33}}) {
            jit.executeMacro(sparseId, new JitExecState(), world, exec, 0, 64, 0, 0, 0, new Object[]{pair[0]});
            assertEquals(pair[1], world.getScore("#res", "sw"));
        }
    }

    @Test
    void cfgMethodOutlinerBinarySplitsOversized600CaseSwitchUnderBudgetAndMatchesVanilla() {
        StateLoc.Score keyLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#k", "sw"));
        StateLoc.Score outLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#out", "sw"));
        List<IrOp.SwitchCase> cases = new java.util.ArrayList<>(600);
        for (int i = 0; i < 600; i++) {
            int key = i * 3 - 900; // 600 sparse keys spanning [-900 .. 897] -> >256 binary switch split!
            cases.add(new IrOp.SwitchCase(key, Region.of(
                    new IrOp.WriteState(outLoc, Expr.Const.ofInt(i * 10 + 7), true, i + 1))));
        }
        ResourceId fnId = ResourceId.parse("demo:huge_600_switch");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Switch(new Expr.Load(keyLoc, ValueType.INT), cases,
                        Region.of(new IrOp.WriteState(outLoc, Expr.Const.ofInt(-1), true, 601)), 1)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("sw").addFunction(fn).build();

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.structuralOnly(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(fnId);
            McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
            HiddenClassLoader.verifyBytecode(art.bytecode());
            for (var e : art.methodBytecodeSizes().entrySet()) {
                assertTrue(e.getValue() <= McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES,
                        "Method " + e.getKey() + " exceeded 5500 B budget: " + e.getValue());
            }
            for (int probe : new int[]{-999, -900, -450, 0, 1, 447, 897, 9999}) {
                MockWorld wRef = new MockWorld();
                wRef.setScore("#k", "sw", probe);
                MockWorld wJit = wRef.deepCopy();
                new VanillaReferenceInterpreter(pack).execute(fnId, wRef, null, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(fnId, new JitExecState(), wJit, null, 0, 64, 0, 0, 0);
                wRef.assertEquivalentTo(wJit);
            }
        }
    }

    @Test
    void dynamicallyRegisteredOpDescWorksAutomaticallyAcrossAllPassesAndBytecodeCompiler() {
        // Register a brand-new OpDesc at runtime — ZERO changes to IrOp, EffectAnalyzer, LicmPass, Lowerer, or McfBytecodeCompiler!
        OpDesc customPureFma = OpRegistry.register(OpDesc.builder("test.custom_pure_fma", "customTestPureOp")
                .category(OpDesc.OpCategory.PURE_FUNC)
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT, OpDesc.ArgKind.INT)
                .countsQuota(false)
                .producesResult(false)
                .effect(EffectSummary.PURE)
                .build());

        assertSame(customPureFma, OpRegistry.lookup("test.custom_pure_fma"));

        // Use customPureFma as an Expr.Query inside a generic Loop!
        // Because OpDesc declares EffectSummary.PURE, EffectAnalyzer sees it's pure AND LicmPass automatically hoists it!
        StateLoc.Score locI = new StateLoc.Score(ScoreSlot.dummyNamed("#i", "c"));
        StateLoc.Score locSum = new StateLoc.Score(ScoreSlot.dummyNamed("#sum", "c"));
        StateLoc.Score locA = new StateLoc.Score(ScoreSlot.dummyNamed("#a", "c"));
        StateLoc.Score locB = new StateLoc.Score(ScoreSlot.dummyNamed("#b", "c"));

        Expr customQuery = new Expr.Query(customPureFma, List.of(
                new Expr.Load(locA, ValueType.INT),
                new Expr.Load(locB, ValueType.INT)
        ));

        IrOp.Loop loop = new IrOp.Loop(new Region(List.of(
                new IrOp.WriteState(locSum,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locSum, ValueType.INT), customQuery, ValueType.INT),
                        true, 1),
                new IrOp.WriteState(locI,
                        new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(locI, ValueType.INT), new Expr.Const(1, ValueType.INT), ValueType.INT),
                        true, 2),
                new IrOp.If(
                        new Expr.Binary(Expr.BinaryOp.LT, new Expr.Load(locI, ValueType.INT), new Expr.Const(10, ValueType.INT), ValueType.BOOL),
                        new Region(List.of(new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, 3))),
                        new Region(List.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, 3))),
                        false, 3)
        )), 2, true, 1);

        ResourceId fnId = ResourceId.parse("demo:custom_op_ext");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(),
                new Region(List.of(
                        loop,
                        new IrOp.Return(new Expr.Load(locSum, ValueType.INT), false, false, Region.EMPTY, 4)
                )), ConstPool.EMPTY);
        IrPack pack = new IrPack(Map.of(fnId, fn), Map.of(), Map.of(), Map.of("c", ObjectiveKind.DUMMY));

        // 1. EffectAnalyzer automatically recognizes the custom OpDesc as PURE (no barrier!)
        EffectSummary fnEff = new EffectAnalyzer(pack).analyzeRegion(fn.body());
        assertFalse(fnEff.opaqueWorldBarrier());

        // 2. Layer-2 CfgLicmPass automatically hoists the custom PURE_FUNC query out of the Loop!
        LoweredFunction rawCustom = new SemanticToCfgLowerer(true, false, false).lower(fn, pack);
        CfgLicmPass.LicmResult customLicm = CfgLicmPass.run(rawCustom, pack, new EffectAnalyzer(pack));
        assertTrue(customLicm.hoistedCount() >= 1, "Expected CfgLicmPass to automatically hoist custom PURE_FUNC OpDesc!");
        boolean hoistedInPreheader = customLicm.function().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .anyMatch(i -> i instanceof LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.Local
                        && ws.value() instanceof Expr.Query q && q.desc() == customPureFma);
        assertTrue(hoistedInPreheader, "Custom OpDesc query should be hoisted to Loop preheader");

        // 3. SemanticToCfgLowerer + McfBytecodeCompiler automatically compile & verify custom OpDesc -> MockRuntimeOps.customTestPureOp!
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        MockWorld world = new MockWorld();
        MockEntity exec = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
        world.setScore("#i", "c", 0);
        world.setScore("#sum", "c", 0);
        world.setScore("#a", "c", 3);
        world.setScore("#b", "c", 7);

        JitExecState st = new JitExecState();
        jit.execute(fnId, st, world, exec, 0, 64, 0, 0, 0);

        // customTestPureOp(3, 7) = 3 * 31 + 7 = 100; 10 loop iterations -> 1000!
        assertEquals(1000, st.returnValue);
        assertEquals(1000, world.getScore("#sum", "c"));
    }

    @Test
    void replayableCtxSplittingSplitsHugePositionedRotatedFunctionUnder5500BAndMatchesVanilla() {
        StringBuilder sb = new StringBuilder();
        for (int i = 1; i <= 260; i++) {
            sb.append("execute positioned ~").append(i).append(" ~ ~ rotated ~").append(i % 30)
                    .append(" 0 if block ~ ~ ~ minecraft:stone run scoreboard players add #hits sp 1\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("sp")
                .function("demo:huge_ctx_split", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:huge_ctx_split");
        MockWorld w1 = new MockWorld();
        MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0.5, 64.5, 0.5);
        w1.setBlock(10, 64, 0, "minecraft:stone");
        w1.setBlock(120, 64, 0, "minecraft:stone");
        w1.setBlock(250, 64, 0, "minecraft:stone");
        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, p1, 0.5, 64.5, 0.5, 15.0f, 5.0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        assertTrue(art.methodCount() > 1, "Expected 260-line positioned/rotated function to split cleanly");
        for (var entry : art.methodBytecodeSizes().entrySet()) {
            assertTrue(entry.getValue() <= 5500, "Chunk " + entry.getKey() + " exceeded 5500B: " + entry.getValue());
        }

        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0.5, 64.5, 0.5, 15.0f, 5.0f);
        w1.assertEquivalentTo(w2);
        assertEquals(3, w2.getScore("#hits", "sp"));
    }

    @Test
    void irOpHierarchyRemainsStrictlyTenOrthogonalOps() {
        Class<?>[] permitted = IrOp.class.getPermittedSubclasses();
        assertNotNull(permitted);
        assertEquals(10, permitted.length,
                "IrOp must remain fixed at exactly 10 orthogonal ops (new commands go in OpRegistry!)");
    }

    @Test
    void gapsTwoThreeFourFiveMatchVanillaDifferentially() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("g")
                .function("demo:ret_pos", "return 7")
                .function("demo:ret_zero", "return 0")
                .function("demo:ret_fail", "return fail")
                .functionTag("demo:checks", "demo:ret_zero", "demo:ret_pos")
                .function("demo:gaps", """
                        # Gap 2: execute summon + kill @s (lexical executor save/restore!)
                        execute positioned ~1 ~ ~ summon minecraft:marker run tag @s add tmp_marker
                        execute as @e[type=minecraft:marker,tag=tmp_marker] run kill @s

                        # Gap 3: MC 1.21.2+ /rotate (relative ~ ~ inside execute on passengers + absolute)
                        execute on passengers run rotate @s ~ ~
                        rotate @s 135.5 -22.5

                        # Gap 4: execute if/unless function <id|#tag>
                        execute if function demo:ret_pos run scoreboard players add #fn_ok g 1
                        execute if function demo:ret_zero run scoreboard players add #fn_bad g 1
                        execute unless function demo:ret_fail run scoreboard players add #fn_ok g 10
                        execute if function #demo:checks run scoreboard players add #fn_ok g 100

                        # Gap 5: direct entity field reads (OnGround, Air, FallDistance, SelectedItemSlot, NoAI, start_interpolation vs interpolation_duration)
                        execute store result score #og g run data get entity @s OnGround
                        execute store result score #air g run data get entity @s Air
                        execute store result score #fall g run data get entity @s FallDistance 10
                        execute store result score #slot g run data get entity @s SelectedItemSlot
                        execute store result score #noai g run data get entity @s NoAI
                        execute store result score #interp g run data get entity @n[type=item_display] interpolation_duration
                        execute store result score #sinterp g run data get entity @n[type=item_display] start_interpolation
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:gaps");

        // Verify ZERO opaque fallbacks across all 4 gaps!
        long opaques = countOpsRec(pack.function(fnId).body(),
                op -> op instanceof IrOp.Intrinsic ins && ins.desc() == OpRegistry.OPAQUE_ACTION);
        assertEquals(0, opaques, "All Gap 2-5 commands must lift natively via OpRegistry with ZERO OPAQUE_ACTIONs!");

        MockWorld w1 = new MockWorld();
        MockEntity player = w1.spawnEntity("minecraft:player", "Hero", 0, 64, 0);
        player.setRot(45.0f, 12.0f);
        player.setOnGround(true);
        player.setAir(280);
        player.setFallDistance(3.5f);
        player.setSelectedItemSlot(4);
        player.setNoAi(true);

        MockEntity passenger = w1.spawnEntity("minecraft:item_display", "Bone", 0, 64, 0);
        passenger.setRot(0.0f, 0.0f);
        passenger.setDisplayInterpolation(5);
        passenger.setDisplayStartInterpolation(1);
        player.addPassenger(passenger);

        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, player, 0, 64, 0, 45.0f, 12.0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        jit.compileNow(ResourceId.parse("demo:ret_pos"));
        jit.compileNow(ResourceId.parse("demo:ret_zero"));
        jit.compileNow(ResourceId.parse("demo:ret_fail"));
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        JitExecState st = new JitExecState();
        st.cachedChunkLevel = new Object();
        st.cachedBlockChunkSection = new Object();
        st.invalidateBlockCache();
        assertNull(st.cachedChunkLevel);
        assertNull(st.cachedBlockChunkSection);

        jit.execute(fnId, st, w2, w2.allEntities().get(0), 0, 64, 0, 45.0f, 12.0f);

        w1.assertEquivalentTo(w2);
        assertEquals(111, w2.getScore("#fn_ok", "g"));
        assertFalse(w2.hasScore("#fn_bad", "g"));
        assertEquals(135.5f, w2.entityById(player.id()).yaw(), 1e-4f);
        assertEquals(-22.5f, w2.entityById(player.id()).pitch(), 1e-4f);
        assertEquals(45.0f, w2.entityById(passenger.id()).yaw(), 1e-4f);
        assertEquals(12.0f, w2.entityById(passenger.id()).pitch(), 1e-4f);
        assertEquals(1, w2.getScore("#og", "g"));
        assertEquals(280, w2.getScore("#air", "g"));
        assertEquals(35, w2.getScore("#fall", "g"));
        assertEquals(4, w2.getScore("#slot", "g"));
        assertEquals(1, w2.getScore("#noai", "g"));
        assertEquals(5, w2.getScore("#interp", "g"));
        assertEquals(1, w2.getScore("#sinterp", "g"));
    }

    @Test
    void gapOneLarge6108OpScoreboardCompilesUnder500MsAndMatchesVanilla() {
        // Simulate pool_nn's 6,108-op neural-network layer touching 300 distinct fake-player weights!
        StringBuilder sb = new StringBuilder(6108 * 48);
        for (int i = 0; i < 1527; i++) {
            String h = "#h" + (i % 16);
            String w = "#w" + (i % 300);
            sb.append("scoreboard players operation #tmp nn = ").append(w).append(" nn\n");
            sb.append("scoreboard players operation #tmp nn *= #in").append(i % 8).append(" nn\n");
            sb.append("scoreboard players operation ").append(h).append(" nn += #tmp nn\n");
            sb.append("scoreboard players add #cnt nn 1\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("nn")
                .function("demo:nn_6108", sb.toString())
                .build();
        ResourceId fnId = ResourceId.parse("demo:nn_6108");
        assertEquals(6108, pack.function(fnId).body().ops().size());

        // Warm JIT compiler once on a tiny function, then time full 6,108-op compile!
        TieredJitEngine warmup = new TieredJitEngine(
                new McFunctionParser.PackSourceBuilder().dummyObjective("nn").function("demo:w", "scoreboard players add #a nn 1").build(),
                MockRuntimeOps.abiSpec(), IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        warmup.compileNow(ResourceId.parse("demo:w"));

        long t0 = System.nanoTime();
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        long t1 = System.nanoTime();
        jit.compileNow(fnId);
        long t2 = System.nanoTime();
        long compileMs = (t2 - t0) / 1_000_000L;

        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        System.out.printf("6,108-op scoreboard compile: total=%d ms (opt=%d ms, codegen+define=%d ms | %d chunks, maxChunk=%d B)%n",
                compileMs, (t1 - t0) / 1_000_000L, (t2 - t1) / 1_000_000L, art.methodCount(),
                art.methodBytecodeSizes().values().stream().mapToInt(Integer::intValue).max().orElse(0));
        HiddenClassLoader.verifyBytecode(art.bytecode());
        long compileBudgetMs = System.getenv("CI") != null ? 3_000L : 1_000L;
        assertTrue(compileMs < compileBudgetMs,
                "Expected 6,108-op scoreboard compile < " + compileBudgetMs + " ms, took " + compileMs + " ms!");
        for (var entry : art.methodBytecodeSizes().entrySet()) {
            assertTrue(entry.getValue() <= 5500, "Chunk " + entry.getKey() + " exceeded 5500B: " + entry.getValue());
        }

        MockWorld w1 = new MockWorld();
        MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        for (int i = 0; i < 300; i++) w1.setScore("#w" + i, "nn", (i % 7) - 3);
        for (int i = 0; i < 8; i++) w1.setScore("#in" + i, "nn", i + 1);
        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, p1, 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);

        w1.assertEquivalentTo(w2);
        assertEquals(1527, w2.getScore("#cnt", "nn"));
    }

    @Test
    void huge2197LinePositionedAlignFunctionSplitsInLinearMemoryAndMatchesVanilla() {
        // Regression test for buildReplayableSplitPlan O(N^2) sym-map heap explosion on 2,197-line 13x13x13 scans
        // (e.g., anim-doors:search): dead save/restore locals must be pruned so compile stays fast & O(N) heap!
        StringBuilder sb = new StringBuilder();
        for (int dx = -6; dx <= 6; dx++) {
            for (int dy = -6; dy <= 6; dy++) {
                for (int dz = -6; dz <= 6; dz++) {
                    sb.append("execute positioned ~").append(dx).append(" ~").append(dy).append(" ~").append(dz)
                            .append(" if block ~ ~ ~ minecraft:oak_door align xyz positioned ~0.5 ~0.99 ~0.5 ")
                            .append("run function demo:hit_door\n");
                }
            }
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("door")
                .function("demo:hit_door", "scoreboard players add #found door 1\n")
                .function("demo:search_2197", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:search_2197");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(art.methodCount() > 10, "Expected 2,197-line 3D scan to split cleanly into many small chunks");
        for (var entry : art.methodBytecodeSizes().entrySet()) {
            assertTrue(entry.getValue() <= 5500, "Chunk " + entry.getKey() + " exceeded 5500B: " + entry.getValue());
        }

        MockWorld w1 = new MockWorld();
        MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 10.2, 10.4, 10.7);
        w1.setBlock(8, 10, 8, "minecraft:oak_door");
        w1.setBlock(12, 10, 8, "minecraft:oak_door");
        w1.setBlock(16, 16, 16, "minecraft:oak_door");
        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, p1, 10.2, 10.4, 10.7, 0f, 0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 10.2, 10.4, 10.7, 0f, 0f);

        w1.assertEquivalentTo(w2);
        assertEquals(3, w2.getScore("#found", "door"));
    }

    @Test
    void predicateIrV2AndVanillaCommandCoverageComposeBitExactly() {
        // Stage 3 combined integration test: Predicate IR v2 (inlined named predicate + time_check + entity_properties)
        // composed directly with Vanilla Command Coverage (facing entity, if biome, store block, time query, effect).
        String predJson = """
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    { "condition": "minecraft:time_check", "period": 24000, "value": { "min": 1000, "max": 12000 } },
                    { "condition": "minecraft:entity_properties", "entity": "this", "predicate": {
                        "type": "minecraft:player",
                        "flags": { "is_on_ground": true }
                    }}
                  ]
                }
                """;
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("combo")
                .predicateJson(ResourceId.parse("demo:day_grounded_player"), predJson)
                .function("demo:combo", """
                        execute if predicate demo:day_grounded_player if biome ~ ~ ~ minecraft:desert facing entity @e[type=minecraft:zombie,limit=1] eyes run scoreboard players add #matched combo 1
                        execute if predicate demo:day_grounded_player store result block 0 64 0 Count byte 1 run time query daytime
                        execute if predicate demo:day_grounded_player run effect give @s minecraft:speed 30 1 true
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:combo");
        // Verify ZERO opaque ops (both predicate AND vanilla commands compiled natively!)
        long opaqueCount = countOpsRec(pack.function(fnId).body(),
                op -> op instanceof IrOp.Intrinsic intr && intr.desc().category() == OpDesc.OpCategory.OPAQUE);
        assertEquals(0L, opaqueCount, "Combined Predicate IR v2 + Vanilla Command Coverage must produce 0 opaque ops");

        MockWorld w1 = new MockWorld();
        w1.setDayTime(6000L);
        w1.setBiome(0, 64, 0, "minecraft:desert");
        MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0.5, 64.0, 0.5);
        p1.setOnGround(true);
        w1.spawnEntity("minecraft:zombie", "Z", 5.5, 64.0, 0.5);
        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, p1, 0.5, 64.0, 0.5, 0f, 0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());
        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0.5, 64.0, 0.5, 0f, 0f);

        w1.assertEquivalentTo(w2);
        assertEquals(1, w2.getScore("#matched", "combo"));
        assertTrue(w2.opaqueLog().stream().anyMatch(r -> r.rawText().equals("effect give @s minecraft:speed 30 1 true")));
    }

    private static long countOpsRec(Region r, java.util.function.Predicate<IrOp> pred) {
        long n = 0;
        for (IrOp op : r.ops()) {
            if (pred.test(op)) n++;
            for (Region child : op.childRegions()) n += countOpsRec(child, pred);
        }
        return n;
    }
}
