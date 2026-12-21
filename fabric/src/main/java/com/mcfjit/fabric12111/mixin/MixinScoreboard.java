package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.TrackablePlayerScores;
import com.mcfjit.fabric12111.TrackableScoreboard;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Map;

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
public abstract class MixinScoreboard implements TrackableScoreboard {

    @Shadow
    @Final
    private Map<String, ?> playerScores;

    @Unique
    private volatile long mcfjit$newHolderEpoch = 1L;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void mcfjit$initHolderEpoch(CallbackInfo ci) {
        this.mcfjit$newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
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
            if (ps.mcfjit$getOwner() == null) {
                ps.mcfjit$setOwner((Scoreboard) (Object) this);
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

    @Inject(
            method = "getOrCreatePlayerInfo(Ljava/lang/String;)Lnet/minecraft/world/scores/PlayerScores;",
            at = @At("RETURN")
    )
    private void mcfjit$afterGetOrCreatePlayerInfo(String name, CallbackInfoReturnable<Object> cir) {
        Object ret = cir.getReturnValue();
        if (ret instanceof TrackablePlayerScores ps && ps.mcfjit$getOwner() == null) {
            ps.mcfjit$setOwner((Scoreboard) (Object) this);
            this.mcfjit$newHolderEpoch++;
        }
    }

    @Inject(method = "resetAllPlayerScores", at = @At("HEAD"))
    private void mcfjit$beforeResetAllPlayerScores(ScoreHolder holder, CallbackInfo ci) {
        if (holder == null) return;
        String name = holder.getScoreboardName();
        if (name == null) return;
        Object existing = this.playerScores.get(name);
        if (existing instanceof TrackablePlayerScores ps) {
            ps.mcfjit$markDetached();
        }
    }

    @Inject(method = "resetSinglePlayerScore", at = @At("HEAD"))
    private void mcfjit$beforeResetSinglePlayerScore(ScoreHolder holder, Objective objective, CallbackInfo ci) {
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
