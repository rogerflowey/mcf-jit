package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.advancements.predicates.BlockPredicate;
import net.minecraft.advancements.predicates.NbtPredicate;
//? if >=26.4 {
import net.minecraft.core.HolderGetter;
//? }
import net.minecraft.core.HolderLookup;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Accelerates {@link BlockPredicate} block-entity NBT matching via composable MixinExtras
 * {@link WrapOperation} (zero {@code @Redirect}/{@code @Overwrite}, ADR-6) so only the top-level
 * keys present in {@link NbtPredicate#tag()} are serialized via {@link EntityNbtFilterBridge}.
 */
@Mixin(BlockPredicate.class)
public abstract class MixinBlockPredicateFilterGuard {

    //? if >=26.4 {
    @WrapOperation(
            method = "matchesBlockEntityData(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/advancements/predicates/NbtPredicate;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/level/block/entity/BlockEntity;saveWithFullMetadata(Lnet/minecraft/core/HolderGetter$Provider;)Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private static CompoundTag dpturbo$saveBlockEntityFilteredForPredicate(
            BlockEntity be,
            HolderGetter.Provider registries,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) LevelReader level,
            @Local(argsOnly = true) NbtPredicate nbtPredicate
    ) {
        HolderLookup.Provider lookup = (registries instanceof HolderLookup.Provider hl)
                ? hl
                : (level != null ? level.registryAccess() : null);
        CompoundTag filtered = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                level, be, lookup, nbtPredicate);
        return filtered != null ? filtered : original.call(be, registries);
    }
    //? } else if >=26.3 {
    //@WrapOperation(
    //        method = "matchesBlockEntityData(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/advancements/predicates/NbtPredicate;)Z",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/level/block/entity/BlockEntity;saveWithFullMetadata(Lnet/minecraft/core/HolderLookup$Provider;)Lnet/minecraft/nbt/CompoundTag;"
    //        )
    //)
    //private static CompoundTag dpturbo$saveBlockEntityFilteredForPredicate(
    //        BlockEntity be,
    //        HolderLookup.Provider registries,
    //        Operation<CompoundTag> original,
    //        @Local(argsOnly = true) LevelReader level,
    //        @Local(argsOnly = true) NbtPredicate nbtPredicate
    //) {
    //    CompoundTag filtered = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
    //            level, be, registries, nbtPredicate);
    //    return filtered != null ? filtered : original.call(be, registries);
    //}
    //? } else {
    //@WrapOperation(
    //        method = "matchesBlockEntity(Lnet/minecraft/world/level/LevelReader;Lnet/minecraft/world/level/block/entity/BlockEntity;Lnet/minecraft/advancements/criterion/NbtPredicate;)Z",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/level/block/entity/BlockEntity;saveWithFullMetadata(Lnet/minecraft/core/HolderLookup$Provider;)Lnet/minecraft/nbt/CompoundTag;"
    //        )
    //)
    //private static CompoundTag dpturbo$saveBlockEntityFilteredForPredicate(
    //        BlockEntity be,
    //        HolderLookup.Provider registries,
    //        Operation<CompoundTag> original,
    //        @Local(argsOnly = true) LevelReader level,
    //        @Local(argsOnly = true) NbtPredicate nbtPredicate
    //) {
    //    CompoundTag filtered = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
    //            level, be, registries, nbtPredicate);
    //    return filtered != null ? filtered : original.call(be, registries);
    //}
    //? }
}
