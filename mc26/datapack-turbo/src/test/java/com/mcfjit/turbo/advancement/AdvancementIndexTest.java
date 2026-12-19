package com.mcfjit.turbo.advancement;

import net.minecraft.SharedConstants;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.predicates.BlockPredicate;
import net.minecraft.advancements.predicates.DataComponentMatchers;
import net.minecraft.advancements.predicates.ItemPredicate;
import net.minecraft.advancements.predicates.LocationPredicate;
import net.minecraft.advancements.predicates.MinMaxBounds;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.predicates.entity.EntityTypePredicate;
import net.minecraft.advancements.predicates.entity.PlayerPredicate;
import net.minecraft.advancements.triggers.ConsumeItemTrigger;
import net.minecraft.advancements.triggers.InventoryChangeTrigger;
import net.minecraft.advancements.triggers.ItemUsedOnLocationTrigger;
import net.minecraft.advancements.triggers.KilledTrigger;
import net.minecraft.advancements.triggers.PlayerInteractTrigger;
import net.minecraft.advancements.triggers.PlayerTrigger;
import net.minecraft.advancements.triggers.RecipeCraftedTrigger;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.predicates.DataComponentPredicates;
import net.minecraft.core.component.predicates.TrimPredicate;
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
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LootItemRandomChanceCondition;
import net.minecraft.world.level.storage.loot.predicates.MatchTool;
//? if >=26.3 {
import net.minecraft.world.entity.EntityTypes;
import net.minecraft.world.level.storage.loot.IntRangePredicate;
import net.minecraft.world.level.storage.loot.predicates.IntValueCheck;
import net.minecraft.world.level.storage.loot.predicates.MatchBlock;
import net.minecraft.world.level.storage.loot.providers.number.ints.ConstantValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.ScoreboardValue;
import net.minecraft.world.level.storage.loot.providers.number.ints.UniformGenerator;
import net.minecraft.world.level.storage.loot.providers.score.ContextScoreboardNameProvider;
//? } else {
//import net.minecraft.advancements.triggers.CriterionTrigger;
//import net.minecraft.advancements.criterion.ContextAwarePredicate;
//import net.minecraft.world.level.storage.loot.IntRange;
//import net.minecraft.world.level.storage.loot.predicates.ConditionReference;
//import net.minecraft.world.level.storage.loot.predicates.LootItemBlockStatePropertyCondition;
//import net.minecraft.world.level.storage.loot.predicates.ValueCheckCondition;
//import net.minecraft.world.level.storage.loot.providers.number.ScoreboardValue;
//import net.minecraft.world.level.storage.loot.providers.number.UniformGenerator;
//? }
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import sun.misc.Unsafe;

import java.lang.reflect.Field;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Unit tests for Pillar 2 advancement trigger indices, wildcard fallbacks,
 * multi-item AND semantics, component gates, determinism classification,
 * Tier-1 advancement parking/wakeup, and reload cleanup across MC 26.1.2 / 26.3 / 26.4.1.
 */
class AdvancementIndexTest {

    private static Unsafe UNSAFE;
    private static AdvancementHolder DUMMY_ADV;

    @BeforeAll
    static void initBootstrap() throws Exception {
        SharedConstants.tryDetectVersion();
        Bootstrap.bootStrap();
        // MC 26.x binds item default components on Holder.Reference during registry finalize; bind empty defaults for unit tests.
        BuiltInRegistries.ITEM.listElements().forEach(ref -> {
            if (!ref.areComponentsBound()) {
                ref.bindComponents(DataComponentMap.EMPTY);
            }
        });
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

    private static <T extends SimpleCriterionTrigger.SimpleInstance> TriggerEntry<T> listener(
            T instance, String criterion
    ) {
        //? if >=26.3 {
        return new TriggerEntry<>(instance, new PlayerAdvancements.TriggerInstanceKey(DUMMY_ADV, criterion));
        //? } else {
        //return new TriggerEntry<>(new CriterionTrigger.Listener<>(instance, DUMMY_ADV, criterion));
        //? }
    }

    private static ItemPredicate itemPred(Optional<HolderSet<Item>> items, MinMaxBounds.Ints count) {
        return new ItemPredicate(items, count, DataComponentMatchers.ANY);
    }

    private static ItemPredicate itemPred(Item... items) {
        HolderSet<Item> hs = HolderSet.direct(Item::builtInRegistryHolder, items);
        return itemPred(Optional.of(hs), MinMaxBounds.Ints.ANY);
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

        DataComponentMatchers trimMatchers = DataComponentMatchers.Builder.components()
                .partial(DataComponentPredicates.ARMOR_TRIM, new TrimPredicate(Optional.empty(), Optional.empty()))
                .build();
        ItemPredicate trimPred = new ItemPredicate(Optional.empty(), MinMaxBounds.Ints.ANY, trimMatchers);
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

        var firstCobbleCands = idx.candidateListenersFor(pa, new ItemStack(Items.COBBLESTONE));
        assertEquals(Set.of(lSlots, lEmptyItems, lZeroCount, lMulti, lMultiDup), new HashSet<>(firstCobbleCands));

        var cobbleCands = idx.candidateListenersFor(pa, new ItemStack(Items.COBBLESTONE));
        assertEquals(Set.of(lSlots, lEmptyItems, lZeroCount), new HashSet<>(cobbleCands));

        var diamondCands = idx.candidateListenersFor(pa, new ItemStack(Items.DIAMOND));
        assertTrue(diamondCands.contains(lDiamond));
        assertFalse(diamondCands.contains(lMulti));
        assertFalse(diamondCands.contains(lTrim));
        assertEquals(4, diamondCands.size());

        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.IRON_INGOT)).contains(lMulti));
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.GOLD_INGOT)).contains(lMulti));

        var emeraldCands = idx.candidateListenersFor(pa, new ItemStack(Items.EMERALD));
        long dupCount = emeraldCands.stream().filter(l -> l == lMultiDup).count();
        assertEquals(1, dupCount, "Duplicate item predicates must not produce duplicate candidate evaluations");

        var emptyCands = idx.candidateListenersFor(pa, ItemStack.EMPTY);
        assertTrue(emptyCands.contains(lSlots));
        assertTrue(emptyCands.contains(lEmptyItems));
        assertTrue(emptyCands.contains(lZeroCount));
        assertTrue(emptyCands.contains(lMulti));
        assertFalse(emptyCands.contains(lDiamond));

        idx.removeListener(pa, lMulti);
        assertFalse(idx.candidateListenersFor(pa, new ItemStack(Items.IRON_INGOT)).contains(lMulti));
        assertFalse(idx.candidateListenersFor(pa, new ItemStack(Items.GOLD_INGOT)).contains(lMulti));

        idx.removeAllListeners(pa);
        assertEquals(0, idx.coverageSnapshot().totalListeners());
    }

    @Test
    void testInventoryChangeUnboundTagFallback() {
        InventoryChangeTriggerIndex idx = new InventoryChangeTriggerIndex("inventory_changed");
        PlayerAdvancements pa = stubPA();

        HolderSet.Named<Item> unboundTag = HolderSet.emptyNamed(BuiltInRegistries.ITEM, ItemTags.PLANKS);
        assertFalse(PredicateConstraintExtractor.isHolderSetBound(unboundTag));
        var lTag = listener(new InventoryChangeTrigger.TriggerInstance(
                Optional.empty(),
                InventoryChangeTrigger.TriggerInstance.Slots.ANY,
                List.of(itemPred(Optional.of(unboundTag), MinMaxBounds.Ints.ANY))
        ), "unbound_tag");

        idx.addListener(pa, lTag);
        assertEquals(1, idx.coverageSnapshot().pendingTagListeners());
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.OAK_PLANKS)).contains(lTag));
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.STONE)).contains(lTag));
    }

    @Test
    void testRecipeCraftedIndexO1AndRemoval() {
        RecipeCraftedTriggerIndex idx = new RecipeCraftedTriggerIndex("recipe_crafted");
        PlayerAdvancements pa = stubPA();

        ResourceKey<Recipe<?>> r1 = ResourceKey.create(Registries.RECIPE, Identifier.parse("minecraft:torch"));
        ResourceKey<Recipe<?>> r2 = ResourceKey.create(Registries.RECIPE, Identifier.parse("minecraft:bread"));

        //? if >=26.3 {
        var l1 = listener(new RecipeCraftedTrigger.TriggerInstance(
                Optional.empty(), HolderSet.direct(Holder.Reference.createStandAlone(null, r1)), List.of()), "torch");
        var l2 = listener(new RecipeCraftedTrigger.TriggerInstance(
                Optional.empty(), HolderSet.direct(Holder.Reference.createStandAlone(null, r2)), List.of()), "bread");
        //? } else {
        //var l1 = listener(new RecipeCraftedTrigger.TriggerInstance(Optional.empty(), r1, List.of()), "torch");
        //var l2 = listener(new RecipeCraftedTrigger.TriggerInstance(Optional.empty(), r2, List.of()), "bread");
        //? }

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

        //? if >=26.3 {
        EntityPredicate epAdv = EntityPredicate.Builder.entity()
                .player(PlayerPredicate.Builder.player()
                        .checkAdvancementDone(prereqA, true)
                        .checkAdvancementDone(prereqB, true)
                        .build())
                .build();
        var lAdv = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epAdv))), "meta_adv");

        ResourceKey<LootItemCondition> refKey = ResourceKey.create(Registries.PREDICATE, Identifier.parse("vr:setting/biome"));
        Holder.Reference<LootItemCondition> refHolder = Holder.Reference.createStandAlone(null, refKey);
        var lRef = listener(new PlayerTrigger.TriggerInstance(Optional.of(refHolder)), "ref_gated");

        LootItemCondition valCond = IntValueCheck.hasValue(
                Holder.direct(new ScoreboardValue(
                        ContextScoreboardNameProvider.forTarget(LootContext.EntityTarget.THIS),
                        "refresh_carrot",
                        Holder.direct(new ConstantValue(0))
                )),
                IntRangePredicate.lowerBound(1)
        ).build();
        var lVal = listener(new PlayerTrigger.TriggerInstance(Optional.of(Holder.direct(valCond))), "val_gated");
        //? } else {
        //EntityPredicate epAdv = EntityPredicate.Builder.entity()
        //        .subPredicate(PlayerPredicate.Builder.player()
        //                .checkAdvancementDone(prereqA, true)
        //                .checkAdvancementDone(prereqB, true)
        //                .build())
        //        .build();
        //var lAdv = listener(new PlayerTrigger.TriggerInstance(Optional.of(EntityPredicate.wrap(epAdv))), "meta_adv");
        //
        //ResourceKey<LootItemCondition> refKey = ResourceKey.create(Registries.PREDICATE, Identifier.parse("vr:setting/biome"));
        //ContextAwarePredicate capRef = ContextAwarePredicate.create(
        //        ConditionReference.conditionReference(refKey).build()
        //);
        //var lRef = listener(new PlayerTrigger.TriggerInstance(Optional.of(capRef)), "ref_gated");
        //
        //ContextAwarePredicate capVal = ContextAwarePredicate.create(
        //        ValueCheckCondition.hasValue(
        //                ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "refresh_carrot"),
        //                IntRange.lowerBound(1)
        //        ).build()
        //);
        //var lVal = listener(new PlayerTrigger.TriggerInstance(Optional.of(capVal)), "val_gated");
        //? }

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
        //? if >=26.3 {
        LootItemCondition scoreCheck = IntValueCheck.hasValue(
                Holder.direct(new ScoreboardValue(
                        ContextScoreboardNameProvider.forTarget(LootContext.EntityTarget.THIS),
                        "foo",
                        Holder.direct(new ConstantValue(0))
                )),
                IntRangePredicate.range(1, 10)
        ).build();
        assertTrue(PredicateDeterminism.isDeterministic(scoreCheck, null));
        assertNotNull(PredicateDeterminism.canonicalValueCheckKey((IntValueCheck) scoreCheck));

        LootItemCondition scoreCheck2 = IntValueCheck.hasValue(
                Holder.direct(new ScoreboardValue(
                        ContextScoreboardNameProvider.forTarget(LootContext.EntityTarget.THIS),
                        "foo",
                        Holder.direct(new ConstantValue(0))
                )),
                IntRangePredicate.range(1, 10)
        ).build();
        assertEquals(
                PredicateDeterminism.canonicalValueCheckKey((IntValueCheck) scoreCheck),
                PredicateDeterminism.canonicalValueCheckKey((IntValueCheck) scoreCheck2)
        );

        LootItemCondition randomChance = LootItemRandomChanceCondition.randomChance(0.5f).build();
        assertFalse(PredicateDeterminism.isDeterministic(randomChance, null));

        LootItemCondition randomValueCheck = IntValueCheck.hasValue(
                Holder.direct(new UniformGenerator(
                        Holder.direct(new ConstantValue(0)),
                        Holder.direct(new ConstantValue(10))
                )),
                IntRangePredicate.exact(5)
        ).build();
        assertFalse(PredicateDeterminism.isDeterministic(randomValueCheck, null));
        assertNull(PredicateDeterminism.canonicalValueCheckKey((IntValueCheck) randomValueCheck));
        //? } else {
        //LootItemCondition scoreCheck = ValueCheckCondition.hasValue(
        //        ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "foo"),
        //        IntRange.range(1, 10)
        //).build();
        //assertTrue(PredicateDeterminism.isDeterministic(scoreCheck, null));
        //assertNotNull(PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck));
        //
        //LootItemCondition scoreCheck2 = ValueCheckCondition.hasValue(
        //        ScoreboardValue.fromScoreboard(LootContext.EntityTarget.THIS, "foo"),
        //        IntRange.range(1, 10)
        //).build();
        //assertEquals(
        //        PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck),
        //        PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) scoreCheck2)
        //);
        //
        //LootItemCondition randomChance = LootItemRandomChanceCondition.randomChance(0.5f).build();
        //assertFalse(PredicateDeterminism.isDeterministic(randomChance, null));
        //
        //LootItemCondition randomValueCheck = ValueCheckCondition.hasValue(
        //        UniformGenerator.between(0.0f, 10.0f),
        //        IntRange.exact(5)
        //).build();
        //assertFalse(PredicateDeterminism.isDeterministic(randomValueCheck, null));
        //assertNull(PredicateDeterminism.canonicalValueCheckKey((ValueCheckCondition) randomValueCheck));
        //? }
    }

    @Test
    void testEntityBlockAndConsumeConstraintExtraction() {
        EntityType<?> zombieType = /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/;
        EntityPredicate zombiePred = EntityPredicate.Builder.entity()
                .entityType(EntityTypePredicate.of(BuiltInRegistries.ENTITY_TYPE, zombieType))
                .build();
        HolderSet<EntityType<?>> types = PredicateConstraintExtractor.extractRequiredEntityTypes(
                EntityPredicate.wrap(zombiePred)
        );
        assertNotNull(types);
        assertTrue(types.contains(zombieType.builtInRegistryHolder()));

        //? if >=26.3 {
        Holder<LootItemCondition> capBlockState = Holder.direct(
                MatchBlock.blockMatches(BuiltInRegistries.BLOCK, Blocks.JUKEBOX).build()
        );
        Holder<LootItemCondition> capLocOffset = Holder.direct(
                LocationCheck.checkLocation(
                        LocationPredicate.Builder.location().setBlock(
                                BlockPredicate.Builder.block().of(BuiltInRegistries.BLOCK, Blocks.BARREL)
                        ),
                        new BlockPos(0, -1, 0)
                ).build()
        );
        //? } else {
        //ContextAwarePredicate capBlockState = ContextAwarePredicate.create(
        //        LootItemBlockStatePropertyCondition.hasBlockStateProperties(Blocks.JUKEBOX).build()
        //);
        //ContextAwarePredicate capLocOffset = ContextAwarePredicate.create(
        //        LocationCheck.checkLocation(
        //                LocationPredicate.Builder.location().setBlock(
        //                        BlockPredicate.Builder.block().of(BuiltInRegistries.BLOCK, Blocks.BARREL)
        //                ),
        //                new BlockPos(0, -1, 0)
        //        ).build()
        //);
        //? }
        HolderSet<net.minecraft.world.level.block.Block> blocks1 =
                PredicateConstraintExtractor.extractRequiredBlocks(capBlockState);
        assertNotNull(blocks1);
        assertTrue(blocks1.contains(Blocks.JUKEBOX.builtInRegistryHolder()));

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

        EntityType<?> zombieType = /*? if >=26.3 {*/ EntityTypes.ZOMBIE /*?} else {*/ /*EntityType.ZOMBIE*/ /*?}*/;
        var killInst = new KilledTrigger.TriggerInstance(
                Optional.empty(),
                Optional.of(EntityPredicate.wrap(EntityPredicate.Builder.entity()
                        .entityType(EntityTypePredicate.of(BuiltInRegistries.ENTITY_TYPE, zombieType)).build())),
                Optional.empty()
        );
        EntityEventTriggerIndex<KilledTrigger.TriggerInstance> killIdx = new EntityEventTriggerIndex<>(
                "kill",
                inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                        PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entity().orElse(null)), null)
        );
        killIdx.addListener(pa, listener(killInst, "k1"));
        killIdx.removeListener(pa, listener(killInst, "k1"));
        assertEquals(0, killIdx.coverageSnapshot().totalListeners());

        //? if >=26.3 {
        var blockInst = new ItemUsedOnLocationTrigger.TriggerInstance(
                Optional.empty(),
                Optional.of(Holder.direct(MatchBlock.blockMatches(BuiltInRegistries.BLOCK, Blocks.BARREL).build()))
        );
        //? } else {
        //var blockInst = new ItemUsedOnLocationTrigger.TriggerInstance(
        //        Optional.empty(),
        //        Optional.of(ContextAwarePredicate.create(
        //                LootItemBlockStatePropertyCondition.hasBlockStateProperties(Blocks.BARREL).build()))
        //);
        //? }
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
                        itemPred(Optional.of(HolderSet.empty()), MinMaxBounds.Ints.ANY),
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

        var dirt1 = idx.candidateListenersFor(pa, new ItemStack(Items.DIRT));
        assertTrue(dirt1.contains(lDiamondEmerald));
        assertTrue(dirt1.contains(lBoundedMax));
        assertTrue(dirt1.contains(lEmptyHolderSet));
        assertTrue(dirt1.contains(lWithPlayer));

        var dirt2 = idx.candidateListenersFor(pa, new ItemStack(Items.DIRT));
        assertFalse(dirt2.contains(lDiamondEmerald));
        assertEquals(Set.of(lBoundedMax, lEmptyHolderSet, lWithPlayer), new HashSet<>(dirt2));

        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.DIAMOND)).contains(lDiamondEmerald));
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.EMERALD)).contains(lDiamondEmerald));

        idx.onAdvancementRevoked(pa, DUMMY_ADV.id());
        assertTrue(idx.candidateListenersFor(pa, new ItemStack(Items.DIRT)).contains(lDiamondEmerald));
        assertFalse(idx.candidateListenersFor(pa, new ItemStack(Items.DIRT)).contains(lDiamondEmerald));
    }

    @Test
    void testEmptyStackMatchesAirIndexedCriteriaAcrossTriggers() {
        PlayerAdvancements pa = stubPA();
        ItemPredicate airPred = itemPred(Items.AIR);
        assertTrue(airPred.test(ItemStack.EMPTY), "Vanilla ItemPredicate(minecraft:air) matches ItemStack.EMPTY");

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
        EntityType<?> boatType = /*? if >=26.3 {*/ EntityTypes.OAK_BOAT /*?} else {*/ /*EntityType.OAK_BOAT*/ /*?}*/;
        assertTrue(
                interactIdx.candidateListenersFor(pa, boatType, ItemStack.EMPTY.getItem()).contains(lInteractAir),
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
        //? if >=26.3 {
        var lLocAir = listener(
                new ItemUsedOnLocationTrigger.TriggerInstance(
                        Optional.empty(),
                        Optional.of(Holder.direct(new MatchTool(Optional.of(airPred))))
                ),
                "use_air"
        );
        //? } else {
        //var lLocAir = listener(
        //        new ItemUsedOnLocationTrigger.TriggerInstance(
        //                Optional.empty(),
        //                Optional.of(ContextAwarePredicate.create(new MatchTool(Optional.of(airPred))))
        //        ),
        //        "use_air"
        //);
        //? }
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
