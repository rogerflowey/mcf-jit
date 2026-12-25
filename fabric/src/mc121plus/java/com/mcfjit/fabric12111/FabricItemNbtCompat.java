package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCustomData;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.CompactBoundedCache;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mcfjit.turbo.nbt.TurboItemNbtCompat;
import com.mojang.brigadier.StringReader;
import com.mojang.serialization.Codec;
import com.mojang.serialization.DataResult;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
//? }
import net.minecraft.world.Container;
import net.minecraft.world.RandomizableContainer;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=1.21.2 {
import net.minecraft.world.entity.EntitySpawnReason;
//? } else {
//import net.minecraft.world.entity.MobSpawnType;
//? }
//? if >=1.21.6 {
import net.minecraft.world.entity.EquipmentSlot;
//? }
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;

import java.util.*;
import java.util.function.Predicate;

/**
 * MC &gt;=1.20.5 version adapter for {@code :fabric} runtime ops ({@link NbtRuntimeOps},
 * {@link EntityRuntimeOps}, {@link BlockRuntimeOps}, {@link PredicateRuntimeBridge},
 * {@link ServerRuntimeCaches}): DataComponents NBT lenses, {@link CustomData}, {@link SlotRanges},
 * {@link FastItemMatcher}, {@link LinkedItemCheckSlot}, {@link ItemParser}, and named-predicate /
 * {@code Holder<MobEffect>} helpers. Zero virtual dispatch; all helpers are {@code static}.
 */
final class FabricItemNbtCompat {

    private FabricItemNbtCompat() {}

    record ResolvedComponentKey(DataComponentType<?> type, boolean removed, boolean valid) {
        static final ResolvedComponentKey INVALID = new ResolvedComponentKey(null, false, false);
    }

    /** Per-server caches specific to MC &gt;=1.20.5 item/slot/component fast paths. */
    static final class ItemNbtCaches {
        private record FastSlotRangeEntry(String key, @Nullable SlotRange val) {}
        private record FastItemPredEntry(String key, Predicate<ItemStack> val) {}

        private static final int FAST_ITEM_MASK = 63;
        private final FastSlotRangeEntry[] fastSlotRanges = new FastSlotRangeEntry[FAST_ITEM_MASK + 1];
        private final FastItemPredEntry[] fastItemPreds = new FastItemPredEntry[FAST_ITEM_MASK + 1];
        final CompactBoundedCache<String, ResolvedComponentKey> dataComponentKeys = new CompactBoundedCache<>(256);

        @Nullable
        SlotRange slotRangeCached(String spec) {
            int slot = spec.hashCode() & FAST_ITEM_MASK;
            FastSlotRangeEntry fast = fastSlotRanges[slot];
            if (fast != null && (fast.key == spec || fast.key.equals(spec))) {
                return fast.val;
            }
            SlotRange sr = SlotRanges.nameToIds(spec);
            fastSlotRanges[slot] = new FastSlotRangeEntry(spec, sr);
            return sr;
        }

        @Nullable
        Predicate<ItemStack> fastItemPredicateGet(
                String raw,
                CompactBoundedCache<String, Predicate<ItemStack>> itemPredicates
        ) {
            int slot = raw.hashCode() & FAST_ITEM_MASK;
            FastItemPredEntry fast = fastItemPreds[slot];
            if (fast != null && (fast.key == raw || fast.key.equals(raw))) {
                return fast.val;
            }
            Predicate<ItemStack> p = itemPredicates.get(raw);
            if (p != null) {
                fastItemPreds[slot] = new FastItemPredEntry(raw, p);
            }
            return p;
        }

        void fastItemPredicatePut(String raw, Predicate<ItemStack> pred) {
            int slot = raw.hashCode() & FAST_ITEM_MASK;
            fastItemPreds[slot] = new FastItemPredEntry(raw, pred);
        }

        void clearOnReload() {
            Arrays.fill(fastSlotRanges, null);
            Arrays.fill(fastItemPreds, null);
        }

        void clearAll() {
            clearOnReload();
            dataComponentKeys.clear();
        }
    }

    // =========================================================================
    // 1. BLOCK ENTITY SAVE / LOAD / COMPARE
    // =========================================================================

    static CompoundTag saveBlockEntityFullMetadata(ServerLevel level, BlockEntity be) {
        return be.saveWithFullMetadata(level.registryAccess());
    }

    static void loadBlockEntity(ServerLevel level, BlockEntity be, CompoundTag full) {
        //? if >=1.21.6 {
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), full);
        be.loadWithComponents(in);
        //? } else {
        //be.loadWithComponents(full, level.registryAccess());
        //? }
    }

    static boolean blockEntitiesMatch(ServerLevel level, BlockEntity sBe, BlockEntity dBe) {
        if (!Objects.equals(sBe.components(), dBe.components())) return false;
        CompoundTag sTag = sBe.saveCustomOnly(level.registryAccess());
        CompoundTag dTag = dBe.saveCustomOnly(level.registryAccess());
        return Objects.equals(sTag, dTag);
    }

    // =========================================================================
    // 2. DATA COMPONENT / CustomData / ItemStack NBT FAST PATHS
    // =========================================================================

    /**
     * Strictly read-only view of {@link CustomData}'s backing {@link CompoundTag} without paying a full
     * {@link CustomData#copyTag()} deep-copy. Callers MUST NEVER mutate the returned tag or expose any
     * mutable child without calling {@link Tag#copy()}.
     */
    static CompoundTag readCustomDataUnsafe(CustomData cd) {
        if (((Object) cd) instanceof AccessorCustomData acc) {
            return acc.mcfjit$getTag();
        }
        return cd.copyTag();
    }

    private static ResolvedComponentKey resolveComponentKey(ServerLevel level, String compKey) {
        if (compKey == null || compKey.isEmpty()) return ResolvedComponentKey.INVALID;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        ResolvedComponentKey cached = caches.itemNbtCaches.dataComponentKeys.get(compKey);
        if (cached != null) return cached;
        boolean removed = compKey.charAt(0) == '!';
        String idStr = removed ? compKey.substring(1) : compKey;
        ResolvedComponentKey resolved = ResolvedComponentKey.INVALID;
        if (idStr.indexOf(':') >= 0) {
            net.minecraft.resources.Identifier id = McIds.tryParse(idStr);
            if (id != null && idStr.equals(id.toString())) {
                DataComponentType<?> type = BuiltInRegistries.DATA_COMPONENT_TYPE.getOptional(id).orElse(null);
                if (type != null && !type.isTransient()) {
                    resolved = new ResolvedComponentKey(type, removed, true);
                }
            }
        }
        caches.itemNbtCaches.dataComponentKeys.put(compKey, resolved);
        return resolved;
    }

    @SuppressWarnings("unchecked")
    private static Tag encodeSingleDataComponent(
            ServerLevel level, Entity owner, DataComponentType<?> type, Object value
    ) {
        Codec<Object> codec = (Codec<Object>) type.codec();
        if (codec == null) return null;
        HolderLookup.Provider registries = level != null ? level.registryAccess()
                : (owner != null ? owner.registryAccess() : null);
        if (registries == null) return null;
        DataResult<Tag> res = codec.encodeStart(EntityNbtFilterBridge.getOrCreateRegistryOps(registries), value);
        return res.result().orElse(null);
    }

    private static ItemStack resolveEntityItemStackFast(Entity e, String topKey) {
        if ("SelectedItem".equals(topKey) && e instanceof Player p) {
            return p.getMainHandItem();
        }
        if ("Item".equals(topKey) && e instanceof ItemEntity ie) {
            return ie.getItem();
        }
        if ("item".equals(topKey) && e instanceof Display.ItemDisplay id) {
            SlotAccess sa = id.getSlot(0);
            return sa != null ? sa.get() : ItemStack.EMPTY;
        }
        return null;
    }

    static int tryFastItemStackComponentCount(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (stack == null || stack.isEmpty()) return 0;
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch == null || patch.isEmpty()) return 0;
        if (segs.size() < baseIdx + 2) return -1;
        if (!(segs.get(baseIdx + 1) instanceof CompiledPath.PathSegment.FieldKey compField)) return -1;
        String compKey = compField.key();
        if ("minecraft:custom_data".equals(compKey)) {
            Optional<? extends CustomData> patchOpt = patch.get(DataComponents.CUSTOM_DATA);
            CustomData cd = (patchOpt != null && patchOpt.isPresent()) ? patchOpt.get() : null;
            if (cd == null) return 0;
            if (segs.size() == baseIdx + 2) return 1;
            return NbtRuntimeOps.countComplexMatches(level, readCustomDataUnsafe(cd), segs, baseIdx + 2, macroArgs, paramNames);
        }
        if (compKey.indexOf(':') < 0) return -1;
        ResolvedComponentKey rk = resolveComponentKey(level, compKey);
        if (!rk.valid()) return 0;
        Optional<?> opt = patch.get(rk.type());
        if (opt == null) return 0;
        if (rk.removed()) {
            if (opt.isPresent()) return 0;
            if (segs.size() == baseIdx + 2) return 1;
            return NbtRuntimeOps.countComplexMatches(level, NbtRuntimeOps.EMPTY_COMPOUND, segs, baseIdx + 2, macroArgs, paramNames);
        }
        if (opt.isEmpty()) return 0;
        if (segs.size() == baseIdx + 2) {
            return 1;
        }
        Tag encoded = encodeSingleDataComponent(level, owner, rk.type(), opt.get());
        if (encoded == null) return -1;
        return NbtRuntimeOps.countComplexMatches(level, encoded, segs, baseIdx + 2, macroArgs, paramNames);
    }

    static Tag tryFastReadItemStackComponentTag(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx, boolean copyMutable, boolean uniqueOnly
    ) {
        if (stack == null || stack.isEmpty()) return NbtRuntimeOps.AMBIGUOUS_MATCH;
        DataComponentPatch patch = stack.getComponentsPatch();
        if (patch == null || patch.isEmpty()) return NbtRuntimeOps.AMBIGUOUS_MATCH;
        if (segs.size() < baseIdx + 2) return null;
        if (!(segs.get(baseIdx + 1) instanceof CompiledPath.PathSegment.FieldKey compField)) return null;
        String compKey = compField.key();
        Tag compTag;
        boolean freshOwned;
        if ("minecraft:custom_data".equals(compKey)) {
            Optional<? extends CustomData> patchOpt = patch.get(DataComponents.CUSTOM_DATA);
            CustomData cd = (patchOpt != null && patchOpt.isPresent()) ? patchOpt.get() : null;
            if (cd == null) return NbtRuntimeOps.AMBIGUOUS_MATCH;
            compTag = readCustomDataUnsafe(cd);
            freshOwned = false;
        } else {
            if (compKey.indexOf(':') < 0) return null;
            ResolvedComponentKey rk = resolveComponentKey(level, compKey);
            if (!rk.valid()) return NbtRuntimeOps.AMBIGUOUS_MATCH;
            Optional<?> opt = patch.get(rk.type());
            if (opt == null) return NbtRuntimeOps.AMBIGUOUS_MATCH;
            if (rk.removed()) {
                if (opt.isPresent()) return NbtRuntimeOps.AMBIGUOUS_MATCH;
                compTag = new CompoundTag();
                freshOwned = true;
            } else {
                if (opt.isEmpty()) return NbtRuntimeOps.AMBIGUOUS_MATCH;
                compTag = encodeSingleDataComponent(level, owner, rk.type(), opt.get());
                if (compTag == null) return null;
                freshOwned = true;
            }
        }
        if (segs.size() == baseIdx + 2) {
            return (!freshOwned && copyMutable && !NbtRuntimeOps.isImmutableTag(compTag)) ? compTag.copy() : compTag;
        }
        Tag found;
        if (!NbtRuntimeOps.hasMultiMatchSegmentFrom(segs, baseIdx + 2)) {
            found = NbtRuntimeOps.readDeterministicPathFrom(level, compTag, segs, baseIdx + 2, null, List.of());
        } else if (uniqueOnly) {
            Tag[] holder = new Tag[1];
            NbtRuntimeOps.collectUniqueComplexMatch(level, compTag, segs, baseIdx + 2, null, List.of(), holder);
            found = holder[0] == NbtRuntimeOps.AMBIGUOUS_MATCH ? null : holder[0];
        } else {
            return null;
        }
        if (found == null) return NbtRuntimeOps.AMBIGUOUS_MATCH;
        return (!freshOwned && copyMutable && !NbtRuntimeOps.isImmutableTag(found)) ? found.copy() : found;
    }

    @Nullable
    static Boolean tryFastEntityItemStackExists(ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs) {
        if (segs.size() < 2 || !(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return null;
        String top = k0.key();
        if ("item".equals(top) || "Item".equals(top) || "SelectedItem".equals(top)) {
            ItemStack stack = resolveEntityItemStackFast(e, top);
            if (stack != null) {
                if (stack.isEmpty()) return Boolean.FALSE;
                if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1) {
                    if ("id".equals(k1.key()) || "count".equals(k1.key())) {
                        return Boolean.TRUE;
                    }
                }
                if (segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
                    int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 1, null, List.of());
                    if (cnt >= 0) return cnt > 0;
                }
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(top) && e instanceof LivingEntity living
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) {
                return Boolean.FALSE;
            }
            ItemStack stack = living.getItemBySlot(slot);
            if (stack == null || stack.isEmpty()) return Boolean.FALSE;
            if (segs.size() == 2) return Boolean.TRUE;
            if (segs.size() == 3 && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2) {
                if ("id".equals(k2.key()) || "count".equals(k2.key())) {
                    return Boolean.TRUE;
                }
            }
            if (segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 2, null, List.of());
                if (cnt >= 0) return cnt > 0;
            }
        }
        //? }
        return null;
    }

    static int tryFastEntityItemStackCount(ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs) {
        if (segs.size() < 2 || !(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return -1;
        String top = k0.key();
        if ("item".equals(top) || "Item".equals(top) || "SelectedItem".equals(top)) {
            ItemStack stack = resolveEntityItemStackFast(e, top);
            if (stack != null && !stack.isEmpty()
                    && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
                int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 1, null, List.of());
                if (cnt >= 0) return cnt;
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(top) && e instanceof LivingEntity living
                && segs.size() >= 3
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) {
                return 0;
            }
            ItemStack stack = living.getItemBySlot(slot);
            if (stack == null || stack.isEmpty()) return 0;
            int cnt = tryFastItemStackComponentCount(level, e, stack, segs, 2, null, List.of());
            if (cnt >= 0) return cnt;
        }
        //? }
        return -1;
    }

    static boolean isDefinitivelyAbsentEntityComponentPath(ServerLevel level, Entity e, CompiledPath path) {
        if (path == null || path.isEmpty() || path.hasDynamicSegments()) return false;
        List<CompiledPath.PathSegment> segs = path.segments();
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return false;
        String top = k0.key();
        if ("item".equals(top) || "Item".equals(top) || "SelectedItem".equals(top)) {
            ItemStack stack = resolveEntityItemStackFast(e, top);
            if (stack == null) return false;
            if (stack.isEmpty()) return true;
            if (segs.size() >= 3 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
                return tryFastItemStackComponentCount(level, e, stack, segs, 1, null, List.of()) == 0;
            }
            return false;
        }
        //? if >=1.21.6 {
        if ("equipment".equals(top) && e instanceof LivingEntity living
                && segs.size() >= 4 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) return true;
            ItemStack stack = living.getItemBySlot(slot);
            if (stack == null || stack.isEmpty()) return true;
            return tryFastItemStackComponentCount(level, e, stack, segs, 2, null, List.of()) == 0;
        }
        //? }
        return false;
    }

    private static Tag readItemStackPathFast(
            ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx, boolean copyMutable
    ) {
        if (segs.size() == baseIdx + 1 && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1) {
            if ("id".equals(k1.key())) {
                return StringTag.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
            }
            if ("count".equals(k1.key())) {
                return IntTag.valueOf(stack.getCount());
            }
        }
        if (segs.size() >= baseIdx + 2
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
            Tag found = tryFastReadItemStackComponentTag(level, owner, stack, segs, baseIdx, copyMutable, false);
            return (found != null && found != NbtRuntimeOps.AMBIGUOUS_MATCH) ? found : null;
        }
        return null;
    }

    @Nullable
    static Tag tryFastReadEntityItemStackPath(
            ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs, boolean copyMutable
    ) {
        if (segs.isEmpty() || !(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return null;
        String k = k0.key();
        if ("item".equals(k) || "Item".equals(k) || "SelectedItem".equals(k)) {
            ItemStack stack = resolveEntityItemStackFast(e, k);
            if (stack != null && !stack.isEmpty()) {
                Tag res = readItemStackPathFast(level, e, stack, segs, 1, copyMutable);
                if (res != null) return res;
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(k) && e instanceof LivingEntity living
                && segs.size() >= 3 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) return null;
            ItemStack stack = living.getItemBySlot(slot);
            if (stack == null || stack.isEmpty()) return null;
            Tag res = readItemStackPathFast(level, e, stack, segs, 2, copyMutable);
            if (res != null) {
                NbtRuntimeOps.preserveEntityFastReadSideEffects(e);
                return res;
            }
        }
        //? }
        return null;
    }

    private static boolean finishDataGetFromItemStackPath(
            JitExecState state, ServerLevel level, Entity owner, ItemStack stack,
            List<CompiledPath.PathSegment> segs, int baseIdx,
            boolean hasScale, double scale
    ) {
        if (stack == null || stack.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        if (segs.size() == baseIdx + 1 && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1) {
            if ("count".equals(k1.key())) {
                return NbtRuntimeOps.finishDataGetNumeric(state, stack.getCount(), hasScale, scale);
            }
            if ("id".equals(k1.key())) {
                if (hasScale) { state.lastSuccess = false; state.lastResult = 0; return true; }
                state.lastSuccess = true;
                state.lastResult = BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().length();
                return true;
            }
        }
        if (segs.size() >= baseIdx + 2
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())) {
            Tag found = tryFastReadItemStackComponentTag(level, owner, stack, segs, baseIdx, false, true);
            if (found == NbtRuntimeOps.AMBIGUOUS_MATCH) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            if (found != null) {
                return NbtRuntimeOps.finishDataGetFromTag(state, found, hasScale, scale);
            }
        }
        return false;
    }

    static boolean tryFastReadEntityItemStackScalar(
            JitExecState state, ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs,
            boolean hasScale, double scale
    ) {
        if (segs.isEmpty() || !(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return false;
        String k = k0.key();
        if ("item".equals(k) || "Item".equals(k) || "SelectedItem".equals(k)) {
            ItemStack stack = resolveEntityItemStackFast(e, k);
            if (stack != null) {
                return finishDataGetFromItemStackPath(state, level, e, stack, segs, 1, hasScale, scale);
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(k) && e instanceof LivingEntity living
                && segs.size() >= 3 && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot == null || (e instanceof Player && slot == EquipmentSlot.MAINHAND)) {
                NbtRuntimeOps.preserveEntityFastReadSideEffects(e);
                state.lastSuccess = false; state.lastResult = 0; return true;
            }
            ItemStack stack = living.getItemBySlot(slot);
            NbtRuntimeOps.preserveEntityFastReadSideEffects(e);
            return finishDataGetFromItemStackPath(state, level, e, stack, segs, 2, hasScale, scale);
        }
        //? }
        return false;
    }

    @Nullable
    static Tag tryFastReadBlockEntityItemSlot(
            ServerLevel level, BlockEntity be, RandomizableContainer rc,
            List<CompiledPath.PathSegment> segs, boolean copyMutable
    ) {
        if (be instanceof RandomizableContainerBlockEntity && rc.getLootTable() == null
                && segs.size() >= 3
                && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
            int slot = sb.value() & 0xFF;
            if (slot < 0 || slot >= rc.getContainerSize()) return null;
            ItemStack stack = rc.getItem(slot);
            if (stack.isEmpty()) return null;
            if (segs.size() == 3 && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2) {
                if ("id".equals(k2.key())) {
                    return StringTag.valueOf(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
                }
                if ("count".equals(k2.key())) {
                    return IntTag.valueOf(stack.getCount());
                }
                if ("Slot".equals(k2.key())) {
                    return ByteTag.valueOf((byte) slot);
                }
            }
            if (segs.size() >= 4
                    && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "components".equals(k2.key())) {
                Tag res = tryFastReadItemStackComponentTag(level, null, stack, segs, 2, copyMutable, false);
                if (res != null && res != NbtRuntimeOps.AMBIGUOUS_MATCH) return res;
                return null;
            }
        }
        return null;
    }

    static boolean tryFastReadBlockEntityItemSlotScalar(
            JitExecState state, ServerLevel level, BlockEntity be, RandomizableContainer rc,
            List<CompiledPath.PathSegment> segs, boolean hasScale, double scale
    ) {
        if (be instanceof RandomizableContainerBlockEntity && rc.getLootTable() == null
                && segs.size() >= 3
                && segs.get(1) instanceof CompiledPath.PathSegment.FilteredList fl
                && fl.filter().size() == 1 && fl.filter().get("Slot") instanceof NbtValue.NbtByte sb) {
            int slot = sb.value() & 0xFF;
            if (slot < 0 || slot >= rc.getContainerSize()) {
                state.lastSuccess = false; state.lastResult = 0; return true;
            }
            ItemStack stack = rc.getItem(slot);
            if (stack.isEmpty()) {
                state.lastSuccess = false; state.lastResult = 0; return true;
            }
            if (segs.size() == 3 && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey k2 && "Slot".equals(k2.key())) {
                return NbtRuntimeOps.finishDataGetNumeric(state, (byte) slot, hasScale, scale);
            }
            return finishDataGetFromItemStackPath(state, level, null, stack, segs, 2, hasScale, scale);
        }
        return false;
    }

    static int tryFastWriteEntityItemStackPath(
            ServerLevel level, Entity e, List<CompiledPath.PathSegment> segs, StorageOpKind op,
            Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (segs.size() < 2 || !(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey k0)) return -1;
        String k = k0.key();
        if ("Item".equals(k) || "item".equals(k)) {
            ItemStack curStack = resolveEntityItemStackFast(e, k);
            if (curStack != null && !curStack.isEmpty()) {
                ItemStack updated = tryFastMutateItemStackPath(
                        level, curStack, segs, 1, op, singleLiteral, vals, insertIdx, ownedValue, macroArgs, paramNames);
                if (updated == ItemStack.EMPTY) return 0;
                if (updated != null) {
                    if ("Item".equals(k) && e instanceof ItemEntity ie) {
                        ie.setItem(updated);
                        return 1;
                    }
                    if ("item".equals(k) && e instanceof Display.ItemDisplay id) {
                        SlotAccess sa = id.getSlot(0);
                        if (sa != null && sa.set(updated)) return 1;
                    }
                }
            }
        }
        //? if >=1.21.6 {
        if ("equipment".equals(k) && e instanceof LivingEntity living && segs.size() >= 3
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey slotKey) {
            EquipmentSlot slot = EquipmentSlot.CODEC.byName(slotKey.key());
            if (slot != null) {
                ItemStack curStack = living.getItemBySlot(slot);
                if (curStack != null && !curStack.isEmpty()) {
                    ItemStack updated = tryFastMutateItemStackPath(
                            level, curStack, segs, 2, op, singleLiteral, vals, insertIdx, ownedValue, macroArgs, paramNames);
                    if (updated == ItemStack.EMPTY) return 0;
                    if (updated != null) {
                        living.setItemSlot(slot, updated);
                        return 1;
                    }
                }
            }
        }
        //? }
        return -1;
    }

    /**
     * Mutates a copy of {@code stack} for {@code .count} (1..99) or {@code .components."minecraft:custom_data"[.<subpath>]}.
     * Always invalidates/bumps the intrinsic {@link EntityNbtFilterBridge#invalidateItemStackCache(ItemStack)}
     * on the updated copy so no stale encoded NBT tag can ever be observed.
     */
    @Nullable
    static ItemStack tryFastMutateItemStackPath(
            ServerLevel level, ItemStack stack, List<CompiledPath.PathSegment> segs, int baseIdx,
            StorageOpKind op, Tag singleLiteral, List<Tag> vals, int insertIdx, boolean ownedValue,
            Object[] macroArgs, List<String> paramNames
    ) {
        if (segs.size() == baseIdx + 1 && op == StorageOpKind.SET
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "count".equals(k1.key())) {
            Tag val = singleLiteral != null ? singleLiteral : (vals != null && !vals.isEmpty() ? vals.get(vals.size() - 1) : null);
            if (!(val instanceof NumericTag nt)) return null;
            int nv = NbtRuntimeOps.tagInt(nt);
            if (nv < 1 || nv > 99) return null;
            if (stack.getCount() == nv) return ItemStack.EMPTY;
            ItemStack copy = stack.copy();
            copy.setCount(nv);
            EntityNbtFilterBridge.invalidateItemStackCache(copy);
            return copy;
        }
        if (segs.size() >= baseIdx + 2
                && segs.get(baseIdx) instanceof CompiledPath.PathSegment.FieldKey k1 && "components".equals(k1.key())
                && segs.get(baseIdx + 1) instanceof CompiledPath.PathSegment.FieldKey k2
                && "minecraft:custom_data".equals(k2.key())) {
            int subStart = baseIdx + 2;
            if (NbtRuntimeOps.hasComplexSegmentsFrom(segs, subStart)) return null;
            Optional<? extends CustomData> patchOpt = stack.getComponentsPatch().get(DataComponents.CUSTOM_DATA);
            CustomData curCd = (patchOpt != null && patchOpt.isPresent()) ? patchOpt.get() : null;
            CompoundTag curTag = curCd != null ? readCustomDataUnsafe(curCd) : null;

            CompiledPath subPath = subStart >= segs.size()
                    ? new CompiledPath(List.of(new CompiledPath.PathSegment.FieldKey("cd")), "cd")
                    : buildSubCompiledPath("cd", segs, subStart);

            if (op == StorageOpKind.REMOVE) {
                if (curTag == null) return ItemStack.EMPTY;
                if (subStart >= segs.size()) {
                    ItemStack copy = stack.copy();
                    copy.remove(DataComponents.CUSTOM_DATA);
                    EntityNbtFilterBridge.invalidateItemStackCache(copy);
                    return copy;
                }
                CompoundTag wrap = new CompoundTag();
                wrap.put("cd", curTag.copy());
                if (!NbtRuntimeOps.removeMcTagPath(level, wrap, subPath, macroArgs, paramNames)) {
                    return ItemStack.EMPTY;
                }
                Tag updated = wrap.get("cd");
                if (updated != null && !(updated instanceof CompoundTag)) return null;
                ItemStack copy = stack.copy();
                CompoundTag updatedCmp = (CompoundTag) updated;
                if (updatedCmp == null) {
                    copy.remove(DataComponents.CUSTOM_DATA);
                } else {
                    copy.set(DataComponents.CUSTOM_DATA, CustomData.of(updatedCmp));
                }
                EntityNbtFilterBridge.invalidateItemStackCache(copy);
                return copy;
            }
            CompoundTag wrap = new CompoundTag();
            if (curTag != null) wrap.put("cd", curTag.copy());
            boolean changed = singleLiteral != null
                    ? NbtRuntimeOps.modifyMcTagPath(level, wrap, subPath, op, singleLiteral, insertIdx, ownedValue, macroArgs, paramNames)
                    : NbtRuntimeOps.modifyMcTagPathAll(level, wrap, subPath, op, vals, insertIdx, ownedValue, macroArgs, paramNames);
            if (!changed) return ItemStack.EMPTY;
            Tag updated = wrap.get("cd");
            if (!(updated instanceof CompoundTag updatedCmp)) return null;
            ItemStack copy = stack.copy();
            copy.set(DataComponents.CUSTOM_DATA, CustomData.of(updatedCmp));
            EntityNbtFilterBridge.invalidateItemStackCache(copy);
            return copy;
        }
        return null;
    }

    private static CompiledPath buildSubCompiledPath(
            String rootKey, List<CompiledPath.PathSegment> segs, int startIdx
    ) {
        List<CompiledPath.PathSegment> sub = new ArrayList<>(segs.size() - startIdx + 1);
        sub.add(new CompiledPath.PathSegment.FieldKey(rootKey));
        for (int i = startIdx, n = segs.size(); i < n; i++) {
            sub.add(segs.get(i));
        }
        return new CompiledPath(sub, rootKey);
    }

    // =========================================================================
    // 3. ENTITY SUMMON, SLOT RANGES, ITEM PARSER & FastItemMatcher
    // =========================================================================

    @Nullable
    static Entity createAndFinalizeSummonedEntity(
            EntityType<?> type, ServerLevel level, double x, double y, double z
    ) {
        //? if >=1.21.5 {
        Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        if (entity == null) return null;
        entity.snapTo(x, y, z, entity.getYRot(), entity.getXRot());
        if (entity instanceof Mob mob) {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        }
        return entity;
        //? } else if >=1.21.2 {
        //Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        //if (entity == null) return null;
        //entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        //if (entity instanceof Mob mob) {
        //    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        //}
        //return entity;
        //? } else {
        //Entity entity = type.create(level);
        //if (entity == null) return null;
        //entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        //if (entity instanceof Mob mob) {
        //    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.COMMAND, null);
        //}
        //return entity;
        //? }
    }

    static final class FastItemMatcher implements Predicate<ItemStack> {
        private static final int CLAUSE_CD_PARTIAL = 0;
        private static final int CLAUSE_CD_EXACT = 1;
        private static final int CLAUSE_CD_EXISTS = 2;
        private static final int CLAUSE_COUNT_RANGE = 3;

        private record Clause(
                int kind,
                boolean negated,
                @Nullable CompoundTag expectedTag,
                @Nullable CustomData expectedCustomData,
                int minCount,
                int maxCount
        ) {}

        @Nullable private final Item exactItem;
        @Nullable private final TagKey<Item> itemTag;
        @Nullable private final Clause[] clauses;

        private FastItemMatcher(
                @Nullable Item exactItem,
                @Nullable TagKey<Item> itemTag,
                @Nullable Clause[] clauses
        ) {
            this.exactItem = exactItem;
            this.itemTag = itemTag;
            this.clauses = clauses;
        }

        @Override
        public boolean test(ItemStack stack) {
            if (stack == null) {
                return false;
            }
            if (this.exactItem != null && !stack.is(this.exactItem)) {
                return false;
            }
            if (this.itemTag != null && !stack.is(this.itemTag)) {
                return false;
            }
            Clause[] cs = this.clauses;
            if (cs != null) {
                for (int i = 0; i < cs.length; i++) {
                    Clause c = cs[i];
                    boolean matched;
                    switch (c.kind) {
                        case CLAUSE_CD_PARTIAL -> {
                            CompoundTag exp = c.expectedTag;
                            if (exp == null || exp.isEmpty()) {
                                matched = true;
                            } else {
                                CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
                                CompoundTag actual = TurboItemNbtCompat.readCustomDataReadOnly(cd);
                                matched = actual != null && NbtUtils.compareNbt(exp, actual, true);
                            }
                        }
                        case CLAUSE_CD_EXACT -> {
                            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
                            matched = c.expectedCustomData != null && c.expectedCustomData.equals(cd);
                        }
                        case CLAUSE_CD_EXISTS -> matched = stack.has(DataComponents.CUSTOM_DATA);
                        case CLAUSE_COUNT_RANGE -> {
                            int cnt = stack.getCount();
                            matched = cnt >= c.minCount && cnt <= c.maxCount;
                        }
                        default -> matched = false;
                    }
                    if (c.negated ? matched : !matched) {
                        return false;
                    }
                }
            }
            return true;
        }

        @Nullable
        static FastItemMatcher tryCompile(@Nullable String raw) {
            if (raw == null) return null;
            String s = raw.trim();
            if (s.isEmpty()) return null;

            int bracketIdx = s.indexOf('[');
            String targetStr;
            String bracketBody = null;
            if (bracketIdx >= 0) {
                if (!s.endsWith("]")) return null;
                targetStr = s.substring(0, bracketIdx).trim();
                bracketBody = s.substring(bracketIdx + 1, s.length() - 1).trim();
                if (bracketBody.isEmpty()) return null;
            } else {
                targetStr = s;
            }

            Item exactItem = null;
            TagKey<Item> itemTag = null;
            if ("*".equals(targetStr)) {
                // Match any non-empty item
            } else if (targetStr.startsWith("#")) {
                String tagIdStr = targetStr.substring(1);
                if (tagIdStr.isEmpty() || hasWhitespace(tagIdStr)) return null;
                var id = McIds.tryParse(tagIdStr);
                if (id == null) return null;
                itemTag = TagKey.create(Registries.ITEM, id);
            } else {
                if (targetStr.isEmpty() || hasWhitespace(targetStr)) return null;
                var id = McIds.tryParse(targetStr);
                if (id == null) return null;
                exactItem = BuiltInRegistries.ITEM.getOptional(id).orElse(null);
                if (exactItem == null) return null;
            }

            if (bracketBody == null) {
                return new FastItemMatcher(exactItem, itemTag, null);
            }

            List<String> parts = splitTopLevelClauses(bracketBody);
            if (parts == null || parts.isEmpty()) {
                return null;
            }
            Clause[] clauses = new Clause[parts.size()];
            for (int i = 0; i < parts.size(); i++) {
                Clause parsed = parseClause(parts.get(i));
                if (parsed == null) {
                    return null;
                }
                clauses[i] = parsed;
            }
            return new FastItemMatcher(exactItem, itemTag, clauses);
        }

        private static boolean hasWhitespace(String s) {
            for (int i = 0; i < s.length(); i++) {
                if (Character.isWhitespace(s.charAt(i))) return true;
            }
            return false;
        }

        @Nullable
        private static List<String> splitTopLevelClauses(String body) {
            List<String> out = new ArrayList<>(2);
            int braceDepth = 0;
            int bracketDepth = 0;
            char quote = 0;
            int start = 0;
            for (int i = 0; i < body.length(); i++) {
                char c = body.charAt(i);
                if (quote != 0) {
                    if (c == '\\') {
                        i++;
                    } else if (c == quote) {
                        quote = 0;
                    }
                    continue;
                }
                if (c == '"' || c == '\'') {
                    quote = c;
                } else if (c == '{') {
                    braceDepth++;
                } else if (c == '}') {
                    if (--braceDepth < 0) return null;
                } else if (c == '[') {
                    bracketDepth++;
                } else if (c == ']') {
                    if (--bracketDepth < 0) return null;
                } else if (braceDepth == 0 && bracketDepth == 0) {
                    if (c == '|') {
                        return null;
                    }
                    if (c == ',') {
                        String part = body.substring(start, i).trim();
                        if (part.isEmpty()) return null;
                        out.add(part);
                        start = i + 1;
                    }
                }
            }
            if (quote != 0 || braceDepth != 0 || bracketDepth != 0) {
                return null;
            }
            String last = body.substring(start).trim();
            if (last.isEmpty()) return null;
            out.add(last);
            return out;
        }

        @Nullable
        private static Clause parseClause(String rawClause) {
            String s = rawClause.trim();
            if (s.isEmpty()) return null;
            boolean negated = false;
            if (s.charAt(0) == '!') {
                negated = true;
                s = s.substring(1).trim();
                if (s.isEmpty()) return null;
            }
            int opIdx = -1;
            char op = 0;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c == '~' || c == '=') {
                    opIdx = i;
                    op = c;
                    break;
                }
            }
            if (opIdx < 0) {
                String key = stripMinecraftNamespace(s);
                if ("custom_data".equals(key)) {
                    return new Clause(CLAUSE_CD_EXISTS, negated, null, null, 0, 0);
                }
                return null;
            }
            String key = stripMinecraftNamespace(s.substring(0, opIdx).trim());
            String valStr = s.substring(opIdx + 1).trim();
            if (valStr.isEmpty()) return null;

            if ("custom_data".equals(key)) {
                CompoundTag parsed = parseStrictCompound(valStr);
                if (parsed == null) return null;
                if (op == '~') {
                    return new Clause(CLAUSE_CD_PARTIAL, negated, parsed, null, 0, 0);
                }
                return new Clause(CLAUSE_CD_EXACT, negated, null, CustomData.of(parsed), 0, 0);
            }
            if ("count".equals(key)) {
                if (op == '=') {
                    Integer exact = parseNonNegativeInt(valStr);
                    if (exact == null || exact <= 0) return null;
                    return new Clause(CLAUSE_COUNT_RANGE, negated, null, null, exact, exact);
                }
                if (op == '~') {
                    return parseCountRangeClause(valStr, negated);
                }
            }
            return null;
        }

        private static String stripMinecraftNamespace(String key) {
            return key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
        }

        @Nullable
        private static CompoundTag parseStrictCompound(String snbt) {
            if (snbt.isEmpty() || snbt.charAt(0) != '{') {
                return null;
            }
            try {
                //? if >=1.21.5 {
                return TagParser.parseCompoundFully(snbt);
                //? } else {
                //StringReader reader = new StringReader(snbt);
                //CompoundTag tag = new TagParser(reader).readStruct();
                //reader.skipWhitespace();
                //return reader.canRead() ? null : tag;
                //? }
            } catch (Exception ignored) {
                return null;
            }
        }

        @Nullable
        private static Integer parseNonNegativeInt(String s) {
            if (s.isEmpty()) return null;
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c < '0' || c > '9') return null;
            }
            try {
                return Integer.parseInt(s);
            } catch (NumberFormatException ignored) {
                return null;
            }
        }

        @Nullable
        private static Clause parseCountRangeClause(String s, boolean negated) {
            if (!s.isEmpty() && s.charAt(0) == '{') {
                CompoundTag tag = parseStrictCompound(s);
                if (tag == null) return null;
                //? if >=1.21.5 {
                Set<String> keys = tag.keySet();
                //? } else {
                //Set<String> keys = tag.getAllKeys();
                //? }
                int min = Integer.MIN_VALUE;
                int max = Integer.MAX_VALUE;
                for (String k : keys) {
                    Tag v = tag.get(k);
                    if (!(v instanceof IntTag || v instanceof ShortTag || v instanceof ByteTag)) {
                        return null;
                    }
                    int iv = NbtRuntimeOps.tagInt((NumericTag) v);
                    if ("min".equals(k)) {
                        min = iv;
                    } else if ("max".equals(k)) {
                        max = iv;
                    } else {
                        return null;
                    }
                }
                if (min > max) return null;
                return new Clause(CLAUSE_COUNT_RANGE, negated, null, null, min, max);
            }
            Integer exact = parseNonNegativeInt(s);
            if (exact == null) return null;
            return new Clause(CLAUSE_COUNT_RANGE, negated, null, null, exact, exact);
        }
    }

    static final class LinkedItemCheckSlot {
        @Nullable final EntityRef targetRef;
        final boolean isSelf;
        @Nullable final SelectorRuntimeOps.CompiledSelector compiledSelector;
        final int[] slotIds;
        final int singleSlotId;
        @Nullable final FastItemMatcher fastMatcher;
        final String itemPredRaw;
        volatile ServerRuntimeCaches cachedOwner;
        volatile long cachedEpoch;
        volatile Predicate<ItemStack> cachedFallbackPred;

        LinkedItemCheckSlot(
                @Nullable EntityRef targetRef,
                boolean isSelf,
                @Nullable SelectorRuntimeOps.CompiledSelector compiledSelector,
                @Nullable int[] slotIds,
                @Nullable FastItemMatcher fastMatcher,
                String itemPredRaw
        ) {
            this.targetRef = targetRef;
            this.isSelf = isSelf;
            this.compiledSelector = compiledSelector;
            this.slotIds = slotIds;
            this.singleSlotId = (slotIds != null && slotIds.length == 1) ? slotIds[0] : -1;
            this.fastMatcher = fastMatcher;
            this.itemPredRaw = itemPredRaw;
        }

        Predicate<ItemStack> resolvePredicate(ServerLevel level) {
            FastItemMatcher fm = this.fastMatcher;
            if (fm != null) {
                return fm;
            }
            ServerRuntimeCaches caches = ServerRuntimeCaches.forLevelOrNull(level);
            if (caches != null) {
                long epoch = caches.reloadEpoch.get();
                Predicate<ItemStack> cached = this.cachedFallbackPred;
                if (cached != null && this.cachedOwner == caches && this.cachedEpoch == epoch) {
                    return cached;
                }
                Predicate<ItemStack> resolved = EntityRuntimeOps.resolveItemPredicate(level, this.itemPredRaw);
                this.cachedOwner = caches;
                this.cachedEpoch = epoch;
                this.cachedFallbackPred = resolved;
                return resolved;
            }
            return EntityRuntimeOps.resolveItemPredicate(level, this.itemPredRaw);
        }
    }

    static Object linkItemCheckSpec(ServerRuntimeCaches caches, ItemCheckSpec spec) {
        EntityRef ref = spec.targetRef();
        boolean isSelf = (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal);
        SelectorRuntimeOps.CompiledSelector compiledSel = (ref instanceof EntityRef.SingleSelector ss)
                ? SelectorRuntimeOps.compileSelector(caches, ss.selector())
                : null;
        SlotRange sr = SlotRanges.nameToIds(spec.slotSpec());
        int[] slotIds = null;
        if (sr != null) {
            var ids = sr.slots();
            int len = ids.size();
            slotIds = new int[len];
            for (int i = 0; i < len; i++) {
                slotIds[i] = ids.getInt(i);
            }
        }
        FastItemMatcher fastMatcher = FastItemMatcher.tryCompile(spec.itemPred());
        return new LinkedItemCheckSlot(ref, isSelf, compiledSel, slotIds, fastMatcher, spec.itemPred());
    }

    private static int countEntitySlotsFast(Entity e, LinkedItemCheckSlot slot, Predicate<ItemStack> pred) {
        int single = slot.singleSlotId;
        if (single >= 0) {
            SlotAccess sa = e.getSlot(single);
            if (sa != null) {
                ItemStack stack = sa.get();
                if (!stack.isEmpty() && pred.test(stack)) {
                    return stack.getCount();
                }
            }
            return 0;
        }
        int total = 0;
        int[] ids = slot.slotIds;
        for (int i = 0; i < ids.length; i++) {
            SlotAccess sa = e.getSlot(ids[i]);
            if (sa != null) {
                ItemStack stack = sa.get();
                if (!stack.isEmpty() && pred.test(stack)) {
                    total += stack.getCount();
                }
            }
        }
        return total;
    }

    static int checkEntityItemsSlot(
            ServerLevel level, Entity exec, double x, double y, double z, Object slotObj
    ) {
        if (slotObj instanceof LinkedItemCheckSlot slot) {
            if (slot.slotIds == null) return -1;
            Predicate<ItemStack> pred = slot.resolvePredicate(level);
            if (pred == null) return -1;
            if (slot.isSelf) {
                return exec == null ? -1 : countEntitySlotsFast(exec, slot, pred);
            }
            List<Entity> targets;
            if (slot.compiledSelector != null) {
                targets = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, slot.compiledSelector, false);
            } else if (slot.targetRef != null) {
                Entity e = SelectorRuntimeOps.resolveEntityRef(slot.targetRef, level, exec, x, y, z, null, List.of());
                targets = e == null ? List.of() : List.of(e);
            } else {
                return -1;
            }
            if (targets.isEmpty()) return -1;
            int total = 0;
            for (int t = 0, n = targets.size(); t < n; t++) {
                total += countEntitySlotsFast(targets.get(t), slot, pred);
            }
            return total;
        }
        if (slotObj instanceof ItemCheckSpec spec) {
            return checkEntityItems(level, exec, x, y, z, spec.targetRef(), spec.slotSpec(), spec.itemPred());
        }
        return -1;
    }

    static int checkEntityItems(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object targetRefObj, String slotSpec, String itemPredRaw
    ) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        SlotRange slotRange = caches.itemNbtCaches.slotRangeCached(slotSpec);
        if (slotRange == null) return -1;
        Predicate<ItemStack> pred = caches.itemNbtCaches.fastItemPredicateGet(itemPredRaw, caches.itemPredicates);
        if (pred == null) {
            pred = EntityRuntimeOps.resolveItemPredicate(level, itemPredRaw);
            if (pred != null) {
                caches.itemNbtCaches.fastItemPredicatePut(itemPredRaw, pred);
            }
        }
        if (pred == null) return -1;

        List<Entity> targets;
        if (targetRefObj instanceof SelectorRuntimeOps.LinkedSingleSelectorRef linked) {
            targets = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
        } else if (targetRefObj instanceof EntityRef ref) {
            if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
                targets = exec == null ? List.of() : List.of(exec);
            } else if (ref instanceof EntityRef.SingleSelector ss) {
                targets = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, ss.selector(), false);
            } else {
                Entity e = SelectorRuntimeOps.resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
                targets = e == null ? List.of() : List.of(e);
            }
        } else {
            return -1;
        }
        if (targets.isEmpty()) return -1;

        int total = 0;
        var slotIds = slotRange.slots();
        for (int t = 0; t < targets.size(); t++) {
            Entity e = targets.get(t);
            for (int i = 0; i < slotIds.size(); i++) {
                SlotAccess sa = e.getSlot(slotIds.getInt(i));
                if (sa != null) {
                    ItemStack stack = sa.get();
                    if (!stack.isEmpty() && pred.test(stack)) {
                        total += stack.getCount();
                    }
                }
            }
        }
        return total;
    }

    static int checkBlockItemsSlot(
            ServerLevel level, double bx, double by, double bz, Object slotObj
    ) {
        if (slotObj instanceof LinkedItemCheckSlot slot) {
            int[] slotIds = slot.slotIds;
            if (slotIds == null) return -1;
            Predicate<ItemStack> pred = slot.resolvePredicate(level);
            if (pred == null) return -1;

            Container container = BlockRuntimeOps.getContainerAt(level, bx, by, bz);
            if (container == null) return -1;

            int containerSize = container.getContainerSize();
            int single = slot.singleSlotId;
            if (single >= 0) {
                if (single < containerSize) {
                    ItemStack stack = container.getItem(single);
                    if (!stack.isEmpty() && pred.test(stack)) {
                        return stack.getCount();
                    }
                }
                return 0;
            }
            int total = 0;
            for (int i = 0; i < slotIds.length; i++) {
                int idx = slotIds[i];
                if (idx >= 0 && idx < containerSize) {
                    ItemStack stack = container.getItem(idx);
                    if (!stack.isEmpty() && pred.test(stack)) {
                        total += stack.getCount();
                    }
                }
            }
            return total;
        }
        if (slotObj instanceof ItemCheckSpec spec) {
            return checkBlockItems(level, bx, by, bz, spec.slotSpec(), spec.itemPred());
        }
        return -1;
    }

    static int checkBlockItems(
            ServerLevel level, double bx, double by, double bz, String slotSpec, String itemPredRaw
    ) {
        SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
        if (slotRange == null) return -1;
        Predicate<ItemStack> pred = EntityRuntimeOps.resolveItemPredicate(level, itemPredRaw);
        if (pred == null) return -1;

        Container container = BlockRuntimeOps.getContainerAt(level, bx, by, bz);
        if (container == null) return -1;

        int total = 0;
        var slotIds = slotRange.slots();
        for (int i = 0; i < slotIds.size(); i++) {
            int idx = slotIds.getInt(i);
            if (idx >= 0 && idx < container.getContainerSize()) {
                ItemStack stack = container.getItem(idx);
                if (!stack.isEmpty() && pred.test(stack)) {
                    total += stack.getCount();
                }
            }
        }
        return total;
    }

    static int resolveSingleSlotId(String slotSpec) {
        SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
        return (slotRange != null && slotRange.size() == 1) ? slotRange.slots().getInt(0) : -1;
    }

    @Nullable
    static Predicate<ItemStack> tryCompileFastItemMatcher(@Nullable String raw) {
        return FastItemMatcher.tryCompile(raw);
    }

    static Optional<ItemInput> parseItemSpec(ServerLevel level, String spec) {
        try {
            ItemParser.ItemResult res = new ItemParser(level.registryAccess()).parse(new StringReader(spec));
            return Optional.of(new ItemInput(res.item(), res.components()));
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    // =========================================================================
    // 4. PREDICATE / NAMED PREDICATE / MOB EFFECT HELPERS
    // =========================================================================

    static Codec<LootItemCondition> conditionCodec() {
        return LootItemCondition.DIRECT_CODEC;
    }

    static Optional<LootItemCondition> lookupNamedPredicate(ServerLevel level, ResourceId id) {
        if (level == null || level.getServer() == null) return Optional.empty();
        var mcId = McIds.tryBuild(id.namespace(), id.path());
        if (mcId == null) return Optional.empty();
        ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
        return level.getServer().reloadableRegistries().lookup()
                .lookup(Registries.PREDICATE)
                .flatMap(reg -> reg.get(key))
                .map(Holder.Reference::value);
    }

    static Optional<List<Holder<MobEffect>>> buildResolvedEffectList(List<String> list) {
        List<Holder<MobEffect>> out = new ArrayList<>(list.size());
        for (String s : list) {
            var id = McIds.tryParse(s);
            //? if >=1.21.2 {
            Optional<Holder.Reference<MobEffect>> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.get(id);
            //? } else {
            //Optional<Holder.Reference<MobEffect>> opt = (id == null) ? Optional.empty() : BuiltInRegistries.MOB_EFFECT.getHolder(id);
            //? }
            if (opt.isEmpty()) return Optional.empty();
            out.add(opt.get());
        }
        return Optional.of(List.copyOf(out));
    }

    @SuppressWarnings("unchecked")
    static boolean hasAllResolvedEffects(LivingEntity le, Object effectIdsObj) {
        Optional<List<Holder<MobEffect>>> optHolders;
        if (effectIdsObj instanceof Optional<?> linked) {
            optHolders = (Optional<List<Holder<MobEffect>>>) linked;
        } else if (effectIdsObj instanceof PredicateSpecs.EffectListSpec spec) {
            optHolders = buildResolvedEffectList(spec.effectIds());
        } else {
            optHolders = buildResolvedEffectList((List<String>) effectIdsObj);
        }
        if (optHolders == null || optHolders.isEmpty()) return false;
        List<Holder<MobEffect>> holders = optHolders.get();
        for (int i = 0; i < holders.size(); i++) {
            if (!le.hasEffect(holders.get(i))) return false;
        }
        return true;
    }

    static boolean isExtraNonRecursiveLeaf(LootItemCondition cond) {
        return cond instanceof EnchantmentActiveCheck;
    }
}
