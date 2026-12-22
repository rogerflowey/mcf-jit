package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.LazyFunctionProvider;
import com.mcfjit.runtime.ScoreSlotTable;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.WaypointArgument;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.EntryAction;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.TraceCallbacks;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionLevel;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 3 regression &amp; integration tests for MC 26 Fabric parity, shared pure-Java cache
 * primitives ({@link ScoreSlotTable}, {@link com.mcfjit.runtime.MacroInlineCache}), full
 * server-scoped {@link ServerRuntimeCaches} isolation, {@code P0-11}/{@code P0-12}/{@code P1-18},
 * {@code MC26-H2}/{@code H3}/{@code H4}, and mirrored Wave 1-B runtime correctness fixes.
 */
class Wave3Mc26ParityAndCachesTest {

    private static Unsafe UNSAFE;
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
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
        CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(null);
        Mc12111RuntimeOps.clearCaches();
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

    // ---- Lightweight Stubs ----

    private static final class InMemoryCommandStorage extends CommandStorage {
        final Map<Identifier, CompoundTag> data = new HashMap<>();

        InMemoryCommandStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(Identifier id) {
            return data.getOrDefault(id, new CompoundTag());
        }

        @Override
        public void set(Identifier id, CompoundTag nbt) {
            data.put(id, nbt);
        }
    }

    private static final class StubPlayerList extends PlayerList {
        final Map<String, ServerPlayer> byName = new HashMap<>();

        StubPlayerList() {
            super(null, null, null, null);
        }

        @Override
        public ServerPlayer getPlayerByName(String name) {
            return byName.get(name);
        }
    }

    private static final class StubServer extends DedicatedServer {
        InMemoryCommandStorage storage;
        ServerScoreboard scoreboard;
        ReloadableServerRegistries.Holder reloadableHolder;
        List<ServerLevel> levels;
        net.minecraft.commands.Commands stubCommands;
        net.minecraft.server.ServerFunctionManager stubFunctions;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public CommandStorage getCommandStorage() { return storage; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public ReloadableServerRegistries.Holder reloadableRegistries() { return reloadableHolder; }
        @Override public Iterable<ServerLevel> getAllLevels() { return levels != null ? levels : List.of(); }
        @Override public net.minecraft.commands.Commands getCommands() { return stubCommands; }
        @Override public net.minecraft.server.ServerFunctionManager getFunctions() { return stubFunctions; }
    }

    private static final class StubCommands extends net.minecraft.commands.Commands {
        //? if >=26.4 {
        net.minecraft.commands.ParseBox stubBox;
        StubCommands() { super(d -> {}); }
        @Override public net.minecraft.commands.ParseBox parseBox() { return stubBox; }
        //? } else {
        //CommandDispatcher<CommandSourceStack> disp;
        //StubCommands() { super(null, null); }
        //@Override public CommandDispatcher<CommandSourceStack> getDispatcher() { return disp; }
        //? }
    }

    private static final class StubFunctionManager extends net.minecraft.server.ServerFunctionManager {
        CommandSourceStack gls;
        StubFunctionManager() { super(null, null); }
        @Override public CommandSourceStack getGameLoopSender() { return gls; }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;
        ResourceKey<Level> dim = Level.OVERWORLD;
        boolean raining;
        final Set<Long> loadedBlockKeys = new HashSet<>();
        boolean allLoaded = true;
        final AtomicInteger blockStateAccesses = new AtomicInteger(0);
        final AtomicInteger blockEntityAccesses = new AtomicInteger(0);
        final Map<UUID, Entity> entitiesByUuid = new HashMap<>();

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public ResourceKey<Level> dimension() { return dim; }
        @Override public boolean isRaining() { return raining; }
        @Override public int getMinY() { return -64; }
        @Override public int getHeight() { return 384; }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
        @Override public net.minecraft.world.level.gamerules.GameRules getGameRules() {
            return new net.minecraft.world.level.gamerules.GameRules(net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
        }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public boolean hasChunk(int cx, int cz) {
            return allLoaded || loadedBlockKeys.contains(BlockPos.asLong(cx << 4, 0, cz << 4));
        }
        @Override public boolean isLoaded(BlockPos pos) {
            return allLoaded || loadedBlockKeys.contains(pos.asLong());
        }
        @Override public boolean hasChunksAt(int minX, int minY, int minZ, int maxX, int maxY, int maxZ) {
            return allLoaded || (loadedBlockKeys.contains(BlockPos.asLong(minX, minY, minZ))
                    && loadedBlockKeys.contains(BlockPos.asLong(maxX, maxY, maxZ)));
        }
        @Override public net.minecraft.world.level.block.state.BlockState getBlockState(BlockPos pos) {
            blockStateAccesses.incrementAndGet();
            return super.getBlockState(pos);
        }
        @Override public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(BlockPos pos) {
            blockEntityAccesses.incrementAndGet();
            return null;
        }
        @Override public Entity getEntity(UUID uuid) {
            return entitiesByUuid.get(uuid);
        }
    }

    private static final class RecordingEntity extends Entity {
        final AtomicReference<ServerLevel> killedInLevel = new AtomicReference<>();
        boolean alive = true;
        final Set<String> tagSet = new LinkedHashSet<>();

        RecordingEntity() {
            super(null, null);
        }

        @Override public boolean isAlive() { return alive; }
        @Override public Set<String> entityTags() { return tagSet; }
        @Override public void kill(ServerLevel level) { killedInLevel.set(level); }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override public boolean hurtServer(ServerLevel level, net.minecraft.world.damagesource.DamageSource s, float a) { return false; }
        @Override protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput in) {}
        @Override protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput out) {}
    }

    private StubServer newStubServer() {
        StubServer srv = alloc(StubServer.class);
        srv.storage = alloc(InMemoryCommandStorage.class);
        setField(srv.storage, InMemoryCommandStorage.class, "data", new HashMap<Identifier, CompoundTag>());
        srv.scoreboard = new ServerScoreboard(srv);
        srv.reloadableHolder = new ReloadableServerRegistries.Holder(RegistryAccess.EMPTY);
        srv.levels = new ArrayList<>();
        serversToClean.add(srv);
        return srv;
    }

    private StubLevel newStubLevel(StubServer srv, ResourceKey<Level> dim) {
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;
        lvl.stubScoreboard = srv.scoreboard;
        lvl.dim = dim;
        lvl.allLoaded = true;
        setField(lvl, StubLevel.class, "loadedBlockKeys", new HashSet<Long>());
        setField(lvl, StubLevel.class, "blockStateAccesses", new AtomicInteger(0));
        setField(lvl, StubLevel.class, "blockEntityAccesses", new AtomicInteger(0));
        setField(lvl, StubLevel.class, "entitiesByUuid", new HashMap<UUID, Entity>());
        srv.levels.add(lvl);
        return lvl;
    }

    private RecordingEntity newRecordingEntity(ServerLevel lvl) {
        RecordingEntity e = alloc(RecordingEntity.class);
        setField(e, RecordingEntity.class, "killedInLevel", new AtomicReference<ServerLevel>());
        setField(e, RecordingEntity.class, "tagSet", new LinkedHashSet<String>());
        e.alive = true;
        setField(e, Entity.class, "level", lvl);
        setField(e, Entity.class, "uuid", UUID.randomUUID());
        return e;
    }

    private static CommandSourceStack makeBaseSource(
            ServerLevel level, MinecraftServer server, Entity entity,
            PermissionSet perms, boolean silent, String name
    ) {
        //? if >=26.3 {
        CommandSourceStack css = entity != null
                ? new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms, server, entity)
                : new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms, Component.literal(name), server);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms, name, Component.literal(name), server, entity);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    // =========================================================================
    // 1. Lead F / P1-17 / MC26-M4 — Full Multi-Server ServerRuntimeCaches Isolation
    // =========================================================================

    @Test
    void multiServerRuntimeCachesIsolateReloadShutdownAndStatelessSpiDispatcher() {
        StubServer serverA = newStubServer();
        StubServer serverB = newStubServer();
        StubLevel levelA = newStubLevel(serverA, Level.OVERWORLD);
        StubLevel levelB = newStubLevel(serverB, Level.OVERWORLD);

        ServerJitManager mgrA = ServerJitManager.getOrCreate(serverA);
        ServerJitManager mgrB = ServerJitManager.getOrCreate(serverB);
        assertNotSame(mgrA.caches(), mgrB.caches(), "Each server MUST own an isolated ServerRuntimeCaches");

        // Populate caches on both servers (score holders, ScoreSlotTable, selectors, NBT paths, inline preds)
        Objective objA = serverA.scoreboard.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective objB = serverB.scoreboard.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        ScoreRuntimeOps.setNamedScore(levelA, "#alice", "pts", 10);
        ScoreRuntimeOps.setNamedScore(levelB, "#bob", "pts", 20);
        assertEquals(10, ScoreRuntimeOps.getNamedScore(levelA, "#alice", "pts"));
        assertEquals(20, ScoreRuntimeOps.getNamedScore(levelB, "#bob", "pts"));

        SelectorRuntimeOps.compileSelector(levelA, SelectorPlan.parse("@e[tag=a]"));
        SelectorRuntimeOps.compileSelector(levelB, SelectorPlan.parse("@e[tag=b]"));
        NbtRuntimeOps.parseCompiledPathCached(levelA, "foo.bar");
        NbtRuntimeOps.parseCompiledPathCached(levelB, "baz.qux");

        assertTrue(mgrA.caches().selectors.size() >= 1);
        assertTrue(mgrB.caches().selectors.size() >= 1);
        assertTrue(mgrA.caches().compiledPaths.size() >= 1);
        assertTrue(mgrB.caches().compiledPaths.size() >= 1);
        assertTrue(mgrA.caches().scoreHolders.size() >= 1);

        // 1. Server A reload MUST clear Server A reload-sensitive caches, preserve Server A reload-invariant
        //    caches (scoreHolders/resourceIds), and NEVER touch Server B's caches or reloadEpoch!
        long epochABefore = mgrA.caches().reloadEpoch.get();
        long epochBBefore = mgrB.caches().reloadEpoch.get();
        mgrA.onReload(null);

        assertTrue(mgrA.caches().reloadEpoch.get() > epochABefore);
        assertEquals(0, mgrA.caches().selectors.size());
        assertEquals(0, mgrA.caches().compiledPaths.size());
        assertTrue(mgrA.caches().scoreHolders.size() >= 1,
                "MC26-M4: reload-invariant scoreHolders MUST be preserved across /reload");

        assertEquals(epochBBefore, mgrB.caches().reloadEpoch.get(),
                "Lead F: Server A reload MUST NOT bump Server B reloadEpoch");
        assertTrue(mgrB.caches().selectors.size() >= 1,
                "Lead F: Server A reload MUST NOT wipe Server B selectors");
        assertTrue(mgrB.caches().compiledPaths.size() >= 1,
                "Lead F: Server A reload MUST NOT wipe Server B NBT paths");
        assertEquals(20, ScoreRuntimeOps.getNamedScore(levelB, "#bob", "pts"));

        // 2. Global scoreboard assumption invalidation (null objective) clears predicate caches too (P2-3)
        JitExecState stB = new JitExecState();
        stB.runtimeHost = mgrB;
        PredicateRuntimeBridge.evalPredicateInline(stB, levelB, null, 0, 64, 0, "{\"condition\":\"nonexistent:pred\"}");
        assertEquals(1, mgrB.caches().predInlineConds.size());
        mgrB.invalidateScoreboardAssumptions(null, "test_global");
        assertEquals(0, mgrB.caches().predInlineConds.size(),
                "P2-3: global scoreboard assumption invalidation MUST clear predicate caches");

        // 3. Shutting down Server A scrubs ALL Server A caches + ScoreSlotTable refs without affecting Server B!
        ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> tableA = mgrA.caches().scoreCache();
        ScoreRuntimeOps.setNamedScore(levelA, "#alice", "pts", 11);
        ServerJitManager.shutdown(serverA);
        assertTrue(mgrA.isClosed());
        assertEquals(0, mgrA.caches().scoreHolders.size());
        assertFalse(tableA.hasAnyRetainedRef(), "ServerJitManager.close() MUST scrub ScoreSlotTable strong refs");
        assertFalse(mgrB.isClosed());
        assertSame(mgrB, ServerJitManager.getIfPresent(serverB));
        assertTrue(mgrB.caches().selectors.size() >= 1);

        // 4. Stateless SPI_DISPATCHER returns null for stopped/unattached server (NEVER resurrects!)
        WeatherCheck cond = new WeatherCheck(Optional.of(true), Optional.empty());
        LootContext ctxA = alloc(LootContext.class);
        LootParams paramsA = alloc(LootParams.class);
        setField(paramsA, LootParams.class, "level", levelA);
        setField(ctxA, LootContext.class, "params", paramsA);
        assertNull(McfJitPredicateFastPathProvider.SPI_DISPATCHER.tryEvaluate(cond, ctxA),
                "Stateless SPI_DISPATCHER MUST return null when server has no live ServerJitManager");
        assertNull(ServerJitManager.getIfPresent(serverA),
                "SPI_DISPATCHER MUST NOT resurrect a stopped ServerJitManager");
        assertNotNull(objA);
        assertNotNull(objB);
    }

    // =========================================================================
    // 2. P0-11 & MC26-H3 — prepareFunctionCommandCall Warmup, Strict Grammar & Tracer Guard
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p0_11_and_mc26_h3_prepareFunctionCommandCallWarmupStrictGrammarAndTracerGuard() {
        StubServer srv = newStubServer();
        StubLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId macroRid = ResourceId.parse("demo:strict_num");
        McFunctionParser parser = new McFunctionParser();
        IrPack pack = IrPack.builder()
                .objectiveKind("obj", ObjectiveKind.DUMMY)
                .addFunction(parser.parseFunction(macroRid,
                        "$scoreboard players set #x obj $(n)",
                        Map.of("obj", ObjectiveKind.DUMMY)))
                .build();
        mgr.runtime().reload(LazyFunctionProvider.fromStaticPack(pack));

        MacroFunction<CommandSourceStack> mf = alloc(MacroFunction.class);
        setField(mf, MacroFunction.class, "id", Identifier.fromNamespaceAndPath("demo", "strict_num"));
        setField(mf, MacroFunction.class, "parameters", List.of("n"));
        setField(mf, MacroFunction.class, "entries", List.of());

        CompoundTag validArgs = new CompoundTag();
        validArgs.putInt("n", 42);

        // 1. Cold calls (< T1_THRESHOLD) stay in Vanilla without creating slots
        for (int i = 1; i < ServerJitManager.T1_THRESHOLD; i++) {
            assertNull(mgr.prepareFunctionCommandCall(mf, true, validArgs),
                    "MC26-H3: cold call #" + i + " MUST stay in Vanilla");
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgr.runtime().tierOf(macroRid, true));
        }

        // 2. Call #T1_THRESHOLD compiles synchronously and returns a PreparedCall
        ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(mf, true, validArgs);
        assertNotNull(prepared, "Warm call MUST compile and return PreparedCall");
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(macroRid, true));

        // 3. Strict Brigadier number grammar rejects "+5", "1e2", "NaN", "3.14" pre-exec (P2-3)
        for (String bad : List.of("+5", "1e2", "NaN", "Infinity", "3.14", "12abc", "")) {
            CompoundTag badTag = new CompoundTag();
            badTag.putString("n", bad);
            assertNull(mgr.prepareFunctionCommandCall(mf, true, badTag),
                    "Strict Brigadier INT validation MUST reject '" + bad + "'");
        }
        // Negative integer string "-7" IS valid Brigadier INT grammar
        CompoundTag negInt = new CompoundTag();
        negInt.putString("n", "-7");
        assertNotNull(mgr.prepareFunctionCommandCall(mf, true, negInt),
                "Valid negative integer string '-7' MUST be accepted");

        // 4. executePreparedCall returns PRE_EXEC_FALLBACK when enclosing ExecutionContext has an active tracer!
        ExecutionContext<CommandSourceStack> tracedCtx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
        TraceCallbacks tracer = (TraceCallbacks) java.lang.reflect.Proxy.newProxyInstance(
                TraceCallbacks.class.getClassLoader(),
                new Class<?>[]{TraceCallbacks.class},
                (p, m, a) -> null);
        tracedCtx.tracer(tracer);
        CommandSourceStack src = makeBaseSource(lvl, srv, null, LevelBasedPermissionSet.GAMEMASTER, true, "Server");
        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                mgr.executePreparedCall(prepared, src, validArgs, CommandResultCallback.EMPTY, null, tracedCtx, true),
                "Active ExecutionContext tracer MUST force PRE_EXEC_FALLBACK");
        tracedCtx.close();

        // 5. tryExecuteServerFunctionManagerEntry skips MacroFunction early (P2-4)
        assertFalse(ServerJitManager.tryExecuteServerFunctionManagerEntry(srv, mf, src),
                "tryExecuteServerFunctionManagerEntry MUST skip MacroFunction immediately");
    }

    // =========================================================================
    // 3. P0-12 — invokeDynamicMacro & invokeTagMacro Abort on Unloaded `with block`
    // =========================================================================

    @Test
    void p0_12_dynamicAndTagMacroAbortCleanlyWhenWithBlockChunkIsUnloaded() {
        StubServer srv = newStubServer();
        StubLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        lvl.allLoaded = false; // Nothing loaded!
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        JitExecState state = new JitExecState();
        state.reset(100, 100, false);
        state.runtimeHost = mgr;
        state.lastSuccess = true;
        state.lastResult = 999;

        CoordExpr unloadedPos = new CoordExpr(
                CoordExpr.CoordComponent.absolute(5000.0),
                CoordExpr.CoordComponent.absolute(64.0),
                CoordExpr.CoordComponent.absolute(5000.0));

        // 1. invokeDynamicMacro with unloaded `with block`
        SemanticToCfgLowerer.MacroCallDesc dynDesc = new SemanticToCfgLowerer.MacroCallDesc(
                ResourceId.parse("demo:target"),
                List.of(),
                List.of(),
                null,
                null,
                null,
                null,
                List.of(),
                false,
                unloadedPos,
                CompiledPath.ROOT);
        CommandDispatchRuntimeOps.invokeDynamicMacro(state, lvl, dynDesc, null, null, List.of());
        assertFalse(state.lastSuccess, "P0-12: unloaded with-block MUST abort invokeDynamicMacro");
        assertEquals(0, state.lastResult);
        assertEquals(0, lvl.blockEntityAccesses.get(), "Unloaded chunk MUST NOT call getBlockEntity()");

        // 2. invokeTagMacro with unloaded `with block`
        SemanticToCfgLowerer.MacroCallDesc tagDesc = new SemanticToCfgLowerer.MacroCallDesc(
                ResourceId.parse("demo:target_tag"),
                List.of(),
                List.of(),
                null,
                null,
                null,
                null,
                List.of(),
                true,
                unloadedPos,
                CompiledPath.ROOT);
        state.lastSuccess = true;
        state.lastResult = 777;
        CommandDispatchRuntimeOps.invokeTagMacro(state, lvl, tagDesc, null, null, List.of());
        assertFalse(state.lastSuccess, "P0-12: unloaded with-block MUST abort invokeTagMacro");
        assertEquals(0, state.lastResult);
        assertEquals(0, lvl.blockEntityAccesses.get(), "Unloaded chunk MUST NOT call getBlockEntity()");
    }

    // =========================================================================
    // 4. P1-18 — WaypointArgument, PermissionKey, deriveSourceFromBase, borrowState forkLimit,
    //            drainEntryOnContext newTopCommands, toParseSource, Packrat Blueprint in invokeTemplateAction
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p1_18_argUnpackerDeriveSourceBorrowForkLimitDrainNewTopAndToParseSource() throws Exception {
        // 4A. P1-4: WaypointArgument classified as ENTITY_SELECTOR; normalizePermissionKey handles all constants
        class TestWaypointArgType extends WaypointArgument implements com.mojang.brigadier.arguments.ArgumentType<Object> {
            @Override public Object parse(com.mojang.brigadier.StringReader reader) { return null; }
        }
        assertEquals(ArgSpanKind.ENTITY_SELECTOR,
                Mc26ArgUnpacker.DEFAULT.classifyArgumentType(new TestWaypointArgType()),
                "WaypointArgument MUST classify as ENTITY_SELECTOR");
        assertEquals(ArgSpanKind.ENTITY_SELECTOR,
                Mc26ArgUnpacker.DEFAULT.classifyArgumentType(net.minecraft.commands.arguments.EntityArgument.entity()));

        assertEquals(PermissionLevel.ALL, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(LevelBasedPermissionSet.ALL));
        assertEquals(PermissionLevel.MODERATORS, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(LevelBasedPermissionSet.MODERATOR));
        assertEquals(PermissionLevel.GAMEMASTERS, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(LevelBasedPermissionSet.GAMEMASTER));
        assertEquals(PermissionLevel.ADMINS, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(LevelBasedPermissionSet.ADMIN));
        assertEquals(PermissionLevel.OWNERS, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(LevelBasedPermissionSet.OWNER));

        // unpackResourceId handles String and Holder.Reference
        assertEquals(ResourceId.parse("demo:test_id"), Mc26ArgUnpacker.DEFAULT.unpackResourceId("demo:test_id"));
        Holder<LootItemCondition> standaloneHolder = Holder.Reference.createStandAlone(
                null, ResourceKey.create(Registries.PREDICATE, Identifier.fromNamespaceAndPath("demo", "p1")));
        assertEquals(ResourceId.parse("demo:p1"), Mc26ArgUnpacker.DEFAULT.unpackResourceId(standaloneHolder));

        // unpackPredicateToJson handles PredicatePayload, ResourceKey, and Identifier
        JsonObject sampleJson = new JsonObject();
        sampleJson.addProperty("condition", "minecraft:weather_check");
        McArgUnpacker.PredicatePayload samplePayload = McArgUnpacker.PredicatePayload.inline(sampleJson, null);
        assertSame(samplePayload, Mc26ArgUnpacker.DEFAULT.unpackPredicateToJson(samplePayload));
        McArgUnpacker.PredicatePayload fromKey = Mc26ArgUnpacker.DEFAULT.unpackPredicateToJson(
                ResourceKey.create(Registries.PREDICATE, Identifier.fromNamespaceAndPath("demo", "p2")));
        assertNotNull(fromKey);
        assertEquals(ResourceId.parse("demo:p2"), fromKey.namedId());
        McArgUnpacker.PredicatePayload fromId = Mc26ArgUnpacker.DEFAULT.unpackPredicateToJson(
                Identifier.fromNamespaceAndPath("demo", "p3"));
        assertNotNull(fromId);
        assertEquals(ResourceId.parse("demo:p3"), fromId.namedId());

        // 4B. P1-5: deriveSourceFromBase preserves exact silent flag when base has entity & exec == null
        StubServer srv = newStubServer();
        StubLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        RecordingEntity ent = newRecordingEntity(lvl);
        JitExecState st = new JitExecState();

        st.baseSource = makeBaseSource(lvl, srv, ent, LevelBasedPermissionSet.ADMIN, false, "LoudPlayer");
        CommandSourceStack derivedLoud = CommandDispatchRuntimeOps.deriveSourceFromBase(
                st, lvl, null, 1, 2, 3, 45f, 10f, 0, CommandResultCallback.EMPTY);
        assertFalse(derivedLoud.isSilent(), "P1-5: non-silent base with entity MUST stay non-silent when exec == null");
        assertEquals(LevelBasedPermissionSet.ADMIN, derivedLoud.permissions());

        st.baseSource = makeBaseSource(lvl, srv, ent, LevelBasedPermissionSet.ADMIN, true, "QuietPlayer");
        CommandSourceStack derivedQuiet = CommandDispatchRuntimeOps.deriveSourceFromBase(
                st, lvl, null, 1, 2, 3, 45f, 10f, 0, CommandResultCallback.EMPTY);
        assertTrue(derivedQuiet.isSilent(), "P1-5: silent base with entity MUST stay silent when exec == null");

        // 4C. P1-5: borrowState preserves parent.forkLimit even after parent.remainingForks shrinks
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        JitExecState parent = mgr.borrowState(lvl, null);
        try {
            parent.forkLimit = 500;
            parent.remainingForks = 17;
            JitExecState child = mgr.borrowState(lvl, null);
            try {
                assertEquals(500, child.forkLimit, "borrowState MUST preserve parent.forkLimit");
                assertEquals(17, child.remainingForks);
            } finally {
                mgr.releaseState(child, null);
            }
        } finally {
            mgr.releaseState(parent, null);
        }

        // 4D. P1-2: drainEntryOnContext saves & restores outer newTopCommands AND trims on post-execute quota=0
        ExecutionContext<CommandSourceStack> ctx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
        AtomicBoolean outerTopRan = new AtomicBoolean(false);
        Frame outerFrame = new Frame(0, CommandResultCallback.EMPTY, () -> {});
        ctx.queueNext(new CommandQueueEntry<>(outerFrame, (c, f) -> outerTopRan.set(true)));

        JitExecState drainState = new JitExecState();
        drainState.reset(1, 100, false); // quota = 1!
        CommandDispatchRuntimeOps.ReusableStepCallback stepCb = new CommandDispatchRuntimeOps.ReusableStepCallback();
        stepCb.resetForUse();

        EntryAction<CommandSourceStack> exhaustingAction = (execCtx, frame) -> {
            execCtx.incrementCost(); // quota drops from 1 -> 0!
            // Queue a follow-up that MUST be trimmed because post-execute quota is 0!
            execCtx.queueNext(new CommandQueueEntry<>(frame, (c, f) -> fail("Post-quota-0 follow-up MUST NOT run!")));
        };
        CommandDispatchRuntimeOps.drainEntryOnContext(ctx, drainState, exhaustingAction, stepCb, false);

        Deque<CommandQueueEntry<CommandSourceStack>> qAfter =
                (Deque<CommandQueueEntry<CommandSourceStack>>) getField(ctx, ExecutionContext.class, "commandQueue");
        List<CommandQueueEntry<CommandSourceStack>> newTopAfter =
                (List<CommandQueueEntry<CommandSourceStack>>) getField(ctx, ExecutionContext.class, "newTopCommands");
        assertTrue(qAfter.isEmpty(), "P1-2: outer newTopCommands MUST NOT be flushed prematurely into commandQueue");
        assertEquals(1, newTopAfter.size(), "P1-2: outer newTopCommands entry MUST be restored intact in finally");
        assertFalse(outerTopRan.get(), "Outer newTopCommands entry MUST NOT run during inner watermark drain");
        assertEquals(0, drainState.remainingQuota);
        ctx.close();

        // 4E. P1-3: toParseSource on >=26.4 NEVER returns CommandSourceStack
        CommandSourceStack headlessCss = makeBaseSource(null, null, null, LevelBasedPermissionSet.GAMEMASTER, true, "H");
        Object parseSrc = CommandDispatchRuntimeOps.toParseSource(null, null, headlessCss);
        //? if >=26.4 {
        assertFalse(parseSrc instanceof CommandSourceStack,
                "P1-3: toParseSource on MC 26.4+ MUST NEVER fall back to CommandSourceStack");
        assertInstanceOf(net.minecraft.commands.ParseContext.class, parseSrc);
        assertNull(CommandDispatchRuntimeOps.toParseSource(null, null, null));
        //? } else {
        //assertSame(headlessCss, parseSrc);
        //? }

        // 4F. P1-3 / MC26-H2: invokeTemplateAction supports direct Packrat ParameterizedChainBlueprint dispatch
        AtomicInteger polyHits = new AtomicInteger(0);
        CommandDispatcher<Object> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<Object>literal("polycmd")
                .then(LiteralArgumentBuilder.<Object>literal("add")
                        .then(RequiredArgumentBuilder.<Object, Integer>argument("v", IntegerArgumentType.integer())
                                .executes(c -> {
                                    int v = IntegerArgumentType.getInteger(c, "v");
                                    polyHits.addAndGet(v);
                                    return v;
                                }))));
        CommandSourceStack polyCss = makeBaseSource(lvl, srv, null, LevelBasedPermissionSet.OWNER, true, "Poly");
        Object polyParseSrc = CommandDispatchRuntimeOps.toParseSource(mgr, lvl, polyCss);
        BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                disp, McPackratArgumentBindings.createRegistry(), Mc26ArgUnpacker.DEFAULT, PackratEngineConfig.DEFAULT);
        var tpl = StringTemplateParser.parse("polycmd $(op) $(v)");
        var exp = TemplateEditBuilder.expandInitial(tpl, Map.of("op", "add", "v", "1"));
        assertNotNull(exp);
        var pstate = new IncrementalParseState<>(new CommandTrackedInput<>(
                exp.expandedText(), polyParseSrc, Mc26ArgUnpacker.DEFAULT.permissionCacheKey(polyParseSrc), engine.maxRedirectDepth()), true);
        assertNotNull(engine.projectedGrammar().grammar().parse(pstate));
        var plan = SpineIrBuilder.build(engine.projectedGrammar().grammar(), pstate.trace(), pstate.memoTable(), exp);
        assertNotNull(plan);
        var extracted = SpineStageExtractor.extract(plan, tpl, exp, Mc26ArgUnpacker.DEFAULT, polyParseSrc);
        assertNotNull(extracted);
        ParameterizedChainBlueprint<Object> bp = ParameterizedChainBlueprint.tryCreate(extracted.stages());
        assertNotNull(bp);
        JitExecState polyState = new JitExecState();
        polyState.reset(100, 100, false);
        polyState.baseSource = polyCss;
        polyState.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeTemplateAction(polyState, lvl, bp, false, new Object[]{19}, List.of("v"));
        assertTrue(polyState.lastSuccess);
        assertEquals(19, polyState.lastResult);
        assertEquals(19, polyHits.get());
    }

    // =========================================================================
    // 5. MC26-H2 — LinkedMacroSlot 32-Entry MacroInlineCache Before Packrat Tier-4 & Perms Isolation
    // =========================================================================

    @Test
    void mc26_h2_linkedMacroSlotHitsInlineCacheStructuralFastPathAndIsolatesPermissions() {
        StubServer srv = newStubServer();
        StubLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        srv.scoreboard.addObjective("obj", ObjectiveCriteria.DUMMY,
                Component.literal("obj"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        CommandSourceStack gls = makeBaseSource(lvl, srv, null, LevelBasedPermissionSet.GAMEMASTER, true, "GM");
        com.mojang.brigadier.arguments.ArgumentType<String> holderArg = reader -> {
            int start = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            return reader.getString().substring(start, reader.getCursor());
        };
        StubCommands stubCmds = alloc(StubCommands.class);
        //? if >=26.4 {
        CommandDispatcher<net.minecraft.commands.ParseContext> scoreDisp = new CommandDispatcher<>();
        scoreDisp.register(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("scoreboard")
                .requires(pc -> pc.permissions() != null
                        && pc.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER))
                .then(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("players")
                        .then(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("set")
                                .then(RequiredArgumentBuilder.<net.minecraft.commands.ParseContext, String>argument("h", holderArg)
                                        .then(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("obj")
                                                .then(RequiredArgumentBuilder.<net.minecraft.commands.ParseContext, Integer>argument("v", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            String h = ctx.getArgument("h", String.class);
                                                            int v = IntegerArgumentType.getInteger(ctx, "v");
                                                            ScoreRuntimeOps.setNamedScore(lvl, h, "obj", v);
                                                            return v;
                                                        })))))));
        net.minecraft.commands.ParseBox box = alloc(net.minecraft.commands.ParseBox.class);
        setField(box, net.minecraft.commands.CommandBox.class, "dispatcher", scoreDisp);
        stubCmds.stubBox = box;
        //? } else {
        //CommandDispatcher<CommandSourceStack> scoreDisp = new CommandDispatcher<>();
        //scoreDisp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("scoreboard")
        //        .requires(css -> css.permissions() != null
        //                && css.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER))
        //        .then(LiteralArgumentBuilder.<CommandSourceStack>literal("players")
        //                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("set")
        //                        .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("h", holderArg)
        //                                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("obj")
        //                                        .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("v", IntegerArgumentType.integer())
        //                                                .executes(ctx -> {
        //                                                    String h = ctx.getArgument("h", String.class);
        //                                                    int v = IntegerArgumentType.getInteger(ctx, "v");
        //                                                    ScoreRuntimeOps.setNamedScore(lvl, h, "obj", v);
        //                                                    return v;
        //                                                })))))));
        //stubCmds.disp = scoreDisp;
        //? }
        StubFunctionManager stubFns = alloc(StubFunctionManager.class);
        stubFns.gls = gls;
        srv.stubCommands = stubCmds;
        srv.stubFunctions = stubFns;

        MacroTemplateSlot slot = new MacroTemplateSlot("scoreboard players set #x obj $(val)", List.of("val"));
        Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(slot);

        // 1. Gamemaster hits structural CachedScoreOp fast path and populates 32-entry MacroInlineCache
        JitExecState gmState = new JitExecState();
        gmState.reset(100, 100, false);
        gmState.runtimeHost = mgr;
        gmState.baseSource = makeBaseSource(lvl, srv, null, LevelBasedPermissionSet.GAMEMASTER, true, "GM");

        long fastBefore = mgr.macroTemplateFastDispatches();
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                gmState, lvl, linked, List.of("val"), new Object[]{123}, List.of("val"));
        assertTrue(gmState.lastSuccess);
        assertEquals(123, gmState.lastResult);
        assertEquals(123, ScoreRuntimeOps.getNamedScore(lvl, "#x", "obj"));
        assertTrue(mgr.macroTemplateFastDispatches() > fastBefore,
                "MC26-H2: 1-arg structural macro MUST hit MacroInlineCache + CachedScoreOp fast path");

        // Second call hits 32-entry IC directly
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                gmState, lvl, linked, List.of("val"), new Object[]{123}, List.of("val"));
        assertTrue(gmState.lastSuccess);
        assertEquals(123, gmState.lastResult);

        // 2. Non-gamemaster caller MUST NOT hit gamemaster's cached structural payload (strict permsKey isolation!)
        ScoreRuntimeOps.setNamedScore(lvl, "#x", "obj", 0);
        JitExecState lowState = new JitExecState();
        lowState.reset(100, 100, false);
        lowState.runtimeHost = mgr;
        lowState.baseSource = makeBaseSource(lvl, srv, null, LevelBasedPermissionSet.ALL, true, "Player");

        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                lowState, lvl, linked, List.of("val"), new Object[]{123}, List.of("val"));
        assertFalse(lowState.lastSuccess,
                "Low-permission caller MUST NOT reuse gamemaster's CachedScoreOp from MacroInlineCache!");
        assertEquals(0, ScoreRuntimeOps.getNamedScore(lvl, "#x", "obj"),
                "Low-permission caller MUST NOT mutate scoreboard via cached gamemaster entry!");
    }

    // =========================================================================
    // 6. Mirrored Wave 1-B Runtime Correctness Fixes (NBT, Selector, Entity, Block, Predicate)
    // =========================================================================

    @Test
    void wave1bMirrors_nbtStorageCopyBeforeMutateCollectionTagMultiMatchMacroSnbtAndCount() {
        StubServer srv = newStubServer();
        StubLevel lvl = newStubLevel(srv, Level.OVERWORLD);
        ServerJitManager.getOrCreate(srv);

        // 6A. Copy-before-mutate CommandStorage: failed SET/MERGE leaves live stored tag untouched!
        Identifier sid = Identifier.fromNamespaceAndPath("demo", "s");
        CompoundTag live = new CompoundTag();
        live.putInt("x", 10);
        srv.storage.set(sid, live);
        JitExecState st = new JitExecState();
        st.reset(100, 100, false);
        // Attempt MERGE of an IntTag (invalid — MERGE requires CompoundTag) -> MUST fail without mutating `live`!
        NbtRuntimeOps.storageAccess(st, lvl, null, 0, 0, 0,
                ResourceId.parse("demo:s"), CompiledPath.parse("x"), StorageOpKind.MERGE.ordinal(),
                new NbtValueExpr.Literal(new NbtValue.NbtInt(99)), 0.0, null, List.of());
        assertFalse(st.lastSuccess);
        assertEquals(10, srv.storage.get(sid).getIntOr("x", -1));

        // 6B. CollectionTag ([I;1,2,3]) set/insert/remove parity
        CompoundTag arrRoot = new CompoundTag();
        arrRoot.put("arr", new IntArrayTag(new int[]{1, 2, 3}));
        assertTrue(NbtRuntimeOps.modifyMcTagPath(lvl, arrRoot, CompiledPath.parse("arr[1]"),
                StorageOpKind.SET, IntTag.valueOf(20), 0));
        assertArrayEquals(new int[]{1, 20, 3}, arrRoot.getIntArray("arr").orElseThrow());
        assertTrue(NbtRuntimeOps.removeMcTagPath(lvl, arrRoot, CompiledPath.parse("arr[0]")));
        assertArrayEquals(new int[]{20, 3}, arrRoot.getIntArray("arr").orElseThrow());

        // 6C. Multi-match list[] read & modify
        CompoundTag listRoot = new CompoundTag();
        ListTag items = new ListTag();
        items.add(IntTag.valueOf(1));
        items.add(IntTag.valueOf(2));
        listRoot.put("src", items);
        listRoot.put("dst", new ListTag());
        List<Tag> readAll = NbtRuntimeOps.readAllMcTagPath(lvl, listRoot, CompiledPath.parse("src[]"));
        assertEquals(2, readAll.size());
        assertTrue(NbtRuntimeOps.modifyMcTagPathAll(lvl, listRoot, CompiledPath.parse("dst"),
                StorageOpKind.APPEND, readAll, 0));
        assertEquals(2, listRoot.getListOrEmpty("dst").size());

        // 6D. P1-12: NbtValueExpr.MacroParam SNBT parsing
        Tag parsedObj = NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.MacroParam("v", null), lvl, null, 0, 0, 0,
                new Object[]{"{a:1,b:\"hi\"}"}, List.of("v"));
        CompoundTag cmp = assertInstanceOf(CompoundTag.class, parsedObj);
        assertEquals(1, cmp.getIntOr("a", -1));
        assertEquals("hi", cmp.getStringOr("b", ""));

        Tag parsedInt = NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.MacroParam("v", null), lvl, null, 0, 0, 0,
                new Object[]{"42"}, List.of("v"));
        assertEquals(IntTag.valueOf(42), parsedInt);

        // 6E. P2-2 / MC26-L3: countMcTagPath on complex path returns exact count (0 on no match without throwing)
        CompoundTag complexRoot = new CompoundTag();
        ListTag objs = new ListTag();
        CompoundTag c1 = new CompoundTag(); c1.putInt("k", 1);
        CompoundTag c2 = new CompoundTag(); c2.putInt("k", 2);
        CompoundTag c3 = new CompoundTag(); c3.putInt("k", 1);
        objs.add(c1); objs.add(c2); objs.add(c3);
        complexRoot.put("objs", objs);
        assertEquals(2, NbtRuntimeOps.countMcTagPath(lvl, complexRoot, CompiledPath.parse("objs[{k:1}]")));
        assertEquals(0, NbtRuntimeOps.countMcTagPath(lvl, complexRoot, CompiledPath.parse("objs[{k:99}]")));
    }

    @Test
    void wave1bMirrors_selectorSelfCrossDimNamedDeadTagsDedupKillOwnLevelBlockMaskUnloadedAndPredNullSafe() {
        StubServer srv = newStubServer();
        StubLevel overworld = newStubLevel(srv, Level.OVERWORLD);
        StubLevel nether = newStubLevel(srv, Level.NETHER);
        ServerJitManager.getOrCreate(srv);

        // 7A. SelectorRuntimeOps: @s[distance=..10] (worldLimited) rejects cross-dimension executor!
        RecordingEntity netherEnt = newRecordingEntity(nether);
        setField(netherEnt, Entity.class, "position", Vec3.ZERO);
        SelectorPlan selfLimited = SelectorPlan.parse("@s[distance=..10]");
        assertTrue(SelectorRuntimeOps.selectEntitiesTyped(overworld, netherEnt, 0, 0, 0, selfLimited, false).isEmpty(),
                "worldLimited @s MUST reject executor in another dimension");
        assertEquals(1, SelectorRuntimeOps.selectEntitiesTyped(nether, netherEnt, 0, 0, 0, selfLimited, false).size(),
                "worldLimited @s MUST match executor in same dimension");

        // 7B. SelectorRuntimeOps: NAMED_ENTITY finds dead (!isAlive()) entity by UUID
        RecordingEntity deadEnt = newRecordingEntity(overworld);
        deadEnt.alive = false;
        overworld.entitiesByUuid.put(deadEnt.getUUID(), deadEnt);
        SelectorPlan byUuid = SelectorPlan.parse(deadEnt.getUUID().toString());
        List<Entity> foundDead = SelectorRuntimeOps.selectEntitiesTyped(overworld, null, 0, 0, 0, byUuid, false);
        assertEquals(1, foundDead.size(), "NAMED_ENTITY MUST return dead entity matching Vanilla");
        assertSame(deadEnt, foundDead.get(0));

        // 7C. SelectorRuntimeOps: Tags fast NBT filter deduplicates duplicate required tags
        RecordingEntity singleTagEnt = newRecordingEntity(overworld);
        singleTagEnt.tagSet.add("alpha");
        var pred = SelectorRuntimeOps.compileFastNbtPredicate("{Tags:[\"alpha\",\"alpha\"]}");
        assertTrue(pred.test(singleTagEnt),
                "Tags fast NBT filter MUST deduplicate duplicate expected tags so 1-tag entity matches");

        // 7D. EntityRuntimeOps.killEntities passes entity's own ServerLevel (not caller's level!)
        JitExecState killState = new JitExecState();
        killState.reset(100, 100, false);
        EntityRuntimeOps.killEntities(killState, overworld, netherEnt, 0, 0, 0, new EntityRef.Self(), null, List.of());
        assertTrue(killState.lastSuccess);
        assertSame(nether, netherEnt.killedInLevel.get(),
                "killEntities MUST pass target.level() rather than caller's level");

        // 7E. BlockRuntimeOps.checkBlocksRegion checks dst loaded even when masked == true!
        overworld.allLoaded = false;
        // Mark source (0,0,0) loaded, leave destination (500,0,500) unloaded!
        overworld.loadedBlockKeys.add(BlockPos.asLong(0, 0, 0));
        int cmpRes = BlockRuntimeOps.checkBlocksRegion(overworld, 0, 0, 0, 0, 0, 0, 500, 0, 500, true);
        assertEquals(-2, cmpRes, "checkBlocksRegion(masked=true) MUST return -2 (error) when destination chunk is unloaded");
        assertEquals(0, overworld.blockStateAccesses.get(),
                "Unloaded destination in checkBlocksRegion MUST NOT touch getBlockState()");

        // 7F. PredicateRuntimeBridge null-level safety & pure PredicateCacheSlot
        JitExecState predState = new JitExecState();
        PredicateCacheSlot slot = new PredicateCacheSlot("{\"condition\":\"minecraft:weather_check\",\"raining\":true}");
        assertFalse(PredicateRuntimeBridge.evalPredicateInline(predState, null, null, 0, 0, 0, (Object) slot));
        assertNull(slot.runtimeCache, "PredicateCacheSlot MUST remain unmutated");
        assertFalse(PredicateRuntimeBridge.evalPredicateById(predState, null, null, 0, 0, 0, ResourceId.parse("demo:x")));
    }
}
