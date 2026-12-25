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

    @Invoker("getPosRotInterpolationDuration")
    int mcfjit$getPosRotInterpolationDuration();

    @Invoker("setPosRotInterpolationDuration")
    void mcfjit$setPosRotInterpolationDuration(int duration);

    @Invoker("getShadowRadius")
    float mcfjit$getShadowRadius();

    @Invoker("setShadowRadius")
    void mcfjit$setShadowRadius(float radius);

    @Invoker("getShadowStrength")
    float mcfjit$getShadowStrength();

    @Invoker("setShadowStrength")
    void mcfjit$setShadowStrength(float strength);

    @Invoker("getWidth")
    float mcfjit$getWidth();

    @Invoker("setWidth")
    void mcfjit$setWidth(float width);

    @Invoker("getHeight")
    float mcfjit$getHeight();

    @Invoker("setHeight")
    void mcfjit$setHeight(float height);

    @Invoker("getGlowColorOverride")
    int mcfjit$getGlowColorOverride();

    @Invoker("setGlowColorOverride")
    void mcfjit$setGlowColorOverride(int color);

    @Invoker("getBillboardConstraints")
    Display.BillboardConstraints mcfjit$getBillboardConstraints();

    @Invoker("setBillboardConstraints")
    void mcfjit$setBillboardConstraints(Display.BillboardConstraints constraints);
}
