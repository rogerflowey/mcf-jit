package com.mcfjit.turbo.advancement;

import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.advancements.criterion.DamagePredicate;
import net.minecraft.advancements.criterion.EntityHurtPlayerTrigger;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.EntityTypePredicate;
import net.minecraft.advancements.criterion.KilledTrigger;
import net.minecraft.advancements.criterion.PlayerHurtEntityTrigger;
import net.minecraft.advancements.criterion.PlayerInteractTrigger;
import net.minecraft.core.HolderSet;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;

import java.util.Optional;

/**
 * Attaches specialized {@link TriggerIndex} strategies onto Vanilla {@link CriteriaTriggers}
 * singletons during mod initialization (before any world or {@code PlayerAdvancements} loads).
 */
public final class AdvancementIndexBootstrap {

    private static volatile boolean initialized = false;

    private AdvancementIndexBootstrap() {
    }

    public static synchronized void installAll() {
        if (initialized) return;
        initialized = true;

        // 1. InventoryChangeTrigger (5,115 criteria in BACAP)
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.INVENTORY_CHANGED,
                new InventoryChangeTriggerIndex("inventory_changed")
        );

        // 2. RecipeCraftedTrigger (3,306 criteria in vanilla-refresh)
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.RECIPE_CRAFTED,
                new RecipeCraftedTriggerIndex("recipe_crafted")
        );
        //? if >=1.20.5 {
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.CRAFTER_RECIPE_CRAFTED,
                new RecipeCraftedTriggerIndex("crafter_recipe_crafted")
        );
        //? }

        // 3. PlayerTrigger (LOCATION: 2,804 in BACAP; TICK: 139 in vanilla-refresh; plus other PlayerTriggers)
        AdvancementIndexRegistry.attach(CriteriaTriggers.LOCATION, new PlayerTriggerIndex("location"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.TICK, new PlayerTriggerIndex("tick"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.SLEPT_IN_BED, new PlayerTriggerIndex("slept_in_bed"));
        AdvancementIndexRegistry.attach(CriteriaTriggers.RAID_WIN, new PlayerTriggerIndex("hero_of_the_village"));
        //? if >=1.20.5 {
        AdvancementIndexRegistry.attach(CriteriaTriggers.RAID_OMEN, new PlayerTriggerIndex("voluntary_exile"));
        //? } else {
        //AdvancementIndexRegistry.attach(CriteriaTriggers.BAD_OMEN, new PlayerTriggerIndex("voluntary_exile"));
        //? }
        AdvancementIndexRegistry.attach(CriteriaTriggers.AVOID_VIBRATION, new PlayerTriggerIndex("avoid_vibration"));

        // 4. KilledTrigger
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.PLAYER_KILLED_ENTITY,
                new EntityEventTriggerIndex<KilledTrigger.TriggerInstance>(
                        "player_killed_entity",
                        inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                                PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entityPredicate().orElse(null)),
                                null
                        )
                )
        );
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.ENTITY_KILLED_PLAYER,
                new EntityEventTriggerIndex<KilledTrigger.TriggerInstance>(
                        "entity_killed_player",
                        inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                                PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entityPredicate().orElse(null)),
                                null
                        )
                )
        );
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.KILL_MOB_NEAR_SCULK_CATALYST,
                new EntityEventTriggerIndex<KilledTrigger.TriggerInstance>(
                        "kill_mob_near_sculk_catalyst",
                        inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                                PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entityPredicate().orElse(null)),
                                null
                        )
                )
        );

        // 5. PlayerHurtEntityTrigger
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.PLAYER_HURT_ENTITY,
                new EntityEventTriggerIndex<PlayerHurtEntityTrigger.TriggerInstance>(
                        "player_hurt_entity",
                        inst -> new EntityEventTriggerIndex.ExtractedConstraint(
                                PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entity().orElse(null)),
                                null
                        )
                )
        );

        // 6. EntityHurtPlayerTrigger
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.ENTITY_HURT_PLAYER,
                new EntityEventTriggerIndex<EntityHurtPlayerTrigger.TriggerInstance>(
                        "entity_hurt_player",
                        inst -> {
                            HolderSet<EntityType<?>> types = null;
                            Optional<DamagePredicate> dmg = inst.damage();
                            if (dmg.isPresent()) {
                                Optional<EntityPredicate> src = dmg.get().sourceEntity();
                                if (src.isPresent()) {
                                    Optional<EntityTypePredicate> etp = src.get().entityType();
                                    if (etp.isPresent()) {
                                        types = etp.get().types();
                                    }
                                }
                            }
                            return new EntityEventTriggerIndex.ExtractedConstraint(types, null);
                        }
                )
        );

        // 7. PlayerInteractTrigger
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY,
                new EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance>(
                        "player_interacted_with_entity",
                        AdvancementIndexBootstrap::extractInteractConstraint
                )
        );
        //? if >=1.21.6 {
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.PLAYER_SHEARED_EQUIPMENT,
                new EntityEventTriggerIndex<PlayerInteractTrigger.TriggerInstance>(
                        "player_sheared_equipment",
                        AdvancementIndexBootstrap::extractInteractConstraint
                )
        );
        //? }

        // 8. ItemUsedOnLocationTrigger (ITEM_USED_ON_BLOCK, PLACED_BLOCK, ALLAY_DROP_ITEM_ON_BLOCK)
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.ITEM_USED_ON_BLOCK,
                new ItemUsedOnLocationTriggerIndex("item_used_on_block")
        );
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.PLACED_BLOCK,
                new ItemUsedOnLocationTriggerIndex("placed_block")
        );
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.ALLAY_DROP_ITEM_ON_BLOCK,
                new ItemUsedOnLocationTriggerIndex("allay_drop_item_on_block")
        );

        // 9. ConsumeItemTrigger
        AdvancementIndexRegistry.attach(
                CriteriaTriggers.CONSUME_ITEM,
                new ConsumeItemTriggerIndex("consume_item")
        );
    }

    private static EntityEventTriggerIndex.ExtractedConstraint extractInteractConstraint(
            PlayerInteractTrigger.TriggerInstance inst
    ) {
        HolderSet<EntityType<?>> types = PredicateConstraintExtractor.extractRequiredEntityTypes(inst.entity().orElse(null));
        HolderSet<Item> items = null;
        if (types == null && inst.item().isPresent()) {
            items = PredicateConstraintExtractor.extractItemHolderSet(inst.item().get());
        }
        return new EntityEventTriggerIndex.ExtractedConstraint(types, items);
    }
}
