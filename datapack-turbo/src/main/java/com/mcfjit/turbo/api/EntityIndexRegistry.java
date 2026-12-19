package com.mcfjit.turbo.api;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import net.minecraft.server.level.ServerLevel;
import org.jetbrains.annotations.Nullable;

/**
 * Entry point for obtaining the live {@link EntityIndexAccess} associated with a {@link ServerLevel}.
 */
public final class EntityIndexRegistry {

    private EntityIndexRegistry() {
    }

    /**
     * Returns the live secondary entity index for {@code level}, or {@code null} if {@code level} is null
     * or the mixin was not applied.
     */
    @Nullable
    public static EntityIndexAccess get(@Nullable ServerLevel level) {
        if (level instanceof IndexedServerLevel indexed) {
            return indexed.dpturbo$getEntityIndex();
        }
        return null;
    }
}
