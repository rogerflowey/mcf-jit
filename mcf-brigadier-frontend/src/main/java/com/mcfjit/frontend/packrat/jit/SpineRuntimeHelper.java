package com.mcfjit.frontend.packrat.jit;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedArg;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode;
import com.mcfjit.frontend.packrat.brigadier.RelativeStage;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.Scope;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * Tiny, HotSpot C2-inlineable runtime helper methods invoked directly by hidden-class bytecode
 * emitted by {@link AsmSpineCompiler}.
 */
public final class SpineRuntimeHelper {

    private SpineRuntimeHelper() {
    }

    /**
     * Immutable 1-entry last-slice cache record used by generated hidden classes for
     * {@link com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule} leaf slots so unchanged
     * modded arguments incur ZERO additional {@code ArgumentType.parse} calls on Tier 3 hits.
     */
    public record HoleSliceCache(String slice, Object value) {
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

    /**
     * Executes an unanchored mid-variable argument rule unmemoized from {@code startPos}, leaving
     * {@code input.cursor()} at the end of the parsed argument on success.
     */
    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Object invokeDynamicArgRule(
            IncrementalParseState state,
            TrackedInput input,
            NamedRule rule,
            int startPos
    ) {
        int rawLen = input.rawLength();
        if (startPos < 0 || startPos > rawLen) {
            return null;
        }
        input.setCursor(startPos);
        return state.parse(rule);
    }

    /** Checks whether {@code cache} matches {@code input.rawText()[startPos..endPos)} with zero allocation. */
    public static Object lookupHoleSliceCache(
            HoleSliceCache cache,
            TrackedInput input,
            int startPos,
            int endPos
    ) {
        if (cache == null) {
            return null;
        }
        String slice = cache.slice();
        int len = endPos - startPos;
        if (len != slice.length() || startPos < 0 || endPos > input.rawLength()) {
            return null;
        }
        return input.rawText().regionMatches(startPos, slice, 0, len) ? cache.value() : null;
    }

    /** Creates an updated {@link HoleSliceCache} after a leaf-rule miss. */
    public static HoleSliceCache createHoleSliceCache(
            TrackedInput input,
            int startPos,
            int endPos,
            Object value
    ) {
        return new HoleSliceCache(input.rawText().substring(startPos, endPos), value);
    }

    // ---- FixedListBinding Fast Template Clones ----

    public static Object[] cloneTemplate1(Object[] template, int idx0, Object val0) {
        Object[] copy = template.clone();
        copy[idx0] = val0;
        return copy;
    }

    public static Object[] cloneTemplate2(Object[] template, int idx0, Object val0, int idx1, Object val1) {
        Object[] copy = template.clone();
        copy[idx0] = val0;
        copy[idx1] = val1;
        return copy;
    }

    public static List<Object> asFixedList1(Object[] template, int idx0, Object val0) {
        Object[] copy = template.clone();
        copy[idx0] = val0;
        return Arrays.asList(copy);
    }

    public static List<Object> asFixedList2(Object[] template, int idx0, Object val0, int idx1, Object val1) {
        Object[] copy = template.clone();
        copy[idx0] = val0;
        copy[idx1] = val1;
        return Arrays.asList(copy);
    }

    public static List<Object> asList(Object[] arr) {
        return Arrays.asList(arr);
    }

    // ---- Brigadier Stage Builders ----

    public static <S> ParsedChainResult<S> buildLeafArgStage(
            CommandNode<S> parentNode,
            ArgumentCommandNode<S, ?> argNode,
            int relEnd,
            Object argValue
    ) {
        Command<S> cmd = argNode.getCommand();
        if (cmd == null) {
            return null;
        }
        RelativeStage<S> stage = new RelativeStage<>(
                parentNode,
                List.of(new RelativeParsedNode<>(argNode, 0, relEnd)),
                List.of(new RelativeParsedArg<>(argNode.getName(), 0, relEnd, argValue)),
                relEnd,
                cmd,
                argNode.getRedirectModifier(),
                argNode.isFork()
        );
        return ParsedChainResult.leaf(stage);
    }

    public static <S> ParsedChainResult<S> buildRedirectArgStage(
            CommandNode<S> parentNode,
            ArgumentCommandNode<S, ?> argNode,
            int relEnd,
            Object argValue,
            ParsedChainResult<S> tail
    ) {
        RelativeStage<S> stage = new RelativeStage<>(
                parentNode,
                List.of(new RelativeParsedNode<>(argNode, 0, relEnd)),
                List.of(new RelativeParsedArg<>(argNode.getName(), 0, relEnd, argValue)),
                relEnd,
                argNode.getCommand(),
                argNode.getRedirectModifier(),
                argNode.isFork()
        );
        return ParsedChainResult.redirected(stage, relEnd + 1, tail);
    }

    public static <S> ParsedChainResult<S> prependArgStage(
            CommandNode<S> parentNode,
            ArgumentCommandNode<S, ?> argNode,
            int relEnd,
            Object argValue,
            ParsedChainResult<S> sub
    ) {
        return sub.prependToHead(
                parentNode,
                new RelativeParsedNode<>(argNode, 0, relEnd),
                new RelativeParsedArg<>(argNode.getName(), 0, relEnd, argValue),
                relEnd + 1
        );
    }

    public static <S> ParsedChainResult<S> buildRedirectLiteralStage(
            CommandNode<S> parentNode,
            LiteralCommandNode<S> litNode,
            int relEnd,
            ParsedChainResult<S> tail
    ) {
        RelativeStage<S> stage = new RelativeStage<>(
                parentNode,
                List.of(new RelativeParsedNode<>(litNode, 0, relEnd)),
                List.of(),
                relEnd,
                litNode.getCommand(),
                litNode.getRedirectModifier(),
                litNode.isFork()
        );
        return ParsedChainResult.redirected(stage, relEnd + 1, tail);
    }

    public static <S> ParsedChainResult<S> prependLiteralStage(
            CommandNode<S> parentNode,
            LiteralCommandNode<S> litNode,
            int relEnd,
            ParsedChainResult<S> sub
    ) {
        return sub.prependToHead(
                parentNode,
                new RelativeParsedNode<>(litNode, 0, relEnd),
                null,
                relEnd + 1
        );
    }

    /** Constructs a coalesced terminal {@link ParsedChainResult} from flat node/arg arrays in O(m). */
    public static <S> ParsedChainResult<S> buildCoalescedLeafStage(
            CommandNode<S> rootNode,
            CommandNode<S> lastNode,
            RelativeParsedNode<S>[] nodes,
            RelativeParsedArg<S>[] args,
            int stageRelLength
    ) {
        Command<S> cmd = lastNode.getCommand();
        if (cmd == null) {
            return null;
        }
        RelativeStage<S> stage = new RelativeStage<>(
                rootNode,
                List.of(nodes),
                args.length == 0 ? List.of() : List.of(args),
                stageRelLength,
                cmd,
                lastNode.getRedirectModifier(),
                lastNode.isFork()
        );
        return ParsedChainResult.leaf(stage);
    }

    /** Constructs a coalesced redirected {@link ParsedChainResult} from flat node/arg arrays in O(m). */
    public static <S> ParsedChainResult<S> buildCoalescedRedirectStage(
            CommandNode<S> rootNode,
            CommandNode<S> lastNode,
            RelativeParsedNode<S>[] nodes,
            RelativeParsedArg<S>[] args,
            int stageRelLength,
            ParsedChainResult<S> tail
    ) {
        RelativeStage<S> stage = new RelativeStage<>(
                rootNode,
                List.of(nodes),
                args.length == 0 ? List.of() : List.of(args),
                stageRelLength,
                lastNode.getCommand(),
                lastNode.getRedirectModifier(),
                lastNode.isFork()
        );
        return ParsedChainResult.redirected(stage, stageRelLength + 1, tail);
    }

    public static <S> RelativeParsedNode<S> makeRelNode(CommandNode<S> node, int relStart, int relEnd) {
        return new RelativeParsedNode<>(node, relStart, relEnd);
    }

    public static <S> RelativeParsedArg<S> makeRelArg(String name, int relStart, int relEnd, Object value) {
        return new RelativeParsedArg<>(name, relStart, relEnd, value);
    }

    // ---- Rule Action Invokers (Always Popping Scope Frame in finally) ----

    public static <S, T> T invokeSimpleAction(Rule.SimpleRuleAction<S, T> action, Scope scope) {
        try {
            return action.run(scope);
        } finally {
            scope.popFrame();
        }
    }

    public static <S extends TrackedInput, T> T invokeSliceAction(
            Rule.SliceRuleAction<S, T> action,
            Scope scope,
            TrackedInput input,
            int startPos,
            int endPos
    ) {
        try {
            String rawSlice = input.rawText().substring(startPos, endPos);
            return action.run(scope, rawSlice);
        } finally {
            scope.popFrame();
        }
    }

    public static <S extends TrackedInput, T> T invokeRuleAction(
            Rule.RuleAction<S, T> action,
            IncrementalParseState<S> state
    ) {
        try {
            return action.run(state);
        } finally {
            state.scope().popFrame();
        }
    }
}
