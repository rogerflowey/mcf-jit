package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.ConsumeItemTriggerIndex;
import com.mcfjit.turbo.advancement.EntityEventTriggerIndex;
import com.mcfjit.turbo.advancement.IndexedCriterionTrigger;
import com.mcfjit.turbo.advancement.InventoryChangeTriggerIndex;
import com.mcfjit.turbo.advancement.ItemUsedOnLocationTriggerIndex;
import com.mcfjit.turbo.advancement.PlayerTriggerIndex;
import com.mcfjit.turbo.advancement.RecipeCraftedTriggerIndex;
import com.mcfjit.turbo.advancement.TriggerEntry;
import com.mcfjit.turbo.advancement.TriggerEvalCache;
import com.mcfjit.turbo.advancement.TriggerIndex;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.entity.EntitySelectorFastPath;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mcfjit.turbo.mixin.MixinServerPlayerFilterGuard;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.advancements.predicates.DataComponentMatchers;
import net.minecraft.advancements.triggers.InventoryChangeTrigger;
import net.minecraft.advancements.triggers.KilledTrigger;
import net.minecraft.advancements.triggers.PlayerTrigger;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
//? if >=26.3 {
import com.mcfjit.turbo.advancement.TriggerCompat;
import net.minecraft.core.Holder;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
//? } else {
//import net.minecraft.advancements.CriterionTrigger;
//? }
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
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
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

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
        boolean stubRaining;
        AtomicInteger rainingCalls;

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

        @Override
        public boolean isRaining() {
            if (rainingCalls != null) {
                rainingCalls.incrementAndGet();
            }
            return stubRaining;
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
        level.stubRaining = true;
        level.rainingCalls = new AtomicInteger();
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

    // =========================================================================
    // P0-10 & P2-5: hasUnindexedVanillaListeners guard + serverOf(pa) fallback
    // =========================================================================

    private static final class FakeIndexedTrigger<T extends SimpleCriterionTrigger.SimpleInstance>
            implements IndexedCriterionTrigger<T> {
        private TriggerIndex<T> index;
        int listenerCount;

        FakeIndexedTrigger(TriggerIndex<T> index, int listenerCount) {
            this.index = index;
            this.listenerCount = listenerCount;
        }

        @Override public @Nullable TriggerIndex<T> dpturbo$getTriggerIndex() { return index; }
        @Override public void dpturbo$setTriggerIndex(TriggerIndex<T> index) { this.index = index; }
        @Override public int dpturbo$listenerCount(PlayerAdvancements playerAdvancements) { return listenerCount; }
    }

    @Test
    void p0_10_allSixTriggerIndicesFailClosedWhenUnindexedVanillaListenersExist() {
        StubServer server = makeServer();
        StubIndexedLevel level = makeLevel(server);
        StubServerPlayer player = makePlayer(server, level, true);

        // 1. PlayerTriggerIndex
        PlayerTriggerIndex playerIdx = new PlayerTriggerIndex("test_player_p0_10");
        FakeIndexedTrigger<PlayerTrigger.TriggerInstance> playerTrig = new FakeIndexedTrigger<>(playerIdx, 1);
        playerIdx.attachTrigger(playerTrig);
        assertFalse(playerIdx.dispatch(player),
                "PlayerTriggerIndex must fail closed to Vanilla when bucket is absent but Vanilla retains listeners");
        playerTrig.listenerCount = 0;
        assertTrue(playerIdx.dispatch(player));

        // 2. ConsumeItemTriggerIndex
        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("test_consume_p0_10");
        var consumeTrig = new FakeIndexedTrigger<>(consumeIdx, 1);
        consumeIdx.attachTrigger(consumeTrig);
        assertFalse(consumeIdx.dispatch(player, ItemStack.EMPTY),
                "ConsumeItemTriggerIndex must fail closed when Vanilla retains unindexed listeners");
        consumeTrig.listenerCount = 0;
        assertTrue(consumeIdx.dispatch(player, ItemStack.EMPTY));

        // 3. EntityEventTriggerIndex
        EntityEventTriggerIndex<KilledTrigger.TriggerInstance> entityIdx =
                new EntityEventTriggerIndex<>("test_entity_p0_10", inst -> EntityEventTriggerIndex.ExtractedConstraint.NONE);
        var entityTrig = new FakeIndexedTrigger<>(entityIdx, 1);
        entityIdx.attachTrigger(entityTrig);
        assertFalse(entityIdx.dispatch(player, null, null, () -> inst -> true),
                "EntityEventTriggerIndex must fail closed when Vanilla retains unindexed listeners");
        entityTrig.listenerCount = 0;
        assertTrue(entityIdx.dispatch(player, null, null, () -> inst -> true));

        // 4. InventoryChangeTriggerIndex
        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_p0_10");
        var invTrig = new FakeIndexedTrigger<>(invIdx, 1);
        invIdx.attachTrigger(invTrig);
        assertFalse(invIdx.dispatch(player, null, ItemStack.EMPTY),
                "InventoryChangeTriggerIndex must fail closed when Vanilla retains unindexed listeners");
        invTrig.listenerCount = 0;
        assertTrue(invIdx.dispatch(player, null, ItemStack.EMPTY));

        // 5. ItemUsedOnLocationTriggerIndex
        ItemUsedOnLocationTriggerIndex locItemIdx = new ItemUsedOnLocationTriggerIndex("test_loc_item_p0_10");
        var locItemTrig = new FakeIndexedTrigger<>(locItemIdx, 1);
        locItemIdx.attachTrigger(locItemTrig);
        assertFalse(locItemIdx.dispatch(player, BlockPos.ZERO, ItemStack.EMPTY),
                "ItemUsedOnLocationTriggerIndex must fail closed when Vanilla retains unindexed listeners");
        locItemTrig.listenerCount = 0;
        assertTrue(locItemIdx.dispatch(player, BlockPos.ZERO, ItemStack.EMPTY));

        // 6. RecipeCraftedTriggerIndex
        RecipeCraftedTriggerIndex recipeIdx = new RecipeCraftedTriggerIndex("test_recipe_p0_10");
        var recipeTrig = new FakeIndexedTrigger<>(recipeIdx, 1);
        recipeIdx.attachTrigger(recipeTrig);
        var recipeKey = ResourceKey.create(Registries.RECIPE, Identifier.parse("test:p0_10_recipe"));
        assertFalse(recipeIdx.dispatch(player, recipeKey, List.of()),
                "RecipeCraftedTriggerIndex must fail closed when Vanilla retains unindexed listeners");
        recipeTrig.listenerCount = 0;
        assertTrue(recipeIdx.dispatch(player, recipeKey, List.of()));
    }

    @Test
    void p2_5_serverOfPlayerFallsBackToPlayerAdvancementsWhenLevelIsNullAndRecipeBookIsLazy() throws Exception {
        StubServer serverA = makeServer();
        StubServer serverB = makeServer();
        serverB.ctx.config().setAllEnabled(true);
        TurboServerContext.bindActive(serverB.ctx);
        serverA.ctx.config().setAdvancementIndexEnabled(false);

        // Player with level == null but PlayerAdvancements belonging to disabled Server A
        StubServerPlayer detachedPlayerA = makePlayer(serverA, null, false);
        PlayerTriggerIndex playerIdx = new PlayerTriggerIndex("test_null_level_fallback");
        assertFalse(playerIdx.dispatch(detachedPlayerA),
                "McTriggerIndex.serverOf(player) must fall back to AdvancementIndexRegistry.serverOf(pa) when player.level() is null");

        // MixinServerPlayerFilterGuard must lazily allocate its empty recipe book (no eager <clinit> field)
        assertThrows(NoSuchFieldException.class,
                () -> MixinServerPlayerFilterGuard.class.getDeclaredField("DPTURBO$EMPTY_RECIPE_BOOK"));
        Field lazyField = MixinServerPlayerFilterGuard.class.getDeclaredField("dpturbo$emptyRecipeBook");
        lazyField.setAccessible(true);
        lazyField.set(null, null);
        Method getter = MixinServerPlayerFilterGuard.class.getDeclaredMethod("dpturbo$getEmptyRecipeBook");
        getter.setAccessible(true);
        Object first = getter.invoke(null);
        Object second = getter.invoke(null);
        assertNotNull(first);
        assertSame(first, second, "dpturbo$getEmptyRecipeBook() must cache the lazily created empty recipe book");
    }

    // =========================================================================
    // P2-1: Server-scoped TurboStats isolation across coexisting servers
    // =========================================================================

    @Test
    void p2_1_serverScopedTurboStatsIsolateCoexistingServers() {
        StubServer serverA = makeServer();
        StubServer serverB = makeServer();
        StubIndexedLevel levelA = makeLevel(serverA);
        StubIndexedLevel levelB = makeLevel(serverB);

        serverA.ctx.config().setAllEnabled(true);
        serverB.ctx.config().setAllEnabled(true);
        // Bind Server B as active while performing work on Server A
        TurboServerContext.bindActive(serverB.ctx);

        // 1. EntitySelectorFastPath records stats onto Server A only
        Entity markerA = makeMarker(levelA, "stat_tag");
        levelA.entityIndex.onEntityAdded(markerA);
        List<Entity> out = new ArrayList<>();
        assertTrue(EntitySelectorFastPath.tryAddEntities(
                out, levelA, null, e -> true, EntityTypeTest.forClass(Entity.class), "stat_tag", null, 10));
        assertEquals(1, serverA.ctx.stats().entityLookups());
        assertEquals(1, serverA.ctx.stats().entityIndexHits());
        assertEquals(0, serverB.ctx.stats().entityLookups(),
                "Server A entity selector stats must not leak into active Server B");

        // 2. EntityNbtFilterBridge records stats onto Server A only
        StubNbtEntity nbtA = makeNbtEntity(levelA);
        EntityNbtFilterBridge.saveForTopKey(nbtA, "CustomName");
        assertEquals(1, serverA.ctx.stats().nbtFilteredReads());
        assertEquals(0, serverB.ctx.stats().nbtFilteredReads(),
                "Server A NBT filter stats must not leak into active Server B");

        // 3. TriggerEvalCache records cache hits onto Server A only
        LootContext ctxA = makeEmptyLootContext(levelA);
        LootItemCondition cond = WeatherCheck.weather().build();
        TriggerEvalCache prev = TriggerEvalCache.open(levelA, ctxA);
        try {
            TriggerEvalCache cache = TriggerEvalCache.current();
            assertNotNull(cache);
            assertTrue(cache.evalDeterministicGate("gate_k", cond, ctxA));
            assertTrue(cache.evalDeterministicGate("gate_k", cond, ctxA));
        } finally {
            TriggerEvalCache.close(prev);
        }
        assertEquals(1, serverA.ctx.stats().advEvalCacheHits());
        assertEquals(0, serverB.ctx.stats().advEvalCacheHits(),
                "Server A TriggerEvalCache hit stats must not leak into active Server B");

        // 4. Direct server-scoped TurboStats.recordTriggerDispatch writes to Server A only
        TurboStats.recordTriggerDispatch(serverA, "tick", 10, 2);
        assertEquals(1, serverA.ctx.stats().advTriggerCalls());
        assertEquals(0, serverB.ctx.stats().advTriggerCalls());
    }

    // =========================================================================
    // P0-14: Per-MinecraftServer SharedState isolation & concurrent dispatch
    // =========================================================================

    @Test
    void p0_14_triggerSharedStateIsScopedPerMinecraftServerAndTornDownCleanlyOnStop() throws Exception {
        StubServer serverA = makeServer();
        StubServer serverB = makeServer();
        StubIndexedLevel levelA = makeLevel(serverA);
        StubIndexedLevel levelB = makeLevel(serverB);
        StubServerPlayer playerA = makePlayer(serverA, levelA, true);
        StubServerPlayer playerB = makePlayer(serverB, levelB, true);

        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_p0_14");
        PlayerTriggerIndex locIdx = new PlayerTriggerIndex("test_loc_p0_14");
        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("test_consume_p0_14");
        AdvancementIndexRegistry.registerIndexForTest(invIdx);
        AdvancementIndexRegistry.registerIndexForTest(locIdx);
        AdvancementIndexRegistry.registerIndexForTest(consumeIdx);

        try {
            var invL = entry(new InventoryChangeTrigger.TriggerInstance(
                    Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(itemPred(Items.DIAMOND))
            ), "has_diamond");
            var locL = entry(new PlayerTrigger.TriggerInstance(Optional.empty()), "tick_any");
            var consumeL = entry(new net.minecraft.advancements.triggers.ConsumeItemTrigger.TriggerInstance(
                    Optional.empty(), Optional.of(itemPred(Items.APPLE))), "eat_apple");

            invIdx.addListener(playerA.getAdvancements(), invL);
            invIdx.addListener(playerB.getAdvancements(), invL);
            locIdx.addListener(playerA.getAdvancements(), locL);
            locIdx.addListener(playerB.getAdvancements(), locL);
            consumeIdx.addListener(playerA.getAdvancements(), consumeL);
            consumeIdx.addListener(playerB.getAdvancements(), consumeL);

            Object invStateA = serverA.ctx.getTriggerState(invIdx);
            Object invStateB = serverB.ctx.getTriggerState(invIdx);
            assertNotNull(invStateA);
            assertNotNull(invStateB);
            assertNotSame(invStateA, invStateB, "Server A and Server B MUST NOT share InventoryChangeTrigger SharedState");
            assertNotSame(serverA.ctx.getTriggerState(locIdx), serverB.ctx.getTriggerState(locIdx));
            assertNotSame(serverA.ctx.getTriggerState(consumeIdx), serverB.ctx.getTriggerState(consumeIdx));

            java.util.concurrent.atomic.AtomicReference<Throwable> err = new java.util.concurrent.atomic.AtomicReference<>();
            Thread tA = new Thread(() -> {
                try {
                    for (int i = 0; i < 400; i++) {
                        invIdx.dispatch(playerA, null, new ItemStack(Items.DIRT));
                        consumeIdx.dispatch(playerA, new ItemStack(Items.BREAD));
                    }
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            Thread tB = new Thread(() -> {
                try {
                    for (int i = 0; i < 200; i++) {
                        var dynL = entry(new InventoryChangeTrigger.TriggerInstance(
                                Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                                List.of(itemPred(Items.EMERALD))
                        ), "dyn_" + i);
                        invIdx.addListener(playerB.getAdvancements(), dynL);
                        invIdx.removeListener(playerB.getAdvancements(), dynL);
                    }
                } catch (Throwable t) {
                    err.set(t);
                }
            });
            tA.start();
            tB.start();
            tA.join(5000);
            tB.join(5000);
            assertNull(err.get(), "Concurrent per-server dispatch/mutation must not race: " + err.get());

            AdvancementIndexRegistry.onServerStopped(serverA);
            assertNull(serverA.ctx.getTriggerState(invIdx), "Stopped Server A must release its SharedState");
            assertNull(serverA.ctx.getTriggerState(locIdx));
            assertNull(serverA.ctx.getTriggerState(consumeIdx));
            assertSame(invStateB, serverB.ctx.getTriggerState(invIdx),
                    "Stopping Server A must leave Server B's SharedState completely intact");
            assertTrue(invIdx.dispatch(playerB, null, new ItemStack(Items.DIRT)));
        } finally {
            AdvancementIndexRegistry.unregisterIndexForTest(invIdx);
            AdvancementIndexRegistry.unregisterIndexForTest(locIdx);
            AdvancementIndexRegistry.unregisterIndexForTest(consumeIdx);
            invIdx.clear();
            locIdx.clear();
            consumeIdx.clear();
        }
    }

    // =========================================================================
    // P1-47: Multi-item InventoryChangeTrigger grants after silent armor/offhand equip
    // =========================================================================

    @Test
    void p1_47_multiItemInventoryChangeGrantsAfterDispenserOrItemReplaceArmorEquipAndUnrelatedMove() {
        StubServer server = makeServer();
        StubIndexedLevel level = makeLevel(server);
        RecordingPlayerAdvancements pa = alloc(RecordingPlayerAdvancements.class);
        pa.awarded = new ArrayList<>();
        setField(pa, PlayerAdvancements.class, "playerList", server.stubPlayerList);

        StubServerPlayer player = alloc(StubServerPlayer.class);
        player.stubAdvancements = pa;
        setField(player, Entity.class, "level", level);
        setField(pa, PlayerAdvancements.class, "player", player);

        StubInventory inv = alloc(StubInventory.class);
        inv.slots = new ItemStack[41];
        java.util.Arrays.fill(inv.slots, ItemStack.EMPTY);
        inv.slots[0] = new ItemStack(Items.COBBLESTONE, 16);

        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_p1_47");
        var armorMulti = entry(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND_HELMET), itemPred(Items.DIAMOND_CHESTPLATE))
        ), "diamond_armor_pair");
        var singleDiamond = entry(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND))
        ), "single_diamond");

        invIdx.addListener(pa, armorMulti);
        invIdx.addListener(pa, singleDiamond);

        // 1. Initial unrelated cobblestone move (previously cleared one-shot pendingInitialMultiItemScan!)
        assertTrue(invIdx.dispatch(player, inv, new ItemStack(Items.COBBLESTONE)));
        assertTrue(pa.awarded.isEmpty());
        assertEquals(0, server.ctx.stats().advCandidateListeners(),
                "Unrelated cobblestone inventory with no matching anchor must evaluate 0 candidates");

        // 2. Simulate dispenser / `/item replace` equipping armor into slots 38 & 39 while chest is open
        inv.slots[39] = new ItemStack(Items.DIAMOND_HELMET);
        inv.slots[38] = new ItemStack(Items.DIAMOND_CHESTPLATE);

        // 3. Player moves unrelated cobblestone inside the chest -> Vanilla scans all 41 slots and grants!
        assertTrue(invIdx.dispatch(player, inv, new ItemStack(Items.COBBLESTONE)));
        assertEquals(List.of("diamond_armor_pair"), pa.awarded,
                "P1-47: Multi-item InventoryChangeTrigger MUST grant after silent armor equip + unrelated move");

        // 4. Duplicate anchor stacks MUST NOT double-grant
        pa.awarded.clear();
        inv.slots[1] = new ItemStack(Items.DIAMOND_HELMET);
        assertTrue(invIdx.dispatch(player, inv, new ItemStack(Items.COBBLESTONE)));
        assertEquals(List.of("diamond_armor_pair"), pa.awarded,
                "Duplicate anchor stacks in inventory must award multi-item criterion exactly once");
    }

    private static final class RecordingPlayerAdvancements extends PlayerAdvancements {
        List<String> awarded;

        RecordingPlayerAdvancements() {
            super(null, null, null, null, null);
        }

        @Override
        public boolean award(AdvancementHolder advancement, String criterionKey) {
            awarded.add(criterionKey);
            return true;
        }
    }

    private static final class StubInventory extends net.minecraft.world.entity.player.Inventory {
        ItemStack[] slots;

        StubInventory() {
            super(null, null);
        }

        @Override
        public int getContainerSize() {
            return slots.length;
        }

        @Override
        public ItemStack getItem(int slot) {
            return slots[slot];
        }
    }

    //? if >=26.3 {
    // =========================================================================
    // MC26-H1: AllOfCondition / AnyOfCondition / InvertedLootItemCondition
    // recurse through TriggerCompat.testConditionHolder into TriggerEvalCache & SPI
    // =========================================================================

    @Test
    void mc26_h1_compositeConditionsHitTriggerEvalCacheAndPerTermSpi() throws Exception {
        StubServer server = makeServer();
        StubIndexedLevel level = makeLevel(server);
        LootContext ctx = makeEmptyLootContext(level);

        Method bindValue = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
        bindValue.setAccessible(true);

        ResourceKey<LootItemCondition> sharedKey = ResourceKey.create(Registries.PREDICATE, Identifier.parse("test:shared_gate"));
        Holder.Reference<LootItemCondition> sharedGate = Holder.Reference.createStandAlone(null, sharedKey);
        LootItemCondition rainCheck = new WeatherCheck(Optional.of(true), Optional.empty());
        bindValue.invoke(sharedGate, rainCheck);

        LootItemCondition leaf1 = WeatherCheck.weather().build();
        LootItemCondition leaf2 = WeatherCheck.weather().build();

        Holder<LootItemCondition> listener1 = Holder.direct(AllOfCondition.allOf(
                HolderSet.direct(sharedGate, Holder.direct(leaf1))));
        Holder<LootItemCondition> listener2 = Holder.direct(AllOfCondition.allOf(
                HolderSet.direct(sharedGate, Holder.direct(leaf2))));
        Holder<LootItemCondition> invertedShared = Holder.direct(new InvertedLootItemCondition(sharedGate));
        Holder<LootItemCondition> anyOfShared = Holder.direct(
                AnyOfCondition.anyOf().or(sharedGate).or(Holder.direct(leaf2)).build());

        // 1. Standalone datapack-turbo (ZERO SPI evaluators): AllOf/AnyOf/Inverted MUST reuse TriggerEvalCache!
        TriggerEvalCache prev = TriggerEvalCache.open(level, ctx);
        try {
            assertTrue(TriggerCompat.testConditionHolder(listener1, ctx));
            assertEquals(1, level.rainingCalls.get(),
                    "Shared Holder.Reference inside AllOfCondition should evaluate once on miss");

            assertTrue(TriggerCompat.testConditionHolder(listener2, ctx));
            assertEquals(1, level.rainingCalls.get(),
                    "Second listener's AllOfCondition MUST hit TriggerEvalCache instead of re-evaluating shared Holder.Reference");

            assertFalse(TriggerCompat.testConditionHolder(invertedShared, ctx));
            assertEquals(1, level.rainingCalls.get(),
                    "InvertedLootItemCondition wrapping shared Holder.Reference MUST hit TriggerEvalCache");

            assertTrue(TriggerCompat.testConditionHolder(anyOfShared, ctx));
            assertEquals(1, level.rainingCalls.get(),
                    "AnyOfCondition wrapping shared Holder.Reference MUST hit TriggerEvalCache");

            assertTrue(server.ctx.stats().advEvalCacheHits() >= 3,
                    "Expected at least 3 TriggerEvalCache hits across AllOf, Inverted, and AnyOf");
        } finally {
            TriggerEvalCache.close(prev);
        }

        // 2. With PredicateFastPathSpi active: AllOfCondition MUST evaluate shared gate via TriggerEvalCache
        //    and non-cached sibling terms via per-term PredicateFastPathSpi!
        level.rainingCalls.set(0);
        AtomicInteger leaf1SpiCalls = new AtomicInteger();
        AtomicInteger leaf2SpiCalls = new AtomicInteger();
        PredicateFastPathSpi.CompiledEvaluator spy = (cond, c) -> {
            if (cond == leaf1) {
                leaf1SpiCalls.incrementAndGet();
                return Boolean.TRUE;
            }
            if (cond == leaf2) {
                leaf2SpiCalls.incrementAndGet();
                return Boolean.TRUE;
            }
            return null;
        };
        PredicateFastPathSpi.register(spy);
        TriggerEvalCache prev2 = TriggerEvalCache.open(level, ctx);
        try {
            assertTrue(TriggerCompat.testConditionHolder(listener1, ctx));
            assertTrue(TriggerCompat.testConditionHolder(listener2, ctx));
            assertEquals(1, level.rainingCalls.get(),
                    "Shared Holder.Reference must still hit TriggerEvalCache once when SPI is registered");
            assertEquals(1, leaf1SpiCalls.get(), "Sibling leaf1 inside AllOfCondition must hit per-term SPI");
            assertEquals(1, leaf2SpiCalls.get(), "Sibling leaf2 inside AllOfCondition must hit per-term SPI");
        } finally {
            TriggerEvalCache.close(prev2);
            PredicateFastPathSpi.unregister(spy);
        }

        // 3. Short-circuiting: when shared gate evaluates false, sibling terms inside AllOfCondition are skipped
        level.stubRaining = false;
        level.rainingCalls.set(0);
        AtomicInteger skippedLeafCalls = new AtomicInteger();
        PredicateFastPathSpi.CompiledEvaluator shortCircuitSpy = (cond, c) -> {
            if (cond == leaf2) {
                skippedLeafCalls.incrementAndGet();
                return Boolean.TRUE;
            }
            return null;
        };
        PredicateFastPathSpi.register(shortCircuitSpy);
        TriggerEvalCache prev3 = TriggerEvalCache.open(level, ctx);
        try {
            assertFalse(TriggerCompat.testConditionHolder(listener2, ctx));
            assertFalse(TriggerCompat.testConditionHolder(listener2, ctx));
            assertEquals(1, level.rainingCalls.get(), "False shared gate must also be cached in TriggerEvalCache");
            assertEquals(0, skippedLeafCalls.get(), "Short-circuited AllOfCondition must not evaluate later terms");
        } finally {
            TriggerEvalCache.close(prev3);
            PredicateFastPathSpi.unregister(shortCircuitSpy);
        }

        // 4. Referenced AllOfCondition (outerRef -> AllOf(sharedGate, leaf1)) caches inner sharedGate on SPI miss
        level.stubRaining = true;
        level.rainingCalls.set(0);
        ResourceKey<LootItemCondition> outerKey = ResourceKey.create(Registries.PREDICATE, Identifier.parse("test:outer_all_of"));
        Holder.Reference<LootItemCondition> outerRef = Holder.Reference.createStandAlone(null, outerKey);
        bindValue.invoke(outerRef, AllOfCondition.allOf(HolderSet.direct(sharedGate, Holder.direct(leaf1))));
        TriggerEvalCache prev4 = TriggerEvalCache.open(level, ctx);
        try {
            assertTrue(TriggerCompat.testConditionHolder(outerRef, ctx));
            assertEquals(1, level.rainingCalls.get());
            assertTrue(TriggerCompat.testConditionHolder(listener2, ctx));
            assertEquals(1, level.rainingCalls.get(),
                    "Inner sharedGate evaluated via outerRef's AllOfCondition must be cached for subsequent listeners");
        } finally {
            TriggerEvalCache.close(prev4);
        }
    }
    //? }
}
