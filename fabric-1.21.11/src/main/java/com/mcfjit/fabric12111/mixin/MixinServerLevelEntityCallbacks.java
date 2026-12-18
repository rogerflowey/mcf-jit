package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.IndexedServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
public abstract class MixinServerLevelEntityCallbacks {

    @Inject(method = "onTrackingStart(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void mcfjit$onTrackingStart(Entity entity, CallbackInfo ci) {
        if (entity != null && entity.level() instanceof IndexedServerLevel isl) {
            isl.mcfjit$getEntityIndex().onEntityAdded(entity);
        }
    }

    @Inject(method = "onTrackingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void mcfjit$onTrackingEnd(Entity entity, CallbackInfo ci) {
        if (entity != null && entity.level() instanceof IndexedServerLevel isl) {
            isl.mcfjit$getEntityIndex().onEntityRemoved(entity);
        }
    }
}
