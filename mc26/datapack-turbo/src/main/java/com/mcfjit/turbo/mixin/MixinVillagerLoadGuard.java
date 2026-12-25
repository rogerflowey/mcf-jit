package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.PatchingValueInput;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.ai.gossip.GossipContainer;
import net.minecraft.world.entity.npc.villager.Villager;
import net.minecraft.world.level.storage.ValueInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Selective deserialization load guards for {@link Villager#readAdditionalSaveData}:
 * skips {@code GossipContainer} clear/reload and expensive {@link Villager#refreshBrain(ServerLevel)}
 * when {@code Gossips}/{@code Brain} (and {@code VillagerData}/{@code Age}) were not modified.
 */
@Mixin(Villager.class)
public abstract class MixinVillagerLoadGuard {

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
                    target = "Lnet/minecraft/world/entity/npc/villager/Villager;refreshBrain(Lnet/minecraft/server/level/ServerLevel;)V"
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
}
