package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.StringReader;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.nbt.*;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.monster.skeleton.Skeleton;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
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
 * Targeted regression suite covering every verified P0/P1 correctness fix and the
 * {@code stellarity_aj} hot-path macro-dispatch performance fix in {@code :fabric-1.21.11}.
 */
class FabricAuditFixesRegressionTest {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 100;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        ServerJitManager.shutdown(null);
        McfJitPredicateFastPathProvider.INSTANCE.setEnabled(true);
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

    private static Object getField(Object target, Class<?> declaring, String name) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static Entity stubEntity(EntityType<?> type, String... tags) {
        Entity e = alloc(Marker.class);
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "type", type);
        Set<String> tagSet = new LinkedHashSet<>(Arrays.asList(tags));
        setField(e, Entity.class, "tags", tagSet);
        setField(e, Entity.class, "position", Vec3.ZERO);
        setField(e, Entity.class, "deltaMovement", Vec3.ZERO);
        return e;
    }

    private static HiddenClassLoader.LoadedClass fakeLoadedClass(MethodHandle mh) {
        return new HiddenClassLoader.LoadedClass(FabricAuditFixesRegressionTest.class, mh, new byte[0], ConstPool.EMPTY);
    }

    // =========================================================================
    // 1. P1 PERF — stellarity_aj hot macro dispatch ZERO objective snapshots
    // =========================================================================

    @Test
    void hotMacroDispatchAvoidsObjectiveSnapshotAndLibraryLookup() throws Throwable {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        ResourceId fnId = ResourceId.parse("stellarity:hot_macro");
        IrFunction macroIr = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("x", MacroParamSchema.MacroParamType.INT)),
                new Region(List.of()),
                ConstPool.EMPTY
        );

        AtomicInteger calls = new AtomicInteger(0);
        MethodHandle body = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "macroNoOpBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, String.class, Object[].class)
        ).bindTo(calls);

        // Install compiled slot directly into TieredCallSiteRuntime's macroSlots (simulating post-warmup Tier-1)
        mgr.resolveMacroCallSite(fnId);
        mgr.registerMacroParamSchemaForTest(fnId, macroIr.params());
        @SuppressWarnings("unchecked")
        Map<ResourceId, TieredCallSiteRuntime.FunctionSlot> macroSlots =
                (Map<ResourceId, TieredCallSiteRuntime.FunctionSlot>) getField(mgr.runtime(), TieredCallSiteRuntime.class, "macroSlots");
        TieredCallSiteRuntime.FunctionSlot slot = macroSlots.get(fnId);
        assertNotNull(slot);
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "macroParams", macroIr.params());
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "loadedClass", fakeLoadedClass(body));
        slot.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);

        CompoundTag args = new CompoundTag();
        args.putInt("x", 42);
        JitExecState state = new JitExecState();
        state.reset(10000, 1000, false);

        long snapsBefore = mgr.objectiveSnapshotCount();
        for (int i = 0; i < 500; i++) {
            ExecOutcome out = mgr.tryInvokeFromRuntime(
                    fnId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld",
                    args, null, null, false, false);
            assertEquals(ExecOutcome.EXECUTED_OK, out);
        }
        assertEquals(500, calls.get());
        assertEquals(snapsBefore, mgr.objectiveSnapshotCount(),
                "Hot compiled macro dispatch MUST NEVER snapshot scoreboard objective kinds!");
    }

    @SuppressWarnings("unused")
    private static void macroNoOpBody(
            AtomicInteger counter,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim, Object[] args
    ) {
        counter.incrementAndGet();
        state.hasReturned = true;
        state.returnSuccess = true;
        state.returnValue = (args != null && args.length > 0 && args[0] instanceof Number n) ? n.intValue() : 0;
    }

    // =========================================================================
    // 2. ANNOTATED_OPAQUE_CMD — /give & gameplay commands delegate via Vanilla dispatcher with exact EffectSummary
    // =========================================================================

    @Test
    void annotatedGiveAndGameplayCommandsPreserveExactEffectsAndBlockCache() {
        McFunctionParser parser = new McFunctionParser();

        // /give MUST lift to ANNOTATED_OPAQUE_CMD (callback-capable, does NOT invalidate block cache)
        IrFunction giveFn = parser.parseFunction(
                ResourceId.parse("demo:annotated_give"),
                "give @s minecraft:diamond[max_stack_size=1] 101");
        IrOp.Intrinsic giveOp = assertInstanceOf(IrOp.Intrinsic.class, giveFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, giveOp.desc());
        assertEquals("give @s minecraft:diamond[max_stack_size=1] 101",
                ((Expr.Const) giveOp.args().get(0)).value());
        assertEquals(Boolean.FALSE, ((Expr.Const) giveOp.args().get(1)).value(),
                "/give must not invalidate the 16^3 block section cache");
        EffectSummary giveEff = assertInstanceOf(EffectSummary.class, ((Expr.Const) giveOp.args().get(2)).value());
        assertFalse(giveEff.opaqueWorldBarrier());
        assertSame(ScoreEffect.ALL, giveEff.scores(), "Callback-capable /give must flush/reload scores");
        assertSame(StorageEffect.ALL, giveEff.storage());
        assertTrue(giveEff.writesWorldGlobals());

        // Non-player /effect give MUST stay non-barrier with zero score/storage flush
        IrFunction effFn = parser.parseFunction(
                ResourceId.parse("demo:annotated_effect"),
                "effect give @e[type=zombie] minecraft:speed 10 1");
        IrOp.Intrinsic effOp = assertInstanceOf(IrOp.Intrinsic.class, effFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, effOp.desc());
        assertEquals(Boolean.FALSE, ((Expr.Const) effOp.args().get(1)).value());
        EffectSummary effSummary = assertInstanceOf(EffectSummary.class, ((Expr.Const) effOp.args().get(2)).value());
        assertFalse(effSummary.opaqueWorldBarrier());
        assertEquals(ScoreEffect.NONE, effSummary.scores());
        assertEquals(StorageEffect.NONE, effSummary.storage());
        assertFalse(effSummary.writesBlocks());

        // Runtime invokeAnnotatedCommand(..., invalidatesBlockCache=false) preserves the cached chunk section!
        JitExecState state = new JitExecState();
        Object sentinel = new Object();
        state.cachedChunkSection = sentinel;
        state.cachedSecX = 3;
        state.cachedSecY = 4;
        state.cachedSecZ = 5;
        Mc12111RuntimeOps.invokeAnnotatedCommand(state, null, "", false);
        assertSame(sentinel, state.cachedChunkSection,
                "invalidatesBlockCache=false MUST preserve the 16^3 chunk section cache");
        assertEquals(3, state.cachedSecX);
        assertFalse(state.lastSuccess);

        // Verify superseded hand-rolled methods stay deleted across all 7 domain bridge classes & facade
        Set<String> allDomainNames = new HashSet<>();
        for (Class<?> cls : ServerJitManager.DOMAIN_CLASSES.values()) {
            Arrays.stream(cls.getDeclaredMethods()).map(Method::getName).forEach(allDomainNames::add);
        }
        Arrays.stream(Mc12111RuntimeOps.class.getDeclaredMethods()).map(Method::getName).forEach(allDomainNames::add);
        for (String removed : List.of("playerGiveItem", "worldSetBlock", "effectGive", "effectClear",
                "attributeOp", "scheduleFunction", "scheduleClear", "worldSummon", "entityDamage",
                "playerXp", "playerGameMode", "entityRide", "entityEnchant", "worldBossbar",
                "scoreTeam", "scoreDisplay", "triggerScore", "invokeItemBlockOp")) {
            assertFalse(allDomainNames.contains(removed), "Superseded method still present: " + removed);
        }
    }

    // =========================================================================
    // 3. P0 #2 — Fast selector worldLimited parity, empty tag=, multi type=!
    // =========================================================================

    @Test
    void fastSelectorMatchesVanillaWorldLimitedEmptyTagAndMultiNegatedTypes() throws Exception {
        // Exact Vanilla EntitySelector.isWorldLimited() parity across selector forms
        String[] selectors = {
                "@a", "@p", "@r", "@e", "@n", "@e[tag=foo]",
                "@a[distance=..10]", "@e[distance=5..]", "@e[x=0,y=64,z=0]", "@e[dx=5]"
        };
        for (String raw : selectors) {
            boolean vanillaWorldLimited = new EntitySelectorParser(new StringReader(raw), true).parse().isWorldLimited();
            SelectorRuntimeOps.CompiledSelector compiled = Mc12111RuntimeOps.compileSelector(SelectorPlan.parse(raw));
            assertEquals(vanillaWorldLimited, compiled.worldLimited,
                    "worldLimited mismatch for selector: " + raw);
        }

        // Empty tag= MUST match ONLY untagged entities; tag=! MUST match ONLY tagged entities!
        Entity untagged = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        Entity tagged = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "important");

        var selNoTags = Mc12111RuntimeOps.compileSelector(SelectorPlan.parse("@e[tag=]"));
        assertTrue(selNoTags.fastPath);
        assertTrue(selNoTags.requireNoTags);
        assertTrue(Mc12111RuntimeOps.matchesFast(null, untagged, 0, 0, 0, selNoTags));
        assertFalse(Mc12111RuntimeOps.matchesFast(null, tagged, 0, 0, 0, selNoTags),
                "@e[tag=] MUST NOT match tagged entities!");

        var selAnyTag = Mc12111RuntimeOps.compileSelector(SelectorPlan.parse("@e[tag=!]"));
        assertTrue(selAnyTag.fastPath);
        assertTrue(selAnyTag.requireAnyTag);
        assertFalse(Mc12111RuntimeOps.matchesFast(null, untagged, 0, 0, 0, selAnyTag));
        assertTrue(Mc12111RuntimeOps.matchesFast(null, tagged, 0, 0, 0, selAnyTag));

        // Multiple negated types: @e[type=!zombie,type=!skeleton] MUST exclude BOTH!
        var selMultiNegType = Mc12111RuntimeOps.compileSelector(SelectorPlan.parse("@e[type=!zombie,type=!skeleton]"));
        assertTrue(selMultiNegType.fastPath);
        assertEquals(2, selMultiNegType.excludedTypes.size());
        assertFalse(Mc12111RuntimeOps.matchesFast(null, stubEntity(/*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/), 0, 0, 0, selMultiNegType));
        assertFalse(Mc12111RuntimeOps.matchesFast(null, stubEntity(/*? if >=26.3 {*/ EntityTypes.SKELETON /*?} else {*/ /*EntityType.SKELETON*/ /*?}*/), 0, 0, 0, selMultiNegType));
        assertTrue(Mc12111RuntimeOps.matchesFast(null, untagged, 0, 0, 0, selMultiNegType));

        // Multi-dimension @e[tag=global] searches across ALL levels, while @e[tag=global,distance=..10] stays world-limited!
        Entity owEnt = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "global");
        Entity netherEnt = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "global");
        ServerLevelWithEntities owLevel = alloc(ServerLevelWithEntities.class);
        ServerLevelWithEntities netherLevel = alloc(ServerLevelWithEntities.class);
        MinecraftServer multiDimServer = alloc(DedicatedServer.class);
        Map<Object, ServerLevel> levelsMap = new LinkedHashMap<>();
        levelsMap.put("overworld", owLevel);
        levelsMap.put("nether", netherLevel);
        setField(multiDimServer, MinecraftServer.class, "levels", levelsMap);
        setField(owLevel, ServerLevelWithEntities.class, "entities", List.of(owEnt));
        setField(owLevel, ServerLevelWithEntities.class, "stubServer", multiDimServer);
        setField(netherLevel, ServerLevelWithEntities.class, "entities", List.of(netherEnt));
        setField(netherLevel, ServerLevelWithEntities.class, "stubServer", multiDimServer);

        List<Entity> crossDimFound = Mc12111RuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@e[tag=global]"), true);
        assertEquals(2, crossDimFound.size(), "@e[tag=global] without spatial bounds MUST search all dimensions");
        assertTrue(crossDimFound.contains(owEnt));
        assertTrue(crossDimFound.contains(netherEnt));

        List<Entity> worldLimitedFound = Mc12111RuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@e[tag=global,distance=..10]"), true);
        assertEquals(1, worldLimitedFound.size(), "@e[tag=global,distance=..10] MUST remain limited to caller level");
        assertTrue(worldLimitedFound.contains(owEnt));

        // Multi-dimension @a searches PlayerList.getPlayers() across dimensions, while @a[distance=..10] stays in caller level!
        ServerPlayer owPlayer = alloc(ServerPlayer.class);
        setField(owPlayer, Entity.class, "id", nextEntityId++);
        setField(owPlayer, Entity.class, "type", /*? if >=26.3 {*/ EntityTypes.PLAYER /*?} else {*/ /*EntityType.PLAYER*/ /*?}*/);
        setField(owPlayer, Entity.class, "tags", new LinkedHashSet<>());
        setField(owPlayer, Entity.class, "position", Vec3.ZERO);
        ServerPlayer netherPlayer = alloc(ServerPlayer.class);
        setField(netherPlayer, Entity.class, "id", nextEntityId++);
        setField(netherPlayer, Entity.class, "type", /*? if >=26.3 {*/ EntityTypes.PLAYER /*?} else {*/ /*EntityType.PLAYER*/ /*?}*/);
        setField(netherPlayer, Entity.class, "tags", new LinkedHashSet<>());
        setField(netherPlayer, Entity.class, "position", Vec3.ZERO);

        net.minecraft.server.players.PlayerList fakePlayerList =
                alloc(net.minecraft.server.dedicated.DedicatedPlayerList.class);
        setField(fakePlayerList, net.minecraft.server.players.PlayerList.class, "players", List.of(owPlayer, netherPlayer));
        setField(multiDimServer, MinecraftServer.class, "playerList", fakePlayerList);
        setField(owLevel, ServerLevelWithEntities.class, "levelPlayers", List.of(owPlayer));

        List<Entity> allPlayers = Mc12111RuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@a"), true);
        assertEquals(2, allPlayers.size(), "@a without spatial bounds MUST find players across all dimensions");
        List<Entity> localPlayers = Mc12111RuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@a[distance=..10]"), true);
        assertEquals(1, localPlayers.size(), "@a[distance=..10] MUST search only caller level");
    }

    // =========================================================================
    // 4. P0 #3 — modifyMcTagPath non-list preservation & exact insert bounds
    // =========================================================================

    @Test
    void modifyMcTagPathPreservesNonListsAndEnforcesExactVanillaInsertBounds() {
        // 1. Append / prepend / insert on existing non-list MUST fail and preserve existing CompoundTag!
        CompoundTag root = new CompoundTag();
        CompoundTag config = new CompoundTag();
        config.putInt("important", 123);
        root.put("config", config);

        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("config"),
                StorageOpKind.APPEND, IntTag.valueOf(1)));
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("config"),
                StorageOpKind.PREPEND, IntTag.valueOf(1)));
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("config"),
                StorageOpKind.INSERT, IntTag.valueOf(1), 0));
        assertInstanceOf(CompoundTag.class, root.get("config"));
        assertEquals(123, ((CompoundTag) root.get("config")).getIntOr("important", -1));

        // 2. Merge on existing non-compound MUST fail and preserve original primitive!
        root.putInt("num", 42);
        CompoundTag patch = new CompoundTag();
        patch.putInt("a", 1);
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("num"),
                StorageOpKind.MERGE, patch));
        assertEquals(IntTag.valueOf(42), root.get("num"));

        // 3. Out-of-range insert MUST fail without clamping!
        ListTag items = new ListTag();
        items.add(IntTag.valueOf(10));
        items.add(IntTag.valueOf(20));
        root.put("items", items);

        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(99), 5));
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(99), -4));
        assertEquals(2, items.size());

        // 4. Exact Vanilla negative-offset insert: -1 appends at size, -3 prepends at 0 (for size 2)
        assertTrue(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(30), -1));
        assertEquals(List.of(IntTag.valueOf(10), IntTag.valueOf(20), IntTag.valueOf(30)), items);
        assertTrue(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(5), -4));
        assertEquals(List.of(IntTag.valueOf(5), IntTag.valueOf(10), IntTag.valueOf(20), IntTag.valueOf(30)), items);

        // 5. Out-of-range insert into missing nested path MUST NOT leave stray empty parent compounds!
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("missing.nested"),
                StorageOpKind.INSERT, IntTag.valueOf(1), 5));
        assertFalse(root.contains("missing"));

        // 6. IntArrayTag (CollectionTag) append works for IntTag and rejects incompatible StringTag
        root.put("arr", new IntArrayTag(new int[]{1, 2}));
        assertTrue(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("arr"),
                StorageOpKind.APPEND, IntTag.valueOf(3)));
        assertArrayEquals(new int[]{1, 2, 3}, ((IntArrayTag) root.get("arr")).getAsIntArray());
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("arr"),
                StorageOpKind.APPEND, StringTag.valueOf("bad")));
        assertArrayEquals(new int[]{1, 2, 3}, ((IntArrayTag) root.get("arr")).getAsIntArray());

        // 7. No-op merge returns false (Vanilla ERROR_MERGE_UNCHANGED parity)
        CompoundTag unchanged = new CompoundTag();
        unchanged.putInt("important", 123);
        assertFalse(Mc12111RuntimeOps.modifyMcTagPath(root, CompiledPath.parse("config"),
                StorageOpKind.MERGE, unchanged));
    }

    // =========================================================================
    // 5. ANNOTATED_OPAQUE_CMD — /setblock, /fill, /clone preserve exact effects & invalidate block cache
    // =========================================================================

    @Test
    void annotatedBlockCommandsPreserveExactEffectsAndInvalidateBlockCache() {
        McFunctionParser parser = new McFunctionParser();

        // setblock replace: writesBlocks=true, readsBlocks=false, no entity spawn, invalidatesBlockCache=true
        IrFunction replaceFn = parser.parseFunction(
                ResourceId.parse("demo:sb_replace"), "setblock ~ ~ ~ minecraft:stone replace");
        IrOp.Intrinsic replaceOp = assertInstanceOf(IrOp.Intrinsic.class, replaceFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, replaceOp.desc());
        assertEquals(Boolean.TRUE, ((Expr.Const) replaceOp.args().get(1)).value());
        EffectSummary replaceEff = assertInstanceOf(EffectSummary.class, ((Expr.Const) replaceOp.args().get(2)).value());
        assertFalse(replaceEff.opaqueWorldBarrier());
        assertEquals(ScoreEffect.NONE, replaceEff.scores());
        assertEquals(StorageEffect.NONE, replaceEff.storage());
        assertFalse(replaceEff.readsBlocks());
        assertTrue(replaceEff.writesBlocks());
        assertFalse(replaceEff.entities().spawnsEntities());

        // setblock destroy: readsBlocks=true, writesBlocks=true, spawns minecraft:item entity, invalidatesBlockCache=true
        IrFunction destroyFn = parser.parseFunction(
                ResourceId.parse("demo:sb_destroy"), "setblock ~ ~ ~ minecraft:air destroy");
        IrOp.Intrinsic destroyOp = assertInstanceOf(IrOp.Intrinsic.class, destroyFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, destroyOp.desc());
        assertEquals(Boolean.TRUE, ((Expr.Const) destroyOp.args().get(1)).value());
        EffectSummary destroyEff = assertInstanceOf(EffectSummary.class, ((Expr.Const) destroyOp.args().get(2)).value());
        assertTrue(destroyEff.readsBlocks());
        assertTrue(destroyEff.writesBlocks());
        assertTrue(destroyEff.entities().spawnsEntities());
        assertEquals(SelectorPlan.typeBit("minecraft:item"), destroyEff.entities().writeTypeMask());

        // setblock keep: readsBlocks=true, writesBlocks=true, no spawn, invalidatesBlockCache=true
        IrFunction keepFn = parser.parseFunction(
                ResourceId.parse("demo:sb_keep"), "setblock 0 64 0 minecraft:glass keep");
        IrOp.Intrinsic keepOp = assertInstanceOf(IrOp.Intrinsic.class, keepFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, keepOp.desc());
        assertEquals(Boolean.TRUE, ((Expr.Const) keepOp.args().get(1)).value());
        EffectSummary keepEff = assertInstanceOf(EffectSummary.class, ((Expr.Const) keepOp.args().get(2)).value());
        assertTrue(keepEff.readsBlocks());
        assertTrue(keepEff.writesBlocks());
        assertFalse(keepEff.entities().spawnsEntities());

        // Runtime invokeAnnotatedCommand(..., invalidatesBlockCache=true) MUST clear cached chunk section!
        JitExecState state = new JitExecState();
        state.cachedChunkSection = new Object();
        state.cachedChunkLevel = new Object();
        state.cachedSecX = 11;
        state.cachedSecY = 4;
        state.cachedSecZ = -7;
        Mc12111RuntimeOps.invokeAnnotatedCommand(state, null, "", true);
        assertNull(state.cachedChunkSection, "invalidatesBlockCache=true MUST null cachedChunkSection");
        assertNull(state.cachedChunkLevel, "invalidatesBlockCache=true MUST null cachedChunkLevel");
        assertEquals(Integer.MIN_VALUE, state.cachedSecX);
        assertEquals(Integer.MIN_VALUE, state.cachedSecY);
        assertEquals(Integer.MIN_VALUE, state.cachedSecZ);
    }

    // =========================================================================
    // 6. P0 #5 — 3-state ExecOutcome, no double-exec, immediate callsite invalidation
    // =========================================================================

    @Test
    void midExecFailureInvalidatesSlotAndCallSiteAndNeverRequestsVanillaReExec() throws Throwable {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        ResourceId fnId = ResourceId.parse("demo:fail_mid");
        mgr.resolveDirectCallSite(fnId);
        @SuppressWarnings("unchecked")
        Map<ResourceId, TieredCallSiteRuntime.FunctionSlot> plainSlots =
                (Map<ResourceId, TieredCallSiteRuntime.FunctionSlot>) getField(mgr.runtime(), TieredCallSiteRuntime.class, "plainSlots");
        TieredCallSiteRuntime.FunctionSlot slot = plainSlots.get(fnId);

        AtomicInteger sideEffects = new AtomicInteger(0);
        MethodHandle failingHandle = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "plainFailingBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, String.class)
        ).bindTo(sideEffects);

        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "loadedClass", fakeLoadedClass(failingHandle));
        slot.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);
        slot.callSite.setTarget(failingHandle);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);

        // Trigger mid-exec failure via tryInvokeFromRuntime
        ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld",
                null, null, null, false, false);

        assertEquals(ExecOutcome.MID_EXEC_FAILED, outcome,
                "Mid-execution throw MUST return MID_EXEC_FAILED (never PRE_EXEC_FALLBACK)");
        assertEquals(1, sideEffects.get(), "Side effect must have executed once and NOT re-executed");
        assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, slot.tier());
        assertNull(slot.loadedClass());
        assertNotSame(failingHandle, slot.callSite.getTarget(),
                "Failed slot's MutableCallSite MUST be immediately reset away from failing handle");

        // Subsequent call must cleanly see FAILED_FALLBACK -> PRE_EXEC_FALLBACK (0 additional side effects)
        ExecOutcome second = mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld",
                null, null, null, false, false);
        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, second);
        assertEquals(1, sideEffects.get());
    }

    @SuppressWarnings("unused")
    private static void plainFailingBody(
            AtomicInteger sideEffects,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim
    ) {
        sideEffects.incrementAndGet();
        throw new IllegalStateException("simulated read-only objective write");
    }

    // =========================================================================
    // 7. P0 #6 — Shared command quota & fork budget across Vanilla <-> JIT
    // =========================================================================

    private static final class TestExecutionContext extends ExecutionContext<CommandSourceStack>
            implements AccessorExecutionContext {
        private int quota;
        private int depth;
        private final Deque<CommandQueueEntry<?>> queue = new ArrayDeque<>();
        private final List<CommandQueueEntry<?>> topCommands = new ArrayList<>();

        TestExecutionContext(int commandLimit, int forkLimit) {
            super(commandLimit, forkLimit, InactiveProfiler.INSTANCE);
            this.quota = commandLimit;
        }

        @Override public int mcfjit$getCommandQuota() { return quota; }
        @Override public void mcfjit$setCommandQuota(int quota) { this.quota = quota; }
        @Override public Deque<CommandQueueEntry<?>> mcfjit$getCommandQueue() { return queue; }
        @Override public List<CommandQueueEntry<?>> mcfjit$getNewTopCommands() { return topCommands; }
        @Override public int mcfjit$getCurrentFrameDepth() { return depth; }
        @Override public void mcfjit$setCurrentFrameDepth(int depth) { this.depth = depth; }
        @Override public boolean mcfjit$isQueueOverflow() { return false; }
        @Override public void mcfjit$pushNewCommands() {
            for (int i = topCommands.size() - 1; i >= 0; i--) {
                queue.addFirst(topCommands.get(i));
            }
            topCommands.clear();
        }
    }

    @Test
    void sharedQuotaAndForkBudgetPropagateAcrossNestedJitAndEnclosingExecutionContext() {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        TestExecutionContext enclosing = new TestExecutionContext(100, 50);

        // Outer JIT frame inherits quota=100, forks=50 from enclosing ExecutionContext
        JitExecState outer = mgr.borrowState(null, enclosing);
        assertEquals(100, outer.remainingQuota);
        assertEquals(50, outer.remainingForks);

        // Outer executes 35 commands & 12 forks
        outer.remainingQuota -= 35;
        outer.remainingForks -= 12;

        // Nested JIT frame inherits remaining 65 quota & 38 forks
        JitExecState inner = mgr.borrowState(null, enclosing);
        assertEquals(65, inner.remainingQuota);
        assertEquals(38, inner.remainingForks);

        // Inner executes 20 commands & 10 forks
        inner.remainingQuota -= 20;
        inner.remainingForks -= 10;

        mgr.releaseState(inner, enclosing);
        assertEquals(45, outer.remainingQuota, "Nested quota consumption must propagate to parent JIT state");
        assertEquals(28, outer.remainingForks, "Nested fork consumption must propagate to parent JIT state");
        assertEquals(45, enclosing.mcfjit$getCommandQuota(), "Shared quota must deduct from enclosing ExecutionContext");

        outer.remainingQuota -= 15;
        mgr.releaseState(outer, enclosing);
        assertEquals(30, enclosing.mcfjit$getCommandQuota());

        // Exhausted JitExecState MUST NOT run Vanilla fallback commands in runSynchronouslyInFreshContext!
        JitExecState exhausted = new JitExecState();
        exhausted.reset(0, 10, false);
        AtomicBoolean ranFallback = new AtomicBoolean(false);
        Mc12111RuntimeOps.runSynchronouslyInFreshContext(null, exhausted, ctx -> ranFallback.set(true));
        assertFalse(ranFallback.get(), "Exhausted quota MUST block nested Vanilla fallback execution");
    }

    // =========================================================================
    // 8. P1 #7 — Strict macro parameter validation rejects missing/invalid args
    // =========================================================================

    @Test
    void strictMacroBindingRejectsMissingAndTypeIncompatibleArgumentsPreExec() throws Throwable {
        IrFunction macroFn = new IrFunction(
                ResourceId.parse("demo:strict_macro"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("value", MacroParamSchema.MacroParamType.INT),
                        new MacroParamSchema("scale", MacroParamSchema.MacroParamType.DOUBLE),
                        new MacroParamSchema("fn", MacroParamSchema.MacroParamType.RESOURCE_ID),
                        new MacroParamSchema("label", MacroParamSchema.MacroParamType.STRING)
                ),
                new Region(List.of()),
                ConstPool.EMPTY
        );

        // Null compound or empty compound -> rejected (null -> PRE_EXEC_FALLBACK)
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, null));
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, new CompoundTag()));

        // Missing one required parameter -> rejected
        CompoundTag missingOne = new CompoundTag();
        missingOne.putInt("value", 5);
        missingOne.putDouble("scale", 1.5);
        missingOne.putString("fn", "demo:ok");
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, missingOne));

        // Double passed to INT slot -> rejected (Vanilla Brigadier rejects "1.5" for int!)
        CompoundTag badInt = missingOne.copy();
        badInt.putString("label", "hi");
        badInt.putDouble("value", 1.5);
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, badInt));

        // Non-numeric string passed to INT slot -> rejected
        CompoundTag badStrInt = missingOne.copy();
        badStrInt.putString("label", "hi");
        badStrInt.putString("value", "not_a_number");
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, badStrInt));

        // Invalid ResourceId -> rejected
        CompoundTag badId = missingOne.copy();
        badId.putString("label", "hi");
        badId.putString("fn", "INVALID SPACE!");
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, badId));

        // Valid arguments -> accepted!
        CompoundTag valid = missingOne.copy();
        valid.putString("label", "hello");
        Object[] bound = ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, valid);
        assertNotNull(bound);
        assertEquals(4, bound.length);
        assertEquals(5, bound[0]);
        assertEquals(1.5, bound[1]);
        assertEquals("demo:ok", bound[2]);
        assertEquals("hello", bound[3]);

        // Also verify string-encoded integer is accepted
        CompoundTag strInt = valid.copy();
        strInt.putString("value", "-123");
        assertNotNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, strInt));

        // Verify tryInvokeFromRuntime with `{}` returns PRE_EXEC_FALLBACK without running compiled body!
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        ResourceId fnId = macroFn.id();
        mgr.resolveMacroCallSite(fnId);
        mgr.registerMacroParamSchemaForTest(fnId, macroFn.params());
        @SuppressWarnings("unchecked")
        Map<ResourceId, TieredCallSiteRuntime.FunctionSlot> macroSlots =
                (Map<ResourceId, TieredCallSiteRuntime.FunctionSlot>) getField(mgr.runtime(), TieredCallSiteRuntime.class, "macroSlots");
        TieredCallSiteRuntime.FunctionSlot slot = macroSlots.get(fnId);
        AtomicInteger invoked = new AtomicInteger(0);
        MethodHandle mh = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "macroNoOpBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, String.class, Object[].class)
        ).bindTo(invoked);
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "macroParams", macroFn.params());
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "loadedClass", fakeLoadedClass(mh));
        slot.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        assertEquals(
                ExecOutcome.PRE_EXEC_FALLBACK,
                mgr.tryInvokeFromRuntime(fnId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld",
                        new CompoundTag(), null, null, false, false)
        );
        assertEquals(0, invoked.get(), "Compiled macro MUST NOT execute when required args are missing!");
    }

    // =========================================================================
    // 9. P1 #8 — evalFunctionPredicate #tag short-circuits on first explicit return
    // 10. P1 #9 — invokeTagWithMacroArgs return parity across compiled callees
    // =========================================================================

    @Test
    void functionTagPredicateShortCircuitsOnFirstExplicitReturnAndTagMacroPreservesReturn() throws Throwable {
        ServerJitManager mgr = ServerJitManager.getOrCreate(null);

        ResourceId idA = ResourceId.parse("demo:ret_zero");
        ResourceId idB = ResourceId.parse("demo:ret_seven");
        ResourceId tagId = ResourceId.parse("demo:check");

        CommandFunction<CommandSourceStack> stubA = stubCommandFunction(Identifier.parse("demo:ret_zero"));
        CommandFunction<CommandSourceStack> stubB = stubCommandFunction(Identifier.parse("demo:ret_seven"));
        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(stubA.id(), stubA, stubB.id(), stubB));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of(Identifier.parse("demo:check"), List.of(stubA, stubB)));
        mgr.onReload(fakeLib);

        AtomicInteger runsA = new AtomicInteger(0);
        AtomicInteger runsB = new AtomicInteger(0);
        MethodHandle baseRet = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "plainReturningBody",
                MethodType.methodType(void.class, AtomicInteger.class, int.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, String.class)
        );
        MethodHandle mhA = MethodHandles.insertArguments(baseRet, 0, runsA, 0);
        MethodHandle mhB = MethodHandles.insertArguments(baseRet, 0, runsB, 7);

        mgr.resolveDirectCallSite(idA);
        mgr.resolveDirectCallSite(idB);
        @SuppressWarnings("unchecked")
        Map<ResourceId, TieredCallSiteRuntime.FunctionSlot> plainSlots =
                (Map<ResourceId, TieredCallSiteRuntime.FunctionSlot>) getField(mgr.runtime(), TieredCallSiteRuntime.class, "plainSlots");
        TieredCallSiteRuntime.FunctionSlot slotA = plainSlots.get(idA);
        setField(slotA, TieredCallSiteRuntime.FunctionSlot.class, "loadedClass", fakeLoadedClass(mhA));
        slotA.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);
        slotA.callSite.setTarget(mhA);

        TieredCallSiteRuntime.FunctionSlot slotB = plainSlots.get(idB);
        setField(slotB, TieredCallSiteRuntime.FunctionSlot.class, "loadedClass", fakeLoadedClass(mhB));
        slotB.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);
        slotB.callSite.setTarget(mhB);

        // P1 #8: Function A returns 0 -> evalFunctionPredicate MUST stop immediately and NOT run Function B!
        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        boolean predRes = mgr.evalFunctionPredicate(
                new Callee.Tag(tagId), state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld");
        assertFalse(predRes, "First member returned 0 -> predicate must be false");
        assertEquals(1, runsA.get());
        assertEquals(0, runsB.get(), "Function B MUST NOT execute after Function A explicitly returned!");

        // P1 #9: invokeTagWithMacroArgs MUST capture compiled member's explicit return (7) into state.hasReturned/returnValue!
        runsA.set(0);
        runsB.set(0);
        state.reset(1000, 1000, false);
        mgr.invokeTagWithMacroArgs(tagId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld", new CompoundTag());
        assertEquals(1, runsA.get());
        assertEquals(1, runsB.get());
        assertTrue(state.hasReturned, "Compiled tag member return MUST be preserved in state.hasReturned");
        assertTrue(state.returnSuccess);
        assertEquals(7, state.returnValue);
        assertEquals(7, state.lastResult);
    }

    @SuppressWarnings("unused")
    private static void plainReturningBody(
            AtomicInteger counter, int retVal,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim
    ) {
        counter.incrementAndGet();
        state.hasReturned = true;
        state.returnSuccess = true;
        state.returnValue = retVal;
    }

    private static CommandFunction<CommandSourceStack> stubCommandFunction(Identifier id) {
        return new CommandFunction<>() {
            @Override
            public Identifier id() {
                return id;
            }

            //? if >=26.4 {
            @Override
            public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args
            ) {
                throw new UnsupportedOperationException();
            }
            //? } else {
            //@Override
            //public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
            //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
            //) {
            //    throw new UnsupportedOperationException();
            //}
            //? }
        };
    }

    // =========================================================================
    // 11. P1 #10 — Scoreboard operation multi-RHS loop & read-only rejection
    // =========================================================================

    @Test
    void scoreboardOperationAppliesNestedMultiRhsLoopAndRejectsReadOnly() {
        ServerScoreboard sb = new ServerScoreboard(null);
        Objective obj = sb.addObjective("test", ObjectiveCriteria.DUMMY,
                net.minecraft.network.chat.Component.literal("test"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective roObj = sb.addObjective("ro", ObjectiveCriteria.HEALTH,
                net.minecraft.network.chat.Component.literal("ro"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        assertTrue(roObj.getCriteria().isReadOnly());

        Entity s1 = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "source");
        Entity s2 = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, "source");
        setField(s1, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000001");
        setField(s2, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000002");

        sb.getOrCreatePlayerScore(net.minecraft.world.scores.ScoreHolder.forNameOnly("#sum"), obj).set(0);
        sb.getOrCreatePlayerScore(s1, obj).set(3);
        sb.getOrCreatePlayerScore(s2, obj).set(5);

        // Allocate ServerLevel stub without invoking Minecraft's full world constructor
        ServerLevelWithEntities entityLevel = alloc(ServerLevelWithEntities.class);
        setField(entityLevel, ServerLevelWithEntities.class, "scoreboard", sb);
        setField(entityLevel, ServerLevelWithEntities.class, "entities", List.of(s1, s2));

        JitExecState state = new JitExecState();
        ScoreSlot dst = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#sum"), "test", false);
        Expr rhs = new Expr.Load(new StateLoc.Score(new ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Selected(SelectorPlan.parse("@e[tag=source,distance=..10]")),
                "test", false)));

        Mc12111RuntimeOps.scoreOpComplex(state, entityLevel, null, 0, 0, 0,
                dst, ScoreArithKind.ADD.ordinal(), rhs, null, List.of());

        assertTrue(state.lastSuccess);
        assertEquals(8, state.lastResult, "#sum += @e[tag=source] (3 and 5) MUST equal 8!");
        assertEquals(8, sb.getPlayerScoreInfo(net.minecraft.world.scores.ScoreHolder.forNameOnly("#sum"), obj).value());

        // Read-only objective MUST be rejected cleanly without throwing!
        ScoreSlot roDst = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#sum"), "ro", false);
        Mc12111RuntimeOps.scoreOpComplex(state, entityLevel, null, 0, 0, 0,
                roDst, ScoreArithKind.ADD.ordinal(), rhs, null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
        assertNotNull(roObj);
    }

    private static final class ServerLevelWithEntities extends ServerLevel {
        ServerScoreboard scoreboard;
        List<Entity> entities;
        List<ServerPlayer> levelPlayers;
        MinecraftServer stubServer;

        ServerLevelWithEntities() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return scoreboard;
        }

        @Override
        public Iterable<Entity> getAllEntities() {
            return entities != null ? entities : List.of();
        }

        @Override
        public List<ServerPlayer> players() {
            return levelPlayers != null ? levelPlayers : List.of();
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
        }
    }

    // =========================================================================
    // 12. P1 #11 — Entity data fast paths reject Players
    // =========================================================================

    @Test
    void entityDataFieldWriteRejectsPlayerTargets() {
        ServerPlayer player = alloc(ServerPlayer.class);
        setField(player, Entity.class, "position", new Vec3(10.0, 64.0, 20.0));
        setField(player, Entity.class, "deltaMovement", new Vec3(0.0, 0.0, 0.0));
        setField(player, Entity.class, "yRot", 45.0f);
        setField(player, Entity.class, "xRot", 10.0f);
        Set<String> tags = new LinkedHashSet<>(List.of("keep"));
        setField(player, Entity.class, "tags", tags);

        Mc12111RuntimeOps.applyEntityFieldWrite(player, EntityFieldId.POS_X, 100.0);
        Mc12111RuntimeOps.applyEntityFieldWrite(player, EntityFieldId.POS_XYZ, new double[]{999.0, 999.0, 999.0});
        Mc12111RuntimeOps.applyEntityFieldWrite(player, EntityFieldId.ROT_YAW, 180.0);
        Mc12111RuntimeOps.applyEntityFieldWrite(player, EntityFieldId.MOTION_Y, 5.0);
        Mc12111RuntimeOps.applyEntityFieldWrite(player, EntityFieldId.ON_GROUND, true);

        assertEquals(10.0, player.getX(), 1e-9, "Player Pos X must not be mutated by entity data write");
        assertEquals(64.0, player.getY(), 1e-9);
        assertEquals(45.0f, player.getYRot(), 1e-6f);
        assertEquals(0.0, player.getDeltaMovement().y, 1e-9);
        assertEquals(Set.of("keep"), player.entityTags());
    }

    // =========================================================================
    // 13. P1 #12 — Teleport post-teleport state transitions
    // =========================================================================

    @Test
    void postTeleportStateClearsVerticalVelocitySetsOnGroundAndStopsMobNavigation() {
        // 1. Falling PathfinderMob (not fall-flying): zero Y velocity, set onGround=true, stop navigation!
        AtomicBoolean navStopped = new AtomicBoolean(false);
        PathNavigation trackingNav = alloc(TrackingNavigation.class);
        setField(trackingNav, TrackingNavigation.class, "stoppedFlag", navStopped);

        Zombie mob = alloc(Zombie.class);
        setField(mob, Entity.class, "deltaMovement", new Vec3(1.25, -2.5, -0.75));
        setField(mob, Entity.class, "onGround", false);
        setField(mob, net.minecraft.world.entity.Mob.class, "navigation", trackingNav);
        // Ensure entityData is null-safe: Zombie.isFallFlying checks shared flag on entityData -> stub LivingEntity
        // Test with a lightweight PathfinderMob subclass overriding isFallFlying!
        TestMob testMob = alloc(TestMob.class);
        setField(testMob, Entity.class, "deltaMovement", new Vec3(1.25, -2.5, -0.75));
        setField(testMob, Entity.class, "onGround", false);
        setField(testMob, net.minecraft.world.entity.Mob.class, "navigation", trackingNav);
        setField(testMob, TestMob.class, "fallFlying", false);

        Mc12111RuntimeOps.applyPostTeleportState(testMob);

        assertEquals(1.25, testMob.getDeltaMovement().x, 1e-9);
        assertEquals(0.0, testMob.getDeltaMovement().y, 1e-9, "Vertical velocity must be zeroed");
        assertEquals(-0.75, testMob.getDeltaMovement().z, 1e-9);
        assertTrue(testMob.onGround(), "Non-fall-flying entity must be marked onGround=true");
        assertTrue(navStopped.get(), "PathfinderMob navigation must be stopped");

        // 2. Fall-flying entity: preserve velocity & onGround, still stop navigation
        navStopped.set(false);
        TestMob glidingMob = alloc(TestMob.class);
        setField(glidingMob, Entity.class, "deltaMovement", new Vec3(1.0, -3.0, 2.0));
        setField(glidingMob, Entity.class, "onGround", false);
        setField(glidingMob, net.minecraft.world.entity.Mob.class, "navigation", trackingNav);
        setField(glidingMob, TestMob.class, "fallFlying", true);

        Mc12111RuntimeOps.applyPostTeleportState(glidingMob);

        assertEquals(-3.0, glidingMob.getDeltaMovement().y, 1e-9, "Fall-flying Y velocity must be preserved");
        assertFalse(glidingMob.onGround(), "Fall-flying onGround must be preserved");
        assertTrue(navStopped.get());
    }

    private static final class TrackingNavigation extends PathNavigation {
        AtomicBoolean stoppedFlag;

        TrackingNavigation() {
            super(null, null);
        }

        @Override
        public void stop() {
            stoppedFlag.set(true);
        }

        @Override
        protected net.minecraft.world.level.pathfinder.PathFinder createPathFinder(int maxVisitedNodes) {
            return null;
        }

        @Override
        protected Vec3 getTempMobPos() {
            return Vec3.ZERO;
        }

        @Override
        protected boolean canUpdatePath() {
            return false;
        }

        @Override
        public boolean canNavigateGround() {
            return true;
        }
    }

    private static final class TestMob extends PathfinderMob {
        boolean fallFlying;

        TestMob() {
            super(null, null);
        }

        @Override
        public boolean isFallFlying() {
            return fallFlying;
        }

        @Override
        protected void checkSupportingBlock(boolean onGround, Vec3 movement) {
            // Avoid full Level collision query on headless test stub
        }
    }

    // =========================================================================
    // 14. P1 #14 — PredicateRuntimeBridge empty/sentinel block set
    // =========================================================================

    @Test
    void predicateRuntimeBridgeBlockSetDistinguishesSentinelAndUnknownFromStateWildcard() {
        var emptySentinel = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateLowerer.BlockSetSpec(List.of(""), List.of(), Map.of()));
        assertFalse(emptySentinel.matchAnyBlock(), "Explicit empty sentinel must NOT matchAnyBlock");
        assertTrue(emptySentinel.blocks().isEmpty());
        assertTrue(emptySentinel.tags().isEmpty());

        var unknownBlock = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateLowerer.BlockSetSpec(List.of("minecraft:does_not_exist_12345"), List.of(), Map.of()));
        assertFalse(unknownBlock.matchAnyBlock());
        assertTrue(unknownBlock.blocks().isEmpty());

        var stateOnlyWildcard = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateLowerer.BlockSetSpec(List.of(), List.of(), Map.of("lit", "true")));
        assertTrue(stateOnlyWildcard.matchAnyBlock(), "Omitted blocks with state filter must remain wildcard");
    }

    // =========================================================================
    // 15. P1 #16 — ScoreSlotCache strong refs cleared on clearCaches / shutdown
    // =========================================================================

    @Test
    void scoreSlotCacheReleasesStaticStrongReferencesOnClearCachesAndShutdown() {
        Mc12111RuntimeOps.clearCaches();
        assertFalse(Mc12111RuntimeOps.hasRetainedFastScoreCacheRefs(),
                "FAST_SCORE_THREAD and FAST_SCORE_CACHE must be nulled on clearCaches()");
        ServerJitManager.shutdown(null);
        assertFalse(Mc12111RuntimeOps.hasRetainedFastScoreCacheRefs());
    }

    // =========================================================================
    // 16. /mcfjit disable gates McfJitPredicateFastPathProvider SPI
    // =========================================================================

    @Test
    void mcfjitDisableGatesPredicateFastPathProviderSpi() {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        ServerLevelWithEntities level = alloc(ServerLevelWithEntities.class);
        level.stubServer = dummyServer;

        McfJitPredicateFastPathProvider provider = mgr.predicateFastPathProvider();
        provider.setHotThreshold(1);
        WeatherCheck cond = new WeatherCheck(Optional.of(true), Optional.empty());
        LootContext fakeCtx = alloc(LootContext.class);
        net.minecraft.world.level.storage.loot.LootParams fakeParams = alloc(net.minecraft.world.level.storage.loot.LootParams.class);
        setField(fakeParams, net.minecraft.world.level.storage.loot.LootParams.class, "level", level);
        setField(fakeCtx, LootContext.class, "params", fakeParams);

        mgr.setEnabled(false);
        // Server-scoped disable MUST gate both the server's provider and INSTANCE routing!
        assertNull(McfJitPredicateFastPathProvider.INSTANCE.tryEvaluate(cond, fakeCtx));
        assertNull(provider.tryEvaluate(cond, fakeCtx));
        assertEquals(0, provider.cacheSize(), "Disabled ServerJitManager must prevent SPI promotion/caching");
    }

    // =========================================================================
    // 17. Stage 5 — Fast selector EntityType TagKey (#tag / !#tag) & silent macro rejection
    // =========================================================================

    @Test
    void fastSelectorHandlesPositiveAndNegatedEntityTypeTags() {
        var negTagSel = Mc12111RuntimeOps.compileSelector(
                SelectorPlan.parse("@e[type=!#thepa:unaffected,distance=..3]"));
        assertTrue(negTagSel.fastPath, "@e[type=!#tag,distance=..3] should stay on fastPath");
        assertTrue(negTagSel.worldLimited);
        assertEquals(1, negTagSel.excludedTypeTags.size());
        assertEquals("thepa:unaffected", negTagSel.excludedTypeTags.get(0).location().toString());
        assertTrue(negTagSel.positiveTypeTags.isEmpty());

        // Unbound custom tag does not contain MARKER -> !#thepa:unaffected matches, #thepa:unaffected rejects
        Entity marker = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        assertTrue(Mc12111RuntimeOps.matchesFast(null, marker, 0, 0, 0, negTagSel));

        var posTagSel = Mc12111RuntimeOps.compileSelector(
                SelectorPlan.parse("@e[type=#thepa:unaffected,distance=..3]"));
        assertTrue(posTagSel.fastPath);
        assertEquals(1, posTagSel.positiveTypeTags.size());
        assertFalse(Mc12111RuntimeOps.matchesFast(null, marker, 0, 0, 0, posTagSel));

        // Combined positive + negated tags + negated single type all supported on fastPath
        var combined = Mc12111RuntimeOps.compileSelector(
                SelectorPlan.parse("@e[type=!#thepa:a,type=!#thepa:b,type=!zombie]"));
        assertTrue(combined.fastPath);
        assertEquals(2, combined.excludedTypeTags.size());
        assertEquals(1, combined.excludedTypes.size());
        assertFalse(Mc12111RuntimeOps.matchesFast(null, stubEntity(/*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/), 0, 0, 0, combined));
        assertTrue(Mc12111RuntimeOps.matchesFast(null, marker, 0, 0, 0, combined));
    }

    @Test
    void runVanillaSubFunctionHandlesFunctionInstantiationExceptionAsFailure() {
        ServerJitManager mgr = ServerJitManager.getOrCreate(null);

        Identifier fnId = Identifier.fromNamespaceAndPath("demo", "missing_arg_macro");
        CommandFunction<CommandSourceStack> throwingMacro = new CommandFunction<>() {
            @Override
            public Identifier id() { return fnId; }
            //? if >=26.4 {
            @Override
            public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args
            ) throws net.minecraft.commands.FunctionInstantiationException {
                throw new net.minecraft.commands.FunctionInstantiationException(
                        net.minecraft.network.chat.Component.literal("Missing argument uuid"));
            }
            //? } else {
            //@Override
            //public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
            //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
            //) throws net.minecraft.commands.FunctionInstantiationException {
            //    throw new net.minecraft.commands.FunctionInstantiationException(
            //            net.minecraft.network.chat.Component.literal("Missing argument uuid"));
            //}
            //? }
        };

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(fnId, throwingMacro));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(fakeLib);

        // Attach a minimal server stub with Commands dispatcher so instantiate() is actually invoked
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        net.minecraft.commands.Commands fakeCommands = alloc(net.minecraft.commands.Commands.class);
        //? if <26.4 {
        //setField(fakeCommands, net.minecraft.commands.Commands.class, "dispatcher",
        //        new com.mojang.brigadier.CommandDispatcher<CommandSourceStack>());
        //? }
        try {
            var resourcesField = MinecraftServer.class.getDeclaredField("resources");
            resourcesField.setAccessible(true);
            Object reloadableResources = alloc(net.minecraft.server.ReloadableServerResources.class);
            setField(reloadableResources, net.minecraft.server.ReloadableServerResources.class, "commands", fakeCommands);
            var ctor = resourcesField.getType().getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            Object[] ctorArgs = new Object[ctor.getParameterCount()];
            Class<?>[] ptypes = ctor.getParameterTypes();
            for (int i = 0; i < ptypes.length; i++) {
                if (ptypes[i].equals(net.minecraft.server.ReloadableServerResources.class)) {
                    ctorArgs[i] = reloadableResources;
                }
            }
            resourcesField.set(dummyServer, ctor.newInstance(ctorArgs));
        } catch (Exception e) {
            throw new AssertionError(e);
        }
        setField(mgr, ServerJitManager.class, "server", dummyServer);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.lastSuccess = true;
        state.lastResult = 99;
        ServerLevelWithEntities dummyLevel = alloc(ServerLevelWithEntities.class);
        setField(dummyLevel, ServerLevelWithEntities.class, "stubServer", dummyServer);
        setField(dummyLevel, net.minecraft.world.level.Level.class, "dimension", net.minecraft.world.level.Level.OVERWORLD);
        mgr.runVanillaSubFunction(
                ResourceId.parse("demo:missing_arg_macro"),
                state, dummyLevel, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld",
                new CompoundTag());
        assertFalse(state.lastSuccess, "FunctionInstantiationException must set lastSuccess=false");
        assertEquals(0, state.lastResult, "FunctionInstantiationException must set lastResult=0");
    }

    // =========================================================================
    // 18. Universal Blind-Test Fixes #1-#4 (Unloaded Chunks, Read-Only Scores,
    //     Macro Param Pre-Check, Predicate Epoch Inline Cache)
    // =========================================================================

    private static class UnloadedGuardServerLevel extends ServerLevel {
        final AtomicInteger blockEntityCalls = new AtomicInteger();
        final AtomicInteger blockStateCalls = new AtomicInteger();
        final AtomicInteger getChunkCalls = new AtomicInteger();
        ServerScoreboard stubScoreboard;
        net.minecraft.server.level.ServerChunkCache stubChunkCache;
        MinecraftServer stubServer;

        UnloadedGuardServerLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override
        public boolean hasChunk(int chunkX, int chunkZ) {
            return false;
        }

        @Override
        public boolean isInWorldBounds(net.minecraft.core.BlockPos pos) {
            return true;
        }

        @Override
        public boolean isOutsideBuildHeight(int y) {
            return false;
        }

        @Override
        public boolean isLoaded(net.minecraft.core.BlockPos pos) {
            return false;
        }

        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(net.minecraft.core.BlockPos pos) {
            blockEntityCalls.incrementAndGet();
            throw new AssertionError("getBlockEntity must NEVER be called on unloaded position " + pos);
        }

        @Override
        public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos pos) {
            blockStateCalls.incrementAndGet();
            throw new AssertionError("getBlockState must NEVER be called on unloaded position " + pos);
        }

        @Override
        public net.minecraft.world.level.chunk.LevelChunk getChunk(int chunkX, int chunkZ) {
            getChunkCalls.incrementAndGet();
            throw new AssertionError("getChunk must NEVER be called on unloaded chunk " + chunkX + "," + chunkZ);
        }

        @Override
        public net.minecraft.server.level.ServerChunkCache getChunkSource() {
            return stubChunkCache;
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return stubScoreboard;
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
        }

        @Override
        public boolean isRaining() {
            return false;
        }

        @Override
        public boolean canSeeSky(net.minecraft.core.BlockPos pos) {
            return true;
        }

        @Override
        public net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension() {
            return net.minecraft.world.level.Level.OVERWORLD;
        }

        @Override
        public net.minecraft.core.RegistryAccess registryAccess() {
            return net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(
                    net.minecraft.core.registries.BuiltInRegistries.REGISTRY);
        }
    }

    private static class NullChunkCache extends net.minecraft.server.level.ServerChunkCache {
        final AtomicInteger getChunkNowCalls = new AtomicInteger();

        NullChunkCache() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, 0, 0, false, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? }
        }

        @Override
        public net.minecraft.world.level.chunk.LevelChunk getChunkNow(int chunkX, int chunkZ) {
            getChunkNowCalls.incrementAndGet();
            return null;
        }

        @Override
        public boolean hasChunk(int chunkX, int chunkZ) {
            return false;
        }
    }

    @Test
    void fix1_unloadedChunkGuardBlocksAllBlockAndBlockEntityOpsWithoutLoadingChunk() {
        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        setField(level, UnloadedGuardServerLevel.class, "blockEntityCalls", new AtomicInteger());
        setField(level, UnloadedGuardServerLevel.class, "blockStateCalls", new AtomicInteger());
        setField(level, UnloadedGuardServerLevel.class, "getChunkCalls", new AtomicInteger());
        NullChunkCache chunkCache = alloc(NullChunkCache.class);
        setField(chunkCache, NullChunkCache.class, "getChunkNowCalls", new AtomicInteger());
        level.stubChunkCache = chunkCache;

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);

        // 1. blockDataExists (tri-state -1 sentinel aborts BOTH if and unless on unloaded pos!)
        assertEquals(-1, BlockRuntimeOps.blockDataExists(level, 29965, 88, 30022, CompiledPath.ROOT));

        // 2. blockDataGet
        state.lastSuccess = true;
        state.lastResult = 77;
        NbtRuntimeOps.blockDataGet(state, level, 29965, 88, 30022, CompiledPath.ROOT, false, 1.0);
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        // 3. blockDataModify
        state.lastSuccess = true;
        state.lastResult = 77;
        NbtRuntimeOps.blockDataModify(state, level, null, 0, 0, 0,
                29965, 88, 30022, CompiledPath.parse("Items"), 0, 0,
                new NbtValueExpr.Literal(new NbtValue.NbtInt(1)), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        // 4. blockDataRemove
        state.lastSuccess = true;
        state.lastResult = 77;
        NbtRuntimeOps.blockDataRemove(state, level, 29965, 88, 30022, CompiledPath.parse("Items"));
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        // 5. commitBlockPathStore
        CoordExpr unloadedPos = new CoordExpr(
                CoordExpr.CoordComponent.absolute(29965), CoordExpr.CoordComponent.absolute(88), CoordExpr.CoordComponent.absolute(30022));
        NbtRuntimeOps.commitBlockPathStore(level, 0, 0, 0,
                new StateLoc.BlockPath(unloadedPos, CompiledPath.parse("x")), NumericType.INT, 1.0, 5);

        // 6. FromBlock NBT read
        assertNull(Mc12111RuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.FromBlock(unloadedPos, CompiledPath.ROOT),
                level, null, 0, 0, 0, null, List.of()));

        // 7. checkBlock -> getBlockStateCached uses getChunkNow (returns null) and never calls getChunk/getBlockState
        assertFalse(Mc12111RuntimeOps.checkBlock(state, level, 29965, 88, 30022, BlockMatcher.parse("minecraft:stone")));
        assertTrue(chunkCache.getChunkNowCalls.get() >= 1);

        // 8. predCanSeeSky delegates directly to level.canSeeSky(bp) without loading chunks (Vanilla LocationPredicate parity)
        assertTrue(PredicateRuntimeBridge.predCanSeeSky(level, 29965, 88, 30022));

        assertEquals(0, level.blockEntityCalls.get(), "getBlockEntity must never be called for unloaded pos");
        assertEquals(0, level.blockStateCalls.get(), "getBlockState must never be called for unloaded pos");
        assertEquals(0, level.getChunkCalls.get(), "getChunk must never be called for unloaded pos");
    }

    @Test
    void fix2_readOnlyScoreboardObjectivesRejectWritesCleanlyWithoutThrowingButAllowReset() {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerScoreboard sb = new ServerScoreboard(dummyServer) {
            @Override public void onPlayerRemoved(net.minecraft.world.scores.ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(net.minecraft.world.scores.ScoreHolder holder, Objective obj) {}
        };
        Objective roObj = sb.addObjective("ro_health", ObjectiveCriteria.HEALTH,
                net.minecraft.network.chat.Component.literal("Health"),
                ObjectiveCriteria.RenderType.HEARTS, false, null);
        Objective rwObj = sb.addObjective("rw_dummy", ObjectiveCriteria.DUMMY,
                net.minecraft.network.chat.Component.literal("Dummy"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        assertTrue(roObj.getCriteria().isReadOnly());
        assertFalse(rwObj.getCriteria().isReadOnly());

        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        level.stubScoreboard = sb;
        level.stubServer = dummyServer;

        Entity marker = stubEntity(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        setField(marker, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000042");

        // Direct setEntityScore / setNamedScore must NOT throw and must NOT mutate read-only objective
        assertFalse(Mc12111RuntimeOps.setEntityScoreChecked(level, marker, "ro_health", 10));
        assertDoesNotThrow(() -> Mc12111RuntimeOps.setEntityScore(level, marker, "ro_health", 10));
        assertFalse(Mc12111RuntimeOps.hasEntityScore(level, marker, "ro_health"));

        assertFalse(Mc12111RuntimeOps.setNamedScoreChecked(level, "#player", "ro_health", 10));
        assertDoesNotThrow(() -> Mc12111RuntimeOps.setNamedScore(level, "#player", "ro_health", 10));
        assertFalse(Mc12111RuntimeOps.hasNamedScore(level, "#player", "ro_health"));

        // scoreOpComplex SET / ADD on read-only objective must fail cleanly with lastSuccess=false, lastResult=0
        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.lastSuccess = true;
        state.lastResult = 99;
        ScoreSlot roSelfSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "ro_health", false);
        Mc12111RuntimeOps.scoreOpComplex(state, level, marker, 0, 0, 0, roSelfSlot,
                ScoreArithKind.SET.ordinal(), Expr.Const.ofInt(5), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        state.lastSuccess = true;
        state.lastResult = 99;
        Mc12111RuntimeOps.scoreOpComplex(state, level, marker, 0, 0, 0, roSelfSlot,
                ScoreArithKind.ADD.ordinal(), Expr.Const.ofInt(3), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        // commitStoreSink on read-only objective must not throw
        assertDoesNotThrow(() -> Mc12111RuntimeOps.commitStoreSink(
                level, marker, 0, 0, 0, new StateLoc.Score(roSelfSlot), NumericType.INT, 1.0, 7));

        // Reset on read-only objective MUST still work (exact Vanilla ScoreboardCommand.resetScore parity!)
        sb.getOrCreatePlayerScore(marker, roObj, true).set(7);
        assertTrue(Mc12111RuntimeOps.hasEntityScore(level, marker, "ro_health"));
        assertEquals(1, Mc12111RuntimeOps.resetEntityScore(level, marker, "ro_health"));
        assertFalse(Mc12111RuntimeOps.hasEntityScore(level, marker, "ro_health"));

        // Writable dummy objective still writes normally
        assertTrue(Mc12111RuntimeOps.setEntityScoreChecked(level, marker, "rw_dummy", 42));
        assertEquals(42, Mc12111RuntimeOps.getEntityScore(level, marker, "rw_dummy"));
        assertTrue(Mc12111RuntimeOps.setNamedScoreChecked(level, "#player", "rw_dummy", 99));
        assertEquals(99, Mc12111RuntimeOps.getNamedScore(level, "#player", "rw_dummy"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fix3_macroPreCheckRejectsMissingParamsWithoutInvokingInstantiate() {
        ServerJitManager mgr = ServerJitManager.getOrCreate(null);
        Identifier fnId = Identifier.fromNamespaceAndPath("demo", "strict_macro");

        net.minecraft.commands.functions.MacroFunction<CommandSourceStack> macroFn =
                alloc(net.minecraft.commands.functions.MacroFunction.class);
        setField(macroFn, net.minecraft.commands.functions.MacroFunction.class, "id", fnId);
        setField(macroFn, net.minecraft.commands.functions.MacroFunction.class, "parameters", List.of("id", "target"));

        CompoundTag empty = new CompoundTag();
        CompoundTag onlyId = new CompoundTag();
        onlyId.putString("id", "abc");
        CompoundTag complete = new CompoundTag();
        complete.putString("id", "abc");
        complete.putInt("target", 1);

        assertFalse(ServerJitManager.hasAllRequiredMacroParams(macroFn, null));
        assertFalse(ServerJitManager.hasAllRequiredMacroParams(macroFn, empty));
        assertFalse(ServerJitManager.hasAllRequiredMacroParams(macroFn, onlyId));
        assertTrue(ServerJitManager.hasAllRequiredMacroParams(macroFn, complete));

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(fnId, macroFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(fakeLib);

        // Passing null level proves runVanillaSubFunction short-circuits BEFORE materializeSource and instantiate!
        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.lastSuccess = true;
        state.lastResult = 77;
        mgr.runVanillaSubFunction(ResourceId.parse("demo:strict_macro"),
                state, null, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld", onlyId);
        assertFalse(state.lastSuccess, "Missing macro param must set lastSuccess=false");
        assertEquals(0, state.lastResult, "Missing macro param must set lastResult=0");
    }

    private static class RegistryStubServer extends DedicatedServer {
        RegistryStubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(net.minecraft.core.RegistryAccess.EMPTY);
        }
    }

    @Test
    void fix4_predicateEpochInlineCacheHitsInvalidatesOnReloadAndCachesNotFound() {
        PredicateRuntimeBridge.clearCaches();
        long epoch1 = PredicateRuntimeBridge.reloadEpoch();

        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        level.stubServer = alloc(RegistryStubServer.class);
        JitExecState state = new JitExecState();

        // 1. Missing/unparseable inline leaf -> caches NOT_FOUND sentinel on PredicateCacheSlot
        PredicateCacheSlot badSlot = new PredicateCacheSlot("{\"condition\":\"nonexistent:missing_pred\"}");
        assertEquals(0L, badSlot.runtimeCacheEpoch);
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) badSlot));
        assertEquals(epoch1, badSlot.runtimeCacheEpoch);
        assertSame(PredicateRuntimeBridge.NOT_FOUND, badSlot.runtimeCache);

        // Second call hits inline NOT_FOUND sentinel directly
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) badSlot));
        assertEquals(epoch1, badSlot.runtimeCacheEpoch);

        // 2. Valid inline condition (WeatherCheck raining=true) -> caches LootItemCondition in slot
        String rainJson = McfJitPredicateFastPathProvider.encodeConditionToJson(
                new WeatherCheck(Optional.of(true), Optional.empty()), com.mojang.serialization.JsonOps.INSTANCE);
        assertNotNull(rainJson);
        PredicateCacheSlot rainSlot = new PredicateCacheSlot(rainJson);
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) rainSlot));
        assertEquals(epoch1, rainSlot.runtimeCacheEpoch);
        assertInstanceOf(net.minecraft.world.level.storage.loot.predicates.LootItemCondition.class, rainSlot.runtimeCache);
        Object firstCond = rainSlot.runtimeCache;

        // Second call reuses exact same inline cached LootItemCondition instance
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) rainSlot));
        assertSame(firstCond, rainSlot.runtimeCache);

        // 3. clearCaches() bumps reloadEpoch and invalidates inline slots
        PredicateRuntimeBridge.clearCaches();
        long epoch2 = PredicateRuntimeBridge.reloadEpoch();
        assertTrue(epoch2 > epoch1, "clearCaches() must advance reloadEpoch");
        assertNotEquals(epoch2, rainSlot.runtimeCacheEpoch);
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) rainSlot));
        assertEquals(epoch2, rainSlot.runtimeCacheEpoch);

        // 4. SelectorPredicateFilter preserves value equality while caching epoch-stamped entry
        PredicateRuntimeBridge.SelectorPredicateFilter f1 = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:test");
        PredicateRuntimeBridge.SelectorPredicateFilter f2 = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:test");
        assertNotNull(f1);
        assertEquals(f1, f2);
        assertEquals(f1.hashCode(), f2.hashCode());
        f1.cachedEpoch = epoch2;
        f1.cachedEntry = new Object();
        assertEquals(f1, f2, "Inline cache fields must not affect SelectorPredicateFilter equality");
    }

    @Test
    void codexFixes_p0AndP1AndMacroTemplateHotPath() throws Exception {
        // P0-1: releaseState() must clear cachedCss / cachedCssExec / cachedCssLevel / cachedCssDim / cachedCssCustomName
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        JitExecState state = mgr.borrowState(null, null);
        state.cachedCss = new Object();
        state.cachedCssLevel = level;
        state.cachedCssExec = new Object();
        state.cachedCssDim = "minecraft:overworld";
        state.cachedCssCustomName = net.minecraft.network.chat.Component.literal("Custom");
        mgr.releaseState(state, null);
        assertNull(state.cachedCss, "P0-1: releaseState() must invalidate cachedCss");
        assertNull(state.cachedCssLevel, "P0-1: releaseState() must invalidate cachedCssLevel");
        assertNull(state.cachedCssExec, "P0-1: releaseState() must invalidate cachedCssExec");
        assertNull(state.cachedCssDim, "P0-1: releaseState() must invalidate cachedCssDim");
        assertNull(state.cachedCssCustomName, "P0-1: releaseState() must invalidate cachedCssCustomName");
        ServerJitManager.shutdown(dummyServer);

        // P0-2: Direct leaf allowlist rejects reentrant / advancement-triggering / modded commands
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("advancement grant @s only demo:foo"));
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("function demo:bar"));
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("execute run say hi"));
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("give @s minecraft:stone"));
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("damage @s 1"));
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("tp @s 0 64 0"));
        assertFalse(Mc12111RuntimeOps.isDirectLeafSafeRoot("mymod:custom_cmd arg"));
        assertTrue(Mc12111RuntimeOps.isDirectLeafSafeRoot("particle minecraft:flame ~ ~ ~ 0 0 0 0 1"));
        assertTrue(Mc12111RuntimeOps.isDirectLeafSafeRoot("playsound minecraft:entity.experience_orb.pickup master @s"));
        assertTrue(Mc12111RuntimeOps.isDirectLeafSafeRoot("scoreboard players set #a obj 1"));
        assertTrue(Mc12111RuntimeOps.isDirectLeafSafeRoot("data modify storage demo:s x set value 1"));
        assertTrue(Mc12111RuntimeOps.isDirectLeafSafeRoot("team join red @s"));

        // P0-5: isObjectiveWritable rejects read-only and missing objectives
        ServerScoreboard sb = new ServerScoreboard(dummyServer) {
            @Override public void onPlayerRemoved(net.minecraft.world.scores.ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(net.minecraft.world.scores.ScoreHolder holder, Objective obj) {}
        };
        sb.addObjective("ro_hp", ObjectiveCriteria.HEALTH, net.minecraft.network.chat.Component.literal("HP"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        sb.addObjective("rw_tmp", ObjectiveCriteria.DUMMY, net.minecraft.network.chat.Component.literal("Tmp"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        level.stubScoreboard = sb;
        assertFalse(Mc12111RuntimeOps.isObjectiveWritable(level, "ro_hp"));
        assertFalse(Mc12111RuntimeOps.isObjectiveWritable(level, "nonexistent"));
        assertTrue(Mc12111RuntimeOps.isObjectiveWritable(level, "rw_tmp"));

        // P0-6: checkBlockItems returns -1 on unloaded position
        assertEquals(-1, Mc12111RuntimeOps.checkBlockItems(level, 29965, 88, 30022, "container.0", "minecraft:stone"));

        // P1-4: @s (SELF) selector matches dead executor
        Entity deadExec = alloc(net.minecraft.world.entity.Marker.class);
        setField(deadExec, Entity.class, "removalReason", Entity.RemovalReason.KILLED);
        assertFalse(deadExec.isAlive());
        SelectorPlan selfPlan = SelectorPlan.parse("@s");
        assertTrue(Mc12111RuntimeOps.hasAnyEntity(level, deadExec, 0, 64, 0, selfPlan),
                "P1-4: @s must match dead executor");
        assertEquals(1, Mc12111RuntimeOps.countEntities(level, deadExec, 0, 64, 0, selfPlan));
        assertSame(deadExec, Mc12111RuntimeOps.selectSingleEntity(level, deadExec, 0, 64, 0, selfPlan));

        // Part C: MacroTemplateSlot score fast-path + bounded LRU per-callsite cache hit + COMPILED_PATH_CACHE
        MacroTemplateSlot scoreSlot = new MacroTemplateSlot(
                "scoreboard players set $(holder) rw_tmp $(val)", List.of("holder", "val"));
        JitExecState mState = new JitExecState();
        mState.reset(100, 100, false);
        Mc12111RuntimeOps.invokeMacroTemplateLine(mState, level, scoreSlot, List.of("holder", "val"), new Object[]{"#m1", 42}, List.of("holder", "val"));
        assertTrue(mState.lastSuccess);
        assertEquals(42, mState.lastResult);
        assertEquals(42, Mc12111RuntimeOps.getNamedScore(level, "#m1", "rw_tmp"));
        assertEquals(99, mState.remainingQuota);

        Mc12111RuntimeOps.invokeMacroTemplateLine(mState, level, scoreSlot, List.of("holder", "val"), new Object[]{"#m1", 42}, List.of("holder", "val"));
        assertTrue(mState.lastSuccess);
        assertEquals(42, mState.lastResult);
        assertEquals(98, mState.remainingQuota);

        MacroTemplateSlot roScoreSlot = new MacroTemplateSlot(
                "scoreboard players set $(holder) ro_hp $(val)", List.of("holder", "val"));
        Mc12111RuntimeOps.invokeMacroTemplateLine(mState, level, roScoreSlot, List.of("holder", "val"), new Object[]{"#m1", 10}, List.of("holder", "val"));
        assertFalse(mState.lastSuccess);
        assertEquals(0, mState.lastResult);

        CompiledPath p1 = Mc12111RuntimeOps.parseCompiledPathCached("arr[0].val");
        CompiledPath p2 = Mc12111RuntimeOps.parseCompiledPathCached("arr[0].val");
        assertSame(p1, p2);
        Mc12111RuntimeOps.clearCaches();
    }
}
