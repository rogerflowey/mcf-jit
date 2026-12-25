package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.fabric12111.mixin.MixinPlayerScores;
import com.mcfjit.fabric12111.mixin.MixinScoreboard;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.ProjectedCommandGrammar;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.ShadowSpillMeta;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.*;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.Vec2Argument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
//? }
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
//? if >=1.20.5 {
import net.minecraft.server.ReloadableServerRegistries;
//? }
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
//? }
import net.minecraft.tags.TagKey;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//? if >=1.20.5 {
import net.minecraft.world.item.component.CustomData;
//? }
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering all pre-0.5.0 stabilization fixes for {@code :fabric}
 * across MC 1.21.1, 1.21.4, 1.21.8, and 1.21.11.
 */
class Pre050FabricFixesTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();
    private int nextEntityId = 1;

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
        ServerRuntimeCaches.clearHeadlessCaches();
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed setting " + declaring.getSimpleName() + "." + name, e);
        }
    }

    private static Object getField(Object target, Class<?> declaring, String name) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException("Failed getting " + declaring.getSimpleName() + "." + name, e);
        }
    }

    // =========================================================================
    // Test Doubles (100% MC 1.21.1–1.21.11 Stonecutter-compatible)
    // =========================================================================

    private static final class StubPlayerList extends DedicatedPlayerList {
        List<ServerPlayer> online = new ArrayList<>();
        StubPlayerList() { super(null, null, null); }
        @Override public List<ServerPlayer> getPlayers() { return online; }
        @Override public void broadcastAll(net.minecraft.network.protocol.Packet<?> packet) {}
    }

    private static final class StubCommands extends Commands {
        CommandDispatcher<CommandSourceStack> disp;
        StubCommands() { super(null, null); }
        @Override public CommandDispatcher<CommandSourceStack> getDispatcher() { return disp; }
    }

    private static final class StubFnManager extends ServerFunctionManager {
        CommandSourceStack loopSender;
        StubFnManager() { super(null, null); }
        @Override public CommandSourceStack getGameLoopSender() { return loopSender; }
    }

    private static final class InMemoryStorage extends CommandStorage {
        //? if >=1.21.11 {
        Map<net.minecraft.resources.Identifier, CompoundTag> data = new HashMap<>();
        InMemoryStorage() { super(null); }
        @Override public CompoundTag get(net.minecraft.resources.Identifier id) {
            CompoundTag found = data.get(id);
            return found != null ? found : new CompoundTag();
        }
        @Override public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            data.put(id, tag);
        }
        //? } else {
        //Map<net.minecraft.resources.ResourceLocation, CompoundTag> data = new HashMap<>();
        //InMemoryStorage() { super(null); }
        //@Override public CompoundTag get(net.minecraft.resources.ResourceLocation id) {
        //    CompoundTag found = data.get(id);
        //    return found != null ? found : new CompoundTag();
        //}
        //@Override public void set(net.minecraft.resources.ResourceLocation id, CompoundTag tag) {
        //    data.put(id, tag);
        //}
        //? }
    }

    private static final class TestServer extends DedicatedServer {
        List<ServerLevel> allLevels = new ArrayList<>();
        ServerScoreboard sb;
        StubPlayerList pl;
        Commands cmds;
        ServerFunctionManager fns;
        CommandStorage storage;

        TestServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Iterable<ServerLevel> getAllLevels() { return allLevels; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public DedicatedPlayerList getPlayerList() { return pl; }
        @Override public Commands getCommands() { return cmds; }
        @Override public ServerFunctionManager getFunctions() { return fns; }
        @Override public CommandStorage getCommandStorage() { return storage; }
        //? if >=1.20.5 {
        @Override public ReloadableServerRegistries.Holder reloadableRegistries() {
            return new ReloadableServerRegistries.Holder(RegistryAccess.EMPTY);
        }
        //? } else {
        //@Override public net.minecraft.world.level.storage.loot.LootDataManager getLootData() {
        //    return new net.minecraft.world.level.storage.loot.LootDataManager();
        //}
        //? }
        //? if >=1.21.11 {
        @Override public PermissionSet getFunctionCompilationPermissions() {
            return LevelBasedPermissionSet.GAMEMASTER;
        }
        //? } else {
        //@Override public int getFunctionCompilationLevel() { return 2; }
        //? }
    }

    private static final class TestTrackableScore extends Score implements TrackableScore {
        boolean removed;
        @Override public boolean mcfjit$isRemoved() { return removed; }
        @Override public void mcfjit$markRemoved() { removed = true; }
    }

    private static final class TestTrackablePlayerScores implements TrackablePlayerScores {
        final Reference2ObjectOpenHashMap<Objective, Score> scores = new Reference2ObjectOpenHashMap<>();
        boolean detached;
        Scoreboard owner;
        String holderName;
        UUID parsedUuid;

        TestTrackablePlayerScores(Scoreboard owner, String holderName) {
            this.owner = owner;
            this.holderName = holderName;
            this.parsedUuid = HolderBucketIndex.tryParseUuid(holderName);
        }

        @Override public Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores() { return scores; }
        @Override public boolean mcfjit$isDetached() { return detached; }
        @Override public void mcfjit$markDetached() {
            detached = true;
            for (Score s : scores.values()) {
                if (s instanceof TrackableScore ts) ts.mcfjit$markRemoved();
            }
        }
        @Override public Scoreboard mcfjit$getOwner() { return owner; }
        @Override public void mcfjit$setOwner(Scoreboard owner) { this.owner = owner; }
        @Override public String mcfjit$getHolderName() { return holderName; }
        @Override public UUID mcfjit$getParsedUuid() { return parsedUuid; }
        @Override public void mcfjit$setHolderIdentity(Scoreboard owner, String holderName, UUID parsedUuid) {
            this.owner = owner;
            this.holderName = holderName;
            this.parsedUuid = parsedUuid;
        }
    }

    private static final class FullTestScoreboard extends ServerScoreboard
            implements CachedServerScoreboard, ShadowSpillScoreboardAccess {
        final Map<String, TestTrackablePlayerScores> map = new HashMap<>();
        final Reference2ObjectOpenHashMap<Objective, HolderBucketIndex> byObj = new Reference2ObjectOpenHashMap<>();
        final Reference2ObjectOpenHashMap<PlayerTeam, HolderBucketIndex> byTeam = new Reference2ObjectOpenHashMap<>();
        @Nullable JitExecState activeSpillState;
        long objGen = 1L;
        long newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long nonUuidInsertEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long teamGen = ScoreRuntimeOps.nextInitialHolderEpoch();
        int getObjectiveCalls;
        int getPlayerScoreInfoCalls;
        int getOrCreateCalls;

        FullTestScoreboard(MinecraftServer server) {
            super(server);
        }

        @Override protected void setDirty() {}

        @Override @Nullable public JitExecState mcfjit$getActiveSpillState() { return activeSpillState; }
        @Override public void mcfjit$setActiveSpillState(@Nullable JitExecState s) { activeSpillState = s; }

        @Override public Objective getObjective(String name) {
            getObjectiveCalls++;
            return super.getObjective(name);
        }

        @Override public boolean addPlayerToTeam(String playerName, PlayerTeam team) {
            boolean res = super.addPlayerToTeam(playerName, team);
            teamGen++;
            HolderBucketIndex b = byTeam.get(team);
            if (b != null) b.add(playerName, HolderBucketIndex.tryParseUuid(playerName));
            return res;
        }

        @Override public void removePlayerFromTeam(String playerName, PlayerTeam team) {
            super.removePlayerFromTeam(playerName, team);
            teamGen++;
            HolderBucketIndex b = byTeam.get(team);
            if (b != null) {
                b.remove(playerName, HolderBucketIndex.tryParseUuid(playerName));
                if (b.isEmpty()) byTeam.remove(team);
            }
        }

        @Override public void removePlayerTeam(PlayerTeam team) {
            teamGen++;
            byTeam.remove(team);
            super.removePlayerTeam(team);
        }

        @Override public ReadOnlyScoreInfo getPlayerScoreInfo(ScoreHolder holder, Objective objective) {
            if (activeSpillState != null) ScoreRuntimeOps.drainPendingSpills(this);
            getPlayerScoreInfoCalls++;
            TestTrackablePlayerScores ps = map.get(holder.getScoreboardName());
            return ps == null ? null : ps.scores.get(objective);
        }

        @Override public ScoreAccess getOrCreatePlayerScore(ScoreHolder holder, Objective objective, boolean forceWritable) {
            if (activeSpillState != null) ScoreRuntimeOps.drainPendingSpills(this);
            getOrCreateCalls++;
            String name = holder.getScoreboardName();
            TestTrackablePlayerScores ps = map.get(name);
            if (ps == null) {
                ps = new TestTrackablePlayerScores(this, name);
                map.put(name, ps);
                newHolderEpoch++;
            }
            TestTrackableScore sc = (TestTrackableScore) ps.scores.get(objective);
            if (sc == null) {
                sc = new TestTrackableScore();
                ps.scores.put(objective, sc);
                mcfjit$onScoreAdded(name, ps.parsedUuid, objective);
            }
            final TestTrackableScore score = sc;
            return new ScoreAccess() {
                @Override public int get() { return score.value(); }
                @Override public void set(int v) { score.value(v); }
                @Override public boolean locked() { return score.isLocked(); }
                @Override public void unlock() { score.setLocked(false); }
                @Override public void lock() { score.setLocked(true); }
                @Override public Component display() { return score.display(); }
                @Override public void display(Component c) { score.display(c); }
                @Override public void numberFormatOverride(net.minecraft.network.chat.numbers.NumberFormat f) {
                    score.numberFormat(f);
                }
            };
        }

        @Override public void resetSinglePlayerScore(ScoreHolder holder, Objective objective) {
            if (activeSpillState != null) ScoreRuntimeOps.drainPendingSpills(this);
            String name = holder.getScoreboardName();
            TestTrackablePlayerScores ps = map.get(name);
            if (ps == null) return;
            Score removed = ps.scores.remove(objective);
            if (removed != null) {
                if (removed instanceof TrackableScore ts) ts.mcfjit$markRemoved();
                mcfjit$onScoreRemoved(name, ps.parsedUuid, objective);
            }
            if (ps.scores.isEmpty()) {
                ps.mcfjit$markDetached();
                map.remove(name);
            }
        }

        @Override public void onObjectiveAdded(Objective objective) { objGen++; super.onObjectiveAdded(objective); }
        @Override public void onObjectiveRemoved(Objective objective) {
            objGen++;
            byObj.remove(objective);
            super.onObjectiveRemoved(objective);
        }

        @Override public long mcfjit$getGeneration() { return objGen; }
        @Override public boolean mcfjit$isTracked(Objective objective) { return false; }
        @Override public void mcfjit$markDirty() {}
        @Override public void mcfjit$notifyScoreChanged(ScoreHolder holder, Objective objective, Score score) {}
        @Override public Map<String, ?> mcfjit$getPlayerScoresMap() { return map; }
        @Override public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) { return map.get(holderName); }
        @Override public long mcfjit$getNewHolderEpoch() { return newHolderEpoch; }
        @Override public void mcfjit$bumpNewHolderEpoch() { newHolderEpoch++; }
        @Override public long mcfjit$getNonUuidScoreInsertEpoch() { return nonUuidInsertEpoch; }
        @Override public void mcfjit$bumpNonUuidScoreInsertEpoch() { nonUuidInsertEpoch++; }
        @Override public long mcfjit$getTeamGeneration() { return teamGen; }
        @Override public void mcfjit$bumpTeamGeneration() { teamGen++; }

        @Override public void mcfjit$onScoreAdded(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            if (b == null) {
                b = new HolderBucketIndex();
                byObj.put(objective, b);
            }
            if (b.add(holderName, parsedUuid) && parsedUuid == null) {
                nonUuidInsertEpoch++;
            }
        }

        @Override public void mcfjit$onScoreRemoved(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            if (b != null) {
                b.remove(holderName, parsedUuid);
                if (b.isEmpty()) byObj.remove(objective);
            }
        }

        @Override public HolderBucketIndex mcfjit$getObjectiveHolderIndex(Objective objective) {
            if (activeSpillState != null) ScoreRuntimeOps.drainPendingSpills(this);
            HolderBucketIndex b = byObj.get(objective);
            return b != null ? b : HolderBucketIndex.EMPTY;
        }

        @Override public HolderBucketIndex mcfjit$getTeamMemberIndex(PlayerTeam team) {
            if (team == null) return HolderBucketIndex.EMPTY;
            Collection<String> members = team.getPlayers();
            if (members.isEmpty()) return HolderBucketIndex.EMPTY;
            HolderBucketIndex b = byTeam.get(team);
            if (b != null && b.totalCount() == members.size()) return b;
            HolderBucketIndex rebuilt = new HolderBucketIndex();
            for (String m : members) rebuilt.add(m, HolderBucketIndex.tryParseUuid(m));
            byTeam.put(team, rebuilt);
            return rebuilt;
        }
    }

    private static final class TestLevel extends ServerLevel implements IndexedServerLevel {
        TestServer srv;
        ServerScoreboard sb;
        ServerLevelEntityIndex entityIndex;
        List<Entity> allEntities = new ArrayList<>();
        Map<UUID, Entity> byUuid = new HashMap<>();
        List<ServerPlayer> levelPlayers = new ArrayList<>();
        ResourceKey<Level> dim = Level.OVERWORLD;
        ServerChunkCache chunkCache;
        Map<BlockPos, BlockEntity> blockEntities = new HashMap<>();
        //? if >=1.21.6 {
        net.minecraft.server.waypoints.ServerWaypointManager waypoints;
        //? }

        TestLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public Iterable<Entity> getAllEntities() { return allEntities; }
        @Override public Entity getEntity(UUID uuid) { return byUuid.get(uuid); }
        @Override public List<ServerPlayer> players() { return levelPlayers; }
        @Override public ResourceKey<Level> dimension() { return dim; }
        @Override public ServerChunkCache getChunkSource() { return chunkCache; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public boolean hasChunk(int cx, int cz) { return true; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos); }
        @Override public RegistryAccess registryAccess() { return RegistryAccess.EMPTY; }
        //? if >=1.21.6 {
        @Override public net.minecraft.server.waypoints.ServerWaypointManager getWaypointManager() { return waypoints; }
        //? }
        @Override public String toString() { return "TestLevel"; }
    }

    private static final class TestStand extends ArmorStand implements CachedScoreEntity {
        Object cachedScores;
        long noScoreEpoch;
        PlayerTeam cachedTeam;
        long cachedTeamGen;
        boolean aliveFlag = true;
        ServerLevel owningLevel;

        TestStand() { super(null, null); }
        @Override public boolean isAlive() { return aliveFlag; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public Object mcfjit$getCachedScores() { return cachedScores; }
        @Override public void mcfjit$setCachedScores(Object c) { cachedScores = c; }
        @Override public long mcfjit$getNoScoreEpoch() { return noScoreEpoch; }
        @Override public void mcfjit$setNoScoreEpoch(long e) { noScoreEpoch = e; }
        @Override public PlayerTeam mcfjit$getCachedTeam() { return cachedTeam; }
        @Override public long mcfjit$getCachedTeamGen() { return cachedTeamGen; }
        @Override public void mcfjit$setCachedTeam(PlayerTeam t, long g) { cachedTeam = t; cachedTeamGen = g; }
    }

    private static final class TestMarker extends Marker {
        boolean aliveFlag = true;
        ServerLevel owningLevel;

        TestMarker() { super(null, null); }
        @Override public boolean isAlive() { return aliveFlag; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public void stopRiding() {}
        @Override public void setOnGround(boolean v) {}
        @Override public void setPos(double x, double y, double z) {
            setField(this, Entity.class, "position", new Vec3(x, y, z));
        }
    }

    private static final class CustomScoreNameStand extends ArmorStand implements CachedScoreEntity {
        String customName;
        PlayerTeam directTeam;
        boolean aliveFlag = true;
        ServerLevel owningLevel;
        Object cachedScores;
        long noScoreEpoch;
        PlayerTeam cachedTeam;
        long cachedTeamGen;

        CustomScoreNameStand() { super(null, null); }
        @Override public boolean isAlive() { return aliveFlag; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public String getScoreboardName() { return customName; }
        @Override public PlayerTeam getTeam() { return directTeam != null ? directTeam : super.getTeam(); }
        @Override public Object mcfjit$getCachedScores() { return cachedScores; }
        @Override public void mcfjit$setCachedScores(Object c) { cachedScores = c; }
        @Override public long mcfjit$getNoScoreEpoch() { return noScoreEpoch; }
        @Override public void mcfjit$setNoScoreEpoch(long e) { noScoreEpoch = e; }
        @Override public PlayerTeam mcfjit$getCachedTeam() { return cachedTeam; }
        @Override public long mcfjit$getCachedTeamGen() { return cachedTeamGen; }
        @Override public void mcfjit$setCachedTeam(PlayerTeam t, long g) { cachedTeam = t; cachedTeamGen = g; }
    }

    private static final class TestPlayer extends ServerPlayer {
        boolean aliveFlag = true;
        GameType gt = GameType.SURVIVAL;
        String username;
        ServerLevel owningLevel;
        Inventory stubInv;
        ItemStack stubMainHand = ItemStack.EMPTY;

        TestPlayer() { super(null, null, null, null); }
        @Override public boolean isAlive() { return aliveFlag; }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public String getScoreboardName() { return username; }
        @Override public Inventory getInventory() { return stubInv; }
        @Override public ItemStack getMainHandItem() { return stubMainHand != null ? stubMainHand : ItemStack.EMPTY; }
        //? if >=1.21.5 {
        @Override public GameType gameMode() { return gt; }
        //? }
    }

    private static final class TestDisplay extends Display implements InvokerDisplay {
        int delay = 5;
        int setDelayCalls;
        int lastDelaySet = -1;

        TestDisplay() { super(null, null); }
        //? if >=1.20.5 {
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        //? } else {
        //@Override protected void defineSynchedData() {}
        //? }
        @Override protected void updateRenderSubState(boolean b, float f) {}
        @Override public Brightness mcfjit$getBrightnessOverride() { return null; }
        @Override public void mcfjit$setBrightnessOverride(Brightness b) {}
        @Override public int mcfjit$getTransformationInterpolationDuration() { return 1; }
        @Override public void mcfjit$setTransformationInterpolationDuration(int v) {}
        @Override public int mcfjit$getTransformationInterpolationDelay() { return delay; }
        @Override public void mcfjit$setTransformationInterpolationDelay(int v) {
            delay = v;
            setDelayCalls++;
            lastDelaySet = v;
        }
        @Override public float mcfjit$getViewRange() { return 1.0f; }
        @Override public void mcfjit$setViewRange(float v) {}
        @Override public void mcfjit$setTransformation(com.mojang.math.Transformation t) {}
        @Override public int mcfjit$getPosRotInterpolationDuration() { return 0; }
        @Override public void mcfjit$setPosRotInterpolationDuration(int d) {}
        @Override public float mcfjit$getShadowRadius() { return 0.0f; }
        @Override public void mcfjit$setShadowRadius(float r) {}
        @Override public float mcfjit$getShadowStrength() { return 1.0f; }
        @Override public void mcfjit$setShadowStrength(float s) {}
        @Override public float mcfjit$getWidth() { return 0.0f; }
        @Override public void mcfjit$setWidth(float w) {}
        @Override public float mcfjit$getHeight() { return 0.0f; }
        @Override public void mcfjit$setHeight(float h) {}
        @Override public int mcfjit$getGlowColorOverride() { return -1; }
        @Override public void mcfjit$setGlowColorOverride(int c) {}
        @Override public Display.BillboardConstraints mcfjit$getBillboardConstraints() { return Display.BillboardConstraints.FIXED; }
        @Override public void mcfjit$setBillboardConstraints(Display.BillboardConstraints c) {}
    }

    private static final class TestItemDisplay extends Display.ItemDisplay {
        ItemStack shown = ItemStack.EMPTY;
        TestItemDisplay() { super(null, null); }
        @Override public net.minecraft.world.entity.SlotAccess getSlot(int slot) {
            if (slot != 0) return null;
            return new net.minecraft.world.entity.SlotAccess() {
                @Override public ItemStack get() { return shown; }
                @Override public boolean set(ItemStack s) { shown = s; return true; }
            };
        }
    }

    private static final class TestLivingMob extends Mob {
        boolean teleportCalled;
        ServerLevel owningLevel;

        TestLivingMob() { super(null, null); }
        @Override public ServerLevel level() { return owningLevel; }
        @Override public boolean isAlive() { return true; }
        @Override public boolean isFallFlying() { return false; }
        @Override public void setOnGround(boolean v) {}
        @Override public void stopRiding() {}
        @Override public void setPos(double x, double y, double z) {
            setField(this, Entity.class, "position", new Vec3(x, y, z));
        }
        //? if >=1.21.2 {
        @Override
        public Entity teleport(net.minecraft.world.level.portal.TeleportTransition transition) {
            teleportCalled = true;
            Vec3 pos = transition.position();
            setPos(pos.x, pos.y, pos.z);
            setOldPosAndRot();
            return this;
        }
        //? } else {
        //@Override
        //public boolean teleportTo(ServerLevel level, double x, double y, double z,
        //                          Set<net.minecraft.world.entity.RelativeMovement> rel, float yaw, float pitch) {
        //    teleportCalled = true;
        //    setPos(x, y, z);
        //    setOldPosAndRot();
        //    return true;
        //}
        //? }
    }

    private static final class TestChunkCache extends ServerChunkCache {
        Map<BlockPos, BlockState> blocks = new HashMap<>();
        Map<Long, LevelChunk> chunks = new HashMap<>();
        TestChunkCache() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null, null);
            //? }
        }
        @Override public LevelChunk getChunkNow(int cx, int cz) {
            return chunks.computeIfAbsent(ChunkPos.asLong(cx, cz), k -> {
                TestChunk ch = alloc(TestChunk.class);
                ch.sections = new LevelChunkSection[8];
                for (int sy = 0; sy < 8; sy++) {
                    TestSection sec = alloc(TestSection.class);
                    sec.baseX = cx << 4;
                    sec.baseY = sy << 4;
                    sec.baseZ = cz << 4;
                    sec.blocks = blocks;
                    ch.sections[sy] = sec;
                }
                return ch;
            });
        }
    }

    private static final class TestChunk extends LevelChunk {
        LevelChunkSection[] sections;
        TestChunk() { super(null, null); }
        @Override public int getSectionIndex(int y) { return y >> 4; }
        @Override public LevelChunkSection[] getSections() { return sections; }
        @Override public FullChunkStatus getFullStatus() { return FullChunkStatus.FULL; }
    }

    private static final class TestSection extends LevelChunkSection {
        int baseX, baseY, baseZ;
        Map<BlockPos, BlockState> blocks;
        TestSection() { super(null, null); }
        @Override public boolean hasOnlyAir() { return false; }
        @Override public BlockState getBlockState(int lx, int ly, int lz) {
            return blocks.getOrDefault(new BlockPos(baseX + lx, baseY + ly, baseZ + lz), Blocks.AIR.defaultBlockState());
        }
    }

    private static final class StubBlockEntity extends BlockEntity {
        StubBlockEntity() { super(null, null, null); }
    }

    private static final class StubPlainFn implements CommandFunction<CommandSourceStack> {
        //? if >=1.21.11 {
        final net.minecraft.resources.Identifier fnId;
        StubPlainFn(net.minecraft.resources.Identifier id) { this.fnId = id; }
        @Override public net.minecraft.resources.Identifier id() { return fnId; }
        //? } else {
        //final net.minecraft.resources.ResourceLocation fnId;
        //StubPlainFn(net.minecraft.resources.ResourceLocation id) { this.fnId = id; }
        //@Override public net.minecraft.resources.ResourceLocation id() { return fnId; }
        //? }
        //? if >=1.20.5 {
        @Override public InstantiatedFunction<CommandSourceStack> instantiate(
                CompoundTag args, CommandDispatcher<CommandSourceStack> disp) {
            return null;
        }
        //? } else {
        //@Override public InstantiatedFunction<CommandSourceStack> instantiate(
        //        CompoundTag args, CommandDispatcher<CommandSourceStack> disp, CommandSourceStack source) {
        //    return null;
        //}
        //? }
    }

    private static final class StubFnLib extends ServerFunctionLibrary {
        //? if >=1.21.11 {
        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> functions = new HashMap<>();
        Map<net.minecraft.resources.Identifier, List<CommandFunction<CommandSourceStack>>> tags = new HashMap<>();
        StubFnLib() { super(null, null); }
        @Override public Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> getFunctions() { return functions; }
        @Override public Optional<CommandFunction<CommandSourceStack>> getFunction(net.minecraft.resources.Identifier id) { return Optional.ofNullable(functions.get(id)); }
        @Override public List<CommandFunction<CommandSourceStack>> getTag(net.minecraft.resources.Identifier id) { return tags.getOrDefault(id, List.of()); }
        //? } else {
        //Map<net.minecraft.resources.ResourceLocation, CommandFunction<CommandSourceStack>> functions = new HashMap<>();
        //Map<net.minecraft.resources.ResourceLocation, List<CommandFunction<CommandSourceStack>>> tags = new HashMap<>();
        //StubFnLib() { super(0, null); }
        //@Override public Map<net.minecraft.resources.ResourceLocation, CommandFunction<CommandSourceStack>> getFunctions() { return functions; }
        //@Override public Optional<CommandFunction<CommandSourceStack>> getFunction(net.minecraft.resources.ResourceLocation id) { return Optional.ofNullable(functions.get(id)); }
        //@Override public List<CommandFunction<CommandSourceStack>> getTag(net.minecraft.resources.ResourceLocation id) { return tags.getOrDefault(id, List.of()); }
        //? }
    }

    private record TestEnv(TestServer server, TestLevel level, FullTestScoreboard sb,
                           ServerLevelEntityIndex idx, CommandSourceStack source) {}

    private TestEnv newEnv() {
        TestServer srv = alloc(TestServer.class);
        serversToClean.add(srv);
        FullTestScoreboard sb = new FullTestScoreboard(srv);
        srv.sb = sb;

        InMemoryStorage storage = alloc(InMemoryStorage.class);
        storage.data = new HashMap<>();
        srv.storage = storage;

        TestLevel level = alloc(TestLevel.class);
        level.srv = srv;
        level.sb = sb;
        level.dim = Level.OVERWORLD;
        level.allEntities = new ArrayList<>();
        level.byUuid = new HashMap<>();
        level.levelPlayers = new ArrayList<>();
        level.blockEntities = new HashMap<>();
        level.entityIndex = new ServerLevelEntityIndex();
        //? if >=1.21.6 {
        level.waypoints = new net.minecraft.server.waypoints.ServerWaypointManager();
        //? }
        srv.allLevels = new ArrayList<>(List.of(level));

        StubPlayerList pl = alloc(StubPlayerList.class);
        pl.online = level.levelPlayers;
        setField(pl, net.minecraft.server.players.PlayerList.class, "players", level.levelPlayers);
        srv.pl = pl;

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        StubCommands cmds = alloc(StubCommands.class);
        cmds.disp = disp;
        srv.cmds = cmds;

        //? if >=1.21.11 {
        CommandSourceStack source = new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                LevelBasedPermissionSet.GAMEMASTER, "Server", Component.literal("Server"), srv, null);
        //? } else {
        //CommandSourceStack source = new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
        //        2, "Server", Component.literal("Server"), srv, null);
        //? }
        StubFnManager fns = alloc(StubFnManager.class);
        fns.loopSender = source;
        srv.fns = fns;

        setField(srv, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));
        return new TestEnv(srv, level, sb, level.entityIndex, source);
    }

    private TestStand addStand(TestEnv env, UUID uuid, double x, double y, double z, String... tags) {
        TestStand e = alloc(TestStand.class);
        e.aliveFlag = true;
        e.owningLevel = env.level;
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "type", EntityType.ARMOR_STAND);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        setField(e, Entity.class, "level", env.level);
        env.level.allEntities.add(e);
        env.level.byUuid.put(uuid, e);
        env.idx.onEntityAdded(e);
        return e;
    }

    private TestMarker addMarker(TestEnv env, UUID uuid, double x, double y, double z, String... tags) {
        TestMarker e = alloc(TestMarker.class);
        e.aliveFlag = true;
        e.owningLevel = env.level;
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "type", EntityType.MARKER);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        setField(e, Entity.class, "level", env.level);
        env.level.allEntities.add(e);
        env.level.byUuid.put(uuid, e);
        env.idx.onEntityAdded(e);
        return e;
    }

    private CustomScoreNameStand addCustomNameStand(
            TestEnv env, UUID uuid, String customScoreName, double x, double y, double z
    ) {
        CustomScoreNameStand e = alloc(CustomScoreNameStand.class);
        e.aliveFlag = true;
        e.owningLevel = env.level;
        e.customName = customScoreName;
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "type", EntityType.ARMOR_STAND);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "tags", new LinkedHashSet<String>());
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        setField(e, Entity.class, "level", env.level);
        env.level.allEntities.add(e);
        env.level.byUuid.put(uuid, e);
        env.idx.onEntityAdded(e);
        return e;
    }

    private TestPlayer addPlayer(TestEnv env, String name, UUID uuid, double x, double y, double z,
                                 int xpLevel, boolean alive) {
        TestPlayer p = alloc(TestPlayer.class);
        p.username = name;
        p.gt = GameType.SURVIVAL;
        p.aliveFlag = alive;
        p.owningLevel = env.level;
        p.experienceLevel = xpLevel;
        setField(p, Entity.class, "id", nextEntityId++);
        setField(p, Entity.class, "type", EntityType.PLAYER);
        setField(p, net.minecraft.world.entity.player.Player.class, "gameProfile",
                new com.mojang.authlib.GameProfile(uuid, name));
        setField(p, Entity.class, "uuid", uuid);
        setField(p, Entity.class, "stringUUID", uuid.toString());
        setField(p, Entity.class, "tags", new LinkedHashSet<String>());
        setField(p, Entity.class, "position", new Vec3(x, y, z));
        setField(p, Entity.class, "level", env.level);
        //? if <1.21.5 {
        //net.minecraft.server.level.ServerPlayerGameMode gm = alloc(net.minecraft.server.level.ServerPlayerGameMode.class);
        //setField(gm, net.minecraft.server.level.ServerPlayerGameMode.class, "gameModeForPlayer", GameType.SURVIVAL);
        //setField(p, ServerPlayer.class, "gameMode", gm);
        //? }
        env.level.allEntities.add(p);
        env.level.byUuid.put(uuid, p);
        env.level.levelPlayers.add(p);
        env.idx.onEntityAdded(p);
        return p;
    }

    // =========================================================================
    // 1. B-P0-1: evalFunctionPredicate Shadow Spill Unwind
    // =========================================================================

    @SuppressWarnings("unused")
    private static void spillAndThrowFn(
            ShadowSpillMeta meta,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int flags
    ) {
        int base = ScoreRuntimeOps.beginShadowSpill(state, level, meta, 1L, 1L);
        state.spillVals[base] = 999;
        throw new IllegalStateException("simulated mid-predicate failure");
    }

    @Test
    void bP0_1_evalFunctionPredicateDrainsLeakedShadowSpillsOnExceptionUnwind() throws Exception {
        TestEnv env = newEnv();
        Objective pts = env.sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        ScoreSlot slot = ScoreSlot.dummyNamed("#spilled", "pts");
        ShadowSpillMeta meta = ShadowSpillMeta.create(
                List.of(new PromotedSlot(0, slot, "#spilled", "pts")), 1L, 1L);

        ResourceId fnId = ResourceId.of("p050", "pred_spill_throw");
        ServerJitManager mgr = ServerJitManager.getOrCreate(env.server);
        StubFnLib lib = alloc(StubFnLib.class);
        lib.functions = Map.of(McIds.toMcId(fnId), new StubPlainFn(McIds.toMcId(fnId)));
        lib.tags = Map.of();
        mgr.onReload(lib);

        MethodHandle raw = MethodHandles.lookup().findStatic(
                Pre050FabricFixesTest.class, "spillAndThrowFn",
                MethodType.methodType(void.class, ShadowSpillMeta.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class, float.class, float.class, int.class));
        MethodHandle bound = raw.bindTo(meta);

        // Install throwing target directly into TieredCallSiteRuntime's call site for fnId
        com.mcfjit.runtime.TieredCallSiteRuntime<?, ?> rt =
                (com.mcfjit.runtime.TieredCallSiteRuntime<?, ?>) getField(mgr, ServerJitManager.class, "runtime");
        rt.resolveDirectCallSite(fnId).setTarget(bound);

        JitExecState st = new JitExecState();
        st.remainingQuota = 100;
        assertEquals(0, st.spillDepth);

        boolean ok = mgr.evalFunctionPredicate(
                new Callee.Direct(fnId), st, env.level, null, 0, 64, 0, 0f, 0f, 0);
        assertFalse(ok);
        assertEquals(0, st.spillDepth, "B-P0-1: evalFunctionPredicate MUST drain leaked shadow spills on unwind");
        assertNull(env.sb.mcfjit$getActiveSpillState(), "B-P0-1: activeSpillState MUST be detached on unwind");
        ReadOnlyScoreInfo info = env.sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#spilled"), pts);
        assertNotNull(info);
        assertEquals(999, info.value(), "B-P0-1: dirty shadow spill value MUST be flushed to scoreboard");
    }

    // =========================================================================
    // 2. B-P0-2 & P2-3 & P3: MixinScoreboard / MixinPlayerScores targets & drain
    // =========================================================================

    @Test
    void bP0_2_and_p2_3_mixinScoreboardAndPlayerScoresTargetsExistAndDrain() throws Exception {
        // B-P0-2: Real Scoreboard targets exist with exact descriptors on every MC 1.21.x version
        assertNotNull(Scoreboard.class.getDeclaredMethod("addObjective",
                String.class, ObjectiveCriteria.class, Component.class,
                ObjectiveCriteria.RenderType.class, boolean.class,
                net.minecraft.network.chat.numbers.NumberFormat.class));
        //? if >=1.21.5 {
        assertNotNull(Scoreboard.class.getDeclaredMethod("packPlayerScores"));
        assertNotNull(MixinScoreboard.class.getDeclaredMethod(
                "mcfjit$beforePackPlayerScores",
                org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class));
        //? } else if >=1.20.5 {
        //assertNotNull(Scoreboard.class.getDeclaredMethod("savePlayerScores",
        //        net.minecraft.core.HolderLookup.Provider.class));
        //assertNotNull(MixinScoreboard.class.getDeclaredMethod(
        //        "mcfjit$beforeSavePlayerScores",
        //        net.minecraft.core.HolderLookup.Provider.class,
        //        org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class));
        //? } else {
        //assertNotNull(Scoreboard.class.getDeclaredMethod("savePlayerScores"));
        //assertNotNull(MixinScoreboard.class.getDeclaredMethod(
        //        "mcfjit$beforeSavePlayerScores",
        //        org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class));
        //? }
        assertNotNull(MixinScoreboard.class.getDeclaredMethod(
                "mcfjit$beforeAddObjective",
                String.class, ObjectiveCriteria.class, Component.class,
                ObjectiveCriteria.RenderType.class, boolean.class,
                net.minecraft.network.chat.numbers.NumberFormat.class,
                org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class));

        // P2-3: MixinPlayerScores snapshots pre-size before getOrCreate so updates don't re-notify onScoreAdded
        boolean foundBefore = false;
        boolean foundAfter = false;
        for (Method m : MixinPlayerScores.class.getDeclaredMethods()) {
            if ("mcfjit$beforeGetOrCreate".equals(m.getName())) foundBefore = true;
            if ("mcfjit$afterGetOrCreate".equals(m.getName())) foundAfter = true;
        }
        assertTrue(foundBefore, "P2-3: MixinPlayerScores MUST have mcfjit$beforeGetOrCreate");
        assertTrue(foundAfter, "P2-3: MixinPlayerScores MUST have mcfjit$afterGetOrCreate");

        // P3 defense-in-depth: mcfjit$getObjectiveHolderIndex drains active spills before returning bucket
        TestEnv env = newEnv();
        Objective pts = env.sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        JitExecState st = new JitExecState();
        ScoreSlot lazySlot = ScoreSlot.dummyNamed("#lazy", "pts");
        ShadowSpillMeta meta = ShadowSpillMeta.create(
                List.of(new PromotedSlot(0, lazySlot, "#lazy", "pts")), 1L, 1L);
        int base = ScoreRuntimeOps.beginShadowSpill(st, env.level, meta, 1L, 1L);
        st.spillVals[base] = 42;
        assertSame(st, env.sb.mcfjit$getActiveSpillState());
        HolderBucketIndex bucket = env.sb.mcfjit$getObjectiveHolderIndex(pts);
        assertNull(env.sb.mcfjit$getActiveSpillState());
        assertTrue(bucket.containsNonUuid("#lazy"));
    }

    // =========================================================================
    // 3. B-P0-3: tryExecuteWholeFunctionTier4 Mid-Exec Exception Isolation
    // =========================================================================

    @Test
    void bP0_3_tryExecuteWholeFunctionTier4IsolatesMidExecExceptionAndDrainsSpills() throws Exception {
        TestEnv env = newEnv();
        Objective pts = env.sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        ScoreSlot t4Slot = ScoreSlot.dummyNamed("#t4err", "pts");
        ShadowSpillMeta meta = ShadowSpillMeta.create(
                List.of(new PromotedSlot(0, t4Slot, "#t4err", "pts")), 1L, 1L);

        CommandDispatcher<CommandSourceStack> disp = env.server.getCommands().getDispatcher();
        disp.register(Commands.literal("t4boom")
                .then(Commands.argument("x", IntegerArgumentType.integer()).executes(c -> 1)));

        ServerJitManager mgr = ServerJitManager.getOrCreate(env.server);
        ResourceId fnId = ResourceId.of("p050", "t4_mid_throw");

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                disp, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        IrPhase2Compiler throwingCompiler = new IrPhase2Compiler() {
            @Override
            public MethodHandle compile(IrFunction irFunction) {
                return null;
            }

            @Override
            public <S> FusedMacroInvoker<S> compileFused(
                    List<FusedMacroGuardCompiler.LineSpec> lines,
                    IrFunction irFunction,
                    com.mcfjit.frontend.McArgUnpacker unpacker,
                    int maxRedirectDepth,
                    boolean writeBackLastResultToState
            ) {
                return (src, permKey, args, gs, execState, level, executor, x, y, z, yaw, pitch, flags) -> {
                    JitExecState js = (JitExecState) execState;
                    int base = ScoreRuntimeOps.beginShadowSpill(js, (ServerLevel) level, meta, 1L, 1L);
                    js.spillVals[base] = 777;
                    throw new RuntimeException("simulated mid-exec Tier-4 throw");
                };
            }
        };
        Tier4FusedMacroFunction<CommandSourceStack> throwingT4 = new Tier4FusedMacroFunction<>(
                fnId, engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                        StringTemplateParser.parse("t4boom $(x)"), "t4boom $(x)", 1)),
                List.of("x"),
                com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions.DEFAULT,
                throwingCompiler);
        assertTrue(throwingT4.observeAndLearnFromRawArgs(env.source, new Object[]{1}));
        assertTrue(throwingT4.observeAndLearnFromRawArgs(env.source, new Object[]{2}));
        assertTrue(throwingT4.stats().compiledShapes() >= 1);

        Method m = ServerJitManager.class.getDeclaredMethod(
                "tryExecuteWholeFunctionTier4",
                ResourceId.class, Tier4FusedMacroFunction.class, Object[].class,
                JitExecState.class, ServerLevel.class, Entity.class,
                double.class, double.class, double.class, float.class, float.class, int.class,
                CommandSourceStack.class);
        m.setAccessible(true);

        JitExecState st = new JitExecState();
        st.baseSource = env.source;
        Object outcome = m.invoke(mgr, fnId, throwingT4, new Object[]{3},
                st, env.level, null, 0.0, 64.0, 0.0, 0f, 0f, 0, env.source);

        assertEquals(ExecOutcome.MID_EXEC_FAILED, outcome,
                "B-P0-3: Mid-exec exception in Tier-4 macro MUST isolate to MID_EXEC_FAILED (never unwind caller!)");
        assertEquals(0, st.spillDepth, "B-P0-3: Leaked shadow spill MUST be drained on Tier-4 exception");
        assertNull(env.sb.mcfjit$getActiveSpillState());
        assertEquals(777, env.sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#t4err"), pts).value());
    }

    // =========================================================================
    // 4. C-P0-1: CommandDispatchRuntimeOps.tryExecutePolymorphicMacro Epoch
    // =========================================================================

    @Test
    void cP0_1_polymorphicMacroSlotInvalidatesOnScoreboardCacheEpochNotJustReloadEpoch() throws Exception {
        TestEnv env = newEnv();
        env.sb.addObjective("dyn_obj", ObjectiveCriteria.DUMMY, Component.literal("dyn_obj"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        CommandDispatcher<CommandSourceStack> disp = env.server.getCommands().getDispatcher();
        disp.register(Commands.literal("scoreboard")
                .then(Commands.literal("players")
                        .then(Commands.literal("add")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(c -> 1)))))));

        ServerJitManager mgr = ServerJitManager.getOrCreate(env.server);
        ServerRuntimeCaches caches = mgr.caches();
        JitExecState st = new JitExecState();
        st.baseSource = env.source;
        st.remainingQuota = 1000;

        String rawTpl = "scoreboard players add #p dyn_obj $(v)";
        Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(
                new MacroTemplateSlot(rawTpl, List.of("v")));

        Method tryPoly = CommandDispatchRuntimeOps.class.getDeclaredMethod(
                "tryExecutePolymorphicMacro",
                JitExecState.class, ServerLevel.class, linked.getClass(),
                String.class, Object[].class, List.class);
        tryPoly.setAccessible(true);

        // Discovery + populate linked.tier4Line & linked.tier4Epoch
        tryPoly.invoke(null, st, env.level, linked, rawTpl, new Object[]{1}, List.of("v"));
        Object firstLine = getField(linked, linked.getClass(), "tier4Line");
        long firstEpoch = (long) getField(linked, linked.getClass(), "tier4Epoch");
        assertNotNull(firstLine, "linked.tier4Line must be populated");
        assertEquals(caches.cacheEpoch.get(), firstEpoch,
                "C-P0-1: linked.tier4Epoch MUST be keyed on caches.cacheEpoch");

        long reloadBefore = caches.reloadEpoch.get();
        mgr.onScoreboardObjectiveAssumptionChanged("dyn_obj");
        assertEquals(reloadBefore, caches.reloadEpoch.get(),
                "onScoreboardObjectiveAssumptionChanged must NOT bump reloadEpoch");
        assertTrue(caches.cacheEpoch.get() > firstEpoch,
                "onScoreboardObjectiveAssumptionChanged MUST bump cacheEpoch");

        // Second invocation MUST observe stale cacheEpoch and rebuild linked.tier4Line!
        tryPoly.invoke(null, st, env.level, linked, rawTpl, new Object[]{2}, List.of("v"));
        Object refreshedLine = getField(linked, linked.getClass(), "tier4Line");
        long refreshedEpoch = (long) getField(linked, linked.getClass(), "tier4Epoch");
        assertNotNull(refreshedLine);
        assertNotSame(firstLine, refreshedLine,
                "C-P0-1: Stale LinkedMacroSlot MUST be refreshed after scoreboard objective assumption change!");
        assertEquals(caches.cacheEpoch.get(), refreshedEpoch);
    }

    // =========================================================================
    // 5. C-P0-2: DISPLAY_START_INTERPOLATION Unconditional Write
    // =========================================================================

    @Test
    void cP0_2_displayStartInterpolationWritesUnconditionallyEvenWhenValueEqualsCurrent() {
        TestDisplay disp = alloc(TestDisplay.class);
        disp.delay = 5;
        boolean changed = EntityRuntimeOps.writeEntityLocalFieldInt(
                disp, EntityFieldId.DISPLAY_START_INTERPOLATION.ordinal(), 5);
        assertTrue(changed, "C-P0-2: DISPLAY_START_INTERPOLATION must unconditionally return true");
        assertEquals(1, disp.setDelayCalls, "C-P0-2: must unconditionally invoke setTransformationInterpolationDelay");
        assertEquals(5, disp.lastDelaySet);
    }

    // =========================================================================
    // 6. D-P0-1: HolderBucketIndex.tryParseUuid Lowercase-Only Hex
    // =========================================================================

    @Test
    void dP0_1_holderBucketIndexTryParseUuidAcceptsLowercaseOnly() {
        UUID u = UUID.fromString("01234567-89ab-cdef-0123-456789abcdef");
        assertEquals(u, HolderBucketIndex.tryParseUuid("01234567-89ab-cdef-0123-456789abcdef"));
        assertNull(HolderBucketIndex.tryParseUuid("01234567-89AB-cdef-0123-456789abcdef"),
                "D-P0-1: Uppercase hex UUID MUST return null (does not match Entity.getStringUUID())");
        assertNull(HolderBucketIndex.tryParseUuid("01234567-89ab-CDEF-0123-456789abcdef"));
        assertNull(HolderBucketIndex.tryParseUuid("not-a-uuid"));
        assertNull(HolderBucketIndex.tryParseUuid(""));
        assertNull(HolderBucketIndex.tryParseUuid(null));
    }

    // =========================================================================
    // 7. D-P0-2 & P2-5: HolderBucketIndex Dedup, requiresAlive, Player Prefilter
    // =========================================================================

    @Test
    void dP0_2_and_p2_5_holderBucketDrivingDedupsRespectsRequiresAliveAndPrefiltersPlayers() {
        TestEnv env = newEnv();
        Objective obj = env.sb.addObjective("s", ObjectiveCriteria.DUMMY, Component.literal("s"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        PlayerTeam red = env.sb.addPlayerTeam("red");

        UUID pAliveUuid = UUID.fromString("00000000-0000-0000-0000-000000000001");
        UUID pDeadUuid = UUID.fromString("00000000-0000-0000-0000-000000000002");
        UUID pOtherUuid = UUID.fromString("00000000-0000-0000-0000-000000000003");
        UUID customUuid = UUID.fromString("00000000-0000-0000-0000-000000000004");
        UUID standUuid = UUID.fromString("00000000-0000-0000-0000-000000000005");

        // Create a player whose scoreboardName is "Alice" AND put BOTH Alice and pAliveUuid in scoreboard
        // to aggressively test deduplication between uuids pass and nonUuid player pass!
        TestPlayer pAlive = addPlayer(env, "Alice", pAliveUuid, 0, 64, 0, 10, true);
        TestPlayer pDead = addPlayer(env, "BobDead", pDeadUuid, 0, 64, 0, 10, false);
        TestPlayer pUnrelated = addPlayer(env, "CharlieNoScore", pOtherUuid, 0, 64, 0, 10, true);
        CustomScoreNameStand custom = addCustomNameStand(env, customUuid, "boss_custom", 0, 64, 0);
        custom.directTeam = red;
        TestStand stand = addStand(env, standUuid, 0, 64, 0);

        // Give scores to Alice, pAliveUuid (fake holder colliding with Alice's UUID!), BobDead, boss_custom, customUuid, stand
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("Alice"), obj).set(5);
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(pAliveUuid.toString()), obj).set(5);
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("BobDead"), obj).set(5);
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("boss_custom"), obj).set(5);
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly(customUuid.toString()), obj).set(5);
        env.sb.getOrCreatePlayerScore(stand, obj).set(5);

        // Add to team red too (including colliding UUIDs!)
        env.sb.addPlayerToTeam("Alice", red);
        env.sb.addPlayerToTeam(pAliveUuid.toString(), red);
        env.sb.addPlayerToTeam("BobDead", red);
        env.sb.addPlayerToTeam("boss_custom", red);
        env.sb.addPlayerToTeam(customUuid.toString(), red);
        env.sb.addPlayerToTeam(standUuid.toString(), red);

        // Also add 50 unrelated stands so HolderBucketIndex driving is definitely preferred over full scan
        for (int i = 0; i < 50; i++) {
            addStand(env, new UUID(99L, i), 10, 64, 0);
        }

        // 1. [scores={s=5}] collect / count / single (@e: requiresAlive=false -> includes alive + dead? Wait: @e requiresAlive=true in MC!)
        // Check @e[scores={s=5}] (requiresAlive=true: pDead MUST be excluded!)
        SelectorPlan scorePlan = SelectorPlan.parse("@e[scores={s=5}]");
        List<Entity> scoreRes = SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, scorePlan, true);
        assertEquals(3, scoreRes.size(), "D-P0-2: Must return Alice, custom, stand with ZERO duplicates and excluding dead BobDead");
        assertEquals(Set.of(pAlive, custom, stand), new HashSet<>(scoreRes));
        assertEquals(3, SelectorRuntimeOps.countEntities(env.level, null, 0, 64, 0, scorePlan));
        assertNotNull(SelectorRuntimeOps.selectSingleEntity(env.level, null, 0, 64, 0, scorePlan));

        // 2. [team=red] collect / count / single
        SelectorPlan teamPlan = SelectorPlan.parse("@e[team=red]");
        List<Entity> teamRes = SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, teamPlan, true);
        assertEquals(3, teamRes.size(), "D-P0-2: Team bucket MUST deduplicate Alice & customName and exclude dead BobDead");
        assertEquals(Set.of(pAlive, custom, stand), new HashSet<>(teamRes));
        assertEquals(3, SelectorRuntimeOps.countEntities(env.level, null, 0, 64, 0, teamPlan));

        // 3. P2-5: Verify unrelated player CharlieNoScore is pre-filtered BEFORE getPlayerScoreInfo
        // Add 20 unrelated players
        for (int i = 0; i < 20; i++) {
            addPlayer(env, "ExtraPlayer" + i, new UUID(500L, i), 0, 64, 0, 1, true);
        }
        env.sb.getPlayerScoreInfoCalls = 0;
        List<Entity> filtered = SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, scorePlan, true);
        assertEquals(3, filtered.size());
        assertFalse(filtered.contains(pUnrelated));
        assertEquals(0, env.sb.getPlayerScoreInfoCalls,
                "P2-5 & P2-4: Pre-filtered players + TrackablePlayerScores drained path should make 0 slow getPlayerScoreInfo calls");
    }

    // =========================================================================
    // 8. D-P1-1: type=#tag Multi-Bucket Preserves Tracking Order
    // =========================================================================

    @Test
    void dP1_1_typeTagMultiBucketPreservesTrackingOrderForCollectAndSingle() throws Exception {
        TestEnv env = newEnv();
        TagKey<EntityType<?>> mixedTag = TagKey.create(Registries.ENTITY_TYPE,
                McIds.fromNamespaceAndPath("p050test", "mixed_types"));
        Holder.Reference<EntityType<?>> standHolder = BuiltInRegistries.ENTITY_TYPE.wrapAsHolder(EntityType.ARMOR_STAND) instanceof Holder.Reference<EntityType<?>> r ? r : null;
        Holder.Reference<EntityType<?>> markerHolder = BuiltInRegistries.ENTITY_TYPE.wrapAsHolder(EntityType.MARKER) instanceof Holder.Reference<EntityType<?>> r ? r : null;
        assertNotNull(standHolder);
        assertNotNull(markerHolder);

        List<TagKey<EntityType<?>>> prevStandTags = standHolder.tags().toList();
        List<TagKey<EntityType<?>>> prevMarkerTags = markerHolder.tags().toList();
        Method bindTags = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
        bindTags.setAccessible(true);

        try {
            List<TagKey<EntityType<?>>> standWithTag = new ArrayList<>(prevStandTags);
            standWithTag.add(mixedTag);
            List<TagKey<EntityType<?>>> markerWithTag = new ArrayList<>(prevMarkerTags);
            markerWithTag.add(mixedTag);
            bindTags.invoke(standHolder, standWithTag);
            bindTags.invoke(markerHolder, markerWithTag);

            // Interleave ARMOR_STAND and MARKER in tracking order: M0, A1, M2, A3
            TestMarker m0 = addMarker(env, new UUID(1L, 0L), 0, 64, 0);
            TestStand a1 = addStand(env, new UUID(1L, 1L), 0, 64, 0);
            TestMarker m2 = addMarker(env, new UUID(1L, 2L), 0, 64, 0);
            TestStand a3 = addStand(env, new UUID(1L, 3L), 0, 64, 0);

            SelectorPlan collectPlan = SelectorPlan.parse("@e[type=#p050test:mixed_types,sort=arbitrary]");
            SelectorRuntimeOps.CompiledSelector csCollect = SelectorRuntimeOps.compileSelector(collectPlan);
            // Set primaryTypeTagMembers with ARMOR_STAND before MARKER so naive concatenation would yield [A1, A3, M0, M2]!
            setField(csCollect, SelectorRuntimeOps.CompiledSelector.class, "primaryTypeTagMembers",
                    new EntityType<?>[]{EntityType.ARMOR_STAND, EntityType.MARKER});

            List<Entity> out = SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, csCollect, true);
            assertEquals(List.of(m0, a1, m2, a3), out,
                    "D-P1-1: Multi-bucket type=#tag collect MUST k-way merge in exact trackingOrder!");

            SelectorPlan singlePlan = SelectorPlan.parse("@e[type=#p050test:mixed_types,sort=arbitrary,limit=1]");
            SelectorRuntimeOps.CompiledSelector csSingle = SelectorRuntimeOps.compileSelector(singlePlan);
            setField(csSingle, SelectorRuntimeOps.CompiledSelector.class, "primaryTypeTagMembers",
                    new EntityType<?>[]{EntityType.ARMOR_STAND, EntityType.MARKER});

            Entity single = SelectorRuntimeOps.selectSingleEntity(env.level, null, 0, 64, 0, csSingle);
            assertSame(m0, single,
                    "D-P1-1: Multi-bucket type=#tag selectSingle MUST return minimum trackingOrder entity (m0, not a1)!");
        } finally {
            bindTags.invoke(standHolder, prevStandTags);
            bindTags.invoke(markerHolder, prevMarkerTags);
        }
    }

    // =========================================================================
    // 9. D-P1-2: sort=nearest / furthest Tracking-Order Tie-Breaking
    // =========================================================================

    @Test
    void dP1_2_nearestAndFurthestBreakDistanceTiesByTrackingOrderIncludingZeroDistance() throws Exception {
        TestEnv env = newEnv();
        Objective obj = env.sb.addObjective("tie", ObjectiveCriteria.DUMMY, Component.literal("tie"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        // Register 3 stands at IDENTICAL distance 0.0 (origin 0,64,0) in tracking order: s0 < s1 < s2
        TestStand s0 = addStand(env, new UUID(10L, 0L), 0, 64, 0);
        TestStand s1 = addStand(env, new UUID(10L, 1L), 0, 64, 0);
        TestStand s2 = addStand(env, new UUID(10L, 2L), 0, 64, 0);

        // 1. TagBucket: add tag in REVERSE order (s2, s1, s0) so unsorted TagBucket order != trackingOrder!
        s2.addTag("tied");
        env.idx.onTagAdded(s2, "tied");
        s1.addTag("tied");
        env.idx.onTagAdded(s1, "tied");
        s0.addTag("tied");
        env.idx.onTagAdded(s0, "tied");

        assertSame(s0, SelectorRuntimeOps.selectSingleEntity(
                env.level, null, 0, 64, 0, SelectorPlan.parse("@e[tag=tied,sort=nearest,limit=1]")),
                "D-P1-2: TagBucket sort=nearest limit=1 at d==0 MUST return earliest trackingOrder (s0)");
        assertEquals(List.of(s0, s1), SelectorRuntimeOps.selectEntities(
                env.level, null, 0, 64, 0, SelectorPlan.parse("@e[tag=tied,sort=nearest,limit=2]"), true),
                "D-P1-2: TagBucket sort=nearest limit=2 MUST break ties by trackingOrder");
        assertEquals(List.of(s0, s1), SelectorRuntimeOps.selectEntities(
                env.level, null, 0, 64, 0, SelectorPlan.parse("@e[tag=tied,sort=furthest,limit=2]"), true),
                "D-P1-2: TagBucket sort=furthest limit=2 MUST break ties by trackingOrder");

        // 2. HolderBucketIndex: insert scores in reverse order (s2, s1, s0) + add padding entities so HolderBucket drives
        env.sb.getOrCreatePlayerScore(s2, obj).set(1);
        env.sb.getOrCreatePlayerScore(s1, obj).set(1);
        env.sb.getOrCreatePlayerScore(s0, obj).set(1);
        for (int i = 0; i < 40; i++) {
            addStand(env, new UUID(20L, i), 50, 64, 0);
        }

        assertSame(s0, SelectorRuntimeOps.selectSingleEntity(
                env.level, null, 0, 64, 0, SelectorPlan.parse("@e[scores={tie=1},sort=nearest,limit=1]")),
                "D-P1-2: HolderBucketIndex sort=nearest at d==0 MUST NOT early-exit with later-tracked s2!");
        assertEquals(List.of(s0, s1, s2), SelectorRuntimeOps.selectEntities(
                env.level, null, 0, 64, 0, SelectorPlan.parse("@e[scores={tie=1},sort=nearest,limit=3]"), true),
                "D-P1-2: HolderBucketIndex sort=nearest collect MUST sort distance ties by trackingOrder!");

        // 3. Multi-bucket excludedTypes (`type=!zombie`) with interleaved MARKER + ARMOR_STAND at d == 0.0
        TestEnv env2 = newEnv();
        TestMarker mFirst = addMarker(env2, new UUID(30L, 0L), 0, 64, 0);
        TestStand aSecond = addStand(env2, new UUID(30L, 1L), 0, 64, 0);
        TestMarker mThird = addMarker(env2, new UUID(30L, 2L), 0, 64, 0);
        assertSame(mFirst, SelectorRuntimeOps.selectSingleEntity(
                env2.level, null, 0, 64, 0, SelectorPlan.parse("@e[type=!zombie,sort=nearest,limit=1]")),
                "D-P1-2: Multi-bucket excludedTypes sort=nearest MUST break d==0 ties by trackingOrder");
        assertEquals(List.of(mFirst, aSecond, mThird), SelectorRuntimeOps.selectEntities(
                env2.level, null, 0, 64, 0, SelectorPlan.parse("@e[type=!zombie,sort=nearest,limit=3]"), true));
    }

    // =========================================================================
    // 10. P2-1, P2-4, P3: Selector Compiled Flags, Cached Objectives, level=..5, getEntityTeamFast
    // =========================================================================

    @Test
    void p2_1_p2_4_p3_selectorFlagsCachedObjectivesLevelRangeAndCustomNameTeamGuard() {
        TestEnv env = newEnv();
        Objective obj = env.sb.addObjective("hp", ObjectiveCriteria.DUMMY, Component.literal("hp"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        // P2-1: hasHolderReverseFilter
        assertFalse(SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[tag=a]")).hasHolderReverseFilter);
        assertTrue(SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[scores={hp=1..}]")).hasHolderReverseFilter);
        assertTrue(SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[team=red]")).hasHolderReverseFilter);
        assertFalse(SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[team=]")).hasHolderReverseFilter);

        // P2-4: CompiledSelector caches resolved Objective[] keyed by (sb, objGen)
        TestStand s = addStand(env, new UUID(40L, 1L), 0, 64, 0);
        env.sb.getOrCreatePlayerScore(s, obj).set(10);
        SelectorRuntimeOps.CompiledSelector csScore = SelectorRuntimeOps.compileSelector(
                SelectorPlan.parse("@e[scores={hp=1..}]"));
        env.sb.getObjectiveCalls = 0;
        assertEquals(1, SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, csScore, true).size());
        int callsAfterFirst = env.sb.getObjectiveCalls;
        assertTrue(callsAfterFirst >= 1);
        for (int i = 0; i < 10; i++) {
            assertEquals(1, SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, csScore, true).size());
        }
        assertEquals(callsAfterFirst, env.sb.getObjectiveCalls,
                "P2-4: Repeated selector evaluations MUST reuse cached Objective[] with 0 extra sb.getObjective calls");
        // Removing objective bumps objGen -> must invalidate and observe missing objective!
        env.sb.removeObjective(obj);
        assertTrue(SelectorRuntimeOps.selectEntities(env.level, null, 0, 64, 0, csScore, true).isEmpty(),
                "P2-4: Objective removal (objGen bump) MUST invalidate cached Objective[]");

        // P3: level=..5 allows negative XP levels while level=-1..5 is rejected
        TestPlayer negXp = addPlayer(env, "NegXp", new UUID(40L, 2L), 0, 64, 0, -3, true);
        TestPlayer okXp = addPlayer(env, "OkXp", new UUID(40L, 3L), 0, 64, 0, 5, true);
        TestPlayer highXp = addPlayer(env, "HighXp", new UUID(40L, 4L), 0, 64, 0, 6, true);
        List<Entity> matched = SelectorRuntimeOps.selectEntities(
                env.level, null, 0, 64, 0, SelectorPlan.parse("@a[level=..5]"), true);
        assertEquals(List.of(negXp, okXp), matched,
                "P3: level=..5 MUST match negative XP levels (Integer.MIN_VALUE lower bound) and reject > 5");
        assertFalse(matched.contains(highXp));
        SelectorRuntimeOps.CompiledSelector invalidLevel = SelectorRuntimeOps.compileSelector(
                SelectorPlan.parse("@a[level=-1..5]"));
        assertFalse(invalidLevel.fastPath, "P3: Explicit negative lower bound level=-1..5 MUST be rejected");

        // P3: getEntityTeamFast guards custom scoreboard-name classes
        PlayerTeam blue = env.sb.addPlayerTeam("blue");
        PlayerTeam gold = env.sb.addPlayerTeam("gold");
        UUID cUuid = new UUID(40L, 9L);
        CustomScoreNameStand custom = addCustomNameStand(env, cUuid, "custom_team_holder", 0, 64, 0);
        custom.directTeam = gold;
        env.sb.addPlayerToTeam(cUuid.toString(), blue); // stale UUID team that must NOT fool getEntityTeamFast!
        assertSame(gold, SelectorRuntimeOps.getEntityTeamFast(env.level, env.sb, custom),
                "P3: getEntityTeamFast MUST delegate to e.getTeam() for classes overriding getScoreboardName()");
    }

    // =========================================================================
    // 11. D-P1-3, B-P2-3, D-P2-5: ScoreRuntimeOps Fixes
    // =========================================================================

    @Test
    void dP1_3_bP2_3_dP2_5_scoreOpDynSwapReadOnlyDrainSingleFrameAndSelectedScore() {
        TestEnv env = newEnv();
        Objective writable = env.sb.addObjective("w", ObjectiveCriteria.DUMMY, Component.literal("w"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective readOnly = env.sb.addObjective("ro", ObjectiveCriteria.HEALTH, Component.literal("ro"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        assertTrue(readOnly.getCriteria().isReadOnly(), "Precondition: HEALTH criteria is read-only");
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#a"), writable).set(11);
        env.sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#b"), readOnly, true).set(22);

        // D-P1-3: scoreOpDyn SWAP with read-only srcObj MUST fail cleanly without mutating scores
        JitExecState st = new JitExecState();
        ScoreRuntimeOps.scoreOpDyn(st, env.level, null, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.parse("#a"), writable,
                ScoreArithKind.SWAP.ordinal(),
                com.mcfjit.ir.model.ScoreHolder.parse("#b"), readOnly);
        assertFalse(st.lastSuccess, "D-P1-3: scoreOpDyn SWAP with read-only srcObj MUST fail");
        assertEquals(11, env.sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#a"), writable).value());
        assertEquals(22, env.sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#b"), readOnly).value());

        // B-P2-3: drainStateFrames depth==1 clean path (0 writes) and dirty path (flushes cleanly)
        ScoreSlot sfSlot = ScoreSlot.dummyNamed("#sf", "w");
        ShadowSpillMeta meta = ShadowSpillMeta.create(
                List.of(new PromotedSlot(0, sfSlot, "#sf", "w")), 1L, 1L);
        ScoreRuntimeOps.beginShadowSpill(st, env.level, meta, 0L, 0L); // clean frame (dirty == 0L)
        env.sb.getOrCreateCalls = 0;
        ScoreRuntimeOps.drainPendingSpillsForState(st);
        assertEquals(0, st.spillDepth);
        assertNull(env.sb.mcfjit$getActiveSpillState());
        assertEquals(0, env.sb.getOrCreateCalls, "B-P2-3: Clean shadow spill drain MUST make 0 scoreboard writes");

        int base = ScoreRuntimeOps.beginShadowSpill(st, env.level, meta, 1L, 1L); // depth==1 dirty
        st.spillVals[base] = 123;
        ScoreRuntimeOps.drainPendingSpillsForState(st);
        assertEquals(0, st.spillDepth);
        assertEquals(123, env.sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sf"), writable).value());

        // D-P2-5: hasSelectedScore / getSelectedScore with snapshot=false
        TestStand s = addStand(env, new UUID(55L, 1L), 0, 64, 0, "sel");
        env.sb.getOrCreatePlayerScore(s, writable).set(88);
        SelectorPlan plan = SelectorPlan.parse("@e[tag=sel,limit=1]");
        assertTrue(ScoreRuntimeOps.hasSelectedScore(env.level, null, 0, 64, 0, plan, "w"));
        assertEquals(88, ScoreRuntimeOps.getSelectedScore(env.level, null, 0, 64, 0, plan, "w"));
    }

    // =========================================================================
    // 12. P1-A1, P1-A2, P1-A3, P2-2, P2-3: Packrat Bindings & Mc121ArgUnpacker
    // =========================================================================

    @Test
    void p1_a1_a2_a3_p2_2_p2_3_packratBindingsAndArgUnpackerFixes() throws Exception {
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(Commands.literal("bpos")
                .then(Commands.argument("p", BlockPosArgument.blockPos()).executes(c -> 1)));
        disp.register(Commands.literal("cpos")
                .then(Commands.argument("p", ColumnPosArgument.columnPos()).executes(c -> 1)));
        disp.register(Commands.literal("dim")
                .then(Commands.argument("d", DimensionArgument.dimension()).executes(c -> 1)));
        disp.register(Commands.literal("rid")
                .then(Commands.argument("id", net.minecraft.commands.arguments.IdentifierArgument.id()).executes(c -> 1)));
        disp.register(Commands.literal("fn")
                .then(Commands.argument("f", FunctionArgument.functions()).executes(c -> 1)));

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        ArgumentGrammarRegistry reg = McPackratArgumentBindings.createRegistry();
        ProjectedCommandGrammar<CommandSourceStack> proj = BrigadierIncrementalMacroEngine.create(
                disp, reg, unpacker, PackratEngineConfig.DEFAULT).projectedGrammar();

        TestEnv env = newEnv();
        // P1-A1: Relative decimals ~0.5 accepted for BlockPosArgument and ColumnPosArgument; absolute 0.5 rejected!
        assertNotNull(proj.parseAndMaterialize("bpos ~0.5 ~-1.25 ~2.5", env.source),
                "P1-A1: BlockPosArgument MUST accept relative decimals ~0.5");
        assertNull(proj.parseAndMaterialize("bpos 0.5 64 0", env.source),
                "BlockPosArgument MUST reject absolute decimal 0.5");
        assertNotNull(proj.parseAndMaterialize("cpos ~0.5 ~-2.5", env.source),
                "P1-A1: ColumnPosArgument MUST accept relative decimals ~0.5");
        assertNull(proj.parseAndMaterialize("cpos 0.5 0", env.source),
                "ColumnPosArgument MUST reject absolute decimal 0.5");

        // P1-A2: Empty namespace (:path -> minecraft:path) and empty path (ns:) in Dimension / Identifier / Function
        assertNotNull(proj.parseAndMaterialize("dim :overworld", env.source),
                "P1-A2: DimensionArgument MUST accept :overworld");
        assertNotNull(proj.parseAndMaterialize("dim demo:", env.source),
                "P1-A2: DimensionArgument MUST accept demo: (empty path)");
        ContextChain<CommandSourceStack> idColon = proj.parseAndMaterialize("rid :foo/bar", env.source);
        assertNotNull(idColon, "P1-A2: IdentifierArgument MUST accept :foo/bar");
        ContextChain<CommandSourceStack> idEmptyPath = proj.parseAndMaterialize("rid demo:", env.source);
        assertNotNull(idEmptyPath, "P1-A2: IdentifierArgument MUST accept demo:");
        assertEquals(McIds.fromNamespaceAndPath("minecraft", "foo/bar"),
                idColon.getTopContext().getArgument("id", Object.class));
        assertEquals(McIds.fromNamespaceAndPath("demo", ""),
                idEmptyPath.getTopContext().getArgument("id", Object.class));
        assertNotNull(proj.parseAndMaterialize("fn :tick", env.source),
                "P1-A2: FunctionArgument MUST accept :tick");
        assertNotNull(proj.parseAndMaterialize("fn demo:", env.source),
                "P1-A2: FunctionArgument MUST accept demo:");

        // P1-A3: isValidMacroNbtTag rejects empty compound key "" and nesting depth > 512
        CompoundTag good = new CompoundTag();
        good.putInt("k", 1);
        assertTrue(unpacker.isValidMacroNbtTag(good));

        CompoundTag emptyKey = new CompoundTag();
        emptyKey.putInt("", 1);
        assertFalse(unpacker.isValidMacroNbtTag(emptyKey), "P1-A3: Top-level empty key MUST be rejected");

        CompoundTag nestedEmpty = new CompoundTag();
        nestedEmpty.put("sub", emptyKey.copy());
        assertFalse(unpacker.isValidMacroNbtTag(nestedEmpty), "P1-A3: Nested empty key MUST be rejected");

        CompoundTag deep = new CompoundTag();
        CompoundTag cur = deep;
        for (int i = 0; i < 515; i++) {
            CompoundTag next = new CompoundTag();
            cur.put("a", next);
            cur = next;
        }
        assertFalse(unpacker.isValidMacroNbtTag(deep), "P1-A3: Depth > 512 MUST be rejected");

        // P1-A3: isMutableArgValue
        assertTrue(unpacker.isMutableArgValue(good));
        assertTrue(unpacker.isMutableArgValue(new ListTag()));
        assertTrue(unpacker.isMutableArgValue(new NbtValue.NbtCompound(Map.of())));
        assertTrue(unpacker.isMutableArgValue(EnumSet.of(net.minecraft.core.Direction.Axis.X)));
        assertFalse(unpacker.isMutableArgValue("immutable"));
        assertFalse(unpacker.isMutableArgValue(42));
        assertFalse(unpacker.isMutableArgValue(ResourceId.of("a", "b")));

        // P1-A3: ByteArrayTag & LongArrayTag in unpackNbtTag
        NbtValue.NbtList ba = assertInstanceOf(NbtValue.NbtList.class,
                unpacker.unpackNbtTag(new ByteArrayTag(new byte[]{1, -2})));
        assertTrue(ba.isByteArray());
        NbtValue.NbtList la = assertInstanceOf(NbtValue.NbtList.class,
                unpacker.unpackNbtTag(new LongArrayTag(new long[]{9L, -10L})));
        assertTrue(la.isLongArray());

        // P2-2: Cached requiresCenterCorrect & isPlayersOnlyEntityArgumentType
        Vec3Argument vecCenter = Vec3Argument.vec3(true);
        Vec3Argument vecRaw = Vec3Argument.vec3(false);
        Vec2Argument vec2Center = Vec2Argument.vec2(true);
        EntityArgument playersArg = EntityArgument.players();
        EntityArgument entitiesArg = EntityArgument.entities();
        for (int i = 0; i < 3; i++) {
            assertTrue(unpacker.requiresCenterCorrect(vecCenter));
            assertFalse(unpacker.requiresCenterCorrect(vecRaw));
            assertTrue(unpacker.requiresCenterCorrect(vec2Center));
            assertTrue(unpacker.isPlayersOnlyEntityArgumentType(playersArg));
            assertFalse(unpacker.isPlayersOnlyEntityArgumentType(entitiesArg));
        }

        // P2-3: reconstructSimpleSelector uses getEnclosingClass() == EntitySelector.class (ANY_TYPE)
        EntitySelector selfSel = EntityArgument.entity().parse(new StringReader("@s"));
        assertEquals(SelectorPlan.SELF, unpacker.unpackEntitySelector(selfSel));
        EntitySelector anyTypeSel = new EntitySelector(
                //? if >=1.20.5 {
                1, true, false, List.of(),
                //? } else {
                //1, true, false, (java.util.function.Predicate<Entity>) Mc121ArgUnpacker.DEFAULT_ES_PRED,
                //? }
                net.minecraft.advancements.criterion.MinMaxBounds.Doubles.ANY,
                java.util.function.Function.identity(),
                null, EntitySelector.ORDER_ARBITRARY,
                false, null, null, null, true);
        SelectorPlan rebuilt = unpacker.unpackEntitySelector(anyTypeSel);
        assertNotNull(rebuilt);
        assertEquals(SelectorPlan.SelectorBase.ALL_ENTITIES, rebuilt.base());
        assertEquals(1, rebuilt.limit());

        // ObjectiveArgument unwrapping keeps dynamic objective holes in unboxed STRING mode
        assertInstanceOf(StringArgumentType.class, unpacker.unwrapBrigadierArgumentType(ObjectiveArgument.objective()));
    }

    // =========================================================================
    // 13. P1-C1, P2-1: Direct-Leaf Roots & evalParsedPos/Rot Fast Path
    // =========================================================================

    @Test
    void p1_c1_p2_1_directLeafRootsAndWorldCoordinatesZeroMutableCssViewFastPath() throws Exception {
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("gamemode creative @s"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("defaultgamemode survival"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("spectate @p @s"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("schedule function a:b 1t"));

        TestEnv env = newEnv();
        JitExecState st = new JitExecState();
        Coordinates worldPos = Vec3Argument.vec3().parse(new StringReader("~3 70 ~-2"));
        Coordinates localPos = Vec3Argument.vec3().parse(new StringReader("^ ^ ^4"));
        Coordinates worldRot = RotationArgument.rotation().parse(new StringReader("~45 15"));

        Object p = CommandDispatchRuntimeOps.evalParsedPos(st, env.level, null, 10, 64, 20, 0f, 0f, 0, worldPos);
        assertEquals(13.0, CommandDispatchRuntimeOps.vec3X(p), 1e-6);
        assertEquals(70.0, CommandDispatchRuntimeOps.vec3Y(p), 1e-6);
        assertEquals(18.0, CommandDispatchRuntimeOps.vec3Z(p), 1e-6);
        assertNull(st.mutableCssView, "P2-1: WorldCoordinates evalParsedPos MUST NOT allocate MutableCssView");

        Object r = CommandDispatchRuntimeOps.evalParsedRot(st, env.level, 10f, 20f, worldRot);
        assertEquals(55.0f, CommandDispatchRuntimeOps.rotYaw(r), 1e-5f);
        assertEquals(15.0f, CommandDispatchRuntimeOps.rotPitch(r), 1e-5f);
        assertNull(st.mutableCssView, "P2-1: WorldCoordinates evalParsedRot MUST NOT allocate MutableCssView");

        Object lp = CommandDispatchRuntimeOps.evalParsedPos(st, env.level, null, 10, 64, 20, 0f, 0f, 0, localPos);
        assertEquals(24.0, CommandDispatchRuntimeOps.vec3Z(lp), 1e-6);
        MutableCssView view = assertInstanceOf(MutableCssView.class, st.mutableCssView);
        assertNotNull(view.getLevel(), "P2-1: LocalCoordinates keeps MutableCssView warm across calls");
        st.scrub();
        assertNull(view.getLevel(), "JitExecState.scrub() MUST scrub retained MutableCssView");
    }

    // =========================================================================
    // 14. P1-C2, P1-C3, P1-E2, P3-1: NbtRuntimeOps Parity & Sync
    // =========================================================================

    @Test
    void p1_c2_c3_e2_p3_1_nbtRuntimeOpsFixes() {
        TestEnv env = newEnv();
        ResourceId sid = ResourceId.of("p050", "store");
        CompoundTag root = new CompoundTag();
        root.putString("txt", "hello");
        root.putInt("num", 7);
        env.server.storage.set(McIds.toMcId(sid), root);

        JitExecState st = new JitExecState();

        // P1-C2: start_interpolation is write-only -> tryFastReadEntityNbtPath MUST return null
        TestDisplay disp = alloc(TestDisplay.class);
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(env.level, disp, CompiledPath.parse("start_interpolation")));

        // P1-C3: No-path data get storage/entity/block returns (true, 1)
        NbtRuntimeOps.storageAccess(st, env.level, null, 0, 0, 0,
                sid, CompiledPath.ROOT, StorageOpKind.GET.ordinal(), null, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult, "P1-C3: No-path `data get storage` MUST return 1");

        TestStand stand = addStand(env, new UUID(70L, 1L), 1.5, 64.25, -3.5);
        setField(stand, Entity.class, "deltaMovement", new Vec3(0.1, -0.2, 0.3));
        stand.setYRot(45.0f);
        stand.setXRot(-15.0f);
        NbtRuntimeOps.entityDataGetPath(st, env.level, stand, 0, 64, 0,
                EntityRef.SELF, CompiledPath.ROOT, false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult, "P1-C3: No-path `data get entity` MUST return 1");

        BlockPos bePos = new BlockPos(4, 64, 4);
        env.level.blockEntities.put(bePos, alloc(StubBlockEntity.class));
        NbtRuntimeOps.blockDataGet(st, env.level, 4, 64, 4, CompiledPath.ROOT, false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult, "P1-C3: No-path `data get block` MUST return 1");

        // P1-C3: Unscaled (Double.NaN) on StringTag returns length 5; explicit scale=1.0 on StringTag FAILS!
        NbtRuntimeOps.storageAccess(st, env.level, null, 0, 0, 0,
                sid, CompiledPath.parse("txt"), StorageOpKind.GET.ordinal(), null, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult, "Unscaled data get on StringTag returns string length");

        NbtRuntimeOps.storageAccess(st, env.level, null, 0, 0, 0,
                sid, CompiledPath.parse("txt"), StorageOpKind.GET.ordinal(), null, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "P1-C3: Explicit scale=1.0 on non-numeric StringTag MUST fail like Vanilla!");
        assertEquals(0, st.lastResult);

        NbtRuntimeOps.storageAccess(st, env.level, null, 0, 0, 0,
                sid, CompiledPath.parse("num"), StorageOpKind.GET.ordinal(), null, 1.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);

        // P1-E2: Expr.Unary (NEG / NOT) + toInt/toDouble trim, float fallback, Double.isFinite
        assertEquals(-42, NbtRuntimeOps.evalExpr(
                new Expr.Unary(Expr.UnaryOp.NEG, Expr.Const.ofInt(42), ValueType.INT),
                env.level, null, 0, 0, 0, null, List.of()));
        assertEquals(-2.5, NbtRuntimeOps.evalExpr(
                new Expr.Unary(Expr.UnaryOp.NEG, Expr.Const.ofDouble(2.5), ValueType.DOUBLE),
                env.level, null, 0, 0, 0, null, List.of()));
        assertEquals(Boolean.FALSE, NbtRuntimeOps.evalExpr(
                new Expr.Unary(Expr.UnaryOp.NOT, Expr.Const.ofBool(true), ValueType.BOOL),
                env.level, null, 0, 0, 0, null, List.of()));
        assertEquals(3, NbtRuntimeOps.toInt(" 3.9 "));
        assertEquals(0, NbtRuntimeOps.toInt("NaN"));
        assertEquals(0, NbtRuntimeOps.toInt("Infinity"));
        assertEquals(3.9, NbtRuntimeOps.toDouble(" 3.9 "), 1e-9);
        assertEquals(0.0, NbtRuntimeOps.toDouble("NaN"), 1e-9);
        assertEquals(0.0, NbtRuntimeOps.toDouble("-Infinity"), 1e-9);

        // P1-E2: Pos[i] / Motion[i] / Rotation[i] & SelectedItemSlot existence/read fast paths
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Pos[0]")));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Pos[2]")));
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Pos[3]")));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Motion[1]")));
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Motion[3]")));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Rotation[0]")));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Rotation[1]")));
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("Rotation[2]")));

        TestPlayer player = addPlayer(env, "SlotPlayer", new UUID(70L, 2L), 0, 64, 0, 1, true);
        Inventory inv = alloc(Inventory.class);
        //? if >=1.21.5 {
        inv.setSelectedSlot(4);
        //? } else {
        //inv.selected = 4;
        //? }
        player.stubInv = inv;
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(player, CompiledPath.parse("SelectedItemSlot")));
        assertEquals(IntTag.valueOf(4), NbtRuntimeOps.tryFastReadEntityNbtPath(env.level, player, CompiledPath.parse("SelectedItemSlot")));
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(stand, CompiledPath.parse("SelectedItemSlot")));

        //? if >=1.20.5 {
        // P3-1: CUSTOM_DATA fast path is patch-exact (getComponentsPatch().get(DataComponents.CUSTOM_DATA))
        ItemStack stack = new ItemStack(Items.STONE);
        withMainHand(player, stack);
        TestItemDisplay itemDisp = alloc(TestItemDisplay.class);
        itemDisp.shown = stack;
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(
                itemDisp, CompiledPath.parse("item.components.\"minecraft:custom_data\"")));
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(
                env.level, player, CompiledPath.parse("SelectedItem.components.\"minecraft:custom_data\".power")));
        CompoundTag customTag = new CompoundTag();
        customTag.putInt("power", 9);
        stack.set(DataComponents.CUSTOM_DATA, CustomData.of(customTag));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(
                itemDisp, CompiledPath.parse("item.components.\"minecraft:custom_data\"")));
        Tag readCustom = NbtRuntimeOps.tryFastReadEntityNbtPath(
                env.level, player, CompiledPath.parse("SelectedItem.components.\"minecraft:custom_data\".power"));
        assertEquals(IntTag.valueOf(9), readCustom);
        stack.remove(DataComponents.CUSTOM_DATA);
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(
                itemDisp, CompiledPath.parse("item.components.\"minecraft:custom_data\"")));
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(
                env.level, player, CompiledPath.parse("SelectedItem.components.\"minecraft:custom_data\".power")));
        //? }
    }

    private static TestPlayer withMainHand(TestPlayer player, ItemStack stack) {
        player.stubMainHand = stack;
        return player;
    }

    // =========================================================================
    // 15. P1-C4, P3-3, P1-E2: EntityRuntimeOps Fixes
    // =========================================================================

    @Test
    void p1_c4_p3_3_p1_e2_entityRuntimeOpsTeleportRotateCssInvalidationAndThreadLocals() {
        TestEnv env = newEnv();
        ServerJitManager mgr = ServerJitManager.getOrCreate(env.server);

        // P1-C4: invalidateActiveCssCaches clears cachedCss & mutableCssView names on active stack
        JitExecState active = mgr.borrowState(null, null);
        active.cachedCss = new Object();
        MutableCssView view = new MutableCssView();
        active.mutableCssView = view;
        try {
            ServerJitManager.invalidateActiveCssCaches(env.level);
            assertNull(active.cachedCss, "P1-C4: Active state.cachedCss MUST be invalidated");
        } finally {
            mgr.releaseState(active, null);
        }

        // P3-3: LivingEntity routes through teleportEntityReturningMoved; non-living calls setOldPosAndRot()
        TestLivingMob mob = alloc(TestLivingMob.class);
        mob.owningLevel = env.level;
        setField(mob, Entity.class, "id", nextEntityId++);
        setField(mob, Entity.class, "level", env.level);
        setField(mob, Entity.class, "type", EntityType.ZOMBIE);
        setField(mob, Entity.class, "position", new Vec3(0, 64, 0));
        setField(mob, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(mob, Entity.class, "uuid", new UUID(80L, 1L));
        setField(mob, Entity.class, "tags", new LinkedHashSet<String>());
        setField(mob, Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
        setField(mob, Entity.class, "blockPosition", BlockPos.ZERO);

        JitExecState st = new JitExecState();
        EntityRuntimeOps.teleportEntity(st, env.level, mob, 0, 64, 0,
                EntityRef.SELF, 12.0, 70.0, -4.0, 0f, 0f, false, null, List.of());
        assertTrue(st.lastSuccess);
        assertTrue(mob.teleportCalled, "P3-3: LivingEntity MUST route through Vanilla teleport/teleportTo");
        assertEquals(12.0, mob.getX(), 1e-9);

        TestMarker marker = addMarker(env, new UUID(80L, 2L), 1.0, 64.0, 1.0);
        marker.xo = 1.0;
        marker.yo = 64.0;
        marker.zo = 1.0;
        EntityRuntimeOps.teleportEntity(st, env.level, marker, 0, 64, 0,
                EntityRef.SELF, 25.0, 72.0, 30.0, 0f, 0f, false, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(25.0, marker.getX(), 1e-9);
        assertEquals(25.0, marker.xo, 1e-9, "P3-3: Non-living same-dim fast path MUST call setOldPosAndRot()");
        assertEquals(72.0, marker.yo, 1e-9);
        assertEquals(30.0, marker.zo, 1e-9);

        // P3-3: rotateEntity sets yaw cleanly and clamps pitch to [-90, 90]
        EntityRuntimeOps.rotateEntity(st, env.level, marker, 0, 64, 0,
                EntityRef.SELF, 135.0f, 150.0f, false, false, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(135.0f, marker.getYRot(), 1e-5f);
        assertEquals(90.0f, marker.getXRot(), 1e-5f);

        // P1-E2: clearThreadLocals runs cleanly without throwing
        assertDoesNotThrow(EntityRuntimeOps::clearThreadLocals);
    }

    // =========================================================================
    // 16. P1-B5, Stage 3 P2-2/P3-2, Stage 3 P2-5: Predicate, Block Flat Cache, ServerJitManager
    // =========================================================================

    @Test
    void p1_b5_s3p2_2_s3p2_5_predicateBridgeBlockFlatCacheAndServerJitManagerGuards() throws Exception {
        TestEnv env = newEnv();
        ServerJitManager mgr = ServerJitManager.getOrCreate(env.server);

        // P1-B5 & P1-E2: PredicateRuntimeBridge tracks visited for non-leaf/composite in evalDecodedPredicate
        AtomicInteger hashCalls = new AtomicInteger();
        LootItemCondition customCond = (LootItemCondition) java.lang.reflect.Proxy.newProxyInstance(
                LootItemCondition.class.getClassLoader(),
                new Class<?>[]{LootItemCondition.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "hashCode" -> { hashCalls.incrementAndGet(); yield 42; }
                    case "test" -> Boolean.TRUE;
                    case "equals" -> proxy == args[0];
                    default -> null;
                });
        JitExecState st = new JitExecState();
        assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(st, env.level, null, 0, 64, 0, customCond));
        assertTrue(hashCalls.get() > 0, "P1-B5: Non-leaf condition MUST track visited in evalDecodedPredicate");
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(new WeatherCheck(Optional.of(true), Optional.empty())));
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(AllOfCondition.allOf(
                () -> new WeatherCheck(Optional.of(true), Optional.empty())).build()));
        assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(AllOfCondition.allOf(
                () -> customCond).build()));
        assertFalse(PredicateRuntimeBridge.evalPredicateById(null, env.level, null, 0, 64, 0,
                ResourceId.of("p050", "missing_pred")));

        // Stage 3 P2-2 & P3-2: BlockRuntimeOps flat cachedBlockChunk/cachedBlockChunkSection/cachedBlockUnloadEpoch
        TestChunkCache cc = alloc(TestChunkCache.class);
        cc.blocks = new HashMap<>();
        cc.chunks = new HashMap<>();
        cc.blocks.put(new BlockPos(3, 10, 5), Blocks.EMERALD_BLOCK.defaultBlockState());
        env.level.chunkCache = cc;
        assertEquals(Blocks.EMERALD_BLOCK.defaultBlockState(),
                BlockRuntimeOps.getBlockStateCached(st, env.level, 3, 10, 5));
        assertNotNull(st.cachedBlockChunk);
        assertNotNull(st.cachedBlockChunkSection);
        st.invalidateBlockCache();
        assertNull(st.cachedBlockChunk);
        assertNull(st.cachedBlockChunkSection);

        // Stage 3 P2-5 & P1-E2: activeArgUnpacker, stale linkTier4ConstPool guard, get() !isClosed(), shutdown(null)
        assertNotNull(mgr.activeArgUnpacker());
        Object activeGen = getField(mgr, ServerJitManager.class, "activeGeneration");
        Method linkPool = ServerJitManager.class.getDeclaredMethod(
                "linkTier4ConstPool", ConstPool.class, activeGen.getClass(), long.class);
        linkPool.setAccessible(true);
        ConstPool.Builder poolBuilder = ConstPool.builder();
        poolBuilder.add(SelectorPlan.parse("@e[tag=stale_guard_test]"));
        ConstPool testPool = poolBuilder.build();
        int selCacheSizeBefore = mgr.caches().selectors.size();
        Object staleResult = linkPool.invoke(mgr, testPool, activeGen, -999L);
        assertNull(staleResult, "Stage 3 P2-5: linkTier4ConstPool MUST return null when tier4Generation is stale");
        assertEquals(selCacheSizeBefore, mgr.caches().selectors.size(),
                "Stage 3 P2-5: Stale linkTier4ConstPool MUST NOT populate this.caches!");

        // ServerJitManager.get() respects !isClosed() and shutdown(null) closes NON_MIXIN_SERVERS
        assertSame(mgr, ServerJitManager.get(env.server));
        ServerJitManager.shutdown(null);
        assertTrue(mgr.isClosed(), "P1-E2: shutdown(null) MUST close managers registered in NON_MIXIN_SERVERS");
        assertNull(ServerJitManager.get(env.server), "P1-E2: ServerJitManager.get() MUST return null for closed manager");
    }
}
