package com.mcfjit.fabric12111.mixin;

import com.mojang.math.Transformation;
import net.minecraft.network.syncher.SynchedEntityData;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

/**
 * Direct zero-overhead invokers for {@link Display}'s private transformation and render setters/getters,
 * avoiding reliance on transitive Fabric API access wideners across MC 1.21.1 / 1.21.4 / 1.21.11.
 */
@Mixin(Display.class)
public interface InvokerDisplay {

    @Invoker("createTransformation")
    static Transformation mcfjit$createTransformation(SynchedEntityData entityData) {
        throw new AssertionError();
    }

    @Invoker("setTransformation")
    void mcfjit$setTransformation(Transformation transformation);

    @Invoker("setTransformationInterpolationDuration")
    void mcfjit$setTransformationInterpolationDuration(int duration);

    @Invoker("getTransformationInterpolationDuration")
    int mcfjit$getTransformationInterpolationDuration();

    @Invoker("setTransformationInterpolationDelay")
    void mcfjit$setTransformationInterpolationDelay(int delay);

    @Invoker("getTransformationInterpolationDelay")
    int mcfjit$getTransformationInterpolationDelay();

    @Invoker("setViewRange")
    void mcfjit$setViewRange(float viewRange);

    @Invoker("getViewRange")
    float mcfjit$getViewRange();

    @Invoker("setBrightnessOverride")
    void mcfjit$setBrightnessOverride(@Nullable Brightness brightness);

    @Invoker("getBrightnessOverride")
    @Nullable
    Brightness mcfjit$getBrightnessOverride();
}
