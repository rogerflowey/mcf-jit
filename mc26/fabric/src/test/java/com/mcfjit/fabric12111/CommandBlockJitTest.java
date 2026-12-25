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
//? if >=26.4 {
import net.minecraft.commands.CommandBox;
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
//? }
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.tags.TagKey;
import com.mojang.serialization.Lifecycle;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ReloadableServerRegistries;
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
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.util.AbortableIterationConsumer;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.level.BaseCommandBlock;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.gamerules.GameRules;
import net.minecraft.world.level.storage.TagValueInput;
import net.minecraft.world.level.storage.ValueInput;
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
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end parity &amp; zero-reparse verification suite for {@link CommandBlockJitExecutor}
 * and {@code MixinBaseCommandBlock} across MC 26.1.2, 26.3, and 26.4.1 (including MC 26.4
 * {@code ParseBox} / {@code ParseContext} integration).
 */
class CommandBlockJitTest {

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

    private static String stripTimestamp(@Nullable Component c) {
        if (c == null) return "";
        String s = c.getString();
        return s.replaceFirst("^\\[\\d\\d:\\d\\d:\\d\\d\\] ", "");
    }

    // ---- Counting Brigadier Dispatcher ----

    private static final class CountingDispatcher<S> extends CommandDispatcher<S> {
        final AtomicInteger parses;

        CountingDispatcher(AtomicInteger parses) {
            super();
            this.parses = parses;
        }

        CountingDispatcher(com.mojang.brigadier.tree.RootCommandNode<S> root, AtomicInteger parses) {
            super(root);
            this.parses = parses;
        }

        @Override
        public ParseResults<S> parse(StringReader command, S source) {
            parses.incrementAndGet();
            return super.parse(command, source);
        }
    }

    // ---- Intercepting Commands (Simulates MixinBaseCommandBlock @Redirect in non-mixin JUnit) ----

    private static final class TestCommands extends Commands {
        boolean routeThroughJit;
        TestCommandBlock activeBlock;
        final Commands vanillaDelegate;
        final AtomicInteger parseCounter;

        //? if >=26.4 {
        @SuppressWarnings("unchecked")
        TestCommands(boolean routeThroughJit, AtomicInteger parseCounter) {
            super(d -> {
                ExecuteCommand.register(d);
                ScoreboardCommand.register(d);
                FunctionCommand.register(d);
                ReturnCommand.register(d);
                TagCommand.register(d);
            });
            this.routeThroughJit = routeThroughJit;
            this.parseCounter = parseCounter;
            ParseBox box = this.parseBox();
            CommandDispatcher<ParseContext> origDisp =
                    (CommandDispatcher<ParseContext>) getField(box, CommandBox.class, "dispatcher");
            CountingDispatcher<ParseContext> countingDisp = new CountingDispatcher<>(origDisp.getRoot(), parseCounter);
            setField(box, CommandBox.class, "dispatcher", countingDisp);

            Commands delegate = alloc(Commands.class);
            setField(delegate, Commands.class, "parseBox", box);
            this.vanillaDelegate = delegate;
        }
        //? } else {
        //TestCommands(CountingDispatcher<CommandSourceStack> dispatcher, boolean routeThroughJit, AtomicInteger parseCounter) {
        //    super(Commands.CommandSelection.DEDICATED, createFallbackBuildContext());
        //    setField(this, Commands.class, "dispatcher", dispatcher);
        //    this.routeThroughJit = routeThroughJit;
        //    this.parseCounter = parseCounter;
        //    Commands delegate = alloc(Commands.class);
        //    setField(delegate, Commands.class, "dispatcher", dispatcher);
        //    this.vanillaDelegate = delegate;
        //}
        //? }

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

        @Override
        public void load(ValueInput input) {
            mcfjit$invalidateCache();
            super.load(input);
        }

        boolean tick() {
            TestCommandBlock prev = world.commands.activeBlock;
            world.commands.activeBlock = this;
            try {
                return performCommand(world.level);
            } finally {
                world.commands.activeBlock = prev;
            }
        }

        @Override
        public void onUpdated(ServerLevel level) {}

        @Override
        public CommandSourceStack createCommandSourceStack(ServerLevel level, CommandSource source) {
            //? if >=26.3 {
            return new CommandSourceStack(
                    source,
                    new Vec3(0.5, 64.5, 0.5),
                    Vec2.ZERO,
                    level,
                    LevelBasedPermissionSet.GAMEMASTER,
                    getName(),
                    level.getServer()
            );
            //? } else {
            //return new CommandSourceStack(
            //        source,
            //        new Vec3(0.5, 64.5, 0.5),
            //        Vec2.ZERO,
            //        level,
            //        LevelBasedPermissionSet.GAMEMASTER,
            //        getName().getString(),
            //        getName(),
            //        level.getServer(),
            //        null
            //);
            //? }
        }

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
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public Commands getCommands() { return cmds; }
        @Override public ServerFunctionManager getFunctions() { return fnMgr; }
        @Override public DedicatedPlayerList getPlayerList() { return players; }
        @Override public GameRules getGameRules() { return mainLevel != null ? mainLevel.getGameRules() : null; }
        @Override public Iterable<ServerLevel> getAllLevels() {
            return mainLevel != null ? List.of(mainLevel) : List.of();
        }
        @Override public boolean shouldInformAdmins() { return true; }
        @Override public void sendSystemMessage(Component msg) { adminMessages.add(msg.getString()); }
        @Override public PermissionSet getFunctionCompilationPermissions() { return LevelBasedPermissionSet.GAMEMASTER; }
        @Override public ReloadableServerRegistries.Holder reloadableRegistries() {
            return new ReloadableServerRegistries.Holder(
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY));
        }
    }

    private static final class StubCommandLevel extends ServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        GameRules rules;
        long gameTime = 1L;
        final List<Entity> entities = new ArrayList<>();

        StubCommandLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public GameRules getGameRules() { return rules; }
        @Override public long getGameTime() { return gameTime; }
        @Override public boolean isCommandBlockEnabled() { return rules.get(GameRules.COMMAND_BLOCKS_WORK); }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
        @Override public RegistryAccess registryAccess() {
            return RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }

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
        final AtomicInteger parseCounter = new AtomicInteger();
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
            this.level.srv = this.server;
            this.server.mainLevel = this.level;
            this.level.sb = this.scoreboard;
            this.level.gameTime = 1L;
            this.level.rules = new GameRules(FeatureFlags.VANILLA_SET);
            setField(this.level, ServerLevel.class, "server", this.server);
            setField(this.level, StubCommandLevel.class, "entities", new ArrayList<Entity>());
            this.entities = this.level.entities;

            //? if >=26.4 {
            this.commands = new TestCommands(jitEnabled, parseCounter);
            //? } else {
            //CountingDispatcher<CommandSourceStack> disp = new CountingDispatcher<>(parseCounter);
            //CommandBuildContext buildCtx = createFallbackBuildContext();
            //ExecuteCommand.register(disp, buildCtx);
            //ScoreboardCommand.register(disp, buildCtx);
            //FunctionCommand.register(disp);
            //ReturnCommand.register(disp);
            //TagCommand.register(disp);
            //this.commands = new TestCommands(disp, jitEnabled, parseCounter);
            //? }
            this.server.cmds = this.commands;

            if (jitEnabled) {
                this.mgr = ServerJitManager.getOrCreate(this.server);
                this.mgr.commandBlockExecutor().setLevel1Threshold(4);
            }
        }

        void attachFunctions(Map<String, List<String>> rawFunctions, boolean compileAll) {
            CommandSourceStack compileSrc = makeAdminSource();
            Map<Identifier, CommandFunction<CommandSourceStack>> fnMap = new LinkedHashMap<>();
            //? if >=26.4 {
            ParseContext parseCtx = new ParseContext.Simple(
                    compileSrc.permissions(),
                    RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY),
                    FeatureFlags.VANILLA_SET,
                    ValidationWrapper.Provider.IMMEDIATE);
            //? }
            for (Map.Entry<String, List<String>> e : rawFunctions.entrySet()) {
                Identifier mcId = Identifier.parse(e.getKey());
                FunctionSourceCapture.record(mcId, e.getValue());
                //? if >=26.4 {
                fnMap.put(mcId, CommandFunction.fromLines(
                        mcId,
                        id -> reader -> commands.parseBox().parse(reader, parseCtx).unpack(),
                        e.getValue()));
                //? } else {
                //fnMap.put(mcId, CommandFunction.fromLines(mcId, commands.getDispatcher(), compileSrc, e.getValue()));
                //? }
            }
            // Do not count datapack function compile parses as command-block runtime parses
            parseCounter.set(0);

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
            //? if >=26.3 {
            return new CommandSourceStack(
                    CommandSource.NULL,
                    new Vec3(0.5, 64.5, 0.5),
                    Vec2.ZERO,
                    this.level,
                    LevelBasedPermissionSet.GAMEMASTER,
                    Component.literal("Server"),
                    this.server
            );
            //? } else {
            //return new CommandSourceStack(
            //        CommandSource.NULL,
            //        new Vec3(0.5, 64.5, 0.5),
            //        Vec2.ZERO,
            //        this.level,
            //        LevelBasedPermissionSet.GAMEMASTER,
            //        "Server",
            //        Component.literal("Server"),
            //        this.server,
            //        null
            //);
            //? }
        }

        Entity addMarker(int id, UUID uuid, String... tags) {
            Entity e = alloc(TestMarker.class);
            setField(e, Entity.class, "id", id);
            setField(e, Entity.class, "uuid", uuid);
            setField(e, Entity.class, "stringUUID", uuid.toString());
            setField(e, Entity.class, "type",
                    /*? if >=26.3 {*/ net.minecraft.world.entity.EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/);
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
            this.level.rules.set(GameRules.COMMAND_BLOCK_OUTPUT, value, null);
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
        TestMarker() {
            super(/*? if >=26.3 {*/ net.minecraft.world.entity.EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, null);
        }
        @Override public Component getName() { return Component.literal("Marker#" + getId()); }
        @Override public Component getDisplayName() { return getName(); }
        @Override public @Nullable Component getCustomName() { return null; }
    }

    private static void loadCommandViaNbt(TestCommandBlock block, String newCommand) {
        CompoundTag tag = new CompoundTag();
        tag.putString("Command", newCommand);
        tag.putBoolean("TrackOutput", block.isTrackOutput());
        RegistryAccess registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        block.load(TagValueInput.create(ProblemReporter.DISCARDING, registries, tag));
    }

    //? if <26.4 {
    //private static CommandBuildContext createFallbackBuildContext() {
    //    RegistryAccess builtIns = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
    //    HolderLookup.Provider provider = new HolderLookup.Provider() {
    //        @Override
    //        public java.util.stream.Stream<ResourceKey<? extends Registry<?>>> listRegistryKeys() {
    //            return builtIns.listRegistryKeys();
    //        }
    //
    //        @Override
    //        public <T> java.util.Optional<? extends HolderLookup.RegistryLookup<T>> lookup(
    //                ResourceKey<? extends Registry<? extends T>> key
    //        ) {
    //            var found = builtIns.lookup(key);
    //            if (found.isPresent()) return found;
    //            return java.util.Optional.of(new HolderLookup.RegistryLookup<>() {
    //                @Override public ResourceKey<? extends Registry<? extends T>> key() { return key; }
    //                @Override public Lifecycle registryLifecycle() { return Lifecycle.stable(); }
    //                @Override public java.util.Optional<Holder.Reference<T>> get(ResourceKey<T> id) { return java.util.Optional.empty(); }
    //                @Override public java.util.Optional<HolderSet.Named<T>> get(TagKey<T> id) { return java.util.Optional.empty(); }
    //                @Override public java.util.stream.Stream<Holder.Reference<T>> listElements() { return java.util.stream.Stream.empty(); }
    //                @Override public java.util.stream.Stream<HolderSet.Named<T>> listTags() { return java.util.stream.Stream.empty(); }
    //            });
    //        }
    //    };
    //    return CommandBuildContext.simple(provider, FeatureFlags.VANILLA_SET);
    //}
    //? }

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
        assertEquals(commands.size(), jit.parseCounter.get(),
                "Each distinct command must parse EXACTLY ONCE across 6 ticks");

        // Pass B: trackOutput = false (warms up past threshold=4 and compiles to Level 1B MCF-JIT bytecode!)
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

        assertEquals(commands.size(), jit.parseCounter.get(),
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
                assertEquals(vanEnts.get(e).entityTags(), jitEnts.get(e).entityTags(),
                        "entity tags mismatch tick=" + tick + " entity=" + e);
            }
        }

        assertEquals(3, jitBlocks.get(0).getSuccessCount());
        assertEquals(3, jitBlocks.get(1).getSuccessCount());
        assertEquals(0, jitBlocks.get(2).getSuccessCount());
        assertEquals(0, jitBlocks.get(3).getSuccessCount());

        assertEquals(forkCmds.size(), jit.parseCounter.get());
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
        int[] expectedCounts = {0, 1, 1, 0, 3, 0, 0};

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
        assertEquals(fnCmds.size(), jit.parseCounter.get(),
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
        assertEquals(1, jit.parseCounter.get(),
                "50 executions of the same command block MUST parse EXACTLY ONCE");
        assertEquals(49, exec.inlineCacheHits(), "49 steady-state ticks must hit per-block inline cache");

        jit.advanceTick();
        assertTrue(b2.tick());
        assertEquals(1, jit.parseCounter.get(),
                "Leading '/' must normalize and deduplicate to existing entry with ZERO extra parses");
        assertEquals(1, exec.dedupCacheHits());
        assertEquals(51, jit.score("#dup"));

        // Leading whitespace must NOT be trimmed
        TestCommandBlock vanSpace = van.newBlock("  scoreboard players add #dup s 1", true);
        TestCommandBlock jitSpace = jit.newBlock("  scoreboard players add #dup s 1", true);
        van.advanceTick();
        jit.advanceTick();
        vanSpace.tick();
        jitSpace.tick();
        assertEquals(0, vanSpace.getSuccessCount());
        assertEquals(0, jitSpace.getSuccessCount());
        assertEquals(stripTimestamp(vanSpace.getLastOutput()), stripTimestamp(jitSpace.getLastOutput()));

        // Syntax error command: cached so repeated ticks STILL parse ONLY ONCE
        TestCommandBlock vanBad = van.newBlock("nonexistent_cmd foo bar", true);
        TestCommandBlock jitBad = jit.newBlock("nonexistent_cmd foo bar", true);
        int parsesBeforeBad = jit.parseCounter.get();
        for (int t = 0; t < 10; t++) {
            van.advanceTick();
            jit.advanceTick();
            vanBad.tick();
            jitBad.tick();
            assertEquals(0, jitBad.getSuccessCount());
            assertEquals(stripTimestamp(vanBad.getLastOutput()), stripTimestamp(jitBad.getLastOutput()));
        }
        assertEquals(parsesBeforeBad + 1, jit.parseCounter.get());
        assertEquals(11, exec.syntaxErrorHits(), "1 leading-space syntax error + 10 unknown-command syntax errors");
    }

    // =========================================================================
    // 5. Invalidation: setCommand, load(ValueInput), /reload, scoreboard assumption deopt
    // =========================================================================

    @Test
    void invalidationOnSetCommandLoadReloadAndScoreboardAssumptionDeopt() {
        TestWorld jit = new TestWorld(true);
        CommandBlockJitExecutor exec = jit.mgr.commandBlockExecutor();

        TestCommandBlock block = jit.newBlock("scoreboard players add #inv s 1", false);
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(1, jit.score("#inv"));
        assertEquals(1, jit.parseCounter.get());
        assertNotNull(block.mcfjit$getCachedEntry());

        // 1. setCommand() invalidates inline cache immediately
        block.setCommand("scoreboard players add #inv s 10");
        assertNull(block.mcfjit$getCachedEntry());
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(11, jit.score("#inv"));
        assertEquals(2, jit.parseCounter.get());

        // 2. load(ValueInput) invalidates inline cache immediately
        loadCommandViaNbt(block, "scoreboard players add #inv s 100");
        assertNull(block.mcfjit$getCachedEntry());
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(111, jit.score("#inv"));
        assertEquals(3, jit.parseCounter.get());

        // 3. /reload increments epoch & clears deduplicated cache
        long epochBefore = exec.epoch();
        jit.attachFunctions(Map.of(), false);
        assertTrue(exec.epoch() > epochBefore);
        assertEquals(0, exec.cacheSize());
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(211, jit.score("#inv"));
        assertEquals(1, jit.parseCounter.get(), "Execution after /reload must re-parse cleanly (counter reset on attachFunctions)");

        // 4. Scoreboard objective assumption invalidation tears down compiled Level 1B entry
        for (int t = 0; t < 6; t++) {
            jit.advanceTick();
            assertTrue(block.tick());
        }
        assertTrue(exec.compiledSilentCount() >= 1);
        long epochPreDeopt = exec.epoch();
        jit.mgr.invalidateScoreboardAssumptions("s", "test_objective_change");
        assertTrue(exec.epoch() > epochPreDeopt);
        assertEquals(0, exec.cacheSize());
        assertEquals(0, exec.compiledSilentCount());
        jit.advanceTick();
        assertTrue(block.tick());
        assertEquals(911, jit.score("#inv"));
        assertEquals(2, jit.parseCounter.get());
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
        assertTrue(jit.server.adminMessages.isEmpty());

        // B. commandBlockOutput = true emits identical admin broadcast & lastOutput
        van.setCommandBlockOutputRule(true);
        jit.setCommandBlockOutputRule(true);
        van.advanceTick();
        jit.advanceTick();
        vb.tick();
        jb.tick();
        assertEquals(van.server.adminMessages, jit.server.adminMessages);
        assertEquals(1, jit.server.adminMessages.size());
        assertEquals(stripTimestamp(vb.getLastOutput()), stripTimestamp(jb.getLastOutput()));

        // C. lastExecution same-tick deduplication
        assertFalse(vb.tick());
        assertFalse(jb.tick());
        assertEquals(van.score("#rule"), jit.score("#rule"));
        assertEquals(2, jit.score("#rule"));

        // D. Disabled fallback
        jit.mgr.setEnabled(false);
        long jitExecsBefore = exec.totalExecutions();
        int parsesBefore = jit.parseCounter.get();
        for (int t = 0; t < 3; t++) {
            van.advanceTick();
            jit.advanceTick();
            assertTrue(vb.tick());
            assertTrue(jb.tick());
            assertEquals(vb.getSuccessCount(), jb.getSuccessCount());
            assertEquals(van.score("#rule"), jit.score("#rule"));
        }
        assertEquals(jitExecsBefore, exec.totalExecutions());
        assertEquals(parsesBefore + 3, jit.parseCounter.get());

        // E. Bounded cache cap
        jit.mgr.setEnabled(true);
        TestCommandBlock churn = jit.newBlock("scoreboard players set #churn s 0", true);
        int totalDistinct = CommandBlockJitExecutor.MAX_CACHE_ENTRIES + 128;
        for (int i = 0; i < totalDistinct; i++) {
            jit.advanceTick();
            churn.setCommand("scoreboard players set #churn s " + i);
            assertTrue(churn.tick());
        }
        assertTrue(exec.cacheSize() <= CommandBlockJitExecutor.MAX_CACHE_ENTRIES);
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
        Object pinnedSource = ((com.mojang.brigadier.context.CommandContext<?>) entry.chain.getTopContext()).getSource();
        if (pinnedSource instanceof CommandSourceStack css) {
            assertNull(css.getLevel(), "Cached ContextChain MUST NOT pin live ServerLevel");
            assertNull(css.getServer(), "Cached ContextChain MUST NOT pin live MinecraftServer");
            assertNull(css.getEntity(), "Cached ContextChain MUST NOT pin live Entity");
        } else if (pinnedSource != null) {
            assertFalse(pinnedSource instanceof BaseCommandBlock, "Cached ContextChain MUST NOT pin BaseCommandBlock");
        }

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
