package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.coordinates.LocalCoordinates;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link LocalCoordinates} axis fields via Fabric-remapped accessors across MC 1.21.1–1.21.11.
 */
@Mixin(LocalCoordinates.class)
public interface AccessorLocalCoordinates {

    @Accessor("left")
    double mcfjit$getLeft();

    @Accessor("up")
    double mcfjit$getUp();

    @Accessor("forwards")
    double mcfjit$getForwards();
}
