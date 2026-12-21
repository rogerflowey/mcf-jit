package com.mcfjit.ir.model;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * NBT value expression used by {@code StorageOp}.
 */
public sealed interface NbtValueExpr permits
        NbtValueExpr.Literal,
        NbtValueExpr.FromStorage,
        NbtValueExpr.FromEntity,
        NbtValueExpr.FromBlock,
        NbtValueExpr.StringSlice,
        NbtValueExpr.MacroParam,
        NbtValueExpr.MacroTemplateCompound,
        NbtValueExpr.MacroTemplateList,
        NbtValueExpr.MacroTemplateTypedArray,
        NbtValueExpr.None {

    None NONE = new None();

    record Literal(NbtValue value) implements NbtValueExpr {
        public Literal { Objects.requireNonNull(value, "value"); }
    }

    record FromStorage(ResourceId ns, CompiledPath path) implements NbtValueExpr {
        public FromStorage {
            Objects.requireNonNull(ns, "ns");
            Objects.requireNonNull(path, "path");
        }
    }

    record FromEntity(EntityRef target, CompiledPath path) implements NbtValueExpr {
        public FromEntity {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(path, "path");
        }
    }

    // === VANILLA COMMAND COVERAGE ===
    record FromBlock(CoordExpr pos, CompiledPath path) implements NbtValueExpr {
        public FromBlock {
            Objects.requireNonNull(pos, "pos");
            Objects.requireNonNull(path, "path");
        }
    }

    record StringSlice(NbtValueExpr source, Expr start, Expr end) implements NbtValueExpr {
        public StringSlice {
            Objects.requireNonNull(source, "source");
        }
    }

    record MacroParam(String paramName, NumericType numericHint) implements NbtValueExpr {
        public MacroParam(String paramName) {
            this(paramName, null);
        }
        public MacroParam { Objects.requireNonNull(paramName, "paramName"); }
    }

    /** Dynamic compound entry whose key comes from a macro/hole parameter ({@code {$(k): val}}). */
    record DynamicEntry(String keyParamName, NbtValueExpr value) {
        public DynamicEntry {
            Objects.requireNonNull(keyParamName, "keyParamName");
            Objects.requireNonNull(value, "value");
        }
    }

    record MacroTemplateCompound(
            Map<String, NbtValueExpr> entries,
            List<DynamicEntry> dynamicEntries
    ) implements NbtValueExpr {
        public MacroTemplateCompound(Map<String, NbtValueExpr> entries) {
            this(entries, List.of());
        }

        public MacroTemplateCompound {
            entries = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(entries)));
            dynamicEntries = List.copyOf(Objects.requireNonNull(dynamicEntries, "dynamicEntries"));
        }

        public boolean hasDynamicKeys() {
            return !dynamicEntries.isEmpty();
        }
    }

    record MacroTemplateList(List<NbtValueExpr> elements) implements NbtValueExpr {
        public MacroTemplateList {
            elements = List.copyOf(Objects.requireNonNull(elements));
        }
    }

    /** Partially-static typed NBT array ({@code [B; ...]}, {@code [I; ...]}, {@code [L; ...]}). */
    record MacroTemplateTypedArray(char kind, List<NbtValueExpr> elements) implements NbtValueExpr {
        public MacroTemplateTypedArray {
            if (kind != 'B' && kind != 'I' && kind != 'L') {
                throw new IllegalArgumentException("Typed array kind must be 'B', 'I', or 'L', got: " + kind);
            }
            elements = List.copyOf(Objects.requireNonNull(elements));
        }
    }

    record None() implements NbtValueExpr {}
}
