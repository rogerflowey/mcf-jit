package com.mcfjit.indices.entity;

import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelector}.
 */
public interface IndexedEntitySelector {
    void dpindex$setSinglePositiveTag(@Nullable String tag);
    @Nullable String dpindex$getSinglePositiveTag();
    void dpindex$setPositiveTags(@Nullable Set<String> positiveTags);
    Set<String> dpindex$getPositiveTags();
}
