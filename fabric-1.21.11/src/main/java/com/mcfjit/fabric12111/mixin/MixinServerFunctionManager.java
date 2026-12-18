package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ServerJitManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerFunctionManager.class)
public abstract class MixinServerFunctionManager {

    @Shadow
    @Final
    private MinecraftServer server;

    @Inject(method = "postReload", at = @At("TAIL"))
    private void mcfjit$onPostReload(ServerFunctionLibrary library, CallbackInfo ci) {
        ServerJitManager.getOrCreate(this.server).onReload(library);
    }

    @Inject(method = "execute", at = @At("HEAD"), cancellable = true)
    private void mcfjit$interceptExecute(
            CommandFunction<CommandSourceStack> function,
            CommandSourceStack source,
            CallbackInfo ci
    ) {
        ServerJitManager mgr = ServerJitManager.getOrCreate(this.server);
        ServerJitManager.ExecOutcome outcome = mgr.tryExecuteEntry(function, source, null, source.callback());
        // Cancel Vanilla on EXECUTED_OK and MID_EXEC_FAILED (NEVER re-execute partially completed JIT code!).
        // Only fall back to Vanilla on PRE_EXEC_FALLBACK (cold, disabled, compiling, or pre-exec rejected).
        if (outcome != ServerJitManager.ExecOutcome.PRE_EXEC_FALLBACK) {
            ci.cancel();
        }
    }
}
