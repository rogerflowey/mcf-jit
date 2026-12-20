package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import net.minecraft.advancements.predicates.LocationPredicate;
import net.minecraft.advancements.predicates.entity.EntityEquipmentPredicate;
import net.minecraft.advancements.predicates.entity.EntityFlagsPredicate;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.predicates.entity.EntitySubPredicate;
import net.minecraft.advancements.predicates.entity.EntityTypePredicate;
import net.minecraft.advancements.predicates.entity.PlayerPredicate;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;
//? if >=26.3 {
import com.mcfjit.turbo.mixin.AccessorEntityPredicate;
import com.mojang.serialization.Codec;
import net.minecraft.advancements.predicates.entity.EntityLocationPredicate;
import net.minecraft.advancements.predicates.entity.PassengerPredicate;
import net.minecraft.advancements.predicates.entity.SteppingOnPredicate;
import net.minecraft.advancements.predicates.entity.VehiclePredicate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.IntValueCheck;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import java.lang.reflect.Field;
import java.util.Map;
//? } else {
//import net.minecraft.advancements.criterion.ContextAwarePredicate;
//? }

import java.util.Optional;

/**
 * Version-bridge helpers isolating MC 26.1.x ({@code ContextAwarePredicate} + flat
 * {@code EntityPredicate}) from MC 26.3+ ({@code Holder<LootItemCondition>} + modular
 * {@code EntityPredicate.parts}).
 * <p>
 * Enforces strict evaluation ordering (ADR-6 &amp; ADR-8):
 * {@code TriggerIndex -> TriggerEvalCache -> PredicateFastPathSpi (fail-open) -> Vanilla}.
 */
public final class TriggerCompat {

    //? if >=26.3 {
    private static volatile @Nullable Field entityPredPartsField;
    //? }

    private TriggerCompat() {
    }

    public static boolean hasPlayerPredicate(SimpleCriterionTrigger.SimpleInstance inst) {
        return inst.player().isPresent();
    }

    public static boolean matchesPlayerPredicate(SimpleCriterionTrigger.SimpleInstance inst, LootContext ctx) {
        //? if >=26.3 {
        Optional<Holder<LootItemCondition>> opt = inst.player();
        if (opt.isEmpty()) return true;
        return testConditionHolder(opt.get(), ctx);
        //? } else {
        //Optional<ContextAwarePredicate> opt = inst.player();
        //return opt.isEmpty() || opt.get().matches(ctx);
        //? }
    }

    //? if >=26.3 {
    /**
     * Evaluates a {@link Holder}{@code <LootItemCondition>} following strict ADR-6/ADR-8 ordering:
     * {@code TriggerEvalCache -> PredicateFastPathSpi (fail-open) -> Vanilla}.
     * <p>
     * When {@link TriggerEvalCache} or {@link PredicateFastPathSpi} is active, recursively traverses
     * {@link AllOfCondition} (and {@link AnyOfCondition}/{@link InvertedLootItemCondition} when
     * caching or on SPI miss) so shared {@link Holder.Reference} gates and deterministic
     * {@link IntValueCheck}s hit {@link TriggerEvalCache} and individual terms hit
     * {@link PredicateFastPathSpi} instead of falling through to Vanilla's opaque
     * {@code composedPredicate}.
     */
    public static boolean testConditionHolder(Holder<LootItemCondition> holder, LootContext ctx) {
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean hasCache = cache != null && cache.matchesContext(ctx);
        boolean hasSpi = PredicateFastPathSpi.hasEvaluators();
        if (!hasCache && !hasSpi) {
            return holder.value().test(ctx);
        }
        MinecraftServer server = TurboServerAccess.serverOf(ctx);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return holder.value().test(ctx);
        }
        hasSpi = hasSpi && TurboConfig.isPredicateFastPathEnabled(server);
        if (!hasCache && !hasSpi) {
            return holder.value().test(ctx);
        }
        return testConditionHolderInternal(holder, ctx, cache, hasCache, hasSpi);
    }

    private static boolean testConditionHolderInternal(
            Holder<LootItemCondition> holder,
            LootContext ctx,
            @Nullable TriggerEvalCache cache,
            boolean hasCache,
            boolean hasSpi
    ) {
        // Layer 2: TriggerEvalCache FIRST (Holder.Reference)
        if (hasCache && holder instanceof Holder.Reference<LootItemCondition> ref
                && !cache.isEvaluatingRef(ref.key())) {
            Boolean cached = cache.tryEvalHolderReference(ref, ctx);
            if (cached != null) {
                return cached;
            }
        }

        LootItemCondition cond = holder.value();

        // Layer 2: TriggerEvalCache FIRST (deterministic IntValueCheck)
        if (hasCache && cond instanceof IntValueCheck vc) {
            PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.cachedCanonicalValueCheckKey(vc);
            if (key != null) {
                return cache.evalDeterministicGate(key, vc, ctx);
            }
        }

        // Recursively evaluate AllOfCondition terms so shared Holder.Reference gates and
        // deterministic IntValueChecks hit TriggerEvalCache FIRST (parity with MC 1.21/26.1
        // MixinContextAwarePredicate) and individual terms hit PredicateFastPathSpi.
        if (cond instanceof AllOfCondition allOf) {
            HolderSet<LootItemCondition> terms = PredicateDeterminism.getTerms(allOf);
            if (terms != null && terms.isBound()) {
                return evalAllOf(terms, ctx, cache, hasCache, hasSpi);
            }
        }

        // When TriggerEvalCache is active, traverse AnyOfCondition and InvertedLootItemCondition
        // so nested Holder.Reference / IntValueCheck terms also hit TriggerEvalCache.
        if (hasCache) {
            if (cond instanceof AnyOfCondition anyOf) {
                HolderSet<LootItemCondition> terms = PredicateDeterminism.getTerms(anyOf);
                if (terms != null && terms.isBound()) {
                    return evalAnyOf(terms, ctx, cache, true, hasSpi);
                }
            } else if (cond instanceof InvertedLootItemCondition inv) {
                Holder<LootItemCondition> term = inv.term();
                if (term != null && term.isBound()) {
                    return !testConditionHolderInternal(term, ctx, cache, true, hasSpi);
                }
            }
        }

        // Layer 3: PredicateFastPathSpi SECOND (fail-open via PredicateFastPathGate)
        if (hasSpi) {
            Boolean spi = PredicateFastPathSpi.tryEvaluate(cond, ctx);
            if (spi != null) {
                return spi;
            }
            if (!hasCache) {
                if (cond instanceof AnyOfCondition anyOf) {
                    HolderSet<LootItemCondition> terms = PredicateDeterminism.getTerms(anyOf);
                    if (terms != null && terms.isBound()) {
                        return evalAnyOf(terms, ctx, null, false, true);
                    }
                } else if (cond instanceof InvertedLootItemCondition inv) {
                    Holder<LootItemCondition> term = inv.term();
                    if (term != null && term.isBound()) {
                        return !testConditionHolderInternal(term, ctx, null, false, true);
                    }
                }
            }
        }

        // Layer 4: Vanilla fallback LAST
        return cond.test(ctx);
    }

    /**
     * Fallback called by {@link TriggerEvalCache#tryEvalHolderReference} after whole-condition SPI
     * misses, preserving nested {@link Holder.Reference} / {@link IntValueCheck} caching inside
     * composite/inverted referenced predicates without re-invoking SPI on {@code cond} itself.
     */
    static boolean testConditionAfterSpiMiss(LootItemCondition cond, LootContext ctx, TriggerEvalCache cache) {
        if (cond instanceof AllOfCondition allOf) {
            HolderSet<LootItemCondition> terms = PredicateDeterminism.getTerms(allOf);
            if (terms != null && terms.isBound()) {
                boolean hasSpi = PredicateFastPathSpi.hasEvaluators()
                        && TurboConfig.isPredicateFastPathEnabled(TurboServerAccess.serverOf(ctx));
                return evalAllOf(terms, ctx, cache, true, hasSpi);
            }
        } else if (cond instanceof AnyOfCondition anyOf) {
            HolderSet<LootItemCondition> terms = PredicateDeterminism.getTerms(anyOf);
            if (terms != null && terms.isBound()) {
                boolean hasSpi = PredicateFastPathSpi.hasEvaluators()
                        && TurboConfig.isPredicateFastPathEnabled(TurboServerAccess.serverOf(ctx));
                return evalAnyOf(terms, ctx, cache, true, hasSpi);
            }
        } else if (cond instanceof InvertedLootItemCondition inv) {
            Holder<LootItemCondition> term = inv.term();
            if (term != null && term.isBound()) {
                boolean hasSpi = PredicateFastPathSpi.hasEvaluators()
                        && TurboConfig.isPredicateFastPathEnabled(TurboServerAccess.serverOf(ctx));
                return !testConditionHolderInternal(term, ctx, cache, true, hasSpi);
            }
        }
        return cond.test(ctx);
    }

    private static boolean evalAllOf(
            HolderSet<LootItemCondition> terms,
            LootContext ctx,
            @Nullable TriggerEvalCache cache,
            boolean hasCache,
            boolean hasSpi
    ) {
        for (int i = 0, n = terms.size(); i < n; i++) {
            if (!testConditionHolderInternal(terms.get(i), ctx, cache, hasCache, hasSpi)) {
                return false;
            }
        }
        return true;
    }

    private static boolean evalAnyOf(
            HolderSet<LootItemCondition> terms,
            LootContext ctx,
            @Nullable TriggerEvalCache cache,
            boolean hasCache,
            boolean hasSpi
    ) {
        for (int i = 0, n = terms.size(); i < n; i++) {
            if (testConditionHolderInternal(terms.get(i), ctx, cache, hasCache, hasSpi)) {
                return true;
            }
        }
        return false;
    }

    @SuppressWarnings("unchecked")
    public static Map<Codec<? extends EntitySubPredicate>, EntitySubPredicate> getEntityParts(EntityPredicate ep) {
        if ((Object) ep instanceof AccessorEntityPredicate acc) {
            return acc.dpturbo$getParts();
        }
        try {
            Field f = entityPredPartsField;
            if (f == null) {
                f = EntityPredicate.class.getDeclaredField("parts");
                f.setAccessible(true);
                entityPredPartsField = f;
            }
            return (Map<Codec<? extends EntitySubPredicate>, EntitySubPredicate>) f.get(ep);
        } catch (ReflectiveOperationException e) {
            return Map.of();
        }
    }

    public static Optional<EntityTypePredicate> entityTypeOf(EntityPredicate ep) {
        EntitySubPredicate sub = getEntityParts(ep).get(EntityTypePredicate.CODEC);
        return (sub instanceof EntityTypePredicate etp) ? Optional.of(etp) : Optional.empty();
    }

    public static Optional<EntityEquipmentPredicate> equipmentOf(EntityPredicate ep) {
        EntitySubPredicate sub = getEntityParts(ep).get(EntityEquipmentPredicate.CODEC);
        return (sub instanceof EntityEquipmentPredicate eq) ? Optional.of(eq) : Optional.empty();
    }

    public static Optional<LocationPredicate> locatedOf(EntityPredicate ep) {
        EntitySubPredicate sub = getEntityParts(ep).get(EntityLocationPredicate.CODEC);
        return (sub instanceof EntityLocationPredicate elp) ? Optional.of(elp.predicate()) : Optional.empty();
    }

    public static Optional<LocationPredicate> steppingOnOf(EntityPredicate ep) {
        EntitySubPredicate sub = getEntityParts(ep).get(SteppingOnPredicate.CODEC);
        return (sub instanceof SteppingOnPredicate sop) ? Optional.of(sop.predicate()) : Optional.empty();
    }

    public static boolean hasVehiclePredicate(EntityPredicate ep) {
        return getEntityParts(ep).get(VehiclePredicate.CODEC) instanceof VehiclePredicate;
    }

    public static boolean hasPassengerPredicate(EntityPredicate ep) {
        return getEntityParts(ep).get(PassengerPredicate.CODEC) instanceof PassengerPredicate;
    }

    public static Optional<EntityFlagsPredicate> flagsOf(EntityPredicate ep) {
        EntitySubPredicate sub = getEntityParts(ep).get(EntityFlagsPredicate.CODEC);
        return (sub instanceof EntityFlagsPredicate efp) ? Optional.of(efp) : Optional.empty();
    }

    public static Optional<PlayerPredicate> playerSubPredicateOf(EntityPredicate ep) {
        EntitySubPredicate sub = getEntityParts(ep).get(PlayerPredicate.CODEC);
        return (sub instanceof PlayerPredicate pp) ? Optional.of(pp) : Optional.empty();
    }
    //? } else {
    //public static Optional<EntityTypePredicate> entityTypeOf(EntityPredicate ep) {
    //    return ep.entityType();
    //}
    //
    //public static Optional<EntityEquipmentPredicate> equipmentOf(EntityPredicate ep) {
    //    return ep.equipment();
    //}
    //
    //public static Optional<LocationPredicate> locatedOf(EntityPredicate ep) {
    //    return ep.location().located();
    //}
    //
    //public static Optional<LocationPredicate> steppingOnOf(EntityPredicate ep) {
    //    return ep.location().steppingOn();
    //}
    //
    //public static boolean hasVehiclePredicate(EntityPredicate ep) {
    //    return ep.vehicle().isPresent();
    //}
    //
    //public static boolean hasPassengerPredicate(EntityPredicate ep) {
    //    return ep.passenger().isPresent();
    //}
    //
    //public static Optional<EntityFlagsPredicate> flagsOf(EntityPredicate ep) {
    //    return ep.flags();
    //}
    //
    //public static Optional<PlayerPredicate> playerSubPredicateOf(EntityPredicate ep) {
    //    Optional<EntitySubPredicate> sub = ep.subPredicate();
    //    return (sub.isPresent() && sub.get() instanceof PlayerPredicate pp) ? Optional.of(pp) : Optional.empty();
    //}
    //? }
}
