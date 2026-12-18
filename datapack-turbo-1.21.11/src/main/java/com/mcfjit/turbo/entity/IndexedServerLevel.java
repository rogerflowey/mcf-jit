package com.mcfjit.turbo.entity;

/**
 * Duck interface applied to {@link net.minecraft.server.level.ServerLevel} by {@code MixinServerLevel}.
 */
public interface IndexedServerLevel {
    ServerLevelEntityIndex dpturbo$getEntityIndex();
}
