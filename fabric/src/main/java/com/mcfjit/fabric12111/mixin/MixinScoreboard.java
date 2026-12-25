package com.mcfjit.fabric12111.mixin;

import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.ShadowSpillScoreboardAccess;
import com.mcfjit.fabric12111.TrackableObjective;
import com.mcfjit.fabric12111.TrackablePlayerScores;
import com.mcfjit.fabric12111.TrackableScoreboard;
import com.mcfjit.jit.abi.JitExecState;
import it.unimi.dsi.fastutil.objects.Object2IntMap;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.numbers.NumberFormat;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerScoreEntry;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Collection;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Intercepts all {@code playerScores} lifecycle transitions on {@link Scoreboard} for Battle C1:
 * <ul>
 *   <li>Binds newly inserted {@code PlayerScores} owners and increments {@code mcfjit$newHolderEpoch}
 *       ONLY when a brand-new holder key is inserted in {@code getOrCreatePlayerInfo} (covering both
 *       {@code getOrCreatePlayerScore} and {@code loadPlayerScore(s)}).</li>
 *   <li>Marks {@code PlayerScores} (and all its contained {@link Score}s) detached when removed via
 *       {@code resetAllPlayerScores} or when the last score is removed in {@code resetSinglePlayerScore}.</li>
 *   <li>Exposes direct {@code playerScores} lookup without leaking package-private {@code PlayerScores}.</li>
 * </ul>
 */
@Mixin(Scoreboard.class)
public abstract class MixinScoreboard implements TrackableScoreboard, ShadowSpillScoreboardAccess {

    @Shadow
    @Final
    private Map<String, ?> playerScores;

    @Unique
    private volatile long mcfjit$newHolderEpoch = 1L;

    @Unique
    private volatile long mcfjit$nonUuidScoreInsertEpoch = 1L;

    @Unique
    private volatile long mcfjit$teamGeneration = 1L;

    @Unique
    private final Reference2ObjectOpenHashMap<Objective, HolderBucketIndex> mcfjit$holdersByObjective =
            new Reference2ObjectOpenHashMap<>();

    @Unique
    private final Reference2ObjectOpenHashMap<PlayerTeam, HolderBucketIndex> mcfjit$teamMembers =
            new Reference2ObjectOpenHashMap<>();

    @Unique
    @Nullable
    private JitExecState mcfjit$activeSpillState;

    @Override
    @Nullable
    public JitExecState mcfjit$getActiveSpillState() {
        return this.mcfjit$activeSpillState;
    }

    @Override
    public void mcfjit$setActiveSpillState(@Nullable JitExecState state) {
        this.mcfjit$activeSpillState = state;
    }

    @Inject(method = "<init>", at = @At("TAIL"))
    private void mcfjit$initHolderEpoch(CallbackInfo ci) {
        this.mcfjit$newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        this.mcfjit$nonUuidScoreInsertEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        this.mcfjit$teamGeneration = ScoreRuntimeOps.nextInitialHolderEpoch();
    }

    @Override
    public Map<String, ?> mcfjit$getPlayerScoresMap() {
        return this.playerScores;
    }

    @Override
    public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) {
        if (holderName == null) return null;
        Object raw = this.playerScores.get(holderName);
        if (raw instanceof TrackablePlayerScores ps) {
            if (ps.mcfjit$getOwner() == null || ps.mcfjit$getHolderName() == null) {
                ps.mcfjit$setHolderIdentity((Scoreboard) (Object) this, holderName, HolderBucketIndex.tryParseUuid(holderName));
            }
            return ps;
        }
        return null;
    }

    @Override
    public long mcfjit$getNewHolderEpoch() {
        return this.mcfjit$newHolderEpoch;
    }

    @Override
    public void mcfjit$bumpNewHolderEpoch() {
        this.mcfjit$newHolderEpoch++;
    }

    @Override
    public long mcfjit$getNonUuidScoreInsertEpoch() {
        return this.mcfjit$nonUuidScoreInsertEpoch;
    }

    @Override
    public void mcfjit$bumpNonUuidScoreInsertEpoch() {
        this.mcfjit$nonUuidScoreInsertEpoch++;
    }

    @Override
    public long mcfjit$getTeamGeneration() {
        return this.mcfjit$teamGeneration;
    }

    @Override
    public void mcfjit$bumpTeamGeneration() {
        this.mcfjit$teamGeneration++;
    }

    @Override
    public void mcfjit$onScoreAdded(@Nullable String holderName, @Nullable UUID parsedUuid, @Nullable Objective objective) {
        if (!(((Object) this) instanceof ServerScoreboard) || objective == null || holderName == null) return;
        HolderBucketIndex bucket = this.mcfjit$holdersByObjective.get(objective);
        if (bucket == null) {
            bucket = new HolderBucketIndex();
            this.mcfjit$holdersByObjective.put(objective, bucket);
        }
        if (bucket.add(holderName, parsedUuid) && parsedUuid == null) {
            this.mcfjit$nonUuidScoreInsertEpoch++;
            if (objective instanceof TrackableObjective to) {
                to.mcfjit$bumpNonUuidInsertEpoch();
            }
        }
    }

    @Override
    public void mcfjit$onScoreRemoved(@Nullable String holderName, @Nullable UUID parsedUuid, @Nullable Objective objective) {
        if (objective == null || holderName == null) return;
        HolderBucketIndex bucket = this.mcfjit$holdersByObjective.get(objective);
        if (bucket != null) {
            bucket.remove(holderName, parsedUuid);
            if (bucket.isEmpty()) {
                this.mcfjit$holdersByObjective.remove(objective);
            }
        }
    }

    @Override
    public HolderBucketIndex mcfjit$getObjectiveHolderIndex(@Nullable Objective objective) {
        if (objective == null) return HolderBucketIndex.EMPTY;
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
        HolderBucketIndex bucket = this.mcfjit$holdersByObjective.get(objective);
        return bucket != null ? bucket : HolderBucketIndex.EMPTY;
    }

    @Override
    public HolderBucketIndex mcfjit$getTeamMemberIndex(@Nullable PlayerTeam team) {
        if (team == null) return HolderBucketIndex.EMPTY;
        Collection<String> players = team.getPlayers();
        int liveSize = players.size();
        if (liveSize == 0) {
            if (!this.mcfjit$teamMembers.isEmpty()) {
                HolderBucketIndex stale = this.mcfjit$teamMembers.remove(team);
                if (stale != null && !stale.isEmpty()) {
                    this.mcfjit$teamGeneration++;
                }
            }
            return HolderBucketIndex.EMPTY;
        }
        HolderBucketIndex bucket = this.mcfjit$teamMembers.get(team);
        if (bucket != null && bucket.totalCount() == liveSize) {
            return bucket;
        }
        // Lazy initial build or self-healing rebuild if a third-party mod mutated team.getPlayers() directly
        HolderBucketIndex rebuilt = new HolderBucketIndex();
        for (String member : players) {
            if (member != null) {
                rebuilt.add(member, HolderBucketIndex.tryParseUuid(member));
            }
        }
        this.mcfjit$teamMembers.put(team, rebuilt);
        if (bucket != null) {
            this.mcfjit$teamGeneration++;
        }
        return rebuilt;
    }

    @Inject(
            method = "getOrCreatePlayerInfo(Ljava/lang/String;)Lnet/minecraft/world/scores/PlayerScores;",
            at = @At("RETURN")
    )
    private void mcfjit$afterGetOrCreatePlayerInfo(String name, CallbackInfoReturnable<Object> cir) {
        if (!(((Object) this) instanceof ServerScoreboard)) return;
        Object ret = cir.getReturnValue();
        if (ret instanceof TrackablePlayerScores ps && ps.mcfjit$getOwner() == null) {
            ps.mcfjit$setHolderIdentity((Scoreboard) (Object) this, name, HolderBucketIndex.tryParseUuid(name));
            this.mcfjit$newHolderEpoch++;
        }
    }

    @Inject(
            method = "addPlayerToTeam(Ljava/lang/String;Lnet/minecraft/world/scores/PlayerTeam;)Z",
            at = @At("RETURN")
    )
    private void mcfjit$afterAddPlayerToTeam(String playerName, PlayerTeam team, CallbackInfoReturnable<Boolean> cir) {
        if (!(((Object) this) instanceof ServerScoreboard) || !Boolean.TRUE.equals(cir.getReturnValue())) return;
        this.mcfjit$teamGeneration++;
        if (team != null && playerName != null) {
            HolderBucketIndex bucket = this.mcfjit$teamMembers.get(team);
            if (bucket != null) {
                bucket.add(playerName, HolderBucketIndex.tryParseUuid(playerName));
            }
        }
    }

    @Inject(
            method = "removePlayerFromTeam(Ljava/lang/String;Lnet/minecraft/world/scores/PlayerTeam;)V",
            at = @At("RETURN")
    )
    private void mcfjit$afterRemovePlayerFromTeam(String playerName, PlayerTeam team, CallbackInfo ci) {
        this.mcfjit$teamGeneration++;
        if (team != null && playerName != null) {
            HolderBucketIndex bucket = this.mcfjit$teamMembers.get(team);
            if (bucket != null) {
                bucket.remove(playerName, HolderBucketIndex.tryParseUuid(playerName));
                if (bucket.isEmpty()) {
                    this.mcfjit$teamMembers.remove(team);
                }
            }
        }
    }

    @Inject(
            method = "removePlayerTeam(Lnet/minecraft/world/scores/PlayerTeam;)V",
            at = @At("HEAD")
    )
    private void mcfjit$beforeRemovePlayerTeam(PlayerTeam team, CallbackInfo ci) {
        this.mcfjit$teamGeneration++;
        if (team != null) {
            this.mcfjit$teamMembers.remove(team);
        }
    }

    // ---- Stage 3B: On-demand Shadow Spill Frame drain interceptors (0 locks, sound criterion filter!) ----

    @Inject(
            method = "getPlayerScoreInfo(Lnet/minecraft/world/scores/ScoreHolder;Lnet/minecraft/world/scores/Objective;)Lnet/minecraft/world/scores/ReadOnlyScoreInfo;",
            at = @At("HEAD")
    )
    private void mcfjit$beforeGetPlayerScoreInfo(
            ScoreHolder holder, Objective objective, CallbackInfoReturnable<ReadOnlyScoreInfo> cir
    ) {
        JitExecState active = this.mcfjit$activeSpillState;
        if (active != null && (active.nonDummyActiveCount > 0
                || objective == null
                || objective.getCriteria() == ObjectiveCriteria.DUMMY)) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    @Inject(
            method = "getOrCreatePlayerScore(Lnet/minecraft/world/scores/ScoreHolder;Lnet/minecraft/world/scores/Objective;Z)Lnet/minecraft/world/scores/ScoreAccess;",
            at = @At("HEAD")
    )
    private void mcfjit$beforeGetOrCreatePlayerScore(
            ScoreHolder holder, Objective objective, boolean forceWritable, CallbackInfoReturnable<ScoreAccess> cir
    ) {
        JitExecState active = this.mcfjit$activeSpillState;
        if (active != null && (active.nonDummyActiveCount > 0
                || objective == null
                || objective.getCriteria() == ObjectiveCriteria.DUMMY)) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    @Inject(
            method = "listPlayerScores(Lnet/minecraft/world/scores/Objective;)Ljava/util/Collection;",
            at = @At("HEAD")
    )
    private void mcfjit$beforeListPlayerScoresByObjective(
            Objective objective, CallbackInfoReturnable<Collection<PlayerScoreEntry>> cir
    ) {
        JitExecState active = this.mcfjit$activeSpillState;
        if (active != null && (active.nonDummyActiveCount > 0
                || objective == null
                || objective.getCriteria() == ObjectiveCriteria.DUMMY)) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    @Inject(
            method = "listPlayerScores(Lnet/minecraft/world/scores/ScoreHolder;)Lit/unimi/dsi/fastutil/objects/Object2IntMap;",
            at = @At("HEAD")
    )
    private void mcfjit$beforeListPlayerScoresByHolder(
            ScoreHolder holder, CallbackInfoReturnable<Object2IntMap<Objective>> cir
    ) {
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    @Inject(
            method = "forAllObjectives(Lnet/minecraft/world/scores/criteria/ObjectiveCriteria;Lnet/minecraft/world/scores/ScoreHolder;Ljava/util/function/Consumer;)V",
            at = @At("HEAD")
    )
    private void mcfjit$beforeForAllObjectives(
            ObjectiveCriteria criteria, ScoreHolder holder, Consumer<ScoreAccess> action, CallbackInfo ci
    ) {
        JitExecState active = this.mcfjit$activeSpillState;
        if (active != null && (active.nonDummyActiveCount > 0
                || criteria == null
                || criteria == ObjectiveCriteria.DUMMY)) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    @Inject(
            method = "removeObjective(Lnet/minecraft/world/scores/Objective;)V",
            at = @At("HEAD")
    )
    private void mcfjit$beforeRemoveObjective(Objective objective, CallbackInfo ci) {
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
        if (objective != null) {
            this.mcfjit$holdersByObjective.remove(objective);
        }
    }

    @Inject(
            method = "addObjective",
            at = @At("HEAD")
    )
    private void mcfjit$beforeAddObjective(
            String name,
            ObjectiveCriteria criteria,
            Component displayName,
            ObjectiveCriteria.RenderType renderType,
            boolean displayAutoUpdate,
            @Nullable NumberFormat numberFormat,
            CallbackInfoReturnable<Objective> cir
    ) {
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    //? if >=1.21.5 {
    @Inject(
            method = "packPlayerScores",
            at = @At("HEAD")
    )
    private void mcfjit$beforePackPlayerScores(CallbackInfoReturnable<java.util.List<?>> cir) {
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }
    //? } else if >=1.20.5 {
    //@Inject(
    //        method = "savePlayerScores",
    //        at = @At("HEAD")
    //)
    //private void mcfjit$beforeSavePlayerScores(
    //        net.minecraft.core.HolderLookup.Provider registries,
    //        CallbackInfoReturnable<net.minecraft.nbt.ListTag> cir
    //) {
    //    if (this.mcfjit$activeSpillState != null) {
    //        ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
    //    }
    //}
    //? } else {
    //@Inject(
    //        method = "savePlayerScores",
    //        at = @At("HEAD")
    //)
    //private void mcfjit$beforeSavePlayerScores(
    //        CallbackInfoReturnable<net.minecraft.nbt.ListTag> cir
    //) {
    //    if (this.mcfjit$activeSpillState != null) {
    //        ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
    //    }
    //}
    //? }

    @Inject(
            method = "getTrackedPlayers()Ljava/util/Collection;",
            at = @At("HEAD")
    )
    private void mcfjit$beforeGetTrackedPlayers(CallbackInfoReturnable<Collection<ScoreHolder>> cir) {
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
    }

    @Inject(method = "resetAllPlayerScores", at = @At("HEAD"))
    private void mcfjit$beforeResetAllPlayerScores(ScoreHolder holder, CallbackInfo ci) {
        if (this.mcfjit$activeSpillState != null) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
        if (holder == null) return;
        String name = holder.getScoreboardName();
        if (name == null) return;
        Object existing = this.playerScores.get(name);
        if (existing instanceof TrackablePlayerScores ps) {
            Reference2ObjectOpenHashMap<Objective, Score> scores = ps.mcfjit$getScores();
            if (!scores.isEmpty() && !this.mcfjit$holdersByObjective.isEmpty()) {
                UUID parsed = ps.mcfjit$getParsedUuid();
                if (parsed == null && ps.mcfjit$getHolderName() == null) {
                    parsed = HolderBucketIndex.tryParseUuid(name);
                }
                for (Objective obj : scores.keySet()) {
                    mcfjit$onScoreRemoved(name, parsed, obj);
                }
            }
            ps.mcfjit$markDetached();
        }
    }

    @Inject(method = "resetSinglePlayerScore", at = @At("HEAD"))
    private void mcfjit$beforeResetSinglePlayerScore(ScoreHolder holder, Objective objective, CallbackInfo ci) {
        JitExecState active = this.mcfjit$activeSpillState;
        if (active != null && (active.nonDummyActiveCount > 0
                || objective == null
                || objective.getCriteria() == ObjectiveCriteria.DUMMY)) {
            ScoreRuntimeOps.drainPendingSpills((Scoreboard) (Object) this);
        }
        if (holder == null) return;
        String name = holder.getScoreboardName();
        if (name == null) return;
        Object existing = this.playerScores.get(name);
        if (existing instanceof TrackablePlayerScores ps) {
            Reference2ObjectOpenHashMap<Objective, Score> scores = ps.mcfjit$getScores();
            if (scores.isEmpty() || (scores.size() == 1 && scores.containsKey(objective))) {
                ps.mcfjit$markDetached();
            }
        }
    }
}
