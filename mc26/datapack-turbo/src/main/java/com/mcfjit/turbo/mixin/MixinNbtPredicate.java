package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.advancements.predicates.NbtPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Accelerates {@link NbtPredicate#matches(Entity)} (used by Advancements, Predicates,
 * LootTables, and 1.21+ Enchantments) via {@link EntityNbtFilterBridge} so only the
 * top-level NBT keys present in {@link #tag} are serialized.
 */
@Mixin(NbtPredicate.class)
public abstract class MixinNbtPredicate {

    @Shadow
    @Final
    private CompoundTag tag;

    @Inject(
            method = "matches(Lnet/minecraft/world/entity/Entity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$matchesEntityFiltered(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (entity != null && TurboConfig.isNbtFilterEnabled(TurboServerAccess.serverOf(entity))) {
            cir.setReturnValue(EntityNbtFilterBridge.matchesNbtPredicate(entity, this.tag));
        }
    }
}
