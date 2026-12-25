package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.criterion.BlockPredicate;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityFlagsPredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.EntitySubPredicate;
import net.minecraft.advancements.criterion.EntityTypePredicate;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.advancements.criterion.LocationPredicate;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.advancements.criterion.PlayerPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Strictly conservative static extractor of necessary constraints from MC 1.21.x
 * {@link ContextAwarePredicate} / {@link EntityPredicate} / {@link LocationPredicate} trees.
 * <p>
 * Every extracted constraint is mathematically guaranteed to be a NECESSARY condition for
 * the predicate to evaluate to {@code true}. Whenever a constraint cannot be proven necessary,
 * {@code null} / empty is returned so callers fall back to wildcard evaluation.
 */
public final class PredicateConstraintExtractor {

    private PredicateConstraintExtractor() {
    }

    /**
     * Cross-version {@code HolderSet.isBound()} check: on MC &lt; 1.21.2, {@code HolderSet.Named}
     * initializes with an empty list before tag binding, so a zero-sized named set is treated
     * conservatively as pending until bound with elements.
     */
    public static boolean isHolderSetBound(@Nullable HolderSet<?> hs) {
        if (hs == null) {
            return false;
        }
        //? if >=1.21.2 {
        return hs.isBound();
        //? } else {
        //if (hs instanceof HolderSet.Named<?>) {
        //    try {
        //        return hs.size() > 0;
        //    } catch (UnsupportedOperationException e) {
        //        return false;
        //    }
        //}
        //return true;
        //? }
    }

    /**
     * Verifies both {@link #isHolderSetBound(HolderSet)} and {@link Holder#isBound()} on every
     * element so downstream indexing can safely dereference {@link Holder#value()} without throwing.
     */
    public static boolean isHolderSetFullyBound(@Nullable HolderSet<?> hs) {
        if (!isHolderSetBound(hs)) {
            return false;
        }
        for (Holder<?> holder : hs) {
            if (!holder.isBound()) {
                return false;
            }
        }
        return true;
    }

    /**
     * Extracts a required {@link EntityType} {@link HolderSet} from a {@link ContextAwarePredicate}
     * targeting {@link LootContext.EntityTarget#THIS} (e.g. victim in {@code KilledTrigger},
     * entity in {@code PlayerHurtEntityTrigger} / {@code PlayerInteractTrigger}).
     */
    @Nullable
    public static HolderSet<EntityType<?>> extractRequiredEntityTypes(@Nullable ContextAwarePredicate predicate) {
        if (predicate == null) return null;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(predicate)) {
            if (cond instanceof LootItemEntityPropertyCondition epc
                    && epc.entityTarget() == LootContext.EntityTarget.THIS
                    && epc.predicate().isPresent()) {
                Optional<EntityTypePredicate> etp = epc.predicate().get().entityType();
                if (etp.isPresent()) {
                    return etp.get().types();
                }
            }
        }
        return null;
    }

    /**
     * Extracts the required {@link Item} {@link HolderSet} from an {@link ItemPredicate}, handling
     * MC 1.20.4's separate {@code items} and {@code tag} fields uniformly via {@link TurboPredicateCompat}.
     */
    @Nullable
    public static HolderSet<Item> extractItemHolderSet(@Nullable ItemPredicate pred) {
        return TurboPredicateCompat.extractItemHolderSet(pred);
    }

    /**
     * Extracts a required {@link Block} {@link HolderSet} (at zero offset) from a location
     * {@link ContextAwarePredicate} (used by {@code ItemUsedOnLocationTrigger}).
     */
    @Nullable
    public static HolderSet<Block> extractRequiredBlocks(@Nullable ContextAwarePredicate locationPred) {
        if (locationPred == null) return null;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(locationPred)) {
            if (cond instanceof LootItemBlockStatePropertyCondition bsp) {
                return HolderSet.direct(bsp.block());
            }
            if (cond instanceof LocationCheck lc
                    && BlockPos.ZERO.equals(lc.offset())
                    && lc.predicate().isPresent()) {
                Optional<BlockPredicate> bp = lc.predicate().get().block();
                if (bp.isPresent()) {
                    HolderSet<Block> blocks = TurboPredicateCompat.extractBlockHolderSet(bp.get());
                    if (blocks != null) {
                        return blocks;
                    }
                }
            }
        }
        return null;
    }

    /**
     * Extracts a required tool {@link Item} {@link HolderSet} from a location
     * {@link ContextAwarePredicate} containing {@link MatchTool}.
     */
    @Nullable
    public static HolderSet<Item> extractRequiredToolItems(@Nullable ContextAwarePredicate locationPred) {
        if (locationPred == null) return null;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(locationPred)) {
            if (cond instanceof MatchTool mt && mt.predicate().isPresent()) {
                HolderSet<Item> items = extractItemHolderSet(mt.predicate().get());
                if (items != null) {
                    return items;
                }
            }
        }
        return null;
    }

    /**
     * Extracted static metadata for a {@code PlayerTrigger} listener's {@code player} predicate.
     */
    public record PlayerPredicateProfile(
            List<net.minecraft.resources.Identifier> requiredDoneAdvancements,
            @Nullable GateSpec gateSpec,
            @Nullable ResourceKey<Level> requiredDimension,
            @Nullable Object requiredBiomeConstraint,
            boolean requiresStructure,
            @Nullable FastRejectEnvelope fastReject
    ) {
        public static final PlayerPredicateProfile EMPTY = new PlayerPredicateProfile(
                List.of(), null, null, null, false, null
        );
    }

    /**
     * Canonical key and concrete condition list for Tier-2 shared gate grouping.
     */
    public record GateSpec(Object groupKey, List<LootItemCondition> conditions, boolean isRefChain) {
    }

    /**
     * Lightweight O(1) pre-filter checked before invoking {@link ContextAwarePredicate#matches}.
     * Every field is a strictly necessary condition proven from {@code EntityPredicate(THIS)}.
     */
    public record FastRejectEnvelope(
            @Nullable MinMaxBounds.Doubles xBounds,
            @Nullable MinMaxBounds.Doubles yBounds,
            @Nullable MinMaxBounds.Doubles zBounds,
            @Nullable Object gameTypeConstraint,
            boolean requiresVehicle,
            boolean requiresPassenger,
            @Nullable EntityFlagsPredicate flags
    ) {
        public boolean passes(ServerPlayer player) {
            if (yBounds != null && !yBounds.matches(player.getY())) return false;
            if (xBounds != null && !xBounds.matches(player.getX())) return false;
            if (zBounds != null && !zBounds.matches(player.getZ())) return false;
            if (gameTypeConstraint != null
                    && !TurboPredicateCompat.matchesGameTypeConstraint(gameTypeConstraint, player)) {
                return false;
            }
            if (requiresVehicle && player.getVehicle() == null) return false;
            if (requiresPassenger && player.getPassengers().isEmpty()) return false;
            if (flags != null && !flags.matches(player)) return false;
            return true;
        }
    }

    public static PlayerPredicateProfile analyzePlayerPredicate(@Nullable ContextAwarePredicate playerPred) {
        if (playerPred == null) {
            return PlayerPredicateProfile.EMPTY;
        }
        List<LootItemCondition> conjuncts = PredicateDeterminism.flattenConjuncts(playerPred);
        if (conjuncts.isEmpty()) {
            return PlayerPredicateProfile.EMPTY;
        }

        List<net.minecraft.resources.Identifier> requiredAdvs = null;
        List<ConditionReference> refGates = null;
        List<Object> refKeys = null;
        ValueCheckCondition firstDetValueCheck = null;
        PredicateDeterminism.CanonicalValueCheckKey firstDetValueCheckKey = null;

        ResourceKey<Level> dimension = null;
        Object biomeConstraint = null;
        boolean requiresStructure = false;

        MinMaxBounds.Doubles xBounds = null;
        MinMaxBounds.Doubles yBounds = null;
        MinMaxBounds.Doubles zBounds = null;
        Object gameTypeConstraint = null;
        boolean requiresVehicle = false;
        boolean requiresPassenger = false;
        EntityFlagsPredicate flags = null;

        for (LootItemCondition cond : conjuncts) {
            if (cond instanceof ConditionReference ref) {
                if (refGates == null) {
                    refGates = new ArrayList<>(4);
                    refKeys = new ArrayList<>(4);
                }
                refGates.add(ref);
                refKeys.add(TurboPredicateCompat.conditionRefKey(ref));
            } else if (cond instanceof ValueCheckCondition vc && firstDetValueCheck == null) {
                PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.canonicalValueCheckKey(vc);
                if (key != null) {
                    firstDetValueCheck = vc;
                    firstDetValueCheckKey = key;
                }
            } else if (cond instanceof LocationCheck lc && lc.predicate().isPresent()) {
                LocationPredicate lp = lc.predicate().get();
                if (dimension == null && lp.dimension().isPresent()) {
                    dimension = lp.dimension().get();
                }
                if (BlockPos.ZERO.equals(lc.offset())) {
                    if (biomeConstraint == null) {
                        biomeConstraint = TurboPredicateCompat.extractLocationBiomeConstraint(lp);
                    }
                    if (TurboPredicateCompat.hasLocationStructureConstraint(lp)) {
                        requiresStructure = true;
                    }
                }
            } else if (cond instanceof LootItemEntityPropertyCondition epc
                    && epc.entityTarget() == LootContext.EntityTarget.THIS
                    && epc.predicate().isPresent()) {
                EntityPredicate ep = epc.predicate().get();

                Optional<LocationPredicate> locatedOpt = TurboPredicateCompat.entityLocated(ep);
                if (locatedOpt.isPresent()) {
                    LocationPredicate lp = locatedOpt.get();
                    if (dimension == null && lp.dimension().isPresent()) {
                        dimension = lp.dimension().get();
                    }
                    if (biomeConstraint == null) {
                        biomeConstraint = TurboPredicateCompat.extractLocationBiomeConstraint(lp);
                    }
                    if (TurboPredicateCompat.hasLocationStructureConstraint(lp)) {
                        requiresStructure = true;
                    }
                    if (lp.position().isPresent()) {
                        Object posPred = lp.position().get();
                        MinMaxBounds.Doubles px;
                        MinMaxBounds.Doubles py;
                        MinMaxBounds.Doubles pz;
                        if (posPred instanceof PositionPredicateAccess ppa) {
                            px = ppa.dpturbo$x();
                            py = ppa.dpturbo$y();
                            pz = ppa.dpturbo$z();
                        } else {
                            px = readPositionBound(posPred, "x");
                            py = readPositionBound(posPred, "y");
                            pz = readPositionBound(posPred, "z");
                        }
                        if (xBounds == null && px != null && !px.isAny()) xBounds = px;
                        if (yBounds == null && py != null && !py.isAny()) yBounds = py;
                        if (zBounds == null && pz != null && !pz.isAny()) zBounds = pz;
                    }
                }

                Optional<LocationPredicate> stepOpt = TurboPredicateCompat.entitySteppingOn(ep);
                if (dimension == null && stepOpt.isPresent() && stepOpt.get().dimension().isPresent()) {
                    dimension = stepOpt.get().dimension().get();
                }

                if (ep.vehicle().isPresent()) {
                    requiresVehicle = true;
                }
                if (ep.passenger().isPresent()) {
                    requiresPassenger = true;
                }
                if (flags == null && ep.flags().isPresent()) {
                    flags = ep.flags().get();
                }

                Optional<EntitySubPredicate> subOpt = ep.subPredicate();
                if (subOpt.isPresent() && subOpt.get() instanceof PlayerPredicate pp) {
                    if (gameTypeConstraint == null) {
                        gameTypeConstraint = TurboPredicateCompat.extractPlayerGameTypeConstraint(pp);
                    }
                    Map<net.minecraft.resources.Identifier, ?> advs = pp.advancements();
                    if (!advs.isEmpty()) {
                        for (Map.Entry<net.minecraft.resources.Identifier, ?> entry : advs.entrySet()) {
                            if (isRequiredDoneTrue(entry.getValue())) {
                                if (requiredAdvs == null) {
                                    requiredAdvs = new ArrayList<>(2);
                                }
                                requiredAdvs.add(entry.getKey());
                            }
                        }
                    }
                }
            }
        }

        GateSpec gateSpec = null;
        if (refGates != null && !refGates.isEmpty()) {
            gateSpec = new GateSpec(List.copyOf(refKeys), List.copyOf(refGates), true);
        } else if (firstDetValueCheck != null) {
            gateSpec = new GateSpec(firstDetValueCheckKey, List.of(firstDetValueCheck), false);
        }

        FastRejectEnvelope envelope = null;
        if (xBounds != null || yBounds != null || zBounds != null
                || gameTypeConstraint != null || requiresVehicle || requiresPassenger || flags != null) {
            envelope = new FastRejectEnvelope(xBounds, yBounds, zBounds, gameTypeConstraint, requiresVehicle, requiresPassenger, flags);
        }

        return new PlayerPredicateProfile(
                requiredAdvs == null ? List.of() : List.copyOf(requiredAdvs),
                gateSpec,
                dimension,
                biomeConstraint,
                requiresStructure,
                envelope
        );
    }

    private static boolean isRequiredDoneTrue(Object advPred) {
        if (advPred instanceof DoneAdvancementPredicateAccess doneAcc) {
            return doneAcc.dpturbo$requiredDoneState();
        }
        if (advPred != null && advPred.getClass().getName().endsWith("$AdvancementDonePredicate")) {
            try {
                var f = advPred.getClass().getDeclaredField("state");
                f.setAccessible(true);
                return f.getBoolean(advPred);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return false;
    }

    @Nullable
    private static MinMaxBounds.Doubles readPositionBound(Object posPred, String fieldName) {
        try {
            var f = posPred.getClass().getDeclaredField(fieldName);
            f.setAccessible(true);
            return (MinMaxBounds.Doubles) f.get(posPred);
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }
}
