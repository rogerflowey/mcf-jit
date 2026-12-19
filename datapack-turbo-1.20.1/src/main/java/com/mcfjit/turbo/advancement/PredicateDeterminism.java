package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.mixin.AccessorCompositeLootItemCondition;
import com.mcfjit.turbo.mixin.AccessorConditionReference;
import com.mcfjit.turbo.mixin.AccessorContextAwarePredicate;
import com.mcfjit.turbo.mixin.AccessorIntRange;
import com.mcfjit.turbo.mixin.AccessorInvertedLootItemCondition;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.LootDataResolver;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.predicates.*;
import net.minecraft.world.level.storage.loot.providers.number.ConstantValue;
import net.minecraft.world.level.storage.loot.providers.number.NumberProvider;
import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Sound static determinism analyzer for Minecraft 1.20.1 {@link LootItemCondition} trees.
 * <p>
 * Any predicate containing randomness ({@code random_chance}, {@code uniform}, {@code binomial},
 * unknown/modded conditions, or cyclic references) is conservatively classified as
 * non-deterministic and NEVER memoized across listeners.
 */
public final class PredicateDeterminism {

    private static final Map<LootItemCondition, Boolean> COND_CACHE =
            Collections.synchronizedMap(new IdentityHashMap<>());
    private static final ConcurrentHashMap<ResourceLocation, Boolean> REF_CACHE =
            new ConcurrentHashMap<>();

    private PredicateDeterminism() {}

    public static void clearCaches() {
        COND_CACHE.clear();
        REF_CACHE.clear();
    }

    public static boolean isDeterministic(@Nullable ContextAwarePredicate predicate, @Nullable LootDataResolver resolver) {
        if (predicate == null) return true;
        LootItemCondition[] conds = ((AccessorContextAwarePredicate) (Object) predicate).dpturbo$getConditions();
        if (conds == null || conds.length == 0) return true;
        for (LootItemCondition c : conds) {
            if (!isConditionDeterministic(c, resolver, null)) {
                return false;
            }
        }
        return true;
    }

    public static boolean isReferenceDeterministic(ResourceLocation id, @Nullable LootDataResolver resolver) {
        Boolean cached = REF_CACHE.get(id);
        if (cached != null) return cached;
        if (resolver == null) return false;
        LootItemCondition cond = resolver.getElement(LootDataType.PREDICATE, id);
        if (cond == null) return false;
        Set<ResourceLocation> visiting = new HashSet<>(4);
        visiting.add(id);
        boolean det = isConditionDeterministic(cond, resolver, visiting);
        REF_CACHE.put(id, det);
        return det;
    }

    public static boolean isConditionDeterministic(
            @Nullable LootItemCondition cond,
            @Nullable LootDataResolver resolver,
            @Nullable Set<ResourceLocation> visiting
    ) {
        if (cond == null) return true;
        Boolean cached = COND_CACHE.get(cond);
        if (cached != null) return cached;

        boolean result = analyzeCondition(cond, resolver, visiting);
        if (visiting == null || visiting.isEmpty()) {
            COND_CACHE.put(cond, result);
        }
        return result;
    }

    private static boolean analyzeCondition(
            LootItemCondition cond,
            @Nullable LootDataResolver resolver,
            @Nullable Set<ResourceLocation> visiting
    ) {
        if (cond instanceof LootItemRandomChanceCondition
                || cond instanceof LootItemRandomChanceWithLootingCondition) {
            return false;
        }
        if (cond instanceof LootItemEntityPropertyCondition
                || cond instanceof LocationCheck
                || cond instanceof MatchTool
                || cond instanceof LootItemBlockStatePropertyCondition
                || cond instanceof WeatherCheck
                || cond instanceof DamageSourceCondition
                || cond instanceof LootItemKilledByPlayerCondition) {
            return true;
        }
        if (cond instanceof TimeCheck) {
            return true;
        }
        if (cond instanceof EntityHasScoreCondition) {
            return true;
        }
        if (cond instanceof InvertedLootItemCondition) {
            LootItemCondition inner = ((AccessorInvertedLootItemCondition) cond).dpturbo$getTerm();
            return isConditionDeterministic(inner, resolver, visiting);
        }
        if (cond instanceof CompositeLootItemCondition) {
            LootItemCondition[] terms = ((AccessorCompositeLootItemCondition) cond).dpturbo$getTerms();
            if (terms == null) return true;
            for (LootItemCondition t : terms) {
                if (!isConditionDeterministic(t, resolver, visiting)) return false;
            }
            return true;
        }
        if (cond instanceof ConditionReference) {
            if (resolver == null) return false;
            ResourceLocation refId = ((AccessorConditionReference) cond).dpturbo$getName();
            Boolean refCached = REF_CACHE.get(refId);
            if (refCached != null) return refCached;
            Set<ResourceLocation> v = (visiting != null) ? visiting : new HashSet<>(4);
            if (!v.add(refId)) return false; // cycle
            try {
                LootItemCondition target = resolver.getElement(LootDataType.PREDICATE, refId);
                if (target == null) return false;
                boolean ok = isConditionDeterministic(target, resolver, v);
                REF_CACHE.put(refId, ok);
                return ok;
            } finally {
                v.remove(refId);
            }
        }
        if (cond instanceof ValueCheckCondition) {
            return false; // conservative if NumberProvider may be uniform/binomial
        }
        return false;
    }

    public static boolean isIntRangeDeterministic(@Nullable IntRange range) {
        if (range == null) return true;
        AccessorIntRange acc = (AccessorIntRange) (Object) range;
        return isNumberProviderDeterministic(acc.dpturbo$getMin())
                && isNumberProviderDeterministic(acc.dpturbo$getMax());
    }

    private static boolean isNumberProviderDeterministic(@Nullable NumberProvider np) {
        return np == null || np instanceof ConstantValue || np instanceof ScoreboardValue;
    }
}
