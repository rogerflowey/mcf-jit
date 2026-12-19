package com.mcfjit.turbo.entity;

import net.minecraft.tags.TagKey;
import net.minecraft.world.entity.EntityType;

import java.util.List;
import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelectorParser}.
 */
public interface IndexedEntitySelectorParser {
    void dpturbo$addPositiveTag(String tag);
    Set<String> dpturbo$getPositiveTags();
    void dpturbo$addPositiveTypeTag(TagKey<EntityType<?>> typeTag);
    List<TagKey<EntityType<?>>> dpturbo$getPositiveTypeTags();
}
