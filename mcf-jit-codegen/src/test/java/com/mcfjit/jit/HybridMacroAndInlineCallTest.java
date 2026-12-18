package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredInst;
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

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies per-line hybrid macro compilation ({@link OpRegistry#MACRO_TEMPLATE_LINE}),
 * static inline-compound monomorphization ({@code function ns:fn {k:v}}),
 * {@code function ns:fn with entity}, and the sharded LRU macro template cache.
 */
class HybridMacroAndInlineCallTest {

    @Test
    void perLineHybridMacroCompilesStructuredAndOpaqueLinesWithLruCache() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("hm")
                .function("demo:hybrid", """
                        $tp @s $(x) $(y) $(z)
                        $scoreboard players add #sum hm $(val)
                        $particle minecraft:dust $(r) 0.5 0.5 1 ~ ~ ~ 0 0 0 0 1
                        $bossbar add minecraft:bar_$(tag) "Boss $(tag)"
                        $scoreboard players add #sum hm 1
                        $return $(val)
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:hybrid");
        IrFunction fn = pack.function(fnId);
        // MUST stay STRUCTURED_MACRO (hybrid), NOT downgrade entire function to DYNAMIC_MACRO!
        assertEquals(FunctionKind.STRUCTURED_MACRO, fn.kind());
        assertTrue(fn.isHybridMacro());

        MockWorld interpWorld = new MockWorld();
        MockEntity interpExec = interpWorld.spawnEntity("minecraft:player", "Hero", 0, 64, 0);
        interpWorld.setScore("#sum", "hm", 0);
        MockWorld jitWorld = interpWorld.deepCopy();
        MockEntity jitExec = jitWorld.allEntities().get(0);

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Verify lowered CFG emitted MACRO_TEMPLATE_LINE intrinsics (one non-barrier for $particle, one barrier for $bossbar)
        long nonBarrierMacroLines = jit.compiledArtifact(fnId).lowered().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.IntrinsicInst ins
                        && ins.desc() == OpRegistry.MACRO_TEMPLATE_LINE
                        && !ins.desc().computeEffect(ins.args(), pack).opaqueWorldBarrier())
                .count();
        long barrierMacroLines = jit.compiledArtifact(fnId).lowered().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.IntrinsicInst ins
                        && ins.desc() == OpRegistry.MACRO_TEMPLATE_LINE
                        && ins.desc().computeEffect(ins.args(), pack).opaqueWorldBarrier())
                .count();
        assertEquals(1, nonBarrierMacroLines, "Expected $particle macro line to be non-barrier AUDIO_VISUAL_ONLY");
        assertEquals(1, barrierMacroLines, "Expected $bossbar macro line to be barrier");

        MockRuntimeOps.clearMacroLineCache();
        JitExecState st = new JitExecState();

        // Run 20 calls over 4 distinct arg profiles so the sharded LRU cache records misses + repeated hits!
        for (int i = 0; i < 20; i++) {
            int p = i % 4;
            Map<String, Object> named = Map.of("x", p * 2.0, "y", 64.0 + p, "z", -p * 1.5, "val", 10 + p, "r", 0.25 * p, "tag", "b" + p);
            VanillaReferenceInterpreter.ExecResult ir = interp.execute(
                    fnId, interpWorld, interpExec, 0, 64, 0, 0, 0,
                    "minecraft:overworld", AnchorKind.FEET, named,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            Object[] bound = jit.bindMacroArgs(fnId, named);
            st.reset(65536, 65536, false);
            jit.executeMacro(fnId, st, jitWorld, jitExec, 0, 64, 0, 0, 0, bound);

            assertTrue(st.hasReturned && st.returnSuccess);
            assertEquals(ir.returnValue(), st.returnValue);
        }

        interpWorld.assertEquivalentTo(jitWorld);
        assertTrue(MockRuntimeOps.macroLineCacheHits() >= 24,
                "Expected sharded LRU cache hits on repeated macro lines, got: " + MockRuntimeOps.macroLineCacheHits());
    }

    @Test
    void inlineConstantCompoundMonomorphizesToConstPoolAndWithEntityWorks() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mc")
                .function("demo:worker", """
                        $scoreboard players add #acc mc $(delta)
                        $data modify storage demo:out last_name set value $(label)
                        $return $(delta)
                        """)
                .function("demo:caller", """
                        execute store result score #r1 mc run function demo:worker {delta: 15, label: "alpha"}
                        execute store result score #r2 mc run function demo:worker {delta: 27, label: "beta"}
                        execute store result score #r3 mc run function demo:worker with entity @s cfg
                        """)
                .build();

        ResourceId callerId = ResourceId.parse("demo:caller");
        ResourceId workerId = ResourceId.parse("demo:worker");

        MockWorld interpWorld = new MockWorld();
        MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        NbtValue.NbtCompound cfg = new NbtValue.NbtCompound();
        cfg.put("delta", new NbtValue.NbtInt(8));
        cfg.put("label", new NbtValue.NbtString("from_entity"));
        p.customData().put("cfg", cfg);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                callerId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(callerId);
        jit.compileNow(workerId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(callerId).bytecode());
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(workerId).bytecode());

        // Verify the two inline constant compound calls were pre-packed into ConstPool!
        long prepackedCalls = jit.compiledArtifact(callerId).lowered().blocks().stream()
                .flatMap(b -> b.instructions().stream())
                .filter(i -> i instanceof LoweredInst.CallInst ci && ci.prepackedStaticMacroArgs() != null)
                .count();
        assertEquals(2, prepackedCalls, "Expected both inline constant compound calls to be pre-packed in ConstPool");

        jit.execute(callerId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(50, jitWorld.getScore("#acc", "mc"));
        assertEquals(15, jitWorld.getScore("#r1", "mc"));
        assertEquals(27, jitWorld.getScore("#r2", "mc"));
        assertEquals(8, jitWorld.getScore("#r3", "mc"));
        assertEquals(new NbtValue.NbtString("from_entity"),
                jitWorld.getStoragePath(ResourceId.parse("demo:out"), CompiledPath.parse("last_name")));
    }

    @Test
    void animatedJavaMacroEntityMergeCompilesToPureStructuredBatchWrite() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("demo:aj_frame", """
                        $data merge entity $(bone0) {transformation:[1f,0f,0f,0.5f,0f,1f,0f,1.0f,0f,0f,1f,0f,0f,0f,0f,1f],start_interpolation:0,interpolation_duration:2}
                        $data merge entity $(bone1) {transformation:[1f,0f,0f,-0.5f,0f,1f,0f,2.0f,0f,0f,1f,0f,0f,0f,0f,1f],start_interpolation:0,interpolation_duration:2}
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:aj_frame");
        IrFunction fn = pack.function(fnId);
        assertEquals(FunctionKind.STRUCTURED_MACRO, fn.kind());
        assertFalse(fn.isHybridMacro(), "Animated Java $data merge entity $(boneN) should compile as PURE structured macro!");

        MockWorld w1 = new MockWorld();
        MockEntity p = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockEntity b0 = w1.spawnEntity("minecraft:item_display", "uuid-bone-0", 0, 64, 0, "bone");
        MockEntity b1 = w1.spawnEntity("minecraft:item_display", "uuid-bone-1", 1, 64, 0, "bone");
        MockWorld w2 = w1.deepCopy();

        Map<String, Object> args = Map.of("bone0", "uuid-bone-0", "bone1", "uuid-bone-1");
        new VanillaReferenceInterpreter(pack).execute(fnId, w1, p, 0, 64, 0, 0, 0,
                "minecraft:overworld", AnchorKind.FEET, args,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Each bone's merge resolves entity once, emits WriteState(EntityField), and only 1 ENTITY_LOCAL_SYNC inside its non-null guard!
        int syncCount = countOpsRecursive(jit.currentPack().function(fnId).body(),
                op -> op instanceof IrOp.Intrinsic ins
                        && (ins.desc() == OpRegistry.ENTITY_SYNC || ins.desc() == OpRegistry.ENTITY_LOCAL_SYNC));
        assertEquals(2, syncCount, "Expected exactly 1 sync fence per bone (2 total)");

        w2.resetPerfCounters();
        jit.executeMacro(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0, jit.bindMacroArgs(fnId, args));

        w1.assertEquivalentTo(w2);
        assertEquals(1, w2.entityById(b0.id()).dirtySyncCount());
        assertEquals(1, w2.entityById(b1.id()).dirtySyncCount());
        assertEquals(2, w2.entityById(b0.id()).displayInterpolation());
    }

    private static int countOpsRecursive(Region region, java.util.function.Predicate<IrOp> pred) {
        int n = 0;
        for (IrOp op : region.ops()) {
            if (pred.test(op)) n++;
            for (Region child : op.childRegions()) n += countOpsRecursive(child, pred);
        }
        return n;
    }
}
