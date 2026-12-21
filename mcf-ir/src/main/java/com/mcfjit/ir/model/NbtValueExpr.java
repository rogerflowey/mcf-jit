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

    record MacroTemplateCompound(Map<String, NbtValueExpr> entries) implements NbtValueExpr {
        public MacroTemplateCompound {
            entries = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(Objects.requireNonNull(entries)));
        }
    }

    record MacroTemplateList(List<NbtValueExpr> elements) implements NbtValueExpr {
        public MacroTemplateList {
            elements = List.copyOf(Objects.requireNonNull(elements));
        }
    }

    record None() implements NbtValueExpr {}
}
