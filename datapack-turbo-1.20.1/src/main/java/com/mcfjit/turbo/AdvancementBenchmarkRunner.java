package com.mcfjit.turbo;

import com.mcfjit.turbo.advancement.AdvancementIndexRegistry;
import com.mcfjit.turbo.advancement.IndexCoverageSnapshot;
import com.mojang.authlib.GameProfile;
import net.minecraft.advancements.Advancement;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.advancements.CriteriaTriggers;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.ServerGamePacketListenerImpl;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.monster.Zombie;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Recipe;

import java.util.*;

/**
 * In-server headless benchmark and bit-exact parity verifier for MC 1.20.1 Advancement Trigger
 * Inverted Indices ({@code /dpturbo bench_adv [iterations]}).
 * <p>
 * Creates a fresh synthetic {@link ServerPlayer} with all loaded Vanilla + datapack advancements
 * active, runs both Vanilla ({@code advIndex=false}) and Turbo ({@code advIndex=true}) across
 * {@code INVENTORY_CHANGED}, {@code RECIPE_UNLOCKED}, {@code RECIPE_CRAFTED}, {@code LOCATION},
 * {@code TICK}, {@code PLAYER_KILLED_ENTITY}, {@code ITEM_USED_ON_BLOCK}, and {@code CONSUME_ITEM},
 * verifies {@code missing == 0 && extra == 0} on every granted advancement, and prints speedup tables.
 */
public final class AdvancementBenchmarkRunner {

    private AdvancementBenchmarkRunner() {}

    public static int run(CommandSourceStack src, int iterations) {
        MinecraftServer server = src.getServer();
        ServerLevel level = server.overworld();
        boolean prevMaster = TurboConfig.isMasterEnabled();
        boolean prevAdv = TurboConfig.isAdvancementIndexFlag();

        try {
            // 1. Parity verification with two fresh isolated ServerPlayers (Vanilla vs Turbo)
            ServerPlayer vanillaPlayer = createBenchPlayer(server, level, "DpTurboVanilla");
            ServerPlayer turboPlayer = createBenchPlayer(server, level, "DpTurboIndexed");

            ItemStack[] testItems = new ItemStack[]{
                    new ItemStack(Items.COBBLESTONE, 16),
                    new ItemStack(Items.DIAMOND, 4),
                    new ItemStack(Items.IRON_INGOT, 8),
                    new ItemStack(Items.OAK_LOG, 16),
                    new ItemStack(Items.GOLDEN_APPLE, 1),
                    new ItemStack(Items.BLAZE_ROD, 2)
            };
            List<Recipe<?>> recipes = new ArrayList<>(server.getRecipeManager().getRecipes());
            Recipe<?> sampleRecipe = recipes.isEmpty() ? null : recipes.get(0);
            ResourceLocation sampleRecipeId = sampleRecipe != null
                    ? sampleRecipe.getId()
                    : new ResourceLocation("minecraft", "crafting_table");
            BlockPos testPos = new BlockPos(0, 64, 0);
            Zombie testZombie = new Zombie(EntityType.ZOMBIE, level);

            // Run Vanilla parity pass
            TurboConfig.setMasterEnabled(true);
            TurboConfig.setAdvancementIndexEnabled(false);
            fireParitySequence(vanillaPlayer, testItems, sampleRecipe, sampleRecipeId, testPos, testZombie);
            Set<ResourceLocation> vanillaGranted = collectGranted(server, vanillaPlayer.getAdvancements());

            // Run Turbo parity pass
            TurboConfig.setAdvancementIndexEnabled(true);
            fireParitySequence(turboPlayer, testItems, sampleRecipe, sampleRecipeId, testPos, testZombie);
            Set<ResourceLocation> turboGranted = collectGranted(server, turboPlayer.getAdvancements());

            int missing = 0;
            for (ResourceLocation id : vanillaGranted) {
                if (!turboGranted.contains(id)) missing++;
            }
            int extra = 0;
            for (ResourceLocation id : turboGranted) {
                if (!vanillaGranted.contains(id)) extra++;
            }

            vanillaPlayer.getAdvancements().stopListening();
            turboPlayer.getAdvancements().stopListening();

            // 2. Throughput benchmark (fresh player with all listeners registered)
            ServerPlayer benchPlayer = createBenchPlayer(server, level, "DpTurboBench");
            List<Item> nonMatchingItems = List.of(
                    Items.DIRT, Items.SAND, Items.GRAVEL, Items.WHITE_WOOL, Items.STICK, Items.PAPER);
            List<ItemStack> benchStacks = new ArrayList<>(nonMatchingItems.size());
            for (Item it : nonMatchingItems) benchStacks.add(new ItemStack(it, 1));
            benchPlayer.getInventory().setItem(0, benchStacks.get(0).copy());

            int warmup = Math.min(300, iterations / 4);
            // Warmup both modes
            TurboConfig.setAdvancementIndexEnabled(false);
            runTriggerLoop(benchPlayer, benchStacks, sampleRecipe, sampleRecipeId, testPos, testZombie, warmup);
            TurboConfig.setAdvancementIndexEnabled(true);
            runTriggerLoop(benchPlayer, benchStacks, sampleRecipe, sampleRecipeId, testPos, testZombie, warmup);

            // Measure Vanilla
            TurboConfig.setAdvancementIndexEnabled(false);
            long t0 = System.nanoTime();
            runTriggerLoop(benchPlayer, benchStacks, sampleRecipe, sampleRecipeId, testPos, testZombie, iterations);
            long vanillaNanos = System.nanoTime() - t0;

            // Measure Turbo
            TurboStats.reset();
            TurboConfig.setAdvancementIndexEnabled(true);
            long t1 = System.nanoTime();
            runTriggerLoop(benchPlayer, benchStacks, sampleRecipe, sampleRecipeId, testPos, testZombie, iterations);
            long turboNanos = System.nanoTime() - t1;

            int activeAdvListeners = 0;
            int indexedAdvListeners = 0;
            for (IndexCoverageSnapshot snap : AdvancementIndexRegistry.snapshots()) {
                activeAdvListeners += snap.totalListeners();
                indexedAdvListeners += snap.indexedListeners();
            }

            benchPlayer.getAdvancements().stopListening();

            double vanillaMs = vanillaNanos / 1_000_000.0;
            double turboMs = turboNanos / 1_000_000.0;
            double speedup = turboNanos > 0 ? ((double) vanillaNanos / turboNanos) : 0.0;
            long totL = TurboStats.advListenersTotal();
            long evalL = TurboStats.advListenersEvaluated();
            double skipPct = totL > 0 ? (100.0 * (totL - evalL) / totL) : 0.0;

            String report = String.format(
                    "AdvBench 1.20.1 (%d iters, %d listeners, %d indexed) | Parity: vanilla=%d turbo=%d missing=%d extra=%d | Vanilla=%.2fms Turbo=%.2fms Speedup=%.2fx | skip=%.1f%% (eval=%d/%d)",
                    iterations, activeAdvListeners, indexedAdvListeners,
                    vanillaGranted.size(), turboGranted.size(), missing, extra,
                    vanillaMs, turboMs, speedup, skipPct, evalL, totL);
            src.sendSuccess(() -> Component.literal(report), false);
            return (missing == 0 && extra == 0) ? 1 : 0;
        } finally {
            TurboConfig.setMasterEnabled(prevMaster);
            TurboConfig.setAdvancementIndexEnabled(prevAdv);
        }
    }

    private static ServerPlayer createBenchPlayer(MinecraftServer server, ServerLevel level, String name) {
        GameProfile profile = new GameProfile(UUID.randomUUID(), name);
        ServerPlayer player = new ServerPlayer(server, level, profile);
        player.connection = new ServerGamePacketListenerImpl(server, new Connection(PacketFlow.SERVERBOUND), player);
        player.setPos(0.5, 64.0, 0.5);
        return player;
    }

    private static void fireParitySequence(
            ServerPlayer player,
            ItemStack[] items,
            Recipe<?> sampleRecipe,
            ResourceLocation sampleRecipeId,
            BlockPos pos,
            Zombie zombie
    ) {
        for (int i = 0; i < items.length; i++) {
            ItemStack copy = items[i].copy();
            player.getInventory().setItem(i, copy);
            CriteriaTriggers.INVENTORY_CHANGED.trigger(player, player.getInventory(), copy);
        }
        if (sampleRecipe != null) {
            CriteriaTriggers.RECIPE_UNLOCKED.trigger(player, sampleRecipe);
        }
        CriteriaTriggers.RECIPE_CRAFTED.trigger(player, sampleRecipeId, List.of(new ItemStack(Items.OAK_PLANKS, 4)));
        CriteriaTriggers.LOCATION.trigger(player);
        CriteriaTriggers.TICK.trigger(player);
        CriteriaTriggers.PLAYER_KILLED_ENTITY.trigger(player, zombie, player.damageSources().playerAttack(player));
        CriteriaTriggers.ITEM_USED_ON_BLOCK.trigger(player, pos, new ItemStack(Items.FLINT_AND_STEEL));
        CriteriaTriggers.CONSUME_ITEM.trigger(player, new ItemStack(Items.GOLDEN_APPLE));
    }

    private static void runTriggerLoop(
            ServerPlayer player,
            List<ItemStack> stacks,
            Recipe<?> sampleRecipe,
            ResourceLocation sampleRecipeId,
            BlockPos pos,
            Zombie zombie,
            int iterations
    ) {
        int n = stacks.size();
        for (int i = 0; i < iterations; i++) {
            ItemStack st = stacks.get(i % n);
            CriteriaTriggers.INVENTORY_CHANGED.trigger(player, player.getInventory(), st);
            if (sampleRecipe != null) {
                CriteriaTriggers.RECIPE_UNLOCKED.trigger(player, sampleRecipe);
            }
            CriteriaTriggers.RECIPE_CRAFTED.trigger(player, sampleRecipeId, Collections.emptyList());
            CriteriaTriggers.LOCATION.trigger(player);
            CriteriaTriggers.TICK.trigger(player);
            CriteriaTriggers.PLAYER_KILLED_ENTITY.trigger(player, zombie, player.damageSources().generic());
            CriteriaTriggers.ITEM_USED_ON_BLOCK.trigger(player, pos, st);
            CriteriaTriggers.CONSUME_ITEM.trigger(player, st);
        }
    }

    private static Set<ResourceLocation> collectGranted(MinecraftServer server, PlayerAdvancements pa) {
        Set<ResourceLocation> granted = new LinkedHashSet<>();
        for (Advancement adv : server.getAdvancements().getAllAdvancements()) {
            AdvancementProgress prog = pa.getOrStartProgress(adv);
            if (prog.isDone()) {
                granted.add(adv.getId());
            }
        }
        return granted;
    }
}
