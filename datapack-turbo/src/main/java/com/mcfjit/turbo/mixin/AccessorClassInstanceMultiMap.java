package com.mcfjit.turbo.mixin;

import net.minecraft.util.ClassInstanceMultiMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Exposes {@link ClassInstanceMultiMap#allInstances} for zero-allocation indexed entity iteration
 * without {@code Collections$UnmodifiableCollection} iterator wrapping.
 */
@Mixin(ClassInstanceMultiMap.class)
public interface AccessorClassInstanceMultiMap<T> {

    @Accessor("allInstances")
    List<T> dpturbo$getAllInstances();
}
