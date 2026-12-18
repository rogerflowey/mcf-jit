package com.mcfjit.ir.model;

import java.util.Objects;

/**
 * Typed value expression for {@code EntityFieldWrite}, {@code ReturnOp}, and {@code CallParamMacro}.
 */
public sealed interface ValueExpr permits
        ValueExpr.IntConst,
        ValueExpr.DoubleConst,
        ValueExpr.BoolConst,
        ValueExpr.StringConst,
        ValueExpr.NbtConst,
        ValueExpr.Vec3Const,
        ValueExpr.Vec2Const,
        ValueExpr.ScoreVal,
        ValueExpr.LocalRef,
        ValueExpr.MacroParamRef,
        ValueExpr.MacroVec3,
        ValueExpr.StorageRead {

    record IntConst(int value) implements ValueExpr {}
    record DoubleConst(double value) implements ValueExpr {}
    record BoolConst(boolean value) implements ValueExpr {}
    record StringConst(String value) implements ValueExpr {
        public StringConst { Objects.requireNonNull(value, "value"); }
    }
    record NbtConst(NbtValue value) implements ValueExpr {
        public NbtConst { Objects.requireNonNull(value, "value"); }
    }
    record Vec3Const(double x, double y, double z) implements ValueExpr {}
    record Vec2Const(float yaw, float pitch) implements ValueExpr {}
    record ScoreVal(ScoreSlot slot, double scale) implements ValueExpr {
        public ScoreVal { Objects.requireNonNull(slot, "slot"); }
    }
    record LocalRef(int localId) implements ValueExpr {}
    record MacroParamRef(String paramName) implements ValueExpr {
        public MacroParamRef { Objects.requireNonNull(paramName, "paramName"); }
    }
    record MacroVec3(ValueExpr x, ValueExpr y, ValueExpr z) implements ValueExpr {
        public MacroVec3 {
            Objects.requireNonNull(x);
            Objects.requireNonNull(y);
            Objects.requireNonNull(z);
        }
    }
    record StorageRead(ResourceId ns, CompiledPath path, double scale) implements ValueExpr {
        public StorageRead {
            Objects.requireNonNull(ns);
            Objects.requireNonNull(path);
        }
    }
}
