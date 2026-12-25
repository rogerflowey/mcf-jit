package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.EntityRef;
import com.mcfjit.ir.model.EntityRelation;
import com.mcfjit.ir.model.Expr;
import com.mcfjit.ir.model.ScoreRange;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.ir.model.StateLoc;
import com.mcfjit.runtime.HolderBucketIndex;
import com.mcfjit.turbo.TurboConfig;
import com.mcfjit.turbo.TurboServerAccess;
import com.mcfjit.turbo.api.DirectSpatialEntityAccess;
import com.mcfjit.turbo.api.EntityIndexAccess;
import com.mcfjit.turbo.api.EntityIndexRegistry;
import com.mcfjit.turbo.entity.ObservingTagSet;
import com.mcfjit.turbo.entity.ServerLevelEntityIndex;
import com.mojang.brigadier.StringReader;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import net.minecraft.commands.CommandResultCallback;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.arguments.selector.EntitySelector;
import net.minecraft.commands.arguments.selector.EntitySelectorParser;
import net.minecraft.core.Holder;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.*;
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.entity.EntitySection;
import net.minecraft.world.level.entity.EntityTypeTest;
import net.minecraft.world.phys.AABB;
import it.unimi.dsi.fastutil.objects.Reference2ObjectOpenHashMap;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.PlayerTeam;
import net.minecraft.world.scores.ReadOnlyScoreInfo;
import net.minecraft.world.scores.Score;
import org.jetbrains.annotations.Nullable;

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
    private static final PredicateRuntimeBridge.SelectorPredicateFilter[] EMPTY_PRED_FILTERS =
            new PredicateRuntimeBridge.SelectorPredicateFilter[0];
    @SuppressWarnings("unchecked")
    private static final TagKey<EntityType<?>>[] EMPTY_TYPE_TAGS = new TagKey[0];

    private static final int MODE_COLLECT = 0;
    private static final int MODE_TOPK = 1;
    private static final int MODE_COUNT = 2;
    private static final int MODE_SINGLE = 3;

    /**
     * Exact binary floating-point epsilon (1/16 block) added to {@code distance=..R} spatial AABB
     * synthesis so strict {@link AABB#intersects} includes zero-width {@code Marker}s and entities
     * standing on the exact boundary {@code dist == R} (including {@code distance=..0}).
     */
    private static final double DIST_AABB_EPS = 0.0625;

    /** Maximum section volume eligible for direct flat {@code EntitySectionStorage} spatial iteration. */
    static final long DIRECT_SPATIAL_MAX_SECTION_VOLUME = 256L;

    /** Maximum {@code limit=K} eligible for streaming bounded Top-K selection on {@code sort=nearest/furthest}. */
    static final int TOP_K_MAX_LIMIT = 64;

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

    private static final ThreadLocal<MutableCssView> TL_SELECTOR_CSS_VIEW =
            ThreadLocal.withInitial(MutableCssView::new);
    private static final ThreadLocal<Entity[]> TL_SINGLE_OUT =
            ThreadLocal.withInitial(() -> new Entity[1]);

    static void clearThreadLocals() {
        TL_SELECTOR_CSS_VIEW.remove();
        TL_SINGLE_OUT.remove();
    }

    /**
     * Evaluates a black-box Vanilla {@link EntitySelector#findEntities} via a thread-local
     * {@link MutableCssView} scrubbed in {@code finally} (zero {@code CommandSourceStack} /
     * {@code Vec2} / {@code displayName} allocation; reentrancy-safe via {@link MutableCssView#isFrozen()}).
     */
    static List<? extends Entity> findEntitiesWithView(
            EntitySelector selector,
            ServerLevel level,
            Entity exec,
            double x, double y, double z
    ) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        MutableCssView view = TL_SELECTOR_CSS_VIEW.get();
        if (view.isFrozen()) {
            MutableCssView nested = new MutableCssView();
            nested.update(null, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
            nested.freeze();
            try {
                return selector.findEntities(nested);
            } finally {
                nested.scrub();
            }
        }
        view.update(null, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
        view.freeze();
        try {
            return selector.findEntities(view);
        } finally {
            view.scrub();
        }
    }

    static Entity findSingleEntityWithView(
            EntitySelector selector,
            CommandSourceStack ambientBase,
            ServerLevel level,
            Entity exec,
            double x, double y, double z
    ) throws com.mojang.brigadier.exceptions.CommandSyntaxException {
        MutableCssView view = TL_SELECTOR_CSS_VIEW.get();
        if (view.isFrozen()) {
            MutableCssView nested = new MutableCssView();
            nested.update(ambientBase, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
            nested.freeze();
            try {
                return selector.findSingleEntity(nested);
            } finally {
                nested.scrub();
            }
        }
        view.update(ambientBase, level, exec, x, y, z, 0f, 0f, 0, CommandResultCallback.EMPTY);
        view.freeze();
        try {
            return selector.findSingleEntity(view);
        } finally {
            view.scrub();
        }
    }

    /** Link-time bound {@link com.mcfjit.ir.model.ScoreHolder.Selected} stored directly in hidden-class {@code classData}. */
    record LinkedSelectedScoreHolder(CompiledSelector compiled) {}

    /**
     * Link-time bound {@link ScoreSlot} with optional precompiled {@link CompiledSelector} and an
     * atomic immutable generation-validated {@link ScoreRuntimeOps.ObjectiveBinding} snapshot for
     * lock-free zero-hash {@code scoreOpComplex}.
     */
    static final class LinkedScoreSlot {
        private final ScoreSlot raw;
        private final CompiledSelector compiled;
        volatile ScoreRuntimeOps.ObjectiveBinding binding;

        LinkedScoreSlot(ScoreSlot raw, CompiledSelector compiled) {
            this.raw = raw;
            this.compiled = compiled;
        }

        ScoreSlot raw() {
            return raw;
        }

        CompiledSelector compiled() {
            return compiled;
        }
    }

    /** Link-time bound {@link Expr.Load} wrapping a {@link StateLoc.Score}. */
    record LinkedScoreLoadExpr(Expr.Load raw, LinkedScoreSlot slot) {}

    /** Link-time bound {@link EntityRef.SingleSelector} stored directly in hidden-class {@code classData}. */
    record LinkedSingleSelectorRef(CompiledSelector compiled) {}

    static final int SKIP_NONE = 0;
    static final int SKIP_POSITIVE_TYPE = 1 << 0;
    static final int SKIP_ALL_TAGS = 1 << 1;
    static final int SKIP_REQUIRED_TAGS = 1 << 2;
    static final int SKIP_POSITIVE_TYPE_TAGS = 1 << 3;
    static final int SKIP_DELTA_BOX = 1 << 4;

    private static int tagDriveSkipFlags(CompiledSelector cs) {
        if (cs.singleRequiredTagOnly) return SKIP_ALL_TAGS;
        if (!cs.requireNoTags && cs.requiredTagsArr.length == 1) return SKIP_REQUIRED_TAGS;
        return SKIP_NONE;
    }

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
        final boolean hasLevelFilter;
        final int levelMin;
        final int levelMax;
        final boolean hasPositiveTeam;
        final String positiveTeam;
        final boolean requireAnyTeam;
        final List<String> excludedTeams;
        final boolean hasTeamFilter;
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
        final List<SelectorCompiler.FastNbtFilter> nbtFilters;
        final List<PredicateRuntimeBridge.SelectorPredicateFilter> predicateFilters;
        final EntitySelector vanillaSelector;
        // Pre-flattened primitive & array fields for zero-allocation hot matching
        final EntityType<?>[] excludedTypesArr;
        final TagKey<EntityType<?>>[] positiveTypeTagsArr;
        final TagKey<EntityType<?>>[] excludedTypeTagsArr;
        final String[] requiredTagsArr;
        final String[] excludedTagsArr;
        final boolean hasTagFilters;
        final boolean singleRequiredTagOnly;
        final String[] excludedNamesArr;
        final String[] excludedTeamsArr;
        final String[] scoreFilterObjs;
        final ScoreRange[] scoreFilterRanges;
        final SelectorCompiler.FastNbtFilter[] nbtFiltersArr;
        final PredicateRuntimeBridge.SelectorPredicateFilter[] predicateFiltersArr;
        final boolean hasMinDist;
        final double minDistSq;
        final boolean hasMaxDist;
        final double maxDist;
        final double maxDistSq;
        final boolean impossibleDistance;
        final boolean hasSpatialBounds;
        final int effectiveLimit;
        final boolean requiresAlive;
        final boolean playersOnly;
        final boolean canMatchDragonPart;
        final boolean hasHolderReverseFilter;
        final boolean simpleSpatialTagOnly;
        final Predicate<EntityType<?>> typeExcludedPredicate = this::isTypeExcluded;
        private volatile EntityType<?>[] primaryTypeTagMembers;
        private record ResolvedObjCache(ServerScoreboard scoreboard, long objGen, Objective[] objectives) {}
        private volatile ResolvedObjCache cachedResolvedObjs;
        static final class LevelBinding {
            final ServerLevel level;
            final ServerLevelEntityIndex index;
            final int tagRegistryGen;
            @Nullable final TagMaskCache tagMask;
            @Nullable final ServerLevelEntityIndex.TypeEntry positiveTypeEntry;
            final int absentTypeEpoch;
            @Nullable final ServerLevelEntityIndex.TagBucket[] requiredTagBuckets;
            final int absentTagEpoch;

            LevelBinding(
                    ServerLevel level,
                    ServerLevelEntityIndex index,
                    int tagRegistryGen,
                    @Nullable TagMaskCache tagMask,
                    @Nullable ServerLevelEntityIndex.TypeEntry positiveTypeEntry,
                    int absentTypeEpoch,
                    @Nullable ServerLevelEntityIndex.TagBucket[] requiredTagBuckets,
                    int absentTagEpoch
            ) {
                this.level = level;
                this.index = index;
                this.tagRegistryGen = tagRegistryGen;
                this.tagMask = tagMask;
                this.positiveTypeEntry = positiveTypeEntry;
                this.absentTypeEpoch = absentTypeEpoch;
                this.requiredTagBuckets = requiredTagBuckets;
                this.absentTagEpoch = absentTagEpoch;
            }
        }
        private volatile LevelBinding cachedLevelBinding;
        static final class TagMaskCache {
            final ServerLevel level;
            final ServerLevelEntityIndex index;
            final int registryGen;
            final long req0, req1, req2, req3;
            final long exc0, exc1, exc2, exc3;
            final int[] extraReqIds;
            final int[] extraExcIds;
            final String[] fallbackReq;
            final String[] fallbackExc;
            final boolean impossible;
            final boolean emptyNoop;

            TagMaskCache(
                    ServerLevel level, ServerLevelEntityIndex index, int registryGen,
                    long req0, long req1, long req2, long req3,
                    long exc0, long exc1, long exc2, long exc3,
                    int[] extraReqIds, int[] extraExcIds,
                    String[] fallbackReq, String[] fallbackExc,
                    boolean impossible, boolean emptyNoop
            ) {
                this.level = level;
                this.index = index;
                this.registryGen = registryGen;
                this.req0 = req0;
                this.req1 = req1;
                this.req2 = req2;
                this.req3 = req3;
                this.exc0 = exc0;
                this.exc1 = exc1;
                this.exc2 = exc2;
                this.exc3 = exc3;
                this.extraReqIds = extraReqIds;
                this.extraExcIds = extraExcIds;
                this.fallbackReq = fallbackReq;
                this.fallbackExc = fallbackExc;
                this.impossible = impossible;
                this.emptyNoop = emptyNoop;
            }
        }
        private volatile TagMaskCache cachedTagMask;

        TagMaskCache resolveTagMask(ServerLevel level) {
            if (level == null) return null;
            TagMaskCache cached = this.cachedTagMask;
            if (cached != null && cached.level == level && cached.registryGen == cached.index.tagRegistryGeneration()) {
                return cached;
            }
            EntityIndexAccess idx = EntityIndexRegistry.get(level);
            if (!(idx instanceof ServerLevelEntityIndex sIdx) || !sIdx.isActive()) {
                return null;
            }
            int gen = sIdx.tagRegistryGeneration();
            boolean capReached = sIdx.hasTagIdCapReached();
            long req0 = 0L, req1 = 0L, req2 = 0L, req3 = 0L;
            long exc0 = 0L, exc1 = 0L, exc2 = 0L, exc3 = 0L;
            List<Integer> extraReq = null, extraExc = null;
            List<String> fbReq = null, fbExc = null;
            boolean impossible = false;
            String[] reqs = this.requiredTagsArr;
            for (int i = 0; i < reqs.length; i++) {
                String t = reqs[i];
                int id = sIdx.getTagId(t);
                if (id < 0) {
                    if (!capReached) {
                        impossible = true;
                        break;
                    }
                    if (fbReq == null) fbReq = new ArrayList<>(2);
                    fbReq.add(t);
                } else if (id < 128) {
                    if (id < 64) req0 |= (1L << id);
                    else req1 |= (1L << (id - 64));
                } else if (id < 256) {
                    if (id < 192) req2 |= (1L << (id - 128));
                    else req3 |= (1L << (id - 192));
                } else {
                    if (extraReq == null) extraReq = new ArrayList<>(2);
                    extraReq.add(id);
                }
            }
            if (!impossible) {
                String[] excs = this.excludedTagsArr;
                for (int i = 0; i < excs.length; i++) {
                    String t = excs[i];
                    int id = sIdx.getTagId(t);
                    if (id < 0) {
                        if (capReached) {
                            if (fbExc == null) fbExc = new ArrayList<>(2);
                            fbExc.add(t);
                        }
                        // Otherwise no entity in this level has ever carried t since clear().
                    } else if (id < 128) {
                        if (id < 64) exc0 |= (1L << id);
                        else exc1 |= (1L << (id - 64));
                    } else if (id < 256) {
                        if (id < 192) exc2 |= (1L << (id - 128));
                        else exc3 |= (1L << (id - 192));
                    } else {
                        if (extraExc == null) extraExc = new ArrayList<>(2);
                        extraExc.add(id);
                    }
                }
            }
            int[] exReqArr = extraReq == null ? null : extraReq.stream().mapToInt(Integer::intValue).toArray();
            int[] exExcArr = extraExc == null ? null : extraExc.stream().mapToInt(Integer::intValue).toArray();
            String[] fbReqArr = fbReq == null ? null : fbReq.toArray(EMPTY_STRINGS);
            String[] fbExcArr = fbExc == null ? null : fbExc.toArray(EMPTY_STRINGS);
            boolean emptyNoop = !impossible && !requireNoTags && !requireAnyTag
                    && (req0 | req1 | req2 | req3 | exc0 | exc1 | exc2 | exc3) == 0L
                    && exReqArr == null && exExcArr == null && fbReqArr == null && fbExcArr == null;
            TagMaskCache built = new TagMaskCache(
                    level, sIdx, gen, req0, req1, req2, req3, exc0, exc1, exc2, exc3,
                    exReqArr, exExcArr, fbReqArr, fbExcArr, impossible, emptyNoop);
            this.cachedTagMask = built;
            return built;
        }

        /**
         * Resolves and caches an epoch-bound per-level bundle containing the resolved
         * {@link TagMaskCache} plus direct {@link ServerLevelEntityIndex.TypeEntry} and
         * {@link ServerLevelEntityIndex.TagBucket} handles, eliminating per-call
         * {@code HashMap.get} + {@code String.equals} and {@code IdentityHashMap.get} probes.
         */
        LevelBinding resolveLevelBinding(ServerLevel level, ServerLevelEntityIndex sIdx) {
            LevelBinding b = this.cachedLevelBinding;
            int curTagGen = this.hasTagFilters ? sIdx.tagRegistryGeneration() : 0;
            if (b != null && b.level == level && b.index == sIdx
                    && (!this.hasTagFilters || b.tagRegistryGen == curTagGen)) {
                boolean valid = true;
                if (this.positiveType != null) {
                    if (b.positiveTypeEntry != null) {
                        if (b.positiveTypeEntry.isDetached()) {
                            valid = false;
                        }
                    } else if (b.absentTypeEpoch != sIdx.bucketInsertEpoch()) {
                        valid = false;
                    }
                }
                if (valid && this.requiredTagsArr.length > 0) {
                    ServerLevelEntityIndex.TagBucket[] tbs = b.requiredTagBuckets;
                    if (tbs == null || tbs.length != this.requiredTagsArr.length) {
                        valid = false;
                    } else {
                        int curInsertEpoch = -1;
                        for (int i = 0; i < tbs.length; i++) {
                            ServerLevelEntityIndex.TagBucket tb = tbs[i];
                            if (tb != null) {
                                if (tb.isDetached()) {
                                    valid = false;
                                    break;
                                }
                            } else {
                                if (curInsertEpoch < 0) curInsertEpoch = sIdx.bucketInsertEpoch();
                                if (b.absentTagEpoch != curInsertEpoch) {
                                    valid = false;
                                    break;
                                }
                            }
                        }
                    }
                }
                if (valid) {
                    return b;
                }
            }
            int insertEpoch = sIdx.bucketInsertEpoch();
            TagMaskCache tm = this.hasTagFilters ? resolveTagMask(level) : null;
            ServerLevelEntityIndex.TypeEntry te =
                    this.positiveType != null ? sIdx.getTypeEntryHandle(this.positiveType) : null;
            ServerLevelEntityIndex.TagBucket[] tbs = null;
            if (this.requiredTagsArr.length > 0) {
                tbs = new ServerLevelEntityIndex.TagBucket[this.requiredTagsArr.length];
                for (int i = 0; i < this.requiredTagsArr.length; i++) {
                    tbs[i] = sIdx.getTagBucketHandle(this.requiredTagsArr[i]);
                }
            }
            LevelBinding rebuilt = new LevelBinding(
                    level, sIdx, curTagGen, tm, te, insertEpoch, tbs, insertEpoch);
            this.cachedLevelBinding = rebuilt;
            return rebuilt;
        }

        @SuppressWarnings("unchecked")
        CompiledSelector(SelectorPlan plan, boolean fastPath, boolean worldLimited,
                         EntityType<?> positiveType, List<EntityType<?>> excludedTypes,
                         List<TagKey<EntityType<?>>> positiveTypeTags,
                         List<TagKey<EntityType<?>>> excludedTypeTags,
                         boolean requireNoTags, boolean requireAnyTag,
                         boolean hasPositiveName, String positiveName, List<String> excludedNames,
                         boolean hasGamemodeFilter, int gamemodeAllowedMask,
                         boolean hasLevelFilter, int levelMin, int levelMax,
                         boolean hasPositiveTeam, String positiveTeam, boolean requireAnyTeam, List<String> excludedTeams,
                         boolean hasRotX, float rotXMin, float rotXMax,
                         boolean hasRotY, float rotYMin, float rotYMax,
                         boolean hasSelX, double selX, boolean hasSelY, double selY, boolean hasSelZ, double selZ,
                         boolean hasDeltaBox, double boxMinX, double boxMinY, double boxMinZ,
                         double boxMaxX, double boxMaxY, double boxMaxZ,
                         List<SelectorCompiler.FastNbtFilter> nbtFilters,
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
            this.hasLevelFilter = hasLevelFilter;
            this.levelMin = levelMin;
            this.levelMax = levelMax;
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
            this.singleRequiredTagOnly = !requireNoTags && !requireAnyTag
                    && this.requiredTagsArr.length == 1 && this.excludedTagsArr.length == 0;

            this.excludedNamesArr = excludedNames.isEmpty()
                    ? EMPTY_STRINGS
                    : excludedNames.toArray(EMPTY_STRINGS);
            this.excludedTeamsArr = excludedTeams.isEmpty()
                    ? EMPTY_STRINGS
                    : excludedTeams.toArray(EMPTY_STRINGS);
            this.hasTeamFilter = hasPositiveTeam || requireAnyTeam || this.excludedTeamsArr.length > 0;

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
                    ? SelectorCompiler.EMPTY_NBT_FILTERS
                    : nbtFilters.toArray(SelectorCompiler.EMPTY_NBT_FILTERS);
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
            SelectorPlan.SelectorBase base = plan.base();
            this.requiresAlive = base == SelectorPlan.SelectorBase.ALL_ENTITIES
                    || base == SelectorPlan.SelectorBase.NEAREST_ENTITY;
            this.playersOnly = base == SelectorPlan.SelectorBase.ALL_PLAYERS
                    || base == SelectorPlan.SelectorBase.NEAREST_PLAYER
                    || base == SelectorPlan.SelectorBase.RANDOM_PLAYER
                    || (this.requiresAlive && (hasGamemodeFilter || hasLevelFilter || positiveType == EntityType.PLAYER));
            this.canMatchDragonPart = fastPath
                    && this.hasSpatialBounds
                    && !this.playersOnly
                    && this.requiresAlive
                    && (positiveType == null || positiveType == EntityType.ENDER_DRAGON)
                    && ((this.excludedTypesArr.length == 0 && this.excludedTypeTagsArr.length == 0)
                        || !isTypeExcluded(EntityType.ENDER_DRAGON));
            this.hasHolderReverseFilter = this.scoreFilterObjs.length > 0
                    || (hasPositiveTeam && !positiveTeam.isEmpty());
            this.simpleSpatialTagOnly = fastPath
                    && this.excludedTypesArr.length == 0
                    && !hasGamemodeFilter
                    && !hasLevelFilter
                    && !hasDeltaBox
                    && !hasRotX && !hasRotY
                    && this.positiveTypeTagsArr.length == 0
                    && this.excludedTypeTagsArr.length == 0
                    && !requireNoTags && !requireAnyTag
                    && this.scoreFilterObjs.length == 0
                    && !this.hasTeamFilter
                    && !hasPositiveName && this.excludedNamesArr.length == 0
                    && this.nbtFiltersArr.length == 0
                    && this.predicateFiltersArr.length == 0;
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
        return caches.selectors.computeIfAbsent(plan, p -> SelectorCompiler.buildCompiledSelector(caches, p));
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
        if (entry instanceof ScoreSlot slot
                && slot.holder() instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            return new LinkedScoreSlot(slot, compileSelector(caches, sel.selector()));
        }
        if (entry instanceof Expr.Load ld
                && ld.loc() instanceof StateLoc.Score sr
                && sr.slot().holder() instanceof com.mcfjit.ir.model.ScoreHolder.Selected sel) {
            return new LinkedScoreLoadExpr(ld, new LinkedScoreSlot(sr.slot(), compileSelector(caches, sel.selector())));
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

    static Predicate<Entity> compileFastNbtPredicate(String snbt) {
        return SelectorCompiler.compileFastNbtPredicate(snbt);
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
     * Resolves all required score filter {@link Objective}s once before scanning entities,
     * draining any active Shadow Spill Frame on {@code sb} once upfront and caching resolved
     * objectives on {@link CompiledSelector} keyed by {@code (scoreboard, objectiveGeneration)}.
     * Returns {@link #NO_OBJECTIVES} when no score filters exist, a non-empty array when all exist,
     * or {@code null} when any required objective is missing (allowing immediate empty short-circuit).
     */
    private static Objective[] resolveScoreObjectives(ServerLevel level, ServerScoreboard sb, CompiledSelector cs) {
        String[] objs = cs.scoreFilterObjs;
        int n = objs.length;
        if (n == 0) return NO_OBJECTIVES;
        if (sb == null) return null;
        if (sb instanceof CachedServerScoreboard csb) {
            long objGen = csb.mcfjit$getObjectiveGeneration();
            CompiledSelector.ResolvedObjCache cached = cs.cachedResolvedObjs;
            if (cached != null && cached.scoreboard() == sb && cached.objGen() == objGen) {
                return cached.objectives();
            }
            Objective[] resolved = new Objective[n];
            for (int i = 0; i < n; i++) {
                Objective obj = ScoreRuntimeOps.getObjectiveCached(level, sb, objs[i]);
                if (obj == null) {
                    cs.cachedResolvedObjs = new CompiledSelector.ResolvedObjCache(sb, objGen, null);
                    return null;
                }
                resolved[i] = obj;
            }
            cs.cachedResolvedObjs = new CompiledSelector.ResolvedObjCache(sb, objGen, resolved);
            return resolved;
        }
        Objective[] resolved = new Objective[n];
        for (int i = 0; i < n; i++) {
            Objective obj = ScoreRuntimeOps.getObjectiveCached(level, sb, objs[i]);
            if (obj == null) return null;
            resolved[i] = obj;
        }
        return resolved;
    }

    /**
     * Returns {@code entity}'s {@link PlayerTeam} via the O(1) {@code teamGeneration}-validated
     * cache on {@link Entity} for standard entity classes, falling back cleanly to
     * {@link Entity#getTeam()} for {@code TamableAnimal} or modded overrides.
     */
    static PlayerTeam getEntityTeamFast(ServerLevel level, ServerScoreboard sb, Entity e) {
        if (!ServerLevelEntityIndex.overridesGetTeam(e.getClass())
                && !ServerLevelEntityIndex.overridesNonPlayerScoreboardName(e.getClass())
                && e instanceof CachedScoreEntity cse) {
            ServerScoreboard board = sb != null ? sb : (level != null ? level.getScoreboard() : null);
            if (board instanceof TrackableScoreboard tsb) {
                long gen = tsb.mcfjit$getTeamGeneration();
                if (gen != 0L) {
                    if (cse.mcfjit$getCachedTeamGen() == gen) {
                        return cse.mcfjit$getCachedTeam();
                    }
                    PlayerTeam t = board.getPlayersTeam(e.getScoreboardName());
                    cse.mcfjit$setCachedTeam(t, gen);
                    return t;
                }
            }
        }
        return e.getTeam();
    }

    /**
     * Evaluates {@code [scores]} and positive {@code [team=X]} reverse-index candidates once per
     * level query. Returns:
     * <ul>
     *   <li>{@link HolderBucketIndex#EMPTY} when proven empty in O(1) (caller MUST return empty!)</li>
     *   <li>a non-empty {@link HolderBucketIndex} (the smallest reverse-index driver) with its
     *       upper-bound candidate count stored in {@code estAndKind[0]} and team-flag in {@code estAndKind[1]}</li>
     *   <li>{@code null} when no reverse-index driver is available for this query</li>
     * </ul>
     */
    private static HolderBucketIndex probeHolderReverseIndex(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            int[] estAndKind
    ) {
        HolderBucketIndex bestBucket = null;
        int bestEst = Integer.MAX_VALUE;
        int bestIsTeam = 0;
        int playerCount = -1;
        int customNameSize = idx != null ? idx.customScoreboardNameEntities().size() : -1;

        if (hoistedObjs != null && hoistedObjs.length > 0 && sb instanceof TrackableScoreboard tsb) {
            for (int i = 0; i < hoistedObjs.length; i++) {
                HolderBucketIndex ohi = tsb.mcfjit$getObjectiveHolderIndex(hoistedObjs[i]);
                if (ohi == null) continue;
                if (ohi.isEmpty()) {
                    return HolderBucketIndex.EMPTY;
                }
                int uuidCnt = ohi.entityUuidCount();
                if (!ohi.hasNonUuid()) {
                    if (uuidCnt < bestEst) {
                        bestEst = uuidCnt;
                        bestBucket = ohi;
                        bestIsTeam = 0;
                    }
                } else if (idx != null) {
                    if (playerCount < 0) playerCount = searchLevel.players().size();
                    int est = uuidCnt + playerCount + customNameSize;
                    if (est == 0) {
                        return HolderBucketIndex.EMPTY;
                    }
                    if (est < bestEst) {
                        bestEst = est;
                        bestBucket = ohi;
                        bestIsTeam = 0;
                    }
                }
            }
        }

        if (cs.hasPositiveTeam && !cs.positiveTeam.isEmpty() && sb != null) {
            PlayerTeam targetTeam = sb.getPlayerTeam(cs.positiveTeam);
            if (targetTeam == null) {
                return HolderBucketIndex.EMPTY;
            }
            if (sb instanceof TrackableScoreboard tsb && idx != null) {
                HolderBucketIndex tmi = tsb.mcfjit$getTeamMemberIndex(targetTeam);
                if (tmi != null) {
                    int customTeamSize = idx.customTeamEntities().size();
                    int uuidCnt = tmi.entityUuidCount();
                    int nonUuidPart = 0;
                    if (tmi.hasNonUuid()) {
                        if (playerCount < 0) playerCount = searchLevel.players().size();
                        nonUuidPart = playerCount + customNameSize;
                    }
                    int est = uuidCnt + nonUuidPart + customTeamSize;
                    if (est == 0) {
                        return HolderBucketIndex.EMPTY;
                    }
                    if (est < bestEst) {
                        bestEst = est;
                        bestBucket = tmi;
                        bestIsTeam = 1;
                    }
                }
            }
        }

        if (bestBucket != null) {
            estAndKind[0] = bestEst;
            estAndKind[1] = bestIsTeam;
        }
        return bestBucket;
    }

    private static boolean shouldDriveFromHolderBucket(
            HolderBucketIndex holderBucket,
            int holderEst,
            int indexBucketSize,
            int trackedCount,
            boolean hasSpatial,
            long sectionVolume,
            long spanX,
            boolean arbitraryOrderNeeded,
            EntityIndexAccess idx
    ) {
        if (holderBucket == null) return false;
        if (arbitraryOrderNeeded && idx == null && holderEst > 1) return false;
        if (holderEst >= indexBucketSize) return false;
        if (trackedCount >= 0) {
            if (holderEst >= trackedCount) return false;
        } else if (holderEst > 256) {
            return false;
        }
        if (hasSpatial && shouldPreferSpatialOverBucket(holderEst, sectionVolume, spanX, true, trackedCount)) {
            return false;
        }
        return true;
    }

    private static final class HolderDriveAcc {
        final int mode;
        final EntityIndexAccess idx;
        final SelectorCollectors.LazyEntityList out;
        final SelectorCollectors.TopKCollector topK;
        final SelectorCollectors.SingleEntityStream stream;
        final int cap;
        final boolean needOrder;
        int found;
        Entity firstMatch;
        ArrayList<Entity> orderedMatches;
        long minOrderSeq = Long.MAX_VALUE;

        HolderDriveAcc(
                int mode,
                EntityIndexAccess idx,
                SelectorCollectors.LazyEntityList out,
                SelectorCollectors.TopKCollector topK,
                SelectorCollectors.SingleEntityStream stream,
                int cap,
                boolean needOrder
        ) {
            this.mode = mode;
            this.idx = idx;
            this.out = out;
            this.topK = topK;
            this.stream = stream;
            this.cap = cap;
            this.needOrder = needOrder;
        }

        boolean accept(Entity e) {
            return switch (mode) {
                case MODE_COLLECT -> {
                    if (!needOrder) {
                        out.add(e);
                        yield out.size() >= cap;
                    }
                    if (firstMatch == null) {
                        firstMatch = e;
                    } else {
                        if (orderedMatches == null) {
                            orderedMatches = new ArrayList<>(8);
                            orderedMatches.add(firstMatch);
                        }
                        orderedMatches.add(e);
                    }
                    yield false;
                }
                case MODE_TOPK -> {
                    topK.offer(e);
                    yield false;
                }
                case MODE_COUNT -> ++found >= cap;
                case MODE_SINGLE -> {
                    if (needOrder) {
                        long seq = idx.trackingOrder(e);
                        if (firstMatch == null || seq < minOrderSeq) {
                            firstMatch = e;
                            minOrderSeq = seq;
                        }
                        yield false;
                    }
                    yield stream.offer(e);
                }
                default -> false;
            };
        }
    }

    /**
     * Unified reverse-index holder driver for Collect / TopK / Count / Single, scanning UUID
     * holders, online players, custom-scoreboard-name entities, and custom-team entities while
     * preserving exact Vanilla {@code onTrackingStart} order for {@code sort=arbitrary}.
     * Returns {@code -1} ONLY if a mocked stub {@code ServerLevel} throws NPE on {@code getEntity(UUID)};
     * otherwise returns {@code found} for {@link #MODE_COUNT} or {@code 0} for other modes.
     */
    private static int tryDriveFromHolderBucket(
            int mode,
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            HolderBucketIndex bucket,
            boolean isTeamDriver,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream stream,
            int cap
    ) {
        int remaining = 0;
        if (mode == MODE_COLLECT) {
            remaining = cap - out.size();
            if (remaining <= 0) return 0;
        }
        boolean needOrder = (mode == MODE_COLLECT || mode == MODE_SINGLE)
                && cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY
                && idx != null;
        if (mode == MODE_TOPK) {
            topK.setUnorderedIndex(idx);
        }

        HolderDriveAcc acc = new HolderDriveAcc(mode, idx, out, topK, stream, cap, needOrder);
        boolean stubLevel = searchLevel.getClass() != ServerLevel.class;
        boolean hasNonUuid = bucket.hasNonUuid();
        boolean reqAlive = cs.requiresAlive;

        Set<UUID> uuids = bucket.entityUuids();
        if (uuids != null && !uuids.isEmpty()) {
            boolean probedStub = !stubLevel;
            for (UUID uuid : uuids) {
                Entity e;
                if (!probedStub) {
                    try {
                        e = searchLevel.getEntity(uuid);
                    } catch (NullPointerException npe) {
                        if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                        return -1;
                    }
                    probedStub = true;
                } else {
                    e = searchLevel.getEntity(uuid);
                }
                if (e == null) continue;
                if (hasNonUuid
                        && (e instanceof ServerPlayer
                                || (idx != null && ServerLevelEntityIndex.overridesNonPlayerScoreboardName(e.getClass())))) {
                    continue;
                }
                if ((!reqAlive || e.isAlive()) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (acc.accept(e)) {
                        if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                        return mode == MODE_COUNT ? acc.found : 0;
                    }
                }
            }
        }

        if (hasNonUuid) {
            List<ServerPlayer> players = searchLevel.players();
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                String pName = p.getScoreboardName();
                if (!bucket.containsNonUuid(pName) && !bucket.containsEntityUuid(p.getUUID())) continue;
                if ((!reqAlive || p.isAlive()) && matchesFast(searchLevel, p, x, y, z, cs, sb, hoistedObjs)) {
                    if (acc.accept(p)) {
                        if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                        return mode == MODE_COUNT ? acc.found : 0;
                    }
                }
            }
            if (idx != null) {
                Collection<Entity> customNames = idx.customScoreboardNameEntities();
                if (!customNames.isEmpty()) {
                    for (Entity e : customNames) {
                        if ((!reqAlive || e.isAlive()) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                            if (acc.accept(e)) {
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                return mode == MODE_COUNT ? acc.found : 0;
                            }
                        }
                    }
                }
            }
        }

        if (isTeamDriver && idx != null) {
            Collection<Entity> customTeam = idx.customTeamEntities();
            if (!customTeam.isEmpty()) {
                for (Entity e : customTeam) {
                    if (bucket.containsEntityUuid(e.getUUID())) continue;
                    if (hasNonUuid
                            && (e instanceof ServerPlayer
                                    || ServerLevelEntityIndex.overridesNonPlayerScoreboardName(e.getClass()))) {
                        continue;
                    }
                    if ((!reqAlive || e.isAlive()) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                        if (acc.accept(e)) {
                            if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                            return mode == MODE_COUNT ? acc.found : 0;
                        }
                    }
                }
            }
        }

        if (mode == MODE_COLLECT && needOrder) {
            if (acc.orderedMatches != null) {
                acc.orderedMatches.sort((a, b) -> Long.compare(idx.trackingOrder(a), idx.trackingOrder(b)));
                int take = Math.min(remaining, acc.orderedMatches.size());
                for (int i = 0; i < take; i++) {
                    out.add(acc.orderedMatches.get(i));
                }
            } else if (acc.firstMatch != null) {
                out.add(acc.firstMatch);
            }
        } else if (mode == MODE_SINGLE && needOrder && acc.firstMatch != null) {
            stream.offer(acc.firstMatch);
        } else if (mode == MODE_TOPK) {
            topK.setUnorderedIndex(null);
        }
        return mode == MODE_COUNT ? acc.found : 0;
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

    // ---- Specialized simple-shape tight loops & direct EntitySectionStorage spatial scanners ----

    private static boolean canUseSimpleTagMaskLoop(
            CompiledSelector cs,
            @Nullable CompiledSelector.TagMaskCache tm
    ) {
        if (!cs.simpleSpatialTagOnly) return false;
        if (!cs.hasTagFilters) return true;
        return tm != null && !tm.impossible
                && tm.extraReqIds == null && tm.extraExcIds == null
                && tm.fallbackReq == null && tm.fallbackExc == null;
    }

    private static boolean withinPackedSectionBounds(
            int minSecX, int maxSecX, int minSecY, int maxSecY, int minSecZ, int maxSecZ
    ) {
        return minSecX >= -2097152 && maxSecX <= 2097151
                && minSecZ >= -2097152 && maxSecZ <= 2097151
                && minSecY >= -524288 && maxSecY <= 524287;
    }

    private static void collectSimpleFromArray(
            Entity[] arr,
            ServerLevel searchLevel,
            ServerLevelEntityIndex sIdx,
            double ox, double oy, double oz,
            CompiledSelector cs,
            @Nullable CompiledSelector.TagMaskCache tm,
            int skipFlags,
            SelectorCollectors.LazyEntityList out,
            int collectCap
    ) {
        final EntityType<?> posType = cs.positiveType;
        final boolean checkType = posType != null && (skipFlags & SKIP_POSITIVE_TYPE) == 0;
        final boolean hasMinDist = cs.hasMinDist;
        final double minDistSq = cs.minDistSq;
        final boolean hasMaxDist = cs.hasMaxDist;
        final double maxDistSq = cs.maxDistSq;
        final boolean checkDist = hasMinDist || hasMaxDist;
        final boolean checkTags = cs.hasTagFilters && (skipFlags & SKIP_ALL_TAGS) == 0 && tm != null && !tm.emptyNoop;
        final boolean checkReq = checkTags && (skipFlags & SKIP_REQUIRED_TAGS) == 0 && cs.requiredTagsArr.length > 0;
        final long req0 = checkReq ? tm.req0 : 0L, req1 = checkReq ? tm.req1 : 0L,
                req2 = checkReq ? tm.req2 : 0L, req3 = checkReq ? tm.req3 : 0L;
        final long exc0 = checkTags ? tm.exc0 : 0L, exc1 = checkTags ? tm.exc1 : 0L,
                exc2 = checkTags ? tm.exc2 : 0L, exc3 = checkTags ? tm.exc3 : 0L;
        final boolean checkExc = (exc0 | exc1 | exc2 | exc3) != 0L;

        for (int i = 0, len = arr.length; i < len; i++) {
            Entity e = arr[i];
            if (!e.isAlive()) continue;
            if (checkType && e.getType() != posType) continue;
            if (checkDist) {
                double dx = e.getX() - ox;
                double dy = e.getY() - oy;
                double dz = e.getZ() - oz;
                double d = dx * dx + dy * dy + dz * dz;
                if (hasMaxDist && d > maxDistSq) continue;
                if (hasMinDist && d < minDistSq) continue;
            }
            if (checkReq || checkExc) {
                Set<String> tags = e.getTags();
                if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                    if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                            || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) {
                        continue;
                    }
                    if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                            | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) {
                        continue;
                    }
                } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                    continue;
                }
            }
            out.add(e);
            if (out.size() >= collectCap) return;
        }
    }

    private static void collectTopKSimpleFromArray(
            Entity[] arr,
            ServerLevel searchLevel,
            ServerLevelEntityIndex sIdx,
            double ox, double oy, double oz,
            CompiledSelector cs,
            @Nullable CompiledSelector.TagMaskCache tm,
            int skipFlags,
            SelectorCollectors.TopKCollector topK
    ) {
        final EntityType<?> posType = cs.positiveType;
        final boolean checkType = posType != null && (skipFlags & SKIP_POSITIVE_TYPE) == 0;
        final boolean hasMinDist = cs.hasMinDist;
        final double minDistSq = cs.minDistSq;
        final boolean hasMaxDist = cs.hasMaxDist;
        final double maxDistSq = cs.maxDistSq;
        final boolean nearest = topK.nearest;
        final boolean orderedSource = (topK.unorderedIdx == null);
        final boolean checkTags = cs.hasTagFilters && (skipFlags & SKIP_ALL_TAGS) == 0 && tm != null && !tm.emptyNoop;
        final boolean checkReq = checkTags && (skipFlags & SKIP_REQUIRED_TAGS) == 0 && cs.requiredTagsArr.length > 0;
        final long req0 = checkReq ? tm.req0 : 0L, req1 = checkReq ? tm.req1 : 0L,
                req2 = checkReq ? tm.req2 : 0L, req3 = checkReq ? tm.req3 : 0L;
        final long exc0 = checkTags ? tm.exc0 : 0L, exc1 = checkTags ? tm.exc1 : 0L,
                exc2 = checkTags ? tm.exc2 : 0L, exc3 = checkTags ? tm.exc3 : 0L;
        final boolean checkExc = (exc0 | exc1 | exc2 | exc3) != 0L;

        boolean full = topK.isFull();
        double cutoff = full ? topK.cutoffDistSq : (nearest ? maxDistSq : -1.0);

        for (int i = 0, len = arr.length; i < len; i++) {
            Entity e = arr[i];
            if (!e.isAlive()) continue;
            if (checkType && e.getType() != posType) continue;
            double dx = e.getX() - ox;
            double dy = e.getY() - oy;
            double dz = e.getZ() - oz;
            double d = dx * dx + dy * dy + dz * dz;
            if (nearest) {
                if (full) {
                    if (orderedSource ? (d >= cutoff) : (d > cutoff)) continue;
                } else if (hasMaxDist && d > maxDistSq) {
                    continue;
                }
                if (hasMinDist && d < minDistSq) continue;
            } else {
                if (full && (orderedSource ? (d <= cutoff) : (d < cutoff))) continue;
                if (hasMaxDist && d > maxDistSq) continue;
                if (hasMinDist && d < minDistSq) continue;
            }
            if (checkReq || checkExc) {
                Set<String> tags = e.getTags();
                if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                    if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                            || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) {
                        continue;
                    }
                    if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                            | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) {
                        continue;
                    }
                } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                    continue;
                }
            }
            if (topK.offerWithDist(e, d)) {
                full = topK.isFull();
                if (full) {
                    cutoff = topK.cutoffDistSq;
                }
            }
        }
    }

    private static int countSimpleFromArray(
            Entity[] arr,
            ServerLevel searchLevel,
            ServerLevelEntityIndex sIdx,
            double ox, double oy, double oz,
            CompiledSelector cs,
            @Nullable CompiledSelector.TagMaskCache tm,
            int skipFlags,
            int remainingCap
    ) {
        final EntityType<?> posType = cs.positiveType;
        final boolean checkType = posType != null && (skipFlags & SKIP_POSITIVE_TYPE) == 0;
        final boolean hasMinDist = cs.hasMinDist;
        final double minDistSq = cs.minDistSq;
        final boolean hasMaxDist = cs.hasMaxDist;
        final double maxDistSq = cs.maxDistSq;
        final boolean checkDist = hasMinDist || hasMaxDist;
        final boolean checkTags = cs.hasTagFilters && (skipFlags & SKIP_ALL_TAGS) == 0 && tm != null && !tm.emptyNoop;
        final boolean checkReq = checkTags && (skipFlags & SKIP_REQUIRED_TAGS) == 0 && cs.requiredTagsArr.length > 0;
        final long req0 = checkReq ? tm.req0 : 0L, req1 = checkReq ? tm.req1 : 0L,
                req2 = checkReq ? tm.req2 : 0L, req3 = checkReq ? tm.req3 : 0L;
        final long exc0 = checkTags ? tm.exc0 : 0L, exc1 = checkTags ? tm.exc1 : 0L,
                exc2 = checkTags ? tm.exc2 : 0L, exc3 = checkTags ? tm.exc3 : 0L;
        final boolean checkExc = (exc0 | exc1 | exc2 | exc3) != 0L;

        int found = 0;
        for (int i = 0, len = arr.length; i < len; i++) {
            Entity e = arr[i];
            if (!e.isAlive()) continue;
            if (checkType && e.getType() != posType) continue;
            if (checkDist) {
                double dx = e.getX() - ox;
                double dy = e.getY() - oy;
                double dz = e.getZ() - oz;
                double d = dx * dx + dy * dy + dz * dz;
                if (hasMaxDist && d > maxDistSq) continue;
                if (hasMinDist && d < minDistSq) continue;
            }
            if (checkReq || checkExc) {
                Set<String> tags = e.getTags();
                if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                    if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                            || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) {
                        continue;
                    }
                    if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                            | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) {
                        continue;
                    }
                } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                    continue;
                }
            }
            if (++found >= remainingCap) return found;
        }
        return found;
    }

    private static Entity streamSingleSimpleFromArray(
            Entity[] arr,
            ServerLevel searchLevel,
            ServerLevelEntityIndex sIdx,
            double ox, double oy, double oz,
            CompiledSelector cs,
            @Nullable CompiledSelector.TagMaskCache tm,
            int skipFlags,
            @Nullable EntityIndexAccess tieBreakIdx
    ) {
        final EntityType<?> posType = cs.positiveType;
        final boolean checkType = posType != null && (skipFlags & SKIP_POSITIVE_TYPE) == 0;
        final boolean hasMinDist = cs.hasMinDist;
        final double minDistSq = cs.minDistSq;
        final boolean hasMaxDist = cs.hasMaxDist;
        final double maxDistSq = cs.maxDistSq;
        final boolean checkDist = hasMinDist || hasMaxDist;
        final boolean checkTags = cs.hasTagFilters && (skipFlags & SKIP_ALL_TAGS) == 0 && tm != null && !tm.emptyNoop;
        final boolean checkReq = checkTags && (skipFlags & SKIP_REQUIRED_TAGS) == 0 && cs.requiredTagsArr.length > 0;
        final long req0 = checkReq ? tm.req0 : 0L, req1 = checkReq ? tm.req1 : 0L,
                req2 = checkReq ? tm.req2 : 0L, req3 = checkReq ? tm.req3 : 0L;
        final long exc0 = checkTags ? tm.exc0 : 0L, exc1 = checkTags ? tm.exc1 : 0L,
                exc2 = checkTags ? tm.exc2 : 0L, exc3 = checkTags ? tm.exc3 : 0L;
        final boolean checkExc = (exc0 | exc1 | exc2 | exc3) != 0L;

        switch (cs.plan.sort()) {
            case ARBITRARY -> {
                for (int i = 0, len = arr.length; i < len; i++) {
                    Entity e = arr[i];
                    if (!e.isAlive()) continue;
                    if (checkType && e.getType() != posType) continue;
                    if (checkDist) {
                        double dx = e.getX() - ox;
                        double dy = e.getY() - oy;
                        double dz = e.getZ() - oz;
                        double d = dx * dx + dy * dy + dz * dz;
                        if (hasMaxDist && d > maxDistSq) continue;
                        if (hasMinDist && d < minDistSq) continue;
                    }
                    if (checkReq || checkExc) {
                        Set<String> tags = e.getTags();
                        if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                            if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                                    || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) continue;
                            if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                                    | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) continue;
                        } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                            continue;
                        }
                    }
                    return e;
                }
                return null;
            }
            case NEAREST -> {
                Entity best = null;
                double bestDistSq = hasMaxDist ? maxDistSq : Double.POSITIVE_INFINITY;
                long bestSeq = -1L;
                for (int i = 0, len = arr.length; i < len; i++) {
                    Entity e = arr[i];
                    if (!e.isAlive()) continue;
                    if (checkType && e.getType() != posType) continue;
                    double dx = e.getX() - ox;
                    double dy = e.getY() - oy;
                    double dz = e.getZ() - oz;
                    double d = dx * dx + dy * dy + dz * dz;
                    if (best != null) {
                        if (tieBreakIdx == null ? (d >= bestDistSq) : (d > bestDistSq)) continue;
                    } else if (hasMaxDist && d > maxDistSq) {
                        continue;
                    }
                    if (hasMinDist && d < minDistSq) continue;
                    if (checkReq || checkExc) {
                        Set<String> tags = e.getTags();
                        if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                            if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                                    || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) continue;
                            if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                                    | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) continue;
                        } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                            continue;
                        }
                    }
                    if (best == null || d < bestDistSq) {
                        best = e;
                        bestDistSq = d;
                        bestSeq = -1L;
                        if (d == 0.0 && tieBreakIdx == null) return best;
                    } else if (d == bestDistSq && tieBreakIdx != null) {
                        if (bestSeq < 0L) bestSeq = trackingOrderOrMax(tieBreakIdx, best);
                        long seq = trackingOrderOrMax(tieBreakIdx, e);
                        if (seq < bestSeq) {
                            best = e;
                            bestSeq = seq;
                        }
                    }
                }
                return best;
            }
            case FURTHEST -> {
                Entity best = null;
                double bestDistSq = -1.0;
                long bestSeq = -1L;
                for (int i = 0, len = arr.length; i < len; i++) {
                    Entity e = arr[i];
                    if (!e.isAlive()) continue;
                    if (checkType && e.getType() != posType) continue;
                    double dx = e.getX() - ox;
                    double dy = e.getY() - oy;
                    double dz = e.getZ() - oz;
                    double d = dx * dx + dy * dy + dz * dz;
                    if (best != null && (tieBreakIdx == null ? (d <= bestDistSq) : (d < bestDistSq))) continue;
                    if (hasMaxDist && d > maxDistSq) continue;
                    if (hasMinDist && d < minDistSq) continue;
                    if (checkReq || checkExc) {
                        Set<String> tags = e.getTags();
                        if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                            if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                                    || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) continue;
                            if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                                    | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) continue;
                        } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                            continue;
                        }
                    }
                    if (best == null || d > bestDistSq) {
                        best = e;
                        bestDistSq = d;
                        bestSeq = -1L;
                    } else if (d == bestDistSq && tieBreakIdx != null) {
                        if (bestSeq < 0L) bestSeq = trackingOrderOrMax(tieBreakIdx, best);
                        long seq = trackingOrderOrMax(tieBreakIdx, e);
                        if (seq < bestSeq) {
                            best = e;
                            bestSeq = seq;
                        }
                    }
                }
                return best;
            }
            case RANDOM -> {
                Entity best = null;
                int seen = 0;
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0, len = arr.length; i < len; i++) {
                    Entity e = arr[i];
                    if (!e.isAlive()) continue;
                    if (checkType && e.getType() != posType) continue;
                    if (checkDist) {
                        double dx = e.getX() - ox;
                        double dy = e.getY() - oy;
                        double dz = e.getZ() - oz;
                        double d = dx * dx + dy * dy + dz * dz;
                        if (hasMaxDist && d > maxDistSq) continue;
                        if (hasMinDist && d < minDistSq) continue;
                    }
                    if (checkReq || checkExc) {
                        Set<String> tags = e.getTags();
                        if (tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                            if (checkReq && (((obs.tagBits0 & req0) != req0) || ((obs.tagBits1 & req1) != req1)
                                    || ((obs.tagBits2 & req2) != req2) || ((obs.tagBits3 & req3) != req3))) continue;
                            if (checkExc && (((obs.tagBits0 & exc0) | (obs.tagBits1 & exc1)
                                    | (obs.tagBits2 & exc2) | (obs.tagBits3 & exc3)) != 0L)) continue;
                        } else if (!matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags)) {
                            continue;
                        }
                    }
                    if (rnd.nextInt(++seen) == 0) {
                        best = e;
                    }
                }
                return best;
            }
        }
        return null;
    }

    private static boolean matchesDirectSpatialSimpleTags(
            Entity e,
            ServerLevel searchLevel,
            @Nullable ServerLevelEntityIndex sIdx,
            double ox, double oy, double oz,
            CompiledSelector cs,
            @Nullable CompiledSelector.TagMaskCache tm,
            int skipFlags,
            long req0, long req1, long req2, long req3,
            long exc0, long exc1, long exc2, long exc3
    ) {
        Set<String> tags = e.getTags();
        if (sIdx != null && tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
            return obs.matchesTagMasks(req0, req1, req2, req3, exc0, exc1, exc2, exc3);
        }
        return matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags);
    }

    /**
     * Unified direct flat {@code EntitySectionStorage} spatial walker for Collect / TopK / Count /
     * Single, preserving exact Vanilla negative-to-positive {@code sx/sz/sy} wrap-around order,
     * zero-allocation {@link ObservingTagSet} tag matching, dynamic Top-K / Nearest distance cutoffs,
     * and dragon-part sub-entity checking.
     * Returns {@code -1} when direct spatial access is unavailable or aborted on a stub section;
     * otherwise returns {@code found} for {@link #MODE_COUNT} or {@code 0} for other modes.
     */
    private static int tryDirectSpatialQuery(
            int mode,
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream stream,
            int cap
    ) {
        if (sectionVolume > DIRECT_SPATIAL_MAX_SECTION_VOLUME) return -1;
        Long2ObjectMap<EntitySection<Entity>> sections = DirectSpatialEntityAccess.getDirectSections(searchLevel);
        if (sections == null) return -1;
        if (sections.isEmpty()) return 0;

        final double minX, minY, minZ, maxX, maxY, maxZ;
        if (cs.hasDeltaBox) {
            minX = ox + cs.boxMinX; minY = oy + cs.boxMinY; minZ = oz + cs.boxMinZ;
            maxX = ox + cs.boxMaxX; maxY = oy + cs.boxMaxY; maxZ = oz + cs.boxMaxZ;
        } else {
            double r = cs.maxDist + DIST_AABB_EPS;
            minX = ox - r; minY = oy - r; minZ = oz - r;
            maxX = ox + r; maxY = oy + r; maxZ = oz + r;
        }
        final int minSecX = SectionPos.posToSectionCoord(minX - 2.0);
        final int minSecY = SectionPos.posToSectionCoord(minY - 4.0);
        final int minSecZ = SectionPos.posToSectionCoord(minZ - 2.0);
        final int maxSecX = SectionPos.posToSectionCoord(maxX + 2.0);
        final int maxSecY = SectionPos.posToSectionCoord(maxY);
        final int maxSecZ = SectionPos.posToSectionCoord(maxZ + 2.0);
        if (!withinPackedSectionBounds(minSecX, maxSecX, minSecY, maxSecY, minSecZ, maxSecZ)) {
            return -1;
        }

        final int beforeSize = (mode == MODE_COLLECT) ? out.size() : 0;
        final CompiledSelector.TagMaskCache tm = hoistedTm != null ? hoistedTm
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final EntityType<?> posType = cs.positiveType;
        final int skipFlags = (posType != null ? SKIP_POSITIVE_TYPE : SKIP_NONE)
                | (cs.hasDeltaBox ? SKIP_DELTA_BOX : SKIP_NONE);
        final int partSkipFlags = posType != null ? SKIP_POSITIVE_TYPE : SKIP_NONE;
        final boolean checkDragons = cs.canMatchDragonPart
                && (idx == null || idx.rawTypeBucket(EntityType.ENDER_DRAGON) != null);
        final ServerLevelEntityIndex sIdx = (idx instanceof ServerLevelEntityIndex s) ? s : null;
        final boolean useSimple = !checkDragons && canUseSimpleTagMaskLoop(cs, tm);
        final boolean hasMinDist = cs.hasMinDist;
        final double minDistSq = cs.minDistSq;
        final boolean hasMaxDist = cs.hasMaxDist;
        final double maxDistSq = cs.maxDistSq;
        final boolean checkTags = useSimple && cs.hasTagFilters && tm != null && !tm.emptyNoop;
        final long req0 = checkTags ? tm.req0 : 0L, req1 = checkTags ? tm.req1 : 0L,
                req2 = checkTags ? tm.req2 : 0L, req3 = checkTags ? tm.req3 : 0L;
        final long exc0 = checkTags ? tm.exc0 : 0L, exc1 = checkTags ? tm.exc1 : 0L,
                exc2 = checkTags ? tm.exc2 : 0L, exc3 = checkTags ? tm.exc3 : 0L;

        final int zCount = maxSecZ - minSecZ + 1;
        final int szStart = (minSecZ < 0 && maxSecZ >= 0) ? 0 : minSecZ;
        final int yCount = maxSecY - minSecY + 1;
        final int syStart = (minSecY < 0 && maxSecY >= 0) ? 0 : minSecY;

        final boolean nearestTopK = (mode == MODE_TOPK) && topK.nearest;
        boolean fullTopK = (mode == MODE_TOPK) && topK.isFull();
        double cutoffTopK = (mode == MODE_TOPK) ? (fullTopK ? topK.cutoffDistSq : (nearestTopK ? maxDistSq : -1.0)) : 0.0;
        final boolean isNearestSingle = (mode == MODE_SINGLE) && (stream.sort == SelectorPlan.SelectorSort.NEAREST);
        boolean anyOffered = false;
        int found = 0;

        for (int sx = minSecX; sx <= maxSecX; sx++) {
            int sz = szStart;
            for (int zi = 0; zi < zCount; zi++) {
                int sy = syStart;
                for (int yi = 0; yi < yCount; yi++) {
                    EntitySection<Entity> sec = sections.get(SectionPos.asLong(sx, sy, sz));
                    if (sec != null && !sec.isEmpty() && sec.getStatus().isAccessible()) {
                        List<Entity> all = DirectSpatialEntityAccess.getSectionInstances(sec);
                        if (all == null) {
                            if (mode == MODE_COLLECT) {
                                out.truncateTo(beforeSize);
                                return -1;
                            }
                            if (mode == MODE_COUNT) return -1;
                            return anyOffered ? 0 : -1;
                        }
                        for (int i = 0, n = all.size(); i < n; i++) {
                            Entity e = all.get(i);
                            AABB bb = e.getBoundingBox();
                            if (!(bb.minX < maxX && bb.maxX > minX
                                    && bb.minY < maxY && bb.maxY > minY
                                    && bb.minZ < maxZ && bb.maxZ > minZ)) {
                                continue;
                            }
                            if (posType == null || e.getType() == posType) {
                                if (mode == MODE_TOPK) {
                                    double dx = e.getX() - ox;
                                    double dy = e.getY() - oy;
                                    double dz = e.getZ() - oz;
                                    double d = dx * dx + dy * dy + dz * dz;
                                    boolean reject = fullTopK && (nearestTopK ? (d >= cutoffTopK) : (d <= cutoffTopK));
                                    if (!reject && ((hasMaxDist && d > maxDistSq) || (hasMinDist && d < minDistSq))) {
                                        reject = true;
                                    }
                                    if (!reject) {
                                        boolean matched = useSimple
                                                ? (e.isAlive() && (!checkTags || matchesDirectSpatialSimpleTags(
                                                        e, searchLevel, sIdx, ox, oy, oz, cs, tm, skipFlags,
                                                        req0, req1, req2, req3, exc0, exc1, exc2, exc3)))
                                                : (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags));
                                        if (matched) {
                                            anyOffered = true;
                                            if (topK.offerWithDist(e, d)) {
                                                fullTopK = topK.isFull();
                                                if (fullTopK) cutoffTopK = topK.cutoffDistSq;
                                            }
                                        }
                                    }
                                } else if (mode == MODE_SINGLE) {
                                    if (useSimple) {
                                        if (e.isAlive()) {
                                            double d = 0.0;
                                            boolean ok = true;
                                            if (isNearestSingle || hasMinDist || hasMaxDist) {
                                                double dx = e.getX() - ox;
                                                double dy = e.getY() - oy;
                                                double dz = e.getZ() - oz;
                                                d = dx * dx + dy * dy + dz * dz;
                                                if (isNearestSingle && stream.best != null && d >= stream.bestDistSq) {
                                                    ok = false;
                                                } else if ((hasMaxDist && d > maxDistSq) || (hasMinDist && d < minDistSq)) {
                                                    ok = false;
                                                }
                                            }
                                            if (ok && checkTags) {
                                                ok = matchesDirectSpatialSimpleTags(
                                                        e, searchLevel, sIdx, ox, oy, oz, cs, tm, skipFlags,
                                                        req0, req1, req2, req3, exc0, exc1, exc2, exc3);
                                            }
                                            if (ok) {
                                                anyOffered = true;
                                                if (isNearestSingle ? stream.offerNearestWithDist(e, d) : stream.offer(e)) {
                                                    return 0;
                                                }
                                            }
                                        }
                                    } else if (e.isAlive()
                                            && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags)) {
                                        anyOffered = true;
                                        if (stream.offer(e)) return 0;
                                    }
                                } else {
                                    boolean matched;
                                    if (useSimple) {
                                        matched = e.isAlive();
                                        if (matched && (hasMinDist || hasMaxDist)) {
                                            double dx = e.getX() - ox;
                                            double dy = e.getY() - oy;
                                            double dz = e.getZ() - oz;
                                            double d = dx * dx + dy * dy + dz * dz;
                                            if ((hasMaxDist && d > maxDistSq) || (hasMinDist && d < minDistSq)) {
                                                matched = false;
                                            }
                                        }
                                        if (matched && checkTags) {
                                            matched = matchesDirectSpatialSimpleTags(
                                                    e, searchLevel, sIdx, ox, oy, oz, cs, tm, skipFlags,
                                                    req0, req1, req2, req3, exc0, exc1, exc2, exc3);
                                        }
                                    } else {
                                        matched = e.isAlive()
                                                && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags);
                                    }
                                    if (matched) {
                                        if (mode == MODE_COLLECT) {
                                            out.add(e);
                                            if (out.size() >= cap) return 0;
                                        } else if (++found >= cap) {
                                            return found;
                                        }
                                    }
                                }
                            }
                            if (checkDragons && e instanceof EnderDragon ed) {
                                Entity[] parts = ed.getSubEntities();
                                for (int pi = 0; pi < parts.length; pi++) {
                                    Entity part = parts[pi];
                                    if ((posType == null || part.getType() == posType)
                                            && part.isAlive()
                                            && matchesFast(searchLevel, part, ox, oy, oz, cs, sb, hoistedObjs, tm, partSkipFlags)) {
                                        if (mode == MODE_COLLECT) {
                                            out.add(part);
                                            if (out.size() >= cap) return 0;
                                        } else if (mode == MODE_TOPK) {
                                            anyOffered = true;
                                            if (topK.offer(part)) {
                                                fullTopK = topK.isFull();
                                                if (fullTopK) cutoffTopK = topK.cutoffDistSq;
                                            }
                                        } else if (mode == MODE_COUNT) {
                                            if (++found >= cap) return found;
                                        } else {
                                            anyOffered = true;
                                            if (stream.offer(part)) return 0;
                                        }
                                    }
                                }
                            }
                        }
                    }
                    sy = (sy == maxSecY) ? minSecY : sy + 1;
                }
                sz = (sz == maxSecZ) ? minSecZ : sz + 1;
            }
        }
        return mode == MODE_COUNT ? found : 0;
    }

    private static int trySpatialQuery(
            int mode,
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream stream,
            int cap
    ) {
        if (mode == MODE_TOPK) {
            topK.setUnorderedIndex(null);
        }
        int direct = tryDirectSpatialQuery(
                mode, searchLevel, sectionVolume, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
        if (direct >= 0) {
            return direct;
        }
        AABB queryAabb = buildSpatialQueryAabb(ox, oy, oz, cs);
        EntityTypeTest<Entity, ? extends Entity> typeTest = cs.positiveType != null ? cs.positiveType : ANY_ENTITY_TYPE;
        switch (mode) {
            case MODE_COLLECT -> {
                SelectorCollectors.SpatialMatchPredicate pred = new SelectorCollectors.SpatialMatchPredicate(
                        searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm);
                try {
                    querySpatialEntities(searchLevel, typeTest, queryAabb, pred, out, cap);
                    return 0;
                } catch (NullPointerException npe) {
                    if (!pred.predInvoked && searchLevel.getClass() != ServerLevel.class) return -1;
                    throw npe;
                }
            }
            case MODE_TOPK -> {
                SelectorCollectors.SpatialTopKCollector collector = new SelectorCollectors.SpatialTopKCollector(
                        searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, topK);
                try {
                    querySpatialEntities(searchLevel, typeTest, queryAabb, collector, collector, 1);
                    return 0;
                } catch (NullPointerException npe) {
                    if (!collector.predInvoked && searchLevel.getClass() != ServerLevel.class) return -1;
                    throw npe;
                }
            }
            case MODE_COUNT -> {
                SelectorCollectors.SpatialCountCollector collector = new SelectorCollectors.SpatialCountCollector(
                        searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, cap);
                try {
                    querySpatialEntities(searchLevel, typeTest, queryAabb, collector, collector, 1);
                    return collector.count;
                } catch (NullPointerException npe) {
                    if (!collector.predInvoked && searchLevel.getClass() != ServerLevel.class) return -1;
                    throw npe;
                }
            }
            case MODE_SINGLE -> {
                stream.bindLevel(searchLevel, sb, hoistedObjs, hoistedTm);
                try {
                    querySpatialEntities(searchLevel, typeTest, queryAabb, stream, stream, 1);
                    return 0;
                } catch (NullPointerException npe) {
                    if (!stream.predInvoked && searchLevel.getClass() != ServerLevel.class) return -1;
                    throw npe;
                }
            }
            default -> {
                return -1;
            }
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
                List<? extends Entity> found = findEntitiesWithView(cs.vanillaSelector, level, exec, x, y, z);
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

        if (cs.playersOnly) {
            List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                    ? level.players()
                    : level.getServer().getPlayerList().getPlayers();
            if (players.isEmpty()) return List.of();
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return List.of();
            int collectCap = (plan.sort() == SelectorPlan.SelectorSort.ARBITRARY) ? limit : Integer.MAX_VALUE;
            SelectorCollectors.LazyEntityList matched = new SelectorCollectors.LazyEntityList();
            boolean reqAlive = cs.requiresAlive;
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                if ((!reqAlive || p.isAlive()) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                    matched.add(p);
                    if (matched.size() >= collectCap) break;
                }
            }
            return matched.finish(plan, limit, ox, oy, oz);
        }

        switch (plan.base()) {
            case ALL_ENTITIES, NEAREST_ENTITY -> {
                SelectorPlan.SelectorSort sort = plan.sort();
                boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
                boolean singleLevel = cs.worldLimited || level.getServer() == null;
                // Streaming Top-K bounded selection for sort=nearest / sort=furthest with 2 <= limit <= 64
                if (limit >= 2 && limit <= TOP_K_MAX_LIMIT
                        && (sort == SelectorPlan.SelectorSort.NEAREST || sort == SelectorPlan.SelectorSort.FURTHEST)) {
                    boolean nearest = (sort == SelectorPlan.SelectorSort.NEAREST);
                    SelectorCollectors.TopKCollector topK = new SelectorCollectors.TopKCollector(limit, nearest, ox, oy, oz, cs.maxDistSq, !singleLevel);
                    if (singleLevel) {
                        ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
                        Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                        if (hoistedObjs == null) return List.of();
                        collectTopKEntitiesInLevel(
                                level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, topK);
                    } else {
                        ServerScoreboard baseSb = needBoard ? level.getScoreboard() : null;
                        Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
                        int levelOrd = 0;
                        for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                            topK.beginLevel(levelOrd++);
                            ServerScoreboard curSb = needBoard ? searchLevel.getScoreboard() : null;
                            Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
                            if (curObjs == null) continue;
                            collectTopKEntitiesInLevel(
                                    searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, topK);
                        }
                    }
                    return topK.finish();
                }

                int collectCap = (sort == SelectorPlan.SelectorSort.ARBITRARY) ? limit : Integer.MAX_VALUE;
                SelectorCollectors.LazyEntityList matched = new SelectorCollectors.LazyEntityList();
                if (singleLevel) {
                    ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
                    Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
                    if (hoistedObjs == null) return List.of();
                    collectMatchingEntitiesInLevel(
                            level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, matched, collectCap, false);
                } else {
                    ServerScoreboard baseSb = needBoard ? level.getScoreboard() : null;
                    Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
                    for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
                        ServerScoreboard curSb = needBoard ? searchLevel.getScoreboard() : null;
                        Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
                        if (curObjs == null) continue;
                        collectMatchingEntitiesInLevel(
                                searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, matched, collectCap, true);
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

    private static void collectTopKFromGeneralArray(
            Entity[] arr,
            ServerLevel searchLevel,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            int skipFlags,
            SelectorCollectors.TopKCollector topK
    ) {
        final boolean nearest = topK.nearest;
        final boolean ordered = (topK.unorderedIdx == null);
        boolean full = topK.isFull();
        double cutoff = full ? topK.cutoffDistSq : (nearest ? Double.POSITIVE_INFINITY : -1.0);
        for (int i = 0, len = arr.length; i < len; i++) {
            Entity e = arr[i];
            if (full) {
                double dx = e.getX() - ox;
                double dy = e.getY() - oy;
                double dz = e.getZ() - oz;
                double d = dx * dx + dy * dy + dz * dz;
                if (nearest ? (ordered ? d >= cutoff : d > cutoff) : (ordered ? d <= cutoff : d < cutoff)) {
                    continue;
                }
                if (e.isAlive()
                        && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                    if (topK.offerWithDist(e, d)) {
                        cutoff = topK.cutoffDistSq;
                    }
                }
            } else if (e.isAlive()
                    && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                if (topK.offer(e)) {
                    full = topK.isFull();
                    if (full) cutoff = topK.cutoffDistSq;
                }
            }
        }
    }

    static long trackingOrderOrMax(EntityIndexAccess idx, Entity e) {
        long seq = idx.trackingOrder(e);
        return seq >= 0L ? seq : Long.MAX_VALUE;
    }

    @SuppressWarnings("unchecked")
    private static void mergeCollectTypeBucketsInOrder(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            List<Collection<Entity>> nonEmptyBuckets,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            List<Entity> out,
            int collectCap
    ) {
        int k = nonEmptyBuckets.size();
        Iterator<Entity>[] iters = new Iterator[k];
        Entity[] heads = new Entity[k];
        long[] seqs = new long[k];
        int active = 0;
        for (int i = 0; i < k; i++) {
            Iterator<Entity> it = nonEmptyBuckets.get(i).iterator();
            if (it.hasNext()) {
                Entity e = it.next();
                iters[active] = it;
                heads[active] = e;
                seqs[active] = trackingOrderOrMax(idx, e);
                active++;
            }
        }
        while (active > 0 && out.size() < collectCap) {
            if (active == 1) {
                Entity e = heads[0];
                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    out.add(e);
                    if (out.size() >= collectCap) return;
                }
                Iterator<Entity> rem = iters[0];
                while (rem.hasNext()) {
                    Entity next = rem.next();
                    if (next.isAlive() && matchesFast(searchLevel, next, x, y, z, cs, sb, hoistedObjs)) {
                        out.add(next);
                        if (out.size() >= collectCap) return;
                    }
                }
                return;
            }
            int minIdx = 0;
            long minSeq = seqs[0];
            for (int i = 1; i < active; i++) {
                if (seqs[i] < minSeq) {
                    minSeq = seqs[i];
                    minIdx = i;
                }
            }
            Entity chosen = heads[minIdx];
            Iterator<Entity> chosenIt = iters[minIdx];
            if (chosenIt.hasNext()) {
                Entity next = chosenIt.next();
                heads[minIdx] = next;
                seqs[minIdx] = trackingOrderOrMax(idx, next);
            } else {
                active--;
                if (minIdx != active) {
                    iters[minIdx] = iters[active];
                    heads[minIdx] = heads[active];
                    seqs[minIdx] = seqs[active];
                }
                iters[active] = null;
                heads[active] = null;
            }
            if (chosen.isAlive() && matchesFast(searchLevel, chosen, x, y, z, cs, sb, hoistedObjs)) {
                out.add(chosen);
            }
        }
    }

    private static void recordUnorderedCollect(
            SelectorCollectors.LazyEntityList out,
            int beforeSize,
            boolean multiLevel,
            EntityIndexAccess idx
    ) {
        if (idx == null || out.size() - beforeSize <= 1) return;
        if (multiLevel) {
            out.sortTailByTrackingOrder(beforeSize, idx);
        } else {
            out.markUnordered(idx);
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

    private static int scanDragonParts(
            int mode,
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream stream,
            int cap
    ) {
        if (mode == MODE_COLLECT && out.size() >= cap) return 0;
        if (mode == MODE_COUNT && cap <= 0) return 0;
        if (mode == MODE_SINGLE && stream.done) return 0;
        if (idx != null && idx.rawTypeBucket(EntityType.ENDER_DRAGON) == null) return 0;
        if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
        int found = 0;
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = safeDragonParts(searchLevel);
        if (parts == null || parts.isEmpty()) return 0;
        for (Entity part : parts) {
            if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
                if (mode == MODE_COLLECT) {
                    out.add(part);
                    if (out.size() >= cap) return 0;
                } else if (mode == MODE_TOPK) {
                    topK.offer(part);
                } else if (mode == MODE_COUNT) {
                    if (++found >= cap) return found;
                } else if (stream.offer(part)) {
                    return 0;
                }
            }
        }
        return found;
        //? } else {
        //if (idx != null) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return 0;
        //    for (Entity d : dragons) {
        //        if (d instanceof EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //                    if (mode == MODE_COLLECT) {
        //                        out.add(part);
        //                        if (out.size() >= cap) return 0;
        //                    } else if (mode == MODE_TOPK) {
        //                        topK.offer(part);
        //                    } else if (mode == MODE_COUNT) {
        //                        if (++found >= cap) return found;
        //                    } else if (stream.offer(part)) {
        //                        return 0;
        //                    }
        //                }
        //            }
        //        }
        //    }
        //    return found;
        //}
        //List<? extends EnderDragon> dragons;
        //try {
        //    dragons = searchLevel.getDragons();
        //} catch (NullPointerException npe) {
        //    if (searchLevel.getClass() != ServerLevel.class) return 0;
        //    throw npe;
        //}
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (part.isAlive() && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //            if (mode == MODE_COLLECT) {
        //                out.add(part);
        //                if (out.size() >= cap) return 0;
        //            } else if (mode == MODE_TOPK) {
        //                topK.offer(part);
        //            } else if (mode == MODE_COUNT) {
        //                if (++found >= cap) return found;
        //            } else if (stream.offer(part)) {
        //                return 0;
        //            }
        //        }
        //    }
        //}
        //return found;
        //? }
    }

    private static int finishSingle(
            @Nullable SelectorCollectors.SingleEntityStream sharedStream,
            @Nullable Entity result
    ) {
        if (sharedStream == null) {
            TL_SINGLE_OUT.get()[0] = result;
        }
        return 0;
    }

    private static int scanArrayIntoSink(
            int mode,
            Entity[] arr,
            ServerLevel searchLevel,
            @Nullable ServerLevelEntityIndex sIdx,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            int skipFlags,
            boolean allowSimple,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream stream,
            int cap,
            int found
    ) {
        if (arr == null || arr.length == 0) return found;
        boolean useSimple = allowSimple && sIdx != null && canUseSimpleTagMaskLoop(cs, hoistedTm);
        switch (mode) {
            case MODE_COLLECT -> {
                if (useSimple) {
                    collectSimpleFromArray(arr, searchLevel, sIdx, ox, oy, oz, cs, hoistedTm, skipFlags, out, cap);
                } else {
                    for (int i = 0, len = arr.length; i < len; i++) {
                        Entity e = arr[i];
                        if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                            out.add(e);
                            if (out.size() >= cap) return 0;
                        }
                    }
                }
                return 0;
            }
            case MODE_TOPK -> {
                if (useSimple) {
                    collectTopKSimpleFromArray(arr, searchLevel, sIdx, ox, oy, oz, cs, hoistedTm, skipFlags, topK);
                } else {
                    collectTopKFromGeneralArray(arr, searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags, topK);
                }
                return 0;
            }
            case MODE_COUNT -> {
                if (useSimple) {
                    return found + countSimpleFromArray(arr, searchLevel, sIdx, ox, oy, oz, cs, hoistedTm, skipFlags, cap - found);
                }
                for (int i = 0, len = arr.length; i < len; i++) {
                    Entity e = arr[i];
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        if (++found >= cap) return found;
                    }
                }
                return found;
            }
            case MODE_SINGLE -> {
                for (int i = 0, len = arr.length; i < len; i++) {
                    Entity e = arr[i];
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        if (stream.offer(e)) return 0;
                    }
                }
                return 0;
            }
            default -> {
                return found;
            }
        }
    }

    private static int scanIterableIntoSink(
            int mode,
            Iterable<Entity> source,
            ServerLevel searchLevel,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            int skipFlags,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream stream,
            int cap,
            int found
    ) {
        switch (mode) {
            case MODE_COLLECT -> {
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        out.add(e);
                        if (out.size() >= cap) return 0;
                    }
                }
                return 0;
            }
            case MODE_TOPK -> {
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        topK.offer(e);
                    }
                }
                return 0;
            }
            case MODE_COUNT -> {
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        if (++found >= cap) return found;
                    }
                }
                return found;
            }
            case MODE_SINGLE -> {
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        if (stream.offer(e)) return 0;
                    }
                }
                return 0;
            }
            default -> {
                return found;
            }
        }
    }

    /**
     * Unified per-level query planner and executor for Collect / TopK / Count / Single:
     * coordinates spatial bounds, {@link EntityIndexRegistry} lookup, {@link HolderBucketIndex}
     * reverse-index probing, positive type / type-tag / entity-tag / excluded-type bucket selection,
     * spatial AABB pruning, full-world fallback, and dragon-part scanning in one cohesive pipeline.
     */
    private static int executeLevelQuery(
            int mode,
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable SelectorCollectors.LazyEntityList out,
            @Nullable SelectorCollectors.TopKCollector topK,
            @Nullable SelectorCollectors.SingleEntityStream sharedStream,
            int cap,
            boolean multiLevel
    ) {
        if (mode == MODE_COLLECT && out.size() >= cap) return 0;
        if (mode == MODE_COUNT && cap <= 0) return 0;
        if (mode == MODE_SINGLE && sharedStream != null && sharedStream.done) {
            return finishSingle(sharedStream, sharedStream.best);
        }
        final int beforeSize = (mode == MODE_COLLECT) ? out.size() : 0;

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
        SelectorPlan.SelectorSort sort = cs.plan.sort();
        boolean isArbitrary = (mode == MODE_COLLECT || mode == MODE_SINGLE)
                && sort == SelectorPlan.SelectorSort.ARBITRARY;
        boolean needTrackingOrder = mode != MODE_COUNT && sort != SelectorPlan.SelectorSort.RANDOM;
        boolean needsDragonParts = cs.canMatchDragonPart
                && (idx == null || idx.rawTypeBucket(EntityType.ENDER_DRAGON) != null);
        boolean canUseZeroAllocSingle = (mode == MODE_SINGLE && sharedStream == null && !needsDragonParts);

        HolderBucketIndex holderBucket = null;
        int holderEst = Integer.MAX_VALUE;
        boolean holderIsTeam = false;
        if (cs.hasHolderReverseFilter) {
            int[] holderEstAndKind = new int[2];
            holderBucket = probeHolderReverseIndex(searchLevel, idx, cs, sb, hoistedObjs, holderEstAndKind);
            if (holderBucket == HolderBucketIndex.EMPTY) {
                return mode == MODE_SINGLE ? finishSingle(sharedStream, null) : 0;
            }
            if (holderBucket != null) {
                holderEst = holderEstAndKind[0];
                holderIsTeam = holderEstAndKind[1] != 0;
            }
        }

        SelectorCollectors.SingleEntityStream stream = sharedStream;
        int found = 0;
        boolean handled = false;
        boolean spatialHandled = false;
        boolean unorderedSource = false;
        ServerLevelEntityIndex sIdx = (idx instanceof ServerLevelEntityIndex s) ? s : null;
        CompiledSelector.LevelBinding lb = (sIdx != null) ? cs.resolveLevelBinding(searchLevel, sIdx) : null;
        CompiledSelector.TagMaskCache hoistedTm = (lb != null) ? lb.tagMask
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);

        if (idx != null) {
            if (positiveType != null) {
                if (sIdx != null) {
                    ServerLevelEntityIndex.TypeEntry te = lb.positiveTypeEntry;
                    int typeSz = (te == null) ? 0 : te.size();
                    if (typeSz == 0) {
                        handled = true;
                    } else {
                        ServerLevelEntityIndex.TagBucket bestTagBucket = null;
                        int bestSz = typeSz;
                        ServerLevelEntityIndex.TagBucket[] reqTbs = lb.requiredTagBuckets;
                        boolean emptyTag = false;
                        if (reqTbs != null) {
                            for (int ti = 0; ti < reqTbs.length; ti++) {
                                ServerLevelEntityIndex.TagBucket tb = reqTbs[ti];
                                if (tb == null || tb.isEmpty()) {
                                    emptyTag = true;
                                    break;
                                }
                                int tsz = tb.size();
                                if (tsz < bestSz) {
                                    bestSz = tsz;
                                    bestTagBucket = tb;
                                }
                            }
                        }
                        if (emptyTag) {
                            handled = true;
                        } else {
                            if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                                    trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                                }
                                int hr = tryDriveFromHolderBucket(mode, searchLevel, idx, holderBucket, holderIsTeam,
                                        x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
                                if (mode == MODE_SINGLE) stream.setUnorderedIndex(null);
                                if (hr >= 0) {
                                    handled = true;
                                    if (mode == MODE_COUNT) {
                                        found = hr;
                                        if (found >= cap) return found;
                                    } else if (mode == MODE_COLLECT) {
                                        unorderedSource = !isArbitrary && needTrackingOrder;
                                    } else if (mode == MODE_SINGLE && stream.done) {
                                        return finishSingle(sharedStream, stream.best);
                                    }
                                }
                            }
                            if (!handled && hasSpatial
                                    && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, reqTbs != null, trackedCount)) {
                                if (mode == MODE_SINGLE && stream == null) {
                                    stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                }
                                int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                                        hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
                                if (sp >= 0) {
                                    handled = true;
                                    spatialHandled = true;
                                    if (mode == MODE_COUNT) return sp;
                                }
                            }
                            if (!handled) {
                                handled = true;
                                Entity[] arr;
                                int skipFlags;
                                EntityIndexAccess tieIdx = null;
                                if (bestTagBucket != null) {
                                    arr = isArbitrary ? bestTagBucket.orderedEntitiesArray(sIdx) : bestTagBucket.rawEntitiesArray();
                                    skipFlags = tagDriveSkipFlags(cs);
                                    if (!isArbitrary && needTrackingOrder) tieIdx = idx;
                                } else {
                                    arr = te.array();
                                    skipFlags = SKIP_POSITIVE_TYPE;
                                }
                                if (arr != null && arr.length > 0) {
                                    if (canUseZeroAllocSingle && stream == null) {
                                        Entity res = canUseSimpleTagMaskLoop(cs, hoistedTm)
                                                ? streamSingleSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, tieIdx)
                                                : streamSingleFromArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieIdx);
                                        return finishSingle(null, res);
                                    }
                                    if (mode == MODE_COLLECT && tieIdx != null) unorderedSource = true;
                                    if (mode == MODE_TOPK) topK.setUnorderedIndex(tieIdx);
                                    if (mode == MODE_SINGLE) {
                                        if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                        if (tieIdx != null) stream.setUnorderedIndex(tieIdx);
                                    }
                                    found = scanArrayIntoSink(mode, arr, searchLevel, sIdx, x, y, z, cs, sb,
                                            hoistedObjs, hoistedTm, skipFlags, true, out, topK, stream, cap, found);
                                    if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                    if (mode == MODE_SINGLE) {
                                        if (tieIdx != null) stream.setUnorderedIndex(null);
                                        if (stream.done) return finishSingle(sharedStream, stream.best);
                                    }
                                    if (mode == MODE_COUNT && found >= cap) return found;
                                }
                            }
                        }
                    }
                } else {
                    boolean directOrdered = isArbitrary && !hasSpatial && holderBucket == null;
                    Collection<Entity> rawBucket = idx.smallestCandidateBucket(positiveType, requiredTags, directOrdered);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else {
                            if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                    trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                                }
                                int hr = tryDriveFromHolderBucket(mode, searchLevel, idx, holderBucket, holderIsTeam,
                                        x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
                                if (mode == MODE_SINGLE) stream.setUnorderedIndex(null);
                                if (hr >= 0) {
                                    handled = true;
                                    if (mode == MODE_COUNT) {
                                        found = hr;
                                        if (found >= cap) return found;
                                    } else if (mode == MODE_COLLECT) {
                                        unorderedSource = !isArbitrary && needTrackingOrder;
                                    } else if (mode == MODE_SINGLE && stream.done) {
                                        return finishSingle(sharedStream, stream.best);
                                    }
                                }
                            }
                            if (!handled && hasSpatial
                                    && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)) {
                                if (mode == MODE_SINGLE && stream == null) {
                                    stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                }
                                int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                                        hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
                                if (sp >= 0) {
                                    handled = true;
                                    spatialHandled = true;
                                    if (mode == MODE_COUNT) return sp;
                                }
                            }
                            if (!handled) {
                                handled = true;
                                Collection<Entity> bucket = (isArbitrary && !directOrdered && !requiredTags.isEmpty())
                                        ? idx.smallestCandidateBucket(positiveType, requiredTags, true)
                                        : rawBucket;
                                if (bucket == null) bucket = rawBucket;
                                EntityIndexAccess tieIdx = (!isArbitrary && needTrackingOrder && !requiredTags.isEmpty()) ? idx : null;
                                if (canUseZeroAllocSingle && stream == null) {
                                    return finishSingle(null, streamSingleFromIterable(
                                            bucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, SKIP_NONE, tieIdx));
                                }
                                if (mode == MODE_COLLECT && tieIdx != null) unorderedSource = true;
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(tieIdx);
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (tieIdx != null) stream.setUnorderedIndex(tieIdx);
                                }
                                found = scanIterableIntoSink(mode, bucket, searchLevel, x, y, z, cs, sb,
                                        hoistedObjs, hoistedTm, SKIP_NONE, out, topK, stream, cap, found);
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                if (mode == MODE_SINGLE) {
                                    if (tieIdx != null) stream.setUnorderedIndex(null);
                                    if (stream.done) return finishSingle(sharedStream, stream.best);
                                }
                                if (mode == MODE_COUNT && found >= cap) return found;
                            }
                        }
                    }
                }
            } else if (cs.positiveTypeTagsArr.length > 0) {
                Entity[] rawTagArr = idx.smallestTagBucketArray(requiredTags, false);
                Collection<Entity> rawTagBucket = rawTagArr == null ? idx.smallestTagBucket(requiredTags, false) : null;
                if ((rawTagArr != null && rawTagArr.length == 0) || (rawTagBucket != null && rawTagBucket.isEmpty())) {
                    handled = true;
                } else {
                    EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                    int typeGroupTotal = idx.countTypeGroupEntities(members);
                    if (typeGroupTotal == 0) {
                        handled = true;
                    } else {
                        int tagSz = rawTagArr != null ? rawTagArr.length : (rawTagBucket != null ? rawTagBucket.size() : Integer.MAX_VALUE);
                        boolean useTagBucket = tagSz <= typeGroupTotal;
                        int effectiveSize = useTagBucket ? tagSz : typeGroupTotal;
                        if (shouldDriveFromHolderBucket(holderBucket, holderEst, effectiveSize,
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                            if (mode == MODE_SINGLE) {
                                if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                            }
                            int hr = tryDriveFromHolderBucket(mode, searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
                            if (mode == MODE_SINGLE) stream.setUnorderedIndex(null);
                            if (hr >= 0) {
                                handled = true;
                                if (mode == MODE_COUNT) {
                                    found = hr;
                                    if (found >= cap) return found;
                                } else if (mode == MODE_COLLECT) {
                                    unorderedSource = !isArbitrary && needTrackingOrder;
                                } else if (mode == MODE_SINGLE && stream.done) {
                                    return finishSingle(sharedStream, stream.best);
                                }
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)) {
                            if (mode == MODE_SINGLE && stream == null) {
                                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                            }
                            int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                                    hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
                            if (sp >= 0) {
                                handled = true;
                                spatialHandled = true;
                                if (mode == MODE_COUNT) return sp;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            if (useTagBucket) {
                                int skipFlags = tagDriveSkipFlags(cs);
                                EntityIndexAccess tieIdx = (!isArbitrary && needTrackingOrder) ? idx : null;
                                if (mode == MODE_COLLECT && tieIdx != null) unorderedSource = true;
                                if (rawTagArr != null) {
                                    Entity[] arr = isArbitrary ? idx.smallestTagBucketArray(requiredTags, true) : rawTagArr;
                                    if (arr == null) arr = rawTagArr;
                                    if (canUseZeroAllocSingle && stream == null) {
                                        return finishSingle(null, streamSingleFromArray(
                                                arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieIdx));
                                    }
                                    if (mode == MODE_TOPK) topK.setUnorderedIndex(tieIdx);
                                    if (mode == MODE_SINGLE) {
                                        if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                        if (tieIdx != null) stream.setUnorderedIndex(tieIdx);
                                    }
                                    found = scanArrayIntoSink(mode, arr, searchLevel, sIdx, x, y, z, cs, sb,
                                            hoistedObjs, hoistedTm, skipFlags, false, out, topK, stream, cap, found);
                                } else {
                                    Collection<Entity> tagBucket = isArbitrary ? idx.smallestTagBucket(requiredTags, true) : rawTagBucket;
                                    if (tagBucket == null) tagBucket = rawTagBucket;
                                    if (canUseZeroAllocSingle && stream == null) {
                                        return finishSingle(null, streamSingleFromIterable(
                                                tagBucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieIdx));
                                    }
                                    if (mode == MODE_TOPK) topK.setUnorderedIndex(tieIdx);
                                    if (mode == MODE_SINGLE) {
                                        if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                        if (tieIdx != null) stream.setUnorderedIndex(tieIdx);
                                    }
                                    found = scanIterableIntoSink(mode, tagBucket, searchLevel, x, y, z, cs, sb,
                                            hoistedObjs, hoistedTm, skipFlags, out, topK, stream, cap, found);
                                }
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                if (mode == MODE_SINGLE) {
                                    if (tieIdx != null) stream.setUnorderedIndex(null);
                                    if (stream.done) return finishSingle(sharedStream, stream.best);
                                }
                                if (mode == MODE_COUNT && found >= cap) return found;
                            } else {
                                int skipFlags = cs.positiveTypeTagsArr.length == 1 ? SKIP_POSITIVE_TYPE_TAGS : SKIP_NONE;
                                int nonEmptyCount = 0;
                                Collection<Entity> firstBucket = null;
                                EntityType<?> firstMember = null;
                                ArrayList<Collection<Entity>> nonEmptyList = null;
                                boolean buildList = (mode == MODE_COLLECT && isArbitrary);
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null || tb.isEmpty()) continue;
                                    if (++nonEmptyCount == 1) {
                                        firstBucket = tb;
                                        firstMember = members[i];
                                    } else if (buildList) {
                                        if (nonEmptyList == null) {
                                            nonEmptyList = new ArrayList<>(members.length);
                                            nonEmptyList.add(firstBucket);
                                        }
                                        nonEmptyList.add(tb);
                                    }
                                }
                                if (nonEmptyCount == 1 && firstBucket != null) {
                                    if (sIdx != null) {
                                        Entity[] arr = sIdx.rawTypeBucketArray(firstMember);
                                        if (arr != null && arr.length > 0) {
                                            if (canUseZeroAllocSingle && stream == null) {
                                                return finishSingle(null, streamSingleFromArray(
                                                        arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, null));
                                            }
                                            if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                            if (mode == MODE_SINGLE && stream == null) {
                                                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                            }
                                            found = scanArrayIntoSink(mode, arr, searchLevel, sIdx, x, y, z, cs, sb,
                                                    hoistedObjs, hoistedTm, skipFlags, false, out, topK, stream, cap, found);
                                            if (mode == MODE_SINGLE && stream.done) return finishSingle(sharedStream, stream.best);
                                            if (mode == MODE_COUNT && found >= cap) return found;
                                        }
                                    } else {
                                        if (canUseZeroAllocSingle && stream == null) {
                                            return finishSingle(null, streamSingleFromIterable(
                                                    firstBucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, null));
                                        }
                                        if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                        if (mode == MODE_SINGLE && stream == null) {
                                            stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                        }
                                        found = scanIterableIntoSink(mode, firstBucket, searchLevel, x, y, z, cs, sb,
                                                hoistedObjs, hoistedTm, skipFlags, out, topK, stream, cap, found);
                                        if (mode == MODE_SINGLE && stream.done) return finishSingle(sharedStream, stream.best);
                                        if (mode == MODE_COUNT && found >= cap) return found;
                                    }
                                } else if (nonEmptyCount > 1) {
                                    if (mode == MODE_COLLECT && isArbitrary) {
                                        mergeCollectTypeBucketsInOrder(
                                                searchLevel, idx, nonEmptyList, x, y, z, cs, sb, hoistedObjs, out, cap);
                                    } else if (mode == MODE_SINGLE && isArbitrary) {
                                        Entity best = null;
                                        long bestSeq = Long.MAX_VALUE;
                                        for (int i = 0; i < members.length; i++) {
                                            Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                            if (tb == null || tb.isEmpty()) continue;
                                            for (Entity e : tb) {
                                                long seq = trackingOrderOrMax(idx, e);
                                                if (best != null && seq >= bestSeq) break;
                                                if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    if (best == null || seq < bestSeq) {
                                                        best = e;
                                                        bestSeq = seq;
                                                    }
                                                    break;
                                                }
                                            }
                                        }
                                        if (best != null) {
                                            if (canUseZeroAllocSingle && stream == null) {
                                                return finishSingle(null, best);
                                            }
                                            if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                            if (stream.offer(best)) return finishSingle(sharedStream, stream.best);
                                        }
                                    } else {
                                        if (mode == MODE_COLLECT) unorderedSource = needTrackingOrder;
                                        if (mode == MODE_TOPK) topK.setUnorderedIndex(idx);
                                        if (mode == MODE_SINGLE) {
                                            if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                            if (needTrackingOrder) stream.setUnorderedIndex(idx);
                                        }
                                        for (int i = 0; i < members.length; i++) {
                                            if (sIdx != null) {
                                                Entity[] arr = sIdx.rawTypeBucketArray(members[i]);
                                                if (arr == null || arr.length == 0) continue;
                                                found = scanArrayIntoSink(mode, arr, searchLevel, sIdx, x, y, z, cs, sb,
                                                        hoistedObjs, hoistedTm, skipFlags, false, out, topK, stream, cap, found);
                                            } else {
                                                Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                                if (tb == null || tb.isEmpty()) continue;
                                                found = scanIterableIntoSink(mode, tb, searchLevel, x, y, z, cs, sb,
                                                        hoistedObjs, hoistedTm, skipFlags, out, topK, stream, cap, found);
                                            }
                                            if (mode == MODE_COLLECT && out.size() >= cap) break;
                                            if (mode == MODE_COUNT && found >= cap) return found;
                                            if (mode == MODE_SINGLE && stream.done) break;
                                        }
                                        if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                        if (mode == MODE_SINGLE) {
                                            stream.setUnorderedIndex(null);
                                            if (stream.done) return finishSingle(sharedStream, stream.best);
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else if (!requiredTags.isEmpty()) {
                if (sIdx != null && lb.requiredTagBuckets != null) {
                    ServerLevelEntityIndex.TagBucket bestTb = null;
                    int bestSz = Integer.MAX_VALUE;
                    boolean emptyTag = false;
                    for (int ti = 0; ti < lb.requiredTagBuckets.length; ti++) {
                        ServerLevelEntityIndex.TagBucket tb = lb.requiredTagBuckets[ti];
                        if (tb == null || tb.isEmpty()) {
                            emptyTag = true;
                            break;
                        }
                        int tsz = tb.size();
                        if (tsz < bestSz) {
                            bestSz = tsz;
                            bestTb = tb;
                        }
                    }
                    if (emptyTag || bestTb == null) {
                        handled = true;
                    } else {
                        if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                            if (mode == MODE_SINGLE) {
                                if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                            }
                            int hr = tryDriveFromHolderBucket(mode, searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
                            if (mode == MODE_SINGLE) stream.setUnorderedIndex(null);
                            if (hr >= 0) {
                                handled = true;
                                if (mode == MODE_COUNT) {
                                    found = hr;
                                    if (found >= cap) return found;
                                } else if (mode == MODE_COLLECT) {
                                    unorderedSource = !isArbitrary && needTrackingOrder;
                                } else if (mode == MODE_SINGLE && stream.done) {
                                    return finishSingle(sharedStream, stream.best);
                                }
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, true, trackedCount)) {
                            if (mode == MODE_SINGLE && stream == null) {
                                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                            }
                            int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                                    hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
                            if (sp >= 0) {
                                handled = true;
                                spatialHandled = true;
                                if (mode == MODE_COUNT) return sp;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            Entity[] arr = isArbitrary ? bestTb.orderedEntitiesArray(sIdx) : bestTb.rawEntitiesArray();
                            int skipFlags = tagDriveSkipFlags(cs);
                            EntityIndexAccess tieIdx = (!isArbitrary && needTrackingOrder) ? idx : null;
                            if (arr != null && arr.length > 0) {
                                if (canUseZeroAllocSingle && stream == null) {
                                    Entity res = canUseSimpleTagMaskLoop(cs, hoistedTm)
                                            ? streamSingleSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, tieIdx)
                                            : streamSingleFromArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieIdx);
                                    return finishSingle(null, res);
                                }
                                if (mode == MODE_COLLECT && tieIdx != null) unorderedSource = true;
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(tieIdx);
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (tieIdx != null) stream.setUnorderedIndex(tieIdx);
                                }
                                found = scanArrayIntoSink(mode, arr, searchLevel, sIdx, x, y, z, cs, sb,
                                        hoistedObjs, hoistedTm, skipFlags, true, out, topK, stream, cap, found);
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                if (mode == MODE_SINGLE) {
                                    if (tieIdx != null) stream.setUnorderedIndex(null);
                                    if (stream.done) return finishSingle(sharedStream, stream.best);
                                }
                                if (mode == MODE_COUNT && found >= cap) return found;
                            }
                        }
                    }
                } else {
                    boolean directOrdered = isArbitrary && !hasSpatial && holderBucket == null;
                    Collection<Entity> rawBucket = idx.smallestTagBucket(requiredTags, directOrdered);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else {
                            if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                    trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                                }
                                int hr = tryDriveFromHolderBucket(mode, searchLevel, idx, holderBucket, holderIsTeam,
                                        x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
                                if (mode == MODE_SINGLE) stream.setUnorderedIndex(null);
                                if (hr >= 0) {
                                    handled = true;
                                    if (mode == MODE_COUNT) {
                                        found = hr;
                                        if (found >= cap) return found;
                                    } else if (mode == MODE_COLLECT) {
                                        unorderedSource = !isArbitrary && needTrackingOrder;
                                    } else if (mode == MODE_SINGLE && stream.done) {
                                        return finishSingle(sharedStream, stream.best);
                                    }
                                }
                            }
                            if (!handled && hasSpatial
                                    && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, true, trackedCount)) {
                                if (mode == MODE_SINGLE && stream == null) {
                                    stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                }
                                int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                                        hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
                                if (sp >= 0) {
                                    handled = true;
                                    spatialHandled = true;
                                    if (mode == MODE_COUNT) return sp;
                                }
                            }
                            if (!handled) {
                                handled = true;
                                Collection<Entity> bucket = (isArbitrary && !directOrdered)
                                        ? idx.smallestTagBucket(requiredTags, true)
                                        : rawBucket;
                                if (bucket == null) bucket = rawBucket;
                                int skipFlags = tagDriveSkipFlags(cs);
                                EntityIndexAccess tieIdx = (!isArbitrary && needTrackingOrder) ? idx : null;
                                if (canUseZeroAllocSingle && stream == null) {
                                    return finishSingle(null, streamSingleFromIterable(
                                            bucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieIdx));
                                }
                                if (mode == MODE_COLLECT && tieIdx != null) unorderedSource = true;
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(tieIdx);
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (tieIdx != null) stream.setUnorderedIndex(tieIdx);
                                }
                                found = scanIterableIntoSink(mode, bucket, searchLevel, x, y, z, cs, sb,
                                        hoistedObjs, hoistedTm, skipFlags, out, topK, stream, cap, found);
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                if (mode == MODE_SINGLE) {
                                    if (tieIdx != null) stream.setUnorderedIndex(null);
                                    if (stream.done) return finishSingle(sharedStream, stream.best);
                                }
                                if (mode == MODE_COUNT && found >= cap) return found;
                            }
                        }
                    }
                }
            } else {
                if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                        trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                    if (mode == MODE_SINGLE) {
                        if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                        if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                    }
                    int hr = tryDriveFromHolderBucket(mode, searchLevel, idx, holderBucket, holderIsTeam,
                            x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
                    if (mode == MODE_SINGLE) stream.setUnorderedIndex(null);
                    if (hr >= 0) {
                        handled = true;
                        if (mode == MODE_COUNT) {
                            found = hr;
                            if (found >= cap) return found;
                        } else if (mode == MODE_COLLECT) {
                            unorderedSource = !isArbitrary && needTrackingOrder;
                        } else if (mode == MODE_SINGLE && stream.done) {
                            return finishSingle(sharedStream, stream.best);
                        }
                    }
                }
                if (!handled && (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0)) {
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
                            if (mode == MODE_SINGLE && stream == null) {
                                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                            }
                            int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                                    hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
                            if (sp >= 0) {
                                handled = true;
                                spatialHandled = true;
                                if (mode == MODE_COUNT) return sp;
                            }
                        }
                        if (!handled) {
                            if (isArbitrary) {
                                if (nonExcludedCount <= 1) {
                                    handled = true;
                                    if (singleBucket != null) {
                                        if (canUseZeroAllocSingle && stream == null) {
                                            return finishSingle(null, streamSingleFromIterable(
                                                    singleBucket, searchLevel, x, y, z, cs, sb, hoistedObjs));
                                        }
                                        if (mode == MODE_SINGLE && stream == null) {
                                            stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                        }
                                        found = scanIterableIntoSink(mode, singleBucket, searchLevel, x, y, z, cs, sb,
                                                hoistedObjs, null, SKIP_NONE, out, topK, stream, cap, found);
                                        if (mode == MODE_SINGLE && stream.done) return finishSingle(sharedStream, stream.best);
                                    }
                                }
                            } else {
                                handled = true;
                                if (nonExcludedCount == 1 && singleBucket != null && canUseZeroAllocSingle && stream == null) {
                                    return finishSingle(null, streamSingleFromIterable(
                                            singleBucket, searchLevel, x, y, z, cs, sb, hoistedObjs));
                                }
                                if (mode == MODE_COLLECT) unorderedSource = needTrackingOrder && nonExcludedCount > 1;
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(nonExcludedCount > 1 ? idx : null);
                                if (mode == MODE_SINGLE) {
                                    if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                                    if (needTrackingOrder && nonExcludedCount > 1) stream.setUnorderedIndex(idx);
                                }
                                for (int i = 0; i < buckets.length; i++) {
                                    if (cs.isTypeExcluded(buckets[i].type())) continue;
                                    found = scanIterableIntoSink(mode, buckets[i].entities(), searchLevel, x, y, z, cs, sb,
                                            hoistedObjs, null, SKIP_NONE, out, topK, stream, cap, found);
                                    if (mode == MODE_COLLECT && out.size() >= cap) break;
                                    if (mode == MODE_COUNT && found >= cap) return found;
                                    if (mode == MODE_SINGLE && stream.done) break;
                                }
                                if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
                                if (mode == MODE_SINGLE) {
                                    stream.setUnorderedIndex(null);
                                    if (stream.done) return finishSingle(sharedStream, stream.best);
                                }
                            }
                        }
                    } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                        if (mode == MODE_COLLECT) {
                            handled = idx.forEachEntityExcludingTypes(
                                    cs.typeExcludedPredicate,
                                    needTrackingOrder,
                                    e -> {
                                        if (e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                            out.add(e);
                                            if (out.size() >= cap) return false;
                                        }
                                        return true;
                                    });
                        } else if (mode == MODE_COUNT) {
                            int counted = idx.countEntitiesExcludingTypes(
                                    cs.typeExcludedPredicate,
                                    e -> e.isAlive() && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs),
                                    cap);
                            if (counted >= 0) {
                                handled = true;
                                found = counted;
                                if (found >= cap) return found;
                            }
                        } else if (mode == MODE_SINGLE) {
                            SelectorCollectors.SingleEntityStream s = stream != null
                                    ? stream : new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                            if (idx.forEachEntityExcludingTypes(
                                    cs.typeExcludedPredicate,
                                    needTrackingOrder,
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
            }
        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, null)) {
            if (mode == MODE_SINGLE && stream == null) {
                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
            }
            int hr = tryDriveFromHolderBucket(mode, searchLevel, null, holderBucket, holderIsTeam,
                    x, y, z, cs, sb, hoistedObjs, out, topK, stream, cap);
            if (hr >= 0) {
                handled = true;
                if (mode == MODE_COUNT) {
                    found = hr;
                    if (found >= cap) return found;
                } else if (mode == MODE_SINGLE && stream.done) {
                    return finishSingle(sharedStream, stream.best);
                }
            }
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            if (mode == MODE_SINGLE && stream == null) {
                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
            }
            int sp = trySpatialQuery(mode, searchLevel, sectionVolume, x, y, z, cs, sb,
                    hoistedObjs, hoistedTm, idx, out, topK, stream, cap);
            if (sp >= 0) {
                handled = true;
                spatialHandled = true;
                if (mode == MODE_COUNT) found = sp;
            }
        }

        if (!handled) {
            if (canUseZeroAllocSingle && stream == null) {
                return finishSingle(null, streamSingleFromIterable(
                        searchLevel.getAllEntities(), searchLevel, x, y, z, cs, sb, hoistedObjs));
            }
            if (mode == MODE_TOPK) topK.setUnorderedIndex(null);
            if (mode == MODE_SINGLE && stream == null) {
                stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
            }
            found = scanIterableIntoSink(mode, searchLevel.getAllEntities(), searchLevel, x, y, z, cs, sb,
                    hoistedObjs, null, SKIP_NONE, out, topK, stream, cap, found);
            if (mode == MODE_COUNT && found >= cap) return found;
            if (mode == MODE_SINGLE && stream.done) return finishSingle(sharedStream, stream.best);
        }

        if (!spatialHandled && cs.canMatchDragonPart) {
            if (mode == MODE_COLLECT) {
                if (out.size() < cap) {
                    scanDragonParts(MODE_COLLECT, searchLevel, idx, x, y, z, cs, sb, hoistedObjs, out, null, null, cap);
                }
            } else if (mode == MODE_TOPK) {
                scanDragonParts(MODE_TOPK, searchLevel, idx, x, y, z, cs, sb, hoistedObjs, null, topK, null, 0);
            } else if (mode == MODE_COUNT) {
                if (found < cap) {
                    found += scanDragonParts(MODE_COUNT, searchLevel, idx, x, y, z, cs, sb, hoistedObjs, null, null, null, cap - found);
                }
            } else if (needsDragonParts) {
                if (stream == null) stream = new SelectorCollectors.SingleEntityStream(sort, x, y, z, cs);
                stream.setUnorderedIndex(null);
                if (!stream.done) {
                    scanDragonParts(MODE_SINGLE, searchLevel, idx, x, y, z, cs, sb, hoistedObjs, null, null, stream, 1);
                }
            }
        }

        if (mode == MODE_COLLECT && unorderedSource) {
            recordUnorderedCollect(out, beforeSize, multiLevel, idx);
        }
        if (mode == MODE_SINGLE) {
            return finishSingle(sharedStream, stream != null ? stream.best : null);
        }
        return mode == MODE_COUNT ? found : 0;
    }

    private static void collectTopKEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            SelectorCollectors.TopKCollector topK
    ) {
        executeLevelQuery(MODE_TOPK, searchLevel, positiveType, requiredTags,
                x, y, z, cs, sb, hoistedObjs, null, topK, null, 0, false);
    }

    private static void collectMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            SelectorCollectors.LazyEntityList out,
            int collectCap,
            boolean multiLevel
    ) {
        executeLevelQuery(MODE_COLLECT, searchLevel, positiveType, requiredTags,
                x, y, z, cs, sb, hoistedObjs, out, null, null, collectCap, multiLevel);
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
        return executeLevelQuery(MODE_COUNT, searchLevel, positiveType, requiredTags,
                x, y, z, cs, sb, hoistedObjs, null, null, null, remainingCap, false);
    }

    private static Entity selectSingleEntityInLevel(
            ServerLevel searchLevel,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable SelectorCollectors.SingleEntityStream sharedStream
    ) {
        if (sharedStream != null && sharedStream.done) return sharedStream.best;
        executeLevelQuery(MODE_SINGLE, searchLevel, cs.positiveType, cs.plan.requiredTags(),
                x, y, z, cs, sb, hoistedObjs, null, null, sharedStream, 1, sharedStream != null);
        if (sharedStream != null) return sharedStream.best;
        Entity[] box = TL_SINGLE_OUT.get();
        Entity res = box[0];
        box[0] = null;
        return res;
    }

    /**
     * Zero-allocation single-entity streaming over a flat {@link Entity}[] bucket with optional
     * lazy {@code trackingOrder} tie-breaking for unordered {@code TagBucket} sources.
     */
    private static Entity streamSingleFromArray(
            Entity[] arr,
            ServerLevel searchLevel,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            CompiledSelector.TagMaskCache hoistedTm,
            int skipFlags,
            EntityIndexAccess tieBreakIdx
    ) {
        switch (cs.plan.sort()) {
            case ARBITRARY -> {
                for (int i = 0; i < arr.length; i++) {
                    Entity e = arr[i];
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        return e;
                    }
                }
                return null;
            }
            case NEAREST -> {
                Entity best = null;
                double bestDistSq = Double.POSITIVE_INFINITY;
                long bestSeq = -1L;
                for (int i = 0; i < arr.length; i++) {
                    Entity e = arr[i];
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        double d = e.distanceToSqr(ox, oy, oz);
                        if (best == null || d < bestDistSq) {
                            best = e;
                            bestDistSq = d;
                            bestSeq = -1L;
                            if (d == 0.0 && tieBreakIdx == null) return best;
                        } else if (d == bestDistSq && tieBreakIdx != null) {
                            if (bestSeq < 0L) bestSeq = trackingOrderOrMax(tieBreakIdx, best);
                            long seq = trackingOrderOrMax(tieBreakIdx, e);
                            if (seq < bestSeq) {
                                best = e;
                                bestSeq = seq;
                            }
                        }
                    }
                }
                return best;
            }
            case FURTHEST -> {
                Entity best = null;
                double bestDistSq = -1.0;
                long bestSeq = -1L;
                for (int i = 0; i < arr.length; i++) {
                    Entity e = arr[i];
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        double d = e.distanceToSqr(ox, oy, oz);
                        if (best == null || d > bestDistSq) {
                            best = e;
                            bestDistSq = d;
                            bestSeq = -1L;
                        } else if (d == bestDistSq && tieBreakIdx != null) {
                            if (bestSeq < 0L) bestSeq = trackingOrderOrMax(tieBreakIdx, best);
                            long seq = trackingOrderOrMax(tieBreakIdx, e);
                            if (seq < bestSeq) {
                                best = e;
                                bestSeq = seq;
                            }
                        }
                    }
                }
                return best;
            }
            case RANDOM -> {
                Entity best = null;
                int seen = 0;
                ThreadLocalRandom rnd = ThreadLocalRandom.current();
                for (int i = 0; i < arr.length; i++) {
                    Entity e = arr[i];
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
        return streamSingleFromIterable(source, searchLevel, ox, oy, oz, cs, sb, hoistedObjs, null, SKIP_NONE, null);
    }

    private static Entity streamSingleFromIterable(
            Iterable<Entity> source,
            ServerLevel searchLevel,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            CompiledSelector.TagMaskCache hoistedTm,
            int skipFlags,
            EntityIndexAccess tieBreakIdx
    ) {
        switch (cs.plan.sort()) {
            case ARBITRARY -> {
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        return e;
                    }
                }
                return null;
            }
            case NEAREST -> {
                Entity best = null;
                double bestDistSq = Double.POSITIVE_INFINITY;
                long bestSeq = -1L;
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        double d = e.distanceToSqr(ox, oy, oz);
                        if (best == null || d < bestDistSq) {
                            best = e;
                            bestDistSq = d;
                            bestSeq = -1L;
                            if (d == 0.0 && tieBreakIdx == null) return best;
                        } else if (d == bestDistSq && tieBreakIdx != null) {
                            if (bestSeq < 0L) bestSeq = trackingOrderOrMax(tieBreakIdx, best);
                            long seq = trackingOrderOrMax(tieBreakIdx, e);
                            if (seq < bestSeq) {
                                best = e;
                                bestSeq = seq;
                            }
                        }
                    }
                }
                return best;
            }
            case FURTHEST -> {
                Entity best = null;
                double bestDistSq = -1.0;
                long bestSeq = -1L;
                for (Entity e : source) {
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                        double d = e.distanceToSqr(ox, oy, oz);
                        if (best == null || d > bestDistSq) {
                            best = e;
                            bestDistSq = d;
                            bestSeq = -1L;
                        } else if (d == bestDistSq && tieBreakIdx != null) {
                            if (bestSeq < 0L) bestSeq = trackingOrderOrMax(tieBreakIdx, best);
                            long seq = trackingOrderOrMax(tieBreakIdx, e);
                            if (seq < bestSeq) {
                                best = e;
                                bestSeq = seq;
                            }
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
                    if (e.isAlive() && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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

    private static Entity selectSingleFast(
            ServerLevel level,
            Entity exec,
            double ox, double oy, double oz,
            CompiledSelector cs
    ) {
        if (cs.effectiveLimit == 0 || cs.impossibleDistance) return null;
        SelectorPlan plan = cs.plan;
        if (plan.base() == SelectorPlan.SelectorBase.SELF) {
            if (exec == null || (cs.worldLimited && exec.level() != level)) return null;
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = (needBoard && level != null) ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return null;
            return matchesFast(level, exec, ox, oy, oz, cs, sb, hoistedObjs) ? exec : null;
        }
        if (plan.base() == SelectorPlan.SelectorBase.NAMED_ENTITY) {
            return findByNameOrUuid(level, plan.namedTarget());
        }
        if (cs.playersOnly) {
            List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                    ? level.players()
                    : level.getServer().getPlayerList().getPlayers();
            if (players.isEmpty()) return null;
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return null;
            boolean reqAlive = cs.requiresAlive;
            return switch (plan.sort()) {
                case ARBITRARY -> {
                    for (int i = 0, n = players.size(); i < n; i++) {
                        ServerPlayer p = players.get(i);
                        if ((!reqAlive || p.isAlive()) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) yield p;
                    }
                    yield null;
                }
                case NEAREST -> {
                    Entity best = null;
                    double bestDistSq = Double.POSITIVE_INFINITY;
                    for (int i = 0, n = players.size(); i < n; i++) {
                        ServerPlayer p = players.get(i);
                        if ((!reqAlive || p.isAlive()) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
                        if ((!reqAlive || p.isAlive()) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
                        if ((!reqAlive || p.isAlive()) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                            if (rnd.nextInt(++seen) == 0) {
                                best = p;
                            }
                        }
                    }
                    yield best;
                }
            };
        }
        boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
        if (cs.worldLimited || level.getServer() == null) {
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return null;
            return selectSingleEntityInLevel(level, ox, oy, oz, cs, sb, hoistedObjs, null);
        }
        ServerScoreboard baseSb = needBoard ? level.getScoreboard() : null;
        Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
        SelectorCollectors.SingleEntityStream stream = new SelectorCollectors.SingleEntityStream(plan.sort(), ox, oy, oz, cs);
        int levelOrd = 0;
        for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
            if (plan.sort() == SelectorPlan.SelectorSort.NEAREST && stream.best != null && stream.bestDistSq == 0.0) {
                return stream.best;
            }
            stream.beginLevel(levelOrd++);
            ServerScoreboard curSb = needBoard ? searchLevel.getScoreboard() : null;
            Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
            if (curObjs == null) continue;
            selectSingleEntityInLevel(searchLevel, ox, oy, oz, cs, curSb, curObjs, stream);
            if (stream.done) return stream.best;
        }
        return stream.best;
    }

    static boolean matchesFast(ServerLevel level, Entity e, double x, double y, double z, CompiledSelector cs) {
        return matchesFast(level, e, x, y, z, cs, null, null, null, SKIP_NONE);
    }

    static boolean matchesFast(
            ServerLevel level,
            Entity e,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs
    ) {
        return matchesFast(level, e, x, y, z, cs, sb, hoistedObjs, null, SKIP_NONE);
    }

    static boolean matchesFast(
            ServerLevel level,
            Entity e,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            CompiledSelector.TagMaskCache hoistedTagMask,
            int skipFlags
    ) {
        // 1. Cheapest type, gamemode & XP-level checks (reference equality, instanceof, bitmask, primitive int)
        EntityType<?> et = null;
        if (cs.positiveType != null && (skipFlags & SKIP_POSITIVE_TYPE) == 0) {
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
            if (gt == null || (cs.gamemodeAllowedMask & SelectorCompiler.gamemodeBitForType(gt)) == 0) return false;
        }
        if (cs.hasLevelFilter) {
            if (!(e instanceof ServerPlayer sp)) return false;
            int xpLevel = sp.experienceLevel;
            if (xpLevel < cs.levelMin || xpLevel > cs.levelMax) return false;
        }

        // 2. Pure primitive double geometry checks (delta box & pre-squared distance bounds)
        if (cs.hasDeltaBox && (skipFlags & SKIP_DELTA_BOX) == 0) {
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
        if (posTypeTags.length > 0 && (skipFlags & SKIP_POSITIVE_TYPE_TAGS) == 0) {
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

        // 5. Entity tag set checks (256-bit inline + 4096-bit ObservingTagSet bitset fast path; zero HashSet.contains!)
        if (cs.hasTagFilters && (skipFlags & SKIP_ALL_TAGS) == 0) {
            boolean skipReq = (skipFlags & SKIP_REQUIRED_TAGS) != 0;
            Set<String> tags = e.getTags();
            if (!skipReq) {
                if (cs.requireNoTags && !tags.isEmpty()) return false;
                if (cs.requireAnyTag && tags.isEmpty()) return false;
            }
            if ((!skipReq && cs.requiredTagsArr.length > 0) || cs.excludedTagsArr.length > 0) {
                CompiledSelector.TagMaskCache tm = hoistedTagMask;
                if (tm == null && tags instanceof ObservingTagSet) {
                    ServerLevel tagLevel = (e.level() instanceof ServerLevel esl) ? esl : level;
                    tm = cs.resolveTagMask(tagLevel);
                }
                if (tm != null && tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(tm.index)) {
                    if (skipReq) {
                        if (cs.excludedTagsArr.length > 0 && !tm.emptyNoop) {
                            if (!obs.matchesExcludedTagMasks(tm.exc0, tm.exc1, tm.exc2, tm.exc3)) return false;
                            int[] exExc = tm.extraExcIds;
                            if (exExc != null) {
                                for (int i = 0; i < exExc.length; i++) {
                                    if (obs.hasTagBit(exExc[i])) return false;
                                }
                            }
                            String[] fbExc = tm.fallbackExc;
                            if (fbExc != null && !obs.isEmpty()) {
                                for (int i = 0; i < fbExc.length; i++) {
                                    if (obs.contains(fbExc[i])) return false;
                                }
                            }
                        }
                    } else {
                        if (tm.impossible) return false;
                        if (!tm.emptyNoop) {
                            if (!obs.matchesTagMasks(tm.req0, tm.req1, tm.req2, tm.req3,
                                    tm.exc0, tm.exc1, tm.exc2, tm.exc3)) return false;
                            int[] exReq = tm.extraReqIds;
                            if (exReq != null) {
                                for (int i = 0; i < exReq.length; i++) {
                                    if (!obs.hasTagBit(exReq[i])) return false;
                                }
                            }
                            int[] exExc = tm.extraExcIds;
                            if (exExc != null) {
                                for (int i = 0; i < exExc.length; i++) {
                                    if (obs.hasTagBit(exExc[i])) return false;
                                }
                            }
                            String[] fbReq = tm.fallbackReq;
                            if (fbReq != null) {
                                for (int i = 0; i < fbReq.length; i++) {
                                    if (!obs.contains(fbReq[i])) return false;
                                }
                            }
                            String[] fbExc = tm.fallbackExc;
                            if (fbExc != null && !obs.isEmpty()) {
                                for (int i = 0; i < fbExc.length; i++) {
                                    if (obs.contains(fbExc[i])) return false;
                                }
                            }
                        }
                    }
                } else {
                    if (!skipReq) {
                        String[] reqs = cs.requiredTagsArr;
                        if (reqs.length > 0) {
                            if (tags.size() < reqs.length) return false;
                            for (int i = 0; i < reqs.length; i++) {
                                if (!tags.contains(reqs[i])) return false;
                            }
                        }
                    }
                    String[] excs = cs.excludedTagsArr;
                    if (excs.length > 0 && !tags.isEmpty()) {
                        for (int i = 0; i < excs.length; i++) {
                            if (tags.contains(excs[i])) return false;
                        }
                    }
                }
            }
        }

        // 6. Scoreboard checks (O(1) entity-cached TrackablePlayerScores BEFORE team/name string checks!)
        if (cs.scoreFilterObjs.length > 0) {
            ScoreRange[] ranges = cs.scoreFilterRanges;
            if (hoistedObjs != null) {
                if (sb instanceof TrackableScoreboard tsb) {
                    TrackablePlayerScores ps = ScoreRuntimeOps.resolveEntityPlayerScoresDrained(sb, tsb, e);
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

        // 7. Team (O(1) cachedTeam on Entity) & display name string checks
        if (cs.hasTeamFilter) {
            //? if <1.21.5 {
            //if (!(e instanceof LivingEntity)) return false;
            //? }
            PlayerTeam team = getEntityTeamFast(level, sb, e);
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

        // 8. NBT and predicate checks (most expensive — always evaluated last)
        SelectorCompiler.FastNbtFilter[] nbtArr = cs.nbtFiltersArr;
        if (nbtArr.length > 0) {
            for (int i = 0; i < nbtArr.length; i++) {
                SelectorCompiler.FastNbtFilter f = nbtArr[i];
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

    public static boolean hasAnyEntity(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        CompiledSelector cs = resolveCompiledSelector(level, selectorPlanObj);
        return countEntitiesCapped(level, exec, x, y, z, cs, Math.min(cs.effectiveLimit, 1)) > 0;
    }

    public static int countEntities(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            Object selectorPlanObj
    ) {
        CompiledSelector cs = resolveCompiledSelector(level, selectorPlanObj);
        return countEntitiesCapped(level, exec, x, y, z, cs, cs.effectiveLimit);
    }

    private static int countEntitiesCapped(
            ServerLevel level,
            Entity exec,
            double x, double y, double z,
            CompiledSelector cs,
            int cap
    ) {
        SelectorPlan plan = cs.plan;
        if (!cs.fastPath) {
            return selectEntitiesCompiled(level, exec, x, y, z, cs, false).size();
        }
        if (cap == 0 || cs.impossibleDistance) return 0;
        double ox = cs.hasSelX ? cs.selX : x;
        double oy = cs.hasSelY ? cs.selY : y;
        double oz = cs.hasSelZ ? cs.selZ : z;
        if (plan.base() == SelectorPlan.SelectorBase.SELF) {
            if (exec == null || (cs.worldLimited && exec.level() != level)) return 0;
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = (needBoard && level != null) ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            return (hoistedObjs != null && matchesFast(level, exec, ox, oy, oz, cs, sb, hoistedObjs)) ? 1 : 0;
        }
        if (plan.base() == SelectorPlan.SelectorBase.NAMED_ENTITY) {
            return findByNameOrUuid(level, plan.namedTarget()) != null ? 1 : 0;
        }
        if (cs.playersOnly) {
            List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                    ? level.players()
                    : level.getServer().getPlayerList().getPlayers();
            if (players.isEmpty()) return 0;
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return 0;
            int count = 0;
            boolean reqAlive = cs.requiresAlive;
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                if ((!reqAlive || p.isAlive()) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
                    if (++count >= cap) return cap;
                }
            }
            return count;
        }
        boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
        if (cs.worldLimited || level.getServer() == null) {
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return 0;
            return countMatchingEntitiesInLevel(
                    level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, cap);
        }
        ServerScoreboard baseSb = needBoard ? level.getScoreboard() : null;
        Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
        int total = 0;
        for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
            ServerScoreboard curSb = needBoard ? searchLevel.getScoreboard() : null;
            Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
            if (curObjs == null) continue;
            total += countMatchingEntitiesInLevel(
                    searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, cap - total);
            if (total >= cap) return cap;
        }
        return total;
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
            case EntityRef.MacroEntity me -> resolveMacroSingleEntity(
                    level, exec, x, y, z, resolveMacroEntityTarget(me, macroArgs, paramNames));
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
            return resolveMacroEntities(level, exec, x, y, z, resolveMacroEntityTarget(me, macroArgs, paramNames));
        }
        Entity e = resolveEntityRef(ref, level, exec, x, y, z, macroArgs, paramNames);
        return e == null ? List.of() : List.of(e);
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

    public static Entity resolveEntityByName(
            ServerLevel level, Entity exec, double x, double y, double z, String targetName
    ) {
        return resolveMacroSingleEntity(level, exec, x, y, z, targetName);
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
                List<? extends Entity> found = findEntitiesWithView(es, level, exec, x, y, z);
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
                List<? extends Entity> found = findEntitiesWithView(es, level, exec, x, y, z);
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
        // Fast zero-alloc canonical lowercase UUID parse (rejects any non-[0-9a-f-] char and wrong length).
        UUID parsedUuid = HolderBucketIndex.tryParseUuid(nameOrUuid);
        if (parsedUuid != null) {
            return lookupEntityByUuid(level, parsedUuid);
        }
        // Fail-closed control-char guard BEFORE uppercase UUID fallback, player lookup, or selector parse.
        for (int i = 0; i < nameOrUuid.length(); i++) {
            char c = nameOrUuid.charAt(i);
            if (c == '\n' || c == '\r' || c == '\0') return null;
        }
        if (nameOrUuid.length() == 36
                && nameOrUuid.charAt(8) == '-' && nameOrUuid.charAt(13) == '-'
                && nameOrUuid.charAt(18) == '-' && nameOrUuid.charAt(23) == '-') {
            try {
                return lookupEntityByUuid(level, UUID.fromString(nameOrUuid));
            } catch (IllegalArgumentException ignored) {
                // Not a valid UUID; fall through to player name lookup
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
                List<? extends Entity> found = findEntitiesWithView(es, level, exec, x, y, z);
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
                //? if >=1.20.5 {
                Entity l = (exec instanceof Leashable le) ? le.getLeashHolder() : null;
                //? } else {
                //Entity l = (exec instanceof Mob mob) ? mob.getLeashHolder() : null;
                //? }
                yield l == null ? List.of() : List.of(l);
            }
        };
    }
}
