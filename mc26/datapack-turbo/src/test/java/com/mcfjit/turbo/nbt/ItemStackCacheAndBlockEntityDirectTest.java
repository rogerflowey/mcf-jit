package com.mcfjit.turbo.nbt;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.mixin.AccessorBaseContainerBlockEntity;
import com.mcfjit.turbo.mixin.MixinItemStack;
import com.mcfjit.turbo.mixin.MixinPatchedDataComponentMap;
import com.mojang.authlib.GameProfile;
import net.minecraft.SharedConstants;
//? if >=26.3 {
import net.minecraft.advancements.predicates.ItemPredicate;
//? } else {
//import net.minecraft.advancements.criterion.ItemPredicate;
//? }
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.DataComponentPatch;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryOps;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.LockCode;
import net.minecraft.world.entity.EntityType;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
//? }
import net.minecraft.world.entity.EquipmentSlot;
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
import net.minecraft.world.level.block.entity.BaseContainerBlockEntity;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.ChestBlockEntity;
import net.minecraft.world.level.block.entity.ShulkerBoxBlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.level.storage.ValueOutput;
import net.minecraft.world.level.storage.loot.LootTable;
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
 * Track D Part 1 &amp; Part 2 parity tests in {@code mc26/:datapack-turbo} (MC 26.1.2–26.4.1).
 */
class ItemStackCacheAndBlockEntityDirectTest {

    private static Unsafe UNSAFE;
    private static StubLevel LEVEL;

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
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);
        LEVEL = alloc(StubLevel.class);
        LEVEL.stubRegistries = RegistryAccess.fromRegistryOfRegistries(BuiltInRegistries.REGISTRY);
        LEVEL.nextEntityId = new AtomicInteger(100);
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
        AtomicInteger nextEntityId;

        StubLevel() {
            //? if >=26.4 {
            super(null, null, null, null, null, null, List.of(), false);
            //? } else {
            //super(null, null, null, null, null, null, false, 0L, List.of(), false);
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

        //? if >=26.3 {
        @Override
        public int getNextEntityId() {
            return nextEntityId.incrementAndGet();
        }
        //? }
    }

    private static CompoundTag saveVanillaBlockEntity(BlockEntity be) {
        TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        be.saveWithoutMetadata(out);
        return out.buildResult();
    }

    @Test
    void itemStackCacheMixinsFollowAdr6() {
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
    }

    @Test
    void encodeItemStackCachedMatchesVanillaBitForBitAndNeverCachesEmpty() {
        HolderLookup.Provider reg = LEVEL.registryAccess();
        RegistryOps<Tag> vanillaOps = reg.createSerializationContext(NbtOps.INSTANCE);

        assertNull(EntityNbtFilterBridge.encodeItemStackCached(ItemStack.EMPTY, reg));

        ItemStack plain = new ItemStack(Items.DIAMOND_SWORD, 1);
        Tag expectedPlain = ItemStack.CODEC.encodeStart(vanillaOps, plain).getOrThrow();
        assertEquals(expectedPlain, EntityNbtFilterBridge.encodeItemStackCached(plain, reg));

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

        actualRich.putInt("corrupted", 999);
        CompoundTag actualRich2 = EntityNbtFilterBridge.encodeItemStackCached(rich, reg);
        assertEquals(expectedRich, actualRich2);
        assertFalse(actualRich2.contains("corrupted"));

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

        assertNull(cache.dpturbo$getCachedEncodedTag(5, cache.dpturbo$getComponentVersion(), ops1));
        vcm.dpturbo$bumpVersion();
        assertNull(cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops1));

        CompoundTag encoded2 = encoded1.copy();
        cache.dpturbo$setCachedEncodedTag(encoded2, 4, cache.dpturbo$getComponentVersion(), ops1);
        EntityNbtFilterBridge.clearCaches();
        Object ops2 = EntityNbtFilterBridge.getOrCreateRegistryOps(reg);
        assertNotSame(ops1, ops2);
        assertNull(cache.dpturbo$getCachedEncodedTag(4, cache.dpturbo$getComponentVersion(), ops2));
    }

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
        StubPlayer player = new StubPlayer(LEVEL, new GameProfile(UUID.randomUUID(), "MainhandOnly"));
        player.getInventory().setItem(0, new ItemStack(Items.DIAMOND_SWORD));
        player.getInventory().setSelectedSlot(0);

        TagValueOutput vanillaOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        player.saveWithoutId(vanillaOut);
        CompoundTag vanillaFull = vanillaOut.buildResult();

        CompoundTag directEquip = EntityNbtFilterBridge.saveFilteredSingle(player, "equipment");
        assertEquals(vanillaFull.contains("equipment"), directEquip.contains("equipment"));
        if (vanillaFull.contains("equipment")) {
            assertEquals(vanillaFull.get("equipment"), directEquip.get("equipment"));
        }

        //? if >=26.3 {
        CompoundTag vanillaCompare = net.minecraft.advancements.predicates.NbtPredicate.getEntityTagToCompare(player);
        //? } else {
        //CompoundTag vanillaCompare = net.minecraft.advancements.criterion.NbtPredicate.getEntityTagToCompare(player);
        //? }
        assertEquals(vanillaCompare.get("SelectedItem"),
                EntityNbtFilterBridge.saveFilteredSingle(player, "SelectedItem").get("SelectedItem"));
        assertEquals(vanillaFull.get("Inventory"),
                EntityNbtFilterBridge.saveFilteredSingle(player, "Inventory").get("Inventory"));

        //? if >=26.3 {
        net.minecraft.world.entity.Mob zombie = new net.minecraft.world.entity.Mob(EntityTypes.ZOMBIE, LEVEL) {
            @Override
            protected PathNavigation createNavigation(Level level) { return null; }
            @Override
            protected void registerGoals() {}
        };
        //? } else {
        //net.minecraft.world.entity.Mob zombie = new net.minecraft.world.entity.Mob(EntityType.ZOMBIE, LEVEL) {
        //    @Override
        //    protected PathNavigation createNavigation(Level level) { return null; }
        //    @Override
        //    protected void registerGoals() {}
        //};
        //? }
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
        assertEquals(zVanilla.get("equipment"),
                EntityNbtFilterBridge.saveFilteredSingle(zombie, "equipment").get("equipment"));

        ItemEntity itemEntity = new ItemEntity(LEVEL, 0, 64, 0, sword.copy());
        TagValueOutput iVanillaOut = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, LEVEL.registryAccess());
        itemEntity.saveWithoutId(iVanillaOut);
        assertEquals(iVanillaOut.buildResult().get("Item"),
                EntityNbtFilterBridge.saveFilteredSingle(itemEntity, "Item").get("Item"));
    }

    private static final class SpyChestBlockEntity extends ChestBlockEntity implements AccessorBaseContainerBlockEntity {
        final AtomicInteger saveAdditionalCalls = new AtomicInteger();
        private LockCode stubLock = LockCode.NO_LOCK;
        private Component stubName = null;

        SpyChestBlockEntity(BlockPos pos, BlockState state) {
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

        @Override
        protected void saveAdditional(ValueOutput out) {
            saveAdditionalCalls.incrementAndGet();
            super.saveAdditional(out);
        }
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

        @Override
        protected void saveAdditional(ValueOutput out) {
            saveAdditionalCalls.incrementAndGet();
            super.saveAdditional(out);
        }
    }

    @Test
    void blockEntityLockCustomNameAndItemsDirectPathsMatchVanillaWithZeroSaveAdditional() {
        HolderLookup.Provider reg = LEVEL.registryAccess();
        SpyChestBlockEntity chest = new SpyChestBlockEntity(new BlockPos(1, 64, 2), Blocks.CHEST.defaultBlockState());
        String lockTag = LockCode.TAG_LOCK;

        CompoundTag vanillaEmpty = saveVanillaBlockEntity(chest);
        chest.saveAdditionalCalls.set(0);

        assertFalse(EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, lockTag).contains(lockTag));
        assertEquals(0, chest.saveAdditionalCalls.get());

        assertFalse(EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "CustomName").contains("CustomName"));
        assertEquals(0, chest.saveAdditionalCalls.get());

        assertEquals(vanillaEmpty.get("Items"),
                EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "Items").get("Items"));
        assertEquals(0, chest.saveAdditionalCalls.get());

        SpyShulkerBoxBlockEntity shulker = new SpyShulkerBoxBlockEntity(
                new BlockPos(2, 64, 2), Blocks.SHULKER_BOX.defaultBlockState());
        CompoundTag vanillaShulker = saveVanillaBlockEntity(shulker);
        shulker.saveAdditionalCalls.set(0);
        assertEquals(vanillaShulker.contains("Items"),
                EntityNbtFilterBridge.saveBlockEntityFilteredSingle(shulker, reg, "Items").contains("Items"));
        assertEquals(0, shulker.saveAdditionalCalls.get());

        LockCode locked = new LockCode(ItemPredicate.Builder.item().build());
        chest.dpturbo$setLockKey(locked);
        chest.dpturbo$setName(Component.literal("Dungeon Vault"));
        chest.setItem(0, new ItemStack(Items.DIAMOND, 12));
        chest.setItem(13, new ItemStack(Items.GOLDEN_APPLE, 3));

        CompoundTag vanillaPop = saveVanillaBlockEntity(chest);
        chest.saveAdditionalCalls.set(0);

        assertEquals(vanillaPop.get(lockTag),
                EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, lockTag).get(lockTag));
        assertEquals(vanillaPop.get("Items"),
                EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "Items").get("Items"));
        assertEquals(vanillaPop.get("CustomName"),
                EntityNbtFilterBridge.saveBlockEntityFilteredSingle(chest, reg, "CustomName").get("CustomName"));

        CompoundTag multi = EntityNbtFilterBridge.saveBlockEntityFilteredKeys(chest, reg, Set.of(lockTag, "CustomName"));
        assertEquals(vanillaPop.get(lockTag), multi.get(lockTag));
        assertEquals(vanillaPop.get("CustomName"), multi.get("CustomName"));

        SpyChestBlockEntity lootChest = new SpyChestBlockEntity(new BlockPos(3, 64, 2), Blocks.CHEST.defaultBlockState());
        ResourceKey<LootTable> lt = ResourceKey.create(
                Registries.LOOT_TABLE, Identifier.withDefaultNamespace("chests/simple_dungeon"));
        lootChest.setLootTable(lt, 12345L);
        CompoundTag vanillaLoot = saveVanillaBlockEntity(lootChest);
        lootChest.saveAdditionalCalls.set(0);
        assertEquals(vanillaLoot.contains("Items"),
                EntityNbtFilterBridge.saveBlockEntityFilteredSingle(lootChest, reg, "Items").contains("Items"));
        assertEquals(0, lootChest.saveAdditionalCalls.get());
    }
}
