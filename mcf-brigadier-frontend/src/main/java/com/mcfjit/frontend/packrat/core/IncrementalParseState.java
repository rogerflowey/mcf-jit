package com.mcfjit.frontend.packrat.core;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Reusable zero-allocation incremental Packrat {@link ParseState} implementing exact nested
 * {@code examinedLength} high-water mark tracking, impurity taint propagation, optional derivation
 * tracing, and unmemoized direct leaf execution for compiled spines (Dubroy &amp; Warth, SLE 2017).
 *
 * @param <S> tracked input stream type
 */
public final class IncrementalParseState<S extends TrackedInput> implements ParseState<S>, ExaminationTracker {

    private static final int INITIAL_FRAME_CAPACITY = 64;
    private static final int INITIAL_CONTROL_CAPACITY = 16;

    private S input;
    private final Scope scope = new Scope();
    private MemoTable memoTable;
    private int currentGeneration;
    private TraceRecorder reusableTraceRecorder;
    private TraceRecorder traceRecorder;

    private int[] frameStartStack = new int[INITIAL_FRAME_CAPACITY];
    private int[] frameMaxExaminedStack = new int[INITIAL_FRAME_CAPACITY];
    private boolean[] frameTaintedStack = new boolean[INITIAL_FRAME_CAPACITY];
    private boolean[] frameHasChildStack = new boolean[INITIAL_FRAME_CAPACITY];
    private int frameDepth = 0;
    private boolean expandCompositeMemoHitsForTrace = false;

    private MutableControl[] controlStack = new MutableControl[INITIAL_CONTROL_CAPACITY];
    private int controlDepth = 0;

    private StringBuilder scratchBuilder;

    private int ruleExecutions = 0;
    private int sameParseMemoHits = 0;
    private int crossEditReuseHits = 0;
    private int shiftedEntries;
    private int invalidatedEntries;

    private IncrementalParseState() {
    }

    public IncrementalParseState(S input) {
        this(input, false);
    }

    public IncrementalParseState(S input, boolean enableTracing) {
        this(input, new MemoTable(Objects.requireNonNull(input, "input").rawLength(), 0), 0, 0, enableTracing);
    }

    public IncrementalParseState(
            S input,
            MemoTable memoTable,
            int shiftedEntries,
            int invalidatedEntries,
            boolean enableTracing
    ) {
        reset(input, memoTable, shiftedEntries, invalidatedEntries, enableTracing);
    }

    /**
     * Creates an unbound reusable {@link IncrementalParseState} whose internal stacks, {@link Scope},
     * and optional {@link TraceRecorder} can be recycled across parses via {@link #reset} or
     * {@link #resetUnmemoized} with zero per-parse allocations.
     */
    public static <S extends TrackedInput> IncrementalParseState<S> createReusable() {
        return new IncrementalParseState<>();
    }

    public static <S extends TrackedInput> IncrementalParseState<S> forIncremental(
            S newInput,
            MemoTable previousMemoTable,
            List<TextEdit> edits,
            boolean enableTracing
    ) {
        Objects.requireNonNull(newInput, "newInput");
        Objects.requireNonNull(previousMemoTable, "previousMemoTable");
        MemoTable.ShiftResult shifted = previousMemoTable.shiftForEdits(edits, newInput.rawLength());
        return new IncrementalParseState<>(
                newInput,
                shifted.table(),
                shifted.shiftedEntries(),
                shifted.invalidatedEntries(),
                enableTracing
        );
    }

    /**
     * Rebinds and resets this parse state for a memoized parse pass with zero allocations on
     * steady-state untraced parses.
     */
    public void reset(
            S input,
            MemoTable memoTable,
            int shiftedEntries,
            int invalidatedEntries,
            boolean enableTracing
    ) {
        reset(input, memoTable, shiftedEntries, invalidatedEntries, enableTracing, false);
    }

    /**
     * Rebinds and resets this parse state, optionally expanding succeeded composite cross-edit memo
     * hits (while still reusing every leaf &amp; failed memo hit!) so single-parse Tier-4 warmup
     * observes a complete derivation tree without re-parsing leaf arguments.
     */
    public void reset(
            S input,
            MemoTable memoTable,
            int shiftedEntries,
            int invalidatedEntries,
            boolean enableTracing,
            boolean expandCompositeMemoHitsForTrace
    ) {
        Objects.requireNonNull(input, "input");
        Objects.requireNonNull(memoTable, "memoTable");
        if (memoTable.inputLength() != input.rawLength()) {
            throw new IllegalArgumentException(
                    "MemoTable inputLength (" + memoTable.inputLength()
                            + ") does not match input length (" + input.rawLength() + ")");
        }
        this.input = input;
        this.memoTable = memoTable;
        this.currentGeneration = memoTable.generation();
        this.shiftedEntries = shiftedEntries;
        this.invalidatedEntries = invalidatedEntries;
        this.scope.reset();
        this.frameDepth = 0;
        this.controlDepth = 0;
        this.ruleExecutions = 0;
        this.sameParseMemoHits = 0;
        this.crossEditReuseHits = 0;
        this.expandCompositeMemoHitsForTrace = enableTracing && expandCompositeMemoHitsForTrace;
        if (enableTracing) {
            if (this.reusableTraceRecorder == null) {
                this.reusableTraceRecorder = new TraceRecorder();
            } else {
                this.reusableTraceRecorder.reset();
            }
            this.traceRecorder = this.reusableTraceRecorder;
        } else {
            this.traceRecorder = null;
        }
        input.attachTracker(this);
    }

    /**
     * Rebinds and resets this parse state in unmemoized direct mode ({@code memoTable == null}),
     * preserving exact {@code examinedLength} and taint tracking while bypassing all memo lookups
     * and inserts. Intended for compiled spine fast paths.
     */
    public void resetUnmemoized(S input) {
        Objects.requireNonNull(input, "input");
        this.input = input;
        this.memoTable = null;
        this.currentGeneration = 0;
        this.shiftedEntries = 0;
        this.invalidatedEntries = 0;
        this.scope.reset();
        this.frameDepth = 0;
        this.controlDepth = 0;
        this.ruleExecutions = 0;
        this.sameParseMemoHits = 0;
        this.crossEditReuseHits = 0;
        this.traceRecorder = null;
        this.expandCompositeMemoHitsForTrace = false;
        input.attachTracker(this);
    }

    /**
     * Releases strong references to the bound input, memo table, scope bindings, and trace
     * recorder so a {@link ThreadLocal}-cached {@link IncrementalParseState} never retains a
     * {@code CommandSourceStack} / {@code MinecraftServer} between calls.
     */
    public void detach() {
        this.input = null;
        this.memoTable = null;
        this.traceRecorder = null;
        this.scope.reset();
        this.frameDepth = 0;
        this.controlDepth = 0;
        this.expandCompositeMemoHitsForTrace = false;
    }

    @Override
    public Scope scope() {
        return scope;
    }

    @Override
    public S input() {
        return input;
    }

    /** Returns a cleared reusable {@link StringBuilder} owned by this state (avoids per-call allocations on local spans). */
    public StringBuilder scratchStringBuilder(int minCapacity) {
        StringBuilder sb = this.scratchBuilder;
        if (sb == null) {
            sb = new StringBuilder(Math.max(32, minCapacity));
            this.scratchBuilder = sb;
        } else {
            sb.setLength(0);
            if (minCapacity > 32) {
                sb.ensureCapacity(minCapacity);
            }
        }
        return sb;
    }

    @Override
    public int mark() {
        return input.cursor();
    }

    @Override
    public void restore(int mark) {
        input.setCursor(mark);
    }

    @Override
    public Control acquireControl() {
        if (controlDepth == controlStack.length) {
            controlStack = Arrays.copyOf(controlStack, controlStack.length * 2);
        }
        MutableControl control = controlStack[controlDepth];
        if (control == null) {
            control = new MutableControl();
            controlStack[controlDepth] = control;
        }
        control.reset();
        controlDepth++;
        return control;
    }

    @Override
    public void releaseControl() {
        if (controlDepth <= 0) {
            throw new IllegalStateException("Control stack underflow");
        }
        controlDepth--;
    }

    @Override
    public void noteExamined(int exclusiveEndPos) {
        if (frameDepth > 0) {
            int idx = frameDepth - 1;
            if (exclusiveEndPos > frameMaxExaminedStack[idx]) {
                frameMaxExaminedStack[idx] = exclusiveEndPos;
            }
        }
    }

    @Override
    public void noteExaminedRange(int startInclusive, int endExclusive) {
        if (frameDepth > 0) {
            int idx = frameDepth - 1;
            if (startInclusive < frameStartStack[idx]) {
                frameTaintedStack[idx] = true;
            }
            if (endExclusive > frameMaxExaminedStack[idx]) {
                frameMaxExaminedStack[idx] = endExclusive;
            }
        }
    }

    @Override
    public void noteFullInputExamined() {
        if (frameDepth > 0) {
            int idx = frameDepth - 1;
            frameTaintedStack[idx] = true;
            int fullEnd = input.rawLength() + 1;
            if (fullEnd > frameMaxExaminedStack[idx]) {
                frameMaxExaminedStack[idx] = fullEnd;
            }
        }
    }

    @Override
    public void taintCurrentRule() {
        noteFullInputExamined();
    }

    @Override
    public <T> T parseTopRule(NamedRule<S, T> rule) {
        Objects.requireNonNull(rule, "rule");
        scope.reset();
        T result = parse(rule);
        if (!scope.hasOnlySingleFrame()) {
            throw new IllegalStateException("Scope frame leak: expected single root frame after parseTopRule");
        }
        if (controlDepth != 0) {
            throw new IllegalStateException("Control stack leak: depth=" + controlDepth);
        }
        if (frameDepth != 0) {
            throw new IllegalStateException("Examination frame stack leak: depth=" + frameDepth);
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    @Override
    public <T> T parse(NamedRule<S, T> rule) {
        int startPos = mark();
        int ruleId = rule.ruleId();
        MemoTable table = this.memoTable;

        if (table != null) {
            int slot = table.findSlot(startPos, ruleId);
            if (slot >= 0) {
                Object cachedVal = table.slotValue(slot);
                boolean reusedFromPrevious = table.slotGeneration(slot) < currentGeneration;
                if (!(expandCompositeMemoHitsForTrace && reusedFromPrevious
                        && cachedVal != null && table.slotHasChildren(slot))) {
                    int examinedLen = table.slotExamined(slot);
                    int examinedEnd = startPos + examinedLen;
                    boolean pure = table.slotPure(slot);
                    if (frameDepth > 0) {
                        int parentIdx = frameDepth - 1;
                        frameHasChildStack[parentIdx] = true;
                        if (examinedEnd > frameMaxExaminedStack[parentIdx]) {
                            frameMaxExaminedStack[parentIdx] = examinedEnd;
                        }
                        if (!pure) {
                            frameTaintedStack[parentIdx] = true;
                        }
                    }

                    if (reusedFromPrevious) {
                        crossEditReuseHits++;
                    } else {
                        sameParseMemoHits++;
                    }

                    int consumedLen = table.slotConsumed(slot);
                    if (cachedVal != null) {
                        restore(startPos + consumedLen);
                    } else {
                        restore(startPos);
                    }

                    if (traceRecorder != null) {
                        traceRecorder.recordMemoHit(
                                ruleId,
                                startPos,
                                cachedVal,
                                consumedLen,
                                examinedLen,
                                reusedFromPrevious
                        );
                    }
                    return (T) cachedVal;
                }
            }
        }

        ensureFrameCapacity(frameDepth + 1);
        int myIdx = frameDepth++;
        if (myIdx > 0) {
            frameHasChildStack[myIdx - 1] = true;
        }
        frameStartStack[myIdx] = startPos;
        frameMaxExaminedStack[myIdx] = startPos;
        frameTaintedStack[myIdx] = false;
        frameHasChildStack[myIdx] = false;

        if (traceRecorder != null) {
            traceRecorder.enterRule();
        }

        T result = null;
        boolean completedNormally = false;
        try {
            result = rule.value().parse(this);
            completedNormally = true;
        } finally {
            frameDepth--;
            int childMax = frameMaxExaminedStack[myIdx];
            boolean childTainted = frameTaintedStack[myIdx];

            if (completedNormally) {
                boolean pure = !childTainted;
                int consumedLength;
                if (result != null) {
                    consumedLength = mark() - startPos;
                    if (consumedLength < 0) {
                        pure = false;
                        childTainted = true;
                    }
                } else {
                    consumedLength = 0;
                    restore(startPos);
                }

                int examinedLength;
                if (childTainted) {
                    examinedLength = Math.max(0, input.rawLength() - startPos + 1);
                } else {
                    examinedLength = Math.max(0, childMax - startPos);
                    if (result != null && consumedLength > examinedLength) {
                        examinedLength = consumedLength;
                    }
                }

                if (frameDepth > 0) {
                    int parentIdx = frameDepth - 1;
                    int parentExaminedEnd = startPos + examinedLength;
                    if (parentExaminedEnd > frameMaxExaminedStack[parentIdx]) {
                        frameMaxExaminedStack[parentIdx] = parentExaminedEnd;
                    }
                    if (childTainted) {
                        frameTaintedStack[parentIdx] = true;
                    }
                }

                if (table != null) {
                    table.putRaw(
                            ruleId,
                            startPos,
                            result,
                            consumedLength,
                            examinedLength,
                            pure,
                            frameHasChildStack[myIdx],
                            currentGeneration
                    );
                }
                ruleExecutions++;

                if (traceRecorder != null) {
                    traceRecorder.exitRule(ruleId, startPos, result, consumedLength, examinedLength);
                }
            } else {
                if (frameDepth > 0) {
                    int parentIdx = frameDepth - 1;
                    if (childMax > frameMaxExaminedStack[parentIdx]) {
                        frameMaxExaminedStack[parentIdx] = childMax;
                    }
                    if (childTainted) {
                        frameTaintedStack[parentIdx] = true;
                    }
                }
                if (traceRecorder != null) {
                    traceRecorder.abortRule();
                }
            }
        }

        return result;
    }

    /**
     * Unmemoized leaf-rule invocation helper for compiled spines.
     * <p>
     * Runs {@code rule.value().parse(this)} starting at {@code startPos} with full
     * {@code examinedLength} and taint tracking active (bypassing {@link MemoTable} reads/writes
     * even if {@code rule} invokes sub-rules via {@link #parse(NamedRule)}). Returns the parsed
     * value iff {@code result != null && cursor == expectedEnd && !tainted && examinedEnd <= maxAllowedExaminedExclusive};
     * otherwise restores cursor to {@code startPos} and returns {@code null} to trigger a sound deopt.
     */
    public <T> T invokeLeafRuleUnmemoized(
            NamedRule<S, T> rule,
            int startPos,
            int expectedEnd,
            int maxAllowedExaminedExclusive
    ) {
        Objects.requireNonNull(rule, "rule");
        if (input == null) {
            throw new IllegalStateException("IncrementalParseState is not bound to an input");
        }
        int rawLen = input.rawLength();
        if (startPos < 0 || startPos > rawLen || expectedEnd < startPos || expectedEnd > rawLen) {
            return null;
        }
        input.setCursor(startPos);
        ensureFrameCapacity(frameDepth + 1);
        int myIdx = frameDepth++;
        frameStartStack[myIdx] = startPos;
        frameMaxExaminedStack[myIdx] = startPos;
        frameTaintedStack[myIdx] = false;

        MemoTable savedMemo = this.memoTable;
        this.memoTable = null;
        T result = null;
        boolean completedNormally = false;
        try {
            result = rule.value().parse(this);
            completedNormally = true;
        } finally {
            this.memoTable = savedMemo;
            frameDepth--;
        }

        if (!completedNormally || result == null) {
            input.setCursor(startPos);
            return null;
        }
        int actualEnd = input.cursor();
        boolean tainted = frameTaintedStack[myIdx];
        if (tainted || actualEnd != expectedEnd) {
            input.setCursor(startPos);
            return null;
        }
        int examinedEnd = Math.max(frameMaxExaminedStack[myIdx], actualEnd);
        if (examinedEnd > maxAllowedExaminedExclusive) {
            input.setCursor(startPos);
            return null;
        }
        if (frameDepth > 0) {
            int parentIdx = frameDepth - 1;
            if (examinedEnd > frameMaxExaminedStack[parentIdx]) {
                frameMaxExaminedStack[parentIdx] = examinedEnd;
            }
        }
        return result;
    }

    /**
     * Negative-guard verification helper for compiled spines: executes {@code rule} at
     * {@code startPos} in unmemoized mode, restores the input cursor, and returns {@code true} iff
     * {@code rule} fails ({@code result == null}).
     */
    public boolean verifyRuleFailsAt(NamedRule<S, ?> rule, int startPos) {
        Objects.requireNonNull(rule, "rule");
        if (input == null) {
            throw new IllegalStateException("IncrementalParseState is not bound to an input");
        }
        if (startPos < 0 || startPos > input.rawLength()) {
            return false;
        }
        int savedCursor = input.cursor();
        input.setCursor(startPos);
        ensureFrameCapacity(frameDepth + 1);
        int myIdx = frameDepth++;
        frameStartStack[myIdx] = startPos;
        frameMaxExaminedStack[myIdx] = startPos;
        frameTaintedStack[myIdx] = false;

        MemoTable savedMemo = this.memoTable;
        this.memoTable = null;
        Object result;
        try {
            result = rule.value().parse(this);
        } finally {
            this.memoTable = savedMemo;
            frameDepth--;
            input.setCursor(savedCursor);
        }
        return result == null;
    }

    public MemoTable memoTable() {
        return memoTable;
    }

    public ParseStats stats() {
        return new ParseStats(
                ruleExecutions,
                sameParseMemoHits,
                crossEditReuseHits,
                shiftedEntries,
                invalidatedEntries
        );
    }

    /** Returns the recorded derivation root if tracing was enabled, or {@code null} otherwise. */
    public DerivationNode trace() {
        return traceRecorder != null ? traceRecorder.root() : null;
    }

    private void ensureFrameCapacity(int required) {
        if (required > frameStartStack.length) {
            int newCap = Math.max(required, frameStartStack.length * 2);
            frameStartStack = Arrays.copyOf(frameStartStack, newCap);
            frameMaxExaminedStack = Arrays.copyOf(frameMaxExaminedStack, newCap);
            frameTaintedStack = Arrays.copyOf(frameTaintedStack, newCap);
            frameHasChildStack = Arrays.copyOf(frameHasChildStack, newCap);
        }
    }

    private static final class MutableControl implements Control {
        private boolean hasCut;

        void reset() {
            this.hasCut = false;
        }

        @Override
        public void cut() {
            this.hasCut = true;
        }

        @Override
        public boolean hasCut() {
            return hasCut;
        }
    }
}
