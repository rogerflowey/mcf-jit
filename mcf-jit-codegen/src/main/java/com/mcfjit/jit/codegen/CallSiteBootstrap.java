package com.mcfjit.jit.codegen;

import java.lang.invoke.CallSite;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.List;

/**
 * {@code INVOKEDYNAMIC} and {@code ConstantDynamic} bootstrap methods linking generated hidden classes
 * to their {@code classData} ({@code ConstPool}) via {@link MethodHandles#classDataAt} /
 * {@link MethodHandles#classData}.
 * <p>
 * HotSpot C2 inlines directly through linked {@code MutableCallSite} + {@code SwitchPoint},
 * enabling zero-overhead inter-function calls, atomic Tier-2 hot-swaps, and instant {@code /reload}
 * invalidation. For large classes exceeding {@link ExprBytecodeEmitter#INDEXED_CONST_POOL_THRESHOLD},
 * {@link #classDataArray} binds the entire {@code classData} list ONCE into a cached {@code Object[]}
 * using a single {@code BootstrapMethods} entry.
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

    /**
     * Single-BSM {@code ConstantDynamic} bootstrap binding the hidden class's {@code classData}
     * {@link List} into an {@code Object[]} once per class for O(1) {@code AALOAD} indexed access,
     * eliminating {@code BootstrapMethods} / constant-pool {@code u2} (65,535) blowup on giant functions.
     */
    public static Object[] classDataArray(
            MethodHandles.Lookup caller,
            String name,
            Class<?> type
    ) throws Throwable {
        List<?> list = MethodHandles.classData(caller, "_", List.class);
        return list == null ? new Object[0] : list.toArray();
    }
}
