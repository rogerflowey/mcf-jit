package com.mcfjit.jit.abi;

import java.util.Objects;

/**
 * Lightweight, C1- and C2-friendly direct monomorphic call target holder for static {@code PLAIN}
 * inter-function calls ({@code function ns:foo}).
 * <p>
 * Linked once into a generated hidden class's {@code classData} via {@code ConstantDynamic}
 * ({@code @Stable} in C2, cached constant-pool slot in C1). Call sites emit:
 * <pre>{@code
 *   CompiledPlainEntry entry = slot.activeEntry;
 *   if (entry != null) {
 *       entry.invoke(state, level, exec, x, y, z, yaw, pitch, flags);
 *   } else {
 *       slot.invokeSlow(state, level, exec, x, y, z, yaw, pitch, flags);
 *   }
 * }</pre>
 * Because each static bytecode PC calls one specific target function, {@code INVOKEINTERFACE
 * CompiledPlainEntry.invoke} is 100% monomorphic in HotSpot C1 (single inline-cached direct jump)
 * and C2 (speculatively inlined), with ZERO {@code INVOKEDYNAMIC}, ZERO {@code MutableCallSite},
 * ZERO {@code SwitchPoint}, ZERO {@code LambdaForm}, and ZERO {@code MutableCallSite.syncAll}
 * global safepoints on plain function installation, cluster hot-swap, or invalidation.
 */
public final class PlainCallSlot {

    /**
     * Current compiled plain entry (Tier-1 standalone or Tier-2 Call-Cluster), or {@code null}
     * when uncompiled, in warmup sampling, disabled, invalidated, or failed.
     */
    public volatile CompiledPlainEntry activeEntry;

    private final CompiledPlainEntry slowPath;

    public PlainCallSlot(CompiledPlainEntry slowPath) {
        this.slowPath = Objects.requireNonNull(slowPath, "slowPath");
    }

    public PlainCallSlot(CompiledPlainEntry initialActiveEntry, CompiledPlainEntry slowPath) {
        this.activeEntry = initialActiveEntry;
        this.slowPath = Objects.requireNonNull(slowPath, "slowPath");
    }

    /**
     * Combined compact fast-path guard (20 bytes, unconditionally inlined by C1 &amp; C2):
     * returns {@link #activeEntry} iff it is armed AND {@link JitExecState#enterCall()} succeeds;
     * otherwise returns {@code null} leaving {@code state.callDepth} unchanged.
     */
    public CompiledPlainEntry tryEnter(JitExecState state) {
        CompiledPlainEntry entry = this.activeEntry;
        return (entry != null && state.enterCall()) ? entry : null;
    }

    /** Slow-path dispatcher invoked when {@link #activeEntry} is {@code null}. */
    public void invokeSlow(
            JitExecState state,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        slowPath.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags);
    }

    /** Dispatches directly to {@link #activeEntry} if armed, otherwise falls through to {@link #invokeSlow}. */
    public void invoke(
            JitExecState state,
            Object level,
            Object executor,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        CompiledPlainEntry entry = this.activeEntry;
        if (entry != null) {
            entry.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags);
        } else {
            slowPath.invoke(state, level, executor, x, y, z, yaw, pitch, ctxFlags);
        }
    }
}
