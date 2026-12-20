package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.ScoreSlotTable;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.ScoreHolder;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import org.jetbrains.annotations.Nullable;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#SCORE} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Backed by server-scoped {@link ServerRuntimeCaches} and shared {@link ScoreSlotTable} with O(1)
 * generation-validated direct {@link Score} handle access and full stale-reference cleanup on invalidation.
 */
public final class ScoreRuntimeOps {

    private static final ScoreArithKind[] SCORE_ARITH_VALUES = ScoreArithKind.values();
    private static final CompareOp[] COMPARE_OP_VALUES = CompareOp.values();

    private ScoreRuntimeOps() {}

    static Objective getObjectiveCached(ServerLevel level, ServerScoreboard sb, String objName) {
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache =
                    ServerRuntimeCaches.forLevel(level).scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            return cache.getObjectiveFast(sb, objName, ServerScoreboard::getObjective);
        }
        return sb.getObjective(objName);
    }

    static List<ScoreHolder> resolveScoreHolders(
            com.mcfjit.ir.model.ScoreHolder holder,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        return switch (holder) {
            case com.mcfjit.ir.model.ScoreHolder.Named n -> {
                if ("*".equals(n.name())) {
                    ServerScoreboard sb = level != null ? level.getScoreboard() : null;
                    yield sb == null ? List.of() : new ArrayList<>(sb.getTrackedPlayers());
                }
                yield List.of(caches.holderForName(n.name()));
            }
            case com.mcfjit.ir.model.ScoreHolder.SelfEntity ignored -> exec == null ? List.of() : List.of(exec);
            case com.mcfjit.ir.model.ScoreHolder.Selected sel -> {
                List<Entity> ents = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, sel.selector(), true);
                if (ents.isEmpty()) yield List.of();
                List<ScoreHolder> out = new ArrayList<>(ents.size());
                out.addAll(ents);
                yield out;
            }
            case com.mcfjit.ir.model.ScoreHolder.MacroHolder mh -> {
                int idx = paramNames != null ? paramNames.indexOf(mh.paramName()) : -1;
                if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) {
                    yield List.of();
                }
                String name = NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]);
                if (name == null || name.isEmpty()) {
                    yield List.of();
                }
                if ("*".equals(name)) {
                    ServerScoreboard sb = level != null ? level.getScoreboard() : null;
                    yield sb == null ? List.of() : new ArrayList<>(sb.getTrackedPlayers());
                }
                if ("@s".equals(name)) {
                    yield exec == null ? List.of() : List.of(exec);
                }
                if (name.startsWith("@")) {
                    try {
                        SelectorPlan plan = SelectorPlan.parse(name);
                        List<Entity> ents = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, plan, true);
                        if (ents.isEmpty()) yield List.of();
                        List<ScoreHolder> out = new ArrayList<>(ents.size());
                        out.addAll(ents);
                        yield out;
                    } catch (Exception ignored) {
                        yield List.of();
                    }
                }
                // Reject whitespace injection in fake-player / player holder names (matches Vanilla ScoreHolderArgument)
                for (int i = 0; i < name.length(); i++) {
                    if (name.charAt(i) <= ' ') {
                        yield List.of();
                    }
                }
                yield List.of(caches.holderForName(name));
            }
        };
    }

    /**
     * Resolves a {@link ScoreSlot}'s objective name, supporting both static objectives and Layer-1
     * dynamic macro objectives ({@code $(obj)}). Validates that dynamic objective names contain no
     * whitespace/control characters (fail-closed injection guard).
     */
    @Nullable
    static String resolveSlotObjective(ScoreSlot slot, Object[] macroArgs, List<String> paramNames) {
        if (!slot.hasDynamicObjective()) {
            return slot.objective();
        }
        int idx = paramNames != null ? paramNames.indexOf(slot.objectiveParamName()) : -1;
        if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) {
            return null;
        }
        String objName = NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]);
        if (objName == null || objName.isEmpty()) return null;
        for (int i = 0; i < objName.length(); i++) {
            if (objName.charAt(i) <= ' ') return null;
        }
        return objName;
    }

    // ---- BridgeDomain.SCORE Public Static ABI Methods ----

    public static int getNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                return cache.scoreAt(idx).value();
            }
            Objective obj = cache.getObjectiveFast(sb, objective, ServerScoreboard::getObjective);
            if (obj == null) return 0;
            ScoreHolder sh = caches.holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return 0;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj), obj.getCriteria().isReadOnly());
            }
            return info.value();
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(caches.holderForName(holder), obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            if (cache.findSlot(holder, objective) >= 0) {
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective, ServerScoreboard::getObjective);
            if (obj == null) return false;
            ScoreHolder sh = caches.holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return false;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj), obj.getCriteria().isReadOnly());
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && sb.getPlayerScoreInfo(caches.holderForName(holder), obj) != null;
    }

    public static long getNamedScorePacked(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                return (1L << 32) | (cache.scoreAt(idx).value() & 0xFFFFFFFFL);
            }
            Objective obj = cache.getObjectiveFast(sb, objective, ServerScoreboard::getObjective);
            if (obj == null) return 0L;
            ScoreHolder sh = caches.holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return 0L;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj), obj.getCriteria().isReadOnly());
            }
            return (1L << 32) | (info.value() & 0xFFFFFFFFL);
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0L;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(caches.holderForName(holder), obj);
        return info == null ? 0L : ((1L << 32) | (info.value() & 0xFFFFFFFFL));
    }

    public static boolean isObjectiveWritable(ServerLevel level, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        return obj != null && !obj.getCriteria().isReadOnly();
    }

    public static void setNamedScore(ServerLevel level, String holder, String objective, int value) {
        setNamedScoreChecked(level, holder, objective, value);
    }

    public static boolean setNamedScoreChecked(ServerLevel level, String holder, String objective, int value) {
        ServerScoreboard sb = level.getScoreboard();
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotTable<ServerScoreboard, ScoreHolder, Objective, Score> cache = caches.scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                if (cache.isReadOnlyAt(idx)) return false;
                Score s = cache.scoreAt(idx);
                if (s.value() != value) {
                    s.value(value);
                    if (cache.isTrackedAt(idx)) {
                        csb.mcfjit$notifyScoreChanged(cache.holderAt(idx), cache.objectiveAt(idx), s);
                    } else {
                        csb.mcfjit$markDirty();
                    }
                }
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective, ServerScoreboard::getObjective);
            if (obj == null || obj.getCriteria().isReadOnly()) return false;
            ScoreHolder sh = caches.holderForName(holder);
            sb.getOrCreatePlayerScore(sh, obj).set(value);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj), false);
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(caches.holderForName(holder), obj).set(value);
        return true;
    }

    public static int resetNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(ServerRuntimeCaches.forLevel(level).holderForName(holder), obj);
        return 1;
    }

    public static int getEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(entity, obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        return obj != null && sb.getPlayerScoreInfo(entity, obj) != null;
    }

    public static void setEntityScore(ServerLevel level, Entity entity, String objective, int value) {
        setEntityScoreChecked(level, entity, objective, value);
    }

    public static boolean setEntityScoreChecked(ServerLevel level, Entity entity, String objective, int value) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(entity, obj).set(value);
        return true;
    }

    public static int resetEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(entity, obj);
        return 1;
    }

    public static int enableNamedTrigger(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(ServerRuntimeCaches.forLevel(level).holderForName(holder), obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    public static int enableEntityTrigger(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(entity, obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    @SuppressWarnings("unchecked")
    public static boolean hasSelectedScore(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            String objective
    ) {
        if (level == null
                || !(selectorPlanObj instanceof SelectorRuntimeOps.CompiledSelector
                    || selectorPlanObj instanceof SelectorPlan)
                || objective == null) {
            return false;
        }
        List<Entity> entities = SelectorRuntimeOps.selectEntities(level, exec, x, y, z, selectorPlanObj, true);
        if (entities.size() != 1) {
            return false;
        }
        return hasEntityScore(level, entities.get(0), objective);
    }

    @SuppressWarnings("unchecked")
    public static int getSelectedScore(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            String objective
    ) {
        if (level == null
                || !(selectorPlanObj instanceof SelectorRuntimeOps.CompiledSelector
                    || selectorPlanObj instanceof SelectorPlan)
                || objective == null) {
            return 0;
        }
        List<Entity> entities = SelectorRuntimeOps.selectEntities(level, exec, x, y, z, selectorPlanObj, true);
        if (entities.size() != 1) {
            return 0;
        }
        return getEntityScore(level, entities.get(0), objective);
    }

    private static ScoreHolder resolveSingleMcScoreHolder(
            ServerLevel level, Entity exec, double x, double y, double z,
            Object holderObj
    ) {
        if (holderObj instanceof SelectorRuntimeOps.LinkedSelectedScoreHolder linked) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), false);
            return found.size() == 1 ? found.get(0) : null;
        }
        if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.Named n) {
            return n.isWildcard() ? null : ServerRuntimeCaches.forLevel(level).holderForName(n.name());
        }
        if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.SelfEntity) {
            return exec;
        }
        if (holderObj instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            List<Entity> found = SelectorRuntimeOps.selectEntitiesTyped(level, exec, x, y, z, sel.selector(), false);
            return found.size() == 1 ? found.get(0) : null;
        }
        return null;
    }

    public static int checkScoreMatches(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object holderObj,
            String objective,
            Object rangeObj
    ) {
        if (level == null || holderObj == null
                || objective == null || !(rangeObj instanceof ScoreRange range)) {
            return -1;
        }
        ScoreHolder sh = resolveSingleMcScoreHolder(level, exec, x, y, z, holderObj);
        if (sh == null) return -1;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(level, sb, objective);
        if (obj == null) return -1;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
        if (info == null) return 0;
        return range.matches(info.value()) ? 1 : 0;
    }

    public static int checkScoreCompare(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object lHolderObj,
            String lObjName,
            int cmpOrd,
            Object rHolderObj,
            String rObjName
    ) {
        if (level == null
                || lHolderObj == null || lObjName == null
                || rHolderObj == null || rObjName == null
                || cmpOrd < 0 || cmpOrd >= COMPARE_OP_VALUES.length) {
            return -1;
        }
        ScoreHolder lSh = resolveSingleMcScoreHolder(level, exec, x, y, z, lHolderObj);
        if (lSh == null) return -1;
        ServerScoreboard sb = level.getScoreboard();
        Objective lObj = getObjectiveCached(level, sb, lObjName);
        if (lObj == null) return -1;
        ScoreHolder rSh = resolveSingleMcScoreHolder(level, exec, x, y, z, rHolderObj);
        if (rSh == null) return -1;
        Objective rObj = getObjectiveCached(level, sb, rObjName);
        if (rObj == null) return -1;
        ReadOnlyScoreInfo lInfo = sb.getPlayerScoreInfo(lSh, lObj);
        if (lInfo == null) return 0;
        ReadOnlyScoreInfo rInfo = sb.getPlayerScoreInfo(rSh, rObj);
        if (rInfo == null) return 0;
        int lv = lInfo.value();
        int rv = rInfo.value();
        boolean ok = switch (COMPARE_OP_VALUES[cmpOrd]) {
            case EQ -> lv == rv;
            case LT -> lv < rv;
            case LE -> lv <= rv;
            case GT -> lv > rv;
            case GE -> lv >= rv;
        };
        return ok ? 1 : 0;
    }

    private static List<ScoreHolder> resolveCompiledScoreHolders(
            SelectorRuntimeOps.CompiledSelector cs,
            ServerLevel level,
            Entity exec,
            double x, double y, double z
    ) {
        List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, cs, true);
        if (ents.isEmpty()) return List.of();
        List<ScoreHolder> out = new ArrayList<>(ents.size());
        out.addAll(ents);
        return out;
    }

    @SuppressWarnings("unchecked")
    public static void scoreOpComplex(
            JitExecState state,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object dstSlotObj,
            int opOrdinal,
            Object rhsExprObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        ScoreSlot dst = (ScoreSlot) dstSlotObj;
        ScoreArithKind kind = SCORE_ARITH_VALUES[opOrdinal];
        Expr rhs = (Expr) rhsExprObj;
        ScoreSlot rhsScoreSlot = (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) ? sr.slot() : null;
        List<String> paramNames = paramNamesObj instanceof List<?> l ? (List<String>) l : List.of();
        ServerScoreboard sb = level.getScoreboard();
        String dstObjName = resolveSlotObjective(dst, macroArgs, paramNames);
        Objective obj = dstObjName != null ? getObjectiveCached(level, sb, dstObjName) : null;
        if (obj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        List<ScoreHolder> dstHolders = resolveScoreHolders(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
        if (dstHolders.isEmpty()) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }

        if (rhsScoreSlot != null
                && (kind == ScoreArithKind.ASSIGN || kind == ScoreArithKind.ADD || kind == ScoreArithKind.SUB
                || kind == ScoreArithKind.MUL || kind == ScoreArithKind.DIV || kind == ScoreArithKind.MOD
                || kind == ScoreArithKind.MIN || kind == ScoreArithKind.MAX || kind == ScoreArithKind.SWAP)) {
            if (obj.getCriteria().isReadOnly()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            String rhsObjName = resolveSlotObjective(rhsScoreSlot, macroArgs, paramNames);
            Objective rhsObj = rhsObjName != null ? getObjectiveCached(level, sb, rhsObjName) : null;
            if (rhsObj == null || (kind == ScoreArithKind.SWAP && rhsObj.getCriteria().isReadOnly())) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<ScoreHolder> srcHolders = resolveScoreHolders(
                    rhsScoreSlot.holder(), level, exec, x, y, z, macroArgs, paramNames);
            if (srcHolders.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            int total = 0;
            for (int i = 0; i < dstHolders.size(); i++) {
                ScoreAccess dstAcc = sb.getOrCreatePlayerScore(dstHolders.get(i), obj);
                for (int j = 0; j < srcHolders.size(); j++) {
                    ScoreAccess srcAcc = sb.getOrCreatePlayerScore(srcHolders.get(j), rhsObj);
                    int av = dstAcc.get();
                    int bv = srcAcc.get();
                    switch (kind) {
                        case ASSIGN -> dstAcc.set(bv);
                        case ADD -> dstAcc.set(av + bv);
                        case SUB -> dstAcc.set(av - bv);
                        case MUL -> dstAcc.set(av * bv);
                        case DIV -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            dstAcc.set(Mth.floorDiv(av, bv));
                        }
                        case MOD -> {
                            if (bv == 0) {
                                state.lastSuccess = false;
                                state.lastResult = 0;
                                return;
                            }
                            dstAcc.set(Mth.positiveModulo(av, bv));
                        }
                        case MIN -> dstAcc.set(Math.min(av, bv));
                        case MAX -> dstAcc.set(Math.max(av, bv));
                        case SWAP -> {
                            dstAcc.set(bv);
                            srcAcc.set(av);
                        }
                        default -> {}
                    }
                }
                total += dstAcc.get();
            }
            state.lastSuccess = true;
            state.lastResult = total;
            return;
        }

        boolean anySuccess = false;
        int total = 0;
        for (int i = 0; i < dstHolders.size(); i++) {
            ScoreHolder h = dstHolders.get(i);
            switch (kind) {
                case GET -> {
                    ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(h, obj);
                    if (info != null) { anySuccess = true; total = info.value(); }
                }
                case ENABLE -> {
                    if (obj.getCriteria() == ObjectiveCriteria.TRIGGER) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        if (acc.locked()) { acc.unlock(); anySuccess = true; total++; }
                    }
                }
                case RESET -> {
                    sb.resetSinglePlayerScore(h, obj);
                    anySuccess = true;
                    total++;
                }
                case SET, ASSIGN -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int v = NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    sb.getOrCreatePlayerScore(h, obj).set(v);
                    anySuccess = true;
                    total += v;
                }
                case ADD -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = acc.get() + NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    acc.set(v); anySuccess = true; total += v;
                }
                case SUB -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = acc.get() - NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    acc.set(v); anySuccess = true; total += v;
                }
                case MUL -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = acc.get() * NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    acc.set(v); anySuccess = true; total += v;
                }
                case DIV -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int r = NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        int v = Mth.floorDiv(acc.get(), r);
                        acc.set(v); anySuccess = true; total += v;
                    }
                }
                case MOD -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    int r = NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames));
                    if (r != 0) {
                        ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                        int v = Mth.positiveModulo(acc.get(), r);
                        acc.set(v); anySuccess = true; total += v;
                    }
                }
                case MIN -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = Math.min(acc.get(), NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    acc.set(v); anySuccess = true; total += v;
                }
                case MAX -> {
                    if (obj.getCriteria().isReadOnly()) break;
                    ScoreAccess acc = sb.getOrCreatePlayerScore(h, obj);
                    int v = Math.max(acc.get(), NbtRuntimeOps.toInt(NbtRuntimeOps.evalExpr(rhs, level, exec, x, y, z, macroArgs, paramNames)));
                    acc.set(v); anySuccess = true; total += v;
                }
                case SWAP -> {}
            }
        }
        state.lastSuccess = anySuccess;
        state.lastResult = anySuccess ? total : 0;
    }

    @SuppressWarnings("unchecked")
    public static void scoreResetAll(
            JitExecState state, ServerLevel level, Entity exec, double x, double y, double z,
            Object holderObj, String optObj, Object[] macroArgs, Object paramNamesObj
    ) {
        ServerScoreboard sb = level.getScoreboard();
        Collection<ScoreHolder> targets;
        if (holderObj instanceof SelectorRuntimeOps.LinkedSelectedScoreHolder linked) {
            List<Entity> ents = SelectorRuntimeOps.selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), true);
            List<ScoreHolder> out = new ArrayList<>(ents.size());
            out.addAll(ents);
            targets = out;
        } else {
            com.mcfjit.ir.model.ScoreHolder irHolder = (com.mcfjit.ir.model.ScoreHolder) holderObj;
            if (irHolder instanceof com.mcfjit.ir.model.ScoreHolder.Named n && "*".equals(n.name())) {
                targets = new ArrayList<>(sb.getTrackedPlayers());
            } else {
                targets = resolveScoreHolders(irHolder, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
            }
        }
        if (optObj != null && !optObj.isEmpty()) {
            Objective obj = getObjectiveCached(level, sb, optObj);
            if (obj == null || targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (ScoreHolder h : targets) sb.resetSinglePlayerScore(h, obj);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        } else {
            if (targets.isEmpty()) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            for (ScoreHolder h : targets) sb.resetAllPlayerScores(h);
            state.lastSuccess = true;
            state.lastResult = targets.size();
        }
    }
}
