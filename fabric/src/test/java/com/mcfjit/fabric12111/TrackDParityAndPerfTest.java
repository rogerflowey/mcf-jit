package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mcfjit.turbo.mixin.AccessorBaseContainerBlockEntity;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.AdvancementTree;
import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.advancements.Criterion;
import net.minecraft.advancements.criterion.ImpossibleTrigger;
import net.minecraft.advancements.criterion.LocationPredicate;
import net.minecraft.commands.CommandBuildContext;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.data.registries.VanillaRegistries;
import com.mojang.serialization.Lifecycle;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
//? if >=1.20.5 {
import net.minecraft.server.ReloadableServerRegistries;
//? } else {
//import net.minecraft.world.level.storage.loot.LootDataManager;
//? }
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.commands.AdvancementCommands;
import net.minecraft.server.commands.EffectCommands;
import net.minecraft.server.commands.ItemCommands;
import net.minecraft.server.commands.StopSoundCommand;
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.players.PlayerList;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
//? }
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? } else {
//import net.minecraft.util.profiling.InactiveProfiler;
//? }
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.LockCode;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
//? if >=1.21.11 {
import net.minecraft.world.entity.monster.zombie.Zombie;
//? } else {
//import net.minecraft.world.entity.monster.Zombie;
//? }
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.functions.SetItemCountFunction;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
import net.minecraft.world.level.storage.loot.providers.number.ConstantValue;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
//? if >=1.20.5 {
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.CustomData;
//? }
//? if >=1.21.2 {
import net.minecraft.advancements.criterion.ItemPredicate;
//? }
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.level.storage.TagValueOutput;
//? }
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Track D parity &amp; performance tests in {@code :fabric} (MC 1.20.4–1.21.11):
 * <ul>
 *   <li>Part 2: BlockEntity direct paths for {@code lock}/{@code Lock} (including root-filtered
 *       {@code {lock:{}}}), {@code CustomName} (read/set/no-op/remove), and empty {@code Items}.</li>
 *   <li>Part 3: Link-time {@link ItemCheckSpec} -&gt; {@code LinkedItemCheckSlot},
 *       {@code FastItemMatcher} parity vs Vanilla {@code ItemPredicateArgument}, and bytecode
 *       emission of {@code checkEntityItemsSlot}/{@code checkBlockItemsSlot}.</li>
 *   <li>Part 4A: {@link ReusableCommandLootContext} direct {@code ContextMap} in {@code evalFresh},
 *       {@code AllOfCondition}/{@code AnyOfCondition}/{@code InvertedLootItemCondition} short-circuit
 *       &amp; parity, {@code LocationCheck} direct eval, acyclic non-recursive classification, and
 *       {@code applyModifier} parity.</li>
 *   <li>Part 4B: Universal direct-leaf ({@code LinkedVanillaAction} + {@code MutableCssView})
 *       bit-exact parity for {@code effect give}, {@code stopsound},
 *       {@code advancement grant/revoke only}, and {@code item replace}/{@code item modify}
 *       (including empty targets, silent vs non-silent, success count, and error handling).</li>
 * </ul>
 */
class TrackDParityAndPerfTest {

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
        TurboConfig.setAllEnabled(true);
        NbtRuntimeOps.registerTestTrustedBlockEntityClass(SpyChest.class);
        NbtRuntimeOps.registerTestTrustedBlockEntityClass(SpyShulker.class);
    }

    @AfterEach
    void cleanup() {
        ThreadLocal<ExecutionContext<CommandSourceStack>> tl =
                CommandDispatchRuntimeOps.getCurrentExecutionContextThreadLocal();
        if (tl != null) tl.set(null);
        for (MinecraftServer s : serversToClean) {
            ServerJitManager.shutdown(s);
        }
        serversToClean.clear();
        ServerJitManager.shutdown(null);
        ServerRuntimeCaches.clearHeadlessCaches();
        PredicateRuntimeBridge.clearThreadLocals();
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

    // ---- Stubs ----

    //? if >=1.21.2 {
    private static final class StubReloadableHolder extends ReloadableServerRegistries.Holder {
        private final HolderLookup.Provider lookup;

        StubReloadableHolder(HolderLookup.Provider lookup) {
            super(null);
            this.lookup = lookup;
        }

        @Override
        public HolderLookup.Provider lookup() {
            return lookup;
        }
    }
    //? } else if >=1.20.5 {
    //private static final class StubReloadableHolder extends ReloadableServerRegistries.Holder {
    //    private final HolderLookup.Provider lookup;
    //
    //    StubReloadableHolder(HolderLookup.Provider lookup) {
    //        super(null);
    //        this.lookup = lookup;
    //    }
    //
    //    @Override
    //    public HolderGetter.Provider lookup() {
    //        return lookup.asGetterLookup();
    //    }
    //}
    //? }

    private static final class StubServer extends DedicatedServer {
        DedicatedPlayerList stubPlayerList;
        ServerAdvancementManager stubAdvancements;
        ServerScoreboard stubScoreboard;
        RegistryAccess.Frozen stubRegistries;
        //? if >=1.20.5 {
        ReloadableServerRegistries.Holder reloadHolder;
        //? } else {
        //LootDataManager lootData;
        //? }
        int tickCount;

        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        //? if >=1.20.5 {
        @Override
        public ReloadableServerRegistries.Holder reloadableRegistries() {
            return reloadHolder;
        }
        //? } else {
        //@Override
        //public LootDataManager getLootData() {
        //    return lootData;
        //}
        //? }

        @Override
        public DedicatedPlayerList getPlayerList() {
            return stubPlayerList;
        }

        @Override
        public ServerAdvancementManager getAdvancements() {
            return stubAdvancements;
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return stubScoreboard;
        }

        @Override
        public RegistryAccess.Frozen registryAccess() {
            return stubRegistries;
        }

        @Override
        public boolean isSameThread() {
            return true;
        }

        @Override
        public int getTickCount() {
            return tickCount;
        }
    }

    private static final class StubPlayerList extends DedicatedPlayerList {
        final List<ServerPlayer> list = new ArrayList<>();

        StubPlayerList() {
            super(null, null, null);
        }

        @Override
        public List<ServerPlayer> getPlayers() {
            return list;
        }

        @Override
        public ServerPlayer getPlayerByName(String name) {
            for (ServerPlayer p : list) {
                //? if >=1.21.9 {
                if (name.equals(p.getGameProfile().name())) return p;
                //? } else {
                //if (name.equals(p.getGameProfile().getName())) return p;
                //? }
            }
            return null;
        }
    }

    private static final class StubAdvancementManager extends ServerAdvancementManager {
        final Map<net.minecraft.resources.Identifier, AdvancementHolder> map = new HashMap<>();
        final AdvancementTree stubTree = new AdvancementTree();

        StubAdvancementManager() {
            //? if >=1.20.5 {
            super(null);
            //? } else {
            //super(null);
            //? }
        }

        void register(AdvancementHolder holder) {
            map.put(holder.id(), holder);
            stubTree.addAll(List.of(holder));
        }

        @Override
        public AdvancementHolder get(net.minecraft.resources.Identifier id) {
            return map.get(id);
        }

        @Override
        public AdvancementTree tree() {
            return stubTree;
        }
    }

    private static final class StubLevel extends ServerLevel {
        MinecraftServer stubServer;
        RegistryAccess stubRegistries;
        ResourceKey<Level> stubDim = Level.OVERWORLD;
        final Map<BlockPos, BlockEntity> blockEntities = new HashMap<>();
        final Set<BlockPos> loadedPositions = new HashSet<>();
        final List<Entity> entities = new ArrayList<>();
        final List<ServerPlayer> stubPlayers = new ArrayList<>();
        boolean stubRaining;
        boolean stubThundering;
        RandomSource stubRandom = RandomSource.create(42L);

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
        }

        @Override
        public ServerScoreboard getScoreboard() {
            return stubServer.getScoreboard();
        }

        @Override
        public RegistryAccess registryAccess() {
            return stubRegistries;
        }

        @Override
        public ResourceKey<Level> dimension() {
            return stubDim;
        }

        @Override
        public boolean hasChunkAt(BlockPos pos) {
            return loadedPositions.isEmpty() || loadedPositions.contains(pos);
        }

        @Override
        public boolean isLoaded(BlockPos pos) {
            return hasChunkAt(pos);
        }

        @Override
        public boolean isInWorldBounds(BlockPos pos) {
            return pos.getY() >= -64 && pos.getY() < 320;
        }

        @Override
        public BlockEntity getBlockEntity(BlockPos pos) {
            return blockEntities.get(pos);
        }

        @Override
        public net.minecraft.world.level.block.state.BlockState getBlockState(BlockPos pos) {
            BlockEntity be = blockEntities.get(pos);
            return be != null ? be.getBlockState() : Blocks.AIR.defaultBlockState();
        }

        @Override
        public void sendBlockUpdated(BlockPos pos, net.minecraft.world.level.block.state.BlockState oldState,
                                     net.minecraft.world.level.block.state.BlockState newState, int flags) {}

        @Override
        public Iterable<Entity> getAllEntities() {
            return entities;
        }

        @Override
        public <T extends Entity> void getEntities(
                EntityTypeTest<Entity, T> typeTest,
                Predicate<? super T> pred,
                List<? super T> out,
                int limit
        ) {
            for (int i = 0, n = entities.size(); i < n; i++) {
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
            for (int i = 0, n = entities.size(); i < n; i++) {
                Entity e = entities.get(i);
                T cast = typeTest.tryCast(e);
                if (cast != null && e.getBoundingBox().intersects(aabb) && pred.test(cast)) {
                    out.add(cast);
                    if (out.size() >= limit) return;
                }
            }
        }

        @Override
        public List<ServerPlayer> players() {
            return stubPlayers;
        }

        @Override
        public boolean isRaining() {
            return stubRaining;
        }

        @Override
        public boolean isThundering() {
            return stubThundering;
        }

        @Override
        public RandomSource getRandom() {
            return stubRandom;
        }

        @Override
        public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.VANILLA_SET;
        }
    }

    private static final class CapturingConnection extends ServerGamePacketListenerImpl {
        final List<Packet<?>> sentPackets = new ArrayList<>();

        CapturingConnection() {
            super(null, null, null, null);
        }

        @Override
        public void send(Packet<?> packet) {
            sentPackets.add(packet);
        }
    }

    private static final class FakePlayerAdvancements extends PlayerAdvancements {
        final Map<AdvancementHolder, AdvancementProgress> progressMap = new HashMap<>();

        FakePlayerAdvancements() {
            super(null, null, null, null, null);
        }

        @Override
        public AdvancementProgress getOrStartProgress(AdvancementHolder holder) {
            return progressMap.computeIfAbsent(holder, h -> {
                AdvancementProgress p = new AdvancementProgress();
                p.update(h.value().requirements());
                return p;
            });
        }

        @Override
        public boolean award(AdvancementHolder holder, String criterion) {
            AdvancementProgress p = getOrStartProgress(holder);
            return p.grantProgress(criterion);
        }

        @Override
        public boolean revoke(AdvancementHolder holder, String criterion) {
            AdvancementProgress p = getOrStartProgress(holder);
            return p.revokeProgress(criterion);
        }
    }

    private static final class StubContainerMenu extends AbstractContainerMenu {
        int broadcastCalls;

        StubContainerMenu() {
            super(null, 0);
        }

        @Override
        public void broadcastChanges() {
            broadcastCalls++;
        }

        @Override
        public ItemStack quickMoveStack(net.minecraft.world.entity.player.Player p, int i) {
            return ItemStack.EMPTY;
        }

        @Override
        public boolean stillValid(net.minecraft.world.entity.player.Player p) {
            return true;
        }
    }

    private static final class StubServerPlayer extends ServerPlayer {
        private final FakePlayerAdvancements fakeAdv;
        private final Inventory fakeInv;
        private final StubContainerMenu fakeMenu;

        StubServerPlayer(StubLevel level, String name) {
            super(null, null, null, null);
            throw new AssertionError("use createStubPlayer");
        }

        static StubServerPlayer create(StubLevel level, String name, CapturingConnection conn) {
            StubServerPlayer sp = alloc(StubServerPlayer.class);
            setField(sp, Entity.class, "level", level);
            setField(sp, Entity.class, "type", EntityType.PLAYER);
            setField(sp, Entity.class, "position", Vec3.ZERO);
            setField(sp, Entity.class, "blockPosition", BlockPos.ZERO);
            setField(sp, Entity.class, "tags", new HashSet<String>());
            setField(sp, net.minecraft.world.entity.player.Player.class, "gameProfile",
                    new GameProfile(UUID.randomUUID(), name));
            //? if >=1.21.5 {
            net.minecraft.world.entity.EntityEquipment eq = new net.minecraft.world.entity.player.PlayerEquipment(sp);
            setField(sp, net.minecraft.world.entity.LivingEntity.class, "equipment", eq);
            Inventory inv = new Inventory(sp, eq);
            //? } else {
            //Inventory inv = new Inventory(sp);
            //? }
            setField(sp, net.minecraft.world.entity.player.Player.class, "inventory", inv);
            setField(sp, StubServerPlayer.class, "fakeInv", inv);
            StubContainerMenu menu = new StubContainerMenu();
            setField(sp, StubServerPlayer.class, "fakeMenu", menu);
            sp.containerMenu = menu;
            FakePlayerAdvancements adv = alloc(FakePlayerAdvancements.class);
            setField(adv, FakePlayerAdvancements.class, "progressMap", new HashMap<>());
            setField(sp, StubServerPlayer.class, "fakeAdv", adv);
            sp.connection = conn;
            return sp;
        }

        @Override
        public PlayerAdvancements getAdvancements() {
            return fakeAdv;
        }

        @Override
        public Inventory getInventory() {
            return fakeInv;
        }

        @Override
        public SlotAccess getSlot(int slot) {
            if (slot >= 0 && slot < fakeInv.getContainerSize()) {
                return new SlotAccess() {
                    @Override
                    public ItemStack get() {
                        return fakeInv.getItem(slot);
                    }

                    @Override
                    public boolean set(ItemStack stack) {
                        fakeInv.setItem(slot, stack);
                        return true;
                    }
                };
            }
            return super.getSlot(slot);
        }

        @Override
        public boolean isAlive() {
            return true;
        }
    }

    private static final class SpyChest extends ChestBlockEntity implements AccessorBaseContainerBlockEntity {
        private LockCode stubLock = LockCode.NO_LOCK;
        private Component stubName = null;
        int setChangedCalls;

        SpyChest(StubLevel level, BlockPos pos) {
            super(pos, Blocks.CHEST.defaultBlockState());
            setLevel(level);
        }

        @Override
        public LockCode dpturbo$getLockKey() {
            return stubLock;
        }

        @Override
        public void dpturbo$setLockKey(LockCode lock) {
            this.stubLock = lock;
            setField(this, BaseContainerBlockEntity.class, "lockKey", lock);
        }

        @Override
        public Component dpturbo$getName() {
            return stubName;
        }

        @Override
        public void dpturbo$setName(Component name) {
            this.stubName = name;
            setField(this, BaseContainerBlockEntity.class, "name", name);
        }

        @Override
        public void setChanged() {
            setChangedCalls++;
        }
    }

    private static final class SpyShulker extends ShulkerBoxBlockEntity implements AccessorBaseContainerBlockEntity {
        private LockCode stubLock = LockCode.NO_LOCK;
        private Component stubName = null;

        SpyShulker(StubLevel level, BlockPos pos) {
            super(pos, Blocks.SHULKER_BOX.defaultBlockState());
            setLevel(level);
        }

        @Override
        public LockCode dpturbo$getLockKey() {
            return stubLock;
        }

        @Override
        public void dpturbo$setLockKey(LockCode lock) {
            this.stubLock = lock;
            setField(this, BaseContainerBlockEntity.class, "lockKey", lock);
        }

        @Override
        public Component dpturbo$getName() {
            return stubName;
        }

        @Override
        public void dpturbo$setName(Component name) {
            this.stubName = name;
            setField(this, BaseContainerBlockEntity.class, "name", name);
        }

        @Override
        public void setChanged() {}
    }

    private record Env(
            StubServer server,
            StubLevel level,
            StubPlayerList players,
            StubAdvancementManager advManager,
            RegistryAccess.Frozen registries
    ) {}

    private Env newEnv() {
        RegistryAccess.Frozen reg = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        StubServer srv = alloc(StubServer.class);
        srv.stubRegistries = reg;
        srv.stubScoreboard = new ServerScoreboard(srv);
        //? if >=1.20.5 {
        srv.reloadHolder = new StubReloadableHolder(reg);
        //? } else {
        //srv.lootData = new LootDataManager();
        //? }
        StubPlayerList pl = alloc(StubPlayerList.class);
        setField(pl, StubPlayerList.class, "list", new ArrayList<>());
        srv.stubPlayerList = pl;
        StubAdvancementManager advMgr = alloc(StubAdvancementManager.class);
        setField(advMgr, StubAdvancementManager.class, "map", new HashMap<>());
        setField(advMgr, StubAdvancementManager.class, "stubTree", new AdvancementTree());
        srv.stubAdvancements = advMgr;

        StubLevel level = alloc(StubLevel.class);
        level.stubServer = srv;
        level.stubRegistries = reg;
        level.stubDim = Level.OVERWORLD;
        setField(level, StubLevel.class, "blockEntities", new HashMap<>());
        setField(level, StubLevel.class, "loadedPositions", new HashSet<>());
        setField(level, StubLevel.class, "entities", new ArrayList<>());
        setField(level, StubLevel.class, "stubPlayers", new ArrayList<>());
        level.stubRandom = RandomSource.create(42L);
        setField(srv, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));
        serversToClean.add(srv);
        return new Env(srv, level, pl, advMgr, reg);
    }

    private static CommandSourceStack makeSource(Env env, Entity entity, Vec3 pos, boolean silent) {
        //? if >=1.21.11 {
        CommandSourceStack css = new CommandSourceStack(
                CommandSource.NULL, pos, Vec2.ZERO, env.level,
                LevelBasedPermissionSet.GAMEMASTER, "test", Component.literal("test"), env.server, entity);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        CommandSource.NULL, pos, Vec2.ZERO, env.level,
        //        2, "test", Component.literal("test"), env.server, entity);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    private static CommandDispatchRuntimeOps.LinkedVanillaAction linkCommand(
            CommandDispatcher<CommandSourceStack> dispatcher,
            CommandSourceStack parseSource,
            String cmd
    ) {
        ParseResults<CommandSourceStack> parsed = dispatcher.parse(cmd, parseSource);
        assertFalse(parsed.getReader().canRead(), "Failed to parse command: " + cmd);
        ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build(cmd))
                .orElseThrow(() -> new AssertionError("No executable chain for: " + cmd));
        return new CommandDispatchRuntimeOps.LinkedVanillaAction(VanillaCommandPayload.forPlain(null, chain, cmd));
    }

    // =========================================================================
    // PART 2: BLOCK ENTITY DIRECT FAST PATHS (lock / CustomName / Items)
    // =========================================================================

    @Test
    void blockEntityLockCustomNameAndItemsFastPathsMatchVanilla() {
        Env env = newEnv();
        BlockPos chestPos = new BlockPos(10, 64, 10);
        BlockPos shulkerPos = new BlockPos(11, 64, 10);
        SpyChest chest = new SpyChest(env.level, chestPos);
        SpyShulker shulker = new SpyShulker(env.level, shulkerPos);
        env.level.blockEntities.put(chestPos, chest);
        env.level.blockEntities.put(shulkerPos, shulker);

        String lockKey = LockCode.TAG_LOCK;
        CompiledPath lockRootFilter = CompiledPath.parse("{" + lockKey + ":{}}");
        CompiledPath lockFieldPath = CompiledPath.parse(lockKey);
        CompiledPath namePath = CompiledPath.parse("CustomName");
        CompiledPath itemsPath = CompiledPath.parse("Items");
        CompiledPath item0Path = CompiledPath.parse("Items[0]");

        JitExecState st = new JitExecState();

        // 1. Unlocked, unnamed, empty chest
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockRootFilter));
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockFieldPath));
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, namePath));
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, itemsPath) > 0,
                "Empty Chest writes {Items:[]}, so 'Items' path exists");
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, item0Path),
                "Empty Chest has no Items[0]");

        // Empty ShulkerBox omits Items completely
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 11, 64, 10, itemsPath),
                "Empty ShulkerBox omits Items, so 'Items' path must NOT exist");

        // Removing absent lock / absent CustomName / empty Shulker Items / empty Chest Items[0] -> no-op (false)
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, lockFieldPath);
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, namePath);
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.blockDataRemove(st, env.level, 11, 64, 10, itemsPath);
        assertFalse(st.lastSuccess, "Empty ShulkerBox omits Items -> remove Items must be a no-op");
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, item0Path);
        assertFalse(st.lastSuccess, "Empty Chest has no Items[0] -> remove Items[0] must be a no-op");
        // Removing Items on an empty Chest ({Items:[]}) matches Vanilla (succeeds with 1 while skipping setChanged)
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, itemsPath);
        assertTrue(st.lastSuccess, "Empty Chest has {Items:[]} -> Vanilla data remove block ... Items returns 1");
        assertEquals(0, chest.setChangedCalls, "No-op / empty-Items removes must not call setChanged()");

        // 2. Locked + Named chest -> exists & remove directly!
        //? if >=1.21.2 {
        chest.dpturbo$setLockKey(new LockCode(ItemPredicate.Builder.item().build()));
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockRootFilter) > 0,
                "Locked chest must match {lock:{}} root filter");
        //? } else {
        //chest.dpturbo$setLockKey(new LockCode("key123"));
        //? }
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockFieldPath) > 0);
        chest.dpturbo$setName(Component.literal("Boss Chest"));
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, namePath) > 0);

        // Direct lock remove clears lockKey back to NO_LOCK
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, lockFieldPath);
        assertTrue(st.lastSuccess);
        assertSame(LockCode.NO_LOCK, chest.dpturbo$getLockKey());
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockFieldPath));

        // Direct CustomName remove clears name back to null
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, namePath);
        assertTrue(st.lastSuccess);
        assertNull(chest.dpturbo$getName());
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, namePath));

        // 3. Direct CustomName SET & no-op check (>= 1.21.6)
        //? if >=1.21.6 {
        NbtValueExpr.Literal vaultNameLit = new NbtValueExpr.Literal(new NbtValue.NbtString("Vault A"));
        NbtRuntimeOps.blockDataModify(st, env.level, null, 0, 64, 0, 10, 64, 10,
                namePath, StorageOpKind.SET.ordinal(), 0, vaultNameLit, null, null);
        assertTrue(st.lastSuccess);
        assertEquals(Component.literal("Vault A"), chest.dpturbo$getName());
        int changesBeforeNoop = chest.setChangedCalls;
        NbtRuntimeOps.blockDataModify(st, env.level, null, 0, 64, 0, 10, 64, 10,
                namePath, StorageOpKind.SET.ordinal(), 0, vaultNameLit, null, null);
        assertFalse(st.lastSuccess, "Setting identical CustomName must be a no-op");
        assertEquals(changesBeforeNoop, chest.setChangedCalls);
        //? }
    }

    private static final class ModdedIronChest extends ChestBlockEntity {
        int saveAdditionalCalls;
        int loadAdditionalCalls;
        int customTier = 7;

        ModdedIronChest(StubLevel level, BlockPos pos) {
            super(pos, Blocks.CHEST.defaultBlockState());
            setLevel(level);
        }

        //? if >=1.21.6 {
        @Override
        protected void saveAdditional(net.minecraft.world.level.storage.ValueOutput out) {
            saveAdditionalCalls++;
            super.saveAdditional(out);
            out.putInt("iron_tier", customTier);
            out.putString("CustomName", "ModdedIronChest");
        }

        @Override
        protected void loadAdditional(net.minecraft.world.level.storage.ValueInput in) {
            loadAdditionalCalls++;
            super.loadAdditional(in);
            customTier = in.getIntOr("iron_tier", customTier);
        }
        //? } else if >=1.20.5 {
        //@Override
        //protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        //    saveAdditionalCalls++;
        //    super.saveAdditional(tag, registries);
        //    tag.putInt("iron_tier", customTier);
        //    tag.putString("CustomName", "ModdedIronChest");
        //}
        //
        //@Override
        //protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        //    loadAdditionalCalls++;
        //    super.loadAdditional(tag, registries);
        //    if (tag.contains("iron_tier")) customTier = tag.getInt("iron_tier");
        //}
        //? } else {
        //@Override
        //protected void saveAdditional(CompoundTag tag) {
        //    saveAdditionalCalls++;
        //    super.saveAdditional(tag);
        //    tag.putInt("iron_tier", customTier);
        //    tag.putString("CustomName", "ModdedIronChest");
        //}
        //
        //@Override
        //public void load(CompoundTag tag) {
        //    loadAdditionalCalls++;
        //    super.load(tag);
        //    if (tag.contains("iron_tier")) customTier = tag.getInt("iron_tier");
        //}
        //? }

        @Override
        public void setChanged() {}
    }

    @Test
    void moddedBlockEntitySubclassFailsClosedAcrossAllDirectLensesWhileVanillaUsesFastPath() {
        Env env = newEnv();
        BlockPos vanillaPos = new BlockPos(20, 64, 20);
        BlockPos moddedPos = new BlockPos(21, 64, 20);
        ChestBlockEntity vanillaChest = new ChestBlockEntity(vanillaPos, Blocks.CHEST.defaultBlockState());
        vanillaChest.setLevel(env.level);
        ModdedIronChest moddedChest = new ModdedIronChest(env.level, moddedPos);
        env.level.blockEntities.put(vanillaPos, vanillaChest);
        env.level.blockEntities.put(moddedPos, moddedChest);

        CompiledPath customNamePath = CompiledPath.parse("CustomName");
        CompiledPath itemsPath = CompiledPath.parse("Items");
        CompiledPath lootTablePath = CompiledPath.parse("LootTable");

        // 1. Real vanilla ChestBlockEntity (net.minecraft.*) keeps using direct fast paths
        assertTrue(NbtRuntimeOps.isVanillaBlockEntity(vanillaChest));
        assertTrue(NbtRuntimeOps.isDefinitivelyAbsentBlockEntityPath(vanillaChest, customNamePath));
        assertEquals(0, NbtRuntimeOps.tryFastBlockDataExists(vanillaChest, customNamePath));
        assertEquals(1, NbtRuntimeOps.tryFastBlockDataExists(vanillaChest, itemsPath));

        // 2. Modded ChestBlockEntity subclass fails closed on ALL direct lenses!
        assertFalse(NbtRuntimeOps.isVanillaBlockEntity(moddedChest));
        assertFalse(NbtRuntimeOps.isDefinitivelyAbsentBlockEntityPath(moddedChest, customNamePath));
        assertFalse(NbtRuntimeOps.isDefinitivelyAbsentBlockEntityPath(moddedChest, lootTablePath));
        assertNull(NbtRuntimeOps.tryFastReadBlockEntityNbtPath(env.level, moddedChest, itemsPath, false));
        assertNull(NbtRuntimeOps.tryFastBlockDataExists(moddedChest, customNamePath));
        assertNull(NbtRuntimeOps.tryFastBlockDataExists(moddedChest, itemsPath));

        // 3. blockDataGet / blockDataExists / blockDataRemove invoke modded saveAdditional/loadAdditional!
        JitExecState st = new JitExecState();
        moddedChest.saveAdditionalCalls = 0;
        assertEquals(1, BlockRuntimeOps.blockDataExists(env.level, 21, 64, 20, customNamePath),
                "Modded CustomName injected by saveAdditional must be observed (not bypassed as absent!)");
        assertTrue(moddedChest.saveAdditionalCalls > 0);

        moddedChest.saveAdditionalCalls = 0;
        NbtRuntimeOps.blockDataGet(st, env.level, 21, 64, 20, customNamePath, false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals("ModdedIronChest".length(), st.lastResult);
        assertTrue(moddedChest.saveAdditionalCalls > 0);

        moddedChest.saveAdditionalCalls = 0;
        moddedChest.loadAdditionalCalls = 0;
        NbtRuntimeOps.blockDataModify(st, env.level, null, 0, 64, 0, 21, 64, 20,
                CompiledPath.parse("iron_tier"), StorageOpKind.SET.ordinal(), 0,
                new NbtValueExpr.Literal(new NbtValue.NbtInt(42)), null, null);
        assertTrue(st.lastSuccess);
        assertEquals(42, moddedChest.customTier);
        assertTrue(moddedChest.saveAdditionalCalls > 0);
        assertTrue(moddedChest.loadAdditionalCalls > 0);
    }

    // =========================================================================
    // PART 3: LINK-TIME SlotRange & ItemPredicate BINDING + FastItemMatcher
    // =========================================================================

    //? if >=1.20.5 {
    @Test
    void fastItemMatcherAndLinkedItemCheckSlotMatchVanillaBitForBitAndEmitInBytecode() throws Exception {
        Env env = newEnv();
        CommandBuildContext buildCtx = Commands.createValidationContext(VanillaRegistries.createLookup());
        ItemPredicateArgument vanillaArg = ItemPredicateArgument.itemPredicate(buildCtx);

        // Build diverse ItemStacks
        ItemStack empty = ItemStack.EMPTY;
        ItemStack plainSword = new ItemStack(Items.DIAMOND_SWORD, 1);
        ItemStack apples5 = new ItemStack(Items.APPLE, 5);
        ItemStack customSword = new ItemStack(Items.DIAMOND_SWORD, 1);
        CompoundTag cd1 = new CompoundTag();
        cd1.putByte("quest", (byte) 1);
        CompoundTag nested = new CompoundTag();
        nested.putString("tag", "boss");
        cd1.put("meta", nested);
        customSword.set(DataComponents.CUSTOM_DATA, CustomData.of(cd1));
        ItemStack extraKeySword = customSword.copy();
        CompoundTag cd2 = cd1.copy();
        cd2.putInt("extra", 99);
        extraKeySword.set(DataComponents.CUSTOM_DATA, CustomData.of(cd2));

        List<ItemStack> stacks = List.of(empty, plainSword, apples5, customSword, extraKeySword);
        List<String> predicates = List.of(
                "*",
                "minecraft:diamond_sword",
                "apple",
                "*[custom_data~{quest:1b,meta:{tag:\"boss\"}}]",
                "*[custom_data~{}]",
                "*[custom_data={quest:1b,meta:{tag:\"boss\"}}]",
                "*[custom_data]",
                "*[!custom_data]",
                "*[count=5]",
                "*[count~5]",
                "*[count~{min:2,max:8}]",
                "*[count~{max:3}]",
                "*[count~{min:10}]",
                "*[!count~{min:2,max:8}]",
                "diamond_sword[custom_data~{quest:1b},count~{min:1,max:1}]"
        );

        for (String predStr : predicates) {
            Predicate<ItemStack> fast = FabricItemNbtCompat.FastItemMatcher.tryCompile(predStr);
            assertNotNull(fast, "Expected FastItemMatcher for: " + predStr);
            Predicate<ItemStack> vanilla = vanillaArg.parse(new com.mojang.brigadier.StringReader(predStr));
            for (ItemStack s : stacks) {
                assertEquals(vanilla.test(s), fast.test(s),
                        "Parity mismatch for pred='" + predStr + "' stack=" + s);
            }
        }

        // Complex disjunction and non-Vanilla range syntax cleanly fall back (return null)
        assertNull(FabricItemNbtCompat.FastItemMatcher.tryCompile("diamond_sword|iron_sword"));
        assertNull(FabricItemNbtCompat.FastItemMatcher.tryCompile("*[count~2..8]"));

        // Verify LinkedItemCheckSlot for entity & block
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(env.level);
        Object linkedEntityObj = EntityRuntimeOps.linkConstPoolEntry(
                caches, new ItemCheckSpec(EntityRef.SELF, "hotbar.0", "*[custom_data~{quest:1b}]"));
        assertInstanceOf(FabricItemNbtCompat.LinkedItemCheckSlot.class, linkedEntityObj);

        CapturingConnection conn = alloc(CapturingConnection.class);
        setField(conn, CapturingConnection.class, "sentPackets", new ArrayList<>());
        StubServerPlayer player = StubServerPlayer.create(env.level, "Alice", conn);
        player.getInventory().setItem(0, plainSword.copy());
        assertEquals(0, EntityRuntimeOps.checkEntityItemsSlot(env.level, player, 0, 64, 0, linkedEntityObj));
        player.getInventory().setItem(0, customSword.copy());
        assertEquals(1, EntityRuntimeOps.checkEntityItemsSlot(env.level, player, 0, 64, 0, linkedEntityObj));

        // Verify Block checkBlockItemsSlot
        BlockPos chestPos = new BlockPos(5, 64, 5);
        SpyChest chest = new SpyChest(env.level, chestPos);
        env.level.blockEntities.put(chestPos, chest);
        Object linkedBlockObj = EntityRuntimeOps.linkConstPoolEntry(
                caches, new ItemCheckSpec(null, "container.0", "diamond_sword[custom_data~{quest:1b}]"));
        assertEquals(0, BlockRuntimeOps.checkBlockItemsSlot(env.level, 5, 64, 5, linkedBlockObj));
        chest.setItem(0, customSword.copy());
        assertEquals(1, BlockRuntimeOps.checkBlockItemsSlot(env.level, 5, 64, 5, linkedBlockObj));

        // Verify McfBytecodeCompiler emits checkEntityItemsSlot & checkBlockItemsSlot (zero McfBytecodeCompiler edits!)
        IrFunction fn = new McFunctionParser().parseFunction(
                ResourceId.of("trackd", "items_check"),
                "execute if items entity @s hotbar.0 *[custom_data~{quest:1b}] run return 1\n"
                        + "execute if items block 5 64 5 container.0 diamond_sword run return 2",
                Map.of());
        IrPack pack = IrPack.builder().addFunction(fn).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(ServerJitManager.ABI);
        var art = compiler.compileFunction(fn, pack, new SemanticToCfgLowerer(),
                ea, new ContextLivenessAnalysis(pack, ea), null);
        List<String> invokedMethods = new ArrayList<>();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
                        invokedMethods.add(mName);
                    }
                };
            }
        }, 0);
        assertTrue(invokedMethods.contains("checkEntityItemsSlot"),
                "Compiled bytecode must emit checkEntityItemsSlot; saw: " + invokedMethods);
        assertTrue(invokedMethods.contains("checkBlockItemsSlot"),
                "Compiled bytecode must emit checkBlockItemsSlot; saw: " + invokedMethods);
    }
    //? }

    // =========================================================================
    // PART 4A: ReusableCommandLootContext DIRECT ContextMap & COMPOSITES
    // =========================================================================

    @Test
    void reusableLootContextDirectEvalShortCircuitsCompositesAndPreservesParity() {
        Env env = newEnv();
        env.level.stubRaining = true;
        env.level.stubThundering = false;

        // 1. AllOfCondition short-circuits on first false (2nd term never invoked!)
        AtomicInteger secondTermCalls = new AtomicInteger();
        LootItemCondition countingTrue = (LootItemCondition) java.lang.reflect.Proxy.newProxyInstance(
                LootItemCondition.class.getClassLoader(),
                new Class<?>[]{LootItemCondition.class},
                (p, m, a) -> switch (m.getName()) {
                    case "test" -> { secondTermCalls.incrementAndGet(); yield Boolean.TRUE; }
                    case "hashCode" -> 11;
                    case "equals" -> p == a[0];
                    default -> null;
                });

        LootItemCondition allShort = AllOfCondition.allOf(
                () -> new WeatherCheck(Optional.empty(), Optional.of(true)), // false (not thundering)
                () -> countingTrue
        ).build();
        assertFalse(ReusableCommandLootContext.evalFresh(env.level, null, 0, 64, 0, allShort, true));
        assertEquals(0, secondTermCalls.get(), "AllOfCondition must short-circuit before 2nd term");

        // 2. AnyOfCondition short-circuits on first true
        LootItemCondition anyShort = AnyOfCondition.anyOf(
                () -> new WeatherCheck(Optional.of(true), Optional.empty()), // true (raining)
                () -> countingTrue
        ).build();
        assertTrue(ReusableCommandLootContext.evalFresh(env.level, null, 0, 64, 0, anyShort, true));
        assertEquals(0, secondTermCalls.get(), "AnyOfCondition must short-circuit before 2nd term");

        // 3. InvertedLootItemCondition parity
        LootItemCondition inv = InvertedLootItemCondition.invert(
                () -> new WeatherCheck(Optional.of(true), Optional.empty())).build();
        assertFalse(ReusableCommandLootContext.evalFresh(env.level, null, 0, 64, 0, inv, false));
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(inv));

        // 4. LocationCheck direct eval: dimension match/mismatch + empty predicate
        LocationCheck inOverworld = new LocationCheck(
                Optional.of(LocationPredicate.Builder.inDimension(Level.OVERWORLD).build()), BlockPos.ZERO);
        LocationCheck inNether = new LocationCheck(
                Optional.of(LocationPredicate.Builder.inDimension(Level.NETHER).build()), BlockPos.ZERO);
        LocationCheck emptyLoc = new LocationCheck(Optional.empty(), BlockPos.ZERO);
        assertTrue(ReusableCommandLootContext.evalFresh(env.level, null, 5, 64, 5, inOverworld, false));
        assertFalse(ReusableCommandLootContext.evalFresh(env.level, null, 5, 64, 5, inNether, false));
        assertTrue(ReusableCommandLootContext.evalFresh(env.level, null, 5, 64, 5, emptyLoc, false));

        // 5. applyModifier pooled & fresh parity (SetItemCountFunction -> sets stack count to 7)
        LootItemFunction setSeven = SetItemCountFunction.setCount(ConstantValue.exactly(7)).build();
        JitExecState st = new JitExecState();
        ItemStack s1 = ReusableCommandLootContext.applyModifier(
                st, env.level, null, 0, 64, 0, setSeven, new ItemStack(Items.APPLE, 1));
        assertEquals(7, s1.getCount());
        ItemStack s2 = ReusableCommandLootContext.applyModifierFresh(
                env.level, null, 0, 64, 0, setSeven, new ItemStack(Items.APPLE, 1));
        assertEquals(7, s2.getCount());
        st.releaseAll();
    }

    private static ExecutionContext<CommandSourceStack> newExecCtx() {
        //? if >=1.21.2 {
        return new ExecutionContext<>(1000, 100, Profiler.get());
        //? } else {
        //return new ExecutionContext<>(1000, 100, InactiveProfiler.INSTANCE);
        //? }
    }

    // =========================================================================
    // PART 4B: UNIVERSAL LEAF PARITY FOR effect give, stopsound, advancement, item
    // =========================================================================

    @Test
    void universalLeavesEffectGiveStopSoundAdvancementAndItemMatchVanillaParity() {
        Env env = newEnv();
        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        HolderLookup.Provider baseLookup = VanillaRegistries.createLookup();
        //? if >=1.20.5 {
        MappedRegistry<LootItemFunction> modReg = new MappedRegistry<>(Registries.ITEM_MODIFIER, Lifecycle.stable());
        modReg.freeze();
        //? if >=1.21.2 {
        List<HolderLookup.RegistryLookup<?>> allLookups = new ArrayList<>();
        baseLookup.listRegistries().forEach(allLookups::add);
        allLookups.add(modReg);
        HolderLookup.Provider cmdLookup = HolderLookup.Provider.create(allLookups.stream());
        //? } else {
        //List<HolderLookup.RegistryLookup<?>> allLookups = new ArrayList<>();
        //baseLookup.listRegistries().forEach(k -> allLookups.add(baseLookup.lookupOrThrow(k)));
        //allLookups.add(modReg.asLookup());
        //HolderLookup.Provider cmdLookup = HolderLookup.Provider.create(allLookups.stream());
        //? }
        //? } else {
        //HolderLookup.Provider cmdLookup = baseLookup;
        //? }
        CommandBuildContext buildCtx = Commands.createValidationContext(cmdLookup);
        EffectCommands.register(dispatcher, buildCtx);
        StopSoundCommand.register(dispatcher);
        AdvancementCommands.register(dispatcher);
        ItemCommands.register(dispatcher, buildCtx);

        CapturingConnection conn1 = alloc(CapturingConnection.class);
        setField(conn1, CapturingConnection.class, "sentPackets", new ArrayList<>());
        StubServerPlayer player1 = StubServerPlayer.create(env.level, "Hero", conn1);
        env.players.list.add(player1);
        env.level.stubPlayers.add(player1);
        env.level.entities.add(player1);

        Zombie zombie = new Zombie(EntityType.ZOMBIE, env.level);
        zombie.addTag("boss");
        env.level.entities.add(zombie);

        CommandSourceStack silentCss = makeSource(env, player1, Vec3.ZERO, true);
        CommandSourceStack loudCss = makeSource(env, player1, Vec3.ZERO, false);
        JitExecState st = new JitExecState();
        st.reset(10_000, 100, false);
        st.baseSource = silentCss;
        st.matLevel = env.level;
        st.matExecutor = player1;
        st.executionContext = newExecCtx();

        // --- 1. effect give ---
        var effectAction = linkCommand(dispatcher, silentCss,
                "effect give @e[type=zombie,tag=boss] minecraft:speed 10 1 true");
        assertNotNull(effectAction.directLeafCmd, "effect give must link universal direct leaf");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, effectAction, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        //? if >=1.21.5 {
        var speedEffect = MobEffects.SPEED;
        //? } else {
        //var speedEffect = MobEffects.MOVEMENT_SPEED;
        //? }
        assertTrue(zombie.hasEffect(speedEffect));
        assertEquals(200, zombie.getEffect(speedEffect).getDuration());
        assertEquals(1, zombie.getEffect(speedEffect).getAmplifier());
        assertFalse(zombie.getEffect(speedEffect).isVisible());

        // Empty selector -> lastSuccess=false, lastResult=0
        var emptyEffect = linkCommand(dispatcher, silentCss,
                "effect give @e[type=zombie,tag=nonexistent] minecraft:speed 5");
        assertNotNull(emptyEffect.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, emptyEffect, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // --- 2. stopsound (silent & non-silent) ---
        var stopAll = linkCommand(dispatcher, silentCss, "stopsound @a");
        assertNotNull(stopAll.directLeafCmd, "stopsound must link universal direct leaf");
        st.baseSource = loudCss;
        st.invalidateCssCache();
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, stopAll, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(1, conn1.sentPackets.size());
        ClientboundStopSoundPacket pkt1 = assertInstanceOf(ClientboundStopSoundPacket.class, conn1.sentPackets.get(0));
        assertNull(pkt1.getName());
        assertNull(pkt1.getSource());

        st.baseSource = silentCss;
        st.invalidateCssCache();
        var stopSpecific = linkCommand(dispatcher, silentCss,
                "stopsound @s master minecraft:entity.player.levelup");
        assertNotNull(stopSpecific.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, stopSpecific, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        ClientboundStopSoundPacket pkt2 = assertInstanceOf(ClientboundStopSoundPacket.class, conn1.sentPackets.get(1));
        assertEquals(SoundSource.MASTER, pkt2.getSource());
        assertEquals("minecraft:entity.player.levelup", String.valueOf(pkt2.getName()));

        // --- 3. advancement grant/revoke only ---
        var advId = McIds.tryBuild("trackd", "hero_quest");
        Advancement adv = Advancement.Builder.advancement()
                .addCriterion("step_a", new Criterion<>(CriteriaTriggers.IMPOSSIBLE, new ImpossibleTrigger.TriggerInstance()))
                .addCriterion("step_b", new Criterion<>(CriteriaTriggers.IMPOSSIBLE, new ImpossibleTrigger.TriggerInstance()))
                .build(advId).value();
        AdvancementHolder advHolder = new AdvancementHolder(advId, adv);
        env.advManager.register(advHolder);

        var grantOneCrit = linkCommand(dispatcher, silentCss, "advancement grant @s only trackd:hero_quest step_a");
        assertNotNull(grantOneCrit.directLeafCmd, "advancement grant only criterion must link universal direct leaf");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, grantOneCrit, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertFalse(player1.getAdvancements().getOrStartProgress(advHolder).isDone());

        // Granting missing criterion fails cleanly (false, 0)
        var grantMissingCrit = linkCommand(dispatcher, silentCss, "advancement grant @s only trackd:hero_quest nope");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, grantMissingCrit, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // Grant whole advancement completes remaining criterion
        var grantAll = linkCommand(dispatcher, silentCss, "advancement grant @s only trackd:hero_quest");
        assertNotNull(grantAll.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, grantAll, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(player1.getAdvancements().getOrStartProgress(advHolder).isDone());

        // Granting already-done advancement returns (false, 0)
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, grantAll, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // Revoke whole advancement
        var revokeAll = linkCommand(dispatcher, silentCss, "advancement revoke @s only trackd:hero_quest");
        assertNotNull(revokeAll.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, revokeAll, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertFalse(player1.getAdvancements().getOrStartProgress(advHolder).hasProgress());

        // Revoking empty progress returns (false, 0)
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, revokeAll, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // --- 4. item replace & item modify ---
        BlockPos chestPos = new BlockPos(0, 64, 0);
        SpyChest chest = new SpyChest(env.level, chestPos);
        env.level.blockEntities.put(chestPos, chest);

        var repWith = linkCommand(dispatcher, silentCss, "item replace entity @s hotbar.0 with minecraft:diamond 5");
        assertNotNull(repWith.directLeafCmd, "item replace entity with must link universal direct leaf");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, repWith, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(Items.DIAMOND, player1.getInventory().getItem(0).getItem());
        assertEquals(5, player1.getInventory().getItem(0).getCount());

        // Oversized stack fails cleanly (false, 0)
        var repOversized = linkCommand(dispatcher, silentCss,
                "item replace entity @s hotbar.1 with minecraft:diamond_sword 2");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, repOversized, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // entity -> entity
        var entToEnt = linkCommand(dispatcher, silentCss,
                "item replace entity @s hotbar.1 from entity @s hotbar.0");
        assertNotNull(entToEnt.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, entToEnt, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(5, player1.getInventory().getItem(1).getCount());

        // entity -> block
        var entToBlk = linkCommand(dispatcher, silentCss,
                "item replace block 0 64 0 container.0 from entity @s hotbar.0");
        assertNotNull(entToBlk.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, entToBlk, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(5, chest.getItem(0).getCount());

        // block -> entity
        var blkToEnt = linkCommand(dispatcher, silentCss,
                "item replace entity @s hotbar.2 from block 0 64 0 container.0");
        assertNotNull(blkToEnt.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, blkToEnt, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(5, player1.getInventory().getItem(2).getCount());

        // block -> block
        var blkToBlk = linkCommand(dispatcher, silentCss,
                "item replace block 0 64 0 container.1 from block 0 64 0 container.0");
        assertNotNull(blkToBlk.directLeafCmd);
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, blkToBlk, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(5, chest.getItem(1).getCount());

        // Invalid block container pos fails cleanly (false, 0)
        var badBlk = linkCommand(dispatcher, silentCss,
                "item replace block 99 64 99 container.0 with minecraft:stone 1");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, badBlk, false);
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // item modify entity & block with inline loot modifier (>=1.20.5)
        //? if >=1.20.5 {
        var modEnt = linkCommand(dispatcher, silentCss,
                "item modify entity @s hotbar.0 {function:\"minecraft:set_count\",count:12}");
        assertNotNull(modEnt.directLeafCmd, "item modify entity must link universal direct leaf");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, modEnt, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(12, player1.getInventory().getItem(0).getCount());

        var modBlk = linkCommand(dispatcher, silentCss,
                "item modify block 0 64 0 container.0 {function:\"minecraft:set_count\",count:9}");
        assertNotNull(modBlk.directLeafCmd, "item modify block must link universal direct leaf");
        CommandDispatchRuntimeOps.invokeVanillaAction(st, env.level, modBlk, false);
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(9, chest.getItem(0).getCount());
        //? }

        st.releaseAll();
    }
}
