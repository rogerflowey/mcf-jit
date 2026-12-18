package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts self-tail-recursive functions (such as 200-step raycast loops):
 * <pre>
 *   &lt;body ops...&gt;
 *   execute [if/unless ...] [positioned ^ ^ ^d] run function self
 * </pre>
 * into a structured {@link IrOp.TailLoop}, allowing the JVM codegen to emit a native
 * {@code while} loop with hoisted rotation-invariant local step vectors and promoted scoreboard registers.
 */
public final class TailRecursionToLoopPass implements IrPass {

    @Override
    public String name() {
        return "TailRecursionToLoop";
    }

    @Override
    public IrPack run(IrPack pack) {
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() != FunctionKind.PLAIN) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), tryConvert(fn));
        }
        return pack.withFunctions(out);
    }

    private static IrFunction tryConvert(IrFunction fn) {
        List<IrOp> ops = fn.body().ops();
        if (ops.isEmpty()) return fn;

        IrOp last = ops.get(ops.size() - 1);
        TailExtraction extracted = extractTailSelfCall(last, fn.id());
        if (extracted == null) return fn;

        List<IrOp> bodyOps = new ArrayList<>(ops.subList(0, ops.size() - 1));
        int tailCost = (extracted.continueCond() instanceof CondExpr.AlwaysTrue) ? 1 : 2;
        int quotaWeight = estimateIterationQuotaWeight(bodyOps) + tailCost;
        IrOp.TailLoop loop = new IrOp.TailLoop(
                extracted.continueCond(),
                extracted.stepDelta(),
                quotaWeight,
                new Region(bodyOps),
                extracted.propagateReturn(),
                last.sourceLine()
        );
        return fn.withBody(Region.of(loop));
    }

    private record TailExtraction(CondExpr continueCond, CtxDelta stepDelta, boolean propagateReturn) {}

    /**
     * Unwraps a tail chain of {@link IrOp.GuardScope} (empty {@code elseBody}) and
     * composable {@link IrOp.CtxScope} ending in {@link IrOp.CallDirect} targeting {@code selfId}
     * (or {@code return run function self}).
     * Rejects any intervening {@link IrOp.StoreScope} or {@link IrOp.ForkScope} to preserve call-stack semantics.
     */
    private static TailExtraction extractTailSelfCall(IrOp op, ResourceId selfId) {
        CondExpr cond = CondExpr.ALWAYS_TRUE;
        CtxDelta step = CtxDelta.NONE;
        IrOp cur = op;

        while (true) {
            if (cur instanceof IrOp.CallDirect cd) {
                if (!cd.target().equals(selfId)) return null;
                return new TailExtraction(cond, step, false);
            }
            if (cur instanceof IrOp.ReturnOp ro && ro.isRunWrapper()
                    && ro.runBody().ops().size() == 1
                    && ro.runBody().ops().get(0) instanceof IrOp.CallDirect cd
                    && cd.target().equals(selfId)) {
                return new TailExtraction(cond, step, true);
            }
            if (cur instanceof IrOp.GuardScope g) {
                if (!g.elseBody().isEmpty() || g.thenBody().ops().size() != 1) return null;
                if (!step.isNoOp()) return null;
                CondExpr c = g.negated() ? CondExpr.negate(g.cond()) : g.cond();
                cond = CondExpr.and(cond, c);
                cur = g.thenBody().ops().get(0);
                continue;
            }
            if (cur instanceof IrOp.CtxScope cs) {
                if (cs.body().ops().size() != 1) return null;
                CtxDelta composed = step.tryCompose(cs.delta());
                if (composed == null) return null;
                step = composed;
                cur = cs.body().ops().get(0);
                continue;
            }
            return null;
        }
    }

    /**
     * Counts the baseline number of top-level vanilla commands executed per loop iteration.
     */
    private static int estimateIterationQuotaWeight(List<IrOp> bodyOps) {
        int count = 0;
        for (IrOp op : bodyOps) {
            count += switch (op) {
                case IrOp.GuardScope ignored -> 1;
                case IrOp.ForkScope ignored -> 1;
                default -> 1;
            };
        }
        return Math.max(1, count);
    }
}
