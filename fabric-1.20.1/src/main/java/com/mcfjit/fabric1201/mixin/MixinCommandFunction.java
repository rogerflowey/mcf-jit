package com.mcfjit.fabric1201.mixin;

import com.mcfjit.fabric1201.FunctionSourceCapture;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.resources.ResourceLocation;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(CommandFunction.class)
public abstract class MixinCommandFunction {

    @Inject(method = "fromLines", at = @At("RETURN"))
    private static void mcfjit$captureLines(
            ResourceLocation id,
            CommandDispatcher<CommandSourceStack> dispatcher,
            CommandSourceStack compilationContext,
            List<String> lines,
            CallbackInfoReturnable<CommandFunction> cir
    ) {
        FunctionSourceCapture.record(id, lines);
    }
}
