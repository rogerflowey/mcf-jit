package com.mcfjit.turbo.nbt;

import net.minecraft.world.entity.EntityEquipment;

/**
 * Internal bridge exposing {@code LivingEntity.equipment} via
 * {@code MixinLivingEntityFilterGuard} for direct {@code equipment} NBT reads without
 * executing {@code ServerPlayer.addAdditionalSaveData} / {@code Entity.saveWithoutId}.
 */
public interface LivingEntityEquipmentAccess {

    EntityEquipment dpturbo$getEquipment();
}
