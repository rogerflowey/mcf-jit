package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.IndexedServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.Level;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(Entity.class)
public abstract class MixinEntity {

    @Shadow
    public abstract Level level();

    @Inject(method = "addTag", at = @At("RETURN"))
    private void mcfjit$onAddTag(String tag, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.level() instanceof IndexedServerLevel isl) {
            isl.mcfjit$getEntityIndex().onTagAdded((Entity) (Object) this, tag);
        }
    }

    @Inject(method = "removeTag", at = @At("RETURN"))
    private void mcfjit$onRemoveTag(String tag, CallbackInfoReturnable<Boolean> cir) {
        if (cir.getReturnValueZ() && this.level() instanceof IndexedServerLevel isl) {
            isl.mcfjit$getEntityIndex().onTagRemoved((Entity) (Object) this, tag);
        }
    }
}
