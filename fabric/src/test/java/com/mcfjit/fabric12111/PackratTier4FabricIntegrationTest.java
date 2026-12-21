package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.Tier4FusedMacroFunction;
import com.mcfjit.frontend.packrat.fusion.Tier4FusedMacroLine;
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
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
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
    void endToEndTier4FusedScoreboardMacroMutatesRealScoreboardAndGuardsInjectionAndPermissions() {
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

        // Drive past PRODUCTION promotionThreshold (8) with distinct high-cardinality values so Tier 4 compiles!
        int expectedSum = 0;
        for (int i = 1; i <= 15; i++) {
            CommandDispatchRuntimeOps.invokeMacroTemplateLine(
                    state, level, slot, fnParams, new Object[]{"add", i}, fnParams);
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

        // /reload and scoreboard assumption invalidation cleanly evict Tier-4 caches!
        ServerRuntimeCaches caches = mgr.caches();
        assertTrue(caches.packratTier4Lines.size() > 0);
        caches.clearScoreCache();
        assertEquals(0, caches.packratTier4Lines.size(), "Scoreboard assumption clear must evict Tier-4 lines");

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
        var lineSpec = com.mcfjit.frontend.packrat.fusion.FusedMacroGuardCompiler.LineSpec.identity(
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

        com.mcfjit.frontend.packrat.fusion.Tier4FusedMacroFunction<CommandSourceStack> wholeFn =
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
        // SWAP (><) with writable targetObjective (outObj) and read-only sourceObjective (roObj) MUST succeed!
        ScoreRuntimeOps.scoreOpDyn(state, level, null, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.parse("#a"), outObj,
                com.mcfjit.ir.model.ScoreArithKind.SWAP.ordinal(),
                com.mcfjit.ir.model.ScoreHolder.parse("#b"), roObj);
        assertTrue(state.lastSuccess, "C6: SWAP (><) MUST allow read-only sourceObjective matching Vanilla!");
        assertEquals(55, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#a"), outObj).value());
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#b"), roObj).value());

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
}
