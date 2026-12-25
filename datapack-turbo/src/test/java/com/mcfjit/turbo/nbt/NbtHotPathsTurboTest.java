package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorEntityCustomData;
import com.mcfjit.turbo.mixin.AccessorMarkerData;
import com.mcfjit.turbo.mixin.AccessorMob;
import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.criterion.NbtPredicate;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.IntTag;
import net.minecraft.nbt.NbtUtils;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.nbt.TagParser;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Marker;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.decoration.ArmorStand;
//? if >=1.21.11 {
import net.minecraft.world.entity.monster.zombie.Zombie;
//? } else {
//import net.minecraft.world.entity.monster.Zombie;
//? }
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.entity.BarrelBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueInput;
import net.minecraft.world.level.storage.ValueOutput;
//? }
//? if >=1.20.5 {
import net.minecraft.world.level.storage.loot.LootTable;
//? }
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
 * Verifies NBT hot-path optimizations in {@code datapack-turbo} across MC 1.20.4–1.21.11:
 * <ol>
 *   <li>Direct {@code "data"} ({@code Marker.data} / {@code Entity.customData}) read parity,
 *       defensive copy isolation, and zero {@code saveWithoutId} calls.</li>
 *   <li>Direct {@code equipment}/{@code Inventory}/{@code EnderItems} container serialization
 *       parity (empty &amp; populated, MC &gt;=1.21.6).</li>
 *   <li>No-op pre-check in {@link EntityNbtFilterBridge#modifyEntitySelectiveSingle} and
 *       {@link EntityNbtFilterBridge#modifyBlockEntitySelectiveSingle}.</li>
 *   <li>{@link EntityNbtFilterBridge#writeEntityDeathLootTable} set / no-op / non-canonical /
 *       remove / invalid ID parity.</li>
 *   <li>{@link EntityNbtFilterBridge#saveBlockEntityFilteredForNbtPredicate} &amp; zero
 *       {@code @Overwrite}/{@code @Redirect} on {@code MixinBlockPredicateFilterGuard}.</li>
 * </ol>
 */
class NbtHotPathsTurboTest {

    private static Unsafe UNSAFE;
    private static StubLevel LEVEL;

    @BeforeAll
    static void init() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);
        LEVEL = alloc(StubLevel.class);
        LEVEL.stubRegistries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        TurboConfig.setAllEnabled(true);
        EntityNbtFilterBridge.registerTestTrustedVanillaClass(SpyMarker.class);
        EntityNbtFilterBridge.registerTestTrustedVanillaClass(SpyMob.class);
        EntityNbtFilterBridge.registerTestTrustedVanillaClass(SpyBarrelBlockEntity.class);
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

    private static CompoundTag parseSnbt(String snbt) throws Exception {
        //? if >=1.21.5 {
        return TagParser.parseCompoundFully(snbt);
        //? } else {
        //return TagParser.parseTag(snbt);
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

    private static CompoundTag vanillaSaveFullMetadata(BlockEntity be) {
        //? if >=1.20.5 {
        return be.saveWithFullMetadata(LEVEL.registryAccess());
        //? } else {
        //return be.saveWithFullMetadata();
        //? }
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

    // -------------------------------------------------------------------------
    // 1. Direct "data" (Marker.data / Entity.customData) read parity & isolation
    // -------------------------------------------------------------------------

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
        assertEquals(expectedEmpty, actualEmpty, "Empty Marker 'data' must match Vanilla bit-for-bit");
        assertEquals(0, emptyMarker.addAdditionalSaveCalls.get(),
                "Empty Marker 'data' direct read must bypass saveWithoutId");

        // Populated Marker
        SpyMarker marker = new SpyMarker(LEVEL);
        CompoundTag payload = parseSnbt("{first:{mob:\"zombie\",hp:20},tags:[1,2,3]}");
        setEntityDataCompound(marker, payload);
        CompoundTag vanillaPop = vanillaSaveWithoutId(marker);
        marker.addAdditionalSaveCalls.set(0);

        CompoundTag actualPop = EntityNbtFilterBridge.saveFilteredSingle(marker, "data");
        CompoundTag expectedPop = new CompoundTag();
        expectedPop.put("data", vanillaPop.get("data").copy());
        assertEquals(expectedPop, actualPop, "Populated Marker 'data' must match Vanilla bit-for-bit");
        assertEquals(0, marker.addAdditionalSaveCalls.get(),
                "Populated Marker 'data' direct read must bypass saveWithoutId");

        // Defensive copy isolation: mutating returned tag MUST NOT mutate entity custom data!
        CompoundTag roBefore = EntityNbtFilterBridge.readEntityCustomDataReadOnly(marker);
        assertNotNull(roBefore);
        CompoundTag returnedData = (CompoundTag) actualPop.get("data");
        assertNotSame(roBefore, returnedData, "saveFilteredSingle('data') must return a defensive copy");
        returnedData.putInt("injected", 999);
        assertFalse(EntityNbtFilterBridge.readEntityCustomDataReadOnly(marker).contains("injected"),
                "Mutating saveFilteredSingle result must not corrupt entity data");

        //? if >=1.21.6 {
        // Non-Marker entity (ArmorStand) also has Entity.customData on >=1.21.6
        SpyArmorStand stand = new SpyArmorStand(LEVEL);
        setEntityDataCompound(stand, parseSnbt("{arena:7}"));
        CompoundTag vanillaStand = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);
        CompoundTag actualStand = EntityNbtFilterBridge.saveFilteredSingle(stand, "data");
        CompoundTag expectedStand = new CompoundTag();
        expectedStand.put("data", vanillaStand.get("data").copy());
        assertEquals(expectedStand, actualStand);
        assertEquals(0, stand.addAdditionalSaveCalls.get(),
                "ArmorStand 'data' direct read on >=1.21.6 must bypass saveWithoutId");
        //? }

        // Custom saveWithoutId override must fall back cleanly
        CustomSaveMarker custom = new CustomSaveMarker(LEVEL);
        custom.customSaveCalls.set(0);
        CompoundTag customRes = EntityNbtFilterBridge.saveFilteredSingle(custom, "data");
        assertTrue(custom.customSaveCalls.get() > 0, "Custom saveWithoutId override must not bypass save");
        assertNotNull(customRes);
    }

    // -------------------------------------------------------------------------
    // 2. Direct container keys: equipment, Inventory, EnderItems (>=1.21.6)
    // -------------------------------------------------------------------------

    //? if >=1.21.6 {
    @Test
    void directContainerKeysMatchVanillaBitForBitEmptyAndPopulated() {
        // ArmorStand: empty & equipped
        SpyArmorStand stand = new SpyArmorStand(LEVEL);
        CompoundTag vanillaEmptyEq = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);
        CompoundTag expectedEmptyEq = new CompoundTag();
        if (vanillaEmptyEq.contains("equipment")) expectedEmptyEq.put("equipment", vanillaEmptyEq.get("equipment").copy());
        assertEquals(expectedEmptyEq, EntityNbtFilterBridge.saveFilteredSingle(stand, "equipment"));
        assertEquals(0, stand.addAdditionalSaveCalls.get(), "Empty ArmorStand equipment read must bypass saveWithoutId");

        stand.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        stand.setItemSlot(EquipmentSlot.MAINHAND, new ItemStack(Items.IRON_SWORD));
        CompoundTag vanillaPopEq = vanillaSaveWithoutId(stand);
        stand.addAdditionalSaveCalls.set(0);
        CompoundTag expectedPopEq = new CompoundTag();
        expectedPopEq.put("equipment", vanillaPopEq.get("equipment").copy());
        assertEquals(expectedPopEq, EntityNbtFilterBridge.saveFilteredSingle(stand, "equipment"));
        assertEquals(0, stand.addAdditionalSaveCalls.get(), "Populated ArmorStand equipment read must bypass saveWithoutId");

        // Player: empty & populated Inventory, EnderItems, equipment
        SpyPlayer player = new SpyPlayer(LEVEL, new GameProfile(UUID.randomUUID(), "EqTester"));
        for (String key : List.of("Inventory", "EnderItems", "equipment")) {
            CompoundTag vFull = vanillaSaveWithoutId(player);
            player.addAdditionalSaveCalls.set(0);
            CompoundTag exp = new CompoundTag();
            if (vFull.contains(key)) exp.put(key, vFull.get(key).copy());
            assertEquals(exp, EntityNbtFilterBridge.saveFilteredSingle(player, key),
                    "Empty Player direct read mismatch for " + key);
            assertEquals(0, player.addAdditionalSaveCalls.get(),
                    "Empty Player direct read for " + key + " must bypass saveWithoutId");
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
            assertEquals(exp, EntityNbtFilterBridge.saveFilteredSingle(player, key),
                    "Populated Player direct read mismatch for " + key);
        }
        assertEquals(0, player.addAdditionalSaveCalls.get(),
                "Populated Player Inventory/EnderItems/equipment reads must bypass saveWithoutId");
    }
    //? }

    // -------------------------------------------------------------------------
    // 3. No-op pre-check in modifyEntitySelectiveSingle & modifyBlockEntitySelectiveSingle
    // -------------------------------------------------------------------------

    @Test
    void selectiveModifyNoOpPrecheckSkipsFullSaveAndLoad() {
        SpyMarker marker = new SpyMarker(LEVEL);
        marker.setCustomNameVisible(false);
        marker.setRemainingFireTicks(10);
        marker.addAdditionalSaveCalls.set(0);
        marker.readAdditionalSaveCalls.set(0);

        // No-op pre-check on direct key -> 0 save, 0 load!
        boolean changedNoOp = EntityNbtFilterBridge.modifyEntitySelectiveSingle(
                marker, "Fire", true, tag -> false);
        assertFalse(changedNoOp);
        assertEquals(0, marker.addAdditionalSaveCalls.get(),
                "No-op pre-check on direct base key must invoke zero save calls");
        assertEquals(0, marker.readAdditionalSaveCalls.get(),
                "No-op pre-check must invoke zero load calls");

        // Real mutation on Fire -> updates entity state cleanly!
        boolean changedReal = EntityNbtFilterBridge.modifyEntitySelectiveSingle(
                marker, "Fire", true, tag -> {
                    tag.putShort("Fire", (short) 77);
                    return true;
                });
        assertTrue(changedReal);
        assertEquals(77, marker.getRemainingFireTicks());

        // BlockEntity selective modify with no-op pre-check
        BlockPos pos = new BlockPos(4, 64, 4);
        SpyBarrelBlockEntity barrel = new SpyBarrelBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(LEVEL);
        barrel.setItem(0, new ItemStack(Items.DIAMOND, 3));
        barrel.saveAdditionalCalls.set(0);
        barrel.loadAdditionalCalls.set(0);

        boolean beNoOp = EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(
                LEVEL, pos, barrel, "CustomName", true, tag -> false);
        assertFalse(beNoOp);
        assertEquals(0, barrel.loadAdditionalCalls.get(),
                "No-op BlockEntity pre-check must never reload BlockEntity");

        // Real mutation on CustomName preserves Items untouched!
        boolean beMut = EntityNbtFilterBridge.modifyBlockEntitySelectiveSingle(
                LEVEL, pos, barrel, "CustomName", true, tag -> {
                    //? if >=1.21.5 {
                    tag.putString("CustomName", "Vault");
                    //? } else {
                    //tag.putString("CustomName", "{\"text\":\"Vault\"}");
                    //? }
                    return true;
                });
        assertTrue(beMut);
        assertNotNull(barrel.getCustomName());
        assertEquals("Vault", barrel.getCustomName().getString());
        assertEquals(3, barrel.getItem(0).getCount(), "Selective CustomName write must preserve Barrel Items");
    }

    // -------------------------------------------------------------------------
    // 4. writeEntityDeathLootTable parity (set / no-op / non-canonical / remove / invalid)
    // -------------------------------------------------------------------------

    @Test
    void writeEntityDeathLootTableParityAcrossAllTransitions() {
        SpyMob zombie = new SpyMob(LEVEL);

        // Removing when already absent -> 0 (no-op)
        assertEquals(0, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, null));

        // Setting valid loot table -> 1
        assertEquals(1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "minecraft:entities/pig"));

        // Setting exact same canonical string -> 0 (no-op)
        assertEquals(0, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "minecraft:entities/pig"));

        // Setting non-canonical equivalent string ("entities/pig") -> 1 (matches Vanilla NbtPath.set comparison!)
        assertEquals(1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "entities/pig"));

        // Setting invalid or empty ID -> -1 (fallback)
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, ""));
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, "bad!!id"));

        // Removing present loot table -> 1, then removing again -> 0
        assertEquals(1, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, null));
        assertEquals(0, EntityNbtFilterBridge.writeEntityDeathLootTable(zombie, null));

        // Non-Mob entity -> -1
        SpyMarker marker = new SpyMarker(LEVEL);
        assertEquals(-1, EntityNbtFilterBridge.writeEntityDeathLootTable(marker, "minecraft:entities/pig"));
    }

    // -------------------------------------------------------------------------
    // 5. BlockPredicate filtered BlockEntity read & MixinBlockPredicateFilterGuard safety
    // -------------------------------------------------------------------------

    @Test
    void blockPredicateFilteredReadMatchesVanillaAndUsesZeroOverwriteOrRedirect() throws Exception {
        BlockPos pos = new BlockPos(8, 64, 8);
        SpyBarrelBlockEntity barrel = new SpyBarrelBlockEntity(pos, Blocks.BARREL.defaultBlockState());
        barrel.setLevel(LEVEL);
        barrel.setItem(0, new ItemStack(Items.NETHERITE_INGOT, 16));
        barrel.setItem(1, new ItemStack(Items.DIAMOND_BLOCK, 64));

        // 1. Empty NbtPredicate {} -> returns {} with 0 saveAdditional calls!
        barrel.saveAdditionalCalls.set(0);
        NbtPredicate emptyPred = new NbtPredicate(new CompoundTag());
        CompoundTag resEmpty = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), emptyPred);
        assertEquals(new CompoundTag(), resEmpty);
        assertEquals(0, barrel.saveAdditionalCalls.get(), "Empty NbtPredicate must invoke zero saveAdditional calls");

        // 2. Absent CustomName -> returns {} with 0 saveAdditional calls & matches Vanilla compareNbt!
        //? if >=1.21.5 {
        CompoundTag wantName = parseSnbt("{CustomName:\"Ithax\"}");
        //? } else {
        //CompoundTag wantName = parseSnbt("{CustomName:'\"Ithax\"'}");
        //? }
        NbtPredicate namePred = new NbtPredicate(wantName);
        CompoundTag vanillaFullNoName = vanillaSaveFullMetadata(barrel);
        barrel.saveAdditionalCalls.set(0);
        CompoundTag filteredNoName = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), namePred);
        assertEquals(NbtUtils.compareNbt(wantName, vanillaFullNoName, true),
                NbtUtils.compareNbt(wantName, filteredNoName, true));
        assertFalse(NbtUtils.compareNbt(wantName, filteredNoName, true));
        assertEquals(0, barrel.saveAdditionalCalls.get(),
                "Absent CustomName on BaseContainerBlockEntity must bypass saveAdditional");

        // 3. Present CustomName -> matches Vanilla compareNbt!
        setField(barrel, net.minecraft.world.level.block.entity.BaseContainerBlockEntity.class,
                "name", Component.literal("Ithax"));
        CompoundTag vanillaFullWithName = vanillaSaveFullMetadata(barrel);
        CompoundTag filteredWithName = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), namePred);
        //? if >=1.21.6 {
        assertNotNull(filteredWithName, "Filtered CustomName read on >=1.21.6 must not fall back");
        assertEquals(NbtUtils.compareNbt(wantName, vanillaFullWithName, true),
                NbtUtils.compareNbt(wantName, filteredWithName, true));
        assertTrue(NbtUtils.compareNbt(wantName, filteredWithName, true));
        assertFalse(filteredWithName.contains("Items"),
                "Filtered CustomName read on >=1.21.6 must skip heavy Items serialization");
        //? } else {
        //assertNull(filteredWithName,
        //        "Present CustomName on <1.21.6 cleanly returns null to fall back to Vanilla saveWithFullMetadata");
        //assertTrue(NbtUtils.compareNbt(wantName, vanillaFullWithName, true));
        //? }

        // 4. LootTable direct read (absent and present)
        //? if >=1.20.5 {
        CompoundTag wantLoot = parseSnbt("{LootTable:\"minecraft:chests/simple_dungeon\"}");
        NbtPredicate lootPred = new NbtPredicate(wantLoot);
        barrel.saveAdditionalCalls.set(0);
        CompoundTag filteredNoLoot = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), lootPred);
        assertFalse(NbtUtils.compareNbt(wantLoot, filteredNoLoot, true));
        assertEquals(0, barrel.saveAdditionalCalls.get(), "Absent LootTable must bypass saveAdditional");

        barrel.setLootTable(ResourceKey.create(Registries.LOOT_TABLE,
                net.minecraft.resources.Identifier.parse("minecraft:chests/simple_dungeon")), 123L);
        CompoundTag vanillaWithLoot = vanillaSaveFullMetadata(barrel);
        barrel.saveAdditionalCalls.set(0);
        CompoundTag filteredWithLoot = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), lootPred);
        assertEquals(NbtUtils.compareNbt(wantLoot, vanillaWithLoot, true),
                NbtUtils.compareNbt(wantLoot, filteredWithLoot, true));
        assertTrue(NbtUtils.compareNbt(wantLoot, filteredWithLoot, true));
        assertEquals(0, barrel.saveAdditionalCalls.get(), "Present LootTable must bypass saveAdditional");

        // 5. Multi-key predicate (CustomName + LootTable)
        CompoundTag wantBoth = wantName.copy();
        wantBoth.putString("LootTable", "minecraft:chests/simple_dungeon");
        NbtPredicate bothPred = new NbtPredicate(wantBoth);
        CompoundTag filteredBoth = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                LEVEL, barrel, LEVEL.registryAccess(), bothPred);
        //? if >=1.21.6 {
        assertNotNull(filteredBoth);
        assertTrue(NbtUtils.compareNbt(wantBoth, filteredBoth, true));
        //? } else {
        //assertNull(filteredBoth,
        //        "Multi-key BlockEntity predicate on <1.21.6 cleanly returns null to fall back to Vanilla");
        //? }
        //? }

        // 6. TurboConfig disabled fallback returns null (delegates to Vanilla saveWithFullMetadata)
        try {
            TurboConfig.setAllEnabled(false);
            CompoundTag disabledRes = EntityNbtFilterBridge.saveBlockEntityFilteredForNbtPredicate(
                    LEVEL, barrel, LEVEL.registryAccess(), namePred);
            assertNull(disabledRes, "Disabled config must return null to delegate to Vanilla");
        } finally {
            TurboConfig.setAllEnabled(true);
        }

        // 7. MixinBlockPredicateFilterGuard must exist with ZERO @Overwrite / @Redirect
        Class<?> mixinCls = Class.forName("com.mcfjit.turbo.mixin.MixinBlockPredicateFilterGuard");
        for (Method m : mixinCls.getDeclaredMethods()) {
            for (var ann : m.getDeclaredAnnotations()) {
                String annName = ann.annotationType().getName();
                assertNotEquals("org.spongepowered.asm.mixin.Overwrite", annName);
                assertNotEquals("org.spongepowered.asm.mixin.injection.Redirect", annName);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Test helpers
    // -------------------------------------------------------------------------

    static final class StubLevel extends ServerLevel {
        RegistryAccess stubRegistries;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override public RegistryAccess registryAccess() { return stubRegistries; }
        @Override public MinecraftServer getServer() { return null; }
        @Override public void blockEntityChanged(BlockPos pos) {}
        @Override public void updateNeighbourForOutputSignal(BlockPos pos, net.minecraft.world.level.block.Block block) {}
        @Override public BlockState getBlockState(BlockPos pos) { return Blocks.BARREL.defaultBlockState(); }
        @Override public void sendBlockUpdated(BlockPos pos, BlockState oldState, BlockState newState, int flags) {}
    }

    static final class SpyMarker extends Marker implements AccessorEntityCustomData, AccessorMarkerData {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();
        final AtomicInteger readAdditionalSaveCalls = new AtomicInteger();

        SpyMarker(Level level) {
            super(EntityType.MARKER, level);
        }

        //? if >=1.21.6 {
        @Override public CustomData dpturbo$getCustomData() { return getField(this, Entity.class, "customData"); }
        @Override public void dpturbo$setCustomData(CustomData cd) { setField(this, Entity.class, "customData", cd); }

        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }

        @Override
        protected void readAdditionalSaveData(ValueInput input) {
            readAdditionalSaveCalls.incrementAndGet();
            super.readAdditionalSaveData(input);
        }
        //? } else {
        //@Override public CompoundTag dpturbo$getData() { return getField(this, Marker.class, "data"); }
        //@Override public void dpturbo$setData(CompoundTag data) { setField(this, Marker.class, "data", data); }
        //
        //@Override
        //protected void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //
        //@Override
        //protected void readAdditionalSaveData(CompoundTag input) {
        //    readAdditionalSaveCalls.incrementAndGet();
        //    super.readAdditionalSaveData(input);
        //}
        //? }
    }

    static final class SpyArmorStand extends ArmorStand implements AccessorEntityCustomData, LivingEntityEquipmentAccess {
        final AtomicInteger addAdditionalSaveCalls = new AtomicInteger();

        SpyArmorStand(Level level) {
            super(EntityType.ARMOR_STAND, level);
        }

        //? if >=1.21.6 {
        @Override public CustomData dpturbo$getCustomData() { return getField(this, Entity.class, "customData"); }
        @Override public void dpturbo$setCustomData(CustomData cd) { setField(this, Entity.class, "customData", cd); }
        @Override public EntityEquipment dpturbo$getEquipment() { return getField(this, LivingEntity.class, "equipment"); }

        @Override
        protected void addAdditionalSaveData(ValueOutput output) {
            addAdditionalSaveCalls.incrementAndGet();
            super.addAdditionalSaveData(output);
        }
        //? } else {
        //@Override
        //public void addAdditionalSaveData(CompoundTag output) {
        //    addAdditionalSaveCalls.incrementAndGet();
        //    super.addAdditionalSaveData(output);
        //}
        //? }
    }

    static final class SpyPlayer extends Player implements LivingEntityEquipmentAccess {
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
        @Override public EntityEquipment dpturbo$getEquipment() { return getField(this, LivingEntity.class, "equipment"); }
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

    static final class SpyMob extends Mob implements AccessorMob {
        SpyMob(Level level) {
            super(EntityType.ZOMBIE, level);
        }

        @Override
        protected PathNavigation createNavigation(Level level) {
            return null;
        }

        @Override
        protected void registerGoals() {
        }

        //? if >=1.21.2 {
        @Override public Optional<ResourceKey<LootTable>> dpturbo$getLootTable() {
            return getField(this, Mob.class, "lootTable");
        }
        @Override public void dpturbo$setLootTable(Optional<ResourceKey<LootTable>> lootTable) {
            setField(this, Mob.class, "lootTable", lootTable);
        }
        //? } else if >=1.20.5 {
        //@Override public ResourceKey<LootTable> dpturbo$getLootTable() {
        //    return getField(this, Mob.class, "lootTable");
        //}
        //@Override public void dpturbo$setLootTable(ResourceKey<LootTable> lootTable) {
        //    setField(this, Mob.class, "lootTable", lootTable);
        //}
        //? } else {
        //@Override public net.minecraft.resources.Identifier dpturbo$getLootTable() {
        //    return getField(this, Mob.class, "lootTable");
        //}
        //@Override public void dpturbo$setLootTable(net.minecraft.resources.Identifier lootTable) {
        //    setField(this, Mob.class, "lootTable", lootTable);
        //}
        //? }
    }

    static final class CustomSaveMarker extends Marker {
        final AtomicInteger customSaveCalls = new AtomicInteger();

        CustomSaveMarker(Level level) {
            super(EntityType.MARKER, level);
        }

        //? if >=1.21.6 {
        @Override
        public void saveWithoutId(ValueOutput output) {
            customSaveCalls.incrementAndGet();
            output.putBoolean("OnGround", true);
        }
        //? } else {
        //@Override
        //public CompoundTag saveWithoutId(CompoundTag output) {
        //    customSaveCalls.incrementAndGet();
        //    output.putBoolean("OnGround", true);
        //    return output;
        //}
        //? }
    }

    static final class SpyBarrelBlockEntity extends BarrelBlockEntity {
        final AtomicInteger saveAdditionalCalls = new AtomicInteger();
        final AtomicInteger loadAdditionalCalls = new AtomicInteger();

        SpyBarrelBlockEntity(BlockPos pos, BlockState state) {
            super(pos, state);
        }

        //? if >=1.21.6 {
        @Override
        protected void saveAdditional(ValueOutput output) {
            saveAdditionalCalls.incrementAndGet();
            super.saveAdditional(output);
        }

        @Override
        protected void loadAdditional(ValueInput input) {
            loadAdditionalCalls.incrementAndGet();
            super.loadAdditional(input);
        }
        //? } else if >=1.20.5 {
        //@Override
        //protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        //    saveAdditionalCalls.incrementAndGet();
        //    super.saveAdditional(tag, registries);
        //}
        //
        //@Override
        //protected void loadAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        //    loadAdditionalCalls.incrementAndGet();
        //    super.loadAdditional(tag, registries);
        //}
        //? } else {
        //@Override
        //protected void saveAdditional(CompoundTag tag) {
        //    saveAdditionalCalls.incrementAndGet();
        //    super.saveAdditional(tag);
        //}
        //
        //@Override
        //public void load(CompoundTag tag) {
        //    loadAdditionalCalls.incrementAndGet();
        //    super.load(tag);
        //}
        //? }
    }
}
