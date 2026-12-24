package com.mcfjit.fabric12111.mixin;

import it.unimi.dsi.fastutil.ints.IntList;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.functions.StringTemplate;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Zero-reparse access to {@code MacroFunction.MacroEntry}'s {@link StringTemplate},
 * parameter indices, and compilation context (ADR-1).
 */
@Mixin(targets = "net.minecraft.commands.functions.MacroFunction$MacroEntry")
public interface AccessorMacroEntry {

    @Accessor("template")
    StringTemplate mcfjit$getTemplate();

    @Accessor("parameters")
    IntList mcfjit$getParameters();

    //? if >=1.20.5 {
    @Accessor("compilationContext")
    ExecutionCommandSource<?> mcfjit$getCompilationContext();
    //? }
}
