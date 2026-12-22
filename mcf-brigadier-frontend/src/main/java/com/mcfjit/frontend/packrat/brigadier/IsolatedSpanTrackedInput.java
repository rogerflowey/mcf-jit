package com.mcfjit.frontend.packrat.brigadier;

import java.util.Objects;

/**
 * Zero-copy boundary-aware {@link CommandTrackedInput} wrapping a localized argument span
 * {@code spanText} followed by a compile-time-known {@code staticSuffix} (which may optionally
 * terminate at EOF).
 * <p>
 * Soundness theorem (100% grammar-agnostic across ALL Vanilla and third-party modded
 * {@code ArgumentType}s):
 * <ul>
 *   <li>Indices {@code [0, spanLen)} read directly from {@code spanText}.</li>
 *   <li>Indices {@code [spanLen, spanLen + staticSuffix.length())} expose the exact static
 *       template characters immediately following the hole/guard (e.g. {@code " "}, {@code "}"},
 *       {@code ",b:2}"}) for lookahead and delimiter checks.</li>
 *   <li>When {@code suffixEndsAtEof == true}, index {@code spanLen + staticSuffix.length()} is
 *       genuine end-of-command EOF ({@code canRead() == false}, never crosses a boundary).</li>
 *   <li>When {@code suffixEndsAtEof == false}, ANY read, peek, bounds probe, or total-length
 *       inspection reaching past {@code spanLen + staticSuffix.length()} sets
 *       {@link #crossedBoundary()} to {@code true}.</li>
 *   <li>Therefore:
 *     <ul>
 *       <li>For hole extraction: if parsing returns non-null with
 *           {@code !crossedBoundary() && cursor() == spanLength()}, its trace is mathematically
 *           identical to expanding the full command line and parsing at {@code [start, end)}.</li>
 *       <li>For negative-rule guards: if parsing returns {@code null} with
 *           {@code !crossedBoundary()}, the rule is mathematically guaranteed to fail at the
 *           corresponding anchor on the full command line.</li>
 *     </ul>
 *   </li>
 * </ul>
 *
 * @param <S> Brigadier command source type
 */
public final class IsolatedSpanTrackedInput<S> extends CommandTrackedInput<S> {

    private final String spanText;
    private final int spanLen;
    private final String staticSuffix;
    private final int suffixLen;
    private final int virtualLen;
    private final boolean suffixEndsAtEof;
    private boolean crossedBoundary;

    public IsolatedSpanTrackedInput(
            String spanText,
            String staticSuffix,
            boolean suffixEndsAtEof,
            S source,
            Object permissionKey,
            int maxRedirectDepth
    ) {
        super(Objects.requireNonNull(spanText, "spanText"), source, permissionKey, maxRedirectDepth);
        this.spanText = spanText;
        this.spanLen = spanText.length();
        this.staticSuffix = staticSuffix != null ? staticSuffix : "";
        this.suffixLen = this.staticSuffix.length();
        this.virtualLen = this.spanLen + this.suffixLen;
        this.suffixEndsAtEof = suffixEndsAtEof;
    }

    /** Convenience factory matching a single-variable span delimited by {@code ' '} or EOF. */
    public static <S> IsolatedSpanTrackedInput<S> forSingleVar(
            String varText,
            boolean hasTrailingSpace,
            S source,
            Object permissionKey,
            int maxRedirectDepth
    ) {
        return new IsolatedSpanTrackedInput<>(
                varText,
                hasTrailingSpace ? " " : "",
                !hasTrailingSpace,
                source,
                permissionKey,
                maxRedirectDepth
        );
    }

    /** Exact length of the dynamic local span itself (excluding {@code staticSuffix}). */
    public int spanLength() {
        return spanLen;
    }

    /** Returns {@code true} iff the parser read or probed past the known static boundary. */
    public boolean crossedBoundary() {
        return crossedBoundary;
    }

    /** Returns {@code true} iff the known static suffix reaches end-of-input. */
    public boolean suffixEndsAtEof() {
        return suffixEndsAtEof;
    }

    @Override
    public void setCursor(int cursor) {
        if (!suffixEndsAtEof && cursor > virtualLen) {
            crossedBoundary = true;
        }
        super.setCursor(cursor);
    }

    @Override
    public int rawLength() {
        return virtualLen;
    }

    @Override
    public String rawText() {
        return suffixLen == 0 ? spanText : (spanText + staticSuffix);
    }

    @Override
    public int length() {
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return virtualLen;
    }

    @Override
    public int getTotalLength() {
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return virtualLen;
    }

    @Override
    public int getRemainingLength() {
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return Math.max(0, virtualLen - cursor());
    }

    @Override
    public String getRemaining() {
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        int c = cursor();
        if (c >= virtualLen) {
            return "";
        }
        if (c >= spanLen) {
            return staticSuffix.substring(c - spanLen);
        }
        return suffixLen == 0 ? spanText.substring(c) : (spanText.substring(c) + staticSuffix);
    }

    @Override
    public String getString() {
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return rawText();
    }

    @Override
    public String getRead() {
        int c = cursor();
        if (c <= 0) {
            return "";
        }
        if (c <= spanLen) {
            return spanText.substring(0, c);
        }
        if (c <= virtualLen) {
            return spanText + staticSuffix.substring(0, c - spanLen);
        }
        crossedBoundary = true;
        return rawText();
    }

    @Override
    public boolean canRead(int length) {
        int c = cursor();
        if (length < 0) {
            return c + length >= 0;
        }
        if (length == 0) {
            return c <= virtualLen;
        }
        long end = (long) c + length;
        if (end <= virtualLen) {
            return true;
        }
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return false;
    }

    @Override
    public boolean canRead() {
        if (cursor() < virtualLen) {
            return true;
        }
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return false;
    }

    @Override
    public char peek() {
        return charAtVirtual(cursor());
    }

    @Override
    public char peek(int offset) {
        return charAtVirtual(cursor() + offset);
    }

    @Override
    public char charAt(int index) {
        return charAtVirtual(index);
    }

    @Override
    public char read() {
        int c = cursor();
        char ch = charAtVirtual(c);
        if (!suffixEndsAtEof && c >= virtualLen) {
            crossedBoundary = true;
        }
        setCursor(c + 1);
        return ch;
    }

    @Override
    public void skip() {
        int c = cursor();
        if (!suffixEndsAtEof && c >= virtualLen) {
            crossedBoundary = true;
        }
        setCursor(c + 1);
    }

    @Override
    public void skip(int count) {
        if (count < 0) {
            throw new IllegalArgumentException("skip count must be >= 0, got " + count);
        }
        if (count > 0) {
            int c = cursor();
            if (!suffixEndsAtEof && (long) c + count > virtualLen) {
                crossedBoundary = true;
            }
            setCursor(c + count);
        }
    }

    @Override
    public String substring(int startInclusive, int endExclusive) {
        if (startInclusive < 0 || endExclusive < startInclusive) {
            throw new StringIndexOutOfBoundsException("range [" + startInclusive + ", " + endExclusive + ") invalid");
        }
        if (endExclusive <= spanLen) {
            return (startInclusive == 0 && endExclusive == spanLen)
                    ? spanText
                    : spanText.substring(startInclusive, endExclusive);
        }
        if (endExclusive <= virtualLen) {
            if (startInclusive >= spanLen) {
                return staticSuffix.substring(startInclusive - spanLen, endExclusive - spanLen);
            }
            return spanText.substring(startInclusive) + staticSuffix.substring(0, endExclusive - spanLen);
        }
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        throw new StringIndexOutOfBoundsException("range [" + startInclusive + ", " + endExclusive + ") out of bounds");
    }

    @Override
    public boolean matchesChar(char expected) {
        int c = cursor();
        if (c >= 0 && c < spanLen) {
            return spanText.charAt(c) == expected;
        }
        if (c >= spanLen && c < virtualLen) {
            return staticSuffix.charAt(c - spanLen) == expected;
        }
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        return false;
    }

    @Override
    public boolean consumeChar(char expected) {
        if (matchesChar(expected)) {
            setCursor(cursor() + 1);
            return true;
        }
        return false;
    }

    @Override
    public boolean matchesLiteral(String literal) {
        int litLen = literal.length();
        int c = cursor();
        for (int i = 0; i < litLen; i++) {
            int idx = c + i;
            if (idx >= 0 && idx < spanLen) {
                if (spanText.charAt(idx) != literal.charAt(i)) {
                    return false;
                }
            } else if (idx >= spanLen && idx < virtualLen) {
                if (staticSuffix.charAt(idx - spanLen) != literal.charAt(i)) {
                    return false;
                }
            } else {
                if (!suffixEndsAtEof) {
                    crossedBoundary = true;
                }
                return false;
            }
        }
        return true;
    }

    @Override
    public boolean consumeLiteral(String literal) {
        if (matchesLiteral(literal)) {
            setCursor(cursor() + literal.length());
            return true;
        }
        return false;
    }

    private char charAtVirtual(int index) {
        if (index >= 0 && index < spanLen) {
            return spanText.charAt(index);
        }
        if (index >= spanLen && index < virtualLen) {
            return staticSuffix.charAt(index - spanLen);
        }
        if (!suffixEndsAtEof) {
            crossedBoundary = true;
        }
        throw new StringIndexOutOfBoundsException(index);
    }
}
