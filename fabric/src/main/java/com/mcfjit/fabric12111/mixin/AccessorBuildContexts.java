package com.mcfjit.fabric12111.mixin;

import com.mojang.brigadier.context.ContextChain;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.execution.tasks.BuildContexts;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Zero-reparse access to the pre-parsed {@link ContextChain} and raw command input held by
 * Vanilla {@link BuildContexts} entries inside {@code PlainTextFunction} and {@code MacroFunction} (ADR-1 &amp; ADR-2).
 */
@Mixin(BuildContexts.class)
public interface AccessorBuildContexts<T extends ExecutionCommandSource<T>> {

    @Accessor("commandInput")
    String mcfjit$getCommandInput();

    @Accessor("command")
    ContextChain<T> mcfjit$getCommand();
}
