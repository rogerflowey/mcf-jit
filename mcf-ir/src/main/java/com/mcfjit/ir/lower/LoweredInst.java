package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.*;

import java.util.List;

/**
 * Layer 2 {@code LoweredCFG} instruction set for Orthogonal IR v2 — **22 orthogonal CFG instructions**
 * with zero per-command instructions and zero pre-baked constant-pool remapping.
 */
public sealed interface LoweredInst permits
        LoweredInst.SlotLoad,
        LoweredInst.SlotFlush,
        LoweredInst.CtxSave,
        LoweredInst.CtxRestore,
        LoweredInst.CtxMaterialize,
        LoweredInst.QuotaCheck,
        LoweredInst.WriteStateInst,
        LoweredInst.IntrinsicInst,
        LoweredInst.StoreCommit,
        LoweredInst.SetLastResult,
        LoweredInst.ReadLastResult,
        LoweredInst.WriteLastResult,
        LoweredInst.CondBranch,
        LoweredInst.SwitchInst,
        LoweredInst.Jump,
        LoweredInst.ForkLoopBegin,
        LoweredInst.ForkLoopNext,
        LoweredInst.LoopMarkIter,
        LoweredInst.CallInst,
        LoweredInst.BranchIfCalleeReturned,
        LoweredInst.ReturnInst,
        LoweredInst.ExitInst {

    int sourceLine();

    record SlotLoad(int promotedIdx, ScoreSlot slot, int sourceLine) implements LoweredInst {}
    record SlotFlush(int promotedIdx, ScoreSlot slot, int sourceLine) implements LoweredInst {}

    record CtxSave(int saveSlot, int mask, int sourceLine) implements LoweredInst {}
    record CtxRestore(int saveSlot, int mask, int sourceLine) implements LoweredInst {}
    record CtxMaterialize(int sourceLine) implements LoweredInst {}

    /**
     * If {@code strictOnly == true}, only checks when {@code state.strictQuota} is enabled (exact per-command).
     * If {@code strictOnly == false}, checks batched {@code weight} when {@code !state.strictQuota}.
     * When {@code unconditional == true}, always deducts {@code weight}.
     */
    record QuotaCheck(int weight, int bailoutBlockId, boolean strictOnly, boolean unconditional, int sourceLine) implements LoweredInst {}

    /**
     * Unified state write targeting ANY {@link StateLoc} (Local, 5D Ctx, Score, Storage, EntityField, EntityTag).
     * {@code targetPromotedIdx >= 0} for promoted dummy {@link StateLoc.Score} slots.
     */
    record WriteStateInst(
            StateLoc target,
            Expr value,
            int targetPromotedIdx,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    /**
     * Unified declarative intrinsic call backed by {@link OpRegistry}.
     * Handles {@code ENTITY_SYNC}, {@code TELEPORT}, {@code STORAGE_ACCESS}, {@code SCORE_*},
     * {@code VISUAL_AUDIO}, {@code MACRO_TEMPLATE_LINE}, {@code OPAQUE_ACTION}, and any custom {@link OpDesc}!
     */
    record IntrinsicInst(
            OpDesc desc,
            List<Expr> args,
            int dstLocal,
            boolean captureResult,
            int sourceLine,
            boolean returnRunMode,
            boolean explicitReturnCheck
    ) implements LoweredInst {
        public IntrinsicInst(
                OpDesc desc,
                List<Expr> args,
                int dstLocal,
                boolean captureResult,
                int sourceLine
        ) {
            this(desc, args, dstLocal, captureResult, sourceLine, false, false);
        }

        public IntrinsicInst(
                OpDesc desc,
                List<Expr> args,
                int dstLocal,
                boolean captureResult,
                int sourceLine,
                boolean returnRunMode
        ) {
            this(desc, args, dstLocal, captureResult, sourceLine, returnRunMode, false);
        }
    }

    record StoreCommit(
            StoreMode mode,
            StateLoc sink,
            NumericType numericType,
            double scale,
            int promotedIdx,
            int boundCtxSaveSlot,
            int sourceLine
    ) implements LoweredInst {
        public StoreCommit(StoreMode mode, StateLoc sink, NumericType numericType, double scale, int promotedIdx, int sourceLine) {
            this(mode, sink, numericType, scale, promotedIdx, -1, sourceLine);
        }
    }

    record SetLastResult(boolean success, int result, int sourceLine) implements LoweredInst {}

    /**
     * Snapshots the method's implicit {@code lastSuccess} / {@code lastResult} registers into
     * ordinary {@link StateLoc.Local} slots ({@code -1} skips either output).
     */
    record ReadLastResult(int dstSuccessLocal, int dstResultLocal, int sourceLine) implements LoweredInst {}

    /**
     * Writes arbitrary {@code BOOL} / {@code INT} expressions into the method's implicit
     * {@code lastSuccess} / {@code lastResult} registers.
     */
    record WriteLastResult(Expr success, Expr result, int sourceLine) implements LoweredInst {}

    record CondBranch(
            Expr cond,
            int trueBlockId,
            int falseBlockId,
            boolean writeCountToLastResult,
            int sourceLine
    ) implements LoweredInst {}

    record SwitchInst(
            Expr scrutinee,
            int[] keys,
            int[] targetBlockIds,
            int defaultBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record Jump(int targetBlockId, int sourceLine) implements LoweredInst {
        public Jump(int targetBlockId) { this(targetBlockId, 0); }
    }

    record ForkLoopBegin(
            int loopId,
            SelectorPlan selector,
            EntityRelation relation,
            int elemLocal,
            boolean snapshotRequired,
            int bodyBlockId,
            int emptyBlockId,
            int exitBlockId,
            int sourceLine,
            int hoistedQuotaPerIter
    ) implements LoweredInst {
        public ForkLoopBegin(
                int loopId,
                SelectorPlan selector,
                EntityRelation relation,
                int elemLocal,
                boolean snapshotRequired,
                int bodyBlockId,
                int emptyBlockId,
                int exitBlockId,
                int sourceLine
        ) {
            this(loopId, selector, relation, elemLocal, snapshotRequired,
                    bodyBlockId, emptyBlockId, exitBlockId, sourceLine, -1);
        }
    }

    record ForkLoopNext(
            int loopId,
            int elemLocal,
            int bodyBlockId,
            int exitBlockId,
            int sourceLine,
            boolean skipReturnCheck,
            boolean batchedGuards
    ) implements LoweredInst {
        public ForkLoopNext(
                int loopId,
                int elemLocal,
                int bodyBlockId,
                int exitBlockId,
                int sourceLine
        ) {
            this(loopId, elemLocal, bodyBlockId, exitBlockId, sourceLine, false, false);
        }
    }

    /** Marks entry ({@code isFirstIter=true}) vs backedge ({@code isFirstIter=false}) for MC 1.20.3+ return propagation. */
    record LoopMarkIter(
            int loopId,
            boolean isFirstIter,
            boolean propagateReturn,
            int loopExitBlockId,
            int sourceLine
    ) implements LoweredInst {
        public LoopMarkIter(int loopId, boolean isFirstIter, int sourceLine) {
            this(loopId, isFirstIter, true, -1, sourceLine);
        }
    }

    /** Unified function call ({@link Callee.Direct}, {@link Callee.Tag}, {@link Callee.ParamMacro}, {@link Callee.DynamicMacro}). */
    record CallInst(
            Callee target,
            List<Expr> args,
            int callSiteId,
            SemanticToCfgLowerer.MacroCallDesc macroDesc,
            Object[] prepackedStaticMacroArgs,
            boolean captureResult,
            int bailoutBlockId,
            int sourceLine,
            boolean returnRunMode,
            boolean calleeMayReturn
    ) implements LoweredInst {
        public CallInst(
                Callee target,
                List<Expr> args,
                int callSiteId,
                SemanticToCfgLowerer.MacroCallDesc macroDesc,
                Object[] prepackedStaticMacroArgs,
                boolean captureResult,
                int bailoutBlockId,
                int sourceLine
        ) {
            this(target, args, callSiteId, macroDesc, prepackedStaticMacroArgs,
                    captureResult, bailoutBlockId, sourceLine, false, true);
        }

        public CallInst(
                Callee target,
                List<Expr> args,
                int callSiteId,
                SemanticToCfgLowerer.MacroCallDesc macroDesc,
                Object[] prepackedStaticMacroArgs,
                boolean captureResult,
                int bailoutBlockId,
                int sourceLine,
                boolean returnRunMode
        ) {
            this(target, args, callSiteId, macroDesc, prepackedStaticMacroArgs,
                    captureResult, bailoutBlockId, sourceLine, returnRunMode, true);
        }
    }

    record BranchIfCalleeReturned(
            int returnedBlockId,
            int noReturnBlockId,
            boolean copyToLastResult,
            boolean clearStateReturn,
            int sourceLine
    ) implements LoweredInst {
        public BranchIfCalleeReturned(int returnedBlockId, int noReturnBlockId, int sourceLine) {
            this(returnedBlockId, noReturnBlockId, true, true, sourceLine);
        }
    }

    record ReturnInst(
            Expr value,
            boolean isFail,
            boolean fromLastResult,
            int nonPropLoopId,
            int nonPropLoopExitBlockId,
            int exitBlockId,
            int sourceLine
    ) implements LoweredInst {
        public ReturnInst(Expr value, boolean isFail, boolean fromLastResult, int nonPropLoopId, int exitBlockId, int sourceLine) {
            this(value, isFail, fromLastResult, nonPropLoopId, exitBlockId, exitBlockId, sourceLine);
        }
    }

    record ExitInst(int sourceLine) implements LoweredInst {}
}
