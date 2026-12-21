package com.mcfjit.fabric12111;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.ir.model.DoubleRange;
import com.mcfjit.ir.model.DynamicSelectorSpec;
import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.EntityRelation;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import net.minecraft.advancements.criterion.MinMaxBounds;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.UUIDUtil;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.nbt.*;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.*;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;

import java.util.*;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * {@link com.mcfjit.jit.abi.BridgeDomain#SELECTOR} static runtime bridge (ADR-4 &amp; ADR-7):
 * fast-path indexed entity selection, relation traversal, and zero-allocation existence/count checks.
 * <p>
 * Keeps {@link SelectorPlan} IR AST objects completely pure (zero writes to deprecated
 * {@code SelectorPlan.runtimeCache}); compiled selectors live strictly inside server-scoped
 * {@link ServerRuntimeCaches#selectors} bounded LRU cache.
 */
public final class SelectorRuntimeOps {

    private static final EntityType<?>[] EMPTY_ENTITY_TYPES = new EntityType<?>[0];
    private static final String[] EMPTY_STRINGS = new String[0];
    private static final ScoreRange[] EMPTY_SCORE_RANGES = new ScoreRange[0];
    private static final Objective[] NO_OBJECTIVES = new Objective[0];
    private static final FastNbtFilter[] EMPTY_NBT_FILTERS = new FastNbtFilter[0];
    private static final PredicateRuntimeBridge.SelectorPredicateFilter[] EMPTY_PRED_FILTERS =
            new PredicateRuntimeBridge.SelectorPredicateFilter[0];
    @SuppressWarnings("unchecked")
    private static final TagKey<EntityType<?>>[] EMPTY_TYPE_TAGS = new TagKey[0];

    /**
     * Exact binary floating-point epsilon (1/16 block) added to {@code distance=..R} spatial AABB
     * synthesis so strict {@link AABB#intersects} includes zero-width {@code Marker}s and entities
     * standing on the exact boundary {@code dist == R} (including {@code distance=..0}).
     */
    private static final double DIST_AABB_EPS = 0.0625;

    private static final EntityTypeTest<Entity, Entity> ANY_ENTITY_TYPE = new EntityTypeTest<>() {
        @Override
        public Entity tryCast(Entity entity) {
            return entity;
        }

        @Override
        public Class<? extends Entity> getBaseClass() {
            return Entity.class;
        }
    };

    private record FastNbtFilter(boolean negated, Predicate<Entity> predicate) {}

    /** Link-time bound {@link com.mcfjit.ir.model.ScoreHolder.Selected} stored directly in hidden-class {@code classData}. */
    record LinkedSelectedScoreHolder(CompiledSelector compiled) {}

    /** Link-time bound {@link EntityRef.SingleSelector} stored directly in hidden-class {@code classData}. */
    record LinkedSingleSelectorRef(CompiledSelector compiled) {}

    static final class CompiledSelector {
        final SelectorPlan plan;
        final boolean fastPath;
        final boolean worldLimited;
        final EntityType<?> positiveType;
        final List<EntityType<?>> excludedTypes;
        final List<TagKey<EntityType<?>>> positiveTypeTags;
        final List<TagKey<EntityType<?>>> excludedTypeTags;
        final boolean requireNoTags;
        final boolean requireAnyTag;
        final boolean hasPositiveName;
        final String positiveName;
        final List<String> excludedNames;
        final boolean hasGamemodeFilter;
        final int gamemodeAllowedMask;
        final boolean hasPositiveTeam;
        final String positiveTeam;
        final boolean requireAnyTeam;
        final List<String> excludedTeams;
        final boolean hasRotX;
        final float rotXMin;
        final float rotXMax;
        final boolean hasRotY;
        final float rotYMin;
        final float rotYMax;
        final boolean hasSelX;
        final double selX;
        final boolean hasSelY;
        final double selY;
        final boolean hasSelZ;
        final double selZ;
        final boolean hasDeltaBox;
        final double boxMinX, boxMinY, boxMinZ;
        final double boxMaxX, boxMaxY, boxMaxZ;
        final List<FastNbtFilter> nbtFilters;
        final List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters;
        final EntitySelector vanillaSelector;
        // Pre-flattened primitive & array fields for zero-allocation hot matching
        final EntityType<?>[] excludedTypesArr;
        final TagKey<EntityType<?>>[] positiveTypeTagsArr;
        final TagKey<EntityType<?>>[] excludedTypeTagsArr;
        final String[] requiredTagsArr;
        final String[] excludedTagsArr;
        final boolean hasTagFilters;
        final String[] excludedNamesArr;
        final String[] excludedTeamsArr;
        final String[] scoreFilterObjs;
        final ScoreRange[] scoreFilterRanges;
        final FastNbtFilter[] nbtFiltersArr;
        final PredicateRuntimeBridge.SelectorPredicateFilter[] predicateFiltersArr;
        final boolean hasMinDist;
        final double minDistSq;
        final boolean hasMaxDist;
        final double maxDist;
        final double maxDistSq;
        final boolean impossibleDistance;
        final boolean hasSpatialBounds;
        final int effectiveLimit;
        final boolean canMatchDragonPart;
        final Predicate<EntityType<?>> typeExcludedPredicate = this::isTypeExcluded;
        private volatile EntityType<?>[] primaryTypeTagMembers;

        @SuppressWarnings("unchecked")
        CompiledSelector(SelectorPlan plan, boolean fastPath, boolean worldLimited,
                         EntityType<?> positiveType, List<EntityType<?>> excludedTypes,
                         List<TagKey<EntityType<?>>> positiveTypeTags,
                         List<TagKey<EntityType<?>>> excludedTypeTags,
                         boolean requireNoTags, boolean requireAnyTag,
                         boolean hasPositiveName, String positiveName, List<String> excludedNames,
                         boolean hasGamemodeFilter, int gamemodeAllowedMask,
                         boolean hasPositiveTeam, String positiveTeam, boolean requireAnyTeam, List<String> excludedTeams,
                         boolean hasRotX, float rotXMin, float rotXMax,
                         boolean hasRotY, float rotYMin, float rotYMax,
                         boolean hasSelX, double selX, boolean hasSelY, double selY, boolean hasSelZ, double selZ,
                         boolean hasDeltaBox, double boxMinX, double boxMinY, double boxMinZ,
                         double boxMaxX, double boxMaxY, double boxMaxZ,
                         List<FastNbtFilter> nbtFilters,
                         List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters,
                         EntitySelector vanillaSelector) {
            this.plan = plan;
            this.fastPath = fastPath;
            this.worldLimited = worldLimited;
            this.positiveType = positiveType;
            this.excludedTypes = excludedTypes;
            this.positiveTypeTags = positiveTypeTags;
            this.excludedTypeTags = excludedTypeTags;
            this.requireNoTags = requireNoTags;
            this.requireAnyTag = requireAnyTag;
            this.hasPositiveName = hasPositiveName;
            this.positiveName = positiveName;
            this.excludedNames = excludedNames;
            this.hasGamemodeFilter = hasGamemodeFilter;
            this.gamemodeAllowedMask = gamemodeAllowedMask;
            this.hasPositiveTeam = hasPositiveTeam;
            this.positiveTeam = positiveTeam;
            this.requireAnyTeam = requireAnyTeam;
            this.excludedTeams = excludedTeams;
            this.hasRotX = hasRotX;
            this.rotXMin = rotXMin;
            this.rotXMax = rotXMax;
            this.hasRotY = hasRotY;
            this.rotYMin = rotYMin;
            this.rotYMax = rotYMax;
            this.hasSelX = hasSelX;
            this.selX = selX;
            this.hasSelY = hasSelY;
            this.selY = selY;
            this.hasSelZ = hasSelZ;
            this.selZ = selZ;
            this.hasDeltaBox = hasDeltaBox;
            this.boxMinX = boxMinX;
            this.boxMinY = boxMinY;
            this.boxMinZ = boxMinZ;
            this.boxMaxX = boxMaxX;
            this.boxMaxY = boxMaxY;
            this.boxMaxZ = boxMaxZ;
            this.nbtFilters = nbtFilters;
            this.predicateFilters = predicateFilters;
            this.vanillaSelector = vanillaSelector;

            this.excludedTypesArr = excludedTypes.isEmpty()
                    ? EMPTY_ENTITY_TYPES
                    : excludedTypes.toArray(EMPTY_ENTITY_TYPES);
            this.positiveTypeTagsArr = positiveTypeTags.isEmpty()
                    ? EMPTY_TYPE_TAGS
                    : positiveTypeTags.toArray(EMPTY_TYPE_TAGS);
            this.excludedTypeTagsArr = excludedTypeTags.isEmpty()
                    ? EMPTY_TYPE_TAGS
                    : excludedTypeTags.toArray(EMPTY_TYPE_TAGS);

            Set<String> reqTags = plan.requiredTags();
            if (reqTags.isEmpty()) {
                this.requiredTagsArr = EMPTY_STRINGS;
            } else {
                List<String> nonEmpty = new ArrayList<>(reqTags.size());
                for (String t : reqTags) {
                    if (!t.isEmpty()) nonEmpty.add(t);
                }
                this.requiredTagsArr = nonEmpty.isEmpty() ? EMPTY_STRINGS : nonEmpty.toArray(EMPTY_STRINGS);
            }
            Set<String> excTags = plan.excludedTags();
            if (excTags.isEmpty()) {
                this.excludedTagsArr = EMPTY_STRINGS;
            } else {
                List<String> nonEmpty = new ArrayList<>(excTags.size());
                for (String t : excTags) {
                    if (!t.isEmpty()) nonEmpty.add(t);
                }
                this.excludedTagsArr = nonEmpty.isEmpty() ? EMPTY_STRINGS : nonEmpty.toArray(EMPTY_STRINGS);
            }
            this.hasTagFilters = requireNoTags || requireAnyTag
                    || this.requiredTagsArr.length > 0 || this.excludedTagsArr.length > 0;

            this.excludedNamesArr = excludedNames.isEmpty()
                    ? EMPTY_STRINGS
                    : excludedNames.toArray(EMPTY_STRINGS);
            this.excludedTeamsArr = excludedTeams.isEmpty()
                    ? EMPTY_STRINGS
                    : excludedTeams.toArray(EMPTY_STRINGS);

            Map<String, ScoreRange> sf = plan.scoreFilters();
            if (sf.isEmpty()) {
                this.scoreFilterObjs = EMPTY_STRINGS;
                this.scoreFilterRanges = EMPTY_SCORE_RANGES;
            } else {
                this.scoreFilterObjs = new String[sf.size()];
                this.scoreFilterRanges = new ScoreRange[sf.size()];
                int i = 0;
                for (var entry : sf.entrySet()) {
                    this.scoreFilterObjs[i] = entry.getKey();
                    this.scoreFilterRanges[i] = entry.getValue();
                    i++;
                }
            }
            this.nbtFiltersArr = nbtFilters.isEmpty()
                    ? EMPTY_NBT_FILTERS
                    : nbtFilters.toArray(EMPTY_NBT_FILTERS);
            this.predicateFiltersArr = predicateFilters.isEmpty()
                    ? EMPTY_PRED_FILTERS
                    : predicateFilters.toArray(EMPTY_PRED_FILTERS);

            Double minD = plan.minDistance();
            Double maxD = plan.maxDistance();
            this.hasMinDist = minD != null;
            this.minDistSq = (minD != null && minD > 0.0) ? (minD * minD) : 0.0;
            this.hasMaxDist = maxD != null;
            this.maxDist = maxD != null ? maxD : 0.0;
            this.maxDistSq = maxD != null ? (maxD < 0.0 ? -1.0 : (maxD * maxD)) : Double.POSITIVE_INFINITY;
            this.impossibleDistance = (this.hasMaxDist && (this.maxDist < 0.0 || Double.isNaN(this.maxDist)))
                    || (this.hasMinDist && Double.isNaN(minD))
                    || (this.hasMinDist && this.hasMaxDist && this.minDistSq > this.maxDistSq);
            this.hasSpatialBounds = !this.impossibleDistance
                    && (hasDeltaBox || (this.hasMaxDist && Double.isFinite(this.maxDist)));
            Integer lim = plan.limit();
            this.effectiveLimit = lim != null ? Math.max(0, lim) : Integer.MAX_VALUE;
            this.canMatchDragonPart = fastPath
                    && this.hasSpatialBounds
                    && !hasGamemodeFilter
                    && (plan.base() == SelectorPlan.SelectorBase.ALL_ENTITIES
                        || plan.base() == SelectorPlan.SelectorBase.NEAREST_ENTITY)
                    && (positiveType == null || positiveType == EntityType.ENDER_DRAGON)
                    && ((this.excludedTypesArr.length == 0 && this.excludedTypeTagsArr.length == 0)
                        || !isTypeExcluded(EntityType.ENDER_DRAGON));
        }

        EntityType<?>[] resolvePrimaryTypeTagMembers() {
            EntityType<?>[] cached = this.primaryTypeTagMembers;
            if (cached != null) return cached;
            if (positiveTypeTagsArr.length == 0) {
                this.primaryTypeTagMembers = EMPTY_ENTITY_TYPES;
                return EMPTY_ENTITY_TYPES;
            }
            ArrayList<EntityType<?>> list = new ArrayList<>(8);
            for (Holder<EntityType<?>> h : BuiltInRegistries.ENTITY_TYPE.getTagOrEmpty(positiveTypeTagsArr[0])) {
                EntityType<?> et = h.value();
                if (!list.contains(et)) {
                    list.add(et);
                }
            }
            EntityType<?>[] arr = list.isEmpty() ? EMPTY_ENTITY_TYPES : list.toArray(EMPTY_ENTITY_TYPES);
            this.primaryTypeTagMembers = arr;
            return arr;
        }

        boolean isTypeExcluded(EntityType<?> et) {
            EntityType<?>[] exTypes = this.excludedTypesArr;
            for (int i = 0; i < exTypes.length; i++) {
                if (et == exTypes[i]) return true;
            }
            TagKey<EntityType<?>>[] exTags = this.excludedTypeTagsArr;
            for (int i = 0; i < exTags.length; i++) {
                if (et.is(exTags[i])) return true;
            }
            return false;
        }
    }

    private SelectorRuntimeOps() {}

    static CompiledSelector compileSelector(SelectorPlan plan) {
        return compileSelector(ServerRuntimeCaches.HEADLESS_FALLBACK, plan);
    }

    static CompiledSelector compileSelector(ServerLevel level, SelectorPlan plan) {
        return compileSelector(ServerRuntimeCaches.forLevel(level), plan);
    }

    static CompiledSelector compileSelector(ServerRuntimeCaches caches, SelectorPlan plan) {
        CompiledSelector cached = caches.selectors.get(plan);
        if (cached != null) return cached;
        return caches.selectors.computeIfAbsent(plan, p -> buildCompiledSelector(caches, p));
    }

    /**
     * Link-time {@link com.mcfjit.ir.model.ConstPool} mapper pre-compiling selector descriptors into
     * immutable {@link CompiledSelector} instances embedded directly in hidden-class {@code classData}.
     */
    static Object linkConstPoolEntry(ServerRuntimeCaches caches, Object entry) {
        if (entry instanceof SelectorPlan plan) {
            return compileSelector(caches, plan);
        }
        if (entry instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            return new LinkedSelectedScoreHolder(compileSelector(caches, sel.selector()));
        }
        if (entry instanceof EntityRef.SingleSelector ss) {
            return new LinkedSingleSelectorRef(compileSelector(caches, ss.selector()));
        }
        return entry;
    }

    static CompiledSelector resolveCompiledSelector(ServerLevel level, Object selectorObj) {
        if (selectorObj instanceof CompiledSelector cs) return cs;
        return compileSelector(level, (SelectorPlan) selectorObj);
    }

    private static int gamemodeBitForName(String name) {
        return switch (name) {
            case "survival" -> 1 << 0;
            case "creative" -> 1 << 1;
            case "adventure" -> 1 << 2;
            case "spectator" -> 1 << 3;
            default -> 0;
        };
    }

    private static int gamemodeBitForType(GameType gt) {
        return switch (gt) {
            case SURVIVAL -> 1 << 0;
            case CREATIVE -> 1 << 1;
            case ADVENTURE -> 1 << 2;
            case SPECTATOR -> 1 << 3;
        };
    }

    private static float[] parseWrappedRotationRange(String v) {
        try {
            int dots = v.indexOf("..");
            float rawMin, rawMax;
            if (dots < 0) {
                float f = Float.parseFloat(v);
                if (!Float.isFinite(f)) return null;
                rawMin = f;
                rawMax = f;
            } else {
                String lo = v.substring(0, dots).trim();
                String hi = v.substring(dots + 2).trim();
                if (lo.isEmpty() && hi.isEmpty()) return null;
                rawMin = lo.isEmpty() ? 0.0f : Float.parseFloat(lo);
                rawMax = hi.isEmpty() ? 359.0f : Float.parseFloat(hi);
                if (!Float.isFinite(rawMin) || !Float.isFinite(rawMax)) return null;
            }
            return new float[]{Mth.wrapDegrees(rawMin), Mth.wrapDegrees(rawMax)};
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static String parseSelectorStringArg(String raw) {
        try {
            StringReader reader = new StringReader(raw);
            String s = reader.readString();
            reader.skipWhitespace();
            return reader.canRead() ? null : s;
        } catch (Exception e) {
            return null;
        }
    }

    private static CompiledSelector buildCompiledSelector(ServerRuntimeCaches caches, SelectorPlan plan) {
        String raw = plan.rawSelector();
        boolean needsVanilla = false;
        boolean requireNoTags = false;
        boolean requireAnyTag = false;
        EntityType<?> positiveType = null;
        boolean hasPositiveType = false;
        List<EntityType<?>> excludedTypes = List.of();
        List<TagKey<EntityType<?>>> positiveTypeTags = List.of();
        List<TagKey<EntityType<?>>> excludedTypeTags = List.of();
        boolean hasPositiveName = false;
        String positiveName = null;
        List<String> excludedNames = List.of();
        boolean hasGamemodeFilter = false;
        boolean hasPositiveGamemode = false;
        boolean hasNegatedGamemode = false;
        int gamemodeAllowedMask = 0xF;
        boolean hasPositiveTeam = false;
        String positiveTeam = null;
        boolean requireAnyTeam = false;
        List<String> excludedTeams = List.of();
        boolean hasRotX = false;
        float rotXMin = 0f, rotXMax = 0f;
        boolean hasRotY = false;
        float rotYMin = 0f, rotYMax = 0f;
        boolean hasSelX = false, hasSelY = false, hasSelZ = false;
        double selX = 0.0, selY = 0.0, selZ = 0.0;
        boolean hasDx = false, hasDy = false, hasDz = false;
        double dx = 0.0, dy = 0.0, dz = 0.0;
        List<FastNbtFilter> nbtFilters = List.of();
        List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters = List.of();

        if (raw.startsWith("@") && raw.length() > 2 && raw.charAt(2) == '[') {
            String inner = raw.substring(3, raw.length() - 1);
            int depth = 0;
            boolean inStr = false;
            char strQuote = 0;
            int start = 0;
            for (int i = 0; i <= inner.length(); i++) {
                char c = i < inner.length() ? inner.charAt(i) : ',';
                if (inStr) {
                    if (c == '\\' && i + 1 < inner.length()) { i++; continue; }
                    if (c == strQuote) inStr = false;
                    continue;
                }
                if (c == '"' || c == '\'') { inStr = true; strQuote = c; continue; }
                if (c == '{' || c == '[') depth++;
                else if (c == '}' || c == ']') depth--;
                else if (c == ',' && depth == 0) {
                    String part = inner.substring(start, i).trim();
                    int eq = part.indexOf('=');
                    if (eq > 0) {
                        String k = part.substring(0, eq).trim();
                        String v = part.substring(eq + 1).trim();
                        switch (k) {
                            case "type" -> {
                                if (plan.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                                        || plan.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                                        || plan.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER) {
                                    needsVanilla = true;
                                } else if (v.startsWith("!#")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        var tid = caches.parseMcIdCached(v.substring(2).trim());
                                        if (tid == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTypeTags.isEmpty()) excludedTypeTags = new ArrayList<>(2);
                                            excludedTypeTags.add(TagKey.create(Registries.ENTITY_TYPE, tid));
                                        }
                                    }
                                } else if (v.startsWith("#")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        var tid = caches.parseMcIdCached(v.substring(1).trim());
                                        if (tid == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (positiveTypeTags.isEmpty()) positiveTypeTags = new ArrayList<>(2);
                                            positiveTypeTags.add(TagKey.create(Registries.ENTITY_TYPE, tid));
                                        }
                                    }
                                } else if (v.startsWith("!")) {
                                    if (hasPositiveType) {
                                        needsVanilla = true;
                                    } else {
                                        String norm = SelectorPlan.normalizeEntityType(v.substring(1).trim());
                                        var tid = caches.parseMcIdCached(norm);
                                        EntityType<?> et = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                                        if (et == null) {
                                            needsVanilla = true;
                                        } else {
                                            if (excludedTypes.isEmpty()) excludedTypes = new ArrayList<>(2);
                                            excludedTypes.add(et);
                                        }
                                    }
                                } else {
                                    if (hasPositiveType || !excludedTypes.isEmpty()
                                            || !positiveTypeTags.isEmpty() || !excludedTypeTags.isEmpty()) {
                                        needsVanilla = true;
                                    } else {
                                        hasPositiveType = true;
                                        String norm = SelectorPlan.normalizeEntityType(v);
                                        var tid = caches.parseMcIdCached(norm);
                                        positiveType = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                                        if (positiveType == null) {
                                            needsVanilla = true;
                                        }
                                    }
                                }
                            }
                            case "tag" -> {
                                if (v.isEmpty()) requireNoTags = true;
                                else if (v.equals("!")) requireAnyTag = true;
                            }
                            case "distance", "limit", "sort", "scores" -> {}
                            case "name" -> {
                                boolean neg = v.startsWith("!");
                                String body = neg ? v.substring(1).trim() : v;
                                String parsed = parseSelectorStringArg(body);
                                if (parsed == null) {
                                    needsVanilla = true;
                                } else if (neg) {
                                    if (hasPositiveName) needsVanilla = true;
                                    else {
                                        if (excludedNames.isEmpty()) excludedNames = new ArrayList<>(2);
                                        excludedNames.add(parsed);
                                    }
                                } else {
                                    if (hasPositiveName || !excludedNames.isEmpty()) needsVanilla = true;
                                    else {
                                        hasPositiveName = true;
                                        positiveName = parsed;
                                    }
                                }
                            }
                            case "gamemode" -> {
                                boolean neg = v.startsWith("!");
                                String gmName = neg ? v.substring(1).trim() : v;
                                int bit = gamemodeBitForName(gmName);
                                if (bit == 0) {
                                    needsVanilla = true;
                                } else if (neg) {
                                    if (hasPositiveGamemode) needsVanilla = true;
                                    else {
                                        hasGamemodeFilter = true;
                                        hasNegatedGamemode = true;
                                        gamemodeAllowedMask &= ~bit;
                                    }
                                } else {
                                    if (hasPositiveGamemode || hasNegatedGamemode) needsVanilla = true;
                                    else {
                                        hasGamemodeFilter = true;
                                        hasPositiveGamemode = true;
                                        gamemodeAllowedMask = bit;
                                    }
                                }
                            }
                            case "team" -> {
                                if (v.isEmpty()) {
                                    if (hasPositiveTeam || requireAnyTeam || !excludedTeams.isEmpty()) needsVanilla = true;
                                    else { hasPositiveTeam = true; positiveTeam = ""; }
                                } else if (v.equals("!")) {
                                    if (hasPositiveTeam) needsVanilla = true;
                                    else requireAnyTeam = true;
                                } else if (v.startsWith("!")) {
                                    if (hasPositiveTeam) needsVanilla = true;
                                    else {
                                        String tname = parseSelectorStringArg(v.substring(1).trim());
                                        if (tname == null) needsVanilla = true;
                                        else {
                                            if (excludedTeams.isEmpty()) excludedTeams = new ArrayList<>(2);
                                            excludedTeams.add(tname);
                                        }
                                    }
                                } else {
                                    if (hasPositiveTeam || requireAnyTeam || !excludedTeams.isEmpty()) needsVanilla = true;
                                    else {
                                        String tname = parseSelectorStringArg(v);
                                        if (tname == null) needsVanilla = true;
                                        else { hasPositiveTeam = true; positiveTeam = tname; }
                                    }
                                }
                            }
                            case "x_rotation" -> {
                                if (hasRotX) needsVanilla = true;
                                else {
                                    float[] mm = parseWrappedRotationRange(v);
                                    if (mm == null) needsVanilla = true;
                                    else { hasRotX = true; rotXMin = mm[0]; rotXMax = mm[1]; }
                                }
                            }
                            case "y_rotation" -> {
                                if (hasRotY) needsVanilla = true;
                                else {
                                    float[] mm = parseWrappedRotationRange(v);
                                    if (mm == null) needsVanilla = true;
                                    else { hasRotY = true; rotYMin = mm[0]; rotYMax = mm[1]; }
                                }
                            }
                            case "x" -> {
                                if (hasSelX) needsVanilla = true;
                                else {
                                    try { selX = Double.parseDouble(v); if (Double.isFinite(selX)) hasSelX = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "y" -> {
                                if (hasSelY) needsVanilla = true;
                                else {
                                    try { selY = Double.parseDouble(v); if (Double.isFinite(selY)) hasSelY = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "z" -> {
                                if (hasSelZ) needsVanilla = true;
                                else {
                                    try { selZ = Double.parseDouble(v); if (Double.isFinite(selZ)) hasSelZ = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dx" -> {
                                if (hasDx) needsVanilla = true;
                                else {
                                    try { dx = Double.parseDouble(v); if (Double.isFinite(dx)) hasDx = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dy" -> {
                                if (hasDy) needsVanilla = true;
                                else {
                                    try { dy = Double.parseDouble(v); if (Double.isFinite(dy)) hasDy = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "dz" -> {
                                if (hasDz) needsVanilla = true;
                                else {
                                    try { dz = Double.parseDouble(v); if (Double.isFinite(dz)) hasDz = true; else needsVanilla = true; }
                                    catch (NumberFormatException e) { needsVanilla = true; }
                                }
                            }
                            case "nbt" -> {
                                FastNbtFilter f = tryCompileFastNbtFilter(v);
                                if (f != null) {
                                    if (nbtFilters.isEmpty()) nbtFilters = new ArrayList<>(2);
                                    nbtFilters.add(f);
                                } else {
                                    needsVanilla = true;
                                }
                            }
                            case "predicate" -> {
                                PredicateRuntimeBridge.SelectorPredicateFilter pf =
                                        PredicateRuntimeBridge.tryParseSelectorPredicate(v);
                                if (pf != null) {
                                    if (predicateFilters.isEmpty()) predicateFilters = new ArrayList<>(2);
                                    predicateFilters.add(pf);
                                } else {
                                    needsVanilla = true;
                                }
                            }
                            default -> needsVanilla = true;
                        }
                    }
                    start = i + 1;
                }
            }
        }

        if (needsVanilla) {
            try {
                EntitySelectorParser parser = new EntitySelectorParser(new StringReader(raw), true);
                EntitySelector es = parser.parse();
                return new CompiledSelector(plan, false, es.isWorldLimited(), null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), es);
            } catch (Exception e) {
                return new CompiledSelector(plan, false, false, null, List.of(),
                        List.of(), List.of(), false, false,
                        false, null, List.of(),
                        false, 0xF,
                        false, null, false, List.of(),
                        false, 0f, 0f, false, 0f, 0f,
                        false, 0, false, 0, false, 0,
                        false, 0, 0, 0, 0, 0, 0,
                        List.of(), List.of(), null);
            }
        }

        boolean hasDeltaBox = hasDx || hasDy || hasDz;
        double bMinX = hasDeltaBox ? (dx < 0.0 ? dx : 0.0) : 0.0;
        double bMinY = hasDeltaBox ? (dy < 0.0 ? dy : 0.0) : 0.0;
        double bMinZ = hasDeltaBox ? (dz < 0.0 ? dz : 0.0) : 0.0;
        double bMaxX = hasDeltaBox ? ((dx < 0.0 ? 0.0 : dx) + 1.0) : 0.0;
        double bMaxY = hasDeltaBox ? ((dy < 0.0 ? 0.0 : dy) + 1.0) : 0.0;
        double bMaxZ = hasDeltaBox ? ((dz < 0.0 ? 0.0 : dz) + 1.0) : 0.0;

        boolean worldLimited = plan.minDistance() != null || plan.maxDistance() != null
                || hasSelX || hasSelY || hasSelZ || hasDeltaBox;
        return new CompiledSelector(plan, true, worldLimited, positiveType,
                excludedTypes.isEmpty() ? List.of() : List.copyOf(excludedTypes),
                positiveTypeTags.isEmpty() ? List.of() : List.copyOf(positiveTypeTags),
                excludedTypeTags.isEmpty() ? List.of() : List.copyOf(excludedTypeTags),
                requireNoTags, requireAnyTag,
                hasPositiveName, positiveName, excludedNames.isEmpty() ? List.of() : List.copyOf(excludedNames),
                hasGamemodeFilter, gamemodeAllowedMask,
                hasPositiveTeam, positiveTeam, requireAnyTeam, excludedTeams.isEmpty() ? List.of() : List.copyOf(excludedTeams),
                hasRotX, rotXMin, rotXMax, hasRotY, rotYMin, rotYMax,
                hasSelX, selX, hasSelY, selY, hasSelZ, selZ,
                hasDeltaBox, bMinX, bMinY, bMinZ, bMaxX, bMaxY, bMaxZ,
                nbtFilters, predicateFilters, null);
    }

    static Predicate<Entity> compileFastNbtPredicate(String snbt) {
        String trimmed = snbt == null ? "" : snbt.trim();
        if (!trimmed.startsWith("{")) return e -> false;
        FastNbtFilter filter = tryCompileFastNbtFilter(trimmed);
        return filter == null ? e -> false : filter.predicate();
    }

    private static FastNbtFilter tryCompileFastNbtFilter(String rawVal) {
        boolean negated = rawVal.startsWith("!");
        String snbt = negated ? rawVal.substring(1).trim() : rawVal;
        if (!snbt.startsWith("{") || !snbt.endsWith("}")) return null;
        CompoundTag cmp;
        try {
            cmp = NbtRuntimeOps.parseCompoundTag(snbt);
        } catch (Exception e) {
            return null;
        }
        return compileFastNbtFilterFromCompound(cmp, negated);
    }

    private static FastNbtFilter compileFastNbtFilterFromCompound(CompoundTag cmp, boolean negated) {
        if (cmp == null) return null;
        if (cmp.isEmpty()) return new FastNbtFilter(negated, e -> true);

        List<Predicate<Entity>> checks = new ArrayList<>(cmp.size());
        CompoundTag filteredRemainder = null;
        for (String key : NbtRuntimeOps.compoundKeys(cmp)) {
            Tag expected = cmp.get(key);
            if (expected == null) return null;
            Predicate<Entity> baseCheck = compileBaseEntityNbtFieldCheck(key, expected);
            if (baseCheck != null) {
                checks.add(baseCheck);
            } else {
                if (filteredRemainder == null) filteredRemainder = new CompoundTag();
                filteredRemainder.put(key, expected);
            }
        }
        if (filteredRemainder != null && !filteredRemainder.isEmpty()) {
            final CompoundTag rem = filteredRemainder;
            if (rem.size() == 1) {
                final String singleKey = NbtRuntimeOps.compoundKeys(rem).iterator().next();
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateSingle(e, rem, singleKey));
            } else {
                final Set<String> wantedKeys = Set.copyOf(NbtRuntimeOps.compoundKeys(rem));
                checks.add(e -> EntityNbtFilterBridge.matchesNbtPredicateMulti(e, rem, wantedKeys));
            }
        }
        Predicate<Entity> combined = checks.size() == 1 ? checks.get(0) : e -> {
            for (int i = 0; i < checks.size(); i++) {
                if (!checks.get(i).test(e)) return false;
            }
            return true;
        };
        return new FastNbtFilter(negated, combined);
    }

    private static Predicate<Entity> compileBaseEntityNbtFieldCheck(String key, Tag expected) {
        return switch (key) {
            case "OnGround" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = NbtRuntimeOps.tagByte(bt);
                if (bv == 1) yield Entity::onGround;
                if (bv == 0) yield e -> !e.onGround();
                yield e -> false;
            }
            case "Invulnerable" -> {
                if (!(expected instanceof ByteTag bt)) yield e -> false;
                byte bv = NbtRuntimeOps.tagByte(bt);
                if (bv == 1) yield Entity::isInvulnerable;
                if (bv == 0) yield e -> !e.isInvulnerable();
                yield e -> false;
            }
            case "NoGravity" -> (expected instanceof ByteTag bt && NbtRuntimeOps.tagByte(bt) == 1) ? Entity::isNoGravity : e -> false;
            case "Silent" -> (expected instanceof ByteTag bt && NbtRuntimeOps.tagByte(bt) == 1) ? Entity::isSilent : e -> false;
            case "Glowing" -> (expected instanceof ByteTag bt && NbtRuntimeOps.tagByte(bt) == 1) ? Entity::hasGlowingTag : e -> false;
            case "Fire" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = NbtRuntimeOps.tagShort(st);
                yield e -> (short) e.getRemainingFireTicks() == want;
            }
            case "Air" -> {
                if (!(expected instanceof ShortTag st)) yield e -> false;
                short want = NbtRuntimeOps.tagShort(st);
                yield e -> (short) e.getAirSupply() == want;
            }
            case "UUID" -> {
                if (!(expected instanceof IntArrayTag ia) || ia.getAsIntArray().length != 4) yield e -> false;
                UUID wantUuid = UUIDUtil.uuidFromIntArray(ia.getAsIntArray());
                yield e -> wantUuid.equals(e.getUUID());
            }
            case "Tags" -> {
                if (!(expected instanceof ListTag lt) || lt.isEmpty()) yield null;
                Set<String> reqSet = new LinkedHashSet<>(lt.size());
                for (int i = 0; i < lt.size(); i++) {
                    if (!(lt.get(i) instanceof StringTag st)) yield null;
                    reqSet.add(NbtRuntimeOps.tagString(st));
                }
                String[] reqTags = reqSet.toArray(String[]::new);
                yield e -> {
                    Set<String> tags = e.getTags();
                    if (tags.size() < reqTags.length) return false;
                    for (String req : reqTags) {
                        if (!tags.contains(req)) return false;
                    }
                    return true;
                };
            }
            default -> null;
        };
    }

    @SuppressWarnings("rawtypes")
    public static List selectEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj,
            boolean snapshot
    ) {
        return selectEntitiesCompiled(level, exec, x, y, z, resolveCompiledSelector(level, selectorPlanObj), snapshot);
    }

    static List<Entity> selectEntitiesTyped(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            SelectorPlan plan,
            boolean snapshot
    ) {
        return selectEntitiesCompiled(level, exec, x, y, z, compileSelector(level, plan), snapshot);
    }

    /**
     * Resolves all required score filter {@link Objective}s once before scanning entities.
     * Returns {@link #NO_OBJECTIVES} when no score filters exist, a non-empty array when all exist,
     * or {@code null} when any required objective is missing (allowing immediate empty short-circuit).
     */
    private static Objective[] resolveScoreObjectives(ServerLevel level, ServerScoreboard sb, CompiledSelector cs) {
        String[] objs = cs.scoreFilterObjs;
        int n = objs.length;
        if (n == 0) return NO_OBJECTIVES;
        if (sb == null) return null;
        Objective[] resolved = new Objective[n];
        for (int i = 0; i < n; i++) {
            Objective obj = ScoreRuntimeOps.getObjectiveCached(level, sb, objs[i]);
            if (obj == null) return null;
            resolved[i] = obj;
        }
        return resolved;
    }

    /**
     * Synthesizes the spatial query {@link AABB} for a selector with {@code dx/dy/dz} or
     * {@code distance=..R}, or returns {@code null} if the selector has no spatial upper bound.
     */
    static AABB buildSpatialQueryAabb(double ox, double oy, double oz, CompiledSelector cs) {
        if (!cs.hasSpatialBounds) return null;
        if (cs.hasDeltaBox) {
            return new AABB(
                    ox + cs.boxMinX, oy + cs.boxMinY, oz + cs.boxMinZ,
                    ox + cs.boxMaxX, oy + cs.boxMaxY, oz + cs.boxMaxZ);
        }
        double r = cs.maxDist + DIST_AABB_EPS;
        return new AABB(ox - r, oy - r, oz - r, ox + r, oy + r, oz + r);
    }

    static long computeSpatialSpanX(double minX, double maxX) {
        int minSecX = SectionPos.posToSectionCoord(minX - 2.0);
        int maxSecX = SectionPos.posToSectionCoord(maxX + 2.0);
        long spanX = (long) maxSecX - (long) minSecX + 1L;
        return spanX <= 0L ? Long.MAX_VALUE : spanX;
    }

    static long computeSpatialSectionVolume(
            double minX, double minY, double minZ,
            double maxX, double maxY, double maxZ
    ) {
        int minSecX = SectionPos.posToSectionCoord(minX - 2.0);
        int minSecY = SectionPos.posToSectionCoord(minY - 4.0);
        int minSecZ = SectionPos.posToSectionCoord(minZ - 2.0);
        int maxSecX = SectionPos.posToSectionCoord(maxX + 2.0);
        int maxSecY = SectionPos.posToSectionCoord(maxY);
        int maxSecZ = SectionPos.posToSectionCoord(maxZ + 2.0);
        long spanX = (long) maxSecX - (long) minSecX + 1L;
        long spanY = (long) maxSecY - (long) minSecY + 1L;
        long spanZ = (long) maxSecZ - (long) minSecZ + 1L;
        if (spanX <= 0L || spanY <= 0L || spanZ <= 0L
                || spanX > 4096L || spanY > 4096L || spanZ > 4096L) {
            return Long.MAX_VALUE;
        }
        return spanX * spanY * spanZ;
    }

    /**
     * Cost heuristic deciding whether spatial AABB pruning beats a full world scan
     * when no selective positive {@code type}/{@code tag} index bucket is available.
     */
    static boolean shouldUseSpatialWithoutPositiveBucket(
            CompiledSelector cs,
            long sectionVolume,
            long spanX,
            int trackedCount
    ) {
        if (!cs.hasSpatialBounds) return false;
        if (!cs.hasDeltaBox) {
            if (cs.maxDist > 256.0) return false;
            if (trackedCount >= 0 && trackedCount <= 16 && sectionVolume > 64L) return false;
            return true;
        }
        if (sectionVolume <= 4096L) return true;
        if (spanX > 64L || sectionVolume > 40000L) return false;
        return trackedCount < 0 || sectionVolume <= (long) trackedCount * 16L;
    }

    /**
     * Cost heuristic deciding whether spatial AABB pruning beats scanning a positive
     * secondary-index candidate bucket of size {@code bucketSize}.
     */
    static boolean shouldPreferSpatialOverBucket(
            int bucketSize,
            long sectionVolume,
            long spanX,
            boolean hasPositiveTag,
            int trackedCount
    ) {
        if (bucketSize <= 32 || spanX > 64L || sectionVolume > 4096L) {
            return false;
        }
        if (sectionVolume <= 64L) {
            return hasPositiveTag ? bucketSize > 64 : bucketSize > 32;
        }
        if (sectionVolume <= 512L) {
            long expectedLocalEntities = trackedCount > 0
                    ? ((long) trackedCount * sectionVolume) / 1024L
                    : 0L;
            long spatialCost = (spanX * 8L) + (sectionVolume >>> 1) + expectedLocalEntities;
            long bucketCost = hasPositiveTag ? (long) bucketSize : ((long) bucketSize << 1);
            return spatialCost < bucketCost;
        }
        if (bucketSize <= 512) {
            return false;
        }
        long expectedLocalEntities = trackedCount > 0
                ? ((long) trackedCount * sectionVolume) / 1024L
                : sectionVolume;
        long spatialCost = (spanX * 8L) + sectionVolume + expectedLocalEntities;
        return spatialCost < (long) bucketSize;
    }

    private static <T extends Entity> void querySpatialEntities(
            ServerLevel searchLevel,
            EntityTypeTest<Entity, T> typeTest,
            AABB queryAabb,
            Predicate<Entity> predicate,
            List<Entity> out,
            int limit
    ) {
        searchLevel.getEntities(typeTest, queryAabb, predicate, out, limit);
    }

    /**
     * Lazy-allocating match accumulator: avoids allocating an {@link ArrayList} for 0-match
     * and 1-match selections while presenting a standard {@link List} view to spatial queries.
     */
    private static final class LazyEntityList extends AbstractList<Entity> {
        private Entity first;
        private ArrayList<Entity> list;

        @Override
        public boolean add(Entity e) {
            if (list != null) {
                list.add(e);
            } else if (first == null) {
                first = e;
            } else {
                ArrayList<Entity> l = new ArrayList<>(4);
                l.add(first);
                l.add(e);
                list = l;
            }
            return true;
        }

        @Override
        public Entity get(int index) {
            if (list != null) return list.get(index);
            if (index == 0 && first != null) return first;
            throw new IndexOutOfBoundsException(index);
        }

        @Override
        public int size() {
            return list != null ? list.size() : (first != null ? 1 : 0);
        }

        List<Entity> finish(SelectorPlan plan, int limit, double ox, double oy, double oz) {
            if (list == null) {
                return first == null ? List.of() : List.of(first);
            }
            return finalizeSelection(list, plan, limit, ox, oy, oz);
        }
    }

    private static final class SpatialMatchPredicate implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        boolean predInvoked;

        SpatialMatchPredicate(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs
        ) {
            this.searchLevel = searchLevel;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            return e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs);
        }
    }

    /**
     * Zero-{@link ArrayList} spatial counting collector: signals {@code ABORT} to
     * {@link ServerLevel#getEntities} the instant {@code count >= cap}.
     */
    private static final class SpatialCountCollector extends AbstractList<Entity> implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        private final int cap;
        int count;
        boolean aborted;
        boolean predInvoked;

        SpatialCountCollector(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs,
                int cap
        ) {
            this.searchLevel = searchLevel;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.cap = cap;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs)) {
                if (++count >= cap) {
                    return true;
                }
            }
            return false;
        }

        @Override
        public boolean add(Entity e) {
            aborted = true;
            return true;
        }

        @Override
        public Entity get(int index) {
            throw new IndexOutOfBoundsException(index);
        }

        @Override
        public int size() {
            return aborted ? 1 : 0;
        }
    }

    /**
     * Zero-{@link ArrayList} streaming single-entity selector supporting {@code ARBITRARY},
     * {@code NEAREST}, {@code FURTHEST}, and uniform reservoir {@code RANDOM} across both
     * spatial AABB queries and multi-level scans.
     */
    private static final class SingleEntityStream extends AbstractList<Entity> implements Predicate<Entity> {
        private final SelectorPlan.SelectorSort sort;
        private final double ox, oy, oz;
        private final CompiledSelector cs;
        private ServerLevel searchLevel;
        private ServerScoreboard sb;
        private Objective[] hoistedObjs;
        Entity best;
        double bestDistSq;
        int seen;
        boolean done;
        boolean predInvoked;

        SingleEntityStream(SelectorPlan.SelectorSort sort, double ox, double oy, double oz, CompiledSelector cs) {
            this.sort = sort;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.bestDistSq = (sort == SelectorPlan.SelectorSort.NEAREST)
                    ? Double.POSITIVE_INFINITY
                    : -1.0;
        }

        void bindLevel(ServerLevel searchLevel, ServerScoreboard sb, Objective[] hoistedObjs) {
            this.searchLevel = searchLevel;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.predInvoked = false;
        }

        boolean offer(Entity e) {
            switch (sort) {
                case ARBITRARY -> {
                    best = e;
                    done = true;
                    return true;
                }
                case NEAREST -> {
                    double d = e.distanceToSqr(ox, oy, oz);
                    if (best == null || d < bestDistSq) {
                        best = e;
                        bestDistSq = d;
                        if (d == 0.0) {
                            done = true;
                            return true;
                        }
                    }
                    return false;
                }
                case FURTHEST -> {
                    double d = e.distanceToSqr(ox, oy, oz);
                    if (best == null || d > bestDistSq) {
                        best = e;
                        bestDistSq = d;
                    }
                    return false;
                }
                case RANDOM -> {
                    if (ThreadLocalRandom.current().nextInt(++seen) == 0) {
                        best = e;
                    }
                    return false;
                }
            }
            return false;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs)) {
                return offer(e);
            }
            return false;
        }

        @Override
        public boolean add(Entity e) {
            done = true;
            return true;
        }

        @Override
        public Entity get(int index) {
            throw new IndexOutOfBoundsException(index);
        }

        @Override
        public int size() {
            return done ? 1 : 0;
        }
    }

    private static boolean trySpatialCollect(
            ServerLevel searchLevel,
            AABB queryAabb,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            List<Entity> out,
            int collectCap
    ) {
        SpatialMatchPredicate pred = new SpatialMatchPredicate(searchLevel, ox, oy, oz, cs, sb, hoistedObjs);
        try {
            if (cs.positiveType != null) {
                querySpatialEntities(searchLevel, cs.positiveType, queryAabb, pred, out, collectCap);
            } else {
                querySpatialEntities(searchLevel, ANY_ENTITY_TYPE, queryAabb, pred, out, collectCap);
            }
            return true;
        } catch (NullPointerException npe) {
            if (!pred.predInvoked && searchLevel.getClass() != ServerLevel.class) {
                return false;
            }
            throw npe;
        }
    }

    private static int trySpatialCount(
            ServerLevel searchLevel,
            AABB queryAabb,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            int remainingCap
    ) {
        SpatialCountCollector collector = new SpatialCountCollector(
                searchLevel, ox, oy, oz, cs, sb, hoistedObjs, remainingCap);
        try {
            if (cs.positiveType != null) {
                querySpatialEntities(searchLevel, cs.positiveType, queryAabb, collector, collector, 1);
            } else {
                querySpatialEntities(searchLevel, ANY_ENTITY_TYPE, queryAabb, collector, collector, 1);
            }
            return collector.count;
        } catch (NullPointerException npe) {
            if (!collector.predInvoked && searchLevel.getClass() != ServerLevel.class) {
                return -1;
            }
            throw npe;
        }
    }

    private static boolean trySpatialStreamSingle(
            ServerLevel searchLevel,
            AABB queryAabb,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            SingleEntityStream stream
    ) {
        stream.bindLevel(searchLevel, sb, hoistedObjs);
        try {
            if (cs.positiveType != null) {
                querySpatialEntities(searchLevel, cs.positiveType, queryAabb, stream, stream, 1);
            } else {
                querySpatialEntities(searchLevel, ANY_ENTITY_TYPE, queryAabb, stream, stream, 1);
            }
            return true;
        } catch (NullPointerException npe) {
            if (!stream.predInvoked && searchLevel.getClass() != ServerLevel.class) {
                return false;
            }
            throw npe;
        }
    }

    static List<Entity> selectEntitiesCompiled(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            CompiledSelector cs,
            boolean snapshot
    ) {
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath) {
            if (cs.vanillaSelector == null) return List.of();
            try {
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        null, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = cs.vanillaSelector.findEntities(css);
                if (found.isEmpty()) return List.of();
                return snapshot ? new ArrayList<>(found) : Collections.unmodifiableList(found);
            } catch (Exception e) {
                return List.of();
            }
        }

        int limit = cs.effectiveLimit;
        if (limit == 0 || cs.impossibleDistance) return List.of();

        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;

        // Zero-ArrayList streaming fast path for limit == 1, @s, and named/UUID selectors
        if (limit == 1 || plan.base() == SelectorPlan.SelectorBase.SELF
                || plan.base() == SelectorPlan.SelectorBase.NAMED_ENTITY) {
            Entity single = selectSingleFast(level, exec, ox, oy, oz, cs);
            return single == null ? List.of() : List.of(single);
        }

        switch (plan.base()) {
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                if (players.isEmpty()) return List.of();
                ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                if (hoistedObjs == null) return List.of();
                int collectCap = (plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) ? limit : Integer.MAX_VALUE;
                LazyEntityList matched = new LazyEntityList();
                for (int i = 0, n = players.size(); i < n; i++) {
                    ServerPlayer p = players.get(i);
                    if (matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                        matched.add(p);
                        if (matched.size() >= collectCap) break;
                    }
                }
                return matched.finish(plan, limit, ox, oy, oz);
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                int collectCap = (plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) ? limit : Integer.MAX_VALUE;
                LazyEntityList matched = new LazyEntityList();
                if (cs.worldLimited || level.getServer() == null) {
                    ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                    Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                    if (hoistedObjs == null) return List.of();
                    collectMatchingEntitiesInLevel(
                            level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, matched, collectCap);
                } else {
                    ServerScoreboard baseSb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                    Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
                    boolean hasScoreFilters = cs.scoreFilterObjs.length > 0;
                    for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                        ServerScoreboard curSb = hasScoreFilters ? searchLevel.getScoreboard() : null;
                        Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
                        if (curObjs == null) continue;
                        collectMatchingEntitiesInLevel(
                                searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, matched, collectCap);
                        if (matched.size() >= collectCap) break;
                    }
                }
                return matched.finish(plan, limit, ox, oy, oz);
            }
            default -> {
                return List.of();
            }
        }
    }

    private static void collectMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            List<Entity> out,
            int collectCap
    ) {
        if (out.size() >= collectCap) return;

        boolean hasSpatial = cs.hasSpatialBounds;
        long sectionVolume = Long.MAX_VALUE;
        long spanX = Long.MAX_VALUE;
        if (hasSpatial) {
            double minX, minY, minZ, maxX, maxY, maxZ;
            if (cs.hasDeltaBox) {
                minX = x + cs.boxMinX; minY = y + cs.boxMinY; minZ = z + cs.boxMinZ;
                maxX = x + cs.boxMaxX; maxY = y + cs.boxMaxY; maxZ = z + cs.boxMaxZ;
            } else {
                double r = cs.maxDist + DIST_AABB_EPS;
                minX = x - r; minY = y - r; minZ = z - r;
                maxX = x + r; maxY = y + r; maxZ = z + r;
            }
            spanX = computeSpatialSpanX(minX, maxX);
            sectionVolume = computeSpatialSectionVolume(minX, minY, minZ, maxX, maxY, maxZ);
        }

        EntityIndexAccess idx = null;
        if (TurboConfig.isEntityIndexEnabled(TurboServerAccess.serverOf(searchLevel))) {
            EntityIndexAccess candidateIdx = EntityIndexRegistry.get(searchLevel);
            if (candidateIdx != null && candidateIdx.isActive()) {
                idx = candidateIdx;
            }
        }
        int trackedCount = idx != null ? idx.trackedCount() : -1;

        boolean handled = false;
        boolean spatialHandled = false;

        if (idx != null) {
            if (positiveType != null) {
                Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                if (bucket != null) {
                    if (bucket.isEmpty()) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)
                            && trySpatialCollect(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                        handled = true;
                        spatialHandled = true;
                    } else {
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                out.add(e);
                                if (out.size() >= collectCap) return;
                            }
                        }
                    }
                }
            } else if (cs.positiveTypeTagsArr.length > 0) {
                Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                if (tagBucket != null && tagBucket.isEmpty()) {
                    handled = true;
                } else {
                    EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                    int typeGroupTotal = idx.countTypeGroupEntities(members);
                    if (typeGroupTotal == 0) {
                        handled = true;
                    } else {
                        boolean useTagBucket = tagBucket != null && tagBucket.size() <= typeGroupTotal;
                        int effectiveSize = useTagBucket ? tagBucket.size() : typeGroupTotal;
                        if (hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)
                                && trySpatialCollect(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            if (useTagBucket) {
                                for (Entity e : tagBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        out.add(e);
                                        if (out.size() >= collectCap) return;
                                    }
                                }
                            } else {
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null) continue;
                                    for (Entity e : tb) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                            out.add(e);
                                            if (out.size() >= collectCap) return;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (!requiredTags.isEmpty()) {
                Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                if (bucket != null) {
                    if (bucket.isEmpty()) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, true, trackedCount)
                            && trySpatialCollect(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                        handled = true;
                        spatialHandled = true;
                    } else {
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                out.add(e);
                                if (out.size() >= collectCap) return;
                            }
                        }
                    }
                }
            } else if (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0) {
                EntityIndexAccess.TypeBucket[] buckets = idx.rawTypeBuckets();
                if (buckets != null) {
                    int nonExcludedCount = 0;
                    int nonExcludedTotal = 0;
                    Collection<Entity> singleBucket = null;
                    for (int i = 0; i < buckets.length; i++) {
                        if (!cs.isTypeExcluded(buckets[i].type())) {
                            int sz = buckets[i].entities().size();
                            if (sz > 0) {
                                nonExcludedTotal += sz;
                                if (++nonExcludedCount == 1) {
                                    singleBucket = buckets[i].entities();
                                }
                            }
                        }
                    }
                    if (nonExcludedTotal == 0) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)
                            && shouldPreferSpatialOverBucket(nonExcludedTotal, sectionVolume, spanX, false, trackedCount)
                            && trySpatialCollect(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                        handled = true;
                        spatialHandled = true;
                    } else if (cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) {
                        if (nonExcludedCount <= 1) {
                            handled = true;
                            if (singleBucket != null) {
                                for (Entity e : singleBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        out.add(e);
                                        if (out.size() >= collectCap) return;
                                    }
                                }
                            }
                        }
                    } else {
                        handled = true;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    out.add(e);
                                    if (out.size() >= collectCap) return;
                                }
                            }
                        }
                    }
                } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                    handled = idx.forEachEntityExcludingTypes(
                            cs.typeExcludedPredicate,
                            cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY,
                            e -> {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    out.add(e);
                                    if (out.size() >= collectCap) return false;
                                }
                                return true;
                            });
                }
            }
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            if (trySpatialCollect(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                handled = true;
                spatialHandled = true;
            }
        }

        if (!handled) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    out.add(e);
                    if (out.size() >= collectCap) return;
                }
            }
        }

        if (!spatialHandled && out.size() < collectCap && cs.canMatchDragonPart) {
            collectMatchingDragonParts(searchLevel, idx, x, y, z, cs, sb, hoistedObjs, out, collectCap);
        }
    }

    private static Collection<? extends Entity> safeDragonParts(ServerLevel searchLevel) {
        //? if >=1.21.2 {
        try {
            return searchLevel.dragonParts();
        } catch (NullPointerException npe) {
            if (searchLevel.getClass() != ServerLevel.class) return null;
            throw npe;
        }
        //? } else {
        //return null;
        //? }
    }

    private static void collectMatchingDragonParts(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            List<Entity> out,
            int collectCap
    ) {
        if (out.size() >= collectCap) return;
        if (idx != null && idx.rawTypeBucket(EntityType.ENDER_DRAGON) == null) return;
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = safeDragonParts(searchLevel);
        if (parts == null || parts.isEmpty()) return;
        for (Entity part : parts) {
            if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
                out.add(part);
                if (out.size() >= collectCap) return;
            }
        }
        //? } else {
        //if (idx != null) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return;
        //    for (Entity d : dragons) {
        //        if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //                    out.add(part);
        //                    if (out.size() >= collectCap) return;
        //                }
        //            }
        //        }
        //    }
        //    return;
        //}
        //List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons;
        //try {
        //    dragons = searchLevel.getDragons();
        //} catch (NullPointerException npe) {
        //    if (searchLevel.getClass() != ServerLevel.class) return;
        //    throw npe;
        //}
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //            out.add(part);
        //            if (out.size() >= collectCap) return;
        //        }
        //    }
        //}
        //? }
    }

    private static int countMatchingDragonParts(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            int remainingCap
    ) {
        if (remainingCap <= 0) return 0;
        if (idx != null && idx.rawTypeBucket(EntityType.ENDER_DRAGON) == null) return 0;
        int found = 0;
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = safeDragonParts(searchLevel);
        if (parts == null || parts.isEmpty()) return 0;
        for (Entity part : parts) {
            if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
                if (++found >= remainingCap) return found;
            }
        }
        return found;
        //? } else {
        //if (idx != null) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return 0;
        //    for (Entity d : dragons) {
        //        if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //                    if (++found >= remainingCap) return found;
        //                }
        //            }
        //        }
        //    }
        //    return found;
        //}
        //List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons;
        //try {
        //    dragons = searchLevel.getDragons();
        //} catch (NullPointerException npe) {
        //    if (searchLevel.getClass() != ServerLevel.class) return 0;
        //    throw npe;
        //}
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //            if (++found >= remainingCap) return found;
        //        }
        //    }
        //}
        //return found;
        //? }
    }

    private static void streamSingleDragonParts(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            SingleEntityStream stream
    ) {
        if (stream.done) return;
        if (idx != null && idx.rawTypeBucket(EntityType.ENDER_DRAGON) == null) return;
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = safeDragonParts(searchLevel);
        if (parts == null || parts.isEmpty()) return;
        for (Entity part : parts) {
            if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
                if (stream.offer(part)) return;
            }
        }
        //? } else {
        //if (idx != null) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return;
        //    for (Entity d : dragons) {
        //        if (d instanceof net.minecraft.world.entity.boss.enderdragon.EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //                    if (stream.offer(part)) return;
        //                }
        //            }
        //        }
        //    }
        //    return;
        //}
        //List<? extends net.minecraft.world.entity.boss.enderdragon.EnderDragon> dragons;
        //try {
        //    dragons = searchLevel.getDragons();
        //} catch (NullPointerException npe) {
        //    if (searchLevel.getClass() != ServerLevel.class) return;
        //    throw npe;
        //}
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //            if (stream.offer(part)) return;
        //        }
        //    }
        //}
        //? }
    }

    private static int countMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            int remainingCap
    ) {
        if (remainingCap <= 0) return 0;

        boolean hasSpatial = cs.hasSpatialBounds;
        long sectionVolume = Long.MAX_VALUE;
        long spanX = Long.MAX_VALUE;
        if (hasSpatial) {
            double minX, minY, minZ, maxX, maxY, maxZ;
            if (cs.hasDeltaBox) {
                minX = x + cs.boxMinX; minY = y + cs.boxMinY; minZ = z + cs.boxMinZ;
                maxX = x + cs.boxMaxX; maxY = y + cs.boxMaxY; maxZ = z + cs.boxMaxZ;
            } else {
                double r = cs.maxDist + DIST_AABB_EPS;
                minX = x - r; minY = y - r; minZ = z - r;
                maxX = x + r; maxY = y + r; maxZ = z + r;
            }
            spanX = computeSpatialSpanX(minX, maxX);
            sectionVolume = computeSpatialSectionVolume(minX, minY, minZ, maxX, maxY, maxZ);
        }

        EntityIndexAccess idx = null;
        if (TurboConfig.isEntityIndexEnabled(TurboServerAccess.serverOf(searchLevel))) {
            EntityIndexAccess candidateIdx = EntityIndexRegistry.get(searchLevel);
            if (candidateIdx != null && candidateIdx.isActive()) {
                idx = candidateIdx;
            }
        }
        int trackedCount = idx != null ? idx.trackedCount() : -1;

        int found = 0;
        boolean handled = false;
        boolean spatialHandled = false;

        if (idx != null) {
            if (positiveType != null) {
                Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                if (bucket != null) {
                    if (bucket.isEmpty()) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)) {
                        int sp = trySpatialCount(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, remainingCap);
                        if (sp >= 0) {
                            return sp;
                        }
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                if (++found >= remainingCap) return found;
                            }
                        }
                    } else {
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                if (++found >= remainingCap) return found;
                            }
                        }
                    }
                }
            } else if (cs.positiveTypeTagsArr.length > 0) {
                Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                if (tagBucket != null && tagBucket.isEmpty()) {
                    handled = true;
                } else {
                    EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                    int typeGroupTotal = idx.countTypeGroupEntities(members);
                    if (typeGroupTotal == 0) {
                        handled = true;
                    } else {
                        boolean useTagBucket = tagBucket != null && tagBucket.size() <= typeGroupTotal;
                        int effectiveSize = useTagBucket ? tagBucket.size() : typeGroupTotal;
                        if (hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)) {
                            int sp = trySpatialCount(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, remainingCap);
                            if (sp >= 0) {
                                return sp;
                            }
                        }
                        handled = true;
                        if (useTagBucket) {
                            for (Entity e : tagBucket) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        } else {
                            for (int i = 0; i < members.length; i++) {
                                Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                if (tb == null) continue;
                                for (Entity e : tb) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        if (++found >= remainingCap) return found;
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (!requiredTags.isEmpty()) {
                Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                if (bucket != null) {
                    if (bucket.isEmpty()) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, true, trackedCount)) {
                        int sp = trySpatialCount(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, remainingCap);
                        if (sp >= 0) {
                            return sp;
                        }
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                if (++found >= remainingCap) return found;
                            }
                        }
                    } else {
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                if (++found >= remainingCap) return found;
                            }
                        }
                    }
                }
            } else if (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0) {
                EntityIndexAccess.TypeBucket[] buckets = idx.rawTypeBuckets();
                if (buckets != null) {
                    int nonExcludedTotal = 0;
                    for (int i = 0; i < buckets.length; i++) {
                        if (!cs.isTypeExcluded(buckets[i].type())) {
                            nonExcludedTotal += buckets[i].entities().size();
                        }
                    }
                    if (nonExcludedTotal == 0) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)
                            && shouldPreferSpatialOverBucket(nonExcludedTotal, sectionVolume, spanX, false, trackedCount)) {
                        int sp = trySpatialCount(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, remainingCap);
                        if (sp >= 0) {
                            return sp;
                        }
                        handled = true;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    } else {
                        handled = true;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                    int counted = idx.countEntitiesExcludingTypes(
                            cs.typeExcludedPredicate,
                            e -> e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs),
                            remainingCap);
                    if (counted >= 0) {
                        handled = true;
                        found = counted;
                        if (found >= remainingCap) return found;
                    }
                }
            }
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            int sp = trySpatialCount(searchLevel, buildSpatialQueryAabb(x, y, z, cs), x, y, z, cs, sb, hoistedObjs, remainingCap);
            if (sp >= 0) {
                found = sp;
                handled = true;
                spatialHandled = true;
            }
        }

        if (!handled) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (++found >= remainingCap) return found;
                }
            }
        }
        if (!spatialHandled && found < remainingCap && cs.canMatchDragonPart) {
            found += countMatchingDragonParts(searchLevel, idx, x, y, z, cs, sb, hoistedObjs, remainingCap - found);
        }
        return found;
    }

    /**
     * Zero-allocation single-entity streaming over a single {@link Iterable} source
     * (used for the ultra-hot single-level indexed/bucket path when no dragon-part scan is needed).
     */
    private static Entity streamSingleFromIterable(
            Iterable<Entity> source,
            ServerLevel searchLevel,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs
    ) {
        switch (cs.plan.sort()) {
            case ARBITRARY -> {
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs)) {
                        return e;
                    }
                }
                return null;
            }
            case NEAREST -> {
                Entity best = null;
                double bestDistSq = Double.POSITIVE_INFINITY;
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs)) {
                        double d = e.distanceToSqr(ox, oy, oz);
                        if (best == null || d < bestDistSq) {
                            best = e;
                            bestDistSq = d;
                            if (d == 0.0) return best;
                        }
                    }
                }
                return best;
            }
            case FURTHEST -> {
                Entity best = null;
                double bestDistSq = -1.0;
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs)) {
                        double d = e.distanceToSqr(ox, oy, oz);
                        if (best == null || d > bestDistSq) {
                            best = e;
                            bestDistSq = d;
                        }
                    }
                }
                return best;
            }
            case RANDOM -> {
                Entity best = null;
                int seen = 0;
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs)) {
                        if (rnd.nextInt(++seen) == 0) {
                            best = e;
                        }
                    }
                }
                return best;
            }
        }
        return null;
    }

    private static Entity selectSingleEntityInLevel(
            ServerLevel searchLevel,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            SingleEntityStream sharedStream
    ) {
        if (sharedStream != null && sharedStream.done) return sharedStream.best;

        SelectorPlan plan = cs.plan;
        EntityType<?> positiveType = cs.positiveType;
        Set<String> requiredTags = plan.requiredTags();

        boolean hasSpatial = cs.hasSpatialBounds;
        long sectionVolume = Long.MAX_VALUE;
        long spanX = Long.MAX_VALUE;
        if (hasSpatial) {
            double minX, minY, minZ, maxX, maxY, maxZ;
            if (cs.hasDeltaBox) {
                minX = x + cs.boxMinX; minY = y + cs.boxMinY; minZ = z + cs.boxMinZ;
                maxX = x + cs.boxMaxX; maxY = y + cs.boxMaxY; maxZ = z + cs.boxMaxZ;
            } else {
                double r = cs.maxDist + DIST_AABB_EPS;
                minX = x - r; minY = y - r; minZ = z - r;
                maxX = x + r; maxY = y + r; maxZ = z + r;
            }
            spanX = computeSpatialSpanX(minX, maxX);
            sectionVolume = computeSpatialSectionVolume(minX, minY, minZ, maxX, maxY, maxZ);
        }

        EntityIndexAccess idx = null;
        if (TurboConfig.isEntityIndexEnabled(TurboServerAccess.serverOf(searchLevel))) {
            EntityIndexAccess candidateIdx = EntityIndexRegistry.get(searchLevel);
            if (candidateIdx != null && candidateIdx.isActive()) {
                idx = candidateIdx;
            }
        }
        int trackedCount = idx != null ? idx.trackedCount() : -1;
        boolean needsDragonParts = cs.canMatchDragonPart
                && (idx == null || idx.rawTypeBucket(EntityType.ENDER_DRAGON) != null);
        boolean canUseZeroAllocLocal = (sharedStream == null && !needsDragonParts);

        SingleEntityStream stream = sharedStream;
        boolean handled = false;
        boolean spatialHandled = false;

        if (idx != null) {
            if (positiveType != null) {
                Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags);
                if (bucket != null) {
                    if (bucket.isEmpty()) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)) {
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        if (trySpatialStreamSingle(searchLevel, buildSpatialQueryAabb(x, y, z, cs), cs, sb, hoistedObjs, stream)) {
                            handled = true;
                            spatialHandled = true;
                        }
                    }
                    if (!handled) {
                        if (canUseZeroAllocLocal && stream == null) {
                            return streamSingleFromIterable(bucket, searchLevel, x, y, z, cs, sb, hoistedObjs);
                        }
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                if (stream.offer(e)) return stream.best;
                            }
                        }
                    }
                }
            } else if (cs.positiveTypeTagsArr.length > 0) {
                Collection<Entity> tagBucket = idx.smallestTagBucket(requiredTags);
                if (tagBucket != null && tagBucket.isEmpty()) {
                    handled = true;
                } else {
                    EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                    int typeGroupTotal = idx.countTypeGroupEntities(members);
                    if (typeGroupTotal == 0) {
                        handled = true;
                    } else {
                        boolean useTagBucket = tagBucket != null && tagBucket.size() <= typeGroupTotal;
                        int effectiveSize = useTagBucket ? tagBucket.size() : typeGroupTotal;
                        if (hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (trySpatialStreamSingle(searchLevel, buildSpatialQueryAabb(x, y, z, cs), cs, sb, hoistedObjs, stream)) {
                                handled = true;
                                spatialHandled = true;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            if (useTagBucket) {
                                if (canUseZeroAllocLocal && stream == null) {
                                    return streamSingleFromIterable(tagBucket, searchLevel, x, y, z, cs, sb, hoistedObjs);
                                }
                                if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                for (Entity e : tagBucket) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        if (stream.offer(e)) return stream.best;
                                    }
                                }
                            } else {
                                if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null) continue;
                                    for (Entity e : tb) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                            if (stream.offer(e)) return stream.best;
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (!requiredTags.isEmpty()) {
                Collection<Entity> bucket = idx.smallestTagBucket(requiredTags);
                if (bucket != null) {
                    if (bucket.isEmpty()) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, true, trackedCount)) {
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        if (trySpatialStreamSingle(searchLevel, buildSpatialQueryAabb(x, y, z, cs), cs, sb, hoistedObjs, stream)) {
                            handled = true;
                            spatialHandled = true;
                        }
                    }
                    if (!handled) {
                        if (canUseZeroAllocLocal && stream == null) {
                            return streamSingleFromIterable(bucket, searchLevel, x, y, z, cs, sb, hoistedObjs);
                        }
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        handled = true;
                        for (Entity e : bucket) {
                            if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                if (stream.offer(e)) return stream.best;
                            }
                        }
                    }
                }
            } else if (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0) {
                EntityIndexAccess.TypeBucket[] buckets = idx.rawTypeBuckets();
                if (buckets != null) {
                    int nonExcludedCount = 0;
                    int nonExcludedTotal = 0;
                    Collection<Entity> singleBucket = null;
                    for (int i = 0; i < buckets.length; i++) {
                        if (!cs.isTypeExcluded(buckets[i].type())) {
                            int sz = buckets[i].entities().size();
                            if (sz > 0) {
                                nonExcludedTotal += sz;
                                if (++nonExcludedCount == 1) {
                                    singleBucket = buckets[i].entities();
                                }
                            }
                        }
                    }
                    if (nonExcludedTotal == 0) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)
                            && shouldPreferSpatialOverBucket(nonExcludedTotal, sectionVolume, spanX, false, trackedCount)) {
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        if (trySpatialStreamSingle(searchLevel, buildSpatialQueryAabb(x, y, z, cs), cs, sb, hoistedObjs, stream)) {
                            handled = true;
                            spatialHandled = true;
                        }
                    }
                    if (!handled) {
                        if (plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) {
                            if (nonExcludedCount <= 1) {
                                handled = true;
                                if (singleBucket != null) {
                                    if (canUseZeroAllocLocal && stream == null) {
                                        return streamSingleFromIterable(singleBucket, searchLevel, x, y, z, cs, sb, hoistedObjs);
                                    }
                                    if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                    for (Entity e : singleBucket) {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                            if (stream.offer(e)) return stream.best;
                                        }
                                    }
                                }
                            }
                        } else {
                            handled = true;
                            if (nonExcludedCount == 1 && singleBucket != null && canUseZeroAllocLocal && stream == null) {
                                return streamSingleFromIterable(singleBucket, searchLevel, x, y, z, cs, sb, hoistedObjs);
                            }
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            for (int i = 0; i < buckets.length; i++) {
                                if (cs.isTypeExcluded(buckets[i].type())) continue;
                                for (Entity e : buckets[i].entities()) {
                                    if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        if (stream.offer(e)) return stream.best;
                                    }
                                }
                            }
                        }
                    }
                } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                    SingleEntityStream s = stream != null ? stream : new SingleEntityStream(plan.sort(), x, y, z, cs);
                    if (idx.forEachEntityExcludingTypes(
                            cs.typeExcludedPredicate,
                            plan.sort() == SelectorPlan.SelectorSort.ARBITRARY,
                            e -> {
                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    return !s.offer(e);
                                }
                                return true;
                            })) {
                        stream = s;
                        handled = true;
                    }
                }
            }
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
            if (trySpatialStreamSingle(searchLevel, buildSpatialQueryAabb(x, y, z, cs), cs, sb, hoistedObjs, stream)) {
                handled = true;
                spatialHandled = true;
            }
        }

        if (!handled) {
            if (canUseZeroAllocLocal && stream == null) {
                return streamSingleFromIterable(searchLevel.getAllEntities(), searchLevel, x, y, z, cs, sb, hoistedObjs);
            }
            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
            for (Entity e : searchLevel.getAllEntities()) {
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (stream.offer(e)) return stream.best;
                }
            }
        }

        if (!spatialHandled && needsDragonParts) {
            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
            if (!stream.done) {
                streamSingleDragonParts(searchLevel, idx, x, y, z, cs, sb, hoistedObjs, stream);
            }
        }

        return stream != null ? stream.best : null;
    }

    private static Entity selectSingleFast(
            ServerLevel level,
            Entity exec,
            double ox, double oy, double oz,
            CompiledSelector cs
    ) {
        if (cs.effectiveLimit == 0 || cs.impossibleDistance) return null;
        SelectorPlan plan = cs.plan;
        return switch (plan.base()) {
            case SELF -> {
                if (exec == null || (cs.worldLimited && exec.level() != level)) yield null;
                yield matchesFast(level, exec, ox, oy, oz, cs) ? exec : null;
            }
            case NAMED_ENTITY -> findByNameOrUuid(level, plan.namedTarget());
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                if (players.isEmpty()) yield null;
                ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                if (hoistedObjs == null) yield null;
                yield switch (plan.sort()) {
                    case ARBITRARY -> {
                        for (int i = 0, n = players.size(); i < n; i++) {
                            ServerPlayer p = players.get(i);
                            if (matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) yield p;
                        }
                        yield null;
                    }
                    case NEAREST -> {
                        Entity best = null;
                        double bestDistSq = Double.POSITIVE_INFINITY;
                        for (int i = 0, n = players.size(); i < n; i++) {
                            ServerPlayer p = players.get(i);
                            if (matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                                double d = p.distanceToSqr(ox, oy, oz);
                                if (best == null || d < bestDistSq) {
                                    best = p;
                                    bestDistSq = d;
                                    if (d == 0.0) yield best;
                                }
                            }
                        }
                        yield best;
                    }
                    case FURTHEST -> {
                        Entity best = null;
                        double bestDistSq = -1.0;
                        for (int i = 0, n = players.size(); i < n; i++) {
                            ServerPlayer p = players.get(i);
                            if (matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                                double d = p.distanceToSqr(ox, oy, oz);
                                if (best == null || d > bestDistSq) {
                                    best = p;
                                    bestDistSq = d;
                                }
                            }
                        }
                        yield best;
                    }
                    case RANDOM -> {
                        Entity best = null;
                        int seen = 0;
                        ThreadLocalRandom rnd = ThreadLocalRandom.current();
                        for (int i = 0, n = players.size(); i < n; i++) {
                            ServerPlayer p = players.get(i);
                            if (matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                                if (rnd.nextInt(++seen) == 0) {
                                    best = p;
                                }
                            }
                        }
                        yield best;
                    }
                };
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                    Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                    if (hoistedObjs == null) yield null;
                    yield selectSingleEntityInLevel(level, ox, oy, oz, cs, sb, hoistedObjs, null);
                }
                ServerScoreboard baseSb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
                boolean hasScoreFilters = cs.scoreFilterObjs.length > 0;
                SingleEntityStream stream = new SingleEntityStream(plan.sort(), ox, oy, oz, cs);
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    ServerScoreboard curSb = hasScoreFilters ? searchLevel.getScoreboard() : null;
                    Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
                    if (curObjs == null) continue;
                    selectSingleEntityInLevel(searchLevel, ox, oy, oz, cs, curSb, curObjs, stream);
                    if (stream.done) yield stream.best;
                }
                yield stream.best;
            }
        };
    }

    static boolean matchesFast(ServerLevel level, Entity e, double x, double y, double z, CompiledSelector cs) {
        return matchesFast(level, e, x, y, z, cs, null, null);
    }

    static boolean matchesFast(
            ServerLevel level,
            Entity e,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs
    ) {
        // 1. Cheapest type & gamemode checks (reference equality, instanceof, bitmask)
        EntityType<?> et = null;
        if (cs.positiveType != null) {
            et = e.getType();
            if (et != cs.positiveType) return false;
        }
        EntityType<?>[] exTypes = cs.excludedTypesArr;
        if (exTypes.length > 0) {
            if (et == null) et = e.getType();
            for (int i = 0; i < exTypes.length; i++) {
                if (et == exTypes[i]) return false;
            }
        }
        if (cs.hasGamemodeFilter) {
            if (!(e instanceof ServerPlayer sp)) return false;
            //? if >=1.21.5 {
            GameType gt = sp.gameMode();
            //? } else {
            //GameType gt = sp.gameMode.getGameModeForPlayer();
            //? }
            if (gt == null || (cs.gamemodeAllowedMask & gamemodeBitForType(gt)) == 0) return false;
        }

        // 2. Pure primitive double geometry checks (delta box & pre-squared distance bounds)
        if (cs.hasDeltaBox) {
            if (!e.getBoundingBox().intersects(
                    x + cs.boxMinX, y + cs.boxMinY, z + cs.boxMinZ,
                    x + cs.boxMaxX, y + cs.boxMaxY, z + cs.boxMaxZ)) {
                return false;
            }
        }
        if (cs.hasMinDist || cs.hasMaxDist) {
            double dx = e.getX() - x;
            double dy = e.getY() - y;
            double dz = e.getZ() - z;
            double distSq = dx * dx + dy * dy + dz * dz;
            if (cs.hasMinDist && distSq < cs.minDistSq) return false;
            if (cs.hasMaxDist && distSq > cs.maxDistSq) return false;
        }

        // 3. Pure primitive float rotation checks
        if (cs.hasRotX) {
            float rot = Mth.wrapDegrees(e.getXRot());
            if (cs.rotXMin > cs.rotXMax) {
                if (rot < cs.rotXMin && rot > cs.rotXMax) return false;
            } else {
                if (rot < cs.rotXMin || rot > cs.rotXMax) return false;
            }
        }
        if (cs.hasRotY) {
            float rot = Mth.wrapDegrees(e.getYRot());
            if (cs.rotYMin > cs.rotYMax) {
                if (rot < cs.rotYMin && rot > cs.rotYMax) return false;
            } else {
                if (rot < cs.rotYMin || rot > cs.rotYMax) return false;
            }
        }

        // 4. Registry entity-type tag membership checks
        TagKey<EntityType<?>>[] posTypeTags = cs.positiveTypeTagsArr;
        if (posTypeTags.length > 0) {
            if (et == null) et = e.getType();
            for (int i = 0; i < posTypeTags.length; i++) {
                if (!et.is(posTypeTags[i])) return false;
            }
        }
        TagKey<EntityType<?>>[] exTypeTags = cs.excludedTypeTagsArr;
        if (exTypeTags.length > 0) {
            if (et == null) et = e.getType();
            for (int i = 0; i < exTypeTags.length; i++) {
                if (et.is(exTypeTags[i])) return false;
            }
        }

        // 5. Entity tag set checks (zero Iterator allocation, single getTags() fetch)
        if (cs.hasTagFilters) {
            Set<String> tags = e.getTags();
            if (cs.requireNoTags && !tags.isEmpty()) return false;
            if (cs.requireAnyTag && tags.isEmpty()) return false;
            String[] reqs = cs.requiredTagsArr;
            if (reqs.length > 0) {
                if (tags.size() < reqs.length) return false;
                for (int i = 0; i < reqs.length; i++) {
                    if (!tags.contains(reqs[i])) return false;
                }
            }
            String[] excs = cs.excludedTagsArr;
            if (excs.length > 0 && !tags.isEmpty()) {
                for (int i = 0; i < excs.length; i++) {
                    if (tags.contains(excs[i])) return false;
                }
            }
        }

        // 6. Team & display name string checks
        if (cs.hasPositiveTeam || cs.requireAnyTeam || cs.excludedTeamsArr.length > 0) {
            //? if <1.21.5 {
            //if (!(e instanceof LivingEntity)) return false;
            //? }
            PlayerTeam team = e.getTeam();
            String tname = team == null ? "" : team.getName();
            if (cs.hasPositiveTeam && !tname.equals(cs.positiveTeam)) return false;
            if (cs.requireAnyTeam && tname.isEmpty()) return false;
            String[] exTeams = cs.excludedTeamsArr;
            for (int i = 0; i < exTeams.length; i++) {
                if (tname.equals(exTeams[i])) return false;
            }
        }
        if (cs.hasPositiveName || cs.excludedNamesArr.length > 0) {
            String ename = e.getName().getString();
            if (cs.hasPositiveName && !ename.equals(cs.positiveName)) return false;
            String[] exNames = cs.excludedNamesArr;
            for (int i = 0; i < exNames.length; i++) {
                if (ename.equals(exNames[i])) return false;
            }
        }

        // 7. Scoreboard (using hoisted Objective[] + entity-first PlayerScores fast path), NBT, and predicate checks
        if (cs.scoreFilterObjs.length > 0) {
            ScoreRange[] ranges = cs.scoreFilterRanges;
            if (hoistedObjs != null) {
                if (sb instanceof TrackableScoreboard tsb) {
                    TrackablePlayerScores ps = ScoreRuntimeOps.resolveEntityPlayerScores(sb, tsb, e);
                    if (ps == null) return false;
                    Reference2ObjectOpenHashMap<Objective, Score> scores = ps.mcfjit$getScores();
                    for (int i = 0; i < hoistedObjs.length; i++) {
                        Score s = scores.get(hoistedObjs[i]);
                        if (s == null || !ranges[i].matches(s.value())) return false;
                    }
                } else {
                    for (int i = 0; i < hoistedObjs.length; i++) {
                        ReadOnlyScoreInfo info = sb.getPlayerScoreInfo(e, hoistedObjs[i]);
                        if (info == null || !ranges[i].matches(info.value())) return false;
                    }
                }
            } else {
                ServerScoreboard curSb = sb != null ? sb : (level != null ? level.getScoreboard() : null);
                if (curSb == null) return false;
                String[] objs = cs.scoreFilterObjs;
                if (curSb instanceof TrackableScoreboard tsb) {
                    TrackablePlayerScores ps = ScoreRuntimeOps.resolveEntityPlayerScores(curSb, tsb, e);
                    if (ps == null) return false;
                    Reference2ObjectOpenHashMap<Objective, Score> scores = ps.mcfjit$getScores();
                    for (int i = 0; i < objs.length; i++) {
                        Objective obj = ScoreRuntimeOps.getObjectiveCached(level, curSb, objs[i]);
                        if (obj == null) return false;
                        Score s = scores.get(obj);
                        if (s == null || !ranges[i].matches(s.value())) return false;
                    }
                } else {
                    for (int i = 0; i < objs.length; i++) {
                        Objective obj = ScoreRuntimeOps.getObjectiveCached(level, curSb, objs[i]);
                        if (obj == null) return false;
                        ReadOnlyScoreInfo info = curSb.getPlayerScoreInfo(e, obj);
                        if (info == null || !ranges[i].matches(info.value())) return false;
                    }
                }
            }
        }
        FastNbtFilter[] nbtArr = cs.nbtFiltersArr;
        if (nbtArr.length > 0) {
            for (int i = 0; i < nbtArr.length; i++) {
                FastNbtFilter f = nbtArr[i];
                boolean hit = f.predicate().test(e);
                if (f.negated() ? hit : !hit) return false;
            }
        }
        PredicateRuntimeBridge.SelectorPredicateFilter[] predArr = cs.predicateFiltersArr;
        if (predArr.length > 0) {
            for (int i = 0; i < predArr.length; i++) {
                if (!PredicateRuntimeBridge.testSelectorPredicate(level, e, predArr[i])) {
                    return false;
                }
            }
        }
        return true;
    }

    private static List<Entity> finalizeSelection(
            ArrayList<Entity> matched,
            SelectorPlan plan,
            int limit,
            double x, double y, double z
    ) {
        int size = matched.size();
        if (size == 0 || limit <= 0) return List.of();
        if (size == 1) return matched;

        switch (plan.sort()) {
            case ARBITRARY -> {
                if (size > limit) {
                    matched.subList(limit, size).clear();
                }
                return matched;
            }
            case RANDOM -> {
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                int k = Math.min(limit, size);
                int swaps = (k == size) ? (size - 1) : k;
                for (int i = 0; i < swaps; i++) {
                    int j = i + rnd.nextInt(size - i);
                    if (j != i) {
                        Entity tmp = matched.get(i);
                        matched.set(i, matched.get(j));
                        matched.set(j, tmp);
                    }
                }
                if (size > k) {
                    matched.subList(k, size).clear();
                }
                return matched;
            }
            case NEAREST, FURTHEST -> {
                boolean nearest = (plan.sort() == SelectorPlan.SelectorSort.NEAREST);
                if (limit <= 32 && limit < (size >>> 2)) {
                    selectTopKByDistance(matched, limit, x, y, z, nearest);
                } else {
                    sortAndTruncateByDistance(matched, limit, x, y, z, nearest);
                }
                return matched;
            }
        }
        return matched;
    }

    private static void selectTopKByDistance(
            ArrayList<Entity> matched,
            int k,
            double x, double y, double z,
            boolean nearest
    ) {
        int size = matched.size();
        Entity[] topE = new Entity[k];
        double[] topD = new double[k];
        int filled = 0;
        for (int i = 0; i < size; i++) {
            Entity e = matched.get(i);
            double d = e.distanceToSqr(x, y, z);
            if (filled < k) {
                int p = filled++;
                if (nearest) {
                    while (p > 0 && d < topD[p - 1]) {
                        topE[p] = topE[p - 1];
                        topD[p] = topD[p - 1];
                        p--;
                    }
                } else {
                    while (p > 0 && d > topD[p - 1]) {
                        topE[p] = topE[p - 1];
                        topD[p] = topD[p - 1];
                        p--;
                    }
                }
                topE[p] = e;
                topD[p] = d;
            } else if (nearest ? (d < topD[k - 1]) : (d > topD[k - 1])) {
                int p = k - 1;
                if (nearest) {
                    while (p > 0 && d < topD[p - 1]) {
                        topE[p] = topE[p - 1];
                        topD[p] = topD[p - 1];
                        p--;
                    }
                } else {
                    while (p > 0 && d > topD[p - 1]) {
                        topE[p] = topE[p - 1];
                        topD[p] = topD[p - 1];
                        p--;
                    }
                }
                topE[p] = e;
                topD[p] = d;
            }
        }
        for (int i = 0; i < k; i++) {
            matched.set(i, topE[i]);
        }
        if (size > k) {
            matched.subList(k, size).clear();
        }
    }

    private static void sortAndTruncateByDistance(
            ArrayList<Entity> matched,
            int limit,
            double x, double y, double z,
            boolean nearest
    ) {
        int size = matched.size();
        double[] dists = new double[size];
        if (size <= 16) {
            for (int i = 0; i < size; i++) {
                dists[i] = matched.get(i).distanceToSqr(x, y, z);
            }
            for (int i = 1; i < size; i++) {
                Entity ke = matched.get(i);
                double kd = dists[i];
                int j = i - 1;
                if (nearest) {
                    while (j >= 0 && kd < dists[j]) {
                        matched.set(j + 1, matched.get(j));
                        dists[j + 1] = dists[j];
                        j--;
                    }
                } else {
                    while (j >= 0 && kd > dists[j]) {
                        matched.set(j + 1, matched.get(j));
                        dists[j + 1] = dists[j];
                        j--;
                    }
                }
                matched.set(j + 1, ke);
                dists[j + 1] = kd;
            }
            if (size > limit) {
                matched.subList(limit, size).clear();
            }
            return;
        }

        Entity[] es = new Entity[size];
        for (int i = 0; i < size; i++) {
            Entity e = matched.get(i);
            es[i] = e;
            dists[i] = e.distanceToSqr(x, y, z);
        }
        Entity[] srcE = es.clone();
        double[] srcD = dists.clone();
        mergeSortByDist(srcE, srcD, es, dists, 0, size, nearest);
        int keep = Math.min(limit, size);
        for (int i = 0; i < keep; i++) {
            matched.set(i, es[i]);
        }
        if (size > keep) {
            matched.subList(keep, size).clear();
        }
    }

    private static void mergeSortByDist(
            Entity[] srcE, double[] srcD,
            Entity[] dstE, double[] dstD,
            int low, int high,
            boolean nearest
    ) {
        int len = high - low;
        if (len <= 16) {
            for (int i = low + 1; i < high; i++) {
                Entity ke = dstE[i];
                double kd = dstD[i];
                int j = i - 1;
                if (nearest) {
                    while (j >= low && kd < dstD[j]) {
                        dstE[j + 1] = dstE[j];
                        dstD[j + 1] = dstD[j];
                        j--;
                    }
                } else {
                    while (j >= low && kd > dstD[j]) {
                        dstE[j + 1] = dstE[j];
                        dstD[j + 1] = dstD[j];
                        j--;
                    }
                }
                dstE[j + 1] = ke;
                dstD[j + 1] = kd;
            }
            return;
        }
        int mid = (low + high) >>> 1;
        mergeSortByDist(dstE, dstD, srcE, srcD, low, mid, nearest);
        mergeSortByDist(dstE, dstD, srcE, srcD, mid, high, nearest);

        if (nearest ? (srcD[mid - 1] <= srcD[mid]) : (srcD[mid - 1] >= srcD[mid])) {
            System.arraycopy(srcE, low, dstE, low, len);
            System.arraycopy(srcD, low, dstD, low, len);
            return;
        }

        int p = low, q = mid;
        for (int out = low; out < high; out++) {
            if (q >= high || (p < mid && (nearest ? (srcD[p] <= srcD[q]) : (srcD[p] >= srcD[q])))) {
                dstE[out] = srcE[p];
                dstD[out] = srcD[p];
                p++;
            } else {
                dstE[out] = srcE[q];
                dstD[out] = srcD[q];
                q++;
            }
        }
    }

    public static boolean hasAnyEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        CompiledSelector cs = resolveCompiledSelector(level, selectorPlanObj);
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath) {
            return !selectEntitiesCompiled(level, exec, x, y, z, cs, false).isEmpty();
        }
        if (cs.effectiveLimit == 0 || cs.impossibleDistance) return false;
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        return switch (plan.base()) {
            case SELF -> exec != null && (!cs.worldLimited || exec.level() == level)
                    && matchesFast(level, exec, ox, oy, oz, cs);
            case NAMED_ENTITY -> findByNameOrUuid(level, plan.namedTarget()) != null;
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                if (players.isEmpty()) yield false;
                ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                if (hoistedObjs == null) yield false;
                for (int i = 0, n = players.size(); i < n; i++) {
                    if (matchesFast(level, players.get(i), ox, oy, oz, cs, sb, hoistedObjs)) yield true;
                }
                yield false;
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                    Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                    if (hoistedObjs == null) yield false;
                    yield countMatchingEntitiesInLevel(
                            level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, 1) > 0;
                }
                ServerScoreboard baseSb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
                boolean hasScoreFilters = cs.scoreFilterObjs.length > 0;
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    ServerScoreboard curSb = hasScoreFilters ? searchLevel.getScoreboard() : null;
                    Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
                    if (curObjs == null) continue;
                    if (countMatchingEntitiesInLevel(
                            searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, 1) > 0) {
                        yield true;
                    }
                }
                yield false;
            }
        };
    }

    public static int countEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        CompiledSelector cs = resolveCompiledSelector(level, selectorPlanObj);
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath) {
            return selectEntitiesCompiled(level, exec, x, y, z, cs, false).size();
        }
        int cap = cs.effectiveLimit;
        if (cap == 0 || cs.impossibleDistance) return 0;
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        return switch (plan.base()) {
            case SELF -> (exec != null && (!cs.worldLimited || exec.level() == level)
                    && matchesFast(level, exec, ox, oy, oz, cs)) ? 1 : 0;
            case NAMED_ENTITY -> findByNameOrUuid(level, plan.namedTarget()) != null ? 1 : 0;
            case ALL_PLAYERS, NEAREST_PLAYER, RANDOM_PLAYER -> {
                List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                        ? level.players()
                        : level.getServer().getPlayerList().getPlayers();
                if (players.isEmpty()) yield 0;
                ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                if (hoistedObjs == null) yield 0;
                int count = 0;
                for (int i = 0, n = players.size(); i < n; i++) {
                    if (matchesFast(level, players.get(i), ox, oy, oz, cs, sb, hoistedObjs)) {
                        if (++count >= cap) yield cap;
                    }
                }
                yield count;
            }
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                if (cs.worldLimited || level.getServer() == null) {
                    ServerScoreboard sb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                    Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                    if (hoistedObjs == null) yield 0;
                    yield countMatchingEntitiesInLevel(
                            level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, cap);
                }
                ServerScoreboard baseSb = cs.scoreFilterObjs.length > 0 ? level.getScoreboard() : null;
                Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
                boolean hasScoreFilters = cs.scoreFilterObjs.length > 0;
                int total = 0;
                for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                    ServerScoreboard curSb = hasScoreFilters ? searchLevel.getScoreboard() : null;
                    Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
                    if (curObjs == null) continue;
                    total += countMatchingEntitiesInLevel(
                            searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, cap - total);
                    if (total >= cap) yield cap;
                }
                yield total;
            }
        };
    }

    public static Entity selectSingleEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        return selectSingleEntityCompiled(level, exec, x, y, z, resolveCompiledSelector(level, selectorPlanObj));
    }

    static Entity selectSingleEntityCompiled(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            CompiledSelector cs
    ) {
        if (cs.fastPath) {
            double ox = cs.hasSelX ? cs.selX : x;
            double oy = cs.hasSelY ? cs.selY : y;
            double oz = cs.hasSelZ ? cs.selZ : z;
            return selectSingleFast(level, exec, ox, oy, oz, cs);
        }
        List<Entity> list = selectEntitiesCompiled(level, exec, x, y, z, cs, false);
        return list.isEmpty() ? null : list.get(0);
    }

    @SuppressWarnings("unchecked")
    public static Entity resolveEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object entityRefObj,
            Object[] macroArgs,
            Object paramNamesObj
    ) {
        return resolveEntityRefObj(entityRefObj, level, exec, x, y, z, macroArgs, (List<String>) paramNamesObj);
    }

    static Entity resolveEntityRefObj(
            Object entityRefObj,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (entityRefObj instanceof LinkedSingleSelectorRef linked) {
            return selectSingleEntityCompiled(level, exec, x, y, z, linked.compiled());
        }
        if (entityRefObj instanceof EntityRef ref) {
            return resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        }
        return null;
    }

    static List<Entity> resolveEntitiesObj(
            Object entityRefObj,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        if (entityRefObj instanceof LinkedSingleSelectorRef linked) {
            return selectEntitiesCompiled(level, exec, x, y, z, linked.compiled(), true);
        }
        if (entityRefObj instanceof EntityRef ref) {
            return resolveEntities(ref, level, exec, x, y, z, macroArgs, paramNames);
        }
        return List.of();
    }

    static Entity resolveEntityRef(
            EntityRef ref,
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object[] macroArgs,
            List<String> paramNames
    ) {
        return switch (ref) {
            case EntityRef.Self ignored -> exec;
            case EntityRef.EntityLocal ignored -> exec;
            case EntityRef.SingleSelector ss -> selectSingleEntity(level, exec, x, y, z, ss.selector());
            case EntityRef.MacroEntity me -> resolveMacroSingleEntityObj(
                    level, exec, x, y, z, resolveMacroEntityArgRaw(me, macroArgs, paramNames));
        };
    }

    static List<Entity> resolveEntities(
            EntityRef ref, ServerLevel level, Entity exec,
            double x, double y, double z, Object[] macroArgs, List<String> paramNames
    ) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            return exec == null ? List.of() : List.of(exec);
        }
        if (ref instanceof EntityRef.SingleSelector ss) {
            return selectEntitiesTyped(level, exec, x, y, z, ss.selector(), true);
        }
        if (ref instanceof EntityRef.MacroEntity me) {
            return resolveMacroEntitiesObj(level, exec, x, y, z, resolveMacroEntityArgRaw(me, macroArgs, paramNames));
        }
        Entity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        return e == null ? List.of() : List.of(e);
    }

    private static Object resolveMacroEntityArgRaw(
            EntityRef.MacroEntity me, Object[] macroArgs, List<String> paramNames
    ) {
        int idx = paramNames != null ? paramNames.indexOf(me.paramName()) : -1;
        if (macroArgs == null || idx < 0 || idx >= macroArgs.length) {
            return null;
        }
        return macroArgs[idx];
    }

    private static Entity resolveMacroSingleEntityObj(
            ServerLevel level, Entity exec, double x, double y, double z, Object rawArg
    ) {
        if (rawArg == null) return null;
        if (rawArg instanceof Entity || rawArg instanceof EntitySelector
                || rawArg instanceof DynamicSelectorSpec || rawArg instanceof SelectorPlan
                || rawArg instanceof EntityRef) {
            return resolveSingleEntityDyn(level, exec, x, y, z, rawArg);
        }
        return resolveMacroSingleEntity(level, exec, x, y, z, NbtRuntimeOps.stringifyMacroArg(rawArg));
    }

    private static List<Entity> resolveMacroEntitiesObj(
            ServerLevel level, Entity exec, double x, double y, double z, Object rawArg
    ) {
        if (rawArg == null) return List.of();
        if (rawArg instanceof Entity || rawArg instanceof EntitySelector
                || rawArg instanceof DynamicSelectorSpec || rawArg instanceof SelectorPlan
                || rawArg instanceof EntityRef) {
            return selectEntitiesDynTyped(level, exec, x, y, z, rawArg, true);
        }
        return resolveMacroEntities(level, exec, x, y, z, NbtRuntimeOps.stringifyMacroArg(rawArg));
    }

    private static String resolveMacroEntityTarget(
            EntityRef.MacroEntity me, Object[] macroArgs, List<String> paramNames
    ) {
        int idx = paramNames != null ? paramNames.indexOf(me.paramName()) : -1;
        if (macroArgs == null || idx < 0 || idx >= macroArgs.length || macroArgs[idx] == null) {
            return null;
        }
        return NbtRuntimeOps.stringifyMacroArg(macroArgs[idx]);
    }

    private static Entity resolveMacroSingleEntity(
            ServerLevel level, Entity exec, double x, double y, double z, String targetName
    ) {
        if (targetName == null || targetName.isEmpty()) return null;
        if ("@s".equals(targetName)) return exec;
        if (targetName.startsWith("@")) {
            for (int i = 0; i < targetName.length(); i++) {
                char c = targetName.charAt(i);
                if (c == '\n' || c == '\r' || c == '\0') return null;
            }
            try {
                StringReader reader = new StringReader(targetName);
                EntitySelector es = new EntitySelectorParser(reader, true).parse();
                if (reader.canRead() || es.getMaxResults() > 1) return null;
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        null, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                return found.size() == 1 ? found.get(0) : null;
            } catch (Exception ignored) {
                return null;
            }
        }
        return findByNameOrUuid(level, targetName);
    }

    private static List<Entity> resolveMacroEntities(
            ServerLevel level, Entity exec, double x, double y, double z, String targetName
    ) {
        if (targetName == null || targetName.isEmpty()) return List.of();
        if (targetName.startsWith("@")) {
            for (int i = 0; i < targetName.length(); i++) {
                char c = targetName.charAt(i);
                if (c == '\n' || c == '\r' || c == '\0') return List.of();
            }
            try {
                StringReader reader = new StringReader(targetName);
                EntitySelector es = new EntitySelectorParser(reader, true).parse();
                if (reader.canRead()) return List.of();
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        null, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                return found.isEmpty() ? List.of() : new ArrayList<>(found);
            } catch (Exception ignored) {
                return List.of();
            }
        }
        Entity e = findByNameOrUuid(level, targetName);
        return e == null ? List.of() : List.of(e);
    }

    static Entity findByNameOrUuid(ServerLevel level, String nameOrUuid) {
        return findByNameOrUuid(level, null, 0.0, 0.0, 0.0, nameOrUuid);
    }

    static Entity findByNameOrUuid(ServerLevel level, Entity exec, double x, double y, double z, String nameOrUuid) {
        if (nameOrUuid == null || nameOrUuid.isEmpty()) return null;
        if ("@s".equals(nameOrUuid)) return exec;
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        // Fast path: check uuidParse cache BEFORE scanning control chars.
        // Any cached present UUID is already validated and cannot contain control chars or whitespace.
        Optional<UUID> cachedUuid = caches.uuidParse.get(nameOrUuid);
        if (cachedUuid != null && cachedUuid.isPresent()) {
            return lookupEntityByUuid(level, cachedUuid.get());
        }
        // Fail-closed control-char guard on cache miss or cached Optional.empty()
        // BEFORE parsing UUID, looking up players, or parsing selectors.
        for (int i = 0; i < nameOrUuid.length(); i++) {
            char c = nameOrUuid.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') return null;
        }
        if (cachedUuid == null && nameOrUuid.indexOf('-') > 0) {
            Optional<UUID> optUuid = caches.uuidParse.computeIfAbsent(nameOrUuid, s -> {
                try {
                    return Optional.of(UUID.fromString(s));
                } catch (IllegalArgumentException e) {
                    return Optional.empty();
                }
            });
            if (optUuid != null && optUuid.isPresent()) {
                return lookupEntityByUuid(level, optUuid.get());
            }
        }
        if (level != null && level.getServer() != null && level.getServer().getPlayerList() != null) {
            ServerPlayer player = level.getServer().getPlayerList().getPlayerByName(nameOrUuid);
            if (player != null) return player;
        }
        if (level != null && nameOrUuid.startsWith("@")) {
            try {
                StringReader reader = new StringReader(nameOrUuid);
                EntitySelector es = new EntitySelectorParser(reader, true).parse();
                if (reader.canRead()) return null;
                CommandSourceStack css = CommandDispatchRuntimeOps.materializeSource(
                        null, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
                List<? extends Entity> found = es.findEntities(css);
                return found.isEmpty() ? null : found.get(0);
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static Entity lookupEntityByUuid(ServerLevel level, UUID uuid) {
        if (level == null || uuid == null) return null;
        Entity e = level.getEntity(uuid);
        if (e != null) return e;
        if (level.getServer() != null) {
            for (ServerLevel other : level.getServer().getAllLevels()) {
                if (other != level) {
                    e = other.getEntity(uuid);
                    if (e != null) return e;
                }
            }
        }
        return null;
    }

    @SuppressWarnings("rawtypes")
    public static List resolveEntityRelation(
            ServerLevel level,
            Entity exec,
            Object relationObj,
            boolean snapshot
    ) {
        if (exec == null) return List.of();
        EntityRelation rel = (EntityRelation) relationObj;
        return switch (rel) {
            case PASSENGERS -> {
                List<Entity> ps = exec.getPassengers();
                if (ps.isEmpty()) yield List.of();
                yield snapshot ? new ArrayList<>(ps) : ps;
            }
            case VEHICLE -> {
                Entity v = exec.getVehicle();
                yield v == null ? List.of() : List.of(v);
            }
            case CONTROLLER -> {
                Entity c = exec.getControllingPassenger();
                yield c == null ? List.of() : List.of(c);
            }
            case OWNER -> {
                Entity o = (exec instanceof OwnableEntity oe) ? oe.getOwner() : null;
                yield o == null ? List.of() : List.of(o);
            }
            case ORIGIN -> {
                Entity o = (exec instanceof TraceableEntity te) ? te.getOwner() : null;
                yield o == null ? List.of() : List.of(o);
            }
            case ATTACKER -> {
                Entity a = (exec instanceof Attackable at) ? at.getLastAttacker() : null;
                yield a == null ? List.of() : List.of(a);
            }
            case TARGET -> {
                Entity t = (exec instanceof Targeting tg) ? tg.getTarget() : null;
                yield t == null ? List.of() : List.of(t);
            }
            case LEASHER -> {
                Entity l = (exec instanceof Leashable le) ? le.getLeashHolder() : null;
                yield l == null ? List.of() : List.of(l);
            }
        };
    }

    // === PHASE 4 DOMAIN 3: DYNAMIC SELECTOR SSA MICRO-OPS & ENTITYINDEX BUCKETS ===

    /**
     * Pure persistent clause builder backing {@link com.mcfjit.ir.model.OpRegistry#SELECTOR_WITH_CLAUSE}.
     * Chains dynamic clauses onto a link-time compiled {@link CompiledSelector}, {@link SelectorPlan},
     * or prior {@link DynamicSelectorSpec} with zero {@code Object[]} allocation.
     */
    public static Object selectorWithClause(Object baseObj, int clauseKind, Object value, boolean negated) {
        return DynamicSelectorSpec.withClause(baseObj, clauseKind, value, negated);
    }

    /**
     * Evaluates a dynamic selector ({@link DynamicSelectorSpec}, {@link EntitySelector}, {@link SelectorPlan},
     * {@link EntityRef}, {@link Entity}, or {@code String}) directly through {@link EntityIndexAccess}
     * dynamic bucket intersection and spatial AABB pruning.
     */
    public static Object selectEntitiesDyn(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorSpecObj,
            boolean snapshot
    ) {
        return selectEntitiesDynTyped(level, exec, x, y, z, selectorSpecObj, snapshot);
    }

    static List<Entity> selectEntitiesDynTyped(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorSpecObj,
            boolean snapshot
    ) {
        if (level == null || selectorSpecObj == null) return List.of();
        if (selectorSpecObj instanceof Entity e) {
            return e.isRemoved() ? List.of() : List.of(e);
        }
        if (selectorSpecObj instanceof EntityRef || selectorSpecObj instanceof LinkedSingleSelectorRef) {
            return resolveEntitiesObj(selectorSpecObj, level, exec, x, y, z, null, List.of());
        }
        CompiledSelector cs = resolveDynamicCompiledSelector(level, selectorSpecObj);
        if (cs == null) return List.of();
        return selectEntitiesCompiled(level, exec, x, y, z, cs, snapshot);
    }

    /**
     * O(1) short-circuiting existence check via {@link EntityIndexAccess} dynamic bucket intersection
     * (used by {@code execute if/unless entity @e[tag=$(t), distance=..$(r)]}).
     */
    public static boolean hasAnyEntityDyn(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorSpecObj
    ) {
        if (level == null || selectorSpecObj == null) return false;
        if (selectorSpecObj instanceof Entity e) {
            return !e.isRemoved();
        }
        if (selectorSpecObj instanceof EntityRef.Self || selectorSpecObj instanceof EntityRef.EntityLocal) {
            return exec != null && !exec.isRemoved();
        }
        if (selectorSpecObj instanceof LinkedSingleSelectorRef linked) {
            return hasAnyEntity(level, exec, x, y, z, linked.compiled());
        }
        if (selectorSpecObj instanceof EntityRef.SingleSelector ss) {
            return hasAnyEntity(level, exec, x, y, z, ss.selector());
        }
        CompiledSelector cs = resolveDynamicCompiledSelector(level, selectorSpecObj);
        if (cs == null) return false;
        return hasAnyEntity(level, exec, x, y, z, cs);
    }

    /**
     * Indexed match count via {@link EntityIndexAccess} dynamic bucket intersection
     * (used when {@code execute store result ... if entity <dynSel>} observes the exact count).
     */
    public static int countEntitiesDyn(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorSpecObj
    ) {
        if (level == null || selectorSpecObj == null) return 0;
        if (selectorSpecObj instanceof Entity e) {
            return e.isRemoved() ? 0 : 1;
        }
        if (selectorSpecObj instanceof EntityRef.Self || selectorSpecObj instanceof EntityRef.EntityLocal) {
            return (exec != null && !exec.isRemoved()) ? 1 : 0;
        }
        if (selectorSpecObj instanceof LinkedSingleSelectorRef linked) {
            return countEntities(level, exec, x, y, z, linked.compiled());
        }
        if (selectorSpecObj instanceof EntityRef.SingleSelector ss) {
            return countEntities(level, exec, x, y, z, ss.selector());
        }
        CompiledSelector cs = resolveDynamicCompiledSelector(level, selectorSpecObj);
        if (cs == null) return 0;
        return countEntities(level, exec, x, y, z, cs);
    }

    /**
     * Resolves a single {@link Entity} from any dynamic selector / target representation with exact
     * Vanilla single-entity semantics (returns {@code null} on 0 or &gt;1 matches).
     */
    static Entity resolveSingleEntityDyn(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object targetObj
    ) {
        if (level == null || targetObj == null) return null;
        if (targetObj instanceof Entity e) {
            return e.isRemoved() ? null : e;
        }
        if (targetObj instanceof EntityRef.Self || targetObj instanceof EntityRef.EntityLocal) {
            return exec;
        }
        if (targetObj instanceof LinkedSingleSelectorRef linked) {
            return selectSingleFromCompiledStrict(level, exec, x, y, z, linked.compiled());
        }
        if (targetObj instanceof EntityRef.SingleSelector ss) {
            return selectSingleFromCompiledStrict(level, exec, x, y, z, compileSelector(level, ss.selector()));
        }
        if (targetObj instanceof EntityRef ref) {
            return resolveEntityRef(ref, level, exec, x, y, z, null, List.of());
        }
        CompiledSelector cs = resolveDynamicCompiledSelector(level, targetObj);
        if (cs == null) return null;
        return selectSingleFromCompiledStrict(level, exec, x, y, z, cs);
    }

    private static Entity selectSingleFromCompiledStrict(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            CompiledSelector cs
    ) {
        if (cs.effectiveLimit == 1
                || cs.plan.base() == SelectorPlan.SelectorBase.SELF
                || cs.plan.base() == SelectorPlan.SelectorBase.NAMED_ENTITY) {
            return selectSingleEntityCompiled(level, exec, x, y, z, cs);
        }
        List<Entity> found = selectEntitiesCompiled(level, exec, x, y, z, cs, false);
        return found.size() == 1 ? found.get(0) : null;
    }

    private static CompiledSelector resolveDynamicCompiledSelector(ServerLevel level, Object specObj) {
        if (specObj instanceof CompiledSelector cs) return cs;
        if (specObj instanceof SelectorPlan plan) return compileSelector(level, plan);
        if (specObj instanceof DynamicSelectorSpec spec) return compileDynamicSpec(level, spec);
        if (specObj instanceof EntitySelector es) {
            if (es instanceof RawSelectorAccess rsa) {
                String raw = rsa.mcfjit$getRawSelector();
                if (raw != null && !raw.isEmpty()) {
                    try {
                        return compileSelector(level, SelectorPlan.parse(raw));
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            return wrapVanillaSelector(es, "@e");
        }
        if (specObj instanceof String s) {
            if (s.isEmpty()) return null;
            if ("@s".equals(s)) return compileSelector(level, SelectorPlan.SELF);
            for (int i = 0, n = s.length(); i < n; i++) {
                char c = s.charAt(i);
                if (c == '\n' || c == '\r' || c == '\0') return null;
            }
            if (s.startsWith("@")) {
                try {
                    StringReader reader = new StringReader(s);
                    EntitySelector es = new EntitySelectorParser(reader, true).parse();
                    if (reader.canRead()) return null;
                    try {
                        SelectorPlan plan = SelectorPlan.parse(s);
                        return buildCompiledSelector(ServerRuntimeCaches.forLevel(level), plan);
                    } catch (RuntimeException ignored) {
                        return wrapVanillaSelector(es, s);
                    }
                } catch (Exception ignored) {
                    return null;
                }
            }
            try {
                return buildCompiledSelector(ServerRuntimeCaches.forLevel(level), SelectorPlan.parse(s));
            } catch (RuntimeException ignored) {
                return null;
            }
        }
        return null;
    }

    private static CompiledSelector wrapVanillaSelector(EntitySelector es, String rawText) {
        SelectorPlan fallbackPlan;
        try {
            fallbackPlan = SelectorPlan.parse(rawText);
        } catch (RuntimeException ignored) {
            fallbackPlan = SelectorPlan.parse("@e");
        }
        return new CompiledSelector(fallbackPlan, false, es.isWorldLimited(), null, List.of(),
                List.of(), List.of(), false, false,
                false, null, List.of(),
                false, 0xF,
                false, null, false, List.of(),
                false, 0f, 0f, false, 0f, 0f,
                false, 0, false, 0, false, 0,
                false, 0, 0, 0, 0, 0, 0,
                List.of(), List.of(), es);
    }

    /**
     * Overlays dynamic clauses directly onto a pre-compiled static base {@link CompiledSelector}
     * without formatting/re-parsing selector text so dynamic {@code tag=$(t)}, {@code type=$(type)},
     * and {@code distance=..$(r)} execute directly on {@link EntityIndexAccess} dynamic buckets
     * and spatial AABB pruning.
     */
    static CompiledSelector compileDynamicSpec(ServerLevel level, DynamicSelectorSpec spec) {
        ServerRuntimeCaches caches = ServerRuntimeCaches.forLevel(level);
        CompiledSelector baseCs;
        if (spec.rawBase() instanceof CompiledSelector cs) {
            baseCs = cs;
        } else if (spec.basePlan() != null) {
            baseCs = compileSelector(caches, spec.basePlan());
        } else if (spec.rawBase() instanceof SelectorPlan sp) {
            baseCs = compileSelector(caches, sp);
        } else if (spec.rawBase() != null) {
            baseCs = resolveDynamicCompiledSelector(level, spec.rawBase());
        } else {
            baseCs = compileSelector(caches, SelectorPlan.parse("@e"));
        }
        if (baseCs == null) return null;
        if (!spec.hasClauses()) return baseCs;

        if (!baseCs.fastPath) {
            return compileDynamicSpecVanillaFallback(caches, baseCs, spec);
        }

        SelectorPlan basePlan = baseCs.plan;
        EntityType<?> positiveType = baseCs.positiveType;
        boolean hasPositiveType = positiveType != null;
        List<EntityType<?>> excludedTypes = baseCs.excludedTypes;
        List<TagKey<EntityType<?>>> positiveTypeTags = baseCs.positiveTypeTags;
        List<TagKey<EntityType<?>>> excludedTypeTags = baseCs.excludedTypeTags;
        Set<String> reqTags = null;
        Set<String> excTags = null;
        boolean requireNoTags = baseCs.requireNoTags;
        boolean requireAnyTag = baseCs.requireAnyTag;
        boolean hasPositiveName = baseCs.hasPositiveName;
        String positiveName = baseCs.positiveName;
        List<String> excludedNames = baseCs.excludedNames;
        Double minDist = basePlan.minDistance();
        Double maxDist = basePlan.maxDistance();
        boolean hasDist = (minDist != null || maxDist != null);
        Integer limit = basePlan.limit();
        Map<String, ScoreRange> scores = null;
        List<FastNbtFilter> nbtFilters = baseCs.nbtFilters;
        int extraFlags = basePlan.extraFilterFlags();
        boolean worldLimited = baseCs.worldLimited;
        String entityTypeName = basePlan.entityType();
        boolean entityTypeNegated = basePlan.entityTypeNegated();

        List<DynamicSelectorSpec.Clause> clauses = spec.clauses();
        for (int i = 0; i < clauses.size(); i++) {
            DynamicSelectorSpec.Clause c = clauses.get(i);
            switch (c.kind()) {
                case DynamicSelectorSpec.CLAUSE_TAG -> {
                    if (c.value() == null) return null;
                    String tag = String.valueOf(c.value());
                    if (tag.isEmpty()) {
                        if (c.negated()) requireAnyTag = true;
                        else requireNoTags = true;
                        extraFlags |= SelectorPlan.FILTER_ANY_TAG;
                    } else if (c.negated()) {
                        if (excTags == null) excTags = new LinkedHashSet<>(basePlan.excludedTags());
                        excTags.add(tag);
                    } else {
                        if (reqTags == null) reqTags = new LinkedHashSet<>(basePlan.requiredTags());
                        reqTags.add(tag);
                    }
                }
                case DynamicSelectorSpec.CLAUSE_DISTANCE_RANGE -> {
                    if (hasDist) return null;
                    Double lo;
                    Double hi;
                    if (c.value() instanceof DoubleRange dr) {
                        lo = dr.min();
                        hi = dr.max();
                    } else if (c.value() instanceof MinMaxBounds.Doubles dbls) {
                        lo = dbls.min().orElse(null);
                        hi = dbls.max().orElse(null);
                    } else {
                        return null;
                    }
                    if ((lo == null && hi == null)
                            || (lo != null && (lo < 0.0 || !Double.isFinite(lo)))
                            || (hi != null && (hi < 0.0 || !Double.isFinite(hi)))
                            || (lo != null && hi != null && lo > hi)) {
                        return null;
                    }
                    minDist = lo;
                    maxDist = hi;
                    hasDist = true;
                    worldLimited = true;
                }
                case DynamicSelectorSpec.CLAUSE_TYPE -> {
                    if (basePlan.base() == SelectorPlan.SelectorBase.ALL_PLAYERS
                            || basePlan.base() == SelectorPlan.SelectorBase.NEAREST_PLAYER
                            || basePlan.base() == SelectorPlan.SelectorBase.RANDOM_PLAYER) {
                        return null;
                    }
                    String rawType = extractRawTypeString(c.value());
                    if (rawType == null || rawType.isEmpty()) return null;
                    if (rawType.startsWith("#")) {
                        if (hasPositiveType) return null;
                        var tid = caches.parseMcIdCached(rawType.substring(1).trim());
                        if (tid == null) return null;
                        TagKey<EntityType<?>> tk = TagKey.create(Registries.ENTITY_TYPE, tid);
                        if (c.negated()) {
                            if (excludedTypeTags == baseCs.excludedTypeTags) excludedTypeTags = new ArrayList<>(baseCs.excludedTypeTags);
                            excludedTypeTags.add(tk);
                        } else {
                            if (positiveTypeTags == baseCs.positiveTypeTags) positiveTypeTags = new ArrayList<>(baseCs.positiveTypeTags);
                            positiveTypeTags.add(tk);
                        }
                    } else if (c.negated()) {
                        if (hasPositiveType) return null;
                        String norm = SelectorPlan.normalizeEntityType(rawType);
                        var tid = caches.parseMcIdCached(norm);
                        EntityType<?> et = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                        if (et == null) return null;
                        if (excludedTypes == baseCs.excludedTypes) excludedTypes = new ArrayList<>(baseCs.excludedTypes);
                        excludedTypes.add(et);
                    } else {
                        if (hasPositiveType || !excludedTypes.isEmpty()
                                || !positiveTypeTags.isEmpty() || !excludedTypeTags.isEmpty()) {
                            return null;
                        }
                        String norm = SelectorPlan.normalizeEntityType(rawType);
                        var tid = caches.parseMcIdCached(norm);
                        EntityType<?> et = tid != null ? BuiltInRegistries.ENTITY_TYPE.getOptional(tid).orElse(null) : null;
                        if (et == null) return null;
                        hasPositiveType = true;
                        positiveType = et;
                        entityTypeName = norm;
                        entityTypeNegated = false;
                    }
                }
                case DynamicSelectorSpec.CLAUSE_NAME -> {
                    if (c.value() == null) return null;
                    String name = String.valueOf(c.value());
                    if (c.negated()) {
                        if (hasPositiveName) return null;
                        if (excludedNames == baseCs.excludedNames) excludedNames = new ArrayList<>(baseCs.excludedNames);
                        excludedNames.add(name);
                    } else {
                        if (hasPositiveName || !excludedNames.isEmpty()) return null;
                        hasPositiveName = true;
                        positiveName = name;
                    }
                }
                case DynamicSelectorSpec.CLAUSE_LIMIT -> {
                    if (!(c.value() instanceof Number num)) return null;
                    int lim = num.intValue();
                    if (lim < 1) return null;
                    limit = lim;
                }
                case DynamicSelectorSpec.CLAUSE_NBT -> {
                    FastNbtFilter f = compileDynamicNbtClause(c.value(), c.negated());
                    if (f == null) return null;
                    if (nbtFilters == baseCs.nbtFilters) nbtFilters = new ArrayList<>(baseCs.nbtFilters);
                    nbtFilters.add(f);
                    extraFlags |= SelectorPlan.FILTER_NBT;
                }
                case DynamicSelectorSpec.CLAUSE_SCORE_RANGE -> {
                    if (!(c.value() instanceof DynamicSelectorSpec.ScoreClause sc)) return null;
                    if (scores == null) scores = new LinkedHashMap<>(basePlan.scoreFilters());
                    scores.put(sc.objective(), sc.range());
                }
                case DynamicSelectorSpec.CLAUSE_RAW_TEXT -> {
                    return compileDynamicSpecVanillaFallback(caches, baseCs, spec);
                }
                default -> {
                    return null;
                }
            }
        }

        SelectorPlan mergedPlan = new SelectorPlan(
                basePlan.base(),
                entityTypeName,
                entityTypeNegated,
                reqTags != null ? reqTags : basePlan.requiredTags(),
                excTags != null ? excTags : basePlan.excludedTags(),
                minDist,
                maxDist,
                limit,
                basePlan.sort(),
                scores != null ? scores : basePlan.scoreFilters(),
                basePlan.namedTarget(),
                basePlan.rawSelector(),
                extraFlags
        );
        return new CompiledSelector(
                mergedPlan, true, worldLimited,
                positiveType, excludedTypes,
                positiveTypeTags, excludedTypeTags,
                requireNoTags, requireAnyTag,
                hasPositiveName, positiveName, excludedNames,
                baseCs.hasGamemodeFilter, baseCs.gamemodeAllowedMask,
                baseCs.hasPositiveTeam, baseCs.positiveTeam, baseCs.requireAnyTeam, baseCs.excludedTeams,
                baseCs.hasRotX, baseCs.rotXMin, baseCs.rotXMax,
                baseCs.hasRotY, baseCs.rotYMin, baseCs.rotYMax,
                baseCs.hasSelX, baseCs.selX, baseCs.hasSelY, baseCs.selY, baseCs.hasSelZ, baseCs.selZ,
                baseCs.hasDeltaBox, baseCs.boxMinX, baseCs.boxMinY, baseCs.boxMinZ,
                baseCs.boxMaxX, baseCs.boxMaxY, baseCs.boxMaxZ,
                nbtFilters, baseCs.predicateFilters, null);
    }

    private static CompiledSelector compileDynamicSpecVanillaFallback(
            ServerRuntimeCaches caches,
            CompiledSelector baseCs,
            DynamicSelectorSpec spec
    ) {
        DynamicSelectorSpec planSpec = spec.basePlan() != null
                ? spec
                : rebindToBasePlan(baseCs.plan, spec);
        SelectorPlan merged = planSpec.toSelectorPlanOrNull();
        if (merged == null) return null;
        return buildCompiledSelector(caches, merged);
    }

    private static DynamicSelectorSpec rebindToBasePlan(SelectorPlan basePlan, DynamicSelectorSpec spec) {
        DynamicSelectorSpec cur = DynamicSelectorSpec.fromBase(basePlan);
        for (DynamicSelectorSpec.Clause c : spec.clauses()) {
            cur = DynamicSelectorSpec.withClause(cur, c.kind(), c.value(), c.negated());
        }
        return cur;
    }

    private static String extractRawTypeString(Object val) {
        if (val == null) return null;
        if (val instanceof ResourceId rid) return rid.toString();
        if (val instanceof McArgUnpacker.ResourceRef ref) {
            return ref.isTag() ? ("#" + ref.id()) : ref.id().toString();
        }
        if (val instanceof String s) return s;
        return val.toString();
    }

    private static FastNbtFilter compileDynamicNbtClause(Object val, boolean negated) {
        if (val == null) return null;
        if (val instanceof CompoundTag ct) {
            return compileFastNbtFilterFromCompound(ct, negated);
        }
        if (val instanceof NbtValue.NbtCompound nc) {
            Tag mcTag = NbtRuntimeOps.irNbtToMcTag(nc);
            return (mcTag instanceof CompoundTag ct) ? compileFastNbtFilterFromCompound(ct, negated) : null;
        }
        if (val instanceof String s) {
            return tryCompileFastNbtFilter(negated ? ("!" + s) : s);
        }
        return null;
    }
}
