package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.nbt.VersionedComponentMap;
import net.minecraft.core.component.PatchedDataComponentMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Tracks every mutation on {@link PatchedDataComponentMap} via a single transient integer
 * increment in {@code ensureMapOwnership()} — called unconditionally at entry of every mutator
 * ({@code set}, {@code remove}, {@code applyPatch}, {@code restorePatch}, {@code clearPatch},
 * and transitively {@code setAll}) across MC 26.1.2–26.4.1.
 */
@Mixin(PatchedDataComponentMap.class)
public abstract class MixinPatchedDataComponentMap implements VersionedComponentMap {

    @Unique
    private transient int dpturbo$version;

    @Inject(method = "ensureMapOwnership()V", at = @At("HEAD"))
    private void dpturbo$onEnsureMapOwnership(CallbackInfo ci) {
        this.dpturbo$version++;
    }

    @Override
    public int dpturbo$getVersion() {
        return this.dpturbo$version;
    }

    @Override
    public void dpturbo$bumpVersion() {
        this.dpturbo$version++;
    }
}
