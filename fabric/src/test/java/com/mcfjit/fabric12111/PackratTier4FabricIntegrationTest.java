package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.macro.ExecutionTier;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.MacroTemplateSlot;
import com.mcfjit.jit.abi.JitExecState;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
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
import net.minecraft.commands.arguments.NbtTagArgument;
import net.minecraft.commands.arguments.ObjectiveArgument;
import net.minecraft.commands.arguments.RangeArgument;
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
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
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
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
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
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
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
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
}
