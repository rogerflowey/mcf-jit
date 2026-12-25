package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.Level;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2A (Fundamental Fix #3) Fabric MC 26.x regression tests:
 * <ol>
 *   <li>Lead E (P0-3): scoreboard-independent {@code rawIrCache} lifted with neutral {@code Map.of()}
 *       never poisons post-invalidation compilations when an objective changes from {@code DUMMY} to {@code CRITERION}.</li>
 *   <li>Cached immutable {@code snapshotObjectiveKinds()} shares the same map per epoch and invalidates cleanly.</li>
 *   <li>Exact 1x quota on bridged commands under {@code strictQuota == true} (no double-deduct / final-command drop).</li>
 *   <li>{@code NbtRuntimeOps.toInt} / {@code toDouble} never throw uncaught {@code NumberFormatException}.</li>
 * </ol>
 */
class Wave2AMc26FabricFix3Test {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    static class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, null, false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, null, false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return stubScoreboard;
        }

        @Override
        public ResourceKey<Level> dimension() {
            return Level.OVERWORLD;
        }

        @Override
        public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }

        @Override
        public net.minecraft.core.RegistryAccess registryAccess() {
            return net.minecraft.core.RegistryAccess.EMPTY;
        }
    }

    private static final class StubCmdServer extends DedicatedServer {
        Commands stubCommands;
        net.minecraft.server.ServerFunctionManager stubFunctions;
        net.minecraft.server.ReloadableServerRegistries.Holder stubReloadable;

        StubCmdServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Commands getCommands() { return stubCommands; }
        @Override public net.minecraft.server.ServerFunctionManager getFunctions() { return stubFunctions; }
        @Override public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() { return stubReloadable; }
    }

    private static final class StubCommands extends Commands {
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

    private MinecraftServer newStubServerWithScoreboard(ServerScoreboard[] outSb) {
        StubCmdServer srv = alloc(StubCmdServer.class);
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(net.minecraft.world.scores.ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(net.minecraft.world.scores.ScoreHolder holder, Objective obj) {}
            @Override public void onObjectiveAdded(Objective obj) {}
            @Override public void onObjectiveRemoved(Objective obj) {}
        };
        setField(srv, MinecraftServer.class, "scoreboard", sb);
        serversToClean.add(srv);
        if (outSb != null) outSb[0] = sb;
        return srv;
    }

    @Test
    void rawIrCacheNeverPoisonsPostChangeCompileWhenObjectiveBecomesCriterion() {
        ServerScoreboard[] sbRef = new ServerScoreboard[1];
        MinecraftServer srv = newStubServerWithScoreboard(sbRef);
        ServerScoreboard sb = sbRef[0];
        Objective fooDummy = sb.addObjective("foo", ObjectiveCriteria.DUMMY,
                Component.literal("foo"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ResourceId fnId = ResourceId.parse("w2a:lead_e_mc26");
        Identifier mcId = Identifier.fromNamespaceAndPath(fnId.namespace(), fnId.path());

        List<String> fnLines = List.of(
                "scoreboard players set #a foo 1",
                "scoreboard players set #a foo 2"
        );
        FunctionSourceCapture.record(mcId, fnLines);
        CommandDispatcher<CommandSourceStack> fnDisp = new CommandDispatcher<>();
        //? if >=26.4 {
        net.minecraft.server.commands.ScoreboardCommand.register(fnDisp);
        net.minecraft.commands.ParseBox fnBox = net.minecraft.commands.ParseBox.fromFullTree(fnDisp);
        var parseCtx = new net.minecraft.commands.ParseContext.Simple(
                LevelBasedPermissionSet.GAMEMASTER,
                net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY),
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
                net.minecraft.commands.arguments.ValidationWrapper.Provider.IMMEDIATE);
        CommandFunction<CommandSourceStack> realFn = CommandFunction.fromLines(
                mcId, id -> reader -> fnBox.parse(reader, parseCtx).unpack(), fnLines);
        //? } else if >=26.3 {
        //var sbBuildCtx = Commands.createValidationContext(
        //        net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY));
        //net.minecraft.server.commands.ScoreboardCommand.register(fnDisp, sbBuildCtx);
        //CommandSourceStack gls = new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
        //        LevelBasedPermissionSet.GAMEMASTER, Component.literal("test"), srv);
        //CommandFunction<CommandSourceStack> realFn = CommandFunction.fromLines(mcId, fnDisp, gls, fnLines);
        //? } else {
        //var sbBuildCtx = Commands.createValidationContext(
        //        net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY));
        //net.minecraft.server.commands.ScoreboardCommand.register(fnDisp, sbBuildCtx);
        //CommandSourceStack gls = new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
        //        LevelBasedPermissionSet.GAMEMASTER, "test", Component.literal("test"), srv, null);
        //CommandFunction<CommandSourceStack> realFn = CommandFunction.fromLines(mcId, fnDisp, gls, fnLines);
        //? }
        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        setField(lib, ServerFunctionLibrary.class, "functions", Map.of(mcId, realFn));
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(lib);

        // 1. Compile while foo is DUMMY
        assertNotNull(mgr.runtime().compileNow(fnId, false));
        assertTrue(mgr.runtime().hasAssumedDummyObjective("foo"));

        // 2. Mutate foo to CRITERION (HEALTH) & invalidate (rawIrCache keeps neutral IrFunction!)
        sb.removeObjective(fooDummy);
        sb.addObjective("foo", ObjectiveCriteria.HEALTH,
                Component.literal("foo"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        mgr.invalidateScoreboardAssumptions("foo", "test_criterion_change");
        assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgr.runtime().tierOf(fnId, false));

        // 3. Recompile hitting cached rawIrCache -> MUST NOT assume foo is DUMMY!
        assertNotNull(mgr.runtime().compileNow(fnId, false));
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnId, false));
        assertFalse(mgr.runtime().hasAssumedDummyObjective("foo"),
                "Recompile hitting scoreboard-independent rawIrCache MUST classify foo as CRITERION!");
    }

    @Test
    void snapshotObjectiveKindsCachesImmutableMapPerEpochAndInvalidatesCleanly() {
        ServerScoreboard[] sbRef = new ServerScoreboard[1];
        MinecraftServer srv = newStubServerWithScoreboard(sbRef);
        ServerScoreboard sb = sbRef[0];
        Objective alpha = sb.addObjective("alpha", ObjectiveCriteria.DUMMY,
                Component.literal("alpha"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        Map<String, ObjectiveKind> snap1 = mgr.snapshotObjectiveKindsPublic();
        Map<String, ObjectiveKind> snap2 = mgr.snapshotObjectiveKindsPublic();
        assertSame(snap1, snap2, "Repeated snapshots within unchanged epoch must share the exact same immutable Map");
        assertEquals(ObjectiveKind.DUMMY, snap1.get("alpha"));

        sb.addObjective("beta", ObjectiveCriteria.DUMMY,
                Component.literal("beta"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        mgr.invalidateObjectiveSnapshotCache();
        Map<String, ObjectiveKind> snap3 = mgr.snapshotObjectiveKindsPublic();
        assertNotSame(snap1, snap3);
        assertEquals(ObjectiveKind.DUMMY, snap3.get("beta"));

        sb.removeObjective(alpha);
        sb.addObjective("alpha", ObjectiveCriteria.HEALTH,
                Component.literal("alpha"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        mgr.invalidateScoreboardAssumptions("alpha", "test");
        Map<String, ObjectiveKind> snap4 = mgr.snapshotObjectiveKindsPublic();
        assertNotSame(snap3, snap4);
        assertEquals(ObjectiveKind.CRITERION, snap4.get("alpha"));
    }

    @Test
    void strictQuotaBridgedCommandsDeductExactlyOnceAndNeverDropFinalCommand() {
        ServerScoreboard[] sbRef = new ServerScoreboard[1];
        MinecraftServer srv = newStubServerWithScoreboard(sbRef);
        ServerScoreboard sb = sbRef[0];
        sb.addObjective("qobj", ObjectiveCriteria.DUMMY,
                Component.literal("qobj"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;

        CommandSourceStack gls =
                //? if >=26.3 {
                new CommandSourceStack(
                        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                        LevelBasedPermissionSet.GAMEMASTER,
                        Component.literal("test"), srv);
                //? } else {
                //new CommandSourceStack(
                //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                //        LevelBasedPermissionSet.GAMEMASTER,
                //        "test", Component.literal("test"), srv, null);
                //? }
        ArgumentType<String> holderArg = reader -> {
            int start = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            return reader.getString().substring(start, reader.getCursor());
        };
        StubCommands stubCmds = alloc(StubCommands.class);
        //? if >=26.4 {
        CommandDispatcher<net.minecraft.commands.ParseContext> scoreDisp = new CommandDispatcher<>();
        scoreDisp.register(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("scoreboard")
                .then(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("players")
                        .then(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("set")
                                .then(RequiredArgumentBuilder.<net.minecraft.commands.ParseContext, String>argument("h", holderArg)
                                        .then(LiteralArgumentBuilder.<net.minecraft.commands.ParseContext>literal("qobj")
                                                .then(RequiredArgumentBuilder.<net.minecraft.commands.ParseContext, Integer>argument("v", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            String h = ctx.getArgument("h", String.class);
                                                            int v = IntegerArgumentType.getInteger(ctx, "v");
                                                            ScoreRuntimeOps.setNamedScore(level, h, "qobj", v);
                                                            return v;
                                                        })))))));
        net.minecraft.commands.ParseBox box = alloc(net.minecraft.commands.ParseBox.class);
        setField(box, net.minecraft.commands.CommandBox.class, "dispatcher", scoreDisp);
        stubCmds.stubBox = box;
        //? } else {
        //CommandDispatcher<CommandSourceStack> scoreDisp = new CommandDispatcher<>();
        //scoreDisp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("scoreboard")
        //        .then(LiteralArgumentBuilder.<CommandSourceStack>literal("players")
        //                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("set")
        //                        .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("h", holderArg)
        //                                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("qobj")
        //                                        .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("v", IntegerArgumentType.integer())
        //                                                .executes(ctx -> {
        //                                                    String h = ctx.getArgument("h", String.class);
        //                                                    int v = IntegerArgumentType.getInteger(ctx, "v");
        //                                                    ScoreRuntimeOps.setNamedScore(level, h, "qobj", v);
        //                                                    return v;
        //                                                })))))));
        //stubCmds.disp = scoreDisp;
        //? }
        StubFunctionManager stubFns = alloc(StubFunctionManager.class);
        stubFns.gls = gls;
        ((StubCmdServer) srv).stubCommands = stubCmds;
        ((StubCmdServer) srv).stubFunctions = stubFns;
        ((StubCmdServer) srv).stubReloadable = new net.minecraft.server.ReloadableServerRegistries.Holder(
                net.minecraft.core.RegistryAccess.EMPTY);

        MacroTemplateSlot scoreSlot = new MacroTemplateSlot(
                "scoreboard players set $(h) qobj $(v)", List.of("h", "v"));

        // 1. strictQuota = true with remainingQuota = 0 (post-QuotaCheck for quota=1): MUST execute!
        JitExecState strictState = new JitExecState();
        strictState.reset(0, 100, true);
        strictState.baseSource = gls;
        strictState.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                strictState, level, scoreSlot, List.of("h", "v"), new Object[]{"#strict1", 77}, List.of("h", "v"));
        assertTrue(strictState.lastSuccess, "Final command at remainingQuota==1 under strictQuota=true MUST NOT be dropped!");
        assertEquals(77, strictState.lastResult);
        assertEquals(77, ScoreRuntimeOps.getNamedScore(level, "#strict1", "qobj"));
        assertEquals(0, strictState.remainingQuota);

        // 2. strictQuota = false with remainingQuota = 1: bridge deducts 1 -> 0!
        JitExecState fastState = new JitExecState();
        fastState.reset(1, 100, false);
        fastState.baseSource = gls;
        fastState.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                fastState, level, scoreSlot, List.of("h", "v"), new Object[]{"#fast1", 88}, List.of("h", "v"));
        assertTrue(fastState.lastSuccess);
        assertEquals(88, ScoreRuntimeOps.getNamedScore(level, "#fast1", "qobj"));
        assertEquals(0, fastState.remainingQuota);

        // 3. Direct leaf VanillaAction at remainingQuota==0 under strictQuota=true
        AtomicInteger leafCalls = new AtomicInteger(0);
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(Commands.literal("say").executes(c -> {
            leafCalls.incrementAndGet();
            return 1;
        }));
        CommandSourceStack baseSrc =
                //? if >=26.3 {
                new CommandSourceStack(
                        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                        LevelBasedPermissionSet.GAMEMASTER,
                        Component.literal("test"), srv);
                //? } else {
                //new CommandSourceStack(
                //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                //        LevelBasedPermissionSet.GAMEMASTER,
                //        "test", Component.literal("test"), srv, null);
                //? }
        var parsed = disp.parse("say", baseSrc);
        var flat = com.mojang.brigadier.context.ContextChain.tryFlatten(parsed.getContext().build("say")).orElseThrow();
        var payload = com.mcfjit.frontend.VanillaCommandPayload.forPlain(null, flat, "say");
        Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(payload);

        JitExecState leafStrict = new JitExecState();
        leafStrict.reset(0, 100, true);
        leafStrict.baseSource = baseSrc;
        leafStrict.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeVanillaAction(leafStrict, level, linked, false);
        assertTrue(leafStrict.lastSuccess, "Direct leaf VanillaAction at remainingQuota==0 under strictQuota=true MUST execute!");
        assertEquals(1, leafCalls.get());
        assertEquals(0, leafStrict.remainingQuota);
    }

    @Test
    void nbtRuntimeOpsToIntAndToDoubleNeverThrowOnMalformedStrings() {
        assertEquals(0, NbtRuntimeOps.toInt("not_an_int"));
        assertEquals(0.0, NbtRuntimeOps.toDouble("not_a_double"), 0.0);
        assertEquals(42, NbtRuntimeOps.toInt("42"));
        assertEquals(3.5, NbtRuntimeOps.toDouble("3.5"), 1e-9);
    }
}
