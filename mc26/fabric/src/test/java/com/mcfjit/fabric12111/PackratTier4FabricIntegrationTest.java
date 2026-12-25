package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.util.profiling.InactiveProfiler;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
//? }
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
//? if <26.4 {
//import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
//? }
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.OperationArgument;
import net.minecraft.commands.arguments.RangeArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live MC 26.1.2 / 26.3 / 26.4.1 integration tests for {@link McPackratArgumentBindings},
 * {@link BrigadierIncrementalMacroEngine} (including MC 26.4 {@code ParseContext} source),
 * Tier-3 ASM Spine with 50-key SNBT &amp; opaque modded arguments, and {@link ServerRuntimeCaches}
 * reload/scoreboard eviction lifecycle.
 */
class PackratTier4FabricIntegrationTest {

    private static Unsafe UNSAFE;

    private static final class CustomModArg implements ArgumentType<String> {
        final AtomicInteger parseCalls = new AtomicInteger();

        @Override
        public String parse(StringReader reader) throws CommandSyntaxException {
            parseCalls.incrementAndGet();
            int start = reader.getCursor();
            if (!reader.canRead() || reader.peek() != '@') {
                throw CommandSyntaxException.BUILT_IN_EXCEPTIONS.dispatcherExpectedArgumentSeparator()
                        .createWithContext(reader);
            }
            while (reader.canRead() && reader.peek() != ' ') {
                reader.skip();
            }
            return "MOD:" + reader.getString().substring(start, reader.getCursor());
        }
    }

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

    private static Object makeParseSource(boolean highPerm) {
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(1.0, 64.0, -2.0),
                new Vec2(15.0f, 90.0f),
                null,
                highPerm ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL,
                Component.literal(highPerm ? "Admin" : "Guest"),
                null
        );
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        CommandSource.NULL,
        //        new Vec3(1.0, 64.0, -2.0),
        //        new Vec2(15.0f, 90.0f),
        //        null,
        //        highPerm ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL,
        //        highPerm ? "Admin" : "Guest",
        //        Component.literal(highPerm ? "Admin" : "Guest"),
        //        null,
        //        null
        //);
        //? }
        //? if >=26.4 {
        return new ParseContext.Simple(
                css.permissions(),
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY),
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
                ValidationWrapper.Provider.IMMEDIATE);
        //? } else {
        //return css;
        //? }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static CommandDispatcher<Object> buildMc26Dispatcher(
            CustomModArg modArg,
            AtomicReference<CompoundTag> lastModTag
    ) {
        CommandDispatcher<Object> d = new CommandDispatcher<>();
        d.register(LiteralArgumentBuilder.<Object>literal("scoreboard")
                .then(LiteralArgumentBuilder.<Object>literal("players")
                        .then(LiteralArgumentBuilder.<Object>literal("set")
                                .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                "targets", ScoreHolderArgument.scoreHolders())
                                        .then(RequiredArgumentBuilder.<Object, String>argument(
                                                        "objective", ObjectiveArgument.objective())
                                                .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                "score", IntegerArgumentType.integer())
                                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "score"))))))
                        .then(LiteralArgumentBuilder.<Object>literal("add")
                                .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                "targets", ScoreHolderArgument.scoreHolders())
                                        .then(RequiredArgumentBuilder.<Object, String>argument(
                                                        "objective", ObjectiveArgument.objective())
                                                .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                "score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "score"))))))));

        d.register(LiteralArgumentBuilder.<Object>literal("probe")
                .then(LiteralArgumentBuilder.<Object>literal("nbt")
                        .then(RequiredArgumentBuilder.<Object, Tag>argument("v", NbtTagArgument.nbtTag())
                                .executes(ctx -> 1)))
                .then(LiteralArgumentBuilder.<Object>literal("pos")
                        .then(RequiredArgumentBuilder.<Object, Object>argument("p", (ArgumentType<Object>) (ArgumentType<?>) Vec3Argument.vec3())
                                .executes(ctx -> 1)))
                .then(LiteralArgumentBuilder.<Object>literal("bpos")
                        .then(RequiredArgumentBuilder.<Object, Object>argument("p", (ArgumentType<Object>) (ArgumentType<?>) BlockPosArgument.blockPos())
                                .executes(ctx -> 1)))
                .then(LiteralArgumentBuilder.<Object>literal("rot")
                        .then(RequiredArgumentBuilder.<Object, Object>argument("r", (ArgumentType<Object>) (ArgumentType<?>) RotationArgument.rotation())
                                .executes(ctx -> 1)))
                .then(LiteralArgumentBuilder.<Object>literal("range")
                        .then(RequiredArgumentBuilder.<Object, Object>argument("r", (ArgumentType<Object>) (ArgumentType<?>) RangeArgument.intRange())
                                .executes(ctx -> 1)))
                .then(LiteralArgumentBuilder.<Object>literal("swiz")
                        .then(RequiredArgumentBuilder.<Object, Object>argument("s", (ArgumentType<Object>) (ArgumentType<?>) SwizzleArgument.swizzle())
                                .executes(ctx -> 1)))
                .then(LiteralArgumentBuilder.<Object>literal("id")
                        .then(RequiredArgumentBuilder.<Object, Object>argument("id", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                .executes(ctx -> 1))));

        d.register(LiteralArgumentBuilder.<Object>literal("mymod_cmd")
                .then(RequiredArgumentBuilder.<Object, String>argument("handle", modArg)
                        .then(RequiredArgumentBuilder.<Object, CompoundTag>argument("payload", CompoundTagArgument.compoundTag())
                                .executes(ctx -> {
                                    lastModTag.set(CompoundTagArgument.getCompoundTag(ctx, "payload"));
                                    return 1;
                                }))));
        return d;
    }

    @Test
    void mc26PackratBindingsFiftyKeySnbtTypedArraysCoordsAndCacheLifecycle() {
        CustomModArg modArg = new CustomModArg();
        AtomicReference<CompoundTag> lastModTag = new AtomicReference<>();
        CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(modArg, lastModTag);
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
        Object admin = makeParseSource(true);

        BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);

        // 1. 50-key SNBT compound + opaque modded arg reuses unchanged sibling keys & opaque arg via Tier-1 shift
        StringBuilder sb = new StringBuilder("mymod_cmd $(h) {");
        for (int i = 0; i < 49; i++) {
            sb.append("k").append(i).append(':').append(i).append(',');
        }
        sb.append("hot:$(v)}");
        var line = engine.compileLine(sb.toString());

        for (int i = 0; i < 8; i++) {
            var res = line.instantiate(admin, Map.of("h", "@mc26", "v", i));
            assertTrue(res.succeeded());
            CompoundTag tag = res.chain().getTopContext().getArgument("payload", CompoundTag.class);
            assertEquals(50, tag.size());
            assertEquals(i, ((IntTag) tag.get("hot")).value());
            assertEquals(48, ((IntTag) tag.get("k48")).value());
        }
        assertTrue(line.statsFor(admin).incrementalShiftParses() > 0, "Expected Tier-1 incremental shift hits on MC 26.x");
        int parsesBefore = modArg.parseCalls.get();
        var hit = line.instantiate(admin, Map.of("h", "@mc26", "v", 777));
        assertTrue(hit.succeeded());
        assertEquals(ExecutionTier.INCREMENTAL_EDIT_SHIFT, hit.tier());
        assertEquals(parsesBefore, modArg.parseCalls.get(), "Opaque mod arg should be reused on Tier-1 shift hit");

        // 2. ByteArrayTag & LongArrayTag preserve exact MC 26.x Tag classes
        var nbtLine = engine.compileLine("probe nbt $(v)");
        var bRes = nbtLine.instantiate(admin, Map.of("v", "[B;1b,2b]"));
        assertTrue(bRes.succeeded());
        assertInstanceOf(ByteArrayTag.class, bRes.chain().getTopContext().getArgument("v", Tag.class));

        var lRes = nbtLine.instantiate(admin, Map.of("v", "[L;5L,6L]"));
        assertTrue(lRes.succeeded());
        assertInstanceOf(LongArrayTag.class, lRes.chain().getTopContext().getArgument("v", Tag.class));

        // 3. Coordinates, BlockPos, Rotation, Range, Swizzle, Identifier
        assertTrue(engine.compileLine("probe bpos $(x) 64 0").instantiate(admin, Map.of("x", 12)).succeeded());
        assertFalse(engine.compileLine("probe bpos $(x) 64 0").instantiate(admin, Map.of("x", "12.5")).succeeded());
        assertTrue(engine.compileLine("probe rot ~$(y) 0").instantiate(admin, Map.of("y", 30)).succeeded());
        assertTrue(engine.compileLine("probe range $(r)").instantiate(admin, Map.of("r", "1..20")).succeeded());
        assertTrue(engine.compileLine("probe swiz $(s)").instantiate(admin, Map.of("s", "xyz")).succeeded());
        assertTrue(engine.compileLine("probe id $(i)").instantiate(admin, Map.of("i", "demo:foo/bar")).succeeded());

        // 4. ServerRuntimeCaches reload & scoreboard clear lifecycle
        MinecraftServer srv = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            BrigadierIncrementalMacroEngine<Object> cachedEngine =
                    mgr.caches().getOrCreatePackratEngine(dispatcher, unpacker);
            assertSame(cachedEngine, mgr.caches().getOrCreatePackratEngine(dispatcher, unpacker));
            mgr.caches().clearOnReload();
            assertNotSame(cachedEngine, mgr.caches().getOrCreatePackratEngine(dispatcher, unpacker));
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    private static class ScoreStubServer extends DedicatedServer {
        ServerScoreboard sb;
        CommandStorage storage;
        net.minecraft.commands.Commands stubCommands;
        net.minecraft.server.ServerFunctionManager stubFunctions;
        ScoreStubServer() {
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
        @Override public net.minecraft.server.ServerFunctionManager getFunctions() { return stubFunctions; }
        @Override public net.minecraft.server.permissions.PermissionSet getFunctionCompilationPermissions() {
            return LevelBasedPermissionSet.GAMEMASTER;
        }
        @Override public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        }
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

    private static class ScoreStubLevel extends ServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        List<net.minecraft.world.entity.Entity> stubEntities = List.of();
        ScoreStubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public net.minecraft.world.entity.Entity getEntity(java.util.UUID uuid) {
            return null;
        }
        @Override public Iterable<net.minecraft.world.entity.Entity> getAllEntities() {
            return stubEntities != null ? stubEntities : List.of();
        }
    }

    @Test
    void waveR4WholeFunctionAtomicMixedMacroExecutesSingleClassUnboxedAndRollsBackOnGuardFailure() {
        ScoreStubServer srv = alloc(ScoreStubServer.class);
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        srv.sb = sb;

        ScoreStubLevel level = alloc(ScoreStubLevel.class);
        level.srv = srv;
        level.sb = sb;

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(new CustomModArg(), new AtomicReference<>());
            Object admin = makeParseSource(true);
            Object guest = makeParseSource(false);

            var plainParse = dispatcher.parse("scoreboard players set #base pts 10", admin);
            var plainChain = com.mojang.brigadier.context.ContextChain.tryFlatten(
                    plainParse.getContext().build("scoreboard players set #base pts 10")).orElseThrow();

            PackratEngineConfig fastCfg = PackratEngineConfig.DEFAULT;
            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), Mc26ArgUnpacker.DEFAULT, fastCfg);

            Tier4FusedMacroFunction<Object> wholeFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("wave4", "mc26_atomic"),
                    engine,
                    List.of(
                            new Tier4FusedMacroFunction.FunctionLine.PlainLine<>(
                                    plainChain, null, "scoreboard players set #base pts 10", 1),
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                                    StringTemplateParser.parse("scoreboard players $(op) #base pts $(a)"),
                                    "scoreboard players $(op) #base pts $(a)", 2),
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                                    StringTemplateParser.parse("scoreboard players add #base pts $(b)"),
                                    "scoreboard players add #base pts $(b)", 3)
                    ),
                    List.of("op", "a", "b"),
                    new BrigadierToIrLifter.LiftOptions(Map.of("pts", ObjectiveKind.DUMMY), null, null),
                    mgr.tier4FusedCompiler()
            );

            // Warmup -> promotes whole 3-line function into ONE Wave R3 single-class unboxed HiddenClass!
            assertTrue(wholeFn.observeAndLearnFromRawArgs(admin, new Object[]{"add", 1, 2}));
            assertTrue(wholeFn.observeAndLearnFromRawArgs(admin, new Object[]{"add", 3, 4}));
            assertEquals(1, wholeFn.stats().compiledShapes());
            assertEquals(1, wholeFn.stats().compiledZeroStringifyShapes());

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.remainingQuota = 10_000;

            // 1. Whole-function Tier-4 execution mutates real MC 26 ServerScoreboard across all 3 lines: 10 + 20 + 12 = 42!
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#base"), ptsObj).set(999);
            assertTrue(wholeFn.tryExecuteFused(
                    admin, new Object[]{"add", 20, 12},
                    state, level, null, 0.0, 64.0, 0.0, 0f, 0f, 0));
            assertEquals(42, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#base"), ptsObj).value());
            assertEquals(1L, wholeFn.stats().tier4Hits());

            // 2. Atomic rollback on line-3 injection: line-1 `set #base 10` NEVER runs!
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#base"), ptsObj).set(888);
            assertFalse(wholeFn.tryExecuteFused(
                    admin, new Object[]{"add", 20, "12 run say pwned"},
                    state, level, null, 0.0, 64.0, 0.0, 0f, 0f, 0));
            assertEquals(888, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#base"), ptsObj).value());

            // 3. Permission isolation: guest MUST NOT hit admin's compiled whole-function HiddenClass!
            assertFalse(wholeFn.tryExecuteFused(
                    guest, new Object[]{"add", 1, 2},
                    state, level, null, 0.0, 64.0, 0.0, 0f, 0f, 0));
            assertEquals(888, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#base"), ptsObj).value());
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void phase1BlueprintDirectLeafZeroQueueBypassAndTier4PerLineLastResultWriteback() {
        ScoreStubServer srv = alloc(ScoreStubServer.class);
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        srv.sb = sb;

        ScoreStubLevel level = alloc(ScoreStubLevel.class);
        level.srv = srv;
        level.sb = sb;

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            AtomicInteger leafCalls = new AtomicInteger();
            AtomicInteger leafLastArg = new AtomicInteger();
            SimpleCommandExceptionType failErr = new SimpleCommandExceptionType(Component.literal("neg"));

            CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(new CustomModArg(), new AtomicReference<>());
            // Register LEAF_SAFE command ("say") returning n * 3 (or throwing CommandSyntaxException for n < 0)
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("say")
                    .then(RequiredArgumentBuilder.<Object, Integer>argument("n", IntegerArgumentType.integer())
                            .executes(ctx -> {
                                int n = IntegerArgumentType.getInteger(ctx, "n");
                                if (n < 0) {
                                    throw failErr.create();
                                }
                                leafCalls.incrementAndGet();
                                leafLastArg.set(n);
                                return n * 3;
                            })));
            // Register `execute if score <target> <obj> matches <range> run <cmd>` for native conditional writeback test
            var execRoot = dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute"));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute")
                    .then(LiteralArgumentBuilder.<Object>literal("run").redirect(dispatcher.getRoot()))
                    .then(LiteralArgumentBuilder.<Object>literal("if")
                            .then(LiteralArgumentBuilder.<Object>literal("score")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "target", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolder())
                                            .then(RequiredArgumentBuilder.<Object, String>argument("targetObjective", ObjectiveArgument.objective())
                                                    .then(LiteralArgumentBuilder.<Object>literal("matches")
                                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                                            "range", (ArgumentType<Object>) (ArgumentType<?>) RangeArgument.intRange())
                                                                    .fork(execRoot, ctx -> List.of(ctx.getSource()))
                                                                    .executes(ctx -> 1))))))));

            Object adminParseSrc = makeParseSource(true);
            //? if >=26.3 {
            CommandSourceStack adminCss = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(1.0, 64.0, -2.0),
                    new Vec2(15.0f, 90.0f),
                    level,
                    LevelBasedPermissionSet.OWNER,
                    Component.literal("Admin"),
                    null
            );
            //? } else {
            //CommandSourceStack adminCss = new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(1.0, 64.0, -2.0),
            //        new Vec2(15.0f, 90.0f),
            //        level,
            //        LevelBasedPermissionSet.OWNER,
            //        "Admin",
            //        Component.literal("Admin"),
            //        srv,
            //        null
            //);
            //? }

            Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);

            // 1. ParameterizedChainBlueprint direct-leaf (`LEAF_SAFE`) execution with ZERO ExecutionContext queueing!
            var sayTpl = StringTemplateParser.parse("say $(n)");
            var sayExp = com.mcfjit.frontend.packrat.macro.TemplateEditBuilder.expandInitial(sayTpl, Map.of("n", "14"));
            assertNotNull(sayExp);
            var sayInput = new com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput<>(
                    sayExp.expandedText(), adminParseSrc, unpacker.permissionCacheKey(adminParseSrc), engine.maxRedirectDepth());
            var sayMemo = new com.mcfjit.frontend.packrat.core.MemoTable(sayInput.rawLength(), 0, 128);
            var sayPstate = new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(sayInput, sayMemo, 0, 0, true);
            assertNotNull(engine.projectedGrammar().grammar().parse(sayPstate));
            var saySpine = com.mcfjit.frontend.packrat.jit.SpineIrBuilder.build(
                    engine.projectedGrammar().grammar(), sayPstate.trace(), sayMemo, sayExp);
            assertNotNull(saySpine);
            var sayExtracted = com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.extract(
                    saySpine, sayTpl, sayExp, unpacker, adminParseSrc);
            assertNotNull(sayExtracted);
            ParameterizedChainBlueprint<Object> bp =
                    ParameterizedChainBlueprint.tryCreate(sayExtracted.stages());
            assertNotNull(bp);
            assertTrue(bp.isSingleExecuteStage(), "Single-stage `say $(n)` blueprint MUST report isSingleExecuteStage()");
            assertNotNull(bp.singleStageCommand());

            Object linkedRaw = CommandDispatchRuntimeOps.linkConstPoolEntry(bp);
            assertInstanceOf(CommandDispatchRuntimeOps.LinkedBlueprintAction.class, linkedRaw);
            CommandDispatchRuntimeOps.LinkedBlueprintAction lba =
                    (CommandDispatchRuntimeOps.LinkedBlueprintAction) linkedRaw;
            assertEquals(CommandDispatchRuntimeOps.LEAF_SAFE, lba.leafMode, "`say` MUST pre-link as LEAF_SAFE");
            Object linkedPayload = CommandDispatchRuntimeOps.linkConstPoolEntry(
                    VanillaCommandPayload.forTemplate(bp, "say $(n)"));
            assertInstanceOf(CommandDispatchRuntimeOps.LinkedBlueprintAction.class, linkedPayload);

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 1000;
            state.matX = 1.0;
            state.matY = 64.0;
            state.matZ = -2.0;
            state.matYaw = 90.0f;
            state.matPitch = 15.0f;
            state.executionContext = null; // NO ExecutionContext mounted!

            long fastBefore = mgr.macroTemplateFastDispatches();
            CommandDispatchRuntimeOps.invokeTemplateAction(
                    state, level, linkedRaw, false, new Object[]{14}, List.of("__hole_0"));
            assertTrue(state.lastSuccess);
            assertEquals(42, state.lastResult, "Direct-leaf blueprint MUST return exact Vanilla result (14 * 3 = 42)");
            assertEquals(1, leafCalls.get());
            assertEquals(14, leafLastArg.get());
            assertEquals(fastBefore + 1, mgr.macroTemplateFastDispatches());
            assertEquals(999, state.remainingQuota);

            // Also verify with a mounted ExecutionContext (zero queueing!) & unlinked raw blueprint
            ExecutionContext<CommandSourceStack> mountedEc = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
            state.executionContext = mountedEc;
            CommandDispatchRuntimeOps.invokeTemplateAction(
                    state, level, bp, false, new Object[]{7}, List.of("__hole_0"));
            assertTrue(state.lastSuccess);
            assertEquals(21, state.lastResult);
            assertEquals(2, leafCalls.get());
            assertEquals(fastBefore + 2, mgr.macroTemplateFastDispatches());

            // CommandSyntaxException from direct-leaf sets lastSuccess=false, lastResult=0 cleanly
            CommandDispatchRuntimeOps.invokeTemplateAction(
                    state, level, linkedPayload, false, new Object[]{-5}, List.of("__hole_0"));
            assertFalse(state.lastSuccess);
            assertEquals(0, state.lastResult);

            // 2. Tier4FusedMacroLine native per-line execution updates JitExecState.lastSuccess & lastResult!
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    Map.of("pts", ObjectiveKind.DUMMY), null, null);
            Tier4FusedMacroLine<Object> addLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("scoreboard players add #p1 pts $(val)"),
                    List.of("val"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 1; i <= 2; i++) {
                assertTrue(addLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{i}, Map.of("val", i)).succeeded());
            }
            assertEquals(1, addLine.stats().compiledZeroStringifyShapes());

            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p1"), ptsObj).set(10);
            state.lastSuccess = false;
            state.lastResult = -777;
            assertTrue(addLine.tryExecuteFused(adminParseSrc, new Object[]{32}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(42, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#p1"), ptsObj).value());
            assertTrue(state.lastSuccess, "Tier4FusedMacroLine native execution MUST write lastSuccess=true back to JitExecState");
            assertEquals(42, state.lastResult, "Tier4FusedMacroLine native execution MUST write lastResult=42 back to JitExecState");

            // Native `execute if score #p1 pts matches 42 run scoreboard players set #out pts $(v)` per-line writeback!
            Tier4FusedMacroLine<Object> condLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("execute if score #p1 pts matches 42 run scoreboard players set #out pts $(v)"),
                    List.of("v"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 1; i <= 2; i++) {
                assertTrue(condLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{i}, Map.of("v", i)).succeeded());
            }
            assertEquals(1, condLine.stats().compiledZeroStringifyShapes());

            // Match (#p1 == 42): sets #out = 77 and writes (true, 77) back to JitExecState!
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p1"), ptsObj).set(42);
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#out"), ptsObj).set(0);
            state.lastSuccess = false;
            state.lastResult = -1;
            assertTrue(condLine.tryExecuteFused(adminParseSrc, new Object[]{77}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(77, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#out"), ptsObj).value());
            assertTrue(state.lastSuccess, "Matching native `execute if score ... run` MUST write lastSuccess=true");
            assertEquals(77, state.lastResult, "Matching native `execute if score ... run` MUST write lastResult=77");

            // Mismatch (#p1 == 999): skips `set #out` and writes (false, 0) back to JitExecState!
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p1"), ptsObj).set(999);
            state.lastSuccess = true;
            state.lastResult = 555;
            assertTrue(condLine.tryExecuteFused(adminParseSrc, new Object[]{88}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(77, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#out"), ptsObj).value(),
                    "Mismatched condition MUST NOT overwrite #out");
            assertFalse(state.lastSuccess, "Non-matching native `execute if score ... run` MUST write lastSuccess=false");
            assertEquals(0, state.lastResult, "Non-matching native `execute if score ... run` MUST write lastResult=0");
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void phase2Domain1AbiContractBindingsDynamicScoreboardCseAndDynamicFunctions() throws Exception {
        // 1. Reflection ABI verification covering ALL 17 new Phase 2 OpRegistry ops!
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        ScoreStubServer srv = alloc(ScoreStubServer.class);
        try {
            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            Objective dynA = sb.addObjective("dyn_a", ObjectiveCriteria.DUMMY, Component.literal("dyn_a"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            Objective dynB = sb.addObjective("dyn_b", ObjectiveCriteria.DUMMY, Component.literal("dyn_b"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            Objective roObj = sb.addObjective("ro_health", ObjectiveCriteria.HEALTH, Component.literal("ro"),
                    ObjectiveCriteria.RenderType.HEARTS, false, null);
            Objective trigObj = sb.addObjective("trig_x", ObjectiveCriteria.TRIGGER, Component.literal("trig"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            Objective staticOut = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            srv.sb = sb;

            ScoreStubLevel level = alloc(ScoreStubLevel.class);
            level.srv = srv;
            level.sb = sb;
            setField(level, ServerLevel.class, "server", srv);

            CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(new CustomModArg(), new AtomicReference<>());
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("scoreboard")
                    .then(LiteralArgumentBuilder.<Object>literal("players")
                            .then(LiteralArgumentBuilder.<Object>literal("get")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "target", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolder())
                                            .then(RequiredArgumentBuilder.<Object, String>argument("objective", ObjectiveArgument.objective())
                                                    .executes(c -> 1))))
                            .then(LiteralArgumentBuilder.<Object>literal("reset")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "targets", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolders())
                                            .executes(c -> 1)
                                            .then(RequiredArgumentBuilder.<Object, String>argument("objective", ObjectiveArgument.objective())
                                                    .executes(c -> 1))))
                            .then(LiteralArgumentBuilder.<Object>literal("enable")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "targets", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument("objective", ObjectiveArgument.objective())
                                                    .executes(c -> 1))))
                            .then(LiteralArgumentBuilder.<Object>literal("operation")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "targets", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument("targetObjective", ObjectiveArgument.objective())
                                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                                    "operation", (ArgumentType<Object>) (ArgumentType<?>) OperationArgument.operation())
                                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                                            "source", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolders())
                                                                    .then(RequiredArgumentBuilder.<Object, String>argument("sourceObjective", ObjectiveArgument.objective())
                                                                            .executes(c -> 1)))))))));
            var execRoot = dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute"));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute")
                    .then(LiteralArgumentBuilder.<Object>literal("run").redirect(dispatcher.getRoot()))
                    .then(LiteralArgumentBuilder.<Object>literal("if")
                            .then(LiteralArgumentBuilder.<Object>literal("score")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "target", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolder())
                                            .then(RequiredArgumentBuilder.<Object, String>argument("targetObjective", ObjectiveArgument.objective())
                                                    .then(LiteralArgumentBuilder.<Object>literal("matches")
                                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                                            "range", (ArgumentType<Object>) (ArgumentType<?>) RangeArgument.intRange())
                                                                    .fork(execRoot, ctx -> List.of(ctx.getSource()))
                                                                    .executes(ctx -> 1))))))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("function")
                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                    "name", (ArgumentType<Object>) (ArgumentType<?>) FunctionArgument.functions())
                            .executes(c -> 1)
                            .then(RequiredArgumentBuilder.<Object, CompoundTag>argument("arguments", CompoundTagArgument.compoundTag())
                                    .executes(c -> 1))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("p2bind")
                    .then(LiteralArgumentBuilder.<Object>literal("frange")
                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                    "r", (ArgumentType<Object>) (ArgumentType<?>) RangeArgument.floatRange()).executes(c -> 1)))
                    .then(LiteralArgumentBuilder.<Object>literal("dim")
                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                    "d", (ArgumentType<Object>) (ArgumentType<?>) DimensionArgument.dimension()).executes(c -> 1)))
                    .then(LiteralArgumentBuilder.<Object>literal("fn")
                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                    "f", (ArgumentType<Object>) (ArgumentType<?>) FunctionArgument.functions()).executes(c -> 1))));

            StubCommands fakeCommands = alloc(StubCommands.class);
            //? if >=26.4 {
            net.minecraft.commands.ParseBox box = alloc(net.minecraft.commands.ParseBox.class);
            setField(box, net.minecraft.commands.CommandBox.class, "dispatcher", dispatcher);
            fakeCommands.stubBox = box;
            //? } else {
            //fakeCommands.disp = (CommandDispatcher<CommandSourceStack>) (CommandDispatcher<?>) dispatcher;
            //? }
            srv.stubCommands = fakeCommands;

            Object adminParseSrc = makeParseSource(true);
            //? if >=26.3 {
            CommandSourceStack adminCss = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(1.0, 64.0, -2.0),
                    new Vec2(15.0f, 90.0f),
                    level,
                    LevelBasedPermissionSet.OWNER,
                    Component.literal("Admin"),
                    srv
            );
            //? } else {
            //CommandSourceStack adminCss = new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(1.0, 64.0, -2.0),
            //        new Vec2(15.0f, 90.0f),
            //        level,
            //        LevelBasedPermissionSet.OWNER,
            //        "Admin",
            //        Component.literal("Admin"),
            //        srv,
            //        null
            //);
            //? }

            // Register target plain & macro functions on ServerFunctionLibrary + ServerJitManager
            Identifier dynCalleeId = Identifier.fromNamespaceAndPath("p2", "dyn_callee");
            Identifier staticCalleeId = Identifier.fromNamespaceAndPath("p2", "static_callee");
            String dynCmd = "scoreboard players add #fn_hits out 10";
            List<String> dynCalleeSrc = List.of(dynCmd);
            List<String> staticCalleeSrc = List.of("$scoreboard players set #x_got out $(x)", "$scoreboard players set #y_got out $(y)");
            FunctionSourceCapture.record(dynCalleeId, dynCalleeSrc);
            FunctionSourceCapture.record(staticCalleeId, staticCalleeSrc);
            var dynParse = dispatcher.parse(dynCmd, adminParseSrc);
            var dynChain = (com.mojang.brigadier.context.ContextChain<CommandSourceStack>)
                    (com.mojang.brigadier.context.ContextChain<?>) com.mojang.brigadier.context.ContextChain
                            .tryFlatten(dynParse.getContext().build(dynCmd)).orElseThrow();
            CommandFunction<CommandSourceStack> dynCalleeFn = new PlainTextFunction<>(
                    dynCalleeId, List.of(new net.minecraft.commands.execution.tasks.BuildContexts.Unbound<>(dynCmd, dynChain)));
            //? if >=26.4 {
            CommandDispatcher<CommandSourceStack> cssDisp = new CommandDispatcher<>();
            net.minecraft.server.commands.ScoreboardCommand.register(cssDisp);
            net.minecraft.commands.ParseBox cssBox = net.minecraft.commands.ParseBox.fromFullTree(cssDisp);
            ParseContext cssParseCtx = new ParseContext.Simple(
                    LevelBasedPermissionSet.OWNER,
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY),
                    net.minecraft.world.flag.FeatureFlags.VANILLA_SET,
                    ValidationWrapper.Provider.IMMEDIATE);
            CommandFunction<CommandSourceStack> staticCalleeFn = CommandFunction.fromLines(
                    staticCalleeId, id -> reader -> cssBox.parse(reader, cssParseCtx).unpack(), staticCalleeSrc);
            //? } else {
            //CommandFunction<CommandSourceStack> staticCalleeFn = CommandFunction.fromLines(
            //        staticCalleeId, (CommandDispatcher<CommandSourceStack>) (CommandDispatcher<?>) dispatcher,
            //        adminCss, staticCalleeSrc);
            //? }
            ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
            setField(fakeLib, ServerFunctionLibrary.class, "functions",
                    Map.of(dynCalleeId, dynCalleeFn, staticCalleeId, staticCalleeFn));
            setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());

            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            mgr.onReload(fakeLib);

            Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    Map.of("out", ObjectiveKind.DUMMY, "dyn_a", ObjectiveKind.DUMMY, "dyn_b", ObjectiveKind.DUMMY),
                    null, null);

            // 2. Verify McPackratArgumentBindings for RangeArgument.Floats, DimensionArgument, FunctionArgument
            for (String[] pair : new String[][]{
                    {"p2bind frange 0.5..$(hi)", "hi", "10.25"},
                    {"p2bind frange $(lo)..2.5", "lo", "-1.5"},
                    {"p2bind dim minecraft:$(d)", "d", "the_nether"},
                    {"p2bind fn p2:$(f)", "f", "dyn_callee"}
            }) {
                var line = engine.compileLine(pair[0]);
                var eval = line.instantiate(adminParseSrc, Map.of(pair[1], pair[2]));
                assertTrue(eval.succeeded(), "Packrat binding MUST succeed for: " + pair[0]);
                var vanilla = dispatcher.parse(eval.expandedText(), adminParseSrc);
                assertFalse(vanilla.getReader().canRead());
                assertTrue(vanilla.getExceptions().isEmpty());
            }
            assertFalse(engine.compileLine("p2bind frange 10.5..$(hi)").instantiate(adminParseSrc, Map.of("hi", "2.0")).succeeded());
            assertFalse(engine.compileLine("p2bind dim minecraft:$(d)").instantiate(adminParseSrc, Map.of("d", "BadUpper")).succeeded());

            // 3. Multi-line dynamic objective scoreboard Tier-4 execution + missing/read-only parity!
            String l1 = "scoreboard players set #hero $(obj) $(v)";
            String l2 = "scoreboard players add #hero $(obj) 5";
            String l3 = "execute if score #hero $(obj) matches $(lo)..100 run scoreboard players set #matched out 1";
            Tier4FusedMacroFunction<Object> dynScoreFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("p2", "dyn_sb_cse"),
                    engine,
                    List.of(
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(l1), l1, 1),
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(l2), l2, 2),
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(l3), l3, 3)
                    ),
                    List.of("obj", "v", "lo"),
                    liftOpts,
                    mgr.tier4FusedCompiler()
            );
            for (int i = 0; i < 2; i++) {
                assertTrue(dynScoreFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{"dyn_a", 10, 5}));
            }
            assertEquals(1, dynScoreFn.stats().compiledZeroStringifyShapes(),
                    "Multi-line dynamic scoreboard + partial ScoreRange MUST compile as Tier-4 Mode-1 shape!");

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 5000;

            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#matched"), staticOut).set(0);
            assertTrue(dynScoreFn.tryExecuteFused(adminParseSrc, new Object[]{"dyn_a", 20, 10}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(25, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hero"), dynA).value());
            assertEquals(1, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#matched"), staticOut).value());

            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#matched"), staticOut).set(0);
            assertTrue(dynScoreFn.tryExecuteFused(adminParseSrc, new Object[]{"dyn_b", 50, 60}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(55, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hero"), dynB).value());
            assertEquals(0, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#matched"), staticOut).value());

            // Missing & read-only objective failure semantics + enable + operation + reset
            Object missingObj = ScoreRuntimeOps.resolveObjective(level, "no_such_obj");
            assertNull(missingObj);
            ScoreRuntimeOps.scoreMutateDyn(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("#hero"), missingObj,
                    com.mcfjit.ir.model.ScoreArithKind.SET.ordinal(), 99);
            assertFalse(state.lastSuccess);
            assertEquals(0, state.lastResult);

            ScoreRuntimeOps.scoreMutateDyn(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("#hero"), roObj,
                    com.mcfjit.ir.model.ScoreArithKind.SET.ordinal(), 99);
            assertFalse(state.lastSuccess);
            assertEquals(0, state.lastResult);

            ScoreRuntimeOps.scoreMutateDyn(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("#hero"), trigObj,
                    com.mcfjit.ir.model.ScoreArithKind.ENABLE.ordinal(), 0);
            assertTrue(state.lastSuccess);
            assertEquals(1, state.lastResult);

            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#rhs"), dynA).set(7);
            ScoreRuntimeOps.scoreOpDyn(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("#hero"), dynA,
                    com.mcfjit.ir.model.ScoreArithKind.ADD.ordinal(),
                    com.mcfjit.ir.model.ScoreHolder.parse("#rhs"), dynA);
            assertTrue(state.lastSuccess);
            assertEquals(32, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hero"), dynA).value());

            ScoreRuntimeOps.scoreMutateDyn(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("#hero"), dynA,
                    com.mcfjit.ir.model.ScoreArithKind.RESET.ordinal(), 0);
            assertTrue(state.lastSuccess);
            assertNull(sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hero"), dynA));

            // 4. Dynamic `$function p2:$(fn)` AND static `$function p2:static_callee {x: $(x), y: 42}`!
            mgr.runtime().compileNow(ResourceId.of("p2", "dyn_callee"), false);
            mgr.runtime().compileNow(ResourceId.of("p2", "static_callee"), true);
            Tier4FusedMacroLine<Object> dynFnLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("function p2:$(fn)"),
                    List.of("fn"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 0; i < 2; i++) {
                assertTrue(dynFnLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{"dyn_callee"}, Map.of("fn", "dyn_callee")).succeeded());
            }
            assertEquals(1, dynFnLine.stats().compiledZeroStringifyShapes());
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#fn_hits"), staticOut).set(0);
            assertTrue(dynFnLine.tryExecuteFused(adminParseSrc, new Object[]{"dyn_callee"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#fn_hits"), staticOut).value());

            state.lastSuccess = true;
            state.lastResult = 99;
            assertTrue(dynFnLine.tryExecuteFused(adminParseSrc, new Object[]{"no_such_fn"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertFalse(state.lastSuccess);
            assertEquals(0, state.lastResult);

            Tier4FusedMacroLine<Object> staticMacroCallLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("function p2:static_callee {x: $(x), y: 42}"),
                    List.of("x"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 0; i < 2; i++) {
                assertTrue(staticMacroCallLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{7}, Map.of("x", 7)).succeeded());
            }
            assertEquals(1, staticMacroCallLine.stats().compiledZeroStringifyShapes());
            for (int w = 0; w < PackratEngineConfig.PRODUCTION.promotionThreshold(); w++) {
                assertTrue(staticMacroCallLine.tryExecuteFused(adminParseSrc, new Object[]{w + 1}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            }
            assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 promotion of p2:static_callee must complete");
            assertTrue(staticMacroCallLine.tryExecuteFused(adminParseSrc, new Object[]{123}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(123, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x_got"), staticOut).value());
            assertEquals(42, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#y_got"), staticOut).value());
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    private static final class Phase3CommandStorage extends CommandStorage {
        Map<Identifier, CompoundTag> map;

        Phase3CommandStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(Identifier id) {
            CompoundTag found = map.get(id);
            return found != null ? found : new CompoundTag();
        }

        @Override
        public void set(Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void phase3Domain2NbtMicroOpsPathSplicingAndSnbtCompletion() throws Exception {
        // 1. Reflection ABI verification covering ALL 15 new Phase 3 NBT micro-ops!
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        ScoreStubServer srv = alloc(ScoreStubServer.class);
        try {
            Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
            storage.map = new HashMap<>();
            srv.storage = storage;

            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            Objective outObj = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            srv.sb = sb;

            ScoreStubLevel level = alloc(ScoreStubLevel.class);
            level.srv = srv;
            level.sb = sb;
            setField(level, ServerLevel.class, "server", srv);

            CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(new CustomModArg(), new AtomicReference<>());
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("data")
                    .then(LiteralArgumentBuilder.<Object>literal("get")
                            .then(LiteralArgumentBuilder.<Object>literal("storage")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "source", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                            .executes(c -> 1)
                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                            "path", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                    .executes(c -> 1)
                                                    .then(RequiredArgumentBuilder.<Object, Double>argument("scale", DoubleArgumentType.doubleArg())
                                                            .executes(c -> 1))))))
                    .then(LiteralArgumentBuilder.<Object>literal("modify")
                            .then(LiteralArgumentBuilder.<Object>literal("storage")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "target", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                            "targetPath", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                    .then(LiteralArgumentBuilder.<Object>literal("set")
                                                            .then(LiteralArgumentBuilder.<Object>literal("value")
                                                                    .then(RequiredArgumentBuilder.<Object, Tag>argument("value", NbtTagArgument.nbtTag())
                                                                            .executes(c -> 1)))))))));
            var execRoot = dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute"));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute")
                    .then(LiteralArgumentBuilder.<Object>literal("run").redirect(dispatcher.getRoot()))
                    .then(LiteralArgumentBuilder.<Object>literal("store")
                            .then(LiteralArgumentBuilder.<Object>literal("result")
                                    .then(LiteralArgumentBuilder.<Object>literal("score")
                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                            "targets", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolders())
                                                    .then(RequiredArgumentBuilder.<Object, String>argument("objective", ObjectiveArgument.objective())
                                                            .redirect(execRoot))))))
                    .then(LiteralArgumentBuilder.<Object>literal("if")
                            .then(LiteralArgumentBuilder.<Object>literal("data")
                                    .then(LiteralArgumentBuilder.<Object>literal("storage")
                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                            "source", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                                    "path", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                            .fork(execRoot, ctx -> List.of(ctx.getSource()))
                                                            .executes(ctx -> 1)))))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("p3path")
                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                            "p", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath()).executes(c -> 1)));

            Object adminParseSrc = makeParseSource(true);
            //? if >=26.3 {
            CommandSourceStack adminCss = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(1.0, 64.0, -2.0),
                    new Vec2(15.0f, 90.0f),
                    level,
                    LevelBasedPermissionSet.OWNER,
                    Component.literal("Admin"),
                    null
            );
            //? } else {
            //CommandSourceStack adminCss = new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(1.0, 64.0, -2.0),
            //        new Vec2(15.0f, 90.0f),
            //        level,
            //        LevelBasedPermissionSet.OWNER,
            //        "Admin",
            //        Component.literal("Admin"),
            //        srv,
            //        null
            //);
            //? }

            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    Map.of("out", ObjectiveKind.DUMMY), null, null);

            // 2. Verify NbtPathArgument Packrat binding matches Vanilla NbtPathArgument.nbtPath().parse(...) across complex paths!
            CompoundTag probeRoot = NbtRuntimeOps.parseCompoundTag(
                    "{r:1, a:{f:2, x:99}, items:[{k:\"v\", v:10}, {k:\"w\", v:20}], \"a.b\":7}");
            for (String pathStr : List.of("a.x", "\"a.b\"", "items[0].v", "items[-1].v", "items[]", "{r:1}.a{f:2}.x", "items[{k:\"v\"}].v")) {
                var eval = engine.compileLine("p3path " + pathStr).instantiate(adminParseSrc, Map.of());
                assertTrue(eval.succeeded(), "Packrat NbtPath binding MUST succeed for: " + pathStr);
                NbtPathArgument.NbtPath packratPath = eval.chain().getTopContext().getArgument("p", NbtPathArgument.NbtPath.class);
                NbtPathArgument.NbtPath vanillaPath = NbtPathArgument.nbtPath().parse(new StringReader(pathStr));
                assertEquals(vanillaPath.asString(), packratPath.asString(), "Exact asString() parity for " + pathStr);
                assertEquals(vanillaPath.get(probeRoot), packratPath.get(probeRoot), "Exact get(root) parity for " + pathStr);
            }

            // Seed live CommandStorage `ns:db`
            Identifier dbId = Identifier.fromNamespaceAndPath("ns", "db");
            storage.set(dbId, NbtRuntimeOps.parseCompoundTag(
                    "{players:{alice:{hp:120,mp:45,atk:18,stats:{hp:100,rank:7}},bob:{hp:80,mp:90,atk:30,stats:{hp:50,rank:2}}},"
                            + "items:[{id:\"sword\",dmg:12},{id:\"bow\",dmg:9}],arr:[10,20,30]}"));

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 5000;

            // 3. 3-line dynamic NBT prefix reads (`players.$(uuid).hp/.mp/.atk`) in Tier-4 Mode-1 whole-function HiddenClass!
            String r1 = "execute store result score #hp out run data get storage ns:db players.$(uuid).hp";
            String r2 = "execute store result score #mp out run data get storage ns:db players.$(uuid).mp";
            String r3 = "execute store result score #atk out run data get storage ns:db players.$(uuid).atk";
            Tier4FusedMacroFunction<Object> prefixReadFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("p3", "prefix_reads"),
                    engine,
                    List.of(
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(r1), r1, 1),
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(r2), r2, 2),
                            new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(r3), r3, 3)
                    ),
                    List.of("uuid"),
                    liftOpts,
                    mgr.tier4FusedCompiler()
            );
            for (int i = 0; i < 2; i++) {
                assertTrue(prefixReadFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{"alice"}));
            }
            assertEquals(1, prefixReadFn.stats().compiledZeroStringifyShapes(),
                    "3-line dynamic NBT prefix reads MUST compile in Tier-4 Mode-1 unboxed!");

            assertTrue(prefixReadFn.tryExecuteFused(adminParseSrc, new Object[]{"alice"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(120, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hp"), outObj).value());
            assertEquals(45, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#mp"), outObj).value());
            assertEquals(18, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#atk"), outObj).value());

            assertTrue(prefixReadFn.tryExecuteFused(adminParseSrc, new Object[]{"bob"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(80, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hp"), outObj).value());
            assertEquals(90, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#mp"), outObj).value());
            assertEquals(30, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#atk"), outObj).value());

            // 4. Complex `{filter}` dynamic paths fall back cleanly to Blueprint (no private NbtPathSplicer reflection!)
            Tier4FusedMacroLine<Object> filterObjLine = new Tier4FusedMacroLine<>(
                    engine,
                    StringTemplateParser.parse("execute store result score #rank out run data get storage ns:db players.$(uuid).stats{hp:100}.rank"),
                    List.of("uuid"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 0; i < 2; i++) {
                assertTrue(filterObjLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{"alice"}, Map.of("uuid", "alice")).succeeded());
            }
            assertEquals(1, filterObjLine.stats().compiledZeroStringifyShapes(),
                    "Complex `{filter}` dynamic path MUST still compile via Mode-1 Blueprint without private reflection!");

            // 5. Static-key SNBT (`MacroTemplateCompound` + `MacroTemplateList` + quoted-string interpolation)!
            Tier4FusedMacroLine<Object> snbtLine = new Tier4FusedMacroLine<>(
                    engine,
                    StringTemplateParser.parse(
                            "data modify storage ns:db out set value {staticKey: 2, vals: [$(a), 2], msg: \"hello $(name)!\"}"),
                    List.of("a", "name"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 0; i < 2; i++) {
                assertTrue(snbtLine.evaluateAndLearnFallback(
                        adminParseSrc,
                        new Object[]{10, "Alice"},
                        Map.of("a", 10, "name", "Alice")).succeeded());
            }
            assertEquals(1, snbtLine.stats().compiledZeroStringifyShapes(),
                    "Static-key compound + list + quoted-string interpolation MUST compile in Tier-4 Mode-1!");
            assertTrue(snbtLine.tryExecuteFused(
                    adminParseSrc, new Object[]{42, "Steve"},
                    state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(state.lastSuccess);

            CompoundTag outTag = (CompoundTag) storage.get(dbId).get("out");
            assertNotNull(outTag);
            assertEquals(2, outTag.getIntOr("staticKey", 0));
            assertInstanceOf(ListTag.class, outTag.get("vals"));
            ListTag valsList = (ListTag) outTag.get("vals");
            assertEquals(2, valsList.size());
            assertEquals(IntTag.valueOf(42), valsList.get(0));
            assertEquals(IntTag.valueOf(2), valsList.get(1));
            assertInstanceOf(StringTag.class, outTag.get("msg"));
            assertEquals("hello Steve!", ((StringTag) outTag.get("msg")).value());

            // 6. MC 26.x SNBT_2 `0xFF` Vanilla fallback soundness (R3-P0-4): MUST parse as IntTag(255), NOT StringTag("0xFF")!
            var hexEval = engine.compileLine("probe nbt 0xFF").instantiate(adminParseSrc, Map.of());
            assertTrue(hexEval.succeeded(), "MC 26.x SNBT `0xFF` MUST fall back cleanly to Vanilla SnbtGrammar!");
            Tag hexTag = hexEval.chain().getTopContext().getArgument("v", Tag.class);
            assertEquals(IntTag.valueOf(255), hexTag,
                    "MC 26.x SNBT `0xFF` MUST parse as IntTag(255), NEVER StringTag(\"0xFF\")!");
        } finally {
            ServerJitManager.shutdown(srv);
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

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void consolidationHardeningAndRealPackFixesEndToEnd() throws Exception {
        // 1. Reflection ABI verification covering the slimmed, hardened OpRegistry!
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        ScoreStubServer srv = alloc(ScoreStubServer.class);
        try {
            Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
            storage.map = new HashMap<>();
            srv.storage = storage;

            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            Objective outObj = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            Objective roObj = sb.addObjective("ro_hp", ObjectiveCriteria.HEALTH, Component.literal("ro_hp"),
                    ObjectiveCriteria.RenderType.HEARTS, false, null);
            srv.sb = sb;

            ScoreStubLevel level = alloc(ScoreStubLevel.class);
            level.srv = srv;
            level.sb = sb;
            setField(level, ServerLevel.class, "server", srv);

            AtomicInteger privCmdCalls = new AtomicInteger();
            CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("scoreboard")
                    .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                    .then(LiteralArgumentBuilder.<Object>literal("players")
                            .then(LiteralArgumentBuilder.<Object>literal("set")
                                    .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                    "targets", ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument(
                                                            "objective", ObjectiveArgument.objective())
                                                    .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                    "score", IntegerArgumentType.integer())
                                                            .executes(ctx -> {
                                                                int val = IntegerArgumentType.getInteger(ctx, "score");
                                                                Objective obj = sb.getObjective(ctx.getArgument("objective", String.class));
                                                                if (obj != null) {
                                                                    ScoreHolderArgument.Result res = ctx.getArgument("targets", ScoreHolderArgument.Result.class);
                                                                    CommandSourceStack src = (CommandSourceStack) ctx.getSource();
                                                                    //? if >=26.4 {
                                                                    for (ScoreHolder h : res.getNames(srv, src, s -> List.of())) {
                                                                    //? } else {
                                                                    //for (ScoreHolder h : res.getNames(src, List::of)) {
                                                                    //? }
                                                                        sb.getOrCreatePlayerScore(h, obj).set(val);
                                                                    }
                                                                }
                                                                return val;
                                                            })))))
                            .then(LiteralArgumentBuilder.<Object>literal("add")
                                    .then(RequiredArgumentBuilder.<Object, ScoreHolderArgument.Result>argument(
                                                    "targets", ScoreHolderArgument.scoreHolders())
                                            .then(RequiredArgumentBuilder.<Object, String>argument(
                                                            "objective", ObjectiveArgument.objective())
                                                    .then(RequiredArgumentBuilder.<Object, Integer>argument(
                                                                    "score", IntegerArgumentType.integer(0))
                                                            .executes(ctx -> {
                                                                int val = IntegerArgumentType.getInteger(ctx, "score");
                                                                Objective obj = sb.getObjective(ctx.getArgument("objective", String.class));
                                                                if (obj != null) {
                                                                    ScoreHolderArgument.Result res = ctx.getArgument("targets", ScoreHolderArgument.Result.class);
                                                                    CommandSourceStack src = (CommandSourceStack) ctx.getSource();
                                                                    //? if >=26.4 {
                                                                    for (ScoreHolder h : res.getNames(srv, src, s -> List.of())) {
                                                                    //? } else {
                                                                    //for (ScoreHolder h : res.getNames(src, List::of)) {
                                                                    //? }
                                                                        sb.getOrCreatePlayerScore(h, obj).add(val);
                                                                    }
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
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("tp")
                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                    "targets", (ArgumentType<Object>) (ArgumentType<?>) EntityArgument.entities())
                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                            "location", (ArgumentType<Object>) (ArgumentType<?>) Vec3Argument.vec3())
                                    .executes(c -> 1))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("priv_cmd")
                    .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                    .then(RequiredArgumentBuilder.<Object, Integer>argument("n", IntegerArgumentType.integer())
                            .executes(c -> {
                                privCmdCalls.incrementAndGet();
                                return IntegerArgumentType.getInteger(c, "n");
                            })));

            StubCommands fakeCommands = alloc(StubCommands.class);
            //? if >=26.4 {
            net.minecraft.commands.ParseBox box = alloc(net.minecraft.commands.ParseBox.class);
            setField(box, net.minecraft.commands.CommandBox.class, "dispatcher", dispatcher);
            fakeCommands.stubBox = box;
            //? } else {
            //fakeCommands.disp = (CommandDispatcher<CommandSourceStack>) (CommandDispatcher<?>) dispatcher;
            //? }
            srv.stubCommands = fakeCommands;

            Object adminParseSrc = makeParseSource(true);
            Object guestParseSrc = makeParseSource(false);
            //? if >=26.3 {
            CommandSourceStack adminCss = new CommandSourceStack(
                    CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
                    level, LevelBasedPermissionSet.OWNER, Component.literal("Admin"), srv);
            CommandSourceStack guestCss = new CommandSourceStack(
                    CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
                    level, LevelBasedPermissionSet.ALL, Component.literal("Guest"), srv);
            //? } else {
            //CommandSourceStack adminCss = new CommandSourceStack(
            //        CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
            //        level, LevelBasedPermissionSet.OWNER, "Admin", Component.literal("Admin"), srv, null);
            //CommandSourceStack guestCss = new CommandSourceStack(
            //        CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
            //        level, LevelBasedPermissionSet.ALL, "Guest", Component.literal("Guest"), srv, null);
            //? }

            // Register real Vanilla MacroFunction callee `h:callee`
            Identifier calleeId = Identifier.fromNamespaceAndPath("h", "callee");
            List<String> calleeSrc = List.of(
                    "$scoreboard players add #sum out $(v)",
                    "$scoreboard players set #last out $(v)"
            );
            FunctionSourceCapture.record(calleeId, calleeSrc);
            Class<?> macroEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$MacroEntry");
            Object entry1 = alloc(macroEntryCls);
            setField(entry1, macroEntryCls, "template", net.minecraft.commands.functions.StringTemplate.fromString("scoreboard players add #sum out $(v)"));
            Object entry2 = alloc(macroEntryCls);
            setField(entry2, macroEntryCls, "template", net.minecraft.commands.functions.StringTemplate.fromString("scoreboard players set #last out $(v)"));
            net.minecraft.commands.functions.MacroFunction<CommandSourceStack> calleeFn = alloc(net.minecraft.commands.functions.MacroFunction.class);
            setField(calleeFn, net.minecraft.commands.functions.MacroFunction.class, "id", calleeId);
            setField(calleeFn, net.minecraft.commands.functions.MacroFunction.class, "parameters", List.of("v"));
            setField(calleeFn, net.minecraft.commands.functions.MacroFunction.class, "entries", List.of(entry1, entry2));
            ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
            setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(calleeId, calleeFn));
            setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
            net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
                @Override public CommandSourceStack getGameLoopSender() { return adminCss; }
            };
            srv.stubFunctions = stubFnMgr;

            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            mgr.onReload(fakeLib);
            mgr.runtime().compileNow(ResourceId.of("h", "callee"), true);

            Identifier argsId = Identifier.fromNamespaceAndPath("h", "args");
            CompoundTag argsRoot = new CompoundTag();
            CompoundTag pTag = new CompoundTag();
            pTag.putInt("v", 11);
            argsRoot.put("p", pTag);
            storage.set(argsId, argsRoot);

            Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    Map.of("out", ObjectiveKind.DUMMY), null, null);

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 10_000;

            // --- B1 + B3 + B4: `$function h:$(fn) with storage h:args p` -> JIT->JIT whole-function Tier-4! ---
            Tier4FusedMacroLine<Object> withStorageLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("function h:$(fn) with storage h:args p"),
                    List.of("fn"), liftOpts, mgr.tier4FusedCompiler());
            for (int w = 0; w < 2; w++) {
                assertTrue(withStorageLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{"callee"}, Map.of("fn", "callee")).succeeded());
            }
            assertEquals(1, withStorageLine.stats().compiledZeroStringifyShapes(),
                    "B1: `$function h:$(fn) with storage h:args p` MUST compile natively in Mode-1!");

            mgr.caches().packratTier4Lines.clear();
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#sum"), outObj).set(0);
            int warmupCalls = PackratEngineConfig.PRODUCTION.promotionThreshold() + 3;
            for (int i = 0; i < warmupCalls; i++) {
                assertTrue(withStorageLine.tryExecuteFused(adminParseSrc, new Object[]{"callee"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
                if (i + 1 == PackratEngineConfig.PRODUCTION.promotionThreshold()) {
                    assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 promotion of h:callee must complete");
                }
            }
            assertEquals(11 * warmupCalls, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#sum"), outObj).value(),
                    "B1+B3: Every JIT->JIT call to h:callee must execute with exact Vanilla semantics!");
            assertEquals(11, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#last"), outObj).value());
            assertEquals(0, mgr.caches().packratTier4Lines.size(),
                    "B4: Whole-function Tier-4 warmup MUST compile ZERO throwaway per-line Tier4FusedMacroLine entries!");
            var calleeTier4Opt = mgr.caches().packratTier4Functions.get(ResourceId.of("h", "callee"));
            assertNotNull(calleeTier4Opt);
            assertTrue(calleeTier4Opt.isPresent());
            assertTrue(calleeTier4Opt.get().stats().tier4Hits() >= 3L,
                    "B3: JIT->JIT calls MUST hit whole-function Tier4FusedMacroFunction!");

            // --- B2: Live MC EntityArgument UUID target hits ZERO LocalHoleCache misses! ---
            String uuid1 = "123e4567-e89b-12d3-a456-426614174000";
            String uuid2 = "abcdef01-2345-6789-abcd-ef0123456789";
            Tier4FusedMacroLine<Object> uuidTpLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("tp $(bone) ~ ~1 ~"),
                    List.of("bone"), liftOpts, mgr.tier4FusedCompiler());
            for (int w = 0; w < 2; w++) {
                assertTrue(uuidTpLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{uuid1}, Map.of("bone", uuid1)).succeeded());
            }
            assertEquals(1, uuidTpLine.stats().compiledZeroStringifyShapes());
            FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
            assertTrue(uuidTpLine.tryExecuteFused(adminParseSrc, new Object[]{uuid1}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(uuidTpLine.tryExecuteFused(adminParseSrc, new Object[]{uuid2}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                    "B2: Live MC EntityArgument UUID direct unbox MUST incur ZERO LocalHoleCache misses!");

            // --- C5: executeLinkedBlueprintAction enforces function-permission-level ---
            Tier4FusedMacroLine<Object> privLine = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse("priv_cmd $(n)"),
                    List.of("n"), liftOpts, mgr.tier4FusedCompiler());
            for (int w = 0; w < 2; w++) {
                assertTrue(privLine.evaluateAndLearnFallback(adminParseSrc, new Object[]{7}, Map.of("n", 7)).succeeded());
            }
            privCmdCalls.set(0);
            state.baseSource = adminCss;
            assertTrue(privLine.tryExecuteFused(adminParseSrc, new Object[]{9}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(1, privCmdCalls.get());
            assertFalse(privLine.tryExecuteFused(guestParseSrc, new Object[]{9}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            var privTpl = StringTemplateParser.parse("priv_cmd $(n)");
            var privExp = com.mcfjit.frontend.packrat.macro.TemplateEditBuilder.expandInitial(privTpl, Map.of("n", "9"));
            assertNotNull(privExp);
            var privIn = new com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput<>(
                    privExp.expandedText(), adminParseSrc, unpacker.permissionCacheKey(adminParseSrc), engine.maxRedirectDepth());
            var privMemo = new com.mcfjit.frontend.packrat.core.MemoTable(privIn.rawLength(), 0, 128);
            var privPst = new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(privIn, privMemo, 0, 0, true);
            assertNotNull(engine.projectedGrammar().grammar().parse(privPst));
            var privSpine = com.mcfjit.frontend.packrat.jit.SpineIrBuilder.build(
                    engine.projectedGrammar().grammar(), privPst.trace(), privMemo, privExp);
            var privExtracted = com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.extract(
                    privSpine, privTpl, privExp, unpacker, adminParseSrc);
            ParameterizedChainBlueprint<Object> privBp =
                    ParameterizedChainBlueprint.tryCreate(privExtracted.stages());
            assertNotNull(privBp);
            Object linkedPrivBp = CommandDispatchRuntimeOps.linkConstPoolEntry(privBp);
            JitExecState guestState = new JitExecState();
            guestState.runtimeHost = mgr;
            guestState.baseSource = guestCss;
            guestState.remainingQuota = 1000;
            CommandDispatchRuntimeOps.invokeTemplateAction(
                    guestState, level, linkedPrivBp, false, new Object[]{9}, List.of("n"));
            assertFalse(guestState.lastSuccess, "C5: executeLinkedBlueprintAction MUST enforce permission check for guest!");
            assertEquals(1, privCmdCalls.get(), "C5: Privileged Blueprint command MUST NOT execute for guest!");

            // --- C6: ScoreRuntimeOps single-holder multi/wildcard rejection (even with 1 entity!) & SWAP with read-only sourceObjective ---
            //? if >=26.3 {
            net.minecraft.world.entity.EntityType<?> markerType = net.minecraft.world.entity.EntityTypes.MARKER;
            //? } else {
            //net.minecraft.world.entity.EntityType<?> markerType = net.minecraft.world.entity.EntityType.MARKER;
            //? }
            net.minecraft.world.entity.Entity singleMarker = alloc(net.minecraft.world.entity.Marker.class);
            java.util.UUID mUuid = new java.util.UUID(0L, 4242L);
            setField(singleMarker, net.minecraft.world.entity.Entity.class, "id", 4242);
            setField(singleMarker, net.minecraft.world.entity.Entity.class, "uuid", mUuid);
            setField(singleMarker, net.minecraft.world.entity.Entity.class, "stringUUID", mUuid.toString());
            setField(singleMarker, net.minecraft.world.entity.Entity.class, "type", markerType);
            setField(singleMarker, net.minecraft.world.entity.Entity.class, "level", level);
            setField(singleMarker, net.minecraft.world.entity.Entity.class, "position", new Vec3(0.0, 64.0, 0.0));
            level.stubEntities = List.of(singleMarker);
            sb.getOrCreatePlayerScore(singleMarker, outObj).set(77);
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#a"), outObj).set(10);
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#b"), roObj, true).set(55);
            Object wildcardH = ScoreRuntimeOps.resolveScoreHolder(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("*"));
            assertEquals(0, ScoreRuntimeOps.scoreGetDyn(state, level, null, 0, 64, 0, wildcardH, outObj));
            assertFalse(state.lastSuccess, "C6: Wildcard '*' MUST be rejected by single-holder scoreGetDyn!");
            Object allEntitiesH = ScoreRuntimeOps.resolveScoreHolder(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("@e"));
            assertEquals(0, ScoreRuntimeOps.scoreGetDyn(state, level, null, 0, 64, 0, allEntitiesH, outObj));
            assertFalse(state.lastSuccess, "C6: Multi-target '@e' MUST be rejected by single-holder scoreGetDyn even with 1 entity!");
            ScoreRuntimeOps.scoreOpDyn(state, level, null, 0, 64, 0,
                    com.mcfjit.ir.model.ScoreHolder.parse("#a"), outObj,
                    com.mcfjit.ir.model.ScoreArithKind.SWAP.ordinal(),
                    com.mcfjit.ir.model.ScoreHolder.parse("#b"), roObj);
            assertFalse(state.lastSuccess, "D-P1-3: SWAP (><) MUST reject read-only sourceObjective matching Vanilla!");
            assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#a"), outObj).value());
            assertEquals(55, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#b"), roObj).value());

            // --- C4: Mc26ArgUnpacker.safeCachedArgValue strict allowlist ---
            CompoundTag mutCmp = new CompoundTag();
            mutCmp.putInt("k", 1);
            Object cachedCmp = unpacker.safeCachedArgValue(mutCmp);
            assertNotSame(mutCmp, cachedCmp, "C4: CompoundTag MUST be defensively copied!");
            assertSame("imm", unpacker.safeCachedArgValue("imm"), "C4: Immutable String returned by identity!");
            assertNull(unpacker.safeCachedArgValue(new java.util.ArrayList<>(List.of("mod_mutable"))),
                    "C4: Unknown modded mutable object MUST return null so LocalHoleCache skips caching!");
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    void phase5Tier4TelemetrySnapshotAndStatsSummary() {
        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();

        ScoreStubServer srv = alloc(ScoreStubServer.class);
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        srv.sb = sb;

        ScoreStubLevel level = alloc(ScoreStubLevel.class);
        level.srv = srv;
        level.sb = sb;

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            CustomModArg modArg = new CustomModArg();
            AtomicReference<CompoundTag> lastModTag = new AtomicReference<>();
            CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(modArg, lastModTag);
            Object admin = makeParseSource(true);
            //? if >=26.3 {
            CommandSourceStack adminCss = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(0.0, 64.0, 0.0),
                    new Vec2(0.0f, 0.0f),
                    level,
                    LevelBasedPermissionSet.OWNER,
                    Component.literal("Admin"),
                    null
            );
            //? } else {
            //CommandSourceStack adminCss = new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(0.0, 64.0, 0.0),
            //        new Vec2(0.0f, 0.0f),
            //        level,
            //        LevelBasedPermissionSet.OWNER,
            //        "Admin",
            //        Component.literal("Admin"),
            //        srv,
            //        null
            //);
            //? }

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 10_000;

            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), Mc26ArgUnpacker.DEFAULT, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    Map.of("pts", ObjectiveKind.DUMMY), null, null);

            // 1. Whole-function Tier-4 function: 1 compiled Mode-1 shape, 2 hits, 1 deopt
            Tier4FusedMacroFunction<Object> wholeFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("p5", "whole_fn"),
                    engine,
                    List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                            StringTemplateParser.parse("scoreboard players $(op) #p5 pts $(v)"),
                            "scoreboard players $(op) #p5 pts $(v)", 1)),
                    List.of("op", "v"),
                    liftOpts,
                    mgr.tier4FusedCompiler()
            );
            assertTrue(wholeFn.observeAndLearnFromRawArgs(admin, new Object[]{"add", 1}));
            assertTrue(wholeFn.observeAndLearnFromRawArgs(admin, new Object[]{"add", 2}));
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p5"), ptsObj).set(0);
            assertTrue(wholeFn.tryExecuteFused(admin, new Object[]{"add", 5}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(wholeFn.tryExecuteFused(admin, new Object[]{"add", 7}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertFalse(wholeFn.tryExecuteFused(admin, new Object[]{"add", "9 run say pwned"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            mgr.caches().packratTier4Functions.put(ResourceId.of("p5", "whole_fn"), java.util.Optional.of(wholeFn));

            // 2. Megamorphic whole-function Tier-4 controller (maxShapesPerLine=1, 2 distinct shapes -> megamorphic)
            PackratEngineConfig megaCfg = new PackratEngineConfig(
                    PackratEngineConfig.DEFAULT.maxRedirectDepth(),
                    2, 1,
                    PackratEngineConfig.DEFAULT.maxFrontierEntries(),
                    PackratEngineConfig.DEFAULT.maxScopesPerLine(),
                    PackratEngineConfig.DEFAULT.maxSpineNodes(),
                    PackratEngineConfig.DEFAULT.maxGlobalCompiledSpines());
            BrigadierIncrementalMacroEngine<Object> megaEngine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), Mc26ArgUnpacker.DEFAULT, megaCfg);
            Tier4FusedMacroFunction<Object> megaFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("p5", "mega_fn"),
                    megaEngine,
                    List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                            StringTemplateParser.parse("scoreboard players $(op) #p5 pts 1"),
                            "scoreboard players $(op) #p5 pts 1", 1)),
                    List.of("op"),
                    liftOpts,
                    mgr.tier4FusedCompiler()
            );
            assertTrue(megaFn.observeAndLearnFromRawArgs(admin, new Object[]{"add"}));
            assertTrue(megaFn.observeAndLearnFromRawArgs(admin, new Object[]{"set"}));
            assertTrue(megaFn.stats().hasMegamorphicLine());
            mgr.caches().packratTier4Functions.put(ResourceId.of("p5", "mega_fn"), java.util.Optional.of(megaFn));

            // 3. Per-line Tier-4 with opaque CustomModArg -> exercises LocalHoleCache (miss -> hit -> miss) + deopt
            Tier4FusedMacroLine<Object> modLine = new Tier4FusedMacroLine<>(
                    engine,
                    StringTemplateParser.parse("mymod_cmd $(h) {a:1,b:2,hot:$(v)}"),
                    List.of("h", "v"),
                    liftOpts,
                    mgr.tier4FusedCompiler()
            );
            for (int i = 0; i < 2; i++) {
                assertTrue(modLine.evaluateAndLearnFallback(admin, new Object[]{"@init", i}, Map.of("h", "@init", "v", i)).succeeded());
            }
            assertTrue(modLine.tryExecuteFused(admin, new Object[]{"@alpha", 10}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(modLine.tryExecuteFused(admin, new Object[]{"@alpha", 20}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(modLine.tryExecuteFused(admin, new Object[]{"@beta", 30}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertFalse(modLine.tryExecuteFused(admin, new Object[]{"no_at_prefix", 40}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            mgr.caches().packratTier4Lines.put("p5_mod_line", modLine);

            // 4. Verify Tier4TelemetrySnapshot, packratTier4Deopts(), formatTier4StatsSummary(), and /mcfjit stats report!
            ServerJitManager.Tier4TelemetrySnapshot snap = mgr.tier4TelemetrySnapshot();
            assertEquals(2, snap.activeFunctions());
            assertEquals(2L, snap.fnHits());
            assertEquals(1L, snap.fnDeopts());
            assertEquals(1, snap.fnCompiledShapes());
            assertEquals(1, snap.fnZeroStringifyShapes());
            assertEquals(1, snap.megamorphicLines());

            assertEquals(1, snap.activeLines());
            assertEquals(3L, snap.lineHits());
            assertEquals(1L, snap.lineDeopts());
            assertEquals(1, snap.lineCompiledShapes());
            assertEquals(1, snap.lineZeroStringifyShapes());
            assertEquals(2L, mgr.packratTier4Deopts());

            assertTrue(snap.localHoleCacheHits() >= 1L, "Expected LocalHoleCache hit on repeated '@alpha', got " + snap.localHoleCacheHits());
            assertTrue(snap.localHoleCacheMisses() >= 2L, "Expected LocalHoleCache misses for '@alpha' & '@beta', got " + snap.localHoleCacheMisses());
            assertTrue(snap.localHoleCacheHitRatePercent() > 0.0 && snap.localHoleCacheHitRatePercent() < 100.0);

            String tier4Line = mgr.formatTier4StatsSummary();
            assertTrue(tier4Line.contains("[mcf-jit tier4] fn=2 (hits=2, deopts=1, shapes=1 [mode1=1], megaLines=1)"), tier4Line);
            assertTrue(tier4Line.contains("line=1 (hits=3, deopts=1, shapes=1 [mode1=1])"), tier4Line);
            assertTrue(tier4Line.contains("holeCache=" + snap.localHoleCacheHits() + " hits/" + snap.localHoleCacheMisses() + " misses"), tier4Line);

            String statsReport = McfJitCommand.formatStatsReport(mgr, mgr.topCompiledSlots(15));
            assertTrue(statsReport.startsWith("[mcf-jit stats]"), statsReport);
            assertTrue(statsReport.contains(tier4Line), statsReport);
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    private static final class Mc26RealPackLevel extends ScoreStubLevel {
        boolean loaded = true;
        net.minecraft.world.level.block.state.BlockState blockState =
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();

        @Override
        public boolean hasChunk(int chunkX, int chunkZ) {
            return loaded;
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
            return loaded;
        }

        @Override
        public net.minecraft.world.level.block.state.BlockState getBlockState(net.minecraft.core.BlockPos pos) {
            return blockState;
        }

        @Override
        public net.minecraft.world.level.block.entity.BlockEntity getBlockEntity(net.minecraft.core.BlockPos pos) {
            return null;
        }

        @Override
        public net.minecraft.world.entity.Entity getEntity(java.util.UUID uuid) {
            if (stubEntities != null && uuid != null) {
                for (net.minecraft.world.entity.Entity e : stubEntities) {
                    if (uuid.equals(e.getUUID())) {
                        return e;
                    }
                }
            }
            return null;
        }
    }

    private static final class DynamicPermMc26Server extends ScoreStubServer {
        net.minecraft.server.permissions.PermissionSet fnPerms = LevelBasedPermissionSet.GAMEMASTER;

        @Override
        public net.minecraft.server.permissions.PermissionSet getFunctionCompilationPermissions() {
            return fnPerms;
        }
    }

    private static final class StubFnMgrMc26 extends net.minecraft.server.ServerFunctionManager {
        CommandSourceStack loopSender;

        StubFnMgrMc26() {
            super(null, null);
        }

        @Override
        public CommandSourceStack getGameLoopSender() {
            return loopSender;
        }
    }

    private static boolean containsOpMc26(com.mcfjit.ir.model.Region region, com.mcfjit.ir.model.OpDesc op) {
        if (region == null) return false;
        for (com.mcfjit.ir.model.IrOp ir : region.ops()) {
            if (ir instanceof com.mcfjit.ir.model.IrOp.Intrinsic intr && intr.desc() == op) {
                return true;
            }
            if (ir instanceof com.mcfjit.ir.model.IrOp.If iff) {
                if (exprContainsOpMc26(iff.cond(), op) || containsOpMc26(iff.thenBody(), op) || containsOpMc26(iff.elseBody(), op)) {
                    return true;
                }
            } else if (ir instanceof com.mcfjit.ir.model.IrOp.ForEachEntity fe) {
                if (containsOpMc26(fe.body(), op)) return true;
            } else if (ir instanceof com.mcfjit.ir.model.IrOp.CaptureResult cr) {
                if (containsOpMc26(cr.body(), op)) return true;
            } else if (ir instanceof com.mcfjit.ir.model.IrOp.Return ret) {
                if (containsOpMc26(ret.runBody(), op)) return true;
            }
        }
        return false;
    }

    private static boolean exprContainsOpMc26(com.mcfjit.ir.model.Expr expr, com.mcfjit.ir.model.OpDesc op) {
        if (expr == null) return false;
        if (expr instanceof com.mcfjit.ir.model.Expr.Query q) {
            if (q.desc() == op) return true;
            for (com.mcfjit.ir.model.Expr a : q.args()) {
                if (exprContainsOpMc26(a, op)) return true;
            }
        } else if (expr instanceof com.mcfjit.ir.model.Expr.Unary u) {
            return exprContainsOpMc26(u.operand(), op);
        } else if (expr instanceof com.mcfjit.ir.model.Expr.Binary b) {
            return exprContainsOpMc26(b.lhs(), op) || exprContainsOpMc26(b.rhs(), op);
        }
        return false;
    }

    private static int countObjectArrayAllocsMc26(byte[] bytecode) {
        AtomicInteger count = new AtomicInteger();
        new org.objectweb.asm.ClassReader(bytecode).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == org.objectweb.asm.Opcodes.ANEWARRAY && "java/lang/Object".equals(type)) {
                            count.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);
        return count.get();
    }

    private static com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine<Object> extractRealLineMc26(
            BrigadierIncrementalMacroEngine<Object> engine,
            Mc26ArgUnpacker unpacker,
            Object src,
            String template,
            Map<String, Object> sampleArgs
    ) {
        var tpl = StringTemplateParser.parse(template);
        Map<String, String> strArgs = new HashMap<>();
        for (var e : sampleArgs.entrySet()) {
            strArgs.put(e.getKey(), String.valueOf(e.getValue()));
        }
        var exp = com.mcfjit.frontend.packrat.macro.TemplateEditBuilder.expandInitial(tpl, strArgs);
        assertNotNull(exp, "expandInitial failed for: " + template);
        var input = new com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput<>(
                exp.expandedText(), src, unpacker.permissionCacheKey(src), engine.maxRedirectDepth());
        var memo = new com.mcfjit.frontend.packrat.core.MemoTable(input.rawLength(), 0, 256);
        var pstate = new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(input, memo, 0, 0, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(pstate), "Packrat parse failed for: " + exp.expandedText());
        var spinePlan = com.mcfjit.frontend.packrat.jit.SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), pstate.trace(), memo, exp);
        assertNotNull(spinePlan, "SpineIrBuilder failed for: " + template);
        var extracted = com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.extract(
                spinePlan, tpl, exp, unpacker, src);
        assertNotNull(extracted, "SpineStageExtractor failed for: " + template);
        return extracted;
    }

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void realPackFinalPolishBookshelfStellarityShingekiMicrobenchAndFix1Caches() throws Exception {
        DynamicPermMc26Server srv = alloc(DynamicPermMc26Server.class);
        srv.fnPerms = LevelBasedPermissionSet.GAMEMASTER;
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ajI = sb.addObjective("aj.i", ObjectiveCriteria.DUMMY,
                Component.literal("aj.i"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective hitObj = sb.addObjective("hits", ObjectiveCriteria.DUMMY,
                Component.literal("hits"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        srv.sb = sb;

        Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
        storage.map = new HashMap<>();
        srv.storage = storage;

        Mc26RealPackLevel level = alloc(Mc26RealPackLevel.class);
        level.srv = srv;
        level.sb = sb;
        level.loaded = true;
        level.blockState = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();

        //? if >=26.3 {
        CommandSourceStack adminCss = new CommandSourceStack(
                CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
                level, LevelBasedPermissionSet.OWNER, Component.literal("Admin"), null);
        //? } else {
        //CommandSourceStack adminCss = new CommandSourceStack(
        //        CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
        //        level, LevelBasedPermissionSet.OWNER, "Admin", Component.literal("Admin"), srv, null);
        //? }
        StubFnMgrMc26 fnMgr = alloc(StubFnMgrMc26.class);
        fnMgr.loopSender = adminCss;
        srv.stubFunctions = fnMgr;

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            // --- Fix 1: Cached createFunctionCompileSource & JitExecState perm cache with instant p0_03 invalidation ---
            CommandSourceStack c1 = CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
            CommandSourceStack c2 = CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
            assertNotNull(c1);
            assertSame(c1, c2, "MC26 createFunctionCompileSource MUST reuse cached CommandSourceStack!");

            JitExecState permState = new JitExecState();
            permState.baseSource = adminCss;
            CommandSourceStack eff1 = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(permState, srv, adminCss);
            Object key1 = permState.cachedEffectivePermKey;
            assertSame(c1, eff1);
            assertNotNull(key1);
            srv.fnPerms = LevelBasedPermissionSet.ALL;
            CommandSourceStack c3 = CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
            assertNotSame(c1, c3, "Dynamic function-permission-level change MUST invalidate cachedFnComp!");
            CommandSourceStack eff2 = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(permState, srv, adminCss);
            assertSame(c3, eff2);
            assertNotEquals(key1, permState.cachedEffectivePermKey);
            srv.fnPerms = LevelBasedPermissionSet.GAMEMASTER;

            // --- Fix 2: Complete immutable allowlist in Mc26ArgUnpacker.safeCachedArgValue ---
            Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
            Object adminParseSrc = makeParseSource(true);
            //? if >=26.4 {
            ArgumentType<BlockPredicateArgument.Result> blkPredArg = BlockPredicateArgument.blockPredicate();
            BlockPredicateArgument.Result blkPred = BlockPredicateArgument.INSTANCE.parse(
                    new StringReader("minecraft:stone"), (ParseContext) adminParseSrc);
            ItemPredicateArgument.Result itemPred = ItemPredicateArgument.INSTANCE.parse(
                    new StringReader("minecraft:stone"), (ParseContext) adminParseSrc);
            ResourceOrTagArgument.Result<?> resOrTag = new ResourceOrTagArgument(
                    net.minecraft.core.registries.Registries.BLOCK).parse(
                    new StringReader("minecraft:stone"), (ParseContext) adminParseSrc);
            //? } else {
            //var buildCtx = net.minecraft.commands.Commands.createValidationContext(
            //        RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
            //ArgumentType<BlockPredicateArgument.Result> blkPredArg = BlockPredicateArgument.blockPredicate(buildCtx);
            //BlockPredicateArgument.Result blkPred = blkPredArg.parse(new StringReader("minecraft:stone"));
            //ItemPredicateArgument.Result itemPred = ItemPredicateArgument.itemPredicate(buildCtx)
            //        .parse(new StringReader("minecraft:stone"));
            //ResourceOrTagArgument.Result<?> resOrTag = ResourceOrTagArgument.resourceOrTag(
            //        buildCtx, net.minecraft.core.registries.Registries.BLOCK).parse(new StringReader("minecraft:stone"));
            //ResourceOrTagKeyArgument.Result<?> resOrTagKey = ResourceOrTagKeyArgument.resourceOrTagKey(
            //        net.minecraft.core.registries.Registries.BLOCK).parse(new StringReader("minecraft:stone"));
            //assertSame(resOrTagKey, unpacker.safeCachedArgValue(resOrTagKey));
            //? }
            assertSame(blkPred, unpacker.safeCachedArgValue(blkPred), "BlockPredicateArgument.Result MUST be allowlisted!");
            assertSame(itemPred, unpacker.safeCachedArgValue(itemPred), "ItemPredicateArgument.Result MUST be allowlisted!");
            assertSame(resOrTag, unpacker.safeCachedArgValue(resOrTag), "ResourceOrTagArgument.Result MUST be allowlisted!");
            assertSame(net.minecraft.core.particles.ParticleTypes.FLAME,
                    unpacker.safeCachedArgValue(net.minecraft.core.particles.ParticleTypes.FLAME));
            net.minecraft.world.inventory.SlotRange slotRange = net.minecraft.world.inventory.SlotRanges.nameToIds("weapon.mainhand");
            assertNotNull(slotRange);
            assertSame(slotRange, unpacker.safeCachedArgValue(slotRange));
            assertSame(ObjectiveCriteria.DUMMY, unpacker.safeCachedArgValue(ObjectiveCriteria.DUMMY));
            assertNull(unpacker.safeCachedArgValue(new java.util.ArrayList<>(List.of("mod_mutable"))));

            // Build MC26 dispatcher covering Bookshelf, Stellarity, Shingeki, and Microbench real-pack lines
            CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(new CustomModArg(), new AtomicReference<>());
            var execRoot = dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute"));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("execute")
                    .then(LiteralArgumentBuilder.<Object>literal("run").redirect(dispatcher.getRoot()))
                    .then(LiteralArgumentBuilder.<Object>literal("unless")
                            .then(LiteralArgumentBuilder.<Object>literal("block")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument("pos", (ArgumentType<Object>) (ArgumentType<?>) BlockPosArgument.blockPos())
                                            .then(RequiredArgumentBuilder.<Object, Object>argument("block", (ArgumentType<Object>) (ArgumentType<?>) blkPredArg)
                                                    .fork(execRoot, c -> List.of(c.getSource()))
                                                    .executes(c -> 1)))))
                    .then(LiteralArgumentBuilder.<Object>literal("if")
                            .then(LiteralArgumentBuilder.<Object>literal("entity")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument("entities", (ArgumentType<Object>) (ArgumentType<?>) EntityArgument.entities())
                                            .fork(execRoot, c -> List.of(c.getSource()))
                                            .executes(c -> 1)))
                            .then(LiteralArgumentBuilder.<Object>literal("score")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument("target", (ArgumentType<Object>) (ArgumentType<?>) ScoreHolderArgument.scoreHolder())
                                            .then(RequiredArgumentBuilder.<Object, String>argument("targetObjective", ObjectiveArgument.objective())
                                                    .then(LiteralArgumentBuilder.<Object>literal("matches")
                                                            .then(RequiredArgumentBuilder.<Object, Object>argument("range", (ArgumentType<Object>) (ArgumentType<?>) RangeArgument.intRange())
                                                                    .fork(execRoot, c -> List.of(c.getSource()))
                                                                    .executes(c -> 1)))))))
                    .then(LiteralArgumentBuilder.<Object>literal("on")
                            .then(LiteralArgumentBuilder.<Object>literal("passengers")
                                    .fork(execRoot, c -> List.of(c.getSource()))))
                    .then(LiteralArgumentBuilder.<Object>literal("as")
                            .then(RequiredArgumentBuilder.<Object, Object>argument("targets", (ArgumentType<Object>) (ArgumentType<?>) EntityArgument.entities())
                                    .fork(execRoot, c -> List.of(c.getSource()))))
                    .then(LiteralArgumentBuilder.<Object>literal("positioned")
                            .then(RequiredArgumentBuilder.<Object, Object>argument("pos", (ArgumentType<Object>) (ArgumentType<?>) Vec3Argument.vec3(false))
                                    .redirect(execRoot)))
                    .then(LiteralArgumentBuilder.<Object>literal("rotated")
                            .then(RequiredArgumentBuilder.<Object, Object>argument("rot", (ArgumentType<Object>) (ArgumentType<?>) RotationArgument.rotation())
                                    .redirect(execRoot))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("return")
                    .then(LiteralArgumentBuilder.<Object>literal("run").redirect(dispatcher.getRoot())));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("function")
                    .then(RequiredArgumentBuilder.<Object, Object>argument("name", (ArgumentType<Object>) (ArgumentType<?>) FunctionArgument.functions())
                            .executes(c -> 1)
                            .then(LiteralArgumentBuilder.<Object>literal("with")
                                    .then(LiteralArgumentBuilder.<Object>literal("storage")
                                            .then(RequiredArgumentBuilder.<Object, Object>argument("source", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                                    .executes(c -> 1)
                                                    .then(RequiredArgumentBuilder.<Object, Object>argument("path", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                            .executes(c -> 1))))
                                    .then(LiteralArgumentBuilder.<Object>literal("entity")
                                            .then(RequiredArgumentBuilder.<Object, Object>argument("source", (ArgumentType<Object>) (ArgumentType<?>) EntityArgument.entity())
                                                    .executes(c -> 1)
                                                    .then(RequiredArgumentBuilder.<Object, Object>argument("path", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                            .executes(c -> 1)))))));
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("data")
                    .then(LiteralArgumentBuilder.<Object>literal("merge")
                            .then(LiteralArgumentBuilder.<Object>literal("entity")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument("target", (ArgumentType<Object>) (ArgumentType<?>) EntityArgument.entity())
                                            .then(RequiredArgumentBuilder.<Object, CompoundTag>argument("nbt", CompoundTagArgument.compoundTag())
                                                    .executes(c -> 1)))))
                    .then(LiteralArgumentBuilder.<Object>literal("remove")
                            .then(LiteralArgumentBuilder.<Object>literal("storage")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument("target", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                            .then(RequiredArgumentBuilder.<Object, Object>argument("path", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                    .executes(c -> 1)))))
                    .then(LiteralArgumentBuilder.<Object>literal("modify")
                            .then(LiteralArgumentBuilder.<Object>literal("storage")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument("target", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                            .then(RequiredArgumentBuilder.<Object, Object>argument("targetPath", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                    .then(LiteralArgumentBuilder.<Object>literal("set")
                                                            .then(LiteralArgumentBuilder.<Object>literal("value")
                                                                    .then(RequiredArgumentBuilder.<Object, Tag>argument("value", NbtTagArgument.nbtTag())
                                                                            .executes(c -> 1)))))))));

            // Register target functions with real parsed UnboundEntryAction + FunctionSourceCapture
            Map<Identifier, CommandFunction<CommandSourceStack>> fnMap = new HashMap<>();
            Identifier bsCheckId = Identifier.fromNamespaceAndPath("bs.raycast", "check/block/any");
            String bsCheckCmd = "scoreboard players add #raycast hits 1";
            FunctionSourceCapture.record(bsCheckId, List.of(bsCheckCmd));
            var bsChain = (com.mojang.brigadier.context.ContextChain<CommandSourceStack>)
                    (com.mojang.brigadier.context.ContextChain<?>) com.mojang.brigadier.context.ContextChain
                            .tryFlatten(dispatcher.parse(bsCheckCmd, adminParseSrc).getContext().build(bsCheckCmd)).orElseThrow();
            fnMap.put(bsCheckId, new PlainTextFunction<>(bsCheckId,
                    List.of(new net.minecraft.commands.execution.tasks.BuildContexts.Unbound<>(bsCheckCmd, bsChain))));
            for (int f = 0; f < 6; f++) {
                Identifier fid = Identifier.fromNamespaceAndPath("stellarity",
                        "util/animated_java/eol/animations/eol_flying/zzz/frames/" + f);
                String fCmd = "scoreboard players set #frame hits " + (100 + f);
                FunctionSourceCapture.record(fid, List.of(fCmd));
                var fChain = (com.mojang.brigadier.context.ContextChain<CommandSourceStack>)
                        (com.mojang.brigadier.context.ContextChain<?>) com.mojang.brigadier.context.ContextChain
                                .tryFlatten(dispatcher.parse(fCmd, adminParseSrc).getContext().build(fCmd)).orElseThrow();
                fnMap.put(fid, new PlainTextFunction<>(fid,
                        List.of(new net.minecraft.commands.execution.tasks.BuildContexts.Unbound<>(fCmd, fChain))));
            }
            Identifier locCalleeId = Identifier.fromNamespaceAndPath("animated_java",
                    "attack/root/on_tick/select_locator_consume/as_locator_consume");
            String locCalleeCmd = "scoreboard players add @s hits 1";
            FunctionSourceCapture.record(locCalleeId, List.of(locCalleeCmd));
            var locCalleeChain = (com.mojang.brigadier.context.ContextChain<CommandSourceStack>)
                    (com.mojang.brigadier.context.ContextChain<?>) com.mojang.brigadier.context.ContextChain
                            .tryFlatten(dispatcher.parse(locCalleeCmd, adminParseSrc).getContext().build(locCalleeCmd)).orElseThrow();
            fnMap.put(locCalleeId, new PlainTextFunction<>(locCalleeId,
                    List.of(new net.minecraft.commands.execution.tasks.BuildContexts.Unbound<>(locCalleeCmd, locCalleeChain))));

            ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
            setField(fakeLib, ServerFunctionLibrary.class, "functions", fnMap);
            setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
            mgr.onReload(fakeLib);
            // Pre-compile plain callees so Tier-0 stub dispatcher (no-op executes) never masks scoreboard mutations
            mgr.runtime().compileNow(ResourceId.of("bs.raycast", "check/block/any"), false);
            for (int f = 0; f < 6; f++) {
                mgr.runtime().compileNow(ResourceId.of("stellarity",
                        "util/animated_java/eol/animations/eol_flying/zzz/frames/" + f), false);
            }
            mgr.runtime().compileNow(ResourceId.of("animated_java",
                    "attack/root/on_tick/select_locator_consume/as_locator_consume"), false);

            storage.set(Identifier.fromNamespaceAndPath("bs", "data"),
                    NbtRuntimeOps.parseCompoundTag("{raycast:{step:1}}"));
            storage.set(Identifier.fromNamespaceAndPath("animated_java", "temp"),
                    NbtRuntimeOps.parseCompoundTag("{entry:{data:{uuids_by_name:{b0:\"x\"}}}}"));

            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    Map.of("aj.i", ObjectiveKind.DUMMY, "hits", ObjectiveKind.DUMMY), null, null);

            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 50_000;

            // --- Fix 3: Bookshelf `execute unless block ~ ~ ~ $(ignored_blocks)` ---
            String bsLine = "execute unless block ~ ~ ~ $(ignored_blocks) run function bs.raycast:check/block/any with storage bs:data raycast";
            var bsExtracted = extractRealLineMc26(engine, unpacker, adminParseSrc, bsLine, Map.of("ignored_blocks", "minecraft:stone"));
            var bsLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("bs.raycast", "recurse_1_next"), bsExtracted, 1, unpacker, liftOpts);
            assertNotNull(bsLifted);
            assertTrue(bsLifted.fullyNative(), "MC26 Bookshelf `unless block ~ ~ ~ $(ignored_blocks)` MUST lift 100% natively!");
            assertTrue(containsOpMc26(bsLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.BLOCK_PREDICATE_EVAL));

            Tier4FusedMacroFunction<Object> bsFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("bs.raycast", "recurse_1_next"), engine,
                    List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(bsLine), bsLine, 1)),
                    List.of("ignored_blocks"), liftOpts, mgr.tier4FusedCompiler());
            assertTrue(bsFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{"minecraft:stone"}));
            assertTrue(bsFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{"minecraft:stone"}));
            FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#raycast"), hitObj).set(0);
            for (int i = 0; i < 8; i++) {
                assertTrue(bsFn.tryExecuteFused(adminParseSrc, new Object[]{"minecraft:stone"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            }
            assertEquals(8, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#raycast"), hitObj).value());
            assertEquals(1L, FusedMacroRuntimeHelper.localHoleCacheMisses());
            assertEquals(7L, FusedMacroRuntimeHelper.localHoleCacheHits());
            level.loaded = false;
            assertTrue(bsFn.tryExecuteFused(adminParseSrc, new Object[]{"minecraft:stone"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(8, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#raycast"), hitObj).value());
            level.loaded = true;

            // --- Fix 4a: Stellarity `apply_frame` partial RESOURCE_ID -> 0 LocalHoleCache misses ---
            String afLine = "function stellarity:util/animated_java/eol/animations/eol_flying/zzz/frames/$(frame) with storage animated_java:temp entry.data.uuids_by_name";
            var afExtracted = extractRealLineMc26(engine, unpacker, adminParseSrc, afLine, Map.of("frame", 0));
            assertTrue(afExtracted.guardPlan().holes().get(0).usesDirectAffixUnbox());
            assertFalse(afExtracted.guardPlan().holes().get(0).needsLocalCacheSlot());
            Tier4FusedMacroFunction<Object> afFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("stellarity", "apply_frame"), engine,
                    List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(afLine), afLine, 1)),
                    List.of("frame"), liftOpts, mgr.tier4FusedCompiler());
            assertTrue(afFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{0}));
            assertTrue(afFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{1}));
            FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
            for (int f = 0; f < 6; f++) {
                assertTrue(afFn.tryExecuteFused(adminParseSrc, new Object[]{f}, state, level, null, 0, 64, 0, 0f, 0f, 0));
                assertEquals(100 + f, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#frame"), hitObj).value());
            }
            assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses());
            assertFalse(afFn.tryExecuteFused(adminParseSrc, new Object[]{"0 run say pwned"}, state, level, null, 0, 64, 0, 0f, 0f, 0));

            // --- Fix 4b: Shingeki `select_locator_consume` & AJ `data merge entity $(bone)` -> 0 $boxMacroArgs ---
            //? if >=26.3 {
            var markerType = net.minecraft.world.entity.EntityTypes.MARKER;
            //? } else {
            //var markerType = net.minecraft.world.entity.EntityType.MARKER;
            //? }
            net.minecraft.world.entity.Marker locatorMarker = alloc(net.minecraft.world.entity.Marker.class);
            java.util.UUID locUuid = new java.util.UUID(0x1111L, 0x2222L);
            setField(locatorMarker, net.minecraft.world.entity.Entity.class, "id", 777);
            setField(locatorMarker, net.minecraft.world.entity.Entity.class, "uuid", locUuid);
            setField(locatorMarker, net.minecraft.world.entity.Entity.class, "stringUUID", locUuid.toString());
            setField(locatorMarker, net.minecraft.world.entity.Entity.class, "type", markerType);
            setField(locatorMarker, net.minecraft.world.entity.Entity.class, "level", level);
            setField(locatorMarker, net.minecraft.world.entity.Entity.class, "position", new Vec3(5.0, 70.0, -3.0));
            level.stubEntities = List.of(locatorMarker);

            String locLine = "execute as $(uuid) positioned ^$(px) ^$(py) ^$(pz) rotated ~$(ry) ~$(rx) run function animated_java:attack/root/on_tick/select_locator_consume/as_locator_consume";
            Map<String, Object> locSample = Map.of("uuid", locUuid.toString(), "px", 0.5, "py", 1.0, "pz", -0.25, "ry", 15.0, "rx", -5.0);
            var locExtracted = extractRealLineMc26(engine, unpacker, adminParseSrc, locLine, locSample);
            var locLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("animated_java", "select_locator_consume"), locExtracted, 1, unpacker, liftOpts);
            assertNotNull(locLifted);
            assertTrue(locLifted.fullyNative());
            assertTrue(containsOpMc26(locLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.RESOLVE_ENTITY_NAME));
            var locSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                    StringTemplateParser.parse(locLine), locLifted.optimizeGuardPlan(locExtracted.guardPlan()));
            var locArt = mgr.compileTier4SingleClassArtifact(List.of(locSpec), locLifted.irFunction(), unpacker, engine.maxRedirectDepth());
            assertNotNull(locArt);
            assertEquals(0, countObjectArrayAllocsMc26(locArt.bytecode()));

            String boneLine = "data merge entity $(bone0) {transformation:[1.0f,0.0f,0.0f,0.0f,0.0f,1.0f,0.0f,0.0f,0.0f,0.0f,1.0f,0.0f,0.0f,0.0f,0.0f,1.0f],start_interpolation:0,interpolation_duration:1}";
            var boneExtracted = extractRealLineMc26(engine, unpacker, adminParseSrc, boneLine, Map.of("bone0", locUuid.toString()));
            var boneLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("stellarity", "frames_0"), boneExtracted, 1, unpacker, liftOpts);
            assertNotNull(boneLifted);
            assertTrue(boneLifted.fullyNative());
            assertTrue(containsOpMc26(boneLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.RESOLVE_ENTITY_NAME));
            assertFalse(containsOpMc26(boneLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.RESOLVE_ENTITY));
            var boneSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                    StringTemplateParser.parse(boneLine), boneLifted.optimizeGuardPlan(boneExtracted.guardPlan()));
            var boneArt = mgr.compileTier4SingleClassArtifact(List.of(boneSpec), boneLifted.irFunction(), unpacker, engine.maxRedirectDepth());
            assertNotNull(boneArt);
            assertEquals(0, countObjectArrayAllocsMc26(boneArt.bytecode()));

            // --- Fix 4c: Stellarity `"$(id)"` & Microbench `"k_$(idx)"` -> 0 LocalHoleCache misses ---
            String dmLine = "execute if score #success aj.i matches 0 run data remove storage animated_java:data \"$(id)\"";
            String mbLine = "data modify storage mcfbench:st \"k_$(idx)\" set value $(val)";
            Tier4FusedMacroFunction<Object> dmFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("stellarity", "data_manager_1"), engine,
                    List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(dmLine), dmLine, 1)),
                    List.of("id"), liftOpts, mgr.tier4FusedCompiler());
            assertTrue(dmFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{"e0"}));
            assertTrue(dmFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{"e1"}));
            Tier4FusedMacroFunction<Object> mbFn = new Tier4FusedMacroFunction<>(
                    ResourceId.of("mcfbench", "write_key"), engine,
                    List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(mbLine), mbLine, 1)),
                    List.of("idx", "val"), liftOpts, mgr.tier4FusedCompiler());
            assertTrue(mbFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{0, 10}));
            assertTrue(mbFn.observeAndLearnFromRawArgs(adminParseSrc, new Object[]{1, 20}));

            FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
            Identifier mbId = Identifier.fromNamespaceAndPath("mcfbench", "st");
            Identifier ajDataId = Identifier.fromNamespaceAndPath("animated_java", "data");
            CompoundTag ajSeed = new CompoundTag();
            for (int i = 0; i < 6; i++) ajSeed.putInt("e" + i, i);
            storage.set(ajDataId, ajSeed);
            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#success"), ajI).set(0);
            for (int i = 0; i < 6; i++) {
                assertTrue(mbFn.tryExecuteFused(adminParseSrc, new Object[]{i, i * 10}, state, level, null, 0, 64, 0, 0f, 0f, 0));
                assertTrue(dmFn.tryExecuteFused(adminParseSrc, new Object[]{"e" + i}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            }
            assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses());
            for (int i = 0; i < 6; i++) {
                assertEquals(i * 10, ((IntTag) storage.get(mbId).get("k_" + i)).value());
                assertFalse(storage.get(ajDataId).contains("e" + i));
            }
            assertFalse(mbFn.tryExecuteFused(adminParseSrc, new Object[]{"0\" evil", 1}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertFalse(dmFn.tryExecuteFused(adminParseSrc, new Object[]{"a\\b"}, state, level, null, 0, 64, 0, 0f, 0f, 0));

            // --- Stage 1b-1: Shingeki apply_frame + snc animate native lifting & Bookshelf static-path 0 $boxMacroArgs ---
            String applyFrameLine = "execute on passengers if entity @s[tag=aj.global.data] run function animated_java:attack/animations/walk/zzz/frames/$(frame) with entity @s data.uuids_by_name";
            var afEx = extractRealLineMc26(engine, unpacker, adminParseSrc, applyFrameLine, Map.of("frame", 1));
            var afLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("animated_java", "apply_frame"), afEx, 1, unpacker, liftOpts);
            assertNotNull(afLifted);
            assertTrue(afLifted.fullyNative(), "MC 26 apply_frame MUST lift 100% natively!");
            assertFalse(containsOpMc26(afLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.TEMPLATE_ACTION_CMD));
            var afOptPlan = afLifted.optimizeGuardPlan(afEx.guardPlan());
            assertTrue(afOptPlan.supportsZeroStringifyFastPath());
            assertFalse(afOptPlan.needsGuardState());
            assertTrue(afOptPlan.holes().stream().noneMatch(com.mcfjit.frontend.packrat.fusion.SpineHoleSpec::needsLocalCacheSlot));

            String bsXLine = "execute positioned ~$(sx) ~ ~ run return run function bs.raycast:check/block/any with storage bs:data raycast";
            var bsXEx = extractRealLineMc26(engine, unpacker, adminParseSrc, bsXLine, Map.of("sx", 0.5));
            var bsXLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("bs.raycast", "recurse_1_x"), bsXEx, 1, unpacker, liftOpts);
            assertNotNull(bsXLifted);
            assertTrue(bsXLifted.fullyNative());
            var bsXOptPlan = bsXLifted.optimizeGuardPlan(bsXEx.guardPlan());
            assertFalse(bsXOptPlan.needsGuardState());
            var bsXSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                    StringTemplateParser.parse(bsXLine), bsXOptPlan);
            var bsXArt = mgr.compileTier4SingleClassArtifact(
                    List.of(bsXSpec), bsXLifted.irFunction(), unpacker, engine.maxRedirectDepth());
            assertNotNull(bsXArt);
            assertTrue(bsXArt.unboxedHoles());
            assertEquals(0, countObjectArrayAllocsMc26(bsXArt.bytecode()),
                    "Static-path `with storage bs:data raycast` MUST emit ZERO $boxMacroArgs Object[] allocations!");
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void stage1b1AsyncOffThreadTier4PromotionReloadDiscardAndCloseSafety() throws Exception {
        ScoreStubServer srv = alloc(ScoreStubServer.class);
        try {
            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            srv.sb = sb;

            ScoreStubLevel level = alloc(ScoreStubLevel.class);
            level.srv = srv;
            level.sb = sb;
            setField(level, ServerLevel.class, "server", srv);

            CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("scoreboard")
                    .requires(PackratTier4FabricIntegrationTest::hasPerm2)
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
                                                                Objective obj = sb.getObjective(ctx.getArgument("objective", String.class));
                                                                if (obj != null) {
                                                                    ScoreHolderArgument.Result res = ctx.getArgument("targets", ScoreHolderArgument.Result.class);
                                                                    CommandSourceStack src = (CommandSourceStack) ctx.getSource();
                                                                    //? if >=26.4 {
                                                                    for (ScoreHolder h : res.getNames(srv, src, s -> List.of())) {
                                                                    //? } else {
                                                                    //for (ScoreHolder h : res.getNames(src, List::of)) {
                                                                    //? }
                                                                        sb.getOrCreatePlayerScore(h, obj).add(val);
                                                                    }
                                                                }
                                                                return val;
                                                            })))))));
            StubCommands fakeCommands = alloc(StubCommands.class);
            //? if >=26.4 {
            net.minecraft.commands.ParseBox box = alloc(net.minecraft.commands.ParseBox.class);
            setField(box, net.minecraft.commands.CommandBox.class, "dispatcher", dispatcher);
            fakeCommands.stubBox = box;
            //? } else {
            //fakeCommands.disp = (CommandDispatcher<CommandSourceStack>) (CommandDispatcher<?>) dispatcher;
            //? }
            srv.stubCommands = fakeCommands;

            //? if >=26.3 {
            CommandSourceStack admin = new CommandSourceStack(
                    CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
                    level, LevelBasedPermissionSet.OWNER, Component.literal("Admin"), srv);
            //? } else {
            //CommandSourceStack admin = new CommandSourceStack(
            //        CommandSource.NULL, new Vec3(0.0, 64.0, 0.0), new Vec2(0.0f, 0.0f),
            //        level, LevelBasedPermissionSet.OWNER, "Admin", Component.literal("Admin"), srv, null);
            //? }

            Class<?> macroEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$MacroEntry");
            Identifier fnAId = Identifier.fromNamespaceAndPath("async_t4", "add_pts");
            Identifier fnBId = Identifier.fromNamespaceAndPath("async_t4", "reload_race");
            List<String> fnASrc = List.of("$scoreboard players add #async pts $(v)");
            List<String> fnBSrc = List.of("$scoreboard players add #race pts $(v)");
            FunctionSourceCapture.record(fnAId, fnASrc);
            FunctionSourceCapture.record(fnBId, fnBSrc);

            Object eA = alloc(macroEntryCls);
            setField(eA, macroEntryCls, "template", net.minecraft.commands.functions.StringTemplate.fromString("scoreboard players add #async pts $(v)"));
            net.minecraft.commands.functions.MacroFunction<CommandSourceStack> fnA = alloc(net.minecraft.commands.functions.MacroFunction.class);
            setField(fnA, net.minecraft.commands.functions.MacroFunction.class, "id", fnAId);
            setField(fnA, net.minecraft.commands.functions.MacroFunction.class, "parameters", List.of("v"));
            setField(fnA, net.minecraft.commands.functions.MacroFunction.class, "entries", List.of(eA));

            Object eB = alloc(macroEntryCls);
            setField(eB, macroEntryCls, "template", net.minecraft.commands.functions.StringTemplate.fromString("scoreboard players add #race pts $(v)"));
            net.minecraft.commands.functions.MacroFunction<CommandSourceStack> fnB = alloc(net.minecraft.commands.functions.MacroFunction.class);
            setField(fnB, net.minecraft.commands.functions.MacroFunction.class, "id", fnBId);
            setField(fnB, net.minecraft.commands.functions.MacroFunction.class, "parameters", List.of("v"));
            setField(fnB, net.minecraft.commands.functions.MacroFunction.class, "entries", List.of(eB));

            ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
            setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(fnAId, fnA, fnBId, fnB));
            setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
            net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
                @Override public CommandSourceStack getGameLoopSender() { return admin; }
            };
            srv.stubFunctions = stubFnMgr;

            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            mgr.onReload(fakeLib);
            assertTrue(mgr.isAsyncTier4Enabled());
            mgr.runtime().compileNow(ResourceId.of("async_t4", "add_pts"), true);
            mgr.runtime().compileNow(ResourceId.of("async_t4", "reload_race"), true);

            java.util.concurrent.atomic.AtomicReference<String> compileThreadName = new java.util.concurrent.atomic.AtomicReference<>();
            mgr.tier4AsyncCompileTestHook = () -> compileThreadName.set(Thread.currentThread().getName());

            sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#async"), ptsObj).set(0);
            int thresh = PackratEngineConfig.PRODUCTION.promotionThreshold();
            JitExecState st = new JitExecState();
            st.runtimeHost = mgr;
            st.baseSource = admin;
            st.remainingQuota = 10_000;
            for (int i = 1; i <= thresh; i++) {
                CompoundTag args = new CompoundTag();
                args.putInt("v", i);
                assertEquals(com.mcfjit.runtime.ExecOutcome.EXECUTED_OK,
                        mgr.tryInvokeFromRuntime(ResourceId.of("async_t4", "add_pts"), st, level, null,
                                0, 64, 0, 0f, 0f, 0, args, null, null, false, false));
            }
            assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 build must complete within timeout");
            assertEquals("mcf-jit-tier4-compiler", compileThreadName.get(),
                    "Tier-4 HiddenClass compilation MUST run off-thread on mcf-jit-tier4-compiler!");
            assertEquals(0, mgr.pendingAsyncTier4());
            assertTrue(mgr.formatTier4StatsSummary().contains("pendingAsync=0"));

            long hitsBefore = mgr.packratTier4Hits();
            int scoreBefore = sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#async"), ptsObj).value();
            CompoundTag hotArgs = new CompoundTag();
            hotArgs.putInt("v", 77);
            assertEquals(com.mcfjit.runtime.ExecOutcome.EXECUTED_OK,
                    mgr.tryInvokeFromRuntime(ResourceId.of("async_t4", "add_pts"), st, level, null,
                            0, 64, 0, 0f, 0f, 0, hotArgs, null, null, false, false));
            assertEquals(hitsBefore + 1, mgr.packratTier4Hits(), "Post-async call MUST hit published Tier-4 shape!");
            assertEquals(scoreBefore + 77, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#async"), ptsObj).value());

            // In-flight async Tier-4 compile MUST be cleanly discarded on /reload!
            java.util.concurrent.CountDownLatch enteredWorker = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch releaseWorker = new java.util.concurrent.CountDownLatch(1);
            mgr.tier4AsyncCompileTestHook = () -> {
                enteredWorker.countDown();
                try {
                    releaseWorker.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            };
            for (int i = 1; i <= thresh; i++) {
                CompoundTag args = new CompoundTag();
                args.putInt("v", i);
                assertEquals(com.mcfjit.runtime.ExecOutcome.EXECUTED_OK,
                        mgr.tryInvokeFromRuntime(ResourceId.of("async_t4", "reload_race"), st, level, null,
                                0, 64, 0, 0f, 0f, 0, args, null, null, false, false));
            }
            assertTrue(enteredWorker.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertTrue(mgr.pendingAsyncTier4() >= 1);

            Tier4FusedMacroFunction<Object> oldGenFnB =
                    mgr.caches().packratTier4Functions.get(ResourceId.of("async_t4", "reload_race")).orElseThrow();
            mgr.onReload(fakeLib);
            releaseWorker.countDown();
            assertTrue(mgr.awaitPendingAsyncTier4(5_000L));
            assertEquals(0, mgr.pendingAsyncTier4());
            assertEquals(0, oldGenFnB.stats().compiledShapes(),
                    "Stale in-flight Tier-4 compile MUST be discarded without publishing after /reload!");

            // close() mid-compile cleans up cleanly without leaking threads!
            mgr.runtime().compileNow(ResourceId.of("async_t4", "reload_race"), true);
            java.util.concurrent.CountDownLatch enteredClose = new java.util.concurrent.CountDownLatch(1);
            java.util.concurrent.CountDownLatch releaseClose = new java.util.concurrent.CountDownLatch(1);
            mgr.tier4AsyncCompileTestHook = () -> {
                enteredClose.countDown();
                try {
                    releaseClose.await(5, java.util.concurrent.TimeUnit.SECONDS);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            };
            for (int i = 1; i <= thresh; i++) {
                CompoundTag args = new CompoundTag();
                args.putInt("v", i);
                assertEquals(com.mcfjit.runtime.ExecOutcome.EXECUTED_OK,
                        mgr.tryInvokeFromRuntime(ResourceId.of("async_t4", "reload_race"), st, level, null,
                                0, 64, 0, 0f, 0f, 0, args, null, null, false, false));
            }
            assertTrue(enteredClose.await(5, java.util.concurrent.TimeUnit.SECONDS));
            releaseClose.countDown();
            mgr.close();
            assertEquals(0, mgr.pendingAsyncTier4());
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    // =========================================================================
    // Stage 1b-2: Live Mojang MC 26.x TagParser Bit-for-Bit Parity + Tier-4 Leaf Freezing
    // =========================================================================

    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    void stage1b2SnbtPureSplitterMcSnbtHostOpsBitForBitMojangParityAndZeroHotPathCalls() throws Exception {
        var valGrammar = com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar
                .createValueGrammar(McSnbtHostOps.INSTANCE);
        var cmpGrammar = com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar
                .createCompoundGrammar(McSnbtHostOps.INSTANCE);

        // 1. Exhaustive SNBT corpus compared bit-for-bit against live MC 26.x Mojang TagParser
        List<String> cases = List.of(
                "1b", "-128B", "2s", "3", "4L", "1.5f", "2.5d", ".5", "true", "false",
                "\"str\"", "'str'", "\"\"", "\"a\\\"b\\\\c\"", "'a\\'b\\\\c'", "unquoted",
                "{}", "[]", "[B;]", "[I;]", "[L;]",
                "{a:1b,b:2s,c:3,d:4L,e:1.5f,f:2.5d,g:true,h:false,i:\"str\",j:'str',k:unquoted}",
                "{a:1,}", "[1,2,3,]", "[I; 1, -2, 3,]", "[B; 1b, -1b]", "[L; 10L, -20L]",
                "{nested:{list:[{id:\"minecraft:stone\",Count:1b}],arr:[I;10,20]}}",
                "0xFF", "0b1010", "1_000", "200ub", "-0x10si",
                "[1, \"a\", 2.5f]",
                "[[1, \"a\"], {k: 0xFF}]",
                "uuid(\"12345678-1234-1234-1234-1234567890ab\")",
                "bool(1)", "bool(0)", "bool(true)",
                "\"\\u0041\\x42\"", "\"line1\\nline2\"", "\"\\N{LATIN CAPITAL LETTER A}\"",
                "[B; 1, 200u, 200ub]", "[B; true]", "[B; 1i]", "[B; 200]",
                "[I; 1b, 2s, 3, 0xFF]", "[L; 1, 2b, 3s, 4L]",
                "-0x10", "01", "128b", "+foo", ".5foo", "unknown_op(1)",
                "{\"\":1}", "{a:1", "[1,2", "{,}", "[,]", "\"unterminated", "\"bad\\q\""
        );

        for (String snbt : cases) {
            Tag vanillaTag = null;
            boolean vanillaOk = false;
            try {
                vanillaTag = NbtRuntimeOps.parseAnyTag(snbt);
                vanillaOk = (vanillaTag != null);
            } catch (Exception ignored) {
                vanillaOk = false;
            }

            com.mcfjit.ir.model.NbtValue parsed = valGrammar.parse(
                    new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
                            new com.mcfjit.frontend.packrat.core.TrackingStringReader(snbt)));
            Tag packratTag = parsed != null ? NbtRuntimeOps.irNbtToMcTag(parsed) : null;

            assertEquals(vanillaOk, packratTag != null,
                    "Acceptance mismatch vs live MC 26.x Mojang TagParser for SNBT: " + snbt);
            if (vanillaOk) {
                assertEquals(vanillaTag, packratTag,
                        "Bit-for-bit Tag mismatch vs live MC 26.x Mojang TagParser for SNBT: " + snbt);
                assertEquals(vanillaTag.toString(), packratTag.toString(),
                        "Canonical SNBT mismatch vs live MC 26.x Mojang TagParser for SNBT: " + snbt);
            }
        }

        // Verify trailing comma + 0xFF directly via compound grammar
        var trailingCmp = cmpGrammar.parse(new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
                new com.mcfjit.frontend.packrat.core.TrackingStringReader("{a: 0xFF,}")));
        assertNotNull(trailingCmp);
        assertEquals(NbtRuntimeOps.parseCompoundTag("{a: 0xFF,}"), NbtRuntimeOps.irNbtToMcTag(trailingCmp));

        // 2. End-to-end Tier-4 compilation on MC 26.x:
        //    `{k0: 0xFF, k1: uuid("..."), hetero: [1, "a", 2.5f], k2: $(dyn)}` freezes static leaves ONCE
        //    at compile time via McSnbtHostOps and executes on Tier-4 steady-state with ZERO McSnbtHostOps calls!
        ScoreStubServer srv = alloc(ScoreStubServer.class);
        try {
            Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
            storage.map = new HashMap<>();
            srv.storage = storage;
            ServerScoreboard sb = new ServerScoreboard(srv) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            srv.sb = sb;
            ScoreStubLevel level = alloc(ScoreStubLevel.class);
            level.srv = srv;
            level.sb = sb;

            CommandDispatcher<Object> dispatcher = new CommandDispatcher<>();
            dispatcher.register(LiteralArgumentBuilder.<Object>literal("data")
                    .then(LiteralArgumentBuilder.<Object>literal("modify")
                            .then(LiteralArgumentBuilder.<Object>literal("storage")
                                    .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                    "target", (ArgumentType<Object>) (ArgumentType<?>) IdentifierArgument.id())
                                            .then(RequiredArgumentBuilder.<Object, Object>argument(
                                                            "targetPath", (ArgumentType<Object>) (ArgumentType<?>) NbtPathArgument.nbtPath())
                                                    .then(LiteralArgumentBuilder.<Object>literal("set")
                                                            .then(LiteralArgumentBuilder.<Object>literal("value")
                                                                    .then(RequiredArgumentBuilder.<Object, Tag>argument("value", NbtTagArgument.nbtTag())
                                                                            .executes(c -> 1)))))))));

            AtomicInteger hostLeafCalls = new AtomicInteger();
            AtomicInteger hostQuotedCalls = new AtomicInteger();
            com.mcfjit.frontend.packrat.grammar.SnbtHostOps spyHostOps = new com.mcfjit.frontend.packrat.grammar.SnbtHostOps() {
                @Override public com.mcfjit.ir.model.NbtValue parseLeaf(String s) {
                    hostLeafCalls.incrementAndGet();
                    return McSnbtHostOps.INSTANCE.parseLeaf(s);
                }
                @Override public com.mcfjit.ir.model.NbtValue parseQuotedString(String s) {
                    hostQuotedCalls.incrementAndGet();
                    return McSnbtHostOps.INSTANCE.parseQuotedString(s);
                }
                @Override public com.mcfjit.ir.model.NbtValue parseTypedArrayElement(char t, String s) {
                    hostLeafCalls.incrementAndGet();
                    return McSnbtHostOps.INSTANCE.parseTypedArrayElement(t, s);
                }
                @Override public com.mcfjit.ir.model.NbtValue buildList(List<com.mcfjit.ir.model.NbtValue> el) {
                    return McSnbtHostOps.INSTANCE.buildList(el);
                }
                @Override public com.mcfjit.ir.model.NbtValue buildTypedArray(char t, List<com.mcfjit.ir.model.NbtValue> el) {
                    return McSnbtHostOps.INSTANCE.buildTypedArray(t, el);
                }
                @Override public boolean supportsBuiltinOps() { return McSnbtHostOps.INSTANCE.supportsBuiltinOps(); }
                @Override public boolean allowsTrailingCommas() { return McSnbtHostOps.INSTANCE.allowsTrailingCommas(); }
                @Override public boolean allowsEmptyCompoundKey() { return McSnbtHostOps.INSTANCE.allowsEmptyCompoundKey(); }
                @Override public boolean allowsTypedArrayHeaderWhitespace() {
                    return McSnbtHostOps.INSTANCE.allowsTypedArrayHeaderWhitespace();
                }
            };

            ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
            Object adminParseSrc = makeParseSource(true);
            //? if >=26.3 {
            CommandSourceStack adminCss = new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(1.0, 64.0, -2.0),
                    new Vec2(15.0f, 90.0f),
                    level,
                    LevelBasedPermissionSet.OWNER,
                    Component.literal("Admin"),
                    null
            );
            //? } else {
            //CommandSourceStack adminCss = new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(1.0, 64.0, -2.0),
            //        new Vec2(15.0f, 90.0f),
            //        level,
            //        LevelBasedPermissionSet.OWNER,
            //        "Admin",
            //        Component.literal("Admin"),
            //        srv,
            //        null
            //);
            //? }
            Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
            BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(spyHostOps), unpacker, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(Map.of(), null, null);

            String tpl = "data modify storage ns:db out set value "
                    + "{k0: 0xFF, k1: uuid(\"12345678-1234-1234-1234-1234567890ab\"), "
                    + "hetero: [1, \"a\", 2.5f], k2: $(dyn)}";
            Tier4FusedMacroLine<Object> tier4 = new Tier4FusedMacroLine<>(
                    engine, StringTemplateParser.parse(tpl), List.of("dyn"), liftOpts, mgr.tier4FusedCompiler());
            for (int i = 1; i <= 2; i++) {
                assertTrue(tier4.evaluateAndLearnFallback(adminParseSrc, new Object[]{i}, Map.of("dyn", i)).succeeded());
            }
            assertEquals(1, tier4.stats().compiledZeroStringifyShapes(),
                    "MC 26.x modern SNBT compound with 0xFF + uuid(...) + heterogeneous list + $(dyn) MUST compile to Tier-4 Mode-1!");
            assertTrue(hostLeafCalls.get() > 0, "Compile/learn phase must freeze static leaves via McSnbtHostOps");

            hostLeafCalls.set(0);
            hostQuotedCalls.set(0);
            JitExecState state = new JitExecState();
            state.runtimeHost = mgr;
            state.baseSource = adminCss;
            state.remainingQuota = 5000;
            Identifier dbId = Identifier.fromNamespaceAndPath("ns", "db");

            for (int dynVal : new int[]{7, 42, -99}) {
                assertTrue(tier4.tryExecuteFused(
                        adminParseSrc, new Object[]{dynVal}, state, level, null, 0, 64, 0, 0f, 0f, 0));
                assertTrue(state.lastSuccess);
                CompoundTag expected = NbtRuntimeOps.parseCompoundTag(
                        "{k0: 0xFF, k1: uuid(\"12345678-1234-1234-1234-1234567890ab\"), "
                                + "hetero: [1, \"a\", 2.5f], k2: " + dynVal + "}");
                assertEquals(expected, storage.get(dbId).get("out"),
                        "MC 26.x Tier-4 compiled storage output MUST match live Mojang TagParser bit-for-bit!");
            }
            assertEquals(0, hostLeafCalls.get(), "Tier-4 steady-state execution MUST call McSnbtHostOps.parseLeaf 0 times!");
            assertEquals(0, hostQuotedCalls.get(), "Tier-4 steady-state execution MUST call McSnbtHostOps.parseQuotedString 0 times!");
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }
}
