package com.mcfjit.frontend.predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.mcfjit.frontend.predicate.ConditionHandler.LoweringContext;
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
import com.mcfjit.ir.parser.PredicateLowerer;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Modular built-in {@link ConditionHandler} implementations consuming Gson {@link JsonObject}s
 * directly with strict fail-closed unknown-key checks on every condition object (ADR-8).
 */
final class BuiltInConditionHandlers {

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

    private BuiltInConditionHandlers() {}

    static Map<String, ConditionHandler> defaultHandlers() {
        Map<String, ConditionHandler> map = new LinkedHashMap<>();
        map.put("minecraft:all_of", BuiltInConditionHandlers::lowerAllOf);
        map.put("minecraft:any_of", BuiltInConditionHandlers::lowerAnyOf);
        map.put("minecraft:alternative", BuiltInConditionHandlers::lowerAnyOf);
        map.put("minecraft:inverted", BuiltInConditionHandlers::lowerInverted);
        map.put("minecraft:reference", BuiltInConditionHandlers::lowerReference);
        map.put("minecraft:time_check", BuiltInConditionHandlers::lowerTimeCheck);
        map.put("minecraft:weather_check", BuiltInConditionHandlers::lowerWeatherCheck);
        map.put("minecraft:random_chance", BuiltInConditionHandlers::lowerRandomChance);
        map.put("minecraft:entity_scores", BuiltInConditionHandlers::lowerEntityScores);
        map.put("minecraft:value_check", BuiltInConditionHandlers::lowerValueCheck);
        map.put("minecraft:location_check", BuiltInConditionHandlers::lowerLocationCheck);
        map.put("minecraft:entity_properties", BuiltInConditionHandlers::lowerEntityProperties);
        map.put("minecraft:damage_source_properties", BuiltInConditionHandlers::lowerDamageSourceProperties);
        map.put("minecraft:killed_by_player", BuiltInConditionHandlers::lowerKilledByPlayer);
        return map;
    }

    // ---- Logical Combinators & References ----

    private static Expr lowerAllOf(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_TERMS)) {
            return ctx.fallbackCondition(obj);
        }
        return lowerCombinatorTerms(obj, true, ctx);
    }

    private static Expr lowerAnyOf(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_TERMS)) {
            return ctx.fallbackCondition(obj);
        }
        return lowerCombinatorTerms(obj, false, ctx);
    }

    private static Expr lowerCombinatorTerms(JsonObject obj, boolean isAnd, LoweringContext ctx) {
        JsonElement termsEl = obj.get("terms");
        if (termsEl == null || termsEl.isJsonNull()) {
            return ctx.fallbackCondition(obj);
        }
        if (termsEl.isJsonArray()) {
            JsonArray arr = termsEl.getAsJsonArray();
            List<JsonElement> list = new ArrayList<>(arr.size());
            for (JsonElement item : arr) {
                list.add(item);
            }
            return ctx.lowerTermList(list, isAnd, obj);
        }
        if (termsEl.isJsonObject() || isNonEmptyNonTagString(termsEl)) {
            return ctx.lowerTermList(List.of(termsEl), isAnd, obj);
        }
        return ctx.fallbackCondition(obj);
    }

    private static Expr lowerInverted(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_INVERTED)) {
            return ctx.fallbackCondition(obj);
        }
        JsonElement term = obj.get("term");
        if (term == null || term.isJsonNull()) {
            return ctx.fallbackCondition(obj);
        }
        return Expr.not(ctx.lowerChild(term));
    }

    private static Expr lowerReference(JsonObject obj, LoweringContext ctx) {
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

    private static Expr lowerTimeCheck(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_TIME_CHECK)) {
            return ctx.fallbackCondition(obj);
        }
        if (obj.has("clock")) {
            String clk = asStringOrNull(obj.get("clock"));
            if (clk == null || !("minecraft:overworld".equals(clk) || "overworld".equals(clk))) {
                return ctx.fallbackCondition(obj);
            }
        }
        JsonElement valEl = obj.get("value");
        if (valEl == null || valEl.isJsonNull()) {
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

    private static Expr lowerWeatherCheck(JsonObject obj, LoweringContext ctx) {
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

    private static Expr lowerRandomChance(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_RANDOM)) {
            return ctx.fallbackCondition(obj);
        }
        JsonElement chanceEl = obj.get("chance");
        if (chanceEl == null || chanceEl.isJsonNull()) {
            return ctx.fallbackCondition(obj);
        }
        if (ctx.mode() == PredicateLowerer.ContextMode.LOOT_CONTEXT) {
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

    private static Expr lowerEntityScores(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_SCORES)) {
            return ctx.fallbackCondition(obj);
        }
        String target = asStringOrNull(obj.get("entity"));
        JsonElement scoresEl = obj.get("scores");
        if (target == null || target.isEmpty() || scoresEl == null || !scoresEl.isJsonObject()) {
            return ctx.fallbackCondition(obj);
        }
        if (!"this".equals(target)) {
            ctx.markUsesNonThisEntity();
            if (ctx.mode() == PredicateLowerer.ContextMode.COMMAND) {
                ctx.markNativeLeaf();
                return Expr.FALSE;
            }
            return ctx.fallbackCondition(obj);
        }
        ctx.markUsesThisEntity();
        Expr acc = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);
        JsonObject scoresObj = scoresEl.getAsJsonObject();
        JsonObject residualScores = null;
        int residualCount = 0;

        for (var e : scoresObj.entrySet()) {
            String objective = e.getKey();
            ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, objective, ctx.isDummyObjective(objective));
            StateLoc.Score scoreLoc = new StateLoc.Score(slot);
            Expr loadScore = new Expr.Load(scoreLoc, ValueType.INT);
            Expr rangeCheck = lowerIntRange(loadScore, e.getValue(), ctx);
            if (rangeCheck == null) {
                if (residualScores == null) residualScores = new JsonObject();
                residualScores.add(objective, e.getValue().deepCopy());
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
            JsonObject residual = new JsonObject();
            residual.addProperty(condKey, "minecraft:entity_scores");
            residual.addProperty("entity", "this");
            residual.add("scores", residualScores);
            acc = Expr.and(acc, ctx.fallbackCondition(residual));
        } else if (scoresObj.isEmpty()) {
            ctx.markNativeLeaf();
        }
        return acc;
    }

    private static Expr lowerValueCheck(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_VALUE_CHECK)) {
            return ctx.fallbackCondition(obj);
        }
        JsonElement valEl = obj.get("value");
        JsonElement rangeEl = obj.get("range");
        if (valEl == null || valEl.isJsonNull() || rangeEl == null || rangeEl.isJsonNull()) {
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

    private static Expr lowerLocationCheck(JsonObject obj, LoweringContext ctx) {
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
        JsonElement predEl = obj.get("predicate");
        if (predEl == null || predEl.isJsonNull()) {
            ctx.markNativeLeaf();
            return ctx.mode() == PredicateLowerer.ContextMode.LOOT_CONTEXT ? lootOriginGuard() : Expr.TRUE;
        }
        if (!predEl.isJsonObject()) {
            return ctx.fallbackCondition(obj);
        }
        JsonObject predObj = predEl.getAsJsonObject();
        if (predObj.isEmpty()) {
            ctx.markNativeLeaf();
            return ctx.mode() == PredicateLowerer.ContextMode.LOOT_CONTEXT ? lootOriginGuard() : Expr.TRUE;
        }

        Expr lx = offsetCoord(StateLoc.CTX_X, ox);
        Expr ly = offsetCoord(StateLoc.CTX_Y, oy);
        Expr lz = offsetCoord(StateLoc.CTX_Z, oz);

        JsonObject residualLoc = new JsonObject();
        Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
        Expr nativeExpr = lowerLocationPredicate(predObj, callerLevel, true, lx, ly, lz, residualLoc, ctx);

        if (residualLoc.isEmpty()) {
            if (ctx.mode() == PredicateLowerer.ContextMode.LOOT_CONTEXT
                    && !nativeExpr.equals(Expr.FALSE)
                    && !exprReferencesOrigin(nativeExpr)) {
                return Expr.and(lootOriginGuard(), nativeExpr);
            }
            return nativeExpr;
        }
        if (residualLoc.size() == predObj.size()) {
            return ctx.fallbackCondition(obj);
        }
        JsonObject residualCheck = new JsonObject();
        String condKey = (obj.has("type") && !obj.has("condition")) ? "type" : "condition";
        residualCheck.addProperty(condKey, "minecraft:location_check");
        if (ox != 0) residualCheck.addProperty("offsetX", ox);
        if (oy != 0) residualCheck.addProperty("offsetY", oy);
        if (oz != 0) residualCheck.addProperty("offsetZ", oz);
        residualCheck.add("predicate", residualLoc);
        return Expr.and(nativeExpr, ctx.fallbackCondition(residualCheck));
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
            JsonObject predObj,
            Expr levelExpr,
            boolean useCallerLevel,
            Expr lx, Expr ly, Expr lz,
            JsonObject residualLoc,
            LoweringContext ctx
    ) {
        Expr acc = Expr.TRUE;
        for (var entry : predObj.entrySet()) {
            String key = entry.getKey();
            JsonElement val = entry.getValue();
            switch (key) {
                case "position" -> {
                    Expr posExpr = lowerPositionPredicate(val, lx, ly, lz);
                    if (posExpr == null) {
                        residualLoc.add(key, val.deepCopy());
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
                        residualLoc.add(key, val.deepCopy());
                    }
                }
                case "biomes", "biome" -> {
                    List<String> biomes = parseIdOrTagList(val);
                    if (biomes == null) {
                        residualLoc.add(key, val.deepCopy());
                    } else if (biomes.isEmpty()) {
                        acc = Expr.and(acc, Expr.FALSE);
                        ctx.markNativeLeaf();
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_BIOME_MATCHES,
                                List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(biomes))));
                        ctx.markNativeLeaf();
                    }
                }
                case "block" -> {
                    Expr blkExpr = lowerBlockPredicate(val, levelExpr, useCallerLevel, lx, ly, lz);
                    if (blkExpr == null) {
                        residualLoc.add(key, val.deepCopy());
                    } else {
                        acc = Expr.and(acc, blkExpr);
                        ctx.markNativeLeaf();
                    }
                }
                case "light" -> {
                    Expr lightExpr = lowerLightPredicate(val, levelExpr, lx, ly, lz);
                    if (lightExpr == null) {
                        residualLoc.add(key, val.deepCopy());
                    } else {
                        acc = Expr.and(acc, lightExpr);
                        ctx.markNativeLeaf();
                    }
                }
                case "can_see_sky" -> {
                    Boolean want = asBoolOrNull(val);
                    if (want == null) {
                        residualLoc.add(key, val.deepCopy());
                    } else {
                        Expr q = new Expr.Query(OpRegistry.PRED_CAN_SEE_SKY, List.of(levelExpr, lx, ly, lz));
                        acc = Expr.and(acc, want ? q : Expr.not(q));
                        ctx.markNativeLeaf();
                    }
                }
                case "smokey", "smoky" -> {
                    Boolean want = asBoolOrNull(val);
                    if (want == null) {
                        residualLoc.add(key, val.deepCopy());
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_IS_SMOKEY,
                                List.of(levelExpr, lx, ly, lz, Expr.Const.ofBool(want))));
                        ctx.markNativeLeaf();
                    }
                }
                case "fluid" -> {
                    Expr fluidExpr = lowerFluidPredicate(val, levelExpr, lx, ly, lz);
                    if (fluidExpr == null) {
                        residualLoc.add(key, val.deepCopy());
                    } else {
                        acc = Expr.and(acc, fluidExpr);
                        ctx.markNativeLeaf();
                    }
                }
                default -> residualLoc.add(key, val.deepCopy());
            }
        }
        return acc;
    }

    private static Expr lowerPositionPredicate(JsonElement val, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isJsonObject()) return null;
        JsonObject m = val.getAsJsonObject();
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

    private static Expr lowerBlockPredicate(JsonElement val, Expr levelExpr, boolean useCallerLevel, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isJsonObject()) return null;
        JsonObject m = val.getAsJsonObject();
        List<String> blockIds = new ArrayList<>();
        List<String> blockTags = new ArrayList<>();
        Map<String, String> exactStateProps = new LinkedHashMap<>();
        boolean explicitEmptyBlocks = false;

        for (var e : m.entrySet()) {
            String k = e.getKey();
            JsonElement v = e.getValue();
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
                    if (v == null || !v.isJsonObject()) return null;
                    for (var se : v.getAsJsonObject().entrySet()) {
                        JsonElement sv = se.getValue();
                        if (sv == null || !sv.isJsonPrimitive()) return null;
                        exactStateProps.put(se.getKey(), sv.getAsJsonPrimitive().getAsString());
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
        PredicateLowerer.BlockSetSpec spec = new PredicateLowerer.BlockSetSpec(blockIds, blockTags, exactStateProps);
        return new Expr.Query(OpRegistry.PRED_BLOCK_MATCHES, List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(spec)));
    }

    private static Expr lowerFluidPredicate(JsonElement val, Expr levelExpr, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isJsonObject()) return null;
        JsonObject m = val.getAsJsonObject();
        List<String> fluidIds = new ArrayList<>();
        List<String> fluidTags = new ArrayList<>();
        Map<String, String> exactStateProps = new LinkedHashMap<>();
        boolean explicitEmptyFluids = false;

        for (var e : m.entrySet()) {
            String k = e.getKey();
            JsonElement v = e.getValue();
            switch (k) {
                case "fluids" -> {
                    List<String> specs = parseIdOrTagList(v);
                    if (specs == null) return null;
                    if (specs.isEmpty()) explicitEmptyFluids = true;
                    for (String s : specs) {
                        if (s.startsWith("#")) fluidTags.add(s.substring(1));
                        else fluidIds.add(s);
                    }
                }
                case "state" -> {
                    if (v == null || !v.isJsonObject()) return null;
                    for (var se : v.getAsJsonObject().entrySet()) {
                        JsonElement sv = se.getValue();
                        if (sv == null || !sv.isJsonPrimitive()) return null;
                        exactStateProps.put(se.getKey(), sv.getAsJsonPrimitive().getAsString());
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        if (explicitEmptyFluids && fluidIds.isEmpty() && fluidTags.isEmpty()) {
            return Expr.FALSE;
        }
        PredicateLowerer.FluidSetSpec spec = new PredicateLowerer.FluidSetSpec(fluidIds, fluidTags, exactStateProps);
        return new Expr.Query(OpRegistry.PRED_FLUID_MATCHES, List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(spec)));
    }

    private static Expr lowerLightPredicate(JsonElement val, Expr levelExpr, Expr lx, Expr ly, Expr lz) {
        if (val == null || !val.isJsonObject()) return null;
        JsonObject m = val.getAsJsonObject();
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

    private static Expr lowerEntityProperties(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_ENTITY_PROPS)) {
            return ctx.fallbackCondition(obj);
        }
        String target = asStringOrNull(obj.get("entity"));
        if (target == null || target.isEmpty()) {
            return ctx.fallbackCondition(obj);
        }
        if (!"this".equals(target)) {
            ctx.markUsesNonThisEntity();
            if (ctx.mode() == PredicateLowerer.ContextMode.COMMAND) {
                ctx.markNativeLeaf();
                return Expr.FALSE;
            }
            return ctx.fallbackCondition(obj);
        }
        ctx.markUsesThisEntity();
        Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);

        JsonElement predEl = obj.get("predicate");
        if (predEl == null || predEl.isJsonNull()) {
            ctx.markNativeLeaf();
            return notNull;
        }
        if (!predEl.isJsonObject()) {
            return ctx.fallbackCondition(obj);
        }
        JsonObject predObj = predEl.getAsJsonObject();
        if (predObj.isEmpty()) {
            ctx.markNativeLeaf();
            return notNull;
        }

        Expr acc = notNull;
        JsonObject residualPred = new JsonObject();

        for (var entry : predObj.entrySet()) {
            String key = entry.getKey();
            String normKey = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
            JsonElement val = entry.getValue();
            switch (normKey) {
                case "type", "entity_type" -> {
                    List<String> specs = parseIdOrTagList(val);
                    if (specs == null) {
                        residualPred.add(key, val.deepCopy());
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
                                List.of(Expr.Const.ofObj(new PredicateLowerer.EntityTypeSpec(types, tags)))));
                        ctx.markNativeLeaf();
                    }
                }
                case "flags" -> {
                    if (val == null || !val.isJsonObject()) {
                        residualPred.add(key, val.deepCopy());
                        break;
                    }
                    int reqMask = 0;
                    int expMask = 0;
                    JsonObject residualFlags = null;
                    for (var fe : val.getAsJsonObject().entrySet()) {
                        int bit = PredicateLowerer.flagBitForName(fe.getKey());
                        Boolean want = asBoolOrNull(fe.getValue());
                        if (bit != 0 && want != null) {
                            reqMask |= bit;
                            if (want) expMask |= bit;
                        } else {
                            if (residualFlags == null) residualFlags = new JsonObject();
                            residualFlags.add(fe.getKey(), fe.getValue().deepCopy());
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
                        residualPred.add(key, residualFlags);
                    }
                }
                case "nbt" -> {
                    String snbt = asStringOrNull(val);
                    if (snbt != null) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_NBT,
                                List.of(Expr.Const.ofString(snbt))));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.add(key, val.deepCopy());
                    }
                }
                case "distance" -> {
                    ctx.markUsesOrigin();
                    DistanceParseResult dpr = parseDistanceSpec(val);
                    if (dpr == null) {
                        residualPred.add(key, val.deepCopy());
                    } else if (dpr.alwaysFalse) {
                        acc = Expr.FALSE;
                        ctx.markNativeLeaf();
                    } else if (dpr.alwaysTrue) {
                        if (ctx.mode() == PredicateLowerer.ContextMode.LOOT_CONTEXT) {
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
                    if (val == null || !val.isJsonObject()) {
                        residualPred.add(key, val.deepCopy());
                        break;
                    }
                    JsonObject locObj = val.getAsJsonObject();
                    if (locObj.isEmpty()) {
                        ctx.markNativeLeaf();
                        break;
                    }
                    Expr ex = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE);
                    Expr ey = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE);
                    Expr ez = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE);
                    Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
                    JsonObject residualLoc = new JsonObject();
                    Expr locExpr = lowerLocationPredicate(locObj, callerLevel, true, ex, ey, ez, residualLoc, ctx);
                    acc = Expr.and(acc, locExpr);
                    if (!residualLoc.isEmpty()) {
                        residualPred.add(key, residualLoc);
                    }
                }
                case "type_specific" -> {
                    if (val == null || !val.isJsonObject()) {
                        residualPred.add(key, val.deepCopy());
                        break;
                    }
                    JsonObject tsObj = val.getAsJsonObject();
                    String tsType = asStringOrNull(tsObj.get("type"));
                    if (tsType != null && "minecraft:player".equals(LoweringContext.normalizeId(tsType))) {
                        JsonObject residualTs = null;
                        int gmMask = PredicateLowerer.GAMEMODE_ALL;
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
                                    if (residualTs == null) residualTs = new JsonObject();
                                    residualTs.add(tk, tse.getValue().deepCopy());
                                }
                            } else if ("input".equals(tk)) {
                                if (tse.getValue() == null || !tse.getValue().isJsonObject()) {
                                    if (residualTs == null) residualTs = new JsonObject();
                                    residualTs.add(tk, tse.getValue().deepCopy());
                                } else {
                                    JsonObject inObj = tse.getValue().getAsJsonObject();
                                    JsonObject residualInput = null;
                                    for (var ie : inObj.entrySet()) {
                                        int bit = PredicateLowerer.inputBitForName(ie.getKey());
                                        Boolean want = asBoolOrNull(ie.getValue());
                                        if (bit != 0 && want != null) {
                                            inputReqMask |= bit;
                                            if (want) inputExpMask |= bit;
                                            hasInput = true;
                                        } else {
                                            if (residualInput == null) residualInput = new JsonObject();
                                            residualInput.add(ie.getKey(), ie.getValue().deepCopy());
                                        }
                                    }
                                    if (inObj.isEmpty()) {
                                        hasInput = true;
                                    }
                                    if (residualInput != null) {
                                        if (residualTs == null) residualTs = new JsonObject();
                                        residualTs.add(tk, residualInput);
                                    }
                                }
                            } else {
                                if (residualTs == null) residualTs = new JsonObject();
                                residualTs.add(tk, tse.getValue().deepCopy());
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
                            JsonObject wrapped = new JsonObject();
                            wrapped.addProperty("type", "minecraft:player");
                            for (var re : residualTs.entrySet()) {
                                wrapped.add(re.getKey(), re.getValue());
                            }
                            residualPred.add(key, wrapped);
                        }
                    } else {
                        residualPred.add(key, val.deepCopy());
                    }
                }
                case "effects" -> {
                    if (val == null || !val.isJsonObject()) {
                        residualPred.add(key, val.deepCopy());
                        break;
                    }
                    List<String> simpleEffects = new ArrayList<>();
                    JsonObject complexEffects = null;
                    for (var ee : val.getAsJsonObject().entrySet()) {
                        String effId = LoweringContext.normalizeId(ee.getKey());
                        JsonElement effCrit = ee.getValue();
                        if (effCrit != null && effCrit.isJsonObject() && effCrit.getAsJsonObject().isEmpty()) {
                            simpleEffects.add(effId);
                        } else {
                            if (complexEffects == null) complexEffects = new JsonObject();
                            complexEffects.add(ee.getKey(), effCrit == null ? null : effCrit.deepCopy());
                        }
                    }
                    if (!simpleEffects.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_EFFECTS,
                                List.of(Expr.Const.ofObj(List.copyOf(simpleEffects)))));
                        ctx.markNativeLeaf();
                    } else if (complexEffects == null) {
                        ctx.markNativeLeaf();
                    }
                    if (complexEffects != null) {
                        residualPred.add(key, complexEffects);
                    }
                }
                case "team" -> {
                    String teamName = asStringOrNull(val);
                    if (teamName != null) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_TEAM,
                                List.of(Expr.Const.ofString(teamName))));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.add(key, val.deepCopy());
                    }
                }
                case "stepping_on" -> {
                    if (val == null || !val.isJsonObject()) {
                        residualPred.add(key, val == null ? null : val.deepCopy());
                        break;
                    }
                    JsonObject stepObj = val.getAsJsonObject();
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
                    JsonObject residualStep = new JsonObject();
                    Expr stepLocExpr = lowerLocationPredicate(stepObj, callerLevel, true, onX, onY, onZ, residualStep, ctx);
                    if (residualStep.size() == stepObj.size()) {
                        residualPred.add(key, val.deepCopy());
                    } else {
                        acc = Expr.and(acc, Expr.and(readyExpr, stepLocExpr));
                        if (!residualStep.isEmpty()) {
                            residualPred.add(key, residualStep);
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
                        residualPred.add(key, val == null ? null : val.deepCopy());
                    }
                }
                case "vehicle" -> {
                    if (val != null && val.isJsonObject() && val.getAsJsonObject().isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_VEHICLE, List.of()));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.add(key, val == null ? null : val.deepCopy());
                    }
                }
                case "passenger" -> {
                    if (val != null && val.isJsonObject() && val.getAsJsonObject().isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_PASSENGER, List.of()));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.add(key, val == null ? null : val.deepCopy());
                    }
                }
                case "targeted_entity" -> {
                    if (val != null && val.isJsonObject() && val.getAsJsonObject().isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_TARGET, List.of()));
                        ctx.markNativeLeaf();
                    } else {
                        residualPred.add(key, val == null ? null : val.deepCopy());
                    }
                }
                default -> residualPred.add(key, val.deepCopy());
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
        JsonObject residualCondition = new JsonObject();
        String condKey = (obj.has("type") && !obj.has("condition")) ? "type" : "condition";
        residualCondition.addProperty(condKey, "minecraft:entity_properties");
        residualCondition.addProperty("entity", "this");
        residualCondition.add("predicate", residualPred);
        return Expr.and(acc, ctx.fallbackCondition(residualCondition));
    }

    // ---- Combat / Loot-Only Conditions ----

    private static Expr lowerDamageSourceProperties(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_DAMAGE_SRC)) {
            return ctx.fallbackCondition(obj);
        }
        if (ctx.mode() == PredicateLowerer.ContextMode.COMMAND) {
            ctx.markNativeLeaf();
            return Expr.FALSE;
        }
        return ctx.fallbackCondition(obj);
    }

    private static Expr lowerKilledByPlayer(JsonObject obj, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(obj, KEYS_KILLED_BY)) {
            return ctx.fallbackCondition(obj);
        }
        if (ctx.mode() == PredicateLowerer.ContextMode.COMMAND) {
            ctx.markNativeLeaf();
            return Expr.FALSE;
        }
        return ctx.fallbackCondition(obj);
    }

    // ---- NumberProvider, IntRange, DoubleBounds & Gson Extraction Helpers ----

    private static Expr lowerIntRange(Expr valueExpr, JsonElement rangeEl, LoweringContext ctx) {
        if (rangeEl == null || rangeEl.isJsonNull()) return null;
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
        if (!rangeEl.isJsonObject()) return null;
        JsonObject m = rangeEl.getAsJsonObject();
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        JsonElement minEl = m.get("min");
        JsonElement maxEl = m.get("max");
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

    private static Expr lowerIntNumberProvider(JsonElement el, LoweringContext ctx) {
        if (el == null || el.isJsonNull()) return null;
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
        if (!el.isJsonObject()) return null;
        JsonObject m = el.getAsJsonObject();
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

    private static Expr lowerFloatNumberProvider(JsonElement el, LoweringContext ctx) {
        if (el == null || el.isJsonNull()) return null;
        Number n = asNumberOrNull(el);
        if (n != null) {
            float f = n.floatValue();
            return Float.isFinite(f) ? Expr.Const.ofFloat(f) : null;
        }
        if (!el.isJsonObject()) return null;
        JsonObject m = el.getAsJsonObject();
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

    private static Expr lowerScoreboardValueInt(JsonObject m, LoweringContext ctx) {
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

    private static Expr lowerScoreboardRawLoad(JsonObject m, LoweringContext ctx) {
        if (!LoweringContext.hasOnlyAllowedKeys(m, Set.of("type", "target", "score", "scale"))) {
            return null;
        }
        String objective = asStringOrNull(m.get("score"));
        if (objective == null || objective.isEmpty()) return null;
        JsonElement targetEl = m.get("target");
        ScoreHolder holder;
        String targetStr = asStringOrNull(targetEl);
        if (targetStr != null) {
            if ("this".equals(targetStr)) {
                ctx.markUsesThisEntity();
                holder = ScoreHolder.SELF;
            } else {
                ctx.markUsesNonThisEntity();
                if (ctx.mode() == PredicateLowerer.ContextMode.COMMAND) return Expr.ZERO_INT;
                return null;
            }
        } else if (targetEl != null && targetEl.isJsonObject()) {
            JsonObject tm = targetEl.getAsJsonObject();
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
                    if (ctx.mode() == PredicateLowerer.ContextMode.COMMAND) return Expr.ZERO_INT;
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

    private static Integer extractConstantInt(JsonElement el, boolean exactInt) {
        Number n = asNumberOrNull(el);
        if (n != null) {
            if (exactInt) {
                return asIntOrNull(el);
            }
            double d = n.doubleValue();
            return Double.isFinite(d) ? Math.round((float) d) : null;
        }
        if (el != null && el.isJsonObject()) {
            JsonObject m = el.getAsJsonObject();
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

    private static ScoreRange parseConstantIntRange(JsonElement el) {
        Number n = asNumberOrNull(el);
        if (n != null) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? ScoreRange.exact(Math.round((float) d)) : null;
        }
        if (el == null || !el.isJsonObject()) return null;
        JsonObject m = el.getAsJsonObject();
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        Integer min = m.has("min") ? asIntOrNull(m.get("min")) : null;
        Integer max = m.has("max") ? asIntOrNull(m.get("max")) : null;
        if (m.has("min") && min == null) return null;
        if (m.has("max") && max == null) return null;
        return new ScoreRange(min, max);
    }

    private static Expr lowerDoubleBounds(Expr valueExpr, JsonElement boundsEl) {
        Number n = asNumberOrNull(boundsEl);
        if (n != null) {
            double v = n.doubleValue();
            if (!Double.isFinite(v)) return null;
            return Expr.and(
                    new Expr.Binary(Expr.BinaryOp.GE, valueExpr, Expr.Const.ofDouble(v), ValueType.BOOL),
                    new Expr.Binary(Expr.BinaryOp.LE, valueExpr, Expr.Const.ofDouble(v), ValueType.BOOL));
        }
        if (boundsEl == null || !boundsEl.isJsonObject()) return null;
        JsonObject m = boundsEl.getAsJsonObject();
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

    private record DistanceParseResult(PredicateLowerer.DistanceSpec spec, boolean alwaysTrue, boolean alwaysFalse) {}

    private static DistanceParseResult parseDistanceSpec(JsonElement val) {
        if (val == null || !val.isJsonObject()) return null;
        JsonObject m = val.getAsJsonObject();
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
                new PredicateLowerer.DistanceSpec(minX, maxX, minY, maxY, minZ, maxZ, minHSq, maxHSq, minASq, maxASq),
                false, false);
    }

    private static double[] parseDoubleMinMax(JsonElement el) {
        Number n = asNumberOrNull(el);
        if (n != null) {
            double v = n.doubleValue();
            return Double.isFinite(v) ? new double[]{v, v} : null;
        }
        if (el == null || !el.isJsonObject()) return null;
        JsonObject m = el.getAsJsonObject();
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

    private static List<String> parseIdOrTagList(JsonElement val) {
        String single = asStringOrNull(val);
        if (single != null && !single.isEmpty()) {
            return List.of(LoweringContext.normalizeIdOrTag(single));
        }
        if (val != null && val.isJsonArray()) {
            JsonArray arr = val.getAsJsonArray();
            List<String> out = new ArrayList<>(arr.size());
            for (JsonElement item : arr) {
                String s = asStringOrNull(item);
                if (s == null || s.isEmpty()) return null;
                out.add(LoweringContext.normalizeIdOrTag(s));
            }
            return List.copyOf(out);
        }
        return null;
    }

    private static Integer parseGameModeMask(JsonElement val) {
        String single = asStringOrNull(val);
        if (single != null) {
            int bit = PredicateLowerer.gameModeBit(single);
            return bit == 0 ? null : bit;
        }
        if (val != null && val.isJsonArray()) {
            int mask = 0;
            for (JsonElement item : val.getAsJsonArray()) {
                String s = asStringOrNull(item);
                if (s == null) return null;
                int bit = PredicateLowerer.gameModeBit(s);
                if (bit == 0) return null;
                mask |= bit;
            }
            return mask;
        }
        return null;
    }

    // ---- Strict Gson Primitive Helpers (No Silent String-to-Number Coercion!) ----

    static String asStringOrNull(JsonElement el) {
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isString()) return p.getAsString();
        }
        return null;
    }

    static boolean isNonEmptyNonTagString(JsonElement el) {
        String s = asStringOrNull(el);
        return s != null && !s.isEmpty() && !s.startsWith("#");
    }

    static Boolean asBoolOrNull(JsonElement el) {
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isBoolean()) return p.getAsBoolean();
        }
        return null;
    }

    static Number asNumberOrNull(JsonElement el) {
        if (el != null && el.isJsonPrimitive()) {
            JsonPrimitive p = el.getAsJsonPrimitive();
            if (p.isNumber()) return p.getAsNumber();
        }
        return null;
    }

    static Integer asIntOrNull(JsonElement el) {
        Number n = asNumberOrNull(el);
        if (n == null) return null;
        double d = n.doubleValue();
        if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
            return (int) d;
        }
        return null;
    }

    static Long asLongOrNull(JsonElement el) {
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

    static Double asDoubleOrNull(JsonElement el) {
        Number n = asNumberOrNull(el);
        if (n == null) return null;
        double d = n.doubleValue();
        return Double.isFinite(d) ? d : null;
    }
}
