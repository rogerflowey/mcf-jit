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
//? } else if >=1.20.5 {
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

        //? if >=1.21 {
        net.minecraft.resources.Identifier dummyId = net.minecraft.resources.Identifier.parse("codex:dummy");
        //? } else {
        //net.minecraft.resources.Identifier dummyId = new net.minecraft.resources.Identifier("codex", "dummy");
        //? }
        Advancement adv = Advancement.Builder.advancement()
                .build(dummyId).value();
        DUMMY_ADV = new AdvancementHolder(dummyId, adv);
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
        //? } else if >=1.20.5 {
        //return new ItemPredicate(Optional.of(hs), MinMaxBounds.Ints.ANY, DataComponentPredicate.EMPTY, Map.of());
        //? } else {
        //return new ItemPredicate(Optional.empty(), Optional.of(hs), MinMaxBounds.Ints.ANY, MinMaxBounds.Ints.ANY, List.of(), List.of(), Optional.empty(), Optional.empty());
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

    // =========================================================================
    // 3. P0-14 — Per-MinecraftServer SharedState isolation & concurrent dispatch
    // =========================================================================

    @Test
    void p0_14_triggerSharedStateIsScopedPerMinecraftServerAndTornDownCleanlyOnStop() throws Exception {
        StubTurboServer serverA = newTurboServer();
        StubTurboServer serverB = newTurboServer();
        StubIndexedServerLevel levelA = newIndexedLevel(serverA);
        StubIndexedServerLevel levelB = newIndexedLevel(serverB);
        ServerPlayer playerA = newStubPlayer(serverA, levelA, true);
        ServerPlayer playerB = newStubPlayer(serverB, levelB, true);

        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_p0_14");
        PlayerTriggerIndex locIdx = new PlayerTriggerIndex("test_loc_p0_14");
        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("test_consume_p0_14");
        AdvancementIndexRegistry.registerForTest(invIdx);
        AdvancementIndexRegistry.registerForTest(locIdx);
        AdvancementIndexRegistry.registerForTest(consumeIdx);

        try {
            var invL = listener(new InventoryChangeTrigger.TriggerInstance(
                    Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(itemPred(Items.DIAMOND))
            ), "has_diamond");
            var locL = listener(new PlayerTrigger.TriggerInstance(Optional.empty()), "tick_any");
            var consumeL = listener(new ConsumeItemTrigger.TriggerInstance(
                    Optional.empty(), Optional.of(itemPred(Items.APPLE))), "eat_apple");

            invIdx.addListener(playerA.getAdvancements(), invL);
            invIdx.addListener(playerB.getAdvancements(), invL);
            locIdx.addListener(playerA.getAdvancements(), locL);
            locIdx.addListener(playerB.getAdvancements(), locL);
            consumeIdx.addListener(playerA.getAdvancements(), consumeL);
            consumeIdx.addListener(playerB.getAdvancements(), consumeL);

            // Each server MUST own a completely distinct SharedState anchored on its TurboServerContext
            Object invStateA = serverA.turboCtx.getTriggerState(invIdx);
            Object invStateB = serverB.turboCtx.getTriggerState(invIdx);
            assertNotNull(invStateA);
            assertNotNull(invStateB);
            assertNotSame(invStateA, invStateB, "Server A and Server B MUST NOT share InventoryChangeTrigger SharedState");

            assertNotSame(serverA.turboCtx.getTriggerState(locIdx), serverB.turboCtx.getTriggerState(locIdx));
            assertNotSame(serverA.turboCtx.getTriggerState(consumeIdx), serverB.turboCtx.getTriggerState(consumeIdx));

            // Concurrent multi-server stress: Server A dispatches while Server B mutates its own SharedState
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
                        var dynL = listener(new InventoryChangeTrigger.TriggerInstance(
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

            // Stopping Server A removes and clears ONLY Server A's SharedState; Server B stays intact!
            AdvancementIndexRegistry.onServerStopped(serverA);
            assertNull(serverA.turboCtx.getTriggerState(invIdx), "Stopped Server A must release its SharedState");
            assertNull(serverA.turboCtx.getTriggerState(locIdx));
            assertNull(serverA.turboCtx.getTriggerState(consumeIdx));
            assertSame(invStateB, serverB.turboCtx.getTriggerState(invIdx),
                    "Stopping Server A must leave Server B's SharedState completely intact");
            assertEquals(1, invIdx.sharedActiveEntryCount());
            assertTrue(invIdx.dispatch(playerB, null, new ItemStack(Items.DIRT)));
        } finally {
            AdvancementIndexRegistry.unregisterForTest(invIdx);
            AdvancementIndexRegistry.unregisterForTest(locIdx);
            AdvancementIndexRegistry.unregisterForTest(consumeIdx);
            invIdx.clear();
            locIdx.clear();
            consumeIdx.clear();
        }
    }

    // =========================================================================
    // 4. P1-47 — Multi-item InventoryChangeTrigger grants after silent armor/offhand equip
    // =========================================================================

    @Test
    void p1_47_multiItemInventoryChangeGrantsAfterDispenserOrItemReplaceArmorEquipAndUnrelatedMove() {
        StubTurboServer server = newTurboServer();
        StubIndexedServerLevel level = newIndexedLevel(server);
        ServerPlayer player = alloc(ServerPlayer.class);
        RecordingPlayerAdvancements pa = alloc(RecordingPlayerAdvancements.class);
        pa.awarded = new ArrayList<>();
        setField(pa, PlayerAdvancements.class, "playerList", server.getPlayerList());
        setField(pa, PlayerAdvancements.class, "player", player);
        setField(player, ServerPlayer.class, "advancements", pa);
        setField(player, Entity.class, "level", level);

        StubInventory inv = alloc(StubInventory.class);
        inv.slots = new ItemStack[41];
        Arrays.fill(inv.slots, ItemStack.EMPTY);
        inv.slots[0] = new ItemStack(Items.COBBLESTONE, 16);

        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("test_inv_p1_47");
        var armorMulti = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND_HELMET), itemPred(Items.DIAMOND_CHESTPLATE))
        ), "diamond_armor_pair");
        var singleDiamond = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND))
        ), "single_diamond");

        invIdx.addListener(pa, armorMulti);
        invIdx.addListener(pa, singleDiamond);

        // 1. Initial unrelated cobblestone move (previously cleared one-shot pendingInitialMultiItemScan!)
        assertTrue(invIdx.dispatch(player, inv, new ItemStack(Items.COBBLESTONE)));
        assertTrue(pa.awarded.isEmpty());
        // Verify zero wasted candidate evaluations when inventory lacks both DIAMOND and anchor armor!
        assertEquals(0, server.turboCtx.stats().advCandidateListeners(),
                "Unrelated cobblestone inventory with no matching anchor must evaluate 0 candidates");

        // 2. Simulate dispenser / `/item replace` equipping armor into slots 38 & 39 while a chest is open
        //    (NO InventoryChangeTrigger.trigger fired for the armor slots!)
        inv.slots[39] = new ItemStack(Items.DIAMOND_HELMET);
        inv.slots[38] = new ItemStack(Items.DIAMOND_CHESTPLATE);

        // 3. Player moves unrelated cobblestone inside the chest -> Vanilla scans all 41 slots and grants!
        assertTrue(invIdx.dispatch(player, inv, new ItemStack(Items.COBBLESTONE)));
        assertEquals(List.of("diamond_armor_pair"), pa.awarded,
                "P1-47: Multi-item InventoryChangeTrigger MUST grant after silent armor equip + unrelated move");

        // 4. Duplicate anchor stacks (two helmets) MUST NOT double-grant the multi-item criterion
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
            //? if >=1.21.5 {
            super(null, null);
            //? } else {
            //super(null);
            //? }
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
