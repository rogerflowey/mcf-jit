package com.mcfjit.fabric12111;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import com.mojang.brigadier.tree.LiteralCommandNode;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
//? }
import net.minecraft.commands.arguments.*;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.SwizzleArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.Frame;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Wave-2 Arch v2 integration suite for {@code mc26/:fabric} across MC 26.1.2 / 26.3 / 26.4.1:
 * <ol>
 *   <li>{@link Mc26ArgUnpacker} + {@link Mc26FunctionLifter} + {@link BrigadierToIrLifter} zero-reparse
 *       lifting of real MC 26.x {@link PlainTextFunction#entries()} + unknown/modded fail-closed</li>
 *   <li>Packrat Tier-4 parametric &amp; structural macro lifting on real MC 26.x commands</li>
 *   <li>{@link CommandDispatchRuntimeOps#invokeVanillaAction} + {@link CommandDispatchRuntimeOps#invokeTemplateAction}
 *       on shared {@link ExecutionContext} with watermark draining, reusable zero-alloc callbacks,
 *       injection-guard single-call fallback, and {@code baseSource} permission/name/silent preservation</li>
 *   <li>{@link CommandDispatchRuntimeOps#invokeHeapQueueFallback} ADR-3 stack-depth trampoline</li>
 *   <li>{@link PredicateRuntimeBridge#evalDecodedPredicate} with {@code state.lootContext} passthrough</li>
 *   <li>{@code MixinServerFunctionManager} re-entrant queueing guard ({@code CURRENT_EXECUTION_CONTEXT != null})</li>
 *   <li>ADR-3 #6 {@code ObjectiveKind} deoptimization, ADR-7 zero singleplayer leakage,
 *       plain-function-with-macro-args slot routing, and {@code ScoreSlotCache} stale ref scrubbing</li>
 * </ol>
 */
class ArchV2FabricIntegrationTest {

    private static Unsafe UNSAFE;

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
        ServerJitManager.shutdown(null);
        CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(null);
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

    private static Object getField(Object target, Class<?> declaring, String name) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            return f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static final class StubLevel extends ServerLevel {
        boolean raining;
        boolean thundering;
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public boolean isRaining() { return raining; }
        @Override public boolean isThundering() { return thundering; }
        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public net.minecraft.world.level.gamerules.GameRules getGameRules() { return null; }
        @Override public net.minecraft.util.RandomSource getRandom() { return net.minecraft.util.RandomSource.create(42L); }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static final class RegistryStubServer extends DedicatedServer {
        RegistryStubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(RegistryAccess.EMPTY);
        }
    }

    /** Custom modded ArgumentType unknown to Mc26ArgUnpacker (must fail closed with ArgSpanKind.UNKNOWN!). */
    private static final class ModdedCustomArg implements ArgumentType<String> {
        @Override
        public String parse(StringReader reader) {
            return reader.readUnquotedString();
        }
    }

    private static CommandSourceStack makeBaseSource(
            ServerLevel level,
            MinecraftServer server,
            CommandSource sink,
            PermissionSet perms,
            boolean silent,
            String name
    ) {
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                sink,
                new Vec3(10.0, 64.0, -5.0),
                new Vec2(15.0f, 90.0f),
                level,
                perms,
                Component.literal(name),
                server
        );
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        sink,
        //        new Vec3(10.0, 64.0, -5.0),
        //        new Vec2(15.0f, 90.0f),
        //        level,
        //        perms,
        //        name,
        //        Component.literal(name),
        //        server,
        //        null
        //);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    /** Builds a real MC 26.x Brigadier CommandDispatcher exercising Vanilla argument types + custom modded command. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <S> CommandDispatcher<S> buildMc26Dispatcher(
            AtomicReference<CommandSourceStack> observedSource,
            AtomicInteger observedValue,
            AtomicInteger observedCount
    ) {
        CommandDispatcher<S> d = new CommandDispatcher<>();

        // scoreboard players set|add|remove|operation
        d.register(LiteralArgumentBuilder.<S>literal("scoreboard")
                .then(LiteralArgumentBuilder.<S>literal("players")
                        .then(LiteralArgumentBuilder.<S>literal("set")
                                .then(RequiredArgumentBuilder.<S, ScoreHolderArgument.Result>argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(RequiredArgumentBuilder.<S, String>argument("objective", ObjectiveArgument.objective())
                                                .then(RequiredArgumentBuilder.<S, Integer>argument("score", IntegerArgumentType.integer())
                                                        .executes(ctx -> {
                                                            if (observedSource != null && ctx.getSource() instanceof CommandSourceStack css) {
                                                                observedSource.set(css);
                                                            }
                                                            int v = IntegerArgumentType.getInteger(ctx, "score");
                                                            if (observedValue != null) observedValue.set(v);
                                                            if (observedCount != null) observedCount.incrementAndGet();
                                                            return v;
                                                        })))))
                        .then(LiteralArgumentBuilder.<S>literal("add")
                                .then(RequiredArgumentBuilder.<S, ScoreHolderArgument.Result>argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(RequiredArgumentBuilder.<S, String>argument("objective", ObjectiveArgument.objective())
                                                .then(RequiredArgumentBuilder.<S, Integer>argument("score", IntegerArgumentType.integer(0))
                                                        .executes(ctx -> {
                                                            int v = IntegerArgumentType.getInteger(ctx, "score");
                                                            if (observedValue != null) observedValue.addAndGet(v);
                                                            if (observedCount != null) observedCount.incrementAndGet();
                                                            return v;
                                                        })))))
                        .then(LiteralArgumentBuilder.<S>literal("operation")
                                .then(RequiredArgumentBuilder.<S, ScoreHolderArgument.Result>argument("targets", ScoreHolderArgument.scoreHolders())
                                        .then(RequiredArgumentBuilder.<S, String>argument("targetObjective", ObjectiveArgument.objective())
                                                .then(RequiredArgumentBuilder.<S, OperationArgument.Operation>argument("operation", OperationArgument.operation())
                                                        .then(RequiredArgumentBuilder.<S, ScoreHolderArgument.Result>argument("source", ScoreHolderArgument.scoreHolders())
                                                                .then(RequiredArgumentBuilder.<S, String>argument("sourceObjective", ObjectiveArgument.objective())
                                                                        .executes(ctx -> 1)))))))));

        // execute as|at|positioned|rotated|if score ... run <root>
        LiteralCommandNode<S> execNode = d.register(LiteralArgumentBuilder.<S>literal("execute"));
        d.register(LiteralArgumentBuilder.<S>literal("execute")
                .then(LiteralArgumentBuilder.<S>literal("run").redirect(d.getRoot()))
                .then(LiteralArgumentBuilder.<S>literal("as")
                        .then(RequiredArgumentBuilder.<S, net.minecraft.commands.arguments.selector.EntitySelector>argument("targets", EntityArgument.entities())
                                .fork(execNode, ctx -> List.of(ctx.getSource()))))
                .then(LiteralArgumentBuilder.<S>literal("at")
                        .then(RequiredArgumentBuilder.<S, net.minecraft.commands.arguments.selector.EntitySelector>argument("targets", EntityArgument.entities())
                                .fork(execNode, ctx -> List.of(ctx.getSource()))))
                .then(LiteralArgumentBuilder.<S>literal("positioned")
                        .then(RequiredArgumentBuilder.<S, net.minecraft.commands.arguments.coordinates.Coordinates>argument("pos", Vec3Argument.vec3())
                                .redirect(execNode)))
                .then(LiteralArgumentBuilder.<S>literal("rotated")
                        .then(RequiredArgumentBuilder.<S, net.minecraft.commands.arguments.coordinates.Coordinates>argument("rot", RotationArgument.rotation())
                                .redirect(execNode)))
                .then(LiteralArgumentBuilder.<S>literal("if")
                        .then(LiteralArgumentBuilder.<S>literal("score")
                                .then(RequiredArgumentBuilder.<S, ScoreHolderArgument.Result>argument("target", ScoreHolderArgument.scoreHolder())
                                        .then(RequiredArgumentBuilder.<S, String>argument("targetObjective", ObjectiveArgument.objective())
                                                .then(LiteralArgumentBuilder.<S>literal("matches")
                                                        .then(RequiredArgumentBuilder.<S, Object>argument("range", (ArgumentType) RangeArgument.intRange())
                                                                .fork(execNode, ctx -> List.of(ctx.getSource())))))))));

        // data modify storage <target> <targetPath> set value <value>
        d.register(LiteralArgumentBuilder.<S>literal("data")
                .then(LiteralArgumentBuilder.<S>literal("modify")
                        .then(LiteralArgumentBuilder.<S>literal("storage")
                                .then(RequiredArgumentBuilder.<S, Identifier>argument("target", IdentifierArgument.id())
                                        .then(RequiredArgumentBuilder.<S, NbtPathArgument.NbtPath>argument("targetPath", NbtPathArgument.nbtPath())
                                                .then(LiteralArgumentBuilder.<S>literal("set")
                                                        .then(LiteralArgumentBuilder.<S>literal("value")
                                                                .then(RequiredArgumentBuilder.<S, CompoundTag>argument("value", CompoundTagArgument.compoundTag())
                                                                        .executes(ctx -> 1)))))))));

        // Custom modded command with standard integer arg (parametric template works, lifts fail-closed to TEMPLATE_ACTION_CMD)
        d.register(LiteralArgumentBuilder.<S>literal("mymod_action")
                .then(RequiredArgumentBuilder.<S, Integer>argument("amount", IntegerArgumentType.integer())
                        .executes(ctx -> {
                            if (observedSource != null && ctx.getSource() instanceof CommandSourceStack css) {
                                observedSource.set(css);
                            }
                            int amt = IntegerArgumentType.getInteger(ctx, "amount");
                            if (observedValue != null) observedValue.set(amt);
                            if (observedCount != null) observedCount.incrementAndGet();
                            return amt;
                        })));

        // Custom modded command with unknown ArgumentType (MUST fail closed to VANILLA_ACTION_CMD / UNKNOWN span!)
        d.register(LiteralArgumentBuilder.<S>literal("mymod_unknown")
                .then(RequiredArgumentBuilder.<S, String>argument("payload", new ModdedCustomArg())
                        .executes(ctx -> {
                            if (observedSource != null && ctx.getSource() instanceof CommandSourceStack css) {
                                observedSource.set(css);
                            }
                            if (observedCount != null) observedCount.incrementAndGet();
                            return 77;
                        })));

        // Swizzle test command
        d.register(LiteralArgumentBuilder.<S>literal("swizzle_probe")
                .then(RequiredArgumentBuilder.<S, EnumSet<net.minecraft.core.Direction.Axis>>argument("axes", SwizzleArgument.swizzle())
                        .executes(ctx -> 1)));

        return d;
    }

    private static Object makeParseSource(CommandSourceStack css) {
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

    @SuppressWarnings("unchecked")
    private static <S> ContextChain<CommandSourceStack> parseChain(
            CommandDispatcher<S> dispatcher, S parseSrc, String cmd
    ) {
        ParseResults<S> pr = dispatcher.parse(cmd, parseSrc);
        assertTrue(pr.getExceptions().isEmpty(), "Failed to parse command '" + cmd + "': " + pr.getExceptions());
        ContextChain<S> chain = ContextChain.tryFlatten(pr.getContext().build(cmd))
                .orElseThrow(() -> new AssertionError("Failed to flatten ContextChain for: " + cmd));
        return (ContextChain<CommandSourceStack>) (ContextChain<?>) chain;
    }

    // =========================================================================
    // 1. Mc26ArgUnpacker + Mc26FunctionLifter (PlainTextFunction zero-reparse + modded fail-closed)
    // =========================================================================

    @Test
    void mc26ArgUnpackerAndBrigadierLifterLiftRealMc26PlainCommandsZeroReparse() {
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
        CommandSourceStack src = makeBaseSource(null, null, CommandSource.NULL, LevelBasedPermissionSet.GAMEMASTER, true, "Test");
        Object parseSrc = makeParseSource(src);
        CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(null, null, null);

        // Verify span classification on Vanilla vs unknown modded ArgumentType
        assertEquals(ArgSpanKind.ENTITY_SELECTOR, unpacker.classifyArgumentType(EntityArgument.entities()));
        assertEquals(ArgSpanKind.VEC3_OR_BLOCKPOS, unpacker.classifyArgumentType(Vec3Argument.vec3()));
        assertEquals(ArgSpanKind.VEC2_OR_ROT, unpacker.classifyArgumentType(RotationArgument.rotation()));
        assertEquals(ArgSpanKind.NBT_PATH, unpacker.classifyArgumentType(NbtPathArgument.nbtPath()));
        assertEquals(ArgSpanKind.COMPOUND_OR_NBT, unpacker.classifyArgumentType(CompoundTagArgument.compoundTag()));
        assertEquals(ArgSpanKind.SCALAR_SINGLE_WORD, unpacker.classifyArgumentType(SwizzleArgument.swizzle()));
        assertEquals(ArgSpanKind.UNKNOWN, unpacker.classifyArgumentType(new ModdedCustomArg()),
                "Unknown modded ArgumentType MUST classify as ArgSpanKind.UNKNOWN (fail-closed!)");

        // Build real Vanilla PlainTextFunction with BuildContexts.Unbound entries
        String[] cmds = {
                "scoreboard players set #a obj 10",
                "scoreboard players operation #a obj += #b obj",
                "execute if score #a obj matches 1..10 run scoreboard players set #ok obj 1",
                "execute as @e[type=marker,tag=t] at @s positioned ~1 ~2 ~3 rotated ~15 0 run scoreboard players set #moved obj 1",
                "data modify storage demo:s nested.val set value {k:1}",
                "mymod_unknown secret_token"
        };
        List<UnboundEntryAction<CommandSourceStack>> unboundEntries = new ArrayList<>();
        for (String cmd : cmds) {
            ContextChain<CommandSourceStack> chain = parseChain(dispatcher, parseSrc, cmd);
            unboundEntries.add(new BuildContexts.Unbound<>(cmd, chain));
        }
        PlainTextFunction<CommandSourceStack> ptf = new PlainTextFunction<>(
                Identifier.fromNamespaceAndPath("demo", "plain_brigadier"), unboundEntries);

        BrigadierToIrLifter.LiftOptions opts = new BrigadierToIrLifter.LiftOptions(
                Map.of("obj", ObjectiveKind.DUMMY), null, JsonPredicateLowerer.DEFAULT);
        IrFunction ir = Mc26FunctionLifter.liftPlainTextFunction(ResourceId.parse("demo:plain_brigadier"), ptf, unpacker, opts);

        assertEquals(FunctionKind.PLAIN, ir.kind());
        List<IrOp> ops = ir.body().ops();
        assertEquals(6, ops.size(), "Expected all 6 commands lifted");

        // Op 0: native WriteState for scoreboard players set #a obj 10
        IrOp.WriteState ws0 = assertInstanceOf(IrOp.WriteState.class, ops.get(0));
        StateLoc.Score sc0 = assertInstanceOf(StateLoc.Score.class, ws0.target());
        assertEquals("obj", sc0.slot().objective());
        assertEquals(new com.mcfjit.ir.model.ScoreHolder.Named("#a"), sc0.slot().holder());
        assertEquals(10, ((Expr.Const) ws0.value()).value());

        // Op 1: native WriteState (#a = #a + #b) for scoreboard players operation +=
        assertInstanceOf(IrOp.WriteState.class, ops.get(1));

        // Op 2: native If guard with InRange(1..10)
        IrOp.If ifOp = assertInstanceOf(IrOp.If.class, ops.get(2));
        assertFalse(ifOp.thenBody().isEmpty());

        // Op 3: native ForEachEntity(@e[type=marker,tag=t]) with CtxUpdate(positioned ~1 ~2 ~3, rotated ~15 0)
        IrOp.ForEachEntity fe = assertInstanceOf(IrOp.ForEachEntity.class, ops.get(3));
        assertEquals(SelectorPlan.SelectorBase.ALL_ENTITIES, fe.selector().base());
        assertTrue(fe.selector().requiredTags().contains("t"));

        // Op 4: native Intrinsic(STORAGE_ACCESS)
        IrOp.Intrinsic stIntr = assertInstanceOf(IrOp.Intrinsic.class, ops.get(4));
        assertSame(OpRegistry.STORAGE_ACCESS, stIntr.desc());

        // Op 5: unrecognized modded command MUST fail closed to VANILLA_ACTION_CMD carrying exact original UnboundEntryAction!
        IrOp.Intrinsic moddedIntr = assertInstanceOf(IrOp.Intrinsic.class, ops.get(5));
        assertSame(OpRegistry.VANILLA_ACTION_CMD, moddedIntr.desc());
        VanillaCommandPayload payload = assertInstanceOf(VanillaCommandPayload.class,
                ((Expr.Const) moddedIntr.args().get(0)).value());
        assertSame(unboundEntries.get(5), payload.originalUnboundAction(),
                "Fail-closed VANILLA_ACTION_CMD MUST preserve exact original UnboundEntryAction (zero re-parse!)");
        assertEquals("mymod_unknown secret_token", payload.rawCommand());
        assertFalse(payload.isTemplate());
    }

    // =========================================================================
    // 2. Packrat Tier-4 Parametric & Structural Macros on Real MC 26.x Commands
    // =========================================================================

    private static <S> SpineStageExtractor.ExtractedSpine<S> extractMc26Spine(
            CommandDispatcher<S> dispatcher,
            String template,
            Map<String, String> sample,
            S parseSrc,
            Mc26ArgUnpacker unpacker
    ) {
        BrigadierIncrementalMacroEngine<S> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        var tpl = StringTemplateParser.parse(template);
        var exp = TemplateEditBuilder.expandInitial(tpl, sample);
        assertNotNull(exp);
        var input = new CommandTrackedInput<>(
                exp.expandedText(), parseSrc, unpacker.permissionCacheKey(parseSrc), engine.maxRedirectDepth());
        var pstate = new IncrementalParseState<>(input, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(pstate));
        var plan = SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), pstate.trace(), pstate.memoTable(), exp);
        assertNotNull(plan);
        return SpineStageExtractor.extract(plan, tpl, exp, unpacker, parseSrc);
    }

    @Test
    void packratTier4LiftsParametricModdedAndStructuralMc26Macros() {
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
        CommandSourceStack src = makeBaseSource(null, null, CommandSource.NULL, LevelBasedPermissionSet.GAMEMASTER, true, "Test");
        Object parseSrc = makeParseSource(src);
        AtomicInteger observedVal = new AtomicInteger(0);
        AtomicInteger observedCount = new AtomicInteger(0);
        CommandDispatcher<Object> dispatcher = buildMc26Dispatcher(null, observedVal, observedCount);

        // 1. Parametric macro: `mymod_action $(amt)` -> extracts & lifts into TEMPLATE_ACTION_CMD with ParameterizedChainBlueprint!
        var paramSpine = extractMc26Spine(dispatcher, "mymod_action $(amt)", Map.of("amt", "10"), parseSrc, unpacker);
        assertNotNull(paramSpine, "Parametric modded command with standard int arg must extract cleanly");

        var lifted = new BrigadierToIrLifter().liftExtractedSpine(
                ResourceId.parse("demo:param_macro"),
                paramSpine,
                1,
                unpacker,
                new BrigadierToIrLifter.LiftOptions(Map.of(), null, JsonPredicateLowerer.DEFAULT));
        assertNotNull(lifted);
        IrFunction macroIr = lifted.irFunction();
        assertEquals(FunctionKind.STRUCTURED_MACRO, macroIr.kind());
        IrOp.Intrinsic tmplIntr = assertInstanceOf(IrOp.Intrinsic.class, macroIr.body().ops().get(0));
        assertSame(OpRegistry.TEMPLATE_ACTION_CMD, tmplIntr.desc());
        assertInstanceOf(ParameterizedChainBlueprint.class, ((Expr.Const) tmplIntr.args().get(0)).value());

        // 2. Unknown modded ArgumentType in macro template STILL extracts universally via OpaqueArgumentRule + PARSED_VALUE!
        var unknownSpine = extractMc26Spine(dispatcher, "mymod_unknown $(tok)", Map.of("tok", "abc"), parseSrc, unpacker);
        assertNotNull(unknownSpine, "Universal Packrat OpaqueArgumentRule must handle modded ArgumentType cleanly");

        // 3. Structural macro: `scoreboard players $(op) #x obj $(val)` -> specializes BOTH `set` and `add`!
        BrigadierIncrementalMacroEngine<Object> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        var structLine = engine.compileLine("scoreboard players $(op) #x obj $(val)");
        assertTrue(structLine.instantiate(parseSrc, Map.of("op", "set", "val", 25)).succeeded());
        assertTrue(structLine.instantiate(parseSrc, Map.of("op", "add", "val", 17)).succeeded());
        assertTrue(structLine.instantiate(parseSrc, Map.of("op", "set", "val", 99)).succeeded());
    }

    // =========================================================================
    // 3. invokeVanillaAction + invokeTemplateAction: Shared ExecutionContext,
    //    Watermark Drain, Reusable Callbacks, Injection Guard Fallback, baseSource
    // =========================================================================

    @Test
    void invokeVanillaActionAndTemplateActionPreserveBaseSourceWatermarkAndHandleInjectionGuard() {
        AtomicReference<CommandSourceStack> observedSource = new AtomicReference<>();
        AtomicInteger observedVal = new AtomicInteger(0);
        AtomicInteger observedCount = new AtomicInteger(0);
        CommandDispatcher<CommandSourceStack> dispatcher = buildMc26Dispatcher(observedSource, observedVal, observedCount);

        CommandSource customSink = new CommandSource() {
            @Override public void sendSystemMessage(Component msg) {}
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        CommandSourceStack baseSource = makeBaseSource(
                null, null, customSink, LevelBasedPermissionSet.OWNER, false, "CustomOperator");

        // Shared ExecutionContext with a pre-existing sentinel entry below watermark
        ExecutionContext<CommandSourceStack> sharedCtx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
        AtomicBoolean sentinelRan = new AtomicBoolean(false);
        Frame outerFrame = new Frame(0, CommandResultCallback.EMPTY, () -> {});
        sharedCtx.queueNext(new CommandQueueEntry<>(outerFrame, (ctx, f) -> sentinelRan.set(true)));

        JitExecState state = new JitExecState();
        state.reset(100, 100, false);
        state.baseSource = baseSource;
        state.executionContext = sharedCtx;
        state.matX = 10.0; state.matY = 64.0; state.matZ = -5.0;
        state.matYaw = 90.0f; state.matPitch = 15.0f;

        // 1. invokeVanillaAction with pre-parsed BuildContexts.Unbound (modded command via watermark direct-leaf)
        String cmd = "mymod_action 123";
        ContextChain<CommandSourceStack> chain = parseChain(dispatcher, baseSource, cmd);
        BuildContexts.Unbound<CommandSourceStack> unbound = new BuildContexts.Unbound<>(cmd, chain);
        VanillaCommandPayload vanillaPayload = VanillaCommandPayload.forPlain(unbound, chain, cmd);

        CommandDispatchRuntimeOps.invokeVanillaAction(state, null, vanillaPayload, false);

        assertTrue(state.lastSuccess, "invokeVanillaAction must capture success");
        assertEquals(123, state.lastResult, "invokeVanillaAction must capture exact command result");
        assertEquals(123, observedVal.get());
        assertEquals(1, observedCount.get());
        assertFalse(sentinelRan.get(), "Watermark drain MUST NOT execute enclosing queue entries below watermark!");
        assertNotNull(observedSource.get());
        assertEquals(LevelBasedPermissionSet.OWNER, observedSource.get().permissions(),
                "deriveSourceFromBase MUST preserve baseSource permissions!");
        assertFalse(observedSource.get().isSilent(), "deriveSourceFromBase MUST preserve non-silent flag!");
        assertEquals("CustomOperator", observedSource.get().getTextName(),
                "deriveSourceFromBase MUST preserve sender name!");

        // Verify zero-alloc callback reuse across consecutive ExecutionContext calls (via UnboundEntryAction)!
        CommandDispatchRuntimeOps.invokeVanillaAction(state, null, unbound, false);
        assertEquals(2, observedCount.get());
        Object cbAfterFirst = state.reusableResultCallback;
        Object ctrlAfterFirst = state.reusableFrameControl;
        assertNotNull(cbAfterFirst);
        assertNotNull(ctrlAfterFirst);

        CommandDispatchRuntimeOps.invokeVanillaAction(state, null, unbound, false);
        assertEquals(3, observedCount.get());
        assertSame(cbAfterFirst, state.reusableResultCallback, "ReusableStepCallback MUST be reused without reallocation");
        assertSame(ctrlAfterFirst, state.reusableFrameControl, "ReusableReturnControl MUST be reused without reallocation");

        // 2. invokeTemplateAction fast path (binds macro arg directly via Packrat ParameterizedChainBlueprint)
        var tmplSpine = extractMc26Spine(dispatcher, "mymod_action $(amt)", Map.of("amt", "1"), baseSource, Mc26ArgUnpacker.DEFAULT);
        ParameterizedChainBlueprint<CommandSourceStack> tmplBp = ParameterizedChainBlueprint.tryCreate(tmplSpine.stages());
        assertNotNull(tmplBp);

        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, null, tmplBp, false, new Object[]{456}, List.of("amt"));

        assertTrue(state.lastSuccess);
        assertEquals(456, state.lastResult);
        assertEquals(456, observedVal.get());
        assertEquals(4, observedCount.get());
        assertFalse(sentinelRan.get(), "Template action watermark drain MUST still leave outer sentinel queued!");
        assertSame(cbAfterFirst, state.reusableResultCallback, "ReusableStepCallback MUST be reused without reallocation");
        assertSame(ctrlAfterFirst, state.reusableFrameControl, "ReusableReturnControl MUST be reused without reallocation");

        // 3. invokeTemplateAction raw fallback with injection token ("999 extra_token") without live server fails closed cleanly!
        state.lastSuccess = true;
        state.lastResult = 999;
        CommandDispatchRuntimeOps.invokeTemplateAction(
                state, null, "mymod_action $(amt)", false, new Object[]{"999 extra_token"}, List.of("amt"));
        assertFalse(state.lastSuccess, "Injection-guard fallback without live server fails closed cleanly");
        assertEquals(0, state.lastResult);
        assertEquals(4, observedCount.get(), "Injection-guard trip must NOT execute template with corrupted token");

        // Drain outer sharedCtx normally -> sentinel now executes!
        sharedCtx.runCommandQueue();
        assertTrue(sentinelRan.get(), "Outer queued command below watermark must remain intact and run afterward");
        sharedCtx.close();
    }

    // =========================================================================
    // 4. invokeHeapQueueFallback (ADR-3 Stack-Depth Trampoline)
    // =========================================================================

    @Test
    void invokeHeapQueueFallbackQueuesCalleeOnSharedExecutionContextAndDrainsToWatermark() {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        AtomicInteger calleeRuns = new AtomicInteger(0);
        AtomicReference<CommandSourceStack> seenSource = new AtomicReference<>();
        Identifier targetId = Identifier.fromNamespaceAndPath("demo", "heap_target");
        UnboundEntryAction<CommandSourceStack> entry = (source, ctx, frame) -> {
            calleeRuns.incrementAndGet();
            seenSource.set(source);
            frame.returnSuccess(77);
            frame.discard();
        };
        PlainTextFunction<CommandSourceStack> targetFn = new PlainTextFunction<>(targetId, List.of(entry));

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(targetId, targetFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(fakeLib);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = dummyServer;
        CommandSourceStack baseSource = makeBaseSource(
                level, dummyServer, CommandSource.NULL, LevelBasedPermissionSet.OWNER, false, "HeapSender");

        ExecutionContext<CommandSourceStack> sharedCtx = new ExecutionContext<>(50, 50, InactiveProfiler.INSTANCE);
        AtomicBoolean outerSentinelRan = new AtomicBoolean(false);
        sharedCtx.queueNext(new CommandQueueEntry<>(
                new Frame(0, CommandResultCallback.EMPTY, () -> {}),
                (ctx, f) -> outerSentinelRan.set(true)));

        JitExecState state = mgr.borrowState(level, baseSource, sharedCtx);
        try {
            state.callDepth = state.safeStackDepth;
            assertTrue(mgr.isAtSafeStackDepthCap(), "isAtSafeStackDepthCap MUST report true at safeStackDepth");

            CommandDispatchRuntimeOps.invokeHeapQueueFallback(
                    state,
                    new Callee.Direct(ResourceId.parse("demo:heap_target")),
                    level, null, 10.0, 64.0, -5.0, 90.0f, 15.0f, 0, null);

            assertEquals(1, calleeRuns.get(), "Heap queue trampoline must execute target function via CallFunction");
            assertTrue(state.hasReturned, "Heap queue trampoline must propagate callee return");
            assertTrue(state.returnSuccess);
            assertEquals(77, state.returnValue);
            assertFalse(outerSentinelRan.get(), "Watermark drain must NOT drain outer queued entries!");
            assertNotNull(seenSource.get());
            assertEquals(LevelBasedPermissionSet.OWNER, seenSource.get().permissions());
            assertEquals("HeapSender", seenSource.get().getTextName());
            assertTrue(state.remainingQuota < 50, "CallFunction entry must deduct quota");
        } finally {
            mgr.releaseState(state, sharedCtx);
        }

        // Scrub verification after releaseState!
        assertNull(state.baseSource, "releaseState MUST scrub baseSource");
        assertNull(state.executionContext, "releaseState MUST scrub executionContext");
        assertNull(state.runtimeHost, "releaseState MUST scrub runtimeHost");

        sharedCtx.runCommandQueue();
        assertTrue(outerSentinelRan.get());
        sharedCtx.close();
    }

    // =========================================================================
    // 5. evalDecodedPredicate (ADR-8 LootContext Passthrough & Command Fallback)
    // =========================================================================

    @Test
    void evalDecodedPredicateUsesLootContextPassthroughAndCommandFallback() {
        StubLevel level = alloc(StubLevel.class);
        level.stubServer = alloc(RegistryStubServer.class);
        JitExecState state = new JitExecState();

        // 1. LootContext passthrough: custom LootItemCondition receives the EXACT LootContext instance on state.lootContext!
        LootContext sentinelCtx = alloc(LootContext.class);
        AtomicReference<LootContext> receivedCtx = new AtomicReference<>();
        LootItemCondition spyCondition = (LootItemCondition) java.lang.reflect.Proxy.newProxyInstance(
                LootItemCondition.class.getClassLoader(),
                new Class<?>[]{LootItemCondition.class},
                (proxy, method, args) -> {
                    if ("test".equals(method.getName()) && args != null && args.length == 1) {
                        LootContext ctx = (LootContext) args[0];
                        receivedCtx.set(ctx);
                        return ctx == sentinelCtx;
                    }
                    if ("codec".equals(method.getName())) return WeatherCheck.MAP_CODEC;
                    return null;
                });

        state.lootContext = sentinelCtx;
        assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(
                state, null, null, 0, 64, 0, spyCondition));
        assertSame(sentinelCtx, receivedCtx.get(), "evalDecodedPredicate MUST pass state.lootContext directly!");

        // 2. Command mode (state.lootContext == null): constructs command LootContext from level & evaluates WeatherCheck!
        state.lootContext = null;
        WeatherCheck rainCheck = new WeatherCheck(Optional.of(true), Optional.empty());
        level.raining = false;
        assertFalse(PredicateRuntimeBridge.evalDecodedPredicate(
                state, level, null, 0, 64, 0, rainCheck));
        level.raining = true;
        assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(
                state, level, null, 0, 64, 0, rainCheck));
    }

    // =========================================================================
    // 6. MixinServerFunctionManager Re-Entrant Queueing Guard
    // =========================================================================

    @Test
    void mixinServerFunctionManagerReentrantGuardSkipsSyncInterceptWhenExecutionContextActive() {
        MinecraftServer dummyServer = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(dummyServer);

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = dummyServer;
        CommandSourceStack source = makeBaseSource(
                level, dummyServer, CommandSource.NULL, LevelBasedPermissionSet.GAMEMASTER, true, "Server");

        PlainTextFunction<CommandSourceStack> emptyFn = new PlainTextFunction<>(
                Identifier.fromNamespaceAndPath("demo", "reentrant_fn"), List.of());

        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(emptyFn.id(), emptyFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        mgr.onReload(fakeLib);

        // Compile the function so it WOULD execute in JIT if intercepted!
        mgr.runtime().compileNow(ResourceId.parse("demo:reentrant_fn"), false);
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED,
                mgr.runtime().tierOf(ResourceId.parse("demo:reentrant_fn"), false));

        // 1. With active CURRENT_EXECUTION_CONTEXT -> MUST return false immediately (0 JIT entries)!
        ExecutionContext<CommandSourceStack> activeCtx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
        long entriesBefore = mgr.totalEntryInvocations();
        CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(activeCtx);
        try {
            assertFalse(ServerJitManager.tryExecuteServerFunctionManagerEntry(dummyServer, emptyFn, source),
                    "Active ExecutionContext MUST bypass synchronous JIT intercept so Vanilla queues onto active context!");
            assertEquals(entriesBefore, mgr.totalEntryInvocations());
        } finally {
            CommandDispatchRuntimeOps.setCurrentVanillaExecutionContext(null);
            activeCtx.close();
        }

        // 2. With NO active ExecutionContext -> intercepts and executes in JIT cleanly!
        assertTrue(ServerJitManager.tryExecuteServerFunctionManagerEntry(dummyServer, emptyFn, source),
                "Top-level call with no active ExecutionContext must execute via JIT");
        assertEquals(1L, mgr.jitEntryInvocations());
    }

    // =========================================================================
    // 7. ObjectiveKind Deopt + Zero Singleplayer Leakage + Plain-With-Args + ScoreSlotCache Scrub
    // =========================================================================

    @Test
    void objectiveKindDeoptZeroSingleplayerLeakagePlainWithArgsAndScoreSlotCacheScrub() {
        MinecraftServer serverA = alloc(DedicatedServer.class);
        MinecraftServer serverB = alloc(DedicatedServer.class);
        ServerJitManager mgrA = ServerJitManager.getOrCreate(serverA);
        ServerJitManager mgrB = ServerJitManager.getOrCreate(serverB);
        assertNotSame(mgrA, mgrB, "Each MinecraftServer MUST have its own isolated ServerJitManager");

        // 1. Compile a plain function on serverA, then trigger ADR-3 #6 ObjectiveKind assumption deoptimization!
        PlainTextFunction<CommandSourceStack> plainFn = new PlainTextFunction<>(
                Identifier.fromNamespaceAndPath("demo", "deopt_fn"), List.of());
        ServerFunctionLibrary fakeLib = alloc(ServerFunctionLibrary.class);
        setField(fakeLib, ServerFunctionLibrary.class, "functions", Map.of(plainFn.id(), plainFn));
        setField(fakeLib, ServerFunctionLibrary.class, "tags", Map.of());
        mgrA.onReload(fakeLib);

        ResourceId rid = ResourceId.parse("demo:deopt_fn");
        mgrA.runtime().compileNow(rid, false);
        long genBefore = mgrA.runtime().reloadGeneration();
        assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgrA.runtime().tierOf(rid, false));

        mgrA.invalidateScoreboardAssumptions("scoreboard_objective_changed");
        assertTrue(mgrA.runtime().reloadGeneration() > genBefore,
                "invalidateScoreboardAssumptions MUST advance active generation!");
        assertEquals(1, mgrA.assumptionInvalidationCount());
        assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgrA.runtime().tierOf(rid, false));

        // 2. PlainTextFunction called with non-null CompoundTag MUST route to plainSlots, NEVER macroSlots!
        StubLevel levelA = alloc(StubLevel.class);
        levelA.stubServer = serverA;
        CommandSourceStack srcA = makeBaseSource(
                levelA, serverA, CommandSource.NULL, LevelBasedPermissionSet.GAMEMASTER, true, "Server");
        mgrA.runtime().compileNow(rid, false);
        CompoundTag strayArgs = new CompoundTag();
        strayArgs.putInt("unused", 1);
        ExecOutcome out = mgrA.tryExecuteEntry(plainFn, srcA, strayArgs, CommandResultCallback.EMPTY);
        assertEquals(ExecOutcome.EXECUTED_OK, out);
        assertEquals(0, mgrA.runtime().macroSlotCount(),
                "PlainTextFunction called with macro args MUST NEVER poison macroSlots!");

        // 3. Server A disable & shutdown MUST NOT leak to Server B!
        mgrA.setEnabled(false);
        assertFalse(mgrA.isEnabled());
        assertTrue(mgrB.isEnabled(), "Disabling Server A MUST NOT disable Server B");
        assertTrue(mgrB.predicateFastPathProvider().isEnabled());

        ServerJitManager.shutdown(serverA);
        assertTrue(mgrA.isClosed());
        assertNull(ServerJitManager.getIfPresent(serverA));
        assertFalse(mgrB.isClosed(), "Shutting down Server A MUST NOT close Server B");
        assertSame(mgrB, ServerJitManager.getIfPresent(serverB));

        // 4. ScoreSlotTable.ensureValid MUST scrub all strong-ref arrays on scoreboard switch!
        com.mcfjit.runtime.ScoreSlotTable<ServerScoreboard, net.minecraft.world.scores.ScoreHolder, Objective, Score> cache =
                new com.mcfjit.runtime.ScoreSlotTable<>();
        ServerScoreboard sb1 = new ServerScoreboard(serverB);
        ServerScoreboard sb2 = new ServerScoreboard(serverB);
        Objective obj = sb1.addObjective("tmp", ObjectiveCriteria.DUMMY,
                Component.literal("tmp"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        Score sc = new Score();
        cache.ensureValid(sb1, 1L);
        cache.put("#h", "tmp", net.minecraft.world.scores.ScoreHolder.forNameOnly("#h"), obj, sc, false, false);
        cache.putObjective("tmp", obj, false, false);
        int slotIdx = cache.findSlot("#h", "tmp");
        assertTrue(slotIdx >= 0);
        int objIdx = cache.findObjectiveSlotOrAbsent("tmp");
        assertTrue(objIdx >= 0);
        assertSame(obj, cache.objectiveCacheAt(objIdx));

        // Switching scoreboard scrubs EVERY ref slot cleanly!
        cache.ensureValid(sb2, 2L);
        assertEquals(-1, cache.findSlot("#h", "tmp"));
        assertNull(cache.holderNameAt(slotIdx));
        assertNull(cache.objectiveNameAt(slotIdx));
        assertNull(cache.holderAt(slotIdx));
        assertNull(cache.objectiveAt(slotIdx));
        assertNull(cache.scoreAt(slotIdx));
        assertEquals(-1, cache.findObjectiveSlotOrAbsent("tmp"));
        cache.clearAll();
        assertFalse(cache.hasAnyRetainedRef());
    }

    // =========================================================================
    // 8. v0.4.0-alpha.2 Perf Regression Fixes (Fix 1A, 1B, 2, 3, 5A)
    // =========================================================================

    @Test
    void fineGrainedScoreboardDeoptAndClosureAsyncCostAndO1ScoreSlotCacheAndLeafPredicate() {
        // Fix 1A: fine-grained scoreboard deopt
        MinecraftServer srv = alloc(DedicatedServer.class);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        try {
            ResourceId fnA = ResourceId.parse("demo:uses_a");
            ResourceId fnB = ResourceId.parse("demo:uses_b");
            var parser = new com.mcfjit.ir.parser.McFunctionParser();
            IrPack pack = IrPack.builder()
                    .objectiveKind("a", ObjectiveKind.DUMMY)
                    .objectiveKind("b", ObjectiveKind.DUMMY)
                    .addFunction(parser.parseFunction(fnA, "scoreboard players set #x a 1",
                            Map.of("a", ObjectiveKind.DUMMY, "b", ObjectiveKind.DUMMY)))
                    .addFunction(parser.parseFunction(fnB, "scoreboard players set #y b 2",
                            Map.of("a", ObjectiveKind.DUMMY, "b", ObjectiveKind.DUMMY)))
                    .build();
            mgr.runtime().reload(com.mcfjit.runtime.LazyFunctionProvider.fromStaticPack(pack));
            mgr.runtime().compileNow(fnA, false);
            mgr.runtime().compileNow(fnB, false);

            mgr.invalidateScoreboardAssumptions("unused_obj", "test_unused");
            assertEquals(0, mgr.assumptionInvalidationCount());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnA, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnB, false));

            mgr.invalidateScoreboardAssumptions("a", "test_a");
            assertEquals(1, mgr.assumptionInvalidationCount());
            assertEquals(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK, mgr.runtime().tierOf(fnA, false));
            assertEquals(TieredCallSiteRuntime.Tier.TIER_1_COMPILED, mgr.runtime().tierOf(fnB, false));

            // Fix 1B: closure compile cost routes functions with sub-calls above async threshold
            int leafCost = Mc26FunctionLifter.estimateClosureCompileCost(null, List.of("scoreboard players set #x a 1"));
            int callerCost = Mc26FunctionLifter.estimateClosureCompileCost(null, List.of("execute as @a run function demo:sub"));
            assertTrue(leafCost <= ServerJitManager.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD);
            assertTrue(callerCost > ServerJitManager.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD);

            // Fix 3: O(1) ScoreSlotTable gen bump without Arrays.fill, full scrub on scoreboard switch/clearAll
            com.mcfjit.runtime.ScoreSlotTable<ServerScoreboard, net.minecraft.world.scores.ScoreHolder, Objective, Score> cache =
                    new com.mcfjit.runtime.ScoreSlotTable<>();
            ServerScoreboard sb = new ServerScoreboard(srv);
            Objective obj = sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            Score sc = new Score();
            cache.ensureValid(sb, 1L);
            cache.put("#p", "pts", net.minecraft.world.scores.ScoreHolder.forNameOnly("#p"), obj, sc, false, false);
            int idx = cache.findSlot("#p", "pts");
            assertTrue(idx >= 0);
            cache.ensureValid(sb, 2L);
            assertEquals(-1, cache.findSlot("#p", "pts"), "Stale slotGen MUST miss after gen bump");
            assertNotNull(cache.scoreAt(idx), "Same-scoreboard gen bump MUST be O(1) without full Arrays.fill");
            cache.clearAll();
            assertNull(cache.scoreAt(idx));

            // Fix 2: invokeTemplateAction per-site inline cache hits & records macroTemplateFastDispatches
            AtomicInteger fastCalls = new AtomicInteger(0);
            CommandDispatcher<CommandSourceStack> fastDisp = new CommandDispatcher<>();
            fastDisp.register(com.mojang.brigadier.builder.LiteralArgumentBuilder.<CommandSourceStack>literal("mymod_fast")
                    .then(com.mojang.brigadier.builder.RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("amt", IntegerArgumentType.integer(0, 1000))
                            .executes(ctx -> {
                                fastCalls.incrementAndGet();
                                return IntegerArgumentType.getInteger(ctx, "amt");
                            })));
            CommandSourceStack baseSrc = makeBaseSource(
                    null, null, CommandSource.NULL, LevelBasedPermissionSet.OWNER, true, "FastTest");
            var fastSpine = extractMc26Spine(fastDisp, "mymod_fast $(amt)", Map.of("amt", "1"), baseSrc, Mc26ArgUnpacker.DEFAULT);
            ParameterizedChainBlueprint<CommandSourceStack> fastBp = ParameterizedChainBlueprint.tryCreate(fastSpine.stages());
            assertNotNull(fastBp);
            Object linkedTpl = CommandDispatchRuntimeOps.linkConstPoolEntry(fastBp);
            ExecutionContext<CommandSourceStack> fastCtx = new ExecutionContext<>(100, 100, InactiveProfiler.INSTANCE);
            JitExecState fastState = new JitExecState();
            fastState.reset(100, 100, false);
            fastState.baseSource = baseSrc;
            fastState.executionContext = fastCtx;
            fastState.runtimeHost = mgr;
            long fastBefore = mgr.macroTemplateFastDispatches();
            for (int i = 0; i < 4; i++) {
                CommandDispatchRuntimeOps.invokeTemplateAction(
                        fastState, null, linkedTpl, false, new Object[]{77}, List.of("amt"));
                assertTrue(fastState.lastSuccess);
                assertEquals(77, fastState.lastResult);
            }
            assertEquals(4, fastCalls.get());
            assertEquals(fastBefore + 4, mgr.macroTemplateFastDispatches());
            fastCtx.close();

            // P1-B5: evalDecodedPredicate tracks visited on non-leaf conditions (push + pop = 2 hashCode calls)
            // while skipping pushVisitedElement only for proven isNonRecursiveLeaf conditions!
            StubLevel level = alloc(StubLevel.class);
            level.stubServer = alloc(RegistryStubServer.class);
            AtomicInteger hashCalls = new AtomicInteger(0);
            LootItemCondition spyNonLeaf = (LootItemCondition) java.lang.reflect.Proxy.newProxyInstance(
                    LootItemCondition.class.getClassLoader(),
                    new Class<?>[]{LootItemCondition.class},
                    (proxy, method, args) -> {
                        if ("hashCode".equals(method.getName())) {
                            hashCalls.incrementAndGet();
                            return 999;
                        }
                        if ("test".equals(method.getName())) return Boolean.TRUE;
                        if ("equals".equals(method.getName())) return proxy == args[0];
                        return null;
                    });
            JitExecState st = new JitExecState();
            assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(spyNonLeaf));
            assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(
                    st, level, null, 0, 64, 0, spyNonLeaf));
            assertEquals(2, hashCalls.get(),
                    "P1-B5: evalDecodedPredicate MUST call pushVisitedElement/popVisitedElement on non-leaf conditions");
            assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(new WeatherCheck(Optional.of(true), Optional.empty())));
        } finally {
            ServerJitManager.shutdown(srv);
        }
    }
}
