package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mcfjit.turbo.AdvancementBenchmarkRunner;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Optional;
import java.util.function.Consumer;

/**
 * Dev/harness-only Mixin suppressing advancement reward execution and chat broadcasts
 * for isolated benchmark players created by {@link AdvancementBenchmarkRunner}.
 * Never packaged in production {@code datapack-turbo} JARs.
 */
@Mixin(PlayerAdvancements.class)
public abstract class MixinPlayerAdvancementsBench {

    @WrapOperation(
            method = "award(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/advancements/AdvancementRewards;grant(Lnet/minecraft/server/level/ServerPlayer;)V"
            )
    )
    private void dpturbo$suppressBenchRewards(
            AdvancementRewards rewards,
            ServerPlayer player,
            Operation<Void> original
    ) {
        if (AdvancementBenchmarkRunner.isIsolatedBenchPlayer((PlayerAdvancements) (Object) this)) {
            return;
        }
        original.call(rewards, player);
    }

    @WrapOperation(
            method = "award(Lnet/minecraft/advancements/AdvancementHolder;Ljava/lang/String;)Z",
            at = @At(
                    value = "INVOKE",
                    target = "Ljava/util/Optional;ifPresent(Ljava/util/function/Consumer;)V"
            )
    )
    private <T> void dpturbo$suppressBenchBroadcast(
            Optional<T> displayOpt,
            Consumer<? super T> action,
            Operation<Void> original
    ) {
        if (AdvancementBenchmarkRunner.isIsolatedBenchPlayer((PlayerAdvancements) (Object) this)) {
            return;
        }
        original.call(displayOpt, action);
    }
}
