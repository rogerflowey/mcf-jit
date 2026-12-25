package com.mcfjit.runtime;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link TieredCallSiteRuntime} Step-4 enhancements:
 * <ul>
 *   <li>Direct macro callsite binding ({@link TieredCallSiteRuntime#installDirectMacroCallSite}) &amp;
 *       atomic teardown on {@link TieredCallSiteRuntime#resetDirectMacroCallSite} and
 *       {@link TieredCallSiteRuntime#clearMacroInterceptorHandles}</li>
 *   <li>Zero-wrapper direct binding for pure Tier-1 {@code STRUCTURED_MACRO}s when the
 *       {@link TieredCallSiteRuntime.MacroCallInterceptor} resolves {@code null}</li>
 *   <li>Direct {@link TieredCallSiteRuntime#invokePlainDirect} execution for plain functions</li>
 * </ul>
 */
class Layer2DirectMacroAndPredRuntimeTest {

    public static void directMacroSpy(
            AtomicInteger directHits,
            MethodHandle fallback,
            JitExecState state,
            MockWorld level,
            MockEntity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int flags,
            Object[] macroArgs
    ) throws Throwable {
        if (macroArgs != null && macroArgs.length == 1 && Integer.valueOf(7).equals(macroArgs[0])) {
            directHits.incrementAndGet();
            level.setScore("#direct_hit", "s", level.getScore("#direct_hit", "s") + 1);
            return;
        }
        fallback.invokeExact(state, level, exec, x, y, z, yaw, pitch, flags, macroArgs);
    }

    @Test
    void directMacroCallSiteInstallFallbackAndClearHandlesTeardown() throws Throwable {
        ResourceId macroId = ResourceId.parse("dm:target");
        ResourceId callerId = ResourceId.parse("dm:caller");

        IrFunction dynMacro = new IrFunction(
                macroId,
                FunctionKind.DYNAMIC_MACRO,
                List.of(new MacroParamSchema("k", MacroParamSchema.MacroParamType.INT)),
                Region.EMPTY,
                ConstPool.EMPTY,
                "target.mcfunction",
                List.of("$scoreboard players set #x s $(k)")
        );
        IrFunction caller = new IrFunction(
                callerId,
                FunctionKind.PLAIN,
                List.of(),
                Region.of(new IrOp.Call(
                        new Callee.ParamMacro(macroId, List.of("k"), null, null, null, null),
                        List.of(new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#arg", "s")), ValueType.INT)),
                        0, 1)),
                ConstPool.EMPTY
        );
        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(dynMacro)
                .addFunction(caller)
                .build();

        AtomicInteger directHits = new AtomicInteger();
        AtomicInteger fallbackHits = new AtomicInteger();

        Tier0FallbackInvoker<MockWorld, MockEntity> tier0 =
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {
                    fallbackHits.incrementAndGet();
                    w.setScore("#fallback_hit", "s", w.getScore("#fallback_hit", "s") + 1);
                };

        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .pipeline(new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(false)))
                .build();

        MethodHandle spyMh = MethodHandles.lookup().findStatic(
                Layer2DirectMacroAndPredRuntimeTest.class, "directMacroSpy",
                MethodType.methodType(void.class, AtomicInteger.class, MethodHandle.class,
                        JitExecState.class, MockWorld.class, MockEntity.class,
                        double.class, double.class, double.class, float.class, float.class, int.class, Object[].class));

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt =
                     new TieredCallSiteRuntime<>(cfg, LazyFunctionProvider.fromStaticPack(pack), tier0)) {
            rt.compileNow(callerId);
            long genId = rt.reloadGeneration();

            assertTrue(rt.installDirectMacroCallSite(macroId, genId,
                    fb -> MethodHandles.insertArguments(spyMh, 0, directHits, fb)));

            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            // 1. Guard matches (arg == 7) -> hits direct bound MH with ZERO trampoline fallback
            world.setScore("#arg", "s", 7);
            JitExecState st1 = rt.borrowState();
            st1.remainingQuota = 1000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st1, world, player, 0, 64, 0, 0, 0, 0));
            rt.releaseState(st1);
            assertEquals(1, directHits.get());
            assertEquals(0, fallbackHits.get());

            // 2. Guard misses (arg == 99) -> falls through cleanly to trampoline/Tier-0
            world.setScore("#arg", "s", 99);
            JitExecState st2 = rt.borrowState();
            st2.remainingQuota = 1000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st2, world, player, 0, 64, 0, 0, 0, 0));
            rt.releaseState(st2);
            assertEquals(1, directHits.get());
            assertEquals(1, fallbackHits.get());

            // 3. clearMacroInterceptorHandles MUST detach direct override immediately!
            rt.clearMacroInterceptorHandles();
            world.setScore("#arg", "s", 7);
            JitExecState st3 = rt.borrowState();
            st3.remainingQuota = 1000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st3, world, player, 0, 64, 0, 0, 0, 0));
            rt.releaseState(st3);
            assertEquals(1, directHits.get(), "After clearMacroInterceptorHandles, direct override MUST be detached");
            assertEquals(2, fallbackHits.get());
        }
    }

    @Test
    void pureTier1StructuredMacroBypassesInterceptorWrapperAndInvokePlainDirectWorks() throws Throwable {
        ResourceId macroId = ResourceId.parse("dm:pure_m");
        ResourceId callerId = ResourceId.parse("dm:caller_m");
        ResourceId plainId = ResourceId.parse("dm:plain_pred");

        IrFunction pureMacro = new IrFunction(
                macroId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("v", MacroParamSchema.MacroParamType.INT)),
                Region.of(new IrOp.WriteState(
                        new StateLoc.Score(ScoreSlot.dummyNamed("#m_out", "s")),
                        new Expr.MacroArg("v", ValueType.INT), true, 1)),
                ConstPool.EMPTY
        );
        IrFunction caller = new IrFunction(
                callerId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Call(
                        new Callee.ParamMacro(macroId, List.of("v"), null, null, null, null),
                        List.of(Expr.Const.ofInt(123)), 0, 1)),
                ConstPool.EMPTY
        );
        IrPack parsed = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("dm:plain_pred", "return 42\n")
                .build();
        IrPack pack = parsed.toBuilder()
                .addFunction(pureMacro)
                .addFunction(caller)
                .build();

        AtomicInteger interceptorInvokeCalls = new AtomicInteger();
        RuntimeConfig cfg = RuntimeConfig.builder(MockRuntimeOps.abiSpec())
                .tier1Threshold(1)
                .asyncCompileOpThreshold(1000)
                .pipeline(new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(false)))
                .build();

        try (TieredCallSiteRuntime<MockWorld, MockEntity> rt = new TieredCallSiteRuntime<>(
                cfg, LazyFunctionProvider.fromStaticPack(pack),
                (fnId, isMacro, st, w, e, x, y, z, yaw, pitch, fl, args) -> {})) {
            rt.setMacroCallInterceptor(new TieredCallSiteRuntime.MacroCallInterceptor<>() {
                @Override public boolean supportsHandleCaching() { return true; }
                @Override public Object resolveMacroHandle(ResourceId fnId) { return null; }
                @Override public ExecOutcome tryInvokeMacro(
                        ResourceId fnId, JitExecState st, MockWorld l, MockEntity e,
                        double x, double y, double z, float yaw, float pitch, int f, Object[] args) {
                    interceptorInvokeCalls.incrementAndGet();
                    return null;
                }
            });

            rt.compileNow(macroId, true);
            rt.compileNow(callerId, false);
            rt.compileNow(plainId, false);

            MockWorld world = new MockWorld();
            MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            JitExecState st = rt.borrowState();
            st.remainingQuota = 1000;
            assertEquals(ExecOutcome.EXECUTED_OK, rt.tryExecute(callerId, st, world, player, 0, 64, 0, 0, 0, 0));
            assertEquals(123, world.getScore("#m_out", "s"));
            assertEquals(0, interceptorInvokeCalls.get(),
                    "Pure Tier-1 structured macro with null interceptor handle must bind directly with zero interceptor calls");

            st.hasReturned = false;
            st.returnValue = 0;
            rt.invokePlainDirect(plainId, st, world, player, 0, 64, 0, 0, 0, 0);
            assertTrue(st.hasReturned);
            assertEquals(42, st.returnValue);
            rt.releaseState(st);
        }
    }
}
