package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
public abstract class MixinServerLevel implements IndexedServerLevel {

    @Unique
    private final ServerLevelEntityIndex dpturbo$entityIndex = new ServerLevelEntityIndex();

    @Override
    public ServerLevelEntityIndex dpturbo$getEntityIndex() {
        return this.dpturbo$entityIndex;
    }

    @Inject(method = "close", at = @At("TAIL"))
    private void dpturbo$onLevelClose(CallbackInfo ci) {
        this.dpturbo$entityIndex.clear();
    }
}
