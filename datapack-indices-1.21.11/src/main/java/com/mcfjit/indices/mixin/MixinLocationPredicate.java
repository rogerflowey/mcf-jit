package com.mcfjit.indices.mixin;

import com.mcfjit.indices.advancement.TriggerEvalCache;
import net.minecraft.advancements.criterion.LocationPredicate;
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
import org.spongepowered.asm.mixin.injection.Redirect;

/**
 * Memoizes {@code level.isLoaded(pos)}, {@code level.getBiome(pos)}, and
 * {@code structureManager.getStructureWithPieceAt(pos, structures)} within the read-only
 * Phase 1 evaluation pass of an advancement trigger via {@link TriggerEvalCache}.
 */
@Mixin(LocationPredicate.class)
public abstract class MixinLocationPredicate {

    @Redirect(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;isLoaded(Lnet/minecraft/core/BlockPos;)Z"
            )
    )
    private boolean dpindex$cachedIsLoaded(ServerLevel level, BlockPos pos) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.isLoaded(level, pos);
        }
        return level.isLoaded(pos);
    }

    @Redirect(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/server/level/ServerLevel;getBiome(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/core/Holder;"
            )
    )
    private Holder<Biome> dpindex$cachedGetBiome(ServerLevel level, BlockPos pos) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null && cache.matchesLevel(level)) {
            return cache.getBiome(level, pos);
        }
        return level.getBiome(pos);
    }

    @Redirect(
            method = "matches(Lnet/minecraft/server/level/ServerLevel;DDD)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/StructureManager;getStructureWithPieceAt(Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/HolderSet;)Lnet/minecraft/world/level/levelgen/structure/StructureStart;"
            )
    )
    private StructureStart dpindex$cachedStructureCheck(
            StructureManager structureManager,
            BlockPos pos,
            HolderSet<Structure> structures
    ) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        if (cache != null) {
            return cache.getStructureWithPieceAt(structureManager, pos, structures);
        }
        return structureManager.getStructureWithPieceAt(pos, structures);
    }
}
