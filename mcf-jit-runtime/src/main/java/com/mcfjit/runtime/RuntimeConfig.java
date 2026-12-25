package com.mcfjit.runtime;

import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;

import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Immutable configuration for {@link TieredCallSiteRuntime}.
 */
public record RuntimeConfig(
        RuntimeAbiSpec abi,
        IrPassPipeline pipeline,
        boolean enableSlotPromotion,
        int splitBudgetBytes,
        int tier1Threshold,
        int asyncCompileOpThreshold,
        boolean verifyBytecodeOnCompile,
        int maxPendingAsyncQueue,
        int statePoolMaxSize,
        boolean enableLayer2Opt,
        UnaryOperator<Object> constPoolLinker,
        boolean strictQuota,
        boolean verifyIrOnCompile,
        boolean enableCfgInlining
) {
    public static final int DEFAULT_TIER1_THRESHOLD = 4;
    public static final int DEFAULT_ASYNC_COMPILE_OP_THRESHOLD = 200;
    public static final int DEFAULT_MAX_PENDING_ASYNC_QUEUE = 1024;
    public static final int DEFAULT_STATE_POOL_MAX_SIZE = 16;

    public RuntimeConfig(
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            int asyncCompileOpThreshold,
            boolean verifyBytecodeOnCompile,
            int maxPendingAsyncQueue,
            int statePoolMaxSize,
            boolean enableLayer2Opt,
            UnaryOperator<Object> constPoolLinker,
            boolean strictQuota,
            boolean verifyIrOnCompile
    ) {
        this(abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                asyncCompileOpThreshold, verifyBytecodeOnCompile, maxPendingAsyncQueue, statePoolMaxSize,
                enableLayer2Opt, constPoolLinker, strictQuota, verifyIrOnCompile, true);
    }

    public RuntimeConfig(
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            int asyncCompileOpThreshold,
            boolean verifyBytecodeOnCompile,
            int maxPendingAsyncQueue,
            int statePoolMaxSize,
            boolean enableLayer2Opt,
            UnaryOperator<Object> constPoolLinker,
            boolean strictQuota
    ) {
        this(abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                asyncCompileOpThreshold, verifyBytecodeOnCompile, maxPendingAsyncQueue, statePoolMaxSize,
                enableLayer2Opt, constPoolLinker, strictQuota, false);
    }

    public RuntimeConfig(
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            int asyncCompileOpThreshold,
            boolean verifyBytecodeOnCompile,
            int maxPendingAsyncQueue,
            int statePoolMaxSize
    ) {
        this(abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                asyncCompileOpThreshold, verifyBytecodeOnCompile, maxPendingAsyncQueue, statePoolMaxSize,
                true, UnaryOperator.identity(), false);
    }

    public RuntimeConfig(
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            int asyncCompileOpThreshold,
            boolean verifyBytecodeOnCompile,
            int maxPendingAsyncQueue,
            int statePoolMaxSize,
            boolean enableLayer2Opt
    ) {
        this(abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                asyncCompileOpThreshold, verifyBytecodeOnCompile, maxPendingAsyncQueue, statePoolMaxSize,
                enableLayer2Opt, UnaryOperator.identity(), false);
    }

    public RuntimeConfig(
            RuntimeAbiSpec abi,
            IrPassPipeline pipeline,
            boolean enableSlotPromotion,
            int splitBudgetBytes,
            int tier1Threshold,
            int asyncCompileOpThreshold,
            boolean verifyBytecodeOnCompile,
            int maxPendingAsyncQueue,
            int statePoolMaxSize,
            boolean enableLayer2Opt,
            UnaryOperator<Object> constPoolLinker
    ) {
        this(abi, pipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                asyncCompileOpThreshold, verifyBytecodeOnCompile, maxPendingAsyncQueue, statePoolMaxSize,
                enableLayer2Opt, constPoolLinker, false);
    }

    public RuntimeConfig {
        Objects.requireNonNull(abi, "abi");
        Objects.requireNonNull(pipeline, "pipeline");
        constPoolLinker = constPoolLinker == null ? UnaryOperator.identity() : constPoolLinker;
        splitBudgetBytes = Math.max(400, splitBudgetBytes);
        tier1Threshold = Math.max(1, tier1Threshold);
        asyncCompileOpThreshold = Math.max(0, asyncCompileOpThreshold);
        maxPendingAsyncQueue = Math.max(1, maxPendingAsyncQueue);
        statePoolMaxSize = Math.max(0, statePoolMaxSize);
    }

    public static Builder builder(RuntimeAbiSpec abi) {
        return new Builder(abi);
    }

    public static RuntimeConfig defaults(RuntimeAbiSpec abi) {
        return builder(abi).build();
    }

    public static final class Builder {
        private final RuntimeAbiSpec abi;
        private IrPassPipeline pipeline = null;
        private boolean enableSlotPromotion = true;
        private int splitBudgetBytes = McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES;
        private int tier1Threshold = DEFAULT_TIER1_THRESHOLD;
        private int asyncCompileOpThreshold = DEFAULT_ASYNC_COMPILE_OP_THRESHOLD;
        private boolean verifyBytecodeOnCompile = false;
        private boolean verifyIrOnCompile = false;
        private int maxPendingAsyncQueue = DEFAULT_MAX_PENDING_ASYNC_QUEUE;
        private int statePoolMaxSize = DEFAULT_STATE_POOL_MAX_SIZE;
        private boolean enableLayer2Opt = true;
        private UnaryOperator<Object> constPoolLinker = UnaryOperator.identity();
        private boolean strictQuota = false;
        private boolean enableCfgInlining = true;

        private Builder(RuntimeAbiSpec abi) {
            this.abi = Objects.requireNonNull(abi, "abi");
        }

        public Builder pipeline(IrPassPipeline pipeline) { this.pipeline = Objects.requireNonNull(pipeline); return this; }
        public Builder enableSlotPromotion(boolean v) { this.enableSlotPromotion = v; return this; }
        public Builder splitBudgetBytes(int v) { this.splitBudgetBytes = v; return this; }
        public Builder tier1Threshold(int v) { this.tier1Threshold = v; return this; }
        public Builder asyncCompileOpThreshold(int v) { this.asyncCompileOpThreshold = v; return this; }
        public Builder verifyBytecodeOnCompile(boolean v) { this.verifyBytecodeOnCompile = v; return this; }
        public Builder verifyIrOnCompile(boolean v) { this.verifyIrOnCompile = v; return this; }
        public Builder maxPendingAsyncQueue(int v) { this.maxPendingAsyncQueue = v; return this; }
        public Builder statePoolMaxSize(int v) { this.statePoolMaxSize = v; return this; }
        public Builder enableLayer2Opt(boolean v) { this.enableLayer2Opt = v; return this; }
        public Builder constPoolLinker(UnaryOperator<Object> linker) {
            this.constPoolLinker = Objects.requireNonNull(linker, "linker");
            return this;
        }
        public Builder strictQuota(boolean v) { this.strictQuota = v; return this; }
        public Builder enableCfgInlining(boolean v) { this.enableCfgInlining = v; return this; }

        public RuntimeConfig build() {
            IrPassPipeline effectivePipeline = pipeline != null
                    ? pipeline
                    : (enableLayer2Opt ? IrPassPipeline.structuralOnly() : IrPassPipeline.allEnabled());
            return new RuntimeConfig(
                    abi, effectivePipeline, enableSlotPromotion, splitBudgetBytes, tier1Threshold,
                    asyncCompileOpThreshold, verifyBytecodeOnCompile, maxPendingAsyncQueue, statePoolMaxSize,
                    enableLayer2Opt, constPoolLinker, strictQuota, verifyIrOnCompile, enableCfgInlining);
        }
    }
}
