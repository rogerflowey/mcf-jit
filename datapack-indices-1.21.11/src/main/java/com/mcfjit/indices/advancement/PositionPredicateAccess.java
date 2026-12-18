package com.mcfjit.indices.advancement;

import net.minecraft.advancements.criterion.MinMaxBounds;

/**
 * Duck interface applied to package-private
 * {@code net.minecraft.advancements.criterion.LocationPredicate$PositionPredicate}.
 */
public interface PositionPredicateAccess {
    MinMaxBounds.Doubles dpindex$x();
    MinMaxBounds.Doubles dpindex$y();
    MinMaxBounds.Doubles dpindex$z();
}
