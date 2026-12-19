package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringCompoundTag;
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

/**
 * Skips eager pre-computations in MC 1.20.1 {@link LivingEntity#addAdditionalSaveData(CompoundTag)}
 * ({@code Attributes}, {@code ActiveEffects}, {@code Brain}) when {@link FilteringCompoundTag}
 * does not want those keys.
 */
@Mixin(LivingEntity.class)
public abstract class MixinLivingEntityFilterGuard {

    @Unique
    private static final DataResult<Tag> DPTURBO$SKIPPED_BRAIN = DataResult.success(EndTag.INSTANCE);

    @Unique
    private static final ListTag DPTURBO$EMPTY_LIST = new ListTag();

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/attributes/AttributeMap;save()Lnet/minecraft/nbt/ListTag;"
            )
    )
    private ListTag dpturbo$skipAttributesIfUnwanted(
            AttributeMap instance,
            Operation<ListTag> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "Attributes")) {
            return DPTURBO$EMPTY_LIST;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/Map;isEmpty()Z")
    )
    private boolean dpturbo$skipActiveEffectsIfUnwanted(
            Map<?, ?> instance,
            Operation<Boolean> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "ActiveEffects")) {
            return true;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/Brain;serializeStart(Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/DataResult;"
            )
    )
    private DataResult<Tag> dpturbo$skipBrainSerializeIfUnwanted(
            Brain<?> instance,
            DynamicOps<Tag> ops,
            Operation<DataResult<Tag>> original,
            @Local(argsOnly = true) CompoundTag tag
    ) {
        if (FilteringCompoundTag.shouldSkipKey(tag, "Brain")) {
            return DPTURBO$SKIPPED_BRAIN;
        }
        return original.call(instance, ops);
    }
}
