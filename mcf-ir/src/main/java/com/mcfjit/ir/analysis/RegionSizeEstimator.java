package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

/**
 * Lightweight O(AST) estimated JVM bytecode size for Layer-1 IR, calibrated to
 * {@code McfBytecodeCompiler}'s lowered emission so Layer-2 CFG inlining stays strictly inside a
 * single C2-friendly method without accidentally triggering multi-region CFG outlining.
 */
public final class RegionSizeEstimator {

    private static final int CALL_SITE_OVERHEAD_BYTES = 70;

    private RegionSizeEstimator() {}

    public static int estimateRegionBytes(Region region) {
        if (region == null || region.isEmpty()) return 0;
        int sum = 0;
        for (IrOp op : region.ops()) {
            sum += estimateOpBytes(op);
        }
        return sum;
    }

    private static int estimateOpBytes(IrOp op) {
        return switch (op) {
            case IrOp.WriteState ws -> {
                int base;
                if (ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx) {
                    base = 18;
                } else if (ws.target() instanceof StateLoc.Score sc) {
                    base = (sc.slot().holder() instanceof ScoreHolder.Named n && !n.isWildcard()) ? 24 : 52;
                } else {
                    base = 64;
                }
                yield base + estimateExprBytes(ws.value());
            }
            case IrOp.Intrinsic intr -> {
                int s = 84;
                for (Expr a : intr.args()) s += estimateExprBytes(a);
                yield s;
            }
            case IrOp.Call c -> {
                int s = CALL_SITE_OVERHEAD_BYTES + c.args().size() * 24;
                for (Expr a : c.args()) s += estimateExprBytes(a);
                yield s;
            }
            case IrOp.If g -> {
                int s = (g.countsQuota() ? 64 : 40) + estimateExprBytes(g.cond());
                s += estimateRegionBytes(g.thenBody());
                s += estimateRegionBytes(g.elseBody());
                yield s;
            }
            case IrOp.Switch sw -> {
                int s = 48 + sw.cases().size() * 16 + estimateExprBytes(sw.scrutinee());
                for (IrOp.SwitchCase sc : sw.cases()) s += estimateRegionBytes(sc.body());
                s += estimateRegionBytes(sw.defaultBody());
                yield s;
            }
            case IrOp.ForEachEntity f -> 160 + estimateRegionBytes(f.body());
            case IrOp.Loop l -> 72 + estimateRegionBytes(l.body());
            case IrOp.CaptureResult cr -> 90 + estimateRegionBytes(cr.body());
            case IrOp.Return r -> 44 + estimateExprBytes(r.value()) + (r.isRunWrapper() ? estimateRegionBytes(r.runBody()) : 0);
            case IrOp.LoopControl ignored -> 28;
        };
    }

    private static int estimateExprBytes(Expr expr) {
        if (expr == null) return 0;
        return switch (expr) {
            case Expr.Const ignored -> 4;
            case Expr.MacroArg ignored -> 12;
            case Expr.Load ld -> {
                if (ld.loc() instanceof StateLoc.Local || ld.loc() instanceof StateLoc.Ctx) yield 8;
                if (ld.loc() instanceof StateLoc.Score sc) {
                    yield (sc.slot().holder() instanceof ScoreHolder.Named n && !n.isWildcard()) ? 10 : 38;
                }
                yield 48;
            }
            case Expr.HasState hs -> {
                if (hs.loc() instanceof StateLoc.Score sc
                        && sc.slot().holder() instanceof ScoreHolder.Named n && !n.isWildcard()) {
                    yield 18;
                }
                yield 44;
            }
            case Expr.Unary u -> 8 + estimateExprBytes(u.operand());
            case Expr.Binary b -> 10 + estimateExprBytes(b.lhs()) + estimateExprBytes(b.rhs());
            case Expr.InRange ir -> 22 + estimateExprBytes(ir.value());
            case Expr.LocalDir ld -> 64 + estimateExprBytes(ld.yaw()) + estimateExprBytes(ld.pitch())
                    + estimateExprBytes(ld.lx()) + estimateExprBytes(ld.ly()) + estimateExprBytes(ld.lz());
            case Expr.Vec3 v -> 18 + estimateExprBytes(v.x()) + estimateExprBytes(v.y()) + estimateExprBytes(v.z());
            case Expr.NbtTemplate ignored -> 52;
            case Expr.Query q -> {
                int s = 56;
                for (Expr a : q.args()) s += estimateExprBytes(a);
                yield s;
            }
        };
    }
}
