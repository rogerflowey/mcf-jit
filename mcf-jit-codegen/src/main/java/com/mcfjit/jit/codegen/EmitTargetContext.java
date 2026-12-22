package com.mcfjit.jit.codegen;

import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.MethodVisitor;

import java.util.function.Function;

/**
 * Lightweight target-method local-layout adapter parameterizing {@link ExprBytecodeEmitter}
 * across compiled functions, outlined CFG regions, and standalone predicates (ADR-8).
 */
public interface EmitTargetContext {

    record LocalSlot(int jvmSlot, ValueType type) {}

    MethodVisitor mv();

    RuntimeAbiSpec abi();

    ConstPool.Builder pool();

    int stateSlot();

    int levelSlot();

    int executorSlot();

    int xSlot();

    int ySlot();

    int zSlot();

    /** Returns {@code -1} when yaw is absent in this target signature (e.g. standalone predicate). */
    int yawSlot();

    /** Returns {@code -1} when pitch is absent in this target signature. */
    int pitchSlot();

    /** Returns {@code -1} when anchor/ctxFlags is absent in this target signature. */
    int flagsSlot();

    /** Returns {@code -1} when macro args array is absent in this target signature. */
    int macroArgsSlot();

    /**
     * Emits bytecode pushing the runtime {@code Object[]} macro-arguments array onto the stack
     * (or {@code null} when absent / unnecessary).
     * <p>
     * In unboxed fused mode with lazy on-demand boxing, materializes and caches the {@code Object[]}
     * strictly when {@code needed} is {@code true}, keeping pure native execution paths zero-alloc.
     */
    default void emitLoadMacroArgsOrNull(boolean needed) {
        int slot = macroArgsSlot();
        if (slot >= 0) {
            mv().visitVarInsn(org.objectweb.asm.Opcodes.ALOAD, slot);
        } else {
            mv().visitInsn(org.objectweb.asm.Opcodes.ACONST_NULL);
        }
    }

    /** Scratch {@code int} local slot used for bounded {@code Expr.InRange} evaluation. */
    int scratchIntSlot();

    /** ConstPool ID of {@code List<String>} macro parameter names, or {@code -1} if unavailable. */
    int paramNamesConstId();

    /** Returns macro parameter index for {@code paramName}, or {@code -1} if not a macro function. */
    int paramIndex(String paramName);

    /**
     * Optional Wave R3 unboxed macro-arg JVM local slot for {@code paramIndex}, or {@code null}
     * when macro arguments are passed in boxed {@code Object[]} via {@link #macroArgsSlot()}.
     */
    default LocalSlot unboxedMacroArg(int paramIndex) {
        return null;
    }

    /** Returns promoted scoreboard slot index {@code >= 0}, or {@code -1} if not promoted. */
    int promotedIndexOf(ScoreSlot slot);

    /** Returns JVM local slot holding promoted scoreboard register {@code promotedIdx}. */
    int promotedLocalSlot(int promotedIdx);

    /** Returns JVM {@code long} local slot holding promoted scoreboard presence bitmask, or {@code -1}. */
    int presentMaskSlot();

    /** Returns JVM local slot info for IR local {@code irLocalId}, or {@code null} if absent. */
    LocalSlot irLocal(int irLocalId);

    /**
     * Optional ADR-8 compile-time residual predicate decoder converting a residual leaf JSON/SNBT string
     * into a pre-decoded condition object stored directly in {@link ConstPool} ({@code classData}).
     */
    default Function<String, Object> residualPredicateDecoder() {
        return null;
    }

    /**
     * When {@code true}, non-String {@link ConstPool} loads use a single shared {@code ConstantDynamic}
     * {@code Object[]} + {@code AALOAD} (1 {@code BootstrapMethods} entry for unlimited constants).
     */
    default boolean useIndexedConstPool() {
        return false;
    }

    /**
     * Returns {@code true} if plain {@code String} literal {@code s} may be emitted directly via
     * standard {@code LDC} without risking JVM {@code u2} constant-pool exhaustion.
     */
    default boolean allowDirectLdcString(String s) {
        return true;
    }
}
