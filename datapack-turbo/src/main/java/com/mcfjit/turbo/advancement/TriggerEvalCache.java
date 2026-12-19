package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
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

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Per-trigger read-only evaluation cache active strictly during Phase 1 (predicate evaluation)
 * of a single {@code SimpleCriterionTrigger.trigger(...)} invocation, before any matched
 * advancement rewards or functions run.
 * <p>
 * Eliminates redundant {@code level.isLoaded(pos)}, {@code level.getBiome(pos)},
 * {@code structureManager.getStructureWithPieceAt(pos, ...)}, deterministic {@code ConditionReference},
 * and shared deterministic gate condition evaluations across hundreds or thousands of listeners.
 */
public final class TriggerEvalCache {

    private static final ThreadLocal<TriggerEvalCache> CURRENT = new ThreadLocal<>();

    private ServerLevel level;
    private LootContext lootContext;

    // Fast single-slot cache for the hot player block position (avoids HashMap allocation for 99% of calls)
    private boolean hasPrimaryPos;
    private long primaryPosLong;
    private byte primaryLoaded = -1; // -1 unknown, 0 false, 1 true
    @Nullable
    private Holder<Biome> primaryBiome;
    private boolean primaryStructuresChecked;
    private boolean primaryHasAnyStructureRef;
    @Nullable
    private Map<HolderSet<Structure>, StructureStart> primaryStructureResults;

    // Lazy fallback maps only allocated when >1 BlockPos is queried in a single trigger
    @Nullable
    private Map<Long, Boolean> extraLoaded;
    @Nullable
    private Map<Long, Holder<Biome>> extraBiomes;
    @Nullable
    private Map<Long, Boolean> extraHasAnyStructureRef;

    // Deterministic ConditionReference results keyed by ResourceKey
    @Nullable
    private Map<ResourceKey<LootItemCondition>, Boolean> refResults;
    // ResourceKeys discovered to be non-deterministic (never cached)
    @Nullable
    private Map<ResourceKey<LootItemCondition>, Boolean> refDeterminism;

    // Generic deterministic condition results keyed by canonical key (e.g. ValueCheckCondition)
    @Nullable
    private Map<Object, Boolean> gateResults;

    // Prevents re-entering ConditionReference cache hook when calling ref.test(ctx)
    private boolean evaluatingRef;

    private TriggerEvalCache() {
    }

    @Nullable
    public static TriggerEvalCache current() {
        return CURRENT.get();
    }

    /**
     * Opens a scoped {@link TriggerEvalCache} on the current thread. Callers MUST restore
     * the returned previous cache in a {@code finally} block before executing listener rewards.
     */
    @Nullable
    public static TriggerEvalCache open(ServerLevel level, LootContext lootContext) {
        TriggerEvalCache prev = CURRENT.get();
        TriggerEvalCache cache = new TriggerEvalCache();
        cache.level = level;
        cache.lootContext = lootContext;
        CURRENT.set(cache);
        return prev;
    }

    public static void close(@Nullable TriggerEvalCache previous) {
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
        }
    }

    public boolean matchesLevel(ServerLevel lvl) {
        return this.level == lvl;
    }

    public boolean matchesContext(LootContext ctx) {
        return this.lootContext == ctx;
    }

    public boolean isEvaluatingRef() {
        return this.evaluatingRef;
    }

    /**
     * Checks whether {@code pos} fits losslessly into {@link BlockPos#asLong()}'s 26/12/26-bit
     * signed packing (X/Z in {@code [-33554432, 33554431]}, Y in {@code [-2048, 2047]}).
     * Coordinates outside this range wrap around in {@code BlockPos.asLong()} and must bypass
     * packed-long caching to prevent aliasing distinct positions.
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
        if (lvl != this.level || !isPackable(pos)) {
            return lvl.isLoaded(pos);
        }
        long key = pos.asLong();
        if (!hasPrimaryPos) {
            hasPrimaryPos = true;
            primaryPosLong = key;
        }
        if (key == primaryPosLong) {
            if (primaryLoaded != -1) {
                TurboStats.recordEvalCacheHit();
                return primaryLoaded == 1;
            }
            boolean loaded = lvl.isLoaded(pos);
            primaryLoaded = loaded ? (byte) 1 : (byte) 0;
            return loaded;
        }
        if (extraLoaded == null) {
            extraLoaded = new HashMap<>(4);
        }
        Boolean cached = extraLoaded.get(key);
        if (cached != null) {
            TurboStats.recordEvalCacheHit();
            return cached;
        }
        boolean loaded = lvl.isLoaded(pos);
        extraLoaded.put(key, loaded);
        return loaded;
    }

    public Holder<Biome> getBiome(ServerLevel lvl, BlockPos pos) {
        if (lvl != this.level || !isPackable(pos)) {
            return lvl.getBiome(pos);
        }
        long key = pos.asLong();
        if (!hasPrimaryPos) {
            hasPrimaryPos = true;
            primaryPosLong = key;
        }
        if (key == primaryPosLong) {
            if (primaryBiome != null) {
                TurboStats.recordEvalCacheHit();
                return primaryBiome;
            }
            Holder<Biome> biome = lvl.getBiome(pos);
            primaryBiome = biome;
            return biome;
        }
        if (extraBiomes == null) {
            extraBiomes = new HashMap<>(4);
        }
        Holder<Biome> cached = extraBiomes.get(key);
        if (cached != null) {
            TurboStats.recordEvalCacheHit();
            return cached;
        }
        Holder<Biome> biome = lvl.getBiome(pos);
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
                TurboStats.recordEvalCacheHit();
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
            TurboStats.recordEvalCacheHit();
            return cached;
        }
        boolean any = !lvl.structureManager().getAllStructuresAt(pos).isEmpty();
        extraHasAnyStructureRef.put(key, any);
        return any;
    }

    public StructureStart getStructureWithPieceAt(
            StructureManager structureManager,
            BlockPos pos,
            HolderSet<Structure> structures
    ) {
        if (this.level == null || this.level.structureManager() != structureManager || !isPackable(pos)) {
            return structureManager.getStructureWithPieceAt(pos, structures);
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
                TurboStats.recordEvalCacheHit();
                return cached;
            }
            StructureStart computed = structureManager.getStructureWithPieceAt(pos, structures);
            primaryStructureResults.put(structures, computed);
            return computed;
        }
        return structureManager.getStructureWithPieceAt(pos, structures);
    }

    /**
     * Evaluates a {@link ConditionReference} with per-trigger memoization when its resolved
     * condition is strictly proven deterministic.
     */
    @Nullable
    public Boolean tryEvalConditionReference(ConditionReference ref, LootContext ctx) {
        if (ctx != this.lootContext || this.evaluatingRef) {
            return null;
        }
        ResourceKey<LootItemCondition> key = ref.name();
        if (refResults != null) {
            Boolean cached = refResults.get(key);
            if (cached != null) {
                TurboStats.recordEvalCacheHit();
                return cached;
            }
        }
        Boolean det = (refDeterminism != null) ? refDeterminism.get(key) : null;
        if (det == null) {
            boolean isDet = PredicateDeterminism.isDeterministic(ref, ctx.getResolver());
            if (refDeterminism == null) {
                refDeterminism = new IdentityHashMap<>(8);
            }
            refDeterminism.put(key, isDet);
            det = isDet;
        }
        if (!det) {
            return null;
        }

        Boolean spiResult = PredicateFastPathSpi.tryEvaluate(ref, ctx);
        boolean result;
        if (spiResult != null) {
            result = spiResult;
        } else {
            this.evaluatingRef = true;
            try {
                result = ref.test(ctx);
            } finally {
                this.evaluatingRef = false;
            }
        }
        if (refResults == null) {
            refResults = new IdentityHashMap<>(8);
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
                TurboStats.recordEvalCacheHit();
                return cached;
            }
        }
        Boolean spiResult = PredicateFastPathSpi.tryEvaluate(condition, ctx);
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
            TurboStats.recordEvalCacheHit();
        }
        return cached;
    }
}
