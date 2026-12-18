package com.mcfjit.indices.entity;

import java.util.Set;

/**
 * Duck interface applied to {@link net.minecraft.commands.arguments.selector.EntitySelectorParser}.
 */
public interface IndexedEntitySelectorParser {
    void dpindex$addPositiveTag(String tag);
    Set<String> dpindex$getPositiveTags();
}
