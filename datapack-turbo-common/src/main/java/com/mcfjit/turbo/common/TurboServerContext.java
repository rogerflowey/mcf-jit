package com.mcfjit.turbo.common;

import java.util.Objects;

/**
 * Server-scoped runtime context encapsulating per-server {@link TurboConfigState} and
 * {@link TurboStatsCollector} (ADR-7).
 * <p>
 * Each {@code MinecraftServer} owns its own {@link TurboServerContext} instance. When a server
 * starts, it is bound as the active context via {@link #bindActive(TurboServerContext)}; when
 * it stops, {@link #close()} resets its transient stats and {@link #unbindActive(TurboServerContext)}
 * replaces the active pointer with a fresh detached context so singleplayer world switches never
 * leak feature toggles or counters across worlds.
 */
public final class TurboServerContext implements AutoCloseable {

    private static volatile TurboServerContext activeContext = new TurboServerContext();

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

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            stats.reset();
        }
        unbindActive(this);
    }

    /**
     * Returns the currently active {@link TurboServerContext}. Never returns {@code null}.
     */
    public static TurboServerContext active() {
        return activeContext;
    }

    /**
     * Binds {@code context} as the active context for the running server lifecycle.
     */
    public static void bindActive(TurboServerContext context) {
        Objects.requireNonNull(context, "context");
        activeContext = context;
    }

    /**
     * Unbinds {@code context} if it is currently active, replacing it with a fresh default context.
     */
    public static void unbindActive(TurboServerContext context) {
        if (activeContext == context) {
            activeContext = new TurboServerContext();
        }
    }

    /**
     * Replaces the active context with a brand-new detached default context (primarily for tests).
     */
    public static TurboServerContext resetActiveForTests() {
        TurboServerContext fresh = new TurboServerContext();
        activeContext = fresh;
        return fresh;
    }
}
