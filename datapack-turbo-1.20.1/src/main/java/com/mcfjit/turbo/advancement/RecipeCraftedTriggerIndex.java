package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorAbstractCriterionTriggerInstance;
import com.mcfjit.turbo.mixin.AccessorRecipeCraftedInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;

import java.util.*;

/**
 * O(1) inverted index for MC 1.20.1 {@link RecipeCraftedTrigger} keyed by {@link ResourceLocation}.
 */
public final class RecipeCraftedTriggerIndex implements TriggerIndex<RecipeCraftedTrigger.TriggerInstance> {

    private static final class PlayerState {
        final Map<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>, ResourceLocation> all = new HashMap<>();
        final Map<ResourceLocation, List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>>> byRecipe = new HashMap<>();

        void add(CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
            if (all.containsKey(listener)) return;
            ResourceLocation id = ((AccessorRecipeCraftedInstance) (Object) listener.getTriggerInstance()).dpturbo$getRecipeId();
            all.put(listener, id);
            byRecipe.computeIfAbsent(id, k -> new ArrayList<>(2)).add(listener);
        }

        void remove(CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
            ResourceLocation id = all.remove(listener);
            if (id == null) return;
            List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> list = byRecipe.get(id);
            if (list != null) {
                list.remove(listener);
                if (list.isEmpty()) byRecipe.remove(id);
            }
        }
    }

    private final Map<PlayerAdvancements, PlayerState> players = new IdentityHashMap<>();

    @Override
    public String name() {
        return "recipe_crafted";
    }

    @Override
    public void onListenerAdded(PlayerAdvancements pa, CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
        players.computeIfAbsent(pa, k -> new PlayerState()).add(listener);
    }

    @Override
    public void onListenerRemoved(PlayerAdvancements pa, CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> listener) {
        PlayerState st = players.get(pa);
        if (st != null) {
            st.remove(listener);
            if (st.all.isEmpty()) players.remove(pa);
        }
    }

    @Override
    public void onPlayerRemoved(PlayerAdvancements pa) {
        players.remove(pa);
    }

    @Override
    public void clear() {
        players.clear();
    }

    public boolean dispatch(ServerPlayer player, ResourceLocation recipeId, List<ItemStack> ingredients) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return false;
        PlayerAdvancements pa = player.getAdvancements();
        PlayerState st = players.get(pa);
        if (st == null || st.all.isEmpty()) return true;

        int total = st.all.size();
        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> bucket = st.byRecipe.get(recipeId);
        if (bucket == null || bucket.isEmpty()) {
            TurboStats.recordAdvDispatch(total, 0, 0);
            return true;
        }

        List<CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance>> matched = null;
        TriggerEvalCache cache = TriggerEvalCache.enter(player.serverLevel());
        int evaluated = 0;
        try {
            LootContext playerCtx = null;
            for (int i = 0; i < bucket.size(); i++) {
                CriterionTrigger.Listener<RecipeCraftedTrigger.TriggerInstance> l = bucket.get(i);
                evaluated++;
                RecipeCraftedTrigger.TriggerInstance inst = l.getTriggerInstance();
                if (((AccessorRecipeCraftedInstance) (Object) inst).dpturbo$invokeMatches(recipeId, ingredients)) {
                    ContextAwarePredicate playerPred = ((AccessorAbstractCriterionTriggerInstance) (Object) inst)
                            .dpturbo$getPlayerPredicate();
                    if (playerPred == ContextAwarePredicate.ANY) {
                        if (matched == null) matched = new ArrayList<>(2);
                        matched.add(l);
                    } else {
                        if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                        if (playerPred.matches(playerCtx)) {
                            if (matched == null) matched = new ArrayList<>(2);
                            matched.add(l);
                        }
                    }
                }
            }
        } finally {
            cache.exit();
        }

        int grants = 0;
        if (matched != null) {
            grants = matched.size();
            for (int i = 0; i < grants; i++) matched.get(i).run(pa);
        }
        TurboStats.recordAdvDispatch(total, evaluated, grants);
        return true;
    }

    @Override
    public IndexCoverageSnapshot snapshot() {
        int total = 0;
        for (PlayerState st : players.values()) total += st.all.size();
        return new IndexCoverageSnapshot(name(), players.size(), total, total, 0, 0, 0);
    }
}
