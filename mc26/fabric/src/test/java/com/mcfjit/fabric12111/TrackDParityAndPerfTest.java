package com.mcfjit.fabric12111;

import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorBaseContainerBlockEntity;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
//? if >=26.3 {
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.advancements.triggers.Criterion;
import net.minecraft.advancements.triggers.ImpossibleTrigger;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.LocationPredicate;
//? } else {
//import net.minecraft.advancements.CriteriaTriggers;
//import net.minecraft.advancements.Criterion;
//import net.minecraft.advancements.criterion.ImpossibleTrigger;
//import net.minecraft.advancements.criterion.ItemPredicate;
//import net.minecraft.advancements.criterion.LocationPredicate;
//? }
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.item.ItemPredicateArgument;
//? if >=26.4 {
import net.minecraft.commands.ParseContext;
import net.minecraft.commands.arguments.ValidationWrapper;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.world.flag.FeatureFlags;
//? } else {
//import net.minecraft.commands.CommandBuildContext;
//import net.minecraft.commands.Commands;
//? }
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.game.ClientboundStopSoundPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.ReloadableServerRegistries;
import net.minecraft.server.ServerAdvancementManager;
import net.minecraft.server.commands.AdvancementCommands;
import net.minecraft.server.commands.EffectCommands;
import net.minecraft.server.commands.StopSoundCommand;
//? if >=26.3 {
import net.minecraft.server.commands.item.ItemCommands;
//? } else {
//import net.minecraft.server.commands.ItemCommands;
//? }
import net.minecraft.server.dedicated.DedicatedPlayerList;
import net.minecraft.server.dedicated.DedicatedServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.server.players.PlayerList;
import net.minecraft.sounds.SoundSource;
import net.minecraft.util.RandomSource;
import net.minecraft.world.LockCode;
import net.minecraft.world.effect.MobEffects;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.SlotAccess;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.PlayerEquipment;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.functions.SetItemCountFunction;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.WeatherCheck;
//? if >=26.3 {
import net.minecraft.world.level.storage.loot.providers.number.ints.ConstantValue;
//? } else {
//import net.minecraft.world.level.storage.loot.providers.number.ConstantValue;
//? }
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
import com.mojang.serialization.Lifecycle;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Predicate;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Comprehensive Track D parity &amp; performance tests in {@code mc26/:fabric} (MC 26.1.2–26.4.1).
 */
class TrackDParityAndPerfTest {

    private static Unsafe UNSAFE;
    private final List<MinecraftServer> serversToClean = new ArrayList<>();

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var defaultItemComps = net.minecraft.core.component.DataComponentMap.builder()
                .set(DataComponents.MAX_STACK_SIZE, 64)
                .build();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound() || !ref.components().has(DataComponents.MAX_STACK_SIZE)) {
                ref.bindComponents(defaultItemComps);
            }
        });
        FrontendOps.ensureRegistered();
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
        TurboConfig.setAllEnabled(true);
    }

    @AfterEach
    void cleanup() {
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

    private static final class StubServer extends DedicatedServer {
        DedicatedPlayerList stubPlayerList;
        ServerAdvancementManager stubAdvancements;
        RegistryAccess.Frozen stubRegistries;
        ReloadableServerRegistries.Holder reloadHolder;
        int tickCount;

        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }

        @Override
        public ReloadableServerRegistries.Holder reloadableRegistries() {
            return reloadHolder;
        }

        @Override
        public DedicatedPlayerList getPlayerList() {
            return stubPlayerList;
        }

        @Override
        public ServerAdvancementManager getAdvancements() {
            return stubAdvancements;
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
    }

    private static final class StubAdvancementManager extends ServerAdvancementManager {
        final Map<Identifier, AdvancementHolder> map = new HashMap<>();

        StubAdvancementManager() {
            super(null);
        }

        @Override
        public AdvancementHolder get(Identifier id) {
            return map.get(id);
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
        AtomicInteger nextEntityId;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override
        public MinecraftServer getServer() {
            return stubServer;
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

        //? if >=26.3 {
        @Override
        public int getNextEntityId() {
            return nextEntityId.incrementAndGet();
        }
        //? }

        @Override
        public Iterable<Entity> getAllEntities() {
            return entities;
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
            return getOrStartProgress(holder).grantProgress(criterion);
        }

        @Override
        public boolean revoke(AdvancementHolder holder, String criterion) {
            return getOrStartProgress(holder).revokeProgress(criterion);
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
        private FakePlayerAdvancements fakeAdv;
        private Inventory fakeInv;
        private StubContainerMenu fakeMenu;

        StubServerPlayer() {
            super(null, null, null, null);
            throw new AssertionError("use create");
        }

        static StubServerPlayer create(StubLevel level, String name, CapturingConnection conn) {
            StubServerPlayer sp = alloc(StubServerPlayer.class);
            setField(sp, Entity.class, "level", level);
            //? if >=26.3 {
            setField(sp, Entity.class, "type", EntityTypes.PLAYER);
            //? } else {
            //setField(sp, Entity.class, "type", EntityType.PLAYER);
            //? }
            setField(sp, Entity.class, "position", Vec3.ZERO);
            setField(sp, Entity.class, "blockPosition", BlockPos.ZERO);
            setField(sp, Entity.class, "tags", new HashSet<String>());
            setField(sp, net.minecraft.world.entity.player.Player.class, "gameProfile",
                    new GameProfile(UUID.randomUUID(), name));
            PlayerEquipment eq = new PlayerEquipment(sp);
            setField(sp, net.minecraft.world.entity.LivingEntity.class, "equipment", eq);
            Inventory inv = new Inventory(sp, eq);
            setField(sp, net.minecraft.world.entity.player.Player.class, "inventory", inv);
            sp.fakeInv = inv;
            StubContainerMenu menu = new StubContainerMenu();
            sp.fakeMenu = menu;
            sp.containerMenu = menu;
            FakePlayerAdvancements adv = alloc(FakePlayerAdvancements.class);
            setField(adv, FakePlayerAdvancements.class, "progressMap", new HashMap<>());
            sp.fakeAdv = adv;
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
        srv.reloadHolder = new StubReloadableHolder(reg);
        StubPlayerList pl = alloc(StubPlayerList.class);
        setField(pl, StubPlayerList.class, "list", new ArrayList<>());
        srv.stubPlayerList = pl;
        StubAdvancementManager advMgr = alloc(StubAdvancementManager.class);
        setField(advMgr, StubAdvancementManager.class, "map", new HashMap<>());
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
        level.nextEntityId = new AtomicInteger(100);
        setField(level, Level.class, "random", RandomSource.create(42L));
        setField(srv, MinecraftServer.class, "levels", Map.of(Level.OVERWORLD, level));
        serversToClean.add(srv);
        return new Env(srv, level, pl, advMgr, reg);
    }

    private static CommandSourceStack makeSource(Env env, Entity entity, Vec3 pos, boolean silent) {
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                CommandSource.NULL, pos, Vec2.ZERO, env.level,
                LevelBasedPermissionSet.GAMEMASTER, Component.literal("test"), env.server);
        if (entity != null) {
            css = css.withEntity(entity);
        }
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        CommandSource.NULL, pos, Vec2.ZERO, env.level,
        //        LevelBasedPermissionSet.GAMEMASTER, "test", Component.literal("test"), env.server, entity);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static CommandDispatchRuntimeOps.LinkedVanillaAction linkCommand(
            CommandDispatcher<CommandSourceStack> dispatcher,
            Object parseSource,
            String cmd
    ) {
        //? if >=26.4 {
        ParseResults<ParseContext> parsed = ((CommandDispatcher) dispatcher).parse(cmd, parseSource);
        assertFalse(parsed.getReader().canRead(), "Failed to parse command: " + cmd);
        ContextChain<CommandSourceStack> chain = (ContextChain) ContextChain.tryFlatten(parsed.getContext().build(cmd))
                .orElseThrow(() -> new AssertionError("No executable chain for: " + cmd));
        //? } else {
        //ParseResults<CommandSourceStack> parsed = dispatcher.parse(cmd, (CommandSourceStack) parseSource);
        //assertFalse(parsed.getReader().canRead(), "Failed to parse command: " + cmd);
        //ContextChain<CommandSourceStack> chain = ContextChain.tryFlatten(parsed.getContext().build(cmd))
        //        .orElseThrow(() -> new AssertionError("No executable chain for: " + cmd));
        //? }
        return new CommandDispatchRuntimeOps.LinkedVanillaAction(VanillaCommandPayload.forPlain(null, chain, cmd));
    }

    @Test
    void blockEntityLockCustomNameAndItemsFastPathsMatchVanilla() {
        Env env = newEnv();
        BlockPos chestPos = new BlockPos(10, 64, 10);
        BlockPos shulkerPos = new BlockPos(11, 64, 10);
        SpyChest chest = new SpyChest(env.level, chestPos);
        SpyShulker shulker = new SpyShulker(env.level, shulkerPos);
        env.level.blockEntities.put(chestPos, chest);
        env.level.blockEntities.put(shulkerPos, shulker);

        CompiledPath lockRootFilter = CompiledPath.parse("{lock:{}}");
        CompiledPath lockFieldPath = CompiledPath.parse("lock");
        CompiledPath namePath = CompiledPath.parse("CustomName");
        CompiledPath itemsPath = CompiledPath.parse("Items");
        CompiledPath item0Path = CompiledPath.parse("Items[0]");

        JitExecState st = new JitExecState();
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockRootFilter));
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockFieldPath));
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, namePath));
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, itemsPath) > 0);
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, item0Path));
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 11, 64, 10, itemsPath));

        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, lockFieldPath);
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, namePath);
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.blockDataRemove(st, env.level, 11, 64, 10, itemsPath);
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, item0Path);
        assertFalse(st.lastSuccess);
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, itemsPath);
        assertTrue(st.lastSuccess);
        assertEquals(0, chest.setChangedCalls);

        chest.dpturbo$setLockKey(new LockCode(ItemPredicate.Builder.item().build()));
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockRootFilter) > 0);
        assertTrue(BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockFieldPath) > 0);

        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, lockFieldPath);
        assertTrue(st.lastSuccess);
        assertSame(LockCode.NO_LOCK, chest.dpturbo$getLockKey());
        assertEquals(0, BlockRuntimeOps.blockDataExists(env.level, 10, 64, 10, lockRootFilter));

        NbtValueExpr.Literal vaultNameLit = new NbtValueExpr.Literal(new NbtValue.NbtString("Vault A"));
        NbtRuntimeOps.blockDataModify(st, env.level, null, 0, 64, 0, 10, 64, 10,
                namePath, StorageOpKind.SET.ordinal(), 0, vaultNameLit, null, null);
        assertTrue(st.lastSuccess);
        assertEquals(Component.literal("Vault A"), chest.dpturbo$getName());
        int beforeNoop = chest.setChangedCalls;
        NbtRuntimeOps.blockDataModify(st, env.level, null, 0, 64, 0, 10, 64, 10,
                namePath, StorageOpKind.SET.ordinal(), 0, vaultNameLit, null, null);
        assertFalse(st.lastSuccess);
        assertEquals(beforeNoop, chest.setChangedCalls);
        NbtRuntimeOps.blockDataRemove(st, env.level, 10, 64, 10, namePath);
        assertTrue(st.lastSuccess);
        assertNull(chest.dpturbo$getName());
    }

    @Test
    void fastItemMatcherAndLinkedItemCheckSlotMatchVanillaBitForBitAndEmitInBytecode() throws Exception {
        Env env = newEnv();
        //? if >=26.4 {
        ParseContext parseCtx = new ParseContext.Simple(
                LevelBasedPermissionSet.GAMEMASTER, env.registries,
                FeatureFlags.VANILLA_SET, ValidationWrapper.Provider.IMMEDIATE);
        var vanillaArg = ItemPredicateArgument.itemPredicate();
        //? } else {
        //CommandBuildContext buildCtx = Commands.createValidationContext(env.registries);
        //var vanillaArg = ItemPredicateArgument.itemPredicate(buildCtx);
        //? }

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
            Predicate<ItemStack> fast = EntityRuntimeOps.FastItemMatcher.tryCompile(predStr);
            assertNotNull(fast, "Expected FastItemMatcher for: " + predStr);
            //? if >=26.4 {
            Predicate<ItemStack> vanilla = vanillaArg.parse(new com.mojang.brigadier.StringReader(predStr), parseCtx);
            //? } else {
            //Predicate<ItemStack> vanilla = vanillaArg.parse(new com.mojang.brigadier.StringReader(predStr));
            //? }
            for (ItemStack s : stacks) {
                assertEquals(vanilla.test(s), fast.test(s),
                        "Parity mismatch for pred='" + predStr + "' stack=" + s);
            }
        }

        assertNull(EntityRuntimeOps.FastItemMatcher.tryCompile("diamond_sword|iron_sword"));
        assertNull(EntityRuntimeOps.FastItemMatcher.tryCompile("*[count~2..8]"));

        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(env.level);
        Object linkedEntityObj = EntityRuntimeOps.linkConstPoolEntry(
                caches, new ItemCheckSpec(EntityRef.SELF, "hotbar.0", "*[custom_data~{quest:1b}]"));
        assertInstanceOf(EntityRuntimeOps.LinkedItemCheckSlot.class, linkedEntityObj);

        CapturingConnection conn = alloc(CapturingConnection.class);
        setField(conn, CapturingConnection.class, "sentPackets", new ArrayList<>());
        StubServerPlayer player = StubServerPlayer.create(env.level, "Alice", conn);
        player.getInventory().setItem(0, plainSword.copy());
        assertEquals(0, EntityRuntimeOps.checkEntityItemsSlot(env.level, player, 0, 64, 0, linkedEntityObj));
        player.getInventory().setItem(0, customSword.copy());
        assertEquals(1, EntityRuntimeOps.checkEntityItemsSlot(env.level, player, 0, 64, 0, linkedEntityObj));

        BlockPos chestPos = new BlockPos(5, 64, 5);
        SpyChest chest = new SpyChest(env.level, chestPos);
        env.level.blockEntities.put(chestPos, chest);
        Object linkedBlockObj = EntityRuntimeOps.linkConstPoolEntry(
                caches, new ItemCheckSpec(null, "container.0", "diamond_sword[custom_data~{quest:1b}]"));
        assertEquals(0, BlockRuntimeOps.checkBlockItemsSlot(env.level, 5, 64, 5, linkedBlockObj));
        chest.setItem(0, customSword.copy());
        assertEquals(1, BlockRuntimeOps.checkBlockItemsSlot(env.level, 5, 64, 5, linkedBlockObj));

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
        assertTrue(invokedMethods.contains("checkEntityItemsSlot"));
        assertTrue(invokedMethods.contains("checkBlockItemsSlot"));
    }

    @Test
    void reusableLootContextDirectEvalShortCircuitsCompositesAndPreservesParity() {
        Env env = newEnv();
        env.level.stubRaining = true;
        env.level.stubThundering = false;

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
                () -> new WeatherCheck(Optional.empty(), Optional.of(true)),
                () -> countingTrue
        ).build();
        assertFalse(ReusableCommandLootContext.evalFresh(env.level, null, 0, 64, 0, allShort, true));
        assertEquals(0, secondTermCalls.get());

        LootItemCondition anyShort = AnyOfCondition.anyOf(
                () -> new WeatherCheck(Optional.of(true), Optional.empty()),
                () -> countingTrue
        ).build();
        assertTrue(ReusableCommandLootContext.evalFresh(env.level, null, 0, 64, 0, anyShort, true));
        assertEquals(0, secondTermCalls.get());

        LootItemCondition inv = InvertedLootItemCondition.invert(
                () -> new WeatherCheck(Optional.of(true), Optional.empty())).build();
        assertFalse(ReusableCommandLootContext.evalFresh(env.level, null, 0, 64, 0, inv, false));
        assertTrue(PredicateRuntimeBridge.isNonRecursiveLeaf(inv));
        assertFalse(PredicateRuntimeBridge.isNonRecursiveLeaf(AllOfCondition.allOf(() -> countingTrue).build()));

        LocationCheck inOverworld = new LocationCheck(
                Optional.of(LocationPredicate.Builder.inDimension(Level.OVERWORLD).build()), BlockPos.ZERO);
        LocationCheck inNether = new LocationCheck(
                Optional.of(LocationPredicate.Builder.inDimension(Level.NETHER).build()), BlockPos.ZERO);
        LocationCheck emptyLoc = new LocationCheck(Optional.empty(), BlockPos.ZERO);
        assertTrue(ReusableCommandLootContext.evalFresh(env.level, null, 5, 64, 5, inOverworld, false));
        assertFalse(ReusableCommandLootContext.evalFresh(env.level, null, 5, 64, 5, inNether, false));
        assertTrue(ReusableCommandLootContext.evalFresh(env.level, null, 5, 64, 5, emptyLoc, false));

        //? if >=26.3 {
        LootItemFunction setSeven = SetItemCountFunction.setCount(Holder.direct(new ConstantValue(7))).build();
        //? } else {
        //LootItemFunction setSeven = SetItemCountFunction.setCount(ConstantValue.exactly(7)).build();
        //? }
        JitExecState st = new JitExecState();
        ItemStack s1 = ReusableCommandLootContext.applyModifier(
                st, env.level, null, 0, 64, 0, setSeven, new ItemStack(Items.APPLE, 1));
        assertEquals(7, s1.getCount());
        ItemStack s2 = ReusableCommandLootContext.applyModifierFresh(
                env.level, null, 0, 64, 0, setSeven, new ItemStack(Items.APPLE, 1));
        assertEquals(7, s2.getCount());
        st.releaseAll();
    }

    @Test
    void directNativeLeavesEffectGiveStopSoundAdvancementAndItemMatchVanillaParity() {
        Env env = newEnv();
        Identifier advId = Identifier.fromNamespaceAndPath("trackd", "hero_quest");
        Advancement adv = Advancement.Builder.advancement()
                .addCriterion("step_a", new Criterion<>(CriteriaTriggers.IMPOSSIBLE, new ImpossibleTrigger.TriggerInstance()))
                .addCriterion("step_b", new Criterion<>(CriteriaTriggers.IMPOSSIBLE, new ImpossibleTrigger.TriggerInstance()))
                .build(advId).value();
        AdvancementHolder advHolder = new AdvancementHolder(advId, adv);
        env.advManager.map.put(advId, advHolder);

        CommandDispatcher<CommandSourceStack> dispatcher = new CommandDispatcher<>();
        //? if >=26.4 {
        EffectCommands.register(dispatcher);
        StopSoundCommand.register(dispatcher);
        AdvancementCommands.register(dispatcher);
        ItemCommands.register(dispatcher);
        //? } else {
        //MappedRegistry<LootItemFunction> modReg = new MappedRegistry<>(Registries.ITEM_MODIFIER, Lifecycle.stable());
        //modReg.freeze();
        //HolderLookup.Provider cmdLookup = HolderLookup.Provider.create(
        //        Stream.concat(env.registries.listRegistries(), Stream.of(modReg)));
        //CommandBuildContext buildCtx = Commands.createValidationContext(cmdLookup);
        //EffectCommands.register(dispatcher, buildCtx);
        //StopSoundCommand.register(dispatcher);
        //AdvancementCommands.register(dispatcher);
        //ItemCommands.register(dispatcher, buildCtx);
        //? }

        CapturingConnection conn1 = alloc(CapturingConnection.class);
        setField(conn1, CapturingConnection.class, "sentPackets", new ArrayList<>());
        StubServerPlayer player1 = StubServerPlayer.create(env.level, "Hero", conn1);
        env.players.list.add(player1);
        env.level.stubPlayers.add(player1);
        env.level.entities.add(player1);

        //? if >=26.3 {
        net.minecraft.world.entity.Mob zombie = new net.minecraft.world.entity.Mob(EntityTypes.ZOMBIE, env.level) {
            @Override
            protected net.minecraft.world.entity.ai.navigation.PathNavigation createNavigation(Level level) { return null; }
            @Override
            protected void registerGoals() {}
        };
        //? } else {
        //net.minecraft.world.entity.Mob zombie = new net.minecraft.world.entity.Mob(EntityType.ZOMBIE, env.level) {
        //    @Override
        //    protected net.minecraft.world.entity.ai.navigation.PathNavigation createNavigation(Level level) { return null; }
        //    @Override
        //    protected void registerGoals() {}
        //};
        //? }
        zombie.addTag("boss");
        env.level.entities.add(zombie);

        CommandSourceStack silentCss = makeSource(env, player1, Vec3.ZERO, true);
        CommandSourceStack loudCss = makeSource(env, player1, Vec3.ZERO, false);

        //? if >=26.4 {
        MappedRegistry<Advancement> advReg = new MappedRegistry<>(Registries.ADVANCEMENT, Lifecycle.stable());
        advReg.register(ResourceKey.create(Registries.ADVANCEMENT, advId), adv, RegistrationInfo.BUILT_IN);
        advReg.freeze();
        MappedRegistry<LootItemFunction> modReg = new MappedRegistry<>(Registries.ITEM_MODIFIER, Lifecycle.stable());
        modReg.freeze();
        HolderLookup.Provider parseRegs = HolderLookup.Provider.create(
                Stream.concat(env.registries.listRegistries(), Stream.of(advReg, modReg)));
        Object parseSrc = new ParseContext.Simple(
                LevelBasedPermissionSet.GAMEMASTER, parseRegs,
                FeatureFlags.VANILLA_SET, ValidationWrapper.Provider.IMMEDIATE);
        //? } else {
        //Object parseSrc = silentCss;
        //? }

        JitExecState st = new JitExecState();

        // 1. effect give
        var effectAction = linkCommand(dispatcher, parseSrc,
                "effect give @e[type=zombie,tag=boss] minecraft:speed 10 1 true");
        assertNotNull(effectAction.directNativeLeaf());
        assertFalse(effectAction.directNativeLeaf().tryExecuteSilent(st, env.level, loudCss));
        assertTrue(effectAction.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(zombie.hasEffect(MobEffects.SPEED));
        assertEquals(200, zombie.getEffect(MobEffects.SPEED).getDuration());
        assertEquals(1, zombie.getEffect(MobEffects.SPEED).getAmplifier());

        var emptyEffect = linkCommand(dispatcher, parseSrc,
                "effect give @e[type=zombie,tag=nonexistent] minecraft:speed 5");
        assertTrue(emptyEffect.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        // 2. stopsound
        var stopAll = linkCommand(dispatcher, parseSrc, "stopsound @a");
        assertNotNull(stopAll.directNativeLeaf());
        assertFalse(stopAll.directNativeLeaf().tryExecuteSilent(st, env.level, loudCss));
        assertTrue(stopAll.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(1, conn1.sentPackets.size());
        ClientboundStopSoundPacket pkt1 = assertInstanceOf(ClientboundStopSoundPacket.class, conn1.sentPackets.get(0));
        assertNull(pkt1.getName());
        assertNull(pkt1.getSource());

        var stopSpec = linkCommand(dispatcher, parseSrc,
                "stopsound @s master minecraft:entity.player.levelup");
        assertTrue(stopSpec.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        ClientboundStopSoundPacket pkt2 = assertInstanceOf(ClientboundStopSoundPacket.class, conn1.sentPackets.get(1));
        assertEquals(SoundSource.MASTER, pkt2.getSource());
        assertEquals("minecraft:entity.player.levelup", String.valueOf(pkt2.getName()));

        // 3. advancement grant/revoke only
        var grantCrit = linkCommand(dispatcher, parseSrc, "advancement grant @s only trackd:hero_quest step_a");
        assertNotNull(grantCrit.directNativeLeaf());
        assertFalse(grantCrit.directNativeLeaf().tryExecuteSilent(st, env.level, loudCss));
        assertTrue(grantCrit.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertFalse(player1.getAdvancements().getOrStartProgress(advHolder).isDone());

        var grantBadCrit = linkCommand(dispatcher, parseSrc, "advancement grant @s only trackd:hero_quest nope");
        assertTrue(grantBadCrit.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        var grantAll = linkCommand(dispatcher, parseSrc, "advancement grant @s only trackd:hero_quest");
        assertTrue(grantAll.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(player1.getAdvancements().getOrStartProgress(advHolder).isDone());

        assertTrue(grantAll.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        var revokeAll = linkCommand(dispatcher, parseSrc, "advancement revoke @s only trackd:hero_quest");
        assertTrue(revokeAll.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertFalse(player1.getAdvancements().getOrStartProgress(advHolder).hasProgress());

        // 4. item replace & item modify
        BlockPos chestPos = new BlockPos(0, 64, 0);
        SpyChest chest = new SpyChest(env.level, chestPos);
        env.level.blockEntities.put(chestPos, chest);

        var repWith = linkCommand(dispatcher, parseSrc, "item replace entity @s hotbar.0 with minecraft:diamond 5");
        assertNotNull(repWith.directNativeLeaf());
        assertFalse(repWith.directNativeLeaf().tryExecuteSilent(st, env.level, loudCss));
        assertTrue(repWith.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertEquals(5, player1.getInventory().getItem(0).getCount());

        var repOversized = linkCommand(dispatcher, parseSrc,
                "item replace entity @s hotbar.1 with minecraft:diamond_sword[max_stack_size=1] 2");
        assertTrue(repOversized.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        var entToEnt = linkCommand(dispatcher, parseSrc,
                "item replace entity @s hotbar.1 from entity @s hotbar.0");
        assertNotNull(entToEnt.directNativeLeaf());
        assertTrue(entToEnt.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(5, player1.getInventory().getItem(1).getCount());

        var entToBlk = linkCommand(dispatcher, parseSrc,
                "item replace block 0 64 0 container.0 from entity @s hotbar.0");
        assertNotNull(entToBlk.directNativeLeaf());
        assertTrue(entToBlk.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(5, chest.getItem(0).getCount());

        var blkToEnt = linkCommand(dispatcher, parseSrc,
                "item replace entity @s hotbar.2 from block 0 64 0 container.0");
        assertNotNull(blkToEnt.directNativeLeaf());
        assertTrue(blkToEnt.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(5, player1.getInventory().getItem(2).getCount());

        var blkToBlk = linkCommand(dispatcher, parseSrc,
                "item replace block 0 64 0 container.1 from block 0 64 0 container.0");
        assertNotNull(blkToBlk.directNativeLeaf());
        assertTrue(blkToBlk.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(5, chest.getItem(1).getCount());

        var badBlk = linkCommand(dispatcher, parseSrc,
                "item replace block 99 64 99 container.0 with minecraft:stone 1");
        assertTrue(badBlk.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        //? if >=26.3 {
        String modEntCmd = "item modify entity @s hotbar.0 {type:\"minecraft:set_count\",count:12}";
        String modBlkCmd = "item modify block 0 64 0 container.0 {type:\"minecraft:set_count\",count:9}";
        //? } else {
        //String modEntCmd = "item modify entity @s hotbar.0 {function:\"minecraft:set_count\",count:12}";
        //String modBlkCmd = "item modify block 0 64 0 container.0 {function:\"minecraft:set_count\",count:9}";
        //? }
        var modEnt = linkCommand(dispatcher, parseSrc, modEntCmd);
        assertNotNull(modEnt.directNativeLeaf());
        assertTrue(modEnt.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(12, player1.getInventory().getItem(0).getCount());

        var modBlk = linkCommand(dispatcher, parseSrc, modBlkCmd);
        assertNotNull(modBlk.directNativeLeaf());
        assertTrue(modBlk.directNativeLeaf().tryExecuteSilent(st, env.level, silentCss));
        assertTrue(st.lastSuccess);
        assertEquals(9, chest.getItem(0).getCount());

        st.releaseAll();
    }
}
