package com.mcfjit.ir.interp;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;

import java.util.*;

/**
 * Pure-Java Reference Vanilla 1.20.3+ Semantics Interpreter (Differential Testing Oracle).
 * <p>
 * Executes raw unoptimized {@link IrPack}s strictly following vanilla Minecraft rules:
 * <ul>
 *   <li>Per-command {@code maxCommandChainLength} quota enforcement</li>
 *   <li>1-to-N fork snapshotting ({@code snapshot = true})</li>
 *   <li>Exact MC 1.20.3+ lexical {@code execute store} &amp; {@code /return} semantics</li>
 *   <li>Full macro expansion (including string substitution + re-parsing for {@code DYNAMIC_MACRO})</li>
 * </ul>
 */
public final class VanillaReferenceInterpreter {

    public record ExecConfig(int maxCommandChainLength, int maxCommandForkCount) {
        public static final ExecConfig VANILLA_DEFAULT = new ExecConfig(65536, 65536);
    }

    public record ExecResult(boolean hasReturned, boolean returnSuccess, int returnValue, int commandsExecuted) {}

    @FunctionalInterface
    private interface ResultCallback {
        void onResult(boolean success, int result);
    }

    private static final class ExecFrame {
        int remainingQuota;
        int remainingForks;
        int commandsExecuted;
        boolean hasReturned;
        boolean returnSuccess;
        int returnValue;

        ExecFrame(int quota, int forks) {
            this.remainingQuota = quota;
            this.remainingForks = forks;
        }
    }

    private record Ctx(
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            String dimension,
            CtxDelta.AnchorKind anchor,
            ResultCallback callback
    ) {
        Ctx withCallback(ResultCallback cb) {
            return new Ctx(executor, x, y, z, yaw, pitch, dimension, anchor, cb);
        }

        Ctx withExecutor(MockEntity e) {
            return new Ctx(e, x, y, z, yaw, pitch, dimension, anchor, callback);
        }

        Ctx withPosRot(double nx, double ny, double nz, float nyaw, float npitch) {
            return new Ctx(executor, nx, ny, nz, nyaw, npitch, dimension, anchor, callback);
        }
    }

    private final IrPack pack;
    private final McFunctionParser dynamicParser = new McFunctionParser();

    public VanillaReferenceInterpreter(IrPack pack) {
        this.pack = Objects.requireNonNull(pack, "pack");
    }

    public ExecResult execute(
            ResourceId fnId,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            ExecConfig config
    ) {
        return execute(fnId, world, executor, x, y, z, yaw, pitch, "minecraft:overworld", CtxDelta.AnchorKind.FEET, Map.of(), config);
    }

    public ExecResult execute(
            ResourceId fnId,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            String dimension,
            CtxDelta.AnchorKind anchor,
            Map<String, Object> macroArgs,
            ExecConfig config
    ) {
        ExecFrame frame = new ExecFrame(config.maxCommandChainLength(), config.maxCommandForkCount());
        Ctx rootCtx = new Ctx(executor, x, y, z, yaw, pitch, dimension, anchor, null);
        invokeFunction(fnId, world, rootCtx, macroArgs == null ? Map.of() : macroArgs, frame);
        return new ExecResult(frame.hasReturned, frame.returnSuccess, frame.returnValue, frame.commandsExecuted);
    }

    private static void clearFrameReturn(ExecFrame frame) {
        frame.hasReturned = false;
        frame.returnSuccess = false;
        frame.returnValue = 0;
    }

    private boolean consumeQuota(ExecFrame frame) {
        if (frame.remainingQuota <= 0) return false;
        frame.remainingQuota--;
        frame.commandsExecuted++;
        return true;
    }

    private void invokeFunction(ResourceId fnId, MockWorld world, Ctx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        IrFunction fn = pack.function(fnId);
        if (fn == null) return;

        // Save caller return state so callee /return only exits the callee, NOT the caller!
        boolean prevHasReturned = frame.hasReturned;
        boolean prevRetSuccess = frame.returnSuccess;
        int prevRetVal = frame.returnValue;
        frame.hasReturned = false;
        frame.returnSuccess = false;
        frame.returnValue = 0;

        // Inside a called function, caller's `store` callback is NOT inherited by individual inner commands;
        // instead, ONLY `/return` inside the callee invokes the caller's callback (MC 1.20.3+!)
        Ctx calleeCtx = ctx.withCallback(null);

        if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
            IrFunction expanded = expandDynamicMacro(fn, macroArgs);
            execRegion(expanded.body(), world, calleeCtx, Map.of(), frame);
        } else {
            execRegion(fn.body(), world, calleeCtx, macroArgs, frame);
        }

        boolean calleeReturned = frame.hasReturned;
        boolean calleeSuccess = frame.returnSuccess;
        int calleeVal = frame.returnValue;

        if (calleeReturned && ctx.callback() != null) {
            ctx.callback().onResult(calleeSuccess, calleeVal);
        }

        // Top-level caller observes the function's return if there was no outer function
        // Restore caller frame's return flag (top-level starts with prevHasReturned=false, wait:
        // top-level execute() wants to read callee's return! Handle that cleanly!)
        if (prevHasReturned) {
            frame.hasReturned = true;
            frame.returnSuccess = prevRetSuccess;
            frame.returnValue = prevRetVal;
        } else {
            // Leave frame.hasReturned as set by callee so top-level execute() can read it;
            // callers inside execOp explicitly clear/capture it after invokeFunction!
            frame.hasReturned = calleeReturned;
            frame.returnSuccess = calleeSuccess;
            frame.returnValue = calleeVal;
        }
    }

    private IrFunction expandDynamicMacro(IrFunction fn, Map<String, Object> args) {
        StringBuilder sb = new StringBuilder();
        for (String line : fn.rawTemplateLines()) {
            String expanded = line;
            if (expanded.startsWith("$")) {
                expanded = expanded.substring(1);
                for (var e : args.entrySet()) {
                    String replacement = formatMacroArg(e.getValue());
                    expanded = expanded.replace("$(" + e.getKey() + ")", replacement);
                }
            }
            sb.append(expanded).append('\n');
        }
        return dynamicParser.parseFunction(fn.id(), sb.toString(), pack.objectiveKinds());
    }

    private static String formatMacroArg(Object v) {
        if (v instanceof NbtValue nv) return nv.asString();
        return String.valueOf(v);
    }

    private void execRegion(Region region, MockWorld world, Ctx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        for (IrOp op : region.ops()) {
            if (frame.hasReturned || frame.remainingQuota <= 0) return;
            execOp(op, world, ctx, macroArgs, frame);
        }
    }

    private void execOp(IrOp op, MockWorld world, Ctx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        switch (op) {
            case IrOp.CtxScope c -> {
                Ctx next = applyCtxDelta(c.delta(), world, ctx, macroArgs);
                if (next == null) {
                    if (ctx.callback() != null) ctx.callback().onResult(false, 0);
                    return;
                }
                execRegion(c.body(), world, next, macroArgs, frame);
            }
            case IrOp.ForkScope f -> {
                // Vanilla always snapshots entity list before iterating!
                List<MockEntity> entities = f.onRelation() != null
                        ? world.resolveEntityRelation(ctx.executor(), f.onRelation(), true)
                        : world.selectEntities(f.selector(), ctx.executor(), ctx.x(), ctx.y(), ctx.z(), true);
                if (entities.isEmpty()) {
                    if (ctx.callback() != null) ctx.callback().onResult(false, 0);
                    return;
                }
                for (MockEntity e : entities) {
                    if (frame.hasReturned || frame.remainingQuota <= 0 || frame.remainingForks <= 0) return;
                    frame.remainingForks--;
                    Ctx child = f.atEntity()
                            ? new Ctx(e, e.x(), e.y(), e.z(), e.yaw(), e.pitch(), ctx.dimension(), ctx.anchor(), ctx.callback())
                            : ctx.withExecutor(e);
                    execRegion(f.body(), world, child, macroArgs, frame);
                }
            }
            case IrOp.GuardScope g -> {
                if (!consumeQuota(frame)) return;
                int count = evalCondCount(g.cond(), world, ctx, macroArgs);
                boolean matched = g.negated() ? (count == 0) : (count > 0);
                boolean terminal = g.thenBody().isEmpty() && g.elseBody().isEmpty();
                if (terminal) {
                    if (ctx.callback() != null) {
                        ctx.callback().onResult(matched, matched ? (g.negated() ? 1 : count) : 0);
                    }
                    return;
                }
                if (matched) {
                    execRegion(g.thenBody(), world, ctx, macroArgs, frame);
                } else if (!g.elseBody().isEmpty()) {
                    execRegion(g.elseBody(), world, ctx, macroArgs, frame);
                } else {
                    if (ctx.callback() != null) ctx.callback().onResult(false, 0);
                }
            }
            case IrOp.StoreScope s -> {
                ResultCallback outer = ctx.callback();
                ResultCallback chained = (success, result) -> {
                    int valToStore = (s.mode() == StoreMode.SUCCESS) ? (success ? 1 : 0) : result;
                    commitStoreTarget(s.target(), valToStore, world, ctx);
                    if (outer != null) outer.onResult(success, result);
                };
                execRegion(s.body(), world, ctx.withCallback(chained), macroArgs, frame);
            }
            case IrOp.TailLoop t -> {
                Ctx loopCtx = ctx;
                while (!frame.hasReturned && frame.remainingQuota > 0) {
                    execRegion(t.body(), world, loopCtx, macroArgs, frame);
                    if (frame.hasReturned || frame.remainingQuota <= 0) break;
                    if (!consumeQuota(frame)) break;
                    int cnt = evalCondCount(t.continueCond(), world, loopCtx, macroArgs);
                    if (cnt <= 0) break;
                    loopCtx = applyCtxDelta(t.stepDelta(), world, loopCtx, macroArgs);
                    if (loopCtx == null) break;
                }
            }
            case IrOp.ScoreSwitch sw -> {
                if (!consumeQuota(frame)) return;
                List<String> holders = resolveScoreHolders(sw.slot().holder(), world, ctx, macroArgs);
                Integer val = holders.isEmpty() ? null : world.getScoreRaw(holders.get(0), sw.slot().objective());
                Region chosen = sw.defaultBody();
                if (val != null) {
                    int lo = 0, hi = sw.cases().size() - 1;
                    while (lo <= hi) {
                        int mid = (lo + hi) >>> 1;
                        int k = sw.cases().get(mid).key();
                        if (k == val) {
                            chosen = sw.cases().get(mid).body();
                            break;
                        } else if (k < val) {
                            lo = mid + 1;
                        } else {
                            hi = mid - 1;
                        }
                    }
                }
                execRegion(chosen, world, ctx, macroArgs, frame);
            }
            case IrOp.ScoreOp s -> {
                if (!consumeQuota(frame)) return;
                execScoreOp(s, world, ctx, macroArgs);
            }
            case IrOp.StorageOp st -> {
                if (!consumeQuota(frame)) return;
                execStorageOp(st, world, ctx, macroArgs);
            }
            case IrOp.EntityFieldRead r -> {
                if (!consumeQuota(frame)) return;
                MockEntity target = resolveSingleEntity(r.target(), world, ctx);
                if (target != null) {
                    int res = (int) Math.floor(target.readFieldNumeric(r.field()) * r.scale());
                    if (ctx.callback() != null) ctx.callback().onResult(true, res);
                } else if (ctx.callback() != null) {
                    ctx.callback().onResult(false, 0);
                }
            }
            case IrOp.EntityFieldWrite w -> {
                if (!consumeQuota(frame)) return;
                MockEntity target = resolveSingleEntity(w.target(), world, ctx, macroArgs);
                if (target != null) {
                    Object val = evalValueExpr(w.value(), world, ctx, macroArgs);
                    target.writeFieldUnchecked(w.field(), val);
                    target.markDirtySync();
                    if (ctx.callback() != null) ctx.callback().onResult(true, 1);
                } else if (ctx.callback() != null) {
                    ctx.callback().onResult(false, 0);
                }
            }
            case IrOp.EntityFieldBatchWrite bw -> {
                MockEntity target = resolveSingleEntity(bw.target(), world, ctx, macroArgs);
                for (FieldWriteEntry entry : bw.writes()) {
                    if (!consumeQuota(frame)) return;
                    if (target != null) {
                        Object val = evalValueExpr(entry.value(), world, ctx, macroArgs);
                        target.writeFieldUnchecked(entry.field(), val);
                    }
                }
                if (target != null) target.markDirtySync();
                if (ctx.callback() != null) ctx.callback().onResult(target != null, target != null ? 1 : 0);
            }
            case IrOp.BlockQuery bq -> {
                if (!consumeQuota(frame)) return;
                double[] p = evalCoord(bq.pos(), ctx, macroArgs);
                boolean m = world.matchesBlock(p[0], p[1], p[2], bq.matcher());
                if (ctx.callback() != null) ctx.callback().onResult(m, m ? 1 : 0);
            }
            case IrOp.PredicateEval pe -> {
                if (!consumeQuota(frame)) return;
                boolean m = evalPred(pe.pred(), world, ctx);
                if (ctx.callback() != null) ctx.callback().onResult(m, m ? 1 : 0);
            }
            case IrOp.TeleportOp tp -> {
                if (!consumeQuota(frame)) return;
                MockEntity target = resolveSingleEntity(tp.target(), world, ctx);
                if (target != null) {
                    double[] p = evalCoord(tp.pos(), ctx, macroArgs);
                    target.setPos(p[0], p[1], p[2]);
                    if (tp.rot() != null) {
                        float[] r = evalRot(tp.rot(), ctx, macroArgs);
                        target.setRot(r[0], r[1]);
                    }
                    target.markDirtySync();
                    if (ctx.callback() != null) ctx.callback().onResult(true, 1);
                } else if (ctx.callback() != null) {
                    ctx.callback().onResult(false, 0);
                }
            }
            case IrOp.TagOp tag -> {
                if (!consumeQuota(frame)) return;
                List<MockEntity> targets = resolveEntitiesForRef(tag.target(), world, ctx);
                int changed = 0;
                for (MockEntity e : targets) {
                    boolean ok = tag.add() ? world.addEntityTag(e, tag.tag()) : world.removeEntityTag(e, tag.tag());
                    if (ok) changed++;
                }
                if (ctx.callback() != null) ctx.callback().onResult(changed > 0, changed);
            }
            case IrOp.CallDirect c -> {
                if (!consumeQuota(frame)) return;
                invokeFunction(c.target(), world, ctx, Map.of(), frame);
                // Callee return does NOT exit the caller!
                clearFrameReturn(frame);
            }
            case IrOp.CallTag ct -> {
                if (!consumeQuota(frame)) return;
                for (ResourceId target : pack.tagTargets(ct.tagId())) {
                    if (frame.remainingQuota <= 0) break;
                    invokeFunction(target, world, ctx, Map.of(), frame);
                    clearFrameReturn(frame);
                }
            }
            case IrOp.CallParamMacro cm -> {
                if (!consumeQuota(frame)) return;
                Map<String, Object> callArgs = resolveMacroCallArgs(cm.boundArgs(), cm.argStorageNs(), cm.argStoragePath(),
                        cm.argEntityTarget(), cm.argEntityPath(), world, ctx, macroArgs);
                invokeFunction(cm.target(), world, ctx, callArgs, frame);
                clearFrameReturn(frame);
            }
            case IrOp.CallDynamicMacro dm -> {
                if (!consumeQuota(frame)) return;
                Map<String, Object> callArgs = resolveMacroCallArgs(dm.inlineArgs(), dm.argStorageNs(), dm.argStoragePath(),
                        dm.argEntityTarget(), dm.argEntityPath(), world, ctx, macroArgs);
                invokeFunction(dm.target(), world, ctx, callArgs, frame);
                clearFrameReturn(frame);
            }
            case IrOp.ReturnOp r -> {
                if (!consumeQuota(frame)) return;
                if (r.isRunWrapper()) {
                    boolean[] captured = new boolean[]{false};
                    boolean[] succ = new boolean[]{false};
                    int[] val = new int[]{0};
                    Ctx runCtx = ctx.withCallback((s, v) -> {
                        captured[0] = true;
                        succ[0] = s;
                        val[0] = v;
                    });
                    execRegion(r.runBody(), world, runCtx, macroArgs, frame);
                    frame.hasReturned = true;
                    frame.returnSuccess = captured[0] && succ[0];
                    frame.returnValue = captured[0] ? val[0] : 0;
                    if (ctx.callback() != null) ctx.callback().onResult(frame.returnSuccess, frame.returnValue);
                } else if (r.isFail()) {
                    frame.hasReturned = true;
                    frame.returnSuccess = false;
                    frame.returnValue = 0;
                    if (ctx.callback() != null) ctx.callback().onResult(false, 0);
                } else {
                    int v = toInt(evalValueExpr(r.value(), world, ctx, macroArgs));
                    frame.hasReturned = true;
                    frame.returnSuccess = true;
                    frame.returnValue = v;
                    if (ctx.callback() != null) ctx.callback().onResult(true, v);
                }
            }
            case IrOp.VisualAudioCmd va -> {
                if (!consumeQuota(frame)) return;
                MockWorld.OpaqueRecord rec = new MockWorld.OpaqueRecord(
                        va.rawText(),
                        ctx.executor() != null ? ctx.executor().name() : null,
                        ctx.x(), ctx.y(), ctx.z(),
                        ctx.yaw(), ctx.pitch(),
                        ctx.dimension(),
                        ctx.anchor()
                );
                int[] res = world.recordOpaque(rec);
                if (ctx.callback() != null) ctx.callback().onResult(res[0] != 0, res[1]);
            }
            case IrOp.MacroOpaqueLine mol -> {
                String expanded = mol.rawTemplate();
                for (var e : macroArgs.entrySet()) {
                    expanded = expanded.replace("$(" + e.getKey() + ")", formatMacroArg(e.getValue()));
                }
                IrFunction single = dynamicParser.parseFunction(ResourceId.of("mcfjit", "macro_line"), expanded, pack.objectiveKinds());
                execRegion(single.body(), world, ctx, Map.of(), frame);
            }
            case IrOp.OpaqueCmd o -> {
                if (!consumeQuota(frame)) return;
                MockWorld.OpaqueRecord rec = new MockWorld.OpaqueRecord(
                        o.rawText(),
                        ctx.executor() != null ? ctx.executor().name() : null,
                        ctx.x(), ctx.y(), ctx.z(),
                        ctx.yaw(), ctx.pitch(),
                        ctx.dimension(),
                        ctx.anchor()
                );
                int[] res = world.recordOpaque(rec);
                if (ctx.callback() != null) ctx.callback().onResult(res[0] != 0, res[1]);
            }
        }
    }

    private void execScoreOp(IrOp.ScoreOp s, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        List<String> dstHolders = resolveScoreHolders(s.dst().holder(), world, ctx, macroArgs);
        if (dstHolders.isEmpty()) {
            if (ctx.callback() != null) ctx.callback().onResult(false, 0);
            return;
        }
        String obj = s.dst().objective();
        boolean anySuccess = false;
        int lastVal = 0;

        for (String h : dstHolders) {
            switch (s.op()) {
                case GET -> {
                    Integer v = world.getScoreRaw(h, obj);
                    if (v != null) { anySuccess = true; lastVal = v; }
                }
                case ENABLE -> {
                    world.enableTrigger(h, obj);
                    anySuccess = true;
                    lastVal = 1;
                }
                case RESET -> {
                    world.resetScore(h, obj);
                    anySuccess = true;
                    lastVal = 1;
                }
                case SET -> {
                    int v = evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case ASSIGN -> {
                    int v = evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case ADD -> {
                    int cur = world.getScore(h, obj);
                    int v = cur + evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case SUB -> {
                    int cur = world.getScore(h, obj);
                    int v = cur - evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case MUL -> {
                    int cur = world.getScore(h, obj);
                    int v = cur * evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case DIV -> {
                    int cur = world.getScore(h, obj);
                    int r = evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    if (r != 0) {
                        int v = Math.floorDiv(cur, r);
                        world.setScore(h, obj, v);
                        anySuccess = true;
                        lastVal = v;
                    }
                }
                case MOD -> {
                    int cur = world.getScore(h, obj);
                    int r = evalScoreOperand(s.rhs(), world, ctx, macroArgs);
                    if (r != 0) {
                        int v = Math.floorMod(cur, r);
                        world.setScore(h, obj, v);
                        anySuccess = true;
                        lastVal = v;
                    }
                }
                case MIN -> {
                    int cur = world.getScore(h, obj);
                    int v = Math.min(cur, evalScoreOperand(s.rhs(), world, ctx, macroArgs));
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case MAX -> {
                    int cur = world.getScore(h, obj);
                    int v = Math.max(cur, evalScoreOperand(s.rhs(), world, ctx, macroArgs));
                    world.setScore(h, obj, v);
                    anySuccess = true;
                    lastVal = v;
                }
                case SWAP -> {
                    if (s.rhs() instanceof ScoreOperand.SlotRef sr) {
                        List<String> srcHolders = resolveScoreHolders(sr.slot().holder(), world, ctx, macroArgs);
                        if (!srcHolders.isEmpty()) {
                            String sh = srcHolders.get(0);
                            int a = world.getScore(h, obj);
                            int b = world.getScore(sh, sr.slot().objective());
                            world.setScore(h, obj, b);
                            world.setScore(sh, sr.slot().objective(), a);
                            anySuccess = true;
                            lastVal = b;
                        }
                    }
                }
            }
        }
        if (ctx.callback() != null) ctx.callback().onResult(anySuccess, anySuccess ? lastVal : 0);
    }

    private void execStorageOp(IrOp.StorageOp st, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        if (st.op() == StorageOpKind.GET) {
            NbtValue val = world.getStoragePath(st.ns(), st.path());
            if (val != null) {
                int res = val.dataGetResult(st.scale());
                if (ctx.callback() != null) ctx.callback().onResult(true, res);
            } else if (ctx.callback() != null) {
                ctx.callback().onResult(false, 0);
            }
            return;
        }
        if (st.op() == StorageOpKind.REMOVE) {
            boolean removed = world.modifyStoragePath(st.ns(), st.path(), StorageOpKind.REMOVE, null);
            if (ctx.callback() != null) ctx.callback().onResult(removed, removed ? 1 : 0);
            return;
        }
        NbtValue val = evalNbtExpr(st.value(), world, ctx, macroArgs);
        if (val == null) {
            if (ctx.callback() != null) ctx.callback().onResult(false, 0);
            return;
        }
        boolean ok = world.modifyStoragePath(st.ns(), st.path(), st.op(), val);
        if (ctx.callback() != null) ctx.callback().onResult(ok, ok ? 1 : 0);
    }

    private void commitStoreTarget(StoreTarget target, int val, MockWorld world, Ctx ctx) {
        switch (target) {
            case StoreTarget.ScoreTarget st -> {
                for (String h : resolveScoreHolders(st.slot().holder(), world, ctx, Map.of())) {
                    world.setScore(h, st.slot().objective(), val);
                }
            }
            case StoreTarget.StorageTarget st -> {
                NbtValue boxed = st.numericType().boxScaled(val, st.scale());
                world.setStoragePath(st.ns(), st.path(), boxed);
            }
            case StoreTarget.EntityFieldTarget ef -> {
                MockEntity e = resolveSingleEntity(ef.target(), world, ctx);
                if (e != null) {
                    e.writeFieldUnchecked(ef.field(), ef.numericType().boxScaled(val, ef.scale()));
                    e.markDirtySync();
                }
            }
            case StoreTarget.EntityPathTarget ep -> {
                MockEntity e = resolveSingleEntity(ep.target(), world, ctx);
                if (e != null) {
                    NbtValue boxed = ep.numericType().boxScaled(val, ep.scale());
                    e.customData().put(ep.path().rawPath(), boxed);
                    e.markDirtySync();
                }
            }
        }
    }

    private Ctx applyCtxDelta(CtxDelta d, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        MockEntity exec = ctx.executor();
        double x = ctx.x(), y = ctx.y(), z = ctx.z();
        float yaw = ctx.yaw(), pitch = ctx.pitch();
        String dim = ctx.dimension();
        CtxDelta.AnchorKind anchor = ctx.anchor();

        if (d.executorOverride() != null) {
            exec = resolveSingleEntity(d.executorOverride(), world, ctx);
            if (exec == null) return null;
        }
        if (d.atEntity() != null) {
            MockEntity at = resolveSingleEntity(d.atEntity(), world, new Ctx(exec, x, y, z, yaw, pitch, dim, anchor, ctx.callback()));
            if (at == null) return null;
            x = at.x(); y = at.y(); z = at.z();
            yaw = at.yaw(); pitch = at.pitch();
        }
        if (d.anchored() != null) anchor = d.anchored();
        if (d.dimension() != null) dim = d.dimension().toString();
        if (d.rotatedAs() != null) {
            MockEntity re = resolveSingleEntity(d.rotatedAs(), world, new Ctx(exec, x, y, z, yaw, pitch, dim, anchor, ctx.callback()));
            if (re == null) return null;
            yaw = re.yaw(); pitch = re.pitch();
        }
        if (d.rotated() != null) {
            float[] r = evalRot(d.rotated(), new Ctx(exec, x, y, z, yaw, pitch, dim, anchor, ctx.callback()), macroArgs);
            yaw = r[0]; pitch = r[1];
        }
        if (d.positionedAs() != null) {
            MockEntity pe = resolveSingleEntity(d.positionedAs(), world, new Ctx(exec, x, y, z, yaw, pitch, dim, anchor, ctx.callback()));
            if (pe == null) return null;
            x = pe.x(); y = pe.y(); z = pe.z();
        }
        if (d.positioned() != null) {
            double[] p = evalCoord(d.positioned(), new Ctx(exec, x, y, z, yaw, pitch, dim, anchor, ctx.callback()), macroArgs);
            x = p[0]; y = p[1]; z = p[2];
        }
        if (d.alignMask() != 0) {
            if ((d.alignMask() & CtxDelta.ALIGN_X) != 0) x = Math.floor(x);
            if ((d.alignMask() & CtxDelta.ALIGN_Y) != 0) y = Math.floor(y);
            if ((d.alignMask() & CtxDelta.ALIGN_Z) != 0) z = Math.floor(z);
        }
        return new Ctx(exec, x, y, z, yaw, pitch, dim, anchor, ctx.callback());
    }

    private int evalCondCount(CondExpr cond, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        return switch (cond) {
            case CondExpr.AlwaysTrue ignored -> 1;
            case CondExpr.AlwaysFalse ignored -> 0;
            case CondExpr.Not n -> evalCondCount(n.inner(), world, ctx, macroArgs) == 0 ? 1 : 0;
            case CondExpr.And a -> {
                int last = 1;
                for (CondExpr t : a.terms()) {
                    last = evalCondCount(t, world, ctx, macroArgs);
                    if (last == 0) yield 0;
                }
                yield last;
            }
            case CondExpr.Or o -> {
                for (CondExpr t : o.terms()) {
                    int c = evalCondCount(t, world, ctx, macroArgs);
                    if (c > 0) yield c;
                }
                yield 0;
            }
            case CondExpr.ScoreMatches sm -> {
                List<String> holders = resolveScoreHolders(sm.slot().holder(), world, ctx, macroArgs);
                if (holders.isEmpty()) yield 0;
                Integer v = world.getScoreRaw(holders.get(0), sm.slot().objective());
                yield (v != null && sm.range().matches(v)) ? 1 : 0;
            }
            case CondExpr.ScoreCompare sc -> {
                List<String> lh = resolveScoreHolders(sc.lhs().holder(), world, ctx, macroArgs);
                List<String> rh = resolveScoreHolders(sc.rhs().holder(), world, ctx, macroArgs);
                if (lh.isEmpty() || rh.isEmpty()) yield 0;
                Integer lv = world.getScoreRaw(lh.get(0), sc.lhs().objective());
                Integer rv = world.getScoreRaw(rh.get(0), sc.rhs().objective());
                yield (lv != null && rv != null && sc.op().test(lv, rv)) ? 1 : 0;
            }
            case CondExpr.EntityExists ee -> world.selectEntities(ee.selector(), ctx.executor(), ctx.x(), ctx.y(), ctx.z(), false).size();
            case CondExpr.BlockMatches bm -> {
                double[] p = evalCoord(bm.pos(), ctx, macroArgs);
                yield world.matchesBlock(p[0], p[1], p[2], bm.matcher()) ? 1 : 0;
            }
            case CondExpr.StorageExists se -> world.storagePathExists(se.ns(), se.path()) ? 1 : 0;
            case CondExpr.EntityDataExists ede -> {
                MockEntity e = resolveSingleEntity(ede.target(), world, ctx);
                yield (e != null && MockWorld.readPath(e.customData(), ede.path()) != null) ? 1 : 0;
            }
            case CondExpr.PredicateRef pr -> {
                PredExpr expr = pack.predicate(pr.predicateId());
                yield (expr != null && evalPred(expr, world, ctx)) ? 1 : 0;
            }
            case CondExpr.ItemsMatch im -> {
                if (im.isBlock()) {
                    double[] p = evalCoord(im.blockPos(), ctx, macroArgs);
                    yield world.countBlockItems(p[0], p[1], p[2], im.slotSpec(), im.itemPredicate());
                }
                List<MockEntity> targets = resolveEntitiesForRef(im.entityTarget(), world, ctx);
                int total = 0;
                for (MockEntity e : targets) total += e.countMatchingItems(im.slotSpec(), im.itemPredicate());
                yield total;
            }
            case CondExpr.Loaded ld -> {
                double[] p = evalCoord(ld.pos(), ctx, macroArgs);
                yield world.isLoaded(p[0], p[1], p[2]) ? 1 : 0;
            }
            case CondExpr.InDimension dim -> ctx.dimension().equals(dim.dimension().toString()) ? 1 : 0;
        };
    }

    private boolean evalPred(PredExpr pred, MockWorld world, Ctx ctx) {
        return switch (pred) {
            case PredExpr.RandomChance rc -> rc.probability() >= 1.0 || (rc.probability() > 0.0 && Math.random() < rc.probability());
            case PredExpr.Inverted inv -> !evalPred(inv.term(), world, ctx);
            case PredExpr.AllOf a -> a.terms().stream().allMatch(t -> evalPred(t, world, ctx));
            case PredExpr.AnyOf a -> a.terms().stream().anyMatch(t -> evalPred(t, world, ctx));
            case PredExpr.ValueCheck vc -> {
                List<String> h = resolveScoreHolders(vc.slot().holder(), world, ctx, Map.of());
                if (h.isEmpty()) yield false;
                Integer v = world.getScoreRaw(h.get(0), vc.slot().objective());
                yield v != null && vc.range().matches(v);
            }
            case PredExpr.EntityProps ep -> {
                MockEntity e = ctx.executor();
                if (e == null || !e.alive()) yield false;
                if (ep.entityType() != null && !e.type().equals(ep.entityType())) yield false;
                for (String t : ep.requiredTags()) if (!e.hasTag(t)) yield false;
                for (String t : ep.excludedTags()) if (e.hasTag(t)) yield false;
                if (ep.onGround() != null && e.onGround() != ep.onGround()) yield false;
                if (ep.sneaking() != null && e.sneaking() != ep.sneaking()) yield false;
                for (var s : ep.scores().entrySet()) {
                    Integer v = world.getScoreRaw(e.name(), s.getKey());
                    if (v == null || !s.getValue().matches(v)) yield false;
                }
                yield true;
            }
            case PredExpr.OpaquePredicate ignored -> false;
        };
    }

    private Map<String, Object> resolveMacroCallArgs(
            Map<String, ValueExpr> boundArgs,
            ResourceId storageNs,
            CompiledPath storagePath,
            EntityRef entityTarget,
            CompiledPath entityPath,
            MockWorld world,
            Ctx ctx,
            Map<String, Object> callerArgs
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (storageNs != null) {
            NbtValue raw = world.getStoragePath(storageNs, storagePath == null ? CompiledPath.ROOT : storagePath);
            if (raw instanceof NbtValue.NbtCompound cmp) {
                for (var e : cmp.entries().entrySet()) {
                    out.put(e.getKey(), nbtToJavaArg(e.getValue()));
                }
            }
        }
        if (entityTarget != null) {
            MockEntity ent = resolveSingleEntity(entityTarget, world, ctx);
            if (ent != null) {
                NbtValue raw = (entityPath == null || entityPath.isEmpty())
                        ? ent.customData()
                        : MockWorld.readPath(ent.customData(), entityPath);
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) {
                        out.put(e.getKey(), nbtToJavaArg(e.getValue()));
                    }
                }
            }
        }
        for (var e : boundArgs.entrySet()) {
            out.put(e.getKey(), evalValueExpr(e.getValue(), world, ctx, callerArgs));
        }
        return out;
    }

    private static Object nbtToJavaArg(NbtValue v) {
        return switch (v) {
            case NbtValue.NbtInt i -> i.value();
            case NbtValue.NbtByte b -> (int) b.value();
            case NbtValue.NbtShort s -> (int) s.value();
            case NbtValue.NbtLong l -> l.value();
            case NbtValue.NbtFloat f -> (double) f.value();
            case NbtValue.NbtDouble d -> d.value();
            case NbtValue.NbtString s -> s.value();
            default -> v.deepCopy();
        };
    }

    private double[] evalCoord(CoordExpr coord, Ctx ctx, Map<String, Object> macroArgs) {
        double vx = coord.x().isMacro() ? toDouble(macroArgs.get(coord.x().macroParam())) : coord.x().value();
        double vy = coord.y().isMacro() ? toDouble(macroArgs.get(coord.y().macroParam())) : coord.y().value();
        double vz = coord.z().isMacro() ? toDouble(macroArgs.get(coord.z().macroParam())) : coord.z().value();
        if (coord.isPureLocal()) {
            double[] delta = CoordExpr.computeLocalDelta(ctx.yaw(), ctx.pitch(), vx, vy, vz);
            return new double[]{ctx.x() + delta[0], ctx.y() + delta[1], ctx.z() + delta[2]};
        }
        double rx = coord.x().kind() == CoordExpr.CoordKind.RELATIVE ? ctx.x() + vx : vx;
        double ry = coord.y().kind() == CoordExpr.CoordKind.RELATIVE ? ctx.y() + vy : vy;
        double rz = coord.z().kind() == CoordExpr.CoordKind.RELATIVE ? ctx.z() + vz : vz;
        return new double[]{rx, ry, rz};
    }

    private float[] evalRot(RotExpr rot, Ctx ctx, Map<String, Object> macroArgs) {
        float y = rot.yaw().isMacro() ? (float) toDouble(macroArgs.get(rot.yaw().macroParam())) : rot.yaw().value();
        float p = rot.pitch().isMacro() ? (float) toDouble(macroArgs.get(rot.pitch().macroParam())) : rot.pitch().value();
        float ry = rot.yaw().relative() ? ctx.yaw() + y : y;
        float rp = rot.pitch().relative() ? ctx.pitch() + p : p;
        return new float[]{ry, rp};
    }

    private int evalScoreOperand(ScoreOperand op, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        return switch (op) {
            case ScoreOperand.ConstInt ci -> ci.value();
            case ScoreOperand.MacroParam mp -> toInt(macroArgs.get(mp.paramName()));
            case ScoreOperand.SlotRef sr -> {
                List<String> h = resolveScoreHolders(sr.slot().holder(), world, ctx, macroArgs);
                yield h.isEmpty() ? 0 : world.getScore(h.get(0), sr.slot().objective());
            }
            case ScoreOperand.None ignored -> 0;
        };
    }

    private NbtValue evalNbtExpr(NbtValueExpr expr, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        return switch (expr) {
            case NbtValueExpr.Literal l -> l.value().deepCopy();
            case NbtValueExpr.FromStorage fs -> {
                NbtValue v = world.getStoragePath(fs.ns(), fs.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.FromEntity fe -> {
                MockEntity e = resolveSingleEntity(fe.target(), world, ctx);
                if (e == null) yield null;
                NbtValue v = MockWorld.readPath(e.customData(), fe.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.MacroParam mp -> toNbtValue(macroArgs.get(mp.paramName()));
            case NbtValueExpr.MacroTemplateCompound c -> {
                NbtValue.NbtCompound cmp = new NbtValue.NbtCompound();
                for (var e : c.entries().entrySet()) {
                    NbtValue v = evalNbtExpr(e.getValue(), world, ctx, macroArgs);
                    if (v != null) cmp.put(e.getKey(), v);
                }
                yield cmp;
            }
            case NbtValueExpr.MacroTemplateList l -> {
                NbtValue.NbtList list = new NbtValue.NbtList();
                for (NbtValueExpr el : l.elements()) {
                    NbtValue v = evalNbtExpr(el, world, ctx, macroArgs);
                    if (v != null) list.add(v);
                }
                yield list;
            }
            case NbtValueExpr.None ignored -> null;
        };
    }

    private Object evalValueExpr(ValueExpr expr, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        return switch (expr) {
            case ValueExpr.IntConst ic -> ic.value();
            case ValueExpr.DoubleConst dc -> dc.value();
            case ValueExpr.BoolConst bc -> bc.value();
            case ValueExpr.StringConst sc -> sc.value();
            case ValueExpr.NbtConst nc -> nc.value().deepCopy();
            case ValueExpr.Vec3Const vc -> new double[]{vc.x(), vc.y(), vc.z()};
            case ValueExpr.Vec2Const vc -> new double[]{vc.yaw(), vc.pitch()};
            case ValueExpr.ScoreVal sv -> {
                List<String> h = resolveScoreHolders(sv.slot().holder(), world, ctx, macroArgs);
                int s = h.isEmpty() ? 0 : world.getScore(h.get(0), sv.slot().objective());
                yield s * sv.scale();
            }
            case ValueExpr.MacroParamRef mp -> macroArgs.get(mp.paramName());
            case ValueExpr.MacroVec3 mv -> new double[]{
                    toDouble(evalValueExpr(mv.x(), world, ctx, macroArgs)),
                    toDouble(evalValueExpr(mv.y(), world, ctx, macroArgs)),
                    toDouble(evalValueExpr(mv.z(), world, ctx, macroArgs))
            };
            case ValueExpr.StorageRead sr -> {
                NbtValue v = world.getStoragePath(sr.ns(), sr.path());
                yield v == null ? 0.0 : v.asDouble() * sr.scale();
            }
            case ValueExpr.LocalRef ignored -> 0;
        };
    }

    private List<String> resolveScoreHolders(ScoreHolder holder, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        return switch (holder) {
            case ScoreHolder.Named n -> List.of(n.name());
            case ScoreHolder.SelfEntity ignored -> ctx.executor() != null ? List.of(ctx.executor().name()) : List.of();
            case ScoreHolder.Selected sel -> world.selectEntities(sel.selector(), ctx.executor(), ctx.x(), ctx.y(), ctx.z(), true)
                    .stream().map(MockEntity::name).toList();
            case ScoreHolder.MacroHolder mh -> List.of(String.valueOf(macroArgs.get(mh.paramName())));
        };
    }

    private MockEntity resolveSingleEntity(EntityRef ref, MockWorld world, Ctx ctx) {
        return resolveSingleEntity(ref, world, ctx, Map.of());
    }

    private MockEntity resolveSingleEntity(EntityRef ref, MockWorld world, Ctx ctx, Map<String, Object> macroArgs) {
        return switch (ref) {
            case EntityRef.Self ignored -> ctx.executor();
            case EntityRef.SingleSelector ss -> {
                List<MockEntity> list = world.selectEntities(ss.selector(), ctx.executor(), ctx.x(), ctx.y(), ctx.z(), false);
                yield list.isEmpty() ? null : list.get(0);
            }
            case EntityRef.EntityLocal ignored -> ctx.executor();
            case EntityRef.MacroEntity me -> {
                Object v = macroArgs.get(me.paramName());
                if (v == null) yield null;
                String targetName = formatMacroArg(v);
                for (MockEntity e : world.allEntities()) {
                    if (e.alive() && e.name().equals(targetName)) yield e;
                }
                yield null;
            }
        };
    }

    private List<MockEntity> resolveEntitiesForRef(EntityRef ref, MockWorld world, Ctx ctx) {
        return switch (ref) {
            case EntityRef.Self ignored -> ctx.executor() != null ? List.of(ctx.executor()) : List.of();
            case EntityRef.SingleSelector ss -> world.selectEntities(ss.selector(), ctx.executor(), ctx.x(), ctx.y(), ctx.z(), true);
            case EntityRef.EntityLocal ignored -> ctx.executor() != null ? List.of(ctx.executor()) : List.of();
            case EntityRef.MacroEntity ignored -> List.of();
        };
    }

    private static NbtValue toNbtValue(Object v) {
        if (v instanceof NbtValue nv) return nv.deepCopy();
        if (v instanceof Integer i) return new NbtValue.NbtInt(i);
        if (v instanceof Long l) return new NbtValue.NbtLong(l);
        if (v instanceof Double d) return new NbtValue.NbtDouble(d);
        if (v instanceof Float f) return new NbtValue.NbtFloat(f);
        if (v instanceof Boolean b) return NbtValue.NbtByte.of(b);
        return new NbtValue.NbtString(String.valueOf(v));
    }

    private static int toInt(Object v) {
        if (v instanceof Number n) return n.intValue();
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    private static double toDouble(Object v) {
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }
}
