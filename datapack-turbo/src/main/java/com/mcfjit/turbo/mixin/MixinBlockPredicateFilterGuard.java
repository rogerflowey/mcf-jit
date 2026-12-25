package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.advancements.criterion.BlockPredicate;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
//? if >=1.20.5 {
import net.minecraft.core.HolderLookup;
import net.minecraft.world.level.LevelReader;
//? } else {
//import net.minecraft.server.level.ServerLevel;
//import org.spongepowered.asm.mixin.Final;
//import org.spongepowered.asm.mixin.Shadow;
//import java.util.Optional;
//? }

/**
 * Accelerates {@link BlockPredicate} block-entity NBT matching via composable MixinExtras
 * {@link WrapOperation} (zero {@code @Redirect}/{@code @Overwrite}, ADR-6) so only the top-level
 * keys present in {@link NbtPredicate#tag()} are serialized via {@link EntityNbtFilterBridge}.
 */
@Mixin(BlockPredicate.class)
public abstract class MixinBlockPredicateFilterGuard {

    //? if >=1.20.5 {
    @WrapOperation(
            method = "matchesBlockEntity(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/advancements/criterion/NbtPredicate;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/entity/BlockEntity;saveWithFullMetadata(Lnet/minecraft/core/HolderLookup$Provider;)Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$saveBlockEntityFilteredForPredicate(
            BlockEntity be,
            HolderLookup.Provider registries,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) LevelReader level,
            @Local(argsOnly = true) NbtPredicate nbtPredicate
    ) {
        CompoundTag filtered = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                level, be, registries, nbtPredicate);
        return filtered != null ? filtered : original.call(be, registries);
    }
    //? } else {
    //@Shadow
    //@Final
    //private Optional<NbtPredicate> nbt;
    //
    //@WrapOperation(
    //        method = "matches(Lnet/minecraft/server/level/ServerLevel;Lnet/minecraft/core/BlockPos;)Z",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/level/block/entity/BlockEntity;saveWithFullMetadata()Lnet/minecraft/nbt/CompoundTag;"
    //        )
    //)
    //private CompoundTag dpturbo$saveBlockEntityFilteredForPredicate(
    //        BlockEntity be,
    //        Operation<CompoundTag> original,
    //        @Local(argsOnly = true) ServerLevel level
    //) {
    //    NbtPredicate pred = this.nbt.orElse(null);
    //    CompoundTag filtered = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
    //            level, be, null, pred);
    //    return filtered != null ? filtered : original.call(be);
    //}
    //? }
}
