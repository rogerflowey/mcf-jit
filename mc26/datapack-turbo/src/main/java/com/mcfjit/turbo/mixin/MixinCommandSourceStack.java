package com.mcfjit.turbo.mixin;

//? if <26.3 {
//import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
//import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
//import com.mcfjit.turbo.command.LazyCommandSourceNames;
//import net.minecraft.world.entity.Entity;
//import org.jetbrains.annotations.Nullable;
//import org.spongepowered.asm.mixin.Final;
//import org.spongepowered.asm.mixin.Mutable;
//import org.spongepowered.asm.mixin.Shadow;
//? } else {
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Unique;
//? }
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Lazy {@code displayName} / {@code textName} optimization for {@link CommandSourceStack} across
 * MC 26.1.2 and MC 26.3 / 26.4.1 (Stage 3A.1):
 * <ul>
 *   <li>On MC {@code < 26.3} (26.1.2): wraps {@code Entity.getPlainTextName()} and
 *       {@code Entity.getDisplayName()} inside {@code withEntity(Entity)} with unique identity
 *       sentinels so {@code withEntity} and chained {@code with*()} calls never eagerly build
 *       {@code MutableComponent} display names until first read, then cache in place.</li>
 *   <li>On MC {@code >= 26.3} (26.3 / 26.4.1): Vanilla {@code withEntity(Entity)} already passes
 *       lazy {@code NamesProvider.FOR_ENTITY} without eagerly invoking {@code getDisplayName()};
 *       this mixin caches the computed {@code textName} and {@code displayName} on first read so
 *       repeated reads on the same {@link CommandSourceStack} never recompute them.</li>
 * </ul>
 * Composable MixinExtras {@code @WrapOperation} + {@code @Inject} only (ZERO {@code @Overwrite},
 * ZERO {@code @Redirect}).
 */
@Mixin(CommandSourceStack.class)
public abstract class MixinCommandSourceStack {

    //? if >=26.3 {
    @Unique @Nullable private String dpturbo$cachedTextName;
    @Unique @Nullable private Component dpturbo$cachedDisplayName;

    @Inject(method = "getTextName()Ljava/lang/String;", at = @At("HEAD"), cancellable = true)
    private void dpturbo$returnCachedTextName(CallbackInfoReturnable<String> cir) {
        String cached = this.dpturbo$cachedTextName;
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "getTextName()Ljava/lang/String;", at = @At("RETURN"))
    private void dpturbo$storeCachedTextName(CallbackInfoReturnable<String> cir) {
        if (this.dpturbo$cachedTextName == null) {
            this.dpturbo$cachedTextName = cir.getReturnValue();
        }
    }

    @Inject(method = "getDisplayName()Lnet/minecraft/network/chat/Component;", at = @At("HEAD"), cancellable = true)
    private void dpturbo$returnCachedDisplayName(CallbackInfoReturnable<Component> cir) {
        Component cached = this.dpturbo$cachedDisplayName;
        if (cached != null) {
            cir.setReturnValue(cached);
        }
    }

    @Inject(method = "getDisplayName()Lnet/minecraft/network/chat/Component;", at = @At("RETURN"))
    private void dpturbo$storeCachedDisplayName(CallbackInfoReturnable<Component> cir) {
        if (this.dpturbo$cachedDisplayName == null) {
            this.dpturbo$cachedDisplayName = cir.getReturnValue();
        }
    }
    //? } else {
    //@Shadow @Final @Nullable private Entity entity;
    //@Shadow @Mutable private String textName;
    //@Shadow @Mutable private Component displayName;
    //
    //@WrapOperation(
    //        method = "withEntity(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/Entity;getPlainTextName()Ljava/lang/String;"
    //        )
    //)
    //private String dpturbo$deferWithEntityTextName(Entity instance, Operation<String> original) {
    //    if (instance == null) {
    //        return original.call((Object) null);
    //    }
    //    return LazyCommandSourceNames.LAZY_TEXT_SENTINEL;
    //}
    //
    //@WrapOperation(
    //        method = "withEntity(Lnet/minecraft/world/entity/Entity;)Lnet/minecraft/commands/CommandSourceStack;",
    //        at = @At(
    //                value = "INVOKE",
    //                target = "Lnet/minecraft/world/entity/Entity;getDisplayName()Lnet/minecraft/network/chat/Component;"
    //        )
    //)
    //private Component dpturbo$deferWithEntityDisplayName(Entity instance, Operation<Component> original) {
    //    if (instance == null) {
    //        return original.call((Object) null);
    //    }
    //    return LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL;
    //}
    //
    //@Inject(method = "getTextName()Ljava/lang/String;", at = @At("HEAD"), cancellable = true)
    //private void dpturbo$resolveLazyTextName(CallbackInfoReturnable<String> cir) {
    //    String cur = this.textName;
    //    if (cur == LazyCommandSourceNames.LAZY_TEXT_SENTINEL) {
    //        cur = LazyCommandSourceNames.computeTextName(this.entity);
    //        this.textName = cur;
    //        cir.setReturnValue(cur);
    //    }
    //}
    //
    //@Inject(method = "getDisplayName()Lnet/minecraft/network/chat/Component;", at = @At("HEAD"), cancellable = true)
    //private void dpturbo$resolveLazyDisplayName(CallbackInfoReturnable<Component> cir) {
    //    Component cur = this.displayName;
    //    if (cur == LazyCommandSourceNames.LAZY_DISPLAY_SENTINEL) {
    //        cur = LazyCommandSourceNames.computeDisplayName(this.entity);
    //        this.displayName = cur;
    //        cir.setReturnValue(cur);
    //    }
    //}
    //? }
}
