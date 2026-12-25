package com.mcfjit.turbo.mixin;

import net.minecraft.util.ClassInstanceMultiMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.Visibility;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link EntitySection#storage} and {@link EntitySection#chunkStatus} for direct
 * zero-iterator spatial section scanning.
 */
@Mixin(EntitySection.class)
public interface AccessorEntitySection<T extends EntityAccess> {

    @Accessor("storage")
    ClassInstanceMultiMap<T> dpturbo$getStorage();

    @Accessor("chunkStatus")
    Visibility dpturbo$getChunkStatus();
}
