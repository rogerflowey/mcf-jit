package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code TopLevelOutliner}'s O(N) linear chunking and direct range-partitioned
 * switch outlining across real-world giant-function shapes (pool_nn, sky_void_scan,
 * animated_doors, guns_plus_plus 256-way switch) plus quota/return/macro/fallback safety.
 */
class TopLevelOutlinerTest {

    @Test
    void giantStraightLineScoreNetworkCompilesFastWithoutTrampolineAndMatchesVanilla() {
        // pool_nn archetype: 2,400+ ops touching >200 distinct fake-player weights
        StringBuilder sb = new StringBuilder();
        sb.append("scoreboard players set #div1 nn 1111\n");
        sb.append("scoreboard players set #x0 nn 3210\n");
        sb.append("scoreboard players set #acc nn 0\n");
        for (int i = 0; i < 300; i++) {
            sb.append("scoreboard players set #w_").append(i).append(" nn ").append((i * 37 - 5000)).append('\n');
            sb.append("scoreboard players operation #w_").append(i).append(" nn *= #x0 nn\n");
            sb.append("scoreboard players operation #w_").append(i).append(" nn /= #div1 nn\n");
            sb.append("scoreboard players operation #acc nn += #w_").append(i).append(" nn\n");
            sb.append("scoreboard players set #b_").append(i).append(" nn ").append((i * 13)).append('\n');
            sb.append("scoreboard players operation #acc nn += #b_").append(i).append(" nn\n");
            sb.append("execute if score #acc nn matches ..-100000 run scoreboard players add #acc nn 50000\n");
            sb.append("scoreboard players add #steps nn 1\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("nn")
                .function("demo:pool_nn", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:pool_nn");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);

        long t0 = System.nanoTime();
        jit.compileNow(fnId);
        long compileMs = (System.nanoTime() - t0) / 1_000_000L;

        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(compileMs < 5_000, "2,400-op straight-line NN should compile in <5s, took " + compileMs + "ms");
        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("chunk$")),
                "Expected direct chunk$ methods, got: " + art.methodBytecodeSizes().keySet());
        assertTrue(art.methodBytecodeSizes().keySet().stream().noneMatch(m -> m.startsWith("disp$")),
                "Expected zero CFG trampoline disp$ methods, got: " + art.methodBytecodeSizes().keySet());
        assertAllWithinBudget(art, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);

        MockWorld interp = new MockWorld();
        interp.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld actual = interp.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, interp, interp.allEntities().get(0), 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        JitExecState state = new JitExecState();
        state.reset(65536, 65536, false);
        jit.execute(fnId, state, actual, actual.allEntities().get(0), 0, 64, 0, 0, 0);
        interp.assertEquivalentTo(actual);
        assertEquals(300, actual.getScore("#steps", "nn"));
    }

    @Test
    void giantUnrolledBlockScanWithEarlyReturnCompilesLinearlyAndMatchesVanilla() {
        // sky_void_scan archetype: 2,662 positioned block-check + return commands
        StringBuilder sb = new StringBuilder();
        int idx = 0;
        for (int dx = -5; dx <= 5; dx++) {
            for (int dy = -5; dy <= 5; dy++) {
                for (int dz = -5; dz <= 5; dz++) {
                    sb.append(String.format(
                            "execute positioned ~%d ~%d ~%d if block ~ ~ ~ minecraft:sculk_catalyst run scoreboard players add #hits sc 1\n",
                            dx, dy, dz));
                    sb.append(String.format(
                            "execute if block ~%d ~%d ~%d minecraft:sculk_catalyst run return %d\n",
                            dx, dy, dz, idx + 1));
                    idx++;
                }
            }
        }
        assertEquals(1331, idx);
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("sc")
                .function("demo:find_catalyst", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:find_catalyst");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);

        long t0 = System.nanoTime();
        jit.compileNow(fnId);
        long compileMs = (System.nanoTime() - t0) / 1_000_000L;

        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(compileMs < 5_000, "2,662-line unrolled block scan must compile in <5s (O(N)), took " + compileMs + "ms");
        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("chunk$")),
                "Expected direct chunk$ methods, got: " + art.methodBytecodeSizes().keySet());
        assertAllWithinBudget(art, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);

        // Test early hit, late hit, and miss
        for (int[] blockPos : new int[][]{{5, 59, 5}, {15, 68, 15}, null}) {
            MockWorld interp = new MockWorld();
            interp.spawnEntity("minecraft:player", "P", 10, 64, 10);
            if (blockPos != null) {
                interp.setBlock(blockPos[0], blockPos[1], blockPos[2], "minecraft:sculk_catalyst");
            }
            MockWorld actual = interp.deepCopy();

            int expectedRet = new VanillaReferenceInterpreter(pack).execute(
                    fnId, interp, interp.allEntities().get(0), 10, 64, 10, 0, 0,
                    new VanillaReferenceInterpreter.ExecConfig(65536, 65536)).returnValue();
            JitExecState state = new JitExecState();
            state.reset(65536, 65536, false);
            jit.execute(fnId, state, actual, actual.allEntities().get(0), 10, 64, 10, 0, 0);

            interp.assertEquivalentTo(actual);
            assertEquals(blockPos != null, state.hasReturned);
            if (blockPos != null) {
                assertEquals(expectedRet, state.returnValue);
                assertEquals(1, actual.getScore("#hits", "sc"));
            } else {
                assertEquals(0, actual.getScore("#hits", "sc"));
            }
        }
    }

    @Test
    void giant256WayScoreSwitchUsesDirectRangeBucketsWithoutSpillTrampoline() {
        // guns_plus_plus bullet_5 archetype: 255 cases + >=256 trailing branch
        StringBuilder sb = new StringBuilder();
        for (int k = 1; k <= 255; k++) {
            sb.append("execute if score @s shotcounter matches ").append(k)
                    .append(" run scoreboard players set #out sw ").append(k * 17 + 3).append('\n');
        }
        sb.append("execute if score @s shotcounter matches 256.. run scoreboard players set #out sw 9999\n");

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("shotcounter")
                .dummyObjective("sw")
                .function("demo:bullet_5", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:bullet_5");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);

        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.contains("sw$")),
                "Expected direct switch bucket methods, got: " + art.methodBytecodeSizes().keySet());
        assertTrue(art.methodBytecodeSizes().keySet().stream().noneMatch(m -> m.startsWith("disp$")),
                "Expected zero CFG trampoline disp$ methods, got: " + art.methodBytecodeSizes().keySet());
        assertAllWithinBudget(art, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);

        for (int key : new int[]{0, 1, 63, 64, 128, 254, 255, 256, 400}) {
            MockWorld interp = new MockWorld();
            MockEntity e1 = interp.spawnEntity("minecraft:marker", "M", 0, 64, 0);
            interp.setScore(e1.name(), "shotcounter", key);
            MockWorld actual = interp.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(fnId, interp, e1, 0, 64, 0, 0, 0,
                    new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
            JitExecState state = new JitExecState();
            state.reset(65536, 65536, false);
            jit.execute(fnId, state, actual, actual.allEntities().get(0), 0, 64, 0, 0, 0);
            interp.assertEquivalentTo(actual);
        }
    }

    @Test
    void strictQuotaBailoutAcrossLinearChunksMatchesVanillaExactly() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 240; i++) {
            sb.append("scoreboard players add #cnt q 1\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("q")
                .function("demo:quota_chunks", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:quota_chunks");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true,
                TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        for (int quota : new int[]{1, 17, 95, 150, 239, 240, 500}) {
            MockWorld interp = new MockWorld();
            interp.spawnEntity("minecraft:player", "P", 0, 64, 0);
            MockWorld actual = interp.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(fnId, interp, interp.allEntities().get(0), 0, 64, 0, 0, 0,
                    new VanillaReferenceInterpreter.ExecConfig(quota, 65536));
            JitExecState state = new JitExecState();
            state.reset(quota, 65536, true);
            jit.execute(fnId, state, actual, actual.allEntities().get(0), 0, 64, 0, 0, 0);
            interp.assertEquivalentTo(actual);
        }
    }

    @Test
    void persistentCtxMutationFallsBackSafelyToCfgMethodOutliner() {
        // Synthetic IR function: permanently shifts CTX_X at op 0, then reads CTX_X across 220 ops.
        // TopLevelOutliner must recognize modifiedCtxMask != 0 and fall back cleanly to CfgMethodOutliner!
        List<IrOp> ops = new ArrayList<>(225);
        ops.add(new IrOp.WriteState(StateLoc.CTX_X, Expr.Const.ofDouble(42.0), false, 1));
        for (int i = 0; i < 220; i++) {
            ScoreSlot slot = new ScoreSlot(new ScoreHolder.Named("#s_" + (i % 8)), "cx", true);
            ops.add(new IrOp.WriteState(
                    new StateLoc.Score(slot),
                    Expr.add(
                            new Expr.Load(new StateLoc.Score(slot), ValueType.INT),
                            new Expr.Unary(Expr.UnaryOp.TO_INT, new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE), ValueType.INT),
                            ValueType.INT),
                    true, i + 2));
        }
        ResourceId fnId = ResourceId.parse("demo:ctx_shift");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(), new Region(ops), ConstPool.EMPTY);
        IrPack pack = new IrPack(Map.of(fnId, fn), Map.of(), Map.of(), Map.of("cx", ObjectiveKind.DUMMY));

        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, 2400, 1, true);
        jit.compileNow(fnId);
        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertAllWithinBudget(art, 2400);

        MockWorld interp = new MockWorld();
        interp.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld actual = interp.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, interp, interp.allEntities().get(0), 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        JitExecState state = new JitExecState();
        state.reset(65536, 65536, false);
        jit.execute(fnId, state, actual, actual.allEntities().get(0), 0, 64, 0, 0, 0);
        interp.assertEquivalentTo(actual);
        // 220 iterations across 8 buckets: bucket 0 gets 28 * 42 = 1176
        assertEquals(28 * 42, actual.getScore("#s_0", "cx"));
    }

    @Test
    void structuredMacroLinearChunksPreserveMacroArgsAcrossChunks() {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 220; i++) {
            sb.append("$scoreboard players add #m_acc mac $(delta)\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mac")
                .function("demo:big_macro", sb.toString())
                .function("demo:caller", "function demo:big_macro {delta:7}")
                .build();

        ResourceId macroId = ResourceId.parse("demo:big_macro");
        ResourceId callerId = ResourceId.parse("demo:caller");
        TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(macroId);
        jit.compileNow(callerId);

        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(macroId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("chunk$")),
                "Expected direct chunk$ methods for large macro, got: " + art.methodBytecodeSizes().keySet());
        assertAllWithinBudget(art, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);

        MockWorld interp = new MockWorld();
        interp.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld actual = interp.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(callerId, interp, interp.allEntities().get(0), 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));
        JitExecState state = new JitExecState();
        state.reset(65536, 65536, false);
        jit.execute(callerId, state, actual, actual.allEntities().get(0), 0, 64, 0, 0, 0);
        interp.assertEquivalentTo(actual);
        assertEquals(220 * 7, actual.getScore("#m_acc", "mac"));
    }

    private static void assertAllWithinBudget(McfBytecodeCompiler.CompiledArtifact art, int budget) {
        for (Map.Entry<String, Integer> e : art.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() <= budget,
                    "Method " + e.getKey() + " exceeded " + budget + " B: " + e.getValue()
                            + " (all=" + art.methodBytecodeSizes() + ")");
        }
    }
}
