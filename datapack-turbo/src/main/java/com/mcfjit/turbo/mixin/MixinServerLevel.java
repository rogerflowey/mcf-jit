package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ServerLevel.class)
public abstract class MixinServerLevel implements IndexedServerLevel {

    @Unique
    private final ServerLevelEntityIndex dpturbo$entityIndex = new ServerLevelEntityIndex();

    @Override
    public ServerLevelEntityIndex dpturbo$getEntityIndex() {
        return this.dpturbo$entityIndex;
    }
}
