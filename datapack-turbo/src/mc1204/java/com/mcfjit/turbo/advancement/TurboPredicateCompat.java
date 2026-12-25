package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.IdentityLookupCache;
import net.minecraft.advancements.critereon.BlockPredicate;
import net.minecraft.advancements.critereon.EnchantmentPredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.ItemPredicate;
import net.minecraft.advancements.critereon.LocationPredicate;
import net.minecraft.advancements.critereon.PlayerPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.EnchantedBookItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.storage.loot.LootDataResolver;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;

/**
 * MC 1.20.4 (&lt;1.20.5) version adapter for advancement trigger indices, predicate constraint
 * extraction, determinism classification, and per-trigger evaluation caching. Pure 1.20.4 Java.
 */
public final class TurboPredicateCompat {

    private static final IdentityLookupCache<LootDataResolver, ConcurrentHashMap<ResourceLocation, Boolean>> REF_DETERMINISM_BY_RESOLVER =
            new IdentityLookupCache<>(16, 64);

    private TurboPredicateCompat() {}

    @Nullable
    public static HolderSet<Item> extractItemHolderSet(@Nullable ItemPredicate pred) {
        if (pred == null) return null;
        if (pred.items().isPresent()) {
            return pred.items().get();
        }
        if (pred.tag().isPresent()) {
            return BuiltInRegistries.ITEM.getOrCreateTag(pred.tag().get());
        }
        return null;
    }

    @Nullable
    public static HolderSet<Block> extractBlockHolderSet(@Nullable BlockPredicate bp) {
        if (bp == null) return null;
        if (bp.blocks().isPresent()) {
            return bp.blocks().get();
        }
        if (bp.tag().isPresent()) {
            return BuiltInRegistries.BLOCK.getOrCreateTag(bp.tag().get());
        }
        return null;
    }

    @Nullable
    public static Object extractLocationBiomeConstraint(LocationPredicate lp) {
        return lp.biome().orElse(null);
    }

    public static boolean hasLocationStructureConstraint(LocationPredicate lp) {
        return lp.structure().isPresent();
    }

    public static Optional<LocationPredicate> entityLocated(EntityPredicate ep) {
        return ep.location();
    }

    public static Optional<LocationPredicate> entitySteppingOn(EntityPredicate ep) {
        return ep.steppingOnLocation();
    }

    @Nullable
    public static Object extractPlayerGameTypeConstraint(PlayerPredicate pp) {
        return pp.gameType().orElse(null);
    }

    public static boolean matchesGameTypeConstraint(Object gameTypeConstraint, ServerPlayer player) {
        return player.gameMode.getGameModeForPlayer() == (GameType) gameTypeConstraint;
    }

    public static Object conditionRefKey(ConditionReference ref) {
        return ref.name();
    }

    public static boolean isExtraDeterministicLeaf(LootItemCondition cond) {
        return false;
    }

    @Nullable
    public static LootItemCondition resolveConditionRef(@Nullable Object resolverObj, Object refKey) {
        if (!(resolverObj instanceof LootDataResolver resolver)
                || !(refKey instanceof ResourceLocation key)) {
            return null;
        }
        return resolver.getElement(LootDataType.PREDICATE, key);
    }

    public static boolean isExtraDeterministicNumber(NumberProvider provider) {
        return false;
    }

    public static Object canonicalizeExtraNumber(NumberProvider provider) {
        return provider;
    }

    @Nullable
    public static Boolean getCachedRefDeterminism(Object resolverObj, Object refKey) {
        if (!(resolverObj instanceof LootDataResolver resolver)
                || !(refKey instanceof ResourceLocation key)) {
            return null;
        }
        return resolverCache(resolver).get(key);
    }

    public static void putCachedRefDeterminism(Object resolverObj, Object refKey, boolean det) {
        if (!(resolverObj instanceof LootDataResolver resolver)
                || !(refKey instanceof ResourceLocation key)) {
            return;
        }
        ConcurrentHashMap<ResourceLocation, Boolean> perResolver = resolverCache(resolver);
        if (perResolver.size() < 4096) {
            perResolver.put(key, det);
        }
    }

    public static void clearRefDeterminismCache() {
        REF_DETERMINISM_BY_RESOLVER.clear();
    }

    private static ConcurrentHashMap<ResourceLocation, Boolean> resolverCache(LootDataResolver resolver) {
        ConcurrentHashMap<ResourceLocation, Boolean> cache = REF_DETERMINISM_BY_RESOLVER.get(resolver);
        if (cache != null) {
            return cache;
        }
        synchronized (REF_DETERMINISM_BY_RESOLVER) {
            cache = REF_DETERMINISM_BY_RESOLVER.get(resolver);
            if (cache == null) {
                cache = new ConcurrentHashMap<>(64);
                REF_DETERMINISM_BY_RESOLVER.put(resolver, cache);
            }
            return cache;
        }
    }

    public static boolean hasItemEnchantments(ItemStack stack) {
        return !stack.getEnchantmentTags().isEmpty();
    }

    public static boolean hasStoredEnchantments(ItemStack stack) {
        return !EnchantedBookItem.getEnchantments(stack).isEmpty();
    }

    public static boolean hasArmorTrim(ItemStack stack) {
        return false;
    }

    public static InventoryChangeTriggerIndex.ComponentGate classifyComponentGate(ItemPredicate pred) {
        if (!pred.enchantments().isEmpty()) {
            boolean allBound = true;
            for (EnchantmentPredicate ep : pred.enchantments()) {
                if (ep.enchantment().isPresent() && !ep.enchantment().get().isBound()) {
                    allBound = false;
                    break;
                }
            }
            if (allBound) {
                return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_ENCHANTMENTS;
            }
        }
        if (!pred.storedEnchantments().isEmpty()) {
            boolean allBound = true;
            for (EnchantmentPredicate ep : pred.storedEnchantments()) {
                if (ep.enchantment().isPresent() && !ep.enchantment().get().isBound()) {
                    allBound = false;
                    break;
                }
            }
            if (allBound) {
                return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_STORED_ENCHANTMENTS;
            }
        }
        return InventoryChangeTriggerIndex.ComponentGate.NONE;
    }

    public static Map<Object, Boolean> newRefResultsMap() {
        return new HashMap<>(8);
    }

    @SuppressWarnings("unchecked")
    public static StructureStart callStructureWithPieceAt(
            StructureManager structureManager,
            BlockPos pos,
            Object structureKey
    ) {
        return structureManager.getStructureWithPieceAt(pos, (ResourceKey<Structure>) structureKey);
    }

    /** Zero-overhead biome bucket backed by {@code ResourceKey<Biome>} map on MC 1.20.4. */
    public static final class BiomeIndex {
        private static final DenseIdList EMPTY_PENDING = new DenseIdList();
        private final Map<ResourceKey<Biome>, DenseIdList> byBiomeKey = new ConcurrentHashMap<>();

        public boolean isEmpty() {
            return byBiomeKey.isEmpty();
        }

        public boolean hasPending() {
            return false;
        }

        public boolean isPending(int id) {
            return false;
        }

        public boolean hasIndexedKeys() {
            return !byBiomeKey.isEmpty();
        }

        public void tryResolvePending(IntConsumer onFallback) {
            // No pending HolderSets on MC 1.20.4
        }

        @SuppressWarnings("unchecked")
        public boolean add(int id, Object biomeConstraint) {
            ResourceKey<Biome> biome = (ResourceKey<Biome>) biomeConstraint;
            byBiomeKey.computeIfAbsent(biome, k -> new DenseIdList()).addUnchecked(id);
            return true;
        }

        @SuppressWarnings("unchecked")
        public void remove(int id, @Nullable Object biomeConstraint) {
            if (biomeConstraint != null) {
                ResourceKey<Biome> biome = (ResourceKey<Biome>) biomeConstraint;
                DenseIdList list = byBiomeKey.get(biome);
                if (list != null) {
                    list.remove(id);
                    if (list.isEmpty()) {
                        byBiomeKey.remove(biome);
                    }
                }
            }
        }

        @Nullable
        public DenseIdList lookupBucket(Holder<Biome> currentBiome) {
            Optional<ResourceKey<Biome>> opt = currentBiome.unwrapKey();
            return opt.isPresent() ? byBiomeKey.get(opt.get()) : null;
        }

        public DenseIdList rawPending() {
            return EMPTY_PENDING;
        }

        public void clear() {
            byBiomeKey.clear();
        }
    }
}
