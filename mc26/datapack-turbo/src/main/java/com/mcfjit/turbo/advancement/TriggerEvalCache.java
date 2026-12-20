package com.mcfjit.turbo.advancement;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.mcfjit.turbo.TurboServerAccess;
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
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import org.jetbrains.annotations.Nullable;
//? if <26.3 {
//import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
//? }

import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Per-trigger read-only evaluation cache active strictly during Phase 1 (predicate evaluation)
 * of a single {@code SimpleCriterionTrigger.trigger(...)} invocation, before any matched
 * advancement rewards or functions run.
 * <p>
 * Tracks an active-key set for in-flight predicate references so nested references
 * ({@code A -> B}) cache cleanly at every level while preserving cycle protection.
 */
public final class TriggerEvalCache {

    private static final ThreadLocal<TriggerEvalCache> CURRENT = new ThreadLocal<>();

    private ServerLevel level;
    private LootContext lootContext;

    private boolean hasPrimaryPos;
    private long primaryPosLong;
    private byte primaryLoaded = -1;
    @Nullable
    private Holder<Biome> primaryBiome;
    private boolean primaryStructuresChecked;
    private boolean primaryHasAnyStructureRef;
    @Nullable
    private Map<HolderSet<Structure>, java.util.Optional<StructureStart>> primaryStructureResults;

    @Nullable
    private Map<Long, Boolean> extraLoaded;
    @Nullable
    private Map<Long, Holder<Biome>> extraBiomes;
    @Nullable
    private Map<Long, Boolean> extraHasAnyStructureRef;

    @Nullable
    private Map<ResourceKey<LootItemCondition>, Boolean> refResults;
    @Nullable
    private Map<ResourceKey<LootItemCondition>, Boolean> refDeterminism;
    @Nullable
    private Map<Object, Boolean> gateResults;

    /**
     * Per-key active recursion guard replacing single-boolean {@code evaluatingRef}:
     * allows nested {@code A -> B} references to be memoized while preventing cycles.
     */
    @Nullable
    private Set<ResourceKey<LootItemCondition>> activeRefKeys;

    private TriggerEvalCache() {
    }

    @Nullable
    public static TriggerEvalCache current() {
        return CURRENT.get();
    }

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
        return this.activeRefKeys != null && !this.activeRefKeys.isEmpty();
    }

    public boolean isEvaluatingRef(ResourceKey<LootItemCondition> key) {
        return this.activeRefKeys != null && this.activeRefKeys.contains(key);
    }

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
                TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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
            TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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
                TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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
            TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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
                TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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
            TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
            return cached;
        }
        boolean any = !lvl.structureManager().getAllStructuresAt(pos).isEmpty();
        extraHasAnyStructureRef.put(key, any);
        return any;
    }

    @Nullable
    public StructureStart getStructureWithPieceAt(
            StructureManager structureManager,
            BlockPos pos,
            HolderSet<Structure> structures
    ) {
        return getStructureWithPieceAt(structureManager, pos, structures, null);
    }

    @Nullable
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
            //? if >=26.4 {
            return null;
            //? } else {
            //return StructureStart.INVALID_START;
            //? }
        }
        long key = pos.asLong();
        if (hasPrimaryPos && key == primaryPosLong) {
            if (primaryStructureResults == null) {
                primaryStructureResults = new HashMap<>(8);
            }
            java.util.Optional<StructureStart> cached = primaryStructureResults.get(structures);
            if (cached != null) {
                TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
                return cached.orElse(null);
            }
            StructureStart computed = original != null
                    ? original.call(structureManager, pos, structures)
                    : structureManager.getStructureWithPieceAt(pos, structures);
            primaryStructureResults.put(structures, java.util.Optional.ofNullable(computed));
            return computed;
        }
        return original != null
                ? original.call(structureManager, pos, structures)
                : structureManager.getStructureWithPieceAt(pos, structures);
    }

    //? if >=26.3 {
    @Nullable
    public Boolean tryEvalHolderReference(Holder.Reference<LootItemCondition> ref, LootContext ctx) {
        if (ctx != this.lootContext || !ref.isBound()) {
            return null;
        }
        ResourceKey<LootItemCondition> key = ref.key();
        if (this.activeRefKeys != null && this.activeRefKeys.contains(key)) {
            return null;
        }
        if (refResults != null) {
            Boolean cached = refResults.get(key);
            if (cached != null) {
                TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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

        LootItemCondition cond = ref.value();
        if (this.activeRefKeys == null) {
            this.activeRefKeys = new HashSet<>(4);
        }
        this.activeRefKeys.add(key);
        boolean result;
        try {
            Boolean spiResult = PredicateFastPathSpi.tryEvaluateAdvancement(cond, ctx);
            result = (spiResult != null)
                    ? spiResult
                    : TriggerCompat.testConditionAfterSpiMiss(cond, ctx, this);
        } finally {
            this.activeRefKeys.remove(key);
        }
        if (refResults == null) {
            refResults = new IdentityHashMap<>(8);
        }
        refResults.put(key, result);
        return result;
    }
    //? } else {
    //@Nullable
    //public Boolean tryEvalConditionReference(ConditionReference ref, LootContext ctx) {
    //    if (ctx != this.lootContext) {
    //        return null;
    //    }
    //    ResourceKey<LootItemCondition> key = ref.name();
    //    if (this.activeRefKeys != null && this.activeRefKeys.contains(key)) {
    //        return null;
    //    }
    //    if (refResults != null) {
    //        Boolean cached = refResults.get(key);
    //        if (cached != null) {
    //            TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
    //            return cached;
    //        }
    //    }
    //    Boolean det = (refDeterminism != null) ? refDeterminism.get(key) : null;
    //    if (det == null) {
    //        boolean isDet = PredicateDeterminism.isDeterministic(ref, ctx.getResolver());
    //        if (refDeterminism == null) {
    //            refDeterminism = new IdentityHashMap<>(8);
    //        }
    //        refDeterminism.put(key, isDet);
    //        det = isDet;
    //    }
    //    if (!det) {
    //        return null;
    //    }
    //
    //    if (this.activeRefKeys == null) {
    //        this.activeRefKeys = new HashSet<>(4);
    //    }
    //    this.activeRefKeys.add(key);
    //    boolean result;
    //    try {
    //        Boolean spiResult = PredicateFastPathSpi.tryEvaluateAdvancement(ref, ctx);
    //        result = (spiResult != null) ? spiResult : ref.test(ctx);
    //    } finally {
    //        this.activeRefKeys.remove(key);
    //    }
    //    if (refResults == null) {
    //        refResults = new IdentityHashMap<>(8);
    //    }
    //    refResults.put(key, result);
    //    return result;
    //}
    //? }

    public boolean evalDeterministicGate(Object canonicalKey, LootItemCondition condition, LootContext ctx) {
        if (gateResults != null) {
            Boolean cached = gateResults.get(canonicalKey);
            if (cached != null) {
                TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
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
            TurboStats.recordEvalCacheHit(TurboServerAccess.serverOf(this.level));
        }
        return cached;
    }
}
