package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.ir.model.ResourceId;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.StringReader;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.data.registries.VanillaRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerResources;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.commands.ExecuteCommand;
import net.minecraft.server.commands.FunctionCommand;
import net.minecraft.server.commands.ReturnCommand;
import net.minecraft.server.commands.ScoreboardCommand;
import net.minecraft.server.commands.TagCommand;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
//? }
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.AbortableIterationConsumer;
//? if >=1.21.8 {
import net.minecraft.util.ProblemReporter;
//? }
import net.minecraft.util.profiling.InactiveProfiler;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.gamerules.GameRules;
//? if >=1.21.8 {
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
//? }
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end parity &amp; zero-reparse verification suite for {@link CommandBlockJitExecutor}
 * and {@code MixinBaseCommandBlock} across MC 1.20.4–1.21.11.
 * <p>
 * Runs REAL Vanilla {@link BaseCommandBlock#performCommand} against REAL Vanilla Brigadier trees
 * ({@link ExecuteCommand}, {@link ScoreboardCommand}, {@link FunctionCommand}, {@link ReturnCommand},
 * {@link TagCommand}) in side-by-side Vanilla vs. MCF-JIT worlds.
 */
class CommandBlockJitTest {

    private static Unsafe UNSAFE;
    private static HolderLookup.Provider VANILLA_LOOKUP;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        FrontendOps.ensureRegistered();
        VANILLA_LOOKUP = VanillaRegistries.createLookup();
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

    private static String stripTimestamp(@Nullable Component c) {
        if (c == null) return "";
        String s = c.getString();
        return s.replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d\\] ", "");
    }

    // ---- Counting Brigadier Dispatcher ----

    private static final class CountingDispatcher extends CommandDispatcher<CommandSourceStack> {
        final AtomicInteger parses = new AtomicInteger();

        @Override
        public ParseResults<CommandSourceStack> parse(StringReader command, CommandSourceStack source) {
            parses.incrementAndGet();
            return super.parse(command, source);
        }
    }

    // ---- Intercepting Commands (Simulates MixinBaseCommandBlock @Redirect in non-mixin JUnit) ----

    private static final class TestCommands extends Commands {
        boolean routeThroughJit;
        TestCommandBlock activeBlock;
        final Commands vanillaDelegate;

        TestCommands(CountingDispatcher dispatcher, boolean routeThroughJit) {
            super(Commands.CommandSelection.DEDICATED, createBuildContext());
            setField(this, Commands.class, "dispatcher", dispatcher);
            this.routeThroughJit = routeThroughJit;
            Commands delegate = alloc(Commands.class);
            setField(delegate, Commands.class, "dispatcher", dispatcher);
            this.vanillaDelegate = delegate;
        }

        private static CommandBuildContext createBuildContext() {
            return CommandBuildContext.simple(VANILLA_LOOKUP, FeatureFlags.VANILLA_SET);
        }

        @Override
        public void performPrefixedCommand(CommandSourceStack source, String command) {
            if (routeThroughJit) {
                CommandBlockJitExecutor.executeCommandBlock(activeBlock, vanillaDelegate, source, command);
            } else {
                super.performPrefixedCommand(source, command);
            }
        }
    }

    // ---- Test BaseCommandBlock implementing CommandBlockJitCacheAccess ----

    private static final class TestCommandBlock extends BaseCommandBlock implements CommandBlockJitCacheAccess {
        final TestWorld world;
        @Nullable private CommandBlockJitExecutor.CompiledCommandEntry cachedEntry;
        @Nullable private String cachedRawCommand;
        private long cachedGenId;
        @Nullable private Object cachedPermKey;

        TestCommandBlock(TestWorld world) {
            this.world = world;
        }

        @Override
        @Nullable
        public CommandBlockJitExecutor.CompiledCommandEntry mcfjit$getCachedEntry() {
            return cachedEntry;
        }

        @Override
        @Nullable
        public String mcfjit$getCachedRawCommand() {
            return cachedRawCommand;
        }

        @Override
        public long mcfjit$getCachedGenId() {
            return cachedGenId;
        }

        @Override
        @Nullable
        public Object mcfjit$getCachedPermKey() {
            return cachedPermKey;
        }

        @Override
        public void mcfjit$setCached(
                @Nullable CommandBlockJitExecutor.CompiledCommandEntry entry,
                @Nullable String rawCommand,
                long genId,
                @Nullable Object permKey
        ) {
            this.cachedEntry = entry;
            this.cachedRawCommand = rawCommand;
            this.cachedGenId = genId;
            this.cachedPermKey = permKey;
        }

        @Override
        public void mcfjit$invalidateCache() {
            this.cachedEntry = null;
            this.cachedRawCommand = null;
            this.cachedGenId = 0L;
            this.cachedPermKey = null;
        }

        @Override
        public void setCommand(String command) {
            mcfjit$invalidateCache();
            super.setCommand(command);
        }

        //? if >=1.21.8 {
        @Override
        public void load(ValueInput input) {
            mcfjit$invalidateCache();
            super.load(input);
        }
        //? } else if >=1.20.5 {
        //@Override
        //public void load(CompoundTag tag, net.minecraft.core.HolderLookup.Provider registries) {
        //    mcfjit$invalidateCache();
        //    super.load(tag, registries);
        //}
        //? } else {
        //@Override
        //public void load(CompoundTag tag) {
        //    mcfjit$invalidateCache();
        //    super.load(tag);
        //}
        //? }

        boolean tick() {
            TestCommandBlock prev = world.commands.activeBlock;
            world.commands.activeBlock = this;
            try {
                return performCommand(world.level);
            } finally {
                world.commands.activeBlock = prev;
            }
        }

        //? if >=1.21.11 {
        @Override
        public void onUpdated(ServerLevel level) {}

        @Override
        public CommandSourceStack createCommandSourceStack(ServerLevel level, CommandSource source) {
            return new CommandSourceStack(
                    source,
                    new Vec3(0.5, 64.5, 0.5),
                    Vec2.ZERO,
                    level,
                    LevelBasedPermissionSet.GAMEMASTER,
                    getName().getString(),
                    getName(),
                    level.getServer(),
                    null
            );
        }
        //? } else {
        //@Override
        //public ServerLevel getLevel() {
        //    return world.level;
        //}
        //
        //@Override
        //public void onUpdated() {}
        //
        //@Override
        //public Vec3 getPosition() {
        //    return new Vec3(0.5, 64.5, 0.5);
        //}
        //
        //@Override
        //public CommandSourceStack createCommandSourceStack() {
        //    return new CommandSourceStack(
        //            this,
        //            new Vec3(0.5, 64.5, 0.5),
        //            Vec2.ZERO,
        //            world.level,
        //            2,
        //            getName().getString(),
        //            getName(),
        //            world.server,
        //            null
        //    );
        //}
        //? }

        @Override
        public boolean isValid() {
            return true;
        }
    }

    // ---- Stub Server & Level ----

    private static final class StubServer extends DedicatedServer {
        ServerScoreboard sb;
        TestCommands cmds;
        ServerFunctionManager fnMgr;
        DedicatedPlayerList players;
        ServerLevel mainLevel;
        final List<String> adminMessages = new ArrayList<>();

        StubServer() {
            //? if >=1.21.11 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public Commands getCommands() { return cmds; }
        @Override public ServerFunctionManager getFunctions() { return fnMgr; }
        @Override public DedicatedPlayerList getPlayerList() { return players; }
        @Override public Iterable<ServerLevel> getAllLevels() {
            return mainLevel != null ? List.of(mainLevel) : List.of();
        }
        @Override public boolean shouldInformAdmins() { return true; }
        @Override public void sendSystemMessage(Component msg) { adminMessages.add(msg.getString()); }

        //? if >=1.21.11 {
        @Override public PermissionSet getFunctionCompilationPermissions() { return LevelBasedPermissionSet.GAMEMASTER; }
        //? } else {
        //@Override public boolean isCommandBlockEnabled() { return true; }
        //@Override public int getFunctionCompilationLevel() { return 2; }
        //? }
        //? if <1.21.2 {
        //@Override public ProfilerFiller getProfiler() { return InactiveProfiler.INSTANCE; }
        //? }
    }

    private static final class StubCommandLevel extends FabricAuditFixesRegressionTest.UnloadedGuardServerLevel {
        GameRules rules;
        long gameTime = 1L;
        final List<Entity> entities = new ArrayList<>();

        @Override public GameRules getGameRules() { return rules; }
        @Override public long getGameTime() { return gameTime; }
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }

        //? if >=1.21.11 {
        @Override
        public boolean isCommandBlockEnabled() {
            return rules.get(GameRules.COMMAND_BLOCKS_WORK);
        }
        //? }

        @Override
        public Iterable<Entity> getAllEntities() {
            return entities;
        }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                Predicate<? super T> pred,
                List<? super T> out,
                int maxResults
        ) {
            for (Entity e : entities) {
                T cast = typeTest.tryCast(e);
                if (cast != null && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= maxResults) {
                        return;
                    }
                }
            }
        }

        @Override
        protected LevelEntityGetter<Entity> getEntities() {
            return new LevelEntityGetter<>() {
                @Override public @Nullable Entity get(int id) {
                    for (Entity e : entities) if (e.getId() == id) return e;
                    return null;
                }
                @Override public @Nullable Entity get(UUID uuid) {
                    for (Entity e : entities) if (uuid.equals(e.getUUID())) return e;
                    return null;
                }
                @Override public Iterable<Entity> getAll() { return entities; }
                @Override
                public <U extends Entity> void get(
                        EntityTypeTest<Entity, U> test,
                        AbortableIterationConsumer<U> consumer
                ) {
                    for (Entity e : entities) {
                        U cast = test.tryCast(e);
                        if (cast != null && consumer.accept(cast).shouldAbort()) return;
                    }
                }
                @Override
                public void get(AABB box, Consumer<Entity> consumer) {
                    for (Entity e : entities) {
                        if (e.getBoundingBox().intersects(box)) consumer.accept(e);
                    }
                }
                @Override
                public <U extends Entity> void get(
                        EntityTypeTest<Entity, U> test,
                        AABB box,
                        AbortableIterationConsumer<U> consumer
                ) {
                    for (Entity e : entities) {
                        U cast = test.tryCast(e);
                        if (cast != null && cast.getBoundingBox().intersects(box)
                                && consumer.accept(cast).shouldAbort()) {
                            return;
                        }
                    }
                }
            };
        }
    }

    private final class TestWorld {
        final StubServer server;
        final ServerScoreboard scoreboard;
        final StubCommandLevel level;
        final CountingDispatcher dispatcher;
        final TestCommands commands;
        final boolean jitEnabled;
        final List<Entity> entities;
        @Nullable ServerJitManager mgr;
        @Nullable ServerFunctionLibrary library;

        TestWorld(boolean jitEnabled) {
            this.jitEnabled = jitEnabled;
            this.server = alloc(StubServer.class);
            serversToClean.add(this.server);
            setField(this.server, StubServer.class, "adminMessages", new ArrayList<String>());

            DedicatedPlayerList pl = alloc(DedicatedPlayerList.class);
            setField(pl, PlayerList.class, "players", List.<ServerPlayer>of());
            this.server.players = pl;

            this.scoreboard = new ServerScoreboard(this.server) {
                @Override public void onPlayerRemoved(ScoreHolder holder) {}
                @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
            };
            this.scoreboard.addObjective("s", ObjectiveCriteria.DUMMY, Component.literal("s"),
                    ObjectiveCriteria.RenderType.INTEGER, false, null);
            this.server.sb = this.scoreboard;
            setField(this.server, MinecraftServer.class, "scoreboard", this.scoreboard);

            this.level = alloc(StubCommandLevel.class);
            this.level.stubServer = this.server;
            this.server.mainLevel = this.level;
            setField(this.server, MinecraftServer.class, "levels",
                    Map.of(net.minecraft.world.level.Level.OVERWORLD, this.level));
            this.level.stubScoreboard = this.scoreboard;
            this.level.gameTime = 1L;
            setField(this.level, StubCommandLevel.class, "entities", new ArrayList<Entity>());
            this.entities = this.level.entities;
            //? if >=1.21.4 {
            this.level.rules = new GameRules(FeatureFlags.VANILLA_SET);
            //? } else {
            //this.level.rules = new GameRules();
            //? }

            this.dispatcher = new CountingDispatcher();
            CommandBuildContext buildCtx = CommandBuildContext.simple(VANILLA_LOOKUP, FeatureFlags.VANILLA_SET);
            ExecuteCommand.register(this.dispatcher, buildCtx);
            //? if >=1.20.5 {
            ScoreboardCommand.register(this.dispatcher, buildCtx);
            //? } else {
            //ScoreboardCommand.register(this.dispatcher);
            //? }
            FunctionCommand.register(this.dispatcher);
            ReturnCommand.register(this.dispatcher);
            TagCommand.register(this.dispatcher);

            this.commands = new TestCommands(this.dispatcher, jitEnabled);
            this.server.cmds = this.commands;
            attachCommandsToServer(this.server, this.commands);

            if (jitEnabled) {
                this.mgr = ServerJitManager.getOrCreate(this.server);
                this.mgr.commandBlockExecutor().setLevel1Threshold(4);
            }
        }

        void attachFunctions(Map<String, List<String>> rawFunctions, boolean compileAll) {
            CommandSourceStack compileSrc = makeAdminSource();
            Map<net.minecraft.resources.Identifier, CommandFunction<CommandSourceStack>> fnMap = new LinkedHashMap<>();
            for (Map.Entry<String, List<String>> e : rawFunctions.entrySet()) {
                var mcId = McIds.parse(e.getKey());
                FunctionSourceCapture.record(mcId, e.getValue());
                fnMap.put(mcId, CommandFunction.fromLines(mcId, dispatcher, compileSrc, e.getValue()));
            }
            // Do not count datapack function compile parses as command-block runtime parses
            dispatcher.parses.set(0);
            ServerFunctionLibrary lib = alloc(ServerFunctionLibrary.class);
            setField(lib, ServerFunctionLibrary.class, "functions", fnMap);
            setField(lib, ServerFunctionLibrary.class, "tags", Map.of());
            this.library = lib;
            ServerFunctionManager fnMgr = new ServerFunctionManager(this.server, lib) {
                @Override public CommandSourceStack getGameLoopSender() { return compileSrc; }
            };
            this.server.fnMgr = fnMgr;
            setField(this.server, MinecraftServer.class, "functionManager", fnMgr);

            if (this.mgr != null) {
                this.mgr.onReload(lib);
                if (compileAll) {
                    for (String idStr : rawFunctions.keySet()) {
                        this.mgr.runtime().compileNow(ResourceId.parse(idStr), false);
                    }
                }
            }
        }

        CommandSourceStack makeAdminSource() {
            return new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(0.5, 64.5, 0.5),
                    Vec2.ZERO,
                    this.level,
                    //? if >=1.21.11 {
                    LevelBasedPermissionSet.GAMEMASTER,
                    //? } else {
                    //2,
                    //? }
                    "Server",
                    Component.literal("Server"),
                    this.server,
                    null
            );
        }

        Entity addMarker(int id, UUID uuid, String... tags) {
            Entity e = alloc(TestMarker.class);
            setField(e, Entity.class, "id", id);
            setField(e, Entity.class, "uuid", uuid);
            setField(e, Entity.class, "stringUUID", uuid.toString());
            setField(e, Entity.class, "type", EntityType.MARKER);
            setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
            setField(e, Entity.class, "position", new Vec3(0.5, 64.0, 0.5));
            setField(e, Entity.class, "deltaMovement", Vec3.ZERO);
            setField(e, Entity.class, "level", this.level);
            setField(e, Entity.class, "bb", new AABB(0.0, 64.0, 0.0, 1.0, 65.0, 1.0));
            this.entities.add(e);
            return e;
        }

        int score(String holderName) {
            Objective obj = this.scoreboard.getObjective("s");
            ReadOnlyScoreInfo info = this.scoreboard.getPlayerScoreInfo(ScoreHolder.forNameOnly(holderName), obj);
            return info == null ? Integer.MIN_VALUE : info.value();
        }

        int score(Entity e) {
            Objective obj = this.scoreboard.getObjective("s");
            ReadOnlyScoreInfo info = this.scoreboard.getPlayerScoreInfo(e, obj);
            return info == null ? Integer.MIN_VALUE : info.value();
        }

        void setScore(Entity e, int val) {
            Objective obj = this.scoreboard.getObjective("s");
            this.scoreboard.getOrCreatePlayerScore(e, obj).set(val);
        }

        void setCommandBlockOutputRule(boolean value) {
            //? if >=1.21.11 {
            this.level.rules.set(GameRules.COMMAND_BLOCK_OUTPUT, value, null);
            //? } else {
            //this.level.rules.getRule(GameRules.RULE_COMMANDBLOCKOUTPUT).set(value, null);
            //? }
        }

        void setSendCommandFeedbackRule(boolean value) {
            //? if >=1.21.11 {
            this.level.rules.set(GameRules.SEND_COMMAND_FEEDBACK, value, null);
            //? } else {
            //this.level.rules.getRule(GameRules.RULE_SENDCOMMANDFEEDBACK).set(value, null);
            //? }
        }

        TestCommandBlock newBlock(String cmd, boolean trackOutput) {
            TestCommandBlock b = new TestCommandBlock(this);
            b.setTrackOutput(trackOutput);
            b.setCommand(cmd);
            return b;
        }

        void advanceTick() {
            this.level.gameTime++;
        }
    }

    private static final class TestMarker extends Marker {
        TestMarker() { super(EntityType.MARKER, null); }
        @Override public Component getName() { return Component.literal("Marker#" + getId()); }
        @Override public Component getDisplayName() { return getName(); }
        @Override public @Nullable Component getCustomName() { return null; }
    }

    private static void attachCommandsToServer(MinecraftServer srv, Commands commands) {
        try {
            Field resourcesField = MinecraftServer.class.getDeclaredField("resources");
            resourcesField.setAccessible(true);
            ReloadableServerResources rr = alloc(ReloadableServerResources.class);
            setField(rr, ReloadableServerResources.class, "commands", commands);
            var ctor = resourcesField.getType().getDeclaredConstructors()[0];
            ctor.setAccessible(true);
            Object[] ctorArgs = new Object[ctor.getParameterCount()];
            Class<?>[] ptypes = ctor.getParameterTypes();
            for (int i = 0; i < ptypes.length; i++) {
                if (ptypes[i].equals(ReloadableServerResources.class)) {
                    ctorArgs[i] = rr;
                }
            }
            resourcesField.set(srv, ctor.newInstance(ctorArgs));
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private static void loadCommandViaNbt(TestCommandBlock block, String newCommand) {
        CompoundTag tag = new CompoundTag();
        tag.putString("Command", newCommand);
        tag.putBoolean("TrackOutput", block.isTrackOutput());
        //? if >=1.21.8 {
        RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        block.load(TagValueInput.create(ProblemReporter.DISCARDING, registries, tag));
        //? } else if >=1.20.5 {
        //RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        //block.load(tag, registries);
        //? } else {
        //block.load(tag);
        //? }
    }

    // =========================================================================
    // 1. Simple commands, failing conditions, execute store, Level 1B & Level 2
    // =========================================================================

    @Test
    void paritySimpleCommandsConditionsAndStoreAcrossLevel2AndLevel1BJit() {
        TestWorld van = new TestWorld(false);
        TestWorld jit = new TestWorld(true);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        List<String> commands = List.of(
                "scoreboard players add #a s 3",
                "scoreboard players set #zero s 0",
                "scoreboard players get #unset s",
                "execute if score #a s matches 1.. run scoreboard players add #hit s 1",
                "execute if score #a s matches 999 run scoreboard players add #hit s 1",
                "execute if score #a s matches 1..",
                "execute if score #a s matches 999",
                "execute store result score #cap s run scoreboard players add #a s 2"
        );

        // Pass A: trackOutput = true (Level 2 universal zero-reparse)
        List<TestCommandBlock> vanTracked = commands.stream().map(c -> van.newBlock(c, true)).toList();
        List<TestCommandBlock> jitTracked = commands.stream().map(c -> jit.newBlock(c, true)).toList();

        for (int tick = 0; tick < 6; tick++) {
            van.advanceTick();
            jit.advanceTick();
            for (int i = 0; i < commands.size(); i++) {
                boolean rv = vanTracked.get(i).tick();
                boolean rj = jitTracked.get(i).tick();
                assertEquals(rv, rj, "performCommand return mismatch for: " + commands.get(i));
                assertEquals(vanTracked.get(i).getSuccessCount(), jitTracked.get(i).getSuccessCount(),
                        "successCount mismatch (tracked) for: " + commands.get(i));
                assertEquals(stripTimestamp(vanTracked.get(i).getLastOutput()),
                        stripTimestamp(jitTracked.get(i).getLastOutput()),
                        "lastOutput mismatch for: " + commands.get(i));
            }
            for (String h : List.of("#a", "#zero", "#hit", "#cap")) {
                assertEquals(van.score(h), jit.score(h), "score mismatch for " + h + " tick=" + tick);
            }
        }
        assertEquals(commands.size(), jit.dispatcher.parses.get(),
                "Each distinct command must parse EXACTLY ONCE across 6 ticks");

        // Pass B: trackOutput = false + commandBlockOutput = false (fully silent across ALL MC versions -> Level 1B JIT!)
        van.setCommandBlockOutputRule(false);
        jit.setCommandBlockOutputRule(false);
        List<TestCommandBlock> vanSilent = commands.stream().map(c -> van.newBlock(c, false)).toList();
        List<TestCommandBlock> jitSilent = commands.stream().map(c -> jit.newBlock(c, false)).toList();

        for (int tick = 0; tick < 10; tick++) {
            van.advanceTick();
            jit.advanceTick();
            for (int i = 0; i < commands.size(); i++) {
                boolean rv = vanSilent.get(i).tick();
                boolean rj = jitSilent.get(i).tick();
                assertEquals(rv, rj);
                assertEquals(vanSilent.get(i).getSuccessCount(), jitSilent.get(i).getSuccessCount(),
                        "successCount mismatch (silent tick=" + tick + ") for: " + commands.get(i));
                assertEquals("", jitSilent.get(i).getLastOutput().getString(),
                        "Silent command block must keep lastOutput empty");
            }
            for (String h : List.of("#a", "#zero", "#hit", "#cap")) {
                assertEquals(van.score(h), jit.score(h), "silent score mismatch for " + h + " tick=" + tick);
            }
        }

        // Verify zero re-parses when switching from tracked -> silent blocks running the exact same commands!
        assertEquals(commands.size(), jit.dispatcher.parses.get(),
                "Silent blocks with identical commands must reuse deduplicated cache with ZERO extra parses");
        assertTrue(exec.compiledSilentCount() >= 4,
                "Hot silent command blocks must promote to Level 1B MCF-JIT bytecode, got " + exec.compiledSilentCount());
        assertTrue(exec.level1JitHits() >= 20,
                "Steady-state silent command blocks must execute via Level 1B JIT, got " + exec.level1JitHits());
    }

    // =========================================================================
    // 2. Multi-fork `execute as @e` parity (Level 2 & Level 1B JIT)
    // =========================================================================

    @Test
    void parityMultiForkExecuteAsEntitiesAcrossLevel2AndLevel1BJit() {
        TestWorld van = new TestWorld(false);
        TestWorld jit = new TestWorld(true);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        UUID[] uuids = new UUID[5];
        for (int i = 0; i < 5; i++) uuids[i] = new UUID(0x1000L, i + 1L);
        String[][] tagSets = {
                {"active"}, {"active"}, {"active"}, {"idle"}, {"idle"}
        };
        int[] initScores = {10, 0, 5, 20, 0};

        List<Entity> vanEnts = new ArrayList<>();
        List<Entity> jitEnts = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            Entity ve = van.addMarker(i + 1, uuids[i], tagSets[i]);
            Entity je = jit.addMarker(i + 1, uuids[i], tagSets[i]);
            van.setScore(ve, initScores[i]);
            jit.setScore(je, initScores[i]);
            vanEnts.add(ve);
            jitEnts.add(je);
        }

        List<String> forkCmds = List.of(
                "execute as @e[tag=active] run scoreboard players add @s s 1",
                "execute as @e[tag=active] if score @s s matches 5.. run scoreboard players add @s s 2",
                "execute as @e[tag=nobody] run scoreboard players add @s s 1",
                "execute as @e[tag=active] run tag @s add marked"
        );

        // Fully silent blocks across all MC versions (including <1.21.11 where commandBlockOutput controls admin broadcasts)
        van.setCommandBlockOutputRule(false);
        jit.setCommandBlockOutputRule(false);
        List<TestCommandBlock> vanBlocks = forkCmds.stream().map(c -> van.newBlock(c, false)).toList();
        List<TestCommandBlock> jitBlocks = forkCmds.stream().map(c -> jit.newBlock(c, false)).toList();

        for (int tick = 0; tick < 10; tick++) {
            van.advanceTick();
            jit.advanceTick();
            for (int i = 0; i < forkCmds.size(); i++) {
                assertEquals(vanBlocks.get(i).tick(), jitBlocks.get(i).tick());
                assertEquals(vanBlocks.get(i).getSuccessCount(), jitBlocks.get(i).getSuccessCount(),
                        "multi-fork successCount mismatch tick=" + tick + " cmd=" + forkCmds.get(i));
            }
            for (int e = 0; e < 5; e++) {
                assertEquals(van.score(vanEnts.get(e)), jit.score(jitEnts.get(e)),
                        "entity score mismatch tick=" + tick + " entity=" + e);
                assertEquals(vanEnts.get(e).getTags(), jitEnts.get(e).getTags(),
                        "entity tags mismatch tick=" + tick + " entity=" + e);
            }
        }

        // Exact expected counts on final tick:
        assertEquals(3, jitBlocks.get(0).getSuccessCount(), "3 active entities -> successCount=3");
        assertEquals(3, jitBlocks.get(1).getSuccessCount(), "after 10 ticks all 3 active have score >= 5 -> successCount=3");
        assertEquals(0, jitBlocks.get(2).getSuccessCount(), "0 matching entities -> successCount=0");
        assertEquals(0, jitBlocks.get(3).getSuccessCount(), "already-tagged entities -> tag add fails -> successCount=0");

        assertEquals(forkCmds.size(), jit.dispatcher.parses.get(),
                "Multi-fork commands must parse only once across 10 ticks");
        assertTrue(exec.level1JitHits() >= 10,
                "Hot silent multi-fork command blocks must execute via Level 1B JIT, got " + exec.level1JitHits());
    }

    // =========================================================================
    // 3. `function` calls: no-return, /return 7, /return 0, /return fail, fork+function
    // =========================================================================

    @Test
    void parityFunctionCallsAndLevel1ADirectFunctionFastPath() {
        TestWorld van = new TestWorld(false);
        TestWorld jit = new TestWorld(true);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        Map<String, List<String>> fns = new LinkedHashMap<>();
        fns.put("cb_test:no_return", List.of("scoreboard players add #fn_cnt s 1"));
        fns.put("cb_test:ret_seven", List.of("scoreboard players add #fn_cnt s 2", "return 7"));
        fns.put("cb_test:ret_zero", List.of("scoreboard players add #fn_cnt s 3", "return 0"));
        fns.put("cb_test:ret_fail", List.of("scoreboard players add #fn_cnt s 4", "return fail"));
        van.attachFunctions(fns, false);
        jit.attachFunctions(fns, true);

        for (int i = 0; i < 3; i++) {
            UUID u = new UUID(0x2000L, i + 1L);
            van.addMarker(10 + i, u, "runner");
            jit.addMarker(10 + i, u, "runner");
        }

        List<String> fnCmds = List.of(
                "function cb_test:no_return",
                "function cb_test:ret_seven",
                "function cb_test:ret_zero",
                "function cb_test:ret_fail",
                "execute as @e[tag=runner] run function cb_test:ret_seven",
                "execute as @e[tag=runner] run function cb_test:no_return",
                "execute as @e[tag=runner] run function cb_test:ret_fail"
        );
        //? if >=1.20.5 {
        int[] expectedCounts = {0, 1, 1, 0, 3, 0, 0};
        //? } else {
        //// MC 1.20.4 Vanilla FunctionCommand (MC-267262): non-silent decorateOutputIfNeeded calls orig.onSuccess(value)
        //int[] expectedCounts = {0, 1, 1, 1, 3, 0, 3};
        //? }

        // Test BOTH trackOutput=true AND trackOutput=false!
        for (boolean track : new boolean[]{true, false}) {
            List<TestCommandBlock> vanBlocks = fnCmds.stream().map(c -> van.newBlock(c, track)).toList();
            List<TestCommandBlock> jitBlocks = fnCmds.stream().map(c -> jit.newBlock(c, track)).toList();

            for (int tick = 0; tick < 8; tick++) {
                van.advanceTick();
                jit.advanceTick();
                for (int i = 0; i < fnCmds.size(); i++) {
                    assertEquals(vanBlocks.get(i).tick(), jitBlocks.get(i).tick());
                    assertEquals(expectedCounts[i], vanBlocks.get(i).getSuccessCount(),
                            "Vanilla sanity check for: " + fnCmds.get(i));
                    assertEquals(vanBlocks.get(i).getSuccessCount(), jitBlocks.get(i).getSuccessCount(),
                            "function successCount mismatch (track=" + track + ") for: " + fnCmds.get(i));
                    assertEquals(stripTimestamp(vanBlocks.get(i).getLastOutput()),
                            stripTimestamp(jitBlocks.get(i).getLastOutput()),
                            "function lastOutput mismatch (track=" + track + ") for: " + fnCmds.get(i));
                }
                assertEquals(van.score("#fn_cnt"), jit.score("#fn_cnt"),
                        "function side-effect score mismatch (track=" + track + ", tick=" + tick + ")");
            }
        }

        assertTrue(exec.level1FunctionHits() >= 32,
                "Plain `function <id>` blocks must hit Level 1A direct fast-path, got " + exec.level1FunctionHits());
        assertEquals(fnCmds.size(), jit.dispatcher.parses.get(),
                "Function command blocks must parse EXACTLY ONCE across tracked & silent runs");
    }

    // =========================================================================
    // 4. Zero-reparse proof, deduplication, `/` prefix vs leading spaces, syntax errors
    // =========================================================================

    @Test
    void parseCountDeduplicationPrefixNormalizationAndSyntaxErrors() {
        TestWorld van = new TestWorld(false);
        TestWorld jit = new TestWorld(true);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        TestCommandBlock b1 = jit.newBlock("scoreboard players add #dup s 1", true);
        TestCommandBlock b2 = jit.newBlock("/scoreboard players add #dup s 1", true);
        for (int t = 0; t < 50; t++) {
            jit.advanceTick();
            assertTrue(b1.tick());
            assertEquals(1, b1.getSuccessCount());
        }
        assertEquals(1, jit.dispatcher.parses.get(),
                "50 executions of the same command block MUST call CommandDispatcher.parse EXACTLY ONCE");
        assertEquals(49, exec.inlineCacheHits(), "49 steady-state ticks must hit per-block inline cache");

        // Second command block with leading `/` deduplicates to the exact same cache entry (ZERO extra parse!)
        jit.advanceTick();
        assertTrue(b2.tick());
        assertEquals(1, jit.dispatcher.parses.get(),
                "Leading '/' must normalize and deduplicate to existing entry with ZERO extra parses");
        assertEquals(1, exec.dedupCacheHits(), "Second block must hit deduplicated cache");
        assertEquals(51, jit.score("#dup"));

        // Leading whitespace must NOT be trimmed (must fail syntax parse identically to Vanilla!)
        TestCommandBlock vanSpace = van.newBlock("  scoreboard players add #dup s 1", true);
        TestCommandBlock jitSpace = jit.newBlock("  scoreboard players add #dup s 1", true);
        van.advanceTick();
        jit.advanceTick();
        vanSpace.tick();
        jitSpace.tick();
        assertEquals(0, vanSpace.getSuccessCount());
        assertEquals(0, jitSpace.getSuccessCount());
        assertEquals(stripTimestamp(vanSpace.getLastOutput()), stripTimestamp(jitSpace.getLastOutput()),
                "Leading whitespace syntax error must match Vanilla exactly");

        // Syntax error command: cached so repeated ticks STILL parse ONLY ONCE!
        TestCommandBlock vanBad = van.newBlock("nonexistent_cmd foo bar", true);
        TestCommandBlock jitBad = jit.newBlock("nonexistent_cmd foo bar", true);
        int parsesBeforeBad = jit.dispatcher.parses.get();
        for (int t = 0; t < 10; t++) {
            van.advanceTick();
            jit.advanceTick();
            vanBad.tick();
            jitBad.tick();
            assertEquals(0, jitBad.getSuccessCount());
            assertEquals(stripTimestamp(vanBad.getLastOutput()), stripTimestamp(jitBad.getLastOutput()),
                    "Cached syntax error output must match Vanilla bit-for-bit");
        }
        assertEquals(parsesBeforeBad + 1, jit.dispatcher.parses.get(),
                "Repeated syntax-error command block must parse EXACTLY ONCE");
        assertEquals(11, exec.syntaxErrorHits(), "1 leading-space syntax error + 10 unknown-command syntax errors");
    }

    // =========================================================================
    // 5. Invalidation: setCommand, load(NBT), /reload, scoreboard assumption deopt
    // =========================================================================

    @Test
    void invalidationOnSetCommandLoadReloadAndScoreboardAssumptionDeopt() {
        TestWorld jit = new TestWorld(true);
        jit.setCommandBlockOutputRule(false);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        TestCommandBlock block = jit.newBlock("scoreboard players add #inv s 1", false);
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(1, jit.score("#inv"));
        assertEquals(1, jit.dispatcher.parses.get());
        assertNotNull(block.mcfjit$getCachedEntry());

        // 1. setCommand() invalidates inline cache immediately
        block.setCommand("scoreboard players add #inv s 10");
        assertNull(block.mcfjit$getCachedEntry(), "setCommand MUST immediately clear inline cache");
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(11, jit.score("#inv"));
        assertEquals(2, jit.dispatcher.parses.get());

        // 2. load(NBT / ValueInput) invalidates inline cache immediately
        loadCommandViaNbt(block, "scoreboard players add #inv s 100");
        assertNull(block.mcfjit$getCachedEntry(), "load MUST immediately clear inline cache");
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(111, jit.score("#inv"));
        assertEquals(3, jit.dispatcher.parses.get());

        // 3. /reload increments epoch & clears deduplicated cache
        long epochBefore = exec.epoch();
        jit.attachFunctions(Map.of(), false);
        assertTrue(exec.epoch() > epochBefore, "/reload MUST increment CommandBlockJitExecutor epoch");
        assertEquals(0, exec.cacheSize(), "/reload MUST clear command block cache");
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(211, jit.score("#inv"));
        assertEquals(1, jit.dispatcher.parses.get(), "Execution after /reload must re-parse cleanly");

        // 4. Scoreboard objective assumption change invalidates compiled silent Level 1B entry
        for (int t = 0; t < 6; t++) {
            jit.advanceTick();
            assertTrue(block.tick());
        }
        assertTrue(exec.compiledSilentCount() >= 1, "Block must be Level-1B compiled before scoreboard deopt");
        long epochPreDeopt = exec.epoch();
        jit.mgr.onScoreboardObjectiveAssumptionChanged("s");
        assertTrue(exec.epoch() > epochPreDeopt,
                "Objective assumption change on assumed dummy objective MUST bump epoch");
        assertEquals(0, exec.cacheSize());
        assertEquals(0, exec.compiledSilentCount());
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(911, jit.score("#inv"));
        assertEquals(2, jit.dispatcher.parses.get());
    }

    // =========================================================================
    // 6. trackOutput, commandBlockOutput, lastExecution dedup, disabled fallback, bounded cap
    // =========================================================================

    @Test
    void trackOutputRulesSameTickDedupDisabledFallbackAndBoundedCache() {
        TestWorld van = new TestWorld(false);
        TestWorld jit = new TestWorld(true);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        // A. commandBlockOutput = false suppresses admin broadcasts identically to Vanilla
        van.setCommandBlockOutputRule(false);
        jit.setCommandBlockOutputRule(false);
        TestCommandBlock vb = van.newBlock("scoreboard players add #rule s 1", true);
        TestCommandBlock jb = jit.newBlock("scoreboard players add #rule s 1", true);
        van.advanceTick();
        jit.advanceTick();
        vb.tick();
        jb.tick();
        assertEquals(van.server.adminMessages, jit.server.adminMessages);
        assertTrue(jit.server.adminMessages.isEmpty(), "commandBlockOutput=false must suppress admin broadcasts");

        // B. commandBlockOutput = true emits identical admin broadcast & lastOutput
        van.setCommandBlockOutputRule(true);
        jit.setCommandBlockOutputRule(true);
        van.advanceTick();
        jit.advanceTick();
        vb.tick();
        jb.tick();
        assertEquals(van.server.adminMessages, jit.server.adminMessages);
        assertEquals(1, jit.server.adminMessages.size(), "commandBlockOutput=true must inform admins");
        assertEquals(stripTimestamp(vb.getLastOutput()), stripTimestamp(jb.getLastOutput()));

        // B2. trackOutput = false with commandBlockOutput = true MUST preserve exact Vanilla admin-broadcast parity
        //     (on <1.21.11 Vanilla still broadcasts to admins; on >=1.21.11 Vanilla uses CommandSource.NULL)
        TestCommandBlock vbUntracked = van.newBlock("scoreboard players add #rule s 1", false);
        TestCommandBlock jbUntracked = jit.newBlock("scoreboard players add #rule s 1", false);
        for (int t = 0; t < 6; t++) {
            van.advanceTick();
            jit.advanceTick();
            assertTrue(vbUntracked.tick());
            assertTrue(jbUntracked.tick());
            assertEquals(vbUntracked.getSuccessCount(), jbUntracked.getSuccessCount());
            assertEquals(van.server.adminMessages, jit.server.adminMessages,
                    "Admin broadcasts for trackOutput=false & commandBlockOutput=true must match Vanilla exactly");
        }

        // C. lastExecution same-tick deduplication: 2nd call on same gameTime returns false & does NOT run
        van.advanceTick();
        jit.advanceTick();
        assertTrue(vb.tick());
        assertTrue(jb.tick());
        assertFalse(vb.tick(), "Vanilla 2nd call in same tick must return false");
        assertFalse(jb.tick(), "JIT 2nd call in same tick must return false");
        assertEquals(van.score("#rule"), jit.score("#rule"));
        assertEquals(9, jit.score("#rule"));

        // D. Disabled fallback: ServerJitManager.setEnabled(false) cleanly delegates to Vanilla
        jit.mgr.setEnabled(false);
        long jitExecsBefore = exec.totalExecutions();
        int parsesBefore = jit.dispatcher.parses.get();
        for (int t = 0; t < 3; t++) {
            van.advanceTick();
            jit.advanceTick();
            assertTrue(vb.tick());
            assertTrue(jb.tick());
            assertEquals(vb.getSuccessCount(), jb.getSuccessCount());
            assertEquals(van.score("#rule"), jit.score("#rule"));
        }
        assertEquals(jitExecsBefore, exec.totalExecutions(),
                "Disabled ServerJitManager MUST NOT execute CommandBlockJitExecutor");
        assertEquals(parsesBefore + 3, jit.dispatcher.parses.get(),
                "Disabled ServerJitManager must cleanly fall back to Vanilla per-tick parsing");

        // E. Bounded cache cap: inserting > MAX_CACHE_ENTRIES never grows unbounded
        jit.mgr.setEnabled(true);
        TestCommandBlock churn = jit.newBlock("scoreboard players set #churn s 0", true);
        int totalDistinct = CommandBlockJitExecutor.MAX_CACHE_ENTRIES + 128;
        for (int i = 0; i < totalDistinct; i++) {
            jit.advanceTick();
            churn.setCommand("scoreboard players set #churn s " + i);
            assertTrue(churn.tick());
        }
        assertTrue(exec.cacheSize() <= CommandBlockJitExecutor.MAX_CACHE_ENTRIES,
                "Command block cache must remain bounded at <= " + CommandBlockJitExecutor.MAX_CACHE_ENTRIES
                        + ", got " + exec.cacheSize());
        assertEquals(totalDistinct - 1, jit.score("#churn"));
    }

    @Test
    void cachedContextChainDoesNotRetainLiveSourceAndMixinUsesNoRedirect() throws Exception {
        TestWorld jit = new TestWorld(true);
        TestCommandBlock block = jit.newBlock("scoreboard players add #detach s 1", true);
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(1, jit.score("#detach"));

        CommandBlockJitExecutor.CompiledCommandEntry entry = block.mcfjit$getCachedEntry();
        assertNotNull(entry);
        assertNotNull(entry.chain);
        CommandSourceStack pinnedSource = entry.chain.getTopContext().getSource();
        assertNotNull(pinnedSource);
        assertNull(pinnedSource.getLevel(), "Cached ContextChain MUST NOT pin live ServerLevel");
        assertNull(pinnedSource.getServer(), "Cached ContextChain MUST NOT pin live MinecraftServer");
        assertNull(pinnedSource.getEntity(), "Cached ContextChain MUST NOT pin live Entity");

        // Verify MixinBaseCommandBlock obeys the 0 @Redirect / 0 @Overwrite invariant
        Class<?> mixinCls = Class.forName("com.mcfjit.fabric12111.mixin.MixinBaseCommandBlock");
        for (java.lang.reflect.Method m : mixinCls.getDeclaredMethods()) {
            for (var ann : m.getDeclaredAnnotations()) {
                String annName = ann.annotationType().getName();
                assertNotEquals("org.spongepowered.asm.mixin.injection.Redirect", annName,
                        "MixinBaseCommandBlock#" + m.getName() + " must not use @Redirect");
                assertNotEquals("org.spongepowered.asm.mixin.Overwrite", annName,
                        "MixinBaseCommandBlock#" + m.getName() + " must not use @Overwrite");
            }
        }
    }
}
