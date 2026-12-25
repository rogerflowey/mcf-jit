package com.mcfjit.fabric12111.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mcfjit.fabric12111.CommandBlockJitCacheAccess;
import com.mcfjit.fabric12111.CommandBlockJitExecutor;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.world.level.BaseCommandBlock;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Per-block intrinsic zero-reparse &amp; JIT execution hook for {@link BaseCommandBlock}.
 * <p>
 * Preserves 100% of Vanilla {@code BaseCommandBlock.performCommand} lifecycle across MC 1.20.4–1.21.11
 * ({@code isClientSide}, {@code lastExecution} same-tick deduplication, {@code "Searge"}, {@code successCount = 0},
 * {@code isCommandBlockEnabled()}, {@code lastOutput = null}, {@code CloseableCommandBlockSource} lifecycle,
 * {@code createCommandSourceStack}, {@code CrashReport}/{@code ReportedException}, and {@code updateLastExecution})
 * while eliminating repeated Brigadier parsing and accelerating hot command blocks through MCF-JIT.
 */
@Mixin(BaseCommandBlock.class)
public abstract class MixinBaseCommandBlock implements CommandBlockJitCacheAccess {

    @Unique
    @Nullable
    private transient CommandBlockJitExecutor.CompiledCommandEntry mcfjit$cachedEntry;

    @Unique
    @Nullable
    private transient String mcfjit$cachedRawCommand;

    @Unique
    private transient long mcfjit$cachedGenId;

    @Unique
    @Nullable
    private transient Object mcfjit$cachedPermKey;

    @Override
    @Nullable
    public CommandBlockJitExecutor.CompiledCommandEntry mcfjit$getCachedEntry() {
        return this.mcfjit$cachedEntry;
    }

    @Override
    @Nullable
    public String mcfjit$getCachedRawCommand() {
        return this.mcfjit$cachedRawCommand;
    }

    @Override
    public long mcfjit$getCachedGenId() {
        return this.mcfjit$cachedGenId;
    }

    @Override
    @Nullable
    public Object mcfjit$getCachedPermKey() {
        return this.mcfjit$cachedPermKey;
    }

    @Override
    public void mcfjit$setCached(
            @Nullable CommandBlockJitExecutor.CompiledCommandEntry entry,
            @Nullable String rawCommand,
            long genId,
            @Nullable Object permKey
    ) {
        this.mcfjit$cachedEntry = entry;
        this.mcfjit$cachedRawCommand = rawCommand;
        this.mcfjit$cachedGenId = genId;
        this.mcfjit$cachedPermKey = permKey;
    }

    @Override
    public void mcfjit$invalidateCache() {
        this.mcfjit$cachedEntry = null;
        this.mcfjit$cachedRawCommand = null;
        this.mcfjit$cachedGenId = 0L;
        this.mcfjit$cachedPermKey = null;
    }

    @Inject(method = "setCommand", at = @At("HEAD"))
    private void mcfjit$onSetCommand(String command, CallbackInfo ci) {
        this.mcfjit$invalidateCache();
    }

    //? if >=1.21.8 {
    @Inject(method = "load", at = @At("HEAD"))
    private void mcfjit$onLoad(net.minecraft.world.level.storage.ValueInput input, CallbackInfo ci) {
        this.mcfjit$invalidateCache();
    }
    //? } else if >=1.20.5 {
    //@Inject(method = "load", at = @At("HEAD"))
    //private void mcfjit$onLoad(
    //        net.minecraft.nbt.CompoundTag tag,
    //        net.minecraft.core.HolderLookup.Provider registries,
    //        CallbackInfo ci
    //) {
    //    this.mcfjit$invalidateCache();
    //}
    //? } else {
    //@Inject(method = "load", at = @At("HEAD"))
    //private void mcfjit$onLoad(net.minecraft.nbt.CompoundTag tag, CallbackInfo ci) {
    //    this.mcfjit$invalidateCache();
    //}
    //? }

    @WrapOperation(
            method = "performCommand",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/commands/Commands;performPrefixedCommand(Lnet/minecraft/commands/CommandSourceStack;Ljava/lang/String;)V"
            )
    )
    private void mcfjit$wrapPerformPrefixedCommand(
            Commands commands,
            CommandSourceStack source,
            String rawCommand,
            Operation<Void> original
    ) {
        if (!CommandBlockJitExecutor.tryExecuteCommandBlock(this, commands, source, rawCommand)) {
            original.call(commands, source, rawCommand);
        }
    }
}
