package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorEntityCustomData;
import com.mcfjit.turbo.mixin.AccessorMob;
import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
//? if >=26.3 {
import net.minecraft.advancements.predicates.NbtPredicate;
import net.minecraft.world.entity.EntityTypes;
//? } else {
//import net.minecraft.advancements.criterion.NbtPredicate;
//import net.minecraft.world.entity.EntityType;
//? }
import net.minecraft.core.BlockPos;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.decoration.ArmorStand;
import net.minecraft.world.entity.monster.zombie.Zombie;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.level.storage.loot.LootTable;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies NBT hot-path optimizations in {@code mc26/datapack-turbo} across MC 26.1.2–26.4.1.
 */
class NbtHotPathsTurboTest {

    private static Unsafe UNSAFE;
    private static StubLevel LEVEL;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        var defaultItemComps = net.minecraft.core.component.DataComponentMap.builder()
                .set(net.minecraft.core.component.DataComponents.MAX_STACK_SIZE, 64)
                .build();
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(defaultItemComps);
            }
        });
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);
        LEVEL = alloc(StubLevel.class);
        LEVEL.stubRegistries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        LEVEL.nextEntityId = new AtomicInteger(100);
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

    private static void setField(Object target, Class<?> declaring, String name, Object value) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            f.set(target, value);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static <T> T getField(Object target, Class<?> declaring, String name) {
        try {
            Field f = declaring.getDeclaredField(name);
            f.setAccessible(true);
            return (T) f.get(target);
        } catch (ReflectiveOperationException e) {
            throw new RuntimeException(e);
        }
    }

    private static CompoundTag vanillaSaveWithoutId(Entity entity) {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, entity.registryAccess());
        entity.saveWithoutId(out);
        return out.buildResult();
    }

    private static CompoundTag vanillaSaveFullMetadata(BlockEntity be) {
        return be.saveWithFullMetadata(LEVEL.registryAccess());
    }

    private static void setEntityDataCompound(Entity entity, CompoundTag data) {
        setField(entity, Entity.class, "customData", CustomData.of(data));
    }

    @Test
    void directEntityDataKeyMatchesVanillaBitForBitWithZeroSaveCallsAndCopyIsolation() throws Exception {
        SpyMarker emptyMarker = new SpyMarker(LEVEL);
        CompoundTag vanillaEmpty = vanillaSaveWithoutId(emptyMarker);
        emptyMarker.addAdditionalSaveCalls.set(0);

        CompoundTag actualEmpty = EntityNbtFilterBridge.saveFilteredSingle(emptyMarker, "data");
        CompoundTag expectedEmpty = new CompoundTag();
        if (vanillaEmpty.contains("data")) {
            expectedEmpty.put("data", vanillaEmpty.get("data").copy());
        }
        assertEquals(expectedEmpty, actualEmpty);
        assertEquals(0, emptyMarker.addAdditionalSaveCalls.get());

        SpyMarker marker = new SpyMarker(LEVEL);
        setEntityDataCompound(marker, TagParser.parseCompoundFully("{first:{mob:\"zombie\",hp:20},tags:[1,2,3]}"));
        CompoundTag vanillaPop = vanillaSaveWithoutId(marker);
        marker.addAdditionalSaveCalls.set(0);

        CompoundTag actualPop = EntityNbtFilterBridge.saveFilteredSingle(marker, "data");
        CompoundTag expectedPop = new CompoundTag();
        expectedPop.put("data", vanillaPop.get("data").copy());
        assertEquals(expectedPop, actualPop);
        assertEquals(0, marker.addAdditionalSaveCalls.get());

        CompoundTag roBefore = EntityNbtFilterBridge.readEntityCustomDataReadOnly(marker);
        assertNotNull(roBefore);
        CompoundTag returnedData = (CompoundTag) actualPop.get("data");
        assertNotSame(roBefore, returnedData);
        returnedData.putInt("injected", 999);
        assertFalse(EntityNbtFilterBridge.readEntityCustomDataReadOnly(marker).contains("injected"));

        SpyArmorStand stand = new SpyArmorStand(LEVEL);
        setEntityDataCompound(stand, TagParser.parseCompoundFully("{arena:7}"));
        CompoundTag vanillaStand = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);
        CompoundTag actualStand = EntityNbtFilterBridge.saveFilteredSingle(stand, "data");
        CompoundTag expectedStand = new CompoundTag();
        expectedStand.put("data", vanillaStand.get("data").copy());
        assertEquals(expectedStand, actualStand);
        assertEquals(0, stand.addAdditionalSaveCalls.get());

        CustomSaveMarker custom = new CustomSaveMarker(LEVEL);
        custom.customSaveCalls.set(0);
        assertNotNull(EntityNbtFilterBridge.saveFilteredSingle(custom, "data"));
        assertTrue(custom.customSaveCalls.get() > 0);
    }

    @Test
    void directContainerKeysMatchVanillaBitForBitEmptyAndPopulated() {
        SpyArmorStand stand = new SpyArmorStand(LEVEL);
        CompoundTag vanillaEmptyEq = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);
        CompoundTag expectedEmptyEq = new CompoundTag();
        if (vanillaEmptyEq.contains("equipment")) expectedEmptyEq.put("equipment", vanillaEmptyEq.get("equipment").copy());
        assertEquals(expectedEmptyEq, EntityNbtFilterBridge.saveFilteredSingle(stand, "equipment"));
        assertEquals(0, stand.addAdditionalSaveCalls.get());

        stand.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        stand.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD));
        CompoundTag vanillaPopEq = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);
        CompoundTag expectedPopEq = new CompoundTag();
        expectedPopEq.put("equipment", vanillaPopEq.get("equipment").copy());
        assertEquals(expectedPopEq, EntityNbtFilterBridge.saveFilteredSingle(stand, "equipment"));
        assertEquals(0, stand.addAdditionalSaveCalls.get());

        SpyPlayer player = new SpyPlayer(LEVEL, new GameProfile(UUID.randomUUID(), "EqTester"));
        for (String key : List.of("Inventory", "EnderItems", "equipment")) {
            CompoundTag vFull = vanillaSaveWithoutId(player);
            player.addAdditionalSaveCalls.set(0);
            CompoundTag exp = new CompoundTag();
            if (vFull.contains(key)) exp.put(key, vFull.get(key).copy());
            assertEquals(exp, EntityNbtFilterBridge.saveFilteredSingle(player, key));
            assertEquals(0, player.addAdditionalSaveCalls.get());
        }

        player.getInventory().setItem(0, new ItemStack(Items.DIAMOND_SWORD));
        player.getInventory().setItem(5, new ItemStack(Items.GOLDEN_APPLE, 4));
        player.setItemSlot(EquipmentSlot.CHEST, new ItemStack(Items.NETHERITE_CHESTPLATE));
        player.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.SHIELD));
        player.getEnderChestInventory().setItem(2, new ItemStack(Items.ENDER_PEARL, 8));

        CompoundTag vPlayerPop = vanillaSaveWithoutId(player);
        player.addAdditionalSaveCalls.set(0);
        for (String key : List.of("Inventory", "EnderItems", "equipment")) {
            CompoundTag exp = new CompoundTag();
            if (vPlayerPop.contains(key)) exp.put(key, vPlayerPop.get(key).copy());
            assertEquals(exp, EntityNbtFilterBridge.saveFilteredSingle(player, key));
        }
        assertEquals(0, player.addAdditionalSaveCalls.get());
    }

    @Test
    void selectiveModifyNoOpPrecheckSkipsFullSaveAndLoad() {
        SpyMarker marker = new SpyMarker(LEVEL);
        marker.setCustomNameVisible(false);
        marker.setRemainingFireTicks(10);
        marker.addAdditionalSaveCalls.set(0);
        marker.readAdditionalSaveCalls.set(0);

        assertFalse(EntityNbtFilterBridge.modifyEntitySelectiveSingle(marker, "Fire", true, tag -> false));
        assertEquals(0, marker.addAdditionalSaveCalls.get());
        assertEquals(0, marker.readAdditionalSaveCalls.get());

        assertTrue(EntityNbtFilterBridge.modifyEntitySelectiveSingle(marker, "Fire", true, tag -> {
            tag.putShort("Fire", (short) 77);
            return true;
        }));
        assertEquals(77, marker.getRemainingFireTicks());

        BlockPos pos = new BlockPos(4, 64, 4);
        SpyBarrelBlockEntity barrel = new SpyBarrelBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(LEVEL);
        barrel.setItem(0, new ItemStack(Items.DIAMOND));
        barrel.saveAdditionalCalls.set(0);
        barrel.loadAdditionalCalls.set(0);

        assertFalse(EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(
                LEVEL, pos, barrel, "CustomName", true, tag -> false));
        assertEquals(0, barrel.loadAdditionalCalls.get());

        assertTrue(EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(
                LEVEL, pos, barrel, "CustomName", true, tag -> {
                    tag.putString("CustomName", "Vault");
                    return true;
                }));
        assertNotNull(barrel.getCustomName());
        assertEquals("Vault", barrel.getCustomName().getString());
        assertTrue(barrel.getItem(0).is(Items.DIAMOND));
        assertEquals(1, barrel.getItem(0).getCount());
    }

    @Test
    void writeEntityDeathLootTableParityAcrossAllTransitions() {
        SpyMob zombie = new SpyMob(LEVEL);
        assertEquals(0, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, null));
        assertEquals(1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "minecraft:entities/pig"));
        assertEquals(0, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "minecraft:entities/pig"));
        assertEquals(1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "entities/pig"));
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, ""));
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "bad!!id"));
        assertEquals(1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, null));
        assertEquals(0, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, null));
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(new SpyMarker(LEVEL), "minecraft:entities/pig"));
    }

    @Test
    void blockPredicateFilteredReadMatchesVanillaAndUsesZeroOverwriteOrRedirect() throws Exception {
        BlockPos pos = new BlockPos(8, 64, 8);
        SpyBarrelBlockEntity barrel = new SpyBarrelBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(LEVEL);
        barrel.setItem(0, new ItemStack(Items.NETHERITE_INGOT, 16));
        barrel.setItem(1, new ItemStack(Items.DIAMOND_BLOCK, 64));

        barrel.saveAdditionalCalls.set(0);
        NbtPredicate emptyPred = new NbtPredicate(new CompoundTag());
        assertEquals(new CompoundTag(), EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), emptyPred));
        assertEquals(0, barrel.saveAdditionalCalls.get());

        CompoundTag wantName = TagParser.parseCompoundFully("{CustomName:\"Ithax\"}");
        NbtPredicate namePred = new NbtPredicate(wantName);
        CompoundTag vanillaNoName = vanillaSaveFullMetadata(barrel);
        barrel.saveAdditionalCalls.set(0);
        CompoundTag filteredNoName = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), namePred);
        assertEquals(NbtUtils.compareNbt(wantName, vanillaNoName, true),
                NbtUtils.compareNbt(wantName, filteredNoName, true));
        assertFalse(NbtUtils.compareNbt(wantName, filteredNoName, true));
        assertEquals(0, barrel.saveAdditionalCalls.get());

        setField(barrel, BaseContainerBlockEntity.class, "name", Component.literal("Ithax"));
        CompoundTag vanillaWithName = vanillaSaveFullMetadata(barrel);
        CompoundTag filteredWithName = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), namePred);
        assertEquals(NbtUtils.compareNbt(wantName, vanillaWithName, true),
                NbtUtils.compareNbt(wantName, filteredWithName, true));
        assertTrue(NbtUtils.compareNbt(wantName, filteredWithName, true));
        assertFalse(filteredWithName.contains("Items"));

        CompoundTag wantLoot = TagParser.parseCompoundFully("{LootTable:\"minecraft:chests/simple_dungeon\"}");
        NbtPredicate lootPred = new NbtPredicate(wantLoot);
        barrel.saveAdditionalCalls.set(0);
        assertFalse(NbtUtils.compareNbt(wantLoot, EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), lootPred), true));
        assertEquals(0, barrel.saveAdditionalCalls.get());

        barrel.setLootTable(ResourceKey.create(Registries.LOOT_TABLE,
                Identifier.parse("minecraft:chests/simple_dungeon")), 123L);
        CompoundTag vanillaWithLoot = vanillaSaveFullMetadata(barrel);
        barrel.saveAdditionalCalls.set(0);
        CompoundTag filteredWithLoot = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), lootPred);
        assertEquals(NbtUtils.compareNbt(wantLoot, vanillaWithLoot, true),
                NbtUtils.compareNbt(wantLoot, filteredWithLoot, true));
        assertTrue(NbtUtils.compareNbt(wantLoot, filteredWithLoot, true));
        assertEquals(0, barrel.saveAdditionalCalls.get());

        CompoundTag wantBoth = wantName.copy();
        wantBoth.putString("LootTable", "minecraft:chests/simple_dungeon");
        assertTrue(NbtUtils.compareNbt(wantBoth, EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), new NbtPredicate(wantBoth)), true));

        try {
            TurboConfig.setAllEnabled(false);
            assertNull(EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                    LEVEL, barrel, LEVEL.registryAccess(), namePred));
        } finally {
            TurboConfig.setAllEnabled(true);
        }

        Class<?> mixinCls = Class.forName("com.mcfjit.turbo.mixin.MixinBlockPredicateFilterGuard");
        for (Method m : mixinCls.getDeclaredMethods()) {
            for (var ann : m.getDeclaredAnnotations()) {
                String annName = ann.annotationType().getName();
                assertNotEquals("org.spongepowered.asm.mixin.Overwrite", annName);
                assertNotEquals("org.spongepowered.asm.mixin.injection.Redirect", annName);
            }
        }
    }

    static final class StubLevel extends ServerLevel {
        RegistryAccess stubRegistries;
        AtomicInteger nextEntityId;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
            //? }
        }

        @Override public RegistryAccess registryAccess() { return stubRegistries; }
        @Override public MinecraftServer getServer() { return null; }
        @Override public void blockEntityChanged(BlockPos pos) {}
        @Override public void updateNeighbourForOutputSignal(BlockPos pos, net.minecraft.world.level.block.Block block) {}
        @Override public BlockState getBlockState(BlockPos pos) { return Blocks.BARREL.defaultBlockState(); }
        @Override public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {}
        //? if >=26.3 {
        @Override public int getNextEntityId() { return nextEntityId.incrementAndGet(); }
        //? }
    }

    static final class SpyMarker extends Marker implements AccessorEntityCustomData {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();
        final AtomicInteger readAdditionalSaveCalls = new AtomicInteger();

        SpyMarker(Level level) {
            super(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, level);
        }

        @Override public CustomData dpturbo$getCustomData() { return getField(this, Entity.class, "customData"); }
        @Override public void dpturbo$setCustomData(CustomData cd) { setField(this, Entity.class, "customData", cd); }

        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }

        @Override protected void readAdditionalSaveData(ValueInput input) {
            readAdditionalSaveCalls.incrementAndGet();
            super.readAdditionalSaveData(input);
        }
    }

    static final class SpyArmorStand extends ArmorStand implements AccessorEntityCustomData, LivingEntityEquipmentAccess {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyArmorStand(Level level) {
            super(/*? if >=26.3 {*/ EntityTypes.ARMOR_STAND /*?} else {*/ /*EntityType.ARMOR_STAND*/ /*?}*/, level);
        }

        @Override public CustomData dpturbo$getCustomData() { return getField(this, Entity.class, "customData"); }
        @Override public void dpturbo$setCustomData(CustomData cd) { setField(this, Entity.class, "customData", cd); }
        @Override public EntityEquipment dpturbo$getEquipment() { return getField(this, LivingEntity.class, "equipment"); }

        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
    }

    static final class SpyPlayer extends Player implements LivingEntityEquipmentAccess {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyPlayer(Level level, GameProfile profile) {
            super(level, profile);
        }

        @Override public GameType gameMode() { return GameType.SURVIVAL; }
        @Override public EntityEquipment dpturbo$getEquipment() { return getField(this, LivingEntity.class, "equipment"); }
        @Override protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
    }

    static final class SpyMob extends Mob implements AccessorMob {
        SpyMob(Level level) {
            super(/*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/, level);
        }

        @Override protected PathNavigation createNavigation(Level level) { return null; }
        @Override protected void registerGoals() {}

        @Override public Optional<ResourceKey<LootTable>> dpturbo$getLootTable() {
            return getField(this, Mob.class, "lootTable");
        }
        @Override public void dpturbo$setLootTable(Optional<ResourceKey<LootTable>> lootTable) {
            setField(this, Mob.class, "lootTable", lootTable);
        }
    }

    static final class CustomSaveMarker extends Marker {
        final AtomicInteger customSaveCalls = new AtomicInteger();

        CustomSaveMarker(Level level) {
            super(/*? if >=26.3 {*/ EntityTypes.MARKER /*?} else {*/ /*EntityType.MARKER*/ /*?}*/, level);
        }

        @Override public void saveWithoutId(ValueOutput output) {
            customSaveCalls.incrementAndGet();
            output.putBoolean("OnGround", true);
        }
    }

    static final class SpyBarrelBlockEntity extends BarrelBlockEntity {
        final AtomicInteger saveAdditionalCalls = new AtomicInteger();
        final AtomicInteger loadAdditionalCalls = new AtomicInteger();

        SpyBarrelBlockEntity(BlockPos pos, BlockState state) {
            super(pos, state);
        }

        @Override protected void saveAdditional(ValueOutput output) {
            saveAdditionalCalls.incrementAndGet();
            super.saveAdditional(output);
        }

        @Override protected void loadAdditional(ValueInput input) {
            loadAdditionalCalls.incrementAndGet();
            super.loadAdditional(input);
        }
    }
}
