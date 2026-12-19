package com.mcfjit.turbo.entity;

import org.jetbrains.annotations.Nullable;

import java.util.Set;

/**
 * Duck interface injected onto {@link net.minecraft.commands.arguments.selector.EntitySelector}.
 */
public interface IndexedEntitySelector {

    void dpturbo$setSinglePositiveTag(@Nullable String tag);

    @Nullable
    String dpturbo$getSinglePositiveTag();

    void dpturbo$setPositiveTags(@Nullable Set<String> positiveTags);

    Set<String> dpturbo$getPositiveTags();
}
