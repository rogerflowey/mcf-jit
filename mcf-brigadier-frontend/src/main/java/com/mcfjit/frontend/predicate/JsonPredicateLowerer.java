package com.mcfjit.frontend.predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.parser.PredicateLowerer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Unified Gson-native predicate lowerer (ADR-8).
 * <p>
 * Architecture invariants:
 * <ul>
 *   <li><b>ZERO {@code MiniJson} / ZERO {@code JsonSnbtParser} / ZERO {@code net.minecraft.*}</b>:
 *       consumes canonical Gson {@link JsonElement}s encoded directly by Vanilla's
 *       {@code LootItemCondition.DIRECT_CODEC + JsonOps}.</li>
 *   <li><b>Modular {@link ConditionHandler} registry</b>: extensible per-condition-ID dispatch;
 *       every built-in handler validates all top-level keys and fails closed on unknown keys or
 *       unknown conditions.</li>
 *   <li><b>Zero-reparse compile-time residual decoding</b>: whole-tree fallback preserves the
 *       original live Vanilla {@code LootItemCondition} object directly inside
 *       {@link FrontendOps#PRED_RESIDUAL_COND}; partial leaf fallback invokes
 *       {@code decodeResidualCondition} ONCE at compile time and embeds the decoded live object
 *       into {@code Expr.Const.ofObj(residualCondition)}.</li>
 *   <li><b>Cycle, nesting depth, and node-budget guards</b>: bounded reference expansion prevents
 *       cyclic or diamond DAG blowups while falling back cleanly per residual subtree.</li>
 * </ul>
 */
public final class JsonPredicateLowerer {

    public static final int DEFAULT_MAX_REF_DEPTH = PredicateLowerer.MAX_REF_DEPTH;
    public static final int DEFAULT_MAX_EXPANDED_NODES = PredicateLowerer.MAX_EXPANDED_NODES;
    public static final int DEFAULT_MAX_NESTING_DEPTH = PredicateLowerer.MAX_NESTING_DEPTH;

    static {
        FrontendOps.ensureRegistered();
    }

    /** Resolved named predicate target returned by reference resolvers. */
    public record ResolvedPredicate(JsonElement json, Object originalCondition) {
        public static ResolvedPredicate of(JsonElement json) {
            return new ResolvedPredicate(json, null);
        }

        public static ResolvedPredicate of(JsonElement json, Object originalCondition) {
            return new ResolvedPredicate(json, originalCondition);
        }
    }

    /** Immutable lowering options bundle. */
    public record Options(
            Function<ResourceId, ResolvedPredicate> refResolver,
            Map<String, ObjectiveKind> objectiveKinds,
            PredicateLowerer.ContextMode mode,
            Function<JsonElement, Object> decodeResidualCondition
    ) {
        public static final Options DEFAULT_COMMAND = new Options(null, Map.of(), PredicateLowerer.ContextMode.COMMAND, null);
        public static final Options DEFAULT_LOOT = new Options(null, Map.of(), PredicateLowerer.ContextMode.LOOT_CONTEXT, null);

        public Options {
            objectiveKinds = objectiveKinds == null ? Map.of() : Map.copyOf(objectiveKinds);
            mode = mode == null ? PredicateLowerer.ContextMode.COMMAND : mode;
        }
    }

    public static final JsonPredicateLowerer DEFAULT = builder().build();

    private final Map<String, ConditionHandler> handlers;
    private final int maxRefDepth;
    private final int maxExpandedNodes;
    private final int maxNestingDepth;

    private JsonPredicateLowerer(
            Map<String, ConditionHandler> handlers,
            int maxRefDepth,
            int maxExpandedNodes,
            int maxNestingDepth
    ) {
        this.handlers = Collections.unmodifiableMap(new LinkedHashMap<>(handlers));
        this.maxRefDepth = maxRefDepth;
        this.maxExpandedNodes = maxExpandedNodes;
        this.maxNestingDepth = maxNestingDepth;
    }

    public static Builder builder() {
        return new Builder();
    }

    public Map<String, ConditionHandler> handlers() {
        return handlers;
    }

    public int maxRefDepth() { return maxRefDepth; }
    public int maxExpandedNodes() { return maxExpandedNodes; }
    public int maxNestingDepth() { return maxNestingDepth; }

    public static final class Builder {
        private final Map<String, ConditionHandler> handlers = BuiltInConditionHandlers.defaultHandlers();
        private int maxRefDepth = DEFAULT_MAX_REF_DEPTH;
        private int maxExpandedNodes = DEFAULT_MAX_EXPANDED_NODES;
        private int maxNestingDepth = DEFAULT_MAX_NESTING_DEPTH;

        public Builder register(String conditionId, ConditionHandler handler) {
            Objects.requireNonNull(conditionId, "conditionId");
            Objects.requireNonNull(handler, "handler");
            handlers.put(ConditionHandler.LoweringContext.normalizeId(conditionId), handler);
            return this;
        }

        public Builder maxRefDepth(int v) {
            if (v < 1) throw new IllegalArgumentException("maxRefDepth must be >= 1");
            this.maxRefDepth = v;
            return this;
        }

        public Builder maxExpandedNodes(int v) {
            if (v < 1) throw new IllegalArgumentException("maxExpandedNodes must be >= 1");
            this.maxExpandedNodes = v;
            return this;
        }

        public Builder maxNestingDepth(int v) {
            if (v < 1) throw new IllegalArgumentException("maxNestingDepth must be >= 1");
            this.maxNestingDepth = v;
            return this;
        }

        public JsonPredicateLowerer build() {
            return new JsonPredicateLowerer(handlers, maxRefDepth, maxExpandedNodes, maxNestingDepth);
        }
    }

    // ---- Public Entry Points ----

    /**
     * Lowers a Gson {@link JsonElement} predicate, preserving {@code originalCondition} directly
     * on whole-tree fallback and using {@code options.decodeResidualCondition()} to pre-decode
     * any partial residual leaves once at compile time.
     */
    public PredicateLowerer.LowerResult lower(
            JsonElement rootElement,
            Object originalCondition,
            ResourceId namedRoot,
            Options options
    ) {
        Options opts = options == null ? Options.DEFAULT_COMMAND : options;
        State st = new State(this, opts, rootElement, originalCondition, namedRoot);
        if (rootElement == null || rootElement.isJsonNull()) {
            return st.finish(st.fallbackCondition(rootElement));
        }
        if (namedRoot != null) {
            st.visiting.add(namedRoot);
        }
        try {
            Expr expr = st.lowerNode(rootElement, namedRoot, originalCondition, 0, 0);
            return st.finish(expr);
        } catch (RuntimeException ex) {
            return st.finish(st.fallbackWholeRoot(rootElement));
        } finally {
            if (namedRoot != null) {
                st.visiting.remove(namedRoot);
            }
        }
    }

    /** Convenience overload for inline Gson {@link JsonElement} lowering with optional original live condition. */
    public PredicateLowerer.LowerResult lower(JsonElement rootElement, Object originalCondition, Options options) {
        return lower(rootElement, originalCondition, null, options);
    }

    /** Convenience overload for inline Gson {@link JsonElement} lowering in {@code COMMAND} mode. */
    public PredicateLowerer.LowerResult lower(JsonElement rootElement) {
        return lower(rootElement, null, null, Options.DEFAULT_COMMAND);
    }

    /** Convenience overload parsing RFC-8259 JSON via Gson {@link JsonParser#parseString(String)}. */
    public PredicateLowerer.LowerResult lowerJsonString(String json, Object originalCondition, Options options) {
        Objects.requireNonNull(json, "json");
        JsonElement el;
        try {
            el = JsonParser.parseString(json);
        } catch (JsonParseException ex) {
            Options opts = options == null ? Options.DEFAULT_COMMAND : options;
            State st = new State(this, opts, null, originalCondition, null);
            if (originalCondition != null) {
                return st.finish(st.residualObjectExpr(originalCondition));
            }
            return st.finish(st.inlineJsonFallbackExpr(json));
        }
        return lower(el, originalCondition, null, options);
    }

    /** Lowers a named predicate resolved via {@code options.refResolver()}. */
    public PredicateLowerer.LowerResult lowerNamed(ResourceId predId, Options options) {
        Objects.requireNonNull(predId, "predId");
        Options opts = options == null ? Options.DEFAULT_COMMAND : options;
        if (opts.refResolver() == null) {
            State st = new State(this, opts, null, null, predId);
            return st.finish(st.fallbackNamedRef(predId));
        }
        ResolvedPredicate resolved = opts.refResolver().apply(predId);
        if (resolved == null || resolved.json() == null) {
            State st = new State(this, opts, null, resolved != null ? resolved.originalCondition() : null, predId);
            if (resolved != null && resolved.originalCondition() != null) {
                return st.finish(st.residualObjectExpr(resolved.originalCondition()));
            }
            return st.finish(st.fallbackNamedRef(predId));
        }
        return lower(resolved.json(), resolved.originalCondition(), predId, opts);
    }

    // ---- Internal Lowering State & LoweringContext Implementation ----

    private static final class State implements ConditionHandler.LoweringContext {
        final JsonPredicateLowerer owner;
        final Options opts;
        final JsonElement rootElement;
        final Object originalRootCondition;
        final ResourceId namedRoot;
        final Set<ResourceId> visiting = new HashSet<>();

        // Active frame tracking so handler callbacks know the exact current node/depth/ref metadata
        int activeRefDepth = 0;
        int activeNestDepth = 0;
        ResourceId activeNamedId = null;
        JsonElement activeNamedElement = null;
        Object activeOriginalCondition = null;

        int expandedNodes = 0;
        int nativeLeaves = 0;
        int fallbackLeaves = 0;
        boolean usesRng = false;
        boolean usesOrigin = false;
        boolean usesThisEntity = false;
        boolean usesNonThisEntity = false;
        boolean seenTypeKey = false;

        State(
                JsonPredicateLowerer owner,
                Options opts,
                JsonElement rootElement,
                Object originalRootCondition,
                ResourceId namedRoot
        ) {
            this.owner = owner;
            this.opts = opts;
            this.rootElement = rootElement;
            this.originalRootCondition = originalRootCondition;
            this.namedRoot = namedRoot;
            this.seenTypeKey = detectTypeKey(rootElement);
        }

        private static boolean detectTypeKey(JsonElement el) {
            if (el == null || el.isJsonNull()) return false;
            if (el.isJsonObject()) {
                JsonObject o = el.getAsJsonObject();
                if (o.has("type") && !o.has("condition")) return true;
                if (o.has("condition")) return false;
                return false;
            }
            if (el.isJsonArray()) {
                for (JsonElement item : el.getAsJsonArray()) {
                    if (detectTypeKey(item)) return true;
                }
            }
            return false;
        }

        @Override public PredicateLowerer.ContextMode mode() { return opts.mode(); }

        @Override public boolean exactIntSchema() { return seenTypeKey; }

        @Override
        public boolean isDummyObjective(String objective) {
            ObjectiveKind kind = opts.objectiveKinds().get(objective);
            if (kind != null) {
                return kind == ObjectiveKind.DUMMY;
            }
            return !opts.objectiveKinds().containsKey(IrPack.AUTHORITATIVE_SNAPSHOT_KEY);
        }

        @Override public void markNativeLeaf() { nativeLeaves++; }
        @Override public void markUsesRng() { usesRng = true; }
        @Override public void markUsesOrigin() { usesOrigin = true; }
        @Override public void markUsesThisEntity() { usesThisEntity = true; }
        @Override public void markUsesNonThisEntity() { usesNonThisEntity = true; }

        @Override
        public Expr lowerChild(JsonElement element) {
            return lowerNode(element, null, null, activeRefDepth, activeNestDepth + 1);
        }

        @Override
        public Expr lowerReference(String refName, JsonElement rawNode) {
            ResourceId targetId;
            try {
                targetId = ResourceId.parse(refName);
            } catch (RuntimeException ex) {
                return fallbackCondition(rawNode);
            }
            if (visiting.contains(targetId)) {
                // Exact Vanilla ConditionReference.test semantics: ctx.pushVisitedElement(target)
                // returns false on any cyclic back-edge instead of re-entering with an empty visited set.
                markNativeLeaf();
                return Expr.FALSE;
            }
            if (opts.refResolver() == null
                    || activeRefDepth >= owner.maxRefDepth
                    || activeNestDepth >= owner.maxNestingDepth
                    || expandedNodes >= owner.maxExpandedNodes) {
                return fallbackNamedRef(targetId);
            }
            ResolvedPredicate resolved = opts.refResolver().apply(targetId);
            if (resolved == null || resolved.json() == null) {
                if (resolved != null && resolved.originalCondition() != null) {
                    return residualObjectExpr(resolved.originalCondition());
                }
                return fallbackNamedRef(targetId);
            }
            visiting.add(targetId);
            try {
                return lowerNode(resolved.json(), targetId, resolved.originalCondition(),
                        activeRefDepth + 1, activeNestDepth + 1);
            } finally {
                visiting.remove(targetId);
            }
        }

        @Override
        public Expr lowerTermList(List<JsonElement> terms, boolean isAnd, JsonElement wholeNode) {
            if (terms.isEmpty()) {
                return isAnd ? Expr.TRUE : Expr.FALSE;
            }
            if (expandedNodes + terms.size() > owner.maxExpandedNodes) {
                return fallbackCondition(wholeNode);
            }
            Expr shortCircuitConst = isAnd ? Expr.FALSE : Expr.TRUE;
            Expr identityConst = isAnd ? Expr.TRUE : Expr.FALSE;
            List<Expr> lowered = new ArrayList<>(terms.size());
            for (int i = 0; i < terms.size(); i++) {
                if (expandedNodes >= owner.maxExpandedNodes) {
                    List<JsonElement> remaining = terms.subList(i, terms.size());
                    JsonElement remNode;
                    if (remaining.size() == 1) {
                        remNode = remaining.get(0);
                    } else {
                        boolean useType = seenTypeKey || detectTypeKey(wholeNode);
                        if (!useType) {
                            for (JsonElement r : remaining) {
                                if (detectTypeKey(r)) {
                                    useType = true;
                                    break;
                                }
                            }
                        }
                        String condKey = useType ? "type" : "condition";
                        JsonObject wrapper = new JsonObject();
                        wrapper.addProperty(condKey, isAnd ? "minecraft:all_of" : "minecraft:any_of");
                        JsonArray remArr = new JsonArray(remaining.size());
                        for (JsonElement r : remaining) remArr.add(r.deepCopy());
                        wrapper.add("terms", remArr);
                        remNode = wrapper;
                    }
                    lowered.add(fallbackSubNode(remNode));
                    break;
                }
                Expr e = lowerChild(terms.get(i));
                if (e.equals(identityConst)) {
                    continue;
                }
                lowered.add(e);
                if (e.equals(shortCircuitConst)) {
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

        Expr lowerNode(
                JsonElement node,
                ResourceId nodeNamedId,
                Object nodeOriginalCond,
                int refDepth,
                int nestDepth
        ) {
            int prevRef = activeRefDepth;
            int prevNest = activeNestDepth;
            ResourceId prevNamedId = activeNamedId;
            JsonElement prevNamedEl = activeNamedElement;
            Object prevOrig = activeOriginalCondition;

            activeRefDepth = refDepth;
            activeNestDepth = nestDepth;
            activeNamedId = nodeNamedId;
            activeNamedElement = nodeNamedId != null ? node : null;
            activeOriginalCondition = nodeOriginalCond;

            try {
                if (node == null || node.isJsonNull()) {
                    return fallbackCondition(node);
                }
                if (nestDepth >= owner.maxNestingDepth || ++expandedNodes > owner.maxExpandedNodes) {
                    return fallbackCondition(node);
                }
                // JSON array shorthand `[term1, term2, ...]` == `minecraft:all_of`
                if (node.isJsonArray()) {
                    JsonArray arr = node.getAsJsonArray();
                    List<JsonElement> items = new ArrayList<>(arr.size());
                    for (JsonElement el : arr) items.add(el);
                    return lowerTermList(items, true, node);
                }
                // MC 26.3+ inline named predicate reference `"namespace:path"`
                if (BuiltInConditionHandlers.isNonEmptyNonTagString(node)) {
                    return lowerReference(node.getAsString(), node);
                }
                if (!node.isJsonObject()) {
                    return fallbackCondition(node);
                }
                JsonObject obj = node.getAsJsonObject();
                if (obj.has("type") && !obj.has("condition")) {
                    seenTypeKey = true;
                }
                String condRaw = obj.has("condition")
                        ? BuiltInConditionHandlers.asStringOrNull(obj.get("condition"))
                        : BuiltInConditionHandlers.asStringOrNull(obj.get("type"));
                if (condRaw == null || condRaw.isEmpty()) {
                    return fallbackCondition(obj);
                }
                String condId = ConditionHandler.LoweringContext.normalizeId(condRaw);
                ConditionHandler handler = owner.handlers.get(condId);
                if (handler == null) {
                    return fallbackCondition(obj);
                }
                return handler.lower(obj, this);
            } finally {
                activeRefDepth = prevRef;
                activeNestDepth = prevNest;
                activeNamedId = prevNamedId;
                activeNamedElement = prevNamedEl;
                activeOriginalCondition = prevOrig;
            }
        }

        @Override
        public Expr fallbackCondition(JsonElement node) {
            // 1. Whole-tree fallback preserves the exact live Vanilla LootItemCondition (ZERO re-decoding!)
            if (node != null && node == rootElement && originalRootCondition != null) {
                return residualObjectExpr(originalRootCondition);
            }
            if (node != null && activeOriginalCondition != null && node == activeNamedElement) {
                return residualObjectExpr(activeOriginalCondition);
            }
            if (node != null && activeNamedId != null && node == activeNamedElement) {
                return fallbackNamedRef(activeNamedId);
            }
            return fallbackSubNode(node);
        }

        Expr fallbackWholeRoot(JsonElement node) {
            if (originalRootCondition != null) {
                return residualObjectExpr(originalRootCondition);
            }
            if (namedRoot != null) {
                return fallbackNamedRef(namedRoot);
            }
            return fallbackSubNode(node);
        }

        private Expr fallbackSubNode(JsonElement node) {
            // MC 26.3+ bare string predicate reference ("ns:pred") cannot be fed to DIRECT_CODEC:
            // emit a named-predicate ref query directly!
            if (BuiltInConditionHandlers.isNonEmptyNonTagString(node)) {
                try {
                    return fallbackNamedRef(ResourceId.parse(node.getAsString()));
                } catch (IllegalArgumentException ignored) {
                    // Fall through to generic fail-closed residual handling.
                }
            }
            // JSON array shorthand `[term1, term2, ...]` cannot be fed directly to DIRECT_CODEC:
            // wrap into an `all_of` object using the active schema key.
            if (node != null && node.isJsonArray()) {
                JsonObject wrapper = new JsonObject();
                String condKey = (seenTypeKey || detectTypeKey(node)) ? "type" : "condition";
                wrapper.addProperty(condKey, "minecraft:all_of");
                wrapper.add("terms", node.deepCopy());
                node = wrapper;
            }
            if (node != null && opts.decodeResidualCondition() != null) {
                Object decoded = safeDecode(opts.decodeResidualCondition(), node);
                if (decoded == null && node instanceof JsonObject jo && jo.has("condition") && !jo.has("type")) {
                    // Retry with MC 26.3+ "type" discriminator if synthetic wrapper defaulted to "condition".
                    JsonObject retry = jo.deepCopy();
                    retry.add("type", retry.remove("condition"));
                    decoded = safeDecode(opts.decodeResidualCondition(), retry);
                    if (decoded != null) {
                        seenTypeKey = true;
                    }
                }
                if (decoded != null) {
                    return residualObjectExpr(decoded);
                }
            }
            if (node == null && namedRoot != null) {
                return fallbackNamedRef(namedRoot);
            }
            return inlineJsonFallbackExpr(node == null ? "{}" : node.toString());
        }

        @Override
        public Expr fallbackNamedRef(ResourceId predId) {
            fallbackLeaves++;
            usesOrigin = true;
            usesThisEntity = true;
            return new Expr.Query(OpRegistry.PREDICATE_EVAL_REF, List.of(Expr.Const.ofObj(predId)));
        }

        Expr residualObjectExpr(Object conditionObj) {
            fallbackLeaves++;
            usesOrigin = true;
            usesThisEntity = true;
            return new Expr.Query(FrontendOps.PRED_RESIDUAL_COND, List.of(Expr.Const.ofObj(conditionObj)));
        }

        Expr inlineJsonFallbackExpr(String json) {
            fallbackLeaves++;
            usesOrigin = true;
            usesThisEntity = true;
            return new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE, List.of(Expr.Const.ofString(json)));
        }

        private static Object safeDecode(Function<JsonElement, Object> decoder, JsonElement el) {
            try {
                return decoder.apply(el);
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        PredicateLowerer.LowerResult finish(Expr expr) {
            return new PredicateLowerer.LowerResult(
                    expr, nativeLeaves, fallbackLeaves, usesRng, usesOrigin, usesThisEntity, usesNonThisEntity);
        }
    }
}
