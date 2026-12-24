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
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.DoubleArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.commands.arguments.ResourceOrTagArgument;
import net.minecraft.commands.arguments.ResourceOrTagKeyArgument;
import net.minecraft.commands.execution.ExecutionContext;
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
import net.minecraft.commands.arguments.CompoundTagArgument;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityArgument;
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
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live Minecraft 1.21.1–1.21.11 integration tests for {@link McPackratArgumentBindings},
 * {@link Tier4FusedMacroLine} + {@link ServerJitManager#compileTier4Phase2} (real
 * {@code McfBytecodeCompiler} Phase-2 IR-ASM), Tier-3 ASM Spine for modded commands,
 * permission isolation, injection rollback safety, and {@code /reload} cache eviction.
 */
class PackratTier4FabricIntegrationTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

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

    private static CommandSourceStack makeSource(
            ServerLevel level, MinecraftServer server, boolean highPerm
    ) {
        return new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(1.0, 64.0, -2.0),
                new Vec2(15.0f, 90.0f),
                level,
                //? if >=1.21.11 {
                highPerm ? LevelBasedPermissionSet.OWNER : LevelBasedPermissionSet.ALL,
                //? } else {
                //highPerm ? 4 : 0,
                //? }
                highPerm ? "Admin" : "Guest",
                Component.literal(highPerm ? "Admin" : "Guest"),
                server,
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
        net.minecraft.commands.Commands fakeCommands = alloc(net.minecraft.commands.Commands.class);
        setField(fakeCommands, net.minecraft.commands.Commands.class, "dispatcher", dispatcher);
        net.minecraft.server.ServerFunctionManager fakeFnMgr = alloc(net.minecraft.server.ServerFunctionManager.class);
        setField(fakeFnMgr, net.minecraft.server.ServerFunctionManager.class, "server", srv);
        try {
            var resourcesField = MinecraftServer.class.getDeclaredField("resources");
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
            setField(srv, MinecraftServer.class, "functionManager", fakeFnMgr);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static CommandDispatcher<CommandSourceStack> buildRealMcDispatcher(
            CustomModArg modArg,
            AtomicReference<CompoundTag> lastModTag,
            AtomicInteger modCalls
    ) {
        CommandDispatcher<CommandSourceStack> d = new CommandDispatcher<>();
        d.register(Commands.literal("scoreboard")
                .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                .then(Commands.literal("players")
                        .then(Commands.literal("set")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "score"))))))
                        .then(Commands.literal("add")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "score"))))))
                        .then(Commands.literal("remove")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "score"))))))));

        d.register(Commands.literal("data")
                .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                .then(Commands.literal("merge")
                        .then(Commands.literal("storage")
                                .then(Commands.argument("target", net.minecraft.commands.arguments.IdentifierArgument.id())
                                        .then(Commands.argument("nbt", CompoundTagArgument.compoundTag())
                                                .executes(ctx -> 1))))));

        d.register(Commands.literal("probe")
                .then(Commands.literal("nbt")
                        .then(Commands.argument("v", NbtTagArgument.nbtTag()).executes(ctx -> 1)))
                .then(Commands.literal("pos")
                        .then(Commands.argument("p", Vec3Argument.vec3()).executes(ctx -> 1)))
                .then(Commands.literal("bpos")
                        .then(Commands.argument("p", BlockPosArgument.blockPos()).executes(ctx -> 1)))
                .then(Commands.literal("rot")
                        .then(Commands.argument("r", RotationArgument.rotation()).executes(ctx -> 1)))
                .then(Commands.literal("range")
                        .then(Commands.argument("r", RangeArgument.intRange()).executes(ctx -> 1)))
                .then(Commands.literal("swiz")
                        .then(Commands.argument("s", SwizzleArgument.swizzle()).executes(ctx -> 1))));

        d.register(Commands.literal("mymod_cmd")
                .then(Commands.argument("handle", modArg)
                        .then(Commands.argument("payload", CompoundTagArgument.compoundTag())
                                .executes(ctx -> {
                                    lastModTag.set(CompoundTagArgument.getCompoundTag(ctx, "payload"));
                                    return modCalls.incrementAndGet();
                                }))));
        return d;
    }

    @Test
    void mcPackratBindingsPreserveSnbtFiftyKeyReuseTypedArraysCoordsAndModArgs() {
        CustomModArg modArg = new CustomModArg();
        CommandDispatcher<CommandSourceStack> dispatcher =
                buildRealMcDispatcher(modArg, new AtomicReference<>(), new AtomicInteger());
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        CommandSourceStack admin = makeSource(null, null, true);

        // 1. 50-key SNBT compound edit reuses unchanged sibling entries & preserves exact CompoundTag values
        StringBuilder sb = new StringBuilder("mymod_cmd $(h) {");
        for (int i = 0; i < 49; i++) {
            sb.append("k").append(i).append(':').append(i).append(',');
        }
        sb.append("hot:$(v)}");
        var line = engine.compileLine(sb.toString());

        for (int i = 0; i < 8; i++) {
            var res = line.instantiate(admin, Map.of("h", "@tok", "v", i));
            assertTrue(res.succeeded());
            CompoundTag tag = res.chain().getTopContext().getArgument("payload", CompoundTag.class);
            assertEquals(50, tag.size());
            assertEquals(i, NbtRuntimeOps.tagInt((IntTag) tag.get("hot")));
            assertEquals(48, NbtRuntimeOps.tagInt((IntTag) tag.get("k48")));
        }
        var stats = line.statsFor(admin);
        assertTrue(stats.incrementalShiftParses() > 0, "Expected Tier-1 incremental shift reuse when only $(v) changes");
        // Unchanged opaque mod arg should NOT be re-parsed on Tier-1 shift hits!
        int parsesBefore = modArg.parseCalls.get();
        var hit = line.instantiate(admin, Map.of("h", "@tok", "v", 999));
        assertTrue(hit.succeeded());
        assertEquals(ExecutionTier.INCREMENTAL_EDIT_SHIFT, hit.tier());
        assertEquals(parsesBefore, modArg.parseCalls.get(), "Opaque mod arg should be reused on Tier-1 shift hit");

        // 2. ByteArrayTag [B;...] & LongArrayTag [L;...] preserve exact MC tag types via Vanilla fallback!
        var nbtLine = engine.compileLine("probe nbt $(v)");
        var byteArr = nbtLine.instantiate(admin, Map.of("v", "[B;1b,2b,3b]"));
        assertTrue(byteArr.succeeded());
        Tag bTag = byteArr.chain().getTopContext().getArgument("v", Tag.class);
        assertInstanceOf(ByteArrayTag.class, bTag);
        assertArrayEquals(new byte[]{1, 2, 3}, ((ByteArrayTag) bTag).getAsByteArray());

        var longArr = nbtLine.instantiate(admin, Map.of("v", "[L;10L,20L]"));
        assertTrue(longArr.succeeded());
        Tag lTag = longArr.chain().getTopContext().getArgument("v", Tag.class);
        assertInstanceOf(LongArrayTag.class, lTag);
        assertArrayEquals(new long[]{10L, 20L}, ((LongArrayTag) lTag).getAsLongArray());

        // 3. BlockPos rejects decimals, Vec3 centers dotless integers, Swizzle & Range work cleanly
        var bposLine = engine.compileLine("probe bpos $(x) 64 0");
        assertTrue(bposLine.instantiate(admin, Map.of("x", 10)).succeeded());
        assertFalse(bposLine.instantiate(admin, Map.of("x", "10.5")).succeeded(), "BlockPos must reject decimals");
        assertTrue(engine.compileLine("probe rot ~$(y) 0").instantiate(admin, Map.of("y", 45)).succeeded());
        assertTrue(engine.compileLine("probe range $(r)").instantiate(admin, Map.of("r", "1..10")).succeeded());
        assertTrue(engine.compileLine("probe swiz $(s)").instantiate(admin, Map.of("s", "xz")).succeeded());
    }

    @Test
    void endToEndTier4FusedScoreboardMacroMutatesRealScoreboardAndGuardsInjectionAndPermissions() throws Exception {
        MinecraftServer srv = newStubServer();
        CustomModArg modArg = new CustomModArg();
        AtomicReference<CompoundTag> lastModTag = new AtomicReference<>();
        AtomicInteger modCalls = new AtomicInteger();
        CommandDispatcher<CommandSourceStack> dispatcher = buildRealMcDispatcher(modArg, lastModTag, modCalls);
        attachDispatcherToServer(srv, dispatcher);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        CommandSourceStack admin = makeSource(level, srv, true);
        CommandSourceStack guest = makeSource(level, srv, false);

        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 10_000;
        state.matExecutor = null;
        state.matX = 0.0;
        state.matY = 64.0;
        state.matZ = 0.0;
        state.matYaw = 0f;
        state.matPitch = 0f;
        state.matAnchor = 0;

        // Structural scoreboard macro with 2 variables (`op`, `val`): promotes to Tier-4 Fused IR-ASM!
        List<String> fnParams = List.of("op", "val");
        MacroTemplateSlot slot = new MacroTemplateSlot("scoreboard players $(op) p1 pts $(val)", fnParams);

        // First set p1 = 0 so subsequent adds have exact deterministic baseline
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("p1"), ptsObj).set(0);

        // Drive past PRODUCTION promotionThreshold (3) with distinct high-cardinality values so Tier 4 compiles!
        int expectedSum = 0;
        for (int i = 1; i <= 15; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    state, level, slot, fnParams, new Object[]{"add", i}, fnParams);
            if (i == PackratEngineConfig.PRODUCTION.promotionThreshold()) {
                assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 compilation must complete cleanly");
            }
            expectedSum += i;
            if (mgr.packratTier4Hits() == 0) {
                // While warming up via Tier-3/2, stub command in test dispatcher only returns score without mutating sb,
                // so sync expectedSum to actual scoreboard until Tier-4 native IR-ASM takes over!
                ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("p1"), ptsObj);
                expectedSum = info != null ? info.value() : 0;
            }
        }

        assertTrue(mgr.packratTier4Hits() > 0, "Expected Tier-4 Fused Parse+IR ASM hits after warmup!");

        // Now verify Tier-4 Fused IR-ASM directly mutates real ServerScoreboard accurately!
        long tier4Before = mgr.packratTier4Hits();
        int scoreBefore = sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("p1"), ptsObj).value();
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                state, level, slot, fnParams, new Object[]{"add", 100}, fnParams);
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                state, level, slot, fnParams, new Object[]{"add", 23}, fnParams);
        assertEquals(tier4Before + 2, mgr.packratTier4Hits(), "Both calls must hit Tier-4 Fused IR-ASM");
        assertEquals(scoreBefore + 123, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("p1"), ptsObj).value(),
                "Tier-4 Fused IR-ASM must directly update real ServerScoreboard!");

        // Injection attack MUST fail Phase-1 guard with ZERO scoreboard side effects!
        long hitsPreInj = mgr.packratTier4Hits();
        int scorePreInj = sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("p1"), ptsObj).value();
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                state, level, slot, fnParams, new Object[]{"add", "50 run say pwned"}, fnParams);
        assertEquals(hitsPreInj, mgr.packratTier4Hits(), "Injection MUST deopt out of Tier-4 Fused");
        assertEquals(scorePreInj, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("p1"), ptsObj).value(),
                "Injection MUST NOT mutate scoreboard!");

        // Permission isolation: guest (perm 0) MUST NOT hit admin's compiled Tier-4 shape!
        state.baseSource = guest;
        CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                state, level, slot, fnParams, new Object[]{"add", 500}, fnParams);
        assertEquals(hitsPreInj, mgr.packratTier4Hits(), "Low-perm guest MUST NOT hit admin Tier-4 shape");
        assertEquals(scorePreInj, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("p1"), ptsObj).value(),
                "Low-perm guest MUST NOT mutate scoreboard!");

        // Modded command with custom opaque ArgumentType + partial SNBT promotes all the way to Tier-4 Mode-1
        // via Universal PARSED_VALUE + ParameterizedChainBlueprint (zero full-line stringify + 1-entry cache)!
        state.baseSource = admin;
        long tier4PreMod = mgr.packratTier4Hits();
        List<String> modParams = List.of("h", "v");
        MacroTemplateSlot modSlot = new MacroTemplateSlot("mymod_cmd $(h) {a:1,b:2,hot:$(v)}", modParams);
        for (int i = 1; i <= 12; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    state, level, modSlot, modParams, new Object[]{"@mod", i}, modParams);
            if (i == PackratEngineConfig.PRODUCTION.promotionThreshold()) {
                assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 modded line compile must complete");
            }
        }
        assertTrue(mgr.packratTier4Hits() > tier4PreMod,
                "Modded command with single-var opaque arg + partial SNBT MUST promote to Tier-4 Fused!");
        assertNotNull(lastModTag.get());
        assertEquals(12, NbtRuntimeOps.tagInt((IntTag) lastModTag.get().get("hot")));
        // Verify 1-entry HoleSliceCache incurs ZERO extra CustomModArg.parse calls while $(h) stays "@mod"
        int modParsesStable = modArg.parseCalls.get();
        for (int i = 20; i <= 30; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    state, level, modSlot, modParams, new Object[]{"@mod", i}, modParams);
        }
        assertEquals(modParsesStable, modArg.parseCalls.get(),
                "Tier-4 Mode-1 HoleSliceCache MUST avoid re-parsing unchanged CustomModArg!");
        assertEquals(30, NbtRuntimeOps.tagInt((IntTag) lastModTag.get().get("hot")));

        // Score cache clear is decoupled from Tier-4 caches; explicit clearTier4Caches / global assumption clear evicts them.
        ServerRuntimeCaches caches = mgr.caches();
        assertTrue(caches.packratTier4Lines.size() > 0);
        caches.clearScoreCache();
        assertTrue(caches.packratTier4Lines.size() > 0, "clearScoreCache must not evict unrelated Tier-4 lines");
        mgr.onScoreboardObjectiveAssumptionChanged("unrelated_obj");
        assertTrue(caches.packratTier4Lines.size() > 0, "Unrelated objective change must not evict Tier-4 lines");
        mgr.onScoreboardObjectiveAssumptionChanged(null);
        assertEquals(0, caches.packratTier4Lines.size(), "Global scoreboard assumption clear must evict Tier-4 lines");

        // Wave R3 proof: inspect ACTUAL compiled single-class HiddenClass artifact for real MC scoreboard macro!
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine =
                caches.getOrCreatePackratEngine(dispatcher, new Mc121ArgUnpacker());
        var tpl = StringTemplateParser.parse("scoreboard players $(op) p1 pts $(val)");
        var exp = com.mcfjit.frontend.packrat.macro.TemplateEditBuilder.expandInitial(tpl, Map.of("op", "add", "val", "5"));
        assertNotNull(exp);
        var input = new com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput<>(
                exp.expandedText(), admin, new Mc121ArgUnpacker().permissionCacheKey(admin), engine.maxRedirectDepth());
        var memo = new com.mcfjit.frontend.packrat.core.MemoTable(input.rawLength(), 0, 128);
        var pstate = new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(input, memo, 0, 0, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(pstate));
        var spinePlan = com.mcfjit.frontend.packrat.jit.SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), pstate.trace(), memo, exp);
        assertNotNull(spinePlan);
        var extracted = com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.extract(
                spinePlan, tpl, exp, new Mc121ArgUnpacker(), admin);
        assertNotNull(extracted);
        var lifted = new BrigadierToIrLifter().liftExtractedSpine(
                new com.mcfjit.ir.model.ResourceId("test", "wave_r3_sb"),
                extracted, 1, new Mc121ArgUnpacker(),
                new BrigadierToIrLifter.LiftOptions(mgr.snapshotObjectiveKinds(), null, null));
        assertNotNull(lifted);
        var lineSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                tpl, lifted.optimizeGuardPlan(extracted.guardPlan()));
        var fusedArt = mgr.compileTier4SingleClassArtifact(
                List.of(lineSpec), lifted.irFunction(), new Mc121ArgUnpacker(), engine.maxRedirectDepth());
        assertNotNull(fusedArt, "Wave R3 single-class compilation must succeed");
        assertTrue(fusedArt.unboxedHoles(),
                "scoreboard players $(op) p1 pts $(val) MUST compile in Wave R3 unboxed register mode!");
        com.mcfjit.jit.codegen.HiddenClassLoader.verifyBytecode(
                fusedArt.bytecode(), com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker.class.getClassLoader());

        AtomicInteger objArrays = new AtomicInteger();
        AtomicInteger mhInvokes = new AtomicInteger();
        AtomicInteger intBoxings = new AtomicInteger();
        new org.objectweb.asm.ClassReader(fusedArt.bytecode()).accept(new org.objectweb.asm.ClassVisitor(org.objectweb.asm.Opcodes.ASM9) {
            @Override
            public org.objectweb.asm.MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new org.objectweb.asm.MethodVisitor(org.objectweb.asm.Opcodes.ASM9) {
                    @Override
                    public void visitTypeInsn(int opcode, String type) {
                        if (opcode == org.objectweb.asm.Opcodes.ANEWARRAY && "java/lang/Object".equals(type)) {
                            objArrays.incrementAndGet();
                        }
                    }

                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                        if ("java/lang/invoke/MethodHandle".equals(owner)) {
                            mhInvokes.incrementAndGet();
                        }
                        if ("java/lang/Integer".equals(owner) && "valueOf".equals(mName)) {
                            intBoxings.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);
        assertEquals(0, objArrays.get(), "Wave R3 unboxed scoreboard HiddenClass MUST have ZERO Object[] allocations!");
        assertEquals(0, mhInvokes.get(), "Wave R3 single-class HiddenClass MUST have ZERO MethodHandle calls!");
        assertEquals(0, intBoxings.get(), "Wave R3 unboxed scoreboard HiddenClass MUST have ZERO Integer.valueOf boxing!");
    }

    @Test
    void waveR4WholeFunctionAtomicMixedMacroCompilesSingleClassUnboxedAndRollsBackOnGuardFailure() {
        MinecraftServer srv = newStubServer();
        CustomModArg modArg = new CustomModArg();
        CommandDispatcher<CommandSourceStack> dispatcher =
                buildRealMcDispatcher(modArg, new AtomicReference<>(), new AtomicInteger());
        attachDispatcherToServer(srv, dispatcher);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        CommandSourceStack admin = makeSource(level, srv, true);
        CommandSourceStack guest = makeSource(level, srv, false);

        // Build real Vanilla MacroFunction with 1 static line + 2 dynamic lines
        var macroFn = (net.minecraft.commands.functions.MacroFunction<CommandSourceStack>)
                net.minecraft.commands.functions.CommandFunction.fromLines(
                        McIds.fromNamespaceAndPath("wave4", "atomic_fn"),
                        dispatcher,
                        admin,
                        List.of(
                                "scoreboard players set #base pts 10",
                                "$scoreboard players $(op) #base pts $(a)",
                                "$scoreboard players add #base pts $(b)"
                        )
                );

        PackratEngineConfig fastCfg = PackratEngineConfig.DEFAULT;
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, fastCfg);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                mgr.snapshotObjectiveKinds(), null, null);

        com.mcfjit.jit.macro.Tier4FusedMacroFunction<CommandSourceStack> wholeFn =
                Mc121FunctionLifter.buildTier4FusedMacroFunction(
                        com.mcfjit.ir.model.ResourceId.of("wave4", "atomic_fn"),
                        macroFn, engine, liftOpts, mgr.tier4FusedCompiler());
        assertNotNull(wholeFn, "buildTier4FusedMacroFunction must build whole-function controller");

        // Warmup (2 observations -> compiles whole 3-line function into ONE Wave R3 single-class unboxed HiddenClass!)
        assertTrue(wholeFn.observeAndLearnFromRawArgs(admin, new Object[]{"add", 1, 2}));
        assertTrue(wholeFn.observeAndLearnFromRawArgs(admin, new Object[]{"add", 3, 4}));
        assertEquals(1, wholeFn.stats().compiledShapes());
        assertEquals(1, wholeFn.stats().compiledZeroStringifyShapes());

        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 10_000;

        // 1. Whole-function Tier-4 execution mutates real ServerScoreboard across all 3 lines: 10 + 15 + 25 = 50!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#base"), ptsObj).set(999);
        assertTrue(wholeFn.tryExecuteFused(
                admin, new Object[]{"add", 15, 25},
                state, level, null, 0.0, 64.0, 0.0, 0f, 0f, 0));
        assertEquals(50, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#base"), ptsObj).value(),
                "Whole-function Tier-4 single-class HiddenClass must execute all 3 lines accurately!");
        assertEquals(1L, wholeFn.stats().tier4Hits());

        // 2. Atomic all-or-nothing rollback: injection on line 3 deopts BEFORE line 1 (`set #base 10`) runs!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#base"), ptsObj).set(777);
        assertFalse(wholeFn.tryExecuteFused(
                admin, new Object[]{"add", 15, "25 run say pwned"},
                state, level, null, 0.0, 64.0, 0.0, 0f, 0f, 0),
                "Line-3 injection MUST fail Phase-1 guard");
        assertEquals(777, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#base"), ptsObj).value(),
                "Line-1 `set #base 10` and line-2 `add 15` MUST NOT have run on line-3 guard failure!");

        // 3. Permission isolation: guest (perm 0) MUST NOT hit admin's compiled whole-function HiddenClass!
        assertFalse(wholeFn.tryExecuteFused(
                guest, new Object[]{"add", 1, 2},
                state, level, null, 0.0, 64.0, 0.0, 0f, 0f, 0),
                "Guest MUST NOT hit admin's whole-function Tier-4 shape!");
        assertEquals(777, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#base"), ptsObj).value());
    }

    @Test
    void phase1BlueprintDirectLeafZeroQueueBypassAndTier4PerLineLastResultWriteback() {
        MinecraftServer srv = newStubServer();
        AtomicInteger leafCalls = new AtomicInteger();
        AtomicInteger leafLastArg = new AtomicInteger();
        SimpleCommandExceptionType failErr = new SimpleCommandExceptionType(Component.literal("neg"));

        CommandDispatcher<CommandSourceStack> dispatcher = buildRealMcDispatcher(
                new CustomModArg(), new AtomicReference<>(), new AtomicInteger());
        // Register a LEAF_SAFE command ("say") returning n * 3 (or throwing CommandSyntaxException for n < 0)
        dispatcher.register(Commands.literal("say")
                .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                .then(Commands.argument("n", IntegerArgumentType.integer())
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
        var execRoot = dispatcher.register(Commands.literal("execute"));
        dispatcher.register(Commands.literal("execute")
                .then(Commands.literal("run").redirect(dispatcher.getRoot()))
                .then(Commands.literal("if")
                        .then(Commands.literal("score")
                                .then(Commands.argument("target", ScoreHolderArgument.scoreHolder())
                                        .then(Commands.argument("targetObjective", ObjectiveArgument.objective())
                                                .then(Commands.literal("matches")
                                                        .then(Commands.argument("range", RangeArgument.intRange())
                                                                .fork(execRoot, ctx -> List.of(ctx.getSource()))
                                                                .executes(ctx -> 1))))))));
        attachDispatcherToServer(srv, dispatcher);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        CommandSourceStack admin = makeSource(level, srv, true);
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);

        // 1. ParameterizedChainBlueprint direct-leaf (`LEAF_SAFE`) execution with ZERO ExecutionContext queueing!
        var sayTpl = StringTemplateParser.parse("say $(n)");
        var sayExp = com.mcfjit.frontend.packrat.macro.TemplateEditBuilder.expandInitial(sayTpl, Map.of("n", "14"));
        assertNotNull(sayExp);
        var sayInput = new com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput<>(
                sayExp.expandedText(), admin, unpacker.permissionCacheKey(admin), engine.maxRedirectDepth());
        var sayMemo = new com.mcfjit.frontend.packrat.core.MemoTable(sayInput.rawLength(), 0, 128);
        var sayPstate = new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(sayInput, sayMemo, 0, 0, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(sayPstate));
        var saySpine = com.mcfjit.frontend.packrat.jit.SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), sayPstate.trace(), sayMemo, sayExp);
        assertNotNull(saySpine);
        var sayExtracted = com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.extract(
                saySpine, sayTpl, sayExp, unpacker, admin);
        assertNotNull(sayExtracted);
        ParameterizedChainBlueprint<CommandSourceStack> bp =
                ParameterizedChainBlueprint.tryCreate(sayExtracted.stages());
        assertNotNull(bp);
        assertTrue(bp.isSingleExecuteStage(), "Single-stage `say $(n)` blueprint MUST report isSingleExecuteStage()");
        assertNotNull(bp.singleStageCommand());

        // Pre-link via linkConstPoolEntry (both raw blueprint and VanillaCommandPayload wrapper)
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
        state.baseSource = admin;
        state.remainingQuota = 1000;
        state.matX = 1.0;
        state.matY = 64.0;
        state.matZ = -2.0;
        state.matYaw = 90.0f;
        state.matPitch = 15.0f;
        state.executionContext = null; // NO ExecutionContext mounted at all!

        long fastBefore = mgr.macroTemplateFastDispatches();
        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, level, linkedRaw, false, new Object[]{14}, List.of("__hole_0"));
        assertTrue(state.lastSuccess);
        assertEquals(42, state.lastResult, "Direct-leaf blueprint MUST return exact Vanilla result (14 * 3 = 42)");
        assertEquals(1, leafCalls.get());
        assertEquals(14, leafLastArg.get());
        assertEquals(fastBefore + 1, mgr.macroTemplateFastDispatches());
        assertEquals(999, state.remainingQuota);

        // Also verify with a mounted ExecutionContext that ZERO entries are queued onto EC!
        //? if >=1.21.2 {
        ExecutionContext<CommandSourceStack> mountedEc = new ExecutionContext<>(100, 100, Profiler.get());
        //? } else {
        //ExecutionContext<CommandSourceStack> mountedEc = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
        //? }
        state.executionContext = mountedEc;
        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, level, bp, false, new Object[]{7}, List.of("__hole_0"));
        assertTrue(state.lastSuccess);
        assertEquals(21, state.lastResult, "Unlinked raw blueprint MUST also direct-leaf execute cleanly");
        assertEquals(2, leafCalls.get());
        assertEquals(fastBefore + 2, mgr.macroTemplateFastDispatches());

        // CommandSyntaxException from direct-leaf sets lastSuccess=false, lastResult=0 cleanly
        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, level, linkedPayload, false, new Object[]{-5}, List.of("__hole_0"));
        assertFalse(state.lastSuccess);
        assertEquals(0, state.lastResult);

        // 2. Tier4FusedMacroLine native per-line execution updates JitExecState.lastSuccess & lastResult!
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                mgr.snapshotObjectiveKinds(), null, null);
        Tier4FusedMacroLine<CommandSourceStack> addLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("scoreboard players add #p1 pts $(val)"),
                List.of("val"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 1; i <= 2; i++) {
            assertTrue(addLine.evaluateAndLearnFallback(admin, new Object[]{i}, Map.of("val", i)).succeeded());
        }
        assertEquals(1, addLine.stats().compiledZeroStringifyShapes());

        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p1"), ptsObj).set(10);
        state.lastSuccess = false;
        state.lastResult = -777;
        assertTrue(addLine.tryExecuteFused(admin, new Object[]{32}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(42, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#p1"), ptsObj).value());
        assertTrue(state.lastSuccess, "Tier4FusedMacroLine native execution MUST write lastSuccess=true back to JitExecState");
        assertEquals(42, state.lastResult, "Tier4FusedMacroLine native execution MUST write lastResult=42 back to JitExecState");

        // Native `execute if score #p1 pts matches 42 run scoreboard players set #out pts $(v)` per-line writeback!
        Tier4FusedMacroLine<CommandSourceStack> condLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("execute if score #p1 pts matches 42 run scoreboard players set #out pts $(v)"),
                List.of("v"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 1; i <= 2; i++) {
            assertTrue(condLine.evaluateAndLearnFallback(admin, new Object[]{i}, Map.of("v", i)).succeeded());
        }
        assertEquals(1, condLine.stats().compiledZeroStringifyShapes());

        // Match (#p1 == 42): sets #out = 77 and writes (true, 77) back to JitExecState!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p1"), ptsObj).set(42);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#out"), ptsObj).set(0);
        state.lastSuccess = false;
        state.lastResult = -1;
        assertTrue(condLine.tryExecuteFused(admin, new Object[]{77}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(77, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#out"), ptsObj).value());
        assertTrue(state.lastSuccess, "Matching native `execute if score ... run` MUST write lastSuccess=true");
        assertEquals(77, state.lastResult, "Matching native `execute if score ... run` MUST write lastResult=77");

        // Mismatch (#p1 == 999): skips `set #out` and writes (false, 0) back to JitExecState!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#p1"), ptsObj).set(999);
        state.lastSuccess = true;
        state.lastResult = 555;
        assertTrue(condLine.tryExecuteFused(admin, new Object[]{88}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(77, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#out"), ptsObj).value(),
                "Mismatched condition MUST NOT overwrite #out");
        assertFalse(state.lastSuccess, "Non-matching native `execute if score ... run` MUST write lastSuccess=false");
        assertEquals(0, state.lastResult, "Non-matching native `execute if score ... run` MUST write lastResult=0");
    }

    @Test
    void phase2Domain1AbiContractBindingsDynamicScoreboardCseAndDynamicFunctions() throws Exception {
        // 1. Reflection ABI verification covering ALL 17 new Phase 2 OpRegistry ops!
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        MinecraftServer srv = newStubServer();
        CommandDispatcher<CommandSourceStack> dispatcher = buildRealMcDispatcher(
                new CustomModArg(), new AtomicReference<>(), new AtomicInteger());
        // Extend dispatcher with scoreboard get/reset/enable/operation, execute if score, function, and range/dim bindings
        dispatcher.register(Commands.literal("scoreboard")
                .then(Commands.literal("players")
                        .then(Commands.literal("get")
                                .then(Commands.argument("target", ScoreHolderArgument.scoreHolder())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .executes(c -> 1))))
                        .then(Commands.literal("reset")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .executes(c -> 1)
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .executes(c -> 1))))
                        .then(Commands.literal("enable")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .executes(c -> 1))))
                        .then(Commands.literal("operation")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("targetObjective", ObjectiveArgument.objective())
                                                .then(Commands.argument("operation", OperationArgument.operation())
                                                        .then(Commands.argument("source", ScoreHolderArgument.scoreHolders())
                                                                .then(Commands.argument("sourceObjective", ObjectiveArgument.objective())
                                                                        .executes(c -> 1)))))))));
        var execRoot = dispatcher.register(Commands.literal("execute"));
        dispatcher.register(Commands.literal("execute")
                .then(Commands.literal("run").redirect(dispatcher.getRoot()))
                .then(Commands.literal("if")
                        .then(Commands.literal("score")
                                .then(Commands.argument("target", ScoreHolderArgument.scoreHolder())
                                        .then(Commands.argument("targetObjective", ObjectiveArgument.objective())
                                                .then(Commands.literal("matches")
                                                        .then(Commands.argument("range", RangeArgument.intRange())
                                                                .fork(execRoot, ctx -> List.of(ctx.getSource()))
                                                                .executes(ctx -> 1))))))));
        dispatcher.register(Commands.literal("function")
                .then(Commands.argument("name", FunctionArgument.functions())
                        .executes(c -> 1)
                        .then(Commands.argument("arguments", CompoundTagArgument.compoundTag())
                                .executes(c -> 1))));
        dispatcher.register(Commands.literal("p2bind")
                .then(Commands.literal("frange").then(Commands.argument("r", RangeArgument.floatRange()).executes(c -> 1)))
                .then(Commands.literal("dim").then(Commands.argument("d", DimensionArgument.dimension()).executes(c -> 1)))
                .then(Commands.literal("fn").then(Commands.argument("f", FunctionArgument.functions()).executes(c -> 1))));
        attachDispatcherToServer(srv, dispatcher);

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

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        // Register target plain & macro functions for dynamic & static `$function` dispatch tests!
        var dynCalleeId = McIds.tryParse("p2:dyn_callee");
        var staticCalleeId = McIds.tryParse("p2:static_callee");
        List<String> dynCalleeSrc = List.of("scoreboard players add #fn_hits out 10");
        List<String> staticCalleeSrc = List.of("$scoreboard players set #x_got out $(x)", "$scoreboard players set #y_got out $(y)");
        FunctionSourceCapture.record(dynCalleeId, dynCalleeSrc);
        FunctionSourceCapture.record(staticCalleeId, staticCalleeSrc);
        CommandSourceStack admin = makeSource(level, srv, true);
        CommandFunction<CommandSourceStack> dynCalleeFn = CommandFunction.fromLines(
                dynCalleeId, dispatcher, admin, dynCalleeSrc);
        CommandFunction<CommandSourceStack> staticCalleeFn = CommandFunction.fromLines(
                staticCalleeId, dispatcher, admin, staticCalleeSrc);
        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions",
                Map.of(dynCalleeId, dynCalleeFn, staticCalleeId, staticCalleeFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        // Provide a working ServerFunctionManager.getGameLoopSender() so ServerJitManager.onReload gets a real compileSource for MacroFunction lifting!
        net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
            @Override public CommandSourceStack getGameLoopSender() { return admin; }
        };
        setField(srv, MinecraftServer.class, "functionManager", stubFnMgr);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        mgr.onReload(fakeLib);

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                mgr.snapshotObjectiveKinds(), null, null);

        // 2. Verify McPackratArgumentBindings for RangeArgument.Floats, DimensionArgument, FunctionArgument
        for (String[] pair : new String[][]{
                {"p2bind frange 0.5..$(hi)", "hi", "10.25"},
                {"p2bind frange $(lo)..2.5", "lo", "-1.5"},
                {"p2bind dim minecraft:$(d)", "d", "the_nether"},
                {"p2bind fn p2:$(f)", "f", "dyn_callee"}
        }) {
            var line = engine.compileLine(pair[0]);
            var eval = line.instantiate(admin, Map.of(pair[1], pair[2]));
            assertTrue(eval.succeeded(), "Packrat binding MUST succeed for: " + pair[0]);
            var vanilla = dispatcher.parse(eval.expandedText(), admin);
            assertFalse(vanilla.getReader().canRead());
            assertTrue(vanilla.getExceptions().isEmpty());
        }
        // Invalid float range (min > max) & invalid resource ID rejected identically to Vanilla
        assertFalse(engine.compileLine("p2bind frange 10.5..$(hi)").instantiate(admin, Map.of("hi", "2.0")).succeeded());
        assertFalse(engine.compileLine("p2bind dim minecraft:$(d)").instantiate(admin, Map.of("d", "BadUpper")).succeeded());

        // 3. Multi-line dynamic objective scoreboard Tier-4 execution + missing/read-only parity + CSE!
        String l1 = "scoreboard players set #hero $(obj) $(v)";
        String l2 = "scoreboard players add #hero $(obj) 5";
        String l3 = "execute if score #hero $(obj) matches $(lo)..100 run scoreboard players set #matched out 1";
        Tier4FusedMacroFunction<CommandSourceStack> dynScoreFn = new Tier4FusedMacroFunction<>(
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
            assertTrue(dynScoreFn.observeAndLearnFromRawArgs(admin, new Object[]{"dyn_a", 10, 5}));
        }
        assertEquals(1, dynScoreFn.stats().compiledZeroStringifyShapes(),
                "Multi-line dynamic scoreboard + partial ScoreRange MUST compile as Tier-4 Mode-1 shape!");

        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 5000;

        // Execute against dyn_a: set 20 + add 5 = 25, matches 10..100 -> #matched = 1
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#matched"), staticOut).set(0);
        assertTrue(dynScoreFn.tryExecuteFused(admin, new Object[]{"dyn_a", 20, 10}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(25, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hero"), dynA).value());
        assertEquals(1, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#matched"), staticOut).value());

        // Execute against dyn_b (different objective, SAME compiled shape!): set 50 + add 5 = 55, lo=60 -> no match!
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#matched"), staticOut).set(0);
        assertTrue(dynScoreFn.tryExecuteFused(admin, new Object[]{"dyn_b", 50, 60}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(55, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hero"), dynB).value());
        assertEquals(0, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#matched"), staticOut).value());

        // Missing objective & read-only objective fail closed with Vanilla parity!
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
        assertFalse(state.lastSuccess, "Read-only objective MUST reject SET");
        assertEquals(0, state.lastResult);

        // Enable trigger + reset single + operation (+= & div-by-zero)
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

        // 4. Dynamic `$function p2:$(fn)` (fn.resolve + fn.invoke_resolved) AND static `$function p2:static_callee {x: $(x), y: 42}`!
        mgr.runtime().compileNow(ResourceId.of("p2", "dyn_callee"), false);
        mgr.runtime().compileNow(ResourceId.of("p2", "static_callee"), true);
        Tier4FusedMacroLine<CommandSourceStack> dynFnLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("function p2:$(fn)"),
                List.of("fn"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 0; i < 2; i++) {
            assertTrue(dynFnLine.evaluateAndLearnFallback(admin, new Object[]{"dyn_callee"}, Map.of("fn", "dyn_callee")).succeeded());
        }
        assertEquals(1, dynFnLine.stats().compiledZeroStringifyShapes(),
                "Dynamic `$function p2:$(fn)` MUST compile natively in Mode-1!");
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#fn_hits"), staticOut).set(0);
        assertTrue(dynFnLine.tryExecuteFused(admin, new Object[]{"dyn_callee"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#fn_hits"), staticOut).value(),
                "Dynamic `$function p2:$(fn)` MUST execute resolved callee natively!");

        // Missing dynamic function fails closed with Vanilla parity
        state.lastSuccess = true;
        state.lastResult = 99;
        assertTrue(dynFnLine.tryExecuteFused(admin, new Object[]{"no_such_fn"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertFalse(state.lastSuccess, "Missing dynamic function MUST set lastSuccess=false");
        assertEquals(0, state.lastResult, "Missing dynamic function MUST set lastResult=0");

        Tier4FusedMacroLine<CommandSourceStack> staticMacroCallLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("function p2:static_callee {x: $(x), y: 42}"),
                List.of("x"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 0; i < 2; i++) {
            assertTrue(staticMacroCallLine.evaluateAndLearnFallback(admin, new Object[]{7}, Map.of("x", 7)).succeeded());
        }
        assertEquals(1, staticMacroCallLine.stats().compiledZeroStringifyShapes(),
                "Static `$function p2:static_callee {x: $(x), y: 42}` MUST compile natively in Mode-1!");
        // Warm up p2:static_callee's internal Tier-4 MACRO_TEMPLATE_LINE (PRODUCTION promotion threshold), then run natively!
        assertEquals(com.mcfjit.runtime.TieredCallSiteRuntime.Tier.TIER_1_COMPILED,
                mgr.runtime().tierOf(ResourceId.of("p2", "static_callee"), true),
                "p2:static_callee MUST compile at Tier-1");
        for (int w = 0; w < PackratEngineConfig.PRODUCTION.promotionThreshold(); w++) {
            assertTrue(staticMacroCallLine.tryExecuteFused(admin, new Object[]{w + 1}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        }
        assertTrue(mgr.awaitPendingAsyncTier4(5_000L), "Async Tier-4 promotion of p2:static_callee must complete");
        assertTrue(staticMacroCallLine.tryExecuteFused(admin, new Object[]{123}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(123, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x_got"), staticOut).value());
        assertEquals(42, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#y_got"), staticOut).value());
    }

    private static final class Phase3CommandStorage extends CommandStorage {
        Map<net.minecraft.resources.Identifier, CompoundTag> map;

        Phase3CommandStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            CompoundTag found = map.get(id);
            return found != null ? found : new CompoundTag();
        }

        @Override
        public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
    }

    @Test
    void phase3Domain2NbtMicroOpsPathSplicingAndSnbtCompletion() throws Exception {
        // 1. Reflection ABI verification covering ALL 15 new Phase 3 NBT micro-ops!
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        MinecraftServer srv = newStubServer();
        setField(srv, MinecraftServer.class, "levels", Map.of());
        Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
        storage.map = new HashMap<>();
        setField(srv, MinecraftServer.class, "commandStorage", storage);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective outObj = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }

        CommandDispatcher<CommandSourceStack> dispatcher = buildRealMcDispatcher(
                new CustomModArg(), new AtomicReference<>(), new AtomicInteger());
        // Register `data get/modify storage`, `execute store result score`, `execute if data storage`, and `p3path`
        dispatcher.register(Commands.literal("data")
                .then(Commands.literal("get")
                        .then(Commands.literal("storage")
                                .then(Commands.argument("source", net.minecraft.commands.arguments.IdentifierArgument.id())
                                        .executes(c -> 1)
                                        .then(Commands.argument("path", NbtPathArgument.nbtPath())
                                                .executes(c -> 1)
                                                .then(Commands.argument("scale", DoubleArgumentType.doubleArg())
                                                        .executes(c -> 1))))))
                .then(Commands.literal("modify")
                        .then(Commands.literal("storage")
                                .then(Commands.argument("target", net.minecraft.commands.arguments.IdentifierArgument.id())
                                        .then(Commands.argument("targetPath", NbtPathArgument.nbtPath())
                                                .then(Commands.literal("set")
                                                        .then(Commands.literal("value")
                                                                .then(Commands.argument("value", NbtTagArgument.nbtTag())
                                                                        .executes(c -> 1)))))))));
        var execRoot = dispatcher.register(Commands.literal("execute"));
        dispatcher.register(Commands.literal("execute")
                .then(Commands.literal("run").redirect(dispatcher.getRoot()))
                .then(Commands.literal("store")
                        .then(Commands.literal("result")
                                .then(Commands.literal("score")
                                        .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                                .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                        .redirect(execRoot))))))
                .then(Commands.literal("if")
                        .then(Commands.literal("data")
                                .then(Commands.literal("storage")
                                        .then(Commands.argument("source", net.minecraft.commands.arguments.IdentifierArgument.id())
                                                .then(Commands.argument("path", NbtPathArgument.nbtPath())
                                                        .fork(execRoot, ctx -> List.of(ctx.getSource()))
                                                        .executes(ctx -> 1)))))));
        dispatcher.register(Commands.literal("p3path")
                .then(Commands.argument("p", NbtPathArgument.nbtPath()).executes(c -> 1)));
        attachDispatcherToServer(srv, dispatcher);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        CommandSourceStack admin = makeSource(level, srv, true);
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                mgr.snapshotObjectiveKinds(), null, null);

        // 2. Verify NbtPathArgument Packrat binding matches Vanilla NbtPathArgument.nbtPath().parse(...) across complex paths!
        CompoundTag probeRoot = NbtRuntimeOps.parseCompoundTag(
                "{r:1, a:{f:2, x:99}, items:[{k:\"v\", v:10}, {k:\"w\", v:20}], \"a.b\":7}");
        for (String pathStr : List.of("a.x", "\"a.b\"", "items[0].v", "items[-1].v", "items[]", "{r:1}.a{f:2}.x", "items[{k:\"v\"}].v")) {
            var eval = engine.compileLine("p3path " + pathStr).instantiate(admin, Map.of());
            assertTrue(eval.succeeded(), "Packrat NbtPath binding MUST succeed for: " + pathStr);
            NbtPathArgument.NbtPath packratPath = eval.chain().getTopContext().getArgument("p", NbtPathArgument.NbtPath.class);
            NbtPathArgument.NbtPath vanillaPath = NbtPathArgument.nbtPath().parse(new StringReader(pathStr));
            assertEquals(vanillaPath.asString(), packratPath.asString(), "Exact asString() parity for " + pathStr);
            assertEquals(vanillaPath.get(probeRoot), packratPath.get(probeRoot), "Exact get(root) parity for " + pathStr);
        }

        // Seed live CommandStorage `ns:db`
        var dbMcId = McIds.fromNamespaceAndPath("ns", "db");
        storage.set(dbMcId, NbtRuntimeOps.parseCompoundTag(
                "{players:{alice:{hp:120,mp:45,atk:18,stats:{hp:100,rank:7}},bob:{hp:80,mp:90,atk:30,stats:{hp:50,rank:2}}},"
                        + "items:[{id:\"sword\",dmg:12},{id:\"bow\",dmg:9}],arr:[10,20,30]}"));

        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 5000;

        // 3. 3-line dynamic NBT prefix reads (`players.$(uuid).hp/.mp/.atk`) in Tier-4 Mode-1 whole-function HiddenClass!
        String r1 = "execute store result score #hp out run data get storage ns:db players.$(uuid).hp";
        String r2 = "execute store result score #mp out run data get storage ns:db players.$(uuid).mp";
        String r3 = "execute store result score #atk out run data get storage ns:db players.$(uuid).atk";
        Tier4FusedMacroFunction<CommandSourceStack> prefixReadFn = new Tier4FusedMacroFunction<>(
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
            assertTrue(prefixReadFn.observeAndLearnFromRawArgs(admin, new Object[]{"alice"}));
        }
        assertEquals(1, prefixReadFn.stats().compiledZeroStringifyShapes(),
                "3-line dynamic NBT prefix reads MUST compile in Tier-4 Mode-1 unboxed!");

        assertTrue(prefixReadFn.tryExecuteFused(admin, new Object[]{"alice"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(120, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hp"), outObj).value());
        assertEquals(45, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#mp"), outObj).value());
        assertEquals(18, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#atk"), outObj).value());

        // Same compiled shape works cleanly for bob without recompiling!
        assertTrue(prefixReadFn.tryExecuteFused(admin, new Object[]{"bob"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(80, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#hp"), outObj).value());
        assertEquals(90, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#mp"), outObj).value());
        assertEquals(30, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#atk"), outObj).value());

        // 4. Complex `{filter}` dynamic paths fall back cleanly to Blueprint (no private NbtPathSplicer reflection!)
        Tier4FusedMacroLine<CommandSourceStack> filterObjLine = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse("execute store result score #rank out run data get storage ns:db players.$(uuid).stats{hp:100}.rank"),
                List.of("uuid"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 0; i < 2; i++) {
            assertTrue(filterObjLine.evaluateAndLearnFallback(admin, new Object[]{"alice"}, Map.of("uuid", "alice")).succeeded());
        }
        assertEquals(1, filterObjLine.stats().compiledZeroStringifyShapes(),
                "Complex `{filter}` dynamic path MUST still compile via Mode-1 Blueprint without private reflection!");

        // 5. Static-key SNBT (`MacroTemplateCompound` + `MacroTemplateList` + quoted-string interpolation)
        Tier4FusedMacroLine<CommandSourceStack> snbtLine = new Tier4FusedMacroLine<>(
                engine,
                StringTemplateParser.parse(
                        "data modify storage ns:db out set value {staticKey: 2, vals: [$(a), 2], msg: \"hello $(name)!\"}"),
                List.of("a", "name"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 0; i < 2; i++) {
            assertTrue(snbtLine.evaluateAndLearnFallback(
                    admin,
                    new Object[]{10, "Alice"},
                    Map.of("a", 10, "name", "Alice")).succeeded());
        }
        assertEquals(1, snbtLine.stats().compiledZeroStringifyShapes(),
                "Static-key compound + list + quoted-string interpolation MUST compile in Tier-4 Mode-1!");
        assertTrue(snbtLine.tryExecuteFused(
                admin, new Object[]{42, "Steve"},
                state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertTrue(state.lastSuccess);

        CompoundTag outTag = (CompoundTag) storage.get(dbMcId).get("out");
        assertNotNull(outTag);
        assertEquals(2, NbtRuntimeOps.compoundIntOrZero(outTag, "staticKey"));
        assertInstanceOf(ListTag.class, outTag.get("vals"));
        ListTag valsList = (ListTag) outTag.get("vals");
        assertEquals(2, valsList.size());
        assertEquals(IntTag.valueOf(42), valsList.get(0));
        assertEquals(IntTag.valueOf(2), valsList.get(1));
        assertInstanceOf(StringTag.class, outTag.get("msg"));
        assertEquals("hello Steve!", NbtRuntimeOps.tagString((StringTag) outTag.get("msg")));

        // 6. SNBT version dialect soundness (R3-P0-4 & R3-P1-2):
        //? if >=1.21.5 {
        var hexEval = engine.compileLine("probe nbt 0xFF").instantiate(admin, Map.of());
        assertTrue(hexEval.succeeded(), "MC >=1.21.5 SNBT `0xFF` MUST fall back cleanly to Vanilla SnbtGrammar!");
        Tag hexTag = hexEval.chain().getTopContext().getArgument("v", Tag.class);
        assertEquals(IntTag.valueOf(255), hexTag,
                "MC >=1.21.5 SNBT `0xFF` MUST parse as IntTag(255), NEVER StringTag(\"0xFF\")!");
        //? } else {
        //com.mcfjit.ir.model.NbtValue.NbtList hetero = new com.mcfjit.ir.model.NbtValue.NbtList(List.of(
        //        new com.mcfjit.ir.model.NbtValue.NbtInt(1),
        //        new com.mcfjit.ir.model.NbtValue.NbtString("a")));
        //assertNull(NbtRuntimeOps.irNbtToMcTag(hetero),
        //        "MC <1.21.5 heterogeneous NbtList [1, \"a\"] MUST return null safely instead of throwing!");
        //? }
    }

    private static final class UuidSafeStubServerLevel extends FabricAuditFixesRegressionTest.UnloadedGuardServerLevel {
        List<net.minecraft.world.entity.Entity> stubEntities = List.of();

        @Override
        public net.minecraft.world.entity.Entity getEntity(java.util.UUID uuid) {
            return null;
        }

        @Override
        public Iterable<net.minecraft.world.entity.Entity> getAllEntities() {
            return stubEntities != null ? stubEntities : List.of();
        }
    }

    @Test
    void consolidationHardeningAndRealPackFixesEndToEnd() throws Exception {
        // 1. Reflection ABI verification covering the slimmed, hardened OpRegistry!
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        MinecraftServer srv = newStubServer();
        setField(srv, MinecraftServer.class, "levels", Map.of());
        Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
        storage.map = new HashMap<>();
        setField(srv, MinecraftServer.class, "commandStorage", storage);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective outObj = sb.addObjective("out", ObjectiveCriteria.DUMMY, Component.literal("out"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective roObj = sb.addObjective("ro_hp", ObjectiveCriteria.HEALTH, Component.literal("ro_hp"),
                ObjectiveCriteria.RenderType.HEARTS, false, null);
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }

        AtomicInteger privCmdCalls = new AtomicInteger();
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(Commands.literal("scoreboard")
                .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                .then(Commands.literal("players")
                        .then(Commands.literal("set")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            Objective obj = sb.getObjective(ctx.getArgument("objective", String.class));
                                                            if (obj != null) {
                                                                for (ScoreHolder h : ScoreHolderArgument.getNamesWithDefaultWildcard(ctx, "targets")) {
                                                                    sb.getOrCreatePlayerScore(h, obj).set(val);
                                                                }
                                                            }
                                                            return val;
                                                        })))))
                        .then(Commands.literal("add")
                                .then(Commands.argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(Commands.argument("objective", ObjectiveArgument.objective())
                                                .then(Commands.argument("score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> {
                                                            int val = IntegerArgumentType.getInteger(ctx, "score");
                                                            Objective obj = sb.getObjective(ctx.getArgument("objective", String.class));
                                                            if (obj != null) {
                                                                for (ScoreHolder h : ScoreHolderArgument.getNamesWithDefaultWildcard(ctx, "targets")) {
                                                                    sb.getOrCreatePlayerScore(h, obj).add(val);
                                                                }
                                                            }
                                                            return val;
                                                        })))))));
        dispatcher.register(Commands.literal("function")
                .then(Commands.argument("name", FunctionArgument.functions())
                        .executes(c -> 1)
                        .then(Commands.argument("arguments", CompoundTagArgument.compoundTag())
                                .executes(c -> 1))
                        .then(Commands.literal("with")
                                .then(Commands.literal("storage")
                                        .then(Commands.argument("source", net.minecraft.commands.arguments.IdentifierArgument.id())
                                                .executes(c -> 1)
                                                .then(Commands.argument("path", NbtPathArgument.nbtPath())
                                                        .executes(c -> 1)))))));
        dispatcher.register(Commands.literal("tp")
                .then(Commands.argument("targets", EntityArgument.entities())
                        .then(Commands.argument("location", Vec3Argument.vec3()).executes(c -> 1))));
        dispatcher.register(Commands.literal("priv_cmd")
                .requires(PackratTier4FabricIntegrationTest::hasPerm2)
                .then(Commands.argument("n", IntegerArgumentType.integer())
                        .executes(c -> {
                            privCmdCalls.incrementAndGet();
                            return IntegerArgumentType.getInteger(c, "n");
                        })));
        attachDispatcherToServer(srv, dispatcher);

        CommandSourceStack admin = makeSource(level, srv, true);
        CommandSourceStack guest = makeSource(level, srv, false);

        // Register macro callee `h:callee` + caller `h:caller` using `$function h:$(fn) with storage h:args p` (B1+B3+B4)
        var calleeId = McIds.tryParse("h:callee");
        List<String> calleeSrc = List.of(
                "$scoreboard players add #sum out $(v)",
                "$scoreboard players set #last out $(v)"
        );
        FunctionSourceCapture.record(calleeId, calleeSrc);
        CommandFunction<CommandSourceStack> calleeFn = CommandFunction.fromLines(
                calleeId, dispatcher, admin, calleeSrc);
        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(calleeId, calleeFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
            @Override public CommandSourceStack getGameLoopSender() { return admin; }
        };
        setField(srv, MinecraftServer.class, "functionManager", stubFnMgr);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        mgr.onReload(fakeLib);
        mgr.runtime().compileNow(ResourceId.of("h", "callee"), true);

        // Seed storage `h:args` -> `{p: {v: 11}}`
        var argsId = McIds.fromNamespaceAndPath("h", "args");
        CompoundTag argsRoot = new CompoundTag();
        CompoundTag pTag = new CompoundTag();
        pTag.putInt("v", 11);
        argsRoot.put("p", pTag);
        storage.set(argsId, argsRoot);

        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                mgr.snapshotObjectiveKinds(), null, null);

        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 10_000;

        // --- B1 + B3 + B4: `$function h:$(fn) with storage h:args p` -> JIT->JIT whole-function Tier-4! ---
        // During warmup, ZERO throwaway per-line Tier4FusedMacroLine entries may be created for h:callee!
        Tier4FusedMacroLine<CommandSourceStack> withStorageLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("function h:$(fn) with storage h:args p"),
                List.of("fn"), liftOpts, mgr.tier4FusedCompiler());
        for (int w = 0; w < 2; w++) {
            assertTrue(withStorageLine.evaluateAndLearnFallback(admin, new Object[]{"callee"}, Map.of("fn", "callee")).succeeded());
        }
        assertEquals(1, withStorageLine.stats().compiledZeroStringifyShapes(),
                "B1: `$function h:$(fn) with storage h:args p` MUST compile natively in Mode-1!");

        mgr.caches().packratTier4Lines.clear();
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#sum"), outObj).set(0);
        int warmupCalls = PackratEngineConfig.PRODUCTION.promotionThreshold() + 3;
        for (int i = 0; i < warmupCalls; i++) {
            assertTrue(withStorageLine.tryExecuteFused(admin, new Object[]{"callee"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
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
        Tier4FusedMacroLine<CommandSourceStack> uuidTpLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("tp $(bone) ~ ~1 ~"),
                List.of("bone"), liftOpts, mgr.tier4FusedCompiler());
        for (int w = 0; w < 2; w++) {
            assertTrue(uuidTpLine.evaluateAndLearnFallback(admin, new Object[]{uuid1}, Map.of("bone", uuid1)).succeeded());
        }
        assertEquals(1, uuidTpLine.stats().compiledZeroStringifyShapes());
        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        assertTrue(uuidTpLine.tryExecuteFused(admin, new Object[]{uuid1}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertTrue(uuidTpLine.tryExecuteFused(admin, new Object[]{uuid2}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "B2: Live MC EntityArgument UUID direct unbox MUST incur ZERO LocalHoleCache misses!");

        // --- C5: executeLinkedBlueprintAction enforces function-permission-level ---
        Tier4FusedMacroLine<CommandSourceStack> privLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse("priv_cmd $(n)"),
                List.of("n"), liftOpts, mgr.tier4FusedCompiler());
        for (int w = 0; w < 2; w++) {
            assertTrue(privLine.evaluateAndLearnFallback(admin, new Object[]{7}, Map.of("n", 7)).succeeded());
        }
        // Admin succeeds
        privCmdCalls.set(0);
        state.baseSource = admin;
        assertTrue(privLine.tryExecuteFused(admin, new Object[]{9}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, privCmdCalls.get());
        // Guest source MUST NOT match admin-permission Tier-4 shape!
        assertFalse(privLine.tryExecuteFused(guest, new Object[]{9}, state, level, null, 0, 64, 0, 0f, 0f, 0),
                "Guest source MUST NOT match admin-permission Tier-4 shape!");
        // Direct linked Blueprint invocation with restricted guest baseSource MUST fail permission check!
        var privTpl = StringTemplateParser.parse("priv_cmd $(n)");
        var privExp = com.mcfjit.frontend.packrat.macro.TemplateEditBuilder.expandInitial(privTpl, Map.of("n", "9"));
        assertNotNull(privExp);
        var privIn = new com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput<>(
                privExp.expandedText(), admin, unpacker.permissionCacheKey(admin), engine.maxRedirectDepth());
        var privMemo = new com.mcfjit.frontend.packrat.core.MemoTable(privIn.rawLength(), 0, 128);
        var privPst = new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(privIn, privMemo, 0, 0, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(privPst));
        var privSpine = com.mcfjit.frontend.packrat.jit.SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), privPst.trace(), privMemo, privExp);
        var privExtracted = com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.extract(
                privSpine, privTpl, privExp, unpacker, admin);
        ParameterizedChainBlueprint<CommandSourceStack> privBp =
                ParameterizedChainBlueprint.tryCreate(privExtracted.stages());
        assertNotNull(privBp);
        Object linkedPrivBp = CommandDispatchRuntimeOps.linkConstPoolEntry(privBp);
        JitExecState guestState = new JitExecState();
        guestState.runtimeHost = mgr;
        guestState.baseSource = guest;
        guestState.remainingQuota = 1000;
        CommandDispatchRuntimeOps.invokeTemplateAction(
                guestState, level, linkedPrivBp, false, new Object[]{9}, List.of("n"));
        assertFalse(guestState.lastSuccess, "C5: executeLinkedBlueprintAction MUST enforce permission check for guest!");
        assertEquals(1, privCmdCalls.get(), "C5: Privileged Blueprint command MUST NOT execute for guest!");

        // --- C6: ScoreRuntimeOps single-holder multi/wildcard rejection (even with 1 entity!) & SWAP with read-only sourceObjective ---
        net.minecraft.world.entity.Entity singleMarker = alloc(net.minecraft.world.entity.Marker.class);
        java.util.UUID mUuid = new java.util.UUID(0L, 4242L);
        setField(singleMarker, net.minecraft.world.entity.Entity.class, "id", 4242);
        setField(singleMarker, net.minecraft.world.entity.Entity.class, "uuid", mUuid);
        setField(singleMarker, net.minecraft.world.entity.Entity.class, "stringUUID", mUuid.toString());
        setField(singleMarker, net.minecraft.world.entity.Entity.class, "type", net.minecraft.world.entity.EntityType.MARKER);
        setField(singleMarker, net.minecraft.world.entity.Entity.class, "level", level);
        setField(singleMarker, net.minecraft.world.entity.Entity.class, "position", new Vec3(0.0, 64.0, 0.0));
        ((UuidSafeStubServerLevel) level).stubEntities = List.of(singleMarker);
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
        // SWAP (><) with writable targetObjective (outObj) and read-only sourceObjective (roObj) MUST FAIL matching Vanilla 1.21.x!
        ScoreRuntimeOps.scoreOpDyn(state, level, null, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.parse("#a"), outObj,
                com.mcfjit.ir.model.ScoreArithKind.SWAP.ordinal(),
                com.mcfjit.ir.model.ScoreHolder.parse("#b"), roObj);
        assertFalse(state.lastSuccess, "C6: SWAP (><) MUST reject read-only sourceObjective matching Vanilla 1.21.x!");
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#a"), outObj).value());
        assertEquals(55, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#b"), roObj).value());

        // --- C4: Mc121ArgUnpacker.safeCachedArgValue strict allowlist ---
        CompoundTag mutCmp = new CompoundTag();
        mutCmp.putInt("k", 1);
        Object cachedCmp = unpacker.safeCachedArgValue(mutCmp);
        assertNotSame(mutCmp, cachedCmp, "C4: CompoundTag MUST be defensively copied!");
        assertSame("imm", unpacker.safeCachedArgValue("imm"), "C4: Immutable String returned by identity!");
        assertNull(unpacker.safeCachedArgValue(new ArrayList<>(List.of("mod_mutable"))),
                "C4: Unknown modded mutable object MUST return null so LocalHoleCache skips caching!");
    }

    @Test
    void phase5Tier4TelemetrySnapshotAndStatsSummary() {
        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();

        MinecraftServer srv = newStubServer();
        CustomModArg modArg = new CustomModArg();
        AtomicReference<CompoundTag> lastModTag = new AtomicReference<>();
        AtomicInteger modCalls = new AtomicInteger();
        CommandDispatcher<CommandSourceStack> dispatcher = buildRealMcDispatcher(modArg, lastModTag, modCalls);
        attachDispatcherToServer(srv, dispatcher);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        CommandSourceStack admin = makeSource(level, srv, true);
        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 10_000;

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                Map.of("pts", com.mcfjit.ir.model.ObjectiveKind.DUMMY), null, null);

        // 1. Whole-function Tier-4 function: 1 compiled Mode-1 shape, 2 hits, 1 deopt
        Tier4FusedMacroFunction<CommandSourceStack> wholeFn = new Tier4FusedMacroFunction<>(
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
        BrigadierIncrementalMacroEngine<CommandSourceStack> megaEngine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), megaCfg);
        Tier4FusedMacroFunction<CommandSourceStack> megaFn = new Tier4FusedMacroFunction<>(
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
        Tier4FusedMacroLine<CommandSourceStack> modLine = new Tier4FusedMacroLine<>(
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
    }

    private static final class RealPackPolishStubLevel extends FabricAuditFixesRegressionTest.UnloadedGuardServerLevel {
        List<net.minecraft.world.entity.Entity> stubEntities = List.of();
        boolean loaded = true;
        net.minecraft.world.level.block.state.BlockState blockState =
                net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();

        @Override
        public boolean hasChunk(int chunkX, int chunkZ) {
            return loaded;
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

        @Override
        public Iterable<net.minecraft.world.entity.Entity> getAllEntities() {
            return stubEntities != null ? stubEntities : List.of();
        }
    }

    private static final class DynamicPermStubServer extends DedicatedServer {
        net.minecraft.server.ServerFunctionManager stubFnMgr;
        //? if >=1.21.11 {
        net.minecraft.server.permissions.PermissionSet fnPerms =
                net.minecraft.server.permissions.LevelBasedPermissionSet.GAMEMASTER;
        //? } else {
        //int fnLevel = 2;
        //? }

        DynamicPermStubServer() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public net.minecraft.server.ServerFunctionManager getFunctions() {
            return stubFnMgr;
        }

        //? if >=1.21.11 {
        @Override
        public net.minecraft.server.permissions.PermissionSet getFunctionCompilationPermissions() {
            return fnPerms;
        }
        //? } else {
        //@Override
        //public int getFunctionCompilationLevel() {
        //    return fnLevel;
        //}
        //? }
    }

    private static final class StubFnManagerForPerm extends net.minecraft.server.ServerFunctionManager {
        CommandSourceStack loopSender;

        StubFnManagerForPerm() {
            super(null, null);
        }

        @Override
        public CommandSourceStack getGameLoopSender() {
            return loopSender;
        }
    }

    private static boolean containsOp(com.mcfjit.ir.model.Region region, com.mcfjit.ir.model.OpDesc op) {
        if (region == null) return false;
        for (com.mcfjit.ir.model.IrOp ir : region.ops()) {
            if (ir instanceof com.mcfjit.ir.model.IrOp.Intrinsic intr && intr.desc() == op) {
                return true;
            }
            if (ir instanceof com.mcfjit.ir.model.IrOp.If iff) {
                if (exprContainsOp(iff.cond(), op) || containsOp(iff.thenBody(), op) || containsOp(iff.elseBody(), op)) {
                    return true;
                }
            } else if (ir instanceof com.mcfjit.ir.model.IrOp.ForEachEntity fe) {
                if (containsOp(fe.body(), op)) return true;
            } else if (ir instanceof com.mcfjit.ir.model.IrOp.CaptureResult cr) {
                if (containsOp(cr.body(), op)) return true;
            } else if (ir instanceof com.mcfjit.ir.model.IrOp.Return ret) {
                if (containsOp(ret.runBody(), op)) return true;
            }
        }
        return false;
    }

    private static boolean exprContainsOp(com.mcfjit.ir.model.Expr expr, com.mcfjit.ir.model.OpDesc op) {
        if (expr == null) return false;
        if (expr instanceof com.mcfjit.ir.model.Expr.Query q) {
            if (q.desc() == op) return true;
            for (com.mcfjit.ir.model.Expr a : q.args()) {
                if (exprContainsOp(a, op)) return true;
            }
        } else if (expr instanceof com.mcfjit.ir.model.Expr.Unary u) {
            return exprContainsOp(u.operand(), op);
        } else if (expr instanceof com.mcfjit.ir.model.Expr.Binary b) {
            return exprContainsOp(b.lhs(), op) || exprContainsOp(b.rhs(), op);
        }
        return false;
    }

    private static int countObjectArrayAllocs(byte[] bytecode) {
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

    private static com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine<CommandSourceStack> extractRealLine(
            BrigadierIncrementalMacroEngine<CommandSourceStack> engine,
            Mc121ArgUnpacker unpacker,
            CommandSourceStack src,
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
    void realPackFinalPolishBookshelfStellarityShingekiAndMicrobench() throws Exception {
        MinecraftServer srv = newStubServer();
        Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
        storage.map = new HashMap<>();
        setField(srv, MinecraftServer.class, "commandStorage", storage);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        Objective ajI = sb.addObjective("aj.i", ObjectiveCriteria.DUMMY, Component.literal("aj.i"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective hitObj = sb.addObjective("hits", ObjectiveCriteria.DUMMY, Component.literal("hits"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        setField(srv, MinecraftServer.class, "scoreboard", sb);

        RealPackPolishStubLevel level = alloc(RealPackPolishStubLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        level.loaded = true;
        level.blockState = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        setField(srv, MinecraftServer.class, "levels", Map.of(net.minecraft.world.level.Level.OVERWORLD, level));

        // Real Vanilla Brigadier command tree with BlockPredicateArgument, ExecuteCommand, DataCommands, ScoreboardCommand, FunctionCommand!
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        CommandBuildContext buildCtx = Commands.createValidationContext(
                net.minecraft.data.registries.VanillaRegistries.createLookup());
        //? if >=1.20.5 {
        net.minecraft.server.commands.ScoreboardCommand.register(dispatcher, buildCtx);
        //? } else {
        //net.minecraft.server.commands.ScoreboardCommand.register(dispatcher);
        //? }
        net.minecraft.server.commands.data.DataCommands.register(dispatcher);
        net.minecraft.server.commands.ExecuteCommand.register(dispatcher, buildCtx);
        net.minecraft.server.commands.FunctionCommand.register(dispatcher);
        attachDispatcherToServer(srv, dispatcher);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        CommandSourceStack admin = makeSource(level, srv, true);
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                Map.of("aj.i", com.mcfjit.ir.model.ObjectiveKind.DUMMY,
                        "hits", com.mcfjit.ir.model.ObjectiveKind.DUMMY),
                null, null);

        // Register real Vanilla target functions for Bookshelf, Stellarity frames, and Shingeki locator
        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> fnMap = new HashMap<>();
        var bsCheckId = McIds.fromNamespaceAndPath("bs.raycast", "check/block/any");
        List<String> bsCheckSrc = List.of("scoreboard players add #raycast hits 1");
        FunctionSourceCapture.record(bsCheckId, bsCheckSrc);
        fnMap.put(bsCheckId, CommandFunction.fromLines(bsCheckId, dispatcher, admin, bsCheckSrc));
        for (int f = 0; f < 12; f++) {
            var fid = McIds.fromNamespaceAndPath("stellarity",
                    "util/animated_java/eol/animations/eol_flying/zzz/frames/" + f);
            List<String> fSrc = List.of("scoreboard players set #frame hits " + (100 + f));
            FunctionSourceCapture.record(fid, fSrc);
            fnMap.put(fid, CommandFunction.fromLines(fid, dispatcher, admin, fSrc));
        }
        var locatorCalleeId = McIds.fromNamespaceAndPath("animated_java",
                "attack/root/on_tick/select_locator_consume/as_locator_consume");
        List<String> locCalleeSrc = List.of("scoreboard players add @s hits 1");
        FunctionSourceCapture.record(locatorCalleeId, locCalleeSrc);
        fnMap.put(locatorCalleeId, CommandFunction.fromLines(locatorCalleeId, dispatcher, admin, locCalleeSrc));

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", fnMap);
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
            @Override public CommandSourceStack getGameLoopSender() { return admin; }
        };
        setField(srv, MinecraftServer.class, "functionManager", stubFnMgr);
        mgr.onReload(fakeLib);

        // Seed storage for Bookshelf & Stellarity
        storage.set(McIds.fromNamespaceAndPath("bs", "data"),
                NbtRuntimeOps.parseCompoundTag("{raycast:{step:1}}"));
        storage.set(McIds.fromNamespaceAndPath("animated_java", "temp"),
                NbtRuntimeOps.parseCompoundTag("{entry:{data:{uuids_by_name:{b0:\"x\"}}}}"));

        // --- Fix 2: Complete immutable allowlist in Mc121ArgUnpacker.safeCachedArgValue ---
        BlockPredicateArgument.Result blkPred = BlockPredicateArgument.blockPredicate(buildCtx)
                .parse(new StringReader("minecraft:stone"));
        assertSame(blkPred, unpacker.safeCachedArgValue(blkPred),
                "BlockPredicateArgument.Result MUST be allowlisted in safeCachedArgValue!");
        ItemPredicateArgument.Result itemPred = ItemPredicateArgument.itemPredicate(buildCtx)
                .parse(new StringReader("minecraft:stone"));
        assertSame(itemPred, unpacker.safeCachedArgValue(itemPred),
                "ItemPredicateArgument.Result MUST be allowlisted!");
        ResourceOrTagArgument.Result<?> resOrTag = ResourceOrTagArgument.resourceOrTag(buildCtx,
                net.minecraft.core.registries.Registries.BIOME).parse(new StringReader("minecraft:plains"));
        assertSame(resOrTag, unpacker.safeCachedArgValue(resOrTag),
                "ResourceOrTagArgument.Result MUST be allowlisted!");
        ResourceOrTagKeyArgument.Result<?> resOrTagKey = ResourceOrTagKeyArgument.resourceOrTagKey(
                net.minecraft.core.registries.Registries.BIOME).parse(new StringReader("minecraft:plains"));
        assertSame(resOrTagKey, unpacker.safeCachedArgValue(resOrTagKey),
                "ResourceOrTagKeyArgument.Result MUST be allowlisted!");
        assertSame(net.minecraft.core.particles.ParticleTypes.FLAME,
                unpacker.safeCachedArgValue(net.minecraft.core.particles.ParticleTypes.FLAME),
                "ParticleOptions MUST be allowlisted!");
        //? if >=1.20.5 {
        net.minecraft.world.inventory.SlotRange slotRange = net.minecraft.world.inventory.SlotRanges.nameToIds("weapon.mainhand");
        assertNotNull(slotRange);
        assertSame(slotRange, unpacker.safeCachedArgValue(slotRange), "SlotRange MUST be allowlisted!");
        //? }
        assertSame(ObjectiveCriteria.DUMMY, unpacker.safeCachedArgValue(ObjectiveCriteria.DUMMY),
                "ObjectiveCriteria MUST be allowlisted!");
        assertNull(unpacker.safeCachedArgValue(new ArrayList<>(List.of("mod_mutable"))),
                "Unknown mutable modded types MUST still fail closed (return null)!");

        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 50_000;

        // --- Fix 3 + Fix 2: Bookshelf `bs.raycast:recurse/1/next` (`execute unless block ~ ~ ~ $(ignored_blocks)`) ---
        String bsLine = "execute unless block ~ ~ ~ $(ignored_blocks) run function bs.raycast:check/block/any with storage bs:data raycast";
        var bsExtracted = extractRealLine(engine, unpacker, admin, bsLine, Map.of("ignored_blocks", "minecraft:stone"));
        var bsLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("bs.raycast", "recurse_1_next"), bsExtracted, 1, unpacker, liftOpts);
        assertNotNull(bsLifted);
        assertTrue(bsLifted.fullyNative(), "Bookshelf `execute unless block ~ ~ ~ $(ignored_blocks)` MUST lift 100% natively (0 LinkedBlueprintAction)!");
        assertTrue(containsOp(bsLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.BLOCK_PREDICATE_EVAL),
                "Must emit OpRegistry.BLOCK_PREDICATE_EVAL!");
        assertFalse(containsOp(bsLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.TEMPLATE_ACTION_CMD),
                "Must NOT emit TEMPLATE_ACTION_CMD / LinkedBlueprintAction!");

        Tier4FusedMacroFunction<CommandSourceStack> bsFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("bs.raycast", "recurse_1_next"), engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(bsLine), bsLine, 1)),
                List.of("ignored_blocks"), liftOpts, mgr.tier4FusedCompiler());
        assertTrue(bsFn.observeAndLearnFromRawArgs(admin, new Object[]{"minecraft:stone"}));
        assertTrue(bsFn.observeAndLearnFromRawArgs(admin, new Object[]{"minecraft:stone"}));
        assertEquals(1, bsFn.stats().compiledZeroStringifyShapes());

        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#raycast"), hitObj).set(0);
        // 1) Block is AIR, ignored_blocks is minecraft:stone -> unless matches -> runs check/block/any 10 times!
        level.loaded = true;
        level.blockState = net.minecraft.world.level.block.Blocks.AIR.defaultBlockState();
        for (int i = 0; i < 10; i++) {
            assertTrue(bsFn.tryExecuteFused(admin, new Object[]{"minecraft:stone"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        }
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#raycast"), hitObj).value());
        assertEquals(1L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "BlockPredicateArgument.Result MUST incur exactly 1 LocalHoleCache miss across 10 calls!");
        assertEquals(9L, FusedMacroRuntimeHelper.localHoleCacheHits(),
                "BlockPredicateArgument.Result MUST hit LocalHoleCache 9/10 times!");

        // 2) Block is STONE -> unless fails -> does NOT run callee
        level.blockState = net.minecraft.world.level.block.Blocks.STONE.defaultBlockState();
        assertTrue(bsFn.tryExecuteFused(admin, new Object[]{"minecraft:stone"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#raycast"), hitObj).value(),
                "Matching ignored block MUST suppress `unless block`!");

        // 3) Unloaded chunk tri-state semantics -> `unless block` MUST ALSO skip (not run callee)!
        level.loaded = false;
        assertTrue(bsFn.tryExecuteFused(admin, new Object[]{"minecraft:stone"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#raycast"), hitObj).value(),
                "Unloaded chunk tri-state (-1) MUST fail `unless block` matching Vanilla!");
        level.loaded = true;

        // --- Fix 4a: Stellarity `apply_frame` partial RESOURCE_ID (`...frames/$(frame)`) -> 0 LocalHoleCache misses! ---
        String applyFrameLine = "function stellarity:util/animated_java/eol/animations/eol_flying/zzz/frames/$(frame) with storage animated_java:temp entry.data.uuids_by_name";
        var afExtracted = extractRealLine(engine, unpacker, admin, applyFrameLine, Map.of("frame", 0));
        assertEquals(1, afExtracted.guardPlan().holes().size());
        assertTrue(afExtracted.guardPlan().holes().get(0).usesDirectAffixUnbox(),
                "Partial RESOURCE_PATH `...frames/$(frame)` MUST use zero-alloc direct affix unbox!");
        assertFalse(afExtracted.guardPlan().holes().get(0).needsLocalCacheSlot(),
                "Partial RESOURCE_PATH `...frames/$(frame)` MUST NOT use LocalHoleCache!");
        var afLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("stellarity", "apply_frame"), afExtracted, 1, unpacker, liftOpts);
        assertNotNull(afLifted);
        assertTrue(afLifted.fullyNative(), "`apply_frame` MUST lift 100% natively (0 LinkedBlueprintAction)!");

        Tier4FusedMacroFunction<CommandSourceStack> afFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("stellarity", "apply_frame"), engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(applyFrameLine), applyFrameLine, 1)),
                List.of("frame"), liftOpts, mgr.tier4FusedCompiler());
        assertTrue(afFn.observeAndLearnFromRawArgs(admin, new Object[]{0}));
        assertTrue(afFn.observeAndLearnFromRawArgs(admin, new Object[]{1}));
        assertEquals(1, afFn.stats().compiledZeroStringifyShapes());

        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        for (int f = 0; f < 12; f++) {
            assertTrue(afFn.tryExecuteFused(admin, new Object[]{f}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertEquals(100 + f, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#frame"), hitObj).value());
        }
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "Changing frames 0..11 MUST incur ZERO LocalHoleCache misses!");
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheHits(),
                "Direct affix unbox MUST bypass LocalHoleCache completely!");
        // Injection / invalid resource path chars cleanly deopt!
        assertFalse(afFn.tryExecuteFused(admin, new Object[]{"0 run say pwned"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertFalse(afFn.tryExecuteFused(admin, new Object[]{"UPPER"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertFalse(afFn.tryExecuteFused(admin, new Object[]{"bad:colon"}, state, level, null, 0, 64, 0, 0f, 0f, 0));

        // --- Fix 4b: Shingeki `select_locator_consume` (`as $(uuid) positioned ^$(px) ^$(py) ^$(pz) rotated ~$(ry) ~$(rx)`) ---
        net.minecraft.world.entity.Marker locatorMarker = alloc(net.minecraft.world.entity.Marker.class);
        java.util.UUID locUuid = new java.util.UUID(0x1111L, 0x2222L);
        setField(locatorMarker, net.minecraft.world.entity.Entity.class, "id", 777);
        setField(locatorMarker, net.minecraft.world.entity.Entity.class, "uuid", locUuid);
        setField(locatorMarker, net.minecraft.world.entity.Entity.class, "stringUUID", locUuid.toString());
        setField(locatorMarker, net.minecraft.world.entity.Entity.class, "type", net.minecraft.world.entity.EntityType.MARKER);
        setField(locatorMarker, net.minecraft.world.entity.Entity.class, "level", level);
        setField(locatorMarker, net.minecraft.world.entity.Entity.class, "position", new Vec3(5.0, 70.0, -3.0));
        level.stubEntities = List.of(locatorMarker);

        String locLine = "execute as $(uuid) positioned ^$(px) ^$(py) ^$(pz) rotated ~$(ry) ~$(rx) run function animated_java:attack/root/on_tick/select_locator_consume/as_locator_consume";
        Map<String, Object> locSample = Map.of("uuid", locUuid.toString(), "px", 0.5, "py", 1.0, "pz", -0.25, "ry", 15.0, "rx", -5.0);
        var locExtracted = extractRealLine(engine, unpacker, admin, locLine, locSample);
        var locLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("animated_java", "select_locator_consume"), locExtracted, 1, unpacker, liftOpts);
        assertNotNull(locLifted);
        assertTrue(locLifted.fullyNative(), "Shingeki `select_locator_consume` MUST lift 100% natively (0 LinkedBlueprintAction)!");
        assertTrue(containsOp(locLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.RESOLVE_ENTITY_NAME),
                "Dynamic `execute as $(uuid)` MUST emit unboxed OpRegistry.RESOLVE_ENTITY_NAME!");
        assertFalse(containsOp(locLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.TEMPLATE_ACTION_CMD),
                "Must NOT emit TEMPLATE_ACTION_CMD / LinkedBlueprintAction!");
        var locSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                StringTemplateParser.parse(locLine), locLifted.optimizeGuardPlan(locExtracted.guardPlan()));
        var locArt = mgr.compileTier4SingleClassArtifact(List.of(locSpec), locLifted.irFunction(), unpacker, engine.maxRedirectDepth());
        assertNotNull(locArt);
        assertTrue(locArt.unboxedHoles());
        assertEquals(0, countObjectArrayAllocs(locArt.bytecode()),
                "`select_locator_consume` single-class HiddenClass MUST have ZERO Object[] ($boxMacroArgs) allocations!");

        Tier4FusedMacroFunction<CommandSourceStack> locFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("animated_java", "select_locator_consume"), engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(locLine), locLine, 1)),
                List.of("uuid", "px", "py", "pz", "ry", "rx"), liftOpts, mgr.tier4FusedCompiler());
        Object[] locArgs = new Object[]{locUuid.toString(), 0.5, 1.0, -0.25, 15.0, -5.0};
        assertTrue(locFn.observeAndLearnFromRawArgs(admin, locArgs));
        assertTrue(locFn.observeAndLearnFromRawArgs(admin, locArgs));
        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        sb.getOrCreatePlayerScore(locatorMarker, hitObj).set(0);
        assertTrue(locFn.tryExecuteFused(admin, locArgs, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, sb.getPlayerScoreInfo(locatorMarker, hitObj).value(),
                "`execute as $(uuid) ... run function` MUST resolve locatorMarker and run callee as it!");
        // Missing UUID -> clean no-op (stays on Tier-4 fast path, does NOT increment score)
        Object[] missingArgs = new Object[]{new java.util.UUID(0x9999L, 0x8888L).toString(), 0.5, 1.0, -0.25, 15.0, -5.0};
        assertTrue(locFn.tryExecuteFused(admin, missingArgs, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, sb.getPlayerScoreInfo(locatorMarker, hitObj).value());
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "UUID target in `execute as $(uuid)` MUST incur ZERO LocalHoleCache misses!");
        // Multi-entity selector `@e` MUST cleanly deopt out of single-entity directFastPath!
        Object[] multiSelArgs = new Object[]{"@e", 0.5, 1.0, -0.25, 15.0, -5.0};
        assertFalse(locFn.tryExecuteFused(admin, multiSelArgs, state, level, null, 0, 64, 0, 0f, 0f, 0),
                "Multi-entity selector `@e` MUST cleanly deopt out of single-entity `RESOLVE_ENTITY_NAME` fast path!");

        // --- Fix 4b-2: Stellarity/Shingeki `frames/0..1` (`$data merge entity $(bone) {transformation:[...], ...}`) -> 0 $boxMacroArgs! ---
        String boneLine0 = "data merge entity $(bone0) {transformation:[1.0f,0.0f,0.0f,0.0f,0.0f,1.0f,0.0f,0.0f,0.0f,0.0f,1.0f,0.0f,0.0f,0.0f,0.0f,1.0f],start_interpolation:0,interpolation_duration:1}";
        var boneExtracted = extractRealLine(engine, unpacker, admin, boneLine0, Map.of("bone0", locUuid.toString()));
        var boneLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("stellarity", "frames_0"), boneExtracted, 1, unpacker, liftOpts);
        assertNotNull(boneLifted);
        assertTrue(boneLifted.fullyNative(), "AJ bone `$data merge entity $(bone0) {transformation:[...]}` MUST lift 100% natively!");
        assertTrue(containsOp(boneLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.RESOLVE_ENTITY_NAME),
                "Bone merge MUST emit unboxed OpRegistry.RESOLVE_ENTITY_NAME!");
        assertFalse(containsOp(boneLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.RESOLVE_ENTITY),
                "Bone merge MUST NOT emit boxed OpRegistry.RESOLVE_ENTITY!");
        var boneSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                StringTemplateParser.parse(boneLine0), boneLifted.optimizeGuardPlan(boneExtracted.guardPlan()));
        var boneArt = mgr.compileTier4SingleClassArtifact(List.of(boneSpec), boneLifted.irFunction(), unpacker, engine.maxRedirectDepth());
        assertNotNull(boneArt);
        assertTrue(boneArt.unboxedHoles());
        assertEquals(0, countObjectArrayAllocs(boneArt.bytecode()),
                "AJ `$data merge entity $(bone)` HiddenClass MUST have ZERO Object[] ($boxMacroArgs) allocations!");

        // --- Fix 4c: Stellarity `data_manager/zzz/1` (`"$(id)"`) & Microbench (`"k_$(idx)"`) -> 0 LocalHoleCache misses, 0 LinkedBlueprintAction! ---
        String dmLine = "execute if score #success aj.i matches 0 run data remove storage animated_java:data \"$(id)\"";
        var dmExtracted = extractRealLine(engine, unpacker, admin, dmLine, Map.of("id", "ent_0"));
        assertEquals(1, dmExtracted.guardPlan().holes().size());
        assertEquals(com.mcfjit.frontend.packrat.fusion.SpineHoleSpec.HoleKind.QUOTED_NBT_PATH_KEY,
                dmExtracted.guardPlan().holes().get(0).kind());
        assertTrue(dmExtracted.guardPlan().holes().get(0).usesDirectAffixUnbox());
        assertFalse(dmExtracted.guardPlan().holes().get(0).needsLocalCacheSlot());
        var dmLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("stellarity", "data_manager_1"), dmExtracted, 1, unpacker, liftOpts);
        assertNotNull(dmLifted);
        assertTrue(dmLifted.fullyNative(), "Stellarity `data remove storage ... \"$(id)\"` MUST lift 100% natively!");

        String mbLine = "data modify storage mcfbench:st \"k_$(idx)\" set value $(val)";
        var mbExtracted = extractRealLine(engine, unpacker, admin, mbLine, Map.of("idx", 0, "val", 42));
        assertTrue(mbExtracted.guardPlan().holes().get(0).usesDirectAffixUnbox());
        assertFalse(mbExtracted.guardPlan().holes().get(0).needsLocalCacheSlot());
        var mbLifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.of("mcfbench", "write_key"), mbExtracted, 1, unpacker, liftOpts);
        assertNotNull(mbLifted);
        assertTrue(mbLifted.fullyNative(), "Microbench `data modify storage mcfbench:st \"k_$(idx)\" set value $(val)` MUST lift 100% natively!");

        Tier4FusedMacroFunction<CommandSourceStack> mbFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("mcfbench", "write_key"), engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(mbLine), mbLine, 1)),
                List.of("idx", "val"), liftOpts, mgr.tier4FusedCompiler());
        assertTrue(mbFn.observeAndLearnFromRawArgs(admin, new Object[]{0, 10}));
        assertTrue(mbFn.observeAndLearnFromRawArgs(admin, new Object[]{1, 20}));

        Tier4FusedMacroFunction<CommandSourceStack> dmFn = new Tier4FusedMacroFunction<>(
                ResourceId.of("stellarity", "data_manager_1"), engine,
                List.of(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(StringTemplateParser.parse(dmLine), dmLine, 1)),
                List.of("id"), liftOpts, mgr.tier4FusedCompiler());
        assertTrue(dmFn.observeAndLearnFromRawArgs(admin, new Object[]{"e0"}));
        assertTrue(dmFn.observeAndLearnFromRawArgs(admin, new Object[]{"e1"}));

        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        var mbId = McIds.fromNamespaceAndPath("mcfbench", "st");
        var ajDataId = McIds.fromNamespaceAndPath("animated_java", "data");
        CompoundTag ajSeed = new CompoundTag();
        for (int i = 0; i < 10; i++) {
            ajSeed.putInt("e" + i, i);
        }
        storage.set(ajDataId, ajSeed);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#success"), ajI).set(0);

        for (int i = 0; i < 10; i++) {
            assertTrue(mbFn.tryExecuteFused(admin, new Object[]{i, i * 100}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(dmFn.tryExecuteFused(admin, new Object[]{"e" + i}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        }
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "Quoted dynamic NBT keys `\"k_$(idx)\"` and `\"$(id)\"` MUST incur ZERO LocalHoleCache misses!");
        CompoundTag mbRoot = storage.get(mbId);
        for (int i = 0; i < 10; i++) {
            assertEquals(i * 100, NbtRuntimeOps.compoundIntOrZero(mbRoot, "k_" + i));
            assertFalse(storage.get(ajDataId).contains("e" + i), "Key e" + i + " MUST have been removed!");
        }
        // Quote / backslash injection cleanly deopts!
        assertFalse(mbFn.tryExecuteFused(admin, new Object[]{"0\" evil", 1}, state, level, null, 0, 64, 0, 0f, 0f, 0));
        assertFalse(dmFn.tryExecuteFused(admin, new Object[]{"a\\b"}, state, level, null, 0, 64, 0, 0f, 0f, 0));
    }

    @Test
    void fix1FunctionCompileSourceCachePermInvalidationAndSlotHandleCaching() {
        DynamicPermStubServer srv = alloc(DynamicPermStubServer.class);
        serversToClean.add(srv);
        StubFnManagerForPerm fnMgr = alloc(StubFnManagerForPerm.class);
        CommandSourceStack loopSender = makeSource(null, srv, true);
        fnMgr.loopSender = loopSender;
        srv.stubFnMgr = fnMgr;
        //? if >=1.21.11 {
        srv.fnPerms = LevelBasedPermissionSet.GAMEMASTER;
        //? } else {
        //srv.fnLevel = 2;
        //? }

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        // 1. createFunctionCompileSource caches identical CommandSourceStack reference when perms unchanged
        CommandSourceStack c1 = CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
        CommandSourceStack c2 = CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
        assertNotNull(c1);
        assertSame(c1, c2, "createFunctionCompileSource MUST reuse cached CommandSourceStack (0 per-call allocation)!");

        // 2. JitExecState caches effective perm source + perm key, and invalidates immediately on dynamic perm change (p0_03!)
        JitExecState state = new JitExecState();
        state.baseSource = loopSender;
        CommandSourceStack eff1 = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(state, srv);
        Object key1 = state.cachedEffectivePermKey;
        assertSame(c1, eff1);
        assertNotNull(key1);
        assertSame(eff1, CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(state, srv));

        // Simulate dynamic `function-permission-level` change (2 -> 0)
        //? if >=1.21.11 {
        srv.fnPerms = LevelBasedPermissionSet.ALL;
        //? } else {
        //srv.fnLevel = 0;
        //? }
        CommandSourceStack c3 = CommandDispatchRuntimeOps.createFunctionCompileSource(srv);
        assertNotNull(c3);
        assertNotSame(c1, c3, "Changing function-permission-level MUST invalidate cachedFnComp immediately (p0_03)!");
        CommandSourceStack eff2 = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(state, srv);
        assertSame(c3, eff2, "JitExecState perm cache MUST immediately observe changed fnComp!");
        assertNotEquals(key1, state.cachedEffectivePermKey, "Cached perm key MUST update on dynamic perm change!");

        // Resetting JitExecState clears its cached perm refs cleanly
        state.reset(100, 32, false);
        assertNull(state.cachedFnCompRef);
        assertNull(state.cachedEffectivePermSource);
        assertNull(state.cachedEffectivePermKey);

        // Reload clears ServerRuntimeCaches.cachedFnComp cleanly
        mgr.caches().clearOnReload();
        assertNull(mgr.caches().cachedFnComp);

        // 3. TieredCallSiteRuntime caches opaque macro interceptor handle on FunctionSlot per generation
        AtomicInteger resolveCount = new AtomicInteger();
        AtomicInteger invokeWithHandleCount = new AtomicInteger();
        Object sentinelHandle = new Object();
        com.mcfjit.runtime.LazyFunctionProvider stubProvider = new com.mcfjit.runtime.LazyFunctionProvider() {
            @Override public int estimateOpCount(ResourceId fnId) { return 1; }
            @Override public List<ResourceId> resolveTagTargets(ResourceId tagId) { return List.of(); }
            @Override public java.util.Optional<com.mcfjit.ir.model.IrPack> loadClosurePack(
                    ResourceId rootId, boolean expectMacro, Map<String, com.mcfjit.ir.model.ObjectiveKind> objectiveKinds) {
                return java.util.Optional.empty();
            }
        };
        com.mcfjit.runtime.TieredCallSiteRuntime<ServerLevel, net.minecraft.world.entity.Entity> rt =
                new com.mcfjit.runtime.TieredCallSiteRuntime<>(
                        com.mcfjit.runtime.RuntimeConfig.builder(ServerJitManager.ABI).build(),
                        stubProvider,
                        (id, isMacro, st, lvl, exec, x, y, z, yaw, pitch, flags, args) -> {},
                        com.mcfjit.runtime.CompilationListener.NOOP
                );
        try {
            rt.setMacroCallInterceptor(new com.mcfjit.runtime.TieredCallSiteRuntime.MacroCallInterceptor<>() {
                @Override public boolean supportsHandleCaching() { return true; }
                @Override public Object resolveMacroHandle(ResourceId fnId) {
                    resolveCount.incrementAndGet();
                    return sentinelHandle;
                }
                @Override public com.mcfjit.runtime.ExecOutcome tryInvokeMacroWithHandle(
                        ResourceId fnId, Object cachedHandle, JitExecState st, ServerLevel lvl, net.minecraft.world.entity.Entity exec,
                        double x, double y, double z, float yaw, float pitch, int flags, Object[] args) {
                    assertSame(sentinelHandle, cachedHandle);
                    invokeWithHandleCount.incrementAndGet();
                    return com.mcfjit.runtime.ExecOutcome.EXECUTED_OK;
                }
                @Override public com.mcfjit.runtime.ExecOutcome tryInvokeMacro(
                        ResourceId fnId, JitExecState st, ServerLevel lvl, net.minecraft.world.entity.Entity exec,
                        double x, double y, double z, float yaw, float pitch, int flags, Object[] args) {
                    fail("Expected tryInvokeMacroWithHandle to be called when supportsHandleCaching() == true!");
                    return null;
                }
            });

            ResourceId fnId = ResourceId.of("bs.raycast", "recurse/1/next");
            java.lang.invoke.MutableCallSite mcs = rt.resolveMacroCallSite(fnId);
            java.lang.invoke.MethodHandle invoker = mcs.dynamicInvoker();
            JitExecState st = new JitExecState();
            st.remainingQuota = 1000;
            for (int i = 0; i < 5; i++) {
                invoker.invokeWithArguments(st, null, null, 0.0, 0.0, 0.0, 0f, 0f, 0, new Object[]{"a"});
            }
            assertEquals(1, resolveCount.get(), "FunctionSlot MUST cache macro interceptor handle (1 resolve for 5 calls)!");
            assertEquals(5, invokeWithHandleCount.get());

            rt.clearMacroInterceptorHandles();
            invoker.invokeWithArguments(st, null, null, 0.0, 0.0, 0.0, 0f, 0f, 0, new Object[]{"a"});
            assertEquals(2, resolveCount.get(), "clearMacroInterceptorHandles MUST force re-resolution on next call!");

            rt.reload(stubProvider);
            invoker.invokeWithArguments(st, null, null, 0.0, 0.0, 0.0, 0f, 0f, 0, new Object[]{"a"});
            assertEquals(3, resolveCount.get(), "reload MUST invalidate cached handle on FunctionSlot!");
        } catch (Throwable t) {
            throw new RuntimeException(t);
        } finally {
            rt.close();
        }
    }

    @Test
    void stage1b1AsyncOffThreadTier4PromotionReloadDiscardAndCloseSafety() throws Exception {
        MinecraftServer srv = newStubServer();
        ServerScoreboard sb = new ServerScoreboard(srv);
        setField(srv, MinecraftServer.class, "scoreboard", sb);
        Objective ptsObj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        CommandBuildContext buildCtx = Commands.createValidationContext(
                net.minecraft.data.registries.VanillaRegistries.createLookup());
        //? if >=1.20.5 {
        net.minecraft.server.commands.ScoreboardCommand.register(dispatcher, buildCtx);
        //? } else {
        //net.minecraft.server.commands.ScoreboardCommand.register(dispatcher);
        //? }
        attachDispatcherToServer(srv, dispatcher);

        RealPackPolishStubLevel level = alloc(RealPackPolishStubLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        CommandSourceStack admin = makeSource(level, srv, true);

        var fnAId = McIds.tryParse("async_t4:add_pts");
        var fnBId = McIds.tryParse("async_t4:reload_race");
        List<String> fnASrc = List.of("$scoreboard players add #async pts $(v)");
        List<String> fnBSrc = List.of("$scoreboard players add #race pts $(v)");
        FunctionSourceCapture.record(fnAId, fnASrc);
        FunctionSourceCapture.record(fnBId, fnBSrc);
        CommandFunction<CommandSourceStack> fnA = CommandFunction.fromLines(fnAId, dispatcher, admin, fnASrc);
        CommandFunction<CommandSourceStack> fnB = CommandFunction.fromLines(fnBId, dispatcher, admin, fnBSrc);

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(fnAId, fnA, fnBId, fnB));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
            @Override public CommandSourceStack getGameLoopSender() { return admin; }
        };
        setField(srv, MinecraftServer.class, "functionManager", stubFnMgr);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            mgr.onReload(fakeLib);
            assertTrue(mgr.isAsyncTier4Enabled());
            mgr.runtime().compileNow(ResourceId.of("async_t4", "add_pts"), true);
            mgr.runtime().compileNow(ResourceId.of("async_t4", "reload_race"), true);

            // 1. Verify Tier-4 compiles OFF-THREAD on "mcf-jit-tier4-compiler" and publishes cleanly!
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

            // Next execution hits published Tier-4 shape lock-free and updates real ServerScoreboard!
            long hitsBefore = mgr.packratTier4Hits();
            int scoreBefore = sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#async"), ptsObj).value();
            CompoundTag hotArgs = new CompoundTag();
            hotArgs.putInt("v", 77);
            assertEquals(com.mcfjit.runtime.ExecOutcome.EXECUTED_OK,
                    mgr.tryInvokeFromRuntime(ResourceId.of("async_t4", "add_pts"), st, level, null,
                            0, 64, 0, 0f, 0f, 0, hotArgs, null, null, false, false));
            assertEquals(hitsBefore + 1, mgr.packratTier4Hits(), "Post-async call MUST hit published Tier-4 shape!");
            assertEquals(scoreBefore + 77, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#async"), ptsObj).value());

            // 2. Verify in-flight async Tier-4 compile is cleanly DISCARDED on /reload with ZERO stale publication!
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
            assertTrue(enteredWorker.await(5, java.util.concurrent.TimeUnit.SECONDS),
                    "Async worker must enter blocked compile hook");
            assertTrue(mgr.pendingAsyncTier4() >= 1, "Pending async counter MUST reflect in-flight compile!");

            Tier4FusedMacroFunction<CommandSourceStack> oldGenFnB =
                    mgr.caches().packratTier4Functions.get(ResourceId.of("async_t4", "reload_race")).orElseThrow();
            mgr.onReload(fakeLib);
            releaseWorker.countDown();
            assertTrue(mgr.awaitPendingAsyncTier4(5_000L));
            assertEquals(0, mgr.pendingAsyncTier4(), "Pending async counter MUST return to 0 after /reload discard!");
            assertEquals(0, oldGenFnB.stats().compiledShapes(),
                    "Stale in-flight Tier-4 compile MUST be discarded without publishing after /reload!");

            // 3. Verify in-flight async Tier-4 compile cleans up safely on close() with ZERO thread leak!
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
            assertEquals(0, mgr.pendingAsyncTier4(), "close() MUST leave pendingAsyncTier4 == 0");
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    @Test
    void stage1b1RealPackShingekiApplyFrameAnimateAndBookshelfStaticPathZeroBox() throws Exception {
        MinecraftServer srv = newStubServer();
        ServerScoreboard sb = new ServerScoreboard(srv);
        setField(srv, MinecraftServer.class, "scoreboard", sb);
        sb.addObjective("bs.data", ObjectiveCriteria.DUMMY, Component.literal("bs.data"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        CommandBuildContext buildCtx = Commands.createValidationContext(
                net.minecraft.data.registries.VanillaRegistries.createLookup());
        //? if >=1.20.5 {
        net.minecraft.server.commands.ScoreboardCommand.register(dispatcher, buildCtx);
        //? } else {
        //net.minecraft.server.commands.ScoreboardCommand.register(dispatcher);
        //? }
        net.minecraft.server.commands.data.DataCommands.register(dispatcher);
        net.minecraft.server.commands.ExecuteCommand.register(dispatcher, buildCtx);
        net.minecraft.server.commands.FunctionCommand.register(dispatcher);
        net.minecraft.server.commands.ReturnCommand.register(dispatcher);
        attachDispatcherToServer(srv, dispatcher);

        RealPackPolishStubLevel level = alloc(RealPackPolishStubLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);
        CommandSourceStack admin = makeSource(level, srv, true);

        // Register bs.raycast:recurse/1/next as a real MacroFunction so closure lifting resolves ParamMacro!
        var nextId = McIds.tryParse("bs.raycast:recurse/1/next");
        List<String> nextSrc = List.of("$execute positioned ~$(sx) ~ ~ run scoreboard players add #steps bs.data 1");
        FunctionSourceCapture.record(nextId, nextSrc);
        CommandFunction<CommandSourceStack> nextFn = CommandFunction.fromLines(nextId, dispatcher, admin, nextSrc);
        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(nextId, nextFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        net.minecraft.server.ServerFunctionManager stubFnMgr = new net.minecraft.server.ServerFunctionManager(srv, fakeLib) {
            @Override public CommandSourceStack getGameLoopSender() { return admin; }
        };
        setField(srv, MinecraftServer.class, "functionManager", stubFnMgr);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            mgr.onReload(fakeLib);
            Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
            BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                    dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
            BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                    mgr.snapshotObjectiveKinds(), null, null);

            // 1. Shingeki / Animated Java apply_frame (`if entity @s[tag=aj.global.data]`): MUST lift 100% natively!
            String applyFrameLine = "execute on passengers if entity @s[tag=aj.global.data] run function animated_java:attack/animations/walk/zzz/frames/$(frame) with entity @s data.uuids_by_name";
            var afEx = extractRealLine(engine, unpacker, admin, applyFrameLine, Map.of("frame", 1));
            var afLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("animated_java", "apply_frame"), afEx, 1, unpacker, liftOpts);
            assertNotNull(afLifted);
            assertTrue(afLifted.fullyNative(), "Shingeki/AJ apply_frame MUST lift 100% natively (no selector unpack failure)!");
            assertFalse(containsOp(afLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.TEMPLATE_ACTION_CMD),
                    "apply_frame MUST NOT emit TEMPLATE_ACTION_CMD / macroFast!");
            var afOptPlan = afLifted.optimizeGuardPlan(afEx.guardPlan());
            assertTrue(afOptPlan.supportsZeroStringifyFastPath());
            assertFalse(afOptPlan.needsGuardState(), "apply_frame pure direct-affix hole needs NO ThreadLocal guardState!");
            assertTrue(afOptPlan.holes().stream().noneMatch(com.mcfjit.frontend.packrat.fusion.SpineHoleSpec::needsLocalCacheSlot),
                    "apply_frame MUST NOT touch LocalHoleCache!");

            // 2. Shingeki snc:titans/model/animate (static @s[tag=...] selectors): ALL 4 lines lift 100% natively!
            String[] animateLines = {
                    "execute if entity @s[tag=snc.titan.attack] if score @s bs.data matches 0..70 run function snc:titans/mobs/$(id)/animate/attack",
                    "execute if entity @s[tag=!snc.titan.attack,tag=walk] run function snc:titans/mobs/$(id)/animate/walk",
                    "execute if entity @s[tag=!snc.titan.attack,tag=!walk] run function snc:titans/mobs/$(id)/animate/idle"
            };
            for (int i = 0; i < animateLines.length; i++) {
                var anEx = extractRealLine(engine, unpacker, admin, animateLines[i], Map.of("id", "eren"));
                var anLifted = new BrigadierToIrLifter().liftExtractedSpine(
                        ResourceId.of("snc", "animate_" + i), anEx, i + 1, unpacker, liftOpts);
                assertNotNull(anLifted);
                assertTrue(anLifted.fullyNative(), "snc animate line " + i + " MUST lift 100% natively!");
                assertFalse(containsOp(anLifted.irFunction().body(), com.mcfjit.ir.model.OpRegistry.TEMPLATE_ACTION_CMD));
                assertFalse(anLifted.optimizeGuardPlan(anEx.guardPlan()).needsGuardState());
            }

            // 3. Bookshelf bs.raycast:recurse/1/x: static-path `with storage bs:data raycast` MUST NOT allocate $boxMacroArgs!
            String bsXLine = "execute positioned ~$(sx) ~ ~ run return run function bs.raycast:recurse/1/next with storage bs:data raycast";
            var bsXEx = extractRealLine(engine, unpacker, admin, bsXLine, Map.of("sx", 0.5));
            var bsXLifted = new BrigadierToIrLifter().liftExtractedSpine(
                    ResourceId.of("bs.raycast", "recurse_1_x"), bsXEx, 1, unpacker, liftOpts);
            assertNotNull(bsXLifted);
            assertTrue(bsXLifted.fullyNative());
            var bsXOptPlan = bsXLifted.optimizeGuardPlan(bsXEx.guardPlan());
            assertFalse(bsXOptPlan.needsGuardState(), "bs.raycast x pure unboxed coord hole needs NO guardState!");
            var bsXSpec = com.mcfjit.jit.macro.FusedMacroGuardCompiler.LineSpec.identity(
                    StringTemplateParser.parse(bsXLine), bsXOptPlan);
            var bsXArt = mgr.compileTier4SingleClassArtifact(
                    List.of(bsXSpec), bsXLifted.irFunction(), unpacker, engine.maxRedirectDepth());
            assertNotNull(bsXArt);
            assertTrue(bsXArt.unboxedHoles(), "bs.raycast x MUST stay in unboxed register mode!");
            assertEquals(0, countObjectArrayAllocs(bsXArt.bytecode()),
                    "Static-path `with storage bs:data raycast` MUST emit ZERO $boxMacroArgs Object[] allocations!");
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }

    // =========================================================================
    // Stage 1b-2: Live Mojang TagParser Bit-for-Bit Parity + Tier-4 Leaf Freezing
    // =========================================================================

    @Test
    void stage1b2SnbtPureSplitterMcSnbtHostOpsBitForBitMojangParityAndZeroHotPathCalls() throws Exception {
        var valGrammar = com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar
                .createValueGrammar(McSnbtHostOps.INSTANCE);
        var cmpGrammar = com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar
                .createCompoundGrammar(McSnbtHostOps.INSTANCE);

        // 1. Cross-version SNBT corpus compared bit-for-bit against live Mojang TagParser
        List<String> commonCases = List.of(
                "1b", "-128B", "2s", "3", "4L", "1.5f", "2.5d", ".5", "true", "false",
                "\"str\"", "'str'", "\"\"", "\"a\\\"b\\\\c\"", "'a\\'b\\\\c'", "unquoted",
                "{}", "[]", "[B;]", "[I;]", "[L;]",
                "{a:1b,b:2s,c:3,d:4L,e:1.5f,f:2.5d,g:true,h:false,i:\"str\",j:'str',k:unquoted}",
                "{a:1,}", "[1,2,3,]", "[I; 1, -2, 3,]", "[B; 1b, -1b]", "[L; 10L, -20L]",
                "{nested:{list:[{id:\"minecraft:stone\",Count:1b}],arr:[I;10,20]}}",
                "0xFF", "0b1010", "1_000", "200ub", "01", "1e3",
                "[1, \"a\", 2.5f]",
                "[[1, \"a\"], {k: 0xFF}]",
                "uuid(\"12345678-1234-1234-1234-1234567890ab\")",
                "bool(1)", "bool(0)", "bool(true)",
                "\"\\u0041\\x42\"", "\"line1\\nline2\"",
                "[B; 1, 200u, 200ub]", "[B; 1b, true]", "[B; true]", "[B; 1i]", "[B; 200]",
                "[I; 1b, 2s, 3, 0xFF]", "[L; 1, 2b, 3s, 4L]",
                "-0x10", "-0x10si", "128b", "+foo", ".5foo", "unknown_op(1)",
                "{\"\":1}", "{a:1", "[1,2", "{,}", "[,]", "\"unterminated", "\"bad\\q\""
        );

        for (String snbt : commonCases) {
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
                    "Acceptance mismatch vs live Mojang TagParser for SNBT: " + snbt);
            if (vanillaOk) {
                assertEquals(vanillaTag, packratTag,
                        "Bit-for-bit Tag mismatch vs live Mojang TagParser for SNBT: " + snbt);
                assertEquals(vanillaTag.toString(), packratTag.toString(),
                        "Canonical SNBT mismatch vs live Mojang TagParser for SNBT: " + snbt);
            }
        }

        // Verify compound-specific assertions for the running MC version
        //? if >=1.21.5 {
        assertEquals(IntTag.valueOf(255),
                NbtRuntimeOps.irNbtToMcTag(cmpGrammar.parse(
                        new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
                                new com.mcfjit.frontend.packrat.core.TrackingStringReader("{a: 0xFF,}"))))
                        instanceof CompoundTag ct ? ct.get("a") : null);
        // Verify \N{...} unicode name escape parity on >=1.21.5
        String unicodeNameSnbt = "\"\\N{LATIN CAPITAL LETTER A}\"";
        assertEquals(NbtRuntimeOps.parseAnyTag(unicodeNameSnbt),
                NbtRuntimeOps.irNbtToMcTag(valGrammar.parse(
                        new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
                                new com.mcfjit.frontend.packrat.core.TrackingStringReader(unicodeNameSnbt)))));

        // 2. End-to-end Tier-4 compilation on >=1.21.5:
        //    `{k0: 0xFF, k1: uuid("..."), k2: $(dyn)}` freezes k0 & k1 via McSnbtHostOps ONCE at compile time
        //    and executes on Tier-4 steady-state with ZERO McSnbtHostOps calls!
        MinecraftServer srv = newStubServer();
        setField(srv, MinecraftServer.class, "levels", Map.of());
        Phase3CommandStorage storage = alloc(Phase3CommandStorage.class);
        storage.map = new HashMap<>();
        setField(srv, MinecraftServer.class, "commandStorage", storage);
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        setField(srv, MinecraftServer.class, "scoreboard", sb);
        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level = alloc(UuidSafeStubServerLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        setField(level, ServerLevel.class, "server", srv);

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(Commands.literal("data")
                .then(Commands.literal("modify")
                        .then(Commands.literal("storage")
                                .then(Commands.argument("target", net.minecraft.commands.arguments.IdentifierArgument.id())
                                        .then(Commands.argument("targetPath", NbtPathArgument.nbtPath())
                                                .then(Commands.literal("set")
                                                        .then(Commands.literal("value")
                                                                .then(Commands.argument("value", NbtTagArgument.nbtTag())
                                                                        .executes(c -> 1)))))))));
        attachDispatcherToServer(srv, dispatcher);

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
        CommandSourceStack admin = makeSource(level, srv, true);
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(spyHostOps), unpacker, PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                mgr.snapshotObjectiveKinds(), null, null);

        String tpl = "data modify storage ns:db out set value "
                + "{k0: 0xFF, k1: uuid(\"12345678-1234-1234-1234-1234567890ab\"), "
                + "hetero: [1, \"a\", 2.5f], k2: $(dyn)}";
        Tier4FusedMacroLine<CommandSourceStack> tier4 = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(tpl), List.of("dyn"), liftOpts, mgr.tier4FusedCompiler());
        for (int i = 1; i <= 2; i++) {
            assertTrue(tier4.evaluateAndLearnFallback(admin, new Object[]{i}, Map.of("dyn", i)).succeeded());
        }
        assertEquals(1, tier4.stats().compiledZeroStringifyShapes(),
                "Modern SNBT compound with 0xFF + uuid(...) + heterogeneous list + $(dyn) MUST compile to Tier-4 Mode-1!");
        assertTrue(hostLeafCalls.get() > 0, "Compile/learn phase must freeze static leaves via McSnbtHostOps");

        hostLeafCalls.set(0);
        hostQuotedCalls.set(0);
        JitExecState state = new JitExecState();
        state.runtimeHost = mgr;
        state.baseSource = admin;
        state.remainingQuota = 5000;
        var dbId = McIds.fromNamespaceAndPath("ns", "db");

        for (int dynVal : new int[]{7, 42, -99}) {
            assertTrue(tier4.tryExecuteFused(
                    admin, new Object[]{dynVal}, state, level, null, 0, 64, 0, 0f, 0f, 0));
            assertTrue(state.lastSuccess);
            CompoundTag expected = NbtRuntimeOps.parseCompoundTag(
                    "{k0: 0xFF, k1: uuid(\"12345678-1234-1234-1234-1234567890ab\"), "
                            + "hetero: [1, \"a\", 2.5f], k2: " + dynVal + "}");
            assertEquals(expected, storage.get(dbId).get("out"),
                    "Tier-4 compiled storage output MUST match live Mojang TagParser bit-for-bit!");
        }
        assertEquals(0, hostLeafCalls.get(), "Tier-4 steady-state execution MUST call McSnbtHostOps.parseLeaf 0 times!");
        assertEquals(0, hostQuotedCalls.get(), "Tier-4 steady-state execution MUST call McSnbtHostOps.parseQuotedString 0 times!");
        //? } else {
        //// MC <1.21.5 explicit checks: 0xFF & 200ub are StringTags matching 1.21.1 TagParser, heterogeneous list fails!
        //assertEquals(StringTag.valueOf("0xFF"), NbtRuntimeOps.irNbtToMcTag(valGrammar.parse(
        //        new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
        //                new com.mcfjit.frontend.packrat.core.TrackingStringReader("0xFF")))));
        //assertEquals(StringTag.valueOf("200ub"), NbtRuntimeOps.irNbtToMcTag(valGrammar.parse(
        //        new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
        //                new com.mcfjit.frontend.packrat.core.TrackingStringReader("200ub")))));
        //assertNull(valGrammar.parse(new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
        //        new com.mcfjit.frontend.packrat.core.TrackingStringReader("[1, \"a\"]"))));
        //assertNull(cmpGrammar.parse(new com.mcfjit.frontend.packrat.core.IncrementalParseState<>(
        //        new com.mcfjit.frontend.packrat.core.TrackingStringReader("{a: [1, \"a\"]}"))));
        //? }
    }
}
