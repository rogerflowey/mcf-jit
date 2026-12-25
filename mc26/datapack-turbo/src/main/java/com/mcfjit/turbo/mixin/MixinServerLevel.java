package com.mcfjit.turbo.mixin;

import com.mcfjit.turbo.entity.IndexedServerLevel;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.LevelEntityGetter;
import net.minecraft.world.level.entity.PersistentEntitySectionManager;
import org.jetbrains.annotations.Nullable;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
public abstract class MixinServerLevel implements IndexedServerLevel {

    @Shadow
    private PersistentEntitySectionManager<Entity> entityManager;

    @Shadow
    protected abstract LevelEntityGetter<Entity> getEntities();

    @Unique
    private final ServerLevelEntityIndex dpturbo$entityIndex = new ServerLevelEntityIndex();

    @Override
    public ServerLevelEntityIndex dpturbo$getEntityIndex() {
        return this.dpturbo$entityIndex;
    }

    @Override
    @Nullable
    public PersistentEntitySectionManager<Entity> dpturbo$getEntityManager() {
        return this.entityManager;
    }

    @Override
    @Nullable
    public LevelEntityGetter<Entity> dpturbo$getLevelEntityGetter() {
        return this.getEntities();
    }

    @Inject(method = "close", at = @At("TAIL"))
    private void dpturbo$onLevelClose(CallbackInfo ci) {
        this.dpturbo$entityIndex.clear();
    }
}
