package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ServerJitManager;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.execution.ExecutionControl;
import net.minecraft.commands.execution.tasks.CallFunction;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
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

        ServerJitManager mgr = ServerJitManager.active();
        if (mgr == null || !mgr.isEnabled()) return;

        CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
        ServerJitManager.FunctionSlot slot = mgr.prepareEntrySlot(mcFn, arguments != null);
        if (slot == null) return;

        Object[] preparedArgs = null;
        if (slot.isMacro) {
            preparedArgs = ServerJitManager.bindCompoundToMacroArgsStrict(slot.irFunction, arguments);
            if (preparedArgs == null) {
                return;
            }
        }

        final Object[] finalPreparedArgs = preparedArgs;
        ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
        cssControl.queueNext((execCtx, frame) -> {
            ServerJitManager.ExecOutcome outcome = mgr.executePreparedSlot(
                    slot, css, arguments, finalPreparedArgs, returnValueConsumer, isReturn ? frame : null, execCtx);
            if (outcome == ServerJitManager.ExecOutcome.PRE_EXEC_FALLBACK) {
                if (!ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments)) {
                    if (returnValueConsumer != null) returnValueConsumer.onFailure();
                    return;
                }
                try {
                    InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments);
                    new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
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
    //
    //    ServerJitManager mgr = ServerJitManager.active();
    //    if (mgr == null || !mgr.isEnabled()) return;
    //
    //    CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
    //    ServerJitManager.FunctionSlot slot = mgr.prepareEntrySlot(mcFn, arguments != null);
    //    if (slot == null) return;
    //
    //    Object[] preparedArgs = null;
    //    if (slot.isMacro) {
    //        preparedArgs = ServerJitManager.bindCompoundToMacroArgsStrict(slot.irFunction, arguments);
    //        if (preparedArgs == null) {
    //            return;
    //        }
    //    }
    //
    //    final Object[] finalPreparedArgs = preparedArgs;
    //    final CommandDispatcher<CommandSourceStack> cssDispatcher = (CommandDispatcher<CommandSourceStack>) dispatcher;
    //    ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
    //    cssControl.queueNext((execCtx, frame) -> {
    //        ServerJitManager.ExecOutcome outcome = mgr.executePreparedSlot(
    //                slot, css, arguments, finalPreparedArgs, returnValueConsumer, isReturn ? frame : null, execCtx);
    //        if (outcome == ServerJitManager.ExecOutcome.PRE_EXEC_FALLBACK) {
    //            if (!ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments)) {
    //                if (returnValueConsumer != null) returnValueConsumer.onFailure();
    //                return;
    //            }
    //            try {
    //                InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments, cssDispatcher);
    //                new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
    //            } catch (Throwable ignored) {
    //                if (returnValueConsumer != null) returnValueConsumer.onFailure();
    //            }
    //        }
    //    });
    //    ci.cancel();
    //}
    //? }
}
