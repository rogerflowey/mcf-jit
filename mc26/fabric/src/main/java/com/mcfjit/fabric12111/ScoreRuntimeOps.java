package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.CompareOp;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ScoreArithKind;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.runtime.BoundedReadCache;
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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * Domain-partitioned {@link com.mcfjit.jit.abi.BridgeDomain#SCORE} runtime bridge for MC 26.x (ADR-4 &amp; ADR-7).
 * <p>
 * Owns O(1) generation-validated {@link ScoreSlotCache} with full stale-reference scrubbing on
 * invalidation, bounded fake-player {@link ScoreHolder} LRU caching, and exact Vanilla scoreboard arithmetic.
 */
public final class ScoreRuntimeOps {

    private static final ScoreArithKind[] SCORE_ARITH_VALUES = ScoreArithKind.values();
    private static final CompareOp[] COMPARE_OP_VALUES = CompareOp.values();

    private static volatile long CACHE_EPOCH = 1L;

    // Strictly bounded LRU cache for fake-player ScoreHolder wrappers (ADR-7)
    private static final BoundedReadCache<String, ScoreHolder> SCORE_HOLDER_CACHE = new BoundedReadCache<>(4096);

    private static final ThreadLocal<ScoreSlotCache> TL_SCORE_CACHE = ThreadLocal.withInitial(ScoreSlotCache::new);
    // Single-server-thread fast-path avoids ThreadLocalMap probe on every score op (~3 ns saved per op)
    private static volatile Thread FAST_SCORE_THREAD;
    private static ScoreSlotCache FAST_SCORE_CACHE;

    private ScoreRuntimeOps() {}

    /**
     * Thread-local open-addressed direct {@link Score} handle cache validated against
     * {@link CachedServerScoreboard#mcfjit$getGeneration()} and {@link #CACHE_EPOCH}.
     * Scrubs ALL reference arrays on invalidation so retired objectives/holders are never retained.
     */
    static final class ScoreSlotCache {
        private static final int CAP = 16384;
        private static final int MASK = CAP - 1;
        private static final int MAX_PROBE = 4;

        private static final int OBJ_CAP = 256;
        private static final int OBJ_MASK = OBJ_CAP - 1;
        private static final int GEN_BUMPS_BEFORE_SCRUB = 2048;

        long epoch = 0L;
        ServerScoreboard lastSb;
        long lastGen = Long.MIN_VALUE;
        int genBumpsSinceScrub = 0;

        final long[] slotGen = new long[CAP];
        final String[] holderStrs = new String[CAP];
        final String[] objStrs = new String[CAP];
        final ScoreHolder[] holders = new ScoreHolder[CAP];
        final Objective[] objectives = new Objective[CAP];
        final Score[] scores = new Score[CAP];
        final boolean[] tracked = new boolean[CAP];
        final boolean[] readOnly = new boolean[CAP];

        final long[] objSlotGen = new long[OBJ_CAP];
        final String[] objCacheNames = new String[OBJ_CAP];
        final Objective[] objCacheVals = new Objective[OBJ_CAP];

        ScoreSlotCache() {
            Arrays.fill(slotGen, Long.MIN_VALUE);
            Arrays.fill(objSlotGen, Long.MIN_VALUE);
        }

        void ensureValid(ServerScoreboard sb, long gen) {
            long ep = CACHE_EPOCH;
            if (this.epoch != ep || this.lastSb != sb) {
                // Scrub ALL reference arrays when switching scoreboard or cache epoch (reload / objective removal)
                clearAll();
                this.epoch = ep;
                this.lastSb = sb;
                this.lastGen = gen;
                return;
            }
            if (this.lastGen != gen) {
                // O(1) generation bump: avoids zeroing 330 KB of arrays on every entity death / score reset!
                if (++this.genBumpsSinceScrub >= GEN_BUMPS_BEFORE_SCRUB || gen == Long.MIN_VALUE) {
                    clearAll();
                    this.epoch = ep;
                    this.lastSb = sb;
                }
                this.lastGen = gen;
            }
        }

        void clearAll() {
            Arrays.fill(holderStrs, null);
            Arrays.fill(objStrs, null);
            Arrays.fill(holders, null);
            Arrays.fill(objectives, null);
            Arrays.fill(scores, null);
            Arrays.fill(objCacheNames, null);
            Arrays.fill(objCacheVals, null);
            Arrays.fill(slotGen, Long.MIN_VALUE);
            Arrays.fill(objSlotGen, Long.MIN_VALUE);
            this.genBumpsSinceScrub = 0;
            this.lastSb = null;
            this.lastGen = Long.MIN_VALUE;
            this.epoch = 0L;
        }

        Objective getObjectiveFast(ServerScoreboard sb, String objName) {
            int idx = mix(objName.hashCode()) & OBJ_MASK;
            long curGen = this.lastGen;
            if (objSlotGen[idx] == curGen) {
                Objective cached = objCacheVals[idx];
                if (cached != null) {
                    String k = objCacheNames[idx];
                    if (k == objName || k.equals(objName)) return cached;
                }
            }
            Objective obj = sb.getObjective(objName);
            if (obj != null) {
                objCacheNames[idx] = objName;
                objCacheVals[idx] = obj;
                objSlotGen[idx] = curGen;
            }
            return obj;
        }

        int findSlot(String holder, String obj) {
            int base = mix(holder.hashCode() * 31 + obj.hashCode());
            long curGen = this.lastGen;
            for (int p = 0; p < MAX_PROBE; p++) {
                int idx = (base + p) & MASK;
                if (slotGen[idx] != curGen || scores[idx] == null) return -1;
                String hs = holderStrs[idx];
                String os = objStrs[idx];
                if ((hs == holder || hs.equals(holder)) && (os == obj || os.equals(obj))) {
                    return idx;
                }
            }
            return -1;
        }

        void put(String holderStr, String objStr, ScoreHolder holder, Objective obj, Score score, boolean isTracked) {
            int base = mix(holderStr.hashCode() * 31 + objStr.hashCode());
            int target = base & MASK;
            long curGen = this.lastGen;
            for (int p = 0; p < MAX_PROBE; p++) {
                int idx = (base + p) & MASK;
                if (slotGen[idx] != curGen || scores[idx] == null) {
                    target = idx;
                    break;
                }
                String hs = holderStrs[idx];
                String os = objStrs[idx];
                if ((hs == holderStr || hs.equals(holderStr)) && (os == objStr || os.equals(objStr))) {
                    target = idx;
                    break;
                }
            }
            holderStrs[target] = holderStr;
            objStrs[target] = objStr;
            holders[target] = holder;
            objectives[target] = obj;
            scores[target] = score;
            tracked[target] = isTracked;
            readOnly[target] = obj.getCriteria().isReadOnly();
            slotGen[target] = curGen;
        }

        private static int mix(int h) {
            h ^= (h >>> 16);
            return h;
        }
    }

    private static ScoreSlotCache scoreCache() {
        Thread cur = Thread.currentThread();
        if (cur == FAST_SCORE_THREAD) {
            ScoreSlotCache fast = FAST_SCORE_CACHE;
            if (fast != null) return fast;
        }
        ScoreSlotCache c = TL_SCORE_CACHE.get();
        if (FAST_SCORE_THREAD == null) {
            FAST_SCORE_CACHE = c;
            FAST_SCORE_THREAD = cur;
        }
        return c;
    }

    /** Package-private inspection helper for unit tests verifying shutdown GC release. */
    static boolean hasRetainedFastScoreCacheRefs() {
        return FAST_SCORE_THREAD != null || FAST_SCORE_CACHE != null;
    }

    public static void clearCaches() {
        CACHE_EPOCH++;
        FAST_SCORE_THREAD = null;
        ScoreSlotCache fast = FAST_SCORE_CACHE;
        FAST_SCORE_CACHE = null;
        if (fast != null) {
            fast.clearAll();
        }
        ScoreSlotCache tlCache = TL_SCORE_CACHE.get();
        if (tlCache != null) {
            tlCache.clearAll();
        }
        TL_SCORE_CACHE.remove();
        SCORE_HOLDER_CACHE.clear();
    }

    static ScoreHolder holderForName(String name) {
        return SCORE_HOLDER_CACHE.computeIfAbsent(name, ScoreHolder::forNameOnly);
    }

    static Objective getObjectiveCached(ServerScoreboard sb, String objName) {
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            return cache.getObjectiveFast(sb, objName);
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
        return switch (holder) {
            case com.mcfjit.ir.model.ScoreHolder.Named n -> {
                if ("*".equals(n.name())) {
                    ServerScoreboard sb = level != null ? level.getScoreboard() : null;
                    yield sb == null ? List.of() : new ArrayList<>(sb.getTrackedPlayers());
                }
                yield List.of(holderForName(n.name()));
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
                int idx = paramNames.indexOf(mh.paramName());
                Object val = (macroArgs != null && idx >= 0 && idx < macroArgs.length) ? macroArgs[idx] : "";
                String name = NbtRuntimeOps.stringifyMacroArg(val);
                if ("*".equals(name)) {
                    ServerScoreboard sb = level != null ? level.getScoreboard() : null;
                    yield sb == null ? List.of() : new ArrayList<>(sb.getTrackedPlayers());
                }
                yield List.of(holderForName(name));
            }
        };
    }

    // ---- BridgeDomain.SCORE Public Static ABI Methods ----

    public static int getNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                return cache.scores[idx].value();
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null) return 0;
            ScoreHolder sh = holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return 0;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj));
            }
            return info.value();
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(holderForName(holder), obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            if (cache.findSlot(holder, objective) >= 0) {
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null) return false;
            ScoreHolder sh = holderForName(holder);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info == null) return false;
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj));
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        return obj != null && sb.getPlayerScoreInfo(holderForName(holder), obj) != null;
    }

    public static boolean isObjectiveWritable(ServerLevel level, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        return obj != null && !obj.getCriteria().isReadOnly();
    }

    public static void setNamedScore(ServerLevel level, String holder, String objective, int value) {
        setNamedScoreChecked(level, holder, objective, value);
    }

    public static boolean setNamedScoreChecked(ServerLevel level, String holder, String objective, int value) {
        ServerScoreboard sb = level.getScoreboard();
        if (sb instanceof CachedServerScoreboard csb) {
            ScoreSlotCache cache = scoreCache();
            cache.ensureValid(sb, csb.mcfjit$getGeneration());
            int idx = cache.findSlot(holder, objective);
            if (idx >= 0) {
                if (cache.readOnly[idx]) return false;
                Score s = cache.scores[idx];
                if (s.value() != value) {
                    s.value(value);
                    if (cache.tracked[idx]) {
                        csb.mcfjit$notifyScoreChanged(cache.holders[idx], cache.objectives[idx], s);
                    } else {
                        csb.mcfjit$markDirty();
                    }
                }
                return true;
            }
            Objective obj = cache.getObjectiveFast(sb, objective);
            if (obj == null || obj.getCriteria().isReadOnly()) return false;
            ScoreHolder sh = holderForName(holder);
            sb.getOrCreatePlayerScore(sh, obj).set(value);
            ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(sh, obj);
            if (info instanceof Score score) {
                cache.put(holder, objective, sh, obj, score, csb.mcfjit$isTracked(obj));
            }
            return true;
        }
        Objective obj = sb.getObjective(objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(holderForName(holder), obj).set(value);
        return true;
    }

    public static int resetNamedScore(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = sb.getObjective(objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(holderForName(holder), obj);
        return 1;
    }

    public static int getEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null) return 0;
        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(entity, obj);
        return info == null ? 0 : info.value();
    }

    public static boolean hasEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        return obj != null && sb.getPlayerScoreInfo(entity, obj) != null;
    }

    public static void setEntityScore(ServerLevel level, Entity entity, String objective, int value) {
        setEntityScoreChecked(level, entity, objective, value);
    }

    public static boolean setEntityScoreChecked(ServerLevel level, Entity entity, String objective, int value) {
        if (entity == null) return false;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null || obj.getCriteria().isReadOnly()) return false;
        sb.getOrCreatePlayerScore(entity, obj).set(value);
        return true;
    }

    public static int resetEntityScore(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null) return 0;
        sb.resetSinglePlayerScore(entity, obj);
        return 1;
    }

    public static int enableNamedTrigger(ServerLevel level, String holder, String objective) {
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
        if (obj == null || obj.getCriteria() != ObjectiveCriteria.TRIGGER) return 0;
        ScoreAccess acc = sb.getOrCreatePlayerScore(holderForName(holder), obj);
        if (acc.locked()) {
            acc.unlock();
            return 1;
        }
        return 0;
    }

    public static int enableEntityTrigger(ServerLevel level, Entity entity, String objective) {
        if (entity == null) return 0;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, objective);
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
            return n.isWildcard() ? null : holderForName(n.name());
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
        Objective obj = getObjectiveCached(sb, objective);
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
        Objective lObj = getObjectiveCached(sb, lObjName);
        if (lObj == null) return -1;
        ScoreHolder rSh = resolveSingleMcScoreHolder(level, exec, x, y, z, rHolderObj);
        if (rSh == null) return -1;
        Objective rObj = getObjectiveCached(sb, rObjName);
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
        final ScoreSlot dst;
        final SelectorRuntimeOps.CompiledSelector dstCompiled;
        if (dstSlotObj instanceof SelectorRuntimeOps.LinkedScoreSlot linked) {
            dst = linked.slot();
            dstCompiled = linked.compiled();
        } else {
            dst = (ScoreSlot) dstSlotObj;
            dstCompiled = null;
        }
        ScoreArithKind kind = SCORE_ARITH_VALUES[opOrdinal];
        final Expr rhs;
        final ScoreSlot rhsScoreSlot;
        final SelectorRuntimeOps.CompiledSelector rhsCompiled;
        if (rhsExprObj instanceof SelectorRuntimeOps.LinkedScoreLoad lsl) {
            rhs = lsl.expr();
            rhsScoreSlot = lsl.slot();
            rhsCompiled = lsl.compiled();
        } else {
            rhs = (Expr) rhsExprObj;
            rhsScoreSlot = (rhs instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Score sr) ? sr.slot() : null;
            rhsCompiled = null;
        }
        List<String> paramNames = (List<String>) paramNamesObj;
        ServerScoreboard sb = level.getScoreboard();
        Objective obj = getObjectiveCached(sb, dst.objective());
        if (obj == null) {
            state.lastSuccess = false;
            state.lastResult = 0;
            return;
        }
        List<ScoreHolder> dstHolders = dstCompiled != null
                ? resolveCompiledScoreHolders(dstCompiled, level, exec, x, y, z)
                : resolveScoreHolders(dst.holder(), level, exec, x, y, z, macroArgs, paramNames);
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
            Objective rhsObj = getObjectiveCached(sb, rhsScoreSlot.objective());
            if (rhsObj == null || (kind == ScoreArithKind.SWAP && rhsObj.getCriteria().isReadOnly())) {
                state.lastSuccess = false;
                state.lastResult = 0;
                return;
            }
            List<ScoreHolder> srcHolders = rhsCompiled != null
                    ? resolveCompiledScoreHolders(rhsCompiled, level, exec, x, y, z)
                    : resolveScoreHolders(rhsScoreSlot.holder(), level, exec, x, y, z, macroArgs, paramNames);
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
            Objective obj = getObjectiveCached(sb, optObj);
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
