package com.mcfjit.fabric1201.mixin;

import com.mcfjit.fabric1201.CachedServerScoreboard;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.scores.Scoreboard;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Scoreboard.class)
public abstract class MixinScoreboard {

    @Inject(method = "loadPlayerScores", at = @At("HEAD"))
    private void mcfjit$onLoadPlayerScores(ListTag tag, CallbackInfo ci) {
        if (this instanceof CachedServerScoreboard csb) {
            csb.mcfjit$bumpGeneration();
        }
    }
}
