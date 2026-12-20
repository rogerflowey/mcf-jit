package com.mcfjit.fabric12111.mixin;

import net.minecraft.commands.arguments.ScoreHolderArgument;
import net.minecraft.commands.arguments.selector.EntitySelector;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

/**
 * Exposes the parsed {@link EntitySelector} inside {@link ScoreHolderArgument.SelectorResult}
 * for zero-reparse {@code Mc26ArgUnpacker} lifting (ADR-1).
 */
@Mixin(ScoreHolderArgument.SelectorResult.class)
public interface AccessorScoreHolderSelectorResult {

    @Accessor("selector")
    EntitySelector mcfjit$getSelector();
}
