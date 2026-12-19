package com.mcfjit.turbo.entity;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;
import org.jetbrains.annotations.Nullable;

import java.util.List;
import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelector}.
 */
public interface IndexedEntitySelector {
    void dpturbo$setSinglePositiveTag(@Nullable String tag);
    @Nullable String dpturbo$getSinglePositiveTag();
    void dpturbo$setPositiveTags(@Nullable Set<String> positiveTags);
    Set<String> dpturbo$getPositiveTags();
    void dpturbo$setPositiveTypeTags(@Nullable List<TagKey<EntityType<?>>> positiveTypeTags);
    @Nullable List<TagKey<EntityType<?>>> dpturbo$getPositiveTypeTags();
}
