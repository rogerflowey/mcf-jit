package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import com.mcfjit.turbo.common.TurboStatsCollector;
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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.util.Arrays;
import java.util.BitSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiPredicate;

/**
 * Multi-tier server-shared inverted index for {@link PlayerTrigger} ({@code LOCATION}, {@code TICK},
 * {@code SLEPT_IN_BED}, {@code RAID_WIN}, {@code RAID_OMEN}, {@code AVOID_VIBRATION}),
 * combining Battle D3 (shared static predicate analysis &amp; inverted posting lists + lightweight
 * per-player {@link BitSet} active mask) with Battle D1 (zero-allocation per-tick dispatch,
 * lazy {@link LootContext}, pooled {@link TriggerEvalCache}, and zero-CAS ordinal stats).
 */
public final class PlayerTriggerIndex extends McTriggerIndex<PlayerTrigger.TriggerInstance> {

    private static final byte PLACE_BIOME = 1;
    private static final byte PLACE_STRUCTURE = 2;
    private static final byte PLACE_OTHER = 3;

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
        return new PlayerBucket(resolveSharedState(player, SharedState::new));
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

    @Override
    public void clear() {
        super.clear();
        clearAllSharedStates();
    }

    int staticAnalysisCount() {
        return totalStaticAnalysisCount();
    }

    int sharedActiveEntryCount() {
        return totalSharedActiveEntryCount();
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

        TurboStatsCollector stats = TurboStats.collectorFor(server);
        int parked = bucket.parkedCount;
        if (parked > 0) {
            stats.recordParkedSkips(parked);
        }

        // Fast short-circuit: all listeners are parked on incomplete advancements
        if (parked == bucket.totalCount) {
            stats.recordTriggerDispatch(statsSlot(), triggerName(), bucket.totalCount, 0);
            return true;
        }

        SharedState shared = bucket.shared;
        BitSet active = bucket.activeCriteria;
        boolean checkBiomeHints = bucket.activeBiomeHintCount > 0;
        // Fast zero-ThreadLocal path for trivial triggers (e.g. TICK) with no gate groups,
        // biome/structure hints, or player predicates.
        if (bucket.activeGateGroupHighId < 0
                && !checkBiomeHints
                && bucket.activePlayerPredCount == 0
                && shared.ungrouped.size > 0
                && shared.ungrouped.byDimension.isEmpty()
                //? if >=1.20.5 {
                && shared.ungrouped.wildcardDimension.byBiome.isEmpty()
                //? } else {
                //&& shared.ungrouped.wildcardDimension.byBiomeKey.isEmpty()
                //? }
                && shared.ungrouped.wildcardDimension.structureListeners.isEmpty()) {
            DenseIdList list = shared.ungrouped.wildcardDimension.otherListeners;
            int[] ids = list.rawArray();
            Object[] metas = shared.registry.rawMetadata();
            int evaluatedCount = 0;
            List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> matched = null;
            for (int i = 0, n = ids.length; i < n; i++) {
                int id = ids[i];
                if (!active.get(id)) continue;
                StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                if (sc == null) continue;
                PredicateConstraintExtractor.FastRejectEnvelope env = sc.profile.fastReject();
                if (env != null && !env.passes(player)) continue;
                evaluatedCount++;
                if (matched == null) matched = new java.util.ArrayList<>(2);
                matched.add(sc.listener);
            }
            stats.recordTriggerDispatch(statsSlot(), triggerName(), bucket.totalCount, evaluatedCount);
            if (matched != null) {
                for (int i = 0, n = matched.size(); i < n; i++) {
                    matched.get(i).run(pa);
                }
            }
            return true;
        }

        //? if >=1.21.5 {
        ServerLevel level = player.level();
        //? } else {
        //ServerLevel level = player.serverLevel();
        //? }
        ResourceKey<Level> dimension = level.dimension();
        BlockPos playerBlockPos = player.blockPosition();
        if (playerBlockPos == null) {
            playerBlockPos = BlockPos.containing(player.getX(), player.getY(), player.getZ());
        }

        // Open pooled depth-0 TriggerEvalCache with LAZY LootContext (constructed only if needed!)
        TriggerEvalCache prevCache = TriggerEvalCache.open(level, null);
        List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> matched = null;
        int evaluatedCount = 0;

        try {
            TriggerEvalCache cache = TriggerEvalCache.current();
            assert cache != null;

            // 1. Evaluate ungrouped active listeners in the shared top-level SpatialBucket
            if (bucket.activeUngroupedCount > 0 && shared.ungrouped.size > 0) {
                evaluateSpatial(shared, shared.ungrouped, active, checkBiomeHints, player, level, dimension, playerBlockPos, cache);
            }

            // 2. Evaluate Tier-2 GateGroups (skip entire subgroup in O(1) when player has 0 active or gate fails)
            int maxGroupId = bucket.activeGateGroupHighId;
            int[] groupCounts = bucket.activeGateGroupCounts;
            if (maxGroupId >= 0 && groupCounts != null) {
                SharedGateGroup[] groups = shared.gateGroups;
                int limit = Math.min(maxGroupId, groups.length - 1);
                for (int gid = 0; gid <= limit; gid++) {
                    int activeInGroup = groupCounts[gid];
                    if (activeInGroup <= 0) continue;
                    SharedGateGroup group = (SharedGateGroup) SharedState.GATE_GROUP_ARRAY_VH.getAcquire(groups, gid);
                    if (group == null || group.spatial.size == 0) continue;
                    LootContext ctx = ensureLootContext(player, cache);
                    if (!group.evaluateGate(ctx, cache)) {
                        stats.recordGateSkips(activeInGroup);
                        continue;
                    }
                    evaluateSpatial(shared, group.spatial, active, checkBiomeHints, player, level, dimension, playerBlockPos, cache);
                }
            }

            evaluatedCount = cache.scratchEvaluated;
            matched = cache.takeScratchMatched();
        } finally {
            TriggerEvalCache.close(prevCache);
        }

        stats.recordTriggerDispatch(statsSlot(), triggerName(), bucket.totalCount, evaluatedCount);
        if (matched != null) {
            for (int i = 0, n = matched.size(); i < n; i++) {
                matched.get(i).run(pa);
            }
        }
        return true;
    }

    private void evaluateSpatial(
            SharedState shared,
            SharedSpatialBucket spatial,
            BitSet active,
            boolean checkBiomeHints,
            ServerPlayer player,
            ServerLevel level,
            ResourceKey<Level> dimension,
            BlockPos pos,
            TriggerEvalCache cache
    ) {
        SharedDimBucket dimBucket = spatial.byDimension.get(dimension);
        if (dimBucket != null && dimBucket.size > 0) {
            evaluateDimBucket(shared, dimBucket, active, checkBiomeHints, player, level, pos, cache);
        }
        if (spatial.wildcardDimension.size > 0) {
            evaluateDimBucket(shared, spatial.wildcardDimension, active, checkBiomeHints, player, level, pos, cache);
        }
    }

    private void evaluateDimBucket(
            SharedState shared,
            SharedDimBucket dimBucket,
            BitSet active,
            boolean checkBiomeHints,
            ServerPlayer player,
            ServerLevel level,
            BlockPos pos,
            TriggerEvalCache cache
    ) {
        //? if >=1.20.5 {
        if (dimBucket.byBiome.hasPending()) {
            shared.tryResolvePending(dimBucket);
        }

        if (checkBiomeHints && dimBucket.byBiome.hasIndexedKeys()) {
            if (cache.isLoaded(level, pos)) {
                Holder<Biome> currentBiome = cache.getBiome(level, pos);
                if (currentBiome.isBound()) {
                    DenseIdList biomeMatches = dimBucket.byBiome.rawBucket(currentBiome.value());
                    if (biomeMatches != null && !biomeMatches.isEmpty()) {
                        evalIdList(shared, biomeMatches, active, player, cache);
                    }
                }
            }
        }

        if (dimBucket.byBiome.hasPending()) {
            evalIdList(shared, dimBucket.byBiome.rawPending(), active, player, cache);
        }
        //? } else {
        //if (checkBiomeHints && !dimBucket.byBiomeKey.isEmpty()) {
        //    if (cache.isLoaded(level, pos)) {
        //        Holder<Biome> currentBiome = cache.getBiome(level, pos);
        //        Optional<ResourceKey<Biome>> biomeKeyOpt = currentBiome.unwrapKey();
        //        if (biomeKeyOpt.isPresent()) {
        //            DenseIdList biomeMatches = dimBucket.byBiomeKey.get(biomeKeyOpt.get());
        //            if (biomeMatches != null && !biomeMatches.isEmpty()) {
        //                evalIdList(shared, biomeMatches, active, player, cache);
        //            }
        //        }
        //    }
        //}
        //? }

        if (!dimBucket.structureListeners.isEmpty() && hasAnyActive(dimBucket.structureListeners, active)) {
            if (cache.isLoaded(level, pos) && cache.hasAnyStructureReference(level, pos)) {
                evalIdList(shared, dimBucket.structureListeners, active, player, cache);
            }
        }

        if (!dimBucket.otherListeners.isEmpty()) {
            evalIdList(shared, dimBucket.otherListeners, active, player, cache);
        }
    }

    private void evalIdList(
            SharedState shared,
            DenseIdList list,
            BitSet active,
            ServerPlayer player,
            TriggerEvalCache cache
    ) {
        int[] ids = list.rawArray();
        int n = ids.length;
        Object[] metas = shared.registry.rawMetadata();
        for (int i = 0; i < n; i++) {
            int id = ids[i];
            if (!active.get(id)) continue;
            StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
            if (sc == null) continue;
            PredicateConstraintExtractor.FastRejectEnvelope env = sc.profile.fastReject();
            if (env != null && !env.passes(player)) {
                continue;
            }
            cache.scratchEvaluated++;
            if (!sc.hasPlayerPredicate) {
                cache.addScratchMatch(sc.listener);
            } else {
                LootContext ctx = ensureLootContext(player, cache);
                Optional<ContextAwarePredicate> pred = sc.listener.trigger().player();
                if (pred.isEmpty() || pred.get().matches(ctx)) {
                    cache.addScratchMatch(sc.listener);
                }
            }
        }
    }

    private static boolean hasAnyActive(DenseIdList list, BitSet active) {
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            if (active.get(ids[i])) {
                return true;
            }
        }
        return false;
    }

    private static LootContext ensureLootContext(ServerPlayer player, TriggerEvalCache cache) {
        LootContext ctx = cache.lootContext();
        if (ctx == null) {
            ctx = EntityPredicate.createContext(player, player);
            cache.setLootContext(ctx);
        }
        return ctx;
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

    private static final class StaticCriterion {
        int id;
        final CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener;
        final PredicateConstraintExtractor.PlayerPredicateProfile profile;
        final boolean hasPlayerPredicate;
        final boolean hasFastReject;
        final boolean hasBiomeConstraint;
        int gateGroupId = -1;
        @Nullable
        SharedSpatialBucket spatialBucket;
        @Nullable
        SharedDimBucket dimBucket;
        byte placement;

        StaticCriterion(
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener,
                PredicateConstraintExtractor.PlayerPredicateProfile profile
        ) {
            this.listener = listener;
            this.profile = profile;
            this.hasPlayerPredicate = listener.trigger().player().isPresent();
            this.hasFastReject = profile.fastReject() != null;
            //? if >=1.20.5 {
            this.hasBiomeConstraint = profile.requiredBiomes() != null;
            //? } else {
            //this.hasBiomeConstraint = profile.requiredBiome() != null;
            //? }
        }
    }

    private static final class SharedState implements ServerSharedState {
        static final VarHandle GATE_GROUP_ARRAY_VH =
                MethodHandles.arrayElementVarHandle(SharedGateGroup[].class);

        final SharedCriterionRegistry<
                CriterionKey<PlayerTrigger.TriggerInstance>,
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>,
                StaticCriterion> registry = new SharedCriterionRegistry<>();
        final SharedSpatialBucket ungrouped = new SharedSpatialBucket();
        final Map<Object, SharedGateGroup> gateGroupsByKey = new HashMap<>();
        volatile SharedGateGroup[] gateGroups = new SharedGateGroup[8];
        int nextGateGroupId;
        int[] freeGateGroupIds = new int[8];
        int freeGateGroupCount;

        @Override
        public int staticAnalysisCount() {
            return registry.staticAnalysisCount();
        }

        @Override
        public int sharedActiveEntryCount() {
            return registry.activeEntryCount();
        }

        @Override
        public synchronized void clear() {
            registry.clear();
            resetEmpty();
        }

        synchronized int lookupId(CriterionKey<PlayerTrigger.TriggerInstance> key) {
            return registry.lookupId(key);
        }

        synchronized int acquire(
                CriterionKey<PlayerTrigger.TriggerInstance> key,
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener
        ) {
            return registry.acquire(key, listener, this::analyzeStatic, this::indexStatic);
        }

        synchronized void release(int id) {
            registry.release(id, this::evictStatic, this::resetEmpty);
        }

        synchronized void tryResolvePending(SharedDimBucket db) {
            //? if >=1.20.5 {
            if (!db.byBiome.hasPending()) return;
            db.byBiome.tryResolvePending(id -> {
                StaticCriterion sc = registry.metadata(id);
                if (sc != null) {
                    db.fallbackPendingToOther(sc);
                }
            });
            //? }
        }

        @Nullable
        StaticCriterion meta(int id) {
            return registry.metadata(id);
        }

        private StaticCriterion analyzeStatic(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            PredicateConstraintExtractor.PlayerPredicateProfile profile =
                    PredicateConstraintExtractor.analyzePlayerPredicate(listener.trigger().player().orElse(null));
            return new StaticCriterion(listener, profile);
        }

        private void indexStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            sc.id = id;
            PredicateConstraintExtractor.GateSpec gate = sc.profile.gateSpec();
            if (gate != null) {
                SharedGateGroup group = gateGroupsByKey.get(gate.groupKey());
                if (group == null) {
                    int gid = (freeGateGroupCount > 0) ? freeGateGroupIds[--freeGateGroupCount] : nextGateGroupId++;
                    if (gid >= gateGroups.length) {
                        gateGroups = Arrays.copyOf(gateGroups, Math.max(gid + 1, gateGroups.length << 1));
                    }
                    group = new SharedGateGroup(gid, gate.groupKey(), gate.conditions(), gate.isRefChain());
                    GATE_GROUP_ARRAY_VH.setRelease(gateGroups, gid, group);
                    gateGroupsByKey.put(gate.groupKey(), group);
                }
                group.refCount++;
                sc.gateGroupId = group.groupId;
                sc.spatialBucket = group.spatial;
                group.spatial.add(sc);
            } else {
                sc.gateGroupId = -1;
                sc.spatialBucket = ungrouped;
                ungrouped.add(sc);
            }
        }

        private void evictStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.spatialBucket != null) {
                sc.spatialBucket.remove(sc);
                sc.spatialBucket = null;
            }
            if (sc.gateGroupId >= 0 && sc.gateGroupId < gateGroups.length) {
                SharedGateGroup group = gateGroups[sc.gateGroupId];
                if (group != null && --group.refCount <= 0) {
                    gateGroupsByKey.remove(group.groupKey);
                    GATE_GROUP_ARRAY_VH.setRelease(gateGroups, group.groupId, null);
                    if (freeGateGroupCount == freeGateGroupIds.length) {
                        freeGateGroupIds = Arrays.copyOf(freeGateGroupIds, freeGateGroupIds.length << 1);
                    }
                    freeGateGroupIds[freeGateGroupCount++] = group.groupId;
                }
                sc.gateGroupId = -1;
            }
        }

        private void resetEmpty() {
            ungrouped.clear();
            gateGroupsByKey.clear();
            Arrays.fill(gateGroups, null);
            nextGateGroupId = 0;
            freeGateGroupCount = 0;
        }
    }

    private static final class SharedGateGroup {
        final int groupId;
        final Object groupKey;
        final List<LootItemCondition> gateConditions;
        final boolean isRefChain;
        final SharedSpatialBucket spatial = new SharedSpatialBucket();
        int refCount;

        SharedGateGroup(int groupId, Object groupKey, List<LootItemCondition> gateConditions, boolean isRefChain) {
            this.groupId = groupId;
            this.groupKey = groupKey;
            this.gateConditions = gateConditions;
            this.isRefChain = isRefChain;
        }

        boolean evaluateGate(LootContext ctx, TriggerEvalCache cache) {
            if (isRefChain) {
                for (int i = 0, n = gateConditions.size(); i < n; i++) {
                    ConditionReference ref = (ConditionReference) gateConditions.get(i);
                    Boolean res = cache.tryEvalConditionReference(ref, ctx);
                    if (res == null) {
                        // Non-deterministic or missing ref: cannot safely skip subgroup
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

    private static final class SharedSpatialBucket {
        final Map<ResourceKey<Level>, SharedDimBucket> byDimension = new ConcurrentHashMap<>();
        final SharedDimBucket wildcardDimension = new SharedDimBucket();
        volatile int size;

        void add(StaticCriterion sc) {
            size++;
            ResourceKey<Level> dim = sc.profile.requiredDimension();
            SharedDimBucket db = (dim != null)
                    ? byDimension.computeIfAbsent(dim, k -> new SharedDimBucket())
                    : wildcardDimension;
            sc.dimBucket = db;
            db.add(sc);
        }

        void remove(StaticCriterion sc) {
            size--;
            SharedDimBucket db = sc.dimBucket;
            if (db != null) {
                db.remove(sc);
                if (db != wildcardDimension && db.size == 0) {
                    byDimension.remove(sc.profile.requiredDimension());
                }
                sc.dimBucket = null;
            }
        }

        void clear() {
            byDimension.clear();
            wildcardDimension.clear();
            size = 0;
        }
    }

    private static final class SharedDimBucket {
        //? if >=1.20.5 {
        final SharedHolderSetIndex<Biome> byBiome = SharedHolderSetIndex.identityKeyed();
        //? } else {
        //final Map<ResourceKey<Biome>, DenseIdList> byBiomeKey = new ConcurrentHashMap<>();
        //? }
        final DenseIdList structureListeners = new DenseIdList();
        final DenseIdList otherListeners = new DenseIdList();
        volatile int size;
        int fastRejectCount;

        void add(StaticCriterion sc) {
            size++;
            //? if >=1.20.5 {
            HolderSet<Biome> biomes = sc.profile.requiredBiomes();
            if (biomes != null) {
                var res = byBiome.add(sc.id, holderSetValues(biomes));
                if (res != HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.placement = PLACE_BIOME;
                    return;
                }
            }
            //? } else {
            //ResourceKey<Biome> biome = sc.profile.requiredBiome();
            //if (biome != null) {
            //    byBiomeKey.computeIfAbsent(biome, k -> new DenseIdList()).addUnchecked(sc.id);
            //    sc.placement = PLACE_BIOME;
            //    return;
            //}
            //? }
            if (sc.profile.requiresStructure()) {
                sc.placement = PLACE_STRUCTURE;
                structureListeners.addUnchecked(sc.id);
                return;
            }
            addToOther(sc);
        }

        void fallbackPendingToOther(StaticCriterion sc) {
            addToOther(sc);
        }

        private void addToOther(StaticCriterion sc) {
            sc.placement = PLACE_OTHER;
            otherListeners.addUnchecked(sc.id);
            if (sc.hasFastReject) {
                fastRejectCount++;
            }
        }

        void remove(StaticCriterion sc) {
            size--;
            if (sc.placement == PLACE_BIOME) {
                //? if >=1.20.5 {
                byBiome.remove(sc.id);
                //? } else {
                //ResourceKey<Biome> biome = sc.profile.requiredBiome();
                //if (biome != null) {
                //    DenseIdList list = byBiomeKey.get(biome);
                //    if (list != null) {
                //        list.remove(sc.id);
                //        if (list.isEmpty()) {
                //            byBiomeKey.remove(biome);
                //        }
                //    }
                //}
                //? }
            } else if (sc.placement == PLACE_STRUCTURE) {
                structureListeners.remove(sc.id);
            } else if (sc.placement == PLACE_OTHER) {
                otherListeners.remove(sc.id);
                if (sc.hasFastReject) {
                    fastRejectCount--;
                }
            }
            sc.placement = 0;
        }

        void clear() {
            //? if >=1.20.5 {
            byBiome.clear();
            //? } else {
            //byBiomeKey.clear();
            //? }
            structureListeners.clear();
            otherListeners.clear();
            size = 0;
            fastRejectCount = 0;
        }
    }

    /**
     * Lightweight per-player active mask over {@link SharedState} (~1 KB for 8,000 criteria).
     */
    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> {

        private final SharedState shared;
        final BitSet allCriteria = new BitSet();
        final BitSet activeCriteria = new BitSet();
        @Nullable
        Map<net.minecraft.resources.Identifier, DenseIdList> waitingForAdvancement;
        @Nullable
        int[] activeGateGroupCounts;
        int activeGateGroupHighId = -1;

        int totalCount;
        int parkedCount;
        int activeUngroupedCount;
        int activeBiomeHintCount;
        int activePlayerPredCount;

        PlayerBucket(SharedState shared) {
            this.shared = shared;
        }

        @Override
        public boolean add(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            return addWithOwner(null, listener, (p, id) -> true);
        }

        boolean addWithOwner(
                @Nullable PlayerAdvancements pa,
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener,
                BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isDone
        ) {
            CriterionKey<PlayerTrigger.TriggerInstance> key = new CriterionKey<>(listener);
            int existingId = shared.lookupId(key);
            if (existingId >= 0 && allCriteria.get(existingId)) {
                return false;
            }
            int id = shared.acquire(key, listener);
            StaticCriterion sc = shared.meta(id);
            allCriteria.set(id);
            totalCount++;

            if (pa != null && sc != null) {
                net.minecraft.resources.Identifier missing =
                        findIncompleteAdvancement(pa, sc.profile.requiredDoneAdvancements(), isDone);
                if (missing != null) {
                    park(id, missing);
                    return true;
                }
            }

            if (sc != null) {
                activate(id, sc);
            }
            return true;
        }

        private void park(int id, net.minecraft.resources.Identifier missingAdv) {
            if (waitingForAdvancement == null) {
                waitingForAdvancement = new HashMap<>(4);
            }
            waitingForAdvancement.computeIfAbsent(missingAdv, k -> new DenseIdList()).addUnchecked(id);
            parkedCount++;
        }

        private void activate(int id, StaticCriterion sc) {
            activeCriteria.set(id);
            if (sc.hasBiomeConstraint) {
                activeBiomeHintCount++;
            }
            if (sc.hasPlayerPredicate) {
                activePlayerPredCount++;
            }
            int gid = sc.gateGroupId;
            if (gid >= 0) {
                if (activeGateGroupCounts == null) {
                    activeGateGroupCounts = new int[Math.max(8, gid + 1)];
                } else if (gid >= activeGateGroupCounts.length) {
                    activeGateGroupCounts = Arrays.copyOf(activeGateGroupCounts, Math.max(gid + 1, activeGateGroupCounts.length << 1));
                }
                activeGateGroupCounts[gid]++;
                if (gid > activeGateGroupHighId) {
                    activeGateGroupHighId = gid;
                }
            } else {
                activeUngroupedCount++;
            }
        }

        private void deactivate(int id, @Nullable StaticCriterion sc) {
            activeCriteria.clear(id);
            if (sc == null) return;
            if (sc.hasBiomeConstraint) {
                activeBiomeHintCount--;
            }
            if (sc.hasPlayerPredicate) {
                activePlayerPredCount--;
            }
            int gid = sc.gateGroupId;
            if (gid >= 0) {
                if (activeGateGroupCounts != null && gid < activeGateGroupCounts.length) {
                    activeGateGroupCounts[gid]--;
                }
            } else {
                activeUngroupedCount--;
            }
        }

        void onAdvancementCompleted(
                PlayerAdvancements pa,
                net.minecraft.resources.Identifier completedId,
                BiPredicate<PlayerAdvancements, net.minecraft.resources.Identifier> isDone
        ) {
            if (waitingForAdvancement == null) return;
            DenseIdList waiting = waitingForAdvancement.remove(completedId);
            if (waiting == null || waiting.isEmpty()) return;
            int[] ids = waiting.rawArray();
            int n = waiting.size();
            for (int i = 0; i < n; i++) {
                int id = ids[i];
                if (!allCriteria.get(id) || activeCriteria.get(id)) continue;
                parkedCount--;
                StaticCriterion sc = shared.meta(id);
                if (sc == null) continue;
                net.minecraft.resources.Identifier nextMissing =
                        findIncompleteAdvancement(pa, sc.profile.requiredDoneAdvancements(), isDone);
                if (nextMissing != null) {
                    park(id, nextMissing);
                } else {
                    activate(id, sc);
                }
            }
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            int id = shared.lookupId(new CriterionKey<>(listener));
            if (id < 0 || !allCriteria.get(id)) {
                return false;
            }
            StaticCriterion sc = shared.meta(id);
            allCriteria.clear(id);
            totalCount--;
            if (activeCriteria.get(id)) {
                deactivate(id, sc);
            } else {
                parkedCount--;
                if (waitingForAdvancement != null && sc != null) {
                    List<net.minecraft.resources.Identifier> reqs = sc.profile.requiredDoneAdvancements();
                    for (int i = 0, n = reqs.size(); i < n; i++) {
                        net.minecraft.resources.Identifier req = reqs.get(i);
                        DenseIdList list = waitingForAdvancement.get(req);
                        if (list != null && list.remove(id)) {
                            if (list.isEmpty()) {
                                waitingForAdvancement.remove(req);
                            }
                            break;
                        }
                    }
                }
            }
            shared.release(id);
            return true;
        }

        @Override public int totalCount() { return totalCount; }
        @Override public int parkedCount() { return parkedCount; }

        @Override
        public int gatedCount() {
            int gated = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc != null && sc.gateGroupId >= 0) {
                    gated++;
                }
            }
            return gated;
        }

        @Override
        public int indexedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc == null || sc.gateGroupId >= 0) continue;
                if (sc.profile.requiredDimension() != null) {
                    c++;
                } else if (sc.placement == PLACE_BIOME) {
                    //? if >=1.20.5 {
                    if (sc.dimBucket != null && !sc.dimBucket.byBiome.isPending(id)) {
                        c++;
                    }
                    //? } else {
                    //c++;
                    //? }
                } else if (sc.placement == PLACE_STRUCTURE) {
                    c++;
                } else if (sc.placement == PLACE_OTHER && sc.hasFastReject) {
                    c++;
                }
            }
            return c;
        }

        @Override
        public int wildcardCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc == null || sc.gateGroupId >= 0) continue;
                if (sc.profile.requiredDimension() == null
                        && sc.placement == PLACE_OTHER
                        && !sc.hasFastReject) {
                    c++;
                }
            }
            return c;
        }

        @Override
        public int pendingTagCount() {
            //? if >=1.20.5 {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc != null && sc.placement == PLACE_BIOME && sc.dimBucket != null && sc.dimBucket.byBiome.isPending(id)) {
                    c++;
                }
            }
            return c;
            //? } else {
            //return 0;
            //? }
        }

        @Override
        public void clear() {
            for (int id = allCriteria.nextSetBit(0); id >= 0; id = allCriteria.nextSetBit(id + 1)) {
                shared.release(id);
            }
            allCriteria.clear();
            activeCriteria.clear();
            if (waitingForAdvancement != null) {
                waitingForAdvancement.clear();
                waitingForAdvancement = null;
            }
            if (activeGateGroupCounts != null) {
                Arrays.fill(activeGateGroupCounts, 0);
            }
            activeGateGroupHighId = -1;
            totalCount = 0;
            parkedCount = 0;
            activeUngroupedCount = 0;
            activeBiomeHintCount = 0;
            activePlayerPredCount = 0;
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
}
