package com.mcfjit.ir.model;

import com.mcfjit.ir.analysis.EffectSummary;

import java.util.List;
import java.util.Objects;

/**
 * Declarative operation descriptor registered in {@link OpRegistry}.
 * <p>
 * Adding a new Minecraft command or query ONLY requires adding an {@link OpDesc} entry in
 * {@link OpRegistry} and a lifter rule — ZERO modifications to {@link IrOp}, {@code EffectAnalyzer},
 * {@code LicmPass}, {@code Mem2RegAndDsePass}, {@code RedundantFenceElimPass},
 * {@code SemanticToCfgLowerer}, or {@code McfBytecodeCompiler}!
 */
public final class OpDesc {

    public enum OpCategory {
        /** Side-effecting world/entity/score/storage command. */
        ACTION,
        /** Read-only / pure query usable inside {@link Expr.Query} or {@link IrOp.Intrinsic}. */
        QUERY,
        /** Pure mathematical/functional intrinsic eligible for generic LICM &amp; DSE! */
        PURE_FUNC,
        // === PREDICATE IR V2 ===
        /** Non-deterministic RNG query (e.g. {@code random_chance}): NEVER hoisted by LICM, CSE'd, or reordered! */
        IMPURE_RNG,
        /** Explicit synchronization fence (e.g. {@code entity.sync}) handled by {@code RedundantFenceElimPass}. */
        FENCE,
        /** Non-mutating client visual/audio feedback ({@code particle}, {@code playsound}, {@code tellraw}, {@code title}). */
        VISUAL_AUDIO,
        /** Per-line hybrid macro fallback template. */
        MACRO_TEMPLATE,
        /** Opaque fallback command with world barrier semantics. */
        OPAQUE
    }

    public enum ArgKind {
        INT,
        DOUBLE,
        FLOAT,
        BOOL,
        STRING,
        ENTITY,
        LEVEL,
        /** Compile-time constant descriptor passed via {@code ConstantDynamic} as {@code Ljava/lang/Object;}. */
        CONST_OBJ,
        /** Dynamic runtime SSA object expression passed as {@code Ljava/lang/Object;} (unlike {@link #CONST_OBJ}, which embeds a compile-time constant via {@code ConstantDynamic}). */
        OBJECT
    }

    @FunctionalInterface
    public interface EffectFn {
        EffectSummary compute(List<Expr> args, IrPack pack);
    }

    private final String name;
    private final OpCategory category;
    private final ValueType returnType;
    private final List<ArgKind> argKinds;
    private final int metadataArgCount;
    private final boolean needsState;
    private final boolean needsLevel;
    private final boolean needsExecutor;
    private final boolean needsPos;
    private final boolean needsMacroContext;
    private final boolean materializeCtx;
    private final boolean countsQuota;
    private final boolean producesResult;
    private final int queryCost;
    private final String abiMethodName;
    private final EffectFn effectFn;

    public OpDesc(
            String name,
            OpCategory category,
            ValueType returnType,
            List<ArgKind> argKinds,
            boolean needsState,
            boolean needsLevel,
            boolean needsExecutor,
            boolean needsPos,
            boolean needsMacroContext,
            boolean materializeCtx,
            boolean countsQuota,
            boolean producesResult,
            int queryCost,
            String abiMethodName,
            EffectFn effectFn
    ) {
        this(name, category, returnType, argKinds, 0,
                needsState, needsLevel, needsExecutor, needsPos, needsMacroContext,
                materializeCtx, countsQuota, producesResult, queryCost, abiMethodName, effectFn);
    }

    public OpDesc(
            String name,
            OpCategory category,
            ValueType returnType,
            List<ArgKind> argKinds,
            int metadataArgCount,
            boolean needsState,
            boolean needsLevel,
            boolean needsExecutor,
            boolean needsPos,
            boolean needsMacroContext,
            boolean materializeCtx,
            boolean countsQuota,
            boolean producesResult,
            int queryCost,
            String abiMethodName,
            EffectFn effectFn
    ) {
        this.name = Objects.requireNonNull(name, "name");
        this.category = Objects.requireNonNull(category, "category");
        this.returnType = Objects.requireNonNull(returnType, "returnType");
        this.argKinds = List.copyOf(Objects.requireNonNull(argKinds, "argKinds"));
        if (metadataArgCount < 0) {
            throw new IllegalArgumentException("metadataArgCount must be >= 0: " + metadataArgCount);
        }
        this.metadataArgCount = metadataArgCount;
        this.needsState = needsState;
        this.needsLevel = needsLevel;
        this.needsExecutor = needsExecutor;
        this.needsPos = needsPos;
        this.needsMacroContext = needsMacroContext;
        this.materializeCtx = materializeCtx;
        this.countsQuota = countsQuota;
        this.producesResult = producesResult;
        this.queryCost = queryCost;
        this.abiMethodName = Objects.requireNonNull(abiMethodName, "abiMethodName");
        this.effectFn = Objects.requireNonNull(effectFn, "effectFn");
    }

    public String name() { return name; }
    public OpCategory category() { return category; }
    public ValueType returnType() { return returnType; }
    public List<ArgKind> argKinds() { return argKinds; }
    /** Number of optional trailing IR-only metadata arguments (not emitted to the runtime ABI call). */
    public int metadataArgCount() { return metadataArgCount; }
    public int minArgCount() { return argKinds.size(); }
    public int maxArgCount() { return argKinds.size() + metadataArgCount; }
    public boolean acceptsArgCount(int count) { return count >= argKinds.size() && count <= argKinds.size() + metadataArgCount; }
    public boolean needsState() { return needsState; }
    public boolean needsLevel() { return needsLevel; }
    public boolean needsExecutor() { return needsExecutor; }
    public boolean needsPos() { return needsPos; }
    public boolean needsMacroContext() { return needsMacroContext; }
    public boolean materializeCtx() { return materializeCtx; }
    public boolean countsQuota() { return countsQuota; }
    public boolean producesResult() { return producesResult; }
    public int queryCost() { return queryCost; }
    public String abiMethodName() { return abiMethodName; }
    public EffectFn effectFn() { return effectFn; }

    public EffectSummary computeEffect(List<Expr> args, IrPack pack) {
        EffectSummary eff = effectFn.compute(args, pack);
        return eff != null ? eff : EffectSummary.OPAQUE_BARRIER;
    }

    public boolean isPure() {
        return category == OpCategory.PURE_FUNC;
    }

    // === PREDICATE IR V2 ===
    public boolean isImpureRng() {
        return category == OpCategory.IMPURE_RNG;
    }

    public boolean isFence() {
        return category == OpCategory.FENCE;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        return (o instanceof OpDesc other) && this.name.equals(other.name);
    }

    @Override
    public int hashCode() {
        return name.hashCode();
    }

    @Override
    public String toString() {
        return "OpDesc[" + name + "]";
    }

    public static Builder builder(String name, String abiMethodName) {
        return new Builder(name, abiMethodName);
    }

    /**
     * Convenience builder factory for {@link OpCategory#QUERY} micro-ops ({@code countsQuota = false},
     * {@code producesResult = false}).
     * <p>
     * <b>Fail-closed default</b>: until {@link Builder#pure()}, {@link Builder#effect(EffectSummary)},
     * or {@link Builder#effectFn(EffectFn)} is explicitly called, {@link Builder#build()} defaults to
     * {@link EffectSummary#OPAQUE_BARRIER} so new queries can never be unsoundly CSE'd or LICM'd.
     */
    public static Builder query(String name, String abiMethodName) {
        return new Builder(name, abiMethodName)
                .category(OpCategory.QUERY)
                .countsQuota(false)
                .producesResult(false);
    }

    public static final class Builder {
        private final String name;
        private final String abiMethodName;
        private OpCategory category = OpCategory.ACTION;
        private ValueType returnType = ValueType.VOID;
        private List<ArgKind> argKinds = List.of();
        private int metadataArgCount = 0;
        private boolean needsState = false;
        private boolean needsLevel = false;
        private boolean needsExecutor = false;
        private boolean needsPos = false;
        private boolean needsMacroContext = false;
        private boolean materializeCtx = false;
        private boolean countsQuota = true;
        private boolean producesResult = false;
        private int queryCost = 10;
        private EffectFn effectFn = null;

        private Builder(String name, String abiMethodName) {
            this.name = name;
            this.abiMethodName = abiMethodName;
        }

        public Builder category(OpCategory c) { this.category = Objects.requireNonNull(c, "category"); return this; }
        public Builder returnType(ValueType t) { this.returnType = Objects.requireNonNull(t, "returnType"); return this; }
        public Builder argKinds(ArgKind... kinds) { this.argKinds = List.of(kinds); return this; }
        public Builder metadataArgCount(int count) { this.metadataArgCount = count; return this; }
        public Builder needsState(boolean v) { this.needsState = v; return this; }
        public Builder needsLevel(boolean v) { this.needsLevel = v; return this; }
        public Builder needsExecutor(boolean v) { this.needsExecutor = v; return this; }
        public Builder needsPos(boolean v) { this.needsPos = v; return this; }
        public Builder needsMacroContext(boolean v) { this.needsMacroContext = v; return this; }
        public Builder materializeCtx(boolean v) { this.materializeCtx = v; return this; }
        public Builder countsQuota(boolean v) { this.countsQuota = v; return this; }
        public Builder producesResult(boolean v) { this.producesResult = v; return this; }
        public Builder queryCost(int v) { this.queryCost = v; return this; }
        /** Explicitly marks this operation as {@link EffectSummary#PURE} (state-independent &amp; side-effect-free). */
        public Builder pure() { this.effectFn = (args, pack) -> EffectSummary.PURE; return this; }
        public Builder effect(EffectSummary fixed) {
            Objects.requireNonNull(fixed, "fixed");
            this.effectFn = (args, pack) -> fixed;
            return this;
        }
        public Builder effectFn(EffectFn fn) {
            this.effectFn = Objects.requireNonNull(fn, "fn");
            return this;
        }

        public OpDesc build() {
            // Fail-closed default: any op (including QUERY / PURE_FUNC) built without explicit
            // .pure(), .effect(...), or .effectFn(...) defaults to OPAQUE_BARRIER so future ops
            // can never silently become unsoundly CSE'd, LICM'd, or DSE'd.
            EffectFn resolvedEffect = this.effectFn != null
                    ? this.effectFn
                    : (args, pack) -> EffectSummary.OPAQUE_BARRIER;
            return new OpDesc(name, category, returnType, argKinds, metadataArgCount,
                    needsState, needsLevel, needsExecutor, needsPos, needsMacroContext,
                    materializeCtx, countsQuota, producesResult, queryCost, abiMethodName, resolvedEffect);
        }
    }
}
