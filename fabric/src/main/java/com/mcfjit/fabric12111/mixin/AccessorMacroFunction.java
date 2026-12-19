package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.functions.MacroFunction;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

import java.util.List;

/**
 * Zero-allocation access to {@link MacroFunction#parameters} so the JIT runtime can pre-check
 * required macro parameter presence in O(numParams) nanoseconds without invoking
 * {@code MacroFunction.instantiate} and paying {@code FunctionInstantiationException.fillInStackTrace()}.
 */
@Mixin(MacroFunction.class)
public interface AccessorMacroFunction {
    @Accessor("parameters")
    List<String> mcfjit$getParameters();
}
