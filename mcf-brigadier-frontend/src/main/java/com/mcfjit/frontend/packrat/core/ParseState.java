package com.mcfjit.frontend.packrat.core;

/**
 * Execution state for a Packrat parse pass.
 *
 * @param <S> input stream type
 */
public interface ParseState<S> {

    Scope scope();

    S input();

    int mark();

    void restore(int mark);

    Control acquireControl();

    void releaseControl();

    <T> T parse(NamedRule<S, T> rule);

    <T> T parseTopRule(NamedRule<S, T> rule);

    /**
     * Marks the currently executing rule (and its ancestors) as impure so its memo entry will not
     * be reused across incremental edits.
     */
    void taintCurrentRule();
}
