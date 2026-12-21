package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.ir.model.IrFunction;

import java.lang.invoke.MethodHandle;

/**
 * Decoupled SPI bridging `:mcf-brigadier-frontend` to `:mcf-jit-codegen` ({@code McfBytecodeCompiler})
 * without introducing a compile dependency from frontend to codegen.
 * <p>
 * Implementations compile the fused {@link IrFunction} (parameterized by synthetic hole slots
 * {@code __hole_0 .. __hole_{K-1}}) and return a {@link MethodHandle} with adapted type:
 * {@code (Object state, Object level, Object exec, double x, double y, double z, float yaw, float pitch, int flags, Object[] holeArgs) -> void},
 * or {@code null} if compilation is declined.
 */
@FunctionalInterface
public interface IrPhase2Compiler {

    /**
     * Compiles {@code irFunction} into a Phase-2 executable {@link MethodHandle}.
     *
     * @param irFunction lifted Orthogonal IR v2 function for one stabilized macro shape
     * @return bound {@code MethodHandle} matching {@link FusedMacroInvoker#PHASE2_METHOD_TYPE}, or {@code null}
     */
    MethodHandle compile(IrFunction irFunction);
}
