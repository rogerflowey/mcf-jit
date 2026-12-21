package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;

import java.util.List;
import java.util.Map;
import java.util.Objects;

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
            DynamicIgnoredNodeGuard {
    }

    /** Verifies every variable index in {@code varIndices} expanded to empty ({@code varStarts[j] == varEnds[j]}). */
    public record EmptyVarsGuard(int[] varIndices) implements Guard {
        public EmptyVarsGuard {
            varIndices = Objects.requireNonNull(varIndices, "varIndices").clone();
        }
    }

    /**
     * Verifies a Brigadier literal step touching a variable matches {@code expectedLiteral}
     * delimited by space or EOF. When {@code exactVarIndex >= 0}, Mode-1 checks the variable
     * string directly without expanding the whole command template.
     */
    public record LiteralWordGuard(
            String expectedLiteral,
            PosAnchor startAnchor,
            PosAnchor endAnchor,
            int exactVarIndex,
            String exactVarName
    ) implements Guard {
        public LiteralWordGuard {
            Objects.requireNonNull(expectedLiteral, "expectedLiteral");
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(endAnchor, "endAnchor");
        }

        public boolean supportsDirectCheck() {
            return exactVarIndex >= 0 && exactVarName != null;
        }
    }

    /**
     * Verifies an anchored static substring or non-whitespace constraint inside a {@code WrappedActionNode}.
     * When {@code directVarIndex >= 0} and {@code guard.requireNotWhitespace()}, Mode-1 checks the
     * leading character directly on {@code rawMacroArgs[varToSlot[directVarIndex]]} without template expansion
     * (using {@code emptyNextChar}: {@code >= 0} = concrete char from {@code seg[v+1]}, {@code -1} = EOF,
     * {@code -2} = adjacent variable → fail-closed deopt on empty string).
     */
    public record StaticSliceGuardEntry(
            SpineIr.StaticSliceGuard guard,
            int directVarIndex,
            int emptyNextChar
    ) implements Guard {
        public StaticSliceGuardEntry {
            Objects.requireNonNull(guard, "guard");
        }

        public boolean supportsDirectNotWhitespaceCheck() {
            return directVarIndex >= 0 && guard.requireNotWhitespace();
        }
    }

    /**
     * Verifies an earlier failed PEG alternative rule still fails at its anchor.
     * When {@code directVarIndex >= 0} and {@code directFirstChars != null} (derived universally from
     * {@link com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer#possibleFirstChars}), Mode-1
     * checks the leading character directly on {@code rawMacroArgs[varToSlot[directVarIndex]]}.
     */
    public record NegativeRuleGuardEntry(
            SpineIr.NegativeRuleGuard guard,
            int directVarIndex,
            char[] directFirstChars,
            int emptyNextChar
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
    }

    /** Verifies a dynamic argument token does NOT match any sibling Brigadier literal branch. */
    public record SiblingLiteralExclusionGuard(
            PosAnchor startAnchor,
            Map<String, ?> literalBranches,
            int exactVarIndex,
            String exactVarName
    ) implements Guard {
        public SiblingLiteralExclusionGuard {
            Objects.requireNonNull(startAnchor, "startAnchor");
            Objects.requireNonNull(literalBranches, "literalBranches");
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
            PosAnchor argEndAnchor
    ) implements Guard {
        public EarlierUsableArgGuard {
            Objects.requireNonNull(guard, "guard");
            Objects.requireNonNull(startAnchor, "startAnchor");
        }
    }

    /** Verifies {@code node.canUse(source)} for every matched {@link CommandNode} along the spine. */
    public record NodePermissionGuard(CommandNode<?> node) implements Guard {
        public NodePermissionGuard {
            Objects.requireNonNull(node, "node");
        }
    }

    /** Verifies a non-frozen ignored child inside a {@code WrappedActionNode} still parses non-null. */
    public record DynamicIgnoredNodeGuard(SpineIr.SpineNode ignoredNode) implements Guard {
        public DynamicIgnoredNodeGuard {
            Objects.requireNonNull(ignoredNode, "ignoredNode");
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
    }
}
