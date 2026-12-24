package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.IdentityLookupCache;
import com.mcfjit.turbo.mixin.AccessorCompositeLootItemCondition;
import com.mcfjit.turbo.mixin.AccessorContextAwarePredicate;
import com.mcfjit.turbo.mixin.AccessorIntRange;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
//? if >=1.20.5 {
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
//? }
//? if >=1.20.5 && <1.21.2 {
//import net.minecraft.core.registries.Registries;
//? }
//? if >=1.20.5 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.enchantment.LevelBasedValue;
//? } else {
//import net.minecraft.world.level.storage.loot.LootDataResolver;
//import net.minecraft.world.level.storage.loot.LootDataType;
//? }
import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.DamageSourceCondition;
//? if >=1.20.5 {
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
//? }
import net.minecraft.world.level.storage.loot.predicates.EntityHasScoreCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemKilledByPlayerCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.world.level.storage.loot.predicates.TimeCheck;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.level.storage.loot.providers.number.ConstantValue;
//? if >=1.20.5 {
import net.minecraft.world.level.storage.loot.providers.number.EnchantmentLevelProvider;
//? }
import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
//? if >=1.20.5 {
import net.minecraft.world.level.storage.loot.providers.number.StorageValue;
//? }
import net.minecraft.world.level.storage.loot.providers.score.ContextScoreboardNameProvider;
import net.minecraft.world.level.storage.loot.providers.score.FixedScoreboardNameProvider;
import net.minecraft.world.level.storage.loot.providers.score.ScoreboardNameProvider;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Strictly conservative static determinism classifier, conjunct flattener, and canonical
 * cache-key builder for MC 1.21.x {@link LootItemCondition} trees (ADR-6).
 * <p>
 * Guarantees:
 * <ul>
 *     <li>Cyclic predicate references are classified as non-deterministic so Vanilla's exact
 *         cycle detection and warning logs are preserved.</li>
 *     <li>{@link StorageValue} keys canonicalize {@code NbtPath} by {@code path.asString()} rather
 *         than broken {@code NbtPath} reference equality.</li>
 *     <li>{@link ScoreboardValue#target()} and {@link EnchantmentLevelProvider#amount()} are
 *         statically validated against known pure Vanilla providers.</li>
 * </ul>
 */
public final class PredicateDeterminism {

    private static final int MAX_PROVIDER_DEPTH = 16;
    private static final Object NON_KEYABLE_SENTINEL = new Object();

    /**
     * Reload-scoped identity caches avoiding repeated AST walks and key allocations per tick.
     * Cleared automatically on server stop and naturally partitioned per {@link HolderGetter.Provider}
     * instance across datapack reloads and coexisting servers.
     */
    private static final IdentityLookupCache<ValueCheckCondition, Object> VALUE_CHECK_KEY_CACHE =
            new IdentityLookupCache<>(256, 4096);
    //? if >=1.20.5 {
    private static final IdentityLookupCache<HolderGetter.Provider, IdentityLookupCache<ResourceKey<LootItemCondition>, Boolean>> REF_DETERMINISM_BY_RESOLVER =
            new IdentityLookupCache<>(16, 64);
    //? } else {
    //private static final IdentityLookupCache<LootDataResolver, java.util.concurrent.ConcurrentHashMap<net.minecraft.resources.Identifier, Boolean>> REF_DETERMINISM_BY_RESOLVER =
    //        new IdentityLookupCache<>(16, 64);
    //? }

    private static volatile @Nullable Field capConditionsField;
    private static volatile @Nullable Field compositeTermsField;
    private static volatile @Nullable Field intRangeMinField;
    private static volatile @Nullable Field intRangeMaxField;

    private PredicateDeterminism() {
    }

    private static boolean isDeterministicScoreTarget(@Nullable ScoreboardNameProvider target) {
        return target instanceof ContextScoreboardNameProvider
                || target instanceof FixedScoreboardNameProvider;
    }

    @SuppressWarnings("unchecked")
    public static List<LootItemCondition> getConditions(ContextAwarePredicate predicate) {
        if ((Object) predicate instanceof AccessorContextAwarePredicate acc) {
            return acc.dpturbo$getConditions();
        }
        try {
            Field f = capConditionsField;
            if (f == null) {
                f = ContextAwarePredicate.class.getDeclaredField("conditions");
                f.setAccessible(true);
                capConditionsField = f;
            }
            return (List<LootItemCondition>) f.get(predicate);
        } catch (ReflectiveOperationException e) {
            return List.of();
        }
    }

    @SuppressWarnings("unchecked")
    public static List<LootItemCondition> getTerms(CompositeLootItemCondition condition) {
        if ((Object) condition instanceof AccessorCompositeLootItemCondition acc) {
            return acc.dpturbo$getTerms();
        }
        try {
            Field f = compositeTermsField;
            if (f == null) {
                f = CompositeLootItemCondition.class.getDeclaredField("terms");
                f.setAccessible(true);
                compositeTermsField = f;
            }
            return (List<LootItemCondition>) f.get(condition);
        } catch (ReflectiveOperationException e) {
            return List.of();
        }
    }

    @Nullable
    public static NumberProvider getRangeMin(IntRange range) {
        if ((Object) range instanceof AccessorIntRange acc) {
            return acc.dpturbo$getMin();
        }
        try {
            Field f = intRangeMinField;
            if (f == null) {
                f = IntRange.class.getDeclaredField("min");
                f.setAccessible(true);
                intRangeMinField = f;
            }
            return (NumberProvider) f.get(range);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    @Nullable
    public static NumberProvider getRangeMax(IntRange range) {
        if ((Object) range instanceof AccessorIntRange acc) {
            return acc.dpturbo$getMax();
        }
        try {
            Field f = intRangeMaxField;
            if (f == null) {
                f = IntRange.class.getDeclaredField("max");
                f.setAccessible(true);
                intRangeMaxField = f;
            }
            return (NumberProvider) f.get(range);
        } catch (ReflectiveOperationException e) {
            return null;
        }
    }

    /**
     * Flattens a {@link ContextAwarePredicate} (and any nested {@link AllOfCondition}) into
     * its top-level required conjuncts.
     */
    public static List<LootItemCondition> flattenConjuncts(@Nullable ContextAwarePredicate predicate) {
        if (predicate == null) {
            return List.of();
        }
        List<LootItemCondition> raw = getConditions(predicate);
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        List<LootItemCondition> out = new ArrayList<>(raw.size());
        for (LootItemCondition c : raw) {
            collectConjuncts(c, out);
        }
        return out;
    }

    private static void collectConjuncts(LootItemCondition condition, List<LootItemCondition> out) {
        if (condition instanceof AllOfCondition allOf) {
            List<LootItemCondition> terms = getTerms(allOf);
            if (terms != null) {
                for (LootItemCondition term : terms) {
                    collectConjuncts(term, out);
                }
            }
        } else if (condition != null) {
            out.add(condition);
        }
    }

    /**
     * Returns {@code true} iff {@code condition} is strictly proven deterministic (pure read-only,
     * never reads randomness) given an optional {@code resolver} for {@link ConditionReference}s.
     */
    //? if >=1.20.5 {
    public static boolean isDeterministic(
            @Nullable LootItemCondition condition,
            @Nullable HolderGetter.Provider resolver
    ) {
        return isDeterministic(condition, resolver, null);
    }

    private static boolean isDeterministic(
            @Nullable LootItemCondition condition,
            @Nullable HolderGetter.Provider resolver,
            @Nullable Set<ResourceKey<LootItemCondition>> visiting
    ) {
    //? } else {
    //public static boolean isDeterministic(
    //        @Nullable LootItemCondition condition,
    //        @Nullable LootDataResolver resolver
    //) {
    //    return isDeterministic(condition, resolver, null);
    //}
    //
    //private static boolean isDeterministic(
    //        @Nullable LootItemCondition condition,
    //        @Nullable LootDataResolver resolver,
    //        @Nullable Set<net.minecraft.resources.Identifier> visiting
    //) {
    //? }
        if (condition == null) return false;
        if (condition instanceof LootItemEntityPropertyCondition
                || condition instanceof LocationCheck
                || condition instanceof MatchTool
                || condition instanceof LootItemBlockStatePropertyCondition
                || condition instanceof WeatherCheck
                || condition instanceof DamageSourceCondition
                //? if >=1.20.5 {
                || condition instanceof LootItemKilledByPlayerCondition
                || condition instanceof EnchantmentActiveCheck) {
                //? } else {
                //|| condition instanceof LootItemKilledByPlayerCondition) {
                //? }
            return true;
        }
        if (condition instanceof TimeCheck tc) {
            return isDeterministicRange(tc.value());
        }
        if (condition instanceof EntityHasScoreCondition esc) {
            for (IntRange range : esc.scores().values()) {
                if (!isDeterministicRange(range)) {
                    return false;
                }
            }
            return true;
        }
        if (condition instanceof ValueCheckCondition vc) {
            return isDeterministicNumber(vc.provider()) && isDeterministicRange(vc.range());
        }
        if (condition instanceof InvertedLootItemCondition inv) {
            return isDeterministic(inv.term(), resolver, visiting);
        }
        if (condition instanceof AllOfCondition || condition instanceof AnyOfCondition) {
            List<LootItemCondition> terms = getTerms((CompositeLootItemCondition) condition);
            if (terms == null) return false;
            for (LootItemCondition term : terms) {
                if (!isDeterministic(term, resolver, visiting)) {
                    return false;
                }
            }
            return true;
        }
        if (condition instanceof ConditionReference ref) {
            if (resolver == null) {
                return false;
            }
            //? if >=1.20.5 {
            ResourceKey<LootItemCondition> key = ref.name();
            Set<ResourceKey<LootItemCondition>> seen = (visiting != null) ? visiting : new HashSet<>(4);
            //? } else {
            //net.minecraft.resources.Identifier key = ref.name();
            //Set<net.minecraft.resources.Identifier> seen = (visiting != null) ? visiting : new HashSet<>(4);
            //? }
            if (!seen.add(key)) {
                // Cyclic reference: classify as non-deterministic to preserve Vanilla cycle warnings!
                return false;
            }
            try {
                //? if >=1.21.2 {
                Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(key);
                if (resolved.isEmpty()) {
                    // Missing reference deterministically returns false (with warning) — don't suppress warning
                    return false;
                }
                return isDeterministic(resolved.get().value(), resolver, seen);
                //? } else if >=1.20.5 {
                //Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(Registries.PREDICATE, key);
                //if (resolved.isEmpty()) {
                //    return false;
                //}
                //return isDeterministic(resolved.get().value(), resolver, seen);
                //? } else {
                //LootItemCondition resolved = resolver.getElement(LootDataType.PREDICATE, key);
                //if (resolved == null) {
                //    return false;
                //}
                //return isDeterministic(resolved, resolver, seen);
                //? }
            } finally {
                seen.remove(key);
            }
        }
        // Conservative default for random_chance, bonus_level_table, explosion, or unknown modded conditions
        return false;
    }

    public static boolean isDeterministicRange(@Nullable IntRange range) {
        if (range == null) return false;
        NumberProvider min = getRangeMin(range);
        NumberProvider max = getRangeMax(range);
        return (min == null || isDeterministicNumber(min))
                && (max == null || isDeterministicNumber(max));
    }

    //? if >=1.21.11 {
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
        if (value instanceof LevelBasedValue.Exponent exp) {
            return isDeterministicLevelBasedValue(exp.base(), depth + 1)
                    && isDeterministicLevelBasedValue(exp.power(), depth + 1);
        }
        return false;
    }
    //? } else if >=1.20.5 {
    //private static boolean isDeterministicLevelBasedValue(@Nullable LevelBasedValue value, int depth) {
    //    if (value == null || depth > MAX_PROVIDER_DEPTH) return false;
    //    if (value instanceof LevelBasedValue.Constant
    //            || value instanceof LevelBasedValue.Linear
    //            || value instanceof LevelBasedValue.LevelsSquared) {
    //        return true;
    //    }
    //    if (value instanceof LevelBasedValue.Clamped clamped) {
    //        return isDeterministicLevelBasedValue(clamped.value(), depth + 1);
    //    }
    //    if (value instanceof LevelBasedValue.Lookup lookup) {
    //        return isDeterministicLevelBasedValue(lookup.fallback(), depth + 1);
    //    }
    //    if (value instanceof LevelBasedValue.Fraction frac) {
    //        return isDeterministicLevelBasedValue(frac.numerator(), depth + 1)
    //                && isDeterministicLevelBasedValue(frac.denominator(), depth + 1);
    //    }
    //    return false;
    //}
    //? }

    public static boolean isDeterministicNumber(@Nullable NumberProvider provider) {
        if (provider instanceof ConstantValue) {
            return true;
        }
        if (provider instanceof ScoreboardValue sv) {
            return isDeterministicScoreTarget(sv.target());
        }
        //? if >=1.20.5 {
        if (provider instanceof StorageValue sv) {
            return sv.storage() != null && sv.path() != null;
        }
        if (provider instanceof EnchantmentLevelProvider elp) {
            return isDeterministicLevelBasedValue(elp.amount(), 0);
        }
        //? }
        return false;
    }

    @Nullable
    private static Object canonicalizeNumber(@Nullable NumberProvider provider) {
        if (provider == null) return null;
        //? if >=1.20.5 {
        if (provider instanceof StorageValue sv) {
            return new CanonicalStorageKey(sv.storage(), sv.path().asString());
        }
        //? }
        return provider;
    }

    /**
     * Builds a canonical value-equality key for a deterministic {@link ValueCheckCondition}
     * (canonicalizing {@link StorageValue} by {@code (storage, path.asString())} and
     * {@link IntRange} by its {@code min}/{@code max} providers), or returns {@code null}
     * if the condition is not safely keyable.
     */
    @Nullable
    public static CanonicalValueCheckKey canonicalValueCheckKey(ValueCheckCondition vc) {
        if (!isDeterministicNumber(vc.provider()) || !isDeterministicRange(vc.range())) {
            return null;
        }
        Object val = canonicalizeNumber(vc.provider());
        if (val == null) return null;
        Object min = canonicalizeNumber(getRangeMin(vc.range()));
        Object max = canonicalizeNumber(getRangeMax(vc.range()));
        return new CanonicalValueCheckKey(val, min, max);
    }

    public static @Nullable CanonicalValueCheckKey cachedCanonicalValueCheckKey(@Nullable ValueCheckCondition vc) {
        if (vc == null) {
            return null;
        }
        Object cached = VALUE_CHECK_KEY_CACHE.get(vc);
        if (cached != null) {
            return cached == NON_KEYABLE_SENTINEL ? null : (CanonicalValueCheckKey) cached;
        }
        CanonicalValueCheckKey key = canonicalValueCheckKey(vc);
        VALUE_CHECK_KEY_CACHE.put(vc, key != null ? key : NON_KEYABLE_SENTINEL);
        return key;
    }

    //? if >=1.20.5 {
    /**
     * Reload-scoped cached determinism lookup for {@link ConditionReference}, partitioned by
     * {@link HolderGetter.Provider} identity so datapack reloads and coexisting servers never alias.
     */
    public static boolean cachedIsDeterministic(
            @Nullable ConditionReference ref,
            @Nullable HolderGetter.Provider resolver
    ) {
        if (ref == null || resolver == null) {
            return false;
        }
        IdentityLookupCache<ResourceKey<LootItemCondition>, Boolean> perResolver = resolverCache(resolver);
        ResourceKey<LootItemCondition> key = ref.name();
        Boolean cached = perResolver.get(key);
        if (cached != null) {
            return cached;
        }
        boolean det = isDeterministic(ref, resolver);
        perResolver.put(key, det);
        return det;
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
    //? } else {
    //public static boolean cachedIsDeterministic(
    //        @Nullable ConditionReference ref,
    //        @Nullable LootDataResolver resolver
    //) {
    //    if (ref == null || resolver == null) {
    //        return false;
    //    }
    //    java.util.concurrent.ConcurrentHashMap<net.minecraft.resources.Identifier, Boolean> perResolver = resolverCache(resolver);
    //    net.minecraft.resources.Identifier key = ref.name();
    //    Boolean cached = perResolver.get(key);
    //    if (cached != null) {
    //        return cached;
    //    }
    //    boolean det = isDeterministic(ref, resolver);
    //    if (perResolver.size() < 4096) {
    //        perResolver.put(key, det);
    //    }
    //    return det;
    //}
    //
    //private static java.util.concurrent.ConcurrentHashMap<net.minecraft.resources.Identifier, Boolean> resolverCache(
    //        LootDataResolver resolver
    //) {
    //    java.util.concurrent.ConcurrentHashMap<net.minecraft.resources.Identifier, Boolean> cache =
    //            REF_DETERMINISM_BY_RESOLVER.get(resolver);
    //    if (cache != null) {
    //        return cache;
    //    }
    //    synchronized (REF_DETERMINISM_BY_RESOLVER) {
    //        cache = REF_DETERMINISM_BY_RESOLVER.get(resolver);
    //        if (cache == null) {
    //            cache = new java.util.concurrent.ConcurrentHashMap<>(64);
    //            REF_DETERMINISM_BY_RESOLVER.put(resolver, cache);
    //        }
    //        return cache;
    //    }
    //}
    //? }

    /**
     * Clears all reload-scoped predicate determinism and canonical-key caches.
     */
    public static void clearCaches() {
        VALUE_CHECK_KEY_CACHE.clear();
        REF_DETERMINISM_BY_RESOLVER.clear();
    }

    public record CanonicalStorageKey(net.minecraft.resources.Identifier storage, String path) {
    }

    public record CanonicalValueCheckKey(
            Object provider,
            @Nullable Object min,
            @Nullable Object max
    ) {
    }
}
