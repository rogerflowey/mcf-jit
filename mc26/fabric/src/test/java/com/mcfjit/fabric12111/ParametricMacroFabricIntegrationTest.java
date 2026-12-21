package com.mcfjit.fabric12111;

import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.fusion.ParameterizedChainBlueprint;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end MC 26.x Fabric integration tests for the 3-Layer Structured Macro architecture and Cleanups #1, #4b, #4c.
 */
class ParametricMacroFabricIntegrationTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    static class StubServerLevel extends net.minecraft.server.level.ServerLevel {
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;
        Map<UUID, net.minecraft.world.entity.Entity> entitiesByUuid;

        StubServerLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public net.minecraft.world.entity.Entity getEntity(UUID uuid) {
            return entitiesByUuid != null ? entitiesByUuid.get(uuid) : null;
        }
        @Override public net.minecraft.resources.ResourceKey<net.minecraft.world.level.Level> dimension() {
            return net.minecraft.world.level.Level.OVERWORLD;
        }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
        @Override public net.minecraft.core.RegistryAccess registryAccess() {
            return net.minecraft.core.RegistryAccess.EMPTY;
        }
    }

    static final class StubServer extends net.minecraft.server.dedicated.DedicatedServer {
        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return null;
        }
    }

    private static StubServerLevel newStubLevel() {
        MinecraftServer srv = alloc(StubServer.class);
        StubServerLevel level = alloc(StubServerLevel.class);
        level.stubServer = srv;
        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(net.minecraft.world.scores.ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(net.minecraft.world.scores.ScoreHolder holder, Objective obj) {}
        };
        sb.addObjective("pts", ObjectiveCriteria.DUMMY, Component.literal("Pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        sb.addObjective("hp", ObjectiveCriteria.DUMMY, Component.literal("HP"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        sb.addObjective("ro_health", ObjectiveCriteria.HEALTH, Component.literal("RO"), ObjectiveCriteria.RenderType.HEARTS, false, null);
        level.stubScoreboard = sb;
        return level;
    }

    @Test
    void layer1_dynamicCompiledPathHandles150UniqueKeysIndicesAndInjectionFallbackCleanly() {
        CompoundTag root = new CompoundTag();
        CompiledPath dynKeyPath = CompiledPath.tryParseTemplate("players.$(id).score");
        assertNotNull(dynKeyPath);
        List<String> params = List.of("id");

        for (int i = 0; i < 150; i++) {
            Object[] args = new Object[]{"user_" + i};
            assertTrue(NbtRuntimeOps.modifyMcTagPath(
                    root, dynKeyPath, StorageOpKind.SET, IntTag.valueOf(i * 3), 0, args, params));
            Tag read = NbtRuntimeOps.readMcTagPath(root, dynKeyPath, args, params);
            assertEquals(IntTag.valueOf(i * 3), read);
        }

        ListTag list = new ListTag();
        for (int i = 0; i < 10; i++) list.add(IntTag.valueOf(100 + i));
        root.put("arr", list);
        CompiledPath dynIdxPath = CompiledPath.tryParseTemplate("arr[$(i)]");
        assertNotNull(dynIdxPath);
        assertEquals(IntTag.valueOf(107),
                NbtRuntimeOps.readMcTagPath(root, dynIdxPath, new Object[]{7}, List.of("i")));
        assertEquals(IntTag.valueOf(109),
                NbtRuntimeOps.readMcTagPath(root, dynIdxPath, new Object[]{-1}, List.of("i")));
        assertTrue(NbtRuntimeOps.modifyMcTagPath(
                root, dynIdxPath, StorageOpKind.SET, IntTag.valueOf(999), 0, new Object[]{4}, List.of("i")));
        assertEquals(IntTag.valueOf(999),
                NbtRuntimeOps.readMcTagPath(root, dynIdxPath, new Object[]{4}, List.of("i")));

        CompoundTag fallbackRoot = new CompoundTag();
        CompiledPath unquoted = CompiledPath.tryParseTemplate("a.$(k)");
        assertNotNull(unquoted);
        assertTrue(NbtRuntimeOps.modifyMcTagPath(
                fallbackRoot, unquoted, StorageOpKind.SET, IntTag.valueOf(77), 0, new Object[]{"b.c"}, List.of("k")));
        assertEquals(IntTag.valueOf(77),
                NbtRuntimeOps.readMcTagPath(fallbackRoot, CompiledPath.parse("a.b.c")));

        CompoundTag cleanRoot = new CompoundTag();
        CompiledPath preValid = CompiledPath.tryParseTemplate("fresh.$(k)");
        assertNotNull(preValid);
        assertFalse(NbtRuntimeOps.modifyMcTagPath(
                cleanRoot, preValid, StorageOpKind.SET, IntTag.valueOf(1), 0, new Object[]{"bad[syntax"}, List.of("k")));
        assertFalse(cleanRoot.contains("fresh"),
                "Pre-validation must prevent half-mutated intermediate compounds when dynamic segment fails");

        CompoundTag quotedRoot = new CompoundTag();
        CompiledPath quoted = CompiledPath.tryParseTemplate("map.\"$(k)\"");
        assertNotNull(quoted);
        assertTrue(NbtRuntimeOps.modifyMcTagPath(
                quotedRoot, quoted, StorageOpKind.SET, IntTag.valueOf(55), 0, new Object[]{"foo.bar"}, List.of("k")));
        Tag mapTag = quotedRoot.get("map");
        assertInstanceOf(CompoundTag.class, mapTag);
        assertEquals(IntTag.valueOf(55), ((CompoundTag) mapTag).get("foo.bar"));
        assertFalse(NbtRuntimeOps.modifyMcTagPath(
                quotedRoot, quoted, StorageOpKind.SET, IntTag.valueOf(99), 0, new Object[]{"a\"b"}, List.of("k")));
    }

    @Test
    void layer1_parametricScoreboardHandles150UniqueHoldersDynamicObjectiveAndInjectionGuard() {
        var level = newStubLevel();
        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);

        ScoreSlot dynSlot = ScoreSlot.dynamicObjective(new ScoreHolder.MacroHolder("h"), "obj");
        List<String> params = List.of("h", "obj", "v");

        for (int i = 0; i < 150; i++) {
            String holder = "#p_" + i;
            String obj = (i % 2 == 0) ? "pts" : "hp";
            ScoreRuntimeOps.scoreOpComplex(
                    state, level, null, 0, 0, 0,
                    dynSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.MacroArg("v", ValueType.INT),
                    new Object[]{holder, obj, i * 11}, params);
            assertTrue(state.lastSuccess);
            assertEquals(i * 11, state.lastResult);
            assertEquals(i * 11, ScoreRuntimeOps.getNamedScore(level, holder, obj));
        }

        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                dynSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.Const(1, ValueType.INT),
                new Object[]{"#bad holder", "pts", 1}, params);
        assertFalse(state.lastSuccess);

        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                dynSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.Const(1, ValueType.INT),
                new Object[]{"#ok", "pts extra", 1}, params);
        assertFalse(state.lastSuccess);

        ScoreRuntimeOps.scoreOpComplex(
                state, level, null, 0, 0, 0,
                dynSlot, ScoreArithKind.ASSIGN.ordinal(), new Expr.Const(5, ValueType.INT),
                new Object[]{"#ok", "ro_health", 5}, params);
        assertFalse(state.lastSuccess);
    }

    @Test
    void layer3_directLeafTemplateActionExecutes150UniqueArgsWithZeroValueCache() {
        var level = newStubLevel();
        MinecraftServer srv = level.stubServer;
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        AtomicInteger callCount = new AtomicInteger();
        AtomicReference<String> lastSeen = new AtomicReference<>();
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(LiteralArgumentBuilder.<CommandSourceStack>literal("particle")
                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("n", IntegerArgumentType.integer())
                        .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("tag", StringArgumentType.word())
                                .executes(ctx -> {
                                    int n = IntegerArgumentType.getInteger(ctx, "n");
                                    String tag = StringArgumentType.getString(ctx, "tag");
                                    callCount.incrementAndGet();
                                    lastSeen.set(n + ":" + tag);
                                    return n;
                                }))));

        CommandSourceStack baseSrc = CommandDispatchRuntimeOps.materializeSource(
                level, null, 0, 64, 0, 0f, 0f, 0, CommandResultCallback.EMPTY);

        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.forLevel(level);
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        var tpl = StringTemplateParser.parse("particle $(n) $(tag)");
        var exp = TemplateEditBuilder.expandInitial(tpl, Map.of("n", "1", "tag", "init"));
        assertNotNull(exp);
        var input = new CommandTrackedInput<>(
                exp.expandedText(), baseSrc, unpacker.permissionCacheKey(baseSrc), engine.maxRedirectDepth());
        var pstate = new IncrementalParseState<>(input, true);
        assertNotNull(engine.projectedGrammar().grammar().parse(pstate));
        var plan = SpineIrBuilder.build(
                engine.projectedGrammar().grammar(), pstate.trace(), pstate.memoTable(), exp);
        assertNotNull(plan);
        var extracted = SpineStageExtractor.extract(plan, tpl, exp, unpacker, baseSrc);
        assertNotNull(extracted);
        ParameterizedChainBlueprint<CommandSourceStack> bp = ParameterizedChainBlueprint.tryCreate(extracted.stages());
        assertNotNull(bp);

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        state.baseSource = baseSrc;
        state.runtimeHost = mgr;
        state.matLevel = level;

        List<String> fnParams = List.of("__hole_0", "__hole_1");
        long fastBefore = mgr.macroTemplateFastDispatches();
        for (int i = 0; i < 150; i++) {
            CommandDispatchRuntimeOps.invokeTemplateAction(
                    state, level, bp, false, new Object[]{i, "lbl_" + i}, fnParams);
            assertTrue(state.lastSuccess);
            assertEquals(i, state.lastResult);
            assertEquals(i + ":lbl_" + i, lastSeen.get());
        }
        assertEquals(150, callCount.get());
        assertEquals(fastBefore + 150, mgr.macroTemplateFastDispatches(),
                "All 150 unique direct-leaf macro calls must execute on Packrat Blueprint fast path without any value cache");
        assertEquals(850, state.remainingQuota);
    }

    @Test
    void cleanup4c_hasSubFunctionCallScansPastLine32AndRejectsSayAFunctionB() throws Exception {
        List<String> linesPast32 = new ArrayList<>();
        for (int i = 0; i < 49; i++) {
            linesPast32.add("scoreboard players add #c obj 1");
        }
        linesPast32.add("function demo:deep_sub");
        assertTrue(Mc26FunctionLifter.hasSubFunctionCall(null, linesPast32),
                "hasSubFunctionCall must inspect lines past line 32");

        List<String> falsePositives = List.of(
                "say a function b",
                "say execute run function demo:nope",
                "tellraw @a \"function demo:nope\"",
                "data modify storage demo:s msg set value \"run function demo:nope\""
        );
        assertFalse(Mc26FunctionLifter.hasSubFunctionCall(null, falsePositives),
                "say/tellraw/data text containing 'function' must NOT trigger hasSubFunctionCall");

        assertTrue(Mc26FunctionLifter.macroLineMayCallFunction("$function demo:$(id)"));
        assertTrue(Mc26FunctionLifter.macroLineMayCallFunction("$execute as @a run function demo:$(id)"));
        assertTrue(Mc26FunctionLifter.macroLineMayCallFunction("$execute if function demo:pred run say hi"));
        assertFalse(Mc26FunctionLifter.macroLineMayCallFunction("$say a function $(x)"));
        assertFalse(Mc26FunctionLifter.macroLineMayCallFunction("$execute as @a run say function $(x)"));

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("say")
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("msg", StringArgumentType.greedyString())
                        .executes(ctx -> 1)));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("function")
                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("name", StringArgumentType.word())
                        .executes(ctx -> 1)));
        var execNode = disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("execute"));
        disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("execute")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("run").redirect(disp.getRoot()))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("if")
                        .then(LiteralArgumentBuilder.<CommandSourceStack>literal("function")
                                .then(RequiredArgumentBuilder.<CommandSourceStack, String>argument("name", StringArgumentType.word())
                                        .redirect(execNode)))));

        var level = newStubLevel();
        CommandSourceStack src = CommandDispatchRuntimeOps.materializeSource(
                level, null, 0, 64, 0, 0f, 0f, 0, CommandResultCallback.EMPTY);

        ContextChain<CommandSourceStack> sayChain =
                ContextChain.tryFlatten(disp.parse("say a function b", src).getContext().build("say a function b")).orElseThrow();
        ContextChain<CommandSourceStack> fnChain =
                ContextChain.tryFlatten(disp.parse("function demo_sub", src).getContext().build("function demo_sub")).orElseThrow();
        ContextChain<CommandSourceStack> execFnChain =
                ContextChain.tryFlatten(disp.parse("execute run function demo_sub", src).getContext().build("execute run function demo_sub")).orElseThrow();
        ContextChain<CommandSourceStack> execIfFnChain =
                ContextChain.tryFlatten(disp.parse("execute if function demo_pred run say ok", src).getContext().build("execute if function demo_pred run say ok")).orElseThrow();

        assertFalse(Mc26FunctionLifter.chainCallsFunction(sayChain));
        assertTrue(Mc26FunctionLifter.chainCallsFunction(fnChain));
        assertTrue(Mc26FunctionLifter.chainCallsFunction(execFnChain));
        assertTrue(Mc26FunctionLifter.chainCallsFunction(execIfFnChain));
    }

    private static void dynTargetBody(
            AtomicInteger calls, int retVal,
            JitExecState state, net.minecraft.server.level.ServerLevel level, net.minecraft.world.entity.Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags
    ) {
        calls.incrementAndGet();
        state.hasReturned = true;
        state.returnSuccess = true;
        state.returnValue = retVal;
    }

    @Test
    void hotPathFix2_findByNameOrUuidCacheFastPathAndControlCharFailClosed() {
        var level = newStubLevel();
        level.entitiesByUuid = new HashMap<>();
        ServerJitManager mgr = ServerJitManager.getOrCreate(level.stubServer);
        try {
            UUID targetUuid = UUID.fromString("12345678-1234-4321-abcd-0123456789ef");
            net.minecraft.world.entity.Entity dummyEntity = alloc(net.minecraft.world.entity.Marker.class);
            level.entitiesByUuid.put(targetUuid, dummyEntity);

            assertSame(dummyEntity, SelectorRuntimeOps.findByNameOrUuid(level, targetUuid.toString()));
            assertTrue(mgr.caches().uuidParse.get(targetUuid.toString()).isPresent());
            assertSame(dummyEntity, SelectorRuntimeOps.findByNameOrUuid(level, targetUuid.toString()));

            for (String evil : List.of(
                    targetUuid + "\nsay pwn",
                    targetUuid + "\rsay pwn",
                    targetUuid + "\0",
                    "Steve\n",
                    "Alex\r",
                    "Bot\0",
                    "@e[limit=1]\n",
                    "@e[limit=1]\r",
                    "@e[limit=1]\0")) {
                assertNull(SelectorRuntimeOps.findByNameOrUuid(level, evil),
                        "Control-char entity lookup must fail closed: " + evil);
                assertNull(mgr.caches().uuidParse.get(evil),
                        "Control-char input must never pollute uuidParse cache");
            }

            String preCachedEvil = "bad-name\ninjected";
            mgr.caches().uuidParse.put(preCachedEvil, Optional.empty());
            assertNull(SelectorRuntimeOps.findByNameOrUuid(level, preCachedEvil));
        } finally {
            ServerJitManager.shutdown(level.stubServer);
        }
    }

    @Test
    void hotPathFix3_dynamicFunctionDispatchCaches220TargetsInO1AndResetsOnReload() throws Throwable {
        var level = newStubLevel();
        ServerJitManager mgr = ServerJitManager.getOrCreate(level.stubServer);
        try {
            MethodHandle baseMh = MethodHandles.lookup().findStatic(
                    ParametricMacroFabricIntegrationTest.class, "dynTargetBody",
                    MethodType.methodType(void.class, AtomicInteger.class, int.class,
                            JitExecState.class, net.minecraft.server.level.ServerLevel.class,
                            net.minecraft.world.entity.Entity.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class));

            AtomicInteger totalCalls = new AtomicInteger();
            int targetCount = 220;
            for (int i = 0; i < targetCount; i++) {
                ResourceId fnId = ResourceId.parse("bench:frames/f_" + i);
                MethodHandle bound = MethodHandles.insertArguments(baseMh, 0, totalCalls, 1000 + i);
                HiddenClassLoader.LoadedClass lc = new HiddenClassLoader.LoadedClass(
                        ParametricMacroFabricIntegrationTest.class, bound, new byte[0], ConstPool.EMPTY);
                mgr.runtime().installCompiledSlotForTest(fnId, false, lc, List.of());
            }

            ResourceIdTemplate tpl = ResourceIdTemplate.tryParse("bench:frames/f_$(id)");
            assertNotNull(tpl);
            SemanticToCfgLowerer.DynamicTargetCallDesc desc = new SemanticToCfgLowerer.DynamicTargetCallDesc(
                    tpl, new int[]{0}, List.of(), List.of(), null, null, null, null, null, null, null);

            JitExecState state = new JitExecState();
            state.reset(100_000, 100_000, false);
            state.runtimeHost = mgr;
            state.matLevel = level;

            for (int pass = 0; pass < 2; pass++) {
                for (int i = 0; i < targetCount; i++) {
                    CommandDispatchRuntimeOps.invokeDynamicFunctionCall(
                            state, level, desc, new Object[]{i}, List.of("id"));
                    assertTrue(state.lastSuccess);
                    assertEquals(1000 + i, state.lastResult);
                }
            }
            assertEquals(targetCount * 2, totalCalls.get());
            assertEquals(targetCount, mgr.dynamicTargetCacheSize(),
                    "All 220 dynamic targets must be cached with zero 32-entry cap");

            int callsBefore = totalCalls.get();
            CommandDispatchRuntimeOps.invokeDynamicFunctionCall(
                    state, level, desc, new Object[]{"0 with storage x:y z"}, List.of("id"));
            assertFalse(state.lastSuccess);
            assertEquals(callsBefore, totalCalls.get());

            mgr.onReload(null);
            assertEquals(0, mgr.dynamicTargetCacheSize(),
                    "Reload must reset string-keyed dynamic target cache");
        } finally {
            ServerJitManager.shutdown(level.stubServer);
        }
    }
}
