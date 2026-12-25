package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.Command;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
//? }
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.CustomCommandExecutor;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Battle C2 &amp; Battle C3 integration &amp; soundness tests for MC 26.1.2 / 26.3 / 26.4.1:
 * <ol>
 *   <li>Single-allocation {@link CommandSourceStack} construction parity with chained {@code with*}
 *       (including {@code NamesProvider} on {@code >=26.3} and {@code textName}/{@code displayName}
 *       on {@code <26.3})</li>
 *   <li>{@link CommandDispatchRuntimeOps.ReusableStepCallback} &amp;
 *       {@link CommandDispatchRuntimeOps.ReusableReturnControl} preserved across {@link JitExecState#scrub()}
 *       with zero retained {@code targetCtx}, and cleared on {@link JitExecState#releaseAll()}</li>
 *   <li>Expanded {@code DIRECT_LEAF_SAFE_ROOTS} + watermark-guarded direct-leaf dispatch draining
 *       advancement-reward entries strictly above watermark</li>
 *   <li>Stage 1 {@code pCount == 1} &amp; {@code pCount == 2} macros entering per-callsite
 *       Packrat Tier-4 {@code Tier4FusedMacroLine} on {@link CommandDispatchRuntimeOps.LinkedMacroSlot}</li>
 *   <li>Zero {@code caches.macroCommands} pollution on megamorphic macro lines + negative sentinel caching</li>
 *   <li>Mutable {@link CompoundTag} defensive copy safety in {@link Mc26ArgUnpacker#safeCachedArgValue}</li>
 * </ol>
 */
class MacroDispatchPerfC23Test {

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
        MinecraftServer stubServer;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
    }

    private static final class StubEntity extends Entity {
        String customText;
        Component customDisplay;

        StubEntity() {
            super(null, null);
        }

        @Override public Component getName() { return Component.literal(customText); }
        @Override public Component getDisplayName() { return customDisplay; }
        @Override public String getPlainTextName() { return customText; }
        @Override public Component getCustomName() { return null; }
        @Override protected void defineSynchedData(net.minecraft.network.syncher.SynchedEntityData.Builder b) {}
        @Override public boolean hurtServer(ServerLevel level, net.minecraft.world.damagesource.DamageSource src, float amt) { return false; }
        @Override protected void readAdditionalSaveData(net.minecraft.world.level.storage.ValueInput in) {}
        @Override protected void addAdditionalSaveData(net.minecraft.world.level.storage.ValueOutput out) {}
    }

    private static final class StubServer extends DedicatedServer {
        Commands stubCommands;
        ServerFunctionManager stubFunctions;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Commands getCommands() { return stubCommands; }
        @Override public ServerFunctionManager getFunctions() { return stubFunctions; }
        @Override public ReloadableServerRegistries.Holder reloadableRegistries() {
            return new ReloadableServerRegistries.Holder(RegistryAccess.EMPTY);
        }
    }

    private static final class StubFunctionManager extends ServerFunctionManager {
        CommandSourceStack gameLoopSender;

        StubFunctionManager() {
            super(null, null);
        }

        @Override public CommandSourceStack getGameLoopSender() { return gameLoopSender; }
    }

    private static CommandSourceStack makeBaseSource(
            ServerLevel level, MinecraftServer server, CommandSource sink, boolean silent
    ) {
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                sink,
                new Vec3(1.0, 64.0, 2.0),
                new Vec2(10.0f, 45.0f),
                level,
                LevelBasedPermissionSet.OWNER,
                Component.literal("BaseDisplay"),
                server
        );
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        sink,
        //        new Vec3(1.0, 64.0, 2.0),
        //        new Vec2(10.0f, 45.0f),
        //        level,
        //        LevelBasedPermissionSet.OWNER,
        //        "BaseSender",
        //        Component.literal("BaseDisplay"),
        //        server,
        //        null
        //);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    private static Commands buildStubCommands(Consumer<CommandDispatcher<CommandSourceStack>> registrar) {
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        registrar.accept(disp);
        Commands cmds = alloc(Commands.class);
        //? if >=26.4 {
        setField(cmds, Commands.class, "parseBox", ParseBox.fromFullTree(disp));
        //? } else {
        //setField(cmds, Commands.class, "dispatcher", disp);
        //? }
        return cmds;
    }

    // ---- 1. Single-Allocation CommandSourceStack Parity ----

    @Test
    void singleAllocCommandSourceStackMatchesChainedWithMethodsFieldForField() {
        StubServer srv = alloc(StubServer.class);
        StubLevel levelA = alloc(StubLevel.class);
        StubLevel levelB = alloc(StubLevel.class);
        levelA.stubServer = srv;
        levelB.stubServer = srv;

        List<Component> received = new ArrayList<>();
        CommandSource sink = new CommandSource() {
            @Override public void sendSystemMessage(Component msg) { received.add(msg); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };

        CommandSourceStack base = makeBaseSource(levelA, srv, sink, false);

        // 0 diffs -> returns base itself (zero allocation!)
        JitExecState st = new JitExecState();
        st.baseSource = base;
        CommandSourceStack same = CommandDispatchRuntimeOps.deriveSourceFromBase(
                st, levelA, null, 1.0, 64.0, 2.0, 45.0f, 10.0f, 0, CommandResultCallback.EMPTY);
        assertSame(base, same, "0 differing fields must return base without allocating");

        // Multi-field diff INCLUDING entity change -> single-alloc must match chained with* identically!
        StubEntity entity = alloc(StubEntity.class);
        entity.customText = "HeroName";
        entity.customDisplay = Component.literal("[Hero]");
        CommandResultCallback cb = (ok, res) -> {};

        CommandSourceStack actual = CommandDispatchRuntimeOps.deriveSourceFromBase(
                st, levelA, entity, 12.5, 70.0, -8.25, 180.0f, -30.0f, 1, cb);
        CommandSourceStack expected = base
                .withEntity(entity)
                .withPosition(new Vec3(12.5, 70.0, -8.25))
                .withRotation(new Vec2(-30.0f, 180.0f))
                .withAnchor(EntityAnchorArgument.Anchor.EYES)
                .withCallback(cb);

        assertSame(expected.getLevel(), actual.getLevel());
        assertSame(expected.getEntity(), actual.getEntity());
        assertEquals(expected.getPosition(), actual.getPosition());
        assertEquals(expected.getRotation().x, actual.getRotation().x);
        assertEquals(expected.getRotation().y, actual.getRotation().y);
        assertSame(expected.getAnchor(), actual.getAnchor());
        assertSame(expected.callback(), actual.callback());
        assertEquals(expected.getTextName(), actual.getTextName(), "textName must follow Vanilla withEntity");
        assertEquals(expected.getDisplayName(), actual.getDisplayName(), "displayName must follow Vanilla withEntity");
        assertEquals(expected.isSilent(), actual.isSilent());
        assertSame(expected.getServer(), actual.getServer());
        assertSame(expected.getSigningContext(), actual.getSigningContext());
        assertSame(expected.getChatMessageChainer(), actual.getChatMessageChainer());
        assertSame(getField(expected, CommandSourceStack.class, "source"),
                getField(actual, CommandSourceStack.class, "source"));
        assertEquals(expected.permissions(), actual.permissions());
        //? if >=26.3 {
        assertSame(getField(expected, CommandSourceStack.class, "namesProvider"),
                getField(actual, CommandSourceStack.class, "namesProvider"));
        //? }

        // Level change with identical (x, y, z) preserves exact target (x, y, z) without teleportation-scale drift!
        CommandSourceStack crossLevel = CommandDispatchRuntimeOps.deriveSourceFromBase(
                st, levelB, null, 1.0, 64.0, 2.0, 45.0f, 10.0f, 0, CommandResultCallback.EMPTY);
        assertSame(levelB, crossLevel.getLevel());
        assertEquals(new Vec3(1.0, 64.0, 2.0), crossLevel.getPosition());
        assertEquals(base.getTextName(), crossLevel.getTextName());
        assertEquals(base.getDisplayName(), crossLevel.getDisplayName());
    }

    // ---- 2. ReusableStepCallback & ReusableReturnControl Preserved Across Pool scrub() ----

    @Test
    void reusableCallbacksPreservedAcrossScrubWithZeroRetainedRefsAndClearedOnReleaseAll() {
        JitExecState st = new JitExecState();
        CommandDispatchRuntimeOps.ReusableStepCallback stepCb = new CommandDispatchRuntimeOps.ReusableStepCallback();
        CommandDispatchRuntimeOps.ReusableReturnControl retCtrl = new CommandDispatchRuntimeOps.ReusableReturnControl();
        ExecutionContext<CommandSourceStack> dummyCtx = new ExecutionContext<>(10, 10, InactiveProfiler.INSTANCE);
        try {
            stepCb.resetForUse();
            stepCb.onResult(true, 99);
            retCtrl.resetForUse(dummyCtx, 3);
            retCtrl.onResult(true, 7);
            retCtrl.didReturn = true;
            Frame f = retCtrl.frameForDepth(3);
            assertNotNull(f);

            st.reusableResultCallback = stepCb;
            st.reusableFrameControl = retCtrl;
            st.baseSource = new Object();
            st.executionContext = dummyCtx;

            st.scrub();

            assertSame(stepCb, st.reusableResultCallback,
                    "ReusableStepCallback must survive pool scrub()");
            assertSame(retCtrl, st.reusableFrameControl,
                    "ReusableReturnControl must survive pool scrub()");
            assertFalse(stepCb.active);
            assertFalse(stepCb.called);
            assertEquals(0, stepCb.value);
            assertFalse(retCtrl.active);
            assertNull(retCtrl.targetCtx, "scrub() must clear targetCtx via resetForPool()");
            assertFalse(retCtrl.didReturn);
            assertEquals(0, retCtrl.retValue);
            assertSame(f, retCtrl.frameForDepth(3), "Cached Frame (holding zero world/ctx refs) stays reused");
            assertNull(st.baseSource);
            assertNull(st.executionContext);

            st.releaseAll();
            assertNull(st.reusableResultCallback, "releaseAll() must drop ResettableCallback on teardown");
            assertNull(st.reusableFrameControl, "releaseAll() must drop ResettableCallback on teardown");
        } finally {
            dummyCtx.close();
        }
    }

    // ---- 3. Expanded Direct-Leaf Allowlist + Watermark-Guarded Direct-Leaf Dispatch ----

    @Test
    void watermarkDirectLeafDrainsAdvancementRewardsAboveWatermarkAndPreservesQuotaAndErrors() throws Exception {
        for (String safeRoot : List.of("schedule", "experience", "xp", "trigger", "tick", "stopwatch", "place")) {
            assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot(safeRoot + " arg"),
                    safeRoot + " must be in expanded DIRECT_LEAF_SAFE_ROOTS");
        }
        for (String unsafeRoot : List.of("gamemode", "defaultgamemode", "spectate")) {
            assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot(unsafeRoot + " arg"),
                    unsafeRoot + " must NOT be in DIRECT_LEAF_SAFE_ROOTS (triggers advancement rewards)");
        }

        Command<CommandSourceStack> noopCmd = c -> 1;
        CustomCommandExecutor.CommandAdapter<CommandSourceStack> customExec = (src, chain, mods, ctrl) -> {};
        assertEquals(CommandDispatchRuntimeOps.LEAF_WATERMARK,
                CommandDispatchRuntimeOps.classifyLeafMode("give @p diamond 1", noopCmd, true));
        assertEquals(CommandDispatchRuntimeOps.LEAF_WATERMARK,
                CommandDispatchRuntimeOps.classifyLeafMode("modleaf 123", noopCmd, true));
        assertEquals(CommandDispatchRuntimeOps.LEAF_NONE,
                CommandDispatchRuntimeOps.classifyLeafMode("execute if entity @s run say hi", noopCmd, false));
        assertEquals(CommandDispatchRuntimeOps.LEAF_NONE,
                CommandDispatchRuntimeOps.classifyLeafMode("return 5", noopCmd, true));
        assertEquals(CommandDispatchRuntimeOps.LEAF_NONE,
                CommandDispatchRuntimeOps.classifyLeafMode("function ns:a", noopCmd, true));
        assertEquals(CommandDispatchRuntimeOps.LEAF_NONE,
                CommandDispatchRuntimeOps.classifyLeafMode("debug start", noopCmd, true));
        assertEquals(CommandDispatchRuntimeOps.LEAF_NONE,
                CommandDispatchRuntimeOps.classifyLeafMode("give @p diamond", customExec, true));

        ExecutionContext<CommandSourceStack> mountedCtx = new ExecutionContext<>(50, 50, InactiveProfiler.INSTANCE);
        AtomicBoolean outerRan = new AtomicBoolean(false);
        AtomicBoolean rewardRan = new AtomicBoolean(false);
        List<Component> failures = new ArrayList<>();
        CommandSource sink = new CommandSource() {
            @Override public void sendSystemMessage(Component msg) { failures.add(msg); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };

        StubServer srv = alloc(StubServer.class);
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;
        CommandSourceStack nonSilentBase = makeBaseSource(lvl, srv, sink, false);

        SimpleCommandExceptionType failErr = new SimpleCommandExceptionType(Component.literal("boom"));
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(Commands.literal("give_reward")
                .executes(ctx -> {
                    ExecutionContext<CommandSourceStack> active = ServerJitManager.currentVanillaExecutionContext();
                    assertNotNull(active);
                    active.queueNext(new CommandQueueEntry<>(
                            new Frame(2, CommandResultCallback.EMPTY, () -> {}),
                            (ec, fr) -> {
                                ec.incrementCost();
                                rewardRan.set(true);
                            }));
                    return 42;
                }));
        disp.register(Commands.literal("fail_leaf")
                .executes(ctx -> { throw failErr.create(); }));

        ParseResults<CommandSourceStack> prOk = disp.parse("give_reward", nonSilentBase);
        ContextChain<CommandSourceStack> chOk = ContextChain.tryFlatten(prOk.getContext().build("give_reward")).orElseThrow();
        Object linkedOk = CommandDispatchRuntimeOps.linkConstPoolEntry(
                VanillaCommandPayload.forPlain(new BuildContexts.Unbound<>("give_reward", chOk), chOk, "give_reward"));

        ParseResults<CommandSourceStack> prFail = disp.parse("fail_leaf", nonSilentBase);
        ContextChain<CommandSourceStack> chFail = ContextChain.tryFlatten(prFail.getContext().build("fail_leaf")).orElseThrow();
        Object linkedFail = CommandDispatchRuntimeOps.linkConstPoolEntry(
                VanillaCommandPayload.forPlain(new BuildContexts.Unbound<>("fail_leaf", chFail), chFail, "fail_leaf"));

        try {
            @SuppressWarnings("unchecked")
            java.util.Deque<CommandQueueEntry<CommandSourceStack>> q =
                    (java.util.Deque<CommandQueueEntry<CommandSourceStack>>) getField(mountedCtx, ExecutionContext.class, "commandQueue");
            q.addLast(new CommandQueueEntry<>(new Frame(0, CommandResultCallback.EMPTY, () -> {}),
                    (ec, fr) -> outerRan.set(true)));
            CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(mountedCtx);

            JitExecState st = new JitExecState();
            st.reset(20, 50, false);
            st.baseSource = nonSilentBase;
            st.matLevel = lvl;

            CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, linkedOk, false);
            assertTrue(st.lastSuccess);
            assertEquals(42, st.lastResult);
            assertTrue(rewardRan.get(), "Queued advancement reward above watermark MUST drain immediately!");
            assertFalse(outerRan.get(), "Outer entry below watermark MUST NOT be drained!");
            assertEquals(1, q.size(), "Outer entry must remain intact on queue");
            assertEquals(18, st.remainingQuota, "1 quota for leaf + 1 quota for reward entry = 18 remaining");

            CommandDispatchRuntimeOps.invokeVanillaAction(st, lvl, linkedFail, false);
            assertFalse(st.lastSuccess);
            assertEquals(0, st.lastResult);
            assertFalse(failures.isEmpty(), "Non-silent source must receive failure feedback on CommandSyntaxException");
            assertEquals(17, st.remainingQuota);
        } finally {
            CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(null);
            mountedCtx.close();
        }
    }

    // ---- 4. Packrat Tier-4 1/2-Param Macros + No macroCommands Pollution on Megamorphic Lines ----

    @Test
    void stage1Handles1And2ParamMacrosAndMegamorphicLinesNeverPolluteMacroCommands() throws Exception {
        StubServer srv = alloc(StubServer.class);
        serversToClean.add(srv);
        StubLevel lvl = alloc(StubLevel.class);
        lvl.stubServer = srv;

        AtomicInteger sbSum = new AtomicInteger();
        AtomicInteger particleCount = new AtomicInteger();
        AtomicInteger dynCount = new AtomicInteger();

        srv.stubCommands = buildStubCommands(disp -> {
            disp.register(Commands.literal("custom_score")
                    .then(Commands.literal("players")
                            .then(Commands.literal("add")
                                    .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                            .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                    .then(Commands.argument("score", IntegerArgumentType.integer())
                                                            .executes(c -> {
                                                                int v = IntegerArgumentType.getInteger(c, "score");
                                                                sbSum.addAndGet(v);
                                                                return v;
                                                            })))))
                            .then(Commands.literal("set")
                                    .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                            .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                    .then(Commands.argument("score", IntegerArgumentType.integer())
                                                            .executes(c -> {
                                                                int v = IntegerArgumentType.getInteger(c, "score");
                                                                sbSum.set(v);
                                                                return v;
                                                            })))))));
            disp.register(Commands.literal("particle")
                    .then(Commands.literal("flame")
                            .then(Commands.argument("pos", Vec3Argument.vec3(false))
                                    .executes(c -> particleCount.incrementAndGet()))));
            disp.register(Commands.literal("dyn_echo")
                    .then(Commands.argument("n", IntegerArgumentType.integer())
                            .executes(c -> {
                                dynCount.incrementAndGet();
                                return IntegerArgumentType.getInteger(c, "n");
                            })));
        });

        CommandSourceStack gls = makeBaseSource(lvl, srv, CommandSource.NULL, true);
        StubFunctionManager fnMgr = alloc(StubFunctionManager.class);
        fnMgr.gameLoopSender = gls;
        srv.stubFunctions = fnMgr;

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        JitExecState st = new JitExecState();
        st.reset(10_000, 100, false);
        st.runtimeHost = mgr;
        st.baseSource = gls;
        st.matLevel = lvl;

        // 4a. 2-param `$custom_score players $(op) @s obj $(val)` enters per-callsite Packrat Tier-4 line!
        MacroTemplateSlot sbSlot = new MacroTemplateSlot("custom_score players $(op) @s obj $(val)", List.of("op", "val"));
        CommandDispatchRuntimeOps.LinkedMacroSlot sbLinked =
                (CommandDispatchRuntimeOps.LinkedMacroSlot) CommandDispatchRuntimeOps.linkConstPoolEntry(sbSlot);
        for (int i = 1; i <= 50; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    st, lvl, sbLinked, List.of("op", "val"), new Object[]{"add", i}, List.of("op", "val"));
            assertTrue(st.lastSuccess);
            assertEquals(i, st.lastResult);
            if (i == com.mcfjit.frontend.packrat.PackratEngineConfig.PRODUCTION.promotionThreshold()) {
                assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 line compilation must complete cleanly");
            }
        }
        assertEquals(1275, sbSum.get());
        assertNotNull(sbLinked.tier4Line, "2-param structural scoreboard macro MUST bind Packrat Tier-4 line on LinkedMacroSlot");
        assertTrue(mgr.packratTier4Hits() > 0, "Repeated 2-param macro calls MUST promote and hit Packrat Tier-4");
        assertEquals(0, mgr.caches().opaqueCommands.size(), "Packrat macro MUST NOT pollute global caches.macroCommands");

        // 4b. 1-param `$particle flame ~ ~$(y) ~` enters per-callsite Packrat Tier-4 line!
        MacroTemplateSlot partSlot = new MacroTemplateSlot("particle flame ~ ~$(y) ~", List.of("y"));
        CommandDispatchRuntimeOps.LinkedMacroSlot partLinked =
                (CommandDispatchRuntimeOps.LinkedMacroSlot) CommandDispatchRuntimeOps.linkConstPoolEntry(partSlot);
        for (int i = 0; i < 50; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    st, lvl, partLinked, List.of("y"), new Object[]{i * 0.1}, List.of("y"));
            assertTrue(st.lastSuccess);
        }
        assertEquals(50, particleCount.get());
        assertNotNull(partLinked.tier4Line, "1-param particle macro MUST bind Packrat Tier-4 line on LinkedMacroSlot");
        assertEquals(0, mgr.caches().opaqueCommands.size(), "1-param Packrat macro MUST NOT pollute global caches.macroCommands");

        // 4c. Megamorphic `$$(raw)` bypasses Packrat Tier-4 & NEVER pollutes caches.macroCommands!
        MacroTemplateSlot megaSlot = new MacroTemplateSlot("$(raw)", List.of("raw"));
        CommandDispatchRuntimeOps.LinkedMacroSlot megaLinked =
                (CommandDispatchRuntimeOps.LinkedMacroSlot) CommandDispatchRuntimeOps.linkConstPoolEntry(megaSlot);
        for (int i = 0; i < 140; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    st, lvl, megaLinked, List.of("raw"), new Object[]{"dyn_echo " + i}, List.of("raw"));
            assertTrue(st.lastSuccess);
            assertEquals(i, st.lastResult);
        }
        assertEquals(140, dynCount.get());
        assertEquals(0, mgr.caches().opaqueCommands.size(),
                "Megamorphic bare $(raw) callsite MUST NOT pollute global caches.macroCommands!");
        assertNull(megaLinked.tier4Line,
                "Bare $(raw) MUST NOT allocate a Tier-4 Packrat line!");

        // 4d. Broken macro line fails cleanly without polluting global caches
        MacroTemplateSlot brokenSlot = new MacroTemplateSlot("nonexistent_cmd_xyz $(x)", List.of("x"));
        CommandDispatchRuntimeOps.LinkedMacroSlot brokenLinked =
                (CommandDispatchRuntimeOps.LinkedMacroSlot) CommandDispatchRuntimeOps.linkConstPoolEntry(brokenSlot);
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                st, lvl, brokenLinked, List.of("x"), new Object[]{"bad1"}, List.of("x"));
        assertFalse(st.lastSuccess);
        assertEquals(0, mgr.caches().opaqueCommands.size());

        // 4e. Mc26ArgUnpacker.safeCachedArgValue defensively copies mutable CompoundTag
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.forLevel(lvl);
        CompoundTag orig = new CompoundTag();
        orig.putInt("k", 1);
        Object copied = unpacker.safeCachedArgValue(orig);
        assertNotSame(orig, copied);
        assertEquals(orig, copied);
        assertSame("immutable", unpacker.safeCachedArgValue("immutable"));
    }
}
