package com.mcfjit.ir.parser;

import com.mcfjit.ir.model.*;
import com.mcfjit.ir.model.PredicateSpecs.*;

import java.util.*;
import java.util.function.Function;

/**
 * Pure-Java, MC-version-independent predicate compiler lowering BOTH Minecraft Predicate JSON
 * ({@code data/<ns>/predicate/*.json}) AND inline SNBT ({@code execute if/unless predicate {...}})
 * into Orthogonal IR v2 {@link Expr} boolean expressions.
 * <p>
 * Architecture properties:
 * <ul>
 *   <li><b>ZERO {@code net.minecraft.*} dependencies</b> and <b>ZERO new {@link IrOp}s</b> (uses
 *       existing {@link Expr} combinators + {@link OpRegistry} declarative queries).</li>
 *   <li><b>Automatic LICM synergy</b>: {@code time_check} and {@code weather_check} lower to
 *       {@link OpDesc.OpCategory#PURE_FUNC} queries automatically hoisted out of loops by {@code LicmPass}.</li>
 *   <li><b>Impure RNG safety</b>: {@code random_chance} lowers to {@link OpDesc.OpCategory#IMPURE_RNG},
 *       which {@code LicmPass}, CSE, {@code ConditionCostReorderPass}, and DSE strictly never hoist,
 *       deduplicate, reorder, or eliminate.</li>
 *   <li><b>Per-leaf hybrid fallback</b>: unknown, modded, or complex subfields (e.g. {@code structures},
 *       {@code fluid}, {@code slots}, {@code equipment}, {@code damage_source_properties}, {@code killed_by_player})
 *       fall back cleanly per leaf via {@link OpRegistry#PREDICATE_EVAL_REF} or
 *       {@link OpRegistry#PREDICATE_EVAL_INLINE} while the rest of the boolean tree compiles natively!</li>
 *   <li><b>Reference expansion with cycle &amp; budget guard</b>: expands {@code minecraft:reference}
 *       recursively while breaking cycles and oversized DAGs safely via {@link OpRegistry#PREDICATE_EVAL_REF}.</li>
 * </ul>
 */
public final class PredicateLowerer {

    /** @see PredicateSpecs#MAX_REF_DEPTH */
    public static final int MAX_REF_DEPTH = PredicateSpecs.MAX_REF_DEPTH;
    /** @see PredicateSpecs#MAX_EXPANDED_NODES */
    public static final int MAX_EXPANDED_NODES = PredicateSpecs.MAX_EXPANDED_NODES;
    /** @see PredicateSpecs#MAX_NESTING_DEPTH */
    public static final int MAX_NESTING_DEPTH = PredicateSpecs.MAX_NESTING_DEPTH;

    public static final int FLAG_ON_GROUND   = PredicateSpecs.FLAG_ON_GROUND;
    public static final int FLAG_ON_FIRE     = PredicateSpecs.FLAG_ON_FIRE;
    public static final int FLAG_SNEAKING    = PredicateSpecs.FLAG_SNEAKING;
    public static final int FLAG_SPRINTING   = PredicateSpecs.FLAG_SPRINTING;
    public static final int FLAG_SWIMMING    = PredicateSpecs.FLAG_SWIMMING;
    public static final int FLAG_FLYING      = PredicateSpecs.FLAG_FLYING;
    public static final int FLAG_BABY        = PredicateSpecs.FLAG_BABY;
    public static final int FLAG_IN_WATER    = PredicateSpecs.FLAG_IN_WATER;
    public static final int FLAG_FALL_FLYING = PredicateSpecs.FLAG_FALL_FLYING;

    public static final int GAMEMODE_SURVIVAL  = PredicateSpecs.GAMEMODE_SURVIVAL;
    public static final int GAMEMODE_CREATIVE  = PredicateSpecs.GAMEMODE_CREATIVE;
    public static final int GAMEMODE_ADVENTURE = PredicateSpecs.GAMEMODE_ADVENTURE;
    public static final int GAMEMODE_SPECTATOR = PredicateSpecs.GAMEMODE_SPECTATOR;
    public static final int GAMEMODE_ALL       = PredicateSpecs.GAMEMODE_ALL;

    public static final int INPUT_FORWARD  = PredicateSpecs.INPUT_FORWARD;
    public static final int INPUT_BACKWARD = PredicateSpecs.INPUT_BACKWARD;
    public static final int INPUT_LEFT     = PredicateSpecs.INPUT_LEFT;
    public static final int INPUT_RIGHT    = PredicateSpecs.INPUT_RIGHT;
    public static final int INPUT_JUMP     = PredicateSpecs.INPUT_JUMP;
    public static final int INPUT_SNEAK    = PredicateSpecs.INPUT_SNEAK;
    public static final int INPUT_SPRINT   = PredicateSpecs.INPUT_SPRINT;

    private PredicateLowerer() {}

    // ---- Public Entry Points ----

    /** Lowers a named predicate {@code predId} using {@code jsonResolver} (maps {@code "ns:path"} -> JSON string). */
    public static LowerResult lowerNamed(
            ResourceId predId,
            Function<String, String> jsonResolver,
            Map<String, ObjectiveKind> objectiveKinds,
            ContextMode mode
    ) {
        Objects.requireNonNull(predId, "predId");
        State st = new State(jsonResolver, objectiveKinds == null ? Map.of() : objectiveKinds,
                mode == null ? ContextMode.COMMAND : mode);
        if (jsonResolver == null) {
            return st.finish(st.fallbackRef(predId));
        }
        String rawJson = jsonResolver.apply(predId.toString());
        if (rawJson == null) {
            return st.finish(st.fallbackRef(predId));
        }
        Object tree;
        try {
            tree = parseJsonOrSnbt(rawJson);
        } catch (RuntimeException ex) {
            return st.finish(st.fallbackRef(predId));
        }
        st.visiting.add(predId);
        try {
            Expr expr = lowerNode(tree, predId, st, 0, 0);
            return st.finish(expr);
        } catch (RuntimeException ex) {
            return new LowerResult(refFallbackExpr(predId), 0, 1, false, true, true, false);
        } finally {
            st.visiting.remove(predId);
        }
    }

    /** Lowers an inline JSON or SNBT predicate string ({@code {...}} or {@code [...]}). */
    public static LowerResult lowerInline(
            String rawJsonOrSnbt,
            Function<String, String> jsonResolver,
            Map<String, ObjectiveKind> objectiveKinds,
            ContextMode mode
    ) {
        Objects.requireNonNull(rawJsonOrSnbt, "rawJsonOrSnbt");
        State st = new State(jsonResolver, objectiveKinds == null ? Map.of() : objectiveKinds,
                mode == null ? ContextMode.COMMAND : mode);
        st.rootRawText = rawJsonOrSnbt;
        Object tree;
        try {
            tree = parseJsonOrSnbt(rawJsonOrSnbt);
        } catch (RuntimeException ex) {
            return st.finish(st.fallbackInlineRaw(rawJsonOrSnbt));
        }
        st.rootParsedTree = tree;
        try {
            Expr expr = lowerNode(tree, null, st, 0, 0);
            return st.finish(expr);
        } catch (RuntimeException ex) {
            return new LowerResult(inlineFallbackExpr(rawJsonOrSnbt), 0, 1, false, true, true, false);
        }
    }

    /** Convenience overload with {@link ContextMode#COMMAND} and no external predicate resolver. */
    public static LowerResult lowerInline(String rawJsonOrSnbt) {
        return lowerInline(rawJsonOrSnbt, null, Map.of(), ContextMode.COMMAND);
    }

    /** Convenience overload using a {@link Map} of named predicate JSONs. */
    public static LowerResult lowerNamed(ResourceId predId, Map<String, String> predicateJsons) {
        return lowerNamed(predId, predicateJsons == null ? null : predicateJsons::get, Map.of(), ContextMode.COMMAND);
    }

    // ---- Internal Lowering State ----

    private static final class State {
        final Function<String, String> resolver;
        final Map<String, ObjectiveKind> objKinds;
        final ContextMode mode;
        final Set<ResourceId> visiting = new HashSet<>();
        String rootRawText = null;
        Object rootParsedTree = null;
        int expandedNodes = 0;
        int nativeLeaves = 0;
        int fallbackLeaves = 0;
        boolean usesRng = false;
        boolean usesOrigin = false;
        boolean usesThisEntity = false;
        boolean usesNonThisEntity = false;

        State(Function<String, String> resolver, Map<String, ObjectiveKind> objKinds, ContextMode mode) {
            this.resolver = resolver;
            this.objKinds = objKinds;
            this.mode = mode;
        }

        boolean isDummy(String obj) {
            ObjectiveKind kind = objKinds.get(obj);
            if (kind != null) {
                return kind == ObjectiveKind.DUMMY;
            }
            return !objKinds.containsKey(IrPack.AUTHORITATIVE_SNAPSHOT_KEY);
        }

        Expr fallbackRef(ResourceId predId) {
            fallbackLeaves++;
            usesOrigin = true;
            usesThisEntity = true;
            return refFallbackExpr(predId);
        }

        Expr fallbackInlineNode(Object node, ResourceId namedRoot) {
            if (namedRoot != null) {
                return fallbackRef(namedRoot);
            }
            // Preserve the exact original raw inline SNBT/JSON text when falling back on the root node!
            if (rootRawText != null && node == rootParsedTree) {
                return fallbackInlineRaw(rootRawText);
            }
            return fallbackInlineRaw(toJsonString(node));
        }

        Expr fallbackInlineRaw(String json) {
            fallbackLeaves++;
            usesOrigin = true;
            usesThisEntity = true;
            return inlineFallbackExpr(json);
        }

        LowerResult finish(Expr expr) {
            return new LowerResult(expr, nativeLeaves, fallbackLeaves, usesRng, usesOrigin, usesThisEntity, usesNonThisEntity);
        }
    }

    private static Expr refFallbackExpr(ResourceId predId) {
        return new Expr.Query(OpRegistry.PREDICATE_EVAL_REF, List.of(Expr.Const.ofObj(predId)));
    }

    private static Expr inlineFallbackExpr(String json) {
        return new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE, List.of(Expr.Const.ofString(json)));
    }

    // ---- Core Recursive Condition Lowering ----

    @SuppressWarnings("unchecked")
    private static Expr lowerNode(Object node, ResourceId namedRoot, State st, int refDepth, int nestDepth) {
        if (nestDepth >= MAX_NESTING_DEPTH || ++st.expandedNodes > MAX_EXPANDED_NODES) {
            return st.fallbackInlineNode(node, namedRoot);
        }
        // JSON array shorthand `[term1, term2, ...]` == `minecraft:all_of`
        if (node instanceof List<?> list) {
            return lowerTermList(list, true, node, namedRoot, st, refDepth, nestDepth);
        }
        // MC 26.3+ inline named predicate reference `"namespace:path"` (Holder.Reference encoded as String)
        if (node instanceof String refStr && !refStr.isEmpty() && !refStr.startsWith("#")) {
            return lowerReferenceByName(refStr, node, namedRoot, st, refDepth, nestDepth);
        }
        if (!(node instanceof Map<?, ?> rawMap)) {
            return st.fallbackInlineNode(node, namedRoot);
        }
        Map<String, Object> map = (Map<String, Object>) rawMap;
        Object condObj = map.containsKey("condition") ? map.get("condition") : map.get("type");
        if (!(condObj instanceof String condRaw) || condRaw.isEmpty()) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        String cond = normalizeId(condRaw);
        return switch (cond) {
            case "minecraft:all_of" -> lowerAllOf(map, namedRoot, st, refDepth, nestDepth);
            case "minecraft:any_of", "minecraft:alternative" -> lowerAnyOf(map, namedRoot, st, refDepth, nestDepth);
            case "minecraft:inverted" -> lowerInverted(map, namedRoot, st, refDepth, nestDepth);
            case "minecraft:reference" -> lowerReference(map, namedRoot, st, refDepth, nestDepth);
            case "minecraft:time_check" -> lowerTimeCheck(map, namedRoot, st);
            case "minecraft:weather_check" -> lowerWeatherCheck(map, namedRoot, st);
            case "minecraft:entity_scores" -> lowerEntityScores(map, namedRoot, st);
            case "minecraft:value_check" -> lowerValueCheck(map, namedRoot, st);
            case "minecraft:random_chance" -> lowerRandomChance(map, namedRoot, st);
            case "minecraft:location_check" -> lowerLocationCheck(map, namedRoot, st);
            case "minecraft:entity_properties" -> lowerEntityProperties(map, namedRoot, st);
            default -> st.fallbackInlineNode(map, namedRoot);
        };
    }

    private static Expr lowerAllOf(Map<String, Object> map, ResourceId namedRoot, State st, int refDepth, int nestDepth) {
        Object termsObj = map.get("terms");
        if (termsObj instanceof List<?> terms) {
            return lowerTermList(terms, true, map, namedRoot, st, refDepth, nestDepth);
        }
        if (termsObj instanceof Map<?, ?> || (termsObj instanceof String s && !s.isEmpty() && !s.startsWith("#"))) {
            return lowerTermList(List.of(termsObj), true, map, namedRoot, st, refDepth, nestDepth);
        }
        return st.fallbackInlineNode(map, namedRoot);
    }

    private static Expr lowerAnyOf(Map<String, Object> map, ResourceId namedRoot, State st, int refDepth, int nestDepth) {
        Object termsObj = map.get("terms");
        if (termsObj instanceof List<?> terms) {
            return lowerTermList(terms, false, map, namedRoot, st, refDepth, nestDepth);
        }
        if (termsObj instanceof Map<?, ?> || (termsObj instanceof String s && !s.isEmpty() && !s.startsWith("#"))) {
            return lowerTermList(List.of(termsObj), false, map, namedRoot, st, refDepth, nestDepth);
        }
        return st.fallbackInlineNode(map, namedRoot);
    }

    /**
     * Lowers an {@code all_of} ({@code isAnd == true}) or {@code any_of} ({@code isAnd == false}) term list
     * with immediate subtree fallback when {@link #MAX_EXPANDED_NODES} is exceeded and balanced binary tree
     * construction ({@code O(log N)} depth, strictly preserving left-to-right short-circuit evaluation order!).
     */
    private static Expr lowerTermList(
            List<?> terms,
            boolean isAnd,
            Object wholeNode,
            ResourceId namedRoot,
            State st,
            int refDepth,
            int nestDepth
    ) {
        if (terms.isEmpty()) {
            return isAnd ? Expr.TRUE : Expr.FALSE;
        }
        // If even the flat term list alone exceeds remaining expansion budget, fall back for the ENTIRE subtree immediately!
        if (st.expandedNodes + terms.size() > MAX_EXPANDED_NODES) {
            return st.fallbackInlineNode(wholeNode, namedRoot);
        }
        Expr shortCircuitConst = isAnd ? Expr.FALSE : Expr.TRUE;
        Expr identityConst = isAnd ? Expr.TRUE : Expr.FALSE;
        List<Expr> lowered = new ArrayList<>(terms.size());
        for (int i = 0; i < terms.size(); i++) {
            if (st.expandedNodes >= MAX_EXPANDED_NODES) {
                // Budget exhausted mid-list: fall back for the entire remaining suffix as a single node!
                List<?> remaining = terms.subList(i, terms.size());
                Object remNode;
                if (remaining.size() == 1) {
                    remNode = remaining.get(0);
                } else {
                    Map<String, Object> wrapper = new LinkedHashMap<>();
                    wrapper.put("condition", isAnd ? "minecraft:all_of" : "minecraft:any_of");
                    wrapper.put("terms", remaining);
                    remNode = wrapper;
                }
                lowered.add(st.fallbackInlineNode(remNode, null));
                break;
            }
            Expr e = lowerNode(terms.get(i), null, st, refDepth, nestDepth + 1);
            if (e.equals(identityConst)) {
                continue;
            }
            lowered.add(e);
            if (e.equals(shortCircuitConst)) {
                // Subsequent terms can never execute due to short-circuiting!
                break;
            }
        }
        if (lowered.isEmpty()) {
            return identityConst;
        }
        return reduceBalanced(lowered, 0, lowered.size(), isAnd);
    }

    private static Expr reduceBalanced(List<Expr> items, int lo, int hi, boolean isAnd) {
        int len = hi - lo;
        if (len == 1) return items.get(lo);
        int mid = lo + (len >>> 1);
        Expr left = reduceBalanced(items, lo, mid, isAnd);
        Expr right = reduceBalanced(items, mid, hi, isAnd);
        return isAnd ? Expr.and(left, right) : Expr.or(left, right);
    }

    private static Expr lowerInverted(Map<String, Object> map, ResourceId namedRoot, State st, int refDepth, int nestDepth) {
        Object term = map.get("term");
        if (term == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        return Expr.not(lowerNode(term, null, st, refDepth, nestDepth + 1));
    }

    private static Expr lowerReference(Map<String, Object> map, ResourceId namedRoot, State st, int refDepth, int nestDepth) {
        if (!(map.get("name") instanceof String nameRaw) || nameRaw.isEmpty()) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        return lowerReferenceByName(nameRaw, map, namedRoot, st, refDepth, nestDepth);
    }

    private static Expr lowerReferenceByName(String nameRaw, Object rawNode, ResourceId namedRoot, State st, int refDepth, int nestDepth) {
        ResourceId targetId;
        try {
            targetId = ResourceId.parse(nameRaw);
        } catch (RuntimeException ex) {
            return st.fallbackInlineNode(rawNode, namedRoot);
        }
        if (st.visiting.contains(targetId)) {
            // Vanilla ConditionReference immediately returns false on cycle back-edge (pushVisitedElement == false)!
            st.nativeLeaves++;
            return Expr.FALSE;
        }
        if (st.resolver == null || refDepth >= MAX_REF_DEPTH
                || nestDepth >= MAX_NESTING_DEPTH
                || st.expandedNodes >= MAX_EXPANDED_NODES) {
            // Depth limit, budget limit, or unresolved ref -> clean runtime ref fallback!
            return st.fallbackRef(targetId);
        }
        String rawJson = st.resolver.apply(targetId.toString());
        if (rawJson == null) {
            return st.fallbackRef(targetId);
        }
        Object parsed;
        try {
            parsed = parseJsonOrSnbt(rawJson);
        } catch (RuntimeException ex) {
            return st.fallbackRef(targetId);
        }
        st.visiting.add(targetId);
        try {
            return lowerNode(parsed, targetId, st, refDepth + 1, nestDepth + 1);
        } finally {
            st.visiting.remove(targetId);
        }
    }

    // ---- World / Global Pure Checks (Hoistable by LicmPass!) ----

    private static Expr lowerTimeCheck(Map<String, Object> map, ResourceId namedRoot, State st) {
        if (map.containsKey("clock")) {
            Object clkObj = map.get("clock");
            if (!(clkObj instanceof String clkStr) || !("minecraft:overworld".equals(clkStr) || "overworld".equals(clkStr))) {
                return st.fallbackInlineNode(map, namedRoot);
            }
        }
        Object valObj = map.get("value");
        if (valObj == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        long period = 0L;
        if (map.containsKey("period")) {
            Long p = asLongOrNull(map.get("period"));
            if (p == null || p <= 0L) {
                return st.fallbackInlineNode(map, namedRoot);
            }
            period = p;
        }
        Expr dayTime = new Expr.Query(OpRegistry.PRED_DAY_TIME, List.of(Expr.Const.ofObj(period)));
        Expr rangeCheck = lowerIntRange(dayTime, valObj, st);
        if (rangeCheck == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        st.nativeLeaves++;
        return rangeCheck;
    }

    private static Expr lowerWeatherCheck(Map<String, Object> map, ResourceId namedRoot, State st) {
        Boolean raining = null;
        Boolean thundering = null;
        if (map.containsKey("raining")) {
            raining = asBoolOrNull(map.get("raining"));
            if (raining == null) return st.fallbackInlineNode(map, namedRoot);
        }
        if (map.containsKey("thundering")) {
            thundering = asBoolOrNull(map.get("thundering"));
            if (thundering == null) return st.fallbackInlineNode(map, namedRoot);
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
        st.nativeLeaves++;
        return acc;
    }

    // ---- Score & Value Checks ----

    @SuppressWarnings("unchecked")
    private static Expr lowerEntityScores(Map<String, Object> map, ResourceId namedRoot, State st) {
        if (!(map.get("entity") instanceof String target) || !(map.get("scores") instanceof Map<?, ?> scoresRaw)) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        if (!"this".equals(target)) {
            st.usesNonThisEntity = true;
            if (st.mode == ContextMode.COMMAND) {
                st.nativeLeaves++;
                return Expr.FALSE;
            }
            return st.fallbackInlineNode(map, namedRoot);
        }
        st.usesThisEntity = true;
        Expr acc = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);
        Map<String, Object> residualScores = null;

        for (var e : ((Map<String, Object>) scoresRaw).entrySet()) {
            String objective = e.getKey();
            ScoreSlot slot = new ScoreSlot(ScoreHolder.SELF, objective, st.isDummy(objective));
            StateLoc.Score scoreLoc = new StateLoc.Score(slot);
            Expr loadScore = new Expr.Load(scoreLoc, ValueType.INT);
            Expr rangeCheck = lowerIntRange(loadScore, e.getValue(), st);
            if (rangeCheck == null) {
                if (residualScores == null) residualScores = new LinkedHashMap<>();
                residualScores.put(objective, e.getValue());
            } else {
                acc = Expr.and(acc, Expr.and(new Expr.HasState(scoreLoc), rangeCheck));
                st.nativeLeaves++;
            }
        }
        if (residualScores != null) {
            Map<String, Object> residual = new LinkedHashMap<>();
            residual.put("condition", "minecraft:entity_scores");
            residual.put("entity", "this");
            residual.put("scores", residualScores);
            acc = Expr.and(acc, st.fallbackInlineNode(residual, scoresRaw.size() == residualScores.size() ? namedRoot : null));
        } else if (scoresRaw.isEmpty()) {
            st.nativeLeaves++;
        }
        return acc;
    }

    private static Expr lowerValueCheck(Map<String, Object> map, ResourceId namedRoot, State st) {
        Object valueObj = map.get("value");
        Object rangeObj = map.get("range");
        if (valueObj == null || rangeObj == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Expr valExpr = lowerIntNumberProvider(valueObj, st);
        if (valExpr == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Expr check = lowerIntRange(valExpr, rangeObj, st);
        if (check == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        st.nativeLeaves++;
        return check;
    }

    // ---- Impure RNG ----

    private static Expr lowerRandomChance(Map<String, Object> map, ResourceId namedRoot, State st) {
        Object chanceObj = map.get("chance");
        if (chanceObj == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Expr chanceExpr = lowerFloatNumberProvider(chanceObj, st);
        if (chanceExpr == null) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        st.usesRng = true;
        st.nativeLeaves++;
        return new Expr.Query(OpRegistry.PRED_RANDOM_CHANCE, List.of(chanceExpr));
    }

    // ---- Location Check ----

    @SuppressWarnings("unchecked")
    private static Expr lowerLocationCheck(Map<String, Object> map, ResourceId namedRoot, State st) {
        st.usesOrigin = true;
        int ox = 0, oy = 0, oz = 0;
        if (map.containsKey("offsetX")) {
            Integer v = asIntOrNull(map.get("offsetX"));
            if (v == null) return st.fallbackInlineNode(map, namedRoot);
            ox = v;
        }
        if (map.containsKey("offsetY")) {
            Integer v = asIntOrNull(map.get("offsetY"));
            if (v == null) return st.fallbackInlineNode(map, namedRoot);
            oy = v;
        }
        if (map.containsKey("offsetZ")) {
            Integer v = asIntOrNull(map.get("offsetZ"));
            if (v == null) return st.fallbackInlineNode(map, namedRoot);
            oz = v;
        }
        Object predObj = map.get("predicate");
        if (predObj == null) {
            st.nativeLeaves++;
            return st.mode == ContextMode.LOOT_CONTEXT ? lootOriginGuard() : Expr.TRUE;
        }
        if (!(predObj instanceof Map<?, ?> predRaw)) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Map<String, Object> predMap = (Map<String, Object>) predRaw;
        if (predMap.isEmpty()) {
            st.nativeLeaves++;
            return st.mode == ContextMode.LOOT_CONTEXT ? lootOriginGuard() : Expr.TRUE;
        }

        Expr lx = offsetCoord(StateLoc.CTX_X, ox);
        Expr ly = offsetCoord(StateLoc.CTX_Y, oy);
        Expr lz = offsetCoord(StateLoc.CTX_Z, oz);

        Map<String, Object> residualLoc = new LinkedHashMap<>();
        Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
        Expr nativeExpr = lowerLocationPredicate(predMap, callerLevel, true, lx, ly, lz, residualLoc, st);

        if (residualLoc.isEmpty()) {
            if (st.mode == ContextMode.LOOT_CONTEXT
                    && !nativeExpr.equals(Expr.FALSE)
                    && !exprReferencesOrigin(nativeExpr)) {
                return Expr.and(lootOriginGuard(), nativeExpr);
            }
            return nativeExpr;
        }
        // If ALL fields ended up in residual, fall back the whole leaf cleanly
        if (residualLoc.size() == predMap.size()) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Map<String, Object> residualCheck = new LinkedHashMap<>();
        String condKey = (map.containsKey("type") && !map.containsKey("condition")) ? "type" : "condition";
        residualCheck.put(condKey, "minecraft:location_check");
        if (ox != 0) residualCheck.put("offsetX", ox);
        if (oy != 0) residualCheck.put("offsetY", oy);
        if (oz != 0) residualCheck.put("offsetZ", oz);
        residualCheck.put("predicate", residualLoc);
        return Expr.and(nativeExpr, st.fallbackInlineNode(residualCheck, null));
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

    @SuppressWarnings("unchecked")
    private static Expr lowerLocationPredicate(
            Map<String, Object> predMap,
            Expr levelExpr,
            boolean useCallerLevel,
            Expr lx, Expr ly, Expr lz,
            Map<String, Object> residualLoc,
            State st
    ) {
        Expr acc = Expr.TRUE;
        for (var entry : predMap.entrySet()) {
            String key = entry.getKey();
            Object val = entry.getValue();
            switch (key) {
                case "position" -> {
                    Expr posExpr = lowerPositionPredicate(val, lx, ly, lz);
                    if (posExpr == null) {
                        residualLoc.put(key, val);
                    } else {
                        acc = Expr.and(acc, posExpr);
                        st.nativeLeaves++;
                    }
                }
                case "dimension" -> {
                    if (val instanceof String dimRaw && !dimRaw.isEmpty()) {
                        String normDim = normalizeId(dimRaw);
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.LEVEL_MATCHES_DIM,
                                List.of(levelExpr, Expr.Const.ofString(normDim))));
                        st.nativeLeaves++;
                    } else {
                        residualLoc.put(key, val);
                    }
                }
                case "biomes", "biome" -> {
                    List<String> biomes = parseIdOrTagList(val);
                    if (biomes == null) {
                        residualLoc.put(key, val);
                    } else if (biomes.isEmpty()) {
                        acc = Expr.and(acc, Expr.FALSE);
                        st.nativeLeaves++;
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_BIOME_MATCHES,
                                List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(biomes))));
                        st.nativeLeaves++;
                    }
                }
                case "block" -> {
                    Expr blkExpr = lowerBlockPredicate(val, levelExpr, useCallerLevel, lx, ly, lz);
                    if (blkExpr == null) {
                        residualLoc.put(key, val);
                    } else {
                        acc = Expr.and(acc, blkExpr);
                        st.nativeLeaves++;
                    }
                }
                case "light" -> {
                    Expr lightExpr = lowerLightPredicate(val, levelExpr, lx, ly, lz);
                    if (lightExpr == null) {
                        residualLoc.put(key, val);
                    } else {
                        acc = Expr.and(acc, lightExpr);
                        st.nativeLeaves++;
                    }
                }
                case "can_see_sky" -> {
                    Boolean want = asBoolOrNull(val);
                    if (want == null) {
                        residualLoc.put(key, val);
                    } else {
                        Expr q = new Expr.Query(OpRegistry.PRED_CAN_SEE_SKY, List.of(levelExpr, lx, ly, lz));
                        acc = Expr.and(acc, want ? q : Expr.not(q));
                        st.nativeLeaves++;
                    }
                }
                case "smokey", "smoky" -> {
                    Boolean want = asBoolOrNull(val);
                    if (want == null) {
                        residualLoc.put(key, val);
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_IS_SMOKEY,
                                List.of(levelExpr, lx, ly, lz, Expr.Const.ofBool(want))));
                        st.nativeLeaves++;
                    }
                }
                case "fluid" -> {
                    Expr fluidExpr = lowerFluidPredicate(val, levelExpr, lx, ly, lz);
                    if (fluidExpr == null) {
                        residualLoc.put(key, val);
                    } else {
                        acc = Expr.and(acc, fluidExpr);
                        st.nativeLeaves++;
                    }
                }
                default -> {
                    // structures or any unknown/modded LocationPredicate field -> per-leaf fallback!
                    residualLoc.put(key, val);
                }
            }
        }
        return acc;
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerPositionPredicate(Object val, Expr lx, Expr ly, Expr lz) {
        if (!(val instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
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

    @SuppressWarnings("unchecked")
    private static Expr lowerBlockPredicate(Object val, Expr levelExpr, boolean useCallerLevel, Expr lx, Expr ly, Expr lz) {
        if (!(val instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        List<String> blockIds = new ArrayList<>();
        List<String> blockTags = new ArrayList<>();
        Map<String, String> exactStateProps = new LinkedHashMap<>();
        boolean explicitEmptyBlocks = false;

        for (var e : m.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            switch (k) {
                case "blocks" -> {
                    List<String> specs = parseIdOrTagList(v);
                    if (specs == null) return null;
                    if (specs.isEmpty()) {
                        explicitEmptyBlocks = true;
                    }
                    for (String s : specs) {
                        if (s.startsWith("#")) blockTags.add(s.substring(1));
                        else blockIds.add(s);
                    }
                }
                case "tag" -> {
                    if (!(v instanceof String s) || s.isEmpty()) return null;
                    String norm = s.startsWith("#") ? normalizeId(s.substring(1)) : normalizeId(s);
                    blockTags.add(norm);
                }
                case "state" -> {
                    if (!(v instanceof Map<?, ?> sm)) return null;
                    for (var se : ((Map<String, Object>) sm).entrySet()) {
                        Object sv = se.getValue();
                        // Ranged blockstate property `{min, max}` falls back cleanly per-leaf!
                        if (sv instanceof Map<?, ?> || sv instanceof List<?> || sv == null) return null;
                        exactStateProps.put(se.getKey(), String.valueOf(sv));
                    }
                }
                case "nbt" -> {
                    // Block entity NBT check falls back cleanly per-leaf!
                    return null;
                }
                default -> {
                    return null;
                }
            }
        }
        // Explicitly empty `HolderSet<Block>` (`"blocks": []`) NEVER matches any block in Vanilla!
        // Omitted `"blocks"` (e.g. `{"state":{"facing":"north"}}`) remains a wildcard match.
        if (explicitEmptyBlocks && blockIds.isEmpty() && blockTags.isEmpty()) {
            return Expr.FALSE;
        }
        // Single block ID or single #tag on caller's level -> reuse OpRegistry.BLOCK_MATCHES directly!
        if (useCallerLevel && blockIds.size() == 1 && blockTags.isEmpty()) {
            BlockMatcher bm = new BlockMatcher(ResourceId.parse(blockIds.get(0)), false, exactStateProps);
            return new Expr.Query(OpRegistry.BLOCK_MATCHES, List.of(lx, ly, lz, Expr.Const.ofObj(bm)));
        }
        if (useCallerLevel && blockTags.size() == 1 && blockIds.isEmpty()) {
            BlockMatcher bm = new BlockMatcher(ResourceId.parse(blockTags.get(0)), true, exactStateProps);
            return new Expr.Query(OpRegistry.BLOCK_MATCHES, List.of(lx, ly, lz, Expr.Const.ofObj(bm)));
        }
        // Explicit level or multiple blocks/tags or state-only wildcard -> PRED_BLOCK_MATCHES (shares 16^3 chunk cache!)
        BlockSetSpec spec = new BlockSetSpec(blockIds, blockTags, exactStateProps);
        return new Expr.Query(OpRegistry.PRED_BLOCK_MATCHES, List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(spec)));
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerFluidPredicate(Object val, Expr levelExpr, Expr lx, Expr ly, Expr lz) {
        if (!(val instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        List<String> fluidIds = new ArrayList<>();
        List<String> fluidTags = new ArrayList<>();
        Map<String, String> exactStateProps = new LinkedHashMap<>();
        boolean explicitEmptyFluids = false;

        for (var e : m.entrySet()) {
            String k = e.getKey();
            Object v = e.getValue();
            switch (k) {
                case "fluids" -> {
                    List<String> specs = parseIdOrTagList(v);
                    if (specs == null) return null;
                    if (specs.isEmpty()) {
                        explicitEmptyFluids = true;
                    }
                    for (String s : specs) {
                        if (s.startsWith("#")) fluidTags.add(s.substring(1));
                        else fluidIds.add(s);
                    }
                }
                case "state" -> {
                    if (!(v instanceof Map<?, ?> sm)) return null;
                    for (var se : ((Map<String, Object>) sm).entrySet()) {
                        Object sv = se.getValue();
                        // Ranged state property `{min, max}` falls back cleanly per-leaf!
                        if (sv instanceof Map<?, ?> || sv instanceof List<?> || sv == null) return null;
                        exactStateProps.put(se.getKey(), String.valueOf(sv));
                    }
                }
                default -> {
                    return null;
                }
            }
        }
        // Explicitly empty `HolderSet<Fluid>` (`"fluids": []`) NEVER matches any fluid in Vanilla!
        if (explicitEmptyFluids && fluidIds.isEmpty() && fluidTags.isEmpty()) {
            return Expr.FALSE;
        }
        FluidSetSpec spec = new FluidSetSpec(fluidIds, fluidTags, exactStateProps);
        return new Expr.Query(OpRegistry.PRED_FLUID_MATCHES, List.of(levelExpr, lx, ly, lz, Expr.Const.ofObj(spec)));
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerLightPredicate(Object val, Expr levelExpr, Expr lx, Expr ly, Expr lz) {
        if (!(val instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        for (String k : m.keySet()) {
            if (!"light".equals(k)) return null;
        }
        ScoreRange range = m.containsKey("light") ? parseConstantIntRange(m.get("light")) : new ScoreRange(null, null);
        if (range == null) return null;
        // Vanilla LightPredicate checks `isLoaded(pos)` and `0 <= brightness <= 15`.
        // PRED_LIGHT_LEVEL returns -1 when unloaded; clamping effectiveMin >= 0 rejects unloaded chunks automatically!
        if (range.max() != null && range.max() < 0) {
            return Expr.FALSE;
        }
        int effMin = (range.min() == null || range.min() < 0) ? 0 : range.min();
        ScoreRange effective = new ScoreRange(effMin, range.max());
        Expr lightQuery = new Expr.Query(OpRegistry.PRED_LIGHT_LEVEL, List.of(levelExpr, lx, ly, lz));
        return new Expr.InRange(lightQuery, effective);
    }

    // ---- Entity Properties ----

    @SuppressWarnings("unchecked")
    private static Expr lowerEntityProperties(Map<String, Object> map, ResourceId namedRoot, State st) {
        if (!(map.get("entity") instanceof String target) || target.isEmpty()) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        if (!"this".equals(target)) {
            st.usesNonThisEntity = true;
            if (st.mode == ContextMode.COMMAND) {
                st.nativeLeaves++;
                return Expr.FALSE;
            }
            return st.fallbackInlineNode(map, namedRoot);
        }
        st.usesThisEntity = true;
        Expr notNull = new Expr.Unary(Expr.UnaryOp.NOT_NULL,
                new Expr.Load(StateLoc.CTX_EXECUTOR, ValueType.ENTITY), ValueType.BOOL);

        Object predObj = map.get("predicate");
        if (predObj == null) {
            st.nativeLeaves++;
            return notNull;
        }
        if (!(predObj instanceof Map<?, ?> predRaw)) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Map<String, Object> predMap = (Map<String, Object>) predRaw;
        if (predMap.isEmpty()) {
            st.nativeLeaves++;
            return notNull;
        }

        Expr acc = notNull;
        Map<String, Object> residualPred = new LinkedHashMap<>();

        for (var entry : predMap.entrySet()) {
            String key = entry.getKey();
            String normKey = key.startsWith("minecraft:") ? key.substring("minecraft:".length()) : key;
            Object val = entry.getValue();
            switch (normKey) {
                case "type", "entity_type" -> {
                    List<String> specs = parseIdOrTagList(val);
                    if (specs == null) {
                        residualPred.put(key, val);
                    } else if (specs.isEmpty()) {
                        acc = Expr.and(acc, Expr.FALSE);
                        st.nativeLeaves++;
                    } else {
                        List<String> types = new ArrayList<>();
                        List<String> tags = new ArrayList<>();
                        for (String s : specs) {
                            if (s.startsWith("#")) tags.add(s.substring(1));
                            else types.add(s);
                        }
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_TYPE,
                                List.of(Expr.Const.ofObj(new EntityTypeSpec(types, tags)))));
                        st.nativeLeaves++;
                    }
                }
                case "flags" -> {
                    if (!(val instanceof Map<?, ?> flagsRaw)) {
                        residualPred.put(key, val);
                        break;
                    }
                    int reqMask = 0;
                    int expMask = 0;
                    Map<String, Object> residualFlags = null;
                    for (var fe : ((Map<String, Object>) flagsRaw).entrySet()) {
                        int bit = flagBitForName(fe.getKey());
                        Boolean want = asBoolOrNull(fe.getValue());
                        if (bit != 0 && want != null) {
                            reqMask |= bit;
                            if (want) expMask |= bit;
                        } else {
                            if (residualFlags == null) residualFlags = new LinkedHashMap<>();
                            residualFlags.put(fe.getKey(), fe.getValue());
                        }
                    }
                    if (reqMask != 0) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_FLAGS,
                                List.of(Expr.Const.ofInt(reqMask), Expr.Const.ofInt(expMask))));
                        st.nativeLeaves++;
                    } else if (residualFlags == null) {
                        st.nativeLeaves++;
                    }
                    if (residualFlags != null) {
                        residualPred.put(key, residualFlags);
                    }
                }
                case "nbt" -> {
                    if (val instanceof String snbt) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_NBT,
                                List.of(Expr.Const.ofString(snbt))));
                        st.nativeLeaves++;
                    } else {
                        residualPred.put(key, val);
                    }
                }
                case "distance" -> {
                    st.usesOrigin = true;
                    DistanceParseResult dpr = parseDistanceSpec(val);
                    if (dpr == null) {
                        residualPred.put(key, val);
                    } else if (dpr.alwaysFalse) {
                        acc = Expr.FALSE;
                        st.nativeLeaves++;
                    } else if (dpr.alwaysTrue) {
                        if (st.mode == ContextMode.LOOT_CONTEXT) {
                            acc = Expr.and(acc, lootOriginGuard());
                        }
                        st.nativeLeaves++;
                    } else {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_DISTANCE,
                                List.of(Expr.Const.ofObj(dpr.spec))));
                        st.nativeLeaves++;
                    }
                }
                case "location" -> {
                    if (!(val instanceof Map<?, ?> locRaw)) {
                        residualPred.put(key, val);
                        break;
                    }
                    Map<String, Object> locMap = (Map<String, Object>) locRaw;
                    if (locMap.isEmpty()) {
                        st.nativeLeaves++;
                        break;
                    }
                    Expr ex = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X), ValueType.DOUBLE);
                    Expr ey = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Y), ValueType.DOUBLE);
                    Expr ez = new Expr.Load(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z), ValueType.DOUBLE);
                    // Matches Vanilla LootItemEntityPropertyCondition.test (passes context.getLevel(), same as stepping_on).
                    Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
                    Map<String, Object> residualLoc = new LinkedHashMap<>();
                    Expr locExpr = lowerLocationPredicate(locMap, callerLevel, true, ex, ey, ez, residualLoc, st);
                    acc = Expr.and(acc, locExpr);
                    if (!residualLoc.isEmpty()) {
                        residualPred.put(key, residualLoc);
                    }
                }
                case "type_specific" -> {
                    if (!(val instanceof Map<?, ?> tsRaw)) {
                        residualPred.put(key, val);
                        break;
                    }
                    Map<String, Object> tsMap = (Map<String, Object>) tsRaw;
                    Object tsTypeObj = tsMap.get("type");
                    if (tsTypeObj instanceof String tsType && "minecraft:player".equals(normalizeId(tsType))) {
                        Map<String, Object> residualTs = null;
                        int gmMask = GAMEMODE_ALL;
                        boolean hasGm = false;
                        boolean gmValid = true;
                        int inputReqMask = 0;
                        int inputExpMask = 0;
                        boolean hasInput = false;
                        for (var tse : tsMap.entrySet()) {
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
                                    residualTs.put(tk, tse.getValue());
                                }
                            } else if ("input".equals(tk)) {
                                if (!(tse.getValue() instanceof Map<?, ?> inRaw)) {
                                    if (residualTs == null) residualTs = new LinkedHashMap<>();
                                    residualTs.put(tk, tse.getValue());
                                } else {
                                    Map<String, Object> residualInput = null;
                                    for (var ie : ((Map<String, Object>) inRaw).entrySet()) {
                                        int bit = inputBitForName(ie.getKey());
                                        Boolean want = asBoolOrNull(ie.getValue());
                                        if (bit != 0 && want != null) {
                                            inputReqMask |= bit;
                                            if (want) inputExpMask |= bit;
                                            hasInput = true;
                                        } else {
                                            if (residualInput == null) residualInput = new LinkedHashMap<>();
                                            residualInput.put(ie.getKey(), ie.getValue());
                                        }
                                    }
                                    if (inRaw.isEmpty()) {
                                        hasInput = true;
                                    }
                                    if (residualInput != null) {
                                        if (residualTs == null) residualTs = new LinkedHashMap<>();
                                        residualTs.put(tk, residualInput);
                                    }
                                }
                            } else {
                                if (residualTs == null) residualTs = new LinkedHashMap<>();
                                residualTs.put(tk, tse.getValue());
                            }
                        }
                        if (hasInput) {
                            acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_PLAYER_INPUT,
                                    List.of(Expr.Const.ofInt(inputReqMask), Expr.Const.ofInt(inputExpMask))));
                            st.nativeLeaves++;
                        }
                        if ((hasGm && gmValid) || (!hasInput && gmValid)) {
                            acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_PLAYER_GAMEMODE,
                                    List.of(Expr.Const.ofInt(gmMask))));
                            st.nativeLeaves++;
                        }
                        if (residualTs != null) {
                            Map<String, Object> wrapped = new LinkedHashMap<>();
                            wrapped.put("type", "minecraft:player");
                            wrapped.putAll(residualTs);
                            residualPred.put(key, wrapped);
                        }
                    } else {
                        residualPred.put(key, val);
                    }
                }
                case "effects" -> {
                    if (!(val instanceof Map<?, ?> effRaw)) {
                        residualPred.put(key, val);
                        break;
                    }
                    List<String> simpleEffects = new ArrayList<>();
                    Map<String, Object> complexEffects = null;
                    for (var ee : ((Map<String, Object>) effRaw).entrySet()) {
                        String effId = normalizeId(ee.getKey());
                        Object effCrit = ee.getValue();
                        if (effCrit instanceof Map<?, ?> cm && cm.isEmpty()) {
                            simpleEffects.add(effId);
                        } else {
                            if (complexEffects == null) complexEffects = new LinkedHashMap<>();
                            complexEffects.put(ee.getKey(), effCrit);
                        }
                    }
                    if (!simpleEffects.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_EFFECTS,
                                List.of(Expr.Const.ofObj(List.copyOf(simpleEffects)))));
                        st.nativeLeaves++;
                    } else if (complexEffects == null) {
                        st.nativeLeaves++;
                    }
                    if (complexEffects != null) {
                        residualPred.put(key, complexEffects);
                    }
                }
                case "team" -> {
                    if (val instanceof String teamName) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_TEAM,
                                List.of(Expr.Const.ofString(teamName))));
                        st.nativeLeaves++;
                    } else {
                        residualPred.put(key, val);
                    }
                }
                case "stepping_on" -> {
                    if (!(val instanceof Map<?, ?> stepRaw)) {
                        residualPred.put(key, val);
                        break;
                    }
                    Map<String, Object> stepMap = (Map<String, Object>) stepRaw;
                    Expr readyExpr = new Expr.Query(OpRegistry.PRED_STEPPING_ON_READY, List.of());
                    if (stepMap.isEmpty()) {
                        acc = Expr.and(acc, readyExpr);
                        st.nativeLeaves++;
                        break;
                    }
                    Expr callerLevel = new Expr.Load(StateLoc.CTX_DIM, ValueType.LEVEL);
                    Expr onX = new Expr.Query(OpRegistry.PRED_ENTITY_ON_POS_X, List.of());
                    Expr onY = new Expr.Query(OpRegistry.PRED_ENTITY_ON_POS_Y, List.of());
                    Expr onZ = new Expr.Query(OpRegistry.PRED_ENTITY_ON_POS_Z, List.of());
                    Map<String, Object> residualStep = new LinkedHashMap<>();
                    Expr stepLocExpr = lowerLocationPredicate(stepMap, callerLevel, true, onX, onY, onZ, residualStep, st);
                    if (residualStep.size() == stepMap.size()) {
                        residualPred.put(key, val);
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
                        st.nativeLeaves++;
                    } else {
                        residualPred.put(key, val);
                    }
                }
                case "vehicle" -> {
                    if (val instanceof Map<?, ?> vm && vm.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_VEHICLE, List.of()));
                        st.nativeLeaves++;
                    } else {
                        residualPred.put(key, val);
                    }
                }
                case "passenger" -> {
                    if (val instanceof Map<?, ?> pm && pm.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_PASSENGER, List.of()));
                        st.nativeLeaves++;
                    } else {
                        residualPred.put(key, val);
                    }
                }
                case "targeted_entity" -> {
                    if (val instanceof Map<?, ?> tm && tm.isEmpty()) {
                        acc = Expr.and(acc, new Expr.Query(OpRegistry.PRED_ENTITY_HAS_TARGET, List.of()));
                        st.nativeLeaves++;
                    } else {
                        residualPred.put(key, val);
                    }
                }
                default -> {
                    // slots, equipment, movement, components, or non-empty nested vehicle/passenger/targeted_entity
                    residualPred.put(key, val);
                }
            }
        }

        if (acc.equals(Expr.FALSE)) {
            return Expr.FALSE;
        }
        if (residualPred.isEmpty()) {
            return acc;
        }
        if (residualPred.size() == predMap.size() && acc.equals(notNull)) {
            return st.fallbackInlineNode(map, namedRoot);
        }
        Map<String, Object> residualCondition = new LinkedHashMap<>();
        String condKey = (map.containsKey("type") && !map.containsKey("condition")) ? "type" : "condition";
        residualCondition.put(condKey, "minecraft:entity_properties");
        residualCondition.put("entity", "this");
        residualCondition.put("predicate", residualPred);
        return Expr.and(acc, st.fallbackInlineNode(residualCondition, null));
    }

    // ---- NumberProvider, IntRange, DoubleBounds & Spec Helpers ----

    @SuppressWarnings("unchecked")
    private static Expr lowerIntRange(Expr valueExpr, Object rangeObj, State st) {
        if (rangeObj instanceof Number n) {
            int exact = Math.round((float) n.doubleValue());
            return Expr.eq(valueExpr, Expr.Const.ofInt(exact));
        }
        if (!(rangeObj instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        Object minObj = m.get("min");
        Object maxObj = m.get("max");
        if (minObj == null && maxObj == null) {
            return Expr.TRUE;
        }
        Integer cMin = minObj == null ? null : extractConstantInt(minObj);
        Integer cMax = maxObj == null ? null : extractConstantInt(maxObj);
        if ((minObj == null || cMin != null) && (maxObj == null || cMax != null)) {
            if (cMin != null && cMin.equals(cMax)) {
                return Expr.eq(valueExpr, Expr.Const.ofInt(cMin));
            }
            return new Expr.InRange(valueExpr, new ScoreRange(cMin, cMax));
        }
        // Dynamic IntRange (e.g. ScoreboardValue bounds)
        Expr acc = Expr.TRUE;
        if (minObj != null) {
            Expr minExpr = lowerIntNumberProvider(minObj, st);
            if (minExpr == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.GE, valueExpr, minExpr, ValueType.BOOL));
        }
        if (maxObj != null) {
            Expr maxExpr = lowerIntNumberProvider(maxObj, st);
            if (maxExpr == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.LE, valueExpr, maxExpr, ValueType.BOOL));
        }
        return acc;
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerIntNumberProvider(Object obj, State st) {
        if (obj instanceof Number n) {
            return Expr.Const.ofInt(Math.round((float) n.doubleValue()));
        }
        if (!(obj instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        Object typeObj = m.get("type");
        if (!(typeObj instanceof String typeRaw)) return null;
        String type = normalizeId(typeRaw);
        return switch (type) {
            case "minecraft:constant" -> {
                Double d = asDoubleOrNull(m.get("value"));
                yield d == null ? null : Expr.Const.ofInt(Math.round(d.floatValue()));
            }
            case "minecraft:score" -> lowerScoreboardValueInt(m, st);
            default -> null;
        };
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerFloatNumberProvider(Object obj, State st) {
        if (obj instanceof Number n) {
            return Expr.Const.ofFloat(n.floatValue());
        }
        if (!(obj instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        Object typeObj = m.get("type");
        if (!(typeObj instanceof String typeRaw)) return null;
        String type = normalizeId(typeRaw);
        return switch (type) {
            case "minecraft:constant" -> {
                Double d = asDoubleOrNull(m.get("value"));
                yield d == null ? null : Expr.Const.ofFloat(d.floatValue());
            }
            case "minecraft:score" -> {
                Expr rawScore = lowerScoreboardRawLoad(m, st);
                if (rawScore == null) yield null;
                float scale = 1.0f;
                if (m.containsKey("scale")) {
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

    private static Expr lowerScoreboardValueInt(Map<String, Object> m, State st) {
        Expr rawScore = lowerScoreboardRawLoad(m, st);
        if (rawScore == null) return null;
        float scale = 1.0f;
        if (m.containsKey("scale")) {
            Double sd = asDoubleOrNull(m.get("scale"));
            if (sd == null) return null;
            scale = sd.floatValue();
        }
        // Always preserve Vanilla float rounding (Math.round((float) score * scale)) even for scale == 1.0f
        // so |score| > 2^24 matches ScoreboardValue.getInt parity.
        return new Expr.Query(OpRegistry.PRED_ROUND_SCALED, List.of(rawScore, Expr.Const.ofFloat(scale)));
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerScoreboardRawLoad(Map<String, Object> m, State st) {
        if (!(m.get("score") instanceof String objective) || objective.isEmpty()) return null;
        Object targetObj = m.get("target");
        ScoreHolder holder;
        if (targetObj instanceof String s) {
            if ("this".equals(s)) {
                st.usesThisEntity = true;
                holder = ScoreHolder.SELF;
            } else {
                st.usesNonThisEntity = true;
                if (st.mode == ContextMode.COMMAND) return Expr.ZERO_INT;
                return null;
            }
        } else if (targetObj instanceof Map<?, ?> tmRaw) {
            Map<String, Object> tm = (Map<String, Object>) tmRaw;
            String tType = tm.get("type") instanceof String s ? normalizeId(s) : "";
            if ("minecraft:fixed".equals(tType) && tm.get("name") instanceof String name && !name.isEmpty()) {
                holder = new ScoreHolder.Named(name);
            } else if ("minecraft:context".equals(tType) && tm.get("target") instanceof String ctxTarget) {
                if ("this".equals(ctxTarget)) {
                    st.usesThisEntity = true;
                    holder = ScoreHolder.SELF;
                } else {
                    st.usesNonThisEntity = true;
                    if (st.mode == ContextMode.COMMAND) return Expr.ZERO_INT;
                    return null;
                }
            } else {
                return null;
            }
        } else {
            return null;
        }
        ScoreSlot slot = new ScoreSlot(holder, objective, st.isDummy(objective));
        return new Expr.Load(new StateLoc.Score(slot), ValueType.INT);
    }

    @SuppressWarnings("unchecked")
    private static Integer extractConstantInt(Object obj) {
        if (obj instanceof Number n) return Math.round((float) n.doubleValue());
        if (obj instanceof Map<?, ?> rawMap) {
            Map<String, Object> m = (Map<String, Object>) rawMap;
            if (m.get("type") instanceof String s && "minecraft:constant".equals(normalizeId(s))) {
                Double d = asDoubleOrNull(m.get("value"));
                return d == null ? null : Math.round(d.floatValue());
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static ScoreRange parseConstantIntRange(Object obj) {
        if (obj instanceof Number n) {
            return ScoreRange.exact(Math.round((float) n.doubleValue()));
        }
        if (!(obj instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        Integer min = m.containsKey("min") ? asIntOrNull(m.get("min")) : null;
        Integer max = m.containsKey("max") ? asIntOrNull(m.get("max")) : null;
        if (m.containsKey("min") && min == null) return null;
        if (m.containsKey("max") && max == null) return null;
        return new ScoreRange(min, max);
    }

    @SuppressWarnings("unchecked")
    private static Expr lowerDoubleBounds(Expr valueExpr, Object boundsObj) {
        if (boundsObj instanceof Number n) {
            double v = n.doubleValue();
            return Expr.and(
                    new Expr.Binary(Expr.BinaryOp.GE, valueExpr, Expr.Const.ofDouble(v), ValueType.BOOL),
                    new Expr.Binary(Expr.BinaryOp.LE, valueExpr, Expr.Const.ofDouble(v), ValueType.BOOL));
        }
        if (!(boundsObj instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        Expr acc = Expr.TRUE;
        if (m.containsKey("min")) {
            Double min = asDoubleOrNull(m.get("min"));
            if (min == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.GE, valueExpr, Expr.Const.ofDouble(min), ValueType.BOOL));
        }
        if (m.containsKey("max")) {
            Double max = asDoubleOrNull(m.get("max"));
            if (max == null) return null;
            acc = Expr.and(acc, new Expr.Binary(Expr.BinaryOp.LE, valueExpr, Expr.Const.ofDouble(max), ValueType.BOOL));
        }
        return acc;
    }

    private record DistanceParseResult(DistanceSpec spec, boolean alwaysTrue, boolean alwaysFalse) {}

    @SuppressWarnings("unchecked")
    private static DistanceParseResult parseDistanceSpec(Object val) {
        if (!(val instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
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
            // Distances (abs(dx), hypot, 3d dist) are always >= 0!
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
                new DistanceSpec(minX, maxX, minY, maxY, minZ, maxZ, minHSq, maxHSq, minASq, maxASq),
                false, false);
    }

    @SuppressWarnings("unchecked")
    private static double[] parseDoubleMinMax(Object obj) {
        if (obj instanceof Number n) {
            double v = n.doubleValue();
            return new double[]{v, v};
        }
        if (!(obj instanceof Map<?, ?> rawMap)) return null;
        Map<String, Object> m = (Map<String, Object>) rawMap;
        for (String k : m.keySet()) {
            if (!"min".equals(k) && !"max".equals(k)) return null;
        }
        double lo = Double.NaN, hi = Double.NaN;
        if (m.containsKey("min")) {
            Double d = asDoubleOrNull(m.get("min"));
            if (d == null) return null;
            lo = d;
        }
        if (m.containsKey("max")) {
            Double d = asDoubleOrNull(m.get("max"));
            if (d == null) return null;
            hi = d;
        }
        return new double[]{lo, hi};
    }

    private static List<String> parseIdOrTagList(Object val) {
        if (val instanceof String s && !s.isEmpty()) {
            return List.of(normalizeIdOrTag(s));
        }
        if (val instanceof List<?> list) {
            List<String> out = new ArrayList<>(list.size());
            for (Object item : list) {
                if (!(item instanceof String s) || s.isEmpty()) return null;
                out.add(normalizeIdOrTag(s));
            }
            return List.copyOf(out);
        }
        return null;
    }

    private static Integer parseGameModeMask(Object val) {
        if (val instanceof String s) {
            int bit = gameModeBit(s);
            return bit == 0 ? null : bit;
        }
        if (val instanceof List<?> list) {
            int mask = 0;
            for (Object item : list) {
                if (!(item instanceof String s)) return null;
                int bit = gameModeBit(s);
                if (bit == 0) return null;
                mask |= bit;
            }
            return mask;
        }
        return null;
    }

    public static int gameModeBit(String mode) {
        return PredicateSpecs.gameModeBit(mode);
    }

    public static int inputBitForName(String name) {
        return PredicateSpecs.inputBitForName(name);
    }

    public static int flagBitForName(String name) {
        return PredicateSpecs.flagBitForName(name);
    }

    private static String normalizeId(String raw) {
        int colon = raw.indexOf(':');
        return colon >= 0 ? raw : "minecraft:" + raw;
    }

    private static String normalizeIdOrTag(String raw) {
        if (raw.startsWith("#")) {
            return "#" + normalizeId(raw.substring(1));
        }
        return normalizeId(raw);
    }

    private static Boolean asBoolOrNull(Object o) {
        if (o instanceof Boolean b) return b;
        // SNBT byte booleans `1b` / `0b`
        if (o instanceof Byte b && (b == 0 || b == 1)) return b == 1;
        return null;
    }

    private static Integer asIntOrNull(Object o) {
        if (o instanceof Integer i) return i;
        if (o instanceof Long l && l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE) return l.intValue();
        if (o instanceof Byte b) return b.intValue();
        if (o instanceof Short s) return s.intValue();
        if (o instanceof Number n) {
            double d = n.doubleValue();
            if (Double.isFinite(d) && d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE) {
                return (int) d;
            }
        }
        return null;
    }

    private static Long asLongOrNull(Object o) {
        if (o instanceof Long l) return l;
        if (o instanceof Integer i) return i.longValue();
        if (o instanceof Byte b) return b.longValue();
        if (o instanceof Short s) return s.longValue();
        return null;
    }

    private static Double asDoubleOrNull(Object o) {
        if (o instanceof Number n) {
            double d = n.doubleValue();
            return Double.isFinite(d) ? d : null;
        }
        return null;
    }

    // ---- Unified JSON + SNBT Parser & Canonical JSON Serializer ----

    /**
     * Parses BOTH standard JSON and Minecraft inline SNBT (unquoted keys, single quotes,
     * numeric suffixes {@code b/s/l/f/d}, trailing commas) into a canonical Java value tree
     * ({@code Map<String, Object>}, {@code List<Object>}, {@code String}, {@code Boolean}, {@code Number}).
     */
    public static Object parseJsonOrSnbt(String input) {
        return JsonSnbtCodec.parseJsonOrSnbt(input);
    }

    public static String toJsonString(Object node) {
        return JsonSnbtCodec.toJsonString(node);
    }
}
