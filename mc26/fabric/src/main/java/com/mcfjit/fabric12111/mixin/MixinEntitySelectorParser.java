package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.RawSelectorAccess;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Captures the exact validated selector slice parsed by Vanilla {@link EntitySelectorParser#parse()}
 * onto the returned {@link EntitySelector} via {@link RawSelectorAccess} (ADR-1).
 */
@Mixin(EntitySelectorParser.class)
public abstract class MixinEntitySelectorParser {

    @Shadow
    @Final
    private StringReader reader;

    @Shadow
    private int startPosition;

    @Inject(method = "parse", at = @At("RETURN"))
    private void mcfjit$captureRawSelector(CallbackInfoReturnable<EntitySelector> cir) {
        if (!RawSelectorAccess.isCaptureEnabled()) return;
        EntitySelector es = cir.getReturnValue();
        if (es instanceof RawSelectorAccess access && this.reader != null) {
            int end = this.reader.getCursor();
            String input = this.reader.getString();
            if (this.startPosition >= 0 && end >= this.startPosition && end <= input.length()) {
                access.mcfjit$setRawSelector(input.substring(this.startPosition, end));
            }
        }
    }
}
