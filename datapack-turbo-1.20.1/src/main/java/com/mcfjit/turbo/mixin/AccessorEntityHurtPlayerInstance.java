package com.mcfjit.turbo.mixin;

import net.minecraft.advancements.critereon.DamagePredicate;
import net.minecraft.advancements.critereon.EntityHurtPlayerTrigger;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityHurtPlayerTrigger.TriggerInstance.class)
public interface AccessorEntityHurtPlayerInstance {
    @Accessor("damage")
    DamagePredicate dpturbo$getDamage();
}
