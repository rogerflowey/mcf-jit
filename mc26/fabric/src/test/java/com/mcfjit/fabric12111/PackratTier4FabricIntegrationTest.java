package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.fusion.Tier4FusedMacroFunction;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
//? }
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.RangeArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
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

    private static final class ScoreStubServer extends DedicatedServer {
        ServerScoreboard sb;
        ScoreStubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }
        @Override public ServerScoreboard getScoreboard() { return sb; }
    }

    private static final class ScoreStubLevel extends ServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        ScoreStubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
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
}
