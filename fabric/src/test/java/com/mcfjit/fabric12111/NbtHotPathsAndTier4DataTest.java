package com.mcfjit.fabric12111;

import com.mcfjit.frontend.VanillaCommandPayload;
import com.mcfjit.frontend.packrat.grammar.NbtPathPackratGrammar;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorEntityCustomData;
import com.mcfjit.turbo.mixin.AccessorMarkerData;
import com.mojang.authlib.GameProfile;
import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.ParseResults;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.context.ContextChain;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.*;
import net.minecraft.network.chat.Component;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.commands.data.DataCommands;
import net.minecraft.server.level.ServerLevel;
//? if >=1.21.11 {
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.entity.monster.zombie.Zombie;
//? } else {
//import net.minecraft.world.entity.monster.Zombie;
//? }
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.CommandStorage;
import net.minecraft.world.phys.Vec2;
import net.minecraft.world.phys.Vec3;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
//? }
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies all new NBT &amp; Tier-4 Data hot-path optimizations in {@code fabric} across MC 1.20.4–1.21.11:
 * <ol>
 *   <li>Direct {@code "data"} ({@code Marker.data} / {@code Entity.customData}) complex reads,
 *       root {@code FilteredCompound} ({@code {data:{...}}}), {@code entityDataExists}/{@code entityDataCount},
 *       and {@link CommandDispatchRuntimeOps#extractMacroArgs} with zero {@code saveWithoutId} and zero aliasing.</li>
 *   <li>Generic non-{@code custom_data} DataComponent fast read/exists/count on {@code SelectedItem},
 *       {@code equipment.<slot>}, {@code Item}, and container {@code Items[{Slot:Nb}]}.</li>
 *   <li>{@code REMOVE Items} Vanilla parity on {@link BarrelBlockEntity} ({@code saveIfEmpty=true})
 *       vs {@link ShulkerBoxBlockEntity} ({@code saveIfEmpty=false}), plus direct entity {@code REMOVE}.</li>
 *   <li>{@link NbtRuntimeOps#parsedPathToMcNbtPath} cache hit identity + zero-exception
 *       {@code DataCommands} storage native fast path (both {@code DirectNativeLeaf} and
 *       {@code BlueprintNativeLeaf}) verified 100% bit-for-bit against Vanilla {@link DataCommands}.</li>
 * </ol>
 */
class NbtHotPathsAndTier4DataTest {

    private static Unsafe UNSAFE;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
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
        final Map<net.minecraft.resources.Identifier, CompoundTag> map = new HashMap<>();
        MapCommandStorage() { super(null); }
        @Override public CompoundTag get(net.minecraft.resources.Identifier id) {
            return map.getOrDefault(id, new CompoundTag());
        }
        @Override public void set(net.minecraft.resources.Identifier id, CompoundTag tag) {
            map.put(id, tag);
        }
    }

    static final class StubServer extends net.minecraft.server.dedicated.DedicatedServer {
        MapCommandStorage storage;
        RegistryAccess registries;
        StubServer() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, null);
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
        int sendBlockUpdatedCalls = 0;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }
        @Override public MinecraftServer getServer() { return srv; }
        @Override public RegistryAccess registryAccess() { return srv.registries; }
        @Override public boolean isLoaded(BlockPos pos) { return true; }
        @Override public boolean hasChunk(int cx, int cz) { return true; }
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
    }

    private static StubLevel makeLevel() {
        StubServer srv = alloc(StubServer.class);
        srv.storage = alloc(MapCommandStorage.class);
        setField(srv.storage, MapCommandStorage.class, "map", new HashMap<>());
        srv.registries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        StubLevel lvl = alloc(StubLevel.class);
        lvl.srv = srv;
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
        CommandSourceStack css = new CommandSourceStack(
                sink, Vec3.ZERO, Vec2.ZERO, level,
                //? if >=1.21.11 {
                LevelBasedPermissionSet.OWNER,
                //? } else {
                //4,
                //? }
                "Test", Component.literal("Test"), level.srv, null);
        return silent ? css.withSuppressedOutput() : css;
    }

    private static void setEntityDataCompound(Entity entity, CompoundTag data) {
        //? if >=1.21.6 {
        setField(entity, Entity.class, "customData", CustomData.of(data));
        //? } else {
        //if (entity instanceof Marker) {
        //    setField(entity, Marker.class, "data", data.copy());
        //}
        //? }
    }

    private static CompoundTag vanillaSaveWithoutId(Entity entity) {
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        return out.buildResult();
        //? } else {
        //return entity.saveWithoutId(new CompoundTag());
        //? }
    }

    // -------------------------------------------------------------------------
    // 1. Direct "data" paths (complex, root FilteredCompound, dynamic, extractMacroArgs)
    // -------------------------------------------------------------------------

    @Test
    void entityDataKeyComplexPathsExistsCountGetAndExtractMacroArgsZeroSave() throws Exception {
        StubLevel level = makeLevel();
        SpyMarker marker = new SpyMarker(level);
        CompoundTag data = NbtRuntimeOps.parseCompoundTag(
                "{first:{mob:\"zombie\",hp:20,meta:{tier:3}},"
                        + "mobs:[{id:1,v:10},{id:2,v:20},{id:1,v:30}]}");
        setEntityDataCompound(marker, data);
        marker.addAdditionalSaveCalls.set(0);

        // Simple & complex exists + count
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

        // Root FilteredCompound {data:{first:{mob:"zombie"}}} & chained {data:{...}}.data.mobs[{id:1}]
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

        // Dynamic segment on data.$(k)
        assertTrue(EntityRuntimeOps.entityDataExists(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.tryParseTemplate("data.$(k).mob"), new Object[]{"first"}, List.of("k")));
        assertEquals(1, EntityRuntimeOps.entityDataCount(level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.tryParseTemplate("data.$(k).mob"), new Object[]{"first"}, List.of("k")));

        // entityDataGetPath on data.first.hp & data.mobs[{id:2}].v
        JitExecState st = new JitExecState();
        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.hp"), true, 10.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(200, st.lastResult);

        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.mobs[{id:2}].v"), false, Double.NaN, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(20, st.lastResult);

        // evalMcNbtExpr(FromEntity) returns defensive copy when copyMutable=true (no live aliasing!)
        Tag extracted = NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.FromEntity(EntityRef.SELF, CompiledPath.parse("data.first")),
                level, marker, 0, 0, 0, null, List.of());
        assertInstanceOf(CompoundTag.class, extracted);
        ((CompoundTag) extracted).putInt("hp", 9999);
        NbtRuntimeOps.entityDataGetPath(st, level, marker, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("data.first.hp"), false, Double.NaN, null, List.of());
        assertEquals(20, st.lastResult, "Mutating evalMcNbtExpr result must not alias live entity custom data");

        // extractMacroArgs with entity @s data.first -> zero saveWithoutId AND defensive copy on mutable arg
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
        assertEquals(3, st.lastResult, "Mutating extracted macro CompoundTag arg must not alias live entity data");

        assertEquals(0, marker.addAdditionalSaveCalls.get(),
                "ALL 'data' reads (exists/count/get/eval/extractMacroArgs) must invoke ZERO saveWithoutId calls");
    }

    // -------------------------------------------------------------------------
    // 2. Generic non-custom_data DataComponent fast read/exists/count (>=1.20.5)
    // -------------------------------------------------------------------------

    //? if >=1.20.5 {
    @Test
    void genericDataComponentFastReadAndExistsMatchVanillaBitForBit() throws Exception {
        StubLevel level = makeLevel();
        SpyPlayer player = new SpyPlayer(level, new GameProfile(UUID.randomUUID(), "CompTester"));

        ItemStack sword = new ItemStack(Items.DIAMOND_SWORD);
        sword.set(DataComponents.DAMAGE, 17);
        sword.set(DataComponents.CUSTOM_NAME, Component.literal("Excalibur"));
        sword.remove(DataComponents.MAX_DAMAGE);
        //? if >=1.21.11 {
        sword.set(DataComponents.MINIMUM_ATTACK_CHARGE, 0.75f);
        //? }
        player.getInventory().setItem(0, sword);

        ItemStack helmet = new ItemStack(Items.IRON_HELMET);
        helmet.set(DataComponents.DAMAGE, 9);
        player.setItemSlot(EquipmentSlot.HEAD, helmet);

        CompoundTag vanillaFull = NbtPredicate.getEntityTagToCompare(player);
        player.addAdditionalSaveCalls.set(0);

        List<String> paths = new ArrayList<>(List.of(
                "SelectedItem.components.\"minecraft:damage\"",
                "SelectedItem.components.\"minecraft:custom_name\"",
                "SelectedItem.components.\"!minecraft:max_damage\"",
                "SelectedItem.components.\"minecraft:unbreakable\""
        ));
        //? if >=1.21.11 {
        paths.add("SelectedItem.components.\"minecraft:minimum_attack_charge\"");
        //? }
        //? if >=1.21.6 {
        paths.add("equipment.head.components.\"minecraft:damage\"");
        paths.add("equipment.head.components.\"minecraft:unbreakable\"");
        //? }

        JitExecState st = new JitExecState();
        for (String raw : paths) {
            CompiledPath cp = CompiledPath.parse(raw);
            NbtPathArgument.NbtPath vp = NbtPathArgument.nbtPath().parse(new com.mojang.brigadier.StringReader(raw));
            int vanillaCount = vp.countMatching(vanillaFull);
            boolean vanillaExists = vanillaCount > 0;

            boolean actualExists = EntityRuntimeOps.entityDataExists(level, player, 0, 0, 0,
                    EntityRef.SELF, cp, null, List.of());
            int actualCount = EntityRuntimeOps.entityDataCount(level, player, 0, 0, 0,
                    EntityRef.SELF, cp, null, List.of());
            assertEquals(vanillaExists, actualExists, "entityDataExists mismatch for " + raw);
            assertEquals(vanillaCount, actualCount, "entityDataCount mismatch for " + raw);

            Tag actualTag = NbtRuntimeOps.evalMcNbtExpr(
                    new NbtValueExpr.FromEntity(EntityRef.SELF, cp),
                    level, player, 0, 0, 0, null, List.of());
            List<Tag> vanillaTags;
            try { vanillaTags = vp.get(vanillaFull); } catch (Exception e) { vanillaTags = List.of(); }
            Tag expectedTag = vanillaTags.isEmpty() ? null : vanillaTags.get(0);
            assertEquals(expectedTag, actualTag, "evalMcNbtExpr value mismatch for " + raw);

            NbtRuntimeOps.entityDataGetPath(st, level, player, 0, 0, 0, EntityRef.SELF, cp, false, Double.NaN, null, List.of());
            assertEquals(expectedTag != null, st.lastSuccess, "entityDataGetPath success mismatch for " + raw);
        }

        //? if >=1.21.11 {
        NbtRuntimeOps.entityDataGetPath(st, level, player, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("SelectedItem.components.\"minecraft:minimum_attack_charge\""),
                true, 100.0, null, List.of());
        assertTrue(st.lastSuccess);
        assertEquals(75, st.lastResult);
        //? }

        assertEquals(0, player.addAdditionalSaveCalls.get(),
                "Generic component reads on SelectedItem & equipment.<slot> must invoke ZERO saveWithoutId calls");

        // Un-namespaced component key falls back cleanly to Vanilla and still returns false (parity)
        assertFalse(EntityRuntimeOps.entityDataExists(level, player, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("SelectedItem.components.damage"), null, List.of()));

        // ItemEntity Item.components."minecraft:damage"
        ItemEntity itemEnt = new ItemEntity(EntityType.ITEM, level);
        ItemStack pick = new ItemStack(Items.GOLDEN_PICKAXE);
        pick.set(DataComponents.DAMAGE, 5);
        itemEnt.setItem(pick);
        assertTrue(EntityRuntimeOps.entityDataExists(level, itemEnt, 0, 0, 0, EntityRef.SELF,
                CompiledPath.parse("Item.components.\"minecraft:damage\""), null, List.of()));
        assertEquals(IntTag.valueOf(5), NbtRuntimeOps.evalMcNbtExpr(
                new NbtValueExpr.FromEntity(EntityRef.SELF, CompiledPath.parse("Item.components.\"minecraft:damage\"")),
                level, itemEnt, 0, 0, 0, null, List.of()));

        // BlockEntity container Items[{Slot:0b}].components."minecraft:damage"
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
    //? }

    // -------------------------------------------------------------------------
    // 3. REMOVE Items parity (Barrel vs ShulkerBox) + direct Entity REMOVE
    // -------------------------------------------------------------------------

    @Test
    void removeItemsParityBarrelVsShulkerAndDirectEntityRemove() {
        StubLevel level = makeLevel();
        JitExecState st = new JitExecState();

        // Barrel (saveIfEmpty = true): empty Barrel STILL has Items: [] -> exists=true, REMOVE returns 1!
        BlockPos barrelPos = new BlockPos(5, 64, 5);
        BarrelBlockEntity barrel = new BarrelBlockEntity(barrelPos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(level);
        level.blockEntities.put(barrelPos, barrel);
        level.blockStates.put(barrelPos, Blocks.BARREL.defaultBlockState());

        assertEquals(1, BlockRuntimeOps.blockDataExists(level, 5, 64, 5, CompiledPath.parse("Items")),
                "Empty Barrel with lootTable==null serializes Items:[] -> blockDataExists must be 1");
        NbtRuntimeOps.blockDataRemove(st, level, 5, 64, 5, CompiledPath.parse("Items"));
        assertTrue(st.lastSuccess, "Vanilla data remove block <empty barrel> Items returns 1");
        assertEquals(1, st.lastResult);

        barrel.setItem(0, new ItemStack(Items.DIAMOND, 5));
        int updatesBefore = level.sendBlockUpdatedCalls;
        NbtRuntimeOps.blockDataRemove(st, level, 5, 64, 5, CompiledPath.parse("Items"));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(barrel.isEmpty());
        assertEquals(updatesBefore + 1, level.sendBlockUpdatedCalls);

        // ShulkerBox (saveIfEmpty = false): empty Shulker omits Items -> exists=false, REMOVE returns 0!
        BlockPos shulkerPos = new BlockPos(6, 64, 6);
        ShulkerBoxBlockEntity shulker = new ShulkerBoxBlockEntity(shulkerPos, Blocks.SHULKER_BOX.defaultBlockState());
        shulker.setLevel(level);
        level.blockEntities.put(shulkerPos, shulker);
        level.blockStates.put(shulkerPos, Blocks.SHULKER_BOX.defaultBlockState());

        assertEquals(0, BlockRuntimeOps.blockDataExists(level, 6, 64, 6, CompiledPath.parse("Items")),
                "Empty ShulkerBox omits Items -> blockDataExists must be 0");
        NbtRuntimeOps.blockDataRemove(st, level, 6, 64, 6, CompiledPath.parse("Items"));
        assertFalse(st.lastSuccess, "Vanilla data remove block <empty shulker> Items returns 0");
        assertEquals(0, st.lastResult);

        shulker.setItem(0, new ItemStack(Items.GOLD_INGOT, 2));
        assertEquals(1, BlockRuntimeOps.blockDataExists(level, 6, 64, 6, CompiledPath.parse("Items")));
        NbtRuntimeOps.blockDataRemove(st, level, 6, 64, 6, CompiledPath.parse("Items"));
        assertTrue(st.lastSuccess);
        assertEquals(1, st.lastResult);
        assertTrue(shulker.isEmpty());

        // Direct entity REMOVE on NoGravity, Silent, Glowing, NoAI, CustomName, CustomNameVisible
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
            assertTrue(st.lastSuccess, "First direct REMOVE of " + key + " must succeed");
            assertEquals(1, st.lastResult);

            NbtRuntimeOps.entityDataRemovePath(st, level, zombie, 0, 0, 0, EntityRef.SELF,
                    CompiledPath.parse(key), null, List.of());
            assertFalse(st.lastSuccess, "Second direct REMOVE of " + key + " (already absent) must fail");
            assertEquals(0, st.lastResult);
        }
        assertFalse(zombie.isNoGravity());
        assertFalse(zombie.isSilent());
        assertFalse(zombie.hasGlowingTag());
        assertFalse(zombie.isNoAi());
        assertNull(zombie.getCustomName());
        assertFalse(zombie.isCustomNameVisible());
    }

    // -------------------------------------------------------------------------
    // 4. parsedPathToMcNbtPath cache + zero-exception DataCommands storage native fast path
    // -------------------------------------------------------------------------

    @Test
    void parsedPathCacheAndDataCommandsStorageNativeLeavesMatchVanillaBitForBit() throws Exception {
        // 4a. parsedPathToMcNbtPath cache identity hit
        var parsedPath = new NbtPathPackratGrammar.ParsedNbtPath(
                List.of(new NbtPathPackratGrammar.PathSegment.FieldKey("a", false),
                        new NbtPathPackratGrammar.PathSegment.FieldKey("b", false)));
        NbtPathArgument.NbtPath p1 = NbtRuntimeOps.parsedPathToMcNbtPath(parsedPath, "a.b");
        NbtPathArgument.NbtPath p2 = NbtRuntimeOps.parsedPathToMcNbtPath(parsedPath, "a.b");
        assertNotNull(p1);
        assertSame(p1, p2, "parsedPathToMcNbtPath must return cached immutable NbtPath instance");

        // 4b. Differential parity against REAL Vanilla DataCommands for BOTH DirectNativeLeaf & BlueprintNativeLeaf!
        CommandDispatcher<CommandSourceStack> disp = new CommandDispatcher<>();
        DataCommands.register(disp);

        List<String> commands = List.of(
                // modify set value (create & unchanged no-op)
                "data modify storage test:dst a.b set value 42",
                "data modify storage test:dst a.b set value 42",
                // modify set from missing source path (zero exception!)
                "data modify storage test:dst a.b set from storage test:src does.not.exist",
                // modify set from present storage path
                "data modify storage test:dst copied set from storage test:src nested",
                // modify append/prepend/insert from multi-match storage & value
                "data modify storage test:dst arr append from storage test:src items[]",
                "data modify storage test:dst arr prepend value 0",
                "data modify storage test:dst arr insert 1 value 99",
                // modify merge from storage (changed & unchanged)
                "data modify storage test:dst obj merge from storage test:src patch",
                "data modify storage test:dst obj merge from storage test:src patch",
                // self-storage merge (aliasing safety!)
                "data modify storage test:self sub merge from storage test:self",
                // merge root
                "data merge storage test:dst {m1:1,m2:\"ok\"}",
                "data merge storage test:dst {m1:1,m2:\"ok\"}",
                // get root, get path, get path scale, get missing, get ambiguous
                "data get storage test:dst",
                "data get storage test:dst a.b",
                "data get storage test:dst a.b 2.5",
                "data get storage test:dst no_such_key",
                "data get storage test:dst arr[]",
                // remove single & multi-match & missing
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

        List<Component> vFeedback = new ArrayList<>();
        List<Component> dFeedback = new ArrayList<>();
        List<Component> bFeedback = new ArrayList<>();
        CommandSourceStack vCss = makeSource(vanillaLevel, true, vFeedback);
        CommandSourceStack dCss = makeSource(directLevel, true, dFeedback);
        CommandSourceStack bCss = makeSource(bpLevel, true, bFeedback);

        JitExecState dState = new JitExecState();
        JitExecState bState = new JitExecState();

        for (String cmd : commands) {
            ParseResults<CommandSourceStack> vParse = disp.parse(cmd, vCss);
            ContextChain<CommandSourceStack> vChain = ContextChain.tryFlatten(vParse.getContext().build(cmd))
                    .orElseThrow(() -> new AssertionError("Failed to parse: " + cmd));

            // Run Vanilla DataCommands
            boolean vSuccess;
            int vResult;
            try {
                vResult = vChain.getTopContext().getCommand().run(vChain.getTopContext());
                vSuccess = true;
            } catch (Exception ex) {
                vSuccess = false;
                vResult = 0;
            }

            // Run DirectNativeLeaf (built inside LinkedVanillaAction)
            ParseResults<CommandSourceStack> dParse = disp.parse(cmd, dCss);
            ContextChain<CommandSourceStack> dChain = ContextChain.tryFlatten(dParse.getContext().build(cmd)).orElseThrow();
            CommandDispatchRuntimeOps.LinkedVanillaAction la = new CommandDispatchRuntimeOps.LinkedVanillaAction(
                    new VanillaCommandPayload(null, dChain, cmd, false));
            assertNotNull(la.directNativeLeaf, "DirectNativeLeaf must match storage command: " + cmd);
            assertTrue(la.directNativeLeaf.tryExecuteSilent(dState, directLevel, dCss),
                    "DirectNativeLeaf must handle silent storage command: " + cmd);
            assertEquals(vSuccess, dState.lastSuccess, "DirectNativeLeaf lastSuccess mismatch on: " + cmd);
            assertEquals(vResult, dState.lastResult, "DirectNativeLeaf lastResult mismatch on: " + cmd);

            // Run BlueprintNativeLeaf (built by tryBuildDataStorageBlueprintLeaf)
            ParseResults<CommandSourceStack> bParse = disp.parse(cmd, bCss);
            CommandContext<CommandSourceStack> bTop = ContextChain.tryFlatten(bParse.getContext().build(cmd))
                    .orElseThrow().getTopContext();
            CommandDispatchRuntimeOps.BlueprintNativeLeaf bpLeaf =
                    CommandDispatchRuntimeOps.tryBuildDataStorageBlueprintLeaf(bTop);
            assertNotNull(bpLeaf, "BlueprintNativeLeaf must match storage command: " + cmd);
            assertTrue(bpLeaf.tryExecuteSilent(bState, bpLevel, bCss, bTop),
                    "BlueprintNativeLeaf must handle silent storage command: " + cmd);
            assertEquals(vSuccess, bState.lastSuccess, "BlueprintNativeLeaf lastSuccess mismatch on: " + cmd);
            assertEquals(vResult, bState.lastResult, "BlueprintNativeLeaf lastResult mismatch on: " + cmd);

            // Bit-exact storage state comparison after every command
            assertEquals(vanillaLevel.srv.storage.map, directLevel.srv.storage.map,
                    "DirectNativeLeaf storage state diverged after: " + cmd);
            assertEquals(vanillaLevel.srv.storage.map, bpLevel.srv.storage.map,
                    "BlueprintNativeLeaf storage state diverged after: " + cmd);
        }

        // Non-silent CommandSourceStack MUST return false so Vanilla sends exact feedback/failure messages
        List<Component> nonSilentFeedback = new ArrayList<>();
        CommandSourceStack loudCss = makeSource(directLevel, false, nonSilentFeedback);
        String sampleCmd = "data modify storage test:dst loud set value 1";
        ContextChain<CommandSourceStack> loudChain = ContextChain.tryFlatten(
                disp.parse(sampleCmd, loudCss).getContext().build(sampleCmd)).orElseThrow();
        CommandDispatchRuntimeOps.LinkedVanillaAction loudLa = new CommandDispatchRuntimeOps.LinkedVanillaAction(
                new VanillaCommandPayload(null, loudChain, sampleCmd, false));
        assertNotNull(loudLa.directNativeLeaf);
        assertFalse(loudLa.directNativeLeaf.tryExecuteSilent(dState, directLevel, loudCss),
                "Non-silent CommandSourceStack must delegate to Vanilla DataCommands");

        CommandDispatchRuntimeOps.BlueprintNativeLeaf loudBp =
                CommandDispatchRuntimeOps.tryBuildDataStorageBlueprintLeaf(loudChain.getTopContext());
        assertNotNull(loudBp);
        assertFalse(loudBp.tryExecuteSilent(bState, bpLevel, loudCss, loudChain.getTopContext()),
                "Non-silent BlueprintNativeLeaf must delegate to Vanilla DataCommands");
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

    // -------------------------------------------------------------------------
    // Test entities
    // -------------------------------------------------------------------------

    static final class SpyMarker extends Marker implements AccessorEntityCustomData, AccessorMarkerData {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyMarker(Level level) {
            super(EntityType.MARKER, level);
        }

        //? if >=1.21.6 {
        @Override public CustomData dpturbo$getCustomData() { return getField(this, Entity.class, "customData"); }
        @Override public void dpturbo$setCustomData(CustomData cd) { setField(this, Entity.class, "customData", cd); }
        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
        //? } else {
        //@Override public CompoundTag dpturbo$getData() { return getField(this, Marker.class, "data"); }
        //@Override public void dpturbo$setData(CompoundTag data) { setField(this, Marker.class, "data", data); }
        //@Override protected void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //? }
    }

    static final class TestMob extends Mob {
        TestMob(Level level) {
            super(EntityType.ZOMBIE, level);
        }

        @Override protected PathNavigation createNavigation(Level level) { return null; }
        @Override protected void registerGoals() {}
    }

    static final class SpyPlayer extends Player {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyPlayer(Level level, GameProfile profile) {
            //? if >=1.21.6 {
            super(level, profile);
            //? } else {
            //super(level, BlockPos.ZERO, 0.0f, profile);
            //? }
        }

        //? if >=1.21.6 {
        @Override public GameType gameMode() { return GameType.SURVIVAL; }
        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
        //? } else {
        //@Override public boolean isSpectator() { return false; }
        //@Override public boolean isCreative() { return false; }
        //@Override public void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //? }
    }
}
