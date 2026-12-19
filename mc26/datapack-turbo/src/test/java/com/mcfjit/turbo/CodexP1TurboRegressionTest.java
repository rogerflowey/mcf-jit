package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.InventoryChangeTriggerIndex;
import com.mcfjit.turbo.advancement.PlayerTriggerIndex;
import com.mcfjit.turbo.advancement.TriggerEntry;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.entity.EntitySelectorFastPath;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.advancements.predicates.DataComponentMatchers;
import net.minecraft.advancements.triggers.InventoryChangeTrigger;
import net.minecraft.advancements.triggers.PlayerTrigger;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
//? if <26.3 {
//import net.minecraft.advancements.CriterionTrigger;
//? }
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.Marker;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for Codex P1 multi-server isolation fixes in {@code mc26/datapack-turbo}
 * (B-P1-02 &amp; B-P1-05) across MC 26.1.2, 26.3, and 26.4.1.
 */
class CodexP1TurboRegressionTest {

    private static Unsafe UNSAFE;
    private static AdvancementHolder DUMMY_ADV;
    private static int nextEntityId = 1000;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(DataComponentMap.EMPTY);
            }
        });
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);

        Advancement adv = Advancement.Builder.advancement().build(Identifier.parse("test:codex_p1")).value();
        DUMMY_ADV = new AdvancementHolder(Identifier.parse("test:codex_p1"), adv);
    }

    @AfterEach
    void cleanup() {
        TurboServerContext.resetActiveForTests();
        TurboStats.reset();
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
            throw new RuntimeException(e);
        }
    }

    private static <T extends SimpleCriterionTrigger.SimpleInstance> TriggerEntry<T> entry(T instance, String key) {
        //? if >=26.3 {
        return new TriggerEntry<>(instance, new PlayerAdvancements.TriggerInstanceKey(DUMMY_ADV, key));
        //? } else {
        //return new TriggerEntry<>(new CriterionTrigger.Listener<>(instance, DUMMY_ADV, key));
        //? }
    }

    private static ItemPredicate itemPred(Item item) {
        HolderSet<Item> hs = HolderSet.direct(Item::builtInRegistryHolder, item);
        return new ItemPredicate(Optional.of(hs), MinMaxBounds.Ints.ANY, DataComponentMatchers.ANY);
    }

    private static final class StubServer extends DedicatedServer implements TurboServerAccess {
        TurboServerContext ctx;
        DedicatedPlayerList stubPlayerList;
        ReloadableServerRegistries.Holder reloadableHolder;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public TurboServerContext dpturbo$getServerContext() {
            return ctx;
        }

        @Override
        public DedicatedPlayerList getPlayerList() {
            return stubPlayerList;
        }

        @Override
        public ReloadableServerRegistries.Holder reloadableRegistries() {
            return reloadableHolder;
        }
    }

    private static final class StubPlayerList extends DedicatedPlayerList {
        DedicatedServer owner;
        List<ServerPlayer> online;

        StubPlayerList() {
            super(null, null, null);
        }

        @Override
        public DedicatedServer getServer() {
            return owner;
        }

        @Override
        public List<ServerPlayer> getPlayers() {
            return online;
        }
    }

    private static final class StubIndexedLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer owner;
        ServerLevelEntityIndex entityIndex;

        StubIndexedLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return owner;
        }

        @Override
        public ServerLevelEntityIndex dpturbo$getEntityIndex() {
            return entityIndex;
        }

        @Override
        public ResourceKey<Level> dimension() {
            return Level.OVERWORLD;
        }

        @Override
        public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static final class StubServerPlayer extends ServerPlayer {
        PlayerAdvancements stubAdvancements;

        StubServerPlayer() {
            super(null, null, null, null);
        }

        @Override
        public PlayerAdvancements getAdvancements() {
            return stubAdvancements;
        }
    }

    private static final class StubNbtEntity extends Marker {
        StubNbtEntity() {
            super(null, null);
        }

        @Override
        public void saveWithoutId(ValueOutput output) {
            output.putString("CustomName", "hero");
            output.putInt("ExtraData", 999);
        }

        @Override
        public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static StubServer makeServer() {
        StubServer srv = alloc(StubServer.class);
        srv.ctx = new TurboServerContext();
        StubPlayerList pl = alloc(StubPlayerList.class);
        pl.owner = srv;
        pl.online = new ArrayList<>();
        srv.stubPlayerList = pl;
        srv.reloadableHolder = new ReloadableServerRegistries.Holder(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        return srv;
    }

    private static StubIndexedLevel makeLevel(MinecraftServer owner) {
        StubIndexedLevel level = alloc(StubIndexedLevel.class);
        level.owner = owner;
        level.entityIndex = new ServerLevelEntityIndex();
        return level;
    }

    private static StubServerPlayer makePlayer(StubServer srv, ServerLevel level, boolean online) {
        PlayerAdvancements pa = alloc(PlayerAdvancements.class);
        setField(pa, PlayerAdvancements.class, "playerList", srv.stubPlayerList);

        StubServerPlayer p = alloc(StubServerPlayer.class);
        p.stubAdvancements = pa;
        setField(p, Entity.class, "level", level);
        setField(pa, PlayerAdvancements.class, "player", p);

        if (online) {
            ((StubPlayerList) srv.stubPlayerList).online.add(p);
        }
        return p;
    }

    private static Entity makeMarker(ServerLevel level, String... tags) {
        Entity e = alloc(Marker.class);
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "type", /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        setField(e, Entity.class, "tags", new HashSet<>(List.of(tags)));
        setField(e, Entity.class, "level", level);
        return e;
    }

    private static StubNbtEntity makeNbtEntity(ServerLevel level) {
        StubNbtEntity e = alloc(StubNbtEntity.class);
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "type", /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        setField(e, Entity.class, "tags", new HashSet<>());
        setField(e, Entity.class, "level", level);
        return e;
    }

    private static LootContext makeEmptyLootContext(ServerLevel level) {
        LootParams params = new LootParams.Builder(level).create(LootContextParamSets.EMPTY);
        return new LootContext.Builder(params).create(Optional.empty());
    }

    // =========================================================================
    // B-P1-02: Stopping Server A MUST NOT wipe Server B's advancement buckets
    // =========================================================================

    @Test
    void b_p1_02_stoppingServerADoesNotWipeServerBAdvancementBuckets() {
        StubServer serverA = makeServer();
        StubServer serverB = makeServer();
        StubIndexedLevel levelA = makeLevel(serverA);
        StubIndexedLevel levelB = makeLevel(serverB);

        StubServerPlayer onlineA = makePlayer(serverA, levelA, true);
        StubServerPlayer offlineA = makePlayer(serverA, levelA, false);
        StubServerPlayer onlineB = makePlayer(serverB, levelB, true);
        StubServerPlayer offlineB = makePlayer(serverB, levelB, false);

        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_b_p1_02");
        PlayerTriggerIndex locIdx = new PlayerTriggerIndex("test_loc_b_p1_02");
        AdvancementIndexRegistry.registerIndexForTest(invIdx);
        AdvancementIndexRegistry.registerIndexForTest(locIdx);
        try {
            var invListener = entry(new InventoryChangeTrigger.TriggerInstance(
                    Optional.empty(),
                    InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                    List.of(itemPred(Items.DIAMOND))
            ), "has_diamond");
            var locListener = entry(new PlayerTrigger.TriggerInstance(Optional.empty()), "tick_any");

            for (StubServerPlayer p : List.of(onlineA, offlineA, onlineB, offlineB)) {
                invIdx.addListener(p.getAdvancements(), invListener);
                locIdx.addListener(p.getAdvancements(), locListener);
            }

            assertEquals(4, invIdx.coverageSnapshot().playerCount());
            assertEquals(4, locIdx.coverageSnapshot().playerCount());

            // Stop ONLY Server A
            AdvancementIndexRegistry.onServerStopped(serverA);

            // Server A's online AND already-disconnected players MUST be cleared
            assertEquals(2, invIdx.coverageSnapshot().playerCount(),
                    "Stopping Server A must clear Server A's online & offline players while preserving Server B");
            assertEquals(2, locIdx.coverageSnapshot().playerCount(),
                    "Stopping Server A must clear Server A's online & offline players in PlayerTriggerIndex");

            // Server B's players MUST remain intact and dispatch normally
            assertTrue(invIdx.dispatch(onlineB, null, new ItemStack(Items.DIRT)),
                    "Server B online player must retain intact InventoryChangeTriggerIndex bucket");
            assertTrue(invIdx.dispatch(offlineB, null, new ItemStack(Items.DIRT)),
                    "Server B offline player must retain intact InventoryChangeTriggerIndex bucket");
            assertEquals(2, invIdx.coverageSnapshot().totalListeners(),
                    "Server B's 2 listeners must remain indexed after Server A stops");
            assertEquals(2, locIdx.coverageSnapshot().totalListeners(),
                    "Server B's 2 PlayerTrigger listeners must remain indexed after Server A stops");

            // Explicit global reset (server == null) MUST still clear everything
            AdvancementIndexRegistry.onServerStopped(null);
            assertEquals(0, invIdx.coverageSnapshot().playerCount());
            assertEquals(0, locIdx.coverageSnapshot().playerCount());
        } finally {
            AdvancementIndexRegistry.unregisterIndexForTest(invIdx);
            AdvancementIndexRegistry.unregisterIndexForTest(locIdx);
            invIdx.clear();
            locIdx.clear();
        }
    }

    // =========================================================================
    // B-P1-05: Per-server TurboConfig isolation across coexisting servers
    // =========================================================================

    @Test
    void b_p1_05_disablingTurboOnServerADoesNotLeakFromActiveServerB() {
        StubServer serverA = makeServer();
        StubServer serverB = makeServer();
        StubIndexedLevel levelA = makeLevel(serverA);
        StubIndexedLevel levelB = makeLevel(serverB);

        // Bind Server B as the static active fallback context with ALL optimizations enabled
        serverB.ctx.config().setAllEnabled(true);
        TurboServerContext.bindActive(serverB.ctx);

        // Disable ALL turbo optimizations on Server A
        serverA.ctx.config().setAllEnabled(false);

        // 1. Direct server-scoped TurboConfig overloads MUST honor Server A despite Server B being active
        assertFalse(TurboConfig.isEnabled(serverA));
        assertFalse(TurboConfig.isEntityIndexEnabled(serverA));
        assertFalse(TurboConfig.isAdvancementIndexEnabled(serverA));
        assertFalse(TurboConfig.isAdvancementsEnabled(serverA));
        assertFalse(TurboConfig.isNbtFilterEnabled(serverA));
        assertFalse(TurboConfig.isPredicateFastPathEnabled(serverA));
        assertFalse(TurboConfig.isAllEnabled(serverA));

        assertTrue(TurboConfig.isEnabled(serverB));
        assertTrue(TurboConfig.isEntityIndexEnabled(serverB));
        assertTrue(TurboConfig.isAdvancementIndexEnabled(serverB));
        assertTrue(TurboConfig.isAdvancementsEnabled(serverB));
        assertTrue(TurboConfig.isNbtFilterEnabled(serverB));
        assertTrue(TurboConfig.isPredicateFastPathEnabled(serverB));
        assertTrue(TurboConfig.isAllEnabled(serverB));

        // 2. EntitySelectorFastPath MUST skip Server A while accelerating Server B
        Entity markerA = makeMarker(levelA, "boss");
        Entity markerB = makeMarker(levelB, "boss");
        levelA.entityIndex.onEntityAdded(markerA);
        levelB.entityIndex.onEntityAdded(markerB);

        List<Entity> outA = new ArrayList<>();
        boolean handledA = EntitySelectorFastPath.tryAddEntities(
                outA, levelA, null, e -> true, EntityTypeTest.forClass(Entity.class),
                "boss", null, 10);
        assertFalse(handledA, "EntitySelectorFastPath must be bypassed when disabled on Server A");
        assertTrue(outA.isEmpty());

        List<Entity> outB = new ArrayList<>();
        boolean handledB = EntitySelectorFastPath.tryAddEntities(
                outB, levelB, null, e -> true, EntityTypeTest.forClass(Entity.class),
                "boss", null, 10);
        assertTrue(handledB, "EntitySelectorFastPath must stay enabled on Server B");
        assertEquals(List.of(markerB), outB);

        // 3. Trigger indices MUST return false (Vanilla fallback) for Server A while dispatching for Server B
        StubServerPlayer playerA = makePlayer(serverA, levelA, true);
        StubServerPlayer playerB = makePlayer(serverB, levelB, true);

        PlayerTriggerIndex playerIdx = new PlayerTriggerIndex("test_player_b_p1_05");
        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_b_p1_05");
        assertFalse(playerIdx.dispatch(playerA), "PlayerTriggerIndex must respect Server A disabled config");
        assertTrue(playerIdx.dispatch(playerB), "PlayerTriggerIndex must stay enabled on Server B");
        assertFalse(invIdx.dispatch(playerA, null, ItemStack.EMPTY),
                "InventoryChangeTriggerIndex must respect Server A disabled config");
        assertTrue(invIdx.dispatch(playerB, null, ItemStack.EMPTY),
                "InventoryChangeTriggerIndex must stay enabled on Server B");

        // 4. PredicateFastPathSpi MUST honor Server A disabled config via LootContext's ServerLevel
        PredicateFastPathSpi.CompiledEvaluator spyEval = (c, ctx) -> Boolean.TRUE;
        PredicateFastPathSpi.register(spyEval);
        try {
            LootContext ctxA = makeEmptyLootContext(levelA);
            LootContext ctxB = makeEmptyLootContext(levelB);
            assertNull(PredicateFastPathSpi.tryEvaluateAdvancement(null, ctxA),
                    "PredicateFastPathSpi must respect Server A disabled config even while Server B is active");
            assertEquals(Boolean.TRUE, PredicateFastPathSpi.tryEvaluateAdvancement(null, ctxB),
                    "PredicateFastPathSpi must evaluate normally for Server B");
        } finally {
            PredicateFastPathSpi.unregister(spyEval);
        }

        // 5. EntityNbtFilterBridge MUST bypass filtering for Server A while filtering for Server B
        StubNbtEntity nbtA = makeNbtEntity(levelA);
        StubNbtEntity nbtB = makeNbtEntity(levelB);

        CompoundTag savedA = EntityNbtFilterBridge.saveForTopKey(nbtA, "CustomName");
        assertTrue(savedA.contains("CustomName"));
        assertTrue(savedA.contains("ExtraData"),
                "Server A has nbtFilter disabled -> saveForTopKey must fall back to unfiltered save");

        CompoundTag savedB = EntityNbtFilterBridge.saveForTopKey(nbtB, "CustomName");
        assertTrue(savedB.contains("CustomName"));
        assertFalse(savedB.contains("ExtraData"),
                "Server B has nbtFilter enabled -> saveForTopKey must filter out unrelated top-level keys");

        // 6. Individual feature toggle isolation (only entityIndex disabled on Server A, nbt/adv enabled)
        serverA.ctx.config().setAllEnabled(true);
        serverA.ctx.config().setEntityIndexEnabled(false);
        assertFalse(TurboConfig.isEntityIndexEnabled(serverA));
        assertTrue(TurboConfig.isAdvancementsEnabled(serverA));
        assertTrue(TurboConfig.isNbtFilterEnabled(serverA));
        assertTrue(TurboConfig.isEntityIndexEnabled(serverB));
    }
}
