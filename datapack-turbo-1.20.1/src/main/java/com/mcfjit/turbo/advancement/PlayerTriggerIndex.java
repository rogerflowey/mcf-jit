package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorAbstractCriterionTriggerInstance;
import com.mcfjit.turbo.mixin.AccessorPlayerAdvancements;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.PlayerTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Three-tier inverted index for MC 1.20.1 {@link PlayerTrigger} ({@code LOCATION}, {@code TICK},
 * {@code SLEPT_IN_BED}, {@code RAID_WIN}, {@code BAD_OMEN}, {@code AVOID_VIBRATION}):
 * <ol>
 *   <li><b>Tier 1 — Prerequisite Advancement Parking &amp; Wakeup</b>: listeners gated on
 *       {@code player.advancements.<id> = true/false} are parked in a zero-cost map keyed by
 *       prerequisite {@link ResourceLocation} whenever the player does not currently satisfy the
 *       prerequisite, and woken in O(1) inside {@code PlayerAdvancements.award/revoke}!</li>
 *   <li><b>Tier 2 — Shared Deterministic Gate Grouping</b>: listeners sharing a deterministic
 *       {@code minecraft:reference} condition (classic {@code TICK} datapack pattern) are grouped
 *       under their shared predicate ID and skipped as a single O(1) block when the gate fails!</li>
 *   <li><b>Tier 3 — Dimension / Biome / Structure / Y-Bounds / GameMode Fast Reject + Per-Tick
 *       Location Cache</b>: partitions active listeners by {@code ResourceKey<Level>} and fast-rejects
 *       impossible Y-ranges, game modes, biomes, and structures using {@link TriggerEvalCache} before
 *       ever allocating a {@link LootContext}.</li>
 * </ol>
 */
public final class PlayerTriggerIndex implements TriggerIndex<PlayerTrigger.TriggerInstance> {

    private static final class Entry {
        final CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener;
        final ContextAwarePredicate playerPred;
        final PredicateConstraintExtractor.PlayerFastConstraints constraints;
        @Nullable ResourceLocation parkedOnAdv;
        boolean parkedExpectDone;
        @Nullable ResourceLocation activeGateRef;
        boolean activeInList;

        Entry(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener,
              ContextAwarePredicate playerPred,
              PredicateConstraintExtractor.PlayerFastConstraints constraints) {
            this.listener = listener;
            this.playerPred = playerPred;
            this.constraints = constraints;
        }
    }

    private static final class PlayerState {
        final Map<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>, Entry> all = new HashMap<>();
        // Active (unparked) partitioned by dimension (null key = any dimension)
        final Map<ResourceKey<Level>, List<Entry>> activeByDim = new IdentityHashMap<>();
        final List<Entry> activeAnyDim = new ArrayList<>();
        // Tier-2 shared gate buckets (active, non-parked, keyed by shared ConditionReference id)
        final Map<ResourceLocation, List<Entry>> activeByGate = new HashMap<>();
        // Tier-1 parked listeners keyed by blocking prerequisite advancement ID
        final Map<ResourceLocation, List<Entry>> parkedByAdv = new HashMap<>();
        int parkedCount = 0;

        void add(PlayerAdvancements pa, CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            if (all.containsKey(listener)) return;
            ContextAwarePredicate pred = ((AccessorAbstractCriterionTriggerInstance) (Object) listener.getTriggerInstance())
                    .dpturbo$getPlayerPredicate();
            PredicateConstraintExtractor.PlayerFastConstraints c = PredicateConstraintExtractor.extractPlayerConstraints(pred);
            Entry e = new Entry(listener, pred, c);
            all.put(listener, e);
            placeEntry(pa, e);
        }

        void remove(CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
            Entry e = all.remove(listener);
            if (e == null) return;
            detachEntry(e);
        }

        private void placeEntry(PlayerAdvancements pa, Entry e) {
            // Tier 1: check prerequisite advancements for parking
            if (!e.constraints.requiredAdvancements().isEmpty()) {
                for (Map.Entry<ResourceLocation, Boolean> req : e.constraints.requiredAdvancements().entrySet()) {
                    boolean curDone = isAdvancementDone(pa, req.getKey());
                    if (curDone != req.getValue()) {
                        e.parkedOnAdv = req.getKey();
                        e.parkedExpectDone = req.getValue();
                        parkedByAdv.computeIfAbsent(req.getKey(), k -> new ArrayList<>(4)).add(e);
                        parkedCount++;
                        return;
                    }
                }
            }
            // Tier 2: shared ConditionReference gate grouping
            ResourceLocation gateRef = e.constraints.sharedConditionRef();
            if (gateRef != null) {
                e.activeGateRef = gateRef;
                activeByGate.computeIfAbsent(gateRef, k -> new ArrayList<>(4)).add(e);
                return;
            }
            // Tier 3: dimension-partitioned active list
            e.activeInList = true;
            ResourceKey<Level> dim = e.constraints.dimension();
            if (dim != null) {
                activeByDim.computeIfAbsent(dim, k -> new ArrayList<>(4)).add(e);
            } else {
                activeAnyDim.add(e);
            }
        }

        private void detachEntry(Entry e) {
            if (e.parkedOnAdv != null) {
                List<Entry> list = parkedByAdv.get(e.parkedOnAdv);
                if (list != null) {
                    list.remove(e);
                    if (list.isEmpty()) parkedByAdv.remove(e.parkedOnAdv);
                }
                e.parkedOnAdv = null;
                parkedCount--;
                return;
            }
            if (e.activeGateRef != null) {
                List<Entry> list = activeByGate.get(e.activeGateRef);
                if (list != null) {
                    list.remove(e);
                    if (list.isEmpty()) activeByGate.remove(e.activeGateRef);
                }
                e.activeGateRef = null;
                return;
            }
            if (e.activeInList) {
                e.activeInList = false;
                ResourceKey<Level> dim = e.constraints.dimension();
                if (dim != null) {
                    List<Entry> list = activeByDim.get(dim);
                    if (list != null) {
                        list.remove(e);
                        if (list.isEmpty()) activeByDim.remove(dim);
                    }
                } else {
                    activeAnyDim.remove(e);
                }
            }
        }

        void onAdvancementStateChanged(PlayerAdvancements pa, ResourceLocation advId, boolean done) {
            // 1. Wake up any listeners parked on advId whose expectation is now satisfied
            List<Entry> parked = parkedByAdv.get(advId);
            if (parked != null && !parked.isEmpty()) {
                List<Entry> toMove = null;
                for (int i = 0; i < parked.size(); i++) {
                    Entry e = parked.get(i);
                    if (e.parkedExpectDone == done) {
                        if (toMove == null) toMove = new ArrayList<>(4);
                        toMove.add(e);
                    }
                }
                if (toMove != null) {
                    for (int i = 0; i < toMove.size(); i++) {
                        Entry e = toMove.get(i);
                        detachEntry(e);
                        placeEntry(pa, e);
                    }
                }
            }
            // 2. If an advancement was revoked or granted such that an active listener now fails a prerequisite,
            // re-park it safely so revoked prerequisites stay 100% consistent.
            List<Entry> toRepark = null;
            for (Entry e : all.values()) {
                if (e.parkedOnAdv == null) {
                    Boolean req = e.constraints.requiredAdvancements().get(advId);
                    if (req != null && req != done) {
                        if (toRepark == null) toRepark = new ArrayList<>(4);
                        toRepark.add(e);
                    }
                }
            }
            if (toRepark != null) {
                for (int i = 0; i < toRepark.size(); i++) {
                    Entry e = toRepark.get(i);
                    detachEntry(e);
                    placeEntry(pa, e);
                }
            }
        }

        private static boolean isAdvancementDone(PlayerAdvancements pa, ResourceLocation advId) {
            AccessorPlayerAdvancements acc = (AccessorPlayerAdvancements) pa;
            ServerPlayer player = acc.dpturbo$getPlayer();
            if (player == null || player.getServer() == null) return false;
            Advancement adv = player.getServer().getAdvancements().getAdvancement(advId);
            if (adv == null) return false;
            AdvancementProgress prog = acc.dpturbo$getProgress().get(adv);
            return prog != null && prog.isDone();
        }
    }

    private final String triggerName;
    private final Map<PlayerAdvancements, PlayerState> players = new IdentityHashMap<>();

    public PlayerTriggerIndex(String triggerName) {
        this.triggerName = triggerName;
    }

    @Override
    public String name() {
        return triggerName;
    }

    @Override
    public void onListenerAdded(PlayerAdvancements pa, CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
        players.computeIfAbsent(pa, k -> new PlayerState()).add(pa, listener);
    }

    @Override
    public void onListenerRemoved(PlayerAdvancements pa, CriterionTrigger.Listener<PlayerTrigger.TriggerInstance> listener) {
        PlayerState st = players.get(pa);
        if (st != null) {
            st.remove(listener);
            if (st.all.isEmpty()) players.remove(pa);
        }
    }

    @Override
    public void onPlayerRemoved(PlayerAdvancements pa) {
        players.remove(pa);
    }

    @Override
    public void onAdvancementStateChanged(PlayerAdvancements pa, ResourceLocation advId, boolean done) {
        PlayerState st = players.get(pa);
        if (st != null) {
            st.onAdvancementStateChanged(pa, advId, done);
        }
    }

    @Override
    public void clear() {
        players.clear();
    }

    public boolean dispatch(ServerPlayer player) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return false;
        PlayerAdvancements pa = player.getAdvancements();
        PlayerState st = players.get(pa);
        if (st == null || st.all.isEmpty()) return true;

        int totalListeners = st.all.size();
        if (st.parkedCount > 0) {
            TurboStats.recordAdvParkedSkips(st.parkedCount);
        }

        ServerLevel level = player.serverLevel();
        ResourceKey<Level> curDim = level.dimension();
        double py = player.getY();
        GameType curGameMode = player.gameMode.getGameModeForPlayer();
        BlockPos playerBlockPos = BlockPos.containing(player.getX(), py, player.getZ());

        List<Entry> dimList = st.activeByDim.get(curDim);
        boolean hasAnyDim = !st.activeAnyDim.isEmpty();
        boolean hasDim = dimList != null && !dimList.isEmpty();
        boolean hasGates = !st.activeByGate.isEmpty();

        if (!hasAnyDim && !hasDim && !hasGates) {
            TurboStats.recordAdvDispatch(totalListeners, 0, 0);
            return true;
        }

        TriggerEvalCache cache = TriggerEvalCache.enter(level);
        List<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>> matched = null;
        int evaluated = 0;
        LootContext playerCtx = null;
        try {
            // 1. Evaluate Tier-2 shared gate groups
            if (hasGates) {
                var lootData = player.getServer().getLootData();
                for (Map.Entry<ResourceLocation, List<Entry>> gateEntry : st.activeByGate.entrySet()) {
                    ResourceLocation gateId = gateEntry.getKey();
                    List<Entry> group = gateEntry.getValue();
                    if (group.isEmpty()) continue;

                    boolean gateDet = PredicateDeterminism.isReferenceDeterministic(gateId, lootData);
                    if (gateDet && group.size() >= 2) {
                        if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                        Boolean cachedGate = cache.getConditionRef(gateId);
                        boolean gatePass;
                        if (cachedGate != null) {
                            gatePass = cachedGate;
                        } else {
                            LootItemCondition cond = lootData.getElement(LootDataType.PREDICATE, gateId);
                            if (cond == null) {
                                gatePass = false;
                            } else {
                                var visited = LootContext.createVisitedEntry(cond);
                                if (playerCtx.pushVisitedElement(visited)) {
                                    try {
                                        gatePass = cond.test(playerCtx);
                                    } finally {
                                        playerCtx.popVisitedElement(visited);
                                    }
                                } else {
                                    gatePass = false;
                                }
                            }
                            cache.putConditionRef(gateId, gatePass);
                        }
                        if (!gatePass) {
                            TurboStats.recordAdvGateSkips(group.size());
                            continue;
                        }
                    }

                    for (int i = 0; i < group.size(); i++) {
                        Entry e = group.get(i);
                        if (fastReject(e.constraints, level, curDim, py, curGameMode, playerBlockPos, cache)) {
                            TurboStats.recordAdvFastReject();
                            continue;
                        }
                        evaluated++;
                        if (e.playerPred == ContextAwarePredicate.ANY) {
                            if (matched == null) matched = new ArrayList<>(4);
                            matched.add(e.listener);
                        } else {
                            if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                            if (e.playerPred.matches(playerCtx)) {
                                if (matched == null) matched = new ArrayList<>(4);
                                matched.add(e.listener);
                            }
                        }
                    }
                }
            }

            // 2. Evaluate dimension-matched Tier-3 listeners
            if (hasDim) {
                for (int i = 0; i < dimList.size(); i++) {
                    Entry e = dimList.get(i);
                    if (fastReject(e.constraints, level, curDim, py, curGameMode, playerBlockPos, cache)) {
                        TurboStats.recordAdvFastReject();
                        continue;
                    }
                    evaluated++;
                    if (e.playerPred == ContextAwarePredicate.ANY) {
                        if (matched == null) matched = new ArrayList<>(4);
                        matched.add(e.listener);
                    } else {
                        if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                        if (e.playerPred.matches(playerCtx)) {
                            if (matched == null) matched = new ArrayList<>(4);
                            matched.add(e.listener);
                        }
                    }
                }
            }

            // 3. Evaluate dimension-unconstrained active listeners
            if (hasAnyDim) {
                for (int i = 0; i < st.activeAnyDim.size(); i++) {
                    Entry e = st.activeAnyDim.get(i);
                    if (fastReject(e.constraints, level, curDim, py, curGameMode, playerBlockPos, cache)) {
                        TurboStats.recordAdvFastReject();
                        continue;
                    }
                    evaluated++;
                    if (e.playerPred == ContextAwarePredicate.ANY) {
                        if (matched == null) matched = new ArrayList<>(4);
                        matched.add(e.listener);
                    } else {
                        if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                        if (e.playerPred.matches(playerCtx)) {
                            if (matched == null) matched = new ArrayList<>(4);
                            matched.add(e.listener);
                        }
                    }
                }
            }
        } finally {
            cache.exit();
        }

        int grants = 0;
        if (matched != null) {
            grants = matched.size();
            for (int i = 0; i < grants; i++) {
                matched.get(i).run(pa);
            }
        }
        TurboStats.recordAdvDispatch(totalListeners, evaluated, grants);
        return true;
    }

    private static boolean fastReject(
            PredicateConstraintExtractor.PlayerFastConstraints c,
            ServerLevel level,
            ResourceKey<Level> curDim,
            double py,
            GameType curGameMode,
            BlockPos pos,
            TriggerEvalCache cache
    ) {
        if (c.dimension() != null && c.dimension() != curDim) return true;
        if (c.gameType() != null && c.gameType() != curGameMode) return true;
        if (c.minY() != null && py < c.minY()) return true;
        if (c.maxY() != null && py > c.maxY()) return true;
        if (c.biome() != null) {
            if (!cache.isLoaded(level, pos)) return true;
            Holder<Biome> actualBiome = cache.getBiome(level, pos);
            if (!actualBiome.is(c.biome())) return true;
        }
        if (c.structure() != null) {
            if (!cache.isLoaded(level, pos)) return true;
            if (!cache.hasStructure(level, pos, c.structure())) return true;
        }
        return false;
    }

    @Override
    public IndexCoverageSnapshot snapshot() {
        int total = 0, parked = 0, wild = 0, gates = 0;
        for (PlayerState st : players.values()) {
            total += st.all.size();
            parked += st.parkedCount;
            wild += st.activeAnyDim.size();
            gates += st.activeByGate.size();
        }
        int indexed = Math.max(0, total - wild);
        return new IndexCoverageSnapshot(triggerName, players.size(), total, indexed, wild, parked, gates);
    }
}
