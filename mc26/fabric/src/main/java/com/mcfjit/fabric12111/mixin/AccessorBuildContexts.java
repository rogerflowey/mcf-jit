package com.mcfjit.fabric12111.mixin;

import com.mojang.brigadier.context.ContextChain;
import net.minecraft.commands.execution.tasks.BuildContexts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes Vanilla's already-parsed {@link ContextChain} and raw command input stored inside
 * {@link BuildContexts} / {@link BuildContexts.Unbound} for zero-reparse {@code PlainTextFunction}
 * lifting (ADR-1 &amp; ADR-2).
 */
@Mixin(BuildContexts.class)
public interface AccessorBuildContexts {

    @Accessor("commandInput")
    String mcfjit$getCommandInput();

    @Accessor("command")
    ContextChain<?> mcfjit$getCommand();
}
