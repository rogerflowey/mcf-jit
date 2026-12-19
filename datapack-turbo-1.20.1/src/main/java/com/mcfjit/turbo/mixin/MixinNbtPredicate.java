package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.advancements.critereon.NbtPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(NbtPredicate.class)
public abstract class MixinNbtPredicate {

    @Shadow
    @Final
    @Nullable
    private CompoundTag tag;

    @Inject(
            method = "matches(Lnet/minecraft/world/entity/Entity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$matchesEntityFiltered(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (entity != null && TurboConfig.isNbtFilterEnabled()) {
            cir.setReturnValue(EntityNbtFilterBridge.matchesNbtPredicate(entity, this.tag));
        }
    }
}
