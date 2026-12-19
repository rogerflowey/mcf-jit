package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ServerJitManager;
import com.mcfjit.runtime.ExecOutcome;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.execution.ExecutionControl;
import net.minecraft.commands.execution.tasks.CallFunction;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.resources.Identifier;
import net.minecraft.server.commands.FunctionCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
//? if <26.4 {
//import com.mojang.brigadier.CommandDispatcher;
//? }

@Mixin(FunctionCommand.class)
public abstract class MixinFunctionCommand {

    //? if >=26.4 {
    @SuppressWarnings("unchecked")
    @Inject(method = "instantiateAndQueueFunctions", at = @At("HEAD"), cancellable = true)
    private static <T extends ExecutionCommandSource<T>> void mcfjit$interceptFunctionCommand(
            CompoundTag arguments,
            ExecutionControl<T> control,
            T source,
            CommandFunction<T> function,
            Identifier id,
            CommandResultCallback returnValueConsumer,
            boolean isReturn,
            CallbackInfo ci
    ) {
        if (!(source instanceof CommandSourceStack css)) return;
        if (control.tracer() != null) return;
        if (css.getServer() == null) return;

        ServerJitManager mgr = ServerJitManager.getOrCreate(css.getServer());
        CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
        if (mcFn instanceof MacroFunction<?>
                && (arguments == null || !ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments))) {
            return;
        }
        boolean isMacroCall = (arguments != null) && (mcFn instanceof MacroFunction<?>);
        if (!mgr.canInterceptFunctionCommand(mcFn, isMacroCall)) {
            return;
        }

        ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
        cssControl.queueNext((execCtx, frame) -> {
            ExecOutcome outcome = mgr.tryExecuteEntry(
                    mcFn, css, isMacroCall ? arguments : null, returnValueConsumer, isReturn ? frame : null, execCtx);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                if (!ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments)) {
                    if (returnValueConsumer != null) returnValueConsumer.onFailure();
                    return;
                }
                try {
                    InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments);
                    new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable ignored) {
                    if (returnValueConsumer != null) returnValueConsumer.onFailure();
                }
            }
        });
        ci.cancel();
    }
    //? } else {
    //@SuppressWarnings("unchecked")
    //@Inject(method = "instantiateAndQueueFunctions", at = @At("HEAD"), cancellable = true)
    //private static <T extends ExecutionCommandSource<T>> void mcfjit$interceptFunctionCommand(
    //        CompoundTag arguments,
    //        ExecutionControl<T> control,
    //        CommandDispatcher<T> dispatcher,
    //        T source,
    //        CommandFunction<T> function,
    //        Identifier id,
    //        CommandResultCallback returnValueConsumer,
    //        boolean isReturn,
    //        CallbackInfo ci
    //) {
    //    if (!(source instanceof CommandSourceStack css)) return;
    //    if (control.tracer() != null) return;
    //    if (css.getServer() == null) return;
    //
    //    ServerJitManager mgr = ServerJitManager.getOrCreate(css.getServer());
    //    CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
    //    if (mcFn instanceof MacroFunction<?>
    //            && (arguments == null || !ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments))) {
    //        return;
    //    }
    //    boolean isMacroCall = (arguments != null) && (mcFn instanceof MacroFunction<?>);
    //    if (!mgr.canInterceptFunctionCommand(mcFn, isMacroCall)) {
    //        return;
    //    }
    //
    //    final CommandDispatcher<CommandSourceStack> cssDispatcher = (CommandDispatcher<CommandSourceStack>) dispatcher;
    //    ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
    //    cssControl.queueNext((execCtx, frame) -> {
    //        ExecOutcome outcome = mgr.tryExecuteEntry(
    //                mcFn, css, isMacroCall ? arguments : null, returnValueConsumer, isReturn ? frame : null, execCtx);
    //        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
    //            if (!ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments)) {
    //                if (returnValueConsumer != null) returnValueConsumer.onFailure();
    //                return;
    //            }
    //            try {
    //                InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments, cssDispatcher);
    //                new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
    //            } catch (VirtualMachineError vme) {
    //                throw vme;
    //            } catch (Throwable ignored) {
    //                if (returnValueConsumer != null) returnValueConsumer.onFailure();
    //            }
    //        }
    //    });
    //    ci.cancel();
    //}
    //? }
}
