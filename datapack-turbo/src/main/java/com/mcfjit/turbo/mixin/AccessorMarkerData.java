package com.mcfjit.turbo.mixin;

//? if <1.21.6 {
//import net.minecraft.nbt.CompoundTag;
//import net.minecraft.world.entity.Marker;
//import org.spongepowered.asm.mixin.Mixin;
//import org.spongepowered.asm.mixin.gen.Accessor;
//
///**
// * Exposes {@link Marker#data} (MC &lt;1.21.6) for strictly read-only {@code data} NBT checks
// * without running {@code saveWithoutId} or {@code CompoundTag.copy()}.
// */
//@Mixin(Marker.class)
//public interface AccessorMarkerData {
//
//    @Accessor("data")
//    CompoundTag dpturbo$getData();
//
//    @Accessor("data")
//    void dpturbo$setData(CompoundTag data);
//}
//? } else {
/** Post-1.21.6 placeholder (gated off by {@link DatapackTurboMixinPlugin}). */
public interface AccessorMarkerData {
}
//? }
