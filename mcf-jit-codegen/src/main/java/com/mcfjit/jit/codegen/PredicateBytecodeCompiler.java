package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

import java.lang.invoke.MethodType;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles a standalone Orthogonal IR v2 predicate {@link Expr} (produced by {@code PredicateLowerer})
 * into an unloadable Java 21 hidden-class static predicate method via OW2 ASM:
 * <pre>{@code
 *   public static boolean test(
 *       JitExecState state,
 *       Level level,
 *       Entity executor,
 *       double x, double y, double z,
 *       String dim
 *   )
 * }</pre>
 * <p>
 * Used by BOTH:
 * <ul>
 *   <li>Compiled {@code @e[predicate=<id>]} / {@code @e[predicate=!<id>]} entity selector filters</li>
 *   <li>Stage B {@code PredicateFastPathSpi} hot {@code LootItemCondition} compilation</li>
 * </ul>
 * Strictly ZERO {@code net.minecraft.*} references — 100% mediated by {@link RuntimeAbiSpec}.
 */
public final class PredicateBytecodeCompiler {

    private static final AtomicInteger PRED_CLASS_SEQ = new AtomicInteger(1);

    private static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    // Fixed parameter JVM local slots
    private static final int L_STATE    = 0;
    private static final int L_LEVEL    = 1;
    private static final int L_EXECUTOR = 2;
    private static final int L_X        = 3; // double (3, 4)
    private static final int L_Y        = 5; // double (5, 6)
    private static final int L_Z        = 7; // double (7, 8)
    private static final int L_DIM      = 9; // String
    private static final int L_SCRATCH0 = 10; // int

    public record CompiledPredicateArtifact(
            String debugName,
            String classInternalName,
            String entryMethodName,
            byte[] bytecode,
            ConstPool constPool
    ) {}

    private final RuntimeAbiSpec abi;

    public PredicateBytecodeCompiler(RuntimeAbiSpec abi) {
        this.abi = Objects.requireNonNull(abi, "abi");
    }

    public RuntimeAbiSpec abi() {
        return abi;
    }

    public String predicateMethodDesc() {
        return "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/String;)Z";
    }

    public MethodType predicateMethodType() {
        return MethodType.methodType(
                boolean.class,
                JitExecState.class,
                abi.levelClass(),
                abi.entityClass(),
                double.class, double.class, double.class,
                String.class
        );
    }

    public CompiledPredicateArtifact compile(String debugName, Expr predicateExpr) {
        Objects.requireNonNull(predicateExpr, "predicateExpr");
        Expr folded = Mem2RegAndDsePass.foldExpr(predicateExpr);
        String name = (debugName == null || debugName.isEmpty()) ? "pred" : debugName;
        String className = HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "McfPred$" + sanitize(name) + "$" + PRED_CLASS_SEQ.getAndIncrement();

        ConstPool.Builder pool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V17, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource("predicate/" + name, null);

        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "test", predicateMethodDesc(), null, null);
        mv.visitCode();

        if (folded instanceof Expr.Const con) {
            mv.visitInsn(con.asBool() ? ICONST_1 : ICONST_0);
            mv.visitInsn(IRETURN);
        } else {
            mv.visitInsn(ICONST_0);
            mv.visitVarInsn(ISTORE, L_SCRATCH0);
            Label onTrue = new Label();
            Label onFalse = new Label();
            emitBranch(mv, pool, folded, onTrue, onFalse);
            mv.visitLabel(onTrue);
            mv.visitInsn(ICONST_1);
            mv.visitInsn(IRETURN);
            mv.visitLabel(onFalse);
            mv.visitInsn(ICONST_0);
            mv.visitInsn(IRETURN);
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        return new CompiledPredicateArtifact(name, className, "test", cw.toByteArray(), pool.build());
    }

    public HiddenClassLoader.LoadedClass compileAndLoad(String debugName, Expr predicateExpr) {
        CompiledPredicateArtifact art = compile(debugName, predicateExpr);
        return HiddenClassLoader.defineHidden(art.bytecode(), art.constPool(), art.entryMethodName(), predicateMethodType());
    }

    // ---- Short-Circuiting Branch & Expression Emission ----

    private void emitBranch(MethodVisitor mv, ConstPool.Builder pool, Expr expr, Label onTrue, Label onFalse) {
        if (expr instanceof Expr.Const con) {
            mv.visitJumpInsn(GOTO, con.asBool() ? onTrue : onFalse);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
            emitBranch(mv, pool, u.operand(), onFalse, onTrue);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT_NULL) {
            emitAsObject(mv, pool, u.operand());
            mv.visitJumpInsn(IFNONNULL, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.IS_NULL) {
            emitAsObject(mv, pool, u.operand());
            mv.visitJumpInsn(IFNULL, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.AND) {
            Label next = new Label();
            emitBranch(mv, pool, b.lhs(), next, onFalse);
            mv.visitLabel(next);
            emitBranch(mv, pool, b.rhs(), onTrue, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.OR) {
            Label next = new Label();
            emitBranch(mv, pool, b.lhs(), onTrue, next);
            mv.visitLabel(next);
            emitBranch(mv, pool, b.rhs(), onTrue, onFalse);
        } else if (expr instanceof Expr.Binary b && b.op().isComparison()) {
            if (b.lhs().type() == ValueType.STRING || b.rhs().type() == ValueType.STRING) {
                emitAsString(mv, pool, b.lhs());
                emitAsString(mv, pool, b.rhs());
                mv.visitMethodInsn(INVOKESTATIC, "java/util/Objects", "equals",
                        "(Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(b.op() == Expr.BinaryOp.EQ ? IFNE : IFEQ, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            } else if (b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                emitAsDouble(mv, pool, b.lhs());
                emitAsDouble(mv, pool, b.rhs());
                emitFloatingCmpBranch(mv, b.op(), true, onTrue, onFalse);
            } else if (b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                emitAsFloat(mv, pool, b.lhs());
                emitAsFloat(mv, pool, b.rhs());
                emitFloatingCmpBranch(mv, b.op(), false, onTrue, onFalse);
            } else {
                emitAsInt(mv, pool, b.lhs());
                emitAsInt(mv, pool, b.rhs());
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
                emitAsInt(mv, pool, ir.value());
                mv.visitInsn(POP);
                mv.visitJumpInsn(GOTO, onTrue);
            } else if (min != null && min.equals(max)) {
                emitAsInt(mv, pool, ir.value());
                pushInt(mv, min);
                mv.visitJumpInsn(IF_ICMPEQ, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            } else if (min == null) {
                emitAsInt(mv, pool, ir.value());
                pushInt(mv, max);
                mv.visitJumpInsn(IF_ICMPGT, onFalse);
                mv.visitJumpInsn(GOTO, onTrue);
            } else if (max == null) {
                emitAsInt(mv, pool, ir.value());
                pushInt(mv, min);
                mv.visitJumpInsn(IF_ICMPLT, onFalse);
                mv.visitJumpInsn(GOTO, onTrue);
            } else {
                emitAsInt(mv, pool, ir.value());
                mv.visitVarInsn(ISTORE, L_SCRATCH0);
                mv.visitVarInsn(ILOAD, L_SCRATCH0);
                pushInt(mv, min);
                mv.visitJumpInsn(IF_ICMPLT, onFalse);
                mv.visitVarInsn(ILOAD, L_SCRATCH0);
                pushInt(mv, max);
                mv.visitJumpInsn(IF_ICMPGT, onFalse);
                mv.visitJumpInsn(GOTO, onTrue);
            }
        } else if (expr instanceof Expr.HasState hs) {
            emitHasState(mv, pool, hs.loc());
            mv.visitJumpInsn(IFNE, onTrue);
            mv.visitJumpInsn(GOTO, onFalse);
        } else if (expr instanceof Expr.Query q) {
            emitOpDescCall(mv, pool, q.desc(), q.args());
            switch (q.type()) {
                case INT -> mv.visitJumpInsn(IFGT, onTrue);
                case BOOL -> mv.visitJumpInsn(IFNE, onTrue);
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitInsn(DCMPL); mv.visitJumpInsn(IFNE, onTrue); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitInsn(FCMPL); mv.visitJumpInsn(IFNE, onTrue); }
                case VOID -> {}
                default -> mv.visitJumpInsn(IFNONNULL, onTrue);
            }
            mv.visitJumpInsn(GOTO, onFalse);
        } else {
            emitAsBool(mv, pool, expr);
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

    private void emitOpDescCall(MethodVisitor mv, ConstPool.Builder pool, OpDesc desc, List<Expr> args) {
        StringBuilder sig = new StringBuilder("(");
        if (desc.needsState()) { mv.visitVarInsn(ALOAD, L_STATE); sig.append(abi.execStateDesc()); }
        if (desc.needsLevel()) { mv.visitVarInsn(ALOAD, L_LEVEL); sig.append(abi.levelDesc()); }
        if (desc.needsExecutor()) { mv.visitVarInsn(ALOAD, L_EXECUTOR); sig.append(abi.entityDesc()); }
        if (desc.needsPos()) {
            mv.visitVarInsn(DLOAD, L_X);
            mv.visitVarInsn(DLOAD, L_Y);
            mv.visitVarInsn(DLOAD, L_Z);
            sig.append("DDD");
        }
        if (desc == OpRegistry.PREDICATE_EVAL_INLINE
                && args.size() == 1
                && args.get(0) instanceof Expr.Const con && con.value() instanceof String leafJson) {
            emitConstDynamic(mv, pool.add(new PredicateCacheSlot(leafJson)), "Ljava/lang/Object;");
            sig.append("Ljava/lang/Object;)").append(jvmReturnDesc(desc.returnType()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), desc.abiMethodName(), sig.toString(), false);
            return;
        }
        if (desc == OpRegistry.PREDICATE_EVAL
                && args.size() == 1
                && args.get(0) instanceof Expr.Const con && con.value() instanceof ResourceId predId) {
            emitConstDynamic(mv, pool.add(new PredicateCacheSlot(predId)), "Ljava/lang/Object;");
            sig.append("Ljava/lang/Object;)").append(jvmReturnDesc(desc.returnType()));
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), desc.abiMethodName(), sig.toString(), false);
            return;
        }
        List<OpDesc.ArgKind> kinds = desc.argKinds();
        for (int i = 0; i < kinds.size(); i++) {
            Expr arg = args.get(i);
            switch (kinds.get(i)) {
                case INT -> { emitAsInt(mv, pool, arg); sig.append("I"); }
                case DOUBLE -> { emitAsDouble(mv, pool, arg); sig.append("D"); }
                case FLOAT -> { emitAsFloat(mv, pool, arg); sig.append("F"); }
                case BOOL -> { emitAsBool(mv, pool, arg); sig.append("Z"); }
                case STRING -> { emitAsString(mv, pool, arg); sig.append("Ljava/lang/String;"); }
                case ENTITY -> { emitAsEntity(mv, arg); sig.append(abi.entityDesc()); }
                case CONST_OBJ -> {
                    Object payload = (arg instanceof Expr.Const con) ? con.value() : arg;
                    emitConstDynamic(mv, pool.add(payload), "Ljava/lang/Object;");
                    sig.append("Ljava/lang/Object;");
                }
            }
        }
        sig.append(")").append(jvmReturnDesc(desc.returnType()));
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), desc.abiMethodName(), sig.toString(), false);
    }

    private void emitAsInt(MethodVisitor mv, ConstPool.Builder pool, Expr expr) {
        if (expr == null) { mv.visitInsn(ICONST_0); return; }
        if (expr instanceof Expr.Const con) {
            pushInt(mv, con.asInt());
        } else if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Score sc) {
                emitReadScoreSlot(mv, pool, sc.slot());
            } else if (ld.loc() instanceof StateLoc.Ctx || ld.loc() instanceof StateLoc.EntityField) {
                emitAsDouble(mv, pool, ld);
                mv.visitInsn(D2I);
            } else {
                mv.visitInsn(ICONST_0);
            }
        } else if (expr instanceof Expr.HasState hs) {
            emitHasState(mv, pool, hs.loc());
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> {
                    if (u.type() == ValueType.DOUBLE) { emitAsDouble(mv, pool, u); mv.visitInsn(D2I); }
                    else if (u.type() == ValueType.FLOAT) { emitAsFloat(mv, pool, u); mv.visitInsn(F2I); }
                    else { emitAsInt(mv, pool, u.operand()); mv.visitInsn(INEG); }
                }
                case FLOOR, SCALE, TO_DOUBLE -> { emitAsDouble(mv, pool, u); mv.visitInsn(D2I); }
                case TO_FLOAT -> { emitAsFloat(mv, pool, u); mv.visitInsn(F2I); }
                case TO_INT -> {
                    if (u.operand().type() == ValueType.DOUBLE) { emitAsDouble(mv, pool, u.operand()); mv.visitInsn(D2I); }
                    else if (u.operand().type() == ValueType.FLOAT) { emitAsFloat(mv, pool, u.operand()); mv.visitInsn(F2I); }
                    else emitAsInt(mv, pool, u.operand());
                }
                default -> emitAsBool(mv, pool, expr);
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitAsBool(mv, pool, b);
            } else if (b.type() == ValueType.DOUBLE) {
                emitAsDouble(mv, pool, b);
                mv.visitInsn(D2I);
            } else if (b.type() == ValueType.FLOAT) {
                emitAsFloat(mv, pool, b);
                mv.visitInsn(F2I);
            } else {
                emitAsInt(mv, pool, b.lhs());
                emitAsInt(mv, pool, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(IADD);
                    case SUB -> mv.visitInsn(ISUB);
                    case MUL -> mv.visitInsn(IMUL);
                    case FLOOR_DIV -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floorDiv", "(II)I", false);
                    case FLOOR_MOD -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floorMod", "(II)I", false);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
                    case BIT_AND -> mv.visitInsn(IAND);
                    case BIT_OR -> mv.visitInsn(IOR);
                    default -> mv.visitInsn(IADD);
                }
            }
        } else if (expr instanceof Expr.Query q) {
            emitOpDescCall(mv, pool, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.INT);
        } else {
            emitAsBool(mv, pool, expr);
        }
    }

    private void emitAsDouble(MethodVisitor mv, ConstPool.Builder pool, Expr expr) {
        if (expr == null) { mv.visitInsn(DCONST_0); return; }
        if (expr instanceof Expr.Const con) {
            mv.visitLdcInsn(con.asDouble());
        } else if (expr instanceof Expr.Load ld) {
            StateLoc loc = ld.loc();
            if (loc instanceof StateLoc.Ctx ctx) {
                switch (ctx.slot()) {
                    case X -> mv.visitVarInsn(DLOAD, L_X);
                    case Y -> mv.visitVarInsn(DLOAD, L_Y);
                    case Z -> mv.visitVarInsn(DLOAD, L_Z);
                    default -> mv.visitInsn(DCONST_0);
                }
            } else if (loc instanceof StateLoc.EntityField ef) {
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                String getter = switch (ef.field()) {
                    case POS_X -> "getEntityX";
                    case POS_Y -> "getEntityY";
                    case POS_Z -> "getEntityZ";
                    default -> null;
                };
                if (getter != null) {
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), getter, "(" + abi.entityDesc() + ")D", false);
                } else {
                    mv.visitInsn(POP);
                    mv.visitInsn(DCONST_0);
                }
            } else if (loc instanceof StateLoc.Score sc) {
                emitReadScoreSlot(mv, pool, sc.slot()); mv.visitInsn(I2D);
            } else {
                mv.visitInsn(DCONST_0);
            }
        } else if (expr instanceof Expr.HasState hs) {
            emitHasState(mv, pool, hs.loc()); mv.visitInsn(I2D);
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> { emitAsDouble(mv, pool, u.operand()); mv.visitInsn(DNEG); }
                case FLOOR -> {
                    emitAsDouble(mv, pool, u.operand());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floor", "(D)D", false);
                }
                case SCALE -> {
                    emitAsDouble(mv, pool, u.operand());
                    mv.visitLdcInsn(u.factor());
                    mv.visitInsn(DMUL);
                }
                case TO_DOUBLE -> {
                    if (u.operand().type() == ValueType.INT || u.operand().type() == ValueType.BOOL) { emitAsInt(mv, pool, u.operand()); mv.visitInsn(I2D); }
                    else if (u.operand().type() == ValueType.FLOAT) { emitAsFloat(mv, pool, u.operand()); mv.visitInsn(F2D); }
                    else emitAsDouble(mv, pool, u.operand());
                }
                case TO_INT -> { emitAsInt(mv, pool, u); mv.visitInsn(I2D); }
                case TO_FLOAT -> { emitAsFloat(mv, pool, u); mv.visitInsn(F2D); }
                default -> { emitAsBool(mv, pool, u); mv.visitInsn(I2D); }
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitAsBool(mv, pool, b);
                mv.visitInsn(I2D);
            } else if (b.type() == ValueType.INT
                    && (b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD
                    || b.op() == Expr.BinaryOp.BIT_AND || b.op() == Expr.BinaryOp.BIT_OR)) {
                emitAsInt(mv, pool, b);
                mv.visitInsn(I2D);
            } else {
                emitAsDouble(mv, pool, b.lhs());
                emitAsDouble(mv, pool, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(DADD);
                    case SUB -> mv.visitInsn(DSUB);
                    case MUL -> mv.visitInsn(DMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(DD)D", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(DD)D", false);
                    default -> mv.visitInsn(DADD);
                }
            }
        } else if (expr instanceof Expr.Query q) {
            emitOpDescCall(mv, pool, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.DOUBLE);
        } else {
            emitAsInt(mv, pool, expr); mv.visitInsn(I2D);
        }
    }

    private void emitAsFloat(MethodVisitor mv, ConstPool.Builder pool, Expr expr) {
        if (expr == null) { mv.visitInsn(FCONST_0); return; }
        if (expr instanceof Expr.Const con) {
            mv.visitLdcInsn(con.asFloat());
        } else if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Score sc) {
                emitReadScoreSlot(mv, pool, sc.slot());
                mv.visitInsn(I2F);
            } else {
                emitAsDouble(mv, pool, ld);
                mv.visitInsn(D2F);
            }
        } else if (expr instanceof Expr.HasState hs) {
            emitHasState(mv, pool, hs.loc()); mv.visitInsn(I2F);
        } else if (expr instanceof Expr.Unary u) {
            switch (u.op()) {
                case NEG -> { emitAsFloat(mv, pool, u.operand()); mv.visitInsn(FNEG); }
                case TO_FLOAT -> {
                    if (u.operand().type() == ValueType.INT || u.operand().type() == ValueType.BOOL) { emitAsInt(mv, pool, u.operand()); mv.visitInsn(I2F); }
                    else if (u.operand().type() == ValueType.DOUBLE) { emitAsDouble(mv, pool, u.operand()); mv.visitInsn(D2F); }
                    else emitAsFloat(mv, pool, u.operand());
                }
                case FLOOR, SCALE, TO_DOUBLE -> { emitAsDouble(mv, pool, u); mv.visitInsn(D2F); }
                case TO_INT -> { emitAsInt(mv, pool, u); mv.visitInsn(I2F); }
                default -> { emitAsBool(mv, pool, u); mv.visitInsn(I2F); }
            }
        } else if (expr instanceof Expr.Binary b) {
            if (b.op().isComparison() || b.op().isLogical()) {
                emitAsBool(mv, pool, b);
                mv.visitInsn(I2F);
            } else if (b.type() == ValueType.DOUBLE) {
                emitAsDouble(mv, pool, b);
                mv.visitInsn(D2F);
            } else if (b.type() == ValueType.INT
                    && (b.op() == Expr.BinaryOp.FLOOR_DIV || b.op() == Expr.BinaryOp.FLOOR_MOD
                    || b.op() == Expr.BinaryOp.BIT_AND || b.op() == Expr.BinaryOp.BIT_OR
                    || b.op() == Expr.BinaryOp.MIN || b.op() == Expr.BinaryOp.MAX)) {
                emitAsInt(mv, pool, b);
                mv.visitInsn(I2F);
            } else {
                emitAsFloat(mv, pool, b.lhs());
                emitAsFloat(mv, pool, b.rhs());
                switch (b.op()) {
                    case ADD -> mv.visitInsn(FADD);
                    case SUB -> mv.visitInsn(FSUB);
                    case MUL -> mv.visitInsn(FMUL);
                    default -> mv.visitInsn(FADD);
                }
            }
        } else if (expr instanceof Expr.Query q) {
            emitOpDescCall(mv, pool, q.desc(), q.args());
            convertStackType(mv, q.type(), ValueType.FLOAT);
        } else {
            emitAsDouble(mv, pool, expr); mv.visitInsn(D2F);
        }
    }

    private static void convertStackType(MethodVisitor mv, ValueType from, ValueType to) {
        if (from == to) return;
        switch (to) {
            case INT -> {
                switch (from) {
                    case INT, BOOL -> {}
                    case FLOAT -> mv.visitInsn(F2I);
                    case DOUBLE -> mv.visitInsn(D2I);
                    case VOID -> mv.visitInsn(ICONST_0);
                    default -> { mv.visitInsn(POP); mv.visitInsn(ICONST_0); }
                }
            }
            case DOUBLE -> {
                switch (from) {
                    case DOUBLE -> {}
                    case FLOAT -> mv.visitInsn(F2D);
                    case INT, BOOL -> mv.visitInsn(I2D);
                    case VOID -> mv.visitInsn(DCONST_0);
                    default -> { mv.visitInsn(POP); mv.visitInsn(DCONST_0); }
                }
            }
            case FLOAT -> {
                switch (from) {
                    case FLOAT -> {}
                    case DOUBLE -> mv.visitInsn(D2F);
                    case INT, BOOL -> mv.visitInsn(I2F);
                    case VOID -> mv.visitInsn(FCONST_0);
                    default -> { mv.visitInsn(POP); mv.visitInsn(FCONST_0); }
                }
            }
            default -> {}
        }
    }

    private void emitAsBool(MethodVisitor mv, ConstPool.Builder pool, Expr expr) {
        if (expr instanceof Expr.Const con) {
            mv.visitInsn(con.asBool() ? ICONST_1 : ICONST_0);
            return;
        }
        Label t = new Label(), f = new Label(), done = new Label();
        emitBranch(mv, pool, expr, t, f);
        mv.visitLabel(t); mv.visitInsn(ICONST_1); mv.visitJumpInsn(GOTO, done);
        mv.visitLabel(f); mv.visitInsn(ICONST_0);
        mv.visitLabel(done);
    }

    private void emitAsString(MethodVisitor mv, ConstPool.Builder pool, Expr expr) {
        if (expr instanceof Expr.Const con) {
            emitConstDynamic(mv, pool.add(String.valueOf(con.value())), "Ljava/lang/String;");
            return;
        }
        if (expr instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_DIM)) {
            mv.visitVarInsn(ALOAD, L_DIM);
            return;
        }
        emitAsObject(mv, pool, expr);
        mv.visitMethodInsn(INVOKESTATIC, "java/lang/String", "valueOf", "(Ljava/lang/Object;)Ljava/lang/String;", false);
    }

    private void emitAsEntity(MethodVisitor mv, Expr expr) {
        if (expr instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR)) {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            return;
        }
        mv.visitInsn(ACONST_NULL);
    }

    private void emitAsObject(MethodVisitor mv, ConstPool.Builder pool, Expr expr) {
        if (expr instanceof Expr.Load ld) {
            if (ld.loc().equals(StateLoc.CTX_EXECUTOR)) { mv.visitVarInsn(ALOAD, L_EXECUTOR); return; }
            if (ld.loc().equals(StateLoc.CTX_DIM)) { mv.visitVarInsn(ALOAD, L_DIM); return; }
        }
        if (expr instanceof Expr.Const con) {
            emitConstDynamic(mv, pool.add(con.value()), "Ljava/lang/Object;");
            return;
        }
        mv.visitInsn(ACONST_NULL);
    }

    private void emitHasState(MethodVisitor mv, ConstPool.Builder pool, StateLoc loc) {
        if (loc instanceof StateLoc.Score sc) {
            ScoreSlot slot = sc.slot();
            mv.visitVarInsn(ALOAD, L_LEVEL);
            if (slot.holder() instanceof ScoreHolder.Named n) {
                emitConstDynamic(mv, pool.add(n.name()), "Ljava/lang/String;");
                emitConstDynamic(mv, pool.add(slot.objective()), "Ljava/lang/String;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasNamedScore",
                        "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z", false);
            } else {
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                emitConstDynamic(mv, pool.add(slot.objective()), "Ljava/lang/String;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasEntityScore",
                        "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)Z", false);
            }
            return;
        }
        mv.visitInsn(ICONST_1);
    }

    private void emitReadScoreSlot(MethodVisitor mv, ConstPool.Builder pool, ScoreSlot slot) {
        mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.Named n) {
            emitConstDynamic(mv, pool.add(n.name()), "Ljava/lang/String;");
            emitConstDynamic(mv, pool.add(slot.objective()), "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
        } else {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(mv, pool.add(slot.objective()), "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
        }
    }

    private String jvmReturnDesc(ValueType type) {
        return switch (type) {
            case VOID -> "V";
            case INT -> "I";
            case DOUBLE -> "D";
            case FLOAT -> "F";
            case BOOL -> "Z";
            case STRING -> "Ljava/lang/String;";
            case ENTITY -> abi.entityDesc();
            default -> "Ljava/lang/Object;";
        };
    }

    private static void emitConstDynamic(MethodVisitor mv, int constId, String descriptor) {
        mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, constId));
    }

    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(BIPUSH, v);
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) mv.visitIntInsn(SIPUSH, v);
        else mv.visitLdcInsn(v);
    }

    private static String sanitize(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(Character.isJavaIdentifierPart(c) ? c : '_');
        }
        return sb.length() > 48 ? sb.substring(0, 48) : sb.toString();
    }

    private static final class SafeClassWriter extends ClassWriter {
        SafeClassWriter() {
            super(ClassWriter.COMPUTE_FRAMES | ClassWriter.COMPUTE_MAXS);
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            if (type1.equals(type2)) return type1;
            try {
                return super.getCommonSuperClass(type1, type2);
            } catch (Throwable ignored) {
                return "java/lang/Object";
            }
        }
    }
}
