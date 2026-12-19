package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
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
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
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
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiPredicate;

/**
 * Multi-tier inverted index for {@link PlayerTrigger} ({@code LOCATION}, {@code TICK},
 * {@code SLEPT_IN_BED}, {@code RAID_WIN}, {@code RAID_OMEN}, {@code AVOID_VIBRATION}).
 * <p>
 * Three strictly conservative, 100% bit-exact acceleration tiers:
 * <ol>
 *     <li><b>Tier 1 — Required-Advancement Parking</b>: Listeners whose {@code PlayerPredicate}
 *         requires one or more advancements to be {@code done == true} are parked under an
 *         incomplete prerequisite {@link Identifier} and woken in O(1) when
 *         {@code PlayerAdvancements.award} completes that advancement (eliminates 2,450/2,804
 *         BACAP {@code location} criteria at zero per-second cost!).</li>
 *     <li><b>Tier 2 — Shared Deterministic Gate Grouping</b>: Active listeners sharing
 *         {@link ConditionReference} chains or deterministic {@code ValueCheckCondition} gates
 *         (e.g. {@code vanilla-refresh}'s 86 biome tick criteria &amp; 43 wand tick criteria)
 *         evaluate their shared gate ONCE per trigger and skip the entire group in O(1) when false.</li>
 *     <li><b>Tier 3 — Spatial / Environmental Bucketing</b>: Buckets active listeners by
 *         required {@code dimension}, {@code biome} ({@link HolderSet}), {@code structure}
 *         (O(1) skip when the chunk has zero structure references), plus O(1) fast-reject envelopes
 *         for {@code position}, {@code gamemode}, {@code vehicle}, {@code passenger}, and {@code flags}.</li>
 * </ol>
 */
public final class PlayerTriggerIndex implements TriggerIndex<PlayerTrigger.TriggerInstance> {

    private final String name;
    private final BiPredicate<PlayerAdvancements, Identifier> isAdvancementDone;
    private final Map<PlayerAdvancements, PlayerBucket> perPlayer = new IdentityHashMap<>();

    public PlayerTriggerIndex(String name) {
        this(name, PlayerTriggerIndex::defaultIsAdvancementDone);
    }

    public PlayerTriggerIndex(String name, BiPredicate<PlayerAdvancements, Identifier> isAdvancementDone) {
        this.name = name;
        this.isAdvancementDone = isAdvancementDone;
    }

    @Override
    public String triggerName() {
        return name;
    }

    @Override
    public void addListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.computeIfAbsent(pa, k -> new PlayerBucket());
        bucket.add(pa, listener, isAdvancementDone);
    }

    @Override
    public void removeListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket != null) {
            bucket.remove(listener);
            if (bucket.totalCount == 0) {
                perPlayer.remove(pa);
            }
        }
    }

    @Override
    public void removeAllListeners(PlayerAdvancements pa) {
        perPlayer.remove(pa);
    }

    @Override
    public void onAdvancementCompleted(PlayerAdvancements pa, Identifier advancementId) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket != null) {
            bucket.onAdvancementCompleted(pa, advancementId, isAdvancementDone);
        }
    }

    public boolean dispatch(ServerPlayer player) {
        if (!TurboConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true;
        }

        if (bucket.parkedCount > 0) {
            TurboStats.recordParkedSkips(bucket.parkedCount);
        }

        // Fast short-circuit: all listeners are parked on incomplete advancements!
        if (bucket.parkedCount == bucket.totalCount) {
            TurboStats.recordTriggerDispatch(name, bucket.totalCount, 0);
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

            // 2. Evaluate Tier-2 GateGroups (skip entire subgroup in O(1) when shared gate fails!)
            if (!bucket.gateGroups.isEmpty()) {
                for (GateGroup group : bucket.gateGroups.values()) {
                    if (group.spatial.size == 0) continue;
                    if (!group.evaluateGate(playerContext, cache)) {
                        TurboStats.recordGateSkips(group.spatial.size);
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

        TurboStats.recordTriggerDispatch(name, bucket.totalCount, evaluatedCount);

        if (matched != null) {
            for (int i = 0, n = matched.size(); i < n; i++) {
                matched.get(i).run(pa);
            }
        }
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

    @Override
    public IndexCoverageSnapshot coverageSnapshot() {
        int total = 0;
        int parked = 0;
        int gated = 0;
        int spatialIndexed = 0;
        int wildcard = 0;
        int pending = 0;
        for (PlayerBucket b : perPlayer.values()) {
            total += b.totalCount;
            parked += b.parkedCount;
            for (GateGroup g : b.gateGroups.values()) {
                gated += g.spatial.size;
                pending += g.spatial.pendingTagCount();
            }
            spatialIndexed += b.ungrouped.indexedCount();
            wildcard += b.ungrouped.wildcardCount();
            pending += b.ungrouped.pendingTagCount();
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, spatialIndexed, parked, gated, wildcard, pending);
    }

    private static boolean defaultIsAdvancementDone(PlayerAdvancements pa, Identifier advId) {
        if (!(pa instanceof AccessorPlayerAdvancements acc)) {
            return true; // Conservative fallback
        }
        PlayerList playerList = acc.dpturbo$getPlayerList();
        if (playerList == null || playerList.getServer() == null) {
            return true;
        }
        AdvancementHolder holder = playerList.getServer().getAdvancements().get(advId);
        if (holder == null) {
            return false; // Matches Vanilla PlayerPredicate: missing advancement never matches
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
        Identifier parkedOnAdv;
        @Nullable
        GateGroup activeGateGroup;
        @Nullable
        DimBucket activeDimBucket;
        @Nullable
        List<Biome> boundBiomes;
        boolean inBiomeMap;
        boolean inPendingBiome;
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

    private static final class PlayerBucket {
        final Map<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>, ListenerEntry> entries =
                new HashMap<>();
        final Map<Identifier, LinkedHashSet<ListenerEntry>> waitingForAdvancement = new HashMap<>();
        final Map<Object, GateGroup> gateGroups = new HashMap<>();
        final SpatialBucket ungrouped = new SpatialBucket();

        int totalCount;
        int parkedCount;

        void add(
                PlayerAdvancements pa,
                CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener,
                BiPredicate<PlayerAdvancements, Identifier> isDone
        ) {
            if (entries.containsKey(listener)) return;
            Optional<ContextAwarePredicate> playerPred = listener.trigger().player();
            PredicateConstraintExtractor.PlayerPredicateProfile profile =
                    PredicateConstraintExtractor.analyzePlayerPredicate(playerPred.orElse(null));
            ListenerEntry entry = new ListenerEntry(listener, profile);
            entries.put(listener, entry);
            totalCount++;

            // Tier 1: check required completed advancements
            Identifier missing = findIncompleteAdvancement(pa, profile.requiredDoneAdvancements(), isDone);
            if (missing != null) {
                entry.parkedOnAdv = missing;
                waitingForAdvancement.computeIfAbsent(missing, k -> new LinkedHashSet<>()).add(entry);
                parkedCount++;
                return;
            }

            activateEntry(entry);
        }

        void onAdvancementCompleted(
                PlayerAdvancements pa,
                Identifier completedId,
                BiPredicate<PlayerAdvancements, Identifier> isDone
        ) {
            LinkedHashSet<ListenerEntry> waiting = waitingForAdvancement.remove(completedId);
            if (waiting == null || waiting.isEmpty()) return;
            for (ListenerEntry entry : waiting) {
                entry.parkedOnAdv = null;
                parkedCount--;
                Identifier nextMissing = findIncompleteAdvancement(pa, entry.profile.requiredDoneAdvancements(), isDone);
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

        void remove(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            ListenerEntry entry = entries.remove(listener);
            if (entry == null) return;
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
                return;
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
        }

        @Nullable
        private static Identifier findIncompleteAdvancement(
                PlayerAdvancements pa,
                List<Identifier> requiredAdvs,
                BiPredicate<PlayerAdvancements, Identifier> isDone
        ) {
            for (int i = 0, n = requiredAdvs.size(); i < n; i++) {
                Identifier id = requiredAdvs.get(i);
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
                return true; // Conservatively fall through so every listener evaluates independently
            }
            if (isRefChain) {
                for (int i = 0, n = gateConditions.size(); i < n; i++) {
                    ConditionReference ref = (ConditionReference) gateConditions.get(i);
                    Boolean res = cache.tryEvalConditionReference(ref, ctx);
                    if (res == null) {
                        // Target condition is non-deterministic or missing — disable group skipping permanently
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
        final DimBucket wildcardDimension = new DimBucket(false);
        int size;

        void add(ListenerEntry entry) {
            size++;
            ResourceKey<Level> dim = entry.profile.requiredDimension();
            DimBucket db = (dim != null)
                    ? byDimension.computeIfAbsent(dim, k -> new DimBucket(true))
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
                c += db.size; // All dimension-scoped listeners are dimension-indexed
            }
            c += wildcardDimension.biomeIndexedCount + wildcardDimension.structureListeners.size();
            c += wildcardDimension.fastRejectCount;
            return c;
        }

        int wildcardCount() {
            return wildcardDimension.otherListeners.size() - wildcardDimension.fastRejectCount;
        }

        int pendingTagCount() {
            int c = wildcardDimension.pendingBiomeTags.size();
            for (DimBucket db : byDimension.values()) {
                c += db.pendingBiomeTags.size();
            }
            return c;
        }
    }

    private static final class DimBucket {
        final boolean dimensionScoped;
        final Map<Biome, LinkedHashSet<ListenerEntry>> byBiome = new IdentityHashMap<>();
        final LinkedHashSet<ListenerEntry> pendingBiomeTags = new LinkedHashSet<>();
        final LinkedHashSet<ListenerEntry> structureListeners = new LinkedHashSet<>();
        final LinkedHashSet<ListenerEntry> otherListeners = new LinkedHashSet<>();

        int size;
        int biomeIndexedCount;
        int fastRejectCount;

        DimBucket(boolean dimensionScoped) {
            this.dimensionScoped = dimensionScoped;
        }

        void add(ListenerEntry entry) {
            size++;
            HolderSet<Biome> biomes = entry.profile.requiredBiomes();
            if (biomes != null) {
                if (isFullyBound(biomes)) {
                    bindBiomes(entry, biomes);
                } else {
                    entry.inPendingBiome = true;
                    pendingBiomeTags.add(entry);
                }
                return;
            }
            if (entry.profile.requiresStructure()) {
                entry.inStructureBucket = true;
                structureListeners.add(entry);
                return;
            }
            entry.inOtherBucket = true;
            otherListeners.add(entry);
            if (entry.profile.fastReject() != null) {
                fastRejectCount++;
            }
        }

        private static boolean isFullyBound(HolderSet<Biome> biomes) {
            if (!PredicateConstraintExtractor.isHolderSetBound(biomes)) return false;
            for (Holder<Biome> b : biomes) {
                if (!b.isBound()) return false;
            }
            return true;
        }

        private void bindBiomes(ListenerEntry entry, HolderSet<Biome> biomes) {
            entry.inBiomeMap = true;
            List<Biome> bound = new ArrayList<>(4);
            for (Holder<Biome> b : biomes) {
                Biome val = b.value();
                bound.add(val);
                byBiome.computeIfAbsent(val, k -> new LinkedHashSet<>()).add(entry);
            }
            entry.boundBiomes = bound;
            biomeIndexedCount++;
        }

        void tryResolvePendingBiomes() {
            if (pendingBiomeTags.isEmpty()) return;
            Iterator<ListenerEntry> it = pendingBiomeTags.iterator();
            while (it.hasNext()) {
                ListenerEntry entry = it.next();
                HolderSet<Biome> hs = entry.profile.requiredBiomes();
                if (hs == null) {
                    it.remove();
                    entry.inPendingBiome = false;
                    continue;
                }
                if (isFullyBound(hs)) {
                    it.remove();
                    entry.inPendingBiome = false;
                    bindBiomes(entry, hs);
                }
            }
        }

        void remove(ListenerEntry entry) {
            size--;
            if (entry.inBiomeMap) {
                biomeIndexedCount--;
                if (entry.boundBiomes != null) {
                    for (Biome b : entry.boundBiomes) {
                        LinkedHashSet<ListenerEntry> set = byBiome.get(b);
                        if (set != null) {
                            set.remove(entry);
                            if (set.isEmpty()) {
                                byBiome.remove(b);
                            }
                        }
                    }
                    entry.boundBiomes = null;
                }
                entry.inBiomeMap = false;
            } else if (entry.inPendingBiome) {
                pendingBiomeTags.remove(entry);
                entry.inPendingBiome = false;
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

        void evaluate(
                ServerPlayer player,
                ServerLevel level,
                BlockPos pos,
                LootContext ctx,
                TriggerEvalCache cache,
                EvalAccumulator acc
        ) {
            tryResolvePendingBiomes();

            if (!byBiome.isEmpty()) {
                if (cache.isLoaded(level, pos)) {
                    Holder<Biome> currentBiome = cache.getBiome(level, pos);
                    if (currentBiome.isBound()) {
                        LinkedHashSet<ListenerEntry> biomeMatches = byBiome.get(currentBiome.value());
                        if (biomeMatches != null) {
                            evalEntries(biomeMatches, player, ctx, acc);
                        }
                    }
                }
            }

            if (!pendingBiomeTags.isEmpty()) {
                evalEntries(pendingBiomeTags, player, ctx, acc);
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
