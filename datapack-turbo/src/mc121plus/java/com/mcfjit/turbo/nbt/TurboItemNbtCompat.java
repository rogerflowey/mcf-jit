package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.mixin.AccessorCustomDataTag;
import com.mcfjit.turbo.mixin.AccessorMob;
import com.mojang.serialization.DataResult;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.LockCode;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.storage.loot.LootTable;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.TagValueOutput;
//? }
import org.jetbrains.annotations.Nullable;

import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * MC &gt;=1.20.5 version adapter for {@link EntityNbtFilterBridge}: DataComponents-backed
 * {@link ItemStack} caching (with epoch-based O(1) reload invalidation and vanilla-only component
 * guarding), {@link CustomData}, {@link LockCode}, {@link BlockEntity}, and {@link LootTable}
 * helpers. Zero virtual dispatch; all methods are {@code static} for direct JIT inlining.
 */
public final class TurboItemNbtCompat {

    private TurboItemNbtCompat() {}

    public static RegistryOps<Tag> createRegistryOps(HolderLookup.Provider registries) {
        return registries.createSerializationContext(NbtOps.INSTANCE);
    }

    /**
     * Strictly read-only access to {@link CustomData}'s backing {@link CompoundTag} without
     * paying a deep-copy. Callers MUST NEVER mutate the returned tag or leak mutable children
     * without calling {@code .copy()}.
     */
    @Nullable
    public static CompoundTag readCustomDataReadOnly(@Nullable CustomData customData) {
        if (customData == null || customData.isEmpty()) {
            return null;
        }
        if (((Object) customData) instanceof AccessorCustomDataTag acc) {
            return acc.dpturbo$getTag();
        }
        return customData.copyTag();
    }

    /**
     * Verifies that every entry in {@code stack}'s serialized {@link DataComponentPatch} is a
     * standard Vanilla {@code minecraft:*} component type. Stacks carrying modded custom components
     * (whose values could be mutated in place without triggering {@code ensureMapOwnership()}) fail
     * closed ({@code false}) so they skip caching and always encode freshly.
     * <p>
     * Invoked ONLY on cache miss (zero cost on the hot cache-hit path).
     */
    public static boolean hasOnlyVanillaPatchComponents(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch == null || patch.isEmpty()) {
            return true;
        }
        for (Map.Entry<DataComponentType<?>, Optional<?>> entry : patch.entrySet()) {
            DataComponentType<?> type = entry.getKey();
            if (type == null || !type.getClass().getName().startsWith("net.minecraft.")) {
                return false;
            }
            net.minecraft.resources.Identifier key = BuiltInRegistries.DATA_COMPONENT_TYPE.getKey(type);
            if (key == null || !"minecraft".equals(key.getNamespace())) {
                return false;
            }
        }
        return true;
    }

    /**
     * Explicitly invalidates any cached NBT encoding on {@code stack} and bumps its component map
     * version counter (guarding any direct {@code CustomData} or component mutations).
     */
    public static void invalidateItemStackCache(@Nullable ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return;
        }
        if (((Object) stack) instanceof EncodedItemStackCache cache) {
            cache.dpturbo$invalidateEncodedTag();
        }
        if (((Object) stack.getComponents()) instanceof VersionedComponentMap vcm) {
            vcm.dpturbo$bumpVersion();
        }
    }

    /**
     * Encodes a non-empty {@link ItemStack} using its intrinsic per-stack transient cache
     * ({@link EncodedItemStackCache} + {@link VersionedComponentMap}, zero external map, zero
     * strong {@code RegistryOps}/{@code HolderLookup.Provider} pinning).
     * <p>
     * Cache validation checks {@code (count, componentVersion, regEpoch)}; stacks carrying modded
     * non-{@code minecraft:*} components fail closed to fresh encode without caching. Returns a
     * fresh {@link CompoundTag#copy()} on every hit so callers can safely mutate or add
     * {@code "Slot"} tags without corrupting the cached entry. Never caches on
     * {@link ItemStack#EMPTY}.
     */
    @Nullable
    public static CompoundTag encodeItemStackCached(
            @Nullable ItemStack stack,
            @Nullable HolderLookup.Provider registries
    ) {
        if (stack == null || stack.isEmpty() || stack == ItemStack.EMPTY || registries == null) {
            return null;
        }
        EntityNbtFilterBridge.CachedRegistryOps cachedOps = EntityNbtFilterBridge.getOrCreateCachedOps(registries);
        RegistryOps<Tag> ops = cachedOps.ops();
        int regEpoch = cachedOps.epoch();
        int count = stack.getCount();
        EncodedItemStackCache cache = (((Object) stack) instanceof EncodedItemStackCache c
                && c.dpturbo$isComponentVersioned()) ? c : null;
        int compVer = 0;
        if (cache != null) {
            compVer = cache.dpturbo$getComponentVersion();
            CompoundTag cached = cache.dpturbo$getCachedEncodedTag(count, compVer, regEpoch);
            if (cached != null) {
                return cached.copy();
            }
        }
        boolean cacheable = cache != null && hasOnlyVanillaPatchComponents(stack);
        if (cache != null && !cacheable) {
            cache.dpturbo$invalidateEncodedTag();
        }
        DataResult<Tag> encoded = ItemStack.CODEC.encodeStart(ops, stack);
        Tag raw = encoded.result().orElse(null);
        if (!(raw instanceof CompoundTag encodedCmp)) {
            return null;
        }
        if (cacheable) {
            cache.dpturbo$setCachedEncodedTag(encodedCmp, count, compVer, regEpoch);
            return encodedCmp.copy();
        }
        return encodedCmp;
    }

    public static ItemStack getSelectedItem(Inventory inv) {
        //? if >=1.21.6 {
        return inv.getSelectedItem();
        //? } else {
        //return inv.getSelected();
        //? }
    }

    public static void writeSelectedItem(Inventory inv, Entity entity, CompoundTag out, String key) {
        ItemStack selected = getSelectedItem(inv);
        if (!selected.isEmpty()) {
            CompoundTag encoded = encodeItemStackCached(selected, entity.registryAccess());
            if (encoded != null) {
                out.put(key, encoded);
            }
            //? if <1.21.6 {
            //else {
            //    out.put(key, selected.save(entity.registryAccess()));
            //}
            //? }
        }
    }

    public static boolean isLockAbsent(LockCode lock) {
        //? if >=1.21.2 {
        return lock == LockCode.NO_LOCK;
        //? } else {
        //return lock == LockCode.NO_LOCK || lock.key().isEmpty();
        //? }
    }

    @Nullable
    public static CompoundTag encodeBlockEntityLock(LockCode lock, @Nullable HolderLookup.Provider registries) {
        //? if >=1.21.2 {
        if (registries != null) {
            DataResult<Tag> encoded = LockCode.CODEC.encodeStart(
                    EntityNbtFilterBridge.getOrCreateRegistryOps(registries), lock);
            Tag raw = encoded.result().orElse(null);
            if (raw != null) {
                CompoundTag out = new CompoundTag();
                out.put(LockCode.TAG_LOCK, raw);
                return out;
            }
        }
        return null;
        //? } else {
        //CompoundTag out = new CompoundTag();
        //lock.addToTag(out);
        //return out;
        //? }
    }

    public static CompoundTag saveBlockEntityFullMetadataFallback(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries
    ) {
        //? if >=1.21.6 {
        TagValueOutput out = EntityNbtFilterBridge.createTagValueOutput(registries);
        be.saveWithFullMetadata(out);
        return out.buildResult();
        //? } else {
        //return be.saveWithFullMetadata(registries);
        //? }
    }

    public static void loadBlockEntityFullMetadataFallback(
            BlockEntity be,
            CompoundTag full,
            @Nullable HolderLookup.Provider registries
    ) {
        //? if >=1.21.6 {
        be.loadWithComponents(EntityNbtFilterBridge.createTagValueInput(registries, full));
        //? } else {
        //be.loadWithComponents(full, registries);
        //? }
    }

    @Nullable
    public static String getContainerLootTableId(RandomizableContainer rc) {
        var loot = rc.getLootTable();
        if (loot == null) {
            return null;
        }
        //? if >=1.21.11 {
        return loot.identifier().toString();
        //? } else {
        //return loot.location().toString();
        //? }
    }

    public static int writeMobDeathLootTable(AccessorMob acc, @Nullable String newId) {
        //? if >=1.21.2 {
        Optional<ResourceKey<LootTable>> cur = acc.dpturbo$getLootTable();
        if (cur == null) {
            cur = Optional.empty();
        }
        if (newId == null) {
            if (cur.isEmpty()) {
                return 0;
            }
            acc.dpturbo$setLootTable(Optional.empty());
            return 1;
        }
        if (newId.isEmpty()) {
            return -1;
        }
        net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(newId);
        if (id == null) {
            return -1;
        }
        ResourceKey<LootTable> target = ResourceKey.create(Registries.LOOT_TABLE, id);
        //? if >=1.21.11 {
        if (cur.isPresent() && cur.get().equals(target) && cur.get().identifier().toString().equals(newId)) {
        //? } else {
        //if (cur.isPresent() && cur.get().equals(target) && cur.get().location().toString().equals(newId)) {
        //? }
            return 0;
        }
        acc.dpturbo$setLootTable(Optional.of(target));
        return 1;
        //? } else {
        //ResourceKey<LootTable> cur = acc.dpturbo$getLootTable();
        //if (newId == null) {
        //    if (cur == null) {
        //        return 0;
        //    }
        //    acc.dpturbo$setLootTable(null);
        //    return 1;
        //}
        //if (newId.isEmpty()) {
        //    return -1;
        //}
        //net.minecraft.resources.Identifier id = net.minecraft.resources.Identifier.tryParse(newId);
        //if (id == null) {
        //    return -1;
        //}
        //ResourceKey<LootTable> target = ResourceKey.create(Registries.LOOT_TABLE, id);
        //if (target.equals(cur) && cur.location().toString().equals(newId)) {
        //    return 0;
        //}
        //acc.dpturbo$setLootTable(target);
        //return 1;
        //? }
    }

    public static int matchItemStackDirect(ItemStack stack, @Nullable Tag expectedTag) {
        if (expectedTag == null) {
            return -1;
        }
        if (stack == null || stack.isEmpty()) {
            return 0;
        }
        if (expectedTag.getClass() != CompoundTag.class) {
            return 0;
        }
        CompoundTag expected = (CompoundTag) expectedTag;
        if (expected.isEmpty()) {
            return 1;
        }
        //? if >=1.21.5 {
        Set<String> keys = expected.keySet();
        //? } else {
        //Set<String> keys = expected.getAllKeys();
        //? }
        for (String k : keys) {
            Tag expVal = expected.get(k);
            if ("id".equals(k)) {
                if (!(expVal instanceof StringTag st)) {
                    return 0;
                }
                //? if >=1.21.5 {
                String expId = st.value();
                //? } else {
                //String expId = st.getAsString();
                //? }
                String actualId = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString();
                if (!actualId.equals(expId)) {
                    return 0;
                }
            } else if ("count".equals(k)) {
                if (expVal == null || expVal.getClass() != IntTag.class) {
                    return 0;
                }
                //? if >=1.21.5 {
                int expCount = ((IntTag) expVal).value();
                //? } else {
                //int expCount = ((IntTag) expVal).getAsInt();
                //? }
                if (expCount != stack.getCount()) {
                    return 0;
                }
            } else if ("components".equals(k)) {
                if (!(expVal instanceof CompoundTag expComps) || expComps.isEmpty()) {
                    return -1;
                }
                //? if >=1.21.5 {
                Set<String> compKeys = expComps.keySet();
                //? } else {
                //Set<String> compKeys = expComps.getAllKeys();
                //? }
                if (compKeys.size() != 1 || !compKeys.contains("minecraft:custom_data")) {
                    return -1;
                }
                Tag expCd = expComps.get("minecraft:custom_data");
                Optional<? extends CustomData> patchOpt = stack.getComponentsPatch().get(DataComponents.CUSTOM_DATA);
                if (patchOpt == null || patchOpt.isEmpty()) {
                    return 0;
                }
                CompoundTag actualCd = readCustomDataReadOnly(patchOpt.get());
                if (actualCd == null || !NbtUtils.compareNbt(expCd, actualCd, true)) {
                    return 0;
                }
            } else {
                return -1;
            }
        }
        return 1;
    }
}
