package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.ExprFolder;
import com.mcfjit.ir.analysis.RegionFlowUtils;
import com.mcfjit.ir.analysis.ScoreEffect;
import com.mcfjit.ir.lower.PromotedSlotAnalyzer;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Unified Mem2Reg, Algebraic/Constant Folding, Load/Store Forwarding, and Dead Store Elimination
 * across ALL addressable {@link StateLoc} domains:
 * <ul>
 *   <li>{@link StateLoc.Ctx}: folds algebraic identities ({@code x + 0.0 -> x} eliminates {@code positioned ~0 ~0 ~0}!),
 *       composes consecutive relative offsets ({@code (x + c1) + c2 -> x + (c1+c2)}), eliminates redundant
 *       save/restore pairs, and prunes dead 5D context writes via fine-grained {@link ContextLivenessAnalysis}!</li>
 *   <li>{@link StateLoc.Local}: propagates copies/constants and eliminates dead temporaries.</li>
 *   <li>{@link StateLoc.Score} ({@code DUMMY} only): folds arithmetic constants, eliminates overwritten
 *       dead stores (outside {@link IrOp.CaptureResult}), and identifies barrier-free promotable slots for
 *       JVM local {@code int} register promotion (strictly excluding {@code CRITERION} objectives!).</li>
 *   <li>{@link StateLoc.EntityField}: eliminates overwritten field writes prior to {@code ENTITY_SYNC}.</li>
 * </ul>
 */
public final class Mem2RegAndDsePass implements IrPass {

    private final boolean strictQuota;

    public Mem2RegAndDsePass() {
        this(false);
    }

    public Mem2RegAndDsePass(boolean strictQuota) {
        this.strictQuota = strictQuota;
    }

    public boolean isStrictQuota() {
        return strictQuota;
    }

    @Override
    public String name() {
        return "Mem2RegAndDse";
    }

    @Override
    public IrPack run(IrPack pack) {
        return run(pack, null);
    }

    @Override
    public IrPack run(IrPack pack, AnalysisManager analyses) {
        return runOnFunction(pack, null, analyses);
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        IrPack current = pack;
        // Two clean iterations: pass 1 folds algebra + kills dead writes; pass 2 kills newly redundant restores & dead save locals!
        for (int iter = 0; iter < 2; iter++) {
            EffectAnalyzer effects = analyses != null ? analyses.effects(current) : new EffectAnalyzer(current);
            ContextLivenessAnalysis liveness = analyses != null ? analyses.contextLiveness(current) : new ContextLivenessAnalysis(current, effects);
            if (targetId != null) {
                IrFunction fn = current.function(targetId);
                if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO) break;
                boolean[] changed = new boolean[1];
                Region pruned = pruneUnreachableRegion(fn.body(), changed);
                Region fwd = forwardOptimizeRegion(pruned, current, effects, false, changed);
                Set<Integer> liveOutLocals = new HashSet<>();
                Region dse = backwardDseRegion(fwd, 0, liveOutLocals, 0, 0, Set.of(), Set.of(), current, effects, liveness, false, strictQuota, changed);
                if (!changed[0]) break;
                Map<ResourceId, IrFunction> out = new LinkedHashMap<>(current.functions());
                out.put(targetId, fn.withBody(dse));
                current = current.withFunctions(out);
                continue;
            }
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
            boolean anyChanged = false;
            for (var e : current.functions().entrySet()) {
                IrFunction fn = e.getValue();
                if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
                    out.put(e.getKey(), fn);
                    continue;
                }
                boolean[] changed = new boolean[1];
                Region pruned = pruneUnreachableRegion(fn.body(), changed);
                Region fwd = forwardOptimizeRegion(pruned, current, effects, false, changed);
                Set<Integer> liveOutLocals = new HashSet<>();
                Region dse = backwardDseRegion(fwd, 0, liveOutLocals, 0, 0, Set.of(), Set.of(), current, effects, liveness, false, strictQuota, changed);
                if (changed[0]) anyChanged = true;
                out.put(e.getKey(), fn.withBody(dse));
            }
            if (!anyChanged) break;
            current = current.withFunctions(out);
        }
        return current;
    }

    // ---- Delegated Utilities (canonical homes: RegionFlowUtils, PromotedSlotAnalyzer, ExprFolder) ----

    public static boolean regionAlwaysTerminates(Region region) {
        return RegionFlowUtils.regionAlwaysTerminates(region);
    }

    public static boolean alwaysTerminates(IrOp op) {
        return RegionFlowUtils.alwaysTerminates(op);
    }

    public static Region pruneUnreachableRegion(Region region, boolean[] changed) {
        return RegionFlowUtils.pruneUnreachableRegion(region, changed);
    }

    public static List<ScoreSlot> analyzePromotableSlots(IrFunction fn, IrPack pack) {
        return PromotedSlotAnalyzer.analyzePromotableSlots(fn, pack);
    }

    // ---- Phase A: Forward Value Numbering & Algebraic/Constant Folding ----

    private static Region forwardOptimizeRegion(Region region, IrPack pack, EffectAnalyzer effects, boolean insideCapture, boolean[] changed) {
        // Maps StateLoc -> known equivalent simple expression (Const, Local load, affine Local+Const, or EntityField(SELF))
        Map<StateLoc, Expr> known = new HashMap<>();
        Set<ScoreSlot> ensuredPresent = new HashSet<>();
        // Maps StateLoc.Ctx -> StateLoc.Local that currently holds a snapshot of the exact current value of that Ctx slot!
        Map<StateLoc, Integer> savedAliasLocal = new HashMap<>();
        List<IrOp> out = new ArrayList<>(region.ops().size());

        List<IrOp> ops = region.ops();
        for (int idx = 0; idx < ops.size(); idx++) {
            IrOp op = ops.get(idx);
            if (op instanceof IrOp.WriteState ws) {
                Expr val = foldExpr(substituteKnown(ws.value(), known, pack));
                if (val != ws.value()) changed[0] = true;
                StateLoc dst = ws.target();

                // Eliminate redundant self-write on Ctx or Local (`Ctx.X = Load(Ctx.X)` or `Ctx.X = Load(savedAlias)`)!
                if (dst instanceof StateLoc.Ctx || dst instanceof StateLoc.Local) {
                    if (val instanceof Expr.Load ld && ld.loc().equals(dst)) {
                        changed[0] = true;
                        continue;
                    }
                    if (dst instanceof StateLoc.Ctx && val instanceof Expr.Load ld
                            && ld.loc() instanceof StateLoc.Local l
                            && Integer.valueOf(l.id()).equals(savedAliasLocal.get(dst))) {
                        changed[0] = true;
                        continue;
                    }
                    Expr prevKnown = known.get(dst);
                    if (prevKnown != null && prevKnown.equals(val)) {
                        changed[0] = true;
                        continue;
                    }
                }

                // Update value maps
                if (dst instanceof StateLoc.Local l) {
                    invalidateLocal(known, savedAliasLocal, l.id());
                    // Track `saveLocal = Load(Ctx.X)` so a matching unmodified restore is eliminated!
                    if (ws.value() instanceof Expr.Load origLd && origLd.loc() instanceof StateLoc.Ctx c
                            && !known.containsKey(c) && !savedAliasLocal.containsKey(c)) {
                        savedAliasLocal.put(c, l.id());
                    }
                    if (isForwardable(val) && !exprMentionsLoc(val, dst)) {
                        known.put(dst, val);
                    }
                    out.add(val == ws.value() ? ws : new IrOp.WriteState(dst, val, ws.countsQuota(), ws.sourceLine()));
                } else if (dst instanceof StateLoc.Ctx) {
                    savedAliasLocal.remove(dst);
                    invalidateDependentsOf(known, dst);
                    // Writing CTX_EXECUTOR invalidates cached EntityField(SELF, ...) expressions
                    if (dst.equals(StateLoc.CTX_EXECUTOR)) {
                        known.entrySet().removeIf(e -> usesSelfEntity(e.getValue()));
                    }
                    if (isForwardable(val) && !exprMentionsLoc(val, dst)) {
                        known.put(dst, val);
                    }
                    out.add(val == ws.value() ? ws : new IrOp.WriteState(dst, val, ws.countsQuota(), ws.sourceLine()));
                } else if (dst instanceof StateLoc.Score sc) {
                    boolean dummyNamed = sc.slot().isPromotableNamedDummy(pack);
                    ScoreSlot ensureSrc = ws.ensurePresentSrc();
                    if (ensureSrc != null) {
                        if (known.containsKey(new StateLoc.Score(ensureSrc)) || ensuredPresent.contains(ensureSrc)) {
                            ensureSrc = null;
                            changed[0] = true;
                        } else if (dummyNamed && ensureSrc.isPromotableNamedDummy(pack)) {
                            // Only record ensureSrc as guaranteed present when dst is a known promotable
                            // named dummy slot (non-empty holder + writable objective). If dst is @s or
                            // non-dummy, dst may fail at runtime and leave ensureSrc unmaterialized!
                            ensuredPresent.add(ensureSrc);
                        }
                    }
                    // Invalidate exact slot AND any player-nameable Named slot that may alias `@s`/selector/macro!
                    invalidateAliasedScores(known, sc.slot(), pack);
                    if (dummyNamed) {
                        ensuredPresent.add(sc.slot());
                        if (val instanceof Expr.Const) {
                            known.put(dst, val);
                        }
                    }
                    out.add((val == ws.value() && ensureSrc == ws.ensurePresentSrc())
                            ? ws
                            : new IrOp.WriteState(dst, val, ws.countsQuota(), ws.sourceLine(), ensureSrc));
                } else {
                    // EntityField / EntityTag / Storage / Block
                    EffectSummary eff = effects.analyzeOp(ws);
                    invalidateConflicting(known, savedAliasLocal, eff, pack);
                    out.add(val == ws.value() ? ws : new IrOp.WriteState(dst, val, ws.countsQuota(), ws.sourceLine()));
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                List<Expr> foldedArgs = intr.args().stream()
                        .map(a -> foldExpr(substituteKnown(a, known, pack)))
                        .toList();

                // Constant-fold SCORE_DIV / SCORE_MOD on promotable dummy slots when both operands are known constants!
                if ((intr.desc().equals(OpRegistry.SCORE_DIV) || intr.desc().equals(OpRegistry.SCORE_MOD))
                        && foldedArgs.size() == 2
                        && foldedArgs.get(0) instanceof Expr.Const cSlot
                        && cSlot.value() instanceof ScoreSlot slot
                        && slot.isPromotableNamedDummy(pack)
                        && foldedArgs.get(1) instanceof Expr.Const cRhs && cRhs.asInt() != 0) {
                    StateLoc.Score loc = new StateLoc.Score(slot);
                    Expr lhsKnown = known.get(loc);
                    if (lhsKnown instanceof Expr.Const cLhs) {
                        int res = intr.desc().equals(OpRegistry.SCORE_DIV)
                                ? Math.floorDiv(cLhs.asInt(), cRhs.asInt())
                                : Math.floorMod(cLhs.asInt(), cRhs.asInt());
                        Expr foldedVal = Expr.Const.ofInt(res);
                        known.put(loc, foldedVal);
                        ensuredPresent.add(slot);
                        changed[0] = true;
                        out.add(new IrOp.WriteState(loc, foldedVal, true, intr.sourceLine()));
                        continue;
                    }
                }

                IrOp.Intrinsic rebuilt = new IrOp.Intrinsic(intr.desc(), foldedArgs, intr.dstLocal(), intr.sourceLine());
                if (intr.dstLocal() >= 0) {
                    invalidateLocal(known, savedAliasLocal, intr.dstLocal());
                }
                // Fast O(1) invalidation for direct SCORE_DIV/SCORE_MOD/SCORE_RESET/SCORE_GET/SCORE_SWAP!
                String dname = intr.desc().name();
                if ((dname.equals("score.div") || dname.equals("score.mod") || dname.equals("score.reset"))
                        && !foldedArgs.isEmpty() && foldedArgs.get(0) instanceof Expr.Const cs && cs.value() instanceof ScoreSlot ss) {
                    invalidateAliasedScores(known, ss, pack);
                    if (dname.equals("score.reset")) {
                        invalidateAliasedEnsured(ensuredPresent, ss, pack);
                    } else if (ss.isPromotableNamedDummy(pack)) {
                        boolean rhsSafe = !(foldedArgs.size() >= 2
                                && foldedArgs.get(1) instanceof Expr.Load ld
                                && ld.loc() instanceof StateLoc.Score rhsSc)
                                || rhsSc.slot().isPromotableNamedDummy(pack);
                        if (rhsSafe) {
                            ensuredPresent.add(ss);
                        }
                    }
                } else if (dname.equals("score.swap") && foldedArgs.size() >= 2
                        && foldedArgs.get(0) instanceof Expr.Const c0 && c0.value() instanceof ScoreSlot s0
                        && foldedArgs.get(1) instanceof Expr.Const c1 && c1.value() instanceof ScoreSlot s1) {
                    invalidateAliasedScores(known, s0, pack);
                    invalidateAliasedScores(known, s1, pack);
                    if (s0.isPromotableNamedDummy(pack) && s1.isPromotableNamedDummy(pack)) {
                        ensuredPresent.add(s0);
                        ensuredPresent.add(s1);
                    }
                } else if (!dname.equals("score.get") && !dname.equals("score.enable")
                        && !dname.equals("score.ensure_present")
                        && !dname.equals("entity.sync") && !dname.equals("entity.local_sync")) {
                    EffectSummary eff = effects.analyzeOp(rebuilt);
                    invalidateConflicting(known, savedAliasLocal, eff, pack);
                    if (eff.opaqueWorldBarrier() || eff.scores().writesAnyScore()) {
                        ensuredPresent.clear();
                    }
                }
                out.add(rebuilt);
            } else if (op instanceof IrOp.Call call) {
                List<Expr> foldedArgs = call.args().stream()
                        .map(a -> foldExpr(substituteKnown(a, known, pack)))
                        .toList();
                IrOp.Call rebuilt = new IrOp.Call(call.target(), foldedArgs, call.callSiteId(), call.sourceLine());
                known.entrySet().removeIf(e -> !(e.getKey() instanceof StateLoc.Ctx || e.getKey() instanceof StateLoc.Local)
                        || usesNonCtxLocal(e.getValue()));
                ensuredPresent.clear();
                out.add(rebuilt);
            } else if (op instanceof IrOp.If g) {
                Expr cond = foldExpr(substituteKnown(g.cond(), known, pack));
                boolean wasNonTerminal = !g.thenBody().isEmpty() || !g.elseBody().isEmpty();
                Region thenR = forwardOptimizeRegion(g.thenBody(), pack, effects, insideCapture, changed);
                Region elseR = forwardOptimizeRegion(g.elseBody(), pack, effects, insideCapture, changed);
                if (insideCapture && wasNonTerminal && thenR.isEmpty() && elseR.isEmpty()) {
                    // Never collapse a non-terminal IrOp.If into a terminal execute-if guard (EMPTY/EMPTY)
                    // inside CaptureResult / Return.runBody!
                    thenR = g.thenBody();
                    elseR = g.elseBody();
                }
                EffectSummary eff = effects.analyzeRegion(thenR).merge(effects.analyzeRegion(elseR));
                invalidateConflicting(known, savedAliasLocal, eff, pack);
                if (eff.opaqueWorldBarrier() || eff.scores().writesAnyScore()) {
                    ensuredPresent.clear();
                }
                Set<Integer> writtenLocals = new HashSet<>();
                collectRegionWrittenLocals(thenR, writtenLocals);
                collectRegionWrittenLocals(elseR, writtenLocals);
                invalidateLocals(known, savedAliasLocal, writtenLocals);
                out.add(new IrOp.If(cond, thenR, elseR, g.countsQuota(), g.sourceLine()));
            } else if (op instanceof IrOp.Switch sw) {
                Expr scrut = foldExpr(substituteKnown(sw.scrutinee(), known, pack));
                List<IrOp.SwitchCase> cases = sw.cases().stream()
                        .map(c -> new IrOp.SwitchCase(c.key(), forwardOptimizeRegion(c.body(), pack, effects, insideCapture, changed)))
                        .toList();
                Region defR = forwardOptimizeRegion(sw.defaultBody(), pack, effects, insideCapture, changed);
                known.clear();
                savedAliasLocal.clear();
                ensuredPresent.clear();
                out.add(new IrOp.Switch(scrut, cases, defR, sw.sourceLine()));
            } else if (op instanceof IrOp.Loop l) {
                known.clear();
                savedAliasLocal.clear();
                ensuredPresent.clear();
                out.add(new IrOp.Loop(forwardOptimizeRegion(l.body(), pack, effects, false, changed),
                        l.quotaWeight(), l.propagateReturn(), l.sourceLine()));
            } else if (op instanceof IrOp.ForEachEntity f) {
                Region body = forwardOptimizeRegion(f.body(), pack, effects, insideCapture, changed);
                known.entrySet().removeIf(e -> !(e.getKey() instanceof StateLoc.Ctx || e.getKey() instanceof StateLoc.Local)
                        || usesNonCtxLocal(e.getValue()));
                ensuredPresent.clear();
                Set<Integer> writtenLocals = new HashSet<>();
                writtenLocals.add(f.elemLocal());
                collectRegionWrittenLocals(body, writtenLocals);
                invalidateLocals(known, savedAliasLocal, writtenLocals);
                out.add(new IrOp.ForEachEntity(f.selector(), f.relation(), f.elemLocal(), body, f.sourceLine()));
            } else if (op instanceof IrOp.CaptureResult cr) {
                Region body = forwardOptimizeRegion(cr.body(), pack, effects, true, changed);
                known.clear();
                savedAliasLocal.clear();
                ensuredPresent.clear();
                out.add(new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), body, cr.sourceLine()));
            } else if (op instanceof IrOp.Return r) {
                Expr val = r.value() != null ? foldExpr(substituteKnown(r.value(), known, pack)) : null;
                Region runR = r.isRunWrapper() ? forwardOptimizeRegion(r.runBody(), pack, effects, true, changed) : Region.EMPTY;
                known.clear();
                savedAliasLocal.clear();
                out.add(new IrOp.Return(val, r.isFail(), r.isRunWrapper(), runR, r.sourceLine()));
                if (idx + 1 < ops.size()) changed[0] = true;
                return new Region(out);
            } else if (op instanceof IrOp.LoopControl lc) {
                known.clear();
                savedAliasLocal.clear();
                out.add(lc);
                if (idx + 1 < ops.size()) changed[0] = true;
                return new Region(out);
            }
        }
        return new Region(out);
    }

    private static boolean isForwardable(Expr e) {
        if (e instanceof Expr.Const) return true;
        if (e instanceof Expr.Load ld) {
            return ld.loc() instanceof StateLoc.Local
                    || ld.loc() instanceof StateLoc.Ctx
                    || (ld.loc() instanceof StateLoc.EntityField ef && ef.entity() instanceof EntityRef.Self);
        }
        // Simple affine expression `Load(Ctx/Local) + Const` enables automatic `positioned ~1 ~ ~` + `positioned ~2 ~ ~` composition!
        if (e instanceof Expr.Binary b && (b.op() == Expr.BinaryOp.ADD || b.op() == Expr.BinaryOp.SUB)) {
            return b.lhs() instanceof Expr.Load ld
                    && (ld.loc() instanceof StateLoc.Local || ld.loc() instanceof StateLoc.Ctx)
                    && b.rhs() instanceof Expr.Const;
        }
        return false;
    }

    private static boolean usesSelfEntity(Expr e) {
        if (e instanceof Expr.Load ld && ld.loc() instanceof StateLoc.EntityField ef && ef.entity() instanceof EntityRef.Self) {
            return true;
        }
        return false;
    }

    private static boolean usesNonCtxLocal(Expr e) {
        if (e instanceof Expr.Const) return false;
        if (e instanceof Expr.Load ld) return !(ld.loc() instanceof StateLoc.Ctx || ld.loc() instanceof StateLoc.Local);
        if (e instanceof Expr.Binary b) return usesNonCtxLocal(b.lhs()) || usesNonCtxLocal(b.rhs());
        if (e instanceof Expr.Unary u) return usesNonCtxLocal(u.operand());
        return true;
    }

    private static void invalidateAliasedScores(Map<StateLoc, Expr> known, ScoreSlot writtenSlot, IrPack pack) {
        known.remove(new StateLoc.Score(writtenSlot));
        if (writtenSlot.hasDynamicObjective()) {
            known.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Score);
            return;
        }
        if (!writtenSlot.isPromotableNamedDummy(pack)) {
            ScoreEffect.DummyKey writtenKey = ScoreEffect.DummyKey.fromSlot(writtenSlot);
            known.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Score ks
                    && (ks.slot().hasDynamicObjective() || ScoreEffect.DummyKey.fromSlot(ks.slot()).aliases(writtenKey)));
        }
    }

    private static void invalidateAliasedEnsured(Set<ScoreSlot> ensuredPresent, ScoreSlot resetSlot, IrPack pack) {
        ensuredPresent.remove(resetSlot);
        if (resetSlot.hasDynamicObjective()) {
            ensuredPresent.clear();
            return;
        }
        if (!resetSlot.isPromotableNamedDummy(pack)) {
            ScoreEffect.DummyKey resetKey = ScoreEffect.DummyKey.fromSlot(resetSlot);
            ensuredPresent.removeIf(es -> es.hasDynamicObjective()
                    || ScoreEffect.DummyKey.fromSlot(es).aliases(resetKey));
        } else {
            ensuredPresent.removeIf(es -> !es.hasDynamicObjective()
                    && es.objective().equals(resetSlot.objective())
                    && es.holder().equals(resetSlot.holder()));
        }
    }

    private static void invalidateDependentsOf(Map<StateLoc, Expr> known, StateLoc mutated) {
        known.remove(mutated);
        known.entrySet().removeIf(e -> exprMentionsLoc(e.getValue(), mutated));
    }

    private static boolean exprMentionsLoc(Expr e, StateLoc loc) {
        if (e instanceof Expr.Load ld) return ld.loc().equals(loc);
        if (e instanceof Expr.HasState hs) return hs.loc().equals(loc);
        if (e instanceof Expr.Unary u) return exprMentionsLoc(u.operand(), loc);
        if (e instanceof Expr.Binary b) return exprMentionsLoc(b.lhs(), loc) || exprMentionsLoc(b.rhs(), loc);
        if (e instanceof Expr.InRange ir) return exprMentionsLoc(ir.value(), loc);
        if (e instanceof Expr.LocalDir ld) {
            return exprMentionsLoc(ld.yaw(), loc) || exprMentionsLoc(ld.pitch(), loc)
                    || exprMentionsLoc(ld.lx(), loc) || exprMentionsLoc(ld.ly(), loc) || exprMentionsLoc(ld.lz(), loc);
        }
        if (e instanceof Expr.Vec3 v) return exprMentionsLoc(v.x(), loc) || exprMentionsLoc(v.y(), loc) || exprMentionsLoc(v.z(), loc);
        if (e instanceof Expr.Query q) return q.args().stream().anyMatch(a -> exprMentionsLoc(a, loc));
        return false;
    }

    private static void invalidateLocal(
            Map<StateLoc, Expr> known,
            Map<StateLoc, Integer> savedAliasLocal,
            int localId
    ) {
        savedAliasLocal.values().removeIf(id -> id == localId);
        known.entrySet().removeIf(e -> locMentionsLocalId(e.getKey(), localId)
                || exprMentionsLocalId(e.getValue(), localId));
    }

    private static void invalidateLocals(
            Map<StateLoc, Expr> known,
            Map<StateLoc, Integer> savedAliasLocal,
            Set<Integer> localIds
    ) {
        if (localIds.isEmpty()) return;
        savedAliasLocal.values().removeIf(localIds::contains);
        known.entrySet().removeIf(e -> locMentionsAnyLocalId(e.getKey(), localIds)
                || exprMentionsAnyLocalId(e.getValue(), localIds));
    }

    private static void collectRegionWrittenLocals(Region r, Set<Integer> out) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                out.add(l.id());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                out.add(intr.dstLocal());
            } else if (op instanceof IrOp.ForEachEntity f) {
                out.add(f.elemLocal());
            }
            for (Region child : op.childRegions()) {
                collectRegionWrittenLocals(child, out);
            }
        }
    }

    private static boolean locMentionsLocalId(StateLoc loc, int localId) {
        if (loc instanceof StateLoc.Local l) return l.id() == localId;
        if (loc instanceof StateLoc.EntityField ef) {
            return ef.entity() instanceof EntityRef.EntityLocal el && el.localIndex() == localId;
        }
        if (loc instanceof StateLoc.EntityTag et) {
            return et.entity() instanceof EntityRef.EntityLocal el && el.localIndex() == localId;
        }
        if (loc instanceof StateLoc.EntityPath ep) {
            return ep.entity() instanceof EntityRef.EntityLocal el && el.localIndex() == localId;
        }
        return false;
    }

    private static boolean locMentionsAnyLocalId(StateLoc loc, Set<Integer> localIds) {
        if (loc instanceof StateLoc.Local l) return localIds.contains(l.id());
        if (loc instanceof StateLoc.EntityField ef) {
            return ef.entity() instanceof EntityRef.EntityLocal el && localIds.contains(el.localIndex());
        }
        if (loc instanceof StateLoc.EntityTag et) {
            return et.entity() instanceof EntityRef.EntityLocal el && localIds.contains(el.localIndex());
        }
        if (loc instanceof StateLoc.EntityPath ep) {
            return ep.entity() instanceof EntityRef.EntityLocal el && localIds.contains(el.localIndex());
        }
        return false;
    }

    private static boolean exprMentionsLocalId(Expr e, int localId) {
        if (e == null) return false;
        if (e instanceof Expr.Load ld) return locMentionsLocalId(ld.loc(), localId);
        if (e instanceof Expr.HasState hs) return locMentionsLocalId(hs.loc(), localId);
        if (e instanceof Expr.Unary u) return exprMentionsLocalId(u.operand(), localId);
        if (e instanceof Expr.Binary b) return exprMentionsLocalId(b.lhs(), localId) || exprMentionsLocalId(b.rhs(), localId);
        if (e instanceof Expr.InRange ir) return exprMentionsLocalId(ir.value(), localId);
        if (e instanceof Expr.LocalDir ld) {
            return exprMentionsLocalId(ld.yaw(), localId) || exprMentionsLocalId(ld.pitch(), localId)
                    || exprMentionsLocalId(ld.lx(), localId) || exprMentionsLocalId(ld.ly(), localId)
                    || exprMentionsLocalId(ld.lz(), localId);
        }
        if (e instanceof Expr.Vec3 v) {
            return exprMentionsLocalId(v.x(), localId) || exprMentionsLocalId(v.y(), localId)
                    || exprMentionsLocalId(v.z(), localId);
        }
        if (e instanceof Expr.Query q) {
            for (Expr a : q.args()) if (exprMentionsLocalId(a, localId)) return true;
            return false;
        }
        if (e instanceof Expr.Const c) {
            if (c.value() instanceof EntityRef.EntityLocal el) return el.localIndex() == localId;
            if (c.value() instanceof Expr embedded) return exprMentionsLocalId(embedded, localId);
        }
        return false;
    }

    private static boolean exprMentionsAnyLocalId(Expr e, Set<Integer> localIds) {
        if (e == null) return false;
        if (e instanceof Expr.Load ld) return locMentionsAnyLocalId(ld.loc(), localIds);
        if (e instanceof Expr.HasState hs) return locMentionsAnyLocalId(hs.loc(), localIds);
        if (e instanceof Expr.Unary u) return exprMentionsAnyLocalId(u.operand(), localIds);
        if (e instanceof Expr.Binary b) return exprMentionsAnyLocalId(b.lhs(), localIds) || exprMentionsAnyLocalId(b.rhs(), localIds);
        if (e instanceof Expr.InRange ir) return exprMentionsAnyLocalId(ir.value(), localIds);
        if (e instanceof Expr.LocalDir ld) {
            return exprMentionsAnyLocalId(ld.yaw(), localIds) || exprMentionsAnyLocalId(ld.pitch(), localIds)
                    || exprMentionsAnyLocalId(ld.lx(), localIds) || exprMentionsAnyLocalId(ld.ly(), localIds)
                    || exprMentionsAnyLocalId(ld.lz(), localIds);
        }
        if (e instanceof Expr.Vec3 v) {
            return exprMentionsAnyLocalId(v.x(), localIds) || exprMentionsAnyLocalId(v.y(), localIds)
                    || exprMentionsAnyLocalId(v.z(), localIds);
        }
        if (e instanceof Expr.Query q) {
            for (Expr a : q.args()) if (exprMentionsAnyLocalId(a, localIds)) return true;
            return false;
        }
        if (e instanceof Expr.Const c) {
            if (c.value() instanceof EntityRef.EntityLocal el) return localIds.contains(el.localIndex());
            if (c.value() instanceof Expr embedded) return exprMentionsAnyLocalId(embedded, localIds);
        }
        return false;
    }

    private static boolean exprMentionsCtxMask(Expr e, int fineCtxMask) {
        if (e == null || fineCtxMask == 0) return false;
        if (e instanceof Expr.Load ld) {
            return ld.loc() instanceof StateLoc.Ctx c
                    && (ContextLivenessAnalysis.slotBit(c.slot()) & fineCtxMask) != 0;
        }
        if (e instanceof Expr.HasState hs) {
            return hs.loc() instanceof StateLoc.Ctx c
                    && (ContextLivenessAnalysis.slotBit(c.slot()) & fineCtxMask) != 0;
        }
        if (e instanceof Expr.Unary u) return exprMentionsCtxMask(u.operand(), fineCtxMask);
        if (e instanceof Expr.Binary b) return exprMentionsCtxMask(b.lhs(), fineCtxMask) || exprMentionsCtxMask(b.rhs(), fineCtxMask);
        if (e instanceof Expr.InRange ir) return exprMentionsCtxMask(ir.value(), fineCtxMask);
        if (e instanceof Expr.LocalDir ld) {
            return exprMentionsCtxMask(ld.yaw(), fineCtxMask) || exprMentionsCtxMask(ld.pitch(), fineCtxMask)
                    || exprMentionsCtxMask(ld.lx(), fineCtxMask) || exprMentionsCtxMask(ld.ly(), fineCtxMask)
                    || exprMentionsCtxMask(ld.lz(), fineCtxMask);
        }
        if (e instanceof Expr.Vec3 v) {
            return exprMentionsCtxMask(v.x(), fineCtxMask) || exprMentionsCtxMask(v.y(), fineCtxMask)
                    || exprMentionsCtxMask(v.z(), fineCtxMask);
        }
        if (e instanceof Expr.Query q) {
            for (Expr a : q.args()) if (exprMentionsCtxMask(a, fineCtxMask)) return true;
            return false;
        }
        return false;
    }

    private static void invalidateConflicting(
            Map<StateLoc, Expr> known,
            Map<StateLoc, Integer> savedAliasLocal,
            EffectSummary eff,
            IrPack pack
    ) {
        int fineCtxWrite = ContextLivenessAnalysis.coarseToFineMask(eff.ctxWriteMask());
        if (fineCtxWrite != 0) {
            savedAliasLocal.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Ctx c
                    && (ContextLivenessAnalysis.slotBit(c.slot()) & fineCtxWrite) != 0);
        }
        if (eff.opaqueWorldBarrier()) {
            // Opaque barrier itself does NOT mutate JVM locals or 5D Ctx,
            // but `eff` may be a merged region effect (e.g. from `If`) that ALSO writes Ctx!
            known.entrySet().removeIf(e -> !(e.getKey() instanceof StateLoc.Ctx || e.getKey() instanceof StateLoc.Local)
                    || usesNonCtxLocal(e.getValue())
                    || (fineCtxWrite != 0 && ((e.getKey() instanceof StateLoc.Ctx c
                            && (ContextLivenessAnalysis.slotBit(c.slot()) & fineCtxWrite) != 0)
                            || exprMentionsCtxMask(e.getValue(), fineCtxWrite))));
            return;
        }
        known.entrySet().removeIf(e -> {
            EffectSummary keyEff = e.getKey().readEffect(pack);
            EffectSummary valEff = EffectAnalyzer.analyzeExprStatic(e.getValue(), pack);
            return eff.conflictsWith(keyEff) || eff.conflictsWith(valEff);
        });
    }

    private static Expr substituteKnown(Expr expr, Map<StateLoc, Expr> known, IrPack pack) {
        if (expr == null) return null;
        if (expr instanceof Expr.Load ld) {
            Expr rep = known.get(ld.loc());
            if (rep != null) {
                // Never replace a cheap JVM register read (Ctx/Local) with a heap/entity memory load!
                // (Keeping EntityField in `known` still enables redundant `at @s` write elimination.)
                if (usesNonCtxLocal(rep)) {
                    return ld;
                }
                // Only substitute Score loads if dummy and known constant
                if (ld.loc() instanceof StateLoc.Score sc) {
                    if (sc.slot().isPromotableNamedDummy(pack)
                            && rep instanceof Expr.Const) {
                        return rep;
                    }
                    return ld;
                }
                return rep;
            }
            return ld;
        }
        if (expr instanceof Expr.Query q && q.desc().equals(OpRegistry.ENTITY_LEVEL)
                && q.args().size() == 1
                && q.args().get(0) instanceof Expr.Load ld
                && ld.loc().equals(StateLoc.CTX_EXECUTOR)) {
            return expr;
        }
        return expr.mapChildren(child -> substituteKnown(child, known, pack));
    }

    public static Expr foldExpr(Expr expr) {
        return ExprFolder.foldExpr(expr);
    }

    public static Expr.Const combineAffineConsts(
            Expr.BinaryOp innerOp, Expr.Const c1, Expr.BinaryOp outerOp, Expr.Const c2, ValueType type
    ) {
        return ExprFolder.combineAffineConsts(innerOp, c1, outerOp, c2, type);
    }

    // ---- Phase B: Backward Liveness & Unified Dead Store Elimination (Ctx + Local + Dummy Score + EntityField) ----

    private static Region backwardDseRegion(
            Region region,
            int liveOutCtx,
            Set<Integer> liveLocalsInOut,
            int loopHeaderLiveCtx,
            int loopExitLiveCtx,
            Set<Integer> loopHeaderLiveLocals,
            Set<Integer> loopExitLiveLocals,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            boolean insideCapture,
            boolean strictQuota,
            boolean[] changed
    ) {
        int liveCtx = liveOutCtx;
        Set<ScoreSlot> overwrittenDummyScores = new HashSet<>();
        Map<StateLoc.EntityField, Integer> overwrittenEntityFieldIdx = new HashMap<>();

        List<IrOp> ops = region.ops();
        IrOp[] kept = new IrOp[ops.size()];

        for (int i = ops.size() - 1; i >= 0; i--) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws) {
                StateLoc dst = ws.target();
                EffectSummary valEff = effects.analyzeExpr(ws.value());
                boolean pureVal = valEff.isSideEffectFree() && !OpRegistry.containsImpureRng(ws.value());

                // 1. Dead Ctx write!
                if (dst instanceof StateLoc.Ctx c) {
                    int bit = ContextLivenessAnalysis.slotBit(c.slot());
                    if ((liveCtx & bit) == 0 && pureVal && (!strictQuota || !ws.countsQuota())) {
                        kept[i] = null;
                        changed[0] = true;
                        continue;
                    }
                    liveCtx = (liveCtx & ~bit) | liveness.fineExprCtxRead(ws.value());
                    collectExprUsedLocals(ws.value(), liveLocalsInOut);
                    if (strictQuota && ws.countsQuota()) {
                        overwrittenDummyScores.clear();
                    } else {
                        removeReadScores(ws.value(), valEff, effects, overwrittenDummyScores);
                    }
                    overwrittenEntityFieldIdx.clear();
                    kept[i] = ws;
                    continue;
                }

                // 2. Dead Local write!
                if (dst instanceof StateLoc.Local l) {
                    if (!liveLocalsInOut.contains(l.id()) && pureVal && (!strictQuota || !ws.countsQuota())) {
                        kept[i] = null;
                        changed[0] = true;
                        continue;
                    }
                    liveLocalsInOut.remove(l.id());
                    liveCtx |= liveness.fineExprCtxRead(ws.value());
                    collectExprUsedLocals(ws.value(), liveLocalsInOut);
                    overwrittenEntityFieldIdx.keySet().removeIf(ef ->
                            ef.entity() instanceof EntityRef.EntityLocal el && el.localIndex() == l.id());
                    if (strictQuota && ws.countsQuota()) {
                        overwrittenDummyScores.clear();
                        overwrittenEntityFieldIdx.clear();
                    } else {
                        removeReadScores(ws.value(), valEff, effects, overwrittenDummyScores);
                        if (valEff.opaqueWorldBarrier() || valEff.observableIo()
                                || valEff.entities().readFieldMask() != 0L || valEff.entities().readAllTags()) {
                            overwrittenEntityFieldIdx.clear();
                        }
                    }
                    kept[i] = ws;
                    continue;
                }

                // 3. Overwritten dead dummy Score write (outside CaptureResult)!
                if (dst instanceof StateLoc.Score sc) {
                    boolean dummyNamed = sc.slot().isPromotableNamedDummy(pack);
                    if (!insideCapture && dummyNamed && pureVal && ws.ensurePresentSrc() == null
                            && (!strictQuota || !ws.countsQuota())
                            && overwrittenDummyScores.contains(sc.slot())) {
                        kept[i] = null;
                        changed[0] = true;
                        continue;
                    }
                    if (strictQuota && ws.countsQuota()) {
                        overwrittenDummyScores.clear();
                        overwrittenEntityFieldIdx.clear();
                    } else {
                        if (!insideCapture && dummyNamed) {
                            overwrittenDummyScores.add(sc.slot());
                        }
                        EffectSummary dstEff = dst.writeEffect(pack);
                        removeReadScores(ws.value(), valEff, effects, overwrittenDummyScores);
                        removeReadScoresFromEffect(dstEff, overwrittenDummyScores);
                        if (valEff.opaqueWorldBarrier() || dstEff.opaqueWorldBarrier()
                                || valEff.observableIo() || dstEff.observableIo()
                                || valEff.entities().readFieldMask() != 0L || valEff.entities().readAllTags()
                                || dstEff.entities().readFieldMask() != 0L || dstEff.entities().readAllTags()) {
                            overwrittenEntityFieldIdx.clear();
                        }
                    }
                    liveCtx |= liveness.transferOpFine(ws, 0);
                    collectLocUsedLocals(dst, liveLocalsInOut);
                    collectExprUsedLocals(ws.value(), liveLocalsInOut);
                    kept[i] = ws;
                    continue;
                }

                // 4. Overwritten dead EntityField write before sync (outside CaptureResult)!
                if (dst instanceof StateLoc.EntityField ef) {
                    boolean fullOverwriteField = !ef.field().isPartialMerge();
                    boolean trackableEntity = ef.entity() instanceof EntityRef.Self || ef.entity() instanceof EntityRef.EntityLocal;
                    Integer laterIdx = (fullOverwriteField && trackableEntity) ? overwrittenEntityFieldIdx.get(ef) : null;
                    if (!insideCapture && fullOverwriteField && trackableEntity && pureVal
                            && (!strictQuota || !ws.countsQuota()) && laterIdx != null) {
                        if (ws.countsQuota() && kept[laterIdx] instanceof IrOp.WriteState laterWs && !laterWs.countsQuota()) {
                            kept[laterIdx] = new IrOp.WriteState(laterWs.target(), laterWs.value(), true, laterWs.sourceLine());
                        }
                        kept[i] = null;
                        changed[0] = true;
                        continue;
                    }
                    if (strictQuota && ws.countsQuota()) {
                        overwrittenDummyScores.clear();
                        overwrittenEntityFieldIdx.clear();
                    } else {
                        EffectSummary dstEff = dst.writeEffect(pack);
                        if (!insideCapture && fullOverwriteField && trackableEntity
                                && ef.field().isGuaranteedOverwriteValue(ws.value())) {
                            overwrittenEntityFieldIdx.put(ef, i);
                        }
                        if (!trackableEntity || !fullOverwriteField
                                || valEff.opaqueWorldBarrier() || dstEff.opaqueWorldBarrier()
                                || valEff.observableIo() || dstEff.observableIo()
                                || valEff.entities().readFieldMask() != 0L || valEff.entities().readAllTags()
                                || dstEff.entities().readFieldMask() != 0L || dstEff.entities().readAllTags()) {
                            overwrittenEntityFieldIdx.clear();
                        }
                        removeReadScores(ws.value(), valEff, effects, overwrittenDummyScores);
                        removeReadScoresFromEffect(dstEff, overwrittenDummyScores);
                    }
                    liveCtx |= liveness.transferOpFine(ws, 0);
                    collectLocUsedLocals(dst, liveLocalsInOut);
                    collectExprUsedLocals(ws.value(), liveLocalsInOut);
                    kept[i] = ws;
                    continue;
                }

                overwrittenEntityFieldIdx.clear();
                if (strictQuota && ws.countsQuota()) {
                    overwrittenDummyScores.clear();
                } else {
                    removeReadScores(ws.value(), valEff, effects, overwrittenDummyScores);
                    removeReadScoresFromEffect(dst.writeEffect(pack), overwrittenDummyScores);
                }
                liveCtx |= liveness.transferOpFine(ws, 0);
                collectLocUsedLocals(dst, liveLocalsInOut);
                collectExprUsedLocals(ws.value(), liveLocalsInOut);
                kept[i] = ws;
            } else if (op instanceof IrOp.If g) {
                Set<Integer> thenLocals = new HashSet<>(liveLocalsInOut);
                Set<Integer> elseLocals = new HashSet<>(liveLocalsInOut);
                boolean wasNonTerminal = !g.thenBody().isEmpty() || !g.elseBody().isEmpty();
                Region thenR = backwardDseRegion(g.thenBody(), liveCtx, thenLocals,
                        loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                        pack, effects, liveness, insideCapture, strictQuota, changed);
                Region elseR = backwardDseRegion(g.elseBody(), liveCtx, elseLocals,
                        loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                        pack, effects, liveness, insideCapture, strictQuota, changed);
                if (insideCapture && wasNonTerminal && thenR.isEmpty() && elseR.isEmpty()) {
                    // Never collapse a non-terminal IrOp.If into a terminal execute-if guard (EMPTY/EMPTY)
                    // inside CaptureResult / Return.runBody: that would spuriously fire callback.onResult(true, count)!
                    thenR = g.thenBody();
                    elseR = g.elseBody();
                    thenLocals = new HashSet<>(liveLocalsInOut);
                    collectRegionUsedLocals(thenR, thenLocals);
                    elseLocals = new HashSet<>(liveLocalsInOut);
                    collectRegionUsedLocals(elseR, elseLocals);
                }
                liveLocalsInOut.clear();
                liveLocalsInOut.addAll(thenLocals);
                liveLocalsInOut.addAll(elseLocals);
                collectExprUsedLocals(g.cond(), liveLocalsInOut);
                liveCtx = liveness.transferOpFine(new IrOp.If(g.cond(), thenR, elseR, g.countsQuota(), g.sourceLine()),
                        liveCtx, loopHeaderLiveCtx, loopExitLiveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = new IrOp.If(g.cond(), thenR, elseR, g.countsQuota(), g.sourceLine());
            } else if (op instanceof IrOp.Switch sw) {
                Set<Integer> mergedLocals = new HashSet<>();
                List<IrOp.SwitchCase> cases = new ArrayList<>(sw.cases().size());
                for (IrOp.SwitchCase sc : sw.cases()) {
                    Set<Integer> branchLocals = new HashSet<>(liveLocalsInOut);
                    cases.add(new IrOp.SwitchCase(sc.key(),
                            backwardDseRegion(sc.body(), liveCtx, branchLocals,
                                    loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                                    pack, effects, liveness, insideCapture, strictQuota, changed)));
                    mergedLocals.addAll(branchLocals);
                }
                Set<Integer> defLocals = new HashSet<>(liveLocalsInOut);
                Region defR = backwardDseRegion(sw.defaultBody(), liveCtx, defLocals,
                        loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                        pack, effects, liveness, insideCapture, strictQuota, changed);
                mergedLocals.addAll(defLocals);
                liveLocalsInOut.clear();
                liveLocalsInOut.addAll(mergedLocals);
                collectExprUsedLocals(sw.scrutinee(), liveLocalsInOut);
                IrOp.Switch rebuilt = new IrOp.Switch(sw.scrutinee(), cases, defR, sw.sourceLine());
                liveCtx = liveness.transferOpFine(rebuilt, liveCtx, loopHeaderLiveCtx, loopExitLiveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = rebuilt;
            } else if (op instanceof IrOp.Loop l) {
                int loopHeaderCtx = liveness.transferOpFine(l, liveCtx, loopHeaderLiveCtx, loopExitLiveCtx);
                Set<Integer> loopExitLocals = new HashSet<>(liveLocalsInOut);
                Set<Integer> loopHeaderLocals = new HashSet<>(liveLocalsInOut);
                collectRegionUsedLocals(l.body(), loopHeaderLocals);
                Set<Integer> bodyLocals = new HashSet<>(loopExitLocals);
                Region body = backwardDseRegion(l.body(), liveCtx, bodyLocals,
                        loopHeaderCtx, liveCtx, loopHeaderLocals, loopExitLocals,
                        pack, effects, liveness, false, strictQuota, changed);
                liveLocalsInOut.addAll(bodyLocals);
                liveLocalsInOut.addAll(loopHeaderLocals);
                liveCtx = liveness.transferOpFine(new IrOp.Loop(body, l.quotaWeight(), l.propagateReturn(), l.sourceLine()),
                        liveCtx, loopHeaderLiveCtx, loopExitLiveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = new IrOp.Loop(body, l.quotaWeight(), l.propagateReturn(), l.sourceLine());
            } else if (op instanceof IrOp.ForEachEntity f) {
                Set<Integer> bodyLocals = new HashSet<>(liveLocalsInOut);
                Set<Integer> loopCarriedLocals = new HashSet<>();
                collectRegionUsedLocals(f.body(), loopCarriedLocals);
                loopCarriedLocals.remove(f.elemLocal());
                bodyLocals.addAll(loopCarriedLocals);
                Region body = backwardDseRegion(f.body(), 0, bodyLocals,
                        loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                        pack, effects, liveness, insideCapture, strictQuota, changed);
                bodyLocals.remove(f.elemLocal());
                liveLocalsInOut.addAll(bodyLocals);
                IrOp.ForEachEntity rebuilt = new IrOp.ForEachEntity(f.selector(), f.relation(), f.elemLocal(), body, f.sourceLine());
                liveCtx = liveness.transferOpFine(rebuilt, liveCtx, loopHeaderLiveCtx, loopExitLiveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = rebuilt;
            } else if (op instanceof IrOp.CaptureResult cr) {
                Region body = backwardDseRegion(cr.body(), liveCtx, liveLocalsInOut,
                        loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                        pack, effects, liveness, true, strictQuota, changed);
                collectLocUsedLocals(cr.sink(), liveLocalsInOut);
                liveCtx = liveness.transferOpFine(
                        new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), body, cr.sourceLine()),
                        liveCtx, loopHeaderLiveCtx, loopExitLiveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = new IrOp.CaptureResult(cr.mode(), cr.sink(), cr.numericType(), cr.scale(), body, cr.sourceLine());
            } else if (op instanceof IrOp.Return r) {
                liveLocalsInOut.clear();
                Region runR = r.isRunWrapper()
                        ? backwardDseRegion(r.runBody(), 0, liveLocalsInOut,
                                loopHeaderLiveCtx, loopExitLiveCtx, loopHeaderLiveLocals, loopExitLiveLocals,
                                pack, effects, liveness, true, strictQuota, changed)
                        : Region.EMPTY;
                if (r.value() != null) collectExprUsedLocals(r.value(), liveLocalsInOut);
                IrOp.Return rebuilt = new IrOp.Return(r.value(), r.isFail(), r.isRunWrapper(), runR, r.sourceLine());
                liveCtx = liveness.transferOpFine(rebuilt, 0, loopHeaderLiveCtx, loopExitLiveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = rebuilt;
            } else if (op instanceof IrOp.LoopControl lc) {
                liveCtx = lc.kind() == IrOp.ControlKind.CONTINUE ? loopHeaderLiveCtx : loopExitLiveCtx;
                liveLocalsInOut.clear();
                liveLocalsInOut.addAll(lc.kind() == IrOp.ControlKind.CONTINUE ? loopHeaderLiveLocals : loopExitLiveLocals);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = lc;
            } else if (op instanceof IrOp.Call call) {
                for (Expr a : call.args()) collectExprUsedLocals(a, liveLocalsInOut);
                liveCtx = liveness.transferOpFine(call, liveCtx);
                overwrittenDummyScores.clear();
                overwrittenEntityFieldIdx.clear();
                kept[i] = call;
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (intr.dstLocal() >= 0 && intr.desc().isPure() && !liveLocalsInOut.contains(intr.dstLocal())
                        && (!strictQuota || !intr.desc().countsQuota())
                        && effects.analyzeOp(intr).isSideEffectFree()) {
                    kept[i] = null;
                    changed[0] = true;
                    continue;
                }
                if (intr.dstLocal() >= 0) {
                    liveLocalsInOut.remove(intr.dstLocal());
                    int dstId = intr.dstLocal();
                    overwrittenEntityFieldIdx.keySet().removeIf(ef ->
                            ef.entity() instanceof EntityRef.EntityLocal el && el.localIndex() == dstId);
                }
                for (Expr a : intr.args()) collectExprUsedLocals(a, liveLocalsInOut);
                liveCtx = liveness.transferOpFine(intr, liveCtx);
                if (strictQuota && intr.desc().countsQuota()) {
                    overwrittenDummyScores.clear();
                    overwrittenEntityFieldIdx.clear();
                } else {
                    // Preserve overwritten score tracking across non-score-reading intrinsics (like VISUAL_AUDIO)
                    // and handle direct SCORE_DIV/SCORE_MOD cleanly without wiping all 300 tracked slots!
                    String dname = intr.desc().name();
                    if ((dname.equals("score.div") || dname.equals("score.mod") || dname.equals("score.ensure_present"))
                            && !intr.args().isEmpty()) {
                        EffectSummary intrEff = effects.analyzeOp(intr);
                        removeReadScoresFromEffect(intrEff, overwrittenDummyScores);
                        for (Expr a : intr.args()) {
                            removeReadScores(a, null, effects, overwrittenDummyScores);
                        }
                        overwrittenEntityFieldIdx.clear();
                    } else if (intr.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO) {
                        EffectSummary intrEff = effects.analyzeOp(intr);
                        if (intrEff.opaqueWorldBarrier() || intrEff.scores().writesAnyScore()) {
                            overwrittenDummyScores.clear();
                        } else {
                            removeReadScoresFromEffect(intrEff, overwrittenDummyScores);
                            for (Expr a : intr.args()) {
                                removeReadScores(a, null, effects, overwrittenDummyScores);
                            }
                        }
                        if (intrEff.opaqueWorldBarrier() || intrEff.observableIo()
                                || intrEff.entities().readFieldMask() != 0L || intrEff.entities().readAllTags()) {
                            overwrittenEntityFieldIdx.clear();
                        }
                    } else {
                        overwrittenDummyScores.clear();
                        overwrittenEntityFieldIdx.clear();
                    }
                }
                kept[i] = intr;
            }
        }

        List<IrOp> result = new ArrayList<>(ops.size());
        for (IrOp op : kept) {
            if (op != null) result.add(op);
        }
        return new Region(result);
    }

    private static void removeAliasedOverwritten(ScoreSlot readSlot, Set<ScoreSlot> overwritten) {
        if (overwritten.isEmpty()) return;
        if (readSlot.hasDynamicObjective()) {
            overwritten.clear();
            return;
        }
        overwritten.remove(readSlot);
        if (!(readSlot.holder() instanceof ScoreHolder.Named n && !n.isWildcard())) {
            ScoreEffect.DummyKey readKey = ScoreEffect.DummyKey.fromSlot(readSlot);
            overwritten.removeIf(s -> s.hasDynamicObjective() || ScoreEffect.DummyKey.fromSlot(s).aliases(readKey));
        }
    }

    private static void removeReadScoresFromEffect(EffectSummary eff, Set<ScoreSlot> overwritten) {
        if (eff == null || overwritten.isEmpty()) return;
        if (eff.opaqueWorldBarrier() || eff.scores().dummyReadAll()) {
            overwritten.clear();
            return;
        }
        ScoreEffect se = eff.scores();
        if (se == ScoreEffect.NONE) return;
        if (!se.dummyReads().isEmpty()) {
            overwritten.removeIf(slot -> {
                ScoreEffect.DummyKey k = ScoreEffect.DummyKey.fromSlot(slot);
                for (ScoreEffect.DummyKey r : se.dummyReads()) {
                    if (r.aliases(k)) return true;
                }
                return false;
            });
        }
        if (!se.criterionReads().isEmpty() && !overwritten.isEmpty()) {
            overwritten.removeIf(slot -> se.criterionReads().contains(slot.objective()));
        }
    }

    private static void removeReadScores(
            Expr expr,
            EffectSummary precomputedExprEff,
            EffectAnalyzer effects,
            Set<ScoreSlot> overwritten
    ) {
        if (expr == null || overwritten.isEmpty()) return;
        EffectSummary eff = precomputedExprEff != null ? precomputedExprEff : effects.analyzeExpr(expr);
        removeReadScoresFromEffect(eff, overwritten);
        if (overwritten.isEmpty()) return;
        IrTraversal.forEachExpr(expr, e -> {
            if (overwritten.isEmpty()) return;
            if (e instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sc) {
                removeAliasedOverwritten(sc.slot(), overwritten);
            } else if (e instanceof Expr.HasState hs && hs.loc() instanceof StateLoc.Score sc) {
                removeAliasedOverwritten(sc.slot(), overwritten);
            } else if (e instanceof Expr.Const con) {
                removeReadScoresFromConstObj(con.value(), effects, overwritten);
            }
        });
    }

    private static void removeReadScoresFromConstObj(Object v, EffectAnalyzer effects, Set<ScoreSlot> overwritten) {
        if (v == null || overwritten.isEmpty()) return;
        if (v instanceof ScoreSlot ss) {
            removeAliasedOverwritten(ss, overwritten);
        } else if (v instanceof SelectorPlan sel) {
            removeReadScoresFromSelector(sel, overwritten);
        } else if (v instanceof EntityRef.SingleSelector ss) {
            removeReadScoresFromSelector(ss.selector(), overwritten);
        } else if (v instanceof EntityRef.MacroEntity) {
            overwritten.clear();
        } else if (v instanceof ScoreHolder.Selected shs) {
            removeReadScoresFromSelector(shs.selector(), overwritten);
        } else if (v instanceof ScoreHolder.MacroHolder) {
            overwritten.clear();
        } else if (v instanceof Expr embedded) {
            removeReadScores(embedded, null, effects, overwritten);
        } else if (v instanceof NbtValueExpr nbt) {
            removeReadScoresFromEffect(EffectAnalyzer.analyzeNbtExpr(nbt), overwritten);
        }
    }

    private static void removeReadScoresFromSelector(SelectorPlan sel, Set<ScoreSlot> overwritten) {
        if (sel == null || overwritten.isEmpty()) return;
        if ((sel.extraFilterFlags() & (SelectorPlan.FILTER_PREDICATE | SelectorPlan.FILTER_OPAQUE)) != 0) {
            overwritten.clear();
            return;
        }
        if (!sel.scoreFilters().isEmpty()) {
            Set<String> objs = sel.scoreFilters().keySet();
            overwritten.removeIf(s -> objs.contains(s.objective()));
        }
    }

    private static void collectRegionUsedLocals(Region r, Set<Integer> out) {
        IrTraversal.collectUsedLocals(r, out);
    }

    private static void collectLocUsedLocals(StateLoc loc, Set<Integer> out) {
        if (!(loc instanceof StateLoc.Local)) {
            IrTraversal.collectUsedLocals(loc, out);
        }
    }

    private static void collectExprUsedLocals(Expr expr, Set<Integer> out) {
        IrTraversal.collectUsedLocals(expr, out);
    }
}
