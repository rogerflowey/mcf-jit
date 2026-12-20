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
import net.minecraft.world.level.storage.loot.predicates.IntValueCheck;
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
     */
    public static boolean testConditionHolder(Holder<LootItemCondition> holder, LootContext ctx) {
        if (!TurboConfig.isAdvancementIndexEnabled(TurboServerAccess.serverOf(ctx))) {
            return holder.value().test(ctx);
        }
        TriggerEvalCache cache = TriggerEvalCache.current();
        boolean hasCache = cache != null && cache.matchesContext(ctx);

        // Layer 2: TriggerEvalCache FIRST (Holder.Reference or deterministic IntValueCheck)
        if (hasCache && holder instanceof Holder.Reference<LootItemCondition> ref
                && !cache.isEvaluatingRef(ref.key())) {
            Boolean cached = cache.tryEvalHolderReference(ref, ctx);
            if (cached != null) {
                return cached;
            }
        }

        LootItemCondition cond = holder.value();
        if (hasCache && cond instanceof IntValueCheck vc) {
            PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.canonicalValueCheckKey(vc);
            if (key != null) {
                return cache.evalDeterministicGate(key, vc, ctx);
            }
        }

        // Layer 3: PredicateFastPathSpi SECOND (fail-open via PredicateFastPathGate)
        Boolean spi = PredicateFastPathSpi.tryEvaluateAdvancement(cond, ctx);
        if (spi != null) {
            return spi;
        }

        // Layer 4: Vanilla fallback LAST
        return cond.test(ctx);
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
