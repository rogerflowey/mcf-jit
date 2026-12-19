package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import net.minecraft.advancements.predicates.LocationPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Memoizes {@code level.isLoaded(pos)}, {@code level.getBiome(pos)}, and
 * {@code structureManager.getStructureWithPieceAt(pos, structures)} within the read-only
 * Phase 1 evaluation pass of an advancement trigger via {@link TriggerEvalCache}.
 * <p>
 * Uses composable MixinExtras {@link WrapOperation} exclusively (zero {@code @Redirect}, ADR-6).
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
    private boolean dpturbo$cachedIsLoaded(
            ServerLevel level,
            BlockPos pos,
            Operation<Boolean> original
    ) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.isLoaded(level, pos, original);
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
    private Holder<Biome> dpturbo$cachedGetBiome(
            ServerLevel level,
            BlockPos pos,
            Operation<Holder<Biome>> original
    ) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.getBiome(level, pos, original);
        }
        return original.call(level, pos);
    }

    @WrapOperation(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/StructureManager;getStructureWithPieceAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/HolderSet;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"
            )
    )
    private StructureStart dpturbo$cachedStructureCheck(
            StructureManager structureManager,
            BlockPos pos,
            HolderSet<Structure> structures,
            Operation<StructureStart> original
    ) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null) {
            return cache.getStructureWithPieceAt(structureManager, pos, structures, original);
        }
        return original.call(structureManager, pos, structures);
    }
}
