package com.mcfjit.fabric12111.mixin;

import net.minecraft.util.context.ContextKey;
import net.minecraft.util.context.ContextMap;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Map;

/**
 * Direct zero-overhead invoker for {@link ContextMap}'s private/package-private backing-map
 * constructor ({@code ContextMap(Map<ContextKey<?>, Object>)}), allowing
 * {@code ReusableCommandLootContext} to supply a reusable 2-slot mutable backing map with zero
 * defensive map copy across MC 26.1.2 / 26.3 / 26.4.1 (Stage 3C.1).
 */
@Mixin(ContextMap.class)
public interface InvokerContextMap {

    @Invoker("<init>")
    static ContextMap mcfjit$create(Map<ContextKey<?>, Object> params) {
        throw new AssertionError();
    }
}
