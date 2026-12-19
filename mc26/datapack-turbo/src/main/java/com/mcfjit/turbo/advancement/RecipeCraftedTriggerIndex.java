package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.InvokerRecipeCraftedInstance;
import net.minecraft.advancements.predicates.entity.EntityPredicate;
import net.minecraft.advancements.triggers.RecipeCraftedTrigger;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.level.storage.loot.LootContext;
//? if >=26.3 {
import net.minecraft.core.Holder;
import net.minecraft.core.HolderSet;
import org.jetbrains.annotations.Nullable;
import java.util.Iterator;
//? }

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
            TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.computeIfAbsent(pa, k -> new PlayerBucket());
        bucket.add(listener);
    }

    @Override
    public void removeListener(
            PlayerAdvancements pa,
            TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return;
        bucket.remove(listener);
        if (bucket.totalCount == 0) {
            perPlayer.remove(pa);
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
        if (!TurboConfig.advancementIndexEnabled) {
            return false;
        }
        PlayerAdvancements pa = player.getAdvancements();
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null || bucket.totalCount == 0) {
            return true;
        }

        //? if >=26.3 {
        bucket.tryResolvePendingTags();
        //? }
        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> candidates = bucket.collectCandidates(recipeId);
        TurboStats.recordTriggerDispatch(name, bucket.totalCount, candidates.size());

        if (candidates.isEmpty()) {
            return true;
        }

        LootContext playerContext = null;
        TriggerEvalCache prevCache = null;
        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> matched = null;

        try {
            for (int i = 0, n = candidates.size(); i < n; i++) {
                TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener = candidates.get(i);
                RecipeCraftedTrigger.TriggerInstance inst = listener.trigger();
                if (!((InvokerRecipeCraftedInstance) (Object) inst).dpturbo$matches(recipeId, ingredients)) {
                    continue;
                }
                if (TriggerCompat.hasPlayerPredicate(inst)) {
                    if (playerContext == null) {
                        playerContext = EntityPredicate.createContext(player, player);
                        prevCache = TriggerEvalCache.open(player.level(), playerContext);
                    }
                    if (!TriggerCompat.matchesPlayerPredicate(inst, playerContext)) {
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

    List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> candidateListenersFor(
            PlayerAdvancements pa,
            ResourceKey<Recipe<?>> recipeId
    ) {
        PlayerBucket bucket = perPlayer.get(pa);
        if (bucket == null) return List.of();
        //? if >=26.3 {
        bucket.tryResolvePendingTags();
        //? }
        return bucket.collectCandidates(recipeId);
    }

    @Override
    public IndexCoverageSnapshot coverageSnapshot() {
        int total = 0;
        int indexed = 0;
        int wildcard = 0;
        int pending = 0;
        for (PlayerBucket b : perPlayer.values()) {
            total += b.totalCount;
            //? if >=26.3 {
            indexed += b.indexedCount;
            wildcard += b.wildcardListeners.size();
            pending += b.pendingRecipeTags.size();
            //? } else {
            //indexed += b.totalCount;
            //? }
        }
        return new IndexCoverageSnapshot(name, perPlayer.size(), total, indexed, 0, 0, wildcard, pending);
    }

    //? if >=26.3 {
    private enum Kind { BY_RECIPE, PENDING_TAG, WILDCARD }

    private static final class EntryRec {
        Kind kind;
        @Nullable HolderSet<Recipe<?>> recipeSet;
        @Nullable List<ResourceKey<Recipe<?>>> boundKeys;
    }

    private static final class PlayerBucket {
        final Map<ResourceKey<Recipe<?>>, LinkedHashSet<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>>> byRecipe =
                new HashMap<>();
        final LinkedHashSet<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> pendingRecipeTags =
                new LinkedHashSet<>();
        final LinkedHashSet<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> wildcardListeners =
                new LinkedHashSet<>();
        final Map<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>, EntryRec> records =
                new HashMap<>();
        int totalCount;
        int indexedCount;

        void add(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            if (records.containsKey(listener)) return;
            EntryRec rec = new EntryRec();
            totalCount++;
            HolderSet<Recipe<?>> recipes = listener.trigger().recipes();
            rec.recipeSet = recipes;
            if (recipes != null && PredicateConstraintExtractor.isHolderSetBound(recipes)) {
                bindRecipes(listener, rec, recipes);
            } else if (recipes != null) {
                rec.kind = Kind.PENDING_TAG;
                pendingRecipeTags.add(listener);
            } else {
                rec.kind = Kind.WILDCARD;
                wildcardListeners.add(listener);
            }
            records.put(listener, rec);
        }

        private void bindRecipes(
                TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener,
                EntryRec rec,
                HolderSet<Recipe<?>> hs
        ) {
            List<ResourceKey<Recipe<?>>> keys = new ArrayList<>(Math.max(1, hs.size()));
            for (Holder<Recipe<?>> h : hs) {
                Optional<ResourceKey<Recipe<?>>> keyOpt = h.unwrapKey();
                if (keyOpt.isEmpty()) {
                    rec.kind = Kind.WILDCARD;
                    wildcardListeners.add(listener);
                    return;
                }
                keys.add(keyOpt.get());
            }
            rec.kind = Kind.BY_RECIPE;
            rec.boundKeys = keys;
            for (ResourceKey<Recipe<?>> key : keys) {
                byRecipe.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(listener);
            }
            indexedCount++;
        }

        void tryResolvePendingTags() {
            if (pendingRecipeTags.isEmpty()) return;
            Iterator<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> it = pendingRecipeTags.iterator();
            while (it.hasNext()) {
                var l = it.next();
                EntryRec rec = records.get(l);
                if (rec == null || rec.recipeSet == null) {
                    it.remove();
                } else if (PredicateConstraintExtractor.isHolderSetBound(rec.recipeSet)) {
                    it.remove();
                    bindRecipes(l, rec, rec.recipeSet);
                }
            }
        }

        void remove(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            EntryRec rec = records.remove(listener);
            if (rec == null) return;
            totalCount--;
            switch (rec.kind) {
                case BY_RECIPE -> {
                    indexedCount--;
                    if (rec.boundKeys != null) {
                        for (ResourceKey<Recipe<?>> key : rec.boundKeys) {
                            var set = byRecipe.get(key);
                            if (set != null) {
                                set.remove(listener);
                                if (set.isEmpty()) byRecipe.remove(key);
                            }
                        }
                    }
                }
                case PENDING_TAG -> pendingRecipeTags.remove(listener);
                case WILDCARD -> wildcardListeners.remove(listener);
            }
        }

        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> collectCandidates(ResourceKey<Recipe<?>> recipeId) {
            var set = byRecipe.get(recipeId);
            int cap = (set != null ? set.size() : 0) + pendingRecipeTags.size() + wildcardListeners.size();
            if (cap == 0) return List.of();
            List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> out = new ArrayList<>(cap);
            if (set != null) out.addAll(set);
            if (!pendingRecipeTags.isEmpty()) out.addAll(pendingRecipeTags);
            if (!wildcardListeners.isEmpty()) out.addAll(wildcardListeners);
            return out;
        }
    }
    //? } else {
    //private static final class PlayerBucket {
    //    final Map<ResourceKey<Recipe<?>>, LinkedHashSet<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>>> byRecipe =
    //            new HashMap<>();
    //    int totalCount;
    //
    //    void add(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
    //        ResourceKey<Recipe<?>> key = listener.trigger().recipeId();
    //        if (byRecipe.computeIfAbsent(key, k -> new LinkedHashSet<>()).add(listener)) {
    //            totalCount++;
    //        }
    //    }
    //
    //    void remove(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
    //        ResourceKey<Recipe<?>> key = listener.trigger().recipeId();
    //        var set = byRecipe.get(key);
    //        if (set != null && set.remove(listener)) {
    //            totalCount--;
    //            if (set.isEmpty()) {
    //                byRecipe.remove(key);
    //            }
    //        }
    //    }
    //
    //    List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> collectCandidates(ResourceKey<Recipe<?>> recipeId) {
    //        var set = byRecipe.get(recipeId);
    //        return set == null ? List.of() : new ArrayList<>(set);
    //    }
    //}
    //? }
}
