package com.mcfjit.frontend.packrat.brigadier;

import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.CommandNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Immutable bottom-up linked stage chain returned by projected Brigadier Packrat rules.
 * <p>
 * Each redirect hop stores {@code tail} as a direct immutable reference to the Packrat memo value
 * produced by the redirected target rule, with {@code nextStageRelativeOffset} measuring the delta
 * from this stage's {@code startPos} to {@code tail}'s {@code startPos}. Consequently, entire
 * command suffixes after redirects (e.g. {@code run scoreboard players set @s obj 42}) are shared
 * in O(1) across length-changing edits to earlier stages and rebased to exact absolute
 * {@link StringRange}s upon {@link #materialize(Object, String)}.
 *
 * @param <S> Brigadier command source type
 */
public final class ParsedChainResult<S> {

    private final RelativeStage<S> head;
    private final int nextStageRelativeOffset;
    private final ParsedChainResult<S> tail;
    private final int redirectCount;

    public ParsedChainResult(
            RelativeStage<S> head,
            int nextStageRelativeOffset,
            ParsedChainResult<S> tail
    ) {
        this.head = Objects.requireNonNull(head, "head");
        if (tail == null) {
            if (nextStageRelativeOffset != 0) {
                throw new IllegalArgumentException(
                        "nextStageRelativeOffset must be 0 when tail is null, got " + nextStageRelativeOffset);
            }
            this.nextStageRelativeOffset = 0;
            this.tail = null;
            this.redirectCount = 0;
        } else {
            if (nextStageRelativeOffset < 0) {
                throw new IllegalArgumentException(
                        "nextStageRelativeOffset must be >= 0, got " + nextStageRelativeOffset);
            }
            this.nextStageRelativeOffset = nextStageRelativeOffset;
            this.tail = tail;
            this.redirectCount = 1 + tail.redirectCount;
        }
    }

    public static <S> ParsedChainResult<S> leaf(RelativeStage<S> stage) {
        return new ParsedChainResult<>(stage, 0, null);
    }

    public static <S> ParsedChainResult<S> redirected(
            RelativeStage<S> stage,
            int nextStageRelativeOffset,
            ParsedChainResult<S> tail
    ) {
        return new ParsedChainResult<>(stage, nextStageRelativeOffset, Objects.requireNonNull(tail, "tail"));
    }

    public RelativeStage<S> head() {
        return head;
    }

    public int nextStageRelativeOffset() {
        return nextStageRelativeOffset;
    }

    public ParsedChainResult<S> tail() {
        return tail;
    }

    public boolean hasTail() {
        return tail != null;
    }

    /** Number of redirect transitions in this chain ({@code stageCount() - 1}). */
    public int redirectCount() {
        return redirectCount;
    }

    /** Total number of stages in this chain (modifier stages + terminal stage). */
    public int stageCount() {
        return redirectCount + 1;
    }

    /** Returns an immutable list of all {@link RelativeStage}s in execution order. */
    public List<RelativeStage<S>> stages() {
        if (tail == null) {
            return List.of(head);
        }
        List<RelativeStage<S>> out = new ArrayList<>(stageCount());
        for (ParsedChainResult<S> cur = this; cur != null; cur = cur.tail) {
            out.add(cur.head);
        }
        return List.copyOf(out);
    }

    /** Total character span covered by this chain relative to its own {@code startPos}. */
    public int totalRelativeLength() {
        int offset = 0;
        ParsedChainResult<S> cur = this;
        while (cur.tail != null) {
            offset += cur.nextStageRelativeOffset;
            cur = cur.tail;
        }
        return offset + cur.head.relativeLength();
    }

    /**
     * Prepends a matched node (and optional argument) inside the current stage without touching
     * or copying {@link #tail()}, preserving O(1) structural sharing of post-redirect suffixes.
     */
    public ParsedChainResult<S> prependToHead(
            CommandNode<S> newRootNode,
            RelativeParsedNode<S> prefixNode,
            RelativeParsedArg<S> prefixArgOrNull,
            int childOffset
    ) {
        RelativeStage<S> newHead = head.prependNode(newRootNode, prefixNode, prefixArgOrNull, childOffset);
        if (tail == null) {
            return new ParsedChainResult<>(newHead, 0, null);
        }
        return new ParsedChainResult<>(newHead, childOffset + nextStageRelativeOffset, tail);
    }

    /**
     * Materializes this relative-offset chain into a live Brigadier {@link ContextChain} starting
     * at offset {@code 0} of {@code fullInput}.
     * <p>
     * Re-verifies {@link CommandNode#canUse(Object)} on every node in every stage when
     * {@code source != null}, returning {@code null} if any permission check fails or if the
     * terminal stage has no executable {@code Command}.
     */
    public ContextChain<S> materialize(S source, String fullInput) {
        return materialize(source, fullInput, 0, null);
    }

    /**
     * Materializes this relative-offset chain into a live Brigadier {@link ContextChain} starting
     * at offset {@code 0} of {@code fullInput}, defensively cloning any mutable cached arguments
     * via {@code unpacker} so downstream commands can never corrupt Packrat memo entries.
     */
    public ContextChain<S> materialize(S source, String fullInput, McArgUnpacker unpacker) {
        return materialize(source, fullInput, 0, unpacker);
    }

    /**
     * Materializes this relative-offset chain into a live Brigadier {@link ContextChain} starting
     * at {@code initialOffset} within {@code fullInput}.
     */
    public ContextChain<S> materialize(S source, String fullInput, int initialOffset) {
        return materialize(source, fullInput, initialOffset, null);
    }

    /**
     * Materializes this relative-offset chain into a live Brigadier {@link ContextChain} starting
     * at {@code initialOffset} within {@code fullInput}, defensively cloning any mutable cached
     * arguments via {@code unpacker}.
     */
    public ContextChain<S> materialize(
            S source,
            String fullInput,
            int initialOffset,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(fullInput, "fullInput");
        if (initialOffset < 0) {
            throw new IllegalArgumentException("initialOffset must be >= 0, got " + initialOffset);
        }

        int count = stageCount();
        @SuppressWarnings("unchecked")
        RelativeStage<S>[] stageArray = new RelativeStage[count];
        int[] starts = new int[count];

        int idx = 0;
        int absStart = initialOffset;
        for (ParsedChainResult<S> cur = this; cur != null; cur = cur.tail) {
            RelativeStage<S> st = cur.head;
            if (source != null && !st.canUseAllNodes(source)) {
                return null;
            }
            stageArray[idx] = st;
            starts[idx] = absStart;
            idx++;
            if (cur.tail != null) {
                absStart += cur.nextStageRelativeOffset;
            }
        }

        RelativeStage<S> terminal = stageArray[count - 1];
        if (terminal.command() == null) {
            return null;
        }

        CommandContext<S> execCtx = buildContext(terminal, starts[count - 1], source, fullInput, null, unpacker);
        if (count == 1) {
            return new ContextChain<>(List.of(), execCtx);
        }

        @SuppressWarnings("unchecked")
        CommandContext<S>[] modifiers = new CommandContext[count - 1];
        CommandContext<S> child = execCtx;
        for (int i = count - 2; i >= 0; i--) {
            CommandContext<S> modCtx = buildContext(stageArray[i], starts[i], source, fullInput, child, unpacker);
            modifiers[i] = modCtx;
            child = modCtx;
        }
        return new ContextChain<>(Arrays.asList(modifiers), execCtx);
    }

    private static <S> CommandContext<S> buildContext(
            RelativeStage<S> stage,
            int absStart,
            S source,
            String fullInput,
            CommandContext<S> child,
            McArgUnpacker unpacker
    ) {
        List<RelativeParsedNode<S>> relNodes = stage.nodes();
        List<ParsedCommandNode<S>> absNodes = new ArrayList<>(relNodes.size());
        for (int i = 0, n = relNodes.size(); i < n; i++) {
            absNodes.add(relNodes.get(i).materialize(absStart));
        }

        List<RelativeParsedArg<S>> relArgs = stage.args();
        Map<String, ParsedArgument<S, ?>> absArgs = new LinkedHashMap<>(Math.max(4, relArgs.size() * 2));
        for (int i = 0, n = relArgs.size(); i < n; i++) {
            RelativeParsedArg<S> ra = relArgs.get(i);
            absArgs.put(ra.name(), ra.materialize(absStart, unpacker));
        }

        StringRange stageRange = StringRange.between(absStart, absStart + stage.relativeLength());
        return new CommandContext<>(
                source,
                fullInput,
                absArgs,
                stage.command(),
                stage.rootNode(),
                absNodes,
                stageRange,
                child,
                stage.modifier(),
                stage.forks()
        );
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof ParsedChainResult<?> other)) {
            return false;
        }
        return nextStageRelativeOffset == other.nextStageRelativeOffset
                && head.equals(other.head)
                && Objects.equals(tail, other.tail);
    }

    @Override
    public int hashCode() {
        return Objects.hash(head, nextStageRelativeOffset, tail);
    }

    @Override
    public String toString() {
        return "ParsedChainResult[stages=" + stageCount() + ", head=" + head + ", nextOffset="
                + nextStageRelativeOffset + ", hasTail=" + (tail != null) + "]";
    }
}
