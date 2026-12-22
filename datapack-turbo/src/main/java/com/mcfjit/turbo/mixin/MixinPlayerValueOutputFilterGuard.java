package com.mcfjit.turbo.mixin;

//? if >=1.21.6 {
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;
import com.mcfjit.turbo.nbt.FilteringValueOutput;
import com.mcfjit.turbo.nbt.NoOpValueOutput;
import net.minecraft.world.ItemStackWithSlot;
import net.minecraft.world.entity.player.Abilities;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.PlayerEnderChestContainer;
import net.minecraft.world.level.storage.ValueOutput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Skips eager {@code Inventory.save(TypedOutputList)}, {@code PlayerEnderChestContainer.storeAsSlots(TypedOutputList)},
 * and {@code Abilities.pack()} pre-computation in {@link Player#addAdditionalSaveData(ValueOutput)} on MC
 * {@code >= 1.21.6} when {@link FilteringValueOutput} does not want {@code "Inventory"}, {@code "EnderItems"},
 * or {@code "abilities"}.
 * <p>
 * Lazily caches an immutable non-null empty {@link Abilities.Packed} record to avoid classloading
 * {@code Abilities.Packed.<clinit>} during mixin initialization and to preserve non-null contracts for
 * downstream wrappers.
 */
@Mixin(Player.class)
public abstract class MixinPlayerValueOutputFilterGuard {

    @Unique
    private static volatile Abilities.Packed dpturbo$emptyAbilities;

    @Unique
    private static Abilities.Packed dpturbo$getEmptyAbilities() {
        Abilities.Packed packed = dpturbo$emptyAbilities;
        if (packed == null) {
            packed = new Abilities.Packed(false, false, false, false, false, 0.0f, 0.0f);
            dpturbo$emptyAbilities = packed;
        }
        return packed;
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Inventory;save(Lnet/minecraft/world/level/storage/ValueOutput$TypedOutputList;)V"
            )
    )
    private void dpturbo$skipInventorySaveIfUnwanted(
            Inventory instance,
            ValueOutput.TypedOutputList<ItemStackWithSlot> list,
            Operation<Void> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (list == NoOpValueOutput.NoOpTypedOutputList.INSTANCE
                || FilteringValueOutput.shouldSkipKey(output, "Inventory")) {
            return;
        }
        original.call(instance, list);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/inventory/PlayerEnderChestContainer;storeAsSlots(Lnet/minecraft/world/level/storage/ValueOutput$TypedOutputList;)V"
            )
    )
    private void dpturbo$skipEnderItemsIfUnwanted(
            PlayerEnderChestContainer instance,
            ValueOutput.TypedOutputList<ItemStackWithSlot> list,
            Operation<Void> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (list == NoOpValueOutput.NoOpTypedOutputList.INSTANCE
                || FilteringValueOutput.shouldSkipKey(output, "EnderItems")) {
            return;
        }
        original.call(instance, list);
    }

    @WrapOperation(
            method = "addAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueOutput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/player/Abilities;pack()Lnet/minecraft/world/entity/player/Abilities$Packed;"
            )
    )
    private Abilities.Packed dpturbo$skipAbilitiesPackIfUnwanted(
            Abilities instance,
            Operation<Abilities.Packed> original,
            @Local(argsOnly = true) ValueOutput output
    ) {
        if (FilteringValueOutput.shouldSkipKey(output, "abilities")) {
            return dpturbo$getEmptyAbilities();
        }
        return original.call(instance);
    }
}
//? } else {
///**
// * Non-mixin compile stub on MC {@code < 1.21.6} where {@code ValueOutput} is absent.
// * {@link DatapackTurboMixinPlugin} strictly omits this class on MC {@code < 1.21.6}.
// */
//public final class MixinPlayerValueOutputFilterGuard {
//    private MixinPlayerValueOutputFilterGuard() {}
//}
//? }
