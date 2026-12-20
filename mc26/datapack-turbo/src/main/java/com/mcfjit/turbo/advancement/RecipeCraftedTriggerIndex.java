package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.AbstractTriggerIndex;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.mixin.InvokerRecipeCraftedInstance;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.storage.loot.LootContext;
//? if >=26.3 {
import net.minecraft.core.HolderSet;
//? }

import java.util.ArrayList;
import java.util.List;

/**
 * O(1) inverted index for {@link RecipeCraftedTrigger} ({@code RECIPE_CRAFTED} and
 * {@code CRAFTER_RECIPE_CRAFTED}) keyed by {@link ResourceKey}{@code <Recipe<?>>},
 * backed by {@link McTriggerIndex} and {@link HolderSetBucket} (ADR-6 &amp; ADR-7).
 */
public final class RecipeCraftedTriggerIndex extends McTriggerIndex<RecipeCraftedTrigger.TriggerInstance> {

    public RecipeCraftedTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket();
    }

    public boolean dispatch(
            ServerPlayer player,
            ResourceKey<Recipe<?>> recipeId,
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

        bucket.tryResolvePendingTags();
        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> candidates = bucket.collectCandidates(recipeId);
        TurboStats.recordTriggerDispatch(server, triggerName(), bucket.totalCount(), candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        LootContext[] playerCtxHolder = new LootContext[1];
        TriggerEvalCache[] prevCacheHolder = new TriggerEvalCache[1];
        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> matched;

        try {
            matched = AbstractTriggerIndex.collectMatches(candidates, listener -> {
                RecipeCraftedTrigger.TriggerInstance inst = listener.trigger();
                if (!((InvokerRecipeCraftedInstance) (Object) inst).dpturbo$matches(recipeId, ingredients)) {
                    return false;
                }
                if (TriggerCompat.hasPlayerPredicate(inst)) {
                    if (playerCtxHolder[0] == null) {
                        playerCtxHolder[0] = EntityPredicate.createContext(player, player);
                        prevCacheHolder[0] = TriggerEvalCache.open(player.level(), playerCtxHolder[0]);
                    }
                    return TriggerCompat.matchesPlayerPredicate(inst, playerCtxHolder[0]);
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

    List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            ResourceKey<Recipe<?>> recipeId
    ) {
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null) return List.of();
        bucket.tryResolvePendingTags();
        return bucket.collectCandidates(recipeId);
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> {

        final HolderSetBucket<ResourceKey<Recipe<?>>, TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> byRecipe =
                HolderSetBucket.equalityKeyed();

        @Override
        public boolean add(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            if (byRecipe.contains(listener) || wildcardListeners.contains(listener)) {
                return false;
            }
            //? if >=26.3 {
            HolderSet<Recipe<?>> recipes = listener.trigger().recipes();
            if (recipes != null) {
                var res = byRecipe.add(listener, recipeHolderSetKeys(recipes));
                if (res == HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    wildcardListeners.add(listener);
                }
                return res != HolderSetBucket.AddResult.ALREADY_PRESENT;
            }
            return wildcardListeners.add(listener);
            //? } else {
            //ResourceKey<Recipe<?>> key = listener.trigger().recipeId();
            //return byRecipe.addDirectKey(listener, key) == HolderSetBucket.AddResult.BOUND;
            //? }
        }

        void tryResolvePendingTags() {
            byRecipe.tryResolvePending(wildcardListeners::add);
        }

        @Override
        public boolean remove(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            return byRecipe.remove(listener) || wildcardListeners.remove(listener);
        }

        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> collectCandidates(ResourceKey<Recipe<?>> recipeId) {
            int cap = byRecipe.candidateCount(recipeId) + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> out = new ArrayList<>(cap);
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
