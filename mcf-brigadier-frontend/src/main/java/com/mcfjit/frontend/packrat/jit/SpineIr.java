package com.mcfjit.frontend.packrat.jit;

import com.mcfjit.frontend.packrat.brigadier.BrigadierGrammarProjector;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;

import java.util.List;
import java.util.Objects;

/**
 * Grammar-agnostic intermediate representation of a stabilized Packrat derivation spine ready for
 * straight-line JVM bytecode emission by {@link AsmSpineCompiler}.
 */
public final class SpineIr {

    private SpineIr() {
    }

    public sealed interface SpineNode
            permits FrozenConst, HoleLeaf, WrappedActionNode, BrigadierLiteralStep, BrigadierArgStep {
    }

    /** Template-invariant constant value computed once at compile time and loaded via {@code condy}. */
    public record FrozenConst(
            Object value,
            PosAnchor startAnchor,
            PosAnchor endAnchor
    ) implements SpineNode {
        public FrozenConst {
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(endAnchor, "endAnchor");
        }
    }

    /**
     * Dynamic leaf rule evaluated unmemoized via
     * {@link com.mcfjit.frontend.packrat.core.IncrementalParseState#invokeLeafRuleUnmemoized}
     * (when {@code endAnchor != null}) or dynamically from threaded cursor (when {@code endAnchor == null}).
     */
    public record HoleLeaf(
            NamedRule<?, ?> rule,
            PosAnchor startAnchor,
            PosAnchor endAnchor,
            PosAnchor maxLookaheadAnchor,
            int[] mustBeEmptyVars
    ) implements SpineNode {
        public HoleLeaf {
            Objects.requireNonNull(rule, "rule");
            mustBeEmptyVars = mustBeEmptyVars != null ? mustBeEmptyVars.clone() : PosAnchor.EMPTY_VARS;
        }
    }

    /** Verifies that an earlier failed PEG alternative rule still fails at {@code startAnchor}. */
    public record NegativeRuleGuard(
            NamedRule<?, ?> rule,
            PosAnchor startAnchor
    ) {
        public NegativeRuleGuard {
            Objects.requireNonNull(rule, "rule");
            Objects.requireNonNull(startAnchor, "startAnchor");
        }
    }

    /**
     * Verifies a literal/character slice overlapping a variable slot (or verifies non-whitespace
     * at {@code startAnchor} when {@code requireNotWhitespace == true}).
     */
    public record StaticSliceGuard(
            PosAnchor startAnchor,
            String expectedSlice,
            boolean requireNotWhitespace
    ) {
        public StaticSliceGuard {
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(expectedSlice, "expectedSlice");
        }

        public StaticSliceGuard(PosAnchor startAnchor, String expectedSlice) {
            this(startAnchor, expectedSlice, false);
        }

        public static StaticSliceGuard notWhitespace(PosAnchor startAnchor) {
            return new StaticSliceGuard(startAnchor, "", true);
        }
    }

    public sealed interface ScopeBinding permits SingleBinding, MarkerBinding, FixedListBinding {
    }

    public record SingleBinding(Atom<?> atom, SpineNode valueNode) implements ScopeBinding {
        public SingleBinding {
            Objects.requireNonNull(atom, "atom");
            Objects.requireNonNull(valueNode, "valueNode");
        }
    }

    public record MarkerBinding(Atom<?> atom, Object constantValue) implements ScopeBinding {
        public MarkerBinding {
            Objects.requireNonNull(atom, "atom");
        }
    }

    /**
     * Pre-frozen template array for {@code Term.Repeated} / {@code Term.RepeatedWithSeparator}:
     * clones {@code frozenTemplateArray} in O(1), fills only {@code dynamicSlotIndices}, and wraps
     * via {@code Arrays.asList}, eliminating O(N) Packrat loops on 50-key SNBT / selectors / paths / blocks.
     */
    public record FixedListBinding(
            Atom<?> listAtom,
            Object[] frozenTemplateArray,
            int[] dynamicSlotIndices,
            List<SpineNode> dynamicElementNodes
    ) implements ScopeBinding {
        public FixedListBinding {
            Objects.requireNonNull(listAtom, "listAtom");
            Objects.requireNonNull(frozenTemplateArray, "frozenTemplateArray");
            Objects.requireNonNull(dynamicSlotIndices, "dynamicSlotIndices");
            dynamicElementNodes = List.copyOf(Objects.requireNonNull(dynamicElementNodes, "dynamicElementNodes"));
            if (dynamicSlotIndices.length != dynamicElementNodes.size()) {
                throw new IllegalArgumentException(
                        "dynamicSlotIndices.length (" + dynamicSlotIndices.length
                                + ") != dynamicElementNodes.size() (" + dynamicElementNodes.size() + ")");
            }
            frozenTemplateArray = frozenTemplateArray.clone();
            dynamicSlotIndices = dynamicSlotIndices.clone();
        }
    }

    /** Decomposed {@link Rule.WrappedTerm} executing straight-line bindings and invoking its action. */
    public record WrappedActionNode(
            Atom<?> ruleName,
            Rule.WrappedTerm<?, ?> rule,
            boolean isSimpleAction,
            List<NegativeRuleGuard> preGuards,
            List<StaticSliceGuard> staticGuards,
            List<ScopeBinding> bindings,
            List<SpineNode> ignoredChildren,
            PosAnchor startAnchor,
            PosAnchor endAnchor,
            int[] mustBeEmptyVars
    ) implements SpineNode {
        public WrappedActionNode {
            Objects.requireNonNull(ruleName, "ruleName");
            Objects.requireNonNull(rule, "rule");
            preGuards = List.copyOf(Objects.requireNonNull(preGuards, "preGuards"));
            staticGuards = List.copyOf(Objects.requireNonNull(staticGuards, "staticGuards"));
            bindings = List.copyOf(Objects.requireNonNull(bindings, "bindings"));
            ignoredChildren = List.copyOf(Objects.requireNonNull(ignoredChildren, "ignoredChildren"));
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(endAnchor, "endAnchor");
            mustBeEmptyVars = mustBeEmptyVars != null ? mustBeEmptyVars.clone() : PosAnchor.EMPTY_VARS;
        }
    }

    /** Guard ensuring an earlier usable sibling {@link ArgumentCommandNode} still fails to shadow the chosen branch. */
    public record EarlierArgGuard(
            ArgumentCommandNode<?, ?> node,
            NamedRule<?, ?> argRule,
            NamedRule<?, ?> nextRule,
            boolean isRedirect,
            FirstCharSpaceAnalyzer.SpaceMatchCapability spaceCap,
            boolean onlyNeedsCheckIfReachesEof
    ) {
        public EarlierArgGuard {
            Objects.requireNonNull(node, "node");
            Objects.requireNonNull(argRule, "argRule");
            Objects.requireNonNull(spaceCap, "spaceCap");
        }
    }

    /** Projected Brigadier {@link LiteralCommandNode} dispatch step. */
    public record BrigadierLiteralStep(
            BrigadierGrammarProjector.ProjectedNodeRule<?> nodeRule,
            LiteralCommandNode<?> litNode,
            boolean literalTouchesVar,
            String expectedLiteral,
            PosAnchor startAnchor,
            PosAnchor endAnchor,
            boolean isRedirect,
            SpineNode nextNode,
            Object frozenLeafResultOrNull,
            int[] mustBeEmptyVars
    ) implements SpineNode {
        public BrigadierLiteralStep {
            Objects.requireNonNull(nodeRule, "nodeRule");
            Objects.requireNonNull(litNode, "litNode");
            Objects.requireNonNull(expectedLiteral, "expectedLiteral");
            mustBeEmptyVars = mustBeEmptyVars != null ? mustBeEmptyVars.clone() : PosAnchor.EMPTY_VARS;
        }
    }

    /** Projected Brigadier {@link ArgumentCommandNode} dispatch step with exact precedence guards. */
    public record BrigadierArgStep(
            BrigadierGrammarProjector.ProjectedNodeRule<?> nodeRule,
            ArgumentCommandNode<?, ?> argNode,
            boolean tokenTouchesVar,
            List<ArgumentCommandNode<?, ?>> earlierUnusableNodes,
            List<EarlierArgGuard> earlierUsableGuards,
            SpineNode argValueNode,
            SpineNode nextNode,
            boolean isRedirect,
            PosAnchor startAnchor,
            PosAnchor argEndAnchor,
            int[] mustBeEmptyVars
    ) implements SpineNode {
        public BrigadierArgStep {
            Objects.requireNonNull(nodeRule, "nodeRule");
            Objects.requireNonNull(argNode, "argNode");
            earlierUnusableNodes = List.copyOf(Objects.requireNonNull(earlierUnusableNodes, "earlierUnusableNodes"));
            earlierUsableGuards = List.copyOf(Objects.requireNonNull(earlierUsableGuards, "earlierUsableGuards"));
            Objects.requireNonNull(argValueNode, "argValueNode");
            mustBeEmptyVars = mustBeEmptyVars != null ? mustBeEmptyVars.clone() : PosAnchor.EMPTY_VARS;
        }
    }

    /** Top-level compiled spine IR plan. */
    public record SpinePlan(
            SpineNode root,
            boolean requireFullConsumption,
            int nodeCount,
            int holeCount,
            int frozenCount
    ) {
        public SpinePlan {
            Objects.requireNonNull(root, "root");
        }
    }
}
