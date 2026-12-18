package com.mcfjit.jit.codegen;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;

/**
 * {@code INVOKEDYNAMIC} bootstrap method linking generated hidden-class call sites directly
 * to their {@link java.lang.invoke.MutableCallSite} stored in the class's {@code classData}
 * ({@code ConstPool}) via {@link MethodHandles#classDataAt}.
 * <p>
 * HotSpot C2 inlines directly through the linked {@code MutableCallSite} + {@code SwitchPoint},
 * enabling zero-overhead inter-function calls, atomic Tier-2 hot-swaps, and instant {@code /reload}
 * invalidation.
 */
public final class CallSiteBootstrap {

    private CallSiteBootstrap() {}

    public static CallSite linkCallSite(
            MethodHandles.Lookup caller,
            String name,
            MethodType type,
            int constId
    ) throws Throwable {
        CallSite cs = MethodHandles.classDataAt(caller, "_", CallSite.class, constId);
        if (cs == null) {
            throw new IllegalStateException("Missing CallSite in classData at constId=" + constId + " for " + name);
        }
        return cs;
    }
}
