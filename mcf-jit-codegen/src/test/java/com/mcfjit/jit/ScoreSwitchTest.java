package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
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

import java.lang.invoke.MethodHandle;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@code ScoreSwitchPass} &rarr; JVM {@code TABLESWITCH} / {@code LOOKUPSWITCH} emission,
 * {@code @s[scores={...}]} lifting, factored outer-guard switches, negative mutation-safety rejection,
 * 256-way dispatch equivalence, and speedup!
 */
class ScoreSwitchTest {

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

    private static boolean containsSwitch(com.mcfjit.ir.model.Region region) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Switch) return true;
            for (com.mcfjit.ir.model.Region child : op.childRegions()) {
                if (containsSwitch(child)) return true;
            }
        }
        return false;
    }

    @Test
    void dense256WayDispatchEmitsTableSwitchIsBitExactAndFast() throws Throwable {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 256; i++) {
            sb.append("execute if score #id sw matches ").append(i)
                    .append(" run scoreboard players set #out sw ").append(i * 3 + 7).append("\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("sw")
                .function("demo:dispatch256", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:dispatch256");
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        MethodHandle mh = jit.compileNow(fnId).entryHandle();
        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        // Verify ALL methods stay under 6000 bytes AND actual JVM TABLESWITCH opcodes were emitted!
        for (Map.Entry<String, Integer> e : art.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() < 6000, "Method " + e.getKey() + " exceeded 6000B: " + e.getValue());
        }
        SwitchCounts sc = countSwitchOpcodes(art.bytecode());
        assertTrue(sc.tableSwitches() >= 1, "Expected JVM TABLESWITCH for dense 0..255 dispatch, got: " + sc);
        assertEquals(0, sc.lookupSwitches());

        // Differential equivalence across all 256 keys, out-of-range keys, AND unset score!
        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        JitExecState st = new JitExecState();
        st.runtimeHost = jit;

        int[] probeKeys = new int[260];
        for (int i = 0; i < 256; i++) probeKeys[i] = i;
        probeKeys[256] = -1;
        probeKeys[257] = 256;
        probeKeys[258] = 99999;
        probeKeys[259] = Integer.MIN_VALUE; // sentinel for unset

        for (int key : probeKeys) {
            MockWorld w1 = new MockWorld();
            MockEntity e1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
            w1.setScore("#out", "sw", -1);
            if (key != Integer.MIN_VALUE) w1.setScore("#id", "sw", key);
            MockWorld w2 = w1.deepCopy();
            MockEntity e2 = w2.allEntities().get(0);

            interp.execute(fnId, w1, e1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            st.reset(65536, 65536, false);
            mh.invoke(st, w2, e2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
            w1.assertEquivalentTo(w2);
        }

        // Microbenchmark 256-way dispatch (key = 255 worst case for linear scan, O(1) for TABLESWITCH!)
        MockWorld bw1 = new MockWorld();
        MockEntity be1 = bw1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        bw1.setScore("#id", "sw", 255);
        MockWorld bw2 = bw1.deepCopy();
        MockEntity be2 = bw2.allEntities().get(0);

        for (int i = 0; i < 2000; i++) {
            interp.execute(fnId, bw1, be1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            st.reset(65536, 65536, false);
            mh.invoke(st, bw2, be2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        }
        int iters = 10_000;
        long t0 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            interp.execute(fnId, bw1, be1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        }
        long interpNs = System.nanoTime() - t0;

        long t1 = System.nanoTime();
        for (int i = 0; i < iters; i++) {
            st.reset(65536, 65536, false);
            mh.invoke(st, bw2, be2, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        }
        long jitNs = System.nanoTime() - t1;
        bw1.assertEquivalentTo(bw2);

        double iOps = iters / (interpNs / 1_000_000.0);
        double jOps = iters / (jitNs / 1_000_000.0);
        double speedup = jOps / iOps;
        System.out.printf("256-way ScoreSwitch TABLESWITCH bench: Interp=%.2f op/ms | JIT=%.2f op/ms | Speedup=%.2fx%n",
                iOps, jOps, speedup);
        assertTrue(speedup > 10.0, "Expected >10x speedup on 256-way O(1) TABLESWITCH, got: " + speedup);
    }

    @Test
    void sparseKeysEmitLookupSwitchAndSelfScoreSelectorLiftsIntoSwitch() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("sp")
                .function("demo:sparse", """
                        execute if entity @s[scores={sp=10000}] run scoreboard players set #out sp 4
                        execute if entity @s[scores={sp=-42}] run scoreboard players set #out sp 1
                        execute if entity @s[scores={sp=500}] run scoreboard players set #out sp 2
                        execute if entity @s[scores={sp=99999}] run scoreboard players set #out sp 5
                        execute if entity @s[scores={sp=1}] run scoreboard players set #out sp 3
                        """)
                .function("demo:tp_switch", """
                        tp @s[scores={sp=0}] 0 64 0
                        tp @s[scores={sp=1}] 10 64 0
                        tp @s[scores={sp=2}] 20 64 0
                        tp @s[scores={sp=3}] 30 64 0
                        """)
                .build();

        ResourceId sparseId = ResourceId.parse("demo:sparse");
        ResourceId tpId = ResourceId.parse("demo:tp_switch");

        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(sparseId);
        jit.compileNow(tpId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(sparseId).bytecode());
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(tpId).bytecode());

        SwitchCounts sparseSc = countSwitchOpcodes(jit.compiledArtifact(sparseId).bytecode());
        assertEquals(1, sparseSc.lookupSwitches(), "Expected JVM LOOKUPSWITCH for sparse keys");
        assertEquals(0, sparseSc.tableSwitches());

        SwitchCounts tpSc = countSwitchOpcodes(jit.compiledArtifact(tpId).bytecode());
        assertEquals(1, tpSc.tableSwitches(), "Expected `tp @s[scores={sp=N}]` to lift into TABLESWITCH");

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        for (int val : new int[]{-42, 0, 1, 2, 500, 10000, 99999, 777}) {
            MockWorld w1 = new MockWorld();
            MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
            w1.setScore("P", "sp", val);
            MockWorld w2 = w1.deepCopy();

            interp.execute(sparseId, w1, p1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            interp.execute(tpId, w1, p1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            jit.execute(sparseId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);
            jit.execute(tpId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);
            w1.assertEquivalentTo(w2);
        }
    }

    @Test
    void negativeTestRejectsScoreSwitchWhenArmsMutateSwitchedSlot() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("mut")
                .function("demo:cascade", """
                        execute if score #state mut matches 1 run scoreboard players set #state mut 2
                        execute if score #state mut matches 2 run scoreboard players set #state mut 3
                        execute if score #state mut matches 3 run scoreboard players set #state mut 4
                        execute if score #state mut matches 4 run scoreboard players set #done mut 1
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:cascade");
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // MUST NOT convert mutating arms into Switch!
        IrFunction opt = jit.currentPack().function(fnId);
        boolean hasSwitch = containsSwitch(opt.body());
        assertFalse(hasSwitch, "SwitchFormationPass MUST REJECT arms that mutate the switched slot without returning!");

        MockWorld w1 = new MockWorld();
        w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w1.setScore("#state", "mut", 1);
        MockWorld w2 = w1.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(fnId, w1, w1.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);

        w1.assertEquivalentTo(w2);
        assertEquals(4, w2.getScore("#state", "mut"), "Cascading 1->2->3->4 MUST preserve sequential semantics!");
        assertEquals(1, w2.getScore("#done", "mut"));
    }

    @Test
    void factoredOuterGuardWithScoreSwitchMatchesVanilla() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("gun")
                .function("demo:gun_select", """
                        execute unless entity @s[scores={delay=1..}] run execute if score @s gun_id matches 0 run scoreboard players set #shot gun 10
                        execute unless entity @s[scores={delay=1..}] run execute if score @s gun_id matches 1 run scoreboard players set #shot gun 20
                        execute unless entity @s[scores={delay=1..}] run execute if score @s gun_id matches 2 run scoreboard players set #shot gun 30
                        execute unless entity @s[scores={delay=1..}] run execute if score @s gun_id matches 3 run scoreboard players set #shot gun 40
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:gun_select");
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        // Outer guard factored once wrapping a single Switch -> TABLESWITCH!
        IrFunction opt = jit.currentPack().function(fnId);
        assertEquals(1, opt.body().ops().size());
        IrOp.If outer = assertInstanceOf(IrOp.If.class, opt.body().ops().get(0));
        assertTrue(containsSwitch(outer.thenBody()), "Expected Switch inside factored outer If guard");
        assertEquals(1, countSwitchOpcodes(jit.compiledArtifact(fnId).bytecode()).tableSwitches());

        VanillaReferenceInterpreter interp = new VanillaReferenceInterpreter(pack);
        for (int delay : new int[]{0, 3}) {
            for (int id : new int[]{0, 2, 5}) {
                MockWorld w1 = new MockWorld();
                MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
                w1.setScore("P", "delay", delay);
                w1.setScore("P", "gun_id", id);
                MockWorld w2 = w1.deepCopy();

                interp.execute(fnId, w1, p1, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(fnId, new JitExecState(), w2, w2.allEntities().get(0), 0, 64, 0, 0, 0);
                w1.assertEquivalentTo(w2);
            }
        }
    }
}
