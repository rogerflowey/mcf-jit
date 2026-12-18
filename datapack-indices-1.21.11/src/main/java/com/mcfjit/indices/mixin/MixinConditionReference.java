package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.TriggerEvalCache;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Memoizes deterministic {@link ConditionReference} evaluations within the read-only Phase 1
 * pass of an advancement trigger via {@link TriggerEvalCache}.
 */
@Mixin(ConditionReference.class)
public abstract class MixinConditionReference {

    @Inject(method = "test(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("HEAD"), cancellable = true)
    private void dpindex$cachedConditionRef(LootContext context, CallbackInfoReturnable<Boolean> cir) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && !cache.isEvaluatingRef() && cache.matchesContext(context)) {
            Boolean cached = cache.tryEvalConditionReference((ConditionReference) (Object) this, context);
            if (cached != null) {
                cir.setReturnValue(cached);
            }
        }
    }
}
