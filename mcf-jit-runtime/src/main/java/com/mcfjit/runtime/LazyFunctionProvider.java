package com.mcfjit.runtime;

import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.MacroParamSchema;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Lazy IR &amp; call-graph closure provider SPI for {@link TieredCallSiteRuntime} (ADR-4 &amp; ADR-7).
 * <p>
 * Enables zero-work {@code /reload}: cold functions are NEVER parsed, lowered, or compiled until
 * they cross {@link RuntimeConfig#tier1Threshold()}.
 */
public interface LazyFunctionProvider {

    /**
     * Fast pre-parse complexity estimate (e.g. raw source line count or IR op count) used on the
     * calling thread to decide sync vs async compilation WITHOUT parsing the function eagerly.
     *
     * @return non-negative estimated op count, or {@code -1} if {@code fnId} does not exist.
     */
    int estimateOpCount(ResourceId fnId);

    /** Returns {@code true} iff {@code fnId} exists in the current datapack generation. */
    default boolean functionExists(ResourceId fnId) {
        return estimateOpCount(fnId) >= 0;
    }

    /** Returns the ordered member function IDs for function tag {@code #tagId}. */
    List<ResourceId> resolveTagTargets(ResourceId tagId);

    /**
     * Lazily lifts {@code rootId} and its static call-graph closure into an unoptimized {@link IrPack}.
     * May be invoked either on the calling thread (for small sync functions) or on the background
     * {@code mcf-jit-compiler} daemon thread (for async mega-functions), so implementations MUST
     * rely only on immutable generation snapshots and the passed {@code objectiveKinds} snapshot.
     *
     * @return {@link Optional#empty()} if {@code rootId} is missing, {@link FunctionKind#DYNAMIC_MACRO},
     *         or does not match {@code expectMacro}.
     */
    Optional<IrPack> loadClosurePack(
            ResourceId rootId,
            boolean expectMacro,
            Map<String, ObjectiveKind> objectiveKinds
    );

    /**
     * Snapshots current scoreboard objective kinds strictly on the calling/server thread
     * immediately before synchronous compilation or async task submission.
     */
    default Map<String, ObjectiveKind> snapshotObjectiveKinds() {
        return Map.of();
    }

    /**
     * Validates structured macro arguments before invoking compiled macro bytecode.
     * Default checks non-null array with all required parameter slots non-null.
     */
    default boolean validateMacroArgs(List<MacroParamSchema> params, Object[] macroArgs) {
        if (macroArgs == null || macroArgs.length < params.size()) {
            return false;
        }
        for (int i = 0; i < params.size(); i++) {
            if (macroArgs[i] == null) {
                return false;
            }
        }
        return true;
    }

    /**
     * Wraps an in-memory {@link IrPack} as a {@link LazyFunctionProvider} (ideal for tests and mock harnesses).
     */
    static LazyFunctionProvider fromStaticPack(IrPack pack) {
        Objects.requireNonNull(pack, "pack");
        return new LazyFunctionProvider() {
            @Override
            public int estimateOpCount(ResourceId fnId) {
                IrFunction fn = pack.function(fnId);
                return fn == null ? -1 : fn.totalOpCount();
            }

            @Override
            public List<ResourceId> resolveTagTargets(ResourceId tagId) {
                return pack.tagTargets(tagId);
            }

            @Override
            public Optional<IrPack> loadClosurePack(
                    ResourceId rootId,
                    boolean expectMacro,
                    Map<String, ObjectiveKind> objectiveKinds
            ) {
                IrFunction fn = pack.function(rootId);
                if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                    return Optional.empty();
                }
                if ((fn.kind() == FunctionKind.STRUCTURED_MACRO) != expectMacro) {
                    return Optional.empty();
                }
                if (objectiveKinds == null || objectiveKinds.isEmpty()
                        || objectiveKinds.equals(pack.objectiveKinds())) {
                    return Optional.of(pack);
                }
                IrPack.Builder b = pack.toBuilder();
                for (var e : objectiveKinds.entrySet()) {
                    b.objectiveKind(e.getKey(), e.getValue());
                }
                return Optional.of(b.build());
            }

            @Override
            public Map<String, ObjectiveKind> snapshotObjectiveKinds() {
                return pack.objectiveKinds();
            }
        };
    }
}
