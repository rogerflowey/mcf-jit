package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.CachedServerScoreboard;
import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.ServerJitManager;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.ScoreboardSaveData;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
//? if <1.21.9 {
//import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//? }
//? if <1.21.5 && >=1.20.5 {
//import net.minecraft.core.HolderLookup;
//import net.minecraft.nbt.CompoundTag;
//? } else if <1.20.5 {
//import net.minecraft.nbt.CompoundTag;
//? }
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Non-intrusive objective-generation counter and ADR-3 assumption-deoptimization hook on
 * {@link ServerScoreboard}: enables zero-wipe O(1) direct {@link Score} handle caching where
 * {@code mcfjit$objectiveGeneration} is bumped ONLY on objective lifecycle, tracking, and load
 * transitions — NEVER on mob deaths or individual score resets (Battle C1).
 */
@Mixin(ServerScoreboard.class)
public abstract class MixinServerScoreboard implements CachedServerScoreboard {

    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    @Final
    private Set<Objective> trackedObjectives;

    @Shadow
    protected abstract void setDirty();

    @Shadow
    protected abstract void onScoreChanged(ScoreHolder holder, Objective objective, Score score);

    @Unique
    private volatile long mcfjit$objectiveGeneration = 1L;

    @Override
    public long mcfjit$getGeneration() {
        return this.mcfjit$objectiveGeneration;
    }

    @Override
    public long mcfjit$getObjectiveGeneration() {
        return this.mcfjit$objectiveGeneration;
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
    public void mcfjit$notifyScoreChanged(ScoreHolder holder, Objective objective, Score score) {
        this.onScoreChanged(holder, objective, score);
    }

    @Inject(method = "onObjectiveAdded", at = @At("HEAD"))
    private void mcfjit$onObjectiveAdded(Objective objective, CallbackInfo ci) {
        this.mcfjit$objectiveGeneration++;
        if (objective != null && objective.getCriteria() != ObjectiveCriteria.DUMMY) {
            ServerJitManager.invalidateScoreboardAssumptions(this.server, objective.getName());
        } else {
            ServerJitManager.invalidateObjectiveSnapshotCache(this.server);
        }
    }

    @Inject(method = "onObjectiveRemoved", at = @At("HEAD"))
    private void mcfjit$onObjectiveRemoved(Objective objective, CallbackInfo ci) {
        ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
        this.mcfjit$objectiveGeneration++;
        ServerJitManager.invalidateScoreboardAssumptions(this.server, objective != null ? objective.getName() : null);
    }

    @Inject(method = "startTrackingObjective", at = @At("RETURN"))
    private void mcfjit$onStartTracking(Objective objective, CallbackInfo ci) {
        this.mcfjit$objectiveGeneration++;
    }

    @Inject(method = "stopTrackingObjective", at = @At("RETURN"))
    private void mcfjit$onStopTracking(Objective objective, CallbackInfo ci) {
        this.mcfjit$objectiveGeneration++;
    }

    //? if >=1.21.9 {
    @Inject(method = "load", at = @At("RETURN"))
    private void mcfjit$onLoad(ScoreboardSaveData.Packed packed, CallbackInfo ci) {
        ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
        this.mcfjit$objectiveGeneration++;
        this.mcfjit$bumpNewHolderEpoch();
        this.mcfjit$bumpNonUuidScoreInsertEpoch();
        this.mcfjit$bumpTeamGeneration();
        ServerJitManager.invalidateScoreboardAssumptions(this.server, null);
    }
    //? } else if >=1.21.5 {
    //@Inject(
    //        method = "createData(Lnet/minecraft/world/scores/ScoreboardSaveData$Packed;)Lnet/minecraft/world/scores/ScoreboardSaveData;",
    //        at = @At("RETURN")
    //)
    //private void mcfjit$onCreateData(
    //        ScoreboardSaveData.Packed packed,
    //        CallbackInfoReturnable<ScoreboardSaveData> cir
    //) {
    //    ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
    //    this.mcfjit$objectiveGeneration++;
    //    this.mcfjit$bumpNewHolderEpoch();
    //    this.mcfjit$bumpNonUuidScoreInsertEpoch();
    //    this.mcfjit$bumpTeamGeneration();
    //    ServerJitManager.invalidateScoreboardAssumptions(this.server, null);
    //}
    //? } else if >=1.20.5 {
    //@Inject(
    //        method = "createData(Lnet/minecraft/nbt/CompoundTag;Lnet/minecraft/core/HolderLookup$Provider;)Lnet/minecraft/world/scores/ScoreboardSaveData;",
    //        at = @At("RETURN")
    //)
    //private void mcfjit$onCreateData(
    //        CompoundTag tag,
    //        HolderLookup.Provider registries,
    //        CallbackInfoReturnable<ScoreboardSaveData> cir
    //) {
    //    ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
    //    this.mcfjit$objectiveGeneration++;
    //    this.mcfjit$bumpNewHolderEpoch();
    //    this.mcfjit$bumpNonUuidScoreInsertEpoch();
    //    this.mcfjit$bumpTeamGeneration();
    //    ServerJitManager.invalidateScoreboardAssumptions(this.server, null);
    //}
    //? } else {
    //@Inject(
    //        method = "createData(Lnet/minecraft/nbt/CompoundTag;)Lnet/minecraft/world/scores/ScoreboardSaveData;",
    //        at = @At("RETURN")
    //)
    //private void mcfjit$onCreateData(
    //        CompoundTag tag,
    //        CallbackInfoReturnable<ScoreboardSaveData> cir
    //) {
    //    ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
    //    this.mcfjit$objectiveGeneration++;
    //    this.mcfjit$bumpNewHolderEpoch();
    //    this.mcfjit$bumpNonUuidScoreInsertEpoch();
    //    this.mcfjit$bumpTeamGeneration();
    //    ServerJitManager.invalidateScoreboardAssumptions(this.server, null);
    //}
    //? }
}
