package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.common.DenseIdList;
import com.mcfjit.turbo.common.HolderSetBucket;
import com.mcfjit.turbo.common.SharedCriterionRegistry;
import com.mcfjit.turbo.common.SharedHolderSetIndex;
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
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;

/**
 * O(1) server-shared inverted index for {@link RecipeCraftedTrigger} ({@code RECIPE_CRAFTED} and
 * {@code CRAFTER_RECIPE_CRAFTED}) keyed by {@link ResourceKey}{@code <Recipe<?>>}
 * (Battle D1 &amp; Battle D3).
 */
public final class RecipeCraftedTriggerIndex extends McTriggerIndex<RecipeCraftedTrigger.TriggerInstance> {

    public RecipeCraftedTriggerIndex(String name) {
        super(name);
    }

    @Override
    protected PlayerBucketBase<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> createBucket(
            PlayerAdvancements player
    ) {
        return new PlayerBucket(resolveSharedState(player, SharedState::new));
    }

    @Override
    public void clear() {
        super.clear();
        clearAllSharedStates();
    }

    int staticAnalysisCount() {
        return totalStaticAnalysisCount();
    }

    int sharedActiveEntryCount() {
        return totalSharedActiveEntryCount();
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

        SharedState shared = bucket.shared;
        if (shared.byRecipe.hasPending()) {
            shared.tryResolvePendingTags();
        }
        DenseIdList recipeBucket = shared.byRecipe.rawBucket(recipeId);
        DenseIdList pending = shared.byRecipe.rawPending();
        DenseIdList wild = shared.wildcardIds;

        BitSet active = bucket.activeCriteria;
        Object[] metas = shared.registry.rawMetadata();
        int candidateCount = 0;
        LootContext playerCtx = null;
        TriggerEvalCache prevCache = null;
        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> matched = null;

        try {
            for (int pass = 0; pass < 3; pass++) {
                DenseIdList list = switch (pass) {
                    case 0 -> recipeBucket;
                    case 1 -> pending;
                    case 2 -> wild;
                    default -> null;
                };
                if (list == null || list.isEmpty()) continue;
                int[] ids = list.rawArray();
                int n = Math.min(list.size(), ids.length);
                for (int i = 0; i < n; i++) {
                    int id = ids[i];
                    if (!active.get(id)) continue;
                    StaticCriterion sc = (id < metas.length) ? (StaticCriterion) metas[id] : null;
                    if (sc == null) continue;
                    candidateCount++;
                    RecipeCraftedTrigger.TriggerInstance inst = sc.listener.trigger();
                    if (!((InvokerRecipeCraftedInstance) (Object) inst).dpturbo$matches(recipeId, ingredients)) {
                        continue;
                    }
                    if (sc.hasPlayerPredicate) {
                        if (playerCtx == null) {
                            playerCtx = EntityPredicate.createContext(player, player);
                            prevCache = TriggerEvalCache.open(player.level(), playerCtx);
                        }
                        if (!TriggerCompat.matchesPlayerPredicate(inst, playerCtx)) {
                            continue;
                        }
                    }
                    if (matched == null) {
                        matched = new ArrayList<>(2);
                    }
                    matched.add(sc.listener);
                }
            }
        } finally {
            if (playerCtx != null) {
                TriggerEvalCache.close(prevCache);
            }
        }

        TurboStats.recordTriggerDispatch(server, statsSlot(), triggerName(), bucket.totalCount, candidateCount);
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
        PlayerBucket bucket = getBucket(pa);
        if (bucket == null || bucket.isEmpty()) return List.of();
        SharedState shared = bucket.shared;
        if (shared.byRecipe.hasPending()) {
            shared.tryResolvePendingTags();
        }
        BitSet active = bucket.activeCriteria;
        Object[] listeners = shared.registry.rawListeners();
        List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> out = new ArrayList<>();
        collectActive(shared.byRecipe.rawBucket(recipeId), active, listeners, out);
        collectActive(shared.byRecipe.rawPending(), active, listeners, out);
        collectActive(shared.wildcardIds, active, listeners, out);
        return out;
    }

    @SuppressWarnings("unchecked")
    private static void collectActive(
            @Nullable DenseIdList list,
            BitSet active,
            Object[] listeners,
            List<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> out
    ) {
        if (list == null || list.isEmpty()) return;
        int[] ids = list.rawArray();
        int n = Math.min(list.size(), ids.length);
        for (int i = 0; i < n; i++) {
            int id = ids[i];
            if (active.get(id) && id < listeners.length && listeners[id] != null) {
                out.add((TriggerEntry<RecipeCraftedTrigger.TriggerInstance>) listeners[id]);
            }
        }
    }

    private static final class StaticCriterion {
        final TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener;
        final boolean hasPlayerPredicate;
        boolean inByRecipe;

        StaticCriterion(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            this.listener = listener;
            this.hasPlayerPredicate = TriggerCompat.hasPlayerPredicate(listener.trigger());
        }
    }

    private static final class SharedState implements ServerSharedState {
        final SharedCriterionRegistry<
                CriterionKey<RecipeCraftedTrigger.TriggerInstance>,
                TriggerEntry<RecipeCraftedTrigger.TriggerInstance>,
                StaticCriterion> registry = new SharedCriterionRegistry<>();
        final SharedHolderSetIndex<ResourceKey<Recipe<?>>> byRecipe = SharedHolderSetIndex.equalityKeyed();
        final DenseIdList wildcardIds = new DenseIdList();

        @Override
        public int staticAnalysisCount() {
            return registry.staticAnalysisCount();
        }

        @Override
        public int sharedActiveEntryCount() {
            return registry.activeEntryCount();
        }

        @Override
        public synchronized void clear() {
            registry.clear();
            resetEmpty();
        }

        synchronized int lookupId(CriterionKey<RecipeCraftedTrigger.TriggerInstance> key) {
            return registry.lookupId(key);
        }

        synchronized int acquire(
                CriterionKey<RecipeCraftedTrigger.TriggerInstance> key,
                TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener
        ) {
            return registry.acquire(key, listener, StaticCriterion::new, this::indexStatic);
        }

        synchronized void release(int id) {
            registry.release(id, this::evictStatic, this::resetEmpty);
        }

        synchronized void tryResolvePendingTags() {
            if (!byRecipe.hasPending()) return;
            byRecipe.tryResolvePending(id -> {
                StaticCriterion sc = registry.metadata(id);
                if (sc != null) {
                    sc.inByRecipe = false;
                    wildcardIds.addUnchecked(id);
                }
            });
        }

        @Nullable
        StaticCriterion meta(int id) {
            return registry.metadata(id);
        }

        private void indexStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            //? if >=26.3 {
            HolderSet<Recipe<?>> recipes = sc.listener.trigger().recipes();
            if (recipes != null) {
                var res = byRecipe.add(id, recipeHolderSetKeys(recipes));
                if (res != HolderSetBucket.AddResult.FALLBACK_WILDCARD) {
                    sc.inByRecipe = true;
                    return;
                }
            }
            sc.inByRecipe = false;
            wildcardIds.addUnchecked(id);
            //? } else {
            //ResourceKey<Recipe<?>> key = sc.listener.trigger().recipeId();
            //if (key != null && byRecipe.addDirectKey(id, key) == HolderSetBucket.AddResult.BOUND) {
            //    sc.inByRecipe = true;
            //} else {
            //    sc.inByRecipe = false;
            //    wildcardIds.addUnchecked(id);
            //}
            //? }
        }

        private void evictStatic(int id) {
            StaticCriterion sc = registry.metadata(id);
            if (sc == null) return;
            if (sc.inByRecipe) {
                byRecipe.remove(id);
            } else {
                wildcardIds.remove(id);
            }
        }

        private void resetEmpty() {
            byRecipe.clear();
            wildcardIds.clear();
        }
    }

    private static final class PlayerBucket
            extends PlayerBucketBase<TriggerEntry<RecipeCraftedTrigger.TriggerInstance>> {

        private final SharedState shared;
        final BitSet activeCriteria = new BitSet();
        int totalCount;

        PlayerBucket(SharedState shared) {
            this.shared = shared;
        }

        @Override
        public boolean add(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            CriterionKey<RecipeCraftedTrigger.TriggerInstance> key = new CriterionKey<>(listener);
            int existingId = shared.lookupId(key);
            if (existingId >= 0 && activeCriteria.get(existingId)) {
                return false;
            }
            int id = shared.acquire(key, listener);
            activeCriteria.set(id);
            totalCount++;
            return true;
        }

        @Override
        public boolean remove(TriggerEntry<RecipeCraftedTrigger.TriggerInstance> listener) {
            int id = shared.lookupId(new CriterionKey<>(listener));
            if (id < 0 || !activeCriteria.get(id)) {
                return false;
            }
            activeCriteria.clear(id);
            totalCount--;
            shared.release(id);
            return true;
        }

        @Override public int totalCount() { return totalCount; }

        @Override
        public int indexedCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byRecipe.isBound(id)) c++;
            }
            return c;
        }

        @Override
        public int wildcardCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                StaticCriterion sc = shared.meta(id);
                if (sc != null && !sc.inByRecipe) c++;
            }
            return c;
        }

        @Override
        public int pendingTagCount() {
            int c = 0;
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                if (shared.byRecipe.isPending(id)) c++;
            }
            return c;
        }

        @Override
        public void clear() {
            for (int id = activeCriteria.nextSetBit(0); id >= 0; id = activeCriteria.nextSetBit(id + 1)) {
                shared.release(id);
            }
            activeCriteria.clear();
            totalCount = 0;
            super.clear();
        }
    }
}
