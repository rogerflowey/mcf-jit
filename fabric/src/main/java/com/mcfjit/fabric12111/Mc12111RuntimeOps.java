package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorCommands;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.math.Transformation;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.CustomCommandExecutor;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.tags.TagKey;
import net.minecraft.util.Brightness;
import net.minecraft.util.Mth;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
//? }
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.entity.EntitySpawnReason;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//import net.minecraft.world.entity.MobSpawnType;
//? }
import net.minecraft.world.Container;
import net.minecraft.world.Difficulty;
import net.minecraft.world.entity.Attackable;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Leashable;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.Targeting;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.item.ItemEntity;
//? if >=1.21.11 {
import net.minecraft.world.entity.npc.villager.AbstractVillager;
//? } else {
//import net.minecraft.world.entity.npc.AbstractVillager;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.SlotRange;
import net.minecraft.world.inventory.SlotRanges;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.CommandStorage;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Real Minecraft 1.21.11 static bridge implementing the Orthogonal IR v2
 * {@link com.mcfjit.jit.abi.RuntimeAbiSpec} and declarative {@link OpRegistry} table.
 * <p>
 * Closes all 5 real-server &amp; Holdout-48 gaps natively:
 * <ol>
 *   <li><b>Gap 1</b>: O(1) generation-validated {@link ScoreSlotCache} direct {@link Score} handle cache
 *       (eliminating double HashMap lookups &amp; {@code ScoreAccess} allocations on 300+ unpromoted fake-player weights).</li>
 *   <li><b>Gap 2</b>: Dynamic parameterized {@code BLOCK_MATCHES_DYNAMIC}, native {@code SUMMON_ENTITY}, and {@code ENTITY_KILL}.</li>
 *   <li><b>Gap 3</b>: Native MC 1.21.2+ {@code ENTITY_ROTATE} with zero-allocation non-player fast path.</li>
 *   <li><b>Gap 4</b>: Native {@code CALL_FUNCTION_PRED} ({@code execute if/unless function}) and 16&sup3; {@link LevelChunkSection} block cache.</li>
 *   <li><b>Gap 5</b>: Direct Java field fast-paths for {@code data get entity}, {@code FromEntity}, {@code entityDataExists},
 *       and literal {@code @e[nbt={...}]} selectors without {@code Entity.saveWithoutId}.</li>
 * </ol>
 */
public final class Mc12111RuntimeOps {

    private static final int MACRO_CACHE_SHARDS = 16;
    private static final int MACRO_CACHE_PER_SHARD = 256;
    private static final int OPAQUE_CACHE_MAX = 4096;
    private static final int DATA_GET_ENTITY_CACHE_MAX = 2048;
    private static final int COMPILED_PATH_CACHE_MAX = 4096;
    private static final int MACRO_SITE_CACHE_SIZE = 32;
    private static final int MACRO_SITE_CACHE_MASK = MACRO_SITE_CACHE_SIZE - 1;

    /**
     * Explicit allowlist of provably non-reentrant Vanilla leaf command roots safe for direct
     * {@link Command#run} execution without {@link #runSynchronouslyInFreshContext}.
     * Excludes {@code advancement}, {@code function}, {@code execute}, {@code return},
     * advancement-triggering commands ({@code give}/{@code item}/{@code clear}/{@code damage}/
     * {@code kill}/{@code effect}/{@code recipe}/{@code ride}/{@code tp}/{@code teleport}/
     * {@code summon}/{@code loot}), and arbitrary modded commands.
     */
    private static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "me", "msg", "particle", "playsound", "random", "rotate",
            "say", "scoreboard", "seed", "setblock", "setworldspawn", "spawnpoint",
            "stopsound", "tag", "team", "teammsg", "tell", "tellraw",
            "time", "title", "tm", "w", "waypoint", "weather", "worldborder"
    );

    // Monotonic cache epoch incremented on /reload so ThreadLocal caches reset lazily with 0 locks
    private static volatile long CACHE_EPOCH = 1L;

    // Reusable per-reload caches
    private static final ConcurrentHashMap<String, ScoreHolder> SCORE_HOLDER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceId, Identifier> IDENTIFIER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Identifier> STRING_ID_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<UUID>> UUID_PARSE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceId, Optional<EntityType<?>>> ENTITY_TYPE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<SelectorPlan, CompiledSelector> SELECTOR_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<BlockMatcher, ResolvedBlockMatcher> BLOCK_MATCHER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ResolvedBlockMatcher> DYNAMIC_BLOCK_MATCHER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, NbtPathArgument.NbtPath> NBT_PATH_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, CompiledPath> COMPILED_PATH_CACHE = new ConcurrentHashMap<>(256);
    private static final ConcurrentHashMap<NbtValue, Transformation> TRANSFORMATION_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceId, Optional<Holder.Reference<LootItemCondition>>> PREDICATE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Predicate<ItemStack>> ITEM_PRED_CACHE = new ConcurrentHashMap<>();
    private static final ScoreArithKind[] SCORE_ARITH_VALUES = ScoreArithKind.values();
    private static final StorageOpKind[] STORAGE_OP_VALUES = StorageOpKind.values();

    static String firstCommandToken(String trimmedCmd) {
        if (trimmedCmd == null || trimmedCmd.isEmpty()) return "";
        int sp = trimmedCmd.indexOf(' ');
        return sp < 0 ? trimmedCmd : trimmedCmd.substring(0, sp);
    }

    static boolean isDirectLeafSafeRoot(String trimmedCmd) {
        return DIRECT_LEAF_SAFE_ROOTS.contains(firstCommandToken(trimmedCmd));
    }

    static final class CachedCommandEntry {
        final String trimmedCmd;
        final ContextChain<CommandSourceStack> chain;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;

        CachedCommandEntry(String trimmedCmd, ContextChain<CommandSourceStack> chain) {
            this.trimmedCmd = trimmedCmd;
            this.chain = chain;
            String root = firstCommandToken(trimmedCmd);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            CommandContext<CommandSourceStack> top = (chain != null
                    && chain.getStage() == ContextChain.Stage.EXECUTE
                    && chain.nextStage() == null)
                    ? chain.getTopContext() : null;
            Command<CommandSourceStack> cmd = top != null ? top.getCommand() : null;
            if (cmd != null && !(cmd instanceof CustomCommandExecutor<?>) && DIRECT_LEAF_SAFE_ROOTS.contains(root)) {
                this.directLeafCmd = cmd;
                this.directTopCtx = top;
                this.isDirectLeaf = true;
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
                this.isDirectLeaf = false;
            }
        }
    }

    private static final ConcurrentHashMap<String, CachedCommandEntry> OPAQUE_CMD_CACHE = new ConcurrentHashMap<>(256);
    private static final Map<String, ParsedDataGetEntity> DATA_GET_ENTITY_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ParsedDataGetEntity> eldest) {
                    return size() > DATA_GET_ENTITY_CACHE_MAX;
                }
            });

    @SuppressWarnings("unchecked")
    private static final ConcurrentHashMap<String, CachedCommandEntry>[] MACRO_CMD_CACHE = new ConcurrentHashMap[MACRO_CACHE_SHARDS];

    private static final ThreadLocal<ScoreSlotCache> TL_SCORE_CACHE = ThreadLocal.withInitial(ScoreSlotCache::new);
    // Single-server-thread fast-path avoids ThreadLocalMap probe on every score op (~3 ns saved per op!)
    private static volatile Thread FAST_SCORE_THREAD;
    private static ScoreSlotCache FAST_SCORE_CACHE;

    private static ScoreSlotCache scoreCache() {
        Thread cur = Thread.currentThread();
        if (cur == FAST_SCORE_THREAD) {
            ScoreSlotCache fast = FAST_SCORE_CACHE;
            if (fast != null) return fast;
        }
        ScoreSlotCache c = TL_SCORE_CACHE.get();
        if (FAST_SCORE_THREAD == null) {
            FAST_SCORE_CACHE = c;
            FAST_SCORE_THREAD = cur;
        }
        return c;
    }

    /** Package-private inspection helper for unit tests verifying shutdown GC release. */
    static boolean hasRetainedFastScoreCacheRefs() {
        return FAST_SCORE_THREAD != null || FAST_SCORE_CACHE != null;
    }

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static final ThreadLocal<DecimalFormat> TL_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);
        return df;
    });

    static {
        for (int i = 0; i < MACRO_CACHE_SHARDS; i++) {
            MACRO_CMD_CACHE[i] = new ConcurrentHashMap<>(64);
        }
    }

    public static void clearCaches() {
        CACHE_EPOCH++;
        // Release static strong references and thread-local score cache so stopped servers are GC'able!
        FAST_SCORE_THREAD = null;
        ScoreSlotCache fast = FAST_SCORE_CACHE;
        FAST_SCORE_CACHE = null;
        if (fast != null) {
            fast.clearAll();
        }
        ScoreSlotCache tlCache = TL_SCORE_CACHE.get();
        if (tlCache != null) {
            tlCache.clearAll();
        }
        TL_SCORE_CACHE.remove();
        SCORE_HOLDER_CACHE.clear();
        ENTITY_TYPE_CACHE.clear();
        SELECTOR_CACHE.clear();
        BLOCK_MATCHER_CACHE.clear();
        DYNAMIC_BLOCK_MATCHER_CACHE.clear();
        NBT_PATH_CACHE.clear();
        COMPILED_PATH_CACHE.clear();
        PREDICATE_CACHE.clear();
        ITEM_PRED_CACHE.clear();
        OPAQUE_CMD_CACHE.clear();
        DATA_GET_ENTITY_CACHE.clear();
        for (ConcurrentHashMap<String, CachedCommandEntry> shard : MACRO_CMD_CACHE) {
            shard.clear();
        }
        // === PREDICATE IR V2 ===
        PredicateRuntimeBridge.clearCaches();
        McfJitPredicateFastPathProvider.INSTANCE.clearCaches();
        // === VANILLA COMMAND COVERAGE ===
        VanillaCommandRuntimeOps.clearCaches();
    }

    public static long getFilteredEntityNbtReads() {
        return EntityNbtFilterBridge.getFilteredEntityNbtReads();
    }

    public static long getFilteredEntityNbtPredicates() {
        return EntityNbtFilterBridge.getFilteredEntityNbtPredicates();
    }

    public static long getUnfilteredEntityNbtFallbacks() {
        return EntityNbtFilterBridge.getUnfilteredEntityNbtFallbacks();
    }

    private Mc12111RuntimeOps() {}

    // =========================================================================
    // 1. SCOREBOARDS + GAP 1: O(1) DIRECT SCORE HANDLE CACHE
    // =========================================================================

    /**
     * Thread-local open-addressed direct {@link Score} handle cache validated against
     * {@link CachedServerScoreboard#mcfjit$getGeneration()} and {@link #CACHE_EPOCH}.
     * Zero allocations and single field read/write on hit (~3 ns vs ~100 ns double HashMap + ScoreAccess).
     */
    private static final class ScoreSlotCache {
        private static final int CAP = 16384; // power of 2; <10% load even for 1,600+ neural-net weights
        private static final int MASK = CAP - 1;
        private static final int MAX_PROBE = 4;

        private static final int OBJ_CAP = 256;
        private static final int OBJ_MASK = OBJ_CAP - 1;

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

        void ensureValid(ServerScoreboard sb, long gen) {
            long ep = CACHE_EPOCH;
            if (this.epoch != ep || this.lastSb != sb || this.lastGen != gen) {
                Arrays.fill(scores, null);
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

    private static ScoreHolder holderForName(String name) {
        ScoreHolder h = SCORE_HOLDER_CACHE.get(name);
        if (h == null) {
            h = ScoreHolder.forNameOnly(name);
            ScoreHolder prev = SCORE_HOLDER_CACHE.putIfAbsent(name, h);
            if (prev != null) return prev;
        }
        return h;
    }

    public static int getNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                return cache.scores[idx].value();
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null) return 0;
            ScoreHolder sh = holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return 0;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj));
            }
            return info.value();
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(holderForName(holder), obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            if (cache.findSlot(holder, objective) >= 0) {
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null) return false;
            ScoreHolder sh = holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return false;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj));
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && sb.getPlayerScoreInfo(holderForName(holder), obj) != null;
    }

    public static boolean isObjectiveWritable(ServerLevel level, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        return obj != null && !obj.getCriteria().isReadOnly();
    }

    public static void setNamedScore(ServerLevel level, String holder, String objective, int value) {
        setNamedScoreChecked(level, holder, objective, value);
    }

    public static boolean setNamedScoreChecked(ServerLevel level, String holder, String objective, int value) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                if (cache.readOnly[idx]) return false;
                Score s = cache.scores[idx];
                if (s.value() != value) {
                    s.value(value);
                    if (cache.tracked[idx]) {
                        csb.mcfjit$notifyScoreChanged(cache.holders[idx], cache.objectives[idx], s);
                    } else {
                        csb.mcfjit$markDirty();
                    }
                }
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null || obj.getCriteria().isReadOnly()) return false;
            ScoreHolder sh = holderForName(holder);
            sb.getOrCreatePlayerScore(sh, obj).set(value);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj));
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(holderForName(holder), obj).set(value);
        return true;
    }

    public static int resetNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(holderForName(holder), obj);
        return 1;
    }

    public static int getEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(entity, obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        return obj != null && sb.getPlayerScoreInfo(entity, obj) != null;
    }

    public static void setEntityScore(ServerLevel level, Entity entity, String objective, int value) {
        setEntityScoreChecked(level, entity, objective, value);
    }

    public static boolean setEntityScoreChecked(ServerLevel level, Entity entity, String objective, int value) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(entity, obj).set(value);
        return true;
    }

    public static int resetEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(entity, obj);
        return 1;
    }

    public static int enableNamedTrigger(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(holderForName(holder), obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    public static int enableEntityTrigger(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(entity, obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    static Objective getObjectiveCached(ServerScoreboard sb, String objName) {
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            return cache.getObjectiveFast(sb, objName);
        }
        return sb.getObjective(objName);
    }

    @SuppressWarnings("unchecked")
    public static void scoreOpComplex(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object dstSlotObj,
            int opOrdinal,
            Object rhsExprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        ScoreSlot dst = (ScoreSlot) dstSlotObj;
        ScoreArithKind kind = SCORE_ARITH_VALUES[opOrdinal];
        Expr rhs = (Expr) rhsExprObj;
        List<String> paramNames = (List<String>) paramNamesObj;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, dst.objective());
        if (obj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        List<ScoreHolder> dstHolders = resolveScoreHolders(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
        if (dstHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        // Exact Vanilla ScoreboardCommand.performOperation nested (dst x src) loop whenever RHS is a Score!
        if (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr
                && (kind == ScoreArithKind.ASSIGN || kind == ScoreArithKind.ADD || kind == ScoreArithKind.SUB
                || kind == ScoreArithKind.MUL || kind == ScoreArithKind.DIV || kind == ScoreArithKind.MOD
                || kind == ScoreArithKind.MIN || kind == ScoreArithKind.MAX || kind == ScoreArithKind.SWAP)) {
            if (obj.getCriteria().isReadOnly()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            Objective rhsObj = getObjectiveCached(sb, sr.slot().objective());
            if (rhsObj == null || (kind == ScoreArithKind.SWAP && rhsObj.getCriteria().isReadOnly())) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<ScoreHolder> srcHolders = resolveScoreHolders(sr.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
            if (srcHolders.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            int total = 0;
            for (int i = 0; i < dstHolders.size(); i++) {
                ScoreAccess dstAcc = sb.getOrCreatePlayerScore(dstHolders.get(i), obj);
                for (int j = 0; j < srcHolders.size(); j++) {
                    ScoreAccess srcAcc = sb.getOrCreatePlayerScore(srcHolders.get(j), rhsObj);
                    int av = dstAcc.get();
                    int bv = srcAcc.get();
                    switch (kind) {
                        case ASSIGN -> dstAcc.set(bv);
                        case ADD -> dstAcc.set(av + bv);
                        case SUB -> dstAcc.set(av - bv);
                        case MUL -> dstAcc.set(av * bv);
                        case DIV -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            dstAcc.set(Mth.floorDiv(av, bv));
                        }
                        case MOD -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            dstAcc.set(Mth.positiveModulo(av, bv));
                        }
                        case MIN -> dstAcc.set(Math.min(av, bv));
                        case MAX -> dstAcc.set(Math.max(av, bv));
                        case SWAP -> {
                            dstAcc.set(bv);
                            srcAcc.set(av);
                        }
                        default -> {}
                    }
                }
                total += dstAcc.get();
            }
            state.lastSuccess = true;
            state.lastResult = total;
            return;
        }

        boolean anySuccess = false;
        int lastVal = 0;
        for (int i = 0; i < dstHolders.size(); i++) {
            ScoreHolder h = dstHolders.get(i);
            switch (kind) {
                case GET -> {
                    ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(h, obj);
                    if (info != null) { anySuccess = true; lastVal = info.value(); }
                }
                case ENABLE -> {
                    if (obj.getCriteria() == ObjectiveCriteria.TRIGGER) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        if (acc.locked()) { acc.unlock(); anySuccess = true; lastVal++; }
                    }
                }
                case RESET -> {
                    sb.resetSinglePlayerScore(h, obj);
                    anySuccess = true;
                    lastVal++;
                }
                case SET, ASSIGN -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int v = toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    sb.getOrCreatePlayerScore(h, obj).set(v);
                    anySuccess = true;
                    lastVal = v;
                }
                case ADD -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = acc.get() + toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    acc.set(v); anySuccess = true; lastVal = v;
                }
                case SUB -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = acc.get() - toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    acc.set(v); anySuccess = true; lastVal = v;
                }
                case MUL -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = acc.get() * toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    acc.set(v); anySuccess = true; lastVal = v;
                }
                case DIV -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int r = toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        int v = Mth.floorDiv(acc.get(), r);
                        acc.set(v); anySuccess = true; lastVal = v;
                    }
                }
                case MOD -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int r = toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        int v = Mth.positiveModulo(acc.get(), r);
                        acc.set(v); anySuccess = true; lastVal = v;
                    }
                }
                case MIN -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = Math.min(acc.get(), toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    acc.set(v); anySuccess = true; lastVal = v;
                }
                case MAX -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = Math.max(acc.get(), toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    acc.set(v); anySuccess = true; lastVal = v;
                }
                case SWAP -> {}
            }
        }
        state.lastSuccess = anySuccess;
        state.lastResult = anySuccess ? lastVal : 0;
    }

    // =========================================================================
    // 2. SELECTORS (WITH GAP 5 DIRECT @e[nbt={...}] FAST-PATH) & RELATIONS
    // =========================================================================

    private record FastNbtFilter(boolean negated, Predicate<Entity> predicate) {}

    private static final EntityType<?>[] EMPTY_ENTITY_TYPES = new EntityType<?>[0];

    static final class CompiledSelector {
        final SelectorPlan plan;
        final boolean fastPath;
        final boolean worldLimited;
        final EntityType<?> positiveType;
        final List<EntityType<?>> excludedTypes;
        final List<TagKey<EntityType<?>>> positiveTypeTags;
        final List<TagKey<EntityType<?>>> excludedTypeTags;
        final boolean requireNoTags;
        final boolean requireAnyTag;
        final boolean hasPositiveName;
        final String positiveName;
        final List<String> excludedNames;
        final boolean hasGamemodeFilter;
        final int gamemodeAllowedMask;
        final boolean hasPositiveTeam;
        final String positiveTeam;
        final boolean requireAnyTeam;
        final List<String> excludedTeams;
        final boolean hasRotX;
        final float rotXMin;
        final float rotXMax;
        final boolean hasRotY;
        final float rotYMin;
        final float rotYMax;
        final boolean hasSelX;
        final double selX;
        final boolean hasSelY;
        final double selY;
        final boolean hasSelZ;
        final double selZ;
        final boolean hasDeltaBox;
        final double boxMinX, boxMinY, boxMinZ;
        final double boxMaxX, boxMaxY, boxMaxZ;
        final List<FastNbtFilter> nbtFilters;
        // === PREDICATE IR V2 ===
        final List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters;
        final EntitySelector vanillaSelector;
        // Lazily resolved member EntityTypes for positiveTypeTags.get(0) (cleared on /reload via CACHE_EPOCH)
        private volatile EntityType<?>[] primaryTypeTagMembers;

        CompiledSelector(SelectorPlan plan, boolean fastPath, boolean worldLimited,
                         EntityType<?> positiveType, List<EntityType<?>> excludedTypes,
                         List<TagKey<EntityType<?>>> positiveTypeTags,
                         List<TagKey<EntityType<?>>> excludedTypeTags,
                         boolean requireNoTags, boolean requireAnyTag,
                         boolean hasPositiveName, String positiveName, List<String> excludedNames,
                         boolean hasGamemodeFilter, int gamemodeAllowedMask,
                         boolean hasPositiveTeam, String positiveTeam, boolean requireAnyTeam, List<String> excludedTeams,
                         boolean hasRotX, float rotXMin, float rotXMax,
                         boolean hasRotY, float rotYMin, float rotYMax,
                         boolean hasSelX, double selX, boolean hasSelY, double selY, boolean hasSelZ, double selZ,
                         boolean hasDeltaBox, double boxMinX, double boxMinY, double boxMinZ,
                         double boxMaxX, double boxMaxY, double boxMaxZ,
                         List<FastNbtFilter> nbtFilters,
                         List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters,
                         EntitySelector vanillaSelector) {
            this.plan = plan;
            this.fastPath = fastPath;
            this.worldLimited = worldLimited;
            this.positiveType = positiveType;
            this.excludedTypes = excludedTypes;
            this.positiveTypeTags = positiveTypeTags;
            this.excludedTypeTags = excludedTypeTags;
            this.requireNoTags = requireNoTags;
            this.requireAnyTag = requireAnyTag;
            this.hasPositiveName = hasPositiveName;
            this.positiveName = positiveName;
            this.excludedNames = excludedNames;
            this.hasGamemodeFilter = hasGamemodeFilter;
            this.gamemodeAllowedMask = gamemodeAllowedMask;
            this.hasPositiveTeam = hasPositiveTeam;
            this.positiveTeam = positiveTeam;
            this.requireAnyTeam = requireAnyTeam;
            this.excludedTeams = excludedTeams;
            this.hasRotX = hasRotX;
            this.rotXMin = rotXMin;
            this.rotXMax = rotXMax;
            this.hasRotY = hasRotY;
            this.rotYMin = rotYMin;
            this.rotYMax = rotYMax;
            this.hasSelX = hasSelX;
            this.selX = selX;
            this.hasSelY = hasSelY;
            this.selY = selY;
            this.hasSelZ = hasSelZ;
            this.selZ = selZ;
            this.hasDeltaBox = hasDeltaBox;
            this.boxMinX = boxMinX;
            this.boxMinY = boxMinY;
            this.boxMinZ = boxMinZ;
            this.boxMaxX = boxMaxX;
            this.boxMaxY = boxMaxY;
            this.boxMaxZ = boxMaxZ;
            this.nbtFilters = nbtFilters;
            this.predicateFilters = predicateFilters;
            this.vanillaSelector = vanillaSelector;
        }

        EntityType<?>[] resolvePrimaryTypeTagMembers() {
            EntityType<?>[] cached = this.primaryTypeTagMembers;
            if (cached != null) return cached;
            if (positiveTypeTags.isEmpty()) {
                this.primaryTypeTagMembers = EMPTY_ENTITY_TYPES;
                return EMPTY_ENTITY_TYPES;
            }
            ArrayList<EntityType<?>> list = new ArrayList<>(8);
            for (Holder<EntityType<?>> h : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(positiveTypeTags.get(0))) {
                EntityType<?> et = h.value();
                if (!list.contains(et)) {
                    list.add(et);
                }
            }
            EntityType<?>[] arr = list.isEmpty() ? EMPTY_ENTITY_TYPES : list.toArray(EMPTY_ENTITY_TYPES);
            this.primaryTypeTagMembers = arr;
            return arr;
        }
    }

    static CompiledSelector compileSelector(SelectorPlan plan) {
        long epoch = CACHE_EPOCH;
        if (plan.runtimeCacheEpoch == epoch && plan.runtimeCache instanceof CompiledSelector inline) {
            return inline;
        }
        CompiledSelector cached = SELECTOR_CACHE.get(plan);
        if (cached == null) {
            cached = SELECTOR_CACHE.computeIfAbsent(plan, Mc12111RuntimeOps::buildCompiledSelector);
        }
        plan.runtimeCache = cached;
        plan.runtimeCacheEpoch = epoch;
        return cached;
    }

    private static int gamemodeBitForName(String name) {
        return switch (name) {
            case "survival" -> 1 << 0;
            case "creative" -> 1 << 1;
            case "adventure" -> 1 << 2;
            case "spectator" -> 1 << 3;
            default -> 0;
        };
    }

    private static int gamemodeBitForType(GameType gt) {
        return switch (gt) {
            case SURVIVAL -> 1 << 0;
            case CREATIVE -> 1 << 1;
            case ADVENTURE -> 1 << 2;
            case SPECTATOR -> 1 << 3;
        };
    }

    private static float[] parseWrappedRotationRange(String v) {
        try {
            int dots = v.indexOf("..");
            float rawMin, rawMax;
            if (dots < 0) {
                float f = Float.parseFloat(v);
                if (!Float.isFinite(f)) return null;
                rawMin = f;
                rawMax = f;
            } else {
                String lo = v.substring(0, dots).trim();
                String hi = v.substring(dots + 2).trim();
                if (lo.isEmpty() && hi.isEmpty()) return null;
                rawMin = lo.isEmpty() ? 0.0f : Float.parseFloat(lo);
                rawMax = hi.isEmpty() ? 359.0f : Float.parseFloat(hi);
                if (!Float.isFinite(rawMin) || !Float.isFinite(rawMax)) return null;
            }
            return new float[]{Mth.wrapDegrees(rawMin), Mth.wrapDegrees(rawMax)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String parseSelectorStringArg(String raw) {
        try {
            StringReader reader = new StringReader(raw);
            String s = reader.readString();
            reader.skipWhitespace();
            return reader.canRead() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static CompiledSelector buildCompiledSelector(SelectorPlan plan) {
        String raw = plan.rawSelector();
        boolean needsVanilla = false;
        boolean requireNoTags = false;
        boolean requireAnyTag = false;
        EntityType<?> positiveType = null;
        boolean hasPositiveType = false;
        List<EntityType<?>> excludedTypes = List.of();
        List<TagKey<EntityType<?>>> positiveTypeTags = List.of();
        List<TagKey<EntityType<?>>> excludedTypeTags = List.of();
        boolean hasPositiveName = false;
        String positiveName = null;
        List<String> excludedNames = List.of();
        boolean hasGamemodeFilter = false;
        boolean hasPositiveGamemode = false;
        boolean hasNegatedGamemode = false;
        int gamemodeAllowedMask = 0xF;
        boolean hasPositiveTeam = false;
        String positiveTeam = null;
        boolean requireAnyTeam = false;
        List<String> excludedTeams = List.of();
        boolean hasRotX = false;
        float rotXMin = 0f, rotXMax = 0f;
        boolean hasRotY = false;
        float rotYMin = 0f, rotYMax = 0f;
        boolean hasSelX = false, hasSelY = false, hasSelZ = false;
        double selX = 0.0, selY = 0.0, selZ = 0.0;
        boolean hasDx = false, hasDy = false, hasDz = false;
        double dx = 0.0, dy = 0.0, dz = 0.0;
        List<FastNbtFilter> nbtFilters = List.of();
        // === PREDICATE IR V2 ===
        List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters = List.of();

        if (raw.startsWith("@") && raw.length() > 2 && raw.charAt(2) == '[') {
            String inner = raw.substring(3, raw.length() - 1);
            int depth = 0;
            boolean inStr = false;
            char strQuote = 0;
            int start = 0;
            for (int i = 0; i <= inner.length(); i++) {
                char c = i < inner.length() ? inner.charAt(i) : ',';
                if (inStr) {
                    if (c == '\\' && i + 1 < inner.length()) { i++; continue; }
                    if (c == strQuote) inStr = false;
                    continue;
                }
                if (c == '"' || c == '\'') { inStr = true; strQuote = c; continue; }
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                else if (c == ',' && depth == 0) {
                    String part = inner.substring(start, i).trim();
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        String k = part.substring(0, eq).trim();
                        String v = part.substring(eq + 1).trim();
                        switch (k) {
                            case "type" -> {
                                if (plan.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                                        || plan.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                                        || plan.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER) {
                                    needsVanilla = true;
                                } else if (v.startsWith("!#")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        Identifier tid = parseIdentifierCached(v.substring(2).trim());
                                        if (tid == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTypeTags.isEmpty()) excludedTypeTags = new ArrayList<>(2);
                                            excludedTypeTags.add(TagKey.create(Registries.ENTITY_TYPE, tid));
                                        }
                                    }
                                } else if (v.startsWith("#")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        Identifier tid = parseIdentifierCached(v.substring(1).trim());
                                        if (tid == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (positiveTypeTags.isEmpty()) positiveTypeTags = new ArrayList<>(2);
                                            positiveTypeTags.add(TagKey.create(Registries.ENTITY_TYPE, tid));
                                        }
                                    }
                                } else if (v.startsWith("!")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        String norm = SelectorPlan.normalizeEntityType(v.substring(1).trim());
                                        Identifier tid = parseIdentifierCached(norm);
                                        EntityType<?> et = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                                        if (et == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTypes.isEmpty()) excludedTypes = new ArrayList<>(2);
                                            excludedTypes.add(et);
                                        }
                                    }
                                } else {
                                    if (hasPositiveType || !excludedTypes.isEmpty()
                                            || !positiveTypeTags.isEmpty() || !excludedTypeTags.isEmpty()) {
                                        needsVanilla = true;
                                    } else {
                                        hasPositiveType = true;
                                        String norm = SelectorPlan.normalizeEntityType(v);
                                        Identifier tid = parseIdentifierCached(norm);
                                        positiveType = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                                        if (positiveType == null) {
                                            needsVanilla = true;
                                        }
                                    }
                                }
                            }
                            case "tag" -> {
                                if (v.isEmpty()) {
                                    requireNoTags = true;
                                } else if (v.equals("!")) {
                                    requireAnyTag = true;
                                }
                            }
                            case "distance", "limit", "sort", "scores" -> {}
                            case "name" -> {
                                boolean neg = v.startsWith("!");
                                String body = neg ? v.substring(1).trim() : v;
                                String parsed = parseSelectorStringArg(body);
                                if (parsed == null) {
                                    needsVanilla = true;
                                } else if (neg) {
                                    if (hasPositiveName) {
                                        needsVanilla = true;
                                    } else {
                                        if (excludedNames.isEmpty()) excludedNames = new ArrayList<>(2);
                                        excludedNames.add(parsed);
                                    }
                                } else {
                                    if (hasPositiveName || !excludedNames.isEmpty()) {
                                        needsVanilla = true;
                                    } else {
                                        hasPositiveName = true;
                                        positiveName = parsed;
                                    }
                                }
                            }
                            case "gamemode" -> {
                                boolean neg = v.startsWith("!");
                                String gmName = neg ? v.substring(1).trim() : v;
                                int bit = gamemodeBitForName(gmName);
                                if (bit == 0) {
                                    needsVanilla = true;
                                } else if (neg) {
                                    if (hasPositiveGamemode) {
                                        needsVanilla = true;
                                    } else {
                                        hasGamemodeFilter = true;
                                        hasNegatedGamemode = true;
                                        gamemodeAllowedMask &= ~bit;
                                    }
                                } else {
                                    if (hasPositiveGamemode || hasNegatedGamemode) {
                                        needsVanilla = true;
                                    } else {
                                        hasGamemodeFilter = true;
                                        hasPositiveGamemode = true;
                                        gamemodeAllowedMask = bit;
                                    }
                                }
                            }
                            case "team" -> {
                                if (v.isEmpty()) {
                                    if (hasPositiveTeam || requireAnyTeam || !excludedTeams.isEmpty()) {
                                        needsVanilla = true;
                                    } else {
                                        hasPositiveTeam = true;
                                        positiveTeam = "";
                                    }
                                } else if (v.equals("!")) {
                                    if (hasPositiveTeam) {
                                        needsVanilla = true;
                                    } else {
                                        requireAnyTeam = true;
                                    }
                                } else if (v.startsWith("!")) {
                                    if (hasPositiveTeam) {
                                        needsVanilla = true;
                                    } else {
                                        String tname = parseSelectorStringArg(v.substring(1).trim());
                                        if (tname == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTeams.isEmpty()) excludedTeams = new ArrayList<>(2);
                                            excludedTeams.add(tname);
                                        }
                                    }
                                } else {
                                    if (hasPositiveTeam || requireAnyTeam || !excludedTeams.isEmpty()) {
                                        needsVanilla = true;
                                    } else {
                                        String tname = parseSelectorStringArg(v);
                                        if (tname == null) {
                                            needsVanilla = true;
                                        } else {
                                            hasPositiveTeam = true;
                                            positiveTeam = tname;
                                        }
                                    }
                                }
                            }
                            case "x_rotation" -> {
                                if (hasRotX) {
                                    needsVanilla = true;
                                } else {
                                    float[] mm = parseWrappedRotationRange(v);
                                    if (mm == null) {
                                        needsVanilla = true;
                                    } else {
                                        hasRotX = true;
                                        rotXMin = mm[0];
                                        rotXMax = mm[1];
                                    }
                                }
                            }
                            case "y_rotation" -> {
                                if (hasRotY) {
                                    needsVanilla = true;
                                } else {
                                    float[] mm = parseWrappedRotationRange(v);
                                    if (mm == null) {
                                        needsVanilla = true;
                                    } else {
                                        hasRotY = true;
                                        rotYMin = mm[0];
                                        rotYMax = mm[1];
                                    }
                                }
                            }
                            case "x" -> {
                                if (hasSelX) needsVanilla = true;
                                else {
                                    try { selX = Double.parseDouble(v); if (Double.isFinite(selX)) hasSelX = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "y" -> {
                                if (hasSelY) needsVanilla = true;
                                else {
                                    try { selY = Double.parseDouble(v); if (Double.isFinite(selY)) hasSelY = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "z" -> {
                                if (hasSelZ) needsVanilla = true;
                                else {
                                    try { selZ = Double.parseDouble(v); if (Double.isFinite(selZ)) hasSelZ = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dx" -> {
                                if (hasDx) needsVanilla = true;
                                else {
                                    try { dx = Double.parseDouble(v); if (Double.isFinite(dx)) hasDx = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dy" -> {
                                if (hasDy) needsVanilla = true;
                                else {
                                    try { dy = Double.parseDouble(v); if (Double.isFinite(dy)) hasDy = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dz" -> {
                                if (hasDz) needsVanilla = true;
                                else {
                                    try { dz = Double.parseDouble(v); if (Double.isFinite(dz)) hasDz = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "nbt" -> {
                                FastNbtFilter f = tryCompileFastNbtFilter(v);
                                if (f != null) {
                                    if (nbtFilters.isEmpty()) nbtFilters = new ArrayList<>(2);
                                    nbtFilters.add(f);
                                } else {
                                    needsVanilla = true;
                                }
                            }
                            // === PREDICATE IR V2 ===
                            case "predicate" -> {
                                PredicateRuntimeBridge.SelectorPredicateFilter pf =
                                        PredicateRuntimeBridge.tryParseSelectorPredicate(v);
                                if (pf != null) {
                                    if (predicateFilters.isEmpty()) predicateFilters = new ArrayList<>(2);
                                    predicateFilters.add(pf);
                                } else {
                                    needsVanilla = true;
                                }
                            }
                            default -> needsVanilla = true;
                        }
                    }
                    start = i + 1;
                }
            }
        }

        if (needsVanilla) {
            try {
                EntitySelectorParser parser = new EntitySelectorParser(new StringReader(raw), true);
                EntitySelector es = parser.parse();
                return new CompiledSelector(plan, false, es.isWorldLimited(), null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), es);
            } catch (Exception e) {
                return new CompiledSelector(plan, false, false, null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), null);
            }
        }

        boolean hasDeltaBox = hasDx || hasDy || hasDz;
        // Exact MC 1.21.11 EntitySelectorParser.createAabb(dx, dy, dz) math
        double bMinX = hasDeltaBox ? (dx < 0.0 ? dx : 0.0) : 0.0;
        double bMinY = hasDeltaBox ? (dy < 0.0 ? dy : 0.0) : 0.0;
        double bMinZ = hasDeltaBox ? (dz < 0.0 ? dz : 0.0) : 0.0;
        double bMaxX = hasDeltaBox ? ((dx < 0.0 ? 0.0 : dx) + 1.0) : 0.0;
        double bMaxY = hasDeltaBox ? ((dy < 0.0 ? 0.0 : dy) + 1.0) : 0.0;
        double bMaxZ = hasDeltaBox ? ((dz < 0.0 ? 0.0 : dz) + 1.0) : 0.0;

        // Exact Vanilla EntitySelector.isWorldLimited() parity: distance, x/y/z, or dx/dy/dz all set worldLimited=true.
        boolean worldLimited = plan.minDistance() != null || plan.maxDistance() != null
                || hasSelX || hasSelY || hasSelZ || hasDeltaBox;
        return new CompiledSelector(plan, true, worldLimited, positiveType,
                excludedTypes.isEmpty() ? List.of() : List.copyOf(excludedTypes),
                positiveTypeTags.isEmpty() ? List.of() : List.copyOf(positiveTypeTags),
                excludedTypeTags.isEmpty() ? List.of() : List.copyOf(excludedTypeTags),
                requireNoTags, requireAnyTag,
                hasPositiveName, positiveName, excludedNames.isEmpty() ? List.of() : List.copyOf(excludedNames),
                hasGamemodeFilter, gamemodeAllowedMask,
                hasPositiveTeam, positiveTeam, requireAnyTeam, excludedTeams.isEmpty() ? List.of() : List.copyOf(excludedTeams),
                hasRotX, rotXMin, rotXMax, hasRotY, rotYMin, rotYMax,
                hasSelX, selX, hasSelY, selY, hasSelZ, selZ,
                hasDeltaBox, bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ,
                nbtFilters, predicateFilters, null);
    }

    /**
     * Compiles literal {@code nbt={...}} / {@code nbt=!{...}} selector predicates using:
     * <ol>
     *   <li>Empty compound {@code {}} &rarr; instant {@code true} without calling {@code saveWithoutId}.</li>
     *   <li>Universal base-{@link Entity} primitive fields ({@code OnGround}, {@code Invulnerable}, {@code Fire},
     *       {@code Air}, {@code NoGravity}, {@code Silent}, {@code Glowing}, {@code Tags}, {@code UUID}) &rarr;
     *       zero-allocation direct checks matching {@code Entity.saveWithoutId} bit-for-bit.</li>
     *   <li>ALL remaining keys (any subclass/nested/modded NBT such as {@code VillagerData}, {@code Offers},
     *       {@code Inventory}, {@code SelectedItem}, {@code Item}, {@code Health}, {@code data}, etc.) &rarr;
     *       general {@link FilteringValueOutput} via {@link EntityNbtFilterBridge} + {@link NbtUtils#compareNbt},
     *       guaranteeing 100% bit-exact Vanilla {@link net.minecraft.advancements.criterion.NbtPredicate} parity
     *       without ever falling back to full unfiltered {@code Entity.saveWithoutId}!</li>
     * </ol>
     */
    private static FastNbtFilter tryCompileFastNbtFilter(String rawVal) {
        boolean negated = rawVal.startsWith("!");
        String snbt = negated ? rawVal.substring(1).trim() : rawVal;
        if (!snbt.startsWith("{") || !snbt.endsWith("}")) return null;
        CompoundTag cmp;
        try {
            cmp = parseCompoundTag(snbt);
        } catch (Exception e) {
            return null;
        }
        if (cmp.isEmpty()) return new FastNbtFilter(negated, e -> true);

        List<Predicate<Entity>> checks = new ArrayList<>(cmp.size());
        CompoundTag filteredRemainder = null;
        for (String key : compoundKeys(cmp)) {
            Tag expected = cmp.get(key);
            if (expected == null) return null;
            Predicate<Entity> baseCheck = compileBaseEntityNbtFieldCheck(key, expected);
            if (baseCheck != null) {
                checks.add(baseCheck);
            } else {
                if (filteredRemainder == null) filteredRemainder = new CompoundTag();
                filteredRemainder.put(key, expected);
            }
        }
        if (filteredRemainder != null && !filteredRemainder.isEmpty()) {
            final CompoundTag rem = filteredRemainder;
            if (rem.size() == 1) {
                final String singleKey = compoundKeys(rem).iterator().next();
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateSingle(e, rem, singleKey));
            } else {
                final Set<String> wantedKeys = Set.copyOf(compoundKeys(rem));
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateMulti(e, rem, wantedKeys));
            }
        }
        Predicate<Entity> combined = checks.size() == 1 ? checks.get(0) : e -> {
            for (int i = 0; i < checks.size(); i++) {
                if (!checks.get(i).test(e)) return false;
            }
            return true;
        };
        return new FastNbtFilter(negated, combined);
    }

    /**
     * Direct base-{@link Entity} primitive checks with 100% parity to {@code Entity.saveWithoutId(ValueOutput)}
     * and {@link NbtUtils#compareNbt}. Returns {@code null} for any non-base or ambiguous tag so the caller
     * routes it through general {@link FilteringValueOutput}.
     */
    private static Predicate<Entity> compileBaseEntityNbtFieldCheck(String key, Tag expected) {
        return switch (key) {
            case "OnGround" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = tagByte(bt);
                if (bv == 1) yield Entity::onGround;
                if (bv == 0) yield e -> !e.onGround();
                yield e -> false;
            }
            case "Invulnerable" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = tagByte(bt);
                if (bv == 1) yield Entity::isInvulnerable;
                if (bv == 0) yield e -> !e.isInvulnerable();
                yield e -> false;
            }
            case "NoGravity" -> {
                // Entity.saveWithoutId ONLY writes NoGravity when true (ByteTag 1b)
                if (expected instanceof ByteTag bt && tagByte(bt) == 1) yield Entity::isNoGravity;
                yield e -> false;
            }
            case "Silent" -> {
                // Entity.saveWithoutId ONLY writes Silent when true (ByteTag 1b)
                if (expected instanceof ByteTag bt && tagByte(bt) == 1) yield Entity::isSilent;
                yield e -> false;
            }
            case "Glowing" -> {
                // Entity.saveWithoutId ONLY writes Glowing when true (ByteTag 1b)
                if (expected instanceof ByteTag bt && tagByte(bt) == 1) yield Entity::hasGlowingTag;
                yield e -> false;
            }
            case "Fire" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = tagShort(st);
                yield e -> (short) e.getRemainingFireTicks() == want;
            }
            case "Air" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = tagShort(st);
                yield e -> (short) e.getAirSupply() == want;
            }
            case "UUID" -> {
                if (!(expected instanceof IntArrayTag ia) || ia.getAsIntArray().length != 4) yield e -> false;
                UUID wantUuid = UUIDUtil.uuidFromIntArray(ia.getAsIntArray());
                yield e -> wantUuid.equals(e.getUUID());
            }
            case "Tags" -> {
                if (!(expected instanceof ListTag lt) || lt.isEmpty()) yield null;
                String[] reqTags = new String[lt.size()];
                for (int i = 0; i < lt.size(); i++) {
                    if (!(lt.get(i) instanceof StringTag st)) yield null;
                    reqTags[i] = tagString(st);
                }
                yield e -> {
                    Set<String> tags = e.getTags();
                    if (tags.size() < reqTags.length) return false;
                    for (String req : reqTags) {
                        if (!tags.contains(req)) return false;
                    }
                    return true;
                };
            }
            default -> null;
        };
    }

    @SuppressWarnings("rawtypes")
    public static List selectEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            boolean snapshot
    ) {
        return selectEntitiesTyped(level, exec, x, y, z, (SelectorPlan) selectorPlanObj, snapshot);
    }

    static List<Entity> selectEntitiesTyped(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            SelectorPlan plan,
            boolean snapshot
    ) {
        CompiledSelector cs = compileSelector(plan);
        if (!cs.fastPath) {
            if (cs.vanillaSelector == null) return List.of();
            try {
                CommandSourceStack css = materializeSource(level, exec, x, y, z, 0f, 0f, 0,
                        level.dimension().identifier().toString(), CommandResultCallback.EMPTY);
                List<? extends Entity> found = cs.vanillaSelector.findEntities(css);
                if (found.isEmpty()) return List.of();
                return snapshot ? new ArrayList<>(found) : Collections.unmodifiableList(found);
            } catch (Exception e) {
                return List.of();
            }
        }

        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;

        switch (plan.base()) {
            case SELF -> {
                if (exec == null) return List.of();
                return matchesFast(level, exec, ox, oy, oz, cs) ? List.of(exec) : List.of();
            }
            case NAMED_ENTITY -> {
                Entity target = findByNameOrUuid(level, plan.namedTarget());
                if (target == null || !target.isAlive()) return List.of();
                return List.of(target);
            }
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                if (players.isEmpty()) return List.of();
                List<Entity> matched = new ArrayList<>(players.size());
                for (int i = 0; i < players.size(); i++) {
                    ServerPlayer p = players.get(i);
                    if (matchesFast(level, p, ox, oy, oz, cs)) {
                        matched.add(p);
                    }
                }
                return finalizeSelection(matched, plan, ox, oy, oz);
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                EntityType<?> positiveType = cs.positiveType;
                List<Entity> matched = new ArrayList<>();
                if (cs.worldLimited || level.getServer() == null) {
                    collectMatchingEntitiesInLevel(level, positiveType, plan.requiredTags(), ox, oy, oz, cs, matched);
                } else {
                    for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                        collectMatchingEntitiesInLevel(searchLevel, positiveType, plan.requiredTags(), ox, oy, oz, cs, matched);
                    }
                }
                return finalizeSelection(matched, plan, ox, oy, oz);
            }
        }
        return List.of();
    }

    private static void collectMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            List<Entity> out
    ) {
        boolean handledByIndex = false;
        if (TurboConfig.isEntityIndexEnabled()) {
            EntityIndexAccess idx = EntityIndexRegistry.get(searchLevel);
            if (idx != null && idx.isActive()) {
                if (positiveType != null) {
                    Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    out.add(e);
                                }
                            }
                        }
                    }
                } else if (!cs.positiveTypeTags.isEmpty()) {
                    handledByIndex = true;
                    Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                    if (tagBucket == null || !tagBucket.isEmpty()) {
                        EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                        int typeGroupTotal = idx.countTypeGroupEntities(members);
                        if (typeGroupTotal > 0) {
                            if (tagBucket != null && tagBucket.size() <= typeGroupTotal) {
                                for (Entity e : tagBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                        out.add(e);
                                    }
                                }
                            } else {
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null) continue;
                                    for (Entity e : tb) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                            out.add(e);
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (!requiredTags.isEmpty()) {
                    Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    out.add(e);
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!handledByIndex) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                    out.add(e);
                }
            }
        }
        if (cs.hasDeltaBox && (positiveType == null || positiveType == EntityType.ENDER_DRAGON)) {
            collectMatchingDragonParts(searchLevel, x, y, z, cs, out);
        }
    }

    private static void collectMatchingDragonParts(
            ServerLevel searchLevel, double x, double y, double z, CompiledSelector cs, List<Entity> out
    ) {
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = searchLevel.dragonParts();
        if (parts == null || parts.isEmpty()) return;
        for (Entity part : parts) {
            if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                out.add(part);
            }
        }
        //? } else {
        //EntityIndexAccess idx = TurboConfig.isEntityIndexEnabled() ? EntityIndexRegistry.get(searchLevel) : null;
        //if (idx != null && idx.isActive()) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return;
        //    for (Entity d : dragons) {
        //        if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
        //                    out.add(part);
        //                }
        //            }
        //        }
        //    }
        //    return;
        //}
        //List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons = searchLevel.getDragons();
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
        //            out.add(part);
        //        }
        //    }
        //}
        //? }
    }

    private static int countMatchingDragonParts(
            ServerLevel searchLevel, double x, double y, double z, CompiledSelector cs, int remainingCap
    ) {
        if (remainingCap <= 0) return 0;
        int found = 0;
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = searchLevel.dragonParts();
        if (parts == null || parts.isEmpty()) return 0;
        for (Entity part : parts) {
            if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                if (++found >= remainingCap) return found;
            }
        }
        return found;
        //? } else {
        //EntityIndexAccess idx = TurboConfig.isEntityIndexEnabled() ? EntityIndexRegistry.get(searchLevel) : null;
        //if (idx != null && idx.isActive()) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return 0;
        //    for (Entity d : dragons) {
        //        if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
        //                    if (++found >= remainingCap) return found;
        //                }
        //            }
        //        }
        //    }
        //    return found;
        //}
        //List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons = searchLevel.getDragons();
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
        //            if (++found >= remainingCap) return found;
        //        }
        //    }
        //}
        //return found;
        //? }
    }

    private static int countMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            int remainingCap
    ) {
        if (remainingCap <= 0) return 0;
        int found = 0;
        boolean handledByIndex = false;
        if (TurboConfig.isEntityIndexEnabled()) {
            EntityIndexAccess idx = EntityIndexRegistry.get(searchLevel);
            if (idx != null && idx.isActive()) {
                if (positiveType != null) {
                    Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                } else if (!cs.positiveTypeTags.isEmpty()) {
                    handledByIndex = true;
                    Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                    if (tagBucket == null || !tagBucket.isEmpty()) {
                        EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                        int typeGroupTotal = idx.countTypeGroupEntities(members);
                        if (typeGroupTotal > 0) {
                            if (tagBucket != null && tagBucket.size() <= typeGroupTotal) {
                                for (Entity e : tagBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                        if (++found >= remainingCap) return found;
                                    }
                                }
                            } else {
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null) continue;
                                    for (Entity e : tb) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                            if (++found >= remainingCap) return found;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else if (!requiredTags.isEmpty()) {
                    Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                    if (bucket != null) {
                        handledByIndex = true;
                        if (!bucket.isEmpty()) {
                            for (Entity e : bucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                }
            }
        }
        if (!handledByIndex) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs)) {
                    if (++found >= remainingCap) return found;
                }
            }
        }
        if (found < remainingCap && cs.hasDeltaBox && (positiveType == null || positiveType == EntityType.ENDER_DRAGON)) {
            found += countMatchingDragonParts(searchLevel, x, y, z, cs, remainingCap - found);
        }
        return found;
    }

    static boolean matchesFast(ServerLevel level, Entity e, double x, double y, double z, CompiledSelector cs) {
        SelectorPlan plan = cs.plan;
        if (cs.positiveType != null && e.getType() != cs.positiveType) {
            return false;
        }
        if (!cs.excludedTypes.isEmpty()) {
            EntityType<?> et = e.getType();
            for (int i = 0; i < cs.excludedTypes.size(); i++) {
                if (et == cs.excludedTypes.get(i)) return false;
            }
        }
        if (!cs.positiveTypeTags.isEmpty()) {
            EntityType<?> et = e.getType();
            for (int i = 0; i < cs.positiveTypeTags.size(); i++) {
                if (!et.is(cs.positiveTypeTags.get(i))) return false;
            }
        }
        if (!cs.excludedTypeTags.isEmpty()) {
            EntityType<?> et = e.getType();
            for (int i = 0; i < cs.excludedTypeTags.size(); i++) {
                if (et.is(cs.excludedTypeTags.get(i))) return false;
            }
        }
        if (cs.requireNoTags && !e.getTags().isEmpty()) {
            return false;
        }
        if (cs.requireAnyTag && e.getTags().isEmpty()) {
            return false;
        }
        if (!plan.requiredTags().isEmpty()) {
            Set<String> tags = e.getTags();
            for (String req : plan.requiredTags()) {
                if (!req.isEmpty() && !tags.contains(req)) return false;
            }
        }
        if (!plan.excludedTags().isEmpty()) {
            Set<String> tags = e.getTags();
            for (String exc : plan.excludedTags()) {
                if (!exc.isEmpty() && tags.contains(exc)) return false;
            }
        }
        if (cs.hasDeltaBox) {
            if (!e.getBoundingBox().intersects(
                    x + cs.boxMinX, y + cs.boxMinY, z + cs.boxMinZ,
                    x + cs.boxMaxX, y + cs.boxMaxY, z + cs.boxMaxZ)) {
                return false;
            }
        }
        if (plan.minDistance() != null || plan.maxDistance() != null) {
            double dx = e.getX() - x;
            double dy = e.getY() - y;
            double dz = e.getZ() - z;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (plan.minDistance() != null) {
                double min = plan.minDistance();
                if (distSq < min * min) return false;
            }
            if (plan.maxDistance() != null) {
                double max = plan.maxDistance();
                if (distSq > max * max) return false;
            }
        }
        if (cs.hasGamemodeFilter) {
            if (!(e instanceof ServerPlayer sp)) return false;
            //? if >=1.21.5 {
            GameType gt = sp.gameMode();
            //? } else {
            //GameType gt = sp.gameMode.getGameModeForPlayer();
            //? }
            if (gt == null || (cs.gamemodeAllowedMask & gamemodeBitForType(gt)) == 0) return false;
        }
        if (cs.hasPositiveTeam || cs.requireAnyTeam || !cs.excludedTeams.isEmpty()) {
            //? if <1.21.5 {
            //if (!(e instanceof LivingEntity)) return false;
            //? }
            PlayerTeam team = e.getTeam();
            String tname = team == null ? "" : team.getName();
            if (cs.hasPositiveTeam && !tname.equals(cs.positiveTeam)) return false;
            if (cs.requireAnyTeam && tname.isEmpty()) return false;
            for (int i = 0; i < cs.excludedTeams.size(); i++) {
                if (tname.equals(cs.excludedTeams.get(i))) return false;
            }
        }
        if (cs.hasRotX) {
            float rot = Mth.wrapDegrees(e.getXRot());
            if (cs.rotXMin > cs.rotXMax) {
                if (rot < cs.rotXMin && rot > cs.rotXMax) return false;
            } else {
                if (rot < cs.rotXMin || rot > cs.rotXMax) return false;
            }
        }
        if (cs.hasRotY) {
            float rot = Mth.wrapDegrees(e.getYRot());
            if (cs.rotYMin > cs.rotYMax) {
                if (rot < cs.rotYMin && rot > cs.rotYMax) return false;
            } else {
                if (rot < cs.rotYMin || rot > cs.rotYMax) return false;
            }
        }
        if (cs.hasPositiveName || !cs.excludedNames.isEmpty()) {
            String ename = e.getName().getString();
            if (cs.hasPositiveName && !ename.equals(cs.positiveName)) return false;
            for (int i = 0; i < cs.excludedNames.size(); i++) {
                if (ename.equals(cs.excludedNames.get(i))) return false;
            }
        }
        if (!plan.scoreFilters().isEmpty()) {
            ServerScoreboard sb = level.getScoreboard();
            for (var entry : plan.scoreFilters().entrySet()) {
                Objective obj = getObjectiveCached(sb, entry.getKey());
                if (obj == null) return false;
                ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(e, obj);
                if (info == null || !entry.getValue().matches(info.value())) return false;
            }
        }
        if (!cs.nbtFilters.isEmpty()) {
            for (int i = 0; i < cs.nbtFilters.size(); i++) {
                FastNbtFilter f = cs.nbtFilters.get(i);
                boolean hit = f.predicate().test(e);
                if (f.negated() ? hit : !hit) return false;
            }
        }
        // === PREDICATE IR V2 ===
        if (!cs.predicateFilters.isEmpty()) {
            for (int i = 0; i < cs.predicateFilters.size(); i++) {
                if (!PredicateRuntimeBridge.testSelectorPredicate(level, e, cs.predicateFilters.get(i))) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<Entity> finalizeSelection(List<Entity> matched, SelectorPlan plan, double x, double y, double z) {
        if (matched.isEmpty()) return List.of();
        if (matched.size() > 1) {
            switch (plan.sort()) {
                case NEAREST -> matched.sort(Comparator.comparingDouble(e -> e.distanceToSqr(x, y, z)));
                case FURTHEST -> matched.sort(Comparator.comparingDouble((Entity e) -> e.distanceToSqr(x, y, z)).reversed());
                case RANDOM -> Collections.shuffle(matched);
                case ARBITRARY -> {}
            }
        }
        Integer limit = plan.limit();
        if (limit != null && matched.size() > limit) {
            return new ArrayList<>(matched.subList(0, Math.max(0, limit)));
        }
        return matched;
    }

    /** Zero-allocation early-exit boolean check for {@code execute if/unless entity <selector>}. */
    public static boolean hasAnyEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        SelectorPlan plan = (SelectorPlan) selectorPlanObj;
        CompiledSelector cs = compileSelector(plan);
        if (!cs.fastPath || !cs.predicateFilters.isEmpty()) {
            return !selectEntitiesTyped(level, exec, x, y, z, plan, false).isEmpty();
        }
        Integer limit = plan.limit();
        if (limit != null && limit <= 0) {
            return false;
        }
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        return switch (plan.base()) {
            case SELF -> exec != null && matchesFast(level, exec, ox, oy, oz, cs);
            case NAMED_ENTITY -> {
                Entity target = findByNameOrUuid(level, plan.namedTarget());
                yield target != null && target.isAlive();
            }
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                for (int i = 0; i < players.size(); i++) {
                    if (matchesFast(level, players.get(i), ox, oy, oz, cs)) {
                        yield true;
                    }
                }
                yield false;
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    yield countMatchingEntitiesInLevel(level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, 1) > 0;
                }
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    if (countMatchingEntitiesInLevel(searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, 1) > 0) {
                        yield true;
                    }
                }
                yield false;
            }
        };
    }

    public static int countEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        SelectorPlan plan = (SelectorPlan) selectorPlanObj;
        CompiledSelector cs = compileSelector(plan);
        if (!cs.fastPath || !cs.predicateFilters.isEmpty()) {
            return selectEntitiesTyped(level, exec, x, y, z, plan, false).size();
        }
        Integer limit = plan.limit();
        int cap = (limit != null) ? Math.max(0, limit) : Integer.MAX_VALUE;
        if (cap == 0) return 0;
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        return switch (plan.base()) {
            case SELF -> (exec != null && matchesFast(level, exec, ox, oy, oz, cs)) ? 1 : 0;
            case NAMED_ENTITY -> {
                Entity target = findByNameOrUuid(level, plan.namedTarget());
                yield (target != null && target.isAlive()) ? 1 : 0;
            }
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                int count = 0;
                for (int i = 0; i < players.size(); i++) {
                    if (matchesFast(level, players.get(i), ox, oy, oz, cs)) {
                        if (++count >= cap) yield cap;
                    }
                }
                yield count;
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    yield countMatchingEntitiesInLevel(level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, cap);
                }
                int total = 0;
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    total += countMatchingEntitiesInLevel(searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, cap - total);
                    if (total >= cap) yield cap;
                }
                yield total;
            }
        };
    }

    public static Entity selectSingleEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        SelectorPlan plan = (SelectorPlan) selectorPlanObj;
        CompiledSelector cs = compileSelector(plan);
        if (cs.fastPath && plan.base() == SelectorPlan.SelectorBase.SELF) {
            double ox = cs.hasSelX ? cs.selX : x;
            double oy = cs.hasSelY ? cs.selY : y;
            double oz = cs.hasSelZ ? cs.selZ : z;
            return (exec != null && matchesFast(level, exec, ox, oy, oz, cs)) ? exec : null;
        }
        List<Entity> list = selectEntitiesTyped(level, exec, x, y, z, plan, false);
        return list.isEmpty() ? null : list.get(0);
    }

    @SuppressWarnings("unchecked")
    public static Entity resolveEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        return resolveEntityRef((EntityRef) entityRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
    }

    @SuppressWarnings("rawtypes")
    public static List resolveEntityRelation(
            ServerLevel level,
            Entity exec,
            Object relationObj,
            boolean snapshot
    ) {
        if (exec == null) return List.of();
        EntityRelation rel = (EntityRelation) relationObj;
        return switch (rel) {
            case PASSENGERS -> {
                List<Entity> ps = exec.getPassengers();
                if (ps.isEmpty()) yield List.of();
                yield snapshot ? new ArrayList<>(ps) : ps;
            }
            case VEHICLE -> {
                Entity v = exec.getVehicle();
                yield v == null ? List.of() : List.of(v);
            }
            case CONTROLLER -> {
                Entity c = exec.getControllingPassenger();
                yield c == null ? List.of() : List.of(c);
            }
            case OWNER -> {
                Entity o = (exec instanceof OwnableEntity oe) ? oe.getOwner() : null;
                yield o == null ? List.of() : List.of(o);
            }
            case ORIGIN -> {
                Entity o = (exec instanceof TraceableEntity te) ? te.getOwner() : null;
                yield o == null ? List.of() : List.of(o);
            }
            case ATTACKER -> {
                Entity a = (exec instanceof Attackable at) ? at.getLastAttacker() : null;
                yield a == null ? List.of() : List.of(a);
            }
            case TARGET -> {
                Entity t = (exec instanceof Targeting tg) ? tg.getTarget() : null;
                yield t == null ? List.of() : List.of(t);
            }
            case LEASHER -> {
                Entity l = (exec instanceof Leashable le) ? le.getLeashHolder() : null;
                yield l == null ? List.of() : List.of(l);
            }
        };
    }

    public static double getEntityX(Entity e) { return e == null ? 0.0 : e.getX(); }
    public static double getEntityY(Entity e) { return e == null ? 0.0 : e.getY(); }
    public static double getEntityZ(Entity e) { return e == null ? 0.0 : e.getZ(); }
    public static float getEntityYaw(Entity e) { return e == null ? 0.0f : e.getYRot(); }
    public static float getEntityPitch(Entity e) { return e == null ? 0.0f : e.getXRot(); }

    // =========================================================================
    // 3. DECOUPLED ENTITY FIELD READS / WRITES & SYNC FENCES (IR v2 + GAP 5)
    // =========================================================================

    @SuppressWarnings("unchecked")
    public static int readEntityField(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        Entity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        EntityFieldId field = (EntityFieldId) fieldIdObj;
        double raw = switch (field) {
            case POS_X -> target.getX();
            case POS_Y -> target.getY();
            case POS_Z -> target.getZ();
            case POS_XYZ -> 3.0;
            case ROT_YAW -> target.getYRot();
            case ROT_PITCH -> target.getXRot();
            case ROT_YP -> 2.0;
            case MOTION_X -> target.getDeltaMovement().x;
            case MOTION_Y -> target.getDeltaMovement().y;
            case MOTION_Z -> target.getDeltaMovement().z;
            case MOTION_XYZ -> 3.0;
            case HEALTH -> (target instanceof LivingEntity le) ? le.getHealth() : 0.0;
            case ABSORPTION -> (target instanceof LivingEntity le) ? le.getAbsorptionAmount() : 0.0;
            case DISPLAY_INTERPOLATION -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration() : 0.0;
            case DISPLAY_START_INTERPOLATION -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getTransformationInterpolationDelay() : 0.0;
            case DISPLAY_VIEW_RANGE -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getViewRange() : 0.0;
            case DISPLAY_BRIGHTNESS -> (target instanceof Display d && ((InvokerDisplay) d).mcfjit$getBrightnessOverride() != null)
                    ? ((InvokerDisplay) d).mcfjit$getBrightnessOverride().pack() : 0.0;
            case NO_GRAVITY -> target.isNoGravity() ? 1.0 : 0.0;
            case INVULNERABLE -> target.isInvulnerable() ? 1.0 : 0.0;
            case SILENT -> target.isSilent() ? 1.0 : 0.0;
            case GLOWING -> target.hasGlowingTag() ? 1.0 : 0.0;
            case ON_FIRE -> target.getRemainingFireTicks();
            case CUSTOM_NAME_VISIBLE -> target.isCustomNameVisible() ? 1.0 : 0.0;
            case TAGS -> target.getTags().size();
            case PASSENGERS -> target.getPassengers().size();
            case ON_GROUND -> target.onGround() ? 1.0 : 0.0;
            case AIR -> target.getAirSupply();
            case FALL_DISTANCE -> (float) target.fallDistance;
            //? if >=1.21.5 {
            case SELECTED_ITEM_SLOT -> (target instanceof Player p) ? p.getInventory().getSelectedSlot() : 0.0;
            //? } else {
            //case SELECTED_ITEM_SLOT -> (target instanceof Player p) ? p.getInventory().selected : 0.0;
            //? }
            case NO_AI -> (target instanceof Mob m && m.isNoAi()) ? 1.0 : 0.0;
            default -> 0.0;
        };
        // Non-living entities have no Health, non-mobs have no NoAI, non-players have no SelectedItemSlot,
        // non-displays have no display fields: mirror Vanilla `data get` failure on absent field.
        if ((field == EntityFieldId.HEALTH || field == EntityFieldId.ABSORPTION) && !(target instanceof LivingEntity)
                || (field == EntityFieldId.NO_AI && !(target instanceof Mob))
                || (field == EntityFieldId.SELECTED_ITEM_SLOT && !(target instanceof Player))
                || ((field == EntityFieldId.DISPLAY_INTERPOLATION || field == EntityFieldId.DISPLAY_START_INTERPOLATION
                        || field == EntityFieldId.DISPLAY_VIEW_RANGE || field == EntityFieldId.DISPLAY_BRIGHTNESS)
                        && !(target instanceof Display))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return 0;
        }
        int res = Mth.floor(raw * scale);
        state.lastSuccess = true;
        state.lastResult = res;
        return res;
    }

    /** Ultra-fast decoupled constant field write on an already-resolved entity local (ZERO selector lookup!). */
    public static void writeEntityLocalConstFieldNoSync(Entity target, Object fieldIdObj, Object constVal) {
        if (target != null) {
            applyEntityFieldWrite(target, (EntityFieldId) fieldIdObj, constVal);
        }
    }

    @SuppressWarnings("unchecked")
    public static void writeEntityLocalFieldNoSync(
            ServerLevel level,
            Entity target,
            Entity exec,
            double x, double y, double z,
            Object fieldIdObj,
            Object exprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        if (target == null) return;
        Object val = evalExpr((Expr) exprObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        applyEntityFieldWrite(target, (EntityFieldId) fieldIdObj, val);
    }

    @SuppressWarnings("unchecked")
    public static void writeEntityFieldNoSync(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object fieldIdObj,
            Object exprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        List<String> paramNames = (List<String>) paramNamesObj;
        Entity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, paramNames);
        if (target == null) return;
        Object val = evalExpr((Expr) exprObj, level, exec, x, y, z, macroArgs, paramNames);
        applyEntityFieldWrite(target, (EntityFieldId) fieldIdObj, val);
    }

    /** Explicit sync fence ({@link OpRegistry#ENTITY_SYNC}): entity setters in MC 1.21.11 already sync SynchedEntityData. */
    public static void syncEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        // Intentional no-op on MC 1.21.11 (RedundantFenceElimPass already coalesced fences to <= 1 per batch).
    }

    /** Fast-path explicit sync fence ({@link OpRegistry#ENTITY_LOCAL_SYNC}). */
    public static void syncEntityLocal(Entity target) {
        // Intentional no-op on MC 1.21.11.
    }

    static void applyEntityFieldWrite(Entity target, EntityFieldId field, Object val) {
        // Exact Vanilla EntityDataAccessor.setData() parity: players cannot be modified via entity data!
        if (target == null || target instanceof Player) {
            return;
        }
        switch (field) {
            case DISPLAY_TRANSFORMATION -> {
                if (target instanceof Display display) {
                    InvokerDisplay inv = (InvokerDisplay) display;
                    if (val instanceof NbtValue nv) {
                        Transformation t = TRANSFORMATION_CACHE.computeIfAbsent(nv, key -> {
                            Tag mcTag = irNbtToMcTag(key);
                            return Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result().orElse(null);
                        });
                        if (t != null) {
                            inv.mcfjit$setTransformation(t);
                        }
                    } else if (val instanceof Tag mcTag) {
                        Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result()
                                .ifPresent(inv::mcfjit$setTransformation);
                    }
                }
            }
            case DISPLAY_INTERPOLATION -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setTransformationInterpolationDuration(toInt(val));
                }
            }
            case DISPLAY_START_INTERPOLATION -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setTransformationInterpolationDelay(toInt(val));
                }
            }
            case DISPLAY_VIEW_RANGE -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setViewRange((float) toDouble(val));
                }
            }
            case DISPLAY_BRIGHTNESS -> {
                if (target instanceof Display display) {
                    InvokerDisplay inv = (InvokerDisplay) display;
                    if (val instanceof NbtValue.NbtCompound cmp) {
                        int b = cmp.get("block") != null ? cmp.get("block").asInt() : 0;
                        int s = cmp.get("sky") != null ? cmp.get("sky").asInt() : 0;
                        inv.mcfjit$setBrightnessOverride(new Brightness(b, s));
                    } else if (val instanceof CompoundTag cmp) {
                        int b = compoundIntOrZero(cmp, "block");
                        int s = compoundIntOrZero(cmp, "sky");
                        inv.mcfjit$setBrightnessOverride(new Brightness(b, s));
                    } else {
                        inv.mcfjit$setBrightnessOverride(Brightness.unpack(toInt(val)));
                    }
                }
            }
            case POS_XYZ -> {
                if (val instanceof double[] d && d.length == 3) {
                    target.setPos(d[0], d[1], d[2]);
                } else if (val instanceof ListTag lt && lt.size() == 3) {
                    target.setPos(toDouble(lt.get(0)), toDouble(lt.get(1)), toDouble(lt.get(2)));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 3) {
                    target.setPos(nl.get(0).asDouble(), nl.get(1).asDouble(), nl.get(2).asDouble());
                }
            }
            case POS_X -> target.setPos(toDouble(val), target.getY(), target.getZ());
            case POS_Y -> target.setPos(target.getX(), toDouble(val), target.getZ());
            case POS_Z -> target.setPos(target.getX(), target.getY(), toDouble(val));
            case ROT_YP -> {
                if (val instanceof double[] d && d.length == 2) {
                    target.setYRot((float) d[0]);
                    target.setXRot((float) d[1]);
                } else if (val instanceof float[] f && f.length == 2) {
                    target.setYRot(f[0]);
                    target.setXRot(f[1]);
                } else if (val instanceof ListTag lt && lt.size() == 2) {
                    target.setYRot((float) toDouble(lt.get(0)));
                    target.setXRot((float) toDouble(lt.get(1)));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 2) {
                    target.setYRot((float) nl.get(0).asDouble());
                    target.setXRot((float) nl.get(1).asDouble());
                }
            }
            case ROT_YAW -> target.setYRot((float) toDouble(val));
            case ROT_PITCH -> target.setXRot((float) toDouble(val));
            case MOTION_XYZ -> {
                if (val instanceof double[] d && d.length == 3) {
                    target.setDeltaMovement(d[0], d[1], d[2]);
                } else if (val instanceof ListTag lt && lt.size() == 3) {
                    target.setDeltaMovement(toDouble(lt.get(0)), toDouble(lt.get(1)), toDouble(lt.get(2)));
                } else if (val instanceof NbtValue.NbtList nl && nl.size() == 3) {
                    target.setDeltaMovement(nl.get(0).asDouble(), nl.get(1).asDouble(), nl.get(2).asDouble());
                }
            }
            case MOTION_X -> {
                Vec3 m = target.getDeltaMovement();
                target.setDeltaMovement(toDouble(val), m.y, m.z);
            }
            case MOTION_Y -> {
                Vec3 m = target.getDeltaMovement();
                target.setDeltaMovement(m.x, toDouble(val), m.z);
            }
            case MOTION_Z -> {
                Vec3 m = target.getDeltaMovement();
                target.setDeltaMovement(m.x, m.y, toDouble(val));
            }
            case HEALTH -> {
                if (target instanceof LivingEntity le) le.setHealth((float) toDouble(val));
            }
            case ABSORPTION -> {
                if (target instanceof LivingEntity le) le.setAbsorptionAmount((float) toDouble(val));
            }
            case NO_GRAVITY -> target.setNoGravity(toBool(val));
            case INVULNERABLE -> target.setInvulnerable(toBool(val));
            case SILENT -> target.setSilent(toBool(val));
            case GLOWING -> target.setGlowingTag(toBool(val));
            case ON_FIRE -> target.setRemainingFireTicks(toInt(val));
            case CUSTOM_NAME_VISIBLE -> target.setCustomNameVisible(toBool(val));
            case ON_GROUND -> target.setOnGround(toBool(val));
            case AIR -> target.setAirSupply(toInt(val));
            //? if >=1.21.5 {
            case FALL_DISTANCE -> target.fallDistance = toDouble(val);
            case SELECTED_ITEM_SLOT -> {
                if (target instanceof Player p) p.getInventory().setSelectedSlot(toInt(val));
            }
            //? } else {
            //case FALL_DISTANCE -> target.fallDistance = (float) toDouble(val);
            //case SELECTED_ITEM_SLOT -> {
            //    if (target instanceof Player p) p.getInventory().selected = toInt(val);
            //}
            //? }
            case NO_AI -> {
                if (target instanceof Mob m) m.setNoAi(toBool(val));
            }
            case CUSTOM_MERGE -> {
                if (val instanceof NbtValue.NbtCompound cmp) {
                    mergeEntityNbt(target, (CompoundTag) irNbtToMcTag(cmp));
                } else if (val instanceof CompoundTag mcCmp) {
                    mergeEntityNbt(target, mcCmp);
                }
            }
            case TAGS -> {
                if (val instanceof NbtValue.NbtList list) {
                    for (String old : new ArrayList<>(target.getTags())) target.removeTag(old);
                    for (NbtValue el : list.elements()) target.addTag(el.asString());
                } else if (val instanceof ListTag lt) {
                    for (String old : new ArrayList<>(target.getTags())) target.removeTag(old);
                    for (Tag el : lt) {
                        if (el instanceof StringTag st) target.addTag(tagString(st));
                    }
                }
            }
            default -> {}
        }
    }

    private static void mergeEntityNbt(Entity entity, CompoundTag patch) {
        if (entity instanceof Player) return;
        UUID savedUuid = entity.getUUID();
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        CompoundTag full = out.buildResult();
        full.merge(patch);
        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, entity.registryAccess(), full);
        entity.load(in);
        //? } else {
        //CompoundTag full = entity.saveWithoutId(new CompoundTag());
        //full.merge(patch);
        //entity.load(full);
        //? }
        entity.setUUID(savedUuid);
    }

    // =========================================================================
    // 4. TELEPORT, TAGS, SUMMON (GAP 2), ROTATE (GAP 3), KILL (GAP 2), IF FUNCTION (GAP 4)
    // =========================================================================

    static boolean teleportEntityInternal(
            Entity target, ServerLevel level, double tx, double ty, double tz, float yaw, float pitch
    ) {
        //? if >=1.21.2 {
        return target.teleportTo(level, tx, ty, tz, Set.of(), yaw, pitch, true);
        //? } else {
        //return target.teleportTo(level, tx, ty, tz, Set.of(), yaw, pitch);
        //? }
    }

    public static void teleportEntity(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            double tx, double ty, double tz,
            float tyaw, float tpitch,
            boolean hasRot
    ) {
        Entity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, null, List.of());
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (!Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        float yaw = Mth.wrapDegrees(hasRot ? tyaw : target.getYRot());
        float pitch = Mth.wrapDegrees(hasRot ? tpitch : target.getXRot());
        if (target instanceof ServerPlayer) {
            if (!teleportEntityInternal(target, level, tx, ty, tz, yaw, pitch)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        } else {
            if (target.level() == level) {
                target.setPos(tx, ty, tz);
                if (hasRot) {
                    target.setYRot(yaw);
                    target.setXRot(pitch);
                    target.setYHeadRot(yaw);
                }
            } else {
                if (!teleportEntityInternal(target, level, tx, ty, tz, yaw, pitch)) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
            }
        }
        applyPostTeleportState(target);
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    /**
     * Exact Vanilla {@code TeleportCommand.performTeleport} post-teleport state transitions:
     * clears vertical velocity and marks grounded for non-fall-flying entities, and stops mob navigation.
     */
    static void applyPostTeleportState(Entity target) {
        if (!(target instanceof LivingEntity le) || !le.isFallFlying()) {
            Vec3 dm = target.getDeltaMovement();
            if (dm.y != 0.0) {
                target.setDeltaMovement(dm.x, 0.0, dm.z);
            }
            target.setOnGround(true);
        }
        if (target instanceof PathfinderMob mob) {
            mob.getNavigation().stop();
        }
    }

    /** Gap 2: Native {@code execute summon <entity_type> run ...} with zero-NBT fast-path for markers &amp; displays. */
    public static Entity summonEntity(
            JitExecState state,
            ServerLevel level,
            double x, double y, double z,
            Object entityTypeIdObj
    ) {
        BlockPos.MutableBlockPos bp = TL_MUTABLE_POS.get();
        bp.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (!Level.isInSpawnableBounds(bp)) return null;

        ResourceId typeId = (ResourceId) entityTypeIdObj;
        Optional<EntityType<?>> optType = ENTITY_TYPE_CACHE.get(typeId);
        if (optType == null) {
            optType = ENTITY_TYPE_CACHE.computeIfAbsent(typeId,
                    id -> BuiltInRegistries.ENTITY_TYPE.getOptional(toIdentifier(id)));
        }
        if (optType.isEmpty()) return null;
        EntityType<?> type = optType.get();
        if (!type.canSummon()) return null;
        //? if >=1.21.9 {
        if (level.getDifficulty() == Difficulty.PEACEFUL && !type.isAllowedInPeaceful()) return null;
        //? }

        //? if >=1.21.5 {
        Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        if (entity == null) return null;
        entity.snapTo(x, y, z, entity.getYRot(), entity.getXRot());
        if (entity instanceof Mob mob) {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        }
        //? } else if >=1.21.2 {
        //Entity entity = type.create(level, EntitySpawnReason.COMMAND);
        //if (entity == null) return null;
        //entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        //if (entity instanceof Mob mob) {
        //    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), EntitySpawnReason.COMMAND, null);
        //}
        //? } else {
        //Entity entity = type.create(level);
        //if (entity == null) return null;
        //entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        //if (entity instanceof Mob mob) {
        //    mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.COMMAND, null);
        //}
        //? }
        if (!level.tryAddFreshEntityWithPassengers(entity)) {
            return null;
        }
        return entity;
    }

    /** Gap 3: Native MC 1.21.2+ {@code /rotate <target> <yaw> <pitch>} with zero-alloc non-player fast-path and 1.21.1 fallback. */
    @SuppressWarnings("unchecked")
    public static void rotateEntity(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            float yaw, float pitch,
            boolean yawRel, boolean pitchRel,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        Entity target = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        //? if >=1.21.9 {
        if (target instanceof ServerPlayer) {
            float yArg = yawRel ? (yaw - target.getYRot()) : yaw;
            float xArg = pitchRel ? (pitch - target.getXRot()) : pitch;
            target.forceSetRotation(yArg, yawRel, xArg, pitchRel);
        } else {
            // Bit-exact with Entity.forceSetRotation -> PositionMoveRotation.calculateAbsolute, ZERO allocations!
            float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
            float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
            target.setYRot(newYaw);
            target.setYHeadRot(newYaw);
            target.setXRot(newPitch);
            target.setOldRot();
        }
        //? } else if >=1.21.2 {
        //float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
        //float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
        //if (target instanceof ServerPlayer) {
        //    target.forceSetRotation(newYaw, newPitch);
        //} else {
        //    target.setYRot(newYaw);
        //    target.setYHeadRot(newYaw);
        //    target.setXRot(newPitch);
        //    target.setOldRot();
        //}
        //? } else {
        //float newYaw = yawRel ? (target.getYRot() + (yaw - target.getYRot())) : yaw;
        //float newPitch = pitchRel ? (target.getXRot() + (pitch - target.getXRot())) : pitch;
        //if (target instanceof ServerPlayer) {
        //    target.teleportTo(level, target.getX(), target.getY(), target.getZ(), Set.of(), newYaw, newPitch);
        //} else {
        //    target.setYRot(newYaw);
        //    target.setYHeadRot(newYaw);
        //    target.setXRot(newPitch);
        //    target.yRotO = newYaw;
        //    target.xRotO = newPitch;
        //}
        //? }
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    /** Gap 2: Native {@code /kill [<target>]} matching {@code KillCommand.kill} exactly. */
    @SuppressWarnings("unchecked")
    public static void killEntities(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<Entity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            targets = selectEntitiesTyped(level, exec, x, y, z, ss.selector(), true);
        } else {
            Entity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
            targets = e == null ? List.of() : List.of(e);
        }
        int count = targets.size();
        for (int i = 0; i < count; i++) {
            //? if >=1.21.2 {
            targets.get(i).kill(level);
            //? } else {
            //targets.get(i).kill();
            //? }
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

    /** Gap 4: Native {@code execute if/unless function <id|#tag>} via JIT call sites. */
    public static boolean evalFunctionPredicate(
            JitExecState state,
            ServerLevel level,
            Object calleeObj
    ) {
        if (!(state.runtimeHost instanceof ServerJitManager mgr)) return false;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;
        return mgr.evalFunctionPredicate(
                (Callee) calleeObj, state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension);
    }

    public static void modifyTag(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String tag,
            boolean add
    ) {
        EntityRef ref = (EntityRef) targetRefObj;
        List<Entity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = (exec == null) ? List.of() : List.of(exec);
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            targets = selectEntitiesTyped(level, exec, x, y, z, ss.selector(), true);
        } else {
            Entity e = resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
            targets = e == null ? List.of() : List.of(e);
        }
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            boolean ok = add ? e.addTag(tag) : e.removeTag(tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    // =========================================================================
    // 5. BLOCKS (GAP 4 16^3 SECTION CACHE + GAP 2 DYNAMIC MATCHER), PREDICATES & ITEMS
    // =========================================================================

    private record ResolvedBlockMatcher(Block block, TagKey<Block> tag, Map<String, String> stateProps) {}

    private static ResolvedBlockMatcher resolveBlockMatcher(BlockMatcher bm) {
        ResolvedBlockMatcher cached = BLOCK_MATCHER_CACHE.get(bm);
        if (cached != null) return cached;
        return BLOCK_MATCHER_CACHE.computeIfAbsent(bm, Mc12111RuntimeOps::buildResolvedBlockMatcher);
    }

    private static ResolvedBlockMatcher buildResolvedBlockMatcher(BlockMatcher m) {
        Identifier id = toIdentifier(m.blockId());
        if (m.isTag()) {
            return new ResolvedBlockMatcher(null, TagKey.create(Registries.BLOCK, id), m.stateProps());
        }
        Block b = BuiltInRegistries.BLOCK.getOptional(id).orElse(null);
        return new ResolvedBlockMatcher(b, null, m.stateProps());
    }

    private static ResolvedBlockMatcher resolveDynamicBlockMatcher(String raw) {
        ResolvedBlockMatcher cached = DYNAMIC_BLOCK_MATCHER_CACHE.get(raw);
        if (cached != null) return cached;
        return DYNAMIC_BLOCK_MATCHER_CACHE.computeIfAbsent(raw, s -> {
            try {
                return buildResolvedBlockMatcher(BlockMatcher.parse(s.trim()));
            } catch (Exception e) {
                return new ResolvedBlockMatcher(null, null, Map.of());
            }
        });
    }

    /**
     * Gap 4: Intra-{@link LevelChunkSection} 16&sup3; block state cache in {@link JitExecState}.
     * Preserves exact Vanilla {@code Level.isLoaded} horizontal/vertical bounds and unloaded-chunk checks.
     * Returns {@code null} when out of bounds or chunk is unloaded.
     */
    private static BlockState getBlockStateCached(JitExecState state, ServerLevel level, int bx, int by, int bz) {
        if (bx < -30000000 || bx >= 30000000 || bz < -30000000 || bz >= 30000000 || level.isOutsideBuildHeight(by)) {
            return null;
        }
        int secX = bx >> 4;
        int secY = by >> 4;
        int secZ = bz >> 4;
        if (state != null && state.cachedChunkLevel == level
                && state.cachedSecX == secX && state.cachedSecY == secY && state.cachedSecZ == secZ) {
            LevelChunkSection sec = (LevelChunkSection) state.cachedChunkSection;
            return sec.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : sec.getBlockState(bx & 15, by & 15, bz & 15);
        }
        var chunkSource = level.getChunkSource();
        if (chunkSource == null) return null;
        LevelChunk chunk = chunkSource.getChunkNow(secX, secZ);
        if (chunk == null) return null;
        if (level.isDebug()) {
            BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
            pos.set(bx, by, bz);
            return chunk.getBlockState(pos);
        }
        int secIdx = chunk.getSectionIndex(by);
        LevelChunkSection[] sections = chunk.getSections();
        if (secIdx < 0 || secIdx >= sections.length) {
            return Blocks.AIR.defaultBlockState();
        }
        LevelChunkSection sec = sections[secIdx];
        if (state != null) {
            state.cachedChunkLevel = level;
            state.cachedSecX = secX;
            state.cachedSecY = secY;
            state.cachedSecZ = secZ;
            state.cachedChunkSection = sec;
        }
        return sec.hasOnlyAir() ? Blocks.AIR.defaultBlockState() : sec.getBlockState(bx & 15, by & 15, bz & 15);
    }

    private static boolean matchesResolvedBlock(BlockState blockState, ResolvedBlockMatcher rbm) {
        if (rbm.tag != null) {
            if (!blockState.is(rbm.tag)) return false;
        } else {
            if (rbm.block == null || !blockState.is(rbm.block)) return false;
        }
        if (!rbm.stateProps.isEmpty()) {
            for (var e : rbm.stateProps.entrySet()) {
                Property<?> prop = blockState.getBlock().getStateDefinition().getProperty(e.getKey());
                if (prop == null) return false;
                Optional<?> parsed = prop.getValue(e.getValue());
                if (parsed.isEmpty() || !Objects.equals(blockState.getValue(prop), parsed.get())) {
                    return false;
                }
            }
        }
        return true;
    }

    public static boolean checkBlock(JitExecState state, ServerLevel level, double x, double y, double z, Object blockMatcherObj) {
        BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        return matchesResolvedBlock(bs, resolveBlockMatcher((BlockMatcher) blockMatcherObj));
    }

    /** Gap 2: Parameterized macro {@code $execute if/unless block ~ ~ ~ $(ignored_blocks)} (non-barrier!). */
    public static boolean checkBlockDynamic(JitExecState state, ServerLevel level, double x, double y, double z, String rawMatcher) {
        if (rawMatcher == null || rawMatcher.isEmpty()) return false;
        BlockState bs = getBlockStateCached(state, level, Mth.floor(x), Mth.floor(y), Mth.floor(z));
        if (bs == null) return false;
        return matchesResolvedBlock(bs, resolveDynamicBlockMatcher(rawMatcher));
    }

    public static boolean isChunkLoaded(ServerLevel level, double x, double y, double z) {
        BlockPos.MutableBlockPos pos = TL_MUTABLE_POS.get();
        pos.set(Mth.floor(x), Mth.floor(y), Mth.floor(z));
        return level.isLoaded(pos);
    }

    public static boolean evalPredicateById(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object predIdObj
    ) {
        LootItemCondition cond;
        if (predIdObj instanceof PredicateCacheSlot slot) {
            long epoch = PredicateRuntimeBridge.reloadEpoch();
            Object cached = (slot.runtimeCacheEpoch == epoch) ? slot.runtimeCache : null;
            if (cached == PredicateRuntimeBridge.NOT_FOUND) return false;
            if (cached instanceof LootItemCondition c) {
                cond = c;
            } else {
                ResourceId predId = slot.resourceId();
                if (predId == null) {
                    slot.runtimeCache = PredicateRuntimeBridge.NOT_FOUND;
                    slot.runtimeCacheEpoch = epoch;
                    return false;
                }
                Optional<Holder.Reference<LootItemCondition>> opt = PREDICATE_CACHE.get(predId);
                if (opt == null) {
                    opt = PREDICATE_CACHE.computeIfAbsent(predId, id -> lookupNamedPredicate(level, id));
                }
                if (opt.isEmpty()) {
                    slot.runtimeCache = PredicateRuntimeBridge.NOT_FOUND;
                    slot.runtimeCacheEpoch = epoch;
                    return false;
                }
                cond = opt.get().value();
                slot.runtimeCache = cond;
                slot.runtimeCacheEpoch = epoch;
            }
        } else {
            ResourceId predId = (ResourceId) predIdObj;
            Optional<Holder.Reference<LootItemCondition>> opt = PREDICATE_CACHE.get(predId);
            if (opt == null) {
                opt = PREDICATE_CACHE.computeIfAbsent(predId, id -> lookupNamedPredicate(level, id));
            }
            if (opt.isEmpty()) return false;
            cond = opt.get().value();
        }
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, new Vec3(x, y, z))
                .withOptionalParameter(LootContextParams.THIS_ENTITY, exec)
                .create(LootContextParamSets.COMMAND);
        LootContext ctx = new LootContext.Builder(params).create(Optional.empty());
        ctx.pushVisitedElement(LootContext.createVisitedEntry(cond));
        return cond.test(ctx);
    }

    private static Optional<Holder.Reference<LootItemCondition>> lookupNamedPredicate(ServerLevel level, ResourceId id) {
        Identifier mcId = Identifier.tryBuild(id.namespace(), id.path());
        if (mcId == null) return Optional.empty();
        ResourceKey<LootItemCondition> key = ResourceKey.create(Registries.PREDICATE, mcId);
        return level.getServer().reloadableRegistries().lookup()
                .lookup(Registries.PREDICATE)
                .flatMap(reg -> reg.get(key));
    }

    public static int checkEntityItems(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String slotSpec,
            String itemPredRaw
    ) {
        SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
        if (slotRange == null) return 0;
        Predicate<ItemStack> pred = resolveItemPredicate(level, itemPredRaw);
        if (pred == null) return 0;

        EntityRef ref = (EntityRef) targetRefObj;
        List<Entity> targets;
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            targets = exec == null ? List.of() : List.of(exec);
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            targets = selectEntitiesTyped(level, exec, x, y, z, ss.selector(), false);
        } else {
            Entity e = resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
            targets = e == null ? List.of() : List.of(e);
        }

        int total = 0;
        var slotIds = slotRange.slots();
        for (int t = 0; t < targets.size(); t++) {
            Entity e = targets.get(t);
            for (int i = 0; i < slotIds.size(); i++) {
                SlotAccess sa = e.getSlot(slotIds.getInt(i));
                if (sa != null) {
                    ItemStack stack = sa.get();
                    if (!stack.isEmpty() && pred.test(stack)) {
                        total += stack.getCount();
                    }
                }
            }
        }
        return total;
    }

    public static int checkBlockItems(
            ServerLevel level,
            double bx, double by, double bz,
            String slotSpec,
            String itemPredRaw
    ) {
        SlotRange slotRange = SlotRanges.nameToIds(slotSpec);
        if (slotRange == null) return -1;
        Predicate<ItemStack> pred = resolveItemPredicate(level, itemPredRaw);
        if (pred == null) return -1;

        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!VanillaCommandRuntimeOps.isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof Container container)) return -1;

        int total = 0;
        var slotIds = slotRange.slots();
        for (int i = 0; i < slotIds.size(); i++) {
            int idx = slotIds.getInt(i);
            if (idx >= 0 && idx < container.getContainerSize()) {
                ItemStack stack = container.getItem(idx);
                if (!stack.isEmpty() && pred.test(stack)) {
                    total += stack.getCount();
                }
            }
        }
        return total;
    }

    static Predicate<ItemStack> resolveItemPredicate(ServerLevel level, String raw) {
        return ITEM_PRED_CACHE.computeIfAbsent(raw, s -> {
            try {
                CommandBuildContext ctx = Commands.createValidationContext(level.registryAccess());
                return ItemPredicateArgument.itemPredicate(ctx).parse(new StringReader(s));
            } catch (Exception e) {
                return stack -> false;
            }
        });
    }

    /** Direct base-Entity fast-path + universal {@link FilteringValueOutput} for {@code execute if data entity}. */
    public static boolean entityDataExists(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object pathObj
    ) {
        Entity e = resolveEntityRef((EntityRef) targetRefObj, level, exec, x, y, z, null, List.of());
        if (e == null) return false;
        CompiledPath path = (CompiledPath) pathObj;
        Boolean fast = tryFastEntityDataExists(e, path);
        if (fast != null) return fast;
        CompoundTag partial = saveEntityForDataExists(e, path);
        return readMcTagPath(partial, path) != null;
    }

    static String extractTopLevelKey(CompiledPath path) {
        if (path == null || path.isEmpty()) return null;
        String raw = path.rawPath();
        if (raw != null && !raw.isEmpty() && raw.charAt(0) == '\'') {
            return EntityNbtFilterBridge.extractTopLevelKey(raw);
        }
        if (path.segments().get(0) instanceof CompiledPath.PathSegment.FieldKey fk) {
            String key = fk.key();
            return (key == null || key.isEmpty()) ? null : key;
        }
        return null;
    }

    /**
     * Extracts all required top-level root keys for existence/matching checks ({@code if/unless data entity}),
     * including root compound filters like {@code {active_effects:[{id:"minecraft:strength"}]}}.
     */
    static Set<String> extractTopLevelKeysForMatch(CompiledPath path) {
        if (path == null) return null;
        if (path.isEmpty()) return Set.of();
        String single = extractTopLevelKey(path);
        if (single != null) return Set.of(single);
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc) {
            if (segs.size() == 1) {
                return fc.filter().keySet();
            }
            if (segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk && fk.key() != null && !fk.key().isEmpty()) {
                LinkedHashSet<String> merged = new LinkedHashSet<>(fc.filter().keySet());
                merged.add(fk.key());
                return merged;
            }
        }
        return EntityNbtFilterBridge.extractTopLevelKeysForMatch(path.rawPath());
    }

    static CompoundTag saveEntityForDataExists(Entity entity, CompiledPath path) {
        Set<String> keys = extractTopLevelKeysForMatch(path);
        if (keys == null) {
            return EntityNbtFilterBridge.saveUnfiltered(entity);
        }
        if (keys.isEmpty()) {
            if (entity instanceof AbstractVillager) {
                return EntityNbtFilterBridge.saveFilteredForRead(entity, Set.of());
            }
            return new CompoundTag();
        }
        if (keys.size() == 1) {
            return EntityNbtFilterBridge.saveForTopKey(entity, keys.iterator().next());
        }
        return EntityNbtFilterBridge.saveFilteredForRead(entity, keys);
    }

    static CompoundTag saveEntityForCompiledPath(Entity entity, CompiledPath path) {
        String single = extractTopLevelKey(path);
        if (single != null) {
            return EntityNbtFilterBridge.saveForTopKey(entity, single);
        }
        if (path != null && path.segments().size() >= 2
                && path.segments().get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc
                && path.segments().get(1) instanceof CompiledPath.PathSegment.FieldKey fk
                && fk.key() != null && !fk.key().isEmpty()) {
            if (fc.filter().isEmpty()) {
                return EntityNbtFilterBridge.saveForTopKey(entity, fk.key());
            }
            LinkedHashSet<String> merged = new LinkedHashSet<>(fc.filter().keySet());
            merged.add(fk.key());
            return merged.size() == 1
                    ? EntityNbtFilterBridge.saveForTopKey(entity, merged.iterator().next())
                    : EntityNbtFilterBridge.saveFilteredForRead(entity, merged);
        }
        return EntityNbtFilterBridge.saveUnfiltered(entity);
    }

    private static Boolean tryFastEntityDataExists(Entity e, CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) {
            return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
        }
        if (segs.size() == 1 && segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk) {
            return switch (fk.key()) {
                //? if >=1.21.5 {
                case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air", "UUID", "fall_distance" -> Boolean.TRUE;
                //? } else {
                //case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air", "UUID", "FallDistance" -> Boolean.TRUE;
                //? }
                case "NoGravity" -> e.isNoGravity();
                case "Silent" -> e.isSilent();
                case "Glowing" -> e.hasGlowingTag();
                case "Tags" -> !e.getTags().isEmpty();
                default -> null;
            };
        }
        if (segs.size() == 1 && segs.get(0) instanceof CompiledPath.PathSegment.FilteredCompound fc && fc.filter().isEmpty()) {
            return (e instanceof AbstractVillager) ? null : Boolean.TRUE;
        }
        return null;
    }

    /**
     * Direct base-{@link Entity} primitive extraction (plus hot {@link Display}/{@link Display.ItemDisplay}
     * paths) without {@code Entity.saveWithoutId}. All other paths fall through to {@link EntityNbtFilterBridge}.
     */
    static Tag tryFastReadEntityNbtPath(Entity e, CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        if (segs.isEmpty()) return null;
        if (!(segs.get(0) instanceof CompiledPath.PathSegment.FieldKey fk)) return null;
        String k = fk.key();
        if (segs.size() == 1) {
            return switch (k) {
                case "Pos" -> {
                    Entity veh = e.getVehicle();
                    ListTag lt = new ListTag();
                    lt.add(DoubleTag.valueOf(veh != null ? veh.getX() : e.getX()));
                    lt.add(DoubleTag.valueOf(e.getY()));
                    lt.add(DoubleTag.valueOf(veh != null ? veh.getZ() : e.getZ()));
                    yield lt;
                }
                case "Rotation" -> {
                    ListTag lt = new ListTag();
                    lt.add(FloatTag.valueOf(e.getYRot()));
                    lt.add(FloatTag.valueOf(e.getXRot()));
                    yield lt;
                }
                case "Motion" -> {
                    Vec3 m = e.getDeltaMovement();
                    ListTag lt = new ListTag();
                    lt.add(DoubleTag.valueOf(m.x));
                    lt.add(DoubleTag.valueOf(m.y));
                    lt.add(DoubleTag.valueOf(m.z));
                    yield lt;
                }
                case "OnGround" -> ByteTag.valueOf(e.onGround());
                case "Invulnerable" -> ByteTag.valueOf(e.isInvulnerable());
                case "NoGravity" -> e.isNoGravity() ? ByteTag.ONE : null;
                case "Silent" -> e.isSilent() ? ByteTag.ONE : null;
                case "Glowing" -> e.hasGlowingTag() ? ByteTag.ONE : null;
                case "Fire" -> ShortTag.valueOf((short) e.getRemainingFireTicks());
                case "Air" -> ShortTag.valueOf((short) e.getAirSupply());
                //? if >=1.21.5 {
                case "fall_distance" -> DoubleTag.valueOf(e.fallDistance);
                //? } else {
                //case "FallDistance" -> FloatTag.valueOf(e.fallDistance);
                //? }
                case "UUID" -> new IntArrayTag(UUIDUtil.uuidToIntArray(e.getUUID()));
                case "Tags" -> {
                    Set<String> tags = e.getTags();
                    if (tags.isEmpty()) yield null;
                    ListTag lt = new ListTag();
                    for (String t : tags) lt.add(StringTag.valueOf(t));
                    yield lt;
                }
                case "interpolation_duration" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getTransformationInterpolationDuration()) : null;
                case "start_interpolation" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getTransformationInterpolationDelay()) : null;
                case "view_range" -> (e instanceof Display d) ? FloatTag.valueOf(((InvokerDisplay) d).mcfjit$getViewRange()) : null;
                default -> null;
            };
        }
        if (segs.size() == 2 && segs.get(1) instanceof CompiledPath.PathSegment.Index idx) {
            int i = idx.index();
            return switch (k) {
                case "Pos" -> {
                    int pos = i < 0 ? 3 + i : i;
                    Entity veh = e.getVehicle();
                    yield pos == 0 ? DoubleTag.valueOf(veh != null ? veh.getX() : e.getX())
                            : (pos == 1 ? DoubleTag.valueOf(e.getY())
                            : (pos == 2 ? DoubleTag.valueOf(veh != null ? veh.getZ() : e.getZ()) : null));
                }
                case "Rotation" -> {
                    int pos = i < 0 ? 2 + i : i;
                    yield pos == 0 ? FloatTag.valueOf(e.getYRot())
                            : (pos == 1 ? FloatTag.valueOf(e.getXRot()) : null);
                }
                case "Motion" -> {
                    int pos = i < 0 ? 3 + i : i;
                    Vec3 m = e.getDeltaMovement();
                    yield pos == 0 ? DoubleTag.valueOf(m.x)
                            : (pos == 1 ? DoubleTag.valueOf(m.y)
                            : (pos == 2 ? DoubleTag.valueOf(m.z) : null));
                }
                case "UUID" -> {
                    int pos = i < 0 ? 4 + i : i;
                    if (pos < 0 || pos >= 4) yield null;
                    yield IntTag.valueOf(UUIDUtil.uuidToIntArray(e.getUUID())[pos]);
                }
                default -> null;
            };
        }
        // Gap 5: Direct ItemDisplay / ItemEntity `item.components."minecraft:custom_data"[...]` fast-path
        // (eliminates 22,944+ Entity.saveWithoutId calls in bookshelf bs.hitbox:get_block_shape!)
        if (segs.size() >= 3 && "item".equals(k)
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk1 && "components".equals(fk1.key())
                && segs.get(2) instanceof CompiledPath.PathSegment.FieldKey fk2
                && ("minecraft:custom_data".equals(fk2.key()) || "custom_data".equals(fk2.key()))) {
            ItemStack stack = null;
            if (e instanceof Display.ItemDisplay id) {
                SlotAccess sa = id.getSlot(0);
                if (sa != null) stack = sa.get();
            } else if (e instanceof ItemEntity ie) {
                stack = ie.getItem();
            }
            if (stack == null || stack.isEmpty()) return null;
            CustomData cd = stack.get(DataComponents.CUSTOM_DATA);
            if (cd == null) return null;
            CompoundTag customTag = cd.copyTag();
            if (segs.size() == 3) return customTag;
            CompiledPath tail = new CompiledPath(segs.subList(3, segs.size()), path.rawPath());
            return readMcTagPath(customTag, tail);
        }
        return null;
    }

    // =========================================================================
    // 6. COMMAND STORAGE & UNIFIED CAPTURE-RESULT SINK (IR v2 StateLoc)
    // =========================================================================

    public static boolean storageExists(ServerLevel level, Object nsObj, Object pathObj) {
        Identifier id = toIdentifier((ResourceId) nsObj);
        CompoundTag root = level.getServer().getCommandStorage().get(id);
        return readMcTagPath(root, (CompiledPath) pathObj) != null;
    }

    @SuppressWarnings("unchecked")
    public static void storageAccess(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object nsObj,
            Object pathObj,
            int opOrdinal,
            Object valueExprObj,
            double scale,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        ResourceId ns = (ResourceId) nsObj;
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrdinal];
        Identifier storageId = toIdentifier(ns);
        CommandStorage storage = level.getServer().getCommandStorage();
        CompoundTag root = storage.get(storageId);

        if (op == StorageOpKind.GET) {
            Tag found = readMcTagPath(root, path);
            if (found != null) {
                state.lastSuccess = true;
                state.lastResult = mcTagDataGetResult(found, scale);
            } else {
                state.lastSuccess = false;
                state.lastResult = 0;
            }
            return;
        }
        if (op == StorageOpKind.REMOVE) {
            boolean ok = removeMcTagPath(root, path);
            if (ok) storage.set(storageId, root);
            state.lastSuccess = ok;
            state.lastResult = ok ? 1 : 0;
            return;
        }

        List<String> paramNames = (List<String>) paramNamesObj;
        Tag val = evalMcNbtExpr((NbtValueExpr) valueExprObj, level, exec, x, y, z, macroArgs, paramNames);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        boolean ok = modifyMcTagPath(root, path, op, val, op == StorageOpKind.INSERT ? (int) scale : 0);
        if (ok) {
            storage.set(storageId, root);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void commitStoreSink(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object sinkLocObj,
            Object numTypeObj,
            double scale,
            int val
    ) {
        StateLoc sink = (StateLoc) sinkLocObj;
        NumericType numType = (NumericType) numTypeObj;
        switch (sink) {
            case StateLoc.Score st -> {
                if (st.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
                    setNamedScore(level, n.name(), st.slot().objective(), val);
                } else {
                    ServerScoreboard sb = level.getScoreboard();
                    Objective obj = getObjectiveCached(sb, st.slot().objective());
                    if (obj == null || obj.getCriteria().isReadOnly()) return;
                    List<ScoreHolder> holders = resolveScoreHolders(st.slot().holder(), level, exec, x, y, z, null, List.of());
                    for (int i = 0; i < holders.size(); i++) {
                        sb.getOrCreatePlayerScore(holders.get(i), obj).set(val);
                    }
                }
            }
            case StateLoc.Storage st -> {
                Identifier sid = toIdentifier(st.ns());
                CommandStorage storage = level.getServer().getCommandStorage();
                CompoundTag root = storage.get(sid);
                Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                if (modifyMcTagPath(root, st.path(), StorageOpKind.SET, boxed)) {
                    storage.set(sid, root);
                }
            }
            case StateLoc.EntityField ef -> {
                Entity e = resolveEntityRef(ef.entity(), level, exec, x, y, z, null, List.of());
                if (e != null) {
                    applyEntityFieldWrite(e, ef.field(), val * scale);
                }
            }
            case StateLoc.EntityPath ep -> {
                Entity e = resolveEntityRef(ep.entity(), level, exec, x, y, z, null, List.of());
                if (e != null && !(e instanceof Player)) {
                    UUID savedUuid = e.getUUID();
                    //? if >=1.21.6 {
                    TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, e.registryAccess());
                    e.saveWithoutId(out);
                    CompoundTag full = out.buildResult();
                    Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                    if (modifyMcTagPath(full, ep.path(), StorageOpKind.SET, boxed)) {
                        ValueInput in = TagValueInput.create(ProblemReporter.DISCARDING, e.registryAccess(), full);
                        e.load(in);
                        e.setUUID(savedUuid);
                    }
                    //? } else {
                    //CompoundTag full = e.saveWithoutId(new CompoundTag());
                    //Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                    //if (modifyMcTagPath(full, ep.path(), StorageOpKind.SET, boxed)) {
                    //    e.load(full);
                    //    e.setUUID(savedUuid);
                    //}
                    //? }
                }
            }
            case StateLoc.BlockPath bp -> VanillaCommandRuntimeOps.commitBlockPathStore(level, x, y, z, bp, numType, scale, val);
            case StateLoc.Bossbar bb -> VanillaCommandRuntimeOps.commitBossbarStore(level, bb, val);
            default -> {}
        }
    }

    // =========================================================================
    // 7. MACRO ARGUMENT BINDING & COERCION
    // =========================================================================

    @SuppressWarnings("unchecked")
    public static Object[] extractMacroArgs(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        List<String> targetParams = desc.targetParamNames();
        Object[] out = new Object[targetParams.size()];

        CompoundTag storageCmp = null;
        if (desc.argStorageNs() != null) {
            CompoundTag root = level.getServer().getCommandStorage().get(toIdentifier(desc.argStorageNs()));
            Tag raw = readMcTagPath(root, desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof CompoundTag cmp) {
                storageCmp = cmp;
            }
        }
        CompoundTag entityCmp = null;
        if (desc.argEntityTarget() != null) {
            Entity ent = resolveEntityRef(desc.argEntityTarget(), level, exec, x, y, z, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved;
                if (ep.isEmpty()) {
                    Set<String> needed = null;
                    List<String> boundNames = desc.boundArgNames();
                    for (int i = 0; i < targetParams.size(); i++) {
                        String pname = targetParams.get(i);
                        if (!boundNames.contains(pname)) {
                            if (needed == null) needed = new HashSet<>(targetParams.size());
                            needed.add(pname);
                        }
                    }
                    saved = needed == null ? new CompoundTag() : EntityNbtFilterBridge.saveFilteredForRead(ent, needed);
                } else {
                    saved = saveEntityForCompiledPath(ent, ep);
                }
                Tag raw = readMcTagPath(saved, ep);
                if (raw instanceof CompoundTag cmp) {
                    entityCmp = cmp;
                }
            }
        }

        List<String> boundNames = desc.boundArgNames();
        List<Expr> boundExprs = desc.boundArgExprs();

        for (int i = 0; i < targetParams.size(); i++) {
            String name = targetParams.get(i);
            Expr bound = null;
            for (int b = 0; b < boundNames.size() && b < boundExprs.size(); b++) {
                if (boundNames.get(b).equals(name)) {
                    bound = boundExprs.get(b);
                    break;
                }
            }
            if (bound != null) {
                out[i] = evalExpr(bound, level, exec, x, y, z, callerArgs, callerParams);
            } else if (storageCmp != null) {
                Tag t = storageCmp.get(name);
                out[i] = t == null ? null : mcTagToJava(t);
            } else if (entityCmp != null) {
                Tag t = entityCmp.get(name);
                out[i] = t == null ? null : mcTagToJava(t);
            }
        }
        return out;
    }

    public static int macroArgAsInt(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0;
        Object v = args[idx];
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NumericTag nt) return tagInt(nt);
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        Object v = args[idx];
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return tagDouble(nt);
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        Object v = args[idx];
        if (v instanceof Float f) return f;
        if (v instanceof Number n) return n.floatValue();
        if (v instanceof NumericTag nt) return tagFloat(nt);
        if (v instanceof NbtValue nv) return (float) nv.asDouble();
        return Float.parseFloat(String.valueOf(v));
    }

    public static String macroArgAsString(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return "";
        return stringifyMacroArg(args[idx]);
    }

    // =========================================================================
    // 8. VISUAL/AUDIO, ANNOTATED COMMANDS, OPAQUE FALLBACK, HYBRID MACRO LINE
    // =========================================================================

    public static void invokeVisualAudio(JitExecState state, ServerLevel level, int kindOrdinal, Object rawTextObj) {
        if (rawTextObj instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) rawTextObj, false);
        }
    }

    /**
     * Unified runtime entry point for precisely effect-annotated low/mid-frequency
     * Vanilla commands ({@code OpRegistry.ANNOTATED_OPAQUE_CMD}) using an inline callsite cache slot.
     */
    public static void invokeAnnotatedCommand(
            JitExecState state,
            ServerLevel level,
            Object cmdSlotOrStr,
            boolean invalidatesBlockCache
    ) {
        if (cmdSlotOrStr instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) cmdSlotOrStr, false);
        }
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    /**
     * Legacy ABI-compatible entry point for {@code OpRegistry.ANNOTATED_OPAQUE_CMD} accepting raw {@link String}.
     */
    public static void invokeAnnotatedCommand(
            JitExecState state,
            ServerLevel level,
            String rawCmd,
            boolean invalidatesBlockCache
    ) {
        executeCachedCommand(state, level, rawCmd, false);
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    public static void invokeOpaque(JitExecState state, ServerLevel level, Object rawTextObj) {
        if (rawTextObj instanceof CommandCacheSlot slot) {
            String trimmed = slot.trimmedCommand();
            if (trimmed.startsWith("data get entity ") && tryFastDataGetEntityDispatch(state, level, trimmed)) {
                return;
            }
            if (state.runtimeHost instanceof ServerJitManager mgr) {
                mgr.recordOpaqueFallback();
            }
            executeCachedCommandSlot(state, level, slot);
            state.invalidateBlockCache();
            return;
        }
        String rawText = (String) rawTextObj;
        if (tryFastDataGetEntityDispatch(state, level, rawText)) {
            return;
        }
        if (state.runtimeHost instanceof ServerJitManager mgr) {
            mgr.recordOpaqueFallback();
        }
        executeCachedCommand(state, level, rawText, false);
        state.invalidateBlockCache();
    }

    private static final class MacroSiteCache {
        final MacroSiteEntry[] table = new MacroSiteEntry[MACRO_SITE_CACHE_SIZE];
    }

    private static final class MacroSiteEntry {
        final Object k0;
        final Object k1;
        final Object payload;

        MacroSiteEntry(Object k0, Object k1, Object payload) {
            this.k0 = k0;
            this.k1 = k1;
            this.payload = payload;
        }
    }

    private record CachedMacroFnTarget(
            ResourceId targetId,
            boolean isTag,
            String storeHolder,
            String storeObj,
            boolean storeSuccessMode,
            Identifier argStorageId,
            CompiledPath argStoragePath,
            CompoundTag inlineArgTag,
            String rawExpanded
    ) {}

    private enum StorageMacroOpType {
        MODIFY_FROM_STORAGE,
        MODIFY_VALUE,
        REMOVE,
        GET,
        MERGE
    }

    private record CachedStorageOp(
            StorageMacroOpType opType,
            Identifier dstId,
            CompiledPath dstPath,
            StorageOpKind modifyKind,
            Identifier srcId,
            CompiledPath srcPath,
            Tag literalValue,
            boolean hasScale,
            double scale
    ) {}

    private enum ScoreMacroOpType {
        SET, ADD, REMOVE, GET, RESET
    }

    private record CachedScoreOp(
            ScoreMacroOpType opType,
            String holder,
            String objective,
            int amount
    ) {}

    private static boolean isImmutableMacroCacheKey(Object v) {
        return v instanceof String || v instanceof Number || v instanceof Boolean;
    }

    private static int mix32(int h) {
        h ^= (h >>> 16);
        h *= 0x85ebca6b;
        h ^= (h >>> 13);
        return h;
    }

    private static MacroSiteCache getOrCreateMacroSiteCache(MacroTemplateSlot slot) {
        long epoch = CACHE_EPOCH;
        if (slot.runtimeCacheEpoch == epoch && slot.runtimeCache instanceof MacroSiteCache c) {
            return c;
        }
        MacroSiteCache fresh = new MacroSiteCache();
        slot.runtimeCache = fresh;
        slot.runtimeCacheEpoch = epoch;
        return fresh;
    }

    @SuppressWarnings("unchecked")
    public static void invokeMacroTemplateLine(
            JitExecState state,
            ServerLevel level,
            Object rawTemplateObj,
            Object lineParamNamesObj,
            Object[] macroArgs,
            Object fnParamNamesObj
    ) {
        if (rawTemplateObj instanceof MacroTemplateSlot slot) {
            invokeMacroTemplateSlot(state, level, slot, macroArgs);
            return;
        }
        // Fallback for direct String callers (e.g. unit tests calling invokeMacroTemplateLine directly)
        String expanded = (String) rawTemplateObj;
        List<String> lineParams = (List<String>) lineParamNamesObj;
        List<String> fnParams = (List<String>) fnParamNamesObj;
        for (int i = 0; i < lineParams.size(); i++) {
            String pname = lineParams.get(i);
            int idx = fnParams.indexOf(pname);
            if (macroArgs != null && idx >= 0 && idx < macroArgs.length && macroArgs[idx] != null) {
                expanded = expanded.replace("$(" + pname + ")", stringifyMacroArg(macroArgs[idx]));
            }
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Object payload = resolveMacroPayload(execLevel, MacroTemplateSlot.TemplateKind.DYNAMIC_HEAD, expanded);
        executeMacroPayload(state, execLevel, payload);
    }

    private static void invokeMacroTemplateSlot(
            JitExecState state,
            ServerLevel level,
            MacroTemplateSlot slot,
            Object[] macroArgs
    ) {
        MacroSiteCache cache = getOrCreateMacroSiteCache(slot);
        int pCount = slot.paramCount();
        if (pCount == 1 && slot.allParamsResolved() && macroArgs != null) {
            int s0 = slot.paramSlot(0);
            if (s0 >= 0 && s0 < macroArgs.length) {
                Object a0 = macroArgs[s0];
                if (isImmutableMacroCacheKey(a0)) {
                    int bucket = mix32(a0.hashCode()) & MACRO_SITE_CACHE_MASK;
                    MacroSiteEntry entry = cache.table[bucket];
                    if (entry != null && entry.k1 == null && a0.equals(entry.k0)) {
                        ServerLevel execLevel = resolveMaterializedLevel(state, level);
                        executeMacroPayload(state, execLevel, entry.payload);
                        return;
                    }
                    String expanded = slot.expand(macroArgs, Mc12111RuntimeOps::stringifyMacroArg);
                    ServerLevel execLevel = resolveMaterializedLevel(state, level);
                    Object payload = resolveMacroPayload(execLevel, slot.kind(), expanded);
                    if (payload != null) {
                        cache.table[bucket] = new MacroSiteEntry(a0, null, payload);
                    }
                    executeMacroPayload(state, execLevel, payload);
                    return;
                }
            }
        } else if (pCount == 2 && slot.allParamsResolved() && macroArgs != null) {
            int s0 = slot.paramSlot(0);
            int s1 = slot.paramSlot(1);
            if (s0 >= 0 && s0 < macroArgs.length && s1 >= 0 && s1 < macroArgs.length) {
                Object a0 = macroArgs[s0];
                Object a1 = macroArgs[s1];
                if (isImmutableMacroCacheKey(a0) && isImmutableMacroCacheKey(a1)) {
                    int bucket = mix32(a0.hashCode() * 31 + a1.hashCode()) & MACRO_SITE_CACHE_MASK;
                    MacroSiteEntry entry = cache.table[bucket];
                    if (entry != null && entry.k1 != null && a0.equals(entry.k0) && a1.equals(entry.k1)) {
                        ServerLevel execLevel = resolveMaterializedLevel(state, level);
                        executeMacroPayload(state, execLevel, entry.payload);
                        return;
                    }
                    String expanded = slot.expand(macroArgs, Mc12111RuntimeOps::stringifyMacroArg);
                    ServerLevel execLevel = resolveMaterializedLevel(state, level);
                    Object payload = resolveMacroPayload(execLevel, slot.kind(), expanded);
                    if (payload != null) {
                        cache.table[bucket] = new MacroSiteEntry(a0, a1, payload);
                    }
                    executeMacroPayload(state, execLevel, payload);
                    return;
                }
            }
        }

        // General N-arg path: single-pass pre-sized StringBuilder expansion + direct-mapped site cache
        String expanded = slot.expand(macroArgs, Mc12111RuntimeOps::stringifyMacroArg);
        int bucket = mix32(expanded.hashCode()) & MACRO_SITE_CACHE_MASK;
        MacroSiteEntry entry = cache.table[bucket];
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        if (entry != null && entry.k1 == null && expanded.equals(entry.k0)) {
            executeMacroPayload(state, execLevel, entry.payload);
            return;
        }
        Object payload = resolveMacroPayload(execLevel, slot.kind(), expanded);
        if (payload != null) {
            cache.table[bucket] = new MacroSiteEntry(expanded, null, payload);
        }
        executeMacroPayload(state, execLevel, payload);
    }

    private static Object resolveMacroPayload(
            ServerLevel execLevel,
            MacroTemplateSlot.TemplateKind kind,
            String expanded
    ) {
        String s = expanded.trim();
        if (s.startsWith("/")) s = s.substring(1).trim();
        if (s.isEmpty()) return null;

        if (!s.contains("$(")) {
            switch (kind) {
                case FUNCTION_CALL -> {
                    CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(s);
                    if (fn != null) return fn;
                }
                case DATA_STORAGE -> {
                    CachedStorageOp st = tryParseCachedStorageOp(s);
                    if (st != null) return st;
                }
                case DATA_GET_ENTITY -> {
                    ParsedDataGetEntity dg = parseDataGetEntityCached(s);
                    if (dg.supported()) return dg;
                }
                case SCOREBOARD_PLAYERS -> {
                    CachedScoreOp sc = tryParseCachedScoreOp(s);
                    if (sc != null) return sc;
                }
                case DYNAMIC_HEAD -> {
                    CachedMacroFnTarget fn = tryParseCachedMacroFnTarget(s);
                    if (fn != null) return fn;
                    CachedStorageOp st = tryParseCachedStorageOp(s);
                    if (st != null) return st;
                    ParsedDataGetEntity dg = parseDataGetEntityCached(s);
                    if (dg.supported()) return dg;
                    CachedScoreOp sc = tryParseCachedScoreOp(s);
                    if (sc != null) return sc;
                }
                case GENERAL_COMMAND -> {
                    // Direct to Brigadier cached command entry without redundant fast-path probing
                }
            }
        }
        return lookupOrParseCommand(execLevel.getServer(), s, true);
    }

    private static void executeMacroPayload(JitExecState state, ServerLevel execLevel, Object payload) {
        if (payload == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (payload instanceof CachedCommandEntry entry) {
            executeCachedEntry(state, execLevel, entry);
            state.invalidateBlockCache();
            return;
        }
        if (payload instanceof CachedMacroFnTarget fn) {
            if (state.runtimeHost instanceof ServerJitManager mgr && executeCachedMacroFnTarget(mgr, state, execLevel, fn)) {
                mgr.recordMacroTemplateFastDispatch();
                return;
            }
            CachedCommandEntry fallback = lookupOrParseCommand(execLevel.getServer(), fn.rawExpanded(), true);
            executeCachedEntry(state, execLevel, fallback);
            state.invalidateBlockCache();
            return;
        }
        if (payload instanceof CachedStorageOp st) {
            executeCachedStorageOp(state, execLevel, st);
            if (state.runtimeHost instanceof ServerJitManager mgr) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof ParsedDataGetEntity dg) {
            executeParsedDataGetEntity(state, execLevel, dg);
            if (state.runtimeHost instanceof ServerJitManager mgr) mgr.recordMacroTemplateFastDispatch();
            return;
        }
        if (payload instanceof CachedScoreOp sc) {
            executeCachedScoreOp(state, execLevel, sc);
            if (state.runtimeHost instanceof ServerJitManager mgr) mgr.recordMacroTemplateFastDispatch();
        }
    }

    private static CachedMacroFnTarget tryParseCachedMacroFnTarget(String s) {
        String storeHolder = null;
        String storeObj = null;
        boolean storeSuccessMode = false;
        String work = s;
        if (work.startsWith("execute store ")) {
            int runIdx = work.indexOf(" run function ");
            if (runIdx < 0) return null;
            String prefix = work.substring("execute store ".length(), runIdx).trim();
            String[] parts = prefix.split("\\s+");
            if (parts.length != 4 || !parts[1].equals("score")) return null;
            if (parts[0].equals("result")) storeSuccessMode = false;
            else if (parts[0].equals("success")) storeSuccessMode = true;
            else return null;
            if (parts[2].startsWith("@") || parts[2].equals("*")) return null;
            storeHolder = parts[2];
            storeObj = parts[3];
            work = work.substring(runIdx + 5).trim();
        }
        if (!work.startsWith("function ")) return null;
        String rest = work.substring(9).trim();
        int sp = rest.indexOf(' ');
        String fnToken = sp < 0 ? rest : rest.substring(0, sp);
        if (fnToken.isEmpty()) return null;

        if (fnToken.startsWith("#")) {
            if (sp >= 0) return null;
            String tagStr = fnToken.substring(1);
            if (Identifier.tryParse(tagStr) == null) return null;
            try {
                return new CachedMacroFnTarget(ResourceId.parse(tagStr), true,
                        storeHolder, storeObj, storeSuccessMode, null, null, null, s);
            } catch (Exception e) {
                return null;
            }
        }

        if (Identifier.tryParse(fnToken) == null) return null;
        ResourceId fnId;
        try {
            fnId = ResourceId.parse(fnToken);
        } catch (Exception e) {
            return null;
        }

        Identifier argStorageId = null;
        CompiledPath argStoragePath = null;
        CompoundTag inlineArgTag = null;
        if (sp >= 0) {
            String tail = rest.substring(sp + 1).trim();
            if (tail.startsWith("with storage ")) {
                String stSpec = tail.substring(13).trim();
                int sp2 = stSpec.indexOf(' ');
                String nsTok = sp2 < 0 ? stSpec : stSpec.substring(0, sp2);
                argStorageId = parseIdentifierCached(nsTok);
                if (argStorageId == null) return null;
                try {
                    argStoragePath = sp2 < 0 ? CompiledPath.ROOT : parseCompiledPathCached(stSpec.substring(sp2 + 1).trim());
                } catch (Exception e) {
                    return null;
                }
            } else if (tail.startsWith("{")) {
                try {
                    inlineArgTag = parseCompoundTag(tail);
                } catch (Exception e) {
                    return null;
                }
            } else {
                return null;
            }
        }
        return new CachedMacroFnTarget(fnId, false, storeHolder, storeObj, storeSuccessMode,
                argStorageId, argStoragePath, inlineArgTag, s);
    }

    private static boolean executeCachedMacroFnTarget(
            ServerJitManager mgr,
            JitExecState state,
            ServerLevel execLevel,
            CachedMacroFnTarget fn
    ) {
        Entity exec = (Entity) state.matExecutor;
        if (fn.isTag()) {
            return mgr.tryInvokeTagFromRuntime(
                    fn.targetId(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ,
                    state.matYaw, state.matPitch,
                    state.matAnchor, state.matDimension,
                    fn.storeHolder(), fn.storeObj(), fn.storeSuccessMode());
        }
        CompoundTag argTag = fn.inlineArgTag();
        if (fn.argStorageId() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(fn.argStorageId());
            Tag raw = readMcTagPath(root, fn.argStoragePath());
            if (!(raw instanceof CompoundTag cmp)) return false;
            argTag = cmp;
        }
        ServerJitManager.ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fn.targetId(), state, execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension,
                argTag, fn.storeHolder(), fn.storeObj(), fn.storeSuccessMode(), false);
        return outcome != ServerJitManager.ExecOutcome.PRE_EXEC_FALLBACK;
    }

    private static CachedStorageOp tryParseCachedStorageOp(String s) {
        if (s.startsWith("data modify storage ")) {
            String rest = s.substring("data modify storage ".length()).trim();
            int spNs = rest.indexOf(' ');
            if (spNs <= 0) return null;
            Identifier dstId = parseIdentifierCached(rest.substring(0, spNs));
            if (dstId == null) return null;
            String afterNs = rest.substring(spNs + 1).trim();

            StorageOpKind modifyKind;
            String opKw;
            int opIdx = findTopLevelModifyKeyword(afterNs);
            if (opIdx <= 0) return null;
            String dstPathRaw = afterNs.substring(0, opIdx).trim();
            String tail = afterNs.substring(opIdx + 1).trim();
            if (tail.startsWith("set ")) {
                modifyKind = StorageOpKind.SET;
                opKw = tail.substring(4).trim();
            } else if (tail.startsWith("append ")) {
                modifyKind = StorageOpKind.APPEND;
                opKw = tail.substring(7).trim();
            } else if (tail.startsWith("prepend ")) {
                modifyKind = StorageOpKind.PREPEND;
                opKw = tail.substring(8).trim();
            } else if (tail.startsWith("merge ")) {
                modifyKind = StorageOpKind.MERGE;
                opKw = tail.substring(6).trim();
            } else {
                return null;
            }
            CompiledPath dstPath;
            try {
                dstPath = parseCompiledPathCached(dstPathRaw);
            } catch (Exception e) {
                return null;
            }
            if (opKw.startsWith("from storage ")) {
                String srcPart = opKw.substring("from storage ".length()).trim();
                int spSrc = srcPart.indexOf(' ');
                if (spSrc <= 0) return null;
                Identifier srcId = parseIdentifierCached(srcPart.substring(0, spSrc));
                if (srcId == null) return null;
                try {
                    CompiledPath srcPath = parseCompiledPathCached(srcPart.substring(spSrc + 1).trim());
                    // Complex source paths may yield multiple elements; keep exact Vanilla behavior via Brigadier
                    if (hasComplexSegment(srcPath)) return null;
                    return new CachedStorageOp(StorageMacroOpType.MODIFY_FROM_STORAGE,
                            dstId, dstPath, modifyKind, srcId, srcPath, null, false, 1.0);
                } catch (Exception e) {
                    return null;
                }
            } else if (opKw.startsWith("value ")) {
                String snbt = opKw.substring(6).trim();
                try {
                    Tag val = parseAnyTag(snbt);
                    if (val == null) return null;
                    if (modifyKind == StorageOpKind.MERGE && !(val instanceof CompoundTag)) return null;
                    return new CachedStorageOp(StorageMacroOpType.MODIFY_VALUE,
                            dstId, dstPath, modifyKind, null, null, val, false, 1.0);
                } catch (Exception e) {
                    return null;
                }
            }
            return null;
        }
        if (s.startsWith("data remove storage ")) {
            String rest = s.substring("data remove storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            Identifier dstId = parseIdentifierCached(rest.substring(0, sp));
            if (dstId == null) return null;
            try {
                CompiledPath dstPath = parseCompiledPathCached(rest.substring(sp + 1).trim());
                return new CachedStorageOp(StorageMacroOpType.REMOVE,
                        dstId, dstPath, StorageOpKind.SET, null, null, null, false, 1.0);
            } catch (Exception e) {
                return null;
            }
        }
        if (s.startsWith("data merge storage ")) {
            String rest = s.substring("data merge storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            Identifier dstId = parseIdentifierCached(rest.substring(0, sp));
            if (dstId == null) return null;
            try {
                CompoundTag cmp = parseCompoundTag(rest.substring(sp + 1).trim());
                return new CachedStorageOp(StorageMacroOpType.MERGE,
                        dstId, CompiledPath.ROOT, StorageOpKind.MERGE, null, null, cmp, false, 1.0);
            } catch (Exception e) {
                return null;
            }
        }
        if (s.startsWith("data get storage ")) {
            String rest = s.substring("data get storage ".length()).trim();
            int sp = rest.indexOf(' ');
            if (sp <= 0) return null;
            Identifier dstId = parseIdentifierCached(rest.substring(0, sp));
            if (dstId == null) return null;
            String after = rest.substring(sp + 1).trim();
            if (after.isEmpty()) return null;
            try {
                StringReader reader = new StringReader(after);
                int pStart = reader.getCursor();
                new NbtPathArgument().parse(reader);
                String pathStr = after.substring(pStart, reader.getCursor());
                CompiledPath dstPath = parseCompiledPathCached(pathStr);
                if (hasComplexSegment(dstPath)) return null;
                boolean hasScale = false;
                double scale = 1.0;
                if (reader.canRead()) {
                    if (reader.peek() != ' ') return null;
                    reader.skip();
                    scale = reader.readDouble();
                    if (!Double.isFinite(scale) || reader.canRead()) return null;
                    hasScale = true;
                }
                return new CachedStorageOp(StorageMacroOpType.GET,
                        dstId, dstPath, StorageOpKind.SET, null, null, null, hasScale, scale);
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /** Finds the space immediately before top-level {@code set|append|prepend|merge} after an NBT path. */
    private static int findTopLevelModifyKeyword(String s) {
        int depth = 0;
        boolean inQuote = false;
        char qChar = 0;
        int len = s.length();
        for (int i = 0; i < len; i++) {
            char c = s.charAt(i);
            if (inQuote) {
                if (c == '\\' && i + 1 < len) {
                    i++;
                } else if (c == qChar) {
                    inQuote = false;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                inQuote = true;
                qChar = c;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                depth--;
            } else if (c == ' ' && depth == 0) {
                return i;
            }
        }
        return -1;
    }

    private static void executeCachedStorageOp(JitExecState state, ServerLevel execLevel, CachedStorageOp op) {
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
        CommandStorage storage = execLevel.getServer().getCommandStorage();
        switch (op.opType()) {
            case MODIFY_FROM_STORAGE -> {
                CompoundTag srcRoot = storage.get(op.srcId());
                Tag srcVal = readMcTagPath(srcRoot, op.srcPath());
                if (srcVal == null) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = modifyMcTagPath(dstRoot, op.dstPath(), op.modifyKind(), srcVal);
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case MODIFY_VALUE -> {
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = modifyMcTagPath(dstRoot, op.dstPath(), op.modifyKind(), op.literalValue().copy());
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case REMOVE -> {
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = removeMcTagPath(dstRoot, op.dstPath());
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case MERGE -> {
                CompoundTag dstRoot = storage.get(op.dstId());
                boolean ok = modifyMcTagPath(dstRoot, CompiledPath.ROOT, StorageOpKind.MERGE, op.literalValue().copy());
                if (ok) storage.set(op.dstId(), dstRoot);
                state.lastSuccess = ok;
                state.lastResult = ok ? 1 : 0;
            }
            case GET -> {
                CompoundTag root = storage.get(op.dstId());
                Tag found = readMcTagPath(root, op.dstPath());
                if (found == null || found instanceof EndTag) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                if (op.hasScale()) {
                    if (!(found instanceof NumericTag nt)) {
                        state.lastSuccess = false;
                        state.lastResult = 0;
                        return;
                    }
                    state.lastSuccess = true;
                    state.lastResult = Mth.floor(tagDouble(nt) * op.scale());
                    return;
                }
                state.lastSuccess = true;
                state.lastResult = mcTagDataGetResult(found, 1.0);
            }
        }
    }

    private static CachedScoreOp tryParseCachedScoreOp(String s) {
        if (!s.startsWith("scoreboard players ")) return null;
        String[] parts = s.substring("scoreboard players ".length()).trim().split("\\s+");
        if (parts.length < 3 || parts.length > 4) return null;
        String sub = parts[0];
        String holder = parts[1];
        if (holder.isEmpty() || holder.startsWith("@") || holder.equals("*")) return null;
        String objective = parts[2];
        if (objective.isEmpty()) return null;
        if (parts.length == 3) {
            if ("get".equals(sub)) return new CachedScoreOp(ScoreMacroOpType.GET, holder, objective, 0);
            if ("reset".equals(sub)) return new CachedScoreOp(ScoreMacroOpType.RESET, holder, objective, 0);
            return null;
        }
        int amount;
        try {
            amount = Integer.parseInt(parts[3]);
        } catch (NumberFormatException e) {
            return null;
        }
        if ("set".equals(sub)) {
            return new CachedScoreOp(ScoreMacroOpType.SET, holder, objective, amount);
        }
        if ("add".equals(sub) && amount >= 0) {
            return new CachedScoreOp(ScoreMacroOpType.ADD, holder, objective, amount);
        }
        if ("remove".equals(sub) && amount >= 0) {
            return new CachedScoreOp(ScoreMacroOpType.REMOVE, holder, objective, amount);
        }
        return null;
    }

    private static void executeCachedScoreOp(JitExecState state, ServerLevel execLevel, CachedScoreOp op) {
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
        switch (op.opType()) {
            case SET -> {
                boolean ok = setNamedScoreChecked(execLevel, op.holder(), op.objective(), op.amount());
                state.lastSuccess = ok;
                state.lastResult = ok ? op.amount() : 0;
            }
            case ADD -> {
                if (!isObjectiveWritable(execLevel, op.objective())) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                int next = getNamedScore(execLevel, op.holder(), op.objective()) + op.amount();
                boolean ok = setNamedScoreChecked(execLevel, op.holder(), op.objective(), next);
                state.lastSuccess = ok;
                state.lastResult = ok ? next : 0;
            }
            case REMOVE -> {
                if (!isObjectiveWritable(execLevel, op.objective())) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                int next = getNamedScore(execLevel, op.holder(), op.objective()) - op.amount();
                boolean ok = setNamedScoreChecked(execLevel, op.holder(), op.objective(), next);
                state.lastSuccess = ok;
                state.lastResult = ok ? next : 0;
            }
            case GET -> {
                if (!hasNamedScore(execLevel, op.holder(), op.objective())) {
                    state.lastSuccess = false;
                    state.lastResult = 0;
                    return;
                }
                state.lastSuccess = true;
                state.lastResult = getNamedScore(execLevel, op.holder(), op.objective());
            }
            case RESET -> {
                int removed = resetNamedScore(execLevel, op.holder(), op.objective());
                state.lastSuccess = removed > 0;
                state.lastResult = removed;
            }
        }
    }

    private record ParsedDataGetEntity(
            boolean supported,
            boolean isPlainSelf,
            SelectorPlan selectorPlan,
            EntitySelector vanillaSelector,
            NbtPathArgument.NbtPath nbtPath,
            boolean hasScale,
            double scale
    ) {
        static final ParsedDataGetEntity UNSUPPORTED =
                new ParsedDataGetEntity(false, false, null, null, null, false, 1.0);
    }

    private static ParsedDataGetEntity parseDataGetEntityCached(String cmd) {
        ParsedDataGetEntity cached = DATA_GET_ENTITY_CACHE.get(cmd);
        if (cached != null) return cached;
        ParsedDataGetEntity parsed = parseDataGetEntity(cmd);
        DATA_GET_ENTITY_CACHE.put(cmd, parsed);
        return parsed;
    }

    private static ParsedDataGetEntity parseDataGetEntity(String cmd) {
        if (!cmd.startsWith("data get entity ") || cmd.contains("$(")) {
            return ParsedDataGetEntity.UNSUPPORTED;
        }
        String rest = cmd.substring("data get entity ".length());
        try {
            StringReader reader = new StringReader(rest);
            int targetStart = reader.getCursor();
            EntitySelector selector = new EntitySelectorParser(reader, true).parse();
            if (selector.getMaxResults() > 1) {
                return ParsedDataGetEntity.UNSUPPORTED;
            }
            String targetRaw = rest.substring(targetStart, reader.getCursor());
            if (!reader.canRead() || reader.peek() != ' ') {
                return ParsedDataGetEntity.UNSUPPORTED;
            }
            reader.skip();
            NbtPathArgument.NbtPath nbtPath = new NbtPathArgument().parse(reader);
            boolean hasScale = false;
            double scale = 1.0;
            if (reader.canRead()) {
                if (reader.peek() != ' ') return ParsedDataGetEntity.UNSUPPORTED;
                reader.skip();
                scale = reader.readDouble();
                if (!Double.isFinite(scale) || reader.canRead()) {
                    return ParsedDataGetEntity.UNSUPPORTED;
                }
                hasScale = true;
            }
            boolean isPlainSelf = "@s".equals(targetRaw);
            SelectorPlan plan = null;
            if (!isPlainSelf) {
                try {
                    plan = SelectorPlan.parse(targetRaw);
                } catch (Exception ignored) {
                    plan = null;
                }
            }
            return new ParsedDataGetEntity(true, isPlainSelf, plan, selector, nbtPath, hasScale, scale);
        } catch (Exception e) {
            return ParsedDataGetEntity.UNSUPPORTED;
        }
    }

    /**
     * Fast-path dispatch for {@code data get entity <target> <path> [scale]} using {@link FilteringValueOutput}
     * via {@link EntityNbtFilterBridge#saveForPath(Entity, NbtPathArgument.NbtPath)}.
     * Matches MC 1.21.11 {@code DataCommands.getData} / {@code getNumeric} / {@code getSingleTag} bit-for-bit.
     */
    private static boolean tryFastDataGetEntityDispatch(
            JitExecState state,
            ServerLevel fallbackLevel,
            String rawCmd
    ) {
        if (rawCmd == null) return false;
        String cmd = trimOptionalPrefix(rawCmd.trim());
        if (!cmd.startsWith("data get entity ")) return false;
        ParsedDataGetEntity parsed = parseDataGetEntityCached(cmd);
        if (!parsed.supported()) return false;
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        executeParsedDataGetEntity(state, execLevel, parsed);
        return true;
    }

    private static void executeParsedDataGetEntity(
            JitExecState state,
            ServerLevel execLevel,
            ParsedDataGetEntity parsed
    ) {
        if (state.remainingQuota <= 0) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.remainingQuota--;
        Entity exec = (Entity) state.matExecutor;
        Entity target;
        if (parsed.isPlainSelf()) {
            target = exec;
        } else if (parsed.selectorPlan() != null && compileSelector(parsed.selectorPlan()).fastPath) {
            target = selectSingleEntity(execLevel, exec, state.matX, state.matY, state.matZ, parsed.selectorPlan());
        } else {
            try {
                CommandSourceStack css = materializeSource(
                        execLevel, exec, state.matX, state.matY, state.matZ,
                        state.matYaw, state.matPitch, state.matAnchor, state.matDimension,
                        CommandResultCallback.EMPTY);
                target = parsed.vanillaSelector().findSingleEntity(css);
            } catch (Exception e) {
                target = null;
            }
        }
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        CompoundTag partial = EntityNbtFilterBridge.saveForPath(target, parsed.nbtPath());
        List<Tag> matches;
        try {
            matches = parsed.nbtPath().get(partial);
        } catch (Exception e) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (matches.size() != 1) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag found = matches.get(0);
        if (parsed.hasScale()) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(tagDouble(nt) * parsed.scale());
            return;
        }
        if (found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    public static void invokeDynamicMacro(
            JitExecState state,
            ServerLevel level,
            Object descObj,
            Object[] callerArgs,
            Object callerParamNamesObj
    ) {
        if (!(state.runtimeHost instanceof ServerJitManager mgr)) return;
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        List<String> callerParams = (List<String>) callerParamNamesObj;
        ServerLevel execLevel = resolveMaterializedLevel(state, level);
        Entity exec = (Entity) state.matExecutor;

        CompoundTag argTag = new CompoundTag();
        if (desc.argStorageNs() != null) {
            CompoundTag root = execLevel.getServer().getCommandStorage().get(toIdentifier(desc.argStorageNs()));
            Tag raw = readMcTagPath(root, desc.argStoragePath() == null ? CompiledPath.ROOT : desc.argStoragePath());
            if (raw instanceof CompoundTag cmp) {
                argTag.merge(cmp);
            }
        }
        if (desc.argEntityTarget() != null) {
            Entity ent = resolveEntityRef(desc.argEntityTarget(), execLevel, exec, state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (ent != null) {
                CompiledPath ep = desc.argEntityPath() == null ? CompiledPath.ROOT : desc.argEntityPath();
                CompoundTag saved = saveEntityForCompiledPath(ent, ep);
                Tag raw = readMcTagPath(saved, ep);
                if (raw instanceof CompoundTag cmp) {
                    argTag.merge(cmp);
                }
            }
        }
        List<String> boundNames = desc.boundArgNames();
        List<Expr> boundExprs = desc.boundArgExprs();
        for (int i = 0; i < boundNames.size() && i < boundExprs.size(); i++) {
            Object v = evalExpr(boundExprs.get(i), execLevel, exec, state.matX, state.matY, state.matZ, callerArgs, callerParams);
            if (v != null) {
                argTag.put(boundNames.get(i), javaToMcTag(v));
            }
        }

        state.hasReturned = false;
        state.returnSuccess = false;
        state.returnValue = 0;
        ServerJitManager.ExecOutcome outcome = mgr.tryInvokeFromRuntime(desc.target(), state, execLevel, exec,
                state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension, argTag, null, null, false, true);
        if (outcome == ServerJitManager.ExecOutcome.PRE_EXEC_FALLBACK) {
            mgr.runVanillaSubFunction(desc.target(), state, execLevel, exec,
                    state.matX, state.matY, state.matZ, state.matYaw, state.matPitch,
                    state.matAnchor, state.matDimension, argTag);
        }
        state.invalidateBlockCache();
    }

    static String trimOptionalPrefix(String s) {
        return s.startsWith("/") ? s.substring(1) : s;
    }

    static void executeCachedCommandSlot(JitExecState state, ServerLevel fallbackLevel, CommandCacheSlot slot) {
        String cmd = slot.trimmedCommand();
        if (cmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        long epoch = CACHE_EPOCH;
        CachedCommandEntry entry;
        if (slot.runtimeCacheEpoch == epoch && slot.runtimeCache instanceof CachedCommandEntry cached) {
            entry = cached;
        } else {
            entry = lookupOrParseCommand(execLevel.getServer(), cmd, false);
            if (entry != null) {
                slot.runtimeCache = entry;
                slot.runtimeCacheEpoch = epoch;
            }
        }
        executeCachedEntry(state, execLevel, entry);
    }

    static void executeCachedCommand(JitExecState state, ServerLevel fallbackLevel, String rawCmd, boolean useMacroShards) {
        String cmd = trimOptionalPrefix(rawCmd.trim());
        if (cmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        CachedCommandEntry entry = lookupOrParseCommand(execLevel.getServer(), cmd, useMacroShards);
        executeCachedEntry(state, execLevel, entry);
    }

    private static CachedCommandEntry lookupOrParseCommand(MinecraftServer server, String cmd, boolean useMacroShards) {
        ConcurrentHashMap<String, CachedCommandEntry> map;
        int maxCap;
        if (useMacroShards) {
            map = MACRO_CMD_CACHE[Math.floorMod(cmd.hashCode(), MACRO_CACHE_SHARDS)];
            maxCap = MACRO_CACHE_PER_SHARD;
        } else {
            map = OPAQUE_CMD_CACHE;
            maxCap = OPAQUE_CACHE_MAX;
        }
        CachedCommandEntry entry = map.get(cmd);
        if (entry != null) {
            return entry;
        }
        ContextChain<CommandSourceStack> chain = parseCommandChain(server.getCommands().getDispatcher(), server, cmd);
        if (chain == null) {
            return null;
        }
        entry = new CachedCommandEntry(cmd, chain);
        if (map.size() >= maxCap) {
            map.clear();
        }
        CachedCommandEntry prev = map.putIfAbsent(cmd, entry);
        return prev != null ? prev : entry;
    }

    private static void executeCachedEntry(JitExecState state, ServerLevel execLevel, CachedCommandEntry entry) {
        if (entry == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        Entity exec = (Entity) state.matExecutor;
        // Direct leaf command fast-path: skips ExecutionContext, ArrayDeque, Frame, BuildContexts,
        // ThreadLocal swap, and 5 box arrays with 100% Vanilla MC 1.21.11 ExecuteCommand parity!
        if (entry.isDirectLeaf) {
            if (state.remainingQuota <= 0) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.remainingQuota--;
            CommandSourceStack css = getOrMaterializeDirectCss(state, execLevel, exec);
            try {
                int result = entry.directLeafCmd.run(entry.directTopCtx.copyFor(css));
                state.lastSuccess = true;
                state.lastResult = result;
            } catch (CommandSyntaxException ex) {
                state.lastSuccess = false;
                state.lastResult = 0;
            } finally {
                if (entry.mayMutateCss) {
                    state.invalidateCssCache();
                }
            }
            return;
        }

        final boolean[] ok = {false};
        final int[] resVal = {0};
        final boolean[] didReturn = {false};
        final boolean[] retSucc = {false};
        final int[] retVal = {0};
        CommandSourceStack css = materializeSource(
                execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension,
                (success, result) -> {
                    ok[0] = success;
                    resVal[0] = result;
                });

        final String cmd = entry.trimmedCmd;
        final ContextChain<CommandSourceStack> finalChain = entry.chain;
        runSynchronouslyInFreshContext(execLevel, state, ctx -> {
            Frame topFrame = new Frame(
                    0,
                    (success, result) -> {
                        retSucc[0] = success;
                        retVal[0] = result;
                    },
                    () -> {
                        didReturn[0] = true;
                        ctx.discardAtDepthOrHigher(0);
                    }
            );
            ctx.queueNext(new CommandQueueEntry<>(topFrame, new BuildContexts.TopLevel<>(cmd, finalChain, css)));
        });

        state.invalidateCssCache();
        state.lastSuccess = ok[0];
        state.lastResult = resVal[0];
        if (didReturn[0]) {
            state.hasReturned = true;
            state.returnSuccess = retSucc[0];
            state.returnValue = retVal[0];
        }
    }

    /**
     * Reuses the immutable {@link CommandSourceStack} (with {@link CommandResultCallback#EMPTY})
     * cached on {@link JitExecState} whenever execution context fields are unchanged.
     */
    private static CommandSourceStack getOrMaterializeDirectCss(JitExecState state, ServerLevel execLevel, Entity exec) {
        Component curCustomName = exec != null ? exec.getCustomName() : null;
        if (state.cachedCss instanceof CommandSourceStack cached
                && state.cachedCssLevel == execLevel
                && state.cachedCssExec == exec
                && state.cachedCssX == state.matX
                && state.cachedCssY == state.matY
                && state.cachedCssZ == state.matZ
                && state.cachedCssYaw == state.matYaw
                && state.cachedCssPitch == state.matPitch
                && state.cachedCssAnchor == state.matAnchor
                && Objects.equals(state.cachedCssDim, state.matDimension)
                && Objects.equals(state.cachedCssCustomName, curCustomName)) {
            return cached;
        }
        CommandSourceStack css = materializeSource(
                execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension,
                CommandResultCallback.EMPTY);
        state.cachedCss = css;
        state.cachedCssLevel = execLevel;
        state.cachedCssExec = exec;
        state.cachedCssX = state.matX;
        state.cachedCssY = state.matY;
        state.cachedCssZ = state.matZ;
        state.cachedCssYaw = state.matYaw;
        state.cachedCssPitch = state.matPitch;
        state.cachedCssAnchor = state.matAnchor;
        state.cachedCssDim = state.matDimension;
        state.cachedCssCustomName = curCustomName;
        return css;
    }

    public static void runSynchronouslyInFreshContext(
            ServerLevel level,
            JitExecState state,
            java.util.function.Consumer<ExecutionContext<CommandSourceStack>> action
    ) {
        if (state != null && state.remainingQuota <= 0) {
            return;
        }
        //? if >=1.21.11 {
        int maxSeq = state != null ? state.remainingQuota
                : Math.max(1, level.getGameRules().get(GameRules.MAX_COMMAND_SEQUENCE_LENGTH));
        int maxForks = state != null ? Math.max(0, state.remainingForks)
                : Math.max(1, level.getGameRules().get(GameRules.MAX_COMMAND_FORKS));
        //? } else {
        //int maxSeq = state != null ? state.remainingQuota
        //        : Math.max(1, level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_CHAIN_LENGTH));
        //int maxForks = state != null ? Math.max(0, state.remainingForks)
        //        : Math.max(1, level.getGameRules().getInt(GameRules.RULE_MAX_COMMAND_FORK_COUNT));
        //? }

        ThreadLocal<ExecutionContext<CommandSourceStack>> tl = null;
        ExecutionContext<CommandSourceStack> saved = null;
        try {
            tl = AccessorCommands.mcfjit$getCurrentExecutionContext();
            saved = tl.get();
        } catch (AssertionError ignored) {
            // Unit test environment without Fabric Mixin transformation
        }
        //? if >=1.21.2 {
        try (ExecutionContext<CommandSourceStack> fresh = new ExecutionContext<>(maxSeq, maxForks, Profiler.get())) {
        //? } else {
        //try (ExecutionContext<CommandSourceStack> fresh = new ExecutionContext<>(maxSeq, maxForks, level != null ? level.getProfiler() : InactiveProfiler.INSTANCE)) {
        //? }
            if (tl != null) tl.set(fresh);
            try {
                action.accept(fresh);
                fresh.runCommandQueue();
            } finally {
                if (state != null && fresh instanceof AccessorExecutionContext acc) {
                    state.remainingQuota = Math.min(state.remainingQuota, Math.max(0, acc.mcfjit$getCommandQuota()));
                }
            }
        } finally {
            if (tl != null) tl.set(saved);
        }
    }

    private static ContextChain<CommandSourceStack> parseCommandChain(
            CommandDispatcher<CommandSourceStack> dispatcher,
            MinecraftServer server,
            String cmd
    ) {
        try {
            CommandSourceStack compSource = server.getFunctions().getGameLoopSender();
            ParseResults<CommandSourceStack> parsed = dispatcher.parse(cmd, compSource);
            if (Commands.getParseException(parsed) != null) return null;
            return ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElse(null);
        } catch (Throwable t) {
            return null;
        }
    }

    public static CommandSourceStack materializeSource(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            String dim,
            CommandResultCallback callback
    ) {
        ServerLevel actualLevel = level;
        if (dim != null && !dim.isEmpty() && !dim.equals(level.dimension().identifier().toString())) {
            Identifier dimId = parseIdentifierCached(dim);
            if (dimId != null) {
                ServerLevel target = level.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                if (target != null) actualLevel = target;
            }
        }
        String textName = exec != null ? exec.getScoreboardName() : "Server";
        Component displayName = exec != null ? exec.getDisplayName() : Component.literal("Server");
        CommandSourceStack css = new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(x, y, z),
                new Vec2(pitch, yaw),
                actualLevel,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.GAMEMASTER,
                //? } else {
                //Commands.LEVEL_GAMEMASTERS,
                //? }
                textName,
                displayName,
                actualLevel.getServer(),
                exec
        ).withSuppressedOutput();
        if ((anchorFlags & 1) == 1) {
            css = css.withAnchor(EntityAnchorArgument.Anchor.EYES);
        }
        if (callback != null && callback != CommandResultCallback.EMPTY) {
            css = css.withCallback(callback);
        }
        return css;
    }

    static ServerLevel resolveMaterializedLevel(JitExecState state, ServerLevel fallback) {
        if (state.matLevel instanceof ServerLevel sl) {
            fallback = sl;
        }
        if (state.matDimension != null && !state.matDimension.isEmpty()
                && !state.matDimension.equals(fallback.dimension().identifier().toString())) {
            Identifier dimId = parseIdentifierCached(state.matDimension);
            if (dimId != null) {
                ServerLevel target = fallback.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                if (target != null) return target;
            }
        }
        return fallback;
    }

    // =========================================================================
    // 9. MC NBT PATH TRAVERSAL & CONVERSION HELPERS
    // =========================================================================

    static Tag readMcTagPath(CompoundTag root, CompiledPath path) {
        if (root == null) return null;
        if (path == null || path.isEmpty()) return root;
        if (hasComplexSegment(path)) {
            try {
                NbtPathArgument.NbtPath p = getCachedNbtPath(path.rawPath());
                List<Tag> found = p.get(root);
                return found.isEmpty() ? null : found.get(0);
            } catch (Exception e) {
                return null;
            }
        }
        Tag cur = root;
        List<CompiledPath.PathSegment> segs = path.segments();
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(cur instanceof CompoundTag cmp)) return null;
                cur = cmp.get(fk.key());
                if (cur == null) return null;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (cur instanceof ListTag list) {
                    int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
                    if (pos < 0 || pos >= list.size()) return null;
                    cur = list.get(pos);
                } else if (cur instanceof IntArrayTag arr) {
                    int[] a = arr.getAsIntArray();
                    int pos = idx.index() < 0 ? a.length + idx.index() : idx.index();
                    if (pos < 0 || pos >= a.length) return null;
                    cur = IntTag.valueOf(a[pos]);
                } else {
                    return null;
                }
            } else {
                return null;
            }
        }
        return cur;
    }

    static boolean removeMcTagPath(CompoundTag root, CompiledPath path) {
        if (root == null || path == null || path.isEmpty()) return false;
        if (hasComplexSegment(path)) {
            try {
                return getCachedNbtPath(path.rawPath()).remove(root) > 0;
            } catch (Exception e) {
                return false;
            }
        }
        List<CompiledPath.PathSegment> segs = path.segments();
        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                parent = cmp.get(fk.key());
                if (parent == null) return false;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (!(parent instanceof ListTag list)) return false;
                int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
                if (pos < 0 || pos >= list.size()) return false;
                parent = list.get(pos);
            } else {
                return false;
            }
        }
        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk && parent instanceof CompoundTag cmp) {
            if (!cmp.contains(fk.key())) return false;
            cmp.remove(fk.key());
            return true;
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && parent instanceof ListTag list) {
            int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
            if (pos < 0 || pos >= list.size()) return false;
            list.remove(pos);
            return true;
        }
        return false;
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value) {
        return modifyMcTagPath(root, path, op, value, 0);
    }

    static boolean modifyMcTagPath(CompoundTag root, CompiledPath path, StorageOpKind op, Tag value, int insertIdx) {
        if (root == null || value == null) return false;
        if (path == null || path.isEmpty()) {
            if (op == StorageOpKind.MERGE && value instanceof CompoundTag cmp) {
                if (cmp.isEmpty()) return false;
                CompoundTag before = root.copy();
                root.merge(cmp);
                return !before.equals(root);
            }
            return false;
        }
        if (op == StorageOpKind.MERGE && !(value instanceof CompoundTag)) {
            return false;
        }
        if (hasComplexSegment(path)) {
            try {
                NbtPathArgument.NbtPath p = getCachedNbtPath(path.rawPath());
                return switch (op) {
                    case SET -> p.set(root, value.copy()) > 0;
                    case MERGE -> {
                        CompoundTag cmp = (CompoundTag) value;
                        List<Tag> targets = p.getOrCreate(root, CompoundTag::new);
                        // Validate all targets are CompoundTags before mutating (Vanilla ERROR_EXPECTED_OBJECT)
                        for (Tag t : targets) {
                            if (!(t instanceof CompoundTag)) yield false;
                        }
                        boolean changed = false;
                        for (Tag t : targets) {
                            CompoundTag tc = (CompoundTag) t;
                            CompoundTag before = tc.copy();
                            tc.merge(cmp);
                            if (!before.equals(tc)) {
                                changed = true;
                            }
                        }
                        yield changed;
                    }
                    case APPEND -> p.insert(-1, root, List.of(value.copy())) > 0;
                    case PREPEND -> p.insert(0, root, List.of(value.copy())) > 0;
                    case INSERT -> p.insert(insertIdx, root, List.of(value.copy())) > 0;
                    default -> false;
                };
            } catch (Exception e) {
                return false;
            }
        }

        // Pre-validate index for empty list creation before creating any missing intermediate parents
        boolean isListInsertOp = op == StorageOpKind.APPEND || op == StorageOpKind.PREPEND || op == StorageOpKind.INSERT;
        int effInsertIdx = switch (op) {
            case APPEND -> -1;
            case PREPEND -> 0;
            case INSERT -> insertIdx;
            default -> 0;
        };

        List<CompiledPath.PathSegment> segs = path.segments();
        Tag parent = root;
        for (int i = 0; i < segs.size() - 1; i++) {
            CompiledPath.PathSegment seg = segs.get(i);
            if (seg instanceof CompiledPath.PathSegment.FieldKey fk) {
                if (!(parent instanceof CompoundTag cmp)) return false;
                Tag next = cmp.get(fk.key());
                if (next == null) {
                    if (isListInsertOp) {
                        int emptyPos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                        if (emptyPos != 0) return false;
                    } else if (op == StorageOpKind.MERGE && ((CompoundTag) value).isEmpty()) {
                        return false;
                    }
                    boolean nextIsIndex = segs.get(i + 1) instanceof CompiledPath.PathSegment.Index;
                    if (nextIsIndex) {
                        // Cannot index into a newly created empty list
                        return false;
                    }
                    next = new CompoundTag();
                    cmp.put(fk.key(), next);
                }
                parent = next;
            } else if (seg instanceof CompiledPath.PathSegment.Index idx) {
                if (!(parent instanceof ListTag list)) return false;
                int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
                if (pos < 0 || pos >= list.size()) return false;
                parent = list.get(pos);
            } else {
                return false;
            }
        }

        CompiledPath.PathSegment last = segs.get(segs.size() - 1);
        if (last instanceof CompiledPath.PathSegment.FieldKey fk && parent instanceof CompoundTag cmp) {
            return switch (op) {
                case SET -> {
                    Tag old = cmp.get(fk.key());
                    Tag copy = value.copy();
                    if (Objects.equals(old, copy)) yield false;
                    cmp.put(fk.key(), copy);
                    yield true;
                }
                case MERGE -> {
                    CompoundTag srcCmp = (CompoundTag) value;
                    Tag existing = cmp.get(fk.key());
                    if (existing == null) {
                        if (srcCmp.isEmpty()) yield false;
                        cmp.put(fk.key(), srcCmp.copy());
                        yield true;
                    }
                    if (!(existing instanceof CompoundTag ec)) {
                        // Vanilla ERROR_EXPECTED_OBJECT: NEVER overwrite non-compound target!
                        yield false;
                    }
                    CompoundTag before = ec.copy();
                    ec.merge(srcCmp);
                    yield !before.equals(ec);
                }
                case APPEND, PREPEND, INSERT -> {
                    Tag existing = cmp.get(fk.key());
                    if (existing == null) {
                        int pos = effInsertIdx < 0 ? effInsertIdx + 1 : effInsertIdx;
                        if (pos != 0) yield false;
                        ListTag created = new ListTag();
                        if (!created.addTag(0, value.copy())) yield false;
                        cmp.put(fk.key(), created);
                        yield true;
                    }
                    if (!(existing instanceof CollectionTag col)) {
                        // Vanilla ERROR_EXPECTED_LIST: NEVER overwrite non-list target!
                        yield false;
                    }
                    yield insertIntoCollectionTagExact(col, effInsertIdx, value);
                }
                default -> false;
            };
        }
        if (last instanceof CompiledPath.PathSegment.Index idx && parent instanceof ListTag list) {
            int pos = idx.index() < 0 ? list.size() + idx.index() : idx.index();
            if (pos < 0 || pos >= list.size()) return false;
            if (op == StorageOpKind.SET) {
                Tag copy = value.copy();
                if (Objects.equals(list.get(pos), copy)) return false;
                list.set(pos, copy);
                return true;
            }
            if (op == StorageOpKind.MERGE) {
                if (!(list.get(pos) instanceof CompoundTag dstCmp)) return false;
                CompoundTag before = dstCmp.copy();
                dstCmp.merge((CompoundTag) value);
                return !before.equals(dstCmp);
            }
            if (isListInsertOp) {
                if (!(list.get(pos) instanceof CollectionTag innerCol)) return false;
                return insertIntoCollectionTagExact(innerCol, effInsertIdx, value);
            }
        }
        return false;
    }

    /**
     * Inserts {@code value.copy()} into {@code col} using exact Vanilla {@code NbtPath.insert}
     * index semantics (negative offsets count from {@code size + 1}; out-of-range indices are rejected
     * without clamping).
     */
    @SuppressWarnings("rawtypes")
    private static boolean insertIntoCollectionTagExact(CollectionTag col, int rawIndex, Tag value) {
        int pos = rawIndex < 0 ? col.size() + rawIndex + 1 : rawIndex;
        if (pos < 0 || pos > col.size()) {
            return false;
        }
        try {
            return col.addTag(pos, value.copy());
        } catch (IndexOutOfBoundsException e) {
            return false;
        }
    }

    private static boolean hasComplexSegment(CompiledPath path) {
        List<CompiledPath.PathSegment> segs = path.segments();
        for (int i = 0; i < segs.size(); i++) {
            CompiledPath.PathSegment s = segs.get(i);
            if (!(s instanceof CompiledPath.PathSegment.FieldKey) && !(s instanceof CompiledPath.PathSegment.Index)) {
                return true;
            }
        }
        return false;
    }

    private static NbtPathArgument.NbtPath getCachedNbtPath(String raw) throws Exception {
        NbtPathArgument.NbtPath cached = NBT_PATH_CACHE.get(raw);
        if (cached != null) return cached;
        NbtPathArgument.NbtPath parsed = NbtPathArgument.NbtPath.of(raw);
        NBT_PATH_CACHE.put(raw, parsed);
        return parsed;
    }

    static int mcTagDataGetResult(Tag tag, double scale) {
        if (tag instanceof NumericTag nt) return Mth.floor(tagDouble(nt) * scale);
        if (tag instanceof StringTag st) return tagString(st).length();
        if (tag instanceof ListTag lt) return lt.size();
        if (tag instanceof CompoundTag ct) return ct.size();
        if (tag instanceof IntArrayTag ia) return ia.size();
        if (tag instanceof ByteArrayTag ba) return ba.size();
        if (tag instanceof LongArrayTag la) return la.size();
        return 0;
    }

    // =========================================================================
    // 10. ENTITY & UNIFIED IR v2 EXPR EVALUATION HELPERS
    // =========================================================================

    static Entity resolveEntityRef(
            EntityRef ref,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (ref) {
            case EntityRef.Self ignored -> exec;
            case EntityRef.EntityLocal ignored -> exec;
            case EntityRef.SingleSelector ss -> selectSingleEntity(level, exec, x, y, z, ss.selector());
            case EntityRef.MacroEntity me -> {
                int idx = paramNames.indexOf(me.paramName());
                if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) yield null;
                String targetName = stringifyMacroArg(macroArgs[idx]);
                yield findByNameOrUuid(level, targetName);
            }
        };
    }

    private static Entity findByNameOrUuid(ServerLevel level, String nameOrUuid) {
        if (nameOrUuid == null || nameOrUuid.isEmpty()) return null;
        if (nameOrUuid.indexOf('-') > 0) {
            Optional<UUID> optUuid = UUID_PARSE_CACHE.computeIfAbsent(nameOrUuid, s -> {
                try {
                    return Optional.of(UUID.fromString(s));
                } catch (IllegalArgumentException e) {
                    return Optional.empty();
                }
            });
            if (optUuid.isPresent()) {
                UUID uuid = optUuid.get();
                Entity e = level.getEntity(uuid);
                if (e != null) return e;
                for (ServerLevel other : level.getServer().getAllLevels()) {
                    if (other != level) {
                        e = other.getEntity(uuid);
                        if (e != null) return e;
                    }
                }
                return null;
            }
        }
        ServerPlayer player = level.getServer().getPlayerList().getPlayerByName(nameOrUuid);
        if (player != null) return player;
        if (nameOrUuid.startsWith("@")) {
            try {
                EntitySelector es = new EntitySelectorParser(new StringReader(nameOrUuid), true).parse();
                CommandSourceStack css = materializeSource(level, null, 0, 0, 0, 0, 0, 0,
                        level.dimension().identifier().toString(), CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                return found.isEmpty() ? null : found.get(0);
            } catch (Exception ignored) {}
        }
        return null;
    }

    static List<ScoreHolder> resolveScoreHolders(
            com.mcfjit.ir.model.ScoreHolder holder,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (holder) {
            case com.mcfjit.ir.model.ScoreHolder.Named n -> List.of(holderForName(n.name()));
            case com.mcfjit.ir.model.ScoreHolder.SelfEntity ignored -> exec == null ? List.of() : List.of(exec);
            case com.mcfjit.ir.model.ScoreHolder.Selected sel -> {
                List<Entity> ents = selectEntitiesTyped(level, exec, x, y, z, sel.selector(), true);
                if (ents.isEmpty()) yield List.of();
                List<ScoreHolder> out = new ArrayList<>(ents.size());
                out.addAll(ents);
                yield out;
            }
            case com.mcfjit.ir.model.ScoreHolder.MacroHolder mh -> {
                int idx = paramNames.indexOf(mh.paramName());
                Object val = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : "";
                yield List.of(holderForName(stringifyMacroArg(val)));
            }
        };
    }

    static Object evalExpr(
            Expr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (expr == null) return 0;
        return switch (expr) {
            case Expr.Const c -> c.value();
            case Expr.MacroArg ma -> {
                int idx = paramNames.indexOf(ma.paramName());
                yield (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
            }
            case Expr.Load ld -> switch (ld.loc()) {
                case StateLoc.Score sc -> {
                    if (sc.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
                        yield getNamedScore(level, n.name(), sc.slot().objective());
                    }
                    Objective obj = getObjectiveCached(level.getScoreboard(), sc.slot().objective());
                    if (obj == null) yield 0;
                    List<ScoreHolder> hs = resolveScoreHolders(sc.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                    if (hs.isEmpty()) yield 0;
                    ReadOnlyScoreInfo info = level.getScoreboard().getPlayerScoreInfo(hs.get(0), obj);
                    yield info == null ? 0 : info.value();
                }
                case StateLoc.Storage st -> {
                    CompoundTag root = level.getServer().getCommandStorage().get(toIdentifier(st.ns()));
                    Tag t = readMcTagPath(root, st.path());
                    yield t == null ? null : mcTagToJava(t);
                }
                default -> 0;
            };
            case Expr.Vec3 v -> new double[]{
                    toDouble(evalExpr(v.x(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.y(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.z(), level, exec, x, y, z, macroArgs, paramNames))
            };
            case Expr.NbtTemplate nt -> evalMcNbtExpr(nt.template(), level, exec, x, y, z, macroArgs, paramNames);
            default -> 0;
        };
    }

    static Tag evalMcNbtExpr(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (expr) {
            case NbtValueExpr.Literal l -> irNbtToMcTag(l.value());
            case NbtValueExpr.FromStorage fs -> {
                CompoundTag root = level.getServer().getCommandStorage().get(toIdentifier(fs.ns()));
                Tag t = readMcTagPath(root, fs.path());
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.FromEntity fe -> {
                Entity e = resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
                if (e == null) yield null;
                Tag fast = tryFastReadEntityNbtPath(e, fe.path());
                if (fast != null) yield fast;
                CompoundTag partial = saveEntityForCompiledPath(e, fe.path());
                Tag t = readMcTagPath(partial, fe.path());
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.FromBlock fb -> {
                CoordExpr bp = fb.pos();
                double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
                double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
                double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
                BlockPos pos = BlockPos.containing(bx, by, bz);
                if (!VanillaCommandRuntimeOps.isPosLoaded(level, pos)) yield null;
                BlockEntity be = level.getBlockEntity(pos);
                if (be == null) yield null;
                CompoundTag tag = be.saveWithFullMetadata(level.registryAccess());
                Tag t = fb.path().isEmpty() ? tag : readMcTagPath(tag, fb.path());
                yield t == null ? null : t.copy();
            }
            case NbtValueExpr.StringSlice ss -> {
                Tag src = evalMcNbtExpr(ss.source(), level, exec, x, y, z, macroArgs, paramNames);
                if (src == null) yield null;
                String str = (src instanceof StringTag st) ? tagString(st) : src.toString();
                int len = str.length();
                int start = ss.start() == null ? 0 : toInt(evalExpr(ss.start(), level, exec, x, y, z, macroArgs, paramNames));
                int end = ss.end() == null ? len : toInt(evalExpr(ss.end(), level, exec, x, y, z, macroArgs, paramNames));
                if (start < 0) start += len;
                if (end < 0) end += len;
                if (start < 0 || end > len || start > end) yield null;
                yield StringTag.valueOf(str.substring(start, end));
            }
            case NbtValueExpr.MacroParam mp -> {
                int idx = paramNames.indexOf(mp.paramName());
                Object v = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
                if (v == null) yield null;
                if (mp.numericHint() != null) {
                    yield irNbtToMcTag(mp.numericHint().boxScaled(1, toDouble(v)));
                }
                yield javaToMcTag(v);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                CompoundTag cmp = new CompoundTag();
                for (var e : c.entries().entrySet()) {
                    Tag v = evalMcNbtExpr(e.getValue(), level, exec, x, y, z, macroArgs, paramNames);
                    if (v != null) cmp.put(e.getKey(), v);
                }
                yield cmp;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                ListTag list = new ListTag();
                for (NbtValueExpr el : l.elements()) {
                    Tag v = evalMcNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                    if (v != null) listAddTag(list, v);
                }
                yield list;
            }
            case NbtValueExpr.None ignored -> null;
        };
    }

    public static Tag irNbtToMcTag(NbtValue v) {
        return switch (v) {
            case NbtValue.NbtByte b -> ByteTag.valueOf(b.value());
            case NbtValue.NbtShort s -> ShortTag.valueOf(s.value());
            case NbtValue.NbtInt i -> IntTag.valueOf(i.value());
            case NbtValue.NbtLong l -> LongTag.valueOf(l.value());
            case NbtValue.NbtFloat f -> FloatTag.valueOf(f.value());
            case NbtValue.NbtDouble d -> DoubleTag.valueOf(d.value());
            case NbtValue.NbtString s -> StringTag.valueOf(s.value());
            case NbtValue.NbtIntArray a -> new IntArrayTag(a.values());
            case NbtValue.NbtDoubleArray a -> {
                ListTag lt = new ListTag();
                for (double d : a.values()) lt.add(DoubleTag.valueOf(d));
                yield lt;
            }
            case NbtValue.NbtCompound c -> {
                CompoundTag cmp = new CompoundTag();
                for (var e : c.entries().entrySet()) {
                    cmp.put(e.getKey(), irNbtToMcTag(e.getValue()));
                }
                yield cmp;
            }
            case NbtValue.NbtList l -> {
                ListTag lt = new ListTag();
                for (NbtValue el : l.elements()) {
                    listAddTag(lt, irNbtToMcTag(el));
                }
                yield lt;
            }
        };
    }

    public static Object mcTagToJava(Tag t) {
        if (t instanceof IntTag i) return tagInt(i);
        if (t instanceof ByteTag b) return (int) tagByte(b);
        if (t instanceof ShortTag s) return (int) tagShort(s);
        if (t instanceof LongTag l) return tagLong(l);
        if (t instanceof FloatTag f) return (double) tagFloat(f);
        if (t instanceof DoubleTag d) return tagDouble(d);
        if (t instanceof StringTag s) return tagString(s);
        return t.copy();
    }

    public static Tag javaToMcTag(Object v) {
        if (v == null) return StringTag.valueOf("");
        if (v instanceof Tag t) return t.copy();
        if (v instanceof NbtValue nv) return irNbtToMcTag(nv);
        if (v instanceof Integer i) return IntTag.valueOf(i);
        if (v instanceof Long l) return LongTag.valueOf(l);
        if (v instanceof Double d) return DoubleTag.valueOf(d);
        if (v instanceof Float f) return FloatTag.valueOf(f);
        if (v instanceof Boolean b) return ByteTag.valueOf(b);
        return StringTag.valueOf(String.valueOf(v));
    }

    static String stringifyMacroArg(Object val) {
        if (val == null) return "";
        if (val instanceof String s) return s;
        if (val instanceof Integer i) return Integer.toString(i);
        if (val instanceof Long l) return Long.toString(l);
        if (val instanceof Double d) return TL_DECIMAL_FORMAT.get().format(d);
        if (val instanceof Float f) return TL_DECIMAL_FORMAT.get().format(f);
        if (val instanceof StringTag st) return tagString(st);
        if (val instanceof FloatTag ft) return TL_DECIMAL_FORMAT.get().format(tagFloat(ft));
        if (val instanceof DoubleTag dt) return TL_DECIMAL_FORMAT.get().format(tagDouble(dt));
        if (val instanceof ByteTag bt) return Integer.toString(tagByte(bt));
        if (val instanceof ShortTag st) return Integer.toString(tagShort(st));
        if (val instanceof LongTag lt) return Long.toString(tagLong(lt));
        if (val instanceof IntTag it) return Integer.toString(tagInt(it));
        if (val instanceof NbtValue nv) return nv.asString();
        return String.valueOf(val);
    }

    // ---- Cross-version NBT Tag accessor helpers (MC 1.21.1/1.21.4 vs 1.21.5+) ----

    static byte tagByte(NumericTag t) {
        //? if >=1.21.5 {
        return t.byteValue();
        //? } else {
        //return t.getAsByte();
        //? }
    }

    static short tagShort(NumericTag t) {
        //? if >=1.21.5 {
        return t.shortValue();
        //? } else {
        //return t.getAsShort();
        //? }
    }

    static int tagInt(NumericTag t) {
        //? if >=1.21.5 {
        return t.intValue();
        //? } else {
        //return t.getAsInt();
        //? }
    }

    static long tagLong(NumericTag t) {
        //? if >=1.21.5 {
        return t.longValue();
        //? } else {
        //return t.getAsLong();
        //? }
    }

    static float tagFloat(NumericTag t) {
        //? if >=1.21.5 {
        return t.floatValue();
        //? } else {
        //return t.getAsFloat();
        //? }
    }

    static double tagDouble(NumericTag t) {
        //? if >=1.21.5 {
        return t.doubleValue();
        //? } else {
        //return t.getAsDouble();
        //? }
    }

    static String tagString(StringTag t) {
        //? if >=1.21.5 {
        return t.value();
        //? } else {
        //return t.getAsString();
        //? }
    }

    static Set<String> compoundKeys(CompoundTag cmp) {
        //? if >=1.21.5 {
        return cmp.keySet();
        //? } else {
        //return cmp.getAllKeys();
        //? }
    }

    static int compoundIntOrZero(CompoundTag cmp, String key) {
        //? if >=1.21.5 {
        return cmp.getIntOr(key, 0);
        //? } else {
        //return cmp.getInt(key);
        //? }
    }

    //? if >=1.21.5 {
    private static final TagParser<Tag> NBT_TAG_PARSER = TagParser.create(NbtOps.INSTANCE);
    //? }

    static Tag parseAnyTag(String snbt) throws Exception {
        //? if >=1.21.5 {
        return NBT_TAG_PARSER.parseFully(snbt);
        //? } else {
        //StringReader reader = new StringReader(snbt);
        //Tag tag = new TagParser(reader).readValue();
        //reader.skipWhitespace();
        //if (reader.canRead()) {
        //    throw TagParser.ERROR_TRAILING_DATA.createWithContext(reader);
        //}
        //return tag;
        //? }
    }

    static CompiledPath parseCompiledPathCached(String raw) {
        if (raw == null || raw.isEmpty()) return CompiledPath.ROOT;
        CompiledPath cached = COMPILED_PATH_CACHE.get(raw);
        if (cached != null) return cached;
        CompiledPath parsed = CompiledPath.parse(raw);
        if (COMPILED_PATH_CACHE.size() >= COMPILED_PATH_CACHE_MAX) {
            COMPILED_PATH_CACHE.clear();
        }
        CompiledPath prev = COMPILED_PATH_CACHE.putIfAbsent(raw, parsed);
        return prev != null ? prev : parsed;
    }

    static CompoundTag parseCompoundTag(String snbt) throws Exception {
        //? if >=1.21.5 {
        return TagParser.parseCompoundFully(snbt);
        //? } else {
        //return TagParser.parseTag(snbt);
        //? }
    }

    static void listAddTag(ListTag list, Tag v) {
        //? if >=1.21.5 {
        list.addAndUnwrap(v);
        //? } else {
        //list.add(v);
        //? }
    }

    static Identifier toIdentifier(ResourceId id) {
        Identifier cached = IDENTIFIER_CACHE.get(id);
        if (cached != null) return cached;
        return IDENTIFIER_CACHE.computeIfAbsent(id, k -> Identifier.fromNamespaceAndPath(k.namespace(), k.path()));
    }

    static Identifier parseIdentifierCached(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        Identifier cached = STRING_ID_CACHE.get(raw);
        if (cached != null) return cached;
        return STRING_ID_CACHE.computeIfAbsent(raw, Identifier::tryParse);
    }

    private static int toInt(Object v) {
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NumericTag nt) return tagInt(nt);
        if (v instanceof NbtValue nv) return nv.asInt();
        return v == null ? 0 : Integer.parseInt(String.valueOf(v));
    }

    private static double toDouble(Object v) {
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return tagDouble(nt);
        if (v instanceof NbtValue nv) return nv.asDouble();
        return v == null ? 0.0 : Double.parseDouble(String.valueOf(v));
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof NumericTag nt) return tagInt(nt) != 0;
        if (v instanceof NbtValue nv) return nv.asBoolean();
        return Boolean.parseBoolean(String.valueOf(v));
    }

    // === PREDICATE IR V2 ===

    static BlockState getBlockStateCachedPackage(JitExecState state, ServerLevel level, int bx, int by, int bz) {
        return getBlockStateCached(state, level, bx, by, bz);
    }

    static Predicate<Entity> compileFastNbtPredicatePackage(String snbt) {
        String trimmed = snbt == null ? "" : snbt.trim();
        if (!trimmed.startsWith("{")) return e -> false;
        FastNbtFilter filter = tryCompileFastNbtFilter(trimmed);
        if (filter == null) return e -> false;
        return filter.predicate();
    }

    public static boolean evalPredicateInline(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z, String leafJson
    ) {
        return PredicateRuntimeBridge.evalPredicateInline(state, level, exec, x, y, z, leafJson);
    }

    public static boolean evalPredicateInline(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z, Object predRefOrStr
    ) {
        return PredicateRuntimeBridge.evalPredicateInline(state, level, exec, x, y, z, predRefOrStr);
    }

    public static int predDayTime(ServerLevel level, Object periodObj) {
        return PredicateRuntimeBridge.predDayTime(level, periodObj);
    }

    public static boolean predIsRaining(ServerLevel level) {
        return PredicateRuntimeBridge.predIsRaining(level);
    }

    public static boolean predIsThundering(ServerLevel level) {
        return PredicateRuntimeBridge.predIsThundering(level);
    }

    public static boolean predRandomChance(ServerLevel level, float chance) {
        return PredicateRuntimeBridge.predRandomChance(level, chance);
    }

    public static int predRoundScaled(int val, float scale) {
        return PredicateRuntimeBridge.predRoundScaled(val, scale);
    }

    public static boolean predBiomeMatches(ServerLevel level, double x, double y, double z, Object biomeSpecsObj) {
        return PredicateRuntimeBridge.predBiomeMatches(level, x, y, z, biomeSpecsObj);
    }

    public static boolean predBlockMatches(
            JitExecState state, ServerLevel level, double x, double y, double z, Object specObj
    ) {
        return PredicateRuntimeBridge.predBlockMatches(state, level, x, y, z, specObj);
    }

    public static int predLightLevel(ServerLevel level, double x, double y, double z) {
        return PredicateRuntimeBridge.predLightLevel(level, x, y, z);
    }

    public static boolean predCanSeeSky(ServerLevel level, double x, double y, double z) {
        return PredicateRuntimeBridge.predCanSeeSky(level, x, y, z);
    }

    public static boolean predIsSmokey(ServerLevel level, double x, double y, double z, boolean expected) {
        return PredicateRuntimeBridge.predIsSmokey(level, x, y, z, expected);
    }

    public static boolean predEntityType(ServerLevel level, Entity exec, Object specObj) {
        return PredicateRuntimeBridge.predEntityType(level, exec, specObj);
    }

    public static boolean predEntityFlags(Entity exec, int reqMask, int expMask) {
        return PredicateRuntimeBridge.predEntityFlags(exec, reqMask, expMask);
    }

    public static boolean predEntityNbt(Entity exec, String snbt) {
        return PredicateRuntimeBridge.predEntityNbt(exec, snbt);
    }

    public static boolean predEntityDistance(Entity exec, double ox, double oy, double oz, Object specObj) {
        return PredicateRuntimeBridge.predEntityDistance(exec, ox, oy, oz, specObj);
    }

    public static boolean predPlayerGamemode(Entity exec, int mask) {
        return PredicateRuntimeBridge.predPlayerGamemode(exec, mask);
    }

    public static boolean predPlayerInput(Entity exec, int reqMask, int expMask) {
        return PredicateRuntimeBridge.predPlayerInput(exec, reqMask, expMask);
    }

    public static boolean predEntityEffects(Entity exec, Object effectIdsObj) {
        return PredicateRuntimeBridge.predEntityEffects(exec, effectIdsObj);
    }

    // === VANILLA COMMAND COVERAGE ===

    public static float computeFacingPosYaw(Entity exec, double sx, double sy, double sz,
                                            int anchorBit, double tx, double ty, double tz) {
        return VanillaCommandRuntimeOps.computeFacingPosYaw(exec, sx, sy, sz, anchorBit, tx, ty, tz);
    }

    public static float computeFacingPosPitch(Entity exec, double sx, double sy, double sz,
                                              int anchorBit, double tx, double ty, double tz) {
        return VanillaCommandRuntimeOps.computeFacingPosPitch(exec, sx, sy, sz, anchorBit, tx, ty, tz);
    }

    public static float computeFacingEntityYaw(Entity exec, double sx, double sy, double sz,
                                               int srcAnchorBit, Entity target, int tgtAnchorBit) {
        return VanillaCommandRuntimeOps.computeFacingEntityYaw(exec, sx, sy, sz, srcAnchorBit, target, tgtAnchorBit);
    }

    public static float computeFacingEntityPitch(Entity exec, double sx, double sy, double sz,
                                                 int srcAnchorBit, Entity target, int tgtAnchorBit) {
        return VanillaCommandRuntimeOps.computeFacingEntityPitch(exec, sx, sy, sz, srcAnchorBit, target, tgtAnchorBit);
    }

    public static boolean hasChunk(ServerLevel level, double x, double z) {
        return VanillaCommandRuntimeOps.hasChunk(level, x, z);
    }

    public static double getHeightmapY(ServerLevel level, int typeOrd, double x, double z) {
        return VanillaCommandRuntimeOps.getHeightmapY(level, typeOrd, x, z);
    }

    public static boolean checkBiome(ServerLevel level, double x, double y, double z, Object biomeObj) {
        return VanillaCommandRuntimeOps.checkBiome(level, x, y, z, biomeObj);
    }

    public static int checkBlocksRegion(ServerLevel level, double x1, double y1, double z1,
                                        double x2, double y2, double z2,
                                        double dx, double dy, double dz, boolean masked) {
        return VanillaCommandRuntimeOps.checkBlocksRegion(level, x1, y1, z1, x2, y2, z2, dx, dy, dz, masked);
    }

    public static int blockDataExists(ServerLevel level, double x, double y, double z, Object pathObj) {
        return VanillaCommandRuntimeOps.blockDataExists(level, x, y, z, pathObj);
    }

    public static void teleportEntityToEntity(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, Object dstRefObj, Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.teleportEntityToEntity(state, level, exec, x, y, z, srcRefObj, dstRefObj, macroArgs, paramNamesObj);
    }

    public static void teleportEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, double tx, double ty, double tz,
            boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.teleportEntityFacing(state, level, exec, x, y, z, srcRefObj, tx, ty, tz,
                isEnt, faceRefObj, faceAnchorBit, fx, fy, fz, macroArgs, paramNamesObj);
    }

    public static void rotateEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.rotateEntityFacing(state, level, exec, x, y, z, refObj,
                isEnt, faceRefObj, faceAnchorBit, fx, fy, fz, macroArgs, paramNamesObj);
    }

    public static void scoreResetAll(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object holderObj, String optObj, Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.scoreResetAll(state, level, exec, x, y, z, holderObj, optObj, macroArgs, paramNamesObj);
    }

    public static void entityDataGetPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, boolean hasScale, double scale,
            Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.entityDataGetPath(state, level, exec, x, y, z, refObj, pathObj, hasScale, scale, macroArgs, paramNamesObj);
    }

    public static void entityDataModifyPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, int opOrd, int insertIdx, Object valExprObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.entityDataModifyPath(state, level, exec, x, y, z, refObj, pathObj, opOrd, insertIdx, valExprObj, macroArgs, paramNamesObj);
        state.invalidateCssCache();
    }

    public static void entityDataRemovePath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.entityDataRemovePath(state, level, exec, x, y, z, refObj, pathObj, macroArgs, paramNamesObj);
        state.invalidateCssCache();
    }

    public static void blockDataGet(
            JitExecState state, ServerLevel level, double bx, double by, double bz,
            Object pathObj, boolean hasScale, double scale
    ) {
        VanillaCommandRuntimeOps.blockDataGet(state, level, bx, by, bz, pathObj, hasScale, scale);
    }

    public static void blockDataModify(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            double bx, double by, double bz, Object pathObj, int opOrd, int insertIdx,
            Object valExprObj, Object[] macroArgs, Object paramNamesObj
    ) {
        VanillaCommandRuntimeOps.blockDataModify(state, level, exec, x, y, z, bx, by, bz, pathObj, opOrd, insertIdx, valExprObj, macroArgs, paramNamesObj);
    }

    public static void blockDataRemove(
            JitExecState state, ServerLevel level, double bx, double by, double bz, Object pathObj
    ) {
        VanillaCommandRuntimeOps.blockDataRemove(state, level, bx, by, bz, pathObj);
    }

    public static void invokeItemEntityOp(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, int opMode, String slot, String itemSpec, int count, Object rawCmdObj
    ) {
        VanillaCommandRuntimeOps.invokeItemEntityOp(state, level, exec, x, y, z, refObj, nonPlayer, opMode, slot, itemSpec, count, rawCmdObj);
    }

    public static void worldRandom(JitExecState state, ServerLevel level, Entity exec,
                                   int min, int max, boolean hasMin, boolean hasMax, String seqId, boolean isRoll) {
        VanillaCommandRuntimeOps.worldRandom(state, level, exec, min, max, hasMin, hasMax, seqId, isRoll);
    }

    public static void worldTimeQuery(JitExecState state, ServerLevel level, int queryKind) {
        VanillaCommandRuntimeOps.worldTimeQuery(state, level, queryKind);
    }

    public static void invokeTagMacro(
            JitExecState state, ServerLevel level, Object descObj, Object[] callerArgs, Object callerParamNamesObj
    ) {
        VanillaCommandRuntimeOps.invokeTagMacro(state, level, descObj, callerArgs, callerParamNamesObj);
    }

    // === CODEX P0 ABI HELPERS ===

    public static double entityEyeHeight(Entity executor, int anchorBit) {
        return (anchorBit == 1 && executor != null) ? (double) executor.getEyeHeight() : 0.0;
    }

    public static String entityDimensionId(ServerLevel level, Entity entity) {
        if (entity != null && entity.level() != null) {
            return entity.level().dimension().identifier().toString();
        }
        return level != null ? level.dimension().identifier().toString() : "minecraft:overworld";
    }

    public static double dimensionCoordScale(ServerLevel level, String fromDim, String toDim) {
        if (fromDim == null || toDim == null || fromDim.equals(toDim) || level == null) {
            return 1.0;
        }
        MinecraftServer server = level.getServer();
        ServerLevel fromLevel = resolveDimForScale(server, level, fromDim);
        ServerLevel toLevel = resolveDimForScale(server, level, toDim);
        if (fromLevel == null || toLevel == null || fromLevel == toLevel) {
            return 1.0;
        }
        return net.minecraft.world.level.dimension.DimensionType.getTeleportationScale(
                fromLevel.dimensionType(), toLevel.dimensionType());
    }

    private static ServerLevel resolveDimForScale(MinecraftServer server, ServerLevel fallback, String dimStr) {
        if (fallback != null && fallback.dimension().identifier().toString().equals(dimStr)) {
            return fallback;
        }
        if (server == null) return fallback;
        Identifier id = Identifier.tryParse(dimStr);
        if (id == null) return fallback;
        ServerLevel resolved = server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
        return resolved != null ? resolved : fallback;
    }
}
