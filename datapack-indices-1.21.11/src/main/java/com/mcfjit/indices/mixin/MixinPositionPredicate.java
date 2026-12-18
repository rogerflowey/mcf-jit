package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.PositionPredicateAccess;
import net.minecraft.advancements.criterion.MinMaxBounds;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.advancements.criterion.LocationPredicate$PositionPredicate")
public abstract class MixinPositionPredicate implements PositionPredicateAccess {

    @Shadow @Final private MinMaxBounds.Doubles x;
    @Shadow @Final private MinMaxBounds.Doubles y;
    @Shadow @Final private MinMaxBounds.Doubles z;

    @Override
    public MinMaxBounds.Doubles dpindex$x() {
        return this.x;
    }

    @Override
    public MinMaxBounds.Doubles dpindex$y() {
        return this.y;
    }

    @Override
    public MinMaxBounds.Doubles dpindex$z() {
        return this.z;
    }
}
