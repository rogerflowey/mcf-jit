package com.mcfjit.frontend.template;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.context.ParsedArgument;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
import com.mojang.brigadier.tree.RootCommandNode;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

/**
 * External read-only bounded backtracking parser over a live Brigadier {@link RootCommandNode}
 * (ADR-1: ZERO Brigadier modifications or Mixins!).
 * <p>
 * Walks Brigadier's public command graph to compile a macro command template into a
 * {@link TemplateContextChain} while enforcing three strict soundness invariants:
 * <ol>
 *   <li><b>Static-only literals</b>: {@link LiteralCommandNode} matches ONLY static template text
 *       (never {@code $(var)}).</li>
 *   <li><b>Fail-closed unknown argument types</b>: any dynamic {@code ArgumentCommandNode} whose
 *       {@link ArgSpanKind} is {@link ArgSpanKind#UNKNOWN} rejects immediately.</li>
 *   <li><b>Unique-path invariant</b>: succeeds ONLY when uniquely 1 valid terminal path matches
 *       to end-of-line within bounded redirects ({@code maxRedirectDepth = 64}) and bounded
 *       backtracking ({@code maxBranches = 16}). 0 paths, &ge; 2 ambiguous paths, or budget
 *       overflow return {@link Optional#empty()}.</li>
 * </ol>
 */
public final class TemplateCommandParser {

    public static final int DEFAULT_MAX_REDIRECT_DEPTH = 64;
    public static final int DEFAULT_MAX_BRANCHES = 16;

    private final int maxRedirectDepth;
    private final int maxBranches;

    public TemplateCommandParser() {
        this(DEFAULT_MAX_REDIRECT_DEPTH, DEFAULT_MAX_BRANCHES);
    }

    public TemplateCommandParser(int maxRedirectDepth, int maxBranches) {
        if (maxRedirectDepth < 1) throw new IllegalArgumentException("maxRedirectDepth must be >= 1");
        if (maxBranches < 1) throw new IllegalArgumentException("maxBranches must be >= 1");
        this.maxRedirectDepth = maxRedirectDepth;
        this.maxBranches = maxBranches;
    }

    public int maxRedirectDepth() { return maxRedirectDepth; }
    public int maxBranches() { return maxBranches; }

    /**
     * Parses a macro template (without leading {@code $} prefix; leading {@code /} if any is not
     * expected unless stripped by caller) against a live {@link CommandDispatcher}.
     */
    public <S> Optional<TemplateContextChain<S>> parse(
            CommandDispatcher<S> dispatcher,
            String template,
            S compileSource,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        return parse(dispatcher.getRoot(), template, compileSource, unpacker);
    }

    /**
     * Parses a command template directly against a live Brigadier {@link RootCommandNode}.
     */
    public <S> Optional<TemplateContextChain<S>> parse(
            RootCommandNode<S> root,
            String template,
            S compileSource,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(unpacker, "unpacker");

        StringTemplateParser.ParsedTemplate parsed;
        try {
            parsed = StringTemplateParser.parse(template);
        } catch (IllegalArgumentException ex) {
            return Optional.empty();
        }
        if (template.isEmpty()) {
            return Optional.empty();
        }

        WalkState<S> state = new WalkState<>(parsed, compileSource, unpacker, maxRedirectDepth, maxBranches);
        StageAcc<S> initialStage = new StageAcc<>(root, 0);
        walkChildren(root, 0, initialStage, new ArrayList<>(), 0, state);

        if (state.aborted || state.matches.size() != 1) {
            return Optional.empty();
        }
        return Optional.of(state.matches.get(0));
    }

    /**
     * Discovers structural/keyword macro variable(s) that block static parsing (e.g. {@code op} in
     * {@code scoreboard players $(op) @s obj $(val)}, or {@code cmd} in {@code $(cmd) @s ...})
     * by walking the unique static prefix on {@code dispatcher.getRoot()} until reaching a position
     * where {@code $(var)} sits at a literal-only branch point.
     */
    public <S> List<String> findStructuralVariables(
            CommandDispatcher<S> dispatcher,
            String template,
            S compileSource,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(dispatcher, "dispatcher");
        return findStructuralVariables(dispatcher.getRoot(), template, compileSource, unpacker);
    }

    public <S> List<String> findStructuralVariables(
            RootCommandNode<S> root,
            String template,
            S compileSource,
            McArgUnpacker unpacker
    ) {
        Objects.requireNonNull(root, "root");
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(unpacker, "unpacker");

        StringTemplateParser.ParsedTemplate parsed;
        try {
            parsed = StringTemplateParser.parse(template);
        } catch (IllegalArgumentException ex) {
            return List.of();
        }
        Set<String> found = new LinkedHashSet<>();
        discoverStructural(root, 0, parsed, compileSource, unpacker, 0, found, new int[]{0});
        return List.copyOf(found);
    }

    // ---- Bounded Backtracking Walker ----

    private static final class WalkState<S> {
        final StringTemplateParser.ParsedTemplate template;
        final String raw;
        final int len;
        final S compileSource;
        final McArgUnpacker unpacker;
        final int maxRedirectDepth;
        final int maxBranches;
        final List<TemplateContextChain<S>> matches = new ArrayList<>(2);
        int branchCount = 0;
        boolean aborted = false;

        WalkState(
                StringTemplateParser.ParsedTemplate template,
                S compileSource,
                McArgUnpacker unpacker,
                int maxRedirectDepth,
                int maxBranches
        ) {
            this.template = template;
            this.raw = template.rawTemplate();
            this.len = raw.length();
            this.compileSource = compileSource;
            this.unpacker = unpacker;
            this.maxRedirectDepth = maxRedirectDepth;
            this.maxBranches = maxBranches;
        }

        boolean consumeBranch() {
            branchCount++;
            if (branchCount > maxBranches) {
                aborted = true;
                return false;
            }
            return true;
        }
    }

    private static final class StageAcc<S> {
        final CommandNode<S> rootNode;
        final int startPos;
        final List<ParsedCommandNode<S>> nodes;
        final List<String> argNames;
        final List<ParsedArgument<S, ?>> staticArgs;
        final List<ArgBinder<S>> dynamicBinders;
        final List<Integer> keyToDynamicSlot;

        StageAcc(CommandNode<S> rootNode, int startPos) {
            this.rootNode = rootNode;
            this.startPos = startPos;
            this.nodes = new ArrayList<>(6);
            this.argNames = new ArrayList<>(4);
            this.staticArgs = new ArrayList<>(4);
            this.dynamicBinders = new ArrayList<>(2);
            this.keyToDynamicSlot = new ArrayList<>(4);
        }

        StageAcc<S> copy() {
            StageAcc<S> c = new StageAcc<>(rootNode, startPos);
            c.nodes.addAll(this.nodes);
            c.argNames.addAll(this.argNames);
            c.staticArgs.addAll(this.staticArgs);
            c.dynamicBinders.addAll(this.dynamicBinders);
            c.keyToDynamicSlot.addAll(this.keyToDynamicSlot);
            return c;
        }

        void addLiteral(LiteralCommandNode<S> node, int start, int end) {
            nodes.add(new ParsedCommandNode<>(node, StringRange.between(start, end)));
        }

        void addStaticArg(ArgumentCommandNode<S, ?> node, ParsedArgument<S, ?> parsed) {
            nodes.add(new ParsedCommandNode<>(node, parsed.getRange()));
            argNames.add(node.getName());
            staticArgs.add(parsed);
            keyToDynamicSlot.add(-1);
        }

        void addDynamicArg(ArgumentCommandNode<S, ?> node, ArgBinder<S> binder) {
            nodes.add(new ParsedCommandNode<>(node, StringRange.between(binder.rangeStart(), binder.rangeEnd())));
            int dynSlot = dynamicBinders.size();
            dynamicBinders.add(binder);
            argNames.add(node.getName());
            staticArgs.add(null);
            keyToDynamicSlot.add(dynSlot);
        }

        @SuppressWarnings("unchecked")
        TemplateContextChain.TemplateStage<S> build(
                int endPos,
                Command<S> command,
                RedirectModifier<S> modifier,
                boolean forks
        ) {
            String[] names = argNames.toArray(new String[0]);
            ParsedArgument<S, ?>[] statics = staticArgs.toArray(new ParsedArgument[0]);
            ArgBinder<S>[] dynamics = dynamicBinders.toArray(new ArgBinder[0]);
            int[] map = new int[keyToDynamicSlot.size()];
            for (int i = 0; i < map.length; i++) {
                map[i] = keyToDynamicSlot.get(i);
            }
            return new TemplateContextChain.TemplateStage<>(
                    rootNode,
                    nodes,
                    command,
                    modifier,
                    forks,
                    StringRange.between(startPos, endPos),
                    names,
                    statics,
                    dynamics,
                    map
            );
        }
    }

    private <S> void walkChildren(
            CommandNode<S> current,
            int pos,
            StageAcc<S> stage,
            List<TemplateContextChain.TemplateStage<S>> completedModifiers,
            int redirectDepth,
            WalkState<S> state
    ) {
        if (state.aborted || state.matches.size() >= 2) {
            return;
        }

        // Partition usable children into LiteralCommandNodes and ArgumentCommandNodes.
        List<LiteralCommandNode<S>> litChildren = new ArrayList<>();
        List<ArgumentCommandNode<S, ?>> argChildren = new ArrayList<>();
        for (CommandNode<S> child : current.getChildren()) {
            if (state.compileSource != null && !child.canUse(state.compileSource)) {
                continue;
            }
            if (child instanceof LiteralCommandNode<S> litNode) {
                litChildren.add(litNode);
            } else if (child instanceof ArgumentCommandNode<S, ?> argNode) {
                argChildren.add(argNode);
            }
        }

        // Count how many children actually match at `pos` to track branching accurately.
        int matchedChildrenAtThisNode = 0;
        boolean matchedStaticLiteral = false;
        for (LiteralCommandNode<S> litNode : litChildren) {
            if (state.aborted || state.matches.size() >= 2) {
                return;
            }
            int end = matchStaticLiteral(litNode, pos, state);
            if (end < 0) continue;

            matchedStaticLiteral = true;
            matchedChildrenAtThisNode++;
            if (matchedChildrenAtThisNode > 1 && !state.consumeBranch()) {
                return;
            }
            StageAcc<S> nextStage = stage.copy();
            nextStage.addLiteral(litNode, pos, end);
            advanceAfterNode(litNode, end, nextStage, completedModifiers, redirectDepth, state);
        }

        // Match Brigadier's CommandNode.getRelevantNodes literal precedence: when a static token matches
        // a sibling LiteralCommandNode, Brigadier routes ONLY to that literal and never to sibling arguments.
        if (matchedStaticLiteral) {
            return;
        }

        int tokenEnd = ArgSpanScanner.scanSingleWord(state.raw, pos);
        boolean tokenHasVar = tokenEnd > pos && state.template.hasVarInRange(pos, tokenEnd);

        for (ArgumentCommandNode<S, ?> argNode : argChildren) {
            if (state.aborted || state.matches.size() >= 2) {
                return;
            }
            MatchArgResult<S> matched = matchArgument(argNode, pos, state);
            if (matched == null) continue;
            // If this dynamic macro token sits alongside sibling literals that argNode's ArgumentType
            // could also parse (e.g. `demo list` vs `demo <word>`), reject dynamic matching so runtime
            // values equal to a literal never bypass Brigadier's higher-precedence literal!
            if (matched.staticArg == null && tokenHasVar && !litChildren.isEmpty()
                    && canArgumentAcceptAnyLiteral(argNode.getType(), litChildren, state.compileSource)) {
                continue;
            }

            matchedChildrenAtThisNode++;
            if (matchedChildrenAtThisNode > 1 && !state.consumeBranch()) {
                return;
            }
            StageAcc<S> nextStage = stage.copy();
            if (matched.staticArg != null) {
                nextStage.addStaticArg(argNode, matched.staticArg);
            } else {
                nextStage.addDynamicArg(argNode, matched.dynamicBinder);
            }
            advanceAfterNode(argNode, matched.endPos, nextStage, completedModifiers, redirectDepth, state);
        }
    }

    private <S> void advanceAfterNode(
            CommandNode<S> matchedNode,
            int endPos,
            StageAcc<S> stage,
            List<TemplateContextChain.TemplateStage<S>> completedModifiers,
            int redirectDepth,
            WalkState<S> state
    ) {
        if (state.aborted || state.matches.size() >= 2) {
            return;
        }

        // Case 1: Reached exact end-of-line -> check if matchedNode is executable.
        if (endPos == state.len) {
            if (matchedNode.getCommand() != null) {
                TemplateContextChain.TemplateStage<S> execStage = stage.build(
                        endPos,
                        matchedNode.getCommand(),
                        matchedNode.getRedirectModifier(),
                        matchedNode.isFork()
                );
                state.matches.add(new TemplateContextChain<>(
                        completedModifiers,
                        execStage,
                        state.raw,
                        state.template
                ));
            }
            return;
        }

        // Case 2: More input remains -> Brigadier requires a single space separator `' '`.
        if (state.raw.charAt(endPos) != ' ') {
            return;
        }
        int nextPos = endPos + 1;
        if (nextPos >= state.len) {
            // Trailing space with no further token -> invalid in Brigadier.
            return;
        }

        // Follow redirect if present (e.g. `execute as @e` -> `execute`, `run` -> `root`, `return run` -> `root`).
        CommandNode<S> redirect = matchedNode.getRedirect();
        if (redirect != null) {
            if (redirectDepth >= state.maxRedirectDepth) {
                state.aborted = true;
                return;
            }
            TemplateContextChain.TemplateStage<S> finishedMod = stage.build(
                    endPos,
                    null,
                    matchedNode.getRedirectModifier(),
                    matchedNode.isFork()
            );
            List<TemplateContextChain.TemplateStage<S>> nextMods = new ArrayList<>(completedModifiers.size() + 1);
            nextMods.addAll(completedModifiers);
            nextMods.add(finishedMod);
            StageAcc<S> redirectedStage = new StageAcc<>(redirect, nextPos);
            walkChildren(redirect, nextPos, redirectedStage, nextMods, redirectDepth + 1, state);
        } else {
            walkChildren(matchedNode, nextPos, stage, completedModifiers, redirectDepth, state);
        }
    }

    /**
     * Matches a {@link LiteralCommandNode} strictly against static template text (never {@code $(var)}).
     */
    private <S> int matchStaticLiteral(LiteralCommandNode<S> node, int pos, WalkState<S> state) {
        String lit = node.getLiteral();
        int litLen = lit.length();
        int end = pos + litLen;
        if (end > state.len) return -1;
        if (!state.raw.regionMatches(pos, lit, 0, litLen)) return -1;
        if (end < state.len && state.raw.charAt(end) != ' ') return -1;
        if (state.template.hasVarInRange(pos, end)) return -1;
        return end;
    }

    private record MatchArgResult<S>(int endPos, ParsedArgument<S, ?> staticArg, ArgBinder<S> dynamicBinder) {}

    private <S> MatchArgResult<S> matchArgument(ArgumentCommandNode<S, ?> argNode, int pos, WalkState<S> state) {
        ArgumentType<?> argType = argNode.getType();
        ArgSpanKind kind = ArgSpanScanner.classify(argType, state.unpacker);
        boolean hasVarAhead = state.template.hasVarAtOrAfter(pos);

        // Greedy tail with macro variables ahead MUST use dynamic binder (otherwise greedy static parse swallows $(var)).
        if (!(kind == ArgSpanKind.GREEDY_TAIL && hasVarAhead)) {
            MatchArgResult<S> staticMatch = tryStaticParse(argType, pos, state);
            if (staticMatch != null) {
                return staticMatch;
            }
        }

        // Dynamic path: only when at least one $(var) remains at or after `pos`.
        if (!hasVarAhead) {
            return null;
        }
        ArgSpanScanner.DynamicScanResult<S> dyn = ArgSpanScanner.scanDynamic(
                argNode.getName(), argType, kind, state.template, pos, state.unpacker);
        if (dyn == null) {
            return null;
        }
        return new MatchArgResult<>(dyn.endPos(), null, dyn.binder());
    }

    private <S> MatchArgResult<S> tryStaticParse(ArgumentType<?> argType, int pos, WalkState<S> state) {
        StringReader reader = new StringReader(state.raw);
        reader.setCursor(pos);
        try {
            Object parsedValue = argType.parse(reader, state.compileSource);
            int end = reader.getCursor();
            if (end <= pos) {
                return null;
            }
            if (end < state.len && state.raw.charAt(end) != ' ') {
                return null;
            }
            // Reject static parse if it swallowed any $(var) placeholder!
            if (state.template.hasVarInRange(pos, end)) {
                return null;
            }
            return new MatchArgResult<>(end, new ParsedArgument<>(pos, end, parsedValue), null);
        } catch (CommandSyntaxException | RuntimeException ignored) {
            return null;
        }
    }

    /**
     * Probes whether {@code argType} can parse any sibling literal string completely, indicating
     * a runtime precedence collision with Brigadier's higher-priority {@link LiteralCommandNode}s.
     */
    private static <S> boolean canArgumentAcceptAnyLiteral(
            ArgumentType<?> argType,
            List<LiteralCommandNode<S>> litChildren,
            S compileSource
    ) {
        for (LiteralCommandNode<S> litNode : litChildren) {
            String lit = litNode.getLiteral();
            StringReader reader = new StringReader(lit);
            try {
                argType.parse(reader, compileSource);
                if (reader.getCursor() == lit.length()) {
                    return true;
                }
            } catch (CommandSyntaxException | RuntimeException ignored) {
                // Literal rejected by argType -> no collision
            }
        }
        return false;
    }

    // ---- Structural Variable Discovery for PolymorphicMacroCache ----

    private <S> void discoverStructural(
            CommandNode<S> current,
            int pos,
            StringTemplateParser.ParsedTemplate template,
            S compileSource,
            McArgUnpacker unpacker,
            int redirectDepth,
            Set<String> foundVars,
            int[] steps
    ) {
        if (steps[0]++ > 64 || redirectDepth > maxRedirectDepth) {
            return;
        }
        String raw = template.rawTemplate();
        int len = raw.length();
        if (pos >= len) {
            return;
        }

        // Check if current token at `pos` contains a macro variable while all viable children are literals
        // (or every matching argument child collides with a sibling literal).
        int tokenEnd = ArgSpanScanner.scanSingleWord(raw, pos);
        boolean tokenHasVar = tokenEnd > pos && template.hasVarInRange(pos, tokenEnd);

        List<LiteralCommandNode<S>> litChildren = new ArrayList<>();
        List<ArgumentCommandNode<S, ?>> argChildren = new ArrayList<>();
        for (CommandNode<S> child : current.getChildren()) {
            if (compileSource != null && !child.canUse(compileSource)) continue;
            if (child instanceof LiteralCommandNode<S> l) litChildren.add(l);
            else if (child instanceof ArgumentCommandNode<S, ?> a) argChildren.add(a);
        }

        if (tokenHasVar && !litChildren.isEmpty()) {
            // If no non-colliding argument child accepts this dynamic token, the variable is structural/keyword!
            boolean anyArgAccepts = false;
            for (ArgumentCommandNode<S, ?> arg : argChildren) {
                ArgSpanKind kind = ArgSpanScanner.classify(arg.getType(), unpacker);
                if (ArgSpanScanner.scanDynamic(arg.getName(), arg.getType(), kind, template, pos, unpacker) != null
                        && !canArgumentAcceptAnyLiteral(arg.getType(), litChildren, compileSource)) {
                    anyArgAccepts = true;
                    break;
                }
            }
            if (!anyArgAccepts) {
                for (StringTemplateParser.VarSpan vs : template.varsInRange(pos, tokenEnd)) {
                    foundVars.add(vs.name());
                }
                return;
            }
        }

        // Advance along matching static literal(s) or argument(s) to find structural vars deeper in the command.
        WalkState<S> probe = new WalkState<>(template, compileSource, unpacker, maxRedirectDepth, maxBranches);
        boolean matchedLiteral = false;
        for (LiteralCommandNode<S> lit : litChildren) {
            int end = matchStaticLiteral(lit, pos, probe);
            if (end >= 0) {
                matchedLiteral = true;
                if (end < len && raw.charAt(end) == ' ') {
                    CommandNode<S> next = lit.getRedirect() != null ? lit.getRedirect() : lit;
                    int nextDepth = lit.getRedirect() != null ? redirectDepth + 1 : redirectDepth;
                    discoverStructural(next, end + 1, template, compileSource, unpacker, nextDepth, foundVars, steps);
                }
            }
        }
        if (!matchedLiteral) {
            for (ArgumentCommandNode<S, ?> arg : argChildren) {
                MatchArgResult<S> m = matchArgument(arg, pos, probe);
                if (m != null
                        && !(m.staticArg == null && tokenHasVar && !litChildren.isEmpty()
                                && canArgumentAcceptAnyLiteral(arg.getType(), litChildren, compileSource))
                        && m.endPos() < len && raw.charAt(m.endPos()) == ' ') {
                    CommandNode<S> next = arg.getRedirect() != null ? arg.getRedirect() : arg;
                    int nextDepth = arg.getRedirect() != null ? redirectDepth + 1 : redirectDepth;
                    discoverStructural(next, m.endPos() + 1, template, compileSource, unpacker, nextDepth, foundVars, steps);
                }
            }
        }
    }
}
