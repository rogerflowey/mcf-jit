package com.mcfjit.frontend.packrat.jit;

import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector;
import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector.ArgumentBranchInfo;
import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector.LiteralBranchInfo;
import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector.ProjectedNodeRule;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.StringTerms;
import com.mcfjit.frontend.packrat.core.Term;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.jit.SpineIr.BrigadierArgStep;
import com.mcfjit.frontend.packrat.jit.SpineIr.BrigadierLiteralStep;
import com.mcfjit.frontend.packrat.jit.SpineIr.EarlierArgGuard;
import com.mcfjit.frontend.packrat.jit.SpineIr.FixedListBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.FrozenConst;
import com.mcfjit.frontend.packrat.jit.SpineIr.HoleLeaf;
import com.mcfjit.frontend.packrat.jit.SpineIr.MarkerBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.NegativeRuleGuard;
import com.mcfjit.frontend.packrat.jit.SpineIr.ScopeBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.SingleBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.SpineNode;
import com.mcfjit.frontend.packrat.jit.SpineIr.SpinePlan;
import com.mcfjit.frontend.packrat.jit.SpineIr.StaticSliceGuard;
import com.mcfjit.frontend.packrat.jit.SpineIr.WrappedActionNode;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateInvariantFrontier;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Grammar-agnostic compiler front-end translating a stabilized Packrat {@link DerivationNode}
 * trace into a verified {@link SpinePlan} IR.
 * <p>
 * Returns {@code null} (keeping the shape cleanly on Tier 2 Packrat) whenever:
 * <ul>
 *   <li>the root parse failed or was tainted ({@code !entry.pure()}),</li>
 *   <li>the spine exceeds {@link #DEFAULT_MAX_SPINE_NODES} (preventing oversized methods that
 *       defeat HotSpot C2 inlining), or</li>
 *   <li>required coordinate anchors cannot be proved sound.</li>
 * </ul>
 */
public final class SpineIrBuilder {

    public static final int DEFAULT_MAX_SPINE_NODES = 128;

    private final Grammar<?, ?> grammar;
    private final MemoTable memoTable;
    private final DerivationNode rootTrace;
    private final String expandedText;
    private final int inputLength;
    private final int[] segStarts;
    private final int[] varStarts;
    private final int[] varEnds;
    private final int maxSpineNodes;

    private Map<Long, DerivationNode> expandedNodesByKey;
    private int nodeCount;
    private int holeCount;
    private int frozenCount;

    private SpineIrBuilder(
            Grammar<?, ?> grammar,
            DerivationNode rootTrace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion,
            int maxSpineNodes
    ) {
        this.grammar = grammar;
        this.rootTrace = rootTrace;
        this.memoTable = memoTable;
        this.expandedText = expansion.expandedText();
        this.inputLength = expandedText.length();
        this.segStarts = expansion.segStarts();
        this.varStarts = expansion.varStarts();
        this.varEnds = expansion.varEnds();
        this.maxSpineNodes = maxSpineNodes;
    }

    private DerivationNode resolveSameParseExpanded(DerivationNode node) {
        if (node == null || !node.children().isEmpty() || node.reusedFromPrevious()) {
            return node;
        }
        if (expandedNodesByKey == null) {
            expandedNodesByKey = new HashMap<>();
            indexExpandedNodes(rootTrace, expandedNodesByKey);
        }
        DerivationNode expanded = expandedNodesByKey.get((((long) node.startPos()) << 32) | (node.ruleId() & 0xFFFFFFFFL));
        return expanded != null ? expanded : node;
    }

    private static void indexExpandedNodes(DerivationNode cur, Map<Long, DerivationNode> map) {
        if (cur == null) {
            return;
        }
        if (cur.succeeded() && !cur.children().isEmpty()) {
            long key = (((long) cur.startPos()) << 32) | (cur.ruleId() & 0xFFFFFFFFL);
            map.putIfAbsent(key, cur);
        }
        for (DerivationNode child : cur.children()) {
            indexExpandedNodes(child, map);
        }
    }

    public static <S extends TrackedInput, T> SpinePlan build(
            Grammar<S, T> grammar,
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    ) {
        return build(grammar, trace, memoTable, expansion, DEFAULT_MAX_SPINE_NODES);
    }

    public static <S extends TrackedInput, T> SpinePlan build(
            Grammar<S, T> grammar,
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion,
            int maxSpineNodes
    ) {
        Objects.requireNonNull(grammar, "grammar");
        Objects.requireNonNull(memoTable, "memoTable");
        Objects.requireNonNull(expansion, "expansion");
        if (trace == null || !trace.succeeded() || trace.startPos() != 0) {
            return null;
        }
        MemoEntry rootEntry = memoTable.get(trace.startPos(), trace.ruleId());
        if (rootEntry == null || !rootEntry.succeeded() || !rootEntry.pure()) {
            return null;
        }

        SpineIrBuilder builder = new SpineIrBuilder(grammar, trace, memoTable, expansion, maxSpineNodes);
        SpineNode root = builder.compileNode(trace, false);
        if (root == null || builder.nodeCount > maxSpineNodes) {
            return null;
        }
        PosAnchor rootStart = startAnchorOf(root);
        if (rootStart == null || rootStart.isEofPlusOne() || rootStart.segIdx() != 0 || rootStart.localOffset() != 0) {
            return null;
        }
        boolean requireFullConsumption = trace.endPos() == builder.inputLength;
        return new SpinePlan(root, requireFullConsumption, builder.nodeCount, builder.holeCount, builder.frozenCount);
    }

    private SpineNode compileNode(DerivationNode node, boolean parentIsDynamicCursor) {
        if (node == null || !node.succeeded() || nodeCount >= maxSpineNodes) {
            return null;
        }
        MemoEntry entry = memoTable.get(node.startPos(), node.ruleId());
        if (entry == null || !entry.succeeded() || !entry.pure()) {
            return null;
        }

        // 1. Template-Invariant Frontier node -> FrozenConst (O(1) condy load!)
        int invSeg = TemplateInvariantFrontier.locateSegment(entry, varStarts, varEnds, segStarts, inputLength);
        if (invSeg >= 0) {
            int startOff = entry.startPos() - segStarts[invSeg];
            int endOff = entry.endPos() - segStarts[invSeg];
            if (startOff >= 0 && endOff >= startOff) {
                nodeCount++;
                frozenCount++;
                return new FrozenConst(
                        entry.value(),
                        new PosAnchor(invSeg, startOff, false),
                        new PosAnchor(invSeg, endOff, false)
                );
            }
        }

        NamedRule<?, ?> namedRule = grammar.rules().ruleById(node.ruleId());
        Rule<?, ?> ruleImpl = namedRule.value();

        // Recover full child derivation subtree on intra-parse Packrat memo hits (e.g. overlapping
        // Brigadier branches such as `tp <destination>` vs `tp <targets> <location>`) without re-parsing.
        if (node.children().isEmpty() && !node.reusedFromPrevious()
                && (ruleImpl instanceof Rule.WrappedTerm<?, ?> || ruleImpl instanceof ProjectedNodeRule<?>)) {
            node = resolveSameParseExpanded(node);
        }

        // 2. Projected Brigadier CommandNode rule
        if (ruleImpl instanceof ProjectedNodeRule<?> nodeRule) {
            return compileBrigadierStep(nodeRule, node, entry, parentIsDynamicCursor);
        }

        // 3. Declarative Rule.WrappedTerm (SNBT, Selector, Vec3, NbtPath, BlockState, user grammars)
        if (ruleImpl instanceof Rule.WrappedTerm<?, ?> wrapped && !parentIsDynamicCursor) {
            int savedNodes = nodeCount;
            int savedHoles = holeCount;
            int savedFrozen = frozenCount;
            WrappedActionNode decomposed = compileWrappedTerm(namedRule.name(), wrapped, node, entry);
            if (decomposed != null && nodeCount <= maxSpineNodes) {
                return decomposed;
            }
            // Sound fail-closed fallback to HoleLeaf for this WrappedTerm
            nodeCount = savedNodes;
            holeCount = savedHoles;
            frozenCount = savedFrozen;
        }

        // 4. Atomic leaf rule -> HoleLeaf
        if (parentIsDynamicCursor) {
            return null;
        }
        return buildHoleLeaf(namedRule, node, entry);
    }

    // =========================================================================
    // Brigadier CommandNode Step Decomposition
    // =========================================================================

    private SpineNode compileBrigadierStep(
            ProjectedNodeRule<?> nodeRule,
            DerivationNode node,
            MemoEntry entry,
            boolean parentIsDynamicCursor
    ) {
        if (!(node.value() instanceof ParsedChainResult<?> chain)) {
            return null;
        }
        if (chain.head().nodes().isEmpty()) {
            return null;
        }
        RelativeParsedNode<?> firstRel = chain.head().nodes().getFirst();
        CommandNode<?> matchedNode = firstRel.node();
        int matchedStart = node.startPos();
        int matchedEnd = matchedStart + firstRel.relEnd();

        if (matchedNode instanceof LiteralCommandNode<?> litNode) {
            return compileBrigadierLiteralStep(nodeRule, litNode, chain, node, matchedStart, matchedEnd, parentIsDynamicCursor);
        }
        if (matchedNode instanceof ArgumentCommandNode<?, ?> argNode) {
            return compileBrigadierArgStep(nodeRule, argNode, node, matchedStart, matchedEnd, parentIsDynamicCursor);
        }
        return null;
    }

    private SpineNode compileBrigadierLiteralStep(
            ProjectedNodeRule<?> nodeRule,
            LiteralCommandNode<?> litNode,
            ParsedChainResult<?> chain,
            DerivationNode node,
            int matchedStart,
            int matchedEnd,
            boolean parentIsDynamicCursor
    ) {
        String expectedLiteral = litNode.getLiteral();
        LiteralBranchInfo<?> branch = nodeRule.literalBranches().get(expectedLiteral);
        if (branch == null || branch.node() != litNode) {
            return null;
        }
        if (matchedEnd - matchedStart != expectedLiteral.length()) {
            return null;
        }

        PosAnchor startAnchor = PosAnchor.anchorStart(matchedStart, matchedEnd, segStarts, varStarts, varEnds, inputLength);
        PosAnchor endAnchor = PosAnchor.anchorEnd(matchedStart, matchedEnd, segStarts, varStarts, varEnds, inputLength);
        if (startAnchor == null && !parentIsDynamicCursor) {
            return null;
        }

        // Check [matchedStart, matchedEnd + 1) so delimiter touching a variable is always guarded.
        int checkEnd = Math.min(inputLength + 1, matchedEnd + 1);
        boolean literalTouchesVar = (startAnchor == null || endAnchor == null)
                || PosAnchor.touchesAnyVar(matchedStart, checkEnd, varStarts, varEnds);

        nodeCount++;
        if (nodeCount > maxSpineNodes) {
            return null;
        }

        List<DerivationNode> children = node.children();
        if (matchedEnd == inputLength) {
            if (!children.isEmpty() || litNode.getCommand() == null) {
                return null;
            }
            int[] mustBeEmptyVars = PosAnchor.emptyVarsInRange(matchedStart, inputLength + 1, varStarts, varEnds);
            return new BrigadierLiteralStep(
                    nodeRule,
                    litNode,
                    literalTouchesVar,
                    expectedLiteral,
                    startAnchor,
                    endAnchor,
                    false,
                    null,
                    chain,
                    mustBeEmptyVars
            );
        }

        // Guard space delimiter between adjacent Brigadier steps: [matchedEnd, matchedEnd + 1) MUST be
        // a static ' ' not bridged/supplied by any non-empty macro variable!
        if (matchedEnd + 1 > inputLength
                || expandedText.charAt(matchedEnd) != ' '
                || PosAnchor.touchesAnyNonEmptyVar(matchedEnd, matchedEnd + 1, varStarts, varEnds)) {
            return null;
        }

        if (branch.nextRule() == null || children.size() != 1) {
            return null;
        }
        DerivationNode nextTrace = children.getFirst();
        if (nextTrace.ruleId() != branch.nextRule().ruleId()
                || !nextTrace.succeeded()
                || nextTrace.startPos() != matchedEnd + 1) {
            return null;
        }
        boolean nextDynamic = (endAnchor == null);
        SpineNode nextNode = compileNode(nextTrace, nextDynamic);
        if (nextNode == null) {
            return null;
        }
        int[] mustBeEmptyVars = collectStepMustBeEmptyVars(matchedStart, matchedEnd, endAnchor, nextNode);
        if (mustBeEmptyVars == null) {
            return null;
        }
        return new BrigadierLiteralStep(
                nodeRule,
                litNode,
                literalTouchesVar,
                expectedLiteral,
                startAnchor,
                endAnchor,
                branch.isRedirect(),
                nextNode,
                null,
                mustBeEmptyVars
        );
    }

    private SpineNode compileBrigadierArgStep(
            ProjectedNodeRule<?> nodeRule,
            ArgumentCommandNode<?, ?> argNode,
            DerivationNode node,
            int matchedStart,
            int matchedEnd,
            boolean parentIsDynamicCursor
    ) {
        List<? extends ArgumentBranchInfo<?>> branches = nodeRule.argBranches();
        int chosenIdx = -1;
        for (int i = 0; i < branches.size(); i++) {
            if (branches.get(i).node() == argNode) {
                chosenIdx = i;
                break;
            }
        }
        if (chosenIdx < 0) {
            return null;
        }
        ArgumentBranchInfo<?> chosen = branches.get(chosenIdx);

        PosAnchor startAnchor = PosAnchor.anchorStart(matchedStart, matchedEnd, segStarts, varStarts, varEnds, inputLength);
        PosAnchor argEndAnchor = PosAnchor.anchorEnd(matchedStart, matchedEnd, segStarts, varStarts, varEnds, inputLength);
        if (startAnchor == null && !parentIsDynamicCursor) {
            return null;
        }

        // Literal shadowing check if sibling literals exist
        boolean tokenTouchesVar = false;
        if (!nodeRule.literalBranches().isEmpty()) {
            int wordEnd = matchedStart;
            while (wordEnd < inputLength && expandedText.charAt(wordEnd) != ' ') {
                wordEnd++;
            }
            int wordCheckEnd = Math.min(inputLength + 1, wordEnd + 1);
            tokenTouchesVar = (startAnchor == null)
                    || PosAnchor.touchesAnyVar(matchedStart, wordCheckEnd, varStarts, varEnds);
        }

        boolean hasStaticSpaceAfterStart = hasStaticSpaceAfter(matchedStart, startAnchor);

        List<DerivationNode> children = node.children();
        int ci = 0;
        List<ArgumentCommandNode<?, ?>> earlierUnusable = new ArrayList<>();
        List<EarlierArgGuard> earlierUsable = new ArrayList<>();

        for (int i = 0; i < chosenIdx; i++) {
            ArgumentBranchInfo<?> earlier = branches.get(i);
            if (ci < children.size()
                    && children.get(ci).ruleId() == earlier.argRule().ruleId()
                    && children.get(ci).startPos() == matchedStart) {
                DerivationNode argAttempt = children.get(ci++);
                boolean skipGuard = false;
                if (!argAttempt.succeeded()) {
                    MemoEntry failEntry = memoTable.get(argAttempt.startPos(), argAttempt.ruleId());
                    if (failEntry != null) {
                        int failSeg = TemplateInvariantFrontier.locateSegment(
                                failEntry, varStarts, varEnds, segStarts, inputLength);
                        if (failSeg >= 0
                                && (startAnchor == null || startAnchor.isEofPlusOne() || startAnchor.segIdx() == failSeg)) {
                            skipGuard = true;
                        }
                    }
                } else {
                    // Earlier argRule succeeded; check if earlier.nextRule() was also attempted and failed
                    DerivationNode nextAttempt = null;
                    if (earlier.nextRule() != null
                            && ci < children.size()
                            && children.get(ci).ruleId() == earlier.nextRule().ruleId()
                            && children.get(ci).startPos() == argAttempt.endPos() + 1) {
                        nextAttempt = children.get(ci++);
                    }
                    // Grammar-agnostic Template-Invariant Frontier elimination:
                    // If `argAttempt` is Template-Invariant inside static segment `argInvSeg` (aligned
                    // with this step's `startAnchor`) AND `argAttempt.endPos()` lies strictly before the
                    // end of `argInvSeg` (so the delimiter char immediately after `argAttempt` is also
                    // static inside `argInvSeg`), then on EVERY possible variable assignment `argAttempt`
                    // consumes the exact same prefix and stops at the exact same static non-EOF character:
                    //   1. If that static char != ' ', Brigadier always rejects the branch immediately.
                    //   2. If that static char == ' ' and `earlier` is a terminal non-redirect branch,
                    //      Brigadier can never reach EOF on this branch.
                    //   3. If that static char == ' ', non-redirect, and `nextAttempt` failed inside the
                    //      exact same static segment `argInvSeg`, `nextAttempt` unconditionally fails too.
                    MemoEntry argEntry = memoTable.get(argAttempt.startPos(), argAttempt.ruleId());
                    int argInvSeg = argEntry != null
                            ? TemplateInvariantFrontier.locateSegment(
                                    argEntry, varStarts, varEnds, segStarts, inputLength)
                            : -1;
                    if (argInvSeg >= 0
                            && startAnchor != null
                            && !startAnchor.isEofPlusOne()
                            && startAnchor.segIdx() == argInvSeg
                            && argAttempt.endPos() >= segStarts[argInvSeg]
                            && argAttempt.endPos() < PosAnchor.segEnd(argInvSeg, varStarts, inputLength)) {
                        char afterChar = expandedText.charAt(argAttempt.endPos());
                        if (afterChar != ' ') {
                            skipGuard = true;
                        } else if (!earlier.isRedirect() && earlier.nextRule() == null) {
                            skipGuard = true;
                        } else if (!earlier.isRedirect() && nextAttempt != null && !nextAttempt.succeeded()) {
                            MemoEntry nextFailEntry = memoTable.get(nextAttempt.startPos(), nextAttempt.ruleId());
                            if (nextFailEntry != null
                                    && TemplateInvariantFrontier.locateSegment(
                                            nextFailEntry, varStarts, varEnds, segStarts, inputLength) == argInvSeg) {
                                skipGuard = true;
                            }
                        }
                    }
                }
                if (!skipGuard) {
                    FirstCharSpaceAnalyzer.SpaceMatchCapability cap =
                            FirstCharSpaceAnalyzer.analyze(earlier.argRule());
                    boolean onlyNeedsCheckIfReachesEof =
                            earlier.nextRule() == null && !earlier.isRedirect() && hasStaticSpaceAfterStart;
                    earlierUsable.add(new EarlierArgGuard(
                            earlier.node(),
                            earlier.argRule(),
                            earlier.nextRule(),
                            earlier.isRedirect(),
                            cap,
                            onlyNeedsCheckIfReachesEof
                    ));
                }
            } else {
                earlierUnusable.add(earlier.node());
            }
        }

        if (ci >= children.size()) {
            return null;
        }
        DerivationNode chosenArgTrace = children.get(ci++);
        if (chosenArgTrace.ruleId() != chosen.argRule().ruleId()
                || chosenArgTrace.startPos() != matchedStart
                || !chosenArgTrace.succeeded()
                || chosenArgTrace.endPos() != matchedEnd) {
            return null;
        }

        nodeCount++;
        if (nodeCount > maxSpineNodes) {
            return null;
        }

        SpineNode argValueNode;
        if (startAnchor != null && argEndAnchor != null) {
            argValueNode = compileNode(chosenArgTrace, false);
            if (argValueNode == null) {
                return null;
            }
        } else {
            // Dynamic cursor-threaded mid-variable argument (e.g. inside `execute $(cond) run ...`)
            MemoEntry argEntry = memoTable.get(matchedStart, chosen.argRule().ruleId());
            if (argEntry == null || !argEntry.succeeded() || !argEntry.pure()) {
                return null;
            }
            nodeCount++;
            holeCount++;
            if (nodeCount > maxSpineNodes) {
                return null;
            }
            argValueNode = new HoleLeaf(chosen.argRule(), startAnchor, argEndAnchor, null, PosAnchor.EMPTY_VARS);
        }

        SpineNode nextNode;
        if (matchedEnd == inputLength) {
            if (ci != children.size() || argNode.getCommand() == null) {
                return null;
            }
            nextNode = null;
        } else {
            // Guard space delimiter between adjacent Brigadier steps: [matchedEnd, matchedEnd + 1) MUST be
            // a static ' ' not bridged/supplied by any non-empty macro variable!
            if (matchedEnd + 1 > inputLength
                    || expandedText.charAt(matchedEnd) != ' '
                    || PosAnchor.touchesAnyNonEmptyVar(matchedEnd, matchedEnd + 1, varStarts, varEnds)) {
                return null;
            }
            if (chosen.nextRule() == null || ci >= children.size()) {
                return null;
            }
            DerivationNode chosenNextTrace = children.get(ci++);
            if (ci != children.size()
                    || chosenNextTrace.ruleId() != chosen.nextRule().ruleId()
                    || !chosenNextTrace.succeeded()
                    || chosenNextTrace.startPos() != matchedEnd + 1) {
                return null;
            }
            nextNode = compileNode(chosenNextTrace, argEndAnchor == null);
            if (nextNode == null) {
                return null;
            }
        }

        int[] mustBeEmptyVars = collectStepMustBeEmptyVars(matchedStart, matchedEnd, argEndAnchor, nextNode);
        if (mustBeEmptyVars == null) {
            return null;
        }

        return new BrigadierArgStep(
                nodeRule,
                argNode,
                tokenTouchesVar,
                earlierUnusable,
                earlierUsable,
                argValueNode,
                nextNode,
                nextNode != null && chosen.isRedirect(),
                startAnchor,
                argEndAnchor,
                mustBeEmptyVars
        );
    }

    // =========================================================================
    // Rule.WrappedTerm Decomposition (with FixedListBinding!)
    // =========================================================================

    private static final class MatchState {
        final List<DerivationNode> children;
        final int ruleEndPos;
        final int ruleExaminedEnd;
        int textPos;
        int childIdx;
        final List<NegativeRuleGuard> preGuards = new ArrayList<>();
        final List<StaticSliceGuard> staticGuards = new ArrayList<>();
        final List<ScopeBinding> bindings = new ArrayList<>();
        final List<SpineNode> ignoredChildren = new ArrayList<>();
        boolean aborted;
        boolean sawCut;
        int failExaminedEnd;

        MatchState(List<DerivationNode> children, int startPos, int ruleEndPos, int ruleExaminedEnd) {
            this.children = children;
            this.textPos = startPos;
            this.ruleEndPos = ruleEndPos;
            this.ruleExaminedEnd = ruleExaminedEnd;
            this.failExaminedEnd = startPos;
        }

        void noteFailExamined(int endExclusive) {
            if (endExclusive > failExaminedEnd) {
                failExaminedEnd = endExclusive;
            }
        }
    }

    private WrappedActionNode compileWrappedTerm(
            Atom<?> ruleName,
            Rule.WrappedTerm<?, ?> wrapped,
            DerivationNode node,
            MemoEntry entry
    ) {
        PosAnchor startAnchor = PosAnchor.anchorStart(
                node.startPos(), node.endPos(), segStarts, varStarts, varEnds, inputLength);
        PosAnchor endAnchor = PosAnchor.anchorEnd(
                node.startPos(), node.endPos(), segStarts, varStarts, varEnds, inputLength);
        if (startAnchor == null || endAnchor == null) {
            return null;
        }

        // For non-simple, non-slice RuleActions that inspect ParseState directly, fall back to HoleLeaf
        // unless action is SimpleRuleAction or SliceRuleAction (pure Scope / Scope+rawSlice).
        Rule.RuleAction<?, ?> action = wrapped.action();
        boolean isSimple = action instanceof Rule.SimpleRuleAction<?, ?>;
        boolean isSlice = action instanceof Rule.SliceRuleAction<?, ?>;
        if (!isSimple && !isSlice) {
            return null;
        }

        nodeCount++;
        if (nodeCount > maxSpineNodes) {
            return null;
        }

        MatchState ms = new MatchState(node.children(), node.startPos(), node.endPos(), entry.maxExaminedExclusive());
        boolean matched = matchTerm(wrapped.child(), ms);
        if (!matched || ms.aborted || ms.textPos != node.endPos() || ms.childIdx != node.children().size()) {
            return null;
        }

        int[] mustBeEmptyVars = PosAnchor.emptyVarsInRange(
                node.startPos(), entry.maxExaminedExclusive(), varStarts, varEnds);

        return new WrappedActionNode(
                ruleName,
                wrapped,
                isSimple,
                ms.preGuards,
                ms.staticGuards,
                ms.bindings,
                ms.ignoredChildren,
                startAnchor,
                endAnchor,
                mustBeEmptyVars
        );
    }

    private boolean matchTerm(Term<?> term, MatchState ms) {
        if (ms.aborted || nodeCount > maxSpineNodes) {
            ms.aborted = true;
            return false;
        }
        if (term instanceof Term.Empty<?>) {
            return true;
        }
        if (term instanceof Term.Cut<?>) {
            ms.sawCut = true;
            return true;
        }
        if (term instanceof Term.Fail<?>) {
            return false;
        }
        if (term instanceof Term.Marker<?, ?> m) {
            ms.bindings.add(new MarkerBinding(m.name(), m.value()));
            return true;
        }
        if (term instanceof Term.Reference<?, ?> ref) {
            return matchReference(ref.rule(), ref.targetName(), ms);
        }
        if (term instanceof Term.Ignore<?> ign) {
            return matchReference(ign.rule(), null, ms);
        }
        if (term instanceof StringTerms.CharacterTerm<?> ct) {
            int pos = ms.textPos;
            if (pos >= inputLength) {
                ms.noteFailExamined(inputLength + 1);
                return false;
            }
            if (expandedText.charAt(pos) != ct.expected()) {
                ms.noteFailExamined(pos + 1);
                return false;
            }
            if (!guardLiteralRange(pos, pos + 1, String.valueOf(ct.expected()), ms)) {
                return false;
            }
            ms.textPos = pos + 1;
            return true;
        }
        if (term instanceof StringTerms.LiteralTerm<?> lt) {
            String lit = lt.literal();
            int pos = ms.textPos;
            int litLen = lit.length();
            for (int i = 0; i < litLen; i++) {
                int idx = pos + i;
                if (idx >= inputLength) {
                    ms.noteFailExamined(inputLength + 1);
                    return false;
                }
                if (expandedText.charAt(idx) != lit.charAt(i)) {
                    ms.noteFailExamined(idx + 1);
                    return false;
                }
            }
            if (litLen > 0 && !guardLiteralRange(pos, pos + litLen, lit, ms)) {
                return false;
            }
            ms.textPos = pos + litLen;
            return true;
        }
        if (term instanceof StringTerms.WordTerm<?> wt) {
            String word = wt.word();
            int pos = ms.textPos;
            int wLen = word.length();
            for (int i = 0; i < wLen; i++) {
                int idx = pos + i;
                if (idx >= inputLength) {
                    ms.noteFailExamined(inputLength + 1);
                    return false;
                }
                if (expandedText.charAt(idx) != word.charAt(i)) {
                    ms.noteFailExamined(idx + 1);
                    return false;
                }
            }
            int end = pos + wLen;
            if (end < inputLength && wt.wordCharPredicate().test(expandedText.charAt(end))) {
                ms.noteFailExamined(end + 1);
                return false;
            }
            int delimEnd = Math.min(inputLength + 1, end + 1);
            if (PosAnchor.touchesAnyNonEmptyVar(pos, Math.min(delimEnd, inputLength), varStarts, varEnds)
                    || (delimEnd == inputLength + 1 && hasNonEmptyVarAfter(end))) {
                ms.aborted = true;
                return false;
            }
            ms.textPos = end;
            return true;
        }
        if (term instanceof StringTerms.CharRangeTerm<?> cr) {
            int pos = ms.textPos;
            if (pos >= inputLength) {
                ms.noteFailExamined(inputLength + 1);
                return false;
            }
            char c = expandedText.charAt(pos);
            if (c < cr.minInclusive() || c > cr.maxInclusive()) {
                ms.noteFailExamined(pos + 1);
                return false;
            }
            if (PosAnchor.touchesAnyNonEmptyVar(pos, pos + 1, varStarts, varEnds)) {
                ms.aborted = true;
                return false;
            }
            ms.textPos = pos + 1;
            return true;
        }
        if (term instanceof StringTerms.WhitespaceTerm<?> ws) {
            int start = ms.textPos;
            int end = start;
            while (end < inputLength && Character.isWhitespace(expandedText.charAt(end))) {
                end++;
            }
            if (end - start < ws.minLength()) {
                ms.noteFailExamined(Math.min(inputLength + 1, end + 1));
                return false;
            }
            // WhitespaceTerm stops by inspecting charAt(end) (or EOF+1).
            if (end > start && PosAnchor.touchesAnyNonEmptyVar(start, end, varStarts, varEnds)) {
                ms.aborted = true;
                return false;
            }
            if (end < inputLength && PosAnchor.touchesAnyNonEmptyVar(end, end + 1, varStarts, varEnds)) {
                // Terminating non-whitespace character sits at the start of a variable slot (e.g. `hp:$(hp)f`).
                // Emit a 2-cycle non-whitespace guard so leading-space injections deopt cleanly!
                PosAnchor anchor = PosAnchor.anchorStart(end, end + 1, segStarts, varStarts, varEnds, inputLength);
                if (anchor == null) {
                    ms.aborted = true;
                    return false;
                }
                ms.staticGuards.add(StaticSliceGuard.notWhitespace(anchor));
            }
            ms.textPos = end;
            return true;
        }
        if (term instanceof StringTerms.SkipWhileTerm<?> sw) {
            int start = ms.textPos;
            int end = start;
            while (end < inputLength && sw.predicate().test(expandedText.charAt(end))) {
                end++;
            }
            if (end - start < sw.minLength()) {
                ms.noteFailExamined(Math.min(inputLength + 1, end + 1));
                return false;
            }
            int stopEnd = Math.min(inputLength, end + 1);
            if (PosAnchor.touchesAnyNonEmptyVar(start, stopEnd, varStarts, varEnds)
                    || (end == inputLength && hasNonEmptyVarAfter(end))) {
                ms.aborted = true;
                return false;
            }
            ms.textPos = end;
            return true;
        }
        if (term instanceof StringTerms.CharsWhileTerm<?> cw) {
            int start = ms.textPos;
            int end = start;
            while (end < inputLength && cw.predicate().test(expandedText.charAt(end))) {
                end++;
            }
            if (end - start < cw.minLength()) {
                ms.noteFailExamined(Math.min(inputLength + 1, end + 1));
                return false;
            }
            int stopEnd = Math.min(inputLength, end + 1);
            if (PosAnchor.touchesAnyNonEmptyVar(start, stopEnd, varStarts, varEnds)
                    || (end == inputLength && hasNonEmptyVarAfter(end))) {
                ms.aborted = true;
                return false;
            }
            ms.bindings.add(new MarkerBinding(cw.target(), expandedText.substring(start, end)));
            ms.textPos = end;
            return true;
        }
        if (term instanceof StringTerms.EofTerm<?>) {
            if (ms.textPos != inputLength) {
                ms.noteFailExamined(ms.textPos + 1);
                return false;
            }
            if (hasNonEmptyVarAfter(ms.textPos)) {
                ms.aborted = true;
                return false;
            }
            return true;
        }
        if (term instanceof Term.PositiveLookahead<?> pl) {
            return matchPositiveLookahead(pl.element(), ms);
        }
        if (term instanceof Term.NegativeLookahead<?> nl) {
            return matchNegativeLookahead(nl.element(), ms);
        }
        if (term instanceof Term.Sequence<?> seq) {
            return matchSequence(seq, ms);
        }
        if (term instanceof Term.Alternative<?> alt) {
            return matchAlternative(alt, ms);
        }
        if (term instanceof Term.OptionalTerm<?> opt) {
            return matchOptional(opt, ms);
        }
        if (term instanceof Term.Repeated<?, ?> rep) {
            return matchRepeated(rep, ms);
        }
        if (term instanceof Term.RepeatedWithSeparator<?, ?> repSep) {
            return matchRepeatedWithSeparator(repSep, ms);
        }
        // Unknown / custom lambda Term -> fail closed to HoleLeaf
        ms.aborted = true;
        return false;
    }

    private boolean matchReference(NamedRule<?, ?> refRule, Atom<?> targetAtomOrNull, MatchState ms) {
        if (ms.childIdx >= ms.children.size()) {
            ms.aborted = true;
            return false;
        }
        DerivationNode child = ms.children.get(ms.childIdx);
        if (child.ruleId() != refRule.ruleId() || child.startPos() != ms.textPos) {
            ms.aborted = true;
            return false;
        }
        ms.childIdx++;
        if (!child.succeeded()) {
            ms.noteFailExamined(child.maxExaminedExclusive());
            return false;
        }
        SpineNode childIr = compileNode(child, false);
        if (childIr == null) {
            ms.aborted = true;
            return false;
        }
        ms.textPos = child.endPos();
        if (targetAtomOrNull != null) {
            ms.bindings.add(new SingleBinding(targetAtomOrNull, childIr));
        } else if (!(childIr instanceof FrozenConst)) {
            ms.ignoredChildren.add(childIr);
        }
        return true;
    }

    private boolean matchPositiveLookahead(Term<?> inner, MatchState ms) {
        int pos = ms.textPos;
        if (inner instanceof StringTerms.CharacterTerm<?> ct) {
            if (pos >= inputLength) {
                ms.noteFailExamined(inputLength + 1);
                return false;
            }
            if (expandedText.charAt(pos) != ct.expected()) {
                ms.noteFailExamined(pos + 1);
                return false;
            }
            return guardLiteralRange(pos, pos + 1, String.valueOf(ct.expected()), ms);
        }
        if (inner instanceof StringTerms.LiteralTerm<?> lt) {
            String lit = lt.literal();
            int len = lit.length();
            for (int i = 0; i < len; i++) {
                int idx = pos + i;
                if (idx >= inputLength) {
                    ms.noteFailExamined(inputLength + 1);
                    return false;
                }
                if (expandedText.charAt(idx) != lit.charAt(i)) {
                    ms.noteFailExamined(idx + 1);
                    return false;
                }
            }
            return len == 0 || guardLiteralRange(pos, pos + len, lit, ms);
        }
        // Sound static boundary check if lookahead sits at end of rule and examined range is strictly static
        if (isStaticBoundaryLookahead(pos, ms)) {
            return true;
        }
        ms.aborted = true;
        return false;
    }

    private boolean matchNegativeLookahead(Term<?> inner, MatchState ms) {
        int pos = ms.textPos;
        // If inner is a simple CharacterTerm / LiteralTerm, check directly
        if (inner instanceof StringTerms.CharacterTerm<?> ct) {
            if (pos < inputLength && expandedText.charAt(pos) == ct.expected()) {
                ms.noteFailExamined(pos + 1);
                return false;
            }
            if (pos < inputLength && PosAnchor.touchesAnyNonEmptyVar(pos, pos + 1, varStarts, varEnds)) {
                ms.aborted = true;
                return false;
            }
            if (pos == inputLength && hasNonEmptyVarAfter(pos)) {
                ms.aborted = true;
                return false;
            }
            return true;
        }
        // For general NegativeLookahead at a static rule boundary (e.g. NbtPath pathBoundary after `.x`):
        // If the rule's own examined tail [pos, ruleExaminedEnd) is strictly inside static template text
        // (no non-empty variable in [pos, ruleExaminedEnd), and empty vars already in mustBeEmptyVars),
        // the Packrat Prefix Determinism Theorem guarantees this lookahead produces the exact same `true`!
        if (isStaticBoundaryLookahead(pos, ms)) {
            return true;
        }
        ms.aborted = true;
        return false;
    }

    private boolean isStaticBoundaryLookahead(int pos, MatchState ms) {
        if (pos != ms.ruleEndPos) {
            return false;
        }
        int exEnd = ms.ruleExaminedEnd;
        if (exEnd <= pos) {
            return !PosAnchor.isStrictlyInsideNonEmptyVar(pos, varStarts, varEnds);
        }
        if (exEnd == inputLength + 1) {
            return !hasNonEmptyVarAfter(pos) && !PosAnchor.isStrictlyInsideNonEmptyVar(pos, varStarts, varEnds);
        }
        return !PosAnchor.touchesAnyNonEmptyVar(pos, exEnd, varStarts, varEnds);
    }

    @SuppressWarnings("unchecked")
    private boolean matchSequence(Term.Sequence<?> seq, MatchState ms) {
        List<Term<?>> elements = (List<Term<?>>) (List<?>) seq.elements();
        for (int i = 0, n = elements.size(); i < n; i++) {
            if (!matchTerm(elements.get(i), ms)) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private boolean matchAlternative(Term.Alternative<?> alt, MatchState ms) {
        List<Term<?>> branches = (List<Term<?>>) (List<?>) alt.elements();
        int snapTextPos = ms.textPos;
        boolean outerSawCut = ms.sawCut;

        for (int i = 0, n = branches.size(); i < n; i++) {
            int snapChildIdx = ms.childIdx;
            int snapPre = ms.preGuards.size();
            int snapStatic = ms.staticGuards.size();
            int snapBind = ms.bindings.size();
            int snapIgn = ms.ignoredChildren.size();
            int snapNodeCount = nodeCount;
            int snapHoleCount = holeCount;
            int snapFrozenCount = frozenCount;
            ms.sawCut = false;
            ms.failExaminedEnd = snapTextPos;

            if (matchTerm(branches.get(i), ms)) {
                ms.sawCut = outerSawCut;
                return true;
            }
            if (ms.aborted) {
                return false;
            }
            boolean branchCut = ms.sawCut;
            int failExEnd = ms.failExaminedEnd;
            int consumedChildren = ms.childIdx - snapChildIdx;

            // Roll back speculative side effects (KEEPING ms.childIdx!)
            ms.textPos = snapTextPos;
            truncate(ms.preGuards, snapPre);
            truncate(ms.staticGuards, snapStatic);
            truncate(ms.bindings, snapBind);
            truncate(ms.ignoredChildren, snapIgn);
            nodeCount = snapNodeCount;
            holeCount = snapHoleCount;
            frozenCount = snapFrozenCount;

            if (branchCut) {
                // Cut prevents trying any later alternative.
                ms.sawCut = outerSawCut;
                return false;
            }

            if (!recordFailedBranchGuard(snapTextPos, snapChildIdx, consumedChildren, failExEnd, ms)) {
                ms.aborted = true;
                return false;
            }
        }

        ms.sawCut = outerSawCut;
        return false;
    }

    private boolean matchOptional(Term.OptionalTerm<?> opt, MatchState ms) {
        int snapTextPos = ms.textPos;
        int snapChildIdx = ms.childIdx;
        int snapPre = ms.preGuards.size();
        int snapStatic = ms.staticGuards.size();
        int snapBind = ms.bindings.size();
        int snapIgn = ms.ignoredChildren.size();
        int snapNodeCount = nodeCount;
        int snapHoleCount = holeCount;
        int snapFrozenCount = frozenCount;
        boolean outerSawCut = ms.sawCut;
        ms.sawCut = false;
        ms.failExaminedEnd = snapTextPos;

        if (matchTerm(opt.element(), ms)) {
            ms.sawCut = outerSawCut;
            return true;
        }
        if (ms.aborted) {
            return false;
        }
        boolean innerCut = ms.sawCut;
        int failExEnd = ms.failExaminedEnd;
        int consumedChildren = ms.childIdx - snapChildIdx;

        ms.textPos = snapTextPos;
        truncate(ms.preGuards, snapPre);
        truncate(ms.staticGuards, snapStatic);
        truncate(ms.bindings, snapBind);
        truncate(ms.ignoredChildren, snapIgn);
        nodeCount = snapNodeCount;
        holeCount = snapHoleCount;
        frozenCount = snapFrozenCount;
        ms.sawCut = outerSawCut;

        if (innerCut) {
            return false;
        }
        if (!recordFailedBranchGuard(snapTextPos, snapChildIdx, consumedChildren, failExEnd, ms)) {
            ms.aborted = true;
            return false;
        }
        return true;
    }

    /**
     * Verifies and records the guard required so a failed earlier alternative or optional branch
     * continues to fail on future expansions. Returns {@code false} if sound guarding requires
     * falling back to {@link HoleLeaf}.
     */
    private boolean recordFailedBranchGuard(
            int branchStartPos,
            int snapChildIdx,
            int consumedChildren,
            int failExEnd,
            MatchState ms
    ) {
        if (consumedChildren == 0) {
            // Pure terminal failure (e.g. CharacterTerm / LiteralTerm / EofTerm / PositiveLookahead)
            int limit = Math.min(failExEnd, inputLength);
            if (PosAnchor.touchesAnyNonEmptyVar(branchStartPos, limit, varStarts, varEnds)) {
                return false;
            }
            if (failExEnd == inputLength + 1 && hasNonEmptyVarAfter(branchStartPos)) {
                return false;
            }
            return true;
        }
        if (consumedChildren == 1) {
            DerivationNode failedChild = ms.children.get(snapChildIdx);
            if (failedChild.succeeded() || failedChild.startPos() != branchStartPos) {
                return false;
            }
            MemoEntry failEntry = memoTable.get(failedChild.startPos(), failedChild.ruleId());
            if (failEntry != null
                    && TemplateInvariantFrontier.locateSegment(
                            failEntry, varStarts, varEnds, segStarts, inputLength) >= 0) {
                return true;
            }
            PosAnchor anchor = PosAnchor.anchorStart(
                    branchStartPos, branchStartPos + 1, segStarts, varStarts, varEnds, inputLength);
            if (anchor == null) {
                return false;
            }
            ms.preGuards.add(new NegativeRuleGuard(grammar.rules().ruleById(failedChild.ruleId()), anchor));
            return true;
        }
        return false;
    }

    private boolean matchRepeated(Term.Repeated<?, ?> rep, MatchState ms) {
        NamedRule<?, ?> elemRule = rep.element();
        List<DerivationNode> elemTraces = new ArrayList<>();

        while (ms.childIdx < ms.children.size()) {
            DerivationNode next = ms.children.get(ms.childIdx);
            if (next.ruleId() != elemRule.ruleId() || next.startPos() != ms.textPos) {
                break;
            }
            ms.childIdx++;
            if (!next.succeeded()) {
                // Terminating failed probe of `element`
                if (!guardTerminationFailure(next, ms)) {
                    ms.aborted = true;
                    return false;
                }
                break;
            }
            elemTraces.add(next);
            int prevPos = ms.textPos;
            ms.textPos = next.endPos();
            if (ms.textPos == prevPos) {
                // Zero-width element terminates Repeated loop without a failing probe
                break;
            }
        }

        if (elemTraces.size() < rep.minRepetitions()) {
            return false;
        }
        return buildListBinding(rep.listName(), elemTraces, ms);
    }

    private boolean matchRepeatedWithSeparator(Term.RepeatedWithSeparator<?, ?> repSep, MatchState ms) {
        NamedRule<?, ?> elemRule = repSep.element();
        Term<?> separator = repSep.separator();
        List<DerivationNode> elemTraces = new ArrayList<>();

        if (ms.childIdx >= ms.children.size()) {
            ms.aborted = true;
            return false;
        }
        DerivationNode first = ms.children.get(ms.childIdx);
        if (first.ruleId() != elemRule.ruleId() || first.startPos() != ms.textPos) {
            ms.aborted = true;
            return false;
        }
        ms.childIdx++;
        if (!first.succeeded()) {
            if (repSep.minRepetitions() > 0) {
                ms.noteFailExamined(first.maxExaminedExclusive());
                return false;
            }
            if (!guardTerminationFailure(first, ms)) {
                ms.aborted = true;
                return false;
            }
            ms.bindings.add(new MarkerBinding(repSep.listName(), List.of()));
            return true;
        }

        elemTraces.add(first);
        ms.textPos = first.endPos();

        while (true) {
            int afterElemPos = ms.textPos;
            int snapChildIdx = ms.childIdx;
            int snapPre = ms.preGuards.size();
            int snapStatic = ms.staticGuards.size();
            int snapBind = ms.bindings.size();
            int snapIgn = ms.ignoredChildren.size();
            int snapNodeCount = nodeCount;
            int snapHoleCount = holeCount;
            int snapFrozenCount = frozenCount;
            boolean outerCut = ms.sawCut;
            ms.sawCut = false;
            ms.failExaminedEnd = afterElemPos;

            boolean sepMatched = matchTerm(separator, ms);
            boolean sepCut = ms.sawCut;
            int sepFailEx = ms.failExaminedEnd;
            int sepChildren = ms.childIdx - snapChildIdx;
            ms.sawCut = outerCut;

            if (ms.aborted) {
                return false;
            }
            if (!sepMatched) {
                // Roll back separator side effects; keep childIdx
                ms.textPos = afterElemPos;
                truncate(ms.preGuards, snapPre);
                truncate(ms.staticGuards, snapStatic);
                truncate(ms.bindings, snapBind);
                truncate(ms.ignoredChildren, snapIgn);
                nodeCount = snapNodeCount;
                holeCount = snapHoleCount;
                frozenCount = snapFrozenCount;
                if (sepCut) {
                    return false;
                }
                if (!recordFailedBranchGuard(afterElemPos, snapChildIdx, sepChildren, sepFailEx, ms)) {
                    ms.aborted = true;
                    return false;
                }
                break;
            }

            // Separator bindings are discarded in Term.RepeatedWithSeparator (popped frame),
            // while separator static guards/preGuards remain required!
            truncate(ms.bindings, snapBind);

            int afterSepPos = ms.textPos;
            if (ms.childIdx >= ms.children.size()) {
                ms.aborted = true;
                return false;
            }
            DerivationNode next = ms.children.get(ms.childIdx);
            if (next.ruleId() != elemRule.ruleId() || next.startPos() != afterSepPos) {
                ms.aborted = true;
                return false;
            }
            ms.childIdx++;
            if (!next.succeeded()) {
                if (!repSep.allowTrailingSeparator()) {
                    // Rare trailing-separator rollback case -> fall back cleanly to HoleLeaf
                    ms.aborted = true;
                    return false;
                }
                if (!guardTerminationFailure(next, ms)) {
                    ms.aborted = true;
                    return false;
                }
                ms.textPos = afterSepPos;
                break;
            }

            elemTraces.add(next);
            ms.textPos = next.endPos();
            if (ms.textPos == afterElemPos) {
                break;
            }
        }

        if (elemTraces.size() < repSep.minRepetitions()) {
            return false;
        }
        return buildListBinding(repSep.listName(), elemTraces, ms);
    }

    private boolean guardTerminationFailure(DerivationNode failedElem, MatchState ms) {
        MemoEntry failEntry = memoTable.get(failedElem.startPos(), failedElem.ruleId());
        if (failEntry != null
                && TemplateInvariantFrontier.locateSegment(
                        failEntry, varStarts, varEnds, segStarts, inputLength) >= 0) {
            return true;
        }
        PosAnchor anchor = PosAnchor.anchorStart(
                failedElem.startPos(), failedElem.startPos() + 1, segStarts, varStarts, varEnds, inputLength);
        if (anchor == null) {
            return false;
        }
        ms.preGuards.add(new NegativeRuleGuard(grammar.rules().ruleById(failedElem.ruleId()), anchor));
        return true;
    }

    private boolean buildListBinding(Atom<?> listAtom, List<DerivationNode> elemTraces, MatchState ms) {
        int n = elemTraces.size();
        if (n == 0) {
            ms.bindings.add(new MarkerBinding(listAtom, List.of()));
            return true;
        }

        // First classify frozen vs dynamic elements so a 50-key SNBT compound doesn't blow the node budget
        // on its 50 frozen entries (each frozen entry goes straight into frozenTemplateArray!).
        Object[] templateArr = new Object[n];
        int[] dynIndicesBuf = new int[n];
        List<SpineNode> dynNodes = new ArrayList<>();
        int dynCount = 0;
        int frozenElemCount = 0;

        for (int i = 0; i < n; i++) {
            DerivationNode elem = elemTraces.get(i);
            MemoEntry entry = memoTable.get(elem.startPos(), elem.ruleId());
            if (entry == null || !entry.succeeded() || !entry.pure()) {
                ms.aborted = true;
                return false;
            }
            int invSeg = TemplateInvariantFrontier.locateSegment(entry, varStarts, varEnds, segStarts, inputLength);
            if (invSeg >= 0) {
                templateArr[i] = entry.value();
                frozenElemCount++;
                frozenCount++;
            } else {
                SpineNode dynNode = compileNode(elem, false);
                if (dynNode == null) {
                    ms.aborted = true;
                    return false;
                }
                templateArr[i] = null;
                dynIndicesBuf[dynCount++] = i;
                dynNodes.add(dynNode);
            }
        }

        if (dynCount == 0) {
            ms.bindings.add(new MarkerBinding(listAtom, List.of(templateArr)));
            return true;
        }

        // Allow up to 16 all-dynamic entries (e.g. SNBT compounds with all-dynamic direct-unbox fields
        // like `{Pos:[...],Motion:[...],Rotation:[...],Health:...,Tags:[...]}`), bounded by maxSpineNodes.
        if (frozenElemCount == 0 && n > 16) {
            ms.aborted = true;
            return false;
        }

        int[] dynIndices = new int[dynCount];
        System.arraycopy(dynIndicesBuf, 0, dynIndices, 0, dynCount);
        ms.bindings.add(new FixedListBinding(listAtom, templateArr, dynIndices, dynNodes));
        return true;
    }

    // =========================================================================
    // HoleLeaf Construction & Anchor Utilities
    // =========================================================================

    private HoleLeaf buildHoleLeaf(NamedRule<?, ?> namedRule, DerivationNode node, MemoEntry entry) {
        PosAnchor startAnchor = PosAnchor.anchorStart(
                node.startPos(), node.endPos(), segStarts, varStarts, varEnds, inputLength);
        PosAnchor endAnchor = PosAnchor.anchorEnd(
                node.startPos(), node.endPos(), segStarts, varStarts, varEnds, inputLength);
        if (startAnchor == null || endAnchor == null) {
            return null;
        }
        PosAnchor maxLookaheadAnchor = PosAnchor.anchorLookahead(
                endAnchor, node.endPos(), entry.maxExaminedExclusive(), segStarts, varStarts, varEnds, inputLength);
        if (maxLookaheadAnchor == null) {
            return null;
        }
        int[] mustBeEmptyVars = PosAnchor.emptyVarsInRange(
                node.startPos(), entry.maxExaminedExclusive(), varStarts, varEnds);
        nodeCount++;
        holeCount++;
        if (nodeCount > maxSpineNodes) {
            return null;
        }
        return new HoleLeaf(namedRule, startAnchor, endAnchor, maxLookaheadAnchor, mustBeEmptyVars);
    }

    private boolean guardLiteralRange(int start, int end, String expected, MatchState ms) {
        if (!PosAnchor.touchesAnyNonEmptyVar(start, end, varStarts, varEnds)) {
            return true;
        }
        PosAnchor anchor = PosAnchor.anchorStart(start, end, segStarts, varStarts, varEnds, inputLength);
        if (anchor == null) {
            ms.aborted = true;
            return false;
        }
        ms.staticGuards.add(new StaticSliceGuard(anchor, expected));
        return true;
    }

    private boolean hasNonEmptyVarAfter(int pos) {
        for (int j = 0; j < varStarts.length; j++) {
            if (varStarts[j] < varEnds[j] && varEnds[j] > pos) {
                return true;
            }
        }
        return false;
    }

    private boolean hasStaticSpaceAfter(int matchedStart, PosAnchor startAnchor) {
        int segCount = segStarts.length;
        int firstSeg;
        int firstOffset;
        if (startAnchor != null && !startAnchor.isEofPlusOne()) {
            firstSeg = startAnchor.segIdx();
            firstOffset = startAnchor.localOffset();
        } else {
            int varIdx = PosAnchor.enclosingNonEmptyVar(matchedStart, varStarts, varEnds);
            if (varIdx < 0) {
                return false;
            }
            firstSeg = varIdx + 1;
            firstOffset = 0;
        }
        for (int s = firstSeg; s < segCount; s++) {
            int from = segStarts[s] + (s == firstSeg ? firstOffset : 0);
            int to = PosAnchor.segEnd(s, varStarts, inputLength);
            for (int p = from; p < to; p++) {
                if (expandedText.charAt(p) == ' ') {
                    return true;
                }
            }
        }
        return false;
    }

    private int[] collectStepMustBeEmptyVars(
            int matchedStart,
            int matchedEnd,
            PosAnchor endAnchor,
            SpineNode nextNode
    ) {
        if (nextNode == null) {
            return PosAnchor.emptyVarsInRange(matchedStart, inputLength + 1, varStarts, varEnds);
        }
        int[] base = PosAnchor.emptyVarsInRange(
                matchedStart, Math.min(inputLength + 1, matchedEnd + 1), varStarts, varEnds);
        PosAnchor nextStart = startAnchorOf(nextNode);
        if (endAnchor == null || nextStart == null
                || endAnchor.isEofPlusOne() || nextStart.isEofPlusOne()
                || nextStart.segIdx() <= endAnchor.segIdx()) {
            return base;
        }
        int lo = endAnchor.segIdx();
        int hi = nextStart.segIdx();
        int extraCount = 0;
        for (int j = lo; j < hi; j++) {
            if (varStarts[j] < varEnds[j]) {
                return null;
            }
            if (!containsVar(base, j)) {
                extraCount++;
            }
        }
        if (extraCount == 0) {
            return base;
        }
        int[] merged = Arrays.copyOf(base, base.length + extraCount);
        int idx = base.length;
        for (int j = lo; j < hi; j++) {
            if (!containsVar(base, j)) {
                merged[idx++] = j;
            }
        }
        Arrays.sort(merged);
        return merged;
    }

    private static boolean containsVar(int[] arr, int v) {
        for (int x : arr) {
            if (x == v) {
                return true;
            }
        }
        return false;
    }

    private static PosAnchor startAnchorOf(SpineNode node) {
        return switch (node) {
            case FrozenConst fc -> fc.startAnchor();
            case HoleLeaf hl -> hl.startAnchor();
            case WrappedActionNode wa -> wa.startAnchor();
            case BrigadierLiteralStep bl -> bl.startAnchor();
            case BrigadierArgStep ba -> ba.startAnchor();
        };
    }

    private static <E> void truncate(List<E> list, int targetSize) {
        for (int i = list.size() - 1; i >= targetSize; i--) {
            list.remove(i);
        }
    }
}
