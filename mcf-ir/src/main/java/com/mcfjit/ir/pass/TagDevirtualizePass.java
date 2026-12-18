package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Devirtualizes {@link IrOp.CallTag} instructions:
 * <ul>
 *   <li>Single-target {@code #tag} &rarr; {@link IrOp.CallDirect}</li>
 *   <li>Empty {@code #tag} &rarr; removed (no-op)</li>
 * </ul>
 */
public final class TagDevirtualizePass implements IrPass {

    @Override
    public String name() {
        return "TagDevirtualize";
    }

    @Override
    public IrPack run(IrPack pack) {
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            out.put(e.getKey(), fn.withBody(transformRegion(fn.body(), pack)));
        }
        return pack.withFunctions(out);
    }

    private static Region transformRegion(Region region, IrPack pack) {
        List<IrOp> ops = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            switch (op) {
                case IrOp.CallTag ct -> {
                    List<ResourceId> targets = pack.tagTargets(ct.tagId());
                    if (targets.size() == 1) {
                        ops.add(new IrOp.CallDirect(targets.get(0), ct.callSiteId(), ct.sourceLine()));
                    } else if (targets.size() > 1) {
                        ops.add(ct);
                    }
                    // size == 0 -> no-op
                }
                case IrOp.CtxScope c -> ops.add(new IrOp.CtxScope(c.delta(), transformRegion(c.body(), pack), c.sourceLine()));
                case IrOp.ForkScope f -> ops.add(new IrOp.ForkScope(f.selector(), f.atEntity(), f.snapshotRequired(), f.onRelation(), transformRegion(f.body(), pack), f.sourceLine()));
                case IrOp.GuardScope g -> ops.add(new IrOp.GuardScope(g.cond(), g.negated(), transformRegion(g.thenBody(), pack), transformRegion(g.elseBody(), pack), g.sourceLine()));
                case IrOp.StoreScope s -> ops.add(new IrOp.StoreScope(s.mode(), s.target(), transformRegion(s.body(), pack), s.sourceLine()));
                case IrOp.TailLoop t -> ops.add(new IrOp.TailLoop(t.continueCond(), t.stepDelta(), t.blockQuotaWeight(), transformRegion(t.body(), pack), t.propagateReturn(), t.sourceLine()));
                case IrOp.ScoreSwitch sw -> ops.add(new IrOp.ScoreSwitch(
                        sw.slot(),
                        sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), transformRegion(c.body(), pack))).toList(),
                        transformRegion(sw.defaultBody(), pack),
                        sw.sourceLine()));
                case IrOp.ReturnOp r -> ops.add(r.isRunWrapper()
                        ? new IrOp.ReturnOp(r.value(), r.isFail(), true, transformRegion(r.runBody(), pack), r.sourceLine())
                        : r);
                default -> ops.add(op);
            }
        }
        return new Region(ops);
    }
}
