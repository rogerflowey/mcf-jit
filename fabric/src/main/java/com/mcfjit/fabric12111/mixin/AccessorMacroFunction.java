package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.functions.MacroFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Zero-allocation access to {@link MacroFunction#parameters} and {@link MacroFunction#entries}
 * for fast parameter pre-checks and direct Brigadier/template lifting without re-parsing (ADR-1).
 */
@Mixin(MacroFunction.class)
public interface AccessorMacroFunction {

    @Accessor("parameters")
    List<String> mcfjit$getParameters();

    @Accessor("entries")
    List<?> mcfjit$getEntries();
}
