package com.mcfjit.ir.lower;

import com.mcfjit.ir.analysis.CallGraph;
import com.mcfjit.ir.analysis.RegionSizeEstimator;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Frequency-ranked, alias-safe discovery of {@code DUMMY} named {@link ScoreSlot}s eligible for
 * JVM local {@code int} register promotion in {@link SemanticToCfgLowerer}.
 * <p>
 * Strictly excludes {@code CRITERION} objectives, objectives aliased by {@code MacroHolder}/wildcard
 * {@code Named("*")} or dynamic objectives, and player-nameable slots aliased by entity selectors on
 * the same objective.
 */
public final class PromotedSlotAnalyzer {

    private PromotedSlotAnalyzer() {}

    /**
     * Discovers promotable named {@code DUMMY} score slots ranked by weighted access count
     * (loop accesses weighted &times;8, straight-line accesses &times;1).
     */
    public static List<ScoreSlot> analyzePromotableSlots(IrFunction fn, IrPack pack) {
        return analyzePromotableSlots(fn, pack, false);
    }

    /**
     * Discovers promotable named {@code DUMMY} score slots across {@code fn} and, when
     * {@code includeInlinableCallees} is enabled, across all non-recursive Layer-2 CFG-inlinable
     * static callees so caller and inlined callees share a single unified promoted register file
     * with exact whole-tree aliasing exclusion.
     */
    public static List<ScoreSlot> analyzePromotableSlots(IrFunction fn, IrPack pack, boolean includeInlinableCallees) {
        Map<ScoreSlot, Integer> weights = new LinkedHashMap<>();
        Set<String> entityAliasedObjectives = new HashSet<>();
        Set<String> allHolderAliasedObjectives = new HashSet<>();
        boolean[] anyAllObjectivesEntityAliased = new boolean[1];
        boolean[] anyAllObjectivesAllHolderAliased = new boolean[1];
        CallGraph callGraph = (includeInlinableCallees && pack != null) ? CallGraph.build(pack) : null;
        Set<ResourceId> activeStack = new HashSet<>();
        if (fn.id() != null) activeStack.add(fn.id());
        int initialEstBytes = includeInlinableCallees ? RegionSizeEstimator.estimateRegionBytes(fn.body()) : 0;
        boolean callerStartedOversized = initialEstBytes > SemanticToCfgLowerer.MAX_COMBINED_INLINE_BYTES;
        int[] inlinedBudget = new int[]{0, initialEstBytes, callerStartedOversized ? 1 : 0};
        collectPromotableRegion(fn.body(), pack, callGraph, activeStack, 0, inlinedBudget, weights,
                entityAliasedObjectives, allHolderAliasedObjectives,
                anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, 1);
        List<Map.Entry<ScoreSlot, Integer>> ranked = new ArrayList<>();
        for (var e : weights.entrySet()) {
            ScoreSlot slot = e.getKey();
            // Do NOT promote ANY slot (even fake players like `#x`) on an objective touched by
            // `MacroHolder` or wildcard `Named("*")` — they can alias EVERY holder at runtime!
            if (anyAllObjectivesAllHolderAliased[0] || allHolderAliasedObjectives.contains(slot.objective())) {
                continue;
            }
            // Do NOT promote a player-nameable Named slot (e.g. `Alice`) into a JVM register if this function
            // also accesses `@s`/selector on the same objective — they MAY alias at runtime!
            if (slot.holder() instanceof ScoreHolder.Named n && n.mayAliasEntity()) {
                if (anyAllObjectivesEntityAliased[0] || entityAliasedObjectives.contains(slot.objective())) {
                    continue;
                }
            }
            // Break-even: SlotLoad (has+get) + SlotFlush (set) = 3 runtime calls & ~75B bytecode.
            if (e.getValue() >= 3) {
                ranked.add(e);
            }
        }
        ranked.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
        List<ScoreSlot> result = new ArrayList<>(ranked.size());
        for (var e : ranked) result.add(e.getKey());
        return result;
    }

    private static void collectPromotableRegion(
            Region region,
            IrPack pack,
            CallGraph callGraph,
            Set<ResourceId> activeStack,
            int inlineDepth,
            int[] inlinedOpsBudget,
            Map<ScoreSlot, Integer> out,
            Set<String> entityAliasedObjectives,
            Set<String> allHolderAliasedObjectives,
            boolean[] anyAllObjectivesEntityAliased,
            boolean[] anyAllObjectivesAllHolderAliased,
            int weight
    ) {
        List<IrOp> ops = region.ops();
        for (int idx = 0; idx < ops.size(); idx++) {
            IrOp op = ops.get(idx);
            if (op instanceof IrOp.If g) {
                collectPromotableExpr(g.cond(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                collectPromotableRegion(g.thenBody(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                        entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                collectPromotableRegion(g.elseBody(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                        entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            } else if (op instanceof IrOp.Switch sw) {
                collectPromotableExpr(sw.scrutinee(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                for (IrOp.SwitchCase sc : sw.cases()) {
                    collectPromotableRegion(sc.body(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                            entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
                collectPromotableRegion(sw.defaultBody(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                        entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            } else if (op instanceof IrOp.Loop l) {
                collectPromotableRegion(l.body(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                        entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, Math.min(64, weight * 8));
            } else if (op instanceof IrOp.Return r) {
                if (r.value() != null) {
                    collectPromotableExpr(r.value(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
                if (r.isRunWrapper()) {
                    collectPromotableRegion(r.runBody(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                            entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
            } else if (op instanceof IrOp.ForEachEntity f) {
                collectPromotableRegion(f.body(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                        entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, Math.min(64, weight * 8));
            } else if (op instanceof IrOp.CaptureResult cr) {
                if (cr.sink() instanceof StateLoc.Score sc) {
                    considerSlot(sc.slot(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
                collectPromotableRegion(cr.body(), pack, callGraph, activeStack, inlineDepth, inlinedOpsBudget, out,
                        entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            } else if (op instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Score sc) {
                    considerSlot(sc.slot(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
                if (ws.ensurePresentSrc() != null) {
                    considerSlot(ws.ensurePresentSrc(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
                collectPromotableExpr(ws.value(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            } else if (op instanceof IrOp.Call call) {
                for (Expr a : call.args()) {
                    collectPromotableExpr(a, pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
                if (callGraph != null && inlineDepth < SemanticToCfgLowerer.MAX_INLINE_DEPTH) {
                    collectInlinableCallTarget(call.target(), call.args(), pack, callGraph, activeStack, inlineDepth,
                            inlinedOpsBudget, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (callGraph != null
                        && inlineDepth < SemanticToCfgLowerer.MAX_INLINE_DEPTH
                        && intr.desc() == OpRegistry.CALL_FUNCTION_PRED
                        && !intr.args().isEmpty()
                        && intr.args().get(0) instanceof Expr.Const con
                        && con.value() instanceof Callee predCallee) {
                    collectInlinableCallTarget(predCallee, List.of(), pack, callGraph, activeStack, inlineDepth,
                            inlinedOpsBudget, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                    continue;
                }
                if (intr.desc().equals(OpRegistry.SCORE_RESET_ALL)) {
                    ScoreHolder h = (!intr.args().isEmpty() && intr.args().get(0) instanceof Expr.Const ch
                            && ch.value() instanceof ScoreHolder sh) ? sh : null;
                    String optObj = (intr.args().size() >= 2 && intr.args().get(1) instanceof Expr.Const cs && cs.value() instanceof String s) ? s : null;
                    boolean allHolders = h == null || h instanceof ScoreHolder.MacroHolder
                            || (h instanceof ScoreHolder.Named n && n.isWildcard())
                            || (h instanceof ScoreHolder.Named && (optObj == null || optObj.isEmpty()));
                    if (optObj != null && !optObj.isEmpty()) {
                        entityAliasedObjectives.add(optObj);
                        if (allHolders) allHolderAliasedObjectives.add(optObj);
                    } else {
                        anyAllObjectivesEntityAliased[0] = true;
                        if (allHolders) anyAllObjectivesAllHolderAliased[0] = true;
                    }
                }
                for (Expr a : intr.args()) {
                    if (a instanceof Expr.Const c && c.value() instanceof ScoreSlot ss) {
                        considerSlot(ss, pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                                anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                    } else if (a instanceof Expr.Const c && c.value() instanceof Expr embeddedExpr) {
                        collectPromotableExpr(embeddedExpr, pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                                anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                    } else {
                        collectPromotableExpr(a, pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                                anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                    }
                }
            }
        }
    }

    private static void collectPromotableExpr(
            Expr expr,
            IrPack pack,
            Map<ScoreSlot, Integer> out,
            Set<String> entityAliasedObjectives,
            Set<String> allHolderAliasedObjectives,
            boolean[] anyAllObjectivesEntityAliased,
            boolean[] anyAllObjectivesAllHolderAliased,
            int weight
    ) {
        if (expr == null) return;
        if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Score sc) {
                considerSlot(sc.slot(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            }
        } else if (expr instanceof Expr.HasState hs) {
            if (hs.loc() instanceof StateLoc.Score sc) {
                considerSlot(sc.slot(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            }
        } else if (expr instanceof Expr.Unary u) {
            collectPromotableExpr(u.operand(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } else if (expr instanceof Expr.Binary b) {
            collectPromotableExpr(b.lhs(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(b.rhs(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } else if (expr instanceof Expr.InRange ir) {
            collectPromotableExpr(ir.value(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } else if (expr instanceof Expr.LocalDir ld) {
            collectPromotableExpr(ld.yaw(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(ld.pitch(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(ld.lx(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(ld.ly(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(ld.lz(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } else if (expr instanceof Expr.Vec3 v) {
            collectPromotableExpr(v.x(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(v.y(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            collectPromotableExpr(v.z(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } else if (expr instanceof Expr.NbtTemplate nt) {
            IrTraversal.forEachNbtExpr(nt.template(), n -> {
                if (n instanceof NbtValueExpr.StringSlice ss) {
                    collectPromotableExpr(ss.start(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                    collectPromotableExpr(ss.end(), pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
            });
        } else if (expr instanceof Expr.Query q) {
            for (Expr a : q.args()) {
                collectPromotableExpr(a, pack, out, entityAliasedObjectives, allHolderAliasedObjectives,
                        anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
            }
        }
    }

    private static void collectInlinableCallTarget(
            Callee target,
            List<Expr> callArgs,
            IrPack pack,
            CallGraph callGraph,
            Set<ResourceId> activeStack,
            int inlineDepth,
            int[] inlinedOpsBudget,
            Map<ScoreSlot, Integer> out,
            Set<String> entityAliasedObjectives,
            Set<String> allHolderAliasedObjectives,
            boolean[] anyAllObjectivesEntityAliased,
            boolean[] anyAllObjectivesAllHolderAliased,
            int weight
    ) {
        if (target instanceof Callee.Direct d) {
            visitInlinableCallee(d.target(), null, null, pack, callGraph, activeStack, inlineDepth,
                    inlinedOpsBudget, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } else if (target instanceof Callee.Tag t && pack.isTagKnown(t.tagId())) {
            List<ResourceId> targets = SemanticToCfgLowerer.resolveDevirtPlainTagTargets(t.tagId(), pack);
            if (targets != null) {
                for (ResourceId tid : targets) {
                    visitInlinableCallee(tid, null, null, pack, callGraph, activeStack, inlineDepth,
                            inlinedOpsBudget, out, entityAliasedObjectives, allHolderAliasedObjectives,
                            anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
                }
            }
        } else if (target instanceof Callee.ParamMacro pm) {
            visitInlinableCallee(pm.target(), pm, callArgs, pack, callGraph, activeStack, inlineDepth,
                    inlinedOpsBudget, out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        }
    }

    private static void visitInlinableCallee(
            ResourceId targetId,
            Callee.ParamMacro paramMacro,
            List<Expr> callArgs,
            IrPack pack,
            CallGraph callGraph,
            Set<ResourceId> activeStack,
            int inlineDepth,
            int[] inlinedOpsBudget,
            Map<ScoreSlot, Integer> out,
            Set<String> entityAliasedObjectives,
            Set<String> allHolderAliasedObjectives,
            boolean[] anyAllObjectivesEntityAliased,
            boolean[] anyAllObjectivesAllHolderAliased,
            int weight
    ) {
        IrFunction callee = SemanticToCfgLowerer.checkInlinableCallee(
                targetId, paramMacro, callArgs, pack, callGraph, activeStack,
                inlineDepth, weight > 1, inlinedOpsBudget[0], inlinedOpsBudget[1], inlinedOpsBudget[2] != 0);
        if (callee == null) return;
        int opCount = SemanticToCfgLowerer.weightedInlineCost(callee.body());
        inlinedOpsBudget[0] += opCount;
        inlinedOpsBudget[1] += SemanticToCfgLowerer.estimatedInlineByteDelta(callee.body());
        activeStack.add(targetId);
        try {
            collectPromotableRegion(callee.body(), pack, callGraph, activeStack, inlineDepth + 1, inlinedOpsBudget,
                    out, entityAliasedObjectives, allHolderAliasedObjectives,
                    anyAllObjectivesEntityAliased, anyAllObjectivesAllHolderAliased, weight);
        } finally {
            activeStack.remove(targetId);
        }
    }

    private static void considerSlot(
            ScoreSlot slot,
            IrPack pack,
            Map<ScoreSlot, Integer> out,
            Set<String> entityAliasedObjectives,
            Set<String> allHolderAliasedObjectives,
            boolean[] anyAllObjectivesEntityAliased,
            boolean[] anyAllObjectivesAllHolderAliased,
            int weight
    ) {
        if (slot.hasDynamicObjective()) {
            anyAllObjectivesEntityAliased[0] = true;
            anyAllObjectivesAllHolderAliased[0] = true;
            return;
        }
        if (slot.holder() instanceof ScoreHolder.MacroHolder
                || (slot.holder() instanceof ScoreHolder.Named n && n.isWildcard())) {
            allHolderAliasedObjectives.add(slot.objective());
            entityAliasedObjectives.add(slot.objective());
        } else if (slot.isPromotableNamedDummy(pack)) {
            out.merge(slot, weight, Integer::sum);
        } else if (!(slot.holder() instanceof ScoreHolder.Named)) {
            entityAliasedObjectives.add(slot.objective());
        }
    }
}
