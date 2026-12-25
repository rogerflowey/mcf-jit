package com.mcfjit.turbo.mixin;

//? if >=1.21.6 {
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.component.CustomData;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link Entity#customData} (MC 1.21.5+ replacement for {@code Marker.data})
 * for strictly read-only {@code data} NBT checks without running {@code saveWithoutId}
 * or {@code CompoundTag.copy()}.
 */
@Mixin(Entity.class)
public interface AccessorEntityCustomData {

    @Accessor("customData")
    CustomData dpturbo$getCustomData();

    @Accessor("customData")
    void dpturbo$setCustomData(CustomData customData);
}
//? } else {
///** Pre-1.21.6 placeholder (gated off by {@link DatapackTurboMixinPlugin}). */
//public interface AccessorEntityCustomData {
//}
//? }
