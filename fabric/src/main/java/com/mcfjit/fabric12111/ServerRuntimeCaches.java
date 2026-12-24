package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mojang.brigadier.CommandDispatcher;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.CommandCacheSlot;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedIdentityCache;
import com.mcfjit.runtime.BoundedReadCache;
import com.mcfjit.runtime.ScoreSlotTable;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.math.Transformation;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.core.Holder;
import net.minecraft.nbt.Tag;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.PermissionSet;
//? }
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

import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

/**
 * Server-scoped container owning EVERY bounded runtime cache and direct {@link ScoreSlotTable}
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
    private static final int FAST_DIRECT_MAP_MASK = 255;
    private record FastIdEntry(ResourceId key, net.minecraft.resources.Identifier val) {}
    private record FastHolderEntry(String key, ScoreHolder val) {}
    private final FastIdEntry[] fastResourceIds = new FastIdEntry[FAST_DIRECT_MAP_MASK + 1];
    private final FastHolderEntry[] fastScoreHolders = new FastHolderEntry[FAST_DIRECT_MAP_MASK + 1];

    final BoundedReadCache<String, ScoreHolder> scoreHolders = new BoundedReadCache<>(4096);
    final BoundedReadCache<ResourceId, net.minecraft.resources.Identifier> resourceIds = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, Optional<net.minecraft.resources.Identifier>> stringIds = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, ResourceId> parsedResourceIds = new BoundedReadCache<>(4096);

    // Selector & Entity caches
    final BoundedReadCache<String, Optional<UUID>> uuidParse = new BoundedReadCache<>(2048);
    final BoundedReadCache<ResourceId, Optional<EntityType<?>>> entityTypes = new BoundedReadCache<>(512);
    final BoundedReadCache<SelectorPlan, SelectorRuntimeOps.CompiledSelector> selectors = new BoundedReadCache<>(4096);
    final BoundedIdentityCache<NbtValue, Optional<Transformation>> transformationsByIdentity = new BoundedIdentityCache<>(2048);
    final BoundedReadCache<NbtValue, Optional<Transformation>> transformations = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, Optional<ItemInput>> itemSpecs = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, Predicate<ItemStack>> itemPredicates = new BoundedReadCache<>(2048);
    //? if >=1.20.5 {
    private record FastSlotRangeEntry(String key, @Nullable net.minecraft.world.inventory.SlotRange val) {}
    private record FastItemPredEntry(String key, Predicate<ItemStack> val) {}
    private static final int FAST_ITEM_MASK = 63;
    private final FastSlotRangeEntry[] fastSlotRanges = new FastSlotRangeEntry[FAST_ITEM_MASK + 1];
    private final FastItemPredEntry[] fastItemPreds = new FastItemPredEntry[FAST_ITEM_MASK + 1];

    @Nullable
    net.minecraft.world.inventory.SlotRange slotRangeCached(String spec) {
        int slot = spec.hashCode() & FAST_ITEM_MASK;
        FastSlotRangeEntry fast = fastSlotRanges[slot];
        if (fast != null && (fast.key == spec || fast.key.equals(spec))) {
            return fast.val;
        }
        net.minecraft.world.inventory.SlotRange sr = net.minecraft.world.inventory.SlotRanges.nameToIds(spec);
        fastSlotRanges[slot] = new FastSlotRangeEntry(spec, sr);
        return sr;
    }

    @Nullable
    Predicate<ItemStack> fastItemPredicateGet(String raw) {
        int slot = raw.hashCode() & FAST_ITEM_MASK;
        FastItemPredEntry fast = fastItemPreds[slot];
        if (fast != null && (fast.key == raw || fast.key.equals(raw))) {
            return fast.val;
        }
        Predicate<ItemStack> p = itemPredicates.get(raw);
        if (p != null) {
            fastItemPreds[slot] = new FastItemPredEntry(raw, p);
        }
        return p;
    }

    void fastItemPredicatePut(String raw, Predicate<ItemStack> pred) {
        int slot = raw.hashCode() & FAST_ITEM_MASK;
        fastItemPreds[slot] = new FastItemPredEntry(raw, pred);
    }
    //? }

    // Block & Biome caches
    final BoundedReadCache<BlockMatcher, BlockRuntimeOps.ResolvedBlockMatcher> blockMatchers = new BoundedReadCache<>(2048);
    final BoundedReadCache<String, BlockRuntimeOps.ResolvedBlockMatcher> dynamicBlockMatchers = new BoundedReadCache<>(2048);
    final BoundedIdentityCache<Object, Optional<BlockRuntimeOps.ResolvedBlockMatcher>> blockPredicateMatchers = new BoundedIdentityCache<>(2048);
    final BoundedReadCache<String, Optional<TagKey<Biome>>> biomeTags = new BoundedReadCache<>(512);
    final BoundedReadCache<String, Optional<ResourceKey<Biome>>> biomeKeys = new BoundedReadCache<>(512);

    // NBT Path & Literal caches
    final BoundedReadCache<String, NbtPathArgument.NbtPath> nbtPaths = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, CompiledPath> compiledPaths = new BoundedReadCache<>(4096);
    final BoundedReadCache<NbtValue, Tag> literalNbtTags = new BoundedReadCache<>(2048);

    // Command Dispatch & Macro caches
    final BoundedReadCache<String, CommandDispatchRuntimeOps.CachedCommandEntry> opaqueCommands = new BoundedReadCache<>(4096);
    final BoundedReadCache<String, CommandDispatchRuntimeOps.CachedCommandEntry> macroCommands = new BoundedReadCache<>(4096);
    final BoundedReadCache<Object, Tier4FusedMacroLine<CommandSourceStack>> packratTier4Lines = new BoundedReadCache<>(512);
    final BoundedReadCache<ResourceId, Optional<Tier4FusedMacroFunction<CommandSourceStack>>> packratTier4Functions = new BoundedReadCache<>(256);
    final BoundedReadCache<VanillaCommandPayload, CommandDispatchRuntimeOps.LinkedVanillaAction> actionMetaCache = new BoundedReadCache<>(2048);
    final BoundedReadCache<CommandCacheSlot, CommandDispatchRuntimeOps.CachedCommandEntry> cmdSlotCache = new BoundedReadCache<>(2048);

    // Cached function-compilation CommandSourceStack matching server.properties function-permission-level
    // Keyed by ServerFunctionManager + permissions so real MC (where getGameLoopSender() allocates fresh) still hits!
    //? if >=1.21.11 {
    record CachedFnComp(
            @Nullable ServerFunctionManager fnManager,
            @Nullable PermissionSet fnPerms,
            @Nullable CommandSourceStack compileSource
    ) {}
    //? } else {
    //record CachedFnComp(
    //        @Nullable ServerFunctionManager fnManager,
    //        int fnLevel,
    //        @Nullable CommandSourceStack compileSource
    //) {}
    //? }
    volatile CachedFnComp cachedFnComp;

    // Reload-scoped Universal Incremental Packrat + ASM Spine engine
    private volatile BrigadierIncrementalMacroEngine<CommandSourceStack> packratEngine;
    private volatile CommandDispatcher<CommandSourceStack> packratEngineDispatcher;
    private final Object packratEngineLock = new Object();

    BrigadierIncrementalMacroEngine<CommandSourceStack> getOrCreatePackratEngine(
            CommandDispatcher<CommandSourceStack> dispatcher,
            Mc121ArgUnpacker unpacker
    ) {
        BrigadierIncrementalMacroEngine<CommandSourceStack> eng = this.packratEngine;
        if (eng != null && this.packratEngineDispatcher == dispatcher) {
            return eng;
        }
        synchronized (packratEngineLock) {
            eng = this.packratEngine;
            if (eng != null && this.packratEngineDispatcher == dispatcher) {
                return eng;
            }
            boolean replacing = this.packratEngine != null;
            eng = BrigadierIncrementalMacroEngine.create(
                    dispatcher,
                    McPackratArgumentBindings.createRegistry(),
                    unpacker,
                    PackratEngineConfig.PRODUCTION
            );
            this.packratEngine = eng;
            this.packratEngineDispatcher = dispatcher;
            if (replacing) {
                this.packratTier4Lines.clear();
                this.packratTier4Functions.clear();
            }
            return eng;
        }
    }

    // Predicate caches
    //? if >=1.20.5 {
    final BoundedReadCache<ResourceId, Optional<Holder.Reference<LootItemCondition>>> namedPredicates = new BoundedReadCache<>(2048);
    //? } else {
    //final BoundedReadCache<ResourceId, Optional<LootItemCondition>> namedPredicates = new BoundedReadCache<>(2048);
    //? }
    final BoundedReadCache<List<String>, PredicateRuntimeBridge.ResolvedBiomeSet> predBiomeSets = new BoundedReadCache<>(512);
    final BoundedReadCache<PredicateSpecs.BlockSetSpec, PredicateRuntimeBridge.ResolvedBlockSet> predBlockSets = new BoundedReadCache<>(1024);
    final BoundedReadCache<PredicateSpecs.FluidSetSpec, PredicateRuntimeBridge.ResolvedFluidSet> predFluidSets = new BoundedReadCache<>(512);
    final BoundedReadCache<PredicateSpecs.EntityTypeSpec, PredicateRuntimeBridge.ResolvedEntityTypeSet> predEntityTypeSets = new BoundedReadCache<>(512);
    final BoundedReadCache<String, Predicate<Entity>> predEntityNbt = new BoundedReadCache<>(2048);
    //? if >=1.20.5 {
    final BoundedReadCache<List<String>, Optional<List<Holder<MobEffect>>>> predEffectLists = new BoundedReadCache<>(512);
    //? } else {
    //final BoundedReadCache<List<String>, Optional<List<MobEffect>>> predEffectLists = new BoundedReadCache<>(512);
    //? }
    final BoundedReadCache<String, Optional<LootItemCondition>> predInlineConds = new BoundedReadCache<>(2048);
    final BoundedReadCache<ResourceId, PredicateRuntimeBridge.CompiledNamedPredicate> selectorPredicates = new BoundedReadCache<>(2048);
    //? if >=1.21.5 {
    final BoundedIdentityCache<Object, Optional<PredicateRuntimeBridge.FastEquipmentCheck>> predFastEquip = new BoundedIdentityCache<>(1024);
    //? }

    // Server-scoped ScoreSlotTable (single-server-thread fast-path + ThreadLocal fallback, ZERO static strong refs!)
    private final ThreadLocal<ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score>> tlScoreCache =
            ThreadLocal.withInitial(() -> new ScoreSlotTable<>(cacheEpoch));
    private final Object fastScoreLock = new Object();
    private volatile Thread fastScoreThread;
    private volatile ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> fastScoreCache;

    ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> scoreCache() {
        Thread cur = Thread.currentThread();
        if (cur == fastScoreThread) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> fast = fastScoreCache;
            if (fast != null) return fast;
        }
        ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> c = tlScoreCache.get();
        if (fastScoreThread == null) {
            synchronized (fastScoreLock) {
                if (fastScoreThread == null) {
                    fastScoreCache = c;
                    fastScoreThread = cur;
                }
            }
        }
        return c;
    }

    boolean hasRetainedFastScoreCacheRefs() {
        return fastScoreThread != null || fastScoreCache != null;
    }

    @Nullable
    static ServerRuntimeCaches forServerOrNull(@Nullable MinecraftServer server) {
        if (server != null) {
            ServerJitManager mgr = ServerJitManager.get(server);
            if (mgr != null) return mgr.caches();
        }
        return null;
    }

    static ServerRuntimeCaches forServer(@Nullable MinecraftServer server) {
        ServerRuntimeCaches caches = forServerOrNull(server);
        return caches != null ? caches : HEADLESS_FALLBACK;
    }

    @Nullable
    static ServerRuntimeCaches forLevelOrNull(@Nullable ServerLevel level) {
        if (level != null) {
            MinecraftServer server = level.getServer();
            if (server != null) {
                ServerJitManager mgr = ServerJitManager.get(server);
                if (mgr != null) return mgr.caches();
            }
        }
        return null;
    }

    static ServerRuntimeCaches forLevel(@Nullable ServerLevel level) {
        ServerRuntimeCaches caches = forLevelOrNull(level);
        return caches != null ? caches : HEADLESS_FALLBACK;
    }

    @Nullable
    static ServerRuntimeCaches forStateOrNull(@Nullable JitExecState state, @Nullable ServerLevel level) {
        if (state != null) {
            if (state.runtimeHost instanceof ServerJitManager mgr && !mgr.isClosed()) {
                return mgr.caches();
            }
            if (state.runtimeHost instanceof TieredCallSiteRuntime<?, ?> rt) {
                ServerJitManager mgr = ServerJitManager.forRuntime(rt);
                if (mgr != null) return mgr.caches();
            }
            if (state.baseSource instanceof CommandSourceStack base && base.getServer() != null) {
                ServerJitManager mgr = ServerJitManager.get(base.getServer());
                if (mgr != null) return mgr.caches();
            }
        }
        return forLevelOrNull(level);
    }

    static ServerRuntimeCaches forState(@Nullable JitExecState state, @Nullable ServerLevel level) {
        ServerRuntimeCaches caches = forStateOrNull(state, level);
        return caches != null ? caches : HEADLESS_FALLBACK;
    }

    net.minecraft.resources.Identifier toMcId(ResourceId id) {
        int slot = id.hashCode() & FAST_DIRECT_MAP_MASK;
        FastIdEntry fast = fastResourceIds[slot];
        if (fast != null && (fast.key == id || fast.key.equals(id))) {
            return fast.val;
        }
        net.minecraft.resources.Identifier cached = resourceIds.get(id);
        if (cached == null) {
            cached = resourceIds.computeIfAbsent(id, McIds::toMcId);
        }
        if (cached != null) {
            fastResourceIds[slot] = new FastIdEntry(id, cached);
        }
        return cached;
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
        int slot = name.hashCode() & FAST_DIRECT_MAP_MASK;
        FastHolderEntry fast = fastScoreHolders[slot];
        if (fast != null && (fast.key == name || fast.key.equals(name))) {
            return fast.val;
        }
        ScoreHolder h = scoreHolders.get(name);
        if (h == null) {
            h = scoreHolders.computeIfAbsent(name, ScoreHolder::forNameOnly);
        }
        if (h != null) {
            fastScoreHolders[slot] = new FastHolderEntry(name, h);
        }
        return h;
    }

    void clearScoreCache() {
        cacheEpoch.incrementAndGet();
        ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> fast;
        synchronized (fastScoreLock) {
            fastScoreThread = null;
            fast = fastScoreCache;
            fastScoreCache = null;
        }
        if (fast != null) {
            fast.clearAll();
        }
        ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> tl = tlScoreCache.get();
        if (tl != null) {
            tl.clearAll();
        }
        tlScoreCache.remove();
        packratTier4Lines.clear();
        packratTier4Functions.clear();
    }

    /** Clears all reload-sensitive caches on {@code /reload} while keeping bounded LRU instances alive. */
    void clearOnReload() {
        reloadEpoch.incrementAndGet();
        clearScoreCache();
        entityTypes.clear();
        selectors.clear();
        blockMatchers.clear();
        dynamicBlockMatchers.clear();
        blockPredicateMatchers.clear();
        biomeTags.clear();
        biomeKeys.clear();
        nbtPaths.clear();
        compiledPaths.clear();
        itemSpecs.clear();
        itemPredicates.clear();
        //? if >=1.20.5 {
        java.util.Arrays.fill(fastSlotRanges, null);
        java.util.Arrays.fill(fastItemPreds, null);
        //? }
        opaqueCommands.clear();
        macroCommands.clear();
        packratTier4Lines.clear();
        packratTier4Functions.clear();
        cachedFnComp = null;
        synchronized (packratEngineLock) {
            packratEngine = null;
            packratEngineDispatcher = null;
        }
        actionMetaCache.clear();
        cmdSlotCache.clear();
        clearPredicateCaches();
    }

    void clearPredicateCaches() {
        reloadEpoch.incrementAndGet();
        namedPredicates.clear();
        predBiomeSets.clear();
        predBlockSets.clear();
        predFluidSets.clear();
        predEntityTypeSets.clear();
        predEntityNbt.clear();
        predEffectLists.clear();
        predInlineConds.clear();
        selectorPredicates.clear();
        //? if >=1.21.5 {
        predFastEquip.clear();
        //? }
    }

    /** Releases every cached reference cleanly on {@code SERVER_STOPPED}. */
    void clearAll() {
        clearOnReload();
        java.util.Arrays.fill(fastResourceIds, null);
        java.util.Arrays.fill(fastScoreHolders, null);
        scoreHolders.clear();
        resourceIds.clear();
        stringIds.clear();
        parsedResourceIds.clear();
        uuidParse.clear();
        transformationsByIdentity.clear();
        transformations.clear();
        literalNbtTags.clear();
    }

    static void clearHeadlessCaches() {
        HEADLESS_FALLBACK.clearAll();
    }
}
