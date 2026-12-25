package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
import com.mcfjit.turbo.mixin.InvokerRecipeCraftedInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
//? }
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * O(1) server-shared inverted index for {@link RecipeCraftedTrigger} ({@code RECIPE_CRAFTED} and
 * {@code CRAFTER_RECIPE_CRAFTED}) keyed by recipe id (Battle D1 &amp; Battle D3).
 */
public final class RecipeCraftedTriggerIndex extends SharedBitSetTriggerIndex<
        RecipeCraftedTrigger.TriggerInstance,
        RecipeCraftedTriggerIndex.StaticCriterion,
        RecipeCraftedTriggerIndex.SharedState> {

    //? if >=1.21.2 {
    private static final InstanceMatcher<RecipeCraftedTrigger.TriggerInstance, ResourceKey<Recipe<?>>, List<ItemStack>> MATCHER =
            (inst, recipeId, ingredients) -> ((InvokerRecipeCraftedInstance) (Object) inst).dpturbo$matches(recipeId, ingredients);
    //? } else {
    //private static final InstanceMatcher<RecipeCraftedTrigger.TriggerInstance, net.minecraft.resources.Identifier, List<ItemStack>> MATCHER =
    //        (inst, recipeId, ingredients) -> ((InvokerRecipeCraftedInstance) (Object) inst).dpturbo$matches(recipeId, ingredients);
    //? }

    public RecipeCraftedTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected SharedState createSharedState() {
        return new SharedState();
    }

    public boolean dispatch(
            ServerPlayer player,
            //? if >=1.21.2 {
            ResourceKey<Recipe<?>> recipeId,
            //? } else {
            //net.minecraft.resources.Identifier recipeId,
            //? }
            List<ItemStack> ingredients
    ) {
        MinecraftServer server = serverOf(player);
        if (!TurboConfig.isAdvancementIndexEnabled(server)) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        BitSetPlayerBucket<RecipeCraftedTrigger.TriggerInstance, StaticCriterion, SharedState> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        SharedState shared = bucket.shared;
        dispatchLists(
                server, player, pa, bucket,
                shared.byRecipe.rawBucket(recipeId),
                shared.wildcardIds,
                null, null, null,
                recipeId, ingredients,
                MATCHER,
                true);
        return true;
    }

    List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            //? if >=1.21.2 {
            ResourceKey<Recipe<?>> recipeId
            //? } else {
            //net.minecraft.resources.Identifier recipeId
            //? }
    ) {
        BitSetPlayerBucket<RecipeCraftedTrigger.TriggerInstance, StaticCriterion, SharedState> bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        SharedState shared = bucket.shared;
        BitSet active = bucket.activeCriteria;
        Object[] listeners = shared.registry.rawListeners();
        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> out = new ArrayList<>();
        collectActive(shared.byRecipe.rawBucket(recipeId), active, listeners, out);
        collectActive(shared.wildcardIds, active, listeners, out);
        return out;
    }

    static final class StaticCriterion extends StaticCriterionBase<RecipeCraftedTrigger.TriggerInstance> {
        boolean inByRecipe;

        StaticCriterion(CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
            super(listener);
        }
    }

    static final class SharedState extends SharedStateBase<RecipeCraftedTrigger.TriggerInstance, StaticCriterion> {
        //? if >=1.21.2 {
        final SharedHolderSetIndex<ResourceKey<Recipe<?>>> byRecipe = SharedHolderSetIndex.equalityKeyed();
        //? } else {
        //final SharedHolderSetIndex<net.minecraft.resources.Identifier> byRecipe = SharedHolderSetIndex.equalityKeyed();
        //? }

        @Override
        protected StaticCriterion analyzeStatic(CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
            return new StaticCriterion(listener);
        }

        @Override
        protected void indexStatic(int id, StaticCriterion sc) {
            //? if >=1.21.2 {
            ResourceKey<Recipe<?>> key = sc.listener.trigger().recipeId();
            //? } else {
            //net.minecraft.resources.Identifier key = sc.listener.trigger().recipeId();
            //? }
            if (key != null && byRecipe.addDirectKey(id, key) == HolderSetBucket.AddResult.BOUND) {
                sc.inByRecipe = true;
            } else {
                sc.inByRecipe = false;
                wildcardIds.addUnchecked(id);
            }
        }

        @Override
        protected void evictStatic(int id, StaticCriterion sc) {
            if (sc.inByRecipe) {
                byRecipe.remove(id);
            } else {
                wildcardIds.remove(id);
            }
        }

        @Override protected void clearSubIndices() { byRecipe.clear(); }
        @Override protected boolean isIndexed(int id) { return byRecipe.isBound(id); }
        @Override protected boolean isWildcard(StaticCriterion sc) { return !sc.inByRecipe; }
        @Override protected boolean isPending(int id) { return byRecipe.isPending(id); }
    }
}
