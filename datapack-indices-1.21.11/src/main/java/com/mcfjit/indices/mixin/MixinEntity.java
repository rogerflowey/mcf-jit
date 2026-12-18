package com.mcfjit.indices.mixin;

import com.mcfjit.indices.entity.IndexedServerLevel;
import com.mcfjit.indices.entity.ServerLevelEntityIndex;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.storage.ValueInput;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Keeps {@link ServerLevelEntityIndex} synchronized across {@link Entity#addTag},
 * {@link Entity#removeTag}, and NBT tag reloads inside {@link Entity#load(ValueInput)}
 * (e.g., {@code /data merge entity ... {Tags:[...]}}).
 * <p>
 * Uses a reusable thread-local scratch buffer so {@code /data modify entity} calls that do
 * not change an entity's {@code Tags} incur ZERO heap allocations.
 */
@Mixin(Entity.class)
public abstract class MixinEntity {

    @Unique
    private static final ThreadLocal<ArrayList<String>> DPINDEX$LOAD_SCRATCH =
            ThreadLocal.withInitial(() -> new ArrayList<>(8));

    @Unique
    private static final ThreadLocal<Entity> DPINDEX$LOAD_OWNER = new ThreadLocal<>();

    @Shadow
    public abstract Level level();

    @Shadow
    @Final
    private Set<String> tags;

    @Inject(method = "addTag", at = @At("RETURN"))
    private void dpindex$onAddTag(String tag, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.level() instanceof IndexedServerLevel indexed) {
            indexed.dpindex$getEntityIndex().onTagAdded((Entity) (Object) this, tag);
        }
    }

    @Inject(method = "removeTag", at = @At("RETURN"))
    private void dpindex$onRemoveTag(String tag, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.level() instanceof IndexedServerLevel indexed) {
            indexed.dpindex$getEntityIndex().onTagRemoved((Entity) (Object) this, tag);
        }
    }

    @Inject(
            method = "load(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(value = "INVOKE", target = "Ljava/util/Set;clear()V", ordinal = 0)
    )
    private void dpindex$beforeLoadClearTags(ValueInput input, CallbackInfo ci) {
        if (this.level() instanceof IndexedServerLevel indexed) {
            Entity self = (Entity) (Object) this;
            if (indexed.dpindex$getEntityIndex().isTracked(self)) {
                ArrayList<String> buf = DPINDEX$LOAD_SCRATCH.get();
                buf.clear();
                if (!this.tags.isEmpty()) {
                    buf.addAll(this.tags);
                }
                DPINDEX$LOAD_OWNER.set(self);
            }
        }
    }

    @Inject(
            method = "load(Lnet/minecraft/world/level/storage/ValueInput;)V",
            at = @At(
                    value = "INVOKE",
                    target = "Lnet/minecraft/world/entity/Entity;readAdditionalSaveData(Lnet/minecraft/world/level/storage/ValueInput;)V"
            )
    )
    private void dpindex$afterLoadPopulateTags(ValueInput input, CallbackInfo ci) {
        Entity self = (Entity) (Object) this;
        if (DPINDEX$LOAD_OWNER.get() == self) {
            DPINDEX$LOAD_OWNER.set(null);
            ArrayList<String> prev = DPINDEX$LOAD_SCRATCH.get();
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
                indexed.dpindex$getEntityIndex().onEntityTagsReloaded(self, prev);
            }
            prev.clear();
        }
    }
}
