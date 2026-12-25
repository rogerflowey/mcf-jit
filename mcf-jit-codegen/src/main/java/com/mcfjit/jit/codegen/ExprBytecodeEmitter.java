package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.util.List;
import java.util.function.Function;

import static org.objectweb.asm.Opcodes.*;

/**
 * Shared unified unboxed {@link Expr} &amp; branch bytecode emitter used by BOTH
 * {@link McfBytecodeCompiler} and {@link PredicateBytecodeCompiler} (ADR-8).
 * <p>
 * Eliminates emitter duplication and drift across function and standalone predicate compilation:
 * <ul>
 *   <li>All runtime bridge invocations route through {@link RuntimeBridgeContract} and
 *       multi-owner {@link RuntimeAbiSpec#ownerFor}</li>
 *   <li>Cycle-free numeric coercions across {@code INT} / {@code FLOAT} / {@code DOUBLE}
 *       (including int-only {@code FLOOR_DIV}/{@code FLOOR_MOD}/{@code BIT_AND}/{@code BIT_OR}
 *       and {@code FLOAT MIN/MAX})</li>
 *   <li>Exact {@code Boolean.valueOf(Z)} boxing for {@link ValueType#BOOL} in {@link #emitExprAsObject}</li>
 *   <li>Compile-time decoded residual predicate leaves via {@link RuntimeBridgeContract#EVAL_DECODED_PREDICATE}</li>
 * </ul>
 */
public final class ExprBytecodeEmitter {

    /**
     * Maximum number of per-entry {@code MethodHandles.classDataAt} {@code ConstantDynamic} entries
     * before automatically switching to single-BSM indexed {@code Object[]} ({@code AALOAD}) access.
     */
    public static final int INDEXED_CONST_POOL_THRESHOLD = 2048;

    static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    static final Handle CLASS_DATA_ARRAY_BSM = new Handle(
            H_INVOKESTATIC,
            Type.getInternalName(CallSiteBootstrap.class),
            "classDataArray",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;)[Ljava/lang/Object;",
            false
    );

    static final ConstantDynamic CLASS_DATA_ARRAY_CONDY = new ConstantDynamic(
            "_",
            "[Ljava/lang/Object;",
            CLASS_DATA_ARRAY_BSM
    );

    private ExprBytecodeEmitter() {}

    // ---- Short-Circuiting Branch & Count Emission ----

    public static void emitCondCountOntoStack(EmitTargetContext c, Expr cond) {
        if (cond instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
            Label isZero = new Label(), done = new Label();
            emitCondCountOntoStack(c, u.operand());
            c.mv().visitJumpInsn(IFEQ, isZero);
            c.mv().visitInsn(ICONST_0);
            c.mv().visitJumpInsn(GOTO, done);
            c.mv().visitLabel(isZero);
            c.mv().visitInsn(ICONST_1);
            c.mv().visitLabel(done);
            return;
        }
        if (cond != null && cond.type() == ValueType.INT) {
            emitExprAsInt(c, cond);
            return;
        }
        Label t = new Label(), f = new Label(), done = new Label();
        emitBranchOnExpr(c, cond, t, f);
        c.mv().visitLabel(t);
        c.mv().visitInsn(ICONST_1);
        c.mv().visitJumpInsn(GOTO, done);
        c.mv().visitLabel(f);
        c.mv().visitInsn(ICONST_0);
        c.mv().visitLabel(done);
    }

    public static void emitBranchOnExpr(EmitTargetContext c, Expr expr, Label onTrue, Label onFalse) {
        MethodVisitor mv = c.mv();
        if (expr == null) {
            mv.visitJumpInsn(GOTO, onFalse);
            return;
        }
        if (expr instanceof Expr.Const con) {
            mv.visitJumpInsn(GOTO, con.asBool() ? onTrue : onFalse);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
            emitBranchOnExpr(c, u.operand(), onFalse, onTrue);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT_NULL) {
            emitExprToType(c, u.operand(), ValueType.OBJECT);
            mv.visitJumpInsn(IFNONNULL, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.IS_NULL) {
            emitExprToType(c, u.operand(), ValueType.OBJECT);
            mv.visitJumpInsn(IFNULL, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.AND) {
            Label next = new Label();
            emitBranchOnExpr(c, b.lhs(), next, onFalse);
            mv.visitLabel(next);
            emitBranchOnExpr(c, b.rhs(), onTrue, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.OR) {
            Label next = new Label();
            emitBranchOnExpr(c, b.lhs(), onTrue, next);
            mv.visitLabel(next);
            emitBranchOnExpr(c, b.rhs(), onTrue, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op().isComparison()) {
            if (b.lhs().type() == ValueType.STRING || b.rhs().type() == ValueType.STRING) {
                emitExprAsString(c, b.lhs());
                emitExprAsString(c, b.rhs());
                mv.visitMethodInsn(INVOKESTATIC, "java/util/Objects", "equals",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(b.op() == Expr.BinaryOp.EQ ? IFNE : IFEQ, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            } else if (b.lhs().type() == ValueType.LEVEL || b.rhs().type() == ValueType.LEVEL
                    || b.lhs().type() == ValueType.ENTITY || b.rhs().type() == ValueType.ENTITY
                    || b.lhs().type() == ValueType.OBJECT || b.rhs().type() == ValueType.OBJECT
                    || b.lhs().type() == ValueType.NBT || b.rhs().type() == ValueType.NBT) {
                emitExprAsObject(c, b.lhs());
                emitExprAsObject(c, b.rhs());
                mv.visitMethodInsn(INVOKESTATIC, "java/util/Objects", "equals",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(b.op() == Expr.BinaryOp.EQ ? IFNE : IFEQ, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            } else if (b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                emitExprAsDouble(c, b.lhs());
                emitExprAsDouble(c, b.rhs());
                emitFloatingCmpBranch(mv, b.op(), true, onTrue, onFalse);
            } else if (b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                emitExprAsFloat(c, b.lhs());
                emitExprAsFloat(c, b.rhs());
                emitFloatingCmpBranch(mv, b.op(), false, onTrue, onFalse);
            } else {
                emitExprAsInt(c, b.lhs());
                emitExprAsInt(c, b.rhs());
                int op = switch (b.op()) {
                    case EQ -> IF_ICMPEQ;
                    case NE -> IF_ICMPNE;
                    case LT -> IF_ICMPLT;
                    case LE -> IF_ICMPLE;
                    case GT -> IF_ICMPGT;
                    case GE -> IF_ICMPGE;
                    default -> IF_ICMPEQ;
                };
                mv.visitJumpInsn(op, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
        } else if (expr instanceof Expr.InRange ir) {
            Integer min = ir.range().min();
            Integer max = ir.range().max();
            if (min == null && max == null) {
                emitExprAsInt(c, ir.value());
                mv.visitInsn(POP);
                mv.visitJumpInsn(GOTO, onTrue);
            } else if (min != null && min.equals(max)) {
                emitExprAsInt(c, ir.value());
                pushInt(mv, min);
                mv.visitJumpInsn(IF_ICMPEQ, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            } else if (min == null) {
                emitExprAsInt(c, ir.value());
                pushInt(mv, max);
                mv.visitJumpInsn(IF_ICMPGT, onFalse);
                mv.visitJumpInsn(GOTO, onTrue);
            } else if (max == null) {
                emitExprAsInt(c, ir.value());
                pushInt(mv, min);
                mv.visitJumpInsn(IF_ICMPLT, onFalse);
                mv.visitJumpInsn(GOTO, onTrue);
            } else {
                int tmp = c.scratchIntSlot();
                emitExprAsInt(c, ir.value());
                mv.visitVarInsn(ISTORE, tmp);
                mv.visitVarInsn(ILOAD, tmp);
                pushInt(mv, min);
                mv.visitJumpInsn(IF_ICMPLT, onFalse);
                mv.visitVarInsn(ILOAD, tmp);
                pushInt(mv, max);
                mv.visitJumpInsn(IF_ICMPGT, onFalse);
                mv.visitJumpInsn(GOTO, onTrue);
            }
        } else if (expr instanceof Expr.HasState hs) {
            if (hs.loc() instanceof StateLoc.Score sc) {
                int pIdx = c.promotedIndexOf(sc.slot());
                if (pIdx >= 0 && c.presentMaskSlot() >= 0) {
                    mv.visitVarInsn(LLOAD, c.presentMaskSlot());
                    mv.visitLdcInsn(1L << pIdx);
                    mv.visitInsn(LAND);
                    mv.visitInsn(LCONST_0);
                    mv.visitInsn(LCMP);
                    mv.visitJumpInsn(IFNE, onTrue);
                    mv.visitJumpInsn(GOTO, onFalse);
                    return;
                }
            }
            emitHasStateOntoStack(c, hs.loc());
            mv.visitJumpInsn(IFNE, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Query q) {
            if (q.desc().equals(OpRegistry.ENTITY_COUNT) && !q.args().isEmpty()) {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                mv.visitVarInsn(ALOAD, c.executorSlot());
                mv.visitVarInsn(DLOAD, c.xSlot());
                mv.visitVarInsn(DLOAD, c.ySlot());
                mv.visitVarInsn(DLOAD, c.zSlot());
                Expr arg0 = q.args().get(0);
                Object payload = (arg0 instanceof Expr.Const con) ? con.value() : arg0;
                emitConst(c, c.pool().add(payload), "Ljava/lang/Object;");
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.HAS_ANY_ENTITY);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
                return;
            }
            emitGenericOpDescCall(c, q.desc(), q.args());
            switch (q.type()) {
                case INT -> { mv.visitJumpInsn(IFGT, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case BOOL -> { mv.visitJumpInsn(IFNE, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitInsn(FCMPL); mv.visitJumpInsn(IFNE, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitInsn(DCMPL); mv.visitJumpInsn(IFNE, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
                case VOID -> mv.visitJumpInsn(GOTO, onFalse);
                default -> { mv.visitJumpInsn(IFNONNULL, onTrue); mv.visitJumpInsn(GOTO, onFalse); }
            }
        } else if (expr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l && ld.type() == ValueType.INT) {
            EmitTargetContext.LocalSlot info = c.irLocal(l.id());
            if (info != null && info.type() == ValueType.INT) {
                mv.visitVarInsn(ILOAD, info.jvmSlot());
                mv.visitJumpInsn(IFGT, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
                return;
            }
            mv.visitJumpInsn(GOTO, onFalse);
        } else {
            emitExprAsBool(c, expr);
            mv.visitJumpInsn(IFNE, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        }
    }

    private static void emitFloatingCmpBranch(
            MethodVisitor mv, Expr.BinaryOp op, boolean isDouble, Label onTrue, Label onFalse
    ) {
        int cmpInsn = switch (op) {
            case LT, LE -> isDouble ? DCMPG : FCMPG; // NaN yields +1 -> branch not taken
            default -> isDouble ? DCMPL : FCMPL;     // NaN yields -1 -> EQ/GT/GE not taken, NE taken
        };
        int jmp = switch (op) {
            case EQ -> IFEQ;
            case NE -> IFNE;
            case LT -> IFLT;
            case LE -> IFLE;
            case GT -> IFGT;
            case GE -> IFGE;
            default -> IFEQ;
        };
        mv.visitInsn(cmpInsn);
        mv.visitJumpInsn(jmp, onTrue);
        mv.visitJumpInsn(GOTO, onFalse);
    }

    // ---- Generic Table-Driven OpDesc Call Emission (Multi-Owner RuntimeBridgeContract) ----

    public static void emitGenericOpDescCall(EmitTargetContext c, OpDesc desc, List<Expr> args) {
        MethodVisitor mv = c.mv();
        RuntimeAbiSpec abi = c.abi();

        // Inline / decoded residual predicate specialization (ADR-8)
        if (desc == OpRegistry.PREDICATE_EVAL_INLINE && args.size() == 1 && args.get(0) instanceof Expr.Const con) {
            Object val = con.value();
            if (val instanceof String leafJson) {
                Function<String, Object> decoder = c.residualPredicateDecoder();
                Object decoded = decoder != null ? decoder.apply(leafJson) : null;
                if (decoded != null) {
                    emitEvalDecodedPredicateCall(c, decoded);
                    return;
                }
                mv.visitVarInsn(ALOAD, c.stateSlot());
                mv.visitVarInsn(ALOAD, c.levelSlot());
                mv.visitVarInsn(ALOAD, c.executorSlot());
                mv.visitVarInsn(DLOAD, c.xSlot());
                mv.visitVarInsn(DLOAD, c.ySlot());
                mv.visitVarInsn(DLOAD, c.zSlot());
                emitConst(c, c.pool().add(new PredicateCacheSlot(leafJson)), "Ljava/lang/Object;");
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.EVAL_PREDICATE_INLINE_SLOT);
                return;
            } else if (val != null && !(val instanceof PredicateCacheSlot)) {
                emitEvalDecodedPredicateCall(c, val);
                return;
            }
        }

        // Compile-time pre-decoded residual predicate leaf (ADR-8: FrontendOps.PRED_RESIDUAL_COND)
        if ("pred.residual_condition".equals(desc.name())
                && args.size() == 1
                && args.get(0) instanceof Expr.Const con && con.value() != null) {
            emitEvalDecodedPredicateCall(c, con.value());
            return;
        }

        // Named predicate inline-cache specialization
        if (desc == OpRegistry.PREDICATE_EVAL
                && args.size() == 1
                && args.get(0) instanceof Expr.Const con && con.value() instanceof ResourceId predId) {
            mv.visitVarInsn(ALOAD, c.stateSlot());
            mv.visitVarInsn(ALOAD, c.levelSlot());
            mv.visitVarInsn(ALOAD, c.executorSlot());
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
            emitConst(c, c.pool().add(new PredicateCacheSlot(predId)), "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.EVAL_PREDICATE_BY_ID_SLOT);
            return;
        }

        // Direct-linked ObjectiveRef specialization for score_matches_check & score_compare_check
        if (desc == OpRegistry.SCORE_MATCHES_CHECK
                && args.size() == 3
                && args.get(1) instanceof Expr.Const objCon && objCon.value() instanceof String objName) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            mv.visitVarInsn(ALOAD, c.executorSlot());
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
            Object holderPayload = (args.get(0) instanceof Expr.Const hc) ? hc.value() : args.get(0);
            if (holderPayload == null) mv.visitInsn(ACONST_NULL);
            else emitConst(c, c.pool().add(holderPayload), "Ljava/lang/Object;");
            emitObjectiveRef(c, objName);
            Object rangePayload = (args.get(2) instanceof Expr.Const rc) ? rc.value() : args.get(2);
            if (rangePayload == null) mv.visitInsn(ACONST_NULL);
            else emitConst(c, c.pool().add(rangePayload), "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.CHECK_SCORE_MATCHES_SLOT);
            return;
        }
        if (desc == OpRegistry.SCORE_COMPARE_CHECK
                && args.size() == 5
                && args.get(1) instanceof Expr.Const lObjCon && lObjCon.value() instanceof String lObjName
                && args.get(4) instanceof Expr.Const rObjCon && rObjCon.value() instanceof String rObjName) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            mv.visitVarInsn(ALOAD, c.executorSlot());
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
            Object lHolderPayload = (args.get(0) instanceof Expr.Const lhc) ? lhc.value() : args.get(0);
            if (lHolderPayload == null) mv.visitInsn(ACONST_NULL);
            else emitConst(c, c.pool().add(lHolderPayload), "Ljava/lang/Object;");
            emitObjectiveRef(c, lObjName);
            emitExprAsInt(c, args.get(2));
            Object rHolderPayload = (args.get(3) instanceof Expr.Const rhc) ? rhc.value() : args.get(3);
            if (rHolderPayload == null) mv.visitInsn(ACONST_NULL);
            else emitConst(c, c.pool().add(rHolderPayload), "Ljava/lang/Object;");
            emitObjectiveRef(c, rObjName);
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.CHECK_SCORE_COMPARE_SLOT);
            return;
        }

        // Link-time SlotRange + ItemPredicate binding for execute if/unless items
        if (desc == OpRegistry.ITEMS_MATCH_ENTITY
                && args.size() == 3
                && args.get(0) instanceof Expr.Const cRef && cRef.value() instanceof EntityRef ref
                && args.get(1) instanceof Expr.Const cSlot && cSlot.value() instanceof String slotSpec
                && args.get(2) instanceof Expr.Const cPred && cPred.value() instanceof String itemPred) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            mv.visitVarInsn(ALOAD, c.executorSlot());
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
            emitConst(c, c.pool().add(new ItemCheckSpec(ref, slotSpec, itemPred)), "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.CHECK_ENTITY_ITEMS_SLOT);
            return;
        }
        if (desc == OpRegistry.ITEMS_MATCH_BLOCK
                && args.size() == 5
                && args.get(3) instanceof Expr.Const cSlot && cSlot.value() instanceof String slotSpec
                && args.get(4) instanceof Expr.Const cPred && cPred.value() instanceof String itemPred) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            emitExprAsDouble(c, args.get(0));
            emitExprAsDouble(c, args.get(1));
            emitExprAsDouble(c, args.get(2));
            emitConst(c, c.pool().add(new ItemCheckSpec(null, slotSpec, itemPred)), "Ljava/lang/Object;");
            RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.CHECK_BLOCK_ITEMS_SLOT);
            return;
        }

        if (desc.needsState()) mv.visitVarInsn(ALOAD, c.stateSlot());
        if (desc.needsLevel()) mv.visitVarInsn(ALOAD, c.levelSlot());
        if (desc.needsExecutor()) mv.visitVarInsn(ALOAD, c.executorSlot());
        if (desc.needsPos()) {
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
        }

        List<OpDesc.ArgKind> kinds = desc.argKinds();
        for (int i = 0; i < kinds.size(); i++) {
            Expr arg = args.get(i);
            switch (kinds.get(i)) {
                case INT -> emitExprAsInt(c, arg);
                case DOUBLE -> emitExprAsDouble(c, arg);
                case FLOAT -> emitExprAsFloat(c, arg);
                case BOOL -> emitExprAsBool(c, arg);
                case STRING -> emitExprAsString(c, arg);
                case ENTITY -> emitExprToType(c, arg, ValueType.ENTITY);
                case LEVEL -> emitExprAsLevel(c, arg);
                case OBJECT -> emitExprAsObject(c, arg);
                case CONST_OBJ -> {
                    Object payload = (arg instanceof Expr.Const con) ? con.value() : arg;
                    if (payload == null) mv.visitInsn(ACONST_NULL);
                    else if (payload instanceof String s) emitStringConst(c, s);
                    else emitConst(c, c.pool().add(payload), "Ljava/lang/Object;");
                }
            }
        }

        if (desc.needsMacroContext()) {
            emitMacroArgsOrNull(c, FusedMacroBytecodeCompiler.opDescCallNeedsMacroArray(desc, args));
            emitParamNamesOrEmpty(c);
        }

        RuntimeBridgeContract.emitOpCall(mv, abi, desc);
    }

    static void emitParamNamesOrEmpty(EmitTargetContext c) {
        int pCid = c.paramNamesConstId();
        if (pCid >= 0) {
            emitConst(c, pCid, "Ljava/lang/Object;");
        } else {
            emitConst(c, c.pool().add(List.of()), "Ljava/lang/Object;");
        }
    }

    /** Emits a call to {@link RuntimeBridgeContract#EVAL_DECODED_PREDICATE} with {@code decodedCondition} stored in {@code classData}. */
    public static void emitEvalDecodedPredicateCall(EmitTargetContext c, Object decodedCondition) {
        MethodVisitor mv = c.mv();
        mv.visitVarInsn(ALOAD, c.stateSlot());
        mv.visitVarInsn(ALOAD, c.levelSlot());
        mv.visitVarInsn(ALOAD, c.executorSlot());
        mv.visitVarInsn(DLOAD, c.xSlot());
        mv.visitVarInsn(DLOAD, c.ySlot());
        mv.visitVarInsn(DLOAD, c.zSlot());
        emitConst(c, c.pool().addUnique(decodedCondition), "Ljava/lang/Object;");
        RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.EVAL_DECODED_PREDICATE);
    }

    // ---- Typed Unboxed Expression Emitters ----

    public static void emitExprToType(EmitTargetContext c, Expr expr, ValueType targetType) {
        switch (targetType) {
            case INT -> emitExprAsInt(c, expr);
            case DOUBLE -> emitExprAsDouble(c, expr);
            case FLOAT -> emitExprAsFloat(c, expr);
            case BOOL -> emitExprAsBool(c, expr);
            case STRING -> emitExprAsString(c, expr);
            case ENTITY -> emitExprAsEntity(c, expr);
            case LEVEL -> emitExprAsLevel(c, expr);
            default -> emitExprAsObject(c, expr);
        }
    }

    public static void convertStackType(MethodVisitor mv, ValueType from, ValueType to) {
        if (from == to) return;
        if (from == ValueType.VOID) {
            switch (to) {
                case INT, BOOL -> mv.visitInsn(ICONST_0);
                case DOUBLE -> mv.visitInsn(DCONST_0);
                case FLOAT -> mv.visitInsn(FCONST_0);
                default -> mv.visitInsn(ACONST_NULL);
            }
            return;
        }
        switch (to) {
            case INT -> {
                switch (from) {
                    case INT, BOOL -> {}
                    case FLOAT -> mv.visitInsn(F2I);
                    case DOUBLE -> mv.visitInsn(D2I);
                    default -> { mv.visitInsn(POP); mv.visitInsn(ICONST_0); }
                }
            }
            case FLOAT -> {
                switch (from) {
                    case FLOAT -> {}
                    case INT, BOOL -> mv.visitInsn(I2F);
                    case DOUBLE -> mv.visitInsn(D2F);
                    default -> { mv.visitInsn(POP); mv.visitInsn(FCONST_0); }
                }
            }
            case DOUBLE -> {
                switch (from) {
                    case DOUBLE -> {}
                    case INT, BOOL -> mv.visitInsn(I2D);
                    case FLOAT -> mv.visitInsn(F2D);
                    default -> { mv.visitInsn(POP); mv.visitInsn(DCONST_0); }
                }
            }
            case BOOL -> {
                switch (from) {
                    case BOOL -> {}
                    case INT -> {
                        Label t = new Label(), done = new Label();
                        mv.visitJumpInsn(IFNE, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                    case FLOAT -> {
                        Label t = new Label(), done = new Label();
                        mv.visitInsn(FCONST_0); mv.visitInsn(FCMPL);
                        mv.visitJumpInsn(IFNE, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                    case DOUBLE -> {
                        Label t = new Label(), done = new Label();
                        mv.visitInsn(DCONST_0); mv.visitInsn(DCMPL);
                        mv.visitJumpInsn(IFNE, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                    default -> {
                        Label t = new Label(), done = new Label();
                        mv.visitJumpInsn(IFNONNULL, t);
                        mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(t); mv.visitInsn(ICONST_1);
                        mv.visitLabel(done);
                    }
                }
            }
            default -> {}
        }
    }

    private static boolean isIntOnlyBinaryOp(Expr.BinaryOp op) {
        return op == Expr.BinaryOp.FLOOR_DIV
                || op == Expr.BinaryOp.FLOOR_MOD
                || op == Expr.BinaryOp.BIT_AND
                || op == Expr.BinaryOp.BIT_OR;
    }

    public static void emitExprAsInt(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr == null) { mv.visitInsn(ICONST_0); return; }
        if (expr instanceof Expr.Const con) {
            pushInt(mv, con.asInt());
        } else if (expr instanceof Expr.MacroArg ma) {
            int pIdx = c.paramIndex(ma.paramName());
            EmitTargetContext.LocalSlot unboxed = pIdx >= 0 ? c.unboxedMacroArg(pIdx) : null;
            if (unboxed != null) {
                switch (unboxed.type()) {
                    case INT, BOOL -> mv.visitVarInsn(ILOAD, unboxed.jvmSlot());
                    case DOUBLE -> { mv.visitVarInsn(DLOAD, unboxed.jvmSlot()); mv.visitInsn(D2I); }
                    case FLOAT -> { mv.visitVarInsn(FLOAD, unboxed.jvmSlot()); mv.visitInsn(F2I); }
                    default -> mv.visitInsn(ICONST_0);
                }
            } else {
                emitMacroArgsOrNull(c);
                pushInt(mv, pIdx);
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.MACRO_ARG_AS_INT);
            }
        } else if (expr instanceof Expr.Load ld) {
            emitLoadAsInt(c, ld.loc());
        } else if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc());
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> {
                    if (u.type() == ValueType.DOUBLE || u.operand().type() == ValueType.DOUBLE) {
                        emitExprAsDouble(c, u.operand()); mv.visitInsn(DNEG); mv.visitInsn(D2I);
                    } else if (u.type() == ValueType.FLOAT || u.operand().type() == ValueType.FLOAT) {
                        emitExprAsFloat(c, u.operand()); mv.visitInsn(FNEG); mv.visitInsn(F2I);
                    } else {
                        emitExprAsInt(c, u.operand()); mv.visitInsn(INEG);
                    }
                }
                case FLOOR, SCALE, TO_DOUBLE -> { emitExprAsDouble(c, u); mv.visitInsn(D2I); }
                case TO_FLOAT -> { emitExprAsFloat(c, u); mv.visitInsn(F2I); }
                case TO_INT -> {
                    if (u.operand().type() == ValueType.DOUBLE) { emitExprAsDouble(c, u.operand()); mv.visitInsn(D2I); }
                    else if (u.operand().type() == ValueType.FLOAT) { emitExprAsFloat(c, u.operand()); mv.visitInsn(F2I); }
                    else emitExprAsInt(c, u.operand());
                }
                default -> emitExprAsBool(c, expr);
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitExprAsBool(c, b);
            } else if (isIntOnlyBinaryOp(b.op())) {
                // Always evaluate integer-only ops directly as ints — breaks any Double/Float <-> Int recursion cycle!
                emitExprAsInt(c, b.lhs());
                emitExprAsInt(c, b.rhs());
                switch (b.op()) {
                    case FLOOR_DIV -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floorDiv", "(II)I", false);
                    case FLOOR_MOD -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floorMod", "(II)I", false);
                    case BIT_AND -> mv.visitInsn(IAND);
                    case BIT_OR -> mv.visitInsn(IOR);
                    default -> {}
                }
            } else if (b.type() == ValueType.DOUBLE || b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                emitExprAsDouble(c, b);
                mv.visitInsn(D2I);
            } else if (b.type() == ValueType.FLOAT || b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                emitExprAsFloat(c, b);
                mv.visitInsn(F2I);
            } else {
                emitExprAsInt(c, b.lhs());
                emitExprAsInt(c, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(IADD);
                    case SUB -> mv.visitInsn(ISUB);
                    case MUL -> mv.visitInsn(IMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
                    default -> mv.visitInsn(IADD);
                }
            }
        } else if (expr instanceof Expr.LocalDir ld) {
            emitLocalDirComponent(c, ld); mv.visitInsn(D2I);
        } else if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.INT);
        } else {
            emitExprAsBool(c, expr);
        }
    }

    public static void emitExprAsDouble(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr == null) { mv.visitInsn(DCONST_0); return; }
        if (expr instanceof Expr.Const con) {
            mv.visitLdcInsn(con.asDouble());
        } else if (expr instanceof Expr.MacroArg ma) {
            int pIdx = c.paramIndex(ma.paramName());
            EmitTargetContext.LocalSlot unboxed = pIdx >= 0 ? c.unboxedMacroArg(pIdx) : null;
            if (unboxed != null) {
                switch (unboxed.type()) {
                    case DOUBLE -> mv.visitVarInsn(DLOAD, unboxed.jvmSlot());
                    case FLOAT -> { mv.visitVarInsn(FLOAD, unboxed.jvmSlot()); mv.visitInsn(F2D); }
                    case INT, BOOL -> { mv.visitVarInsn(ILOAD, unboxed.jvmSlot()); mv.visitInsn(I2D); }
                    default -> mv.visitInsn(DCONST_0);
                }
            } else {
                emitMacroArgsOrNull(c);
                pushInt(mv, pIdx);
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.MACRO_ARG_AS_DOUBLE);
            }
        } else if (expr instanceof Expr.Load ld) {
            emitLoadAsDouble(c, ld.loc());
        } else if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc()); mv.visitInsn(I2D);
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> { emitExprAsDouble(c, u.operand()); mv.visitInsn(DNEG); }
                case FLOOR -> {
                    emitExprAsDouble(c, u.operand());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floor", "(D)D", false);
                }
                case SCALE -> {
                    emitExprAsDouble(c, u.operand());
                    mv.visitLdcInsn(u.factor());
                    mv.visitInsn(DMUL);
                }
                case TO_DOUBLE -> {
                    if (u.operand().type() == ValueType.INT || u.operand().type() == ValueType.BOOL) {
                        emitExprAsInt(c, u.operand()); mv.visitInsn(I2D);
                    } else if (u.operand().type() == ValueType.FLOAT) {
                        emitExprAsFloat(c, u.operand()); mv.visitInsn(F2D);
                    } else {
                        emitExprAsDouble(c, u.operand());
                    }
                }
                case TO_INT -> { emitExprAsInt(c, u); mv.visitInsn(I2D); }
                case TO_FLOAT -> { emitExprAsFloat(c, u); mv.visitInsn(F2D); }
                case NOT, IS_NULL, NOT_NULL -> { emitExprAsBool(c, u); mv.visitInsn(I2D); }
                default -> emitExprAsDouble(c, u.operand());
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitExprAsBool(c, b); mv.visitInsn(I2D);
            } else if (isIntOnlyBinaryOp(b.op())) {
                emitExprAsInt(c, b); mv.visitInsn(I2D);
            } else {
                emitExprAsDouble(c, b.lhs());
                emitExprAsDouble(c, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(DADD);
                    case SUB -> mv.visitInsn(DSUB);
                    case MUL -> mv.visitInsn(DMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(DD)D", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(DD)D", false);
                    default -> mv.visitInsn(DADD);
                }
            }
        } else if (expr instanceof Expr.LocalDir ld) {
            emitLocalDirComponent(c, ld);
        } else if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.DOUBLE);
        } else {
            emitExprAsInt(c, expr); mv.visitInsn(I2D);
        }
    }

    public static void emitExprAsFloat(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr == null) { mv.visitInsn(FCONST_0); return; }
        if (expr instanceof Expr.Const con) {
            mv.visitLdcInsn(con.asFloat());
        } else if (expr instanceof Expr.MacroArg ma) {
            int pIdx = c.paramIndex(ma.paramName());
            EmitTargetContext.LocalSlot unboxed = pIdx >= 0 ? c.unboxedMacroArg(pIdx) : null;
            if (unboxed != null) {
                switch (unboxed.type()) {
                    case FLOAT -> mv.visitVarInsn(FLOAD, unboxed.jvmSlot());
                    case DOUBLE -> { mv.visitVarInsn(DLOAD, unboxed.jvmSlot()); mv.visitInsn(D2F); }
                    case INT, BOOL -> { mv.visitVarInsn(ILOAD, unboxed.jvmSlot()); mv.visitInsn(I2F); }
                    default -> mv.visitInsn(FCONST_0);
                }
            } else {
                emitMacroArgsOrNull(c);
                pushInt(mv, pIdx);
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.MACRO_ARG_AS_FLOAT);
            }
        } else if (expr instanceof Expr.Load ld) {
            emitLoadAsFloat(c, ld.loc());
        } else if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc()); mv.visitInsn(I2F);
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> { emitExprAsFloat(c, u.operand()); mv.visitInsn(FNEG); }
                case TO_FLOAT -> {
                    if (u.operand().type() == ValueType.DOUBLE) { emitExprAsDouble(c, u.operand()); mv.visitInsn(D2F); }
                    else if (u.operand().type() == ValueType.INT || u.operand().type() == ValueType.BOOL) {
                        emitExprAsInt(c, u.operand()); mv.visitInsn(I2F);
                    } else {
                        emitExprAsFloat(c, u.operand());
                    }
                }
                case TO_INT -> { emitExprAsInt(c, u); mv.visitInsn(I2F); }
                case FLOOR, SCALE, TO_DOUBLE -> { emitExprAsDouble(c, u); mv.visitInsn(D2F); }
                case NOT, IS_NULL, NOT_NULL -> { emitExprAsBool(c, u); mv.visitInsn(I2F); }
                default -> emitExprAsFloat(c, u.operand());
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitExprAsBool(c, b); mv.visitInsn(I2F);
            } else if (isIntOnlyBinaryOp(b.op())) {
                emitExprAsInt(c, b); mv.visitInsn(I2F);
            } else if (b.type() == ValueType.DOUBLE || b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                emitExprAsDouble(c, b); mv.visitInsn(D2F);
            } else {
                emitExprAsFloat(c, b.lhs());
                emitExprAsFloat(c, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(FADD);
                    case SUB -> mv.visitInsn(FSUB);
                    case MUL -> mv.visitInsn(FMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(FF)F", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(FF)F", false);
                    default -> mv.visitInsn(FADD);
                }
            }
        } else if (expr instanceof Expr.LocalDir ld) {
            emitLocalDirComponent(c, ld); mv.visitInsn(D2F);
        } else if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.FLOAT);
        } else {
            emitExprAsDouble(c, expr); mv.visitInsn(D2F);
        }
    }

    private static boolean isDirectBranchExpr(Expr expr) {
        if (expr instanceof Expr.Unary u) {
            return u.op() == Expr.UnaryOp.NOT
                    || u.op() == Expr.UnaryOp.NOT_NULL
                    || u.op() == Expr.UnaryOp.IS_NULL;
        }
        if (expr instanceof Expr.Binary b) {
            return b.op().isLogical() || b.op().isComparison();
        }
        return expr instanceof Expr.InRange
                || expr instanceof Expr.HasState
                || expr instanceof Expr.Query;
    }

    public static void emitExprAsBool(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr == null) { mv.visitInsn(ICONST_0); return; }
        if (expr instanceof Expr.Const con) { mv.visitInsn(con.asBool() ? ICONST_1 : ICONST_0); return; }
        if (isDirectBranchExpr(expr)) {
            Label t = new Label(), f = new Label(), done = new Label();
            emitBranchOnExpr(c, expr, t, f);
            mv.visitLabel(t); mv.visitInsn(ICONST_1); mv.visitJumpInsn(GOTO, done);
            mv.visitLabel(f); mv.visitInsn(ICONST_0);
            mv.visitLabel(done);
            return;
        }
        if (expr instanceof Expr.Load ld) {
            StateLoc loc = ld.loc();
            if (loc instanceof StateLoc.Local l) {
                EmitTargetContext.LocalSlot info = c.irLocal(l.id());
                if (info == null) { mv.visitInsn(ICONST_0); return; }
                switch (info.type()) {
                    case BOOL -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); return; }
                    case INT -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); convertStackType(mv, ValueType.INT, ValueType.BOOL); return; }
                    case FLOAT -> { mv.visitVarInsn(FLOAD, info.jvmSlot()); convertStackType(mv, ValueType.FLOAT, ValueType.BOOL); return; }
                    case DOUBLE -> { mv.visitVarInsn(DLOAD, info.jvmSlot()); convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL); return; }
                    default -> { mv.visitVarInsn(ALOAD, info.jvmSlot()); convertStackType(mv, ValueType.OBJECT, ValueType.BOOL); return; }
                }
            }
            if (loc instanceof StateLoc.Ctx ctx) {
                switch (ctx.slot()) {
                    case EXECUTOR -> {
                        mv.visitVarInsn(ALOAD, c.executorSlot());
                        convertStackType(mv, ValueType.OBJECT, ValueType.BOOL);
                    }
                    case DIM -> {
                        mv.visitVarInsn(ALOAD, c.levelSlot());
                        convertStackType(mv, ValueType.OBJECT, ValueType.BOOL);
                    }
                    case X, Y, Z -> { emitLoadAsDouble(c, ctx); convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL); }
                    case YAW, PITCH -> { emitLoadAsFloat(c, ctx); convertStackType(mv, ValueType.FLOAT, ValueType.BOOL); }
                    case ANCHOR, FLAGS -> { emitLoadAsInt(c, ctx); convertStackType(mv, ValueType.INT, ValueType.BOOL); }
                }
                return;
            }
            if (loc instanceof StateLoc.EntityField ef) {
                switch (ef.field()) {
                    case POS_X, POS_Y, POS_Z -> { emitLoadAsDouble(c, ef); convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL); }
                    case ROT_YAW, ROT_PITCH -> { emitLoadAsFloat(c, ef); convertStackType(mv, ValueType.FLOAT, ValueType.BOOL); }
                    default -> { emitLoadAsInt(c, ef); convertStackType(mv, ValueType.INT, ValueType.BOOL); }
                }
                return;
            }
            emitLoadAsInt(c, loc);
            convertStackType(mv, ValueType.INT, ValueType.BOOL);
            return;
        }
        if (expr instanceof Expr.MacroArg ma) {
            switch (ma.type()) {
                case INT -> { emitExprAsInt(c, ma); convertStackType(mv, ValueType.INT, ValueType.BOOL); }
                case DOUBLE -> { emitExprAsDouble(c, ma); convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL); }
                case FLOAT -> { emitExprAsFloat(c, ma); convertStackType(mv, ValueType.FLOAT, ValueType.BOOL); }
                case BOOL -> emitMacroArgAsBool(c, ma);
                default -> { emitExprToType(c, ma, ma.type()); convertStackType(mv, ma.type(), ValueType.BOOL); }
            }
            return;
        }
        if (expr instanceof Expr.Unary u) {
            ValueType vt = (u.type() == ValueType.BOOL) ? ValueType.INT : u.type();
            emitExprToType(c, u, vt);
            convertStackType(mv, vt, ValueType.BOOL);
            return;
        }
        if (expr instanceof Expr.Binary b) {
            ValueType vt;
            if (isIntOnlyBinaryOp(b.op())) {
                vt = ValueType.INT;
            } else if (b.type() == ValueType.DOUBLE || b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                vt = ValueType.DOUBLE;
            } else if (b.type() == ValueType.FLOAT || b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                vt = ValueType.FLOAT;
            } else {
                vt = ValueType.INT;
            }
            emitExprToType(c, b, vt);
            convertStackType(mv, vt, ValueType.BOOL);
            return;
        }
        if (expr instanceof Expr.LocalDir ld) {
            emitExprAsDouble(c, ld);
            convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL);
            return;
        }
        ValueType vt = (expr.type() == ValueType.BOOL) ? ValueType.OBJECT : expr.type();
        emitExprToType(c, expr, vt);
        convertStackType(mv, vt, ValueType.BOOL);
    }

    private static void emitMacroArgAsBool(EmitTargetContext c, Expr.MacroArg ma) {
        MethodVisitor mv = c.mv();
        int pIdx = c.paramIndex(ma.paramName());
        EmitTargetContext.LocalSlot unboxed = pIdx >= 0 ? c.unboxedMacroArg(pIdx) : null;
        if (unboxed != null) {
            switch (unboxed.type()) {
                case BOOL -> mv.visitVarInsn(ILOAD, unboxed.jvmSlot());
                case INT -> { mv.visitVarInsn(ILOAD, unboxed.jvmSlot()); convertStackType(mv, ValueType.INT, ValueType.BOOL); }
                case DOUBLE -> { mv.visitVarInsn(DLOAD, unboxed.jvmSlot()); convertStackType(mv, ValueType.DOUBLE, ValueType.BOOL); }
                case FLOAT -> { mv.visitVarInsn(FLOAD, unboxed.jvmSlot()); convertStackType(mv, ValueType.FLOAT, ValueType.BOOL); }
                default -> { mv.visitVarInsn(ALOAD, unboxed.jvmSlot()); convertStackType(mv, ValueType.OBJECT, ValueType.BOOL); }
            }
            return;
        }
        if (c.macroArgsSlot() < 0 || pIdx < 0) {
            mv.visitInsn(ICONST_0);
            return;
        }
        Label isNull = new Label(), notBool = new Label(), notNum = new Label(), done = new Label();
        mv.visitVarInsn(ALOAD, c.macroArgsSlot());
        pushInt(mv, pIdx);
        mv.visitInsn(AALOAD);
        mv.visitInsn(DUP);
        mv.visitJumpInsn(IFNULL, isNull);
        mv.visitInsn(DUP);
        mv.visitTypeInsn(INSTANCEOF, "java/lang/Boolean");
        mv.visitJumpInsn(IFEQ, notBool);
        mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
        mv.visitJumpInsn(GOTO, done);

        mv.visitLabel(notBool);
        mv.visitInsn(DUP);
        mv.visitTypeInsn(INSTANCEOF, "java/lang/Number");
        mv.visitJumpInsn(IFEQ, notNum);
        mv.visitTypeInsn(CHECKCAST, "java/lang/Number");
        mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false);
        convertStackType(mv, ValueType.INT, ValueType.BOOL);
        mv.visitJumpInsn(GOTO, done);

        mv.visitLabel(notNum);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "parseBoolean", "(Ljava/lang/String;)Z", false);
        mv.visitJumpInsn(GOTO, done);

        mv.visitLabel(isNull);
        mv.visitInsn(POP);
        mv.visitInsn(ICONST_0);
        mv.visitLabel(done);
    }

    public static void emitExprAsString(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr == null) { mv.visitLdcInsn(""); return; }
        if (expr instanceof Expr.Const con) {
            emitStringConst(c, String.valueOf(con.value()));
            return;
        }
        if (expr instanceof Expr.MacroArg ma) {
            int pIdx = c.paramIndex(ma.paramName());
            EmitTargetContext.LocalSlot unboxed = pIdx >= 0 ? c.unboxedMacroArg(pIdx) : null;
            if (unboxed != null) {
                switch (unboxed.type()) {
                    case STRING -> mv.visitVarInsn(ALOAD, unboxed.jvmSlot());
                    case INT -> {
                        mv.visitVarInsn(ILOAD, unboxed.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "toString", "(I)Ljava/lang/String;", false);
                    }
                    default -> {
                        // Defense-in-depth: route OBJECT/DOUBLE/FLOAT/BOOL through Vanilla MacroFunction.stringify
                        // via RuntimeBridgeContract.MACRO_ARG_AS_STRING so StringTag/Double/Float/Byte parity is exact.
                        mv.visitInsn(ICONST_1);
                        mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
                        mv.visitInsn(DUP);
                        mv.visitInsn(ICONST_0);
                        switch (unboxed.type()) {
                            case BOOL -> {
                                mv.visitVarInsn(ILOAD, unboxed.jvmSlot());
                                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
                            }
                            case DOUBLE -> {
                                mv.visitVarInsn(DLOAD, unboxed.jvmSlot());
                                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                            }
                            case FLOAT -> {
                                mv.visitVarInsn(FLOAD, unboxed.jvmSlot());
                                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                            }
                            default -> mv.visitVarInsn(ALOAD, unboxed.jvmSlot());
                        }
                        mv.visitInsn(AASTORE);
                        mv.visitInsn(ICONST_0);
                        RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.MACRO_ARG_AS_STRING);
                    }
                }
            } else {
                emitMacroArgsOrNull(c);
                pushInt(mv, pIdx);
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.MACRO_ARG_AS_STRING);
            }
            return;
        }
        if (expr instanceof Expr.Query q && q.type() == ValueType.STRING) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            return;
        }
        if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Local l) {
                EmitTargetContext.LocalSlot info = c.irLocal(l.id());
                if (info != null) {
                    if (info.type() == ValueType.STRING || info.type() == ValueType.OBJECT) {
                        mv.visitVarInsn(ALOAD, info.jvmSlot());
                        if (info.type() == ValueType.STRING) return;
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
                        return;
                    }
                }
            }
        }
        emitExprAsObject(c, expr);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
    }

    public static void emitExprAsLevel(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr instanceof Expr.Query q && q.type() == ValueType.LEVEL) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            return;
        }
        if (expr instanceof Expr.Load ld) {
            if (ld.loc().equals(StateLoc.CTX_DIM)) {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                return;
            }
            if (ld.loc() instanceof StateLoc.Local l) {
                EmitTargetContext.LocalSlot info = c.irLocal(l.id());
                if (info != null) {
                    mv.visitVarInsn(ALOAD, info.jvmSlot());
                    if (!c.abi().levelInternalName().equals("java/lang/Object")) {
                        mv.visitTypeInsn(CHECKCAST, c.abi().levelInternalName());
                    }
                    return;
                }
            }
        }
        emitExprAsObject(c, expr);
        if (!c.abi().levelInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, c.abi().levelInternalName());
        }
    }

    public static void emitExprAsEntity(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr instanceof Expr.Query q && q.type() == ValueType.ENTITY) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            return;
        }
        if (expr instanceof Expr.Load ld) {
            if (ld.loc().equals(StateLoc.CTX_EXECUTOR)) {
                mv.visitVarInsn(ALOAD, c.executorSlot());
                return;
            }
            if (ld.loc() instanceof StateLoc.Local l) {
                EmitTargetContext.LocalSlot info = c.irLocal(l.id());
                if (info != null) {
                    mv.visitVarInsn(ALOAD, info.jvmSlot());
                    if (!c.abi().entityInternalName().equals("java/lang/Object")) {
                        mv.visitTypeInsn(CHECKCAST, c.abi().entityInternalName());
                    }
                    return;
                }
            }
        }
        mv.visitInsn(ACONST_NULL);
    }

    public static void emitExprAsObject(EmitTargetContext c, Expr expr) {
        MethodVisitor mv = c.mv();
        if (expr == null) { mv.visitInsn(ACONST_NULL); return; }
        if (expr instanceof Expr.Query q) {
            emitGenericOpDescCall(c, q.desc(), q.args());
            switch (q.type()) {
                case INT -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                case BOOL -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
                case DOUBLE -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                case FLOAT -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                case VOID -> mv.visitInsn(ACONST_NULL);
                default -> {}
            }
            return;
        }
        if (expr instanceof Expr.Vec3 v) {
            mv.visitInsn(ICONST_3);
            mv.visitIntInsn(NEWARRAY, T_DOUBLE);
            mv.visitInsn(DUP);
            mv.visitInsn(ICONST_0);
            emitExprAsDouble(c, v.x());
            mv.visitInsn(DASTORE);
            mv.visitInsn(DUP);
            mv.visitInsn(ICONST_1);
            emitExprAsDouble(c, v.y());
            mv.visitInsn(DASTORE);
            mv.visitInsn(DUP);
            mv.visitInsn(ICONST_2);
            emitExprAsDouble(c, v.z());
            mv.visitInsn(DASTORE);
            return;
        }
        if (expr instanceof Expr.NbtTemplate nt) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            mv.visitVarInsn(ALOAD, c.executorSlot());
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
            emitConst(c, c.pool().add(nt.template()), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c, FusedMacroBytecodeCompiler.payloadNeedsMacroArray(nt.template()));
            int pCid = c.paramNamesConstId();
            if (pCid >= 0) {
                emitConst(c, pCid, "Ljava/lang/Object;");
            } else {
                emitConst(c, c.pool().add(List.of()), "Ljava/lang/Object;");
            }
            RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.EVAL_NBT_TEMPLATE);
            return;
        }
        if (expr instanceof Expr.HasState hs) {
            emitHasStateOntoStack(c, hs.loc());
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
            return;
        }
        if (expr instanceof Expr.Load ld) {
            StateLoc loc = ld.loc();
            if (loc.equals(StateLoc.CTX_EXECUTOR)) { mv.visitVarInsn(ALOAD, c.executorSlot()); return; }
            if (loc.equals(StateLoc.CTX_DIM)) { mv.visitVarInsn(ALOAD, c.levelSlot()); return; }
            if (loc instanceof StateLoc.Ctx ctx) {
                switch (ctx.slot()) {
                    case X, Y, Z -> {
                        emitLoadAsDouble(c, ctx);
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                    }
                    case YAW, PITCH -> {
                        emitLoadAsFloat(c, ctx);
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                    }
                    case ANCHOR, FLAGS -> {
                        emitLoadAsInt(c, ctx);
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                    }
                    default -> mv.visitInsn(ACONST_NULL);
                }
                return;
            }
            if (loc instanceof StateLoc.Local l) {
                EmitTargetContext.LocalSlot info = c.irLocal(l.id());
                if (info == null) { mv.visitInsn(ACONST_NULL); return; }
                switch (info.type()) {
                    case INT -> {
                        mv.visitVarInsn(ILOAD, info.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                    }
                    case BOOL -> {
                        mv.visitVarInsn(ILOAD, info.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
                    }
                    case DOUBLE -> {
                        mv.visitVarInsn(DLOAD, info.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                    }
                    case FLOAT -> {
                        mv.visitVarInsn(FLOAD, info.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                    }
                    default -> mv.visitVarInsn(ALOAD, info.jvmSlot());
                }
                return;
            }
            if (loc instanceof StateLoc.Score sc) {
                emitLoadAsInt(c, sc);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                return;
            }
            if (loc instanceof StateLoc.Storage st) {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                emitConst(c, c.pool().add(st.ns()), "Ljava/lang/Object;");
                emitConst(c, c.pool().add(st.path()), "Ljava/lang/Object;");
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.READ_STORAGE_OBJECT);
                return;
            }
            if (loc instanceof StateLoc.EntityField ef) {
                switch (ef.field()) {
                    case POS_X, POS_Y, POS_Z -> {
                        emitLoadAsDouble(c, ef);
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                        return;
                    }
                    case ROT_YAW, ROT_PITCH -> {
                        emitLoadAsFloat(c, ef);
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                        return;
                    }
                    default -> {}
                }
            }
        }
        if (expr instanceof Expr.Const con) {
            if (con.value() == null) mv.visitInsn(ACONST_NULL);
            else if (con.value() instanceof String s) emitStringConst(c, s);
            else emitConst(c, c.pool().add(con.value()), "Ljava/lang/Object;");
            return;
        }
        if (expr instanceof Expr.MacroArg ma) {
            int pIdx = c.paramIndex(ma.paramName());
            EmitTargetContext.LocalSlot unboxed = pIdx >= 0 ? c.unboxedMacroArg(pIdx) : null;
            if (unboxed != null) {
                switch (unboxed.type()) {
                    case INT -> {
                        mv.visitVarInsn(ILOAD, unboxed.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
                    }
                    case BOOL -> {
                        mv.visitVarInsn(ILOAD, unboxed.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
                    }
                    case DOUBLE -> {
                        mv.visitVarInsn(DLOAD, unboxed.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
                    }
                    case FLOAT -> {
                        mv.visitVarInsn(FLOAD, unboxed.jvmSlot());
                        mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
                    }
                    default -> mv.visitVarInsn(ALOAD, unboxed.jvmSlot());
                }
            } else if (c.macroArgsSlot() >= 0 && pIdx >= 0) {
                mv.visitVarInsn(ALOAD, c.macroArgsSlot());
                pushInt(mv, pIdx);
                mv.visitInsn(AALOAD);
            } else {
                mv.visitInsn(ACONST_NULL);
            }
            return;
        }
        switch (expr.type()) {
            case BOOL -> {
                emitExprAsBool(c, expr);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Boolean", "valueOf", "(Z)Ljava/lang/Boolean;", false);
            }
            case INT -> {
                emitExprAsInt(c, expr);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Integer", "valueOf", "(I)Ljava/lang/Integer;", false);
            }
            case DOUBLE -> {
                emitExprAsDouble(c, expr);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "valueOf", "(D)Ljava/lang/Double;", false);
            }
            case FLOAT -> {
                emitExprAsFloat(c, expr);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "valueOf", "(F)Ljava/lang/Float;", false);
            }
            case STRING -> emitExprAsString(c, expr);
            case ENTITY -> emitExprAsEntity(c, expr);
            case LEVEL -> emitExprAsLevel(c, expr);
            default -> mv.visitInsn(ACONST_NULL);
        }
    }

    // ---- LocalDir Delta Component ----

    private static void emitLocalDirComponent(EmitTargetContext c, Expr.LocalDir ld) {
        MethodVisitor mv = c.mv();
        double deg2rad = Math.PI / 180.0;
        boolean pureForward = ld.lx() instanceof Expr.Const cx && cx.asDouble() == 0.0
                && ld.ly() instanceof Expr.Const cy && cy.asDouble() == 0.0;
        if (pureForward) {
            if (ld.axis() == 1) {
                emitExprAsFloat(c, ld.pitch());
                mv.visitInsn(FNEG); mv.visitInsn(F2D); mv.visitLdcInsn(deg2rad); mv.visitInsn(DMUL);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "sin", "(D)D", false);
                mv.visitInsn(D2F); mv.visitInsn(F2D);
                emitExprAsDouble(c, ld.lz()); mv.visitInsn(DMUL);
                return;
            }
            emitExprAsFloat(c, ld.yaw());
            mv.visitLdcInsn(90.0f); mv.visitInsn(FADD); mv.visitInsn(F2D); mv.visitLdcInsn(deg2rad); mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", ld.axis() == 0 ? "cos" : "sin", "(D)D", false);
            mv.visitInsn(D2F);
            emitExprAsFloat(c, ld.pitch());
            mv.visitInsn(FNEG); mv.visitInsn(F2D); mv.visitLdcInsn(deg2rad); mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "cos", "(D)D", false);
            mv.visitInsn(D2F);
            mv.visitInsn(FMUL);
            mv.visitInsn(F2D);
            emitExprAsDouble(c, ld.lz());
            mv.visitInsn(DMUL);
            return;
        }
        emitExprAsFloat(c, ld.yaw());
        emitExprAsFloat(c, ld.pitch());
        emitExprAsDouble(c, ld.lx());
        emitExprAsDouble(c, ld.ly());
        emitExprAsDouble(c, ld.lz());
        mv.visitMethodInsn(INVOKESTATIC, Type.getInternalName(CoordExpr.class), "computeLocalDelta", "(FFDDD)[D", false);
        pushInt(mv, ld.axis());
        mv.visitInsn(DALOAD);
    }

    // ---- StateLoc Loads & HasState Helpers ----

    public static void emitLoadAsInt(EmitTargetContext c, StateLoc loc) {
        MethodVisitor mv = c.mv();
        if (loc instanceof StateLoc.Local l) {
            EmitTargetContext.LocalSlot info = c.irLocal(l.id());
            if (info == null) { mv.visitInsn(ICONST_0); return; }
            switch (info.type()) {
                case INT, BOOL -> mv.visitVarInsn(ILOAD, info.jvmSlot());
                case FLOAT -> { mv.visitVarInsn(FLOAD, info.jvmSlot()); mv.visitInsn(F2I); }
                case DOUBLE -> { mv.visitVarInsn(DLOAD, info.jvmSlot()); mv.visitInsn(D2I); }
                default -> mv.visitInsn(ICONST_0);
            }
        } else if (loc instanceof StateLoc.Ctx ctx) {
            switch (ctx.slot()) {
                case ANCHOR, FLAGS -> {
                    if (c.flagsSlot() >= 0) { mv.visitVarInsn(ILOAD, c.flagsSlot()); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); }
                    else mv.visitInsn(ICONST_0);
                }
                case X -> { mv.visitVarInsn(DLOAD, c.xSlot()); mv.visitInsn(D2I); }
                case Y -> { mv.visitVarInsn(DLOAD, c.ySlot()); mv.visitInsn(D2I); }
                case Z -> { mv.visitVarInsn(DLOAD, c.zSlot()); mv.visitInsn(D2I); }
                case YAW -> {
                    if (c.yawSlot() >= 0) { mv.visitVarInsn(FLOAD, c.yawSlot()); mv.visitInsn(F2I); }
                    else mv.visitInsn(ICONST_0);
                }
                case PITCH -> {
                    if (c.pitchSlot() >= 0) { mv.visitVarInsn(FLOAD, c.pitchSlot()); mv.visitInsn(F2I); }
                    else mv.visitInsn(ICONST_0);
                }
                default -> mv.visitInsn(ICONST_0);
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            switch (ef.field()) {
                case POS_X, POS_Y, POS_Z -> { emitLoadAsDouble(c, ef); mv.visitInsn(D2I); }
                case ROT_YAW, ROT_PITCH -> { emitLoadAsFloat(c, ef); mv.visitInsn(F2I); }
                default -> mv.visitInsn(ICONST_0);
            }
        } else if (loc instanceof StateLoc.Score sc) {
            int pIdx = c.promotedIndexOf(sc.slot());
            if (pIdx >= 0) mv.visitVarInsn(ILOAD, c.promotedLocalSlot(pIdx));
            else emitReadScoreSlot(c, sc.slot());
        } else {
            mv.visitInsn(ICONST_0);
        }
    }

    public static void emitLoadAsDouble(EmitTargetContext c, StateLoc loc) {
        MethodVisitor mv = c.mv();
        if (loc instanceof StateLoc.Local l) {
            EmitTargetContext.LocalSlot info = c.irLocal(l.id());
            if (info == null) { mv.visitInsn(DCONST_0); return; }
            switch (info.type()) {
                case DOUBLE -> mv.visitVarInsn(DLOAD, info.jvmSlot());
                case FLOAT -> { mv.visitVarInsn(FLOAD, info.jvmSlot()); mv.visitInsn(F2D); }
                case INT, BOOL -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitInsn(I2D); }
                default -> mv.visitInsn(DCONST_0);
            }
        } else if (loc instanceof StateLoc.Ctx ctx) {
            switch (ctx.slot()) {
                case X -> mv.visitVarInsn(DLOAD, c.xSlot());
                case Y -> mv.visitVarInsn(DLOAD, c.ySlot());
                case Z -> mv.visitVarInsn(DLOAD, c.zSlot());
                case YAW -> {
                    if (c.yawSlot() >= 0) { mv.visitVarInsn(FLOAD, c.yawSlot()); mv.visitInsn(F2D); }
                    else mv.visitInsn(DCONST_0);
                }
                case PITCH -> {
                    if (c.pitchSlot() >= 0) { mv.visitVarInsn(FLOAD, c.pitchSlot()); mv.visitInsn(F2D); }
                    else mv.visitInsn(DCONST_0);
                }
                case ANCHOR, FLAGS -> {
                    if (c.flagsSlot() >= 0) { mv.visitVarInsn(ILOAD, c.flagsSlot()); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitInsn(I2D); }
                    else mv.visitInsn(DCONST_0);
                }
                default -> mv.visitInsn(DCONST_0);
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            if (ef.field() == EntityFieldId.ROT_YAW || ef.field() == EntityFieldId.ROT_PITCH) {
                emitLoadAsFloat(c, ef);
                mv.visitInsn(F2D);
                return;
            }
            emitPushDirectEntityRef(c, ef.entity());
            RuntimeBridgeContract.MethodSpec getter = switch (ef.field()) {
                case POS_X -> RuntimeBridgeContract.GET_ENTITY_X;
                case POS_Y -> RuntimeBridgeContract.GET_ENTITY_Y;
                case POS_Z -> RuntimeBridgeContract.GET_ENTITY_Z;
                default -> null;
            };
            if (getter != null) {
                RuntimeBridgeContract.emitCall(mv, c.abi(), getter);
            } else {
                mv.visitInsn(POP); mv.visitInsn(DCONST_0);
            }
        } else if (loc instanceof StateLoc.Score sc) {
            emitLoadAsInt(c, sc); mv.visitInsn(I2D);
        } else {
            mv.visitInsn(DCONST_0);
        }
    }

    public static void emitLoadAsFloat(EmitTargetContext c, StateLoc loc) {
        MethodVisitor mv = c.mv();
        if (loc instanceof StateLoc.Local l) {
            EmitTargetContext.LocalSlot info = c.irLocal(l.id());
            if (info == null) { mv.visitInsn(FCONST_0); return; }
            switch (info.type()) {
                case FLOAT -> mv.visitVarInsn(FLOAD, info.jvmSlot());
                case DOUBLE -> { mv.visitVarInsn(DLOAD, info.jvmSlot()); mv.visitInsn(D2F); }
                case INT, BOOL -> { mv.visitVarInsn(ILOAD, info.jvmSlot()); mv.visitInsn(I2F); }
                default -> mv.visitInsn(FCONST_0);
            }
        } else if (loc instanceof StateLoc.Ctx ctx) {
            switch (ctx.slot()) {
                case YAW -> {
                    if (c.yawSlot() >= 0) mv.visitVarInsn(FLOAD, c.yawSlot());
                    else mv.visitInsn(FCONST_0);
                }
                case PITCH -> {
                    if (c.pitchSlot() >= 0) mv.visitVarInsn(FLOAD, c.pitchSlot());
                    else mv.visitInsn(FCONST_0);
                }
                case X -> { mv.visitVarInsn(DLOAD, c.xSlot()); mv.visitInsn(D2F); }
                case Y -> { mv.visitVarInsn(DLOAD, c.ySlot()); mv.visitInsn(D2F); }
                case Z -> { mv.visitVarInsn(DLOAD, c.zSlot()); mv.visitInsn(D2F); }
                case ANCHOR, FLAGS -> {
                    if (c.flagsSlot() >= 0) { mv.visitVarInsn(ILOAD, c.flagsSlot()); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitInsn(I2F); }
                    else mv.visitInsn(FCONST_0);
                }
                default -> mv.visitInsn(FCONST_0);
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            if (ef.field() == EntityFieldId.POS_X || ef.field() == EntityFieldId.POS_Y || ef.field() == EntityFieldId.POS_Z) {
                emitLoadAsDouble(c, ef);
                mv.visitInsn(D2F);
                return;
            }
            if (ef.field() == EntityFieldId.ROT_YAW || ef.field() == EntityFieldId.ROT_PITCH) {
                emitPushDirectEntityRef(c, ef.entity());
                RuntimeBridgeContract.emitCall(mv, c.abi(),
                        ef.field() == EntityFieldId.ROT_YAW
                                ? RuntimeBridgeContract.GET_ENTITY_YAW
                                : RuntimeBridgeContract.GET_ENTITY_PITCH);
            } else {
                mv.visitInsn(FCONST_0);
            }
        } else if (loc instanceof StateLoc.Score sc) {
            emitLoadAsInt(c, sc); mv.visitInsn(I2F);
        } else {
            mv.visitInsn(FCONST_0);
        }
    }

    public static void emitHasStateOntoStack(EmitTargetContext c, StateLoc loc) {
        MethodVisitor mv = c.mv();
        if (loc instanceof StateLoc.Score sc) {
            int pIdx = c.promotedIndexOf(sc.slot());
            if (pIdx >= 0 && c.presentMaskSlot() >= 0) {
                Label yes = new Label(), done = new Label();
                mv.visitVarInsn(LLOAD, c.presentMaskSlot());
                mv.visitLdcInsn(1L << pIdx);
                mv.visitInsn(LAND);
                mv.visitInsn(LCONST_0);
                mv.visitInsn(LCMP);
                mv.visitJumpInsn(IFNE, yes);
                mv.visitInsn(ICONST_0); mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(yes); mv.visitInsn(ICONST_1);
                mv.visitLabel(done);
            } else {
                emitHasScoreSlot(c, sc.slot());
            }
        } else if (loc instanceof StateLoc.Storage st) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            emitConst(c, c.pool().add(st.ns()), "Ljava/lang/Object;");
            emitConst(c, c.pool().add(st.path()), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c, FusedMacroBytecodeCompiler.payloadNeedsMacroArray(st.path()));
            emitParamNamesOrEmpty(c);
            RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.STORAGE_EXISTS);
        } else if (loc instanceof StateLoc.EntityPath ep) {
            mv.visitVarInsn(ALOAD, c.levelSlot());
            mv.visitVarInsn(ALOAD, c.executorSlot());
            mv.visitVarInsn(DLOAD, c.xSlot());
            mv.visitVarInsn(DLOAD, c.ySlot());
            mv.visitVarInsn(DLOAD, c.zSlot());
            emitConst(c, c.pool().add(ep.entity()), "Ljava/lang/Object;");
            emitConst(c, c.pool().add(ep.path()), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c, FusedMacroBytecodeCompiler.payloadNeedsMacroArray(ep.entity())
                    || FusedMacroBytecodeCompiler.payloadNeedsMacroArray(ep.path()));
            emitParamNamesOrEmpty(c);
            RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.ENTITY_DATA_EXISTS);
        } else {
            mv.visitInsn(ICONST_1);
        }
    }

    public static void emitHasScoreSlot(EmitTargetContext c, ScoreSlot slot) {
        MethodVisitor mv = c.mv();
        switch (slot.holder()) {
            case ScoreHolder.Named n -> {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                emitNamedScoreRef(c, n.name(), slot.objective());
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.HAS_NAMED_SCORE_SLOT);
            }
            case ScoreHolder.SelfEntity ignored -> {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                mv.visitVarInsn(ALOAD, c.executorSlot());
                emitObjectiveRef(c, slot.objective());
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.HAS_ENTITY_SCORE_SLOT);
            }
            case ScoreHolder.Selected sel -> {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                mv.visitVarInsn(ALOAD, c.executorSlot());
                mv.visitVarInsn(DLOAD, c.xSlot());
                mv.visitVarInsn(DLOAD, c.ySlot());
                mv.visitVarInsn(DLOAD, c.zSlot());
                emitConst(c, c.pool().add(sel.selector()), "Ljava/lang/Object;");
                emitObjectiveRef(c, slot.objective());
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.HAS_SELECTED_SCORE_SLOT);
            }
            case ScoreHolder.MacroHolder mh ->
                    throw new UnsupportedOperationException("MacroHolder must not reach direct scalar score read: " + mh);
        }
    }

    public static void emitReadScoreSlot(EmitTargetContext c, ScoreSlot slot) {
        MethodVisitor mv = c.mv();
        switch (slot.holder()) {
            case ScoreHolder.Named n -> {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                emitNamedScoreRef(c, n.name(), slot.objective());
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.GET_NAMED_SCORE_SLOT);
            }
            case ScoreHolder.SelfEntity ignored -> {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                mv.visitVarInsn(ALOAD, c.executorSlot());
                emitObjectiveRef(c, slot.objective());
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.GET_ENTITY_SCORE_SLOT);
            }
            case ScoreHolder.Selected sel -> {
                mv.visitVarInsn(ALOAD, c.levelSlot());
                mv.visitVarInsn(ALOAD, c.executorSlot());
                mv.visitVarInsn(DLOAD, c.xSlot());
                mv.visitVarInsn(DLOAD, c.ySlot());
                mv.visitVarInsn(DLOAD, c.zSlot());
                emitConst(c, c.pool().add(sel.selector()), "Ljava/lang/Object;");
                emitObjectiveRef(c, slot.objective());
                RuntimeBridgeContract.emitCall(mv, c.abi(), RuntimeBridgeContract.GET_SELECTED_SCORE_SLOT);
            }
            case ScoreHolder.MacroHolder mh ->
                    throw new UnsupportedOperationException("MacroHolder must not reach direct scalar score read: " + mh);
        }
    }

    public static void emitPushDirectEntityRef(EmitTargetContext c, EntityRef ref) {
        MethodVisitor mv = c.mv();
        if (ref instanceof EntityRef.Self) {
            mv.visitVarInsn(ALOAD, c.executorSlot());
        } else if (ref instanceof EntityRef.EntityLocal el) {
            EmitTargetContext.LocalSlot info = c.irLocal(el.localIndex());
            if (info != null) {
                mv.visitVarInsn(ALOAD, info.jvmSlot());
                if (!c.abi().entityInternalName().equals("java/lang/Object")) {
                    mv.visitTypeInsn(CHECKCAST, c.abi().entityInternalName());
                }
            } else {
                mv.visitVarInsn(ALOAD, c.executorSlot());
            }
        } else {
            mv.visitVarInsn(ALOAD, c.executorSlot());
        }
    }

    public static void emitMacroArgsOrNull(EmitTargetContext c) {
        c.emitLoadMacroArgsOrNull(true);
    }

    public static void emitMacroArgsOrNull(EmitTargetContext c, boolean needed) {
        c.emitLoadMacroArgsOrNull(needed);
    }

    /**
     * Emits a plain {@link String} constant directly via JVM {@code LDC} whenever its modified-UTF-8
     * encoding fits within {@code 65,534} bytes and the class is below {@link ClassEmitState#MAX_DIRECT_LDC_STRINGS},
     * saving both {@code ConstPool} and {@code BootstrapMethods} entries. Falls back cleanly to indexed
     * {@code ConstPool} storage for oversized or extreme-cardinality strings.
     */
    public static void emitStringConst(EmitTargetContext c, String str) {
        MethodVisitor mv = c.mv();
        if (str == null) {
            mv.visitInsn(ACONST_NULL);
            return;
        }
        if (fitsJvmUtf8(str) && c.allowDirectLdcString(str)) {
            mv.visitLdcInsn(str);
            return;
        }
        emitConst(c, c.pool().add(str), "Ljava/lang/String;");
    }

    static void emitStringConst(MethodVisitor mv, ConstPool.Builder pool, ClassEmitState classState, String str) {
        if (str == null) {
            mv.visitInsn(ACONST_NULL);
            return;
        }
        if (fitsJvmUtf8(str) && (classState == null || classState.allowDirectLdcString(str))) {
            mv.visitLdcInsn(str);
            return;
        }
        emitConstDynamic(mv, pool.add(str), "Ljava/lang/String;", classState != null && classState.useIndexedConstPool);
    }

    public static void emitNamedScoreRef(EmitTargetContext c, String holder, String objective) {
        emitConst(c, c.pool().add(new com.mcfjit.jit.abi.NamedScoreRef(holder, objective)), "Ljava/lang/Object;");
    }

    public static void emitObjectiveRef(EmitTargetContext c, String objective) {
        emitConst(c, c.pool().add(new com.mcfjit.jit.abi.ObjectiveRef(objective)), "Ljava/lang/Object;");
    }

    static void emitNamedScoreRef(
            MethodVisitor mv, ConstPool.Builder pool, ClassEmitState classState, String holder, String objective
    ) {
        emitConstDynamic(mv, pool.add(new com.mcfjit.jit.abi.NamedScoreRef(holder, objective)),
                "Ljava/lang/Object;", classState != null && classState.useIndexedConstPool);
    }

    /**
     * Emits a {@link ConstPool} entry load using the target context's indexed-pool setting.
     */
    public static void emitConst(EmitTargetContext c, int constId, String descriptor) {
        emitConstDynamic(c.mv(), constId, descriptor, c.useIndexedConstPool());
    }

    public static void emitConstDynamic(MethodVisitor mv, int constId, String descriptor) {
        emitConstDynamic(mv, constId, descriptor, false);
    }

    public static void emitConstDynamic(MethodVisitor mv, int constId, String descriptor, boolean forceIndexed) {
        if (!forceIndexed && constId < INDEXED_CONST_POOL_THRESHOLD) {
            mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, constId));
            return;
        }
        mv.visitLdcInsn(CLASS_DATA_ARRAY_CONDY);
        pushInt(mv, constId);
        mv.visitInsn(AALOAD);
        if (!"Ljava/lang/Object;".equals(descriptor)) {
            mv.visitTypeInsn(CHECKCAST, Type.getType(descriptor).getInternalName());
        }
    }

    static boolean fitsJvmUtf8(String s) {
        int len = s.length();
        if (len <= 21844) return true; // 21844 * 3 = 65532 < 65535
        if (len > 65534) return false;
        int bytes = 0;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(i);
            if (ch >= 0x0001 && ch <= 0x007F) {
                bytes += 1;
            } else if (ch <= 0x07FF) {
                bytes += 2;
            } else {
                bytes += 3;
            }
            if (bytes >= 65535) return false;
        }
        return true;
    }

    public static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(BIPUSH, v);
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) mv.visitIntInsn(SIPUSH, v);
        else mv.visitLdcInsn(v);
    }
}
