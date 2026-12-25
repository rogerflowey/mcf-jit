package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Immutable compile-time descriptor for {@code execute if/unless items (entity|block) ...}
 * enabling link-time {@code SlotRange}, {@code ItemPredicate}, and {@code EntityRef} binding
 * directly into hidden-class {@code classData}.
 *
 * @param targetRef non-null for entity item checks, {@code null} for block item checks
 * @param slotSpec  canonical Minecraft slot or slot-range name (e.g. {@code weapon.mainhand}, {@code inventory.*})
 * @param itemPred  raw Minecraft item predicate string (e.g. {@code *[custom_data~{foo:1b}]})
 */
public record ItemCheckSpec(EntityRef targetRef, String slotSpec, String itemPred) {
    public ItemCheckSpec {
        Objects.requireNonNull(slotSpec, "slotSpec");
        Objects.requireNonNull(itemPred, "itemPred");
    }
}
