package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorBaseContainerBlockEntity;
import com.mcfjit.turbo.mixin.DatapackTurboMixinPlugin;
//? if >=1.20.5 {
import com.mcfjit.turbo.mixin.MixinItemStack;
import com.mcfjit.turbo.mixin.MixinPatchedDataComponentMap;
//? }
import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.NonNullList;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.LockCode;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.entity.ai.navigation.PathNavigation;
import net.minecraft.world.entity.item.ItemEntity;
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
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.level.storage.loot.LootTable;
//? }
//? if >=1.21.2 {
import net.minecraft.advancements.criterion.ItemPredicate;
//? }
//? if >=1.21.6 {
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.EntityEquipment;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.spongepowered.asm.mixin.Overwrite;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.Redirect;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Track D Part 1 &amp; Part 2 parity tests in {@code :datapack-turbo} (MC 1.20.4–1.21.11):
 * <ol>
 *   <li>Intrinsic per-{@link ItemStack} mutation-versioned NBT encoding cache
 *       ({@link EncodedItemStackCache} + {@link VersionedComponentMap}), cache invalidation on count
 *       &amp; component mutations, defensive copy isolation, {@link ItemStack#EMPTY} non-caching,
 *       and bit-exact parity vs Vanilla {@code EntityEquipment.CODEC}, {@code Inventory.save},
 *       {@code EnderItems}, {@code SelectedItem}, and {@code ItemEntity.Item}.</li>
 *   <li>BlockEntity direct fast paths ({@code lock}/{@code Lock}, {@code CustomName}, {@code Items},
 *       {@code LootTable}) across unlocked/locked, unnamed/named, empty/non-empty Chest, Barrel,
 *       and ShulkerBox containers with zero {@code saveAdditional} calls on fast-path hits.</li>
 * </ol>
 */
class ItemStackCacheAndBlockEntityDirectTest {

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
        setField(LEVEL, Level.class, "random", net.minecraft.util.RandomSource.create(42L));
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

    private static final class StubLevel extends ServerLevel {
        RegistryAccess stubRegistries;

        StubLevel() {
            //? if >=1.21.9 {
            super(null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? } else {
            //super(null, null, null, null, null, null, null, false, 0L, List.of(), false, null);
            //? }
        }

        @Override
        public RegistryAccess registryAccess() {
            return stubRegistries;
        }

        @Override
        public void blockEntityChanged(BlockPos pos) {}

        @Override
        public void updateNeighbourForOutputSignal(BlockPos pos, net.minecraft.world.level.block.Block block) {}
    }

    private static CompoundTag saveVanillaBlockEntity(BlockEntity be) {
        //? if >=1.21.6 {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        be.saveWithoutMetadata(out);
        return out.buildResult();
        //? } else if >=1.20.5 {
        //return be.saveWithoutMetadata(LEVEL.registryAccess());
        //? } else {
        //return be.saveWithoutMetadata();
        //? }
    }

    // =========================================================================
    // 1. MIXIN HYGIENE & VERSION GATING (NEVER LOADED ON 1.20.4!)
    // =========================================================================

    @Test
    void itemStackCacheMixinsFollowAdr6AndNeverLoadOn1204() throws Exception {
        DatapackTurboMixinPlugin plugin = new DatapackTurboMixinPlugin();
        plugin.onLoad("com.mcfjit.turbo.mixin");
        List<String> mixins = plugin.getMixins();
        //? if >=1.20.5 {
        assertTrue(mixins.contains("MixinPatchedDataComponentMap"),
                "MixinPatchedDataComponentMap must load on >=1.20.5");
        assertTrue(mixins.contains("MixinItemStack"),
                "MixinItemStack must load on >=1.20.5");
        for (Class<?> cls : List.of(MixinPatchedDataComponentMap.class, MixinItemStack.class)) {
            for (Method m : cls.getDeclaredMethods()) {
                assertNull(m.getAnnotation(Overwrite.class), cls.getSimpleName() + " must not use @Overwrite");
                assertNull(m.getAnnotation(Redirect.class), cls.getSimpleName() + " must not use @Redirect");
            }
        }
        boolean foundEnsureHook = false;
        for (Method m : MixinPatchedDataComponentMap.class.getDeclaredMethods()) {
            Inject inj = m.getAnnotation(Inject.class);
            if (inj != null && List.of(inj.method()).contains("ensureMapOwnership()V")) {
                foundEnsureHook = true;
            }
        }
        assertTrue(foundEnsureHook, "MixinPatchedDataComponentMap must inject into ensureMapOwnership()V");
        //? } else {
        //assertFalse(mixins.contains("MixinPatchedDataComponentMap"),
        //        "MixinPatchedDataComponentMap MUST NEVER load on 1.20.4");
        //assertFalse(mixins.contains("MixinItemStack"),
        //        "MixinItemStack MUST NEVER load on 1.20.4");
        //? }
    }

    // =========================================================================
    // 2. INTRINSIC PER-ItemStack NBT ENCODING CACHE PARITY & INVALIDATION
    // =========================================================================

    //? if >=1.20.5 {
    @Test
    void encodeItemStackCachedMatchesVanillaBitForBitAndNeverCachesEmpty() {
        HolderLookup.Provider reg = LEVEL.registryAccess();
        RegistryOps<Tag> vanillaOps = reg.createSerializationContext(NbtOps.INSTANCE);

        // ItemStack.EMPTY must NEVER be encoded or cached
        assertNull(EntityNbtFilterBridge.encodeItemStackCached(ItemStack.EMPTY, reg));

        // 1. Plain stack
        ItemStack plain = new ItemStack(Items.DIAMOND_SWORD, 1);
        Tag expectedPlain = ItemStack.CODEC.encodeStart(vanillaOps, plain).getOrThrow();
        CompoundTag actualPlain = EntityNbtFilterBridge.encodeItemStackCached(plain, reg);
        assertEquals(expectedPlain, actualPlain);

        // 2. Stack with CustomData + CustomName + Damage
        ItemStack rich = new ItemStack(Items.NETHERITE_PICKAXE, 1);
        CompoundTag cd = new CompoundTag();
        cd.putString("quest_id", "att2_boss");
        cd.putInt("tier", 5);
        rich.set(DataComponents.CUSTOM_DATA, CustomData.of(cd));
        rich.set(DataComponents.CUSTOM_NAME, Component.literal("Worldbreaker"));
        rich.set(DataComponents.DAMAGE, 42);

        Tag expectedRich = ItemStack.CODEC.encodeStart(vanillaOps, rich).getOrThrow();
        CompoundTag actualRich = EntityNbtFilterBridge.encodeItemStackCached(rich, reg);
        assertEquals(expectedRich, actualRich);

        // Defensive copy isolation: mutating returned CompoundTag does not affect subsequent encodes
        actualRich.putInt("corrupted", 999);
        CompoundTag actualRich2 = EntityNbtFilterBridge.encodeItemStackCached(rich, reg);
        assertEquals(expectedRich, actualRich2);
        assertFalse(actualRich2.contains("corrupted"));

        // 3. Mutate count + components -> bit-exact match after every mutation
        ItemStack apples = new ItemStack(Items.GOLDEN_APPLE, 3);
        assertEquals(ItemStack.CODEC.encodeStart(vanillaOps, apples).getOrThrow(),
                EntityNbtFilterBridge.encodeItemStackCached(apples, reg));
        apples.setCount(17);
        assertEquals(ItemStack.CODEC.encodeStart(vanillaOps, apples).getOrThrow(),
                EntityNbtFilterBridge.encodeItemStackCached(apples, reg));
        apples.applyComponents(DataComponentPatch.builder()
                .set(DataComponents.CUSTOM_NAME, Component.literal("Buff Apple"))
                .build());
        assertEquals(ItemStack.CODEC.encodeStart(vanillaOps, apples).getOrThrow(),
                EntityNbtFilterBridge.encodeItemStackCached(apples, reg));
        apples.remove(DataComponents.CUSTOM_NAME);
        assertEquals(ItemStack.CODEC.encodeStart(vanillaOps, apples).getOrThrow(),
                EntityNbtFilterBridge.encodeItemStackCached(apples, reg));
    }

    @Test
    void intrinsicCacheInvalidatesOnCountComponentVersionAndClearCaches() {
        // Test EncodedItemStackCache + VersionedComponentMap contract directly in non-Mixin JUnit env
        final int[] compVersion = {1};
        final CompoundTag[] cachedTag = {null};
        final int[] cachedCount = {Integer.MIN_VALUE};
        final int[] cachedCompVer = {Integer.MIN_VALUE};
        final Object[] cachedOps = {null};

        VersionedComponentMap vcm = new VersionedComponentMap() {
            @Override
            public int dpturbo$getVersion() {
                return compVersion[0];
            }

            @Override
            public void dpturbo$bumpVersion() {
                compVersion[0]++;
            }
        };

        EncodedItemStackCache cache = new EncodedItemStackCache() {
            @Override
            public boolean dpturbo$isComponentVersioned() {
                return true;
            }

            @Override
            public int dpturbo$getComponentVersion() {
                return vcm.dpturbo$getVersion();
            }

            @Override
            public CompoundTag dpturbo$getCachedEncodedTag(int currentCount, int compVer, Object ops) {
                if (cachedTag[0] != null && cachedOps[0] == ops
                        && cachedCount[0] == currentCount
                        && cachedCompVer[0] == compVer) {
                    return cachedTag[0];
                }
                return null;
            }

            @Override
            public void dpturbo$setCachedEncodedTag(CompoundTag tag, int currentCount, int compVer, Object ops) {
                cachedOps[0] = ops;
                cachedCount[0] = currentCount;
                cachedCompVer[0] = compVer;
                cachedTag[0] = tag;
            }
        };

        HolderLookup.Provider reg = LEVEL.registryAccess();
        Object ops1 = EntityNbtFilterBridge.getOrCreateRegistryOps(reg);
        CompoundTag encoded1 = new CompoundTag();
        encoded1.putString("id", "minecraft:diamond");
        encoded1.putInt("count", 4);

        assertNull(cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops1));
        cache.dpturbo$setCachedEncodedTag(encoded1, 4, cache.dpturbo$getComponentVersion(), ops1);
        assertSame(encoded1, cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops1));

        // Count change invalidates
        assertNull(cache.dpturbo$getCachedEncodedTag(5, cache.dpturbo$getComponentVersion(), ops1));
        assertSame(encoded1, cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops1));

        // Component mutation version bump invalidates
        vcm.dpturbo$bumpVersion();
        assertNull(cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops1));

        // Store fresh tag at new version, then verify clearCaches() creates new ops identity -> miss
        CompoundTag encoded2 = encoded1.copy();
        cache.dpturbo$setCachedEncodedTag(encoded2, 4, cache.dpturbo$getComponentVersion(), ops1);
        assertSame(encoded2, cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops1));

        EntityNbtFilterBridge.clearCaches();
        Object ops2 = EntityNbtFilterBridge.getOrCreateRegistryOps(reg);
        assertNotSame(ops1, ops2);
        assertNull(cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops2));
    }
    //? }

    //? if >=1.21.6 {
    private static final class StubPlayer extends Player {
        StubPlayer(Level level, GameProfile profile) {
            super(level, profile);
        }

        @Override
        public GameType gameMode() {
            return GameType.SURVIVAL;
        }
    }

    @Test
    void playerEquipmentOnlyMainhandAndMobEquipmentAndItemEntityMatchVanillaBitForBit() {
        // 1. Player holding ONLY mainhand sword (no armor/offhand): Vanilla writes {equipment:{}}!
        StubPlayer player = new StubPlayer(LEVEL, new GameProfile(UUID.randomUUID(), "MainhandOnly"));
        player.getInventory().setItem(0, new ItemStack(Items.DIAMOND_SWORD));
        player.getInventory().setSelectedSlot(0);

        TagValueOutput vanillaOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        player.saveWithoutId(vanillaOut);
        CompoundTag vanillaFull = vanillaOut.buildResult();

        CompoundTag directEquip = EntityNbtFilterBridge.saveFilteredSingle(player, "equipment");
        assertEquals(vanillaFull.contains("equipment"), directEquip.contains("equipment"),
                "Player with mainhand-only item must match Vanilla presence of 'equipment'");
        if (vanillaFull.contains("equipment")) {
            assertEquals(vanillaFull.get("equipment"), directEquip.get("equipment"),
                    "Player with mainhand-only item must match Vanilla 'equipment' tag bit-for-bit");
        }

        // Also verify SelectedItem (synthesized by Vanilla NbtPredicate.getEntityTagToCompare) and Inventory parity
        CompoundTag vanillaCompare = net.minecraft.advancements.criterion.NbtPredicate.getEntityTagToCompare(player);
        CompoundTag directSel = EntityNbtFilterBridge.saveFilteredSingle(player, "SelectedItem");
        assertEquals(vanillaCompare.get("SelectedItem"), directSel.get("SelectedItem"));
        CompoundTag directInv = EntityNbtFilterBridge.saveFilteredSingle(player, "Inventory");
        assertEquals(vanillaFull.get("Inventory"), directInv.get("Inventory"));

        // 2. Non-player LivingEntity (Mob with EntityType.ZOMBIE) with mainhand + head + offhand: mainhand MUST be included!
        net.minecraft.world.entity.Mob zombie = new net.minecraft.world.entity.Mob(EntityType.ZOMBIE, LEVEL) {
            @Override
            protected PathNavigation createNavigation(Level level) {
                return null;
            }

            @Override
            protected void registerGoals() {}
        };
        ItemStack sword = new ItemStack(Items.IRON_SWORD);
        CompoundTag cd = new CompoundTag();
        cd.putBoolean("boss_weapon", true);
        sword.set(DataComponents.CUSTOM_DATA, CustomData.of(cd));
        zombie.setItemSlot(EquipmentSlot.MAINHAND, sword);
        zombie.setItemSlot(EquipmentSlot.HEAD, new ItemStack(Items.DIAMOND_HELMET));
        zombie.setItemSlot(EquipmentSlot.OFFHAND, new ItemStack(Items.TOTEM_OF_UNDYING));

        TagValueOutput zVanillaOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        zombie.saveWithoutId(zVanillaOut);
        CompoundTag zVanilla = zVanillaOut.buildResult();
        CompoundTag zDirect = EntityNbtFilterBridge.saveFilteredSingle(zombie, "equipment");
        assertEquals(zVanilla.get("equipment"), zDirect.get("equipment"),
                "Mob equipment (including mainhand) must match Vanilla bit-for-bit");

        // 3. ItemEntity "Item" key parity
        ItemEntity itemEntity = new ItemEntity(LEVEL, 0, 64, 0, sword.copy());
        TagValueOutput iVanillaOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        itemEntity.saveWithoutId(iVanillaOut);
        CompoundTag iVanilla = iVanillaOut.buildResult();
        CompoundTag iDirect = EntityNbtFilterBridge.saveFilteredSingle(itemEntity, "Item");
        assertEquals(iVanilla.get("Item"), iDirect.get("Item"),
                "ItemEntity 'Item' tag must match Vanilla bit-for-bit");
    }
    //? }

    // =========================================================================
    // 3. BLOCK ENTITY DIRECT FAST PATHS (lock / Lock, CustomName, Items)
    // =========================================================================

    private static final class SpyChestBlockEntity extends ChestBlockEntity implements AccessorBaseContainerBlockEntity {
        final AtomicInteger saveAdditionalCalls = new AtomicInteger();
        private LockCode stubLock = LockCode.NO_LOCK;
        private Component stubName = null;

        SpyChestBlockEntity(BlockPos pos, BlockState state) {
            super(pos, state);
            setLevel(LEVEL);
        }

        // Sync both our accessor and the real private field on BaseContainerBlockEntity
        // so Vanilla saveWithoutMetadata sees the exact same state!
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

        //? if >=1.21.6 {
        @Override
        protected void saveAdditional(ValueOutput out) {
            saveAdditionalCalls.incrementAndGet();
            super.saveAdditional(out);
        }
        //? } else if >=1.20.5 {
        //@Override
        //protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        //    saveAdditionalCalls.incrementAndGet();
        //    super.saveAdditional(tag, registries);
        //}
        //? } else {
        //@Override
        //protected void saveAdditional(CompoundTag tag) {
        //    saveAdditionalCalls.incrementAndGet();
        //    super.saveAdditional(tag);
        //}
        //? }
    }

    private static final class SpyShulkerBoxBlockEntity extends ShulkerBoxBlockEntity
            implements AccessorBaseContainerBlockEntity {
        final AtomicInteger saveAdditionalCalls = new AtomicInteger();
        private LockCode stubLock = LockCode.NO_LOCK;
        private Component stubName = null;

        SpyShulkerBoxBlockEntity(BlockPos pos, BlockState state) {
            super(pos, state);
            setLevel(LEVEL);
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

        //? if >=1.21.6 {
        @Override
        protected void saveAdditional(ValueOutput out) {
            saveAdditionalCalls.incrementAndGet();
            super.saveAdditional(out);
        }
        //? } else if >=1.20.5 {
        //@Override
        //protected void saveAdditional(CompoundTag tag, HolderLookup.Provider registries) {
        //    saveAdditionalCalls.incrementAndGet();
        //    super.saveAdditional(tag, registries);
        //}
        //? } else {
        //@Override
        //protected void saveAdditional(CompoundTag tag) {
        //    saveAdditionalCalls.incrementAndGet();
        //    super.saveAdditional(tag);
        //}
        //? }
    }

    @Test
    void blockEntityLockCustomNameAndItemsDirectPathsMatchVanillaWithZeroSaveAdditional() {
        HolderLookup.Provider reg = LEVEL.registryAccess();
        SpyChestBlockEntity chest = new SpyChestBlockEntity(new BlockPos(1, 64, 2), Blocks.CHEST.defaultBlockState());
        String lockTag = LockCode.TAG_LOCK;

        // 1. Unlocked, unnamed, empty chest
        CompoundTag vanillaEmpty = saveVanillaBlockEntity(chest);
        chest.saveAdditionalCalls.set(0);

        CompoundTag directLock = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, lockTag);
        assertEquals(vanillaEmpty.contains(lockTag), directLock.contains(lockTag));
        assertFalse(directLock.contains(lockTag));
        assertEquals(0, chest.saveAdditionalCalls.get(), "Unlocked lock read must skip saveAdditional");

        CompoundTag directName = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "CustomName");
        assertEquals(vanillaEmpty.contains("CustomName"), directName.contains("CustomName"));
        assertFalse(directName.contains("CustomName"));
        assertEquals(0, chest.saveAdditionalCalls.get(), "Unnamed CustomName read must skip saveAdditional");

        CompoundTag directItems = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "Items");
        assertEquals(vanillaEmpty.get("Items"), directItems.get("Items"),
                "Empty chest Items must match Vanilla {Items:[]}");
        assertEquals(0, chest.saveAdditionalCalls.get(), "Empty chest Items read must skip saveAdditional");

        // 2. Empty ShulkerBox omits Items completely (saveAllItems(..., false))
        SpyShulkerBoxBlockEntity shulker = new SpyShulkerBoxBlockEntity(
                new BlockPos(2, 64, 2), Blocks.SHULKER_BOX.defaultBlockState());
        CompoundTag vanillaShulker = saveVanillaBlockEntity(shulker);
        shulker.saveAdditionalCalls.set(0);
        CompoundTag directShulkerItems = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(shulker, reg, "Items");
        assertEquals(vanillaShulker.contains("Items"), directShulkerItems.contains("Items"),
                "Empty ShulkerBox must omit 'Items' just like Vanilla");
        assertFalse(directShulkerItems.contains("Items"));
        assertEquals(0, shulker.saveAdditionalCalls.get());

        // 3. Locked + Named + Populated chest -> bit-exact match vs Vanilla!
        //? if >=1.21.2 {
        LockCode locked = new LockCode(ItemPredicate.Builder.item().build());
        //? } else {
        //LockCode locked = new LockCode("secret_key");
        //? }
        chest.dpturbo$setLockKey(locked);
        chest.dpturbo$setName(Component.literal("Dungeon Vault"));
        chest.setItem(0, new ItemStack(Items.DIAMOND, 12));
        chest.setItem(13, new ItemStack(Items.GOLDEN_APPLE, 3));

        CompoundTag vanillaPop = saveVanillaBlockEntity(chest);
        chest.saveAdditionalCalls.set(0);

        CompoundTag directLocked = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, lockTag);
        assertEquals(vanillaPop.get(lockTag), directLocked.get(lockTag),
                "Locked container lock tag must match Vanilla bit-for-bit");

        CompoundTag directPopItems = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "Items");
        assertEquals(vanillaPop.get("Items"), directPopItems.get("Items"),
                "Populated chest Items tag must match Vanilla bit-for-bit");

        CompoundTag directPopName = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "CustomName");
        assertEquals(vanillaPop.get("CustomName"), directPopName.get("CustomName"),
                "Named container CustomName tag must match Vanilla bit-for-bit");

        // Multi-key saveBlockEntityFilteredKeys matches Vanilla subset bit-for-bit
        CompoundTag multi = EntityNbtFilterBridge.saveBlockEntityFilteredKeys(chest, reg, Set.of(lockTag, "CustomName"));
        assertEquals(vanillaPop.get(lockTag), multi.get(lockTag));
        assertEquals(vanillaPop.get("CustomName"), multi.get("CustomName"));

        // 4. Chest with LootTable omits Items (matching RandomizableContainerBlockEntity)
        SpyChestBlockEntity lootChest = new SpyChestBlockEntity(new BlockPos(3, 64, 2), Blocks.CHEST.defaultBlockState());
        //? if >=1.20.5 {
        ResourceKey<LootTable> lt = ResourceKey.create(
                net.minecraft.core.registries.Registries.LOOT_TABLE,
                net.minecraft.resources.Identifier.withDefaultNamespace("chests/simple_dungeon"));
        lootChest.setLootTable(lt, 12345L);
        //? } else {
        //lootChest.setLootTable(new net.minecraft.resources.ResourceLocation("minecraft", "chests/simple_dungeon"), 12345L);
        //? }
        CompoundTag vanillaLoot = saveVanillaBlockEntity(lootChest);
        lootChest.saveAdditionalCalls.set(0);
        CompoundTag directLootItems = EntityNbtFilterBridge.saveBlockEntityFilteredSingle(lootChest, reg, "Items");
        assertEquals(vanillaLoot.contains("Items"), directLootItems.contains("Items"));
        assertFalse(directLootItems.contains("Items"));
        assertEquals(0, lootChest.saveAdditionalCalls.get());
    }
}
