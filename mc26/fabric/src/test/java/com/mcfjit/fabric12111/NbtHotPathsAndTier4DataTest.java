package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorEntityCustomData;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
//? if >=26.3 {
import net.minecraft.advancements.predicates.NbtPredicate;
//? } else {
//import net.minecraft.advancements.criterion.NbtPredicate;
//? }
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.data.DataCommands;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? } else {
//import net.minecraft.world.entity.EntityType;
//? }
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
//? if >=26.4 {
import net.minecraft.commands.ParseBox;
import net.minecraft.commands.ParseContext;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies all new NBT &amp; Tier-4 Data hot-path optimizations in {@code mc26/fabric} across MC 26.1.2–26.4.1.
 */
class NbtHotPathsAndTier4DataTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var defaultItemComps = net.minecraft.core.component.DataComponentMap.builder()
                .set(DataComponents.MAX_STACK_SIZE, 64)
                .build();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(defaultItemComps);
            }
        });
        Field f = Unsafe.class.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        UNSAFE = (Unsafe) f.get(null);
        TurboConfig.setAllEnabled(true);
    }

    @SuppressWarnings("unchecked")
    private static <T> T alloc(Class<T> cls) {
        try {
            return (T) UNSAFE.allocateInstance(cls);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static void setField(Object target, Class<?> owner, String name, Object val) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, val);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, Class<?> owner, String name) {
        try {
            Field f = owner.getDeclaredField(name);
            f.setAccessible(true);
            return (T) f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    static final class MapCommandStorage extends CommandStorage {
        final Map<Identifier, CompoundTag> map = new HashMap<>();
        MapCommandStorage() { super(null); }
        @Override public CompoundTag get(Identifier id) {
            return map.getOrDefault(id, new CompoundTag());
        }
        @Override public void set(Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
    }

    static final class StubServer extends net.minecraft.server.dedicated.DedicatedServer {
        MapCommandStorage storage;
        RegistryAccess registries;
        StubServer() {
            //? if >=26.3 {
            super(null, null, null, null, null, null, null, null, null, null);
            //? } else {
            //super(null, null, null, null, null, null, null, null);
            //? }
        }
        @Override public CommandStorage getCommandStorage() { return storage; }
        @Override public RegistryAccess.Frozen registryAccess() { return registries.freeze(); }
    }

    static final class StubLevel extends ServerLevel {
        StubServer srv;
        final Map<BlockPos, BlockEntity> blockEntities = new HashMap<>();
        final Map<BlockPos, BlockState> blockStates = new HashMap<>();
        AtomicInteger nextEntityId;
        int sendBlockUpdatedCalls = 0;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public RegistryAccess registryAccess() { return srv.registries; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public boolean hasChunk(int cx, int cz) { return true; }
        @Override public int getMinY() { return -64; }
        @Override public int getHeight() { return 384; }
        @Override public boolean isOutsideBuildHeight(int y) { return y < -64 || y >= 320; }
        @Override public boolean isOutsideBuildHeight(BlockPos pos) { return pos.getY() < -64 || pos.getY() >= 320; }
        @Override public BlockEntity getBlockEntity(BlockPos pos) { return blockEntities.get(pos.immutable()); }
        @Override public BlockState getBlockState(BlockPos pos) {
            return blockStates.getOrDefault(pos.immutable(), Blocks.AIR.defaultBlockState());
        }
        @Override public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {
            sendBlockUpdatedCalls++;
        }
        @Override public void blockEntityChanged(BlockPos pos) {}
        @Override public void updateNeighbourForOutputSignal(BlockPos pos, net.minecraft.world.level.block.Block block) {}
        @Override public void scheduleTick(BlockPos pos, net.minecraft.world.level.block.Block block, int delay) {}
        @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
            return net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS;
        }
        //? if >=26.3 {
        @Override public int getNextEntityId() { return nextEntityId.incrementAndGet(); }
        //? }
    }

    private static StubLevel makeLevel() {
        StubServer srv = alloc(StubServer.class);
        srv.storage = alloc(MapCommandStorage.class);
        setField(srv.storage, MapCommandStorage.class, "map", new HashMap<>());
        srv.registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        StubLevel lvl = alloc(StubLevel.class);
        lvl.srv = srv;
        lvl.nextEntityId = new AtomicInteger(100);
        setField(lvl, StubLevel.class, "blockEntities", new HashMap<>());
        setField(lvl, StubLevel.class, "blockStates", new HashMap<>());
        return lvl;
    }

    private static CommandSourceStack makeSource(StubLevel level, boolean silent, List<Component> feedback) {
        CommandSource sink = new CommandSource() {
            @Override public void sendSystemMessage(Component msg) { feedback.add(msg); }
            @Override public boolean acceptsSuccess() { return true; }
            @Override public boolean acceptsFailure() { return true; }
            @Override public boolean shouldInformAdmins() { return false; }
        };
        //? if >=26.3 {
        CommandSourceStack css = new CommandSourceStack(
                sink, Vec3.ZERO, Vec2.ZERO, level,
                LevelBasedPermissionSet.OWNER, Component.literal("Test"), level.srv);
        //? } else {
        //CommandSourceStack css = new CommandSourceStack(
        //        sink, Vec3.ZERO, Vec2.ZERO, level,
        //        LevelBasedPermissionSet.OWNER, "Test", Component.literal("Test"), level.srv, null);
        //? }
        return silent ? css.withSuppressedOutput() : css;
    }

    private static ContextChain<CommandSourceStack> parseToChain(
            CommandDispatcher<CommandSourceStack> disp, CommandSourceStack css, String cmd
    ) throws Exception {
        //? if >=26.4 {
        ParseBox box = ParseBox.fromFullTree(disp);
        ParseContext pc = new ParseContext() {
            @Override public net.minecraft.server.permissions.PermissionSet permissions() {
                return LevelBasedPermissionSet.OWNER;
            }
            @Override public net.minecraft.core.HolderGetter.Provider holderGetters() {
                return css.getLevel().registryAccess();
            }
            @Override public net.minecraft.world.flag.FeatureFlagSet enabledFeatures() {
                return net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS;
            }
            @Override
            public <T extends net.minecraft.world.level.storage.loot.Validatable>
            net.minecraft.commands.arguments.ValidationWrapper<T> getOrCreateValidationWrapper(
                    net.minecraft.core.Holder<T> holder,
                    net.minecraft.util.context.ContextKeySet keySet
            ) {
                throw new UnsupportedOperationException("Not needed for DataCommands storage tests");
            }
        };
        ParseBox.Result parsed = box.parse(cmd, pc);
        ContextChain<CommandSourceStack> chain = parsed.unpack();
        if (chain == null) {
            throw new AssertionError("Failed to parse: " + cmd);
        }
        return chain;
        //? } else {
        //ParseResults<CommandSourceStack> parsed = disp.parse(cmd, css);
        //return ContextChain.tryFlatten(parsed.getContext().build(cmd))
        //        .orElseThrow(() -> new AssertionError("Failed to parse: " + cmd));
        //? }
    }

    private static void setEntityDataCompound(Entity entity, CompoundTag data) {
        setField(entity, Entity.class, "customData", CustomData.of(data));
    }

    private static CompoundTag vanillaSaveWithoutId(Entity entity) {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        return out.buildResult();
    }

    @Test
    void entityDataKeyComplexPathsExistsCountGetAndExtractMacroArgsZeroSave() throws Exception {
        StubLevel level = makeLevel();
        SpyMarker marker = new SpyMarker(level);
        setEntityDataCompound(marker, NbtRuntimeOps.parseCompoundTag(
                "{first:{mob:\"zombie\",hp:20,meta:{tier:3}},"
                        + "mobs:[{id:1,v:10},{id:2,v:20},{id:1,v:30}]}"));
        marker.addAdditionalSaveCalls.set(0);

        assertTrue(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data"), null, List.of()));
        assertTrue(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.mob"), null, List.of()));
        assertFalse(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.missing"), null, List.of()));
        assertTrue(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.mobs[{id:1}].v"), null, List.of()));
        assertEquals(2, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.mobs[{id:1}].v"), null, List.of()));
        assertEquals(3, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.mobs[]"), null, List.of()));

        assertTrue(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("{data:{first:{mob:\"zombie\"}}}"), null, List.of()));
        assertEquals(1, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("{data:{first:{mob:\"zombie\"}}}"), null, List.of()));
        assertFalse(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("{data:{first:{mob:\"skeleton\"}}}"), null, List.of()));
        assertEquals(0, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("{data:{first:{mob:\"skeleton\"}}}"), null, List.of()));
        assertEquals(2, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("{data:{first:{mob:\"zombie\"}}}.data.mobs[{id:1}]"), null, List.of()));

        assertTrue(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.tryParseTemplate("data.$(k).mob"), new Object[]{"first"}, List.of("k")));
        assertEquals(1, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.tryParseTemplate("data.$(k).mob"), new Object[]{"first"}, List.of("k")));

        JitExecState st = new JitExecState();
        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.hp"), true, 10.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(200, st.lastResult);

        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.mobs[{id:2}].v"), false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(20, st.lastResult);

        Tag extracted = NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.FromEntity(EntityRef.SELF, CompiledPath.parse("data.first")),
                level, marker, 0, 0, 0, null, List.of());
        assertInstanceOf(CompoundTag.class, extracted);
        ((CompoundTag) extracted).putInt("hp", 9999);
        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.hp"), false, Double.NaN, null, List.of());
        assertEquals(20, st.lastResult);

        SemanticToCfgLowerer.MacroCallDesc desc = new SemanticToCfgLowerer.MacroCallDesc(
                ResourceId.parse("test:callee"),
                List.of(),
                List.of(),
                null, null,
                EntityRef.SELF, CompiledPath.parse("data.first"),
                List.of("mob", "hp", "meta"),
                false,
                null, null,
                false);
        Object[] args = CommandDispatchRuntimeOps.extractMacroArgs(
                level, marker, 0, 0, 0, desc, null, null, List.of());
        assertEquals("zombie", args[0]);
        assertEquals(20, args[1]);
        assertInstanceOf(CompoundTag.class, args[2]);
        ((CompoundTag) args[2]).putInt("tier", 999);
        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.meta.tier"), false, Double.NaN, null, List.of());
        assertEquals(3, st.lastResult);

        assertEquals(0, marker.addAdditionalSaveCalls.get());
    }

    @Test
    void genericDataComponentFastReadAndExistsMatchVanillaBitForBit() throws Exception {
        StubLevel level = makeLevel();
        SpyPlayer player = new SpyPlayer(level, new GameProfile(UUID.randomUUID(), "CompTester"));

        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.set(DataComponents.DAMAGE, 17);
        sword.set(DataComponents.CUSTOM_NAME, Component.literal("Excalibur"));
        sword.remove(DataComponents.MAX_DAMAGE);
        sword.set(DataComponents.MINIMUM_ATTACK_CHARGE, 0.75f);
        player.getInventory().setItem(0, sword);

        ItemStack helmet = new ItemStack(Items.IRON_HELMET);
        helmet.set(DataComponents.DAMAGE, 9);
        player.setItemSlot(EquipmentSlot.HEAD, helmet);

        CompoundTag vanillaFull = NbtPredicate.getEntityTagToCompare(player);
        player.addAdditionalSaveCalls.set(0);

        List<String> paths = List.of(
                "SelectedItem.components.\"minecraft:damage\"",
                "SelectedItem.components.\"minecraft:custom_name\"",
                "SelectedItem.components.\"!minecraft:max_damage\"",
                "SelectedItem.components.\"minecraft:unbreakable\"",
                "SelectedItem.components.\"minecraft:minimum_attack_charge\"",
                "equipment.head.components.\"minecraft:damage\"",
                "equipment.head.components.\"minecraft:unbreakable\""
        );

        JitExecState st = new JitExecState();
        for (String raw : paths) {
            CompiledPath cp = CompiledPath.parse(raw);
            NbtPathArgument.NbtPath vp = NbtPathArgument.NbtPath.of(raw);
            int vanillaCount = vp.countMatching(vanillaFull);
            boolean vanillaExists = vanillaCount > 0;

            assertEquals(vanillaExists, EntityRuntimeOps.entityDataExists(level, player, 0, 0, 0,
                    EntityRef.SELF, cp, null, List.of()), "entityDataExists mismatch for " + raw);
            assertEquals(vanillaCount, EntityRuntimeOps.entityDataCount(level, player, 0, 0, 0,
                    EntityRef.SELF, cp, null, List.of()), "entityDataCount mismatch for " + raw);

            Tag actualTag = NbtRuntimeOps.evalMcNbtExpr(
                    new NbtValueExpr.FromEntity(EntityRef.SELF, cp),
                    level, player, 0, 0, 0, null, List.of());
            List<Tag> vanillaTags;
            try { vanillaTags = vp.get(vanillaFull); } catch (Exception e) { vanillaTags = List.of(); }
            Tag expectedTag = vanillaTags.isEmpty() ? null : vanillaTags.get(0);
            assertEquals(expectedTag, actualTag, "evalMcNbtExpr value mismatch for " + raw);

            NbtRuntimeOps.entityDataGetPath(st, level, player, 0, 0, 0, EntityRef.SELF, cp, false, Double.NaN, null, List.of());
            assertEquals(expectedTag != null, st.lastSuccess, "entityDataGetPath mismatch for " + raw);
        }

        NbtRuntimeOps.entityDataGetPath(st, level, player, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("SelectedItem.components.\"minecraft:minimum_attack_charge\""),
                true, 100.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(75, st.lastResult);

        assertEquals(0, player.addAdditionalSaveCalls.get());

        assertFalse(EntityRuntimeOps.entityDataExists(level, player, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("SelectedItem.components.damage"), null, List.of()));

        ItemEntity itemEnt = new ItemEntity(/*? if >=26.3 {*/ EntityTypes.ITEM /*?} else {*/ /*EntityType.ITEM*/ /*?}*/, level);
        ItemStack pick = new ItemStack(Items.GOLDEN_PICKAXE);
        pick.set(DataComponents.DAMAGE, 5);
        itemEnt.setItem(pick);
        assertTrue(EntityRuntimeOps.entityDataExists(level, itemEnt, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("Item.components.\"minecraft:damage\""), null, List.of()));
        assertEquals(IntTag.valueOf(5), NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.FromEntity(EntityRef.SELF, CompiledPath.parse("Item.components.\"minecraft:damage\"")),
                level, itemEnt, 0, 0, 0, null, List.of()));

        BlockPos pos = new BlockPos(3, 64, 3);
        BarrelBlockEntity barrel = new BarrelBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(level);
        barrel.setItem(0, sword.copy());
        level.blockEntities.put(pos, barrel);
        level.blockStates.put(pos, Blocks.BARREL.defaultBlockState());

        assertEquals(1, BlockRuntimeOps.blockDataExists(level, 3, 64, 3,
                CompiledPath.parse("Items[{Slot:0b}].components.\"minecraft:damage\"")));
        assertEquals(0, BlockRuntimeOps.blockDataExists(level, 3, 64, 3,
                CompiledPath.parse("Items[{Slot:0b}].components.\"minecraft:unbreakable\"")));
        NbtRuntimeOps.blockDataGet(st, level, 3, 64, 3,
                CompiledPath.parse("Items[{Slot:0b}].components.\"minecraft:damage\""), false, Double.NaN);
        assertTrue(st.lastSuccess);
        assertEquals(17, st.lastResult);
    }

    @Test
    void removeItemsParityBarrelVsShulkerAndDirectEntityRemove() {
        StubLevel level = makeLevel();
        JitExecState st = new JitExecState();

        BlockPos barrelPos = new BlockPos(5, 64, 5);
        BarrelBlockEntity barrel = new BarrelBlockEntity(barrelPos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(level);
        level.blockEntities.put(barrelPos, barrel);
        level.blockStates.put(barrelPos, Blocks.BARREL.defaultBlockState());

        assertEquals(1, BlockRuntimeOps.blockDataExists(level, 5, 64, 5, CompiledPath.parse("Items")));
        NbtRuntimeOps.blockDataRemove(st, level, 5, 64, 5, CompiledPath.parse("Items"));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);

        barrel.setItem(0, new ItemStack(Items.DIAMOND, 5));
        int updatesBefore = level.sendBlockUpdatedCalls;
        NbtRuntimeOps.blockDataRemove(st, level, 5, 64, 5, CompiledPath.parse("Items"));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(barrel.isEmpty());
        assertEquals(updatesBefore + 1, level.sendBlockUpdatedCalls);

        BlockPos shulkerPos = new BlockPos(6, 64, 6);
        ShulkerBoxBlockEntity shulker = new ShulkerBoxBlockEntity(shulkerPos, Blocks.SHULKER_BOX.defaultBlockState());
        shulker.setLevel(level);
        level.blockEntities.put(shulkerPos, shulker);
        level.blockStates.put(shulkerPos, Blocks.SHULKER_BOX.defaultBlockState());

        assertEquals(0, BlockRuntimeOps.blockDataExists(level, 6, 64, 6, CompiledPath.parse("Items")));
        NbtRuntimeOps.blockDataRemove(st, level, 6, 64, 6, CompiledPath.parse("Items"));
        assertFalse(st.lastSuccess);
        assertEquals(0, st.lastResult);

        shulker.setItem(0, new ItemStack(Items.GOLD_INGOT, 2));
        assertEquals(1, BlockRuntimeOps.blockDataExists(level, 6, 64, 6, CompiledPath.parse("Items")));
        NbtRuntimeOps.blockDataRemove(st, level, 6, 64, 6, CompiledPath.parse("Items"));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(shulker.isEmpty());

        TestMob zombie = new TestMob(level);
        zombie.setNoGravity(true);
        zombie.setSilent(true);
        zombie.setGlowingTag(true);
        zombie.setNoAi(true);
        zombie.setCustomName(Component.literal("Boss"));
        zombie.setCustomNameVisible(true);

        for (String key : List.of("NoGravity", "Silent", "Glowing", "NoAI", "CustomName", "CustomNameVisible")) {
            NbtRuntimeOps.entityDataRemovePath(st, level, zombie, 0, 0, 0, EntityRef.SELF,
                    CompiledPath.parse(key), null, List.of());
            assertTrue(st.lastSuccess);
            assertEquals(1, st.lastResult);

            NbtRuntimeOps.entityDataRemovePath(st, level, zombie, 0, 0, 0, EntityRef.SELF,
                    CompiledPath.parse(key), null, List.of());
            assertFalse(st.lastSuccess);
            assertEquals(0, st.lastResult);
        }
        assertFalse(zombie.isNoGravity());
        assertFalse(zombie.isSilent());
        assertFalse(zombie.hasGlowingTag());
        assertFalse(zombie.isNoAi());
        assertNull(zombie.getCustomName());
        assertFalse(zombie.isCustomNameVisible());
    }

    @Test
    void parsedPathCacheAndDataCommandsStorageNativeLeavesMatchVanillaBitForBit() throws Exception {
        var parsedPath = new NbtPathPackratGrammar.ParsedNbtPath(
                List.of(new NbtPathPackratGrammar.PathSegment.FieldKey("a", false),
                        new NbtPathPackratGrammar.PathSegment.FieldKey("b", false)));
        NbtPathArgument.NbtPath p1 = NbtRuntimeOps.parsedPathToMcNbtPath(parsedPath, "a.b");
        NbtPathArgument.NbtPath p2 = NbtRuntimeOps.parsedPathToMcNbtPath(parsedPath, "a.b");
        assertNotNull(p1);
        assertSame(p1, p2);

        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        //? if >=26.3 && <26.4 {
        //DataCommands.register(disp, net.minecraft.commands.CommandBuildContext.simple(
        //        RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY),
        //        net.minecraft.world.flag.FeatureFlags.DEFAULT_FLAGS));
        //? } else {
        DataCommands.register(disp);
        //? }

        List<String> commands = List.of(
                "data modify storage test:dst a.b set value 42",
                "data modify storage test:dst a.b set value 42",
                "data modify storage test:dst a.b set from storage test:src does.not.exist",
                "data modify storage test:dst copied set from storage test:src nested",
                "data modify storage test:dst arr append from storage test:src items[]",
                "data modify storage test:dst arr prepend value 0",
                "data modify storage test:dst arr insert 1 value 99",
                "data modify storage test:dst obj merge from storage test:src patch",
                "data modify storage test:dst obj merge from storage test:src patch",
                "data modify storage test:self sub merge from storage test:self",
                "data merge storage test:dst {m1:1,m2:\"ok\"}",
                "data merge storage test:dst {m1:1,m2:\"ok\"}",
                "data get storage test:dst",
                "data get storage test:dst a.b",
                "data get storage test:dst a.b 2.5",
                "data get storage test:dst no_such_key",
                "data get storage test:dst arr[]",
                "data remove storage test:dst a.b",
                "data remove storage test:dst a.b",
                "data remove storage test:dst arr[]"
        );

        StubLevel vanillaLevel = makeLevel();
        StubLevel directLevel = makeLevel();
        StubLevel bpLevel = makeLevel();
        seedTestStorages(vanillaLevel);
        seedTestStorages(directLevel);
        seedTestStorages(bpLevel);

        CommandSourceStack vCss = makeSource(vanillaLevel, true, new ArrayList<>());
        CommandSourceStack dCss = makeSource(directLevel, true, new ArrayList<>());
        CommandSourceStack bCss = makeSource(bpLevel, true, new ArrayList<>());

        JitExecState dState = new JitExecState();
        JitExecState bState = new JitExecState();

        for (String cmd : commands) {
            ContextChain<CommandSourceStack> vChain = parseToChain(disp, vCss, cmd);
            boolean vSuccess;
            int vResult;
            try {
                CommandContext<CommandSourceStack> vBound = vChain.getTopContext().copyFor(vCss);
                vResult = vChain.getTopContext().getCommand().run(vBound);
                vSuccess = true;
            } catch (Exception ex) {
                vSuccess = false;
                vResult = 0;
            }

            ContextChain<CommandSourceStack> dChain = parseToChain(disp, dCss, cmd);
            CommandDispatchRuntimeOps.LinkedVanillaAction la = new CommandDispatchRuntimeOps.LinkedVanillaAction(
                    new VanillaCommandPayload(null, dChain, cmd, false));
            assertNotNull(la.meta.directNativeLeaf, "DirectNativeLeaf must match storage command: " + cmd);
            assertTrue(la.meta.directNativeLeaf.tryExecuteSilent(dState, directLevel, dCss));
            assertEquals(vSuccess, dState.lastSuccess, "DirectNativeLeaf lastSuccess mismatch on: " + cmd);
            assertEquals(vResult, dState.lastResult, "DirectNativeLeaf lastResult mismatch on: " + cmd);

            CommandContext<CommandSourceStack> bTop = parseToChain(disp, bCss, cmd).getTopContext();
            CommandDispatchRuntimeOps.BlueprintNativeLeaf bpLeaf =
                    CommandDispatchRuntimeOps.tryBuildDataStorageBlueprintLeaf(bTop);
            assertNotNull(bpLeaf, "BlueprintNativeLeaf must match storage command: " + cmd);
            assertTrue(bpLeaf.tryExecuteSilent(bState, bpLevel, bCss, bTop));
            assertEquals(vSuccess, bState.lastSuccess, "BlueprintNativeLeaf lastSuccess mismatch on: " + cmd);
            assertEquals(vResult, bState.lastResult, "BlueprintNativeLeaf lastResult mismatch on: " + cmd);

            assertEquals(vanillaLevel.srv.storage.map, directLevel.srv.storage.map,
                    "DirectNativeLeaf storage state diverged after: " + cmd);
            assertEquals(vanillaLevel.srv.storage.map, bpLevel.srv.storage.map,
                    "BlueprintNativeLeaf storage state diverged after: " + cmd);
        }

        CommandSourceStack loudCss = makeSource(directLevel, false, new ArrayList<>());
        String sampleCmd = "data modify storage test:dst loud set value 1";
        ContextChain<CommandSourceStack> loudChain = parseToChain(disp, loudCss, sampleCmd);
        CommandDispatchRuntimeOps.LinkedVanillaAction loudLa = new CommandDispatchRuntimeOps.LinkedVanillaAction(
                new VanillaCommandPayload(null, loudChain, sampleCmd, false));
        assertNotNull(loudLa.meta.directNativeLeaf);
        assertFalse(loudLa.meta.directNativeLeaf.tryExecuteSilent(dState, directLevel, loudCss));

        CommandDispatchRuntimeOps.BlueprintNativeLeaf loudBp =
                CommandDispatchRuntimeOps.tryBuildDataStorageBlueprintLeaf(loudChain.getTopContext());
        assertNotNull(loudBp);
        assertFalse(loudBp.tryExecuteSilent(bState, bpLevel, loudCss, loudChain.getTopContext()));
    }

    private static void seedTestStorages(StubLevel level) throws Exception {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        level.srv.storage.set(caches.parseMcIdCached("test:src"),
                NbtRuntimeOps.parseCompoundTag("{nested:{k:1},items:[10,20,30],patch:{p:1,q:2}}"));
        level.srv.storage.set(caches.parseMcIdCached("test:dst"),
                NbtRuntimeOps.parseCompoundTag("{obj:{p:0},arr:[]}"));
        level.srv.storage.set(caches.parseMcIdCached("test:self"),
                NbtRuntimeOps.parseCompoundTag("{x:1,sub:{a:2}}"));
    }

    static final class SpyMarker extends Marker implements AccessorEntityCustomData {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyMarker(Level level) {
            super(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, level);
        }

        @Override public CustomData dpturbo$getCustomData() { return getField(this, Entity.class, "customData"); }
        @Override public void dpturbo$setCustomData(CustomData cd) { setField(this, Entity.class, "customData", cd); }

        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
    }

    static final class TestMob extends Mob {
        TestMob(Level level) {
            super(/*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/, level);
        }

        @Override protected PathNavigation createNavigation(Level level) { return null; }
        @Override protected void registerGoals() {}
    }

    static final class SpyPlayer extends Player {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyPlayer(Level level, GameProfile profile) {
            super(level, profile);
        }

        @Override public GameType gameMode() { return GameType.SURVIVAL; }
        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
    }
}
