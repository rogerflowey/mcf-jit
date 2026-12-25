package com.mcfjit.turbo.mixin;

import net.minecraft.world.entity.Mob;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
//? if >=1.21.2 {
import net.minecraft.resources.ResourceKey;
import net.minecraft.world.level.storage.loot.LootTable;
import java.util.Optional;
//? } else if >=1.20.5 {
//import net.minecraft.resources.ResourceKey;
//import net.minecraft.world.level.storage.loot.LootTable;
//? }

/**
 * Exposes {@link Mob#lootTable} for zero-save/load direct {@code DeathLootTable} reads and writes
 * (notably avoiding full-entity selective serialization on no-op {@code data modify} ticks).
 */
@Mixin(Mob.class)
public interface AccessorMob {

    //? if >=1.21.2 {
    @Accessor("lootTable")
    Optional<ResourceKey<LootTable>> dpturbo$getLootTable();

    @Accessor("lootTable")
    void dpturbo$setLootTable(Optional<ResourceKey<LootTable>> lootTable);
    //? } else if >=1.20.5 {
    //@Accessor("lootTable")
    //ResourceKey<LootTable> dpturbo$getLootTable();
    //
    //@Accessor("lootTable")
    //void dpturbo$setLootTable(ResourceKey<LootTable> lootTable);
    //? } else {
    //@Accessor("lootTable")
    //net.minecraft.resources.Identifier dpturbo$getLootTable();
    //
    //@Accessor("lootTable")
    //void dpturbo$setLootTable(net.minecraft.resources.Identifier lootTable);
    //? }
}
