package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.mixin.AccessorEntityHurtPlayerInstance;
import com.mcfjit.turbo.mixin.AccessorKilledInstance;
import com.mcfjit.turbo.mixin.AccessorPlayerHurtEntityInstance;
import com.mcfjit.turbo.mixin.AccessorPlayerInteractInstance;
import net.minecraft.advancements.CriteriaTriggers;

import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Registers inverted indices on all hot MC 1.20.1 Vanilla {@link CriteriaTriggers}.
 */
public final class AdvancementIndexBootstrap {

    private static final AtomicBoolean REGISTERED = new AtomicBoolean(false);

    private AdvancementIndexBootstrap() {}

    public static void ensureRegistered() {
        if (!REGISTERED.compareAndSet(false, true)) {
            return;
        }
        // Inventory & Recipe triggers
        AdvancementIndexRegistry.attach(CriteriaTriggers.INVENTORY_CHANGED, new InventoryChangeTriggerIndex());
        AdvancementIndexRegistry.attach(CriteriaTriggers.RECIPE_UNLOCKED, new RecipeUnlockedTriggerIndex());
        AdvancementIndexRegistry.attach(CriteriaTriggers.RECIPE_CRAFTED, new RecipeCraftedTriggerIndex());

        // Player triggers (LOCATION, TICK, and periodic/event player triggers)
        AdvancementIndexRegistry.attach(CriteriaTriggers.LOCATION, new PlayerTriggerIndex("location"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.TICK, new PlayerTriggerIndex("tick"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.SLEPT_IN_BED, new PlayerTriggerIndex("slept_in_bed"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.RAID_WIN, new PlayerTriggerIndex("hero_of_the_village"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.BAD_OMEN, new PlayerTriggerIndex("voluntary_exile"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.AVOID_VIBRATION, new PlayerTriggerIndex("avoid_vibration"));

        // Entity combat & interaction triggers
        AdvancementIndexRegistry.attach(CriteriaTriggers.PLAYER_KILLED_ENTITY,
                new EntityEventTriggerIndex<>(
                        "player_killed_entity",
                        inst -> PredicateConstraintExtractor.extractEntityType(
                                ((AccessorKilledInstance) (Object) inst).dpturbo$getEntityPredicate()),
                        null));
        AdvancementIndexRegistry.attach(CriteriaTriggers.ENTITY_KILLED_PLAYER,
                new EntityEventTriggerIndex<>(
                        "entity_killed_player",
                        inst -> PredicateConstraintExtractor.extractEntityType(
                                ((AccessorKilledInstance) (Object) inst).dpturbo$getEntityPredicate()),
                        null));
        AdvancementIndexRegistry.attach(CriteriaTriggers.KILL_MOB_NEAR_SCULK_CATALYST,
                new EntityEventTriggerIndex<>(
                        "kill_mob_near_sculk_catalyst",
                        inst -> PredicateConstraintExtractor.extractEntityType(
                                ((AccessorKilledInstance) (Object) inst).dpturbo$getEntityPredicate()),
                        null));
        AdvancementIndexRegistry.attach(CriteriaTriggers.PLAYER_HURT_ENTITY,
                new EntityEventTriggerIndex<>(
                        "player_hurt_entity",
                        inst -> PredicateConstraintExtractor.extractEntityType(
                                ((AccessorPlayerHurtEntityInstance) (Object) inst).dpturbo$getEntity()),
                        null));
        AdvancementIndexRegistry.attach(CriteriaTriggers.ENTITY_HURT_PLAYER,
                new EntityEventTriggerIndex<>(
                        "entity_hurt_player",
                        inst -> PredicateConstraintExtractor.extractDamageSourceEntityType(
                                ((AccessorEntityHurtPlayerInstance) (Object) inst).dpturbo$getDamage()),
                        null));
        AdvancementIndexRegistry.attach(CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY,
                new EntityEventTriggerIndex<>(
                        "player_interacted_with_entity",
                        inst -> PredicateConstraintExtractor.extractEntityType(
                                ((AccessorPlayerInteractInstance) (Object) inst).dpturbo$getEntity()),
                        inst -> PredicateConstraintExtractor.extractItem(
                                ((AccessorPlayerInteractInstance) (Object) inst).dpturbo$getItem())));

        // Block / location & item consume triggers
        AdvancementIndexRegistry.attach(CriteriaTriggers.ITEM_USED_ON_BLOCK,
                new ItemUsedOnLocationTriggerIndex("item_used_on_block"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.PLACED_BLOCK,
                new ItemUsedOnLocationTriggerIndex("placed_block"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.ALLAY_DROP_ITEM_ON_BLOCK,
                new ItemUsedOnLocationTriggerIndex("allay_drop_item_on_block"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.CONSUME_ITEM,
                new ConsumeItemTriggerIndex());
    }
}
