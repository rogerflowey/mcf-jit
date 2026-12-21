package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.TrackableScore;
import net.minecraft.world.scores.Score;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

/**
 * Adds a 1-byte {@code mcfjit$removed} flag (fitting in existing JVM object alignment padding =
 * 0 extra bytes) onto {@link Score} so individual score removals invalidate only the affected slot
 * rather than wiping the entire {@code ScoreSlotTable} (Battle C1).
 */
@Mixin(Score.class)
public abstract class MixinScore implements TrackableScore {

    @Unique
    private boolean mcfjit$removed;

    @Override
    public boolean mcfjit$isRemoved() {
        return this.mcfjit$removed;
    }

    @Override
    public void mcfjit$markRemoved() {
        this.mcfjit$removed = true;
    }
}
