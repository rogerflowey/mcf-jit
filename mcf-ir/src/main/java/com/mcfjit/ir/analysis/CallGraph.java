package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Interprocedural call graph over an {@link IrPack} capturing direct calls,
 * {@code #function_tag} expansions, and macro calls.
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
            switch (op) {
                case IrOp.CallDirect c -> out.add(c.target());
                case IrOp.CallTag ct -> out.addAll(pack.tagTargets(ct.tagId()));
                case IrOp.CallParamMacro cm -> out.add(cm.target());
                case IrOp.CallDynamicMacro dm -> out.add(dm.target());
                case IrOp.CtxScope c -> collectCalls(c.body(), pack, out);
                case IrOp.ForkScope f -> collectCalls(f.body(), pack, out);
                case IrOp.GuardScope g -> {
                    collectCalls(g.thenBody(), pack, out);
                    collectCalls(g.elseBody(), pack, out);
                }
                case IrOp.StoreScope s -> collectCalls(s.body(), pack, out);
                case IrOp.TailLoop t -> collectCalls(t.body(), pack, out);
                case IrOp.ScoreSwitch sw -> {
                    for (IrOp.SwitchCase sc : sw.cases()) collectCalls(sc.body(), pack, out);
                    collectCalls(sw.defaultBody(), pack, out);
                }
                case IrOp.ReturnOp r -> {
                    if (r.isRunWrapper()) collectCalls(r.runBody(), pack, out);
                }
                default -> {}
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
