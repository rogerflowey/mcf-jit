package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.PlainCallSlot;

import java.lang.invoke.MutableCallSite;

/**
 * Resolves call targets for inter-function ({@link PlainCallSlot} or {@link MutableCallSite}),
 * {@code #function_tag}, and {@code STRUCTURED_MACRO} call sites during bytecode compilation.
 */
public interface CallSiteResolver {
    MutableCallSite resolveDirectCallSite(ResourceId target);
    MutableCallSite resolveTagCallSite(ResourceId tagId);
    MutableCallSite resolveMacroCallSite(ResourceId target);

    /**
     * Resolves a C1-friendly direct monomorphic {@link PlainCallSlot} for a static {@code PLAIN}
     * function call ({@code Callee.Direct}). Returning {@code null} falls back to legacy
     * {@link #resolveDirectCallSite(ResourceId)} {@code INVOKEDYNAMIC} emission.
     */
    default PlainCallSlot resolvePlainCallSlot(ResourceId target) {
        return null;
    }

    /** Returns {@code true} iff {@link #resolvePlainCallSlot(ResourceId)} provides non-null slots. */
    default boolean supportsPlainCallSlots() {
        return false;
    }
}
