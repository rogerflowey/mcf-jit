package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ObservingTagSet;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.ContextChain;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.commands.AttributeCommand;
import net.minecraft.server.commands.ClearInventoryCommands;
import net.minecraft.server.commands.EffectCommands;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
import net.minecraft.world.Container;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.CraftingContainer;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.storage.CommandStorage;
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
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted tests for:
 * <ol>
 *   <li>512+ tag {@link ObservingTagSet} + {@link SelectorRuntimeOps} driving skip flags and lazy
 *       {@code sort=nearest}/{@code sort=furthest} exact-distance tie-breaking on unordered {@code TagBucket}s.</li>
 *   <li>{@link CommandDispatchRuntimeOps} {@code MacroCmdPic} zero-{@code ExecutionContext} direct dispatch
 *       for {@code function <id> [with storage ...]} and {@code execute (if|unless) data storage ... run function ...},
 *       plus bounded 256-entry LRU eviction.</li>
 *   <li>Zero-exception silent {@code DirectNativeLeaf} fast paths for {@code attribute}, {@code clear},
 *       and {@code effect give} with non-silent Vanilla fallback parity.</li>
 *   <li>{@link ScoreRuntimeOps#scoreOpComplex} linked 1-slot {@link Objective} cache and zero-allocation
 *       single-holder ({@code @s OP @s}, {@code @s OP <named>}, {@code @s[...]}) fast paths.</li>
 * </ol>
 */
class SelectorMacroCmdPicAndLeavesTest {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 5000;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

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
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl =
                CommandDispatchRuntimeOps.getCurrentExecutionContextThreadLocal();
        if (tl != null) tl.set(null);
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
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
            throw new RuntimeException("Failed to set " + declaring.getSimpleName() + "." + name, e);
        }
    }

    // ---- Shared Test Stubs ----

    private static final class MapCommandStorage extends CommandStorage {
        Map<net.minecraft.resources.Identifier, CompoundTag> map;

        MapCommandStorage() { super(null); }

        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            CompoundTag found = map.get(id);
            return found != null ? found : new CompoundTag();
        }

        @Override
        public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
    }

    private static final class StubPlayerList extends DedicatedPlayerList {
        List<ServerPlayer> online;
        StubPlayerList() { super(null, null, null); }
        @Override public List<ServerPlayer> getPlayers() { return online; }
        @Override public void broadcastAll(net.minecraft.network.protocol.Packet<?> packet) {}
    }

    private static final class StubFunctionManager extends ServerFunctionManager {
        CommandSourceStack gameLoopSender;
        StubFunctionManager() { super(null, null); }
        @Override public CommandSourceStack getGameLoopSender() { return gameLoopSender; }
    }

    private static final class StubServer extends DedicatedServer {
        List<ServerLevel> allLevels;
        StubPlayerList stubPlayerList;
        Commands stubCommands;
        StubFunctionManager stubFunctions;
        MapCommandStorage stubStorage;
        ServerScoreboard stubScoreboard;
        RegistryAccess.Frozen stubRegistries;

        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Iterable<ServerLevel> getAllLevels() { return allLevels; }
        @Override public DedicatedPlayerList getPlayerList() { return stubPlayerList; }
        @Override public Commands getCommands() { return stubCommands; }
        @Override public ServerFunctionManager getFunctions() { return stubFunctions; }
        @Override public CommandStorage getCommandStorage() { return stubStorage; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public RegistryAccess.Frozen registryAccess() { return stubRegistries; }
        //? if >=1.21.11 {
        @Override public LevelBasedPermissionSet operatorUserPermissions() { return LevelBasedPermissionSet.OWNER; }
        @Override public LevelBasedPermissionSet getFunctionCompilationPermissions() { return LevelBasedPermissionSet.GAMEMASTER; }
        //? } else {
        //@Override public int getOperatorUserPermissionLevel() { return 4; }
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

    private static final class IndexedTestScoreboard extends ServerScoreboard implements CachedServerScoreboard {
        final Map<String, TestTrackablePlayerScores> map = new HashMap<>();
        final Reference2ObjectOpenHashMap<Objective, HolderBucketIndex> byObj = new Reference2ObjectOpenHashMap<>();
        long objGen = 1L;
        long newHolderEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long nonUuidInsertEpoch = ScoreRuntimeOps.nextInitialHolderEpoch();
        long teamGen = ScoreRuntimeOps.nextInitialHolderEpoch();
        int getObjectiveCalls;
        int lookupPlayerScoresCalls;

        IndexedTestScoreboard(MinecraftServer server) { super(server); }

        @Override public Objective getObjective(String name) {
            getObjectiveCalls++;
            return super.getObjective(name);
        }

        @Override public ReadOnlyScoreInfo getPlayerScoreInfo(ScoreHolder holder, Objective objective) {
            TestTrackablePlayerScores ps = map.get(holder.getScoreboardName());
            return ps == null ? null : ps.scores.get(objective);
        }

        @Override public ScoreAccess getOrCreatePlayerScore(ScoreHolder holder, Objective objective, boolean forceWritable) {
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
                @Override public void numberFormatOverride(net.minecraft.network.chat.numbers.NumberFormat f) { score.numberFormat(f); }
            };
        }

        @Override public void resetSinglePlayerScore(ScoreHolder holder, Objective objective) {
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
        @Override public void onObjectiveRemoved(Objective objective) { objGen++; byObj.remove(objective); super.onObjectiveRemoved(objective); }
        @Override public long mcfjit$getGeneration() { return objGen; }
        @Override public boolean mcfjit$isTracked(Objective objective) { return false; }
        @Override public void mcfjit$markDirty() {}
        @Override public void mcfjit$notifyScoreChanged(ScoreHolder holder, Objective objective, Score score) {}
        @Override public Map<String, ?> mcfjit$getPlayerScoresMap() { return map; }
        @Override public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) {
            lookupPlayerScoresCalls++;
            return map.get(holderName);
        }
        @Override public long mcfjit$getNewHolderEpoch() { return newHolderEpoch; }
        @Override public void mcfjit$bumpNewHolderEpoch() { newHolderEpoch++; }
        @Override public long mcfjit$getNonUuidScoreInsertEpoch() { return nonUuidInsertEpoch; }
        @Override public void mcfjit$bumpNonUuidScoreInsertEpoch() { nonUuidInsertEpoch++; }
        @Override public long mcfjit$getTeamGeneration() { return teamGen; }
        @Override public void mcfjit$bumpTeamGeneration() { teamGen++; }
        @Override public void mcfjit$onScoreAdded(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.computeIfAbsent(objective, k -> new HolderBucketIndex());
            if (b.add(holderName, parsedUuid) && parsedUuid == null) nonUuidInsertEpoch++;
        }
        @Override public void mcfjit$onScoreRemoved(String holderName, UUID parsedUuid, Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            if (b != null) {
                b.remove(holderName, parsedUuid);
                if (b.isEmpty()) byObj.remove(objective);
            }
        }
        @Override public HolderBucketIndex mcfjit$getObjectiveHolderIndex(Objective objective) {
            HolderBucketIndex b = byObj.get(objective);
            return b != null ? b : HolderBucketIndex.EMPTY;
        }
        @Override public HolderBucketIndex mcfjit$getTeamMemberIndex(PlayerTeam team) { return HolderBucketIndex.EMPTY; }
    }

    private static final class TestLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        ServerLevelEntityIndex entityIndex;
        List<Entity> allEntities;
        Map<UUID, Entity> byUuid;
        List<ServerPlayer> levelPlayers;

        TestLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public Iterable<Entity> getAllEntities() { return allEntities; }
        @Override public Entity getEntity(UUID uuid) { return byUuid.get(uuid); }
        @Override public List<ServerPlayer> players() { return levelPlayers; }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() { return net.minecraft.world.flag.FeatureFlags.VANILLA_SET; }
    }

    private static final class TestMarker extends Marker {
        TestMarker() { super(null, null); }
        @Override public Component getCustomName() { return null; }
        @Override public Component getName() { return Component.literal("marker"); }
    }

    private static final class TestLivingEntity extends ArmorStand {
        final List<MobEffectInstance> appliedEffects = new ArrayList<>();
        boolean rejectEffects;

        TestLivingEntity() { super(null, null); }

        @Override public boolean isAlive() { return true; }
        @Override public Component getCustomName() { return null; }
        @Override public Component getName() { return Component.literal("living"); }

        @Override
        public boolean addEffect(MobEffectInstance inst, Entity source) {
            if (rejectEffects) return false;
            appliedEffects.add(inst);
            return true;
        }
    }

    private static final class TestInventory extends Inventory {
        List<ItemStack> items;

        TestInventory() { super(null /*? if >=1.21.5 {*/ , null /*?}*/); }

        @Override
        public int clearOrCountMatchingItems(Predicate<ItemStack> pred, int maxCount, Container craftSlots) {
            int remaining = maxCount;
            int total = 0;
            for (int i = 0; i < items.size(); i++) {
                ItemStack st = items.get(i);
                if (st.isEmpty() || !pred.test(st)) continue;
                int cnt = st.getCount();
                if (maxCount == 0) {
                    total += cnt;
                } else if (maxCount < 0) {
                    total += cnt;
                    items.set(i, ItemStack.EMPTY);
                } else {
                    int take = Math.min(cnt, remaining);
                    if (take > 0) {
                        st.shrink(take);
                        if (st.isEmpty()) items.set(i, ItemStack.EMPTY);
                        total += take;
                        remaining -= take;
                    }
                    if (remaining <= 0) break;
                }
            }
            return total;
        }
    }

    private static final class TestInventoryMenu extends InventoryMenu {
        int broadcastCount;
        int slotsChangedCount;

        TestInventoryMenu() { super(null, false, null); }
        @Override public void broadcastChanges() { broadcastCount++; }
        @Override public void slotsChanged(Container c) { slotsChangedCount++; }
        @Override public CraftingContainer getCraftSlots() { return null; }
    }

    private static final class TestServerPlayer extends ServerPlayer {
        TestInventory testInv;
        TestServerPlayer() { super(null, null, null, null); }
        @Override public Inventory getInventory() { return testInv; }
        @Override public boolean isAlive() { return true; }
        @Override public Component getCustomName() { return null; }
        @Override public Component getName() { return Component.literal("player"); }
    }

    private static CommandSourceStack makeSource(
            ServerLevel level, MinecraftServer srv, Entity entity,
            CommandSource output, int permLevel, boolean silent
    ) {
        CommandSourceStack css = new CommandSourceStack(
                output, Vec3.ZERO, Vec2.ZERO, level,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.forLevel(net.minecraft.server.permissions.PermissionLevel.byId(permLevel)),
                //? } else {
                //permLevel,
                //? }
                "test", Component.literal("test"), srv, entity);
        return silent ? css.withSuppressedOutput() : css;
    }

    private TestLevel newIndexedLevel(StubServer srv, ServerScoreboard sb) {
        TestLevel lvl = alloc(TestLevel.class);
        lvl.srv = srv;
        lvl.sb = sb;
        lvl.entityIndex = new ServerLevelEntityIndex();
        lvl.allEntities = new ArrayList<>();
        lvl.byUuid = new HashMap<>();
        lvl.levelPlayers = new ArrayList<>();
        setField(lvl, ServerLevel.class, "server", srv);
        return lvl;
    }

    private StubServer newStubServer() {
        StubServer srv = alloc(StubServer.class);
        srv.allLevels = new ArrayList<>();
        StubPlayerList pl = alloc(StubPlayerList.class);
        pl.online = new ArrayList<>();
        setField(pl, net.minecraft.server.players.PlayerList.class, "players", pl.online);
        srv.stubPlayerList = pl;
        MapCommandStorage st = alloc(MapCommandStorage.class);
        st.map = new HashMap<>();
        srv.stubStorage = st;
        srv.stubRegistries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY).freeze();
        serversToClean.add(srv);
        return srv;
    }

    private static Entity spawnObservingMarker(TestLevel lvl, EntityType<?> type, double x, double y, double z, String... tags) {
        Entity e = (type == EntityType.ARMOR_STAND) ? alloc(TestLivingEntity.class) : alloc(TestMarker.class);
        UUID uuid = UUID.randomUUID();
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", type);
        setField(e, Entity.class, "level", lvl);
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        ObservingTagSet obs = new ObservingTagSet(e, Set.of(tags));
        setField(e, Entity.class, "tags", obs);
        lvl.allEntities.add(e);
        lvl.byUuid.put(uuid, e);
        lvl.entityIndex.onEntityAdded(e);
        return e;
    }

    private static ExecutionContext<CommandSourceStack> newExecCtx() {
        //? if >=1.21.2 {
        return new ExecutionContext<>(1000, 100, Profiler.get());
        //? } else {
        //return new ExecutionContext<>(1000, 100, InactiveProfiler.INSTANCE);
        //? }
    }

    // =========================================================================
    // 1. 512+ Tag Bitset, Driving-Bucket Skip Flags & Lazy Nearest Tie-Breaking
    // =========================================================================

    @Test
    void testSelector512TagsDrivingSkipFlagsAndNearestTieBreaking() {
        TurboConfig.setEntityIndexEnabled(true);
        StubServer srv = newStubServer();
        IndexedTestScoreboard sb = new IndexedTestScoreboard(srv);
        srv.stubScoreboard = sb;
        TestLevel lvl = newIndexedLevel(srv, sb);
        srv.allLevels.add(lvl);

        // Seed 300 padding tags so subsequent tags get IDs >= 300 (overflow extraTagBits path!)
        Entity pad = spawnObservingMarker(lvl, EntityType.MARKER, 1000, 0, 0);
        for (int i = 0; i < 300; i++) {
            pad.getTags().add("pad_" + i);
        }
        assertTrue(lvl.entityIndex.getTagId("pad_299") >= 256);

        Entity hiKeep = spawnObservingMarker(lvl, EntityType.MARKER, 5, 0, 0, "hi_req");
        Entity hiDrop = spawnObservingMarker(lvl, EntityType.MARKER, 6, 0, 0, "hi_req", "hi_excl");
        Entity hiOtherType = spawnObservingMarker(lvl, EntityType.ARMOR_STAND, 7, 0, 0, "hi_req");
        assertTrue(((ObservingTagSet) hiKeep.getTags()).isFastBitsetReady(lvl.entityIndex));
        assertTrue(((ObservingTagSet) hiDrop.getTags()).isFastBitsetReady(lvl.entityIndex));

        // 1a. Single high-ID required tag (SKIP_ALL_TAGS)
        SelectorPlan planReqOnly = SelectorPlan.parse("@e[tag=hi_req]");
        List<Entity> reqOnly = SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, planReqOnly, true);
        assertEquals(List.of(hiKeep, hiDrop, hiOtherType), reqOnly);
        assertEquals(3, SelectorRuntimeOps.countEntities(lvl, null, 0, 0, 0, planReqOnly));

        // 1b. High-ID required + high-ID excluded tag (SKIP_REQUIRED_TAGS + overflow exclusion!)
        SelectorPlan planReqExcl = SelectorPlan.parse("@e[tag=hi_req,tag=!hi_excl]");
        assertEquals(List.of(hiKeep, hiOtherType),
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, planReqExcl, true));

        // 1c. Positive type + high-ID required tag (SKIP_POSITIVE_TYPE or tag driving!)
        SelectorPlan planTypeAndTag = SelectorPlan.parse("@e[type=minecraft:marker,tag=hi_req,tag=!hi_excl]");
        assertEquals(List.of(hiKeep),
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, planTypeAndTag, true));

        // 1d. sort=nearest & sort=furthest exact distSq tie-breaking with OUT-OF-ORDER TagBucket!
        // Create 25 markers added in ascending trackingOrder (0..24):
        //   - 5 at origin (d == 0.0, exact zero-distance tie!)
        //   - 18 at (10, 0, 0) (dSq == 100.0, triggers both top-K and >16 merge sort!)
        //   - 2 at (50, 0, 0) (furthest tie!)
        List<Entity> zeroTie = new ArrayList<>();
        List<Entity> midTie = new ArrayList<>();
        List<Entity> farTie = new ArrayList<>();
        List<Entity> allTie = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Entity e = spawnObservingMarker(lvl, EntityType.MARKER, 0, 0, 0);
            zeroTie.add(e);
            allTie.add(e);
        }
        for (int i = 0; i < 18; i++) {
            Entity e = spawnObservingMarker(lvl, EntityType.MARKER, 10, 0, 0);
            midTie.add(e);
            allTie.add(e);
        }
        for (int i = 0; i < 2; i++) {
            Entity e = spawnObservingMarker(lvl, EntityType.MARKER, 50, 0, 0);
            farTie.add(e);
            allTie.add(e);
        }
        // Tag in REVERSE trackingOrder so TagBucket is completely reversed!
        for (int i = allTie.size() - 1; i >= 0; i--) {
            allTie.get(i).getTags().add("tie_pool");
        }

        // SingleEntityStream (limit=1, sort=nearest) -> must break d==0.0 tie to zeroTie[0]
        SelectorPlan nearest1 = SelectorPlan.parse("@e[tag=tie_pool,sort=nearest,limit=1]");
        assertSame(zeroTie.get(0), SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 0, 0, nearest1));

        // SingleEntityStream (limit=1, sort=furthest) -> must break dSq==2500 tie to farTie[0]
        SelectorPlan furthest1 = SelectorPlan.parse("@e[tag=tie_pool,sort=furthest,limit=1]");
        assertSame(farTie.get(0), SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 0, 0, furthest1));

        // Top-K (limit=3, sort=nearest) crossing tie boundary -> exact [zeroTie[0], zeroTie[1], zeroTie[2]]
        SelectorPlan nearest3 = SelectorPlan.parse("@e[tag=tie_pool,sort=nearest,limit=3]");
        assertEquals(zeroTie.subList(0, 3),
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, nearest3, true));

        // Full >16 merge sort (limit=20, sort=nearest) -> 5 zeroTie + first 15 midTie in exact tracking order!
        SelectorPlan nearest20 = SelectorPlan.parse("@e[tag=tie_pool,sort=nearest,limit=20]");
        List<Entity> expected20 = new ArrayList<>();
        expected20.addAll(zeroTie);
        expected20.addAll(midTie.subList(0, 15));
        assertEquals(expected20,
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, nearest20, true));

        // Full sort=furthest (no limit) -> 2 farTie (in tracking order), 18 midTie (in tracking order), 5 zeroTie!
        SelectorPlan furthestAll = SelectorPlan.parse("@e[tag=tie_pool,sort=furthest]");
        List<Entity> expectedFurthest = new ArrayList<>();
        expectedFurthest.addAll(farTie);
        expectedFurthest.addAll(midTie);
        expectedFurthest.addAll(zeroTie);
        assertEquals(expectedFurthest,
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, furthestAll, true));

        // Verify TagBucket itself was NOT needlessly sorted by sort=nearest/furthest!
        Entity[] rawAfterNearest = lvl.entityIndex.tagBucketArray("tie_pool", false);
        assertNotNull(rawAfterNearest);
        assertSame(allTie.get(allTie.size() - 1), rawAfterNearest[0],
                "sort=nearest/furthest MUST skip TagBucket full-bucket tracking-order sort!");
    }

    // =========================================================================
    // 2. MacroCmdPic Direct Zero-ExecutionContext Dispatch & Bounded 256 LRU
    // =========================================================================

    @Test
    void testMacroCmdPicDirectFunctionDispatchAndBoundedLru() {
        StubServer srv = newStubServer();
        IndexedTestScoreboard sb = new IndexedTestScoreboard(srv);
        srv.stubScoreboard = sb;
        Objective accObj = sb.addObjective("acc", ObjectiveCriteria.DUMMY,
                Component.literal("acc"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        TestLevel lvl = newIndexedLevel(srv, sb);
        srv.allLevels.add(lvl);

        AtomicInteger fallbackDynCalls = new AtomicInteger();
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(Commands.literal("dyn_echo")
                .then(Commands.argument("n", IntegerArgumentType.integer())
                        .executes(c -> {
                            fallbackDynCalls.incrementAndGet();
                            return IntegerArgumentType.getInteger(c, "n");
                        })));
        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", disp);
        srv.stubCommands = cmds;

        CommandSourceStack gls = makeSource(lvl, srv, null, CommandSource.NULL, 2, true);
        StubFunctionManager fnMgr = alloc(StubFunctionManager.class);
        fnMgr.gameLoopSender = gls;
        srv.stubFunctions = fnMgr;

        // Register real JIT-compiled callees in ServerJitManager
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ResourceId plainId = ResourceId.parse("test:plain_ret");
        ResourceId macroId = ResourceId.parse("test:macro_cb");
        var plainMcId = McIds.toMcId(plainId);
        var macroMcId = McIds.toMcId(macroId);

        FunctionSourceCapture.record(plainMcId, List.of(
                "scoreboard players add #cnt acc 1",
                "return 42"
        ));
        FunctionSourceCapture.record(macroMcId, List.of(
                "$scoreboard players add #sum acc $(v)",
                "return 7"
        ));

        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> fnMap = Map.of(
                plainMcId, stubFn(plainMcId),
                macroMcId, stubFn(macroMcId));
        setField(lib, ServerFunctionLibrary.class, "functions", fnMap);
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(lib);
        assertNotNull(mgr.runtime().compileNow(plainId, false));
        assertNotNull(mgr.runtime().compileNow(macroId, true));

        // Seed storage coco:storage matching Ascension coco:storage/forloop_array shape
        CompoundTag dataTag = new CompoundTag();
        dataTag.putInt("data", 1);
        dataTag.putInt("v", 5);
        CompoundTag forloop = new CompoundTag();
        forloop.put("data", dataTag);
        CompoundTag root = new CompoundTag();
        root.put("forloop_array", forloop);
        root.put("bad", IntTag.valueOf(123));
        CompoundTag cocoRoot = new CompoundTag();
        cocoRoot.put("root", root);
        srv.stubStorage.set(McIds.parse("coco:storage"), cocoRoot);

        CompoundTag rootArgs = new CompoundTag();
        rootArgs.putInt("v", 9);
        srv.stubStorage.set(McIds.parse("coco:root_args"), rootArgs);

        // Permission guard check: level < 2 MUST reject direct plan!
        CommandSourceStack lowPerm = makeSource(lvl, srv, null, CommandSource.NULL, 0, true);
        assertNull(CommandDispatchRuntimeOps.tryParseDirectMacroFunctionPlan(
                "execute if data storage coco:storage root.forloop_array.data.data run function test:macro_cb with storage coco:storage root.forloop_array.data",
                lowPerm, mgr.caches()));
        // Multi-match with-path (e.g. arr[]) MUST reject direct plan and defer to Brigadier!
        assertNull(CommandDispatchRuntimeOps.tryParseDirectMacroFunctionPlan(
                "function test:macro_cb with storage coco:storage root.arr[]",
                gls, mgr.caches()));

        JitExecState st = new JitExecState();
        st.reset(5000, 100, false);
        st.runtimeHost = mgr;
        st.baseSource = gls;
        st.matLevel = lvl;

        MacroTemplateSlot cmdSlot = new MacroTemplateSlot("$(cmd)", List.of("cmd"));
        CommandDispatchRuntimeOps.LinkedMacroSlot linked =
                (CommandDispatchRuntimeOps.LinkedMacroSlot) CommandDispatchRuntimeOps.linkConstPoolEntry(cmdSlot);

        // 2a. Bare `function test:plain_ret`
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{"function test:plain_ret"}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(42, st.lastResult);
        assertEquals(1, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#cnt"), accObj).value());
        assertNotNull(linked.lastPicHit.directPlan());

        // 2b. `function test:macro_cb with storage coco:storage root.forloop_array.data`
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"),
                new Object[]{"function test:macro_cb with storage coco:storage root.forloop_array.data"},
                List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(5, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        // 2c. Exact Ascension loop command: `execute if data storage ... run function ... with storage ...`
        String ascensionCmd =
                "execute if data storage coco:storage root.forloop_array.data.data run function test:macro_cb with storage coco:storage root.forloop_array.data";
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{ascensionCmd}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());
        assertNotNull(linked.lastPicHit.directPlan());
        assertTrue(linked.lastPicHit.directPlan().sameStorage(), "Shared cond/with storage must reuse single lookup");

        // Second hit exercises L1 lastPicHit fast path
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{ascensionCmd}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(15, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        // Remove condition path -> must short-circuit cleanly (lastSuccess=false, lastResult=0, 1 quota deducted!)
        dataTag.remove("data");
        int quotaBefore = st.remainingQuota;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{ascensionCmd}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(quotaBefore - 1, st.remainingQuota);
        assertEquals(15, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        // 2d. `execute unless data storage ... run function test:plain_ret`
        String unlessCmd = "execute unless data storage coco:storage root.forloop_array.data.data run function test:plain_ret";
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{unlessCmd}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(42, st.lastResult);
        assertEquals(2, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#cnt"), accObj).value());

        // Restore data.data -> unless must now fail cleanly
        dataTag.putInt("data", 1);
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{unlessCmd}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(2, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#cnt"), accObj).value());

        // 2e. `with storage` missing path & non-compound value (silent) + omitted path (root compound)
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"),
                new Object[]{"function test:macro_cb with storage coco:storage root.missing"}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"),
                new Object[]{"function test:macro_cb with storage coco:storage root.bad"}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"),
                new Object[]{"function test:macro_cb with storage coco:root_args"}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(24, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        // 2f. Zero-quota exhaustion stops direct dispatch cleanly
        st.remainingQuota = 0;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{"function test:plain_ret"}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(2, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#cnt"), accObj).value());

        // 2g. Bounded 256-entry LRU: 80 entries all fit without thrashing, 300 entries cap at 256!
        st.remainingQuota = 10_000;
        MacroTemplateSlot lruSlot = new MacroTemplateSlot("$(cmd)", List.of("cmd"));
        CommandDispatchRuntimeOps.LinkedMacroSlot lruLinked =
                (CommandDispatchRuntimeOps.LinkedMacroSlot) CommandDispatchRuntimeOps.linkConstPoolEntry(lruSlot);
        for (int i = 0; i < 80; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    st, lvl, lruLinked, List.of("cmd"), new Object[]{"dyn_echo " + i}, List.of("cmd"));
            assertTrue(st.lastSuccess);
            assertEquals(i, st.lastResult);
        }
        assertTrue(lruLinked.hasLru, "PIC >8 entries must promote to bounded LRU map");
        assertEquals(80, lruLinked.picSize());

        for (int i = 80; i < 300; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    st, lvl, lruLinked, List.of("cmd"), new Object[]{"dyn_echo " + i}, List.of("cmd"));
            assertTrue(st.lastSuccess);
            assertEquals(i, st.lastResult);
        }
        assertEquals(CommandDispatchRuntimeOps.MACRO_CMD_PIC_MAX, lruLinked.picSize(),
                "MacroCmdPic LRU MUST cap strictly at MACRO_CMD_PIC_MAX (256)");
        assertEquals(300, fallbackDynCalls.get());
    }

    private static CommandFunction<CommandSourceStack> stubFn(net.minecraft.resources.Identifier mcId) {
        return new CommandFunction<>() {
            @Override public net.minecraft.resources.Identifier id() { return mcId; }
            //? if >=1.20.5 {
            @Override public InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args, CommandDispatcher<CommandSourceStack> d) { return null; }
            //? } else {
            //@Override public InstantiatedFunction<CommandSourceStack> instantiate(
            //        CompoundTag args, CommandDispatcher<CommandSourceStack> d, CommandSourceStack s) { return null; }
            //? }
        };
    }

    // =========================================================================
    // 3. DirectNativeLeaf Fast Paths (attribute, clear, effect give)
    // =========================================================================

    @Test
    void testDirectNativeLeafAttributeClearAndEffectParity() {
        StubServer srv = newStubServer();
        IndexedTestScoreboard sb = new IndexedTestScoreboard(srv);
        srv.stubScoreboard = sb;
        TestLevel lvl = newIndexedLevel(srv, sb);
        srv.allLevels.add(lvl);

        CommandBuildContext buildCtx = Commands.createValidationContext(VanillaRegistries.createLookup());
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        AttributeCommand.register(disp, buildCtx);
        ClearInventoryCommands.register(disp, buildCtx);
        EffectCommands.register(disp, buildCtx);
        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "dispatcher", disp);
        srv.stubCommands = cmds;

        CommandSourceStack silentAdmin = makeSource(lvl, srv, null, CommandSource.NULL, 2, true);
        List<String> failures = new ArrayList<>();
        CommandSource recordingOut = new CommandSource() {
            @Override public void sendSystemMessage(Component msg) { failures.add(msg.getString()); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        CommandSourceStack loudAdmin = makeSource(lvl, srv, null, recordingOut, 2, false);
        StubFunctionManager fnMgr = alloc(StubFunctionManager.class);
        fnMgr.gameLoopSender = silentAdmin;
        srv.stubFunctions = fnMgr;

        // Prepare LivingEntity (with AttributeMap & effect recorder), Marker (non-living), and TestServerPlayer (inventory)
        TestLivingEntity living = alloc(TestLivingEntity.class);
        UUID livingUuid = UUID.randomUUID();
        setField(living, TestLivingEntity.class, "appliedEffects", new ArrayList<>());
        setField(living, Entity.class, "id", nextEntityId++);
        setField(living, Entity.class, "uuid", livingUuid);
        setField(living, Entity.class, "stringUUID", livingUuid.toString());
        setField(living, Entity.class, "type", EntityType.ARMOR_STAND);
        setField(living, Entity.class, "level", lvl);
        setField(living, Entity.class, "position", Vec3.ZERO);
        setField(living, LivingEntity.class, "attributes", new AttributeMap(LivingEntity.createLivingAttributes().build()));

        Entity nonLiving = spawnObservingMarker(lvl, EntityType.MARKER, 0, 0, 0);

        TestServerPlayer player = alloc(TestServerPlayer.class);
        TestInventory inv = alloc(TestInventory.class);
        inv.items = new ArrayList<>(List.of(new ItemStack(Items.STONE, 5), new ItemStack(Items.DIRT, 2)));
        TestInventoryMenu menu = alloc(TestInventoryMenu.class);
        player.testInv = inv;
        UUID playerUuid = UUID.randomUUID();
        setField(player, Entity.class, "id", nextEntityId++);
        setField(player, Entity.class, "uuid", playerUuid);
        setField(player, Entity.class, "stringUUID", playerUuid.toString());
        setField(player, Entity.class, "type", EntityType.PLAYER);
        setField(player, Entity.class, "level", lvl);
        setField(player, Entity.class, "position", Vec3.ZERO);
        setField(player, net.minecraft.world.entity.player.Player.class, "inventory", inv);
        setField(player, net.minecraft.world.entity.player.Player.class, "inventoryMenu", menu);
        setField(player, net.minecraft.world.entity.player.Player.class, "containerMenu", menu);
        lvl.levelPlayers.add(player);
        srv.stubPlayerList.online.add(player);

        JitExecState st = new JitExecState();
        st.reset(1000, 100, false);
        st.baseSource = silentAdmin;
        st.matLevel = lvl;
        st.executionContext = newExecCtx();

        String maxHealthAttr =
                //? if >=1.21.2 {
                "minecraft:max_health";
                //? } else {
                //"minecraft:generic.max_health";
                //? }

        // 3a. attribute get / base get / base set
        var attrGet = linkVanilla(disp, silentAdmin, "attribute @s " + maxHealthAttr + " get 10");
        var attrBaseSet = linkVanilla(disp, silentAdmin, "attribute @s " + maxHealthAttr + " base set 30.0");
        var attrBaseGet = linkVanilla(disp, silentAdmin, "attribute @s " + maxHealthAttr + " base get 10");
        assertNotNull(attrGet.directNativeLeaf);
        assertNotNull(attrBaseSet.directNativeLeaf);
        assertNotNull(attrBaseGet.directNativeLeaf);

        st.matExecutor = living;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrBaseSet, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrBaseGet, false);
        assertTrue(st.lastSuccess);
        assertEquals(300, st.lastResult);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrGet, false);
        assertTrue(st.lastSuccess);
        assertEquals(300, st.lastResult);

        // Non-living entity fails cleanly without throwing when silent
        st.matExecutor = nonLiving;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrGet, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // Non-silent caller falls back to Vanilla and delivers error message!
        st.baseSource = loudAdmin;
        st.invalidateCssCache();
        failures.clear();
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrGet, false);
        assertFalse(st.lastSuccess);
        assertFalse(failures.isEmpty(), "Non-silent DirectNativeLeaf fallback must emit Vanilla failure message");
        st.baseSource = silentAdmin;
        st.invalidateCssCache();

        //? if >=1.21 {
        // 3b. attribute modifier add / value get / remove
        var modAdd = linkVanilla(disp, silentAdmin,
                "attribute @s " + maxHealthAttr + " modifier add test:bonus 4.5 add_value");
        var modValGet = linkVanilla(disp, silentAdmin,
                "attribute @s " + maxHealthAttr + " modifier value get test:bonus 10");
        var modRem = linkVanilla(disp, silentAdmin,
                "attribute @s " + maxHealthAttr + " modifier remove test:bonus");
        assertNotNull(modAdd.directNativeLeaf);
        assertNotNull(modValGet.directNativeLeaf);
        assertNotNull(modRem.directNativeLeaf);

        st.matExecutor = living;
        // Absent modifier value get -> silent false/0
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modValGet, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // First add succeeds -> 1
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modAdd, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);

        // Duplicate add -> silent false/0 without throwing
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modAdd, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // Present modifier value get * 10 -> 45
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modValGet, false);
        assertTrue(st.lastSuccess);
        assertEquals(45, st.lastResult);

        // Remove -> true/1, then second remove -> false/0
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modRem, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modRem, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        //? }

        // 3c. effect give (seconds, infinite, hideParticles polarity, rejection)
        var effSec = linkVanilla(disp, silentAdmin, "effect give @s minecraft:speed 10 1 true");
        var effInf = linkVanilla(disp, silentAdmin, "effect give @s minecraft:speed infinite 2 false");
        assertNotNull(effSec.directNativeLeaf);
        assertNotNull(effInf.directNativeLeaf);

        st.matExecutor = living;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, effSec, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(1, living.appliedEffects.size());
        assertEquals(200, living.appliedEffects.get(0).getDuration());
        assertEquals(1, living.appliedEffects.get(0).getAmplifier());
        assertFalse(living.appliedEffects.get(0).isVisible(), "hideParticles=true MUST set showParticles=false");

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, effInf, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(-1, living.appliedEffects.get(1).getDuration());
        assertEquals(2, living.appliedEffects.get(1).getAmplifier());
        assertTrue(living.appliedEffects.get(1).isVisible(), "hideParticles=false MUST set showParticles=true");

        living.rejectEffects = true;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, effSec, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // 3d. clear (count-only maxCount=0, partial remove, full clear, 0-match failure)
        var clearCount = linkVanilla(disp, silentAdmin, "clear @s minecraft:stone 0");
        var clearTwo = linkVanilla(disp, silentAdmin, "clear @s minecraft:stone 2");
        var clearAll = linkVanilla(disp, silentAdmin, "clear");
        assertNotNull(clearCount.directNativeLeaf);
        assertNotNull(clearTwo.directNativeLeaf);
        assertNotNull(clearAll.directNativeLeaf);

        st.matExecutor = player;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearCount, false);
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);
        assertEquals(5, inv.items.get(0).getCount(), "maxCount=0 MUST count without removing");

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearTwo, false);
        assertTrue(st.lastSuccess);
        assertEquals(2, st.lastResult);
        assertEquals(3, inv.items.get(0).getCount());

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearAll, false);
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult); // 3 stone + 2 dirt
        assertTrue(menu.broadcastCount >= 3);
        assertTrue(menu.slotsChangedCount >= 3);

        // Empty inventory -> silent false/0
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearAll, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
    }

    private static CommandDispatchRuntimeOps.LinkedVanillaAction linkVanilla(
            CommandDispatcher<CommandSourceStack> disp, CommandSourceStack src, String cmd
    ) {
        var parsed = disp.parse(cmd, src);
        assertNull(Commands.getParseException(parsed), "Failed to parse command: " + cmd);
        ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElse(null);
        assertNotNull(chain, "Failed to flatten command: " + cmd);
        VanillaCommandPayload payload = new VanillaCommandPayload(null, chain, cmd, false);
        return (CommandDispatchRuntimeOps.LinkedVanillaAction) CommandDispatchRuntimeOps.linkConstPoolEntry(payload);
    }

    // =========================================================================
    // 4. ScoreRuntimeOps.scoreOpComplex Linked Objective Cache & Single-Holder Fast Paths
    // =========================================================================

    @Test
    void testScoreOpComplexLinkedObjectiveCacheAndSingleHolderFastPaths() {
        StubServer srv = newStubServer();
        IndexedTestScoreboard sb = new IndexedTestScoreboard(srv);
        srv.stubScoreboard = sb;
        Objective objA = sb.addObjective("a", ObjectiveCriteria.DUMMY,
                Component.literal("a"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective objB = sb.addObjective("b", ObjectiveCriteria.DUMMY,
                Component.literal("b"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        TestLevel lvl = newIndexedLevel(srv, sb);
        srv.allLevels.add(lvl);
        Entity self = spawnObservingMarker(lvl, EntityType.MARKER, 0, 0, 0);

        ScoreSlot selfA = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "a", true);
        ScoreSlot selfB = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "b", true);
        ScoreSlot fakeB = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#k"), "b", true);

        // ScoreRuntimeOps.linkConstPoolEntry wraps static non-Selected ScoreSlot & Load(Score)
        Object linkedSelfA = ScoreRuntimeOps.linkConstPoolEntry(selfA);
        Object linkedSelfBLoad = ScoreRuntimeOps.linkConstPoolEntry(
                new Expr.Load(new StateLoc.Score(selfB), ValueType.INT));
        Object linkedFakeBLoad = ScoreRuntimeOps.linkConstPoolEntry(
                new Expr.Load(new StateLoc.Score(fakeB), ValueType.INT));
        assertInstanceOf(SelectorRuntimeOps.LinkedScoreSlot.class, linkedSelfA);
        assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoadExpr.class, linkedSelfBLoad);
        assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoadExpr.class, linkedFakeBLoad);
        // SelectorRuntimeOps.linkConstPoolEntry still leaves named ScoreSlot untouched (RuntimeBridgeIntegrationTest parity)
        assertSame(fakeB, SelectorRuntimeOps.linkConstPoolEntry(ServerRuntimeCaches.forLevel(lvl), fakeB));

        // Seed scores: @s.a = 10, @s.b = 3, #k.b = 4
        sb.getOrCreatePlayerScore(self, objA).set(10);
        sb.getOrCreatePlayerScore(self, objB).set(3);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#k"), objB).set(4);

        JitExecState st = new JitExecState();
        st.reset(1000, 100, false);

        // Warm call populates 1-slot LinkedScoreSlot Objective cache
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.ADD.ordinal(), linkedSelfBLoad, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(13, st.lastResult);

        // Hot @s OP @s calls must hit 1-slot Objective cache (0 sb.getObjective calls!)
        int objCallsBefore = sb.getObjectiveCalls;
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.MUL.ordinal(), linkedSelfBLoad, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(39, st.lastResult);

        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.SWAP.ordinal(), linkedSelfBLoad, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(3, st.lastResult);
        assertEquals(39, sb.getPlayerScoreInfo(self, objB).value());

        // @s OP #k (single-entity x single-named fast path)
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.ADD.ordinal(), linkedFakeBLoad, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(objCallsBefore, sb.getObjectiveCalls,
                "Warm linked ScoreSlot must hit 1-slot Objective cache with 0 sb.getObjective calls");

        // DIV / MOD by 0 on @s OP @s fails cleanly without mutating @s.a
        sb.getOrCreatePlayerScore(self, objB).set(0);
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.DIV.ordinal(), linkedSelfBLoad, null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(7, sb.getPlayerScoreInfo(self, objA).value());

        // Non-score single-holder fast path: @s[scores={a=1..}] SUB 2
        SelectorPlan selfFilt = SelectorPlan.parse("@s[scores={a=1..}]");
        Object linkedFiltA = SelectorRuntimeOps.linkConstPoolEntry(
                ServerRuntimeCaches.forLevel(lvl),
                new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Selected(selfFilt), "a", true));
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedFiltA, ScoreArithKind.SUB.ordinal(), new Expr.Const(2, ValueType.INT), null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);

        // Objective removal bumps objGen -> linked 1-slot Objective cache invalidates immediately!
        sb.removeObjective(objA);
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.GET.ordinal(), new Expr.Const(0, ValueType.INT), null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
    }
}
