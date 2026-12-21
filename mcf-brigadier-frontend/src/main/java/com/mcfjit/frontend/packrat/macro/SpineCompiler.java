package com.mcfjit.frontend.packrat.macro;

import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.TrackedInput;

/**
 * SPI for compiling a hot traced derivation shape into a Tier 3 {@link CompiledSpineExecutor}.
 * <p>
 * Invoked at most once per promoted {@link CompiledSpine}. Returning {@code null} marks the shape
 * ineligible so the macro line stays cleanly on Tier 2 / Tier 1 without repeated compilation attempts.
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 */
@FunctionalInterface
public interface SpineCompiler<S extends TrackedInput, T> {

    CompiledSpineExecutor<S, T> compile(
            Grammar<S, T> grammar,
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    );
}
