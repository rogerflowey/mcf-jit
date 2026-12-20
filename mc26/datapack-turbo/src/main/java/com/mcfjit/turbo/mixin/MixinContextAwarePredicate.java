package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.advancement.PredicateDeterminism;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

/**
 * Integrates {@link TriggerEvalCache} and fail-open {@link PredicateFastPathSpi} into
 * {@link ContextAwarePredicate#matches(LootContext)} (MC &lt;26.3), enforcing strict ADR-6/ADR-8
 * evaluation ordering:
 * {@code TriggerIndex -> TriggerEvalCache -> PredicateFastPathSpi -> Vanilla}.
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
            LootItemCondition cond = list.get(i);

            // Layer 2: TriggerEvalCache FIRST
            if (hasCache && cond instanceof ConditionReference ref && !cache.isEvaluatingRef(ref.name())) {
                Boolean cached = cache.tryEvalConditionReference(ref, context);
                if (cached != null) {
                    if (!cached) {
                        cir.setReturnValue(false);
                        return;
                    }
                    continue;
                }
            }
            if (hasCache && cond instanceof ValueCheckCondition vc) {
                PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.cachedCanonicalValueCheckKey(vc);
                if (key != null) {
                    if (!cache.evalDeterministicGate(key, vc, context)) {
                        cir.setReturnValue(false);
                        return;
                    }
                    continue;
                }
            }

            // Layer 3: PredicateFastPathSpi SECOND (fail-open via PredicateFastPathGate)
            if (hasSpi) {
                Boolean spiRes = PredicateFastPathSpi.tryEvaluateAdvancement(cond, context);
                if (spiRes != null) {
                    if (!spiRes) {
                        cir.setReturnValue(false);
                        return;
                    }
                    continue;
                }
            }

            // Layer 4: Vanilla LAST
            if (!cond.test(context)) {
                cir.setReturnValue(false);
                return;
            }
        }
        cir.setReturnValue(true);
    }
}
