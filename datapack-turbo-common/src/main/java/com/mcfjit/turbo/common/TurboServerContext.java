package com.mcfjit.turbo.common;

import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Server-scoped runtime context encapsulating per-server {@link TurboConfigState} and
 * {@link TurboStatsCollector} (ADR-7).
 * <p>
 * Each {@code MinecraftServer} owns its own {@link TurboServerContext} instance. Callers with a
 * server/context reference SHOULD resolve config and stats directly via {@link #config()},
 * {@link #stats()}, {@link #forContext(TurboServerContext)}, {@link #configOf(TurboServerContext)},
 * or {@link #statsOf(TurboServerContext)}, falling back to {@link #active()} ONLY when no server
 * instance is available. When a server starts, it is bound as the active fallback context via
 * {@link #bindActive(TurboServerContext)}; when it stops, {@link #close()} resets its transient
 * stats and {@link #unbindActive(TurboServerContext)} atomically replaces the active pointer with a
 * fresh detached context only if it still points to this instance, so overlapping servers or
 * singleplayer world switches never leak feature toggles or counters across worlds.
 */
public final class TurboServerContext implements AutoCloseable {

    private static final AtomicReference<TurboServerContext> ACTIVE_CONTEXT =
            new AtomicReference<>(new TurboServerContext());

    private final TurboConfigState config = new TurboConfigState();
    private final TurboStatsCollector stats = new TurboStatsCollector();
    private volatile boolean closed = false;

    public TurboServerContext() {
    }

    public TurboConfigState config() {
        return config;
    }

    public TurboStatsCollector stats() {
        return stats;
    }

    public boolean isClosed() {
        return closed;
    }

    /**
     * Returns {@code true} iff this context is currently bound as the static {@link #active()} fallback.
     */
    public boolean isActive() {
        return ACTIVE_CONTEXT.get() == this;
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            stats.reset();
        }
        unbindActive(this);
    }

    /**
     * Returns the currently active fallback {@link TurboServerContext}. Never returns {@code null}.
     * Prefer server-scoped lookup via {@link #forContext(TurboServerContext)} whenever a server
     * instance is available.
     */
    public static TurboServerContext active() {
        return ACTIVE_CONTEXT.get();
    }

    /**
     * Resolves {@code context} directly when non-null, falling back to {@link #active()} ONLY when
     * no server-scoped context is available.
     */
    public static TurboServerContext forContext(TurboServerContext context) {
        return context != null ? context : ACTIVE_CONTEXT.get();
    }

    /**
     * Resolves the {@link TurboConfigState} for {@code context} without touching {@link #active()}
     * when {@code context} is non-null, falling back to {@link #active()} only when {@code null}.
     */
    public static TurboConfigState configOf(TurboServerContext context) {
        return forContext(context).config();
    }

    /**
     * Resolves the {@link TurboStatsCollector} for {@code context} without touching {@link #active()}
     * when {@code context} is non-null, falling back to {@link #active()} only when {@code null}.
     */
    public static TurboStatsCollector statsOf(TurboServerContext context) {
        return forContext(context).stats();
    }

    /**
     * Binds {@code context} as the active fallback context for the running server lifecycle.
     */
    public static void bindActive(TurboServerContext context) {
        Objects.requireNonNull(context, "context");
        ACTIVE_CONTEXT.set(context);
    }

    /**
     * Atomically unbinds {@code context} if it is currently active, replacing it with a fresh
     * detached default context without clobbering a concurrently bound server context.
     */
    public static void unbindActive(TurboServerContext context) {
        if (context != null && ACTIVE_CONTEXT.get() == context) {
            ACTIVE_CONTEXT.compareAndSet(context, new TurboServerContext());
        }
    }

    /**
     * Replaces the active context with a brand-new detached default context (primarily for tests).
     */
    public static TurboServerContext resetActiveForTests() {
        TurboServerContext fresh = new TurboServerContext();
        ACTIVE_CONTEXT.set(fresh);
        return fresh;
    }
}
