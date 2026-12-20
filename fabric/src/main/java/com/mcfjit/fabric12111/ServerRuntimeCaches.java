package com.mcfjit.fabric12111;

import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedLruCache;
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
 * leaks across singleplayer world switches; every entry is bounded by {@link BoundedLruCache}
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

    // Score & Identifier caches
    final BoundedLruCache<String, ScoreHolder> scoreHolders = new BoundedLruCache<>(4096);
    final BoundedLruCache<ResourceId, net.minecraft.resources.Identifier> resourceIds = new BoundedLruCache<>(4096);
    final BoundedLruCache<String, Optional<net.minecraft.resources.Identifier>> stringIds = new BoundedLruCache<>(4096);

    // Selector & Entity caches
    private static final int FAST_SELECTOR_CAP = 512;
    private static final int FAST_SELECTOR_MASK = FAST_SELECTOR_CAP - 1;
    private record FastSelectorEntry(SelectorPlan plan, SelectorRuntimeOps.CompiledSelector compiled) {}
    private final FastSelectorEntry[] fastSelectors = new FastSelectorEntry[FAST_SELECTOR_CAP];

    final BoundedLruCache<String, Optional<UUID>> uuidParse = new BoundedLruCache<>(2048);
    final BoundedLruCache<ResourceId, Optional<EntityType<?>>> entityTypes = new BoundedLruCache<>(512);
    final BoundedLruCache<SelectorPlan, SelectorRuntimeOps.CompiledSelector> selectors = new BoundedLruCache<>(4096);
    final BoundedLruCache<NbtValue, Optional<Transformation>> transformations = new BoundedLruCache<>(2048);
    final BoundedLruCache<String, Optional<ItemInput>> itemSpecs = new BoundedLruCache<>(2048);
    final BoundedLruCache<String, Predicate<ItemStack>> itemPredicates = new BoundedLruCache<>(2048);

    // Block & Biome caches
    final BoundedLruCache<BlockMatcher, BlockRuntimeOps.ResolvedBlockMatcher> blockMatchers = new BoundedLruCache<>(2048);
    final BoundedLruCache<String, BlockRuntimeOps.ResolvedBlockMatcher> dynamicBlockMatchers = new BoundedLruCache<>(2048);
    final BoundedLruCache<String, Optional<TagKey<Biome>>> biomeTags = new BoundedLruCache<>(512);
    final BoundedLruCache<String, Optional<ResourceKey<Biome>>> biomeKeys = new BoundedLruCache<>(512);

    // NBT Path caches
    final BoundedLruCache<String, NbtPathArgument.NbtPath> nbtPaths = new BoundedLruCache<>(4096);
    final BoundedLruCache<String, CompiledPath> compiledPaths = new BoundedLruCache<>(4096);

    // Command Dispatch & Macro caches
    final BoundedLruCache<String, CommandDispatchRuntimeOps.CachedCommandEntry> opaqueCommands = new BoundedLruCache<>(4096);
    final BoundedLruCache<String, CommandDispatchRuntimeOps.CachedCommandEntry> macroCommands = new BoundedLruCache<>(4096);
    final BoundedLruCache<String, CommandDispatchRuntimeOps.ParsedDataGetEntity> dataGetEntity = new BoundedLruCache<>(2048);
    final BoundedLruCache<String, Optional<PolymorphicMacroCache<CommandSourceStack>>> polyMacroCaches = new BoundedLruCache<>(512);
    final BoundedLruCache<MacroTemplateSlot, CommandDispatchRuntimeOps.MacroSiteCache> macroSiteCaches = new BoundedLruCache<>(2048);

    // Predicate caches
    final BoundedLruCache<ResourceId, Optional<Holder.Reference<LootItemCondition>>> namedPredicates = new BoundedLruCache<>(2048);
    final BoundedLruCache<List<String>, PredicateRuntimeBridge.ResolvedBiomeSet> predBiomeSets = new BoundedLruCache<>(512);
    final BoundedLruCache<PredicateLowerer.BlockSetSpec, PredicateRuntimeBridge.ResolvedBlockSet> predBlockSets = new BoundedLruCache<>(1024);
    final BoundedLruCache<PredicateLowerer.EntityTypeSpec, PredicateRuntimeBridge.ResolvedEntityTypeSet> predEntityTypeSets = new BoundedLruCache<>(512);
    final BoundedLruCache<String, Predicate<Entity>> predEntityNbt = new BoundedLruCache<>(2048);
    final BoundedLruCache<List<String>, Optional<List<Holder<MobEffect>>>> predEffectLists = new BoundedLruCache<>(512);
    final BoundedLruCache<String, Optional<LootItemCondition>> predInlineConds = new BoundedLruCache<>(2048);
    final BoundedLruCache<ResourceId, PredicateRuntimeBridge.CompiledNamedPredicate> selectorPredicates = new BoundedLruCache<>(2048);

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

    SelectorRuntimeOps.CompiledSelector getOrCompileSelector(
            SelectorPlan plan,
            java.util.function.Function<SelectorPlan, SelectorRuntimeOps.CompiledSelector> compiler
    ) {
        int h = plan.hashCode();
        int slot = (h ^ (h >>> 16)) & FAST_SELECTOR_MASK;
        FastSelectorEntry entry = fastSelectors[slot];
        if (entry != null && entry.plan == plan) {
            return entry.compiled;
        }
        SelectorRuntimeOps.CompiledSelector cs = selectors.get(plan);
        if (cs == null) {
            cs = selectors.computeIfAbsent(plan, compiler);
        }
        fastSelectors[slot] = new FastSelectorEntry(plan, cs);
        return cs;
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
        clearScoreCache();
        Arrays.fill(fastSelectors, null);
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

        private final ServerRuntimeCaches owner;
        long epoch = 0L;
        ServerScoreboard lastSb;
        long lastGen = -1L;

        final String[] holderStrs = new String[CAP];
        final String[] objStrs = new String[CAP];
        final ScoreHolder[] holders = new ScoreHolder[CAP];
        final Objective[] objectives = new Objective[CAP];
        final Score[] scores = new Score[CAP];
        final boolean[] tracked = new boolean[CAP];
        final boolean[] readOnly = new boolean[CAP];

        final String[] objCacheNames = new String[OBJ_CAP];
        final Objective[] objCacheVals = new Objective[OBJ_CAP];

        ScoreSlotCache(ServerRuntimeCaches owner) {
            this.owner = owner;
        }

        void ensureValid(ServerScoreboard sb, long gen) {
            long ep = owner.cacheEpoch.get();
            if (this.epoch != ep || this.lastSb != sb || this.lastGen != gen) {
                Arrays.fill(holderStrs, null);
                Arrays.fill(objStrs, null);
                Arrays.fill(holders, null);
                Arrays.fill(objectives, null);
                Arrays.fill(scores, null);
                Arrays.fill(objCacheNames, null);
                Arrays.fill(objCacheVals, null);
                this.epoch = ep;
                this.lastSb = sb;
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
            this.lastSb = null;
            this.lastGen = -1L;
            this.epoch = 0L;
        }

        Objective getObjectiveFast(ServerScoreboard sb, String objName) {
            int idx = mix(objName.hashCode()) & OBJ_MASK;
            Objective cached = objCacheVals[idx];
            if (cached != null) {
                String k = objCacheNames[idx];
                if (k == objName || k.equals(objName)) return cached;
            }
            Objective obj = sb.getObjective(objName);
            if (obj != null) {
                objCacheNames[idx] = objName;
                objCacheVals[idx] = obj;
            }
            return obj;
        }

        int findSlot(String holder, String obj) {
            int base = mix(holder.hashCode() * 31 + obj.hashCode());
            for (int p = 0; p < MAX_PROBE; p++) {
                int idx = (base + p) & MASK;
                if (scores[idx] == null) return -1;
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
            for (int p = 0; p < MAX_PROBE; p++) {
                int idx = (base + p) & MASK;
                Score existing = scores[idx];
                if (existing == null) {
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
        }

        private static int mix(int h) {
            h ^= (h >>> 16);
            return h;
        }
    }
}
