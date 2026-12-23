package com.mcfjit.ir.predicate;

import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.OpRegistry;
import com.mcfjit.ir.model.PredicateSpecs;
import com.mcfjit.ir.model.ResourceId;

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
 * Single-source-of-truth Minecraft Predicate JSON/SNBT lowerer operating over {@link PredJsonNode}.
 * <p>
 * Drives BOTH {@code :mcf-ir}'s {@code PredicateLowerer} (Java {@code Map}/{@code List} trees) and
 * {@code :mcf-brigadier-frontend}'s {@code JsonPredicateLowerer} (Gson {@code JsonElement} trees
 * with compile-time residual {@code LootItemCondition} decoding).
 */
public final class PredicateTreeLowerer {

    public static final int DEFAULT_MAX_REF_DEPTH = PredicateSpecs.MAX_REF_DEPTH;
    public static final int DEFAULT_MAX_EXPANDED_NODES = PredicateSpecs.MAX_EXPANDED_NODES;
    public static final int DEFAULT_MAX_NESTING_DEPTH = PredicateSpecs.MAX_NESTING_DEPTH;

    /** Resolved named predicate target returned by reference resolvers. */
    public record ResolvedTree(PredJsonNode node, Object originalCondition) {
        public static ResolvedTree of(PredJsonNode node) {
            return new ResolvedTree(node, null);
        }

        public static ResolvedTree of(PredJsonNode node, Object originalCondition) {
            return new ResolvedTree(node, originalCondition);
        }
    }

    /** Immutable lowering options bundle. */
    public record Options(
            Function<ResourceId, ResolvedTree> refResolver,
            Map<String, ObjectiveKind> objectiveKinds,
            PredicateSpecs.ContextMode mode,
            Function<PredJsonNode, Object> decodeResidualCondition,
            Function<Object, Expr> residualObjectExprFactory,
            String rawInlineFallbackText
    ) {
        public static final Options DEFAULT_COMMAND =
                new Options(null, Map.of(), PredicateSpecs.ContextMode.COMMAND, null, null, null);
        public static final Options DEFAULT_LOOT =
                new Options(null, Map.of(), PredicateSpecs.ContextMode.LOOT_CONTEXT, null, null, null);

        public Options {
            objectiveKinds = objectiveKinds == null ? Map.of() : Map.copyOf(objectiveKinds);
            mode = mode == null ? PredicateSpecs.ContextMode.COMMAND : mode;
        }
    }

    public static final PredicateTreeLowerer DEFAULT = builder().build();

    private final Map<String, PredConditionHandler> handlers;
    private final int maxRefDepth;
    private final int maxExpandedNodes;
    private final int maxNestingDepth;

    private PredicateTreeLowerer(
            Map<String, PredConditionHandler> handlers,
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

    public Map<String, PredConditionHandler> handlers() {
        return handlers;
    }

    public int maxRefDepth() { return maxRefDepth; }
    public int maxExpandedNodes() { return maxExpandedNodes; }
    public int maxNestingDepth() { return maxNestingDepth; }

    public static final class Builder {
        private final Map<String, PredConditionHandler> handlers = BuiltInPredicateHandlers.defaultHandlers();
        private int maxRefDepth = DEFAULT_MAX_REF_DEPTH;
        private int maxExpandedNodes = DEFAULT_MAX_EXPANDED_NODES;
        private int maxNestingDepth = DEFAULT_MAX_NESTING_DEPTH;

        public Builder register(String conditionId, PredConditionHandler handler) {
            Objects.requireNonNull(conditionId, "conditionId");
            Objects.requireNonNull(handler, "handler");
            handlers.put(PredConditionHandler.LoweringContext.normalizeId(conditionId), handler);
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

        public PredicateTreeLowerer build() {
            return new PredicateTreeLowerer(handlers, maxRefDepth, maxExpandedNodes, maxNestingDepth);
        }
    }

    public PredicateSpecs.LowerResult lower(
            PredJsonNode rootNode,
            Object originalCondition,
            ResourceId namedRoot,
            Options options
    ) {
        Options opts = options == null ? Options.DEFAULT_COMMAND : options;
        State st = new State(this, opts, rootNode, originalCondition, namedRoot);
        if (rootNode == null || rootNode.isNull()) {
            return st.finish(st.fallbackCondition(rootNode));
        }
        if (namedRoot != null) {
            st.visiting.add(namedRoot);
        }
        try {
            Expr expr = st.lowerNode(rootNode, namedRoot, originalCondition, 0, 0);
            return st.finish(expr);
        } catch (RuntimeException ex) {
            return st.finish(st.fallbackWholeRoot(rootNode));
        } finally {
            if (namedRoot != null) {
                st.visiting.remove(namedRoot);
            }
        }
    }

    public PredicateSpecs.LowerResult lowerNamed(ResourceId predId, Options options) {
        Objects.requireNonNull(predId, "predId");
        Options opts = options == null ? Options.DEFAULT_COMMAND : options;
        if (opts.refResolver() == null) {
            State st = new State(this, opts, null, null, predId);
            return st.finish(st.fallbackNamedRef(predId));
        }
        ResolvedTree resolved = opts.refResolver().apply(predId);
        if (resolved == null || resolved.node() == null) {
            State st = new State(this, opts, null, resolved != null ? resolved.originalCondition() : null, predId);
            if (resolved != null && resolved.originalCondition() != null && opts.residualObjectExprFactory() != null) {
                return st.finish(st.residualObjectExpr(resolved.originalCondition()));
            }
            return st.finish(st.fallbackNamedRef(predId));
        }
        return lower(resolved.node(), resolved.originalCondition(), predId, opts);
    }

    private static final class State implements PredConditionHandler.LoweringContext {
        final PredicateTreeLowerer owner;
        final Options opts;
        final PredJsonNode rootNode;
        final Object originalRootCondition;
        final ResourceId namedRoot;
        final Set<ResourceId> visiting = new HashSet<>();

        int activeRefDepth = 0;
        int activeNestDepth = 0;
        ResourceId activeNamedId = null;
        PredJsonNode activeNamedNode = null;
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
                PredicateTreeLowerer owner,
                Options opts,
                PredJsonNode rootNode,
                Object originalRootCondition,
                ResourceId namedRoot
        ) {
            this.owner = owner;
            this.opts = opts;
            this.rootNode = rootNode;
            this.originalRootCondition = originalRootCondition;
            this.namedRoot = namedRoot;
            this.seenTypeKey = detectTypeKey(rootNode);
        }

        private static boolean detectTypeKey(PredJsonNode el) {
            if (el == null || el.isNull()) return false;
            if (el.isObject()) {
                if (el.has("type") && !el.has("condition")) return true;
                if (el.has("condition")) return false;
                return false;
            }
            if (el.isArray()) {
                for (PredJsonNode item : el.elements()) {
                    if (detectTypeKey(item)) return true;
                }
            }
            return false;
        }

        @Override public PredicateSpecs.ContextMode mode() { return opts.mode(); }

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
        public Expr lowerChild(PredJsonNode element) {
            return lowerNode(element, null, null, activeRefDepth, activeNestDepth + 1);
        }

        @Override
        public Expr lowerReference(String refName, PredJsonNode rawNode) {
            ResourceId targetId;
            try {
                targetId = ResourceId.parse(refName);
            } catch (RuntimeException ex) {
                return fallbackCondition(rawNode);
            }
            if (visiting.contains(targetId)) {
                markNativeLeaf();
                return Expr.FALSE;
            }
            if (opts.refResolver() == null
                    || activeRefDepth >= owner.maxRefDepth
                    || activeNestDepth >= owner.maxNestingDepth
                    || expandedNodes >= owner.maxExpandedNodes) {
                return fallbackNamedRef(targetId);
            }
            ResolvedTree resolved = opts.refResolver().apply(targetId);
            if (resolved == null || resolved.node() == null) {
                if (resolved != null && resolved.originalCondition() != null && opts.residualObjectExprFactory() != null) {
                    return residualObjectExpr(resolved.originalCondition());
                }
                return fallbackNamedRef(targetId);
            }
            visiting.add(targetId);
            try {
                return lowerNode(resolved.node(), targetId, resolved.originalCondition(),
                        activeRefDepth + 1, activeNestDepth + 1);
            } finally {
                visiting.remove(targetId);
            }
        }

        @Override
        public Expr lowerTermList(List<PredJsonNode> terms, boolean isAnd, PredJsonNode wholeNode) {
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
                    List<PredJsonNode> remaining = terms.subList(i, terms.size());
                    PredJsonNode remNode;
                    if (remaining.size() == 1) {
                        remNode = remaining.get(0);
                    } else {
                        boolean useType = seenTypeKey || detectTypeKey(wholeNode);
                        if (!useType) {
                            for (PredJsonNode r : remaining) {
                                if (detectTypeKey(r)) {
                                    useType = true;
                                    break;
                                }
                            }
                        }
                        String condKey = useType ? "type" : "condition";
                        PredJsonNode prototype = wholeNode != null ? wholeNode : remaining.get(0);
                        remNode = prototype.wrapTermsObject(
                                condKey, isAnd ? "minecraft:all_of" : "minecraft:any_of", remaining);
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
                PredJsonNode node,
                ResourceId nodeNamedId,
                Object nodeOriginalCond,
                int refDepth,
                int nestDepth
        ) {
            int prevRef = activeRefDepth;
            int prevNest = activeNestDepth;
            ResourceId prevNamedId = activeNamedId;
            PredJsonNode prevNamedEl = activeNamedNode;
            Object prevOrig = activeOriginalCondition;

            activeRefDepth = refDepth;
            activeNestDepth = nestDepth;
            activeNamedId = nodeNamedId;
            activeNamedNode = nodeNamedId != null ? node : null;
            activeOriginalCondition = nodeOriginalCond;

            try {
                if (node == null || node.isNull()) {
                    return fallbackCondition(node);
                }
                if (nestDepth >= owner.maxNestingDepth || ++expandedNodes > owner.maxExpandedNodes) {
                    return fallbackCondition(node);
                }
                if (node.isArray()) {
                    return lowerTermList(node.elements(), true, node);
                }
                if (BuiltInPredicateHandlers.isNonEmptyNonTagString(node)) {
                    return lowerReference(node.asString(), node);
                }
                if (!node.isObject()) {
                    return fallbackCondition(node);
                }
                if (node.has("type") && !node.has("condition")) {
                    seenTypeKey = true;
                }
                String condRaw = node.has("condition")
                        ? BuiltInPredicateHandlers.asStringOrNull(node.get("condition"))
                        : BuiltInPredicateHandlers.asStringOrNull(node.get("type"));
                if (condRaw == null || condRaw.isEmpty()) {
                    return fallbackCondition(node);
                }
                String condId = PredConditionHandler.LoweringContext.normalizeId(condRaw);
                PredConditionHandler handler = owner.handlers.get(condId);
                if (handler == null) {
                    return fallbackCondition(node);
                }
                return handler.lower(node, this);
            } finally {
                activeRefDepth = prevRef;
                activeNestDepth = prevNest;
                activeNamedId = prevNamedId;
                activeNamedNode = prevNamedEl;
                activeOriginalCondition = prevOrig;
            }
        }

        private static boolean sameNode(PredJsonNode a, PredJsonNode b) {
            if (a == b) return a != null;
            if (a == null || b == null) return false;
            Object ra = a.unwrapRaw();
            return ra != null && ra == b.unwrapRaw();
        }

        @Override
        public Expr fallbackCondition(PredJsonNode node) {
            if (sameNode(node, rootNode) && originalRootCondition != null && opts.residualObjectExprFactory() != null) {
                return residualObjectExpr(originalRootCondition);
            }
            if (activeOriginalCondition != null && sameNode(node, activeNamedNode) && opts.residualObjectExprFactory() != null) {
                return residualObjectExpr(activeOriginalCondition);
            }
            if (activeNamedId != null && sameNode(node, activeNamedNode)) {
                return fallbackNamedRef(activeNamedId);
            }
            if (sameNode(node, rootNode) && opts.rawInlineFallbackText() != null) {
                return inlineJsonFallbackExpr(opts.rawInlineFallbackText());
            }
            return fallbackSubNode(node);
        }

        Expr fallbackWholeRoot(PredJsonNode node) {
            if (originalRootCondition != null && opts.residualObjectExprFactory() != null) {
                return residualObjectExpr(originalRootCondition);
            }
            if (namedRoot != null) {
                return fallbackNamedRef(namedRoot);
            }
            if (opts.rawInlineFallbackText() != null) {
                return inlineJsonFallbackExpr(opts.rawInlineFallbackText());
            }
            return fallbackSubNode(node);
        }

        private Expr fallbackSubNode(PredJsonNode node) {
            if (BuiltInPredicateHandlers.isNonEmptyNonTagString(node)) {
                try {
                    return fallbackNamedRef(ResourceId.parse(node.asString()));
                } catch (IllegalArgumentException ignored) {
                    // Fall through to generic fail-closed residual handling.
                }
            }
            if (node != null && node.isArray()) {
                String condKey = (seenTypeKey || detectTypeKey(node)) ? "type" : "condition";
                node = node.wrapTermsObject(condKey, "minecraft:all_of", node.elements());
            }
            if (node != null && opts.decodeResidualCondition() != null && opts.residualObjectExprFactory() != null) {
                Object decoded = safeDecode(opts.decodeResidualCondition(), node);
                if (decoded == null && node.isObject() && node.has("condition") && !node.has("type")) {
                    PredJsonNode retry = node.withTypeKeyInsteadOfCondition();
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
            return inlineJsonFallbackExpr(node == null ? "{}" : node.toJsonString());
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
            return opts.residualObjectExprFactory().apply(conditionObj);
        }

        Expr inlineJsonFallbackExpr(String json) {
            fallbackLeaves++;
            usesOrigin = true;
            usesThisEntity = true;
            return new Expr.Query(OpRegistry.PREDICATE_EVAL_INLINE, List.of(Expr.Const.ofString(json)));
        }

        private static Object safeDecode(Function<PredJsonNode, Object> decoder, PredJsonNode el) {
            try {
                return decoder.apply(el);
            } catch (RuntimeException ignored) {
                return null;
            }
        }

        PredicateSpecs.LowerResult finish(Expr expr) {
            return new PredicateSpecs.LowerResult(
                    expr, nativeLeaves, fallbackLeaves, usesRng, usesOrigin, usesThisEntity, usesNonThisEntity);
        }
    }
}
