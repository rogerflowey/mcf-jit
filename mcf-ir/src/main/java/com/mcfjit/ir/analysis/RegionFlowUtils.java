package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.Region;

import java.util.ArrayList;
import java.util.List;

/**
 * Structured control-flow termination and dead-tail pruning helpers for Layer-1 {@link Region}s.
 * <p>
 * Shared by {@code IrVerifier}, {@code FunctionInlinePass}, {@code Mem2RegAndDsePass}, and
 * {@code LegacyIrSplitter} without introducing {@code verify -> pass} or {@code codegen -> pass}
 * package coupling.
 */
public final class RegionFlowUtils {

    private RegionFlowUtils() {}

    /**
     * Returns {@code true} iff every execution path through {@code region} unconditionally
     * transfers control out via {@link IrOp.Return} or {@link IrOp.LoopControl} (never falling through).
     */
    public static boolean regionAlwaysTerminates(Region region) {
        for (IrOp op : region.ops()) {
            if (alwaysTerminates(op)) return true;
        }
        return false;
    }

    /**
     * Returns {@code true} iff {@code op} unconditionally terminates its enclosing {@link Region}
     * (never falls through to a following sibling op).
     */
    public static boolean alwaysTerminates(IrOp op) {
        if (op instanceof IrOp.Return || op instanceof IrOp.LoopControl) return true;
        if (op instanceof IrOp.CaptureResult cr) return regionAlwaysTerminates(cr.body());
        if (op instanceof IrOp.If g) {
            return !g.thenBody().isEmpty() && !g.elseBody().isEmpty()
                    && regionAlwaysTerminates(g.thenBody())
                    && regionAlwaysTerminates(g.elseBody());
        }
        if (op instanceof IrOp.Switch sw) {
            return !sw.defaultBody().isEmpty()
                    && regionAlwaysTerminates(sw.defaultBody())
                    && sw.cases().stream().allMatch(c -> regionAlwaysTerminates(c.body()));
        }
        return false;
    }

    /**
     * Recursively eliminates all unreachable statements following an unconditional terminator
     * ({@link IrOp.Return}, {@link IrOp.LoopControl}, or unconditionally terminating nested
     * {@link IrOp.If}/{@link IrOp.Switch}/{@link IrOp.CaptureResult}) across every nested region.
     */
    public static Region pruneUnreachableRegion(Region region, boolean[] changed) {
        List<IrOp> ops = region.ops();
        if (ops.isEmpty()) return region;
        List<IrOp> out = null;
        for (int i = 0; i < ops.size(); i++) {
            IrOp orig = ops.get(i);
            IrOp pruned = orig.mapRegions(child -> pruneUnreachableRegion(child, changed));
            boolean term = alwaysTerminates(pruned);
            boolean dropTail = term && (i + 1 < ops.size());
            if (pruned != orig || dropTail) {
                if (out == null) {
                    out = new ArrayList<>(ops.size());
                    for (int j = 0; j < i; j++) out.add(ops.get(j));
                }
                out.add(pruned);
                if (changed != null) changed[0] = true;
                if (dropTail) break;
            } else if (out != null) {
                out.add(pruned);
                if (term) break;
            }
        }
        return out == null ? region : new Region(out);
    }
}
