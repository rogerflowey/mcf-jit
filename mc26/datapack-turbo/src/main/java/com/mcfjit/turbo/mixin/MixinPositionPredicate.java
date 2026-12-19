package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.PositionPredicateAccess;
import net.minecraft.advancements.predicates.MinMaxBounds;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.advancements.predicates.LocationPredicate$PositionPredicate")
public abstract class MixinPositionPredicate implements PositionPredicateAccess {

    @Shadow @Final private MinMaxBounds.Doubles x;
    @Shadow @Final private MinMaxBounds.Doubles y;
    @Shadow @Final private MinMaxBounds.Doubles z;

    @Override
    public MinMaxBounds.Doubles dpturbo$x() {
        return this.x;
    }

    @Override
    public MinMaxBounds.Doubles dpturbo$y() {
        return this.y;
    }

    @Override
    public MinMaxBounds.Doubles dpturbo$z() {
        return this.z;
    }
}
