package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Synchronizes {@link com.mcfjit.turbo.entity.ServerLevelEntityIndex} on entity tracking
 * start/end transitions (covers spawns, chunk loads/unloads, discards, deaths, dimension changes,
 * and Moonrise's entity lookup callbacks).
 */
@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
public abstract class MixinServerLevelEntityCallbacks {

    @Inject(method = "onTrackingStart(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void dpturbo$onTrackingStart(Entity entity, CallbackInfo ci) {
        if (entity != null && entity.level() instanceof IndexedServerLevel indexed) {
            indexed.dpturbo$getEntityIndex().onEntityAdded(entity);
        }
    }

    @Inject(method = "onTrackingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void dpturbo$onTrackingEnd(Entity entity, CallbackInfo ci) {
        if (entity != null && entity.level() instanceof IndexedServerLevel indexed) {
            indexed.dpturbo$getEntityIndex().onEntityRemoved(entity);
        }
    }
}
