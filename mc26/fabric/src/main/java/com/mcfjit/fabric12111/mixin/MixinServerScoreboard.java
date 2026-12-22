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
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Non-intrusive objective-generation counter and ADR-3 #6 runtime assumption deoptimization hook on
 * {@link ServerScoreboard} (Battle C1):
 * <ul>
 *   <li>Bumps {@code mcfjit$objectiveGeneration} ONLY on objective lifecycle, tracking, and load
 *       changes — NEVER on mob deaths or individual score resets</li>
 *   <li>Invalidates JIT {@code ObjectiveKind} assumptions via
 *       {@link ServerJitManager#invalidateScoreboardAssumptions(String, String)} on objective removal
 *       or non-dummy objective creation (ADR-3 #6)</li>
 * </ul>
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
        if (this.server != null) {
            ServerJitManager mgr = ServerJitManager.getIfPresent(this.server);
            if (mgr != null) {
                if (objective != null && objective.getCriteria() != ObjectiveCriteria.DUMMY) {
                    mgr.invalidateScoreboardAssumptions(objective.getName(), "scoreboard_objective_changed");
                } else {
                    mgr.invalidateObjectiveSnapshotCache();
                }
            }
        }
    }

    @Inject(method = "onObjectiveRemoved", at = @At("HEAD"))
    private void mcfjit$onObjectiveRemoved(Objective objective, CallbackInfo ci) {
        ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
        this.mcfjit$objectiveGeneration++;
        if (this.server != null) {
            ServerJitManager mgr = ServerJitManager.getIfPresent(this.server);
            if (mgr != null) {
                mgr.invalidateScoreboardAssumptions(
                        objective != null ? objective.getName() : null, "scoreboard_objective_changed");
            }
        }
    }

    @Inject(method = "startTrackingObjective", at = @At("RETURN"))
    private void mcfjit$onStartTracking(Objective objective, CallbackInfo ci) {
        this.mcfjit$objectiveGeneration++;
    }

    @Inject(method = "stopTrackingObjective", at = @At("RETURN"))
    private void mcfjit$onStopTracking(Objective objective, CallbackInfo ci) {
        this.mcfjit$objectiveGeneration++;
    }

    @Inject(method = "load", at = @At("RETURN"))
    private void mcfjit$onLoad(ScoreboardSaveData.Packed packed, CallbackInfo ci) {
        ScoreRuntimeOps.drainIfActive((Scoreboard) (Object) this);
        this.mcfjit$objectiveGeneration++;
        this.mcfjit$bumpNewHolderEpoch();
        this.mcfjit$bumpNonUuidScoreInsertEpoch();
        this.mcfjit$bumpTeamGeneration();
        if (this.server != null) {
            ServerJitManager mgr = ServerJitManager.getIfPresent(this.server);
            if (mgr != null) {
                mgr.invalidateScoreboardAssumptions(null, "scoreboard_loaded");
            }
        }
    }
}
