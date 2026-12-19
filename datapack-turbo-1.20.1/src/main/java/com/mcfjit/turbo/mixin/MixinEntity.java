package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.Set;

/**
 * Keeps {@code ServerLevelEntityIndex} synchronized across {@link Entity#addTag},
 * {@link Entity#removeTag}, and NBT tag reloads inside {@link Entity#load(CompoundTag)}.
 */
@Mixin(Entity.class)
public abstract class MixinEntity {

    @Unique
    private static final ThreadLocal<ArrayList<String>> DPTURBO$LOAD_SCRATCH =
            ThreadLocal.withInitial(() -> new ArrayList<>(8));

    @Unique
    private static final ThreadLocal<Entity> DPTURBO$LOAD_OWNER = new ThreadLocal<>();

    @Shadow
    public abstract Level level();

    @Shadow
    @Final
    private Set<String> tags;

    @Inject(method = "addTag", at = @At("RETURN"))
    private void dpturbo$onAddTag(String tag, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.level() instanceof IndexedServerLevel indexed) {
            indexed.dpturbo$getEntityIndex().onTagAdded((Entity) (Object) this, tag);
        }
    }

    @Inject(method = "removeTag", at = @At("RETURN"))
    private void dpturbo$onRemoveTag(String tag, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.level() instanceof IndexedServerLevel indexed) {
            indexed.dpturbo$getEntityIndex().onTagRemoved((Entity) (Object) this, tag);
        }
    }

    @Inject(
            method = "load(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/Set;clear()V", ordinal = 0)
    )
    private void dpturbo$beforeLoadClearTags(CompoundTag input, CallbackInfo ci) {
        if (this.level() instanceof IndexedServerLevel indexed) {
            Entity self = (Entity) (Object) this;
            if (indexed.dpturbo$getEntityIndex().isTracked(self)) {
                ArrayList<String> buf = DPTURBO$LOAD_SCRATCH.get();
                buf.clear();
                if (!this.tags.isEmpty()) {
                    buf.addAll(this.tags);
                }
                DPTURBO$LOAD_OWNER.set(self);
            }
        }
    }

    @Inject(
            method = "load(Lnet/minecraft/nbt/CompoundTag;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;readAdditionalSaveData(Lnet/minecraft/nbt/CompoundTag;)V"
            )
    )
    private void dpturbo$afterLoadPopulateTags(CompoundTag input, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (DPTURBO$LOAD_OWNER.get() == self) {
            DPTURBO$LOAD_OWNER.set(null);
            ArrayList<String> prev = DPTURBO$LOAD_SCRATCH.get();
            Set<String> curr = this.tags;
            int prevSize = prev.size();
            if (prevSize == curr.size()) {
                boolean unchanged = true;
                for (int i = 0; i < prevSize; i++) {
                    if (!curr.contains(prev.get(i))) {
                        unchanged = false;
                        break;
                    }
                }
                if (unchanged) {
                    prev.clear();
                    return;
                }
            }
            if (this.level() instanceof IndexedServerLevel indexed) {
                indexed.dpturbo$getEntityIndex().onEntityTagsReloaded(self, prev);
            }
            prev.clear();
        }
    }
}
