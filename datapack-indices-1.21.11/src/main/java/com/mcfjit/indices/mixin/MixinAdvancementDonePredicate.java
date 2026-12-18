package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.DoneAdvancementPredicateAccess;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(targets = "net.minecraft.advancements.criterion.PlayerPredicate$AdvancementDonePredicate")
public abstract class MixinAdvancementDonePredicate implements DoneAdvancementPredicateAccess {

    @Shadow
    @Final
    private boolean state;

    @Override
    public boolean dpindex$requiredDoneState() {
        return this.state;
    }
}
