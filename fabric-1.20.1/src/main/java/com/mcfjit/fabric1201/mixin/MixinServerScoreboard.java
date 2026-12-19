package com.mcfjit.fabric1201.mixin;

import com.mcfjit.fabric1201.CachedServerScoreboard;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Non-intrusive generation counter on MC 1.20.1 {@link ServerScoreboard} enabling O(1)
 * direct {@link Score} handle caching with exact dirty-marking and client sync parity.
 */
@Mixin(ServerScoreboard.class)
public abstract class MixinServerScoreboard implements CachedServerScoreboard {

    @Shadow
    @Final
    private Set<Objective> trackedObjectives;

    @Shadow
    protected abstract void setDirty();

    @Shadow
    public abstract void onScoreChanged(Score score);

    @Unique
    private volatile long mcfjit$generation = 1L;

    @Override
    public long mcfjit$getGeneration() {
        return this.mcfjit$generation;
    }

    @Override
    public void mcfjit$bumpGeneration() {
        this.mcfjit$generation++;
    }

    @Override
    public boolean mcfjit$isTracked(Objective objective) {
        return this.trackedObjectives.contains(objective);
    }

    @Override
    public void mcfjit$markDirty() {
        this.setDirty();
    }

    @Override
    public void mcfjit$notifyScoreChanged(Score score) {
        this.onScoreChanged(score);
    }

    @Inject(method = "onPlayerRemoved", at = @At("HEAD"))
    private void mcfjit$onPlayerRemoved(String playerName, CallbackInfo ci) {
        this.mcfjit$generation++;
    }

    @Inject(method = "onPlayerScoreRemoved", at = @At("HEAD"))
    private void mcfjit$onPlayerScoreRemoved(String playerName, Objective objective, CallbackInfo ci) {
        this.mcfjit$generation++;
    }

    @Inject(method = "onObjectiveRemoved", at = @At("HEAD"))
    private void mcfjit$onObjectiveRemoved(Objective objective, CallbackInfo ci) {
        this.mcfjit$generation++;
    }

    @Inject(method = "startTrackingObjective", at = @At("HEAD"))
    private void mcfjit$onStartTracking(Objective objective, CallbackInfo ci) {
        this.mcfjit$generation++;
    }

    @Inject(method = "stopTrackingObjective", at = @At("HEAD"))
    private void mcfjit$onStopTracking(Objective objective, CallbackInfo ci) {
        this.mcfjit$generation++;
    }
}
