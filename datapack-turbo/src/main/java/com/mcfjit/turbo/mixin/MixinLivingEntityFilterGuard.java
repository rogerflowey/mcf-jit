package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
//? if >=1.21.6 {
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import com.mcfjit.turbo.nbt.LivingEntityEquipmentAccess;
import com.mcfjit.turbo.nbt.PatchingValueInput;
import com.mcfjit.turbo.nbt.SelectiveNbtKeys;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.ai.attributes.AttributeInstance;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import java.util.List;
//? } else {
//import com.mcfjit.turbo.nbt.FilteringCompoundTag;
//import net.minecraft.nbt.CompoundTag;
//import net.minecraft.nbt.ListTag;
//? }
import com.mojang.serialization.DataResult;
import com.mojang.serialization.DynamicOps;
import net.minecraft.core.Holder;
import net.minecraft.nbt.EndTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.ai.Brain;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Map;

/**
 * Skips eager pre-computations in {@code LivingEntity.addAdditionalSaveData(...)}
 * ({@code Brain.serializeStart}, {@code AttributeMap.pack/save}, and {@code active_effects}
 * serialization) when the filtered output does not want the corresponding key (ADR-6).
 * <p>
 * Strictly guards {@code Map.isEmpty()} by field identity ({@code instance == this.activeEffects})
 * so unrelated {@code Map.isEmpty()} calls (Vanilla or modded) can never be swallowed.
 */
//? if >=1.21.6 {
@Mixin(LivingEntity.class)
public abstract class MixinLivingEntityFilterGuard implements LivingEntityEquipmentAccess {
//? } else {
//@Mixin(LivingEntity.class)
//public abstract class MixinLivingEntityFilterGuard {
//? }

    @Unique
    private static final DataResult<Tag> DPTURBO$SKIPPED_BRAIN = DataResult.success(EndTag.INSTANCE);

    //? if >=1.21 {
    @Unique
    private static final String DPTURBO$ATTRIBUTES_KEY = "attributes";
    //? } else {
    //@Unique
    //private static final String DPTURBO$ATTRIBUTES_KEY = "Attributes";
    //? }

    @Shadow
    @Final
    private Map<Holder<MobEffect>, MobEffectInstance> activeEffects;

    //? if >=1.21.6 {
    @Shadow
    @Final
    protected EntityEquipment equipment;

    @Override
    public EntityEquipment dpturbo$getEquipment() {
        return this.equipment;
    }
    //? }

    //? if >=1.21.6 {
    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/ai/Brain;serializeStart(Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/DataResult;"
            )
    )
    private DataResult<Tag> dpturbo$skipBrainSerializeIfUnwanted(
            Brain<?> instance,
            DynamicOps<Tag> ops,
            Operation<DataResult<Tag>> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "Brain")) {
            return DPTURBO$SKIPPED_BRAIN;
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
        if (instance == this.activeEffects && FilteringValueOutput.shouldSkipKey(output, "active_effects")) {
            return true;
        }
        return original.call(instance);
    }

    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Map;clear()V"
            )
    )
    private void dpturbo$preserveActiveEffectsOnPatchLoad(
            Map<?, ?> instance,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (instance == this.activeEffects && PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_ACTIVE_EFFECTS)) {
            return;
        }
        original.call(instance);
    }

    @WrapOperation(
            method = "readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/EntityEquipment;setAll(Lnet/minecraft/world/entity/EntityEquipment;)V"
            )
    )
    private void dpturbo$preserveEquipmentOnPatchLoad(
            EntityEquipment instance,
            EntityEquipment source,
            Operation<Void> original,
            @Local(argsOnly = true) ValueInput input
    ) {
        if (instance == this.equipment && PatchingValueInput.shouldSkipBit(input, SelectiveNbtKeys.BIT_EQUIPMENT)) {
            return;
        }
        original.call(instance, source);
    }
    //? } else {
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/ai/Brain;serializeStart(Lcom/mojang/serialization/DynamicOps;)Lcom/mojang/serialization/DataResult;"
    //        )
    //)
    //private DataResult<Tag> dpturbo$skipBrainSerializeIfUnwanted(
    //        Brain<?> instance,
    //        DynamicOps<Tag> ops,
    //        Operation<DataResult<Tag>> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, "Brain")) {
    //        return DPTURBO$SKIPPED_BRAIN;
    //    }
    //    return original.call(instance, ops);
    //}
    //
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/ai/attributes/AttributeMap;save()Lnet/minecraft/nbt/ListTag;"
    //        )
    //)
    //private ListTag dpturbo$skipAttributesSaveIfUnwanted(
    //        AttributeMap instance,
    //        Operation<ListTag> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (FilteringCompoundTag.shouldSkipKey(output, DPTURBO$ATTRIBUTES_KEY)) {
    //        return new ListTag();
    //    }
    //    return original.call(instance);
    //}
    //
    //@WrapOperation(
    //        method = "addAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Ljava/util/Map;isEmpty()Z"
    //        )
    //)
    //private boolean dpturbo$skipActiveEffectsIfUnwanted(
    //        Map<?, ?> instance,
    //        Operation<Boolean> original,
    //        @Local(argsOnly = true) CompoundTag output
    //) {
    //    if (instance == this.activeEffects && FilteringCompoundTag.shouldSkipKey(output, "active_effects")) {
    //        return true;
    //    }
    //    return original.call(instance);
    //}
    //? }
}
