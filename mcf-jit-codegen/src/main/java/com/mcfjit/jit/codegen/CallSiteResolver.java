package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.ResourceId;

import java.lang.invoke.MutableCallSite;

/**
 * Resolves {@link MutableCallSite} handles for inter-function, {@code #function_tag},
 * and {@code STRUCTURED_MACRO} call sites during bytecode compilation.
 */
public interface CallSiteResolver {
    MutableCallSite resolveDirectCallSite(ResourceId target);
    MutableCallSite resolveTagCallSite(ResourceId tagId);
    MutableCallSite resolveMacroCallSite(ResourceId target);
}
