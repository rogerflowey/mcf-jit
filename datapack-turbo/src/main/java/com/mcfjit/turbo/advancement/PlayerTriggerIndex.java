package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.mixin.AccessorPlayerAdvancements;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.PlayerTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;

/**
 * Multi-tier inverted index for {@link PlayerTrigger} ({@code LOCATION}, {@code TICK},
 * {@code SLEPT_IN_BED}, {@code RAID_WIN}, {@code RAID_OMEN}, {@code AVOID_VIBRATION}),
 * backed by {@link McTriggerIndex} and {@link HolderSetBucket} (ADR-6 &amp; ADR-7).
 */
public final class PlayerTriggerIndex extends McTriggerIndex<PlayerTrigger.TriggerInstance> {

    private final BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isAdvancementDone;

    public PlayerTriggerIndex(String name) {
        this(name, PlayerTriggerIndex::defaultIsAdvancementDone);
    }

    public PlayerTriggerIndex(
            String name,
            BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isAdvancementDone
    ) {
        super(name);
        this.isAdvancementDone = isAdvancementDone;
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
    }

    @Override
    public void addListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener
    ) {
        if (pa == null || listener == null) return;
        PlayerBucket bucket = getOrCreateBucket(pa);
        bucket.addWithOwner(pa, listener, isAdvancementDone);
    }

    @Override
    public void onAdvancementCompleted(
            PlayerAdvancements pa,
            net.minecraft.resources.Identifier advancementId
    ) {
        PlayerBucket bucket = getBucket(pa);
        if (bucket != null) {
            bucket.onAdvancementCompleted(pa, advancementId, isAdvancementDone);
        }
    }

    public boolean dispatch(ServerPlayer player) {
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        if (bucket.parkedCount > 0) {
            TurboStats.recordParkedSkips(server, bucket.parkedCount);
        }

        // Fast short-circuit: all listeners are parked on incomplete advancements
        if (bucket.parkedCount == bucket.totalCount) {
            TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount, 0);
            return true;
        }

        //? if >=1.21.5 {
        ServerLevel level = player.level();
        //? } else {
        //ServerLevel level = player.serverLevel();
        //? }
        ResourceKey<Level> dimension = level.dimension();
        BlockPos playerBlockPos = BlockPos.containing(player.getX(), player.getY(), player.getZ());

        LootContext playerContext = EntityPredicate.createContext(player, player);
        TriggerEvalCache prevCache = TriggerEvalCache.open(level, playerContext);
        List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> matched = null;
        int evaluatedCount = 0;

        try {
            TriggerEvalCache cache = TriggerEvalCache.current();
            assert cache != null;

            // 1. Evaluate ungrouped active listeners in the top-level SpatialBucket
            if (bucket.ungrouped.size > 0) {
                EvalAccumulator acc = new EvalAccumulator();
                bucket.ungrouped.evaluate(player, level, dimension, playerBlockPos, playerContext, cache, acc);
                evaluatedCount += acc.evaluated;
                matched = appendMatched(matched, acc.matched);
            }

            // 2. Evaluate Tier-2 GateGroups (skip entire subgroup in O(1) when shared gate fails)
            if (!bucket.gateGroups.isEmpty()) {
                for (GateGroup group : bucket.gateGroups.values()) {
                    if (group.spatial.size == 0) continue;
                    if (!group.evaluateGate(playerContext, cache)) {
                        TurboStats.recordGateSkips(server, group.spatial.size);
                        continue;
                    }
                    EvalAccumulator acc = new EvalAccumulator();
                    group.spatial.evaluate(player, level, dimension, playerBlockPos, playerContext, cache, acc);
                    evaluatedCount += acc.evaluated;
                    matched = appendMatched(matched, acc.matched);
                }
            }
        } finally {
            TriggerEvalCache.close(prevCache);
        }

        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount, evaluatedCount);
        AbstractTriggerIndex.runMatches(matched, l -> l.run(pa));
        return true;
    }

    private static List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> appendMatched(
            @Nullable List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> dest,
            @Nullable List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> src
    ) {
        if (src == null || src.isEmpty()) return dest;
        if (dest == null) return src;
        dest.addAll(src);
        return dest;
    }

    private static boolean defaultIsAdvancementDone(
            PlayerAdvancements pa,
            net.minecraft.resources.Identifier advId
    ) {
        if (!(pa instanceof AccessorPlayerAdvancements acc)) {
            return true;
        }
        PlayerList playerList = acc.dpturbo$getPlayerList();
        if (playerList == null || playerList.getServer() == null) {
            return true;
        }
        AdvancementHolder holder = playerList.getServer().getAdvancements().get(advId);
        if (holder == null) {
            return false;
        }
        AdvancementProgress progress = acc.dpturbo$getProgress().get(holder);
        return progress != null && progress.isDone();
    }

    private static final class EvalAccumulator {
        int evaluated;
        @Nullable
        List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> matched;

        void recordMatch(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            if (matched == null) {
                matched = new ArrayList<>(2);
            }
            matched.add(listener);
        }
    }

    private static final class ListenerEntry {
        final CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener;
        final PredicateConstraintExtractor.PlayerPredicateProfile profile;
        @Nullable
        net.minecraft.resources.Identifier parkedOnAdv;
        @Nullable
        GateGroup activeGateGroup;
        @Nullable
        DimBucket activeDimBucket;
        boolean inBiomeBucket;
        boolean inStructureBucket;
        boolean inOtherBucket;

        ListenerEntry(
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener,
                PredicateConstraintExtractor.PlayerPredicateProfile profile
        ) {
            this.listener = listener;
            this.profile = profile;
        }
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> {

        final Map<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>, ListenerEntry> entries = new HashMap<>();
        final Map<net.minecraft.resources.Identifier, LinkedHashSet<ListenerEntry>> waitingForAdvancement = new HashMap<>();
        final Map<Object, GateGroup> gateGroups = new HashMap<>();
        final SpatialBucket ungrouped = new SpatialBucket();

        int totalCount;
        int parkedCount;

        @Override
        public boolean add(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            return addWithOwner(null, listener, (p, id) -> true);
        }

        boolean addWithOwner(
                @Nullable PlayerAdvancements pa,
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener,
                BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isDone
        ) {
            if (entries.containsKey(listener)) return false;
            PredicateConstraintExtractor.PlayerPredicateProfile profile =
                    PredicateConstraintExtractor.analyzePlayerPredicate(listener.trigger().player().orElse(null));
            ListenerEntry entry = new ListenerEntry(listener, profile);
            entries.put(listener, entry);
            totalCount++;

            if (pa != null) {
                net.minecraft.resources.Identifier missing =
                        findIncompleteAdvancement(pa, profile.requiredDoneAdvancements(), isDone);
                if (missing != null) {
                    entry.parkedOnAdv = missing;
                    waitingForAdvancement.computeIfAbsent(missing, k -> new LinkedHashSet<>()).add(entry);
                    parkedCount++;
                    return true;
                }
            }

            activateEntry(entry);
            return true;
        }

        void onAdvancementCompleted(
                PlayerAdvancements pa,
                net.minecraft.resources.Identifier completedId,
                BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isDone
        ) {
            LinkedHashSet<ListenerEntry> waiting = waitingForAdvancement.remove(completedId);
            if (waiting == null || waiting.isEmpty()) return;
            for (ListenerEntry entry : waiting) {
                entry.parkedOnAdv = null;
                parkedCount--;
                net.minecraft.resources.Identifier nextMissing =
                        findIncompleteAdvancement(pa, entry.profile.requiredDoneAdvancements(), isDone);
                if (nextMissing != null) {
                    entry.parkedOnAdv = nextMissing;
                    waitingForAdvancement.computeIfAbsent(nextMissing, k -> new LinkedHashSet<>()).add(entry);
                    parkedCount++;
                } else {
                    activateEntry(entry);
                }
            }
        }

        private void activateEntry(ListenerEntry entry) {
            PredicateConstraintExtractor.GateSpec gate = entry.profile.gateSpec();
            if (gate != null) {
                GateGroup group = gateGroups.computeIfAbsent(
                        gate.groupKey(),
                        k -> new GateGroup(gate.groupKey(), gate.conditions(), gate.isRefChain())
                );
                entry.activeGateGroup = group;
                group.spatial.add(entry);
            } else {
                ungrouped.add(entry);
            }
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            ListenerEntry entry = entries.remove(listener);
            if (entry == null) return false;
            totalCount--;
            if (entry.parkedOnAdv != null) {
                LinkedHashSet<ListenerEntry> set = waitingForAdvancement.get(entry.parkedOnAdv);
                if (set != null) {
                    set.remove(entry);
                    if (set.isEmpty()) {
                        waitingForAdvancement.remove(entry.parkedOnAdv);
                    }
                }
                entry.parkedOnAdv = null;
                parkedCount--;
                return true;
            }
            if (entry.activeGateGroup != null) {
                GateGroup group = entry.activeGateGroup;
                group.spatial.remove(entry);
                if (group.spatial.size == 0) {
                    gateGroups.remove(group.groupKey);
                }
                entry.activeGateGroup = null;
            } else {
                ungrouped.remove(entry);
            }
            return true;
        }

        @Override public int totalCount() { return totalCount; }
        @Override public int parkedCount() { return parkedCount; }

        @Override
        public int gatedCount() {
            int gated = 0;
            for (GateGroup g : gateGroups.values()) {
                gated += g.spatial.size;
            }
            return gated;
        }

        @Override public int indexedCount() { return ungrouped.indexedCount(); }
        @Override public int wildcardCount() { return ungrouped.wildcardCount(); }

        @Override
        public int pendingTagCount() {
            int pending = ungrouped.pendingTagCount();
            for (GateGroup g : gateGroups.values()) {
                pending += g.spatial.pendingTagCount();
            }
            return pending;
        }

        @Override
        public void clear() {
            entries.clear();
            waitingForAdvancement.clear();
            gateGroups.clear();
            ungrouped.clear();
            totalCount = 0;
            parkedCount = 0;
            super.clear();
        }

        @Nullable
        private static net.minecraft.resources.Identifier findIncompleteAdvancement(
                PlayerAdvancements pa,
                List<net.minecraft.resources.Identifier> requiredAdvs,
                BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isDone
        ) {
            for (int i = 0, n = requiredAdvs.size(); i < n; i++) {
                net.minecraft.resources.Identifier id = requiredAdvs.get(i);
                if (!isDone.test(pa, id)) {
                    return id;
                }
            }
            return null;
        }
    }

    private static final class GateGroup {
        final Object groupKey;
        final List<LootItemCondition> gateConditions;
        final boolean isRefChain;
        final SpatialBucket spatial = new SpatialBucket();
        boolean nonDeterministic;

        GateGroup(Object groupKey, List<LootItemCondition> gateConditions, boolean isRefChain) {
            this.groupKey = groupKey;
            this.gateConditions = gateConditions;
            this.isRefChain = isRefChain;
        }

        boolean evaluateGate(LootContext ctx, TriggerEvalCache cache) {
            if (nonDeterministic) {
                return true;
            }
            if (isRefChain) {
                for (int i = 0, n = gateConditions.size(); i < n; i++) {
                    ConditionReference ref = (ConditionReference) gateConditions.get(i);
                    Boolean res = cache.tryEvalConditionReference(ref, ctx);
                    if (res == null) {
                        nonDeterministic = true;
                        return true;
                    }
                    if (!res) {
                        return false;
                    }
                }
                return true;
            } else {
                LootItemCondition cond = gateConditions.get(0);
                return cache.evalDeterministicGate(groupKey, cond, ctx);
            }
        }
    }

    private static final class SpatialBucket {
        final Map<ResourceKey<Level>, DimBucket> byDimension = new HashMap<>();
        final DimBucket wildcardDimension = new DimBucket();
        int size;

        void add(ListenerEntry entry) {
            size++;
            ResourceKey<Level> dim = entry.profile.requiredDimension();
            DimBucket db = (dim != null)
                    ? byDimension.computeIfAbsent(dim, k -> new DimBucket())
                    : wildcardDimension;
            entry.activeDimBucket = db;
            db.add(entry);
        }

        void remove(ListenerEntry entry) {
            size--;
            DimBucket db = entry.activeDimBucket;
            if (db != null) {
                db.remove(entry);
                if (db != wildcardDimension && db.size == 0) {
                    byDimension.remove(entry.profile.requiredDimension());
                }
                entry.activeDimBucket = null;
            }
        }

        void evaluate(
                ServerPlayer player,
                ServerLevel level,
                ResourceKey<Level> dimension,
                BlockPos pos,
                LootContext ctx,
                TriggerEvalCache cache,
                EvalAccumulator acc
        ) {
            DimBucket dimBucket = byDimension.get(dimension);
            if (dimBucket != null && dimBucket.size > 0) {
                dimBucket.evaluate(player, level, pos, ctx, cache, acc);
            }
            if (wildcardDimension.size > 0) {
                wildcardDimension.evaluate(player, level, pos, ctx, cache, acc);
            }
        }

        int indexedCount() {
            int c = 0;
            for (DimBucket db : byDimension.values()) {
                c += db.size;
            }
            c += wildcardDimension.byBiome.indexedCount() + wildcardDimension.structureListeners.size();
            c += wildcardDimension.fastRejectCount;
            return c;
        }

        int wildcardCount() {
            return wildcardDimension.otherListeners.size() - wildcardDimension.fastRejectCount;
        }

        int pendingTagCount() {
            int c = wildcardDimension.byBiome.pendingCount();
            for (DimBucket db : byDimension.values()) {
                c += db.byBiome.pendingCount();
            }
            return c;
        }

        void clear() {
            byDimension.clear();
            wildcardDimension.clear();
            size = 0;
        }
    }

    private static final class DimBucket {
        final HolderSetBucket<Biome, ListenerEntry> byBiome = HolderSetBucket.identityKeyed();
        final LinkedHashSet<ListenerEntry> structureListeners = new LinkedHashSet<>();
        final LinkedHashSet<ListenerEntry> otherListeners = new LinkedHashSet<>();

        int size;
        int fastRejectCount;

        void add(ListenerEntry entry) {
            size++;
            HolderSet<Biome> biomes = entry.profile.requiredBiomes();
            if (biomes != null) {
                var res = byBiome.add(entry, holderSetValues(biomes));
                if (res != HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    entry.inBiomeBucket = true;
                    return;
                }
            }
            if (entry.profile.requiresStructure()) {
                entry.inStructureBucket = true;
                structureListeners.add(entry);
                return;
            }
            addToOther(entry);
        }

        private void addToOther(ListenerEntry entry) {
            entry.inBiomeBucket = false;
            entry.inOtherBucket = true;
            otherListeners.add(entry);
            if (entry.profile.fastReject() != null) {
                fastRejectCount++;
            }
        }

        void remove(ListenerEntry entry) {
            size--;
            if (entry.inBiomeBucket) {
                byBiome.remove(entry);
                entry.inBiomeBucket = false;
            } else if (entry.inStructureBucket) {
                structureListeners.remove(entry);
                entry.inStructureBucket = false;
            } else if (entry.inOtherBucket) {
                otherListeners.remove(entry);
                if (entry.profile.fastReject() != null) {
                    fastRejectCount--;
                }
                entry.inOtherBucket = false;
            }
        }

        void clear() {
            byBiome.clear();
            structureListeners.clear();
            otherListeners.clear();
            size = 0;
            fastRejectCount = 0;
        }

        void evaluate(
                ServerPlayer player,
                ServerLevel level,
                BlockPos pos,
                LootContext ctx,
                TriggerEvalCache cache,
                EvalAccumulator acc
        ) {
            byBiome.tryResolvePending(this::addToOther);

            if (byBiome.hasIndexedKeys()) {
                if (cache.isLoaded(level, pos)) {
                    Holder<Biome> currentBiome = cache.getBiome(level, pos);
                    if (currentBiome.isBound()) {
                        LinkedHashSet<ListenerEntry> biomeMatches = byBiome.rawBucket(currentBiome.value());
                        if (biomeMatches != null) {
                            evalEntries(biomeMatches, player, ctx, acc);
                        }
                    }
                }
            }

            if (byBiome.pendingCount() > 0) {
                evalEntries(byBiome.rawPending(), player, ctx, acc);
            }

            if (!structureListeners.isEmpty()) {
                if (cache.isLoaded(level, pos) && cache.hasAnyStructureReference(level, pos)) {
                    evalEntries(structureListeners, player, ctx, acc);
                }
            }

            if (!otherListeners.isEmpty()) {
                evalEntries(otherListeners, player, ctx, acc);
            }
        }

        private static void evalEntries(
                LinkedHashSet<ListenerEntry> entries,
                ServerPlayer player,
                LootContext ctx,
                EvalAccumulator acc
        ) {
            for (ListenerEntry entry : entries) {
                PredicateConstraintExtractor.FastRejectEnvelope env = entry.profile.fastReject();
                if (env != null && !env.passes(player)) {
                    continue;
                }
                acc.evaluated++;
                Optional<ContextAwarePredicate> pred = entry.listener.trigger().player();
                if (pred.isEmpty() || pred.get().matches(ctx)) {
                    acc.recordMatch(entry.listener);
                }
            }
        }
    }
}
