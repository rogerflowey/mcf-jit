package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.TrackablePlayerScores;
import com.mcfjit.fabric12111.TrackableScore;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Exposes the backing {@link Reference2ObjectOpenHashMap} on package-private
 * {@code net.minecraft.world.scores.PlayerScores} and marks removed/replaced {@link Score}
 * instances for object-level cache invalidation without global generation wipes (Battle C1).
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

    @Inject(method = "remove(Lnet/minecraft/world/scores/Objective;)Z", at = @At("HEAD"))
    private void mcfjit$beforeRemove(Objective objective, CallbackInfoReturnable<Boolean> cir) {
        Score existing = this.scores.get(objective);
        if (existing instanceof TrackableScore ts) {
            ts.mcfjit$markRemoved();
        }
    }

    @Inject(method = "setScore(Lnet/minecraft/world/scores/Objective;Lnet/minecraft/world/scores/Score;)V", at = @At("HEAD"))
    private void mcfjit$beforeSetScore(Objective objective, Score score, CallbackInfo ci) {
        Score prev = this.scores.get(objective);
        if (prev != null && prev != score && prev instanceof TrackableScore ts) {
            ts.mcfjit$markRemoved();
        }
    }
}
