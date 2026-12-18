package com.mcfjit.ir.interp;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;

import java.util.*;

/**
 * Pure-Java Reference Vanilla 1.20.3+ Semantics Interpreter (Differential Testing Oracle)
 * operating directly on Orthogonal Minimal Core IR v2.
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

    public record ExecResult(boolean hasReturned, boolean returnSuccess, int returnValue, int commandsExecuted, int forksConsumed) {
        public ExecResult(boolean hasReturned, boolean returnSuccess, int returnValue, int commandsExecuted) {
            this(hasReturned, returnSuccess, returnValue, commandsExecuted, 0);
        }
    }

    @FunctionalInterface
    private interface ResultCallback {
        void onResult(boolean success, int result);
    }

    private enum LoopSignal {
        NONE, CONTINUE, BREAK
    }

    private static final class ExecFrame {
        int remainingQuota;
        int remainingForks;
        int commandsExecuted;
        boolean hasReturned;
        boolean returnSuccess;
        int returnValue;
        LoopSignal loopSignal = LoopSignal.NONE;

        ExecFrame(int quota, int forks) {
            this.remainingQuota = quota;
            this.remainingForks = forks;
        }
    }

    private static final class MutableCtx {
        MockEntity executor;
        double x, y, z;
        float yaw, pitch;
        String dimension;
        AnchorKind anchor;
        ResultCallback callback;
        final Map<Integer, Object> locals;

        MutableCtx(MockEntity executor, double x, double y, double z, float yaw, float pitch,
                   String dimension, AnchorKind anchor, ResultCallback callback, Map<Integer, Object> locals) {
            this.executor = executor;
            this.x = x; this.y = y; this.z = z;
            this.yaw = yaw; this.pitch = pitch;
            this.dimension = dimension;
            this.anchor = anchor;
            this.callback = callback;
            this.locals = locals;
        }

        MutableCtx copyWithNewLocals(ResultCallback cb) {
            return new MutableCtx(executor, x, y, z, yaw, pitch, dimension, anchor, cb, new HashMap<>());
        }

        MutableCtx copySharingLocals(ResultCallback cb) {
            return new MutableCtx(executor, x, y, z, yaw, pitch, dimension, anchor, cb, this.locals);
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
        return execute(fnId, world, executor, x, y, z, yaw, pitch, "minecraft:overworld", AnchorKind.FEET, Map.of(), config);
    }

    public ExecResult execute(
            ResourceId fnId,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            String dimension,
            AnchorKind anchor,
            Map<String, Object> macroArgs,
            ExecConfig config
    ) {
        ExecFrame frame = new ExecFrame(config.maxCommandChainLength(), config.maxCommandForkCount());
        MutableCtx rootCtx = new MutableCtx(executor, x, y, z, yaw, pitch, dimension, anchor, null, new HashMap<>());
        invokeFunction(fnId, world, rootCtx, macroArgs == null ? Map.of() : macroArgs, frame);
        int forksConsumed = Math.max(0, config.maxCommandForkCount() - frame.remainingForks);
        return new ExecResult(frame.hasReturned, frame.returnSuccess, frame.returnValue, frame.commandsExecuted, forksConsumed);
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

    private void invokeFunction(ResourceId fnId, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        IrFunction fn = pack.function(fnId);
        if (fn == null) return;

        boolean prevHasReturned = frame.hasReturned;
        boolean prevRetSuccess = frame.returnSuccess;
        int prevRetVal = frame.returnValue;
        frame.hasReturned = false;
        frame.returnSuccess = false;
        frame.returnValue = 0;

        // Pass 5D context by value, fresh locals, and do NOT inherit caller's store callback into callee!
        MutableCtx calleeCtx = ctx.copyWithNewLocals(null);

        if (fn.kind() == FunctionKind.DYNAMIC_MACRO) {
            IrFunction expanded = expandDynamicMacro(fn, macroArgs);
            execRegion(expanded.body(), world, calleeCtx, Map.of(), frame);
        } else {
            execRegion(fn.body(), world, calleeCtx, macroArgs, frame);
        }

        boolean calleeReturned = frame.hasReturned;
        boolean calleeSuccess = frame.returnSuccess;
        int calleeVal = frame.returnValue;

        if (calleeReturned && ctx.callback != null) {
            ctx.callback.onResult(calleeSuccess, calleeVal);
        }

        if (prevHasReturned) {
            frame.hasReturned = true;
            frame.returnSuccess = prevRetSuccess;
            frame.returnValue = prevRetVal;
        } else {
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
                    expanded = expanded.replace("$(" + e.getKey() + ")", formatMacroArg(e.getValue()));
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

    private void execRegion(Region region, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        for (IrOp op : region.ops()) {
            if (frame.hasReturned || frame.remainingQuota <= 0 || frame.loopSignal != LoopSignal.NONE) return;
            execOp(op, world, ctx, macroArgs, frame);
        }
    }

    private void execOp(IrOp op, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        switch (op) {
            case IrOp.If g -> {
                if (g.countsQuota() && !consumeQuota(frame)) return;
                int count = evalCondCount(g.cond(), world, ctx, macroArgs);
                boolean matched = count > 0;
                boolean terminal = g.thenBody().isEmpty() && g.elseBody().isEmpty();
                if (terminal) {
                    if (ctx.callback != null) {
                        ctx.callback.onResult(matched, matched ? count : 0);
                    }
                    return;
                }
                if (matched) {
                    execRegion(g.thenBody(), world, ctx, macroArgs, frame);
                } else if (!g.elseBody().isEmpty()) {
                    execRegion(g.elseBody(), world, ctx, macroArgs, frame);
                } else {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                }
            }
            case IrOp.Switch sw -> {
                if (!consumeQuota(frame)) return;
                int val = toInt(evalExpr(sw.scrutinee(), world, ctx, macroArgs));
                Region chosen = sw.defaultBody();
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
                execRegion(chosen, world, ctx, macroArgs, frame);
            }
            case IrOp.Loop l -> {
                int iter = 0;
                while (!frame.hasReturned && frame.remainingQuota > 0) {
                    frame.loopSignal = LoopSignal.NONE;
                    execRegion(l.body(), world, ctx, macroArgs, frame);
                    if (frame.hasReturned) {
                        if (!l.propagateReturn() && iter > 0) {
                            clearFrameReturn(frame);
                        }
                        break;
                    }
                    LoopSignal sig = frame.loopSignal;
                    frame.loopSignal = LoopSignal.NONE;
                    if (sig == LoopSignal.BREAK) break;
                    if (sig == LoopSignal.CONTINUE) {
                        iter++;
                        continue;
                    }
                    break;
                }
            }
            case IrOp.LoopControl lc -> {
                if (lc.countsQuota() && !consumeQuota(frame)) return;
                frame.loopSignal = lc.kind() == IrOp.ControlKind.CONTINUE ? LoopSignal.CONTINUE : LoopSignal.BREAK;
            }
            case IrOp.Return r -> {
                if (!consumeQuota(frame)) return;
                if (r.isRunWrapper()) {
                    boolean[] captured = new boolean[]{false};
                    boolean[] succ = new boolean[]{false};
                    int[] val = new int[]{0};
                    MutableCtx runCtx = ctx.copySharingLocals((s, v) -> {
                        captured[0] = true;
                        succ[0] = s;
                        val[0] = v;
                    });
                    execRegion(r.runBody(), world, runCtx, macroArgs, frame);
                    frame.hasReturned = true;
                    frame.returnSuccess = captured[0] && succ[0];
                    frame.returnValue = captured[0] ? val[0] : 0;
                    if (ctx.callback != null) ctx.callback.onResult(frame.returnSuccess, frame.returnValue);
                } else if (r.isFail()) {
                    frame.hasReturned = true;
                    frame.returnSuccess = false;
                    frame.returnValue = 0;
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                } else {
                    int v = toInt(evalExpr(r.value(), world, ctx, macroArgs));
                    frame.hasReturned = true;
                    frame.returnSuccess = true;
                    frame.returnValue = v;
                    if (ctx.callback != null) ctx.callback.onResult(true, v);
                }
            }
            case IrOp.ForEachEntity f -> {
                // Vanilla always snapshots entity list before iterating!
                List<MockEntity> entities = f.relation() != null
                        ? world.resolveEntityRelation(ctx.executor, f.relation(), true)
                        : world.selectEntities(f.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, true);
                if (entities.isEmpty()) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                    return;
                }
                MockEntity savedExec = ctx.executor;
                double sx = ctx.x, sy = ctx.y, sz = ctx.z;
                float syaw = ctx.yaw, spitch = ctx.pitch;
                String sdim = ctx.dimension;
                AnchorKind sanch = ctx.anchor;
                for (MockEntity e : entities) {
                    if (frame.hasReturned || frame.remainingQuota <= 0 || frame.remainingForks <= 0) break;
                    frame.remainingForks--;
                    ctx.executor = savedExec;
                    ctx.x = sx; ctx.y = sy; ctx.z = sz;
                    ctx.yaw = syaw; ctx.pitch = spitch;
                    ctx.dimension = sdim;
                    ctx.anchor = sanch;
                    ctx.locals.put(f.elemLocal(), e);
                    execRegion(f.body(), world, ctx, macroArgs, frame);
                }
                ctx.executor = savedExec;
                ctx.x = sx; ctx.y = sy; ctx.z = sz;
                ctx.yaw = syaw; ctx.pitch = spitch;
                ctx.dimension = sdim;
                ctx.anchor = sanch;
            }
            case IrOp.CaptureResult cr -> {
                ResultCallback outer = ctx.callback;
                ResultCallback chained = (success, result) -> {
                    int valToStore = (cr.mode() == StoreMode.SUCCESS) ? (success ? 1 : 0) : result;
                    commitStoreSink(cr.sink(), cr.numericType(), cr.scale(), valToStore, world, ctx);
                    if (outer != null) outer.onResult(success, result);
                };
                execRegion(cr.body(), world, ctx.copySharingLocals(chained), macroArgs, frame);
            }
            case IrOp.WriteState ws -> {
                if (ws.countsQuota() && !consumeQuota(frame)) return;
                execWriteState(ws, world, ctx, macroArgs);
            }
            case IrOp.Call call -> {
                if (!consumeQuota(frame)) return;
                switch (call.target()) {
                    case Callee.Direct d -> {
                        invokeFunction(d.target(), world, ctx, Map.of(), frame);
                        clearFrameReturn(frame);
                    }
                    case Callee.Tag tag -> {
                        for (ResourceId target : pack.tagTargets(tag.tagId())) {
                            if (frame.remainingQuota <= 0) break;
                            invokeFunction(target, world, ctx, Map.of(), frame);
                            clearFrameReturn(frame);
                        }
                    }
                    case Callee.TagMacro tm -> {
                        Map<String, Object> callArgs = resolveMacroCallArgs(
                                tm.boundArgNames(), call.args(),
                                tm.argStorageNs(), tm.argStoragePath(),
                                tm.argEntityTarget(), tm.argEntityPath(),
                                tm.argBlockPos(), tm.argBlockPath(),
                                world, ctx, macroArgs);
                        for (ResourceId target : pack.tagTargets(tm.tagId())) {
                            if (frame.remainingQuota <= 0) break;
                            invokeFunction(target, world, ctx, callArgs, frame);
                            clearFrameReturn(frame);
                        }
                    }
                    case Callee.ParamMacro pm -> {
                        Map<String, Object> callArgs = resolveMacroCallArgs(
                                pm.boundArgNames(), call.args(),
                                pm.argStorageNs(), pm.argStoragePath(),
                                pm.argEntityTarget(), pm.argEntityPath(),
                                null, null,
                                world, ctx, macroArgs);
                        invokeFunction(pm.target(), world, ctx, callArgs, frame);
                        clearFrameReturn(frame);
                    }
                    case Callee.DynamicMacro dm -> {
                        Map<String, Object> callArgs = resolveMacroCallArgs(
                                dm.inlineArgNames(), call.args(),
                                dm.argStorageNs(), dm.argStoragePath(),
                                dm.argEntityTarget(), dm.argEntityPath(),
                                null, null,
                                world, ctx, macroArgs);
                        invokeFunction(dm.target(), world, ctx, callArgs, frame);
                        clearFrameReturn(frame);
                    }
                }
            }
            case IrOp.Intrinsic intr -> {
                if (intr.desc().countsQuota() && !consumeQuota(frame)) return;
                Object res = execIntrinsic(intr.desc(), intr.args(), world, ctx, macroArgs, frame);
                if (intr.dstLocal() >= 0) {
                    ctx.locals.put(intr.dstLocal(), res);
                }
            }
        }
    }

    private void execWriteState(IrOp.WriteState ws, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        Object val = evalExpr(ws.value(), world, ctx, macroArgs);
        switch (ws.target()) {
            case StateLoc.Local l -> ctx.locals.put(l.id(), val);
            case StateLoc.Ctx c -> {
                switch (c.slot()) {
                    case EXECUTOR -> ctx.executor = (MockEntity) val;
                    case X -> ctx.x = toDouble(val);
                    case Y -> ctx.y = toDouble(val);
                    case Z -> ctx.z = toDouble(val);
                    case YAW -> ctx.yaw = (float) toDouble(val);
                    case PITCH -> ctx.pitch = (float) toDouble(val);
                    case DIM -> ctx.dimension = String.valueOf(val);
                    case ANCHOR, FLAGS -> ctx.anchor = AnchorKind.fromFlagBit(toInt(val));
                }
            }
            case StateLoc.Score s -> {
                int iv = toInt(val);
                List<String> holders = resolveScoreHolders(s.slot().holder(), world, ctx, macroArgs);
                if (holders.isEmpty()) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                } else {
                    for (String h : holders) {
                        world.setScore(h, s.slot().objective(), iv);
                    }
                    if (ctx.callback != null) ctx.callback.onResult(true, iv);
                }
            }
            case StateLoc.Storage st -> {
                NbtValue nv = toNbtValue(val);
                boolean ok = world.modifyStoragePath(st.ns(), st.path(), StorageOpKind.SET, nv);
                if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
            }
            case StateLoc.EntityField ef -> {
                MockEntity target = resolveSingleEntity(ef.entity(), world, ctx, macroArgs);
                if (target != null) {
                    target.writeFieldUnchecked(ef.field(), val);
                    if (ctx.callback != null) ctx.callback.onResult(true, 1);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
            }
            case StateLoc.EntityTag et -> {
                boolean add = toBool(val);
                List<MockEntity> targets = resolveEntitiesForRef(et.entity(), world, ctx);
                int changed = 0;
                for (MockEntity e : targets) {
                    boolean ok = add ? world.addEntityTag(e, et.tag()) : world.removeEntityTag(e, et.tag());
                    if (ok) changed++;
                }
                if (ctx.callback != null) ctx.callback.onResult(changed > 0, changed);
            }
            case StateLoc.EntityPath ep -> {
                MockEntity target = resolveSingleEntity(ep.entity(), world, ctx, macroArgs);
                if (target != null) {
                    target.customData().put(ep.path().rawPath(), toNbtValue(val));
                    if (ctx.callback != null) ctx.callback.onResult(true, 1);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
            }
            case StateLoc.Block ignored -> {
                if (ctx.callback != null) ctx.callback.onResult(true, 1);
            }
            case StateLoc.BlockPath bp -> {
                int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
                NbtValue.NbtCompound cmp = world.getOrCreateBlockData(bpos[0], bpos[1], bpos[2]);
                boolean ok = MockWorld.writeCompoundPath(cmp, bp.path(), toNbtValue(val), StorageOpKind.SET, 0);
                if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
            }
            case StateLoc.Bossbar bb -> {
                int[] bar = world.getOrCreateBossbar(bb.id());
                int iv = toInt(val);
                if (bb.isMax()) bar[1] = Math.max(1, iv);
                else bar[0] = iv;
                if (ctx.callback != null) ctx.callback.onResult(true, iv);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Object execIntrinsic(
            OpDesc desc,
            List<Expr> args,
            MockWorld world,
            MutableCtx ctx,
            Map<String, Object> macroArgs,
            ExecFrame frame
    ) {
        return switch (desc.name()) {
            case "entity.sync" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                MockEntity target = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (target != null) target.markDirtySync();
                yield null;
            }
            case "entity.local_sync" -> {
                MockEntity target = (MockEntity) evalExpr(args.get(0), world, ctx, macroArgs);
                if (target != null) target.markDirtySync();
                yield null;
            }
            case "entity.resolve" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                yield resolveSingleEntity(ref, world, ctx, macroArgs);
            }
            case "entity.teleport" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                double tx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double ty = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double tz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                float tyaw = (float) toDouble(evalExpr(args.get(4), world, ctx, macroArgs));
                float tpitch = (float) toDouble(evalExpr(args.get(5), world, ctx, macroArgs));
                boolean hasRot = toBool(evalExpr(args.get(6), world, ctx, macroArgs));
                MockEntity target = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (target != null) {
                    target.setPos(tx, ty, tz);
                    if (hasRot) target.setRot(tyaw, tpitch);
                    target.markDirtySync();
                    if (ctx.callback != null) ctx.callback.onResult(true, 1);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "entity.summon" -> {
                ResourceId typeId = (ResourceId) ((Expr.Const) args.get(0)).value();
                yield world.spawnEntity(typeId.toString(), "summoned_" + world.allEntities().size(), ctx.x, ctx.y, ctx.z);
            }
            case "entity.rotate" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                float tyaw = (float) toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                float tpitch = (float) toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                MockEntity target = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (target != null) {
                    target.setRot(tyaw, tpitch);
                    target.markDirtySync();
                    if (ctx.callback != null) ctx.callback.onResult(true, 1);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "entity.kill" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                List<MockEntity> targets = resolveEntitiesForRef(ref, world, ctx);
                int killed = 0;
                for (MockEntity e : targets) {
                    if (e.alive()) {
                        e.setAlive(false);
                        killed++;
                    }
                }
                if (ctx.callback != null) ctx.callback.onResult(killed > 0, killed);
                yield null;
            }
            case "query.call_function" -> {
                Callee callee = (Callee) ((Expr.Const) args.get(0)).value();
                boolean matched = false;
                if (callee instanceof Callee.Direct d) {
                    ExecFrame sub = new ExecFrame(frame.remainingQuota, frame.remainingForks);
                    MutableCtx subCtx = ctx.copyWithNewLocals(null);
                    invokeFunction(d.target(), world, subCtx, Map.of(), sub);
                    frame.remainingQuota = sub.remainingQuota;
                    frame.remainingForks = sub.remainingForks;
                    matched = sub.hasReturned && sub.returnValue != 0;
                } else if (callee instanceof Callee.Tag t) {
                    for (ResourceId tid : pack.tagTargets(t.tagId())) {
                        ExecFrame sub = new ExecFrame(frame.remainingQuota, frame.remainingForks);
                        MutableCtx subCtx = ctx.copyWithNewLocals(null);
                        invokeFunction(tid, world, subCtx, Map.of(), sub);
                        frame.remainingQuota = sub.remainingQuota;
                        frame.remainingForks = sub.remainingForks;
                        if (sub.hasReturned && sub.returnValue != 0) matched = true;
                    }
                }
                yield matched;
            }
            case "entity.field_read" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                EntityFieldId field = (EntityFieldId) ((Expr.Const) args.get(1)).value();
                double scale = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                MockEntity target = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (target != null) {
                    int res = (int) Math.floor(target.readFieldNumeric(field) * scale);
                    if (ctx.callback != null) ctx.callback.onResult(true, res);
                    yield res;
                }
                if (ctx.callback != null) ctx.callback.onResult(false, 0);
                yield 0;
            }
            case "score.get" -> {
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                List<String> hs = resolveScoreHolders(slot.holder(), world, ctx, macroArgs);
                Integer v = hs.isEmpty() ? null : world.getScoreRaw(hs.get(0), slot.objective());
                if (ctx.callback != null) ctx.callback.onResult(v != null, v != null ? v : 0);
                yield null;
            }
            case "score.reset" -> {
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                List<String> hs = resolveScoreHolders(slot.holder(), world, ctx, macroArgs);
                for (String h : hs) world.resetScore(h, slot.objective());
                if (ctx.callback != null) ctx.callback.onResult(!hs.isEmpty(), hs.isEmpty() ? 0 : 1);
                yield null;
            }
            case "score.enable" -> {
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                List<String> hs = resolveScoreHolders(slot.holder(), world, ctx, macroArgs);
                for (String h : hs) world.enableTrigger(h, slot.objective());
                if (ctx.callback != null) ctx.callback.onResult(!hs.isEmpty(), hs.isEmpty() ? 0 : 1);
                yield null;
            }
            case "score.div", "score.mod" -> {
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                int r = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                List<String> hs = resolveScoreHolders(slot.holder(), world, ctx, macroArgs);
                if (r == 0 || hs.isEmpty()) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                } else {
                    int last = 0;
                    for (String h : hs) {
                        int cur = world.getScore(h, slot.objective());
                        last = desc.name().equals("score.div") ? Math.floorDiv(cur, r) : Math.floorMod(cur, r);
                        world.setScore(h, slot.objective(), last);
                    }
                    if (ctx.callback != null) ctx.callback.onResult(true, last);
                }
                yield null;
            }
            case "score.swap" -> {
                ScoreSlot a = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                ScoreSlot b = (ScoreSlot) ((Expr.Const) args.get(1)).value();
                List<String> ah = resolveScoreHolders(a.holder(), world, ctx, macroArgs);
                List<String> bh = resolveScoreHolders(b.holder(), world, ctx, macroArgs);
                if (!ah.isEmpty() && !bh.isEmpty()) {
                    String ha = ah.get(0), hb = bh.get(0);
                    int va = world.getScore(ha, a.objective());
                    int vb = world.getScore(hb, b.objective());
                    world.setScore(ha, a.objective(), vb);
                    world.setScore(hb, b.objective(), va);
                    if (ctx.callback != null) ctx.callback.onResult(true, vb);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "score.op_complex" -> {
                ScoreSlot dst = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                ScoreArithKind kind = ScoreArithKind.values()[((Expr.Const) args.get(1)).asInt()];
                Expr rhs = (Expr) ((Expr.Const) args.get(2)).value();
                execScoreComplex(dst, kind, rhs, world, ctx, macroArgs);
                yield null;
            }
            case "storage.access" -> {
                ResourceId ns = (ResourceId) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                StorageOpKind kind = StorageOpKind.values()[((Expr.Const) args.get(2)).asInt()];
                NbtValueExpr valExpr = (NbtValueExpr) ((Expr.Const) args.get(3)).value();
                double scale = ((Expr.Const) args.get(4)).asDouble();
                execStorageAccess(ns, path, kind, valExpr, scale, world, ctx, macroArgs);
                yield null;
            }
            case "query.block_matches" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                BlockMatcher matcher = (BlockMatcher) ((Expr.Const) args.get(3)).value();
                yield world.matchesBlock(bx, by, bz, matcher);
            }
            case "query.block_matches_dynamic" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                String rawMatcher = String.valueOf(evalExpr(args.get(3), world, ctx, macroArgs));
                yield world.matchesBlock(bx, by, bz, BlockMatcher.parse(rawMatcher));
            }
            case "query.entity_count" -> {
                SelectorPlan sel = (SelectorPlan) ((Expr.Const) args.get(0)).value();
                yield world.selectEntities(sel, ctx.executor, ctx.x, ctx.y, ctx.z, false).size();
            }
            case "query.predicate_eval" -> {
                ResourceId predId = (ResourceId) ((Expr.Const) args.get(0)).value();
                PredExpr pred = pack.predicate(predId);
                yield pred != null && evalPred(pred, world, ctx);
            }
            case "query.items_match_entity" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String slotSpec = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                String itemPred = String.valueOf(evalExpr(args.get(2), world, ctx, macroArgs));
                List<MockEntity> targets = resolveEntitiesForRef(ref, world, ctx);
                int total = 0;
                for (MockEntity e : targets) total += e.countMatchingItems(slotSpec, itemPred);
                yield total;
            }
            case "query.items_match_block" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                String slotSpec = String.valueOf(evalExpr(args.get(3), world, ctx, macroArgs));
                String itemPred = String.valueOf(evalExpr(args.get(4), world, ctx, macroArgs));
                yield world.countBlockItems(bx, by, bz, slotSpec, itemPred);
            }
            case "query.chunk_loaded" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                yield world.isLoaded(bx, by, bz);
            }
            case "visual.particle", "visual.playsound", "visual.tellraw", "visual.title",
                 "visual.stopsound", "visual.say", "visual.me", "visual.msg", "visual.teammsg" -> {
                String rawText = String.valueOf(((Expr.Const) args.get(1)).value());
                int[] res = recordOpaque(rawText, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            // === VANILLA COMMAND COVERAGE ===
            case "query.facing_pos_yaw", "query.facing_pos_pitch" -> {
                int anchorBit = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                double tx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double ty = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double tz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                float[] yp = MockWorld.computeFacingAngles(ctx.executor, ctx.x, ctx.y, ctx.z, anchorBit, tx, ty, tz);
                yield desc.name().endsWith("_yaw") ? yp[0] : yp[1];
            }
            case "query.facing_entity_yaw", "query.facing_entity_pitch" -> {
                int srcAnchor = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                MockEntity tgt = (MockEntity) evalExpr(args.get(1), world, ctx, macroArgs);
                int tgtAnchor = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                if (tgt == null) yield desc.name().endsWith("_yaw") ? ctx.yaw : ctx.pitch;
                double ty = tgt.y() + (tgtAnchor == AnchorKind.EYES.flagBit() ? tgt.eyeHeight() : 0.0);
                float[] yp = MockWorld.computeFacingAngles(ctx.executor, ctx.x, ctx.y, ctx.z, srcAnchor, tgt.x(), ty, tgt.z());
                yield desc.name().endsWith("_yaw") ? yp[0] : yp[1];
            }
            case "query.has_chunk" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                yield world.isLoaded(bx, 0.0, bz);
            }
            case "query.heightmap_y" -> {
                int ord = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                yield world.getHeightmapY(ord, bx, bz);
            }
            case "query.biome_matches" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                String biome = String.valueOf(((Expr.Const) args.get(3)).value());
                yield world.matchesBiome(bx, by, bz, biome);
            }
            case "query.blocks_match" -> {
                double x1 = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double y1 = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double z1 = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double x2 = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                double y2 = toDouble(evalExpr(args.get(4), world, ctx, macroArgs));
                double z2 = toDouble(evalExpr(args.get(5), world, ctx, macroArgs));
                double dx = toDouble(evalExpr(args.get(6), world, ctx, macroArgs));
                double dy = toDouble(evalExpr(args.get(7), world, ctx, macroArgs));
                double dz = toDouble(evalExpr(args.get(8), world, ctx, macroArgs));
                boolean masked = toBool(evalExpr(args.get(9), world, ctx, macroArgs));
                yield world.checkBlocksRegion(x1, y1, z1, x2, y2, z2, dx, dy, dz, masked);
            }
            case "query.block_data_exists" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                CompiledPath p = (CompiledPath) ((Expr.Const) args.get(3)).value();
                NbtValue.NbtCompound cmp = world.getBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
                yield cmp != null && (p.isEmpty() || MockWorld.readPath(cmp, p) != null);
            }
            case "entity.teleport_entity" -> {
                EntityRef srcRef = (EntityRef) ((Expr.Const) args.get(0)).value();
                EntityRef dstRef = (EntityRef) ((Expr.Const) args.get(1)).value();
                List<MockEntity> srcs = resolveEntitiesForRefWithMacro(srcRef, world, ctx, macroArgs);
                MockEntity dst = resolveSingleEntity(dstRef, world, ctx, macroArgs);
                if (!srcs.isEmpty() && dst != null) {
                    for (MockEntity s : srcs) {
                        s.setPos(dst.x(), dst.y(), dst.z());
                        s.setRot(dst.yaw(), dst.pitch());
                        s.markDirtySync();
                    }
                    if (ctx.callback != null) ctx.callback.onResult(true, srcs.size());
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "entity.teleport_facing" -> {
                EntityRef srcRef = (EntityRef) ((Expr.Const) args.get(0)).value();
                double tx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double ty = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double tz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                boolean isEnt = toBool(evalExpr(args.get(4), world, ctx, macroArgs));
                EntityRef faceRef = (EntityRef) ((Expr.Const) args.get(5)).value();
                int faceAnchor = toInt(evalExpr(args.get(6), world, ctx, macroArgs));
                double fx = toDouble(evalExpr(args.get(7), world, ctx, macroArgs));
                double fy = toDouble(evalExpr(args.get(8), world, ctx, macroArgs));
                double fz = toDouble(evalExpr(args.get(9), world, ctx, macroArgs));
                List<MockEntity> srcs = resolveEntitiesForRefWithMacro(srcRef, world, ctx, macroArgs);
                if (isEnt) {
                    MockEntity fe = resolveSingleEntity(faceRef, world, ctx, macroArgs);
                    if (fe == null) {
                        if (ctx.callback != null) ctx.callback.onResult(false, 0);
                        yield null;
                    }
                    fx = fe.x();
                    fy = fe.y() + (faceAnchor == AnchorKind.EYES.flagBit() ? fe.eyeHeight() : 0.0);
                    fz = fe.z();
                }
                if (!srcs.isEmpty()) {
                    for (MockEntity s : srcs) {
                        s.setPos(tx, ty, tz);
                        float[] yp = MockWorld.computeFacingAngles(s, tx, ty, tz, ctx.anchor.flagBit(), fx, fy, fz);
                        s.setRot(yp[0], yp[1]);
                        s.markDirtySync();
                    }
                    if (ctx.callback != null) ctx.callback.onResult(true, srcs.size());
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "entity.rotate_facing" -> {
                EntityRef srcRef = (EntityRef) ((Expr.Const) args.get(0)).value();
                boolean isEnt = toBool(evalExpr(args.get(1), world, ctx, macroArgs));
                EntityRef faceRef = (EntityRef) ((Expr.Const) args.get(2)).value();
                int faceAnchor = toInt(evalExpr(args.get(3), world, ctx, macroArgs));
                double fx = toDouble(evalExpr(args.get(4), world, ctx, macroArgs));
                double fy = toDouble(evalExpr(args.get(5), world, ctx, macroArgs));
                double fz = toDouble(evalExpr(args.get(6), world, ctx, macroArgs));
                MockEntity target = resolveSingleEntity(srcRef, world, ctx, macroArgs);
                if (isEnt) {
                    MockEntity fe = resolveSingleEntity(faceRef, world, ctx, macroArgs);
                    if (fe == null) {
                        if (ctx.callback != null) ctx.callback.onResult(false, 0);
                        yield null;
                    }
                    fx = fe.x();
                    fy = fe.y() + (faceAnchor == AnchorKind.EYES.flagBit() ? fe.eyeHeight() : 0.0);
                    fz = fe.z();
                }
                if (target != null) {
                    float[] yp = MockWorld.computeFacingAngles(target, target.x(), target.y(), target.z(),
                            ctx.anchor.flagBit(), fx, fy, fz);
                    target.setRot(yp[0], yp[1]);
                    target.markDirtySync();
                    if (ctx.callback != null) ctx.callback.onResult(true, 1);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "score.reset_all" -> {
                ScoreHolder holder = (ScoreHolder) ((Expr.Const) args.get(0)).value();
                String optObj = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                int count = 0;
                if (holder instanceof ScoreHolder.Named n && "*".equals(n.name())) {
                    count = world.resetAllScores("*", optObj);
                } else {
                    List<String> hs = resolveScoreHolders(holder, world, ctx, macroArgs);
                    for (String h : hs) count += world.resetAllScores(h, optObj);
                }
                if (ctx.callback != null) ctx.callback.onResult(count > 0, count);
                yield null;
            }
            case "score.display" -> {
                String rawText = String.valueOf(((Expr.Const) args.get(0)).value());
                int[] res = recordOpaque(rawText, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            case "score.trigger" -> {
                String obj = String.valueOf(evalExpr(args.get(0), world, ctx, macroArgs));
                int mode = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                int val = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                if (ctx.executor == null) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                } else {
                    Integer next = world.triggerScore(ctx.executor.name(), obj, mode, val);
                    if (ctx.callback != null) ctx.callback.onResult(next != null, next != null ? next : 0);
                }
                yield null;
            }
            case "entity.data_get_path" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                boolean hasScale = toBool(evalExpr(args.get(2), world, ctx, macroArgs));
                double scale = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                NbtValue nv = e == null ? null : e.readEntityPath(path);
                if (nv != null) {
                    int res = hasScale ? (int) Math.floor(nv.asDouble() * scale) : nv.dataGetResult(1.0);
                    if (ctx.callback != null) ctx.callback.onResult(true, res);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "entity.data_modify_path" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                StorageOpKind kind = StorageOpKind.values()[toInt(evalExpr(args.get(2), world, ctx, macroArgs))];
                int insertIdx = toInt(evalExpr(args.get(3), world, ctx, macroArgs));
                NbtValueExpr valExpr = (NbtValueExpr) ((Expr.Const) args.get(4)).value();
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                NbtValue nv = evalNbtExpr(valExpr, world, ctx, macroArgs);
                if (e != null && nv != null && !"minecraft:player".equals(e.type())) {
                    boolean ok = MockWorld.writeCompoundPath(e.customData(), path, nv.deepCopy(), kind, insertIdx);
                    if (ok) e.markDirtySync();
                    if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "entity.data_remove_path" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (e != null && !"minecraft:player".equals(e.type())) {
                    boolean ok = MockWorld.removeCompoundPath(e.customData(), path);
                    if (ok) e.markDirtySync();
                    if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "block.data_get" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(3)).value();
                boolean hasScale = toBool(evalExpr(args.get(4), world, ctx, macroArgs));
                double scale = toDouble(evalExpr(args.get(5), world, ctx, macroArgs));
                NbtValue.NbtCompound cmp = world.getBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
                NbtValue nv = cmp == null ? null : (path.isEmpty() ? cmp : MockWorld.readPath(cmp, path));
                if (nv != null) {
                    int res = hasScale ? (int) Math.floor(nv.asDouble() * scale) : nv.dataGetResult(1.0);
                    if (ctx.callback != null) ctx.callback.onResult(true, res);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "block.data_modify" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(3)).value();
                StorageOpKind kind = StorageOpKind.values()[toInt(evalExpr(args.get(4), world, ctx, macroArgs))];
                int insertIdx = toInt(evalExpr(args.get(5), world, ctx, macroArgs));
                NbtValueExpr valExpr = (NbtValueExpr) ((Expr.Const) args.get(6)).value();
                NbtValue nv = evalNbtExpr(valExpr, world, ctx, macroArgs);
                if (nv != null) {
                    NbtValue.NbtCompound cmp = world.getOrCreateBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
                    boolean ok = MockWorld.writeCompoundPath(cmp, path, nv.deepCopy(), kind, insertIdx);
                    if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "block.data_remove" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(3)).value();
                NbtValue.NbtCompound cmp = world.getBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
                boolean ok = cmp != null && MockWorld.removeCompoundPath(cmp, path);
                if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                yield null;
            }
            case "item.entity_op" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                int opMode = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                String slot = String.valueOf(evalExpr(args.get(3), world, ctx, macroArgs));
                String itemSpec = String.valueOf(evalExpr(args.get(4), world, ctx, macroArgs));
                String rawCmd = String.valueOf(((Expr.Const) args.get(6)).value());
                if (opMode == 0 && !itemSpec.isEmpty()) {
                    List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                    String baseItem = itemSpec.contains("[") ? itemSpec.substring(0, itemSpec.indexOf('[')) : itemSpec;
                    for (MockEntity e : targets) e.setItemSlot(slot, baseItem);
                    if (ctx.callback != null) ctx.callback.onResult(!targets.isEmpty(), targets.size());
                } else {
                    int[] res = recordOpaque(rawCmd, world, ctx);
                    if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                }
                yield null;
            }
            case "item.block_op" -> {
                String rawCmd = String.valueOf(((Expr.Const) args.get(1)).value());
                int[] res = recordOpaque(rawCmd, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            case "entity.effect_give" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String effId = String.valueOf(evalExpr(args.get(2), world, ctx, macroArgs));
                int sec = toInt(evalExpr(args.get(3), world, ctx, macroArgs));
                int amp = toInt(evalExpr(args.get(4), world, ctx, macroArgs));
                boolean hide = toBool(evalExpr(args.get(5), world, ctx, macroArgs));
                int ticks = sec == -2 ? 600 : (sec == -1 ? -1 : sec * 20);
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                int count = 0;
                for (MockEntity e : targets) if (e.addEffect(effId, ticks, amp, hide)) count++;
                if (ctx.callback != null) ctx.callback.onResult(count > 0, count);
                yield null;
            }
            case "entity.effect_clear" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String effId = String.valueOf(evalExpr(args.get(2), world, ctx, macroArgs));
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                int count = 0;
                for (MockEntity e : targets) if (e.removeEffect(effId)) count++;
                if (ctx.callback != null) ctx.callback.onResult(count > 0, count);
                yield null;
            }
            case "entity.attribute_op" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String attrId = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                int mode = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                String modId = String.valueOf(evalExpr(args.get(3), world, ctx, macroArgs));
                double val = toDouble(evalExpr(args.get(4), world, ctx, macroArgs));
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (e == null) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                    yield null;
                }
                switch (mode) {
                    case 0 -> { if (ctx.callback != null) ctx.callback.onResult(true, (int) (e.getAttributeValue(attrId) * val)); }
                    case 1 -> { if (ctx.callback != null) ctx.callback.onResult(true, (int) (e.getAttributeBase(attrId) * val)); }
                    case 2 -> { e.setAttributeBase(attrId, val); if (ctx.callback != null) ctx.callback.onResult(true, 1); }
                    case 3 -> { e.resetAttributeBase(attrId); if (ctx.callback != null) ctx.callback.onResult(true, 1); }
                    case 4, 5, 6 -> {
                        boolean ok = e.addAttributeModifier(attrId, modId, val, mode - 4);
                        if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                    }
                    case 7 -> {
                        boolean ok = e.removeAttributeModifier(attrId, modId);
                        if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                    }
                    case 8 -> {
                        Double mv = e.getAttributeModifierValue(attrId, modId);
                        if (ctx.callback != null) ctx.callback.onResult(mv != null, mv != null ? (int) (mv * val) : 0);
                    }
                    default -> { if (ctx.callback != null) ctx.callback.onResult(false, 0); }
                }
                yield null;
            }
            case "world.schedule_function" -> {
                ResourceId id = (ResourceId) ((Expr.Const) args.get(0)).value();
                boolean isTag = toBool(evalExpr(args.get(1), world, ctx, macroArgs));
                int delay = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                boolean replace = toBool(evalExpr(args.get(3), world, ctx, macroArgs));
                long trig = world.scheduleFunction(id, isTag, delay, replace);
                if (ctx.callback != null) ctx.callback.onResult(trig >= 0, trig >= 0 ? (int) trig : 0);
                yield null;
            }
            case "world.schedule_clear" -> {
                ResourceId id = (ResourceId) ((Expr.Const) args.get(0)).value();
                boolean isTag = toBool(evalExpr(args.get(1), world, ctx, macroArgs));
                int n = world.scheduleClear(id, isTag);
                if (ctx.callback != null) ctx.callback.onResult(n > 0, n);
                yield null;
            }
            case "world.setblock" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                String spec = String.valueOf(evalExpr(args.get(3), world, ctx, macroArgs));
                int mode = toInt(evalExpr(args.get(4), world, ctx, macroArgs));
                boolean ok = world.setBlockWithMode(bx, by, bz, spec, mode);
                if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
                yield null;
            }
            case "world.fill" -> {
                String rawCmd = String.valueOf(((Expr.Const) args.get(2)).value());
                int[] res = recordOpaque(rawCmd, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            case "world.clone" -> {
                String rawCmd = String.valueOf(((Expr.Const) args.get(0)).value());
                int[] res = recordOpaque(rawCmd, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            case "world.random" -> {
                int min = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                int max = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                boolean hasMin = toBool(evalExpr(args.get(2), world, ctx, macroArgs));
                boolean hasMax = toBool(evalExpr(args.get(3), world, ctx, macroArgs));
                String seqId = String.valueOf(evalExpr(args.get(4), world, ctx, macroArgs));
                Integer r = world.nextRandom(min, max, hasMin, hasMax, seqId);
                if (ctx.callback != null) ctx.callback.onResult(r != null, r != null ? r : 0);
                yield null;
            }
            case "world.summon" -> {
                ResourceId typeId = (ResourceId) ((Expr.Const) args.get(0)).value();
                double sx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double sy = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double sz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                String nbtStr = String.valueOf(evalExpr(args.get(4), world, ctx, macroArgs));
                MockEntity spawned = world.spawnEntity(typeId.toString(), "summoned_" + world.allEntities().size(), sx, sy, sz);
                if (nbtStr != null && !nbtStr.isEmpty()) {
                    NbtValue parsed = NbtValue.parseSnbt(nbtStr);
                    if (parsed instanceof NbtValue.NbtCompound cmp) {
                        if (cmp.get("Tags") instanceof NbtValue.NbtList tl) {
                            for (NbtValue tv : tl.elements()) world.addEntityTag(spawned, tv.asString());
                        }
                        spawned.customData().mergeFrom(cmp);
                    }
                }
                if (ctx.callback != null) ctx.callback.onResult(true, 1);
                yield null;
            }
            case "player.advancement_revoke" -> {
                String rawCmd = String.valueOf(((Expr.Const) args.get(4)).value());
                int[] res = recordOpaque(rawCmd, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            case "player.clear_items" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String itemPred = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                int maxCount = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                int total = 0;
                for (MockEntity e : targets) total += e.clearMatchingItems(itemPred, maxCount);
                if (ctx.callback != null) ctx.callback.onResult(total > 0, total);
                yield null;
            }
            case "player.give_item" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String itemSpec = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                String baseItem = itemSpec.contains("[") ? itemSpec.substring(0, itemSpec.indexOf('[')) : itemSpec;
                for (MockEntity e : targets) e.setItemSlot("inventory.0", baseItem);
                if (ctx.callback != null) ctx.callback.onResult(!targets.isEmpty(), targets.size());
                yield null;
            }
            case "entity.damage" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                float amt = (float) toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                if (e != null && !e.invulnerable()) {
                    e.setHealth(Math.max(0.0f, e.health() - amt));
                    if (e.health() <= 0.0f) e.setAlive(false);
                    if (ctx.callback != null) ctx.callback.onResult(true, 1);
                } else if (ctx.callback != null) {
                    ctx.callback.onResult(false, 0);
                }
                yield null;
            }
            case "player.xp" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                int mode = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                int amt = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                if (mode >= 4) {
                    MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                    if (e != null) {
                        int r = mode == 4 ? e.xpPoints() : e.xpLevels();
                        if (ctx.callback != null) ctx.callback.onResult(true, r);
                    } else if (ctx.callback != null) {
                        ctx.callback.onResult(false, 0);
                    }
                } else {
                    List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                    for (MockEntity e : targets) {
                        switch (mode) {
                            case 0 -> e.addXpPoints(amt);
                            case 1 -> e.addXpLevels(amt);
                            case 2 -> e.setXpPoints(amt);
                            case 3 -> e.setXpLevels(amt);
                        }
                    }
                    if (ctx.callback != null) ctx.callback.onResult(!targets.isEmpty(), targets.size());
                }
                yield null;
            }
            case "player.gamemode" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                int gm = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                int changed = 0;
                for (MockEntity e : targets) {
                    if (e.gameMode() != gm) { e.setGameMode(gm); changed++; }
                }
                if (ctx.callback != null) ctx.callback.onResult(changed > 0, changed);
                yield null;
            }
            case "entity.ride" -> {
                EntityRef targetRef = (EntityRef) ((Expr.Const) args.get(0)).value();
                boolean isMount = toBool(evalExpr(args.get(2), world, ctx, macroArgs));
                EntityRef vehRef = (EntityRef) ((Expr.Const) args.get(3)).value();
                MockEntity target = resolveSingleEntity(targetRef, world, ctx, macroArgs);
                if (target == null) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                    yield null;
                }
                if (isMount) {
                    MockEntity veh = resolveSingleEntity(vehRef, world, ctx, macroArgs);
                    if (veh != null && veh != target) {
                        target.setVehicle(veh);
                        veh.addPassenger(target);
                        if (ctx.callback != null) ctx.callback.onResult(true, 1);
                    } else if (ctx.callback != null) {
                        ctx.callback.onResult(false, 0);
                    }
                } else {
                    int vid = target.vehicleId();
                    if (vid >= 0) {
                        MockEntity oldVeh = world.entityById(vid);
                        if (oldVeh != null) oldVeh.removePassenger(target.id());
                        target.setVehicle(null);
                        if (ctx.callback != null) ctx.callback.onResult(true, 1);
                    } else if (ctx.callback != null) {
                        ctx.callback.onResult(false, 0);
                    }
                }
                yield null;
            }
            case "world.bossbar" -> {
                int code = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                ResourceId id = (ResourceId) ((Expr.Const) args.get(1)).value();
                int iv = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                String rawCmd = String.valueOf(((Expr.Const) args.get(3)).value());
                if (code == 99) {
                    int[] res = recordOpaque(rawCmd, world, ctx);
                    if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                } else {
                    int[] bar = world.getOrCreateBossbar(id);
                    switch (code) {
                        case 0 -> { if (ctx.callback != null) ctx.callback.onResult(true, bar[0]); }
                        case 1 -> { if (ctx.callback != null) ctx.callback.onResult(true, bar[1]); }
                        case 2 -> { if (ctx.callback != null) ctx.callback.onResult(true, bar[2]); }
                        case 3 -> { if (ctx.callback != null) ctx.callback.onResult(true, 0); }
                        case 10 -> { bar[0] = iv; if (ctx.callback != null) ctx.callback.onResult(true, iv); }
                        case 11 -> { bar[1] = Math.max(1, iv); if (ctx.callback != null) ctx.callback.onResult(true, bar[1]); }
                        case 12 -> { bar[2] = iv != 0 ? 1 : 0; if (ctx.callback != null) ctx.callback.onResult(true, 1); }
                        default -> { if (ctx.callback != null) ctx.callback.onResult(false, 0); }
                    }
                }
                yield null;
            }
            case "score.team" -> {
                int code = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                String teamName = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                ScoreHolder holder = (ScoreHolder) ((Expr.Const) args.get(2)).value();
                String rawCmd = String.valueOf(((Expr.Const) args.get(3)).value());
                if (code == 0) {
                    List<String> ms = resolveScoreHolders(holder, world, ctx, macroArgs);
                    int n = world.joinTeam(teamName, ms);
                    if (ctx.callback != null) ctx.callback.onResult(n > 0, n);
                } else if (code == 1) {
                    List<String> ms = resolveScoreHolders(holder, world, ctx, macroArgs);
                    int n = world.leaveTeam(ms);
                    if (ctx.callback != null) ctx.callback.onResult(n > 0, n);
                } else if (code == 2) {
                    int n = world.emptyTeam(teamName);
                    if (ctx.callback != null) ctx.callback.onResult(n > 0, n);
                } else {
                    int[] res = recordOpaque(rawCmd, world, ctx);
                    if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                }
                yield null;
            }
            case "entity.enchant" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                String enchId = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                int lvl = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                int count = 0;
                for (MockEntity e : targets) if (e.enchantMainhand(enchId, lvl)) count++;
                if (ctx.callback != null) ctx.callback.onResult(count > 0, count);
                yield null;
            }
            case "world.time_query" -> {
                int kind = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                int res = world.queryTime(kind);
                if (ctx.callback != null) ctx.callback.onResult(true, res);
                yield null;
            }
            case "macro.template_line" -> {
                String expanded = String.valueOf(((Expr.Const) args.get(0)).value());
                for (var e : macroArgs.entrySet()) {
                    expanded = expanded.replace("$(" + e.getKey() + ")", formatMacroArg(e.getValue()));
                }
                IrFunction single = dynamicParser.parseFunction(ResourceId.of("mcfjit", "macro_line"), expanded, pack.objectiveKinds());
                // Refund the 1 quota already charged for the outer template_line if inner body charges 1
                frame.remainingQuota++;
                frame.commandsExecuted--;
                execRegion(single.body(), world, ctx, Map.of(), frame);
                yield null;
            }
            case "world.opaque" -> {
                String rawText = String.valueOf(((Expr.Const) args.get(0)).value());
                int[] res = recordOpaque(rawText, world, ctx);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
                yield null;
            }
            // === PREDICATE IR V2 ===
            case "query.predicate_eval_inline" -> {
                String json = String.valueOf(evalExpr(args.get(0), world, ctx, macroArgs));
                yield world.evalInlinePredicateFallback(json, ctx.executor);
            }
            case "pred.day_time" -> {
                long period = ((Number) ((Expr.Const) args.get(0)).value()).longValue();
                long dt = world.dayTime();
                yield (int) (period > 0L ? (dt % period) : dt);
            }
            case "pred.weather_raining" -> world.isRaining();
            case "pred.weather_thundering" -> world.isThundering();
            case "pred.random_chance" -> {
                float chance = (float) toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                yield world.nextRandomFloat() < chance;
            }
            case "query.dim_coord_scale" -> {
                String fromDim = String.valueOf(evalExpr(args.get(0), world, ctx, macroArgs));
                String toDim = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                yield MockWorld.dimensionCoordScale(fromDim, toDim);
            }
            case "query.entity_dim" -> {
                MockEntity ent = (MockEntity) evalExpr(args.get(0), world, ctx, macroArgs);
                yield ent != null ? ent.dimension() : ctx.dimension;
            }
            case "query.anchor_eye_offset" -> {
                int anchorBit = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                yield (anchorBit == AnchorKind.EYES.flagBit() && ctx.executor != null) ? ctx.executor.eyeHeight() : 0.0;
            }
            case "pred.round_scaled" -> {
                int v = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                float s = (float) toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                yield Math.round(v * s);
            }
            case "pred.biome_matches" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                List<String> specs = (List<String>) ((Expr.Const) args.get(3)).value();
                yield world.matchesBiomes(bx, by, bz, specs);
            }
            case "pred.block_matches" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                var spec = (com.mcfjit.ir.parser.PredicateLowerer.BlockSetSpec) ((Expr.Const) args.get(3)).value();
                yield world.matchesBlockSet(bx, by, bz, spec);
            }
            case "pred.light_level" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                yield world.getLightLevel(bx, by, bz);
            }
            case "pred.can_see_sky" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                yield world.canSeeSky(bx, by, bz);
            }
            case "pred.is_smokey" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                boolean exp = toBool(evalExpr(args.get(3), world, ctx, macroArgs));
                yield world.isSmokey(bx, by, bz, exp);
            }
            case "pred.entity_type" -> {
                var spec = (com.mcfjit.ir.parser.PredicateLowerer.EntityTypeSpec) ((Expr.Const) args.get(0)).value();
                yield world.matchesEntityTypeSpec(ctx.executor, spec);
            }
            case "pred.entity_flags" -> {
                int req = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                int exp = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                yield MockWorld.matchesEntityFlags(ctx.executor, req, exp);
            }
            case "pred.entity_nbt" -> {
                String snbt = String.valueOf(evalExpr(args.get(0), world, ctx, macroArgs));
                yield MockWorld.matchesEntityNbt(ctx.executor, snbt);
            }
            case "pred.entity_distance" -> {
                var spec = (com.mcfjit.ir.parser.PredicateLowerer.DistanceSpec) ((Expr.Const) args.get(0)).value();
                yield ctx.executor != null && spec.matches(ctx.x, ctx.y, ctx.z, ctx.executor.x(), ctx.executor.y(), ctx.executor.z());
            }
            case "pred.player_gamemode" -> {
                int mask = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                yield MockWorld.matchesPlayerGamemode(ctx.executor, mask);
            }
            case "pred.entity_effects" -> {
                List<String> ids = (List<String>) ((Expr.Const) args.get(0)).value();
                yield MockWorld.matchesEntityEffects(ctx.executor, ids);
            }
            default -> throw new UnsupportedOperationException("No interpreter handler for intrinsic: " + desc.name());
        };
    }

    private static int[] recordOpaque(String rawText, MockWorld world, MutableCtx ctx) {
        MockWorld.OpaqueRecord rec = new MockWorld.OpaqueRecord(
                rawText,
                ctx.executor != null ? ctx.executor.name() : null,
                ctx.x, ctx.y, ctx.z,
                ctx.yaw, ctx.pitch,
                ctx.dimension,
                ctx.anchor
        );
        return world.recordOpaque(rec);
    }

    private void execScoreComplex(
            ScoreSlot dst, ScoreArithKind kind, Expr rhs,
            MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs
    ) {
        List<String> dstHolders = resolveScoreHolders(dst.holder(), world, ctx, macroArgs);
        if (dstHolders.isEmpty()) {
            if (ctx.callback != null) ctx.callback.onResult(false, 0);
            return;
        }
        String obj = dst.objective();
        boolean anySuccess = false;
        int lastVal = 0;
        for (String h : dstHolders) {
            switch (kind) {
                case GET -> {
                    Integer v = world.getScoreRaw(h, obj);
                    if (v != null) { anySuccess = true; lastVal = v; }
                }
                case ENABLE -> { world.enableTrigger(h, obj); anySuccess = true; lastVal = 1; }
                case RESET -> { world.resetScore(h, obj); anySuccess = true; lastVal = 1; }
                case SET, ASSIGN -> {
                    int v = toInt(evalExpr(rhs, world, ctx, macroArgs));
                    world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case ADD -> {
                    int v = world.getScore(h, obj) + toInt(evalExpr(rhs, world, ctx, macroArgs));
                    world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case SUB -> {
                    int v = world.getScore(h, obj) - toInt(evalExpr(rhs, world, ctx, macroArgs));
                    world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case MUL -> {
                    int v = world.getScore(h, obj) * toInt(evalExpr(rhs, world, ctx, macroArgs));
                    world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case DIV -> {
                    int r = toInt(evalExpr(rhs, world, ctx, macroArgs));
                    if (r != 0) {
                        int v = Math.floorDiv(world.getScore(h, obj), r);
                        world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                    }
                }
                case MOD -> {
                    int r = toInt(evalExpr(rhs, world, ctx, macroArgs));
                    if (r != 0) {
                        int v = Math.floorMod(world.getScore(h, obj), r);
                        world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                    }
                }
                case MIN -> {
                    int v = Math.min(world.getScore(h, obj), toInt(evalExpr(rhs, world, ctx, macroArgs)));
                    world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case MAX -> {
                    int v = Math.max(world.getScore(h, obj), toInt(evalExpr(rhs, world, ctx, macroArgs)));
                    world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                }
                case SWAP -> {
                    if (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
                        List<String> shs = resolveScoreHolders(sr.slot().holder(), world, ctx, macroArgs);
                        if (!shs.isEmpty()) {
                            String sh = shs.get(0);
                            int a = world.getScore(h, obj);
                            int b = world.getScore(sh, sr.slot().objective());
                            world.setScore(h, obj, b);
                            world.setScore(sh, sr.slot().objective(), a);
                            anySuccess = true; lastVal = b;
                        }
                    }
                }
            }
        }
        if (ctx.callback != null) ctx.callback.onResult(anySuccess, anySuccess ? lastVal : 0);
    }

    private void execStorageAccess(
            ResourceId ns, CompiledPath path, StorageOpKind kind, NbtValueExpr valExpr, double scale,
            MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs
    ) {
        if (kind == StorageOpKind.GET) {
            NbtValue val = world.getStoragePath(ns, path);
            if (val != null) {
                if (ctx.callback != null) ctx.callback.onResult(true, val.dataGetResult(scale));
            } else if (ctx.callback != null) {
                ctx.callback.onResult(false, 0);
            }
            return;
        }
        if (kind == StorageOpKind.REMOVE) {
            boolean removed = world.modifyStoragePath(ns, path, StorageOpKind.REMOVE, null);
            if (ctx.callback != null) ctx.callback.onResult(removed, removed ? 1 : 0);
            return;
        }
        NbtValue val = evalNbtExpr(valExpr, world, ctx, macroArgs);
        if (val == null) {
            if (ctx.callback != null) ctx.callback.onResult(false, 0);
            return;
        }
        boolean ok = world.modifyStoragePath(ns, path, kind, val, kind == StorageOpKind.INSERT ? (int) scale : 0);
        if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
    }

    private void commitStoreSink(StateLoc sink, NumericType numType, double scale, int val, MockWorld world, MutableCtx ctx) {
        switch (sink) {
            case StateLoc.Score st -> {
                for (String h : resolveScoreHolders(st.slot().holder(), world, ctx, Map.of())) {
                    world.setScore(h, st.slot().objective(), val);
                }
            }
            case StateLoc.Storage st -> world.setStoragePath(st.ns(), st.path(), numType.boxScaled(val, scale));
            case StateLoc.EntityField ef -> {
                MockEntity e = resolveSingleEntity(ef.entity(), world, ctx, Map.of());
                if (e != null) {
                    e.writeFieldUnchecked(ef.field(), numType.boxScaled(val, scale));
                    e.markDirtySync();
                }
            }
            case StateLoc.EntityPath ep -> {
                MockEntity e = resolveSingleEntity(ep.entity(), world, ctx, Map.of());
                if (e != null) {
                    e.customData().put(ep.path().rawPath(), numType.boxScaled(val, scale));
                    e.markDirtySync();
                }
            }
            case StateLoc.BlockPath bp -> {
                int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
                NbtValue.NbtCompound cmp = world.getOrCreateBlockData(bpos[0], bpos[1], bpos[2]);
                MockWorld.writeCompoundPath(cmp, bp.path(), numType.boxScaled(val, scale), StorageOpKind.SET, 0);
            }
            case StateLoc.Bossbar bb -> {
                int[] bar = world.getOrCreateBossbar(bb.id());
                if (bb.isMax()) bar[1] = Math.max(1, val);
                else bar[0] = val;
            }
            default -> {}
        }
    }

    // ---- Unified Expression Evaluator ----

    private int evalCondCount(Expr cond, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        if (cond instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
            return evalCondCount(u.operand(), world, ctx, macroArgs) == 0 ? 1 : 0;
        }
        if (cond instanceof Expr.Query q && q.type() == ValueType.INT) {
            return toInt(evalExpr(q, world, ctx, macroArgs));
        }
        Object v = evalExpr(cond, world, ctx, macroArgs);
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof Number n) return Math.max(0, n.intValue());
        return v != null ? 1 : 0;
    }

    private Object evalExpr(Expr expr, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (expr) {
            case Expr.Const c -> (c.value() instanceof NbtValue nv) ? nv.deepCopy() : c.value();
            case Expr.Load ld -> evalLoad(ld.loc(), world, ctx, macroArgs);
            case Expr.HasState hs -> evalHasState(hs.loc(), world, ctx, macroArgs);
            case Expr.MacroArg ma -> macroArgs.get(ma.paramName());
            case Expr.Unary u -> {
                Object v = evalExpr(u.operand(), world, ctx, macroArgs);
                yield switch (u.op()) {
                    case NOT -> !toBool(v);
                    case NEG -> u.type() == ValueType.DOUBLE ? -toDouble(v)
                            : (u.type() == ValueType.FLOAT ? (float) -toDouble(v) : -toInt(v));
                    case FLOOR -> Math.floor(toDouble(v));
                    case IS_NULL -> v == null;
                    case NOT_NULL -> v != null;
                    case TO_INT -> toInt(v);
                    case TO_DOUBLE -> toDouble(v);
                    case TO_FLOAT -> (float) toDouble(v);
                    case SCALE -> toDouble(v) * u.factor();
                };
            }
            case Expr.Binary b -> {
                if (b.op() == Expr.BinaryOp.AND) {
                    yield toBool(evalExpr(b.lhs(), world, ctx, macroArgs))
                            && toBool(evalExpr(b.rhs(), world, ctx, macroArgs));
                }
                if (b.op() == Expr.BinaryOp.OR) {
                    yield toBool(evalExpr(b.lhs(), world, ctx, macroArgs))
                            || toBool(evalExpr(b.rhs(), world, ctx, macroArgs));
                }
                Object lv = evalExpr(b.lhs(), world, ctx, macroArgs);
                Object rv = evalExpr(b.rhs(), world, ctx, macroArgs);
                // === PREDICATE IR V2 ===
                if (b.op().isComparison()) {
                    if (b.lhs().type() == ValueType.STRING || b.rhs().type() == ValueType.STRING) {
                        boolean eq = Objects.equals(String.valueOf(lv), String.valueOf(rv));
                        yield b.op() == Expr.BinaryOp.NE ? !eq : eq;
                    }
                    if (b.lhs().type() == ValueType.DOUBLE || b.rhs().type() == ValueType.DOUBLE) {
                        double dx = toDouble(lv), dy = toDouble(rv);
                        yield switch (b.op()) {
                            case EQ -> dx == dy;
                            case NE -> dx != dy;
                            case LT -> dx < dy;
                            case LE -> dx <= dy;
                            case GT -> dx > dy;
                            case GE -> dx >= dy;
                            default -> false;
                        };
                    }
                    if (b.lhs().type() == ValueType.FLOAT || b.rhs().type() == ValueType.FLOAT) {
                        float fx = (float) toDouble(lv), fy = (float) toDouble(rv);
                        yield switch (b.op()) {
                            case EQ -> fx == fy;
                            case NE -> fx != fy;
                            case LT -> fx < fy;
                            case LE -> fx <= fy;
                            case GT -> fx > fy;
                            case GE -> fx >= fy;
                            default -> false;
                        };
                    }
                }
                if (b.op() == Expr.BinaryOp.EQ) {
                    yield toInt(lv) == toInt(rv);
                }
                if (b.op() == Expr.BinaryOp.NE) {
                    yield toInt(lv) != toInt(rv);
                }
                if (b.type() == ValueType.DOUBLE) {
                    double x = toDouble(lv), y = toDouble(rv);
                    yield switch (b.op()) {
                        case ADD -> x + y;
                        case SUB -> x - y;
                        case MUL -> x * y;
                        case MIN -> Math.min(x, y);
                        case MAX -> Math.max(x, y);
                        default -> x + y;
                    };
                }
                if (b.type() == ValueType.FLOAT) {
                    float x = (float) toDouble(lv), y = (float) toDouble(rv);
                    yield switch (b.op()) {
                        case ADD -> x + y;
                        case SUB -> x - y;
                        case MUL -> x * y;
                        default -> x + y;
                    };
                }
                int x = toInt(lv), y = toInt(rv);
                yield switch (b.op()) {
                    case ADD -> x + y;
                    case SUB -> x - y;
                    case MUL -> x * y;
                    case FLOOR_DIV -> y == 0 ? 0 : Math.floorDiv(x, y);
                    case FLOOR_MOD -> y == 0 ? 0 : Math.floorMod(x, y);
                    case MIN -> Math.min(x, y);
                    case MAX -> Math.max(x, y);
                    case BIT_AND -> x & y;
                    case BIT_OR -> x | y;
                    case LT -> x < y;
                    case LE -> x <= y;
                    case GT -> x > y;
                    case GE -> x >= y;
                    default -> 0;
                };
            }
            case Expr.InRange ir -> ir.range().matches(toInt(evalExpr(ir.value(), world, ctx, macroArgs)));
            case Expr.LocalDir ld -> {
                float yaw = (float) toDouble(evalExpr(ld.yaw(), world, ctx, macroArgs));
                float pitch = (float) toDouble(evalExpr(ld.pitch(), world, ctx, macroArgs));
                double lx = toDouble(evalExpr(ld.lx(), world, ctx, macroArgs));
                double ly = toDouble(evalExpr(ld.ly(), world, ctx, macroArgs));
                double lz = toDouble(evalExpr(ld.lz(), world, ctx, macroArgs));
                yield CoordExpr.computeLocalDelta(yaw, pitch, lx, ly, lz)[ld.axis()];
            }
            case Expr.Vec3 v -> new double[]{
                    toDouble(evalExpr(v.x(), world, ctx, macroArgs)),
                    toDouble(evalExpr(v.y(), world, ctx, macroArgs)),
                    toDouble(evalExpr(v.z(), world, ctx, macroArgs))
            };
            case Expr.NbtTemplate nt -> evalNbtExpr(nt.template(), world, ctx, macroArgs);
            case Expr.Query q -> execIntrinsic(q.desc(), q.args(), world, ctx, macroArgs, null);
        };
    }

    private Object evalLoad(StateLoc loc, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (loc) {
            case StateLoc.Local l -> ctx.locals.get(l.id());
            case StateLoc.Ctx c -> switch (c.slot()) {
                case EXECUTOR -> ctx.executor;
                case X -> ctx.x;
                case Y -> ctx.y;
                case Z -> ctx.z;
                case YAW -> ctx.yaw;
                case PITCH -> ctx.pitch;
                case DIM -> ctx.dimension;
                case ANCHOR, FLAGS -> ctx.anchor.flagBit();
            };
            case StateLoc.Score s -> {
                List<String> hs = resolveScoreHolders(s.slot().holder(), world, ctx, macroArgs);
                yield hs.isEmpty() ? 0 : world.getScore(hs.get(0), s.slot().objective());
            }
            case StateLoc.Storage st -> {
                NbtValue nv = world.getStoragePath(st.ns(), st.path());
                yield nv == null ? null : nv.deepCopy();
            }
            case StateLoc.EntityField ef -> {
                MockEntity e = resolveSingleEntity(ef.entity(), world, ctx, macroArgs);
                if (e == null) yield ef.valueType() == ValueType.FLOAT ? 0.0f : 0.0;
                yield switch (ef.field()) {
                    case POS_X -> e.x();
                    case POS_Y -> e.y();
                    case POS_Z -> e.z();
                    case ROT_YAW -> e.yaw();
                    case ROT_PITCH -> e.pitch();
                    default -> e.readFieldNumeric(ef.field());
                };
            }
            case StateLoc.EntityTag et -> {
                MockEntity e = resolveSingleEntity(et.entity(), world, ctx, macroArgs);
                yield e != null && e.hasTag(et.tag());
            }
            case StateLoc.EntityPath ep -> {
                MockEntity e = resolveSingleEntity(ep.entity(), world, ctx, macroArgs);
                yield e == null ? null : e.readEntityPath(ep.path());
            }
            case StateLoc.Block ignored -> null;
            case StateLoc.BlockPath bp -> {
                int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
                NbtValue.NbtCompound cmp = world.getBlockData(bpos[0], bpos[1], bpos[2]);
                yield cmp == null ? null : MockWorld.readPath(cmp, bp.path());
            }
            case StateLoc.Bossbar bb -> {
                int[] bar = world.getBossbar(bb.id());
                yield bar == null ? 0 : (bb.isMax() ? bar[1] : bar[0]);
            }
        };
    }

    private boolean evalHasState(StateLoc loc, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (loc) {
            case StateLoc.Score s -> {
                List<String> hs = resolveScoreHolders(s.slot().holder(), world, ctx, macroArgs);
                yield !hs.isEmpty() && world.getScoreRaw(hs.get(0), s.slot().objective()) != null;
            }
            case StateLoc.Storage st -> world.storagePathExists(st.ns(), st.path());
            case StateLoc.EntityPath ep -> {
                MockEntity e = resolveSingleEntity(ep.entity(), world, ctx, macroArgs);
                yield e != null && e.readEntityPath(ep.path()) != null;
            }
            case StateLoc.BlockPath bp -> {
                int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
                NbtValue.NbtCompound cmp = world.getBlockData(bpos[0], bpos[1], bpos[2]);
                yield cmp != null && MockWorld.readPath(cmp, bp.path()) != null;
            }
            case StateLoc.Local l -> ctx.locals.get(l.id()) != null;
            default -> true;
        };
    }

    private boolean evalPred(PredExpr pred, MockWorld world, MutableCtx ctx) {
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
                MockEntity e = ctx.executor;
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
            List<String> argNames,
            List<Expr> argExprs,
            ResourceId storageNs,
            CompiledPath storagePath,
            EntityRef entityTarget,
            CompiledPath entityPath,
            CoordExpr blockPos,
            CompiledPath blockPath,
            MockWorld world,
            MutableCtx ctx,
            Map<String, Object> callerArgs
    ) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (storageNs != null) {
            NbtValue raw = world.getStoragePath(storageNs, storagePath == null ? CompiledPath.ROOT : storagePath);
            if (raw instanceof NbtValue.NbtCompound cmp) {
                for (var e : cmp.entries().entrySet()) out.put(e.getKey(), nbtToJavaArg(e.getValue()));
            }
        }
        if (entityTarget != null) {
            MockEntity ent = resolveSingleEntity(entityTarget, world, ctx, callerArgs);
            if (ent != null) {
                NbtValue raw = (entityPath == null || entityPath.isEmpty())
                        ? ent.customData()
                        : ent.readEntityPath(entityPath);
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) out.put(e.getKey(), nbtToJavaArg(e.getValue()));
                }
            }
        }
        if (blockPos != null) {
            int[] bpos = evalCoordBlockPos(blockPos, ctx);
            NbtValue.NbtCompound bcmp = world.getBlockData(bpos[0], bpos[1], bpos[2]);
            if (bcmp != null) {
                NbtValue raw = (blockPath == null || blockPath.isEmpty()) ? bcmp : MockWorld.readPath(bcmp, blockPath);
                if (raw instanceof NbtValue.NbtCompound cmp) {
                    for (var e : cmp.entries().entrySet()) out.put(e.getKey(), nbtToJavaArg(e.getValue()));
                }
            }
        }
        for (int i = 0; i < argNames.size() && i < argExprs.size(); i++) {
            out.put(argNames.get(i), evalExpr(argExprs.get(i), world, ctx, callerArgs));
        }
        return out;
    }

    private static int[] evalCoordBlockPos(CoordExpr pos, MutableCtx ctx) {
        double bx = pos.x().kind() == CoordExpr.CoordKind.RELATIVE ? ctx.x + pos.x().value() : pos.x().value();
        double by = pos.y().kind() == CoordExpr.CoordKind.RELATIVE ? ctx.y + pos.y().value() : pos.y().value();
        double bz = pos.z().kind() == CoordExpr.CoordKind.RELATIVE ? ctx.z + pos.z().value() : pos.z().value();
        return new int[]{(int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz)};
    }

    private List<MockEntity> resolveEntitiesForRefWithMacro(EntityRef ref, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        if (ref instanceof EntityRef.MacroEntity) {
            MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
            return e == null ? List.of() : List.of(e);
        }
        return resolveEntitiesForRef(ref, world, ctx);
    }

    private NbtValue evalNbtExpr(NbtValueExpr expr, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (expr) {
            case NbtValueExpr.Literal l -> l.value().deepCopy();
            case NbtValueExpr.FromStorage fs -> {
                NbtValue v = world.getStoragePath(fs.ns(), fs.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.FromEntity fe -> {
                MockEntity e = resolveSingleEntity(fe.target(), world, ctx, macroArgs);
                if (e == null) yield null;
                NbtValue v = e.readEntityPath(fe.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.FromBlock fb -> {
                int[] bpos = evalCoordBlockPos(fb.pos(), ctx);
                NbtValue.NbtCompound cmp = world.getBlockData(bpos[0], bpos[1], bpos[2]);
                if (cmp == null) yield null;
                NbtValue v = fb.path().isEmpty() ? cmp : MockWorld.readPath(cmp, fb.path());
                yield v == null ? null : v.deepCopy();
            }
            case NbtValueExpr.StringSlice ss -> {
                NbtValue src = evalNbtExpr(ss.source(), world, ctx, macroArgs);
                Integer startOpt = ss.start() == null ? null : toInt(evalExpr(ss.start(), world, ctx, macroArgs));
                Integer endOpt = ss.end() == null ? null : toInt(evalExpr(ss.end(), world, ctx, macroArgs));
                yield MockWorld.sliceNbtString(src, startOpt, endOpt);
            }
            case NbtValueExpr.MacroParam mp -> {
                Object raw = macroArgs.get(mp.paramName());
                if (mp.numericHint() != null && raw != null) {
                    yield mp.numericHint().boxScaled(1, toDouble(raw));
                }
                yield toNbtValue(raw);
            }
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

    private List<String> resolveScoreHolders(ScoreHolder holder, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (holder) {
            case ScoreHolder.Named n -> List.of(n.name());
            case ScoreHolder.SelfEntity ignored -> ctx.executor != null ? List.of(ctx.executor.name()) : List.of();
            case ScoreHolder.Selected sel -> world.selectEntities(sel.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, true)
                    .stream().map(MockEntity::name).toList();
            case ScoreHolder.MacroHolder mh -> List.of(String.valueOf(macroArgs.get(mh.paramName())));
        };
    }

    private MockEntity resolveSingleEntity(EntityRef ref, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (ref) {
            case EntityRef.Self ignored -> ctx.executor;
            case EntityRef.EntityLocal el -> (MockEntity) ctx.locals.get(el.localIndex());
            case EntityRef.SingleSelector ss -> {
                List<MockEntity> list = world.selectEntities(ss.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, false);
                yield list.isEmpty() ? null : list.get(0);
            }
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

    private List<MockEntity> resolveEntitiesForRef(EntityRef ref, MockWorld world, MutableCtx ctx) {
        return switch (ref) {
            case EntityRef.Self ignored -> ctx.executor != null ? List.of(ctx.executor) : List.of();
            case EntityRef.EntityLocal el -> {
                MockEntity e = (MockEntity) ctx.locals.get(el.localIndex());
                yield e != null ? List.of(e) : List.of();
            }
            case EntityRef.SingleSelector ss -> world.selectEntities(ss.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, true);
            case EntityRef.MacroEntity ignored -> List.of();
        };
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

    private static NbtValue toNbtValue(Object v) {
        if (v == null) return new NbtValue.NbtString("");
        if (v instanceof NbtValue nv) return nv.deepCopy();
        if (v instanceof Integer i) return new NbtValue.NbtInt(i);
        if (v instanceof Long l) return new NbtValue.NbtLong(l);
        if (v instanceof Double d) return new NbtValue.NbtDouble(d);
        if (v instanceof Float f) return new NbtValue.NbtFloat(f);
        if (v instanceof Boolean b) return NbtValue.NbtByte.of(b);
        return new NbtValue.NbtString(String.valueOf(v));
    }

    private static int toInt(Object v) {
        if (v == null) return 0;
        if (v instanceof Number n) return n.intValue();
        if (v instanceof Boolean b) return b ? 1 : 0;
        if (v instanceof NbtValue nv) return nv.asInt();
        return Integer.parseInt(String.valueOf(v));
    }

    private static double toDouble(Object v) {
        if (v == null) return 0.0;
        if (v instanceof Number n) return n.doubleValue();
        if (v instanceof Boolean b) return b ? 1.0 : 0.0;
        if (v instanceof NbtValue nv) return nv.asDouble();
        return Double.parseDouble(String.valueOf(v));
    }

    private static boolean toBool(Object v) {
        if (v == null) return false;
        if (v instanceof Boolean b) return b;
        if (v instanceof Number n) return n.intValue() != 0;
        return Boolean.parseBoolean(String.valueOf(v));
    }
}
