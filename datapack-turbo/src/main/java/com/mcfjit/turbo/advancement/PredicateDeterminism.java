package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.mixin.AccessorCompositeLootItemCondition;
import com.mcfjit.turbo.mixin.AccessorContextAwarePredicate;
import com.mcfjit.turbo.mixin.AccessorIntRange;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
//? if <1.21.2 {
//import net.minecraft.core.registries.Registries;
//? }
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.DamageSourceCondition;
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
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
import net.minecraft.world.level.storage.loot.providers.number.EnchantmentLevelProvider;
import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
import net.minecraft.world.level.storage.loot.providers.number.StorageValue;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Strictly conservative static determinism classifier and conjunct flattener for MC 1.21.11
 * {@link LootItemCondition} trees.
 * <p>
 * Any condition that may consume {@code LootContext.getRandom()} (e.g. {@code random_chance},
 * {@code bonus_level_table}, {@code survives_explosion}, {@code uniform}, {@code binomial})
 * or any unknown/modded condition class is conservatively classified as non-deterministic.
 */
public final class PredicateDeterminism {

    private static volatile @Nullable Field capConditionsField;
    private static volatile @Nullable Field compositeTermsField;
    private static volatile @Nullable Field intRangeMinField;
    private static volatile @Nullable Field intRangeMaxField;

    private PredicateDeterminism() {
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
        if (condition == null) return false;
        if (condition instanceof LootItemEntityPropertyCondition
                || condition instanceof LocationCheck
                || condition instanceof MatchTool
                || condition instanceof LootItemBlockStatePropertyCondition
                || condition instanceof WeatherCheck
                || condition instanceof DamageSourceCondition
                || condition instanceof LootItemKilledByPlayerCondition
                || condition instanceof EnchantmentActiveCheck) {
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
            ResourceKey<LootItemCondition> key = ref.name();
            Set<ResourceKey<LootItemCondition>> seen = (visiting != null) ? visiting : new HashSet<>(4);
            if (!seen.add(key)) {
                // Cycle in references -> ConditionReference returns false deterministically on cycle
                return true;
            }
            try {
                //? if >=1.21.2 {
                Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(key);
                //? } else {
                //Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(Registries.PREDICATE, key);
                //? }
                if (resolved.isEmpty()) {
                    // Missing reference deterministically returns false (with warning) — don't suppress warning
                    return false;
                }
                return isDeterministic(resolved.get().value(), resolver, seen);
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

    public static boolean isDeterministicNumber(@Nullable NumberProvider provider) {
        return provider instanceof ConstantValue
                || provider instanceof ScoreboardValue
                || provider instanceof StorageValue
                || provider instanceof EnchantmentLevelProvider;
    }

    /**
     * Builds a canonical value-equality key for a deterministic {@link ValueCheckCondition}
     * (since MC's {@link IntRange} does not override {@code equals}/{@code hashCode}), or
     * returns {@code null} if the condition is not safely keyable.
     */
    @Nullable
    public static CanonicalValueCheckKey canonicalValueCheckKey(ValueCheckCondition vc) {
        if (!isDeterministicNumber(vc.provider()) || !isDeterministicRange(vc.range())) {
            return null;
        }
        NumberProvider min = getRangeMin(vc.range());
        NumberProvider max = getRangeMax(vc.range());
        // ConstantValue / ScoreboardValue / StorageValue / EnchantmentLevelProvider are Java records
        // with proper structural equals/hashCode!
        return new CanonicalValueCheckKey(vc.provider(), min, max);
    }

    public record CanonicalValueCheckKey(
            NumberProvider provider,
            @Nullable NumberProvider min,
            @Nullable NumberProvider max
    ) {
    }
}
