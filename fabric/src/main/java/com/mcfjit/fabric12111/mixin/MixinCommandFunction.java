package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.FunctionSourceCapture;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.List;

@Mixin(CommandFunction.class)
public interface MixinCommandFunction {

    @Inject(method = "fromLines", at = @At("RETURN"))
    private static <T extends ExecutionCommandSource<T>> void mcfjit$captureLines(
            Identifier id,
            CommandDispatcher<T> dispatcher,
            T compilationContext,
            List<String> lines,
            CallbackInfoReturnable<CommandFunction<T>> cir
    ) {
        FunctionSourceCapture.record(id, lines);
    }
}
