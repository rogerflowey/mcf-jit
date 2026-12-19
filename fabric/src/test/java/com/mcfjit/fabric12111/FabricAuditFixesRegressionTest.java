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
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.PathfinderMob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
//? if >=1.21.11 {
import net.minecraft.world.entity.monster.zombie.Zombie;
//? } else {
//import net.minecraft.world.entity.monster.Zombie;
//? }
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
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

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

    @SuppressWarnings("unchecked")
    private static TieredCallSiteRuntime.FunctionSlot installCompiledSlot(
            ServerJitManager mgr,
            ResourceId fnId,
            boolean isMacro,
            List<MacroParamSchema> params,
            MethodHandle body
    ) {
        TieredCallSiteRuntime<ServerLevel, Entity> rt = mgr.runtime();
        if (isMacro) {
            rt.resolveMacroCallSite(fnId);
            mgr.registerMacroParams(fnId, params);
        } else {
            rt.resolveDirectCallSite(fnId);
        }
        Map<ResourceId, TieredCallSiteRuntime.FunctionSlot> map =
                (Map<ResourceId, TieredCallSiteRuntime.FunctionSlot>) getField(
                        rt, TieredCallSiteRuntime.class, isMacro ? "macroSlots" : "plainSlots");
        TieredCallSiteRuntime.FunctionSlot slot = map.get(fnId);
        assertNotNull(slot);
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "loadedClass", fakeLoadedClass(body));
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "macroParams", params != null ? params : List.of());
        slot.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);
        slot.callSite.setTarget(body);
        return slot;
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
                        float.class, float.class, int.class, String.class, Object[].class)
        ).bindTo(calls);

        installCompiledSlot(mgr, fnId, true, params, body);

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
        assertEquals(Boolean.FALSE, ((Expr.Const) giveOp.args().get(1)).value());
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
        state.cachedChunkSection = sentinel;
        state.cachedSecX = 3;
        state.cachedSecY = 4;
        state.cachedSecZ = 5;
        CommandDispatchRuntimeOps.invokeAnnotatedCommand(state, null, "", false);
        assertSame(sentinel, state.cachedChunkSection);
        assertEquals(3, state.cachedSecX);
        assertFalse(state.lastSuccess);
    }

    // =========================================================================
    // 3. P0 #2 — Fast selector worldLimited parity, empty tag=, multi type=!
    // =========================================================================

    @Test
    void fastSelectorMatchesVanillaWorldLimitedEmptyTagAndMultiNegatedTypes() throws Exception {
        String[] selectors = {
                "@a", "@p", "@r", "@e", "@n", "@e[tag=foo]",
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
        state.cachedChunkSection = new Object();
        state.cachedChunkLevel = new Object();
        state.cachedSecX = 11;
        state.cachedSecY = 4;
        state.cachedSecZ = -7;
        CommandDispatchRuntimeOps.invokeAnnotatedCommand(state, null, "", true);
        assertNull(state.cachedChunkSection);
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
                        float.class, float.class, int.class, String.class)
        ).bindTo(sideEffects);

        TieredCallSiteRuntime.FunctionSlot slot = installCompiledSlot(mgr, fnId, false, List.of(), failingHandle);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);

        ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld",
                null, null, null, false, false);

        assertEquals(ExecOutcome.MID_EXEC_FAILED, outcome);
        assertEquals(1, sideEffects.get());
        assertEquals(TieredCallSiteRuntime.Tier.FAILED_FALLBACK, slot.tier());
        assertNull(slot.loadedClass());
        assertNotSame(failingHandle, slot.callSite.getTarget());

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

    static final class TestExecutionContext extends ExecutionContext<CommandSourceStack>
            implements AccessorExecutionContext {
        private int quota;
        private int depth;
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
        @Override public boolean mcfjit$isQueueOverflow() { return false; }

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
        outer.cachedChunkSection = new Object();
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
        assertNull(outer.cachedChunkSection, "ADR-2/3: nested releaseState MUST invalidate parent block cache");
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
                        float.class, float.class, int.class, String.class, Object[].class)
        ).bindTo(invoked);
        installCompiledSlot(mgr, fnId, true, macroFn.params(), mh);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        assertEquals(
                ExecOutcome.PRE_EXEC_FALLBACK,
                mgr.tryInvokeFromRuntime(fnId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld",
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
                        float.class, float.class, int.class, String.class)
        );
        MethodHandle mhA = MethodHandles.insertArguments(baseRet, 0, runsA, 0);
        MethodHandle mhB = MethodHandles.insertArguments(baseRet, 0, runsB, 7);

        installCompiledSlot(mgr, idA, false, List.of(), mhA);
        installCompiledSlot(mgr, idB, false, List.of(), mhB);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        boolean predRes = mgr.evalFunctionPredicate(
                new Callee.Tag(tagId), state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld");
        assertFalse(predRes);
        assertEquals(1, runsA.get());
        assertEquals(0, runsB.get());

        runsA.set(0);
        runsB.set(0);
        state.reset(1000, 1000, false);
        mgr.invokeTagWithMacroArgs(tagId, state, null, null, 0, 0, 0, 0, 0, 0, "minecraft:overworld", new CompoundTag());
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
            double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim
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

            @Override
            public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
            ) {
                throw new UnsupportedOperationException();
            }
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
                new PredicateLowerer.BlockSetSpec(List.of(""), List.of(), Map.of()));
        assertFalse(emptySentinel.matchAnyBlock());
        assertTrue(emptySentinel.blocks().isEmpty());
        assertTrue(emptySentinel.tags().isEmpty());

        var unknownBlock = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateLowerer.BlockSetSpec(List.of("minecraft:does_not_exist_12345"), List.of(), Map.of()));
        assertFalse(unknownBlock.matchAnyBlock());
        assertTrue(unknownBlock.blocks().isEmpty());

        var stateOnlyWildcard = PredicateRuntimeBridge.resolveBlockSet(
                new PredicateLowerer.BlockSetSpec(List.of(), List.of(), Map.of("lit", "true")));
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
            @Override
            public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                    CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
            ) throws net.minecraft.commands.FunctionInstantiationException {
                throw new net.minecraft.commands.FunctionInstantiationException(
                        net.minecraft.network.chat.Component.literal("Missing argument uuid"));
            }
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
                state, dummyLevel, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld",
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
                    @Override
                    public net.minecraft.commands.functions.InstantiatedFunction<CommandSourceStack> instantiate(
                            CompoundTag args, com.mojang.brigadier.CommandDispatcher<CommandSourceStack> dispatcher
                    ) {
                        instantiateCalls.incrementAndGet();
                        throw new AssertionError("instantiate() must NOT be called when required params are missing!");
                    }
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
                state, null, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld", onlyId);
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

        @Override
        public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(net.minecraft.core.RegistryAccess.EMPTY);
        }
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
        state.cachedCssDim = "minecraft:overworld";
        state.cachedCssCustomName = net.minecraft.network.chat.Component.literal("Custom");
        mgr.releaseState(state, null);
        assertNull(state.cachedCss);
        assertNull(state.cachedCssLevel);
        assertNull(state.cachedCssExec);
        assertNull(state.cachedCssDim);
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
        //assertTrue(PredicateRuntimeBridge.predPlayerInput(dummyPlayer, com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP, com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP));
        //assertFalse(PredicateRuntimeBridge.predPlayerInput(deadExec, com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP, com.mcfjit.ir.parser.PredicateLowerer.INPUT_JUMP));
        //? }

        MacroTemplateSlot scoreSlot = new MacroTemplateSlot(
                "scoreboard players set $(holder) rw_tmp $(val)", List.of("holder", "val"));
        JitExecState mState = new JitExecState();
        mState.reset(100, 100, false);
        mState.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                mState, level, scoreSlot, List.of("holder", "val"), new Object[]{"#m1", 42}, List.of("holder", "val"));
        assertTrue(mState.lastSuccess);
        assertEquals(42, mState.lastResult);
        assertEquals(42, ScoreRuntimeOps.getNamedScore(level, "#m1", "rw_tmp"));
        assertEquals(99, mState.remainingQuota);
        assertNull(scoreSlot.runtimeCache, "ADR-7: MacroTemplateSlot AST node must remain unmutated");
        assertNotNull(mgr.caches().macroSiteCaches.get(scoreSlot),
                "Per-callsite macro cache must live in server-scoped bounded LRU");

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                mState, level, scoreSlot, List.of("holder", "val"), new Object[]{"#m1", 42}, List.of("holder", "val"));
        assertEquals(98, mState.remainingQuota);

        MacroTemplateSlot roScoreSlot = new MacroTemplateSlot(
                "scoreboard players set $(holder) ro_hp $(val)", List.of("holder", "val"));
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                mState, level, roScoreSlot, List.of("holder", "val"), new Object[]{"#m1", 10}, List.of("holder", "val"));
        assertFalse(mState.lastSuccess);
        assertEquals(0, mState.lastResult);

        CompiledPath p1 = NbtRuntimeOps.parseCompiledPathCached(level, "arr[0].val");
        CompiledPath p2 = NbtRuntimeOps.parseCompiledPathCached(level, "arr[0].val");
        assertSame(p1, p2);
    }
}
