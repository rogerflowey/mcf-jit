package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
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
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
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
}
