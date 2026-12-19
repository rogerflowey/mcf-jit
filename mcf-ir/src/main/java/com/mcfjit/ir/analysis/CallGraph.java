package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Interprocedural call graph over an {@link IrPack} built uniformly from {@link IrOp.Call}
 * and {@link IrOp#childRegions()}.
 */
public final class CallGraph {

    private final Map<ResourceId, Set<ResourceId>> callees;
    private final Map<ResourceId, Set<ResourceId>> callers;

    private CallGraph(Map<ResourceId, Set<ResourceId>> callees, Map<ResourceId, Set<ResourceId>> callers) {
        this.callees = callees;
        this.callers = callers;
    }

    public static CallGraph build(IrPack pack) {
        Map<ResourceId, Set<ResourceId>> callees = new LinkedHashMap<>();
        Map<ResourceId, Set<ResourceId>> callers = new LinkedHashMap<>();
        for (ResourceId id : pack.functions().keySet()) {
            callees.put(id, new LinkedHashSet<>());
            callers.put(id, new LinkedHashSet<>());
        }
        for (IrFunction fn : pack.functions().values()) {
            Set<ResourceId> out = callees.get(fn.id());
            collectCalls(fn.body(), pack, out);
            for (ResourceId dst : out) {
                callers.computeIfAbsent(dst, k -> new LinkedHashSet<>()).add(fn.id());
            }
        }
        Map<ResourceId, Set<ResourceId>> immOut = new LinkedHashMap<>();
        Map<ResourceId, Set<ResourceId>> immIn = new LinkedHashMap<>();
        callees.forEach((k, v) -> immOut.put(k, Set.copyOf(v)));
        callers.forEach((k, v) -> immIn.put(k, Set.copyOf(v)));
        return new CallGraph(Collections.unmodifiableMap(immOut), Collections.unmodifiableMap(immIn));
    }

    private static void collectCalls(Region region, IrPack pack, Set<ResourceId> out) {
        for (IrOp op : region.ops()) {
            if (op instanceof IrOp.Call call) {
                Callee target = call.target();
                if (target instanceof Callee.Direct d) {
                    out.add(d.target());
                } else if (target instanceof Callee.Tag t) {
                    out.addAll(pack.tagTargets(t.tagId()));
                } else if (target instanceof Callee.TagMacro tm) {
                    out.addAll(pack.tagTargets(tm.tagId()));
                } else if (target instanceof Callee.ParamMacro pm) {
                    out.add(pm.target());
                } else if (target instanceof Callee.DynamicMacro dm) {
                    out.add(dm.target());
                }
            } else if (op instanceof IrOp.Intrinsic intr
                    && intr.desc() == OpRegistry.CALL_FUNCTION_PRED
                    && !intr.args().isEmpty()
                    && intr.args().get(0) instanceof Expr.Const con
                    && con.value() instanceof Callee callee) {
                if (callee instanceof Callee.Direct d) out.add(d.target());
                else if (callee instanceof Callee.Tag t) out.addAll(pack.tagTargets(t.tagId()));
            }
            for (Region child : op.childRegions()) {
                collectCalls(child, pack, out);
            }
        }
    }

    public Set<ResourceId> calleesOf(ResourceId fn) {
        return callees.getOrDefault(fn, Set.of());
    }

    public Set<ResourceId> callersOf(ResourceId fn) {
        return callers.getOrDefault(fn, Set.of());
    }

    public boolean isSelfRecursive(ResourceId fn) {
        return calleesOf(fn).contains(fn);
    }
}
