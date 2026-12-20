package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.RawSelectorAccess;
import com.mojang.brigadier.StringReader;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Records the exact source slice parsed by {@link EntitySelectorParser#parse()} onto the
 * returned {@link EntitySelector} for zero-shadow-parsing Brigadier lifting (ADR-1).
 */
@Mixin(EntitySelectorParser.class)
public abstract class MixinEntitySelectorParserRaw {

    @Shadow
    @Final
    private StringReader reader;

    @Unique
    private int mcfjit$parseStartCursor = -1;

    @Inject(method = "parse", at = @At("HEAD"))
    private void mcfjit$captureStart(CallbackInfoReturnable<EntitySelector> cir) {
        this.mcfjit$parseStartCursor = RawSelectorAccess.isCaptureEnabled() ? this.reader.getCursor() : -1;
    }

    @Inject(method = "parse", at = @At("RETURN"))
    private void mcfjit$attachRawSelector(CallbackInfoReturnable<EntitySelector> cir) {
        int start = this.mcfjit$parseStartCursor;
        if (start < 0) return;
        EntitySelector sel = cir.getReturnValue();
        int end = this.reader.getCursor();
        if (sel instanceof RawSelectorAccess access && end > start) {
            String src = this.reader.getString();
            if (end <= src.length()) {
                access.mcfjit$setRawSelector(src.substring(start, end));
            }
        }
    }
}
