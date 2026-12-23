package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.advancement.PredicateDeterminism;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Integrates {@link TriggerEvalCache} and fail-open {@link PredicateFastPathSpi} into
 * {@link ContextAwarePredicate#matches(LootContext)} (MC &lt;26.3), enforcing strict ADR-6/ADR-8
 * evaluation ordering:
 * {@code TriggerIndex -> TriggerEvalCache -> PredicateFastPathSpi -> Vanilla}.
 * <p>
 * Recursively traverses {@link AllOfCondition}, {@link AnyOfCondition}, and
 * {@link InvertedLootItemCondition} (matching MC 26.3+ {@code TriggerCompat}) so nested
 * {@link ConditionReference} and deterministic {@link ValueCheckCondition} gates hit
 * {@link TriggerEvalCache} and individual terms hit {@link PredicateFastPathSpi}.
 */
@Mixin(ContextAwarePredicate.class)
public abstract class MixinContextAwarePredicate {

    @Shadow
    @Final
    private List<LootItemCondition> conditions;

    @Inject(method = "matches(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("HEAD"), cancellable = true)
    private void dpturbo$fastMatches(LootContext context, CallbackInfoReturnable<Boolean> cir) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean hasCache = cache != null && cache.matchesContext(context);
        boolean hasSpi = PredicateFastPathSpi.hasEvaluators();
        if (!hasSpi && !hasCache) {
            return;
        }
        if (!TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(context))) {
            return;
        }
        List<LootItemCondition> list = this.conditions;
        for (int i = 0, n = list.size(); i < n; i++) {
            if (!dpturbo$evalCondition(list.get(i), context, cache, hasCache, hasSpi)) {
                cir.setReturnValue(false);
                return;
            }
        }
        cir.setReturnValue(true);
    }

    @Unique
    private static boolean dpturbo$evalCondition(
            LootItemCondition cond,
            LootContext context,
            TriggerEvalCache cache,
            boolean hasCache,
            boolean hasSpi
    ) {
        // Layer 2: TriggerEvalCache FIRST
        if (hasCache && cond instanceof ConditionReference ref && !cache.isEvaluatingRef(ref.name())) {
            Boolean cached = cache.tryEvalConditionReference(ref, context);
            if (cached != null) {
                return cached;
            }
        }
        if (hasCache && cond instanceof ValueCheckCondition vc) {
            PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.cachedCanonicalValueCheckKey(vc);
            if (key != null) {
                return cache.evalDeterministicGate(key, vc, context);
            }
        }

        // When TriggerEvalCache is active, recursively traverse composite/inverted combinators
        // so nested ConditionReference / ValueCheckCondition gates hit TriggerEvalCache FIRST.
        if (hasCache) {
            if (cond instanceof AllOfCondition allOf) {
                List<LootItemCondition> terms = PredicateDeterminism.getTerms(allOf);
                if (terms != null) {
                    return dpturbo$evalAllOf(terms, context, cache, true, hasSpi);
                }
            } else if (cond instanceof AnyOfCondition anyOf) {
                List<LootItemCondition> terms = PredicateDeterminism.getTerms(anyOf);
                if (terms != null) {
                    return dpturbo$evalAnyOf(terms, context, cache, true, hasSpi);
                }
            } else if (cond instanceof InvertedLootItemCondition inv) {
                LootItemCondition term = inv.term();
                if (term != null) {
                    return !dpturbo$evalCondition(term, context, cache, true, hasSpi);
                }
            }
        }

        // Layer 3: PredicateFastPathSpi SECOND (fail-open via PredicateFastPathGate)
        if (hasSpi) {
            Boolean spiRes = PredicateFastPathSpi.tryEvaluateAdvancement(cond, context);
            if (spiRes != null) {
                return spiRes;
            }
            if (!hasCache) {
                if (cond instanceof AllOfCondition allOf) {
                    List<LootItemCondition> terms = PredicateDeterminism.getTerms(allOf);
                    if (terms != null) {
                        return dpturbo$evalAllOf(terms, context, null, false, true);
                    }
                } else if (cond instanceof AnyOfCondition anyOf) {
                    List<LootItemCondition> terms = PredicateDeterminism.getTerms(anyOf);
                    if (terms != null) {
                        return dpturbo$evalAnyOf(terms, context, null, false, true);
                    }
                } else if (cond instanceof InvertedLootItemCondition inv) {
                    LootItemCondition term = inv.term();
                    if (term != null) {
                        return !dpturbo$evalCondition(term, context, null, false, true);
                    }
                }
            }
        }

        // Layer 4: Vanilla LAST
        return cond.test(context);
    }

    @Unique
    private static boolean dpturbo$evalAllOf(
            List<LootItemCondition> terms,
            LootContext context,
            TriggerEvalCache cache,
            boolean hasCache,
            boolean hasSpi
    ) {
        for (int i = 0, n = terms.size(); i < n; i++) {
            if (!dpturbo$evalCondition(terms.get(i), context, cache, hasCache, hasSpi)) {
                return false;
            }
        }
        return true;
    }

    @Unique
    private static boolean dpturbo$evalAnyOf(
            List<LootItemCondition> terms,
            LootContext context,
            TriggerEvalCache cache,
            boolean hasCache,
            boolean hasSpi
    ) {
        for (int i = 0, n = terms.size(); i < n; i++) {
            if (dpturbo$evalCondition(terms.get(i), context, cache, hasCache, hasSpi)) {
                return true;
            }
        }
        return false;
    }
}
