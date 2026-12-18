package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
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
import java.lang.invoke.SwitchPoint;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies modern Java 21 JVM JIT primitives, strict quota bailout, Tier-2 {@code MutableCallSite}
 * hot-swap, {@code SwitchPoint} {@code /reload} invalidation, method bytecode splitting (&lt; 6000 bytes),
 * {@code visitSource}/{@code visitLineNumber} debug attributes, ASM {@code CheckClassAdapter},
 * and strict zero-{@code net.minecraft.*} independence.
 */
class JvmPrimitivesQuotaAndSplittingTest {

    @Test
    void strictQuotaBailoutFlushesPromotedSlotsAndMatchesVanillaExactly() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("q")
                .function("demo:loop", """
                        scoreboard players add #steps q 1
                        execute if score #steps q matches ..199 positioned ^ ^ ^0.5 run function demo:loop
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("demo:loop");
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

        for (int quota : new int[]{1, 5, 17, 50, 121}) {
            MockWorld interpWorld = new MockWorld();
            interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            interpWorld.setScore("#steps", "q", 0);
            MockWorld jitWorld = interpWorld.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(
                    fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                    new VanillaReferenceInterpreter.ExecConfig(quota, 65536));

            JitExecState state = new JitExecState();
            state.reset(quota, 65536, true); // strictQuota = true!
            jit.execute(fnId, state, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);

            interpWorld.assertEquivalentTo(jitWorld);
            assertTrue(jitWorld.getScore("#steps", "q") < 200, "Quota " + quota + " must bail out before 200 steps");
        }
    }

    @Test
    void tieredPromotionHiddenClassTier2HotSwapAndSwitchPointReloadWorkEndToEnd() throws Throwable {
        IrPack packV1 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("v")
                .function("demo:callee", "scoreboard players set #x v 10")
                .function("demo:caller", "function demo:callee")
                .function("demo:tag_a", "scoreboard players add #t v 1")
                .function("demo:tag_b", "scoreboard players add #t v 10")
                .functionTag("demo:multi", "demo:tag_a", "demo:tag_b")
                .function("demo:call_tag", "function #demo:multi")
                .build();

        ResourceId callerId = ResourceId.parse("demo:caller");
        ResourceId calleeId = ResourceId.parse("demo:callee");
        ResourceId callTagId = ResourceId.parse("demo:call_tag");

        // Configure Tier-1 threshold = 3 to test Tier-0 -> Tier-1 lazy promotion
        TieredJitEngine engine = new TieredJitEngine(packV1, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 3, true);

        MockWorld world = new MockWorld();
        MockEntity exec = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState state = new JitExecState();

        // Calls 1 & 2 stay at Tier-0
        engine.execute(callerId, state, world, exec, 0, 64, 0, 0, 0);
        assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(callerId));
        assertEquals(10, world.getScore("#x", "v"));

        state.reset(65536, 65536, false);
        engine.execute(callerId, state, world, exec, 0, 64, 0, 0, 0);
        assertEquals(TieredJitEngine.Tier.TIER_0_INTERPRETED, engine.tierOf(callerId));

        // Call 3 promotes caller to Tier-1 HiddenClass!
        state.reset(65536, 65536, false);
        engine.execute(callerId, state, world, exec, 0, 64, 0, 0, 0);
        assertEquals(TieredJitEngine.Tier.TIER_1_COMPILED, engine.tierOf(callerId));
        Class<?> callerCls = engine.loadedClass(callerId).hiddenClass();
        assertTrue(callerCls.isHidden(), "Compiled class MUST be a Java 21 HiddenClass!");

        // Compile callee & tag caller too
        engine.compileNow(calleeId);
        engine.compileNow(callTagId);
        state.reset(65536, 65536, false);
        engine.execute(callTagId, state, world, exec, 0, 64, 0, 0, 0);
        assertEquals(11, world.getScore("#t", "v"));

        // Cache caller's dynamic invoker BEFORE Tier-2 hot-swap and /reload
        MethodHandle cachedCallerHandle = engine.dynamicInvoker(callerId);
        SwitchPoint spBeforeReload = engine.currentSwitchPoint();
        assertFalse(spBeforeReload.hasBeenInvalidated());

        // Tier-2 atomic MutableCallSite hot-swap on demo:callee WITHOUT recompiling demo:caller!
        IrFunction tier2Callee = new McFunctionParser().parseFunction(calleeId, "scoreboard players set #x v 25");
        engine.hotSwapTier2(calleeId, tier2Callee);
        assertEquals(TieredJitEngine.Tier.TIER_2_SPECIALIZED, engine.tierOf(calleeId));
        assertSame(callerCls, engine.loadedClass(callerId).hiddenClass(), "Caller must NOT be recompiled on callee Tier-2 hot-swap!");

        state.reset(65536, 65536, false);
        cachedCallerHandle.invoke(state, world, exec, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        assertEquals(25, world.getScore("#x", "v"), "Already-compiled caller must see Tier-2 hot-swapped callee immediately!");

        // /reload via SwitchPoint.invalidateAll
        IrPack packV2 = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("v")
                .function("demo:callee", "scoreboard players set #x v 99")
                .function("demo:caller", "function demo:callee")
                .function("demo:tag_a", "scoreboard players add #t v 100")
                .functionTag("demo:multi", "demo:tag_a")
                .function("demo:call_tag", "function #demo:multi")
                .build();
        engine.reload(packV2);

        assertTrue(spBeforeReload.hasBeenInvalidated(), "Old SwitchPoint MUST be invalidated on /reload!");
        assertFalse(engine.currentSwitchPoint().hasBeenInvalidated());
        assertEquals(1, engine.reloadCount());

        // Invoking previously cached caller handle after /reload seamlessly executes packV2!
        state.reset(65536, 65536, false);
        cachedCallerHandle.invoke(state, world, exec, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0, "minecraft:overworld");
        assertEquals(99, world.getScore("#x", "v"));

        // Tag callsite also sees reloaded tag members
        world.setScore("#t", "v", 0);
        state.reset(65536, 65536, false);
        engine.execute(callTagId, state, world, exec, 0, 64, 0, 0, 0);
        assertEquals(100, world.getScore("#t", "v"));
    }

    @Test
    void hugeFunctionAutomaticallySplitsUnder6000BytesEmitsDebugInfoAndHasZeroMcRefs() {
        // Build a large 500-line .mcfunction that would exceed HotSpot C2's HugeMethodLimit if unsplit!
        StringBuilder sb = new StringBuilder();
        sb.append("scoreboard players set #sum big 0\n");
        for (int i = 1; i <= 500; i++) {
            sb.append("execute if score #sum big matches -100000..100000 run scoreboard players add #sum big ").append((i % 7) + 1).append("\n");
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("big")
                .function("demo:huge_init", sb.toString())
                .build();

        ResourceId fnId = ResourceId.parse("demo:huge_init");
        MockWorld interpWorld = new MockWorld();
        interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld jitWorld = interpWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                fnId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        // Use default 5500-byte split budget (< 6000 bytes, well under C2 HugeMethodLimit=8000!)
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(fnId);
        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);

        // Verify ASM CheckClassAdapter passes on the split multi-method hidden class!
        HiddenClassLoader.verifyBytecode(art.bytecode());

        assertTrue(art.methodCount() > 1, "Expected 500-line function to split into multiple methods, got: " + art.methodCount());
        for (Map.Entry<String, Integer> e : art.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() < 6000,
                    "Method " + e.getKey() + " exceeded 6000-byte budget: " + e.getValue() + " bytes");
        }

        // Verify visitSource + visitLineNumber debug attributes AND zero net/minecraft references!
        String[] capturedSource = new String[1];
        Set<Integer> capturedLines = new HashSet<>();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visitSource(String source, String debug) {
                capturedSource[0] = source;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitLineNumber(int line, Label start) {
                        capturedLines.add(line);
                    }
                };
            }
        }, 0);

        assertEquals("data/demo/function/huge_init.mcfunction", capturedSource[0]);
        assertTrue(capturedLines.size() >= 100, "Expected line number debug entries mapped to .mcfunction lines");

        String rawUtf = new String(art.bytecode(), StandardCharsets.ISO_8859_1);
        assertFalse(rawUtf.contains("net/minecraft/"), "Generated bytecode MUST have ZERO net.minecraft.* references!");

        // Execute split hidden class and verify bit-exact result!
        jit.execute(fnId, new JitExecState(), jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0, 0);
        interpWorld.assertEquivalentTo(jitWorld);
    }

    @Test
    void findBellPositionedReturnRunPatternSplitsUnder5500BytesWithZeroDanglingLocals() {
        // Reproduces the real-world `sky-void-additions` `find_bell` bug pattern (+ top-level positioned
        // so buildReplayableSplitPlan executes its full liveness + symbolic-replay pass rather than fast-pathing):
        // 150x `execute if block ~dx ~dy ~dz minecraft:bell positioned ~dx ~dy ~dz run return run function demo:replace_bell`
        StringBuilder sb = new StringBuilder();
        sb.append("execute positioned ~ ~1 ~ run scoreboard players set #scan bell 1\n");
        int count = 0;
        for (int dx = -2; dx <= 2 && count < 150; dx++) {
            for (int dy = -2; dy <= 2 && count < 150; dy++) {
                for (int dz = -3; dz <= 2 && count < 150; dz++) {
                    sb.append(String.format(
                            "execute if block ~%d ~%d ~%d minecraft:bell positioned ~%d ~%d ~%d run return run function demo:replace_bell\n",
                            dx, dy, dz, dx, dy, dz));
                    count++;
                }
            }
        }
        assertEquals(150, count);

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("bell")
                .function("demo:replace_bell", """
                        setblock ~ ~ ~ minecraft:air
                        scoreboard players add #replaced bell 1
                        return 42
                        """)
                .function("demo:find_bell", sb.toString())
                .build();

        ResourceId findId = ResourceId.parse("demo:find_bell");
        TieredJitEngine jit = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true);
        jit.compileNow(findId);
        jit.compileNow(ResourceId.parse("demo:replace_bell"));

        // Verify optimized IR contains ZERO dangling post-Return Local references
        IrFunction optFn = jit.currentPack().function(findId);
        for (IrOp op : optFn.body().ops()) {
            if (op instanceof IrOp.If g) {
                var ops = g.thenBody().ops();
                assertInstanceOf(IrOp.Return.class, ops.get(ops.size() - 1));
            }
        }

        McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(findId);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        assertTrue(art.methodCount() > 1, "150x positioned-return-run MUST split into multiple methods, got: " + art.methodCount());
        for (Map.Entry<String, Integer> e : art.methodBytecodeSizes().entrySet()) {
            assertTrue(e.getValue() <= McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES,
                    "Method " + e.getKey() + " exceeded 5500-byte split budget: " + e.getValue() + " B (sizes=" + art.methodBytecodeSizes() + ")");
        }

        // Differential execution: place a bell at (12, 63, 12) relative to (10, 64, 10) -> offset (+2, -1, +2)
        MockWorld interpWorld = new MockWorld();
        interpWorld.spawnEntity("minecraft:player", "P", 10, 64, 10);
        interpWorld.setBlock(12, 63, 12, "minecraft:bell");
        MockWorld jitWorld = interpWorld.deepCopy();

        VanillaReferenceInterpreter.ExecResult iRes = new VanillaReferenceInterpreter(pack).execute(
                findId, interpWorld, interpWorld.allEntities().get(0), 10, 64, 10, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        JitExecState st = new JitExecState();
        jit.execute(findId, st, jitWorld, jitWorld.allEntities().get(0), 10, 64, 10, 0, 0);

        interpWorld.assertEquivalentTo(jitWorld);
        assertEquals(iRes.hasReturned(), st.hasReturned);
        assertEquals(iRes.returnSuccess(), st.returnSuccess);
        assertEquals(iRes.returnValue(), st.returnValue);
        assertEquals(42, st.returnValue);
        assertEquals(1, jitWorld.getScore("#replaced", "bell"));
        assertEquals(1, jitWorld.opaqueLog().size());
        MockWorld.OpaqueRecord rec = jitWorld.opaqueLog().get(0);
        assertEquals("setblock ~ ~ ~ minecraft:air", rec.rawText());
        assertEquals(12.0, rec.x());
        assertEquals(63.0, rec.y());
        assertEquals(12.0, rec.z());

        // Also test miss path (no bell present anywhere in scan volume)
        MockWorld missInterp = new MockWorld();
        missInterp.spawnEntity("minecraft:player", "P", 10, 64, 10);
        MockWorld missJit = missInterp.deepCopy();
        VanillaReferenceInterpreter.ExecResult mRes = new VanillaReferenceInterpreter(pack).execute(
                findId, missInterp, missInterp.allEntities().get(0), 10, 64, 10, 0, 0,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
        JitExecState mSt = new JitExecState();
        jit.execute(findId, mSt, missJit, missJit.allEntities().get(0), 10, 64, 10, 0, 0);
        missInterp.assertEquivalentTo(missJit);
        assertEquals(mRes.hasReturned(), mSt.hasReturned);
        assertFalse(mSt.hasReturned);
    }
}
