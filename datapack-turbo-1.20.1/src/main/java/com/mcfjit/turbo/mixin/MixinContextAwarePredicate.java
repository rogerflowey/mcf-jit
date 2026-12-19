package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ContextAwarePredicate.class)
public abstract class MixinContextAwarePredicate {

    @Shadow
    @Final
    private LootItemCondition[] conditions;

    @Inject(method = "matches", at = @At("HEAD"), cancellable = true)
    private void dpturbo$fastEmptyMatches(LootContext context, CallbackInfoReturnable<Boolean> cir) {
        if (TurboConfig.isAdvancementIndexEnabled() && (this.conditions == null || this.conditions.length == 0)) {
            cir.setReturnValue(true);
        }
    }
}
