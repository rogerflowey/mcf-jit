package com.mcfjit.ir.lower;

import com.mcfjit.ir.model.OpDesc;
import com.mcfjit.ir.model.OpRegistry;

import java.util.List;

/**
 * Single source of truth shared across {@code CfgDsePass} ({@code :mcf-ir}),
 * {@code CfgMethodOutliner} ({@code :mcf-jit-codegen}), and {@code McfBytecodeCompiler}
 * ({@code :mcf-jit-codegen}) defining which Layer-2 CFG barrier windows are lowered with
 * Stage 3B Shadow Spill Frames + {@code callbackSeq} optimistic reload guards.
 */
public final class ShadowSpillPolicy {

    private ShadowSpillPolicy() {}

    /**
     * A matched contiguous shadow-spill barrier window inside a single {@link BasicBlock}:
     * {@code insts[startIdx .. endExclusive - 1]} has shape
     * {@code [SlotFlush*] -> [CtxMaterialize?] -> barrierInst -> [SlotLoad*]}
     * with {@code (flushMask | reloadMask) != 0L}.
     */
    public record BarrierWindow(
            int startIdx,
            int barrierIdx,
            int endExclusive,
            long flushMask,
            long reloadMask,
            int ctxMaterializeIdx
    ) {}

    /**
     * Returns {@code true} iff {@code inst} is a non-function external / callback-capable / opaque
     * command barrier eligible for Shadow Spill Frame lowering.
     * <p>
     * Explicitly EXCLUDES JIT function calls ({@code CallInst}, {@code FN_INVOKE_RESOLVED},
     * {@code FN_INVOKE_RESOLVED_WITH_DATA}, {@code CALL_FUNCTION_PRED}, {@code QUERY_CALL_FUNCTION_DYN})
     * and direct scoreboard intrinsics.
     */
    public static boolean isEligibleBarrier(LoweredInst inst) {
        if (!(inst instanceof LoweredInst.IntrinsicInst ii)) {
            return false;
        }
        OpDesc desc = ii.desc();
        return desc == OpRegistry.VANILLA_ACTION_CMD
                || desc == OpRegistry.TEMPLATE_ACTION_CMD
                || desc == OpRegistry.ANNOTATED_OPAQUE_CMD
                || desc == OpRegistry.OPAQUE_ACTION
                || desc == OpRegistry.MACRO_TEMPLATE_LINE
                || desc == OpRegistry.ENTITY_KILL
                || desc == OpRegistry.ITEM_ENTITY_OP;
    }

    /**
     * Attempts to match a contiguous shadow-spill barrier window starting at {@code startIdx} in {@code insts}.
     * Returns {@code null} if {@code startIdx} does not begin an eligible window with at least one
     * {@code SlotFlush} or {@code SlotLoad} on promoted slot indices {@code 0..63}.
     */
    public static BarrierWindow matchWindowAt(List<LoweredInst> insts, int startIdx) {
        int n = insts.size();
        int i = startIdx;
        long flushMask = 0L;
        while (i < n && insts.get(i) instanceof LoweredInst.SlotFlush sf) {
            int idx = sf.promotedIdx();
            if (idx < 0 || idx >= 64) {
                return null;
            }
            flushMask |= (1L << idx);
            i++;
        }
        int ctxMatIdx = -1;
        if (i < n && insts.get(i) instanceof LoweredInst.CtxMaterialize) {
            ctxMatIdx = i;
            i++;
        }
        if (i >= n || !isEligibleBarrier(insts.get(i))) {
            return null;
        }
        int barrierIdx = i;
        i++;
        long reloadMask = 0L;
        while (i < n && insts.get(i) instanceof LoweredInst.SlotLoad sl) {
            int idx = sl.promotedIdx();
            if (idx < 0 || idx >= 64) {
                return null;
            }
            reloadMask |= (1L << idx);
            i++;
        }
        if (flushMask == 0L && reloadMask == 0L) {
            return null;
        }
        return new BarrierWindow(startIdx, barrierIdx, i, flushMask, reloadMask, ctxMatIdx);
    }

    /**
     * Marks every instruction index in {@code insts} that belongs to a matched {@link BarrierWindow}'s
     * {@code SlotFlush} or {@code SlotLoad} span.
     * Returns {@code null} if the block contains no shadow-spill barrier windows (zero-alloc fast path).
     */
    public static boolean[] markShadowSpillSlotInsts(List<LoweredInst> insts) {
        boolean[] marked = null;
        int n = insts.size();
        int i = 0;
        while (i < n) {
            BarrierWindow w = matchWindowAt(insts, i);
            if (w != null) {
                if (marked == null) {
                    marked = new boolean[n];
                }
                for (int k = w.startIdx; k < w.endExclusive; k++) {
                    LoweredInst li = insts.get(k);
                    if (li instanceof LoweredInst.SlotFlush || li instanceof LoweredInst.SlotLoad) {
                        marked[k] = true;
                    }
                }
                i = w.endExclusive;
            } else {
                i++;
            }
        }
        return marked;
    }

    /**
     * For every instruction index in {@code insts} belonging to a matched {@link BarrierWindow}'s
     * trailing {@code SlotLoad} span, returns that window's {@link BarrierWindow#flushMask()} (or
     * {@code 0L} elsewhere). Returns {@code null} if no window has both flushes and reloads.
     */
    public static long[] shadowSlotLoadWindowFlushMasks(List<LoweredInst> insts) {
        long[] masks = null;
        int n = insts.size();
        int i = 0;
        while (i < n) {
            BarrierWindow w = matchWindowAt(insts, i);
            if (w != null) {
                if (w.flushMask() != 0L && w.reloadMask() != 0L) {
                    if (masks == null) {
                        masks = new long[n];
                    }
                    for (int k = w.barrierIdx() + 1; k < w.endExclusive(); k++) {
                        if (insts.get(k) instanceof LoweredInst.SlotLoad) {
                            masks[k] = w.flushMask();
                        }
                    }
                }
                i = w.endExclusive;
            } else {
                i++;
            }
        }
        return masks;
    }
}
