package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboStats;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.levelgen.structure.StructureStart;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Scoped per-dispatch evaluation cache shared across all listeners evaluated within a single
 * advancement trigger dispatch for one player at one position (MC 1.20.1).
 * <p>
 * Eliminates redundant {@code ServerLevel.isLoaded}, {@code ServerLevel.getBiome},
 * {@code StructureManager.getStructureWithPieceAt}, and deterministic {@code ConditionReference}
 * evaluations when hundreds of listeners check the same player's block position or loot predicate.
 */
public final class TriggerEvalCache {

    private static final ThreadLocal<TriggerEvalCache> CURRENT = new ThreadLocal<>();

    private ServerLevel level;
    private long cachedPosLong = Long.MIN_VALUE;
    private boolean hasLoaded;
    private boolean isLoaded;
    @Nullable
    private Holder<Biome> cachedBiome;
    private final Map<ResourceKey<Structure>, StructureStart> structureCache = new IdentityHashMap<>(8);
    private final Map<ResourceLocation, Boolean> conditionRefCache = new HashMap<>(16);
    private int depth = 0;

    private TriggerEvalCache() {}

    @Nullable
    public static TriggerEvalCache current() {
        return CURRENT.get();
    }

    public static TriggerEvalCache enter(ServerLevel level) {
        TriggerEvalCache existing = CURRENT.get();
        if (existing != null) {
            existing.depth++;
            return existing;
        }
        TriggerEvalCache cache = new TriggerEvalCache();
        cache.level = level;
        cache.depth = 1;
        CURRENT.set(cache);
        return cache;
    }

    public void exit() {
        depth--;
        if (depth <= 0) {
            CURRENT.remove();
            level = null;
            cachedBiome = null;
            structureCache.clear();
            conditionRefCache.clear();
        }
    }

    public boolean matchesLevel(@Nullable ServerLevel lvl) {
        return lvl != null && this.level == lvl;
    }

    private void ensurePos(BlockPos pos) {
        long pl = pos.asLong();
        if (pl != cachedPosLong) {
            cachedPosLong = pl;
            hasLoaded = false;
            cachedBiome = null;
            structureCache.clear();
        }
    }

    public boolean isLoaded(ServerLevel lvl, BlockPos pos) {
        ensurePos(pos);
        if (!hasLoaded) {
            isLoaded = lvl.isLoaded(pos);
            hasLoaded = true;
        } else {
            TurboStats.recordAdvLocationCacheHit();
        }
        return isLoaded;
    }

    public Holder<Biome> getBiome(ServerLevel lvl, BlockPos pos) {
        ensurePos(pos);
        if (cachedBiome == null) {
            cachedBiome = lvl.getBiome(pos);
        } else {
            TurboStats.recordAdvLocationCacheHit();
        }
        return cachedBiome;
    }

    public StructureStart getStructureStart(ServerLevel lvl, BlockPos pos, ResourceKey<Structure> structureKey) {
        ensurePos(pos);
        StructureStart cached = structureCache.get(structureKey);
        if (cached != null) {
            TurboStats.recordAdvLocationCacheHit();
            return cached;
        }
        StructureStart res = lvl.structureManager().getStructureWithPieceAt(pos, structureKey);
        structureCache.put(structureKey, res);
        return res;
    }

    public boolean hasStructure(ServerLevel lvl, BlockPos pos, ResourceKey<Structure> structureKey) {
        return getStructureStart(lvl, pos, structureKey).isValid();
    }

    @Nullable
    public Boolean getConditionRef(ResourceLocation id) {
        Boolean res = conditionRefCache.get(id);
        if (res != null) {
            TurboStats.recordAdvConditionRefCacheHit();
        }
        return res;
    }

    public void putConditionRef(ResourceLocation id, boolean value) {
        conditionRefCache.put(id, value);
    }
}
