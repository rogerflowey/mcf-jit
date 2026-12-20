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
 * <p>
 * Checks {@link TriggerEvalCache#current()} BEFORE {@link TurboConfig} / server lookups so
 * non-advancement predicate evaluations exit in a single thread-local check.
 */
@Mixin(ConditionReference.class)
public abstract class MixinConditionReference {

    @Inject(method = "test(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("HEAD"), cancellable = true)
    private void dpturbo$cachedConditionRef(LootContext context, CallbackInfoReturnable<Boolean> cir) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache == null || !cache.matchesContext(context)) {
            return;
        }
        ConditionReference self = (ConditionReference) (Object) this;
        if (cache.isEvaluatingRef(self.name())) {
            return;
        }
        if (!TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(context))) {
            return;
        }
        Boolean cached = cache.tryEvalConditionReference(self, context);
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }
}
