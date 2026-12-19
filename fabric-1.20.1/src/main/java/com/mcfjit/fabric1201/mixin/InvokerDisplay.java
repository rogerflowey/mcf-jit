package com.mcfjit.fabric1201.mixin;

import com.mojang.math.Transformation;
import net.minecraft.util.Brightness;
import net.minecraft.world.entity.Display;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

@Mixin(Display.class)
public interface InvokerDisplay {
    @Invoker("setTransformation")
    void mcfjit$setTransformation(Transformation transformation);

    @Invoker("setInterpolationDuration")
    void mcfjit$setInterpolationDuration(int duration);

    @Invoker("getInterpolationDuration")
    int mcfjit$getInterpolationDuration();

    @Invoker("setInterpolationDelay")
    void mcfjit$setInterpolationDelay(int delay);

    @Invoker("getInterpolationDelay")
    int mcfjit$getInterpolationDelay();

    @Invoker("setViewRange")
    void mcfjit$setViewRange(float range);

    @Invoker("getViewRange")
    float mcfjit$getViewRange();

    @Invoker("setBrightnessOverride")
    void mcfjit$setBrightnessOverride(@Nullable Brightness brightness);

    @Invoker("getBrightnessOverride")
    @Nullable Brightness mcfjit$getBrightnessOverride();
}
