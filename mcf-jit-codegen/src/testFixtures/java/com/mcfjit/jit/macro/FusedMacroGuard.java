package com.mcfjit.jit.macro;

import com.mcfjit.frontend.packrat.fusion.*;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;

/**
 * Compiled OW2 ASM Phase-1 guard &amp; hole-extractor hidden class for a stabilized macro shape
 * (single line or atomic multi-line function).
 * <p>
 * Executes ALL hoisted guards (literal equality, empty-var guards, sibling-literal precedence,
 * earlier-argument shadowing, negative lookahead, and {@code canUse(source)} permissions) and
 * extracts every dynamic hole into {@code holeValuesOut[0..holeCount-1]} BEFORE any Phase-2
 * side-effecting IR instruction runs.
 *
 * @param <S> Brigadier command source type
 */
@FunctionalInterface
public interface FusedMacroGuard<S> {

    /**
     * Validates all Phase-1 guards and populates {@code holeValuesOut}.
     *
     * @param source         live command source for {@code canUse} permission checks
     * @param permissionKey  coarse/exact permission cache key for {@link CommandTrackedInput}
     * @param rawMacroArgs   caller's raw macro arguments aligned to the template's variable order
     *                       (may contain {@code Number}, {@code String}, Vanilla {@code Tag}, etc.)
     * @param holeValuesOut  pre-sized output array receiving extracted hole values for Phase-2 IR
     * @param reusableState  reusable unmemoized parse state (only touched in Mode-2 anchored parsing)
     * @return {@code true} iff EVERY guard passed and EVERY hole extracted cleanly; {@code false}
     *         for a zero-side-effect deopt to Tier 2 / Vanilla
     */
    boolean validateAndExtract(
            S source,
            Object permissionKey,
            Object[] rawMacroArgs,
            Object[] holeValuesOut,
            IncrementalParseState<CommandTrackedInput<S>> reusableState
    );
}
