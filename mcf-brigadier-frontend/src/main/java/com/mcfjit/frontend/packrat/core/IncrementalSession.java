package com.mcfjit.frontend.packrat.core;

import java.util.List;
import java.util.Objects;

/**
 * Stateful session wrapping a {@link Grammar} across a sequence of incremental edits.
 * Uses a zero-allocation ping-pong pair of reusable {@link MemoTable}s and a reusable
 * {@link IncrementalParseState} so subsequent {@link #parseIncremental(TrackedInput, List)} calls
 * shift surviving memo entries and reuse unchanged subtrees with zero table/entry churn.
 *
 * @param <S> tracked input stream type
 * @param <T> root AST / value type
 */
public final class IncrementalSession<S extends TrackedInput, T> {

    private final Grammar<S, T> grammar;
    private final boolean tracingEnabled;
    private final IncrementalParseState<S> reusableState = IncrementalParseState.createReusable();

    private MemoTable memoA;
    private MemoTable memoB;

    private String lastText;
    private MemoTable lastMemoTable;
    private T lastResult;
    private ParseResult<T> lastParseResult;

    public IncrementalSession(Grammar<S, T> grammar) {
        this(grammar, false);
    }

    public IncrementalSession(Grammar<S, T> grammar, boolean tracingEnabled) {
        this.grammar = Objects.requireNonNull(grammar, "grammar");
        this.tracingEnabled = tracingEnabled;
    }

    /** Executes an initial from-scratch parse and records the resulting memo table. */
    public ParseResult<T> parseInitial(S input) {
        Objects.requireNonNull(input, "input");
        int len = input.rawLength();
        MemoTable target = selectInitialTarget(len);
        reusableState.reset(input, target, 0, 0, tracingEnabled);
        return runAndRecord(input, reusableState);
    }

    /**
     * Executes an incremental parse against {@code newInput} by shifting surviving pure entries
     * from the previous parse's {@link MemoTable} into the alternate ping-pong table according to
     * {@code edits}.
     */
    public ParseResult<T> parseIncremental(S newInput, List<TextEdit> edits) {
        Objects.requireNonNull(newInput, "newInput");
        Objects.requireNonNull(edits, "edits");
        if (lastMemoTable == null) {
            throw new IllegalStateException("parseInitial must be called before parseIncremental");
        }
        int newLen = newInput.rawLength();
        MemoTable target = selectIncrementalTarget(newLen, lastMemoTable.generation() + 1);
        long packed = lastMemoTable.shiftInto(edits, newLen, target);
        int shifted = (int) (packed >>> 32);
        int invalidated = (int) packed;
        reusableState.reset(newInput, target, shifted, invalidated, tracingEnabled);
        return runAndRecord(newInput, reusableState);
    }

    private MemoTable selectInitialTarget(int inputLength) {
        if (lastMemoTable == memoA) {
            if (memoB == null) {
                memoB = new MemoTable(inputLength, 0);
            } else {
                memoB.reset(inputLength, 0);
            }
            return memoB;
        }
        if (memoA == null) {
            memoA = new MemoTable(inputLength, 0);
        } else {
            memoA.reset(inputLength, 0);
        }
        return memoA;
    }

    private MemoTable selectIncrementalTarget(int newInputLength, int nextGeneration) {
        if (lastMemoTable == memoA) {
            if (memoB == null) {
                memoB = new MemoTable(newInputLength, nextGeneration, Math.max(128, memoA.capacity()));
            }
            return memoB;
        }
        if (memoA == null) {
            memoA = new MemoTable(newInputLength, nextGeneration, Math.max(128, memoB.capacity()));
        }
        return memoA;
    }

    private ParseResult<T> runAndRecord(S input, IncrementalParseState<S> state) {
        int initialCursor = state.mark();
        T value = grammar.parse(state);
        int consumed = value != null ? (state.mark() - initialCursor) : 0;
        ParseResult<T> result = new ParseResult<>(
                value,
                consumed,
                state.stats(),
                state.memoTable(),
                state.trace()
        );
        this.lastText = input.rawText();
        this.lastMemoTable = state.memoTable();
        this.lastResult = value;
        this.lastParseResult = result;
        return result;
    }

    public Grammar<S, T> grammar() {
        return grammar;
    }

    public boolean isTracingEnabled() {
        return tracingEnabled;
    }

    public String lastText() {
        return lastText;
    }

    public MemoTable lastMemoTable() {
        return lastMemoTable;
    }

    public T lastResult() {
        return lastResult;
    }

    public ParseResult<T> lastParseResult() {
        return lastParseResult;
    }

    public ParseStats lastStats() {
        return lastParseResult != null ? lastParseResult.stats() : null;
    }

    public DerivationNode lastTrace() {
        return lastParseResult != null ? lastParseResult.trace() : null;
    }
}
