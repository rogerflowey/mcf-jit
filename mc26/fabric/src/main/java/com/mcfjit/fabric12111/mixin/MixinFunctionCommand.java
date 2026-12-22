package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.ServerJitManager;
import com.mcfjit.runtime.ExecOutcome;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.FunctionInstantiationException;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.execution.ExecutionControl;
import net.minecraft.commands.execution.Frame;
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
        // Stage 3B: Drain any active Shadow Spill Frame before queuing/executing ANY /function call
        if (css.getServer() != null) {
            ScoreRuntimeOps.drainIfActive(css.getServer().getScoreboard());
        }
        if (control.tracer() != null) return;

        ServerJitManager mgr = ServerJitManager.getIfPresent(css.getServer());
        if (mgr == null || !mgr.isEnabled()) return;

        CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
        // Plain function invoked with macro args (`function demo:plain {a:1}`) is NOT a macro call!
        boolean isMacroCall = (arguments != null) && (mcFn instanceof MacroFunction<?>);

        // Pre-validates macro args, filters cold 1-shot calls, & checks safe stack-depth BEFORE cancelling Vanilla
        ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(mcFn, isMacroCall, arguments);
        if (prepared == null) return;

        ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
        cssControl.queueNext((execCtx, frame) -> {
            if (execCtx.tracer() != null) {
                fallbackVanillaCall(mcFn, arguments, css, execCtx, frame, returnValueConsumer, isReturn);
                return;
            }
            ExecOutcome outcome = mgr.executePreparedCall(
                    prepared, css, arguments, returnValueConsumer,
                    isReturn ? frame : null, execCtx, true);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                fallbackVanillaCall(mcFn, arguments, css, execCtx, frame, returnValueConsumer, isReturn);
            }
            // On MID_EXEC_FAILED: slot & callsite are already invalidated; NEVER re-execute in Vanilla!
        });
        ci.cancel();
    }

    private static void fallbackVanillaCall(
            CommandFunction<CommandSourceStack> mcFn,
            CompoundTag arguments,
            CommandSourceStack css,
            ExecutionContext<CommandSourceStack> execCtx,
            Frame frame,
            CommandResultCallback returnValueConsumer,
            boolean isReturn
    ) {
        // P1-33: Preserve exact Vanilla FunctionInstantiationException feedback via css.handleError
        // and NEVER double-fire returnValueConsumer.onFailure() when isReturn == true (FallthroughTask
        // is already queued by FunctionCommand.queueFunctionsAsReturn).
        try {
            InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments);
            new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
        } catch (FunctionInstantiationException e) {
            CommandSyntaxException cse = FunctionCommand.ERROR_FUNCTION_INSTANTATION_FAILURE
                    .create(mcFn.id(), e.messageComponent());
            css.handleError(cse, false, execCtx.tracer());
            if (!isReturn && returnValueConsumer != null) {
                returnValueConsumer.onFailure();
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            if (!isReturn && returnValueConsumer != null) {
                returnValueConsumer.onFailure();
            }
        }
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
    //    if (css.getServer() != null) {
    //        ScoreRuntimeOps.drainIfActive(css.getServer().getScoreboard());
    //    }
    //    if (control.tracer() != null) return;
    //
    //    ServerJitManager mgr = ServerJitManager.getIfPresent(css.getServer());
    //    if (mgr == null || !mgr.isEnabled()) return;
    //
    //    CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
    //    // Plain function invoked with macro args (`function demo:plain {a:1}`) is NOT a macro call!
    //    boolean isMacroCall = (arguments != null) && (mcFn instanceof MacroFunction<?>);
    //
    //    // Pre-validates macro args, filters cold 1-shot calls, & checks safe stack-depth BEFORE cancelling Vanilla
    //    ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(mcFn, isMacroCall, arguments);
    //    if (prepared == null) return;
    //
    //    final CommandDispatcher<CommandSourceStack> cssDispatcher = (CommandDispatcher<CommandSourceStack>) dispatcher;
    //    ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
    //    cssControl.queueNext((execCtx, frame) -> {
    //        if (execCtx.tracer() != null) {
    //            fallbackVanillaCall(mcFn, arguments, css, cssDispatcher, execCtx, frame, returnValueConsumer, isReturn);
    //            return;
    //        }
    //        ExecOutcome outcome = mgr.executePreparedCall(
    //                prepared, css, arguments, returnValueConsumer,
    //                isReturn ? frame : null, execCtx, true);
    //        if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
    //            fallbackVanillaCall(mcFn, arguments, css, cssDispatcher, execCtx, frame, returnValueConsumer, isReturn);
    //        }
    //        // On MID_EXEC_FAILED: slot & callsite are already invalidated; NEVER re-execute in Vanilla!
    //    });
    //    ci.cancel();
    //}
    //
    //private static void fallbackVanillaCall(
    //        CommandFunction<CommandSourceStack> mcFn,
    //        CompoundTag arguments,
    //        CommandSourceStack css,
    //        CommandDispatcher<CommandSourceStack> cssDispatcher,
    //        ExecutionContext<CommandSourceStack> execCtx,
    //        Frame frame,
    //        CommandResultCallback returnValueConsumer,
    //        boolean isReturn
    //) {
    //    // P1-33: Preserve exact Vanilla FunctionInstantiationException feedback via css.handleError
    //    // and NEVER double-fire returnValueConsumer.onFailure() when isReturn == true.
    //    try {
    //        InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments, cssDispatcher);
    //        new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
    //    } catch (FunctionInstantiationException e) {
    //        CommandSyntaxException cse = FunctionCommand.ERROR_FUNCTION_INSTANTATION_FAILURE
    //                .create(mcFn.id(), e.messageComponent());
    //        css.handleError(cse, false, execCtx.tracer());
    //        if (!isReturn && returnValueConsumer != null) {
    //            returnValueConsumer.onFailure();
    //        }
    //    } catch (VirtualMachineError vme) {
    //        throw vme;
    //    } catch (Throwable ignored) {
    //        if (!isReturn && returnValueConsumer != null) {
    //            returnValueConsumer.onFailure();
    //        }
    //    }
    //}
    //? }
}
