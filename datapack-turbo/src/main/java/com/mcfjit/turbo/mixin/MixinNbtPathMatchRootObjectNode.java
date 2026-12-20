package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.nbt.NbtPathRootFilterNodeAccess;
import net.minecraft.nbt.CompoundTag;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Set;

@Mixin(targets = "net.minecraft.commands.arguments.NbtPathArgument$MatchRootObjectNode")
public abstract class MixinNbtPathMatchRootObjectNode implements NbtPathRootFilterNodeAccess {

    @Unique
    private Set<String> dpturbo$rootKeys = Set.of();

    @Inject(method = "<init>(Lnet/minecraft/nbt/CompoundTag;)V", at = @At("TAIL"))
    private void dpturbo$captureRootFilterKeys(CompoundTag pattern, CallbackInfo ci) {
        if (pattern != null && !pattern.isEmpty()) {
            //? if >=1.21.5 {
            this.dpturbo$rootKeys = Set.copyOf(pattern.keySet());
            //? } else {
            //this.dpturbo$rootKeys = Set.copyOf(pattern.getAllKeys());
            //? }
        }
    }

    @Override
    public Set<String> dpturbo$rootFilterKeys() {
        return this.dpturbo$rootKeys;
    }
}
