package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.TrackableObjective;
import net.minecraft.world.scores.Objective;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Attaches a per-{@link Objective} monotonic non-UUID score insertion epoch so negative-cached
 * {@code LinkedNamedScoreSlot} bindings on objective A are never invalidated by fake-player score
 * insertions on unrelated objective B.
 */
@Mixin(Objective.class)
public abstract class MixinObjective implements TrackableObjective {

    @Unique
    private volatile long mcfjit$nonUuidInsertEpoch = 1L;

    @Inject(method = "<init>", at = @At("TAIL"))
    private void mcfjit$initNonUuidInsertEpoch(CallbackInfo ci) {
        this.mcfjit$nonUuidInsertEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
    }

    @Override
    public long mcfjit$getNonUuidInsertEpoch() {
        return this.mcfjit$nonUuidInsertEpoch;
    }

    @Override
    public void mcfjit$bumpNonUuidInsertEpoch() {
        this.mcfjit$nonUuidInsertEpoch++;
    }
}
