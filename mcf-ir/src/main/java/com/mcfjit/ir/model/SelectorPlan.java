package com.mcfjit.ir.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Structured representation of a Minecraft entity selector (e.g. {@code @e[type=item_display,tag=bone]}).
 * Enables compile-time alias analysis, indexed bucket lookup, and snapshot elimination.
 */
public record SelectorPlan(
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

    public SelectorPlan {
        Objects.requireNonNull(base, "base");
        requiredTags = Set.copyOf(requiredTags == null ? Set.of() : requiredTags);
        excludedTags = Set.copyOf(excludedTags == null ? Set.of() : excludedTags);
        sort = sort == null ? SelectorSort.ARBITRARY : sort;
        scoreFilters = Map.copyOf(scoreFilters == null ? Map.of() : scoreFilters);
        Objects.requireNonNull(rawSelector, "rawSelector");
    }

    public static final SelectorPlan SELF = new SelectorPlan(
            SelectorBase.SELF, null, false, Set.of(), Set.of(), null, null, 1, SelectorSort.ARBITRARY, Map.of(), null, "@s");

    public boolean isSelfOnly() {
        return base == SelectorBase.SELF
                && entityType == null
                && requiredTags.isEmpty()
                && excludedTags.isEmpty()
                && minDistance == null && maxDistance == null
                && scoreFilters.isEmpty();
    }

    public boolean isSingleEntity() {
        return base == SelectorBase.SELF
                || base == SelectorBase.NEAREST_PLAYER
                || base == SelectorBase.NEAREST_ENTITY
                || base == SelectorBase.RANDOM_PLAYER
                || base == SelectorBase.NAMED_ENTITY
                || (limit != null && limit == 1);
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
                && namedTarget == null;
    }

    /**
     * Returns a copy of this selector with the specified objective removed from {@code scoreFilters}.
     */
    public SelectorPlan withoutScoreFilter(String objective) {
        Map<String, ScoreRange> next = new LinkedHashMap<>(scoreFilters);
        next.remove(objective);
        return new SelectorPlan(base, entityType, entityTypeNegated, requiredTags, excludedTags,
                minDistance, maxDistance, limit, sort, next, namedTarget, rawSelector);
    }

    public boolean usesPosition() {
        return minDistance != null || maxDistance != null
                || sort == SelectorSort.NEAREST || sort == SelectorSort.FURTHEST
                || base == SelectorBase.NEAREST_PLAYER || base == SelectorBase.NEAREST_ENTITY;
    }

    public boolean readsTags() {
        return !requiredTags.isEmpty() || !excludedTags.isEmpty();
    }

    public boolean readsScores() {
        return !scoreFilters.isEmpty();
    }

    /**
     * Canonical 64-bit bloom/type bitmask for fast entity-type alias queries.
     * {@code -1L} represents any/wildcard entity type.
     */
    public long entityTypeMask() {
        if (entityType != null && !entityTypeNegated) {
            return typeBit(entityType);
        }
        if (base == SelectorBase.ALL_PLAYERS || base == SelectorBase.NEAREST_PLAYER || base == SelectorBase.RANDOM_PLAYER) {
            return typeBit("minecraft:player");
        }
        return -1L;
    }

    public static long typeBit(String entityType) {
        String normalized = normalizeEntityType(entityType);
        return 1L << (Math.floorMod(normalized.hashCode(), 63));
    }

    public static String normalizeEntityType(String raw) {
        if (raw == null) return null;
        return raw.indexOf(':') >= 0 ? raw : "minecraft:" + raw;
    }

    public static SelectorPlan parse(String raw) {
        Objects.requireNonNull(raw, "raw");
        String s = raw.trim();
        if (s.equals("@s")) return SELF;
        if (!s.startsWith("@")) {
            return new SelectorPlan(SelectorBase.NAMED_ENTITY, null, false, Set.of(), Set.of(),
                    null, null, 1, SelectorSort.ARBITRARY, Map.of(), s, s);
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
                    null, null, defaultLimit, defaultSort, Map.of(), null, s);
        }
        if (s.charAt(2) != '[' || s.charAt(s.length() - 1) != ']') {
            throw new IllegalArgumentException("Malformed selector arguments: " + s);
        }
        String argsBody = s.substring(3, s.length() - 1).trim();
        String entityType = null;
        boolean entityTypeNegated = false;
        Set<String> reqTags = new LinkedHashSet<>();
        Set<String> excTags = new LinkedHashSet<>();
        Double minDist = null;
        Double maxDist = null;
        Integer limit = defaultLimit;
        SelectorSort sort = defaultSort;
        Map<String, ScoreRange> scores = new LinkedHashMap<>();
        String named = null;

        if (!argsBody.isEmpty()) {
            for (String entry : splitTopLevelCommas(argsBody)) {
                int eq = entry.indexOf('=');
                if (eq < 0) continue;
                String k = entry.substring(0, eq).trim();
                String v = entry.substring(eq + 1).trim();
                switch (k) {
                    case "type" -> {
                        if (v.startsWith("!")) {
                            entityTypeNegated = true;
                            entityType = normalizeEntityType(v.substring(1));
                        } else {
                            entityTypeNegated = false;
                            entityType = normalizeEntityType(v);
                        }
                    }
                    case "tag" -> {
                        if (v.startsWith("!")) excTags.add(v.substring(1));
                        else if (!v.isEmpty()) reqTags.add(v);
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
                    case "name" -> named = v;
                    default -> {
                        // Ignore additional selector predicates in v1 plan while preserving rawSelector
                    }
                }
            }
        }
        return new SelectorPlan(base, entityType, entityTypeNegated, reqTags, excTags,
                minDist, maxDist, limit, sort, scores, named, s);
    }

    private static java.util.List<String> splitTopLevelCommas(String s) {
        java.util.List<String> parts = new java.util.ArrayList<>();
        int depth = 0;
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '{' || c == '[') depth++;
            else if (c == '}' || c == ']') depth--;
            else if (c == ',' && depth == 0) {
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
