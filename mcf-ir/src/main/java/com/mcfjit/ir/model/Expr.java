package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Unified composable expression tree for Orthogonal IR v2.
 * <p>
 * Unifies IR v1's {@code CondExpr}, {@code ValueExpr}, and {@code ScoreOperand} into a single
 * typed expression hierarchy so generic algebraic folding, value forwarding, LICM, and
 * {@code SwitchFormationPass} work uniformly across conditions, arithmetic, 5D context math,
 * and declarative queries.
 */
public sealed interface Expr permits
        Expr.Const,
        Expr.Load,
        Expr.HasState,
        Expr.MacroArg,
        Expr.Unary,
        Expr.Binary,
        Expr.InRange,
        Expr.LocalDir,
        Expr.Vec3,
        Expr.NbtTemplate,
        Expr.Query {

    ValueType type();

    enum UnaryOp {
        NOT,
        NEG,
        FLOOR,
        IS_NULL,
        NOT_NULL,
        TO_INT,
        TO_DOUBLE,
        TO_FLOAT,
        SCALE
    }

    enum BinaryOp {
        ADD,
        SUB,
        MUL,
        FLOOR_DIV,
        FLOOR_MOD,
        MIN,
        MAX,
        BIT_AND,
        BIT_OR,
        EQ,
        NE,
        LT,
        LE,
        GT,
        GE,
        AND,
        OR;

        public boolean isComparison() {
            return this == EQ || this == NE || this == LT || this == LE || this == GT || this == GE;
        }

        public boolean isLogical() {
            return this == AND || this == OR;
        }

        public boolean isCommutative() {
            return this == ADD || this == MUL || this == MIN || this == MAX
                    || this == BIT_AND || this == BIT_OR || this == EQ || this == NE;
        }

        public static BinaryOp fromCompareOp(CompareOp op) {
            return switch (op) {
                case LT -> LT;
                case LE -> LE;
                case EQ -> EQ;
                case GE -> GE;
                case GT -> GT;
            };
        }
    }

    Const TRUE  = new Const(Boolean.TRUE, ValueType.BOOL);
    Const FALSE = new Const(Boolean.FALSE, ValueType.BOOL);
    Const ZERO_INT = new Const(0, ValueType.INT);
    Const ONE_INT  = new Const(1, ValueType.INT);
    Const ZERO_DBL = new Const(0.0, ValueType.DOUBLE);
    Const ZERO_FLT = new Const(0.0f, ValueType.FLOAT);

    record Const(Object value, ValueType type) implements Expr {
        public Const {
            Objects.requireNonNull(type, "type");
        }

        public static Const ofInt(int v) {
            if (v == 0) return ZERO_INT;
            if (v == 1) return ONE_INT;
            return new Const(v, ValueType.INT);
        }

        public static Const ofDouble(double v) {
            return v == 0.0 ? ZERO_DBL : new Const(v, ValueType.DOUBLE);
        }

        public static Const ofFloat(float v) {
            return v == 0.0f ? ZERO_FLT : new Const(v, ValueType.FLOAT);
        }

        public static Const ofBool(boolean v) {
            return v ? TRUE : FALSE;
        }

        public static Const ofString(String s) {
            return new Const(Objects.requireNonNull(s, "s"), ValueType.STRING);
        }

        public static Const ofNbt(NbtValue v) {
            return new Const(Objects.requireNonNull(v, "v"), ValueType.NBT);
        }

        public static Const ofVec3(double x, double y, double z) {
            return new Const(new double[]{x, y, z}, ValueType.VEC3);
        }

        public static Const ofVec2(float yaw, float pitch) {
            return new Const(new float[]{yaw, pitch}, ValueType.VEC2);
        }

        public static Const ofObj(Object o) {
            return new Const(Objects.requireNonNull(o, "o"), ValueType.OBJECT);
        }

        public int asInt() {
            if (value instanceof Number n) return n.intValue();
            if (value instanceof Boolean b) return b ? 1 : 0;
            return Integer.parseInt(String.valueOf(value));
        }

        public double asDouble() {
            if (value instanceof Number n) return n.doubleValue();
            if (value instanceof Boolean b) return b ? 1.0 : 0.0;
            return Double.parseDouble(String.valueOf(value));
        }

        public float asFloat() {
            if (value instanceof Number n) return n.floatValue();
            return Float.parseFloat(String.valueOf(value));
        }

        public boolean asBool() {
            if (value instanceof Boolean b) return b;
            if (value instanceof Double d) return d != 0.0;
            if (value instanceof Float f) return f != 0.0f;
            if (value instanceof Long l) return l > 0L;
            if (value instanceof Number n) return n.intValue() > 0;
            return Boolean.parseBoolean(String.valueOf(value));
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof Const other)) return false;
            return this.type == other.type && valueEquals(this.value, other.value);
        }

        @Override
        public int hashCode() {
            return 31 * type.hashCode() + valueHashCode(value);
        }

        @Override
        public String toString() {
            return "Const[value=" + valueToString(value) + ", type=" + type + "]";
        }

        private static boolean valueEquals(Object a, Object b) {
            if (a == b) return true;
            if (a == null || b == null) return false;
            if (a instanceof double[] da && b instanceof double[] db) return Arrays.equals(da, db);
            if (a instanceof float[] fa && b instanceof float[] fb) return Arrays.equals(fa, fb);
            if (a instanceof int[] ia && b instanceof int[] ib) return Arrays.equals(ia, ib);
            if (a instanceof long[] la && b instanceof long[] lb) return Arrays.equals(la, lb);
            if (a instanceof byte[] ba && b instanceof byte[] bb) return Arrays.equals(ba, bb);
            if (a instanceof Object[] oa && b instanceof Object[] ob) return Arrays.deepEquals(oa, ob);
            return a.equals(b);
        }

        private static int valueHashCode(Object v) {
            if (v == null) return 0;
            if (v instanceof double[] da) return Arrays.hashCode(da);
            if (v instanceof float[] fa) return Arrays.hashCode(fa);
            if (v instanceof int[] ia) return Arrays.hashCode(ia);
            if (v instanceof long[] la) return Arrays.hashCode(la);
            if (v instanceof byte[] ba) return Arrays.hashCode(ba);
            if (v instanceof Object[] oa) return Arrays.deepHashCode(oa);
            return v.hashCode();
        }

        private static String valueToString(Object v) {
            if (v instanceof double[] da) return Arrays.toString(da);
            if (v instanceof float[] fa) return Arrays.toString(fa);
            if (v instanceof int[] ia) return Arrays.toString(ia);
            if (v instanceof long[] la) return Arrays.toString(la);
            if (v instanceof byte[] ba) return Arrays.toString(ba);
            if (v instanceof Object[] oa) return Arrays.deepToString(oa);
            return String.valueOf(v);
        }
    }

    /** Reads the current value of any {@link StateLoc} (Local, Ctx, Score, Storage, EntityField, ...). */
    record Load(StateLoc loc, ValueType type) implements Expr {
        public Load(StateLoc loc) {
            this(loc, loc.valueType());
        }
        public Load {
            Objects.requireNonNull(loc, "loc");
            Objects.requireNonNull(type, "type");
        }
    }

    /** Checks whether a {@link StateLoc} currently exists/is set (Score present, Storage path exists, EntityPath exists). */
    record HasState(StateLoc loc) implements Expr {
        public HasState { Objects.requireNonNull(loc, "loc"); }
        @Override public ValueType type() { return ValueType.BOOL; }
    }

    /** Reads a structured macro argument {@code $(name)}. */
    record MacroArg(String paramName, ValueType type) implements Expr {
        public MacroArg {
            Objects.requireNonNull(paramName, "paramName");
            Objects.requireNonNull(type, "type");
        }
    }

    record Unary(UnaryOp op, Expr operand, double factor, ValueType type) implements Expr {
        public Unary(UnaryOp op, Expr operand, ValueType type) {
            this(op, operand, 1.0, type);
        }
        public Unary {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(operand, "operand");
            Objects.requireNonNull(type, "type");
        }
    }

    record Binary(BinaryOp op, Expr lhs, Expr rhs, ValueType type) implements Expr {
        public Binary {
            Objects.requireNonNull(op, "op");
            Objects.requireNonNull(lhs, "lhs");
            Objects.requireNonNull(rhs, "rhs");
            Objects.requireNonNull(type, "type");
        }
    }

    /** Closed integer range test {@code value in [min..max]}. */
    record InRange(Expr value, ScoreRange range) implements Expr {
        public InRange {
            Objects.requireNonNull(value, "value");
            Objects.requireNonNull(range, "range");
        }
        @Override public ValueType type() { return ValueType.BOOL; }
    }

    /**
     * Pure Minecraft local-coordinate ({@code ^lx ^ly ^lz}) delta component for axis {@code 0=X, 1=Y, 2=Z}.
     * <p>
     * Because this is an ordinary pure {@link Expr}, generic {@code LicmPass} automatically hoists
     * rotation-invariant {@code Math.sin}/{@code Math.cos} local step vectors out of ANY {@code Loop}
     * without raycast-specific code in {@code Loop} or {@code McfBytecodeCompiler}!
     */
    record LocalDir(int axis, Expr yaw, Expr pitch, Expr lx, Expr ly, Expr lz) implements Expr {
        public LocalDir {
            if (axis < 0 || axis > 2) throw new IllegalArgumentException("LocalDir axis must be 0..2: " + axis);
            Objects.requireNonNull(yaw, "yaw");
            Objects.requireNonNull(pitch, "pitch");
            Objects.requireNonNull(lx, "lx");
            Objects.requireNonNull(ly, "ly");
            Objects.requireNonNull(lz, "lz");
        }
        @Override public ValueType type() { return ValueType.DOUBLE; }
    }

    /** Composed 3D vector expression (e.g. macro entity translation {@code [$(x),$(y),$(z)]}). */
    record Vec3(Expr x, Expr y, Expr z) implements Expr {
        public Vec3 {
            Objects.requireNonNull(x, "x");
            Objects.requireNonNull(y, "y");
            Objects.requireNonNull(z, "z");
        }
        @Override public ValueType type() { return ValueType.VEC3; }
    }

    /** Structured SNBT template / storage-copy expression. */
    record NbtTemplate(NbtValueExpr template) implements Expr {
        public NbtTemplate { Objects.requireNonNull(template, "template"); }
        @Override public ValueType type() { return ValueType.NBT; }
    }

    /** Declarative table-driven query or pure intrinsic backed by {@link OpRegistry}. */
    record Query(OpDesc desc, List<Expr> args) implements Expr {
        public Query {
            Objects.requireNonNull(desc, "desc");
            args = List.copyOf(Objects.requireNonNull(args, "args"));
        }
        @Override public ValueType type() { return desc.returnType(); }
    }

    // ---- Structural traversal & smart constructors ----

    default Expr mapChildren(UnaryOperator<Expr> fn) {
        return switch (this) {
            case Const ignored -> this;
            case Load ignored -> this;
            case HasState ignored -> this;
            case MacroArg ignored -> this;
            case NbtTemplate ignored -> this;
            case Unary u -> {
                Expr no = fn.apply(u.operand());
                yield no == u.operand() ? u : new Unary(u.op(), no, u.factor(), u.type());
            }
            case Binary b -> {
                Expr nl = fn.apply(b.lhs());
                Expr nr = fn.apply(b.rhs());
                yield (nl == b.lhs() && nr == b.rhs()) ? b : new Binary(b.op(), nl, nr, b.type());
            }
            case InRange ir -> {
                Expr nv = fn.apply(ir.value());
                yield nv == ir.value() ? ir : new InRange(nv, ir.range());
            }
            case LocalDir ld -> {
                Expr ny = fn.apply(ld.yaw()), np = fn.apply(ld.pitch());
                Expr nlx = fn.apply(ld.lx()), nly = fn.apply(ld.ly()), nlz = fn.apply(ld.lz());
                yield (ny == ld.yaw() && np == ld.pitch() && nlx == ld.lx() && nly == ld.ly() && nlz == ld.lz())
                        ? ld : new LocalDir(ld.axis(), ny, np, nlx, nly, nlz);
            }
            case Vec3 v -> {
                Expr nx = fn.apply(v.x()), ny = fn.apply(v.y()), nz = fn.apply(v.z());
                yield (nx == v.x() && ny == v.y() && nz == v.z()) ? v : new Vec3(nx, ny, nz);
            }
            case Query q -> {
                List<Expr> mapped = new ArrayList<>(q.args().size());
                boolean changed = false;
                for (Expr a : q.args()) {
                    Expr na = fn.apply(a);
                    if (na != a) changed = true;
                    mapped.add(na);
                }
                yield changed ? new Query(q.desc(), mapped) : q;
            }
        };
    }

    /**
     * Returns {@code true} if evaluating {@code expr} may have observable side effects
     * (such as advancing the world RNG, invoking fallback predicates, or running commands/functions).
     */
    static boolean mayHaveSideEffects(Expr expr) {
        if (expr == null) return false;
        return switch (expr) {
            case Const ignored -> false;
            case MacroArg ignored -> false;
            case Load ld -> !ld.loc().readEffect().isSideEffectFree();
            case HasState hs -> !hs.loc().readEffect().isSideEffectFree();
            case NbtTemplate nt -> !com.mcfjit.ir.analysis.EffectAnalyzer.analyzeNbtExpr(nt.template()).isSideEffectFree();
            case Unary u -> mayHaveSideEffects(u.operand());
            case Binary b -> mayHaveSideEffects(b.lhs()) || mayHaveSideEffects(b.rhs());
            case InRange ir -> mayHaveSideEffects(ir.value());
            case LocalDir ld -> mayHaveSideEffects(ld.yaw()) || mayHaveSideEffects(ld.pitch())
                    || mayHaveSideEffects(ld.lx()) || mayHaveSideEffects(ld.ly()) || mayHaveSideEffects(ld.lz());
            case Vec3 v -> mayHaveSideEffects(v.x()) || mayHaveSideEffects(v.y()) || mayHaveSideEffects(v.z());
            case Query q -> {
                OpDesc d = q.desc();
                if (d.isImpureRng()
                        || d.category() == OpDesc.OpCategory.ACTION
                        || d.category() == OpDesc.OpCategory.OPAQUE
                        || d.category() == OpDesc.OpCategory.MACRO_TEMPLATE
                        || d.name().equals("query.predicate_eval")
                        || d.name().equals("query.predicate_eval_inline")
                        || d.name().equals("query.call_function")) {
                    yield true;
                }
                if (!d.computeEffect(q.args(), null).isSideEffectFree()) {
                    yield true;
                }
                for (Expr a : q.args()) {
                    if (mayHaveSideEffects(a)) yield true;
                }
                yield false;
            }
        };
    }

    static Expr not(Expr e) {
        if (e.equals(TRUE)) return FALSE;
        if (e.equals(FALSE)) return TRUE;
        if (e instanceof Unary u && u.op() == UnaryOp.NOT) return u.operand();
        return new Unary(UnaryOp.NOT, e, ValueType.BOOL);
    }

    static Expr and(Expr a, Expr b) {
        if (a.equals(TRUE)) return b;
        if (b.equals(TRUE)) return a;
        if (a.equals(FALSE)) return FALSE;
        if (b.equals(FALSE) && !mayHaveSideEffects(a)) return FALSE;
        return new Binary(BinaryOp.AND, a, b, ValueType.BOOL);
    }

    static Expr or(Expr a, Expr b) {
        if (a.equals(FALSE)) return b;
        if (b.equals(FALSE)) return a;
        if (a.equals(TRUE)) return TRUE;
        if (b.equals(TRUE) && !mayHaveSideEffects(a)) return TRUE;
        return new Binary(BinaryOp.OR, a, b, ValueType.BOOL);
    }

    static Expr eq(Expr a, Expr b) {
        return new Binary(BinaryOp.EQ, a, b, ValueType.BOOL);
    }

    static Expr add(Expr a, Expr b, ValueType type) {
        return new Binary(BinaryOp.ADD, a, b, type);
    }

    static Expr sub(Expr a, Expr b, ValueType type) {
        return new Binary(BinaryOp.SUB, a, b, type);
    }

    static Expr mul(Expr a, Expr b, ValueType type) {
        return new Binary(BinaryOp.MUL, a, b, type);
    }

    /**
     * Canonical score-matches condition: {@code HasState(Score(slot)) && (Load(Score(slot)) == k or in range)}.
     */
    static Expr scoreMatches(ScoreSlot slot, ScoreRange range) {
        StateLoc.Score loc = new StateLoc.Score(slot);
        Expr load = new Load(loc, ValueType.INT);
        Expr check = (range.min() != null && range.min().equals(range.max()))
                ? eq(load, Const.ofInt(range.min()))
                : new InRange(load, range);
        return and(new HasState(loc), check);
    }
}
