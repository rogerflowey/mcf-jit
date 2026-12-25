package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.ServerJitManager;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

import java.util.Collection;

@Mixin(ServerFunctionManager.class)
public abstract class MixinServerFunctionManager {

    @Shadow
    @Final
    private MinecraftServer server;

    @Shadow
    public abstract CommandSourceStack getGameLoopSender();

    //? if <26.4 {
    //@Shadow
    //public abstract void execute(CommandFunction<CommandSourceStack> function, CommandSourceStack source);
    //? }

    @Inject(method = "postReload", at = @At("TAIL"))
    private void mcfjit$onPostReload(ServerFunctionLibrary library, CallbackInfo ci) {
        ServerJitManager.getOrCreate(this.server).onReload(library);
    }

    @Inject(method = "executeTagFunctions", at = @At("HEAD"), cancellable = true)
    private void mcfjit$interceptExecuteTagFunctions(
            Collection<CommandFunction<CommandSourceStack>> functions,
            Identifier tagId,
            CallbackInfo ci
    ) {
        if (functions == null || functions.size() < 2 || this.server == null) {
            return;
        }
        //? if >=26.4 {
        if (ServerJitManager.tryExecuteServerFunctionManagerTagBatch(
                this.server, functions, this::getGameLoopSender, ServerFunctionManager::execute, tagId.toString())) {
            ci.cancel();
        }
        //? } else {
        //if (ServerJitManager.tryExecuteServerFunctionManagerTagBatch(
        //        this.server, functions, this::getGameLoopSender, this::execute, tagId.toString())) {
        //    ci.cancel();
        //}
        //? }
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
