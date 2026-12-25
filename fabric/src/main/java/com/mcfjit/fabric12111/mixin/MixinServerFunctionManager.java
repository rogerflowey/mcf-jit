package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.ScoreRuntimeOps;
import com.mcfjit.fabric12111.ServerJitManager;
import com.mcfjit.runtime.ExecOutcome;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.execution.ExecutionContext;
import net.minecraft.commands.functions.CommandFunction;
import net.minecraft.commands.functions.MacroFunction;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.ServerFunctionLibrary;
import net.minecraft.server.ServerFunctionManager;
//? if >=1.21.2 {
import net.minecraft.util.profiling.Profiler;
//? }
import net.minecraft.util.profiling.ProfilerFiller;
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

    @Shadow
    public abstract void execute(CommandFunction<CommandSourceStack> function, CommandSourceStack source);

    @Inject(method = "postReload", at = @At("TAIL"))
    private void mcfjit$onPostReload(ServerFunctionLibrary library, CallbackInfo ci) {
        ServerJitManager.getOrCreate(this.server).onReload(library);
    }

    @Inject(method = "executeTagFunctions", at = @At("HEAD"), cancellable = true)
    private void mcfjit$interceptExecuteTagFunctions(
            Collection<CommandFunction<CommandSourceStack>> functions,
            net.minecraft.resources.Identifier tagId,
            CallbackInfo ci
    ) {
        if (functions == null || functions.size() < 2 || this.server == null) {
            return;
        }
        ServerJitManager mgr = ServerJitManager.getOrCreate(this.server);
        if (!mgr.isEnabled()) {
            return;
        }
        //? if >=1.21.2 {
        ProfilerFiller profiler = Profiler.get();
        //? } else {
        //ProfilerFiller profiler = this.server.getProfiler();
        //? }
        if (mgr.tryExecuteTagBatch(functions, this::getGameLoopSender, this::execute, profiler, tagId.toString())) {
            ci.cancel();
        }
    }

    @Inject(method = "execute", at = @At("HEAD"), cancellable = true)
    private void mcfjit$interceptExecute(
            CommandFunction<CommandSourceStack> function,
            CommandSourceStack source,
            CallbackInfo ci
    ) {
        // Stage 3B Interceptor 1: Drain any active Shadow Spill Frame BEFORE even checking activeCtx
        // so advancement rewards.function, 1.21+ enchantment run_function, modded callbacks, and cold
        // Vanilla functions ALWAYS observe 100% up-to-date scores and bump callbackSeq!
        if (this.server != null) {
            ScoreRuntimeOps.drainIfActive(this.server.getScoreboard());
        } else if (source != null && source.getServer() != null) {
            ScoreRuntimeOps.drainIfActive(source.getServer().getScoreboard());
        }

        // ADR-2 & ADR-3: When an ExecutionContext is ALREADY mounted (e.g. advancement reward triggered
        // mid-command, or /debug tracer active), NEVER interrupt synchronously! Let Vanilla queue the
        // function onto the active ExecutionContext so watermark drain runs it in exact Vanilla order.
        ExecutionContext<CommandSourceStack> activeCtx = ServerJitManager.currentVanillaExecutionContext();
        if (activeCtx != null) {
            return;
        }
        if (function instanceof MacroFunction<?>) {
            // Vanilla ServerFunctionManager.execute calls instantiate(null, ...) which throws for macros.
            return;
        }

        ServerJitManager mgr = ServerJitManager.getOrCreate(this.server);
        if (!mgr.isEnabled() || mgr.consumeBypassVanillaExecute(function)) {
            return;
        }

        //? if >=1.21.2 {
        ProfilerFiller profiler = Profiler.get();
        //? } else {
        //ProfilerFiller profiler = this.server.getProfiler();
        //? }
        profiler.push(() -> "function " + function.id());
        try {
            ExecOutcome outcome = mgr.tryExecuteEntry(function, source, null, source.callback());
            // Cancel Vanilla on EXECUTED_OK and MID_EXEC_FAILED (NEVER re-execute partially completed JIT code!).
            if (outcome != ExecOutcome.PRE_EXEC_FALLBACK) {
                ci.cancel();
            }
        } finally {
            profiler.pop();
        }
    }
}
