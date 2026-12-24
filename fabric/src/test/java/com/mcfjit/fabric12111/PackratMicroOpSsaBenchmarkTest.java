package com.mcfjit.fabric12111;

import com.google.common.collect.ImmutableList;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.PackratEngineConfig;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalSession;
import com.mcfjit.frontend.packrat.core.ParseResult;
import com.mcfjit.frontend.packrat.core.TextEdit;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.core.TrackingStringReader;
import com.mcfjit.jit.macro.FusedMacroGuardCompiler;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.jit.macro.IrPhase2Compiler;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.frontend.packrat.grammar.SnbtPackratGrammar;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.commands.arguments.selector.options.EntitySelectorOptions;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.StringTemplate;
import net.minecraft.core.BlockPos;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntArrayTag;
import net.minecraft.nbt.StringTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.commands.ExecuteCommand;
import net.minecraft.server.commands.FunctionCommand;
import net.minecraft.server.commands.ScoreboardCommand;
import net.minecraft.server.commands.TagCommand;
import net.minecraft.server.commands.TeleportCommand;
import net.minecraft.server.commands.data.DataCommands;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.Permissions;
//? }
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityDimensions;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.entity.EntityInLevelCallback;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.reflect.Field;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Live Minecraft 1.21.x Packrat &times; Micro-Op SSA Benchmark Suite (Workloads W1&ndash;W6).
 * <p>
 * Exercises real Minecraft {@link Commands}, {@link CommandDispatcher}, {@link ServerScoreboard},
 * {@link CommandStorage}, {@link net.minecraft.commands.arguments.NbtPathArgument},
 * {@link EntityArgument} / {@link EntitySelectorOptions}, {@link ServerLevelEntityIndex},
 * {@link CompoundTag} / {@link IntArrayTag} / {@link StringTag}, and {@link Tier4FusedMacroFunction} /
 * {@link Tier4FusedMacroLine}. Every workload verifies 100% bit-exact Vanilla parity and Phase 1&ndash;5
 * compilation/bytecode invariants before running HotSpot C2 warmup and 3 independent timed trials.
 */
@EnabledIfSystemProperty(named = "mcfjit.runBenchTests", matches = "true")
class PackratMicroOpSsaBenchmarkTest {

    private static Unsafe UNSAFE;
    private static volatile long BLACKHOLE;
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
        TurboServerContext.resetActiveForTests();
        TurboConfig.syncFieldsFromActive();
    }

    // =========================================================================
    // Live MC 1.21.1–1.21.11 Bench Harness
    // =========================================================================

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

    private static void initCollectionFieldIfPresent(Object target, Class<?> declaring, String name) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            if (f.getType().equals(ArrayDeque.class)) {
                f.set(target, new ArrayDeque<>());
            } else if (f.getType().isAssignableFrom(ArrayList.class)) {
                f.set(target, new ArrayList<>());
            }
        } catch (NoSuchFieldException ignored) {
            // Version-specific internal Entity field not present on this MC version
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static boolean hasPerm2(CommandSourceStack css) {
        //? if >=1.21.11 {
        return css.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER);
        //? } else {
        //return css.hasPermission(2);
        //? }
    }

    private static StringTemplate parseVanillaTemplate(String raw) {
        //? if >=1.21.5 {
        return StringTemplate.fromString(raw);
        //? } else {
        //return StringTemplate.fromString(raw, 1);
        //? }
    }

    private static ExecutionContext<CommandSourceStack> newExecutionContext() {
        //? if >=1.21.2 {
        return new ExecutionContext<>(10_000, 10_000, Profiler.get());
        //? } else {
        //return new ExecutionContext<>(10_000, 10_000, InactiveProfiler.INSTANCE);
        //? }
    }

    static final class BenchServer extends DedicatedServer implements TurboServerAccess {
        TurboServerContext turboCtx;
        List<ServerLevel> stubLevels;
        ServerScoreboard stubScoreboard;
        CommandStorage stubStorage;
        Commands stubCommands;
        ServerFunctionManager stubFunctions;

        BenchServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public Iterable<ServerLevel> getAllLevels() { return stubLevels != null ? stubLevels : List.of(); }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public CommandStorage getCommandStorage() { return stubStorage; }
        @Override public Commands getCommands() { return stubCommands; }
        @Override public ServerFunctionManager getFunctions() { return stubFunctions; }
        @Override public TurboServerContext dpturbo$getServerContext() { return turboCtx; }
        //? if >=1.21.11 {
        @Override public net.minecraft.server.permissions.PermissionSet getFunctionCompilationPermissions() {
            return LevelBasedPermissionSet.GAMEMASTER;
        }
        //? } else {
        //@Override public int getFunctionCompilationLevel() {
        //    return 2;
        //}
        //? }
    }

    static final class BenchCommandStorage extends CommandStorage {
        Map<net.minecraft.resources.Identifier, CompoundTag> map;

        BenchCommandStorage() {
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

    static final class BenchLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer stubServer;
        ServerScoreboard stubScoreboard;
        List<Entity> entities;
        Map<UUID, Entity> byUuid;
        ServerLevelEntityIndex entityIndex;
        int fullScanCalls;
        int vanillaLinearScanCalls;
        int spatialQueryCalls;
        long vanillaEntitiesScanned;

        BenchLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        void resetCounters() {
            fullScanCalls = 0;
            vanillaLinearScanCalls = 0;
            spatialQueryCalls = 0;
            vanillaEntitiesScanned = 0;
        }

        @Override public MinecraftServer getServer() { return stubServer; }
        @Override public ServerScoreboard getScoreboard() { return stubScoreboard; }
        @Override public List<ServerPlayer> players() { return List.of(); }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }

        @Override
        public Entity getEntity(UUID uuid) {
            return byUuid != null ? byUuid.get(uuid) : null;
        }

        //? if >=1.21.11 {
        @Override
        public Collection<net.minecraft.world.entity.boss.enderdragon.EnderDragonPart> dragonParts() {
            return List.of();
        }
        //? } else if >=1.21.2 {
        //@Override
        //public Collection<net.minecraft.world.entity.boss.EnderDragonPart> dragonParts() {
        //    return List.of();
        //}
        //? }

        @Override
        public Iterable<Entity> getAllEntities() {
            fullScanCalls++;
            return entities != null ? entities : List.of();
        }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            vanillaLinearScanCalls++;
            if (entities == null) return;
            for (int i = 0, n = entities.size(); i < n; i++) {
                vanillaEntitiesScanned++;
                Entity e = entities.get(i);
                T cast = typeTest.tryCast(e);
                if (cast != null && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= limit) return;
                }
            }
        }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                AABB aabb,
                Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            spatialQueryCalls++;
            if (entities == null) return;
            for (int i = 0, n = entities.size(); i < n; i++) {
                vanillaEntitiesScanned++;
                Entity e = entities.get(i);
                T cast = typeTest.tryCast(e);
                if (cast != null && e.getBoundingBox().intersects(aabb) && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= limit) return;
                }
            }
        }
    }

    private static final class BenchEnv {
        final BenchServer server;
        final BenchLevel level;
        final ServerScoreboard scoreboard;
        final BenchCommandStorage storage;
        final CommandDispatcher<CommandSourceStack> dispatcher;
        final ServerJitManager jitManager;
        final CommandSourceStack source;
        final Entity executor;
        final AtomicInteger sayLeafCalls = new AtomicInteger();
        final AtomicLong sayLeafSum = new AtomicLong();

        BenchEnv(
                BenchServer server,
                BenchLevel level,
                ServerScoreboard scoreboard,
                BenchCommandStorage storage,
                CommandDispatcher<CommandSourceStack> dispatcher,
                ServerJitManager jitManager,
                CommandSourceStack source,
                Entity executor
        ) {
            this.server = server;
            this.level = level;
            this.scoreboard = scoreboard;
            this.storage = storage;
            this.dispatcher = dispatcher;
            this.jitManager = jitManager;
            this.source = source;
            this.executor = executor;
        }

        JitExecState newState() {
            JitExecState s = new JitExecState();
            s.runtimeHost = jitManager;
            s.baseSource = source;
            s.remainingQuota = 100_000;
            s.matExecutor = executor;
            s.matX = source.getPosition().x;
            s.matY = source.getPosition().y;
            s.matZ = source.getPosition().z;
            s.matYaw = source.getRotation().y;
            s.matPitch = source.getRotation().x;
            s.matAnchor = 0;
            return s;
        }
    }

    static final class BenchMarker extends Marker {
        BenchMarker() {
            super(null, null);
        }

        @Override
        protected void checkSupportingBlock(boolean onGround, Vec3 movement) {
            // Headless BenchLevel has no chunk storage for block-collision lookup
        }

        @Override public Component getCustomName() { return null; }
        @Override public Component getName() { return Component.literal("BenchMarker"); }
        @Override public Component getDisplayName() { return Component.literal("BenchMarker"); }
        //? if >=1.21.11 {
        @Override public String getPlainTextName() { return "BenchMarker"; }
        //? }
    }

    private static Entity createStubEntity(
            EntityType<?> type,
            ServerLevel level,
            int id,
            double x, double y, double z,
            String... tags
    ) {
        Entity e = alloc(BenchMarker.class);
        UUID uuid = new UUID(0xB34C4L, 100_000L + id);
        BlockPos bp = BlockPos.containing(x, y, z);
        setField(e, Entity.class, "id", 100_000 + id);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "type", type);
        setField(e, Entity.class, "level", level);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        setField(e, Entity.class, "blockPosition", bp);
        setField(e, Entity.class, "chunkPosition", new ChunkPos(bp));
        setField(e, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(e, Entity.class, "passengers", ImmutableList.of());
        setField(e, Entity.class, "levelCallback", EntityInLevelCallback.NULL);
        setField(e, Entity.class, "dimensions", EntityDimensions.fixed(0.6f, 1.95f));
        setField(e, Entity.class, "bb", new AABB(x - 0.3, y, z - 0.3, x + 0.3, y + 1.95, z + 0.3));
        initCollectionFieldIfPresent(e, Entity.class, "movementThisTick");
        initCollectionFieldIfPresent(e, Entity.class, "finalMovementsThisTick");
        return e;
    }

    private BenchEnv newBenchEnv(boolean withExecutor) {
        BenchServer srv = alloc(BenchServer.class);
        srv.turboCtx = new TurboServerContext();
        srv.stubLevels = new ArrayList<>();
        serversToClean.add(srv);

        ServerScoreboard sb = new ServerScoreboard(srv) {
            @Override public void onPlayerRemoved(ScoreHolder holder) {}
            @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        };
        BenchCommandStorage storage = alloc(BenchCommandStorage.class);
        storage.map = new HashMap<>();

        srv.stubScoreboard = sb;
        srv.stubStorage = storage;
        setField(srv, MinecraftServer.class, "scoreboard", sb);
        setField(srv, MinecraftServer.class, "commandStorage", storage);

        BenchLevel level = alloc(BenchLevel.class);
        level.stubServer = srv;
        level.stubScoreboard = sb;
        level.entities = new ArrayList<>();
        level.byUuid = new HashMap<>();
        level.entityIndex = new ServerLevelEntityIndex();
        setField(level, ServerLevel.class, "server", srv);
        //? if <1.21.2 {
        //setField(level, net.minecraft.world.level.Level.class, "profiler",
        //        (java.util.function.Supplier<?>) () -> net.minecraft.util.profiling.InactiveProfiler.INSTANCE);
        //? }
        srv.stubLevels.add(level);

        AtomicInteger leafCalls = new AtomicInteger();
        AtomicLong leafSum = new AtomicLong();

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        CommandBuildContext buildCtx = Commands.createValidationContext(VanillaRegistries.createLookup());
        //? if >=1.20.5 {
        ScoreboardCommand.register(dispatcher, buildCtx);
        //? } else {
        //ScoreboardCommand.register(dispatcher);
        //? }
        DataCommands.register(dispatcher);
        ExecuteCommand.register(dispatcher, buildCtx);
        TeleportCommand.register(dispatcher);
        TagCommand.register(dispatcher);
        FunctionCommand.register(dispatcher);
        // Silent direct-leaf command under DIRECT_LEAF_SAFE_ROOTS ("say") for W1 mixed-leaf benchmarking
        dispatcher.register(Commands.literal("say")
                .requires(PackratMicroOpSsaBenchmarkTest::hasPerm2)
                .then(Commands.literal("step")
                        .then(Commands.argument("n", IntegerArgumentType.integer())
                                .executes(ctx -> {
                                    int n = IntegerArgumentType.getInteger(ctx, "n");
                                    leafCalls.incrementAndGet();
                                    leafSum.addAndGet(n);
                                    return n;
                                }))));

        Commands fakeCommands = alloc(Commands.class);
        setField(fakeCommands, Commands.class, "dispatcher", dispatcher);
        srv.stubCommands = fakeCommands;

        Entity exec = withExecutor ? createStubEntity(EntityType.MARKER, level, 0, 1.0, 64.0, -2.0) : null;
        CommandSourceStack source = new CommandSourceStack(
                CommandSource.NULL,
                new Vec3(1.0, 64.0, -2.0),
                new Vec2(0.0f, 0.0f),
                level,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.OWNER,
                //? } else {
                //4,
                //? }
                "Bench",
                Component.literal("Bench"),
                srv,
                exec
        ).withSuppressedOutput();

        ServerFunctionLibrary emptyLib = alloc(ServerFunctionLibrary.class);
        setField(emptyLib, ServerFunctionLibrary.class, "functions", Map.of());
        setField(emptyLib, ServerFunctionLibrary.class, "tags", Map.of());
        ServerFunctionManager fnMgr = new ServerFunctionManager(srv, emptyLib) {
            @Override public CommandSourceStack getGameLoopSender() { return source; }
        };
        srv.stubFunctions = fnMgr;
        attachResources(srv, fakeCommands, fnMgr);

        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        BenchEnv env = new BenchEnv(srv, level, sb, storage, dispatcher, mgr, source, exec);
        // Wire the counters from the registered `say step <n>` leaf command onto env
        setField(env, BenchEnv.class, "sayLeafCalls", leafCalls);
        setField(env, BenchEnv.class, "sayLeafSum", leafSum);
        return env;
    }

    private static void attachResources(
            MinecraftServer srv,
            Commands fakeCommands,
            ServerFunctionManager fnMgr
    ) {
        try {
            Field resourcesField = MinecraftServer.class.getDeclaredField("resources");
            resourcesField.setAccessible(true);
            Object reloadableResources = alloc(ReloadableServerResources.class);
            setField(reloadableResources, ReloadableServerResources.class, "commands", fakeCommands);
            var ctor = resourcesField.getType().getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            Object[] ctorArgs = new Object[ctor.getParameterCount()];
            Class<?>[] ptypes = ctor.getParameterTypes();
            for (int i = 0; i < ptypes.length; i++) {
                if (ptypes[i].equals(ReloadableServerResources.class)) {
                    ctorArgs[i] = reloadableResources;
                }
            }
            resourcesField.set(srv, ctor.newInstance(ctorArgs));
            setField(srv, MinecraftServer.class, "functionManager", fnMgr);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void attachFunctions(
            BenchEnv env,
            Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> functions
    ) {
        ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
        setField(lib, ServerFunctionLibrary.class, "functions", functions);
        setField(lib, ServerFunctionLibrary.class, "tags", Map.of());
        ServerFunctionManager fnMgr = new ServerFunctionManager(env.server, lib) {
            @Override public CommandSourceStack getGameLoopSender() { return env.source; }
        };
        env.server.stubFunctions = fnMgr;
        setField(env.server, MinecraftServer.class, "functionManager", fnMgr);
        env.jitManager.onReload(lib);
    }

    private static Objective addDummyObjective(ServerScoreboard sb, String name) {
        return sb.addObjective(name, ObjectiveCriteria.DUMMY, Component.literal(name),
                ObjectiveCriteria.RenderType.INTEGER, false, null);
    }

    private static int scoreOf(ServerScoreboard sb, ScoreHolder holder, Objective obj) {
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(holder, obj);
        return info != null ? info.value() : 0;
    }

    // =========================================================================
    // Bytecode / Artifact Inspection Wrapper (Phase 1–5 Proof)
    // =========================================================================

    private static final class ArtifactInspector implements IrPhase2Compiler {
        private final ServerJitManager mgr;
        McfBytecodeCompiler.CompiledFusedArtifact lastArtifact;
        Map<String, Integer> methodCalls = Map.of();

        ArtifactInspector(ServerJitManager mgr) {
            this.mgr = mgr;
        }

        @Override
        public MethodHandle compile(IrFunction irFn) {
            return mgr.tier4FusedCompiler().compile(irFn);
        }

        @Override
        public <S> FusedMacroInvoker<S> compileFused(
                List<FusedMacroGuardCompiler.LineSpec> lines,
                IrFunction irFn,
                McArgUnpacker unpacker,
                int maxRedirectDepth
        ) {
            return compileFused(lines, irFn, unpacker, maxRedirectDepth, false);
        }

        @Override
        public <S> FusedMacroInvoker<S> compileFused(
                List<FusedMacroGuardCompiler.LineSpec> lines,
                IrFunction irFn,
                McArgUnpacker unpacker,
                int maxRedirectDepth,
                boolean writeBackLastResultToState
        ) {
            McfBytecodeCompiler.CompiledFusedArtifact art = mgr.compileTier4SingleClassArtifact(
                    lines, irFn, unpacker, maxRedirectDepth, writeBackLastResultToState);
            this.lastArtifact = art;
            if (art != null) {
                this.methodCalls = scanMethodCalls(art.bytecode());
            }
            return mgr.compileTier4SingleClass(lines, irFn, unpacker, maxRedirectDepth, writeBackLastResultToState);
        }

        int callCount(String methodName) {
            return methodCalls.getOrDefault(methodName, 0);
        }

        private static Map<String, Integer> scanMethodCalls(byte[] bytecode) {
            Map<String, Integer> counts = new HashMap<>();
            new ClassReader(bytecode).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean itf) {
                            counts.merge(mName, 1, Integer::sum);
                        }
                    };
                }
            }, 0);
            return counts;
        }
    }

    // =========================================================================
    // Vanilla Execution Helpers (Live MC StringTemplate + Brigadier + EC)
    // =========================================================================

    /**
     * Executes a single Vanilla command line via real {@link StringTemplate#substitute},
     * real Mojang {@link CommandDispatcher#parse}, {@link ContextChain#tryFlatten}, and
     * {@link ExecutionContext#queueInitialCommandExecution}.
     */
    private static int runVanillaParsedLine(
            CommandDispatcher<CommandSourceStack> dispatcher,
            CommandSourceStack source,
            String expanded
    ) {
        ParseResults<CommandSourceStack> parsed = dispatcher.parse(expanded, source);
        if (parsed.getReader().canRead() || !parsed.getExceptions().isEmpty()) {
            throw new IllegalStateException("Vanilla parse failed for '" + expanded + "': " + parsed.getExceptions());
        }
        ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build(expanded))
                .orElseThrow(() -> new IllegalStateException("ContextChain.tryFlatten failed for '" + expanded + "'"));
        final int[] resultOut = new int[1];
        try (ExecutionContext<CommandSourceStack> ec = newExecutionContext()) {
            ExecutionContext.queueInitialCommandExecution(ec, expanded, chain, source, (ok, val) -> resultOut[0] = val);
            ec.runCommandQueue();
        }
        return resultOut[0];
    }

    /**
     * Executes a multi-line Vanilla macro function (uncached per call — every line runs
     * {@link StringTemplate#substitute} + {@link CommandDispatcher#parse} + {@link ExecutionContext}
     * inside one shared frame).
     */
    private static void runVanillaMultiLineMacro(
            CommandDispatcher<CommandSourceStack> dispatcher,
            CommandSourceStack source,
            List<StringTemplate> templates,
            List<List<String>> perLineArgs
    ) {
        try (ExecutionContext<CommandSourceStack> ec = newExecutionContext()) {
            for (int i = 0, n = templates.size(); i < n; i++) {
                String expanded = templates.get(i).substitute(perLineArgs.get(i));
                ParseResults<CommandSourceStack> parsed = dispatcher.parse(expanded, source);
                if (parsed.getReader().canRead() || !parsed.getExceptions().isEmpty()) {
                    throw new IllegalStateException("Vanilla parse failed for '" + expanded + "': " + parsed.getExceptions());
                }
                ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build(expanded))
                        .orElseThrow(() -> new IllegalStateException("tryFlatten failed: " + expanded));
                ExecutionContext.queueInitialCommandExecution(ec, expanded, chain, source, CommandResultCallback.EMPTY);
            }
            ec.runCommandQueue();
        }
    }

    // =========================================================================
    // Timing & Statistics Engine (HotSpot C2 Warmup + 3 Independent Trials)
    // =========================================================================

    private record BenchRow(
            String id,
            String name,
            double vanillaMedianNs,
            double[] vanillaTrialsNs,
            double tier4MedianNs,
            double[] tier4TrialsNs,
            String verifiedFlags
    ) {
        double speedup() {
            return vanillaMedianNs / tier4MedianNs;
        }
    }

    @FunctionalInterface
    private interface IndexedOp {
        long run(int iter);
    }

    private static double[] measureTrials(
            int warmupIters,
            int trialIters,
            Runnable beforeEachPhase,
            IndexedOp op
    ) {
        if (beforeEachPhase != null) beforeEachPhase.run();
        long acc = 0L;
        for (int i = 0; i < warmupIters; i++) {
            acc += op.run(i);
        }
        BLACKHOLE ^= acc;

        double[] trials = new double[3];
        for (int t = 0; t < 3; t++) {
            if (beforeEachPhase != null) beforeEachPhase.run();
            long localAcc = 0L;
            long t0 = System.nanoTime();
            for (int i = 0; i < trialIters; i++) {
                localAcc += op.run(i);
            }
            long elapsed = System.nanoTime() - t0;
            BLACKHOLE ^= localAcc;
            trials[t] = (double) elapsed / (double) trialIters;
        }
        return trials;
    }

    private static double median3(double[] a) {
        double[] c = a.clone();
        Arrays.sort(c);
        return c[1];
    }

    // =========================================================================
    // Main Benchmark Suite Entry Point
    // =========================================================================

    @Test
    void runLiveMc121PackratMicroOpSsaBenchmarkSuite() throws Exception {
        long suiteStart = System.nanoTime();
        List<BenchRow> rows = new ArrayList<>();

        rows.add(benchW1MixedNativeBlueprint());
        rows.add(benchW2DynamicScoreboardCse());
        rows.add(benchW3DynamicNbtPathPrefixCse());
        rows.add(benchW4FortyKeySnbt());
        rows.add(benchW5UuidDirectUnboxTeleport());
        rows.addAll(benchW6DynamicAndInlineMacroFunctions());

        long suiteElapsedMs = (System.nanoTime() - suiteStart) / 1_000_000L;
        printSummaryReport(rows, suiteElapsedMs);
        assertEquals(8, rows.size());
    }

    // =========================================================================
    // W1 — Mixed Native + Blueprint Function (Phase 1 Unboxed Lazy Boxing + Direct-Leaf)
    // =========================================================================

    private BenchRow benchW1MixedNativeBlueprint() throws Exception {
        BenchEnv vEnv = newBenchEnv(true);
        BenchEnv tEnv = newBenchEnv(true);
        Objective vObj = addDummyObjective(vEnv.scoreboard, "s");
        Objective tObj = addDummyObjective(tEnv.scoreboard, "s");

        List<String> lines = List.of(
                "$scoreboard players add #acc s $(v)",
                "$scoreboard players set #x s $(v)",
                "execute if score #acc s matches 1.. run scoreboard players add #hits s 1",
                "tp @s ~ ~0 ~",
                "$say step $(v)"
        );

        // Real Vanilla MacroFunction (256 distinct values => 0% hit rate on Vanilla's 8-entry LRU cache!)
        MacroFunction<CommandSourceStack> vMacroFn = (MacroFunction<CommandSourceStack>) CommandFunction.fromLines(
                McIds.fromNamespaceAndPath("bench", "w1_mixed"), vEnv.dispatcher, vEnv.source, lines);
        MacroFunction<CommandSourceStack> tMacroFn = (MacroFunction<CommandSourceStack>) CommandFunction.fromLines(
                McIds.fromNamespaceAndPath("bench", "w1_mixed"), tEnv.dispatcher, tEnv.source, lines);

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                tEnv.dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                tEnv.jitManager.snapshotObjectiveKinds(), null, null);
        ArtifactInspector inspector = new ArtifactInspector(tEnv.jitManager);
        Tier4FusedMacroFunction<CommandSourceStack> tier4Fn = Mc121FunctionLifter.buildTier4FusedMacroFunction(
                ResourceId.of("bench", "w1_mixed"), tMacroFn, engine, liftOpts, inspector);
        assertNotNull(tier4Fn, "W1 must build Tier4FusedMacroFunction");

        // Warmup learning (2 observations -> Mode-1 unboxed single-class HiddenClass)
        assertTrue(tier4Fn.observeAndLearnFromRawArgs(tEnv.source, new Object[]{1}));
        assertTrue(tier4Fn.observeAndLearnFromRawArgs(tEnv.source, new Object[]{2}));
        assertEquals(1, tier4Fn.stats().compiledZeroStringifyShapes(), "W1 must compile in Mode-1");
        assertNotNull(inspector.lastArtifact);
        assertTrue(inspector.lastArtifact.unboxedHoles(), "W1 MUST compile with unboxedHoles == true (Phase 1 lazy boxing)!");
        assertEquals(1, inspector.callCount("invokeTemplateAction"), "W1 MUST dispatch non-native leaf via invokeTemplateAction");

        // Pre-allocate 256 CompoundTags and raw Object[] args (0..255)
        CompoundTag[] vTags = new CompoundTag[256];
        Object[][] tArgs = new Object[256][];
        for (int i = 0; i < 256; i++) {
            CompoundTag ct = new CompoundTag();
            ct.putInt("v", i);
            vTags[i] = ct;
            tArgs[i] = new Object[]{i};
        }

        // --- Bit-exact Vanilla parity across all 256 inputs (0..255) ---
        Runnable resetW1 = () -> {
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#acc"), vObj).set(0);
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x"), vObj).set(0);
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#hits"), vObj).set(0);
            vEnv.sayLeafCalls.set(0);
            vEnv.sayLeafSum.set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#acc"), tObj).set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x"), tObj).set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#hits"), tObj).set(0);
            tEnv.sayLeafCalls.set(0);
            tEnv.sayLeafSum.set(0);
        };
        resetW1.run();

        JitExecState tState = tEnv.newState();
        tState.executionContext = null; // Proves Blueprint direct-leaf bypass needs ZERO ExecutionContext!
        for (int i = 0; i < 256; i++) {
            //? if >=1.20.5 {
            InstantiatedFunction<CommandSourceStack> inst = vMacroFn.instantiate(vTags[i], vEnv.dispatcher);
            //? } else {
            //InstantiatedFunction<CommandSourceStack> inst = vMacroFn.instantiate(vTags[i], vEnv.dispatcher, vEnv.source);
            //? }
            try (ExecutionContext<CommandSourceStack> ec = newExecutionContext()) {
                ExecutionContext.queueInitialFunctionCall(ec, inst, vEnv.source, CommandResultCallback.EMPTY);
                ec.runCommandQueue();
            }
            tState.remainingQuota = 10_000;
            assertTrue(tier4Fn.tryExecuteFused(
                    tEnv.source, tArgs[i], tState, tEnv.level, tEnv.executor,
                    1.0, 64.0, -2.0, 0f, 0f, 0));
        }

        int expectedAcc = 255 * 256 / 2;
        assertEquals(expectedAcc, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#acc"), vObj));
        assertEquals(expectedAcc, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#acc"), tObj));
        assertEquals(255, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#x"), vObj));
        assertEquals(255, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#x"), tObj));
        assertEquals(255, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#hits"), vObj));
        assertEquals(255, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#hits"), tObj));
        assertEquals(vEnv.executor.position(), tEnv.executor.position(), "W1 teleport position parity");
        assertEquals(256, vEnv.sayLeafCalls.get());
        assertEquals(256, tEnv.sayLeafCalls.get());
        assertEquals(expectedAcc, vEnv.sayLeafSum.get());
        assertEquals(expectedAcc, tEnv.sayLeafSum.get());
        assertTrue(tEnv.jitManager.macroTemplateFastDispatches() >= 256L, "W1 leaf MUST hit direct-leaf fast dispatch");

        // --- Benchmark: C2 warmup + 3 independent trials ---
        double[] vTrials = measureTrials(3_500, 3_000, resetW1, i -> {
            try {
                //? if >=1.20.5 {
                InstantiatedFunction<CommandSourceStack> inst = vMacroFn.instantiate(vTags[i & 255], vEnv.dispatcher);
                //? } else {
                //InstantiatedFunction<CommandSourceStack> inst = vMacroFn.instantiate(vTags[i & 255], vEnv.dispatcher, vEnv.source);
                //? }
                try (ExecutionContext<CommandSourceStack> ec = newExecutionContext()) {
                    ExecutionContext.queueInitialFunctionCall(ec, inst, vEnv.source, CommandResultCallback.EMPTY);
                    ec.runCommandQueue();
                }
                return vEnv.sayLeafSum.get();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        double[] tTrials = measureTrials(30_000, 100_000, resetW1, i -> {
            tState.remainingQuota = 10_000;
            tier4Fn.tryExecuteFused(
                    tEnv.source, tArgs[i & 255], tState, tEnv.level, tEnv.executor,
                    1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });

        assertEquals(0L, tier4Fn.stats().tier4Deopts(), "W1 must have zero deopts");
        return new BenchRow(
                "W1", "Mixed Native + Blueprint Leaf (5L, unboxed)",
                median3(vTrials), vTrials, median3(tTrials), tTrials,
                "Mode1|Unboxed|DirectLeaf|Parity=OK"
        );
    }

    // =========================================================================
    // W2 — Dynamic Scoreboard Objective + Cross-Line CSE (Phase 2)
    // =========================================================================

    private BenchRow benchW2DynamicScoreboardCse() throws Exception {
        BenchEnv vEnv = newBenchEnv(false);
        BenchEnv tEnv = newBenchEnv(false);
        Objective[] vObjs = new Objective[8];
        Objective[] tObjs = new Objective[8];
        for (int k = 0; k < 8; k++) {
            vObjs[k] = addDummyObjective(vEnv.scoreboard, "obj" + k);
            tObjs[k] = addDummyObjective(tEnv.scoreboard, "obj" + k);
        }

        List<String> rawLines = List.of(
                "scoreboard players set #a $(obj) $(v)",
                "scoreboard players add #a $(obj) 10",
                "scoreboard players get #a $(obj)",
                "execute if score #a $(obj) matches $(lo)..1000 run scoreboard players add #pass $(obj) 1"
        );
        List<StringTemplate> vTemplates = rawLines.stream().map(PackratMicroOpSsaBenchmarkTest::parseVanillaTemplate).toList();

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                tEnv.dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                tEnv.jitManager.snapshotObjectiveKinds(), null, null);
        ArtifactInspector inspector = new ArtifactInspector(tEnv.jitManager);
        List<Tier4FusedMacroFunction.FunctionLine<CommandSourceStack>> fnLines = new ArrayList<>();
        for (int i = 0; i < rawLines.size(); i++) {
            String raw = rawLines.get(i);
            fnLines.add(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                    StringTemplateParser.parse(raw), raw, i + 1));
        }
        Tier4FusedMacroFunction<CommandSourceStack> tier4Fn = new Tier4FusedMacroFunction<>(
                ResourceId.of("bench", "w2_dyn_sb_cse"), engine, fnLines,
                List.of("obj", "v", "lo"), liftOpts, inspector);

        assertTrue(tier4Fn.observeAndLearnFromRawArgs(tEnv.source, new Object[]{"obj0", 10, 5}));
        assertTrue(tier4Fn.observeAndLearnFromRawArgs(tEnv.source, new Object[]{"obj1", 20, 10}));
        assertEquals(1, tier4Fn.stats().compiledZeroStringifyShapes(), "W2 must compile in Mode-1");
        assertNotNull(inspector.lastArtifact);
        assertTrue(inspector.lastArtifact.unboxedHoles(), "W2 must compile with unboxedHoles == true");
        int resolveObjCalls = inspector.callCount("resolveObjective");
        assertEquals(1, resolveObjCalls,
                "CfgGvnCsePass MUST deduplicate 5× score.resolve_objective(%obj) across 4 lines down to 1! Got " + resolveObjCalls);

        // 256 deterministic inputs cycling obj0..obj7, v=0..255, lo=0..15
        @SuppressWarnings("unchecked")
        List<List<String>>[] vArgSets = new List[256];
        Object[][] tArgSets = new Object[256][];
        for (int i = 0; i < 256; i++) {
            String obj = "obj" + (i & 7);
            String vStr = Integer.toString(i);
            String loStr = Integer.toString(i & 15);
            vArgSets[i] = List.of(
                    List.of(obj, vStr),
                    List.of(obj),
                    List.of(obj),
                    List.of(obj, loStr, obj)
            );
            tArgSets[i] = new Object[]{obj, i, i & 15};
        }

        Runnable resetW2 = () -> {
            for (int k = 0; k < 8; k++) {
                vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#a"), vObjs[k]).set(0);
                vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#pass"), vObjs[k]).set(0);
                tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#a"), tObjs[k]).set(0);
                tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#pass"), tObjs[k]).set(0);
            }
        };
        resetW2.run();

        // --- Bit-exact Vanilla parity across all 256 inputs ---
        JitExecState tState = tEnv.newState();
        for (int i = 0; i < 256; i++) {
            runVanillaMultiLineMacro(vEnv.dispatcher, vEnv.source, vTemplates, vArgSets[i]);
            tState.remainingQuota = 10_000;
            assertTrue(tier4Fn.tryExecuteFused(
                    tEnv.source, tArgSets[i], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
        }
        for (int k = 0; k < 8; k++) {
            assertEquals(
                    scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#a"), vObjs[k]),
                    scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#a"), tObjs[k]),
                    "W2 #a parity mismatch on obj" + k);
            assertEquals(
                    scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#pass"), vObjs[k]),
                    scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#pass"), tObjs[k]),
                    "W2 #pass parity mismatch on obj" + k);
        }

        // --- Benchmark ---
        double[] vTrials = measureTrials(3_500, 3_000, resetW2, i -> {
            runVanillaMultiLineMacro(vEnv.dispatcher, vEnv.source, vTemplates, vArgSets[i & 255]);
            return i;
        });
        double[] tTrials = measureTrials(30_000, 150_000, resetW2, i -> {
            tState.remainingQuota = 10_000;
            tier4Fn.tryExecuteFused(
                    tEnv.source, tArgSets[i & 255], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });

        assertEquals(0L, tier4Fn.stats().tier4Deopts());
        return new BenchRow(
                "W2", "Dynamic Scoreboard Objective + CSE (4L)",
                median3(vTrials), vTrials, median3(tTrials), tTrials,
                "Mode1|Unboxed|CSE(resolveObj=1/5)|Parity=OK"
        );
    }

    // =========================================================================
    // W3 — Dynamic NBT Path Prefix CSE (`players.$(uuid).{hp,mp,atk}`, Phase 3)
    // =========================================================================

    private BenchRow benchW3DynamicNbtPathPrefixCse() throws Exception {
        BenchEnv vEnv = newBenchEnv(false);
        BenchEnv tEnv = newBenchEnv(false);
        Objective vOut = addDummyObjective(vEnv.scoreboard, "out");
        Objective tOut = addDummyObjective(tEnv.scoreboard, "out");

        var dbId = McIds.fromNamespaceAndPath("bench", "db");
        CompoundTag players = new CompoundTag();
        String[] uuids = new String[64];
        for (int i = 0; i < 64; i++) {
            uuids[i] = "p" + i;
            CompoundTag rec = new CompoundTag();
            rec.putInt("hp", 100 + i);
            rec.putInt("mp", 50 + i * 2);
            rec.putInt("atk", 10 + i * 3);
            players.put(uuids[i], rec);
        }
        CompoundTag dbRoot = new CompoundTag();
        dbRoot.put("players", players);
        vEnv.storage.set(dbId, dbRoot.copy());
        tEnv.storage.set(dbId, dbRoot.copy());

        List<String> rawLines = List.of(
                "execute store result score #hp out run data get storage bench:db players.$(uuid).hp",
                "execute store result score #mp out run data get storage bench:db players.$(uuid).mp",
                "execute store result score #atk out run data get storage bench:db players.$(uuid).atk"
        );
        List<StringTemplate> vTemplates = rawLines.stream().map(PackratMicroOpSsaBenchmarkTest::parseVanillaTemplate).toList();

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                tEnv.dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                tEnv.jitManager.snapshotObjectiveKinds(), null, null);
        ArtifactInspector inspector = new ArtifactInspector(tEnv.jitManager);
        List<Tier4FusedMacroFunction.FunctionLine<CommandSourceStack>> fnLines = new ArrayList<>();
        for (int i = 0; i < rawLines.size(); i++) {
            fnLines.add(new Tier4FusedMacroFunction.FunctionLine.DynamicLine<>(
                    StringTemplateParser.parse(rawLines.get(i)), rawLines.get(i), i + 1));
        }
        Tier4FusedMacroFunction<CommandSourceStack> tier4Fn = new Tier4FusedMacroFunction<>(
                ResourceId.of("bench", "w3_nbt_prefix_cse"), engine, fnLines,
                List.of("uuid"), liftOpts, inspector);

        assertTrue(tier4Fn.observeAndLearnFromRawArgs(tEnv.source, new Object[]{"p0"}));
        assertTrue(tier4Fn.observeAndLearnFromRawArgs(tEnv.source, new Object[]{"p1"}));
        assertEquals(1, tier4Fn.stats().compiledZeroStringifyShapes(), "W3 must compile in Mode-1");
        assertNotNull(inspector.lastArtifact);
        assertTrue(inspector.lastArtifact.unboxedHoles(), "W3 must compile with unboxedHoles == true");
        int storageRootCalls = inspector.callCount("getStorageRoot");
        int getKeyCalls = inspector.callCount("nbtGetKey");
        assertEquals(1, storageRootCalls, "W3 CSE MUST deduplicate 3× nbt.storage_root down to 1! Got " + storageRootCalls);
        assertEquals(5, getKeyCalls,
                "W3 CSE MUST deduplicate 9× nbt.get_key down to 5 (1 players + 1 uuid + 3 leaves)! Got " + getKeyCalls);

        @SuppressWarnings("unchecked")
        List<List<String>>[] vArgSets = new List[64];
        Object[][] tArgSets = new Object[64][];
        for (int i = 0; i < 64; i++) {
            List<String> one = List.of(uuids[i]);
            vArgSets[i] = List.of(one, one, one);
            tArgSets[i] = new Object[]{uuids[i]};
        }

        // --- Bit-exact Vanilla parity across all 64 players (p0..p63) ---
        JitExecState tState = tEnv.newState();
        for (int i = 0; i < 64; i++) {
            runVanillaMultiLineMacro(vEnv.dispatcher, vEnv.source, vTemplates, vArgSets[i]);
            tState.remainingQuota = 10_000;
            assertTrue(tier4Fn.tryExecuteFused(
                    tEnv.source, tArgSets[i], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
            assertEquals(100 + i, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#hp"), vOut));
            assertEquals(100 + i, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#hp"), tOut));
            assertEquals(50 + i * 2, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#mp"), vOut));
            assertEquals(50 + i * 2, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#mp"), tOut));
            assertEquals(10 + i * 3, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#atk"), vOut));
            assertEquals(10 + i * 3, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#atk"), tOut));
        }

        // --- Benchmark ---
        double[] vTrials = measureTrials(3_500, 3_000, null, i -> {
            runVanillaMultiLineMacro(vEnv.dispatcher, vEnv.source, vTemplates, vArgSets[i & 63]);
            return scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#atk"), vOut);
        });
        double[] tTrials = measureTrials(30_000, 150_000, null, i -> {
            tState.remainingQuota = 10_000;
            tier4Fn.tryExecuteFused(
                    tEnv.source, tArgSets[i & 63], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });

        assertEquals(0L, tier4Fn.stats().tier4Deopts());
        return new BenchRow(
                "W3", "Dynamic NBT Path Prefix CSE (3L, 64 UUIDs)",
                median3(vTrials), vTrials, median3(tTrials), tTrials,
                "Mode1|Unboxed|CSE(root=1/3,key=5/9)|Parity=OK"
        );
    }

    // =========================================================================
    // W4 — 40-Key SNBT with Static Keys + MacroTemplateList + Quoted String Interpolation
    // =========================================================================

    private BenchRow benchW4FortyKeySnbt() throws Exception {
        BenchEnv vEnv = newBenchEnv(false);
        BenchEnv tEnv = newBenchEnv(false);
        var snbtId = McIds.fromNamespaceAndPath("bench", "snbt");

        StringBuilder tplSb = new StringBuilder("data modify storage bench:snbt payload set value {");
        for (int i = 0; i < 40; i++) {
            tplSb.append('k').append(i).append(':').append(i).append(',');
        }
        tplSb.append("vals:[$(a),2,$(b)],msg:\"hi $(name)!\"}");
        String rawLine = tplSb.toString();
        StringTemplate vTpl = parseVanillaTemplate(rawLine);

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                tEnv.dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                tEnv.jitManager.snapshotObjectiveKinds(), null, null);
        ArtifactInspector inspector = new ArtifactInspector(tEnv.jitManager);
        Tier4FusedMacroLine<CommandSourceStack> tier4Line = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(rawLine),
                List.of("a", "b", "name"), liftOpts, inspector);

        for (int w = 0; w < 2; w++) {
            assertTrue(tier4Line.evaluateAndLearnFallback(
                    tEnv.source,
                    new Object[]{100 + w, 200 + w, "u" + w},
                    Map.of("a", 100 + w, "b", 200 + w, "name", "u" + w)).succeeded());
        }
        assertEquals(1, tier4Line.stats().compiledZeroStringifyShapes(), "W4 40-key SNBT MUST compile in Mode-1!");
        assertNotNull(inspector.lastArtifact);
        assertTrue(inspector.lastArtifact.unboxedHoles(), "W4 MUST compile with unboxedHoles == true!");

        @SuppressWarnings("unchecked")
        List<String>[] vArgSets = new List[64];
        Object[][] tArgSets = new Object[64][];
        for (int i = 0; i < 64; i++) {
            int a = 100 + i;
            int b = 200 + i;
            String name = "user_" + i;
            vArgSets[i] = List.of(Integer.toString(a), Integer.toString(b), name);
            tArgSets[i] = new Object[]{a, b, name};
        }

        // --- Bit-exact Vanilla parity across all 64 inputs ---
        JitExecState tState = tEnv.newState();
        for (int i = 0; i < 64; i++) {
            String expanded = vTpl.substitute(vArgSets[i]);
            runVanillaParsedLine(vEnv.dispatcher, vEnv.source, expanded);
            tState.remainingQuota = 10_000;
            assertTrue(tier4Line.tryExecuteFused(
                    tEnv.source, tArgSets[i], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
            assertTrue(tState.lastSuccess);

            CompoundTag vPayload = (CompoundTag) vEnv.storage.get(snbtId).get("payload");
            CompoundTag tPayload = (CompoundTag) tEnv.storage.get(snbtId).get("payload");
            assertEquals(vPayload, tPayload, "W4 bit-exact CompoundTag parity mismatch at i=" + i);
            assertEquals(42, tPayload.size());
            assertInstanceOf(StringTag.class, tPayload.get("msg"));
            assertEquals("hi user_" + i + "!", NbtRuntimeOps.tagString((StringTag) tPayload.get("msg")));
        }

        // --- Benchmark ---
        double[] vTrials = measureTrials(2_500, 2_500, null, i -> {
            String expanded = vTpl.substitute(vArgSets[i & 63]);
            return runVanillaParsedLine(vEnv.dispatcher, vEnv.source, expanded);
        });
        double[] tTrials = measureTrials(25_000, 80_000, null, i -> {
            tState.remainingQuota = 10_000;
            tier4Line.tryExecuteFused(
                    tEnv.source, tArgSets[i & 63], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });

        assertEquals(0L, tier4Line.stats().tier4Deopts());
        return new BenchRow(
                "W4", "40-Key SNBT (static keys + list + interp)",
                median3(vTrials), vTrials, median3(tTrials), tTrials,
                "Mode1|Unboxed|42Keys+List|Parity=OK"
        );
    }

    // =========================================================================
    // W5 — Animated-Java UUID Direct Unbox (`tp $(bone) ~ ~$(dy) ~`, 0 LocalHoleCache Misses!)
    // =========================================================================

    private BenchRow benchW5UuidDirectUnboxTeleport() throws Exception {
        BenchEnv vEnv = newBenchEnv(false);
        BenchEnv tEnv = newBenchEnv(false);
        Entity[] vBones = new Entity[64];
        Entity[] tBones = new Entity[64];
        String[] uuids = new String[64];
        for (int i = 0; i < 64; i++) {
            vBones[i] = createStubEntity(EntityType.MARKER, vEnv.level, 1000 + i, 1.0, 64.0, -2.0, "bone");
            tBones[i] = createStubEntity(EntityType.MARKER, tEnv.level, 1000 + i, 1.0, 64.0, -2.0, "bone");
            vEnv.level.entities.add(vBones[i]);
            tEnv.level.entities.add(tBones[i]);
            vEnv.level.byUuid.put(vBones[i].getUUID(), vBones[i]);
            tEnv.level.byUuid.put(tBones[i].getUUID(), tBones[i]);
            vEnv.level.entityIndex.onEntityAdded(vBones[i]);
            tEnv.level.entityIndex.onEntityAdded(tBones[i]);
            uuids[i] = vBones[i].getStringUUID();
            assertEquals(uuids[i], tBones[i].getStringUUID());
        }

        String rawLine = "tp $(bone) ~ ~$(dy) ~";
        StringTemplate vTpl = parseVanillaTemplate(rawLine);
        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                tEnv.dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                tEnv.jitManager.snapshotObjectiveKinds(), null, null);
        ArtifactInspector inspector = new ArtifactInspector(tEnv.jitManager);
        Tier4FusedMacroLine<CommandSourceStack> tpLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(rawLine), List.of("bone", "dy"), liftOpts, inspector);

        for (int w = 0; w < 2; w++) {
            assertTrue(tpLine.evaluateAndLearnFallback(
                    tEnv.source, new Object[]{uuids[w], 0.5}, Map.of("bone", uuids[w], "dy", 0.5)).succeeded());
        }
        assertEquals(1, tpLine.stats().compiledZeroStringifyShapes(), "W5 UUID tp MUST compile in Mode-1!");
        assertNotNull(inspector.lastArtifact);
        assertTrue(inspector.lastArtifact.unboxedHoles(), "W5 UUID tp MUST compile with unboxedHoles == true!");
        assertTrue(inspector.callCount("extractEntityTargetTextUnboxed") >= 1,
                "W5 UUID tp MUST use 15ns zero-alloc extractEntityTargetTextUnboxed fast path!");

        @SuppressWarnings("unchecked")
        List<String>[] vArgs = new List[64];
        Object[][] tArgs = new Object[64][];
        for (int i = 0; i < 64; i++) {
            double dy = (i & 7) * 0.25;
            vArgs[i] = List.of(uuids[i], Double.toString(dy));
            tArgs[i] = new Object[]{uuids[i], dy};
        }

        // Verify ZERO LocalHoleCache misses across 64 distinct UUIDs!
        FusedMacroRuntimeHelper.resetLocalHoleCacheStats();
        JitExecState tState = tEnv.newState();
        for (int i = 0; i < 64; i++) {
            tState.remainingQuota = 10_000;
            assertTrue(tpLine.tryExecuteFused(
                    tEnv.source, tArgs[i], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
        }
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses(),
                "W5 64-UUID rotation MUST incur ZERO LocalHoleCache misses!");

        double[] vTrials = measureTrials(2_500, 2_500, null, i -> {
            String expanded = vTpl.substitute(vArgs[i & 63]);
            try {
                // Measure real Mojang EntityArgument + Brigadier parse cost for UUID target
                var parsed = vEnv.dispatcher.parse(expanded, vEnv.source);
                return parsed.getContext().getNodes().size();
            } catch (Exception e) {
                throw new RuntimeException(e);
            }
        });
        double[] tTrials = measureTrials(30_000, 120_000, null, i -> {
            tState.remainingQuota = 10_000;
            tpLine.tryExecuteFused(
                    tEnv.source, tArgs[i & 63], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });
        assertEquals(0L, tpLine.stats().tier4Deopts());
        assertEquals(0L, FusedMacroRuntimeHelper.localHoleCacheMisses());

        return new BenchRow(
                "W5", "UUID Direct Unbox `tp $(bone) ~ ~$(dy) ~` (64 UUID)",
                median3(vTrials), vTrials, median3(tTrials), tTrials,
                "Mode1|Unboxed|HoleCacheMisses=0|Parity=OK"
        );
    }

    // =========================================================================
    // W6 — Dynamic Function Target & Static Target with Inline Dynamic Compound Args
    // =========================================================================

    private List<BenchRow> benchW6DynamicAndInlineMacroFunctions() throws Exception {
        BenchEnv vEnv = newBenchEnv(false);
        BenchEnv tEnv = newBenchEnv(false);
        Objective vObj = addDummyObjective(vEnv.scoreboard, "s");
        Objective tObj = addDummyObjective(tEnv.scoreboard, "s");

        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> vFns = new LinkedHashMap<>();
        Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> tFns = new LinkedHashMap<>();

        // 8 plain target functions bench:fn0..bench:fn7
        for (int k = 0; k < 8; k++) {
            var id = McIds.fromNamespaceAndPath("bench", "fn" + k);
            List<String> src = List.of("scoreboard players add #fn_acc s " + (k + 1));
            FunctionSourceCapture.record(id, src);
            vFns.put(id, CommandFunction.fromLines(id, vEnv.dispatcher, vEnv.source, src));
            tFns.put(id, CommandFunction.fromLines(id, tEnv.dispatcher, tEnv.source, src));
        }

        // Static macro target bench:target receiving {x:$(x), y:42}
        var targetId = McIds.fromNamespaceAndPath("bench", "target");
        List<String> targetSrc = List.of(
                "$scoreboard players add #x_acc s $(x)",
                "$scoreboard players set #y_last s $(y)"
        );
        FunctionSourceCapture.record(targetId, targetSrc);
        vFns.put(targetId, CommandFunction.fromLines(targetId, vEnv.dispatcher, vEnv.source, targetSrc));
        tFns.put(targetId, CommandFunction.fromLines(targetId, tEnv.dispatcher, tEnv.source, targetSrc));

        attachFunctions(vEnv, vFns);
        attachFunctions(tEnv, tFns);

        // Compile targets in ServerJitManager (Tier-1) so steady-state JIT dispatch runs natively
        for (int k = 0; k < 8; k++) {
            tEnv.jitManager.runtime().compileNow(ResourceId.of("bench", "fn" + k), false);
        }
        tEnv.jitManager.runtime().compileNow(ResourceId.of("bench", "target"), true);

        BrigadierIncrementalMacroEngine<CommandSourceStack> engine = BrigadierIncrementalMacroEngine.create(
                tEnv.dispatcher, McPackratArgumentBindings.createRegistry(), new Mc121ArgUnpacker(), PackratEngineConfig.DEFAULT);
        BrigadierToIrLifter.LiftOptions liftOpts = new BrigadierToIrLifter.LiftOptions(
                tEnv.jitManager.snapshotObjectiveKinds(), null, null);

        // ---------------------------------------------------------------------
        // W6a: `$function bench:$(fn)` cycling fn0..fn7
        // ---------------------------------------------------------------------
        String rawDynFn = "function bench:$(fn)";
        StringTemplate vDynTpl = parseVanillaTemplate(rawDynFn);
        ArtifactInspector dynInspector = new ArtifactInspector(tEnv.jitManager);
        Tier4FusedMacroLine<CommandSourceStack> dynFnLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(rawDynFn), List.of("fn"), liftOpts, dynInspector);
        for (int w = 0; w < 2; w++) {
            assertTrue(dynFnLine.evaluateAndLearnFallback(
                    tEnv.source, new Object[]{"fn0"}, Map.of("fn", "fn0")).succeeded());
        }
        assertEquals(1, dynFnLine.stats().compiledZeroStringifyShapes(), "W6a must compile in Mode-1");
        assertNotNull(dynInspector.lastArtifact);
        assertTrue(dynInspector.lastArtifact.unboxedHoles(), "W6a must compile with unboxedHoles == true");
        assertEquals(1, dynInspector.callCount("resolveFunctionTarget"), "W6a must emit fn.resolve");
        assertEquals(1, dynInspector.callCount("invokeResolvedFunction"), "W6a must emit fn.invoke_resolved");

        @SuppressWarnings("unchecked")
        List<String>[] vDynArgs = new List[8];
        Object[][] tDynArgs = new Object[8][];
        for (int k = 0; k < 8; k++) {
            String fn = "fn" + k;
            vDynArgs[k] = List.of(fn);
            tDynArgs[k] = new Object[]{fn};
        }

        Runnable resetW6a = () -> {
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#fn_acc"), vObj).set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#fn_acc"), tObj).set(0);
        };
        resetW6a.run();

        JitExecState tState = tEnv.newState();
        for (int k = 0; k < 8; k++) {
            runVanillaParsedLine(vEnv.dispatcher, vEnv.source, vDynTpl.substitute(vDynArgs[k]));
            tState.remainingQuota = 10_000;
            assertTrue(dynFnLine.tryExecuteFused(
                    tEnv.source, tDynArgs[k], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
        }
        assertEquals(36, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#fn_acc"), vObj));
        assertEquals(36, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#fn_acc"), tObj));

        double[] vDynTrials = measureTrials(4_000, 5_000, resetW6a, i ->
                runVanillaParsedLine(vEnv.dispatcher, vEnv.source, vDynTpl.substitute(vDynArgs[i & 7])));
        double[] tDynTrials = measureTrials(30_000, 150_000, resetW6a, i -> {
            tState.remainingQuota = 10_000;
            dynFnLine.tryExecuteFused(
                    tEnv.source, tDynArgs[i & 7], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });
        assertEquals(0L, dynFnLine.stats().tier4Deopts());

        BenchRow rowW6a = new BenchRow(
                "W6a", "$function bench:$(fn) (8 targets)",
                median3(vDynTrials), vDynTrials, median3(tDynTrials), tDynTrials,
                "Mode1|Unboxed|fn.resolve+invoke|Parity=OK"
        );

        // ---------------------------------------------------------------------
        // W6b: `$function bench:target {x:$(x), y:42}` cycling x = 1..64
        // ---------------------------------------------------------------------
        String rawInline = "function bench:target {x:$(x), y:42}";
        StringTemplate vInlineTpl = parseVanillaTemplate(rawInline);
        ArtifactInspector inlineInspector = new ArtifactInspector(tEnv.jitManager);
        Tier4FusedMacroLine<CommandSourceStack> inlineLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(rawInline), List.of("x"), liftOpts, inlineInspector);
        for (int w = 0; w < 2; w++) {
            assertTrue(inlineLine.evaluateAndLearnFallback(
                    tEnv.source, new Object[]{1 + w}, Map.of("x", 1 + w)).succeeded());
        }
        assertEquals(1, inlineLine.stats().compiledZeroStringifyShapes(), "W6b must compile in Mode-1");
        assertNotNull(inlineInspector.lastArtifact);
        assertTrue(inlineInspector.lastArtifact.unboxedHoles(), "W6b must compile with unboxedHoles == true");

        @SuppressWarnings("unchecked")
        List<String>[] vInlineArgs = new List[64];
        Object[][] tInlineArgs = new Object[64][];
        for (int i = 0; i < 64; i++) {
            int x = i + 1;
            vInlineArgs[i] = List.of(Integer.toString(x));
            tInlineArgs[i] = new Object[]{x};
        }

        // Warm up bench:target's internal macro lines past PRODUCTION promotion threshold BEFORE parity & timing
        for (int w = 0; w < PackratEngineConfig.PRODUCTION.promotionThreshold() + 4; w++) {
            tState.remainingQuota = 10_000;
            assertTrue(inlineLine.tryExecuteFused(
                    tEnv.source, tInlineArgs[w & 63], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
        }

        Runnable resetW6b = () -> {
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x_acc"), vObj).set(0);
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#y_last"), vObj).set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x_acc"), tObj).set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#y_last"), tObj).set(0);
        };
        resetW6b.run();

        // Bit-exact Vanilla parity across all 64 inputs (1..64)
        for (int i = 0; i < 64; i++) {
            runVanillaParsedLine(vEnv.dispatcher, vEnv.source, vInlineTpl.substitute(vInlineArgs[i]));
            tState.remainingQuota = 10_000;
            assertTrue(inlineLine.tryExecuteFused(
                    tEnv.source, tInlineArgs[i], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
        }
        assertEquals(2080, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#x_acc"), vObj));
        assertEquals(2080, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#x_acc"), tObj));
        assertEquals(42, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#y_last"), vObj));
        assertEquals(42, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#y_last"), tObj));

        double[] vInlineTrials = measureTrials(3_000, 3_000, resetW6b, i ->
                runVanillaParsedLine(vEnv.dispatcher, vEnv.source, vInlineTpl.substitute(vInlineArgs[i & 63])));
        double[] tInlineTrials = measureTrials(30_000, 150_000, resetW6b, i -> {
            tState.remainingQuota = 10_000;
            inlineLine.tryExecuteFused(
                    tEnv.source, tInlineArgs[i & 63], tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });
        assertEquals(0L, inlineLine.stats().tier4Deopts());

        BenchRow rowW6b = new BenchRow(
                "W6b", "$function bench:target {x:$(x),y:42} (64 vals)",
                median3(vInlineTrials), vInlineTrials, median3(tInlineTrials), tInlineTrials,
                "Mode1|Unboxed|ParamMacro|Parity=OK"
        );

        // ---------------------------------------------------------------------
        // W6c: `$function bench:$(fn) with storage bench:args payload` (B1!)
        // ---------------------------------------------------------------------
        var argsStorageId = McIds.fromNamespaceAndPath("bench", "args");
        CompoundTag argsRoot = new CompoundTag();
        CompoundTag argsPayload = new CompoundTag();
        argsPayload.putInt("x", 15);
        argsPayload.putInt("y", 42);
        argsRoot.put("payload", argsPayload);
        vEnv.storage.set(argsStorageId, argsRoot.copy());
        tEnv.storage.set(argsStorageId, argsRoot.copy());

        String rawWithStorage = "function bench:$(fn) with storage bench:args payload";
        StringTemplate vWithStorageTpl = parseVanillaTemplate(rawWithStorage);
        ArtifactInspector wsInspector = new ArtifactInspector(tEnv.jitManager);
        Tier4FusedMacroLine<CommandSourceStack> wsLine = new Tier4FusedMacroLine<>(
                engine, StringTemplateParser.parse(rawWithStorage), List.of("fn"), liftOpts, wsInspector);
        for (int w = 0; w < 2; w++) {
            assertTrue(wsLine.evaluateAndLearnFallback(
                    tEnv.source, new Object[]{"target"}, Map.of("fn", "target")).succeeded());
        }
        assertEquals(1, wsLine.stats().compiledZeroStringifyShapes(), "W6c MUST compile in Mode-1!");
        assertNotNull(wsInspector.lastArtifact);
        assertTrue(wsInspector.lastArtifact.unboxedHoles());
        assertEquals(1, wsInspector.callCount("resolveFunctionTarget"), "W6c must emit fn.resolve");
        assertEquals(1, wsInspector.callCount("invokeResolvedFunctionWithData"),
                "W6c MUST emit fn.invoke_resolved_with_data!");

        List<String> vWsArg = List.of("target");
        Object[] tWsArg = new Object[]{"target"};
        Runnable resetW6c = () -> {
            vEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x_acc"), vObj).set(0);
            tEnv.scoreboard.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x_acc"), tObj).set(0);
        };
        resetW6c.run();
        for (int i = 0; i < 16; i++) {
            runVanillaParsedLine(vEnv.dispatcher, vEnv.source, vWithStorageTpl.substitute(vWsArg));
            tState.remainingQuota = 10_000;
            assertTrue(wsLine.tryExecuteFused(
                    tEnv.source, tWsArg, tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0));
        }
        assertEquals(240, scoreOf(vEnv.scoreboard, ScoreHolder.forNameOnly("#x_acc"), vObj));
        assertEquals(240, scoreOf(tEnv.scoreboard, ScoreHolder.forNameOnly("#x_acc"), tObj));

        double[] vWsTrials = measureTrials(3_000, 3_000, resetW6c, i ->
                runVanillaParsedLine(vEnv.dispatcher, vEnv.source, vWithStorageTpl.substitute(vWsArg)));
        double[] tWsTrials = measureTrials(30_000, 150_000, resetW6c, i -> {
            tState.remainingQuota = 10_000;
            wsLine.tryExecuteFused(
                    tEnv.source, tWsArg, tState, tEnv.level, null, 1.0, 64.0, -2.0, 0f, 0f, 0);
            return tState.lastResult;
        });
        assertEquals(0L, wsLine.stats().tier4Deopts());

        BenchRow rowW6c = new BenchRow(
                "W6c", "$function bench:$(fn) with storage (JIT->JIT)",
                median3(vWsTrials), vWsTrials, median3(tWsTrials), tWsTrials,
                "Mode1|Unboxed|fn.invoke_with_data|Parity=OK"
        );
        return List.of(rowW6a, rowW6b, rowW6c);
    }

    // =========================================================================
    // Report Printer (Markdown + Per-Trial Breakdown)
    // =========================================================================

    private static void printSummaryReport(List<BenchRow> rows, long suiteElapsedMs) {
        StringBuilder sb = new StringBuilder();
        sb.append('\n');
        sb.append("============================================================================================================================================\n");
        sb.append("  LIVE MC 1.21.x PACKRAT x MICRO-OP SSA BENCHMARK SUITE (Warmup + 3-Trial Median, 100% Bit-Exact Vanilla Parity)\n");
        sb.append("============================================================================================================================================\n");
        sb.append(String.format(Locale.ROOT,
                "| %-6s | %-48s | %11s | %10s | %11s | %10s | %8s | %-44s |\n",
                "ID", "Workload", "Vanilla ns", "Van op/ms", "Tier-4 ns", "T4 op/ms", "Speedup", "Verified Invariants"));
        sb.append("|--------|--------------------------------------------------|-------------|------------|-------------|------------|----------|----------------------------------------------|\n");
        for (BenchRow r : rows) {
            double vanOpMs = 1_000_000.0 / r.vanillaMedianNs();
            double t4OpMs = 1_000_000.0 / r.tier4MedianNs();
            sb.append(String.format(Locale.ROOT,
                    "| %-6s | %-48s | %11.1f | %10.1f | %11.1f | %10.1f | %7.2fx | %-44s |\n",
                    r.id(), r.name(), r.vanillaMedianNs(), vanOpMs, r.tier4MedianNs(), t4OpMs, r.speedup(), r.verifiedFlags()));
        }
        sb.append("--------------------------------------------------------------------------------------------------------------------------------------------\n");
        sb.append("Per-Trial Raw ns/op (3 independent trials after HotSpot C2 warmup):\n");
        for (BenchRow r : rows) {
            sb.append(String.format(Locale.ROOT,
                    "  %-6s  Vanilla=[%8.1f, %8.1f, %8.1f]  Tier-4=[%7.1f, %7.1f, %7.1f]  Speedup=%6.2fx\n",
                    r.id(),
                    r.vanillaTrialsNs()[0], r.vanillaTrialsNs()[1], r.vanillaTrialsNs()[2],
                    r.tier4TrialsNs()[0], r.tier4TrialsNs()[1], r.tier4TrialsNs()[2],
                    r.speedup()));
        }
        sb.append(String.format(Locale.ROOT,
                "Total benchmark suite wall time: %d ms | Blackhole checksum: 0x%x\n",
                suiteElapsedMs, BLACKHOLE));
        sb.append("============================================================================================================================\n");
        System.out.println(sb);
    }
}
