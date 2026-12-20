package com.mcfjit.turbo.common;

/**
 * Fail-open SPI invocation gate for external compiled predicate evaluators (ADR-6 &amp; ADR-8).
 * <p>
 * Guarantees that external SPI failures ({@link Exception} or {@link LinkageError}) NEVER crash
 * Vanilla advancement triggers — returning {@code null} to fall back cleanly to Vanilla — while
 * always re-throwing fatal {@link VirtualMachineError}s (such as {@link OutOfMemoryError} or
 * {@link StackOverflowError}).
 */
public final class PredicateFastPathGate {

    private PredicateFastPathGate() {
    }

    @FunctionalInterface
    public interface Evaluator<C, X> {
        /**
         * Attempts to evaluate {@code condition} against {@code context}.
         *
         * @return {@link Boolean#TRUE} or {@link Boolean#FALSE} if handled,
         *         or {@code null} to fall back to the next evaluator / Vanilla.
         */
        Boolean tryEvaluate(C condition, X context);
    }

    @FunctionalInterface
    public interface FailureListener {
        void onFailure(Object evaluator, Throwable failure);
    }

    /**
     * Evaluates {@code evaluators} in registration order with fail-open error isolation.
     *
     * @param evaluators registered evaluators (may be empty or {@code null})
     * @param condition  predicate/condition object
     * @param context    evaluation context
     * @param enabled    master gate (when {@code false}, immediately returns {@code null})
     * @param onFailure  optional callback invoked when an evaluator throws {@link Exception} or {@link LinkageError}
     * @return first non-null boolean result, or {@code null} to fall back to Vanilla
     */
    public static <C, X> Boolean tryEvaluateSafe(
            Evaluator<C, X>[] evaluators,
            C condition,
            X context,
            boolean enabled,
            FailureListener onFailure
    ) {
        if (!enabled || evaluators == null || evaluators.length == 0) {
            return null;
        }
        for (int i = 0; i < evaluators.length; i++) {
            Evaluator<C, X> eval = evaluators[i];
            if (eval == null) {
                continue;
            }
            try {
                Boolean res = eval.tryEvaluate(condition, context);
                if (res != null) {
                    return res;
                }
            } catch (VirtualMachineError vme) {
                throw vme;
            } catch (Exception | LinkageError failure) {
                if (onFailure != null) {
                    onFailure.onFailure(eval, failure);
                }
            }
        }
        return null;
    }

    /**
     * Convenience overload evaluating a single evaluator safely.
     */
    public static <C, X> Boolean tryEvaluateSafe(
            Evaluator<C, X> evaluator,
            C condition,
            X context,
            boolean enabled,
            FailureListener onFailure
    ) {
        if (!enabled || evaluator == null) {
            return null;
        }
        try {
            return evaluator.tryEvaluate(condition, context);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Exception | LinkageError failure) {
            if (onFailure != null) {
                onFailure.onFailure(evaluator, failure);
            }
            return null;
        }
    }
}
