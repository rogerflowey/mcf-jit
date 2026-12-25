package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreArithKind;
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
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
//? }
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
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
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.profiling.Profiler;
import net.minecraft.world.Container;
import net.minecraft.world.effect.MobEffectInstance;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.ai.attributes.AttributeMap;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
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
 * MC 26.x parity tests for 512+ tag bitsets, lazy nearest tie-breaking, MacroCmdPic direct
 * zero-ExecutionContext dispatch + bounded 256 LRU, silent DirectNativeLeaf commands,
 * and ScoreRuntimeOps.scoreOpComplex linked objective cache + single-holder fast paths.
 */
class SelectorMacroCmdPicAndLeavesTest {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 5000;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    private static EntityType<?> etMarker() {
        //? if >=26.3 {
        return EntityTypes.MARKER;
        //? } else {
        //return EntityType.MARKER;
        //? }
    }

    private static EntityType<?> etArmorStand() {
        //? if >=26.3 {
        return EntityTypes.ARMOR_STAND;
        //? } else {
        //return EntityType.ARMOR_STAND;
        //? }
    }

    private static EntityType<?> etPlayer() {
        //? if >=26.3 {
        return EntityTypes.PLAYER;
        //? } else {
        //return EntityType.PLAYER;
        //? }
    }

    @BeforeAll
    static void bootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(DataComponentMap.EMPTY);
            }
        });
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(null);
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
        Map<Identifier, CompoundTag> map;

        MapCommandStorage() { super(null); }

        @Override
        public CompoundTag get(Identifier id) {
            CompoundTag found = map.get(id);
            return found != null ? found : new CompoundTag();
        }

        @Override
        public void set(Identifier id, CompoundTag tag) {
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
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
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
        @Override public ReloadableServerRegistries.Holder reloadableRegistries() {
            return new ReloadableServerRegistries.Holder(stubRegistries);
        }
        @Override public LevelBasedPermissionSet operatorUserPermissions() { return LevelBasedPermissionSet.OWNER; }
        @Override public LevelBasedPermissionSet getFunctionCompilationPermissions() { return LevelBasedPermissionSet.GAMEMASTER; }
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
        @Override public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) { return map.get(holderName); }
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
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public Iterable<Entity> getAllEntities() { return allEntities; }
        @Override public Entity getEntity(UUID uuid) { return byUuid.get(uuid); }
        @Override public List<ServerPlayer> players() { return levelPlayers; }
        @Override public RegistryAccess registryAccess() {
            return srv != null ? srv.registryAccess() : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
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

        TestInventory() { super(null, null); }

        //? if >=26.3 {
        @Override
        public int clearOrCountMatchingItems(Predicate<ItemStack> pred, boolean dryRun, int maxCount, Container craftSlots) {
            return clearOrCountImpl(pred, dryRun ? 0 : maxCount);
        }
        //? } else {
        //@Override
        //public int clearOrCountMatchingItems(Predicate<ItemStack> pred, int maxCount, Container craftSlots) {
        //    return clearOrCountImpl(pred, maxCount);
        //}
        //? }

        private int clearOrCountImpl(Predicate<ItemStack> pred, int maxCount) {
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
        LevelBasedPermissionSet perms = LevelBasedPermissionSet.forLevel(
                net.minecraft.server.permissions.PermissionLevel.byId(permLevel));
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                output, Vec3.ZERO, Vec2.ZERO, level, perms, Component.literal("test"), srv);
        if (entity != null) css = css.withEntity(entity);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        output, Vec3.ZERO, Vec2.ZERO, level, perms, "test", Component.literal("test"), srv, entity);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    private static Commands buildStubCommands(CommandDispatcher<CommandSourceStack> disp) {
        Commands cmds = alloc(Commands.class);
        //? if >=26.4 {
        setField(cmds, Commands.class, "parseBox", ParseBox.fromFullTree(disp));
        //? } else {
        //setField(cmds, Commands.class, "dispatcher", disp);
        //? }
        return cmds;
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
        Entity e = (type == etArmorStand()) ? alloc(TestLivingEntity.class) : alloc(TestMarker.class);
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

        Entity pad = spawnObservingMarker(lvl, etMarker(), 1000, 0, 0);
        for (int i = 0; i < 300; i++) {
            pad.entityTags().add("pad_" + i);
        }
        assertTrue(lvl.entityIndex.getTagId("pad_299") >= 256);

        Entity hiKeep = spawnObservingMarker(lvl, etMarker(), 5, 0, 0, "hi_req");
        Entity hiDrop = spawnObservingMarker(lvl, etMarker(), 6, 0, 0, "hi_req", "hi_excl");
        Entity hiOtherType = spawnObservingMarker(lvl, etArmorStand(), 7, 0, 0, "hi_req");
        assertTrue(((ObservingTagSet) hiKeep.entityTags()).isFastBitsetReady(lvl.entityIndex));
        assertTrue(((ObservingTagSet) hiDrop.entityTags()).isFastBitsetReady(lvl.entityIndex));

        SelectorPlan planReqOnly = SelectorPlan.parse("@e[tag=hi_req]");
        assertEquals(List.of(hiKeep, hiDrop, hiOtherType),
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, planReqOnly, true));
        assertEquals(3, SelectorRuntimeOps.countEntities(lvl, null, 0, 0, 0, planReqOnly));

        SelectorPlan planReqExcl = SelectorPlan.parse("@e[tag=hi_req,tag=!hi_excl]");
        assertEquals(List.of(hiKeep, hiOtherType),
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, planReqExcl, true));

        SelectorPlan planTypeAndTag = SelectorPlan.parse("@e[type=minecraft:marker,tag=hi_req,tag=!hi_excl]");
        assertEquals(List.of(hiKeep),
                SelectorRuntimeOps.selectEntitiesTyped(lvl, null, 0, 0, 0, planTypeAndTag, true));

        List<Entity> zeroTie = new ArrayList<>();
        List<Entity> midTie = new ArrayList<>();
        List<Entity> farTie = new ArrayList<>();
        List<Entity> allTie = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Entity e = spawnObservingMarker(lvl, etMarker(), 0, 0, 0);
            zeroTie.add(e);
            allTie.add(e);
        }
        for (int i = 0; i < 18; i++) {
            Entity e = spawnObservingMarker(lvl, etMarker(), 10, 0, 0);
            midTie.add(e);
            allTie.add(e);
        }
        for (int i = 0; i < 2; i++) {
            Entity e = spawnObservingMarker(lvl, etMarker(), 50, 0, 0);
            farTie.add(e);
            allTie.add(e);
        }
        for (int i = allTie.size() - 1; i >= 0; i--) {
            allTie.get(i).entityTags().add("tie_pool");
        }

        assertSame(zeroTie.get(0), SelectorRuntimeOps.selectSingleEntity(
                lvl, null, 0, 0, 0, SelectorPlan.parse("@e[tag=tie_pool,sort=nearest,limit=1]")));
        assertSame(farTie.get(0), SelectorRuntimeOps.selectSingleEntity(
                lvl, null, 0, 0, 0, SelectorPlan.parse("@e[tag=tie_pool,sort=furthest,limit=1]")));
        assertEquals(zeroTie.subList(0, 3), SelectorRuntimeOps.selectEntitiesTyped(
                lvl, null, 0, 0, 0, SelectorPlan.parse("@e[tag=tie_pool,sort=nearest,limit=3]"), true));

        List<Entity> expected20 = new ArrayList<>();
        expected20.addAll(zeroTie);
        expected20.addAll(midTie.subList(0, 15));
        assertEquals(expected20, SelectorRuntimeOps.selectEntitiesTyped(
                lvl, null, 0, 0, 0, SelectorPlan.parse("@e[tag=tie_pool,sort=nearest,limit=20]"), true));

        List<Entity> expectedFurthest = new ArrayList<>();
        expectedFurthest.addAll(farTie);
        expectedFurthest.addAll(midTie);
        expectedFurthest.addAll(zeroTie);
        assertEquals(expectedFurthest, SelectorRuntimeOps.selectEntitiesTyped(
                lvl, null, 0, 0, 0, SelectorPlan.parse("@e[tag=tie_pool,sort=furthest]"), true));

        Entity[] rawAfterNearest = lvl.entityIndex.smallestTagBucketArray(Set.of("tie_pool"), false);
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
        //? if >=26.4 {
        net.minecraft.server.commands.ScoreboardCommand.register(disp);
        //? } else {
        //var sbBuildCtx = Commands.createValidationContext(
        //        net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY));
        //net.minecraft.server.commands.ScoreboardCommand.register(disp, sbBuildCtx);
        //? }
        net.minecraft.server.commands.ReturnCommand.register(disp);
        disp.register(Commands.literal("dyn_echo")
                .then(Commands.argument("n", IntegerArgumentType.integer())
                        .executes(c -> {
                            fallbackDynCalls.incrementAndGet();
                            return IntegerArgumentType.getInteger(c, "n");
                        })));
        srv.stubCommands = buildStubCommands(disp);

        CommandSourceStack gls = makeSource(lvl, srv, null, CommandSource.NULL, 2, true);
        StubFunctionManager fnMgr = alloc(StubFunctionManager.class);
        fnMgr.gameLoopSender = gls;
        srv.stubFunctions = fnMgr;

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ResourceId plainId = ResourceId.parse("test:plain_ret");
        ResourceId macroId = ResourceId.parse("test:macro_cb");
        Identifier plainMcId = Identifier.fromNamespaceAndPath(plainId.namespace(), plainId.path());
        Identifier macroMcId = Identifier.fromNamespaceAndPath(macroId.namespace(), macroId.path());

        List<String> plainSrc = List.of(
                "scoreboard players add #cnt acc 1",
                "return 42"
        );
        List<String> macroSrc = List.of(
                "$scoreboard players add #sum acc $(v)",
                "return 7"
        );
        FunctionSourceCapture.record(plainMcId, plainSrc);
        FunctionSourceCapture.record(macroMcId, macroSrc);

        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        //? if >=26.4 {
        var parseCtx = new net.minecraft.commands.ParseContext.Simple(
                gls.permissions(),
                net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY),
                FeatureFlags.VANILLA_SET,
                net.minecraft.commands.arguments.ValidationWrapper.Provider.IMMEDIATE);
        CommandFunction<CommandSourceStack> plainFn = CommandFunction.fromLines(
                plainMcId, id -> reader -> srv.stubCommands.parseBox().parse(reader, parseCtx).unpack(), plainSrc);
        CommandFunction<CommandSourceStack> macroFn = CommandFunction.fromLines(
                macroMcId, id -> reader -> srv.stubCommands.parseBox().parse(reader, parseCtx).unpack(), macroSrc);
        //? } else {
        //CommandFunction<CommandSourceStack> plainFn = CommandFunction.fromLines(plainMcId, disp, gls, plainSrc);
        //CommandFunction<CommandSourceStack> macroFn = CommandFunction.fromLines(macroMcId, disp, gls, macroSrc);
        //? }
        Map<Identifier, CommandFunction<CommandSourceStack>> fnMap = Map.of(
                plainMcId, plainFn,
                macroMcId, macroFn);
        setField(lib, ServerFunctionLibrary.class, "functions", fnMap);
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(lib);
        assertNotNull(mgr.runtime().compileNow(plainId, false));
        assertNotNull(mgr.runtime().compileNow(macroId, true));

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
        srv.stubStorage.set(Identifier.parse("coco:storage"), cocoRoot);

        CompoundTag rootArgs = new CompoundTag();
        rootArgs.putInt("v", 9);
        srv.stubStorage.set(Identifier.parse("coco:root_args"), rootArgs);

        CommandSourceStack lowPerm = makeSource(lvl, srv, null, CommandSource.NULL, 0, true);
        assertNull(CommandDispatchRuntimeOps.tryParseDirectMacroFunctionPlan(
                "execute if data storage coco:storage root.forloop_array.data.data run function test:macro_cb with storage coco:storage root.forloop_array.data",
                lowPerm, mgr.caches()));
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

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{"function test:plain_ret"}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(42, st.lastResult);
        assertEquals(1, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#cnt"), accObj).value());
        assertNotNull(linked.lastPicHit.directPlan());

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"),
                new Object[]{"function test:macro_cb with storage coco:storage root.forloop_array.data"},
                List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(5, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        String ascensionCmd =
                "execute if data storage coco:storage root.forloop_array.data.data run function test:macro_cb with storage coco:storage root.forloop_array.data";
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{ascensionCmd}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());
        assertTrue(linked.lastPicHit.directPlan().sameStorage());

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{ascensionCmd}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(15, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        dataTag.remove("data");
        int quotaBefore = st.remainingQuota;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{ascensionCmd}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(quotaBefore - 1, st.remainingQuota);
        assertEquals(15, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), accObj).value());

        String unlessCmd = "execute unless data storage coco:storage root.forloop_array.data.data run function test:plain_ret";
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{unlessCmd}, List.of("cmd"));
        assertTrue(st.lastSuccess);
        assertEquals(42, st.lastResult);
        assertEquals(2, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#cnt"), accObj).value());

        dataTag.putInt("data", 1);
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{unlessCmd}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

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

        st.remainingQuota = 0;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, linked, List.of("cmd"), new Object[]{"function test:plain_ret"}, List.of("cmd"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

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
        assertTrue(lruLinked.hasLru);
        assertEquals(80, lruLinked.picSize());

        for (int i = 80; i < 300; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    st, lvl, lruLinked, List.of("cmd"), new Object[]{"dyn_echo " + i}, List.of("cmd"));
            assertTrue(st.lastSuccess);
            assertEquals(i, st.lastResult);
        }
        assertEquals(CommandDispatchRuntimeOps.MACRO_CMD_PIC_MAX, lruLinked.picSize());
        assertEquals(300, fallbackDynCalls.get());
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

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        //? if >=26.4 {
        AttributeCommand.register(disp);
        ClearInventoryCommands.register(disp);
        EffectCommands.register(disp);
        //? } else {
        //var buildCtx = Commands.createValidationContext(
        //        net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY));
        //AttributeCommand.register(disp, buildCtx);
        //ClearInventoryCommands.register(disp, buildCtx);
        //EffectCommands.register(disp, buildCtx);
        //? }
        srv.stubCommands = buildStubCommands(disp);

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

        TestLivingEntity living = alloc(TestLivingEntity.class);
        UUID livingUuid = UUID.randomUUID();
        setField(living, TestLivingEntity.class, "appliedEffects", new ArrayList<>());
        setField(living, Entity.class, "id", nextEntityId++);
        setField(living, Entity.class, "uuid", livingUuid);
        setField(living, Entity.class, "stringUUID", livingUuid.toString());
        setField(living, Entity.class, "type", etArmorStand());
        setField(living, Entity.class, "level", lvl);
        setField(living, Entity.class, "position", Vec3.ZERO);
        setField(living, LivingEntity.class, "attributes", new AttributeMap(LivingEntity.createLivingAttributes().build()));

        Entity nonLiving = spawnObservingMarker(lvl, etMarker(), 0, 0, 0);

        TestServerPlayer player = alloc(TestServerPlayer.class);
        TestInventory inv = alloc(TestInventory.class);
        inv.items = new ArrayList<>(List.of(new ItemStack(Items.STONE, 5), new ItemStack(Items.DIRT, 2)));
        TestInventoryMenu menu = alloc(TestInventoryMenu.class);
        player.testInv = inv;
        UUID playerUuid = UUID.randomUUID();
        setField(player, Entity.class, "id", nextEntityId++);
        setField(player, Entity.class, "uuid", playerUuid);
        setField(player, Entity.class, "stringUUID", playerUuid.toString());
        setField(player, Entity.class, "type", etPlayer());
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
        st.executionContext = new ExecutionContext<>(1000, 100, Profiler.get());

        var attrGet = linkVanilla(srv, silentAdmin, "attribute @s minecraft:max_health get 10");
        var attrBaseSet = linkVanilla(srv, silentAdmin, "attribute @s minecraft:max_health base set 30.0");
        var attrBaseGet = linkVanilla(srv, silentAdmin, "attribute @s minecraft:max_health base get 10");
        var modAdd = linkVanilla(srv, silentAdmin, "attribute @s minecraft:max_health modifier add test:bonus 4.5 add_value");
        var modValGet = linkVanilla(srv, silentAdmin, "attribute @s minecraft:max_health modifier value get test:bonus 10");
        var modRem = linkVanilla(srv, silentAdmin, "attribute @s minecraft:max_health modifier remove test:bonus");
        assertNotNull(attrGet.directNativeLeaf());
        assertNotNull(attrBaseSet.directNativeLeaf());
        assertNotNull(attrBaseGet.directNativeLeaf());
        assertNotNull(modAdd.directNativeLeaf());
        assertNotNull(modValGet.directNativeLeaf());
        assertNotNull(modRem.directNativeLeaf());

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

        st.matExecutor = nonLiving;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrGet, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        st.baseSource = loudAdmin;
        st.invalidateCssCache();
        failures.clear();
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, attrGet, false);
        assertFalse(st.lastSuccess);
        assertFalse(failures.isEmpty());
        st.baseSource = silentAdmin;
        st.invalidateCssCache();

        st.matExecutor = living;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modValGet, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modAdd, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modAdd, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modValGet, false);
        assertTrue(st.lastSuccess);
        assertEquals(45, st.lastResult);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, modRem, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);

        var effSec = linkVanilla(srv, silentAdmin, "effect give @s minecraft:speed 10 1 true");
        var effInf = linkVanilla(srv, silentAdmin, "effect give @s minecraft:speed infinite 2 false");
        assertNotNull(effSec.directNativeLeaf());
        assertNotNull(effInf.directNativeLeaf());

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, effSec, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(200, living.appliedEffects.get(0).getDuration());
        assertEquals(1, living.appliedEffects.get(0).getAmplifier());
        assertFalse(living.appliedEffects.get(0).isVisible());

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, effInf, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(-1, living.appliedEffects.get(1).getDuration());
        assertEquals(2, living.appliedEffects.get(1).getAmplifier());
        assertTrue(living.appliedEffects.get(1).isVisible());

        living.rejectEffects = true;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, effSec, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        var clearCount = linkVanilla(srv, silentAdmin, "clear @s minecraft:stone 0");
        var clearTwo = linkVanilla(srv, silentAdmin, "clear @s minecraft:stone 2");
        var clearAll = linkVanilla(srv, silentAdmin, "clear");
        assertNotNull(clearCount.directNativeLeaf());
        assertNotNull(clearTwo.directNativeLeaf());
        assertNotNull(clearAll.directNativeLeaf());

        st.matExecutor = player;
        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearCount, false);
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);
        assertEquals(5, inv.items.get(0).getCount());

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearTwo, false);
        assertTrue(st.lastSuccess);
        assertEquals(2, st.lastResult);
        assertEquals(3, inv.items.get(0).getCount());

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearAll, false);
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);
        assertTrue(menu.broadcastCount >= 2);
        assertTrue(menu.slotsChangedCount >= 2);

        CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, clearAll, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
    }

    private static CommandDispatchRuntimeOps.LinkedVanillaAction linkVanilla(
            MinecraftServer srv, CommandSourceStack src, String cmd
    ) {
        ContextChain<CommandSourceStack> chain;
        try {
            //? if >=26.4 {
            chain = srv.getCommands().parseBox().parse(cmd, ParseContext.of(src)).unpack();
            //? } else {
            //var parsed = srv.getCommands().getDispatcher().parse(cmd, src);
            //assertNull(Commands.getParseException(parsed), "Failed to parse command: " + cmd);
            //chain = ContextChain.tryFlatten(parsed.getContext().build(cmd)).orElse(null);
            //? }
        } catch (Exception ex) {
            throw new RuntimeException("Failed to parse command: " + cmd, ex);
        }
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
        Entity self = spawnObservingMarker(lvl, etMarker(), 0, 0, 0);

        ScoreSlot selfA = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "a", true);
        ScoreSlot selfB = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "b", true);
        ScoreSlot fakeB = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#k"), "b", true);

        Object linkedSelfA = ScoreRuntimeOps.linkConstPoolEntry(selfA);
        Object linkedSelfBLoad = ScoreRuntimeOps.linkConstPoolEntry(
                new Expr.Load(new StateLoc.Score(selfB), ValueType.INT));
        Object linkedFakeBLoad = ScoreRuntimeOps.linkConstPoolEntry(
                new Expr.Load(new StateLoc.Score(fakeB), ValueType.INT));
        assertInstanceOf(SelectorRuntimeOps.LinkedScoreSlot.class, linkedSelfA);
        assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoadExpr.class, linkedSelfBLoad);
        assertInstanceOf(SelectorRuntimeOps.LinkedScoreLoadExpr.class, linkedFakeBLoad);
        assertSame(fakeB, SelectorRuntimeOps.linkConstPoolEntry(ServerRuntimeCaches.forLevel(lvl), fakeB));

        sb.getOrCreatePlayerScore(self, objA).set(10);
        sb.getOrCreatePlayerScore(self, objB).set(3);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#k"), objB).set(4);

        JitExecState st = new JitExecState();
        st.reset(1000, 100, false);

        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.ADD.ordinal(), linkedSelfBLoad, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(13, st.lastResult);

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

        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.ADD.ordinal(), linkedFakeBLoad, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(7, st.lastResult);
        assertEquals(objCallsBefore, sb.getObjectiveCalls);

        sb.getOrCreatePlayerScore(self, objB).set(0);
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.DIV.ordinal(), linkedSelfBLoad, null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
        assertEquals(7, sb.getPlayerScoreInfo(self, objA).value());

        SelectorPlan selfFilt = SelectorPlan.parse("@s[scores={a=1..}]");
        Object linkedFiltA = SelectorRuntimeOps.linkConstPoolEntry(
                ServerRuntimeCaches.forLevel(lvl),
                new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Selected(selfFilt), "a", true));
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedFiltA, ScoreArithKind.SUB.ordinal(), new Expr.Const(2, ValueType.INT), null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);

        sb.removeObjective(objA);
        ScoreRuntimeOps.scoreOpComplex(st, lvl, self, 0, 0, 0,
                linkedSelfA, ScoreArithKind.GET.ordinal(), new Expr.Const(0, ValueType.INT), null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);
    }
}
