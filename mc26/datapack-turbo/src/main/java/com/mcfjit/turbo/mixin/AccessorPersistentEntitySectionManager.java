package com.mcfjit.turbo.mixin;

import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link PersistentEntitySectionManager#sectionStorage} for zero-allocation direct
 * spatial section iteration when Vanilla entity storage is active.
 */
@Mixin(PersistentEntitySectionManager.class)
public interface AccessorPersistentEntitySectionManager<T extends EntityAccess> {

    @Accessor("sectionStorage")
    EntitySectionStorage<T> dpturbo$getSectionStorage();
}
