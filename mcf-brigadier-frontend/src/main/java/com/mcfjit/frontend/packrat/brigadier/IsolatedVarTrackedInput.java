package com.mcfjit.frontend.packrat.brigadier;

import java.util.Objects;

/**
 * Zero-copy boundary-aware {@link CommandTrackedInput} wrapping a single macro variable string
 * {@code varText} flanked by a static command delimiter ({@code ' '} or EOF).
 * <p>
 * Soundness theorem (100% grammar-agnostic, works for ALL Vanilla and modded {@code ArgumentType}s):
 * <ul>
 *   <li>Indices {@code [0, varLen)} read directly from {@code varText} with zero string concatenation.</li>
 *   <li>When {@code hasTrailingSpace == true}, index {@code varLen} exposes the single terminating
 *       delimiter {@code ' '} for lookahead ({@code canRead()}, {@code peek()}, {@code charAt(varLen)}).</li>
 *   <li>ANY attempt to consume past {@code varLen}, peek past {@code varLen} (index {@code >= varLen + 1}),
 *       or inspect total/remaining length when {@code hasTrailingSpace == true} sets
 *       {@link #crossedBoundary()} to {@code true}.</li>
 *   <li>Therefore, if a deterministic Packrat rule or opaque {@code ArgumentType.parse(reader, source)}
 *       returns a non-null result with {@code !crossedBoundary() && cursor() == varLength()}, its
 *       execution trace is mathematically identical to expanding the entire command line and parsing
 *       at {@code [varStart, varEnd)}. Otherwise the caller performs a zero-side-effect deopt.</li>
 * </ul>
 *
 * @param <S> Brigadier command source type
 */
public final class IsolatedVarTrackedInput<S> extends CommandTrackedInput<S> {

    private final String varText;
    private final int varLen;
    private final boolean hasTrailingSpace;
    private final int virtualLen;
    private boolean crossedBoundary;

    public IsolatedVarTrackedInput(
            String varText,
            boolean hasTrailingSpace,
            S source,
            Object permissionKey,
            int maxRedirectDepth
    ) {
        super(Objects.requireNonNull(varText, "varText"), source, permissionKey, maxRedirectDepth);
        this.varText = varText;
        this.varLen = varText.length();
        this.hasTrailingSpace = hasTrailingSpace;
        this.virtualLen = hasTrailingSpace ? (varLen + 1) : varLen;
    }

    /** Exact length of the variable string itself (excluding any virtual trailing {@code ' '}). */
    public int varLength() {
        return varLen;
    }

    /** Returns {@code true} iff the parser read/probed beyond {@code varText} + single delimiter. */
    public boolean crossedBoundary() {
        return crossedBoundary;
    }

    @Override
    public int rawLength() {
        return virtualLen;
    }

    @Override
    public String rawText() {
        return varText;
    }

    @Override
    public int length() {
        if (hasTrailingSpace) {
            crossedBoundary = true;
        }
        return virtualLen;
    }

    @Override
    public int getTotalLength() {
        if (hasTrailingSpace) {
            crossedBoundary = true;
        }
        return virtualLen;
    }

    @Override
    public int getRemainingLength() {
        if (hasTrailingSpace) {
            crossedBoundary = true;
        }
        return Math.max(0, virtualLen - cursor());
    }

    @Override
    public String getRemaining() {
        if (hasTrailingSpace) {
            crossedBoundary = true;
            int c = cursor();
            if (c >= virtualLen) {
                return "";
            }
            if (c >= varLen) {
                return " ";
            }
            return varText.substring(c) + " ";
        }
        int c = cursor();
        return c >= varLen ? "" : varText.substring(c);
    }

    @Override
    public String getString() {
        if (hasTrailingSpace) {
            crossedBoundary = true;
        }
        return varText;
    }

    @Override
    public String getRead() {
        int c = cursor();
        if (c > varLen) {
            crossedBoundary = true;
            return varText;
        }
        return varText.substring(0, Math.max(0, c));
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
        if (hasTrailingSpace && end > (long) varLen + 1L) {
            // Probing past the single terminating space depends on seg[v + 1][1..] -> fail closed!
            crossedBoundary = true;
            return false;
        }
        return end <= virtualLen;
    }

    @Override
    public boolean canRead() {
        return cursor() < virtualLen;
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
        // Reading the single virtual trailing space at c == varLen is valid delimiter lookahead
        // (e.g. Term.positiveLookahead(character(' '))); if not rewound, post-check cursor() == varLen
        // catches consumption. Only advancing PAST varLen (c > varLen) crosses into seg[v+1][1..].
        if (c > varLen) {
            crossedBoundary = true;
        }
        setCursor(c + 1);
        return ch;
    }

    @Override
    public void skip() {
        int c = cursor();
        if (c > varLen) {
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
            if ((long) c + count > (long) varLen + (hasTrailingSpace ? 1L : 0L)) {
                crossedBoundary = true;
            }
            setCursor(c + count);
        }
    }

    @Override
    public String substring(int startInclusive, int endExclusive) {
        if (startInclusive >= 0 && endExclusive <= varLen && startInclusive <= endExclusive) {
            return varText.substring(startInclusive, endExclusive);
        }
        crossedBoundary = true;
        if (hasTrailingSpace && startInclusive >= 0 && endExclusive == varLen + 1 && startInclusive <= endExclusive) {
            return startInclusive == varLen ? " " : (varText.substring(startInclusive, varLen) + " ");
        }
        throw new StringIndexOutOfBoundsException("range [" + startInclusive + ", " + endExclusive + ") out of bounds");
    }

    @Override
    public boolean matchesChar(char expected) {
        int c = cursor();
        if (c >= 0 && c < varLen) {
            return varText.charAt(c) == expected;
        }
        if (hasTrailingSpace && c == varLen) {
            return expected == ' ';
        }
        if (hasTrailingSpace && c > varLen) {
            crossedBoundary = true;
        }
        return false;
    }

    @Override
    public boolean consumeChar(char expected) {
        if (matchesChar(expected)) {
            int c = cursor();
            if (c > varLen) {
                crossedBoundary = true;
            }
            setCursor(c + 1);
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
            if (idx >= 0 && idx < varLen) {
                if (varText.charAt(idx) != literal.charAt(i)) {
                    return false;
                }
            } else if (hasTrailingSpace && idx == varLen) {
                if (' ' != literal.charAt(i)) {
                    return false;
                }
            } else {
                if (hasTrailingSpace) {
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
            int end = cursor() + literal.length();
            if (end > varLen + (hasTrailingSpace ? 1 : 0)) {
                crossedBoundary = true;
            }
            setCursor(end);
            return true;
        }
        return false;
    }

    private char charAtVirtual(int index) {
        if (index >= 0 && index < varLen) {
            return varText.charAt(index);
        }
        if (hasTrailingSpace && index == varLen) {
            return ' ';
        }
        crossedBoundary = true;
        throw new StringIndexOutOfBoundsException(index);
    }
}
