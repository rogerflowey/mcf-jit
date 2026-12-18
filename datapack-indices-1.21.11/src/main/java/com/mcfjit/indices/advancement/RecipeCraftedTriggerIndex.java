package com.mcfjit.indices.advancement;

import com.mcfjit.indices.IndicesConfig;
import com.mcfjit.indices.IndicesStats;
import com.mcfjit.indices.mixin.InvokerRecipeCraftedInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.criterion.ContextAwarePredicate;
import net.minecraft.advancements.criterion.EntityPredicate;
import net.minecraft.advancements.criterion.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.storage.loot.LootContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * O(1) inverted index for {@link RecipeCraftedTrigger} ({@code RECIPE_CRAFTED} and
 * {@code CRAFTER_RECIPE_CRAFTED}) keyed by {@link ResourceKey}{@code <Recipe<?>>}.
 * <p>
 * 100% of listeners have a non-optional {@code recipeId}, so wildcard count is always 0.
 */
public final class RecipeCraftedTriggerIndex implements TriggerIndex<RecipeCraftedTrigger.TriggerInstance> {

    private final String name;
    private final Map<PlayerAdvancements, PlayerBucket> perPlayer = new IdentityHashMap<>();

    public RecipeCraftedTriggerIndex(String name) {
        this.name = name;
    }

    @Override
    public String triggerName() {
        return name;
    }

    @Override
    public void addListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.computeIfAbsent(pa, k -> new PlayerBucket());
        ResourceKey<Recipe<?>> key = listener.trigger().recipeId();
        if (bucket.byRecipe.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(listener)) {
            bucket.totalCount++;
        }
    }

    @Override
    public void removeListener(
            PlayerAdvancements pa,
            CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return;
        ResourceKey<Recipe<?>> key = listener.trigger().recipeId();
        LinkedHashSet<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> set = bucket.byRecipe.get(key);
        if (set != null && set.remove(listener)) {
            bucket.totalCount--;
            if (set.isEmpty()) {
                bucket.byRecipe.remove(key);
            }
            if (bucket.totalCount == 0) {
                perPlayer.remove(pa);
            }
        }
    }

    @Override
    public void removeAllListeners(PlayerAdvancements pa) {
        perPlayer.remove(pa);
    }

    public boolean dispatch(
            ServerPlayer player,
            ResourceKey<Recipe<?>> recipeId,
            List<ItemStack> ingredients
    ) {
        if (!IndicesConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true;
        }

        LinkedHashSet<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> candidates =
                bucket.byRecipe.get(recipeId);
        int candSize = candidates == null ? 0 : candidates.size();
        IndicesStats.recordTriggerDispatch(name, bucket.totalCount, candSize);

        if (candSize == 0) {
            return true;
        }

        LootContext playerContext = null;
        TriggerEvalCache prevCache = null;
        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> matched = null;

        try {
            for (CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener : candidates) {
                RecipeCraftedTrigger.TriggerInstance inst = listener.trigger();
                if (!((InvokerRecipeCraftedInstance) (Object) inst).dpindex$matches(recipeId, ingredients)) {
                    continue;
                }
                Optional<ContextAwarePredicate> playerPred = inst.player();
                if (playerPred.isPresent()) {
                    if (playerContext == null) {
                        playerContext = EntityPredicate.createContext(player, player);
                        prevCache = TriggerEvalCache.open(player.level(), playerContext);
                    }
                    if (!playerPred.get().matches(playerContext)) {
                        continue;
                    }
                }
                if (matched == null) {
                    matched = new ArrayList<>(2);
                }
                matched.add(listener);
            }
        } finally {
            if (playerContext != null) {
                TriggerEvalCache.close(prevCache);
            }
        }

        if (matched != null) {
            for (int i = 0, n = matched.size(); i < n; i++) {
                matched.get(i).run(pa);
            }
        }
        return true;
    }

    List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            ResourceKey<Recipe<?>> recipeId
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return List.of();
        LinkedHashSet<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> set = bucket.byRecipe.get(recipeId);
        return set == null ? List.of() : new ArrayList<>(set);
    }

    @Override
    public IndexCoverageSnapshot coverageSnapshot() {
        int total = 0;
        for (PlayerBucket b : perPlayer.values()) {
            total += b.totalCount;
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, total, 0, 0, 0, 0);
    }

    private static final class PlayerBucket {
        final Map<ResourceKey<Recipe<?>>, LinkedHashSet<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>>> byRecipe =
                new HashMap<>();
        int totalCount;
    }
}
