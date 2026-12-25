package com.mcfjit.runtime;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted unit tests for pre-0.5.0 stabilization fixes in {@code :mcf-jit-runtime}:
 * <ul>
 *   <li><b>B-P0-1</b>: Pre-barrier promoted score flush persists across exception unwind in
 *       {@code tryExecuteInternal} and {@code tryExecuteCompiledSlot}</li>
 *   <li><b>B-P0-3</b>: {@code macroTrampoline}, {@code macroTrampolineSlow}, and
 *       {@code interceptedMacroDispatch} propagate {@link ExecOutcome#MID_EXEC_FAILED} via
 *       {@link TieredCallSiteRuntime.CalleeExecutionFailure} without double execution or
 *       blacklisting the caller</li>
 *   <li><b>P2-1 / P2-2 / P2-5</b>: {@link ScoreSlotTable} expired absent reuse in {@code putAbsent},
 *       absent-first eviction in {@code put}, metadata preservation in {@code putObjective(name, obj)},
 *       and full Murmur3 {@code fmix32} mixing</li>
 * </ul>
 */
class Pre050RuntimeFixesTest {

    // ---- B-P0-1: Promoted scores flushed before crashing barrier persist on exception unwind ----

    @Test
    void b_p0_1_tryExecuteInternalAndCompiledSlotPreserveFlushedScoresOnExceptionUnwind() {
        ResourceId crashFn1 = ResourceId.parse("bp01:crash_internal");
        ResourceId crashFn2 = ResourceId.parse("bp01:crash_slot");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("obj")
                .function("bp01:crash_internal", """
                        scoreboard players set #x obj 42
                        modcmd:boom_barrier
                        scoreboard players set #x obj 99
                        """)
                .function("bp01:crash_slot", """
                        scoreboard players set #y obj 77
                        modcmd:boom_barrier
                        scoreboard players set #y obj 88
                        """)
                .build();

        Tier0FallbackInvoker<MockWorld, MockEntity> noopFallback =
                (fnId, isMacro, st, lvl, ex, x, y, z, yaw, pitch, flags, args) -> {};
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .pipeline(IrPassPipeline.allEnabled())
                .enableCfgInlining(false)
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt =
                     new TieredCallSiteRuntime<>(cfg, LazyFunctionProvider.fromStaticPack(pack), noopFallback)) {
            rt.compileNow(crashFn1);
            rt.compileNow(crashFn2);

            MockWorld w1 = new MockWorld();
            w1.setOpaqueHandler((world, rec) -> {
                throw new RuntimeException("barrier threw");
            });
            JitExecState st1 = new JitExecState();
            st1.remainingQuota = 1000;
            ExecOutcome out1 = rt.tryExecute(crashFn1, st1, w1, null, 0, 64, 0, 0f, 0f, 0);

            assertEquals(ExecOutcome.MID_EXEC_FAILED, out1);
            assertEquals(42, w1.getScore("#x", "obj"),
                    "Dirty promoted score written before crashing barrier MUST be flushed");

            TieredCallSiteRuntime.FunctionSlot slot2 = rt.getCompiledSlot(crashFn2, false);
            assertNotNull(slot2);
            MockWorld w2 = new MockWorld();
            w2.setOpaqueHandler((world, rec) -> {
                throw new RuntimeException("barrier threw inside compiled slot");
            });
            JitExecState st2 = new JitExecState();
            st2.remainingQuota = 1000;
            ExecOutcome out2 = rt.tryExecuteCompiledSlot(
                    slot2, st2, w2, null, 0, 64, 0, 0f, 0f, 0, null, (List<MacroParamSchema>) null);

            assertEquals(ExecOutcome.MID_EXEC_FAILED, out2);
            assertEquals(77, w2.getScore("#y", "obj"),
                    "Dirty promoted score written before crashing barrier MUST be flushed");
        }
    }

    // ---- B-P0-3: Macro trampolines & interceptedMacroDispatch honor MID_EXEC_FAILED ----

    @Test
    void b_p0_3_macroTrampolineAndSlowPathAbortCleanlyOnMidExecFailedWithoutDoubleExecution() {
        ResourceId callerId = ResourceId.parse("bp03:caller");
        ResourceId calleeId = ResourceId.parse("bp03:macro_callee");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("obj")
                .function("bp03:macro_callee", "$scoreboard players set #tier1_ran obj $(val)\n")
                .function("bp03:caller", """
                        scoreboard players set #before obj 1
                        function bp03:macro_callee {val:10}
                        scoreboard players set #after obj 2
                        """)
                .build();

        AtomicInteger tier0Calls = new AtomicInteger();
        AtomicInteger interceptorCalls = new AtomicInteger();
        AtomicInteger resolveCalls = new AtomicInteger();
        Object cachedHandleToken = new Object();

        Tier0FallbackInvoker<MockWorld, MockEntity> fallback =
                (id, isMacro, st, lvl, ex, x, y, z, yaw, pitch, flags, args) -> {
                    tier0Calls.incrementAndGet();
                    lvl.setScore("#tier0_ran", "obj", 1);
                };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .pipeline(IrPassPipeline.allEnabled())
                .enableCfgInlining(false)
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt =
                     new TieredCallSiteRuntime<>(cfg, LazyFunctionProvider.fromStaticPack(pack), fallback)) {
            // Part A: Handle-caching interceptor exercises BOTH macroTrampolineSlow (call 1) AND macroTrampoline fast path (call 2)!
            rt.setMacroCallInterceptor(new TieredCallSiteRuntime.MacroCallInterceptor<>() {
                @Override
                public boolean supportsHandleCaching() {
                    return true;
                }

                @Override
                public Object resolveMacroHandle(ResourceId fnId) {
                    resolveCalls.incrementAndGet();
                    return fnId.equals(calleeId) ? cachedHandleToken : null;
                }

                @Override
                public ExecOutcome tryInvokeMacro(
                        ResourceId fnId, JitExecState state, MockWorld level, MockEntity executor,
                        double x, double y, double z, float yaw, float pitch, int ctxFlags, Object[] macroArgs
                ) {
                    fail("Expected tryInvokeMacroWithHandle to be called when supportsHandleCaching() is true");
                    return null;
                }

                @Override
                public ExecOutcome tryInvokeMacroWithHandle(
                        ResourceId fnId, Object cachedHandle, JitExecState state, MockWorld level, MockEntity executor,
                        double x, double y, double z, float yaw, float pitch, int ctxFlags, Object[] macroArgs
                ) {
                    assertSame(cachedHandleToken, cachedHandle);
                    interceptorCalls.incrementAndGet();
                    level.setScore("#partial", "obj", interceptorCalls.get());
                    return ExecOutcome.MID_EXEC_FAILED;
                }
            });

            rt.compileNow(callerId);

            // Call 1: resolves handle in macroTrampolineSlow and returns MID_EXEC_FAILED
            MockWorld w1 = new MockWorld();
            JitExecState st1 = new JitExecState();
            st1.remainingQuota = 1000;
            ExecOutcome out1 = rt.tryExecute(callerId, st1, w1, null, 0, 64, 0, 0f, 0f, 0);

            assertEquals(ExecOutcome.MID_EXEC_FAILED, out1, "macroTrampolineSlow MID_EXEC_FAILED must propagate");
            assertEquals(1, interceptorCalls.get(), "Interceptor must be called exactly ONCE (no fallthrough double-exec!)");
            assertEquals(1, resolveCalls.get());
            assertEquals(0, tier0Calls.get(), "Tier-0 fallback MUST NOT execute on MID_EXEC_FAILED");
            assertEquals(0, w1.getScore("#tier1_ran", "obj"), "Tier-1 macro MUST NOT execute on MID_EXEC_FAILED");
            assertEquals(0, w1.getScore("#after", "obj"), "Caller MUST abort immediately after macro MID_EXEC_FAILED");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId),
                    "Innocent caller slot MUST NOT be blacklisted on callee MID_EXEC_FAILED");
            assertEquals(0, rt.executionFailures(), "Caller executionFailures MUST NOT be incremented");

            // Call 2: hits cached handle fast path in macroTrampoline directly!
            MockWorld w2 = new MockWorld();
            JitExecState st2 = new JitExecState();
            st2.remainingQuota = 1000;
            ExecOutcome out2 = rt.tryExecute(callerId, st2, w2, null, 0, 64, 0, 0f, 0f, 0);

            assertEquals(ExecOutcome.MID_EXEC_FAILED, out2, "macroTrampoline fast path MID_EXEC_FAILED must propagate");
            assertEquals(2, interceptorCalls.get(),
                    "macroTrampoline fast path MUST NOT fall through to macroTrampolineSlow (would invoke interceptor twice!)");
            assertEquals(1, resolveCalls.get(), "Handle must remain cached on FunctionSlot");
            assertEquals(0, tier0Calls.get(), "Tier-0 fallback MUST NOT execute on fast-path MID_EXEC_FAILED");
            assertEquals(0, w2.getScore("#after", "obj"));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId));

            // Part B: Non-caching interceptor in macroTrampolineSlow
            AtomicInteger nonCacheCalls = new AtomicInteger();
            rt.setMacroCallInterceptor((fnId, st, lvl, ex, x, y, z, yaw, pitch, flags, args) -> {
                nonCacheCalls.incrementAndGet();
                return ExecOutcome.MID_EXEC_FAILED;
            });
            MockWorld w3 = new MockWorld();
            JitExecState st3 = new JitExecState();
            st3.remainingQuota = 1000;
            ExecOutcome out3 = rt.tryExecute(callerId, st3, w3, null, 0, 64, 0, 0f, 0f, 0);
            assertEquals(ExecOutcome.MID_EXEC_FAILED, out3);
            assertEquals(1, nonCacheCalls.get());
            assertEquals(0, tier0Calls.get());
            assertEquals(0, w3.getScore("#after", "obj"));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId));

            // Part C: interceptedMacroDispatch (compiled Tier-1 macro slot wrapped by active interceptor!)
            rt.compileNow(calleeId, true);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(calleeId, true));
            MockWorld w4 = new MockWorld();
            JitExecState st4 = new JitExecState();
            st4.remainingQuota = 1000;
            ExecOutcome out4 = rt.tryExecute(callerId, st4, w4, null, 0, 64, 0, 0f, 0f, 0);
            assertEquals(ExecOutcome.MID_EXEC_FAILED, out4, "interceptedMacroDispatch MID_EXEC_FAILED must propagate");
            assertEquals(2, nonCacheCalls.get(), "interceptedMacroDispatch must invoke interceptor once");
            assertEquals(0, tier0Calls.get(), "Tier-0 fallback MUST NOT execute on interceptedMacroDispatch MID_EXEC_FAILED");
            assertEquals(0, w4.getScore("#tier1_ran", "obj"),
                    "Tier-1 erased target MUST NOT execute after interceptor returned MID_EXEC_FAILED!");
            assertEquals(0, w4.getScore("#after", "obj"));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, rt.tierOf(callerId));
        }
    }

    // ---- P2-1 / P2-2 / P2-5: ScoreSlotTable Upgrades ----

    @Test
    void p2_1_p2_2_p2_5_scoreSlotTableNegativeEvictionMetadataPreservationAndFmix32() {
        ScoreSlotTable<Object, String, Object, Integer> table = new ScoreSlotTable<>();
        Object sb = new Object();
        table.ensureValid(sb, 1L);

        // 4 colliding keys with identical Java hashCode ("AaAa", "AaBB", "BBAa", "BBBB")
        String k0 = "AaAa";
        String k1 = "AaBB";
        String k2 = "BBAa";
        String k3 = "BBBB";
        assertEquals(k0.hashCode(), k1.hashCode());
        assertEquals(k0.hashCode(), k2.hashCode());
        assertEquals(k0.hashCode(), k3.hashCode());

        Object obj = new Object();

        // 1. P2-1 (putAbsent): 3 live positive scores + 1 expired absent slot (epoch 1) ->
        //    inserting a new absent entry at epoch 2 MUST reuse the expired absent slot, preserving all 3 live scores!
        table.put(k0, "o", k0, obj, 100, false, false);
        table.put(k1, "o", k1, obj, 200, false, false);
        table.put(k2, "o", k2, obj, 300, false, false);
        table.putAbsent(k3, "o", 1L);

        // New colliding key "AaAa" with same hash via another colliding string "CcCc"? Wait: build a 5th colliding string!
        // "AaAaAa", "AaAaBB", "AaBBAa", "AaBBBB", "BBAaAa" all share identical hashCode!
        table.clearAll();
        table.ensureValid(sb, 2L);
        String c0 = "AaAaAa";
        String c1 = "AaAaBB";
        String c2 = "AaBBAa";
        String c3 = "AaBBBB";
        String c4 = "BBAaAa";
        assertEquals(c0.hashCode(), c1.hashCode());
        assertEquals(c0.hashCode(), c2.hashCode());
        assertEquals(c0.hashCode(), c3.hashCode());
        assertEquals(c0.hashCode(), c4.hashCode());

        table.put(c0, "o", c0, obj, 10, false, false);
        table.put(c1, "o", c1, obj, 20, false, false);
        table.put(c2, "o", c2, obj, 30, false, false);
        table.putAbsent(c3, "o", 1L); // expired once epoch advances to 2L

        // putAbsent(c4, "o", 2L) MUST reclaim c3's expired absent slot instead of evicting live c0!
        table.putAbsent(c4, "o", 2L);
        assertTrue(table.findSlot(c0, "o") >= 0, "Live score c0 MUST NOT be evicted when an expired absent slot exists");
        assertTrue(table.findSlot(c1, "o") >= 0, "Live score c1 MUST remain present");
        assertTrue(table.findSlot(c2, "o") >= 0, "Live score c2 MUST remain present");
        assertEquals(ScoreSlotTable.SLOT_ABSENT, table.findSlotWithAbsent(c4, "o", 2L));

        // 2. P2-1 (put): 2 live scores + 1 expired absent (epoch 2) + 1 active absent (epoch 5) ->
        //    inserting live score c4 MUST evict the OLDEST/expired absent slot (epoch 2), keeping both live scores
        //    AND keeping the newer epoch-5 absent entry! (Epochs advance monotonically: 2 -> 5.)
        table.clearAll();
        table.ensureValid(sb, 3L);
        table.put(c0, "o", c0, obj, 11, false, false);
        table.put(c1, "o", c1, obj, 22, false, false);
        table.putAbsent(c2, "o", 2L);
        table.putAbsent(c3, "o", 2L);
        table.putAbsent(c2, "o", 5L); // updates c2 in-place to epoch 5 while c3 stays at older epoch 2

        table.put(c4, "o", c4, obj, 44, false, false);
        assertTrue(table.findSlot(c0, "o") >= 0, "Live score c0 MUST NOT be evicted by put() when absent slots exist");
        assertTrue(table.findSlot(c1, "o") >= 0, "Live score c1 MUST NOT be evicted by put() when absent slots exist");
        assertTrue(table.findSlot(c4, "o") >= 0, "Newly inserted live score c4 MUST be present");
        assertEquals(ScoreSlotTable.SLOT_ABSENT, table.findSlotWithAbsent(c2, "o", 5L),
                "put() should evict older/expired absent slot (epoch 2) before newer absent slot (epoch 5)");

        // 3. P2-5 (putObjective 2-arg metadata preservation):
        Object objA = new Object();
        Object objB = new Object();
        int metaSlot = table.putObjective("pts", objA, true, true);
        assertTrue(metaSlot >= 0);
        assertTrue(table.isObjectiveTrackedAt(metaSlot));
        assertTrue(table.isObjectiveReadOnlyAt(metaSlot));

        // Calling 2-arg putObjective with SAME objA at SAME gen MUST preserve OBJ_FLAG_META_VALID + tracked + readOnly!
        table.putObjective("pts", objA);
        int afterSame = table.findObjectiveSlotOrAbsent("pts");
        assertEquals(metaSlot, afterSame, "putObjective(name, sameObj) MUST preserve valid objective metadata flags");
        assertTrue(table.isObjectiveTrackedAt(afterSame));
        assertTrue(table.isObjectiveReadOnlyAt(afterSame));

        // Calling 2-arg putObjective with a DIFFERENT objective instance MUST clear stale metadata flags!
        table.putObjective("pts", objB);
        assertEquals(-1, table.findObjectiveSlotOrAbsent("pts"),
                "putObjective(name, differentObj) MUST clear stale metadata flags");
        assertSame(objB, table.objectiveCacheAt(metaSlot));

        // 4. P2-2 (Murmur3 fmix32 avalanche): 100 sequential keys should distribute cleanly across 512 slots with high hit rate
        table.clearAll();
        table.ensureValid(sb, 4L);
        for (int i = 0; i < 100; i++) {
            String h = "#holder_" + i;
            table.put(h, "score", h, objA, i, false, false);
        }
        int found = 0;
        for (int i = 0; i < 100; i++) {
            int idx = table.findSlot("#holder_" + i, "score");
            if (idx >= 0 && Integer.valueOf(i).equals(table.scoreAt(idx))) {
                found++;
            }
        }
        assertTrue(found >= 96, "Complete Murmur3 fmix32 should retain >=96/100 sequential entries in 512 slots (got " + found + ")");
    }
}
