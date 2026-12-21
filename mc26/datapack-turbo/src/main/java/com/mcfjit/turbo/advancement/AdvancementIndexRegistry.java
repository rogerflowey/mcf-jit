package com.mcfjit.turbo.advancement;

import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.common.IndexCoverageSnapshot;
import com.mcfjit.turbo.mixin.AccessorPlayerAdvancements;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.advancements.triggers.SimpleCriterionTrigger;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.PlayerList;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Central registry of all active {@link TriggerIndex} instances attached to Vanilla triggers.
 * Handles advancement completion/revocation notifications, server shutdown cleanup, and live
 * coverage reporting.
 */
public final class AdvancementIndexRegistry {

    private static final CopyOnWriteArrayList<TriggerIndex<?>> ALL_INDICES = new CopyOnWriteArrayList<>();
    private static final @Nullable Field PA_PLAYER_LIST_FIELD = declaredField(PlayerAdvancements.class, "playerList");
    private static final @Nullable Field PA_PLAYER_FIELD = declaredField(PlayerAdvancements.class, "player");

    private AdvancementIndexRegistry() {
    }

    public static <T extends SimpleCriterionTrigger.SimpleInstance, I extends TriggerIndex<T>> I attach(
            SimpleCriterionTrigger<T> trigger,
            I index
    ) {
        if (trigger instanceof IndexedCriterionTrigger<?> raw) {
            @SuppressWarnings("unchecked")
            IndexedCriterionTrigger<T> indexed = (IndexedCriterionTrigger<T>) raw;
            if (index instanceof McTriggerIndex<T> mcIndex) {
                mcIndex.attachTrigger(indexed);
            }
            indexed.dpturbo$setTriggerIndex(index);
            if (!ALL_INDICES.contains(index)) {
                ALL_INDICES.add(index);
            }
        }
        return index;
    }

    public static void registerIndexForTest(TriggerIndex<?> index) {
        if (index != null && !ALL_INDICES.contains(index)) {
            ALL_INDICES.add(index);
        }
    }

    public static void unregisterIndexForTest(TriggerIndex<?> index) {
        if (index != null) {
            ALL_INDICES.remove(index);
        }
    }

    public static void onAdvancementCompleted(PlayerAdvancements playerAdvancements, Identifier advancementId) {
        if (playerAdvancements == null || advancementId == null) return;
        for (TriggerIndex<?> index : ALL_INDICES) {
            index.onAdvancementCompleted(playerAdvancements, advancementId);
        }
    }

    public static void onAdvancementRevoked(PlayerAdvancements playerAdvancements, Identifier advancementId) {
        if (playerAdvancements == null || advancementId == null) return;
        for (TriggerIndex<?> index : ALL_INDICES) {
            index.onAdvancementRevoked(playerAdvancements, advancementId);
        }
    }

    public static void clearPlayerListeners(PlayerAdvancements playerAdvancements) {
        if (playerAdvancements == null) return;
        for (TriggerIndex<?> index : ALL_INDICES) {
            index.removeAllListeners(playerAdvancements);
        }
        if (playerAdvancements instanceof IndexedPlayerAdvancements indexed) {
            indexed.dpturbo$clearAllTriggerBuckets();
        }
    }

    /**
     * Cleans up per-player advancement index buckets when a {@link MinecraftServer} stops (ADR-7).
     * <p>
     * When {@code server != null}, cleans up ONLY players belonging to {@code server} (both online
     * players in {@code server.getPlayerList()} and any tracked {@link PlayerAdvancements} owned by
     * {@code server}) via {@link TriggerIndex#clearMatching}, leaving all other coexisting servers'
     * players and buckets 100% intact. When {@code server == null}, performs a full global reset.
     */
    public static void onServerStopped(@Nullable MinecraftServer server) {
        PredicateDeterminism.clearCaches();
        if (server == null) {
            for (TriggerIndex<?> index : ALL_INDICES) {
                index.clear();
            }
            return;
        }
        if (server.getPlayerList() != null) {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                if (player != null) {
                    clearPlayerListeners(player.getAdvancements());
                }
            }
        }
        for (TriggerIndex<?> index : ALL_INDICES) {
            index.clearMatching(pa -> belongsToServer(pa, server));
            index.onServerStopped(server);
        }
    }

    static boolean belongsToServer(@Nullable PlayerAdvancements pa, @Nullable MinecraftServer server) {
        if (pa == null || server == null) {
            return false;
        }
        return serverOf(pa) == server;
    }

    @Nullable
    static MinecraftServer serverOf(@Nullable PlayerAdvancements pa) {
        if (pa == null) {
            return null;
        }
        PlayerList playerList = extractPlayerList(pa);
        if (playerList != null && playerList.getServer() != null) {
            return playerList.getServer();
        }
        ServerPlayer player = extractPlayer(pa);
        return TurboServerAccess.serverOf(player);
    }

    @Nullable
    private static PlayerList extractPlayerList(PlayerAdvancements pa) {
        if (pa instanceof AccessorPlayerAdvancements acc) {
            return acc.dpturbo$getPlayerList();
        }
        if (PA_PLAYER_LIST_FIELD != null) {
            try {
                return (PlayerList) PA_PLAYER_LIST_FIELD.get(pa);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }

    @Nullable
    private static ServerPlayer extractPlayer(PlayerAdvancements pa) {
        if (pa instanceof AccessorPlayerAdvancements acc) {
            return acc.dpturbo$getPlayer();
        }
        if (PA_PLAYER_FIELD != null) {
            try {
                return (ServerPlayer) PA_PLAYER_FIELD.get(pa);
            } catch (ReflectiveOperationException ignored) {
            }
        }
        return null;
    }

    @Nullable
    private static Field declaredField(Class<?> cls, String name) {
        try {
            Field f = cls.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ignored) {
            return null;
        }
    }

    public static List<IndexCoverageSnapshot> coverageSnapshots() {
        List<IndexCoverageSnapshot> out = new ArrayList<>(ALL_INDICES.size());
        for (TriggerIndex<?> index : ALL_INDICES) {
            out.add(index.coverageSnapshot());
        }
        return out;
    }

    /**
     * Resolves a human-readable trigger name for observability from known {@link CriteriaTriggers} singletons.
     */
    public static String resolveTriggerName(SimpleCriterionTrigger<?> trigger) {
        if (trigger == CriteriaTriggers.INVENTORY_CHANGED) return "inventory_changed";
        if (trigger == CriteriaTriggers.RECIPE_CRAFTED) return "recipe_crafted";
        if (trigger == CriteriaTriggers.CRAFTER_RECIPE_CRAFTED) return "crafter_recipe_crafted";
        if (trigger == CriteriaTriggers.LOCATION) return "location";
        if (trigger == CriteriaTriggers.TICK) return "tick";
        if (trigger == CriteriaTriggers.SLEPT_IN_BED) return "slept_in_bed";
        if (trigger == CriteriaTriggers.RAID_WIN) return "hero_of_the_village";
        if (trigger == CriteriaTriggers.RAID_OMEN) return "voluntary_exile";
        if (trigger == CriteriaTriggers.AVOID_VIBRATION) return "avoid_vibration";
        if (trigger == CriteriaTriggers.PLAYER_KILLED_ENTITY) return "player_killed_entity";
        if (trigger == CriteriaTriggers.ENTITY_KILLED_PLAYER) return "entity_killed_player";
        if (trigger == CriteriaTriggers.KILL_MOB_NEAR_SCULK_CATALYST) return "kill_mob_near_sculk_catalyst";
        if (trigger == CriteriaTriggers.PLAYER_HURT_ENTITY) return "player_hurt_entity";
        if (trigger == CriteriaTriggers.ENTITY_HURT_PLAYER) return "entity_hurt_player";
        if (trigger == CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY) return "player_interacted_with_entity";
        if (trigger == CriteriaTriggers.PLAYER_SHEARED_EQUIPMENT) return "player_sheared_equipment";
        if (trigger == CriteriaTriggers.ITEM_USED_ON_BLOCK) return "item_used_on_block";
        if (trigger == CriteriaTriggers.PLACED_BLOCK) return "placed_block";
        if (trigger == CriteriaTriggers.ALLAY_DROP_ITEM_ON_BLOCK) return "allay_drop_item_on_block";
        if (trigger == CriteriaTriggers.CONSUME_ITEM) return "consume_item";
        return trigger.getClass().getSimpleName();
    }
}
