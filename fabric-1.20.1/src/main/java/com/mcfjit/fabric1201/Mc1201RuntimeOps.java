package com.mcfjit.fabric1201;

import com.mcfjit.fabric1201.mixin.AccessorScore;
import com.mcfjit.fabric1201.mixin.InvokerDisplay;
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
import com.mojang.brigadier.ResultConsumer;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.math.Transformation;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.SlotArgument;
import net.minecraft.commands.arguments.item.ItemInput;
import net.minecraft.commands.arguments.item.ItemParser;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.bossevents.CustomBossEvent;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Brightness;
import net.minecraft.util.Mth;
import net.minecraft.world.Container;
import net.minecraft.world.entity.Attackable;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.MobSpawnType;
import net.minecraft.world.entity.OwnableEntity;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.Targeting;
import net.minecraft.world.entity.TraceableEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.GameRules;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootDataType;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.Team;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;

import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntConsumer;
import java.util.function.Predicate;

/**
 * Minecraft 1.20.1 (Java 17) static runtime bridge implementing the Orthogonal IR v2
 * {@link com.mcfjit.jit.abi.RuntimeAbiSpec} and declarative {@link OpRegistry} table.
 * <p>
 * Follows the separated effect-annotation discipline:
 * <ul>
 *   <li>Direct zero-allocation fast-paths for proven hot primitives: scoreboards ({@link ScoreSlotCache}),
 *       entity selectors ({@link EntityIndexRegistry} + {@link EntityNbtFilterBridge}), 16&sup3;
 *       {@link LevelChunkSection} cache, command storage, {@code Display} fields, {@code tp}/{@code tag},
 *       predicates ({@link PredicateRuntimeBridge}), and {@code execute} queries.</li>
 *   <li>All ~18 mid/low-frequency Vanilla commands execute via {@link #invokeAnnotatedCommand} using
 *       cached Brigadier {@link ParseResults} + {@link Commands#mapSource} with exact compile-time
 *       effect annotations (zero semantic drift across MC versions!).</li>
 * </ul>
 */
public final class Mc1201RuntimeOps {

    private static final int OPAQUE_CACHE_MAX = 4096;
    private static final int DATA_GET_ENTITY_CACHE_MAX = 2048;

    private static final Heightmap.Types[] HEIGHTMAP_BY_ORD = {
            Heightmap.Types.WORLD_SURFACE,
            Heightmap.Types.MOTION_BLOCKING,
            Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
            Heightmap.Types.OCEAN_FLOOR
    };

    private static volatile long CACHE_EPOCH = 1L;

    private static final ConcurrentHashMap<ResourceId, ResourceLocation> RES_LOC_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ResourceLocation> STRING_ID_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<UUID>> UUID_PARSE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceId, Optional<EntityType<?>>> ENTITY_TYPE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<SelectorPlan, CompiledSelector> SELECTOR_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<BlockMatcher, ResolvedBlockMatcher> BLOCK_MATCHER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ResolvedBlockMatcher> DYNAMIC_BLOCK_MATCHER_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, NbtPathArgument.NbtPath> NBT_PATH_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<NbtValue, Transformation> TRANSFORMATION_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<ResourceId, Optional<LootItemCondition>> PREDICATE_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Predicate<ItemStack>> ITEM_PRED_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Optional<ItemInput>> ITEM_SPEC_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Integer> SLOT_ID_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, TagKey<Biome>> BIOME_TAG_CACHE = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, ResourceKey<Biome>> BIOME_KEY_CACHE = new ConcurrentHashMap<>();

    private static final ScoreArithKind[] SCORE_ARITH_VALUES = ScoreArithKind.values();
    private static final StorageOpKind[] STORAGE_OP_VALUES = StorageOpKind.values();

    private static final Set<String> DIRECT_LEAF_SAFE_ROOTS = Set.of(
            "attribute", "bossbar", "clone", "data", "defaultgamemode", "difficulty",
            "fill", "fillbiome", "forceload", "gamemode", "gamerule", "list",
            "me", "msg", "particle", "playsound", "say", "scoreboard", "seed",
            "setblock", "setworldspawn", "spawnpoint", "stopsound", "tag", "team",
            "teammsg", "tell", "tellraw", "time", "title", "tm", "w", "weather", "worldborder"
    );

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
        final ParseResults<CommandSourceStack> parsed;
        final Command<CommandSourceStack> directLeafCmd;
        final CommandContext<CommandSourceStack> directTopCtx;
        final boolean isDirectLeaf;
        final boolean mayMutateCss;

        CachedCommandEntry(String trimmedCmd, ParseResults<CommandSourceStack> parsed) {
            this.trimmedCmd = trimmedCmd;
            this.parsed = parsed;
            String root = firstCommandToken(trimmedCmd);
            this.mayMutateCss = "team".equals(root) || "data".equals(root);
            CommandContext<CommandSourceStack> built = parsed != null ? parsed.getContext().build(trimmedCmd) : null;
            Command<CommandSourceStack> cmd = (built != null
                    && built.getChild() == null
                    && built.getRedirectModifier() == null
                    && DIRECT_LEAF_SAFE_ROOTS.contains(root))
                    ? built.getCommand() : null;
            if (cmd != null) {
                this.directLeafCmd = cmd;
                this.directTopCtx = built;
                this.isDirectLeaf = true;
            } else {
                this.directLeafCmd = null;
                this.directTopCtx = null;
                this.isDirectLeaf = false;
            }
        }
    }

    private static final ConcurrentHashMap<String, CachedCommandEntry> PARSED_CMD_CACHE = new ConcurrentHashMap<>(256);

    private static final Map<String, ParsedDataGetEntity> DATA_GET_ENTITY_CACHE =
            Collections.synchronizedMap(new LinkedHashMap<>(128, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, ParsedDataGetEntity> eldest) {
                    return size() > DATA_GET_ENTITY_CACHE_MAX;
                }
            });

    private static final ThreadLocal<ScoreSlotCache> TL_SCORE_CACHE = ThreadLocal.withInitial(ScoreSlotCache::new);
    private static volatile Thread FAST_SCORE_THREAD;
    private static ScoreSlotCache FAST_SCORE_CACHE;

    private static final ThreadLocal<BlockPos.MutableBlockPos> TL_MUTABLE_POS =
            ThreadLocal.withInitial(BlockPos.MutableBlockPos::new);

    private static final ThreadLocal<DecimalFormat> TL_DECIMAL_FORMAT = ThreadLocal.withInitial(() -> {
        DecimalFormat df = new DecimalFormat("#", DecimalFormatSymbols.getInstance(Locale.ROOT));
        df.setMaximumFractionDigits(15);
        return df;
    });

    private Mc1201RuntimeOps() {}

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

    public static void clearCaches() {
        CACHE_EPOCH++;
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
        ENTITY_TYPE_CACHE.clear();
        SELECTOR_CACHE.clear();
        BLOCK_MATCHER_CACHE.clear();
        DYNAMIC_BLOCK_MATCHER_CACHE.clear();
        NBT_PATH_CACHE.clear();
        PREDICATE_CACHE.clear();
        ITEM_PRED_CACHE.clear();
        ITEM_SPEC_CACHE.clear();
        SLOT_ID_CACHE.clear();
        BIOME_TAG_CACHE.clear();
        BIOME_KEY_CACHE.clear();
        PARSED_CMD_CACHE.clear();
        DATA_GET_ENTITY_CACHE.clear();
        PredicateRuntimeBridge.clearCaches();
        McfJitPredicateFastPathProvider.INSTANCE.clearCaches();
    }

    // =========================================================================
    // 1. SCOREBOARDS (MC 1.20.1 Score + AccessorScore + ScoreSlotCache)
    // =========================================================================

    private static final class ScoreSlotCache {
        private static final int CAP = 16384;
        private static final int MASK = CAP - 1;
        private static final int MAX_PROBE = 4;

        private static final int OBJ_CAP = 256;
        private static final int OBJ_MASK = OBJ_CAP - 1;

        long epoch = 0L;
        ServerScoreboard lastSb;
        long lastGen = -1L;

        final String[] holderStrs = new String[CAP];
        final String[] objStrs = new String[CAP];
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

        void put(String holderStr, String objStr, Objective obj, Score score, boolean isTracked) {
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
            scores[target] = score;
            tracked[target] = isTracked;
            readOnly[target] = obj.getCriteria().isReadOnly();
        }

        private static int mix(int h) {
            h ^= (h >>> 16);
            return h;
        }
    }

    static Objective getObjectiveCached(ServerScoreboard sb, String objName) {
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            return cache.getObjectiveFast(sb, objName);
        }
        return sb.getObjective(objName);
    }

    public static int getNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                return cache.scores[idx].getScore();
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null || !sb.hasPlayerScore(holder, obj)) return 0;
            Score score = sb.getOrCreatePlayerScore(holder, obj);
            cache.put(holder, objective, obj, score, csb.mcfjit$isTracked(obj));
            return score.getScore();
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || !sb.hasPlayerScore(holder, obj)) return 0;
        return sb.getOrCreatePlayerScore(holder, obj).getScore();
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
            if (obj == null || !sb.hasPlayerScore(holder, obj)) return false;
            Score score = sb.getOrCreatePlayerScore(holder, obj);
            cache.put(holder, objective, obj, score, csb.mcfjit$isTracked(obj));
            return true;
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && sb.hasPlayerScore(holder, obj);
    }

    public static boolean isObjectiveWritable(ServerLevel level, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        return obj != null && !obj.getCriteria().isReadOnly();
    }

    /**
     * MC 1.20.1 {@code execute store result/success score} destination write:
     * Vanilla 1.20.1 {@code ExecuteCommand.storeValue()} uses {@code ObjectiveArgument.getObjective()}
     * and writes directly via {@code Score.setScore(int)}, permitting read-only criteria (e.g. {@code health}).
     */
    public static void setNamedScoreForStore(ServerLevel level, String holder, String objective, int value) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                Score s = cache.scores[idx];
                AccessorScore acc = (AccessorScore) s;
                if (acc.mcfjit$getCount() != value || acc.mcfjit$getForceUpdate()) {
                    acc.mcfjit$setCount(value);
                    acc.mcfjit$setForceUpdate(false);
                    if (cache.tracked[idx]) {
                        csb.mcfjit$notifyScoreChanged(s);
                    } else {
                        csb.mcfjit$markDirty();
                    }
                }
                return;
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null) return;
            Score score = sb.getOrCreatePlayerScore(holder, obj);
            score.setScore(value);
            cache.put(holder, objective, obj, score, csb.mcfjit$isTracked(obj));
            return;
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return;
        sb.getOrCreatePlayerScore(holder, obj).setScore(value);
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
                AccessorScore acc = (AccessorScore) s;
                if (acc.mcfjit$getCount() != value || acc.mcfjit$getForceUpdate()) {
                    acc.mcfjit$setCount(value);
                    acc.mcfjit$setForceUpdate(false);
                    if (cache.tracked[idx]) {
                        csb.mcfjit$notifyScoreChanged(s);
                    } else {
                        csb.mcfjit$markDirty();
                    }
                }
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null || obj.getCriteria().isReadOnly()) return false;
            Score score = sb.getOrCreatePlayerScore(holder, obj);
            score.setScore(value);
            cache.put(holder, objective, obj, score, csb.mcfjit$isTracked(obj));
            return true;
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(holder, obj).setScore(value);
        return true;
    }

    public static int resetNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        sb.resetPlayerScore(holder, obj);
        return 1;
    }

    public static int getEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        return getNamedScore(level, entity.getScoreboardName(), objective);
    }

    public static boolean hasEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return false;
        return hasNamedScore(level, entity.getScoreboardName(), objective);
    }

    public static void setEntityScore(ServerLevel level, Entity entity, String objective, int value) {
        setEntityScoreChecked(level, entity, objective, value);
    }

    public static boolean setEntityScoreChecked(ServerLevel level, Entity entity, String objective, int value) {
        if (entity == null) return false;
        return setNamedScoreChecked(level, entity.getScoreboardName(), objective, value);
    }

    public static int resetEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        return resetNamedScore(level, entity.getScoreboardName(), objective);
    }

    public static int enableNamedTrigger(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        Score sc = sb.getOrCreatePlayerScore(holder, obj);
        if (sc.isLocked()) {
            sc.setLocked(false);
            return 1;
        }
        return 0;
    }

    public static int enableEntityTrigger(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        return enableNamedTrigger(level, entity.getScoreboardName(), objective);
    }

    @SuppressWarnings("unchecked")
    public static void scoreResetAll(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object holderObj, String optObj, Object[] macroArgs, Object paramNamesObj
    ) {
        ServerScoreboard sb = level.getScoreboard();
        ScoreHolder irHolder = (ScoreHolder) holderObj;
        Collection<String> targets;
        if (irHolder instanceof ScoreHolder.Named n && "*".equals(n.name())) {
            targets = new ArrayList<>(sb.getTrackedPlayers());
        } else {
            targets = resolveScoreHolderNames(irHolder, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        }
        if (optObj != null && !optObj.isEmpty()) {
            Objective obj = getObjectiveCached(sb, optObj);
            if (obj == null || targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (String h : targets) sb.resetPlayerScore(h, obj);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        } else {
            if (targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (String h : targets) sb.resetPlayerScore(h, null);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        }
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
        List<String> dstHolders = resolveScoreHolderNames(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
        if (dstHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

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
            List<String> srcHolders = resolveScoreHolderNames(sr.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
            if (srcHolders.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            int total = 0;
            for (int i = 0; i < dstHolders.size(); i++) {
                Score dstScore = sb.getOrCreatePlayerScore(dstHolders.get(i), obj);
                for (int j = 0; j < srcHolders.size(); j++) {
                    Score srcScore = sb.getOrCreatePlayerScore(srcHolders.get(j), rhsObj);
                    int av = dstScore.getScore();
                    int bv = srcScore.getScore();
                    switch (kind) {
                        case ASSIGN -> dstScore.setScore(bv);
                        case ADD -> dstScore.setScore(av + bv);
                        case SUB -> dstScore.setScore(av - bv);
                        case MUL -> dstScore.setScore(av * bv);
                        case DIV -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            dstScore.setScore(Mth.floorDiv(av, bv));
                        }
                        case MOD -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            dstScore.setScore(Mth.positiveModulo(av, bv));
                        }
                        case MIN -> dstScore.setScore(Math.min(av, bv));
                        case MAX -> dstScore.setScore(Math.max(av, bv));
                        case SWAP -> {
                            dstScore.setScore(bv);
                            srcScore.setScore(av);
                        }
                        default -> {}
                    }
                }
                total += dstScore.getScore();
            }
            state.lastSuccess = true;
            state.lastResult = total;
            return;
        }

        boolean anySuccess = false;
        int lastVal = 0;
        for (int i = 0; i < dstHolders.size(); i++) {
            String h = dstHolders.get(i);
            switch (kind) {
                case GET -> {
                    if (sb.hasPlayerScore(h, obj)) {
                        anySuccess = true;
                        lastVal = sb.getOrCreatePlayerScore(h, obj).getScore();
                    }
                }
                case ENABLE -> {
                    if (obj.getCriteria() == ObjectiveCriteria.TRIGGER) {
                        Score sc = sb.getOrCreatePlayerScore(h, obj);
                        if (sc.isLocked()) { sc.setLocked(false); anySuccess = true; lastVal++; }
                    }
                }
                case RESET -> {
                    sb.resetPlayerScore(h, obj);
                    anySuccess = true;
                    lastVal++;
                }
                case SET, ASSIGN -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int v = toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    sb.getOrCreatePlayerScore(h, obj).setScore(v);
                    anySuccess = true;
                    lastVal = v;
                }
                case ADD -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    Score sc = sb.getOrCreatePlayerScore(h, obj);
                    int v = sc.getScore() + toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    sc.setScore(v); anySuccess = true; lastVal = v;
                }
                case SUB -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    Score sc = sb.getOrCreatePlayerScore(h, obj);
                    int v = sc.getScore() - toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    sc.setScore(v); anySuccess = true; lastVal = v;
                }
                case MUL -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    Score sc = sb.getOrCreatePlayerScore(h, obj);
                    int v = sc.getScore() * toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    sc.setScore(v); anySuccess = true; lastVal = v;
                }
                case DIV -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int r = toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        Score sc = sb.getOrCreatePlayerScore(h, obj);
                        int v = Mth.floorDiv(sc.getScore(), r);
                        sc.setScore(v); anySuccess = true; lastVal = v;
                    }
                }
                case MOD -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int r = toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        Score sc = sb.getOrCreatePlayerScore(h, obj);
                        int v = Mth.positiveModulo(sc.getScore(), r);
                        sc.setScore(v); anySuccess = true; lastVal = v;
                    }
                }
                case MIN -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    Score sc = sb.getOrCreatePlayerScore(h, obj);
                    int v = Math.min(sc.getScore(), toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    sc.setScore(v); anySuccess = true; lastVal = v;
                }
                case MAX -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    Score sc = sb.getOrCreatePlayerScore(h, obj);
                    int v = Math.max(sc.getScore(), toInt(evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    sc.setScore(v); anySuccess = true; lastVal = v;
                }
                case SWAP -> {}
            }
        }
        state.lastSuccess = anySuccess;
        state.lastResult = anySuccess ? lastVal : 0;
    }

    // =========================================================================
    // 2. SELECTORS (ENTITY INDEX + FILTERING NBT + COMPILED PREDICATE) & RELATIONS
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
        final List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters;
        final EntitySelector vanillaSelector;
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
            cached = SELECTOR_CACHE.computeIfAbsent(plan, Mc1201RuntimeOps::buildCompiledSelector);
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
                                        ResourceLocation tid = parseResourceLocationCached(v.substring(2).trim());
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
                                        ResourceLocation tid = parseResourceLocationCached(v.substring(1).trim());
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
                                        ResourceLocation tid = parseResourceLocationCached(norm);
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
                                        ResourceLocation tid = parseResourceLocationCached(norm);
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
        double bMinX = hasDeltaBox ? (dx < 0.0 ? dx : 0.0) : 0.0;
        double bMinY = hasDeltaBox ? (dy < 0.0 ? dy : 0.0) : 0.0;
        double bMinZ = hasDeltaBox ? (dz < 0.0 ? dz : 0.0) : 0.0;
        double bMaxX = hasDeltaBox ? ((dx < 0.0 ? 0.0 : dx) + 1.0) : 0.0;
        double bMaxY = hasDeltaBox ? ((dy < 0.0 ? 0.0 : dy) + 1.0) : 0.0;
        double bMaxZ = hasDeltaBox ? ((dz < 0.0 ? 0.0 : dz) + 1.0) : 0.0;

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

    private static FastNbtFilter tryCompileFastNbtFilter(String rawVal) {
        boolean negated = rawVal.startsWith("!");
        String snbt = negated ? rawVal.substring(1).trim() : rawVal;
        if (!snbt.startsWith("{") || !snbt.endsWith("}")) return null;
        CompoundTag cmp;
        try {
            cmp = TagParser.parseTag(snbt);
        } catch (Exception e) {
            return null;
        }
        if (cmp.isEmpty()) return new FastNbtFilter(negated, e -> true);

        List<Predicate<Entity>> checks = new ArrayList<>(cmp.size());
        CompoundTag filteredRemainder = null;
        for (String key : cmp.getAllKeys()) {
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
                final String singleKey = rem.getAllKeys().iterator().next();
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateSingle(e, rem, singleKey));
            } else {
                final Set<String> wantedKeys = Set.copyOf(rem.getAllKeys());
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

    private static Predicate<Entity> compileBaseEntityNbtFieldCheck(String key, Tag expected) {
        return switch (key) {
            case "OnGround" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = bt.getAsByte();
                if (bv == 1) yield Entity::onGround;
                if (bv == 0) yield e -> !e.onGround();
                yield e -> false;
            }
            case "Invulnerable" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = bt.getAsByte();
                if (bv == 1) yield Entity::isInvulnerable;
                if (bv == 0) yield e -> !e.isInvulnerable();
                yield e -> false;
            }
            case "NoGravity" -> {
                if (expected instanceof ByteTag bt && bt.getAsByte() == 1) yield Entity::isNoGravity;
                yield e -> false;
            }
            case "Silent" -> {
                if (expected instanceof ByteTag bt && bt.getAsByte() == 1) yield Entity::isSilent;
                yield e -> false;
            }
            case "Glowing" -> {
                if (expected instanceof ByteTag bt && bt.getAsByte() == 1) yield Entity::hasGlowingTag;
                yield e -> false;
            }
            case "Fire" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = st.getAsShort();
                yield e -> (short) e.getRemainingFireTicks() == want;
            }
            case "Air" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = st.getAsShort();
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
                    reqTags[i] = st.getAsString();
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
                        level.dimension().location().toString(), null, null);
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
        EntityIndexAccess idx = TurboConfig.isEntityIndexEnabled() ? EntityIndexRegistry.get(searchLevel) : null;
        if (idx != null && idx.isActive()) {
            Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
            if (dragons == null || dragons.isEmpty()) return;
            for (Entity d : dragons) {
                if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
                    for (Entity part : ed.getSubEntities()) {
                        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                            out.add(part);
                        }
                    }
                }
            }
            return;
        }
        List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons = searchLevel.getDragons();
        for (int i = 0; i < dragons.size(); i++) {
            for (Entity part : dragons.get(i).getSubEntities()) {
                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                    out.add(part);
                }
            }
        }
    }

    private static int countMatchingDragonParts(
            ServerLevel searchLevel, double x, double y, double z, CompiledSelector cs, int remainingCap
    ) {
        if (remainingCap <= 0) return 0;
        int found = 0;
        EntityIndexAccess idx = TurboConfig.isEntityIndexEnabled() ? EntityIndexRegistry.get(searchLevel) : null;
        if (idx != null && idx.isActive()) {
            Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
            if (dragons == null || dragons.isEmpty()) return 0;
            for (Entity d : dragons) {
                if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
                    for (Entity part : ed.getSubEntities()) {
                        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                            if (++found >= remainingCap) return found;
                        }
                    }
                }
            }
            return found;
        }
        List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons = searchLevel.getDragons();
        for (int i = 0; i < dragons.size(); i++) {
            for (Entity part : dragons.get(i).getSubEntities()) {
                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs)) {
                    if (++found >= remainingCap) return found;
                }
            }
        }
        return found;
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
            GameType gt = sp.gameMode.getGameModeForPlayer();
            if (gt == null || (cs.gamemodeAllowedMask & gamemodeBitForType(gt)) == 0) return false;
        }
        if (cs.hasPositiveTeam || cs.requireAnyTeam || !cs.excludedTeams.isEmpty()) {
            if (!(e instanceof LivingEntity)) return false;
            Team team = e.getTeam();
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
            String sbName = e.getScoreboardName();
            for (Map.Entry<String, ScoreRange> entry : plan.scoreFilters().entrySet()) {
                Objective obj = getObjectiveCached(sb, entry.getKey());
                if (obj == null || !sb.hasPlayerScore(sbName, obj)) return false;
                int val = sb.getOrCreatePlayerScore(sbName, obj).getScore();
                if (!entry.getValue().matches(val)) return false;
            }
        }
        if (!cs.nbtFilters.isEmpty()) {
            for (int i = 0; i < cs.nbtFilters.size(); i++) {
                FastNbtFilter f = cs.nbtFilters.get(i);
                boolean hit = f.predicate().test(e);
                if (f.negated() ? hit : !hit) return false;
            }
        }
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
                Entity l = (exec instanceof Mob m) ? m.getLeashHolder() : null;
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
    // 3. ENTITY FIELD READS / WRITES, SYNC FENCES & GENERAL DATA PATHS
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
            case DISPLAY_INTERPOLATION -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getInterpolationDuration() : 0.0;
            case DISPLAY_START_INTERPOLATION -> (target instanceof Display d) ? ((InvokerDisplay) d).mcfjit$getInterpolationDelay() : 0.0;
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
            case FALL_DISTANCE -> target.fallDistance;
            case SELECTED_ITEM_SLOT -> (target instanceof Player p) ? p.getInventory().selected : 0.0;
            case NO_AI -> (target instanceof Mob m && m.isNoAi()) ? 1.0 : 0.0;
            default -> 0.0;
        };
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

    public static void syncEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        // Setters already mark SynchedEntityData dirty on MC 1.20.1.
    }

    public static void syncEntityLocal(Entity target) {
        // Intentional no-op on MC 1.20.1.
    }

    static void applyEntityFieldWrite(Entity target, EntityFieldId field, Object val) {
        if (target == null || target instanceof Player) {
            return;
        }
        switch (field) {
            case DISPLAY_TRANSFORMATION -> {
                if (target instanceof Display display) {
                    if (val instanceof NbtValue nv) {
                        Transformation t = TRANSFORMATION_CACHE.computeIfAbsent(nv, key -> {
                            Tag mcTag = irNbtToMcTag(key);
                            return Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result().orElse(null);
                        });
                        if (t != null) {
                            ((InvokerDisplay) display).mcfjit$setTransformation(t);
                        }
                    } else if (val instanceof Tag mcTag) {
                        Transformation.EXTENDED_CODEC.parse(NbtOps.INSTANCE, mcTag).result()
                                .ifPresent(t -> ((InvokerDisplay) display).mcfjit$setTransformation(t));
                    }
                }
            }
            case DISPLAY_INTERPOLATION -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setInterpolationDuration(toInt(val));
                }
            }
            case DISPLAY_START_INTERPOLATION -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setInterpolationDelay(toInt(val));
                }
            }
            case DISPLAY_VIEW_RANGE -> {
                if (target instanceof Display display) {
                    ((InvokerDisplay) display).mcfjit$setViewRange((float) toDouble(val));
                }
            }
            case DISPLAY_BRIGHTNESS -> {
                if (target instanceof Display display) {
                    if (val instanceof NbtValue.NbtCompound cmp) {
                        int b = cmp.get("block") != null ? cmp.get("block").asInt() : 0;
                        int s = cmp.get("sky") != null ? cmp.get("sky").asInt() : 0;
                        ((InvokerDisplay) display).mcfjit$setBrightnessOverride(new Brightness(b, s));
                    } else if (val instanceof CompoundTag cmp) {
                        int b = cmp.getInt("block");
                        int s = cmp.getInt("sky");
                        ((InvokerDisplay) display).mcfjit$setBrightnessOverride(new Brightness(b, s));
                    } else {
                        ((InvokerDisplay) display).mcfjit$setBrightnessOverride(Brightness.unpack(toInt(val)));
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
            case FALL_DISTANCE -> target.fallDistance = (float) toDouble(val);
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
                        if (el instanceof StringTag st) target.addTag(st.getAsString());
                    }
                }
            }
            default -> {}
        }
    }

    private static void mergeEntityNbt(Entity entity, CompoundTag patch) {
        if (entity instanceof Player) return;
        UUID savedUuid = entity.getUUID();
        CompoundTag full = entity.saveWithoutId(new CompoundTag());
        full.merge(patch);
        entity.load(full);
        entity.setUUID(savedUuid);
    }

    @SuppressWarnings("unchecked")
    public static void entityDataGetPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, boolean hasScale, double scale,
            Object[] macroArgs, Object paramNamesObj
    ) {
        Entity e = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (e == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        Tag found = (path == null || path.isEmpty()) ? null : tryFastReadEntityNbtPath(e, path);
        if (found == null) {
            CompoundTag partial = saveEntityForCompiledPath(e, path);
            found = (path == null || path.isEmpty()) ? partial : readMcTagPath(partial, path);
        }
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(nt.getAsDouble() * scale);
            return;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    public static void entityDataModifyPath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, int opOrd, int insertIdx, Object valExprObj,
            Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity e = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag val = evalMcNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, params);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        StorageOpKind op = STORAGE_OP_VALUES[opOrd];
        UUID savedUuid = e.getUUID();

        // Filtered destination no-op check: serialize ONLY the single target top-level key first.
        String dstKey = TurboConfig.isNbtFilterEnabled() ? extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = modifyMcTagPath(partialDst, path, op, val, insertIdx);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            CompoundTag full = e.saveWithoutId(new CompoundTag());
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            e.load(full);
            e.setUUID(savedUuid);
            state.invalidateCssCache();
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }

        CompoundTag full = e.saveWithoutId(new CompoundTag());
        boolean ok = modifyMcTagPath(full, path, op, val, insertIdx);
        if (ok) {
            e.load(full);
            e.setUUID(savedUuid);
            state.invalidateCssCache();
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    @SuppressWarnings("unchecked")
    public static void entityDataRemovePath(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, Object pathObj, Object[] macroArgs, Object paramNamesObj
    ) {
        Entity e = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (e == null || e instanceof Player) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompiledPath path = (CompiledPath) pathObj;
        UUID savedUuid = e.getUUID();
        String dstKey = TurboConfig.isNbtFilterEnabled() ? extractTopLevelKey(path) : null;
        if (dstKey != null) {
            CompoundTag partialDst = EntityNbtFilterBridge.saveForTopKey(e, dstKey);
            boolean changed = removeMcTagPath(partialDst, path);
            if (!changed) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            CompoundTag full = e.saveWithoutId(new CompoundTag());
            Tag updatedTop = partialDst.get(dstKey);
            if (updatedTop != null) full.put(dstKey, updatedTop);
            else full.remove(dstKey);
            e.load(full);
            e.setUUID(savedUuid);
            state.invalidateCssCache();
            state.lastSuccess = true;
            state.lastResult = 1;
            return;
        }
        CompoundTag full = e.saveWithoutId(new CompoundTag());
        boolean ok = removeMcTagPath(full, path);
        if (ok) {
            e.load(full);
            e.setUUID(savedUuid);
            state.invalidateCssCache();
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    static boolean isPosLoaded(ServerLevel level, BlockPos pos) {
        return level.isInWorldBounds(pos) && level.hasChunkAt(pos);
    }

    public static int blockDataExists(ServerLevel level, double x, double y, double z, Object pathObj) {
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) return -1;
        CompoundTag tag = be.saveWithFullMetadata();
        CompiledPath path = (CompiledPath) pathObj;
        return (path == null || path.isEmpty() || readMcTagPath(tag, path) != null) ? 1 : 0;
    }

    public static void blockDataGet(
            JitExecState state, ServerLevel level, double bx, double by, double bz,
            Object pathObj, boolean hasScale, double scale
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag tag = be.saveWithFullMetadata();
        CompiledPath path = (CompiledPath) pathObj;
        Tag found = (path == null || path.isEmpty()) ? tag : readMcTagPath(tag, path);
        if (found == null || found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        if (hasScale) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(nt.getAsDouble() * scale);
            return;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
    }

    @SuppressWarnings("unchecked")
    public static void blockDataModify(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            double bx, double by, double bz, Object pathObj, int opOrd, int insertIdx,
            Object valExprObj, Object[] macroArgs, Object paramNamesObj
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        Tag val = evalMcNbtExpr((NbtValueExpr) valExprObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        if (val == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag full = be.saveWithFullMetadata();
        boolean ok = modifyMcTagPath(full, (CompiledPath) pathObj, STORAGE_OP_VALUES[opOrd], val, insertIdx);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    public static void blockDataRemove(
            JitExecState state, ServerLevel level, double bx, double by, double bz, Object pathObj
    ) {
        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!isPosLoaded(level, pos)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        BlockEntity be = level.getBlockEntity(pos);
        if (be == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        CompoundTag full = be.saveWithFullMetadata();
        boolean ok = removeMcTagPath(full, (CompiledPath) pathObj);
        if (ok) {
            saveBlockEntityNbt(level, pos, be, full);
        }
        state.lastSuccess = ok;
        state.lastResult = ok ? 1 : 0;
    }

    private static void saveBlockEntityNbt(ServerLevel level, BlockPos pos, BlockEntity be, CompoundTag full) {
        if (!isPosLoaded(level, pos)) return;
        BlockState bs = level.getBlockState(pos);
        be.load(full);
        be.setChanged();
        level.sendBlockUpdated(pos, bs, bs, 3);
    }

    // =========================================================================
    // 4. TELEPORT, ROTATE, SUMMON, KILL, TAG, ITEM REPLACE & EXECUTE QUERIES
    // =========================================================================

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
        if (target == null || !Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        float yaw = Mth.wrapDegrees(hasRot ? tyaw : target.getYRot());
        float pitch = Mth.wrapDegrees(hasRot ? tpitch : target.getXRot());
        if (target instanceof ServerPlayer || target.level() != level) {
            if (!target.teleportTo(level, tx, ty, tz, Set.of(), yaw, pitch)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        } else {
            target.setPos(tx, ty, tz);
            if (hasRot) {
                target.setYRot(yaw);
                target.setXRot(pitch);
                target.setYHeadRot(yaw);
            }
        }
        applyPostTeleportState(target);
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntityToEntity(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, Object dstRefObj, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<Entity> srcs = resolveEntities((EntityRef) srcRefObj, level, exec, x, y, z, macroArgs, params);
        Entity dst = resolveEntityRef((EntityRef) dstRefObj, level, exec, x, y, z, macroArgs, params);
        if (srcs.isEmpty() || dst == null || !(dst.level() instanceof ServerLevel dstLevel)) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        double dx = dst.getX(), dy = dst.getY(), dz = dst.getZ();
        if (!Level.isInSpawnableBounds(BlockPos.containing(dx, dy, dz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        float yaw = Mth.wrapDegrees(dst.getYRot());
        float pitch = Mth.wrapDegrees(dst.getXRot());
        for (int i = 0; i < srcs.size(); i++) {
            Entity s = srcs.get(i);
            if (s instanceof ServerPlayer || s.level() != dstLevel) {
                if (!s.teleportTo(dstLevel, dx, dy, dz, Set.of(), yaw, pitch)) continue;
            } else {
                s.setPos(dx, dy, dz);
                s.setYRot(yaw);
                s.setXRot(pitch);
                s.setYHeadRot(yaw);
            }
            applyPostTeleportState(s);
        }
        state.lastSuccess = true;
        state.lastResult = srcs.size();
    }

    @SuppressWarnings("unchecked")
    public static void teleportEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object srcRefObj, double tx, double ty, double tz,
            boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        List<Entity> srcs = resolveEntities((EntityRef) srcRefObj, level, exec, x, y, z, macroArgs, params);
        Entity faceEnt = null;
        if (isEnt) {
            faceEnt = resolveEntityRef((EntityRef) faceRefObj, level, exec, x, y, z, macroArgs, params);
            if (faceEnt == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        if (srcs.isEmpty() || !Level.isInSpawnableBounds(BlockPos.containing(tx, ty, tz))) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        EntityAnchorArgument.Anchor srcAnchor = (state.matAnchor & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        EntityAnchorArgument.Anchor tgtAnchor = (faceAnchorBit & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        Vec3 targetVec = isEnt ? tgtAnchor.apply(faceEnt) : new Vec3(fx, fy, fz);

        for (int i = 0; i < srcs.size(); i++) {
            Entity s = srcs.get(i);
            if (s instanceof ServerPlayer || s.level() != level) {
                if (!s.teleportTo(level, tx, ty, tz, Set.of(),
                        Mth.wrapDegrees(s.getYRot()), Mth.wrapDegrees(s.getXRot()))) {
                    continue;
                }
            } else {
                s.setPos(tx, ty, tz);
            }
            if (isEnt && s instanceof ServerPlayer sp) {
                sp.lookAt(srcAnchor, faceEnt, tgtAnchor);
            } else {
                s.lookAt(srcAnchor, targetVec);
            }
            applyPostTeleportState(s);
        }
        state.lastSuccess = true;
        state.lastResult = srcs.size();
    }

    private static void applyPostTeleportState(Entity target) {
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
                    id -> BuiltInRegistries.ENTITY_TYPE.getOptional(toResourceLocation(id)));
        }
        if (optType.isEmpty()) return null;
        EntityType<?> type = optType.get();
        if (!type.canSummon()) return null;

        Entity entity = type.create(level);
        if (entity == null) return null;
        entity.moveTo(x, y, z, entity.getYRot(), entity.getXRot());
        if (entity instanceof Mob mob) {
            mob.finalizeSpawn(level, level.getCurrentDifficultyAt(mob.blockPosition()), MobSpawnType.COMMAND, null, null);
        }
        if (!level.tryAddFreshEntityWithPassengers(entity)) {
            return null;
        }
        return entity;
    }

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
        target.setYRot(yaw);
        target.setYHeadRot(yaw);
        target.setXRot(pitch);
        target.yRotO = yaw;
        target.xRotO = pitch;
        state.lastSuccess = true;
        state.lastResult = 1;
    }

    @SuppressWarnings("unchecked")
    public static void rotateEntityFacing(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean isEnt, Object faceRefObj, int faceAnchorBit,
            double fx, double fy, double fz, Object[] macroArgs, Object paramNamesObj
    ) {
        List<String> params = (List<String>) paramNamesObj;
        Entity target = resolveEntityRef((EntityRef) refObj, level, exec, x, y, z, macroArgs, params);
        Entity faceEnt = null;
        if (isEnt) {
            faceEnt = resolveEntityRef((EntityRef) faceRefObj, level, exec, x, y, z, macroArgs, params);
            if (faceEnt == null) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
        }
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        EntityAnchorArgument.Anchor srcAnchor = (state.matAnchor & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        EntityAnchorArgument.Anchor tgtAnchor = (faceAnchorBit & 1) == 1
                ? EntityAnchorArgument.Anchor.EYES : EntityAnchorArgument.Anchor.FEET;
        if (isEnt && target instanceof ServerPlayer sp) {
            sp.lookAt(srcAnchor, faceEnt, tgtAnchor);
        } else {
            Vec3 vec = isEnt ? tgtAnchor.apply(faceEnt) : new Vec3(fx, fy, fz);
            target.lookAt(srcAnchor, vec);
        }
        state.lastSuccess = true;
        state.lastResult = 1;
    }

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
        List<Entity> targets = resolveEntities((EntityRef) targetRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
        int count = targets.size();
        for (int i = 0; i < count; i++) {
            targets.get(i).kill();
        }
        state.lastSuccess = count > 0;
        state.lastResult = count;
    }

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
        List<Entity> targets = resolveEntities((EntityRef) targetRefObj, level, exec, x, y, z, null, List.of());
        int changed = 0;
        for (int i = 0; i < targets.size(); i++) {
            Entity e = targets.get(i);
            boolean ok = add ? e.addTag(tag) : e.removeTag(tag);
            if (ok) changed++;
        }
        state.lastSuccess = changed > 0;
        state.lastResult = changed;
    }

    public static void invokeItemEntityOp(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object refObj, boolean nonPlayer, int opMode, String slotSpec, String itemSpec, int count, Object rawCmdObj
    ) {
        if (opMode == 0 && slotSpec != null && itemSpec != null && !itemSpec.isEmpty()) {
            Integer slotId = parseSlotIdCached(slotSpec);
            Optional<ItemInput> optItem = parseItemCached(level, itemSpec);
            if (slotId != null && optItem.isPresent()) {
                List<Entity> targets = resolveEntities((EntityRef) refObj, level, exec, x, y, z, null, List.of());
                int changed = 0;
                try {
                    for (int i = 0; i < targets.size(); i++) {
                        Entity e = targets.get(i);
                        SlotAccess sa = e.getSlot(slotId);
                        if (sa != null && sa.set(optItem.get().createItemStack(count, false))) {
                            changed++;
                            if (e instanceof ServerPlayer sp) {
                                sp.containerMenu.broadcastChanges();
                            }
                        }
                    }
                    state.lastSuccess = changed > 0;
                    state.lastResult = changed;
                    return;
                } catch (Exception ignored) {
                    // Fall through to cached Brigadier command on count > maxStackSize etc.
                }
            }
        }
        executeCachedCommand(state, level, (String) rawCmdObj);
    }

    public static float computeFacingPosYaw(Entity exec, double sx, double sy, double sz,
                                            int anchorBit, double tx, double ty, double tz) {
        double dx = tx - sx;
        double dz = tz - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    public static float computeFacingPosPitch(Entity exec, double sx, double sy, double sz,
                                              int anchorBit, double tx, double ty, double tz) {
        double oy = sy + ((anchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double dx = tx - sx;
        double dy = ty - oy;
        double dz = tz - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
    }

    public static float computeFacingEntityYaw(Entity exec, double sx, double sy, double sz,
                                               int srcAnchorBit, Entity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double dx = target.getX() - sx;
        double dz = target.getZ() - sz;
        return Mth.wrapDegrees((float) (Mth.atan2(dz, dx) * 57.2957763671875) - 90.0f);
    }

    public static float computeFacingEntityPitch(Entity exec, double sx, double sy, double sz,
                                                 int srcAnchorBit, Entity target, int tgtAnchorBit) {
        if (target == null) return 0.0f;
        double oy = sy + ((srcAnchorBit & 1) == 1 && exec != null ? exec.getEyeHeight() : 0.0);
        double ty = target.getY() + ((tgtAnchorBit & 1) == 1 ? target.getEyeHeight() : 0.0);
        double dx = target.getX() - sx;
        double dy = ty - oy;
        double dz = target.getZ() - sz;
        double horiz = Math.sqrt(dx * dx + dz * dz);
        return Mth.wrapDegrees((float) (-(Mth.atan2(dy, horiz) * 57.2957763671875)));
    }

    public static boolean hasChunk(ServerLevel level, double x, double z) {
        return level.hasChunk(SectionPos.blockToSectionCoord(Mth.floor(x)),
                SectionPos.blockToSectionCoord(Mth.floor(z)));
    }

    public static double getHeightmapY(ServerLevel level, int typeOrd, double x, double z) {
        Heightmap.Types type = (typeOrd >= 0 && typeOrd < HEIGHTMAP_BY_ORD.length)
                ? HEIGHTMAP_BY_ORD[typeOrd]
                : Heightmap.Types.WORLD_SURFACE;
        return level.getHeight(type, Mth.floor(x), Mth.floor(z));
    }

    public static boolean checkBiome(ServerLevel level, double x, double y, double z, Object biomeObj) {
        BlockPos pos = BlockPos.containing(x, y, z);
        if (!level.isLoaded(pos)) return false;
        String spec = String.valueOf(biomeObj);
        Holder<Biome> holder = level.getBiome(pos);
        if (spec.startsWith("#")) {
            TagKey<Biome> tag = BIOME_TAG_CACHE.computeIfAbsent(spec, s -> {
                ResourceLocation id = parseResourceLocationCached(s.substring(1));
                return id == null ? null : TagKey.create(Registries.BIOME, id);
            });
            return tag != null && holder.is(tag);
        }
        ResourceKey<Biome> key = BIOME_KEY_CACHE.computeIfAbsent(spec, s -> {
            ResourceLocation id = parseResourceLocationCached(s);
            return id == null ? null : ResourceKey.create(Registries.BIOME, id);
        });
        return key != null && holder.is(key);
    }

    public static int checkBlocksRegion(
            ServerLevel level,
            double sx1, double sy1, double sz1,
            double sx2, double sy2, double sz2,
            double dx, double dy, double dz,
            boolean masked
    ) {
        int x1 = Mth.floor(sx1), y1 = Mth.floor(sy1), z1 = Mth.floor(sz1);
        int x2 = Mth.floor(sx2), y2 = Mth.floor(sy2), z2 = Mth.floor(sz2);
        int minX = Math.min(x1, x2), maxX = Math.max(x1, x2);
        int minY = Math.min(y1, y2), maxY = Math.max(y1, y2);
        int minZ = Math.min(z1, z2), maxZ = Math.max(z1, z2);
        int ox = Mth.floor(dx), oy = Mth.floor(dy), oz = Mth.floor(dz);
        int spanX = maxX - minX + 1, spanY = maxY - minY + 1, spanZ = maxZ - minZ + 1;
        long vol = (long) spanX * (long) spanY * (long) spanZ;
        int maxVol = level.getGameRules().getInt(GameRules.RULE_COMMAND_MODIFICATION_BLOCK_LIMIT);
        if (vol > maxVol) return -1;

        BlockPos srcMin = new BlockPos(minX, minY, minZ);
        BlockPos srcMax = new BlockPos(maxX, maxY, maxZ);
        BlockPos dstMin = new BlockPos(ox, oy, oz);
        if (!isPosLoaded(level, srcMin) || !isPosLoaded(level, srcMax)
                || !isPosLoaded(level, dstMin)
                || !level.hasChunksAt(srcMin, srcMax)) {
            return -1;
        }
        if (!masked && !level.hasChunksAt(ox, oz, ox + spanX - 1, oz + spanZ - 1)) {
            return -1;
        }

        BlockPos.MutableBlockPos sPos = new BlockPos.MutableBlockPos();
        BlockPos.MutableBlockPos dPos = new BlockPos.MutableBlockPos();
        int matched = 0;
        for (int z = 0; z < spanZ; z++) {
            for (int y = 0; y < spanY; y++) {
                for (int x = 0; x < spanX; x++) {
                    sPos.set(minX + x, minY + y, minZ + z);
                    dPos.set(ox + x, oy + y, oz + z);
                    BlockState sState = level.getBlockState(sPos);
                    if (masked && sState.isAir()) continue;
                    if (masked && !level.hasChunkAt(dPos)) return -1;
                    BlockState dState = level.getBlockState(dPos);
                    if (!sState.equals(dState)) return 0;
                    BlockEntity sBe = level.getBlockEntity(sPos);
                    BlockEntity dBe = level.getBlockEntity(dPos);
                    if (sBe != null || dBe != null) {
                        if (sBe == null || dBe == null) return 0;
                        CompoundTag sTag = sBe.saveWithoutMetadata();
                        CompoundTag dTag = dBe.saveWithoutMetadata();
                        if (!sTag.equals(dTag)) return 0;
                    }
                    matched++;
                }
            }
        }
        return matched;
    }

    public static void worldRandom(
            JitExecState state, ServerLevel level, Entity exec,
            int min, int max, boolean hasMin, boolean hasMax, String seqId, boolean isRoll
    ) {
        int lo = hasMin ? min : Integer.MIN_VALUE;
        int hi = hasMax ? max : Integer.MAX_VALUE;
        long span = (long) hi - (long) lo;
        if (span <= 0L || span >= 2147483647L) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        int rolled = Mth.randomBetweenInclusive(level.getRandom(), lo, hi);
        if (isRoll && level.getServer() != null) {
            Component name = exec != null ? exec.getDisplayName() : Component.literal("Server");
            level.getServer().getPlayerList().broadcastSystemMessage(
                    Component.translatable("commands.random.roll", name, rolled, lo, hi), false);
        }
        state.lastSuccess = true;
        state.lastResult = rolled;
    }

    public static void worldTimeQuery(JitExecState state, ServerLevel level, int queryKind) {
        int val = switch (queryKind) {
            case 0 -> (int) (level.getDayTime() % 24000L);
            case 1 -> (int) (level.getGameTime() % 2147483647L);
            case 2 -> (int) ((level.getDayTime() / 24000L) % 2147483647L);
            default -> 0;
        };
        state.lastSuccess = true;
        state.lastResult = val;
    }

    // =========================================================================
    // 5. BLOCKS (16^3 SECTION CACHE), PREDICATES & ITEMS
    // =========================================================================

    private record ResolvedBlockMatcher(Block block, TagKey<Block> tag, Map<String, String> stateProps) {}

    private static ResolvedBlockMatcher resolveBlockMatcher(BlockMatcher bm) {
        ResolvedBlockMatcher cached = BLOCK_MATCHER_CACHE.get(bm);
        if (cached != null) return cached;
        return BLOCK_MATCHER_CACHE.computeIfAbsent(bm, Mc1201RuntimeOps::buildResolvedBlockMatcher);
    }

    private static ResolvedBlockMatcher buildResolvedBlockMatcher(BlockMatcher m) {
        ResourceLocation id = toResourceLocation(m.blockId());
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

    static BlockState getBlockStateCachedPackage(JitExecState state, ServerLevel level, int bx, int by, int bz) {
        return getBlockStateCached(state, level, bx, by, bz);
    }

    private static boolean matchesResolvedBlock(BlockState blockState, ResolvedBlockMatcher rbm) {
        if (rbm.tag != null) {
            if (!blockState.is(rbm.tag)) return false;
        } else {
            if (rbm.block == null || !blockState.is(rbm.block)) return false;
        }
        if (!rbm.stateProps.isEmpty()) {
            for (Map.Entry<String, String> e : rbm.stateProps.entrySet()) {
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
                Optional<LootItemCondition> opt = PREDICATE_CACHE.get(predId);
                if (opt == null) {
                    opt = PREDICATE_CACHE.computeIfAbsent(predId, id -> lookupNamedPredicate(level, id));
                }
                if (opt.isEmpty()) {
                    slot.runtimeCache = PredicateRuntimeBridge.NOT_FOUND;
                    slot.runtimeCacheEpoch = epoch;
                    return false;
                }
                cond = opt.get();
                slot.runtimeCache = cond;
                slot.runtimeCacheEpoch = epoch;
            }
        } else {
            ResourceId predId = (ResourceId) predIdObj;
            Optional<LootItemCondition> opt = PREDICATE_CACHE.get(predId);
            if (opt == null) {
                opt = PREDICATE_CACHE.computeIfAbsent(predId, id -> lookupNamedPredicate(level, id));
            }
            if (opt.isEmpty()) return false;
            cond = opt.get();
        }
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, new Vec3(x, y, z))
                .withOptionalParameter(LootContextParams.THIS_ENTITY, exec)
                .create(LootContextParamSets.COMMAND);
        LootContext ctx = new LootContext.Builder(params).create(null);
        ctx.pushVisitedElement(LootContext.createVisitedEntry(cond));
        return cond.test(ctx);
    }

    private static Optional<LootItemCondition> lookupNamedPredicate(ServerLevel level, ResourceId id) {
        ResourceLocation mcId = ResourceLocation.tryBuild(id.namespace(), id.path());
        if (mcId == null) return Optional.empty();
        return Optional.ofNullable(level.getServer().getLootData().getElement(LootDataType.PREDICATE, mcId));
    }

    public static int checkEntityItems(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetRefObj,
            String slotSpec,
            String itemPredRaw
    ) {
        Integer slotId = parseSlotIdCached(slotSpec);
        if (slotId == null) return 0;
        Predicate<ItemStack> pred = resolveItemPredicate(level, itemPredRaw);
        if (pred == null) return 0;

        List<Entity> targets = resolveEntities((EntityRef) targetRefObj, level, exec, x, y, z, null, List.of());
        int total = 0;
        for (int t = 0; t < targets.size(); t++) {
            SlotAccess sa = targets.get(t).getSlot(slotId);
            if (sa != null) {
                ItemStack stack = sa.get();
                if (!stack.isEmpty() && pred.test(stack)) {
                    total += stack.getCount();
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
        Integer slotId = parseSlotIdCached(slotSpec);
        if (slotId == null) return -1;
        Predicate<ItemStack> pred = resolveItemPredicate(level, itemPredRaw);
        if (pred == null) return -1;

        BlockPos pos = BlockPos.containing(bx, by, bz);
        if (!isPosLoaded(level, pos)) return -1;
        BlockEntity be = level.getBlockEntity(pos);
        if (!(be instanceof Container container)) return -1;
        if (slotId < 0 || slotId >= container.getContainerSize()) return 0;
        ItemStack stack = container.getItem(slotId);
        return (!stack.isEmpty() && pred.test(stack)) ? stack.getCount() : 0;
    }

    static Predicate<ItemStack> resolveItemPredicate(ServerLevel level, String raw) {
        return ITEM_PRED_CACHE.computeIfAbsent(raw, s -> {
            try {
                CommandBuildContext ctx = CommandBuildContext.simple(level.registryAccess(), level.enabledFeatures());
                return ItemPredicateArgument.itemPredicate(ctx).parse(new StringReader(s));
            } catch (Exception e) {
                return stack -> false;
            }
        });
    }

    private static Integer parseSlotIdCached(String slotSpec) {
        if (slotSpec == null || slotSpec.isEmpty()) return null;
        Integer cached = SLOT_ID_CACHE.get(slotSpec);
        if (cached != null) return cached == Integer.MIN_VALUE ? null : cached;
        int parsed;
        try {
            parsed = SlotArgument.slot().parse(new StringReader(slotSpec));
        } catch (Exception e) {
            parsed = Integer.MIN_VALUE;
        }
        SLOT_ID_CACHE.put(slotSpec, parsed);
        return parsed == Integer.MIN_VALUE ? null : parsed;
    }

    private static Optional<ItemInput> parseItemCached(ServerLevel level, String spec) {
        return ITEM_SPEC_CACHE.computeIfAbsent(spec, s -> {
            try {
                ItemParser.ItemResult res = ItemParser.parseForItem(level.holderLookup(Registries.ITEM), new StringReader(s));
                return Optional.of(new ItemInput(res.item(), res.nbt()));
            } catch (Exception e) {
                return Optional.empty();
            }
        });
    }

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
     * including root compound filters like {@code {ActiveEffects:[{Id:5b}]}}.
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
                case "Pos", "Rotation", "Motion", "OnGround", "Invulnerable", "Fire", "Air", "UUID", "FallDistance" -> Boolean.TRUE;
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
                case "FallDistance" -> FloatTag.valueOf(e.fallDistance);
                case "UUID" -> new IntArrayTag(UUIDUtil.uuidToIntArray(e.getUUID()));
                case "Tags" -> {
                    Set<String> tags = e.getTags();
                    if (tags.isEmpty()) yield null;
                    ListTag lt = new ListTag();
                    for (String t : tags) lt.add(StringTag.valueOf(t));
                    yield lt;
                }
                case "interpolation_duration" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getInterpolationDuration()) : null;
                case "start_interpolation" -> (e instanceof Display d) ? IntTag.valueOf(((InvokerDisplay) d).mcfjit$getInterpolationDelay()) : null;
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
        // MC 1.20.1 ItemDisplay / ItemEntity legacy `item.tag[...]` fast-path
        if (segs.size() >= 2 && "item".equals(k)
                && segs.get(1) instanceof CompiledPath.PathSegment.FieldKey fk1 && "tag".equals(fk1.key())) {
            ItemStack stack = null;
            if (e instanceof Display.ItemDisplay id) {
                SlotAccess sa = id.getSlot(0);
                if (sa != null) stack = sa.get();
            } else if (e instanceof ItemEntity ie) {
                stack = ie.getItem();
            }
            if (stack == null || stack.isEmpty() || !stack.hasTag()) return null;
            CompoundTag itemTag = stack.getTag();
            if (itemTag == null) return null;
            if (segs.size() == 2) return itemTag.copy();
            CompiledPath tail = new CompiledPath(segs.subList(2, segs.size()), path.rawPath());
            return readMcTagPath(itemTag, tail);
        }
        return null;
    }

    // =========================================================================
    // 6. COMMAND STORAGE & STORE SINKS
    // =========================================================================

    public static boolean storageExists(ServerLevel level, Object nsObj, Object pathObj) {
        ResourceLocation id = toResourceLocation((ResourceId) nsObj);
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
        ResourceLocation storageId = toResourceLocation(ns);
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
        if (sink instanceof StateLoc.Score st) {
            if (st.slot().holder() instanceof ScoreHolder.Named n) {
                setNamedScoreForStore(level, n.name(), st.slot().objective(), val);
            } else {
                ServerScoreboard sb = level.getScoreboard();
                Objective obj = getObjectiveCached(sb, st.slot().objective());
                if (obj == null) return;
                List<String> holders = resolveScoreHolderNames(st.slot().holder(), level, exec, x, y, z, null, List.of());
                for (int i = 0; i < holders.size(); i++) {
                    sb.getOrCreatePlayerScore(holders.get(i), obj).setScore(val);
                }
            }
        } else if (sink instanceof StateLoc.Storage st) {
            ResourceLocation sid = toResourceLocation(st.ns());
            CommandStorage storage = level.getServer().getCommandStorage();
            CompoundTag root = storage.get(sid);
            Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
            if (modifyMcTagPath(root, st.path(), StorageOpKind.SET, boxed, 0)) {
                storage.set(sid, root);
            }
        } else if (sink instanceof StateLoc.EntityField ef) {
            Entity e = resolveEntityRef(ef.entity(), level, exec, x, y, z, null, List.of());
            if (e != null) {
                applyEntityFieldWrite(e, ef.field(), val * scale);
            }
        } else if (sink instanceof StateLoc.EntityPath ep) {
            Entity e = resolveEntityRef(ep.entity(), level, exec, x, y, z, null, List.of());
            if (e != null && !(e instanceof Player)) {
                UUID savedUuid = e.getUUID();
                CompoundTag full = e.saveWithoutId(new CompoundTag());
                Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                if (modifyMcTagPath(full, ep.path(), StorageOpKind.SET, boxed, 0)) {
                    e.load(full);
                    e.setUUID(savedUuid);
                }
            }
        } else if (sink instanceof StateLoc.BlockPath bp) {
            double bx = bp.pos().x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.pos().x().value() : bp.pos().x().value();
            double by = bp.pos().y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.pos().y().value() : bp.pos().y().value();
            double bz = bp.pos().z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.pos().z().value() : bp.pos().z().value();
            BlockPos pos = BlockPos.containing(bx, by, bz);
            if (!isPosLoaded(level, pos)) return;
            BlockEntity be = level.getBlockEntity(pos);
            if (be != null) {
                CompoundTag full = be.saveWithFullMetadata();
                Tag boxed = irNbtToMcTag(numType.boxScaled(val, scale));
                if (modifyMcTagPath(full, bp.path(), StorageOpKind.SET, boxed, 0)) {
                    saveBlockEntityNbt(level, pos, be, full);
                }
            }
        } else if (sink instanceof StateLoc.Bossbar bb) {
            CustomBossEvent bar = level.getServer().getCustomBossEvents().get(toResourceLocation(bb.id()));
            if (bar != null) {
                if (bb.isMax()) {
                    bar.setMax(Math.max(1, val));
                } else {
                    bar.setValue(val);
                }
            }
        }
    }

    // =========================================================================
    // 7. ANNOTATED VANILLA COMMANDS, VISUAL/AUDIO, OPAQUE & MACRO ABI STUBS
    // =========================================================================

    public static void invokeVisualAudio(JitExecState state, ServerLevel level, int kindOrdinal, Object rawTextObj) {
        if (rawTextObj instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) rawTextObj);
        }
    }

    /**
     * Unified runtime entrypoint for ALL ~18 effect-annotated mid/low-frequency Vanilla commands
     * using an inline {@link CommandCacheSlot}.
     */
    public static void invokeAnnotatedCommand(JitExecState state, ServerLevel level, Object cmdSlotOrStr, boolean invalidatesBlockCache) {
        if (cmdSlotOrStr instanceof CommandCacheSlot slot) {
            executeCachedCommandSlot(state, level, slot);
        } else {
            executeCachedCommand(state, level, (String) cmdSlotOrStr);
        }
        if (invalidatesBlockCache) {
            state.invalidateBlockCache();
        }
    }

    /**
     * Legacy ABI-compatible entry point accepting raw {@link String}.
     */
    public static void invokeAnnotatedCommand(JitExecState state, ServerLevel level, String rawCmd, boolean invalidatesBlockCache) {
        executeCachedCommand(state, level, rawCmd);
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
        executeCachedCommand(state, level, rawText);
        state.invalidateBlockCache();
    }

    // ABI-complete macro stubs (MC 1.20.1 has no $ function macros, but bytecode compiler ABI expects them)

    public static Object[] extractMacroArgs(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object descObj, Object[] callerArgs, Object callerParamNamesObj
    ) {
        SemanticToCfgLowerer.MacroCallDesc desc = (SemanticToCfgLowerer.MacroCallDesc) descObj;
        return new Object[desc.targetParamNames().size()];
    }

    public static int macroArgAsInt(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0;
        return toInt(args[idx]);
    }

    public static double macroArgAsDouble(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0;
        return toDouble(args[idx]);
    }

    public static float macroArgAsFloat(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return 0.0f;
        return (float) toDouble(args[idx]);
    }

    public static String macroArgAsString(Object[] args, int idx) {
        if (args == null || idx < 0 || idx >= args.length || args[idx] == null) return "";
        return stringifyMacroArg(args[idx]);
    }

    public static void invokeMacroTemplateLine(
            JitExecState state, ServerLevel level, Object rawTemplateObj, Object lineParamNamesObj,
            Object[] macroArgs, Object fnParamNamesObj
    ) {
        String cmd = (rawTemplateObj instanceof MacroTemplateSlot slot)
                ? slot.trimmedTemplate()
                : String.valueOf(rawTemplateObj);
        executeCachedCommand(state, level, cmd);
        state.invalidateBlockCache();
    }

    public static void invokeDynamicMacro(
            JitExecState state, ServerLevel level, Object descObj, Object[] callerArgs, Object callerParamNamesObj
    ) {
        state.lastSuccess = false;
        state.lastResult = 0;
    }

    public static void invokeTagMacro(
            JitExecState state, ServerLevel level, Object descObj, Object[] callerArgs, Object callerParamNamesObj
    ) {
        state.lastSuccess = false;
        state.lastResult = 0;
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
        if (!cmd.startsWith("data get entity ")) {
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

    private static boolean tryFastDataGetEntityDispatch(
            JitExecState state,
            ServerLevel fallbackLevel,
            String rawCmd
    ) {
        if (rawCmd == null) return false;
        String cmd = trimLeadingSlash(rawCmd.trim());
        if (!cmd.startsWith("data get entity ")) return false;
        ParsedDataGetEntity parsed = parseDataGetEntityCached(cmd);
        if (!parsed.supported()) return false;

        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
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
                        null, null);
                target = parsed.vanillaSelector().findSingleEntity(css);
            } catch (Exception e) {
                target = null;
            }
        }
        if (target == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }

        CompoundTag partial = EntityNbtFilterBridge.saveForPath(target, parsed.nbtPath());
        List<Tag> matches;
        try {
            matches = parsed.nbtPath().get(partial);
        } catch (Exception e) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        if (matches.size() != 1) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        Tag found = matches.get(0);
        if (parsed.hasScale()) {
            if (!(found instanceof NumericTag nt)) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return true;
            }
            state.lastSuccess = true;
            state.lastResult = Mth.floor(nt.getAsDouble() * parsed.scale());
            return true;
        }
        if (found instanceof EndTag) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return true;
        }
        state.lastSuccess = true;
        state.lastResult = mcTagDataGetResult(found, 1.0);
        return true;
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
            entry = lookupOrParseCommand(execLevel.getServer(), cmd);
            if (entry != null) {
                slot.runtimeCache = entry;
                slot.runtimeCacheEpoch = epoch;
            }
        }
        executeCachedEntry(state, execLevel, entry);
    }

    /**
     * Executes a Vanilla MC 1.20.1 command via cached Brigadier {@link ParseResults} + {@link Commands#mapSource}
     * (with zero-allocation direct leaf {@link Command#run} fast-path and {@link JitExecState} CSS reuse).
     */
    static void executeCachedCommand(JitExecState state, ServerLevel fallbackLevel, String rawCmd) {
        if (rawCmd == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        String cmd = trimLeadingSlash(rawCmd.trim());
        if (cmd.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        ServerLevel execLevel = resolveMaterializedLevel(state, fallbackLevel);
        CachedCommandEntry entry = lookupOrParseCommand(execLevel.getServer(), cmd);
        executeCachedEntry(state, execLevel, entry);
    }

    private static CachedCommandEntry lookupOrParseCommand(MinecraftServer server, String cmd) {
        CachedCommandEntry entry = PARSED_CMD_CACHE.get(cmd);
        if (entry != null) {
            return entry;
        }
        CommandDispatcher<CommandSourceStack> dispatcher = server.getCommands().getDispatcher();
        ParseResults<CommandSourceStack> parsed = null;
        try {
            ParseResults<CommandSourceStack> p = dispatcher.parse(cmd, server.getFunctions().getGameLoopSender());
            if (!p.getReader().canRead() && Commands.getParseException(p) == null) {
                parsed = p;
            }
        } catch (Throwable ignored) {
            parsed = null;
        }
        if (parsed == null) {
            return null;
        }
        entry = new CachedCommandEntry(cmd, parsed);
        if (PARSED_CMD_CACHE.size() >= OPAQUE_CACHE_MAX) {
            PARSED_CMD_CACHE.clear();
        }
        CachedCommandEntry prev = PARSED_CMD_CACHE.putIfAbsent(cmd, entry);
        return prev != null ? prev : entry;
    }

    private static void executeCachedEntry(JitExecState state, ServerLevel execLevel, CachedCommandEntry entry) {
        if (entry == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        Entity exec = (Entity) state.matExecutor;
        // Direct leaf command fast-path: skips Commands.mapSource, dispatcher.execute, and 5 box arrays
        // with 100% Vanilla MC 1.20.1 CommandFunction$CommandEntry parity!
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
            } catch (Throwable t) {
                ServerJitManager.LOGGER.debug("Cached leaf command error on '{}': {}", entry.trimmedCmd, t.toString());
                state.lastSuccess = false;
                state.lastResult = 0;
            } finally {
                if (entry.mayMutateCss) {
                    state.invalidateCssCache();
                }
            }
            return;
        }

        CommandDispatcher<CommandSourceStack> dispatcher = execLevel.getServer().getCommands().getDispatcher();
        final boolean[] cbFired = {false};
        final boolean[] ok = {false};
        final int[] resVal = {0};
        final boolean[] didReturn = {false};
        final int[] retVal = {0};

        CommandSourceStack css = materializeSource(
                execLevel, exec,
                state.matX, state.matY, state.matZ,
                state.matYaw, state.matPitch,
                state.matAnchor, state.matDimension,
                (ctx, success, result) -> {
                    cbFired[0] = true;
                    ok[0] = success;
                    resVal[0] = result;
                },
                v -> {
                    didReturn[0] = true;
                    retVal[0] = v;
                });

        try {
            int ret = dispatcher.execute(Commands.mapSource(entry.parsed, s -> css));
            if (cbFired[0]) {
                state.lastSuccess = ok[0];
                state.lastResult = resVal[0];
            } else {
                state.lastSuccess = ret != 0;
                state.lastResult = ret;
            }
        } catch (CommandSyntaxException e) {
            state.lastSuccess = false;
            state.lastResult = 0;
        } catch (Throwable t) {
            ServerJitManager.LOGGER.debug("Cached command execution error on '{}': {}", entry.trimmedCmd, t.toString());
            state.lastSuccess = false;
            state.lastResult = 0;
        } finally {
            state.invalidateCssCache();
        }
        if (didReturn[0]) {
            state.hasReturned = true;
            state.returnSuccess = true;
            state.returnValue = retVal[0];
        }
    }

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
                null, null);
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

    private static String trimLeadingSlash(String s) {
        return s.startsWith("/") ? s.substring(1) : s;
    }

    public static CommandSourceStack materializeSource(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            float yaw, float pitch,
            int anchorFlags,
            String dim,
            ResultConsumer<CommandSourceStack> callback,
            IntConsumer returnValueConsumer
    ) {
        ServerLevel actualLevel = level;
        if (dim != null && !dim.isEmpty() && !dim.equals(level.dimension().location().toString())) {
            ResourceLocation dimId = parseResourceLocationCached(dim);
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
                2,
                textName,
                displayName,
                actualLevel.getServer(),
                exec
        ).withSuppressedOutput();
        if ((anchorFlags & 1) == 1) {
            css = css.withAnchor(EntityAnchorArgument.Anchor.EYES);
        }
        if (callback != null) {
            css = css.withCallback(callback);
        }
        if (returnValueConsumer != null) {
            css = css.withReturnValueConsumer(returnValueConsumer);
        }
        return css;
    }

    static ServerLevel resolveMaterializedLevel(JitExecState state, ServerLevel fallback) {
        if (state.matLevel instanceof ServerLevel sl) {
            fallback = sl;
        }
        if (state.matDimension != null && !state.matDimension.isEmpty()
                && !state.matDimension.equals(fallback.dimension().location().toString())) {
            ResourceLocation dimId = parseResourceLocationCached(state.matDimension);
            if (dimId != null) {
                ServerLevel target = fallback.getServer().getLevel(ResourceKey.create(Registries.DIMENSION, dimId));
                if (target != null) return target;
            }
        }
        return fallback;
    }

    // =========================================================================
    // 8. MC 1.20.1 NBT PATH TRAVERSAL & CONVERSION HELPERS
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
                        for (Tag t : targets) {
                            if (!(t instanceof CompoundTag)) yield false;
                        }
                        boolean changed = false;
                        for (Tag t : targets) {
                            CompoundTag tc = (CompoundTag) t;
                            CompoundTag before = tc.copy();
                            tc.merge(cmp);
                            if (!before.equals(tc)) changed = true;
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
                    if (segs.get(i + 1) instanceof CompiledPath.PathSegment.Index) {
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
                    if (!(existing instanceof CompoundTag ec)) yield false;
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
                    if (!(existing instanceof CollectionTag<?> col)) yield false;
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
                if (!(list.get(pos) instanceof CollectionTag<?> innerCol)) return false;
                return insertIntoCollectionTagExact(innerCol, effInsertIdx, value);
            }
        }
        return false;
    }

    private static boolean insertIntoCollectionTagExact(CollectionTag<?> col, int rawIndex, Tag value) {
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
        NbtPathArgument.NbtPath parsed = new NbtPathArgument().parse(new StringReader(raw));
        NBT_PATH_CACHE.put(raw, parsed);
        return parsed;
    }

    static int mcTagDataGetResult(Tag tag, double scale) {
        if (tag instanceof NumericTag nt) return Mth.floor(nt.getAsDouble() * scale);
        if (tag instanceof StringTag st) return st.getAsString().length();
        if (tag instanceof ListTag lt) return lt.size();
        if (tag instanceof CompoundTag ct) return ct.size();
        if (tag instanceof IntArrayTag ia) return ia.size();
        if (tag instanceof ByteArrayTag ba) return ba.size();
        if (tag instanceof LongArrayTag la) return la.size();
        return 0;
    }

    // =========================================================================
    // 9. ENTITY RESOLUTION, EXPRESSION EVALUATION & CONVERSION HELPERS
    // =========================================================================

    static Entity resolveEntityRef(
            EntityRef ref,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            return exec;
        }
        if (ref instanceof EntityRef.SingleSelector ss) {
            return selectSingleEntity(level, exec, x, y, z, ss.selector());
        }
        if (ref instanceof EntityRef.MacroEntity me) {
            int idx = paramNames.indexOf(me.paramName());
            if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) return null;
            return findByNameOrUuid(level, stringifyMacroArg(macroArgs[idx]));
        }
        return null;
    }

    private static List<Entity> resolveEntities(
            EntityRef ref, ServerLevel level, Entity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            return exec == null ? List.of() : List.of(exec);
        }
        if (ref instanceof EntityRef.SingleSelector ss) {
            return selectEntitiesTyped(level, exec, x, y, z, ss.selector(), true);
        }
        Entity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        return e == null ? List.of() : List.of(e);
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
                        level.dimension().location().toString(), null, null);
                List<? extends Entity> found = es.findEntities(css);
                return found.isEmpty() ? null : found.get(0);
            } catch (Exception ignored) {}
        }
        return null;
    }

    static List<String> resolveScoreHolderNames(
            ScoreHolder holder,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (holder instanceof ScoreHolder.Named n) {
            return List.of(n.name());
        }
        if (holder instanceof ScoreHolder.SelfEntity) {
            return exec == null ? List.of() : List.of(exec.getScoreboardName());
        }
        if (holder instanceof ScoreHolder.Selected sel) {
            List<Entity> ents = selectEntitiesTyped(level, exec, x, y, z, sel.selector(), true);
            if (ents.isEmpty()) return List.of();
            List<String> out = new ArrayList<>(ents.size());
            for (int i = 0; i < ents.size(); i++) {
                out.add(ents.get(i).getScoreboardName());
            }
            return out;
        }
        if (holder instanceof ScoreHolder.MacroHolder mh) {
            int idx = paramNames.indexOf(mh.paramName());
            Object val = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : "";
            return List.of(stringifyMacroArg(val));
        }
        return List.of();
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
        if (expr instanceof Expr.Const c) {
            return c.value();
        }
        if (expr instanceof Expr.MacroArg ma) {
            int idx = paramNames.indexOf(ma.paramName());
            return (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
        }
        if (expr instanceof Expr.Load ld) {
            StateLoc loc = ld.loc();
            if (loc instanceof StateLoc.Score sc) {
                if (sc.slot().holder() instanceof ScoreHolder.Named n) {
                    return getNamedScore(level, n.name(), sc.slot().objective());
                }
                ServerScoreboard sb = level.getScoreboard();
                Objective obj = getObjectiveCached(sb, sc.slot().objective());
                if (obj == null) return 0;
                List<String> hs = resolveScoreHolderNames(sc.slot().holder(), level, exec, x, y, z, macroArgs, paramNames);
                if (hs.isEmpty() || !sb.hasPlayerScore(hs.get(0), obj)) return 0;
                return sb.getOrCreatePlayerScore(hs.get(0), obj).getScore();
            }
            if (loc instanceof StateLoc.Storage st) {
                CompoundTag root = level.getServer().getCommandStorage().get(toResourceLocation(st.ns()));
                Tag t = readMcTagPath(root, st.path());
                return t == null ? null : mcTagToJava(t);
            }
            return 0;
        }
        if (expr instanceof Expr.Vec3 v) {
            return new double[]{
                    toDouble(evalExpr(v.x(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.y(), level, exec, x, y, z, macroArgs, paramNames)),
                    toDouble(evalExpr(v.z(), level, exec, x, y, z, macroArgs, paramNames))
            };
        }
        if (expr instanceof Expr.NbtTemplate nt) {
            return evalMcNbtExpr(nt.template(), level, exec, x, y, z, macroArgs, paramNames);
        }
        return 0;
    }

    static Tag evalMcNbtExpr(
            NbtValueExpr expr,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (expr instanceof NbtValueExpr.Literal l) {
            return irNbtToMcTag(l.value());
        }
        if (expr instanceof NbtValueExpr.FromStorage fs) {
            CompoundTag root = level.getServer().getCommandStorage().get(toResourceLocation(fs.ns()));
            Tag t = readMcTagPath(root, fs.path());
            return t == null ? null : t.copy();
        }
        if (expr instanceof NbtValueExpr.FromEntity fe) {
            Entity e = resolveEntityRef(fe.target(), level, exec, x, y, z, macroArgs, paramNames);
            if (e == null) return null;
            Tag fast = tryFastReadEntityNbtPath(e, fe.path());
            if (fast != null) return fast;
            CompoundTag partial = saveEntityForCompiledPath(e, fe.path());
            Tag t = readMcTagPath(partial, fe.path());
            return t == null ? null : t.copy();
        }
        if (expr instanceof NbtValueExpr.FromBlock fb) {
            CoordExpr bp = fb.pos();
            double bx = bp.x().kind() == CoordExpr.CoordKind.RELATIVE ? x + bp.x().value() : bp.x().value();
            double by = bp.y().kind() == CoordExpr.CoordKind.RELATIVE ? y + bp.y().value() : bp.y().value();
            double bz = bp.z().kind() == CoordExpr.CoordKind.RELATIVE ? z + bp.z().value() : bp.z().value();
            BlockPos pos = BlockPos.containing(bx, by, bz);
            if (!isPosLoaded(level, pos)) return null;
            BlockEntity be = level.getBlockEntity(pos);
            if (be == null) return null;
            CompoundTag tag = be.saveWithFullMetadata();
            Tag t = fb.path().isEmpty() ? tag : readMcTagPath(tag, fb.path());
            return t == null ? null : t.copy();
        }
        if (expr instanceof NbtValueExpr.StringSlice ss) {
            Tag src = evalMcNbtExpr(ss.source(), level, exec, x, y, z, macroArgs, paramNames);
            if (src == null) return null;
            String str = (src instanceof StringTag st) ? st.getAsString() : src.toString();
            int len = str.length();
            int start = ss.start() == null ? 0 : toInt(evalExpr(ss.start(), level, exec, x, y, z, macroArgs, paramNames));
            int end = ss.end() == null ? len : toInt(evalExpr(ss.end(), level, exec, x, y, z, macroArgs, paramNames));
            if (start < 0) start += len;
            if (end < 0) end += len;
            if (start < 0 || end > len || start > end) return null;
            return StringTag.valueOf(str.substring(start, end));
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            int idx = paramNames.indexOf(mp.paramName());
            Object v = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : null;
            if (v == null) return null;
            if (mp.numericHint() != null) {
                return irNbtToMcTag(mp.numericHint().boxScaled(1, toDouble(v)));
            }
            return javaToMcTag(v);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound c) {
            CompoundTag cmp = new CompoundTag();
            for (Map.Entry<String, NbtValueExpr> e : c.entries().entrySet()) {
                Tag v = evalMcNbtExpr(e.getValue(), level, exec, x, y, z, macroArgs, paramNames);
                if (v != null) cmp.put(e.getKey(), v);
            }
            return cmp;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateList l) {
            ListTag list = new ListTag();
            for (NbtValueExpr el : l.elements()) {
                Tag v = evalMcNbtExpr(el, level, exec, x, y, z, macroArgs, paramNames);
                if (v != null) list.add(v);
            }
            return list;
        }
        return null;
    }

    public static Tag irNbtToMcTag(NbtValue v) {
        if (v instanceof NbtValue.NbtByte b) return ByteTag.valueOf(b.value());
        if (v instanceof NbtValue.NbtShort s) return ShortTag.valueOf(s.value());
        if (v instanceof NbtValue.NbtInt i) return IntTag.valueOf(i.value());
        if (v instanceof NbtValue.NbtLong l) return LongTag.valueOf(l.value());
        if (v instanceof NbtValue.NbtFloat f) return FloatTag.valueOf(f.value());
        if (v instanceof NbtValue.NbtDouble d) return DoubleTag.valueOf(d.value());
        if (v instanceof NbtValue.NbtString s) return StringTag.valueOf(s.value());
        if (v instanceof NbtValue.NbtIntArray a) return new IntArrayTag(a.values());
        if (v instanceof NbtValue.NbtDoubleArray a) {
            ListTag lt = new ListTag();
            for (double d : a.values()) lt.add(DoubleTag.valueOf(d));
            return lt;
        }
        if (v instanceof NbtValue.NbtCompound c) {
            CompoundTag cmp = new CompoundTag();
            for (Map.Entry<String, NbtValue> e : c.entries().entrySet()) {
                cmp.put(e.getKey(), irNbtToMcTag(e.getValue()));
            }
            return cmp;
        }
        if (v instanceof NbtValue.NbtList l) {
            ListTag lt = new ListTag();
            for (NbtValue el : l.elements()) {
                lt.add(irNbtToMcTag(el));
            }
            return lt;
        }
        return EndTag.INSTANCE;
    }

    public static Object mcTagToJava(Tag t) {
        if (t instanceof IntTag i) return i.getAsInt();
        if (t instanceof ByteTag b) return (int) b.getAsByte();
        if (t instanceof ShortTag s) return (int) s.getAsShort();
        if (t instanceof LongTag l) return l.getAsLong();
        if (t instanceof FloatTag f) return (double) f.getAsFloat();
        if (t instanceof DoubleTag d) return d.getAsDouble();
        if (t instanceof StringTag s) return s.getAsString();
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
        if (val instanceof StringTag st) return st.getAsString();
        if (val instanceof FloatTag ft) return TL_DECIMAL_FORMAT.get().format(ft.getAsFloat());
        if (val instanceof DoubleTag dt) return TL_DECIMAL_FORMAT.get().format(dt.getAsDouble());
        if (val instanceof ByteTag bt) return Integer.toString(bt.getAsByte());
        if (val instanceof ShortTag st) return Integer.toString(st.getAsShort());
        if (val instanceof LongTag lt) return Long.toString(lt.getAsLong());
        if (val instanceof IntTag it) return Integer.toString(it.getAsInt());
        if (val instanceof NbtValue nv) return nv.asString();
        return String.valueOf(val);
    }

    static ResourceLocation toResourceLocation(ResourceId id) {
        ResourceLocation cached = RES_LOC_CACHE.get(id);
        if (cached != null) return cached;
        return RES_LOC_CACHE.computeIfAbsent(id, k -> new ResourceLocation(k.namespace(), k.path()));
    }

    static ResourceLocation parseResourceLocationCached(String raw) {
        if (raw == null || raw.isEmpty()) return null;
        ResourceLocation cached = STRING_ID_CACHE.get(raw);
        if (cached != null) return cached;
        return STRING_ID_CACHE.computeIfAbsent(raw, ResourceLocation::tryParse);
    }

    private static int toInt(Object v) {
        if (v instanceof Integer i) return i;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NumericTag nt) return nt.getAsInt();
        if (v instanceof NbtValue nv) return nv.asInt();
        return v == null ? 0 : Integer.parseInt(String.valueOf(v));
    }

    private static double toDouble(Object v) {
        if (v instanceof Double d) return d;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NumericTag nt) return nt.getAsDouble();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return v == null ? 0.0 : Double.parseDouble(String.valueOf(v));
    }

    private static boolean toBool(Object v) {
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        if (v instanceof NumericTag nt) return nt.getAsInt() != 0;
        if (v instanceof NbtValue nv) return nv.asBoolean();
        return Boolean.parseBoolean(String.valueOf(v));
    }

    // =========================================================================
    // 10. PREDICATE IR V2 DELEGATES
    // =========================================================================

    static Predicate<Entity> compileFastNbtPredicatePackage(String snbt) {
        String trimmed = snbt == null ? "" : snbt.trim();
        if (!trimmed.startsWith("{")) return e -> false;
        FastNbtFilter filter = tryCompileFastNbtFilter(trimmed);
        return filter == null ? (e -> false) : filter.predicate();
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

    // =========================================================================
    // 11. DIMENSION SCALE & LOCAL-ANCHOR ABI HELPERS
    // =========================================================================

    public static double entityEyeHeight(Entity executor, int anchorBit) {
        return (anchorBit == 1 && executor != null) ? (double) executor.getEyeHeight() : 0.0;
    }

    public static String entityDimensionId(ServerLevel level, Entity entity) {
        if (entity != null && entity.level() != null) {
            return entity.level().dimension().location().toString();
        }
        return level != null ? level.dimension().location().toString() : "minecraft:overworld";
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
        return DimensionType.getTeleportationScale(fromLevel.dimensionType(), toLevel.dimensionType());
    }

    private static ServerLevel resolveDimForScale(MinecraftServer server, ServerLevel fallback, String dimStr) {
        if (fallback != null && fallback.dimension().location().toString().equals(dimStr)) {
            return fallback;
        }
        if (server == null) return fallback;
        ResourceLocation id = ResourceLocation.tryParse(dimStr);
        if (id == null) return fallback;
        ServerLevel resolved = server.getLevel(ResourceKey.create(Registries.DIMENSION, id));
        return resolved != null ? resolved : fallback;
    }
}
