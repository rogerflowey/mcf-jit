package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.predicate.JsonPredicateLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.runtime.ExecOutcome;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
//? }
import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.execution.UnboundEntryAction;
import net.minecraft.commands.execution.tasks.BuildContexts;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.commands.functions.StringTemplate;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for Codex P1 fixes in {@code mc26/fabric}
 * (A-P1-05, A-P1-07, A-P1-08, B-P1-01, B-P1-03, B-P1-04, and selector self-only cleanup)
 * across MC 26.1.2, 26.3, and 26.4.1.
 */
class CodexP1Mc26FabricRegressionTest {

    private static Unsafe UNSAFE;
    private static int nextEntityId = 5000;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(DataComponentMap.EMPTY);
            }
        });
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
    }

    @AfterEach
    void cleanup() {
        ServerJitManager.shutdown(null);
        Mc12111RuntimeOps.clearCaches();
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

    private static final class InMemoryCommandStorage extends CommandStorage {
        final Map<Identifier, CompoundTag> store = new HashMap<>();

        InMemoryCommandStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(Identifier id) {
            return store.getOrDefault(id, new CompoundTag());
        }

        @Override
        public void set(Identifier id, CompoundTag tag) {
            store.put(id, tag);
        }
    }

    private static final class StubServer extends DedicatedServer {
        ReloadableServerRegistries.Holder reloadableHolder;
        InMemoryCommandStorage commandStorage;
        ServerScoreboard scoreboard;
        List<ServerLevel> levels;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public ReloadableServerRegistries.Holder reloadableRegistries() {
            return reloadableHolder;
        }

        @Override
        public CommandStorage getCommandStorage() {
            return commandStorage;
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return scoreboard;
        }

        @Override
        public Iterable<ServerLevel> getAllLevels() {
            return levels != null ? levels : List.of();
        }

        @Override
        public net.minecraft.commands.Commands getCommands() {
            return null;
        }

        @Override
        public net.minecraft.server.ServerFunctionManager getFunctions() {
            return null;
        }

        @Override
        public RegistryAccess.Frozen registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer owner;
        ServerScoreboard scoreboard;
        List<Entity> entities;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return owner; }
        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public Iterable<Entity> getAllEntities() { return entities != null ? entities : List.of(); }
        @Override public net.minecraft.world.level.gamerules.GameRules getGameRules() { return null; }
        @Override public ResourceKey<Level> dimension() { return Level.OVERWORLD; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
    }

    private static final class StubNbtMarker extends Marker {
        CompoundTag customSaved;

        StubNbtMarker() {
            super(null, null);
        }

        @Override
        public void saveWithoutId(ValueOutput output) {
            output.store("Pos", Vec3.CODEC, position() != null ? position() : Vec3.ZERO);
            if (customSaved != null) {
                for (String k : customSaved.keySet()) {
                    Tag t = customSaved.get(k);
                    if (t instanceof IntTag it) {
                        output.putInt(k, it.intValue());
                    } else if (t instanceof StringTag st) {
                        output.putString(k, st.value());
                    } else if (t instanceof CompoundTag ct) {
                        output.store(k, CompoundTag.CODEC, ct);
                    } else if (t instanceof ListTag lt) {
                        ValueOutput.TypedOutputList<CompoundTag> list = output.list(k, CompoundTag.CODEC);
                        for (Tag el : lt) {
                            if (el instanceof CompoundTag ec) {
                                list.add(ec);
                            }
                        }
                    }
                }
            }
            Set<String> tags = entityTags();
            if (!tags.isEmpty()) {
                ValueOutput.TypedOutputList<String> list = output.list("Tags", com.mojang.serialization.Codec.STRING);
                for (String tag : tags) {
                    list.add(tag);
                }
            }
        }

        @Override
        public boolean isNoGravity() {
            return false;
        }

        @Override
        public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
    }

    private static StubServer makeServerWithLevel() {
        StubServer srv = alloc(StubServer.class);
        srv.commandStorage = new InMemoryCommandStorage();
        srv.scoreboard = new ServerScoreboard(srv);
        StubLevel level = alloc(StubLevel.class);
        level.owner = srv;
        level.scoreboard = srv.scoreboard;
        level.entities = new ArrayList<>();
        srv.levels = List.of(level);
        srv.reloadableHolder = new ReloadableServerRegistries.Holder(
                RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        return srv;
    }

    private static StubLevel levelOf(StubServer srv) {
        return (StubLevel) srv.levels.get(0);
    }

    private static StubNbtMarker makeEntity(StubLevel level, String... tags) {
        StubNbtMarker e = alloc(StubNbtMarker.class);
        UUID uuid = UUID.randomUUID();
        setField(e, Entity.class, "id", nextEntityId++);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", /*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(List.of(tags)));
        setField(e, Entity.class, "level", level);
        setField(e, Entity.class, "position", Vec3.ZERO);
        return e;
    }

    private static CommandSourceStack makeSource(StubLevel level, PermissionSet perms) {
        //? if >=26.3 {
        return new CommandSourceStack(
                CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms, level.getServer(), null);
        //? } else {
        //return new CommandSourceStack(
        //        CommandSource.NULL, Vec3.ZERO, Vec2.ZERO, level, perms,
        //        "Server", Component.literal("Server"), level.getServer(), null);
        //? }
    }

    private static LootItemCondition makeProxyCondition(Predicate<LootContext> pred) {
        return (LootItemCondition) Proxy.newProxyInstance(
                LootItemCondition.class.getClassLoader(),
                new Class<?>[]{LootItemCondition.class},
                (proxy, method, args) -> {
                    if ("test".equals(method.getName()) && args != null && args.length == 1) {
                        return pred.test((LootContext) args[0]);
                    }
                    if ("toString".equals(method.getName())) return "ProxyCondition";
                    if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    return null;
                });
    }

    @SuppressWarnings("unchecked")
    private static ReloadableServerRegistries.Holder makeSinglePredicateRegistry(
            Identifier predId, LootItemCondition condition
    ) {
        ResourceKey<LootItemCondition> predKey = ResourceKey.create(Registries.PREDICATE, predId);
        Holder.Reference<LootItemCondition> ref = Holder.Reference.createStandAlone(null, predKey);
        try {
            Method bindValue = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
            bindValue.setAccessible(true);
            bindValue.invoke(ref, condition);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }

        HolderLookup.RegistryLookup<LootItemCondition> predLookup =
                (HolderLookup.RegistryLookup<LootItemCondition>) Proxy.newProxyInstance(
                        HolderLookup.RegistryLookup.class.getClassLoader(),
                        new Class<?>[]{HolderLookup.RegistryLookup.class},
                        (proxy, method, args) -> {
                            if ("get".equals(method.getName()) && args != null && args.length == 1
                                    && predKey.equals(args[0])) {
                                return Optional.of(ref);
                            }
                            return Optional.empty();
                        });

        HolderLookup.Provider provider = (HolderLookup.Provider) Proxy.newProxyInstance(
                HolderLookup.Provider.class.getClassLoader(),
                new Class<?>[]{HolderLookup.Provider.class},
                (proxy, method, args) -> {
                    if ("lookup".equals(method.getName()) && args != null && args.length == 1
                            && Registries.PREDICATE.equals(args[0])) {
                        return Optional.of(predLookup);
                    }
                    return Optional.empty();
                });

        return new ReloadableServerRegistries.Holder(provider);
    }

    // Target method for B-P1-01 synthetic compiled macro MethodHandle
    public static void captureMacroArgsTarget(
            AtomicReference<Object[]> sink,
            JitExecState state,
            ServerLevel level,
            Entity executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags,
            Object[] macroArgs
    ) {
        sink.set(macroArgs == null ? null : Arrays.copyOf(macroArgs, macroArgs.length));
        state.hasReturned = true;
        state.returnSuccess = true;
        state.returnValue = CommandDispatchRuntimeOps.macroArgAsInt(macroArgs, 0);
    }

    // =========================================================================
    // 1. B-P1-01: Authoritative compiledMacroParams survives macroParamCache eviction
    //    and fails closed whenever schema or binding is unavailable
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void b_p1_01_compiledMacroSurvivesMacroParamCacheEvictionAndFailsClosedWhenUnavailable() throws Throwable {
        StubServer srv = makeServerWithLevel();
        StubLevel level = levelOf(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId fnId = ResourceId.parse("demo:evicted_macro");
        List<MacroParamSchema> schema = List.of(
                new MacroParamSchema("count", MacroParamSchema.MacroParamType.INT),
                new MacroParamSchema("label", MacroParamSchema.MacroParamType.STRING)
        );

        AtomicReference<Object[]> observedArgs = new AtomicReference<>();
        MethodHandle target = MethodHandles.lookup().findStatic(
                CodexP1Mc26FabricRegressionTest.class,
                "captureMacroArgsTarget",
                MethodType.methodType(void.class, AtomicReference.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, Object[].class)
        ).bindTo(observedArgs);

        HiddenClassLoader.LoadedClass fakeLoaded = new HiddenClassLoader.LoadedClass(
                CodexP1Mc26FabricRegressionTest.class, target, 64, 1);
        mgr.runtime().installCompiledSlotForTest(fnId, true, fakeLoaded, schema);

        // Simulate macroParamSchemas LRU eviction!
        mgr.registerMacroParamSchemaForTest(fnId, schema);
        mgr.clearMacroParamCacheForTest();

        // Authoritative compiledMacroParams & macroParamNamesFor must still resolve after cache eviction
        assertEquals(schema, mgr.runtime().compiledMacroParams(fnId));
        assertEquals(List.of("count", "label"), mgr.macroParamNamesFor(fnId));

        MacroFunction<CommandSourceStack> mf = alloc(MacroFunction.class);
        setField(mf, MacroFunction.class, "id", Identifier.fromNamespaceAndPath("demo", "evicted_macro"));
        setField(mf, MacroFunction.class, "parameters", List.of("count", "label"));
        setField(mf, MacroFunction.class, "entries", List.of());

        CompoundTag validArgs = new CompoundTag();
        validArgs.putInt("count", 42);
        validArgs.putString("label", "ok");

        // Entry path (tryExecuteEntry) MUST bind via runtime.compiledMacroParams(fnId), NOT pass null!
        CommandSourceStack css = makeSource(level, LevelBasedPermissionSet.GAMEMASTER);
        ExecOutcome entryOut = mgr.tryExecuteEntry(mf, css, validArgs, CommandResultCallback.EMPTY);
        assertEquals(ExecOutcome.EXECUTED_OK, entryOut);
        assertNotNull(observedArgs.get());
        assertEquals(42, observedArgs.get()[0]);
        assertEquals("ok", observedArgs.get()[1]);

        // Runtime path (tryInvokeFromRuntime) MUST also bind via runtime.compiledMacroParams(fnId)!
        observedArgs.set(null);
        JitExecState state = mgr.borrowState(level, css, null);
        try {
            ExecOutcome rtOut = mgr.tryInvokeFromRuntime(
                    fnId, state, level, null, 0, 0, 0, 0f, 0f, 0, validArgs);
            assertEquals(ExecOutcome.EXECUTED_OK, rtOut);
            assertNotNull(observedArgs.get());
            assertEquals(42, observedArgs.get()[0]);
            assertEquals("ok", observedArgs.get()[1]);

            // Missing required parameter MUST fail closed (PRE_EXEC_FALLBACK) without invoking compiled code
            observedArgs.set(null);
            CompoundTag missingLabel = new CompoundTag();
            missingLabel.putInt("count", 99);
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    mgr.tryInvokeFromRuntime(fnId, state, level, null, 0, 0, 0, 0f, 0f, 0,
                            missingLabel));
            assertNull(observedArgs.get(), "Compiled macro must NEVER run with missing required param");

            // Type-incompatible parameter MUST fail closed without invoking compiled code
            CompoundTag badInt = new CompoundTag();
            badInt.putString("count", "not_a_number");
            badInt.putString("label", "ok");
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    mgr.tryExecuteEntry(mf, css, badInt, CommandResultCallback.EMPTY));
            assertNull(observedArgs.get(), "Compiled macro must NEVER run with incompatible INT param");

            // If a compiled slot's authoritative schema is missing (null compiledState / invalidated),
            // MUST fail closed (PRE_EXEC_FALLBACK) and NEVER pass null or EMPTY_ARGS!
            ResourceId badSlotId = ResourceId.parse("demo:missing_schema_macro");
            mgr.runtime().installCompiledSlotForTest(badSlotId, true, fakeLoaded, schema);
            // Force active generation's switchPoint invalidation or null compiledMacroParams by reloading
            // only via direct reflection on slot's compiledState -> null while tier remains TIER_1_COMPILED
            var slotField = mgr.runtime().getClass().getDeclaredField("macroSlots");
            slotField.setAccessible(true);
            Map<?, ?> macroSlots = (Map<?, ?>) slotField.get(mgr.runtime());
            Object rawSlot = macroSlots.get(badSlotId);
            Field csField = rawSlot.getClass().getDeclaredField("compiledState");
            csField.setAccessible(true);
            csField.set(rawSlot, null);

            assertNull(mgr.runtime().compiledMacroParams(badSlotId));
            // Even if macroParamSchemas somehow had an entry, compiled slot MUST NOT trust it when compiledMacroParams is null
            mgr.registerMacroParamSchemaForTest(badSlotId, schema);
            observedArgs.set(null);
            assertEquals(ExecOutcome.PRE_EXEC_FALLBACK,
                    mgr.tryInvokeFromRuntime(badSlotId, state, level, null, 0, 0, 0, 0f, 0f, 0,
                            validArgs));
            assertNull(observedArgs.get());
        } finally {
            mgr.releaseState(state, null);
        }
    }

    // =========================================================================
    // 2. B-P1-03: Two coexisting servers with different definitions for same
    //    predicate ID MUST NOT cross-contaminate named or selector pred caches
    // =========================================================================

    @Test
    void b_p1_03_twoServersWithDifferentDefinitionsForSamePredicateIdDoNotCrossContaminate() {
        StubServer serverA = makeServerWithLevel();
        StubServer serverB = makeServerWithLevel();
        StubLevel levelA = levelOf(serverA);
        StubLevel levelB = levelOf(serverB);

        Identifier sharedMcId = Identifier.fromNamespaceAndPath("demo", "shared_pred");
        ResourceId sharedRid = ResourceId.parse("demo:shared_pred");

        AtomicBoolean serverAResult = new AtomicBoolean(true);
        LootItemCondition condA = makeProxyCondition(ctx -> serverAResult.get());
        LootItemCondition condB = makeProxyCondition(ctx -> false);

        serverA.reloadableHolder = makeSinglePredicateRegistry(sharedMcId, condA);
        serverB.reloadableHolder = makeSinglePredicateRegistry(sharedMcId, condB);

        JitExecState state = new JitExecState();
        LootParams paramsA = new LootParams.Builder(levelA)
                .withParameter(LootContextParams.ORIGIN, Vec3.ZERO)
                .create(/*? if >=26.4 {*/ LootContextParamSets.COMMAND_PREDICATE /*?} else {*/ /*LootContextParamSets.COMMAND*/ /*?}*/);
        LootParams paramsB = new LootParams.Builder(levelB)
                .withParameter(LootContextParams.ORIGIN, Vec3.ZERO)
                .create(/*? if >=26.4 {*/ LootContextParamSets.COMMAND_PREDICATE /*?} else {*/ /*LootContextParamSets.COMMAND*/ /*?}*/);

        // 1. Named predicate eval via ResourceId AND shared PredicateCacheSlot
        PredicateCacheSlot sharedSlot = new PredicateCacheSlot(sharedRid);

        state.lootContext = new LootContext.Builder(paramsA).create(Optional.empty());
        assertTrue(PredicateRuntimeBridge.evalPredicateById(state, levelA, null, 0, 0, 0, sharedRid));
        assertTrue(PredicateRuntimeBridge.evalPredicateById(state, levelA, null, 0, 0, 0, sharedSlot));

        state.lootContext = new LootContext.Builder(paramsB).create(Optional.empty());
        assertFalse(PredicateRuntimeBridge.evalPredicateById(state, levelB, null, 0, 0, 0, sharedRid),
                "Server B must NOT reuse Server A's cached named predicate definition");
        assertFalse(PredicateRuntimeBridge.evalPredicateById(state, levelB, null, 0, 0, 0, sharedSlot),
                "Server B must NOT reuse Server A's predicate via shared PredicateCacheSlot");

        state.lootContext = new LootContext.Builder(paramsA).create(Optional.empty());
        assertTrue(PredicateRuntimeBridge.evalPredicateById(state, levelA, null, 0, 0, 0, sharedRid));

        // 2. Selector predicate eval via the EXACT SAME SelectorPredicateFilter instance
        PredicateRuntimeBridge.SelectorPredicateFilter sharedFilter =
                PredicateRuntimeBridge.tryParseSelectorPredicate("demo:shared_pred");
        assertNotNull(sharedFilter);

        Entity entityA = makeEntity(levelA);
        Entity entityB = makeEntity(levelB);

        assertTrue(PredicateRuntimeBridge.testSelectorPredicate(levelA, entityA, sharedFilter));
        assertFalse(PredicateRuntimeBridge.testSelectorPredicate(levelB, entityB, sharedFilter),
                "Server B must NOT reuse Server A's cached selector predicate or inline filter cache");
        assertTrue(PredicateRuntimeBridge.testSelectorPredicate(levelA, entityA, sharedFilter));

        // 3. Reloading Server A clears Server A's predicate caches and picks up new definition
        LootItemCondition condAReloaded = makeProxyCondition(ctx -> false);
        serverA.reloadableHolder = makeSinglePredicateRegistry(sharedMcId, condAReloaded);
        ServerJitManager.getOrCreate(serverA).onReload(null);

        state.lootContext = new LootContext.Builder(paramsA).create(Optional.empty());
        assertFalse(PredicateRuntimeBridge.evalPredicateById(state, levelA, null, 0, 0, 0, sharedRid),
                "ServerJitManager.onReload must invalidate Server A's named predicate cache");
        assertFalse(PredicateRuntimeBridge.testSelectorPredicate(levelA, entityA, sharedFilter),
                "ServerJitManager.onReload must invalidate Server A's selector predicate cache");

        // 4. Shutdown clears server caches cleanly
        ServerJitManager mgrA = ServerJitManager.getIfPresent(serverA);
        ServerJitManager mgrB = ServerJitManager.getIfPresent(serverB);
        ServerJitManager.shutdown(serverA);
        ServerJitManager.shutdown(serverB);
        if (mgrA != null) assertEquals(0, mgrA.caches().selectorPredicates.size());
        if (mgrB != null) assertEquals(0, mgrB.caches().selectorPredicates.size());
    }

    // =========================================================================
    // 3. B-P1-04: Mc26FunctionLifter fails closed when any entry is custom /
    //    non-BuildContexts (NEVER silently drops entries!)
    // =========================================================================

    @Test
    @SuppressWarnings("unchecked")
    void b_p1_04_functionLifterFailsClosedOnCustomNonBuildContextsEntries() throws Exception {
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(LiteralArgumentBuilder.<CommandSourceStack>literal("say")
                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("n", IntegerArgumentType.integer())
                        .executes(c -> 1)));

        StubServer srv = makeServerWithLevel();
        StubLevel level = levelOf(srv);
        CommandSourceStack css = makeSource(level, LevelBasedPermissionSet.GAMEMASTER);
        ParseResults<CommandSourceStack> parsed = dispatcher.parse("say 1", css);
        ContextChain<CommandSourceStack> validChain = ContextChain.tryFlatten(parsed.getContext().build("say 1")).orElseThrow();
        UnboundEntryAction<CommandSourceStack> validAction = new BuildContexts.Unbound<>("say 1", validChain);

        // Custom mod-supplied UnboundEntryAction (not a BuildContexts!)
        UnboundEntryAction<CommandSourceStack> customAction = (source, ctx, frame) -> {};

        BrigadierToIrLifter.LiftOptions opts = new BrigadierToIrLifter.LiftOptions(
                Map.of(), null, JsonPredicateLowerer.DEFAULT);
        ResourceId fnId = ResourceId.parse("demo:custom_action_fn");

        // 1. PlainTextFunction with 1 valid entry + 1 custom entry -> MUST return null!
        PlainTextFunction<CommandSourceStack> ptf = new PlainTextFunction<>(
                Identifier.fromNamespaceAndPath("demo", "custom_action_fn"),
                List.of(validAction, customAction)
        );
        assertNull(Mc26FunctionLifter.liftPlainTextFunction(fnId, ptf, Mc26ArgUnpacker.DEFAULT, opts),
                "liftPlainTextFunction MUST fail closed (return null) instead of dropping custom UnboundEntryAction");

        // 2. MacroFunction with a PlainTextEntry wrapping a custom UnboundEntryAction -> MUST return null!
        Class<?> plainEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$PlainTextEntry");
        Object validPlainEntry = alloc(plainEntryCls);
        setField(validPlainEntry, plainEntryCls, "compiledAction", validAction);
        Object customPlainEntry = alloc(plainEntryCls);
        setField(customPlainEntry, plainEntryCls, "compiledAction", customAction);

        MacroFunction<CommandSourceStack> mfWithCustomPlain = alloc(MacroFunction.class);
        setField(mfWithCustomPlain, MacroFunction.class, "id", Identifier.fromNamespaceAndPath("demo", "custom_macro"));
        setField(mfWithCustomPlain, MacroFunction.class, "parameters", List.of("x"));
        setField(mfWithCustomPlain, MacroFunction.class, "entries", List.of(validPlainEntry, customPlainEntry));

        assertNull(Mc26FunctionLifter.liftMacroFunction(
                ResourceId.parse("demo:custom_macro"), mfWithCustomPlain, srv, Mc26ArgUnpacker.DEFAULT, opts),
                "liftMacroFunction MUST fail closed when any PlainTextEntry wraps a non-BuildContexts action");

        // 3. MacroFunction with an unrecognized custom MacroFunction.Entry -> MUST return null!
        Class<?> macroEntryCls = Class.forName("net.minecraft.commands.functions.MacroFunction$MacroEntry");
        Object validMacroEntry = alloc(macroEntryCls);
        setField(validMacroEntry, macroEntryCls, "template", StringTemplate.fromString("say $(x)"));
        Object unknownEntry = new Object();

        MacroFunction<CommandSourceStack> mfWithUnknownEntry = alloc(MacroFunction.class);
        setField(mfWithUnknownEntry, MacroFunction.class, "id", Identifier.fromNamespaceAndPath("demo", "unknown_macro"));
        setField(mfWithUnknownEntry, MacroFunction.class, "parameters", List.of("x"));
        setField(mfWithUnknownEntry, MacroFunction.class, "entries", List.of(validMacroEntry, unknownEntry));

        assertNull(Mc26FunctionLifter.liftMacroFunction(
                ResourceId.parse("demo:unknown_macro"), mfWithUnknownEntry, srv, Mc26ArgUnpacker.DEFAULT, opts),
                "liftMacroFunction MUST fail closed when any MacroFunction entry is unrecognized");

        // 4. liftCommandFunction MUST NOT bypass fail-closed by falling through to raw text lines!
        assertNull(Mc26FunctionLifter.liftCommandFunction(
                ResourceId.parse("demo:custom_macro"), mfWithCustomPlain,
                List.of("$say $(x)"), srv, Mc26ArgUnpacker.DEFAULT, Map.of(), null),
                "liftCommandFunction MUST NOT fall through to capturedFallbackLines when MacroFunction fails closed");
    }

    // =========================================================================
    // 4. A-P1-05: storageDataCount & entityDataCount exact match counting
    // =========================================================================

    @Test
    void a_p1_05_storageDataCountAndEntityDataCountReturnExactMatchCounts() {
        StubServer srv = makeServerWithLevel();
        StubLevel level = levelOf(srv);

        // --- storageDataCount ---
        ResourceId storageId = ResourceId.parse("demo:bag");
        CompoundTag root = new CompoundTag();
        root.putInt("scalar", 7);
        ListTag items = new ListTag();
        CompoundTag i1 = new CompoundTag(); i1.putString("kind", "sword"); items.add(i1);
        CompoundTag i2 = new CompoundTag(); i2.putString("kind", "apple"); items.add(i2);
        CompoundTag i3 = new CompoundTag(); i3.putString("kind", "sword"); items.add(i3);
        root.put("items", items);
        root.put("empty", new ListTag());
        srv.commandStorage.set(Identifier.fromNamespaceAndPath("demo", "bag"), root);

        assertEquals(0, NbtRuntimeOps.storageDataCount(level, ResourceId.parse("demo:missing"), CompiledPath.parse("scalar")));
        assertEquals(0, NbtRuntimeOps.storageDataCount(level, storageId, CompiledPath.parse("no_such_key")));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, storageId, CompiledPath.parse("scalar")));
        assertEquals(3, NbtRuntimeOps.storageDataCount(level, storageId, CompiledPath.parse("items[]")));
        assertEquals(0, NbtRuntimeOps.storageDataCount(level, storageId, CompiledPath.parse("empty[]")));
        assertEquals(2, NbtRuntimeOps.storageDataCount(level, storageId, CompiledPath.parse("items[{kind:\"sword\"}]")));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, storageId, CompiledPath.ROOT));

        // --- entityDataCount ---
        StubNbtMarker e1 = makeEntity(level, "t1", "t2", "t3", "unique", "dup");
        e1.customSaved = root.copy();
        StubNbtMarker e2 = makeEntity(level, "dup");
        e2.customSaved = root.copy();
        level.entities.add(e1);
        level.entities.add(e2);

        EntityRef self = new EntityRef.Self();
        assertEquals(1, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, self, CompiledPath.parse("Pos")));
        assertEquals(0, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, self, CompiledPath.parse("NoGravity")));
        assertEquals(5, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, self, CompiledPath.parse("Tags[]")));
        assertEquals(3, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, self, CompiledPath.parse("items[]")));
        assertEquals(2, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, self, CompiledPath.parse("items[{kind:\"sword\"}]")));

        // Single-entity rule: 0 matches -> -1 (abort), 1 match -> exact count, 2 matches -> -1 (abort)!
        EntityRef noneSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=none]"));
        EntityRef oneSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=unique]"));
        EntityRef multiSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=dup]"));
        assertEquals(-1, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, noneSel, CompiledPath.parse("items[]")));
        assertEquals(3, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, oneSel, CompiledPath.parse("items[]")));
        assertEquals(-1, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, multiSel, CompiledPath.parse("items[]")),
                "entityDataCount MUST enforce Vanilla single-entity tri-state abort when selector matches >1 entity");
    }

    // =========================================================================
    // 5. A-P1-07: Mc26ArgUnpacker.permissionCacheKey prevents cross-permission
    //    Packrat macro cache poisoning across ALL MC 26.x versions
    // =========================================================================

    @Test
    void a_p1_07_permissionCacheKeyDistinguishesPermissionsAndIsolatesPackratMacroCache() {
        StubServer srv = makeServerWithLevel();
        StubLevel level = levelOf(srv);
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;

        CommandSourceStack cssNone = makeSource(level, PermissionSet.NO_PERMISSIONS);
        CommandSourceStack cssAll = makeSource(level, LevelBasedPermissionSet.ALL);
        CommandSourceStack cssAll2 = makeSource(level, LevelBasedPermissionSet.ALL);
        CommandSourceStack cssMod = makeSource(level, LevelBasedPermissionSet.MODERATOR);
        CommandSourceStack cssGm = makeSource(level, LevelBasedPermissionSet.GAMEMASTER);
        CommandSourceStack cssAdmin = makeSource(level, LevelBasedPermissionSet.ADMIN);
        CommandSourceStack cssOwner = makeSource(level, LevelBasedPermissionSet.OWNER);
        CommandSourceStack cssAllPerms = makeSource(level, PermissionSet.ALL_PERMISSIONS);
        PermissionSet customA = p -> p.equals(Permissions.COMMANDS_MODERATOR);
        PermissionSet customB = p -> p.equals(Permissions.COMMANDS_ADMIN);
        CommandSourceStack cssCustomA = makeSource(level, customA);
        CommandSourceStack cssCustomB = makeSource(level, customB);
        CommandSourceStack cssUnionA1 = makeSource(level, LevelBasedPermissionSet.ALL.union(customA));
        CommandSourceStack cssUnionA2 = makeSource(level, LevelBasedPermissionSet.ALL.union(customA));
        CommandSourceStack cssUnionB = makeSource(level, LevelBasedPermissionSet.ALL.union(customB));

        List<Object> distinctKeys = List.of(
                unpacker.permissionCacheKey(cssNone),
                unpacker.permissionCacheKey(cssAll),
                unpacker.permissionCacheKey(cssMod),
                unpacker.permissionCacheKey(cssGm),
                unpacker.permissionCacheKey(cssAdmin),
                unpacker.permissionCacheKey(cssOwner),
                unpacker.permissionCacheKey(cssAllPerms),
                unpacker.permissionCacheKey(cssCustomA),
                unpacker.permissionCacheKey(cssCustomB),
                unpacker.permissionCacheKey(cssUnionA1),
                unpacker.permissionCacheKey(cssUnionB)
        );
        for (Object k : distinctKeys) {
            assertNotNull(k, "permissionCacheKey must return non-null key for CommandSourceStack");
        }
        assertEquals(distinctKeys.size(), new HashSet<>(distinctKeys).size(),
                "Distinct PermissionSets MUST produce distinct permissionCacheKeys");
        assertEquals(unpacker.permissionCacheKey(cssAll), unpacker.permissionCacheKey(cssAll2),
                "Identical permission levels on distinct CommandSourceStacks must share cache key");
        assertEquals(unpacker.permissionCacheKey(cssUnionA1), unpacker.permissionCacheKey(cssUnionA2),
                "Equivalent PermissionSetUnions must share cache key");

        //? if >=26.4 {
        ParseContext pcAll = ParseContext.of(cssAll);
        ParseContext pcGm = ParseContext.of(cssGm);
        assertEquals(unpacker.permissionCacheKey(cssAll), unpacker.permissionCacheKey(pcAll));
        assertEquals(unpacker.permissionCacheKey(cssGm), unpacker.permissionCacheKey(pcGm));
        assertNotEquals(unpacker.permissionCacheKey(pcAll), unpacker.permissionCacheKey(pcGm));
        //? }

        // End-to-end Packrat macro isolation test
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(LiteralArgumentBuilder.<CommandSourceStack>literal("admin_op")
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("secret")
                        .requires(src -> src.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER))
                        .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("v", IntegerArgumentType.integer())
                                .executes(c -> 1)))
                .then(LiteralArgumentBuilder.<CommandSourceStack>literal("public")
                        .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument("v", IntegerArgumentType.integer())
                                .executes(c -> 2))));

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                dispatcher, McPackratArgumentBindings.createRegistry(), unpacker, PackratEngineConfig.DEFAULT);
        var line = engine.compileLine("admin_op $(mode) $(val)");

        Map<String, Object> secretArgs = Map.of("mode", "secret", "val", 10);
        // Privileged GM populates cache entry for (GAMEMASTER, ["secret"])
        assertTrue(line.instantiate(cssGm, secretArgs).succeeded(),
                "GAMEMASTER must be allowed to instantiate privileged branch");
        // Unprivileged ALL source MUST NOT hit GAMEMASTER's cached entry!
        assertFalse(line.instantiate(cssAll, secretArgs).succeeded(),
                "Unprivileged source MUST NOT poison/reuse privileged Packrat macro entry");
    }

    // =========================================================================
    // 6. A-P1-08 & Selector Self-Only cleanup: hasSelectedScore, getSelectedScore,
    //    Mc26ArgUnpacker.unpackScoreHolders(isSelfOnly), and RuntimeBridgeContract
    // =========================================================================

    @Test
    void a_p1_08_selectedScoreSingleHolderRuleAndSelfOnlyScoreHolderUnpacking() throws Exception {
        StubServer srv = makeServerWithLevel();
        StubLevel level = levelOf(srv);

        Objective obj = srv.scoreboard.addObjective(
                "pts", ObjectiveCriteria.DUMMY, Component.literal("pts"),
                ObjectiveCriteria.RenderType.INTEGER, false, null);

        StubNbtMarker eWithScore = makeEntity(level, "one_scored", "dup_both");
        StubNbtMarker eNoScore = makeEntity(level, "one_unscored");
        StubNbtMarker eSecondScored = makeEntity(level, "dup_both");
        level.entities.addAll(List.of(eWithScore, eNoScore, eSecondScored));

        srv.scoreboard.getOrCreatePlayerScore(eWithScore, obj).set(77);
        srv.scoreboard.getOrCreatePlayerScore(eSecondScored, obj).set(99);

        SelectorPlan zeroPlan = SelectorPlan.parse("@e[tag=nobody]");
        SelectorPlan oneScoredPlan = SelectorPlan.parse("@e[tag=one_scored]");
        SelectorPlan oneUnscoredPlan = SelectorPlan.parse("@e[tag=one_unscored]");
        SelectorPlan twoScoredPlan = SelectorPlan.parse("@e[tag=dup_both]");

        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, null, 0, 0, 0, zeroPlan, "pts"));
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, null, 0, 0, 0, zeroPlan, "pts"));

        assertTrue(ScoreRuntimeOps.hasSelectedScore(level, null, 0, 0, 0, oneScoredPlan, "pts"));
        assertEquals(77, ScoreRuntimeOps.getSelectedScore(level, null, 0, 0, 0, oneScoredPlan, "pts"));

        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, null, 0, 0, 0, oneUnscoredPlan, "pts"));
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, null, 0, 0, 0, oneUnscoredPlan, "pts"));

        // Multi-entity selector MUST enforce Vanilla single-holder rule (entities.size() != 1 -> false / 0)
        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, null, 0, 0, 0, twoScoredPlan, "pts"),
                "hasSelectedScore must return false when selector matches >1 entity");
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, null, 0, 0, 0, twoScoredPlan, "pts"),
                "getSelectedScore must return 0 when selector matches >1 entity");

        // Mc26ArgUnpacker.unpackScoreHolders must use plan.isSelfOnly()!
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;
        EntitySelector esPlainSelf = new EntitySelectorParser(new StringReader("@s"), true).parse();
        EntitySelector esSelfPlayer = new EntitySelectorParser(new StringReader("@s[type=player]"), true).parse();
        EntitySelector esSelfGm = new EntitySelectorParser(new StringReader("@s[gamemode=survival]"), true).parse();
        EntitySelector esSelfName = new EntitySelectorParser(new StringReader("@s[name=Alex]"), true).parse();
        EntitySelector esSelfTag = new EntitySelectorParser(new StringReader("@s[tag=active]"), true).parse();

        IdentityHashMap<EntitySelector, String> captured = new IdentityHashMap<>();
        captured.put(esPlainSelf, "@s");
        captured.put(esSelfPlayer, "@s[type=player]");
        captured.put(esSelfGm, "@s[gamemode=survival]");
        captured.put(esSelfName, "@s[name=Alex]");
        captured.put(esSelfTag, "@s[tag=active]");

        Mc26ArgUnpacker.beginSelectorCaptureScope(captured);
        try {
            com.mcfjit.ir.model.ScoreHolder hPlain =
                    unpacker.unpackScoreHolders(new ScoreHolderArgument.SelectorResult(esPlainSelf));
            assertInstanceOf(com.mcfjit.ir.model.ScoreHolder.SelfEntity.class, hPlain,
                    "@s without filters must unpack to ScoreHolder.SelfEntity");

            for (EntitySelector filteredSelf : List.of(esSelfPlayer, esSelfGm, esSelfName, esSelfTag)) {
                com.mcfjit.ir.model.ScoreHolder hFiltered =
                        unpacker.unpackScoreHolders(new ScoreHolderArgument.SelectorResult(filteredSelf));
                assertInstanceOf(com.mcfjit.ir.model.ScoreHolder.Selected.class, hFiltered,
                        "Filtered @s selector " + captured.get(filteredSelf)
                                + " MUST unpack to ScoreHolder.Selected, NEVER SelfEntity");
            }
        } finally {
            Mc26ArgUnpacker.endSelectorCaptureScope();
        }

        // Full RuntimeBridgeContract verification across all 7 domains
        FrontendOps.ensureRegistered();
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));
    }

    @Test
    void perf_mc264BrigadierWrapperArgumentUnwrapsToTypedIntBinderForNativeMacroLifting() {
        //? if >=26.4 {
        com.mojang.brigadier.arguments.ArgumentType<Integer> wrappedInt =
                net.minecraft.commands.arguments.IntegerArgument.integer(0, 100);
        com.mojang.brigadier.arguments.ArgumentType<?> unwrapped =
                Mc26ArgUnpacker.DEFAULT.unwrapBrigadierArgumentType(wrappedInt);
        com.mojang.brigadier.arguments.IntegerArgumentType iat =
                assertInstanceOf(com.mojang.brigadier.arguments.IntegerArgumentType.class, unwrapped,
                        "MC 26.4+ IntegerArgument wrapper MUST unwrap to IntegerArgumentType for IntBinder fast-path");
        assertEquals(0, iat.getMinimum());
        assertEquals(100, iat.getMaximum());

        com.mojang.brigadier.arguments.ArgumentType<Double> wrappedDouble =
                net.minecraft.commands.arguments.DoubleArgument.doubleArg(-10.0, 10.0);
        com.mojang.brigadier.arguments.DoubleArgumentType dat = assertInstanceOf(
                com.mojang.brigadier.arguments.DoubleArgumentType.class,
                Mc26ArgUnpacker.DEFAULT.unwrapBrigadierArgumentType(wrappedDouble));
        assertEquals(-10.0, dat.getMinimum(), 1e-9);
        assertEquals(10.0, dat.getMaximum(), 1e-9);
        //? } else {
        //com.mojang.brigadier.arguments.IntegerArgumentType iat =
        //        com.mojang.brigadier.arguments.IntegerArgumentType.integer(0, 100);
        //assertSame(iat, Mc26ArgUnpacker.DEFAULT.unwrapBrigadierArgumentType(iat));
        //? }
    }
}
