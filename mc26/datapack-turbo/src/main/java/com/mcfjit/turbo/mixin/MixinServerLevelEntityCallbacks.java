package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Synchronizes {@link com.mcfjit.turbo.entity.ServerLevelEntityIndex} on entity tracking
 * start/end transitions using the owning {@link ServerLevel} captured at callback construction
 * (ADR-6), preventing ghost entity leaks when {@code entity.level()} mutates during cross-dimension
 * teleportation before {@code onTrackingEnd} runs on the previous world.
 */
@Mixin(targets = "net.minecraft.server.level.ServerLevel$EntityCallbacks")
public abstract class MixinServerLevelEntityCallbacks {

    @Unique
    private ServerLevel dpturbo$level;

    @Inject(method = "<init>(Lnet/minecraft/server/level/ServerLevel;)V", at = @At("TAIL"))
    private void dpturbo$captureLevel(ServerLevel level, CallbackInfo ci) {
        this.dpturbo$level = level;
    }

    @Inject(method = "onTrackingStart(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void dpturbo$onTrackingStart(Entity entity, CallbackInfo ci) {
        if (entity != null && this.dpturbo$level instanceof IndexedServerLevel indexed) {
            indexed.dpturbo$getEntityIndex().onEntityAdded(entity);
        }
    }

    @Inject(method = "onTrackingEnd(Lnet/minecraft/world/entity/Entity;)V", at = @At("TAIL"))
    private void dpturbo$onTrackingEnd(Entity entity, CallbackInfo ci) {
        if (entity != null && this.dpturbo$level instanceof IndexedServerLevel indexed) {
            indexed.dpturbo$getEntityIndex().onEntityRemoved(entity);
        }
    }
}
