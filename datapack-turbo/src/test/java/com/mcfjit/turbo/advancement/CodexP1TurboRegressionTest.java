package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.api.PredicateFastPathSpi;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.entity.EntitySelectorFastPath;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.advancements.criterion.InventoryChangeTrigger;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.advancements.criterion.PlayerTrigger;
import net.minecraft.advancements.criterion.SimpleCriterionTrigger;
//? if >=1.21.5 {
import net.minecraft.advancements.criterion.DataComponentMatchers;
//? } else {
//import net.minecraft.core.component.DataComponentPredicate;
//? }
import net.minecraft.core.HolderSet;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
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
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for verified Codex P1 findings in {@code :datapack-turbo}:
 * <ul>
 *   <li><b>B-P1-02</b>: Per-server shutdown ({@link AdvancementIndexRegistry#onServerStopped})
 *       clears only the stopped server's advancement buckets without wiping other live servers'
 *       buckets, and {@link McTriggerIndex} fails closed to Vanilla if a player has unindexed
 *       Vanilla listeners when its bucket is absent.</li>
 *   <li><b>B-P1-05</b>: Server-scoped {@link TurboConfig} / {@link TurboStats} overloads and
 *       runtime dispatchers isolate coexisting servers even when another server is bound as
 *       {@link TurboServerContext#active()}.</li>
 * </ul>
 */
class CodexP1TurboRegressionTest {

    private static Unsafe UNSAFE;
    private static AdvancementHolder DUMMY_ADV;

    @BeforeAll
    static void initBootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);

        Advancement adv = Advancement.Builder.advancement()
                .build(net.minecraft.resources.Identifier.parse("codex:dummy")).value();
        DUMMY_ADV = new AdvancementHolder(net.minecraft.resources.Identifier.parse("codex:dummy"), adv);
    }

    @AfterEach
    void resetActiveContext() {
        TurboServerContext.resetActiveForTests();
        TurboConfig.syncFieldsFromActive();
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

    private static StubTurboServer newTurboServer() {
        StubTurboServer server = alloc(StubTurboServer.class);
        server.turboCtx = new TurboServerContext();
        DedicatedPlayerList pl = alloc(DedicatedPlayerList.class);
        setField(pl, PlayerList.class, "server", server);
        setField(pl, PlayerList.class, "players", new ArrayList<ServerPlayer>());
        setField(server, MinecraftServer.class, "playerList", pl);
        return server;
    }

    private static StubIndexedServerLevel newIndexedLevel(MinecraftServer server) {
        StubIndexedServerLevel level = alloc(StubIndexedServerLevel.class);
        level.stubServer = server;
        level.entityIndex = new ServerLevelEntityIndex();
        return level;
    }

    private static ServerPlayer newStubPlayer(MinecraftServer server, ServerLevel level, boolean addToPlayerList) {
        ServerPlayer player = alloc(ServerPlayer.class);
        PlayerAdvancements pa = alloc(PlayerAdvancements.class);
        setField(pa, PlayerAdvancements.class, "playerList", server.getPlayerList());
        setField(pa, PlayerAdvancements.class, "player", player);
        setField(player, ServerPlayer.class, "advancements", pa);
        setField(player, Entity.class, "level", level);
        if (addToPlayerList && server.getPlayerList() != null) {
            server.getPlayerList().getPlayers().add(player);
        }
        return player;
    }

    private static ItemPredicate itemPred(Item... items) {
        HolderSet<Item> hs = HolderSet.direct(Item::builtInRegistryHolder, items);
        //? if >=1.21.5 {
        return new ItemPredicate(Optional.of(hs), MinMaxBounds.Ints.ANY, DataComponentMatchers.ANY);
        //? } else {
        //return new ItemPredicate(Optional.of(hs), MinMaxBounds.Ints.ANY, DataComponentPredicate.EMPTY, Map.of());
        //? }
    }

    private static <T extends net.minecraft.advancements.CriterionTriggerInstance> CriterionTrigger.Listener<T> listener(
            T inst, String criterion
    ) {
        return new CriterionTrigger.Listener<>(inst, DUMMY_ADV, criterion);
    }

    // =========================================================================
    // 1. B-P1-02 — Stopping Server A MUST NOT wipe Server B's advancement buckets
    // =========================================================================

    @Test
    void bP1_02_stoppingServerADoesNotWipeServerBAdvancementBuckets() {
        StubTurboServer serverA = newTurboServer();
        StubTurboServer serverB = newTurboServer();
        ServerLevel levelA = newIndexedLevel(serverA);
        ServerLevel levelB = newIndexedLevel(serverB);

        // Online player on Server A, detached/disconnected tracked-only player on Server A, and live player on Server B
        ServerPlayer playerAOnline = newStubPlayer(serverA, levelA, true);
        ServerPlayer playerADetached = newStubPlayer(serverA, levelA, false);
        ServerPlayer playerB = newStubPlayer(serverB, levelB, true);

        PlayerAdvancements paAOnline = playerAOnline.getAdvancements();
        PlayerAdvancements paADetached = playerADetached.getAdvancements();
        PlayerAdvancements paB = playerB.getAdvancements();

        PlayerTriggerIndex playerIdx = new PlayerTriggerIndex("location");
        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("consume_item");
        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("inventory_changed");

        AdvancementIndexRegistry.registerForTest(playerIdx);
        AdvancementIndexRegistry.registerForTest(consumeIdx);
        AdvancementIndexRegistry.registerForTest(invIdx);
        try {
            var pListener = listener(new PlayerTrigger.TriggerInstance(Optional.empty()), "tick_crit");
            var cListener = listener(new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.of(itemPred(Items.APPLE))), "eat_apple");
            var iListener = listener(new InventoryChangeTrigger.TriggerInstance(
                    Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(itemPred(Items.DIAMOND))), "got_diamond");

            for (PlayerAdvancements pa : List.of(paAOnline, paADetached, paB)) {
                playerIdx.addListener(pa, pListener);
                consumeIdx.addListener(pa, cListener);
                invIdx.addListener(pa, iListener);
            }

            assertEquals(3, playerIdx.coverageSnapshot().totalListeners());
            assertEquals(3, consumeIdx.coverageSnapshot().totalListeners());
            assertEquals(3, invIdx.coverageSnapshot().totalListeners());

            // Stop Server A -> ONLY Server A's online AND detached players are cleared; Server B stays intact!
            AdvancementIndexRegistry.onServerStopped(serverA);

            assertEquals(1, playerIdx.coverageSnapshot().totalListeners(),
                    "Stopping Server A must clear Server A's buckets while keeping Server B's PlayerTriggerIndex bucket");
            assertEquals(1, consumeIdx.coverageSnapshot().totalListeners(),
                    "Stopping Server A must clear Server A's buckets while keeping Server B's ConsumeItemTriggerIndex bucket");
            assertEquals(1, invIdx.coverageSnapshot().totalListeners(),
                    "Stopping Server A must clear Server A's buckets while keeping Server B's InventoryChangeTriggerIndex bucket");

            assertTrue(consumeIdx.candidateListenersFor(paAOnline, new ItemStack(Items.APPLE)).isEmpty());
            assertTrue(consumeIdx.candidateListenersFor(paADetached, new ItemStack(Items.APPLE)).isEmpty());
            assertEquals(1, consumeIdx.candidateListenersFor(paB, new ItemStack(Items.APPLE)).size(),
                    "Server B's ConsumeItemTriggerIndex listeners MUST survive Server A shutdown");

            assertTrue(invIdx.candidateListenersFor(paAOnline, new ItemStack(Items.DIAMOND)).isEmpty());
            assertTrue(invIdx.candidateListenersFor(paADetached, new ItemStack(Items.DIAMOND)).isEmpty());
            assertEquals(1, invIdx.candidateListenersFor(paB, new ItemStack(Items.DIAMOND)).size(),
                    "Server B's InventoryChangeTriggerIndex listeners MUST survive Server A shutdown");

            // Explicit global reset (server == null) clears remaining buckets
            AdvancementIndexRegistry.onServerStopped(null);
            assertEquals(0, playerIdx.coverageSnapshot().totalListeners());
            assertEquals(0, consumeIdx.coverageSnapshot().totalListeners());
            assertEquals(0, invIdx.coverageSnapshot().totalListeners());
        } finally {
            AdvancementIndexRegistry.unregisterForTest(playerIdx);
            AdvancementIndexRegistry.unregisterForTest(consumeIdx);
            AdvancementIndexRegistry.unregisterForTest(invIdx);
        }
    }

    @Test
    void bP1_02_dispatchFailsClosedToVanillaWhenBucketAbsentButVanillaStillHasListeners() {
        StubTurboServer server = newTurboServer();
        ServerLevel level = newIndexedLevel(server);
        ServerPlayer player = newStubPlayer(server, level, true);
        PlayerAdvancements pa = player.getAdvancements();

        Map<PlayerAdvancements, Set<CriterionTrigger.Listener<PlayerTrigger.TriggerInstance>>> vanillaMap = new HashMap<>();
        var liveListener = listener(new PlayerTrigger.TriggerInstance(Optional.empty()), "unindexed_crit");
        vanillaMap.put(pa, Set.of(liveListener));

        PlayerTriggerIndex idx = new PlayerTriggerIndex("location");
        idx.attachTrigger(new FakeIndexedTrigger<>(idx, vanillaMap));

        // Bucket is absent for pa, YET Vanilla's trigger map has 1 live listener -> MUST return false (delegate to Vanilla)!
        assertFalse(idx.dispatch(player),
                "PlayerTriggerIndex.dispatch MUST return false (fallback to Vanilla) when bucket is missing but Vanilla retains listeners");

        // Once Vanilla genuinely has 0 listeners for pa, returning true (O(1) skip) is safe
        vanillaMap.remove(pa);
        assertTrue(idx.dispatch(player),
                "PlayerTriggerIndex.dispatch may safely skip Vanilla when neither index nor Vanilla has listeners");

        // Same fail-closed check on ConsumeItemTriggerIndex
        Map<PlayerAdvancements, Set<CriterionTrigger.Listener<ConsumeItemTrigger.TriggerInstance>>> consumeMap = new HashMap<>();
        var cListener = listener(new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.empty()), "eat");
        consumeMap.put(pa, Set.of(cListener));

        ConsumeItemTriggerIndex cIdx = new ConsumeItemTriggerIndex("consume_item");
        cIdx.attachTrigger(new FakeIndexedTrigger<>(cIdx, consumeMap));
        assertFalse(cIdx.dispatch(player, new ItemStack(Items.APPLE)),
                "ConsumeItemTriggerIndex.dispatch MUST fail closed when bucket is missing but Vanilla retains listeners");
        consumeMap.remove(pa);
        assertTrue(cIdx.dispatch(player, new ItemStack(Items.APPLE)));
    }

    // =========================================================================
    // 2. B-P1-05 — Server-scoped TurboConfig & runtime hooks isolate coexisting servers
    // =========================================================================

    @Test
    void bP1_05_serverScopedTurboConfigAndRuntimeDispatchIsolateCoexistingServers() {
        StubTurboServer serverA = newTurboServer();
        StubTurboServer serverB = newTurboServer();
        StubIndexedServerLevel levelA = newIndexedLevel(serverA);
        StubIndexedServerLevel levelB = newIndexedLevel(serverB);

        // Bind Server B as the static active fallback context while BOTH servers are live!
        TurboServerContext.bindActive(serverB.turboCtx);
        TurboConfig.syncFieldsFromActive();

        // Disable turbo ONLY on Server A (simulating `/dpturbo disable` on Server A)
        TurboServerAccess.of(serverA).config().setAllEnabled(false);

        // 1. Server-scoped TurboConfig overloads read each server's own context (never cross-leaking active Server B!)
        assertFalse(TurboConfig.isEnabled(serverA));
        assertFalse(TurboConfig.isAdvancementsEnabled(serverA));
        assertFalse(TurboConfig.isAdvancementIndexEnabled(serverA));
        assertFalse(TurboConfig.isEntityIndexEnabled(serverA));
        assertFalse(TurboConfig.isNbtFilterEnabled(serverA));
        assertFalse(TurboConfig.isPredicateFastPathEnabled(serverA));

        assertTrue(TurboConfig.isEnabled(serverB));
        assertTrue(TurboConfig.isAdvancementsEnabled(serverB));
        assertTrue(TurboConfig.isAdvancementIndexEnabled(serverB));
        assertTrue(TurboConfig.isEntityIndexEnabled(serverB));
        assertTrue(TurboConfig.isNbtFilterEnabled(serverB));
        assertTrue(TurboConfig.isPredicateFastPathEnabled(serverB));

        // Null server falls back to active() (Server B)
        assertTrue(TurboConfig.isEnabled(null));

        // 2. Advancement trigger index dispatch respects Server A=disabled vs Server B=enabled
        ServerPlayer playerA = newStubPlayer(serverA, levelA, true);
        ServerPlayer playerB = newStubPlayer(serverB, levelB, true);
        PlayerTriggerIndex pIdx = new PlayerTriggerIndex("tick");
        assertFalse(pIdx.dispatch(playerA),
                "Advancement dispatch on disabled Server A MUST fall back to Vanilla even while Server B is active");
        assertTrue(pIdx.dispatch(playerB),
                "Advancement dispatch on enabled Server B MUST stay enabled");

        // 3. PredicateFastPathSpi respects Server A=disabled vs Server B=enabled
        LootItemCondition cond = WeatherCheck.weather().setRaining(true).build();
        LootContext ctxA = stubLootContext(levelA);
        LootContext ctxB = stubLootContext(levelB);
        PredicateFastPathSpi.CompiledEvaluator spyEval = (c, ctx) -> Boolean.TRUE;
        PredicateFastPathSpi.register(spyEval);
        try {
            assertNull(PredicateFastPathSpi.tryEvaluateAdvancement(cond, ctxA),
                    "PredicateFastPathSpi on disabled Server A MUST skip evaluators even while Server B is active");
            assertEquals(Boolean.TRUE, PredicateFastPathSpi.tryEvaluateAdvancement(cond, ctxB),
                    "PredicateFastPathSpi on enabled Server B MUST invoke evaluators");
        } finally {
            PredicateFastPathSpi.unregister(spyEval);
        }

        // 4. EntitySelectorFastPath respects Server A=disabled vs Server B=enabled & isolates TurboStats
        Entity eA = stubMarker("hero");
        Entity eB = stubMarker("hero");
        levelA.entityIndex.onEntityAdded(eA);
        levelB.entityIndex.onEntityAdded(eB);

        List<Entity> outA = new ArrayList<>();
        assertFalse(EntitySelectorFastPath.tryAddEntities(outA, levelA, null, e -> true, EntityType.MARKER, "hero", null, 10),
                "EntitySelectorFastPath on disabled Server A MUST fall back to Vanilla while Server B is active");
        assertTrue(outA.isEmpty());
        assertEquals(0, serverA.turboCtx.stats().entityLookups());

        List<Entity> outB = new ArrayList<>();
        assertTrue(EntitySelectorFastPath.tryAddEntities(outB, levelB, null, e -> true, EntityType.MARKER, "hero", null, 10),
                "EntitySelectorFastPath on enabled Server B MUST execute fast path");
        assertEquals(List.of(eB), outB);
        assertEquals(1, serverB.turboCtx.stats().entityLookups());
        assertEquals(0, serverA.turboCtx.stats().entityLookups(),
                "Server B entity stats MUST NOT leak into Server A");

        // 5. Server-scoped TurboStats writes isolate collectors
        TurboStats.recordTriggerDispatch(serverA, "tick", 10, 2);
        assertEquals(1, serverA.turboCtx.stats().advTriggerCalls());
        assertEquals(0, serverB.turboCtx.stats().advTriggerCalls());

        // 6. Per-subsystem toggle on Server A leaves Server B untouched
        TurboServerAccess.of(serverA).config().setAllEnabled(true);
        TurboServerAccess.of(serverA).config().setNbtFilterEnabled(false);
        assertTrue(TurboConfig.isEntityIndexEnabled(serverA));
        assertTrue(TurboConfig.isAdvancementsEnabled(serverA));
        assertFalse(TurboConfig.isNbtFilterEnabled(serverA));
        assertTrue(TurboConfig.isNbtFilterEnabled(serverB));
    }

    private static Entity stubMarker(String... tags) {
        Entity e = alloc(Marker.class);
        setField(e, Entity.class, "type", EntityType.MARKER);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        return e;
    }

    private static LootContext stubLootContext(ServerLevel level) {
        LootParams params = new LootParams.Builder(level).create(LootContextParamSets.EMPTY);
        LootContext ctx = alloc(LootContext.class);
        setField(ctx, LootContext.class, "params", params);
        return ctx;
    }

    private record FakeIndexedTrigger<T extends SimpleCriterionTrigger.SimpleInstance>(
            TriggerIndex<T> index,
            Map<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> playersMap
    ) implements IndexedCriterionTrigger<T> {
        @Override public @Nullable TriggerIndex<T> dpturbo$getTriggerIndex() { return index; }
        @Override public void dpturbo$setTriggerIndex(TriggerIndex<T> index) {}
        @Override public Map<PlayerAdvancements, Set<CriterionTrigger.Listener<T>>> dpturbo$getPlayersMap() { return playersMap; }
    }

    static final class StubTurboServer extends DedicatedServer implements TurboServerAccess {
        TurboServerContext turboCtx;

        StubTurboServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public TurboServerContext dpturbo$getServerContext() {
            return turboCtx;
        }
    }

    static final class StubIndexedServerLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer stubServer;
        ServerLevelEntityIndex entityIndex;

        StubIndexedServerLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
    }
}
