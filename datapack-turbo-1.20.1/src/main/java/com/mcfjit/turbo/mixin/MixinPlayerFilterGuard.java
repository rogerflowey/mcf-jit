package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringCompoundTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips 41-slot {@code Inventory.save} and 27-slot {@code PlayerEnderChestContainer.createTag}
 * in MC 1.20.1 {@link Player#addAdditionalSaveData(CompoundTag)} when {@link FilteringCompoundTag}
 * does not want {@code "Inventory"} / {@code "EnderItems"}.
 */
@Mixin(Player.class)
public abstract class MixinPlayerFilterGuard {

    @Unique
    private static final ListTag DPTURBO$EMPTY_LIST = new ListTag();

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;save(Lnet/minecraft/nbt/ListTag;)Lnet/minecraft/nbt/ListTag;"
            )
    )
    private ListTag dpturbo$skipInventoryIfUnwanted(
            Inventory instance,
            ListTag listTag,
            Operation<ListTag> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "Inventory")) {
            return listTag;
        }
        return original.call(instance, listTag);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/PlayerEnderChestContainer;createTag()Lnet/minecraft/nbt/ListTag;"
            )
    )
    private ListTag dpturbo$skipEnderItemsIfUnwanted(
            PlayerEnderChestContainer instance,
            Operation<ListTag> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "EnderItems")) {
            return DPTURBO$EMPTY_LIST;
        }
        return original.call(instance);
    }
}
