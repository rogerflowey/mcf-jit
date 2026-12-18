package com.mcfjit.indices.mixin;

import com.mcfjit.indices.entity.IndexedServerLevel;
import com.mcfjit.indices.entity.ServerLevelEntityIndex;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ServerLevel.class)
public abstract class MixinServerLevel implements IndexedServerLevel {

    @Unique
    private final ServerLevelEntityIndex dpindex$entityIndex = new ServerLevelEntityIndex();

    @Override
    public ServerLevelEntityIndex dpindex$getEntityIndex() {
        return this.dpindex$entityIndex;
    }
}
