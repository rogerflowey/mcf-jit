//? if >=26.4 {
package com.mcfjit.fabric12111.mixin;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandBox;
import net.minecraft.commands.ParseContext;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the live read-only Brigadier {@link CommandDispatcher} inside MC 26.4+ {@link CommandBox} /
 * {@link net.minecraft.commands.ParseBox} for the unified Packrat macro frontend (ADR-1).
 */
@Mixin(CommandBox.class)
public interface AccessorCommandBox {

    @Accessor("dispatcher")
    CommandDispatcher<ParseContext> mcfjit$getDispatcher();
}
//? }
