package com.mcfjit.turbo.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mcfjit.turbo.command.LazyCommandSourceNames;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Defers {@code Entity.getName().getString()} / {@code Entity.getPlainTextName()} and
 * {@code Entity.getDisplayName()} inside {@link CommandSourceStack#withEntity(Entity)} until
 * {@link CommandSourceStack#getTextName()} or {@link CommandSourceStack#getDisplayName()} is
 * actually read (Stage 3A.1).
 * <p>
 * Composable MixinExtras {@link WrapOperation} + {@link Inject} only (ZERO {@code @Overwrite},
 * ZERO {@code @Redirect}). Chained {@code withPosition()}/{@code withRotation()}/{@code withLevel()}/etc.
 * copy the sentinel references cleanly and compute lazily from {@code this.entity} on first read.
 * {@code withEntity(null)} preserves exact Vanilla behavior (returns {@code this} when
 * {@code this.entity == null}, throws {@link NullPointerException} when {@code this.entity != null}).
 */
@Mixin(CommandSourceStack.class)
public abstract class MixinCommandSourceStack {

    @Shadow @Final @Nullable private Entity entity;
    @Shadow @Mutable private String textName;
    @Shadow @Mutable private Component displayName;

    //? if >=1.21.11 {
    @WrapOperation(
            method = "withEntity(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;getPlainTextName()Ljava/lang/String;"
            )
    )
    private String dpturbo$deferWithEntityTextName(Entity instance, Operation<String> original) {
        if (instance == null) {
            return original.call((Object) null);
        }
        return LazyCommandSourceNames.LAZY_TEXT_SENTINEL;
    }
    //? } else {
    //@WrapOperation(
    //        method = "withEntity(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/Entity;getName()Lnet/minecraft/network/chat/Component;"
    //        )
    //)
    //private Component dpturbo$deferWithEntityGetName(Entity instance, Operation<Component> original) {
    //    if (instance == null) {
    //        return original.call((Object) null);
    //    }
    //    return LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL;
    //}
    //
    //@WrapOperation(
    //        method = "withEntity(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/network/chat/Component;getString()Ljava/lang/String;"
    //        )
    //)
    //private String dpturbo$deferWithEntityGetNameString(Component instance, Operation<String> original) {
    //    if (instance == LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL) {
    //        return LazyCommandSourceNames.LAZY_TEXT_SENTINEL;
    //    }
    //    return original.call(instance);
    //}
    //? }

    @WrapOperation(
            method = "withEntity(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;getDisplayName()Lnet/minecraft/network/chat/Component;"
            )
    )
    private Component dpturbo$deferWithEntityDisplayName(Entity instance, Operation<Component> original) {
        if (instance == null) {
            return original.call((Object) null);
        }
        return LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL;
    }

    @Inject(method = "getTextName()Ljava/lang/String;", at = @At("HEAD"), cancellable = true)
    private void dpturbo$resolveLazyTextName(CallbackInfoReturnable<String> cir) {
        String cur = this.textName;
        if (cur == LazyCommandSourceNames.LAZY_TEXT_SENTINEL) {
            cur = LazyCommandSourceNames.computeTextName(this.entity);
            this.textName = cur;
            cir.setReturnValue(cur);
        }
    }

    @Inject(method = "getDisplayName()Lnet/minecraft/network/chat/Component;", at = @At("HEAD"), cancellable = true)
    private void dpturbo$resolveLazyDisplayName(CallbackInfoReturnable<Component> cir) {
        Component cur = this.displayName;
        if (cur == LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL) {
            cur = LazyCommandSourceNames.computeDisplayName(this.entity);
            this.displayName = cur;
            cir.setReturnValue(cur);
        }
    }
}
