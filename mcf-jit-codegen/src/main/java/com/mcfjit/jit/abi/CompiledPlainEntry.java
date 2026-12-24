package com.mcfjit.jit.abi;

/**
 * Zero-{@code MethodHandle} direct invocation bridge implemented by compiled plain hidden classes.
 * Eliminates {@code LambdaForm$MH.invokeExact_MT}, {@code checkExactType}, and {@code checkCustomized}
 * overhead on runtime entry points and {@code #tag} dispatch loops.
 */
@FunctionalInterface
public interface CompiledPlainEntry {
    void invoke(
            JitExecState state,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable;
}
