package com.mcfjit.fabric1201.mixin;

import net.minecraft.world.scores.Score;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(Score.class)
public interface AccessorScore {
    @Accessor("count")
    int mcfjit$getCount();

    @Accessor("count")
    void mcfjit$setCount(int count);

    @Accessor("forceUpdate")
    boolean mcfjit$getForceUpdate();

    @Accessor("forceUpdate")
    void mcfjit$setForceUpdate(boolean forceUpdate);
}
