package com.mcfjit.turbo.mixin;

import net.minecraft.server.commands.data.EntityDataAccessor;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the backing {@link Entity} on {@link EntityDataAccessor} so read-only Vanilla
 * {@code /data} and {@code /execute if data} paths can serialize only the requested top-level key.
 */
@Mixin(EntityDataAccessor.class)
public interface AccessorEntityDataAccessor {

    @Accessor("entity")
    Entity dpturbo$getEntity();
}
