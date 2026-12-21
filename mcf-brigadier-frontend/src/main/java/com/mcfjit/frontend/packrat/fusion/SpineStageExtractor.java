package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedArg;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode;
import com.mcfjit.frontend.packrat.brigadier.RelativeStage;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.EntitySelectorPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.frontend.packrat.grammar.ScalarPackratGrammars;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer;
import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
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
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.RotExpr;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.ValueType;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.RedirectModifier;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.BoolArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.FloatArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.LongArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.context.ParsedCommandNode;
import com.mojang.brigadier.context.StringRange;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Extracts a partially-static {@link SpineStageView} sequence + hoisted {@link SpineGuardSpec.LineGuardPlan}
 * from any stabilized Brigadier {@link SpinePlan}.
 * <p>
 * Handles:
 * <ul>
 *   <li>Static {@link FrozenConst} arguments &amp; entire template-invariant {@link ParsedChainResult} tails
 *       (both same-stage and cross-redirect!).</li>
 *   <li>Direct scalar / string / entity-target / score-holder {@link HoleLeaf} arguments.</li>
 *   <li>Partially-static {@link WrappedActionNode} composites:
 *       <ul>
 *         <li>{@code CoordsPackratGrammar.VEC3} / {@code ROTATION} (both prefixed {@code ~$(dx)} and
 *             Phase-1-guarded unprefixed {@code $(x)}!)</li>
 *         <li>{@code SnbtPackratGrammar.SNBT_COMPOUND} / {@code SNBT_LIST} / {@code SNBT_VALUE}
 *             including {@link FixedListBinding} 50-key partial compounds → {@link NbtValueExpr.MacroTemplateCompound}!</li>
 *       </ul>
 *   </li>
 *   <li>Sound hoisting of EVERY guard ({@code mustBeEmptyVars}, {@code literalTouchesVar},
 *       {@code StaticSliceGuard}, {@code NegativeRuleGuard}, {@code EarlierArgGuard}, sibling literal
 *       exclusion, and {@code canUse(source)} permission checks) into Phase 1.</li>
 * </ul>
 */
public final class SpineStageExtractor {

    /** Extraction output ready for {@code BrigadierToIrLifter.liftSpinePlan} and {@code FusedMacroGuardCompiler}. */
    public record ExtractedSpine<S>(
            List<SpineStageView<S>> stages,
            SpineGuardSpec.LineGuardPlan guardPlan,
            StringTemplateParser.ParsedTemplate template,
            String sampleExpandedInput
    ) {
        public ExtractedSpine {
            stages = List.copyOf(Objects.requireNonNull(stages, "stages"));
            Objects.requireNonNull(guardPlan, "guardPlan");
            Objects.requireNonNull(template, "template");
            Objects.requireNonNull(sampleExpandedInput, "sampleExpandedInput");
        }
    }

    private SpineStageExtractor() {
    }

    /**
     * Extracts stages, dynamic holes, and hoisted Phase-1 guards from {@code plan}.
     * Returns {@code null} if {@code plan} contains unanchored mid-variable nodes or an unsupported
     * dynamic structure (caller cleanly stays on Tier 3 ASM Spine).
     */
    public static <S> ExtractedSpine<S> extract(
            SpinePlan plan,
            StringTemplateParser.ParsedTemplate template,
            TemplateEditBuilder.ExpansionResult sampleExpansion,
            McArgUnpacker unpacker,
            S sampleSource
    ) {
        return extract(plan, template, sampleExpansion, unpacker, sampleSource, 0);
    }

    /**
     * Extracts stages, dynamic holes (numbered starting from {@code holeIndexOffset} for multi-line
     * atomic functions), and hoisted Phase-1 guards from {@code plan}.
     */
    public static <S> ExtractedSpine<S> extract(
            SpinePlan plan,
            StringTemplateParser.ParsedTemplate template,
            TemplateEditBuilder.ExpansionResult sampleExpansion,
            McArgUnpacker unpacker,
            S sampleSource,
            int holeIndexOffset
    ) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(template, "template");
        Objects.requireNonNull(sampleExpansion, "sampleExpansion");
        Objects.requireNonNull(unpacker, "unpacker");
        if (holeIndexOffset < 0) {
            throw new IllegalArgumentException("holeIndexOffset must be >= 0, got " + holeIndexOffset);
        }

        Extractor<S> ex = new Extractor<>(plan, template, sampleExpansion, unpacker, sampleSource, holeIndexOffset);
        return ex.run();
    }

    private static final class Extractor<S> {

        private final SpinePlan plan;
        private final StringTemplateParser.ParsedTemplate template;
        private final TemplateEditBuilder.ExpansionResult sample;
        private final McArgUnpacker unpacker;
        private final S sampleSource;
        private final String sampleText;
        private final int sampleLen;
        private final int[] segStarts;
        private final int[] varStarts;
        private final int[] varEnds;
        private final List<String> templateSegments;
        private final List<String> templateVars;

        private final List<SpineStageView<S>> stages = new ArrayList<>();
        private final List<SpineGuardSpec.Guard> guards = new ArrayList<>();
        private final List<SpineHoleSpec> holes = new ArrayList<>();
        private final Set<CommandNode<?>> seenPermNodes = new LinkedHashSet<>();

        private final int holeIndexOffset;
        private StageAcc<S> currentStage = new StageAcc<>();
        private PosAnchor lastEndAnchor;
        private boolean zeroStringifySafe = true;
        private boolean failed = false;

        Extractor(
                SpinePlan plan,
                StringTemplateParser.ParsedTemplate template,
                TemplateEditBuilder.ExpansionResult sample,
                McArgUnpacker unpacker,
                S sampleSource,
                int holeIndexOffset
        ) {
            this.plan = plan;
            this.template = template;
            this.sample = sample;
            this.unpacker = unpacker;
            this.sampleSource = sampleSource;
            this.holeIndexOffset = holeIndexOffset;
            this.sampleText = sample.expandedText();
            this.sampleLen = sampleText.length();
            this.segStarts = sample.segStarts();
            this.varStarts = sample.varStarts();
            this.varEnds = sample.varEnds();
            this.templateSegments = template.segments();
            this.templateVars = template.variables();
        }

        ExtractedSpine<S> run() {
            walkCommandNode(plan.root(), false);
            if (failed) {
                return null;
            }
            if (!currentStage.nodes.isEmpty()) {
                stages.add(currentStage.build(sampleText, null));
            }
            if (stages.isEmpty()) {
                return null;
            }
            // Verify zero-stringify eligibility against all holes & guards
            if (zeroStringifySafe) {
                for (SpineHoleSpec h : holes) {
                    if (!h.supportsDirectUnbox()) {
                        zeroStringifySafe = false;
                        break;
                    }
                }
            }
            SpineGuardSpec.LineGuardPlan guardPlan = new SpineGuardSpec.LineGuardPlan(
                    guards,
                    holes,
                    lastEndAnchor,
                    plan.requireFullConsumption(),
                    zeroStringifySafe
            );
            return new ExtractedSpine<>(stages, guardPlan, template, sampleText);
        }

        @SuppressWarnings("unchecked")
        private void walkCommandNode(SpineNode node, boolean startsNewStage) {
            if (failed || node == null) {
                failed = true;
                return;
            }
            if (startsNewStage && !currentStage.nodes.isEmpty()) {
                stages.add(currentStage.build(sampleText, null));
                currentStage = new StageAcc<>();
            }

            if (node instanceof FrozenConst fc) {
                if (!(fc.value() instanceof ParsedChainResult<?> rawChain)) {
                    failed = true;
                    return;
                }
                ParsedChainResult<S> frozenChain = (ParsedChainResult<S>) rawChain;
                int baseStart = fc.startAnchor().resolve(segStarts, sampleLen);
                lastEndAnchor = fc.endAnchor();
                appendFrozenChain(frozenChain, baseStart, startsNewStage || currentStage.nodes.isEmpty());
                return;
            }

            if (node instanceof BrigadierLiteralStep bl) {
                if (bl.startAnchor() == null || bl.endAnchor() == null) {
                    // Mid-variable dynamic cursor step: keep on Tier 3 ASM Spine
                    failed = true;
                    return;
                }
                addEmptyVarsGuard(bl.mustBeEmptyVars());
                addPermissionGuard(bl.litNode());

                if (bl.literalTouchesVar()) {
                    int exactVar = findExactVarSlot(bl.startAnchor(), bl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    LocalSpanSpec litSpan = LocalSpanSpec.tryCreate(template, bl.startAnchor(), bl.endAnchor());
                    boolean delimited = litSpan != null
                            && (litSpan.suffixEndsAtEof()
                                    || (!litSpan.staticSuffix().isEmpty() && litSpan.staticSuffix().charAt(0) == ' '));
                    LocalSpanSpec usableSpan = delimited ? litSpan : null;
                    int usableExactVar = delimited ? exactVar : -1;
                    guards.add(new SpineGuardSpec.LiteralWordGuard(
                            bl.expectedLiteral(),
                            bl.startAnchor(),
                            bl.endAnchor(),
                            usableExactVar,
                            usableExactVar >= 0 ? exactVarName : null,
                            usableSpan
                    ));
                    if (usableExactVar < 0 && usableSpan == null) {
                        zeroStringifySafe = false;
                    }
                }

                int s = bl.startAnchor().resolve(segStarts, sampleLen);
                int e = bl.endAnchor().resolve(segStarts, sampleLen);
                CommandNode<S> litCmdNode = (CommandNode<S>) bl.litNode();
                currentStage.setRootNodeIfAbsent((CommandNode<S>) bl.nodeRule().parentNode());
                currentStage.addNode(new ParsedCommandNode<>(litCmdNode, new StringRange(s, e)));
                lastEndAnchor = bl.endAnchor();

                if (bl.nextNode() != null) {
                    if (bl.isRedirect()) {
                        currentStage.setTerminalMetadata(litCmdNode);
                    }
                    walkCommandNode(bl.nextNode(), bl.isRedirect());
                } else {
                    if (bl.litNode().getCommand() == null) {
                        failed = true;
                        return;
                    }
                    currentStage.setTerminalMetadata(litCmdNode);
                }
                return;
            }

            if (node instanceof BrigadierArgStep ba) {
                if (ba.startAnchor() == null || ba.argEndAnchor() == null) {
                    // Mid-variable dynamic cursor arg: keep on Tier 3 ASM Spine
                    failed = true;
                    return;
                }
                addEmptyVarsGuard(ba.mustBeEmptyVars());

                // Sibling literal precedence guard
                Map<String, ?> litBranches = ba.nodeRule().literalBranches();
                if (ba.tokenTouchesVar() && !litBranches.isEmpty()) {
                    boolean staticallyDisjoint = isSiblingLiteralStaticallyDisjoint(ba.startAnchor(), litBranches);
                    if (!staticallyDisjoint) {
                        int exactVar = findExactVarSlot(ba.startAnchor(), ba.argEndAnchor());
                        if (exactVar < 0) {
                            exactVar = findSpaceOrEofDelimitedVarStart(ba.startAnchor());
                        }
                        String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                        LocalSpanSpec wordSpan = exactVar >= 0
                                ? null
                                : LocalSpanSpec.tryCreateWordWindow(template, ba.startAnchor());
                        guards.add(new SpineGuardSpec.SiblingLiteralExclusionGuard(
                                ba.startAnchor(),
                                litBranches,
                                exactVar,
                                exactVarName,
                                wordSpan
                        ));
                        if (exactVar < 0 && wordSpan == null) {
                            zeroStringifySafe = false;
                        }
                    }
                }

                for (ArgumentCommandNode<?, ?> unusable : ba.earlierUnusableNodes()) {
                    guards.add(new SpineGuardSpec.EarlierUnusableArgGuard(unusable));
                }
                for (EarlierArgGuard eag : ba.earlierUsableGuards()) {
                    if (eag.onlyNeedsCheckIfReachesEof()
                            && eag.spaceCap() instanceof FirstCharSpaceAnalyzer.NeverContainsSpace) {
                        continue;
                    }
                    LocalSpanSpec localSpan = LocalSpanSpec.tryCreate(template, ba.startAnchor(), ba.argEndAnchor());
                    if (localSpan == null) {
                        localSpan = LocalSpanSpec.tryCreateGuardWindow(template, ba.startAnchor());
                    }
                    guards.add(new SpineGuardSpec.EarlierUsableArgGuard(
                            eag, ba.startAnchor(), ba.argEndAnchor(), localSpan));
                    if (localSpan == null) {
                        zeroStringifySafe = false;
                    }
                }

                addPermissionGuard(ba.argNode());

                int s = ba.startAnchor().resolve(segStarts, sampleLen);
                int e = ba.argEndAnchor().resolve(segStarts, sampleLen);
                ArgumentCommandNode<S, ?> argNode = (ArgumentCommandNode<S, ?>) ba.argNode();
                currentStage.setRootNodeIfAbsent((CommandNode<S>) ba.nodeRule().parentNode());
                currentStage.addNode(new ParsedCommandNode<>(argNode, new StringRange(s, e)));

                if (!bindArgumentNode(argNode, ba.argValueNode(), s, e)) {
                    failed = true;
                    return;
                }
                lastEndAnchor = ba.argEndAnchor();

                if (ba.nextNode() != null) {
                    if (ba.isRedirect()) {
                        currentStage.setTerminalMetadata(argNode);
                    }
                    walkCommandNode(ba.nextNode(), ba.isRedirect());
                } else {
                    if (ba.argNode().getCommand() == null) {
                        failed = true;
                        return;
                    }
                    currentStage.setTerminalMetadata(argNode);
                }
                return;
            }

            failed = true;
        }

        @SuppressWarnings("unchecked")
        private void appendFrozenChain(
                ParsedChainResult<S> frozenChain,
                int baseStart,
                boolean stageIsFresh
        ) {
            int curOffset = baseStart;
            ParsedChainResult<S> cur = frozenChain;
            boolean first = true;
            while (cur != null) {
                RelativeStage<S> rs = cur.head();
                if (!first || (stageIsFresh && !currentStage.nodes.isEmpty())) {
                    stages.add(currentStage.build(sampleText, null));
                    currentStage = new StageAcc<>();
                }
                currentStage.setRootNodeIfAbsent(rs.rootNode());
                for (RelativeParsedNode<S> rn : rs.nodes()) {
                    addPermissionGuard(rn.node());
                    currentStage.addNode(new ParsedCommandNode<>(
                            rn.node(),
                            new StringRange(curOffset + rn.relStart(), curOffset + rn.relEnd())
                    ));
                }
                for (RelativeParsedArg<S> ra : rs.args()) {
                    Object val = ra.value();
                    currentStage.staticArgs.put(
                            ra.name(), val != null ? val : OpaqueArgumentRule.NULL_PARSED_VALUE);
                }
                currentStage.setTerminalMetadata(rs.command(), rs.modifier(), rs.forks());

                boolean isTerminal = !cur.hasTail();
                if (isTerminal && stageIsFresh && first) {
                    // Entire leaf stage is template-invariant -> materialize a pre-parsed leaf CommandContext
                    // so even non-hot/modded leaf commands inside a structural `execute` can run as VANILLA_ACTION!
                    ContextChain<S> mat = cur.materialize(sampleSource, sampleText.substring(curOffset));
                    CommandContext<S> leafCtx = mat != null ? mat.getTopContext() : null;
                    stages.add(currentStage.build(sampleText, leafCtx));
                    currentStage = new StageAcc<>();
                } else if (isTerminal && !first) {
                    ContextChain<S> mat = cur.materialize(sampleSource, sampleText.substring(curOffset));
                    CommandContext<S> leafCtx = mat != null ? mat.getTopContext() : null;
                    stages.add(currentStage.build(sampleText, leafCtx));
                    currentStage = new StageAcc<>();
                }

                curOffset += cur.nextStageRelativeOffset();
                cur = cur.tail();
                first = false;
            }
        }

        // ---- Partially-Static Argument Classification & Decomposition ----

        private boolean bindArgumentNode(
                ArgumentCommandNode<S, ?> argNode,
                SpineNode argValueNode,
                int argStart,
                int argEnd
        ) {
            String argName = argNode.getName();

            // 1. Static template-invariant argument -> zero runtime cost!
            if (argValueNode instanceof FrozenConst fc) {
                Object val = fc.value();
                currentStage.staticArgs.put(
                        argName, val != null ? val : OpaqueArgumentRule.NULL_PARSED_VALUE);
                return true;
            }

            ArgumentType<?> rawType = argNode.getType();
            ArgumentType<?> unwrapped = unpacker.unwrapBrigadierArgumentType(rawType);
            if (unwrapped == null) {
                unwrapped = rawType;
            }
            ArgSpanKind spanKind = unpacker.classifyArgumentType(rawType);

            // 2. Partially-static WrappedActionNode composite (Coords, Rotation, SNBT)
            if (argValueNode instanceof WrappedActionNode wa) {
                if (tryBindPartialComposite(argName, rawType, spanKind, wa, argStart, argEnd)) {
                    return true;
                }
                // If it's a compound/NBT wrapped action that didn't decompose cleanly, fall back to whole-hole NBT
                if (spanKind == ArgSpanKind.COMPOUND_OR_NBT) {
                    return bindWholeNbtHole(argName, rawType, wa, argStart, argEnd);
                }
                // For entity selector / score holder wrapped nodes (e.g. `@e[tag=$(t)]`), pass validated text hole
                if (spanKind == ArgSpanKind.ENTITY_SELECTOR) {
                    return bindTextTargetHole(argName, argNode, wa, argStart, argEnd);
                }
                // Universal type-erased fallback: ANY anchored WrappedActionNode (mc:identifier,
                // mc:int_range, mc:column_pos, mc:vec2, mc:swizzle, or custom Packrat rule)!
                return bindParsedValueHole(argName, wa, argStart, argEnd);
            }

            // 3. Atomic HoleLeaf argument
            if (argValueNode instanceof HoleLeaf hl) {
                return bindHoleLeafArg(argName, rawType, unwrapped, spanKind, hl, argStart, argEnd);
            }

            return false;
        }

        private boolean bindHoleLeafArg(
                String argName,
                ArgumentType<?> rawType,
                ArgumentType<?> unwrapped,
                ArgSpanKind spanKind,
                HoleLeaf hl,
                int argStart,
                int argEnd
        ) {
            if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                return false;
            }
            addEmptyVarsGuard(hl.mustBeEmptyVars());

            int exactVar = findExactVarSlot(hl.startAnchor(), hl.endAnchor());
            String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
            StringRange sampleRange = new StringRange(argStart, argEnd);

            if (unwrapped instanceof IntegerArgumentType it) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                        it.getMinimum(), it.getMaximum(), 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(argName, sampleRange, hole.holeIndex()));
                return true;
            }
            if (unwrapped instanceof LongArgumentType lt) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.LONG, hl, exactVar, exactVarName, '\0',
                        lt.getMinimum(), lt.getMaximum(), 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(argName, sampleRange, hole.holeIndex()));
                return true;
            }
            if (unwrapped instanceof DoubleArgumentType dt) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.DOUBLE, hl, exactVar, exactVarName, '\0',
                        0L, 0L, dt.getMinimum(), dt.getMaximum(),
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(argName, sampleRange, hole.holeIndex()));
                return true;
            }
            if (unwrapped instanceof FloatArgumentType ft) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.FLOAT, hl, exactVar, exactVarName, '\0',
                        0L, 0L, ft.getMinimum(), ft.getMaximum(),
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(argName, sampleRange, hole.holeIndex()));
                return true;
            }
            if (unwrapped instanceof BoolArgumentType) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.BOOL, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(argName, sampleRange, hole.holeIndex()));
                return true;
            }
            if (unwrapped instanceof StringArgumentType st) {
                SpineHoleSpec.HoleKind hk = switch (st.getType()) {
                    case SINGLE_WORD -> SpineHoleSpec.HoleKind.SINGLE_WORD;
                    case QUOTABLE_PHRASE -> SpineHoleSpec.HoleKind.QUOTABLE_STRING;
                    case GREEDY_PHRASE -> SpineHoleSpec.HoleKind.GREEDY_STRING;
                };
                SpineHoleSpec hole = addHole(
                        hk, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                if (!hole.supportsDirectUnbox()) {
                    zeroStringifySafe = false;
                }
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(argName, sampleRange, hole.holeIndex()));
                return true;
            }

            if (spanKind == ArgSpanKind.COMPOUND_OR_NBT) {
                return bindWholeNbtHole(argName, rawType, hl, argStart, argEnd);
            }
            if (spanKind == ArgSpanKind.ENTITY_SELECTOR) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                if (!hole.supportsDirectUnbox()) {
                    zeroStringifySafe = false;
                }
                currentStage.dynamicHoles.put(argName, hole);
                currentStage.dynamicArgSlots.put(argName, new SpineStageView.TextReparseHoleSlot(
                        argName, sampleRange, hole.holeIndex(), rawType));
                return true;
            }

            // Universal type-erased fallback: ANY Vanilla or modded ArgumentType!
            return bindParsedValueHole(argName, hl, argStart, argEnd);
        }

        private boolean bindParsedValueHole(String argName, SpineNode valueNode, int argStart, int argEnd) {
            PosAnchor start = startAnchorOf(valueNode);
            PosAnchor end = endAnchorOf(valueNode);
            if (start == null || end == null) {
                return false;
            }
            if (valueNode instanceof HoleLeaf hl) {
                if (hl.maxLookaheadAnchor() == null) {
                    return false;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
            } else if (valueNode instanceof WrappedActionNode wa) {
                addEmptyVarsGuard(wa.mustBeEmptyVars());
            } else {
                return false;
            }

            int exactVar = findExactVarSlot(start, end);
            String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;

            SpineHoleSpec hole = addHole(
                    SpineHoleSpec.HoleKind.PARSED_VALUE,
                    valueNode,
                    exactVar,
                    exactVarName,
                    '\0',
                    0L, 0L, 0.0, 0.0,
                    false, false, false, false,
                    start, end
            );
            if (!hole.supportsDirectUnbox()) {
                zeroStringifySafe = false;
            }
            currentStage.dynamicHoles.put(argName, hole);
            currentStage.dynamicArgSlots.put(argName, new SpineStageView.DirectHoleSlot(
                    argName, new StringRange(argStart, argEnd), hole.holeIndex()));
            return true;
        }

        private boolean bindWholeNbtHole(
                String argName, ArgumentType<?> rawType, SpineNode nbtNode, int argStart, int argEnd
        ) {
            PosAnchor start = startAnchorOf(nbtNode);
            PosAnchor end = endAnchorOf(nbtNode);
            if (start == null || end == null) {
                return false;
            }
            if (nbtNode instanceof HoleLeaf hl) {
                addEmptyVarsGuard(hl.mustBeEmptyVars());
            } else if (nbtNode instanceof WrappedActionNode wa) {
                // Binding the full rule directly as the hole evaluates its own PEG alternatives &
                // guards at runtime, so only empty-var constraints need hoisting here.
                addEmptyVarsGuard(wa.mustBeEmptyVars());
            }
            boolean compoundOnly = unpacker.isCompoundTagOnlyType(rawType);
            int exactVar = findExactVarSlot(start, end);
            String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
            SpineHoleSpec hole = addHole(
                    compoundOnly ? SpineHoleSpec.HoleKind.NBT_COMPOUND : SpineHoleSpec.HoleKind.NBT_VALUE,
                    nbtNode, exactVar, exactVarName, '\0',
                    0L, 0L, 0.0, 0.0,
                    false, false, false, false, start, end
            );
            if (!hole.supportsDirectUnbox()) {
                zeroStringifySafe = false;
            }
            NbtValueExpr expr = new NbtValueExpr.MacroParam(hole.syntheticParamName());
            currentStage.dynamicNbts.put(argName, expr);
            currentStage.dynamicArgSlots.put(argName, new SpineStageView.NbtHoleSlot(
                    argName, new StringRange(argStart, argEnd), expr, compoundOnly));
            return true;
        }

        private boolean bindTextTargetHole(
                String argName,
                ArgumentCommandNode<S, ?> argNode,
                WrappedActionNode wa,
                int argStart,
                int argEnd
        ) {
            if (wa.startAnchor() == null || wa.endAnchor() == null) {
                return false;
            }
            addEmptyVarsGuard(wa.mustBeEmptyVars());
            int exactVar = findExactVarSlot(wa.startAnchor(), wa.endAnchor());
            String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
            SpineHoleSpec hole = addHole(
                    SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT, wa, exactVar, exactVarName, '\0',
                    0L, 0L, 0.0, 0.0,
                    false, false, false, false, wa.startAnchor(), wa.endAnchor()
            );
            if (!hole.supportsDirectUnbox()) {
                zeroStringifySafe = false;
            }
            currentStage.dynamicHoles.put(argName, hole);
            currentStage.dynamicArgSlots.put(argName, new SpineStageView.TextReparseHoleSlot(
                    argName, new StringRange(argStart, argEnd), hole.holeIndex(), argNode.getType()));
            return true;
        }

        // ---- Partially-Static WrappedActionNode Decomposers (Coords, Rotation, SNBT) ----

        private boolean tryBindPartialComposite(
                String argName,
                ArgumentType<?> rawType,
                ArgSpanKind spanKind,
                WrappedActionNode outerWa,
                int argStart,
                int argEnd
        ) {
            // Unwrap thin single-binding adapter wrappers (e.g. MC ArgumentType -> Coords/SNBT grammar wrapper)
            // while preserving EVERY guard on the wrapper chain!
            List<WrappedActionNode> wrapperChain = new ArrayList<>();
            WrappedActionNode target = unwrapAdapterChain(outerWa, wrapperChain);
            if (target == null) {
                return false;
            }
            String ruleName = target.ruleName().name();

            // 1. Partial Vec3 coordinates (`CoordsPackratGrammar.VEC3`)
            if (CoordsPackratGrammar.VEC3.name().equals(ruleName)
                    && spanKind == ArgSpanKind.VEC3_OR_BLOCKPOS) {
                boolean centerCorrect = unpacker.requiresCenterCorrect(rawType);
                boolean intCoords = unpacker.isIntCoordsArgumentType(rawType);
                CoordExpr coord = decomposePartialVec3(target, centerCorrect, intCoords);
                if (coord != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicCoords.put(argName, coord);
                    currentStage.dynamicArgSlots.put(argName, new SpineStageView.CoordHoleSlot(
                            argName, new StringRange(argStart, argEnd), coord, centerCorrect, intCoords));
                    return true;
                }
                return false;
            }

            // 2. Partial Rotation (`CoordsPackratGrammar.ROTATION`)
            if (CoordsPackratGrammar.ROTATION.name().equals(ruleName)
                    && spanKind == ArgSpanKind.VEC2_OR_ROT
                    && unpacker.isRotationArgumentType(rawType)) {
                RotExpr rot = decomposePartialRotation(target);
                if (rot != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicRots.put(argName, rot);
                    currentStage.dynamicArgSlots.put(argName, new SpineStageView.RotHoleSlot(
                            argName, new StringRange(argStart, argEnd), rot));
                    return true;
                }
                return false;
            }

            // 3. Partial SNBT (`SNBT_COMPOUND`, `SNBT_LIST`, `SNBT_TYPED_ARRAY`, `SNBT_VALUE`)
            if (spanKind == ArgSpanKind.COMPOUND_OR_NBT
                    && (SnbtPackratGrammar.SNBT_COMPOUND.name().equals(ruleName)
                            || SnbtPackratGrammar.SNBT_LIST.name().equals(ruleName)
                            || SnbtPackratGrammar.SNBT_TYPED_ARRAY.name().equals(ruleName)
                            || SnbtPackratGrammar.SNBT_VALUE.name().equals(ruleName))) {
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                for (WrappedActionNode w : wrapperChain) {
                    hoistWrappedNodeGuards(w);
                }
                NbtValueExpr expr = decomposePartialSnbt(target);
                if (expr != null) {
                    boolean compoundOnly = unpacker.isCompoundTagOnlyType(rawType);
                    currentStage.dynamicNbts.put(argName, expr);
                    currentStage.dynamicArgSlots.put(argName, new SpineStageView.NbtHoleSlot(
                            argName, new StringRange(argStart, argEnd), expr, compoundOnly));
                    return true;
                }
                // Roll back if partial decomposition failed
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return false;
            }

            // 4. Partial ResourceId / ResourceOrTag (`myns:$(path)`, `$(ns):foo/bar`, `#myns:$(tag)`)
            if (ScalarPackratGrammars.RESOURCE_ID.name().equals(ruleName)
                    || ScalarPackratGrammars.RESOURCE_OR_TAG.name().equals(ruleName)) {
                // Keep whole-variable `$(fn)` / `$(dim)` on polymorphic PARSED_VALUE (LocalSpanSpec + cache)
                // so "foo", "ns:bar", and "#ns:tag" all hit ONE shape without deopting.
                if (findExactVarSlot(target.startAnchor(), target.endAnchor()) >= 0) {
                    return false;
                }
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                SpineStageView.DynamicResourceIdSlot resSlot = decomposePartialResourceId(
                        argName, new StringRange(argStart, argEnd), rawType, target);
                if (resSlot != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicArgSlots.put(argName, resSlot);
                    return true;
                }
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return false;
            }

            // 5. Partial ScoreRange (`$(lo)..100`, `0..$(hi)`, `..$(hi)`, `$(lo)..`, `$(lo)..$(hi)`, `$(v)`)
            if (ScalarPackratGrammars.SCORE_RANGE.name().equals(ruleName)) {
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                SpineStageView.DynamicScoreRangeSlot rangeSlot = decomposePartialScoreRange(
                        argName, new StringRange(argStart, argEnd), rawType, target);
                if (rangeSlot != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicArgSlots.put(argName, rangeSlot);
                    return true;
                }
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return false;
            }

            // 6. Partial DoubleRange (`0.5..$(hi)`, `$(lo)..10.25`, `..$(hi)`, `$(lo)..`, `$(lo)..$(hi)`, `$(v)`)
            if (ScalarPackratGrammars.DOUBLE_RANGE.name().equals(ruleName)) {
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                SpineStageView.DynamicDoubleRangeSlot rangeSlot = decomposePartialDoubleRange(
                        argName, new StringRange(argStart, argEnd), rawType, target);
                if (rangeSlot != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicArgSlots.put(argName, rangeSlot);
                    return true;
                }
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return false;
            }

            // 7. Partial NbtPath (`players.$(uuid).stats{hp:100}`, `arr[$(i)].val`, `items[{id:"$(id)"}]`)
            if (NbtPathPackratGrammar.NBT_PATH.name().equals(ruleName)) {
                // Keep whole-variable `$(path)` on polymorphic PARSED_VALUE (LocalSpanSpec + cache)
                // so arbitrary path shapes ("a", "a.b[0]", "x{f:1}") all hit ONE shape without deopting.
                if (findExactVarSlot(target.startAnchor(), target.endAnchor()) >= 0) {
                    return false;
                }
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                SpineStageView.DynamicNbtPathSlot pathSlot = decomposePartialNbtPath(
                        argName, new StringRange(argStart, argEnd), rawType, target);
                if (pathSlot != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicArgSlots.put(argName, pathSlot);
                    return true;
                }
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return false;
            }

            // 8. Partial EntitySelector (`@e[type=zombie, tag=$(t), distance=..$(r)]`, `@e[nbt={40 keys}, tag=$(t)]`)
            if (EntitySelectorPackratGrammar.ENTITY_SELECTOR.name().equals(ruleName)
                    && spanKind == ArgSpanKind.ENTITY_SELECTOR) {
                // Keep whole-variable `$(target)` on polymorphic text/parsed target hole so "@s",
                // "@p", "Steve", and "@e[tag=foo]" all hit ONE shape without deopting.
                if (findExactVarSlot(target.startAnchor(), target.endAnchor()) >= 0) {
                    return false;
                }
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                SpineStageView.DynamicSelectorSlot selSlot = decomposePartialEntitySelector(
                        argName, new StringRange(argStart, argEnd), rawType, target);
                if (selSlot != null) {
                    for (WrappedActionNode w : wrapperChain) {
                        hoistWrappedNodeGuards(w);
                    }
                    hoistWrappedNodeGuards(target);
                    currentStage.dynamicArgSlots.put(argName, selSlot);
                    return true;
                }
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return false;
            }

            return false;
        }

        private WrappedActionNode unwrapAdapterChain(WrappedActionNode wa, List<WrappedActionNode> wrapperChain) {
            WrappedActionNode cur = wa;
            int depth = 0;
            while (cur != null && depth++ < 8) {
                String name = cur.ruleName().name();
                if (CoordsPackratGrammar.VEC3.name().equals(name)
                        || CoordsPackratGrammar.ROTATION.name().equals(name)
                        || SnbtPackratGrammar.SNBT_COMPOUND.name().equals(name)
                        || SnbtPackratGrammar.SNBT_LIST.name().equals(name)
                        || SnbtPackratGrammar.SNBT_TYPED_ARRAY.name().equals(name)
                        || SnbtPackratGrammar.SNBT_VALUE.name().equals(name)
                        || ScalarPackratGrammars.RESOURCE_ID.name().equals(name)
                        || ScalarPackratGrammars.RESOURCE_OR_TAG.name().equals(name)
                        || ScalarPackratGrammars.SCORE_RANGE.name().equals(name)
                        || ScalarPackratGrammars.DOUBLE_RANGE.name().equals(name)
                        || NbtPathPackratGrammar.NBT_PATH.name().equals(name)
                        || EntitySelectorPackratGrammar.ENTITY_SELECTOR.name().equals(name)) {
                    return cur;
                }
                if (cur.bindings().size() == 1
                        && cur.bindings().getFirst() instanceof SingleBinding sb
                        && sb.valueNode() instanceof WrappedActionNode inner) {
                    wrapperChain.add(cur);
                    cur = inner;
                    continue;
                }
                return null;
            }
            return null;
        }

        private CoordExpr decomposePartialVec3(WrappedActionNode vec3Wa, boolean centerCorrect, boolean intCoords) {
            SpineNode xNode = null;
            SpineNode yNode = null;
            SpineNode zNode = null;
            Boolean isLocal = null;
            for (ScopeBinding b : vec3Wa.bindings()) {
                if (b instanceof SingleBinding sb) {
                    String an = sb.atom().name();
                    if ("coords:axis_x".equals(an)) xNode = sb.valueNode();
                    else if ("coords:axis_y".equals(an)) yNode = sb.valueNode();
                    else if ("coords:axis_z".equals(an)) zNode = sb.valueNode();
                } else if (b instanceof MarkerBinding mb && "coords:is_local".equals(mb.atom().name())) {
                    if (mb.constantValue() instanceof Boolean bv) isLocal = bv;
                }
            }
            if (xNode == null || yNode == null || zNode == null || isLocal == null) {
                return null;
            }
            int savedGuards = guards.size();
            int savedHoles = holes.size();
            boolean savedZero = zeroStringifySafe;

            CoordExpr.CoordComponent cx = decomposeCoordAxis(xNode, isLocal, centerCorrect && !isLocal, intCoords && !isLocal);
            CoordExpr.CoordComponent cy = cx != null
                    ? decomposeCoordAxis(yNode, isLocal, false, intCoords && !isLocal) : null;
            CoordExpr.CoordComponent cz = cy != null
                    ? decomposeCoordAxis(zNode, isLocal, centerCorrect && !isLocal, intCoords && !isLocal) : null;
            if (cx == null || cy == null || cz == null) {
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return null;
            }
            return new CoordExpr(cx, cy, cz);
        }

        private CoordExpr.CoordComponent decomposeCoordAxis(
                SpineNode axisNode,
                boolean isLocal,
                boolean centerThisAxis,
                boolean requireInt
        ) {
            if (axisNode instanceof FrozenConst fc && fc.value() instanceof CoordsPackratGrammar.SingleCoord sc) {
                if (requireInt && !sc.isIntegerCoord()) {
                    return null;
                }
                return sc.toCoordComponent(centerThisAxis);
            }
            if (axisNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                int s = hl.startAnchor().resolve(segStarts, sampleLen);
                int e = hl.endAnchor().resolve(segStarts, sampleLen);
                if (s < 0 || e > sampleLen || e <= s) {
                    return null;
                }
                String slice = sampleText.substring(s, e);
                boolean observedLocal = slice.startsWith("^");
                boolean observedRel = slice.startsWith("~");
                if (observedLocal != isLocal) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());

                // Detect direct `~$(v)` / `^$(v)` / exact `$(v)` variable mapping
                int exactVar = -1;
                String exactVarName = null;
                char prefixChar = '\0';
                if (observedRel || observedLocal) {
                    // Check if startAnchor sits at end of seg[v] minus 1 (the '~'/'^' is static!) and endAnchor is seg[v+1] offset 0
                    int prefixedVar = findPrefixedExactVarSlot(hl.startAnchor(), hl.endAnchor(), observedLocal ? '^' : '~');
                    if (prefixedVar >= 0) {
                        exactVar = prefixedVar;
                        exactVarName = templateVars.get(prefixedVar);
                        prefixChar = observedLocal ? '^' : '~';
                    } else {
                        int ev = findExactVarSlot(hl.startAnchor(), hl.endAnchor());
                        if (ev >= 0) {
                            exactVar = ev;
                            exactVarName = templateVars.get(ev);
                        }
                    }
                } else {
                    int ev = findExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    if (ev >= 0) {
                        exactVar = ev;
                        exactVarName = templateVars.get(ev);
                    }
                }

                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.COORD_AXIS,
                        hl,
                        exactVar,
                        exactVarName,
                        prefixChar,
                        0L, 0L, -Double.MAX_VALUE, Double.MAX_VALUE,
                        observedRel,
                        observedLocal,
                        centerThisAxis,
                        requireInt,
                        hl.startAnchor(),
                        hl.endAnchor()
                );
                CoordExpr.CoordKind ck = observedLocal
                        ? CoordExpr.CoordKind.LOCAL
                        : (observedRel ? CoordExpr.CoordKind.RELATIVE : CoordExpr.CoordKind.ABSOLUTE);
                return CoordExpr.CoordComponent.macro(ck, hole.syntheticParamName());
            }
            return null;
        }

        private RotExpr decomposePartialRotation(WrappedActionNode rotWa) {
            SpineNode yawNode = null;
            SpineNode pitchNode = null;
            for (ScopeBinding b : rotWa.bindings()) {
                if (b instanceof SingleBinding sb) {
                    String an = sb.atom().name();
                    if ("coords:axis_x".equals(an)) yawNode = sb.valueNode();
                    else if ("coords:axis_y".equals(an)) pitchNode = sb.valueNode();
                }
            }
            if (yawNode == null || pitchNode == null) {
                return null;
            }
            int savedGuards = guards.size();
            int savedHoles = holes.size();
            boolean savedZero = zeroStringifySafe;

            RotExpr.RotComponent yaw = decomposeRotAxis(yawNode);
            RotExpr.RotComponent pitch = yaw != null ? decomposeRotAxis(pitchNode) : null;
            if (yaw == null || pitch == null) {
                truncateList(guards, savedGuards);
                truncateList(holes, savedHoles);
                zeroStringifySafe = savedZero;
                return null;
            }
            return new RotExpr(yaw, pitch);
        }

        private RotExpr.RotComponent decomposeRotAxis(SpineNode axisNode) {
            if (axisNode instanceof FrozenConst fc && fc.value() instanceof CoordsPackratGrammar.SingleCoord sc) {
                if (sc.local()) return null;
                return sc.relative()
                        ? RotExpr.RotComponent.relative((float) sc.value())
                        : RotExpr.RotComponent.absolute((float) sc.value());
            }
            if (axisNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                int s = hl.startAnchor().resolve(segStarts, sampleLen);
                int e = hl.endAnchor().resolve(segStarts, sampleLen);
                if (s < 0 || e > sampleLen || e <= s) {
                    return null;
                }
                String slice = sampleText.substring(s, e);
                if (slice.startsWith("^")) return null;
                boolean observedRel = slice.startsWith("~");
                addEmptyVarsGuard(hl.mustBeEmptyVars());

                int exactVar = -1;
                String exactVarName = null;
                char prefixChar = '\0';
                if (observedRel) {
                    int pv = findPrefixedExactVarSlot(hl.startAnchor(), hl.endAnchor(), '~');
                    if (pv >= 0) {
                        exactVar = pv;
                        exactVarName = templateVars.get(pv);
                        prefixChar = '~';
                    } else {
                        int ev = findExactVarSlot(hl.startAnchor(), hl.endAnchor());
                        if (ev >= 0) {
                            exactVar = ev;
                            exactVarName = templateVars.get(ev);
                        }
                    }
                } else {
                    int ev = findExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    if (ev >= 0) {
                        exactVar = ev;
                        exactVarName = templateVars.get(ev);
                    }
                }

                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.ROT_AXIS,
                        hl,
                        exactVar,
                        exactVarName,
                        prefixChar,
                        0L, 0L, -Float.MAX_VALUE, Float.MAX_VALUE,
                        observedRel,
                        false,
                        false,
                        false,
                        hl.startAnchor(),
                        hl.endAnchor()
                );
                return RotExpr.RotComponent.macro(observedRel, hole.syntheticParamName());
            }
            return null;
        }

        @SuppressWarnings("unchecked")
        private NbtValueExpr decomposePartialSnbt(SpineNode node) {
            if (node instanceof FrozenConst fc) {
                if (fc.value() instanceof NbtValue nv) {
                    return new NbtValueExpr.Literal(nv);
                }
                NbtValue unpacked = unpacker.unpackNbtTag(fc.value());
                return unpacked != null ? new NbtValueExpr.Literal(unpacked) : null;
            }
            if (node instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.NBT_VALUE,
                        hl,
                        exactVar,
                        exactVarName,
                        '\0',
                        0L, 0L, 0.0, 0.0,
                        false, false, false, false,
                        hl.startAnchor(), hl.endAnchor()
                );
                return new NbtValueExpr.MacroParam(hole.syntheticParamName());
            }
            if (!(node instanceof WrappedActionNode wa)) {
                return null;
            }

            String ruleName = wa.ruleName().name();
            // `snbt:value` alternative wrapper:
            // - When the entire `snbt:value` spans strictly a single variable and its child is an
            //   all-variable compound/list (zero static sibling keys in the template, e.g. `{i:$(props)}`),
            //   or when the child is a quoted/unquoted string or typed array (e.g. `set value "$(mod)"`),
            //   bind the full `snbt:value` rule directly as a polymorphic `NBT_VALUE` hole (zero
            //   negative-rule guards needed and zero whole-line expansion!).
            // - Only hoist `wa`'s negative guards when actually unwrapping into a specialized child.
            if (SnbtPackratGrammar.SNBT_VALUE.name().equals(ruleName)) {
                if (wa.bindings().size() == 1 && wa.bindings().getFirst() instanceof SingleBinding sb) {
                    String atomName = sb.atom().name();
                    int wholeExactVar = findExactVarSlot(wa.startAnchor(), wa.endAnchor());
                    if (SnbtPackratGrammar.SNBT_NUMBER_OR_BOOL.name().equals(atomName)
                            && sb.valueNode() instanceof HoleLeaf numHl) {
                        if (numHl.startAnchor() == null
                                || numHl.endAnchor() == null
                                || numHl.maxLookaheadAnchor() == null) {
                            return null;
                        }
                        hoistWrappedNodeGuards(wa);
                        addEmptyVarsGuard(numHl.mustBeEmptyVars());
                        int exactVar = findExactVarSlot(numHl.startAnchor(), numHl.endAnchor());
                        String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                        SpineHoleSpec hole = addHole(
                                SpineHoleSpec.HoleKind.NBT_NUMBER,
                                numHl,
                                exactVar,
                                exactVarName,
                                '\0',
                                0L, 0L, 0.0, 0.0,
                                false, false, false, false,
                                numHl.startAnchor(), numHl.endAnchor()
                        );
                        return new NbtValueExpr.MacroParam(hole.syntheticParamName());
                    }
                    if ((SnbtPackratGrammar.SNBT_COMPOUND.name().equals(atomName)
                            || SnbtPackratGrammar.SNBT_LIST.name().equals(atomName)
                            || SnbtPackratGrammar.SNBT_TYPED_ARRAY.name().equals(atomName))
                            && wholeExactVar < 0) {
                        // Has static sibling structure in the template (e.g. `{a:1, hot:$(v)}`, `[1, $(v)]`,
                        // or `[I; $(a), 2]`): decompose into MacroTemplateCompound / List / TypedArray!
                        hoistWrappedNodeGuards(wa);
                        return decomposePartialSnbt(sb.valueNode());
                    }
                    if (SnbtPackratGrammar.SNBT_QUOTED_STRING.name().equals(atomName)
                            && wholeExactVar < 0
                            && sb.valueNode() instanceof HoleLeaf qHl
                            && qHl.startAnchor() != null
                            && qHl.endAnchor() != null
                            && qHl.maxLookaheadAnchor() != null) {
                        // Quoted-string interpolation (`"hello $(name)!"` / `"$(k)"`) with static outer quotes:
                        // localize strictly to the SNBT_QUOTED_STRING rule via LocalSpanSpec so sibling
                        // compound keys freeze as Literals and the whole line stays Mode-1!
                        hoistWrappedNodeGuards(wa);
                        addEmptyVarsGuard(qHl.mustBeEmptyVars());
                        SpineHoleSpec hole = addHole(
                                SpineHoleSpec.HoleKind.NBT_VALUE,
                                qHl,
                                -1, null, '\0',
                                0L, 0L, 0.0, 0.0,
                                false, false, false, false,
                                qHl.startAnchor(), qHl.endAnchor()
                        );
                        if (!hole.supportsDirectUnbox()) {
                            zeroStringifySafe = false;
                        }
                        return new NbtValueExpr.MacroParam(hole.syntheticParamName());
                    }
                    // Whole-variable compound/list (e.g. `{i:$(props)}`), or quoted/unquoted string
                    // -> bind full `snbt:value` rule as polymorphic NBT_VALUE hole (no preGuards needed
                    // since `snbt:value` runs all PEG alternatives!).
                    addEmptyVarsGuard(wa.mustBeEmptyVars());
                    String wholeExactVarName = wholeExactVar >= 0 ? templateVars.get(wholeExactVar) : null;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.NBT_VALUE,
                            wa,
                            wholeExactVar, wholeExactVarName, '\0',
                            0L, 0L, 0.0, 0.0,
                            false, false, false, false,
                            wa.startAnchor(), wa.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) {
                        zeroStringifySafe = false;
                    }
                    return new NbtValueExpr.MacroParam(hole.syntheticParamName());
                }
                return null;
            }

            // `snbt:compound` -> decompose FixedListBinding into NbtValueExpr.MacroTemplateCompound
            // (supporting BOTH static keys and dynamic compound keys `{$(k): 1, staticKey: 2}`!)
            if (SnbtPackratGrammar.SNBT_COMPOUND.name().equals(ruleName)) {
                hoistWrappedNodeGuards(wa);
                Map<String, NbtValueExpr> entries = new LinkedHashMap<>();
                List<NbtValueExpr.DynamicEntry> dynamicEntries = new ArrayList<>();
                for (ScopeBinding b : wa.bindings()) {
                    if (b instanceof MarkerBinding mb && mb.constantValue() instanceof List<?> rawEntries) {
                        for (Object o : rawEntries) {
                            if (!(o instanceof Map.Entry<?, ?> me) || !(me.getKey() instanceof String k)
                                    || !(me.getValue() instanceof NbtValue nv)) {
                                return null;
                            }
                            entries.put(k, new NbtValueExpr.Literal(nv));
                        }
                    } else if (b instanceof FixedListBinding flb) {
                        Object[] templateArr = flb.frozenTemplateArray();
                        int[] dynIndices = flb.dynamicSlotIndices();
                        List<SpineNode> dynNodes = flb.dynamicElementNodes();
                        int dPos = 0;
                        for (int i = 0; i < templateArr.length; i++) {
                            if (dPos < dynIndices.length && dynIndices[dPos] == i) {
                                SpineNode entryNode = dynNodes.get(dPos++);
                                CompoundEntryDecomp dynEntry = decomposeCompoundEntry(entryNode);
                                if (dynEntry == null) {
                                    return null;
                                }
                                if (dynEntry.staticKey != null) {
                                    entries.put(dynEntry.staticKey, dynEntry.value);
                                } else {
                                    dynamicEntries.add(new NbtValueExpr.DynamicEntry(dynEntry.dynKeyParam, dynEntry.value));
                                }
                            } else {
                                Object o = templateArr[i];
                                if (!(o instanceof Map.Entry<?, ?> me) || !(me.getKey() instanceof String k)
                                        || !(me.getValue() instanceof NbtValue nv)) {
                                    return null;
                                }
                                entries.put(k, new NbtValueExpr.Literal(nv));
                            }
                        }
                    } else {
                        return null;
                    }
                }
                return new NbtValueExpr.MacroTemplateCompound(entries, dynamicEntries);
            }

            // `snbt:typed_array` -> decompose `[I; $(a), 2]`, `[B; ...]`, `[L; ...]` into MacroTemplateTypedArray!
            if (SnbtPackratGrammar.SNBT_TYPED_ARRAY.name().equals(ruleName)) {
                hoistWrappedNodeGuards(wa);
                Character arrayKind = null;
                List<NbtValueExpr> elements = new ArrayList<>();
                for (ScopeBinding b : wa.bindings()) {
                    if (b instanceof MarkerBinding mb && "snbt:array_kind".equals(mb.atom().name())) {
                        if (mb.constantValue() instanceof Character ch) {
                            arrayKind = ch;
                        } else {
                            return null;
                        }
                    } else if (b instanceof MarkerBinding mb && mb.constantValue() instanceof List<?> rawElems) {
                        for (Object o : rawElems) {
                            if (!(o instanceof NbtValue nv)) return null;
                            elements.add(new NbtValueExpr.Literal(nv));
                        }
                    } else if (b instanceof FixedListBinding flb) {
                        Object[] templateArr = flb.frozenTemplateArray();
                        int[] dynIndices = flb.dynamicSlotIndices();
                        List<SpineNode> dynNodes = flb.dynamicElementNodes();
                        int dPos = 0;
                        for (int i = 0; i < templateArr.length; i++) {
                            if (dPos < dynIndices.length && dynIndices[dPos] == i) {
                                NbtValueExpr elExpr = decomposeTypedArrayElement(dynNodes.get(dPos++));
                                if (elExpr == null) return null;
                                elements.add(elExpr);
                            } else {
                                if (!(templateArr[i] instanceof NbtValue nv)) return null;
                                elements.add(new NbtValueExpr.Literal(nv));
                            }
                        }
                    } else {
                        return null;
                    }
                }
                if (arrayKind == null) {
                    return null;
                }
                return new NbtValueExpr.MacroTemplateTypedArray(arrayKind, elements);
            }

            // `snbt:list` -> decompose FixedListBinding into NbtValueExpr.MacroTemplateList!
            if (SnbtPackratGrammar.SNBT_LIST.name().equals(ruleName)) {
                hoistWrappedNodeGuards(wa);
                List<NbtValueExpr> elements = new ArrayList<>();
                for (ScopeBinding b : wa.bindings()) {
                    if (b instanceof MarkerBinding mb && mb.constantValue() instanceof List<?> rawElems) {
                        for (Object o : rawElems) {
                            if (!(o instanceof NbtValue nv)) return null;
                            elements.add(new NbtValueExpr.Literal(nv));
                        }
                    } else if (b instanceof FixedListBinding flb) {
                        Object[] templateArr = flb.frozenTemplateArray();
                        int[] dynIndices = flb.dynamicSlotIndices();
                        List<SpineNode> dynNodes = flb.dynamicElementNodes();
                        int dPos = 0;
                        for (int i = 0; i < templateArr.length; i++) {
                            if (dPos < dynIndices.length && dynIndices[dPos] == i) {
                                NbtValueExpr elExpr = decomposePartialSnbt(dynNodes.get(dPos++));
                                if (elExpr == null) return null;
                                elements.add(elExpr);
                            } else {
                                if (!(templateArr[i] instanceof NbtValue nv)) return null;
                                elements.add(new NbtValueExpr.Literal(nv));
                            }
                        }
                    } else {
                        return null;
                    }
                }
                return new NbtValueExpr.MacroTemplateList(elements);
            }

            return null;
        }

        private record CompoundEntryDecomp(String staticKey, String dynKeyParam, NbtValueExpr value) {}

        private CompoundEntryDecomp decomposeCompoundEntry(SpineNode entryNode) {
            if (!(entryNode instanceof WrappedActionNode entryWa)
                    || !SnbtPackratGrammar.SNBT_COMPOUND_ENTRY.name().equals(entryWa.ruleName().name())) {
                return null;
            }
            String frozenKey = null;
            SpineNode dynKeyNode = null;
            SpineNode valueNode = null;
            for (ScopeBinding b : entryWa.bindings()) {
                if (b instanceof SingleBinding sb) {
                    if (SnbtPackratGrammar.SNBT_KEY.name().equals(sb.atom().name())) {
                        if (sb.valueNode() instanceof FrozenConst fc && fc.value() instanceof String k) {
                            frozenKey = k;
                        } else {
                            dynKeyNode = sb.valueNode();
                        }
                    } else if (SnbtPackratGrammar.SNBT_VALUE.name().equals(sb.atom().name())) {
                        valueNode = sb.valueNode();
                    }
                }
            }
            if ((frozenKey == null && dynKeyNode == null) || valueNode == null) {
                return null;
            }
            hoistWrappedNodeGuards(entryWa);
            String dynKeyParam = null;
            if (dynKeyNode != null) {
                dynKeyParam = decomposeDynamicSnbtKey(dynKeyNode);
                if (dynKeyParam == null) {
                    return null;
                }
            }
            NbtValueExpr valExpr = decomposePartialSnbt(valueNode);
            if (valExpr == null) {
                return null;
            }
            return new CompoundEntryDecomp(frozenKey, dynKeyParam, valExpr);
        }

        private String decomposeDynamicSnbtKey(SpineNode keyNode) {
            if (keyNode instanceof WrappedActionNode keyWa
                    && SnbtPackratGrammar.SNBT_KEY.name().equals(keyWa.ruleName().name())
                    && keyWa.bindings().size() == 1
                    && keyWa.bindings().getFirst() instanceof SingleBinding sb
                    && sb.valueNode() instanceof HoleLeaf hl
                    && hl.startAnchor() != null
                    && hl.endAnchor() != null
                    && hl.maxLookaheadAnchor() != null) {
                String childRule = hl.rule().name().name();
                hoistWrappedNodeGuards(keyWa);
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                if (SnbtPackratGrammar.SNBT_UNQUOTED_STRING.name().equals(childRule)) {
                    int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.SINGLE_WORD, hl, exactVar, exactVarName, '\0',
                            0L, 0L, 0.0, 0.0, false, false, false, false,
                            hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) {
                        zeroStringifySafe = false;
                    }
                    return hole.syntheticParamName();
                }
                if (SnbtPackratGrammar.SNBT_QUOTED_STRING.name().equals(childRule)) {
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.QUOTABLE_STRING, hl, -1, null, '\0',
                            0L, 0L, 0.0, 0.0, false, false, false, false,
                            hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) {
                        zeroStringifySafe = false;
                    }
                    return hole.syntheticParamName();
                }
            }
            if (keyNode instanceof HoleLeaf hl
                    && hl.startAnchor() != null
                    && hl.endAnchor() != null
                    && hl.maxLookaheadAnchor() != null) {
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.QUOTABLE_STRING, hl, -1, null, '\0',
                        0L, 0L, 0.0, 0.0, false, false, false, false,
                        hl.startAnchor(), hl.endAnchor()
                );
                if (!hole.supportsDirectUnbox()) {
                    zeroStringifySafe = false;
                }
                return hole.syntheticParamName();
            }
            return null;
        }

        private NbtValueExpr decomposeTypedArrayElement(SpineNode elNode) {
            if (elNode instanceof FrozenConst fc && fc.value() instanceof NbtValue nv) {
                return new NbtValueExpr.Literal(nv);
            }
            if (elNode instanceof HoleLeaf hl
                    && hl.startAnchor() != null
                    && hl.endAnchor() != null
                    && hl.maxLookaheadAnchor() != null) {
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.NBT_NUMBER, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0, false, false, false, false,
                        hl.startAnchor(), hl.endAnchor()
                );
                if (!hole.supportsDirectUnbox()) {
                    zeroStringifySafe = false;
                }
                return new NbtValueExpr.MacroParam(hole.syntheticParamName());
            }
            return null;
        }

        private SpineStageView.DynamicNbtPathSlot decomposePartialNbtPath(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                WrappedActionNode pathWa
        ) {
            SpineNode firstNode = null;
            ScopeBinding tailBinding = null;
            for (ScopeBinding b : pathWa.bindings()) {
                if (b instanceof SingleBinding sb && NbtPathPackratGrammar.NBT_PATH_FIRST_SEGMENT.name().equals(sb.atom().name())) {
                    firstNode = sb.valueNode();
                } else if (b instanceof MarkerBinding mb && NbtPathPackratGrammar.TAIL_SEGMENTS.name().equals(mb.atom().name())) {
                    tailBinding = mb;
                } else if (b instanceof FixedListBinding flb && NbtPathPackratGrammar.TAIL_SEGMENTS.name().equals(flb.listAtom().name())) {
                    tailBinding = flb;
                } else {
                    return null;
                }
            }
            if (firstNode == null) {
                return null;
            }
            List<SpineStageView.DynamicNbtPathSlot.SegmentExpr> segs = new ArrayList<>();
            boolean anyDynamic = false;

            SpineStageView.DynamicNbtPathSlot.SegmentExpr firstSeg = decomposeNbtPathSegment(firstNode);
            if (firstSeg == null) {
                return null;
            }
            if (!(firstSeg instanceof SpineStageView.DynamicNbtPathSlot.StaticSeg)) {
                anyDynamic = true;
            }
            segs.add(firstSeg);

            if (tailBinding instanceof MarkerBinding mb && mb.constantValue() instanceof List<?> rawList) {
                for (Object o : rawList) {
                    if (!(o instanceof NbtPathPackratGrammar.PathSegment ps)) {
                        return null;
                    }
                    segs.add(new SpineStageView.DynamicNbtPathSlot.StaticSeg(ps));
                }
            } else if (tailBinding instanceof FixedListBinding flb) {
                Object[] templateArr = flb.frozenTemplateArray();
                int[] dynIndices = flb.dynamicSlotIndices();
                List<SpineNode> dynNodes = flb.dynamicElementNodes();
                int dPos = 0;
                for (int i = 0; i < templateArr.length; i++) {
                    if (dPos < dynIndices.length && dynIndices[dPos] == i) {
                        SpineStageView.DynamicNbtPathSlot.SegmentExpr seg = decomposeNbtPathSegment(dynNodes.get(dPos++));
                        if (seg == null) {
                            return null;
                        }
                        if (!(seg instanceof SpineStageView.DynamicNbtPathSlot.StaticSeg)) {
                            anyDynamic = true;
                        }
                        segs.add(seg);
                    } else {
                        if (!(templateArr[i] instanceof NbtPathPackratGrammar.PathSegment ps)) {
                            return null;
                        }
                        segs.add(new SpineStageView.DynamicNbtPathSlot.StaticSeg(ps));
                    }
                }
            } else if (tailBinding != null) {
                return null;
            }

            if (!anyDynamic) {
                return null;
            }
            return new SpineStageView.DynamicNbtPathSlot(argName, sampleRange, segs, rawType);
        }

        private SpineStageView.DynamicNbtPathSlot.SegmentExpr decomposeNbtPathSegment(SpineNode segNode) {
            if (segNode instanceof FrozenConst fc && fc.value() instanceof NbtPathPackratGrammar.PathSegment ps) {
                return new SpineStageView.DynamicNbtPathSlot.StaticSeg(ps);
            }
            if (!(segNode instanceof WrappedActionNode wa)) {
                return null;
            }
            String ruleName = wa.ruleName().name();

            if (NbtPathPackratGrammar.NBT_PATH_FIRST_SEGMENT.name().equals(ruleName)) {
                if (wa.bindings().size() != 1 || !(wa.bindings().getFirst() instanceof SingleBinding sb)) {
                    return null;
                }
                hoistWrappedNodeGuards(wa);
                String an = sb.atom().name();
                if (NbtPathPackratGrammar.ROOT_FILTER_COMPOUND.name().equals(an)) {
                    NbtValueExpr filterExpr = decomposePartialSnbt(sb.valueNode());
                    if (filterExpr == null) return null;
                    if (filterExpr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
                        return new SpineStageView.DynamicNbtPathSlot.StaticSeg(new NbtPathPackratGrammar.PathSegment.RootFilter(cmp));
                    }
                    return new SpineStageView.DynamicNbtPathSlot.DynamicRootFilterSeg(filterExpr);
                }
                return decomposeNbtPathSegment(sb.valueNode());
            }

            if (NbtPathPackratGrammar.NBT_PATH_SEGMENT.name().equals(ruleName)) {
                if (wa.bindings().size() != 1 || !(wa.bindings().getFirst() instanceof SingleBinding sb)) {
                    return null;
                }
                hoistWrappedNodeGuards(wa);
                return decomposeNbtPathSegment(sb.valueNode());
            }

            if (NbtPathPackratGrammar.NBT_PATH_BRACKET.name().equals(ruleName)) {
                if (wa.bindings().size() != 1 || !(wa.bindings().getFirst() instanceof SingleBinding sb)) {
                    return null;
                }
                hoistWrappedNodeGuards(wa);
                String an = sb.atom().name();
                if (NbtPathPackratGrammar.FILTER_COMPOUND.name().equals(an)) {
                    NbtValueExpr filterExpr = decomposePartialSnbt(sb.valueNode());
                    if (filterExpr == null) return null;
                    if (filterExpr instanceof NbtValueExpr.Literal lit && lit.value() instanceof NbtValue.NbtCompound cmp) {
                        return new SpineStageView.DynamicNbtPathSlot.StaticSeg(new NbtPathPackratGrammar.PathSegment.MatchElement(cmp));
                    }
                    return new SpineStageView.DynamicNbtPathSlot.DynamicMatchElementSeg(filterExpr);
                }
                if (NbtPathPackratGrammar.NBT_PATH_ALL_ELEMENTS.name().equals(an)) {
                    return new SpineStageView.DynamicNbtPathSlot.StaticSeg(new NbtPathPackratGrammar.PathSegment.AllElements());
                }
                if (NbtPathPackratGrammar.NBT_PATH_INDEX.name().equals(an)) {
                    SpineNode idxNode = sb.valueNode();
                    if (idxNode instanceof FrozenConst fc && fc.value() instanceof Integer iv) {
                        return new SpineStageView.DynamicNbtPathSlot.StaticSeg(new NbtPathPackratGrammar.PathSegment.IndexedElement(iv));
                    }
                    if (idxNode instanceof HoleLeaf hl
                            && hl.startAnchor() != null
                            && hl.endAnchor() != null
                            && hl.maxLookaheadAnchor() != null) {
                        addEmptyVarsGuard(hl.mustBeEmptyVars());
                        int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                        String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                        SpineHoleSpec hole = addHole(
                                SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                                Integer.MIN_VALUE, Integer.MAX_VALUE, 0.0, 0.0,
                                false, false, false, false,
                                hl.startAnchor(), hl.endAnchor()
                        );
                        if (!hole.supportsDirectUnbox()) {
                            zeroStringifySafe = false;
                        }
                        return new SpineStageView.DynamicNbtPathSlot.DynamicIndexSeg(
                                new Expr.MacroArg(hole.syntheticParamName(), ValueType.INT));
                    }
                }
                return null;
            }

            if (NbtPathPackratGrammar.NBT_PATH_FIELD_SEG.name().equals(ruleName)) {
                SpineNode keyNode = null;
                SpineNode filterNode = null;
                for (ScopeBinding b : wa.bindings()) {
                    if (!(b instanceof SingleBinding sb)) return null;
                    String an = sb.atom().name();
                    if (NbtPathPackratGrammar.NBT_PATH_KEY.name().equals(an)) {
                        keyNode = sb.valueNode();
                    } else if (NbtPathPackratGrammar.FILTER_COMPOUND.name().equals(an)) {
                        filterNode = sb.valueNode();
                    }
                }
                if (keyNode == null) return null;
                hoistWrappedNodeGuards(wa);
                PathKeyDecomp keyDecomp = decomposeNbtPathKey(keyNode);
                if (keyDecomp == null) return null;
                if (filterNode == null) {
                    if (keyDecomp.staticKey != null) {
                        return new SpineStageView.DynamicNbtPathSlot.StaticSeg(
                                new NbtPathPackratGrammar.PathSegment.FieldKey(keyDecomp.staticKey, keyDecomp.quoted));
                    }
                    return new SpineStageView.DynamicNbtPathSlot.DynamicFieldKeySeg(keyDecomp.keyExpr, keyDecomp.quoted);
                }
                NbtValueExpr filterExpr = decomposePartialSnbt(filterNode);
                if (filterExpr == null) return null;
                if (keyDecomp.staticKey != null
                        && filterExpr instanceof NbtValueExpr.Literal lit
                        && lit.value() instanceof NbtValue.NbtCompound cmp) {
                    return new SpineStageView.DynamicNbtPathSlot.StaticSeg(
                            new NbtPathPackratGrammar.PathSegment.MatchObject(keyDecomp.staticKey, keyDecomp.quoted, cmp));
                }
                return new SpineStageView.DynamicNbtPathSlot.DynamicMatchObjectSeg(
                        keyDecomp.keyExpr, keyDecomp.quoted, filterExpr);
            }

            return null;
        }

        private record PathKeyDecomp(String staticKey, Expr keyExpr, boolean quoted) {}

        private PathKeyDecomp decomposeNbtPathKey(SpineNode keyNode) {
            if (keyNode instanceof FrozenConst fc && fc.value() instanceof NbtPathPackratGrammar.ParsedKey pk) {
                return new PathKeyDecomp(pk.key(), Expr.Const.ofString(pk.key()), pk.quoted());
            }
            if (keyNode instanceof WrappedActionNode keyWa
                    && NbtPathPackratGrammar.NBT_PATH_KEY.name().equals(keyWa.ruleName().name())
                    && keyWa.bindings().size() == 1
                    && keyWa.bindings().getFirst() instanceof SingleBinding sb) {
                hoistWrappedNodeGuards(keyWa);
                String an = sb.atom().name();
                SpineNode val = sb.valueNode();
                boolean quoted = NbtPathPackratGrammar.KEY_QUOTED.name().equals(an);
                if (val instanceof FrozenConst fc && fc.value() instanceof String s) {
                    return new PathKeyDecomp(s, Expr.Const.ofString(s), quoted);
                }
                if (val instanceof HoleLeaf hl
                        && hl.startAnchor() != null
                        && hl.endAnchor() != null
                        && hl.maxLookaheadAnchor() != null) {
                    addEmptyVarsGuard(hl.mustBeEmptyVars());
                    if (quoted) {
                        SpineHoleSpec hole = addHole(
                                SpineHoleSpec.HoleKind.QUOTABLE_STRING, hl, -1, null, '\0',
                                0L, 0L, 0.0, 0.0, false, false, false, false,
                                hl.startAnchor(), hl.endAnchor()
                        );
                        if (!hole.supportsDirectUnbox()) {
                            zeroStringifySafe = false;
                        }
                        return new PathKeyDecomp(null, new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING), true);
                    }
                    int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.NBT_PATH_KEY, hl, exactVar, exactVarName, '\0',
                            0L, 0L, 0.0, 0.0, false, false, false, false,
                            hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) {
                        zeroStringifySafe = false;
                    }
                    return new PathKeyDecomp(null, new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING), false);
                }
            }
            return null;
        }

        private SpineStageView.DynamicResourceIdSlot decomposePartialResourceId(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                WrappedActionNode resWa
        ) {
            boolean isTag = false;
            SpineNode nsNode = null;
            SpineNode pathNode = null;
            for (ScopeBinding b : resWa.bindings()) {
                if (!(b instanceof SingleBinding sb)) {
                    return null;
                }
                String an = sb.atom().name();
                if (ScalarPackratGrammars.RES_TAG_PREFIX.name().equals(an)) {
                    if (sb.valueNode() instanceof FrozenConst fc && fc.value() instanceof Boolean bv) {
                        isTag = bv;
                    } else {
                        return null;
                    }
                } else if (ScalarPackratGrammars.RES_NAMESPACE.name().equals(an)) {
                    nsNode = sb.valueNode();
                } else if (ScalarPackratGrammars.RES_PATH.name().equals(an)) {
                    pathNode = sb.valueNode();
                }
            }
            if (pathNode == null) {
                return null;
            }
            Expr nsExpr;
            if (nsNode == null) {
                nsExpr = Expr.Const.ofString("minecraft");
            } else if (nsNode instanceof FrozenConst fc && fc.value() instanceof String s) {
                nsExpr = Expr.Const.ofString(s);
            } else if (nsNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.RESOURCE_NAMESPACE, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0, false, false, false, false,
                        hl.startAnchor(), hl.endAnchor()
                );
                nsExpr = new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING);
            } else {
                return null;
            }

            Expr pathExpr;
            if (pathNode instanceof FrozenConst fc && fc.value() instanceof String s) {
                pathExpr = Expr.Const.ofString(s);
            } else if (pathNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.RESOURCE_PATH, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0, false, false, false, false,
                        hl.startAnchor(), hl.endAnchor()
                );
                pathExpr = new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING);
            } else {
                return null;
            }

            // Require at least one dynamic sub-part (fully static should already be FrozenConst)
            if (nsExpr instanceof Expr.Const && pathExpr instanceof Expr.Const) {
                return null;
            }
            return new SpineStageView.DynamicResourceIdSlot(argName, sampleRange, nsExpr, pathExpr, isTag, rawType);
        }

        private SpineStageView.DynamicScoreRangeSlot decomposePartialScoreRange(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                WrappedActionNode rangeWa
        ) {
            SpineNode minNode = null;
            SpineNode maxNode = null;
            boolean hasDots = false;
            for (ScopeBinding b : rangeWa.bindings()) {
                if (!(b instanceof SingleBinding sb)) {
                    return null;
                }
                String an = sb.atom().name();
                if (ScalarPackratGrammars.RANGE_DOTS.name().equals(an)) {
                    if (sb.valueNode() instanceof FrozenConst fc && Boolean.TRUE.equals(fc.value())) {
                        hasDots = true;
                    } else {
                        return null;
                    }
                } else if (ScalarPackratGrammars.SCORE_RANGE_MIN.name().equals(an)) {
                    minNode = sb.valueNode();
                } else if (ScalarPackratGrammars.SCORE_RANGE_MAX.name().equals(an)) {
                    maxNode = sb.valueNode();
                } else if ("scalar:range_end_boundary".equals(an)) {
                    if (!(sb.valueNode() instanceof FrozenConst)) {
                        return null;
                    }
                }
            }

            if (!hasDots) {
                // Single exact integer range `$(v)` -> one unboxed INT hole used as both min and max
                if (!(minNode instanceof HoleLeaf hl)
                        || hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                        Integer.MIN_VALUE, Integer.MAX_VALUE, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                Expr boundExpr = new Expr.MacroArg(hole.syntheticParamName(), ValueType.INT);
                return new SpineStageView.DynamicScoreRangeSlot(
                        argName, sampleRange, boundExpr, boundExpr, true, true, rawType);
            }

            if (minNode == null && maxNode == null) {
                return null;
            }
            Integer staticMin = (minNode instanceof FrozenConst fc && fc.value() instanceof Integer iv) ? iv : null;
            Integer staticMax = (maxNode instanceof FrozenConst fc && fc.value() instanceof Integer iv) ? iv : null;
            if ((minNode != null && staticMin == null && !(minNode instanceof HoleLeaf))
                    || (maxNode != null && staticMax == null && !(maxNode instanceof HoleLeaf))) {
                return null;
            }

            Expr minExpr = null;
            SpineHoleSpec minHole = null;
            if (staticMin != null) {
                minExpr = Expr.Const.ofInt(staticMin);
            } else if (minNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                int upperCap = staticMax != null ? staticMax : Integer.MAX_VALUE;
                minHole = addHole(
                        SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                        Integer.MIN_VALUE, upperCap, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                minExpr = new Expr.MacroArg(minHole.syntheticParamName(), ValueType.INT);
            }

            Expr maxExpr = null;
            SpineHoleSpec maxHole = null;
            if (staticMax != null) {
                maxExpr = Expr.Const.ofInt(staticMax);
            } else if (maxNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                int lowerCap = staticMin != null ? staticMin : Integer.MIN_VALUE;
                maxHole = addHole(
                        SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                        lowerCap, Integer.MAX_VALUE, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                maxExpr = new Expr.MacroArg(maxHole.syntheticParamName(), ValueType.INT);
            }

            if (minHole == null && maxHole == null) {
                return null;
            }
            if (minHole != null && maxHole != null) {
                guards.add(new SpineGuardSpec.RangeOrderGuard(minHole.holeIndex(), maxHole.holeIndex(), false));
            }
            return new SpineStageView.DynamicScoreRangeSlot(
                    argName, sampleRange, minExpr, maxExpr, minExpr != null, maxExpr != null, rawType);
        }

        private SpineStageView.DynamicDoubleRangeSlot decomposePartialDoubleRange(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                WrappedActionNode rangeWa
        ) {
            return decomposePartialDoubleRange(argName, sampleRange, rawType, rangeWa, false);
        }

        private SpineStageView.DynamicDoubleRangeSlot decomposePartialDoubleRange(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                WrappedActionNode rangeWa,
                boolean disallowNegative
        ) {
            double floorMin = disallowNegative ? 0.0 : -Double.MAX_VALUE;
            SpineNode minNode = null;
            SpineNode maxNode = null;
            boolean hasDots = false;
            for (ScopeBinding b : rangeWa.bindings()) {
                if (!(b instanceof SingleBinding sb)) {
                    return null;
                }
                String an = sb.atom().name();
                if (ScalarPackratGrammars.RANGE_DOTS.name().equals(an)) {
                    if (sb.valueNode() instanceof FrozenConst fc && Boolean.TRUE.equals(fc.value())) {
                        hasDots = true;
                    } else {
                        return null;
                    }
                } else if (ScalarPackratGrammars.DOUBLE_RANGE_MIN.name().equals(an)) {
                    minNode = sb.valueNode();
                } else if (ScalarPackratGrammars.DOUBLE_RANGE_MAX.name().equals(an)) {
                    maxNode = sb.valueNode();
                } else if ("scalar:range_end_boundary".equals(an)) {
                    if (!(sb.valueNode() instanceof FrozenConst)) {
                        return null;
                    }
                }
            }

            if (!hasDots) {
                if (!(minNode instanceof HoleLeaf hl)
                        || hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.DOUBLE, hl, exactVar, exactVarName, '\0',
                        0L, 0L, floorMin, Double.MAX_VALUE,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                Expr boundExpr = new Expr.MacroArg(hole.syntheticParamName(), ValueType.DOUBLE);
                return new SpineStageView.DynamicDoubleRangeSlot(
                        argName, sampleRange, boundExpr, boundExpr, true, true, rawType);
            }

            if (minNode == null && maxNode == null) {
                return null;
            }
            Double staticMin = (minNode instanceof FrozenConst fc && fc.value() instanceof Double dv) ? dv : null;
            Double staticMax = (maxNode instanceof FrozenConst fc && fc.value() instanceof Double dv) ? dv : null;
            if ((minNode != null && staticMin == null && !(minNode instanceof HoleLeaf))
                    || (maxNode != null && staticMax == null && !(maxNode instanceof HoleLeaf))) {
                return null;
            }
            if (disallowNegative && ((staticMin != null && staticMin < 0.0) || (staticMax != null && staticMax < 0.0))) {
                return null;
            }

            Expr minExpr = null;
            SpineHoleSpec minHole = null;
            if (staticMin != null) {
                minExpr = Expr.Const.ofDouble(staticMin);
            } else if (minNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                double upperCap = staticMax != null ? staticMax : Double.MAX_VALUE;
                minHole = addHole(
                        SpineHoleSpec.HoleKind.DOUBLE, hl, exactVar, exactVarName, '\0',
                        0L, 0L, floorMin, upperCap,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                minExpr = new Expr.MacroArg(minHole.syntheticParamName(), ValueType.DOUBLE);
            }

            Expr maxExpr = null;
            SpineHoleSpec maxHole = null;
            if (staticMax != null) {
                maxExpr = Expr.Const.ofDouble(staticMax);
            } else if (maxNode instanceof HoleLeaf hl) {
                if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                    return null;
                }
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                double lowerCap = staticMin != null ? Math.max(floorMin, staticMin) : floorMin;
                maxHole = addHole(
                        SpineHoleSpec.HoleKind.DOUBLE, hl, exactVar, exactVarName, '\0',
                        0L, 0L, lowerCap, Double.MAX_VALUE,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                maxExpr = new Expr.MacroArg(maxHole.syntheticParamName(), ValueType.DOUBLE);
            }

            if (minHole == null && maxHole == null) {
                return null;
            }
            if (minHole != null && maxHole != null) {
                guards.add(new SpineGuardSpec.RangeOrderGuard(minHole.holeIndex(), maxHole.holeIndex(), true));
            }
            return new SpineStageView.DynamicDoubleRangeSlot(
                    argName, sampleRange, minExpr, maxExpr, minExpr != null, maxExpr != null, rawType);
        }

        private SpineStageView.DynamicSelectorSlot decomposePartialEntitySelector(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                WrappedActionNode selWa
        ) {
            if (selWa.bindings().size() != 1 || !(selWa.bindings().getFirst() instanceof SingleBinding outerSb)) {
                return null;
            }
            if (!EntitySelectorPackratGrammar.SELECTOR_AT.name().equals(outerSb.atom().name())
                    || !(outerSb.valueNode() instanceof WrappedActionNode atWa)) {
                return null;
            }
            hoistWrappedNodeGuards(atWa);

            Character selectorKind = null;
            SpineNode optsBlockNode = null;
            for (ScopeBinding b : atWa.bindings()) {
                if (!(b instanceof SingleBinding sb)) return null;
                String an = sb.atom().name();
                if (EntitySelectorPackratGrammar.SELECTOR_KIND.name().equals(an)) {
                    if (sb.valueNode() instanceof FrozenConst fc && fc.value() instanceof Character ch) {
                        selectorKind = ch;
                    } else {
                        return null; // dynamic `@$(kind)` stays polymorphic
                    }
                } else if (EntitySelectorPackratGrammar.SELECTOR_OPTIONS_BLOCK.name().equals(an)) {
                    optsBlockNode = sb.valueNode();
                }
            }
            if (selectorKind == null || !(optsBlockNode instanceof WrappedActionNode blockWa)) {
                return null;
            }
            hoistWrappedNodeGuards(blockWa);

            List<EntitySelectorPackratGrammar.SelectorOption> staticOpts = new ArrayList<>();
            List<SpineStageView.DynamicSelectorSlot.DynamicClause> dynClauses = new ArrayList<>();

            for (ScopeBinding b : blockWa.bindings()) {
                if (b instanceof MarkerBinding mb && mb.constantValue() instanceof List<?> rawList) {
                    for (Object o : rawList) {
                        if (!(o instanceof EntitySelectorPackratGrammar.SelectorOption so)) return null;
                        staticOpts.add(so);
                    }
                } else if (b instanceof FixedListBinding flb) {
                    Object[] templateArr = flb.frozenTemplateArray();
                    int[] dynIndices = flb.dynamicSlotIndices();
                    List<SpineNode> dynNodes = flb.dynamicElementNodes();
                    int dPos = 0;
                    for (int i = 0; i < templateArr.length; i++) {
                        if (dPos < dynIndices.length && dynIndices[dPos] == i) {
                            if (!decomposeSelectorOptionNode(
                                    argName, sampleRange, rawType, dynNodes.get(dPos++), staticOpts, dynClauses)) {
                                return null;
                            }
                        } else {
                            if (!(templateArr[i] instanceof EntitySelectorPackratGrammar.SelectorOption so)) {
                                return null;
                            }
                            staticOpts.add(so);
                        }
                    }
                } else {
                    return null;
                }
            }

            if (dynClauses.isEmpty()) {
                return null;
            }

            EntitySelectorPackratGrammar.ParsedSelector.AtSelector staticBaseAst =
                    new EntitySelectorPackratGrammar.ParsedSelector.AtSelector(selectorKind, staticOpts);
            SelectorPlan staticBasePlan;
            try {
                staticBasePlan = staticBaseAst.toSelectorPlan();
            } catch (RuntimeException ex) {
                return null;
            }

            EntitySelectorPackratGrammar.StaticSelectorHints baseHints = staticBaseAst.toStaticHints();
            String staticPosType = baseHints.staticPositiveType();
            boolean hasLimit = baseHints.hasLimit();
            Integer staticLimit = baseHints.staticLimit();
            String sortKind = baseHints.sortKind();
            boolean hasNbt = baseHints.hasNbt();
            boolean hasScores = baseHints.hasScores();
            boolean hasPredOrCold = baseHints.hasPredicateOrColdOption();
            boolean hasOriginOverride = baseHints.hasStaticOriginOverride();
            boolean readsPos = baseHints.readsPosition();
            boolean readsRot = baseHints.readsRotation();
            boolean readsTags = baseHints.readsTags();
            boolean allDynPureFilters = true;

            for (SpineStageView.DynamicSelectorSlot.DynamicClause dc : dynClauses) {
                switch (dc) {
                    case SpineStageView.DynamicSelectorSlot.TagClause ignored -> readsTags = true;
                    case SpineStageView.DynamicSelectorSlot.DistanceClause ignored -> readsPos = true;
                    case SpineStageView.DynamicSelectorSlot.TypeClause ignored -> {
                        allDynPureFilters = false;
                        // Dynamic type overrides/widens static type unless static positive type already pinned it
                        if (staticPosType == null && (selectorKind == 'r')) {
                            staticPosType = null;
                        }
                    }
                    case SpineStageView.DynamicSelectorSlot.NameClause ignored -> {}
                    case SpineStageView.DynamicSelectorSlot.LimitClause ignored -> {
                        hasLimit = true;
                        staticLimit = null;
                        allDynPureFilters = false;
                    }
                    case SpineStageView.DynamicSelectorSlot.NbtClause ignored -> {
                        hasNbt = true;
                        readsTags = true;
                        allDynPureFilters = false;
                    }
                    case SpineStageView.DynamicSelectorSlot.ScoreClause ignored -> hasScores = true;
                    case SpineStageView.DynamicSelectorSlot.CoordClause cc -> {
                        readsPos = true;
                        if ("x".equals(cc.axis()) || "y".equals(cc.axis()) || "z".equals(cc.axis())) {
                            hasOriginOverride = true;
                        }
                        allDynPureFilters = false;
                    }
                    case SpineStageView.DynamicSelectorSlot.RawClause rc -> {
                        hasPredOrCold = true;
                        if ("x_rotation".equals(rc.optionName()) || "y_rotation".equals(rc.optionName())) {
                            readsRot = true;
                        }
                        allDynPureFilters = false;
                    }
                }
            }

            // Fail closed on playersOnly / single EntityArgument when dynamic clauses could violate constraints
            // (for example, dynamic `type=$(t)` on `playersOnly` or dynamic `limit=$(lim)` on `single`)
            if (unpacker.isPlayersOnlyEntityArgumentType(rawType)
                    && (selectorKind == 'e' || selectorKind == 'n')) {
                // `EntityArgument.player()` / `players()` rejects `@e` / `@n` unless type is player!
                return null;
            }
            if (unpacker.isSingleEntityArgumentType(rawType)
                    && selectorKind != 's' && selectorKind != 'p' && selectorKind != 'r' && selectorKind != 'n'
                    && (staticLimit == null || staticLimit != 1)) {
                return null;
            }

            EntitySelectorPackratGrammar.StaticSelectorHints mergedHints =
                    new EntitySelectorPackratGrammar.StaticSelectorHints(
                            selectorKind,
                            staticPosType,
                            baseHints.staticTags(),
                            false,
                            hasLimit,
                            staticLimit,
                            sortKind,
                            hasNbt,
                            hasScores,
                            hasPredOrCold,
                            allDynPureFilters,
                            hasOriginOverride,
                            readsPos,
                            readsRot,
                            readsTags
                    );

            return new SpineStageView.DynamicSelectorSlot(
                    argName, sampleRange, selectorKind, staticBasePlan, dynClauses, mergedHints, rawType);
        }

        private boolean decomposeSelectorOptionNode(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                SpineNode optNode,
                List<EntitySelectorPackratGrammar.SelectorOption> staticOptsOut,
                List<SpineStageView.DynamicSelectorSlot.DynamicClause> dynClausesOut
        ) {
            if (optNode instanceof FrozenConst fc && fc.value() instanceof EntitySelectorPackratGrammar.SelectorOption so) {
                staticOptsOut.add(so);
                return true;
            }
            if (!(optNode instanceof WrappedActionNode optWa)) {
                return false;
            }
            // Unwrap outer SELECTOR_OPTION alternative wrapper
            WrappedActionNode inner = optWa;
            if (EntitySelectorPackratGrammar.SELECTOR_OPTION.name().equals(optWa.ruleName().name())) {
                if (optWa.bindings().size() != 1 || !(optWa.bindings().getFirst() instanceof SingleBinding sb)) {
                    return false;
                }
                hoistWrappedNodeGuards(optWa);
                if (sb.valueNode() instanceof FrozenConst fc
                        && fc.value() instanceof EntitySelectorPackratGrammar.SelectorOption so) {
                    staticOptsOut.add(so);
                    return true;
                }
                if (sb.valueNode() instanceof WrappedActionNode w) {
                    inner = w;
                } else if (sb.valueNode() instanceof HoleLeaf hl
                        && EntitySelectorPackratGrammar.OPT_OPAQUE.name().equals(hl.rule().name().name())) {
                    return decomposeOpaqueSelectorOptionHole(hl, dynClausesOut);
                } else {
                    return false;
                }
            }

            String optRuleName = inner.ruleName().name();
            if (EntitySelectorPackratGrammar.OPT_TAG.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                boolean neg = false;
                SpineNode valNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (!(b instanceof SingleBinding sb)) return false;
                    if (EntitySelectorPackratGrammar.OPT_NEGATED.name().equals(sb.atom().name())) {
                        if (sb.valueNode() instanceof FrozenConst fc && Boolean.TRUE.equals(fc.value())) {
                            neg = true;
                        } else {
                            return false;
                        }
                    } else if (EntitySelectorPackratGrammar.SELECTOR_TAG_VALUE.name().equals(sb.atom().name())) {
                        valNode = sb.valueNode();
                    }
                }
                if (valNode instanceof FrozenConst fc && fc.value() instanceof String s) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.TagOpt(s, neg));
                    return true;
                }
                if (valNode instanceof HoleLeaf hl
                        && hl.startAnchor() != null && hl.endAnchor() != null && hl.maxLookaheadAnchor() != null) {
                    addEmptyVarsGuard(hl.mustBeEmptyVars());
                    int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.SELECTOR_TAG, hl, exactVar, exactVarName, '\0',
                            0L, 0L, 0.0, 0.0, false, false, false, false,
                            hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) zeroStringifySafe = false;
                    dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.TagClause(
                            new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING), neg));
                    return true;
                }
                return false;
            }

            if (EntitySelectorPackratGrammar.OPT_DISTANCE.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                SpineNode rangeNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (b instanceof SingleBinding sb
                            && ScalarPackratGrammars.DOUBLE_RANGE.name().equals(sb.atom().name())) {
                        rangeNode = sb.valueNode();
                    }
                }
                if (rangeNode instanceof FrozenConst fc && fc.value() instanceof com.mcfjit.ir.model.DoubleRange dr) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.DistanceOpt(dr));
                    return true;
                }
                if (rangeNode instanceof WrappedActionNode rangeWa) {
                    SpineStageView.DynamicDoubleRangeSlot drs =
                            decomposePartialDoubleRange(argName, sampleRange, rawType, rangeWa, true);
                    if (drs == null) return false;
                    hoistWrappedNodeGuards(rangeWa);
                    dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.DistanceClause(
                            drs.minExpr(), drs.maxExpr(), drs.hasMin(), drs.hasMax()));
                    return true;
                }
                return false;
            }

            if (EntitySelectorPackratGrammar.OPT_TYPE.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                boolean neg = false;
                SpineNode resNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (!(b instanceof SingleBinding sb)) return false;
                    if (EntitySelectorPackratGrammar.OPT_NEGATED.name().equals(sb.atom().name())) {
                        if (sb.valueNode() instanceof FrozenConst fc && Boolean.TRUE.equals(fc.value())) {
                            neg = true;
                        } else {
                            return false;
                        }
                    } else if (ScalarPackratGrammars.RESOURCE_OR_TAG.name().equals(sb.atom().name())) {
                        resNode = sb.valueNode();
                    }
                }
                if (resNode instanceof FrozenConst fc
                        && fc.value() instanceof ScalarPackratGrammars.ParsedResourceId pr) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.TypeOpt(pr, neg));
                    return true;
                }
                if (resNode instanceof WrappedActionNode resWa) {
                    SpineStageView.DynamicResourceIdSlot rs =
                            decomposePartialResourceId(argName, sampleRange, rawType, resWa);
                    if (rs == null) return false;
                    hoistWrappedNodeGuards(resWa);
                    dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.TypeClause(
                            rs.nsExpr(), rs.pathExpr(), rs.isTag(), neg));
                    return true;
                }
                return false;
            }

            if (EntitySelectorPackratGrammar.OPT_LIMIT.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                SpineNode limNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (b instanceof SingleBinding sb
                            && EntitySelectorPackratGrammar.SELECTOR_POSITIVE_INT.name().equals(sb.atom().name())) {
                        limNode = sb.valueNode();
                    }
                }
                if (limNode instanceof FrozenConst fc && fc.value() instanceof Integer iv) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.LimitOpt(iv));
                    return true;
                }
                if (limNode instanceof HoleLeaf hl
                        && hl.startAnchor() != null && hl.endAnchor() != null && hl.maxLookaheadAnchor() != null) {
                    addEmptyVarsGuard(hl.mustBeEmptyVars());
                    int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                            1L, Integer.MAX_VALUE, 0.0, 0.0, false, false, false, false,
                            hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) zeroStringifySafe = false;
                    dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.LimitClause(
                            new Expr.MacroArg(hole.syntheticParamName(), ValueType.INT)));
                    return true;
                }
                return false;
            }

            if (EntitySelectorPackratGrammar.OPT_NAME.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                boolean neg = false;
                SpineNode nameNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (!(b instanceof SingleBinding sb)) return false;
                    if (EntitySelectorPackratGrammar.OPT_NEGATED.name().equals(sb.atom().name())) {
                        if (sb.valueNode() instanceof FrozenConst fc && Boolean.TRUE.equals(fc.value())) {
                            neg = true;
                        } else {
                            return false;
                        }
                    } else if (EntitySelectorPackratGrammar.SELECTOR_NAME_VALUE.name().equals(sb.atom().name())) {
                        nameNode = sb.valueNode();
                    }
                }
                if (nameNode instanceof FrozenConst fc
                        && fc.value() instanceof EntitySelectorPackratGrammar.ParsedName pn) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.NameOpt(pn, neg));
                    return true;
                }
                if (nameNode instanceof WrappedActionNode nameWa
                        && nameWa.bindings().size() == 1
                        && nameWa.bindings().getFirst() instanceof SingleBinding sb
                        && sb.valueNode() instanceof HoleLeaf hl
                        && hl.startAnchor() != null && hl.endAnchor() != null && hl.maxLookaheadAnchor() != null) {
                    hoistWrappedNodeGuards(nameWa);
                    addEmptyVarsGuard(hl.mustBeEmptyVars());
                    boolean quoted = EntitySelectorPackratGrammar.SELECTOR_NAME_QUOTED.name().equals(sb.atom().name());
                    int exactVar = quoted ? -1 : findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    SpineHoleSpec hole = addHole(
                            quoted ? SpineHoleSpec.HoleKind.QUOTABLE_STRING : SpineHoleSpec.HoleKind.SELECTOR_TAG,
                            hl, exactVar, exactVarName, '\0',
                            0L, 0L, 0.0, 0.0, false, false, false, false,
                            hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) zeroStringifySafe = false;
                    dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.NameClause(
                            new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING), neg));
                    return true;
                }
                return false;
            }

            if (EntitySelectorPackratGrammar.OPT_NBT.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                boolean neg = false;
                SpineNode nbtNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (!(b instanceof SingleBinding sb)) return false;
                    if (EntitySelectorPackratGrammar.OPT_NEGATED.name().equals(sb.atom().name())) {
                        if (sb.valueNode() instanceof FrozenConst fc && Boolean.TRUE.equals(fc.value())) {
                            neg = true;
                        } else {
                            return false;
                        }
                    } else if (SnbtPackratGrammar.SNBT_COMPOUND.name().equals(sb.atom().name())) {
                        nbtNode = sb.valueNode();
                    }
                }
                if (nbtNode == null) return false;
                NbtValueExpr nbtExpr = decomposePartialSnbt(nbtNode);
                if (nbtExpr == null) return false;
                if (nbtExpr instanceof NbtValueExpr.Literal lit
                        && lit.value() instanceof NbtValue.NbtCompound cmp) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.NbtOpt(cmp, neg));
                    return true;
                }
                dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.NbtClause(nbtExpr, neg));
                return true;
            }

            if (EntitySelectorPackratGrammar.OPT_SCORES.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                List<EntitySelectorPackratGrammar.ScoreEntry> staticScoreEntries = new ArrayList<>();
                for (ScopeBinding b : inner.bindings()) {
                    if (b instanceof MarkerBinding mb && mb.constantValue() instanceof List<?> rawEntries) {
                        for (Object o : rawEntries) {
                            if (!(o instanceof EntitySelectorPackratGrammar.ScoreEntry se)) return false;
                            staticScoreEntries.add(se);
                        }
                    } else if (b instanceof FixedListBinding flb) {
                        Object[] arr = flb.frozenTemplateArray();
                        int[] dynIdx = flb.dynamicSlotIndices();
                        List<SpineNode> dynNodes = flb.dynamicElementNodes();
                        int dp = 0;
                        for (int i = 0; i < arr.length; i++) {
                            if (dp < dynIdx.length && dynIdx[dp] == i) {
                                if (!decomposeSelectorScoreEntry(
                                        argName, sampleRange, rawType, dynNodes.get(dp++),
                                        staticScoreEntries, dynClausesOut)) {
                                    return false;
                                }
                            } else {
                                if (!(arr[i] instanceof EntitySelectorPackratGrammar.ScoreEntry se)) return false;
                                staticScoreEntries.add(se);
                            }
                        }
                    } else {
                        return false;
                    }
                }
                if (!staticScoreEntries.isEmpty()) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.ScoresOpt(staticScoreEntries));
                }
                return true;
            }

            if (EntitySelectorPackratGrammar.OPT_COORD.name().equals(optRuleName)) {
                hoistWrappedNodeGuards(inner);
                String axis = null;
                SpineNode valNode = null;
                for (ScopeBinding b : inner.bindings()) {
                    if (b instanceof MarkerBinding mb
                            && EntitySelectorPackratGrammar.SELECTOR_COORD_KEY.name().equals(mb.atom().name())
                            && mb.constantValue() instanceof String ax) {
                        axis = ax;
                    } else if (b instanceof SingleBinding sb
                            && EntitySelectorPackratGrammar.SELECTOR_DOUBLE.name().equals(sb.atom().name())) {
                        valNode = sb.valueNode();
                    }
                }
                if (axis == null || valNode == null) return false;
                if (valNode instanceof FrozenConst fc && fc.value() instanceof Double dv) {
                    staticOptsOut.add(new EntitySelectorPackratGrammar.SelectorOption.CoordOpt(axis, dv));
                    return true;
                }
                if (valNode instanceof HoleLeaf hl
                        && hl.startAnchor() != null && hl.endAnchor() != null && hl.maxLookaheadAnchor() != null) {
                    addEmptyVarsGuard(hl.mustBeEmptyVars());
                    int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.DOUBLE, hl, exactVar, exactVarName, '\0',
                            0L, 0L, -Double.MAX_VALUE, Double.MAX_VALUE,
                            false, false, false, false, hl.startAnchor(), hl.endAnchor()
                    );
                    if (!hole.supportsDirectUnbox()) zeroStringifySafe = false;
                    dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.CoordClause(
                            axis, new Expr.MacroArg(hole.syntheticParamName(), ValueType.DOUBLE)));
                    return true;
                }
                return false;
            }

            return false;
        }

        private boolean decomposeSelectorScoreEntry(
                String argName,
                StringRange sampleRange,
                ArgumentType<?> rawType,
                SpineNode entryNode,
                List<EntitySelectorPackratGrammar.ScoreEntry> staticEntriesOut,
                List<SpineStageView.DynamicSelectorSlot.DynamicClause> dynClausesOut
        ) {
            if (entryNode instanceof FrozenConst fc
                    && fc.value() instanceof EntitySelectorPackratGrammar.ScoreEntry se) {
                staticEntriesOut.add(se);
                return true;
            }
            if (!(entryNode instanceof WrappedActionNode entryWa)
                    || !EntitySelectorPackratGrammar.OPT_SCORE_ENTRY.name().equals(entryWa.ruleName().name())) {
                return false;
            }
            hoistWrappedNodeGuards(entryWa);
            SpineNode objNode = null;
            SpineNode rangeNode = null;
            for (ScopeBinding b : entryWa.bindings()) {
                if (!(b instanceof SingleBinding sb)) return false;
                String an = sb.atom().name();
                if (EntitySelectorPackratGrammar.SCORE_OBJECTIVE.name().equals(an)) {
                    objNode = sb.valueNode();
                } else if (ScalarPackratGrammars.SCORE_RANGE.name().equals(an)) {
                    rangeNode = sb.valueNode();
                }
            }
            if (objNode == null || rangeNode == null) return false;

            Expr objExpr;
            String staticObj = null;
            if (objNode instanceof FrozenConst fc && fc.value() instanceof String s) {
                staticObj = s;
                objExpr = Expr.Const.ofString(s);
            } else if (objNode instanceof HoleLeaf hl
                    && hl.startAnchor() != null && hl.endAnchor() != null && hl.maxLookaheadAnchor() != null) {
                addEmptyVarsGuard(hl.mustBeEmptyVars());
                int exactVar = findSafeExactVarSlot(hl.startAnchor(), hl.endAnchor());
                String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.SINGLE_WORD, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0, false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                if (!hole.supportsDirectUnbox()) zeroStringifySafe = false;
                objExpr = new Expr.MacroArg(hole.syntheticParamName(), ValueType.STRING);
            } else {
                return false;
            }

            if (rangeNode instanceof FrozenConst fc && fc.value() instanceof com.mcfjit.ir.model.ScoreRange sr) {
                if (staticObj != null) {
                    staticEntriesOut.add(new EntitySelectorPackratGrammar.ScoreEntry(staticObj, sr));
                    return true;
                }
                Expr minE = sr.min() != null ? Expr.Const.ofInt(sr.min()) : null;
                Expr maxE = sr.max() != null ? Expr.Const.ofInt(sr.max()) : null;
                dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.ScoreClause(
                        objExpr, minE, maxE, minE != null, maxE != null));
                return true;
            }
            if (rangeNode instanceof WrappedActionNode rangeWa) {
                SpineStageView.DynamicScoreRangeSlot srs =
                        decomposePartialScoreRange(argName, sampleRange, rawType, rangeWa);
                if (srs == null) return false;
                hoistWrappedNodeGuards(rangeWa);
                dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.ScoreClause(
                        objExpr, srs.minExpr(), srs.maxExpr(), srs.hasMin(), srs.hasMax()));
                return true;
            }
            return false;
        }

        private boolean decomposeOpaqueSelectorOptionHole(
                HoleLeaf hl,
                List<SpineStageView.DynamicSelectorSlot.DynamicClause> dynClausesOut
        ) {
            if (hl.startAnchor() == null || hl.endAnchor() == null || hl.maxLookaheadAnchor() == null) {
                return false;
            }
            int s = hl.startAnchor().resolve(segStarts, sampleLen);
            int e = hl.endAnchor().resolve(segStarts, sampleLen);
            if (s < 0 || e > sampleLen || e <= s) return false;
            String slice = sampleText.substring(s, e);
            int eq = slice.indexOf('=');
            if (eq <= 0) return false;
            String optName = slice.substring(0, eq).trim();
            addEmptyVarsGuard(hl.mustBeEmptyVars());
            SpineHoleSpec hole = addHole(
                    SpineHoleSpec.HoleKind.PARSED_VALUE, hl, -1, null, '\0',
                    0L, 0L, 0.0, 0.0, false, false, false, false,
                    hl.startAnchor(), hl.endAnchor()
            );
            if (!hole.supportsDirectUnbox()) zeroStringifySafe = false;
            dynClausesOut.add(new SpineStageView.DynamicSelectorSlot.RawClause(
                    optName, new Expr.MacroArg(hole.syntheticParamName(), ValueType.OBJECT)));
            return true;
        }

        /**
         * Same as {@link #findExactVarSlot}, additionally requiring the span NOT to be immediately
         * followed by an adjacent variable ({@code seg[v+1].isEmpty() && v < templateVars.size() - 1})
         * so direct scalar/sub-segment unboxing is 100% sound.
         */
        private int findSafeExactVarSlot(PosAnchor startAnchor, PosAnchor endAnchor) {
            int v = findExactVarSlot(startAnchor, endAnchor);
            if (v < 0) {
                return -1;
            }
            if (templateSegments.get(v + 1).isEmpty() && v < templateVars.size() - 1) {
                return -1;
            }
            return v;
        }

        // ---- Guard & Anchor Utilities (100% Grammar-Agnostic) ----

        private void hoistWrappedNodeGuards(WrappedActionNode wa) {
            addEmptyVarsGuard(wa.mustBeEmptyVars());
            for (NegativeRuleGuard ng : wa.preGuards()) {
                char[] firstChars = FirstCharSpaceAnalyzer.possibleFirstChars(ng.rule());
                PosAnchor anchor = ng.startAnchor();
                if (firstChars != null && anchor != null && !anchor.isEofPlusOne()) {
                    int sIdx = anchor.segIdx();
                    int locOff = anchor.localOffset();
                    String seg = templateSegments.get(sIdx);
                    if (locOff < seg.length()) {
                        if (!containsChar(firstChars, seg.charAt(locOff))) {
                            // Statically impossible for `ng.rule()` to match at this static char.
                            continue;
                        }
                    } else if (locOff == seg.length() && sIdx < templateVars.size()) {
                        // Grammar-agnostic self-consistency check: if the training sample itself starts
                        // with a character inside `firstChars` (e.g. shared first-char PEG alternatives),
                        // a first-char-only guard would reject its own shape -> use local guard window!
                        int samplePos = anchor.resolve(segStarts, sampleLen);
                        boolean sampleStartsWithForbidden = samplePos >= 0
                                && samplePos < sampleLen
                                && containsChar(firstChars, sampleText.charAt(samplePos));
                        if (!sampleStartsWithForbidden) {
                            // Variable boundary with finite non-nullable first-char set -> 1-cycle check!
                            guards.add(new SpineGuardSpec.NegativeRuleGuardEntry(
                                    ng, sIdx, firstChars, computeEmptyNextChar(sIdx), null));
                            continue;
                        }
                    }
                }
                LocalSpanSpec localWin = LocalSpanSpec.tryCreateGuardWindow(template, anchor);
                guards.add(new SpineGuardSpec.NegativeRuleGuardEntry(ng, -1, null, -2, localWin));
                if (localWin == null) {
                    zeroStringifySafe = false;
                }
            }
            for (StaticSliceGuard sg : wa.staticGuards()) {
                PosAnchor anchor = sg.startAnchor();
                if (anchor != null && !anchor.isEofPlusOne()) {
                    int sIdx = anchor.segIdx();
                    int locOff = anchor.localOffset();
                    String seg = templateSegments.get(sIdx);
                    if (sg.requireNotWhitespace()) {
                        if (locOff < seg.length()) {
                            if (!Character.isWhitespace(seg.charAt(locOff))) {
                                continue;
                            }
                        } else if (locOff == seg.length() && sIdx < templateVars.size()) {
                            guards.add(new SpineGuardSpec.StaticSliceGuardEntry(
                                    sg, sIdx, computeEmptyNextChar(sIdx), null));
                            continue;
                        }
                    } else {
                        String expected = sg.expectedSlice();
                        if (locOff + expected.length() <= seg.length()
                                && seg.regionMatches(locOff, expected, 0, expected.length())) {
                            // Statically verified inside a single static template segment!
                            continue;
                        }
                    }
                }
                LocalSpanSpec localWin = LocalSpanSpec.tryCreateGuardWindow(template, anchor);
                guards.add(new SpineGuardSpec.StaticSliceGuardEntry(sg, -1, -2, localWin));
                if (localWin == null) {
                    zeroStringifySafe = false;
                }
            }
            for (SpineNode ign : wa.ignoredChildren()) {
                if (!(ign instanceof FrozenConst)) {
                    PosAnchor ignStart = startAnchorOf(ign);
                    PosAnchor ignEnd = endAnchorOf(ign);
                    LocalSpanSpec localSpan = null;
                    if (ign instanceof HoleLeaf hl) {
                        localSpan = LocalSpanSpec.tryCreate(template, ignStart, ignEnd);
                        if (localSpan != null) {
                            addEmptyVarsGuard(hl.mustBeEmptyVars());
                        }
                    } else if (ign instanceof WrappedActionNode ignWa) {
                        localSpan = LocalSpanSpec.tryCreate(template, ignStart, ignEnd);
                        if (localSpan != null) {
                            addEmptyVarsGuard(ignWa.mustBeEmptyVars());
                        }
                    }
                    guards.add(new SpineGuardSpec.DynamicIgnoredNodeGuard(ign, localSpan));
                    if (localSpan == null) {
                        zeroStringifySafe = false;
                    }
                }
            }
        }

        /**
         * Determines what character sits at the start of variable slot {@code varIdx} if that
         * variable expands to {@code ""}:
         * <ul>
         *   <li>{@code >= 0}: concrete compile-time char {@code seg[varIdx + 1].charAt(0)}</li>
         *   <li>{@code -1}: EOF (trailing segment is empty and {@code varIdx} is the last variable)</li>
         *   <li>{@code -2}: adjacent variable {@code $(varIdx+1)} follows immediately (fail-closed deopt on empty)</li>
         * </ul>
         */
        private int computeEmptyNextChar(int varIdx) {
            String nextSeg = templateSegments.get(varIdx + 1);
            if (!nextSeg.isEmpty()) {
                return nextSeg.charAt(0);
            }
            return (varIdx == templateVars.size() - 1) ? -1 : -2;
        }

        private static boolean containsChar(char[] chars, char target) {
            for (int i = 0; i < chars.length; i++) {
                if (chars[i] == target) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Returns {@code true} iff {@code startAnchor} starts inside static text (before any space)
         * whose static prefix cannot match the beginning of ANY key in {@code litBranches}.
         */
        private boolean isSiblingLiteralStaticallyDisjoint(PosAnchor startAnchor, Map<String, ?> litBranches) {
            if (startAnchor == null || startAnchor.isEofPlusOne()) {
                return false;
            }
            int sIdx = startAnchor.segIdx();
            int locOff = startAnchor.localOffset();
            String seg = templateSegments.get(sIdx);
            if (locOff >= seg.length()) {
                return false;
            }
            if (seg.indexOf(' ', locOff) >= 0) {
                return false;
            }
            String staticPrefix = seg.substring(locOff);
            for (String litKey : litBranches.keySet()) {
                if (litKey.startsWith(staticPrefix)) {
                    return false;
                }
            }
            return true;
        }

        /**
         * Returns variable index {@code v} iff {@code startAnchor} sits at the exact start of
         * {@code $(var_v)} AND {@code seg[v + 1]} starts with {@code ' '} or sits at EOF, meaning
         * the space-delimited first word at {@code startAnchor} is determined solely by {@code $(var_v)}.
         */
        private int findSpaceOrEofDelimitedVarStart(PosAnchor startAnchor) {
            if (startAnchor == null || startAnchor.isEofPlusOne()) {
                return -1;
            }
            int v = startAnchor.segIdx();
            if (v < 0 || v >= templateVars.size()) {
                return -1;
            }
            if (startAnchor.localOffset() != templateSegments.get(v).length()) {
                return -1;
            }
            String nextSeg = templateSegments.get(v + 1);
            if (nextSeg.isEmpty()) {
                return (v == templateVars.size() - 1) ? v : -1;
            }
            return nextSeg.charAt(0) == ' ' ? v : -1;
        }

        private void addEmptyVarsGuard(int[] emptyVars) {
            if (emptyVars != null && emptyVars.length > 0) {
                guards.add(new SpineGuardSpec.EmptyVarsGuard(emptyVars));
            }
        }

        private void addPermissionGuard(CommandNode<?> node) {
            if (node != null && seenPermNodes.add(node)) {
                guards.add(new SpineGuardSpec.NodePermissionGuard(node));
            }
        }

        private SpineHoleSpec addHole(
                SpineHoleSpec.HoleKind kind,
                SpineNode sourceNode,
                int exactVarIndex,
                String exactVarName,
                char staticPrefixChar,
                long minIntOrLong,
                long maxIntOrLong,
                double minDouble,
                double maxDouble,
                boolean expectedRelative,
                boolean expectedLocal,
                boolean centerCorrect,
                boolean intCoords,
                PosAnchor startAnchor,
                PosAnchor endAnchor
        ) {
            LocalSpanSpec localSpan = LocalSpanSpec.tryCreate(template, startAnchor, endAnchor);
            SpineHoleSpec spec = new SpineHoleSpec(
                    holeIndexOffset + holes.size(),
                    kind,
                    sourceNode,
                    exactVarIndex,
                    exactVarName,
                    staticPrefixChar,
                    minIntOrLong,
                    maxIntOrLong,
                    minDouble,
                    maxDouble,
                    expectedRelative,
                    expectedLocal,
                    centerCorrect,
                    intCoords,
                    startAnchor,
                    endAnchor,
                    localSpan
            );
            holes.add(spec);
            return spec;
        }

        /**
         * Returns variable index {@code v} iff {@code startAnchor} is the exact end of {@code seg[v]}
         * and {@code endAnchor} is offset {@code 0} of {@code seg[v + 1]} (i.e. span == {@code $(var_v)}).
         */
        private int findExactVarSlot(PosAnchor startAnchor, PosAnchor endAnchor) {
            if (startAnchor == null || endAnchor == null
                    || startAnchor.isEofPlusOne() || endAnchor.isEofPlusOne()) {
                return -1;
            }
            int v = startAnchor.segIdx();
            if (v < 0 || v >= templateVars.size()) {
                return -1;
            }
            if (endAnchor.segIdx() != v + 1 || endAnchor.localOffset() != 0) {
                return -1;
            }
            if (startAnchor.localOffset() != templateSegments.get(v).length()) {
                return -1;
            }
            return v;
        }

        /**
         * Returns variable index {@code v} iff {@code startAnchor} sits 1 character before the end of
         * {@code seg[v]} matching {@code expectedPrefix} (e.g. {@code '~'} or {@code '^'}) and
         * {@code endAnchor} is offset {@code 0} of {@code seg[v + 1]} (i.e. span == {@code ~$(var_v)}).
         */
        private int findPrefixedExactVarSlot(PosAnchor startAnchor, PosAnchor endAnchor, char expectedPrefix) {
            if (startAnchor == null || endAnchor == null
                    || startAnchor.isEofPlusOne() || endAnchor.isEofPlusOne()) {
                return -1;
            }
            int v = startAnchor.segIdx();
            if (v < 0 || v >= templateVars.size()) {
                return -1;
            }
            if (endAnchor.segIdx() != v + 1 || endAnchor.localOffset() != 0) {
                return -1;
            }
            String seg = templateSegments.get(v);
            if (seg.isEmpty() || startAnchor.localOffset() != seg.length() - 1) {
                return -1;
            }
            return seg.charAt(seg.length() - 1) == expectedPrefix ? v : -1;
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

        private static PosAnchor endAnchorOf(SpineNode node) {
            return switch (node) {
                case FrozenConst fc -> fc.endAnchor();
                case HoleLeaf hl -> hl.endAnchor();
                case WrappedActionNode wa -> wa.endAnchor();
                case BrigadierLiteralStep bl -> bl.endAnchor();
                case BrigadierArgStep ba -> ba.argEndAnchor();
            };
        }

        private static <T> void truncateList(List<T> list, int size) {
            for (int i = list.size() - 1; i >= size; i--) {
                list.remove(i);
            }
        }
    }

    private static final class StageAcc<S> {
        final List<ParsedCommandNode<S>> nodes = new ArrayList<>();
        CommandNode<S> rootNode;
        Command<S> command;
        RedirectModifier<S> redirectModifier;
        boolean forks;
        final Map<String, Object> staticArgs = new LinkedHashMap<>();
        final Map<String, SpineHoleSpec> dynamicHoles = new LinkedHashMap<>();
        final Map<String, CoordExpr> dynamicCoords = new LinkedHashMap<>();
        final Map<String, RotExpr> dynamicRots = new LinkedHashMap<>();
        final Map<String, NbtValueExpr> dynamicNbts = new LinkedHashMap<>();
        final Map<String, SpineStageView.DynamicArgSlot> dynamicArgSlots = new LinkedHashMap<>();

        void setRootNodeIfAbsent(CommandNode<S> root) {
            if (this.rootNode == null && root != null) {
                this.rootNode = root;
            }
        }

        void setTerminalMetadata(CommandNode<S> lastNode) {
            if (lastNode != null) {
                this.command = lastNode.getCommand();
                this.redirectModifier = lastNode.getRedirectModifier();
                this.forks = lastNode.isFork();
            }
        }

        void setTerminalMetadata(Command<S> command, RedirectModifier<S> redirectModifier, boolean forks) {
            this.command = command;
            this.redirectModifier = redirectModifier;
            this.forks = forks;
        }

        void addNode(ParsedCommandNode<S> pn) {
            nodes.add(pn);
        }

        SpineStageView<S> build(String sampleText, CommandContext<S> frozenLeafCtx) {
            StringRange range = nodes.isEmpty()
                    ? StringRange.at(0)
                    : new StringRange(nodes.getFirst().getRange().getStart(), nodes.getLast().getRange().getEnd());
            return new SpineStageView<>(
                    nodes,
                    sampleText,
                    range,
                    rootNode,
                    command,
                    redirectModifier,
                    forks,
                    staticArgs,
                    dynamicHoles,
                    dynamicCoords,
                    dynamicRots,
                    dynamicNbts,
                    dynamicArgSlots,
                    frozenLeafCtx
            );
        }
    }
}
