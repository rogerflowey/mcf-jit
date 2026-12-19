package com.mcfjit.turbo.mixin;

import net.minecraft.server.commands.data.EntityDataAccessor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(EntityDataAccessor.class)
public interface AccessorEntityDataAccessor {
    @Accessor("entity")
    Entity dpturbo$getEntity();
}
