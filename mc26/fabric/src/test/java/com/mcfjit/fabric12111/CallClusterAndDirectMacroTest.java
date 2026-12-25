package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.LazyFunctionProvider;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
//? }
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.commands.functions.StringTemplate;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.level.gamerules.GameRules;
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
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MC 26.1.2–26.4.1 integration tests for Tier-2 Call-Cluster promotion/parity and
 * Tier-4 direct macro callsite binding ({@code DirectTier4Mono} / {@code DirectTier4Bi}).
 */
class CallClusterAndDirectMacroTest {

    private static Unsafe UNSAFE;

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

    private static boolean hasPerm2(Object src) {
        //? if >=26.4 {
        if (src instanceof ParseContext pc) {
            return pc.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
        }
        //? }
        if (src instanceof CommandSourceStack css) {
            return css.permissions().hasPermission(net.minecraft.server.permissions.Permissions.COMMANDS_GAMEMASTER);
        }
        return false;
    }

    private static CommandSourceStack makeSource(ServerLevel level, MinecraftServer srv, boolean highPerm) {
        //? if >=26.3 {
        return new CommandSourceStack(
                CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
                level,
                highPerm ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL,
                Component.literal(highPerm ? "Admin" : "Guest"),
                srv);
        //? } else {
        //return new CommandSourceStack(
        //        CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
        //        level,
        //        highPerm ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL,
        //        highPerm ? "Admin" : "Guest",
        //        Component.literal(highPerm ? "Admin" : "Guest"),
        //        srv, null);
        //? }
    }

    private static final class InMemoryCommandStorage extends CommandStorage {
        Map<Identifier, CompoundTag> map;
        InMemoryCommandStorage() { super(null); }
        @Override public CompoundTag get(Identifier id) { return map.getOrDefault(id, new CompoundTag()); }
        @Override public void set(Identifier id, CompoundTag tag) { map.put(id, tag); }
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

    private static final class StubServer extends DedicatedServer {
        ServerScoreboard sb;
        CommandStorage storage;
        StubCommands stubCommands;
        ServerFunctionManager stubFunctions;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public CommandStorage getCommandStorage() { return storage; }
        @Override public Iterable<ServerLevel> getAllLevels() { return List.of(); }
        @Override public net.minecraft.commands.Commands getCommands() { return stubCommands; }
        @Override public ServerFunctionManager getFunctions() { return stubFunctions; }
        @Override public net.minecraft.server.permissions.PermissionSet getFunctionCompilationPermissions() {
            return LevelBasedPermissionSet.GAMEMASTER;
        }
        @Override public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        GameRules rules;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public GameRules getGameRules() { return rules; }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    @Test
    void tier2CallClusterUpgradesHotTreeAndMatchesExactScoreSemantics() throws Exception {
        StubServer srv = alloc(StubServer.class);
        try {
            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            sb.addObjective("s", ObjectiveCriteria.DUMMY, Component.literal("s"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            srv.sb = sb;

            StubLevel level = alloc(StubLevel.class);
            level.srv = srv;
            level.sb = sb;
            level.rules = new GameRules(net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
            setField(level, ServerLevel.class, "server", srv);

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
            midSrc.append("function cc26:leaf\n");
            midSrc.append("scoreboard players add #sum s 2\n");

            IrPack pack = new McFunctionParser.PackSourceBuilder()
                    .dummyObjective("s")
                    .function("cc26:leaf", leafSrc.toString())
                    .function("cc26:mid", midSrc.toString())
                    .function("cc26:root", """
                            scoreboard players set #flag s 1
                            function cc26:mid
                            function cc26:leaf
                            scoreboard players add #sum s 1
                            """)
                    .build();

            ResourceId rootId = ResourceId.parse("cc26:root");
            ResourceId midId = ResourceId.parse("cc26:mid");
            ResourceId leafId = ResourceId.parse("cc26:leaf");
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
            mgr.runtime().compileNow(rootId, false);
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(rootId, false));

            CommandFunction<CommandSourceStack> rootFn =
                    new PlainTextFunction<>(Identifier.fromNamespaceAndPath("cc26", "root"), List.of());
            CommandSourceStack sender = makeSource(level, srv, true);

            for (int tick = 1; tick <= 8; tick++) {
                ExecOutcome out = mgr.tryExecuteEntry(rootFn, sender, null, null);
                assertEquals(ExecOutcome.EXECUTED_OK, out);
                if (tick == 6) {
                    assertTrue(mgr.awaitPendingCompilations(10_000L));
                }
            }

            assertTrue(mgr.runtime().isClusterSlot(rootId));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED, mgr.runtime().tierOf(rootId, false));
            assertTrue(mgr.tier2ClusterCompiledCount() >= 1);
            assertEquals(8 * 9, ScoreRuntimeOps.getNamedScore(level, "#sum", "s"));
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void directMacroCallSiteActivatesMonoBiFallsBackOnPermAndResetsOnThirdShapeOrInvalidation() throws Exception {
        StubServer srv = alloc(StubServer.class);
        try {
            InMemoryCommandStorage storage = alloc(InMemoryCommandStorage.class);
            storage.map = new HashMap<>();
            srv.storage = storage;

            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            Objective outObj = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            srv.sb = sb;

            StubLevel level = alloc(StubLevel.class);
            level.srv = srv;
            level.sb = sb;
            level.rules = new GameRules(net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
            setField(level, ServerLevel.class, "server", srv);

            CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("scoreboard")
                    .requires(CallClusterAndDirectMacroTest::hasPerm2)
                    .then(LiteralArgumentBuilder.<Object>literal("players")
                            .then(LiteralArgumentBuilder.<Object>literal("add")
                                    .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                    "targets", ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument(
                                                            "objective", ObjectiveArgument.objective())
                                                    .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                    "score", IntegerArgumentType.integer(0))
                                                            .executes(ctx -> {
                                                                int val = IntegerArgumentType.getInteger(ctx, "score");
                                                                ScoreHolderArgument.Result res = ctx.getArgument("targets", ScoreHolderArgument.Result.class);
                                                                CommandSourceStack src = (CommandSourceStack) ctx.getSource();
                                                                //? if >=26.4 {
                                                                for (ScoreHolder h : res.getNames(srv, src, s -> List.of())) {
                                                                //? } else {
                                                                //for (ScoreHolder h : res.getNames(src, List::of)) {
                                                                //? }
                                                                    sb.getOrCreatePlayerScore(h, outObj).add(val);
                                                                }
                                                                return val;
                                                            })))))
                            .then(LiteralArgumentBuilder.<Object>literal("remove")
                                    .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                    "targets", ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument(
                                                            "objective", ObjectiveArgument.objective())
                                                    .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                    "score", IntegerArgumentType.integer(0))
                                                            .executes(ctx -> {
                                                                int val = IntegerArgumentType.getInteger(ctx, "score");
                                                                ScoreHolderArgument.Result res = ctx.getArgument("targets", ScoreHolderArgument.Result.class);
                                                                CommandSourceStack src = (CommandSourceStack) ctx.getSource();
                                                                //? if >=26.4 {
                                                                for (ScoreHolder h : res.getNames(srv, src, s -> List.of())) {
                                                                //? } else {
                                                                //for (ScoreHolder h : res.getNames(src, List::of)) {
                                                                //? }
                                                                    sb.getOrCreatePlayerScore(h, outObj).add(-val);
                                                                }
                                                                return val;
                                                            })))))
                            .then(LiteralArgumentBuilder.<Object>literal("set")
                                    .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                    "targets", ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument(
                                                            "objective", ObjectiveArgument.objective())
                                                    .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                    "score", IntegerArgumentType.integer())
                                                            .executes(ctx -> {
                                                                int val = IntegerArgumentType.getInteger(ctx, "score");
                                                                ScoreHolderArgument.Result res = ctx.getArgument("targets", ScoreHolderArgument.Result.class);
                                                                CommandSourceStack src = (CommandSourceStack) ctx.getSource();
                                                                //? if >=26.4 {
                                                                for (ScoreHolder h : res.getNames(srv, src, s -> List.of())) {
                                                                //? } else {
                                                                //for (ScoreHolder h : res.getNames(src, List::of)) {
                                                                //? }
                                                                    sb.getOrCreatePlayerScore(h, outObj).set(val);
                                                                }
                                                                return val;
                                                            })))))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("function")
                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                    "name", (ArgumentType<Object>) (ArgumentType<?>) FunctionArgument.functions())
                            .executes(c -> 1)
                            .then(RequiredArgumentBuilder.<Object, CompoundTag>argument("arguments", CompoundTagArgument.compoundTag())
                                    .executes(c -> 1))
                            .then(LiteralArgumentBuilder.<Object>literal("with")
                                    .then(LiteralArgumentBuilder.<Object>literal("storage")
                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                            "source", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                                    .executes(c -> 1)
                                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                                    "path", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                            .executes(c -> 1)))))));

            StubCommands fakeCommands = alloc(StubCommands.class);
            //? if >=26.4 {
            net.minecraft.commands.ParseBox box = alloc(net.minecraft.commands.ParseBox.class);
            setField(box, net.minecraft.commands.CommandBox.class, "dispatcher", dispatcher);
            fakeCommands.stubBox = box;
            //? } else {
            //fakeCommands.disp = (CommandDispatcher<CommandSourceStack>) (CommandDispatcher<?>) dispatcher;
            //? }
            srv.stubCommands = fakeCommands;

            CommandSourceStack admin = makeSource(level, srv, true);
            CommandSourceStack guest = makeSource(level, srv, false);
            //? if >=26.4 {
            Object adminParseSrc = new ParseContext.Simple(
                    admin.permissions(),
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY),
                    net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
                    ValidationWrapper.Provider.IMMEDIATE);
            //? } else {
            //Object adminParseSrc = admin;
            //? }

            Identifier macroMcId = Identifier.fromNamespaceAndPath("dm26", "op_macro");
            Identifier callerMcId = Identifier.fromNamespaceAndPath("dm26", "caller");
            String callerCmd = "function dm26:op_macro with storage dm26:args p";
            List<String> macroSrc = List.of("$scoreboard players $(op) #direct_sum out $(v)");
            List<String> callerSrc = List.of(callerCmd);
            FunctionSourceCapture.record(macroMcId, macroSrc);
            FunctionSourceCapture.record(callerMcId, callerSrc);

            Class<?> macroEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$MacroEntry");
            Object entry = alloc(macroEntryCls);
            setField(entry, macroEntryCls, "template", StringTemplate.fromString("scoreboard players $(op) #direct_sum out $(v)"));
            MacroFunction<CommandSourceStack> macroFn = alloc(MacroFunction.class);
            setField(macroFn, MacroFunction.class, "id", macroMcId);
            setField(macroFn, MacroFunction.class, "parameters", List.of("op", "v"));
            setField(macroFn, MacroFunction.class, "entries", List.of(entry));

            var callerChain = (com.mojang.brigadier.context.ContextChain<CommandSourceStack>)
                    (com.mojang.brigadier.context.ContextChain<?>) com.mojang.brigadier.context.ContextChain
                            .tryFlatten(dispatcher.parse(callerCmd, adminParseSrc).getContext().build(callerCmd))
                            .orElseThrow();
            PlainTextFunction<CommandSourceStack> callerFn = new PlainTextFunction<>(
                    callerMcId,
                    List.of(new net.minecraft.commands.execution.tasks.BuildContexts.Unbound<>(callerCmd, callerChain)));

            ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
            setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(macroMcId, macroFn, callerMcId, callerFn));
            setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
            ServerFunctionManager stubFnMgr = new ServerFunctionManager(srv, fakeLib) {
                @Override public CommandSourceStack getGameLoopSender() { return admin; }
            };
            srv.stubFunctions = stubFnMgr;

            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            mgr.setAsyncTier4Enabled(false);
            mgr.onReload(fakeLib);

            ResourceId macroId = ResourceId.of("dm26", "op_macro");
            ResourceId callerId = ResourceId.of("dm26", "caller");
            mgr.runtime().compileNow(callerId, false);

            Identifier argsId = Identifier.fromNamespaceAndPath("dm26", "args");
            int threshold = PackratEngineConfig.PRODUCTION.promotionThreshold();

            // 1. Shape 1 (`op = "add"`) -> activates DirectTier4Mono
            setMacroArgs(storage, argsId, "add", 5);
            for (int i = 0; i < threshold; i++) {
                assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            }
            assertTrue(mgr.runtime().hasDirectMacroOverride(macroId),
                    "Single-shape stabilized Tier-4 macro MUST install DirectTier4Mono");

            long hitsBefore = mgr.packratTier4Hits();
            setMacroArgs(storage, argsId, "add", 7);
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            assertEquals(hitsBefore + 1, mgr.packratTier4Hits());
            assertEquals(threshold * 5 + 7, ScoreRuntimeOps.getNamedScore(level, "#direct_sum", "out"));

            // 2. Shape 2 (`op = "remove"`) -> upgrades to DirectTier4Bi
            setMacroArgs(storage, argsId, "remove", 2);
            for (int i = 0; i < threshold; i++) {
                assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            }
            assertTrue(mgr.runtime().hasDirectMacroOverride(macroId),
                    "Two-shape stabilized Tier-4 macro MUST upgrade to DirectTier4Bi");

            long biHitsBefore = mgr.packratTier4Hits();
            setMacroArgs(storage, argsId, "add", 10);
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            setMacroArgs(storage, argsId, "remove", 4);
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            assertEquals(biHitsBefore + 2, mgr.packratTier4Hits());
            int expectedScore = threshold * 5 + 7 - threshold * 2 + 10 - 4;
            assertEquals(expectedScore, ScoreRuntimeOps.getNamedScore(level, "#direct_sum", "out"));

            // 3. Guest (low perm) misses admin DirectTier4Bi perm check safely without hitting admin Tier-4 invoker
            long preGuestHits = mgr.packratTier4Hits();
            setMacroArgs(storage, argsId, "add", 99);
            mgr.tryExecuteEntry(callerFn, guest, null, null);
            assertEquals(preGuestHits, mgr.packratTier4Hits(),
                    "Low-perm guest must miss DirectTier4Bi perm check and never execute admin Tier-4 invoker");
            assertTrue(mgr.runtime().hasDirectMacroOverride(macroId),
                    "Guest perm-mismatch fallback must leave admin DirectTier4Bi intact");
            setMacroArgs(storage, argsId, "add", 1);
            assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            assertEquals(preGuestHits + 1, mgr.packratTier4Hits(),
                    "Admin must continue hitting DirectTier4Bi after guest fallback");

            // 4. Shape 3 (`op = "set"`) -> detaches direct override cleanly
            setMacroArgs(storage, argsId, "set", 123);
            for (int i = 0; i < threshold; i++) {
                assertEquals(ExecOutcome.EXECUTED_OK, mgr.tryExecuteEntry(callerFn, admin, null, null));
            }
            assertFalse(mgr.runtime().hasDirectMacroOverride(macroId));
            assertEquals(123, ScoreRuntimeOps.getNamedScore(level, "#direct_sum", "out"));

            // 5. Objective invalidation cleanly tears down
            mgr.invalidateScoreboardAssumptions("out", "test_objective_change");
            assertFalse(mgr.runtime().hasDirectMacroOverride(macroId));
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    void plainCallSlotDispatchesAndTogglesCleanlyWithServerJitManager() throws Exception {
        StubServer srv = alloc(StubServer.class);
        try {
            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            sb.addObjective("s", ObjectiveCriteria.DUMMY, Component.literal("s"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            srv.sb = sb;

            StubLevel level = alloc(StubLevel.class);
            level.srv = srv;
            level.sb = sb;
            level.rules = new GameRules(net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
            setField(level, ServerLevel.class, "server", srv);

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
            hubSrc.append("function hub26:sub\n");
            hubSrc.append("scoreboard players add #hub_sum s 1\n");

            IrPack pack = new McFunctionParser.PackSourceBuilder()
                    .dummyObjective("s")
                    .function("hub26:sub", subSrc.toString())
                    .function("hub26:hub", hubSrc.toString())
                    .function("hub26:root", """
                            scoreboard players set #flag s 1
                            function hub26:hub
                            """)
                    .build();

            ResourceId rootId = ResourceId.parse("hub26:root");
            ResourceId hubId = ResourceId.parse("hub26:hub");
            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            assertTrue(mgr.supportsPlainCallSlots());
            mgr.runtime().setTier2ClusterThreshold(6);
            mgr.runtime().reload(
                    LazyFunctionProvider.fromStaticPack(pack),
                    (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {
                        int delta = id.equals(hubId) ? 5 : 4;
                        ScoreRuntimeOps.setNamedScore(lv, "#hub_sum", "s",
                                ScoreRuntimeOps.getNamedScore(lv, "#hub_sum", "s") + delta);
                    });

            mgr.runtime().compileNow(hubId, false);
            mgr.runtime().compileNow(rootId, false);

            PlainTextFunction<CommandSourceStack> rootFn = new PlainTextFunction<>(
                    Identifier.fromNamespaceAndPath("hub26", "root"), List.of());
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

            var rootSlot = mgr.resolvePlainCallSlot(rootId);
            assertNotNull(rootSlot.activeEntry);
            mgr.setEnabled(false);
            assertNull(rootSlot.activeEntry);
            mgr.setEnabled(true);
            assertNotNull(rootSlot.activeEntry);
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    private static void setMacroArgs(CommandStorage storage, Identifier argsId, String op, int v) {
        CompoundTag root = new CompoundTag();
        CompoundTag p = new CompoundTag();
        p.putString("op", op);
        p.putInt("v", v);
        root.put("p", p);
        storage.set(argsId, root);
    }
}
