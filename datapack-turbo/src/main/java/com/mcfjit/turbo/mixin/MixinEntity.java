package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mcfjit.turbo.entity.ObservingTagSet;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.ValueInput;
//? } else {
//import net.minecraft.nbt.CompoundTag;
//? }
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

/**
 * Replaces {@link Entity#tags} at construction time with an intrinsic {@link ObservingTagSet}
 * (ADR-6), ensuring {@code addTag}, {@code removeTag}, {@code Entity.load}, and direct
 * {@code entity.getTags()} mutations by third-party mods all stay 100% synchronized with
 * {@link com.mcfjit.turbo.entity.ServerLevelEntityIndex}.
 * <p>
 * Uses an exception-safe {@code try/finally} bulk-load wrapper on {@code Entity.load}
 * with zero {@code ThreadLocal} state and zero fragile bytecode ordinal anchors.
 */
@Mixin(Entity.class)
public abstract class MixinEntity {

    @Shadow
    @Final
    @Mutable
    private Set<String> tags;

    @Inject(
            method = "<init>(Lnet/minecraft/world/entity/EntityType;Lnet/minecraft/world/level/Level;)V",
            at = @At("TAIL")
    )
    private void dpturbo$wrapTagsSet(EntityType<?> entityType, Level level, CallbackInfo ci) {
        if (level != null && level.isClientSide()) {
            return;
        }
        if (!(this.tags instanceof ObservingTagSet)) {
            this.tags = new ObservingTagSet((Entity) (Object) this, this.tags);
        }
    }

    //? if >=1.21.6 {
    @WrapMethod(method = "load(Lnet/minecraft/world/level/storage/ValueInput;)V")
    private void dpturbo$bulkLoadTags(ValueInput input, Operation<Void> original) {
        if (this.tags instanceof ObservingTagSet obs) {
            obs.beginBulkLoad();
            try {
                original.call(input);
            } finally {
                obs.endBulkLoad();
            }
        } else {
            original.call(input);
        }
    }
    //? } else {
    //@WrapMethod(method = "load(Lnet/minecraft/nbt/CompoundTag;)V")
    //private void dpturbo$bulkLoadTags(CompoundTag input, Operation<Void> original) {
    //    if (this.tags instanceof ObservingTagSet obs) {
    //        obs.beginBulkLoad();
    //        try {
    //            original.call(input);
    //        } finally {
    //            obs.endBulkLoad();
    //        }
    //    } else {
    //        original.call(input);
    //    }
    //}
    //? }
}
