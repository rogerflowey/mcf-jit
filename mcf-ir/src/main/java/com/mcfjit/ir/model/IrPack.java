package com.mcfjit.ir.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable datapack IR bundle containing all lifted functions, {@code #function_tag}s,
 * datapack predicates, and scoreboard objective metadata ({@code dummy} vs {@code criterion}).
 */
public final class IrPack {

    private final Map<ResourceId, IrFunction> functions;
    private final Map<ResourceId, List<ResourceId>> functionTags;
    private final Set<ResourceId> unresolvedFunctionTags;
    private final Map<ResourceId, PredExpr> predicates;
    private final Map<String, ObjectiveKind> objectiveKinds;

    public IrPack(
            Map<ResourceId, IrFunction> functions,
            Map<ResourceId, List<ResourceId>> functionTags,
            Map<ResourceId, PredExpr> predicates,
            Map<String, ObjectiveKind> objectiveKinds
    ) {
        this(functions, functionTags, Set.of(), predicates, objectiveKinds);
    }

    public IrPack(
            Map<ResourceId, IrFunction> functions,
            Map<ResourceId, List<ResourceId>> functionTags,
            Set<ResourceId> unresolvedFunctionTags,
            Map<ResourceId, PredExpr> predicates,
            Map<String, ObjectiveKind> objectiveKinds
    ) {
        this.functions = Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(functions)));
        Map<ResourceId, List<ResourceId>> tagCopy = new LinkedHashMap<>();
        if (functionTags != null) {
            for (var e : functionTags.entrySet()) {
                tagCopy.put(e.getKey(), List.copyOf(e.getValue()));
            }
        }
        this.functionTags = Collections.unmodifiableMap(tagCopy);
        this.unresolvedFunctionTags = unresolvedFunctionTags == null || unresolvedFunctionTags.isEmpty()
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(unresolvedFunctionTags));
        this.predicates = Collections.unmodifiableMap(new LinkedHashMap<>(predicates == null ? Map.of() : predicates));
        this.objectiveKinds = Collections.unmodifiableMap(new LinkedHashMap<>(objectiveKinds == null ? Map.of() : objectiveKinds));
    }

    public Map<ResourceId, IrFunction> functions() { return functions; }
    public Map<ResourceId, List<ResourceId>> functionTags() { return functionTags; }
    public Set<ResourceId> unresolvedFunctionTags() { return unresolvedFunctionTags; }
    public Map<ResourceId, PredExpr> predicates() { return predicates; }
    public Map<String, ObjectiveKind> objectiveKinds() { return objectiveKinds; }

    public IrFunction function(ResourceId id) {
        return functions.get(id);
    }

    public List<ResourceId> tagTargets(ResourceId tagId) {
        return functionTags.getOrDefault(tagId, List.of());
    }

    /** Returns {@code true} if {@code tagId} contains unresolved nested {@code #tag} references and cannot be devirtualized. */
    public boolean isTagUnresolved(ResourceId tagId) {
        return unresolvedFunctionTags.contains(tagId);
    }

    /**
     * Returns {@code true} iff {@code tagId} is explicitly present in this pack's resolved tag map
     * (including explicitly empty tags mapped to {@code List.of()}) and is NOT marked unresolved.
     * Absent external tags return {@code false} so passes and analyses fail closed instead of treating them as empty/pure!
     */
    public boolean isTagKnown(ResourceId tagId) {
        return functionTags.containsKey(tagId) && !unresolvedFunctionTags.contains(tagId);
    }

    public PredExpr predicate(ResourceId id) {
        return predicates.get(id);
    }

    /**
     * Sentinel key placed in {@code objectiveKinds} when the map represents an authoritative
     * snapshot of all existing server objectives (e.g., from {@code ServerScoreboard}).
     * When present, any objective absent from the map is treated as non-dummy (non-promotable)
     * so writes to missing objectives go through checked runtime setters.
     */
    public static final String AUTHORITATIVE_SNAPSHOT_KEY = "\0__mcfjit_authoritative__";

    public boolean isDummyObjective(String objective) {
        ObjectiveKind kind = objectiveKinds.get(objective);
        if (kind != null) {
            return kind == ObjectiveKind.DUMMY;
        }
        return !objectiveKinds.containsKey(AUTHORITATIVE_SNAPSHOT_KEY);
    }

    public IrPack withFunctions(Map<ResourceId, IrFunction> newFunctions) {
        return new IrPack(newFunctions, this.functionTags, this.unresolvedFunctionTags, this.predicates, this.objectiveKinds);
    }

    public Builder toBuilder() {
        Builder b = new Builder();
        b.functions.putAll(this.functions);
        for (var e : this.functionTags.entrySet()) {
            b.functionTags.put(e.getKey(), new java.util.ArrayList<>(e.getValue()));
        }
        b.unresolvedFunctionTags.addAll(this.unresolvedFunctionTags);
        b.predicates.putAll(this.predicates);
        b.objectiveKinds.putAll(this.objectiveKinds);
        return b;
    }

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private final Map<ResourceId, IrFunction> functions = new LinkedHashMap<>();
        private final Map<ResourceId, List<ResourceId>> functionTags = new LinkedHashMap<>();
        private final Set<ResourceId> unresolvedFunctionTags = new LinkedHashSet<>();
        private final Map<ResourceId, PredExpr> predicates = new LinkedHashMap<>();
        private final Map<String, ObjectiveKind> objectiveKinds = new LinkedHashMap<>();

        public Builder addFunction(IrFunction fn) {
            functions.put(fn.id(), fn);
            return this;
        }

        public Builder addFunctionTag(ResourceId tagId, List<ResourceId> targets) {
            functionTags.put(tagId, List.copyOf(targets));
            return this;
        }

        public Builder markTagUnresolved(ResourceId tagId) {
            unresolvedFunctionTags.add(tagId);
            return this;
        }

        public Builder addPredicate(ResourceId predId, PredExpr expr) {
            predicates.put(predId, expr);
            return this;
        }

        public Builder objectiveKind(String objective, ObjectiveKind kind) {
            objectiveKinds.put(objective, kind);
            return this;
        }

        public Builder criterionObjective(String objective) {
            objectiveKinds.put(objective, ObjectiveKind.CRITERION);
            return this;
        }

        public Builder dummyObjective(String objective) {
            objectiveKinds.put(objective, ObjectiveKind.DUMMY);
            return this;
        }

        public IrPack build() {
            return new IrPack(functions, functionTags, unresolvedFunctionTags, predicates, objectiveKinds);
        }
    }
}
