package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.AccessorBlockInput;
import com.mcfjit.fabric12111.mixin.AccessorExecutionContext;
import com.mcfjit.fabric12111.mixin.AccessorLocalCoordinates;
import com.mcfjit.fabric12111.mixin.AccessorScoreHolderSelectorResult;
import com.mcfjit.fabric12111.mixin.AccessorWorldCoordinate;
import com.mcfjit.fabric12111.mixin.AccessorWorldCoordinates;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.analysis.StorageEffect;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.StringReader;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.blocks.BlockInput;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.LocalCoordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.EntryAction;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
//? if >=1.21.11 {
import net.minecraft.world.entity.monster.zombie.Zombie;
//? } else {
//import net.minecraft.world.entity.monster.Zombie;
//? }
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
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
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering every verified P0/P1 correctness fix and the
 * {@code stellarity_aj} hot-path macro-dispatch performance fix in {@code :fabric},
 * migrated onto the multi-owner domain runtime bridge &amp; {@link TieredCallSiteRuntime}.
 */
class FabricAuditFixesRegressionTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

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
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
    }

    private MinecraftServer newStubServer() {
        MinecraftServer s = alloc(DedicatedServer.class);
        serversToClean.add(s);
        return s;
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

    private static TieredCallSiteRuntime.FunctionSlot installCompiledSlot(
            ServerJitManager mgr,
            ResourceId fnId,
            boolean isMacro,
            List<MacroParamSchema> params,
            MethodHandle body
    ) {
        TieredCallSiteRuntime<ServerLevel, Entity> rt = mgr.runtime();
        if (isMacro) {
            mgr.registerMacroParams(fnId, params);
        }
        return rt.installCompiledSlotForTest(fnId, isMacro, fakeLoadedClass(body), params);
    }

    // =========================================================================
    // 1. P1 PERF — stellarity_aj hot macro dispatch ZERO objective snapshots
    // =========================================================================

    @Test
    void hotMacroDispatchAvoidsObjectiveSnapshotAndLibraryLookup() throws Throwable {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        ResourceId fnId = ResourceId.parse("stellarity:hot_macro");
        List<MacroParamSchema> params = List.of(new MacroParamSchema("x", MacroParamSchema.MacroParamType.INT));

        AtomicInteger calls = new AtomicInteger(0);
        MethodHandle body = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "macroNoOpBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, Object[].class)
        ).bindTo(calls);

        installCompiledSlot(mgr, fnId, true, params, body);

        CompoundTag args = new CompoundTag();
        args.putInt("x", 42);
        JitExecState state = new JitExecState();
        state.reset(10000, 1000, false);

        long snapsBefore = mgr.objectiveSnapshotCount();
        for (int i = 0; i < 500; i++) {
            ExecOutcome out = mgr.tryInvokeFromRuntime(
                    fnId, state, null, null, 0, 0, 0, 0, 0, 0,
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
            double x, double y, double z, float yaw, float pitch, int ctxFlags, Object[] args
    ) {
        counter.incrementAndGet();
        state.hasReturned = true;
        state.returnSuccess = true;
        state.returnValue = (args != null && args.length > 0 && args[0] instanceof Number n) ? n.intValue() : 0;
    }

    // =========================================================================
    // 2. ANNOTATED_OPAQUE_CMD — /give & gameplay commands preserve exact effects & block cache
    // =========================================================================

    @Test
    void annotatedGiveAndGameplayCommandsPreserveExactEffectsAndBlockCache() {
        McFunctionParser parser = new McFunctionParser();

        IrFunction giveFn = parser.parseFunction(
                ResourceId.parse("demo:annotated_give"),
                "give @s minecraft:diamond[max_stack_size=1] 101");
        IrOp.Intrinsic giveOp = assertInstanceOf(IrOp.Intrinsic.class, giveFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, giveOp.desc());
        assertEquals("give @s minecraft:diamond[max_stack_size=1] 101",
                ((Expr.Const) giveOp.args().get(0)).value());
        // P1-07: callback-capable /give can trigger advancement rewards that mutate blocks, so it invalidates block cache
        assertEquals(Boolean.TRUE, ((Expr.Const) giveOp.args().get(1)).value());
        EffectSummary giveEff = assertInstanceOf(EffectSummary.class, ((Expr.Const) giveOp.args().get(2)).value());
        assertFalse(giveEff.opaqueWorldBarrier());
        assertSame(ScoreEffect.ALL, giveEff.scores());
        assertSame(StorageEffect.ALL, giveEff.storage());
        assertTrue(giveEff.writesWorldGlobals());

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

        JitExecState state = new JitExecState();
        Object sentinel = new Object();
        state.cachedBlockChunkSection = sentinel;
        state.cachedSecX = 3;
        state.cachedSecY = 4;
        state.cachedSecZ = 5;
        CommandDispatchRuntimeOps.invokeAnnotatedCommand(state, null, "", false);
        assertSame(sentinel, state.cachedBlockChunkSection);
        assertEquals(3, state.cachedSecX);
        assertFalse(state.lastSuccess);
    }

    // =========================================================================
    // 3. P0 #2 — Fast selector worldLimited parity, empty tag=, multi type=!
    // =========================================================================

    @Test
    void fastSelectorMatchesVanillaWorldLimitedEmptyTagAndMultiNegatedTypes() throws Exception {
        String[] selectors = {
                //? if >=1.21 {
                "@a", "@p", "@r", "@e", "@n", "@e[tag=foo]",
                //? } else {
                //"@a", "@p", "@r", "@e", "@e[tag=foo]",
                //? }
                "@a[distance=..10]", "@e[distance=5..]", "@e[x=0,y=64,z=0]", "@e[dx=5]"
        };
        for (String raw : selectors) {
            boolean vanillaWorldLimited = new EntitySelectorParser(new StringReader(raw), true).parse().isWorldLimited();
            SelectorRuntimeOps.CompiledSelector compiled = SelectorRuntimeOps.compileSelector(SelectorPlan.parse(raw));
            assertEquals(vanillaWorldLimited, compiled.worldLimited,
                    "worldLimited mismatch for selector: " + raw);
        }

        Entity untagged = stubEntity(EntityType.MARKER);
        Entity tagged = stubEntity(EntityType.MARKER, "important");

        var selNoTags = SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[tag=]"));
        assertTrue(selNoTags.fastPath);
        assertTrue(selNoTags.requireNoTags);
        assertTrue(SelectorRuntimeOps.matchesFast(null, untagged, 0, 0, 0, selNoTags));
        assertFalse(SelectorRuntimeOps.matchesFast(null, tagged, 0, 0, 0, selNoTags));

        var selAnyTag = SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[tag=!]"));
        assertTrue(selAnyTag.fastPath);
        assertTrue(selAnyTag.requireAnyTag);
        assertFalse(SelectorRuntimeOps.matchesFast(null, untagged, 0, 0, 0, selAnyTag));
        assertTrue(SelectorRuntimeOps.matchesFast(null, tagged, 0, 0, 0, selAnyTag));

        var selMultiNegType = SelectorRuntimeOps.compileSelector(SelectorPlan.parse("@e[type=!zombie,type=!skeleton]"));
        assertTrue(selMultiNegType.fastPath);
        assertEquals(2, selMultiNegType.excludedTypes.size());
        assertFalse(SelectorRuntimeOps.matchesFast(null, stubEntity(EntityType.ZOMBIE), 0, 0, 0, selMultiNegType));
        assertFalse(SelectorRuntimeOps.matchesFast(null, stubEntity(EntityType.SKELETON), 0, 0, 0, selMultiNegType));
        assertTrue(SelectorRuntimeOps.matchesFast(null, untagged, 0, 0, 0, selMultiNegType));

        Entity owEnt = stubEntity(EntityType.MARKER, "global");
        Entity netherEnt = stubEntity(EntityType.MARKER, "global");
        ServerLevelWithEntities owLevel = alloc(ServerLevelWithEntities.class);
        ServerLevelWithEntities netherLevel = alloc(ServerLevelWithEntities.class);
        MinecraftServer multiDimServer = newStubServer();
        Map<Object, ServerLevel> levelsMap = new LinkedHashMap<>();
        levelsMap.put("overworld", owLevel);
        levelsMap.put("nether", netherLevel);
        setField(multiDimServer, MinecraftServer.class, "levels", levelsMap);
        setField(owLevel, ServerLevelWithEntities.class, "entities", List.of(owEnt));
        setField(owLevel, ServerLevelWithEntities.class, "stubServer", multiDimServer);
        setField(netherLevel, ServerLevelWithEntities.class, "entities", List.of(netherEnt));
        setField(netherLevel, ServerLevelWithEntities.class, "stubServer", multiDimServer);

        List<Entity> crossDimFound = SelectorRuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@e[tag=global]"), true);
        assertEquals(2, crossDimFound.size());
        assertTrue(crossDimFound.contains(owEnt));
        assertTrue(crossDimFound.contains(netherEnt));

        List<Entity> worldLimitedFound = SelectorRuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@e[tag=global,distance=..10]"), true);
        assertEquals(1, worldLimitedFound.size());
        assertTrue(worldLimitedFound.contains(owEnt));

        ServerPlayer owPlayer = alloc(ServerPlayer.class);
        setField(owPlayer, Entity.class, "type", EntityType.PLAYER);
        setField(owPlayer, Entity.class, "tags", new LinkedHashSet<>());
        setField(owPlayer, Entity.class, "position", Vec3.ZERO);
        ServerPlayer netherPlayer = alloc(ServerPlayer.class);
        setField(netherPlayer, Entity.class, "type", EntityType.PLAYER);
        setField(netherPlayer, Entity.class, "tags", new LinkedHashSet<>());
        setField(netherPlayer, Entity.class, "position", Vec3.ZERO);

        net.minecraft.server.players.PlayerList fakePlayerList =
                alloc(net.minecraft.server.dedicated.DedicatedPlayerList.class);
        setField(fakePlayerList, net.minecraft.server.players.PlayerList.class, "players", List.of(owPlayer, netherPlayer));
        setField(multiDimServer, MinecraftServer.class, "playerList", fakePlayerList);
        setField(owLevel, ServerLevelWithEntities.class, "levelPlayers", List.of(owPlayer));

        List<Entity> allPlayers = SelectorRuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@a"), true);
        assertEquals(2, allPlayers.size());
        List<Entity> localPlayers = SelectorRuntimeOps.selectEntitiesTyped(
                owLevel, null, 0, 0, 0, SelectorPlan.parse("@a[distance=..10]"), true);
        assertEquals(1, localPlayers.size());
    }

    // =========================================================================
    // 4. P0 #3 — modifyMcTagPath non-list preservation & exact insert bounds
    // =========================================================================

    @Test
    void modifyMcTagPathPreservesNonListsAndEnforcesExactVanillaInsertBounds() {
        CompoundTag root = new CompoundTag();
        CompoundTag config = new CompoundTag();
        config.putInt("important", 123);
        root.put("config", config);

        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("config"),
                StorageOpKind.APPEND, IntTag.valueOf(1), 0));
        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("config"),
                StorageOpKind.PREPEND, IntTag.valueOf(1), 0));
        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("config"),
                StorageOpKind.INSERT, IntTag.valueOf(1), 0));
        assertInstanceOf(CompoundTag.class, root.get("config"));
        //? if >=1.21.5 {
        assertEquals(123, ((CompoundTag) root.get("config")).getIntOr("important", -1));
        //? } else {
        //assertEquals(123, ((CompoundTag) root.get("config")).getInt("important"));
        //? }

        root.putInt("num", 42);
        CompoundTag patch = new CompoundTag();
        patch.putInt("a", 1);
        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("num"),
                StorageOpKind.MERGE, patch, 0));
        assertEquals(IntTag.valueOf(42), root.get("num"));

        ListTag items = new ListTag();
        items.add(IntTag.valueOf(10));
        items.add(IntTag.valueOf(20));
        root.put("items", items);

        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(99), 5));
        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(99), -4));
        assertEquals(2, items.size());

        assertTrue(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(30), -1));
        assertEquals(List.of(IntTag.valueOf(10), IntTag.valueOf(20), IntTag.valueOf(30)), items);
        assertTrue(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("items"),
                StorageOpKind.INSERT, IntTag.valueOf(5), -4));
        assertEquals(List.of(IntTag.valueOf(5), IntTag.valueOf(10), IntTag.valueOf(20), IntTag.valueOf(30)), items);

        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("missing.nested"),
                StorageOpKind.INSERT, IntTag.valueOf(1), 5));
        assertFalse(root.contains("missing"));

        root.put("arr", new IntArrayTag(new int[]{1, 2}));
        assertTrue(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("arr"),
                StorageOpKind.APPEND, IntTag.valueOf(3), 0));
        assertArrayEquals(new int[]{1, 2, 3}, ((IntArrayTag) root.get("arr")).getAsIntArray());
        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("arr"),
                StorageOpKind.APPEND, StringTag.valueOf("bad"), 0));
        assertArrayEquals(new int[]{1, 2, 3}, ((IntArrayTag) root.get("arr")).getAsIntArray());

        CompoundTag unchanged = new CompoundTag();
        unchanged.putInt("important", 123);
        assertFalse(NbtRuntimeOps.modifyMcTagPath(null, root, CompiledPath.parse("config"),
                StorageOpKind.MERGE, unchanged, 0));
    }

    // =========================================================================
    // 5. ANNOTATED_OPAQUE_CMD — /setblock, /fill, /clone preserve exact effects & invalidate block cache
    // =========================================================================

    @Test
    void annotatedBlockCommandsPreserveExactEffectsAndInvalidateBlockCache() {
        McFunctionParser parser = new McFunctionParser();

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

        IrFunction keepFn = parser.parseFunction(
                ResourceId.parse("demo:sb_keep"), "setblock 0 64 0 minecraft:glass keep");
        IrOp.Intrinsic keepOp = assertInstanceOf(IrOp.Intrinsic.class, keepFn.body().ops().get(0));
        assertSame(OpRegistry.ANNOTATED_OPAQUE_CMD, keepOp.desc());
        assertEquals(Boolean.TRUE, ((Expr.Const) keepOp.args().get(1)).value());
        EffectSummary keepEff = assertInstanceOf(EffectSummary.class, ((Expr.Const) keepOp.args().get(2)).value());
        assertTrue(keepEff.readsBlocks());
        assertTrue(keepEff.writesBlocks());
        assertFalse(keepEff.entities().spawnsEntities());

        JitExecState state = new JitExecState();
        state.cachedBlockChunkSection = new Object();
        state.cachedChunkLevel = new Object();
        state.cachedSecX = 11;
        state.cachedSecY = 4;
        state.cachedSecZ = -7;
        CommandDispatchRuntimeOps.invokeAnnotatedCommand(state, null, "", true);
        assertNull(state.cachedBlockChunkSection);
        assertNull(state.cachedChunkLevel);
        assertEquals(Integer.MIN_VALUE, state.cachedSecX);
    }

    // =========================================================================
    // 6. P0 #5 — 3-state ExecOutcome, no double-exec, immediate callsite invalidation
    // =========================================================================

    @Test
    void midExecFailureInvalidatesSlotAndCallSiteAndNeverRequestsVanillaReExec() throws Throwable {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        ResourceId fnId = ResourceId.parse("demo:fail_mid");
        AtomicInteger sideEffects = new AtomicInteger(0);
        MethodHandle failingHandle = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "plainFailingBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class)
        ).bindTo(sideEffects);

        TieredCallSiteRuntime.FunctionSlot slot = installCompiledSlot(mgr, fnId, false, List.of(), failingHandle);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);

        ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0, 0, 0,
                null, null, null, false, false);

        assertEquals(ExecOutcome.MID_EXEC_FAILED, outcome);
        assertEquals(1, sideEffects.get());
        assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, slot.tier());
        assertNull(slot.loadedClass());
        assertNotSame(failingHandle, slot.callSite.getTarget());

        ExecOutcome second = mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0, 0, 0,
                null, null, null, false, false);
        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, second);
        assertEquals(1, sideEffects.get());
    }

    @SuppressWarnings("unused")
    private static void plainFailingBody(
            AtomicInteger sideEffects,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags
    ) {
        sideEffects.incrementAndGet();
        throw new IllegalStateException("simulated read-only objective write");
    }

    // =========================================================================
    // 7. P0 #6 — Shared command quota & fork budget across Vanilla <-> JIT
    // =========================================================================

    static final class TestExecutionContext extends ExecutionContext<CommandSourceStack>
            implements AccessorExecutionContext {
        private int quota;
        private int depth;
        boolean overflow;
        boolean closed;
        private final Deque<CommandQueueEntry<?>> queue = new ArrayDeque<>();
        private final List<CommandQueueEntry<?>> newTop = new ArrayList<>();

        TestExecutionContext(int commandLimit, int forkLimit) {
            super(commandLimit, forkLimit, InactiveProfiler.INSTANCE);
            this.quota = commandLimit;
        }

        @Override public int mcfjit$getCommandQuota() { return quota; }
        @Override public void mcfjit$setCommandQuota(int quota) { this.quota = quota; }
        @Override public Deque<CommandQueueEntry<?>> mcfjit$getCommandQueue() { return queue; }
        @Override public List<CommandQueueEntry<?>> mcfjit$getNewTopCommands() { return newTop; }
        @Override public int mcfjit$getCurrentFrameDepth() { return depth; }
        @Override public void mcfjit$setCurrentFrameDepth(int depth) { this.depth = depth; }
        @Override public boolean mcfjit$isQueueOverflow() { return overflow; }

        @Override
        public void queueNext(CommandQueueEntry<CommandSourceStack> entry) {
            newTop.add(entry);
        }

        @Override
        public void mcfjit$pushNewCommands() {
            for (int i = newTop.size() - 1; i >= 0; i--) {
                queue.addFirst(newTop.get(i));
            }
            newTop.clear();
        }

        @Override
        public void close() {
            closed = true;
            super.close();
        }
    }

    @Test
    void sharedQuotaAndForkBudgetPropagateAcrossNestedJitAndEnclosingExecutionContext() {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        TestExecutionContext enclosing = new TestExecutionContext(100, 50);

        JitExecState outer = mgr.borrowState(null, enclosing);
        assertEquals(100, outer.remainingQuota);
        assertEquals(50, outer.remainingForks);
        assertEquals(50, outer.forkLimit);

        // Populate caches on outer so we can verify nested releaseState invalidates parent caches!
        outer.cachedBlockChunkSection = new Object();
        outer.cachedCss = new Object();

        outer.remainingQuota -= 35;
        outer.remainingForks -= 12;

        JitExecState inner = mgr.borrowState(null, enclosing);
        assertEquals(65, inner.remainingQuota);
        assertEquals(38, inner.remainingForks);

        inner.remainingQuota -= 20;
        inner.remainingForks -= 10;

        mgr.releaseState(inner, enclosing);
        assertEquals(45, outer.remainingQuota);
        assertEquals(28, outer.remainingForks);
        assertEquals(45, enclosing.mcfjit$getCommandQuota());
        assertNull(outer.cachedBlockChunkSection, "ADR-2/3: nested releaseState MUST invalidate parent block cache");
        assertNull(outer.cachedCss, "ADR-2/3: nested releaseState MUST invalidate parent CSS cache");

        outer.remainingQuota -= 15;
        mgr.releaseState(outer, enclosing);
        assertEquals(30, enclosing.mcfjit$getCommandQuota());

        JitExecState exhausted = new JitExecState();
        exhausted.reset(0, 10, false);
        AtomicBoolean ranFallback = new AtomicBoolean(false);
        CommandDispatchRuntimeOps.runSynchronouslyInFreshContext(null, exhausted, ctx -> ranFallback.set(true));
        assertFalse(ranFallback.get());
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

        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, null));
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, new CompoundTag()));

        CompoundTag missingOne = new CompoundTag();
        missingOne.putInt("value", 5);
        missingOne.putDouble("scale", 1.5);
        missingOne.putString("fn", "demo:ok");
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, missingOne));

        CompoundTag badInt = missingOne.copy();
        badInt.putString("label", "hi");
        badInt.putDouble("value", 1.5);
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, badInt));

        CompoundTag badStrInt = missingOne.copy();
        badStrInt.putString("label", "hi");
        badStrInt.putString("value", "not_a_number");
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, badStrInt));

        CompoundTag badId = missingOne.copy();
        badId.putString("label", "hi");
        badId.putString("fn", "INVALID SPACE!");
        assertNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, badId));

        CompoundTag valid = missingOne.copy();
        valid.putString("label", "hello");
        Object[] bound = ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, valid);
        assertNotNull(bound);
        assertEquals(4, bound.length);
        assertEquals(5, bound[0]);
        assertEquals(1.5, bound[1]);
        assertEquals("demo:ok", bound[2]);
        assertEquals("hello", bound[3]);

        CompoundTag strInt = valid.copy();
        strInt.putString("value", "-123");
        assertNotNull(ServerJitManager.bindCompoundToMacroArgsStrict(macroFn, strInt));

        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        ResourceId fnId = macroFn.id();
        AtomicInteger invoked = new AtomicInteger(0);
        MethodHandle mh = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "macroNoOpBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, Object[].class)
        ).bindTo(invoked);
        installCompiledSlot(mgr, fnId, true, macroFn.params(), mh);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        assertEquals(
                ExecOutcome.PRE_EXEC_FALLBACK,
                mgr.tryInvokeFromRuntime(fnId, state, null, null, 0, 0, 0, 0, 0, 0,
                        new CompoundTag(), null, null, false, false)
        );
        assertEquals(0, invoked.get());
    }

    // =========================================================================
    // 9. P1 #8 — evalFunctionPredicate #tag short-circuits on first explicit return
    // 10. P1 #9 — invokeTagWithMacroArgs return parity across compiled callees
    // =========================================================================

    @Test
    void functionTagPredicateShortCircuitsOnFirstExplicitReturnAndTagMacroPreservesReturn() throws Throwable {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        ResourceId idA = ResourceId.parse("demo:ret_zero");
        ResourceId idB = ResourceId.parse("demo:ret_seven");
        ResourceId tagId = ResourceId.parse("demo:check");

        CommandFunction<CommandSourceStack> stubA = stubCommandFunction(McIds.tryParse("demo:ret_zero"));
        CommandFunction<CommandSourceStack> stubB = stubCommandFunction(McIds.tryParse("demo:ret_seven"));
        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(stubA.id(), stubA, stubB.id(), stubB));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of(McIds.tryParse("demo:check"), List.of(stubA, stubB)));
        mgr.onReload(fakeLib);

        AtomicInteger runsA = new AtomicInteger(0);
        AtomicInteger runsB = new AtomicInteger(0);
        MethodHandle baseRet = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "plainReturningBody",
                MethodType.methodType(void.class, AtomicInteger.class, int.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class)
        );
        MethodHandle mhA = MethodHandles.insertArguments(baseRet, 0, runsA, 0);
        MethodHandle mhB = MethodHandles.insertArguments(baseRet, 0, runsB, 7);

        installCompiledSlot(mgr, idA, false, List.of(), mhA);
        installCompiledSlot(mgr, idB, false, List.of(), mhB);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        boolean predRes = mgr.evalFunctionPredicate(
                new Callee.Tag(tagId), state, null, null, 0, 0, 0, 0, 0, 0);
        assertFalse(predRes);
        assertEquals(1, runsA.get());
        assertEquals(0, runsB.get());

        runsA.set(0);
        runsB.set(0);
        state.reset(1000, 1000, false);
        mgr.invokeTagWithMacroArgs(tagId, state, null, null, 0, 0, 0, 0, 0, 0, new CompoundTag());
        assertEquals(1, runsA.get());
        assertEquals(1, runsB.get());
        assertTrue(state.hasReturned);
        assertTrue(state.returnSuccess);
        assertEquals(7, state.returnValue);
        assertEquals(7, state.lastResult);
    }

    @SuppressWarnings("unused")
    private static void plainReturningBody(
            AtomicInteger counter, int retVal,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags
    ) {
        counter.incrementAndGet();
        state.hasReturned = true;
        state.returnSuccess = true;
        state.returnValue = retVal;
    }

    private static CommandFunction<CommandSourceStack> stubCommandFunction(net.minecraft.resources.Identifier id) {
        return new CommandFunction<>() {
            @Override
            public net.minecraft.resources.Identifier id() {
                return id;
            }

            //? if >=1.20.5 {
            @Override
            public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
            ) {
                throw new UnsupportedOperationException();
            }
            //? } else {
            //@Override
            //public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
            //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher,
            //        CommandSourceStack source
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

        Entity s1 = stubEntity(EntityType.MARKER, "source");
        Entity s2 = stubEntity(EntityType.MARKER, "source");
        setField(s1, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000001");
        setField(s2, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000002");

        sb.getOrCreatePlayerScore(net.minecraft.world.scores.ScoreHolder.forNameOnly("#sum"), obj).set(0);
        sb.getOrCreatePlayerScore(s1, obj).set(3);
        sb.getOrCreatePlayerScore(s2, obj).set(5);

        ServerLevelWithEntities entityLevel = alloc(ServerLevelWithEntities.class);
        setField(entityLevel, ServerLevelWithEntities.class, "scoreboard", sb);
        setField(entityLevel, ServerLevelWithEntities.class, "entities", List.of(s1, s2));

        JitExecState state = new JitExecState();
        ScoreSlot dst = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#sum"), "test", false);
        Expr rhs = new Expr.Load(new StateLoc.Score(new ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Selected(SelectorPlan.parse("@e[tag=source,distance=..10]")),
                "test", false)));

        ScoreRuntimeOps.scoreOpComplex(state, entityLevel, null, 0, 0, 0,
                dst, ScoreArithKind.ADD.ordinal(), rhs, null, List.of());

        assertTrue(state.lastSuccess);
        assertEquals(8, state.lastResult);
        assertEquals(8, sb.getPlayerScoreInfo(net.minecraft.world.scores.ScoreHolder.forNameOnly("#sum"), obj).value());

        ScoreSlot roDst = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("#sum"), "ro", false);
        ScoreRuntimeOps.scoreOpComplex(state, entityLevel, null, 0, 0, 0,
                roDst, ScoreArithKind.ADD.ordinal(), rhs, null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
    }

    static final class ServerLevelWithEntities extends ServerLevel {
        ServerScoreboard scoreboard;
        List<Entity> entities;
        List<ServerPlayer> levelPlayers;
        MinecraftServer stubServer;

        ServerLevelWithEntities() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public Iterable<Entity> getAllEntities() { return entities != null ? entities : List.of(); }
        @Override public List<ServerPlayer> players() { return levelPlayers != null ? levelPlayers : List.of(); }
        @Override public MinecraftServer getServer() { return stubServer; }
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

        EntityRuntimeOps.applyEntityFieldWrite(null, player, EntityFieldId.POS_X, 100.0);
        EntityRuntimeOps.applyEntityFieldWrite(null, player, EntityFieldId.POS_XYZ, new double[]{999.0, 999.0, 999.0});
        EntityRuntimeOps.applyEntityFieldWrite(null, player, EntityFieldId.ROT_YAW, 180.0);
        EntityRuntimeOps.applyEntityFieldWrite(null, player, EntityFieldId.MOTION_Y, 5.0);
        EntityRuntimeOps.applyEntityFieldWrite(null, player, EntityFieldId.ON_GROUND, true);

        assertEquals(10.0, player.getX(), 1e-9);
        assertEquals(64.0, player.getY(), 1e-9);
        assertEquals(45.0f, player.getYRot(), 1e-6f);
        assertEquals(0.0, player.getDeltaMovement().y, 1e-9);
        assertEquals(Set.of("keep"), player.getTags());
    }

    // =========================================================================
    // 13. P1 #12 — Teleport post-teleport state transitions
    // =========================================================================

    @Test
    void postTeleportStateClearsVerticalVelocitySetsOnGroundAndStopsMobNavigation() {
        AtomicBoolean navStopped = new AtomicBoolean(false);
        PathNavigation trackingNav = alloc(TrackingNavigation.class);
        setField(trackingNav, TrackingNavigation.class, "stoppedFlag", navStopped);

        TestMob testMob = alloc(TestMob.class);
        setField(testMob, Entity.class, "deltaMovement", new Vec3(1.25, -2.5, -0.75));
        setField(testMob, Entity.class, "onGround", false);
        setField(testMob, net.minecraft.world.entity.Mob.class, "navigation", trackingNav);
        setField(testMob, TestMob.class, "fallFlying", false);

        EntityRuntimeOps.applyPostTeleportState(testMob);

        assertEquals(1.25, testMob.getDeltaMovement().x, 1e-9);
        assertEquals(0.0, testMob.getDeltaMovement().y, 1e-9);
        assertEquals(-0.75, testMob.getDeltaMovement().z, 1e-9);
        assertTrue(testMob.onGround());
        assertTrue(navStopped.get());

        navStopped.set(false);
        TestMob glidingMob = alloc(TestMob.class);
        setField(glidingMob, Entity.class, "deltaMovement", new Vec3(1.0, -3.0, 2.0));
        setField(glidingMob, Entity.class, "onGround", false);
        setField(glidingMob, net.minecraft.world.entity.Mob.class, "navigation", trackingNav);
        setField(glidingMob, TestMob.class, "fallFlying", true);

        EntityRuntimeOps.applyPostTeleportState(glidingMob);

        assertEquals(-3.0, glidingMob.getDeltaMovement().y, 1e-9);
        assertFalse(glidingMob.onGround());
        assertTrue(navStopped.get());
    }

    private static final class TrackingNavigation extends PathNavigation {
        AtomicBoolean stoppedFlag;
        TrackingNavigation() { super(null, null); }
        @Override public void stop() { stoppedFlag.set(true); }
        @Override protected net.minecraft.world.level.pathfinder.PathFinder createPathFinder(int maxVisitedNodes) { return null; }
        @Override protected Vec3 getTempMobPos() { return Vec3.ZERO; }
        @Override protected boolean canUpdatePath() { return false; }
        //? if >=1.21.5 {
        @Override public boolean canNavigateGround() { return true; }
        //? }
    }

    private static final class TestMob extends PathfinderMob {
        boolean fallFlying;
        TestMob() { super(null, null); }
        @Override public boolean isFallFlying() { return fallFlying; }
        @Override protected void checkSupportingBlock(boolean onGround, Vec3 movement) {}
    }

    // =========================================================================
    // 14. P1 #14 — PredicateRuntimeBridge empty/sentinel block set
    // =========================================================================

    @Test
    void predicateRuntimeBridgeBlockSetDistinguishesSentinelAndUnknownFromStateWildcard() {
        var emptySentinel = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateSpecs.BlockSetSpec(List.of(""), List.of(), Map.of()));
        assertFalse(emptySentinel.matchAnyBlock());
        assertTrue(emptySentinel.blocks().isEmpty());
        assertTrue(emptySentinel.tags().isEmpty());

        var unknownBlock = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateSpecs.BlockSetSpec(List.of("minecraft:does_not_exist_12345"), List.of(), Map.of()));
        assertFalse(unknownBlock.matchAnyBlock());
        assertTrue(unknownBlock.blocks().isEmpty());

        var stateOnlyWildcard = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateSpecs.BlockSetSpec(List.of(), List.of(), Map.of("lit", "true")));
        assertTrue(stateOnlyWildcard.matchAnyBlock());
    }

    // =========================================================================
    // 15. P1 #16 — ServerRuntimeCaches ScoreSlotCache strong refs cleared on clearAll / shutdown
    // =========================================================================

    @Test
    void scoreSlotCacheReleasesStrongReferencesOnClearAndShutdown() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        mgr.caches().scoreCache();
        assertTrue(mgr.caches().hasRetainedFastScoreCacheRefs());
        mgr.caches().clearScoreCache();
        assertFalse(mgr.caches().hasRetainedFastScoreCacheRefs());

        mgr.caches().scoreCache();
        ServerJitManager.shutdown(srv);
        assertFalse(mgr.caches().hasRetainedFastScoreCacheRefs());
    }

    // =========================================================================
    // 16. /mcfjit disable gates server-scoped McfJitPredicateFastPathProvider SPI
    // =========================================================================

    @Test
    void mcfjitDisableGatesServerScopedPredicateFastPathProviderSpi() {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        McfJitPredicateFastPathProvider provider = mgr.predicateFastPath();
        provider.setHotThreshold(1);
        WeatherCheck cond = new WeatherCheck(Optional.of(true), Optional.empty());
        LootContext fakeCtx = alloc(LootContext.class);

        mgr.setEnabled(false);
        assertFalse(provider.isEnabled(), "Disabling ServerJitManager must disable its server-scoped predicate SPI");
        assertNull(provider.tryEvaluate(cond, fakeCtx));
        assertEquals(0, provider.cacheSize());
    }

    // =========================================================================
    // 17. Stage 5 — Fast selector EntityType TagKey (#tag / !#tag) & silent macro rejection
    // =========================================================================

    @Test
    void fastSelectorHandlesPositiveAndNegatedEntityTypeTags() {
        var negTagSel = SelectorRuntimeOps.compileSelector(
                SelectorPlan.parse("@e[type=!#thepa:unaffected,distance=..3]"));
        assertTrue(negTagSel.fastPath);
        assertTrue(negTagSel.worldLimited);
        assertEquals(1, negTagSel.excludedTypeTags.size());
        assertEquals("thepa:unaffected", negTagSel.excludedTypeTags.get(0).location().toString());
        assertTrue(negTagSel.positiveTypeTags.isEmpty());

        Entity marker = stubEntity(EntityType.MARKER);
        assertTrue(SelectorRuntimeOps.matchesFast(null, marker, 0, 0, 0, negTagSel));

        var posTagSel = SelectorRuntimeOps.compileSelector(
                SelectorPlan.parse("@e[type=#thepa:unaffected,distance=..3]"));
        assertTrue(posTagSel.fastPath);
        assertEquals(1, posTagSel.positiveTypeTags.size());
        assertFalse(SelectorRuntimeOps.matchesFast(null, marker, 0, 0, 0, posTagSel));

        var combined = SelectorRuntimeOps.compileSelector(
                SelectorPlan.parse("@e[type=!#thepa:a,type=!#thepa:b,type=!zombie]"));
        assertTrue(combined.fastPath);
        assertEquals(2, combined.excludedTypeTags.size());
        assertEquals(1, combined.excludedTypes.size());
        assertFalse(SelectorRuntimeOps.matchesFast(null, stubEntity(EntityType.ZOMBIE), 0, 0, 0, combined));
        assertTrue(SelectorRuntimeOps.matchesFast(null, marker, 0, 0, 0, combined));
    }

    @Test
    void runVanillaSubFunctionHandlesFunctionInstantiationExceptionAsFailure() {
        MinecraftServer dummyServer = newStubServer();
        net.minecraft.commands.Commands fakeCommands = alloc(net.minecraft.commands.Commands.class);
        setField(fakeCommands, net.minecraft.commands.Commands.class, "dispatcher",
                new com.mojang.brigadier.CommandDispatcher<CommandSourceStack>());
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

        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        var fnId = McIds.fromNamespaceAndPath("demo", "missing_arg_macro");
        CommandFunction<CommandSourceStack> throwingMacro = new CommandFunction<>() {
            @Override
            public net.minecraft.resources.Identifier id() { return fnId; }
            //? if >=1.20.5 {
            @Override
            public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
            ) throws net.minecraft.commands.FunctionInstantiationException {
                throw new net.minecraft.commands.FunctionInstantiationException(
                        net.minecraft.network.chat.Component.literal("Missing argument uuid"));
            }
            //? } else {
            //@Override
            //public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
            //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher,
            //        CommandSourceStack source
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

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.lastSuccess = true;
        state.lastResult = 99;
        ServerLevelWithEntities dummyLevel = alloc(ServerLevelWithEntities.class);
        setField(dummyLevel, ServerLevelWithEntities.class, "stubServer", dummyServer);
        setField(dummyLevel, net.minecraft.world.level.Level.class, "dimension", net.minecraft.world.level.Level.OVERWORLD);
        mgr.runVanillaSubFunction(
                ResourceId.parse("demo:missing_arg_macro"),
                state, dummyLevel, null, 0, 0, 0, 0f, 0f, 0,
                new CompoundTag());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
    }

    // =========================================================================
    // 18. Universal Blind-Test Fixes #1-#4
    // =========================================================================

    static class UnloadedGuardServerLevel extends ServerLevel {
        final AtomicInteger blockEntityCalls = new AtomicInteger();
        final AtomicInteger blockStateCalls = new AtomicInteger();
        final AtomicInteger getChunkCalls = new AtomicInteger();
        ServerScoreboard stubScoreboard;
        net.minecraft.server.level.ServerChunkCache stubChunkCache;
        MinecraftServer stubServer;

        UnloadedGuardServerLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public boolean hasChunk(int chunkX, int chunkZ) { return false; }
        @Override public boolean isInWorldBounds(net.minecraft.core.BlockPos pos) { return true; }
        @Override public boolean isOutsideBuildHeight(int y) { return false; }
        @Override public boolean isLoaded(net.minecraft.core.BlockPos pos) { return false; }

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

        @Override public net.minecraft.server.level.ServerChunkCache getChunkSource() { return stubChunkCache; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public boolean isRaining() { return false; }
        @Override public boolean canSeeSky(net.minecraft.core.BlockPos pos) { return true; }
        @Override public net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension() {
            return net.minecraft.world.level.Level.OVERWORLD;
        }
        @Override public net.minecraft.core.RegistryAccess registryAccess() {
            return net.minecraft.core.RegistryAccess.EMPTY;
        }
    }

    private static class NullChunkCache extends net.minecraft.server.level.ServerChunkCache {
        final AtomicInteger getChunkNowCalls = new AtomicInteger();

        NullChunkCache() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null, null);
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

        assertEquals(-1, BlockRuntimeOps.blockDataExists(level, 29965, 88, 30022, CompiledPath.ROOT));

        state.lastSuccess = true;
        state.lastResult = 77;
        NbtRuntimeOps.blockDataGet(state, level, 29965, 88, 30022, CompiledPath.ROOT, false, 1.0);
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        state.lastSuccess = true;
        state.lastResult = 77;
        NbtRuntimeOps.blockDataModify(state, level, null, 0, 0, 0,
                29965, 88, 30022, CompiledPath.parse("Items"), 0, 0,
                new NbtValueExpr.Literal(new NbtValue.NbtInt(1)), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        state.lastSuccess = true;
        state.lastResult = 77;
        NbtRuntimeOps.blockDataRemove(state, level, 29965, 88, 30022, CompiledPath.parse("Items"));
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        CoordExpr unloadedPos = new CoordExpr(
                CoordExpr.CoordComponent.absolute(29965), CoordExpr.CoordComponent.absolute(88), CoordExpr.CoordComponent.absolute(30022));
        NbtRuntimeOps.commitBlockPathStore(level, 0, 0, 0,
                new StateLoc.BlockPath(unloadedPos, CompiledPath.parse("x")), NumericType.INT, 1.0, 5);

        assertNull(NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.FromBlock(unloadedPos, CompiledPath.ROOT),
                level, null, 0, 0, 0, null, List.of()));

        assertFalse(BlockRuntimeOps.checkBlock(state, level, 29965, 88, 30022, BlockMatcher.parse("minecraft:stone")));
        assertTrue(chunkCache.getChunkNowCalls.get() >= 1);

        assertTrue(PredicateRuntimeBridge.predCanSeeSky(level, 29965, 88, 30022));

        assertEquals(0, level.blockEntityCalls.get());
        assertEquals(0, level.blockStateCalls.get());
        assertEquals(0, level.getChunkCalls.get());
    }

    @Test
    void fix2_readOnlyScoreboardObjectivesRejectWritesCleanlyWithoutThrowingButAllowReset() {
        MinecraftServer dummyServer = newStubServer();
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

        Entity marker = stubEntity(EntityType.MARKER);
        setField(marker, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000042");

        assertFalse(ScoreRuntimeOps.setEntityScoreChecked(level, marker, "ro_health", 10));
        assertDoesNotThrow(() -> ScoreRuntimeOps.setEntityScore(level, marker, "ro_health", 10));
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, marker, "ro_health"));

        assertFalse(ScoreRuntimeOps.setNamedScoreChecked(level, "#player", "ro_health", 10));
        assertDoesNotThrow(() -> ScoreRuntimeOps.setNamedScore(level, "#player", "ro_health", 10));
        assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#player", "ro_health"));

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.lastSuccess = true;
        state.lastResult = 99;
        ScoreSlot roSelfSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.SelfEntity(), "ro_health", false);
        ScoreRuntimeOps.scoreOpComplex(state, level, marker, 0, 0, 0, roSelfSlot,
                ScoreArithKind.SET.ordinal(), Expr.Const.ofInt(5), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        state.lastSuccess = true;
        state.lastResult = 99;
        ScoreRuntimeOps.scoreOpComplex(state, level, marker, 0, 0, 0, roSelfSlot,
                ScoreArithKind.ADD.ordinal(), Expr.Const.ofInt(3), null, List.of());
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        assertDoesNotThrow(() -> NbtRuntimeOps.commitStoreSink(
                level, marker, 0, 0, 0, new StateLoc.Score(roSelfSlot), NumericType.INT, 1.0, 7));

        sb.getOrCreatePlayerScore(marker, roObj, true).set(7);
        assertTrue(ScoreRuntimeOps.hasEntityScore(level, marker, "ro_health"));
        assertEquals(1, ScoreRuntimeOps.resetEntityScore(level, marker, "ro_health"));
        assertFalse(ScoreRuntimeOps.hasEntityScore(level, marker, "ro_health"));

        assertTrue(ScoreRuntimeOps.setEntityScoreChecked(level, marker, "rw_dummy", 42));
        assertEquals(42, ScoreRuntimeOps.getEntityScore(level, marker, "rw_dummy"));
        assertTrue(ScoreRuntimeOps.setNamedScoreChecked(level, "#player", "rw_dummy", 99));
        assertEquals(99, ScoreRuntimeOps.getNamedScore(level, "#player", "rw_dummy"));
    }

    @Test
    void fix3_macroPreCheckRejectsMissingParamsWithoutInvokingInstantiate() {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        var fnId = McIds.fromNamespaceAndPath("demo", "strict_macro");
        AtomicInteger instantiateCalls = new AtomicInteger();

        net.minecraft.commands.functions.MacroFunction<CommandSourceStack> macroFn =
                new net.minecraft.commands.functions.MacroFunction<>(fnId, List.of(), List.of("id", "target")) {
                    //? if >=1.20.5 {
                    @Override
                    public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                            CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
                    ) {
                        instantiateCalls.incrementAndGet();
                        throw new AssertionError("instantiate() must NOT be called when required params are missing!");
                    }
                    //? } else {
                    //@Override
                    //public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    //        CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher,
                    //        CommandSourceStack source
                    //) {
                    //    instantiateCalls.incrementAndGet();
                    //    throw new AssertionError("instantiate() must NOT be called when required params are missing!");
                    //}
                    //? }
                };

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

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.lastSuccess = true;
        state.lastResult = 77;
        mgr.runVanillaSubFunction(ResourceId.parse("demo:strict_macro"),
                state, null, null, 0, 0, 0, 0f, 0f, 0, onlyId);
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);
        assertEquals(0, instantiateCalls.get());
    }

    private static class RegistryStubServer extends DedicatedServer {
        RegistryStubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        //? if >=1.20.5 {
        @Override
        public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(net.minecraft.core.RegistryAccess.EMPTY);
        }
        //? } else {
        //@Override
        //public net.minecraft.world.level.storage.loot.LootDataManager getLootData() {
        //    return new net.minecraft.world.level.storage.loot.LootDataManager();
        //}
        //? }
    }

    @Test
    void fix4_serverScopedPredicateCachesHitInvalidateOnReloadAndKeepSlotsPure() {
        MinecraftServer srv = alloc(RegistryStubServer.class);
        serversToClean.add(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        level.stubServer = srv;
        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;

        // 1. Missing/unparseable inline leaf -> cached as Optional.empty() in server-scoped LRU (slot stays pure!)
        PredicateCacheSlot badSlot = new PredicateCacheSlot("{\"condition\":\"nonexistent:missing_pred\"}");
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) badSlot));
        assertNull(badSlot.runtimeCache, "ADR-7: PredicateCacheSlot AST node must remain unmutated");
        assertEquals(1, mgr.caches().predInlineConds.size());

        // 2. Valid inline condition (WeatherCheck raining=true) -> cached cleanly in ServerRuntimeCaches
        PredicateCacheSlot rainSlot = new PredicateCacheSlot("{\"condition\":\"minecraft:weather_check\",\"raining\":true}");
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(state, level, null, 0, 64, 0, (Object) rainSlot));
        assertEquals(2, mgr.caches().predInlineConds.size());
        var cachedOpt = mgr.caches().predInlineConds.get(rainSlot.predicateKey());
        assertNotNull(cachedOpt);
        assertTrue(cachedOpt.isPresent());

        // 3. clearPredicateCaches() evicts server-scoped cache
        mgr.caches().clearPredicateCaches();
        assertEquals(0, mgr.caches().predInlineConds.size());

        // 4. SelectorPredicateFilter preserves value equality while caching server+epoch-stamped entry
        PredicateRuntimeBridge.SelectorPredicateFilter f1 = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:test");
        PredicateRuntimeBridge.SelectorPredicateFilter f2 = PredicateRuntimeBridge.tryParseSelectorPredicate("demo:test");
        assertNotNull(f1);
        assertEquals(f1, f2);
        assertEquals(f1.hashCode(), f2.hashCode());
        f1.cachedEpoch = 99L;
        f1.cachedEntry = new Object();
        assertEquals(f1, f2);
    }

    @Test
    void codexFixes_p0AndP1AndMacroTemplateHotPath() {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        level.stubServer = dummyServer;

        JitExecState state = mgr.borrowState(null, null);
        state.cachedCss = new Object();
        state.cachedCssLevel = level;
        state.cachedCssExec = new Object();
        state.cachedCssCustomName = net.minecraft.network.chat.Component.literal("Custom");
        mgr.releaseState(state, null);
        assertNull(state.cachedCss);
        assertNull(state.cachedCssLevel);
        assertNull(state.cachedCssExec);
        assertNull(state.cachedCssCustomName);

        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("advancement grant @s only demo:foo"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("function demo:bar"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("execute run say hi"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("give @s minecraft:stone"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("damage @s 1"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("tp @s 0 64 0"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("mymod:custom_cmd arg"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("particle minecraft:flame ~ ~ ~ 0 0 0 0 1"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("playsound minecraft:entity.experience_orb.pickup master @s"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("scoreboard players set #a obj 1"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("data modify storage demo:s x set value 1"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("team join red @s"));

        ServerScoreboard sb = new ServerScoreboard(dummyServer) {
            @Override public void onPlayerRemoved(net.minecraft.world.scores.ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(net.minecraft.world.scores.ScoreHolder holder, Objective obj) {}
        };
        sb.addObjective("ro_hp", ObjectiveCriteria.HEALTH, net.minecraft.network.chat.Component.literal("HP"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        sb.addObjective("rw_tmp", ObjectiveCriteria.DUMMY, net.minecraft.network.chat.Component.literal("Tmp"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        level.stubScoreboard = sb;
        assertFalse(ScoreRuntimeOps.isObjectiveWritable(level, "ro_hp"));
        assertFalse(ScoreRuntimeOps.isObjectiveWritable(level, "nonexistent"));
        assertTrue(ScoreRuntimeOps.isObjectiveWritable(level, "rw_tmp"));

        assertEquals(-1, BlockRuntimeOps.checkBlockItems(level, 29965, 88, 30022, "container.0", "minecraft:stone"));

        Entity deadExec = alloc(net.minecraft.world.entity.Marker.class);
        setField(deadExec, Entity.class, "removalReason", Entity.RemovalReason.KILLED);
        assertFalse(deadExec.isAlive());
        SelectorPlan selfPlan = SelectorPlan.parse("@s");
        assertTrue(SelectorRuntimeOps.hasAnyEntity(level, deadExec, 0, 64, 0, selfPlan));
        assertEquals(1, SelectorRuntimeOps.countEntities(level, deadExec, 0, 64, 0, selfPlan));
        assertSame(deadExec, SelectorRuntimeOps.selectSingleEntity(level, deadExec, 0, 64, 0, selfPlan));

        //? if <1.21.5 {
        //assertFalse(SelectorRuntimeOps.hasAnyEntity(level, deadExec, 0, 64, 0, SelectorPlan.parse("@s[team=]")));
        //? } else {
        setField(deadExec, Entity.class, "level", level);
        assertTrue(SelectorRuntimeOps.hasAnyEntity(level, deadExec, 0, 64, 0, SelectorPlan.parse("@s[team=]")));
        //? }

        //? if <1.21.2 {
        //net.minecraft.server.level.ServerPlayer dummyPlayer = alloc(net.minecraft.server.level.ServerPlayer.class);
        //assertTrue(PredicateRuntimeBridge.predPlayerInput(dummyPlayer, PredicateSpecs.INPUT_JUMP, PredicateSpecs.INPUT_JUMP));
        //assertFalse(PredicateRuntimeBridge.predPlayerInput(deadExec, PredicateSpecs.INPUT_JUMP, PredicateSpecs.INPUT_JUMP));
        //? }

        // Layer-1 parametric scoreboard ops replace the old 32-entry MacroSiteCache string parser
        JitExecState mState = new JitExecState();
        mState.reset(100, 100, false);
        mState.runtimeHost = mgr;
        ScoreSlot rwMacroSlot = new ScoreSlot(new ScoreHolder.MacroHolder("holder"), "rw_tmp", true);
        ScoreRuntimeOps.scoreOpComplex(
                mState, level, null, 0, 0, 0,
                rwMacroSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.MacroArg("val", ValueType.INT),
                new Object[]{"#m1", 42}, List.of("holder", "val"));
        assertTrue(mState.lastSuccess);
        assertEquals(42, mState.lastResult);
        assertEquals(42, ScoreRuntimeOps.getNamedScore(level, "#m1", "rw_tmp"));

        ScoreSlot dynObjSlot = ScoreSlot.dynamicObjective(new ScoreHolder.MacroHolder("holder"), "obj");
        ScoreRuntimeOps.scoreOpComplex(
                mState, level, null, 0, 0, 0,
                dynObjSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.Const(99, ValueType.INT),
                new Object[]{"#m2", "rw_tmp"}, List.of("holder", "obj"));
        assertTrue(mState.lastSuccess);
        assertEquals(99, mState.lastResult);
        assertEquals(99, ScoreRuntimeOps.getNamedScore(level, "#m2", "rw_tmp"));

        // Read-only criterion objective must still reject writes cleanly
        ScoreRuntimeOps.scoreOpComplex(
                mState, level, null, 0, 0, 0,
                dynObjSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.Const(10, ValueType.INT),
                new Object[]{"#m2", "ro_hp"}, List.of("holder", "obj"));
        assertFalse(mState.lastSuccess);
        assertEquals(0, mState.lastResult);
        assertFalse(ScoreRuntimeOps.hasNamedScore(level, "#m2", "ro_hp"));

        CompiledPath p1 = NbtRuntimeOps.parseCompiledPathCached(level, "arr[0].val");
        CompiledPath p2 = NbtRuntimeOps.parseCompiledPathCached(level, "arr[0].val");
        assertSame(p1, p2);
    }

    // =========================================================================
    // 19. 1.21.x Audit P0 & P1 Regression Tests
    // =========================================================================

    @Test
    void p0_2_drainWithWatermarkTerminatesCleanlyOnQuotaExhaustedAndOverflow() {
        TestExecutionContext ctx = new TestExecutionContext(2, 10);
        Frame outerFrame = new Frame(0, net.minecraft.commands.CommandResultCallback.EMPTY, () -> {});
        AtomicBoolean outerExecuted = new AtomicBoolean(false);
        CommandQueueEntry<CommandSourceStack> outerEntry = new CommandQueueEntry<>(
                outerFrame, (c, f) -> outerExecuted.set(true));
        ctx.mcfjit$getCommandQueue().addLast(outerEntry);

        JitExecState state = new JitExecState();
        state.reset(2, 10, false);

        AtomicInteger stepRuns = new AtomicInteger(0);
        EntryAction<CommandSourceStack> infiniteLoopingEntry = new EntryAction<>() {
            @Override
            public void execute(ExecutionContext<CommandSourceStack> c, Frame f) {
                int n = stepRuns.incrementAndGet();
                assertTrue(n <= 10, "drainWithWatermark MUST NOT loop infinitely when commandQuota <= 0!");
                TestExecutionContext tc = (TestExecutionContext) c;
                tc.mcfjit$setCommandQuota(tc.mcfjit$getCommandQuota() - 1);
                // Re-queue self unconditionally (simulating unbounded recursive Vanilla chain)
                c.queueNext(new CommandQueueEntry<>(f, this));
            }
        };

        CommandDispatchRuntimeOps.drainWithWatermark(ctx, ctx, state, (c, f) ->
                c.queueNext(new CommandQueueEntry<>(f, infiniteLoopingEntry)));

        assertEquals(2, stepRuns.get(), "Must execute exactly up to quota=2 and then stop immediately");
        assertEquals(0, state.remainingQuota);
        assertEquals(1, ctx.mcfjit$getCommandQueue().size(), "Outer watermark entry must remain intact");
        assertSame(outerEntry, ctx.mcfjit$getCommandQueue().peekFirst());
        assertTrue(ctx.mcfjit$getNewTopCommands().isEmpty(), "Pending newTop entries above watermark must be cleared");
        assertFalse(outerExecuted.get());

        // Starting with quota == 0 must terminate immediately without running a single entry
        JitExecState zeroQuotaState = new JitExecState();
        zeroQuotaState.reset(0, 10, false);
        AtomicInteger zeroRuns = new AtomicInteger(0);
        CommandDispatchRuntimeOps.drainWithWatermark(ctx, ctx, zeroQuotaState, (c, f) ->
                c.queueNext(new CommandQueueEntry<>(f, (ec, fr) -> zeroRuns.incrementAndGet())));
        assertEquals(0, zeroRuns.get(), "quota == 0 must discard step entries and run 0 commands");
        assertEquals(1, ctx.mcfjit$getCommandQueue().size());
        assertSame(outerEntry, ctx.mcfjit$getCommandQueue().peekFirst());

        // Overflow flag must also discard entries back down to watermark and terminate cleanly
        ctx.overflow = true;
        JitExecState okState = new JitExecState();
        okState.reset(10, 10, false);
        AtomicInteger overflowRuns = new AtomicInteger(0);
        CommandDispatchRuntimeOps.drainWithWatermark(ctx, ctx, okState, (c, f) ->
                c.queueNext(new CommandQueueEntry<>(f, (ec, fr) -> overflowRuns.incrementAndGet())));
        assertEquals(0, overflowRuns.get());
        assertEquals(1, ctx.mcfjit$getCommandQueue().size());
        assertSame(outerEntry, ctx.mcfjit$getCommandQueue().peekFirst());
    }

    @Test
    void p0_3_idleOwnedExecutionContextNotMountedAndDrainsResidualEntriesOnClose() {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        assertNull(ServerJitManager.currentVanillaExecutionContext(), "Precondition: no mounted context");

        JitExecState state = mgr.borrowState(null, null);
        state.remainingQuota = 50;
        TestExecutionContext owned = new TestExecutionContext(50, 10);
        mgr.attachOwnedSharedContext(state, owned);

        // Ownership attachment MUST NOT leave CURRENT_EXECUTION_CONTEXT mounted while JIT bytecode runs!
        assertNull(ServerJitManager.currentVanillaExecutionContext(),
                "Owned ExecutionContext MUST NOT stay mounted between active drain loops");

        AtomicReference<ExecutionContext<?>> observedDuringStep = new AtomicReference<>();
        CommandDispatchRuntimeOps.runOnSharedExecutionContext(null, state, (ctx, frame) ->
                ctx.queueNext(new CommandQueueEntry<>(frame, (ec, fr) -> {
                    observedDuringStep.set(ServerJitManager.currentVanillaExecutionContext());
                    ((TestExecutionContext) ec).mcfjit$setCommandQuota(
                            ((TestExecutionContext) ec).mcfjit$getCommandQuota() - 1);
                })));

        assertSame(owned, observedDuringStep.get(),
                "CURRENT_EXECUTION_CONTEXT must be mounted during active watermark drain");
        assertNull(ServerJitManager.currentVanillaExecutionContext(),
                "CURRENT_EXECUTION_CONTEXT MUST be unmounted immediately upon returning to JIT bytecode");
        assertEquals(49, state.remainingQuota);

        // Simulate a residual queued entry (e.g. advancement reward) remaining on owned context before releaseState
        AtomicBoolean residualRanBeforeClose = new AtomicBoolean(false);
        AtomicReference<ExecutionContext<?>> observedDuringResidual = new AtomicReference<>();
        Frame residualFrame = new Frame(1, net.minecraft.commands.CommandResultCallback.EMPTY, () -> {});
        owned.queueNext(new CommandQueueEntry<>(residualFrame, (ec, fr) -> {
            assertFalse(owned.closed, "Residual entry MUST drain BEFORE ExecutionContext.close()");
            observedDuringResidual.set(ServerJitManager.currentVanillaExecutionContext());
            ((TestExecutionContext) ec).mcfjit$setCommandQuota(
                    ((TestExecutionContext) ec).mcfjit$getCommandQuota() - 1);
            residualRanBeforeClose.set(true);
        }));

        mgr.releaseState(state, null);

        assertTrue(residualRanBeforeClose.get(), "releaseState MUST drain residual queued entries before closing");
        assertSame(owned, observedDuringResidual.get());
        assertEquals(48, owned.mcfjit$getCommandQuota(), "Residual drain must sync quota accurately");
        assertTrue(owned.closed, "releaseState MUST close owned ExecutionContext after draining");
        assertNull(ServerJitManager.currentVanillaExecutionContext(),
                "CURRENT_EXECUTION_CONTEXT must remain clean after releaseState");
    }

    @Test
    void p0_4_callDepthCapAndIncrementOnTryInvokeFromRuntimeAndBorrowState() throws Throwable {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        // 1. borrowState increments callDepth for nested frames
        JitExecState d0 = mgr.borrowState(null, null);
        assertEquals(0, d0.callDepth);
        JitExecState d1 = mgr.borrowState(null, null);
        assertEquals(1, d1.callDepth);
        JitExecState d2 = mgr.borrowState(null, null);
        assertEquals(2, d2.callDepth);
        mgr.releaseState(d2, null);
        mgr.releaseState(d1, null);
        mgr.releaseState(d0, null);

        // 2. tryInvokeFromRuntime increments callDepth around invocation, restores in finally, and caps at safeStackDepth
        ResourceId fnId = ResourceId.parse("demo:depth_check");
        AtomicInteger observedDepth = new AtomicInteger(-1);
        AtomicInteger calls = new AtomicInteger(0);
        MethodHandle depthBody = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "recordCallDepthBody",
                MethodType.methodType(void.class, AtomicInteger.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class)
        ).bindTo(calls).bindTo(observedDepth);
        installCompiledSlot(mgr, fnId, false, List.of(), depthBody);

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);
        st.safeStackDepth = 6;
        st.callDepth = 3;

        assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryInvokeFromRuntime(
                fnId, st, null, null, 0, 0, 0, 0f, 0f, 0,
                null, null, null, false, false));
        assertEquals(1, calls.get());
        assertEquals(4, observedDepth.get(), "tryInvokeFromRuntime MUST increment state.callDepth during execution");
        assertEquals(3, st.callDepth, "tryInvokeFromRuntime MUST restore state.callDepth in finally");

        // At safeStackDepth cap -> must fail closed to PRE_EXEC_FALLBACK without invoking body
        st.callDepth = 6;
        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, mgr.tryInvokeFromRuntime(
                fnId, st, null, null, 0, 0, 0, 0f, 0f, 0,
                null, null, null, false, false));
        assertEquals(1, calls.get(), "Must NOT invoke compiled slot once callDepth >= safeStackDepth");
        assertEquals(6, st.callDepth);

        // Exception unwind must ALSO restore callDepth cleanly
        ResourceId failId = ResourceId.parse("demo:depth_throw");
        AtomicInteger failCalls = new AtomicInteger(0);
        MethodHandle failBody = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "plainFailingBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class)
        ).bindTo(failCalls);
        installCompiledSlot(mgr, failId, false, List.of(), failBody);
        st.callDepth = 2;
        assertEquals(ExecOutcome.MID_EXEC_FAILED, mgr.tryInvokeFromRuntime(
                failId, st, null, null, 0, 0, 0, 0f, 0f, 0,
                null, null, null, false, false));
        assertEquals(2, st.callDepth, "callDepth MUST restore even on mid-execution exception");
    }

    @SuppressWarnings("unused")
    private static void recordCallDepthBody(
            AtomicInteger calls, AtomicInteger observedDepth,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags
    ) {
        calls.incrementAndGet();
        observedDepth.set(state.callDepth);
    }

    @Test
    void p0_5_argUnpackerUsesAccessorsAndFailsClosedOnBlockInputNbtAcross121x() throws Exception {
        // Verify all 5 @Accessor Mixin interfaces are present and compile against MC 1.21.x targets
        assertTrue(AccessorBlockInput.class.isInterface());
        assertTrue(AccessorScoreHolderSelectorResult.class.isInterface());
        assertTrue(AccessorWorldCoordinates.class.isInterface());
        assertTrue(AccessorWorldCoordinate.class.isInterface());
        assertTrue(AccessorLocalCoordinates.class.isInterface());

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();

        // 1. BlockInput without NBT -> unpacks cleanly
        BlockInput stoneInput = new BlockInput(Blocks.STONE.defaultBlockState(), Set.of(), null);
        BlockMatcher stoneMatcher = unpacker.unpackBlockMatcher(stoneInput);
        assertNotNull(stoneMatcher);
        assertEquals(ResourceId.parse("minecraft:stone"), stoneMatcher.blockId());
        assertFalse(stoneMatcher.isTag());

        // 2. BlockInput WITH NBT -> MUST fail closed (return null)
        CompoundTag chestNbt = new CompoundTag();
        chestNbt.putString("CustomName", "\"Secret\"");
        BlockInput chestWithNbt = new BlockInput(Blocks.CHEST.defaultBlockState(), Set.of(), chestNbt);
        assertNull(unpacker.unpackBlockMatcher(chestWithNbt),
                "BlockInput carrying block-entity NBT MUST fail closed");

        // 3. Simulated Intermediary fallback without Mixin & without Mojmap Field -> MUST FAIL CLOSED (never drop NBT!)
        assertNull(Mc121ArgUnpacker.unpackBlockInput(stoneInput, null),
                "When neither AccessorBlockInput nor tag Field is readable, BlockInput MUST fail CLOSED");

        // 4. ScoreHolderArgument.SelectorResult unpacking (direct & rawSlice fallback)
        ScoreHolderArgument.Result selfRes = ScoreHolderArgument.scoreHolders().parse(new StringReader("@s"));
        assertInstanceOf(ScoreHolderArgument.SelectorResult.class, selfRes);
        assertEquals(com.mcfjit.ir.model.ScoreHolder.SELF, unpacker.unpackScoreHolders(selfRes));

        ScoreHolderArgument.Result taggedRes = ScoreHolderArgument.scoreHolders().parse(new StringReader("@e[tag=boss]"));
        assertInstanceOf(ScoreHolderArgument.SelectorResult.class, taggedRes);
        IdentityHashMap<Object, String> slices = new IdentityHashMap<>();
        slices.put(taggedRes, "@e[tag=boss]");
        com.mcfjit.ir.model.ScoreHolder unpackedTagged = unpacker.withSliceIndex(slices).unpackScoreHolders(taggedRes);
        com.mcfjit.ir.model.ScoreHolder.Selected selected =
                assertInstanceOf(com.mcfjit.ir.model.ScoreHolder.Selected.class, unpackedTagged);
        assertEquals(SelectorPlan.parse("@e[tag=boss]"), selected.selector());

        // 5. WorldCoordinates & Rotation unpacking
        Coordinates parsedWorld = Vec3Argument.vec3().parse(new StringReader("~1 64 ~-2.5"));
        assertInstanceOf(WorldCoordinates.class, parsedWorld);
        CoordExpr worldCoord = unpacker.unpackCoordinates(parsedWorld);
        assertNotNull(worldCoord);
        assertEquals(CoordExpr.CoordComponent.relative(1.0), worldCoord.x());
        assertEquals(CoordExpr.CoordComponent.absolute(64.0), worldCoord.y());
        assertEquals(CoordExpr.CoordComponent.relative(-2.5), worldCoord.z());

        Coordinates parsedRot = RotationArgument.rotation().parse(new StringReader("~90 -45"));
        RotExpr rot = unpacker.unpackRotation(parsedRot);
        assertNotNull(rot);
        assertEquals(90.0f, rot.yaw().value(), 1e-4f);
        assertTrue(rot.yaw().relative());
        assertEquals(-45.0f, rot.pitch().value(), 1e-4f);
        assertFalse(rot.pitch().relative());

        // 6. LocalCoordinates unpacking
        Coordinates parsedLocal = Vec3Argument.vec3().parse(new StringReader("^1 ^2 ^-3"));
        assertInstanceOf(LocalCoordinates.class, parsedLocal);
        CoordExpr localCoord = unpacker.unpackCoordinates(parsedLocal);
        assertNotNull(localCoord);
        assertEquals(CoordExpr.CoordComponent.local(1.0), localCoord.x());
        assertEquals(CoordExpr.CoordComponent.local(2.0), localCoord.y());
        assertEquals(CoordExpr.CoordComponent.local(-3.0), localCoord.z());
    }

    @Test
    void p0_9_wildcardScoreHolderAndMultiTargetScoreSum() {
        ServerScoreboard sb = new ServerScoreboard(null);
        Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        net.minecraft.world.scores.ScoreHolder hA = net.minecraft.world.scores.ScoreHolder.forNameOnly("#a");
        net.minecraft.world.scores.ScoreHolder hB = net.minecraft.world.scores.ScoreHolder.forNameOnly("#b");
        net.minecraft.world.scores.ScoreHolder hC = net.minecraft.world.scores.ScoreHolder.forNameOnly("#c");
        sb.getOrCreatePlayerScore(hA, pts).set(10);
        sb.getOrCreatePlayerScore(hB, pts).set(20);
        sb.getOrCreatePlayerScore(hC, pts).set(5);

        Entity e1 = stubEntity(EntityType.MARKER, "team1");
        Entity e2 = stubEntity(EntityType.MARKER, "team1");
        setField(e1, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000101");
        setField(e2, Entity.class, "stringUUID", "00000000-0000-0000-0000-000000000102");

        ServerLevelWithEntities level = alloc(ServerLevelWithEntities.class);
        level.scoreboard = sb;
        level.entities = List.of(e1, e2);

        // 1. Wildcard `*` resolves to all tracked players
        List<net.minecraft.world.scores.ScoreHolder> resolved = ScoreRuntimeOps.resolveScoreHolders(
                new com.mcfjit.ir.model.ScoreHolder.Named("*"), level, null, 0, 0, 0, null, List.of());
        assertEquals(3, resolved.size());

        JitExecState state = new JitExecState();
        ScoreSlot wildcardSlot = new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("*"), "pts", false);

        // ADD 5: (10+5) + (20+5) + (5+5) = 15 + 25 + 10 = 50
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                wildcardSlot, ScoreArithKind.ADD.ordinal(), Expr.Const.ofInt(5), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(50, state.lastResult, "ADD across `*` must return Vanilla sum across all targets");
        assertEquals(15, sb.getPlayerScoreInfo(hA, pts).value());
        assertEquals(25, sb.getPlayerScoreInfo(hB, pts).value());
        assertEquals(10, sb.getPlayerScoreInfo(hC, pts).value());

        // SUB 3: (15-3) + (25-3) + (10-3) = 12 + 22 + 7 = 41
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                wildcardSlot, ScoreArithKind.SUB.ordinal(), Expr.Const.ofInt(3), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(41, state.lastResult, "SUB across `*` must return Vanilla sum across all targets");

        // SET 4: 4 * 3 = 12
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                wildcardSlot, ScoreArithKind.SET.ordinal(), Expr.Const.ofInt(4), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(12, state.lastResult, "SET across `*` must return Vanilla sum (value * targetCount)");

        // 2. Multi-entity selector sum parity for SET / ADD / SUB
        ScoreSlot multiEntSlot = new ScoreSlot(
                new com.mcfjit.ir.model.ScoreHolder.Selected(SelectorPlan.parse("@e[tag=team1,distance=..10]")),
                "pts", false);
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                multiEntSlot, ScoreArithKind.SET.ordinal(), Expr.Const.ofInt(7), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(14, state.lastResult);

        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                multiEntSlot, ScoreArithKind.ADD.ordinal(), Expr.Const.ofInt(3), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(20, state.lastResult);

        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                multiEntSlot, ScoreArithKind.SUB.ordinal(), Expr.Const.ofInt(4), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(12, state.lastResult);
    }

    @Test
    void p0_12_reentrantPredicateFastPathPreservesOuterTlState() throws Throwable {
        MinecraftServer srvA = newStubServer();
        MinecraftServer srvB = newStubServer();
        ServerJitManager mgrA = ServerJitManager.getOrCreate(srvA);
        ServerJitManager mgrB = ServerJitManager.getOrCreate(srvB);

        UnloadedGuardServerLevel level = alloc(UnloadedGuardServerLevel.class);
        level.stubServer = srvA;

        LootParams paramsA = alloc(LootParams.class);
        setField(paramsA, LootParams.class, "level", level);
        LootContext outerCtx = alloc(LootContext.class);
        setField(outerCtx, LootContext.class, "params", paramsA);

        LootParams paramsB = alloc(LootParams.class);
        setField(paramsB, LootParams.class, "level", level);
        LootContext innerCtx = alloc(LootContext.class);
        setField(innerCtx, LootContext.class, "params", paramsB);

        LootItemCondition outerCond = new WeatherCheck(Optional.of(true), Optional.empty());
        LootItemCondition innerCond = new WeatherCheck(Optional.of(false), Optional.empty());

        AtomicReference<JitExecState> capturedState = new AtomicReference<>();
        AtomicReference<Object> innerObservedCtx = new AtomicReference<>();
        AtomicReference<Object> innerObservedHost = new AtomicReference<>();
        AtomicReference<Object> outerAfterInnerCtx = new AtomicReference<>();
        AtomicReference<Object> outerAfterInnerHost = new AtomicReference<>();

        MethodHandle innerMh = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "innerPredBody",
                MethodType.methodType(boolean.class, AtomicReference.class, AtomicReference.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class)
        ).bindTo(innerObservedCtx).bindTo(innerObservedHost);

        MethodHandle outerMh = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "outerPredBody",
                MethodType.methodType(boolean.class,
                        McfJitPredicateFastPathProvider.class, LootItemCondition.class, LootContext.class,
                        AtomicReference.class, AtomicReference.class, AtomicReference.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class)
        ).bindTo(mgrB.predicateFastPath()).bindTo(innerCond).bindTo(innerCtx)
                .bindTo(capturedState).bindTo(outerAfterInnerCtx).bindTo(outerAfterInnerHost);

        mgrB.predicateFastPath().installCompiledForTest(innerCond, fakeLoadedClass(innerMh));
        mgrA.predicateFastPath().installCompiledForTest(outerCond, fakeLoadedClass(outerMh));

        Boolean result = mgrA.predicateFastPath().tryEvaluate(outerCond, outerCtx);
        assertEquals(Boolean.TRUE, result);
        assertSame(innerCtx, innerObservedCtx.get(), "Inner predicate must see inner LootContext");
        assertSame(mgrB, innerObservedHost.get(), "Inner predicate must see inner runtimeHost");
        assertSame(outerCtx, outerAfterInnerCtx.get(),
                "Outer predicate MUST retain its LootContext after re-entrant inner evaluation!");
        assertSame(mgrA, outerAfterInnerHost.get(),
                "Outer predicate MUST retain its runtimeHost after re-entrant inner evaluation!");

        // After outermost invocation returns, execState MUST be scrubbed cleanly
        assertNotNull(capturedState.get());
        assertNull(capturedState.get().lootContext, "Outermost exit MUST scrub TL_STATE.lootContext");
        assertNull(capturedState.get().runtimeHost, "Outermost exit MUST scrub TL_STATE.runtimeHost");
    }

    @SuppressWarnings("unused")
    private static boolean innerPredBody(
            AtomicReference<Object> obsCtx, AtomicReference<Object> obsHost,
            JitExecState state, ServerLevel level, Entity entity,
            double x, double y, double z
    ) {
        obsCtx.set(state.lootContext);
        obsHost.set(state.runtimeHost);
        return true;
    }

    @SuppressWarnings("unused")
    private static boolean outerPredBody(
            McfJitPredicateFastPathProvider innerProvider, LootItemCondition innerCond, LootContext innerCtx,
            AtomicReference<JitExecState> capturedState,
            AtomicReference<Object> afterCtx, AtomicReference<Object> afterHost,
            JitExecState state, ServerLevel level, Entity entity,
            double x, double y, double z
    ) {
        capturedState.set(state);
        Boolean innerRes = innerProvider.tryEvaluate(innerCond, innerCtx);
        afterCtx.set(state.lootContext);
        afterHost.set(state.runtimeHost);
        return Boolean.TRUE.equals(innerRes);
    }

    @Test
    void p1_2_byRuntimeFastLookupResolvesManagerAndCachesFromTieredRuntime() {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        JitExecState state = new JitExecState();
        // TieredCallSiteRuntime.tryExecute overwrites state.runtimeHost with itself!
        state.runtimeHost = mgr.runtime();

        assertSame(mgr, ServerJitManager.resolve(state, null),
                "ServerJitManager.resolve MUST resolve O(1) via BY_RUNTIME when runtimeHost is TieredCallSiteRuntime");
        assertSame(mgr.caches(), ServerRuntimeCaches.forState(state, null),
                "ServerRuntimeCaches.forState MUST resolve O(1) via BY_RUNTIME when runtimeHost is TieredCallSiteRuntime");

        // On close/shutdown, BY_RUNTIME entry MUST be removed cleanly (zero leak!)
        ServerJitManager.shutdown(dummyServer);
        assertNull(ServerJitManager.resolve(state, null),
                "Closed ServerJitManager MUST be evicted from BY_RUNTIME");
        assertSame(ServerRuntimeCaches.HEADLESS_FALLBACK, ServerRuntimeCaches.forState(state, null));
    }

    @Test
    void p1_4_topLevelEntryQuotaDeductsOneAndRestoresOnPreExecFallback() throws Throwable {
        MinecraftServer dummyServer = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        CommandSourceStack source = new CommandSourceStack(
                CommandSource.NULL,
                Vec3.ZERO,
                Vec2.ZERO,
                null,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.OWNER,
                //? } else {
                //4,
                //? }
                "TestSender",
                Component.literal("TestSender"),
                dummyServer,
                null
        );

        ResourceId fnId = ResourceId.parse("demo:entry_quota_fn");
        AtomicInteger observedQuota = new AtomicInteger(-1);
        MethodHandle body = MethodHandles.lookup().findStatic(
                FabricAuditFixesRegressionTest.class, "captureQuotaBody",
                MethodType.methodType(void.class, AtomicInteger.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class)
        ).bindTo(observedQuota);
        installCompiledSlot(mgr, fnId, false, List.of(), body);

        CommandFunction<CommandSourceStack> stubFn = stubCommandFunction(McIds.tryParse("demo:entry_quota_fn"));
        TestExecutionContext mounted = new TestExecutionContext(100, 100);
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl =
                CommandDispatchRuntimeOps.getCurrentExecutionContextThreadLocal();
        assertNotNull(tl);
        ExecutionContext<CommandSourceStack> prev = tl.get();
        tl.set(mounted);
        try {
            ExecOutcome outcome = mgr.tryExecuteEntry(stubFn, source, null, null);
            assertEquals(ExecOutcome.EXECUTED_OK, outcome);
            assertEquals(99, observedQuota.get(),
                    "tryExecuteEntry MUST deduct 1 entry quota matching Vanilla CallFunction.execute");
            assertEquals(99, mounted.mcfjit$getCommandQuota());

            // PRE_EXEC_FALLBACK (cold/missing function) MUST NOT lose entry quota!
            CommandFunction<CommandSourceStack> missingFn = stubCommandFunction(McIds.tryParse("demo:missing_entry"));
            ExecOutcome fallback = mgr.tryExecuteEntry(missingFn, source, null, null);
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, fallback);
            assertEquals(99, mounted.mcfjit$getCommandQuota(),
                    "PRE_EXEC_FALLBACK must restore entry quota so Vanilla charges it once");
        } finally {
            tl.set(prev);
        }
    }

    @SuppressWarnings("unused")
    private static void captureQuotaBody(
            AtomicInteger observedQuota,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags
    ) {
        observedQuota.set(state.remainingQuota);
    }
}
