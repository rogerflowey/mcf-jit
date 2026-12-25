package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.IdentityLookupCache;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import com.mcfjit.turbo.mixin.AccessorEnchantmentsPredicate;
import net.minecraft.advancements.criterion.BlockPredicate;
import net.minecraft.advancements.criterion.EnchantmentPredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.GameTypePredicate;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.advancements.criterion.LocationPredicate;
import net.minecraft.advancements.criterion.PlayerPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponents;
//? if <1.21.2 {
//import net.minecraft.core.registries.Registries;
//? }
//? if >=1.21.5 {
import net.minecraft.core.component.predicates.DataComponentPredicate;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.core.component.predicates.EnchantmentsPredicate;
import net.minecraft.core.component.predicates.TrimPredicate;
//? } else {
//import net.minecraft.advancements.criterion.ItemEnchantmentsPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicates;
//import net.minecraft.advancements.criterion.ItemTrimPredicate;
//? }
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.enchantment.ItemEnchantments;
import net.minecraft.world.item.enchantment.LevelBasedValue;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.providers.number.EnchantmentLevelProvider;
import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
import net.minecraft.world.level.storage.loot.providers.number.StorageValue;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.IntConsumer;

/**
 * MC &gt;=1.20.5 version adapter for advancement trigger indices, predicate constraint extraction,
 * determinism classification, and per-trigger evaluation caching.
 */
public final class TurboPredicateCompat {

    private static final int MAX_PROVIDER_DEPTH = 16;

    private static final IdentityLookupCache<HolderGetter.Provider, IdentityLookupCache<ResourceKey<LootItemCondition>, Boolean>> REF_DETERMINISM_BY_RESOLVER =
            new IdentityLookupCache<>(16, 64);

    private static volatile @Nullable Field enchantmentsListField;

    private TurboPredicateCompat() {}

    @Nullable
    public static HolderSet<Item> extractItemHolderSet(@Nullable ItemPredicate pred) {
        return (pred != null && pred.items().isPresent()) ? pred.items().get() : null;
    }

    @Nullable
    public static HolderSet<Block> extractBlockHolderSet(@Nullable BlockPredicate bp) {
        return (bp != null && bp.blocks().isPresent()) ? bp.blocks().get() : null;
    }

    @Nullable
    public static Object extractLocationBiomeConstraint(LocationPredicate lp) {
        return lp.biomes().orElse(null);
    }

    public static boolean hasLocationStructureConstraint(LocationPredicate lp) {
        return lp.structures().isPresent();
    }

    public static Optional<LocationPredicate> entityLocated(EntityPredicate ep) {
        return ep.location().located();
    }

    public static Optional<LocationPredicate> entitySteppingOn(EntityPredicate ep) {
        return ep.location().steppingOn();
    }

    @Nullable
    public static Object extractPlayerGameTypeConstraint(PlayerPredicate pp) {
        GameTypePredicate gt = pp.gameType();
        return gt.equals(GameTypePredicate.ANY) ? null : gt;
    }

    public static boolean matchesGameTypeConstraint(Object gameTypeConstraint, ServerPlayer player) {
        GameTypePredicate gtp = (GameTypePredicate) gameTypeConstraint;
        //? if >=1.21.5 {
        return gtp.matches(player.gameMode());
        //? } else {
        //return gtp.matches(player.gameMode.getGameModeForPlayer());
        //? }
    }

    public static Object conditionRefKey(ConditionReference ref) {
        return ref.name();
    }

    public static boolean isExtraDeterministicLeaf(LootItemCondition cond) {
        return cond instanceof EnchantmentActiveCheck;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    public static LootItemCondition resolveConditionRef(@Nullable Object resolverObj, Object refKey) {
        if (!(resolverObj instanceof HolderGetter.Provider resolver)
                || !(refKey instanceof ResourceKey<?> rawKey)) {
            return null;
        }
        ResourceKey<LootItemCondition> key = (ResourceKey<LootItemCondition>) rawKey;
        //? if >=1.21.2 {
        Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(key);
        //? } else {
        //Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(Registries.PREDICATE, key);
        //? }
        return resolved.map(Holder.Reference::value).orElse(null);
    }

    private static boolean isDeterministicLevelBasedValue(@Nullable LevelBasedValue value, int depth) {
        if (value == null || depth > MAX_PROVIDER_DEPTH) return false;
        if (value instanceof LevelBasedValue.Constant
                || value instanceof LevelBasedValue.Linear
                || value instanceof LevelBasedValue.LevelsSquared) {
            return true;
        }
        if (value instanceof LevelBasedValue.Clamped clamped) {
            return isDeterministicLevelBasedValue(clamped.value(), depth + 1);
        }
        if (value instanceof LevelBasedValue.Lookup lookup) {
            return isDeterministicLevelBasedValue(lookup.fallback(), depth + 1);
        }
        if (value instanceof LevelBasedValue.Fraction frac) {
            return isDeterministicLevelBasedValue(frac.numerator(), depth + 1)
                    && isDeterministicLevelBasedValue(frac.denominator(), depth + 1);
        }
        //? if >=1.21.11 {
        if (value instanceof LevelBasedValue.Exponent exp) {
            return isDeterministicLevelBasedValue(exp.base(), depth + 1)
                    && isDeterministicLevelBasedValue(exp.power(), depth + 1);
        }
        //? }
        return false;
    }

    public static boolean isExtraDeterministicNumber(NumberProvider provider) {
        if (provider instanceof StorageValue sv) {
            return sv.storage() != null && sv.path() != null;
        }
        if (provider instanceof EnchantmentLevelProvider elp) {
            return isDeterministicLevelBasedValue(elp.amount(), 0);
        }
        return false;
    }

    public static Object canonicalizeExtraNumber(NumberProvider provider) {
        if (provider instanceof StorageValue sv) {
            return new PredicateDeterminism.CanonicalStorageKey(sv.storage(), sv.path().asString());
        }
        return provider;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    public static Boolean getCachedRefDeterminism(Object resolverObj, Object refKey) {
        if (!(resolverObj instanceof HolderGetter.Provider resolver)
                || !(refKey instanceof ResourceKey<?> rawKey)) {
            return null;
        }
        IdentityLookupCache<ResourceKey<LootItemCondition>, Boolean> perResolver = resolverCache(resolver);
        return perResolver.get((ResourceKey<LootItemCondition>) rawKey);
    }

    @SuppressWarnings("unchecked")
    public static void putCachedRefDeterminism(Object resolverObj, Object refKey, boolean det) {
        if (!(resolverObj instanceof HolderGetter.Provider resolver)
                || !(refKey instanceof ResourceKey<?> rawKey)) {
            return;
        }
        resolverCache(resolver).put((ResourceKey<LootItemCondition>) rawKey, det);
    }

    public static void clearRefDeterminismCache() {
        REF_DETERMINISM_BY_RESOLVER.clear();
    }

    private static IdentityLookupCache<ResourceKey<LootItemCondition>, Boolean> resolverCache(
            HolderGetter.Provider resolver
    ) {
        IdentityLookupCache<ResourceKey<LootItemCondition>, Boolean> cache =
                REF_DETERMINISM_BY_RESOLVER.get(resolver);
        if (cache != null) {
            return cache;
        }
        synchronized (REF_DETERMINISM_BY_RESOLVER) {
            cache = REF_DETERMINISM_BY_RESOLVER.get(resolver);
            if (cache == null) {
                cache = new IdentityLookupCache<>(64, 4096);
                REF_DETERMINISM_BY_RESOLVER.put(resolver, cache);
            }
            return cache;
        }
    }

    public static boolean hasItemEnchantments(ItemStack stack) {
        return !stack.getOrDefault(DataComponents.ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
    }

    public static boolean hasStoredEnchantments(ItemStack stack) {
        return !stack.getOrDefault(DataComponents.STORED_ENCHANTMENTS, ItemEnchantments.EMPTY).isEmpty();
    }

    public static boolean hasArmorTrim(ItemStack stack) {
        return stack.get(DataComponents.TRIM) != null;
    }

    //? if >=1.21.5 {
    static boolean staticallyRequiresNonEmptyEnchantments(EnchantmentsPredicate pred) {
        List<EnchantmentPredicate> list = getEnchantmentPredicates(pred);
        if (list == null || list.isEmpty()) {
            return false;
        }
        for (int i = 0, n = list.size(); i < n; i++) {
            EnchantmentPredicate ep = list.get(i);
            if (ep.enchantments().isPresent()
                    && !PredicateConstraintExtractor.isHolderSetFullyBound(ep.enchantments().get())) {
                return false;
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    @Nullable
    private static List<EnchantmentPredicate> getEnchantmentPredicates(EnchantmentsPredicate pred) {
        if ((Object) pred instanceof AccessorEnchantmentsPredicate acc) {
            return acc.dpturbo$getEnchantments();
        }
        try {
            Field f = enchantmentsListField;
            if (f == null) {
                f = EnchantmentsPredicate.class.getDeclaredField("enchantments");
                f.setAccessible(true);
                enchantmentsListField = f;
            }
            return (List<EnchantmentPredicate>) f.get(pred);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }
    //? } else {
    //static boolean staticallyRequiresNonEmptyEnchantments(ItemEnchantmentsPredicate pred) {
    //    List<EnchantmentPredicate> list = getEnchantmentPredicates(pred);
    //    if (list == null || list.isEmpty()) {
    //        return false;
    //    }
    //    for (int i = 0, n = list.size(); i < n; i++) {
    //        EnchantmentPredicate ep = list.get(i);
    //        if (ep.enchantments().isPresent()
    //                && !PredicateConstraintExtractor.isHolderSetFullyBound(ep.enchantments().get())) {
    //            return false;
    //        }
    //    }
    //    return true;
    //}
    //
    //@SuppressWarnings("unchecked")
    //@Nullable
    //private static List<EnchantmentPredicate> getEnchantmentPredicates(ItemEnchantmentsPredicate pred) {
    //    if ((Object) pred instanceof AccessorEnchantmentsPredicate acc) {
    //        return acc.dpturbo$getEnchantments();
    //    }
    //    try {
    //        Field f = enchantmentsListField;
    //        if (f == null) {
    //            f = ItemEnchantmentsPredicate.class.getDeclaredField("enchantments");
    //            f.setAccessible(true);
    //            enchantmentsListField = f;
    //        }
    //        return (List<EnchantmentPredicate>) f.get(pred);
    //    } catch (ReflectiveOperationException e) {
    //        return null;
    //    }
    //}
    //? }

    public static InventoryChangeTriggerIndex.ComponentGate classifyComponentGate(ItemPredicate pred) {
        //? if >=1.21.5 {
        Map<DataComponentPredicate.Type<?>, DataComponentPredicate> partial = pred.components().partial();
        if (partial.isEmpty()) {
            return InventoryChangeTriggerIndex.ComponentGate.NONE;
        }
        DataComponentPredicate trimPred = partial.get(DataComponentPredicates.ARMOR_TRIM);
        if (trimPred instanceof TrimPredicate) {
            return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_TRIM;
        }
        DataComponentPredicate enchPred = partial.get(DataComponentPredicates.ENCHANTMENTS);
        if (enchPred instanceof EnchantmentsPredicate.Enchantments ep
                && staticallyRequiresNonEmptyEnchantments(ep)) {
            return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_ENCHANTMENTS;
        }
        DataComponentPredicate storedPred = partial.get(DataComponentPredicates.STORED_ENCHANTMENTS);
        if (storedPred instanceof EnchantmentsPredicate.StoredEnchantments sp
                && staticallyRequiresNonEmptyEnchantments(sp)) {
            return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_STORED_ENCHANTMENTS;
        }
        return InventoryChangeTriggerIndex.ComponentGate.NONE;
        //? } else {
        //Map<ItemSubPredicate.Type<?>, ItemSubPredicate> subPreds = pred.subPredicates();
        //if (subPreds.isEmpty()) {
        //    return InventoryChangeTriggerIndex.ComponentGate.NONE;
        //}
        //ItemSubPredicate trimPred = subPreds.get(ItemSubPredicates.ARMOR_TRIM);
        //if (trimPred instanceof ItemTrimPredicate) {
        //    return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_TRIM;
        //}
        //ItemSubPredicate enchPred = subPreds.get(ItemSubPredicates.ENCHANTMENTS);
        //if (enchPred instanceof ItemEnchantmentsPredicate.Enchantments ep
        //        && staticallyRequiresNonEmptyEnchantments(ep)) {
        //    return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_ENCHANTMENTS;
        //}
        //ItemSubPredicate storedPred = subPreds.get(ItemSubPredicates.STORED_ENCHANTMENTS);
        //if (storedPred instanceof ItemEnchantmentsPredicate.StoredEnchantments sp
        //        && staticallyRequiresNonEmptyEnchantments(sp)) {
        //    return InventoryChangeTriggerIndex.ComponentGate.REQUIRES_STORED_ENCHANTMENTS;
        //}
        //return InventoryChangeTriggerIndex.ComponentGate.NONE;
        //? }
    }

    public static Map<Object, Boolean> newRefResultsMap() {
        return new IdentityHashMap<>(8);
    }

    @SuppressWarnings("unchecked")
    public static StructureStart callStructureWithPieceAt(
            StructureManager structureManager,
            BlockPos pos,
            Object structureKey
    ) {
        return structureManager.getStructureWithPieceAt(pos, (HolderSet<Structure>) structureKey);
    }

    /** Zero-overhead biome bucket backed by {@link SharedHolderSetIndex} on MC &gt;=1.20.5. */
    public static final class BiomeIndex {
        private final SharedHolderSetIndex<Biome> byBiome = SharedHolderSetIndex.identityKeyed();

        public boolean isEmpty() {
            return byBiome.isEmpty();
        }

        public boolean hasPending() {
            return byBiome.hasPending();
        }

        public boolean isPending(int id) {
            return byBiome.isPending(id);
        }

        public boolean hasIndexedKeys() {
            return byBiome.hasIndexedKeys();
        }

        public void tryResolvePending(IntConsumer onFallback) {
            if (byBiome.hasPending()) {
                byBiome.tryResolvePending(onFallback);
            }
        }

        @SuppressWarnings("unchecked")
        public boolean add(int id, Object biomeConstraint) {
            HolderSet<Biome> biomes = (HolderSet<Biome>) biomeConstraint;
            var res = byBiome.add(id, McTriggerIndex.holderSetValues(biomes));
            return res != HolderSetBucket.AddResult.FALLBACK_WILDCARD;
        }

        public void remove(int id, @Nullable Object biomeConstraint) {
            byBiome.remove(id);
        }

        @Nullable
        public DenseIdList lookupBucket(Holder<Biome> currentBiome) {
            return currentBiome.isBound() ? byBiome.rawBucket(currentBiome.value()) : null;
        }

        public DenseIdList rawPending() {
            return byBiome.rawPending();
        }

        public void clear() {
            byBiome.clear();
        }
    }
}
