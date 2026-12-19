package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.execution.UnboundEntryAction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Zero-reparse access to {@code MacroFunction.PlainTextEntry#compiledAction} (ADR-1 &amp; ADR-2).
 */
@Mixin(targets = "net.minecraft.commands.functions.MacroFunction$PlainTextEntry")
public interface AccessorMacroPlainTextEntry {

    @Accessor("compiledAction")
    UnboundEntryAction<?> mcfjit$getCompiledAction();
}
