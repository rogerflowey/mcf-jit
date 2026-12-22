package com.mcfjit.frontend.packrat.core;

import com.mojang.brigadier.StringReader;

import java.util.Objects;

/**
 * {@link StringReader} subclass that implements {@link TrackedInput}, enabling both custom Packrat
 * rules and standard Mojang Brigadier {@code ArgumentType}s to run inside an incremental Packrat
 * parse with exact {@code examinedLength} tracking.
 * <p>
 * Soundness invariants:
 * <ul>
 *   <li>Every read, peek, skip, or bounds probe at index {@code idx} records
 *       {@code [idx, idx + 1)} (half-open); probing EOF records {@code rawLength() + 1}.</li>
 *   <li>{@link #getRemaining()} and {@link #getRemainingLength()} record examination up to
 *       {@code rawLength() + 1}.</li>
 *   <li>{@link #getString()} and {@link #getRead()} conservatively taint the active rule via
 *       {@link ExaminationTracker#noteFullInputExamined()}, preventing unsafe cross-edit reuse.</li>
 * </ul>
 */
public class TrackingStringReader extends StringReader implements TrackedInput {

    private final String text;
    private final int textLength;
    private ExaminationTracker tracker = ExaminationTracker.NO_OP;

    public TrackingStringReader(String text) {
        super(Objects.requireNonNull(text, "text"));
        this.text = text;
        this.textLength = text.length();
    }

    public TrackingStringReader(TrackingStringReader other) {
        super(other);
        this.text = other.text;
        this.textLength = other.textLength;
        this.tracker = other.tracker;
    }

    @Override
    public void attachTracker(ExaminationTracker tracker) {
        this.tracker = tracker != null ? tracker : ExaminationTracker.NO_OP;
    }

    @Override
    public int cursor() {
        return super.getCursor();
    }

    @Override
    public void setCursor(int cursor) {
        super.setCursor(cursor);
    }

    @Override
    public int length() {
        tracker.noteExamined(textLength + 1);
        return textLength;
    }

    @Override
    public int rawLength() {
        return textLength;
    }

    @Override
    public String rawText() {
        return text;
    }

    @Override
    public String getString() {
        tracker.noteFullInputExamined();
        return super.getString();
    }

    @Override
    public String getRead() {
        tracker.noteFullInputExamined();
        return super.getRead();
    }

    @Override
    public int getTotalLength() {
        tracker.noteExamined(textLength + 1);
        return textLength;
    }

    @Override
    public int getRemainingLength() {
        tracker.noteExaminedRange(super.getCursor(), textLength + 1);
        return super.getRemainingLength();
    }

    @Override
    public String getRemaining() {
        tracker.noteExaminedRange(super.getCursor(), textLength + 1);
        return super.getRemaining();
    }

    @Override
    public boolean canRead(int length) {
        int c = super.getCursor();
        if (length < 0) {
            tracker.noteExaminedRange(c + length, c);
            return super.canRead(length);
        }
        if (length == 0) {
            if (c <= textLength) {
                tracker.noteExaminedRange(c, c);
                return true;
            }
            tracker.noteExaminedRange(c, textLength + 1);
            return false;
        }
        long end = (long) c + length;
        if (end <= textLength) {
            tracker.noteExaminedRange(c, (int) end);
            return true;
        }
        tracker.noteExaminedRange(c, textLength + 1);
        return false;
    }

    @Override
    public boolean canRead() {
        return canRead(1);
    }

    @Override
    public char peek() {
        int c = super.getCursor();
        tracker.noteExaminedRange(c, c + 1);
        return super.peek();
    }

    @Override
    public char peek(int offset) {
        int idx = super.getCursor() + offset;
        tracker.noteExaminedRange(idx, idx + 1);
        return super.peek(offset);
    }

    @Override
    public char read() {
        int c = super.getCursor();
        tracker.noteExaminedRange(c, c + 1);
        return super.read();
    }

    @Override
    public void skip() {
        int c = super.getCursor();
        tracker.noteExaminedRange(c, c + 1);
        super.skip();
    }

    @Override
    public void skip(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("skip count must be >= 0, got " + count);
        }
        if (count > 0) {
            int c = super.getCursor();
            int end = (int) Math.min((long) textLength + 1, (long) c + count);
            tracker.noteExaminedRange(c, end);
            super.setCursor(c + count);
        }
    }

    @Override
    public char charAt(int index) {
        tracker.noteExaminedRange(index, index + 1);
        return text.charAt(index);
    }

    @Override
    public String substring(int startInclusive, int endExclusive) {
        tracker.noteExaminedRange(startInclusive, endExclusive);
        return text.substring(startInclusive, endExclusive);
    }

    @Override
    public boolean matchesChar(char expected) {
        int c = super.getCursor();
        if (c >= textLength) {
            tracker.noteExaminedRange(c, textLength + 1);
            return false;
        }
        tracker.noteExaminedRange(c, c + 1);
        return text.charAt(c) == expected;
    }

    @Override
    public boolean consumeChar(char expected) {
        if (matchesChar(expected)) {
            super.setCursor(super.getCursor() + 1);
            return true;
        }
        return false;
    }

    @Override
    public boolean matchesLiteral(String literal) {
        int litLen = literal.length();
        int c = super.getCursor();
        for (int i = 0; i < litLen; i++) {
            int idx = c + i;
            if (idx >= textLength) {
                tracker.noteExaminedRange(c, textLength + 1);
                return false;
            }
            if (text.charAt(idx) != literal.charAt(i)) {
                tracker.noteExaminedRange(c, idx + 1);
                return false;
            }
        }
        if (litLen > 0) {
            tracker.noteExaminedRange(c, c + litLen);
        }
        return true;
    }

    @Override
    public boolean consumeLiteral(String literal) {
        if (matchesLiteral(literal)) {
            super.setCursor(super.getCursor() + literal.length());
            return true;
        }
        return false;
    }
}
