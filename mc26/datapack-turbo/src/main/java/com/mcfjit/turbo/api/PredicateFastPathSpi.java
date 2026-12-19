package com.mcfjit.turbo.api;

import com.mcfjit.turbo.DatapackTurboMod;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.PredicateFastPathGate;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.Collections;
import java.util.Objects;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Optional lightweight SPI hook allowing external mods (such as {@code mcf-jit}) to register
 * compiled or specialized {@link LootItemCondition} evaluators without coupling
 * {@code datapack_turbo} to any JIT runtime.
 * <p>
 * All evaluations route through {@link PredicateFastPathGate#tryEvaluateSafe} so external SPI
 * failures ({@link Exception} or {@link LinkageError}) NEVER crash Vanilla triggers — logging
 * once per evaluator and falling back cleanly to Vanilla while still propagating
 * {@link VirtualMachineError}.
 */
public final class PredicateFastPathSpi {

    private static final GateAdapter[] EMPTY = new GateAdapter[0];
    private static volatile GateAdapter[] adapters = EMPTY;

    private static final Set<Object> LOGGED_FAILURES =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static final PredicateFastPathGate.FailureListener FAILURE_LISTENER = (eval, failure) -> {
        Object owner = (eval instanceof GateAdapter adapter) ? adapter.delegate : eval;
        if (LOGGED_FAILURES.add(owner)) {
            DatapackTurboMod.LOGGER.warn(
                    "[datapack-turbo] PredicateFastPathSpi evaluator {} threw {}; falling back to Vanilla",
                    owner.getClass().getName(),
                    failure.toString(),
                    failure
            );
        }
    };

    private static final class GateAdapter implements PredicateFastPathGate.Evaluator<LootItemCondition, LootContext> {
        final CompiledEvaluator delegate;

        GateAdapter(CompiledEvaluator delegate) {
            this.delegate = delegate;
        }

        @Override
        public Boolean tryEvaluate(LootItemCondition condition, LootContext context) {
            return delegate.tryEvaluate(condition, context);
        }
    }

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
        GateAdapter[] cur = adapters;
        for (GateAdapter existing : cur) {
            if (existing.delegate == evaluator) {
                return;
            }
        }
        GateAdapter[] next = Arrays.copyOf(cur, cur.length + 1);
        next[cur.length] = new GateAdapter(evaluator);
        adapters = next;
    }

    public static synchronized void unregister(CompiledEvaluator evaluator) {
        if (evaluator == null) return;
        GateAdapter[] cur = adapters;
        int idx = -1;
        for (int i = 0; i < cur.length; i++) {
            if (cur[i].delegate == evaluator) {
                idx = i;
                break;
            }
        }
        if (idx < 0) return;
        LOGGED_FAILURES.remove(evaluator);
        if (cur.length == 1) {
            adapters = EMPTY;
            return;
        }
        GateAdapter[] next = new GateAdapter[cur.length - 1];
        System.arraycopy(cur, 0, next, 0, idx);
        System.arraycopy(cur, idx + 1, next, idx, cur.length - idx - 1);
        adapters = next;
    }

    public static boolean hasEvaluators() {
        return adapters.length > 0;
    }

    /**
     * Evaluates registered SPI evaluators with fail-open error isolation.
     */
    @Nullable
    public static Boolean tryEvaluate(LootItemCondition condition, LootContext context) {
        return PredicateFastPathGate.tryEvaluateSafe(adapters, condition, context, true, FAILURE_LISTENER);
    }

    /**
     * Evaluates registered SPI evaluators within the advancement evaluation pipeline,
     * honoring {@link TurboConfig#isAdvancementIndexEnabled()} and fail-open error isolation.
     */
    @Nullable
    public static Boolean tryEvaluateAdvancement(LootItemCondition condition, LootContext context) {
        return PredicateFastPathGate.tryEvaluateSafe(
                adapters,
                condition,
                context,
                TurboConfig.isPredicateFastPathEnabled(TurboServerAccess.serverOf(context)),
                FAILURE_LISTENER
        );
    }
}
