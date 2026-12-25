package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Exhaustive, structurally sharing Java 21 pattern-matching rewriter over all {@code sealed}
 * Orthogonal IR v2 hierarchies ({@link Region}, {@link IrOp}, {@link StateLoc}, {@link EntityRef},
 * {@link Callee}, {@link NbtValueExpr}, {@link Expr}).
 * <p>
 * Centralizes IR tree rewriting in ONE place so embedded payloads inside {@link Expr.Const}
 * ({@link EntityRef}, {@link NbtValueExpr}, {@link Expr}, {@link Callee}), nested
 * {@link NbtValueExpr.StringSlice} bounds, and all {@link Callee} variants can never drift
 * across passes or lowerers.
 */
public class IrRewriter {

    protected IrRewriter() {}

    // ---- Built-in Rewriter Factories ----

    /** Rewriter that alpha-renames IR local {@code fromId} to {@code toId} (respecting {@code ForEachEntity} shadowing). */
    public static IrRewriter renameLocal(int fromId, int toId) {
        if (fromId == toId) {
            return IDENTITY;
        }
        return new IrRewriter() {
            @Override
            protected boolean shouldRewriteForEachBody(IrOp.ForEachEntity op) {
                return op.elemLocal() != fromId;
            }

            @Override
            protected int rewriteIntrinsicDstLocal(int dstLocal) {
                return dstLocal == fromId ? toId : dstLocal;
            }

            @Override
            protected StateLoc rewriteLocal(StateLoc.Local local) {
                return local.id() == fromId ? new StateLoc.Local(toId, local.type()) : local;
            }

            @Override
            protected EntityRef rewriteEntityLocal(EntityRef.EntityLocal entityLocal) {
                return entityLocal.localIndex() == fromId
                        ? new EntityRef.EntityLocal(toId, entityLocal.isSelfEntity())
                        : entityLocal;
            }
        };
    }

    /**
     * Rewriter that replaces references to entity local {@code elemLocal} with
     * {@link EntityRef#SELF} / {@link StateLoc#CTX_EXECUTOR} (respecting nested {@code ForEachEntity} shadowing).
     */
    public static IrRewriter replaceEntityLocalWithSelf(int elemLocal) {
        return new IrRewriter() {
            @Override
            protected boolean shouldRewriteForEachBody(IrOp.ForEachEntity op) {
                return op.elemLocal() != elemLocal;
            }

            @Override
            protected EntityRef rewriteEntityLocal(EntityRef.EntityLocal entityLocal) {
                return entityLocal.localIndex() == elemLocal ? EntityRef.SELF : entityLocal;
            }

            @Override
            protected Expr rewriteLoad(Expr.Load load) {
                if (load.loc() instanceof StateLoc.Local l && l.id() == elemLocal) {
                    return new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY);
                }
                return super.rewriteLoad(load);
            }

            @Override
            protected Expr rewriteHasState(Expr.HasState hasState) {
                if (hasState.loc() instanceof StateLoc.Local l && l.id() == elemLocal) {
                    return new Expr.Unary(
                            Expr.UnaryOp.NOT_NULL,
                            new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY),
                            ValueType.BOOL);
                }
                return super.rewriteHasState(hasState);
            }
        };
    }

    /**
     * Rewriter that shifts all IR local indices (including binders) by {@code localOffset} and
     * substitutes {@link Expr.MacroArg} nodes from {@code macroSubst} without recursing into
     * substituted caller-space expressions.
     */
    public static IrRewriter remapLocalsAndSubstituteMacroArgs(int localOffset, Map<String, Expr> macroSubst) {
        boolean hasSubst = macroSubst != null && !macroSubst.isEmpty();
        if (localOffset == 0 && !hasSubst) {
            return IDENTITY;
        }
        return new IrRewriter() {
            @Override
            protected int rewriteForEachElemLocal(int elemLocal) {
                return elemLocal + localOffset;
            }

            @Override
            protected int rewriteIntrinsicDstLocal(int dstLocal) {
                return dstLocal >= 0 ? dstLocal + localOffset : -1;
            }

            @Override
            protected StateLoc rewriteLocal(StateLoc.Local local) {
                return localOffset == 0 ? local : new StateLoc.Local(local.id() + localOffset, local.type());
            }

            @Override
            protected EntityRef rewriteEntityLocal(EntityRef.EntityLocal entityLocal) {
                return localOffset == 0
                        ? entityLocal
                        : new EntityRef.EntityLocal(entityLocal.localIndex() + localOffset, entityLocal.isSelfEntity());
            }

            @Override
            protected Expr rewriteMacroArg(Expr.MacroArg macroArg) {
                if (hasSubst) {
                    Expr sub = macroSubst.get(macroArg.paramName());
                    if (sub != null) {
                        return sub;
                    }
                }
                return macroArg;
            }
        };
    }

    private static final IrRewriter IDENTITY = new IrRewriter() {
        @Override public Region rewriteRegion(Region region) { return region; }
        @Override public IrOp rewriteOp(IrOp op) { return op; }
        @Override public StateLoc rewriteStateLoc(StateLoc loc) { return loc; }
        @Override public EntityRef rewriteEntityRef(EntityRef ref) { return ref; }
        @Override public Callee rewriteCallee(Callee callee) { return callee; }
        @Override public NbtValueExpr rewriteNbtExpr(NbtValueExpr nbt) { return nbt; }
        @Override public Expr rewriteExpr(Expr expr) { return expr; }
    };

    // ---- Extension Hooks ----

    protected int rewriteForEachElemLocal(int elemLocal) {
        return elemLocal;
    }

    protected boolean shouldRewriteForEachBody(IrOp.ForEachEntity op) {
        return true;
    }

    protected int rewriteIntrinsicDstLocal(int dstLocal) {
        return dstLocal;
    }

    protected StateLoc rewriteLocal(StateLoc.Local local) {
        return local;
    }

    protected EntityRef rewriteEntityLocal(EntityRef.EntityLocal entityLocal) {
        return entityLocal;
    }

    protected Expr rewriteMacroArg(Expr.MacroArg macroArg) {
        return macroArg;
    }

    protected Expr rewriteLoad(Expr.Load load) {
        StateLoc nl = rewriteStateLoc(load.loc());
        return nl == load.loc() ? load : new Expr.Load(nl, load.type());
    }

    protected Expr rewriteHasState(Expr.HasState hasState) {
        StateLoc nl = rewriteStateLoc(hasState.loc());
        return nl == hasState.loc() ? hasState : new Expr.HasState(nl);
    }

    // ---- Exhaustive Tree Rewriting ----

    public Region rewriteRegion(Region region) {
        if (region == null) return null;
        List<IrOp> ops = region.ops();
        if (ops.isEmpty()) return region;
        List<IrOp> out = null;
        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            IrOp mapped = rewriteOp(op);
            if (mapped != op && out == null) {
                out = new ArrayList<>(ops.size());
                for (int j = 0; j < i; j++) out.add(ops.get(j));
            }
            if (out != null) {
                out.add(mapped);
            }
        }
        return out == null ? region : new Region(out);
    }

    public IrOp rewriteOp(IrOp op) {
        if (op == null) return null;
        return switch (op) {
            case IrOp.If g -> {
                Expr nc = rewriteExpr(g.cond());
                Region nt = rewriteRegion(g.thenBody());
                Region ne = rewriteRegion(g.elseBody());
                yield (nc == g.cond() && nt == g.thenBody() && ne == g.elseBody())
                        ? g : new IrOp.If(nc, nt, ne, g.countsQuota(), g.sourceLine());
            }
            case IrOp.Switch sw -> {
                Expr ns = rewriteExpr(sw.scrutinee());
                boolean ch = ns != sw.scrutinee();
                List<IrOp.SwitchCase> cases = new ArrayList<>(sw.cases().size());
                for (IrOp.SwitchCase sc : sw.cases()) {
                    Region nb = rewriteRegion(sc.body());
                    if (nb != sc.body()) ch = true;
                    cases.add(nb == sc.body() ? sc : new IrOp.SwitchCase(sc.key(), nb));
                }
                Region nd = rewriteRegion(sw.defaultBody());
                if (nd != sw.defaultBody()) ch = true;
                yield ch ? new IrOp.Switch(ns, cases, nd, sw.sourceLine()) : sw;
            }
            case IrOp.Loop l -> {
                Region nb = rewriteRegion(l.body());
                yield nb == l.body() ? l : new IrOp.Loop(nb, l.quotaWeight(), l.propagateReturn(), l.sourceLine());
            }
            case IrOp.LoopControl lc -> lc;
            case IrOp.Return r -> {
                Expr nv = r.value() != null ? rewriteExpr(r.value()) : null;
                Region nr = r.isRunWrapper() ? rewriteRegion(r.runBody()) : r.runBody();
                yield (nv == r.value() && nr == r.runBody())
                        ? r : new IrOp.Return(nv, r.isFail(), r.isRunWrapper(), nr, r.sourceLine());
            }
            case IrOp.ForEachEntity f -> {
                int newElem = rewriteForEachElemLocal(f.elemLocal());
                Region nb = shouldRewriteForEachBody(f) ? rewriteRegion(f.body()) : f.body();
                yield (newElem == f.elemLocal() && nb == f.body())
                        ? f : new IrOp.ForEachEntity(f.selector(), f.relation(), newElem, nb, f.sourceLine());
            }
            case IrOp.CaptureResult cr -> {
                StateLoc ns = rewriteStateLoc(cr.sink());
                Region nb = rewriteRegion(cr.body());
                yield (ns == cr.sink() && nb == cr.body())
                        ? cr : new IrOp.CaptureResult(cr.mode(), ns, cr.numericType(), cr.scale(), nb, cr.sourceLine());
            }
            case IrOp.WriteState ws -> {
                StateLoc nt = rewriteStateLoc(ws.target());
                Expr nv = rewriteExpr(ws.value());
                yield (nt == ws.target() && nv == ws.value())
                        ? ws : new IrOp.WriteState(nt, nv, ws.countsQuota(), ws.sourceLine(), ws.ensurePresentSrc());
            }
            case IrOp.Call c -> {
                Callee nt = rewriteCallee(c.target());
                List<Expr> na = rewriteExprList(c.args());
                yield (nt == c.target() && na == c.args())
                        ? c : new IrOp.Call(nt, na, c.callSiteId(), c.sourceLine());
            }
            case IrOp.Intrinsic intr -> {
                int newDst = rewriteIntrinsicDstLocal(intr.dstLocal());
                List<Expr> na = rewriteExprList(intr.args());
                yield (newDst == intr.dstLocal() && na == intr.args())
                        ? intr : new IrOp.Intrinsic(intr.desc(), na, newDst, intr.sourceLine());
            }
        };
    }

    public StateLoc rewriteStateLoc(StateLoc loc) {
        if (loc == null) return null;
        return switch (loc) {
            case StateLoc.Local l -> rewriteLocal(l);
            case StateLoc.EntityField ef -> {
                EntityRef nr = rewriteEntityRef(ef.entity());
                yield nr == ef.entity() ? ef : new StateLoc.EntityField(nr, ef.field());
            }
            case StateLoc.EntityTag et -> {
                EntityRef nr = rewriteEntityRef(et.entity());
                yield nr == et.entity() ? et : new StateLoc.EntityTag(nr, et.tag());
            }
            case StateLoc.EntityPath ep -> {
                EntityRef nr = rewriteEntityRef(ep.entity());
                yield nr == ep.entity() ? ep : new StateLoc.EntityPath(nr, ep.path());
            }
            case StateLoc.Ctx ignored -> loc;
            case StateLoc.Score ignored -> loc;
            case StateLoc.Storage ignored -> loc;
            case StateLoc.Block ignored -> loc;
            case StateLoc.BlockPath ignored -> loc;
            case StateLoc.Bossbar ignored -> loc;
        };
    }

    public EntityRef rewriteEntityRef(EntityRef ref) {
        if (ref == null) return null;
        return switch (ref) {
            case EntityRef.EntityLocal el -> rewriteEntityLocal(el);
            case EntityRef.Self ignored -> ref;
            case EntityRef.SingleSelector ignored -> ref;
            case EntityRef.MacroEntity ignored -> ref;
        };
    }

    public Callee rewriteCallee(Callee callee) {
        if (callee == null) return null;
        return switch (callee) {
            case Callee.Direct ignored -> callee;
            case Callee.Tag ignored -> callee;
            case Callee.TagMacro tm -> {
                if (tm.argEntityTarget() == null) yield tm;
                EntityRef nr = rewriteEntityRef(tm.argEntityTarget());
                yield nr == tm.argEntityTarget() ? tm
                        : new Callee.TagMacro(tm.tagId(), tm.boundArgNames(),
                                tm.argStorageNs(), tm.argStoragePath(),
                                nr, tm.argEntityPath(),
                                tm.argBlockPos(), tm.argBlockPath());
            }
            case Callee.ParamMacro pm -> {
                if (pm.argEntityTarget() == null) yield pm;
                EntityRef nr = rewriteEntityRef(pm.argEntityTarget());
                yield nr == pm.argEntityTarget() ? pm
                        : new Callee.ParamMacro(pm.target(), pm.boundArgNames(),
                                pm.argStorageNs(), pm.argStoragePath(),
                                nr, pm.argEntityPath());
            }
            case Callee.DynamicMacro dm -> {
                if (dm.argEntityTarget() == null) yield dm;
                EntityRef nr = rewriteEntityRef(dm.argEntityTarget());
                yield nr == dm.argEntityTarget() ? dm
                        : new Callee.DynamicMacro(dm.target(), dm.inlineArgNames(),
                                dm.argStorageNs(), dm.argStoragePath(),
                                nr, dm.argEntityPath());
            }
            case Callee.DynamicTarget dt -> {
                if (dt.argEntityTarget() == null) yield dt;
                EntityRef nr = rewriteEntityRef(dt.argEntityTarget());
                yield nr == dt.argEntityTarget() ? dt
                        : new Callee.DynamicTarget(dt.targetTemplate(), dt.boundArgNames(),
                                dt.argStorageNs(), dt.argStoragePath(),
                                nr, dt.argEntityPath(),
                                dt.argBlockPos(), dt.argBlockPath(),
                                dt.rawFallbackTemplate());
            }
        };
    }

    public NbtValueExpr rewriteNbtExpr(NbtValueExpr nbt) {
        if (nbt == null) return null;
        return switch (nbt) {
            case NbtValueExpr.Literal ignored -> nbt;
            case NbtValueExpr.FromStorage ignored -> nbt;
            case NbtValueExpr.FromBlock ignored -> nbt;
            case NbtValueExpr.MacroParam ignored -> nbt;
            case NbtValueExpr.None ignored -> nbt;
            case NbtValueExpr.FromEntity fe -> {
                EntityRef nr = rewriteEntityRef(fe.target());
                yield nr == fe.target() ? fe : new NbtValueExpr.FromEntity(nr, fe.path());
            }
            case NbtValueExpr.StringSlice ss -> {
                NbtValueExpr src = rewriteNbtExpr(ss.source());
                Expr st = rewriteExpr(ss.start());
                Expr en = rewriteExpr(ss.end());
                yield (src == ss.source() && st == ss.start() && en == ss.end())
                        ? ss : new NbtValueExpr.StringSlice(src, st, en);
            }
            case NbtValueExpr.MacroTemplateCompound c -> {
                boolean ch = false;
                Map<String, NbtValueExpr> next = new LinkedHashMap<>(c.entries().size());
                for (var e : c.entries().entrySet()) {
                    NbtValueExpr mv = rewriteNbtExpr(e.getValue());
                    if (mv != e.getValue()) ch = true;
                    next.put(e.getKey(), mv);
                }
                yield ch ? new NbtValueExpr.MacroTemplateCompound(next) : c;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                boolean ch = false;
                List<NbtValueExpr> next = new ArrayList<>(l.elements().size());
                for (NbtValueExpr elem : l.elements()) {
                    NbtValueExpr mv = rewriteNbtExpr(elem);
                    if (mv != elem) ch = true;
                    next.add(mv);
                }
                yield ch ? new NbtValueExpr.MacroTemplateList(next) : l;
            }
        };
    }

    public Expr rewriteExpr(Expr expr) {
        if (expr == null) return null;
        return switch (expr) {
            case Expr.MacroArg ma -> rewriteMacroArg(ma);
            case Expr.Load ld -> rewriteLoad(ld);
            case Expr.HasState hs -> rewriteHasState(hs);
            case Expr.NbtTemplate nt -> {
                NbtValueExpr nn = rewriteNbtExpr(nt.template());
                yield nn == nt.template() ? nt : new Expr.NbtTemplate(nn);
            }
            case Expr.Const c -> {
                Object v = c.value();
                if (v instanceof EntityRef ref) {
                    EntityRef nr = rewriteEntityRef(ref);
                    yield nr == ref ? c : new Expr.Const(nr, c.type());
                }
                if (v instanceof NbtValueExpr nbt) {
                    NbtValueExpr nn = rewriteNbtExpr(nbt);
                    yield nn == nbt ? c : new Expr.Const(nn, c.type());
                }
                if (v instanceof Expr embedded) {
                    Expr ne = rewriteExpr(embedded);
                    yield ne == embedded ? c : new Expr.Const(ne, c.type());
                }
                if (v instanceof Callee callee) {
                    Callee nc = rewriteCallee(callee);
                    yield nc == callee ? c : new Expr.Const(nc, c.type());
                }
                yield c;
            }
            case Expr.Unary ignored -> expr.mapChildren(this::rewriteExpr);
            case Expr.Binary ignored -> expr.mapChildren(this::rewriteExpr);
            case Expr.InRange ignored -> expr.mapChildren(this::rewriteExpr);
            case Expr.LocalDir ignored -> expr.mapChildren(this::rewriteExpr);
            case Expr.Vec3 ignored -> expr.mapChildren(this::rewriteExpr);
            case Expr.Query ignored -> expr.mapChildren(this::rewriteExpr);
        };
    }

    private List<Expr> rewriteExprList(List<Expr> args) {
        if (args.isEmpty()) return args;
        List<Expr> out = null;
        for (int i = 0; i < args.size(); i++) {
            Expr a = args.get(i);
            Expr ma = rewriteExpr(a);
            if (ma != a && out == null) {
                out = new ArrayList<>(args.size());
                for (int j = 0; j < i; j++) out.add(args.get(j));
            }
            if (out != null) {
                out.add(ma);
            }
        }
        return out == null ? args : out;
    }
}
