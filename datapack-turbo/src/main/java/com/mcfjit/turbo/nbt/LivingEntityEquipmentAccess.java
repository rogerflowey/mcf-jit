package com.mcfjit.turbo.nbt;

//? if >=1.21.6 {
import net.minecraft.world.entity.EntityEquipment;
//? }

/**
 * Internal bridge exposing {@code LivingEntity.equipment} (MC 1.21.6+) via
 * {@code MixinLivingEntityFilterGuard} for direct {@code equipment} NBT reads without
 * executing {@code ServerPlayer.addAdditionalSaveData} / {@code Entity.saveWithoutId}.
 */
public interface LivingEntityEquipmentAccess {

    //? if >=1.21.6 {
    EntityEquipment dpturbo$getEquipment();
    //? }
}
