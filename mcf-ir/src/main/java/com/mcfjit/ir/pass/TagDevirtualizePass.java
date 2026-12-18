package com.mcfjit.ir.pass;

import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Devirtualizes {@link IrOp.Call} targeting {@link Callee.Tag}:
 * <ul>
 *   <li>Single-target {@code #tag} &rarr; {@link Callee.Direct}</li>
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
            if (op instanceof IrOp.Call call && call.target() instanceof Callee.Tag ct) {
                if (pack.isTagUnresolved(ct.tagId())) {
                    ops.add(call);
                    continue;
                }
                List<ResourceId> targets = pack.tagTargets(ct.tagId());
                if (targets.size() == 1) {
                    ops.add(new IrOp.Call(new Callee.Direct(targets.get(0)), List.of(), call.callSiteId(), call.sourceLine()));
                } else if (targets.size() > 1) {
                    ops.add(call);
                }
                continue;
            }
            ops.add(op.mapRegions(r -> transformRegion(r, pack)));
        }
        return new Region(ops);
    }
}
