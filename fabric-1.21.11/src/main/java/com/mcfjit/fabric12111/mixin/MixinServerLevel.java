package com.mcfjit.fabric12111.mixin;

import com.mcfjit.fabric12111.IndexedServerLevel;
import com.mcfjit.fabric12111.TypeTagEntityIndex;
import net.minecraft.server.level.ServerLevel;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;

@Mixin(ServerLevel.class)
public abstract class MixinServerLevel implements IndexedServerLevel {

    @Unique
    private final TypeTagEntityIndex mcfjit$entityIndex = new TypeTagEntityIndex();

    @Override
    public TypeTagEntityIndex mcfjit$getEntityIndex() {
        return this.mcfjit$entityIndex;
    }
}
