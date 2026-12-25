package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
//? if >=1.21.6 {
import com.mcfjit.turbo.nbt.PatchingValueInput;
import net.minecraft.world.level.storage.ValueInput;
//? } else {
//import com.mcfjit.turbo.nbt.PatchingCompoundTag;
//import com.mojang.serialization.Dynamic;
//import net.minecraft.nbt.CompoundTag;
//? }
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.gossip.GossipContainer;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.Villager;
//? } else {
//import net.minecraft.world.entity.npc.Villager;
//? }
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Selective deserialization load guards for {@link Villager#readAdditionalSaveData}:
 * skips {@code GossipContainer} clear/reload and expensive {@link Villager#refreshBrain(ServerLevel)}
 * when {@code Gossips}/{@code Brain} (and {@code VillagerData}/{@code Age}) were not modified.
 */
@Mixin(Villager.class)
public abstract class MixinVillagerLoadGuard {

    //? if >=1.21.6 {
    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/gossip/GossipContainer;clear()V"
            )
    )
    private void dpturbo$preserveGossipsOnPatchLoad(
            GossipContainer instance,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_GOSSIPS)) {
            return;
        }
        original.call(instance);
    }

    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    //? if >=1.21.11 {
                    target = "Lnet/minecraft/world/entity/npc/villager/Villager;refreshBrain(Lnet/minecraft/server/level/ServerLevel;)V"
                    //? } else {
                    //target = "Lnet/minecraft/world/entity/npc/Villager;refreshBrain(Lnet/minecraft/server/level/ServerLevel;)V"
                    //? }
            )
    )
    private void dpturbo$skipRefreshBrainOnPatchLoad(
            Villager instance,
            ServerLevel level,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_BRAIN)) {
            return;
        }
        original.call(instance, level);
    }
    //? } else {
    //@WrapOperation(
    //        method = "readAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/ai/gossip/GossipContainer;update(Lcom/mojang/serialization/Dynamic;)V"
    //        )
    //)
    //private void dpturbo$preserveGossipsOnPatchLoad(
    //        GossipContainer instance,
    //        Dynamic<?> dynamic,
    //        Operation<Void> original,
    //        @Local(argsOnly = true) CompoundTag nbt
    //) {
    //    if (PatchingCompoundTag.shouldSkipBit(nbt, SelectiveNbtKeys.BIT_GOSSIPS)) {
    //        return;
    //    }
    //    original.call(instance, dynamic);
    //}
    //
    //@WrapOperation(
    //        method = "readAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/npc/Villager;refreshBrain(Lnet/minecraft/server/level/ServerLevel;)V"
    //        )
    //)
    //private void dpturbo$skipRefreshBrainOnPatchLoad(
    //        Villager instance,
    //        ServerLevel level,
    //        Operation<Void> original,
    //        @Local(argsOnly = true) CompoundTag nbt
    //) {
    //    if (PatchingCompoundTag.shouldSkipBit(nbt, SelectiveNbtKeys.BIT_BRAIN)) {
    //        return;
    //    }
    //    original.call(instance, level);
    //}
    //? }
}
