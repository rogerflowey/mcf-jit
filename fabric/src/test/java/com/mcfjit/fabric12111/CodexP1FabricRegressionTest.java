package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.template.PolymorphicMacroCache;
import com.mcfjit.frontend.template.TemplateContextChain;
import com.mcfjit.ir.model.CompiledPath;
import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.runtime.ExecOutcome;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.brigadier.builder.RequiredArgumentBuilder;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.core.RegistryAccess;
import net.minecraft.nbt.ByteArrayTag;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.LongArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.level.storage.CommandStorage;
//? if >=1.21.6 {
import net.minecraft.world.level.storage.ValueOutput;
//? }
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
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Focused regression tests for verified Codex P1 findings in {@code :fabric}:
 * <ul>
 *   <li><b>A-P1-05 &amp; A-P1-08</b>: {@code ScoreRuntimeOps.hasSelectedScore/getSelectedScore},
 *       {@code NbtRuntimeOps.storageDataCount}, {@code EntityRuntimeOps.entityDataCount}, and
 *       100% {@link RuntimeBridgeContract} verification.</li>
 *   <li><b>A-P1-07</b>: {@link Mc121ArgUnpacker#permissionCacheKey(Object)} distinguishes
 *       permission levels across MC 1.21.1–1.21.11 and prevents cross-permission
 *       {@link PolymorphicMacroCache} poisoning.</li>
 *   <li><b>B-P1-01</b>: Compiled macro dispatch reads authoritative schemas from
 *       {@link TieredCallSiteRuntime#compiledMacroParams(ResourceId)} even after LRU cache eviction,
 *       and fails closed to {@link ExecOutcome#PRE_EXEC_FALLBACK} when schema is genuinely missing.</li>
 * </ul>
 */
class CodexP1FabricRegressionTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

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

    private static HiddenClassLoader.LoadedClass fakeLoadedClass(MethodHandle mh) {
        return new HiddenClassLoader.LoadedClass(CodexP1FabricRegressionTest.class, mh, new byte[0], ConstPool.EMPTY);
    }

    private static CommandSourceStack makeSource(MinecraftServer server, int permLevel) {
        return new CommandSourceStack(
                CommandSource.NULL,
                Vec3.ZERO,
                Vec2.ZERO,
                null,
                //? if >=1.21.11 {
                switch (permLevel) {
                    case 0 -> LevelBasedPermissionSet.ALL;
                    case 1 -> LevelBasedPermissionSet.MODERATOR;
                    case 2 -> LevelBasedPermissionSet.GAMEMASTER;
                    case 3 -> LevelBasedPermissionSet.ADMIN;
                    default -> LevelBasedPermissionSet.OWNER;
                },
                //? } else {
                //permLevel,
                //? }
                "PermTest" + permLevel,
                Component.literal("PermTest" + permLevel),
                server,
                null
        );
    }

    // =========================================================================
    // 1. B-P1-01 — Compiled macro schema survives LRU eviction & fails closed when missing
    // =========================================================================

    @Test
    void bP1_01_compiledMacroBindsArgsAfterMacroParamCacheEvictionAndFailsClosedWhenMissing() throws Throwable {
        MinecraftServer server = newStubServer();
        ServerJitManager mgr = ServerJitManager.getOrCreate(server);

        ResourceId fnId = ResourceId.parse("codex:evicted_macro");
        List<MacroParamSchema> params = List.of(
                new MacroParamSchema("count", MacroParamSchema.MacroParamType.INT),
                new MacroParamSchema("label", MacroParamSchema.MacroParamType.STRING)
        );

        AtomicInteger calls = new AtomicInteger(0);
        AtomicReference<Object[]> capturedArgs = new AtomicReference<>();
        MethodHandle body = MethodHandles.lookup().findStatic(
                CodexP1FabricRegressionTest.class, "captureMacroBody",
                MethodType.methodType(void.class, AtomicInteger.class, AtomicReference.class,
                        JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class,
                        float.class, float.class, int.class, String.class, Object[].class)
        ).bindTo(calls).bindTo(capturedArgs);

        mgr.registerMacroParams(fnId, params);
        TieredCallSiteRuntime.FunctionSlot slot = mgr.runtime().installCompiledSlotForTest(
                fnId, true, fakeLoadedClass(body), params);

        // Simulate LRU eviction of activeGeneration.macroParamSchemas while compiled slot stays installed!
        mgr.evictMacroParamCacheForTest(fnId);
        mgr.clearMacroParamCacheForTest();

        assertEquals(params, mgr.macroParamsFor(fnId),
                "macroParamsFor MUST return authoritative compiled schema from TieredCallSiteRuntime even after LRU eviction");

        CompoundTag validArgs = new CompoundTag();
        validArgs.putInt("count", 42);
        validArgs.putString("label", "ruby");

        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);

        ExecOutcome outcome = mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld",
                validArgs, null, null, false, false);
        assertEquals(ExecOutcome.EXECUTED_OK, outcome);
        assertEquals(1, calls.get());
        assertArrayEquals(new Object[]{42, "ruby"}, capturedArgs.get(),
                "Compiled macro MUST receive exact bound args after LRU eviction (NEVER EMPTY_ARGS/0/\"\")");

        // prepareFunctionCommandCall must also bind cleanly from authoritative compiled schema
        MacroFunction<CommandSourceStack> stubMacroFn = alloc(MacroFunction.class);
        setField(stubMacroFn, MacroFunction.class, "id", McIds.tryParse("codex:evicted_macro"));
        setField(stubMacroFn, MacroFunction.class, "parameters", List.of("count", "label"));
        ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(stubMacroFn, true, validArgs);
        assertNotNull(prepared, "prepareFunctionCommandCall must succeed using compiledMacroParams after LRU eviction");
        assertArrayEquals(new Object[]{42, "ruby"}, prepared.preparedMacroArgs());

        // Incompatible/missing arg must still fail closed after LRU eviction
        CompoundTag badArgs = new CompoundTag();
        badArgs.putString("count", "not_an_int");
        badArgs.putString("label", "ruby");
        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld",
                badArgs, null, null, false, false));
        assertNull(mgr.prepareFunctionCommandCall(stubMacroFn, true, badArgs));
        assertEquals(1, calls.get());

        // Genuinely missing schema (stale/invalidated generation or uncompiled slot with null compiledState):
        // MUST fail closed to PRE_EXEC_FALLBACK / null and NEVER substitute EMPTY_ARGS!
        setField(slot, TieredCallSiteRuntime.FunctionSlot.class, "compiledState", null);
        // Slot tier is still TIER_1_COMPILED, compiledState is null -> compiledMacroParams returns null!
        assertNull(mgr.runtime().compiledMacroParams(fnId));
        assertNull(mgr.macroParamsFor(fnId),
                "Compiled-tier slot with missing CompiledSlotState MUST return null schema (never fall back to LRU/empty)");

        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, mgr.tryInvokeFromRuntime(
                fnId, state, null, null, 0, 0, 0, 0f, 0f, 0, "minecraft:overworld",
                validArgs, null, null, false, false),
                "tryInvokeFromRuntime MUST fail closed to PRE_EXEC_FALLBACK when compiled macro schema is missing");
        assertNull(mgr.prepareFunctionCommandCall(stubMacroFn, true, validArgs),
                "prepareFunctionCommandCall MUST fail closed when compiled macro schema is missing");
        CommandSourceStack source = makeSource(server, 2);
        assertEquals(ExecOutcome.PRE_EXEC_FALLBACK, mgr.tryExecuteEntry(stubMacroFn, source, validArgs, null),
                "tryExecuteEntry MUST fail closed to PRE_EXEC_FALLBACK when compiled macro schema is missing");
        assertEquals(1, calls.get(), "Compiled body must NEVER be invoked with synthetic EMPTY_ARGS");
    }

    @SuppressWarnings("unused")
    private static void captureMacroBody(
            AtomicInteger calls,
            AtomicReference<Object[]> capturedArgs,
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags, String dim, Object[] args
    ) {
        calls.incrementAndGet();
        capturedArgs.set(args != null ? args.clone() : null);
    }

    // =========================================================================
    // 2. A-P1-07 — Mc121ArgUnpacker.permissionCacheKey isolates permission levels
    // =========================================================================

    @Test
    void aP1_07_permissionCacheKeyDistinguishesAllPermissionLevelsAndIsolatesPolymorphicMacroCache() {
        MinecraftServer server = newStubServer();
        Mc121ArgUnpacker unpacker = new Mc121ArgUnpacker();

        CommandSourceStack lvl0 = makeSource(server, 0);
        CommandSourceStack lvl1 = makeSource(server, 1);
        CommandSourceStack lvl2 = makeSource(server, 2);
        CommandSourceStack lvl3 = makeSource(server, 3);
        CommandSourceStack lvl4 = makeSource(server, 4);
        CommandSourceStack lvl2Copy = makeSource(server, 2);

        List<Object> keys = List.of(
                unpacker.permissionCacheKey(lvl0),
                unpacker.permissionCacheKey(lvl1),
                unpacker.permissionCacheKey(lvl2),
                unpacker.permissionCacheKey(lvl3),
                unpacker.permissionCacheKey(lvl4)
        );
        for (Object k : keys) {
            assertNotNull(k, "CommandSourceStack must produce a non-null permissionCacheKey");
        }
        assertEquals(5, new HashSet<>(keys).size(),
                "All 5 Vanilla permission levels (0..4) MUST produce distinct cache keys");
        assertEquals(unpacker.permissionCacheKey(lvl2), unpacker.permissionCacheKey(lvl2Copy),
                "Two sources with identical permission level MUST share the same cache key");
        assertNull(unpacker.permissionCacheKey("not_a_command_source"));
        assertNull(unpacker.permissionCacheKey(null));

        //? if >=1.21.11 {
        CommandSourceStack noPerms = lvl0.withPermission(PermissionSet.NO_PERMISSIONS);
        CommandSourceStack allPerms = lvl0.withPermission(PermissionSet.ALL_PERMISSIONS);
        assertNotEquals(unpacker.permissionCacheKey(noPerms), unpacker.permissionCacheKey(allPerms),
                "NO_PERMISSIONS and ALL_PERMISSIONS MUST produce distinct cache keys on 1.21.11+");
        //? }

        // End-to-end PolymorphicMacroCache isolation: op source caches restricted branch; lvl0 must NOT reuse it!
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        dispatcher.register(
                LiteralArgumentBuilder.<CommandSourceStack>literal("restricted")
                        .then(LiteralArgumentBuilder.<CommandSourceStack>literal("admin_op")
                                //? if >=1.21.11 {
                                .requires(Commands.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                //? } else {
                                //.requires(src -> src.hasPermission(Commands.LEVEL_GAMEMASTERS))
                                //? }
                                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument(
                                                "n", IntegerArgumentType.integer())
                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "n"))))
                        .then(LiteralArgumentBuilder.<CommandSourceStack>literal("public_op")
                                .then(RequiredArgumentBuilder.<CommandSourceStack, Integer>argument(
                                                "n", IntegerArgumentType.integer())
                                        .executes(ctx -> IntegerArgumentType.getInteger(ctx, "n"))))
        );

        PolymorphicMacroCache<CommandSourceStack> poly = PolymorphicMacroCache
                .createAuto(dispatcher, "restricted $(op) $(n)", lvl2, unpacker)
                .orElseThrow(() -> new AssertionError("Expected structural PolymorphicMacroCache for $(op)"));

        Map<String, Object> adminArgs = Map.of("op", "admin_op", "n", 7);
        Optional<TemplateContextChain<CommandSourceStack>> privileged =
                poly.lookupOrSpecialize(adminArgs, lvl2, unpacker);
        assertTrue(privileged.isPresent(), "Privileged source must specialize admin_op");

        Optional<TemplateContextChain<CommandSourceStack>> unprivileged =
                poly.lookupOrSpecialize(adminArgs, lvl0, unpacker);
        assertTrue(unprivileged.isEmpty(),
                "Unprivileged source MUST NOT hit privileged source's cached admin_op specialization!");
    }

    // =========================================================================
    // 3. A-P1-05 & A-P1-08 — Selected scores, storageDataCount, entityDataCount, ABI contract
    // =========================================================================

    @Test
    void aP1_05_selectedScoreEnforcesVanillaSingleHolderRule() {
        ServerScoreboard sb = new ServerScoreboard(null);
        Objective pts = sb.addObjective("pts", ObjectiveCriteria.DUMMY,
                Component.literal("pts"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        sb.addObjective("empty_obj", ObjectiveCriteria.DUMMY,
                Component.literal("empty_obj"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        Entity e1 = stubNbtEntity(new CompoundTag(), "solo", "group");
        Entity e2 = stubNbtEntity(new CompoundTag(), "group");
        sb.getOrCreatePlayerScore(e1, pts).set(77);
        sb.getOrCreatePlayerScore(e2, pts).set(99);

        StubServerLevel level = alloc(StubServerLevel.class);
        level.scoreboard = sb;
        level.entities = List.of(e1, e2);

        // 0 matching entities -> false / 0
        SelectorPlan none = SelectorPlan.parse("@e[tag=nobody]");
        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, none, "pts"));
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, e1, 0, 0, 0, none, "pts"));

        // 1 matching entity -> exact score
        SelectorPlan solo = SelectorPlan.parse("@e[tag=solo]");
        assertTrue(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, solo, "pts"));
        assertEquals(77, ScoreRuntimeOps.getSelectedScore(level, e1, 0, 0, 0, solo, "pts"));
        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, solo, "empty_obj"));
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, e1, 0, 0, 0, solo, "empty_obj"));
        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, solo, "missing_obj"));

        // 2 matching entities -> Vanilla single-holder rule MUST return false / 0!
        SelectorPlan multi = SelectorPlan.parse("@e[tag=group]");
        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, multi, "pts"),
                "hasSelectedScore MUST enforce Vanilla single-holder rule when >1 entities match");
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, e1, 0, 0, 0, multi, "pts"),
                "getSelectedScore MUST enforce Vanilla single-holder rule when >1 entities match");

        // limit=1 narrows to 1 entity -> succeeds
        SelectorPlan limited = SelectorPlan.parse("@e[tag=group,limit=1]");
        assertTrue(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, limited, "pts"));
        assertEquals(77, ScoreRuntimeOps.getSelectedScore(level, e1, 0, 0, 0, limited, "pts"));

        // @s selector
        SelectorPlan self = SelectorPlan.parse("@s");
        assertTrue(ScoreRuntimeOps.hasSelectedScore(level, e1, 0, 0, 0, self, "pts"));
        assertEquals(77, ScoreRuntimeOps.getSelectedScore(level, e1, 0, 0, 0, self, "pts"));
        assertFalse(ScoreRuntimeOps.hasSelectedScore(level, null, 0, 0, 0, self, "pts"));
        assertEquals(0, ScoreRuntimeOps.getSelectedScore(level, null, 0, 0, 0, self, "pts"));
    }

    @Test
    void aP1_08_storageDataCountAndEntityDataCountMatchVanillaCountsAndContract() {
        // 1. RuntimeBridgeContract 100% verification across all 7 domains
        FrontendOps.ensureRegistered();
        assertDoesNotThrow(() -> RuntimeBridgeContract.verifyImplementation(
                ServerJitManager.ABI, ServerJitManager.DOMAIN_CLASSES));

        // 2. NbtRuntimeOps.storageDataCount
        InMemoryCommandStorage storage = alloc(InMemoryCommandStorage.class);
        storage.data = new HashMap<>();
        MinecraftServer server = newStubServer();
        setField(server, MinecraftServer.class, "commandStorage", storage);

        StubServerLevel level = alloc(StubServerLevel.class);
        level.stubServer = server;
        setField(server, MinecraftServer.class, "levels", Map.of(net.minecraft.world.level.Level.OVERWORLD, level));

        ResourceId ns = ResourceId.parse("codex:bag");
        CompoundTag root = new CompoundTag();
        root.putInt("score", 5);
        ListTag items = new ListTag();
        CompoundTag i1 = new CompoundTag();
        i1.putString("kind", "gem");
        CompoundTag i2 = new CompoundTag();
        i2.putString("kind", "ore");
        CompoundTag i3 = new CompoundTag();
        i3.putString("kind", "gem");
        items.add(i1);
        items.add(i2);
        items.add(i3);
        root.put("items", items);
        root.put("bytes", new ByteArrayTag(new byte[]{10, 20}));
        root.put("longs", new LongArrayTag(new long[]{100L, 200L, 300L}));
        storage.set(McIds.tryParse("codex:bag"), root);

        assertEquals(0, NbtRuntimeOps.storageDataCount(level, ResourceId.parse("codex:missing"), CompiledPath.parse("items[]")));
        assertEquals(0, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("absent")));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.ROOT));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("score")));
        assertEquals(3, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("items[]")));
        assertEquals(2, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("items[{kind:\"gem\"}]")));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("items[{kind:\"ore\"}]")));
        assertEquals(0, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("items[{kind:\"wood\"}]")));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("bytes[1]")));
        assertEquals(0, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("bytes[5]")));
        assertEquals(1, NbtRuntimeOps.storageDataCount(level, ns, CompiledPath.parse("longs[2]")));

        // 3. EntityRuntimeOps.entityDataCount (selective NBT extraction + multi-match + single-entity rule)
        CompoundTag entNbt = new CompoundTag();
        entNbt.put("Items", items.copy());
        entNbt.putByte("CustomFlag", (byte) 1);
        ListTag tagsNbt = new ListTag();
        tagsNbt.add(StringTag.valueOf("alpha"));
        tagsNbt.add(StringTag.valueOf("beta"));
        tagsNbt.add(StringTag.valueOf("gamma"));
        entNbt.put("Tags", tagsNbt);

        StubNbtMarker e1 = stubNbtEntity(entNbt, "alpha", "beta", "gamma", "group");
        StubNbtMarker e2 = stubNbtEntity(new CompoundTag(), "group");
        level.entities = List.of(e1, e2);

        assertEquals(1, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("Tags")));
        assertEquals(3, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("Tags[]")));
        assertEquals(3, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("Items[]")));
        assertEquals(2, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("Items[{kind:\"gem\"}]")));
        assertEquals(3, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("{CustomFlag:1b}.Items[]")));
        assertEquals(0, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("{CustomFlag:0b}.Items[]")));
        assertEquals(0, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, EntityRef.SELF, CompiledPath.parse("MissingKey")));

        // Single-entity selector resolution: 1 match succeeds, 0 or >1 matches return tri-state -1 (error/abort)!
        EntityRef singleSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=alpha]"));
        EntityRef multiSel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=group]"));
        EntityRef emptySel = new EntityRef.SingleSelector(SelectorPlan.parse("@e[tag=none]"));

        assertEquals(2, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, singleSel, CompiledPath.parse("Items[{kind:\"gem\"}]")));
        assertEquals(-1, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, multiSel, CompiledPath.parse("Items[]")),
                "entityDataCount MUST return -1 (tri-state abort) when selector matches >1 entities");
        assertEquals(-1, EntityRuntimeOps.entityDataCount(level, e1, 0, 0, 0, emptySel, CompiledPath.parse("Items[]")),
                "entityDataCount MUST return -1 (tri-state abort) when selector matches 0 entities");
    }

    private static StubNbtMarker stubNbtEntity(CompoundTag savedNbt, String... tags) {
        StubNbtMarker e = alloc(StubNbtMarker.class);
        e.savedNbt = savedNbt;
        UUID uuid = UUID.randomUUID();
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", EntityType.MARKER);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", Vec3.ZERO);
        setField(e, Entity.class, "deltaMovement", Vec3.ZERO);
        return e;
    }

    static final class StubServerLevel extends ServerLevel {
        ServerScoreboard scoreboard;
        List<Entity> entities;
        MinecraftServer stubServer;

        StubServerLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public ServerScoreboard getScoreboard() { return scoreboard; }
        @Override public Iterable<Entity> getAllEntities() { return entities != null ? entities : List.of(); }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public MinecraftServer getServer() { return stubServer; }
    }

    static final class InMemoryCommandStorage extends CommandStorage {
        Map<net.minecraft.resources.Identifier, CompoundTag> data;

        InMemoryCommandStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(net.minecraft.resources.Identifier id) {
            CompoundTag found = data.get(id);
            return found != null ? found : new CompoundTag();
        }

        @Override
        public void set(net.minecraft.resources.Identifier id, CompoundTag nbt) {
            data.put(id, nbt);
        }
    }

    static final class StubNbtMarker extends Marker {
        CompoundTag savedNbt;

        StubNbtMarker() {
            super(EntityType.MARKER, null);
        }

        @Override
        public RegistryAccess registryAccess() {
            return RegistryAccess.EMPTY;
        }

        //? if >=1.21.6 {
        @Override
        public void saveWithoutId(ValueOutput out) {
            if (savedNbt == null) return;
            for (String key : savedNbt.keySet()) {
                net.minecraft.nbt.Tag t = savedNbt.get(key);
                if (t != null) {
                    out.store(key, com.mojang.serialization.Codec.PASSTHROUGH,
                            new com.mojang.serialization.Dynamic<>(net.minecraft.nbt.NbtOps.INSTANCE, t.copy()));
                }
            }
        }
        //? } else {
        //@Override
        //public CompoundTag saveWithoutId(CompoundTag out) {
        //    if (savedNbt != null) {
        //        for (String key : savedNbt.getAllKeys()) {
        //            net.minecraft.nbt.Tag t = savedNbt.get(key);
        //            if (t != null) {
        //                out.put(key, t.copy());
        //            }
        //        }
        //    }
        //    return out;
        //}
        //? }
    }
}
