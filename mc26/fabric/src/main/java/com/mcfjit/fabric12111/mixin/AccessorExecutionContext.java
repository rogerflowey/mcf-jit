package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.execution.CommandQueueEntry;
import net.minecraft.commands.execution.ExecutionContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.Deque;
import java.util.List;

/**
 * Zero-overhead access to Vanilla {@link ExecutionContext} internals so JIT execution
 * shares the exact same {@code commandQuota}, queue watermark, and frame depth without
 * allocating a fresh {@link ExecutionContext} per delegated command (ADR-2 &amp; ADR-3).
 */
@Mixin(ExecutionContext.class)
public interface AccessorExecutionContext {

    @Accessor("commandQuota")
    int mcfjit$getCommandQuota();

    @Accessor("commandQuota")
    void mcfjit$setCommandQuota(int quota);

    @Accessor("commandQueue")
    Deque<CommandQueueEntry<?>> mcfjit$getCommandQueue();

    @Accessor("newTopCommands")
    List<CommandQueueEntry<?>> mcfjit$getNewTopCommands();

    @Accessor("currentFrameDepth")
    int mcfjit$getCurrentFrameDepth();

    @Accessor("currentFrameDepth")
    void mcfjit$setCurrentFrameDepth(int depth);

    @Accessor("queueOverflow")
    boolean mcfjit$isQueueOverflow();

    @Invoker("pushNewCommands")
    void mcfjit$pushNewCommands();
}
