package com.mcfjit.turbo.nbt;

import net.minecraft.commands.arguments.NbtPathArgument;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.NbtPathArgument.NbtPath}
 * providing O(1) direct access to parsed {@code nodes} and memoized top-level root key(s)
 * on the {@code NbtPath} instance itself (ADR-6).
 */
public interface NbtPathAccess {

    final class NodesFieldHolder {
        @Nullable
        static final Field NODES_FIELD = findNodesField();

        private static @Nullable Field findNodesField() {
            for (Field f : NbtPathArgument.NbtPath.class.getDeclaredFields()) {
                if (f.getType().isArray() && !f.getType().getComponentType().isPrimitive()) {
                    f.setAccessible(true);
                    return f;
                }
            }
            return null;
        }

        private NodesFieldHolder() {}
    }

    @Nullable
    default Object[] dpturbo$getNodes() {
        Field f = NodesFieldHolder.NODES_FIELD;
        if (f == null) return null;
        try {
            return (Object[]) f.get(this);
        } catch (Throwable t) {
            if (t instanceof VirtualMachineError vme) throw vme;
            return null;
        }
    }

    boolean dpturbo$isTopKeyCached();

    @Nullable
    String dpturbo$getCachedTopKey();

    void dpturbo$cacheTopKey(@Nullable String key);

    boolean dpturbo$isMatchKeysCached();

    @Nullable
    Set<String> dpturbo$getCachedMatchKeys();

    void dpturbo$cacheMatchKeys(@Nullable Set<String> keys);
}
