package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Declarative Phase-1 guards hoisted from a {@link SpineIr.SpinePlan} so ALL syntactic,
 * structural, negative-lookahead, Brigadier-precedence, and permission checks run BEFORE
 * a single side-effecting Phase-2 IR instruction executes (100% atomic zero-rollback semantics).
 */
public final class SpineGuardSpec {

    private SpineGuardSpec() {
    }

    public sealed interface Guard permits
            EmptyVarsGuard,
            LiteralWordGuard,
            StaticSliceGuardEntry,
            NegativeRuleGuardEntry,
            SiblingLiteralExclusionGuard,
            EarlierUnusableArgGuard,
            EarlierUsableArgGuard,
            NodePermissionGuard,
            DynamicIgnoredNodeGuard,
            RangeOrderGuard {
    }

    /** Verifies every variable index in {@code varIndices} expanded to empty ({@code varStarts[j] == varEnds[j]}). */
    public record EmptyVarsGuard(int[] varIndices) implements Guard {
        public EmptyVarsGuard {
            varIndices = Objects.requireNonNull(varIndices, "varIndices").clone();
        }
    }

    /**
     * Verifies a Brigadier literal step touching a variable matches {@code expectedLiteral}
     * delimited by space or EOF. Supports direct exact-var comparison OR localized span check
     * without expanding the whole command template.
     */
    public record LiteralWordGuard(
            String expectedLiteral,
            PosAnchor startAnchor,
            PosAnchor endAnchor,
            int exactVarIndex,
            String exactVarName,
            LocalSpanSpec localSpan
    ) implements Guard {
        public LiteralWordGuard {
            Objects.requireNonNull(expectedLiteral, "expectedLiteral");
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(endAnchor, "endAnchor");
        }

        public boolean supportsDirectCheck() {
            return exactVarIndex >= 0 && exactVarName != null;
        }

        public boolean supportsNoFullLineCheck() {
            return supportsDirectCheck() || localSpan != null;
        }
    }

    /**
     * Verifies an anchored static substring or non-whitespace constraint inside a {@code WrappedActionNode}.
     * Supports direct variable-boundary non-whitespace check OR localized span verification without
     * full-line template expansion.
     */
    public record StaticSliceGuardEntry(
            SpineIr.StaticSliceGuard guard,
            int directVarIndex,
            int emptyNextChar,
            LocalSpanSpec localSpan
    ) implements Guard {
        public StaticSliceGuardEntry {
            Objects.requireNonNull(guard, "guard");
        }

        public boolean supportsDirectNotWhitespaceCheck() {
            return directVarIndex >= 0 && guard.requireNotWhitespace();
        }

        public boolean supportsNoFullLineCheck() {
            return supportsDirectNotWhitespaceCheck() || localSpan != null;
        }
    }

    /**
     * Verifies an earlier failed PEG alternative rule still fails at its anchor.
     * Supports 1-cycle variable-boundary first-char check OR localized {@link LocalSpanSpec} check
     * via {@link com.mcfjit.frontend.packrat.brigadier.IsolatedSpanTrackedInput} (fail-closed on
     * boundary cross) without full-line template expansion.
     */
    public record NegativeRuleGuardEntry(
            SpineIr.NegativeRuleGuard guard,
            int directVarIndex,
            char[] directFirstChars,
            int emptyNextChar,
            LocalSpanSpec localSpan
    ) implements Guard {
        public NegativeRuleGuardEntry {
            Objects.requireNonNull(guard, "guard");
            if (directFirstChars != null) {
                directFirstChars = directFirstChars.clone();
            }
        }

        @Override
        public char[] directFirstChars() {
            return directFirstChars == null ? null : directFirstChars.clone();
        }

        public boolean supportsDirectFirstCharCheck() {
            return directVarIndex >= 0 && directFirstChars != null && directFirstChars.length > 0;
        }

        public boolean supportsNoFullLineCheck() {
            return supportsDirectFirstCharCheck() || localSpan != null;
        }
    }

    /** Verifies a dynamic argument token does NOT match any sibling Brigadier literal branch. */
    public record SiblingLiteralExclusionGuard(
            PosAnchor startAnchor,
            Map<String, ?> literalBranches,
            int exactVarIndex,
            String exactVarName,
            LocalSpanSpec localSpan
    ) implements Guard {
        public SiblingLiteralExclusionGuard {
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(literalBranches, "literalBranches");
        }

        public boolean supportsDirectCheck() {
            return exactVarIndex >= 0 && exactVarName != null;
        }

        public boolean supportsNoFullLineCheck() {
            return supportsDirectCheck() || localSpan != null;
        }
    }

    /** Verifies an earlier unusable sibling {@link ArgumentCommandNode} is still unusable for {@code source}. */
    public record EarlierUnusableArgGuard(ArgumentCommandNode<?, ?> node) implements Guard {
        public EarlierUnusableArgGuard {
            Objects.requireNonNull(node, "node");
        }
    }

    /** Verifies an earlier usable sibling {@link ArgumentCommandNode} still fails to shadow. */
    public record EarlierUsableArgGuard(
            SpineIr.EarlierArgGuard guard,
            PosAnchor startAnchor,
            PosAnchor argEndAnchor,
            LocalSpanSpec localSpan
    ) implements Guard {
        public EarlierUsableArgGuard {
            Objects.requireNonNull(guard, "guard");
            Objects.requireNonNull(startAnchor, "startAnchor");
        }

        /** Backwards-compatible 3-arg constructor (Mode-2 only). */
        public EarlierUsableArgGuard(
                SpineIr.EarlierArgGuard guard,
                PosAnchor startAnchor,
                PosAnchor argEndAnchor
        ) {
            this(guard, startAnchor, argEndAnchor, null);
        }

        public boolean supportsNoFullLineCheck() {
            return localSpan != null;
        }
    }

    /** Verifies {@code node.canUse(source)} for every matched {@link CommandNode} along the spine. */
    public record NodePermissionGuard(CommandNode<?> node) implements Guard {
        public NodePermissionGuard {
            Objects.requireNonNull(node, "node");
        }
    }

    /** Verifies a non-frozen ignored child inside a {@code WrappedActionNode} still parses non-null. */
    public record DynamicIgnoredNodeGuard(
            SpineIr.SpineNode ignoredNode,
            LocalSpanSpec localSpan
    ) implements Guard {
        public DynamicIgnoredNodeGuard {
            Objects.requireNonNull(ignoredNode, "ignoredNode");
        }

        /** Backwards-compatible 1-arg constructor (Mode-2 only). */
        public DynamicIgnoredNodeGuard(SpineIr.SpineNode ignoredNode) {
            this(ignoredNode, null);
        }

        public boolean supportsNoFullLineCheck() {
            return localSpan != null;
        }
    }

    /**
     * Post-hole Phase-1 invariant verifying {@code min <= max} for a two-dynamic-bound
     * {@code SCORE_RANGE} or {@code DOUBLE_RANGE} (e.g. {@code $(lo)..$(hi)}).
     */
    public record RangeOrderGuard(
            int minHoleIndex,
            int maxHoleIndex,
            boolean isDouble
    ) implements Guard {
        public RangeOrderGuard {
            if (minHoleIndex < 0 || maxHoleIndex < 0) {
                throw new IllegalArgumentException("hole indices must be >= 0");
            }
        }
    }

    /** Complete Phase-1 guard &amp; hole plan for a single stabilized command line. */
    public record LineGuardPlan(
            List<Guard> guards,
            List<SpineHoleSpec> holes,
            PosAnchor finalEndAnchor,
            boolean requireFullConsumption,
            boolean supportsZeroStringifyFastPath
    ) {
        public LineGuardPlan {
            guards = List.copyOf(Objects.requireNonNull(guards, "guards"));
            holes = List.copyOf(Objects.requireNonNull(holes, "holes"));
        }

        /**
         * Promotes {@code ENTITY_TARGET_TEXT} / {@code SCORE_HOLDER_TEXT} holes consumed exclusively
         * by {@link ParameterizedChainBlueprint} into {@code PARSED_VALUE} so Phase 1 passes the
         * already-parsed Brigadier object directly (zero double-parse!).
         */
        public LineGuardPlan promoteHolesToParsedValue(Set<Integer> blueprintDirectHoleIndices) {
            if (blueprintDirectHoleIndices == null || blueprintDirectHoleIndices.isEmpty()) {
                return this;
            }
            boolean changed = false;
            List<SpineHoleSpec> updated = new ArrayList<>(holes.size());
            for (SpineHoleSpec h : holes) {
                if (blueprintDirectHoleIndices.contains(h.holeIndex())
                        && (h.kind() == SpineHoleSpec.HoleKind.ENTITY_TARGET_TEXT
                                || h.kind() == SpineHoleSpec.HoleKind.SCORE_HOLDER_TEXT)) {
                    updated.add(h.withKind(SpineHoleSpec.HoleKind.PARSED_VALUE));
                    changed = true;
                } else {
                    updated.add(h);
                }
            }
            return changed
                    ? new LineGuardPlan(guards, updated, finalEndAnchor, requireFullConsumption, supportsZeroStringifyFastPath)
                    : this;
        }

        /**
         * Returns {@code true} iff Phase-1 bytecode for this line can ever touch {@code IncrementalParseState}.
         * Pure Mode-1 direct-unbox / direct-affix lines return {@code false}, allowing Tier-4 callers
         * to skip {@code ThreadLocal.get()} completely on the hot path.
         */
        public boolean needsGuardState() {
            if (!supportsZeroStringifyFastPath) {
                return true;
            }
            for (Guard g : guards) {
                if (g instanceof LiteralWordGuard lwg && !lwg.supportsDirectCheck()) {
                    return true;
                }
                if (g instanceof SiblingLiteralExclusionGuard sleg && !sleg.supportsDirectCheck()) {
                    return true;
                }
                if (g instanceof NegativeRuleGuardEntry nge && !nge.supportsDirectFirstCharCheck()) {
                    return true;
                }
                if (g instanceof StaticSliceGuardEntry sge && !sge.supportsDirectNotWhitespaceCheck()) {
                    return true;
                }
                if (g instanceof EarlierUsableArgGuard || g instanceof DynamicIgnoredNodeGuard) {
                    return true;
                }
            }
            for (SpineHoleSpec h : holes) {
                if (!h.usesDirectScalarUnbox() && !h.usesDirectAffixUnbox()) {
                    return true;
                }
            }
            return false;
        }
    }
}
