package com.mcfjit.turbo.entity;

import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelectorParser}.
 */
public interface IndexedEntitySelectorParser {
    void dpturbo$addPositiveTag(String tag);
    Set<String> dpturbo$getPositiveTags();
}
