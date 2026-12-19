package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import net.minecraft.advancements.critereon.LocationPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Reuses per-dispatch {@link TriggerEvalCache} results for {@code isLoaded}, {@code getBiome},
 * and {@code getStructureWithPieceAt} inside MC 1.20.1 {@link LocationPredicate#matches}.
 */
@Mixin(LocationPredicate.class)
public abstract class MixinLocationPredicate {

    @WrapOperation(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;isLoaded(Lnet/minecraft/core/BlockPos;)Z"
            )
    )
    private boolean dpturbo$cachedIsLoaded(ServerLevel level, BlockPos pos, Operation<Boolean> original) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.isLoaded(level, pos);
        }
        return original.call(level, pos);
    }

    @WrapOperation(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;getBiome(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;"
            )
    )
    private Holder<Biome> dpturbo$cachedGetBiome(ServerLevel level, BlockPos pos, Operation<Holder<Biome>> original) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.getBiome(level, pos);
        }
        return original.call(level, pos);
    }

    @WrapOperation(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/StructureManager;getStructureWithPieceAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/resources/ResourceKey;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"
            )
    )
    private StructureStart dpturbo$cachedStructure(
            StructureManager instance,
            BlockPos pos,
            ResourceKey<Structure> key,
            Operation<StructureStart> original,
            @Local(argsOnly = true) ServerLevel level
    ) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.getStructureStart(level, pos, key);
        }
        return original.call(instance, pos, key);
    }
}
