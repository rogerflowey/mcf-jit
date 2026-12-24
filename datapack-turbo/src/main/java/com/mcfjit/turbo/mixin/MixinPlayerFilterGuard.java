package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//? if >=1.20.5 {
import net.minecraft.core.HolderLookup;
//? }
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips eager {@code Inventory.save(ListTag)} and {@code PlayerEnderChestContainer.createTag(...)}
 * serialization in {@link Player#addAdditionalSaveData(CompoundTag)} on MC {@code < 1.21.6}
 * when {@link FilteringCompoundTag} does not want {@code "Inventory"} or {@code "EnderItems"}.
 * <p>
 * Returns fresh non-shared empty {@link ListTag} instances to avoid cross-call mutation hazards
 * if downstream wrappers inspect or modify the returned tag.
 */
@Mixin(Player.class)
public abstract class MixinPlayerFilterGuard {

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;save(Lnet/minecraft/nbt/ListTag;)Lnet/minecraft/nbt/ListTag;"
            )
    )
    private ListTag dpturbo$skipInventorySaveIfUnwanted(
            Inventory instance,
            ListTag listTag,
            Operation<ListTag> original,
            @Local(argsOnly = true) CompoundTag nbt
    ) {
        if (FilteringCompoundTag.shouldSkipKey(nbt, "Inventory")) {
            return listTag;
        }
        return original.call(instance, listTag);
    }

    //? if >=1.20.5 {
    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/PlayerEnderChestContainer;createTag(Lnet/minecraft/core/HolderLookup$Provider;)Lnet/minecraft/nbt/ListTag;"
            )
    )
    private ListTag dpturbo$skipEnderItemsIfUnwanted(
            PlayerEnderChestContainer instance,
            HolderLookup.Provider registries,
            Operation<ListTag> original,
            @Local(argsOnly = true) CompoundTag nbt
    ) {
        if (FilteringCompoundTag.shouldSkipKey(nbt, "EnderItems")) {
            return new ListTag();
        }
        return original.call(instance, registries);
    }
    //? } else {
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/inventory/PlayerEnderChestContainer;createTag()Lnet/minecraft/nbt/ListTag;"
    //        )
    //)
    //private ListTag dpturbo$skipEnderItemsIfUnwanted(
    //        PlayerEnderChestContainer instance,
    //        Operation<ListTag> original,
    //        @Local(argsOnly = true) CompoundTag nbt
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(nbt, "EnderItems")) {
    //        return new ListTag();
    //    }
    //    return original.call(instance);
    //}
    //? }
}
