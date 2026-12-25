package com.mcfjit.turbo.mixin;

//? if >=1.20.5 {
import com.mcfjit.turbo.nbt.EncodedItemStackCache;
import com.mcfjit.turbo.nbt.VersionedComponentMap;
import net.minecraft.core.component.PatchedDataComponentMap;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.item.ItemStack;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;

/**
 * Intrinsic per-{@link ItemStack} transient NBT encoding cache (MC &gt;=1.20.5, zero global map,
 * zero strong {@code RegistryOps}/{@code HolderLookup.Provider} pinning). Validated by exact
 * {@code (count, componentVersion, regEpoch)} triple and reclaimed automatically when the
 * {@link ItemStack} is garbage-collected.
 */
@Mixin(ItemStack.class)
public abstract class MixinItemStack implements EncodedItemStackCache {

    @Shadow
    @Final
    private PatchedDataComponentMap components;

    @Unique
    @Nullable
    private transient CompoundTag dpturbo$cachedTag;

    @Unique
    private transient int dpturbo$cachedCount;

    @Unique
    private transient int dpturbo$cachedCompVer;

    @Unique
    private transient int dpturbo$cachedRegEpoch;

    @Override
    public boolean dpturbo$isComponentVersioned() {
        return ((Object) this.components) instanceof VersionedComponentMap;
    }

    @Override
    public int dpturbo$getComponentVersion() {
        PatchedDataComponentMap map = this.components;
        return ((Object) map) instanceof VersionedComponentMap versioned
                ? versioned.dpturbo$getVersion()
                : 0;
    }

    @Override
    @Nullable
    public CompoundTag dpturbo$getCachedEncodedTag(int count, int compVer, int regEpoch) {
        CompoundTag tag = this.dpturbo$cachedTag;
        if (tag != null
                && regEpoch != 0
                && this.dpturbo$cachedCount == count
                && this.dpturbo$cachedCompVer == compVer
                && this.dpturbo$cachedRegEpoch == regEpoch) {
            return tag;
        }
        return null;
    }

    @Override
    public void dpturbo$setCachedEncodedTag(CompoundTag tag, int count, int compVer, int regEpoch) {
        this.dpturbo$cachedCount = count;
        this.dpturbo$cachedCompVer = compVer;
        this.dpturbo$cachedRegEpoch = regEpoch;
        this.dpturbo$cachedTag = tag;
    }

    @Override
    public void dpturbo$invalidateEncodedTag() {
        this.dpturbo$cachedTag = null;
        this.dpturbo$cachedRegEpoch = 0;
    }
}
//? } else {
///** Pre-1.20.5 placeholder (gated off by {@link DatapackTurboMixinPlugin}). */
//public interface MixinItemStack {
//}
//? }
