package com.mcfjit.turbo.advancement;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.common.TurboStatsCollector;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.StructureManager;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Per-trigger read-only evaluation cache active strictly during Phase 1 (predicate evaluation)
 * of a single {@code SimpleCriterionTrigger.trigger(...)} invocation, before any matched
 * advancement rewards or functions run (TURBO-H1).
 * <p>
 * Pools a single reusable depth-0 instance per thread in {@link #SLOT} (eliminating
 * {@code new TriggerEvalCache()} and {@code ThreadLocal.remove()} 20x/sec per player), allocating
 * a fresh nested frame ONLY on reentrant triggers ({@code inUse == true}). Uses a 1-slot
 * {@code activeRefKey0} fast path that spills lazily to a {@link HashSet} only at recursion
 * depth &ge; 2, and delegates predicate determinism to reload-scoped
 * {@link PredicateDeterminism#cachedIsDeterministic}.
 */
public final class TriggerEvalCache {

    private static final int MAX_RETAINED_MAP_ENTRIES = 64;
    private static final ThreadLocal<TriggerEvalCache> SLOT = new ThreadLocal<>();

    private boolean pooled;
    private boolean inUse;
    @Nullable
    private TriggerEvalCache parent;

    @Nullable
    private ServerLevel level;
    @Nullable
    private LootContext lootContext;
    @Nullable
    private TurboStatsCollector stats;

    // Fast single-slot cache for the hot player block position (avoids HashMap allocation for 99% of calls)
    private boolean hasPrimaryPos;
    private long primaryPosLong;
    private byte primaryLoaded = -1; // -1 unknown, 0 false, 1 true
    @Nullable
    private Holder<Biome> primaryBiome;
    private boolean primaryStructuresChecked;
    private boolean primaryHasAnyStructureRef;
    //? if >=1.20.5 {
    @Nullable
    private Map<HolderSet<Structure>, StructureStart> primaryStructureResults;
    //? } else {
    //@Nullable
    //private Map<ResourceKey<Structure>, StructureStart> primaryStructureResults;
    //? }

    // Lazy fallback maps only allocated when >1 BlockPos is queried in a single trigger
    @Nullable
    private Map<Long, Boolean> extraLoaded;
    @Nullable
    private Map<Long, Holder<Biome>> extraBiomes;
    @Nullable
    private Map<Long, Boolean> extraHasAnyStructureRef;

    // Deterministic ConditionReference results
    //? if >=1.20.5 {
    @Nullable
    private Map<ResourceKey<LootItemCondition>, Boolean> refResults;
    //? } else {
    //@Nullable
    //private Map<net.minecraft.resources.Identifier, Boolean> refResults;
    //? }

    // Generic deterministic condition results keyed by canonical key (e.g. ValueCheckCondition)
    @Nullable
    private Map<Object, Boolean> gateResults;

    /**
     * 1-slot recursion guard fast path; spills lazily to {@link #activeRefKeys} only when
     * recursion depth reaches &ge; 2 (nested {@code A -> B} references).
     */
    //? if >=1.20.5 {
    @Nullable
    private ResourceKey<LootItemCondition> activeRefKey0;
    @Nullable
    private Set<ResourceKey<LootItemCondition>> activeRefKeys;
    //? } else {
    //@Nullable
    //private net.minecraft.resources.Identifier activeRefKey0;
    //@Nullable
    //private Set<net.minecraft.resources.Identifier> activeRefKeys;
    //? }

    // Reusable per-dispatch scratch accumulator (avoids allocating EvalAccumulator per gate group)
    int scratchEvaluated;
    @Nullable
    private ArrayList<Object> scratchMatched;

    private TriggerEvalCache() {
    }

    @Nullable
    public static TriggerEvalCache current() {
        TriggerEvalCache c = SLOT.get();
        return (c != null && c.inUse) ? c : null;
    }

    /**
     * Opens a scoped {@link TriggerEvalCache} on the current thread. Callers MUST restore
     * the returned previous cache in a {@code finally} block before executing listener rewards.
     * <p>
     * Depth-0 invocations reuse the thread-local pooled instance with zero heap allocations
     * and zero {@code ThreadLocal.set/remove} mutations. {@code lootContext} may be {@code null}
     * and bound lazily via {@link #setLootContext(LootContext)}.
     */
    @Nullable
    public static TriggerEvalCache open(@Nullable ServerLevel level, @Nullable LootContext lootContext) {
        TriggerEvalCache existing = SLOT.get();
        if (existing == null) {
            TriggerEvalCache pooledCache = new TriggerEvalCache();
            pooledCache.pooled = true;
            pooledCache.activate(level, lootContext);
            SLOT.set(pooledCache);
            return null;
        }
        if (!existing.inUse) {
            existing.activate(level, lootContext);
            return null;
        }
        TriggerEvalCache nested = new TriggerEvalCache();
        nested.parent = existing;
        nested.activate(level, lootContext);
        SLOT.set(nested);
        return existing;
    }

    public static void close(@Nullable TriggerEvalCache previous) {
        TriggerEvalCache cur = SLOT.get();
        if (cur == previous) {
            return;
        }
        TriggerEvalCache pooledFrame = null;
        while (cur != null && cur != previous) {
            if (cur.pooled) {
                pooledFrame = cur;
            }
            TriggerEvalCache next = cur.parent;
            cur.deactivate();
            cur = next;
        }
        if (previous != null) {
            SLOT.set(previous);
        } else if (pooledFrame != null) {
            if (SLOT.get() != pooledFrame) {
                SLOT.set(pooledFrame);
            }
        } else {
            SLOT.remove();
        }
    }

    private void activate(@Nullable ServerLevel level, @Nullable LootContext lootContext) {
        this.inUse = true;
        this.level = level;
        this.lootContext = lootContext;
        this.stats = TurboStats.collectorFor(TurboServerAccess.serverOf(level));
        this.hasPrimaryPos = false;
        this.primaryPosLong = 0L;
        this.primaryLoaded = -1;
        this.primaryBiome = null;
        this.primaryStructuresChecked = false;
        this.primaryHasAnyStructureRef = false;
        this.activeRefKey0 = null;
        this.scratchEvaluated = 0;
        this.scratchMatched = null;
    }

    private void deactivate() {
        this.inUse = false;
        this.parent = null;
        this.level = null;
        this.lootContext = null;
        this.stats = null;
        this.hasPrimaryPos = false;
        this.primaryPosLong = 0L;
        this.primaryLoaded = -1;
        this.primaryBiome = null;
        this.primaryStructuresChecked = false;
        this.primaryHasAnyStructureRef = false;
        this.primaryStructureResults = clearOrDrop(this.primaryStructureResults);
        this.extraLoaded = clearOrDrop(this.extraLoaded);
        this.extraBiomes = clearOrDrop(this.extraBiomes);
        this.extraHasAnyStructureRef = clearOrDrop(this.extraHasAnyStructureRef);
        this.refResults = clearOrDrop(this.refResults);
        this.gateResults = clearOrDrop(this.gateResults);
        this.activeRefKey0 = null;
        if (this.activeRefKeys != null) {
            if (this.activeRefKeys.size() > MAX_RETAINED_MAP_ENTRIES) {
                this.activeRefKeys = null;
            } else if (!this.activeRefKeys.isEmpty()) {
                this.activeRefKeys.clear();
            }
        }
        this.scratchEvaluated = 0;
        this.scratchMatched = null;
    }

    @Nullable
    private static <K, V> Map<K, V> clearOrDrop(@Nullable Map<K, V> map) {
        if (map == null) {
            return null;
        }
        if (map.size() > MAX_RETAINED_MAP_ENTRIES) {
            return null;
        }
        if (!map.isEmpty()) {
            map.clear();
        }
        return map;
    }

    private void recordHit() {
        TurboStatsCollector s = this.stats;
        if (s != null) {
            s.recordEvalCacheHit();
        } else {
            TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
        }
    }

    @Nullable
    public LootContext lootContext() {
        return this.lootContext;
    }

    public void setLootContext(@Nullable LootContext lootContext) {
        this.lootContext = lootContext;
    }

    void addScratchMatch(Object listener) {
        if (this.scratchMatched == null) {
            this.scratchMatched = new ArrayList<>(2);
        }
        this.scratchMatched.add(listener);
    }

    @SuppressWarnings("unchecked")
    @Nullable
    <L> List<L> takeScratchMatched() {
        ArrayList<Object> m = this.scratchMatched;
        this.scratchMatched = null;
        return (List<L>) m;
    }

    public boolean matchesLevel(ServerLevel lvl) {
        return this.level == lvl;
    }

    public boolean matchesContext(LootContext ctx) {
        return ctx != null && this.lootContext == ctx;
    }

    public boolean isEvaluatingRef() {
        return this.activeRefKey0 != null || (this.activeRefKeys != null && !this.activeRefKeys.isEmpty());
    }

    //? if >=1.20.5 {
    public boolean isEvaluatingRef(ResourceKey<LootItemCondition> key) {
        ResourceKey<LootItemCondition> k0 = this.activeRefKey0;
        if (k0 != null && (k0 == key || k0.equals(key))) {
            return true;
        }
        return this.activeRefKeys != null && this.activeRefKeys.contains(key);
    }
    //? } else {
    //public boolean isEvaluatingRef(net.minecraft.resources.Identifier key) {
    //    net.minecraft.resources.Identifier k0 = this.activeRefKey0;
    //    if (k0 != null && (k0 == key || k0.equals(key))) {
    //        return true;
    //    }
    //    return this.activeRefKeys != null && this.activeRefKeys.contains(key);
    //}
    //? }

    /**
     * Checks whether {@code pos} fits losslessly into {@link BlockPos#asLong()}'s 26/12/26-bit
     * signed packing (X/Z in {@code [-33554432, 33554431]}, Y in {@code [-2048, 2047]}).
     */
    static boolean isPackable(BlockPos pos) {
        int y = pos.getY();
        if (y < -2048 || y > 2047) {
            return false;
        }
        int x = pos.getX();
        if (x < -33554432 || x > 33554431) {
            return false;
        }
        int z = pos.getZ();
        return z >= -33554432 && z <= 33554431;
    }

    public boolean isLoaded(ServerLevel lvl, BlockPos pos) {
        return isLoaded(lvl, pos, null);
    }

    public boolean isLoaded(ServerLevel lvl, BlockPos pos, @Nullable Operation<Boolean> original) {
        if (lvl != this.level || !isPackable(pos)) {
            return original != null ? original.call(lvl, pos) : lvl.isLoaded(pos);
        }
        long key = pos.asLong();
        if (!hasPrimaryPos) {
            hasPrimaryPos = true;
            primaryPosLong = key;
        }
        if (key == primaryPosLong) {
            if (primaryLoaded != -1) {
                recordHit();
                return primaryLoaded == 1;
            }
            boolean loaded = original != null ? original.call(lvl, pos) : lvl.isLoaded(pos);
            primaryLoaded = loaded ? (byte) 1 : (byte) 0;
            return loaded;
        }
        if (extraLoaded == null) {
            extraLoaded = new HashMap<>(4);
        }
        Boolean cached = extraLoaded.get(key);
        if (cached != null) {
            recordHit();
            return cached;
        }
        boolean loaded = original != null ? original.call(lvl, pos) : lvl.isLoaded(pos);
        extraLoaded.put(key, loaded);
        return loaded;
    }

    public Holder<Biome> getBiome(ServerLevel lvl, BlockPos pos) {
        return getBiome(lvl, pos, null);
    }

    public Holder<Biome> getBiome(ServerLevel lvl, BlockPos pos, @Nullable Operation<Holder<Biome>> original) {
        if (lvl != this.level || !isPackable(pos)) {
            return original != null ? original.call(lvl, pos) : lvl.getBiome(pos);
        }
        long key = pos.asLong();
        if (!hasPrimaryPos) {
            hasPrimaryPos = true;
            primaryPosLong = key;
        }
        if (key == primaryPosLong) {
            if (primaryBiome != null) {
                recordHit();
                return primaryBiome;
            }
            Holder<Biome> biome = original != null ? original.call(lvl, pos) : lvl.getBiome(pos);
            primaryBiome = biome;
            return biome;
        }
        if (extraBiomes == null) {
            extraBiomes = new HashMap<>(4);
        }
        Holder<Biome> cached = extraBiomes.get(key);
        if (cached != null) {
            recordHit();
            return cached;
        }
        Holder<Biome> biome = original != null ? original.call(lvl, pos) : lvl.getBiome(pos);
        extraBiomes.put(key, biome);
        return biome;
    }

    public boolean hasAnyStructureReference(ServerLevel lvl, BlockPos pos) {
        if (lvl != this.level || !isPackable(pos)) {
            return !lvl.structureManager().getAllStructuresAt(pos).isEmpty();
        }
        long key = pos.asLong();
        if (!hasPrimaryPos) {
            hasPrimaryPos = true;
            primaryPosLong = key;
        }
        if (key == primaryPosLong) {
            if (primaryStructuresChecked) {
                recordHit();
                return primaryHasAnyStructureRef;
            }
            primaryStructuresChecked = true;
            primaryHasAnyStructureRef = !lvl.structureManager().getAllStructuresAt(pos).isEmpty();
            return primaryHasAnyStructureRef;
        }
        if (extraHasAnyStructureRef == null) {
            extraHasAnyStructureRef = new HashMap<>(4);
        }
        Boolean cached = extraHasAnyStructureRef.get(key);
        if (cached != null) {
            recordHit();
            return cached;
        }
        boolean any = !lvl.structureManager().getAllStructuresAt(pos).isEmpty();
        extraHasAnyStructureRef.put(key, any);
        return any;
    }

    //? if >=1.20.5 {
    public StructureStart getStructureWithPieceAt(
            StructureManager structureManager,
            BlockPos pos,
            HolderSet<Structure> structures
    ) {
        return getStructureWithPieceAt(structureManager, pos, structures, null);
    }

    public StructureStart getStructureWithPieceAt(
            StructureManager structureManager,
            BlockPos pos,
            HolderSet<Structure> structures,
            @Nullable Operation<StructureStart> original
    ) {
        if (this.level == null || this.level.structureManager() != structureManager || !isPackable(pos)) {
            return original != null
                    ? original.call(structureManager, pos, structures)
                    : structureManager.getStructureWithPieceAt(pos, structures);
        }
        if (!hasAnyStructureReference(this.level, pos)) {
            return StructureStart.INVALID_START;
        }
        long key = pos.asLong();
        if (hasPrimaryPos && key == primaryPosLong) {
            if (primaryStructureResults == null) {
                primaryStructureResults = new HashMap<>(8);
            }
            StructureStart cached = primaryStructureResults.get(structures);
            if (cached != null) {
                recordHit();
                return cached;
            }
            StructureStart computed = original != null
                    ? original.call(structureManager, pos, structures)
                    : structureManager.getStructureWithPieceAt(pos, structures);
            primaryStructureResults.put(structures, computed);
            return computed;
        }
        return original != null
                ? original.call(structureManager, pos, structures)
                : structureManager.getStructureWithPieceAt(pos, structures);
    }
    //? } else {
    //public StructureStart getStructureWithPieceAt(
    //        StructureManager structureManager,
    //        BlockPos pos,
    //        ResourceKey<Structure> structure
    //) {
    //    return getStructureWithPieceAt(structureManager, pos, structure, null);
    //}
    //
    //public StructureStart getStructureWithPieceAt(
    //        StructureManager structureManager,
    //        BlockPos pos,
    //        ResourceKey<Structure> structure,
    //        @Nullable Operation<StructureStart> original
    //) {
    //    if (this.level == null || this.level.structureManager() != structureManager || !isPackable(pos)) {
    //        return (original != null) ? original.call(structureManager, pos, structure)
    //                : structureManager.getStructureWithPieceAt(pos, structure);
    //    }
    //    if (!hasAnyStructureReference(this.level, pos)) {
    //        return StructureStart.INVALID_START;
    //    }
    //    long key = pos.asLong();
    //    if (hasPrimaryPos && key == primaryPosLong) {
    //        if (primaryStructureResults == null) {
    //            primaryStructureResults = new HashMap<>(8);
    //        }
    //        StructureStart cached = primaryStructureResults.get(structure);
    //        if (cached != null) {
    //            recordHit();
    //            return cached;
    //        }
    //        StructureStart computed = (original != null) ? original.call(structureManager, pos, structure)
    //                : structureManager.getStructureWithPieceAt(pos, structure);
    //        primaryStructureResults.put(structure, computed);
    //        return computed;
    //    }
    //    return (original != null) ? original.call(structureManager, pos, structure)
    //            : structureManager.getStructureWithPieceAt(pos, structure);
    //}
    //? }

    /**
     * Evaluates a {@link ConditionReference} with per-trigger memoization (including nested
     * references) when its resolved condition is strictly proven deterministic.
     */
    @Nullable
    public Boolean tryEvalConditionReference(ConditionReference ref, LootContext ctx) {
        if (ctx == null || ctx != this.lootContext) {
            return null;
        }
        //? if >=1.20.5 {
        ResourceKey<LootItemCondition> key = ref.name();
        //? } else {
        //net.minecraft.resources.Identifier key = ref.name();
        //? }
        if (isEvaluatingRef(key)) {
            return null;
        }
        if (refResults != null) {
            Boolean cached = refResults.get(key);
            if (cached != null) {
                recordHit();
                return cached;
            }
        }
        if (!PredicateDeterminism.cachedIsDeterministic(ref, ctx.getResolver())) {
            return null;
        }

        boolean storedInSlot0;
        if (this.activeRefKey0 == null) {
            this.activeRefKey0 = key;
            storedInSlot0 = true;
        } else {
            if (this.activeRefKeys == null) {
                this.activeRefKeys = new HashSet<>(4);
            }
            this.activeRefKeys.add(key);
            storedInSlot0 = false;
        }

        boolean result;
        try {
            Boolean spiResult = PredicateFastPathSpi.tryEvaluateAdvancement(ref, ctx);
            result = (spiResult != null) ? spiResult : ref.test(ctx);
        } finally {
            if (storedInSlot0) {
                this.activeRefKey0 = null;
            } else {
                this.activeRefKeys.remove(key);
            }
        }
        if (refResults == null) {
            //? if >=1.20.5 {
            refResults = new IdentityHashMap<>(8);
            //? } else {
            //refResults = new HashMap<>(8);
            //? }
        }
        refResults.put(key, result);
        return result;
    }

    /**
     * Evaluates a deterministic condition keyed by {@code canonicalKey} with per-trigger memoization.
     */
    public boolean evalDeterministicGate(Object canonicalKey, LootItemCondition condition, LootContext ctx) {
        if (gateResults != null) {
            Boolean cached = gateResults.get(canonicalKey);
            if (cached != null) {
                recordHit();
                return cached;
            }
        }
        Boolean spiResult = PredicateFastPathSpi.tryEvaluateAdvancement(condition, ctx);
        boolean result = (spiResult != null) ? spiResult : condition.test(ctx);
        if (gateResults == null) {
            gateResults = new HashMap<>(8);
        }
        gateResults.put(canonicalKey, result);
        return result;
    }

    @Nullable
    public Boolean getCachedGateResult(Object canonicalKey) {
        if (gateResults == null) return null;
        Boolean cached = gateResults.get(canonicalKey);
        if (cached != null) {
            recordHit();
        }
        return cached;
    }
}
