package com.mcfjit.turbo.entity;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.jetbrains.annotations.Nullable;

/**
 * Duck interface applied to {@link net.minecraft.server.level.ServerLevel} by {@code MixinServerLevel}.
 */
public interface IndexedServerLevel {
    ServerLevelEntityIndex dpturbo$getEntityIndex();

    @Nullable
    default PersistentEntitySectionManager<Entity> dpturbo$getEntityManager() {
        return null;
    }

    @Nullable
    default LevelEntityGetter<Entity> dpturbo$getLevelEntityGetter() {
        return null;
    }
}
