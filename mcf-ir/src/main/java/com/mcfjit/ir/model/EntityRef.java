package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Reference to a single target entity.
 */
public sealed interface EntityRef permits
        EntityRef.Self,
        EntityRef.SingleSelector,
        EntityRef.EntityLocal,
        EntityRef.MacroEntity {

    Self SELF = new Self();

    record Self() implements EntityRef {}

    record SingleSelector(SelectorPlan selector) implements EntityRef {
        public SingleSelector { Objects.requireNonNull(selector, "selector"); }
    }

    record EntityLocal(int localIndex) implements EntityRef {}

    /**
     * Structured macro entity target (e.g. Animated Java {@code $data merge entity $(bone7) {transformation:...}}).
     */
    record MacroEntity(String paramName) implements EntityRef {
        public MacroEntity { Objects.requireNonNull(paramName, "paramName"); }
    }

    static EntityRef fromSelector(SelectorPlan selector) {
        if (selector.isSelfOnly()) return SELF;
        return new SingleSelector(selector);
    }
}
