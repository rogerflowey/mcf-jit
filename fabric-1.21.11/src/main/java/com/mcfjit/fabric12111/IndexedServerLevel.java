package com.mcfjit.fabric12111;

/**
 * Duck interface injected onto {@link net.minecraft.server.level.ServerLevel} for O(1) field access
 * to its per-level {@link TypeTagEntityIndex}.
 */
public interface IndexedServerLevel {
    TypeTagEntityIndex mcfjit$getEntityIndex();
}
