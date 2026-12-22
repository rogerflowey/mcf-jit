package com.mcfjit.frontend.packrat.jit;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;

import java.util.Map;

/**
 * Tiny, HotSpot C2-inlineable anchored guard helper methods invoked directly by Phase-1
 * hidden-class bytecode emitted by {@link com.mcfjit.frontend.packrat.fusion.FusedMacroGuardCompiler}.
 */
public final class SpineRuntimeHelper {

    private SpineRuntimeHelper() {
    }

    /**
     * Checks that {@code input} matches {@code expectedLiteral} over {@code [startPos, expectedEnd)}
     * and is followed by either EOF or a single space {@code ' '}.
     */
    public static boolean matchesWordExact(
            TrackedInput input,
            int startPos,
            int expectedEnd,
            String expectedLiteral
    ) {
        int litLen = expectedLiteral.length();
        int rawLen = input.rawLength();
        if (startPos < 0 || expectedEnd - startPos != litLen || expectedEnd > rawLen) {
            return false;
        }
        String text = input.rawText();
        if (!text.regionMatches(startPos, expectedLiteral, 0, litLen)) {
            return false;
        }
        return expectedEnd == rawLen || text.charAt(expectedEnd) == ' ';
    }

    /**
     * Checks whether the space-delimited word starting at {@code startPos} matches a single
     * sibling literal key (zero-allocation specialization for 1-literal parent nodes).
     */
    public static boolean matchesSingleLiteralWord(
            TrackedInput input,
            int startPos,
            String singleLiteral
    ) {
        int rawLen = input.rawLength();
        int litLen = singleLiteral.length();
        int end = startPos + litLen;
        if (startPos < 0 || end > rawLen) {
            return false;
        }
        String text = input.rawText();
        if (end < rawLen && text.charAt(end) != ' ') {
            return false;
        }
        return text.regionMatches(startPos, singleLiteral, 0, litLen);
    }

    /**
     * Checks whether the space-delimited word starting at {@code startPos} matches ANY key in
     * {@code literalBranches} (Brigadier {@code CommandNode.getRelevantNodes} literal precedence).
     */
    public static boolean matchesAnyLiteralWord(
            TrackedInput input,
            int startPos,
            Map<String, ?> literalBranches
    ) {
        int rawLen = input.rawLength();
        if (startPos < 0 || startPos > rawLen) {
            return false;
        }
        String text = input.rawText();
        int end = startPos;
        while (end < rawLen && text.charAt(end) != ' ') {
            end++;
        }
        return literalBranches.containsKey(text.substring(startPos, end));
    }

    /** Checks exact substring match at {@code startPos} without allocating. */
    public static boolean matchesStaticSlice(
            TrackedInput input,
            int startPos,
            String expectedSlice
    ) {
        int sliceLen = expectedSlice.length();
        if (startPos < 0 || startPos + sliceLen > input.rawLength()) {
            return false;
        }
        return input.rawText().regionMatches(startPos, expectedSlice, 0, sliceLen);
    }

    /** Verifies that {@code startPos} is either at EOF or NOT a whitespace character. */
    public static boolean isNotWhitespaceAt(TrackedInput input, int startPos) {
        int rawLen = input.rawLength();
        if (startPos < 0 || startPos > rawLen) {
            return false;
        }
        return startPos == rawLen || !Character.isWhitespace(input.rawText().charAt(startPos));
    }

    /**
     * Verifies a {@link SpineIr.NegativeRuleGuard} with optional 1-cycle first-character fast-skip
     * when {@code possibleFirstChars != null}.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean verifyRuleFailsFast(
            IncrementalParseState state,
            TrackedInput input,
            NamedRule rule,
            int startPos,
            char[] possibleFirstChars
    ) {
        int rawLen = input.rawLength();
        if (startPos < 0 || startPos > rawLen) {
            return false;
        }
        if (possibleFirstChars != null) {
            if (startPos == rawLen) {
                return true;
            }
            char c = input.rawText().charAt(startPos);
            boolean couldMatch = false;
            if (possibleFirstChars.length == 1) {
                couldMatch = (c == possibleFirstChars[0]);
            } else {
                for (int i = 0; i < possibleFirstChars.length; i++) {
                    if (possibleFirstChars[i] == c) {
                        couldMatch = true;
                        break;
                    }
                }
            }
            if (!couldMatch) {
                return true;
            }
        }
        return state.verifyRuleFailsAt(rule, startPos);
    }

    /**
     * Checks whether an earlier usable sibling {@link ArgumentCommandNode} branch succeeds (or
     * commits via redirect) starting at {@code startPos}, triggering a sound deopt if so.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static boolean earlierArgBranchSucceeds(
            IncrementalParseState state,
            CommandTrackedInput input,
            ArgumentCommandNode node,
            NamedRule argRule,
            NamedRule nextRule,
            boolean isRedirect,
            int startPos,
            int argEnd,
            FirstCharSpaceAnalyzer.SpaceMatchCapability spaceCap,
            boolean onlyNeedsCheckIfReachesEof
    ) {
        int rawLen = input.rawLength();
        if (startPos < 0 || startPos > rawLen) {
            return true;
        }

        // 1-cycle sound fast-reject for terminal earlier branches when a space precedes EOF
        // (checked BEFORE canUse so impossible branches incur zero permission-predicate calls).
        if (nextRule == null && !isRedirect && startPos < rawLen) {
            char firstChar = input.rawText().charAt(startPos);
            if (spaceCap.cannotConsumeSpaceWithFirstChar(firstChar)) {
                if (onlyNeedsCheckIfReachesEof) {
                    return false;
                }
                if (argEnd >= 0 && argEnd < rawLen) {
                    return false;
                }
                if (input.rawText().indexOf(' ', startPos) >= 0) {
                    return false;
                }
            }
        }

        if (!input.canUse((CommandNode) node)) {
            return false;
        }

        int savedCursor = input.cursor();
        input.setCursor(startPos);
        Object parsedVal;
        int parsedEnd;
        try {
            parsedVal = state.parse(argRule);
            parsedEnd = input.cursor();
        } finally {
            input.setCursor(savedCursor);
        }
        if (parsedVal == null) {
            return false;
        }

        if (parsedEnd == rawLen) {
            return node.getCommand() != null;
        }
        if (input.rawText().charAt(parsedEnd) != ' ') {
            return false;
        }
        // Brigadier commits immediately when taking a redirect branch with remaining input.
        if (isRedirect) {
            return true;
        }
        if (nextRule == null || parsedEnd + 1 >= rawLen) {
            return false;
        }
        input.setCursor(parsedEnd + 1);
        Object sub;
        try {
            sub = state.parse(nextRule);
        } finally {
            input.setCursor(savedCursor);
        }
        return sub != null;
    }
}
