package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Memoizes deterministic {@link ConditionReference} evaluations (including nested references)
 * within the read-only Phase 1 pass of an advancement trigger via {@link TriggerEvalCache}.
 */
@Mixin(ConditionReference.class)
public abstract class MixinConditionReference {

    @Inject(method = "test(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("HEAD"), cancellable = true)
    private void dpturbo$cachedConditionRef(LootContext context, CallbackInfoReturnable<Boolean> cir) {
        if (!TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(context))) {
            return;
        }
        TriggerEvalCache cache = TriggerEvalCache.current();
        ConditionReference self = (ConditionReference) (Object) this;
        if (cache != null && !cache.isEvaluatingRef(self.name()) && cache.matchesContext(context)) {
            Boolean cached = cache.tryEvalConditionReference(self, context);
            if (cached != null) {
                cir.setReturnValue(cached);
            }
        }
    }
}
