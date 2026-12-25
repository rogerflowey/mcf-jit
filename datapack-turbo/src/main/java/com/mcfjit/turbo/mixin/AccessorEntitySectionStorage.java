package com.mcfjit.turbo.mixin;

import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntitySectionStorage;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link EntitySectionStorage#sections} for O(1) direct long-key section lookup,
 * bypassing {@code LongAVLTreeSet} traversal on bounded spatial AABB queries.
 */
@Mixin(EntitySectionStorage.class)
public interface AccessorEntitySectionStorage<T extends EntityAccess> {

    @Accessor("sections")
    Long2ObjectMap<EntitySection<T>> dpturbo$getSections();
}
