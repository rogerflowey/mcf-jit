package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.coordinates.WorldCoordinate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes {@link WorldCoordinate#relative} and {@link WorldCoordinate#value} via Fabric-remapped
 * accessors across MC 1.21.1–1.21.11.
 */
@Mixin(WorldCoordinate.class)
public interface AccessorWorldCoordinate {

    @Accessor("relative")
    boolean mcfjit$isRelative();

    @Accessor("value")
    double mcfjit$getValue();
}
