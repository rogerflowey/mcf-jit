package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;

import java.lang.invoke.MethodType;
import java.util.Collections;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles standalone Orthogonal IR v2 predicate {@link Expr}s into unloadable Java 21 ({@code V21})
 * hidden-class static predicate methods via OW2 ASM (ADR-8):
 * <pre>{@code
 *   public static boolean test(
 *       JitExecState state,
 *       Level level,
 *       Entity executor,
 *       double x, double y, double z
 *   )
 * }</pre>
 * <p>
 * Converged onto the shared {@link ExprBytecodeEmitter} and {@link CfgMethodOutliner}:
 * <ul>
 *   <li>ZERO duplicated expression/branch emission (eliminating emitter drift)</li>
 *   <li>Automatic CFG region outlining below {@link #splitBudgetBytes()} for oversized predicates</li>
 *   <li>Compile-time decoded residual {@code LootItemCondition} leaves stored directly in {@code classData}
 *       via {@link com.mcfjit.jit.abi.RuntimeBridgeContract#EVAL_DECODED_PREDICATE} (zero runtime re-parsing)</li>
 *   <li>Strictly ZERO {@code net.minecraft.*} references</li>
 * </ul>
 */
public final class PredicateBytecodeCompiler {

    private static final AtomicInteger PRED_CLASS_SEQ = new AtomicInteger(1);

    // Fixed parameter JVM local slots
    private static final int L_STATE    = 0;
    private static final int L_LEVEL    = 1;
    private static final int L_EXECUTOR = 2;
    private static final int L_X        = 3; // double (3, 4)
    private static final int L_Y        = 5; // double (5, 6)
    private static final int L_Z        = 7; // double (7, 8)
    private static final int L_SCRATCH0 = 9; // int

    public record CompiledPredicateArtifact(
            String debugName,
            String classInternalName,
            String entryMethodName,
            byte[] bytecode,
            ConstPool constPool,
            Map<String, Integer> methodBytecodeSizes
    ) {
        public CompiledPredicateArtifact {
            methodBytecodeSizes = methodBytecodeSizes == null
                    ? Collections.emptyMap()
                    : Collections.unmodifiableMap(methodBytecodeSizes);
        }

        /** Source-compatible 5-arg constructor measuring method sizes automatically. */
        public CompiledPredicateArtifact(
                String debugName,
                String classInternalName,
                String entryMethodName,
                byte[] bytecode,
                ConstPool constPool
        ) {
            this(debugName, classInternalName, entryMethodName, bytecode, constPool,
                    bytecode != null ? HiddenClassLoader.measureMethodBytecodeSizes(bytecode) : Map.of());
        }

        public int methodCount() {
            return Math.max(1, methodBytecodeSizes.size());
        }
    }

    private final RuntimeAbiSpec abi;
    private final int splitBudgetBytes;

    public PredicateBytecodeCompiler(RuntimeAbiSpec abi) {
        this(abi, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
    }

    public PredicateBytecodeCompiler(RuntimeAbiSpec abi, int splitBudgetBytes) {
        this.abi = Objects.requireNonNull(abi, "abi");
        this.splitBudgetBytes = Math.max(400, splitBudgetBytes);
    }

    public RuntimeAbiSpec abi() {
        return abi;
    }

    public int splitBudgetBytes() {
        return splitBudgetBytes;
    }

    public String predicateMethodDesc() {
        return "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc() + "DDD)Z";
    }

    public MethodType predicateMethodType() {
        return MethodType.methodType(
                boolean.class,
                JitExecState.class,
                abi.levelClass(),
                abi.entityClass(),
                double.class, double.class, double.class
        );
    }

    public CompiledPredicateArtifact compile(String debugName, Expr predicateExpr) {
        return compile(debugName, predicateExpr, null);
    }

    /**
     * Compiles {@code predicateExpr} using the shared {@link ExprBytecodeEmitter}.
     * <p>
     * When {@code residualLeafDecoder} is non-null, any residual {@link OpRegistry#PREDICATE_EVAL_INLINE}
     * leaf decoded to a non-null condition object is embedded directly in {@code ConstPool} ({@code classData})
     * and invoked via {@link com.mcfjit.jit.abi.RuntimeBridgeContract#EVAL_DECODED_PREDICATE}.
     * When the generated method exceeds {@link #splitBudgetBytes()}, automatically outlines via
     * {@link CfgMethodOutliner}.
     */
    public CompiledPredicateArtifact compile(
            String debugName,
            Expr predicateExpr,
            Function<String, Object> residualLeafDecoder
    ) {
        Objects.requireNonNull(predicateExpr, "predicateExpr");
        Expr folded = Mem2RegAndDsePass.foldExpr(predicateExpr);
        String name = (debugName == null || debugName.isEmpty()) ? "pred" : debugName;
        String className = HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "McfPred$" + sanitize(name) + "$" + PRED_CLASS_SEQ.getAndIncrement();

        try {
            for (boolean indexed : new boolean[]{false, true}) {
                ConstPool.Builder pool = ConstPool.builder();
                ClassEmitState classState = new ClassEmitState(className, indexed);
                ClassWriter cw = new SafeClassWriter();
                cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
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
                    EmitTargetContext ctx = predicateEmitContext(mv, abi, pool, L_SCRATCH0, residualLeafDecoder, classState);
                    ExprBytecodeEmitter.emitBranchOnExpr(ctx, folded, onTrue, onFalse);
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

                byte[] bytes = cw.toByteArray();
                Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
                if (sizes.getOrDefault("test", 0) > splitBudgetBytes) {
                    break;
                }
                if (!indexed && pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                    continue;
                }
                return new CompiledPredicateArtifact(name, className, "test", bytes, pool.build(), sizes);
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to generic CFG Region Outliner!
        }

        // Oversized predicate -> outline cleanly into < splitBudgetBytes regions with zero spill!
        String outlinedClassName = HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "McfPred$" + sanitize(name) + "$" + PRED_CLASS_SEQ.getAndIncrement();
        return CfgMethodOutliner.compileOutlinedPredicate(
                abi, name, outlinedClassName, predicateMethodDesc(), folded, splitBudgetBytes, residualLeafDecoder);
    }

    /**
     * Compiles a whole-tree pre-decoded residual condition (e.g. an opaque or modded {@code LootItemCondition})
     * stored directly in {@code ConstPool} ({@code classData}) with zero runtime re-parsing (ADR-8).
     */
    public CompiledPredicateArtifact compileDecodedResidual(String debugName, Object compiledCondition) {
        Objects.requireNonNull(compiledCondition, "compiledCondition");
        String name = (debugName == null || debugName.isEmpty()) ? "pred_residual" : debugName;
        String className = HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "McfPred$" + sanitize(name) + "$" + PRED_CLASS_SEQ.getAndIncrement();

        ConstPool.Builder pool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource("predicate/" + name, null);

        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "test", predicateMethodDesc(), null, null);
        mv.visitCode();
        EmitTargetContext ctx = predicateEmitContext(mv, abi, pool, L_SCRATCH0, null, new ClassEmitState(className, false));
        ExprBytecodeEmitter.emitEvalDecodedPredicateCall(ctx, compiledCondition);
        mv.visitInsn(IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
        cw.visitEnd();

        byte[] bytes = cw.toByteArray();
        return new CompiledPredicateArtifact(name, className, "test", bytes, pool.build(),
                HiddenClassLoader.measureMethodBytecodeSizes(bytes));
    }

    public HiddenClassLoader.LoadedClass compileAndLoad(String debugName, Expr predicateExpr) {
        return compileAndLoad(debugName, predicateExpr, null);
    }

    public HiddenClassLoader.LoadedClass compileAndLoad(
            String debugName,
            Expr predicateExpr,
            Function<String, Object> residualLeafDecoder
    ) {
        return compileAndLoad(debugName, predicateExpr, residualLeafDecoder, null);
    }

    public HiddenClassLoader.LoadedClass compileAndLoad(
            String debugName,
            Expr predicateExpr,
            Function<String, Object> residualLeafDecoder,
            UnaryOperator<Object> constPoolLinker
    ) {
        CompiledPredicateArtifact art = compile(debugName, predicateExpr, residualLeafDecoder);
        if (HiddenClassLoader.isGlobalVerifyEnabled()) {
            HiddenClassLoader.verifyBytecode(art.bytecode(), abi.levelClass().getClassLoader());
        }
        ConstPool pool = (constPoolLinker != null) ? art.constPool().map(constPoolLinker) : art.constPool();
        return HiddenClassLoader.defineHidden(art.bytecode(), pool, art.entryMethodName(), predicateMethodType());
    }

    static EmitTargetContext predicateEmitContext(
            MethodVisitor mv,
            RuntimeAbiSpec abi,
            ConstPool.Builder pool,
            int scratchIntSlot,
            Function<String, Object> residualLeafDecoder,
            ClassEmitState classState
    ) {
        return new EmitTargetContext() {
            @Override public MethodVisitor mv() { return mv; }
            @Override public RuntimeAbiSpec abi() { return abi; }
            @Override public ConstPool.Builder pool() { return pool; }
            @Override public int stateSlot() { return L_STATE; }
            @Override public int levelSlot() { return L_LEVEL; }
            @Override public int executorSlot() { return L_EXECUTOR; }
            @Override public int xSlot() { return L_X; }
            @Override public int ySlot() { return L_Y; }
            @Override public int zSlot() { return L_Z; }
            @Override public int yawSlot() { return -1; }
            @Override public int pitchSlot() { return -1; }
            @Override public int flagsSlot() { return -1; }
            @Override public int macroArgsSlot() { return -1; }
            @Override public int scratchIntSlot() { return scratchIntSlot; }
            @Override public int paramNamesConstId() { return -1; }
            @Override public int paramIndex(String paramName) { return -1; }
            @Override public int promotedIndexOf(ScoreSlot slot) { return -1; }
            @Override public int promotedLocalSlot(int promotedIdx) { return -1; }
            @Override public int presentMaskSlot() { return -1; }
            @Override public LocalSlot irLocal(int irLocalId) { return null; }
            @Override public Function<String, Object> residualPredicateDecoder() { return residualLeafDecoder; }
            @Override public boolean useIndexedConstPool() { return classState != null && classState.useIndexedConstPool; }
            @Override public boolean allowDirectLdcString(String s) { return classState == null || classState.allowDirectLdcString(s); }
        };
    }

    private static String sanitize(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            sb.append(Character.isJavaIdentifierPart(c) ? c : '_');
        }
        return sb.length() > 48 ? sb.substring(0, 48) : sb.toString();
    }
}
