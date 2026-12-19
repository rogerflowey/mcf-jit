package com.mcfjit.runtime;

import com.mcfjit.ir.model.ResourceId;

/**
 * Lifecycle, compilation, and failure observer SPI for {@link TieredCallSiteRuntime}.
 */
public interface CompilationListener {

    CompilationListener NOOP = new CompilationListener() {};

    default void onCompileStarted(ResourceId fnId, long generationId, boolean async) {}

    default void onCompileSucceeded(
            ResourceId fnId, long generationId, boolean async, long elapsedNanos, int bytecodeBytes, int methodCount
    ) {}

    default void onCompileFailed(ResourceId fnId, long generationId, boolean async, Throwable cause) {}

    default void onCompileDiscarded(ResourceId fnId, long generationId, String reason) {}

    default void onExecutionFailed(ResourceId fnId, long generationId, Throwable cause) {}

    default void onAssumptionInvalidated(long oldGenerationId, long newGenerationId, String reason) {}

    default void onReload(long oldGenerationId, long newGenerationId) {}
}
