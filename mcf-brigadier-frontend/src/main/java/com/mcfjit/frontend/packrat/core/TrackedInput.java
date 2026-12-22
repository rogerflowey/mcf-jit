package com.mcfjit.frontend.packrat.core;

/**
 * Character input stream instrumented for exact high-water mark ({@code examinedLength}) tracking
 * required by incremental Packrat memoization (Dubroy &amp; Warth, SLE 2017).
 * <p>
 * Every read or probe at character index {@code idx} — including EOF checks returning {@code false}
 * at {@code idx == rawLength()} — MUST notify the attached {@link ExaminationTracker} with
 * exclusive end {@code idx + 1}.
 */
public interface TrackedInput {

    /** Attaches (or detaches via {@code null}) the active examination tracker. */
    void attachTracker(ExaminationTracker tracker);

    /** Returns the current cursor position (does not examine characters). */
    int cursor();

    /** Sets the current cursor position (does not examine characters). */
    void setCursor(int cursor);

    /** Returns the total input length while recording an EOF-level examination dependency. */
    int length();

    /**
     * Engine-internal unchecked length (does NOT record examination).
     * Grammar rules MUST NOT call this method directly.
     */
    int rawLength();

    /**
     * Engine/session diagnostic snapshot of the underlying text (does NOT record examination).
     * Grammar rules MUST NOT call this method directly; use {@link TrackingStringReader#getString()}
     * or tracked read methods instead.
     */
    String rawText();

    boolean canRead();

    boolean canRead(int length);

    char peek();

    char peek(int offset);

    char read();

    void skip();

    void skip(int count);

    char charAt(int index);

    String substring(int startInclusive, int endExclusive);

    /** Checks whether the character at {@link #cursor()} equals {@code expected} without advancing. */
    boolean matchesChar(char expected);

    /** Checks and consumes {@code expected} at {@link #cursor()}. */
    boolean consumeChar(char expected);

    /** Checks whether {@code literal} matches starting at {@link #cursor()} without advancing. */
    boolean matchesLiteral(String literal);

    /** Checks and consumes {@code literal} starting at {@link #cursor()}. */
    boolean consumeLiteral(String literal);
}
