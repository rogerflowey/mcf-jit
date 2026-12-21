package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Immutable, version-independent persistent dynamic selector specification chained cleanly by
 * {@link OpRegistry#SELECTOR_WITH_CLAUSE} ({@code selectorWithClause}) with ZERO {@code net.minecraft.*}
 * imports and ZERO {@code Object[]} varargs allocation.
 * <p>
 * Chains dynamic clauses onto an optional pre-compiled static {@link SelectorPlan} base so
 * runtime bridges ({@code SelectorRuntimeOps}, {@code MockRuntimeOps}) can intersect
 * {@code EntityIndexAccess} dynamic buckets ({@code tag}, {@code type}, {@code type=#tag}) and
 * spatial {@code distance} AABBs directly without formatting or re-parsing selector strings.
 */
public final class DynamicSelectorSpec {

    /** Dynamic clause kind: {@code tag=$(t)} / {@code tag=!$(t)} (value: {@code String}). */
    public static final int CLAUSE_TAG = 0;
    /** Dynamic clause kind: {@code distance=...} (value: {@link DoubleRange}). */
    public static final int CLAUSE_DISTANCE_RANGE = 1;
    /** Dynamic clause kind: {@code type=$(t)} / {@code type=!$(t)} / {@code type=#$(t)} (value: {@link ResourceId} or {@code String}). */
    public static final int CLAUSE_TYPE = 2;
    /** Dynamic clause kind: {@code name=$(n)} / {@code name=!$(n)} (value: {@code String}). */
    public static final int CLAUSE_NAME = 3;
    /** Dynamic clause kind: {@code limit=$(n)} (value: {@link Number} / {@link Integer}). */
    public static final int CLAUSE_LIMIT = 4;
    /** Dynamic clause kind: {@code nbt={...}} / {@code nbt=!{...}} (value: {@link NbtValue.NbtCompound} or live MC {@code CompoundTag} or SNBT {@code String}). */
    public static final int CLAUSE_NBT = 5;
    /** Dynamic clause kind: {@code scores={obj=range}} (value: {@link ScoreRange}, paired with preceding {@link #CLAUSE_SCORE_OBJ} or {@link ScoreClause}). */
    public static final int CLAUSE_SCORE_RANGE = 6;
    /** Dynamic clause kind: raw fallback selector text or cold option text (value: {@code String}). */
    public static final int CLAUSE_RAW_TEXT = 7;
    /** Helper clause kind staging a score objective name for the immediately following {@link #CLAUSE_SCORE_RANGE} (value: {@code String}). */
    public static final int CLAUSE_SCORE_OBJ = 8;

    /** Typed score objective + range pair for {@link #CLAUSE_SCORE_RANGE}. */
    public record ScoreClause(String objective, ScoreRange range) {
        public ScoreClause {
            Objects.requireNonNull(objective, "objective");
            Objects.requireNonNull(range, "range");
        }
    }

    /** One immutable dynamic selector clause entry. */
    public record Clause(int kind, Object value, boolean negated) {
        public Clause {
            if (kind < CLAUSE_TAG || kind > CLAUSE_SCORE_OBJ) {
                throw new IllegalArgumentException("Unknown DynamicSelectorSpec clause kind: " + kind);
            }
        }
    }

    private final SelectorPlan basePlan;
    private final Object rawBase;
    private final DynamicSelectorSpec prev;
    private final Clause clause;
    private final String pendingScoreObj;
    private final int depth;

    private DynamicSelectorSpec(
            SelectorPlan basePlan,
            Object rawBase,
            DynamicSelectorSpec prev,
            Clause clause,
            String pendingScoreObj,
            int depth
    ) {
        this.basePlan = basePlan;
        this.rawBase = rawBase;
        this.prev = prev;
        this.clause = clause;
        this.pendingScoreObj = pendingScoreObj;
        this.depth = depth;
    }

    /** Creates an empty dynamic selector rooted at a static {@link SelectorPlan} base. */
    public static DynamicSelectorSpec fromBase(SelectorPlan basePlan) {
        Objects.requireNonNull(basePlan, "basePlan");
        return new DynamicSelectorSpec(basePlan, null, null, null, null, 0);
    }

    /**
     * Pure persistent chaining step backing {@link OpRegistry#SELECTOR_WITH_CLAUSE}.
     * {@code baseObj} may be a {@link DynamicSelectorSpec}, a static {@link SelectorPlan}, a
     * pre-compiled runtime selector handle (retained in {@link #rawBase()}), a {@code String}
     * selector base (e.g. {@code "@e"}), or {@code null} (defaults to {@code @e}).
     */
    public static DynamicSelectorSpec withClause(Object baseObj, int kind, Object value, boolean negated) {
        DynamicSelectorSpec parent;
        if (baseObj instanceof DynamicSelectorSpec spec) {
            parent = spec;
        } else if (baseObj instanceof SelectorPlan sp) {
            parent = fromBase(sp);
        } else if (baseObj instanceof String s && !s.isEmpty()) {
            SelectorPlan parsed = null;
            try {
                parsed = SelectorPlan.parse(s);
            } catch (RuntimeException ignored) {
            }
            parent = new DynamicSelectorSpec(parsed, parsed == null ? s : null, null, null, null, 0);
        } else if (baseObj != null) {
            parent = new DynamicSelectorSpec(null, baseObj, null, null, null, 0);
        } else {
            parent = fromBase(SelectorPlan.parse("@e"));
        }

        if (kind == CLAUSE_SCORE_OBJ) {
            String objName = value != null ? String.valueOf(value) : null;
            return new DynamicSelectorSpec(parent.basePlan, parent.rawBase, parent.prev, parent.clause, objName, parent.depth);
        }

        Object normalizedVal = value;
        if (kind == CLAUSE_SCORE_RANGE && !(value instanceof ScoreClause)) {
            String obj = parent.pendingScoreObj;
            if (obj != null && value instanceof ScoreRange sr) {
                normalizedVal = new ScoreClause(obj, sr);
            }
        }

        Clause c = new Clause(kind, normalizedVal, negated);
        return new DynamicSelectorSpec(parent.basePlan, parent.rawBase, parent, c, null, parent.depth + 1);
    }

    public SelectorPlan basePlan() {
        return basePlan;
    }

    /** Non-null if constructed over a live runtime object (e.g. pre-compiled selector or MC {@code EntitySelector}). */
    public Object rawBase() {
        return rawBase;
    }

    public int clauseCount() {
        return depth;
    }

    public boolean hasClauses() {
        return depth > 0;
    }

    /** Returns all dynamic clauses in original append order. */
    public List<Clause> clauses() {
        if (depth == 0) {
            return List.of();
        }
        Clause[] arr = new Clause[depth];
        int i = depth - 1;
        for (DynamicSelectorSpec cur = this; cur != null && cur.clause != null && i >= 0; cur = cur.prev) {
            arr[i--] = cur.clause;
        }
        List<Clause> list = new ArrayList<>(depth);
        Collections.addAll(list, arr);
        return list;
    }

    /**
     * Materializes this dynamic selector into a pure {@link SelectorPlan} suitable for headless
     * {@code MockWorld} evaluation or fallback inspection. Returns {@code null} if a clause is
     * invalid (e.g., {@code limit <= 0} or negative distance bounds).
     */
    public SelectorPlan toSelectorPlanOrNull() {
        SelectorPlan base = this.basePlan;
        if (base == null) {
            if (rawBase instanceof String s) {
                try {
                    base = SelectorPlan.parse(s);
                } catch (RuntimeException ignored) {
                    return null;
                }
            } else {
                return null;
            }
        }
        if (depth == 0) {
            return base;
        }

        SelectorPlan.SelectorBase selBase = base.base();
        String entityType = base.entityType();
        boolean entityTypeNegated = base.entityTypeNegated();
        boolean seenType = entityType != null;
        Set<String> reqTags = new LinkedHashSet<>(base.requiredTags());
        Set<String> excTags = new LinkedHashSet<>(base.excludedTags());
        Double minDist = base.minDistance();
        Double maxDist = base.maxDistance();
        Integer limit = base.limit();
        SelectorPlan.SelectorSort sort = base.sort();
        Map<String, ScoreRange> scores = new LinkedHashMap<>(base.scoreFilters());
        String named = base.namedTarget();
        boolean seenName = named != null && selBase != SelectorPlan.SelectorBase.NAMED_ENTITY;
        int extraFlags = base.extraFilterFlags();

        StringBuilder rawSuffix = new StringBuilder();
        for (Clause c : clauses()) {
            switch (c.kind()) {
                case CLAUSE_TAG -> {
                    if (c.value() == null) return null;
                    String tag = String.valueOf(c.value());
                    if (tag.isEmpty()) {
                        extraFlags |= SelectorPlan.FILTER_ANY_TAG;
                    } else if (c.negated()) {
                        excTags.add(tag);
                    } else {
                        reqTags.add(tag);
                    }
                    appendRawOpt(rawSuffix, "tag", (c.negated() ? "!" : "") + tag);
                }
                case CLAUSE_DISTANCE_RANGE -> {
                    if (!(c.value() instanceof DoubleRange dr)) return null;
                    if ((dr.min() != null && (dr.min() < 0.0 || !Double.isFinite(dr.min())))
                            || (dr.max() != null && (dr.max() < 0.0 || !Double.isFinite(dr.max())))) {
                        return null;
                    }
                    if (dr.min() != null && dr.max() != null && dr.min() > dr.max()) {
                        return null;
                    }
                    minDist = dr.min();
                    maxDist = dr.max();
                    appendRawOpt(rawSuffix, "distance", formatDoubleRange(dr));
                }
                case CLAUSE_TYPE -> {
                    if (c.value() == null) return null;
                    String rawType = (c.value() instanceof ResourceId rid) ? rid.toString() : String.valueOf(c.value());
                    if (rawType.isEmpty()) return null;
                    String norm = SelectorPlan.normalizeEntityType(rawType);
                    if (!seenType) {
                        seenType = true;
                        entityType = norm;
                        entityTypeNegated = c.negated();
                    } else {
                        extraFlags |= SelectorPlan.FILTER_OPAQUE;
                        if (!c.negated() && entityTypeNegated) {
                            entityType = norm;
                            entityTypeNegated = false;
                        }
                    }
                    appendRawOpt(rawSuffix, "type", (c.negated() ? "!" : "") + rawType);
                }
                case CLAUSE_NAME -> {
                    if (c.value() == null) return null;
                    String nameStr = String.valueOf(c.value());
                    if (!seenName && !c.negated()) {
                        seenName = true;
                        named = nameStr;
                    } else {
                        extraFlags |= SelectorPlan.FILTER_OPAQUE;
                    }
                    appendRawOpt(rawSuffix, "name", (c.negated() ? "!" : "") + quoteIfNeeded(nameStr));
                }
                case CLAUSE_LIMIT -> {
                    if (!(c.value() instanceof Number num)) return null;
                    int lim = num.intValue();
                    if (lim < 1) return null;
                    limit = lim;
                    appendRawOpt(rawSuffix, "limit", Integer.toString(lim));
                }
                case CLAUSE_NBT -> {
                    if (c.value() == null) return null;
                    extraFlags |= SelectorPlan.FILTER_NBT;
                    String snbt = (c.value() instanceof NbtValue nv) ? nv.toSnbt() : String.valueOf(c.value());
                    appendRawOpt(rawSuffix, "nbt", (c.negated() ? "!" : "") + snbt);
                }
                case CLAUSE_SCORE_RANGE -> {
                    if (c.value() instanceof ScoreClause sc) {
                        scores.put(sc.objective(), sc.range());
                        appendRawOpt(rawSuffix, "scores", "{" + sc.objective() + "=" + sc.range() + "}");
                    } else {
                        return null;
                    }
                }
                case CLAUSE_RAW_TEXT -> {
                    if (c.value() == null) return null;
                    String rawClause = String.valueOf(c.value());
                    if (rawClause.startsWith("@") || selBase == SelectorPlan.SelectorBase.NAMED_ENTITY) {
                        try {
                            return SelectorPlan.parse(rawClause);
                        } catch (RuntimeException ignored) {
                            return null;
                        }
                    }
                    extraFlags |= SelectorPlan.FILTER_OPAQUE;
                    if (!rawSuffix.isEmpty()) rawSuffix.append(',');
                    rawSuffix.append(rawClause);
                }
                default -> {
                    return null;
                }
            }
        }

        String rawMerged = mergeRawSelector(base.rawSelector(), rawSuffix.toString());
        return new SelectorPlan(
                selBase, entityType, entityTypeNegated,
                reqTags, excTags, minDist, maxDist,
                limit, sort, scores, named, rawMerged, extraFlags
        );
    }

    private static void appendRawOpt(StringBuilder sb, String key, String val) {
        if (!sb.isEmpty()) sb.append(',');
        sb.append(key).append('=').append(val);
    }

    private static String formatDoubleRange(DoubleRange dr) {
        if (dr.min() != null && dr.max() != null && dr.min().equals(dr.max())) {
            return Double.toString(dr.min());
        }
        String lo = dr.min() != null ? Double.toString(dr.min()) : "";
        String hi = dr.max() != null ? Double.toString(dr.max()) : "";
        return lo + ".." + hi;
    }

    private static String quoteIfNeeded(String s) {
        if (s.isEmpty()) return "\"\"";
        boolean clean = true;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || c == '_' || c == '-' || c == '.' || c == '+')) {
                clean = false;
                break;
            }
        }
        if (clean) return s;
        StringBuilder sb = new StringBuilder(s.length() + 2).append('"');
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\\' || c == '"') sb.append('\\');
            sb.append(c);
        }
        return sb.append('"').toString();
    }

    private static String mergeRawSelector(String baseRaw, String suffixOpts) {
        if (suffixOpts.isEmpty()) return baseRaw;
        if (baseRaw.endsWith("]")) {
            int open = baseRaw.indexOf('[');
            String inner = baseRaw.substring(open + 1, baseRaw.length() - 1).trim();
            if (inner.isEmpty()) {
                return baseRaw.substring(0, open + 1) + suffixOpts + "]";
            }
            return baseRaw.substring(0, baseRaw.length() - 1) + "," + suffixOpts + "]";
        }
        return baseRaw + "[" + suffixOpts + "]";
    }

    @Override
    public String toString() {
        return "DynamicSelectorSpec[base=" + (basePlan != null ? basePlan.rawSelector() : rawBase)
                + ", clauses=" + clauses() + "]";
    }
}
