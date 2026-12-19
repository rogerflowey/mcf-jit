package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.mixin.*;
import net.minecraft.advancements.critereon.*;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.alchemy.Potion;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.Structure;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.predicates.*;
import org.jetbrains.annotations.Nullable;

import java.util.*;

/**
 * Pure structural constraint extractor for Minecraft 1.20.1 advancement predicates.
 * Extracts sound necessary conditions (conjunctive items/tags/enchantments/potions,
 * entity types/tags, blocks/tags, dimensions, biomes, structures, Y-bounds,
 * prerequisite advancements, and gameType) so inverted indices can reject non-matching
 * listeners in O(1) while guaranteeing ZERO false negatives.
 */
public final class PredicateConstraintExtractor {

    private PredicateConstraintExtractor() {}

    public record ItemConstraint(
            Set<Item> exactItems,
            @Nullable TagKey<Item> itemTag,
            Set<Enchantment> requiredEnchantments,
            Set<Enchantment> requiredStoredEnchantments,
            @Nullable Potion requiredPotion
    ) {
        public static final ItemConstraint WILDCARD =
                new ItemConstraint(Set.of(), null, Set.of(), Set.of(), null);

        public boolean isIndexed() {
            return !exactItems.isEmpty() || itemTag != null
                    || !requiredEnchantments.isEmpty()
                    || !requiredStoredEnchantments.isEmpty()
                    || requiredPotion != null;
        }
    }

    public record EntityTypeConstraint(
            @Nullable EntityType<?> exactType,
            @Nullable TagKey<EntityType<?>> typeTag
    ) {
        public static final EntityTypeConstraint WILDCARD = new EntityTypeConstraint(null, null);

        public boolean isIndexed() {
            return exactType != null || typeTag != null;
        }
    }

    public record LocationBlockConstraint(
            Set<Block> blocks,
            Set<TagKey<Block>> blockTags,
            ItemConstraint toolConstraint
    ) {
        public static final LocationBlockConstraint WILDCARD =
                new LocationBlockConstraint(Set.of(), Set.of(), ItemConstraint.WILDCARD);

        public boolean hasBlockConstraint() {
            return !blocks.isEmpty() || !blockTags.isEmpty();
        }
    }

    public record PlayerFastConstraints(
            @Nullable ResourceKey<Level> dimension,
            @Nullable ResourceKey<Biome> biome,
            @Nullable ResourceKey<Structure> structure,
            @Nullable Double minY,
            @Nullable Double maxY,
            @Nullable GameType gameType,
            Map<ResourceLocation, Boolean> requiredAdvancements,
            @Nullable ResourceLocation sharedConditionRef
    ) {
        public static final PlayerFastConstraints NONE =
                new PlayerFastConstraints(null, null, null, null, null, null, Map.of(), null);
    }

    public static ItemConstraint extractItem(@Nullable ItemPredicate pred) {
        if (pred == null || pred == ItemPredicate.ANY) {
            return ItemConstraint.WILDCARD;
        }
        AccessorItemPredicate acc = (AccessorItemPredicate) (Object) pred;
        Set<Item> items = acc.dpturbo$getItems();
        TagKey<Item> tag = acc.dpturbo$getTag();
        Potion potion = acc.dpturbo$getPotion();

        Set<Enchantment> enchants = extractEnchantments(acc.dpturbo$getEnchantments());
        Set<Enchantment> stored = extractEnchantments(acc.dpturbo$getStoredEnchantments());

        Set<Item> exactCopy = (items != null && !items.isEmpty()) ? Set.copyOf(items) : Set.of();
        if (exactCopy.isEmpty() && tag == null && enchants.isEmpty() && stored.isEmpty() && potion == null) {
            return ItemConstraint.WILDCARD;
        }
        return new ItemConstraint(exactCopy, tag, enchants, stored, potion);
    }

    private static Set<Enchantment> extractEnchantments(@Nullable EnchantmentPredicate[] preds) {
        if (preds == null || preds.length == 0) return Set.of();
        Set<Enchantment> out = null;
        for (EnchantmentPredicate ep : preds) {
            if (ep == null || ep == EnchantmentPredicate.ANY) continue;
            Enchantment ench = ((AccessorEnchantmentPredicate) (Object) ep).dpturbo$getEnchantment();
            if (ench != null) {
                if (out == null) out = new HashSet<>(2);
                out.add(ench);
            }
        }
        return out == null ? Set.of() : Set.copyOf(out);
    }

    public static EntityTypeConstraint extractEntityType(@Nullable ContextAwarePredicate cap) {
        if (cap == null || cap == ContextAwarePredicate.ANY) {
            return EntityTypeConstraint.WILDCARD;
        }
        LootItemCondition[] conds = ((AccessorContextAwarePredicate) (Object) cap).dpturbo$getConditions();
        if (conds == null || conds.length == 0) {
            return EntityTypeConstraint.WILDCARD;
        }
        for (LootItemCondition c : conds) {
            EntityTypeConstraint found = extractEntityTypeFromCondition(c);
            if (found.isIndexed()) {
                return found;
            }
        }
        return EntityTypeConstraint.WILDCARD;
    }

    private static EntityTypeConstraint extractEntityTypeFromCondition(@Nullable LootItemCondition cond) {
        if (cond == null) return EntityTypeConstraint.WILDCARD;
        if (cond instanceof LootItemEntityPropertyCondition epc) {
            AccessorEntityPropertyCondition acc = (AccessorEntityPropertyCondition) epc;
            if (acc.dpturbo$getEntityTarget() == LootContext.EntityTarget.THIS) {
                return extractEntityTypeFromPredicate(acc.dpturbo$getPredicate());
            }
        } else if (cond instanceof AllOfCondition allOf) {
            LootItemCondition[] terms = ((AccessorCompositeLootItemCondition) allOf).dpturbo$getTerms();
            if (terms != null) {
                for (LootItemCondition t : terms) {
                    EntityTypeConstraint c = extractEntityTypeFromCondition(t);
                    if (c.isIndexed()) return c;
                }
            }
        }
        return EntityTypeConstraint.WILDCARD;
    }

    public static EntityTypeConstraint extractEntityTypeFromPredicate(@Nullable EntityPredicate ep) {
        if (ep == null || ep == EntityPredicate.ANY) {
            return EntityTypeConstraint.WILDCARD;
        }
        EntityTypePredicate etp = ((AccessorEntityPredicate) (Object) ep).dpturbo$getEntityType();
        if (etp == null || etp == EntityTypePredicate.ANY) {
            return EntityTypeConstraint.WILDCARD;
        }
        if (etp instanceof AccessorEntityTypePredicate exact) {
            return new EntityTypeConstraint(exact.dpturbo$getType(), null);
        }
        if (etp instanceof AccessorEntityTagPredicate tag) {
            return new EntityTypeConstraint(null, tag.dpturbo$getTag());
        }
        return EntityTypeConstraint.WILDCARD;
    }

    public static EntityTypeConstraint extractDamageSourceEntityType(@Nullable DamagePredicate dp) {
        if (dp == null || dp == DamagePredicate.ANY) {
            return EntityTypeConstraint.WILDCARD;
        }
        AccessorDamagePredicate acc = (AccessorDamagePredicate) (Object) dp;
        EntityTypeConstraint src = extractEntityTypeFromPredicate(acc.dpturbo$getSourceEntity());
        if (src.isIndexed()) return src;
        DamageSourcePredicate dsp = acc.dpturbo$getType();
        if (dsp != null && dsp != DamageSourcePredicate.ANY) {
            AccessorDamageSourcePredicate dAcc = (AccessorDamageSourcePredicate) (Object) dsp;
            EntityTypeConstraint direct = extractEntityTypeFromPredicate(dAcc.dpturbo$getSourceEntity());
            if (direct.isIndexed()) return direct;
        }
        return EntityTypeConstraint.WILDCARD;
    }

    public static LocationBlockConstraint extractLocationBlock(@Nullable ContextAwarePredicate location) {
        if (location == null || location == ContextAwarePredicate.ANY) {
            return LocationBlockConstraint.WILDCARD;
        }
        LootItemCondition[] conds = ((AccessorContextAwarePredicate) (Object) location).dpturbo$getConditions();
        if (conds == null || conds.length == 0) {
            return LocationBlockConstraint.WILDCARD;
        }
        Set<Block> blocks = new HashSet<>();
        Set<TagKey<Block>> blockTags = new HashSet<>();
        ItemConstraint tool = ItemConstraint.WILDCARD;

        for (LootItemCondition c : conds) {
            if (c instanceof LootItemBlockStatePropertyCondition bsp) {
                Block b = ((AccessorBlockStatePropertyCondition) bsp).dpturbo$getBlock();
                if (b != null) blocks.add(b);
            } else if (c instanceof LocationCheck lc) {
                AccessorLocationCheck lcAcc = (AccessorLocationCheck) lc;
                // Only extract direct block constraint when offset is (0,0,0)!
                if (lcAcc.dpturbo$getOffset().equals(net.minecraft.core.BlockPos.ZERO)) {
                    LocationPredicate lp = lcAcc.dpturbo$getPredicate();
                    if (lp != null && lp != LocationPredicate.ANY) {
                        BlockPredicate bp = ((AccessorLocationPredicate) (Object) lp).dpturbo$getBlock();
                        if (bp != null && bp != BlockPredicate.ANY) {
                            AccessorBlockPredicate bpAcc = (AccessorBlockPredicate) (Object) bp;
                            Set<Block> bSet = bpAcc.dpturbo$getBlocks();
                            if (bSet != null && !bSet.isEmpty()) blocks.addAll(bSet);
                            TagKey<Block> bTag = bpAcc.dpturbo$getTag();
                            if (bTag != null) blockTags.add(bTag);
                        }
                    }
                }
            } else if (c instanceof MatchTool mt) {
                ItemConstraint extracted = extractItem(((AccessorMatchTool) mt).dpturbo$getPredicate());
                if (extracted.isIndexed() && !tool.isIndexed()) {
                    tool = extracted;
                }
            }
        }
        if (blocks.isEmpty() && blockTags.isEmpty() && !tool.isIndexed()) {
            return LocationBlockConstraint.WILDCARD;
        }
        return new LocationBlockConstraint(
                blocks.isEmpty() ? Set.of() : Set.copyOf(blocks),
                blockTags.isEmpty() ? Set.of() : Set.copyOf(blockTags),
                tool
        );
    }

    public static PlayerFastConstraints extractPlayerConstraints(@Nullable ContextAwarePredicate playerPred) {
        if (playerPred == null || playerPred == ContextAwarePredicate.ANY) {
            return PlayerFastConstraints.NONE;
        }
        LootItemCondition[] conds = ((AccessorContextAwarePredicate) (Object) playerPred).dpturbo$getConditions();
        if (conds == null || conds.length == 0) {
            return PlayerFastConstraints.NONE;
        }

        ResourceKey<Level> dimension = null;
        ResourceKey<Biome> biome = null;
        ResourceKey<Structure> structure = null;
        Double minY = null;
        Double maxY = null;
        GameType gameType = null;
        Map<ResourceLocation, Boolean> reqAdvs = null;
        ResourceLocation sharedRef = null;

        for (LootItemCondition c : conds) {
            if (c instanceof ConditionReference cr) {
                if (sharedRef == null) {
                    sharedRef = ((AccessorConditionReference) cr).dpturbo$getName();
                }
            } else if (c instanceof LootItemEntityPropertyCondition epc) {
                AccessorEntityPropertyCondition epcAcc = (AccessorEntityPropertyCondition) epc;
                if (epcAcc.dpturbo$getEntityTarget() == LootContext.EntityTarget.THIS) {
                    EntityPredicate ep = epcAcc.dpturbo$getPredicate();
                    if (ep != null && ep != EntityPredicate.ANY) {
                        AccessorEntityPredicate epAcc = (AccessorEntityPredicate) (Object) ep;
                        LocationPredicate lp = epAcc.dpturbo$getLocation();
                        if (lp != null && lp != LocationPredicate.ANY) {
                            AccessorLocationPredicate lpAcc = (AccessorLocationPredicate) (Object) lp;
                            if (dimension == null) dimension = lpAcc.dpturbo$getDimension();
                            if (biome == null) biome = lpAcc.dpturbo$getBiome();
                            if (structure == null) structure = lpAcc.dpturbo$getStructure();
                            MinMaxBounds.Doubles yBounds = lpAcc.dpturbo$getY();
                            if (yBounds != null && !yBounds.isAny()) {
                                if (yBounds.getMin() != null) {
                                    minY = (minY == null) ? yBounds.getMin() : Math.max(minY, yBounds.getMin());
                                }
                                if (yBounds.getMax() != null) {
                                    maxY = (maxY == null) ? yBounds.getMax() : Math.min(maxY, yBounds.getMax());
                                }
                            }
                        }
                        EntitySubPredicate sub = epAcc.dpturbo$getSubPredicate();
                        if (sub instanceof PlayerPredicate pp) {
                            AccessorPlayerPredicate ppAcc = (AccessorPlayerPredicate) (Object) pp;
                            if (gameType == null) gameType = ppAcc.dpturbo$getGameType();
                            Map<ResourceLocation, ?> advMap = ppAcc.dpturbo$getAdvancements();
                            if (advMap != null && !advMap.isEmpty()) {
                                for (Map.Entry<ResourceLocation, ?> entry : advMap.entrySet()) {
                                    if (entry.getValue() instanceof AccessorAdvancementDonePredicate donePred) {
                                        if (reqAdvs == null) reqAdvs = new HashMap<>(4);
                                        reqAdvs.put(entry.getKey(), donePred.dpturbo$getState());
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        if (dimension == null && biome == null && structure == null
                && minY == null && maxY == null && gameType == null
                && reqAdvs == null && sharedRef == null) {
            return PlayerFastConstraints.NONE;
        }
        return new PlayerFastConstraints(
                dimension, biome, structure, minY, maxY, gameType,
                reqAdvs == null ? Map.of() : Map.copyOf(reqAdvs),
                sharedRef
        );
    }
}
