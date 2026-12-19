package com.mcfjit.fabric1201.mixin;

import com.mcfjit.fabric1201.ServerJitManager;
import net.minecraft.commands.CommandFunction;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(ServerFunctionManager.class)
public abstract class MixinServerFunctionManager {

    @Shadow
    @Final
    MinecraftServer server;

    @Inject(method = "postReload", at = @At("TAIL"))
    private void mcfjit$onPostReload(ServerFunctionLibrary library, CallbackInfo ci) {
        ServerJitManager.getOrCreate(this.server).onReload(library);
    }

    /**
     * Intercepts top-level function execution right before Vanilla allocates a fresh
     * {@code ExecutionContext} (i.e. strictly when {@code this.context == null}).
     * Nested calls from inside an active Vanilla {@code ExecutionContext} take Vanilla's
     * {@code delayFunctionCall} branch untouched, and debug-trace calls ({@code tracer != null})
     * always stay on Vanilla.
     */
    @Inject(
            method = "execute(Lnet/minecraft/commands/CommandFunction;Lnet/minecraft/commands/CommandSourceStack;Lnet/minecraft/server/ServerFunctionManager$TraceCallbacks;)I",
            at = @At(value = "NEW", target = "net/minecraft/server/ServerFunctionManager$ExecutionContext"),
            cancellable = true
    )
    private void mcfjit$interceptTopLevelExecute(
            CommandFunction function,
            CommandSourceStack source,
            @Nullable ServerFunctionManager.TraceCallbacks tracer,
            CallbackInfoReturnable<Integer> cir
    ) {
        if (tracer != null) {
            return;
        }
        ServerJitManager mgr = ServerJitManager.getOrCreate(this.server);
        ServerJitManager.EntryExecResult res = mgr.tryExecuteEntry(function, source);
        if (res.handled()) {
            cir.setReturnValue(res.commandsExecuted());
        }
    }
}
