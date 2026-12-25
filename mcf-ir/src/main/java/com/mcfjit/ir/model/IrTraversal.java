package com.mcfjit.ir.model;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Exhaustive Java 21 pattern-matching traversal &amp; rewriting utilities over all {@code sealed}
 * Orthogonal IR v2 hierarchies ({@link IrOp}, {@link Expr}, {@link StateLoc}, {@link NbtValueExpr},
 * {@link Callee}, {@link EntityRef}, {@link ScoreHolder}, {@link PredExpr}).
 * <p>
 * Centralizing sealed traversals eliminates per-pass boilerplate and guarantees at compile time
 * that new variants (such as {@link StateLoc.Bossbar}, {@link StateLoc.BlockPath},
 * {@link NbtValueExpr.StringSlice}, or {@link Callee.TagMacro}) can never be silently missed!
 */
public final class IrTraversal {

    private IrTraversal() {}

    // ---- Pre-order Visitors ----

    /** Visits every {@link IrOp} in {@code region} and all nested child regions in pre-order. */
    public static void forEachOp(Region region, Consumer<IrOp> visitor) {
        if (region == null) return;
        for (IrOp op : region.ops()) {
            visitor.accept(op);
            for (Region child : op.childRegions()) {
                forEachOp(child, visitor);
            }
        }
    }

    private static void forEachExprInOp(IrOp op, Consumer<Expr> visitor) {
        switch (op) {
            case IrOp.If g -> forEachExpr(g.cond(), visitor);
            case IrOp.Switch sw -> forEachExpr(sw.scrutinee(), visitor);
            case IrOp.Loop ignored -> {}
            case IrOp.LoopControl ignored -> {}
            case IrOp.Return r -> forEachExpr(r.value(), visitor);
            case IrOp.ForEachEntity ignored -> {}
            case IrOp.CaptureResult ignored -> {}
            case IrOp.WriteState ws -> forEachExpr(ws.value(), visitor);
            case IrOp.Call c -> {
                for (Expr a : c.args()) forEachExpr(a, visitor);
            }
            case IrOp.Intrinsic intr -> {
                for (Expr a : intr.args()) forEachExpr(a, visitor);
            }
        }
    }

    /** Recursively visits {@code expr} and every nested sub-expression (including inside {@link NbtValueExpr.StringSlice}). */
    public static void forEachExpr(Expr expr, Consumer<Expr> visitor) {
        if (expr == null) return;
        visitor.accept(expr);
        switch (expr) {
            case Expr.Const ignored -> {}
            case Expr.Load ignored -> {}
            case Expr.HasState ignored -> {}
            case Expr.MacroArg ignored -> {}
            case Expr.Unary u -> forEachExpr(u.operand(), visitor);
            case Expr.Binary b -> {
                forEachExpr(b.lhs(), visitor);
                forEachExpr(b.rhs(), visitor);
            }
            case Expr.InRange ir -> forEachExpr(ir.value(), visitor);
            case Expr.LocalDir ld -> {
                forEachExpr(ld.yaw(), visitor);
                forEachExpr(ld.pitch(), visitor);
                forEachExpr(ld.lx(), visitor);
                forEachExpr(ld.ly(), visitor);
                forEachExpr(ld.lz(), visitor);
            }
            case Expr.Vec3 v -> {
                forEachExpr(v.x(), visitor);
                forEachExpr(v.y(), visitor);
                forEachExpr(v.z(), visitor);
            }
            case Expr.NbtTemplate nt -> forEachNbtExpr(nt.template(), nbt -> {
                if (nbt instanceof NbtValueExpr.StringSlice ss) {
                    forEachExpr(ss.start(), visitor);
                    forEachExpr(ss.end(), visitor);
                }
            });
            case Expr.Query q -> {
                for (Expr a : q.args()) forEachExpr(a, visitor);
            }
        }
    }

    /** Recursively visits {@code nbt} and every nested {@link NbtValueExpr}. */
    public static void forEachNbtExpr(NbtValueExpr nbt, Consumer<NbtValueExpr> visitor) {
        if (nbt == null) return;
        visitor.accept(nbt);
        switch (nbt) {
            case NbtValueExpr.Literal ignored -> {}
            case NbtValueExpr.FromStorage ignored -> {}
            case NbtValueExpr.FromEntity ignored -> {}
            case NbtValueExpr.FromBlock ignored -> {}
            case NbtValueExpr.StringSlice ss -> forEachNbtExpr(ss.source(), visitor);
            case NbtValueExpr.MacroParam ignored -> {}
            case NbtValueExpr.MacroTemplateCompound c -> {
                for (NbtValueExpr v : c.entries().values()) forEachNbtExpr(v, visitor);
            }
            case NbtValueExpr.MacroTemplateList l -> {
                for (NbtValueExpr v : l.elements()) forEachNbtExpr(v, visitor);
            }
            case NbtValueExpr.None ignored -> {}
        }
    }

    /** Visits every {@link StateLoc} referenced directly by {@code op} (excluding nested child regions). */
    public static void forEachStateLocInOp(IrOp op, Consumer<StateLoc> visitor) {
        switch (op) {
            case IrOp.If g -> forEachStateLocInExpr(g.cond(), visitor);
            case IrOp.Switch sw -> forEachStateLocInExpr(sw.scrutinee(), visitor);
            case IrOp.Loop ignored -> {}
            case IrOp.LoopControl ignored -> {}
            case IrOp.Return r -> forEachStateLocInExpr(r.value(), visitor);
            case IrOp.ForEachEntity ignored -> {}
            case IrOp.CaptureResult cr -> visitor.accept(cr.sink());
            case IrOp.WriteState ws -> {
                visitor.accept(ws.target());
                if (ws.ensurePresentSrc() != null) {
                    visitor.accept(new StateLoc.Score(ws.ensurePresentSrc()));
                }
                forEachStateLocInExpr(ws.value(), visitor);
            }
            case IrOp.Call c -> {
                forEachStateLocInCallee(c.target(), visitor);
                for (Expr a : c.args()) forEachStateLocInExpr(a, visitor);
            }
            case IrOp.Intrinsic intr -> {
                for (Expr a : intr.args()) {
                    forEachStateLocInExpr(a, visitor);
                    if (a instanceof Expr.Const con && con.value() instanceof NbtValueExpr nbt) {
                        forEachStateLocInNbt(nbt, visitor);
                    } else if (a instanceof Expr.Const con && con.value() instanceof Expr embedded) {
                        forEachStateLocInExpr(embedded, visitor);
                    } else if (a instanceof Expr.Const con && con.value() instanceof Callee callee) {
                        forEachStateLocInCallee(callee, visitor);
                    }
                }
            }
        }
    }

    public static void forEachStateLocInExpr(Expr expr, Consumer<StateLoc> visitor) {
        if (expr == null) return;
        forEachExpr(expr, e -> {
            switch (e) {
                case Expr.Load ld -> visitor.accept(ld.loc());
                case Expr.HasState hs -> visitor.accept(hs.loc());
                case Expr.NbtTemplate nt -> forEachStateLocInNbt(nt.template(), visitor);
                case Expr.Const ignored -> {}
                case Expr.MacroArg ignored -> {}
                case Expr.Unary ignored -> {}
                case Expr.Binary ignored -> {}
                case Expr.InRange ignored -> {}
                case Expr.LocalDir ignored -> {}
                case Expr.Vec3 ignored -> {}
                case Expr.Query ignored -> {}
            }
        });
    }

    private static void forEachStateLocInNbt(NbtValueExpr nbt, Consumer<StateLoc> visitor) {
        forEachNbtExpr(nbt, n -> {
            switch (n) {
                case NbtValueExpr.FromStorage fs -> visitor.accept(new StateLoc.Storage(fs.ns(), fs.path()));
                case NbtValueExpr.FromEntity fe -> visitor.accept(new StateLoc.EntityPath(fe.target(), fe.path()));
                case NbtValueExpr.FromBlock fb -> visitor.accept(new StateLoc.BlockPath(fb.pos(), fb.path()));
                case NbtValueExpr.StringSlice ss -> {
                    forEachStateLocInExpr(ss.start(), visitor);
                    forEachStateLocInExpr(ss.end(), visitor);
                }
                case NbtValueExpr.Literal ignored -> {}
                case NbtValueExpr.MacroParam ignored -> {}
                case NbtValueExpr.MacroTemplateCompound ignored -> {}
                case NbtValueExpr.MacroTemplateList ignored -> {}
                case NbtValueExpr.None ignored -> {}
            }
        });
    }

    private static void forEachStateLocInCallee(Callee callee, Consumer<StateLoc> visitor) {
        switch (callee) {
            case Callee.Direct ignored -> {}
            case Callee.Tag ignored -> {}
            case Callee.TagMacro tm -> {
                if (tm.argStorageNs() != null && tm.argStoragePath() != null) {
                    visitor.accept(new StateLoc.Storage(tm.argStorageNs(), tm.argStoragePath()));
                }
                if (tm.argEntityTarget() != null) {
                    visitor.accept(new StateLoc.EntityPath(tm.argEntityTarget(),
                            tm.argEntityPath() == null ? CompiledPath.ROOT : tm.argEntityPath()));
                }
                if (tm.argBlockPos() != null) {
                    visitor.accept(new StateLoc.BlockPath(tm.argBlockPos(),
                            tm.argBlockPath() == null ? CompiledPath.ROOT : tm.argBlockPath()));
                }
            }
            case Callee.ParamMacro pm -> {
                if (pm.argStorageNs() != null && pm.argStoragePath() != null) {
                    visitor.accept(new StateLoc.Storage(pm.argStorageNs(), pm.argStoragePath()));
                }
                if (pm.argEntityTarget() != null) {
                    visitor.accept(new StateLoc.EntityPath(pm.argEntityTarget(),
                            pm.argEntityPath() == null ? CompiledPath.ROOT : pm.argEntityPath()));
                }
            }
            case Callee.DynamicMacro dm -> {
                if (dm.argStorageNs() != null && dm.argStoragePath() != null) {
                    visitor.accept(new StateLoc.Storage(dm.argStorageNs(), dm.argStoragePath()));
                }
                if (dm.argEntityTarget() != null) {
                    visitor.accept(new StateLoc.EntityPath(dm.argEntityTarget(),
                            dm.argEntityPath() == null ? CompiledPath.ROOT : dm.argEntityPath()));
                }
            }
            case Callee.DynamicTarget dt -> {
                if (dt.argStorageNs() != null && dt.argStoragePath() != null) {
                    visitor.accept(new StateLoc.Storage(dt.argStorageNs(), dt.argStoragePath()));
                }
                if (dt.argEntityTarget() != null) {
                    visitor.accept(new StateLoc.EntityPath(dt.argEntityTarget(),
                            dt.argEntityPath() == null ? CompiledPath.ROOT : dt.argEntityPath()));
                }
                if (dt.argBlockPos() != null) {
                    visitor.accept(new StateLoc.BlockPath(dt.argBlockPos(),
                            dt.argBlockPath() == null ? CompiledPath.ROOT : dt.argBlockPath()));
                }
            }
        }
    }

    /** Visits every {@link EntityRef} referenced inside a {@link StateLoc}. */
    public static void forEachEntityRef(StateLoc loc, Consumer<EntityRef> visitor) {
        if (loc == null) return;
        switch (loc) {
            case StateLoc.EntityField ef -> visitor.accept(ef.entity());
            case StateLoc.EntityTag et -> visitor.accept(et.entity());
            case StateLoc.EntityPath ep -> visitor.accept(ep.entity());
            case StateLoc.Local ignored -> {}
            case StateLoc.Ctx ignored -> {}
            case StateLoc.Score ignored -> {}
            case StateLoc.Storage ignored -> {}
            case StateLoc.Block ignored -> {}
            case StateLoc.BlockPath ignored -> {}
            case StateLoc.Bossbar ignored -> {}
        }
    }

    /** Visits every {@link EntityRef} referenced inside {@code expr} (including {@code Const(EntityRef)} and {@code NbtValueExpr}). */
    public static void forEachEntityRef(Expr expr, Consumer<EntityRef> visitor) {
        if (expr == null) return;
        forEachExpr(expr, e -> {
            switch (e) {
                case Expr.Const c -> {
                    if (c.value() instanceof EntityRef ref) visitor.accept(ref);
                    else if (c.value() instanceof NbtValueExpr nbt) forEachEntityRef(nbt, visitor);
                    else if (c.value() instanceof Expr embedded) forEachEntityRef(embedded, visitor);
                    else if (c.value() instanceof Callee callee) forEachEntityRef(callee, visitor);
                }
                case Expr.Load ld -> forEachEntityRef(ld.loc(), visitor);
                case Expr.HasState hs -> forEachEntityRef(hs.loc(), visitor);
                case Expr.NbtTemplate nt -> forEachEntityRef(nt.template(), visitor);
                case Expr.MacroArg ignored -> {}
                case Expr.Unary ignored -> {}
                case Expr.Binary ignored -> {}
                case Expr.InRange ignored -> {}
                case Expr.LocalDir ignored -> {}
                case Expr.Vec3 ignored -> {}
                case Expr.Query ignored -> {}
            }
        });
    }

    /** Visits every {@link EntityRef} referenced inside {@code nbt}. */
    public static void forEachEntityRef(NbtValueExpr nbt, Consumer<EntityRef> visitor) {
        forEachNbtExpr(nbt, n -> {
            switch (n) {
                case NbtValueExpr.FromEntity fe -> visitor.accept(fe.target());
                case NbtValueExpr.StringSlice ss -> {
                    forEachEntityRef(ss.start(), visitor);
                    forEachEntityRef(ss.end(), visitor);
                }
                case NbtValueExpr.Literal ignored -> {}
                case NbtValueExpr.FromStorage ignored -> {}
                case NbtValueExpr.FromBlock ignored -> {}
                case NbtValueExpr.MacroParam ignored -> {}
                case NbtValueExpr.MacroTemplateCompound ignored -> {}
                case NbtValueExpr.MacroTemplateList ignored -> {}
                case NbtValueExpr.None ignored -> {}
            }
        });
    }

    /** Visits every {@link EntityRef} referenced inside a {@link Callee}. */
    public static void forEachEntityRef(Callee callee, Consumer<EntityRef> visitor) {
        if (callee == null) return;
        switch (callee) {
            case Callee.Direct ignored -> {}
            case Callee.Tag ignored -> {}
            case Callee.TagMacro tm -> {
                if (tm.argEntityTarget() != null) visitor.accept(tm.argEntityTarget());
            }
            case Callee.ParamMacro pm -> {
                if (pm.argEntityTarget() != null) visitor.accept(pm.argEntityTarget());
            }
            case Callee.DynamicMacro dm -> {
                if (dm.argEntityTarget() != null) visitor.accept(dm.argEntityTarget());
            }
            case Callee.DynamicTarget dt -> {
                if (dt.argEntityTarget() != null) visitor.accept(dt.argEntityTarget());
            }
        }
    }

    // ---- Exhaustive Local-Use & Local-Def Collectors ----

    public static void collectUsedLocals(Region region, Set<Integer> out) {
        forEachOp(region, op -> collectUsedLocalsInOp(op, out));
    }

    public static void collectUsedLocalsInOp(IrOp op, Set<Integer> out) {
        switch (op) {
            case IrOp.If g -> collectUsedLocals(g.cond(), out);
            case IrOp.Switch sw -> collectUsedLocals(sw.scrutinee(), out);
            case IrOp.Loop ignored -> {}
            case IrOp.LoopControl ignored -> {}
            case IrOp.Return r -> collectUsedLocals(r.value(), out);
            case IrOp.ForEachEntity ignored -> {}
            case IrOp.CaptureResult cr -> collectUsedLocals(cr.sink(), out);
            case IrOp.WriteState ws -> {
                if (!(ws.target() instanceof StateLoc.Local)) {
                    collectUsedLocals(ws.target(), out);
                }
                collectUsedLocals(ws.value(), out);
            }
            case IrOp.Call c -> {
                collectUsedLocals(c.target(), out);
                for (Expr a : c.args()) collectUsedLocals(a, out);
            }
            case IrOp.Intrinsic intr -> {
                for (Expr a : intr.args()) collectUsedLocals(a, out);
            }
        }
    }

    public static void collectUsedLocals(StateLoc loc, Set<Integer> out) {
        if (loc == null) return;
        switch (loc) {
            case StateLoc.Local l -> out.add(l.id());
            case StateLoc.EntityField ef -> collectEntityRefLocal(ef.entity(), out);
            case StateLoc.EntityTag et -> collectEntityRefLocal(et.entity(), out);
            case StateLoc.EntityPath ep -> collectEntityRefLocal(ep.entity(), out);
            case StateLoc.Ctx ignored -> {}
            case StateLoc.Score ignored -> {}
            case StateLoc.Storage ignored -> {}
            case StateLoc.Block ignored -> {}
            case StateLoc.BlockPath ignored -> {}
            case StateLoc.Bossbar ignored -> {}
        }
    }

    public static void collectUsedLocals(Expr expr, Set<Integer> out) {
        if (expr == null) return;
        forEachExpr(expr, e -> {
            switch (e) {
                case Expr.Load ld -> collectUsedLocals(ld.loc(), out);
                case Expr.HasState hs -> collectUsedLocals(hs.loc(), out);
                case Expr.Const c -> {
                    if (c.value() instanceof EntityRef ref) collectEntityRefLocal(ref, out);
                    else if (c.value() instanceof NbtValueExpr nbt) collectUsedLocals(nbt, out);
                    else if (c.value() instanceof Expr embedded) collectUsedLocals(embedded, out);
                    else if (c.value() instanceof Callee callee) collectUsedLocals(callee, out);
                }
                case Expr.NbtTemplate nt -> collectUsedLocals(nt.template(), out);
                case Expr.MacroArg ignored -> {}
                case Expr.Unary ignored -> {}
                case Expr.Binary ignored -> {}
                case Expr.InRange ignored -> {}
                case Expr.LocalDir ignored -> {}
                case Expr.Vec3 ignored -> {}
                case Expr.Query ignored -> {}
            }
        });
    }

    public static void collectUsedLocals(NbtValueExpr nbt, Set<Integer> out) {
        forEachNbtExpr(nbt, n -> {
            switch (n) {
                case NbtValueExpr.FromEntity fe -> collectEntityRefLocal(fe.target(), out);
                case NbtValueExpr.StringSlice ss -> {
                    collectUsedLocals(ss.start(), out);
                    collectUsedLocals(ss.end(), out);
                }
                case NbtValueExpr.Literal ignored -> {}
                case NbtValueExpr.FromStorage ignored -> {}
                case NbtValueExpr.FromBlock ignored -> {}
                case NbtValueExpr.MacroParam ignored -> {}
                case NbtValueExpr.MacroTemplateCompound ignored -> {}
                case NbtValueExpr.MacroTemplateList ignored -> {}
                case NbtValueExpr.None ignored -> {}
            }
        });
    }

    public static void collectUsedLocals(Callee callee, Set<Integer> out) {
        forEachEntityRef(callee, ref -> collectEntityRefLocal(ref, out));
    }

    private static void collectEntityRefLocal(EntityRef ref, Set<Integer> out) {
        if (ref == null) return;
        switch (ref) {
            case EntityRef.EntityLocal el -> out.add(el.localIndex());
            case EntityRef.Self ignored -> {}
            case EntityRef.SingleSelector ignored -> {}
            case EntityRef.MacroEntity ignored -> {}
        }
    }

    public static int maxLocalId(Region region) {
        int[] max = new int[]{-1};
        forEachOp(region, op -> {
            switch (op) {
                case IrOp.WriteState ws -> {
                    if (ws.target() instanceof StateLoc.Local l) max[0] = Math.max(max[0], l.id());
                }
                case IrOp.Intrinsic intr -> {
                    if (intr.dstLocal() >= 0) max[0] = Math.max(max[0], intr.dstLocal());
                }
                case IrOp.ForEachEntity f -> max[0] = Math.max(max[0], f.elemLocal());
                case IrOp.If ignored -> {}
                case IrOp.Switch ignored -> {}
                case IrOp.Loop ignored -> {}
                case IrOp.LoopControl ignored -> {}
                case IrOp.Return ignored -> {}
                case IrOp.CaptureResult ignored -> {}
                case IrOp.Call ignored -> {}
            }
        });
        return max[0];
    }

    // ---- Exhaustive Alpha-Renaming & Entity-Local Rewriting (delegated to IrRewriter) ----

    public static Region renameLocal(Region region, int fromId, int toId) {
        return IrRewriter.renameLocal(fromId, toId).rewriteRegion(region);
    }

    public static Expr renameExpr(Expr expr, int fromId, int toId) {
        return IrRewriter.renameLocal(fromId, toId).rewriteExpr(expr);
    }

    /**
     * Rewrites all references to entity local {@code elemLocal} within {@code region} into
     * {@link EntityRef#SELF} / {@link StateLoc#CTX_EXECUTOR} (used when eliminating redundant
     * {@code ForEachEntity(@s, elemLocal, body)} scopes where {@code CTX_EXECUTOR} is invariant).
     */
    public static Region replaceEntityLocalWithSelf(Region region, int elemLocal) {
        return IrRewriter.replaceEntityLocalWithSelf(elemLocal).rewriteRegion(region);
    }

    public static Expr replaceEntityLocalWithSelfExpr(Expr expr, int elemLocal) {
        return IrRewriter.replaceEntityLocalWithSelf(elemLocal).rewriteExpr(expr);
    }

    // ---- Fine-Grained Scoreboard Dummy-Objective Assumption Collector ----

    /**
     * Collects every scoreboard objective name assumed to be {@link ObjectiveKind#DUMMY} by
     * {@code rootFnId} and its statically reachable call-graph closure inside {@code pack}.
     */
    public static Set<String> collectAssumedDummyObjectives(IrPack pack, ResourceId rootFnId) {
        if (pack == null || rootFnId == null) return Set.of();
        IrFunction root = pack.function(rootFnId);
        if (root == null) return Set.of();
        Set<String> out = new HashSet<>();
        Set<ResourceId> visited = new HashSet<>();
        java.util.ArrayDeque<IrFunction> queue = new java.util.ArrayDeque<>();
        visited.add(rootFnId);
        queue.add(root);
        while (!queue.isEmpty()) {
            IrFunction fn = queue.poll();
            collectAssumedDummyObjectivesInto(fn, pack, out);
            forEachOp(fn.body(), op -> {
                if (op instanceof IrOp.Call call) {
                    enqueueCallee(call.target(), pack, visited, queue);
                } else if (op instanceof IrOp.Intrinsic intr
                        && intr.desc() == OpRegistry.CALL_FUNCTION_PRED
                        && !intr.args().isEmpty()
                        && intr.args().get(0) instanceof Expr.Const con
                        && con.value() instanceof Callee callee) {
                    enqueueCallee(callee, pack, visited, queue);
                }
            });
        }
        return out.isEmpty() ? Set.of() : Set.copyOf(out);
    }

    private static void enqueueCallee(
            Callee callee, IrPack pack, Set<ResourceId> visited, java.util.ArrayDeque<IrFunction> queue
    ) {
        switch (callee) {
            case Callee.Direct d -> enqueueFn(d.target(), pack, visited, queue);
            case Callee.ParamMacro pm -> enqueueFn(pm.target(), pack, visited, queue);
            case Callee.DynamicMacro dm -> enqueueFn(dm.target(), pack, visited, queue);
            case Callee.Tag t -> {
                for (ResourceId m : pack.tagTargets(t.tagId())) enqueueFn(m, pack, visited, queue);
            }
            case Callee.TagMacro tm -> {
                for (ResourceId m : pack.tagTargets(tm.tagId())) enqueueFn(m, pack, visited, queue);
            }
            case Callee.DynamicTarget ignored -> {}
        }
    }

    private static void enqueueFn(
            ResourceId id, IrPack pack, Set<ResourceId> visited, java.util.ArrayDeque<IrFunction> queue
    ) {
        if (id != null && visited.add(id)) {
            IrFunction dep = pack.function(id);
            if (dep != null) queue.add(dep);
        }
    }

    private static void collectAssumedDummyObjectivesInto(IrFunction fn, IrPack pack, Set<String> out) {
        if (fn == null || fn.body() == null) return;
        forEachOp(fn.body(), op -> {
            forEachStateLocInOp(op, loc -> recordStateLocDummies(loc, pack, out));
            if (op instanceof IrOp.ForEachEntity fe && fe.selector() != null) {
                recordSelectorScoreDummies(fe.selector(), pack, out);
            }
            forEachExprInOp(op, expr -> recordExprNodeDummies(expr, pack, out));
            if (op instanceof IrOp.Intrinsic intr) {
                OpDesc d = intr.desc();
                if (d == OpRegistry.SCORE_RESET_ALL) {
                    recordStringArgObj(intr.args(), 1, pack, out);
                }
            }
        });
    }

    public static void collectAssumedDummyObjectivesFromStateLoc(StateLoc loc, IrPack pack, Set<String> out) {
        if (loc == null || out == null) return;
        recordStateLocDummies(loc, pack, out);
    }

    public static void collectAssumedDummyObjectivesFromSelector(SelectorPlan sel, IrPack pack, Set<String> out) {
        if (sel == null || out == null) return;
        recordSelectorScoreDummies(sel, pack, out);
    }

    public static void collectAssumedDummyObjectivesFromCallee(Callee callee, IrPack pack, Set<String> out) {
        if (callee == null || out == null) return;
        forEachStateLocInCallee(callee, loc -> recordStateLocDummies(loc, pack, out));
    }

    public static void collectAssumedDummyObjectivesFromIntrinsic(
            OpDesc desc, List<Expr> args, IrPack pack, Set<String> out
    ) {
        if (out == null) return;
        if (args != null) {
            for (Expr a : args) {
                collectAssumedDummyObjectivesFromExpr(a, pack, out);
            }
            if (desc == OpRegistry.SCORE_RESET_ALL) {
                recordStringArgObj(args, 1, pack, out);
            }
        }
    }

    public static void collectAssumedDummyObjectivesFromExpr(Expr expr, IrPack pack, Set<String> out) {
        if (expr == null) return;
        forEachExpr(expr, node -> {
            if (node instanceof Expr.Load ld) {
                recordStateLocDummies(ld.loc(), pack, out);
            } else if (node instanceof Expr.HasState hs) {
                recordStateLocDummies(hs.loc(), pack, out);
            } else if (node instanceof Expr.NbtTemplate nt) {
                recordNbtDummies(nt.template(), pack, out);
            }
            recordExprNodeDummies(node, pack, out);
        });
    }

    private static void recordExprNodeDummies(Expr expr, IrPack pack, Set<String> out) {
        if (expr instanceof Expr.Const con) {
            recordConstObjDummies(con.value(), pack, out);
        } else if (expr instanceof Expr.Query q) {
            OpDesc d = q.desc();
            if (d == OpRegistry.SCORE_MATCHES_CHECK) {
                recordStringArgObj(q.args(), 1, pack, out);
            } else if (d == OpRegistry.SCORE_COMPARE_CHECK) {
                recordStringArgObj(q.args(), 1, pack, out);
                recordStringArgObj(q.args(), 4, pack, out);
            } else if (d == OpRegistry.PREDICATE_EVAL && pack != null && !q.args().isEmpty()
                    && q.args().get(0) instanceof Expr.Const predCon
                    && predCon.value() instanceof ResourceId predId) {
                PredExpr pred = pack.predicate(predId);
                if (pred != null) {
                    recordPredExprDummies(pred, pack, out);
                }
            } else if (d == OpRegistry.PREDICATE_EVAL_INLINE && !q.args().isEmpty()
                    && q.args().get(0) instanceof Expr.Const inlineCon) {
                if (inlineCon.value() instanceof PredExpr pred) {
                    recordPredExprDummies(pred, pack, out);
                } else if (inlineCon.value() instanceof ScoreSlot slot) {
                    recordScoreSlotDummy(slot, pack, out);
                }
            }
        }
    }

    private static void recordStateLocDummies(StateLoc loc, IrPack pack, Set<String> out) {
        if (loc == null) return;
        switch (loc) {
            case StateLoc.Score sc -> recordScoreSlotDummy(sc.slot(), pack, out);
            case StateLoc.EntityField ef -> recordEntityRefScoreDummies(ef.entity(), pack, out);
            case StateLoc.EntityTag et -> recordEntityRefScoreDummies(et.entity(), pack, out);
            case StateLoc.EntityPath ep -> recordEntityRefScoreDummies(ep.entity(), pack, out);
            case StateLoc.Local ignored -> {}
            case StateLoc.Ctx ignored -> {}
            case StateLoc.Storage ignored -> {}
            case StateLoc.Block ignored -> {}
            case StateLoc.BlockPath ignored -> {}
            case StateLoc.Bossbar ignored -> {}
        }
    }

    private static void recordConstObjDummies(Object v, IrPack pack, Set<String> out) {
        if (v == null) return;
        if (v instanceof ScoreSlot slot) {
            recordScoreSlotDummy(slot, pack, out);
        } else if (v instanceof SelectorPlan sel) {
            recordSelectorScoreDummies(sel, pack, out);
        } else if (v instanceof EntityRef ref) {
            recordEntityRefScoreDummies(ref, pack, out);
        } else if (v instanceof ScoreHolder.Selected shs && shs.selector() != null) {
            recordSelectorScoreDummies(shs.selector(), pack, out);
        } else if (v instanceof Expr embedded) {
            collectAssumedDummyObjectivesFromExpr(embedded, pack, out);
        } else if (v instanceof NbtValueExpr nbt) {
            recordNbtDummies(nbt, pack, out);
        } else if (v instanceof PredExpr pred) {
            recordPredExprDummies(pred, pack, out);
        } else if (v instanceof Callee callee) {
            forEachStateLocInCallee(callee, loc -> recordStateLocDummies(loc, pack, out));
        }
    }

    private static void recordNbtDummies(NbtValueExpr nbt, IrPack pack, Set<String> out) {
        if (nbt == null) return;
        forEachNbtExpr(nbt, node -> {
            if (node instanceof NbtValueExpr.FromEntity fe) {
                recordEntityRefScoreDummies(fe.target(), pack, out);
            } else if (node instanceof NbtValueExpr.StringSlice ss) {
                collectAssumedDummyObjectivesFromExpr(ss.start(), pack, out);
                collectAssumedDummyObjectivesFromExpr(ss.end(), pack, out);
            }
        });
    }

    private static void recordPredExprDummies(PredExpr pred, IrPack pack, Set<String> out) {
        if (pred == null) return;
        switch (pred) {
            case PredExpr.ValueCheck vc -> recordScoreSlotDummy(vc.slot(), pack, out);
            case PredExpr.EntityProps ep -> {
                for (String obj : ep.scores().keySet()) {
                    if (obj != null && (pack == null || pack.isDummyObjective(obj))) {
                        out.add(obj);
                    }
                }
            }
            case PredExpr.Inverted inv -> recordPredExprDummies(inv.term(), pack, out);
            case PredExpr.AllOf a -> {
                for (PredExpr t : a.terms()) recordPredExprDummies(t, pack, out);
            }
            case PredExpr.AnyOf a -> {
                for (PredExpr t : a.terms()) recordPredExprDummies(t, pack, out);
            }
            case PredExpr.RandomChance ignored -> {}
            case PredExpr.OpaquePredicate ignored -> {}
        }
    }

    private static void recordEntityRefScoreDummies(EntityRef ref, IrPack pack, Set<String> out) {
        if (ref instanceof EntityRef.SingleSelector ss && ss.selector() != null) {
            recordSelectorScoreDummies(ss.selector(), pack, out);
        }
    }

    private static void recordScoreSlotDummy(ScoreSlot slot, IrPack pack, Set<String> out) {
        if (slot == null) return;
        if (slot.holder() instanceof ScoreHolder.Selected shs && shs.selector() != null) {
            recordSelectorScoreDummies(shs.selector(), pack, out);
        }
        if (slot.objective() != null && !slot.hasDynamicObjective() && slot.isDummy(pack)) {
            out.add(slot.objective());
        }
    }

    private static void recordSelectorScoreDummies(SelectorPlan sel, IrPack pack, Set<String> out) {
        if (sel == null || sel.scoreFilters().isEmpty()) return;
        for (String obj : sel.scoreFilters().keySet()) {
            if (obj != null && (pack == null || pack.isDummyObjective(obj))) {
                out.add(obj);
            }
        }
    }

    private static void recordStringArgObj(List<Expr> args, int argIdx, IrPack pack, Set<String> out) {
        if (argIdx < args.size()
                && args.get(argIdx) instanceof Expr.Const con
                && con.value() instanceof String obj
                && !obj.isEmpty()
                && (pack == null || pack.isDummyObjective(obj))) {
            out.add(obj);
        }
    }
}
