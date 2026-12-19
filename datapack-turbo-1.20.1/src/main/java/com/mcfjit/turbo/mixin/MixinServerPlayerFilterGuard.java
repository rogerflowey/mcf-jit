package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringCompoundTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.ServerRecipeBook;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips {@code ServerRecipeBook.toNbt()} (thousands of recipe strings!) and recursive
 * {@code RootVehicle} serialization in MC 1.20.1 {@link ServerPlayer#addAdditionalSaveData(CompoundTag)}
 * when {@link FilteringCompoundTag} does not want {@code "recipeBook"} / {@code "RootVehicle"}.
 */
@Mixin(ServerPlayer.class)
public abstract class MixinServerPlayerFilterGuard {

    @Unique
    private static final CompoundTag DPTURBO$EMPTY_COMPOUND = new CompoundTag();

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/stats/ServerRecipeBook;toNbt()Lnet/minecraft/nbt/CompoundTag;"
            )
    )
    private CompoundTag dpturbo$skipRecipeBookIfUnwanted(
            ServerRecipeBook instance,
            Operation<CompoundTag> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "recipeBook")) {
            return DPTURBO$EMPTY_COMPOUND;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;hasExactlyOnePlayerPassenger()Z"
            )
    )
    private boolean dpturbo$skipRootVehicleIfUnwanted(
            Entity instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "RootVehicle")) {
            return false;
        }
        return original.call(instance);
    }
}
