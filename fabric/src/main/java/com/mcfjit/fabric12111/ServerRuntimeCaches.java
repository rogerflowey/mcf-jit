package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.math.Transformation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.core.Holder;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.tags.TagKey;
import net.minecraft.world.effect.MobEffect;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;
import org.jetbrains.annotations.Nullable;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Server-scoped container owning EVERY bounded runtime cache and direct {@link ScoreSlotCache}
 * for one {@link MinecraftServer} instance (ADR-7).
 * <p>
 * Eliminates all unbounded static {@code ConcurrentHashMap} caches and static server/thread
 * leaks across singleplayer world switches; every entry is bounded by {@link BoundedReadCache}
 * and cleanly released on {@code /reload}, scoreboard assumption invalidation, and server stop.
 */
final class ServerRuntimeCaches {

    /**
     * Fallback container used ONLY when running headless unit tests with {@code level == null}
     * or {@code level.getServer() == null}. Uses the exact same bounded LRU capacities and is
     * cleared cleanly on {@link #clearHeadlessCaches()}.
     */
    static final ServerRuntimeCaches HEADLESS_FALLBACK = new ServerRuntimeCaches();

    final AtomicLong cacheEpoch = new AtomicLong(1L);
    final AtomicLong reloadEpoch = new AtomicLong(1L);

    // Score & Identifier caches
    final BoundedReadCache<String, ScoreHolder> scoreHolders = new BoundedReadCache<>(4096);
    final BoundedReadCache<ResourceId, net.minecraft.resources.Identifier> resourceIds = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, Optional<net.minecraft.resources.Identifier>> stringIds = new BoundedReadCache<>(4096);

    // Selector & Entity caches
    final BoundedReadCache<String, Optional<UUID>> uuidParse = new BoundedReadCache<>(2048);
    final BoundedReadCache<ResourceId, Optional<EntityType<?>>> entityTypes = new BoundedReadCache<>(512);
    final BoundedReadCache<SelectorPlan, SelectorRuntimeOps.CompiledSelector> selectors = new BoundedReadCache<>(4096);
    final BoundedReadCache<NbtValue, Optional<Transformation>> transformations = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, Optional<ItemInput>> itemSpecs = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, Predicate<ItemStack>> itemPredicates = new BoundedReadCache<>(2048);

    // Block & Biome caches
    final BoundedReadCache<BlockMatcher, BlockRuntimeOps.ResolvedBlockMatcher> blockMatchers = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, BlockRuntimeOps.ResolvedBlockMatcher> dynamicBlockMatchers = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, Optional<TagKey<Biome>>> biomeTags = new BoundedReadCache<>(512);
    final BoundedReadCache<String, Optional<ResourceKey<Biome>>> biomeKeys = new BoundedReadCache<>(512);

    // NBT Path caches
    final BoundedReadCache<String, NbtPathArgument.NbtPath> nbtPaths = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, CompiledPath> compiledPaths = new BoundedReadCache<>(4096);

    // Command Dispatch & Macro caches
    final BoundedReadCache<String, CommandDispatchRuntimeOps.CachedCommandEntry> opaqueCommands = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, CommandDispatchRuntimeOps.CachedCommandEntry> macroCommands = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, CommandDispatchRuntimeOps.ParsedDataGetEntity> dataGetEntity = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, Optional<PolymorphicMacroCache<CommandSourceStack>>> polyMacroCaches = new BoundedReadCache<>(512);
    final BoundedReadCache<MacroTemplateSlot, CommandDispatchRuntimeOps.MacroSiteCache> macroSiteCaches = new BoundedReadCache<>(2048);
    final BoundedReadCache<Object, CommandDispatchRuntimeOps.TemplateSiteCache> templateSiteCaches = new BoundedReadCache<>(2048);
    final BoundedReadCache<VanillaCommandPayload, CommandDispatchRuntimeOps.LinkedVanillaAction> actionMetaCache = new BoundedReadCache<>(2048);

    // Predicate caches
    final BoundedReadCache<ResourceId, Optional<Holder.Reference<LootItemCondition>>> namedPredicates = new BoundedReadCache<>(2048);
    final BoundedReadCache<List<String>, PredicateRuntimeBridge.ResolvedBiomeSet> predBiomeSets = new BoundedReadCache<>(512);
    final BoundedReadCache<PredicateLowerer.BlockSetSpec, PredicateRuntimeBridge.ResolvedBlockSet> predBlockSets = new BoundedReadCache<>(1024);
    final BoundedReadCache<PredicateLowerer.EntityTypeSpec, PredicateRuntimeBridge.ResolvedEntityTypeSet> predEntityTypeSets = new BoundedReadCache<>(512);
    final BoundedReadCache<String, Predicate<Entity>> predEntityNbt = new BoundedReadCache<>(2048);
    final BoundedReadCache<List<String>, Optional<List<Holder<MobEffect>>>> predEffectLists = new BoundedReadCache<>(512);
    final BoundedReadCache<String, Optional<LootItemCondition>> predInlineConds = new BoundedReadCache<>(2048);
    final BoundedReadCache<ResourceId, PredicateRuntimeBridge.CompiledNamedPredicate> selectorPredicates = new BoundedReadCache<>(2048);

    // Server-scoped ScoreSlotCache (single-server-thread fast-path + ThreadLocal fallback, ZERO static strong refs!)
    private final ThreadLocal<ScoreSlotCache> tlScoreCache = ThreadLocal.withInitial(() -> new ScoreSlotCache(this));
    private volatile Thread fastScoreThread;
    private ScoreSlotCache fastScoreCache;

    ScoreSlotCache scoreCache() {
        Thread cur = Thread.currentThread();
        if (cur == fastScoreThread) {
            ScoreSlotCache fast = fastScoreCache;
            if (fast != null) return fast;
        }
        ScoreSlotCache c = tlScoreCache.get();
        if (fastScoreThread == null) {
            fastScoreCache = c;
            fastScoreThread = cur;
        }
        return c;
    }

    boolean hasRetainedFastScoreCacheRefs() {
        return fastScoreThread != null || fastScoreCache != null;
    }

    static ServerRuntimeCaches forServer(@Nullable MinecraftServer server) {
        if (server != null) {
            ServerJitManager mgr = ServerJitManager.get(server);
            if (mgr != null) return mgr.caches();
        }
        return HEADLESS_FALLBACK;
    }

    static ServerRuntimeCaches forLevel(@Nullable ServerLevel level) {
        if (level != null) {
            MinecraftServer server = level.getServer();
            if (server != null) {
                ServerJitManager mgr = ServerJitManager.get(server);
                if (mgr != null) return mgr.caches();
            }
        }
        return HEADLESS_FALLBACK;
    }

    static ServerRuntimeCaches forState(@Nullable JitExecState state, @Nullable ServerLevel level) {
        if (state != null) {
            if (state.runtimeHost instanceof ServerJitManager mgr && !mgr.isClosed()) {
                return mgr.caches();
            }
            if (state.runtimeHost instanceof TieredCallSiteRuntime<?, ?> rt) {
                ServerJitManager mgr = ServerJitManager.forRuntime(rt);
                if (mgr != null) return mgr.caches();
            }
        }
        return forLevel(level);
    }

    net.minecraft.resources.Identifier toMcId(ResourceId id) {
        net.minecraft.resources.Identifier cached = resourceIds.get(id);
        if (cached != null) return cached;
        return resourceIds.computeIfAbsent(id, McIds::toMcId);
    }

    @Nullable
    net.minecraft.resources.Identifier parseMcIdCached(@Nullable String raw) {
        if (raw == null || raw.isEmpty()) return null;
        Optional<net.minecraft.resources.Identifier> cached = stringIds.get(raw);
        if (cached != null) return cached.orElse(null);
        Optional<net.minecraft.resources.Identifier> parsed =
                stringIds.computeIfAbsent(raw, s -> Optional.ofNullable(McIds.tryParse(s)));
        return parsed == null ? null : parsed.orElse(null);
    }

    ScoreHolder holderForName(String name) {
        ScoreHolder h = scoreHolders.get(name);
        if (h != null) return h;
        return scoreHolders.computeIfAbsent(name, ScoreHolder::forNameOnly);
    }

    void clearScoreCache() {
        cacheEpoch.incrementAndGet();
        fastScoreThread = null;
        ScoreSlotCache fast = fastScoreCache;
        fastScoreCache = null;
        if (fast != null) {
            fast.clearAll();
        }
        ScoreSlotCache tl = tlScoreCache.get();
        if (tl != null) {
            tl.clearAll();
        }
        tlScoreCache.remove();
    }

    /** Clears all reload-sensitive caches on {@code /reload} while keeping bounded LRU instances alive. */
    void clearOnReload() {
        reloadEpoch.incrementAndGet();
        clearScoreCache();
        entityTypes.clear();
        selectors.clear();
        blockMatchers.clear();
        dynamicBlockMatchers.clear();
        biomeTags.clear();
        biomeKeys.clear();
        nbtPaths.clear();
        compiledPaths.clear();
        itemSpecs.clear();
        itemPredicates.clear();
        opaqueCommands.clear();
        macroCommands.clear();
        dataGetEntity.clear();
        polyMacroCaches.clear();
        macroSiteCaches.clear();
        templateSiteCaches.clear();
        actionMetaCache.clear();
        clearPredicateCaches();
    }

    void clearPredicateCaches() {
        namedPredicates.clear();
        predBiomeSets.clear();
        predBlockSets.clear();
        predEntityTypeSets.clear();
        predEntityNbt.clear();
        predEffectLists.clear();
        predInlineConds.clear();
        selectorPredicates.clear();
    }

    /** Releases every cached reference cleanly on {@code SERVER_STOPPED}. */
    void clearAll() {
        clearOnReload();
        scoreHolders.clear();
        resourceIds.clear();
        stringIds.clear();
        uuidParse.clear();
        transformations.clear();
    }

    static void clearHeadlessCaches() {
        HEADLESS_FALLBACK.clearAll();
    }

    /**
     * Open-addressed direct {@link Score} handle cache validated against
     * {@link CachedServerScoreboard#mcfjit$getGeneration()} and {@link ServerRuntimeCaches#cacheEpoch}.
     * <p>
     * Fixes stale reference retention: {@link #ensureValid} zeroes ALL parallel arrays
     * ({@code holderStrs}, {@code objStrs}, {@code holders}, {@code objectives}, {@code scores},
     * {@code objCacheNames}, {@code objCacheVals}) so removed objectives/holders are never retained.
     */
    static final class ScoreSlotCache {
        private static final int CAP = 16384;
        private static final int MASK = CAP - 1;
        private static final int MAX_PROBE = 4;

        private static final int OBJ_CAP = 256;
        private static final int OBJ_MASK = OBJ_CAP - 1;
        private static final int GEN_BUMPS_BEFORE_SCRUB = 2048;

        private final ServerRuntimeCaches owner;
        long epoch = 0L;
        ServerScoreboard lastSb;
        long lastGen = Long.MIN_VALUE;
        int genBumpsSinceScrub = 0;

        final long[] slotGen = new long[CAP];
        final String[] holderStrs = new String[CAP];
        final String[] objStrs = new String[CAP];
        final ScoreHolder[] holders = new ScoreHolder[CAP];
        final Objective[] objectives = new Objective[CAP];
        final Score[] scores = new Score[CAP];
        final boolean[] tracked = new boolean[CAP];
        final boolean[] readOnly = new boolean[CAP];

        final long[] objSlotGen = new long[OBJ_CAP];
        final String[] objCacheNames = new String[OBJ_CAP];
        final Objective[] objCacheVals = new Objective[OBJ_CAP];

        ScoreSlotCache(ServerRuntimeCaches owner) {
            this.owner = owner;
            Arrays.fill(slotGen, Long.MIN_VALUE);
            Arrays.fill(objSlotGen, Long.MIN_VALUE);
        }

        void ensureValid(ServerScoreboard sb, long gen) {
            long ep = owner.cacheEpoch.get();
            if (this.epoch != ep || this.lastSb != sb) {
                clearAll();
                this.epoch = ep;
                this.lastSb = sb;
                this.lastGen = gen;
                return;
            }
            if (this.lastGen != gen) {
                // O(1) generation bump: slots tagged with older generations miss immediately without
                // zeroing 330 KB of parallel arrays on every mob death / score reset! Periodic scrub
                // every GEN_BUMPS_BEFORE_SCRUB bumps (plus clearScoreCache on objective removal/reload)
                // prevents dead entity references from lingering long-term.
                if (++this.genBumpsSinceScrub >= GEN_BUMPS_BEFORE_SCRUB || gen == Long.MIN_VALUE) {
                    clearAll();
                    this.epoch = ep;
                    this.lastSb = sb;
                }
                this.lastGen = gen;
            }
        }

        void clearAll() {
            Arrays.fill(holderStrs, null);
            Arrays.fill(objStrs, null);
            Arrays.fill(holders, null);
            Arrays.fill(objectives, null);
            Arrays.fill(scores, null);
            Arrays.fill(objCacheNames, null);
            Arrays.fill(objCacheVals, null);
            Arrays.fill(slotGen, Long.MIN_VALUE);
            Arrays.fill(objSlotGen, Long.MIN_VALUE);
            this.genBumpsSinceScrub = 0;
            this.lastSb = null;
            this.lastGen = Long.MIN_VALUE;
            this.epoch = 0L;
        }

        Objective getObjectiveFast(ServerScoreboard sb, String objName) {
            int idx = mix(objName.hashCode()) & OBJ_MASK;
            long curGen = this.lastGen;
            if (objSlotGen[idx] == curGen) {
                Objective cached = objCacheVals[idx];
                if (cached != null) {
                    String k = objCacheNames[idx];
                    if (k == objName || k.equals(objName)) return cached;
                }
            }
            Objective obj = sb.getObjective(objName);
            if (obj != null) {
                objCacheNames[idx] = objName;
                objCacheVals[idx] = obj;
                objSlotGen[idx] = curGen;
            }
            return obj;
        }

        int findSlot(String holder, String obj) {
            int base = mix(holder.hashCode() * 31 + obj.hashCode());
            long curGen = this.lastGen;
            for (int p = 0; p < MAX_PROBE; p++) {
                int idx = (base + p) & MASK;
                if (slotGen[idx] != curGen || scores[idx] == null) return -1;
                String hs = holderStrs[idx];
                String os = objStrs[idx];
                if ((hs == holder || hs.equals(holder)) && (os == obj || os.equals(obj))) {
                    return idx;
                }
            }
            return -1;
        }

        void put(String holderStr, String objStr, ScoreHolder holder, Objective obj, Score score, boolean isTracked) {
            int base = mix(holderStr.hashCode() * 31 + objStr.hashCode());
            int target = base & MASK;
            long curGen = this.lastGen;
            for (int p = 0; p < MAX_PROBE; p++) {
                int idx = (base + p) & MASK;
                if (slotGen[idx] != curGen || scores[idx] == null) {
                    target = idx;
                    break;
                }
                String hs = holderStrs[idx];
                String os = objStrs[idx];
                if ((hs == holderStr || hs.equals(holderStr)) && (os == objStr || os.equals(objStr))) {
                    target = idx;
                    break;
                }
            }
            holderStrs[target] = holderStr;
            objStrs[target] = objStr;
            holders[target] = holder;
            objectives[target] = obj;
            scores[target] = score;
            tracked[target] = isTracked;
            readOnly[target] = obj.getCriteria().isReadOnly();
            slotGen[target] = curGen;
        }

        private static int mix(int h) {
            h ^= (h >>> 16);
            return h;
        }
    }
}
