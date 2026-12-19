package com.mcfjit.turbo.api;

import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.loot.LootContext;
import org.jetbrains.annotations.Nullable;

/**
 * Optional zero-coupling Service Provider Interface allowing a companion JIT compiler mod
 * (such as {@code mcf-jit}) to accelerate named {@code minecraft:reference} loot predicates
 * evaluated inside {@code datapack-turbo}'s advancement triggers without {@code datapack-turbo}
 * depending on any JIT library.
 */
public final class PredicateFastPathSpi {

    public interface Provider {
        /**
         * Attempts to evaluate a named {@code ConditionReference} predicate via compiled bytecode.
         *
         * @return {@code Boolean.TRUE} / {@code Boolean.FALSE} if handled natively,
         *         or {@code null} to fall back cleanly to Vanilla {@code ConditionReference.test}.
         */
        @Nullable
        Boolean tryEvalReference(ResourceLocation predId, LootContext context);

        default void onServerReload(@Nullable MinecraftServer server) {}
    }

    private static volatile @Nullable Provider provider;

    private PredicateFastPathSpi() {}

    public static void register(@Nullable Provider p) {
        provider = p;
    }

    @Nullable
    public static Provider getProvider() {
        return provider;
    }

    @Nullable
    public static Boolean tryEvalReference(ResourceLocation predId, LootContext context) {
        Provider p = provider;
        return p != null ? p.tryEvalReference(predId, context) : null;
    }

    public static void notifyReload(@Nullable MinecraftServer server) {
        Provider p = provider;
        if (p != null) {
            p.onServerReload(server);
        }
    }
}
