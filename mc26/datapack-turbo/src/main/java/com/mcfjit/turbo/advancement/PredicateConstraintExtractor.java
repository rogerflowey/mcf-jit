package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.predicates.BlockPredicate;
import net.minecraft.advancements.predicates.GameTypePredicate;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.LocationPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.advancements.predicates.entity.EntityFlagsPredicate;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.predicates.entity.EntityTypePredicate;
import net.minecraft.advancements.predicates.entity.PlayerPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import org.jetbrains.annotations.Nullable;
//? if >=26.3 {
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.predicates.IntValueCheck;
import net.minecraft.world.level.storage.loot.predicates.MatchBlock;
//? } else {
//import net.minecraft.advancements.criterion.ContextAwarePredicate;
//import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
//import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
//import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
//? }

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Strictly conservative static extractor of necessary constraints from MC 26.x
 * advancement predicates ({@code Holder<LootItemCondition>} on 26.3+, {@code ContextAwarePredicate} on 26.1.x).
 */
public final class PredicateConstraintExtractor {

    private PredicateConstraintExtractor() {
    }

    public static boolean isHolderSetBound(@Nullable HolderSet<?> hs) {
        return hs != null && hs.isBound();
    }

    /**
     * Verifies both {@link HolderSet#isBound()} and {@link Holder#isBound()} on every element
     * so downstream indexing can safely dereference {@link Holder#value()} without throwing.
     */
    public static boolean isHolderSetFullyBound(@Nullable HolderSet<?> hs) {
        if (hs == null || !hs.isBound()) {
            return false;
        }
        for (Holder<?> holder : hs) {
            if (!holder.isBound()) {
                return false;
            }
        }
        return true;
    }

    //? if >=26.3 {
    @Nullable
    public static HolderSet<EntityType<?>> extractRequiredEntityTypes(@Nullable Holder<LootItemCondition> predicate) {
        if (predicate == null) return null;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(predicate)) {
            if (cond instanceof LootItemEntityPropertyCondition epc
                    && epc.entityTarget() == LootContext.EntityTarget.THIS
                    && epc.predicate().isPresent()) {
                Optional<EntityTypePredicate> etp = TriggerCompat.entityTypeOf(epc.predicate().get());
                if (etp.isPresent()) {
                    return etp.get().types();
                }
            }
        }
        return null;
    }

    @Nullable
    public static HolderSet<Block> extractRequiredBlocks(@Nullable Holder<LootItemCondition> locationPred) {
        if (locationPred == null) return null;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(locationPred)) {
            if (cond instanceof MatchBlock mb && mb.predicate().blocks().isPresent()) {
                return mb.predicate().blocks().get();
            }
            if (cond instanceof LocationCheck lc
                    && BlockPos.ZERO.equals(lc.offset())
                    && lc.predicate().isPresent()) {
                Optional<BlockPredicate> bp = lc.predicate().get().block();
                if (bp.isPresent() && bp.get().blocks().isPresent()) {
                    return bp.get().blocks().get();
                }
            }
        }
        return null;
    }

    @Nullable
    public static HolderSet<Item> extractRequiredToolItems(@Nullable Holder<LootItemCondition> locationPred) {
        if (locationPred == null) return null;
        for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(locationPred)) {
            if (cond instanceof MatchTool mt && mt.predicate().isPresent()) {
                ItemPredicate ip = mt.predicate().get();
                if (ip.items().isPresent()) {
                    return ip.items().get();
                }
            }
        }
        return null;
    }
    //? } else {
    //@Nullable
    //public static HolderSet<EntityType<?>> extractRequiredEntityTypes(@Nullable ContextAwarePredicate predicate) {
    //    if (predicate == null) return null;
    //    for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(predicate)) {
    //        if (cond instanceof LootItemEntityPropertyCondition epc
    //                && epc.entityTarget() == LootContext.EntityTarget.THIS
    //                && epc.predicate().isPresent()) {
    //            Optional<EntityTypePredicate> etp = TriggerCompat.entityTypeOf(epc.predicate().get());
    //            if (etp.isPresent()) {
    //                return etp.get().types();
    //            }
    //        }
    //    }
    //    return null;
    //}
    //
    //@Nullable
    //public static HolderSet<Block> extractRequiredBlocks(@Nullable ContextAwarePredicate locationPred) {
    //    if (locationPred == null) return null;
    //    for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(locationPred)) {
    //        if (cond instanceof LootItemBlockStatePropertyCondition bsp) {
    //            return HolderSet.direct(bsp.block());
    //        }
    //        if (cond instanceof LocationCheck lc
    //                && BlockPos.ZERO.equals(lc.offset())
    //                && lc.predicate().isPresent()) {
    //            Optional<BlockPredicate> bp = lc.predicate().get().block();
    //            if (bp.isPresent() && bp.get().blocks().isPresent()) {
    //                return bp.get().blocks().get();
    //            }
    //        }
    //    }
    //    return null;
    //}
    //
    //@Nullable
    //public static HolderSet<Item> extractRequiredToolItems(@Nullable ContextAwarePredicate locationPred) {
    //    if (locationPred == null) return null;
    //    for (LootItemCondition cond : PredicateDeterminism.flattenConjuncts(locationPred)) {
    //        if (cond instanceof MatchTool mt && mt.predicate().isPresent()) {
    //            ItemPredicate ip = mt.predicate().get();
    //            if (ip.items().isPresent()) {
    //                return ip.items().get();
    //            }
    //        }
    //    }
    //    return null;
    //}
    //? }

    public record PlayerPredicateProfile(
            List<Identifier> requiredDoneAdvancements,
            @Nullable GateSpec gateSpec,
            @Nullable ResourceKey<Level> requiredDimension,
            @Nullable HolderSet<Biome> requiredBiomes,
            boolean requiresStructure,
            @Nullable FastRejectEnvelope fastReject
    ) {
        public static final PlayerPredicateProfile EMPTY = new PlayerPredicateProfile(
                List.of(), null, null, null, false, null
        );
    }

    public record GateSpec(Object groupKey, List<Object> conditions, boolean isRefChain) {
    }

    public record FastRejectEnvelope(
            @Nullable MinMaxBounds.Doubles xBounds,
            @Nullable MinMaxBounds.Doubles yBounds,
            @Nullable MinMaxBounds.Doubles zBounds,
            @Nullable GameTypePredicate gameType,
            boolean requiresVehicle,
            boolean requiresPassenger,
            @Nullable EntityFlagsPredicate flags
    ) {
        public boolean passes(ServerPlayer player) {
            if (yBounds != null && !yBounds.matches(player.getY())) return false;
            if (xBounds != null && !xBounds.matches(player.getX())) return false;
            if (zBounds != null && !zBounds.matches(player.getZ())) return false;
            if (gameType != null && !gameType.matches(player.gameMode())) return false;
            if (requiresVehicle && player.getVehicle() == null) return false;
            if (requiresPassenger && player.getPassengers().isEmpty()) return false;
            if (flags != null && !flags.matches(player)) return false;
            return true;
        }
    }

    //? if >=26.3 {
    public static PlayerPredicateProfile analyzePlayerPredicate(@Nullable Holder<LootItemCondition> playerPred) {
        if (playerPred == null) {
            return PlayerPredicateProfile.EMPTY;
        }
        List<Holder<LootItemCondition>> conjunctHolders = PredicateDeterminism.flattenConjunctHolders(playerPred);
        if (conjunctHolders.isEmpty()) {
            return PlayerPredicateProfile.EMPTY;
        }

        List<Identifier> requiredAdvs = null;
        List<Object> refGates = null;
        List<ResourceKey<LootItemCondition>> refKeys = null;
        IntValueCheck firstDetValueCheck = null;
        PredicateDeterminism.CanonicalValueCheckKey firstDetValueCheckKey = null;

        ResourceKey<Level> dimension = null;
        HolderSet<Biome> biomes = null;
        boolean requiresStructure = false;

        MinMaxBounds.Doubles xBounds = null;
        MinMaxBounds.Doubles yBounds = null;
        MinMaxBounds.Doubles zBounds = null;
        GameTypePredicate gameType = null;
        boolean requiresVehicle = false;
        boolean requiresPassenger = false;
        EntityFlagsPredicate flags = null;

        for (Holder<LootItemCondition> holder : conjunctHolders) {
            if (holder instanceof Holder.Reference<LootItemCondition> ref) {
                if (refGates == null) {
                    refGates = new ArrayList<>(4);
                    refKeys = new ArrayList<>(4);
                }
                refGates.add(ref);
                refKeys.add(ref.key());
                continue;
            }
            if (!holder.isBound()) continue;
            LootItemCondition cond = holder.value();
            if (cond instanceof IntValueCheck vc && firstDetValueCheck == null) {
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
                    if (biomes == null && lp.biomes().isPresent()) {
                        biomes = lp.biomes().get();
                    }
                    if (lp.structures().isPresent()) {
                        requiresStructure = true;
                    }
                }
            } else if (cond instanceof LootItemEntityPropertyCondition epc
                    && epc.entityTarget() == LootContext.EntityTarget.THIS
                    && epc.predicate().isPresent()) {
                EntityPredicate ep = epc.predicate().get();

                Optional<LocationPredicate> locatedOpt = TriggerCompat.locatedOf(ep);
                if (locatedOpt.isPresent()) {
                    LocationPredicate lp = locatedOpt.get();
                    if (dimension == null && lp.dimension().isPresent()) {
                        dimension = lp.dimension().get();
                    }
                    if (biomes == null && lp.biomes().isPresent()) {
                        biomes = lp.biomes().get();
                    }
                    if (lp.structures().isPresent()) {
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

                Optional<LocationPredicate> stepOpt = TriggerCompat.steppingOnOf(ep);
                if (dimension == null && stepOpt.isPresent() && stepOpt.get().dimension().isPresent()) {
                    dimension = stepOpt.get().dimension().get();
                }

                if (TriggerCompat.hasVehiclePredicate(ep)) {
                    requiresVehicle = true;
                }
                if (TriggerCompat.hasPassengerPredicate(ep)) {
                    requiresPassenger = true;
                }
                Optional<EntityFlagsPredicate> flagsOpt = TriggerCompat.flagsOf(ep);
                if (flags == null && flagsOpt.isPresent()) {
                    flags = flagsOpt.get();
                }

                Optional<PlayerPredicate> ppOpt = TriggerCompat.playerSubPredicateOf(ep);
                if (ppOpt.isPresent()) {
                    PlayerPredicate pp = ppOpt.get();
                    if (gameType == null && !pp.gameType().equals(GameTypePredicate.ANY)) {
                        gameType = pp.gameType();
                    }
                    Map<Identifier, ?> advs = pp.advancements();
                    if (!advs.isEmpty()) {
                        for (Map.Entry<Identifier, ?> entry : advs.entrySet()) {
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
                || gameType != null || requiresVehicle || requiresPassenger || flags != null) {
            envelope = new FastRejectEnvelope(xBounds, yBounds, zBounds, gameType, requiresVehicle, requiresPassenger, flags);
        }

        return new PlayerPredicateProfile(
                requiredAdvs == null ? List.of() : List.copyOf(requiredAdvs),
                gateSpec,
                dimension,
                biomes,
                requiresStructure,
                envelope
        );
    }
    //? } else {
    //public static PlayerPredicateProfile analyzePlayerPredicate(@Nullable ContextAwarePredicate playerPred) {
    //    if (playerPred == null) {
    //        return PlayerPredicateProfile.EMPTY;
    //    }
    //    List<LootItemCondition> conjuncts = PredicateDeterminism.flattenConjuncts(playerPred);
    //    if (conjuncts.isEmpty()) {
    //        return PlayerPredicateProfile.EMPTY;
    //    }
    //
    //    List<Identifier> requiredAdvs = null;
    //    List<Object> refGates = null;
    //    List<ResourceKey<LootItemCondition>> refKeys = null;
    //    ValueCheckCondition firstDetValueCheck = null;
    //    PredicateDeterminism.CanonicalValueCheckKey firstDetValueCheckKey = null;
    //
    //    ResourceKey<Level> dimension = null;
    //    HolderSet<Biome> biomes = null;
    //    boolean requiresStructure = false;
    //
    //    MinMaxBounds.Doubles xBounds = null;
    //    MinMaxBounds.Doubles yBounds = null;
    //    MinMaxBounds.Doubles zBounds = null;
    //    GameTypePredicate gameType = null;
    //    boolean requiresVehicle = false;
    //    boolean requiresPassenger = false;
    //    EntityFlagsPredicate flags = null;
    //
    //    for (LootItemCondition cond : conjuncts) {
    //        if (cond instanceof ConditionReference ref) {
    //            if (refGates == null) {
    //                refGates = new ArrayList<>(4);
    //                refKeys = new ArrayList<>(4);
    //            }
    //            refGates.add(ref);
    //            refKeys.add(ref.name());
    //        } else if (cond instanceof ValueCheckCondition vc && firstDetValueCheck == null) {
    //            PredicateDeterminism.CanonicalValueCheckKey key = PredicateDeterminism.canonicalValueCheckKey(vc);
    //            if (key != null) {
    //                firstDetValueCheck = vc;
    //                firstDetValueCheckKey = key;
    //            }
    //        } else if (cond instanceof LocationCheck lc && lc.predicate().isPresent()) {
    //            LocationPredicate lp = lc.predicate().get();
    //            if (dimension == null && lp.dimension().isPresent()) {
    //                dimension = lp.dimension().get();
    //            }
    //            if (BlockPos.ZERO.equals(lc.offset())) {
    //                if (biomes == null && lp.biomes().isPresent()) {
    //                    biomes = lp.biomes().get();
    //                }
    //                if (lp.structures().isPresent()) {
    //                    requiresStructure = true;
    //                }
    //            }
    //        } else if (cond instanceof LootItemEntityPropertyCondition epc
    //                && epc.entityTarget() == LootContext.EntityTarget.THIS
    //                && epc.predicate().isPresent()) {
    //            EntityPredicate ep = epc.predicate().get();
    //
    //            Optional<LocationPredicate> locatedOpt = TriggerCompat.locatedOf(ep);
    //            if (locatedOpt.isPresent()) {
    //                LocationPredicate lp = locatedOpt.get();
    //                if (dimension == null && lp.dimension().isPresent()) {
    //                    dimension = lp.dimension().get();
    //                }
    //                if (biomes == null && lp.biomes().isPresent()) {
    //                    biomes = lp.biomes().get();
    //                }
    //                if (lp.structures().isPresent()) {
    //                    requiresStructure = true;
    //                }
    //                if (lp.position().isPresent()) {
    //                    Object posPred = lp.position().get();
    //                    MinMaxBounds.Doubles px;
    //                    MinMaxBounds.Doubles py;
    //                    MinMaxBounds.Doubles pz;
    //                    if (posPred instanceof PositionPredicateAccess ppa) {
    //                        px = ppa.dpturbo$x();
    //                        py = ppa.dpturbo$y();
    //                        pz = ppa.dpturbo$z();
    //                    } else {
    //                        px = readPositionBound(posPred, "x");
    //                        py = readPositionBound(posPred, "y");
    //                        pz = readPositionBound(posPred, "z");
    //                    }
    //                    if (xBounds == null && px != null && !px.isAny()) xBounds = px;
    //                    if (yBounds == null && py != null && !py.isAny()) yBounds = py;
    //                    if (zBounds == null && pz != null && !pz.isAny()) zBounds = pz;
    //                }
    //            }
    //
    //            Optional<LocationPredicate> stepOpt = TriggerCompat.steppingOnOf(ep);
    //            if (dimension == null && stepOpt.isPresent() && stepOpt.get().dimension().isPresent()) {
    //                dimension = stepOpt.get().dimension().get();
    //            }
    //
    //            if (TriggerCompat.hasVehiclePredicate(ep)) {
    //                requiresVehicle = true;
    //            }
    //            if (TriggerCompat.hasPassengerPredicate(ep)) {
    //                requiresPassenger = true;
    //            }
    //            Optional<EntityFlagsPredicate> flagsOpt = TriggerCompat.flagsOf(ep);
    //            if (flags == null && flagsOpt.isPresent()) {
    //                flags = flagsOpt.get();
    //            }
    //
    //            Optional<PlayerPredicate> ppOpt = TriggerCompat.playerSubPredicateOf(ep);
    //            if (ppOpt.isPresent()) {
    //                PlayerPredicate pp = ppOpt.get();
    //                if (gameType == null && !pp.gameType().equals(GameTypePredicate.ANY)) {
    //                    gameType = pp.gameType();
    //                }
    //                Map<Identifier, ?> advs = pp.advancements();
    //                if (!advs.isEmpty()) {
    //                    for (Map.Entry<Identifier, ?> entry : advs.entrySet()) {
    //                        if (isRequiredDoneTrue(entry.getValue())) {
    //                            if (requiredAdvs == null) {
    //                                requiredAdvs = new ArrayList<>(2);
    //                            }
    //                            requiredAdvs.add(entry.getKey());
    //                        }
    //                    }
    //                }
    //            }
    //        }
    //    }
    //
    //    GateSpec gateSpec = null;
    //    if (refGates != null && !refGates.isEmpty()) {
    //        gateSpec = new GateSpec(List.copyOf(refKeys), List.copyOf(refGates), true);
    //    } else if (firstDetValueCheck != null) {
    //        gateSpec = new GateSpec(firstDetValueCheckKey, List.of(firstDetValueCheck), false);
    //    }
    //
    //    FastRejectEnvelope envelope = null;
    //    if (xBounds != null || yBounds != null || zBounds != null
    //            || gameType != null || requiresVehicle || requiresPassenger || flags != null) {
    //        envelope = new FastRejectEnvelope(xBounds, yBounds, zBounds, gameType, requiresVehicle, requiresPassenger, flags);
    //    }
    //
    //    return new PlayerPredicateProfile(
    //            requiredAdvs == null ? List.of() : List.copyOf(requiredAdvs),
    //            gateSpec,
    //            dimension,
    //            biomes,
    //            requiresStructure,
    //            envelope
    //    );
    //}
    //? }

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
