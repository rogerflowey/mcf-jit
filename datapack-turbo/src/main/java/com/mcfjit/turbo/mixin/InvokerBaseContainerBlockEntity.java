package com.mcfjit.turbo.mixin;

//? if >=1.20.5 {
import net.minecraft.core.NonNullList;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Exposes {@link BaseContainerBlockEntity#getItems()} and {@link BaseContainerBlockEntity#setItems}
 * (MC &gt;=1.20.5) so selective BlockEntity writes modifying non-{@code Items} keys preserve live
 * container slots without serializing or deserializing every {@link ItemStack}.
 */
@Mixin(BaseContainerBlockEntity.class)
public interface InvokerBaseContainerBlockEntity {

    @Invoker("getItems")
    NonNullList<ItemStack> dpturbo$getItems();

    @Invoker("setItems")
    void dpturbo$setItems(NonNullList<ItemStack> items);
}
//? } else {
///** Pre-1.20.5 placeholder (gated off by {@link DatapackTurboMixinPlugin}). */
//public interface InvokerBaseContainerBlockEntity {
//}
//? }
