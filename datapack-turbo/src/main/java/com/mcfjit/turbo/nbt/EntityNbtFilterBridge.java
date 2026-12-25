package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
//? if >=1.21.6 {
import net.minecraft.core.NonNullList;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueInputContextHelper;
//? }
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.Container;
import net.minecraft.world.LockCode;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.LevelReader;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import org.jetbrains.annotations.Nullable;

import java.util.Set;
import java.util.function.Predicate;

/**
 * Public static façade for Entity and BlockEntity NBT filtering, direct Vanilla base-field
 * fast paths, selective read-modify-write patching, cached {@link RegistryOps}{@code <Tag>}
 * lookup, and {@link NbtPathArgument.NbtPath} root-key extraction (ADR-6).
 * <p>
 * Delegates to focused package-private collaborators ({@link RegistryOpsCache},
 * {@link EntityNbtDirectSerializer}, {@link BlockEntityNbtFilter}, {@link SelectiveNbtPatcher},
 * {@link NbtPathKeyExtractor}) while keeping a concise, backward-compatible public API shared
 * by both {@code datapack_turbo} and {@code mcf_jit}.
 */
public final class EntityNbtFilterBridge {

    private static final Object EMPTY_PREDICATE_KEYS = new Object();

    //? if >=1.21.6 {
    record CachedRegistryOps(
            HolderLookup.Provider provider,
            RegistryOps<Tag> ops,
            int epoch,
            ValueInputContextHelper inputContext
    ) {}
    //? } else {
    //record CachedRegistryOps(HolderLookup.Provider provider, RegistryOps<Tag> ops, int epoch) {}
    //? }

    private EntityNbtFilterBridge() {}

    // ---- Telemetry & Cache Lifecycle ----

    public static long getFilteredEntityNbtReads() {
        return TurboStats.nbtFilteredReads();
    }

    public static long getFilteredEntityNbtPredicates() {
        return TurboStats.nbtFilteredPredicates();
    }

    public static long getUnfilteredEntityNbtFallbacks() {
        return TurboStats.nbtUnfilteredFallbacks();
    }

    public static void resetStats() {
        TurboStats.resetNbt();
    }

    /** Clears cached {@link RegistryOps} strong/weak references and bumps the monotonic epoch on reload or server stop. */
    public static void clearCaches() {
        RegistryOpsCache.clearCaches();
    }

    // ---- Cached RegistryOps, ValueInput/Output & Vanilla Class Guards ----

    static CachedRegistryOps getOrCreateCachedOps(HolderLookup.Provider registries) {
        return RegistryOpsCache.getOrCreateCachedOps(registries);
    }

    public static RegistryOps<Tag> getOrCreateRegistryOps(HolderLookup.Provider registries) {
        return RegistryOpsCache.getOrCreateRegistryOps(registries);
    }

    public static int getOrCreateRegistryOpsEpoch(HolderLookup.Provider registries) {
        return RegistryOpsCache.getOrCreateRegistryOpsEpoch(registries);
    }

    //? if >=1.21.6 {
    public static ValueInputContextHelper getOrCreateValueInputContext(HolderLookup.Provider registries) {
        return RegistryOpsCache.getOrCreateValueInputContext(registries);
    }

    static ValueInput createTagValueInput(HolderLookup.Provider registries, CompoundTag tag) {
        return RegistryOpsCache.createTagValueInput(registries, tag);
    }

    static TagValueOutput createTagValueOutput(HolderLookup.Provider registries) {
        return RegistryOpsCache.createTagValueOutput(registries);
    }
    //? }

    static boolean isVanillaMinecraftClass(Class<?> type) {
        return RegistryOpsCache.isVanillaMinecraftClass(type);
    }

    static void registerTestTrustedVanillaClass(Class<?> type) {
        RegistryOpsCache.registerTestTrustedVanillaClass(type);
    }

    public static boolean usesVanillaSaveWithoutId(Entity entity) {
        return RegistryOpsCache.usesVanillaSaveWithoutId(entity);
    }

    public static boolean usesVanillaLoad(Entity entity) {
        return RegistryOpsCache.usesVanillaLoad(entity);
    }

    public static void preserveEmptyFilterSideEffects(Entity entity) {
        RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
    }

    // ---- Direct Entity Field Helpers & ItemStack Cache ----

    @Nullable
    public static Tag readDirectBaseKeyTag(Entity entity, String key) {
        return EntityNbtDirectSerializer.readDirectBaseKeyTag(entity, key);
    }

    @Nullable
    public static Boolean checkDirectBaseKeyExists(Entity entity, String key) {
        return EntityNbtDirectSerializer.checkDirectBaseKeyExists(entity, key);
    }

    @Nullable
    public static CompoundTag encodeItemStackCached(
            @Nullable ItemStack stack,
            @Nullable HolderLookup.Provider registries
    ) {
        return TurboItemNbtCompat.encodeItemStackCached(stack, registries);
    }

    public static void invalidateItemStackCache(@Nullable ItemStack stack) {
        TurboItemNbtCompat.invalidateItemStackCache(stack);
    }

    public static boolean hasOnlyVanillaPatchComponents(@Nullable ItemStack stack) {
        return TurboItemNbtCompat.hasOnlyVanillaPatchComponents(stack);
    }

    //? if >=1.21.6 {
    @Nullable
    static CompoundTag encodeEntityEquipmentCached(EntityEquipment eq, HolderLookup.Provider registries) {
        return EntityNbtDirectSerializer.encodeEntityEquipmentCached(eq, registries);
    }

    @Nullable
    static ListTag encodeNonNullListSlotsCached(NonNullList<ItemStack> items, HolderLookup.Provider registries) {
        return EntityNbtDirectSerializer.encodeNonNullListSlotsCached(items, registries);
    }

    @Nullable
    static ListTag encodeContainerSlotsCached(Container container, HolderLookup.Provider registries) {
        return EntityNbtDirectSerializer.encodeContainerSlotsCached(container, registries);
    }
    //? }

    @Nullable
    public static CompoundTag readEntityCustomDataReadOnly(Entity entity) {
        return EntityNbtDirectSerializer.readEntityCustomDataReadOnly(entity);
    }

    public static boolean hasDirectEntityDataKey(Entity entity) {
        return EntityNbtDirectSerializer.hasDirectEntityDataKey(entity);
    }

    public static boolean writeEntityCustomDataDirect(Entity entity, @Nullable CompoundTag newTag) {
        return EntityNbtDirectSerializer.writeEntityCustomDataDirect(entity, newTag);
    }

    // ---- BlockEntity Direct & Filtered Helpers ----

    @Nullable
    public static LockCode getContainerLockKey(@Nullable BaseContainerBlockEntity be) {
        return BlockEntityNbtFilter.getContainerLockKey(be);
    }

    public static boolean isLockAbsent(@Nullable LockCode lock) {
        return BlockEntityNbtFilter.isLockAbsent(lock);
    }

    public static boolean isContainerUnlocked(@Nullable BaseContainerBlockEntity be) {
        return BlockEntityNbtFilter.isContainerUnlocked(be);
    }

    public static boolean setContainerLockKey(BaseContainerBlockEntity be, LockCode lockKey) {
        return BlockEntityNbtFilter.setContainerLockKey(be, lockKey);
    }

    public static boolean setContainerCustomName(BaseContainerBlockEntity be, @Nullable Component name) {
        return BlockEntityNbtFilter.setContainerCustomName(be, name);
    }

    public static boolean containerSavesEmptyItems(BlockEntity be) {
        return BlockEntityNbtFilter.containerSavesEmptyItems(be);
    }

    public static CompoundTag saveBlockEntityFilteredSingle(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            @Nullable String wantedKey
    ) {
        return BlockEntityNbtFilter.saveBlockEntityFilteredSingle(be, registries, wantedKey);
    }

    public static CompoundTag saveBlockEntityFilteredKeys(
            BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            Set<String> wantedKeys
    ) {
        return BlockEntityNbtFilter.saveBlockEntityFilteredKeys(be, registries, wantedKeys);
    }

    @Nullable
    public static CompoundTag saveBlockEntityFilteredForNbtPredicate(
            @Nullable LevelReader level,
            @Nullable BlockEntity be,
            @Nullable HolderLookup.Provider registries,
            @Nullable NbtPredicate predicate
    ) {
        return BlockEntityNbtFilter.saveBlockEntityFilteredForNbtPredicate(level, be, registries, predicate);
    }

    // ---- Selective Entity & BlockEntity Patching ----

    public static CompoundTag saveEntityExcluding(Entity entity, int excludedMask) {
        return SelectiveNbtPatcher.saveEntityExcluding(entity, excludedMask);
    }

    public static void loadEntityExcluding(Entity entity, CompoundTag tag, int excludedMask) {
        SelectiveNbtPatcher.loadEntityExcluding(entity, tag, excludedMask);
    }

    public static boolean modifyEntitySelectiveSingle(
            Entity entity,
            @Nullable String modifiedTopKey,
            Predicate<CompoundTag> mutator
    ) {
        return SelectiveNbtPatcher.modifyEntitySelectiveSingle(entity, modifiedTopKey, false, mutator);
    }

    public static boolean modifyEntitySelectiveSingle(
            Entity entity,
            @Nullable String modifiedTopKey,
            boolean precheckNoOp,
            Predicate<CompoundTag> mutator
    ) {
        return SelectiveNbtPatcher.modifyEntitySelectiveSingle(entity, modifiedTopKey, precheckNoOp, mutator);
    }

    public static int writeEntityDeathLootTable(Entity entity, @Nullable String newId) {
        return SelectiveNbtPatcher.writeEntityDeathLootTable(entity, newId);
    }

    public static boolean modifyEntitySelective(
            Entity entity,
            @Nullable Set<String> modifiedTopKeys,
            Predicate<CompoundTag> mutator
    ) {
        return SelectiveNbtPatcher.modifyEntitySelective(entity, modifiedTopKeys, mutator);
    }

    public static boolean modifyBlockEntitySelectiveSingle(
            ServerLevel level,
            BlockPos pos,
            BlockEntity be,
            @Nullable String modifiedTopKey,
            Predicate<CompoundTag> mutator
    ) {
        return SelectiveNbtPatcher.modifyBlockEntitySelectiveSingle(level, pos, be, modifiedTopKey, false, mutator);
    }

    public static boolean modifyBlockEntitySelectiveSingle(
            ServerLevel level,
            BlockPos pos,
            BlockEntity be,
            @Nullable String modifiedTopKey,
            boolean precheckNoOp,
            Predicate<CompoundTag> mutator
    ) {
        return SelectiveNbtPatcher.modifyBlockEntitySelectiveSingle(level, pos, be, modifiedTopKey, precheckNoOp, mutator);
    }

    // ---- Filtered Entity NBT Extraction ----

    public static CompoundTag saveFilteredSingle(Entity entity, String wantedKey) {
        if (EntityNbtDirectSerializer.SELECTED_ITEM_KEY.equals(wantedKey)) {
            CompoundTag out = new CompoundTag();
            EntityNbtDirectSerializer.writeSelectedItem(entity, out);
            RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
            return out;
        }
        //? if >=1.21.6 {
        CompoundTag directContainer = EntityNbtDirectSerializer.trySaveDirectContainerKey(entity, wantedKey);
        if (directContainer != null) {
            return directContainer;
        }
        //? }
        CompoundTag direct = EntityNbtDirectSerializer.trySaveDirectSingle(entity, wantedKey);
        if (direct != null) {
            return direct;
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = RegistryOpsCache.createTagValueOutput(entity.registryAccess());
        FilteringValueOutput filtered = FilteringValueOutput.forSingleKey(delegate, wantedKey);
        entity.saveWithoutId(filtered);
        return delegate.buildResult();
        //? } else {
        //FilteringCompoundTag filtered = FilteringCompoundTag.forSingleKey(wantedKey);
        //entity.saveWithoutId(filtered);
        //return filtered.toPlainCompoundTag();
        //? }
    }

    public static CompoundTag saveFiltered(Entity entity, Set<String> wantedTopLevelKeys) {
        int size = wantedTopLevelKeys.size();
        if (size == 0) {
            RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
            return new CompoundTag();
        }
        if (size == 1) {
            return saveFilteredSingle(entity, wantedTopLevelKeys.iterator().next());
        }
        CompoundTag direct = EntityNbtDirectSerializer.trySaveDirectMulti(entity, wantedTopLevelKeys);
        if (direct != null) {
            return direct;
        }
        //? if >=1.21.6 {
        TagValueOutput delegate = RegistryOpsCache.createTagValueOutput(entity.registryAccess());
        FilteringValueOutput filtered = FilteringValueOutput.forKeys(delegate, wantedTopLevelKeys);
        entity.saveWithoutId(filtered);
        CompoundTag result = delegate.buildResult();
        if (wantedTopLevelKeys.contains(EntityNbtDirectSerializer.SELECTED_ITEM_KEY)) {
            EntityNbtDirectSerializer.writeSelectedItem(entity, result);
        }
        return result;
        //? } else {
        //FilteringCompoundTag filtered = FilteringCompoundTag.forKeys(wantedTopLevelKeys);
        //entity.saveWithoutId(filtered);
        //CompoundTag result = filtered.toPlainCompoundTag();
        //if (wantedTopLevelKeys.contains(EntityNbtDirectSerializer.SELECTED_ITEM_KEY)) {
        //    EntityNbtDirectSerializer.writeSelectedItem(entity, result);
        //}
        //return result;
        //? }
    }

    public static CompoundTag saveUnfiltered(Entity entity) {
        return saveUnfilteredWithServer(entity, TurboServerAccess.serverOf(entity));
    }

    private static CompoundTag saveUnfilteredWithServer(Entity entity, @Nullable MinecraftServer server) {
        TurboStats.recordNbtUnfilteredFallback(server);
        //? if >=1.21.6 {
        TagValueOutput out = RegistryOpsCache.createTagValueOutput(entity.registryAccess());
        entity.saveWithoutId(out);
        CompoundTag result = out.buildResult();
        EntityNbtDirectSerializer.writeSelectedItem(entity, result);
        return result;
        //? } else {
        //return NbtPredicate.getEntityTagToCompare(entity);
        //? }
    }

    public static CompoundTag saveForTopKey(Entity entity, @Nullable String topKey) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (topKey != null && TurboConfig.isNbtFilterEnabled(server)) {
            TurboStats.recordNbtFilteredRead(server);
            return saveFilteredSingle(entity, topKey);
        }
        return saveUnfilteredWithServer(entity, server);
    }

    public static CompoundTag saveForPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        return saveForTopKey(entity, extractTopLevelKey(path));
    }

    public static CompoundTag saveForMatchKeys(Entity entity, Set<String> keys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfilteredWithServer(entity, server);
        }
        return saveForMatchKeysChecked(entity, keys, server);
    }

    private static CompoundTag saveForMatchKeysChecked(
            Entity entity,
            Set<String> keys,
            @Nullable MinecraftServer server
    ) {
        TurboStats.recordNbtFilteredRead(server);
        if (keys.isEmpty()) {
            RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
            return new CompoundTag();
        }
        if (keys.size() == 1) {
            return saveFilteredSingle(entity, keys.iterator().next());
        }
        return saveFiltered(entity, keys);
    }

    public static CompoundTag saveForMatchPath(Entity entity, @Nullable NbtPathArgument.NbtPath path) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfilteredWithServer(entity, server);
        }
        Set<String> keys = extractTopLevelKeysForMatch(path);
        if (keys == null) {
            return saveUnfilteredWithServer(entity, server);
        }
        return saveForMatchKeysChecked(entity, keys, server);
    }

    public static CompoundTag saveFilteredForRead(Entity entity, Set<String> wantedKeys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return saveUnfilteredWithServer(entity, server);
        }
        TurboStats.recordNbtFilteredRead(server);
        return saveFiltered(entity, wantedKeys);
    }

    // ---- NBT Predicate Matching ----

    public static Object extractPredicateKeyCache(@Nullable CompoundTag expected) {
        if (expected == null || expected.isEmpty()) {
            return EMPTY_PREDICATE_KEYS;
        }
        int size = expected.size();
        if (size == 1) {
            //? if >=1.21.5 {
            return expected.keySet().iterator().next();
            //? } else {
            //return expected.getAllKeys().iterator().next();
            //? }
        }
        //? if >=1.21.5 {
        return Set.copyOf(expected.keySet());
        //? } else {
        //return Set.copyOf(expected.getAllKeys());
        //? }
    }

    @SuppressWarnings("unchecked")
    public static boolean matchesNbtPredicateCached(
            Entity entity,
            CompoundTag expected,
            Object cachedKeys,
            @Nullable MinecraftServer server
    ) {
        if (cachedKeys == EMPTY_PREDICATE_KEYS) {
            return matchesEmptyNbtPredicateChecked(entity, server);
        }
        if (cachedKeys instanceof String singleKey) {
            return matchesNbtPredicateSingleChecked(entity, expected, singleKey, server);
        }
        return matchesNbtPredicateMultiChecked(entity, expected, (Set<String>) cachedKeys, server);
    }

    public static boolean matchesEmptyNbtPredicate(Entity entity) {
        return matchesEmptyNbtPredicateChecked(entity, TurboServerAccess.serverOf(entity));
    }

    public static boolean matchesEmptyNbtPredicateChecked(Entity entity, @Nullable MinecraftServer server) {
        TurboStats.recordNbtFilteredPredicate(server);
        RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
        return true;
    }

    public static boolean matchesNbtPredicate(Entity entity, CompoundTag expected) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfilteredWithServer(entity, server), true);
        }
        int size = expected.size();
        if (size == 0) {
            return matchesEmptyNbtPredicateChecked(entity, server);
        }
        if (size == 1) {
            //? if >=1.21.5 {
            return matchesNbtPredicateSingleChecked(entity, expected, expected.keySet().iterator().next(), server);
            //? } else {
            //return matchesNbtPredicateSingleChecked(entity, expected, expected.getAllKeys().iterator().next(), server);
            //? }
        }
        //? if >=1.21.5 {
        return matchesNbtPredicateMultiChecked(entity, expected, expected.keySet(), server);
        //? } else {
        //return matchesNbtPredicateMultiChecked(entity, expected, expected.getAllKeys(), server);
        //? }
    }

    public static boolean matchesNbtPredicateSingle(Entity entity, CompoundTag expected, String singleKey) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfilteredWithServer(entity, server), true);
        }
        return matchesNbtPredicateSingleChecked(entity, expected, singleKey, server);
    }

    public static boolean matchesNbtPredicateSingleChecked(
            Entity entity,
            CompoundTag expected,
            String singleKey,
            @Nullable MinecraftServer server
    ) {
        TurboStats.recordNbtFilteredPredicate(server);
        if (expected.size() == 1 && RegistryOpsCache.usesVanillaSaveWithoutId(entity)) {
            int direct = EntityNbtDirectSerializer.tryMatchDirectKey(entity, singleKey, expected.get(singleKey));
            if (direct >= 0) {
                RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
                return direct == 1;
            }
        }
        CompoundTag partial = saveFilteredSingle(entity, singleKey);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    public static boolean matchesNbtPredicateMulti(Entity entity, CompoundTag expected, Set<String> wantedKeys) {
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return NbtUtils.compareNbt(expected, saveUnfilteredWithServer(entity, server), true);
        }
        return matchesNbtPredicateMultiChecked(entity, expected, wantedKeys, server);
    }

    public static boolean matchesNbtPredicateMultiChecked(
            Entity entity,
            CompoundTag expected,
            Set<String> wantedKeys,
            @Nullable MinecraftServer server
    ) {
        TurboStats.recordNbtFilteredPredicate(server);
        if (RegistryOpsCache.usesVanillaSaveWithoutId(entity)) {
            boolean allDirect = true;
            for (String key : wantedKeys) {
                int direct = EntityNbtDirectSerializer.tryMatchDirectKey(entity, key, expected.get(key));
                if (direct == 0) {
                    RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
                    return false;
                }
                if (direct < 0) {
                    allDirect = false;
                }
            }
            if (allDirect && wantedKeys.size() == expected.size()) {
                RegistryOpsCache.preserveEmptyFilterSideEffects(entity);
                return true;
            }
        }
        CompoundTag partial = saveFiltered(entity, wantedKeys);
        return NbtUtils.compareNbt(expected, partial, true);
    }

    // ---- NbtPath Root Key Extraction ----

    public static @Nullable String extractTopLevelKey(@Nullable NbtPathArgument.NbtPath path) {
        return NbtPathKeyExtractor.extractTopLevelKey(path);
    }

    public static @Nullable String extractTopLevelKey(@Nullable String rawPath) {
        return NbtPathKeyExtractor.extractTopLevelKey(rawPath);
    }

    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable NbtPathArgument.NbtPath path) {
        return NbtPathKeyExtractor.extractTopLevelKeysForMatch(path);
    }

    public static @Nullable Set<String> extractTopLevelKeysForMatch(@Nullable String rawPath) {
        return NbtPathKeyExtractor.extractTopLevelKeysForMatch(rawPath);
    }
}
