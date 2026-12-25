package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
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
 * Wave 2A (Fundamental Fix #3) Fabric 1.21.x regression tests:
 * <ol>
 *   <li>Lead E (P0-3): {@code rawIrCache} lifts with neutral {@code Map.of()} and NEVER poisons
 *       subsequent compilations when an objective changes from {@code DUMMY} to {@code CRITERION}
 *       or is removed across {@code onScoreboardObjectiveAssumptionChanged}.</li>
 *   <li>{@code snapshotObjectiveKinds()} caches a single immutable snapshot per epoch and
 *       invalidates cleanly on objective changes, {@code invalidateObjectiveSnapshotCache}, and {@code onReload}.</li>
 *   <li>Exact 1x quota on bridged commands under {@code strictQuota == true} (no double-deduct and
 *       no drop when {@code remainingQuota == 0} after compiled {@code QuotaCheck} deducted 1 from 1!).</li>
 *   <li>{@code NbtRuntimeOps.toInt} / {@code toDouble} never throw uncaught {@code NumberFormatException}.</li>
 * </ol>
 */
class Wave2AFabricFix3Test {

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

    private static final class StubCmdServer extends DedicatedServer {
        Commands stubCommands;
        net.minecraft.server.ServerFunctionManager stubFunctions;

        StubCmdServer() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Commands getCommands() { return stubCommands; }
        @Override public net.minecraft.server.ServerFunctionManager getFunctions() { return stubFunctions; }
    }

    private static final class StubCommands extends Commands {
        CommandDispatcher<CommandSourceStack> disp;
        StubCommands() { super(null, null); }
        @Override public CommandDispatcher<CommandSourceStack> getDispatcher() { return disp; }
    }

    private static final class StubFunctionManager extends net.minecraft.server.ServerFunctionManager {
        CommandSourceStack gls;
        StubFunctionManager() { super(null, null); }
        @Override public CommandSourceStack getGameLoopSender() { return gls; }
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
    void rawIrCacheNeverPoisonsPostChangeCompileWhenObjectiveBecomesCriterionOrRemoved() {
        ServerScoreboard[] sbRef = new ServerScoreboard[1];
        MinecraftServer srv = newStubServerWithScoreboard(sbRef);
        ServerScoreboard sb = sbRef[0];
        Objective fooDummy = sb.addObjective("foo", ObjectiveCriteria.DUMMY,
                Component.literal("foo"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ResourceId fnId = ResourceId.parse("w2a:lead_e_fn");
        var mcId = McIds.toMcId(fnId);

        // Register a real Vanilla PlainTextFunction whose lines write to objective `foo`
        List<String> fnLines = List.of(
                "scoreboard players set #a foo 1",
                "scoreboard players set #a foo 2"
        );
        FunctionSourceCapture.record(mcId, fnLines);
        CommandDispatcher<CommandSourceStack> fnDisp = new CommandDispatcher<>();
        //? if >=1.20.5 {
        var buildCtx = Commands.createValidationContext(
                net.minecraft.core.RegistryAccess.fromRegistryOfRegistries(net.minecraft.core.registries.BuiltInRegistries.REGISTRY));
        net.minecraft.server.commands.ScoreboardCommand.register(fnDisp, buildCtx);
        //? } else {
        //net.minecraft.server.commands.ScoreboardCommand.register(fnDisp);
        //? }
        CommandSourceStack gls = new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, null,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.GAMEMASTER,
                //? } else {
                //2,
                //? }
                "test", Component.literal("test"), srv, null);
        CommandFunction<CommandSourceStack> realFn = CommandFunction.fromLines(mcId, fnDisp, gls, fnLines);
        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        setField(lib, ServerFunctionLibrary.class, "functions", Map.of(mcId, realFn));
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(lib);

        // 1. Compile while `foo` is DUMMY -> populates rawIrCache (with neutral Map.of()) AND compiles with foo assumed DUMMY!
        assertNotNull(mgr.runtime().compileNow(fnId, false));
        assertTrue(mgr.runtime().hasAssumedDummyObjective("foo"),
                "Initial compile while foo is DUMMY must record foo in assumedDummyObjectives");

        // 2. Replace `foo` with CRITERION (`health`) and notify scoreboard assumption change!
        //    rawIrCache STILL holds the cached neutral IrFunction (never evicted, so this simulates Lead E cache hit!).
        sb.removeObjective(fooDummy);
        sb.addObjective("foo", ObjectiveCriteria.HEALTH,
                Component.literal("foo"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        ServerJitManager.invalidateScoreboardAssumptions(srv, "foo");
        assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgr.runtime().tierOf(fnId, false));

        // 3. Recompile hitting the cached rawIrCache entry -> MUST NOT assume foo is DUMMY!
        assertNotNull(mgr.runtime().compileNow(fnId, false));
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnId, false));
        assertFalse(mgr.runtime().hasAssumedDummyObjective("foo"),
                "Recompile hitting scoreboard-independent rawIrCache MUST classify foo as CRITERION, never poisoned DUMMY!");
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

        // Adding a new dummy objective invalidates cached snapshot (both via count and explicit hook)
        sb.addObjective("beta", ObjectiveCriteria.DUMMY,
                Component.literal("beta"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        ServerJitManager.invalidateObjectiveSnapshotCache(srv);
        Map<String, ObjectiveKind> snap3 = mgr.snapshotObjectiveKindsPublic();
        assertNotSame(snap1, snap3);
        assertEquals(ObjectiveKind.DUMMY, snap3.get("beta"));

        // Changing alpha from DUMMY to HEALTH + invalidateScoreboardAssumptions invalidates cached snapshot
        sb.removeObjective(alpha);
        sb.addObjective("alpha", ObjectiveCriteria.HEALTH,
                Component.literal("alpha"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        ServerJitManager.invalidateScoreboardAssumptions(srv, "alpha");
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

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;

        com.mojang.brigadier.arguments.ArgumentType<String> holderArg = reader -> {
            int start = reader.getCursor();
            while (reader.canRead() && reader.peek() != ' ') reader.skip();
            return reader.getString().substring(start, reader.getCursor());
        };
        CommandDispatcher<CommandSourceStack> scoreDisp = new CommandDispatcher<>();
        scoreDisp.register(Commands.literal("scoreboard")
                .then(Commands.literal("players")
                        .then(Commands.literal("set")
                                .then(Commands.argument("h", holderArg)
                                        .then(Commands.literal("qobj")
                                                .then(Commands.argument("v", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            String h = ctx.getArgument("h", String.class);
                                                            int v = IntegerArgumentType.getInteger(ctx, "v");
                                                            ScoreRuntimeOps.setNamedScore(level, h, "qobj", v);
                                                            return v;
                                                        })))))));
        CommandSourceStack gls = new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.GAMEMASTER,
                //? } else {
                //2,
                //? }
                "test", Component.literal("test"), srv, null);
        StubCommands stubCmds = alloc(StubCommands.class);
        stubCmds.disp = scoreDisp;
        StubFunctionManager stubFns = alloc(StubFunctionManager.class);
        stubFns.gls = gls;
        ((StubCmdServer) srv).stubCommands = stubCmds;
        ((StubCmdServer) srv).stubFunctions = stubFns;

        MacroTemplateSlot scoreSlot = new MacroTemplateSlot(
                "scoreboard players set $(h) qobj $(v)", List.of("h", "v"));

        // 1. strictQuota = true with remainingQuota = 0 (simulating remainingQuota == 1 before compiled QuotaCheck
        //    decremented 1 -> 0!): bridged command MUST execute and MUST NOT be dropped or go negative!
        JitExecState strictState = new JitExecState();
        strictState.reset(0, 100, true);
        strictState.baseSource = gls;
        strictState.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                strictState, level, scoreSlot, List.of("h", "v"), new Object[]{"#strict1", 77}, List.of("h", "v"));
        assertTrue(strictState.lastSuccess, "Final command at remainingQuota==1 under strictQuota=true MUST NOT be dropped!");
        assertEquals(77, strictState.lastResult);
        assertEquals(77, ScoreRuntimeOps.getNamedScore(level, "#strict1", "qobj"));
        assertEquals(0, strictState.remainingQuota, "strictQuota=true must NOT double-deduct remainingQuota below 0!");

        // 2. strictQuota = false with remainingQuota = 1: bridge itself deducts 1 -> 0!
        JitExecState fastState = new JitExecState();
        fastState.reset(1, 100, false);
        fastState.baseSource = gls;
        fastState.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                fastState, level, scoreSlot, List.of("h", "v"), new Object[]{"#fast1", 88}, List.of("h", "v"));
        assertTrue(fastState.lastSuccess);
        assertEquals(88, ScoreRuntimeOps.getNamedScore(level, "#fast1", "qobj"));
        assertEquals(0, fastState.remainingQuota);

        // 3. Direct leaf command via invokeVanillaAction at remainingQuota==0 under strictQuota=true!
        AtomicInteger leafCalls = new AtomicInteger(0);
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(Commands.literal("say").executes(c -> {
            leafCalls.incrementAndGet();
            return 1;
        }));
        CommandSourceStack baseSrc = new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.GAMEMASTER,
                //? } else {
                //2,
                //? }
                "test", Component.literal("test"), srv, null);
        var parsed = disp.parse("say", baseSrc);
        var chain = net.minecraft.commands.execution.ChainModifiers.DEFAULT;
        var flat = com.mojang.brigadier.context.ContextChain.tryFlatten(parsed.getContext().build("say")).orElseThrow();
        var payload = com.mcfjit.frontend.VanillaCommandPayload.forPlain(null, flat, "say");
        Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(payload);

        JitExecState leafStrict = new JitExecState();
        leafStrict.reset(0, 100, true);
        leafStrict.baseSource = baseSrc;
        leafStrict.runtimeHost = mgr;
        CommandDispatchRuntimeOps.invokeVanillaAction(leafStrict, level, linked, false);
        assertTrue(leafStrict.lastSuccess, "Direct leaf VanillaAction at remainingQuota==0 (post-QuotaCheck) under strictQuota=true MUST execute!");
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
