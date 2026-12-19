package com.mcfjit.jit;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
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

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted bytecode/execution regression tests for confirmed Codex fixes (P0-5, P0-6, P1-7, P1-10)
 * and {@link MacroTemplateSlot} constant-pool emission.
 */
class CodexF546fc9CodegenRegressionTest {

    @Test
    void p0_05_scoreSwapWithReadOnlyOperandNeverCorruptsWritableOperandAndReportsFailure() throws Throwable {
        String src = """
                scoreboard players set #a rw 10
                scoreboard players add #a rw 1
                scoreboard players add #a rw 1
                execute store success score #ok1 res run scoreboard players operation #ro ro_hp >< #a rw
                execute store success score #ok2 res run scoreboard players operation #a rw >< #ro ro_hp
                """;
        Map<String, ObjectiveKind> objs = Map.of(
                "rw", ObjectiveKind.DUMMY,
                "res", ObjectiveKind.DUMMY,
                "ro_hp", ObjectiveKind.CRITERION
        );
        IrFunction fn = new McFunctionParser().parseFunction(ResourceId.of("demo", "swap_ro"), src, objs);
        IrPack pack = new IrPack(Map.of(fn.id(), fn), Map.of(), Set.of(), Map.of(), objs);

        MockWorld world = new MockWorld();
        world.setScore("#ro", "ro_hp", 99);
        world.markObjectiveReadOnly("ro_hp");

        TieredJitEngine engine = new TieredJitEngine(pack);
        engine.compileNow(fn.id());
        JitExecState state = new JitExecState();
        engine.execute(fn.id(), state, world, null, 0, 64, 0, 0f, 0f);

        assertEquals(12, world.getScore("#a", "rw"), "Writable operand #a rw must NOT be corrupted by failed swap");
        assertEquals(99, world.getScore("#ro", "ro_hp"), "Read-only operand #ro ro_hp must remain unchanged");
        assertEquals(0, world.getScore("#ok1", "res"), "ro >< rw must report success=0");
        assertEquals(0, world.getScore("#ok2", "res"), "rw >< ro must report success=0");
    }

    @Test
    void p0_06_compiledExecuteIfAndUnlessOnUnloadedChunkAbortInBothBranchesAndTerminalStore() throws Throwable {
        String src = """
                execute if data block 1000 64 1000 Foo run scoreboard players set #if_data obj 1
                execute unless data block 1000 64 1000 Foo run scoreboard players set #unless_data obj 1
                execute if items block 1000 64 1000 container.0 minecraft:stone run scoreboard players set #if_items obj 1
                execute unless items block 1000 64 1000 container.0 minecraft:stone run scoreboard players set #unless_items obj 1
                execute if blocks 1000 64 1000 1001 64 1001 0 64 0 all run scoreboard players set #if_blocks obj 1
                execute unless blocks 1000 64 1000 1001 64 1001 0 64 0 all run scoreboard players set #unless_blocks obj 1
                execute store result score #term_if_blocks obj if blocks 1000 64 1000 1001 64 1001 0 64 0 all
                execute store success score #term_unless_blocks obj unless blocks 1000 64 1000 1001 64 1001 0 64 0 all
                execute store result score #term_if_items obj if items block 1000 64 1000 container.0 minecraft:stone
                execute store success score #term_unless_data obj unless data block 1000 64 1000 Foo
                """;
        IrFunction fn = new McFunctionParser().parseFunction(ResourceId.of("demo", "unloaded_jit"), src, Map.of("obj", ObjectiveKind.DUMMY));
        IrPack pack = IrPack.builder().objectiveKind("obj", ObjectiveKind.DUMMY).addFunction(fn).build();

        MockWorld world = new MockWorld();
        world.setChunkLoaded(1000 >> 4, 1000 >> 4, false);

        TieredJitEngine engine = new TieredJitEngine(pack);
        engine.compileNow(fn.id());
        JitExecState state = new JitExecState();
        engine.execute(fn.id(), state, world, null, 0, 64, 0, 0f, 0f);

        assertEquals(0, world.getScore("#if_data", "obj"));
        assertEquals(0, world.getScore("#unless_data", "obj"));
        assertEquals(0, world.getScore("#if_items", "obj"));
        assertEquals(0, world.getScore("#unless_items", "obj"));
        assertEquals(0, world.getScore("#if_blocks", "obj"));
        assertEquals(0, world.getScore("#unless_blocks", "obj"));
        assertEquals(0, world.getScore("#term_if_blocks", "obj"), "Terminal if blocks on unloaded must store 0 (not -1!)");
        assertEquals(0, world.getScore("#term_unless_blocks", "obj"), "Terminal unless blocks on unloaded must store 0");
        assertEquals(0, world.getScore("#term_if_items", "obj"), "Terminal if items block on unloaded must store 0 (not -1!)");
        assertEquals(0, world.getScore("#term_unless_data", "obj"), "Terminal unless data block on unloaded must store 0");

        // Now load the chunk & verify normal loaded semantics work!
        world.setChunkLoaded(1000 >> 4, 1000 >> 4, true);
        world.setBlockData(1000, 64, 1000, new NbtValue.NbtCompound(Map.of("Bar", new NbtValue.NbtInt(1))));
        world.setBlock(1000, 64, 1000, "minecraft:stone");
        world.setBlock(0, 64, 0, "minecraft:dirt");
        engine.execute(fn.id(), state, world, null, 0, 64, 0, 0f, 0f);

        assertEquals(1, world.getScore("#unless_data", "obj"));
        assertEquals(1, world.getScore("#unless_items", "obj"));
        assertEquals(1, world.getScore("#unless_blocks", "obj"));
        assertEquals(1, world.getScore("#term_unless_blocks", "obj"));
        assertEquals(1, world.getScore("#term_unless_data", "obj"));
    }

    @Test
    void p1_07_authoritativeSnapshotMissingObjectiveWriteReportsFailureNotSuccess() throws Throwable {
        Map<String, ObjectiveKind> objs = Map.of(
                IrPack.AUTHORITATIVE_SNAPSHOT_KEY, ObjectiveKind.CRITERION,
                "ok", ObjectiveKind.DUMMY
        );
        String src = """
                scoreboard players set #x missing_obj 1
                scoreboard players add #x missing_obj 2
                execute store success score #res ok run scoreboard players set #x missing_obj 5
                """;
        IrFunction fn = new McFunctionParser().parseFunction(ResourceId.of("demo", "missing_obj_write"), src, objs);
        IrPack pack = new IrPack(Map.of(fn.id(), fn), Map.of(), Set.of(), Map.of(), objs);

        MockWorld world = new MockWorld();
        world.markObjectiveMissing("missing_obj");

        TieredJitEngine engine = new TieredJitEngine(pack);
        engine.compileNow(fn.id());
        JitExecState state = new JitExecState();
        engine.execute(fn.id(), state, world, null, 0, 64, 0, 0f, 0f);

        assertEquals(0, world.getScore("#res", "ok"), "Write to missing objective must not be promoted and must report success=0");
        assertFalse(world.hasScore("#x", "missing_obj"));
    }

    @Test
    void p1_10_customVisualAudioOpDescIsNotHijackedByInvokeVisualAudioSpecialization() throws Throwable {
        OpDesc customVisual = OpDesc.builder("test.custom_visual_pure", "customTestPureOp")
                .category(OpDesc.OpCategory.VISUAL_AUDIO)
                .returnType(ValueType.INT)
                .argKinds(OpDesc.ArgKind.INT, OpDesc.ArgKind.INT)
                .countsQuota(false)
                .effect(EffectSummary.PURE)
                .build();

        IrOp.Intrinsic intr = new IrOp.Intrinsic(
                customVisual,
                List.of(Expr.Const.ofInt(3), Expr.Const.ofInt(7)),
                0, 1);
        IrOp.WriteState writeRes = new IrOp.WriteState(
                new StateLoc.Score(new ScoreSlot(ScoreHolder.parse("#out"), "obj", true)),
                new Expr.Load(new StateLoc.Local(0, ValueType.INT), ValueType.INT),
                false, 2);
        IrFunction fn = new IrFunction(
                ResourceId.of("demo", "custom_va"),
                FunctionKind.PLAIN,
                List.of(),
                new Region(List.of(intr, writeRes)),
                ConstPool.EMPTY);
        IrPack pack = IrPack.builder().objectiveKind("obj", ObjectiveKind.DUMMY).addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, pack);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileLowered(lowered, null);
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), RuntimeAbiSpec.forMock().plainMethodType());

        MockWorld world = new MockWorld();
        JitExecState state = new JitExecState();
        loaded.entryHandle().invoke(state, world, null, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld");
        assertEquals(3 * 31 + 7, world.getScore("#out", "obj"),
                "Custom VISUAL_AUDIO OpDesc must dispatch to its own abiMethodName(), not invokeVisualAudio");
    }

    @Test
    void partC_macroTemplateLineEmitsMacroTemplateSlotIntoConstPool() {
        String src = """
                $say hello $(name) $(val)
                """;
        IrFunction fn = new McFunctionParser().parseFunction(ResourceId.of("demo", "macro_slot"), src, Map.of());
        IrPack pack = IrPack.builder().addFunction(fn).build();
        IrFunction opt = IrPassPipeline.allEnabled().run(pack).function(fn.id());
        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(opt, pack);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileLowered(lowered, null);

        boolean foundSlot = false;
        for (int i = 0; i < art.constPool().size(); i++) {
            Object c = art.constPool().get(i);
            if (c instanceof MacroTemplateSlot slot) {
                foundSlot = true;
                assertEquals(MacroTemplateSlot.TemplateKind.GENERAL_COMMAND, slot.kind());
                assertEquals(2, slot.paramCount());
                assertEquals("say hello World 42", slot.expand(new Object[]{"World", 42}, String::valueOf));
            }
        }
        assertTrue(foundSlot, "McfBytecodeCompiler must emit pre-split MacroTemplateSlot into CONSTDYNAMIC pool");
    }
}
