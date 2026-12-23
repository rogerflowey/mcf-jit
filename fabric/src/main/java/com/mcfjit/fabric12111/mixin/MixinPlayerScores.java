package com.mcfjit.fabric12111.mixin;

import com.llamalad7.mixinextras.sugar.Share;
import com.llamalad7.mixinextras.sugar.ref.LocalIntRef;
import com.mcfjit.fabric12111.TrackablePlayerScores;
import com.mcfjit.fabric12111.TrackableScore;
import com.mcfjit.fabric12111.TrackableScoreboard;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Scoreboard;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.UUID;
import java.util.function.Consumer;

/**
 * Exposes the backing {@link Reference2ObjectOpenHashMap} on package-private
 * {@code net.minecraft.world.scores.PlayerScores}, marks removed/replaced {@link Score}
 * instances for object-level cache invalidation, and keeps the owning {@link TrackableScoreboard}'s
 * per-{@link Objective} reverse holder index synchronized in O(1).
 */
@Mixin(targets = "net.minecraft.world.scores.PlayerScores")
public abstract class MixinPlayerScores implements TrackablePlayerScores {

    @Shadow
    @Final
    private Reference2ObjectOpenHashMap<Objective, Score> scores;

    @Unique
    private boolean mcfjit$detached;

    @Unique
    private Scoreboard mcfjit$owner;

    @Unique
    @Nullable
    private String mcfjit$holderName;

    @Unique
    @Nullable
    private UUID mcfjit$parsedUuid;

    @Override
    public Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores() {
        return this.scores;
    }

    @Override
    public boolean mcfjit$isDetached() {
        return this.mcfjit$detached;
    }

    @Override
    public void mcfjit$markDetached() {
        this.mcfjit$detached = true;
        if (!this.scores.isEmpty()) {
            for (Score score : this.scores.values()) {
                if (score instanceof TrackableScore ts) {
                    ts.mcfjit$markRemoved();
                }
            }
        }
    }

    @Override
    public Scoreboard mcfjit$getOwner() {
        return this.mcfjit$owner;
    }

    @Override
    public void mcfjit$setOwner(Scoreboard owner) {
        this.mcfjit$owner = owner;
    }

    @Override
    @Nullable
    public String mcfjit$getHolderName() {
        return this.mcfjit$holderName;
    }

    @Override
    @Nullable
    public UUID mcfjit$getParsedUuid() {
        return this.mcfjit$parsedUuid;
    }

    @Override
    public void mcfjit$setHolderIdentity(Scoreboard owner, @Nullable String holderName, @Nullable UUID parsedUuid) {
        this.mcfjit$owner = owner;
        this.mcfjit$holderName = holderName;
        this.mcfjit$parsedUuid = parsedUuid;
    }

    @Inject(
            method = "getOrCreate(Lnet/minecraft/world/scores/Objective;Ljava/util/function/Consumer;)Lnet/minecraft/world/scores/Score;",
            at = @At("HEAD")
    )
    private void mcfjit$beforeGetOrCreate(
            Objective objective,
            Consumer<Score> onCreate,
            CallbackInfoReturnable<Score> cir,
            @Share("mcfjitPrevSize") LocalIntRef prevSize
    ) {
        prevSize.set(this.scores.size());
    }

    @Inject(
            method = "getOrCreate(Lnet/minecraft/world/scores/Objective;Ljava/util/function/Consumer;)Lnet/minecraft/world/scores/Score;",
            at = @At("RETURN")
    )
    private void mcfjit$afterGetOrCreate(
            Objective objective,
            Consumer<Score> onCreate,
            CallbackInfoReturnable<Score> cir,
            @Share("mcfjitPrevSize") LocalIntRef prevSize
    ) {
        if (this.scores.size() > prevSize.get()
                && this.mcfjit$owner instanceof TrackableScoreboard tsb
                && this.mcfjit$holderName != null) {
            tsb.mcfjit$onScoreAdded(this.mcfjit$holderName, this.mcfjit$parsedUuid, objective);
        }
    }

    @Inject(method = "remove(Lnet/minecraft/world/scores/Objective;)Z", at = @At("HEAD"))
    private void mcfjit$beforeRemove(Objective objective, CallbackInfoReturnable<Boolean> cir) {
        Score existing = this.scores.get(objective);
        if (existing != null) {
            if (existing instanceof TrackableScore ts) {
                ts.mcfjit$markRemoved();
            }
            if (this.mcfjit$owner instanceof TrackableScoreboard tsb && this.mcfjit$holderName != null) {
                tsb.mcfjit$onScoreRemoved(this.mcfjit$holderName, this.mcfjit$parsedUuid, objective);
            }
        }
    }

    @Inject(method = "setScore(Lnet/minecraft/world/scores/Objective;Lnet/minecraft/world/scores/Score;)V", at = @At("HEAD"))
    private void mcfjit$beforeSetScore(Objective objective, Score score, CallbackInfo ci) {
        Score prev = this.scores.get(objective);
        if (prev != null && prev != score && prev instanceof TrackableScore ts) {
            ts.mcfjit$markRemoved();
        }
    }

    @Inject(method = "setScore(Lnet/minecraft/world/scores/Objective;Lnet/minecraft/world/scores/Score;)V", at = @At("RETURN"))
    private void mcfjit$afterSetScore(Objective objective, Score score, CallbackInfo ci) {
        if (this.mcfjit$owner instanceof TrackableScoreboard tsb && this.mcfjit$holderName != null) {
            tsb.mcfjit$onScoreAdded(this.mcfjit$holderName, this.mcfjit$parsedUuid, objective);
        }
    }
}
