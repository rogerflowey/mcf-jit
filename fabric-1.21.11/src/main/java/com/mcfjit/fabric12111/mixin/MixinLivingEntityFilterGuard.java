package com.mcfjit.fabric12111.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.fabric12111.FilteringValueOutput;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.List;
import java.util.Map;

/**
 * Skips eager pre-computations in {@link LivingEntity#addAdditionalSaveData(ValueOutput)}
 * ({@code Brain.serializeStart}, {@code AttributeMap.pack}, and {@code active_effects} list copy +
 * {@code Codec.listOf()} allocation) when {@link FilteringValueOutput} does not want the corresponding key.
 */
@Mixin(LivingEntity.class)
public abstract class MixinLivingEntityFilterGuard {

    @Unique
    private static final DataResult<Tag> MCFJIT$SKIPPED_BRAIN = DataResult.success(EndTag.INSTANCE);

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/Brain;serializeStart(Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/DataResult;"
            )
    )
    private DataResult<Tag> mcfjit$skipBrainSerializeIfUnwanted(
            Brain<?> instance,
            DynamicOps<Tag> ops,
            Operation<DataResult<Tag>> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "Brain")) {
            return MCFJIT$SKIPPED_BRAIN;
        }
        return original.call(instance, ops);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/attributes/AttributeMap;pack()Ljava/util/List;"
            )
    )
    private List<AttributeInstance.Packed> mcfjit$skipAttributesPackIfUnwanted(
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
    private boolean mcfjit$skipActiveEffectsIfUnwanted(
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
