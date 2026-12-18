package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.CtxDelta;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Warmed-up JVM microbenchmark runner comparing {@link VanillaReferenceInterpreter}
 * vs Compiled HiddenClass JIT ({@link TieredJitEngine}) across the 4 core workloads.
 */
class JitMicrobenchmarkTest {

    private record BenchResult(String name, double interpOpsPerMs, double jitOpsPerMs, double speedup) {}

    @Test
    void runWarmedUpMicrobenchmarksAcrossFourWorkloads() throws Throwable {
        BenchResult r1 = benchRaycast200();
        BenchResult r2 = benchStructuredMacro();
        BenchResult r3 = benchEntityAnimation64Bones();
        BenchResult r4 = benchScoreBranchStoragePipeline();

        System.out.println("\n================ mcf-jit Warmed-Up JVM Microbenchmarks ================");
        System.out.printf("%-34s | %12s | %12s | %8s%n", "Workload", "Interp op/ms", "JIT op/ms", "Speedup");
        System.out.println("-----------------------------------+--------------+--------------+---------");
        for (BenchResult r : new BenchResult[]{r1, r2, r3, r4}) {
            System.out.printf("%-34s | %12.2f | %12.2f | %7.2fx%n",
                    r.name(), r.interpOpsPerMs(), r.jitOpsPerMs(), r.speedup());
        }
        System.out.println("=======================================================================\n");

        // Sanity: JIT must outperform interpreter on every workload
        assertTrue(r1.speedup() > 1.5, "Raycast JIT speedup should exceed 1.5x, got " + r1.speedup());
        assertTrue(r2.speedup() > 1.5, "Structured Macro JIT speedup should exceed 1.5x, got " + r2.speedup());
        assertTrue(r3.speedup() > 1.5, "Entity Animation JIT speedup should exceed 1.5x, got " + r3.speedup());
        assertTrue(r4.speedup() > 1.5, "Score+Storage JIT speedup should exceed 1.5x, got " + r4.speedup());
    }

    private BenchResult benchRaycast200() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("ray")
                .function("bench:ray200", """
                        scoreboard players add #steps ray 1
                        execute if block ~ ~ ~ minecraft:stone run scoreboard players set #hit ray 1
                        execute if score #hit ray matches 1 run return 1
                        execute if score #steps ray matches ..199 positioned ^ ^ ^0.25 run function bench:ray200
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("bench:ray200");
        MockWorld w1 = new MockWorld();
        MockEntity e1 = w1.spawnEntity("minecraft:player", "P", 0.5, 64.5, 0.5);
        MockWorld w2 = w1.deepCopy();
        MockEntity e2 = w2.allEntities().get(0);

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
        MethodHandle mh = jit.compileNow(fnId).entryHandle();
        JitExecState st = new JitExecState();
        st.runtimeHost = jit;

        // Warmup
        for (int i = 0; i < 1500; i++) {
            w1.setScore("#steps", "ray", 0); w1.setScore("#hit", "ray", 0);
            interp.execute(fnId, w1, e1, 0.5, 64.5, 0.5, 35.0f, -10.0f, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            w2.setScore("#steps", "ray", 0); w2.setScore("#hit", "ray", 0);
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.5, 64.5, 0.5, 35.0f, -10.0f, 0, "minecraft:overworld");
        }
        w1.assertEquivalentTo(w2);

        int iters = 6000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            w1.setScore("#steps", "ray", 0); w1.setScore("#hit", "ray", 0);
            interp.execute(fnId, w1, e1, 0.5, 64.5, 0.5, 35.0f, -10.0f, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        }
        long interpNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            w2.setScore("#steps", "ray", 0); w2.setScore("#hit", "ray", 0);
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.5, 64.5, 0.5, 35.0f, -10.0f, 0, "minecraft:overworld");
        }
        long jitNs = System.nanoTime() - t1;
        w1.assertEquivalentTo(w2);

        double iOps = iters / (interpNs / 1_000_000.0);
        double jOps = iters / (jitNs / 1_000_000.0);
        return new BenchResult("1. 200-step Raycast (TailLoop)", iOps, jOps, jOps / iOps);
    }

    private BenchResult benchStructuredMacro() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mac")
                .function("bench:macro", """
                        $tp @s $(x) $(y) $(z)
                        $scoreboard players add #sum mac $(val)
                        $return $(val)
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("bench:macro");
        MockWorld w1 = new MockWorld();
        MockEntity e1 = w1.spawnEntity("minecraft:armor_stand", "M", 0, 64, 0);
        MockWorld w2 = w1.deepCopy();
        MockEntity e2 = w2.allEntities().get(0);

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
        MethodHandle mh = jit.compileNow(fnId).entryHandle();
        JitExecState st = new JitExecState();
        st.runtimeHost = jit;
        Object[] args = new Object[4];

        for (int i = 0; i < 10_000; i++) {
            double x = i * 0.1, y = 64.0, z = i * 0.2;
            int v = i & 15;
            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, "minecraft:overworld", CtxDelta.AnchorKind.FEET,
                    Map.of("x", x, "y", y, "z", z, "val", v), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            args[0] = x; args[1] = y; args[2] = z; args[3] = v;
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld", args);
        }
        w1.assertEquivalentTo(w2);

        int iters = 100_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            double x = (i & 255) * 0.25, y = 64.0, z = ((i >> 8) & 255) * 0.25;
            int v = i & 31;
            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, "minecraft:overworld", CtxDelta.AnchorKind.FEET,
                    Map.of("x", x, "y", y, "z", z, "val", v), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        }
        long interpNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            double x = (i & 255) * 0.25, y = 64.0, z = ((i >> 8) & 255) * 0.25;
            int v = i & 31;
            args[0] = x; args[1] = y; args[2] = z; args[3] = v;
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld", args);
        }
        long jitNs = System.nanoTime() - t1;
        w1.assertEquivalentTo(w2);

        double iOps = iters / (interpNs / 1_000_000.0);
        double jOps = iters / (jitNs / 1_000_000.0);
        return new BenchResult("2. Structured Macro (dynamic args)", iOps, jOps, jOps / iOps);
    }

    private BenchResult benchEntityAnimation64Bones() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("bench:anim", """
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s transformation.translation set value [0.5,1.0,-0.25]
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s interpolation_duration set value 3
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s NoGravity set value 1b
                        execute as @e[type=item_display,tag=bone] at @s run data modify entity @s Invulnerable set value 1b
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("bench:anim");

        MockWorld w1 = new MockWorld();
        MockEntity e1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        for (int i = 0; i < 64; i++) {
            w1.spawnEntity("minecraft:item_display", "bone_" + i, i, 64, 0, "bone");
        }
        MockWorld w2 = w1.deepCopy();
        MockEntity e2 = w2.allEntities().get(0);

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
        MethodHandle mh = jit.compileNow(fnId).entryHandle();
        JitExecState st = new JitExecState();
        st.runtimeHost = jit;

        for (int i = 0; i < 2000; i++) {
            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        }
        w1.assertEquivalentTo(w2);

        int iters = 15_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        }
        long interpNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        }
        long jitNs = System.nanoTime() - t1;
        w1.assertEquivalentTo(w2);

        double iOps = iters / (interpNs / 1_000_000.0);
        double jOps = iters / (jitNs / 1_000_000.0);
        return new BenchResult("3. Entity Anim (64 bones x 4 flds)", iOps, jOps, jOps / iOps);
    }

    private BenchResult benchScoreBranchStoragePipeline() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("calc")
                .function("bench:pipeline", """
                        scoreboard players set #i calc 0
                        scoreboard players set #acc calc 1
                        scoreboard players set #mul calc 2
                        execute store result score #chk calc if score #acc calc matches 1.. run scoreboard players add #acc calc 5
                        scoreboard players add #i calc 1
                        scoreboard players operation #acc calc += #i calc
                        scoreboard players operation #acc calc *= #mul calc
                        scoreboard players add #acc calc 7
                        scoreboard players operation #acc calc += #chk calc
                        execute if score #acc calc matches 10.. store result storage bench:out res.val int 1 run scoreboard players get #acc calc
                        return run scoreboard players get #acc calc
                        """)
                .build();
        ResourceId fnId = ResourceId.parse("bench:pipeline");

        MockWorld w1 = new MockWorld();
        MockEntity e1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld w2 = w1.deepCopy();
        MockEntity e2 = w2.allEntities().get(0);

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
        MethodHandle mh = jit.compileNow(fnId).entryHandle();
        JitExecState st = new JitExecState();
        st.runtimeHost = jit;

        for (int i = 0; i < 10_000; i++) {
            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        }
        w1.assertEquivalentTo(w2);

        int iters = 80_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        }
        long interpNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        }
        long jitNs = System.nanoTime() - t1;
        w1.assertEquivalentTo(w2);

        double iOps = iters / (interpNs / 1_000_000.0);
        double jOps = iters / (jitNs / 1_000_000.0);
        return new BenchResult("4. Score+Branch+Store+Storage", iOps, jOps, jOps / iOps);
    }
}
