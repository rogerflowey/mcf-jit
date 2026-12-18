package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.PredicateDeterminism;
import com.mcfjit.indices.advancement.TriggerEvalCache;
import com.mcfjit.indices.api.PredicateFastPathSpi;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.world.level.storage.loot.LootContext;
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
 * Integrates {@link PredicateFastPathSpi} and {@link TriggerEvalCache} (avoiding redundant
 * re-evaluation of already-checked deterministic gate conditions like {@link ValueCheckCondition})
 * into {@link ContextAwarePredicate#matches(LootContext)}.
 */
@Mixin(ContextAwarePredicate.class)
public abstract class MixinContextAwarePredicate {

    @Shadow
    @Final
    private List<LootItemCondition> conditions;

    @Inject(method = "matches(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("HEAD"), cancellable = true)
    private void dpindex$fastMatches(LootContext context, CallbackInfoReturnable<Boolean> cir) {
        boolean hasSpi = PredicateFastPathSpi.hasEvaluators();
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean hasCache = cache != null && cache.matchesContext(context);
        if (!hasSpi && !hasCache) {
            return;
        }
        List<LootItemCondition> list = this.conditions;
        for (int i = 0, n = list.size(); i < n; i++) {
            LootItemCondition cond = list.get(i);
            if (hasSpi) {
                Boolean spiRes = PredicateFastPathSpi.tryEvaluate(cond, context);
                if (spiRes != null) {
                    if (!spiRes) {
                        cir.setReturnValue(false);
                        return;
                    }
                    continue;
                }
            }
            if (hasCache && cond instanceof ValueCheckCondition vc) {
                PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.canonicalValueCheckKey(vc);
                if (key != null) {
                    if (!cache.evalDeterministicGate(key, vc, context)) {
                        cir.setReturnValue(false);
                        return;
                    }
                    continue;
                }
            }
            if (!cond.test(context)) {
                cir.setReturnValue(false);
                return;
            }
        }
        cir.setReturnValue(true);
    }
}
