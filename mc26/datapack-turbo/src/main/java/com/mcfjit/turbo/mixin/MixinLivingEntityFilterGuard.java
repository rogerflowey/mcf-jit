package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Map;

/**
 * Skips eager pre-computations in {@code LivingEntity.addAdditionalSaveData(ValueOutput)}
 * ({@code Brain.pack}, {@code AttributeMap.pack}, and {@code active_effects}
 * serialization) when the filtered output does not want the corresponding key.
 */
@Mixin(LivingEntity.class)
public abstract class MixinLivingEntityFilterGuard {

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/Brain;pack()Lnet/minecraft/world/entity/ai/Brain$Packed;"
            )
    )
    private Brain.Packed dpturbo$skipBrainPackIfUnwanted(
            Brain<?> instance,
            Operation<Brain.Packed> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "Brain")) {
            return Brain.Packed.EMPTY;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/attributes/AttributeMap;pack()Ljava/util/List;"
            )
    )
    private List<AttributeInstance.Packed> dpturbo$skipAttributesPackIfUnwanted(
            AttributeMap instance,
            Operation<List<AttributeInstance.Packed>> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "attributes")) {
            return List.of();
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;isEmpty()Z"
            )
    )
    private boolean dpturbo$skipActiveEffectsIfUnwanted(
            Map<?, ?> instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "active_effects")) {
            return true;
        }
        return original.call(instance);
    }
}
