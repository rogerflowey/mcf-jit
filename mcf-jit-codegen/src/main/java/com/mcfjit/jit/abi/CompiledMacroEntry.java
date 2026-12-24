package com.mcfjit.jit.abi;

/**
 * Zero-{@code MethodHandle} direct invocation bridge implemented by compiled structured-macro hidden classes.
 * Eliminates {@code LambdaForm$MH.invokeExact_MT}, {@code checkExactType}, and {@code checkCustomized}
 * overhead on runtime entry points and {@code #tag} dispatch loops.
 */
@FunctionalInterface
public interface CompiledMacroEntry {
    void invoke(
            JitExecState state,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) throws Throwable;
}
