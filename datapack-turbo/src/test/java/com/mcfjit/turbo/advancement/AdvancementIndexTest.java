package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.common.IndexCoverageSnapshot;
import com.mcfjit.turbo.mixin.DatapackTurboMixinPlugin;
import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.BlockPredicate;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EnchantmentPredicate;
import net.minecraft.advancements.criterion.EntityEquipmentPredicate;
//? if >=1.21.5 {
import net.minecraft.advancements.criterion.DataComponentMatchers;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.core.component.predicates.EnchantmentsPredicate;
import net.minecraft.core.component.predicates.TrimPredicate;
//? } else if >=1.20.5 {
//import net.minecraft.advancements.criterion.ItemEnchantmentsPredicate;
//import net.minecraft.advancements.criterion.ItemSubPredicates;
//import net.minecraft.advancements.criterion.ItemTrimPredicate;
//import net.minecraft.core.component.DataComponentPredicate;
//? }
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.EntityTypePredicate;
import net.minecraft.advancements.criterion.InventoryChangeTrigger;
import net.minecraft.advancements.criterion.ItemPredicate;
import net.minecraft.advancements.criterion.ItemUsedOnLocationTrigger;
import net.minecraft.advancements.criterion.KilledTrigger;
import net.minecraft.advancements.criterion.LocationPredicate;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.advancements.criterion.PlayerInteractTrigger;
import net.minecraft.advancements.criterion.PlayerPredicate;
import net.minecraft.advancements.criterion.PlayerTrigger;
import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
import net.minecraft.commands.arguments.NbtPathArgument;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderGetter;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.PlayerAdvancements;
//? if >=1.20.5 {
import net.minecraft.tags.EnchantmentTags;
//? }
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//? if >=1.21.2 {
import net.minecraft.world.item.crafting.Recipe;
//? }
import net.minecraft.world.item.enchantment.Enchantment;
//? if >=1.20.5 {
import net.minecraft.world.item.enchantment.LevelBasedValue;
//? }
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.LootContext;
//? if <1.20.5 {
//import net.minecraft.world.level.storage.loot.LootDataId;
//import net.minecraft.world.level.storage.loot.LootDataResolver;
//import net.minecraft.world.level.storage.loot.LootDataType;
//? }
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
//? if >=1.20.5 {
import net.minecraft.world.level.storage.loot.providers.number.EnchantmentLevelProvider;
import net.minecraft.world.level.storage.loot.providers.number.StorageValue;
//? }
import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
import net.minecraft.world.level.storage.loot.providers.number.UniformGenerator;
import net.minecraft.world.level.storage.loot.providers.score.LootScoreProviderType;
import net.minecraft.world.level.storage.loot.providers.score.ScoreboardNameProvider;
import net.minecraft.world.scores.ScoreHolder;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Pillar 2 advancement trigger indices, wildcard fallbacks,
 * multi-item AND semantics, component gates, determinism classification,
 * Tier-1 advancement parking/wakeup, PlayerAdvancements-owned bucket GC,
 * static unbound-tag fail-closed indexing, and mixin plugin / zero-@Redirect invariants.
 */
class AdvancementIndexTest {

    private static Unsafe UNSAFE;
    private static AdvancementHolder DUMMY_ADV;

    private static net.minecraft.resources.Identifier parseId(String raw) {
        //? if >=1.21 {
        return net.minecraft.resources.Identifier.parse(raw);
        //? } else {
        //return new net.minecraft.resources.Identifier(raw);
        //? }
    }

    @BeforeAll
    static void initBootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);

        Advancement adv = Advancement.Builder.advancement()
                .build(parseId("test:dummy")).value();
        DUMMY_ADV = new AdvancementHolder(parseId("test:dummy"), adv);
    }

    private static PlayerAdvancements stubPA() {
        try {
            return (PlayerAdvancements) UNSAFE.allocateInstance(PlayerAdvancements.class);
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static <T extends net.minecraft.advancements.CriterionTriggerInstance> CriterionTrigger.Listener<T> listener(
            T instance, String criterion
    ) {
        return new CriterionTrigger.Listener<>(instance, DUMMY_ADV, criterion);
    }

    private static ItemPredicate itemPred(Optional<HolderSet<Item>> items, MinMaxBounds.Ints count) {
        //? if >=1.21.5 {
        return new ItemPredicate(items, count, DataComponentMatchers.ANY);
        //? } else if >=1.20.5 {
        //return new ItemPredicate(items, count, DataComponentPredicate.EMPTY, Map.of());
        //? } else {
        //return new ItemPredicate(Optional.empty(), items, count, MinMaxBounds.Ints.ANY, List.of(), List.of(), Optional.empty(), Optional.empty());
        //? }
    }

    private static ItemPredicate itemPred(Item... items) {
        HolderSet<Item> hs = HolderSet.direct(Item::builtInRegistryHolder, items);
        return itemPred(Optional.of(hs), MinMaxBounds.Ints.ANY);
    }

    private static net.minecraft.world.entity.player.Inventory stubInventory(ItemStack... slotStacks) {
        try {
            StubInventory inv = (StubInventory) UNSAFE.allocateInstance(StubInventory.class);
            inv.slots = new ItemStack[41];
            java.util.Arrays.fill(inv.slots, ItemStack.EMPTY);
            for (int i = 0; i < Math.min(slotStacks.length, inv.slots.length); i++) {
                inv.slots[i] = slotStacks[i] == null ? ItemStack.EMPTY : slotStacks[i];
            }
            return inv;
        } catch (InstantiationException e) {
            throw new RuntimeException(e);
        }
    }

    private static final class StubInventory extends net.minecraft.world.entity.player.Inventory {
        ItemStack[] slots;

        StubInventory() {
            //? if >=1.21.5 {
            super(null, null);
            //? } else {
            //super(null);
            //? }
        }

        @Override
        public int getContainerSize() {
            return slots.length;
        }

        @Override
        public ItemStack getItem(int slot) {
            return slots[slot];
        }
    }

    @Test
    void testInventoryChangeSingleItemMultiItemWildcardAndEmptyStack() {
        InventoryChangeTriggerIndex idx = new InventoryChangeTriggerIndex("inventory_changed");
        PlayerAdvancements pa = stubPA();

        var lDiamond = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND))
        ), "diamond");

        var lMulti = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.IRON_INGOT), itemPred(Items.GOLD_INGOT))
        ), "iron_and_gold");

        var lMultiDup = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.EMERALD), itemPred(Items.EMERALD))
        ), "double_emerald");

        var lSlots = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                new InventoryChangeTrigger.TriggerInstance.Slots(
                        MinMaxBounds.Ints.atLeast(5), MinMaxBounds.Ints.ANY, MinMaxBounds.Ints.ANY),
                List.of(itemPred(Items.DIRT))
        ), "slots_non_any");

        var lEmptyItems = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of()
        ), "empty_items");

        var lZeroCount = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(
                        Optional.of(HolderSet.direct(Items.COAL.builtInRegistryHolder())),
                        MinMaxBounds.Ints.atMost(2)
                ))
        ), "zero_count");

        //? if >=1.21.5 {
        DataComponentMatchers trimMatchers = DataComponentMatchers.Builder.components()
                .partial(DataComponentPredicates.ARMOR_TRIM, new TrimPredicate(Optional.empty(), Optional.empty()))
                .build();
        ItemPredicate trimPred = new ItemPredicate(Optional.empty(), MinMaxBounds.Ints.ANY, trimMatchers);
        //? } else if >=1.20.5 {
        //ItemPredicate trimPred = new ItemPredicate(
        //        Optional.empty(),
        //        MinMaxBounds.Ints.ANY,
        //        DataComponentPredicate.EMPTY,
        //        Map.of(ItemSubPredicates.ARMOR_TRIM, new ItemTrimPredicate(Optional.empty(), Optional.empty()))
        //);
        //? } else {
        //ItemPredicate trimPred = new ItemPredicate(
        //        Optional.empty(),
        //        Optional.empty(),
        //        MinMaxBounds.Ints.ANY,
        //        MinMaxBounds.Ints.ANY,
        //        List.of(new EnchantmentPredicate(Optional.empty(), MinMaxBounds.Ints.ANY)),
        //        List.of(),
        //        Optional.empty(),
        //        Optional.empty()
        //);
        //? }
        var lTrim = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(trimPred)
        ), "trim_only");

        idx.addListener(pa, lDiamond);
        idx.addListener(pa, lMulti);
        idx.addListener(pa, lMultiDup);
        idx.addListener(pa, lSlots);
        idx.addListener(pa, lEmptyItems);
        idx.addListener(pa, lZeroCount);
        idx.addListener(pa, lTrim);

        IndexCoverageSnapshot cov = idx.coverageSnapshot();
        assertEquals(7, cov.totalListeners());
        assertEquals(3, cov.indexedListeners());
        assertEquals(1, cov.gatedListeners());
        assertEquals(3, cov.wildcardListeners());

        // With an inventory containing ONLY cobblestone (no multi-item anchor), multi-item criteria are skipped!
        var cobbleInv = stubInventory(new ItemStack(Items.COBBLESTONE));
        var cobbleCands = InventoryChangeTestHelper.candidateListenersFor(idx, pa, cobbleInv, new ItemStack(Items.COBBLESTONE));
        assertEquals(Set.of(lSlots, lEmptyItems, lZeroCount), new HashSet<>(cobbleCands));

        // Single-item diamond lookup with only diamond in inventory -> skips lMulti & lTrim
        var diamondInv = stubInventory(new ItemStack(Items.DIAMOND));
        var diamondCands = InventoryChangeTestHelper.candidateListenersFor(idx, pa, diamondInv, new ItemStack(Items.DIAMOND));
        assertTrue(diamondCands.contains(lDiamond));
        assertFalse(diamondCands.contains(lMulti));
        assertFalse(diamondCands.contains(lTrim));
        assertEquals(4, diamondCands.size());

        // P1-47: When iron + gold are present in inventory, EVEN an unrelated cobblestone change evaluates lMulti!
        var ironGoldInv = stubInventory(new ItemStack(Items.COBBLESTONE), new ItemStack(Items.IRON_INGOT), new ItemStack(Items.GOLD_INGOT));
        assertTrue(InventoryChangeTestHelper.candidateListenersFor(idx, pa, ironGoldInv, new ItemStack(Items.COBBLESTONE)).contains(lMulti));
        assertTrue(InventoryChangeTestHelper.candidateListenersFor(idx, pa, ironGoldInv, new ItemStack(Items.COBBLESTONE)).contains(lMulti),
                "Multi-item scan MUST remain active on subsequent unrelated changes (no one-shot drop)");

        // Duplicate item predicates & duplicate inventory stacks must NOT produce duplicate candidate evaluations
        var doubleEmeraldInv = stubInventory(new ItemStack(Items.EMERALD), new ItemStack(Items.EMERALD));
        var emeraldCands = InventoryChangeTestHelper.candidateListenersFor(idx, pa, doubleEmeraldInv, new ItemStack(Items.EMERALD));
        long dupCount = emeraldCands.stream().filter(l -> l == lMultiDup).count();
        assertEquals(1, dupCount, "Duplicate item predicates/stacks must not produce duplicate candidate evaluations");

        // Empty stack with iron+gold in inventory evaluates wildcards + matching multi-item, skips single-item diamond
        var emptyCands = InventoryChangeTestHelper.candidateListenersFor(idx, pa, ironGoldInv, ItemStack.EMPTY);
        assertTrue(emptyCands.contains(lSlots));
        assertTrue(emptyCands.contains(lEmptyItems));
        assertTrue(emptyCands.contains(lZeroCount));
        assertTrue(emptyCands.contains(lMulti));
        assertFalse(emptyCands.contains(lDiamond));

        idx.removeListener(pa, lMulti);
        assertFalse(InventoryChangeTestHelper.candidateListenersFor(idx, pa, ironGoldInv, new ItemStack(Items.IRON_INGOT)).contains(lMulti));
        assertFalse(InventoryChangeTestHelper.candidateListenersFor(idx, pa, ironGoldInv, new ItemStack(Items.GOLD_INGOT)).contains(lMulti));

        idx.removeAllListeners(pa);
        assertEquals(0, idx.coverageSnapshot().totalListeners());
    }

    @Test
    void testInventoryChangeUnboundTagFallback() {
        InventoryChangeTriggerIndex idx = new InventoryChangeTriggerIndex("inventory_changed");
        PlayerAdvancements pa = stubPA();

        //? if >=1.21.2 {
        HolderSet.Named<Item> unboundTag = HolderSet.emptyNamed(BuiltInRegistries.ITEM, ItemTags.PLANKS);
        //? } else {
        //HolderSet.Named<Item> unboundTag = HolderSet.emptyNamed(BuiltInRegistries.ITEM.holderOwner(), ItemTags.PLANKS);
        //? }
        assertFalse(PredicateConstraintExtractor.isHolderSetBound(unboundTag));
        var lTag = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Optional.of(unboundTag), MinMaxBounds.Ints.ANY))
        ), "unbound_tag");

        idx.addListener(pa, lTag);
        assertEquals(1, idx.coverageSnapshot().pendingTagListeners());
        assertTrue(InventoryChangeTestHelper.candidateListenersFor(idx, pa, new ItemStack(Items.OAK_PLANKS)).contains(lTag));
        assertTrue(InventoryChangeTestHelper.candidateListenersFor(idx, pa, new ItemStack(Items.STONE)).contains(lTag));
    }

    @Test
    void testRecipeCraftedIndexO1AndRemoval() {
        RecipeCraftedTriggerIndex idx = new RecipeCraftedTriggerIndex("recipe_crafted");
        PlayerAdvancements pa = stubPA();

        //? if >=1.21.2 {
        ResourceKey<Recipe<?>> r1 = ResourceKey.create(Registries.RECIPE, parseId("minecraft:torch"));
        ResourceKey<Recipe<?>> r2 = ResourceKey.create(Registries.RECIPE, parseId("minecraft:bread"));
        //? } else {
        //net.minecraft.resources.Identifier r1 = parseId("minecraft:torch");
        //net.minecraft.resources.Identifier r2 = parseId("minecraft:bread");
        //? }

        var l1 = listener(new RecipeCraftedTrigger.TriggerInstance(Optional.empty(), r1, List.of()), "torch");
        var l2 = listener(new RecipeCraftedTrigger.TriggerInstance(Optional.empty(), r2, List.of()), "bread");

        idx.addListener(pa, l1);
        idx.addListener(pa, l2);

        assertEquals(100.0, idx.coverageSnapshot().indexedRatioPercent(), 0.001);
        assertEquals(List.of(l1), idx.candidateListenersFor(pa, r1));
        assertEquals(List.of(l2), idx.candidateListenersFor(pa, r2));

        idx.removeListener(pa, l1);
        assertTrue(idx.candidateListenersFor(pa, r1).isEmpty());
        assertEquals(List.of(l2), idx.candidateListenersFor(pa, r2));
    }

    @Test
    void testPlayerTriggerTier1AdvancementParkingTier2GatesAndTier3Spatial() {
        Set<net.minecraft.resources.Identifier> completed = new HashSet<>();
        PlayerTriggerIndex idx = new PlayerTriggerIndex("location", (pa, advId) -> completed.contains(advId));
        PlayerAdvancements pa = stubPA();

        net.minecraft.resources.Identifier prereqA = parseId("test:prereq_a");
        net.minecraft.resources.Identifier prereqB = parseId("test:prereq_b");

        EntityPredicate epAdv = EntityPredicate.Builder.entity()
                .subPredicate(PlayerPredicate.Builder.player()
                        .checkAdvancementDone(prereqA, true)
                        .checkAdvancementDone(prereqB, true)
                        .build())
                .build();
        var lAdv = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epAdv))), "meta_adv");

        //? if >=1.20.5 {
        ResourceKey<LootItemCondition> refKey = ResourceKey.create(
                Registries.PREDICATE, parseId("vr:setting/biome"));
        ContextAwarePredicate capRef = ContextAwarePredicate.create(
                ConditionReference.conditionReference(refKey).build()
        );
        //? } else {
        //ContextAwarePredicate capRef = ContextAwarePredicate.create(
        //        ConditionReference.conditionReference(parseId("vr:setting/biome")).build()
        //);
        //? }
        var lRef = listener(new PlayerTrigger.TriggerInstance(Optional.of(capRef)), "ref_gated");

        ContextAwarePredicate capVal = ContextAwarePredicate.create(
                ValueCheckCondition.hasValue(
                        ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "refresh_carrot"),
                        IntRange.lowerBound(1)
                ).build()
        );
        var lVal = listener(new PlayerTrigger.TriggerInstance(Optional.of(capVal)), "val_gated");

        EntityPredicate epNether = EntityPredicate.Builder.entity()
                .located(LocationPredicate.Builder.inDimension(Level.NETHER))
                .build();
        var lNether = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epNether))), "nether");

        EntityPredicate epHigh = EntityPredicate.Builder.entity()
                .located(LocationPredicate.Builder.atYLocation(MinMaxBounds.Doubles.atLeast(250.0)))
                .build();
        var lHigh = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epHigh))), "high_y");

        idx.addListener(pa, lAdv);
        idx.addListener(pa, lRef);
        idx.addListener(pa, lVal);
        idx.addListener(pa, lNether);
        idx.addListener(pa, lHigh);

        IndexCoverageSnapshot cov1 = idx.coverageSnapshot();
        assertEquals(5, cov1.totalListeners());
        assertEquals(1, cov1.parkedListeners(), "Meta-advancement listener must be parked in Tier 1");
        assertEquals(2, cov1.gatedListeners(), "Ref and ValueCheck listeners must be grouped in Tier 2");
        assertEquals(2, cov1.indexedListeners(), "Dimension and Y-bound listeners must be indexed in Tier 3");
        assertEquals(0, cov1.wildcardListeners());

        completed.add(prereqA);
        idx.onAdvancementCompleted(pa, prereqA);
        assertEquals(1, idx.coverageSnapshot().parkedListeners());

        completed.add(prereqB);
        idx.onAdvancementCompleted(pa, prereqB);
        assertEquals(0, idx.coverageSnapshot().parkedListeners());

        idx.removeAllListeners(pa);
        assertEquals(0, idx.coverageSnapshot().totalListeners());
    }

    @Test
    void testDeterminismClassifierConservativeOnRandomConditions() {
        LootItemCondition scoreCheck = ValueCheckCondition.hasValue(
                ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "foo"),
                IntRange.range(1, 10)
        ).build();
        assertTrue(PredicateDeterminism.isDeterministic(scoreCheck, null));
        assertNotNull(PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck));

        LootItemCondition scoreCheck2 = ValueCheckCondition.hasValue(
                ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "foo"),
                IntRange.range(1, 10)
        ).build();
        assertEquals(
                PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck),
                PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck2)
        );

        LootItemCondition randomChance = LootItemRandomChanceCondition.randomChance(0.5f).build();
        assertFalse(PredicateDeterminism.isDeterministic(randomChance, null));

        LootItemCondition randomValueCheck = ValueCheckCondition.hasValue(
                UniformGenerator.between(0.0f, 10.0f),
                IntRange.exact(5)
        ).build();
        assertFalse(PredicateDeterminism.isDeterministic(randomValueCheck, null));
        assertNull(PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) randomValueCheck));
    }

    @Test
    void testEntityBlockAndConsumeConstraintExtraction() {
        EntityPredicate zombiePred = EntityPredicate.Builder.entity()
                //? if >=1.21.2 {
                .entityType(EntityTypePredicate.of(BuiltInRegistries.ENTITY_TYPE, EntityType.ZOMBIE))
                //? } else {
                //.entityType(EntityTypePredicate.of(EntityType.ZOMBIE))
                //? }
                .build();
        HolderSet<EntityType<?>> types = PredicateConstraintExtractor.extractRequiredEntityTypes(
                EntityPredicate.wrap(zombiePred)
        );
        assertNotNull(types);
        assertTrue(types.contains(EntityType.ZOMBIE.builtInRegistryHolder()));

        ContextAwarePredicate capBlockState = ContextAwarePredicate.create(
                LootItemBlockStatePropertyCondition.hasBlockStateProperties(Blocks.JUKEBOX).build()
        );
        HolderSet<net.minecraft.world.level.block.Block> blocks1 =
                PredicateConstraintExtractor.extractRequiredBlocks(capBlockState);
        assertNotNull(blocks1);
        assertTrue(blocks1.contains(Blocks.JUKEBOX.builtInRegistryHolder()));

        ContextAwarePredicate capLocOffset = ContextAwarePredicate.create(
                LocationCheck.checkLocation(
                        LocationPredicate.Builder.location().setBlock(
                                //? if >=1.21.2 {
                                BlockPredicate.Builder.block().of(BuiltInRegistries.BLOCK, Blocks.BARREL)
                                //? } else {
                                //BlockPredicate.Builder.block().of(Blocks.BARREL)
                                //? }
                        ),
                        new BlockPos(0, -1, 0)
                ).build()
        );
        assertNull(PredicateConstraintExtractor.extractRequiredBlocks(capLocOffset),
                "Non-zero offset LocationCheck must conservatively return null");

        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("consume_item");
        PlayerAdvancements pa = stubPA();
        consumeIdx.addListener(pa, listener(
                new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.of(itemPred(Items.COOKED_COD))),
                "cod"
        ));
        consumeIdx.addListener(pa, listener(
                new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.empty()),
                "any"
        ));
        assertEquals(2, consumeIdx.coverageSnapshot().totalListeners());
        assertEquals(1, consumeIdx.coverageSnapshot().indexedListeners());
        assertEquals(1, consumeIdx.coverageSnapshot().wildcardListeners());
    }

    @Test
    void testValueEqualListenerRemovalAcrossAllIndices() {
        PlayerAdvancements pa = stubPA();

        var invInst = new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(itemPred(Items.DIAMOND))
        );
        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("inv");
        invIdx.addListener(pa, listener(invInst, "c1"));
        invIdx.removeListener(pa, listener(invInst, "c1"));
        assertEquals(0, invIdx.coverageSnapshot().totalListeners());

        var consumeInst = new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.of(itemPred(Items.COOKED_SALMON)));
        ConsumeItemTriggerIndex consIdx = new ConsumeItemTriggerIndex("consume");
        consIdx.addListener(pa, listener(consumeInst, "salmon"));
        consIdx.removeListener(pa, listener(consumeInst, "salmon"));
        assertEquals(0, consIdx.coverageSnapshot().totalListeners());

        var locInst = new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(
                EntityPredicate.Builder.entity().located(LocationPredicate.Builder.inDimension(Level.NETHER)).build()
        )));
        PlayerTriggerIndex playerIdx = new PlayerTriggerIndex("location", (p, id) -> false);
        playerIdx.addListener(pa, listener(locInst, "loc"));
        playerIdx.removeListener(pa, listener(locInst, "loc"));
        assertEquals(0, playerIdx.coverageSnapshot().totalListeners());

        var killInst = new KilledTrigger.TriggerInstance(
                Optional.empty(),
                Optional.of(EntityPredicate.wrap(EntityPredicate.Builder.entity()
                        //? if >=1.21.2 {
                        .entityType(EntityTypePredicate.of(BuiltInRegistries.ENTITY_TYPE, EntityType.ZOMBIE)).build())),
                        //? } else {
                        //.entityType(EntityTypePredicate.of(EntityType.ZOMBIE)).build())),
                        //? }
                Optional.empty()
        );
        EntityEventTriggerIndex<KilledTrigger.TriggerInstance> killIdx = new EntityEventTriggerIndex<>(
                "kill",
                inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                        PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entityPredicate().orElse(null)), null)
        );
        killIdx.addListener(pa, listener(killInst, "k1"));
        killIdx.removeListener(pa, listener(killInst, "k1"));
        assertEquals(0, killIdx.coverageSnapshot().totalListeners());

        var blockInst = new ItemUsedOnLocationTrigger.TriggerInstance(
                Optional.empty(),
                Optional.of(ContextAwarePredicate.create(
                        LootItemBlockStatePropertyCondition.hasBlockStateProperties(Blocks.BARREL).build()))
        );
        ItemUsedOnLocationTriggerIndex locBlockIdx = new ItemUsedOnLocationTriggerIndex("placed");
        locBlockIdx.addListener(pa, listener(blockInst, "b1"));
        locBlockIdx.removeListener(pa, listener(blockInst, "b1"));
        assertEquals(0, locBlockIdx.coverageSnapshot().totalListeners());
    }

    @Test
    void testMultiItemInitialScanAfterReloadRevokeAndBoundedMaxWildcard() {
        InventoryChangeTriggerIndex idx = new InventoryChangeTriggerIndex("inventory_changed");
        PlayerAdvancements pa = stubPA();

        var lDiamondEmerald = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND), itemPred(Items.EMERALD))
        ), "diamond_and_emerald");

        var lBoundedMax = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(
                        itemPred(
                                Optional.of(HolderSet.direct(Items.DIAMOND.builtInRegistryHolder())),
                                MinMaxBounds.Ints.between(1, 3)
                        ),
                        itemPred(Items.EMERALD)
                )
        ), "bounded_max_multi");

        var lEmptyHolderSet = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(
                        //? if >=1.20.5 {
                        itemPred(Optional.of(HolderSet.empty()), MinMaxBounds.Ints.ANY),
                        //? } else {
                        //itemPred(Optional.of(HolderSet.direct(List.of())), MinMaxBounds.Ints.ANY),
                        //? }
                        itemPred(Items.EMERALD)
                )
        ), "empty_holderset_multi");

        var lWithPlayer = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.of(EntityPredicate.wrap(EntityPredicate.Builder.entity().build())),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND), itemPred(Items.EMERALD))
        ), "with_player_multi");

        idx.addListener(pa, lDiamondEmerald);
        idx.addListener(pa, lBoundedMax);
        idx.addListener(pa, lEmptyHolderSet);
        idx.addListener(pa, lWithPlayer);

        IndexCoverageSnapshot cov = idx.coverageSnapshot();
        assertEquals(4, cov.totalListeners());
        assertEquals(1, cov.indexedListeners());
        assertEquals(3, cov.wildcardListeners());

        // Inventory with only dirt -> anchor-indexed lDiamondEmerald is skipped while wildcards stay active
        var dirtOnlyInv = stubInventory(new ItemStack(Items.DIRT));
        var dirt1 = InventoryChangeTestHelper.candidateListenersFor(idx, pa, dirtOnlyInv, new ItemStack(Items.DIRT));
        assertFalse(dirt1.contains(lDiamondEmerald));
        assertEquals(Set.of(lBoundedMax, lEmptyHolderSet, lWithPlayer), new HashSet<>(dirt1));

        // Once DIAMOND + EMERALD enter inventory (even silently in armor/offhand slots), ANY dirt change sees lDiamondEmerald!
        StubInventory armorAndOffhandInv = (StubInventory) stubInventory(new ItemStack(Items.DIRT));
        armorAndOffhandInv.slots[39] = new ItemStack(Items.DIAMOND);
        armorAndOffhandInv.slots[40] = new ItemStack(Items.EMERALD);
        var dirtAfterSilentEquip1 = InventoryChangeTestHelper.candidateListenersFor(idx, pa, armorAndOffhandInv, new ItemStack(Items.DIRT));
        assertTrue(dirtAfterSilentEquip1.contains(lDiamondEmerald));
        var dirtAfterSilentEquip2 = InventoryChangeTestHelper.candidateListenersFor(idx, pa, armorAndOffhandInv, new ItemStack(Items.DIRT));
        assertTrue(dirtAfterSilentEquip2.contains(lDiamondEmerald),
                "Multi-item criterion must still be found on repeated unrelated inventory changes");

        // After advancement revocation, multi-item criterion continues matching live inventory without any one-shot flag
        idx.onAdvancementRevoked(pa, DUMMY_ADV.id());
        assertTrue(InventoryChangeTestHelper.candidateListenersFor(idx, pa, armorAndOffhandInv, new ItemStack(Items.DIRT)).contains(lDiamondEmerald));
        assertFalse(InventoryChangeTestHelper.candidateListenersFor(idx, pa, dirtOnlyInv, new ItemStack(Items.DIRT)).contains(lDiamondEmerald));
    }

    @Test
    void testEmptyStackMatchesAirIndexedCriteriaAcrossTriggers() {
        PlayerAdvancements pa = stubPA();
        ItemPredicate airPred = itemPred(Items.AIR);
        //? if >=1.20.5 {
        assertTrue(airPred.test(ItemStack.EMPTY), "Vanilla ItemPredicate(minecraft:air) matches ItemStack.EMPTY");
        //? } else {
        //assertTrue(airPred.matches(ItemStack.EMPTY), "Vanilla ItemPredicate(minecraft:air) matches ItemStack.EMPTY");
        //? }

        EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance> interactIdx = new EntityEventTriggerIndex<>(
                "player_interacted_with_entity",
                inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                        null,
                        inst.item().flatMap(ItemPredicate::items).orElse(null)
                )
        );
        var lInteractAir = listener(
                new PlayerInteractTrigger.TriggerInstance(Optional.empty(), Optional.of(airPred), Optional.empty()),
                "interact_air"
        );
        interactIdx.addListener(pa, lInteractAir);
        assertEquals(1, interactIdx.coverageSnapshot().indexedListeners());
        assertTrue(
                //? if >=1.21.2 {
                interactIdx.candidateListenersFor(pa, EntityType.OAK_BOAT, ItemStack.EMPTY.getItem()).contains(lInteractAir),
                //? } else {
                //interactIdx.candidateListenersFor(pa, EntityType.BOAT, ItemStack.EMPTY.getItem()).contains(lInteractAir),
                //? }
                "Empty-handed interaction must look up Items.AIR bucket"
        );

        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("consume_item");
        var lConsumeAir = listener(
                new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.of(airPred)),
                "consume_air"
        );
        consumeIdx.addListener(pa, lConsumeAir);
        assertTrue(
                consumeIdx.candidateListenersFor(pa, ItemStack.EMPTY).contains(lConsumeAir),
                "Empty stack consume must look up Items.AIR bucket"
        );

        ItemUsedOnLocationTriggerIndex locIdx = new ItemUsedOnLocationTriggerIndex("item_used_on_block");
        var lLocAir = listener(
                new ItemUsedOnLocationTrigger.TriggerInstance(
                        Optional.empty(),
                        Optional.of(ContextAwarePredicate.create(new MatchTool(Optional.of(airPred))))
                ),
                "use_air"
        );
        locIdx.addListener(pa, lLocAir);
        assertEquals(1, locIdx.coverageSnapshot().indexedListeners());
        assertTrue(
                locIdx.candidateListenersFor(pa, Blocks.STONE, ItemStack.EMPTY).contains(lLocAir),
                "Empty-handed item_used_on_block must look up Items.AIR tool bucket"
        );
    }

    @Test
    void testTriggerEvalCachePackableBoundsPreventYWraparoundAliasing() {
        BlockPos p1 = new BlockPos(0, 1, 0);
        BlockPos pAliased = new BlockPos(0, 4097, 0);
        assertEquals(p1.asLong(), pAliased.asLong(), "Vanilla BlockPos.asLong aliases y=1 and y=4097");

        assertTrue(TriggerEvalCache.isPackable(p1));
        assertTrue(TriggerEvalCache.isPackable(new BlockPos(0, 2047, 0)));
        assertTrue(TriggerEvalCache.isPackable(new BlockPos(0, -2048, 0)));
        assertTrue(TriggerEvalCache.isPackable(new BlockPos(33554431, 0, -33554432)));

        assertFalse(TriggerEvalCache.isPackable(pAliased));
        assertFalse(TriggerEvalCache.isPackable(new BlockPos(0, 2048, 0)));
        assertFalse(TriggerEvalCache.isPackable(new BlockPos(0, -2049, 0)));
        assertFalse(TriggerEvalCache.isPackable(new BlockPos(33554432, 0, 0)));
        assertFalse(TriggerEvalCache.isPackable(new BlockPos(-33554433, 0, 0)));
        assertFalse(TriggerEvalCache.isPackable(new BlockPos(0, 0, 33554432)));
        assertFalse(TriggerEvalCache.isPackable(new BlockPos(0, 0, -33554433)));
    }

    @Test
    void testMixinPlayerAdvancementsWakesBeforeRewardsGrantAndVillagerGuardRemoved() throws Exception {
        var method = com.mcfjit.turbo.mixin.MixinPlayerAdvancements.class.getDeclaredMethod(
                "dpturbo$onAwardCompletedBeforeRewards",
                AdvancementHolder.class,
                String.class,
                org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable.class
        );
        var inject = method.getAnnotation(org.spongepowered.asm.mixin.injection.Inject.class);
        assertNotNull(inject);
        assertEquals(1, inject.at().length);
        assertEquals("INVOKE", inject.at()[0].value());
        assertEquals(
                "Lnet/minecraft/advancements/AdvancementRewards;grant(Lnet/minecraft/server/level/ServerPlayer;)V",
                inject.at()[0].target()
        );

        try (var in = AdvancementIndexTest.class.getResourceAsStream("/datapack_turbo.mixins.json")) {
            assertNotNull(in);
            String json = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertFalse(json.contains("MixinAbstractVillagerFilterGuard"),
                    "MixinAbstractVillagerFilterGuard must be removed to preserve Vanilla getOffers() init");
            assertTrue(json.contains("DatapackTurboMixinPlugin"),
                    "datapack_turbo.mixins.json must declare IMixinConfigPlugin");
        }
    }

    @Test
    void testPlayerAdvancementsOwnedBucketGcAndClearCleanup() {
        ConsumeItemTriggerIndex idx = new ConsumeItemTriggerIndex("consume_gc_test");
        PlayerAdvancements pa = stubPA();
        var l1 = listener(
                new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.of(itemPred(Items.APPLE))),
                "apple"
        );
        idx.addListener(pa, l1);
        assertEquals(1, idx.coverageSnapshot().totalListeners());

        WeakReference<PlayerAdvancements> weakPa = new WeakReference<>(pa);
        pa = null;
        for (int i = 0; i < 20 && weakPa.get() != null; i++) {
            System.gc();
            try { Thread.sleep(10); } catch (InterruptedException ignored) {}
        }
        assertNull(weakPa.get(), "TriggerIndex must NOT hold strong references to PlayerAdvancements");
        assertEquals(0, idx.coverageSnapshot().totalListeners());

        PlayerAdvancements pa2 = stubPA();
        idx.addListener(pa2, l1);
        assertEquals(1, idx.coverageSnapshot().totalListeners());
        idx.clear();
        assertEquals(0, idx.coverageSnapshot().totalListeners());
    }

    @Test
    void testStorageValueCanonicalizationAndProviderDeterminismGuards() throws Exception {
        //? if >=1.20.5 {
        net.minecraft.resources.Identifier storageId = parseId("test:my_storage");
        NbtPathArgument.NbtPath path1 = NbtPathArgument.NbtPath.of("a.b[0].val");
        NbtPathArgument.NbtPath path2 = NbtPathArgument.NbtPath.of("a.b[0].val");
        assertNotEquals(path1, path2, "Vanilla NbtPath uses reference equality");

        ValueCheckCondition svCheck1 = (ValueCheckCondition) ValueCheckCondition.hasValue(
                new StorageValue(storageId, path1),
                IntRange.exact(42)
        ).build();
        ValueCheckCondition svCheck2 = (ValueCheckCondition) ValueCheckCondition.hasValue(
                new StorageValue(storageId, path2),
                IntRange.exact(42)
        ).build();

        assertTrue(PredicateDeterminism.isDeterministic(svCheck1, null));
        var key1 = PredicateDeterminism.canonicalValueCheckKey(svCheck1);
        var key2 = PredicateDeterminism.canonicalValueCheckKey(svCheck2);
        assertNotNull(key1);
        assertEquals(key1, key2, "StorageValue keys with identical storage+path string must canonicalize equally");
        assertEquals(key1.hashCode(), key2.hashCode());
        //? }

        ScoreboardNameProvider customModTarget = new ScoreboardNameProvider() {
            @Override
            public ScoreHolder getScoreHolder(LootContext context) {
                return null;
            }

            @Override
            public LootScoreProviderType getType() {
                return null;
            }

            //? if >=1.21.2 {
            @Override
            public Set<net.minecraft.util.context.ContextKey<?>> getReferencedContextParams() {
                return Set.of();
            }
            //? } else {
            //@Override
            //public Set<net.minecraft.world.level.storage.loot.parameters.LootContextParam<?>> getReferencedContextParams() {
            //    return Set.of();
            //}
            //? }
        };
        ValueCheckCondition modScoreTarget = (ValueCheckCondition) ValueCheckCondition.hasValue(
                new ScoreboardValue(customModTarget, "s", 1.0f),
                IntRange.exact(1)
        ).build();
        assertFalse(PredicateDeterminism.isDeterministic(modScoreTarget, null));
        assertNull(PredicateDeterminism.canonicalValueCheckKey(modScoreTarget));

        //? if >=1.20.5 {
        ValueCheckCondition vanillaEnchLvl = (ValueCheckCondition) ValueCheckCondition.hasValue(
                EnchantmentLevelProvider.forEnchantmentLevel(LevelBasedValue.perLevel(2.0f)),
                IntRange.exact(4)
        ).build();
        assertTrue(PredicateDeterminism.isDeterministic(vanillaEnchLvl, null));

        LevelBasedValue customLbv = new LevelBasedValue() {
            @Override public float calculate(int level) { return level; }
            @Override public com.mojang.serialization.MapCodec<? extends LevelBasedValue> codec() { return null; }
        };
        ValueCheckCondition modEnchLvl = (ValueCheckCondition) ValueCheckCondition.hasValue(
                EnchantmentLevelProvider.forEnchantmentLevel(customLbv),
                IntRange.exact(4)
        ).build();
        assertFalse(PredicateDeterminism.isDeterministic(modEnchLvl, null));
        //? }
    }

    @Test
    void testNestedConditionReferenceCachingAndCyclicRefNonDeterminism() throws Exception {
        //? if >=1.20.5 {
        ResourceKey<LootItemCondition> keyA = ResourceKey.create(
                Registries.PREDICATE, parseId("test:outer_a"));
        ResourceKey<LootItemCondition> keyB = ResourceKey.create(
                Registries.PREDICATE, parseId("test:inner_b"));
        ResourceKey<LootItemCondition> keyCycA = ResourceKey.create(
                Registries.PREDICATE, parseId("test:cyc_a"));
        ResourceKey<LootItemCondition> keyCycB = ResourceKey.create(
                Registries.PREDICATE, parseId("test:cyc_b"));
        //? } else {
        //net.minecraft.resources.Identifier keyA = parseId("test:outer_a");
        //net.minecraft.resources.Identifier keyB = parseId("test:inner_b");
        //net.minecraft.resources.Identifier keyCycA = parseId("test:cyc_a");
        //net.minecraft.resources.Identifier keyCycB = parseId("test:cyc_b");
        //? }

        ConditionReference refA = (ConditionReference) ConditionReference.conditionReference(keyA).build();
        ConditionReference refB = (ConditionReference) ConditionReference.conditionReference(keyB).build();
        ConditionReference refCycA = (ConditionReference) ConditionReference.conditionReference(keyCycA).build();
        ConditionReference refCycB = (ConditionReference) ConditionReference.conditionReference(keyCycB).build();

        LootItemCondition leafB = net.minecraft.world.level.storage.loot.predicates.WeatherCheck.weather().build();
        //? if >=1.21.2 {
        Map<ResourceKey<LootItemCondition>, Holder.Reference<LootItemCondition>> table = new HashMap<>();
        Method bindValue = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
        bindValue.setAccessible(true);

        Holder.Reference<LootItemCondition> hA = Holder.Reference.createStandAlone(null, keyA);
        Holder.Reference<LootItemCondition> hB = Holder.Reference.createStandAlone(null, keyB);
        Holder.Reference<LootItemCondition> hCycA = Holder.Reference.createStandAlone(null, keyCycA);
        Holder.Reference<LootItemCondition> hCycB = Holder.Reference.createStandAlone(null, keyCycB);
        bindValue.invoke(hB, leafB);
        bindValue.invoke(hA, AllOfCondition.allOf(List.of(refB)));
        bindValue.invoke(hCycA, AllOfCondition.allOf(List.of(refCycB)));
        bindValue.invoke(hCycB, AllOfCondition.allOf(List.of(refCycA)));
        table.put(keyA, hA);
        table.put(keyB, hB);
        table.put(keyCycA, hCycA);
        table.put(keyCycB, hCycB);

        HolderGetter.Provider resolver = new HolderGetter.Provider() {
            @Override
            public <T> Optional<HolderGetter<T>> lookup(
                    ResourceKey<? extends net.minecraft.core.Registry<? extends T>> key
            ) {
                return Optional.empty();
            }

            @Override
            @SuppressWarnings("unchecked")
            public <T> Optional<Holder.Reference<T>> get(ResourceKey<T> key) {
                return Optional.ofNullable((Holder.Reference<T>) table.get(key));
            }
        };
        //? } else if >=1.20.5 {
        //Map<ResourceKey<LootItemCondition>, Holder.Reference<LootItemCondition>> table = new HashMap<>();
        //Method bindValue = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
        //bindValue.setAccessible(true);
        //
        //Holder.Reference<LootItemCondition> hA = Holder.Reference.createStandAlone(null, keyA);
        //Holder.Reference<LootItemCondition> hB = Holder.Reference.createStandAlone(null, keyB);
        //Holder.Reference<LootItemCondition> hCycA = Holder.Reference.createStandAlone(null, keyCycA);
        //Holder.Reference<LootItemCondition> hCycB = Holder.Reference.createStandAlone(null, keyCycB);
        //bindValue.invoke(hB, leafB);
        //bindValue.invoke(hA, AllOfCondition.allOf(List.of(refB)));
        //bindValue.invoke(hCycA, AllOfCondition.allOf(List.of(refCycB)));
        //bindValue.invoke(hCycB, AllOfCondition.allOf(List.of(refCycA)));
        //table.put(keyA, hA);
        //table.put(keyB, hB);
        //table.put(keyCycA, hCycA);
        //table.put(keyCycB, hCycB);
        //
        //HolderGetter.Provider resolver = new HolderGetter.Provider() {
        //    @Override
        //    public <T> Optional<HolderGetter<T>> lookup(
        //            ResourceKey<? extends net.minecraft.core.Registry<? extends T>> key
        //    ) {
        //        return Optional.empty();
        //    }
        //
        //    @Override
        //    @SuppressWarnings("unchecked")
        //    public <T> Optional<Holder.Reference<T>> get(
        //            ResourceKey<? extends net.minecraft.core.Registry<? extends T>> registryKey,
        //            ResourceKey<T> key
        //    ) {
        //        return Optional.ofNullable((Holder.Reference<T>) table.get(key));
        //    }
        //};
        //? } else {
        //Map<net.minecraft.resources.Identifier, LootItemCondition> table = new HashMap<>();
        //table.put(keyB, leafB);
        //table.put(keyA, AllOfCondition.allOf(List.of(refB)));
        //table.put(keyCycA, AllOfCondition.allOf(List.of(refCycB)));
        //table.put(keyCycB, AllOfCondition.allOf(List.of(refCycA)));
        //
        //LootDataResolver resolver = new LootDataResolver() {
        //    @Override
        //    @SuppressWarnings("unchecked")
        //    public <T> T getElement(LootDataId<T> id) {
        //        if (id.type() == LootDataType.PREDICATE) {
        //            return (T) table.get(id.location());
        //        }
        //        return null;
        //    }
        //};
        //? }

        assertTrue(PredicateDeterminism.isDeterministic(refA, resolver));
        assertFalse(PredicateDeterminism.isDeterministic(refCycA, resolver),
                "Cyclic ConditionReference must be classified as non-deterministic");

        LootContext stubCtx = (LootContext) UNSAFE.allocateInstance(LootContext.class);
        Field resolverField = LootContext.class.getDeclaredField("lootDataResolver");
        resolverField.setAccessible(true);
        resolverField.set(stubCtx, resolver);

        TriggerEvalCache prev = TriggerEvalCache.open(null, stubCtx);
        try {
            TriggerEvalCache cache = TriggerEvalCache.current();
            assertNotNull(cache);
            AtomicInteger innerCalls = new AtomicInteger();
            com.mcfjit.turbo.api.PredicateFastPathSpi.CompiledEvaluator spy = (cond, ctx) -> {
                if (cond == refB) {
                    innerCalls.incrementAndGet();
                    return Boolean.TRUE;
                }
                if (cond == refA) {
                    return cache.tryEvalConditionReference(refB, ctx);
                }
                return null;
            };
            com.mcfjit.turbo.api.PredicateFastPathSpi.register(spy);
            try {
                assertEquals(Boolean.TRUE, cache.tryEvalConditionReference(refA, stubCtx));
                assertEquals(1, innerCalls.get());
                assertEquals(Boolean.TRUE, cache.tryEvalConditionReference(refB, stubCtx));
                assertEquals(1, innerCalls.get(), "Nested ConditionReference B must be cached while evaluating A");
            } finally {
                com.mcfjit.turbo.api.PredicateFastPathSpi.unregister(spy);
            }
        } finally {
            TriggerEvalCache.close(prev);
        }
    }

    @Test
    void testStaticInventoryPredicatesFailClosedOnUnboundHolderSetsWithoutCrashing() {
        InventoryChangeTriggerIndex idx = new InventoryChangeTriggerIndex("inv_static_unbound");
        PlayerAdvancements pa = stubPA();

        //? if >=1.21.5 {
        HolderSet.Named<Enchantment> unboundEnchTag = HolderSet.emptyNamed(null, EnchantmentTags.TREASURE);
        EnchantmentPredicate epUnbound = new EnchantmentPredicate(Optional.of(unboundEnchTag), MinMaxBounds.Ints.ANY);
        DataComponentMatchers enchMatchers = DataComponentMatchers.Builder.components()
                .partial(DataComponentPredicates.ENCHANTMENTS, EnchantmentsPredicate.enchantments(List.of(epUnbound)))
                .build();
        ItemPredicate enchItemPred = new ItemPredicate(Optional.empty(), MinMaxBounds.Ints.ANY, enchMatchers);
        //? } else if >=1.20.5 {
        //HolderSet.Named<Enchantment> unboundEnchTag = HolderSet.emptyNamed(null, EnchantmentTags.TREASURE);
        //EnchantmentPredicate epUnbound = new EnchantmentPredicate(Optional.of(unboundEnchTag), MinMaxBounds.Ints.ANY);
        //ItemPredicate enchItemPred = new ItemPredicate(
        //        Optional.empty(),
        //        MinMaxBounds.Ints.ANY,
        //        DataComponentPredicate.EMPTY,
        //        Map.of(ItemSubPredicates.ENCHANTMENTS, ItemEnchantmentsPredicate.enchantments(List.of(epUnbound)))
        //);
        //? } else {
        //Holder.Reference<Enchantment> unboundEnchRef = Holder.Reference.createStandAlone(
        //        null, ResourceKey.create(Registries.ENCHANTMENT, parseId("minecraft:sharpness")));
        //EnchantmentPredicate epUnbound = new EnchantmentPredicate(Optional.of(unboundEnchRef), MinMaxBounds.Ints.ANY);
        //ItemPredicate enchItemPred = new ItemPredicate(
        //        Optional.empty(), Optional.empty(), MinMaxBounds.Ints.ANY, MinMaxBounds.Ints.ANY,
        //        List.of(epUnbound), List.of(), Optional.empty(), Optional.empty()
        //);
        //? }
        var lUnboundEnch = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(enchItemPred)
        ), "unbound_ench");

        //? if >=1.21.2 {
        HolderSet.Named<Item> unboundItemTag = HolderSet.emptyNamed(BuiltInRegistries.ITEM, ItemTags.PLANKS);
        //? } else {
        //HolderSet.Named<Item> unboundItemTag = HolderSet.emptyNamed(BuiltInRegistries.ITEM.holderOwner(), ItemTags.PLANKS);
        //? }
        ItemPredicate unboundHeadPred = itemPred(Optional.of(unboundItemTag), MinMaxBounds.Ints.ANY);
        EntityPredicate epBoundHead = EntityPredicate.Builder.entity()
                .equipment(EntityEquipmentPredicate.Builder.equipment().head(
                        //? if >=1.21.2 {
                        ItemPredicate.Builder.item().of(BuiltInRegistries.ITEM, Items.DIAMOND_HELMET)
                        //? } else {
                        //ItemPredicate.Builder.item().of(Items.DIAMOND_HELMET)
                        //? }
                ).build())
                .build();
        EntityPredicate epWithUnboundEquip = EntityPredicate.Builder.entity()
                //? if >=1.20.5 {
                .equipment(new EntityEquipmentPredicate(
                        Optional.of(unboundHeadPred),
                        Optional.empty(), Optional.empty(), Optional.empty(),
                        Optional.empty(), Optional.empty(), Optional.empty()
                ))
                //? } else {
                //.equipment(new EntityEquipmentPredicate(
                //        Optional.of(unboundHeadPred),
                //        Optional.empty(), Optional.empty(), Optional.empty(),
                //        Optional.empty(), Optional.empty()
                //))
                //? }
                .build();
        var lUnboundEquip = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.of(EntityPredicate.wrap(epWithUnboundEquip)),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of()
        ), "unbound_equip");

        var lBoundEquip = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.of(EntityPredicate.wrap(epBoundHead)),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of()
        ), "bound_equip");

        assertDoesNotThrow(() -> idx.addListener(pa, lUnboundEnch));
        assertDoesNotThrow(() -> idx.addListener(pa, lUnboundEquip));
        assertDoesNotThrow(() -> idx.addListener(pa, lBoundEquip));

        assertEquals(0, InventoryChangeTriggerIndex.extractRequiredEquipmentMask(lUnboundEquip.trigger()));
        assertEquals(1, InventoryChangeTriggerIndex.extractRequiredEquipmentMask(lBoundEquip.trigger()));
        assertEquals(InventoryChangeTriggerIndex.ComponentGate.NONE,
                InventoryChangeTriggerIndex.classifyComponentGate(enchItemPred));

        IndexCoverageSnapshot cov = idx.coverageSnapshot();
        assertEquals(3, cov.totalListeners());
        assertEquals(1, cov.gatedListeners());
        assertEquals(2, cov.wildcardListeners());
    }

    @Test
    void testMixinPluginVersionGatingAndZeroRedirects() throws Exception {
        DatapackTurboMixinPlugin plugin = new DatapackTurboMixinPlugin();
        plugin.onLoad("com.mcfjit.turbo.mixin");

        //? if >=1.21.6 {
        assertFalse(plugin.isPre1216(), "MC >=1.21.6 has ValueOutput and must disable pre-1.21.6 mixins");
        assertEquals(List.of(
                "MixinPlayerValueOutputFilterGuard",
                "AccessorEntityCustomData",
                "AccessorEnchantmentsPredicate",
                "AccessorCustomDataTag",
                "InvokerBaseContainerBlockEntity",
                "MixinPatchedDataComponentMap",
                "MixinItemStack"), plugin.getMixins());
        assertFalse(plugin.shouldApplyMixin(
                "net.minecraft.world.entity.player.Player",
                "com.mcfjit.turbo.mixin.MixinPlayerFilterGuard"));
        assertTrue(plugin.shouldApplyMixin(
                "net.minecraft.world.entity.player.Player",
                "com.mcfjit.turbo.mixin.MixinPlayerValueOutputFilterGuard"));
        //? } else if >=1.20.5 {
        //assertTrue(plugin.isPre1216(), "MC <1.21.6 lacks ValueOutput and must enable MixinPlayerFilterGuard");
        //assertEquals(List.of(
        //        "MixinPlayerFilterGuard",
        //        "AccessorMarkerData",
        //        "AccessorEnchantmentsPredicate",
        //        "AccessorCustomDataTag",
        //        "InvokerBaseContainerBlockEntity",
        //        "MixinPatchedDataComponentMap",
        //        "MixinItemStack"), plugin.getMixins());
        //assertTrue(plugin.shouldApplyMixin(
        //        "net.minecraft.world.entity.player.Player",
        //        "com.mcfjit.turbo.mixin.MixinPlayerFilterGuard"));
        //? } else {
        //assertTrue(plugin.isPre1216(), "MC <1.21.6 lacks ValueOutput and must enable MixinPlayerFilterGuard");
        //assertEquals(List.of("MixinPlayerFilterGuard", "AccessorMarkerData"), plugin.getMixins());
        //assertTrue(plugin.shouldApplyMixin(
        //        "net.minecraft.world.entity.player.Player",
        //        "com.mcfjit.turbo.mixin.MixinPlayerFilterGuard"));
        //? }

        // Enforce ADR-6 invariant: ZERO @Redirect annotations anywhere in datapack-turbo mixins!
        Class<?>[] checkedMixins = {
                com.mcfjit.turbo.mixin.MixinLocationPredicate.class,
                com.mcfjit.turbo.mixin.MixinEntity.class,
                com.mcfjit.turbo.mixin.MixinDataCommands.class,
                com.mcfjit.turbo.mixin.MixinExecuteCommand.class,
                com.mcfjit.turbo.mixin.MixinLivingEntityFilterGuard.class,
                com.mcfjit.turbo.mixin.MixinServerPlayerFilterGuard.class,
                com.mcfjit.turbo.mixin.MixinSimpleCriterionTrigger.class,
                com.mcfjit.turbo.mixin.MixinContextAwarePredicate.class,
                com.mcfjit.turbo.mixin.MixinConditionReference.class,
                com.mcfjit.turbo.mixin.MixinNbtPath.class,
                com.mcfjit.turbo.mixin.MixinPlayerAdvancements.class
        };
        for (Class<?> mixinClass : checkedMixins) {
            for (Method m : mixinClass.getDeclaredMethods()) {
                assertNull(
                        m.getAnnotation(org.spongepowered.asm.mixin.injection.Redirect.class),
                        "ADR-6 forbids @Redirect; found on " + mixinClass.getSimpleName() + "#" + m.getName()
                );
            }
        }
    }

    @Test
    void testSharedStaticIndexAcross200PlayersDeduplicatesAnalysisIsolatesGrantRevokeAndCompactsOnReload() {
        final int numPlayers = 200;
        PlayerAdvancements[] players = new PlayerAdvancements[numPlayers];
        for (int p = 0; p < numPlayers; p++) {
            players[p] = stubPA();
        }

        // 1. PlayerTriggerIndex: 3 criteria (parked, gated, spatial) across 200 players
        Map<PlayerAdvancements, Set<net.minecraft.resources.Identifier>> completedByPlayer = new java.util.IdentityHashMap<>();
        PlayerTriggerIndex playerIdx = new PlayerTriggerIndex("location_200p", (pa, advId) -> {
            Set<net.minecraft.resources.Identifier> s = completedByPlayer.get(pa);
            return s != null && s.contains(advId);
        });
        net.minecraft.resources.Identifier prereq = parseId("test:prereq_200p");
        var lParked = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(
                EntityPredicate.Builder.entity()
                        .subPredicate(PlayerPredicate.Builder.player().checkAdvancementDone(prereq, true).build())
                        .build()))), "parked_200");
        //? if >=1.20.5 {
        ResourceKey<LootItemCondition> refKey = ResourceKey.create(
                Registries.PREDICATE, parseId("test:gate_200"));
        var lGated = listener(new PlayerTrigger.TriggerInstance(Optional.of(
                ContextAwarePredicate.create(ConditionReference.conditionReference(refKey).build()))), "gated_200");
        //? } else {
        //var lGated = listener(new PlayerTrigger.TriggerInstance(Optional.of(
        //        ContextAwarePredicate.create(ConditionReference.conditionReference(parseId("test:gate_200")).build()))), "gated_200");
        //? }
        var lNether = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(
                EntityPredicate.Builder.entity().located(LocationPredicate.Builder.inDimension(Level.NETHER)).build()))), "nether_200");

        // 2. InventoryChangeTriggerIndex: 2 criteria (single-item + multi-item) across 200 players
        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("inv_200p");
        var lDiamond = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(itemPred(Items.DIAMOND))
        ), "diamond_200");
        var lMulti = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.IRON_INGOT), itemPred(Items.GOLD_INGOT))
        ), "multi_200");

        // 3. ConsumeItemTriggerIndex, EntityEventTriggerIndex, ItemUsedOnLocationTriggerIndex, RecipeCraftedTriggerIndex
        ConsumeItemTriggerIndex consumeIdx = new ConsumeItemTriggerIndex("consume_200p");
        var lApple = listener(new ConsumeItemTrigger.TriggerInstance(Optional.empty(), Optional.of(itemPred(Items.APPLE))), "apple_200");

        EntityEventTriggerIndex<KilledTrigger.TriggerInstance> killIdx = new EntityEventTriggerIndex<>(
                "kill_200p",
                inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                        PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entityPredicate().orElse(null)), null)
        );
        var lZombie = listener(new KilledTrigger.TriggerInstance(
                Optional.empty(),
                Optional.of(EntityPredicate.wrap(EntityPredicate.Builder.entity()
                        //? if >=1.21.2 {
                        .entityType(EntityTypePredicate.of(BuiltInRegistries.ENTITY_TYPE, EntityType.ZOMBIE)).build())),
                        //? } else {
                        //.entityType(EntityTypePredicate.of(EntityType.ZOMBIE)).build())),
                        //? }
                Optional.empty()
        ), "zombie_200");

        ItemUsedOnLocationTriggerIndex locBlockIdx = new ItemUsedOnLocationTriggerIndex("placed_200p");
        var lBarrel = listener(new ItemUsedOnLocationTrigger.TriggerInstance(
                Optional.empty(),
                Optional.of(ContextAwarePredicate.create(
                        LootItemBlockStatePropertyCondition.hasBlockStateProperties(Blocks.BARREL).build()))
        ), "barrel_200");

        RecipeCraftedTriggerIndex recipeIdx = new RecipeCraftedTriggerIndex("recipe_200p");
        //? if >=1.21.2 {
        ResourceKey<Recipe<?>> rTorch = ResourceKey.create(Registries.RECIPE, parseId("minecraft:torch"));
        //? } else {
        //net.minecraft.resources.Identifier rTorch = parseId("minecraft:torch");
        //? }
        var lTorch = listener(new RecipeCraftedTrigger.TriggerInstance(Optional.empty(), rTorch, List.of()), "torch_200");

        for (int p = 0; p < numPlayers; p++) {
            PlayerAdvancements pa = players[p];
            // Create fresh Listener instances per player (mirroring Vanilla PlayerAdvancements.registerListeners!)
            playerIdx.addListener(pa, listener(lParked.trigger(), "parked_200"));
            playerIdx.addListener(pa, listener(lGated.trigger(), "gated_200"));
            playerIdx.addListener(pa, listener(lNether.trigger(), "nether_200"));
            invIdx.addListener(pa, listener(lDiamond.trigger(), "diamond_200"));
            invIdx.addListener(pa, listener(lMulti.trigger(), "multi_200"));
            consumeIdx.addListener(pa, listener(lApple.trigger(), "apple_200"));
            killIdx.addListener(pa, listener(lZombie.trigger(), "zombie_200"));
            locBlockIdx.addListener(pa, listener(lBarrel.trigger(), "barrel_200"));
            recipeIdx.addListener(pa, listener(lTorch.trigger(), "torch_200"));
        }

        // Static analysis MUST have executed ONCE per unique criterion, NOT 200x!
        assertEquals(3, playerIdx.staticAnalysisCount());
        assertEquals(3, playerIdx.sharedActiveEntryCount());
        assertEquals(2, invIdx.staticAnalysisCount());
        assertEquals(2, invIdx.sharedActiveEntryCount());
        assertEquals(1, consumeIdx.staticAnalysisCount());
        assertEquals(1, killIdx.staticAnalysisCount());
        assertEquals(1, locBlockIdx.staticAnalysisCount());
        assertEquals(1, recipeIdx.staticAnalysisCount());

        // Coverage across all 200 players reports accurate per-player totals
        IndexCoverageSnapshot pCov = playerIdx.coverageSnapshot();
        assertEquals(numPlayers, pCov.playerCount());
        assertEquals(numPlayers * 3, pCov.totalListeners());
        assertEquals(numPlayers, pCov.parkedListeners());
        assertEquals(numPlayers, pCov.gatedListeners());
        assertEquals(numPlayers, pCov.indexedListeners());

        // Per-player isolation: wake prereq ONLY for player 0, grant diamond ONLY for player 0
        completedByPlayer.computeIfAbsent(players[0], k -> new HashSet<>()).add(prereq);
        playerIdx.onAdvancementCompleted(players[0], prereq);
        assertEquals(numPlayers - 1, playerIdx.coverageSnapshot().parkedListeners(),
                "Waking prerequisite for player 0 must leave the other 199 players parked");

        invIdx.removeListener(players[0], listener(lDiamond.trigger(), "diamond_200"));
        assertFalse(InventoryChangeTestHelper.candidateListenersFor(invIdx, players[0], new ItemStack(Items.DIAMOND)).contains(lDiamond));
        assertTrue(InventoryChangeTestHelper.candidateListenersFor(invIdx, players[1], new ItemStack(Items.DIAMOND)).contains(lDiamond),
                "Removing listener for player 0 must not affect player 1's active BitSet");

        // Per-player isolation: different AdvancementHolder instances with same ID must NOT alias!
        Advancement reloadedAdv = Advancement.Builder.advancement()
                .build(parseId("test:dummy")).value();
        AdvancementHolder reloadedHolder = new AdvancementHolder(parseId("test:dummy"), reloadedAdv);
        assertEquals(DUMMY_ADV, reloadedHolder);
        assertNotSame(DUMMY_ADV, reloadedHolder);
        var lReloadedApple = new CriterionTrigger.Listener<>(lApple.trigger(), reloadedHolder, "apple_200");
        consumeIdx.addListener(players[0], lReloadedApple);
        assertEquals(2, consumeIdx.sharedActiveEntryCount(),
                "Distinct AdvancementHolder instances (e.g. reload or coexisting servers) must not alias");

        // Reload cleanup: removing all listeners from all 200 players evicts shared static state cleanly
        for (int p = 0; p < numPlayers; p++) {
            playerIdx.removeAllListeners(players[p]);
            invIdx.removeAllListeners(players[p]);
            consumeIdx.removeAllListeners(players[p]);
            killIdx.removeAllListeners(players[p]);
            locBlockIdx.removeAllListeners(players[p]);
            recipeIdx.removeAllListeners(players[p]);
        }
        assertEquals(0, playerIdx.sharedActiveEntryCount());
        assertEquals(0, invIdx.sharedActiveEntryCount());
        assertEquals(0, consumeIdx.sharedActiveEntryCount());
        assertEquals(0, killIdx.sharedActiveEntryCount());
        assertEquals(0, locBlockIdx.sharedActiveEntryCount());
        assertEquals(0, recipeIdx.sharedActiveEntryCount());
    }

    @Test
    void testTriggerEvalCachePoolingReentrantSafetyAndLazyLootContext() throws Exception {
        LootContext ctx1 = (LootContext) UNSAFE.allocateInstance(LootContext.class);
        LootContext ctx2 = (LootContext) UNSAFE.allocateInstance(LootContext.class);

        // 1. Depth-0 sequential open/close reuses the exact same pooled TriggerEvalCache instance
        TriggerEvalCache first;
        TriggerEvalCache prev1 = TriggerEvalCache.open(null, null);
        assertNull(prev1);
        try {
            first = TriggerEvalCache.current();
            assertNotNull(first);
            assertNull(first.lootContext());
            assertFalse(first.matchesContext(ctx1));
            first.setLootContext(ctx1);
            assertTrue(first.matchesContext(ctx1));
        } finally {
            TriggerEvalCache.close(prev1);
        }
        assertNull(TriggerEvalCache.current(), "Closed pooled cache must report current() == null");

        TriggerEvalCache second;
        TriggerEvalCache prev2 = TriggerEvalCache.open(null, ctx1);
        assertNull(prev2);
        try {
            second = TriggerEvalCache.current();
            assertSame(first, second, "Depth-0 TriggerEvalCache must be pooled and reused across ticks");
            assertTrue(second.matchesContext(ctx1));

            // 2. Reentrant nested open allocates a distinct nested instance and preserves outer intact
            TriggerEvalCache outerPrev = TriggerEvalCache.open(null, ctx2);
            assertSame(second, outerPrev);
            try {
                TriggerEvalCache nested = TriggerEvalCache.current();
                assertNotNull(nested);
                assertNotSame(second, nested, "Reentrant depth-1 open must allocate a distinct nested cache");
                assertTrue(nested.matchesContext(ctx2));
                assertFalse(nested.matchesContext(ctx1));
            } finally {
                TriggerEvalCache.close(outerPrev);
            }
            assertSame(second, TriggerEvalCache.current(), "Nested close must restore outer pooled cache");
            assertTrue(second.matchesContext(ctx1), "Outer cache context must remain intact after nested close");
        } finally {
            TriggerEvalCache.close(prev2);
        }
        assertNull(TriggerEvalCache.current());

        // 3. Reload-scoped PredicateDeterminism canonical key cache hits & clears cleanly
        ValueCheckCondition vc = (ValueCheckCondition) ValueCheckCondition.hasValue(
                ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "cache_score"),
                IntRange.exact(7)
        ).build();
        var k1 = PredicateDeterminism.cachedCanonicalValueCheckKey(vc);
        var k2 = PredicateDeterminism.cachedCanonicalValueCheckKey(vc);
        assertNotNull(k1);
        assertSame(k1, k2, "cachedCanonicalValueCheckKey must return the same cached instance on hit");
        PredicateDeterminism.clearCaches();
        var k3 = PredicateDeterminism.cachedCanonicalValueCheckKey(vc);
        assertEquals(k1, k3);
        assertNotSame(k1, k3, "clearCaches() must evict cached canonical keys cleanly");
    }
}
