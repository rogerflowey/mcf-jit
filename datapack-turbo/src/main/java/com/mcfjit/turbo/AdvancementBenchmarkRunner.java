package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.IndexCoverageSnapshot;
import com.mcfjit.turbo.mixin.AccessorPlayerAdvancements;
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
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.Identifier;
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
import net.minecraft.world.item.enchantment.ItemEnchantments;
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
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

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

    private AdvancementBenchmarkRunner() {
    }

    public static String run(MinecraftServer server, int iterations) {
        int iters = Math.max(100, Math.min(iterations, 50_000));
        boolean prevAdvEnabled = TurboConfig.advancementIndexEnabled;

        ServerLevel overworld = server.overworld();
        List<ItemStack> parityItems = buildParityItems(server);
        //? if >=1.21.2 {
        List<ResourceKey<Recipe<?>>> parityRecipes = buildRecipes();
        //? } else {
        //List<Identifier> parityRecipes = buildRecipes();
        //? }
        List<ItemStack> timingItems = buildTimingItems();

        StringBuilder report = new StringBuilder();
        try {
            // =====================================================================
            // Phase 1: 100% Bit-Exact Granted Advancement / Criteria Parity Check
            // =====================================================================
            ServerPlayer vanillaPlayer = createBenchPlayer(server, overworld, "dp_parity_van");
            ServerPlayer indexedPlayer = createBenchPlayer(server, overworld, "dp_parity_idx");
            Set<String> vanillaGrants;
            Set<String> indexedGrants;
            String coverageSummary;
            try {
                // Capture coverage snapshot right after loading a fresh player's advancements!
                coverageSummary = formatCoverageSummary();

                TurboConfig.advancementIndexEnabled = false;
                runParityScenario(server, vanillaPlayer, parityItems, parityRecipes);
                vanillaGrants = snapshotGrantedCriteria(vanillaPlayer.getAdvancements());

                TurboConfig.advancementIndexEnabled = true;
                runParityScenario(server, indexedPlayer, parityItems, parityRecipes);
                indexedGrants = snapshotGrantedCriteria(indexedPlayer.getAdvancements());
            } finally {
                vanillaPlayer.getAdvancements().stopListening();
                indexedPlayer.getAdvancements().stopListening();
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
            ServerPlayer timingPlayer = createBenchPlayer(server, overworld, "dp_timing_ply");
            try {
                timingPlayer.setPos(0.5, 70.0, 0.5);
                // Put timing items into inventory and do a quick warmup pass so any immediate
                // one-shot grants settle BEFORE timed trials (ensuring identical active listener counts
                // across ALL Vanilla and Indexed trials!).
                for (int i = 0; i < Math.min(timingItems.size(), 27); i++) {
                    timingPlayer.getInventory().setItem(i, timingItems.get(i).copy());
                }
                TurboConfig.advancementIndexEnabled = true;
                runWarmup(timingPlayer, timingItems, parityRecipes, Math.min(200, iters));
                TurboConfig.advancementIndexEnabled = false;
                runWarmup(timingPlayer, timingItems, parityRecipes, Math.min(200, iters));

                int activeInv = countTriggerListeners(CriteriaTriggers.INVENTORY_CHANGED, timingPlayer);
                int activeLoc = countTriggerListeners(CriteriaTriggers.LOCATION, timingPlayer);
                int activeRec = countTriggerListeners(CriteriaTriggers.RECIPE_CRAFTED, timingPlayer);
                int activeTick = countTriggerListeners(CriteriaTriggers.TICK, timingPlayer);

                report.append(String.format(
                        "TIMING_SETUP: iterations=%d | trials=%d | active_listeners(inv=%d, loc=%d, rec=%d, tick=%d)\n",
                        iters, TRIALS, activeInv, activeLoc, activeRec, activeTick
                ));

                // 1. INVENTORY_CHANGED
                BenchResult invRes = benchTrigger(iters, () -> {
                    for (int i = 0; i < iters; i++) {
                        ItemStack st = timingItems.get(i % timingItems.size());
                        CriteriaTriggers.INVENTORY_CHANGED.trigger(timingPlayer, timingPlayer.getInventory(), st);
                    }
                });

                // 2. LOCATION
                BenchResult locRes = benchTrigger(iters, () -> {
                    for (int i = 0; i < iters; i++) {
                        CriteriaTriggers.LOCATION.trigger(timingPlayer);
                    }
                });

                // 3. RECIPE_CRAFTED
                BenchResult recRes = benchTrigger(iters, () -> {
                    List<ItemStack> emptyIng = List.of();
                    for (int i = 0; i < iters; i++) {
                        //? if >=1.21.2 {
                        ResourceKey<Recipe<?>> rk = parityRecipes.get(i % parityRecipes.size());
                        //? } else {
                        //Identifier rk = parityRecipes.get(i % parityRecipes.size());
                        //? }
                        CriteriaTriggers.RECIPE_CRAFTED.trigger(timingPlayer, rk, emptyIng);
                    }
                });

                // 4. TICK
                BenchResult tickRes = benchTrigger(iters, () -> {
                    for (int i = 0; i < iters; i++) {
                        CriteriaTriggers.TICK.trigger(timingPlayer);
                    }
                });

                int afterInv = countTriggerListeners(CriteriaTriggers.INVENTORY_CHANGED, timingPlayer);
                int afterLoc = countTriggerListeners(CriteriaTriggers.LOCATION, timingPlayer);
                int afterRec = countTriggerListeners(CriteriaTriggers.RECIPE_CRAFTED, timingPlayer);
                int afterTick = countTriggerListeners(CriteriaTriggers.TICK, timingPlayer);

                report.append(formatBenchLine("INVENTORY_CHANGED", invRes, activeInv, afterInv));
                report.append(formatBenchLine("LOCATION", locRes, activeLoc, afterLoc));
                report.append(formatBenchLine("RECIPE_CRAFTED", recRes, activeRec, afterRec));
                report.append(formatBenchLine("TICK", tickRes, activeTick, afterTick));
            } finally {
                timingPlayer.getAdvancements().stopListening();
            }
        } finally {
            TurboConfig.advancementIndexEnabled = prevAdvEnabled;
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

    private static BenchResult benchTrigger(int iterations, Runnable workload) {
        double[] van = new double[TRIALS];
        double[] idx = new double[TRIALS];

        // Extra JIT warmup for both paths
        TurboConfig.advancementIndexEnabled = false;
        workload.run();
        TurboConfig.advancementIndexEnabled = true;
        workload.run();

        // Interleave trials to cancel out GC / CPU frequency drift
        long totalSeen = 0;
        long candSeen = 0;
        long cacheHits = 0;

        for (int t = 0; t < TRIALS; t++) {
            TurboConfig.advancementIndexEnabled = false;
            long t0 = System.nanoTime();
            workload.run();
            long t1 = System.nanoTime();
            van[t] = (t1 - t0) / 1_000_000.0 * (1000.0 / iterations);

            TurboStats.reset();
            TurboConfig.advancementIndexEnabled = true;
            long t2 = System.nanoTime();
            workload.run();
            long t3 = System.nanoTime();
            idx[t] = (t3 - t2) / 1_000_000.0 * (1000.0 / iterations);

            if (t == TRIALS - 1) {
                totalSeen = TurboStats.advTotalListeners();
                candSeen = TurboStats.advCandidateListeners();
                cacheHits = TurboStats.advEvalCacheHits();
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
            //List<Identifier> recipes,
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
            //List<Identifier> recipes
            //? }
    ) {
        ServerLevel overworld = server.overworld();
        player.setPos(0.5, 70.0, 0.5);

        // 1. Inventory changes across plain, enchanted, stored-enchanted, trimmed, and empty stacks
        int slot = 0;
        for (ItemStack stack : items) {
            ItemStack copy = stack.copy();
            if (!copy.isEmpty()) {
                player.getInventory().setItem(slot % 36, copy);
                if (copy.get(DataComponents.TRIM) != null) {
                    player.setItemSlot(net.minecraft.world.entity.EquipmentSlot.CHEST, copy.copy());
                }
                slot++;
            }
            CriteriaTriggers.INVENTORY_CHANGED.trigger(player, player.getInventory(), copy);
        }

        // 2. Consume item & placed block / item used on block
        BlockPos pos = BlockPos.containing(0.5, 69.0, 0.5);
        for (ItemStack stack : items) {
            if (!stack.isEmpty()) {
                CriteriaTriggers.CONSUME_ITEM.trigger(player, stack.copy());
                CriteriaTriggers.PLACED_BLOCK.trigger(player, pos, stack.copy());
                CriteriaTriggers.ITEM_USED_ON_BLOCK.trigger(player, pos, stack.copy());
            }
        }

        // 3. Recipe crafted across diverse recipes
        //? if >=1.21.2 {
        for (ResourceKey<Recipe<?>> rk : recipes) {
            CriteriaTriggers.RECIPE_CRAFTED.trigger(player, rk, List.of(new ItemStack(Items.OAK_PLANKS)));
        }
        //? } else {
        //for (Identifier rk : recipes) {
        //    CriteriaTriggers.RECIPE_CRAFTED.trigger(player, rk, List.of(new ItemStack(Items.OAK_PLANKS)));
        //}
        //? }

        // 4. Location across multiple coordinates / Y heights (tests biome, structure, Y bounds, AND
        //    meta-advancement wakeup after Phase 1-3 granted prerequisite advancements!)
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

        // Test Nether dimension location if available
        ServerLevel nether = server.getLevel(Level.NETHER);
        if (nether != null) {
            player.setPos(0.5, 70.0, 0.5);
            CriteriaTriggers.LOCATION.trigger(player);
        }

        // 5. Tick triggers (exercises ConditionReference & ValueCheck gate groups + biome sub-buckets)
        for (int i = 0; i < 10; i++) {
            CriteriaTriggers.TICK.trigger(player);
        }

        // 6. Entity kill & hurt triggers
        Zombie zombie = new Zombie(EntityType.ZOMBIE, overworld);
        zombie.setPos(0.5, 70.0, 0.5);
        CriteriaTriggers.PLAYER_KILLED_ENTITY.trigger(player, zombie, overworld.damageSources().playerAttack(player));
        CriteriaTriggers.PLAYER_HURT_ENTITY.trigger(player, zombie, overworld.damageSources().playerAttack(player), 6.0f, 6.0f, false);
        CriteriaTriggers.PLAYER_INTERACTED_WITH_ENTITY.trigger(player, new ItemStack(Items.APPLE), zombie);

        // 7. Re-run LOCATION once more to verify newly-unlocked prerequisite advancements woke up Tier-1 parked listeners!
        player.setPos(0.5, 70.0, 0.5);
        CriteriaTriggers.LOCATION.trigger(player);
    }

    private static ServerPlayer createBenchPlayer(MinecraftServer server, ServerLevel level, String name) {
        GameProfile profile = new GameProfile(UUID.randomUUID(), name);
        ServerPlayer player = new ServerPlayer(server, level, profile, ClientInformation.createDefault());
        Connection conn = new Connection(PacketFlow.SERVERBOUND);
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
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
        return player;
    }

    private static Set<String> snapshotGrantedCriteria(PlayerAdvancements pa) {
        Set<String> out = new TreeSet<>();
        if (pa instanceof AccessorPlayerAdvancements acc) {
            for (Map.Entry<AdvancementHolder, AdvancementProgress> e : acc.dpturbo$getProgress().entrySet()) {
                Identifier advId = e.getKey().id();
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
            Set<?> set = indexed.dpturbo$getPlayersMap().get(player.getAdvancements());
            return set == null ? 0 : set.size();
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

        // Enchanted item (tests REQUIRES_ENCHANTMENTS component gate)
        ItemStack enchSword = new ItemStack(Items.DIAMOND_SWORD);
        //? if >=1.21.2 {
        Registry<Enchantment> enchReg = server.registryAccess().lookupOrThrow(Registries.ENCHANTMENT);
        enchReg.get(Enchantments.SHARPNESS).ifPresent(h -> enchSword.enchant(h, 5));
        //? } else {
        //Registry<Enchantment> enchReg = server.registryAccess().registryOrThrow(Registries.ENCHANTMENT);
        //enchReg.getHolder(Enchantments.SHARPNESS).ifPresent(h -> enchSword.enchant(h, 5));
        //? }
        list.add(enchSword);

        // Enchanted book with stored enchantment (tests REQUIRES_STORED_ENCHANTMENTS gate)
        ItemStack enchBook = new ItemStack(Items.ENCHANTED_BOOK);
        //? if >=1.21.2 {
        enchReg.get(Enchantments.MENDING).ifPresent(h -> {
        //? } else {
        //enchReg.getHolder(Enchantments.MENDING).ifPresent(h -> {
        //? }
            ItemEnchantments.Mutable mut = new ItemEnchantments.Mutable(ItemEnchantments.EMPTY);
            mut.set(h, 1);
            enchBook.set(DataComponents.STORED_ENCHANTMENTS, mut.toImmutable());
        });
        list.add(enchBook);

        // Trimmed armor (tests REQUIRES_TRIM gate)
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
            trimmed.set(DataComponents.TRIM, new ArmorTrim(mat, pat));
        }
        list.add(trimmed);
        return list;
    }

    private static List<ItemStack> buildTimingItems() {
        // Diverse mix of common gameplay items (plus empty stack) for steady-state benchmarking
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
    //private static List<Identifier> buildRecipes() {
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
            out.add(ResourceKey.create(Registries.RECIPE, Identifier.parse(id)));
        }
        //? } else {
        //List<Identifier> out = new ArrayList<>(ids.length);
        //for (String id : ids) {
        //    out.add(Identifier.parse(id));
        //}
        //? }
        return Collections.unmodifiableList(out);
    }
}
