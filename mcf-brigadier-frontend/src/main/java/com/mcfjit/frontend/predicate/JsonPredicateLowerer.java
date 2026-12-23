package com.mcfjit.frontend.predicate;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.mcfjit.frontend.FrontendOps;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.predicate.PredConditionHandler;
import com.mcfjit.ir.predicate.PredJsonNode;
import com.mcfjit.ir.predicate.PredicateTreeLowerer;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Gson-native adapter over the unified {@link PredicateTreeLowerer} in {@code :mcf-ir} (ADR-8).
 * <p>
 * Wraps Gson {@link JsonElement}s in lightweight {@link PredJsonNode} views and supplies
 * compile-time residual {@code LootItemCondition} decoding via {@link FrontendOps#PRED_RESIDUAL_COND},
 * guaranteeing a single source of truth for all Minecraft predicate lowering rules.
 */
public final class JsonPredicateLowerer {

    public static final int DEFAULT_MAX_REF_DEPTH = PredicateSpecs.MAX_REF_DEPTH;
    public static final int DEFAULT_MAX_EXPANDED_NODES = PredicateSpecs.MAX_EXPANDED_NODES;
    public static final int DEFAULT_MAX_NESTING_DEPTH = PredicateSpecs.MAX_NESTING_DEPTH;

    static {
        FrontendOps.ensureRegistered();
    }

    private static final Function<Object, Expr> RESIDUAL_EXPR_FACTORY =
            condObj -> new Expr.Query(FrontendOps.PRED_RESIDUAL_COND, List.of(Expr.Const.ofObj(condObj)));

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
            PredicateSpecs.ContextMode mode,
            Function<JsonElement, Object> decodeResidualCondition
    ) {
        public static final Options DEFAULT_COMMAND = new Options(null, Map.of(), PredicateSpecs.ContextMode.COMMAND, null);
        public static final Options DEFAULT_LOOT = new Options(null, Map.of(), PredicateSpecs.ContextMode.LOOT_CONTEXT, null);

        public Options {
            objectiveKinds = objectiveKinds == null ? Map.of() : Map.copyOf(objectiveKinds);
            mode = mode == null ? PredicateSpecs.ContextMode.COMMAND : mode;
        }
    }

    public static final JsonPredicateLowerer DEFAULT = builder().build();

    private final PredicateTreeLowerer delegate;
    private final Map<String, ConditionHandler> exposedHandlers;

    private JsonPredicateLowerer(PredicateTreeLowerer delegate, Map<String, ConditionHandler> exposedHandlers) {
        this.delegate = delegate;
        this.exposedHandlers = Collections.unmodifiableMap(exposedHandlers);
    }

    public static Builder builder() {
        return new Builder();
    }

    public Map<String, ConditionHandler> handlers() {
        return exposedHandlers;
    }

    public int maxRefDepth() { return delegate.maxRefDepth(); }
    public int maxExpandedNodes() { return delegate.maxExpandedNodes(); }
    public int maxNestingDepth() { return delegate.maxNestingDepth(); }

    public static final class Builder {
        private final PredicateTreeLowerer.Builder core = PredicateTreeLowerer.builder();
        private final Map<String, ConditionHandler> customHandlers = new LinkedHashMap<>();

        public Builder register(String conditionId, ConditionHandler handler) {
            Objects.requireNonNull(conditionId, "conditionId");
            Objects.requireNonNull(handler, "handler");
            String norm = ConditionHandler.LoweringContext.normalizeId(conditionId);
            customHandlers.put(norm, handler);
            core.register(norm, (node, ctx) -> handler.lower(toGsonElement(node).getAsJsonObject(), wrapContext(ctx)));
            return this;
        }

        public Builder maxRefDepth(int v) { core.maxRefDepth(v); return this; }
        public Builder maxExpandedNodes(int v) { core.maxExpandedNodes(v); return this; }
        public Builder maxNestingDepth(int v) { core.maxNestingDepth(v); return this; }

        public JsonPredicateLowerer build() {
            PredicateTreeLowerer built = core.build();
            Map<String, ConditionHandler> exposed = new LinkedHashMap<>();
            for (var e : built.handlers().entrySet()) {
                ConditionHandler custom = customHandlers.get(e.getKey());
                if (custom != null) {
                    exposed.put(e.getKey(), custom);
                } else {
                    PredConditionHandler h = e.getValue();
                    exposed.put(e.getKey(), (obj, ctx) -> h.lower(wrapGson(obj), unwrapContext(ctx)));
                }
            }
            return new JsonPredicateLowerer(built, exposed);
        }
    }

    public PredicateSpecs.LowerResult lower(
            JsonElement rootElement,
            Object originalCondition,
            ResourceId namedRoot,
            Options options
    ) {
        Options opts = options == null ? Options.DEFAULT_COMMAND : options;
        return delegate.lower(wrapGson(rootElement), originalCondition, namedRoot, toCoreOptions(opts));
    }

    public PredicateSpecs.LowerResult lower(JsonElement rootElement, Object originalCondition, Options options) {
        return lower(rootElement, originalCondition, null, options);
    }

    public PredicateSpecs.LowerResult lower(JsonElement rootElement) {
        return lower(rootElement, null, null, Options.DEFAULT_COMMAND);
    }

    public PredicateSpecs.LowerResult lowerJsonString(String json, Object originalCondition, Options options) {
        Objects.requireNonNull(json, "json");
        JsonElement el;
        try {
            el = JsonParser.parseString(json);
        } catch (JsonParseException ex) {
            if (originalCondition != null) {
                return new PredicateSpecs.LowerResult(
                        RESIDUAL_EXPR_FACTORY.apply(originalCondition),
                        0, 1, false, true, true, false);
            }
            return new PredicateSpecs.LowerResult(
                    new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE, List.of(Expr.Const.ofString(json))),
                    0, 1, false, true, true, false);
        }
        return lower(el, originalCondition, null, options);
    }

    public PredicateSpecs.LowerResult lowerNamed(ResourceId predId, Options options) {
        Objects.requireNonNull(predId, "predId");
        Options opts = options == null ? Options.DEFAULT_COMMAND : options;
        return delegate.lowerNamed(predId, toCoreOptions(opts));
    }

    private static PredicateTreeLowerer.Options toCoreOptions(Options opts) {
        Function<ResourceId, PredicateTreeLowerer.ResolvedTree> refResolver = (opts.refResolver() == null) ? null : id -> {
            ResolvedPredicate rp = opts.refResolver().apply(id);
            if (rp == null) return null;
            return new PredicateTreeLowerer.ResolvedTree(wrapGson(rp.json()), rp.originalCondition());
        };
        Function<PredJsonNode, Object> decoder = (opts.decodeResidualCondition() == null) ? null
                : node -> opts.decodeResidualCondition().apply(toGsonElement(node));
        return new PredicateTreeLowerer.Options(
                refResolver, opts.objectiveKinds(), opts.mode(), decoder, RESIDUAL_EXPR_FACTORY, null);
    }

    private static PredJsonNode wrapGson(JsonElement el) {
        return (el == null || el.isJsonNull()) ? GsonNode.NULL : new GsonNode(el);
    }

    private static JsonElement toGsonElement(PredJsonNode node) {
        if (node == null || node.isNull()) return JsonNull.INSTANCE;
        if (node instanceof GsonNode gn) return gn.element;
        return JsonParser.parseString(node.toJsonString());
    }

    private static ConditionHandler.LoweringContext wrapContext(PredConditionHandler.LoweringContext ctx) {
        return new ConditionHandler.LoweringContext() {
            @Override public PredicateSpecs.ContextMode mode() { return ctx.mode(); }
            @Override public boolean isDummyObjective(String objective) { return ctx.isDummyObjective(objective); }
            @Override public boolean exactIntSchema() { return ctx.exactIntSchema(); }
            @Override public void markNativeLeaf() { ctx.markNativeLeaf(); }
            @Override public void markUsesRng() { ctx.markUsesRng(); }
            @Override public void markUsesOrigin() { ctx.markUsesOrigin(); }
            @Override public void markUsesThisEntity() { ctx.markUsesThisEntity(); }
            @Override public void markUsesNonThisEntity() { ctx.markUsesNonThisEntity(); }
            @Override public Expr lowerChild(JsonElement element) { return ctx.lowerChild(wrapGson(element)); }
            @Override public Expr lowerReference(String refName, JsonElement rawNode) { return ctx.lowerReference(refName, wrapGson(rawNode)); }
            @Override public Expr lowerTermList(List<JsonElement> terms, boolean isAnd, JsonElement wholeNode) {
                List<PredJsonNode> wrapped = new ArrayList<>(terms.size());
                for (JsonElement t : terms) wrapped.add(wrapGson(t));
                return ctx.lowerTermList(wrapped, isAnd, wrapGson(wholeNode));
            }
            @Override public Expr fallbackCondition(JsonElement node) { return ctx.fallbackCondition(wrapGson(node)); }
            @Override public Expr fallbackNamedRef(ResourceId predId) { return ctx.fallbackNamedRef(predId); }
        };
    }

    private static PredConditionHandler.LoweringContext unwrapContext(ConditionHandler.LoweringContext ctx) {
        return new PredConditionHandler.LoweringContext() {
            @Override public PredicateSpecs.ContextMode mode() { return ctx.mode(); }
            @Override public boolean isDummyObjective(String objective) { return ctx.isDummyObjective(objective); }
            @Override public boolean exactIntSchema() { return ctx.exactIntSchema(); }
            @Override public void markNativeLeaf() { ctx.markNativeLeaf(); }
            @Override public void markUsesRng() { ctx.markUsesRng(); }
            @Override public void markUsesOrigin() { ctx.markUsesOrigin(); }
            @Override public void markUsesThisEntity() { ctx.markUsesThisEntity(); }
            @Override public void markUsesNonThisEntity() { ctx.markUsesNonThisEntity(); }
            @Override public Expr lowerChild(PredJsonNode element) { return ctx.lowerChild(toGsonElement(element)); }
            @Override public Expr lowerReference(String refName, PredJsonNode rawNode) { return ctx.lowerReference(refName, toGsonElement(rawNode)); }
            @Override public Expr lowerTermList(List<PredJsonNode> terms, boolean isAnd, PredJsonNode wholeNode) {
                List<JsonElement> unwrapped = new ArrayList<>(terms.size());
                for (PredJsonNode t : terms) unwrapped.add(toGsonElement(t));
                return ctx.lowerTermList(unwrapped, isAnd, toGsonElement(wholeNode));
            }
            @Override public Expr fallbackCondition(PredJsonNode node) { return ctx.fallbackCondition(toGsonElement(node)); }
            @Override public Expr fallbackNamedRef(ResourceId predId) { return ctx.fallbackNamedRef(predId); }
        };
    }

    private static final class GsonNode implements PredJsonNode {
        static final GsonNode NULL = new GsonNode(JsonNull.INSTANCE);

        final JsonElement element;

        GsonNode(JsonElement element) {
            this.element = element;
        }

        @Override public boolean isNull() { return element == null || element.isJsonNull(); }
        @Override public boolean isObject() { return element != null && element.isJsonObject(); }
        @Override public boolean isArray() { return element != null && element.isJsonArray(); }
        @Override public boolean isPrimitive() { return element != null && element.isJsonPrimitive(); }

        @Override public boolean isString() { return isPrimitive() && element.getAsJsonPrimitive().isString(); }
        @Override public boolean isBoolean() { return isPrimitive() && element.getAsJsonPrimitive().isBoolean(); }
        @Override public boolean isNumber() { return isPrimitive() && element.getAsJsonPrimitive().isNumber(); }

        @Override public String asString() { return element.getAsString(); }
        @Override public boolean asBoolean() { return element.getAsBoolean(); }
        @Override public Number asNumber() { return element.getAsNumber(); }

        @Override public boolean has(String key) { return isObject() && element.getAsJsonObject().has(key); }

        @Override
        public PredJsonNode get(String key) {
            if (!isObject()) return null;
            JsonElement v = element.getAsJsonObject().get(key);
            return v == null ? null : wrapGson(v);
        }

        @Override public Set<String> keySet() { return isObject() ? element.getAsJsonObject().keySet() : Set.of(); }

        @Override
        public Set<Map.Entry<String, PredJsonNode>> entrySet() {
            if (!isObject()) return Set.of();
            JsonObject obj = element.getAsJsonObject();
            Map<String, PredJsonNode> out = new LinkedHashMap<>(obj.size());
            for (var e : obj.entrySet()) {
                out.put(e.getKey(), wrapGson(e.getValue()));
            }
            return out.entrySet();
        }

        @Override
        public int size() {
            if (isObject()) return element.getAsJsonObject().size();
            if (isArray()) return element.getAsJsonArray().size();
            return 0;
        }

        @Override
        public List<PredJsonNode> elements() {
            if (!isArray()) return List.of();
            JsonArray arr = element.getAsJsonArray();
            List<PredJsonNode> out = new ArrayList<>(arr.size());
            for (JsonElement item : arr) {
                out.add(wrapGson(item));
            }
            return out;
        }

        @Override public String toJsonString() { return element == null ? "null" : element.toString(); }
        @Override public Object unwrapRaw() { return element; }

        @Override
        public PredJsonNode wrapTermsObject(String condKey, String condValue, List<PredJsonNode> terms) {
            JsonObject wrapper = new JsonObject();
            wrapper.addProperty(condKey, condValue);
            JsonArray remArr = new JsonArray(terms.size());
            for (PredJsonNode r : terms) {
                remArr.add(toGsonElement(r).deepCopy());
            }
            wrapper.add("terms", remArr);
            return new GsonNode(wrapper);
        }

        @Override
        public PredJsonNode withTypeKeyInsteadOfCondition() {
            if (!isObject()) return this;
            JsonObject retry = element.getAsJsonObject().deepCopy();
            if (retry.has("condition") && !retry.has("type")) {
                retry.add("type", retry.remove("condition"));
            }
            return new GsonNode(retry);
        }
    }
}
