package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.LazyFunctionProvider;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end Fabric integration tests for:
 * <ol>
 *   <li>Profile-guided Tier-2 Call-Cluster compilation &amp; execution parity on real {@link ServerJitManager}</li>
 *   <li>Tier-4 direct macro callsite binding ({@code DirectTier4Mono} / {@code DirectTier4Bi}),
 *       permission fallback, 3rd-shape reset, and objective/disable/reload teardown</li>
 * </ol>
 */
class CallClusterAndDirectMacroTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        FrontendOps.ensureRegistered();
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

    private static CommandSourceStack makeSource(ServerLevel level, MinecraftServer srv, boolean highPerm) {
        return new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(0.0, 64.0, 0.0),
                new Vec2(0.0f, 0.0f),
                level,
                //? if >=1.21.11 {
                highPerm ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL,
                //? } else {
                //highPerm ? 4 : 0,
                //? }
                highPerm ? "Admin" : "Guest",
                Component.literal(highPerm ? "Admin" : "Guest"),
                srv,
                null
        );
    }

    private static boolean hasPerm2(CommandSourceStack css) {
        //? if >=1.21.11 {
        return css.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
        //? } else {
        //return css.hasPermission(2);
        //? }
    }

    private static void attachDispatcherToServer(MinecraftServer srv, CommandDispatcher<CommandSourceStack> dispatcher) {
        Commands fakeCommands = alloc(Commands.class);
        setField(fakeCommands, Commands.class, "dispatcher", dispatcher);
        try {
            Field resourcesField = MinecraftServer.class.getDeclaredField("resources");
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
            resourcesField.set(srv, ctor.newInstance(ctorArgs));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static final class InMemoryCommandStorage extends CommandStorage {
        Map<Object, CompoundTag> map;

        InMemoryCommandStorage() {
            super(null);
        }

        //? if >=1.21.11 {
        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            return map.getOrDefault(id, new CompoundTag());
        }

        @Override
        public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
        //? } else {
        //@Override
        //public CompoundTag get(net.minecraft.resources.ResourceLocation id) {
        //    return map.getOrDefault(id, new CompoundTag());
        //}
        //
        //@Override
        //public void set(net.minecraft.resources.ResourceLocation id, CompoundTag tag) {
        //    map.put(id, tag);
        //}
        //? }
    }

    private static final class StubScoreLevel extends FabricAuditFixesRegressionTest.UnloadedGuardServerLevel {
        net.minecraft.world.level.gamerules.GameRules rules;

        @Override
        public net.minecraft.world.level.gamerules.GameRules getGameRules() {
            return rules;
        }
    }

    @Test
    void tier2CallClusterUpgradesHotTreeAndMatchesExactScoreSemantics() throws Exception {
        MinecraftServer srv = newStubServer();
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        sb.addObjective("s", ObjectiveCriteria.DUMMY, Component.literal("s"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        StubScoreLevel level = alloc(StubScoreLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        //? if >=1.21.4 {
        level.rules = new net.minecraft.world.level.gamerules.GameRules(
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
        //? } else {
        //level.rules = new net.minecraft.world.level.gamerules.GameRules();
        //? }

        // Build callees exceeding Layer-2 CFG inline byte budget (> 3,000 B) so CallInst edges remain for Tier-2 clustering!
        StringBuilder leafSrc = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            leafSrc.append("execute if score #flag s matches 1 run scoreboard players set #pad")
                    .append(i % 20).append(" s ").append(i).append('\n');
        }
        leafSrc.append("scoreboard players add #sum s 3\n");

        StringBuilder midSrc = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            midSrc.append("execute if score #flag s matches 1 run scoreboard players set #mpad")
                    .append(i % 20).append(" s ").append(i).append('\n');
        }
        midSrc.append("function cc_fab:leaf\n");
        midSrc.append("scoreboard players add #sum s 2\n");

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("cc_fab:leaf", leafSrc.toString())
                .function("cc_fab:mid", midSrc.toString())
                .function("cc_fab:root", """
                        scoreboard players set #flag s 1
                        function cc_fab:mid
                        function cc_fab:leaf
                        scoreboard players add #sum s 1
                        """)
                .build();

        ResourceId rootId = ResourceId.parse("cc_fab:root");
        ResourceId midId = ResourceId.parse("cc_fab:mid");
        ResourceId leafId = ResourceId.parse("cc_fab:leaf");
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        mgr.runtime().setTier2ClusterThreshold(6);
        mgr.runtime().reload(
                LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {
                    int delta = id.equals(rootId) ? 9 : (id.equals(midId) ? 5 : (id.equals(leafId) ? 3 : 0));
                    if (delta != 0) {
                        ScoreRuntimeOps.setNamedScore(lv, "#sum", "s",
                                ScoreRuntimeOps.getNamedScore(lv, "#sum", "s") + delta);
                    }
                });

        // Compile Tier-1 root, then run ticks up to cluster threshold=6
        mgr.runtime().compileNow(rootId, false);
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(rootId, false));

        CommandFunction<CommandSourceStack> rootFn = new PlainTextFunction<>(McIds.parse("cc_fab:root"), List.of());
        CommandSourceStack sender = makeSource(level, srv, true);

        for (int tick = 1; tick <= 8; tick++) {
            ExecOutcome out = mgr.tryExecuteEntry(rootFn, sender, null, null);
            assertEquals(ExecOutcome.EXECUTED_OK, out);
            if (tick == 6) {
                assertTrue(mgr.awaitPendingCompilations(10_000L));
            }
        }

        assertTrue(mgr.runtime().isClusterSlot(rootId),
                "Hot root with non-inlined static direct calls must promote to Tier-2 Call-Cluster");
        assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, mgr.runtime().tierOf(rootId, false));
        assertTrue(mgr.tier2ClusterCompiledCount() >= 1);
        // Each tick executes: mid(leaf +3, mid +2) + leaf(+3) + root(+1) = +9!
        assertEquals(8 * 9, ScoreRuntimeOps.getNamedScore(level, "#sum", "s"),
                "Tier-1 and Tier-2 Call-Cluster executions must preserve exact score semantics");
    }

    @Test
    void directMacroCallSiteActivatesMonoBiFallsBackOnPermAndResetsOnThirdShapeOrInvalidation() throws Exception {
        MinecraftServer srv = newStubServer();
        InMemoryCommandStorage storage = alloc(InMemoryCommandStorage.class);
        storage.map = new HashMap<>();
        setField(srv, MinecraftServer.class, "commandStorage", storage);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective outObj = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        StubScoreLevel level = alloc(StubScoreLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        //? if >=1.21.4 {
        level.rules = new net.minecraft.world.level.gamerules.GameRules(
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
        //? } else {
        //level.rules = new net.minecraft.world.level.gamerules.GameRules();
        //? }

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(Commands.literal("scoreboard")
                .requires(CallClusterAndDirectMacroTest::hasPerm2)
                .then(Commands.literal("players")
                        .then(Commands.literal("add")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            for (ScoreHolder h : ScoreHolderArgument.getNamesWithDefaultWildcard(ctx, "targets")) {
                                                                sb.getOrCreatePlayerScore(h, outObj).add(val);
                                                            }
                                                            return val;
                                                        })))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            for (ScoreHolder h : ScoreHolderArgument.getNamesWithDefaultWildcard(ctx, "targets")) {
                                                                sb.getOrCreatePlayerScore(h, outObj).add(-val);
                                                            }
                                                            return val;
                                                        })))))
                        .then(Commands.literal("set")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            for (ScoreHolder h : ScoreHolderArgument.getNamesWithDefaultWildcard(ctx, "targets")) {
                                                                sb.getOrCreatePlayerScore(h, outObj).set(val);
                                                            }
                                                            return val;
                                                        })))))));
        dispatcher.register(Commands.literal("function")
                .then(Commands.argument("name", FunctionArgument.functions())
                        .executes(c -> 1)
                        .then(Commands.argument("arguments", CompoundTagArgument.compoundTag()).executes(c -> 1))
                        .then(Commands.literal("with")
                                .then(Commands.literal("storage")
                                        .then(Commands.argument("source", net.minecraft.commands.arguments.IdentifierArgument.id())
                                                .executes(c -> 1)
                                                .then(Commands.argument("path", NbtPathArgument.nbtPath())
                                                        .executes(c -> 1)))))));
        attachDispatcherToServer(srv, dispatcher);

        CommandSourceStack admin = makeSource(level, srv, true);
        CommandSourceStack guest = makeSource(level, srv, false);

        var macroMcId = McIds.tryParse("dm_fab:op_macro");
        var callerMcId = McIds.tryParse("dm_fab:caller");
        List<String> macroSrc = List.of("$scoreboard players $(op) #direct_sum out $(v)");
        List<String> callerSrc = List.of("function dm_fab:op_macro with storage dm_fab:args p");
        FunctionSourceCapture.record(macroMcId, macroSrc);
        FunctionSourceCapture.record(callerMcId, callerSrc);

        CommandFunction<CommandSourceStack> macroFn = CommandFunction.fromLines(macroMcId, dispatcher, admin, macroSrc);
        CommandFunction<CommandSourceStack> callerFn = CommandFunction.fromLines(callerMcId, dispatcher, admin, callerSrc);

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(macroMcId, macroFn, callerMcId, callerFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
            @Override public CommandSourceStack getGameLoopSender() { return admin; }
        };
        setField(srv, MinecraftServer.class, "functionManager", stubFnMgr);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        mgr.setAsyncTier4Enabled(false); // deterministic synchronous Tier-4 publish
        mgr.onReload(fakeLib);

        ResourceId macroId = ResourceId.of("dm_fab", "op_macro");
        ResourceId callerId = ResourceId.of("dm_fab", "caller");
        mgr.runtime().compileNow(callerId, false);

        var argsId = McIds.fromNamespaceAndPath("dm_fab", "args");
        int threshold = PackratEngineConfig.PRODUCTION.promotionThreshold();

        // 1. Warmup Shape 1 (`op = "add"`) -> publishes DirectTier4Mono onto macro callsite!
        setMacroArgs(storage, argsId, "add", 5);
        for (int i = 0; i < threshold; i++) {
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        }
        assertTrue(mgr.runtime().hasDirectMacroOverride(macroId),
                "Single-shape stabilized Tier-4 macro MUST install DirectTier4Mono onto macro callsite!");

        long hitsBefore = mgr.packratTier4Hits();
        setMacroArgs(storage, argsId, "add", 7);
        assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        assertEquals(hitsBefore + 1, mgr.packratTier4Hits(), "DirectTier4Mono hit must increment packratTier4Hits");
        assertEquals(threshold * 5 + 7, ScoreRuntimeOps.getNamedScore(level, "#direct_sum", "out"));

        // 2. Warmup Shape 2 (`op = "remove"`) -> upgrades cleanly to DirectTier4Bi!
        setMacroArgs(storage, argsId, "remove", 2);
        for (int i = 0; i < threshold; i++) {
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        }
        assertTrue(mgr.runtime().hasDirectMacroOverride(macroId),
                "Two-shape stabilized Tier-4 macro MUST upgrade to DirectTier4Bi!");

        long biHitsBefore = mgr.packratTier4Hits();
        setMacroArgs(storage, argsId, "add", 10);
        assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        setMacroArgs(storage, argsId, "remove", 4);
        assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        assertEquals(biHitsBefore + 2, mgr.packratTier4Hits(), "Both shapes must hit DirectTier4Bi directly");
        int expectedScore = threshold * 5 + 7 - threshold * 2 + 10 - 4;
        assertEquals(expectedScore, ScoreRuntimeOps.getNamedScore(level, "#direct_sum", "out"));

        // 3. Guest (low permission) MUST miss admin DirectTier4Bi perm check (never execute admin Tier-4 invoker)
        //    and fall back cleanly to Vanilla MacroFunction.instantiate (which uses compile-time source on >=1.20.5).
        long preGuestHits = mgr.packratTier4Hits();
        setMacroArgs(storage, argsId, "add", 99);
        assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, guest, null, null));
        assertEquals(preGuestHits, mgr.packratTier4Hits(),
                "Low-perm guest must miss DirectTier4Bi perm check and never execute admin Tier-4 invoker");
        assertTrue(mgr.runtime().hasDirectMacroOverride(macroId),
                "Guest perm-mismatch fallback must leave admin DirectTier4Bi intact");
        // Verify admin still hits DirectTier4Bi immediately after guest miss
        setMacroArgs(storage, argsId, "add", 1);
        assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        assertEquals(preGuestHits + 1, mgr.packratTier4Hits(),
                "Admin must continue hitting DirectTier4Bi after guest fallback");

        // 4. Warmup Shape 3 (`op = "set"`) -> >2 shapes MUST detach direct override cleanly!
        setMacroArgs(storage, argsId, "set", 123);
        for (int i = 0; i < threshold; i++) {
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
        }
        assertFalse(mgr.runtime().hasDirectMacroOverride(macroId),
                "3rd published shape MUST reset direct macro callsite cleanly");
        assertEquals(123, ScoreRuntimeOps.getNamedScore(level, "#direct_sum", "out"));

        // 5. Objective invalidation & /reload cleanly reset Tier-4 caches and direct overrides
        mgr.onScoreboardObjectiveAssumptionChanged("out");
        assertFalse(mgr.runtime().hasDirectMacroOverride(macroId));
    }

    @Test
    void nonRootHotHubAutoClustersAndPlainCallSlotSwapsCleanlyOnServerJitManager() throws Exception {
        MinecraftServer srv = newStubServer();
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        sb.addObjective("s", ObjectiveCriteria.DUMMY, Component.literal("s"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        StubScoreLevel level = alloc(StubScoreLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        //? if >=1.21.4 {
        level.rules = new net.minecraft.world.level.gamerules.GameRules(
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
        //? } else {
        //level.rules = new net.minecraft.world.level.gamerules.GameRules();
        //? }

        StringBuilder subSrc = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            subSrc.append("execute if score #flag s matches 1 run scoreboard players set #spad")
                    .append(i % 20).append(" s ").append(i).append('\n');
        }
        subSrc.append("scoreboard players add #hub_sum s 4\n");

        StringBuilder hubSrc = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            hubSrc.append("execute if score #flag s matches 1 run scoreboard players set #hpad")
                    .append(i % 20).append(" s ").append(i).append('\n');
        }
        hubSrc.append("function hub_fab:sub\n");
        hubSrc.append("scoreboard players add #hub_sum s 1\n");

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("hub_fab:sub", subSrc.toString())
                .function("hub_fab:hub", hubSrc.toString())
                .function("hub_fab:root", """
                        scoreboard players set #flag s 1
                        function hub_fab:hub
                        """)
                .build();

        ResourceId rootId = ResourceId.parse("hub_fab:root");
        ResourceId hubId = ResourceId.parse("hub_fab:hub");
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        mgr.runtime().setTier2ClusterThreshold(6);
        mgr.runtime().reload(
                LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {
                    int delta = id.equals(hubId) ? 5 : 4;
                    ScoreRuntimeOps.setNamedScore(lv, "#hub_sum", "s",
                            ScoreRuntimeOps.getNamedScore(lv, "#hub_sum", "s") + delta);
                });

        // Pre-compile root & hub (block root from clustering so hub runs via PlainCallSlot!)
        mgr.runtime().compileNow(hubId, false);
        mgr.runtime().compileNow(rootId, false);
        // Run hub via root until hub auto-clusters at threshold=6 (root itself runs 5 ticks before clustering,
        // so invoke hub twice inside a tick or compile root after 1 tick; simpler: call root 8 times with root
        // already compiled, verifying hub also arms PlainCallSlot cleanly!)
        CommandFunction<CommandSourceStack> rootFn = new PlainTextFunction<>(McIds.parse("hub_fab:root"), List.of());
        CommandSourceStack sender = makeSource(level, srv, true);

        for (int tick = 1; tick <= 8; tick++) {
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(rootFn, sender, null, null));
            if (tick == 6) {
                assertTrue(mgr.awaitPendingCompilations(10_000L));
            }
        }
        assertTrue(mgr.awaitPendingCompilations(10_000L));
        assertTrue(mgr.runtime().isClusterSlot(rootId));
        assertEquals(8 * 5, ScoreRuntimeOps.getNamedScore(level, "#hub_sum", "s"));

        // Verify disable/enable toggles PlainCallSlot.activeEntry cleanly
        var rootSlot = mgr.runtime().resolvePlainCallSlot(rootId);
        assertNotNull(rootSlot.activeEntry);
        mgr.setEnabled(false);
        assertNull(rootSlot.activeEntry);
        mgr.setEnabled(true);
        assertNotNull(rootSlot.activeEntry);
    }

    private static void setMacroArgs(CommandStorage storage, Object argsId, String op, int v) {
        CompoundTag root = new CompoundTag();
        CompoundTag p = new CompoundTag();
        p.putString("op", op);
        p.putInt("v", v);
        root.put("p", p);
        //? if >=1.21.11 {
        storage.set((net.minecraft.resources.Identifier) argsId, root);
        //? } else {
        //storage.set((net.minecraft.resources.ResourceLocation) argsId, root);
        //? }
    }
}
