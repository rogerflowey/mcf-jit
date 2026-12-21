package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedArg;
import com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode;
import com.mcfjit.frontend.packrat.brigadier.RelativeStage;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.grammar.CoordsPackratGrammar;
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
import com.mcfjit.frontend.template.ArgBinder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.CoordExpr;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.NbtValueExpr;
import com.mcfjit.ir.model.RotExpr;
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
                    guards.add(new SpineGuardSpec.LiteralWordGuard(
                            bl.expectedLiteral(),
                            bl.startAnchor(),
                            bl.endAnchor(),
                            exactVar,
                            exactVarName
                    ));
                    if (exactVar < 0) {
                        zeroStringifySafe = false;
                    }
                }

                int s = bl.startAnchor().resolve(segStarts, sampleLen);
                int e = bl.endAnchor().resolve(segStarts, sampleLen);
                currentStage.addNode(new ParsedCommandNode<>((CommandNode<S>) bl.litNode(), new StringRange(s, e)));
                lastEndAnchor = bl.endAnchor();

                if (bl.nextNode() != null) {
                    walkCommandNode(bl.nextNode(), bl.isRedirect());
                } else {
                    if (bl.litNode().getCommand() == null) {
                        failed = true;
                    }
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
                    int exactVar = findExactVarSlot(ba.startAnchor(), ba.argEndAnchor());
                    String exactVarName = exactVar >= 0 ? templateVars.get(exactVar) : null;
                    guards.add(new SpineGuardSpec.SiblingLiteralExclusionGuard(
                            ba.startAnchor(),
                            litBranches,
                            exactVar,
                            exactVarName
                    ));
                    if (exactVar < 0) {
                        zeroStringifySafe = false;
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
                    guards.add(new SpineGuardSpec.EarlierUsableArgGuard(eag, ba.startAnchor(), ba.argEndAnchor()));
                    zeroStringifySafe = false;
                }

                addPermissionGuard(ba.argNode());

                int s = ba.startAnchor().resolve(segStarts, sampleLen);
                int e = ba.argEndAnchor().resolve(segStarts, sampleLen);
                ArgumentCommandNode<S, ?> argNode = (ArgumentCommandNode<S, ?>) ba.argNode();
                currentStage.addNode(new ParsedCommandNode<>(argNode, new StringRange(s, e)));

                if (!bindArgumentNode(argNode, ba.argValueNode(), s, e)) {
                    failed = true;
                    return;
                }
                lastEndAnchor = ba.argEndAnchor();

                if (ba.nextNode() != null) {
                    walkCommandNode(ba.nextNode(), ba.isRedirect());
                } else {
                    if (ba.argNode().getCommand() == null) {
                        failed = true;
                    }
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
                for (RelativeParsedNode<S> rn : rs.nodes()) {
                    addPermissionGuard(rn.node());
                    currentStage.addNode(new ParsedCommandNode<>(
                            rn.node(),
                            new StringRange(curOffset + rn.relStart(), curOffset + rn.relEnd())
                    ));
                }
                for (RelativeParsedArg<S> ra : rs.args()) {
                    currentStage.staticArgs.put(ra.name(), ra.value());
                }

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
                currentStage.staticArgs.put(argName, fc.value());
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
                    return bindWholeNbtHole(argName, rawType, wa);
                }
                // For entity selector / score holder wrapped nodes (e.g. `@e[tag=$(t)]`), pass validated text hole
                if (spanKind == ArgSpanKind.ENTITY_SELECTOR) {
                    return bindTextTargetHole(argName, argNode, wa, argStart, argEnd);
                }
                return false;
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

            if (unwrapped instanceof IntegerArgumentType it) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.INT, hl, exactVar, exactVarName, '\0',
                        it.getMinimum(), it.getMaximum(), 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicBinders.put(argName, new ArgBinder.IntBinder<>(
                        argName, argStart, argEnd, hole.syntheticParamName(), it.getMinimum(), it.getMaximum()));
                return true;
            }
            if (unwrapped instanceof LongArgumentType lt) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.LONG, hl, exactVar, exactVarName, '\0',
                        lt.getMinimum(), lt.getMaximum(), 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicBinders.put(argName, new ArgBinder.LongBinder<>(
                        argName, argStart, argEnd, hole.syntheticParamName(), lt.getMinimum(), lt.getMaximum()));
                return true;
            }
            if (unwrapped instanceof DoubleArgumentType dt) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.DOUBLE, hl, exactVar, exactVarName, '\0',
                        0L, 0L, dt.getMinimum(), dt.getMaximum(),
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicBinders.put(argName, new ArgBinder.DoubleBinder<>(
                        argName, argStart, argEnd, hole.syntheticParamName(), dt.getMinimum(), dt.getMaximum()));
                return true;
            }
            if (unwrapped instanceof FloatArgumentType ft) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.FLOAT, hl, exactVar, exactVarName, '\0',
                        0L, 0L, ft.getMinimum(), ft.getMaximum(),
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicBinders.put(argName, new ArgBinder.FloatBinder<>(
                        argName, argStart, argEnd, hole.syntheticParamName(), ft.getMinimum(), ft.getMaximum()));
                return true;
            }
            if (unwrapped instanceof BoolArgumentType) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.BOOL, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                currentStage.dynamicBinders.put(argName, new ArgBinder.BoolBinder<>(
                        argName, argStart, argEnd, hole.syntheticParamName()));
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
                if (st.getType() == StringArgumentType.StringType.SINGLE_WORD) {
                    currentStage.dynamicBinders.put(argName, new ArgBinder.WordBinder<>(
                            argName, argStart, argEnd, hole.syntheticParamName()));
                } else {
                    currentStage.dynamicBinders.put(argName, new ArgBinder.QuotableStringBinder<>(
                            argName, argStart, argEnd, hole.syntheticParamName()));
                }
                return true;
            }

            if (spanKind == ArgSpanKind.COMPOUND_OR_NBT) {
                return bindWholeNbtHole(argName, rawType, hl);
            }
            if (spanKind == ArgSpanKind.ENTITY_SELECTOR) {
                SpineHoleSpec hole = addHole(
                        SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT, hl, exactVar, exactVarName, '\0',
                        0L, 0L, 0.0, 0.0,
                        false, false, false, false, hl.startAnchor(), hl.endAnchor()
                );
                zeroStringifySafe = false;
                currentStage.dynamicBinders.put(argName, new ArgBinder.WordBinder<>(
                        argName, argStart, argEnd, hole.syntheticParamName()));
                return true;
            }

            return false;
        }

        private boolean bindWholeNbtHole(String argName, ArgumentType<?> rawType, SpineNode nbtNode) {
            PosAnchor start = startAnchorOf(nbtNode);
            PosAnchor end = endAnchorOf(nbtNode);
            if (start == null || end == null) {
                return false;
            }
            if (nbtNode instanceof HoleLeaf hl) {
                addEmptyVarsGuard(hl.mustBeEmptyVars());
            } else if (nbtNode instanceof WrappedActionNode wa) {
                hoistWrappedNodeGuards(wa);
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
            currentStage.dynamicNbts.put(argName, new NbtValueExpr.MacroParam(hole.syntheticParamName()));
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
            zeroStringifySafe = false;
            SpineHoleSpec hole = addHole(
                    SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT, wa, -1, null, '\0',
                    0L, 0L, 0.0, 0.0,
                    false, false, false, false, wa.startAnchor(), wa.endAnchor()
            );
            currentStage.dynamicBinders.put(argName, new ArgBinder.WordBinder<>(
                    argName, argStart, argEnd, hole.syntheticParamName()));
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
                    return true;
                }
                return false;
            }

            // 3. Partial SNBT (`SNBT_COMPOUND`, `SNBT_LIST`, `SNBT_VALUE`)
            if (spanKind == ArgSpanKind.COMPOUND_OR_NBT
                    && (SnbtPackratGrammar.SNBT_COMPOUND.name().equals(ruleName)
                            || SnbtPackratGrammar.SNBT_LIST.name().equals(ruleName)
                            || SnbtPackratGrammar.SNBT_VALUE.name().equals(ruleName))) {
                int savedGuards = guards.size();
                int savedHoles = holes.size();
                boolean savedZero = zeroStringifySafe;
                for (WrappedActionNode w : wrapperChain) {
                    hoistWrappedNodeGuards(w);
                }
                NbtValueExpr expr = decomposePartialSnbt(target);
                if (expr != null) {
                    currentStage.dynamicNbts.put(argName, expr);
                    return true;
                }
                // Roll back if partial decomposition failed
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
                        || SnbtPackratGrammar.SNBT_VALUE.name().equals(name)) {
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
            // `snbt:value` alternative wrapper -> unwrap single active branch
            if (SnbtPackratGrammar.SNBT_VALUE.name().equals(ruleName)) {
                if (wa.bindings().size() == 1 && wa.bindings().getFirst() instanceof SingleBinding sb) {
                    String atomName = sb.atom().name();
                    if (SnbtPackratGrammar.SNBT_NUMBER_OR_BOOL.name().equals(atomName)
                            && sb.valueNode() instanceof HoleLeaf numHl
                            && numHl.startAnchor() != null
                            && numHl.endAnchor() != null
                            && numHl.maxLookaheadAnchor() != null) {
                        int exactVar = findExactVarSlot(numHl.startAnchor(), numHl.endAnchor());
                        if (exactVar >= 0 && isPureSnbtValuePrefixGuardSet(wa)) {
                            // A strict SNBT numeric/boolean literal NEVER starts with '{', '[', '"', '\''
                            // so Mode-1 direct unboxing satisfies all 4 earlier-alternative guards soundly!
                            addEmptyVarsGuard(wa.mustBeEmptyVars());
                            addEmptyVarsGuard(numHl.mustBeEmptyVars());
                            SpineHoleSpec hole = addHole(
                                    SpineHoleSpec.HoleKind.NBT_NUMBER,
                                    numHl,
                                    exactVar,
                                    templateVars.get(exactVar),
                                    '\0',
                                    0L, 0L, 0.0, 0.0,
                                    false, false, false, false,
                                    numHl.startAnchor(), numHl.endAnchor()
                            );
                            return new NbtValueExpr.MacroParam(hole.syntheticParamName());
                        }
                    }
                    hoistWrappedNodeGuards(wa);
                    if (SnbtPackratGrammar.SNBT_COMPOUND.name().equals(atomName)
                            || SnbtPackratGrammar.SNBT_LIST.name().equals(atomName)
                            || SnbtPackratGrammar.SNBT_NUMBER_OR_BOOL.name().equals(atomName)) {
                        return decomposePartialSnbt(sb.valueNode());
                    }
                    // Quoted / unquoted string or typed array -> treat whole snbt:value as NBT_VALUE hole
                    zeroStringifySafe = false;
                    SpineHoleSpec hole = addHole(
                            SpineHoleSpec.HoleKind.NBT_VALUE,
                            wa,
                            -1, null, '\0',
                            0L, 0L, 0.0, 0.0,
                            false, false, false, false,
                            wa.startAnchor(), wa.endAnchor()
                    );
                    return new NbtValueExpr.MacroParam(hole.syntheticParamName());
                }
                return null;
            }

            // `snbt:compound` -> decompose FixedListBinding into NbtValueExpr.MacroTemplateCompound!
            if (SnbtPackratGrammar.SNBT_COMPOUND.name().equals(ruleName)) {
                hoistWrappedNodeGuards(wa);
                Map<String, NbtValueExpr> entries = new LinkedHashMap<>();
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
                                Map.Entry<String, NbtValueExpr> dynEntry = decomposeCompoundEntry(entryNode);
                                if (dynEntry == null) {
                                    return null;
                                }
                                entries.put(dynEntry.getKey(), dynEntry.getValue());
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
                return new NbtValueExpr.MacroTemplateCompound(entries);
            }

            // `snbt:list` -> decompose FixedListBinding into NbtValueExpr.MacroTemplateList!
            if (SnbtPackratGrammar.SNBT_LIST.name().equals(ruleName)) {
                int holesBefore = holes.size();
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
                hoistWrappedNodeGuardsSkippingSubsumedNotWhitespace(wa, holesBefore);
                return new NbtValueExpr.MacroTemplateList(elements);
            }

            return null;
        }

        private Map.Entry<String, NbtValueExpr> decomposeCompoundEntry(SpineNode entryNode) {
            if (!(entryNode instanceof WrappedActionNode entryWa)
                    || !SnbtPackratGrammar.SNBT_COMPOUND_ENTRY.name().equals(entryWa.ruleName().name())) {
                return null;
            }
            String frozenKey = null;
            SpineNode valueNode = null;
            for (ScopeBinding b : entryWa.bindings()) {
                if (b instanceof SingleBinding sb) {
                    if (SnbtPackratGrammar.SNBT_KEY.name().equals(sb.atom().name())) {
                        if (sb.valueNode() instanceof FrozenConst fc && fc.value() instanceof String k) {
                            frozenKey = k;
                        } else {
                            // Dynamic compound key cannot be represented in MacroTemplateCompound -> fail closed
                            return null;
                        }
                    } else if (SnbtPackratGrammar.SNBT_VALUE.name().equals(sb.atom().name())) {
                        valueNode = sb.valueNode();
                    }
                }
            }
            if (frozenKey == null || valueNode == null) {
                return null;
            }
            int holesBefore = holes.size();
            NbtValueExpr valExpr = decomposePartialSnbt(valueNode);
            if (valExpr == null) {
                return null;
            }
            hoistWrappedNodeGuardsSkippingSubsumedNotWhitespace(entryWa, holesBefore);
            return Map.entry(frozenKey, valExpr);
        }

        // ---- Guard & Anchor Utilities ----

        private boolean isPureSnbtValuePrefixGuardSet(WrappedActionNode wa) {
            if (!wa.staticGuards().isEmpty()) {
                return false;
            }
            for (SpineNode ign : wa.ignoredChildren()) {
                if (!(ign instanceof FrozenConst)) {
                    return false;
                }
            }
            for (NegativeRuleGuard ng : wa.preGuards()) {
                String rn = ng.rule().name().name();
                if (!SnbtPackratGrammar.SNBT_COMPOUND.name().equals(rn)
                        && !SnbtPackratGrammar.SNBT_TYPED_ARRAY.name().equals(rn)
                        && !SnbtPackratGrammar.SNBT_LIST.name().equals(rn)
                        && !SnbtPackratGrammar.SNBT_QUOTED_STRING.name().equals(rn)) {
                    return false;
                }
            }
            return true;
        }

        private void hoistWrappedNodeGuards(WrappedActionNode wa) {
            addEmptyVarsGuard(wa.mustBeEmptyVars());
            for (NegativeRuleGuard ng : wa.preGuards()) {
                guards.add(new SpineGuardSpec.NegativeRuleGuardEntry(ng));
                zeroStringifySafe = false;
            }
            for (StaticSliceGuard sg : wa.staticGuards()) {
                guards.add(new SpineGuardSpec.StaticSliceGuardEntry(sg));
                zeroStringifySafe = false;
            }
            for (SpineNode ign : wa.ignoredChildren()) {
                if (!(ign instanceof FrozenConst)) {
                    guards.add(new SpineGuardSpec.DynamicIgnoredNodeGuard(ign));
                    zeroStringifySafe = false;
                }
            }
        }

        private void hoistWrappedNodeGuardsSkippingSubsumedNotWhitespace(WrappedActionNode wa, int holesStartIdx) {
            addEmptyVarsGuard(wa.mustBeEmptyVars());
            for (NegativeRuleGuard ng : wa.preGuards()) {
                guards.add(new SpineGuardSpec.NegativeRuleGuardEntry(ng));
                zeroStringifySafe = false;
            }
            for (StaticSliceGuard sg : wa.staticGuards()) {
                if (sg.requireNotWhitespace() && isSubsumedByNonWhitespaceHole(sg.startAnchor(), holesStartIdx)) {
                    continue;
                }
                guards.add(new SpineGuardSpec.StaticSliceGuardEntry(sg));
                zeroStringifySafe = false;
            }
            for (SpineNode ign : wa.ignoredChildren()) {
                if (!(ign instanceof FrozenConst)) {
                    guards.add(new SpineGuardSpec.DynamicIgnoredNodeGuard(ign));
                    zeroStringifySafe = false;
                }
            }
        }

        private boolean isSubsumedByNonWhitespaceHole(PosAnchor anchor, int holesStartIdx) {
            if (anchor == null) {
                return false;
            }
            for (int i = holesStartIdx, n = holes.size(); i < n; i++) {
                SpineHoleSpec h = holes.get(i);
                if (h.kind() == SpineHoleSpec.HoleKind.NBT_NUMBER && anchor.equals(h.startAnchor())) {
                    return true;
                }
            }
            return false;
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
                    endAnchor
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
        final Map<String, Object> staticArgs = new LinkedHashMap<>();
        final Map<String, ArgBinder<S>> dynamicBinders = new LinkedHashMap<>();
        final Map<String, CoordExpr> dynamicCoords = new LinkedHashMap<>();
        final Map<String, RotExpr> dynamicRots = new LinkedHashMap<>();
        final Map<String, NbtValueExpr> dynamicNbts = new LinkedHashMap<>();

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
                    staticArgs,
                    dynamicBinders,
                    dynamicCoords,
                    dynamicRots,
                    dynamicNbts,
                    frozenLeafCtx
            );
        }
    }
}
