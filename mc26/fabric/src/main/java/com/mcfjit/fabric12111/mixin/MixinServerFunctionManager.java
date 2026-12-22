package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ScoreRuntimeOps;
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

    //? if >=26.4 {
    @Inject(method = "execute", at = @At("HEAD"), cancellable = true)
    private static void mcfjit$interceptExecute(
            CommandFunction<CommandSourceStack> function,
            CommandSourceStack source,
            CallbackInfo ci
    ) {
        if (source == null) return;
        MinecraftServer srv = source.getServer();
        if (srv != null) {
            ScoreRuntimeOps.drainIfActive(srv.getScoreboard());
        }
        if (ServerJitManager.tryExecuteServerFunctionManagerEntry(srv, function, source)) {
            ci.cancel();
        }
    }
    //? } else {
    //@Inject(method = "execute", at = @At("HEAD"), cancellable = true)
    //private void mcfjit$interceptExecute(
    //        CommandFunction<CommandSourceStack> function,
    //        CommandSourceStack source,
    //        CallbackInfo ci
    //) {
    //    MinecraftServer srv = this.server != null ? this.server : (source != null ? source.getServer() : null);
    //    if (srv != null) {
    //        ScoreRuntimeOps.drainIfActive(srv.getScoreboard());
    //    }
    //    if (ServerJitManager.tryExecuteServerFunctionManagerEntry(this.server, function, source)) {
    //        ci.cancel();
    //    }
    //}
    //? }
}
