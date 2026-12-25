package com.mcfjit.fabric12111;

import com.mcfjit.fabric12111.mixin.InvokerDisplay;
import com.mcfjit.fabric12111.mixin.MixinPlayerScores;
import com.mcfjit.fabric12111.mixin.MixinScoreboard;
import com.mcfjit.frontend.packrat.brigadier.ArgumentGrammarRegistry;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.Dictionary;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.jit.macro.Tier4FusedMacroFunction;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.jit.macro.Tier4FusedMacroLine;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.ShadowSpillMeta;
import com.mcfjit.runtime.TieredCallSiteRuntime;
import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.StringReader;
import com.mojang.brigadier.arguments.ArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import com.mojang.serialization.MapCodec;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.SharedConstants;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.DimensionArgument;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.commands.arguments.IdentifierArgument;
import net.minecraft.commands.arguments.coordinates.BlockPosArgument;
import net.minecraft.commands.arguments.coordinates.ColumnPosArgument;
import net.minecraft.commands.arguments.coordinates.Coordinates;
import net.minecraft.commands.arguments.coordinates.RotationArgument;
import net.minecraft.commands.arguments.coordinates.Vec3Argument;
import net.minecraft.commands.arguments.item.FunctionArgument;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.Holder;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.FullChunkStatus;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.Display;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.Relative;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.flag.FeatureFlagSet;
import net.minecraft.world.flag.FeatureFlags;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.PalettedContainer;
import net.minecraft.world.level.chunk.Strategy;
import net.minecraft.world.level.portal.TeleportTransition;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import sun.misc.Unsafe;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression suite covering all pre-0.5.0 stabilization fixes in {@code mc26/fabric/}
 * across MC 26.1.2, 26.3, and 26.4.1.
 */
final class Pre050FabricFixesTest {

    private static Unsafe UNSAFE;
    private static final AtomicInteger ENTITY_ID_SEQ = new AtomicInteger(1000);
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

    private static EntityType<?> markerType() {
        //? if >=26.3 {
        return EntityTypes.MARKER;
        //? } else {
        //return EntityType.MARKER;
        //? }
    }

    private static EntityType<?> zombieType() {
        //? if >=26.3 {
        return EntityTypes.ZOMBIE;
        //? } else {
        //return EntityType.ZOMBIE;
        //? }
    }

    private static CommandSourceStack makeCss(MinecraftServer srv, ServerLevel lvl) {
        //? if >=26.3 {
        return new CommandSourceStack(
                CommandSource.NULL, new Vec3(0, 64, 0), Vec2.ZERO,
                lvl, LevelBasedPermissionSet.GAMEMASTER, Component.literal("Server"), srv);
        //? } else {
        //return new CommandSourceStack(
        //        CommandSource.NULL, new Vec3(0, 64, 0), Vec2.ZERO,
        //        lvl, LevelBasedPermissionSet.GAMEMASTER, "Server", Component.literal("Server"), srv, null);
        //? }
    }

    // ---- Shared lightweight test stubs ----

    static final class InMemoryStorage extends CommandStorage {
        Map<Identifier, CompoundTag> map = new HashMap<>();

        InMemoryStorage() {
            super(null);
        }

        @Override
        public CompoundTag get(Identifier id) {
            return map.getOrDefault(id, new CompoundTag());
        }

        @Override
        public void set(Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
    }

    static final class StubPlayerList extends net.minecraft.server.dedicated.DedicatedPlayerList {
        List<ServerPlayer> allPlayers = new ArrayList<>();

        StubPlayerList() { super(null, null, null); }

        @Override public List<ServerPlayer> getPlayers() { return allPlayers; }
    }

    static class StubServer extends DedicatedServer {
        ServerScoreboard sb;
        Commands cmds;
        ServerFunctionManager fns;
        StubPlayerList playerList;
        List<ServerLevel> levelsList = List.of();
        RegistryAccess.Frozen regAccess;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override public ServerScoreboard getScoreboard() { return sb; }
        @Override public Commands getCommands() { return cmds; }
        @Override public ServerFunctionManager getFunctions() { return fns; }
        @Override public net.minecraft.server.dedicated.DedicatedPlayerList getPlayerList() { return playerList; }
        @Override public Iterable<ServerLevel> getAllLevels() { return levelsList; }
        @Override public Set<ResourceKey<Level>> levelKeys() { return Set.of(Level.OVERWORLD); }
        @Override public String[] getPlayerNames() { return new String[0]; }
        @Override public net.minecraft.server.ReloadableServerRegistries.Holder reloadableRegistries() {
            return new net.minecraft.server.ReloadableServerRegistries.Holder(registryAccess());
        }
        @Override public RegistryAccess.Frozen registryAccess() {
            return regAccess != null ? regAccess : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public net.minecraft.server.permissions.PermissionSet getFunctionCompilationPermissions() {
            return LevelBasedPermissionSet.GAMEMASTER;
        }
    }

    static final class TrackableStubScoreboard extends ServerScoreboard
            implements CachedServerScoreboard, ShadowSpillScoreboardAccess {
        long objGen = 1L;
        long newHolderEpoch = 1L;
        long teamGen = 1L;
        final Map<Objective, HolderBucketIndex> objBuckets = new IdentityHashMap<>();
        final Map<PlayerTeam, HolderBucketIndex> teamBuckets = new IdentityHashMap<>();
        final Map<String, TrackableStubPlayerScores> playerScoresMap = new HashMap<>();
        JitExecState activeSpill;

        TrackableStubScoreboard(MinecraftServer srv) {
            super(srv);
        }

        @Override public void onPlayerRemoved(ScoreHolder holder) {}
        @Override public void onPlayerScoreRemoved(ScoreHolder holder, Objective obj) {}
        @Override public void onTeamAdded(PlayerTeam team) {}
        @Override public void onTeamChanged(PlayerTeam team) {}
        @Override public void onTeamRemoved(PlayerTeam team) {}
        @Override public void onObjectiveAdded(Objective objective) { objGen++; }
        @Override public void onObjectiveChanged(Objective objective) {}
        @Override public void onObjectiveRemoved(Objective objective) { objGen++; }

        @Override
        @SuppressWarnings("unchecked")
        public boolean addPlayerToTeam(String playerName, PlayerTeam team) {
            PlayerTeam prev = getPlayersTeam(playerName);
            if (prev != null) {
                prev.getPlayers().remove(playerName);
            }
            Map<String, PlayerTeam> byPlayer = (Map<String, PlayerTeam>) getField(this, Scoreboard.class, "teamsByPlayer");
            byPlayer.put(playerName, team);
            return team.getPlayers().add(playerName);
        }

        @Override public long mcfjit$getGeneration() { return objGen; }
        @Override public long mcfjit$getObjectiveGeneration() { return objGen; }
        @Override public boolean mcfjit$isTracked(Objective objective) { return false; }
        @Override public void mcfjit$markDirty() {}
        @Override public void mcfjit$notifyScoreChanged(ScoreHolder holder, Objective objective, Score score) {}

        @Override public Map<String, ?> mcfjit$getPlayerScoresMap() { return playerScoresMap; }
        @Override public TrackablePlayerScores mcfjit$lookupPlayerScores(String holderName) { return playerScoresMap.get(holderName); }
        @Override public long mcfjit$getNewHolderEpoch() { return newHolderEpoch; }
        @Override public void mcfjit$bumpNewHolderEpoch() { newHolderEpoch++; }
        @Override public long mcfjit$getTeamGeneration() { return teamGen; }
        @Override public void mcfjit$bumpTeamGeneration() { teamGen++; }

        @Override
        public HolderBucketIndex mcfjit$getObjectiveHolderIndex(Objective obj) {
            return objBuckets.getOrDefault(obj, HolderBucketIndex.EMPTY);
        }

        @Override
        public HolderBucketIndex mcfjit$getTeamMemberIndex(PlayerTeam team) {
            return teamBuckets.getOrDefault(team, HolderBucketIndex.EMPTY);
        }

        @Override public JitExecState mcfjit$getActiveSpillState() { return activeSpill; }
        @Override public void mcfjit$setActiveSpillState(JitExecState state) { activeSpill = state; }

        void registerScore(String holderName, Objective obj, int value) {
            getOrCreatePlayerScore(ScoreHolder.forNameOnly(holderName), obj).set(value);
            UUID parsed = HolderBucketIndex.tryParseUuid(holderName);
            objBuckets.computeIfAbsent(obj, k -> new HolderBucketIndex()).add(holderName, parsed);
            TrackableStubPlayerScores tps = playerScoresMap.computeIfAbsent(
                    holderName, k -> new TrackableStubPlayerScores(this, holderName, parsed));
            tps.put(obj, value);
        }

        void registerTeam(PlayerTeam team, String holderName) {
            addPlayerToTeam(holderName, team);
            UUID parsed = HolderBucketIndex.tryParseUuid(holderName);
            teamBuckets.computeIfAbsent(team, k -> new HolderBucketIndex()).add(holderName, parsed);
            teamGen++;
        }
    }

    static final class TrackableStubPlayerScores implements TrackablePlayerScores {
        final Reference2ObjectOpenHashMap<Objective, Score> map = new Reference2ObjectOpenHashMap<>();
        Scoreboard owner;
        final String holderName;
        final UUID parsedUuid;
        boolean detached;

        TrackableStubPlayerScores(Scoreboard owner, String holderName, UUID parsedUuid) {
            this.owner = owner;
            this.holderName = holderName;
            this.parsedUuid = parsedUuid;
        }

        void put(Objective obj, int val) {
            Score s = new Score();
            s.value(val);
            map.put(obj, s);
        }

        @Override public Reference2ObjectOpenHashMap<Objective, Score> mcfjit$getScores() { return map; }
        @Override public boolean mcfjit$isDetached() { return detached; }
        @Override public void mcfjit$markDetached() { detached = true; }
        @Override public Scoreboard mcfjit$getOwner() { return owner; }
        @Override public void mcfjit$setOwner(Scoreboard owner) { this.owner = owner; }
        @Override public String mcfjit$getHolderName() { return holderName; }
        @Override public UUID mcfjit$getParsedUuid() { return parsedUuid; }
    }

    static class StubLevel extends ServerLevel implements IndexedServerLevel {
        MinecraftServer srv;
        ServerScoreboard sb;
        ServerLevelEntityIndex entityIndex;
        List<Entity> entities = new ArrayList<>();
        Map<UUID, Entity> entitiesByUuid = new HashMap<>();
        List<ServerPlayer> playerList = new ArrayList<>();
        ServerChunkCache chunkCache;
        Map<BlockPos, BlockEntity> blockEntities = new HashMap<>();

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, null, false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, null, false);
            //? }
        }

        @Override public MinecraftServer getServer() { return srv; }
        @Override public ServerScoreboard getScoreboard() { return sb != null ? sb : (srv != null ? srv.getScoreboard() : null); }
        @Override public ServerLevelEntityIndex dpturbo$getEntityIndex() { return entityIndex; }
        @Override public Iterable<Entity> getAllEntities() { return entities; }
        @Override public Entity getEntity(UUID uuid) { return entitiesByUuid.get(uuid); }
        @Override public List<ServerPlayer> players() { return playerList; }
        @Override public FeatureFlagSet enabledFeatures() { return FeatureFlags.VANILLA_SET; }
        @Override public RegistryAccess registryAccess() {
            return srv != null ? srv.registryAccess() : RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        }
        @Override public int getMinY() { return -64; }
        @Override public int getHeight() { return 384; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public boolean hasChunkAt(BlockPos pos) { return true; }
        @Override public ServerChunkCache getChunkSource() { return chunkCache; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos); }
        @Override public boolean isRaining() { return true; }
        @Override public boolean isThundering() { return false; }
        @Override public String toString() { return "StubLevel"; }

        @Override
        public <T extends Entity> void getEntities(
                net.minecraft.world.level.entity.EntityTypeTest<Entity, T> test,
                java.util.function.Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            for (Entity e : entities) {
                T cast = test.tryCast(e);
                if (cast != null && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= limit) return;
                }
            }
        }
    }

    static class StubMarker extends Marker {
        boolean alive = true;
        boolean stubOnGround;
        String plainName = "Marker";

        StubMarker() { super(null, null); }

        @Override public boolean isAlive() { return alive; }
        @Override public boolean onGround() { return stubOnGround; }
        @Override public void setOnGround(boolean v) { stubOnGround = v; }
        @Override public String getPlainTextName() { return plainName; }
        @Override public Component getDisplayName() { return Component.literal(plainName); }
        @Override public String toString() { return "StubMarker[" + plainName + "]"; }
        @Override public void setPos(double x, double y, double z) { setField(this, Entity.class, "position", new Vec3(x, y, z)); }
        @Override public void stopRiding() {}
        @Override public void setOldRot() {}

        @Override
        public void saveWithoutId(ValueOutput out) {
            out.putBoolean("OnGround", onGround());
            out.store("Pos", Vec3.CODEC, position());
            Set<String> t = entityTags();
            if (t != null && !t.isEmpty()) {
                ValueOutput.TypedOutputList<String> list = out.list("Tags", com.mojang.serialization.Codec.STRING);
                for (String s : t) list.add(s);
            }
            if (plainName != null) {
                out.putString("CustomName", plainName);
            }
        }

        @Override
        public void load(net.minecraft.world.level.storage.ValueInput in) {
            in.getString("CustomName").ifPresent(s -> this.plainName = s);
        }
    }

    static class CustomNameMarker extends StubMarker {
        String customBoardName;

        @Override
        public String getScoreboardName() {
            return customBoardName;
        }
    }

    static class StubPlayer extends ServerPlayer {
        boolean alive = true;
        String boardName;

        StubPlayer() { super(null, null, null, null); }

        @Override public boolean isAlive() { return alive; }
        @Override public String getScoreboardName() { return boardName; }
        @Override public String getPlainTextName() { return boardName; }
        @Override public Component getDisplayName() { return Component.literal(boardName); }
        @Override public String toString() { return "StubPlayer[" + boardName + "]"; }
    }

    static class StubLivingMob extends Mob {
        boolean teleportViaTransitionCalled;
        boolean lookAtCalled;
        boolean onGroundSet;

        StubLivingMob() { super(null, null); }

        @Override public boolean isAlive() { return true; }
        @Override public boolean isFallFlying() { return false; }
        @Override public void setOnGround(boolean v) { onGroundSet = v; }
        @Override public void stopRiding() {}
        @Override public void setPos(double x, double y, double z) { setField(this, Entity.class, "position", new Vec3(x, y, z)); }
        @Override public void setOldRot() {}
        @Override public void lookAt(net.minecraft.commands.arguments.EntityAnchorArgument.Anchor anchor, Vec3 target) { lookAtCalled = true; }

        @Override
        public Entity teleport(TeleportTransition transition) {
            teleportViaTransitionCalled = true;
            Vec3 pos = transition.position();
            setPos(pos.x, pos.y, pos.z);
            if (!transition.relatives().contains(Relative.Y_ROT)) {
                setYRot(transition.yRot());
                setYHeadRot(transition.yRot());
            }
            if (!transition.relatives().contains(Relative.X_ROT)) {
                setXRot(transition.xRot());
            }
            return this;
        }
    }

    static final class StubItemDisplay extends Display.ItemDisplay implements InvokerDisplay {
        int interpDelay = 7;
        int interpDelayWrites = 0;
        int interpDuration = 12;
        float viewRange = 2.5f;
        ItemStack displayStack = ItemStack.EMPTY;

        StubItemDisplay() { super(null, null); }

        @Override
        public SlotAccess getSlot(int slot) {
            return slot == 0 ? SlotAccess.of(() -> displayStack, s -> displayStack = s) : null;
        }
        @Override public net.minecraft.util.Brightness mcfjit$getBrightnessOverride() { return null; }
        @Override public void mcfjit$setBrightnessOverride(net.minecraft.util.Brightness b) {}
        @Override public int mcfjit$getTransformationInterpolationDuration() { return interpDuration; }
        @Override public void mcfjit$setTransformationInterpolationDuration(int v) { interpDuration = v; }
        @Override public int mcfjit$getTransformationInterpolationDelay() { return interpDelay; }
        @Override public void mcfjit$setTransformationInterpolationDelay(int v) { interpDelay = v; interpDelayWrites++; }
        @Override public float mcfjit$getViewRange() { return viewRange; }
        @Override public void mcfjit$setViewRange(float v) { viewRange = v; }
        @Override public void mcfjit$setTransformation(com.mojang.math.Transformation t) {}
        @Override public int mcfjit$getPosRotInterpolationDuration() { return 0; }
        @Override public void mcfjit$setPosRotInterpolationDuration(int v) {}
        @Override public float mcfjit$getShadowRadius() { return 0.0f; }
        @Override public void mcfjit$setShadowRadius(float v) {}
        @Override public float mcfjit$getShadowStrength() { return 1.0f; }
        @Override public void mcfjit$setShadowStrength(float v) {}
        @Override public float mcfjit$getWidth() { return 0.0f; }
        @Override public void mcfjit$setWidth(float v) {}
        @Override public float mcfjit$getHeight() { return 0.0f; }
        @Override public void mcfjit$setHeight(float v) {}
        @Override public int mcfjit$getGlowColorOverride() { return -1; }
        @Override public void mcfjit$setGlowColorOverride(int v) {}
        @Override public Display.BillboardConstraints mcfjit$getBillboardConstraints() { return Display.BillboardConstraints.FIXED; }
        @Override public void mcfjit$setBillboardConstraints(Display.BillboardConstraints c) {}
    }

    static final class StubChunkCache extends ServerChunkCache {
        LevelChunk singleChunk;
        int chunkX, chunkZ;
        AtomicInteger getChunkNowCalls = new AtomicInteger();

        StubChunkCache() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, 0, 0, false, null);
            //? } else {
            //super(null, null, null, null, null, null, 0, 0, false, null, null);
            //? }
        }

        @Override
        public LevelChunk getChunkNow(int cx, int cz) {
            getChunkNowCalls.incrementAndGet();
            return (cx == chunkX && cz == chunkZ) ? singleChunk : null;
        }
    }

    static final class StubChunk extends LevelChunk {
        LevelChunkSection[] sectionsArr;
        int minSectionY;
        FullChunkStatus status = FullChunkStatus.ENTITY_TICKING;

        StubChunk() { super(null, null); }

        @Override public FullChunkStatus getFullStatus() { return status; }
        @Override public int getSectionIndex(int y) { return (y >> 4) - minSectionY; }
        @Override public LevelChunkSection[] getSections() { return sectionsArr; }
    }

    static final class StubBlockEntity extends BlockEntity {
        StubBlockEntity(BlockPos pos) {
            super(BuiltInRegistries.BLOCK_ENTITY_TYPE.getValue(Identifier.withDefaultNamespace("chest")),
                    pos, Blocks.CHEST.defaultBlockState());
        }

        @Override
        protected void saveAdditional(ValueOutput out) {
            out.putString("text", "hello");
            out.putInt("num", 42);
        }
    }

    private StubServer newServer() {
        StubServer srv = alloc(StubServer.class);
        srv.levelsList = new ArrayList<>();
        srv.playerList = alloc(StubPlayerList.class);
        srv.playerList.allPlayers = new ArrayList<>();
        serversToClean.add(srv);
        return srv;
    }

    private StubLevel newLevel(StubServer srv) {
        StubLevel lvl = alloc(StubLevel.class);
        lvl.srv = srv;
        lvl.sb = srv.sb;
        lvl.entities = new ArrayList<>();
        lvl.entitiesByUuid = new HashMap<>();
        lvl.playerList = new ArrayList<>();
        lvl.blockEntities = new HashMap<>();
        lvl.entityIndex = new ServerLevelEntityIndex();
        setField(lvl, Level.class, "dimension", Level.OVERWORLD);
        srv.levelsList.add(lvl);
        return lvl;
    }

    private StubMarker makeMarker(StubLevel lvl, EntityType<?> type, UUID uuid, double x, double y, double z, String... tags) {
        StubMarker m = alloc(StubMarker.class);
        initEntityFields(m, lvl, type, uuid, x, y, z, tags);
        m.alive = true;
        m.plainName = "M_" + uuid.getLeastSignificantBits();
        return m;
    }

    private CustomNameMarker makeCustomNameMarker(
            StubLevel lvl, EntityType<?> type, UUID uuid, String boardName, double x, double y, double z, String... tags
    ) {
        CustomNameMarker m = alloc(CustomNameMarker.class);
        initEntityFields(m, lvl, type, uuid, x, y, z, tags);
        m.alive = true;
        m.customBoardName = boardName;
        m.plainName = boardName;
        return m;
    }

    private StubPlayer makePlayer(StubLevel lvl, UUID uuid, String name, double x, double y, double z, boolean alive, int xpLevel) {
        StubPlayer p = alloc(StubPlayer.class);
        initEntityFields(p, lvl, /*? if >=26.3 {*/ EntityTypes.PLAYER /*?} else {*/ /*EntityType.PLAYER*/ /*?}*/, uuid, x, y, z);
        p.alive = alive;
        p.boardName = name;
        p.experienceLevel = xpLevel;
        return p;
    }

    private void initEntityFields(Entity e, StubLevel lvl, EntityType<?> type, UUID uuid, double x, double y, double z, String... tags) {
        setField(e, Entity.class, "id", ENTITY_ID_SEQ.incrementAndGet());
        setField(e, Entity.class, "level", lvl);
        setField(e, Entity.class, "type", type);
        setField(e, Entity.class, "uuid", uuid);
        setField(e, Entity.class, "stringUUID", uuid.toString());
        setField(e, Entity.class, "position", new Vec3(x, y, z));
        setField(e, Entity.class, "bb", new net.minecraft.world.phys.AABB(x - 0.5, y, z - 0.5, x + 0.5, y + 1.0, z + 0.5));
        setField(e, Entity.class, "deltaMovement", Vec3.ZERO);
        setField(e, Entity.class, "tags", new LinkedHashSet<>(Arrays.asList(tags)));
        setField(e, Entity.class, "removalReason", null);
        setField(e, Entity.class, "passengers", com.google.common.collect.ImmutableList.of());
    }

    private void trackEntity(StubLevel lvl, Entity e) {
        lvl.entities.add(e);
        lvl.entitiesByUuid.put(e.getUUID(), e);
        if (e instanceof ServerPlayer sp) {
            lvl.playerList.add(sp);
            if (lvl.srv instanceof StubServer ss && ss.playerList != null) {
                ss.playerList.allPlayers.add(sp);
            }
        }
        lvl.entityIndex.onEntityAdded(e);
    }

    /** Installs a single zero-stringify preferred FusedMacroInvoker inside a Tier4FusedMacroFunction or Tier4FusedMacroLine. */
    private static void installPreferredInvoker(Object tier4Holder, Class<?> holderCls, Object permKey, FusedMacroInvoker<Object> invoker) throws Exception {
        Class<?> baseCls = holderCls.getSuperclass();
        Class<?> scopeCls = Arrays.stream(holderCls.getDeclaredClasses())
                .filter(c -> c.getSimpleName().endsWith("ScopeState")).findFirst().orElseThrow();
        Class<?> baseScopeCls = scopeCls.getSuperclass();
        Class<?> shapeCls = Arrays.stream(baseCls.getDeclaredClasses())
                .filter(c -> c.getSimpleName().equals("CompiledShape")).findFirst().orElseThrow();

        Constructor<?> shapeCtor = shapeCls.getDeclaredConstructor(
                long.class, FusedMacroInvoker.class, boolean.class, boolean.class, boolean.class);
        shapeCtor.setAccessible(true);
        Object shape = shapeCtor.newInstance(0L, invoker, true, true, false);

        Object scope = alloc(scopeCls);
        setField(scope, baseScopeCls, "cacheKey", permKey);
        setField(scope, baseScopeCls, "preferred", shape);
        Object shapeArr = java.lang.reflect.Array.newInstance(shapeCls, 1);
        java.lang.reflect.Array.set(shapeArr, 0, shape);
        setField(scope, baseScopeCls, "shapes", shapeArr);

        setField(tier4Holder, baseCls, "fastScope", scope);
    }

    // =========================================================================
    // 1. B-P0-1: evalFunctionPredicate unwinds leaked shadow spill in finally
    // =========================================================================

    @SuppressWarnings("unused")
    private static void leakSpillAndThrow(
            JitExecState state, ServerLevel level, Entity exec,
            double x, double y, double z, float yaw, float pitch, int ctxFlags
    ) {
        state.spillDepth++;
        throw new IllegalStateException("simulated mid-predicate failure");
    }

    @Test
    void bP01_evalFunctionPredicateUnwindsLeakedShadowSpillFrameInFinally() throws Throwable {
        StubServer srv = newServer();
        StubLevel lvl = newLevel(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        ResourceId fnId = ResourceId.parse("pre050:leak_pred");
        Identifier mcId = Identifier.fromNamespaceAndPath("pre050", "leak_pred");

        ServerFunctionLibrary stubLib = alloc(ServerFunctionLibrary.class);
        PlainTextFunction<CommandSourceStack> dummyFn = new PlainTextFunction<>(mcId, List.of());
        setField(stubLib, ServerFunctionLibrary.class, "functions", Map.of(mcId, dummyFn));
        setField(stubLib, ServerFunctionLibrary.class, "tags", Map.of());

        Object activeGen = getField(mgr, ServerJitManager.class, "activeGeneration");
        Class<?> genCls = activeGen.getClass();
        var rc = genCls.getRecordComponents();
        Object[] args = new Object[rc.length];
        Class<?>[] types = new Class<?>[rc.length];
        for (int i = 0; i < rc.length; i++) {
            types[i] = rc[i].getType();
            args[i] = rc[i].getName().equals("library") ? stubLib : rc[i].getAccessor().invoke(activeGen);
        }
        Constructor<?> genCtor = genCls.getDeclaredConstructor(types);
        genCtor.setAccessible(true);
        setField(mgr, ServerJitManager.class, "activeGeneration", genCtor.newInstance(args));

        @SuppressWarnings("unchecked")
        TieredCallSiteRuntime<ResourceId, CommandFunction<CommandSourceStack>> runtime =
                (TieredCallSiteRuntime<ResourceId, CommandFunction<CommandSourceStack>>)
                        getField(mgr, ServerJitManager.class, "runtime");

        MethodHandle leakMh = MethodHandles.lookup().findStatic(
                Pre050FabricFixesTest.class, "leakSpillAndThrow",
                MethodType.methodType(void.class, JitExecState.class, ServerLevel.class, Entity.class,
                        double.class, double.class, double.class, float.class, float.class, int.class));
        runtime.installCompiledSlotForTest(
                fnId, false,
                new com.mcfjit.jit.codegen.HiddenClassLoader.LoadedClass(Pre050FabricFixesTest.class, leakMh, 8, 0),
                List.of());

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);
        AtomicInteger drainCalls = new AtomicInteger();
        st.spillDrainHook = s -> {
            drainCalls.incrementAndGet();
            s.spillDepth = 0;
        };

        assertFalse(mgr.evalFunctionPredicate(new Callee.Direct(fnId), st, lvl, null, 0, 64, 0, 0f, 0f, 0));
        assertEquals(1, drainCalls.get(), "B-P0-1: evalFunctionPredicate finally MUST drain leaked shadow spill!");
        assertEquals(0, st.spillDepth);
    }

    // =========================================================================
    // 2. B-P0-2 & P2-3: MixinScoreboard + MixinPlayerScores target verification
    // =========================================================================

    @Test
    void bP02_and_p23_mixinScoreboardAndPlayerScoresTargetsAndZeroOverwriteRedirectInvariant() throws Exception {
        // Verify exact MC Scoreboard & PlayerScores targets exist across 26.1.2, 26.3, 26.4.1
        Method addObj = Scoreboard.class.getDeclaredMethod(
                "addObjective", String.class, ObjectiveCriteria.class, Component.class,
                ObjectiveCriteria.RenderType.class, boolean.class,
                net.minecraft.network.chat.numbers.NumberFormat.class);
        assertNotNull(addObj);
        Method packScores = Scoreboard.class.getDeclaredMethod("packPlayerScores");
        assertNotNull(packScores);
        Class<?> playerScoresCls = Class.forName("net.minecraft.world.scores.PlayerScores");
        Method getOrCreate = playerScoresCls.getDeclaredMethod("getOrCreate", Objective.class, Consumer.class);
        assertNotNull(getOrCreate);

        // Verify MixinScoreboard injects into addObjective & packPlayerScores with ZERO @Overwrite / @Redirect
        Set<String> injectedTargets = new HashSet<>();
        for (Method m : MixinScoreboard.class.getDeclaredMethods()) {
            assertNull(m.getAnnotation(Overwrite.class), "ZERO @Overwrite allowed on MixinScoreboard");
            assertNull(m.getAnnotation(Redirect.class), "ZERO @Redirect allowed on MixinScoreboard");
            Inject inj = m.getAnnotation(Inject.class);
            if (inj != null) {
                injectedTargets.addAll(Arrays.asList(inj.method()));
            }
        }
        assertTrue(injectedTargets.contains("addObjective"), "B-P0-2: MixinScoreboard must inject into addObjective");
        assertTrue(injectedTargets.contains("packPlayerScores"), "B-P0-2: MixinScoreboard must inject into packPlayerScores");

        // Verify MixinPlayerScores has HEAD+RETURN injects on getOrCreate and ZERO @Overwrite / @Redirect
        int getOrCreateInjects = 0;
        for (Method m : MixinPlayerScores.class.getDeclaredMethods()) {
            assertNull(m.getAnnotation(Overwrite.class), "ZERO @Overwrite allowed on MixinPlayerScores");
            assertNull(m.getAnnotation(Redirect.class), "ZERO @Redirect allowed on MixinPlayerScores");
            Inject inj = m.getAnnotation(Inject.class);
            if (inj != null && Arrays.stream(inj.method()).anyMatch(s -> s.equals("getOrCreate") || s.startsWith("getOrCreate("))) {
                getOrCreateInjects++;
            }
        }
        assertEquals(2, getOrCreateInjects, "P2-3: MixinPlayerScores must have HEAD + RETURN injects on getOrCreate");
    }

    // =========================================================================
    // 3. B-P0-3: tryExecuteWholeFunctionTier4 mid-exec exception isolation
    // =========================================================================

    @Test
    void bP03_tryExecuteWholeFunctionTier4IsolatesMidExecExceptionAndDrainsSpill() throws Exception {
        StubServer srv = newServer();
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        StubLevel lvl = newLevel(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        CommandSourceStack baseCss = makeCss(srv, lvl);
        JitExecState st = new JitExecState();
        st.reset(100, 100, false);
        st.baseSource = baseCss;
        CommandSourceStack effPermCss = CommandDispatchRuntimeOps.resolveEffectiveCommandParseSource(
                st, srv, baseCss, mgr.caches());
        CommandSourceStack permCss = effPermCss != null ? effPermCss : baseCss;
        Object permKey = "perm_key_test";
        st.cachedEffectivePermSource = permCss;
        st.cachedEffectivePermKey = permKey;

        @SuppressWarnings("unchecked")
        Tier4FusedMacroFunction<Object> throwingTier4 = alloc(Tier4FusedMacroFunction.class);
        setField(throwingTier4, Tier4FusedMacroFunction.class, "canFuse", true);
        installPreferredInvoker(throwingTier4, Tier4FusedMacroFunction.class, permKey,
                (src, pk, args, gs, execState, level, executor, x, y, z, yaw, pitch, flags) -> {
                    ((JitExecState) execState).spillDepth++;
                    throw new IllegalStateException("simulated Tier-4 mid-exec failure");
                });

        AtomicInteger drainCalls = new AtomicInteger();
        st.spillDrainHook = s -> {
            drainCalls.incrementAndGet();
            s.spillDepth = 0;
        };

        Method tryExecT4 = ServerJitManager.class.getDeclaredMethod(
                "tryExecuteWholeFunctionTier4",
                ResourceId.class, Tier4FusedMacroFunction.class, Object[].class,
                JitExecState.class, ServerLevel.class, Entity.class,
                double.class, double.class, double.class, float.class, float.class, int.class,
                CommandSourceStack.class);
        tryExecT4.setAccessible(true);

        Object outcome = tryExecT4.invoke(
                mgr, ResourceId.parse("pre050:boom_t4"), throwingTier4, new Object[]{"1"},
                st, lvl, null, 0.0, 64.0, 0.0, 0f, 0f, 0, permCss);
        assertNotNull(outcome);
        assertEquals("MID_EXEC_FAILED", outcome.toString(),
                "B-P0-3: Mid-exec exception in Tier-4 MUST return MID_EXEC_FAILED instead of escaping!");
        assertEquals(1, drainCalls.get(), "B-P0-3: Leaked shadow spill MUST be drained on Tier-4 exception!");
        assertEquals(0, st.spillDepth);
    }

    // =========================================================================
    // 4. C-P0-1: tryExecutePolymorphicMacro epoch validation on cacheEpoch
    // =========================================================================

    @Test
    void cP01_tryExecutePolymorphicMacroInvalidatesLinkedSlotOnCacheEpochBump() throws Exception {
        StubServer srv = newServer();
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        //? if >=26.4 {
        srv.cmds = new Commands(d -> d.register(LiteralArgumentBuilder.<CommandSourceStack>literal("noop").executes(c -> 1)));
        //? } else {
        //CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        //disp.register(LiteralArgumentBuilder.<CommandSourceStack>literal("noop").executes(c -> 1));
        //class StubCommands extends Commands {
        //    CommandDispatcher<CommandSourceStack> d;
        //    StubCommands() { super(null, null); }
        //    @Override public CommandDispatcher<CommandSourceStack> getDispatcher() { return d; }
        //}
        //StubCommands cmds = alloc(StubCommands.class);
        //cmds.d = disp;
        //srv.cmds = cmds;
        //? }

        StubLevel lvl = newLevel(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);
        ServerRuntimeCaches caches = mgr.caches();

        MacroTemplateSlot slot = new MacroTemplateSlot("noop $(a)", List.of("a"));
        CommandDispatchRuntimeOps.LinkedMacroSlot linked = new CommandDispatchRuntimeOps.LinkedMacroSlot(slot);

        AtomicInteger staleInvocations = new AtomicInteger();
        @SuppressWarnings("unchecked")
        Tier4FusedMacroLine<Object> staleSentinel = alloc(Tier4FusedMacroLine.class);
        installPreferredInvoker(staleSentinel, Tier4FusedMacroLine.class, LevelBasedPermissionSet.GAMEMASTER,
                (src, pk, args, gs, execState, level, executor, x, y, z, yaw, pitch, flags) -> {
                    staleInvocations.incrementAndGet();
                    return true;
                });

        long initialCacheEpoch = caches.cacheEpoch.get();
        long initialReloadEpoch = caches.reloadEpoch.get();
        linked.tier4Line = staleSentinel;
        linked.tier4FnParams = List.of("a");
        linked.tier4Epoch = initialCacheEpoch;

        // Bump cacheEpoch WITHOUT bumping reloadEpoch (simulating scoreboard objective assumption change!)
        caches.clearScoreCache();
        assertEquals(initialCacheEpoch + 1, caches.cacheEpoch.get());
        assertEquals(initialReloadEpoch, caches.reloadEpoch.get());

        Method tryPoly = CommandDispatchRuntimeOps.class.getDeclaredMethod(
                "tryExecutePolymorphicMacro",
                JitExecState.class, ServerLevel.class, CommandDispatchRuntimeOps.LinkedMacroSlot.class,
                String.class, Object[].class, List.class);
        tryPoly.setAccessible(true);

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);
        st.baseSource = makeCss(srv, lvl);

        tryPoly.invoke(null, st, lvl, linked, "noop $(a)", new Object[]{"x"}, List.of("a"));
        assertEquals(0, staleInvocations.get(),
                "C-P0-1: Stale Tier4FusedMacroLine MUST NOT execute after cacheEpoch bump!");
        assertNotSame(staleSentinel, linked.tier4Line,
                "C-P0-1: LinkedMacroSlot.tier4Line MUST be refreshed on cacheEpoch bump!");
        assertEquals(caches.cacheEpoch.get(), linked.tier4Epoch);
    }

    // =========================================================================
    // 5. C-P0-2: DISPLAY_START_INTERPOLATION unconditional write
    // =========================================================================

    @Test
    void cP02_displayStartInterpolationWritesUnconditionallyEvenWhenValueUnchanged() {
        StubItemDisplay disp = alloc(StubItemDisplay.class);
        disp.interpDelay = 7;
        disp.interpDelayWrites = 0;

        assertTrue(EntityRuntimeOps.writeEntityLocalFieldInt(
                disp, EntityFieldId.DISPLAY_START_INTERPOLATION.ordinal(), 7),
                "C-P0-2: DISPLAY_START_INTERPOLATION must return true even when writing identical delay!");
        assertEquals(1, disp.interpDelayWrites);

        assertTrue(EntityRuntimeOps.writeEntityLocalFieldInt(
                disp, EntityFieldId.DISPLAY_START_INTERPOLATION.ordinal(), 7));
        assertEquals(2, disp.interpDelayWrites);
    }

    // =========================================================================
    // 7. D-P0-1: HolderBucketIndex.tryParseUuid lowercase-only hex
    // =========================================================================

    @Test
    void dP01_holderBucketIndexTryParseUuidAcceptsCanonicalLowercaseOnly() {
        UUID u = UUID.fromString("12345678-9abc-def0-1234-56789abcdef0");
        assertEquals(u, HolderBucketIndex.tryParseUuid("12345678-9abc-def0-1234-56789abcdef0"));
        assertNull(HolderBucketIndex.tryParseUuid("12345678-9ABC-def0-1234-56789abcdef0"),
                "D-P0-1: Uppercase hex UUIDs must NOT be classified as Entity UUIDs!");
        assertNull(HolderBucketIndex.tryParseUuid("12345678-9abc-def0-1234-56789abcdeF0"));
        assertNull(HolderBucketIndex.tryParseUuid("not-a-uuid"));
        assertNull(HolderBucketIndex.tryParseUuid(""));
    }

    // =========================================================================
    // 8. D-P0-2 & P2-5: HolderBucket dedup, requiresAlive, player pre-filter
    // =========================================================================

    @Test
    void dP02_and_p25_holderBucketDrivingDeduplicatesRespectsRequiresAliveAndPreFiltersPlayers() {
        StubServer srv = newServer();
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        StubLevel lvl = newLevel(srv);

        Objective obj = sb.addObjective("s", ObjectiveCriteria.DUMMY,
                Component.literal("s"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        PlayerTeam redTeam = sb.addPlayerTeam("red");

        UUID pAliveId = new UUID(0x1111L, 0x0001L);
        UUID pDeadId = new UUID(0x1111L, 0x0002L);
        UUID pOtherId = new UUID(0x1111L, 0x0003L);
        UUID customEntId = new UUID(0x2222L, 0x0001L);
        UUID plainMarkerId = new UUID(0x2222L, 0x0002L);

        StubPlayer pAlive = makePlayer(lvl, pAliveId, "Alice", 0, 64, 0, true, 10);
        StubPlayer pDead = makePlayer(lvl, pDeadId, "DeadBob", 0, 64, 0, false, 10);
        StubPlayer pOther = makePlayer(lvl, pOtherId, "Outsider", 0, 64, 0, true, 10);
        CustomNameMarker customEnt = makeCustomNameMarker(lvl, markerType(), customEntId, "CustomMob", 0, 64, 0);
        StubMarker plainMarker = makeMarker(lvl, markerType(), plainMarkerId, 0, 64, 0);

        trackEntity(lvl, pAlive);
        trackEntity(lvl, pDead);
        trackEntity(lvl, pOther);
        trackEntity(lvl, customEnt);
        trackEntity(lvl, plainMarker);

        // Register BOTH name (nonUuid) AND stringUUID (uuids) in the score bucket to trigger overlap!
        sb.registerScore("Alice", obj, 5);
        sb.registerScore(pAliveId.toString(), obj, 5);
        sb.registerScore("DeadBob", obj, 5);
        sb.registerScore(pDeadId.toString(), obj, 5);
        sb.registerScore("CustomMob", obj, 5);
        sb.registerScore(customEntId.toString(), obj, 5);
        sb.registerScore(plainMarkerId.toString(), obj, 5);

        // Same overlap in team bucket (including customTeam entry!)
        sb.registerTeam(redTeam, "Alice");
        sb.registerTeam(redTeam, pAliveId.toString());
        sb.registerTeam(redTeam, "DeadBob");
        sb.registerTeam(redTeam, "CustomMob");
        sb.registerTeam(redTeam, customEntId.toString());
        sb.registerTeam(redTeam, plainMarkerId.toString());

        // Score-driven @e[scores={s=5}]: alive only -> Alice, CustomMob, plainMarker (3, ZERO duplicates, Outsider excluded!)
        SelectorPlan scoreE = SelectorPlan.parse("@e[scores={s=5}]");
        List<Entity> scoreEList = SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, scoreE, true);
        assertEquals(3, scoreEList.size(), "D-P0-2: @e[scores={s=5}] must deduplicate and skip dead players: " + scoreEList);
        assertEquals(Set.of(pAlive, customEnt, plainMarker), new HashSet<>(scoreEList));
        assertEquals(3, SelectorRuntimeOps.countEntities(lvl, null, 0, 64, 0, scoreE));

        // Score-driven @a[scores={s=5}]: dead players INCLUDED -> Alice + DeadBob (2, ZERO duplicates!)
        SelectorPlan scoreA = SelectorPlan.parse("@a[scores={s=5}]");
        List<Entity> scoreAList = SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, scoreA, true);
        assertEquals(2, scoreAList.size(), "D-P0-2: @a[scores={s=5}] must include dead players & deduplicate");
        assertEquals(Set.of(pAlive, pDead), new HashSet<>(scoreAList));
        assertEquals(2, SelectorRuntimeOps.countEntities(lvl, null, 0, 64, 0, scoreA));

        // Team-driven @e[team=red]: alive only -> Alice, CustomMob, plainMarker (3, ZERO duplicates across uuids/customTeam/customNames!)
        SelectorPlan teamE = SelectorPlan.parse("@e[team=red]");
        List<Entity> teamEList = SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, teamE, true);
        assertEquals(3, teamEList.size(), "D-P0-2: @e[team=red] must deduplicate customTeam & uuids: " + teamEList);
        assertEquals(Set.of(pAlive, customEnt, plainMarker), new HashSet<>(teamEList));
        assertEquals(3, SelectorRuntimeOps.countEntities(lvl, null, 0, 64, 0, teamE));

        // Single entity selection from holder bucket respects requiresAlive
        Entity singleAlive = SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[scores={s=5},limit=1]"));
        assertNotNull(singleAlive);
        assertTrue(singleAlive.isAlive());
        assertNotSame(pOther, singleAlive);
    }

    // =========================================================================
    // 9. D-P1-1 & D-P1-2: Multi-bucket type=#tag order & nearest/furthest ties
    // =========================================================================

    @SuppressWarnings("unchecked")
    private static void bindTagTemporarily(
            Holder.Reference<EntityType<?>> h1,
            Holder.Reference<EntityType<?>> h2,
            TagKey<EntityType<?>> tag,
            Runnable body
    ) throws Exception {
        Method bindTags = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
        bindTags.setAccessible(true);
        List<TagKey<EntityType<?>>> prev1 = h1.tags().toList();
        List<TagKey<EntityType<?>>> prev2 = h2.tags().toList();
        List<TagKey<EntityType<?>>> next1 = new ArrayList<>(prev1);
        next1.add(tag);
        List<TagKey<EntityType<?>>> next2 = new ArrayList<>(prev2);
        next2.add(tag);
        bindTags.invoke(h1, next1);
        bindTags.invoke(h2, next2);
        try {
            body.run();
        } finally {
            bindTags.invoke(h1, prev1);
            bindTags.invoke(h2, prev2);
        }
    }

    @Test
    void dP11_and_dP12_multiBucketTypeTagOrderAndNearestFurthestTieBreaking() throws Exception {
        StubServer srv = newServer();
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        StubLevel lvl = newLevel(srv);

        Objective scoreObj = sb.addObjective("tie", ObjectiveCriteria.DUMMY,
                Component.literal("tie"), ObjectiveCriteria.RenderType.INTEGER, false, null);

        // Interleave MARKER and ZOMBIE entities in exact trackingOrder: m1(0), z1(1), m2(2), z2(3), m3(4)
        // Put ALL of them at the exact same position (0, 64, 0) so distance == 0.0 for tie-breaking!
        StubMarker m1 = makeMarker(lvl, markerType(), new UUID(10L, 1L), 0, 64, 0, "t", "skip_first");
        StubMarker z1 = makeMarker(lvl, zombieType(), new UUID(10L, 2L), 0, 64, 0, "t", "pick");
        StubMarker m2 = makeMarker(lvl, markerType(), new UUID(10L, 3L), 0, 64, 0, "t", "pick");
        StubMarker z2 = makeMarker(lvl, zombieType(), new UUID(10L, 4L), 0, 64, 0, "t", "pick");
        StubMarker m3 = makeMarker(lvl, markerType(), new UUID(10L, 5L), 0, 64, 0, "t", "pick");

        for (Entity e : List.of(m1, z1, m2, z2, m3)) {
            trackEntity(lvl, e);
        }
        // Register in REVERSE order in HolderBucketIndex so unordered iteration sees m3 first!
        for (Entity e : List.of(m3, z2, m2, z1, m1)) {
            sb.registerScore(e.getStringUUID(), scoreObj, 1);
        }

        TagKey<EntityType<?>> mixedTag = TagKey.create(Registries.ENTITY_TYPE, Identifier.fromNamespaceAndPath("pre050", "mixed"));
        EntityType<?>[] mixedMembers = new EntityType<?>[]{markerType(), zombieType()};

        bindTagTemporarily(markerType().builtInRegistryHolder(), zombieType().builtInRegistryHolder(), mixedTag, () -> {
            // D-P1-1 collect: k-way merge MUST return exact tracking order [m1, z1, m2, z2, m3]!
            SelectorRuntimeOps.CompiledSelector csArbAll = SelectorRuntimeOps.compileSelector(
                    lvl, SelectorPlan.parse("@e[type=#pre050:mixed,sort=arbitrary]"));
            setField(csArbAll, SelectorRuntimeOps.CompiledSelector.class, "primaryTypeTagMembers", mixedMembers);
            List<Entity> merged = SelectorRuntimeOps.selectEntitiesCompiled(lvl, null, 0, 64, 0, csArbAll, true);
            assertEquals(List.of(m1, z1, m2, z2, m3), merged,
                    "D-P1-1: Multi-bucket type=#tag collect MUST preserve exact trackingOrder via k-way merge!");

            // D-P1-1 single: with tag=pick (excludes m1), min trackingOrder across [MARKER, ZOMBIE] is z1 (NOT m2!)
            SelectorRuntimeOps.CompiledSelector csArbSingle = SelectorRuntimeOps.compileSelector(
                    lvl, SelectorPlan.parse("@e[type=#pre050:mixed,tag=pick,sort=arbitrary,limit=1]"));
            setField(csArbSingle, SelectorRuntimeOps.CompiledSelector.class, "primaryTypeTagMembers", mixedMembers);
            Entity singleTagPick = SelectorRuntimeOps.selectSingleEntityCompiled(lvl, null, 0, 64, 0, csArbSingle);
            assertSame(z1, singleTagPick,
                    "D-P1-1: Multi-bucket type=#tag limit=1 MUST pick min trackingOrder (z1), not first bucket's m2!");

            // D-P1-2: Multi-bucket type=#tag with sort=nearest at d == 0.0
            SelectorRuntimeOps.CompiledSelector csNearTag = SelectorRuntimeOps.compileSelector(
                    lvl, SelectorPlan.parse("@e[type=#pre050:mixed,tag=pick,sort=nearest,limit=1]"));
            setField(csNearTag, SelectorRuntimeOps.CompiledSelector.class, "primaryTypeTagMembers", mixedMembers);
            assertSame(z1, SelectorRuntimeOps.selectSingleEntityCompiled(lvl, null, 0, 64, 0, csNearTag),
                    "D-P1-2: Multi-bucket type=#tag sort=nearest limit=1 at d==0 must pick z1");
        });

        // D-P1-2: sort=nearest / furthest at d == 0.0 from TagBucket, HolderBucketIndex, and excludedTypes
        assertSame(m1, SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[tag=t,sort=nearest,limit=1]")),
                "D-P1-2: TagBucket sort=nearest limit=1 at d==0 must pick earliest trackingOrder");
        assertEquals(List.of(m1, z1), SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[tag=t,sort=nearest,limit=2]"), true),
                "D-P1-2: TagBucket sort=nearest limit=2 must break ties by trackingOrder");

        assertSame(m1, SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[scores={tie=1},sort=nearest,limit=1]")),
                "D-P1-2: Unordered HolderBucketIndex sort=nearest limit=1 at d==0 MUST NOT early-return non-earliest entity!");
        assertEquals(List.of(m1, z1, m2), SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[scores={tie=1},sort=nearest,limit=3]"), true),
                "D-P1-2: Unordered HolderBucketIndex sort=nearest limit=3 must break ties by trackingOrder");
        assertSame(m1, SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[scores={tie=1},sort=furthest,limit=1]")),
                "D-P1-2: Unordered HolderBucketIndex sort=furthest limit=1 must break ties by trackingOrder");

        // Multi-bucket excludedTypes (@e[type=!cow,sort=nearest,limit=1/3])
        assertSame(m1, SelectorRuntimeOps.selectSingleEntity(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[type=!cow,sort=nearest,limit=1]")));
        assertEquals(List.of(m1, z1, m2), SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, SelectorPlan.parse("@e[type=!cow,sort=nearest,limit=3]"), true));
    }

    // =========================================================================
    // 10. P2-1, P2-4, P3: hasHolderReverseFilter, cached objectives, level=..5,
    //     and getEntityTeamFast custom-name bypass
    // =========================================================================

    @Test
    void p21_p24_p3_selectorFilterFlagsCachedObjectivesNegativeLevelAndCustomTeamBypass() {
        StubServer srv = newServer();
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        StubLevel lvl = newLevel(srv);

        // P2-1: hasHolderReverseFilter
        assertFalse(SelectorRuntimeOps.compileSelector(lvl, SelectorPlan.parse("@e[tag=foo]")).hasHolderReverseFilter);
        assertTrue(SelectorRuntimeOps.compileSelector(lvl, SelectorPlan.parse("@e[scores={a=1}]")).hasHolderReverseFilter);
        assertTrue(SelectorRuntimeOps.compileSelector(lvl, SelectorPlan.parse("@e[team=red]")).hasHolderReverseFilter);

        // P2-4: Cached Objective[] keyed by (board, objGen) + resolveEntityPlayerScoresDrained
        Objective obj = sb.addObjective("hp", ObjectiveCriteria.DUMMY,
                Component.literal("hp"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        SelectorRuntimeOps.CompiledSelector csScore = SelectorRuntimeOps.compileSelector(lvl, SelectorPlan.parse("@e[scores={hp=1..10}]"));
        StubMarker m = makeMarker(lvl, markerType(), new UUID(99L, 1L), 0, 64, 0);
        trackEntity(lvl, m);
        sb.registerScore(m.getStringUUID(), obj, 5);

        assertEquals(List.of(m), SelectorRuntimeOps.selectEntitiesCompiled(lvl, null, 0, 64, 0, csScore, true));
        Object cachedFirst = csScore.cachedScoreObjectives;
        assertNotNull(cachedFirst, "P2-4: CompiledSelector must populate cachedScoreObjectives");
        assertEquals(List.of(m), SelectorRuntimeOps.selectEntitiesCompiled(lvl, null, 0, 64, 0, csScore, true));
        assertSame(cachedFirst, csScore.cachedScoreObjectives, "P2-4: Same (sb, objGen) must reuse cachedScoreObjectives");

        sb.objGen++;
        assertEquals(List.of(m), SelectorRuntimeOps.selectEntitiesCompiled(lvl, null, 0, 64, 0, csScore, true));
        assertNotSame(cachedFirst, csScore.cachedScoreObjectives, "P2-4: Bumping objGen must refresh cachedScoreObjectives");

        TrackablePlayerScores drainedTps = ScoreRuntimeOps.resolveEntityPlayerScoresDrained(sb, m);
        assertNotNull(drainedTps);
        assertEquals(5, drainedTps.mcfjit$getScores().get(obj).value());

        // P3: level=..5 allows negative XP level players; level=-1..5 is rejected
        StubPlayer negXp = makePlayer(lvl, new UUID(99L, 2L), "NegXp", 0, 64, 0, true, -3);
        StubPlayer highXp = makePlayer(lvl, new UUID(99L, 3L), "HighXp", 0, 64, 0, true, 6);
        trackEntity(lvl, negXp);
        trackEntity(lvl, highXp);
        List<Entity> le5 = SelectorRuntimeOps.selectEntities(lvl, null, 0, 64, 0, SelectorPlan.parse("@a[level=..5]"), true);
        assertEquals(List.of(negXp), le5, "P3: @a[level=..5] must match players with negative XP levels");
        SelectorRuntimeOps.CompiledSelector csNegMin = SelectorRuntimeOps.compileSelector(lvl, SelectorPlan.parse("@a[level=-1..5]"));
        assertFalse(csNegMin.fastPath, "P3: Explicit negative min level=-1..5 must NOT take fastPath");

        // P3: getEntityTeamFast bypasses UUID-keyed cache for custom getScoreboardName() entities
        PlayerTeam blueTeam = sb.addPlayerTeam("blue");
        CustomNameMarker customEnt = makeCustomNameMarker(lvl, markerType(), new UUID(99L, 4L), "BossName", 0, 64, 0);
        sb.registerTeam(blueTeam, "BossName");
        assertSame(blueTeam, SelectorRuntimeOps.getEntityTeamFast(lvl, sb, customEnt),
                "P3: getEntityTeamFast must resolve team via custom getScoreboardName()");
    }

    // =========================================================================
    // 11. D-P1-3, B-P2-3, D-P2-5: scoreOpDyn SWAP RO, drainStateFrames, selectedScore
    // =========================================================================

    @Test
    void dP13_bP23_dP25_scoreOpDynSwapReadOnlyDrainDepth1AndSelectedScore() {
        StubServer srv = newServer();
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        StubLevel lvl = newLevel(srv);

        Objective rwObj = sb.addObjective("rw", ObjectiveCriteria.DUMMY,
                Component.literal("rw"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        Objective roObj = sb.addObjective("ro", ObjectiveCriteria.HEALTH,
                Component.literal("ro"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        assertTrue(roObj.getCriteria().isReadOnly());

        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#x"), rwObj).set(10);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("#y"), roObj, true).set(99);

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);

        // D-P1-3: SWAP with read-only srcObj MUST fail cleanly without mutating either objective
        ScoreRuntimeOps.scoreOpDyn(st, lvl, null, 0, 64, 0,
                com.mcfjit.ir.model.ScoreHolder.parse("#x"), rwObj,
                ScoreArithKind.SWAP.ordinal(),
                com.mcfjit.ir.model.ScoreHolder.parse("#y"), roObj);
        assertFalse(st.lastSuccess);
        assertEquals(10, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#x"), rwObj).value());
        assertEquals(99, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#y"), roObj).value());

        // B-P2-3: drainPendingSpillsForState single-frame (savedDepth == 1) fast path + clean multi-frame
        PromotedSlot ps = new PromotedSlot(0, new ScoreSlot(com.mcfjit.ir.model.ScoreHolder.parse("#spilled"), "rw", true), "#spilled", "rw");
        ShadowSpillMeta meta = ShadowSpillMeta.create(List.of(ps), 1L, 0L);
        st.spillDepth = 1;
        st.spillLevel = lvl;
        st.spillLevels[0] = lvl;
        st.spillSlotsMeta[0] = meta;
        st.spillBases[0] = 0;
        st.spillCounts[0] = 1;
        st.spillVals[0] = 4321;
        st.spillDirtyMasks[0] = 1L;
        st.spillPresentMasks[0] = 1L;
        sb.mcfjit$setActiveSpillState(st);

        ScoreRuntimeOps.drainPendingSpillsForState(st);
        assertEquals(0L, st.spillDirtyMasks[0]);
        assertEquals(4321, sb.getPlayerScoreInfo(ScoreHolder.forNameOnly("#spilled"), rwObj).value(),
                "B-P2-3: Single-frame shadow spill drain must flush dirty slot to scoreboard!");

        // Clean nested frames (dirty == 0L) must drain cleanly without error
        st.spillDepth = 2;
        st.spillLevels[0] = lvl;
        st.spillLevels[1] = lvl;
        st.spillSlotsMeta[0] = meta;
        st.spillSlotsMeta[1] = meta;
        st.spillDirtyMasks[0] = 0L;
        st.spillDirtyMasks[1] = 0L;
        ScoreRuntimeOps.drainPendingSpillsForState(st);
        assertEquals(0L, st.spillDirtyMasks[0]);
        assertEquals(0L, st.spillDirtyMasks[1]);
        st.spillDepth = 0;

        // D-P2-5: hasSelectedScore & getSelectedScore with snapshot=false
        StubMarker m = makeMarker(lvl, markerType(), new UUID(77L, 1L), 0, 64, 0, "scored");
        trackEntity(lvl, m);
        sb.registerScore(m.getStringUUID(), rwObj, 321);
        SelectorPlan sel = SelectorPlan.parse("@e[tag=scored,limit=1]");
        assertTrue(ScoreRuntimeOps.hasSelectedScore(lvl, null, 0, 64, 0, sel, "rw"));
        assertEquals(321, ScoreRuntimeOps.getSelectedScore(lvl, null, 0, 64, 0, sel, "rw"));
    }

    // =========================================================================
    // 12. P1-A1, P1-A2, P1-A3, P2-3: Packrat bindings & Mc26ArgUnpacker
    // =========================================================================

    private static Object parseWithBinding(
            ArgumentGrammarRegistry registry,
            Mc26ArgUnpacker unpacker,
            ArgumentType<?> argType,
            String text
    ) {
        Dictionary<CommandTrackedInput<Object>> dict = new Dictionary<>();
        NamedRule<CommandTrackedInput<Object>, Object> rule = registry.resolve(dict, argType, unpacker);
        assertNotNull(rule, "Registry must produce rule for " + argType);
        CommandTrackedInput<Object> input = new CommandTrackedInput<>(text, null);
        IncrementalParseState<CommandTrackedInput<Object>> ps = new IncrementalParseState<>(input);
        Object parsed = ps.parseTopRule(rule);
        if (input.canRead()) return null;
        return parsed;
    }

    @Test
    void p1A1_p1A2_p1A3_p23_packratBindingsAndMc26ArgUnpacker() {
        ArgumentGrammarRegistry reg = McPackratArgumentBindings.createRegistry();
        Mc26ArgUnpacker unpacker = Mc26ArgUnpacker.DEFAULT;

        // P1-A1: Relative decimals allowed for BlockPosArgument and ColumnPosArgument; absolute decimals rejected
        assertNotNull(parseWithBinding(reg, unpacker, BlockPosArgument.blockPos(), "~0.5 ~1.25 ~-0.5"),
                "P1-A1: BlockPosArgument must allow relative decimals (~0.5)");
        assertNull(parseWithBinding(reg, unpacker, BlockPosArgument.blockPos(), "1.5 64 0"),
                "P1-A1: BlockPosArgument must reject absolute decimals");
        assertNotNull(parseWithBinding(reg, unpacker, ColumnPosArgument.columnPos(), "~0.5 ~-0.25"),
                "P1-A1: ColumnPosArgument must allow relative decimals (~0.5)");
        assertNull(parseWithBinding(reg, unpacker, ColumnPosArgument.columnPos(), "1.5 2"),
                "P1-A1: ColumnPosArgument must reject absolute decimals");

        // P1-A2: Empty namespace (:path -> minecraft:path) and empty path (ns: -> ns:) without NPE!
        assertEquals(Identifier.fromNamespaceAndPath("minecraft", "foo"),
                parseWithBinding(reg, unpacker, IdentifierArgument.id(), ":foo"));
        assertEquals(Identifier.fromNamespaceAndPath("ns", ""),
                parseWithBinding(reg, unpacker, IdentifierArgument.id(), "ns:"));

        Object dimDefaultNs = parseWithBinding(reg, unpacker, DimensionArgument.dimension(), ":overworld");
        Object dimEmptyPath = parseWithBinding(reg, unpacker, DimensionArgument.dimension(), "ns:");
        //? if >=26.4 {
        assertEquals(ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("minecraft", "overworld")), dimDefaultNs);
        assertEquals(ResourceKey.create(Registries.DIMENSION, Identifier.fromNamespaceAndPath("ns", "")), dimEmptyPath);
        //? } else {
        //assertEquals(Identifier.fromNamespaceAndPath("minecraft", "overworld"), dimDefaultNs);
        //assertEquals(Identifier.fromNamespaceAndPath("ns", ""), dimEmptyPath);
        //? }

        assertNotNull(parseWithBinding(reg, unpacker, FunctionArgument.functions(), ":tick"),
                "P1-A2: FunctionArgument must parse :tick as minecraft:tick");
        assertNotNull(parseWithBinding(reg, unpacker, FunctionArgument.functions(), "ns:"),
                "P1-A2: FunctionArgument must parse ns: without NPE");

        // P1-A3: isValidMacroNbtTag rejects empty keys and nesting depth > 512
        CompoundTag good = new CompoundTag();
        good.putInt("a", 1);
        assertTrue(unpacker.isValidMacroNbtTag(good));

        CompoundTag emptyKey = new CompoundTag();
        emptyKey.putInt("", 1);
        assertFalse(unpacker.isValidMacroNbtTag(emptyKey), "P1-A3: Empty compound key must be rejected");

        CompoundTag nestedEmpty = new CompoundTag();
        ListTag nestedList = new ListTag();
        nestedList.add(emptyKey);
        nestedEmpty.put("arr", nestedList);
        assertFalse(unpacker.isValidMacroNbtTag(nestedEmpty), "P1-A3: Nested empty key inside ListTag must be rejected");

        CompoundTag deep = new CompoundTag();
        CompoundTag cur = deep;
        for (int i = 0; i < 520; i++) {
            CompoundTag next = new CompoundTag();
            cur.put("n", next);
            cur = next;
        }
        assertFalse(unpacker.isValidMacroNbtTag(deep), "P1-A3: Nesting depth > 512 must be rejected");

        // P1-A3: isMutableArgValue
        assertTrue(unpacker.isMutableArgValue(good));
        assertTrue(unpacker.isMutableArgValue(new NbtValue.NbtCompound(Map.of("k", new NbtValue.NbtInt(1)))));
        assertTrue(unpacker.isMutableArgValue(EnumSet.of(Direction.Axis.X)));
        assertTrue(unpacker.isMutableArgValue(new ArrayList<>()));
        assertFalse(unpacker.isMutableArgValue("immutable"));
        assertFalse(unpacker.isMutableArgValue(Identifier.fromNamespaceAndPath("minecraft", "stone")));
        assertFalse(unpacker.isMutableArgValue(new NbtValue.NbtInt(42)));

        // P1-A3: mcTagToIrNbt supports ByteArrayTag and LongArrayTag
        NbtValue baIr = NbtRuntimeOps.mcTagToIrNbt(new ByteArrayTag(new byte[]{1, -2, 127}));
        assertNotNull(baIr, "P1-A3: mcTagToIrNbt must convert ByteArrayTag");
        NbtValue.NbtList baList = assertInstanceOf(NbtValue.NbtList.class, baIr);
        assertEquals(3, baList.elements().size());
        assertEquals((byte) -2, ((NbtValue.NbtByte) baList.elements().get(1)).value());

        NbtValue laIr = NbtRuntimeOps.mcTagToIrNbt(new LongArrayTag(new long[]{10L, -20L, Long.MAX_VALUE}));
        assertNotNull(laIr, "P1-A3: mcTagToIrNbt must convert LongArrayTag");
        NbtValue.NbtList laList = assertInstanceOf(NbtValue.NbtList.class, laIr);
        assertEquals(3, laList.elements().size());
        assertEquals(Long.MAX_VALUE, ((NbtValue.NbtLong) laList.elements().get(2)).value());

        // P2-3: Cached requiresCenterCorrect & isPlayersOnlyEntityArgumentType
        ArgumentType<?> vec3Centered = Vec3Argument.vec3(true);
        ArgumentType<?> vec3Raw = Vec3Argument.vec3(false);
        assertTrue(unpacker.requiresCenterCorrect(vec3Centered));
        assertTrue(unpacker.requiresCenterCorrect(vec3Centered));
        assertFalse(unpacker.requiresCenterCorrect(vec3Raw));
        assertFalse(unpacker.requiresCenterCorrect(vec3Raw));

        ArgumentType<?> playersArg = EntityArgument.players();
        ArgumentType<?> entitiesArg = EntityArgument.entities();
        assertTrue(unpacker.isPlayersOnlyEntityArgumentType(playersArg));
        assertTrue(unpacker.isPlayersOnlyEntityArgumentType(playersArg));
        assertFalse(unpacker.isPlayersOnlyEntityArgumentType(entitiesArg));
        assertFalse(unpacker.isPlayersOnlyEntityArgumentType(entitiesArg));
    }

    // =========================================================================
    // 13. P1-C1 & P2-1: DIRECT_LEAF_SAFE_ROOTS & WorldCoordinates fast path
    // =========================================================================

    @Test
    void p1C1_p21_directLeafSafeRootsAndWorldCoordsFastPath() throws Exception {
        // P1-C1
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("gamemode creative @s"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("defaultgamemode survival"));
        assertFalse(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("spectate @p @s"));
        assertTrue(CommandDispatchRuntimeOps.isDirectLeafSafeRoot("scoreboard players add #a obj 1"));

        // P2-1
        StubServer srv = newServer();
        StubLevel lvl = newLevel(srv);
        StubMarker exec = makeMarker(lvl, markerType(), new UUID(55L, 1L), 10, 64, 20);
        JitExecState st = new JitExecState();

        Coordinates absPos = Vec3Argument.vec3().parse(new StringReader("5 70 -3"));
        Coordinates relPos = Vec3Argument.vec3().parse(new StringReader("~2 ~-4 ~6"));
        Coordinates locPos = Vec3Argument.vec3().parse(new StringReader("^ ^ ^3"));
        Coordinates relRot = RotationArgument.rotation().parse(new StringReader("~30 ~-10"));

        Object p1 = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 1, 2, 3, 0f, 0f, 0, absPos);
        assertEquals(5.5, CommandDispatchRuntimeOps.vec3X(p1), 1e-6);
        assertEquals(70.0, CommandDispatchRuntimeOps.vec3Y(p1), 1e-6);
        assertEquals(-2.5, CommandDispatchRuntimeOps.vec3Z(p1), 1e-6);
        assertNull(st.mutableCssView, "P2-1: Absolute WorldCoordinates must NOT allocate MutableCssView");

        Object p2 = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 1, 2, 3, 0f, 0f, 0, relPos);
        assertEquals(3.0, CommandDispatchRuntimeOps.vec3X(p2), 1e-6);
        assertEquals(-2.0, CommandDispatchRuntimeOps.vec3Y(p2), 1e-6);
        assertEquals(9.0, CommandDispatchRuntimeOps.vec3Z(p2), 1e-6);
        assertNull(st.mutableCssView, "P2-1: Relative WorldCoordinates must NOT allocate MutableCssView");

        Object r1 = CommandDispatchRuntimeOps.evalParsedRot(st, lvl, 40f, 25f, relRot);
        assertEquals(70f, CommandDispatchRuntimeOps.rotYaw(r1), 1e-5f);
        assertEquals(15f, CommandDispatchRuntimeOps.rotPitch(r1), 1e-5f);
        assertNull(st.mutableCssView, "P2-1: WorldCoordinates rotation must NOT allocate MutableCssView");

        // LocalCoordinates allocates MutableCssView once and keeps it warm (no per-call scrub)
        Object p3 = CommandDispatchRuntimeOps.evalParsedPos(st, lvl, exec, 10, 64, 20, 0f, 0f, 0, locPos);
        assertEquals(23.0, CommandDispatchRuntimeOps.vec3Z(p3), 1e-6);
        MutableCssView warmView = assertInstanceOf(MutableCssView.class, st.mutableCssView);
        assertSame(lvl, warmView.getLevel(), "P2-1: LocalCoordinates keeps MutableCssView warm until JitExecState.scrub()");
        st.scrub();
        assertNull(warmView.getLevel());
    }

    // =========================================================================
    // 14. P1-E1, P1-C2, P1-C3, P1-E2, P3-1: NbtRuntimeOps fixes
    // =========================================================================

    @Test
    void p1E1_p1C2_p1C3_p1E2_p31_nbtRuntimeOpsFixes() throws Exception {
        InMemoryStorage storage = alloc(InMemoryStorage.class);
        storage.map = new HashMap<>();
        StubServer srv = newServer();
        setField(srv, MinecraftServer.class, "commandStorage", storage);
        TrackableStubScoreboard sb = new TrackableStubScoreboard(srv);
        srv.sb = sb;
        StubLevel lvl = newLevel(srv);

        // P1-E1: saveEntityForCompiledPath MUST NOT strip unrelated keys for root-only {OnGround:1b}!
        StubMarker realMarker = makeMarker(lvl, markerType(), new UUID(66L, 1L), 1, 64, 2, "keep_me");
        realMarker.setOnGround(true);
        CompoundTag rootFiltered = NbtRuntimeOps.saveEntityForCompiledPath(realMarker, CompiledPath.parse("{OnGround:1b}"));
        assertTrue(rootFiltered.contains("Pos"), "P1-E1: Root-only {OnGround:1b} MUST preserve full entity NBT keys!");
        assertTrue(rootFiltered.contains("Tags"), "P1-E1: Root-only {OnGround:1b} MUST preserve Tags!");
        assertTrue(rootFiltered.contains("OnGround"));

        // FilteredCompound + FieldKey ({OnGround:1b}.Tags) CAN filter to {OnGround, Tags}
        CompoundTag fieldFiltered = NbtRuntimeOps.saveEntityForCompiledPath(realMarker, CompiledPath.parse("{OnGround:1b}.Tags"));
        assertTrue(fieldFiltered.contains("OnGround"));
        assertTrue(fieldFiltered.contains("Tags"));

        // P1-C2 & P1-C3: Storage no-path get -> (true, 1); explicit scale=1.0 on String fails; Double.NaN succeeds!
        ResourceId sid = ResourceId.parse("pre050:nbt");
        CompoundTag storeTag = new CompoundTag();
        storeTag.putString("text", "hello");
        storeTag.putInt("num", 42);
        storage.set(BlockRuntimeOps.toIdentifier(sid), storeTag);

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);

        NbtRuntimeOps.storageAccess(st, lvl, null, 0, 0, 0, sid, CompiledPath.ROOT,
                StorageOpKind.GET.ordinal(), null, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult, "P1-C2: No-path data get storage MUST return (true, 1)");

        NbtRuntimeOps.storageAccess(st, lvl, null, 0, 0, 0, sid, CompiledPath.parse("text"),
                StorageOpKind.GET.ordinal(), null, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult, "P1-C3: Unscaled (NaN) data get on StringTag returns string length");

        NbtRuntimeOps.storageAccess(st, lvl, null, 0, 0, 0, sid, CompiledPath.parse("text"),
                StorageOpKind.GET.ordinal(), null, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "P1-C3: Explicit scale=1.0 on non-numeric StringTag MUST fail like Vanilla!");
        assertEquals(0, st.lastResult);

        // Entity no-path & explicit scale=1.0 on non-numeric Tags
        NbtRuntimeOps.entityDataGetPath(st, lvl, realMarker, 0, 64, 0, new EntityRef.Self(),
                CompiledPath.ROOT, false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult, "P1-C2: No-path data get entity MUST return (true, 1)");

        NbtRuntimeOps.entityDataGetPath(st, lvl, realMarker, 0, 64, 0, new EntityRef.Self(),
                CompiledPath.parse("Tags"), true, 1.0, null, List.of());
        assertFalse(st.lastSuccess, "P1-C3: Explicit scale=1.0 on entity ListTag MUST fail!");

        // Block no-path & explicit scale=1.0 on non-numeric StringTag
        BlockPos bePos = new BlockPos(3, 64, 3);
        StubBlockEntity sbe = new StubBlockEntity(bePos);
        lvl.blockEntities.put(bePos, sbe);

        NbtRuntimeOps.blockDataGet(st, lvl, 3, 64, 3, CompiledPath.ROOT, false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult, "P1-C2: No-path data get block MUST return (true, 1)");

        NbtRuntimeOps.blockDataGet(st, lvl, 3, 64, 3, CompiledPath.parse("text"), false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals(5, st.lastResult);

        NbtRuntimeOps.blockDataGet(st, lvl, 3, 64, 3, CompiledPath.parse("text"), true, 1.0);
        assertFalse(st.lastSuccess, "P1-C3: Explicit scale=1.0 on block StringTag MUST fail!");

        // P1-E2: evalExpr null-safety, wildcard rejection, missing MacroArg -> null
        assertEquals(0, NbtRuntimeOps.evalExpr(null, lvl, null, 0, 64, 0, null, List.of()));
        assertNull(NbtRuntimeOps.evalExpr(new Expr.MacroArg("missing", ValueType.STRING), lvl, null, 0, 64, 0,
                new Object[]{"val"}, List.of("other")),
                "P1-E2: Missing MacroArg must return null, not 0");

        // Named("*") wildcard score in evalExpr must NOT take literal getNamedScore("*") (which would return 0);
        // it must fall through to resolveScoreHolders and resolve "real_holder"'s score (123)!
        Objective wObj = sb.addObjective("wobj", ObjectiveCriteria.DUMMY,
                Component.literal("wobj"), ObjectiveCriteria.RenderType.INTEGER, false, null);
        sb.getOrCreatePlayerScore(ScoreHolder.forNameOnly("real_holder"), wObj).set(123);
        Expr.Load wildcardScoreLoad = new Expr.Load(
                new StateLoc.Score(new ScoreSlot(new com.mcfjit.ir.model.ScoreHolder.Named("*"), "wobj", true)),
                ValueType.INT);
        Object evalWildcard = NbtRuntimeOps.evalExpr(wildcardScoreLoad, lvl, null, 0, 64, 0, null, List.of());
        assertEquals(123, evalWildcard,
                "P1-E2: ScoreHolder.Named('*') must fall through to resolveScoreHolders instead of getNamedScore(\"*\")!");

        // P1-E2: Entity NBT fast read parity (interpolation_duration, view_range, UUID[i], NOT start_interpolation)
        StubItemDisplay disp = alloc(StubItemDisplay.class);
        UUID dispUuid = new UUID(0x1122334455667788L, 0x99AABBCCDDEEFF00L);
        initEntityFields(disp, lvl, markerType(), dispUuid, 0, 64, 0);
        disp.interpDuration = 12;
        disp.viewRange = 2.5f;

        assertEquals(IntTag.valueOf(12), NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, CompiledPath.parse("interpolation_duration")));
        assertEquals(FloatTag.valueOf(2.5f), NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, CompiledPath.parse("view_range")));
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, CompiledPath.parse("start_interpolation")),
                "P1-E2: start_interpolation must NOT be fast-read (not serialized in MC entity NBT)");
        int[] uuidInts = UUIDUtil.uuidToIntArray(dispUuid);
        assertEquals(IntTag.valueOf(uuidInts[0]), NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, CompiledPath.parse("UUID[0]")));
        assertEquals(IntTag.valueOf(uuidInts[3]), NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, CompiledPath.parse("UUID[-1]")));
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(disp, CompiledPath.parse("UUID[2]")));
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(disp, CompiledPath.parse("UUID[4]")));
        assertEquals(new CompoundTag(), NbtRuntimeOps.saveEntityForDataExists(realMarker, CompiledPath.parse("{}")));

        // P3-1: Patch-exact CUSTOM_DATA fast path (prototype-only vs patch-set vs patch-removed!)
        CompoundTag protoTag = new CompoundTag();
        protoTag.putInt("k", 111);
        net.minecraft.core.component.DataComponentMap protoWithCd = net.minecraft.core.component.DataComponentMap.builder()
                .set(DataComponents.CUSTOM_DATA, CustomData.of(protoTag))
                .build();
        Constructor<ItemStack> stackCtor = ItemStack.class.getDeclaredConstructor(
                Holder.class, int.class, net.minecraft.core.component.PatchedDataComponentMap.class);
        stackCtor.setAccessible(true);

        // 1. Prototype-only CUSTOM_DATA (NOT in patch) -> MUST return FALSE / null (patch-exact!)
        ItemStack protoOnlyStack = stackCtor.newInstance(
                Holder.direct(Items.DIAMOND), 1,
                net.minecraft.core.component.PatchedDataComponentMap.fromPatch(protoWithCd, DataComponentPatch.EMPTY));
        disp.displayStack = protoOnlyStack;
        CompiledPath cdPath = CompiledPath.parse("item.components.\"minecraft:custom_data\".k");
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(disp, cdPath),
                "P3-1: Prototype-only CUSTOM_DATA not in patch MUST NOT match patch-exact fast path!");
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, cdPath));

        // 2. Patch-set CUSTOM_DATA -> MUST return TRUE / 777
        CompoundTag customTag = new CompoundTag();
        customTag.putInt("k", 777);
        ItemStack patchedStack = stackCtor.newInstance(
                Holder.direct(Items.DIAMOND), 1,
                net.minecraft.core.component.PatchedDataComponentMap.fromPatch(
                        net.minecraft.core.component.DataComponentMap.EMPTY,
                        DataComponentPatch.builder().set(DataComponents.CUSTOM_DATA, CustomData.of(customTag)).build()));
        disp.displayStack = patchedStack;
        assertEquals(Boolean.TRUE, NbtRuntimeOps.tryFastEntityDataExists(disp, cdPath));
        assertEquals(IntTag.valueOf(777), NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, cdPath));

        // 3. Patch-removed CUSTOM_DATA (over prototype) -> MUST return FALSE / null
        ItemStack removedStack = stackCtor.newInstance(
                Holder.direct(Items.DIAMOND), 1,
                net.minecraft.core.component.PatchedDataComponentMap.fromPatch(
                        protoWithCd,
                        DataComponentPatch.builder().remove(DataComponents.CUSTOM_DATA).build()));
        disp.displayStack = removedStack;
        assertEquals(Boolean.FALSE, NbtRuntimeOps.tryFastEntityDataExists(disp, cdPath));
        assertNull(NbtRuntimeOps.tryFastReadEntityNbtPath(lvl, disp, cdPath));
    }

    // =========================================================================
    // 15. P1-C4 & P3-3: CUSTOM_MERGE CSS invalidation, LivingEntity teleport,
    //     setOldPosAndRot on non-LivingEntity, rotateEntity simplification
    // =========================================================================

    @Test
    void p1C4_p33_customMergeCssInvalidationLivingTeleportAndRotateEntity() throws Exception {
        StubServer srv = newServer();
        StubLevel lvl = newLevel(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        // P1-C4: CUSTOM_MERGE invalidates active JitExecState.cachedCss and MutableCssView cached names
        StubMarker realMarker = makeMarker(lvl, markerType(), new UUID(87L, 1L), 0, 64, 0);
        JitExecState activeState = new JitExecState();
        CommandSourceStack baseCss = makeCss(srv, lvl);
        activeState.cachedCss = baseCss;
        MutableCssView mcv = new MutableCssView();
        mcv.update(baseCss, lvl, realMarker, 0, 64, 0, 0f, 0f, 0, null);
        mcv.getTextName(); // populate cachedTextName
        activeState.mutableCssView = mcv;

        @SuppressWarnings("unchecked")
        ThreadLocal<ArrayDeque<Object>> activeStackTl =
                (ThreadLocal<ArrayDeque<Object>>) getField(mgr, ServerJitManager.class, "activeStack");
        Class<?> activeFrameCls = Arrays.stream(ServerJitManager.class.getDeclaredClasses())
                .filter(c -> c.getSimpleName().equals("ActiveFrame"))
                .findFirst().orElseThrow();
        Constructor<?> afCtor = activeFrameCls.getDeclaredConstructors()[0];
        afCtor.setAccessible(true);
        Object frame = afCtor.newInstance(activeState, null, null);
        activeStackTl.get().push(frame);
        try {
            CompoundTag mergeTag = new CompoundTag();
            mergeTag.putString("CustomName", "\"Renamed\"");
            boolean changed = EntityRuntimeOps.writeEntityLocalFieldObj(
                    lvl, realMarker, EntityFieldId.CUSTOM_MERGE.ordinal(), mergeTag);
            assertTrue(changed);
            assertNull(activeState.cachedCss, "P1-C4: CUSTOM_MERGE must invalidate active JitExecState.cachedCss!");
            assertNull(getField(mcv, MutableCssView.class, "cachedTextName"),
                    "P1-C4: CUSTOM_MERGE must invalidate MutableCssView cachedTextName!");
        } finally {
            activeStackTl.get().pop();
        }

        // P1-C4: LivingEntity routes through teleport(TeleportTransition) across all 3 teleport methods;
        // non-LivingEntity same-dimension fast path calls setOldPosAndRot() (updating xo/yo/zo)!
        JitExecState st = new JitExecState();
        StubLivingMob mob = alloc(StubLivingMob.class);
        initEntityFields(mob, lvl, zombieType(), new UUID(88L, 1L), 0, 64, 0);
        StubMarker dst = makeMarker(lvl, markerType(), new UUID(88L, 2L), 20, 70, -10);
        StubMarker nonLiving = makeMarker(lvl, markerType(), new UUID(88L, 3L), 0, 64, 0);

        EntityRuntimeOps.teleportEntity(st, lvl, mob, 0, 64, 0, new EntityRef.Self(),
                5, 65, 5, 45f, 30f, true, null, List.of());
        assertTrue(st.lastSuccess);
        assertTrue(mob.teleportViaTransitionCalled, "P1-C4: teleportEntity must route LivingEntity via teleport(TeleportTransition)");

        mob.teleportViaTransitionCalled = false;
        lvl.entities.add(dst);
        EntityRuntimeOps.teleportEntityToEntity(st, lvl, mob, 0, 64, 0,
                new EntityRef.Self(), new EntityRef.SingleSelector(SelectorPlan.parse("@e[limit=1]")), null, List.of());
        assertTrue(st.lastSuccess);
        assertTrue(mob.teleportViaTransitionCalled, "P1-C4: teleportEntityToEntity must route LivingEntity via teleport(TeleportTransition)");

        mob.teleportViaTransitionCalled = false;
        EntityRuntimeOps.teleportEntityFacing(st, lvl, mob, 0, 64, 0,
                new EntityRef.Self(), 10, 66, 10, false, null, 0, 20, 66, 10, null, List.of());
        assertTrue(st.lastSuccess);
        assertTrue(mob.teleportViaTransitionCalled, "P1-C4: teleportEntityFacing must route LivingEntity via teleport(TeleportTransition)");
        assertTrue(mob.lookAtCalled);

        nonLiving.xo = -999.0;
        nonLiving.yo = -999.0;
        nonLiving.zo = -999.0;
        EntityRuntimeOps.teleportEntity(st, lvl, nonLiving, 0, 64, 0, new EntityRef.Self(),
                8, 68, 12, 90f, 15f, true, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(8.0, nonLiving.xo, 1e-9, "P1-C4: Non-LivingEntity same-dim teleport must call setOldPosAndRot()!");
        assertEquals(68.0, nonLiving.yo, 1e-9);
        assertEquals(12.0, nonLiving.zo, 1e-9);

        // P3-3: rotateEntity sets exact yaw and clamped pitch
        EntityRuntimeOps.rotateEntity(st, lvl, nonLiving, 0, 64, 0, new EntityRef.Self(),
                137.5f, 125.0f, true, true, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(137.5f, nonLiving.getYRot(), 1e-5f);
        assertEquals(90.0f, nonLiving.getXRot(), 1e-5f);
    }

    // =========================================================================
    // 16. P1-B5: evalDecodedPredicate passes !isNonRecursiveLeaf(cond)
    // =========================================================================

    @Test
    void p1B5_evalDecodedPredicateTracksVisitedForRecursiveConditions() {
        StubServer srv = newServer();
        StubLevel lvl = newLevel(srv);

        // Leaf condition is non-recursive
        WeatherCheck leaf = new WeatherCheck(Optional.of(true), Optional.empty());
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(leaf));

        // Custom / composite condition is NOT a non-recursive leaf -> evalDecodedPredicate MUST trackVisited = true!
        AtomicBoolean sawSelfInVisited = new AtomicBoolean(false);
        LootItemCondition recursiveLikeCond = new LootItemCondition() {
            @Override
            public MapCodec<? extends LootItemCondition> codec() {
                return null;
            }

            //? if >=26.4 {
            @Override
            public void validate(net.minecraft.world.level.storage.loot.ValidationContext ctx) {}

            @Override
            public Boolean constantValue(LootItemCondition.ConstantConditionEvaluationContext ctx) {
                return null;
            }
            //? }

            @Override
            public boolean test(LootContext ctx) {
                sawSelfInVisited.set(ctx.hasVisitedElement(LootContext.createVisitedEntry(this)));
                return true;
            }
        };
        assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(recursiveLikeCond));

        JitExecState st = new JitExecState();
        st.reset(100, 100, false);
        assertTrue(PredicateRuntimeBridge.evalDecodedPredicate(st, lvl, null, 0, 64, 0, recursiveLikeCond));
        assertTrue(sawSelfInVisited.get(),
                "P1-B5: evalDecodedPredicate MUST pass trackVisited=true when !isNonRecursiveLeaf(cond)!");
    }

    // =========================================================================
    // 17. Stage 3 P2-2 & P2-5: Flat block cache fields & stale Tier-4 link abort
    // =========================================================================

    @Test
    void stage3P22_and_p25_blockFlatCacheFieldsAndStaleTier4ConstPoolAbort() throws Exception {
        StubServer srv = newServer();
        StubLevel lvl = newLevel(srv);
        ServerJitManager mgr = ServerJitManager.getOrCreate(srv);

        // P2-2: BlockRuntimeOps.getBlockStateCached populates flat fields on JitExecState (no CachedSectionEntry wrapper)
        PalettedContainer<BlockState> states = new PalettedContainer<>(
                Blocks.AIR.defaultBlockState(), Strategy.createForBlockStates(Block.BLOCK_STATE_REGISTRY));
        states.set(2, 3, 4, Blocks.EMERALD_BLOCK.defaultBlockState());
        LevelChunkSection sec = alloc(LevelChunkSection.class);
        setField(sec, LevelChunkSection.class, "states", states);

        StubChunk chunk = alloc(StubChunk.class);
        chunk.minSectionY = -4;
        chunk.sectionsArr = new LevelChunkSection[24];
        chunk.sectionsArr[chunk.getSectionIndex(64)] = sec;
        chunk.status = FullChunkStatus.ENTITY_TICKING;

        StubChunkCache cc = alloc(StubChunkCache.class);
        cc.chunkX = 0;
        cc.chunkZ = 0;
        cc.singleChunk = chunk;
        cc.getChunkNowCalls = new AtomicInteger();
        lvl.chunkCache = cc;

        JitExecState st = new JitExecState();
        BlockState bs = BlockRuntimeOps.getBlockStateCached(st, lvl, 2, 67, 4);
        assertEquals(Blocks.EMERALD_BLOCK.defaultBlockState(), bs);
        assertSame(chunk, st.cachedBlockChunk);
        assertSame(sec, st.cachedBlockChunkSection);
        assertEquals(1, cc.getChunkNowCalls.get());

        // Second lookup in same 16^3 section hits flat cache without calling getChunkNow again
        assertEquals(Blocks.EMERALD_BLOCK.defaultBlockState(), BlockRuntimeOps.getBlockStateCached(st, lvl, 2, 67, 4));
        assertEquals(1, cc.getChunkNowCalls.get());

        st.invalidateBlockCache();
        assertNull(st.cachedBlockChunk);
        assertNull(st.cachedBlockChunkSection);

        // P2-5: linkTier4ConstPool aborts and does NOT populate caches after tier4Generation advances!
        Object activeGen = getField(mgr, ServerJitManager.class, "activeGeneration");
        AtomicLong t4Gen = (AtomicLong) getField(mgr, ServerJitManager.class, "tier4Generation");
        long staleGen = t4Gen.get();
        t4Gen.incrementAndGet();

        ConstPool.Builder poolBuilder = ConstPool.builder();
        poolBuilder.add(SelectorPlan.parse("@e[tag=stale_probe]"));
        ConstPool pool = poolBuilder.build();

        Class<?> serverGenCls = activeGen.getClass();
        Method linkMethod = ServerJitManager.class.getDeclaredMethod(
                "linkTier4ConstPool", serverGenCls, long.class, ConstPool.class);
        linkMethod.setAccessible(true);

        Object result = linkMethod.invoke(mgr, activeGen, staleGen, pool);
        assertNull(result, "Stage 3 P2-5: linkTier4ConstPool must return null when tier4Generation has advanced!");
        assertNull(mgr.caches().selectors.get(SelectorPlan.parse("@e[tag=stale_probe]")),
                "Stage 3 P2-5: Aborted linkTier4ConstPool MUST NOT pollute ServerRuntimeCaches!");
    }
}
