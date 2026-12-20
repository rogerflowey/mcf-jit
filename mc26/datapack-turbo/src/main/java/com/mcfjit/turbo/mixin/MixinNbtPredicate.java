package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import net.minecraft.advancements.predicates.NbtPredicate;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.Entity;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Accelerates {@link NbtPredicate#matches(Entity)} (used by Advancements, Predicates,
 * LootTables, and 1.21+ Enchantments) via {@link EntityNbtFilterBridge} so only the
 * top-level NBT keys present in {@link #tag} are serialized (or matched directly without
 * serialization for common base-entity fields).
 * <p>
 * Memoizes the extracted single-key / immutable multi-key representation in a single
 * {@code @Unique} field and resolves {@link TurboServerAccess#serverOf(Entity)} and
 * {@link TurboConfig#isNbtFilterEnabled(MinecraftServer)} once per match call.
 */
@Mixin(NbtPredicate.class)
public abstract class MixinNbtPredicate {

    @Shadow
    @Final
    private CompoundTag tag;

    @Unique
    @Nullable
    private Object dpturbo$cachedKeys;

    @Inject(
            method = "matches(Lnet/minecraft/world/entity/Entity;)Z",
            at = @At("HEAD"),
            cancellable = true
    )
    private void dpturbo$matchesEntityFiltered(Entity entity, CallbackInfoReturnable<Boolean> cir) {
        if (entity == null) {
            return;
        }
        MinecraftServer server = TurboServerAccess.serverOf(entity);
        if (!TurboConfig.isNbtFilterEnabled(server)) {
            return;
        }
        Object cached = this.dpturbo$cachedKeys;
        if (cached == null) {
            cached = EntityNbtFilterBridge.extractPredicateKeyCache(this.tag);
            this.dpturbo$cachedKeys = cached;
        }
        cir.setReturnValue(EntityNbtFilterBridge.matchesNbtPredicateCached(entity, this.tag, cached, server));
    }
}
