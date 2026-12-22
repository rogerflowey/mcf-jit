package com.mcfjit.jit;

import com.mcfjit.ir.analysis.EffectSummary;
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
import com.mcfjit.jit.abi.ShadowSpillMeta;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Stage 3B.1 test suite covering Shadow Spill Frames + {@code callbackSeq}
 * optimistic reload guards across all 8 required scenarios (plus outlining, depth overflow,
 * and exception unwind safety).
 */
class Stage3BShadowSpillFrameTest {

    private static final McFunctionParser PARSER = new McFunctionParser();

    private static final CallSiteResolver NOOP_RESOLVER = new CallSiteResolver() {
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return null; }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return null; }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return null; }
    };

    private static TieredJitEngine newEngine(IrPack pack) {
        return new TieredJitEngine(pack, RuntimeAbiSpec.forMock(), IrPassPipeline.allEnabled(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, false);
    }

    // ---- 1. No-callback coalescing ----

    @Test
    void noCallbackCoalescingEliminatesMidFunctionScoreWritesAndReloads() {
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
            w.resetPerfCounters();

            JitExecState st = new JitExecState();
            jit.execute(id, st, w, player, 0, 64, 0, 0f, 0f);

            assertEquals(26, w.getScore("#x", "s"), "Final coalesced score must be 10+5+7+3+1=26");
            assertEquals(0, st.callbackSeq, "No scoreboard callback fired -> callbackSeq must stay 0");
            assertNull(w.getActiveSpillState(), "activeSpillState must be cleanly detached on exit");
            assertEquals(0, st.spillDepth, "spillDepth must return to 0");
            assertTrue(barriersExecuted.get() >= 2, "Opaque barriers must still execute");
            // 1 write at function exit ONLY (must-def-before-use skips entry SlotLoad; 0 mid-fn flushes; 0 SlotLoads!)
            // Note: w.getScore("#x", "s") above added +1 read after execution; check before reading!

            w.resetPerfCounters();
            st.reset(65536, 65536, false);
            jit.execute(id, st, w, player, 0, 64, 0, 0f, 0f);
            assertEquals(1L, w.scoreMapAccessCount(),
                    "Expected EXACTLY 1 scoreboard access (single exit flush) across 4 barriers with 0 callbacks!");
            assertEquals(0, st.callbackSeq);
            assertEquals(26, w.getScore("#x", "s"));
        }
    }

    // ---- 2. Callback READ triggers drain (direct score read + ServerFunctionManager-style nested function) ----

    @Test
    void callbackReadTriggersDrainAndSeesFreshlyWrittenPromotedValue() {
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
            assertEquals(15, seenInCallback.get(), "Callback reading #x must see drained value 15 (not stale 999!)");
            assertEquals(17, wA.getScore("#x", "s"));
            assertTrue(stA.callbackSeq > 0, "Drain must bump callbackSeq");
            assertNull(wA.getActiveSpillState());

            // Sub-case B: Nested function callback (mirrors MixinServerFunctionManager.execute)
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
                    "Nested reward function must observe drained #x=15");
            assertEquals(17, wB.getScore("#x", "s"));
            assertTrue(stB.callbackSeq > 0);
            assertNull(wB.getActiveSpillState());
        }
    }

    // ---- 3. Callback / Mod WRITE triggers drain + exact WAW parity ----

    @Test
    void callbackWriteAndResetTriggerDrainAndPreserveExactWawOrdering() {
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
            assertEquals(14, preMutateVal.get(), "Drain must write caller's 14 BEFORE mod's write!");
            assertEquals(43, wA.getScore("#x", "s"), "Caller must reload 42 and add 1 -> 43");
            assertTrue(stA.callbackSeq > 0);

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
            assertTrue(stC.callbackSeq > 0);
        }
    }

    // ---- 4. Dirty RESET (presentMask=0, dirtyMask=1) ----

    @Test
    void dirtyResetFlushesAsResetNamedScoreNotSetZero() {
        // Ensure #x survives Mem2Reg DSE with weight >= 3 so #x IS register-promoted!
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

            // Sub-case A: Pre-existing #x=999 -> function sets then resets #x -> callback reads #x -> MUST see null/absent!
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
            assertFalse(seenHas.get(), "hasScore must be false after dirty reset drain!");
            assertFalse(wA.hasScore("#x", "s"), "Score must remain absent after function exit!");

            // Sub-case B: No-callback barriers -> 0 mid-function flushes, single resetNamedScore for #x at exit!
            MockWorld wB = new MockWorld();
            wB.setScore("#x", "s", 777);
            wB.setOpaqueHandler((world, rec) -> new int[]{1, 1});
            wB.resetPerfCounters();
            JitExecState stB = new JitExecState();
            jit.execute(idNoCb, stB, wB, null, 0, 64, 0, 0f, 0f);
            assertEquals(0, stB.callbackSeq);
            // ONLY 1 scoreboard access across 2 barriers: single exit resetNamedScore(#x)!
            assertEquals(1L, wB.scoreMapAccessCount(),
                    "Expected ONLY 1 scoreboard access (single exit resetNamedScore #x) across 2 no-callback barriers!");
            assertFalse(wB.hasScore("#x", "s"), "Exit SlotFlush must execute resetNamedScore, leaving #x absent!");
        }
    }

    // ---- 5. Clean register (dirtyMask=0, presentMask=1) mutated by callback ----

    @Test
    void cleanPromotedRegisterReloadsWhenMutatedByCallbackAndSkipsReloadWhenNot() {
        // Both #x (clean, read 4x) and #out (dirty, written 3x) are promoted into JVM registers!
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

            // Sub-case A: Callback mutates clean #x from 10 -> 99!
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
            assertTrue(stMut.callbackSeq > 0);

            // Sub-case B: No callback -> #x is NEVER reloaded after barrier!
            MockWorld wClean = new MockWorld();
            wClean.setScore("#x", "s", 10);
            wClean.setOpaqueHandler((world, rec) -> new int[]{1, 1});
            wClean.resetPerfCounters();
            JitExecState stClean = new JitExecState();
            jit.execute(id, stClean, wClean, null, 0, 64, 0, 0f, 0f);
            long accesses = wClean.scoreMapAccessCount();
            assertEquals(0, stClean.callbackSeq);
            assertEquals(40, wClean.getScore("#out", "s"));
            // ONLY 1 entry SlotLoad(#x) + 1 exit SlotFlush(#out) = 2 accesses (ZERO mid-fn flush, ZERO post-barrier SlotLoad!)
            assertEquals(2L, accesses, "Expected EXACTLY 2 score accesses (1 entry load #x + 1 exit flush #out)!");
        }
    }

    // ---- 6. Non-DUMMY criterion update during barrier does NOT trigger drain for DUMMY-only function ----

    @Test
    void nonDummyCriterionMutationDoesNotDrainDummyOnlyShadowFrame() {
        String src = """
                scoreboard players set #x s 10
                scoreboard players add #x s 5
                modcmd:kill_updates_death_count
                scoreboard players add #x s 2
                """;
        ResourceId id = ResourceId.of("s3b", "criterion_no_drain");
        Map<String, ObjectiveKind> kinds = Map.of("s", ObjectiveKind.DUMMY);
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(PARSER.parseFunction(id, src, kinds))
                .build();

        try (TieredJitEngine jit = newEngine(pack)) {
            jit.compileNow(id);

            MockWorld w = new MockWorld();
            w.markCriterionObjective("deathCount");
            w.setScore("#x", "s", 1); // old value before function
            AtomicInteger nonDummyCountDuringBarrier = new AtomicInteger(-1);
            w.setOpaqueHandler((world, rec) -> {
                JitExecState active = (JitExecState) world.getActiveSpillState();
                assertNotNull(active, "Shadow spill frame must be active during barrier");
                nonDummyCountDuringBarrier.set(active.nonDummyActiveCount);
                // Mutating non-DUMMY criterion objective MUST NOT trigger drain!
                world.setScore("Alice", "deathCount", 1);
                return new int[]{1, 1};
            });

            JitExecState st = new JitExecState();
            jit.execute(id, st, w, null, 0, 64, 0, 0f, 0f);

            assertEquals(0, nonDummyCountDuringBarrier.get(), "DUMMY-only function must have nonDummyActiveCount==0");
            assertEquals(0, st.callbackSeq, "Updating deathCount criterion MUST NOT trigger drain or bump callbackSeq!");
            assertEquals(17, w.getScore("#x", "s"));
            assertEquals(1, w.getScore("Alice", "deathCount"));
        }
    }

    // ---- 7. Promoted non-DUMMY objective DOES set nonDummyActiveCount > 0 and trigger drain ----

    @Test
    void promotedNonDummyObjectiveSetsNonDummyActiveCountAndDrainsOnCriterionAccess() throws Throwable {
        ScoreSlot trigSlot = new ScoreSlot(new ScoreHolder.Named("#t"), "my_trig", false);
        PromotedSlot ps = new PromotedSlot(0, trigSlot, "#t", "my_trig");
        List<LoweredInst> b0 = List.of(
                new LoweredInst.WriteStateInst(new StateLoc.Score(trigSlot), Expr.Const.ofInt(55), 0, false, 1),
                new LoweredInst.SlotFlush(0, trigSlot, 2),
                new LoweredInst.CtxMaterialize(2),
                new LoweredInst.IntrinsicInst(OpRegistry.OPAQUE_ACTION,
                        List.of(Expr.Const.ofString("modcmd:touch_trigger"), Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)),
                        -1, false, 2),
                new LoweredInst.SlotLoad(0, trigSlot, 2),
                new LoweredInst.Jump(1, 3)
        );
        List<LoweredInst> b1 = List.of(
                new LoweredInst.SlotFlush(0, trigSlot, 4),
                new LoweredInst.ExitInst(4)
        );
        LoweredFunction lf = new LoweredFunction(
                ResourceId.of("s3b", "non_dummy_promoted"),
                FunctionKind.PLAIN,
                List.of(),
                "non_dummy.mcfunction",
                List.of(ps),
                Map.of(),
                0, 0, 0, 0,
                1,
                List.of(new BasicBlock(0, b0), new BasicBlock(1, b1)),
                List.of(),
                true
        );

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileLowered(lf, NOOP_RESOLVER);
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(),
                MethodType.methodType(void.class, JitExecState.class, MockWorld.class,
                        MockEntity.class, double.class, double.class, double.class, float.class, float.class, int.class));
        MethodHandle mh = loaded.entryHandle();

        MockWorld w = new MockWorld();
        w.markCriterionObjective("my_trig");
        AtomicInteger nonDummyCount = new AtomicInteger(-1);
        AtomicInteger seenTrigger = new AtomicInteger(-1);
        w.setOpaqueHandler((world, rec) -> {
            JitExecState active = (JitExecState) world.getActiveSpillState();
            assertNotNull(active);
            nonDummyCount.set(active.nonDummyActiveCount);
            // Reading criterion objective MUST trigger drain because nonDummyActiveCount > 0!
            seenTrigger.set(world.getScore("#t", "my_trig"));
            world.setScore("#t", "my_trig", 88);
            return new int[]{1, 1};
        });

        JitExecState st = new JitExecState();
        mh.invoke(st, w, null, 0.0, 64.0, 0.0, 0.0f, 0.0f, 0);

        assertEquals(1, nonDummyCount.get(), "Non-DUMMY promoted slot must set nonDummyActiveCount == 1");
        assertEquals(55, seenTrigger.get(), "Criterion read must drain #t=55 first!");
        assertEquals(88, w.getScore("#t", "my_trig"), "Final score must keep callback's 88!");
        assertTrue(st.callbackSeq > 0);
        assertEquals(0, st.nonDummyActiveCount);
        assertNull(w.getActiveSpillState());
    }

    // ---- 8. Nested shadow frames + Depth overflow (>16) + Exception unwind + Outlined CFG ----

    @Test
    void nestedFramesDepthOverflowExceptionUnwindAndOutlinedCfgStay100PercentSound() {
        // 8a. Nested frames on same state -> outer-to-inner WAW drain + clean non-drain pop
        MockWorld w = new MockWorld();
        ScoreSlot slotX = ScoreSlot.dummyNamed("#x", "s");
        PromotedSlot psX = new PromotedSlot(0, slotX, "#x", "s");
        ShadowSpillMeta meta = ShadowSpillMeta.create(List.of(psX), 1L, 1L);

        JitExecState st = new JitExecState();
        int seq0 = st.callbackSeq;
        int b0 = MockRuntimeOps.beginShadowSpill(st, w, meta, 1L, 1L);
        assertTrue(b0 >= 0);
        st.spillVals[b0] = 10;

        int seq1 = st.callbackSeq;
        int b1 = MockRuntimeOps.beginShadowSpill(st, w, meta, 1L, 1L);
        assertTrue(b1 > b0);
        st.spillVals[b1] = 20;
        assertEquals(2, st.spillDepth);

        // Drain inside inner frame -> outer (10) flushes FIRST, inner (20) overwrites SECOND!
        assertEquals(20, w.getScore("#x", "s"), "Outer-to-inner WAW must yield inner's newer value 20!");
        assertEquals(0, st.spillDepth);
        assertNull(w.getActiveSpillState());
        assertTrue(MockRuntimeOps.endShadowSpill(st, w, seq1, b1));
        assertTrue(MockRuntimeOps.endShadowSpill(st, w, seq0, b0));

        // 8b. Depth overflow (>16 nested frames) -> drains 0..15 in WAW order and returns -4 for 17th
        MockWorld wOv = new MockWorld();
        JitExecState stOv = new JitExecState();
        for (int i = 0; i < JitExecState.MAX_SHADOW_SPILL_DEPTH; i++) {
            int bi = MockRuntimeOps.beginShadowSpill(stOv, wOv, meta, 1L, 1L);
            assertTrue(bi >= 0);
            stOv.spillVals[bi] = 100 + i;
        }
        assertEquals(JitExecState.MAX_SHADOW_SPILL_DEPTH, stOv.spillDepth);
        int overflowBase = MockRuntimeOps.beginShadowSpill(stOv, wOv, meta, 1L, 1L);
        assertEquals(-4, overflowBase, "17th frame with dirty slots must trigger overflow drain and return -4");
        assertEquals(115, wOv.getScore("#x", "s"), "Outer 16 frames must drain outer-to-inner -> 115!");
        assertEquals(0, stOv.spillDepth);
        assertNull(wOv.getActiveSpillState());
        assertTrue(MockRuntimeOps.endShadowSpill(stOv, wOv, 0, overflowBase));

        // 8c. Exception unwind inside compiled barrier -> drains pending dirty slots & detaches activeSpillState!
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
            assertNull(wErr.getActiveSpillState(), "Exception unwind MUST detach activeSpillState!");
            assertEquals(0, stErr.spillDepth, "Exception unwind MUST drain spillDepth to 0!");
            assertEquals(17, wErr.getScore("#x", "s"), "Dirty #x=17 before crash MUST be drained!");

            // Also verify scrub() clears every reference cleanly
            stErr.scrub();
            assertNull(stErr.spillLevel);
            assertNull(stErr.spillDrainHook);
            for (int i = 0; i < JitExecState.MAX_SHADOW_SPILL_DEPTH; i++) {
                assertNull(stErr.spillSlotsMeta[i]);
                assertNull(stErr.spillPrevSentinels[i]);
                assertNull(stErr.spillLevels[i]);
            }
        }

        // 8d. Outlined CFG (CfgMethodOutliner forced via tiny splitBudgetBytes=400) with barriers + callbacks + reset!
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
                bigPack, RuntimeAbiSpec.forMock(), IrPassPipeline.allEnabled(), true, 400, 1, false)) {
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
                    "Outlined function with shadow-spill barriers must match VanillaReferenceInterpreter bit-for-bit!");
            assertEquals(125, wJit.getScore("#x", "s"));
            assertNull(wJit.getActiveSpillState());
        }
    }
}
