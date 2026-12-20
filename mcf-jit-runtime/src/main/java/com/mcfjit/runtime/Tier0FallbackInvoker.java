package com.mcfjit.runtime;

import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;

/**
 * SPI invoked by {@link TieredCallSiteRuntime} whenever a function executes at Tier-0
 * (cold warmup, async compilation in progress, failed fallback, or dynamic macro).
 * <p>
 * Minecraft adapters bind this to Vanilla {@code ExecutionContext} / {@code ServerFunctionManager};
 * unit tests bind this to {@code VanillaReferenceInterpreter} or a custom mock invoker.
 */
@FunctionalInterface
public interface Tier0FallbackInvoker<L, E> {

    void invoke(
            ResourceId fnId,
            boolean isMacro,
            JitExecState state,
            L level,
            E executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            String dim,
            Object[] macroArgs
    );
}
