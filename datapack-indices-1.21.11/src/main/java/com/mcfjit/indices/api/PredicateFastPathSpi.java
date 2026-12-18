package com.mcfjit.indices.api;

import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Objects;

/**
 * Optional lightweight SPI hook allowing external mods (such as {@code mcf-jit}) to register
 * compiled or specialized {@link LootItemCondition} evaluators without coupling
 * {@code datapack_indices} to any JIT runtime.
 * <p>
 * When no evaluators are registered, {@link #tryEvaluate} incurs only a single empty-array check.
 */
public final class PredicateFastPathSpi {

    private static final CompiledEvaluator[] EMPTY = new CompiledEvaluator[0];
    private static volatile CompiledEvaluator[] evaluators = EMPTY;

    private PredicateFastPathSpi() {
    }

    @FunctionalInterface
    public interface CompiledEvaluator {
        /**
         * Attempts to evaluate {@code condition} against {@code context}.
         *
         * @return {@link Boolean#TRUE} or {@link Boolean#FALSE} if handled,
         *         or {@code null} to fall back to the next evaluator / Vanilla evaluation.
         */
        @Nullable
        Boolean tryEvaluate(LootItemCondition condition, LootContext context);
    }

    public static synchronized void register(CompiledEvaluator evaluator) {
        Objects.requireNonNull(evaluator, "evaluator");
        CompiledEvaluator[] cur = evaluators;
        for (CompiledEvaluator existing : cur) {
            if (existing == evaluator) {
                return;
            }
        }
        CompiledEvaluator[] next = Arrays.copyOf(cur, cur.length + 1);
        next[cur.length] = evaluator;
        evaluators = next;
    }

    public static synchronized void unregister(CompiledEvaluator evaluator) {
        if (evaluator == null) return;
        CompiledEvaluator[] cur = evaluators;
        int idx = -1;
        for (int i = 0; i < cur.length; i++) {
            if (cur[i] == evaluator) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return;
        if (cur.length == 1) {
            evaluators = EMPTY;
            return;
        }
        CompiledEvaluator[] next = new CompiledEvaluator[cur.length - 1];
        System.arraycopy(cur, 0, next, 0, idx);
        System.arraycopy(cur, idx + 1, next, idx, cur.length - idx - 1);
        evaluators = next;
    }

    public static boolean hasEvaluators() {
        return evaluators.length > 0;
    }

    @Nullable
    public static Boolean tryEvaluate(LootItemCondition condition, LootContext context) {
        CompiledEvaluator[] cur = evaluators;
        if (cur.length == 0) {
            return null;
        }
        for (CompiledEvaluator eval : cur) {
            Boolean res = eval.tryEvaluate(condition, context);
            if (res != null) {
                return res;
            }
        }
        return null;
    }
}
