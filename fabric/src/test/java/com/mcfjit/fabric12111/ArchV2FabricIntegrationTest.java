package com.mcfjit.fabric12111;

import com.google.gson.JsonElement;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.serialization.JsonOps;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.*;
import net.minecraft.commands.arguments.blocks.BlockPredicateArgument;
import net.minecraft.commands.arguments.coordinates.*;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.core.Direction;
import net.minecraft.nbt.*;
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
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.SwitchPoint;
import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end Architecture v2 integration tests for {@code :fabric} across MC 1.21.1–1.21.11:
 * covers {@link Mc121ArgUnpacker}, {@link Mc121FunctionLifter}, {@link CommandDispatchRuntimeOps}
 * ({@code invokeVanillaAction}, {@code invokeTemplateAction}, {@code invokeHeapQueueFallback},
 * watermark drain, {@code baseSource} preservation), {@link PredicateRuntimeBridge#evalDecodedPredicate},
 * {@link McfJitPredicateFastPathProvider} mixed partial-native {@code LootContext} passthrough,
 * ADR-3 {@code ObjectiveKind} assumption deoptimization, and multi-server isolation.
 */
class ArchV2FabricIntegrationTest {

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

    private static CommandSourceStack makeSource(
            ServerLevel level, MinecraftServer server, CommandSource cmdSrc, boolean silent
    ) {
        CommandSourceStack css = new CommandSourceStack(
                cmdSrc,
                new Vec3(1.0, 64.0, -2.0),
                new Vec2(15.0f, 90.0f),
                level,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.OWNER,
                //? } else {
                //4,
                //? }
                "TestSender",
                Component.literal("TestSender"),
                server,
                null
        );
        return silent ? css.withSuppressedOutput() : css;
    }

    private static CommandDispatcher<CommandSourceStack> buildMiniCommandDispatcher(
            AtomicReference<String> lastCustomArg,
            AtomicInteger customCalls,
            AtomicReference<CommandSourceStack> capturedSource
    ) {
        CommandDispatcher<CommandSourceStack> d = new CommandDispatcher<>();
        // Register scoreboard subset matching real MC Brigadier argument types
        d.register(Commands.literal("scoreboard")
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
                                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "score"))))))));
        // Register a custom modded command that exercises VanillaCommandPayload + ParameterizedChainBlueprint!
        d.register(Commands.literal("mymod_ping")
                .then(Commands.argument("val", IntegerArgumentType.integer(0, 1000))
                        .then(Commands.argument("label", StringArgumentType.word())
                                .executes(ctx -> {
                                    customCalls.incrementAndGet();
                                    capturedSource.set(ctx.getSource());
                                    int v = IntegerArgumentType.getInteger(ctx, "val");
                                    String lbl = StringArgumentType.getString(ctx, "label");
                                    lastCustomArg.set(v + ":" + lbl);
                                    return v;
                                }))));
        return d;
    }

    // =========================================================================
    // 1. Mc121ArgUnpacker — Comprehensive Brigadier Argument Unpacking
    // =========================================================================

    @Test
    void argUnpackerHandlesAllCoordinateRotationSelectorScoreOpNbtAndPredicateTypes() throws Exception {
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker(JsonOps.INSTANCE);

        // WorldCoordinates (absolute + relative, verifying Vanilla center-correction & raw modes!)
        Coordinates worldCoordsCentered = Vec3Argument.vec3(true).parse(new StringReader("10 ~-2.5 ~"));
        CoordExpr ceCentered = unpacker.unpackCoordinates(worldCoordsCentered);
        assertNotNull(ceCentered);
        assertEquals(CoordExpr.CoordKind.ABSOLUTE, ceCentered.x().kind());
        assertEquals(10.5, ceCentered.x().value(), 1e-9, "Vec3Argument(centerCorrect=true) centers integer X to 10.5");
        assertEquals(CoordExpr.CoordKind.RELATIVE, ceCentered.y().kind());
        assertEquals(-2.5, ceCentered.y().value(), 1e-9);
        assertEquals(CoordExpr.CoordKind.RELATIVE, ceCentered.z().kind());
        assertEquals(0.0, ceCentered.z().value(), 1e-9);

        Coordinates worldCoordsRaw = Vec3Argument.vec3(false).parse(new StringReader("10 ~-2.5 ~"));
        CoordExpr ce = unpacker.unpackCoordinates(worldCoordsRaw);
        assertNotNull(ce);
        assertEquals(10.0, ce.x().value(), 1e-9);

        // LocalCoordinates (^1 ^2 ^-3)
        Coordinates localCoords = Vec3Argument.vec3().parse(new StringReader("^1 ^2 ^-3"));
        CoordExpr lce = unpacker.unpackCoordinates(localCoords);
        assertNotNull(lce);
        assertEquals(CoordExpr.CoordKind.LOCAL, lce.x().kind());
        assertEquals(1.0, lce.x().value(), 1e-9);
        assertEquals(2.0, lce.y().value(), 1e-9);
        assertEquals(-3.0, lce.z().value(), 1e-9);

        // RotationArgument: EXACT Vanilla yaw (1st token) / pitch (2nd token) mapping!
        Coordinates absRot = RotationArgument.rotation().parse(new StringReader("90 -45"));
        RotExpr rAbs = unpacker.unpackRotation(absRot);
        assertNotNull(rAbs);
        assertEquals(90.0f, rAbs.yaw().value(), 1e-5f);
        assertFalse(rAbs.yaw().relative());
        assertEquals(-45.0f, rAbs.pitch().value(), 1e-5f);
        assertFalse(rAbs.pitch().relative());

        Coordinates relRot = RotationArgument.rotation().parse(new StringReader("~15 ~-10"));
        RotExpr rRel = unpacker.unpackRotation(relRot);
        assertNotNull(rRel);
        assertEquals(15.0f, rRel.yaw().value(), 1e-5f);
        assertTrue(rRel.yaw().relative());
        assertEquals(-10.0f, rRel.pitch().value(), 1e-5f);
        assertTrue(rRel.pitch().relative());

        // ScoreHolderArgument: named, wildcard *, and @s
        assertEquals(new ScoreHolder.Named("#tmp"),
                unpacker.unpackScoreHolders(ScoreHolderArgument.scoreHolders().parse(new StringReader("#tmp"))));
        assertEquals(new ScoreHolder.Named("*"),
                unpacker.unpackScoreHolders(ScoreHolderArgument.scoreHolders().parse(new StringReader("*"))));
        assertEquals(ScoreHolder.SELF,
                unpacker.unpackScoreHolders(ScoreHolderArgument.scoreHolders().parse(new StringReader("@s"))));

        // RangeArgument.Ints
        ScoreRange rng = unpacker.unpackIntRange(RangeArgument.intRange().parse(new StringReader("5..20")));
        assertEquals(new ScoreRange(5, 20), rng);

        // SwizzleArgument
        EnumSet<Direction.Axis> swiz = SwizzleArgument.swizzle().parse(new StringReader("xz"));
        assertEquals(StateLoc.ALIGN_X | StateLoc.ALIGN_Z, unpacker.unpackSwizzle(swiz));

        // ALL 9 OperationArgument.Operation variants!
        Map<String, ScoreArithKind> expectedOps = Map.of(
                "=", ScoreArithKind.ASSIGN,
                "+=", ScoreArithKind.ADD,
                "-=", ScoreArithKind.SUB,
                "*=", ScoreArithKind.MUL,
                "/=", ScoreArithKind.DIV,
                "%=", ScoreArithKind.MOD,
                "<", ScoreArithKind.MIN,
                ">", ScoreArithKind.MAX,
                "><", ScoreArithKind.SWAP
        );
        for (var e : expectedOps.entrySet()) {
            OperationArgument.Operation op = OperationArgument.operation().parse(new StringReader(e.getKey()));
            assertEquals(e.getValue(), unpacker.unpackScoreOp(op), "Mismatch for score op: " + e.getKey());
        }

        // NBT Tag unpacking + ByteArrayTag / LongArrayTag support
        CompoundTag cmp = new CompoundTag();
        cmp.putInt("a", 7);
        cmp.putString("s", "hi");
        NbtValue unpackedCmp = unpacker.unpackNbtTag(cmp);
        assertInstanceOf(NbtValue.NbtCompound.class, unpackedCmp);
        NbtValue unpackedBytes = unpacker.unpackNbtTag(new ByteArrayTag(new byte[]{1, 2}));
        NbtValue.NbtList byteList = assertInstanceOf(NbtValue.NbtList.class, unpackedBytes);
        assertTrue(byteList.isByteArray());
        assertEquals(2, byteList.elements().size());
        NbtValue unpackedLongs = unpacker.unpackNbtTag(new LongArrayTag(new long[]{1L, -9L}));
        NbtValue.NbtList longList = assertInstanceOf(NbtValue.NbtList.class, unpackedLongs);
        assertTrue(longList.isLongArray());
        assertEquals(2, longList.elements().size());

        // NbtPathArgument
        CompiledPath cp = unpacker.unpackNbtPath(NbtPathArgument.nbtPath().parse(new StringReader("Items[0].id")));
        assertNotNull(cp);
        assertEquals(3, cp.segments().size());

        // Identifier unpacking
        assertEquals(ResourceId.of("demo", "foo"),
                unpacker.unpackResourceId(McIds.fromNamespaceAndPath("demo", "foo")));

        // Predicate encode + decode round-trip via DIRECT_CODEC
        LootItemCondition rain = new WeatherCheck(Optional.of(true), Optional.empty());
        var predPayload = unpacker.unpackPredicateToJson(rain);
        assertNotNull(predPayload);
        JsonElement encoded = predPayload.encodedJson();
        assertNotNull(encoded);
        Object decoded = unpacker.decodeResidualPredicate(encoded);
        assertInstanceOf(WeatherCheck.class, decoded);
    }

    // =========================================================================
    // 2. Mc121FunctionLifter — PlainTextFunction & MacroFunction Zero-Reparse Lifting
    // =========================================================================

    @Test
    void functionLifterLiftsPlainTextAndMacroFunctionsDirectlyFromBrigadier() {
        AtomicReference<String> lastArg = new AtomicReference<>();
        AtomicInteger customCalls = new AtomicInteger();
        AtomicReference<CommandSourceStack> capturedSrc = new AtomicReference<>();
        CommandDispatcher<CommandSourceStack> dispatcher = buildMiniCommandDispatcher(lastArg, customCalls, capturedSrc);
        CommandSourceStack compSrc = makeSource(null, null, CommandSource.NULL, true);

        // 1. Real Vanilla PlainTextFunction built via CommandFunction.fromLines
        CommandFunction<CommandSourceStack> plainFn = CommandFunction.fromLines(
                McIds.fromNamespaceAndPath("demo", "plain_lift"),
                dispatcher,
                compSrc,
                List.of(
                        "scoreboard players set #x obj 10",
                        "mymod_ping 77 hello"
                )
        );
        assertInstanceOf(PlainTextFunction.class, plainFn);

        IrFunction liftedPlain = Mc121FunctionLifter.liftFunction(
                ResourceId.parse("demo:plain_lift"),
                plainFn, null, dispatcher, compSrc, JsonOps.INSTANCE,
                Map.of("obj", ObjectiveKind.DUMMY), null);
        assertNotNull(liftedPlain);
        assertEquals(FunctionKind.PLAIN, liftedPlain.kind());
        assertEquals(2, liftedPlain.body().ops().size());

        // Second op MUST be VANILLA_ACTION carrying the exact original UnboundEntryAction!
        IrOp secondOp = liftedPlain.body().ops().get(1);
        IrOp.Intrinsic vanillaIntr = assertInstanceOf(IrOp.Intrinsic.class, secondOp);
        assertEquals(FrontendOps.VANILLA_ACTION, vanillaIntr.desc());
        VanillaCommandPayload payload = assertInstanceOf(
                VanillaCommandPayload.class, ((Expr.Const) vanillaIntr.args().get(0)).value());
        assertNotNull(payload.originalUnboundAction(), "Must preserve exact Vanilla UnboundEntryAction");
        assertNotNull(payload.contextChainOrTemplate(), "Must preserve exact Brigadier ContextChain");
        assertFalse(payload.isTemplate());

        // 2. Real Vanilla MacroFunction built via CommandFunction.fromLines
        CommandFunction<CommandSourceStack> macroFn = CommandFunction.fromLines(
                McIds.fromNamespaceAndPath("demo", "macro_lift"),
                dispatcher,
                compSrc,
                List.of(
                        "scoreboard players set #base obj 1",
                        "$mymod_ping $(n) $(tag)"
                )
        );
        assertInstanceOf(MacroFunction.class, macroFn);

        IrFunction liftedMacro = Mc121FunctionLifter.liftFunction(
                ResourceId.parse("demo:macro_lift"),
                macroFn, null, dispatcher, compSrc, JsonOps.INSTANCE,
                Map.of("obj", ObjectiveKind.DUMMY), null);
        assertNotNull(liftedMacro);
        assertEquals(FunctionKind.STRUCTURED_MACRO, liftedMacro.kind());
        assertEquals(List.of("n", "tag"),
                liftedMacro.params().stream().map(MacroParamSchema::name).toList());

        IrOp.Intrinsic tplIntr = assertInstanceOf(IrOp.Intrinsic.class, liftedMacro.body().ops().get(1));
        assertEquals(OpRegistry.MACRO_TEMPLATE_LINE, tplIntr.desc());
        String rawTpl = assertInstanceOf(
                String.class, ((Expr.Const) tplIntr.args().get(0)).value());
        assertEquals("mymod_ping $(n) $(tag)", rawTpl);
    }

    private static ParameterizedChainBlueprint<CommandSourceStack> buildBlueprint(
            CommandDispatcher<CommandSourceStack> dispatcher,
            String template,
            Map<String, String> sample,
            CommandSourceStack src
    ) {
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        var tpl = StringTemplateParser.parse(template);
        var exp = TemplateEditBuilder.expandInitial(tpl, sample);
        assertNotNull(exp);
        var input = new CommandTrackedInput<>(
                exp.expandedText(), src, unpacker.permissionCacheKey(src), engine.maxRedirectDepth());
        var pstate = new IncrementalParseState<>(input, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(pstate));
        var plan = SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), pstate.trace(), pstate.memoTable(), exp);
        assertNotNull(plan);
        var extracted = SpineStageExtractor.extract(plan, tpl, exp, unpacker, src);
        assertNotNull(extracted);
        var bp = ParameterizedChainBlueprint.tryCreate(extracted.stages());
        assertNotNull(bp);
        return bp;
    }

    // =========================================================================
    // 3. invokeVanillaAction + invokeTemplateAction + baseSource + Watermark Drain
    // =========================================================================

    @Test
    void invokeVanillaActionAndTemplateActionPreserveBaseSourceWatermarkAndInjectionFallback() {
        MinecraftServer srv = newStubServer();
        AtomicReference<String> lastArg = new AtomicReference<>();
        AtomicInteger customCalls = new AtomicInteger();
        AtomicReference<CommandSourceStack> capturedSrc = new AtomicReference<>();
        CommandDispatcher<CommandSourceStack> dispatcher = buildMiniCommandDispatcher(lastArg, customCalls, capturedSrc);

        // Attach dispatcher to stub server so StringTemplate fallback can re-parse cleanly!
        net.minecraft.commands.Commands fakeCommands = alloc(net.minecraft.commands.Commands.class);
        setField(fakeCommands, net.minecraft.commands.Commands.class, "dispatcher", dispatcher);
        net.minecraft.server.ServerFunctionManager fakeFnMgr = alloc(net.minecraft.server.ServerFunctionManager.class);
        setField(fakeFnMgr, net.minecraft.server.ServerFunctionManager.class, "server", srv);
        CommandSourceStack customSender = makeSource(null, srv, CommandSource.NULL, false);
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
            throw new AssertionError(e);
        }

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
        level.stubServer = srv;
        CommandSourceStack nonSilentBase = makeSource(level, srv, CommandSource.NULL, false);

        // Build pre-parsed PlainTextFunction action & ParameterizedChainBlueprint
        var parsedPlain = dispatcher.parse("mymod_ping 123 alpha", nonSilentBase);
        ContextChain<CommandSourceStack> plainChain =
                ContextChain.tryFlatten(parsedPlain.getContext().build("mymod_ping 123 alpha")).orElseThrow();
        BuildContexts.Unbound<CommandSourceStack> unboundAction =
                new BuildContexts.Unbound<>("mymod_ping 123 alpha", plainChain);
        VanillaCommandPayload plainPayload =
                VanillaCommandPayload.forPlain(unboundAction, plainChain, "mymod_ping 123 alpha");

        // Mount shared TestExecutionContext with 1 outer queued entry to verify watermark drain preserves it!
        FabricAuditFixesRegressionTest.TestExecutionContext sharedCtx =
                new FabricAuditFixesRegressionTest.TestExecutionContext(500, 100);
        AtomicBoolean outerEntryRan = new AtomicBoolean(false);
        Frame outerFrame = new Frame(0, CommandResultCallback.EMPTY, () -> {});
        sharedCtx.mcfjit$getCommandQueue().addLast(
                new CommandQueueEntry<>(outerFrame, (c, f) -> outerEntryRan.set(true)));
        assertEquals(1, sharedCtx.mcfjit$getCommandQueue().size());

        JitExecState state = new JitExecState();
        state.reset(500, 100, false);
        state.baseSource = nonSilentBase;
        state.executionContext = sharedCtx;
        state.matLevel = level;
        state.matX = 1.0;
        state.matY = 64.0;
        state.matZ = -2.0;
        state.matYaw = 90.0f;
        state.matPitch = 15.0f;

        // 1. invokeVanillaAction runs via shared ExecutionContext watermark drain without touching outerEntry!
        CommandDispatchRuntimeOps.invokeVanillaAction(state, level, plainPayload, false);
        assertTrue(state.lastSuccess);
        assertEquals(123, state.lastResult);
        assertEquals("123:alpha", lastArg.get());
        assertFalse(outerEntryRan.get(), "Watermark drain MUST NOT execute outer queued entries!");
        assertEquals(1, sharedCtx.mcfjit$getCommandQueue().size(), "Outer queued entry must remain on queue!");
        assertNotNull(capturedSrc.get());
        assertFalse(capturedSrc.get().isSilent(), "state.baseSource non-silent flag MUST be preserved!");
        assertEquals("TestSender", capturedSrc.get().getTextName(), "state.baseSource textName MUST be preserved!");

        // 2. invokeTemplateAction instantiates Packrat ParameterizedChainBlueprint directly (zero re-parse)!
        ParameterizedChainBlueprint<CommandSourceStack> tplBp = buildBlueprint(
                dispatcher, "mymod_ping $(val) $(lbl)", Map.of("val", "1", "lbl", "init"), nonSilentBase);

        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, level, tplBp, false, new Object[]{456, "beta"}, List.of("val", "lbl"));
        assertTrue(state.lastSuccess);
        assertEquals(456, state.lastResult);
        assertEquals("456:beta", lastArg.get());
        assertFalse(outerEntryRan.get());

        // 3. Raw StringTemplate fallback: passing out-of-range int 9999 fails cleanly via Vanilla re-parse!
        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, level, "mymod_ping $(val) ok",
                false, new Object[]{9999}, List.of("val"));
        assertFalse(state.lastSuccess, "Out-of-range value must fail cleanly via StringTemplate fallback");
        assertEquals(0, state.lastResult);
    }

    // =========================================================================
    // 4. ADR-3 Stack-Depth Trampoline (invokeHeapQueueFallback)
    // =========================================================================

    @Test
    void stackDepthTrampolineRoutesDeepRecursionToHeapQueueWithoutStackOverflow() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        // Compile a recursive function demo:countdown that calls itself via INVOKEDYNAMIC until score reaches 0!
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(net.minecraft.world.scores.ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(net.minecraft.world.scores.ScoreHolder holder, Objective obj) {}
        };
        sb.addObjective("n", ObjectiveCriteria.DUMMY, Component.literal("n"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
        level.stubScoreboard = sb;
        level.stubServer = srv;

        // Build strictly NON-TAIL recursive IR for demo:countdown so TailCallPass cannot loopify it,
        // forcing JVM callDepth to hit safeStackDepth=8 and trampoline onto invokeHeapQueueFallback!
        ResourceId fnId = ResourceId.parse("demo:countdown");
        IrFunction countdownFn = new com.mcfjit.ir.parser.McFunctionParser().parseFunction(
                fnId,
                "scoreboard players remove #n n 1\n"
                        + "execute if score #n n matches 1.. run function demo:countdown\n"
                        + "scoreboard players add #post n 1",
                Map.of("n", ObjectiveKind.DUMMY));

        // Compile via TieredCallSiteRuntime directly using a static provider
        IrPack pack = IrPack.builder()
                .objectiveKind("n", ObjectiveKind.DUMMY)
                .addFunction(countdownFn)
                .build();
        mgr.runtime().reload(
                com.mcfjit.runtime.LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {}
        );
        mgr.runtime().compileNow(fnId, false);

        // Mount an iterative heap queue handler in state.executionContext and set safeStackDepth = 8!
        // Run depth = 500 -> JVM stack never exceeds 8 frames, heap queue drains all remaining frames iteratively!
        ScoreRuntimeOps.setNamedScore(level, "#n", "n", 500);
        ScoreRuntimeOps.setNamedScore(level, "#post", "n", 0);
        AtomicInteger heapTrampolineTrips = new AtomicInteger(0);
        AtomicInteger maxObservedCallDepth = new AtomicInteger(0);

        JitExecState state = new JitExecState();
        state.reset(10000, 1000, false);
        state.safeStackDepth = 8;

        ArrayDeque<ResourceId> heapQueue = new ArrayDeque<>();
        AtomicBoolean drainingHeap = new AtomicBoolean(false);
        CommandDispatchRuntimeOps.HeapQueueHandler iterativeHandler =
                (st, targetObj, lv, ex, x, y, z, yaw, pitch, flags, args) -> {
                    heapTrampolineTrips.incrementAndGet();
                    maxObservedCallDepth.accumulateAndGet(st.callDepth, Math::max);
                    ResourceId target = targetObj instanceof Callee.Direct d ? d.target() : (ResourceId) targetObj;
                    heapQueue.addFirst(target);
                    if (drainingHeap.compareAndSet(false, true)) {
                        try {
                            int savedDepth = st.callDepth;
                            st.callDepth = 0; // Reset JVM stack depth for iterative trampoline pump
                            while (!heapQueue.isEmpty() && st.remainingQuota > 0) {
                                ResourceId next = heapQueue.pollFirst();
                                mgr.runtime().tryExecute(next, st, lv, ex, x, y, z, yaw, pitch, flags);
                            }
                            st.callDepth = savedDepth;
                        } finally {
                            drainingHeap.set(false);
                        }
                    }
                };
        state.executionContext = iterativeHandler;

        ExecOutcome outcome = mgr.runtime().tryExecute(
                fnId, state, level, null, 0, 0, 0, 0f, 0f, 0);
        assertEquals(ExecOutcome.EXECUTED_OK, outcome);
        assertEquals(0, ScoreRuntimeOps.getNamedScore(level, "#n", "n"),
                "All 500 recursive decrements must complete cleanly!");
        assertEquals(500, ScoreRuntimeOps.getNamedScore(level, "#post", "n"),
                "All 500 post-recursion increments must execute cleanly!");
        assertTrue(heapTrampolineTrips.get() > 0, "Heap queue trampoline MUST have fired when callDepth reached 8");
        assertEquals(8, maxObservedCallDepth.get(), "JVM callDepth must NEVER exceed safeStackDepth=8");
    }

    // =========================================================================
    // 5. ADR-8 evalDecodedPredicate + Mixed Partial-Native LootContext Passthrough
    // =========================================================================

    @Test
    void evalDecodedPredicateAndMixedFastPathPreserveCustomLootContextRngWithoutOrigin() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
        level.stubServer = srv;

        // Real Vanilla LootParams with EMPTY param set (NO ORIGIN, NO THIS_ENTITY) + custom deterministic RNG!
        AtomicBoolean randomNextReturnsLow = new AtomicBoolean(true);
        RandomSource fixedRng = new FixedFloatRandomSource(randomNextReturnsLow);
        net.minecraft.world.level.storage.loot.LootParams emptyParams =
                new net.minecraft.world.level.storage.loot.LootParams.Builder(level)
                        .create(net.minecraft.world.level.storage.loot.parameters.LootContextParamSets.EMPTY);
        LootContext fakeLootCtx = alloc(LootContext.class);
        setField(fakeLootCtx, LootContext.class, "random", fixedRng);
        setField(fakeLootCtx, LootContext.class, "params", emptyParams);

        // 1. Direct evalDecodedPredicate uses state.lootContext directly (preserves custom RNG!)
        LootItemCondition halfChance = LootItemRandomChanceCondition.randomChance(0.5f).build();
        JitExecState st = new JitExecState();
        st.lootContext = fakeLootCtx;

        randomNextReturnsLow.set(true); // 0.1f < 0.5f -> true
        assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(
                st, level, null, 0, 0, 0, halfChance));
        randomNextReturnsLow.set(false); // 0.9f < 0.5f -> false
        assertFalse(PredicateRuntimeBridge.evalDecodedPredicate(
                st, level, null, 0, 0, 0, halfChance));

        // 2. Mixed partial-native predicate via McfJitPredicateFastPathProvider:
        //    AllOf(WeatherCheck(raining=false), RandomChance(0.5))
        //    -> WeatherCheck compiles natively (level.isRaining()==false -> true),
        //    -> RandomChance pre-decodes at compile time & evaluates via evalDecodedPredicate + state.lootContext!
        LootItemCondition notRaining = new WeatherCheck(Optional.of(false), Optional.empty());
        LootItemCondition mixed = AllOfCondition.allOf(() -> notRaining, () -> halfChance).build();

        McfJitPredicateFastPathProvider provider = mgr.predicateFastPath();
        provider.setHotThreshold(1);

        randomNextReturnsLow.set(true);
        assertEquals(Boolean.TRUE, provider.tryEvaluate(mixed, fakeLootCtx),
                "Mixed predicate must compile & return TRUE when not raining and fixed RNG=0.1");
        assertEquals(1, provider.compiledCount());

        randomNextReturnsLow.set(false);
        assertEquals(Boolean.FALSE, provider.tryEvaluate(mixed, fakeLootCtx),
                "Mixed predicate must preserve custom LootContext RNG=0.9 -> FALSE");
        assertTrue(provider.fastPathHits() >= 2);
    }

    private static final class FixedFloatRandomSource implements RandomSource {
        private final AtomicBoolean low;
        FixedFloatRandomSource(AtomicBoolean low) { this.low = low; }
        @Override public RandomSource fork() { return this; }
        @Override public net.minecraft.world.level.levelgen.PositionalRandomFactory forkPositional() { return null; }
        @Override public void setSeed(long seed) {}
        @Override public int nextInt() { return 0; }
        @Override public int nextInt(int bound) { return 0; }
        @Override public long nextLong() { return 0L; }
        @Override public boolean nextBoolean() { return low.get(); }
        @Override public float nextFloat() { return low.get() ? 0.1f : 0.9f; }
        @Override public double nextDouble() { return low.get() ? 0.1 : 0.9; }
        @Override public double nextGaussian() { return 0.0; }
    }

    // =========================================================================
    // 6. ADR-3 ObjectiveKind Assumption Deopt & ADR-7 Multi-Server Isolation
    // =========================================================================

    @Test
    void scoreboardAssumptionInvalidationDeoptsSwitchPointAndBumpsGeneration() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId fnId = ResourceId.parse("demo:score_bump");
        IrPack pack = IrPack.builder()
                .objectiveKind("x", ObjectiveKind.DUMMY)
                .addFunction(new com.mcfjit.ir.parser.McFunctionParser().parseFunction(
                        fnId, "scoreboard players set #a x 1", Map.of("x", ObjectiveKind.DUMMY)))
                .build();
        mgr.runtime().reload(
                com.mcfjit.runtime.LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {}
        );
        mgr.runtime().compileNow(fnId, false);
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnId, false));

        SwitchPoint spBefore = mgr.runtime().currentSwitchPoint();
        long genBefore = mgr.reloadGeneration();
        assertFalse(spBefore.hasBeenInvalidated());

        // Trigger MixinServerScoreboard deopt hook!
        ServerJitManager.invalidateScoreboardAssumptions(srv);

        assertTrue(spBefore.hasBeenInvalidated(),
                "invalidateScoreboardAssumptions MUST atomically invalidate the active SwitchPoint!");
        assertTrue(mgr.reloadGeneration() > genBefore);
        assertEquals(1, mgr.assumptionInvalidationCount());
        assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgr.runtime().tierOf(fnId, false),
                "Compiled slot must reset to TIER_0_FALLBACK to re-snapshot ObjectiveKinds lazily");
    }

    @Test
    void multiServerIsolationPreventsCrossWorldStateAndFlagLeakage() {
        MinecraftServer serverA = newStubServer();
        MinecraftServer serverB = newStubServer();

        ServerJitManager mgrA = ServerJitManager.getOrCreate(serverA);
        ServerJitManager mgrB = ServerJitManager.getOrCreate(serverB);
        assertNotSame(mgrA, mgrB);
        assertNotSame(mgrA.caches(), mgrB.caches());
        assertNotSame(mgrA.predicateFastPath(), mgrB.predicateFastPath());

        // Disabling server A MUST NOT disable server B or server B's predicate SPI!
        mgrA.setEnabled(false);
        assertFalse(mgrA.isEnabled());
        assertFalse(mgrA.predicateFastPath().isEnabled());
        assertTrue(mgrB.isEnabled(), "Server B must stay enabled when Server A is disabled");
        assertTrue(mgrB.predicateFastPath().isEnabled(), "Server B predicate SPI must stay enabled");

        // Shutting down server A MUST NOT close or clear server B!
        ServerJitManager.shutdown(serverA);
        assertNull(ServerJitManager.get(serverA));
        assertTrue(mgrA.isClosed());
        assertSame(mgrB, ServerJitManager.get(serverB));
        assertFalse(mgrB.isClosed());
        assertTrue(mgrB.isEnabled());
    }

    // =========================================================================
    // 7. v0.4.0-alpha.2 Perf Regression Fixes (Fix 1A, 1B, 2, 3, 5A)
    // =========================================================================

    @Test
    void fineGrainedScoreboardDeoptSkipsUnusedObjectivesAndSelectivelyInvalidatesAffectedSlot() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId fnUsed = ResourceId.parse("demo:uses_alpha");
        ResourceId fnOther = ResourceId.parse("demo:uses_beta");
        var parser = new com.mcfjit.ir.parser.McFunctionParser();
        IrPack pack = IrPack.builder()
                .objectiveKind("alpha", ObjectiveKind.DUMMY)
                .objectiveKind("beta", ObjectiveKind.DUMMY)
                .addFunction(parser.parseFunction(fnUsed, "scoreboard players set #a alpha 1",
                        Map.of("alpha", ObjectiveKind.DUMMY, "beta", ObjectiveKind.DUMMY)))
                .addFunction(parser.parseFunction(fnOther, "scoreboard players set #b beta 2",
                        Map.of("alpha", ObjectiveKind.DUMMY, "beta", ObjectiveKind.DUMMY)))
                .build();
        mgr.runtime().reload(
                com.mcfjit.runtime.LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {}
        );
        mgr.runtime().compileNow(fnUsed, false);
        mgr.runtime().compileNow(fnOther, false);

        // Removing/adding an unused objective MUST cause 0 deopts!
        ServerJitManager.invalidateScoreboardAssumptions(srv, "completely_unused_obj");
        assertEquals(0, mgr.assumptionInvalidationCount());
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnUsed, false));
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnOther, false));

        // Removing 'alpha' MUST selectively deopt ONLY fnUsed while leaving fnOther compiled!
        ServerJitManager.invalidateScoreboardAssumptions(srv, "alpha");
        assertEquals(1, mgr.assumptionInvalidationCount());
        assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgr.runtime().tierOf(fnUsed, false));
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnOther, false));
    }

    @Test
    void closureCompileCostRoutesFunctionsWithSubCallsToAsyncCompilation() {
        List<String> tinyLeaf = List.of("scoreboard players set #a x 1");
        List<String> tinyCaller = List.of("execute as @a run function demo:player_tick");

        int leafCost = Mc121FunctionLifter.estimateClosureCompileCost(null, tinyLeaf);
        int callerCost = Mc121FunctionLifter.estimateClosureCompileCost(null, tinyCaller);

        assertEquals(1, leafCost);
        assertTrue(leafCost <= ServerJitManager.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD);
        assertTrue(callerCost > ServerJitManager.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD,
                "Functions calling sub-functions MUST exceed async compile threshold so closure lifting runs off Server thread");
    }

    @Test
    void invokeTemplateActionPerSiteInlineCacheHitsAndRecordsMacroFastDispatches() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        AtomicReference<String> lastArg = new AtomicReference<>();
        AtomicInteger customCalls = new AtomicInteger();
        AtomicReference<CommandSourceStack> capturedSrc = new AtomicReference<>();
        CommandDispatcher<CommandSourceStack> dispatcher = buildMiniCommandDispatcher(lastArg, customCalls, capturedSrc);

        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
        level.stubServer = srv;
        CommandSourceStack baseSrc = makeSource(level, srv, CommandSource.NULL, true);

        ParameterizedChainBlueprint<CommandSourceStack> tplBp = buildBlueprint(
                dispatcher, "mymod_ping $(val) $(lbl)", Map.of("val", "1", "lbl", "init"), baseSrc);
        Object linked = CommandDispatchRuntimeOps.linkConstPoolEntry(tplBp);

        FabricAuditFixesRegressionTest.TestExecutionContext sharedCtx =
                new FabricAuditFixesRegressionTest.TestExecutionContext(500, 100);
        JitExecState state = new JitExecState();
        state.reset(500, 100, false);
        state.baseSource = baseSrc;
        state.executionContext = sharedCtx;
        state.runtimeHost = mgr;
        state.matLevel = level;

        long fastBefore = mgr.macroTemplateFastDispatches();
        for (int i = 0; i < 5; i++) {
            CommandDispatchRuntimeOps.invokeTemplateAction(
                    state, level, linked, false, new Object[]{42, "hit"}, List.of("val", "lbl"));
            assertTrue(state.lastSuccess);
            assertEquals(42, state.lastResult);
            assertEquals("42:hit", lastArg.get());
        }
        assertEquals(5, customCalls.get());
        assertEquals(fastBefore + 5, mgr.macroTemplateFastDispatches(),
                "Cached per-site template dispatches MUST increment macroTemplateFastDispatches()");
    }

    @Test
    void scoreSlotCacheUsesO1SlotGenTaggingAndScrubsRefsOnEpochBump() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ServerScoreboard sb = new ServerScoreboard(srv);
        Objective obj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
        net.minecraft.world.scores.Score sc = new net.minecraft.world.scores.Score();
        net.minecraft.world.scores.ScoreHolder holder = net.minecraft.world.scores.ScoreHolder.forNameOnly("#p");

        com.mcfjit.runtime.ScoreSlotTable<ServerScoreboard, net.minecraft.world.scores.ScoreHolder, Objective, net.minecraft.world.scores.Score> cache =
                mgr.caches().scoreCache();
        cache.ensureValid(sb, 1L);
        cache.put("#p", "pts", holder, obj, sc, false, false);
        int slotIdx = cache.findSlot("#p", "pts");
        assertTrue(slotIdx >= 0);
        assertSame(obj, cache.getObjectiveFast(sb, "pts", ServerScoreboard::getObjective));

        // Same-scoreboard gen bump invalidates logical lookups in O(1) WITHOUT zeroing the backing array!
        cache.ensureValid(sb, 2L);
        assertEquals(-1, cache.findSlot("#p", "pts"), "Stale slotGen entry MUST miss after gen bump");
        assertNotNull(cache.scoreAt(slotIdx), "O(1) gen bump must NOT run full Arrays.fill on every entity death");

        // Re-populating at gen=2 works cleanly
        cache.put("#p", "pts", holder, obj, sc, false, false);
        assertEquals(slotIdx, cache.findSlot("#p", "pts"));

        // cacheEpoch bump (clearScoreCache / objective removal / reload) MUST scrub all strong refs!
        mgr.caches().clearScoreCache();
        assertNull(cache.scoreAt(slotIdx));
        assertNull(cache.holderNameAt(slotIdx));
        assertNull(cache.objectiveAt(slotIdx));
    }

    private static final class StubReloadableServer extends DedicatedServer {
        StubReloadableServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }
        //? if >=1.20.5 {
        @Override
        public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(
                    net.minecraft.core.RegistryAccess.EMPTY);
        }
        //? } else {
        //@Override
        //public net.minecraft.world.level.storage.loot.LootDataManager getLootData() {
        //    return new net.minecraft.world.level.storage.loot.LootDataManager();
        //}
        //? }
    }

    @Test
    void evalDecodedPredicateSkipsPushVisitedElementHashCodeForLeafWhileCyclicNamedPredicateStillTracksVisited() {
        MinecraftServer regServer = alloc(StubReloadableServer.class);
        serversToClean.add(regServer);
        FabricAuditFixesRegressionTest.UnloadedGuardServerLevel level =
                alloc(FabricAuditFixesRegressionTest.UnloadedGuardServerLevel.class);
        level.stubServer = regServer;

        AtomicInteger hashCodeCalls = new AtomicInteger(0);
        LootItemCondition spyLeaf = (LootItemCondition) java.lang.reflect.Proxy.newProxyInstance(
                LootItemCondition.class.getClassLoader(),
                new Class<?>[]{LootItemCondition.class},
                (proxy, method, args) -> {
                    if ("hashCode".equals(method.getName())) {
                        hashCodeCalls.incrementAndGet();
                        return 12345;
                    }
                    if ("test".equals(method.getName())) {
                        return Boolean.TRUE;
                    }
                    if ("equals".equals(method.getName())) {
                        return proxy == args[0];
                    }
                    return null;
                });

        JitExecState st = new JitExecState();
        // P1-B5: Unknown/custom or composite LootItemCondition (!isNonRecursiveLeaf) MUST track visited
        // in evalDecodedPredicate so cyclic ConditionReference graphs cannot stack-overflow!
        assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(
                st, level, null, 0, 64, 0, spyLeaf));
        assertTrue(hashCodeCalls.get() > 0,
                "P1-B5: Non-leaf/custom LootItemCondition MUST track visited in evalDecodedPredicate");

        // Standard Vanilla leaves AND provably acyclic composites of standard leaves are classified non-recursive
        // (skipping pushVisitedElement / EntityPredicate.hashCode()), while composites containing custom/reference
        // conditions or unknown subclasses stay conservatively visited-tracked!
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(new WeatherCheck(Optional.of(true), Optional.empty())));
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(LootItemRandomChanceCondition.randomChance(0.5f).build()));
        assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(spyLeaf));
        LootItemCondition acyclicComposite = AllOfCondition.allOf(
                () -> new WeatherCheck(Optional.of(true), Optional.empty())).build();
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(acyclicComposite),
                "Acyclic composite built solely from standard Vanilla leaves is proven non-recursive");
        LootItemCondition compositeWithCustom = AllOfCondition.allOf(() -> spyLeaf).build();
        assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(compositeWithCustom),
                "Composite conditions containing custom/ConditionReference terms MUST remain visited-tracked");
        assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(spyLeaf),
                "Unknown/custom LootItemCondition subclasses must conservatively remain visited-tracked in evalPredicateById");
    }

    private static final class StubTagBatchLevel extends FabricAuditFixesRegressionTest.UnloadedGuardServerLevel {
        net.minecraft.world.level.gamerules.GameRules rules;

        @Override
        public net.minecraft.world.level.gamerules.GameRules getGameRules() {
            return rules;
        }
    }

    @Test
    void tryExecuteTagBatchReusesSingleStateAndSenderWhileIsolatingReturnsAndFallback() {
        MinecraftServer srv = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ServerScoreboard sb = new ServerScoreboard(srv);
        sb.addObjective("t", ObjectiveCriteria.DUMMY, Component.literal("t"),
                ObjectiveCriteria.RenderType.INTEGER, true, null);
        StubTagBatchLevel level = alloc(StubTagBatchLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        //? if >=1.21.4 {
        level.rules = new net.minecraft.world.level.gamerules.GameRules(
                net.minecraft.world.flag.FeatureFlags.VANILLA_SET);
        //? } else {
        //level.rules = new net.minecraft.world.level.gamerules.GameRules();
        //? }

        ResourceId idA = ResourceId.parse("tickbatch:a");
        ResourceId idCold = ResourceId.parse("tickbatch:cold");
        ResourceId idC = ResourceId.parse("tickbatch:c");
        IrPack pack = new com.mcfjit.ir.parser.McFunctionParser.PackSourceBuilder()
                .dummyObjective("t")
                .function("tickbatch:a", """
                        scoreboard players add #a t 10
                        return 99
                        """)
                .function("tickbatch:c", """
                        scoreboard players add #c t 20
                        """)
                .build();

        mgr.runtime().reload(
                com.mcfjit.runtime.LazyFunctionProvider.fromStaticPack(pack),
                (id, isMacro, st, lv, ex, x, y, z, yaw, pitch, flags, args) -> {}
        );
        mgr.runtime().compileNow(idA, false);
        mgr.runtime().compileNow(idC, false);

        CommandFunction<CommandSourceStack> fnA = new net.minecraft.commands.functions.PlainTextFunction<>(
                McIds.parse("tickbatch:a"), List.of());
        CommandFunction<CommandSourceStack> fnCold = new net.minecraft.commands.functions.PlainTextFunction<>(
                McIds.parse("tickbatch:cold"), List.of());
        CommandFunction<CommandSourceStack> fnC = new net.minecraft.commands.functions.PlainTextFunction<>(
                McIds.parse("tickbatch:c"), List.of());

        CommandSourceStack sender = makeSource(level, srv, CommandSource.NULL, true);
        AtomicInteger senderCalls = new AtomicInteger();
        List<ResourceId> vanillaFallbacks = new ArrayList<>();
        AtomicBoolean bypassConsumedDuringFallback = new AtomicBoolean(false);

        boolean handled = mgr.tryExecuteTagBatch(
                List.of(fnA, fnCold, fnC),
                () -> {
                    senderCalls.incrementAndGet();
                    return sender;
                },
                (fn, src) -> {
                    vanillaFallbacks.add(McIds.toResourceId(fn.id()));
                    bypassConsumedDuringFallback.set(mgr.consumeBypassVanillaExecute(fn));
                },
                net.minecraft.util.profiling.InactiveProfiler.INSTANCE,
                "minecraft:tick"
        );

        assertTrue(handled, "Batch of >=2 tag members must be handled by tryExecuteTagBatch");
        assertEquals(1, senderCalls.get(),
                "Immutable CommandSourceStack must be obtained ONCE when world spawn is unchanged");
        assertEquals(10, ScoreRuntimeOps.getNamedScore(level, "#a", "t"),
                "First compiled tick member must execute");
        assertEquals(20, ScoreRuntimeOps.getNamedScore(level, "#c", "t"),
                "Third compiled tick member must still execute after member 1 returned 99");
        assertEquals(List.of(idCold), vanillaFallbacks,
                "Uncompiled middle member must fall back cleanly to Vanilla without double-executing JIT members");
        assertTrue(bypassConsumedDuringFallback.get(),
                "Surgical one-shot bypass must be active for the Vanilla fallback member");
        assertFalse(mgr.consumeBypassVanillaExecute(fnCold),
                "Surgical one-shot bypass must clear immediately after consumption");
    }
}
