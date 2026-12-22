package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;

import java.lang.invoke.MethodType;

/**
 * Tier-4 fused Phase-1 (Parse/Guard ASM) → Phase-2 (Native Orthogonal IR v2 ASM) invoker.
 * <p>
 * Generated hidden classes bind the Phase-2 {@link java.lang.invoke.MethodHandle} as a
 * {@code ConstantDynamic} constant ({@code MethodHandles.classDataAt}) and invoke it via
 * {@code MethodHandle.invokeExact} immediately after all hoisted Phase-1 guards pass, allowing
 * HotSpot C2 to inline Phase 1 and Phase 2 into a single native code frame with scalar replacement
 * eliminating the temporary {@code holeArgs[]} array.
 *
 * @param <S> Brigadier command source type
 */
@FunctionalInterface
public interface FusedMacroInvoker<S> {

    /** Exact erased {@link MethodType} required for Phase-2 {@code MethodHandle}s invoked by generated classes. */
    MethodType PHASE2_METHOD_TYPE = MethodType.methodType(
            void.class,
            Object.class,    // JitExecState
            Object.class,    // ServerLevel
            Object.class,    // Entity executor
            double.class,    // x
            double.class,    // y
            double.class,    // z
            float.class,     // yaw
            float.class,     // pitch
            int.class,       // ctxFlags
            Object[].class   // holeArgs
    );

    /**
     * Executes Phase-1 hoisted guards + hole extraction and, if all pass, invokes the fused
     * Phase-2 IR-ASM directly.
     *
     * @return {@code true} iff Phase-1 succeeded and Phase-2 executed; {@code false} on clean
     *         zero-side-effect deopt to Tier 3 / Tier 2 / Vanilla
     */
    boolean tryExecute(
            S source,
            Object permissionKey,
            Object[] rawMacroArgs,
            IncrementalParseState<CommandTrackedInput<S>> reusableState,
            Object execState,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    );
}
