package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.advancement.PredicateDeterminism;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ConditionReference.class)
public abstract class MixinConditionReference {

    @Shadow
    @Final
    ResourceLocation name;

    @Inject(method = "test(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("HEAD"), cancellable = true)
    private void dpturbo$fastReference(LootContext ctx, CallbackInfoReturnable<Boolean> cir) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return;
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null) {
            Boolean cached = cache.getConditionRef(this.name);
            if (cached != null) {
                cir.setReturnValue(cached);
                return;
            }
        }
        Boolean spiRes = PredicateFastPathSpi.tryEvalReference(this.name, ctx);
        if (spiRes != null) {
            if (cache != null && PredicateDeterminism.isReferenceDeterministic(this.name, ctx.getResolver())) {
                cache.putConditionRef(this.name, spiRes);
            }
            cir.setReturnValue(spiRes);
        }
    }

    @Inject(method = "test(Lnet/minecraft/world/level/storage/loot/LootContext;)Z", at = @At("RETURN"))
    private void dpturbo$recordReferenceResult(LootContext ctx, CallbackInfoReturnable<Boolean> cir) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return;
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && PredicateDeterminism.isReferenceDeterministic(this.name, ctx.getResolver())) {
            cache.putConditionRef(this.name, cir.getReturnValueZ());
        }
    }
}
