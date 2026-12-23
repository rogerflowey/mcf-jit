package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ValueType;

/**
 * Pure algebraic and constant folding utilities for Orthogonal IR v2 {@link Expr} trees.
 * <p>
 * Shared across Layer-1 passes ({@code Mem2RegAndDsePass}), Layer-2 CFG/SSA passes
 * ({@code CfgSccpPass}), and JVM bytecode emitters ({@code PredicateBytecodeCompiler},
 * {@code LegacyIrSplitter}) without coupling downstream layers to Layer-1 pass classes.
 */
public final class ExprFolder {

    private ExprFolder() {}

    public static Expr foldExpr(Expr expr) {
        if (expr == null) return null;
        Expr mapped = expr.mapChildren(ExprFolder::foldExpr);
        if (mapped instanceof Expr.Unary u) {
            if (u.op() == Expr.UnaryOp.NOT && u.operand() instanceof Expr.Unary inner && inner.op() == Expr.UnaryOp.NOT) {
                return inner.operand();
            }
            if (u.operand() instanceof Expr.Const c) {
                return switch (u.op()) {
                    case NOT -> Expr.Const.ofBool(!c.asBool());
                    case NEG -> u.type() == ValueType.DOUBLE ? Expr.Const.ofDouble(-c.asDouble())
                            : (u.type() == ValueType.FLOAT ? Expr.Const.ofFloat(-c.asFloat()) : Expr.Const.ofInt(-c.asInt()));
                    case FLOOR -> Expr.Const.ofDouble(Math.floor(c.asDouble()));
                    case TO_INT -> Expr.Const.ofInt(c.asInt());
                    case TO_DOUBLE -> Expr.Const.ofDouble(c.asDouble());
                    case TO_FLOAT -> Expr.Const.ofFloat(c.asFloat());
                    case SCALE -> Expr.Const.ofDouble(c.asDouble() * u.factor());
                    default -> u;
                };
            }
            return u;
        }
        if (mapped instanceof Expr.Binary b) return foldBinary(b);
        if (mapped instanceof Expr.InRange ir) {
            if (ir.value() instanceof Expr.Const c) {
                return Expr.Const.ofBool(ir.range().matches(c.asInt()));
            }
            return ir;
        }
        if (mapped instanceof Expr.LocalDir ld) {
            if (ld.lx() instanceof Expr.Const cx && ld.ly() instanceof Expr.Const cy && ld.lz() instanceof Expr.Const cz
                    && cx.asDouble() == 0.0 && cy.asDouble() == 0.0 && cz.asDouble() == 0.0) {
                return Expr.ZERO_DBL;
            }
            return ld;
        }
        if (mapped instanceof Expr.Query q) {
            if (q.desc().equals(OpRegistry.ANCHOR_EYE_OFFSET)
                    && q.args().size() == 1
                    && q.args().get(0) instanceof Expr.Const c && c.asInt() == 0) {
                return Expr.ZERO_DBL;
            }
            if (q.desc().equals(OpRegistry.DIM_COORD_SCALE)
                    && q.args().size() == 2
                    && q.args().get(0).equals(q.args().get(1))) {
                return Expr.Const.ofDouble(1.0);
            }
            return q;
        }
        return mapped;
    }

    private static Expr foldBinary(Expr.Binary b) {
        Expr l = b.lhs(), r = b.rhs();
        // Boolean identities (preserving observable LHS evaluation when LHS may have side effects like RNG!)
        if (b.op() == Expr.BinaryOp.AND) {
            if (l.equals(Expr.TRUE)) return r;
            if (r.equals(Expr.TRUE)) return l;
            if (l.equals(Expr.FALSE)) return Expr.FALSE;
            if (r.equals(Expr.FALSE) && !Expr.mayHaveSideEffects(l)) return Expr.FALSE;
        }
        if (b.op() == Expr.BinaryOp.OR) {
            if (l.equals(Expr.FALSE)) return r;
            if (r.equals(Expr.FALSE)) return l;
            if (l.equals(Expr.TRUE)) return Expr.TRUE;
            if (r.equals(Expr.TRUE) && !Expr.mayHaveSideEffects(l)) return Expr.TRUE;
        }

        // Algebraic identities (e.g. `x + 0.0 -> x` eliminates `positioned ~0 ~0 ~0`!)
        if (b.op() == Expr.BinaryOp.ADD || b.op() == Expr.BinaryOp.SUB) {
            if (r instanceof Expr.Const cr && isZeroConst(cr)) return l;
            if (b.op() == Expr.BinaryOp.ADD && l instanceof Expr.Const cl && isZeroConst(cl)) return r;
            // Reassociate `(x +/- c1) +/- c2 -> x + combined` (composes nested `positioned ~1 ~ ~` + `positioned ~2 ~ ~`!)
            // Guarded for finite IEEE-754 float/double offsets to prevent NaN/Infinity miscompilation;
            // 32-bit INT two's-complement arithmetic is unconditionally associative.
            if (r instanceof Expr.Const c2
                    && l instanceof Expr.Binary inner
                    && (inner.op() == Expr.BinaryOp.ADD || inner.op() == Expr.BinaryOp.SUB)
                    && inner.rhs() instanceof Expr.Const c1 && b.type() == inner.type()) {
                Expr.Const combined = combineAffineConsts(inner.op(), c1, b.op(), c2, b.type());
                if (combined != null) {
                    return foldBinary(new Expr.Binary(Expr.BinaryOp.ADD, inner.lhs(), combined, b.type()));
                }
            }
        }
        if (b.op() == Expr.BinaryOp.MUL) {
            if (r instanceof Expr.Const cr && isOneConst(cr)) return l;
            if (l instanceof Expr.Const cl && isOneConst(cl)) return r;
            if (r instanceof Expr.Const cr && isZeroConst(cr) && !Expr.mayHaveSideEffects(l)) return zeroFor(b.type());
            if (l instanceof Expr.Const cl && isZeroConst(cl) && !Expr.mayHaveSideEffects(r)) return zeroFor(b.type());
        }

        // Full constant folding
        if (l instanceof Expr.Const cl && r instanceof Expr.Const cr) {
            // === PREDICATE IR V2 ===
            if (b.op().isComparison()) {
                if (cl.type() == ValueType.STRING || cr.type() == ValueType.STRING) {
                    boolean eq = String.valueOf(cl.value()).equals(String.valueOf(cr.value()));
                    if (b.op() == Expr.BinaryOp.EQ) return Expr.Const.ofBool(eq);
                    if (b.op() == Expr.BinaryOp.NE) return Expr.Const.ofBool(!eq);
                }
                if (cl.type() == ValueType.DOUBLE || cr.type() == ValueType.DOUBLE) {
                    double x = cl.asDouble(), y = cr.asDouble();
                    return switch (b.op()) {
                        case EQ -> Expr.Const.ofBool(x == y);
                        case NE -> Expr.Const.ofBool(x != y);
                        case LT -> Expr.Const.ofBool(x < y);
                        case LE -> Expr.Const.ofBool(x <= y);
                        case GT -> Expr.Const.ofBool(x > y);
                        case GE -> Expr.Const.ofBool(x >= y);
                        default -> b;
                    };
                }
                if (cl.type() == ValueType.FLOAT || cr.type() == ValueType.FLOAT) {
                    float x = cl.asFloat(), y = cr.asFloat();
                    return switch (b.op()) {
                        case EQ -> Expr.Const.ofBool(x == y);
                        case NE -> Expr.Const.ofBool(x != y);
                        case LT -> Expr.Const.ofBool(x < y);
                        case LE -> Expr.Const.ofBool(x <= y);
                        case GT -> Expr.Const.ofBool(x > y);
                        case GE -> Expr.Const.ofBool(x >= y);
                        default -> b;
                    };
                }
            }
            if (b.op() == Expr.BinaryOp.EQ) {
                return Expr.Const.ofBool(cl.asInt() == cr.asInt());
            }
            if (b.op() == Expr.BinaryOp.NE) {
                return Expr.Const.ofBool(cl.asInt() != cr.asInt());
            }
            if (b.type() == ValueType.DOUBLE) {
                double x = cl.asDouble(), y = cr.asDouble();
                return switch (b.op()) {
                    case ADD -> Expr.Const.ofDouble(x + y);
                    case SUB -> Expr.Const.ofDouble(x - y);
                    case MUL -> Expr.Const.ofDouble(x * y);
                    case MIN -> Expr.Const.ofDouble(Math.min(x, y));
                    case MAX -> Expr.Const.ofDouble(Math.max(x, y));
                    default -> b;
                };
            }
            if (b.type() == ValueType.FLOAT) {
                float x = cl.asFloat(), y = cr.asFloat();
                return switch (b.op()) {
                    case ADD -> Expr.Const.ofFloat(x + y);
                    case SUB -> Expr.Const.ofFloat(x - y);
                    case MUL -> Expr.Const.ofFloat(x * y);
                    default -> b;
                };
            }
            int x = cl.asInt(), y = cr.asInt();
            return switch (b.op()) {
                case ADD -> Expr.Const.ofInt(x + y);
                case SUB -> Expr.Const.ofInt(x - y);
                case MUL -> Expr.Const.ofInt(x * y);
                case FLOOR_DIV -> y != 0 ? Expr.Const.ofInt(Math.floorDiv(x, y)) : b;
                case FLOOR_MOD -> y != 0 ? Expr.Const.ofInt(Math.floorMod(x, y)) : b;
                case MIN -> Expr.Const.ofInt(Math.min(x, y));
                case MAX -> Expr.Const.ofInt(Math.max(x, y));
                case BIT_AND -> Expr.Const.ofInt(x & y);
                case BIT_OR -> Expr.Const.ofInt(x | y);
                case LT -> Expr.Const.ofBool(x < y);
                case LE -> Expr.Const.ofBool(x <= y);
                case GT -> Expr.Const.ofBool(x > y);
                case GE -> Expr.Const.ofBool(x >= y);
                default -> b;
            };
        }
        return b;
    }

    public static Expr.Const combineAffineConsts(
            Expr.BinaryOp innerOp, Expr.Const c1, Expr.BinaryOp outerOp, Expr.Const c2, ValueType type
    ) {
        if (type == ValueType.INT) {
            int o1 = innerOp == Expr.BinaryOp.ADD ? c1.asInt() : -c1.asInt();
            int o2 = outerOp == Expr.BinaryOp.ADD ? c2.asInt() : -c2.asInt();
            return Expr.Const.ofInt(o1 + o2);
        }
        if (type == ValueType.DOUBLE) {
            double d1 = innerOp == Expr.BinaryOp.ADD ? c1.asDouble() : -c1.asDouble();
            double d2 = outerOp == Expr.BinaryOp.ADD ? c2.asDouble() : -c2.asDouble();
            double sum = d1 + d2;
            if (Double.isFinite(d1) && Double.isFinite(d2) && Double.isFinite(sum)) {
                return Expr.Const.ofDouble(sum);
            }
            return null;
        }
        if (type == ValueType.FLOAT) {
            float f1 = innerOp == Expr.BinaryOp.ADD ? c1.asFloat() : -c1.asFloat();
            float f2 = outerOp == Expr.BinaryOp.ADD ? c2.asFloat() : -c2.asFloat();
            float sum = f1 + f2;
            if (Float.isFinite(f1) && Float.isFinite(f2) && Float.isFinite(sum)) {
                return Expr.Const.ofFloat(sum);
            }
            return null;
        }
        return null;
    }

    private static boolean isZeroConst(Expr.Const c) {
        return switch (c.type()) {
            case INT -> c.asInt() == 0;
            case DOUBLE -> c.asDouble() == 0.0;
            case FLOAT -> c.asFloat() == 0.0f;
            default -> false;
        };
    }

    private static boolean isOneConst(Expr.Const c) {
        return switch (c.type()) {
            case INT -> c.asInt() == 1;
            case DOUBLE -> c.asDouble() == 1.0;
            case FLOAT -> c.asFloat() == 1.0f;
            default -> false;
        };
    }

    private static Expr zeroFor(ValueType t) {
        return switch (t) {
            case DOUBLE -> Expr.ZERO_DBL;
            case FLOAT -> Expr.ZERO_FLT;
            default -> Expr.ZERO_INT;
        };
    }
}
