package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.mixin.InvokerRecipeCraftedInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
//? }
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * O(1) inverted index for {@link RecipeCraftedTrigger} ({@code RECIPE_CRAFTED} and
 * {@code CRAFTER_RECIPE_CRAFTED}) keyed by recipe id, backed by {@link McTriggerIndex}
 * and {@link HolderSetBucket} (ADR-6 &amp; ADR-7).
 */
public final class RecipeCraftedTriggerIndex extends McTriggerIndex<RecipeCraftedTrigger.TriggerInstance> {

    public RecipeCraftedTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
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
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) {
            return !hasUnindexedVanillaListeners(pa);
        }

        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> candidates =
                bucket.collectCandidates(recipeId);
        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache[] prevCacheHolder = new TriggerEvalCache[1];
        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                RecipeCraftedTrigger.TriggerInstance inst = listener.trigger();
                if (!((InvokerRecipeCraftedInstance) (Object) inst).dpturbo$matches(recipeId, ingredients)) {
                    return false;
                }
                Optional<ContextAwarePredicate> playerPred = inst.player();
                if (playerPred.isPresent()) {
                    if (playerCtxHolder[0] == null) {
                        playerCtxHolder[0] = EntityPredicate.createContext(player, player);
                        //? if >=1.21.5 {
                        prevCacheHolder[0] = TriggerEvalCache.open(player.level(), playerCtxHolder[0]);
                        //? } else {
                        //prevCacheHolder[0] = TriggerEvalCache.open(player.serverLevel(), playerCtxHolder[0]);
                        //? }
                    }
                    return playerPred.get().matches(playerCtxHolder[0]);
                }
                return true;
            });
        } finally {
            if (playerCtxHolder[0] != null) {
                TriggerEvalCache.close(prevCacheHolder[0]);
            }
        }

        AbstractTriggerIndex.runMatches(matched, l -> l.run(pa));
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
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null) return List.of();
        return bucket.collectCandidates(recipeId);
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> {

        //? if >=1.21.2 {
        final HolderSetBucket<ResourceKey<Recipe<?>>, CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> byRecipe =
                HolderSetBucket.equalityKeyed();
        //? } else {
        //final HolderSetBucket<net.minecraft.resources.Identifier, CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> byRecipe =
        //        HolderSetBucket.equalityKeyed();
        //? }

        @Override
        public boolean add(CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
            if (byRecipe.contains(listener) || wildcardListeners.contains(listener)) {
                return false;
            }
            //? if >=1.21.2 {
            ResourceKey<Recipe<?>> key = listener.trigger().recipeId();
            //? } else {
            //net.minecraft.resources.Identifier key = listener.trigger().recipeId();
            //? }
            return byRecipe.addDirectKey(listener, key) == HolderSetBucket.AddResult.BOUND;
        }

        @Override
        public boolean remove(CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
            return byRecipe.remove(listener) || wildcardListeners.remove(listener);
        }

        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> collectCandidates(
                //? if >=1.21.2 {
                ResourceKey<Recipe<?>> recipeId
                //? } else {
                //net.minecraft.resources.Identifier recipeId
                //? }
        ) {
            int cap = byRecipe.candidateCount(recipeId) + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            byRecipe.collectInto(recipeId, out);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }

        @Override public int totalCount() { return byRecipe.totalCount() + wildcardListeners.size(); }
        @Override public int indexedCount() { return byRecipe.indexedCount(); }
        @Override public int pendingTagCount() { return byRecipe.pendingCount(); }

        @Override
        public void clear() {
            byRecipe.clear();
            super.clear();
        }
    }
}
