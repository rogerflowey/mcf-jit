package com.mcfjit.fabric12111;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.mcfjit.fabric12111.mixin.McfJitMixinPlugin;
import com.mcfjit.fabric12111.mixin.MixinFunctionCommand;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
//? }
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.EntryAction;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.ExecutionControl;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.commands.functions.StringTemplate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.tags.BlockTags;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import sun.misc.Unsafe;

import java.io.InputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering every verified P0 and P1 audit fix in {@code mc26/:fabric}
 * across MC 26.1.2, 26.3, and 26.4.1.
 */
class Mc26AuditFixesRegressionTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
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

    private static final class StubLevel extends ServerLevel {
        boolean raining;
        boolean thundering;
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public boolean isRaining() { return raining; }
        @Override public boolean isThundering() { return thundering; }
        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public net.minecraft.world.level.gamerules.GameRules getGameRules() { return null; }
        @Override public net.minecraft.util.RandomSource getRandom() { return net.minecraft.util.RandomSource.create(42L); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
    }

    private static final class StubServer extends DedicatedServer {
        ReloadableServerRegistries.Holder reloadableHolder;
        Commands stubCommands;
        ServerLevel stubOverworld;
        net.minecraft.server.ServerFunctionManager stubFunctions;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public ReloadableServerRegistries.Holder reloadableRegistries() {
            return reloadableHolder;
        }

        @Override
        public Commands getCommands() {
            return stubCommands;
        }

        @Override
        public net.minecraft.server.ServerFunctionManager getFunctions() {
            return stubFunctions;
        }

        @Override
        public CommandSourceStack createCommandSourceStack() {
            return makeBaseSource(stubOverworld, this, CommandSource.NULL, LevelBasedPermissionSet.OWNER, true, "Server");
        }
    }

    private static CommandSourceStack makeBaseSource(
            ServerLevel level, MinecraftServer server, CommandSource sink,
            PermissionSet perms, boolean silent, String name
    ) {
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                sink, Vec3.ZERO, Vec2.ZERO, level, perms, server, null);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        sink, Vec3.ZERO, Vec2.ZERO, level, perms, name, Component.literal(name), server, null);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    private static LootContext makeLootContext(ServerLevel level, Vec3 origin) {
        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, origin)
                //? if >=26.4 {
                .create(LootContextParamSets.COMMAND_PREDICATE);
                //? } else {
                //.create(LootContextParamSets.COMMAND);
                //? }
        return new LootContext.Builder(params).create(Optional.empty());
    }

    // =========================================================================
    // P0-1: mcf_jit.mixins.json + McfJitMixinPlugin class-existence check
    // =========================================================================

    @Test
    void p0_1_mixinJsonAndPluginOnlyDeclareExistingClassesAcrossAllMc26Versions() throws Exception {
        JsonObject config;
        try (InputStream in = Mc26AuditFixesRegressionTest.class.getResourceAsStream("/mcf_jit.mixins.json")) {
            assertNotNull(in, "mcf_jit.mixins.json must be on test classpath");
            config = JsonParser.parseString(new String(in.readAllBytes(), StandardCharsets.UTF_8)).getAsJsonObject();
        }

        String pkg = config.get("package").getAsString();
        assertEquals("com.mcfjit.fabric12111.mixin", pkg);
        assertEquals("com.mcfjit.fabric12111.mixin.McfJitMixinPlugin", config.get("plugin").getAsString());

        JsonArray staticArr = config.getAsJsonArray("mixins");
        assertNotNull(staticArr);
        List<String> staticMixins = new ArrayList<>();
        for (JsonElement el : staticArr) {
            String name = el.getAsString();
            staticMixins.add(name);
            assertNotEquals("AccessorBrigadierWrapperArgument", name,
                    "AccessorBrigadierWrapperArgument MUST NOT be statically listed in mcf_jit.mixins.json");
            assertNotEquals("AccessorCommandBox", name,
                    "AccessorCommandBox MUST NOT be statically listed in mcf_jit.mixins.json");
            assertNotEquals("AccessorValidationWrapper", name,
                    "AccessorValidationWrapper MUST NOT be statically listed in mcf_jit.mixins.json");
        }

        McfJitMixinPlugin plugin = new McfJitMixinPlugin();
        plugin.onLoad(pkg);
        List<String> dynamicMixins = plugin.getMixins();

        //? if >=26.4 {
        assertTrue(plugin.is264Plus(), "MC 26.4.1 must detect >=26.4");
        assertNotNull(dynamicMixins);
        assertEquals(Set.of("AccessorBrigadierWrapperArgument", "AccessorCommandBox", "AccessorValidationWrapper"),
                new LinkedHashSet<>(dynamicMixins));
        //? } else {
        //assertFalse(plugin.is264Plus(), "MC <26.4 must NOT detect >=26.4");
        //assertTrue(dynamicMixins == null || dynamicMixins.isEmpty(),
        //        "MC <26.4 must NOT return 26.4+ mixins from getMixins()");
        //? }

        ClassLoader cl = McfJitMixinPlugin.class.getClassLoader();
        List<String> allDeclared = new ArrayList<>(staticMixins);
        if (dynamicMixins != null) {
            allDeclared.addAll(dynamicMixins);
        }
        for (String simpleName : allDeclared) {
            String path = (pkg + "." + simpleName).replace('.', '/') + ".class";
            assertNotNull(cl.getResource(path), "Declared mixin class MUST exist on classpath: " + path);
        }
    }

    // =========================================================================
    // P0-2: Overflow leak cleanup inside drainEntryOnContext
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p0_2_queueOverflowDiscardsSubFrameEntriesAndClearsNewTopAboveWatermark() throws Exception {
        ExecutionContext<CommandSourceStack> ctx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
        AtomicBoolean outerSentinelRan = new AtomicBoolean(false);
        Frame outerFrame = new Frame(0, CommandResultCallback.EMPTY, () -> {});
        ctx.queueNext(new CommandQueueEntry<>(outerFrame, (c, f) -> outerSentinelRan.set(true)));
        // Flush outerSentinel into commandQueue (below watermark = 1) as in a real running outer frame
        Method pushNew = ExecutionContext.class.getDeclaredMethod("pushNewCommands");
        pushNew.setAccessible(true);
        pushNew.invoke(ctx);

        JitExecState state = new JitExecState();
        state.reset(100, 100, false);
        CommandDispatchRuntimeOps.ReusableStepCallback cb = new CommandDispatchRuntimeOps.ReusableStepCallback();
        cb.resetForUse();

        EntryAction<CommandSourceStack> overflowingAction = (execCtx, frame) -> {
            // Queue sub-frame follow-up entries into both commandQueue and newTopCommands, then trip overflow!
            Deque<CommandQueueEntry<CommandSourceStack>> q =
                    (Deque<CommandQueueEntry<CommandSourceStack>>) getField(execCtx, ExecutionContext.class, "commandQueue");
            List<CommandQueueEntry<CommandSourceStack>> newTop =
                    (List<CommandQueueEntry<CommandSourceStack>>) getField(execCtx, ExecutionContext.class, "newTopCommands");
            q.addFirst(new CommandQueueEntry<>(frame, (c, f) -> fail("Leaked queue entry must never run!")));
            q.addFirst(new CommandQueueEntry<>(frame, (c, f) -> fail("Leaked queue entry 2 must never run!")));
            newTop.add(new CommandQueueEntry<>(frame, (c, f) -> fail("Leaked newTop entry must never run!")));
            setField(execCtx, ExecutionContext.class, "queueOverflow", true);
        };

        CommandDispatchRuntimeOps.drainEntryOnContext(ctx, state, overflowingAction, cb, false);

        Deque<CommandQueueEntry<CommandSourceStack>> queueAfter =
                (Deque<CommandQueueEntry<CommandSourceStack>>) getField(ctx, ExecutionContext.class, "commandQueue");
        List<CommandQueueEntry<CommandSourceStack>> newTopAfter =
                (List<CommandQueueEntry<CommandSourceStack>>) getField(ctx, ExecutionContext.class, "newTopCommands");

        assertEquals(1, queueAfter.size(), "Overflow MUST discard every sub-frame entry above outer watermark!");
        assertTrue(newTopAfter.isEmpty(), "Overflow MUST clear newTopCommands!");
        assertFalse(outerSentinelRan.get(), "Outer sentinel below watermark MUST remain intact!");
        ctx.close();
    }

    // =========================================================================
    // P0-3: Idle owned ExecutionContext unmount & releaseState residual drain
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p0_3_lazyOwnedExecutionContextIsUnmountedWhileIdleAndResidualEntriesDrainOnRelease() throws Exception {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = dummyServer;
        CommandSourceStack baseSource = makeBaseSource(
                level, dummyServer, CommandSource.NULL, LevelBasedPermissionSet.OWNER, true, "IdleCtxTest");

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        AtomicReference<ExecutionContext<CommandSourceStack>> mountedDuringCmd = new AtomicReference<>();
        dispatcher.register(LiteralArgumentBuilder.<CommandSourceStack>literal("probe_ctx")
                .executes(c -> {
                    mountedDuringCmd.set(ServerJitManager.currentVanillaExecutionContext());
                    return 7;
                }));
        ParseResults<CommandSourceStack> parsed = dispatcher.parse("probe_ctx", baseSource);
        ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build("probe_ctx")).orElseThrow();
        BuildContexts.Unbound<CommandSourceStack> unbound = new BuildContexts.Unbound<>("probe_ctx", chain);
        VanillaCommandPayload payload = VanillaCommandPayload.forPlain(unbound, chain, "probe_ctx");

        assertNull(ServerJitManager.currentVanillaExecutionContext());

        AtomicBoolean residualRewardRan = new AtomicBoolean(false);
        JitExecState state = mgr.borrowState(level, baseSource, null);
        try {
            CommandDispatchRuntimeOps.invokeVanillaAction(state, level, payload, false);

            assertTrue(state.lastSuccess);
            assertEquals(7, state.lastResult);
            assertNotNull(state.executionContext, "Active state should lazily acquire an owned ExecutionContext");
            assertSame(state.executionContext, mountedDuringCmd.get(),
                    "Owned ExecutionContext MUST be mounted during active watermark drain");
            assertNull(ServerJitManager.currentVanillaExecutionContext(),
                    "P0-3: Idle owned ExecutionContext MUST be unmounted immediately when returning to JIT bytecode!");

            // Simulate a residual queued entry (e.g. advancement reward) sitting on the owned context
            ExecutionContext<CommandSourceStack> owned = (ExecutionContext<CommandSourceStack>) state.executionContext;
            owned.queueNext(new CommandQueueEntry<>(
                    new Frame(0, CommandResultCallback.EMPTY, () -> {}),
                    (c, f) -> residualRewardRan.set(true)));
        } finally {
            mgr.releaseState(state, null);
        }

        assertTrue(residualRewardRan.get(),
                "P0-3: ServerJitManager.releaseState MUST drain residual queued entries before closing owned ExecutionContext!");
        assertNull(ServerJitManager.currentVanillaExecutionContext(),
                "CURRENT_EXECUTION_CONTEXT must remain cleanly restored to null after releaseState");
    }

    // =========================================================================
    // P0-9: Wildcard '*' score holder expansion & multi-target SET/ADD/SUB sum
    // =========================================================================

    @Test
    void p0_9_wildcardScoreHolderExpandsTrackedPlayersAndAccumulatesSumForSetAddSub() {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerScoreboard sb = new ServerScoreboard(dummyServer);
        Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        ScoreHolder alice = ScoreHolder.forNameOnly("Alice");
        ScoreHolder bob = ScoreHolder.forNameOnly("Bob");
        ScoreHolder carol = ScoreHolder.forNameOnly("Carol");
        sb.getOrCreatePlayerScore(alice, pts).set(10);
        sb.getOrCreatePlayerScore(bob, pts).set(20);
        sb.getOrCreatePlayerScore(carol, pts).set(30);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = dummyServer;
        level.stubScoreboard = sb;

        com.mcfjit.ir.model.ScoreHolder wildcard = new com.mcfjit.ir.model.ScoreHolder.Named("*");
        List<ScoreHolder> resolved = ScoreRuntimeOps.resolveScoreHolders(wildcard, level, null, 0, 0, 0, null, List.of());
        assertEquals(3, resolved.size(), "Wildcard '*' MUST expand to all tracked players");
        assertTrue(resolved.stream().noneMatch(h -> "*".equals(h.getScoreboardName())),
                "Wildcard '*' MUST NOT resolve to literal fake player '*'");

        ScoreSlot wildcardSlot = new ScoreSlot(wildcard, "pts", true);
        JitExecState state = new JitExecState();

        // ADD 2 to (10, 20, 30) -> (12, 22, 32), sum = 66
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                wildcardSlot, ScoreArithKind.ADD.ordinal(), Expr.Const.ofInt(2), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(66, state.lastResult, "ADD across 3 targets MUST return sum (12+22+32=66)");
        assertEquals(12, sb.getPlayerScoreInfo(alice, pts).value());
        assertEquals(22, sb.getPlayerScoreInfo(bob, pts).value());
        assertEquals(32, sb.getPlayerScoreInfo(carol, pts).value());
        assertNull(sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("*"), pts),
                "Literal '*' fake player MUST NOT be created on scoreboard");

        // SUB 4 from (12, 22, 32) -> (8, 18, 28), sum = 54
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                wildcardSlot, ScoreArithKind.SUB.ordinal(), Expr.Const.ofInt(4), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(54, state.lastResult, "SUB across 3 targets MUST return sum (8+18+28=54)");

        // SET 5 on all 3 targets -> (5, 5, 5), sum = 15
        ScoreRuntimeOps.scoreOpComplex(state, level, null, 0, 0, 0,
                wildcardSlot, ScoreArithKind.SET.ordinal(), Expr.Const.ofInt(5), null, List.of());
        assertTrue(state.lastSuccess);
        assertEquals(15, state.lastResult, "SET across 3 targets MUST return sum (5*3=15)");
        assertEquals(5, sb.getPlayerScoreInfo(alice, pts).value());
        assertEquals(5, sb.getPlayerScoreInfo(bob, pts).value());
        assertEquals(5, sb.getPlayerScoreInfo(carol, pts).value());
    }

    // =========================================================================
    // P0-10: EntityRuntimeOps.resolveItemPredicate works cleanly on MC 26.4.1+
    // =========================================================================

    @Test
    void p0_10_resolveItemPredicateMatchesRealItemStackWithoutClassCastException() {
        StubServer server = alloc(StubServer.class);
        RegistryAccess frozen = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        server.reloadableHolder = new ReloadableServerRegistries.Holder(frozen);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        server.stubOverworld = level;
        setField(server, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));

        Predicate<ItemStack> diamondPred = EntityRuntimeOps.resolveItemPredicate(level, "minecraft:diamond");
        assertNotNull(diamondPred);
        assertTrue(diamondPred.test(new ItemStack(Items.DIAMOND)),
                "resolveItemPredicate('minecraft:diamond') MUST match Items.DIAMOND");
        assertFalse(diamondPred.test(new ItemStack(Items.STICK)),
                "resolveItemPredicate('minecraft:diamond') MUST reject Items.STICK");

        // Also test fallback when server has no reloadableRegistries/overworld
        Mc12111RuntimeOps.clearCaches();
        StubLevel standaloneLevel = alloc(StubLevel.class);
        Predicate<ItemStack> ironPred = EntityRuntimeOps.resolveItemPredicate(standaloneLevel, "minecraft:iron_ingot");
        assertTrue(ironPred.test(new ItemStack(Items.IRON_INGOT)),
                "resolveItemPredicate('minecraft:iron_ingot') MUST match Items.IRON_INGOT");
        assertFalse(ironPred.test(new ItemStack(Items.DIAMOND)));
    }

    // =========================================================================
    // P0-11: nativeExprRequiresOrigin detects Expr.Load(CTX_X/Y/Z) & Expr.Vec3
    // =========================================================================

    @Test
    void p0_11_nativeExprRequiresOriginDetectsCtxLoadAndVec3() {
        Expr loadX = new Expr.Load(new StateLoc.Ctx(StateLoc.CtxSlot.X), ValueType.DOUBLE);
        Expr loadY = new Expr.Load(new StateLoc.Ctx(StateLoc.CtxSlot.Y), ValueType.DOUBLE);
        Expr loadZ = new Expr.Load(new StateLoc.Ctx(StateLoc.CtxSlot.Z), ValueType.DOUBLE);
        Expr loadYaw = new Expr.Load(new StateLoc.Ctx(StateLoc.CtxSlot.YAW), ValueType.DOUBLE);

        assertTrue(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(loadX));
        assertTrue(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(loadY));
        assertTrue(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(loadZ));
        assertTrue(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(
                new Expr.InRange(loadY, new ScoreRange(0, 64))));
        assertTrue(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(
                new Expr.Vec3(Expr.Const.ofDouble(0), loadY, Expr.Const.ofDouble(0))));

        assertFalse(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(loadYaw));
        assertFalse(McfJitPredicateFastPathProvider.nativeExprRequiresOrigin(
                new Expr.Vec3(Expr.Const.ofDouble(1), Expr.Const.ofDouble(2), Expr.Const.ofDouble(3))));
    }

    // =========================================================================
    // P0-12: Re-entrant TL_STATE preservation in McfJitPredicateFastPathProvider
    // =========================================================================

    @Test
    void p0_12_reentrantPredicateFastPathPreservesOuterLootContextAndScrubsOnOutermostExit() throws Exception {
        FrontendOps.ensureRegistered();
        StubServer server = alloc(StubServer.class);
        server.reloadableHolder = new ReloadableServerRegistries.Holder(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        level.raining = true;

        LootContext outerCtx = makeLootContext(level, new Vec3(1, 2, 3));
        LootContext innerCtx = makeLootContext(level, new Vec3(9, 8, 7));

        McfJitPredicateFastPathProvider provider = new McfJitPredicateFastPathProvider();
        provider.setHotThreshold(1);

        // Compile inner & outer bytecode expressions directly using PredicateBytecodeCompiler
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(ServerJitManager.ABI);
        AtomicReference<LootContext> observedInner = new AtomicReference<>();
        AtomicReference<LootContext> observedOuterAfterInner = new AtomicReference<>();

        LootItemCondition innerLeaf = makeProxyCondition(ctx -> {
            observedInner.set(ctx);
            return ctx == innerCtx;
        });
        LootItemCondition innerKey = WeatherCheck.weather().setRaining(true).build();
        HiddenClassLoader.LoadedClass innerLoaded = compiler.compileAndLoad("test_inner_reentrant",
                new Expr.Query(FrontendOps.PRED_RESIDUAL_COND, List.of(Expr.Const.ofObj(innerLeaf))));

        // Install inner directly into provider cache
        installCompiledSlotForTest(provider, innerKey, innerLoaded);

        LootItemCondition outerLeaf1 = makeProxyCondition(ctx -> {
            assertSame(outerCtx, ctx, "Outer leaf 1 must see outerCtx");
            Boolean innerRes = provider.tryEvaluate(innerKey, innerCtx);
            assertEquals(Boolean.TRUE, innerRes, "Nested compiled predicate must evaluate cleanly");
            return true;
        });
        LootItemCondition outerLeaf2 = makeProxyCondition(ctx -> {
            observedOuterAfterInner.set(ctx);
            return ctx == outerCtx;
        });
        LootItemCondition outerKey = WeatherCheck.weather().setRaining(false).build();
        Expr outerExpr = new Expr.Binary(
                Expr.BinaryOp.AND,
                new Expr.Query(FrontendOps.PRED_RESIDUAL_COND, List.of(Expr.Const.ofObj(outerLeaf1))),
                new Expr.Query(FrontendOps.PRED_RESIDUAL_COND, List.of(Expr.Const.ofObj(outerLeaf2))),
                ValueType.BOOL
        );
        HiddenClassLoader.LoadedClass outerLoaded = compiler.compileAndLoad("test_outer_reentrant", outerExpr);
        installCompiledSlotForTest(provider, outerKey, outerLoaded);

        Boolean result = provider.tryEvaluate(outerKey, outerCtx);
        assertEquals(Boolean.TRUE, result,
                "Outer predicate MUST succeed: outerLeaf2 MUST still receive outerCtx after inner predicate exits!");
        assertSame(innerCtx, observedInner.get());
        assertSame(outerCtx, observedOuterAfterInner.get(),
                "P0-12: Inner compiled predicate exit MUST restore outer lootContext, never null it!");
        assertEquals(2L, provider.fastPathHits());

        // Verify outermost exit scrubbed TL_STATE completely
        @SuppressWarnings("unchecked")
        ThreadLocal<?> tl = (ThreadLocal<?>) getField(null, McfJitPredicateFastPathProvider.class, "TL_STATE");
        Object tls = tl.get();
        JitExecState execState = (JitExecState) getField(tls, tls.getClass(), "execState");
        assertNull(execState.lootContext, "Outermost predicate exit MUST scrub lootContext");
        assertNull(execState.runtimeHost, "Outermost predicate exit MUST scrub runtimeHost");
    }

    @SuppressWarnings("unchecked")
    private static void installCompiledSlotForTest(
            McfJitPredicateFastPathProvider provider,
            LootItemCondition keyCond,
            HiddenClassLoader.LoadedClass loaded
    ) throws Exception {
        Class<?> keyCls = Class.forName("com.mcfjit.fabric12111.McfJitPredicateFastPathProvider$IdentityKey");
        Constructor<?> keyCtor = keyCls.getDeclaredConstructor(LootItemCondition.class);
        keyCtor.setAccessible(true);
        Object idKey = keyCtor.newInstance(keyCond);

        Class<?> slotCls = Class.forName("com.mcfjit.fabric12111.McfJitPredicateFastPathProvider$ConditionSlot");
        Constructor<?> slotCtor = slotCls.getDeclaredConstructor();
        slotCtor.setAccessible(true);
        Object slot = slotCtor.newInstance();

        Class<?> enumCls = Class.forName("com.mcfjit.fabric12111.McfJitPredicateFastPathProvider$SlotState");
        Object compiledState = Enum.valueOf((Class<Enum>) enumCls, "COMPILED");
        setField(slot, slotCls, "state", compiledState);
        setField(slot, slotCls, "loadedClass", loaded);
        setField(slot, slotCls, "usesOrigin", false);
        setField(slot, slotCls, "usesThisEntity", false);

        Object cache = getField(provider, McfJitPredicateFastPathProvider.class, "cache");
        Method put = cache.getClass().getMethod("put", Object.class, Object.class);
        put.invoke(cache, idKey, slot);
    }

    private static LootItemCondition makeProxyCondition(Predicate<LootContext> fn) {
        return (LootItemCondition) java.lang.reflect.Proxy.newProxyInstance(
                LootItemCondition.class.getClassLoader(),
                new Class<?>[]{LootItemCondition.class},
                (proxy, method, args) -> {
                    if ("test".equals(method.getName()) && args != null && args.length == 1) {
                        return fn.test((LootContext) args[0]);
                    }
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("toString".equals(method.getName())) return "ProxyCondition";
                    return null;
                });
    }

    // =========================================================================
    // P0-13: `/return fail` and `/return 0` in executeFunctionOnSharedContext
    // =========================================================================

    @Test
    void p0_13_executeFunctionOnSharedContextPropagatesReturnFailAndReturnZeroWithoutFalseReturn() {
        StubLevel level = alloc(StubLevel.class);
        CommandSourceStack baseSource = makeBaseSource(
                level, null, CommandSource.NULL, LevelBasedPermissionSet.OWNER, true, "ReturnTest");

        try (ExecutionContext<CommandSourceStack> sharedCtx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE)) {
            // 1. `/return fail` -> ok=false, value=0 -> MUST set hasReturned=true!
            JitExecState failState = new JitExecState();
            failState.reset(100, 100, false);
            failState.baseSource = baseSource;
            failState.executionContext = sharedCtx;
            PlainTextFunction<CommandSourceStack> returnFailFn = new PlainTextFunction<>(
                    Identifier.fromNamespaceAndPath("demo", "ret_fail"),
                    List.of((source, ctx, frame) -> {
                        frame.returnFailure();
                        frame.discard();
                    }));
            CommandDispatchRuntimeOps.executeFunctionOnSharedContext(
                    failState, level, null, 0, 0, 0, 0, 0, 0, returnFailFn);
            assertTrue(failState.hasReturned, "P0-13: /return fail MUST set state.hasReturned = true");
            assertFalse(failState.returnSuccess, "/return fail MUST set returnSuccess = false");
            assertEquals(0, failState.returnValue, "/return fail MUST set returnValue = 0");
            assertFalse(failState.lastSuccess);
            assertEquals(0, failState.lastResult);

            // 2. `/return 0` -> ok=true, value=0 -> MUST set hasReturned=true!
            JitExecState zeroState = new JitExecState();
            zeroState.reset(100, 100, false);
            zeroState.baseSource = baseSource;
            zeroState.executionContext = sharedCtx;
            PlainTextFunction<CommandSourceStack> returnZeroFn = new PlainTextFunction<>(
                    Identifier.fromNamespaceAndPath("demo", "ret_zero"),
                    List.of((source, ctx, frame) -> {
                        frame.returnSuccess(0);
                        frame.discard();
                    }));
            CommandDispatchRuntimeOps.executeFunctionOnSharedContext(
                    zeroState, level, null, 0, 0, 0, 0, 0, 0, returnZeroFn);
            assertTrue(zeroState.hasReturned, "/return 0 MUST set state.hasReturned = true");
            assertTrue(zeroState.returnSuccess);
            assertEquals(0, zeroState.returnValue);

            // 3. Normal function with NO `/return` (only inner command callback) -> MUST keep hasReturned=false!
            JitExecState noRetState = new JitExecState();
            noRetState.reset(100, 100, false);
            noRetState.baseSource = baseSource;
            noRetState.executionContext = sharedCtx;
            PlainTextFunction<CommandSourceStack> noRetFn = new PlainTextFunction<>(
                    Identifier.fromNamespaceAndPath("demo", "no_ret"),
                    List.of((source, ctx, frame) -> source.callback().onSuccess(99)));
            CommandDispatchRuntimeOps.executeFunctionOnSharedContext(
                    noRetState, level, null, 0, 0, 0, 0, 0, 0, noRetFn);
            assertFalse(noRetState.hasReturned,
                    "Function without /return MUST NOT set hasReturned=true from inner command callbacks!");
        }
    }

    // =========================================================================
    // P0-14: MixinFunctionCommand validates macro params BEFORE ci.cancel()
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p0_14_mixinFunctionCommandDoesNotCancelVanillaWhenMacroArgsAreNullOrMissing() throws Exception {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);
        ResourceId rid = ResourceId.parse("demo:req_params");
        var parser = new com.mcfjit.ir.parser.McFunctionParser();
        com.mcfjit.ir.model.IrPack pack = com.mcfjit.ir.model.IrPack.builder()
                .objectiveKind("obj", com.mcfjit.ir.model.ObjectiveKind.DUMMY)
                .addFunction(parser.parseFunction(rid,
                        "$scoreboard players set #a obj $(a)\n$scoreboard players set #b obj $(b)",
                        Map.of("obj", com.mcfjit.ir.model.ObjectiveKind.DUMMY)))
                .build();
        mgr.runtime().reload(com.mcfjit.runtime.LazyFunctionProvider.fromStaticPack(pack));

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = dummyServer;
        CommandSourceStack css = makeBaseSource(
                level, dummyServer, CommandSource.NULL, LevelBasedPermissionSet.OWNER, true, "MacroTest");

        MacroFunction<CommandSourceStack> mf = alloc(MacroFunction.class);
        Identifier macroId = Identifier.fromNamespaceAndPath("demo", "req_params");
        setField(mf, MacroFunction.class, "id", macroId);
        setField(mf, MacroFunction.class, "parameters", List.of("a", "b"));
        setField(mf, MacroFunction.class, "entries", List.of());

        List<EntryAction<CommandSourceStack>> queued = new ArrayList<>();
        ExecutionControl<CommandSourceStack> control = new ExecutionControl<>() {
            @Override public void queueNext(EntryAction<CommandSourceStack> action) { queued.add(action); }
            @Override public void tracer(net.minecraft.commands.execution.TraceCallbacks tracer) {}
            @Override public net.minecraft.commands.execution.TraceCallbacks tracer() { return null; }
            @Override public Frame currentFrame() { return new Frame(0, CommandResultCallback.EMPTY, () -> {}); }
        };

        Method intercept = Arrays.stream(MixinFunctionCommand.class.getDeclaredMethods())
                .filter(m -> m.getName().equals("mcfjit$interceptFunctionCommand"))
                .findFirst()
                .orElseThrow();
        intercept.setAccessible(true);

        // 1. arguments == null -> MUST NOT cancel Vanilla!
        CallbackInfo ciNull = new CallbackInfo("instantiateAndQueueFunctions", true);
        invokeMixinFunctionCommand(intercept, null, control, css, mf, macroId, CommandResultCallback.EMPTY, false, ciNull);
        assertFalse(ciNull.isCancelled(), "P0-14: null macro arguments MUST NOT cancel Vanilla!");
        assertTrue(queued.isEmpty());

        // 2. arguments missing required param 'b' -> MUST NOT cancel Vanilla!
        CompoundTag partial = new CompoundTag();
        partial.putInt("a", 1);
        CallbackInfo ciMissing = new CallbackInfo("instantiateAndQueueFunctions", true);
        invokeMixinFunctionCommand(intercept, partial, control, css, mf, macroId, CommandResultCallback.EMPTY, false, ciMissing);
        assertFalse(ciMissing.isCancelled(), "P0-14: missing required macro param MUST NOT cancel Vanilla!");
        assertTrue(queued.isEmpty());

        // 3. Complete args stay in Vanilla while cold (< t1Threshold), then intercept cleanly once warm!
        CompoundTag complete = new CompoundTag();
        complete.putInt("a", 1);
        complete.putInt("b", 2);
        int threshold = ServerJitManager.T1_THRESHOLD;
        for (int i = 1; i < threshold; i++) {
            CallbackInfo ciCold = new CallbackInfo("instantiateAndQueueFunctions", true);
            invokeMixinFunctionCommand(intercept, complete, control, css, mf, macroId, CommandResultCallback.EMPTY, false, ciCold);
            assertFalse(ciCold.isCancelled(), "MC26-H3: cold macro call #" + i + " should stay in Vanilla");
            assertTrue(queued.isEmpty());
        }
        CallbackInfo ciComplete = new CallbackInfo("instantiateAndQueueFunctions", true);
        invokeMixinFunctionCommand(intercept, complete, control, css, mf, macroId, CommandResultCallback.EMPTY, false, ciComplete);
        assertTrue(ciComplete.isCancelled(), "Warm complete macro arguments should be intercepted by JIT");
        assertEquals(1, queued.size());

        // 4. Even after compiling to TIER_1, null / missing params MUST STILL NOT cancel Vanilla!
        CallbackInfo ciNullWarm = new CallbackInfo("instantiateAndQueueFunctions", true);
        invokeMixinFunctionCommand(intercept, null, control, css, mf, macroId, CommandResultCallback.EMPTY, false, ciNullWarm);
        assertFalse(ciNullWarm.isCancelled(), "P0-14: null macro arguments MUST NOT cancel Vanilla even when compiled!");
        CallbackInfo ciMissingWarm = new CallbackInfo("instantiateAndQueueFunctions", true);
        invokeMixinFunctionCommand(intercept, partial, control, css, mf, macroId, CommandResultCallback.EMPTY, false, ciMissingWarm);
        assertFalse(ciMissingWarm.isCancelled(), "P0-14: missing macro param MUST NOT cancel Vanilla even when compiled!");
    }

    private static void invokeMixinFunctionCommand(
            Method m,
            CompoundTag args,
            ExecutionControl<CommandSourceStack> control,
            CommandSourceStack source,
            CommandFunction<CommandSourceStack> fn,
            Identifier id,
            CommandResultCallback cb,
            boolean isReturn,
            CallbackInfo ci
    ) throws Exception {
        //? if >=26.4 {
        m.invoke(null, args, control, source, fn, id, cb, isReturn, ci);
        //? } else {
        //m.invoke(null, args, control, new CommandDispatcher<CommandSourceStack>(), source, fn, id, cb, isReturn, ci);
        //? }
    }

    // =========================================================================
    // P0-15: PredicateRuntimeBridge.evalPredicateById cycle guard
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p0_15_evalPredicateByIdGuardsCyclesViaLootContextVisitedElementsAndPopsCleanly() {
        StubServer server = alloc(StubServer.class);
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;

        ResourceId cyclicRid = ResourceId.parse("demo:cyclic_pred");
        ResourceKey<LootItemCondition> predKey = ResourceKey.create(
                Registries.PREDICATE, Identifier.fromNamespaceAndPath("demo", "cyclic_pred"));

        JitExecState state = new JitExecState();
        AtomicInteger testCalls = new AtomicInteger(0);
        AtomicBoolean recursiveResult = new AtomicBoolean(true);
        LootItemCondition cyclicCond = makeProxyCondition(ctx -> {
            int n = testCalls.incrementAndGet();
            if (n > 5) {
                throw new AssertionError("Infinite recursion — cycle guard failed!");
            }
            boolean inner = PredicateRuntimeBridge.evalPredicateById(state, level, null, 0, 0, 0, cyclicRid);
            recursiveResult.set(inner);
            return inner;
        });

        Holder.Reference<LootItemCondition> ref = Holder.Reference.createStandAlone(null, predKey);
        try {
            Method bindValue = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
            bindValue.setAccessible(true);
            bindValue.invoke(ref, cyclicCond);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        HolderLookup.RegistryLookup<LootItemCondition> predLookup =
                (HolderLookup.RegistryLookup<LootItemCondition>) java.lang.reflect.Proxy.newProxyInstance(
                        HolderLookup.RegistryLookup.class.getClassLoader(),
                        new Class<?>[]{HolderLookup.RegistryLookup.class},
                        (proxy, method, args) -> {
                            if ("get".equals(method.getName()) && args != null && args.length == 1
                                    && predKey.equals(args[0])) {
                                return Optional.of(ref);
                            }
                            return Optional.empty();
                        });

        HolderLookup.Provider provider = (HolderLookup.Provider) java.lang.reflect.Proxy.newProxyInstance(
                HolderLookup.Provider.class.getClassLoader(),
                new Class<?>[]{HolderLookup.Provider.class},
                (proxy, method, args) -> {
                    if ("lookup".equals(method.getName()) && args != null && args.length == 1
                            && Registries.PREDICATE.equals(args[0])) {
                        return Optional.of(predLookup);
                    }
                    return Optional.empty();
                });

        server.reloadableHolder = new ReloadableServerRegistries.Holder(provider);
        LootContext passthrough = makeLootContext(level, Vec3.ZERO);
        state.lootContext = passthrough;

        boolean result = PredicateRuntimeBridge.evalPredicateById(state, level, null, 0, 0, 0, cyclicRid);
        assertFalse(result, "Cyclic predicate MUST terminate cleanly and return false");
        assertFalse(recursiveResult.get(), "Inner cyclic re-entry MUST be blocked by pushVisitedElement");
        assertEquals(1, testCalls.get(), "Cycle guard MUST invoke cyclic condition exactly once");
        assertFalse(passthrough.hasVisitedElement(LootContext.createVisitedEntry(cyclicCond)),
                "popVisitedElement MUST clean up visited set in finally");
    }

    // =========================================================================
    // P1-1: Mc26ArgUnpacker.unpackBlockPredicateResult via declared fields
    // =========================================================================

    @Test
    void p1_1_unpackBlockPredicateResultReadsDeclaredFieldsAcrossAllMc26Versions() throws Exception {
        Class<?> blockPredCls = Class.forName("net.minecraft.commands.arguments.blocks.BlockPredicateArgument$BlockPredicate");
        Constructor<?> blockCtor = blockPredCls.getDeclaredConstructor(BlockState.class, Set.class, CompoundTag.class);
        blockCtor.setAccessible(true);

        // 1. BlockPredicate without NBT -> unpacks cleanly!
        BlockPredicateArgument.Result stonePred = (BlockPredicateArgument.Result)
                blockCtor.newInstance(Blocks.STONE.defaultBlockState(), Set.<Property<?>>of(), null);
        BlockMatcher unpackedStone = Mc26ArgUnpacker.DEFAULT.unpackBlockMatcher(stonePred);
        assertNotNull(unpackedStone, "P1-1: BlockPredicate without NBT MUST unpack on 26.1.2, 26.3, AND 26.4.1!");
        assertFalse(unpackedStone.isTag());
        assertEquals(ResourceId.parse("minecraft:stone"), unpackedStone.blockId());

        // 2. BlockPredicate with NBT -> fail-closed (null)!
        CompoundTag nbt = new CompoundTag();
        nbt.putInt("x", 1);
        BlockPredicateArgument.Result stoneWithNbt = (BlockPredicateArgument.Result)
                blockCtor.newInstance(Blocks.STONE.defaultBlockState(), Set.<Property<?>>of(), nbt);
        assertNull(Mc26ArgUnpacker.DEFAULT.unpackBlockMatcher(stoneWithNbt),
                "BlockPredicate with NBT MUST fail closed (null)");

        // 3. TagPredicate without NBT -> unpacks cleanly!
        Class<?> tagPredCls = Class.forName("net.minecraft.commands.arguments.blocks.BlockPredicateArgument$TagPredicate");
        Constructor<?> tagCtor = tagPredCls.getDeclaredConstructor(HolderSet.class, Map.class, CompoundTag.class);
        tagCtor.setAccessible(true);

        HolderSet.Named<Block> logsTag = HolderSet.emptyNamed(BuiltInRegistries.BLOCK, BlockTags.LOGS);
        BlockPredicateArgument.Result tagPred = (BlockPredicateArgument.Result)
                tagCtor.newInstance(logsTag, Map.of("axis", "y"), null);
        BlockMatcher unpackedTag = Mc26ArgUnpacker.DEFAULT.unpackBlockMatcher(tagPred);
        assertNotNull(unpackedTag, "P1-1: TagPredicate without NBT MUST unpack on 26.1.2, 26.3, AND 26.4.1!");
        assertTrue(unpackedTag.isTag());
        assertEquals(ResourceId.parse("minecraft:logs"), unpackedTag.blockId());
        assertEquals(Map.of("axis", "y"), unpackedTag.stateProps());

        // 4. TagPredicate with NBT -> fail-closed (null)!
        BlockPredicateArgument.Result tagWithNbt = (BlockPredicateArgument.Result)
                tagCtor.newInstance(logsTag, Map.of(), nbt);
        assertNull(Mc26ArgUnpacker.DEFAULT.unpackBlockMatcher(tagWithNbt),
                "TagPredicate with NBT MUST fail closed (null)");
    }

    // =========================================================================
    // P1-4: Mc26FunctionLifter macro parameter alignment & TemplateCommand selector capture
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void p1_4_liftMacroFunctionAlignsDeclaredParameterOrderAndCapturesTemplateCommandSelectors() throws Exception {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        LiteralCommandNode<CommandSourceStack> rootExec = dispatcher.register(
                LiteralArgumentBuilder.<CommandSourceStack>literal("execute"));
        LiteralArgumentBuilder<CommandSourceStack> execBuilder = LiteralArgumentBuilder.literal("execute");
        execBuilder.then(LiteralArgumentBuilder.<CommandSourceStack>literal("as")
                .then(RequiredArgumentBuilder.<CommandSourceStack, Object>argument("targets", (com.mojang.brigadier.arguments.ArgumentType) EntityArgument.entities())
                        .fork(rootExec, c -> List.of(c.getSource()))));
        execBuilder.then(LiteralArgumentBuilder.<CommandSourceStack>literal("run")
                .redirect(dispatcher.getRoot()));
        dispatcher.register(execBuilder);
        dispatcher.register(LiteralArgumentBuilder.<CommandSourceStack>literal("scoreboard")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("players")
                        .then(LiteralArgumentBuilder.<CommandSourceStack>literal("set")
                                .then(RequiredArgumentBuilder.<CommandSourceStack, Object>argument("targets", (com.mojang.brigadier.arguments.ArgumentType) ScoreHolderArgument.scoreHolders())
                                        .then(RequiredArgumentBuilder.<CommandSourceStack, Object>argument("objective", (com.mojang.brigadier.arguments.ArgumentType) ObjectiveArgument.objective())
                                                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("score", IntegerArgumentType.integer())
                                                        .executes(c -> 1)))))));

        StubServer server = alloc(StubServer.class);
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = server;
        server.stubOverworld = level;
        server.reloadableHolder = new ReloadableServerRegistries.Holder(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        net.minecraft.server.ServerFunctionManager fnMgr = alloc(net.minecraft.server.ServerFunctionManager.class);
        setField(fnMgr, net.minecraft.server.ServerFunctionManager.class, "server", server);
        server.stubFunctions = fnMgr;
        //? if >=26.4 {
        Commands cmds = alloc(Commands.class);
        setField(cmds, Commands.class, "parseBox", ParseBox.fromFullTree(dispatcher));
        server.stubCommands = cmds;
        //? } else {
        //Commands cmds = alloc(Commands.class);
        //setField(cmds, Commands.class, "dispatcher", dispatcher);
        //server.stubCommands = cmds;
        //? }

        // Build MacroFunction with declared parameters ["first", "second", "unused"]
        // including a PlainTextEntry with static EntitySelector @e[tag=boss] and MacroEntries
        // referencing $(second) and $(first), leaving "unused" unreferenced!
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                LevelBasedPermissionSet.OWNER, Component.literal("Test"), server);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
        //        LevelBasedPermissionSet.OWNER, "Test", Component.literal("Test"), server, null);
        //? }
        //? if >=26.4 {
        Object parseSrc = new net.minecraft.commands.ParseContext.Simple(
                css.permissions(),
                server.reloadableHolder.lookup(),
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
                net.minecraft.commands.arguments.ValidationWrapper.Provider.IMMEDIATE);
        var parsedPlain = ((CommandDispatcher<Object>) (CommandDispatcher<?>) dispatcher)
                .parse("execute as @e[tag=boss] run scoreboard players set @s pts 1", parseSrc);
        //? } else {
        //var parsedPlain = dispatcher.parse("execute as @e[tag=boss] run scoreboard players set @s pts 1", css);
        //? }
        var plainChain = (ContextChain<CommandSourceStack>) (ContextChain<?>) ContextChain.tryFlatten(
                parsedPlain.getContext().build("execute as @e[tag=boss] run scoreboard players set @s pts 1")).orElseThrow();
        var plainAction = new BuildContexts.Unbound<>("execute as @e[tag=boss] run scoreboard players set @s pts 1", plainChain);
        Class<?> plainEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$PlainTextEntry");
        Object entry0 = alloc(plainEntryCls);
        setField(entry0, plainEntryCls, "compiledAction", plainAction);

        Class<?> macroEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$MacroEntry");
        Object entry1 = alloc(macroEntryCls);
        setField(entry1, macroEntryCls, "template",
                StringTemplate.fromString("execute as @e[tag=boss] run scoreboard players set @s pts $(second)"));
        Object entry2 = alloc(macroEntryCls);
        setField(entry2, macroEntryCls, "template",
                StringTemplate.fromString("scoreboard players set #a pts $(first)"));

        MacroFunction<CommandSourceStack> mf = alloc(MacroFunction.class);
        setField(mf, MacroFunction.class, "id", Identifier.fromNamespaceAndPath("demo", "ordered_macro"));
        setField(mf, MacroFunction.class, "parameters", List.of("first", "second", "unused"));
        setField(mf, MacroFunction.class, "entries", List.of(entry0, entry1, entry2));

        BrigadierToIrLifter.LiftOptions opts = new BrigadierToIrLifter.LiftOptions(
                Map.of("pts", ObjectiveKind.DUMMY), null, com.mcfjit.frontend.predicate.JsonPredicateLowerer.DEFAULT);
        IrFunction lifted = Mc26FunctionLifter.liftMacroFunction(
                ResourceId.parse("demo:ordered_macro"), mf, server, Mc26ArgUnpacker.DEFAULT, opts);

        assertNotNull(lifted);
        assertEquals(FunctionKind.STRUCTURED_MACRO, lifted.kind());
        List<String> paramNames = lifted.params().stream().map(MacroParamSchema::name).toList();
        assertEquals(List.of("first", "second", "unused"), paramNames,
                "P1-4: Lifted MacroFunction MUST align parameter order and completeness with MacroFunction.parameters!");

        // Verify PlainTextEntry selector capture preserved `@e[tag=boss]` on the ExecuteAs op!
        List<SelectorPlan> capturedPlans = new ArrayList<>();
        collectSelectorPlans(lifted.body(), capturedPlans);
        assertTrue(capturedPlans.stream().anyMatch(p ->
                        p.base() == SelectorPlan.SelectorBase.ALL_ENTITIES
                                && p.requiredTags().contains("boss")),
                "P1-4: PlainTextEntry selector capture MUST preserve @e[tag=boss], got: " + capturedPlans);
    }

    private static void collectSelectorPlans(Region region, List<SelectorPlan> out) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.ForEachEntity fe) {
                out.add(fe.selector());
                collectSelectorPlans(fe.body(), out);
            } else if (op instanceof IrOp.If ib) {
                collectSelectorPlans(ib.thenBody(), out);
                collectSelectorPlans(ib.elseBody(), out);
            } else if (op instanceof IrOp.CaptureResult cr) {
                collectSelectorPlans(cr.body(), out);
            } else if (op instanceof IrOp.Loop lp) {
                collectSelectorPlans(lp.body(), out);
            }
        }
    }
}
