package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.FunctionSourceCapture;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.commands.functions.PlainTextFunction;
import net.minecraft.resources.Identifier;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;
//? if >=26.4 {
import net.minecraft.commands.functions.CommandParser;
//? } else {
//import com.mojang.brigadier.CommandDispatcher;
//? }

import java.util.List;

@Mixin(CommandFunction.class)
public interface MixinCommandFunction {

    //? if >=26.4 {
    @Inject(method = "fromLines", at = @At("RETURN"))
    private static <Runtime extends ExecutionCommandSource<Runtime>> void mcfjit$captureLines(
            Identifier id,
            CommandParser.Provider<Runtime> parserProvider,
            List<String> lines,
            CallbackInfoReturnable<CommandFunction<Runtime>> cir
    ) {
        CommandFunction<Runtime> fn = cir.getReturnValue();
        if (fn instanceof PlainTextFunction<?> || fn instanceof MacroFunction<?>) {
            return;
        }
        FunctionSourceCapture.record(id, lines);
    }
    //? } else {
    //@Inject(method = "fromLines", at = @At("RETURN"))
    //private static <T extends ExecutionCommandSource<T>> void mcfjit$captureLines(
    //        Identifier id,
    //        CommandDispatcher<T> dispatcher,
    //        T compilationContext,
    //        List<String> lines,
    //        CallbackInfoReturnable<CommandFunction<T>> cir
    //) {
    //    CommandFunction<T> fn = cir.getReturnValue();
    //    if (fn instanceof PlainTextFunction<?> || fn instanceof MacroFunction<?>) {
    //        return;
    //    }
    //    FunctionSourceCapture.record(id, lines);
    //}
    //? }
}
