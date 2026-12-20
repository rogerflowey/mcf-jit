package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.CachedScoreEntity;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.ValueInput;
//? } else {
//import net.minecraft.nbt.CompoundTag;
//? }
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.UUID;

/**
 * Per-entity direct {@code PlayerScores} cache and negative-cache epoch storage on {@link Entity}
 * (Battle C1), cleared immediately whenever {@code setUUID} or {@code load} alters entity identity.
 */
@Mixin(Entity.class)
public abstract class MixinEntityScoreCache implements CachedScoreEntity {

    @Unique
    private Object mcfjit$cachedScores;

    @Unique
    private long mcfjit$noScoreEpoch;

    @Override
    public Object mcfjit$getCachedScores() {
        return this.mcfjit$cachedScores;
    }

    @Override
    public void mcfjit$setCachedScores(Object cachedScores) {
        this.mcfjit$cachedScores = cachedScores;
    }

    @Override
    public long mcfjit$getNoScoreEpoch() {
        return this.mcfjit$noScoreEpoch;
    }

    @Override
    public void mcfjit$setNoScoreEpoch(long epoch) {
        this.mcfjit$noScoreEpoch = epoch;
    }

    @Inject(method = "setUUID", at = @At("HEAD"))
    private void mcfjit$onSetUUID(UUID uuid, CallbackInfo ci) {
        this.mcfjit$cachedScores = null;
    }

    //? if >=1.21.6 {
    @Inject(method = "load", at = @At("RETURN"))
    private void mcfjit$onLoad(ValueInput input, CallbackInfo ci) {
        this.mcfjit$cachedScores = null;
    }
    //? } else {
    //@Inject(method = "load", at = @At("RETURN"))
    //private void mcfjit$onLoad(CompoundTag tag, CallbackInfo ci) {
    //    this.mcfjit$cachedScores = null;
    //}
    //? }
}
