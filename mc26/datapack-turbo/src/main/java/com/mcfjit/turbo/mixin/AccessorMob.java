package com.mcfjit.turbo.mixin;

import net.minecraft.resources.ResourceKey;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.level.storage.loot.LootTable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.Optional;

/**
 * Exposes {@link Mob#lootTable} for zero-save/load direct {@code DeathLootTable} reads and writes
 * (notably avoiding full-entity selective serialization on no-op {@code data modify} ticks).
 */
@Mixin(Mob.class)
public interface AccessorMob {

    @Accessor("lootTable")
    Optional<ResourceKey<LootTable>> dpturbo$getLootTable();

    @Accessor("lootTable")
    void dpturbo$setLootTable(Optional<ResourceKey<LootTable>> lootTable);
}
