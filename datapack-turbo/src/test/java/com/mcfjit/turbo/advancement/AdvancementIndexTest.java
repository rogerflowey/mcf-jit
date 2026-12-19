package com.mcfjit.turbo.advancement;

import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.BlockPredicate;
import net.minecraft.advancements.criterion.ConsumeItemTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
//? if >=1.21.5 {
import net.minecraft.advancements.criterion.DataComponentMatchers;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.core.component.predicates.TrimPredicate;
//? } else {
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
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
import net.minecraft.core.BlockPos;
import net.minecraft.core.HolderSet;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.Bootstrap;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.tags.ItemTags;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
//? if >=1.21.2 {
import net.minecraft.world.item.crafting.Recipe;
//? }
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.loot.IntRange;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemEntityPropertyCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
import net.minecraft.world.level.storage.loot.providers.number.UniformGenerator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Pillar 2 advancement trigger indices, wildcard fallbacks,
 * multi-item AND semantics, component gates, determinism classification,
 * Tier-1 advancement parking/wakeup, and reload cleanup.
 */
class AdvancementIndexTest {

    private static Unsafe UNSAFE;
    private static AdvancementHolder DUMMY_ADV;

    @BeforeAll
    static void initBootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        Field uf = Unsafe.class.getDeclaredField("theUnsafe");
        uf.setAccessible(true);
        UNSAFE = (Unsafe) uf.get(null);

        Advancement adv = Advancement.Builder.advancement().build(Identifier.parse("test:dummy")).value();
        DUMMY_ADV = new AdvancementHolder(Identifier.parse("test:dummy"), adv);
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
        //? } else {
        //return new ItemPredicate(items, count, DataComponentPredicate.EMPTY, Map.of());
        //? }
    }

    private static ItemPredicate itemPred(Item... items) {
        HolderSet<Item> hs = HolderSet.direct(Item::builtInRegistryHolder, items);
        return itemPred(Optional.of(hs), MinMaxBounds.Ints.ANY);
    }

    @Test
    void testInventoryChangeSingleItemMultiItemWildcardAndEmptyStack() {
        InventoryChangeTriggerIndex idx = new InventoryChangeTriggerIndex("inventory_changed");
        PlayerAdvancements pa = stubPA();

        // 1. Single concrete item (diamond)
        var lDiamond = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND))
        ), "diamond");

        // 2. Multi-item AND [iron_ingot, gold_ingot] -> must be indexed under BOTH iron and gold!
        var lMulti = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.IRON_INGOT), itemPred(Items.GOLD_INGOT))
        ), "iron_and_gold");

        // 3. Multi-item with duplicate item in predicates [emerald, emerald] -> must deduplicate!
        var lMultiDup = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.EMERALD), itemPred(Items.EMERALD))
        ), "double_emerald");

        // 4. Non-ANY slots -> MUST fall into wildcardListeners!
        var lSlots = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                new InventoryChangeTrigger.TriggerInstance.Slots(
                        MinMaxBounds.Ints.atLeast(5), MinMaxBounds.Ints.ANY, MinMaxBounds.Ints.ANY),
                List.of(itemPred(Items.DIRT))
        ), "slots_non_any");

        // 5. Empty items -> MUST fall into wildcardListeners!
        var lEmptyItems = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of()
        ), "empty_items");

        // 6. Zero-allowing count -> MUST fall into wildcardListeners!
        var lZeroCount = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(
                        Optional.of(HolderSet.direct(Items.COAL.builtInRegistryHolder())),
                        MinMaxBounds.Ints.atMost(2)
                ))
        ), "zero_count");

        // 7. Wildcard item with TrimPredicate -> component-gated (skipped on plain items!)
        //? if >=1.21.5 {
        DataComponentMatchers trimMatchers = DataComponentMatchers.Builder.components()
                .partial(DataComponentPredicates.ARMOR_TRIM, new TrimPredicate(Optional.empty(), Optional.empty()))
                .build();
        ItemPredicate trimPred = new ItemPredicate(Optional.empty(), MinMaxBounds.Ints.ANY, trimMatchers);
        //? } else {
        //ItemPredicate trimPred = new ItemPredicate(
        //        Optional.empty(),
        //        MinMaxBounds.Ints.ANY,
        //        DataComponentPredicate.EMPTY,
        //        Map.of(ItemSubPredicates.ARMOR_TRIM, new ItemTrimPredicate(Optional.empty(), Optional.empty()))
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

        // Coverage check: 3 item-indexed, 1 component-gated, 3 wildcards
        IndexCoverageSnapshot cov = idx.coverageSnapshot();
        assertEquals(7, cov.totalListeners());
        assertEquals(3, cov.indexedListeners());
        assertEquals(1, cov.gatedListeners());
        assertEquals(3, cov.wildcardListeners());

        // First Cobblestone trigger after add (/reload): runs one-shot initial multi-item scan,
        // so wildcards + lMulti + lMultiDup are returned (still NOT diamond or trim!).
        var firstCobbleCands = idx.candidateListenersFor(pa, new ItemStack(Items.COBBLESTONE));
        assertEquals(Set.of(lSlots, lEmptyItems, lZeroCount, lMulti, lMultiDup), new HashSet<>(firstCobbleCands));

        // Second Cobblestone trigger (steady state after initial scan drained):
        // ONLY the 3 wildcards should be returned (NOT diamond, multi, dup, trim!)
        var cobbleCands = idx.candidateListenersFor(pa, new ItemStack(Items.COBBLESTONE));
        assertEquals(Set.of(lSlots, lEmptyItems, lZeroCount), new HashSet<>(cobbleCands));

        // Diamond: lDiamond + 3 wildcards
        var diamondCands = idx.candidateListenersFor(pa, new ItemStack(Items.DIAMOND));
        assertTrue(diamondCands.contains(lDiamond));
        assertFalse(diamondCands.contains(lMulti));
        assertFalse(diamondCands.contains(lTrim));
        assertEquals(4, diamondCands.size());

        // Iron AND Gold: both trigger lMulti!
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.IRON_INGOT)).contains(lMulti));
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.GOLD_INGOT)).contains(lMulti));

        // Emerald: lMultiDup appears ONCE (deduplicated!)
        var emeraldCands = idx.candidateListenersFor(pa, new ItemStack(Items.EMERALD));
        long dupCount = emeraldCands.stream().filter(l -> l == lMultiDup).count();
        assertEquals(1, dupCount, "Duplicate item predicates must not produce duplicate candidate evaluations");

        // Empty stack: returns wildcards + multi-item listeners (safe for full-inventory checks)
        var emptyCands = idx.candidateListenersFor(pa, ItemStack.EMPTY);
        assertTrue(emptyCands.contains(lSlots));
        assertTrue(emptyCands.contains(lEmptyItems));
        assertTrue(emptyCands.contains(lZeroCount));
        assertTrue(emptyCands.contains(lMulti));
        assertFalse(emptyCands.contains(lDiamond));

        // Removal cleans up all item buckets cleanly
        idx.removeListener(pa, lMulti);
        assertFalse(idx.candidateListenersFor(pa, new ItemStack(Items.IRON_INGOT)).contains(lMulti));
        assertFalse(idx.candidateListenersFor(pa, new ItemStack(Items.GOLD_INGOT)).contains(lMulti));

        // Reload / removeAllListeners clears everything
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
        // Until bound, unbound tag listener MUST be conservatively evaluated as a candidate!
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.OAK_PLANKS)).contains(lTag));
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.STONE)).contains(lTag));
    }

    @Test
    void testRecipeCraftedIndexO1AndRemoval() {
        RecipeCraftedTriggerIndex idx = new RecipeCraftedTriggerIndex("recipe_crafted");
        PlayerAdvancements pa = stubPA();

        //? if >=1.21.2 {
        ResourceKey<Recipe<?>> r1 = ResourceKey.create(Registries.RECIPE, Identifier.parse("minecraft:torch"));
        ResourceKey<Recipe<?>> r2 = ResourceKey.create(Registries.RECIPE, Identifier.parse("minecraft:bread"));
        //? } else {
        //Identifier r1 = Identifier.parse("minecraft:torch");
        //Identifier r2 = Identifier.parse("minecraft:bread");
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
        Set<Identifier> completed = new HashSet<>();
        PlayerTriggerIndex idx = new PlayerTriggerIndex("location", (pa, advId) -> completed.contains(advId));
        PlayerAdvancements pa = stubPA();

        Identifier prereqA = Identifier.parse("test:prereq_a");
        Identifier prereqB = Identifier.parse("test:prereq_b");

        // 1. Tier-1 parked listener requiring prereqA == true AND prereqB == true
        EntityPredicate epAdv = EntityPredicate.Builder.entity()
                .subPredicate(PlayerPredicate.Builder.player()
                        .checkAdvancementDone(prereqA, true)
                        .checkAdvancementDone(prereqB, true)
                        .build())
                .build();
        var lAdv = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epAdv))), "meta_adv");

        // 2. Tier-2 ConditionReference gated listener
        ResourceKey<LootItemCondition> refKey = ResourceKey.create(Registries.PREDICATE, Identifier.parse("vr:setting/biome"));
        ContextAwarePredicate capRef = ContextAwarePredicate.create(
                ConditionReference.conditionReference(refKey).build()
        );
        var lRef = listener(new PlayerTrigger.TriggerInstance(Optional.of(capRef)), "ref_gated");

        // 3. Tier-2 ValueCheckCondition gated listener (ScoreboardValue >= 1)
        ContextAwarePredicate capVal = ContextAwarePredicate.create(
                ValueCheckCondition.hasValue(
                        ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "refresh_carrot"),
                        IntRange.lowerBound(1)
                ).build()
        );
        var lVal = listener(new PlayerTrigger.TriggerInstance(Optional.of(capVal)), "val_gated");

        // 4. Tier-3 dimension-scoped listener (Nether)
        EntityPredicate epNether = EntityPredicate.Builder.entity()
                .located(LocationPredicate.Builder.inDimension(Level.NETHER))
                .build();
        var lNether = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epNether))), "nether");

        // 5. Tier-3 Y-bound fast-reject listener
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

        // Complete prereqA -> still missing prereqB, so remains parked!
        completed.add(prereqA);
        idx.onAdvancementCompleted(pa, prereqA);
        assertEquals(1, idx.coverageSnapshot().parkedListeners());

        // Complete prereqB -> wakes up and moves out of parked!
        completed.add(prereqB);
        idx.onAdvancementCompleted(pa, prereqB);
        assertEquals(0, idx.coverageSnapshot().parkedListeners());

        idx.removeAllListeners(pa);
        assertEquals(0, idx.coverageSnapshot().totalListeners());
    }

    @Test
    void testDeterminismClassifierConservativeOnRandomConditions() {
        // Deterministic conditions
        LootItemCondition scoreCheck = ValueCheckCondition.hasValue(
                ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "foo"),
                IntRange.range(1, 10)
        ).build();
        assertTrue(PredicateDeterminism.isDeterministic(scoreCheck, null));
        assertNotNull(PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck));

        // Canonical key structural equality for ValueCheckCondition (despite IntRange lacking equals!)
        LootItemCondition scoreCheck2 = ValueCheckCondition.hasValue(
                ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "foo"),
                IntRange.range(1, 10)
        ).build();
        assertEquals(
                PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck),
                PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck2)
        );

        // Non-deterministic conditions MUST return false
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
        // EntityType extraction from KilledTrigger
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

        // Block extraction from LootItemBlockStatePropertyCondition & zero-offset LocationCheck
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
                        new BlockPos(0, -1, 0) // non-zero offset -> MUST NOT extract!
                ).build()
        );
        assertNull(PredicateConstraintExtractor.extractRequiredBlocks(capLocOffset),
                "Non-zero offset LocationCheck must conservatively return null");

        // ConsumeItemTriggerIndex coverage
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
        // PlayerAdvancements.removeListener constructs a NEW Listener record equal by value (not ==).
        // Verify every TriggerIndex removes listeners by value equality cleanly!
        PlayerAdvancements pa = stubPA();

        var invInst = new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(), InventoryChangeTrigger.TriggerInstance.Slots.ANY, List.of(itemPred(Items.DIAMOND))
        );
        InventoryChangeTriggerIndex invIdx = new InventoryChangeTriggerIndex("inv");
        invIdx.addListener(pa, listener(invInst, "c1"));
        invIdx.removeListener(pa, listener(invInst, "c1")); // distinct Listener instance, equal value!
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

        // Eligible multi-item: no player predicate, min >= 1, unbounded max, non-empty HolderSet
        var lDiamondEmerald = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Items.DIAMOND), itemPred(Items.EMERALD))
        ), "diamond_and_emerald");

        // Bounded max on multi-item -> MUST go to wildcardListeners (always evaluated)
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

        // Empty HolderSet on multi-item -> MUST go to wildcardListeners
        var lEmptyHolderSet = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(
                        itemPred(Optional.of(HolderSet.empty()), MinMaxBounds.Ints.ANY),
                        itemPred(Items.EMERALD)
                )
        ), "empty_holderset_multi");

        // Multi-item with player predicate -> MUST go to wildcardListeners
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

        // 1st unrelated trigger (dirt) after add / reload: MUST include lDiamondEmerald once!
        var dirt1 = idx.candidateListenersFor(pa, new ItemStack(Items.DIRT));
        assertTrue(dirt1.contains(lDiamondEmerald), "Initial one-shot scan must check multi-item on unrelated stack");
        assertTrue(dirt1.contains(lBoundedMax));
        assertTrue(dirt1.contains(lEmptyHolderSet));
        assertTrue(dirt1.contains(lWithPlayer));

        // 2nd unrelated trigger (dirt): lDiamondEmerald is now drained and skipped in O(1),
        // while bounded-max, empty-holderset, and player-predicated listeners remain wildcards.
        var dirt2 = idx.candidateListenersFor(pa, new ItemStack(Items.DIRT));
        assertFalse(dirt2.contains(lDiamondEmerald), "Steady-state unrelated trigger must skip multi-item in O(1)");
        assertEquals(Set.of(lBoundedMax, lEmptyHolderSet, lWithPlayer), new HashSet<>(dirt2));

        // Trigger on indexed item (diamond or emerald) wakes lDiamondEmerald
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.DIAMOND)).contains(lDiamondEmerald));
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.EMERALD)).contains(lDiamondEmerald));

        // After revoke: re-enqueued into one-shot scan, then drained again
        idx.onAdvancementRevoked(pa, DUMMY_ADV.id());
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.DIRT)).contains(lDiamondEmerald));
        assertFalse(idx.candidateListenersFor(pa, new ItemStack(Items.DIRT)).contains(lDiamondEmerald));
    }

    @Test
    void testEmptyStackMatchesAirIndexedCriteriaAcrossTriggers() {
        PlayerAdvancements pa = stubPA();
        ItemPredicate airPred = itemPred(Items.AIR);
        assertTrue(airPred.test(ItemStack.EMPTY), "Vanilla ItemPredicate(minecraft:air) matches ItemStack.EMPTY");

        // 1. PlayerInteractTrigger via EntityEventTriggerIndex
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

        // 2. ConsumeItemTriggerIndex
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

        // 3. ItemUsedOnLocationTriggerIndex (match_tool minecraft:air)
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
        }
    }
}
