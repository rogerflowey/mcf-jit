package com.mcfjit.ir.model;

import java.util.List;
import java.util.Objects;

/**
 * Unified function call target descriptor for {@link IrOp.Call}.
 * Replaces IR v1's 4 separate call instructions ({@code CallDirect}, {@code CallTag},
 * {@code CallParamMacro}, {@code CallDynamicMacro}).
 */
public sealed interface Callee permits
        Callee.Direct,
        Callee.Tag,
        Callee.TagMacro,
        Callee.ParamMacro,
        Callee.DynamicMacro {

    ResourceId targetId();

    record Direct(ResourceId target) implements Callee {
        public Direct { Objects.requireNonNull(target, "target"); }
        @Override public ResourceId targetId() { return target; }
    }

    record Tag(ResourceId tagId) implements Callee {
        public Tag { Objects.requireNonNull(tagId, "tagId"); }
        @Override public ResourceId targetId() { return tagId; }
    }

    // === VANILLA COMMAND COVERAGE ===
    /** Function tag call with macro arguments ({@code function #ns:tag {...}} or {@code with storage/entity/block ...}). */
    record TagMacro(
            ResourceId tagId,
            List<String> boundArgNames,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            CoordExpr argBlockPos,
            CompiledPath argBlockPath
    ) implements Callee {
        public TagMacro {
            Objects.requireNonNull(tagId, "tagId");
            boundArgNames = List.copyOf(boundArgNames == null ? List.of() : boundArgNames);
        }
        @Override public ResourceId targetId() { return tagId; }
    }

    /**
     * Structured macro call: {@link IrOp.Call#args()} carries the evaluated argument expressions
     * corresponding positionally to {@code boundArgNames}, optionally backed by storage or entity NBT.
     */
    record ParamMacro(
            ResourceId target,
            List<String> boundArgNames,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath
    ) implements Callee {
        public ParamMacro {
            Objects.requireNonNull(target, "target");
            boundArgNames = List.copyOf(boundArgNames == null ? List.of() : boundArgNames);
        }
        @Override public ResourceId targetId() { return target; }
    }

    /**
     * Dynamic macro fallback call whose callee requires runtime string expansion + re-parsing.
     */
    record DynamicMacro(
            ResourceId target,
            List<String> inlineArgNames,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath
    ) implements Callee {
        public DynamicMacro {
            Objects.requireNonNull(target, "target");
            inlineArgNames = List.copyOf(inlineArgNames == null ? List.of() : inlineArgNames);
        }
        @Override public ResourceId targetId() { return target; }
    }
}
