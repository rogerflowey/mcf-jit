package com.mcfjit.frontend.packrat.core;

import java.util.List;
import java.util.Objects;

/**
 * Represents a half-open text edit replacing {@code [oldStart, oldEnd)} in the previous input with
 * {@code (oldEnd - oldStart) + delta} characters in the new input.
 * <p>
 * Invariants: {@code 0 <= oldStart <= oldEnd} and {@code (oldEnd - oldStart) + delta >= 0}.
 */
public record TextEdit(int oldStart, int oldEnd, int delta) {

    public TextEdit {
        if (oldStart < 0) {
            throw new IllegalArgumentException("oldStart must be >= 0, got " + oldStart);
        }
        if (oldEnd < oldStart) {
            throw new IllegalArgumentException("oldEnd (" + oldEnd + ") must be >= oldStart (" + oldStart + ")");
        }
        long newLen = (long) (oldEnd - oldStart) + delta;
        if (newLen < 0) {
            throw new IllegalArgumentException(
                    "Edit results in negative replacement length: [" + oldStart + ", " + oldEnd + "), delta=" + delta);
        }
    }

    public static TextEdit replace(int oldStart, int oldEnd, String replacement) {
        Objects.requireNonNull(replacement, "replacement");
        return replace(oldStart, oldEnd, replacement.length());
    }

    public static TextEdit replace(int oldStart, int oldEnd, int newLength) {
        if (newLength < 0) {
            throw new IllegalArgumentException("newLength must be >= 0, got " + newLength);
        }
        return new TextEdit(oldStart, oldEnd, newLength - (oldEnd - oldStart));
    }

    public static TextEdit insert(int pos, int insertedLength) {
        if (insertedLength < 0) {
            throw new IllegalArgumentException("insertedLength must be >= 0, got " + insertedLength);
        }
        return new TextEdit(pos, pos, insertedLength);
    }

    public static TextEdit insert(int pos, String insertedText) {
        Objects.requireNonNull(insertedText, "insertedText");
        return insert(pos, insertedText.length());
    }

    public static TextEdit delete(int oldStart, int oldEnd) {
        return new TextEdit(oldStart, oldEnd, -(oldEnd - oldStart));
    }

    public int oldLength() {
        return oldEnd - oldStart;
    }

    public int newLength() {
        return (oldEnd - oldStart) + delta;
    }

    /** True iff this edit neither deletes nor inserts any characters. */
    public boolean isNoOp() {
        return oldStart == oldEnd && delta == 0;
    }

    /** Validates that {@code edits} is sorted and non-overlapping ({@code e[i].oldEnd <= e[i+1].oldStart}). */
    public static void validate(List<TextEdit> edits) {
        validate(edits, -1);
    }

    /**
     * Validates that {@code edits} is sorted, non-overlapping, and (when {@code oldInputLength >= 0})
     * within {@code [0, oldInputLength]}.
     */
    public static void validate(List<TextEdit> edits, int oldInputLength) {
        Objects.requireNonNull(edits, "edits");
        int prevEnd = 0;
        for (int i = 0; i < edits.size(); i++) {
            TextEdit edit = Objects.requireNonNull(edits.get(i), "edits[" + i + "]");
            if (i > 0 && edit.oldStart < prevEnd) {
                throw new IllegalArgumentException(
                        "Edits must be sorted and non-overlapping: edits[" + (i - 1) + "].oldEnd="
                                + prevEnd + " > edits[" + i + "].oldStart=" + edit.oldStart);
            }
            if (oldInputLength >= 0 && edit.oldEnd > oldInputLength) {
                throw new IllegalArgumentException(
                        "Edit [" + edit.oldStart + ", " + edit.oldEnd + ") exceeds oldInputLength " + oldInputLength);
            }
            prevEnd = edit.oldEnd;
        }
    }

    /**
     * Returns {@code true} iff a pure memo entry at {@code [startPos, startPos + examinedLength)}
     * survives every edit in {@code edits} under the Dubroy &amp; Warth (SLE 2017) soundness theorem:
     * <ul>
     *   <li>For {@code examinedLength > 0} with {@code x = startPos + examinedLength}: survives iff
     *       for every non-no-op edit {@code e}, {@code x <= e.oldStart || startPos >= e.oldEnd}.</li>
     *   <li>For {@code examinedLength == 0}: invalidated whenever {@code startPos} touches any edit
     *       range ({@code e.oldStart <= startPos <= e.oldEnd}), preventing ambiguity and post-deletion
     *       position collisions.</li>
     * </ul>
     */
    public static boolean survives(int startPos, int examinedLength, List<TextEdit> edits) {
        Objects.requireNonNull(edits, "edits");
        if (startPos < 0) {
            throw new IllegalArgumentException("startPos must be >= 0, got " + startPos);
        }
        if (examinedLength < 0) {
            throw new IllegalArgumentException("examinedLength must be >= 0, got " + examinedLength);
        }
        if (examinedLength == 0) {
            for (int i = 0; i < edits.size(); i++) {
                TextEdit e = edits.get(i);
                if (e.isNoOp()) {
                    continue;
                }
                if (startPos >= e.oldStart && startPos <= e.oldEnd) {
                    return false;
                }
            }
            return true;
        }
        long x = (long) startPos + examinedLength;
        for (int i = 0; i < edits.size(); i++) {
            TextEdit e = edits.get(i);
            if (e.isNoOp()) {
                continue;
            }
            if (!(x <= e.oldStart || startPos >= e.oldEnd)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Computes the shifted cursor position in the new input:
     * {@code startPos + sum(e.delta for all e in edits where e.oldEnd <= startPos)}.
     */
    public static int shiftPosition(int startPos, List<TextEdit> edits) {
        Objects.requireNonNull(edits, "edits");
        int shift = 0;
        for (int i = 0; i < edits.size(); i++) {
            TextEdit e = edits.get(i);
            if (e.oldEnd <= startPos) {
                shift += e.delta;
            }
        }
        return startPos + shift;
    }
}
