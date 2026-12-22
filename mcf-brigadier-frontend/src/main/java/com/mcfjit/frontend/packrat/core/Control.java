package com.mcfjit.frontend.packrat.core;

/**
 * Cut-control handle passed to {@link Term} executions to commit the enclosing choice
 * (e.g. {@link Term#alternative} or {@link Term#optional}) and prevent backtracking past a cut point.
 */
public interface Control {

    /** No-op control used at memoized {@link Rule} boundaries so cuts never leak across rules. */
    Control UNBOUND = new Control() {
        @Override
        public void cut() {
        }

        @Override
        public boolean hasCut() {
            return false;
        }
    };

    void cut();

    boolean hasCut();
}
