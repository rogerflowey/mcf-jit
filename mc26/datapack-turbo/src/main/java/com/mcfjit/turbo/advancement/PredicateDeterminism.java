package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.mixin.AccessorCompositeLootItemCondition;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.DamageSourceCondition;
import net.minecraft.world.level.storage.loot.predicates.EnchantmentActiveCheck;
import net.minecraft.world.level.storage.loot.predicates.EntityHasScoreCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemKilledByPlayerCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.world.level.storage.loot.predicates.TimeCheck;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import org.jetbrains.annotations.Nullable;
//? if >=26.3 {
import com.mcfjit.turbo.mixin.AccessorIntRangeLine;
import net.minecraft.core.HolderSet;
import net.minecraft.world.level.storage.loot.IntRangePredicate;
import net.minecraft.world.level.storage.loot.predicates.IntValueCheck;
import net.minecraft.world.level.storage.loot.predicates.MatchBlock;
import net.minecraft.world.level.storage.loot.providers.number.ints.ConstantValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.ContextIntProvider;
import net.minecraft.world.level.storage.loot.providers.number.ints.ScoreboardValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.StorageValue;
//? } else {
//import com.mcfjit.turbo.mixin.AccessorContextAwarePredicate;
//import com.mcfjit.turbo.mixin.AccessorIntRange;
//import net.minecraft.advancements.criterion.ContextAwarePredicate;
//import net.minecraft.world.level.storage.loot.IntRange;
//import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
//import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
//import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
//import net.minecraft.world.level.storage.loot.providers.number.ConstantValue;
//import net.minecraft.world.level.storage.loot.providers.number.EnchantmentLevelProvider;
//import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
//import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
//import net.minecraft.world.level.storage.loot.providers.number.StorageValue;
//? }

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Strictly conservative static determinism classifier and conjunct flattener for MC 26.x
 * {@link LootItemCondition} trees.
 */
public final class PredicateDeterminism {

    private static volatile @Nullable Field compositeTermsField;
    //? if >=26.3 {
    private static volatile @Nullable Field intRangeMinField;
    private static volatile @Nullable Field intRangeMaxField;
    //? } else {
    //private static volatile @Nullable Field capConditionsField;
    //private static volatile @Nullable Field intRangeMinField;
    //private static volatile @Nullable Field intRangeMaxField;
    //? }

    private PredicateDeterminism() {
    }

    //? if >=26.3 {
    @SuppressWarnings("unchecked")
    public static HolderSet<LootItemCondition> getTerms(CompositeLootItemCondition condition) {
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
            return (HolderSet<LootItemCondition>) f.get(condition);
        } catch (ReflectiveOperationException e) {
            return HolderSet.direct();
        }
    }

    @SuppressWarnings("unchecked")
    public static Optional<Holder<ContextIntProvider>> getLineMin(IntRangePredicate.Line line) {
        if ((Object) line instanceof AccessorIntRangeLine acc) {
            return acc.dpturbo$getMin();
        }
        try {
            Field f = intRangeMinField;
            if (f == null) {
                f = IntRangePredicate.Line.class.getDeclaredField("min");
                f.setAccessible(true);
                intRangeMinField = f;
            }
            return (Optional<Holder<ContextIntProvider>>) f.get(line);
        } catch (ReflectiveOperationException e) {
            return Optional.empty();
        }
    }

    @SuppressWarnings("unchecked")
    public static Optional<Holder<ContextIntProvider>> getLineMax(IntRangePredicate.Line line) {
        if ((Object) line instanceof AccessorIntRangeLine acc) {
            return acc.dpturbo$getMax();
        }
        try {
            Field f = intRangeMaxField;
            if (f == null) {
                f = IntRangePredicate.Line.class.getDeclaredField("max");
                f.setAccessible(true);
                intRangeMaxField = f;
            }
            return (Optional<Holder<ContextIntProvider>>) f.get(line);
        } catch (ReflectiveOperationException e) {
            return Optional.empty();
        }
    }

    /**
     * Flattens a {@link Holder}{@code <LootItemCondition>} (and any direct nested {@link AllOfCondition})
     * into its top-level required conjunct holders, preserving {@link Holder.Reference} identity for
     * shared named-predicate gate grouping.
     */
    public static List<Holder<LootItemCondition>> flattenConjunctHolders(@Nullable Holder<LootItemCondition> root) {
        if (root == null) return List.of();
        List<Holder<LootItemCondition>> out = new ArrayList<>(4);
        collectConjunctHolders(root, out);
        return out;
    }

    private static void collectConjunctHolders(Holder<LootItemCondition> holder, List<Holder<LootItemCondition>> out) {
        if (holder == null) return;
        // Preserve named Holder.Reference as a distinct gate conjunct without flattening through it
        if (holder instanceof Holder.Reference<LootItemCondition>) {
            out.add(holder);
            return;
        }
        if (!holder.isBound()) return;
        LootItemCondition cond = holder.value();
        if (cond instanceof AllOfCondition allOf) {
            HolderSet<LootItemCondition> terms = getTerms(allOf);
            if (terms != null && terms.isBound()) {
                for (Holder<LootItemCondition> term : terms) {
                    collectConjunctHolders(term, out);
                }
            }
        } else if (cond != null) {
            out.add(holder);
        }
    }

    public static List<LootItemCondition> flattenConjuncts(@Nullable Holder<LootItemCondition> root) {
        List<Holder<LootItemCondition>> holders = flattenConjunctHolders(root);
        if (holders.isEmpty()) return List.of();
        List<LootItemCondition> out = new ArrayList<>(holders.size());
        for (Holder<LootItemCondition> h : holders) {
            if (h.isBound()) {
                out.add(h.value());
            }
        }
        return out;
    }

    public static boolean isDeterministic(
            @Nullable Holder<LootItemCondition> holder,
            @Nullable HolderGetter.Provider resolver
    ) {
        return isDeterministicHolder(holder, resolver, null);
    }

    public static boolean isDeterministic(
            @Nullable LootItemCondition condition,
            @Nullable HolderGetter.Provider resolver
    ) {
        return isDeterministicCond(condition, resolver, null);
    }

    private static boolean isDeterministicHolder(
            @Nullable Holder<LootItemCondition> holder,
            @Nullable HolderGetter.Provider resolver,
            @Nullable Set<ResourceKey<LootItemCondition>> visiting
    ) {
        if (holder == null || !holder.isBound()) return false;
        if (holder instanceof Holder.Reference<LootItemCondition> ref) {
            ResourceKey<LootItemCondition> key = ref.key();
            Set<ResourceKey<LootItemCondition>> seen = (visiting != null) ? visiting : new HashSet<>(4);
            if (!seen.add(key)) {
                return true;
            }
            try {
                return isDeterministicCond(ref.value(), resolver, seen);
            } finally {
                seen.remove(key);
            }
        }
        return isDeterministicCond(holder.value(), resolver, visiting);
    }

    private static boolean isDeterministicCond(
            @Nullable LootItemCondition condition,
            @Nullable HolderGetter.Provider resolver,
            @Nullable Set<ResourceKey<LootItemCondition>> visiting
    ) {
        if (condition == null) return false;
        if (condition instanceof LootItemEntityPropertyCondition
                || condition instanceof LocationCheck
                || condition instanceof MatchTool
                || condition instanceof MatchBlock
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
            for (IntRangePredicate range : esc.scores().values()) {
                if (!isDeterministicRange(range)) {
                    return false;
                }
            }
            return true;
        }
        if (condition instanceof IntValueCheck vc) {
            return isDeterministicIntProvider(vc.value()) && isDeterministicRange(vc.range());
        }
        if (condition instanceof InvertedLootItemCondition inv) {
            return isDeterministicHolder(inv.term(), resolver, visiting);
        }
        if (condition instanceof AllOfCondition || condition instanceof AnyOfCondition) {
            HolderSet<LootItemCondition> terms = getTerms((CompositeLootItemCondition) condition);
            if (terms == null || !terms.isBound()) return false;
            for (Holder<LootItemCondition> term : terms) {
                if (!isDeterministicHolder(term, resolver, visiting)) {
                    return false;
                }
            }
            return true;
        }
        return false;
    }

    public static boolean isDeterministicRange(@Nullable IntRangePredicate range) {
        if (range == null) return false;
        if (range instanceof IntRangePredicate.Point pt) {
            return isDeterministicIntProvider(pt.value());
        }
        if (range instanceof IntRangePredicate.Line line) {
            Optional<Holder<ContextIntProvider>> min = getLineMin(line);
            Optional<Holder<ContextIntProvider>> max = getLineMax(line);
            return (min.isEmpty() || isDeterministicIntProvider(min.get()))
                    && (max.isEmpty() || isDeterministicIntProvider(max.get()));
        }
        return false;
    }

    public static boolean isDeterministicIntProvider(@Nullable Holder<ContextIntProvider> holder) {
        if (holder == null || !holder.isBound()) return false;
        ContextIntProvider p = holder.value();
        return p instanceof ConstantValue
                || p instanceof ScoreboardValue
                || p instanceof StorageValue;
    }

    @Nullable
    public static CanonicalValueCheckKey canonicalValueCheckKey(IntValueCheck vc) {
        if (!isDeterministicIntProvider(vc.value()) || !isDeterministicRange(vc.range())) {
            return null;
        }
        ContextIntProvider val = vc.value().value();
        IntRangePredicate r = vc.range();
        if (r instanceof IntRangePredicate.Point pt) {
            ContextIntProvider p = pt.value().value();
            return new CanonicalValueCheckKey(val, p, p);
        }
        if (r instanceof IntRangePredicate.Line line) {
            ContextIntProvider min = getLineMin(line).map(Holder::value).orElse(null);
            ContextIntProvider max = getLineMax(line).map(Holder::value).orElse(null);
            return new CanonicalValueCheckKey(val, min, max);
        }
        return null;
    }

    public record CanonicalValueCheckKey(
            ContextIntProvider provider,
            @Nullable ContextIntProvider min,
            @Nullable ContextIntProvider max
    ) {
    }
    //? } else {
    //@SuppressWarnings("unchecked")
    //public static List<LootItemCondition> getConditions(ContextAwarePredicate predicate) {
    //    if ((Object) predicate instanceof AccessorContextAwarePredicate acc) {
    //        return acc.dpturbo$getConditions();
    //    }
    //    try {
    //        Field f = capConditionsField;
    //        if (f == null) {
    //            f = ContextAwarePredicate.class.getDeclaredField("conditions");
    //            f.setAccessible(true);
    //            capConditionsField = f;
    //        }
    //        return (List<LootItemCondition>) f.get(predicate);
    //    } catch (ReflectiveOperationException e) {
    //        return List.of();
    //    }
    //}
    //
    //@SuppressWarnings("unchecked")
    //public static List<LootItemCondition> getTerms(CompositeLootItemCondition condition) {
    //    if ((Object) condition instanceof AccessorCompositeLootItemCondition acc) {
    //        return acc.dpturbo$getTerms();
    //    }
    //    try {
    //        Field f = compositeTermsField;
    //        if (f == null) {
    //            f = CompositeLootItemCondition.class.getDeclaredField("terms");
    //            f.setAccessible(true);
    //            compositeTermsField = f;
    //        }
    //        return (List<LootItemCondition>) f.get(condition);
    //    } catch (ReflectiveOperationException e) {
    //        return List.of();
    //    }
    //}
    //
    //@Nullable
    //public static NumberProvider getRangeMin(IntRange range) {
    //    if ((Object) range instanceof AccessorIntRange acc) {
    //        return acc.dpturbo$getMin();
    //    }
    //    try {
    //        Field f = intRangeMinField;
    //        if (f == null) {
    //            f = IntRange.class.getDeclaredField("min");
    //            f.setAccessible(true);
    //            intRangeMinField = f;
    //        }
    //        return (NumberProvider) f.get(range);
    //    } catch (ReflectiveOperationException e) {
    //        return null;
    //    }
    //}
    //
    //@Nullable
    //public static NumberProvider getRangeMax(IntRange range) {
    //    if ((Object) range instanceof AccessorIntRange acc) {
    //        return acc.dpturbo$getMax();
    //    }
    //    try {
    //        Field f = intRangeMaxField;
    //        if (f == null) {
    //            f = IntRange.class.getDeclaredField("max");
    //            f.setAccessible(true);
    //            intRangeMaxField = f;
    //        }
    //        return (NumberProvider) f.get(range);
    //    } catch (ReflectiveOperationException e) {
    //        return null;
    //    }
    //}
    //
    //public static List<LootItemCondition> flattenConjuncts(@Nullable ContextAwarePredicate predicate) {
    //    if (predicate == null) {
    //        return List.of();
    //    }
    //    List<LootItemCondition> raw = getConditions(predicate);
    //    if (raw == null || raw.isEmpty()) {
    //        return List.of();
    //    }
    //    List<LootItemCondition> out = new ArrayList<>(raw.size());
    //    for (LootItemCondition c : raw) {
    //        collectConjuncts(c, out);
    //    }
    //    return out;
    //}
    //
    //private static void collectConjuncts(LootItemCondition condition, List<LootItemCondition> out) {
    //    if (condition instanceof AllOfCondition allOf) {
    //        List<LootItemCondition> terms = getTerms(allOf);
    //        if (terms != null) {
    //            for (LootItemCondition term : terms) {
    //                collectConjuncts(term, out);
    //            }
    //        }
    //    } else if (condition != null) {
    //        out.add(condition);
    //    }
    //}
    //
    //public static boolean isDeterministic(
    //        @Nullable LootItemCondition condition,
    //        @Nullable HolderGetter.Provider resolver
    //) {
    //    return isDeterministic(condition, resolver, null);
    //}
    //
    //private static boolean isDeterministic(
    //        @Nullable LootItemCondition condition,
    //        @Nullable HolderGetter.Provider resolver,
    //        @Nullable Set<ResourceKey<LootItemCondition>> visiting
    //) {
    //    if (condition == null) return false;
    //    if (condition instanceof LootItemEntityPropertyCondition
    //            || condition instanceof LocationCheck
    //            || condition instanceof MatchTool
    //            || condition instanceof LootItemBlockStatePropertyCondition
    //            || condition instanceof WeatherCheck
    //            || condition instanceof DamageSourceCondition
    //            || condition instanceof LootItemKilledByPlayerCondition
    //            || condition instanceof EnchantmentActiveCheck) {
    //        return true;
    //    }
    //    if (condition instanceof TimeCheck tc) {
    //        return isDeterministicRange(tc.value());
    //    }
    //    if (condition instanceof EntityHasScoreCondition esc) {
    //        for (IntRange range : esc.scores().values()) {
    //            if (!isDeterministicRange(range)) {
    //                return false;
    //            }
    //        }
    //        return true;
    //    }
    //    if (condition instanceof ValueCheckCondition vc) {
    //        return isDeterministicNumber(vc.value()) && isDeterministicRange(vc.range());
    //    }
    //    if (condition instanceof InvertedLootItemCondition inv) {
    //        return isDeterministic(inv.term(), resolver, visiting);
    //    }
    //    if (condition instanceof AllOfCondition || condition instanceof AnyOfCondition) {
    //        List<LootItemCondition> terms = getTerms((CompositeLootItemCondition) condition);
    //        if (terms == null) return false;
    //        for (LootItemCondition term : terms) {
    //            if (!isDeterministic(term, resolver, visiting)) {
    //                return false;
    //            }
    //        }
    //        return true;
    //    }
    //    if (condition instanceof ConditionReference ref) {
    //        if (resolver == null) {
    //            return false;
    //        }
    //        ResourceKey<LootItemCondition> key = ref.name();
    //        Set<ResourceKey<LootItemCondition>> seen = (visiting != null) ? visiting : new HashSet<>(4);
    //        if (!seen.add(key)) {
    //            return true;
    //        }
    //        try {
    //            Optional<Holder.Reference<LootItemCondition>> resolved = resolver.get(key);
    //            if (resolved.isEmpty()) {
    //                return false;
    //            }
    //            return isDeterministic(resolved.get().value(), resolver, seen);
    //        } finally {
    //            seen.remove(key);
    //        }
    //    }
    //    return false;
    //}
    //
    //public static boolean isDeterministicRange(@Nullable IntRange range) {
    //    if (range == null) return false;
    //    NumberProvider min = getRangeMin(range);
    //    NumberProvider max = getRangeMax(range);
    //    return (min == null || isDeterministicNumber(min))
    //            && (max == null || isDeterministicNumber(max));
    //}
    //
    //public static boolean isDeterministicNumber(@Nullable NumberProvider provider) {
    //    return provider instanceof ConstantValue
    //            || provider instanceof ScoreboardValue
    //            || provider instanceof StorageValue
    //            || provider instanceof EnchantmentLevelProvider;
    //}
    //
    //@Nullable
    //public static CanonicalValueCheckKey canonicalValueCheckKey(ValueCheckCondition vc) {
    //    if (!isDeterministicNumber(vc.value()) || !isDeterministicRange(vc.range())) {
    //        return null;
    //    }
    //    NumberProvider min = getRangeMin(vc.range());
    //    NumberProvider max = getRangeMax(vc.range());
    //    return new CanonicalValueCheckKey(vc.value(), min, max);
    //}
    //
    //public record CanonicalValueCheckKey(
    //        NumberProvider provider,
    //        @Nullable NumberProvider min,
    //        @Nullable NumberProvider max
    //) {
    //}
    //? }
}
