package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.*;

import java.util.List;
import java.util.Map;

/**
 * Layer 2 {@code LoweredCFG} instructions with explicit scoreboard slot load/flush,
 * lazy context materialization, quota checks, structured loop headers, and lexical store commits.
 */
public sealed interface LoweredInst permits
        LoweredInst.SlotLoad,
        LoweredInst.SlotFlush,
        LoweredInst.CtxSave,
        LoweredInst.CtxRestore,
        LoweredInst.CtxApplyDelta,
        LoweredInst.CtxMaterialize,
        LoweredInst.QuotaCheck,
        LoweredInst.ScoreArith,
        LoweredInst.StorageAccess,
        LoweredInst.EntityRead,
        LoweredInst.EntityWrite,
        LoweredInst.EntityBatchWrite,
        LoweredInst.TeleportInst,
        LoweredInst.TagInst,
        LoweredInst.BlockCheck,
        LoweredInst.PredCheck,
        LoweredInst.StoreCommit,
        LoweredInst.SetLastResult,
        LoweredInst.CondBranch,
        LoweredInst.ScoreSwitchInst,
        LoweredInst.Jump,
        LoweredInst.ForkLoopBegin,
        LoweredInst.ForkLoopNext,
        LoweredInst.TailLoopBegin,
        LoweredInst.TailLoopStep,
        LoweredInst.DirectCall,
        LoweredInst.TagCall,
        LoweredInst.ParamMacroInvoke,
        LoweredInst.DynamicMacroInvoke,
        LoweredInst.VisualAudioInvoke,
        LoweredInst.MacroOpaqueInvoke,
        LoweredInst.OpaqueInvoke,
        LoweredInst.BranchIfCalleeReturned,
        LoweredInst.ReturnInst,
        LoweredInst.ExitInst {

    int sourceLine();

    record SlotLoad(int promotedIdx, ScoreSlot slot, int sourceLine) implements LoweredInst {}
    record SlotFlush(int promotedIdx, ScoreSlot slot, int sourceLine) implements LoweredInst {}

    record CtxSave(int saveSlot, int mask, int sourceLine) implements LoweredInst {}
    record CtxRestore(int saveSlot, int mask, int sourceLine) implements LoweredInst {}
    record CtxApplyDelta(CtxDelta delta, int deltaConstId, int sourceLine) implements LoweredInst {}
    record CtxMaterialize(int sourceLine) implements LoweredInst {}

    /**
     * If {@code strictOnly == true}, only executes when {@code state.strictQuota} is enabled (per-command exact check).
     * If {@code strictOnly == false}, executes batched {@code state.remainingQuota -= weight} when {@code !state.strictQuota}.
     * When {@code unconditional == true}, always deducts {@code weight}.
     */
    record QuotaCheck(int weight, int bailoutBlockId, boolean strictOnly, boolean unconditional, int sourceLine) implements LoweredInst {}

    record ScoreArith(
            ScoreSlot dst,
            int dstPromotedIdx,
            ScoreArithKind op,
            ScoreOperand rhs,
            int rhsPromotedIdx,
            int dstObjConstId,
            int dstHolderConstId,
            int rhsObjConstId,
            int rhsHolderConstId,
            int opDescConstId,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record StorageAccess(
            ResourceId ns,
            int nsConstId,
            CompiledPath path,
            int pathConstId,
            StorageOpKind op,
            NbtValueExpr value,
            int valueConstId,
            double scale,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record EntityRead(
            EntityRef target,
            int targetConstId,
            EntityFieldId field,
            int fieldConstId,
            int dstLocal,
            double scale,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record EntityWrite(
            EntityRef target,
            int targetConstId,
            EntityFieldId field,
            int fieldConstId,
            ValueExpr value,
            int valueConstId,
            int sourceLine
    ) implements LoweredInst {}

    record EntityBatchWrite(
            EntityRef target,
            int targetConstId,
            List<FieldWriteEntry> writes,
            int writesConstId,
            int sourceLine
    ) implements LoweredInst {}

    record TeleportInst(
            EntityRef target,
            int targetConstId,
            CoordExpr pos,
            RotExpr rot,
            int posConstId,
            int rotConstId,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record TagInst(
            EntityRef target,
            int targetConstId,
            String tag,
            int tagConstId,
            boolean add,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record BlockCheck(
            CoordExpr pos,
            BlockMatcher matcher,
            int posConstId,
            int matcherConstId,
            int dstLocal,
            int sourceLine
    ) implements LoweredInst {}

    record PredCheck(
            PredExpr pred,
            int predConstId,
            int dstLocal,
            int sourceLine
    ) implements LoweredInst {}

    record StoreCommit(
            StoreMode mode,
            StoreTarget target,
            int promotedIdx,
            int targetConstId,
            int sourceLine
    ) implements LoweredInst {}

    record SetLastResult(boolean success, int result, int sourceLine) implements LoweredInst {}

    record CondBranch(
            CondExpr cond,
            int condConstId,
            boolean negated,
            int trueBlockId,
            int falseBlockId,
            boolean writeCountToLastResult,
            int sourceLine
    ) implements LoweredInst {}

    record ScoreSwitchInst(
            ScoreSlot slot,
            int promotedIdx,
            int holderConstId,
            int objConstId,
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
            int selectorConstId,
            boolean atEntity,
            boolean snapshotRequired,
            EntityRelation onRelation,
            int relationConstId,
            int bodyBlockId,
            int emptyBlockId,
            int exitBlockId,
            int sourceLine
    ) implements LoweredInst {
        public ForkLoopBegin(int loopId, SelectorPlan selector, int selectorConstId, boolean atEntity, boolean snapshotRequired,
                             int bodyBlockId, int emptyBlockId, int exitBlockId, int sourceLine) {
            this(loopId, selector, selectorConstId, atEntity, snapshotRequired, null, -1, bodyBlockId, emptyBlockId, exitBlockId, sourceLine);
        }
    }

    record ForkLoopNext(
            int loopId,
            boolean atEntity,
            int bodyBlockId,
            int exitBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record TailLoopBegin(
            int loopId,
            CtxDelta stepDelta,
            int stepDeltaConstId,
            boolean hoistLocalStep,
            int blockQuotaWeight,
            int bodyBlockId,
            int exitBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record TailLoopStep(
            int loopId,
            CtxDelta stepDelta,
            int stepDeltaConstId,
            boolean hoistLocalStep,
            int blockQuotaWeight,
            int bodyBlockId,
            int exitBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record DirectCall(
            ResourceId target,
            int callSiteId,
            int targetConstId,
            boolean captureResult,
            int bailoutBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record TagCall(
            ResourceId tagId,
            int callSiteId,
            int tagConstId,
            boolean captureResult,
            int bailoutBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record ParamMacroInvoke(
            ResourceId target,
            Map<String, ValueExpr> boundArgs,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            int descConstId,
            int staticArgsConstId,
            int callSiteId,
            boolean captureResult,
            int bailoutBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record DynamicMacroInvoke(
            ResourceId target,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            Map<String, ValueExpr> inlineArgs,
            int descConstId,
            int callSiteId,
            boolean captureResult,
            int bailoutBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record VisualAudioInvoke(
            VisualAudioKind kind,
            int actionConstId,
            String rawText,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record MacroOpaqueInvoke(
            int templateConstId,
            String rawTemplate,
            int paramNamesConstId,
            boolean isBarrier,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record OpaqueInvoke(
            int actionConstId,
            String rawText,
            boolean captureResult,
            int sourceLine
    ) implements LoweredInst {}

    record BranchIfCalleeReturned(
            int returnedBlockId,
            int noReturnBlockId,
            int sourceLine
    ) implements LoweredInst {}

    record ReturnInst(
            ValueExpr value,
            int valueConstId,
            boolean isFail,
            boolean fromLastResult,
            int nonPropTailLoopId,
            int exitBlockId,
            int sourceLine
    ) implements LoweredInst {
        public ReturnInst(ValueExpr value, int valueConstId, boolean isFail, boolean fromLastResult, int exitBlockId, int sourceLine) {
            this(value, valueConstId, isFail, fromLastResult, -1, exitBlockId, sourceLine);
        }
    }

    /**
     * Function epilogue terminator: flushes promoted slots (already emitted right before ExitInst) and returns.
     */
    record ExitInst(int sourceLine) implements LoweredInst {}
}
