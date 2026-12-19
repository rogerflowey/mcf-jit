package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboStats;
import com.mcfjit.turbo.mixin.AccessorAbstractCriterionTriggerInstance;
import com.mcfjit.turbo.mixin.AccessorItemUsedOnLocationInstance;
import net.minecraft.advancements.CriterionTrigger;
import net.minecraft.advancements.critereon.ContextAwarePredicate;
import net.minecraft.advancements.critereon.EntityPredicate;
import net.minecraft.advancements.critereon.ItemUsedOnLocationTrigger;
import net.minecraft.core.BlockPos;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;

import java.util.*;

/**
 * Inverted index for MC 1.20.1 {@link ItemUsedOnLocationTrigger}
 * ({@code item_used_on_block}, {@code placed_block}, {@code allay_drop_item_on_block})
 * keyed by {@link Block}, {@link TagKey}{@code <Block>}, {@link Item}, and {@link TagKey}{@code <Item>}.
 * Avoids allocating {@link LootParams}/{@link LootContext} completely when no listener matches!
 */
public final class ItemUsedOnLocationTriggerIndex implements TriggerIndex<ItemUsedOnLocationTrigger.TriggerInstance> {

    private static final class Entry {
        final CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener;
        final PredicateConstraintExtractor.LocationBlockConstraint constraint;
        final boolean wildcard;

        Entry(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener,
              PredicateConstraintExtractor.LocationBlockConstraint constraint,
              boolean wildcard) {
            this.listener = listener;
            this.constraint = constraint;
            this.wildcard = wildcard;
        }
    }

    private static final class PlayerState {
        final Map<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>, Entry> all = new HashMap<>();
        final Map<Block, List<Entry>> byBlock = new IdentityHashMap<>();
        final Map<TagKey<Block>, List<Entry>> byBlockTag = new HashMap<>();
        final Map<Item, List<Entry>> byTool = new IdentityHashMap<>();
        final Map<TagKey<Item>, List<Entry>> byToolTag = new HashMap<>();
        final List<Entry> wildcards = new ArrayList<>();
        int indexedCount = 0;

        void add(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            if (all.containsKey(listener)) return;
            ContextAwarePredicate loc = ((AccessorItemUsedOnLocationInstance) (Object) listener.getTriggerInstance())
                    .dpturbo$getLocation();
            PredicateConstraintExtractor.LocationBlockConstraint c = PredicateConstraintExtractor.extractLocationBlock(loc);
            boolean indexed = c.hasBlockConstraint()
                    || !c.toolConstraint().exactItems().isEmpty()
                    || c.toolConstraint().itemTag() != null;

            Entry e = new Entry(listener, c, !indexed);
            all.put(listener, e);
            if (!indexed) {
                wildcards.add(e);
                return;
            }
            indexedCount++;
            if (!c.blocks().isEmpty()) {
                for (Block b : c.blocks()) byBlock.computeIfAbsent(b, k -> new ArrayList<>(2)).add(e);
            } else if (!c.blockTags().isEmpty()) {
                for (TagKey<Block> t : c.blockTags()) byBlockTag.computeIfAbsent(t, k -> new ArrayList<>(2)).add(e);
            } else if (!c.toolConstraint().exactItems().isEmpty()) {
                for (Item item : c.toolConstraint().exactItems()) byTool.computeIfAbsent(item, k -> new ArrayList<>(2)).add(e);
            } else if (c.toolConstraint().itemTag() != null) {
                byToolTag.computeIfAbsent(c.toolConstraint().itemTag(), k -> new ArrayList<>(2)).add(e);
            }
        }

        void remove(CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
            Entry e = all.remove(listener);
            if (e == null) return;
            if (e.wildcard) {
                wildcards.remove(e);
                return;
            }
            indexedCount--;
            PredicateConstraintExtractor.LocationBlockConstraint c = e.constraint;
            if (!c.blocks().isEmpty()) {
                for (Block b : c.blocks()) removeFromMap(byBlock, b, e);
            } else if (!c.blockTags().isEmpty()) {
                for (TagKey<Block> t : c.blockTags()) removeFromMap(byBlockTag, t, e);
            } else if (!c.toolConstraint().exactItems().isEmpty()) {
                for (Item item : c.toolConstraint().exactItems()) removeFromMap(byTool, item, e);
            } else if (c.toolConstraint().itemTag() != null) {
                removeFromMap(byToolTag, c.toolConstraint().itemTag(), e);
            }
        }

        private static <K> void removeFromMap(Map<K, List<Entry>> map, K key, Entry e) {
            List<Entry> list = map.get(key);
            if (list != null) {
                list.remove(e);
                if (list.isEmpty()) map.remove(key);
            }
        }
    }

    private final String triggerName;
    private final Map<PlayerAdvancements, PlayerState> players = new IdentityHashMap<>();

    public ItemUsedOnLocationTriggerIndex(String triggerName) {
        this.triggerName = triggerName;
    }

    @Override
    public String name() {
        return triggerName;
    }

    @Override
    public void onListenerAdded(PlayerAdvancements pa, CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
        players.computeIfAbsent(pa, k -> new PlayerState()).add(listener);
    }

    @Override
    public void onListenerRemoved(PlayerAdvancements pa, CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance> listener) {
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

    public boolean dispatch(ServerPlayer player, BlockPos pos, ItemStack tool) {
        if (!TurboConfig.isAdvancementIndexEnabled()) return false;
        PlayerAdvancements pa = player.getAdvancements();
        PlayerState st = players.get(pa);
        if (st == null || st.all.isEmpty()) return true;

        int total = st.all.size();
        ServerLevel level = player.serverLevel();
        BlockState state = level.getBlockState(pos);
        Block block = state.getBlock();

        Set<Entry> candidates = null;
        if (!st.wildcards.isEmpty()) {
            candidates = Collections.newSetFromMap(new IdentityHashMap<>(st.wildcards.size() + 4));
            candidates.addAll(st.wildcards);
        }
        List<Entry> blkBucket = st.byBlock.get(block);
        if (blkBucket != null && !blkBucket.isEmpty()) {
            if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(blkBucket.size() + 4));
            candidates.addAll(blkBucket);
        }
        if (!st.byBlockTag.isEmpty()) {
            for (Map.Entry<TagKey<Block>, List<Entry>> e : st.byBlockTag.entrySet()) {
                if (state.is(e.getKey())) {
                    if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                    candidates.addAll(e.getValue());
                }
            }
        }
        if (tool != null && !tool.isEmpty()) {
            List<Entry> toolBucket = st.byTool.get(tool.getItem());
            if (toolBucket != null && !toolBucket.isEmpty()) {
                if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(toolBucket.size() + 4));
                candidates.addAll(toolBucket);
            }
            if (!st.byToolTag.isEmpty()) {
                for (Map.Entry<TagKey<Item>, List<Entry>> e : st.byToolTag.entrySet()) {
                    if (tool.is(e.getKey())) {
                        if (candidates == null) candidates = Collections.newSetFromMap(new IdentityHashMap<>(8));
                        candidates.addAll(e.getValue());
                    }
                }
            }
        }

        if (candidates == null || candidates.isEmpty()) {
            TurboStats.recordAdvDispatch(total, 0, 0);
            return true;
        }

        LootParams params = new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, pos.getCenter())
                .withParameter(LootContextParams.THIS_ENTITY, player)
                .withParameter(LootContextParams.BLOCK_STATE, state)
                .withParameter(LootContextParams.TOOL, tool)
                .create(LootContextParamSets.ADVANCEMENT_LOCATION);
        LootContext locCtx = new LootContext.Builder(params).create(null);

        TriggerEvalCache cache = TriggerEvalCache.enter(level);
        List<CriterionTrigger.Listener<ItemUsedOnLocationTrigger.TriggerInstance>> matched = null;
        int evaluated = 0;
        try {
            LootContext playerCtx = null;
            for (Entry entry : candidates) {
                evaluated++;
                ItemUsedOnLocationTrigger.TriggerInstance inst = entry.listener.getTriggerInstance();
                if (inst.matches(locCtx)) {
                    ContextAwarePredicate playerPred = ((AccessorAbstractCriterionTriggerInstance) (Object) inst)
                            .dpturbo$getPlayerPredicate();
                    if (playerPred == ContextAwarePredicate.ANY) {
                        if (matched == null) matched = new ArrayList<>(4);
                        matched.add(entry.listener);
                    } else {
                        if (playerCtx == null) playerCtx = EntityPredicate.createContext(player, player);
                        if (playerPred.matches(playerCtx)) {
                            if (matched == null) matched = new ArrayList<>(4);
                            matched.add(entry.listener);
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
        int total = 0, indexed = 0, wild = 0;
        for (PlayerState st : players.values()) {
            total += st.all.size();
            indexed += st.indexedCount;
            wild += st.wildcards.size();
        }
        return new IndexCoverageSnapshot(triggerName, players.size(), total, indexed, wild, 0, 0);
    }
}
