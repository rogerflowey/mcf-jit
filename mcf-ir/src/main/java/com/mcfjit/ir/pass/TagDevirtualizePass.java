package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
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

    private final boolean strictQuota;

    public TagDevirtualizePass() {
        this(false);
    }

    public TagDevirtualizePass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

    @Override
    public String name() {
        return "TagDevirtualize";
    }

    @Override
    public IrPack run(IrPack pack) {
        return runOnFunction(pack, null, null);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO) return pack;
            Region transformed = transformRegion(fn.body(), pack, strictQuota, false);
            if (transformed.equals(fn.body())) return pack;
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(transformed));
            return pack.withFunctions(out);
        }
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyChanged = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                out.put(e.getKey(), fn);
                continue;
            }
            Region transformed = transformRegion(fn.body(), pack, strictQuota, false);
            if (!transformed.equals(fn.body())) {
                anyChanged = true;
                out.put(e.getKey(), fn.withBody(transformed));
            } else {
                out.put(e.getKey(), fn);
            }
        }
        return anyChanged ? pack.withFunctions(out) : pack;
    }

    private static Region transformRegion(Region region, IrPack pack, boolean strictQuota, boolean insideCapture) {
        List<IrOp> ops = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Call call && call.target() instanceof Callee.Tag ct) {
                if (!pack.isTagKnown(ct.tagId())) {
                    ops.add(call);
                    continue;
                }
                List<ResourceId> targets = pack.tagTargets(ct.tagId());
                if (targets.size() == 1) {
                    ops.add(new IrOp.Call(new Callee.Direct(targets.get(0)), List.of(), call.callSiteId(), call.sourceLine()));
                } else if (targets.size() > 1 || strictQuota || insideCapture) {
                    // Keep empty-tag calls inside CaptureResult / Return.runBody so enclosing non-terminal
                    // IrOp.If never collapses into a terminal execute-if guard (EMPTY/EMPTY)!
                    ops.add(call);
                }
                continue;
            }
            if (op instanceof IrOp.CaptureResult cr) {
                ops.add(new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(),
                        transformRegion(cr.body(), pack, strictQuota, true), cr.sourceLine()));
            } else if (op instanceof IrOp.Return r) {
                Region runR = r.isRunWrapper()
                        ? transformRegion(r.runBody(), pack, strictQuota, true)
                        : Region.EMPTY;
                ops.add(new IrOp.Return(r.value(), r.isFail(), r.isRunWrapper(), runR, r.sourceLine()));
            } else {
                ops.add(op.mapRegions(r -> transformRegion(r, pack, strictQuota, insideCapture)));
            }
        }
        return new Region(ops);
    }
}
