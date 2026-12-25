package com.mcfjit.jit.macro;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.ir.model.IrFunction;

import java.util.List;

/**
 * SPI compiling Wave R3 single-class unboxed Parse+IR fused macro invokers ({@link FusedMacroInvoker})
 * combining Phase-1 guards/hole extraction ({@link FusedMacroGuardCompiler.Phase1Emitter}) and
 * Phase-2 Orthogonal IR v2 CFG bytecode into ONE single unloadable HiddenClass.
 */
@FunctionalInterface
public interface IrPhase2Compiler {

    /**
     * Wave R3 Single-Class Unboxed Parse+IR Fusion: compiles {@code lines} (Phase 1) and
     * {@code irFunction} (Phase 2) into ONE single unloadable HiddenClass implementing
     * {@link FusedMacroInvoker}, specifying whether Phase-2 should capture top-level command
     * results and write {@code lastSuccess} and {@code lastResult} back to {@code state} at exit
     * ({@code true} for single-line {@link Tier4FusedMacroLine}, {@code false} for whole-function
     * {@link Tier4FusedMacroFunction}).
     */
    <S> FusedMacroInvoker<S> compileFused(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFunction,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    );

    /** Convenience overload with {@code writeBackLastResultToState == false}. */
    default <S> FusedMacroInvoker<S> compileFused(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFunction,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileFused(lines, irFunction, unpacker, maxRedirectDepth, false);
    }
}
