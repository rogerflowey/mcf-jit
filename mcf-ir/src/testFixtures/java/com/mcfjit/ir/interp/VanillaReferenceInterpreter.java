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
    public interface ResultCallback {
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
        MockWorld level;
        AnchorKind anchor;
        ResultCallback callback;
        boolean insideReturnRun;
        final Map<Integer, Object> locals;

        MutableCtx(MockEntity executor, double x, double y, double z, float yaw, float pitch,
                   MockWorld level, AnchorKind anchor, ResultCallback callback, Map<Integer, Object> locals) {
            this(executor, x, y, z, yaw, pitch, level, anchor, callback, false, locals);
        }

        MutableCtx(MockEntity executor, double x, double y, double z, float yaw, float pitch,
                   MockWorld level, AnchorKind anchor, ResultCallback callback, boolean insideReturnRun,
                   Map<Integer, Object> locals) {
            this.executor = executor;
            this.x = x; this.y = y; this.z = z;
            this.yaw = yaw; this.pitch = pitch;
            this.level = level;
            this.anchor = anchor;
            this.callback = callback;
            this.insideReturnRun = insideReturnRun;
            this.locals = locals;
        }

        MutableCtx copyWithNewLocals(ResultCallback cb) {
            return new MutableCtx(executor, x, y, z, yaw, pitch, level, anchor, cb, false, new HashMap<>());
        }

        MutableCtx copySharingLocals(ResultCallback cb) {
            return new MutableCtx(executor, x, y, z, yaw, pitch, level, anchor, cb, this.insideReturnRun, this.locals);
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
        return execute(fnId, world, executor, x, y, z, yaw, pitch, AnchorKind.FEET, Map.of(), config);
    }

    public ExecResult execute(
            ResourceId fnId,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            AnchorKind anchor,
            Map<String, Object> macroArgs,
            ExecConfig config
    ) {
        ExecFrame frame = new ExecFrame(config.maxCommandChainLength(), config.maxCommandForkCount());
        MutableCtx rootCtx = new MutableCtx(executor, x, y, z, yaw, pitch, world, anchor, null, new HashMap<>());
        invokeFunction(fnId, world, rootCtx, macroArgs == null ? Map.of() : macroArgs, frame);
        int forksConsumed = Math.max(0, config.maxCommandForkCount() - frame.remainingForks);
        return new ExecResult(frame.hasReturned, frame.returnSuccess, frame.returnValue, frame.commandsExecuted, forksConsumed);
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
        MockWorld startLevel = (dimension == null || dimension.isEmpty() || dimension.equals(world.dimensionId()))
                ? world : world.inDimension(dimension);
        return execute(fnId, startLevel, executor, x, y, z, yaw, pitch, anchor, macroArgs, config);
    }

    public ExecResult executeInlineRegion(
            Region body,
            MockWorld world,
            MockEntity executor,
            double x, double y, double z,
            float yaw, float pitch,
            AnchorKind anchor,
            Map<String, Object> macroArgs,
            ExecConfig config,
            ResultCallback callback
    ) {
        ExecFrame frame = new ExecFrame(config.maxCommandChainLength(), config.maxCommandForkCount());
        MutableCtx rootCtx = new MutableCtx(executor, x, y, z, yaw, pitch, world, anchor, callback, new HashMap<>());
        execRegion(body, world, rootCtx, macroArgs == null ? Map.of() : macroArgs, frame);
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
            execOp(op, ctx.level, ctx, macroArgs, frame);
        }
    }

    private void execOp(IrOp op, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs, ExecFrame frame) {
        world = ctx.level;
        if (op instanceof IrOp.If g) {
            if (g.countsQuota() && !consumeQuota(frame)) return;
            int count;
            boolean matched;
            if (g.cond() instanceof Expr.Query q && q.desc().equals(OpRegistry.BLOCKS_MATCH)) {
                // P1-35 contract: >= 0 is match (including 0 for all-air masked), -1 mismatch, <= -2 error
                count = toInt(evalExpr(g.cond(), world, ctx, macroArgs));
                matched = count >= 0;
            } else {
                count = evalCondCount(g.cond(), world, ctx, macroArgs);
                matched = count > 0;
            }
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
            }
            // Non-terminal `execute if/unless ... run ...` returning false produces an empty fork in
            // MC 1.20.3+ BuildContexts.execute and does NOT fire outer store callbacks (only FallthroughTask in return run).
        } else if (op instanceof IrOp.Switch sw) {
            if (!consumeQuota(frame)) return;
            int val = toInt(evalExpr(sw.scrutinee(), world, ctx, macroArgs));
            Region chosen = null;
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
            if (chosen != null) {
                execRegion(chosen, world, ctx, macroArgs, frame);
            } else if (!sw.defaultBody().isEmpty()) {
                execRegion(sw.defaultBody(), world, ctx, macroArgs, frame);
            }
        } else if (op instanceof IrOp.Loop l) {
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
        } else if (op instanceof IrOp.LoopControl lc) {
            if (lc.countsQuota() && !consumeQuota(frame)) return;
            frame.loopSignal = lc.kind() == IrOp.ControlKind.CONTINUE ? LoopSignal.CONTINUE : LoopSignal.BREAK;
        } else if (op instanceof IrOp.Return r) {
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
                runCtx.insideReturnRun = true;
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
        } else if (op instanceof IrOp.ForEachEntity f) {
            // Vanilla always snapshots entity list before iterating!
            List<MockEntity> entities = f.relation() != null
                    ? world.resolveEntityRelation(ctx.executor, f.relation(), true)
                    : world.selectEntities(f.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, true);
            if (entities.isEmpty()) {
                // MC 1.20.3+ BuildContexts.execute: 0-entity fork drops all sources without invoking store callbacks.
                return;
            }
            MockEntity savedExec = ctx.executor;
            double sx = ctx.x, sy = ctx.y, sz = ctx.z;
            float syaw = ctx.yaw, spitch = ctx.pitch;
            MockWorld slevel = ctx.level;
            AnchorKind sanch = ctx.anchor;
            for (MockEntity e : entities) {
                if (frame.hasReturned || frame.remainingQuota <= 0 || frame.remainingForks <= 0) break;
                frame.remainingForks--;
                ctx.executor = savedExec;
                ctx.x = sx; ctx.y = sy; ctx.z = sz;
                ctx.yaw = syaw; ctx.pitch = spitch;
                ctx.level = slevel;
                ctx.anchor = sanch;
                ctx.locals.put(f.elemLocal(), e);
                execRegion(f.body(), ctx.level, ctx, macroArgs, frame);
            }
            ctx.executor = savedExec;
            ctx.x = sx; ctx.y = sy; ctx.z = sz;
            ctx.yaw = syaw; ctx.pitch = spitch;
            ctx.level = slevel;
            ctx.anchor = sanch;
        } else if (op instanceof IrOp.CaptureResult cr) {
            ResultCallback outer = ctx.callback;
            MockWorld boundLevel = ctx.level;
            ResultCallback chained = (success, result) -> {
                if (cr.mode() == StoreMode.COUNT_SUCCESS) {
                    if (success && cr.sink() instanceof StateLoc.Local l) {
                        int prev = ctx.locals.get(l.id()) instanceof Integer iv ? iv : 0;
                        ctx.locals.put(l.id(), prev + 1);
                    }
                } else {
                    int valToStore = (cr.mode() == StoreMode.SUCCESS) ? (success ? 1 : 0) : result;
                    commitStoreSink(cr.sink(), cr.numericType(), cr.scale(), valToStore, boundLevel, ctx);
                }
                if (outer != null) outer.onResult(success, result);
            };
            execRegion(cr.body(), ctx.level, ctx.copySharingLocals(chained), macroArgs, frame);
        } else if (op instanceof IrOp.WriteState ws) {
            if (ws.countsQuota() && !consumeQuota(frame)) return;
            execWriteState(ws, world, ctx, macroArgs);
        } else if (op instanceof IrOp.Call call) {
            if (!consumeQuota(frame)) return;
            Callee target = call.target();
            if (target instanceof Callee.Direct d) {
                invokeFunction(d.target(), world, ctx, Map.of(), frame);
                clearFrameReturn(frame);
            } else if (target instanceof Callee.Tag tag) {
                invokeTagTargets(pack.tagTargets(tag.tagId()), world, ctx, Map.of(), frame);
            } else if (target instanceof Callee.TagMacro tm) {
                Map<String, Object> callArgs = resolveMacroCallArgs(
                        tm.boundArgNames(), call.args(),
                        tm.argStorageNs(), tm.argStoragePath(),
                        tm.argEntityTarget(), tm.argEntityPath(),
                        tm.argBlockPos(), tm.argBlockPath(),
                        world, ctx, macroArgs);
                invokeTagTargets(pack.tagTargets(tm.tagId()), world, ctx, callArgs, frame);
            } else if (target instanceof Callee.ParamMacro pm) {
                Map<String, Object> callArgs = resolveMacroCallArgs(
                        pm.boundArgNames(), call.args(),
                        pm.argStorageNs(), pm.argStoragePath(),
                        pm.argEntityTarget(), pm.argEntityPath(),
                        null, null,
                        world, ctx, macroArgs);
                invokeFunction(pm.target(), world, ctx, callArgs, frame);
                clearFrameReturn(frame);
            } else if (target instanceof Callee.DynamicMacro dm) {
                Map<String, Object> callArgs = resolveMacroCallArgs(
                        dm.inlineArgNames(), call.args(),
                        dm.argStorageNs(), dm.argStoragePath(),
                        dm.argEntityTarget(), dm.argEntityPath(),
                        null, null,
                        world, ctx, macroArgs);
                invokeFunction(dm.target(), world, ctx, callArgs, frame);
                clearFrameReturn(frame);
            } else if (target instanceof Callee.DynamicTarget dt) {
                List<String> callerParamNames = List.copyOf(macroArgs.keySet());
                Object[] callerArgArr = new Object[callerParamNames.size()];
                for (int i = 0; i < callerParamNames.size(); i++) {
                    callerArgArr[i] = macroArgs.get(callerParamNames.get(i));
                }
                ResourceIdTemplate.ResolvedTarget rt = dt.targetTemplate().resolveStrictTarget(
                        callerArgArr, null, callerParamNames, v -> v == null ? "" : String.valueOf(v));
                if (rt != null) {
                    ResourceId targetId = ResourceId.parse(rt.resourceId());
                    Map<String, Object> callArgs = dt.hasMacroArgs()
                            ? resolveMacroCallArgs(
                                    dt.boundArgNames(), call.args(),
                                    dt.argStorageNs(), dt.argStoragePath(),
                                    dt.argEntityTarget(), dt.argEntityPath(),
                                    dt.argBlockPos(), dt.argBlockPath(),
                                    world, ctx, macroArgs)
                            : Map.of();
                    if (rt.isTag()) {
                        invokeTagTargets(pack.tagTargets(targetId), world, ctx, callArgs, frame);
                    } else {
                        invokeFunction(targetId, world, ctx, callArgs, frame);
                        clearFrameReturn(frame);
                    }
                }
            }
        } else if (op instanceof IrOp.Intrinsic intr) {
            if (intr.desc().countsQuota() && !consumeQuota(frame)) return;
            Object res = execIntrinsic(intr.desc(), intr.args(), world, ctx, macroArgs, frame);
            if (intr.dstLocal() >= 0) {
                ctx.locals.put(intr.dstLocal(), res);
            }
        }
    }

    private void invokeTagTargets(
            List<ResourceId> targets,
            MockWorld world,
            MutableCtx ctx,
            Map<String, Object> callArgs,
            ExecFrame frame
    ) {
        if (ctx.insideReturnRun) {
            // Vanilla FunctionCommand.queueFunctionsAsReturn: first returning tag member
            // immediately discards remaining members and returns its value!
            boolean[] returned = {false};
            MutableCtx retCtx = ctx.copySharingLocals((succ, val) -> {
                returned[0] = true;
                if (ctx.callback != null) ctx.callback.onResult(succ, val);
            });
            retCtx.insideReturnRun = false;
            for (ResourceId t : targets) {
                if (frame.remainingQuota <= 0 || returned[0]) break;
                invokeFunction(t, world, retCtx, callArgs, frame);
                clearFrameReturn(frame);
            }
        } else if (targets.size() <= 1 || ctx.callback == null) {
            for (ResourceId t : targets) {
                if (frame.remainingQuota <= 0) break;
                invokeFunction(t, world, ctx, callArgs, frame);
                clearFrameReturn(frame);
            }
        } else {
            // Vanilla FunctionCommand$1Accumulator semantics (P1-31):
            // defer callback until all tag targets complete, summing return values and OR-ing success.
            boolean[] anyRet = {false};
            boolean[] anySucc = {false};
            int[] sumVal = {0};
            MutableCtx accCtx = ctx.copySharingLocals((succ, val) -> {
                anyRet[0] = true;
                anySucc[0] |= succ;
                sumVal[0] += val;
            });
            for (ResourceId t : targets) {
                if (frame.remainingQuota <= 0) break;
                invokeFunction(t, world, accCtx, callArgs, frame);
                clearFrameReturn(frame);
            }
            if (anyRet[0]) {
                ctx.callback.onResult(anySucc[0], sumVal[0]);
            }
        }
    }

    private void execWriteState(IrOp.WriteState ws, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        world = ctx.level;
        StateLoc target = ws.target();
        if (target instanceof StateLoc.Score s) {
            List<String> holders = resolveScoreHolders(s.slot().holder(), world, ctx, macroArgs);
            if (holders.isEmpty() || !world.isObjectiveWritable(s.slot().objective())) {
                if (ctx.callback != null) ctx.callback.onResult(false, 0);
                return;
            }
            if (ws.ensurePresentSrc() != null) {
                ScoreSlot src = ws.ensurePresentSrc();
                if (!world.isObjectiveMissing(src.objective())) {
                    for (String h : resolveScoreHolders(src.holder(), world, ctx, macroArgs)) {
                        if (!world.hasScore(h, src.objective())) {
                            world.setScore(h, src.objective(), 0);
                        }
                    }
                }
            }
            int iv = toInt(evalExpr(ws.value(), world, ctx, macroArgs));
            for (String h : holders) {
                world.setScore(h, s.slot().objective(), iv);
            }
            if (ctx.callback != null) ctx.callback.onResult(true, iv);
            return;
        }
        Object val = evalExpr(ws.value(), world, ctx, macroArgs);
        if (target instanceof StateLoc.Local l) {
            ctx.locals.put(l.id(), val);
        } else if (target instanceof StateLoc.Ctx c) {
            switch (c.slot()) {
                case EXECUTOR -> ctx.executor = (MockEntity) val;
                case X -> ctx.x = toDouble(val);
                case Y -> ctx.y = toDouble(val);
                case Z -> ctx.z = toDouble(val);
                case YAW -> ctx.yaw = (float) toDouble(val);
                case PITCH -> ctx.pitch = (float) toDouble(val);
                case DIM -> ctx.level = (MockWorld) val;
                case ANCHOR, FLAGS -> ctx.anchor = AnchorKind.fromFlagBit(toInt(val));
            }
        } else if (target instanceof StateLoc.Storage st) {
            NbtValue nv = toNbtValue(val);
            boolean ok = world.modifyStoragePath(st.ns(), st.path(), StorageOpKind.SET, nv);
            if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
        } else if (target instanceof StateLoc.EntityField ef) {
            MockEntity ent = resolveSingleEntity(ef.entity(), world, ctx, macroArgs);
            boolean changed = ent != null && ent.writeFieldUnchecked(ef.field(), val);
            if (ctx.callback != null) ctx.callback.onResult(changed, changed ? 1 : 0);
        } else if (target instanceof StateLoc.EntityTag et) {
            boolean add = toBool(val);
            List<MockEntity> targets = resolveEntitiesForRef(et.entity(), world, ctx);
            int changed = 0;
            for (MockEntity e : targets) {
                boolean ok = add ? world.addEntityTag(e, et.tag()) : world.removeEntityTag(e, et.tag());
                if (ok) changed++;
            }
            if (ctx.callback != null) ctx.callback.onResult(changed > 0, changed);
        } else if (target instanceof StateLoc.EntityPath ep) {
            MockEntity ent = resolveSingleEntity(ep.entity(), world, ctx, macroArgs);
            if (ent != null) {
                ent.customData().put(ep.path().rawPath(), toNbtValue(val));
                if (ctx.callback != null) ctx.callback.onResult(true, 1);
            } else if (ctx.callback != null) {
                ctx.callback.onResult(false, 0);
            }
        } else if (target instanceof StateLoc.Block) {
            if (ctx.callback != null) ctx.callback.onResult(true, 1);
        } else if (target instanceof StateLoc.BlockPath bp) {
            int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
            NbtValue.NbtCompound cmp = world.getOrCreateBlockData(bpos[0], bpos[1], bpos[2]);
            boolean ok = MockWorld.writeCompoundPath(cmp, bp.path(), toNbtValue(val), StorageOpKind.SET, 0);
            if (ctx.callback != null) ctx.callback.onResult(ok, ok ? 1 : 0);
        } else if (target instanceof StateLoc.Bossbar bb) {
            int[] bar = world.getOrCreateBossbar(bb.id());
            int iv = toInt(val);
            if (bb.isMax()) bar[1] = Math.max(1, iv);
            else bar[0] = iv;
            if (ctx.callback != null) ctx.callback.onResult(true, iv);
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
        world = ctx.level;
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
                List<MockEntity> targets = resolveEntitiesForRefWithMacro(ref, world, ctx, macroArgs);
                if (!targets.isEmpty()) {
                    for (MockEntity target : targets) {
                        target.setPos(tx, ty, tz);
                        if (hasRot) target.setRot(tyaw, tpitch);
                        target.markDirtySync();
                    }
                    if (ctx.callback != null) ctx.callback.onResult(true, targets.size());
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
            case "score.ensure_present" -> {
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                if (args.size() >= 2 && args.get(1) instanceof Expr.Const cd && cd.value() instanceof ScoreSlot dstGuard) {
                    if (!world.isObjectiveWritable(dstGuard.objective())
                            || resolveScoreHolders(dstGuard.holder(), world, ctx, macroArgs).isEmpty()) {
                        yield null;
                    }
                }
                if (!world.isObjectiveMissing(slot.objective())) {
                    for (String h : resolveScoreHolders(slot.holder(), world, ctx, macroArgs)) {
                        if (!world.hasScore(h, slot.objective())) {
                            world.setScore(h, slot.objective(), 0);
                        }
                    }
                }
                yield null;
            }
            case "score.div", "score.mod" -> {
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) args.get(0)).value();
                List<String> hs = resolveScoreHolders(slot.holder(), world, ctx, macroArgs);
                if (hs.isEmpty() || !world.isObjectiveWritable(slot.objective())) {
                    if (ctx.callback != null) ctx.callback.onResult(false, 0);
                    yield null;
                }
                if (args.size() >= 2 && args.get(1) instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sc) {
                    ScoreSlot srcSlot = sc.slot();
                    if (!srcSlot.equals(slot) && !world.isObjectiveMissing(srcSlot.objective())) {
                        for (String h : resolveScoreHolders(srcSlot.holder(), world, ctx, macroArgs)) {
                            if (!world.hasScore(h, srcSlot.objective())) {
                                world.setScore(h, srcSlot.objective(), 0);
                            }
                        }
                    }
                }
                int r = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                if (r == 0) {
                    for (String h : hs) {
                        if (!world.hasScore(h, slot.objective())) {
                            world.setScore(h, slot.objective(), 0);
                        }
                    }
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
            case "query.score_matches_check" -> {
                ScoreHolder holder = (ScoreHolder) ((Expr.Const) args.get(0)).value();
                String obj = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                ScoreRange range = (ScoreRange) ((Expr.Const) args.get(2)).value();
                String key = resolveSingleScoreKey(holder, world, ctx);
                if (key == null || world.isObjectiveMissing(obj)) yield -1;
                Integer val = world.getScoreRaw(key, obj);
                if (val == null) yield 0;
                yield range.matches(val) ? 1 : 0;
            }
            case "query.score_compare_check" -> {
                ScoreHolder lh = (ScoreHolder) ((Expr.Const) args.get(0)).value();
                String lo = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                int cmpOrd = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                ScoreHolder rh = (ScoreHolder) ((Expr.Const) args.get(3)).value();
                String ro = String.valueOf(evalExpr(args.get(4), world, ctx, macroArgs));
                String lk = resolveSingleScoreKey(lh, world, ctx);
                if (lk == null || world.isObjectiveMissing(lo)) yield -1;
                String rk = resolveSingleScoreKey(rh, world, ctx);
                if (rk == null || world.isObjectiveMissing(ro)) yield -1;
                Integer lv = world.getScoreRaw(lk, lo);
                Integer rv = world.getScoreRaw(rk, ro);
                if (lv == null || rv == null) yield 0;
                CompareOp[] ops = CompareOp.values();
                if (cmpOrd < 0 || cmpOrd >= ops.length) yield -1;
                boolean ok = switch (ops[cmpOrd]) {
                    case EQ -> lv.intValue() == rv.intValue();
                    case LT -> lv < rv;
                    case LE -> lv <= rv;
                    case GT -> lv > rv;
                    case GE -> lv >= rv;
                };
                yield ok ? 1 : 0;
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
                yield world != null && world.isLoaded(bx, by, bz);
            }
            case "query.level_chunk_loaded" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                yield lvl != null && lvl.isLoaded(bx, by, bz);
            }
            case "query.pos_loaded" -> {
                double bx = toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                yield world != null && world.isLoaded(bx, by, bz);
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
                if (!world.isLoaded(bx, by, bz)) yield -1;
                NbtValue.NbtCompound cmp = world.getBlockData((int) Math.floor(bx), (int) Math.floor(by), (int) Math.floor(bz));
                if (cmp == null) yield -1;
                yield (p.isEmpty() || MockWorld.readPath(cmp, p) != null) ? 1 : 0;
            }
            case "storage.data_count" -> {
                ResourceId ns = (ResourceId) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                yield world.countStoragePath(ns, path);
            }
            case "entity.data_count" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                yield e == null ? 0 : e.countEntityPath(path);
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
            case "entity.data_get_path" -> {
                EntityRef ref = (EntityRef) ((Expr.Const) args.get(0)).value();
                CompiledPath path = (CompiledPath) ((Expr.Const) args.get(1)).value();
                boolean hasScale = toBool(evalExpr(args.get(2), world, ctx, macroArgs));
                double scale = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
                NbtValue nv = e == null ? null : e.readEntityPath(path);
                if (nv != null && (!hasScale || nv.isNumeric())) {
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
                    boolean ok = e.modifyEntityPath(path, nv, kind, insertIdx);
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
                if (nv != null && (!hasScale || nv.isNumeric())) {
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
            case "vanilla.annotated_cmd" -> {
                String rawText = String.valueOf(((Expr.Const) args.get(0)).value());
                int[] res = world.executeAnnotatedCommand(
                        ctx.executor, ctx.x, ctx.y, ctx.z, ctx.yaw, ctx.pitch,
                        world.dimensionId(), ctx.anchor, rawText);
                if (ctx.callback != null) ctx.callback.onResult(res[0] != 0, res[1]);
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
            case "query.resolve_level" -> {
                String dimStr = String.valueOf(evalExpr(args.get(0), world, ctx, macroArgs));
                yield world != null ? world.resolveDimension(dimStr) : null;
            }
            case "query.dim_coord_scale" -> {
                MockWorld fromLvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                MockWorld toLvl = (MockWorld) evalExpr(args.get(1), world, ctx, macroArgs);
                yield MockWorld.dimensionCoordScale(fromLvl, toLvl);
            }
            case "query.entity_level" -> {
                MockEntity ent = (MockEntity) evalExpr(args.get(0), world, ctx, macroArgs);
                if (ent != null && world != null) {
                    MockWorld resolved = world.resolveDimension(ent.dimension());
                    yield resolved != null ? resolved : world;
                }
                yield world;
            }
            case "query.level_matches_dim" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                String expectedDim = String.valueOf(evalExpr(args.get(1), world, ctx, macroArgs));
                yield lvl != null && expectedDim.equals(lvl.dimensionId());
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
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                Object raw = ((Expr.Const) args.get(4)).value();
                List<String> specs = (raw instanceof PredicateSpecs.BiomeSetSpec bs) ? bs.biomes() : (List<String>) raw;
                yield lvl != null && lvl.matchesBiomes(bx, by, bz, specs);
            }
            case "pred.block_matches" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                var spec = (PredicateSpecs.BlockSetSpec) ((Expr.Const) args.get(4)).value();
                yield lvl != null && lvl.matchesBlockSet(bx, by, bz, spec);
            }
            case "pred.light_level" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                yield lvl == null ? -1 : lvl.getLightLevel(bx, by, bz);
            }
            case "pred.can_see_sky" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                yield lvl != null && lvl.canSeeSky(bx, by, bz);
            }
            case "pred.is_smokey" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                boolean exp = toBool(evalExpr(args.get(4), world, ctx, macroArgs));
                yield lvl != null && lvl.isSmokey(bx, by, bz, exp);
            }
            case "pred.entity_type" -> {
                var spec = (PredicateSpecs.EntityTypeSpec) ((Expr.Const) args.get(0)).value();
                yield world.matchesEntityTypeSpec(ctx.executor, spec);
            }
            case "pred.entity_flags" -> {
                int req = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                int exp = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                yield MockWorld.matchesEntityFlags(ctx.executor, req, exp);
            }
            case "pred.entity_nbt" -> {
                Object raw = evalExpr(args.get(0), world, ctx, macroArgs);
                String snbt = (raw instanceof PredicateSpecs.EntityNbtSpec spec) ? spec.snbt() : String.valueOf(raw);
                yield MockWorld.matchesEntityNbt(ctx.executor, snbt);
            }
            case "pred.entity_distance" -> {
                var spec = (PredicateSpecs.DistanceSpec) ((Expr.Const) args.get(0)).value();
                yield ctx.executor != null && spec.matches(ctx.x, ctx.y, ctx.z, ctx.executor.x(), ctx.executor.y(), ctx.executor.z());
            }
            case "pred.player_gamemode" -> {
                int mask = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                yield MockWorld.matchesPlayerGamemode(ctx.executor, mask);
            }
            case "pred.player_input" -> {
                int req = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                int exp = toInt(evalExpr(args.get(1), world, ctx, macroArgs));
                yield MockWorld.matchesPlayerInput(ctx.executor, req, exp);
            }
            case "pred.entity_effects" -> {
                Object raw = ((Expr.Const) args.get(0)).value();
                List<String> ids = (raw instanceof PredicateSpecs.EffectListSpec es) ? es.effectIds() : (List<String>) raw;
                yield MockWorld.matchesEntityEffects(ctx.executor, ids);
            }
            case "pred.fluid_matches" -> {
                MockWorld lvl = (MockWorld) evalExpr(args.get(0), world, ctx, macroArgs);
                double bx = toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                double by = toDouble(evalExpr(args.get(2), world, ctx, macroArgs));
                double bz = toDouble(evalExpr(args.get(3), world, ctx, macroArgs));
                var spec = (PredicateSpecs.FluidSetSpec) ((Expr.Const) args.get(4)).value();
                yield lvl != null && lvl.matchesFluidSet(bx, by, bz, spec);
            }
            case "pred.entity_team" -> {
                String expected = String.valueOf(evalExpr(args.get(0), world, ctx, macroArgs));
                yield ctx.executor != null && expected.equals(ctx.executor.team());
            }
            case "pred.stepping_on_ready" -> ctx.executor != null && ctx.executor.onGround();
            case "pred.entity_on_pos_x" -> ctx.executor == null ? 0.0 : Math.floor(ctx.executor.x()) + 0.5;
            case "pred.entity_on_pos_y" -> ctx.executor == null ? 0.0 : Math.floor(ctx.executor.y() - 0.20000000298023224) + 0.5;
            case "pred.entity_on_pos_z" -> ctx.executor == null ? 0.0 : Math.floor(ctx.executor.z()) + 0.5;
            case "pred.entity_periodic_tick" -> {
                int period = toInt(evalExpr(args.get(0), world, ctx, macroArgs));
                yield ctx.executor != null && period > 0 && (ctx.executor.tickCount() % period == 0);
            }
            case "pred.entity_has_vehicle" -> ctx.executor != null && ctx.executor.vehicleId() >= 0;
            case "pred.entity_has_passenger" -> ctx.executor != null && !ctx.executor.passengerIds().isEmpty();
            case "pred.entity_has_target" -> ctx.executor != null && ctx.executor.targetId() >= 0;
            case "ctx.eval_parsed_pos" -> {
                float yw = (float) toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                float pt = (float) toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                int anc = toInt(evalExpr(args.get(2), world, ctx, macroArgs));
                Object coordsObj = evalExpr(args.get(3), world, ctx, macroArgs);
                yield MockWorld.evalMockParsedPos(ctx.executor, ctx.x, ctx.y, ctx.z, yw, pt, anc, coordsObj);
            }
            case "ctx.vec3_x" -> {
                double[] v = (double[]) evalExpr(args.get(0), world, ctx, macroArgs);
                yield v != null ? v[0] : 0.0;
            }
            case "ctx.vec3_y" -> {
                double[] v = (double[]) evalExpr(args.get(0), world, ctx, macroArgs);
                yield v != null ? v[1] : 0.0;
            }
            case "ctx.vec3_z" -> {
                double[] v = (double[]) evalExpr(args.get(0), world, ctx, macroArgs);
                yield v != null ? v[2] : 0.0;
            }
            case "ctx.eval_parsed_rot" -> {
                float yw = (float) toDouble(evalExpr(args.get(0), world, ctx, macroArgs));
                float pt = (float) toDouble(evalExpr(args.get(1), world, ctx, macroArgs));
                Object rotObj = evalExpr(args.get(2), world, ctx, macroArgs);
                yield MockWorld.evalMockParsedRot(yw, pt, rotObj);
            }
            case "ctx.rot_yaw" -> {
                float[] r = (float[]) evalExpr(args.get(0), world, ctx, macroArgs);
                yield r != null ? r[0] : 0.0f;
            }
            case "ctx.rot_pitch" -> {
                float[] r = (float[]) evalExpr(args.get(0), world, ctx, macroArgs);
                yield r != null ? r[1] : 0.0f;
            }
            default -> throw new UnsupportedOperationException("No interpreter handler for intrinsic: " + desc.name());
        };
    }

    private static int[] recordOpaque(String rawText, MockWorld world, MutableCtx ctx) {
        MockWorld activeLevel = ctx.level != null ? ctx.level : world;
        MockWorld.OpaqueRecord rec = new MockWorld.OpaqueRecord(
                rawText,
                ctx.executor != null ? ctx.executor.name() : null,
                ctx.x, ctx.y, ctx.z,
                ctx.yaw, ctx.pitch,
                activeLevel.dimensionId(),
                ctx.anchor
        );
        return activeLevel.recordOpaque(rec);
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
        boolean isReadOrMeta = (kind == ScoreArithKind.GET || kind == ScoreArithKind.ENABLE || kind == ScoreArithKind.RESET);
        if (isReadOrMeta ? world.isObjectiveMissing(obj) : !world.isObjectiveWritable(obj)) {
            if (ctx.callback != null) ctx.callback.onResult(false, 0);
            return;
        }
        boolean anySuccess = false;
        int lastVal = 0;
        if (!isReadOrMeta && kind != ScoreArithKind.SET
                && rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) {
            String srcObj = sr.slot().objective();
            if (world.isObjectiveMissing(srcObj)
                    || (kind == ScoreArithKind.SWAP && !world.isObjectiveWritable(srcObj))) {
                if (ctx.callback != null) ctx.callback.onResult(false, 0);
                return;
            }
            List<String> srcHolders = resolveScoreHolders(sr.slot().holder(), world, ctx, macroArgs);
            if (srcHolders.isEmpty()) {
                if (ctx.callback != null) ctx.callback.onResult(false, 0);
                return;
            }
            for (String h : dstHolders) {
                if (!world.hasScore(h, obj)) world.setScore(h, obj, 0);
                for (String sh : srcHolders) {
                    if (!world.hasScore(sh, srcObj)) world.setScore(sh, srcObj, 0);
                    int l = world.getScore(h, obj);
                    int r = world.getScore(sh, srcObj);
                    switch (kind) {
                        case ASSIGN -> { world.setScore(h, obj, r); anySuccess = true; lastVal = r; }
                        case ADD -> { int v = l + r; world.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case SUB -> { int v = l - r; world.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case MUL -> { int v = l * r; world.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case DIV -> {
                            if (r != 0) {
                                int v = Math.floorDiv(l, r);
                                world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                            }
                        }
                        case MOD -> {
                            if (r != 0) {
                                int v = Math.floorMod(l, r);
                                world.setScore(h, obj, v); anySuccess = true; lastVal = v;
                            }
                        }
                        case MIN -> { int v = Math.min(l, r); world.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case MAX -> { int v = Math.max(l, r); world.setScore(h, obj, v); anySuccess = true; lastVal = v; }
                        case SWAP -> {
                            world.setScore(h, obj, r);
                            world.setScore(sh, srcObj, l);
                            anySuccess = true; lastVal = r;
                        }
                        default -> {}
                    }
                }
            }
            if (ctx.callback != null) ctx.callback.onResult(anySuccess, anySuccess ? lastVal : 0);
            return;
        }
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
            if (val != null && (Double.isNaN(scale) || val.isNumeric())) {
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
        if (sink instanceof StateLoc.Score st) {
            for (String h : resolveScoreHolders(st.slot().holder(), world, ctx, Map.of())) {
                world.setScore(h, st.slot().objective(), val);
            }
        } else if (sink instanceof StateLoc.Storage st) {
            world.setStoragePath(st.ns(), st.path(), numType.boxScaled(val, scale));
        } else if (sink instanceof StateLoc.EntityField ef) {
            MockEntity e = resolveSingleEntity(ef.entity(), world, ctx, Map.of());
            if (e != null) {
                e.writeFieldUnchecked(ef.field(), numType.boxScaled(val, scale));
                e.markDirtySync();
            }
        } else if (sink instanceof StateLoc.EntityPath ep) {
            MockEntity e = resolveSingleEntity(ep.entity(), world, ctx, Map.of());
            if (e != null) {
                e.customData().put(ep.path().rawPath(), numType.boxScaled(val, scale));
                e.markDirtySync();
            }
        } else if (sink instanceof StateLoc.BlockPath bp) {
            int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
            NbtValue.NbtCompound cmp = world.getOrCreateBlockData(bpos[0], bpos[1], bpos[2]);
            MockWorld.writeCompoundPath(cmp, bp.path(), numType.boxScaled(val, scale), StorageOpKind.SET, 0);
        } else if (sink instanceof StateLoc.Bossbar bb) {
            int[] bar = world.getOrCreateBossbar(bb.id());
            if (bb.isMax()) bar[1] = Math.max(1, val);
            else bar[0] = val;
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
                    if (b.lhs().type() == ValueType.LEVEL || b.rhs().type() == ValueType.LEVEL
                            || b.lhs().type() == ValueType.ENTITY || b.rhs().type() == ValueType.ENTITY
                            || b.lhs().type() == ValueType.OBJECT || b.rhs().type() == ValueType.OBJECT) {
                        boolean eq = Objects.equals(lv, rv);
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
                if (b.op() == Expr.BinaryOp.EQ) yield toInt(lv) == toInt(rv);
                if (b.op() == Expr.BinaryOp.NE) yield toInt(lv) != toInt(rv);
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
        world = ctx.level;
        return switch (loc) {
            case StateLoc.Local l -> ctx.locals.get(l.id());
            case StateLoc.Ctx c -> switch (c.slot()) {
                case EXECUTOR -> ctx.executor;
                case X -> ctx.x;
                case Y -> ctx.y;
                case Z -> ctx.z;
                case YAW -> ctx.yaw;
                case PITCH -> ctx.pitch;
                case DIM -> ctx.level;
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
        world = ctx.level;
        if (loc instanceof StateLoc.Score s) {
            List<String> hs = resolveScoreHolders(s.slot().holder(), world, ctx, macroArgs);
            return !hs.isEmpty() && world.getScoreRaw(hs.get(0), s.slot().objective()) != null;
        }
        if (loc instanceof StateLoc.Storage st) return world.storagePathExists(st.ns(), st.path());
        if (loc instanceof StateLoc.EntityPath ep) {
            MockEntity e = resolveSingleEntity(ep.entity(), world, ctx, macroArgs);
            return e != null && e.readEntityPath(ep.path()) != null;
        }
        if (loc instanceof StateLoc.BlockPath bp) {
            int[] bpos = evalCoordBlockPos(bp.pos(), ctx);
            NbtValue.NbtCompound cmp = world.getBlockData(bpos[0], bpos[1], bpos[2]);
            return cmp != null && MockWorld.readPath(cmp, bp.path()) != null;
        }
        if (loc instanceof StateLoc.Local l) return ctx.locals.get(l.id()) != null;
        return true;
    }

    private boolean evalPred(PredExpr pred, MockWorld world, MutableCtx ctx) {
        if (pred instanceof PredExpr.RandomChance rc) {
            return rc.probability() >= 1.0 || (rc.probability() > 0.0 && Math.random() < rc.probability());
        }
        if (pred instanceof PredExpr.Inverted inv) return !evalPred(inv.term(), world, ctx);
        if (pred instanceof PredExpr.AllOf a) return a.terms().stream().allMatch(t -> evalPred(t, world, ctx));
        if (pred instanceof PredExpr.AnyOf a) return a.terms().stream().anyMatch(t -> evalPred(t, world, ctx));
        if (pred instanceof PredExpr.ValueCheck vc) {
            List<String> h = resolveScoreHolders(vc.slot().holder(), world, ctx, Map.of());
            if (h.isEmpty()) return false;
            Integer v = world.getScoreRaw(h.get(0), vc.slot().objective());
            return v != null && vc.range().matches(v);
        }
        if (pred instanceof PredExpr.EntityProps ep) {
            MockEntity e = ctx.executor;
            if (e == null || !e.alive()) return false;
            if (ep.entityType() != null && !e.type().equals(ep.entityType())) return false;
            for (String t : ep.requiredTags()) if (!e.hasTag(t)) return false;
            for (String t : ep.excludedTags()) if (e.hasTag(t)) return false;
            if (ep.onGround() != null && e.onGround() != ep.onGround()) return false;
            if (ep.sneaking() != null && e.sneaking() != ep.sneaking()) return false;
            for (var s : ep.scores().entrySet()) {
                Integer v = world.getScoreRaw(e.name(), s.getKey());
                if (v == null || !s.getValue().matches(v)) return false;
            }
            return true;
        }
        return false;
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
        if (ref instanceof EntityRef.MacroEntity me) {
            Object v = macroArgs.get(me.paramName());
            if (v == null) return List.of();
            String targetName = formatMacroArg(v);
            if (targetName.startsWith("@")) {
                try {
                    SelectorPlan sp = SelectorPlan.parse(targetName);
                    return world.selectEntities(sp, ctx.executor, ctx.x, ctx.y, ctx.z, true);
                } catch (IllegalArgumentException ignored) {
                    return List.of();
                }
            }
            MockEntity e = resolveSingleEntity(ref, world, ctx, macroArgs);
            return e == null ? List.of() : List.of(e);
        }
        return resolveEntitiesForRef(ref, world, ctx);
    }

    private NbtValue evalNbtExpr(NbtValueExpr expr, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        if (expr instanceof NbtValueExpr.Literal l) return l.value().deepCopy();
        if (expr instanceof NbtValueExpr.FromStorage fs) {
            NbtValue v = world.getStoragePath(fs.ns(), fs.path());
            return v == null ? null : v.deepCopy();
        }
        if (expr instanceof NbtValueExpr.FromEntity fe) {
            MockEntity e = resolveSingleEntity(fe.target(), world, ctx, macroArgs);
            if (e == null) return null;
            NbtValue v = e.readEntityPath(fe.path());
            return v == null ? null : v.deepCopy();
        }
        if (expr instanceof NbtValueExpr.FromBlock fb) {
            int[] bpos = evalCoordBlockPos(fb.pos(), ctx);
            NbtValue.NbtCompound cmp = world.getBlockData(bpos[0], bpos[1], bpos[2]);
            if (cmp == null) return null;
            NbtValue v = fb.path().isEmpty() ? cmp : MockWorld.readPath(cmp, fb.path());
            return v == null ? null : v.deepCopy();
        }
        if (expr instanceof NbtValueExpr.StringSlice ss) {
            NbtValue src = evalNbtExpr(ss.source(), world, ctx, macroArgs);
            Integer startOpt = ss.start() == null ? null : toInt(evalExpr(ss.start(), world, ctx, macroArgs));
            Integer endOpt = ss.end() == null ? null : toInt(evalExpr(ss.end(), world, ctx, macroArgs));
            return MockWorld.sliceNbtString(src, startOpt, endOpt);
        }
        if (expr instanceof NbtValueExpr.MacroParam mp) {
            Object raw = macroArgs.get(mp.paramName());
            if (mp.numericHint() != null && raw != null) {
                return mp.numericHint().boxScaled(1, toDouble(raw));
            }
            return toNbtValue(raw);
        }
        if (expr instanceof NbtValueExpr.MacroTemplateCompound c) {
            NbtValue.NbtCompound cmp = new NbtValue.NbtCompound();
            for (var e : c.entries().entrySet()) {
                NbtValue v = evalNbtExpr(e.getValue(), world, ctx, macroArgs);
                if (v != null) cmp.put(e.getKey(), v);
            }
            return cmp;
        }
        if (expr instanceof NbtValueExpr.MacroTemplateList l) {
            NbtValue.NbtList list = new NbtValue.NbtList();
            for (NbtValueExpr el : l.elements()) {
                NbtValue v = evalNbtExpr(el, world, ctx, macroArgs);
                if (v != null) list.add(v);
            }
            return list;
        }
        return null;
    }

    private String resolveSingleScoreKey(ScoreHolder holder, MockWorld world, MutableCtx ctx) {
        if (holder instanceof ScoreHolder.Named n) return n.isWildcard() ? null : n.name();
        if (holder instanceof ScoreHolder.SelfEntity) return ctx.executor != null ? ctx.executor.name() : null;
        if (holder instanceof ScoreHolder.Selected sel) {
            List<MockEntity> found = world.selectEntities(sel.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, false);
            return found.size() == 1 ? found.get(0).name() : null;
        }
        return null;
    }

    private List<String> resolveScoreHolders(ScoreHolder holder, MockWorld world, MutableCtx ctx, Map<String, Object> macroArgs) {
        return switch (holder) {
            case ScoreHolder.Named n -> n.isWildcard() ? world.getTrackedScoreHolders() : List.of(n.name());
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
                if (targetName.startsWith("@")) {
                    try {
                        SelectorPlan sp = SelectorPlan.parse(targetName);
                        if (!sp.isSingleEntity()) yield null;
                        List<MockEntity> list = world.selectEntities(sp, ctx.executor, ctx.x, ctx.y, ctx.z, false);
                        yield list.size() == 1 ? list.get(0) : null;
                    } catch (IllegalArgumentException ignored) {
                        yield null;
                    }
                }
                for (MockEntity e : world.allEntities()) {
                    if (e.alive() && e.name().equals(targetName)) yield e;
                }
                yield null;
            }
        };
    }

    private List<MockEntity> resolveEntitiesForRef(EntityRef ref, MockWorld world, MutableCtx ctx) {
        if (ref instanceof EntityRef.Self) return ctx.executor != null ? List.of(ctx.executor) : List.of();
        if (ref instanceof EntityRef.EntityLocal el) {
            MockEntity e = (MockEntity) ctx.locals.get(el.localIndex());
            return e != null ? List.of(e) : List.of();
        }
        if (ref instanceof EntityRef.SingleSelector ss) return world.selectEntities(ss.selector(), ctx.executor, ctx.x, ctx.y, ctx.z, true);
        return List.of();
    }

    private static Object nbtToJavaArg(NbtValue v) {
        if (v instanceof NbtValue.NbtInt i) return i.value();
        if (v instanceof NbtValue.NbtByte b) return (int) b.value();
        if (v instanceof NbtValue.NbtShort s) return (int) s.value();
        if (v instanceof NbtValue.NbtLong l) return l.value();
        if (v instanceof NbtValue.NbtFloat f) return (double) f.value();
        if (v instanceof NbtValue.NbtDouble d) return d.value();
        if (v instanceof NbtValue.NbtString s) return s.value();
        return v.deepCopy();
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
        if (v instanceof Double d) return d != 0.0;
        if (v instanceof Float f) return f != 0.0f;
        if (v instanceof Long l) return l > 0L;
        if (v instanceof Number n) return n.intValue() > 0;
        return Boolean.parseBoolean(String.valueOf(v));
    }
}
