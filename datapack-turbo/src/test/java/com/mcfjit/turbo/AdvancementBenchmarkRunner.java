package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.common.IndexCoverageSnapshot;
import com.mcfjit.turbo.common.TurboConfigState;
import com.mcfjit.turbo.common.TurboServerContext;
import com.mcfjit.turbo.mixin.AccessorPlayerAdvancements;
import com.mcfjit.turbo.mixin.AccessorPlayerList;
import com.mojang.authlib.GameProfile;
//? if >=1.21.6 {
import io.netty.channel.ChannelFutureListener;
//? } else {
//import net.minecraft.network.PacketSendListener;
//? }
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
//? if >=1.20.5 {
import net.minecraft.core.component.DataComponents;
//? }
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.item.crafting.Recipe;
//? }
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ClientInformation;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.EntityType;
//? if >=1.21.11 {
import net.minecraft.world.entity.monster.zombie.Zombie;
//? } else {
//import net.minecraft.world.entity.monster.Zombie;
//? }
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.enchantment.Enchantment;
import net.minecraft.world.item.enchantment.Enchantments;
//? if >=1.20.5 {
import net.minecraft.world.item.enchantment.ItemEnchantments;
//? } else {
//import net.minecraft.world.item.EnchantedBookItem;
//import net.minecraft.world.item.enchantment.EnchantmentInstance;
//? }
//? if >=1.21.2 {
import net.minecraft.world.item.equipment.trim.ArmorTrim;
import net.minecraft.world.item.equipment.trim.TrimMaterial;
import net.minecraft.world.item.equipment.trim.TrimMaterials;
import net.minecraft.world.item.equipment.trim.TrimPattern;
import net.minecraft.world.item.equipment.trim.TrimPatterns;
//? } else {
//import net.minecraft.world.item.armortrim.ArmorTrim;
//import net.minecraft.world.item.armortrim.TrimMaterial;
//import net.minecraft.world.item.armortrim.TrimMaterials;
//import net.minecraft.world.item.armortrim.TrimPattern;
//import net.minecraft.world.item.armortrim.TrimPatterns;
//? }
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.server.players.PlayerList;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Deterministic in-server advancement trigger benchmark and parity harness executed by
 * {@code /dpturbo bench_adv <iterations>}.
 * <p>
 * Constructs real in-world {@link ServerPlayer} instances with real loaded {@link PlayerAdvancements}
 * from the active server's datapacks, verifies 100% bit-exact granted advancement/criteria parity
 * between index-OFF (pure Vanilla path) and index-ON, and runs 5 timed trials measuring
 * median ms per 1,000 triggers across {@code INVENTORY_CHANGED}, {@code LOCATION},
 * {@code RECIPE_CRAFTED}, and {@code TICK}.
 */
public final class AdvancementBenchmarkRunner {

    private static final int TRIALS = 5;
    private static final Set<PlayerAdvancements> ISOLATED_BENCH_ADVANCEMENTS = ConcurrentHashMap.newKeySet();

    private AdvancementBenchmarkRunner() {
    }

    /**
     * Returns {@code true} iff {@code pa} belongs to a temporary benchmark {@link ServerPlayer}
     * whose advancement rewards and chat broadcasts must be suppressed.
     */
    public static boolean isIsolatedBenchPlayer(@Nullable PlayerAdvancements pa) {
        return pa != null && !ISOLATED_BENCH_ADVANCEMENTS.isEmpty() && ISOLATED_BENCH_ADVANCEMENTS.contains(pa);
    }

    public static String run(MinecraftServer server, int iterations) {
        int iters = Math.max(100, Math.min(iterations, 50_000));
        TurboServerContext ctx = TurboServerAccess.of(server);
        TurboConfigState cfg = ctx.config();
        boolean prevEnabled = cfg.isEnabled();
        boolean prevAdvEnabled = cfg.isRawAdvancementIndexEnabled();

        ServerLevel overworld = server.overworld();
        List<ItemStack> parityItems = buildParityItems(server);
        //? if >=1.21.2 {
        List<ResourceKey<Recipe<?>>> parityRecipes = buildRecipes();
        //? } else {
        //List<net.minecraft.resources.Identifier> parityRecipes = buildRecipes();
        //? }
        List<ItemStack> timingItems = buildTimingItems();

        StringBuilder report = new StringBuilder();
        try {
            // =====================================================================
            // Phase 1: 100% Bit-Exact Granted Advancement / Criteria Parity Check
            // =====================================================================
            ServerPlayer vanillaPlayer = null;
            ServerPlayer indexedPlayer = null;
            Set<String> vanillaGrants;
            Set<String> indexedGrants;
            String coverageSummary;
            try {
                vanillaPlayer = createBenchPlayer(server, overworld, "dp_parity_van");
                indexedPlayer = createBenchPlayer(server, overworld, "dp_parity_idx");
                // Capture coverage snapshot right after loading a fresh player's advancements!
                coverageSummary = formatCoverageSummary();

                TurboConfig.setAdvancementIndexEnabled(server, false);
                runParityScenario(server, vanillaPlayer, parityItems, parityRecipes);
                vanillaGrants = snapshotGrantedCriteria(vanillaPlayer.getAdvancements());

                TurboConfig.setAdvancementIndexEnabled(server, true);
                runParityScenario(server, indexedPlayer, parityItems, parityRecipes);
                indexedGrants = snapshotGrantedCriteria(indexedPlayer.getAdvancements());
            } finally {
                cleanupBenchPlayer(server, vanillaPlayer);
                cleanupBenchPlayer(server, indexedPlayer);
            }

            Set<String> missing = new TreeSet<>(vanillaGrants);
            missing.removeAll(indexedGrants);
            Set<String> extra = new TreeSet<>(indexedGrants);
            extra.removeAll(vanillaGrants);
            boolean parityOk = missing.isEmpty() && extra.isEmpty();

            report.append(String.format(
                    "PARITY: %s | vanilla_grants=%d | indexed_grants=%d | missing=%d | extra=%d\n",
                    parityOk ? "PASS" : "FAIL",
                    vanillaGrants.size(), indexedGrants.size(), missing.size(), extra.size()
            ));
            if (!parityOk) {
                int shown = 0;
                for (String m : missing) {
                    if (shown++ >= 10) break;
                    report.append("  MISSING: ").append(m).append('\n');
                }
                shown = 0;
                for (String e : extra) {
                    if (shown++ >= 10) break;
                    report.append("  EXTRA: ").append(e).append('\n');
                }
            }
            report.append(coverageSummary);

            // =====================================================================
            // Phase 2: 5-Trial Steady-State Timing Benchmark (ms per 1,000 triggers)
            // =====================================================================
            ServerPlayer timingPlayer = null;
            try {
                timingPlayer = createBenchPlayer(server, overworld, "dp_timing_ply");
                final ServerPlayer tp = timingPlayer;
                tp.setPos(0.5, 70.0, 0.5);
                for (int i = 0; i < Math.min(timingItems.size(), 27); i++) {
                    tp.getInventory().setItem(i, timingItems.get(i).copy());
                }
                TurboConfig.setAdvancementIndexEnabled(server, true);
                runWarmup(tp, timingItems, parityRecipes, Math.min(200, iters));
                TurboConfig.setAdvancementIndexEnabled(server, false);
                runWarmup(tp, timingItems, parityRecipes, Math.min(200, iters));

                int activeInv = countTriggerListeners(CriteriaTriggers.INVENTORY_CHANGED, tp);
                int activeLoc = countTriggerListeners(CriteriaTriggers.LOCATION, tp);
                int activeRec = countTriggerListeners(CriteriaTriggers.RECIPE_CRAFTED, tp);
                int activeTick = countTriggerListeners(CriteriaTriggers.TICK, tp);

                report.append(String.format(
                        "TIMING_SETUP: iterations=%d | trials=%d | active_listeners(inv=%d, loc=%d, rec=%d, tick=%d)\n",
                        iters, TRIALS, activeInv, activeLoc, activeRec, activeTick
                ));

                // 1. INVENTORY_CHANGED
                BenchResult invRes = benchTrigger(server, iters, () -> {
                    for (int i = 0; i < iters; i++) {
                        ItemStack st = timingItems.get(i % timingItems.size());
                        CriteriaTriggers.INVENTORY_CHANGED.trigger(tp, tp.getInventory(), st);
                    }
                });

                // 2. LOCATION
                BenchResult locRes = benchTrigger(server, iters, () -> {
                    for (int i = 0; i < iters; i++) {
                        CriteriaTriggers.LOCATION.trigger(tp);
                    }
                });

                // 3. RECIPE_CRAFTED
                BenchResult recRes = benchTrigger(server, iters, () -> {
                    List<ItemStack> emptyIng = List.of();
                    for (int i = 0; i < iters; i++) {
                        //? if >=1.21.2 {
                        ResourceKey<Recipe<?>> rk = parityRecipes.get(i % parityRecipes.size());
                        //? } else {
                        //net.minecraft.resources.Identifier rk = parityRecipes.get(i % parityRecipes.size());
                        //? }
                        CriteriaTriggers.RECIPE_CRAFTED.trigger(tp, rk, emptyIng);
                    }
                });

                // 4. TICK
                BenchResult tickRes = benchTrigger(server, iters, () -> {
                    for (int i = 0; i < iters; i++) {
                        CriteriaTriggers.TICK.trigger(tp);
                    }
                });

                int afterInv = countTriggerListeners(CriteriaTriggers.INVENTORY_CHANGED, tp);
                int afterLoc = countTriggerListeners(CriteriaTriggers.LOCATION, tp);
                int afterRec = countTriggerListeners(CriteriaTriggers.RECIPE_CRAFTED, tp);
                int afterTick = countTriggerListeners(CriteriaTriggers.TICK, tp);

                report.append(formatBenchLine("INVENTORY_CHANGED", invRes, activeInv, afterInv));
                report.append(formatBenchLine("LOCATION", locRes, activeLoc, afterLoc));
                report.append(formatBenchLine("RECIPE_CRAFTED", recRes, activeRec, afterRec));
                report.append(formatBenchLine("TICK", tickRes, activeTick, afterTick));
            } finally {
                cleanupBenchPlayer(server, timingPlayer);
            }
        } finally {
            cfg.setEnabled(prevEnabled);
            cfg.setAdvancementIndexEnabled(prevAdvEnabled);
            if (ctx.isActive()) {
                TurboConfig.syncFieldsFromActive();
            }
        }
        return report.toString();
    }

    private record BenchResult(
            double vanillaMedianMsPer1k,
            double indexedMedianMsPer1k,
            double[] vanillaTrialsMsPer1k,
            double[] indexedTrialsMsPer1k,
            long totalListenersSeen,
            long candidateListenersSeen,
            long cacheHits
    ) {
        double speedup() {
            return indexedMedianMsPer1k > 0 ? vanillaMedianMsPer1k / indexedMedianMsPer1k : 0.0;
        }

        double skipPercent() {
            if (totalListenersSeen <= 0) return 0.0;
            return 100.0 * (totalListenersSeen - candidateListenersSeen) / totalListenersSeen;
        }
    }

    private static BenchResult benchTrigger(MinecraftServer server, int iterations, Runnable workload) {
        double[] van = new double[TRIALS];
        double[] idx = new double[TRIALS];

        TurboConfig.setAdvancementIndexEnabled(server, false);
        workload.run();
        TurboConfig.setAdvancementIndexEnabled(server, true);
        workload.run();

        long totalSeen = 0;
        long candSeen = 0;
        long cacheHits = 0;
        var collector = TurboStats.collectorFor(server);

        for (int t = 0; t < TRIALS; t++) {
            TurboConfig.setAdvancementIndexEnabled(server, false);
            long t0 = System.nanoTime();
            workload.run();
            long t1 = System.nanoTime();
            van[t] = (t1 - t0) / 1_000_000.0 * (1000.0 / iterations);

            collector.reset();
            TurboConfig.setAdvancementIndexEnabled(server, true);
            long t2 = System.nanoTime();
            workload.run();
            long t3 = System.nanoTime();
            idx[t] = (t3 - t2) / 1_000_000.0 * (1000.0 / iterations);

            if (t == TRIALS - 1) {
                totalSeen = collector.advTotalListeners();
                candSeen = collector.advCandidateListeners();
                cacheHits = collector.advEvalCacheHits();
            }
        }

        return new BenchResult(median(van), median(idx), van, idx, totalSeen, candSeen, cacheHits);
    }

    private static double median(double[] arr) {
        double[] copy = Arrays.copyOf(arr, arr.length);
        Arrays.sort(copy);
        return copy[copy.length / 2];
    }

    private static String formatBenchLine(String name, BenchResult r, int beforeListeners, int afterListeners) {
        return String.format(
                "BENCH %-18s | vanilla=%.3f ms/1k | indexed=%.3f ms/1k | speedup=%.2fx | skip=%.2f%% | cacheHits=%d | listeners=%d->%d\n",
                name,
                r.vanillaMedianMsPer1k(),
                r.indexedMedianMsPer1k(),
                r.speedup(),
                r.skipPercent(),
                r.cacheHits(),
                beforeListeners,
                afterListeners
        );
    }

    private static void runWarmup(
            ServerPlayer player,
            List<ItemStack> items,
            //? if >=1.21.2 {
            List<ResourceKey<Recipe<?>>> recipes,
            //? } else {
            //List<net.minecraft.resources.Identifier> recipes,
            //? }
            int count
    ) {
        for (int i = 0; i < count; i++) {
            CriteriaTriggers.INVENTORY_CHANGED.trigger(player, player.getInventory(), items.get(i % items.size()));
            CriteriaTriggers.LOCATION.trigger(player);
            CriteriaTriggers.RECIPE_CRAFTED.trigger(player, recipes.get(i % recipes.size()), List.of());
            CriteriaTriggers.TICK.trigger(player);
        }
    }

    private static void runParityScenario(
            MinecraftServer server,
            ServerPlayer player,
            List<ItemStack> items,
            //? if >=1.21.2 {
            List<ResourceKey<Recipe<?>>> recipes
            //? } else {
            //List<net.minecraft.resources.Identifier> recipes
            //? }
    ) {
        ServerLevel overworld = server.overworld();
        player.setPos(0.5, 70.0, 0.5);

        int slot = 0;
        for (ItemStack stack : items) {
            ItemStack copy = stack.copy();
            if (!copy.isEmpty()) {
                player.getInventory().setItem(slot % 36, copy);
                //? if >=1.20.5 {
                if (copy.get(DataComponents.TRIM) != null) {
                    player.setItemSlot(net.minecraft.world.entity.EquipmentSlot.CHEST, copy.copy());
                }
                //? } else {
                //if (ArmorTrim.getTrim(server.registryAccess(), copy, false).isPresent()) {
                //    player.setItemSlot(net.minecraft.world.entity.EquipmentSlot.CHEST, copy.copy());
                //}
                //? }
                slot++;
            }
            CriteriaTriggers.INVENTORY_CHANGED.trigger(player, player.getInventory(), copy);
        }

        BlockPos pos = BlockPos.containing(0.5, 69.0, 0.5);
        for (ItemStack stack : items) {
            if (!stack.isEmpty()) {
                CriteriaTriggers.CONSUME_ITEM.trigger(player, stack.copy());
                CriteriaTriggers.PLACED_BLOCK.trigger(player, pos, stack.copy());
                CriteriaTriggers.ITEM_USED_ON_BLOCK.trigger(player, pos, stack.copy());
            }
        }

        //? if >=1.21.2 {
        for (ResourceKey<Recipe<?>> rk : recipes) {
            CriteriaTriggers.RECIPE_CRAFTED.trigger(player, rk, List.of(new ItemStack(Items.OAK_PLANKS)));
        }
        //? } else {
        //for (net.minecraft.resources.Identifier rk : recipes) {
        //    CriteriaTriggers.RECIPE_CRAFTED.trigger(player, rk, List.of(new ItemStack(Items.OAK_PLANKS)));
        //}
        //? }

        double[][] coords = {
                {0.5, 70.0, 0.5},
                {0.5, 200.0, 0.5},
                {0.5, -50.0, 0.5},
                {64.5, 70.0, 64.5},
                {-64.5, 70.0, -64.5}
        };
        for (double[] c : coords) {
            player.setPos(c[0], c[1], c[2]);
            CriteriaTriggers.LOCATION.trigger(player);
        }

        ServerLevel nether = server.getLevel(Level.NETHER);
        if (nether != null) {
            player.setPos(0.5, 70.0, 0.5);
            CriteriaTriggers.LOCATION.trigger(player);
        }

        for (int i = 0; i < 10; i++) {
            CriteriaTriggers.TICK.trigger(player);
        }

        Zombie zombie = new Zombie(EntityType.ZOMBIE, overworld);
        zombie.setPos(0.5, 70.0, 0.5);
        CriteriaTriggers.PLAYER_KILLED_ENTITY.trigger(player, zombie, overworld.damageSources().playerAttack(player));
        CriteriaTriggers.PLAYER_HURT_ENTITY.trigger(player, zombie, overworld.damageSources().playerAttack(player), 6.0f, 6.0f, false);
        CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY.trigger(player, new ItemStack(Items.APPLE), zombie);

        player.setPos(0.5, 70.0, 0.5);
        CriteriaTriggers.LOCATION.trigger(player);
    }

    private static ServerPlayer createBenchPlayer(MinecraftServer server, ServerLevel level, String name) {
        GameProfile profile = new GameProfile(UUID.randomUUID(), name);
        ServerPlayer player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        //? if >=1.20.5 {
        Connection conn = new Connection(PacketFlow.SERVERBOUND);
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        //? } else {
        //Connection conn = new Connection(PacketFlow.SERVERBOUND) {
        //    @Override
        //    public void setListener(net.minecraft.network.PacketListener listener) {
        //    }
        //};
        //CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile);
        //? }
        player.connection = new ServerGamePacketListenerImpl(server, conn, player, cookie) {
            @Override
            public void send(Packet<?> packet) {
            }

            //? if >=1.21.6 {
            @Override
            public void send(Packet<?> packet, @Nullable ChannelFutureListener listener) {
            }
            //? } else {
            //@Override
            //public void send(Packet<?> packet, @Nullable PacketSendListener listener) {
            //}
            //? }
        };
        PlayerAdvancements pa = player.getAdvancements();
        if (pa != null) {
            ISOLATED_BENCH_ADVANCEMENTS.add(pa);
        }
        return player;
    }

    /**
     * Thoroughly removes a temporary benchmark {@link ServerPlayer} from {@link PlayerList}
     * ({@code players}, {@code playersByUUID}, {@code advancements}, {@code stats}), unregisters
     * all trigger listeners, clears reward/broadcast isolation, and deletes any temporary
     * advancement, stats, or playerdata files on disk.
     */
    static void cleanupBenchPlayer(@Nullable MinecraftServer server, @Nullable ServerPlayer player) {
        if (player == null) {
            return;
        }
        PlayerAdvancements pa = null;
        try {
            pa = player.getAdvancements();
            if (pa != null) {
                pa.stopListening();
            }
        } catch (RuntimeException ignored) {
        } finally {
            if (pa != null) {
                ISOLATED_BENCH_ADVANCEMENTS.remove(pa);
            }
        }

        UUID uuid = player.getUUID();
        PlayerList playerList = server != null ? server.getPlayerList() : null;
        if (playerList != null) {
            removeFromPlayerList(playerList, player, uuid);
        }

        if (pa instanceof AccessorPlayerAdvancements acc) {
            deleteQuietly(acc.dpturbo$getPlayerSavePath());
        }
        if (server != null && uuid != null) {
            String uuidStr = uuid.toString();
            try {
                deleteQuietly(server.getWorldPath(LevelResource.PLAYER_ADVANCEMENTS_DIR).resolve(uuidStr + ".json"));
            } catch (RuntimeException ignored) {
            }
            try {
                deleteQuietly(server.getWorldPath(LevelResource.PLAYER_STATS_DIR).resolve(uuidStr + ".json"));
            } catch (RuntimeException ignored) {
            }
            try {
                Path playerDataDir = server.getWorldPath(LevelResource.PLAYER_DATA_DIR);
                deleteQuietly(playerDataDir.resolve(uuidStr + ".dat"));
                deleteQuietly(playerDataDir.resolve(uuidStr + ".dat_old"));
            } catch (RuntimeException ignored) {
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static void removeFromPlayerList(PlayerList playerList, ServerPlayer player, @Nullable UUID uuid) {
        if (playerList instanceof AccessorPlayerList acc) {
            List<ServerPlayer> players = acc.dpturbo$getPlayers();
            if (players != null) players.removeIf(p -> p == player);
            if (uuid != null) {
                Map<UUID, ServerPlayer> byUuid = acc.dpturbo$getPlayersByUUID();
                if (byUuid != null) byUuid.remove(uuid);
                Map<UUID, PlayerAdvancements> advs = acc.dpturbo$getAdvancements();
                if (advs != null) advs.remove(uuid);
                Map<UUID, ?> stats = acc.dpturbo$getStats();
                if (stats != null) stats.remove(uuid);
            }
            return;
        }
        // Reflection fallback for non-Mixin unit test environments
        try {
            Field fPlayers = PlayerList.class.getDeclaredField("players");
            fPlayers.setAccessible(true);
            List<ServerPlayer> players = (List<ServerPlayer>) fPlayers.get(playerList);
            if (players != null) players.removeIf(p -> p == player);
        } catch (ReflectiveOperationException ignored) {
        }
        if (uuid != null) {
            removeUuidFromField(playerList, "playersByUUID", uuid);
            removeUuidFromField(playerList, "advancements", uuid);
            removeUuidFromField(playerList, "stats", uuid);
        }
    }

    private static void removeUuidFromField(PlayerList playerList, String fieldName, UUID uuid) {
        try {
            Field f = PlayerList.class.getDeclaredField(fieldName);
            f.setAccessible(true);
            Object val = f.get(playerList);
            if (val instanceof Map<?, ?> map) {
                map.remove(uuid);
            }
        } catch (ReflectiveOperationException ignored) {
        }
    }

    private static void deleteQuietly(@Nullable Path path) {
        if (path == null) return;
        try {
            Files.deleteIfExists(path);
        } catch (Exception ignored) {
        }
    }

    private static Set<String> snapshotGrantedCriteria(PlayerAdvancements pa) {
        Set<String> out = new TreeSet<>();
        if (pa instanceof AccessorPlayerAdvancements acc) {
            for (Map.Entry<AdvancementHolder, AdvancementProgress> e : acc.dpturbo$getProgress().entrySet()) {
                net.minecraft.resources.Identifier advId = e.getKey().id();
                AdvancementProgress prog = e.getValue();
                for (String crit : prog.getCompletedCriteria()) {
                    out.add(advId + "#" + crit);
                }
                if (prog.isDone()) {
                    out.add(advId + "#<DONE>");
                }
            }
        }
        return out;
    }

    private static int countTriggerListeners(
            net.minecraft.advancements.criterion.SimpleCriterionTrigger<?> trigger,
            ServerPlayer player
    ) {
        if (trigger instanceof com.mcfjit.turbo.advancement.IndexedCriterionTrigger<?> indexed) {
            return indexed.dpturbo$listenerCount(player.getAdvancements());
        }
        return -1;
    }

    private static String formatCoverageSummary() {
        StringBuilder sb = new StringBuilder("COVERAGE:\n");
        for (IndexCoverageSnapshot s : AdvancementIndexRegistry.coverageSnapshots()) {
            if (s.totalListeners() == 0) continue;
            sb.append(String.format(
                    "  %-28s total=%d indexed=%d parked=%d gated=%d wildcard=%d pendingTags=%d (coverage=%.2f%%)\n",
                    s.triggerName(),
                    s.totalListeners(),
                    s.indexedListeners(),
                    s.parkedListeners(),
                    s.gatedListeners(),
                    s.wildcardListeners(),
                    s.pendingTagListeners(),
                    s.indexedRatioPercent()
            ));
        }
        return sb.toString();
    }

    private static List<ItemStack> buildParityItems(MinecraftServer server) {
        List<ItemStack> list = new ArrayList<>();
        Item[] basic = {
                Items.COBBLESTONE, Items.OAK_LOG, Items.OAK_PLANKS, Items.CRAFTING_TABLE,
                Items.STONE_PICKAXE, Items.IRON_INGOT, Items.GOLD_INGOT, Items.DIAMOND,
                Items.EMERALD, Items.NETHERITE_INGOT, Items.WHEAT, Items.BREAD,
                Items.COOKED_COD, Items.COOKED_SALMON, Items.APPLE, Items.GOLDEN_APPLE,
                Items.TORCH, Items.COAL, Items.REDSTONE, Items.LAPIS_LAZULI,
                Items.OBSIDIAN, Items.FLINT_AND_STEEL, Items.SHIELD, Items.BOW,
                Items.ARROW, Items.WATER_BUCKET, Items.ENDER_PEARL, Items.BLAZE_ROD,
                Items.CARROT_ON_A_STICK, Items.COMPASS, Items.CLOCK, Items.SPYGLASS
        };
        for (Item item : basic) {
            list.add(new ItemStack(item));
        }
        list.add(ItemStack.EMPTY);

        ItemStack enchSword = new ItemStack(Items.DIAMOND_SWORD);
        //? if >=1.21.2 {
        Registry<Enchantment> enchReg = server.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        enchReg.get(Enchantments.SHARPNESS).ifPresent(h -> enchSword.enchant(h, 5));
        //? } else if >=1.20.5 {
        //Registry<Enchantment> enchReg = server.registryAccess().registryOrThrow(Registries.ENCHANTMENT);
        //enchReg.getHolder(Enchantments.SHARPNESS).ifPresent(h -> enchSword.enchant(h, 5));
        //? } else {
        //enchSword.enchant(Enchantments.SHARPNESS, 5);
        //? }
        list.add(enchSword);

        ItemStack enchBook = new ItemStack(Items.ENCHANTED_BOOK);
        //? if >=1.21.2 {
        enchReg.get(Enchantments.MENDING).ifPresent(h -> {
            ItemEnchantments.Mutable mut = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            mut.set(h, 1);
            enchBook.set(DataComponents.STORED_ENCHANTMENTS, mut.toImmutable());
        });
        //? } else if >=1.20.5 {
        //enchReg.getHolder(Enchantments.MENDING).ifPresent(h -> {
        //    ItemEnchantments.Mutable mut = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
        //    mut.set(h, 1);
        //    enchBook.set(DataComponents.STORED_ENCHANTMENTS, mut.toImmutable());
        //});
        //? } else {
        //EnchantedBookItem.addEnchantment(enchBook, new EnchantmentInstance(Enchantments.MENDING, 1));
        //? }
        list.add(enchBook);

        ItemStack trimmed = new ItemStack(Items.IRON_CHESTPLATE);
        //? if >=1.21.2 {
        Registry<TrimMaterial> matReg = server.registryAccess().lookupOrThrow(Registries.TRIM_MATERIAL);
        Registry<TrimPattern> patReg = server.registryAccess().lookupOrThrow(Registries.TRIM_PATTERN);
        Holder<TrimMaterial> mat = matReg.get(TrimMaterials.AMETHYST).orElse(null);
        Holder<TrimPattern> pat = patReg.get(TrimPatterns.SENTRY).orElse(null);
        //? } else {
        //Registry<TrimMaterial> matReg = server.registryAccess().registryOrThrow(Registries.TRIM_MATERIAL);
        //Registry<TrimPattern> patReg = server.registryAccess().registryOrThrow(Registries.TRIM_PATTERN);
        //Holder<TrimMaterial> mat = matReg.getHolder(TrimMaterials.AMETHYST).orElse(null);
        //Holder<TrimPattern> pat = patReg.getHolder(TrimPatterns.SENTRY).orElse(null);
        //? }
        if (mat != null && pat != null) {
            //? if >=1.20.5 {
            trimmed.set(DataComponents.TRIM, new ArmorTrim(mat, pat));
            //? } else {
            //ArmorTrim.setTrim(server.registryAccess(), trimmed, new ArmorTrim(mat, pat));
            //? }
        }
        list.add(trimmed);
        return list;
    }

    private static List<ItemStack> buildTimingItems() {
        Item[] items = {
                Items.DIRT, Items.GRASS_BLOCK, Items.STONE, Items.COBBLESTONE,
                Items.OAK_PLANKS, Items.STICK, Items.TORCH, Items.COAL,
                Items.IRON_INGOT, Items.GOLD_INGOT, Items.DIAMOND, Items.EMERALD,
                Items.BREAD, Items.COOKED_BEEF, Items.ARROW, Items.ROTTEN_FLESH,
                Items.BONE, Items.STRING, Items.GUNPOWDER, Items.WHEAT,
                Items.SAND, Items.GRAVEL, Items.CLAY_BALL, Items.REDSTONE
        };
        List<ItemStack> out = new ArrayList<>(items.length + 1);
        for (Item item : items) {
            out.add(new ItemStack(item));
        }
        out.add(ItemStack.EMPTY);
        return Collections.unmodifiableList(out);
    }

    //? if >=1.21.2 {
    private static List<ResourceKey<Recipe<?>>> buildRecipes() {
    //? } else {
    //private static List<net.minecraft.resources.Identifier> buildRecipes() {
    //? }
        String[] ids = {
                "minecraft:oak_planks", "minecraft:stick", "minecraft:crafting_table",
                "minecraft:torch", "minecraft:furnace", "minecraft:chest",
                "minecraft:wooden_pickaxe", "minecraft:stone_pickaxe", "minecraft:iron_pickaxe",
                "minecraft:diamond_pickaxe", "minecraft:bread", "minecraft:cake",
                "minecraft:compass", "minecraft:clock", "minecraft:shield",
                "minecraft:bow", "minecraft:arrow", "minecraft:piston",
                "minecraft:hopper", "minecraft:observer", "minecraft:dispenser",
                "minecraft:redstone_torch", "minecraft:repeater", "minecraft:comparator"
        };
        //? if >=1.21.2 {
        List<ResourceKey<Recipe<?>>> out = new ArrayList<>(ids.length);
        for (String id : ids) {
            out.add(ResourceKey.create(Registries.RECIPE, net.minecraft.resources.Identifier.parse(id)));
        }
        //? } else if >=1.21 {
        //List<net.minecraft.resources.Identifier> out = new ArrayList<>(ids.length);
        //for (String id : ids) {
        //    out.add(net.minecraft.resources.Identifier.parse(id));
        //}
        //? } else {
        //List<net.minecraft.resources.Identifier> out = new ArrayList<>(ids.length);
        //for (String id : ids) {
        //    out.add(new net.minecraft.resources.Identifier(id));
        //}
        //? }
        return Collections.unmodifiableList(out);
    }
}
