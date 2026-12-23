package com.mcfjit.jit.macro;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.ir.model.IrFunction;

import java.lang.invoke.MethodHandle;
import java.util.List;

/**
 * Decoupled SPI bridging {@code :mcf-brigadier-frontend} to {@code :mcf-jit-codegen}
 * ({@code McfBytecodeCompiler}) without introducing a compile dependency from frontend to codegen.
 * <p>
 * Production implementations override {@link #compileFused} (Wave R3) to emit BOTH Phase-1 guards
 * / unboxed hole extraction AND Phase-2 Orthogonal IR v2 CFG bytecode into ONE single unloadable
 * HiddenClass implementing {@link FusedMacroInvoker} (zero {@code Object[]} allocation, zero
 * primitive boxing, zero {@code MethodHandle.invokeExact}). Lightweight unit-test stubs may simply
 * implement the functional method {@link #compile(IrFunction)}.
 */
@FunctionalInterface
public interface IrPhase2Compiler {

    /**
     * Compiles {@code irFunction} into a standalone Phase-2 {@link MethodHandle} (used primarily
     * by frontend unit tests stubbing Phase 2 with a capture MethodHandle).
     */
    MethodHandle compile(IrFunction irFunction);

    /**
     * Wave R3 Single-Class Unboxed Parse+IR Fusion: compiles {@code lines} (Phase 1) and
     * {@code irFunction} (Phase 2) into ONE single unloadable HiddenClass implementing
     * {@link FusedMacroInvoker}.
     */
    default <S> FusedMacroInvoker<S> compileFused(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFunction,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        MethodHandle mh = compile(irFunction);
        if (mh == null) {
            return null;
        }
        return FusedMacroGuardCompiler.<S>compileMultiLineInvoker(lines, mh, unpacker, maxRedirectDepth).invoker();
    }

    /**
     * Same as {@link #compileFused(List, IrFunction, McArgUnpacker, int)}, additionally specifying
     * whether Phase-2 should capture top-level command results and write {@code lastSuccess} and
     * {@code lastResult} back to {@code state} at exit ({@code true} for single-line
     * {@link Tier4FusedMacroLine}, {@code false} for whole-function {@link Tier4FusedMacroFunction}).
     */
    default <S> FusedMacroInvoker<S> compileFused(
            List<FusedMacroGuardCompiler.LineSpec> lines,
            IrFunction irFunction,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    ) {
        return compileFused(lines, irFunction, unpacker, maxRedirectDepth);
    }
}
