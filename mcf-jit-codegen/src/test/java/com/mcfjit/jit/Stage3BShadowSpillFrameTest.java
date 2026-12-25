package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Promoted-score + barrier parity suite verifying standard {@code SlotFlush}/{@code SlotLoad}
 * flushing, deferred promoted resets, callback reads/writes, exception unwind, and outlined CFG
 * behavior across opaque/callback-capable command barriers.
 */
class Stage3BShadowSpillFrameTest {

    private static final McFunctionParser PARSER = new McFunctionParser();

    private static TieredJitEngine newEngine(IrPack pack) {
        return new TieredJitEngine(pack, MockRuntimeOps.abiSpec(), IrPassPipeline.allEnabled(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
    }

    @Test
    void promotedScorePreservesExactValueAcrossMultipleBarriers() {
        String src = """
                scoreboard players set #x s 10
                modcmd:noop_one
                scoreboard players add #x s 5
                modcmd:noop_two
                scoreboard players add #x s 7
                give @s minecraft:stone 1
                scoreboard players add #x s 3
                kill @e[type=minecraft:pig]
                scoreboard players add #x s 1
                """;
        ResourceId id = ResourceId.of("s3b", "coalesce");
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(id, src, Map.of("s", ObjectiveKind.DUMMY)))
                .build();

        try (TieredJitEngine jit = newEngine(pack)) {
            jit.compileNow(id);
            MockWorld w = new MockWorld();
            MockEntity player = w.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
            w.spawnEntity("minecraft:pig", "Pig1", 1, 64, 0);
            AtomicInteger barriersExecuted = new AtomicInteger();
            w.setOpaqueHandler((world, rec) -> {
                barriersExecuted.incrementAndGet();
                return new int[]{1, 1};
            });

            JitExecState st = new JitExecState();
            jit.execute(id, st, w, player, 0, 64, 0, 0f, 0f);

            assertEquals(26, w.getScore("#x", "s"), "Final score must be 10+5+7+3+1=26");
            assertTrue(barriersExecuted.get() >= 2, "Opaque barriers must still execute");
        }
    }

    @Test
    void callbackReadSeesFreshlyFlushedPromotedValue() {
        String callerSrc = """
                scoreboard players set #x s 10
                scoreboard players add #x s 5
                modcmd:callback_read
                scoreboard players add #x s 2
                """;
        String rewardSrc = """
                scoreboard players operation #observed s = #x s
                """;
        ResourceId callerId = ResourceId.of("s3b", "cb_read_caller");
        ResourceId rewardId = ResourceId.of("s3b", "cb_read_reward");
        Map<String, ObjectiveKind> kinds = Map.of("s", ObjectiveKind.DUMMY);
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(callerId, callerSrc, kinds))
                .addFunction(PARSER.parseFunction(rewardId, rewardSrc, kinds))
                .build();

        try (TieredJitEngine jit = newEngine(pack)) {
            jit.compileNow(callerId);
            jit.compileNow(rewardId);

            // Sub-case A: Direct scoreboard read inside barrier callback
            MockWorld wA = new MockWorld();
            wA.setScore("#x", "s", 999);
            AtomicInteger seenInCallback = new AtomicInteger(-1);
            wA.setOpaqueHandler((world, rec) -> {
                seenInCallback.set(world.getScore("#x", "s"));
                return new int[]{1, 1};
            });
            JitExecState stA = new JitExecState();
            jit.execute(callerId, stA, wA, null, 0, 64, 0, 0f, 0f);
            assertEquals(15, seenInCallback.get(), "Callback reading #x must see flushed value 15 (not stale 999!)");
            assertEquals(17, wA.getScore("#x", "s"));

            // Sub-case B: Nested function callback
            MockWorld wB = new MockWorld();
            wB.setScore("#x", "s", 888);
            wB.setOpaqueHandler((world, rec) -> {
                JitExecState sub = new JitExecState();
                jit.execute(rewardId, sub, world, null, 0, 64, 0, 0f, 0f);
                return new int[]{1, 1};
            });
            JitExecState stB = new JitExecState();
            jit.execute(callerId, stB, wB, null, 0, 64, 0, 0f, 0f);
            assertEquals(15, wB.getScore("#observed", "s"),
                    "Nested reward function must observe flushed #x=15");
            assertEquals(17, wB.getScore("#x", "s"));
        }
    }

    @Test
    void callbackWriteAndResetPreserveExactWawOrdering() {
        String srcReadAfter = """
                scoreboard players set #x s 10
                scoreboard players operation #x s += #k s
                scoreboard players operation #x s += #k s
                modcmd:mutate_x
                scoreboard players add #x s 1
                """;
        String srcExitAfter = """
                scoreboard players set #x s 10
                scoreboard players operation #x s += #k s
                scoreboard players operation #x s += #k s
                modcmd:mutate_x
                """;
        ResourceId idReadAfter = ResourceId.of("s3b", "waw_read_after");
        ResourceId idExitAfter = ResourceId.of("s3b", "waw_exit_after");
        Map<String, ObjectiveKind> kinds = Map.of("s", ObjectiveKind.DUMMY);
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(idReadAfter, srcReadAfter, kinds))
                .addFunction(PARSER.parseFunction(idExitAfter, srcExitAfter, kinds))
                .build();

        try (TieredJitEngine jit = newEngine(pack)) {
            jit.compileNow(idReadAfter);
            jit.compileNow(idExitAfter);

            // Sub-case A: Mod writes #x = 42 -> caller reloads 42, adds 1 -> final 43!
            MockWorld wA = new MockWorld();
            wA.setScore("#k", "s", 2);
            AtomicInteger preMutateVal = new AtomicInteger(-1);
            wA.setOpaqueHandler((world, rec) -> {
                preMutateVal.set(world.getScore("#x", "s"));
                world.setScore("#x", "s", 42);
                return new int[]{1, 1};
            });
            JitExecState stA = new JitExecState();
            jit.execute(idReadAfter, stA, wA, null, 0, 64, 0, 0f, 0f);
            assertEquals(14, preMutateVal.get(), "Barrier SlotFlush must write caller's 14 BEFORE mod's write!");
            assertEquals(43, wA.getScore("#x", "s"), "Caller must reload 42 and add 1 -> 43");

            // Sub-case B: Mod resets #x -> caller reloads absent (0), adds 1 -> final 1!
            MockWorld wB = new MockWorld();
            wB.setScore("#k", "s", 2);
            wB.setOpaqueHandler((world, rec) -> {
                world.resetScore("#x", "s");
                return new int[]{1, 1};
            });
            JitExecState stB = new JitExecState();
            jit.execute(idReadAfter, stB, wB, null, 0, 64, 0, 0f, 0f);
            assertEquals(1, wB.getScore("#x", "s"), "Caller must reload absent=0 and add 1 -> 1");

            // Sub-case C: Mod writes #x = 42 and caller exits WITHOUT touching #x again -> MUST NOT clobber 42 with 14!
            MockWorld wC = new MockWorld();
            wC.setScore("#k", "s", 2);
            wC.setOpaqueHandler((world, rec) -> {
                world.setScore("#x", "s", 42);
                return new int[]{1, 1};
            });
            JitExecState stC = new JitExecState();
            jit.execute(idExitAfter, stC, wC, null, 0, 64, 0, 0f, 0f);
            assertEquals(42, wC.getScore("#x", "s"),
                    "Exit SlotFlush MUST NOT clobber callback's #x=42 with stale register #x=14!");
        }
    }

    @Test
    void dirtyResetFlushesAsResetNamedScoreNotSetZero() {
        String srcCallback = """
                scoreboard players set #x s 10
                modcmd:noop_before
                scoreboard players add #x s 5
                scoreboard players reset #x s
                modcmd:check_absent
                """;
        String srcNoCallback = """
                scoreboard players set #x s 10
                modcmd:noop_before
                scoreboard players add #x s 5
                scoreboard players reset #x s
                modcmd:noop_after
                """;
        ResourceId idCb = ResourceId.of("s3b", "dirty_reset_cb");
        ResourceId idNoCb = ResourceId.of("s3b", "dirty_reset_nocb");
        Map<String, ObjectiveKind> kinds = Map.of("s", ObjectiveKind.DUMMY);
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(idCb, srcCallback, kinds))
                .addFunction(PARSER.parseFunction(idNoCb, srcNoCallback, kinds))
                .build();

        try (TieredJitEngine jit = newEngine(pack)) {
            jit.compileNow(idCb);
            jit.compileNow(idNoCb);

            MockWorld wA = new MockWorld();
            wA.setScore("#x", "s", 999);
            AtomicReference<Integer> seenRaw = new AtomicReference<>(12345);
            AtomicBoolean seenHas = new AtomicBoolean(true);
            wA.setOpaqueHandler((world, rec) -> {
                if (rec.rawText().contains("check_absent")) {
                    seenRaw.set(world.getScoreRaw("#x", "s"));
                    seenHas.set(world.hasScore("#x", "s"));
                }
                return new int[]{1, 1};
            });
            JitExecState stA = new JitExecState();
            jit.execute(idCb, stA, wA, null, 0, 64, 0, 0f, 0f);
            assertNull(seenRaw.get(), "Callback must see NULL (absent), NOT stale 999 or 0!");
            assertFalse(seenHas.get(), "hasScore must be false after dirty reset flush!");
            assertFalse(wA.hasScore("#x", "s"), "Score must remain absent after function exit!");

            MockWorld wB = new MockWorld();
            wB.setScore("#x", "s", 777);
            wB.setOpaqueHandler((world, rec) -> new int[]{1, 1});
            JitExecState stB = new JitExecState();
            jit.execute(idNoCb, stB, wB, null, 0, 64, 0, 0f, 0f);
            assertFalse(wB.hasScore("#x", "s"), "Promoted reset must leave #x absent!");
        }
    }

    @Test
    void cleanPromotedRegisterReloadsWhenMutatedByCallback() {
        String src = """
                scoreboard players operation #out s = #x s
                scoreboard players operation #out s += #x s
                modcmd:maybe_mutate_x
                scoreboard players operation #out s += #x s
                scoreboard players operation #out s += #x s
                """;
        ResourceId id = ResourceId.of("s3b", "clean_reg");
        Map<String, ObjectiveKind> kinds = Map.of("s", ObjectiveKind.DUMMY);
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(id, src, kinds))
                .build();

        try (TieredJitEngine jit = newEngine(pack)) {
            jit.compileNow(id);

            MockWorld wMut = new MockWorld();
            wMut.setScore("#x", "s", 10);
            wMut.setOpaqueHandler((world, rec) -> {
                world.setScore("#x", "s", 99);
                return new int[]{1, 1};
            });
            JitExecState stMut = new JitExecState();
            jit.execute(id, stMut, wMut, null, 0, 64, 0, 0f, 0f);
            assertEquals(218, wMut.getScore("#out", "s"),
                    "Clean register #x MUST reload 99 after callback mutation (10+10+99+99=218)!");

            MockWorld wClean = new MockWorld();
            wClean.setScore("#x", "s", 10);
            wClean.setOpaqueHandler((world, rec) -> new int[]{1, 1});
            JitExecState stClean = new JitExecState();
            jit.execute(id, stClean, wClean, null, 0, 64, 0, 0f, 0f);
            assertEquals(40, wClean.getScore("#out", "s"));
        }
    }

    @Test
    void exceptionUnwindAndOutlinedCfgPreservePromotedBarrierParity() {
        // Exception inside barrier: pre-barrier SlotFlush already wrote #x=17!
        String throwSrc = """
                scoreboard players set #x s 10
                scoreboard players add #x s 3
                scoreboard players add #x s 4
                modcmd:throw_boom
                scoreboard players add #x s 100
                """;
        ResourceId throwId = ResourceId.of("s3b", "throw_barrier");
        IrPack throwPack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(throwId, throwSrc, Map.of("s", ObjectiveKind.DUMMY)))
                .build();
        try (TieredJitEngine jit = newEngine(throwPack)) {
            jit.compileNow(throwId);
            MockWorld wErr = new MockWorld();
            wErr.setOpaqueHandler((world, rec) -> {
                throw new IllegalStateException("modded barrier crash");
            });
            JitExecState stErr = new JitExecState();
            assertThrows(RuntimeException.class, () -> jit.execute(throwId, stErr, wErr, null, 0, 64, 0, 0f, 0f));
            assertEquals(17, wErr.getScore("#x", "s"), "Dirty #x=17 before crash MUST already be flushed!");
        }

        // Outlined CFG (CfgMethodOutliner forced via tiny splitBudgetBytes=400) with barriers + callbacks!
        StringBuilder big = new StringBuilder();
        big.append("scoreboard players set #x s 1\n");
        for (int i = 0; i < 12; i++) {
            big.append("scoreboard players add #x s 2\n");
            big.append("modcmd:step_").append(i).append('\n');
        }
        ResourceId bigId = ResourceId.of("s3b", "outlined_barriers");
        IrPack bigPack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(bigId, big.toString(), Map.of("s", ObjectiveKind.DUMMY)))
                .build();
        try (TieredJitEngine jit = new TieredJitEngine(
                bigPack, MockRuntimeOps.abiSpec(), IrPassPipeline.allEnabled(), true, 400, 1, false)) {
            jit.compileNow(bigId);
            MockWorld wJit = new MockWorld();
            MockWorld wRef = new MockWorld();
            MockWorld.OpaqueHandler handler = (world, rec) -> {
                if (rec.rawText().contains("step_5")) {
                    int cur = world.getScore("#x", "s");
                    world.setScore("#x", "s", cur + 100);
                }
                return new int[]{1, 1};
            };
            wJit.setOpaqueHandler(handler);
            wRef.setOpaqueHandler(handler);

            JitExecState stOut = new JitExecState();
            jit.execute(bigId, stOut, wJit, null, 0, 64, 0, 0f, 0f);
            new VanillaReferenceInterpreter(bigPack).execute(
                    bigId, wRef, null, 0, 64, 0, 0f, 0f, new VanillaReferenceInterpreter.ExecConfig(65536, 65536));

            assertEquals(wRef.getScore("#x", "s"), wJit.getScore("#x", "s"),
                    "Outlined function with barriers must match VanillaReferenceInterpreter bit-for-bit!");
            assertEquals(125, wJit.getScore("#x", "s"));
        }
    }
}
