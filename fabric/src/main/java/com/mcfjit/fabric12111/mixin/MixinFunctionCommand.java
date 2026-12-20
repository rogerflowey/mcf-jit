package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ServerJitManager;
import com.mcfjit.runtime.ExecOutcome;
import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.ExecutionCommandSource;
import net.minecraft.commands.execution.ExecutionControl;
import net.minecraft.commands.execution.tasks.CallFunction;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.InstantiatedFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.commands.FunctionCommand;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(FunctionCommand.class)
public abstract class MixinFunctionCommand {

    @SuppressWarnings("unchecked")
    @Inject(method = "instantiateAndQueueFunctions", at = @At("HEAD"), cancellable = true)
    private static <T extends ExecutionCommandSource<T>> void mcfjit$interceptFunctionCommand(
            CompoundTag arguments,
            ExecutionControl<T> control,
            CommandDispatcher<T> dispatcher,
            T source,
            CommandFunction<T> function,
            net.minecraft.resources.Identifier id,
            CommandResultCallback returnValueConsumer,
            boolean isReturn,
            CallbackInfo ci
    ) {
        if (!(source instanceof CommandSourceStack css)) return;
        if (control.tracer() != null) return;

        ServerJitManager mgr = ServerJitManager.get(css.getServer());
        if (mgr == null || !mgr.isEnabled()) return;

        CommandFunction<CommandSourceStack> mcFn = (CommandFunction<CommandSourceStack>) function;
        // ADR-2/3 fix: a plain function invoked with macro args (`function demo:plain {a:1}`) is NOT a macro call!
        boolean isMacroCall = (arguments != null) && (mcFn instanceof MacroFunction<?>);

        // Pre-validates macro args & checks safe stack-depth trampoline BEFORE cancelling Vanilla
        ServerJitManager.PreparedCall prepared = mgr.prepareFunctionCommandCall(mcFn, isMacroCall, arguments);
        if (prepared == null) return;

        final CommandDispatcher<CommandSourceStack> cssDispatcher = (CommandDispatcher<CommandSourceStack>) dispatcher;
        ExecutionControl<CommandSourceStack> cssControl = (ExecutionControl<CommandSourceStack>) control;
        cssControl.queueNext((execCtx, frame) -> {
            if (execCtx.tracer() != null) {
                fallbackVanillaCall(mcFn, arguments, css, cssDispatcher, execCtx, frame, returnValueConsumer, isReturn);
                return;
            }
            ExecOutcome outcome = mgr.executePreparedCall(
                    prepared, css, arguments, returnValueConsumer,
                    isReturn ? frame : null, execCtx, true);
            if (outcome == ExecOutcome.PRE_EXEC_FALLBACK) {
                fallbackVanillaCall(mcFn, arguments, css, cssDispatcher, execCtx, frame, returnValueConsumer, isReturn);
            }
            // On MID_EXEC_FAILED: slot & callsite are already invalidated; NEVER re-execute in Vanilla!
        });
        ci.cancel();
    }

    private static void fallbackVanillaCall(
            CommandFunction<CommandSourceStack> mcFn,
            CompoundTag arguments,
            CommandSourceStack css,
            CommandDispatcher<CommandSourceStack> cssDispatcher,
            net.minecraft.commands.execution.ExecutionContext<CommandSourceStack> execCtx,
            net.minecraft.commands.execution.Frame frame,
            CommandResultCallback returnValueConsumer,
            boolean isReturn
    ) {
        if (!ServerJitManager.hasAllRequiredMacroParams(mcFn, arguments)) {
            if (returnValueConsumer != null) returnValueConsumer.onFailure();
            return;
        }
        try {
            InstantiatedFunction<CommandSourceStack> inst = mcFn.instantiate(arguments, cssDispatcher);
            new CallFunction<>(inst, returnValueConsumer, isReturn).execute(css, execCtx, frame);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable ignored) {
            if (returnValueConsumer != null) returnValueConsumer.onFailure();
        }
    }
}
