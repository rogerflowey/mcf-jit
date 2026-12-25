package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;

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

    /** Visits every {@link Expr} directly owned by {@code op} (recursively traversing sub-expressions). */
    public static void forEachExprInOp(IrOp op, Consumer<Expr> visitor) {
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

    public static void forEachStateLocInNbt(NbtValueExpr nbt, Consumer<StateLoc> visitor) {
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

    public static void forEachStateLocInCallee(Callee callee, Consumer<StateLoc> visitor) {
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

    // ---- Exhaustive Alpha-Renaming ----

    public static Region renameLocal(Region region, int fromId, int toId) {
        if (fromId == toId) return region;
        List<IrOp> out = new ArrayList<>(region.ops().size());
        boolean changed = false;
        for (IrOp op : region.ops()) {
            IrOp renamed = renameOp(op, fromId, toId);
            if (renamed != op) changed = true;
            out.add(renamed);
        }
        return changed ? new Region(out) : region;
    }

    public static IrOp renameOp(IrOp op, int fromId, int toId) {
        return switch (op) {
            case IrOp.If g -> new IrOp.If(
                    renameExpr(g.cond(), fromId, toId),
                    renameLocal(g.thenBody(), fromId, toId),
                    renameLocal(g.elseBody(), fromId, toId),
                    g.countsQuota(), g.sourceLine());
            case IrOp.Switch sw -> new IrOp.Switch(
                    renameExpr(sw.scrutinee(), fromId, toId),
                    sw.cases().stream().map(c -> new IrOp.SwitchCase(c.key(), renameLocal(c.body(), fromId, toId))).toList(),
                    renameLocal(sw.defaultBody(), fromId, toId),
                    sw.sourceLine());
            case IrOp.Loop l -> new IrOp.Loop(renameLocal(l.body(), fromId, toId),
                    l.quotaWeight(), l.propagateReturn(), l.sourceLine());
            case IrOp.LoopControl lc -> lc;
            case IrOp.Return r -> new IrOp.Return(
                    r.value() != null ? renameExpr(r.value(), fromId, toId) : null,
                    r.isFail(), r.isRunWrapper(),
                    r.isRunWrapper() ? renameLocal(r.runBody(), fromId, toId) : Region.EMPTY,
                    r.sourceLine());
            case IrOp.ForEachEntity f -> new IrOp.ForEachEntity(
                    f.selector(), f.relation(), f.elemLocal(),
                    f.elemLocal() == fromId ? f.body() : renameLocal(f.body(), fromId, toId),
                    f.sourceLine());
            case IrOp.CaptureResult cr -> new IrOp.CaptureResult(
                    cr.mode(), renameLoc(cr.sink(), fromId, toId), cr.numericType(), cr.scale(),
                    renameLocal(cr.body(), fromId, toId), cr.sourceLine());
            case IrOp.WriteState ws -> new IrOp.WriteState(
                    renameLoc(ws.target(), fromId, toId),
                    renameExpr(ws.value(), fromId, toId),
                    ws.countsQuota(), ws.sourceLine(), ws.ensurePresentSrc());
            case IrOp.Call c -> new IrOp.Call(
                    renameCallee(c.target(), fromId, toId),
                    c.args().stream().map(a -> renameExpr(a, fromId, toId)).toList(),
                    c.callSiteId(), c.sourceLine());
            case IrOp.Intrinsic intr -> new IrOp.Intrinsic(
                    intr.desc(),
                    intr.args().stream().map(a -> renameExpr(a, fromId, toId)).toList(),
                    intr.dstLocal() == fromId ? toId : intr.dstLocal(),
                    intr.sourceLine());
        };
    }

    public static StateLoc renameLoc(StateLoc loc, int fromId, int toId) {
        return switch (loc) {
            case StateLoc.Local l -> l.id() == fromId ? new StateLoc.Local(toId, l.type()) : l;
            case StateLoc.EntityField ef -> new StateLoc.EntityField(renameEntityRef(ef.entity(), fromId, toId), ef.field());
            case StateLoc.EntityTag et -> new StateLoc.EntityTag(renameEntityRef(et.entity(), fromId, toId), et.tag());
            case StateLoc.EntityPath ep -> new StateLoc.EntityPath(renameEntityRef(ep.entity(), fromId, toId), ep.path());
            case StateLoc.Ctx ignored -> loc;
            case StateLoc.Score ignored -> loc;
            case StateLoc.Storage ignored -> loc;
            case StateLoc.Block ignored -> loc;
            case StateLoc.BlockPath ignored -> loc;
            case StateLoc.Bossbar ignored -> loc;
        };
    }

    public static EntityRef renameEntityRef(EntityRef ref, int fromId, int toId) {
        if (ref == null) return null;
        return switch (ref) {
            case EntityRef.EntityLocal el -> el.localIndex() == fromId
                    ? new EntityRef.EntityLocal(toId, el.isSelfEntity()) : el;
            case EntityRef.Self ignored -> ref;
            case EntityRef.SingleSelector ignored -> ref;
            case EntityRef.MacroEntity ignored -> ref;
        };
    }

    public static Callee renameCallee(Callee callee, int fromId, int toId) {
        return switch (callee) {
            case Callee.Direct ignored -> callee;
            case Callee.Tag ignored -> callee;
            case Callee.TagMacro tm -> tm.argEntityTarget() == null ? tm
                    : new Callee.TagMacro(tm.tagId(), tm.boundArgNames(),
                            tm.argStorageNs(), tm.argStoragePath(),
                            renameEntityRef(tm.argEntityTarget(), fromId, toId), tm.argEntityPath(),
                            tm.argBlockPos(), tm.argBlockPath());
            case Callee.ParamMacro pm -> pm.argEntityTarget() == null ? pm
                    : new Callee.ParamMacro(pm.target(), pm.boundArgNames(),
                            pm.argStorageNs(), pm.argStoragePath(),
                            renameEntityRef(pm.argEntityTarget(), fromId, toId), pm.argEntityPath());
            case Callee.DynamicMacro dm -> dm.argEntityTarget() == null ? dm
                    : new Callee.DynamicMacro(dm.target(), dm.inlineArgNames(),
                            dm.argStorageNs(), dm.argStoragePath(),
                            renameEntityRef(dm.argEntityTarget(), fromId, toId), dm.argEntityPath());
            case Callee.DynamicTarget dt -> dt.argEntityTarget() == null ? dt
                    : new Callee.DynamicTarget(dt.targetTemplate(), dt.boundArgNames(),
                            dt.argStorageNs(), dt.argStoragePath(),
                            renameEntityRef(dt.argEntityTarget(), fromId, toId), dt.argEntityPath(),
                            dt.argBlockPos(), dt.argBlockPath(), dt.rawFallbackTemplate());
        };
    }

    public static NbtValueExpr renameNbtExpr(NbtValueExpr nbt, int fromId, int toId) {
        if (nbt == null) return null;
        return switch (nbt) {
            case NbtValueExpr.Literal ignored -> nbt;
            case NbtValueExpr.FromStorage ignored -> nbt;
            case NbtValueExpr.FromBlock ignored -> nbt;
            case NbtValueExpr.MacroParam ignored -> nbt;
            case NbtValueExpr.None ignored -> nbt;
            case NbtValueExpr.FromEntity fe -> new NbtValueExpr.FromEntity(
                    renameEntityRef(fe.target(), fromId, toId), fe.path());
            case NbtValueExpr.StringSlice ss -> new NbtValueExpr.StringSlice(
                    renameNbtExpr(ss.source(), fromId, toId),
                    renameExpr(ss.start(), fromId, toId),
                    renameExpr(ss.end(), fromId, toId));
            case NbtValueExpr.MacroTemplateCompound c -> {
                Map<String, NbtValueExpr> next = new LinkedHashMap<>();
                for (var e : c.entries().entrySet()) {
                    next.put(e.getKey(), renameNbtExpr(e.getValue(), fromId, toId));
                }
                yield new NbtValueExpr.MacroTemplateCompound(next);
            }
            case NbtValueExpr.MacroTemplateList l -> new NbtValueExpr.MacroTemplateList(
                    l.elements().stream().map(e -> renameNbtExpr(e, fromId, toId)).toList());
        };
    }

    public static Expr renameExpr(Expr expr, int fromId, int toId) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Load ld -> new Expr.Load(renameLoc(ld.loc(), fromId, toId), ld.type());
            case Expr.HasState hs -> new Expr.HasState(renameLoc(hs.loc(), fromId, toId));
            case Expr.Const c -> {
                if (c.value() instanceof EntityRef ref) yield Expr.Const.ofObj(renameEntityRef(ref, fromId, toId));
                if (c.value() instanceof NbtValueExpr nbt) yield Expr.Const.ofObj(renameNbtExpr(nbt, fromId, toId));
                if (c.value() instanceof Expr embedded) yield Expr.Const.ofObj(renameExpr(embedded, fromId, toId));
                if (c.value() instanceof Callee callee) {
                    Callee nc = renameCallee(callee, fromId, toId);
                    yield nc == callee ? c : Expr.Const.ofObj(nc);
                }
                yield c;
            }
            case Expr.NbtTemplate nt -> new Expr.NbtTemplate(renameNbtExpr(nt.template(), fromId, toId));
            case Expr.MacroArg ignored -> expr;
            case Expr.Unary ignored -> expr.mapChildren(child -> renameExpr(child, fromId, toId));
            case Expr.Binary ignored -> expr.mapChildren(child -> renameExpr(child, fromId, toId));
            case Expr.InRange ignored -> expr.mapChildren(child -> renameExpr(child, fromId, toId));
            case Expr.LocalDir ignored -> expr.mapChildren(child -> renameExpr(child, fromId, toId));
            case Expr.Vec3 ignored -> expr.mapChildren(child -> renameExpr(child, fromId, toId));
            case Expr.Query ignored -> expr.mapChildren(child -> renameExpr(child, fromId, toId));
        };
    }

    /**
     * Rewrites all references to entity local {@code elemLocal} within {@code region} into
     * {@link EntityRef#SELF} / {@link StateLoc#CTX_EXECUTOR} (used when eliminating redundant
     * {@code ForEachEntity(@s, elemLocal, body)} scopes where {@code CTX_EXECUTOR} is invariant).
     */
    public static Region replaceEntityLocalWithSelf(Region region, int elemLocal) {
        List<IrOp> out = new ArrayList<>(region.ops().size());
        boolean changed = false;
        for (IrOp op : region.ops()) {
            IrOp updated = replaceEntityLocalWithSelfOp(op, elemLocal);
            if (updated != op) changed = true;
            out.add(updated);
        }
        return changed ? new Region(out) : region;
    }

    public static IrOp replaceEntityLocalWithSelfOp(IrOp op, int elemLocal) {
        return switch (op) {
            case IrOp.If g -> new IrOp.If(
                    replaceEntityLocalWithSelfExpr(g.cond(), elemLocal),
                    replaceEntityLocalWithSelf(g.thenBody(), elemLocal),
                    replaceEntityLocalWithSelf(g.elseBody(), elemLocal),
                    g.countsQuota(), g.sourceLine());
            case IrOp.Switch sw -> new IrOp.Switch(
                    replaceEntityLocalWithSelfExpr(sw.scrutinee(), elemLocal),
                    sw.cases().stream()
                            .map(c -> new IrOp.SwitchCase(c.key(), replaceEntityLocalWithSelf(c.body(), elemLocal)))
                            .toList(),
                    replaceEntityLocalWithSelf(sw.defaultBody(), elemLocal),
                    sw.sourceLine());
            case IrOp.Loop l -> new IrOp.Loop(
                    replaceEntityLocalWithSelf(l.body(), elemLocal),
                    l.quotaWeight(), l.propagateReturn(), l.sourceLine());
            case IrOp.LoopControl lc -> lc;
            case IrOp.Return r -> new IrOp.Return(
                    r.value() != null ? replaceEntityLocalWithSelfExpr(r.value(), elemLocal) : null,
                    r.isFail(), r.isRunWrapper(),
                    r.isRunWrapper() ? replaceEntityLocalWithSelf(r.runBody(), elemLocal) : Region.EMPTY,
                    r.sourceLine());
            case IrOp.ForEachEntity f -> new IrOp.ForEachEntity(
                    f.selector(), f.relation(), f.elemLocal(),
                    f.elemLocal() == elemLocal ? f.body() : replaceEntityLocalWithSelf(f.body(), elemLocal),
                    f.sourceLine());
            case IrOp.CaptureResult cr -> new IrOp.CaptureResult(
                    cr.mode(),
                    replaceEntityLocalWithSelfLoc(cr.sink(), elemLocal),
                    cr.numericType(), cr.scale(),
                    replaceEntityLocalWithSelf(cr.body(), elemLocal),
                    cr.sourceLine());
            case IrOp.WriteState ws -> new IrOp.WriteState(
                    replaceEntityLocalWithSelfLoc(ws.target(), elemLocal),
                    replaceEntityLocalWithSelfExpr(ws.value(), elemLocal),
                    ws.countsQuota(), ws.sourceLine(), ws.ensurePresentSrc());
            case IrOp.Call c -> new IrOp.Call(
                    replaceEntityLocalWithSelfCallee(c.target(), elemLocal),
                    c.args().stream().map(a -> replaceEntityLocalWithSelfExpr(a, elemLocal)).toList(),
                    c.callSiteId(), c.sourceLine());
            case IrOp.Intrinsic intr -> new IrOp.Intrinsic(
                    intr.desc(),
                    intr.args().stream().map(a -> replaceEntityLocalWithSelfExpr(a, elemLocal)).toList(),
                    intr.dstLocal(), intr.sourceLine());
        };
    }

    public static StateLoc replaceEntityLocalWithSelfLoc(StateLoc loc, int elemLocal) {
        return switch (loc) {
            case StateLoc.EntityField ef -> {
                EntityRef nr = replaceEntityLocalWithSelfRef(ef.entity(), elemLocal);
                yield nr == ef.entity() ? ef : new StateLoc.EntityField(nr, ef.field());
            }
            case StateLoc.EntityTag et -> {
                EntityRef nr = replaceEntityLocalWithSelfRef(et.entity(), elemLocal);
                yield nr == et.entity() ? et : new StateLoc.EntityTag(nr, et.tag());
            }
            case StateLoc.EntityPath ep -> {
                EntityRef nr = replaceEntityLocalWithSelfRef(ep.entity(), elemLocal);
                yield nr == ep.entity() ? ep : new StateLoc.EntityPath(nr, ep.path());
            }
            case StateLoc.Local ignored -> loc;
            case StateLoc.Ctx ignored -> loc;
            case StateLoc.Score ignored -> loc;
            case StateLoc.Storage ignored -> loc;
            case StateLoc.Block ignored -> loc;
            case StateLoc.BlockPath ignored -> loc;
            case StateLoc.Bossbar ignored -> loc;
        };
    }

    public static EntityRef replaceEntityLocalWithSelfRef(EntityRef ref, int elemLocal) {
        if (ref == null) return null;
        return switch (ref) {
            case EntityRef.EntityLocal el -> el.localIndex() == elemLocal ? EntityRef.SELF : el;
            case EntityRef.Self ignored -> ref;
            case EntityRef.SingleSelector ignored -> ref;
            case EntityRef.MacroEntity ignored -> ref;
        };
    }

    public static Callee replaceEntityLocalWithSelfCallee(Callee callee, int elemLocal) {
        return switch (callee) {
            case Callee.Direct ignored -> callee;
            case Callee.Tag ignored -> callee;
            case Callee.TagMacro tm -> {
                if (tm.argEntityTarget() == null) yield tm;
                EntityRef nr = replaceEntityLocalWithSelfRef(tm.argEntityTarget(), elemLocal);
                yield nr == tm.argEntityTarget() ? tm
                        : new Callee.TagMacro(tm.tagId(), tm.boundArgNames(),
                                tm.argStorageNs(), tm.argStoragePath(),
                                nr, tm.argEntityPath(),
                                tm.argBlockPos(), tm.argBlockPath());
            }
            case Callee.ParamMacro pm -> {
                if (pm.argEntityTarget() == null) yield pm;
                EntityRef nr = replaceEntityLocalWithSelfRef(pm.argEntityTarget(), elemLocal);
                yield nr == pm.argEntityTarget() ? pm
                        : new Callee.ParamMacro(pm.target(), pm.boundArgNames(),
                                pm.argStorageNs(), pm.argStoragePath(),
                                nr, pm.argEntityPath());
            }
            case Callee.DynamicMacro dm -> {
                if (dm.argEntityTarget() == null) yield dm;
                EntityRef nr = replaceEntityLocalWithSelfRef(dm.argEntityTarget(), elemLocal);
                yield nr == dm.argEntityTarget() ? dm
                        : new Callee.DynamicMacro(dm.target(), dm.inlineArgNames(),
                                dm.argStorageNs(), dm.argStoragePath(),
                                nr, dm.argEntityPath());
            }
            case Callee.DynamicTarget dt -> {
                if (dt.argEntityTarget() == null) yield dt;
                EntityRef nr = replaceEntityLocalWithSelfRef(dt.argEntityTarget(), elemLocal);
                yield nr == dt.argEntityTarget() ? dt
                        : new Callee.DynamicTarget(dt.targetTemplate(), dt.boundArgNames(),
                                dt.argStorageNs(), dt.argStoragePath(),
                                nr, dt.argEntityPath(),
                                dt.argBlockPos(), dt.argBlockPath(),
                                dt.rawFallbackTemplate());
            }
        };
    }

    public static NbtValueExpr replaceEntityLocalWithSelfNbt(NbtValueExpr nbt, int elemLocal) {
        if (nbt == null) return null;
        return switch (nbt) {
            case NbtValueExpr.Literal ignored -> nbt;
            case NbtValueExpr.FromStorage ignored -> nbt;
            case NbtValueExpr.FromBlock ignored -> nbt;
            case NbtValueExpr.MacroParam ignored -> nbt;
            case NbtValueExpr.None ignored -> nbt;
            case NbtValueExpr.FromEntity fe -> {
                EntityRef nr = replaceEntityLocalWithSelfRef(fe.target(), elemLocal);
                yield nr == fe.target() ? fe : new NbtValueExpr.FromEntity(nr, fe.path());
            }
            case NbtValueExpr.StringSlice ss -> new NbtValueExpr.StringSlice(
                    replaceEntityLocalWithSelfNbt(ss.source(), elemLocal),
                    replaceEntityLocalWithSelfExpr(ss.start(), elemLocal),
                    replaceEntityLocalWithSelfExpr(ss.end(), elemLocal));
            case NbtValueExpr.MacroTemplateCompound c -> {
                Map<String, NbtValueExpr> next = new LinkedHashMap<>();
                for (var e : c.entries().entrySet()) {
                    next.put(e.getKey(), replaceEntityLocalWithSelfNbt(e.getValue(), elemLocal));
                }
                yield new NbtValueExpr.MacroTemplateCompound(next);
            }
            case NbtValueExpr.MacroTemplateList l -> new NbtValueExpr.MacroTemplateList(
                    l.elements().stream().map(e -> replaceEntityLocalWithSelfNbt(e, elemLocal)).toList());
        };
    }

    public static Expr replaceEntityLocalWithSelfExpr(Expr expr, int elemLocal) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Local l && l.id() == elemLocal) {
                    yield new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
                }
                StateLoc nl = replaceEntityLocalWithSelfLoc(ld.loc(), elemLocal);
                yield nl == ld.loc() ? ld : new Expr.Load(nl, ld.type());
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Local l && l.id() == elemLocal) {
                    yield new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                            new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);
                }
                StateLoc nl = replaceEntityLocalWithSelfLoc(hs.loc(), elemLocal);
                yield nl == hs.loc() ? hs : new Expr.HasState(nl);
            }
            case Expr.Const c -> {
                if (c.value() instanceof EntityRef ref) {
                    EntityRef nr = replaceEntityLocalWithSelfRef(ref, elemLocal);
                    yield nr == ref ? c : Expr.Const.ofObj(nr);
                }
                if (c.value() instanceof NbtValueExpr nbt) {
                    yield Expr.Const.ofObj(replaceEntityLocalWithSelfNbt(nbt, elemLocal));
                }
                if (c.value() instanceof Expr embedded) {
                    yield Expr.Const.ofObj(replaceEntityLocalWithSelfExpr(embedded, elemLocal));
                }
                if (c.value() instanceof Callee callee) {
                    Callee nc = replaceEntityLocalWithSelfCallee(callee, elemLocal);
                    yield nc == callee ? c : Expr.Const.ofObj(nc);
                }
                yield c;
            }
            case Expr.NbtTemplate nt -> new Expr.NbtTemplate(replaceEntityLocalWithSelfNbt(nt.template(), elemLocal));
            case Expr.MacroArg ignored -> expr;
            case Expr.Unary ignored -> expr.mapChildren(child -> replaceEntityLocalWithSelfExpr(child, elemLocal));
            case Expr.Binary ignored -> expr.mapChildren(child -> replaceEntityLocalWithSelfExpr(child, elemLocal));
            case Expr.InRange ignored -> expr.mapChildren(child -> replaceEntityLocalWithSelfExpr(child, elemLocal));
            case Expr.LocalDir ignored -> expr.mapChildren(child -> replaceEntityLocalWithSelfExpr(child, elemLocal));
            case Expr.Vec3 ignored -> expr.mapChildren(child -> replaceEntityLocalWithSelfExpr(child, elemLocal));
            case Expr.Query ignored -> expr.mapChildren(child -> replaceEntityLocalWithSelfExpr(child, elemLocal));
        };
    }

    /** Applies {@code fn} bottom-up to every nested {@link Region} within {@code region}. */
    public static Region transformRegionsBottomUp(Region region, UnaryOperator<Region> fn) {
        List<IrOp> ops = region.ops();
        List<IrOp> mapped = null;
        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            IrOp updated = op.mapRegions(child -> transformRegionsBottomUp(child, fn));
            if (updated != op) {
                if (mapped == null) {
                    mapped = new ArrayList<>(ops.size());
                    for (int j = 0; j < i; j++) mapped.add(ops.get(j));
                }
                mapped.add(updated);
            } else if (mapped != null) {
                mapped.add(op);
            }
        }
        return fn.apply(mapped == null ? region : new Region(mapped));
    }

    // ---- Fine-Grained Scoreboard Dummy-Objective Assumption Collector ----

    /**
     * Collects every scoreboard objective name that {@code pack} may rely upon as
     * {@link ObjectiveKind#DUMMY} during lifting, optimization, or codegen (fine-grained deopt).
     */
    public static Set<String> collectAssumedDummyObjectives(IrPack pack) {
        if (pack == null) return Set.of();
        Set<String> out = new HashSet<>();
        for (IrFunction fn : pack.functions().values()) {
            collectAssumedDummyObjectivesInto(fn, pack, out);
        }
        return out.isEmpty() ? Set.of() : Set.copyOf(out);
    }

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

    /**
     * Collects every scoreboard objective name that {@code fn} assumes to be {@link ObjectiveKind#DUMMY}.
     */
    public static Set<String> collectAssumedDummyObjectives(IrFunction fn, IrPack packOrNull) {
        if (fn == null) return Set.of();
        Set<String> out = new HashSet<>();
        collectAssumedDummyObjectivesInto(fn, packOrNull, out);
        return out.isEmpty() ? Set.of() : Set.copyOf(out);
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
