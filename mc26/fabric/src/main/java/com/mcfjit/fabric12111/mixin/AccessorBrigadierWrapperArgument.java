//? if >=26.4 {
package com.mcfjit.fabric12111.mixin;

import com.mojang.brigadier.arguments.ArgumentType;
import net.minecraft.commands.arguments.BrigadierWrapperArgument;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the underlying Brigadier {@link ArgumentType} wrapped by MC 26.4+
 * {@link BrigadierWrapperArgument} ({@code IntegerArgument}, {@code DoubleArgument},
 * {@code FloatArgument}, {@code LongArgument}, {@code BooleanArgument}, {@code StringArgument})
 * so {@code TemplateCommandParser} &amp; {@code ArgSpanScanner} emit zero-reparse typed binders
 * and native IR macro lifting (ADR-1).
 */
@Mixin(BrigadierWrapperArgument.class)
public interface AccessorBrigadierWrapperArgument {

    @Accessor("original")
    ArgumentType<?> mcfjit$getOriginal();
}
//? }
