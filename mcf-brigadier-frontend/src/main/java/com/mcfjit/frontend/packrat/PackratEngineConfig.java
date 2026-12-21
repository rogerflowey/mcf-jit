package com.mcfjit.frontend.packrat;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.jit.SpineIrBuilder;
import com.mcfjit.frontend.packrat.macro.ContextScopedMacroLine;
import com.mcfjit.frontend.packrat.macro.PolymorphicSpineCache;

/**
 * Immutable tuning and production-guardrail configuration for
 * {@link BrigadierIncrementalMacroEngine}.
 *
 * @param maxRedirectDepth        maximum recursive Brigadier redirect chain depth
 * @param promotionThreshold      minimum observations of a structural shape before Tier-4 promotion
 * @param maxShapesPerLine        maximum compiled polymorphic shapes retained per macro line &amp; scope
 * @param maxFrontierEntries      maximum invariant frontier memo entries per macro line &amp; scope
 * @param maxScopesPerLine        maximum permission-partitioned LRU scopes per macro line
 * @param maxSpineNodes           maximum IR nodes in a single extracted spine (protects C2 inlining)
 * @param maxGlobalCompiledSpines hard global cap on Tier-4 HiddenClasses compiled per engine instance
 *                                (0 or negative disables the cap)
 */
public record PackratEngineConfig(
        int maxRedirectDepth,
        int promotionThreshold,
        int maxShapesPerLine,
        int maxFrontierEntries,
        int maxScopesPerLine,
        int maxSpineNodes,
        int maxGlobalCompiledSpines
) {

    /** Default configuration tuned for fast unit tests and interactive evaluation (promotionThreshold=2). */
    public static final PackratEngineConfig DEFAULT = new PackratEngineConfig(
            CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH,
            PolymorphicSpineCache.DEFAULT_PROMOTION_THRESHOLD,
            PolymorphicSpineCache.DEFAULT_MAX_SHAPES,
            PolymorphicSpineCache.DEFAULT_MAX_FRONTIER_ENTRIES,
            ContextScopedMacroLine.DEFAULT_MAX_SCOPES,
            SpineIrBuilder.DEFAULT_MAX_SPINE_NODES,
            1024
    );

    /**
     * Production runtime configuration for live Minecraft servers: higher promotion threshold (8)
     * and bounded HiddenClass budget (1024 per reload generation) to avoid cold-macro Metaspace churn.
     */
    public static final PackratEngineConfig PRODUCTION = new PackratEngineConfig(
            CommandTrackedInput.DEFAULT_MAX_REDIRECT_DEPTH,
            8,
            PolymorphicSpineCache.DEFAULT_MAX_SHAPES,
            PolymorphicSpineCache.DEFAULT_MAX_FRONTIER_ENTRIES,
            ContextScopedMacroLine.DEFAULT_MAX_SCOPES,
            SpineIrBuilder.DEFAULT_MAX_SPINE_NODES,
            1024
    );

    public PackratEngineConfig {
        if (maxRedirectDepth < 0) {
            throw new IllegalArgumentException("maxRedirectDepth must be >= 0, got " + maxRedirectDepth);
        }
        if (promotionThreshold <= 0) {
            throw new IllegalArgumentException("promotionThreshold must be >= 1, got " + promotionThreshold);
        }
        if (maxShapesPerLine <= 0) {
            throw new IllegalArgumentException("maxShapesPerLine must be >= 1, got " + maxShapesPerLine);
        }
        if (maxFrontierEntries <= 0) {
            throw new IllegalArgumentException("maxFrontierEntries must be >= 1, got " + maxFrontierEntries);
        }
        if (maxScopesPerLine <= 0) {
            throw new IllegalArgumentException("maxScopesPerLine must be >= 1, got " + maxScopesPerLine);
        }
        if (maxSpineNodes <= 0) {
            throw new IllegalArgumentException("maxSpineNodes must be >= 1, got " + maxSpineNodes);
        }
    }

    public PackratEngineConfig withMaxRedirectDepth(int depth) {
        return new PackratEngineConfig(
                depth, promotionThreshold, maxShapesPerLine,
                maxFrontierEntries, maxScopesPerLine, maxSpineNodes, maxGlobalCompiledSpines
        );
    }

    public PackratEngineConfig withPromotionThreshold(int threshold) {
        return new PackratEngineConfig(
                maxRedirectDepth, threshold, maxShapesPerLine,
                maxFrontierEntries, maxScopesPerLine, maxSpineNodes, maxGlobalCompiledSpines
        );
    }

    public PackratEngineConfig withMaxGlobalCompiledSpines(int maxGlobal) {
        return new PackratEngineConfig(
                maxRedirectDepth, promotionThreshold, maxShapesPerLine,
                maxFrontierEntries, maxScopesPerLine, maxSpineNodes, maxGlobal
        );
    }
}
