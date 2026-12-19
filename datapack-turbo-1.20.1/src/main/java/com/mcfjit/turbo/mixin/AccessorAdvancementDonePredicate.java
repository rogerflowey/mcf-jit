package com.mcfjit.turbo.mixin;

import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(targets = "net.minecraft.advancements.critereon.PlayerPredicate$AdvancementDonePredicate")
public interface AccessorAdvancementDonePredicate {
    @Accessor("state")
    boolean dpturbo$getState();
}
