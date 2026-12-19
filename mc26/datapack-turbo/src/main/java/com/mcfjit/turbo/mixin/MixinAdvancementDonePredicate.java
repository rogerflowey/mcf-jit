package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.advancement.DoneAdvancementPredicateAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.advancements.predicates.entity.PlayerPredicate$AdvancementDonePredicate")
public abstract class MixinAdvancementDonePredicate implements DoneAdvancementPredicateAccess {

    @Shadow
    @Final
    private boolean state;

    @Override
    public boolean dpturbo$requiredDoneState() {
        return this.state;
    }
}
