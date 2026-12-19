package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.execution.ExecutionContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Provides zero-overhead access to Vanilla {@link ExecutionContext#commandQuota} so JIT execution
 * and Vanilla command frames share the exact same {@code max_command_sequence_length} budget.
 */
@Mixin(ExecutionContext.class)
public interface AccessorExecutionContext {

    @Accessor("commandQuota")
    int mcfjit$getCommandQuota();

    @Accessor("commandQuota")
    void mcfjit$setCommandQuota(int quota);
}
