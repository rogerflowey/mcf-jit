package com.mcfjit.turbo.api;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Stable lookup facade allowing companion mods (e.g., {@code mcf-jit}) to obtain the live
 * {@link EntityIndexAccess} for a {@link ServerLevel}.
 */
public final class EntityIndexRegistry {

    private EntityIndexRegistry() {}

    @Nullable
    public static EntityIndexAccess get(@Nullable ServerLevel level) {
        if (level instanceof IndexedServerLevel indexed) {
            return indexed.dpturbo$getEntityIndex();
        }
        return null;
    }
}
