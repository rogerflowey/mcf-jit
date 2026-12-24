package com.mcfjit.ir.predicate;

import com.mcfjit.ir.predicate.PredConditionHandler.LoweringContext;
import com.mcfjit.ir.model.BlockMatcher;
import com.mcfjit.ir.model.EntityFieldId;
import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreHolder;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.ir.model.PredicateSpecs;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Modular built-in {@link PredConditionHandler} implementations consuming {@link PredJsonNode}s
 * directly with strict fail-closed unknown-key checks on every condition object (ADR-8).
 */
final class BuiltInPredicateHandlers {

    private static final Set<String> KEYS_TERMS        = Set.of("condition", "type", "terms");
    private static final Set<String> KEYS_INVERTED     = Set.of("condition", "type", "term");
    private static final Set<String> KEYS_REFERENCE    = Set.of("condition", "type", "name");
    private static final Set<String> KEYS_TIME_CHECK   = Set.of("condition", "type", "value", "period", "clock");
    private static final Set<String> KEYS_WEATHER      = Set.of("condition", "type", "raining", "thundering");
    private static final Set<String> KEYS_RANDOM       = Set.of("condition", "type", "chance");
    private static final Set<String> KEYS_SCORES       = Set.of("condition", "type", "entity", "scores");
    private static final Set<String> KEYS_VALUE_CHECK  = Set.of("condition", "type", "value", "range");
    private static final Set<String> KEYS_LOCATION     = Set.of("condition", "type", "offsetX", "offsetY", "offsetZ", "predicate");
    private static final Set<String> KEYS_ENTITY_PROPS = Set.of("condition", "type", "entity", "predicate");
    private static final Set<String> KEYS_DAMAGE_SRC   = Set.of("condition", "type", "predicate");
    private static final Set<String> KEYS_KILLED_BY    = Set.of("condition", "type");

    private BuiltInPredicateHandlers() {}

    static Map<String, PredConditionHandler> defaultHandlers() {
        Map<String, PredConditionHandler> map = new LinkedHashMap<>();
        map.put("minecraft:all_of", BuiltInPredicateHandlers::lowerAllOf);
        map.put("minecraft:any_of", BuiltInPredicateHandlers::lowerAnyOf);
        map.put("minecraft:alternative", BuiltInPredicateHandlers::lowerAnyOf);
        map.put("minecraft:inverted", BuiltInPredicateHandlers::lowerInverted);
        map.put("minecraft:reference", BuiltInPredicateHandlers::lowerReference);
        map.put("minecraft:time_check", BuiltInPredicateHandlers::lowerTimeCheck);
        map.put("minecraft:weather_check", BuiltInPredicateHandlers::lowerWeatherCheck);
        map.put("minecraft:random_chance", BuiltInPredicateHandlers::lowerRandomChance);
        map.put("minecraft:entity_scores", BuiltInPredicateHandlers::lowerEntityScores);
        map.put("minecraft:value_check", BuiltInPredicateHandlers::lowerValueCheck);
        map.put("minecraft:location_check", BuiltInPredicateHandlers::lowerLocationCheck);
        map.put("minecraft:entity_properties", BuiltInPredicateHandlers::lowerEntityProperties);
        map.put("minecraft:damage_source_properties", BuiltInPredicateHandlers::lowerDamageSourceProperties);
        map.put("minecraft:killed_by_player", BuiltInPredicateHandlers::lowerKilledByPlayer);
        return map;
    }

    // ---- Logical Combinators & References ----

    private static Expr lowerAllOf(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_TERMS)) {
            return ctx.fallbackCondition(obj);
        }
        return lowerCombinatorTerms(obj, true, ctx);
    }

    private static Expr lowerAnyOf(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_TERMS)) {
            return ctx.fallbackCondition(obj);
        }
        return lowerCombinatorTerms(obj, false, ctx);
    }

    private static Expr lowerCombinatorTerms(PredJsonNode obj, boolean isAnd, LoweringContext ctx) {
        PredJsonNode termsEl = obj.get("terms");
        if (termsEl == null || termsEl.isNull()) {
            return ctx.fallbackCondition(obj);
        }
        if (termsEl.isArray()) {
            List<PredJsonNode> list = new ArrayList<>(termsEl.size());
            for (PredJsonNode item : termsEl.elements()) {
                list.add(item);
            }
            return ctx.lowerTermList(list, isAnd, obj);
        }
        if (termsEl.isObject() || isNonEmptyNonTagString(termsEl)) {
            return ctx.lowerTermList(List.of(termsEl), isAnd, obj);
        }
        return ctx.fallbackCondition(obj);
    }

    private static Expr lowerInverted(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_INVERTED)) {
            return ctx.fallbackCondition(obj);
        }
        PredJsonNode term = obj.get("term");
        if (term == null || term.isNull()) {
            return ctx.fallbackCondition(obj);
        }
        return Expr.not(ctx.lowerChild(term));
    }

    private static Expr lowerReference(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_REFERENCE)) {
            return ctx.fallbackCondition(obj);
        }
        String name = asStringOrNull(obj.get("name"));
        if (name == null || name.isEmpty()) {
            return ctx.fallbackCondition(obj);
        }
        return ctx.lowerReference(name, obj);
    }

    // ---- Pure World / Global Checks (LICM-Hoistable) ----

    private static Expr lowerTimeCheck(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_TIME_CHECK)) {
            return ctx.fallbackCondition(obj);
        }
        if (obj.has("clock")) {
            String clk = asStringOrNull(obj.get("clock"));
            if (clk == null || !("minecraft:overworld".equals(clk) || "overworld".equals(clk))) {
                return ctx.fallbackCondition(obj);
            }
        }
        PredJsonNode valEl = obj.get("value");
        if (valEl == null || valEl.isNull()) {
            return ctx.fallbackCondition(obj);
        }
        long period = 0L;
        if (obj.has("period")) {
            Long p = asLongOrNull(obj.get("period"));
            if (p == null || p <= 0L) {
                return ctx.fallbackCondition(obj);
            }
            period = p;
        }
        Expr dayTime = new Expr.Query(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofObj(period)));
        Expr rangeCheck = lowerIntRange(dayTime, valEl, ctx);
        if (rangeCheck == null) {
            return ctx.fallbackCondition(obj);
        }
        ctx.markNativeLeaf();
        return rangeCheck;
    }

    private static Expr lowerWeatherCheck(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_WEATHER)) {
            return ctx.fallbackCondition(obj);
        }
        Boolean raining = null;
        Boolean thundering = null;
        if (obj.has("raining")) {
            raining = asBoolOrNull(obj.get("raining"));
            if (raining == null) return ctx.fallbackCondition(obj);
        }
        if (obj.has("thundering")) {
            thundering = asBoolOrNull(obj.get("thundering"));
            if (thundering == null) return ctx.fallbackCondition(obj);
        }
        Expr acc = Expr.TRUE;
        if (raining != null) {
            Expr q = new Expr.Query(OpRegistry.PRED_WEATHER_RAINING, List.of());
            acc = Expr.and(acc, raining ? q : Expr.not(q));
        }
        if (thundering != null) {
            Expr q = new Expr.Query(OpRegistry.PRED_WEATHER_THUNDERING, List.of());
            acc = Expr.and(acc, thundering ? q : Expr.not(q));
        }
        ctx.markNativeLeaf();
        return acc;
    }

    // ---- Impure RNG (ADR-8: LOOT_CONTEXT preserves custom LootContext RNG via residual leaf!) ----

    private static Expr lowerRandomChance(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_RANDOM)) {
            return ctx.fallbackCondition(obj);
        }
        PredJsonNode chanceEl = obj.get("chance");
        if (chanceEl == null || chanceEl.isNull()) {
            return ctx.fallbackCondition(obj);
        }
        if (ctx.mode() == PredicateSpecs.ContextMode.LOOT_CONTEXT) {
            ctx.markUsesRng();
            return ctx.fallbackCondition(obj);
        }
        Expr chanceExpr = lowerFloatNumberProvider(chanceEl, ctx);
        if (chanceExpr == null) {
            return ctx.fallbackCondition(obj);
        }
        ctx.markUsesRng();
        ctx.markNativeLeaf();
        return new Expr.Query(OpRegistry.PRED_RANDOM_CHANCE, List.of(chanceExpr));
    }

    // ---- Score & Value Checks ----

    private static Expr lowerEntityScores(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_SCORES)) {
            return ctx.fallbackCondition(obj);
        }
        String target = asStringOrNull(obj.get("entity"));
        PredJsonNode scoresEl = obj.get("scores");
        if (target == null || target.isEmpty() || scoresEl == null || !scoresEl.isObject()) {
            return ctx.fallbackCondition(obj);
        }
        if (!"this".equals(target)) {
            ctx.markUsesNonThisEntity();
            if (ctx.mode() == PredicateSpecs.ContextMode.COMMAND) {
                ctx.markNativeLeaf();
                return Expr.FALSE;
            }
            return ctx.fallbackCondition(obj);
        }
        ctx.markUsesThisEntity();
        Expr acc = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);
        PredJsonNode scoresObj = scoresEl;
        Map<String, Object> residualScores = null;
        int residualCount = 0;

        for (var e : scoresObj.entrySet()) {
            String objective = e.getKey();
            ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, objective, ctx.isDummyObjective(objective));
            StateLoc.Score scoreLoc = new StateLoc.Score(slot);
            Expr loadScore = new Expr.Load(scoreLoc, ValueType.INT);
            Expr rangeCheck = lowerIntRange(loadScore, e.getValue(), ctx);
            if (rangeCheck == null) {
                if (residualScores == null) residualScores = new LinkedHashMap<>();
                residualScores.put(objective, PredJsonNode.toJavaObject(e.getValue()));
                residualCount++;
            } else {
                acc = Expr.and(acc, Expr.and(new Expr.HasState(scoreLoc), rangeCheck));
                ctx.markNativeLeaf();
            }
        }
        if (residualScores != null) {
            if (residualCount == scoresObj.size()) {
                return ctx.fallbackCondition(obj);
            }
            String condKey = (obj.has("type") && !obj.has("condition")) ? "type" : "condition";
            Map<String, Object> residual = new LinkedHashMap<>();
            residual.put(condKey, "minecraft:entity_scores");
            residual.put("entity", "this");
            residual.put("scores", residualScores);
            acc = Expr.and(acc, ctx.fallbackCondition(PredJsonNode.ofJavaTree(residual)));
        } else if (scoresObj.isEmpty()) {
            ctx.markNativeLeaf();
        }
        return acc;
    }

    private static Expr lowerValueCheck(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_VALUE_CHECK)) {
            return ctx.fallbackCondition(obj);
        }
        PredJsonNode valEl = obj.get("value");
        PredJsonNode rangeEl = obj.get("range");
        if (valEl == null || valEl.isNull() || rangeEl == null || rangeEl.isNull()) {
            return ctx.fallbackCondition(obj);
        }
        Expr valExpr = lowerIntNumberProvider(valEl, ctx);
        if (valExpr == null) {
            return ctx.fallbackCondition(obj);
        }
        Expr check = lowerIntRange(valExpr, rangeEl, ctx);
        if (check == null) {
            return ctx.fallbackCondition(obj);
        }
        ctx.markNativeLeaf();
        return check;
    }

    // ---- Location Check ----

    private static Expr lowerLocationCheck(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_LOCATION)) {
            return ctx.fallbackCondition(obj);
        }
        ctx.markUsesOrigin();
        int ox = 0, oy = 0, oz = 0;
        if (obj.has("offsetX")) {
            Integer v = asIntOrNull(obj.get("offsetX"));
            if (v == null) return ctx.fallbackCondition(obj);
            ox = v;
        }
        if (obj.has("offsetY")) {
            Integer v = asIntOrNull(obj.get("offsetY"));
            if (v == null) return ctx.fallbackCondition(obj);
            oy = v;
        }
        if (obj.has("offsetZ")) {
            Integer v = asIntOrNull(obj.get("offsetZ"));
            if (v == null) return ctx.fallbackCondition(obj);
            oz = v;
        }
        PredJsonNode predEl = obj.get("predicate");
        if (predEl == null || predEl.isNull()) {
            ctx.markNativeLeaf();
            return ctx.mode() == PredicateSpecs.ContextMode.LOOT_CONTEXT ? lootOriginGuard() : Expr.TRUE;
        }
        if (!predEl.isObject()) {
            return ctx.fallbackCondition(obj);
        }
        PredJsonNode predObj = predEl;
        if (predObj.isEmpty()) {
            ctx.markNativeLeaf();
            return ctx.mode() == PredicateSpecs.ContextMode.LOOT_CONTEXT ? lootOriginGuard() : Expr.TRUE;
        }

        Expr lx = offsetCoord(StateLoc.CTX_X, ox);
        Expr ly = offsetCoord(StateLoc.CTX_Y, oy);
        Expr lz = offsetCoord(StateLoc.CTX_Z, oz);

        Map<String, Object> residualLoc = new LinkedHashMap<>();
        Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
        Expr nativeExpr = lowerLocationPredicate(predObj, callerLevel, true, lx, ly, lz, residualLoc, ctx);

        if (residualLoc.isEmpty()) {
            if (ctx.mode() == PredicateSpecs.ContextMode.LOOT_CONTEXT
                    && !nativeExpr.equals(Expr.FALSE)
                    && !exprReferencesOrigin(nativeExpr)) {
                return Expr.and(lootOriginGuard(), nativeExpr);
            }
            return nativeExpr;
        }
        if (residualLoc.size() == predObj.size()) {
            return ctx.fallbackCondition(obj);
        }
        Map<String, Object> residualCheck = new LinkedHashMap<>();
        String condKey = (obj.has("type") && !obj.has("condition")) ? "type" : "condition";
        residualCheck.put(condKey, "minecraft:location_check");
        if (ox != 0) residualCheck.put("offsetX", ox);
        if (oy != 0) residualCheck.put("offsetY", oy);
        if (oz != 0) residualCheck.put("offsetZ", oz);
        residualCheck.put("predicate", residualLoc);
        return Expr.and(nativeExpr, ctx.fallbackCondition(PredJsonNode.ofJavaTree(residualCheck)));
    }

    private static Expr offsetCoord(StateLoc.Ctx ctxSlot, int offset) {
        Expr base = new Expr.Load(ctxSlot, ValueType.DOUBLE);
        return offset == 0 ? base : Expr.add(base, Expr.Const.ofDouble(offset), ValueType.DOUBLE);
    }

    /**
     * Always-true guard referencing {@link StateLoc#CTX_X} so {@code LOOT_CONTEXT} predicates with
     * empty {@code location_check} / {@code position} / unbounded {@code distance} preserve Vanilla's
     * mandatory {@code LootContextParams.ORIGIN != null} requirement in {@code exprNeedsOriginNatively}.
     */
    private static Expr lootOriginGuard() {
        Expr x = new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE);
        return new Expr.Binary(Expr.BinaryOp.OR,
                new Expr.Binary(Expr.BinaryOp.EQ, x, x, ValueType.BOOL),
                Expr.TRUE, ValueType.BOOL);
    }

    private static boolean exprReferencesOrigin(Expr expr) {
        if (expr == null) return false;
        if (expr instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
            return c.slot() == StateLoc.CtxSlot.X
                    || c.slot() == StateLoc.CtxSlot.Y
                    || c.slot() == StateLoc.CtxSlot.Z;
        }
        if (expr instanceof Expr.Query q) {
            if (q.desc().needsPos()) return true;
            for (Expr a : q.args()) {
                if (exprReferencesOrigin(a)) return true;
            }
            return false;
        }
        if (expr instanceof Expr.Unary u) return exprReferencesOrigin(u.operand());
        if (expr instanceof Expr.Binary b) return exprReferencesOrigin(b.lhs()) || exprReferencesOrigin(b.rhs());
        if (expr instanceof Expr.InRange ir) return exprReferencesOrigin(ir.value());
        if (expr instanceof Expr.Vec3 v) {
            return exprReferencesOrigin(v.x()) || exprReferencesOrigin(v.y()) || exprReferencesOrigin(v.z());
        }
        return false;
    }

    private static Expr lowerLocationPredicate(
            PredJsonNode predObj,
            Expr levelExpr,
            boolean useCallerLevel,
            Expr lx, Expr ly, Expr lz,
            Map<String, Object> residualLoc,
            LoweringContext ctx
    ) {
        Expr acc = Expr.TRUE;
        for (var entry : predObj.entrySet()) {
            String key = entry.getKey();
            PredJsonNode val = entry.getValue();
            switch (key) {
                case "position" -> {
                    Expr posExpr = lowerPositionPredicate(val, lx, ly, lz);
                    if (posExpr == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        acc = Expr.and(acc, posExpr);
                        ctx.markNativeLeaf();
                    }
                }
                case "dimension" -> {
                    String dimRaw = asStringOrNull(val);
                    if (dimRaw != null && !dimRaw.isEmpty()) {
                        String normDim = LoweringContext.normalizeId(dimRaw);
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.LEVEL_MATCHES_DIM,
                                List.of(levelExpr, Expr.Const.ofString(normDim))));
                        ctx.markNativeLeaf();
                    } else {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "biomes", "biome" -> {
                    List<String> biomes = parseIdOrTagList(val);
                    if (biomes == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else if (biomes.isEmpty()) {
                        acc = Expr.and(acc, Expr.FALSE);
                        ctx.markNativeLeaf();
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_BIOME_MATCHES,
                                List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(new PredicateSpecs.BiomeSetSpec(biomes)))));
                        ctx.markNativeLeaf();
                    }
                }
                case "block" -> {
                    Expr blkExpr = lowerBlockPredicate(val, levelExpr, useCallerLevel, lx, ly, lz);
                    if (blkExpr == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        acc = Expr.and(acc, blkExpr);
                        ctx.markNativeLeaf();
                    }
                }
                case "light" -> {
                    Expr lightExpr = lowerLightPredicate(val, levelExpr, lx, ly, lz);
                    if (lightExpr == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        acc = Expr.and(acc, lightExpr);
                        ctx.markNativeLeaf();
                    }
                }
                case "can_see_sky" -> {
                    Boolean want = asBoolOrNull(val);
                    if (want == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        Expr q = new Expr.Query(OpRegistry.PRED_CAN_SEE_SKY, List.of(levelExpr, lx, ly, lz));
                        acc = Expr.and(acc, want ? q : Expr.not(q));
                        ctx.markNativeLeaf();
                    }
                }
                case "smokey", "smoky" -> {
                    Boolean want = asBoolOrNull(val);
                    if (want == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_IS_SMOKEY,
                                List.of(levelExpr, lx, ly, lz, Expr.Const.ofBool(want))));
                        ctx.markNativeLeaf();
                    }
                }
                case "fluid" -> {
                    Expr fluidExpr = lowerFluidPredicate(val, levelExpr, lx, ly, lz);
                    if (fluidExpr == null) {
                        residualLoc.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        acc = Expr.and(acc, fluidExpr);
                        ctx.markNativeLeaf();
                    }
                }
                default -> residualLoc.put(key, PredJsonNode.toJavaObject(val));
            }
        }
        return acc;
    }

    private static Expr lowerPositionPredicate(PredJsonNode val, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isObject()) return null;
        PredJsonNode m = val;
        Expr acc = Expr.TRUE;
        for (var e : m.entrySet()) {
            Expr axis = switch (e.getKey()) {
                case "x" -> lx;
                case "y" -> ly;
                case "z" -> lz;
                default -> null;
            };
            if (axis == null) return null;
            Expr check = lowerDoubleBounds(axis, e.getValue());
            if (check == null) return null;
            acc = Expr.and(acc, check);
        }
        return acc;
    }

    private static Expr lowerBlockPredicate(PredJsonNode val, Expr levelExpr, boolean useCallerLevel, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isObject()) return null;
        PredJsonNode m = val;
        List<String> blockIds = new ArrayList<>();
        List<String> blockTags = new ArrayList<>();
        Map<String, String> exactStateProps = new LinkedHashMap<>();
        boolean explicitEmptyBlocks = false;

        for (var e : m.entrySet()) {
            String k = e.getKey();
            PredJsonNode v = e.getValue();
            switch (k) {
                case "blocks" -> {
                    List<String> specs = parseIdOrTagList(v);
                    if (specs == null) return null;
                    if (specs.isEmpty()) explicitEmptyBlocks = true;
                    for (String s : specs) {
                        if (s.startsWith("#")) blockTags.add(s.substring(1));
                        else blockIds.add(s);
                    }
                }
                case "tag" -> {
                    String s = asStringOrNull(v);
                    if (s == null || s.isEmpty()) return null;
                    String norm = s.startsWith("#") ? LoweringContext.normalizeId(s.substring(1)) : LoweringContext.normalizeId(s);
                    blockTags.add(norm);
                }
                case "state" -> {
                    if (v == null || !v.isObject()) return null;
                    for (var se : v.entrySet()) {
                        PredJsonNode sv = se.getValue();
                        if (sv == null || !sv.isPrimitive()) return null;
                        exactStateProps.put(se.getKey(), sv.asString());
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        if (explicitEmptyBlocks && blockIds.isEmpty() && blockTags.isEmpty()) {
            return Expr.FALSE;
        }
        if (useCallerLevel && blockIds.size() == 1 && blockTags.isEmpty()) {
            BlockMatcher bm = new BlockMatcher(ResourceId.parse(blockIds.get(0)), false, exactStateProps);
            return new Expr.Query(OpRegistry.BLOCK_MATCHES, List.of(lx, ly, lz, Expr.Const.ofObj(bm)));
        }
        if (useCallerLevel && blockTags.size() == 1 && blockIds.isEmpty()) {
            BlockMatcher bm = new BlockMatcher(ResourceId.parse(blockTags.get(0)), true, exactStateProps);
            return new Expr.Query(OpRegistry.BLOCK_MATCHES, List.of(lx, ly, lz, Expr.Const.ofObj(bm)));
        }
        PredicateSpecs.BlockSetSpec spec = new PredicateSpecs.BlockSetSpec(blockIds, blockTags, exactStateProps);
        return new Expr.Query(OpRegistry.PRED_BLOCK_MATCHES, List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(spec)));
    }

    private static Expr lowerFluidPredicate(PredJsonNode val, Expr levelExpr, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isObject()) return null;
        PredJsonNode m = val;
        List<String> fluidIds = new ArrayList<>();
        List<String> fluidTags = new ArrayList<>();
        Map<String, String> exactStateProps = new LinkedHashMap<>();
        boolean explicitEmptyFluids = false;

        boolean hasFluidsKey = false;
        boolean hasTagKey = false;
        for (var e : m.entrySet()) {
            String k = e.getKey();
            PredJsonNode v = e.getValue();
            switch (k) {
                case "fluids", "fluid" -> {
                    hasFluidsKey = true;
                    List<String> specs = parseIdOrTagList(v);
                    if (specs == null) return null;
                    if (specs.isEmpty()) explicitEmptyFluids = true;
                    for (String s : specs) {
                        if (s.startsWith("#")) fluidTags.add(s.substring(1));
                        else fluidIds.add(s);
                    }
                }
                case "tag" -> {
                    hasTagKey = true;
                    String s = asStringOrNull(v);
                    if (s == null || s.isEmpty()) return null;
                    String norm = s.startsWith("#") ? LoweringContext.normalizeId(s.substring(1)) : LoweringContext.normalizeId(s);
                    fluidTags.add(norm);
                }
                case "state" -> {
                    if (v == null || !v.isObject()) return null;
                    for (var se : v.entrySet()) {
                        PredJsonNode sv = se.getValue();
                        if (sv == null || !sv.isPrimitive()) return null;
                        exactStateProps.put(se.getKey(), sv.asString());
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        if (hasFluidsKey && hasTagKey) {
            return null;
        }
        if (explicitEmptyFluids && fluidIds.isEmpty() && fluidTags.isEmpty()) {
            return Expr.FALSE;
        }
        PredicateSpecs.FluidSetSpec spec = new PredicateSpecs.FluidSetSpec(fluidIds, fluidTags, exactStateProps);
        return new Expr.Query(OpRegistry.PRED_FLUID_MATCHES, List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(spec)));
    }

    private static Expr lowerLightPredicate(PredJsonNode val, Expr levelExpr, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isObject()) return null;
        PredJsonNode m = val;
        for (String k : m.keySet()) {
            if (!"light".equals(k)) return null;
        }
        ScoreRange range = m.has("light") ? parseConstantIntRange(m.get("light")) : new ScoreRange(null, null);
        if (range == null) return null;
        if (range.max() != null && range.max() < 0) {
            return Expr.FALSE;
        }
        int effMin = (range.min() == null || range.min() < 0) ? 0 : range.min();
        ScoreRange effective = new ScoreRange(effMin, range.max());
        Expr lightQuery = new Expr.Query(OpRegistry.PRED_LIGHT_LEVEL, List.of(levelExpr, lx, ly, lz));
        return new Expr.InRange(lightQuery, effective);
    }

    // ---- Entity Properties ----

    private static Expr lowerEntityProperties(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_ENTITY_PROPS)) {
            return ctx.fallbackCondition(obj);
        }
        String target = asStringOrNull(obj.get("entity"));
        if (target == null || target.isEmpty()) {
            return ctx.fallbackCondition(obj);
        }
        if (!"this".equals(target)) {
            ctx.markUsesNonThisEntity();
            if (ctx.mode() == PredicateSpecs.ContextMode.COMMAND) {
                ctx.markNativeLeaf();
                return Expr.FALSE;
            }
            return ctx.fallbackCondition(obj);
        }
        ctx.markUsesThisEntity();
        Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);

        PredJsonNode predEl = obj.get("predicate");
        if (predEl == null || predEl.isNull()) {
            ctx.markNativeLeaf();
            return notNull;
        }
        if (!predEl.isObject()) {
            return ctx.fallbackCondition(obj);
        }
        PredJsonNode predObj = predEl;
        if (predObj.isEmpty()) {
            ctx.markNativeLeaf();
            return notNull;
        }

        Expr acc = notNull;
        Map<String, Object> residualPred = new LinkedHashMap<>();

        for (var entry : predObj.entrySet()) {
            String key = entry.getKey();
            String normKey = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
            PredJsonNode val = entry.getValue();
            switch (normKey) {
                case "type", "entity_type" -> {
                    List<String> specs = parseIdOrTagList(val);
                    if (specs == null) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    } else if (specs.isEmpty()) {
                        acc = Expr.and(acc, Expr.FALSE);
                        ctx.markNativeLeaf();
                    } else {
                        List<String> types = new ArrayList<>();
                        List<String> tags = new ArrayList<>();
                        for (String s : specs) {
                            if (s.startsWith("#")) tags.add(s.substring(1));
                            else types.add(s);
                        }
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_TYPE,
                                List.of(Expr.Const.ofObj(new PredicateSpecs.EntityTypeSpec(types, tags)))));
                        ctx.markNativeLeaf();
                    }
                }
                case "flags" -> {
                    if (val == null || !val.isObject()) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                        break;
                    }
                    int reqMask = 0;
                    int expMask = 0;
                    Map<String, Object> residualFlags = null;
                    for (var fe : val.entrySet()) {
                        int bit = PredicateSpecs.flagBitForName(fe.getKey());
                        Boolean want = asBoolOrNull(fe.getValue());
                        if (bit != 0 && want != null) {
                            reqMask |= bit;
                            if (want) expMask |= bit;
                        } else {
                            if (residualFlags == null) residualFlags = new LinkedHashMap<>();
                            residualFlags.put(fe.getKey(), PredJsonNode.toJavaObject(fe.getValue()));
                        }
                    }
                    if (reqMask != 0) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_FLAGS,
                                List.of(Expr.Const.ofInt(reqMask), Expr.Const.ofInt(expMask))));
                        ctx.markNativeLeaf();
                    } else if (residualFlags == null) {
                        ctx.markNativeLeaf();
                    }
                    if (residualFlags != null) {
                        residualPred.put(key, residualFlags);
                    }
                }
                case "nbt" -> {
                    String snbt = asStringOrNull(val);
                    if (snbt != null) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_NBT,
                                List.of(Expr.Const.ofObj(new PredicateSpecs.EntityNbtSpec(snbt)))));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "distance" -> {
                    ctx.markUsesOrigin();
                    DistanceParseResult dpr = parseDistanceSpec(val);
                    if (dpr == null) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    } else if (dpr.alwaysFalse) {
                        acc = Expr.FALSE;
                        ctx.markNativeLeaf();
                    } else if (dpr.alwaysTrue) {
                        if (ctx.mode() == PredicateSpecs.ContextMode.LOOT_CONTEXT) {
                            acc = Expr.and(acc, lootOriginGuard());
                        }
                        ctx.markNativeLeaf();
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_DISTANCE,
                                List.of(Expr.Const.ofObj(dpr.spec))));
                        ctx.markNativeLeaf();
                    }
                }
                case "location" -> {
                    if (val == null || !val.isObject()) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                        break;
                    }
                    PredJsonNode locObj = val;
                    if (locObj.isEmpty()) {
                        ctx.markNativeLeaf();
                        break;
                    }
                    Expr ex = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE);
                    Expr ey = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE);
                    Expr ez = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE);
                    Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
                    Map<String, Object> residualLoc = new LinkedHashMap<>();
                    Expr locExpr = lowerLocationPredicate(locObj, callerLevel, true, ex, ey, ez, residualLoc, ctx);
                    acc = Expr.and(acc, locExpr);
                    if (!residualLoc.isEmpty()) {
                        residualPred.put(key, residualLoc);
                    }
                }
                case "type_specific" -> {
                    if (val == null || !val.isObject()) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                        break;
                    }
                    PredJsonNode tsObj = val;
                    String tsType = asStringOrNull(tsObj.get("type"));
                    if (tsType != null && "minecraft:player".equals(LoweringContext.normalizeId(tsType))) {
                        Map<String, Object> residualTs = null;
                        int gmMask = PredicateSpecs.GAMEMODE_ALL;
                        boolean hasGm = false;
                        boolean gmValid = true;
                        int inputReqMask = 0;
                        int inputExpMask = 0;
                        boolean hasInput = false;

                        for (var tse : tsObj.entrySet()) {
                            String tk = tse.getKey();
                            if ("type".equals(tk)) continue;
                            if ("gamemode".equals(tk)) {
                                hasGm = true;
                                Integer parsedGm = parseGameModeMask(tse.getValue());
                                if (parsedGm != null) {
                                    gmMask = parsedGm;
                                } else {
                                    gmValid = false;
                                    if (residualTs == null) residualTs = new LinkedHashMap<>();
                                    residualTs.put(tk, PredJsonNode.toJavaObject(tse.getValue()));
                                }
                            } else if ("input".equals(tk)) {
                                if (tse.getValue() == null || !tse.getValue().isObject()) {
                                    if (residualTs == null) residualTs = new LinkedHashMap<>();
                                    residualTs.put(tk, PredJsonNode.toJavaObject(tse.getValue()));
                                } else {
                                    PredJsonNode inObj = tse.getValue();
                                    Map<String, Object> residualInput = null;
                                    for (var ie : inObj.entrySet()) {
                                        int bit = PredicateSpecs.inputBitForName(ie.getKey());
                                        Boolean want = asBoolOrNull(ie.getValue());
                                        if (bit != 0 && want != null) {
                                            inputReqMask |= bit;
                                            if (want) inputExpMask |= bit;
                                            hasInput = true;
                                        } else {
                                            if (residualInput == null) residualInput = new LinkedHashMap<>();
                                            residualInput.put(ie.getKey(), PredJsonNode.toJavaObject(ie.getValue()));
                                        }
                                    }
                                    if (inObj.isEmpty()) {
                                        hasInput = true;
                                    }
                                    if (residualInput != null) {
                                        if (residualTs == null) residualTs = new LinkedHashMap<>();
                                        residualTs.put(tk, residualInput);
                                    }
                                }
                            } else {
                                if (residualTs == null) residualTs = new LinkedHashMap<>();
                                residualTs.put(tk, PredJsonNode.toJavaObject(tse.getValue()));
                            }
                        }
                        if (hasInput) {
                            acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_PLAYER_INPUT,
                                    List.of(Expr.Const.ofInt(inputReqMask), Expr.Const.ofInt(inputExpMask))));
                            ctx.markNativeLeaf();
                        }
                        if ((hasGm && gmValid) || (!hasInput && gmValid)) {
                            acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_PLAYER_GAMEMODE,
                                    List.of(Expr.Const.ofInt(gmMask))));
                            ctx.markNativeLeaf();
                        }
                        if (residualTs != null) {
                            Map<String, Object> wrapped = new LinkedHashMap<>();
                            wrapped.put("type", "minecraft:player");
                            wrapped.putAll(residualTs);
                            residualPred.put(key, wrapped);
                        }
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "effects" -> {
                    if (val == null || !val.isObject()) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                        break;
                    }
                    List<String> simpleEffects = new ArrayList<>();
                    Map<String, Object> complexEffects = null;
                    for (var ee : val.entrySet()) {
                        String effId = LoweringContext.normalizeId(ee.getKey());
                        PredJsonNode effCrit = ee.getValue();
                        if (effCrit != null && effCrit.isObject() && effCrit.isEmpty()) {
                            simpleEffects.add(effId);
                        } else {
                            if (complexEffects == null) complexEffects = new LinkedHashMap<>();
                            complexEffects.put(ee.getKey(), PredJsonNode.toJavaObject(effCrit));
                        }
                    }
                    if (!simpleEffects.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_EFFECTS,
                                List.of(Expr.Const.ofObj(new PredicateSpecs.EffectListSpec(simpleEffects)))));
                        ctx.markNativeLeaf();
                    } else if (complexEffects == null) {
                        ctx.markNativeLeaf();
                    }
                    if (complexEffects != null) {
                        residualPred.put(key, complexEffects);
                    }
                }
                case "team" -> {
                    String teamName = asStringOrNull(val);
                    if (teamName != null) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_TEAM,
                                List.of(Expr.Const.ofString(teamName))));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "stepping_on" -> {
                    if (val == null || !val.isObject()) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                        break;
                    }
                    PredJsonNode stepObj = val;
                    Expr readyExpr = new Expr.Query(OpRegistry.PRED_STEPPING_ON_READY, List.of());
                    if (stepObj.isEmpty()) {
                        acc = Expr.and(acc, readyExpr);
                        ctx.markNativeLeaf();
                        break;
                    }
                    Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
                    Expr onX = new Expr.Query(OpRegistry.PRED_ENTITY_ON_POS_X, List.of());
                    Expr onY = new Expr.Query(OpRegistry.PRED_ENTITY_ON_POS_Y, List.of());
                    Expr onZ = new Expr.Query(OpRegistry.PRED_ENTITY_ON_POS_Z, List.of());
                    Map<String, Object> residualStep = new LinkedHashMap<>();
                    Expr stepLocExpr = lowerLocationPredicate(stepObj, callerLevel, true, onX, onY, onZ, residualStep, ctx);
                    if (residualStep.size() == stepObj.size()) {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    } else {
                        acc = Expr.and(acc, Expr.and(readyExpr, stepLocExpr));
                        if (!residualStep.isEmpty()) {
                            residualPred.put(key, residualStep);
                        }
                    }
                }
                case "periodic_tick" -> {
                    Integer period = asIntOrNull(val);
                    if (period != null && period > 0) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_PERIODIC_TICK,
                                List.of(Expr.Const.ofInt(period))));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "vehicle" -> {
                    if (val != null && val.isObject() && val.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_VEHICLE, List.of()));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "passenger" -> {
                    if (val != null && val.isObject() && val.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_PASSENGER, List.of()));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                case "targeted_entity" -> {
                    if (val != null && val.isObject() && val.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_TARGET, List.of()));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.put(key, PredJsonNode.toJavaObject(val));
                    }
                }
                default -> residualPred.put(key, PredJsonNode.toJavaObject(val));
            }
        }

        if (acc.equals(Expr.FALSE)) {
            return Expr.FALSE;
        }
        if (residualPred.isEmpty()) {
            return acc;
        }
        if (residualPred.size() == predObj.size() && acc.equals(notNull)) {
            return ctx.fallbackCondition(obj);
        }
        Map<String, Object> residualCondition = new LinkedHashMap<>();
        String condKey = (obj.has("type") && !obj.has("condition")) ? "type" : "condition";
        residualCondition.put(condKey, "minecraft:entity_properties");
        residualCondition.put("entity", "this");
        residualCondition.put("predicate", residualPred);
        return Expr.and(acc, ctx.fallbackCondition(PredJsonNode.ofJavaTree(residualCondition)));
    }

    // ---- Combat / Loot-Only Conditions ----

    private static Expr lowerDamageSourceProperties(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_DAMAGE_SRC)) {
            return ctx.fallbackCondition(obj);
        }
        if (ctx.mode() == PredicateSpecs.ContextMode.COMMAND) {
            ctx.markNativeLeaf();
            return Expr.FALSE;
        }
        return ctx.fallbackCondition(obj);
    }

    private static Expr lowerKilledByPlayer(PredJsonNode obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_KILLED_BY)) {
            return ctx.fallbackCondition(obj);
        }
        if (ctx.mode() == PredicateSpecs.ContextMode.COMMAND) {
            ctx.markNativeLeaf();
            return Expr.FALSE;
        }
        return ctx.fallbackCondition(obj);
    }

    // ---- NumberProvider, IntRange, DoubleBounds & Gson Extraction Helpers ----

    private static Expr lowerIntRange(Expr valueExpr, PredJsonNode rangeEl, LoweringContext ctx) {
        if (rangeEl == null || rangeEl.isNull()) return null;
        boolean exactInt = ctx.exactIntSchema();
        Number exactNum = asNumberOrNull(rangeEl);
        if (exactNum != null) {
            if (exactInt) {
                Integer exact = asIntOrNull(rangeEl);
                return exact == null ? null : Expr.eq(valueExpr, Expr.Const.ofInt(exact));
            }
            double d = exactNum.doubleValue();
            if (!Double.isFinite(d)) return null;
            return Expr.eq(valueExpr, Expr.Const.ofInt(Math.round((float) d)));
        }
        if (!rangeEl.isObject()) return null;
        PredJsonNode m = rangeEl;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        PredJsonNode minEl = m.get("min");
        PredJsonNode maxEl = m.get("max");
        if (minEl == null && maxEl == null) {
            return Expr.TRUE;
        }
        Integer cMin = minEl == null ? null : extractConstantInt(minEl, exactInt);
        Integer cMax = maxEl == null ? null : extractConstantInt(maxEl, exactInt);
        if ((minEl == null || cMin != null) && (maxEl == null || cMax != null)) {
            if (cMin != null && cMin.equals(cMax)) {
                return Expr.eq(valueExpr, Expr.Const.ofInt(cMin));
            }
            return new Expr.InRange(valueExpr, new ScoreRange(cMin, cMax));
        }
        Expr acc = Expr.TRUE;
        if (minEl != null) {
            Expr minExpr = lowerIntNumberProvider(minEl, ctx);
            if (minExpr == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.GE, valueExpr, minExpr, ValueType.BOOL));
        }
        if (maxEl != null) {
            Expr maxExpr = lowerIntNumberProvider(maxEl, ctx);
            if (maxExpr == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.LE, valueExpr, maxExpr, ValueType.BOOL));
        }
        return acc;
    }

    private static Expr lowerIntNumberProvider(PredJsonNode el, LoweringContext ctx) {
        if (el == null || el.isNull()) return null;
        boolean exactInt = ctx.exactIntSchema();
        Number n = asNumberOrNull(el);
        if (n != null) {
            if (exactInt) {
                Integer exact = asIntOrNull(el);
                return exact == null ? null : Expr.Const.ofInt(exact);
            }
            double d = n.doubleValue();
            return Double.isFinite(d) ? Expr.Const.ofInt(Math.round((float) d)) : null;
        }
        if (!el.isObject()) return null;
        PredJsonNode m = el;
        String typeRaw = asStringOrNull(m.get("type"));
        if (typeRaw == null) return null;
        String type = LoweringContext.normalizeId(typeRaw);
        return switch (type) {
            case "minecraft:constant" -> {
                if (!LoweringContext.hasOnlyAllowedKeys(m, Set.of("type", "value"))) yield null;
                if (exactInt) {
                    Integer exact = asIntOrNull(m.get("value"));
                    yield exact == null ? null : Expr.Const.ofInt(exact);
                }
                Double d = asDoubleOrNull(m.get("value"));
                yield d == null ? null : Expr.Const.ofInt(Math.round(d.floatValue()));
            }
            case "minecraft:score" -> lowerScoreboardValueInt(m, ctx);
            default -> null;
        };
    }

    private static Expr lowerFloatNumberProvider(PredJsonNode el, LoweringContext ctx) {
        if (el == null || el.isNull()) return null;
        Number n = asNumberOrNull(el);
        if (n != null) {
            float f = n.floatValue();
            return Float.isFinite(f) ? Expr.Const.ofFloat(f) : null;
        }
        if (!el.isObject()) return null;
        PredJsonNode m = el;
        String typeRaw = asStringOrNull(m.get("type"));
        if (typeRaw == null) return null;
        String type = LoweringContext.normalizeId(typeRaw);
        return switch (type) {
            case "minecraft:constant" -> {
                if (!LoweringContext.hasOnlyAllowedKeys(m, Set.of("type", "value"))) yield null;
                Double d = asDoubleOrNull(m.get("value"));
                yield d == null ? null : Expr.Const.ofFloat(d.floatValue());
            }
            case "minecraft:score" -> {
                Expr rawScore = lowerScoreboardRawLoad(m, ctx);
                if (rawScore == null) yield null;
                float scale = 1.0f;
                if (m.has("scale")) {
                    Double sd = asDoubleOrNull(m.get("scale"));
                    if (sd == null) yield null;
                    scale = sd.floatValue();
                }
                Expr asFloat = new Expr.Unary(Expr.UnaryOp.TO_FLOAT, rawScore, ValueType.FLOAT);
                yield scale == 1.0f ? asFloat : Expr.mul(asFloat, Expr.Const.ofFloat(scale), ValueType.FLOAT);
            }
            default -> null;
        };
    }

    private static Expr lowerScoreboardValueInt(PredJsonNode m, LoweringContext ctx) {
        Expr rawScore = lowerScoreboardRawLoad(m, ctx);
        if (rawScore == null) return null;
        if (ctx.exactIntSchema()) {
            // MC 26.3+ ints.ScoreboardValue returns exact 32-bit int without float scale rounding.
            if (m.has("scale")) return null;
            return rawScore;
        }
        float scale = 1.0f;
        if (m.has("scale")) {
            Double sd = asDoubleOrNull(m.get("scale"));
            if (sd == null) return null;
            scale = sd.floatValue();
        }
        return new Expr.Query(OpRegistry.PRED_ROUND_SCALED, List.of(rawScore, Expr.Const.ofFloat(scale)));
    }

    private static Expr lowerScoreboardRawLoad(PredJsonNode m, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(m, Set.of("type", "target", "score", "scale"))) {
            return null;
        }
        String objective = asStringOrNull(m.get("score"));
        if (objective == null || objective.isEmpty()) return null;
        PredJsonNode targetEl = m.get("target");
        ScoreHolder holder;
        String targetStr = asStringOrNull(targetEl);
        if (targetStr != null) {
            if ("this".equals(targetStr)) {
                ctx.markUsesThisEntity();
                holder = ScoreHolder.SELF;
            } else {
                ctx.markUsesNonThisEntity();
                if (ctx.mode() == PredicateSpecs.ContextMode.COMMAND) return Expr.ZERO_INT;
                return null;
            }
        } else if (targetEl != null && targetEl.isObject()) {
            PredJsonNode tm = targetEl;
            String tTypeRaw = asStringOrNull(tm.get("type"));
            String tType = tTypeRaw == null ? "" : LoweringContext.normalizeId(tTypeRaw);
            if ("minecraft:fixed".equals(tType)) {
                if (!LoweringContext.hasOnlyAllowedKeys(tm, Set.of("type", "name"))) return null;
                String name = asStringOrNull(tm.get("name"));
                if (name == null || name.isEmpty()) return null;
                holder = new ScoreHolder.Named(name);
            } else if ("minecraft:context".equals(tType)) {
                if (!LoweringContext.hasOnlyAllowedKeys(tm, Set.of("type", "target"))) return null;
                String ctxTarget = asStringOrNull(tm.get("target"));
                if (ctxTarget == null) return null;
                if ("this".equals(ctxTarget)) {
                    ctx.markUsesThisEntity();
                    holder = ScoreHolder.SELF;
                } else {
                    ctx.markUsesNonThisEntity();
                    if (ctx.mode() == PredicateSpecs.ContextMode.COMMAND) return Expr.ZERO_INT;
                    return null;
                }
            } else {
                return null;
            }
        } else {
            return null;
        }
        ScoreSlot slot = new ScoreSlot(holder, objective, ctx.isDummyObjective(objective));
        return new Expr.Load(new StateLoc.Score(slot), ValueType.INT);
    }

    private static Integer extractConstantInt(PredJsonNode el, boolean exactInt) {
        Number n = asNumberOrNull(el);
        if (n != null) {
            if (exactInt) {
                return asIntOrNull(el);
            }
            double d = n.doubleValue();
            return Double.isFinite(d) ? Math.round((float) d) : null;
        }
        if (el != null && el.isObject()) {
            PredJsonNode m = el;
            String type = asStringOrNull(m.get("type"));
            if (type != null && "minecraft:constant".equals(LoweringContext.normalizeId(type))
                    && LoweringContext.hasOnlyAllowedKeys(m, Set.of("type", "value"))) {
                if (exactInt) {
                    return asIntOrNull(m.get("value"));
                }
                Double d = asDoubleOrNull(m.get("value"));
                return d == null ? null : Math.round(d.floatValue());
            }
        }
        return null;
    }

    private static ScoreRange parseConstantIntRange(PredJsonNode el) {
        Number n = asNumberOrNull(el);
        if (n != null) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? ScoreRange.exact(Math.round((float) d)) : null;
        }
        if (el == null || !el.isObject()) return null;
        PredJsonNode m = el;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        Integer min = m.has("min") ? asIntOrNull(m.get("min")) : null;
        Integer max = m.has("max") ? asIntOrNull(m.get("max")) : null;
        if (m.has("min") && min == null) return null;
        if (m.has("max") && max == null) return null;
        return new ScoreRange(min, max);
    }

    private static Expr lowerDoubleBounds(Expr valueExpr, PredJsonNode boundsEl) {
        Number n = asNumberOrNull(boundsEl);
        if (n != null) {
            double v = n.doubleValue();
            if (!Double.isFinite(v)) return null;
            return Expr.and(
                    new Expr.Binary(Expr.BinaryOp.GE, valueExpr, Expr.Const.ofDouble(v), ValueType.BOOL),
                    new Expr.Binary(Expr.BinaryOp.LE, valueExpr, Expr.Const.ofDouble(v), ValueType.BOOL));
        }
        if (boundsEl == null || !boundsEl.isObject()) return null;
        PredJsonNode m = boundsEl;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        Expr acc = Expr.TRUE;
        if (m.has("min")) {
            Double min = asDoubleOrNull(m.get("min"));
            if (min == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.GE, valueExpr, Expr.Const.ofDouble(min), ValueType.BOOL));
        }
        if (m.has("max")) {
            Double max = asDoubleOrNull(m.get("max"));
            if (max == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.LE, valueExpr, Expr.Const.ofDouble(max), ValueType.BOOL));
        }
        return acc;
    }

    private record DistanceParseResult(PredicateSpecs.DistanceSpec spec, boolean alwaysTrue, boolean alwaysFalse) {}

    private static DistanceParseResult parseDistanceSpec(PredJsonNode val) {
        if (val == null || !val.isObject()) return null;
        PredJsonNode m = val;
        double minX = Double.NaN, maxX = Double.NaN;
        double minY = Double.NaN, maxY = Double.NaN;
        double minZ = Double.NaN, maxZ = Double.NaN;
        double minHSq = Double.NaN, maxHSq = Double.NaN;
        double minASq = Double.NaN, maxASq = Double.NaN;
        boolean anyBound = false;

        for (var e : m.entrySet()) {
            double[] mm = parseDoubleMinMax(e.getValue());
            if (mm == null) return null;
            double lo = mm[0], hi = mm[1];
            if (!Double.isNaN(hi) && hi < 0.0) {
                return new DistanceParseResult(null, false, true);
            }
            if (!Double.isNaN(lo) && lo <= 0.0) {
                lo = Double.NaN;
            }
            if (!Double.isNaN(lo) && !Double.isNaN(hi) && lo > hi) {
                return new DistanceParseResult(null, false, true);
            }
            switch (e.getKey()) {
                case "x" -> { minX = lo; maxX = hi; if (!Double.isNaN(lo) || !Double.isNaN(hi)) anyBound = true; }
                case "y" -> { minY = lo; maxY = hi; if (!Double.isNaN(lo) || !Double.isNaN(hi)) anyBound = true; }
                case "z" -> { minZ = lo; maxZ = hi; if (!Double.isNaN(lo) || !Double.isNaN(hi)) anyBound = true; }
                case "horizontal" -> {
                    minHSq = Double.isNaN(lo) ? Double.NaN : lo * lo;
                    maxHSq = Double.isNaN(hi) ? Double.NaN : hi * hi;
                    if (!Double.isNaN(minHSq) || !Double.isNaN(maxHSq)) anyBound = true;
                }
                case "absolute" -> {
                    minASq = Double.isNaN(lo) ? Double.NaN : lo * lo;
                    maxASq = Double.isNaN(hi) ? Double.NaN : hi * hi;
                    if (!Double.isNaN(minASq) || !Double.isNaN(maxASq)) anyBound = true;
                }
                default -> { return null; }
            }
        }
        if (!anyBound) {
            return new DistanceParseResult(null, true, false);
        }
        return new DistanceParseResult(
                new PredicateSpecs.DistanceSpec(minX, maxX, minY, maxY, minZ, maxZ, minHSq, maxHSq, minASq, maxASq),
                false, false);
    }

    private static double[] parseDoubleMinMax(PredJsonNode el) {
        Number n = asNumberOrNull(el);
        if (n != null) {
            double v = n.doubleValue();
            return Double.isFinite(v) ? new double[]{v, v} : null;
        }
        if (el == null || !el.isObject()) return null;
        PredJsonNode m = el;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        double lo = Double.NaN, hi = Double.NaN;
        if (m.has("min")) {
            Double d = asDoubleOrNull(m.get("min"));
            if (d == null) return null;
            lo = d;
        }
        if (m.has("max")) {
            Double d = asDoubleOrNull(m.get("max"));
            if (d == null) return null;
            hi = d;
        }
        return new double[]{lo, hi};
    }

    private static List<String> parseIdOrTagList(PredJsonNode val) {
        String single = asStringOrNull(val);
        if (single != null && !single.isEmpty()) {
            return List.of(LoweringContext.normalizeIdOrTag(single));
        }
        if (val != null && val.isArray()) {
            PredJsonNode arr = val;
            List<String> out = new ArrayList<>(arr.size());
            for (PredJsonNode item : arr.elements()) {
                String s = asStringOrNull(item);
                if (s == null || s.isEmpty()) return null;
                out.add(LoweringContext.normalizeIdOrTag(s));
            }
            return List.copyOf(out);
        }
        return null;
    }

    private static Integer parseGameModeMask(PredJsonNode val) {
        String single = asStringOrNull(val);
        if (single != null) {
            int bit = PredicateSpecs.gameModeBit(single);
            return bit == 0 ? null : bit;
        }
        if (val != null && val.isArray()) {
            int mask = 0;
            for (PredJsonNode item : val.elements()) {
                String s = asStringOrNull(item);
                if (s == null) return null;
                int bit = PredicateSpecs.gameModeBit(s);
                if (bit == 0) return null;
                mask |= bit;
            }
            return mask;
        }
        return null;
    }

    // ---- Strict Primitive Helpers (No Silent String-to-Number Coercion!) ----

    static String asStringOrNull(PredJsonNode el) {
        if (el != null && el.isPrimitive() && el.isString()) {
            return el.asString();
        }
        return null;
    }

    static boolean isNonEmptyNonTagString(PredJsonNode el) {
        String s = asStringOrNull(el);
        return s != null && !s.isEmpty() && !s.startsWith("#");
    }

    static Boolean asBoolOrNull(PredJsonNode el) {
        if (el != null && el.isPrimitive() && el.isBoolean()) {
            return el.asBoolean();
        }
        return null;
    }

    static Number asNumberOrNull(PredJsonNode el) {
        if (el != null && el.isPrimitive() && el.isNumber()) {
            return el.asNumber();
        }
        return null;
    }

    static Integer asIntOrNull(PredJsonNode el) {
        Number n = asNumberOrNull(el);
        if (n == null) return null;
        double d = n.doubleValue();
        if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
            return (int) d;
        }
        return null;
    }

    static Long asLongOrNull(PredJsonNode el) {
        Number n = asNumberOrNull(el);
        if (n == null) return null;
        if (n instanceof Long l) return l;
        if (n instanceof Integer i) return i.longValue();
        double d = n.doubleValue();
        if (Double.isFinite(d) && d == Math.rint(d) && d >= Long.MIN_VALUE && d <= Long.MAX_VALUE) {
            return (long) d;
        }
        return null;
    }

    static Double asDoubleOrNull(PredJsonNode el) {
        Number n = asNumberOrNull(el);
        if (n == null) return null;
        double d = n.doubleValue();
        return Double.isFinite(d) ? d : null;
    }
}
