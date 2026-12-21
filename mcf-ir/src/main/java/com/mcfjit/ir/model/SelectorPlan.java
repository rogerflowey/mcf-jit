package com.mcfjit.ir.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Structured representation of a Minecraft entity selector (e.g. {@code @e[type=item_display,tag=bone]}).
 * Enables compile-time alias analysis, indexed bucket lookup, snapshot elimination,
 * and lock-free epoch-validated runtime selector caching.
 */
public final class SelectorPlan {
    /** Selector filter bitflags for predicates beyond type/tag/distance/limit/sort/scores/name. */
    public static final int FILTER_POS_VOLUME   = 1 << 0; // x, y, z, dx, dy, dz
    public static final int FILTER_ROTATION     = 1 << 1; // x_rotation, y_rotation
    public static final int FILTER_GAMEMODE     = 1 << 2; // gamemode
    public static final int FILTER_TEAM         = 1 << 3; // team
    public static final int FILTER_LEVEL        = 1 << 4; // level
    public static final int FILTER_NBT          = 1 << 5; // nbt
    public static final int FILTER_PREDICATE    = 1 << 6; // predicate
    public static final int FILTER_ADVANCEMENTS = 1 << 7; // advancements
    public static final int FILTER_ANY_TAG      = 1 << 8; // tag= or tag=!
    public static final int FILTER_OPAQUE       = 1 << 9; // any unrecognized/duplicate filter

    public enum SelectorBase {
        SELF,
        ALL_ENTITIES,
        ALL_PLAYERS,
        NEAREST_PLAYER,
        NEAREST_ENTITY,
        RANDOM_PLAYER,
        NAMED_ENTITY
    }

    public enum SelectorSort {
        ARBITRARY,
        NEAREST,
        FURTHEST,
        RANDOM
    }

    public enum Cardinality {
        ZERO_OR_ONE,
        MANY
    }

    private final SelectorBase base;
    private final String entityType;
    private final boolean entityTypeNegated;
    private final Set<String> requiredTags;
    private final Set<String> excludedTags;
    private final Double minDistance;
    private final Double maxDistance;
    private final Integer limit;
    private final SelectorSort sort;
    private final Map<String, ScoreRange> scoreFilters;
    private final String namedTarget;
    private final String rawSelector;
    private final int extraFilterFlags;
    private final int cachedHashCode;

    public SelectorPlan(
            SelectorBase base,
            String entityType,
            boolean entityTypeNegated,
            Set<String> requiredTags,
            Set<String> excludedTags,
            Double minDistance,
            Double maxDistance,
            Integer limit,
            SelectorSort sort,
            Map<String, ScoreRange> scoreFilters,
            String namedTarget,
            String rawSelector,
            int extraFilterFlags
    ) {
        this.base = Objects.requireNonNull(base, "base");
        this.entityType = entityType;
        this.entityTypeNegated = entityTypeNegated;
        this.requiredTags = Set.copyOf(requiredTags == null ? Set.of() : requiredTags);
        this.excludedTags = Set.copyOf(excludedTags == null ? Set.of() : excludedTags);
        this.minDistance = minDistance;
        this.maxDistance = maxDistance;
        this.limit = limit;
        this.sort = sort == null ? SelectorSort.ARBITRARY : sort;
        this.scoreFilters = Map.copyOf(scoreFilters == null ? Map.of() : scoreFilters);
        this.namedTarget = namedTarget;
        this.rawSelector = Objects.requireNonNull(rawSelector, "rawSelector");
        this.extraFilterFlags = extraFilterFlags;
        this.cachedHashCode = Objects.hash(this.base, this.entityType, this.entityTypeNegated,
                this.requiredTags, this.excludedTags, this.minDistance, this.maxDistance,
                this.limit, this.sort, this.scoreFilters, this.namedTarget, this.rawSelector, this.extraFilterFlags);
    }

    public SelectorPlan(
            SelectorBase base,
            String entityType,
            boolean entityTypeNegated,
            Set<String> requiredTags,
            Set<String> excludedTags,
            Double minDistance,
            Double maxDistance,
            Integer limit,
            SelectorSort sort,
            Map<String, ScoreRange> scoreFilters,
            String namedTarget,
            String rawSelector
    ) {
        this(base, entityType, entityTypeNegated, requiredTags, excludedTags,
                minDistance, maxDistance, limit, sort, scoreFilters, namedTarget, rawSelector, 0);
    }

    public SelectorBase base() { return base; }
    public String entityType() { return entityType; }
    public boolean entityTypeNegated() { return entityTypeNegated; }
    public Set<String> requiredTags() { return requiredTags; }
    public Set<String> excludedTags() { return excludedTags; }
    public Double minDistance() { return minDistance; }
    public Double maxDistance() { return maxDistance; }
    public Integer limit() { return limit; }
    public SelectorSort sort() { return sort; }
    public Map<String, ScoreRange> scoreFilters() { return scoreFilters; }
    public String namedTarget() { return namedTarget; }
    public String rawSelector() { return rawSelector; }
    public int extraFilterFlags() { return extraFilterFlags; }

    @Override
    public boolean equals(Object o) {
        if (this == o) return true;
        if (!(o instanceof SelectorPlan that)) return false;
        return entityTypeNegated == that.entityTypeNegated
                && extraFilterFlags == that.extraFilterFlags
                && base == that.base
                && Objects.equals(entityType, that.entityType)
                && requiredTags.equals(that.requiredTags)
                && excludedTags.equals(that.excludedTags)
                && Objects.equals(minDistance, that.minDistance)
                && Objects.equals(maxDistance, that.maxDistance)
                && Objects.equals(limit, that.limit)
                && sort == that.sort
                && scoreFilters.equals(that.scoreFilters)
                && Objects.equals(namedTarget, that.namedTarget)
                && rawSelector.equals(that.rawSelector);
    }

    @Override
    public int hashCode() {
        return cachedHashCode;
    }

    @Override
    public String toString() {
        return "SelectorPlan[base=" + base
                + ", entityType=" + entityType
                + ", entityTypeNegated=" + entityTypeNegated
                + ", requiredTags=" + requiredTags
                + ", excludedTags=" + excludedTags
                + ", minDistance=" + minDistance
                + ", maxDistance=" + maxDistance
                + ", limit=" + limit
                + ", sort=" + sort
                + ", scoreFilters=" + scoreFilters
                + ", namedTarget=" + namedTarget
                + ", rawSelector=" + rawSelector
                + ", extraFilterFlags=" + extraFilterFlags + "]";
    }

    public static final SelectorPlan SELF = new SelectorPlan(
            SelectorBase.SELF, null, false, Set.of(), Set.of(), null, null, 1, SelectorSort.ARBITRARY, Map.of(), null, "@s", 0);

    public boolean isSelfOnly() {
        return base == SelectorBase.SELF
                && entityType == null
                && requiredTags.isEmpty()
                && excludedTags.isEmpty()
                && minDistance == null && maxDistance == null
                && scoreFilters.isEmpty()
                && namedTarget == null
                && extraFilterFlags == 0;
    }

    public boolean isSingleEntity() {
        return base == SelectorBase.SELF
                || base == SelectorBase.NAMED_ENTITY
                || (limit != null && limit == 1);
    }

    public boolean isRandom() {
        return base == SelectorBase.RANDOM_PLAYER || sort == SelectorSort.RANDOM;
    }

    public boolean hasExtraFilters() {
        return extraFilterFlags != 0;
    }

    public boolean hasNbtFilter() {
        return (extraFilterFlags & FILTER_NBT) != 0;
    }

    public boolean hasPredicateFilter() {
        return (extraFilterFlags & FILTER_PREDICATE) != 0;
    }

    public boolean hasOpaqueFilter() {
        return (extraFilterFlags & (FILTER_OPAQUE | FILTER_ADVANCEMENTS)) != 0;
    }

    public boolean readsAllTags() {
        return (extraFilterFlags & (FILTER_NBT | FILTER_PREDICATE | FILTER_ANY_TAG | FILTER_OPAQUE)) != 0;
    }

    public Cardinality cardinality() {
        return isSingleEntity() ? Cardinality.ZERO_OR_ONE : Cardinality.MANY;
    }

    /**
     * Returns {@code true} if this selector is {@code @s[scores={...}]} with NO other filter predicates.
     */
    public boolean isSelfWithScoreFiltersOnly() {
        return base == SelectorBase.SELF
                && !scoreFilters.isEmpty()
                && entityType == null
                && requiredTags.isEmpty()
                && excludedTags.isEmpty()
                && minDistance == null && maxDistance == null
                && namedTarget == null
                && extraFilterFlags == 0;
    }

    /**
     * Returns a copy of this selector with the specified objective removed from {@code scoreFilters}.
     */
    public SelectorPlan withoutScoreFilter(String objective) {
        Map<String, ScoreRange> next = new LinkedHashMap<>(scoreFilters);
        next.remove(objective);
        return new SelectorPlan(base, entityType, entityTypeNegated, requiredTags, excludedTags,
                minDistance, maxDistance, limit, sort, next, namedTarget, rawSelector, extraFilterFlags);
    }

    public boolean usesPosition() {
        return minDistance != null || maxDistance != null
                || sort == SelectorSort.NEAREST || sort == SelectorSort.FURTHEST
                || base == SelectorBase.NEAREST_PLAYER || base == SelectorBase.NEAREST_ENTITY
                || (extraFilterFlags & (FILTER_POS_VOLUME | FILTER_PREDICATE | FILTER_OPAQUE)) != 0;
    }

    public boolean readsTags() {
        return !requiredTags.isEmpty() || !excludedTags.isEmpty() || readsAllTags();
    }

    public boolean readsScores() {
        return !scoreFilters.isEmpty();
    }

    /**
     * Canonical 64-bit bloom/type bitmask for fast entity-type alias queries.
     * {@code -1L} represents any/wildcard entity type (including unresolved {@code #entity_type_tag}s).
     */
    public long entityTypeMask() {
        if (entityType != null) {
            if (!entityTypeNegated) {
                if (entityType.startsWith("#")) {
                    return -1L;
                }
                return typeBit(entityType);
            }
            // In Vanilla, ANY `type=` filter (including negated `type=!player` / `type=!zombie`) on `@r`
            // unlocks non-player entity selection instead of restricting `@r` to players!
            if (base == SelectorBase.RANDOM_PLAYER) {
                return -1L;
            }
        }
        if (base == SelectorBase.ALL_PLAYERS || base == SelectorBase.NEAREST_PLAYER || base == SelectorBase.RANDOM_PLAYER) {
            return typeBit("minecraft:player");
        }
        return -1L;
    }

    public static long typeBit(String entityType) {
        String normalized = normalizeEntityType(entityType);
        if (normalized == null || normalized.startsWith("#")) {
            return -1L;
        }
        return 1L << (Math.floorMod(normalized.hashCode(), 63));
    }

    public static String normalizeEntityType(String raw) {
        if (raw == null) return null;
        if (raw.startsWith("#")) {
            String rest = raw.substring(1);
            return "#" + (rest.indexOf(':') >= 0 ? rest : "minecraft:" + rest);
        }
        return raw.indexOf(':') >= 0 ? raw : "minecraft:" + raw;
    }

    public static SelectorPlan parse(String raw) {
        Objects.requireNonNull(raw, "raw");
        String s = raw.trim();
        if (s.equals("@s")) return SELF;
        if (!s.startsWith("@")) {
            return new SelectorPlan(SelectorBase.NAMED_ENTITY, null, false, Set.of(), Set.of(),
                    null, null, 1, SelectorSort.ARBITRARY, Map.of(), s, s, 0);
        }
        if (s.length() < 2) {
            throw new IllegalArgumentException("Invalid selector: " + s);
        }
        char baseChar = s.charAt(1);
        SelectorBase base = switch (baseChar) {
            case 's' -> SelectorBase.SELF;
            case 'e' -> SelectorBase.ALL_ENTITIES;
            case 'a' -> SelectorBase.ALL_PLAYERS;
            case 'p' -> SelectorBase.NEAREST_PLAYER;
            case 'n' -> SelectorBase.NEAREST_ENTITY;
            case 'r' -> SelectorBase.RANDOM_PLAYER;
            default -> throw new IllegalArgumentException("Unknown selector base @" + baseChar + " in " + s);
        };
        SelectorSort defaultSort = switch (base) {
            case NEAREST_PLAYER, NEAREST_ENTITY -> SelectorSort.NEAREST;
            case RANDOM_PLAYER -> SelectorSort.RANDOM;
            default -> SelectorSort.ARBITRARY;
        };
        Integer defaultLimit = switch (base) {
            case SELF, NEAREST_PLAYER, NEAREST_ENTITY, RANDOM_PLAYER -> 1;
            default -> null;
        };
        if (s.length() == 2) {
            return new SelectorPlan(base, null, false, Set.of(), Set.of(),
                    null, null, defaultLimit, defaultSort, Map.of(), null, s, 0);
        }
        if (s.charAt(2) != '[' || s.charAt(s.length() - 1) != ']') {
            throw new IllegalArgumentException("Malformed selector arguments: " + s);
        }
        String argsBody = s.substring(3, s.length() - 1).trim();
        String entityType = null;
        boolean entityTypeNegated = false;
        boolean seenType = false;
        Set<String> reqTags = new LinkedHashSet<>();
        Set<String> excTags = new LinkedHashSet<>();
        Double minDist = null;
        Double maxDist = null;
        Integer limit = defaultLimit;
        SelectorSort sort = defaultSort;
        Map<String, ScoreRange> scores = new LinkedHashMap<>();
        String named = null;
        boolean seenName = false;
        int extraFlags = 0;

        if (!argsBody.isEmpty()) {
            for (String entry : splitTopLevelCommas(argsBody)) {
                int eq = entry.indexOf('=');
                if (eq < 0) continue;
                String k = entry.substring(0, eq).trim();
                String v = entry.substring(eq + 1).trim();
                switch (k) {
                    case "type" -> {
                        boolean neg = v.startsWith("!");
                        String norm = normalizeEntityType(neg ? v.substring(1) : v);
                        if (!seenType) {
                            seenType = true;
                            entityTypeNegated = neg;
                            entityType = norm;
                        } else {
                            // Repeated `type=` filters (e.g. `@e[type=!player,type=!armor_stand]`,
                            // `@e[type=zombie,type=!skeleton]`): mark opaque so single-type fast paths
                            // never drop additional exclusions; preserve positive type if unique!
                            extraFlags |= FILTER_OPAQUE;
                            if (!neg && entityTypeNegated) {
                                entityTypeNegated = false;
                                entityType = norm;
                            }
                        }
                    }
                    case "tag" -> {
                        if (v.isEmpty() || v.equals("!")) {
                            extraFlags |= FILTER_ANY_TAG;
                        } else if (v.startsWith("!")) {
                            excTags.add(v.substring(1));
                        } else {
                            reqTags.add(v);
                        }
                    }
                    case "distance" -> {
                        int dots = v.indexOf("..");
                        if (dots < 0) {
                            double d = Double.parseDouble(v);
                            minDist = d;
                            maxDist = d;
                        } else {
                            String lo = v.substring(0, dots).trim();
                            String hi = v.substring(dots + 2).trim();
                            if (!lo.isEmpty()) minDist = Double.parseDouble(lo);
                            if (!hi.isEmpty()) maxDist = Double.parseDouble(hi);
                        }
                    }
                    case "limit" -> limit = Integer.parseInt(v);
                    case "sort" -> sort = switch (v) {
                        case "nearest" -> SelectorSort.NEAREST;
                        case "furthest" -> SelectorSort.FURTHEST;
                        case "random" -> SelectorSort.RANDOM;
                        default -> SelectorSort.ARBITRARY;
                    };
                    case "scores" -> {
                        if (v.startsWith("{") && v.endsWith("}")) {
                            String inner = v.substring(1, v.length() - 1).trim();
                            if (!inner.isEmpty()) {
                                for (String se : splitTopLevelCommas(inner)) {
                                    int seq = se.indexOf('=');
                                    if (seq > 0) {
                                        scores.put(se.substring(0, seq).trim(), ScoreRange.parse(se.substring(seq + 1).trim()));
                                    }
                                }
                            }
                        }
                    }
                    case "name" -> {
                        if (!seenName) {
                            seenName = true;
                            named = v;
                        } else {
                            extraFlags |= FILTER_OPAQUE;
                        }
                    }
                    case "x", "y", "z", "dx", "dy", "dz" -> extraFlags |= FILTER_POS_VOLUME;
                    case "x_rotation", "y_rotation" -> extraFlags |= FILTER_ROTATION;
                    case "gamemode" -> extraFlags |= FILTER_GAMEMODE;
                    case "team" -> extraFlags |= FILTER_TEAM;
                    case "level" -> extraFlags |= FILTER_LEVEL;
                    case "nbt" -> extraFlags |= FILTER_NBT;
                    case "predicate" -> extraFlags |= FILTER_PREDICATE;
                    case "advancements" -> extraFlags |= FILTER_ADVANCEMENTS;
                    default -> extraFlags |= FILTER_OPAQUE;
                }
            }
        }
        return new SelectorPlan(base, entityType, entityTypeNegated, reqTags, excTags,
                minDist, maxDist, limit, sort, scores, named, s, extraFlags);
    }

    private static java.util.List<String> splitTopLevelCommas(String s) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        int depth = 0;
        int start = 0;
        char quote = 0;
        boolean escaped = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (quote != 0) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == quote) {
                    quote = 0;
                }
                continue;
            }
            if (c == '"' || c == '\'') {
                quote = c;
            } else if (c == '{' || c == '[') {
                depth++;
            } else if (c == '}' || c == ']') {
                if (depth > 0) depth--;
            } else if (c == ',' && depth == 0) {
                parts.add(s.substring(start, i).trim());
                start = i + 1;
            }
        }
        if (start <= s.length()) {
            String tail = s.substring(start).trim();
            if (!tail.isEmpty()) parts.add(tail);
        }
        return parts;
    }
}
