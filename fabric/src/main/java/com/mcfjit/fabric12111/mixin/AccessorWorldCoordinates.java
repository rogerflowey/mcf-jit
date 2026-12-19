package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import net.minecraft.commands.arguments.coordinates.WorldCoordinates;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link WorldCoordinates} axis fields via Fabric-remapped accessors across MC 1.21.1–1.21.11.
 */
@Mixin(WorldCoordinates.class)
public interface AccessorWorldCoordinates {

    @Accessor("x")
    WorldCoordinate mcfjit$getX();

    @Accessor("y")
    WorldCoordinate mcfjit$getY();

    @Accessor("z")
    WorldCoordinate mcfjit$getZ();
}
