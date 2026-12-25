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
import com.mcfjit.turbo.nbt.EntityNbtFilterBridge;
import com.mojang.brigadier.StringReader;
import it.unimi.dsi.fastutil.longs.Long2ObjectMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenHashSet;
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
import net.minecraft.world.entity.boss.enderdragon.EnderDragon;
import net.minecraft.world.entity.decoration.GlowItemFrame;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.item.FallingBlockEntity;
import net.minecraft.world.entity.item.ItemEntity;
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

import java.io.Serializable;
import java.lang.invoke.SerializedLambda;
import java.lang.reflect.Method;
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

    /** Maximum section volume eligible for direct flat {@code EntitySectionStorage} spatial iteration. */
    static final long DIRECT_SPATIAL_MAX_SECTION_VOLUME = 256L;

    /** Maximum {@code limit=K} eligible for streaming bounded Top-K selection on {@code sort=nearest/furthest}. */
    static final int TOP_K_MAX_LIMIT = 64;

    // ---- Mod-safe megamorphic-free Entity.isAlive() fast path ----
    static final byte ALIVE_KIND_ENTITY = 0; // !e.isRemoved()
    static final byte ALIVE_KIND_LIVING = 1; // !e.isRemoved() && ((LivingEntity) e).getHealth() > 0.0F
    static final byte ALIVE_KIND_CUSTOM = 2; // custom override -> e.isAlive()

    @FunctionalInterface
    private interface EntityBoolRef extends Serializable {
        boolean test(Entity e);
    }

    @FunctionalInterface
    private interface LivingFloatRef extends Serializable {
        float get(LivingEntity e);
    }

    static final @Nullable String IS_ALIVE_METHOD_NAME =
            resolveMethodRefName((EntityBoolRef) Entity::isAlive, Entity.class, boolean.class);
    static final @Nullable String GET_HEALTH_METHOD_NAME =
            resolveMethodRefName((LivingFloatRef) LivingEntity::getHealth, LivingEntity.class, float.class);

    @Nullable
    private static String resolveMethodRefName(Serializable ref, Class<?> expectedOwner, Class<?> expectedReturn) {
        try {
            Method writeReplace = ref.getClass().getDeclaredMethod("writeReplace");
            writeReplace.setAccessible(true);
            Object ser = writeReplace.invoke(ref);
            if (ser instanceof SerializedLambda sl) {
                String name = sl.getImplMethodName();
                if (name != null && !name.isEmpty() && name.indexOf('$') < 0) {
                    Method m = expectedOwner.getDeclaredMethod(name);
                    if (m.getParameterCount() == 0 && m.getReturnType() == expectedReturn) {
                        return name;
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static final ClassValue<Byte> ALIVE_KIND = new ClassValue<>() {
        @Override
        protected Byte computeValue(Class<?> type) {
            if (IS_ALIVE_METHOD_NAME == null || !Entity.class.isAssignableFrom(type)) {
                return ALIVE_KIND_CUSTOM;
            }
            try {
                Class<?> isAliveDecl = type.getMethod(IS_ALIVE_METHOD_NAME).getDeclaringClass();
                if (isAliveDecl == Entity.class) {
                    return ALIVE_KIND_ENTITY;
                }
                if (isAliveDecl == LivingEntity.class
                        && LivingEntity.class.isAssignableFrom(type)
                        && GET_HEALTH_METHOD_NAME != null) {
                    Class<?> getHealthDecl = type.getMethod(GET_HEALTH_METHOD_NAME).getDeclaringClass();
                    if (getHealthDecl == LivingEntity.class) {
                        return ALIVE_KIND_LIVING;
                    }
                }
                return ALIVE_KIND_CUSTOM;
            } catch (NoSuchMethodException e) {
                return ALIVE_KIND_CUSTOM;
            }
        }
    };

    static byte classifyAliveKind(Class<?> type) {
        return ALIVE_KIND.get(type);
    }

    /**
     * Zero-allocation, mod-safe replacement for megamorphic {@link Entity#isAlive()}:
     * eliminates C2 vtable stub misses across 30+ {@link Entity} subclasses by routing
     * standard non-living entities to final {@link Entity#isRemoved()}, standard {@link LivingEntity}
     * subclasses to monomorphic {@link LivingEntity#getHealth()}, and custom modded overrides to
     * {@link Entity#isAlive()}.
     */
    static boolean fastIsAlive(Entity e) {
        byte kind = ALIVE_KIND.get(e.getClass());
        if (kind == ALIVE_KIND_ENTITY) {
            return !e.isRemoved();
        }
        if (kind == ALIVE_KIND_LIVING) {
            return !e.isRemoved() && ((LivingEntity) e).getHealth() > 0.0F;
        }
        return e.isAlive();
    }

    /**
     * Ultra-fast overload when the selector statically constrains {@code positiveType} to a known
     * non-living Vanilla {@link Entity} class (e.g. {@code Marker}, {@code ItemDisplay}, {@code ItemEntity}):
     * checks exact class identity + final {@link Entity#isRemoved()} with zero {@code ClassValue} lookup.
     */
    static boolean fastIsAlive(Entity e, @Nullable Class<?> knownNonLivingClass) {
        if (knownNonLivingClass != null && e.getClass() == knownNonLivingClass) {
            return !e.isRemoved();
        }
        return fastIsAlive(e);
    }

    private static final class NonLivingTypeClasses {
        static final IdentityHashMap<EntityType<?>, Class<?>> MAP = build();

        private static IdentityHashMap<EntityType<?>, Class<?>> build() {
            IdentityHashMap<EntityType<?>, Class<?>> m = new IdentityHashMap<>(16);
            putIfStandard(m, EntityType.MARKER, Marker.class);
            putIfStandard(m, EntityType.ITEM_DISPLAY, Display.ItemDisplay.class);
            putIfStandard(m, EntityType.BLOCK_DISPLAY, Display.BlockDisplay.class);
            putIfStandard(m, EntityType.TEXT_DISPLAY, Display.TextDisplay.class);
            putIfStandard(m, EntityType.INTERACTION, Interaction.class);
            putIfStandard(m, EntityType.ITEM, ItemEntity.class);
            putIfStandard(m, EntityType.EXPERIENCE_ORB, ExperienceOrb.class);
            putIfStandard(m, EntityType.AREA_EFFECT_CLOUD, AreaEffectCloud.class);
            putIfStandard(m, EntityType.FALLING_BLOCK, FallingBlockEntity.class);
            putIfStandard(m, EntityType.ITEM_FRAME, ItemFrame.class);
            putIfStandard(m, EntityType.GLOW_ITEM_FRAME, GlowItemFrame.class);
            return m;
        }

        private static void putIfStandard(
                IdentityHashMap<EntityType<?>, Class<?>> m, EntityType<?> et, Class<?> cls
        ) {
            if (et != null && ALIVE_KIND.get(cls) == ALIVE_KIND_ENTITY) {
                m.put(et, cls);
            }
        }
    }

    @Nullable
    static Class<?> resolveKnownNonLivingClass(@Nullable EntityType<?> positiveType) {
        if (positiveType == null) return null;
        return NonLivingTypeClasses.MAP.get(positiveType);
    }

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

    static void clearThreadLocals() {
        TL_SELECTOR_CSS_VIEW.remove();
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

    private record FastNbtFilter(boolean negated, Predicate<Entity> predicate) {}

    /** Link-time bound {@link com.mcfjit.ir.model.ScoreHolder.Selected} stored directly in hidden-class {@code classData}. */
    record LinkedSelectedScoreHolder(CompiledSelector compiled) {}

    /**
     * Link-time bound {@link ScoreSlot} with optional precompiled {@link CompiledSelector} and a
     * 1-slot generation-validated {@link Objective} cache for zero-hash {@code scoreOpComplex}.
     */
    static final class LinkedScoreSlot {
        private final ScoreSlot raw;
        private final CompiledSelector compiled;
        volatile ServerScoreboard cachedBoard;
        volatile long cachedObjGen;
        volatile Objective cachedObj;
        volatile boolean cachedTracked;
        volatile boolean cachedReadOnly;
        volatile boolean cachedAbsent;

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
        final boolean singleRequiredTagOnly;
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
        final boolean requiresAlive;
        final boolean playersOnly;
        final boolean canMatchDragonPart;
        final boolean hasHolderReverseFilter;
        final boolean simpleSpatialTagOnly;
        @Nullable
        final Class<?> knownNonLivingClass;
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
            this.knownNonLivingClass = resolveKnownNonLivingClass(positiveType);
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
     * Compiles a {@link SelectorPlan} for a link-time bound {@code DirectNativeLeaf} without inserting
     * into {@link ServerRuntimeCaches#HEADLESS_FALLBACK}.
     */
    static CompiledSelector buildCompiledSelectorForLeaf(SelectorPlan plan) {
        return buildCompiledSelector(ServerRuntimeCaches.HEADLESS_FALLBACK, plan);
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

    private static int[] parseNonNegativeIntRange(String v) {
        try {
            int dots = v.indexOf("..");
            int lo, hi;
            if (dots < 0) {
                int n = Integer.parseInt(v);
                if (n < 0) return null;
                lo = n;
                hi = n;
            } else {
                String loStr = v.substring(0, dots).trim();
                String hiStr = v.substring(dots + 2).trim();
                if (loStr.isEmpty() && hiStr.isEmpty()) return null;
                lo = loStr.isEmpty() ? Integer.MIN_VALUE : Integer.parseInt(loStr);
                hi = hiStr.isEmpty() ? Integer.MAX_VALUE : Integer.parseInt(hiStr);
                if ((!loStr.isEmpty() && lo < 0) || (!hiStr.isEmpty() && hi < 0) || lo > hi) return null;
            }
            return new int[]{lo, hi};
        } catch (NumberFormatException e) {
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
        boolean hasLevelFilter = false;
        int levelMin = 0;
        int levelMax = Integer.MAX_VALUE;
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
                            case "level" -> {
                                if (hasLevelFilter) {
                                    needsVanilla = true;
                                } else {
                                    int[] mm = parseNonNegativeIntRange(v);
                                    if (mm == null) needsVanilla = true;
                                    else {
                                        hasLevelFilter = true;
                                        levelMin = mm[0];
                                        levelMax = mm[1];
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
                        false, 0, Integer.MAX_VALUE,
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
                        false, 0, Integer.MAX_VALUE,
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
                hasLevelFilter, levelMin, levelMax,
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
        ScoreRuntimeOps.drainIfActive(sb);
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
            ScoreRuntimeOps.drainIfActive(sb);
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

    /**
     * Drives {@code collectMatchingEntitiesInLevel} from a score/team {@link HolderBucketIndex},
     * preserving exact Vanilla {@code onTrackingStart} order when {@code sort == ARBITRARY}.
     * Returns {@code false} ONLY if a mocked stub {@code ServerLevel} throws NPE on {@code getEntity(UUID)}.
     */
    private static boolean tryDriveCollectFromHolderBucket(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            HolderBucketIndex bucket,
            boolean isTeamDriver,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            List<Entity> out,
            int collectCap
    ) {
        boolean needTrackingOrder = cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY && idx != null;
        int remaining = collectCap - out.size();
        if (remaining <= 0) return true;

        Entity firstMatch = null;
        ArrayList<Entity> orderedMatches = null;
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
                        return false;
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
                if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (!needTrackingOrder) {
                        out.add(e);
                        if (out.size() >= collectCap) return true;
                    } else if (firstMatch == null) {
                        firstMatch = e;
                    } else {
                        if (orderedMatches == null) {
                            orderedMatches = new ArrayList<>(8);
                            orderedMatches.add(firstMatch);
                        }
                        orderedMatches.add(e);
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
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(searchLevel, p, x, y, z, cs, sb, hoistedObjs)) {
                    if (!needTrackingOrder) {
                        out.add(p);
                        if (out.size() >= collectCap) return true;
                    } else if (firstMatch == null) {
                        firstMatch = p;
                    } else {
                        if (orderedMatches == null) {
                            orderedMatches = new ArrayList<>(8);
                            orderedMatches.add(firstMatch);
                        }
                        orderedMatches.add(p);
                    }
                }
            }
            if (idx != null) {
                Collection<Entity> customNames = idx.customScoreboardNameEntities();
                if (!customNames.isEmpty()) {
                    for (Entity e : customNames) {
                        if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                            if (!needTrackingOrder) {
                                out.add(e);
                                if (out.size() >= collectCap) return true;
                            } else if (firstMatch == null) {
                                firstMatch = e;
                            } else {
                                if (orderedMatches == null) {
                                    orderedMatches = new ArrayList<>(8);
                                    orderedMatches.add(firstMatch);
                                }
                                orderedMatches.add(e);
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
                    if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                        if (!needTrackingOrder) {
                            out.add(e);
                            if (out.size() >= collectCap) return true;
                        } else if (firstMatch == null) {
                            firstMatch = e;
                        } else {
                            if (orderedMatches == null) {
                                orderedMatches = new ArrayList<>(8);
                                orderedMatches.add(firstMatch);
                            }
                            orderedMatches.add(e);
                        }
                    }
                }
            }
        }

        if (needTrackingOrder) {
            if (orderedMatches != null) {
                orderedMatches.sort((a, b) -> Long.compare(idx.trackingOrder(a), idx.trackingOrder(b)));
                int take = Math.min(remaining, orderedMatches.size());
                for (int i = 0; i < take; i++) {
                    out.add(orderedMatches.get(i));
                }
            } else if (firstMatch != null) {
                out.add(firstMatch);
            }
        }
        return true;
    }

    /**
     * Drives {@code countMatchingEntitiesInLevel} from a score/team {@link HolderBucketIndex}
     * with zero sorting and zero collection allocations. Returns {@code -1} ONLY on stub NPE.
     */
    private static int tryDriveCountFromHolderBucket(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            HolderBucketIndex bucket,
            boolean isTeamDriver,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            int remainingCap
    ) {
        int found = 0;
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
                if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (++found >= remainingCap) return found;
                }
            }
        }
        if (hasNonUuid) {
            List<ServerPlayer> players = searchLevel.players();
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                String pName = p.getScoreboardName();
                if (!bucket.containsNonUuid(pName) && !bucket.containsEntityUuid(p.getUUID())) continue;
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(searchLevel, p, x, y, z, cs, sb, hoistedObjs)) {
                    if (++found >= remainingCap) return found;
                }
            }
            if (idx != null) {
                Collection<Entity> customNames = idx.customScoreboardNameEntities();
                if (!customNames.isEmpty()) {
                    for (Entity e : customNames) {
                        if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                            if (++found >= remainingCap) return found;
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
                    if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                        if (++found >= remainingCap) return found;
                    }
                }
            }
        }
        return found;
    }

    /**
     * Drives {@code selectSingleEntityInLevel} from a score/team {@link HolderBucketIndex},
     * streaming zero-allocation minimum-{@code trackingOrder} for {@code ARBITRARY} or direct
     * {@link SingleEntityStream} offering for {@code NEAREST}/{@code FURTHEST}/{@code RANDOM}.
     */
    private static boolean tryDriveSingleFromHolderBucket(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            HolderBucketIndex bucket,
            boolean isTeamDriver,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            SingleEntityStream stream
    ) {
        boolean needMinTrackingOrder = cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY && idx != null;
        Entity minOrderBest = null;
        long minOrderSeq = Long.MAX_VALUE;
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
                        return false;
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
                if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (needMinTrackingOrder) {
                        long seq = idx.trackingOrder(e);
                        if (minOrderBest == null || seq < minOrderSeq) {
                            minOrderBest = e;
                            minOrderSeq = seq;
                        }
                    } else if (stream.offer(e)) {
                        return true;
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
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(searchLevel, p, x, y, z, cs, sb, hoistedObjs)) {
                    if (needMinTrackingOrder) {
                        long seq = idx.trackingOrder(p);
                        if (minOrderBest == null || seq < minOrderSeq) {
                            minOrderBest = p;
                            minOrderSeq = seq;
                        }
                    } else if (stream.offer(p)) {
                        return true;
                    }
                }
            }
            if (idx != null) {
                Collection<Entity> customNames = idx.customScoreboardNameEntities();
                if (!customNames.isEmpty()) {
                    for (Entity e : customNames) {
                        if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                            if (needMinTrackingOrder) {
                                long seq = idx.trackingOrder(e);
                                if (minOrderBest == null || seq < minOrderSeq) {
                                    minOrderBest = e;
                                    minOrderSeq = seq;
                                }
                            } else if (stream.offer(e)) {
                                return true;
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
                    if ((!reqAlive || fastIsAlive(e, cs.knownNonLivingClass)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                        if (needMinTrackingOrder) {
                            long seq = idx.trackingOrder(e);
                            if (minOrderBest == null || seq < minOrderSeq) {
                                minOrderBest = e;
                                minOrderSeq = seq;
                            }
                        } else if (stream.offer(e)) {
                            return true;
                        }
                    }
                }
            }
        }
        if (needMinTrackingOrder && minOrderBest != null) {
            stream.offer(minOrderBest);
        }
        return true;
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
        private EntityIndexAccess unorderedIdx;

        void markUnordered(EntityIndexAccess idx) {
            this.unorderedIdx = idx;
        }

        void sortTailByTrackingOrder(int fromIndex, EntityIndexAccess idx) {
            if (idx == null || list == null) return;
            int sz = list.size();
            if (sz - fromIndex > 1) {
                list.subList(fromIndex, sz).sort((a, b) -> Long.compare(
                        trackingOrderOrMax(idx, a), trackingOrderOrMax(idx, b)));
            }
        }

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

        void truncateTo(int targetSize) {
            if (targetSize <= 0) {
                first = null;
                list = null;
            } else if (list != null) {
                int sz = list.size();
                if (sz > targetSize) {
                    list.subList(targetSize, sz).clear();
                }
            }
        }

        @Override
        public int size() {
            return list != null ? list.size() : (first != null ? 1 : 0);
        }

        List<Entity> finish(SelectorPlan plan, int limit, double ox, double oy, double oz) {
            if (list == null) {
                return first == null ? List.of() : List.of(first);
            }
            return finalizeSelection(list, plan, limit, ox, oy, oz, unorderedIdx);
        }
    }

    /**
     * Bounded streaming Top-K collector for {@code sort=nearest} / {@code sort=furthest} with
     * {@code 2 <= limit <= TOP_K_MAX_LIMIT}: maintains a compact L1-resident sorted array with a
     * dynamically shrinking {@code cutoffDistSq} that rejects distant candidates in 1 double compare
     * without growing a match list or sorting all N matches, while preserving exact lazy
     * {@code trackingOrder} and cross-level tie-breaking.
     */
    private static final class TopKCollector {
        final int k;
        final boolean nearest;
        final double ox, oy, oz;
        final Entity[] ents;
        final double[] dists;
        long[] orders;
        final int[] levelOrds;
        final boolean multiLevel;
        int size;
        double cutoffDistSq;
        EntityIndexAccess unorderedIdx;
        int levelOrd;

        TopKCollector(
                int k, boolean nearest,
                double ox, double oy, double oz,
                double initialMaxDistSq, boolean multiLevel
        ) {
            this.k = k;
            this.nearest = nearest;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.ents = new Entity[k];
            this.dists = new double[k];
            this.multiLevel = multiLevel;
            this.levelOrds = multiLevel ? new int[k] : null;
            this.cutoffDistSq = nearest ? initialMaxDistSq : -1.0;
        }

        void beginLevel(int levelOrd) {
            this.levelOrd = levelOrd;
            this.unorderedIdx = null;
        }

        void setUnorderedIndex(@Nullable EntityIndexAccess idx) {
            this.unorderedIdx = idx;
        }

        boolean isFull() {
            return size == k;
        }

        private long getOrResolveOrder(int idx, EntityIndexAccess uIdx) {
            if (orders == null) {
                orders = new long[k];
                Arrays.fill(orders, -1L);
            }
            long o = orders[idx];
            if (o < 0L) {
                o = trackingOrderOrMax(uIdx, ents[idx]);
                orders[idx] = o;
            }
            return o;
        }

        boolean offer(Entity e) {
            double dx = e.getX() - ox;
            double dy = e.getY() - oy;
            double dz = e.getZ() - oz;
            return offerWithDist(e, dx * dx + dy * dy + dz * dz);
        }

        boolean offerWithDist(Entity e, double d) {
            int sz = this.size;
            EntityIndexAccess uIdx = this.unorderedIdx;
            long eo = -1L;
            if (sz == k) {
                double worstD = dists[k - 1];
                if (nearest) {
                    if (d > worstD) return false;
                    if (d == worstD) {
                        if (uIdx == null) return false;
                        if (multiLevel && levelOrd != levelOrds[k - 1]) return false;
                        eo = trackingOrderOrMax(uIdx, e);
                        if (eo >= getOrResolveOrder(k - 1, uIdx)) return false;
                    }
                } else {
                    if (d < worstD) return false;
                    if (d == worstD) {
                        if (uIdx == null) return false;
                        if (multiLevel && levelOrd != levelOrds[k - 1]) return false;
                        eo = trackingOrderOrMax(uIdx, e);
                        if (eo >= getOrResolveOrder(k - 1, uIdx)) return false;
                    }
                }
                int p = k - 1;
                while (p > 0) {
                    double prevD = dists[p - 1];
                    if (nearest ? (d < prevD) : (d > prevD)) {
                        ents[p] = ents[p - 1];
                        dists[p] = prevD;
                        if (orders != null) orders[p] = orders[p - 1];
                        if (multiLevel) levelOrds[p] = levelOrds[p - 1];
                        p--;
                    } else if (d == prevD && uIdx != null && (!multiLevel || levelOrd == levelOrds[p - 1])) {
                        if (eo < 0L) eo = trackingOrderOrMax(uIdx, e);
                        long po = getOrResolveOrder(p - 1, uIdx);
                        if (eo < po) {
                            ents[p] = ents[p - 1];
                            dists[p] = prevD;
                            orders[p] = po;
                            if (multiLevel) levelOrds[p] = levelOrds[p - 1];
                            p--;
                        } else {
                            break;
                        }
                    } else {
                        break;
                    }
                }
                ents[p] = e;
                dists[p] = d;
                if (orders != null) orders[p] = eo;
                if (multiLevel) levelOrds[p] = levelOrd;
                cutoffDistSq = dists[k - 1];
                return true;
            }
            int p = sz;
            while (p > 0) {
                double prevD = dists[p - 1];
                if (nearest ? (d < prevD) : (d > prevD)) {
                    ents[p] = ents[p - 1];
                    dists[p] = prevD;
                    if (orders != null) orders[p] = orders[p - 1];
                    if (multiLevel) levelOrds[p] = levelOrds[p - 1];
                    p--;
                } else if (d == prevD && uIdx != null && (!multiLevel || levelOrd == levelOrds[p - 1])) {
                    if (eo < 0L) eo = trackingOrderOrMax(uIdx, e);
                    long po = getOrResolveOrder(p - 1, uIdx);
                    if (eo < po) {
                        ents[p] = ents[p - 1];
                        dists[p] = prevD;
                        orders[p] = po;
                        if (multiLevel) levelOrds[p] = levelOrds[p - 1];
                        p--;
                    } else {
                        break;
                    }
                } else {
                    break;
                }
            }
            ents[p] = e;
            dists[p] = d;
            if (orders != null) orders[p] = eo;
            if (multiLevel) levelOrds[p] = levelOrd;
            sz++;
            this.size = sz;
            if (sz == k) {
                cutoffDistSq = dists[k - 1];
            }
            return true;
        }

        List<Entity> finish() {
            int sz = this.size;
            if (sz == 0) return List.of();
            if (sz == 1) return List.of(ents[0]);
            ArrayList<Entity> out = new ArrayList<>(sz);
            for (int i = 0; i < sz; i++) {
                out.add(ents[i]);
            }
            return out;
        }
    }

    private static final class SpatialTopKCollector extends AbstractList<Entity> implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        private final CompiledSelector.TagMaskCache hoistedTm;
        private final int skipFlags;
        private final TopKCollector topK;
        boolean predInvoked;

        SpatialTopKCollector(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs,
                @Nullable CompiledSelector.TagMaskCache hoistedTm,
                TopKCollector topK
        ) {
            this.searchLevel = searchLevel;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.hoistedTm = hoistedTm != null ? hoistedTm : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
            this.skipFlags = cs.positiveType != null ? SKIP_POSITIVE_TYPE : SKIP_NONE;
            this.topK = topK;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            if (topK.isFull()) {
                double dx = e.getX() - ox;
                double dy = e.getY() - oy;
                double dz = e.getZ() - oz;
                double d = dx * dx + dy * dy + dz * dz;
                if (topK.nearest ? (d >= topK.cutoffDistSq) : (d <= topK.cutoffDistSq)) {
                    return false;
                }
                if (fastIsAlive(e, cs.knownNonLivingClass)
                        && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                    topK.offerWithDist(e, d);
                }
                return false;
            }
            if (fastIsAlive(e, cs.knownNonLivingClass)
                    && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                topK.offer(e);
            }
            return false;
        }

        @Override
        public boolean add(Entity e) {
            return true;
        }

        @Override
        public Entity get(int index) {
            throw new IndexOutOfBoundsException(index);
        }

        @Override
        public int size() {
            return 0;
        }
    }

    private static final class SpatialMatchPredicate implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        private final CompiledSelector.TagMaskCache hoistedTm;
        private final int skipFlags;
        boolean predInvoked;

        SpatialMatchPredicate(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs,
                @Nullable CompiledSelector.TagMaskCache hoistedTm
        ) {
            this.searchLevel = searchLevel;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.hoistedTm = hoistedTm != null ? hoistedTm : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
            this.skipFlags = cs.positiveType != null ? SKIP_POSITIVE_TYPE : SKIP_NONE;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            return fastIsAlive(e, cs.knownNonLivingClass)
                    && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags);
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
        private final CompiledSelector.TagMaskCache hoistedTm;
        private final int skipFlags;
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
                @Nullable CompiledSelector.TagMaskCache hoistedTm,
                int cap
        ) {
            this.searchLevel = searchLevel;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.hoistedTm = hoistedTm != null ? hoistedTm : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
            this.skipFlags = cs.positiveType != null ? SKIP_POSITIVE_TYPE : SKIP_NONE;
            this.cap = cap;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            if (fastIsAlive(e, cs.knownNonLivingClass)
                    && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
        private CompiledSelector.TagMaskCache hoistedTm;
        private int spatialSkipFlags;
        private EntityIndexAccess unorderedIdx;
        private int levelOrd;
        private int bestLevelOrd;
        private long bestTrackingSeq = -1L;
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
            this.spatialSkipFlags = cs.positiveType != null ? SKIP_POSITIVE_TYPE : SKIP_NONE;
            this.bestDistSq = (sort == SelectorPlan.SelectorSort.NEAREST)
                    ? Double.POSITIVE_INFINITY
                    : -1.0;
        }

        void beginLevel(int levelOrd) {
            this.levelOrd = levelOrd;
            this.unorderedIdx = null;
        }

        void setUnorderedIndex(EntityIndexAccess idx) {
            this.unorderedIdx = idx;
        }

        void bindLevel(
                ServerLevel searchLevel, ServerScoreboard sb, Objective[] hoistedObjs,
                @Nullable CompiledSelector.TagMaskCache hoistedTm
        ) {
            this.searchLevel = searchLevel;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.hoistedTm = hoistedTm != null ? hoistedTm : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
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
                    return offerNearestWithDist(e, d);
                }
                case FURTHEST -> {
                    double d = e.distanceToSqr(ox, oy, oz);
                    return offerFurthestWithDist(e, d);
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

        boolean offerNearestWithDist(Entity e, double d) {
            EntityIndexAccess uIdx = this.unorderedIdx;
            if (best == null || d < bestDistSq) {
                best = e;
                bestDistSq = d;
                bestLevelOrd = levelOrd;
                bestTrackingSeq = -1L;
                if (d == 0.0 && uIdx == null) {
                    done = true;
                    return true;
                }
            } else if (d == bestDistSq && uIdx != null && levelOrd == bestLevelOrd) {
                if (bestTrackingSeq < 0L) {
                    bestTrackingSeq = trackingOrderOrMax(uIdx, best);
                }
                long seq = trackingOrderOrMax(uIdx, e);
                if (seq < bestTrackingSeq) {
                    best = e;
                    bestTrackingSeq = seq;
                }
            }
            return false;
        }

        boolean offerFurthestWithDist(Entity e, double d) {
            EntityIndexAccess uIdx = this.unorderedIdx;
            if (best == null || d > bestDistSq) {
                best = e;
                bestDistSq = d;
                bestLevelOrd = levelOrd;
                bestTrackingSeq = -1L;
            } else if (d == bestDistSq && uIdx != null && levelOrd == bestLevelOrd) {
                if (bestTrackingSeq < 0L) {
                    bestTrackingSeq = trackingOrderOrMax(uIdx, best);
                }
                long seq = trackingOrderOrMax(uIdx, e);
                if (seq < bestTrackingSeq) {
                    best = e;
                    bestTrackingSeq = seq;
                }
            }
            return false;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            if (fastIsAlive(e, cs.knownNonLivingClass)
                    && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, spatialSkipFlags)) {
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
            LazyEntityList out,
            int collectCap
    ) {
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
            if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                if (e.isRemoved()) continue;
            } else if (!fastIsAlive(e)) {
                continue;
            }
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
            TopKCollector topK
    ) {
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
            if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                if (e.isRemoved()) continue;
            } else if (!fastIsAlive(e)) {
                continue;
            }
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
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
            if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                if (e.isRemoved()) continue;
            } else if (!fastIsAlive(e)) {
                continue;
            }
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
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
                    if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                        if (e.isRemoved()) continue;
                    } else if (!fastIsAlive(e)) {
                        continue;
                    }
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
                    if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                        if (e.isRemoved()) continue;
                    } else if (!fastIsAlive(e)) {
                        continue;
                    }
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
                    if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                        if (e.isRemoved()) continue;
                    } else if (!fastIsAlive(e)) {
                        continue;
                    }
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
                    if (nonLivingCls != null && e.getClass() == nonLivingCls) {
                        if (e.isRemoved()) continue;
                    } else if (!fastIsAlive(e)) {
                        continue;
                    }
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

    private static boolean tryDirectSpatialCollect(
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            LazyEntityList out,
            int collectCap
    ) {
        if (sectionVolume > DIRECT_SPATIAL_MAX_SECTION_VOLUME) return false;
        Long2ObjectMap<EntitySection<Entity>> sections = DirectSpatialEntityAccess.getDirectSections(searchLevel);
        if (sections == null) return false;
        if (sections.isEmpty()) return true;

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
            return false;
        }

        final int beforeSize = out.size();
        final CompiledSelector.TagMaskCache tm = hoistedTm != null ? hoistedTm
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final EntityType<?> posType = cs.positiveType;
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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

        for (int sx = minSecX; sx <= maxSecX; sx++) {
            int sz = szStart;
            for (int zi = 0; zi < zCount; zi++) {
                int sy = syStart;
                for (int yi = 0; yi < yCount; yi++) {
                    EntitySection<Entity> sec = sections.get(SectionPos.asLong(sx, sy, sz));
                    if (sec != null && !sec.isEmpty() && sec.getStatus().isAccessible()) {
                        List<Entity> all = DirectSpatialEntityAccess.getSectionInstances(sec);
                        if (all == null) {
                            out.truncateTo(beforeSize);
                            return false;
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
                                boolean matched;
                                if (useSimple) {
                                    matched = (nonLivingCls != null && e.getClass() == nonLivingCls)
                                            ? !e.isRemoved() : fastIsAlive(e);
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
                                        Set<String> tags = e.getTags();
                                        if (sIdx != null && tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                                            matched = obs.matchesTagMasks(req0, req1, req2, req3, exc0, exc1, exc2, exc3);
                                        } else {
                                            matched = matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags);
                                        }
                                    }
                                } else {
                                    matched = fastIsAlive(e, nonLivingCls)
                                            && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags);
                                }
                                if (matched) {
                                    out.add(e);
                                    if (out.size() >= collectCap) return true;
                                }
                            }
                            if (checkDragons && e instanceof EnderDragon ed) {
                                Entity[] parts = ed.getSubEntities();
                                for (int pi = 0; pi < parts.length; pi++) {
                                    Entity part = parts[pi];
                                    if ((posType == null || part.getType() == posType)
                                            && fastIsAlive(part)
                                            && matchesFast(searchLevel, part, ox, oy, oz, cs, sb, hoistedObjs, tm, partSkipFlags)) {
                                        out.add(part);
                                        if (out.size() >= collectCap) return true;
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
        return true;
    }

    private static boolean tryDirectSpatialTopK(
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            TopKCollector topK
    ) {
        if (sectionVolume > DIRECT_SPATIAL_MAX_SECTION_VOLUME) return false;
        Long2ObjectMap<EntitySection<Entity>> sections = DirectSpatialEntityAccess.getDirectSections(searchLevel);
        if (sections == null) return false;
        if (sections.isEmpty()) return true;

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
            return false;
        }

        final CompiledSelector.TagMaskCache tm = hoistedTm != null ? hoistedTm
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final EntityType<?> posType = cs.positiveType;
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
        final boolean nearest = topK.nearest;
        final boolean checkTags = useSimple && cs.hasTagFilters && tm != null && !tm.emptyNoop;
        final long req0 = checkTags ? tm.req0 : 0L, req1 = checkTags ? tm.req1 : 0L,
                req2 = checkTags ? tm.req2 : 0L, req3 = checkTags ? tm.req3 : 0L;
        final long exc0 = checkTags ? tm.exc0 : 0L, exc1 = checkTags ? tm.exc1 : 0L,
                exc2 = checkTags ? tm.exc2 : 0L, exc3 = checkTags ? tm.exc3 : 0L;

        final int zCount = maxSecZ - minSecZ + 1;
        final int szStart = (minSecZ < 0 && maxSecZ >= 0) ? 0 : minSecZ;
        final int yCount = maxSecY - minSecY + 1;
        final int syStart = (minSecY < 0 && maxSecY >= 0) ? 0 : minSecY;

        boolean full = topK.isFull();
        double cutoff = full ? topK.cutoffDistSq : (nearest ? maxDistSq : -1.0);
        boolean anyOffered = false;

        for (int sx = minSecX; sx <= maxSecX; sx++) {
            int sz = szStart;
            for (int zi = 0; zi < zCount; zi++) {
                int sy = syStart;
                for (int yi = 0; yi < yCount; yi++) {
                    EntitySection<Entity> sec = sections.get(SectionPos.asLong(sx, sy, sz));
                    if (sec != null && !sec.isEmpty() && sec.getStatus().isAccessible()) {
                        List<Entity> all = DirectSpatialEntityAccess.getSectionInstances(sec);
                        if (all == null) {
                            return anyOffered;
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
                                double dx = e.getX() - ox;
                                double dy = e.getY() - oy;
                                double dz = e.getZ() - oz;
                                double d = dx * dx + dy * dy + dz * dz;
                                boolean rejectByDist = false;
                                if (full) {
                                    if (nearest ? (d >= cutoff) : (d <= cutoff)) rejectByDist = true;
                                }
                                if (!rejectByDist && ((hasMaxDist && d > maxDistSq) || (hasMinDist && d < minDistSq))) {
                                    rejectByDist = true;
                                }
                                if (!rejectByDist) {
                                    boolean matched;
                                    if (useSimple) {
                                        matched = (nonLivingCls != null && e.getClass() == nonLivingCls)
                                                ? !e.isRemoved() : fastIsAlive(e);
                                        if (matched && checkTags) {
                                            Set<String> tags = e.getTags();
                                            if (sIdx != null && tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                                                matched = obs.matchesTagMasks(req0, req1, req2, req3, exc0, exc1, exc2, exc3);
                                            } else {
                                                matched = matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags);
                                            }
                                        }
                                    } else {
                                        matched = fastIsAlive(e, nonLivingCls)
                                                && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags);
                                    }
                                    if (matched) {
                                        anyOffered = true;
                                        if (topK.offerWithDist(e, d)) {
                                            full = topK.isFull();
                                            if (full) cutoff = topK.cutoffDistSq;
                                        }
                                    }
                                }
                            }
                            if (checkDragons && e instanceof EnderDragon ed) {
                                Entity[] parts = ed.getSubEntities();
                                for (int pi = 0; pi < parts.length; pi++) {
                                    Entity part = parts[pi];
                                    if ((posType == null || part.getType() == posType)
                                            && fastIsAlive(part)
                                            && matchesFast(searchLevel, part, ox, oy, oz, cs, sb, hoistedObjs, tm, partSkipFlags)) {
                                        anyOffered = true;
                                        if (topK.offer(part)) {
                                            full = topK.isFull();
                                            if (full) cutoff = topK.cutoffDistSq;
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
        return true;
    }

    private static int tryDirectSpatialCount(
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            int remainingCap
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

        final CompiledSelector.TagMaskCache tm = hoistedTm != null ? hoistedTm
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final EntityType<?> posType = cs.positiveType;
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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

        int found = 0;
        for (int sx = minSecX; sx <= maxSecX; sx++) {
            for (int sz = minSecZ; sz <= maxSecZ; sz++) {
                for (int sy = minSecY; sy <= maxSecY; sy++) {
                    EntitySection<Entity> sec = sections.get(SectionPos.asLong(sx, sy, sz));
                    if (sec == null || sec.isEmpty() || !sec.getStatus().isAccessible()) continue;
                    List<Entity> all = DirectSpatialEntityAccess.getSectionInstances(sec);
                    if (all == null) return -1;
                    for (int i = 0, n = all.size(); i < n; i++) {
                        Entity e = all.get(i);
                        AABB bb = e.getBoundingBox();
                        if (!(bb.minX < maxX && bb.maxX > minX
                                && bb.minY < maxY && bb.maxY > minY
                                && bb.minZ < maxZ && bb.maxZ > minZ)) {
                            continue;
                        }
                        if (posType == null || e.getType() == posType) {
                            boolean matched;
                            if (useSimple) {
                                matched = (nonLivingCls != null && e.getClass() == nonLivingCls)
                                        ? !e.isRemoved() : fastIsAlive(e);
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
                                    Set<String> tags = e.getTags();
                                    if (sIdx != null && tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                                        matched = obs.matchesTagMasks(req0, req1, req2, req3, exc0, exc1, exc2, exc3);
                                    } else {
                                        matched = matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags);
                                    }
                                }
                            } else {
                                matched = fastIsAlive(e, nonLivingCls)
                                        && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags);
                            }
                            if (matched && ++found >= remainingCap) return found;
                        }
                        if (checkDragons && e instanceof EnderDragon ed) {
                            Entity[] parts = ed.getSubEntities();
                            for (int pi = 0; pi < parts.length; pi++) {
                                Entity part = parts[pi];
                                if ((posType == null || part.getType() == posType)
                                        && fastIsAlive(part)
                                        && matchesFast(searchLevel, part, ox, oy, oz, cs, sb, hoistedObjs, tm, partSkipFlags)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                }
            }
        }
        return found;
    }

    private static boolean tryDirectSpatialStreamSingle(
            ServerLevel searchLevel,
            long sectionVolume,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            SingleEntityStream stream
    ) {
        if (sectionVolume > DIRECT_SPATIAL_MAX_SECTION_VOLUME) return false;
        Long2ObjectMap<EntitySection<Entity>> sections = DirectSpatialEntityAccess.getDirectSections(searchLevel);
        if (sections == null) return false;
        if (sections.isEmpty()) return true;

        final double ox = stream.ox, oy = stream.oy, oz = stream.oz;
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
            return false;
        }

        final CompiledSelector.TagMaskCache tm = hoistedTm != null ? hoistedTm
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final EntityType<?> posType = cs.positiveType;
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
        final boolean isNearest = (stream.sort == SelectorPlan.SelectorSort.NEAREST);
        boolean anyOffered = false;

        for (int sx = minSecX; sx <= maxSecX; sx++) {
            int sz = szStart;
            for (int zi = 0; zi < zCount; zi++) {
                int sy = syStart;
                for (int yi = 0; yi < yCount; yi++) {
                    EntitySection<Entity> sec = sections.get(SectionPos.asLong(sx, sy, sz));
                    if (sec != null && !sec.isEmpty() && sec.getStatus().isAccessible()) {
                        List<Entity> all = DirectSpatialEntityAccess.getSectionInstances(sec);
                        if (all == null) {
                            return anyOffered;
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
                                if (useSimple) {
                                    boolean alive = (nonLivingCls != null && e.getClass() == nonLivingCls)
                                            ? !e.isRemoved() : fastIsAlive(e);
                                    if (alive) {
                                        double d = 0.0;
                                        boolean ok = true;
                                        if (isNearest || hasMinDist || hasMaxDist) {
                                            double dx = e.getX() - ox;
                                            double dy = e.getY() - oy;
                                            double dz = e.getZ() - oz;
                                            d = dx * dx + dy * dy + dz * dz;
                                            if (isNearest && stream.best != null && d >= stream.bestDistSq) {
                                                ok = false;
                                            } else if ((hasMaxDist && d > maxDistSq) || (hasMinDist && d < minDistSq)) {
                                                ok = false;
                                            }
                                        }
                                        if (ok && checkTags) {
                                            Set<String> tags = e.getTags();
                                            if (sIdx != null && tags instanceof ObservingTagSet obs && obs.isFastBitsetReady(sIdx)) {
                                                ok = obs.matchesTagMasks(req0, req1, req2, req3, exc0, exc1, exc2, exc3);
                                            } else {
                                                ok = matchesFast(searchLevel, e, ox, oy, oz, cs, null, NO_OBJECTIVES, tm, skipFlags);
                                            }
                                        }
                                        if (ok) {
                                            anyOffered = true;
                                            if (isNearest ? stream.offerNearestWithDist(e, d) : stream.offer(e)) {
                                                return true;
                                            }
                                        }
                                    }
                                } else if (fastIsAlive(e, nonLivingCls)
                                        && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, tm, skipFlags)) {
                                    anyOffered = true;
                                    if (stream.offer(e)) return true;
                                }
                            }
                            if (checkDragons && e instanceof EnderDragon ed) {
                                Entity[] parts = ed.getSubEntities();
                                for (int pi = 0; pi < parts.length; pi++) {
                                    Entity part = parts[pi];
                                    if ((posType == null || part.getType() == posType)
                                            && fastIsAlive(part)
                                            && matchesFast(searchLevel, part, ox, oy, oz, cs, sb, hoistedObjs, tm, partSkipFlags)) {
                                        anyOffered = true;
                                        if (stream.offer(part)) return true;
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
        return true;
    }

    private static boolean trySpatialCollect(
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            LazyEntityList out,
            int collectCap
    ) {
        if (tryDirectSpatialCollect(searchLevel, sectionVolume, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
            return true;
        }
        AABB queryAabb = buildSpatialQueryAabb(ox, oy, oz, cs);
        SpatialMatchPredicate pred = new SpatialMatchPredicate(searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm);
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

    private static boolean trySpatialTopK(
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            TopKCollector topK
    ) {
        topK.setUnorderedIndex(null);
        if (tryDirectSpatialTopK(searchLevel, sectionVolume, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
            return true;
        }
        AABB queryAabb = buildSpatialQueryAabb(ox, oy, oz, cs);
        SpatialTopKCollector collector = new SpatialTopKCollector(
                searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, topK);
        try {
            if (cs.positiveType != null) {
                querySpatialEntities(searchLevel, cs.positiveType, queryAabb, collector, collector, 1);
            } else {
                querySpatialEntities(searchLevel, ANY_ENTITY_TYPE, queryAabb, collector, collector, 1);
            }
            return true;
        } catch (NullPointerException npe) {
            if (!collector.predInvoked && searchLevel.getClass() != ServerLevel.class) {
                return false;
            }
            throw npe;
        }
    }

    private static int trySpatialCount(
            ServerLevel searchLevel,
            long sectionVolume,
            double ox, double oy, double oz,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            int remainingCap
    ) {
        int direct = tryDirectSpatialCount(searchLevel, sectionVolume, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
        if (direct >= 0) {
            return direct;
        }
        AABB queryAabb = buildSpatialQueryAabb(ox, oy, oz, cs);
        SpatialCountCollector collector = new SpatialCountCollector(
                searchLevel, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, remainingCap);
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
            long sectionVolume,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            @Nullable CompiledSelector.TagMaskCache hoistedTm,
            @Nullable EntityIndexAccess idx,
            SingleEntityStream stream
    ) {
        if (tryDirectSpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
            return true;
        }
        AABB queryAabb = buildSpatialQueryAabb(stream.ox, stream.oy, stream.oz, cs);
        stream.bindLevel(searchLevel, sb, hoistedObjs, hoistedTm);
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
            LazyEntityList matched = new LazyEntityList();
            boolean reqAlive = cs.requiresAlive;
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
                    TopKCollector topK = new TopKCollector(limit, nearest, ox, oy, oz, cs.maxDistSq, !singleLevel);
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
                LazyEntityList matched = new LazyEntityList();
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
            TopKCollector topK
    ) {
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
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
                if (fastIsAlive(e, nonLivingCls)
                        && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                    if (topK.offerWithDist(e, d)) {
                        cutoff = topK.cutoffDistSq;
                    }
                }
            } else if (fastIsAlive(e, nonLivingCls)
                    && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                if (topK.offer(e)) {
                    full = topK.isFull();
                    if (full) cutoff = topK.cutoffDistSq;
                }
            }
        }
    }

    private static boolean tryDriveTopKFromHolderBucket(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            HolderBucketIndex bucket,
            boolean isTeamDriver,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            TopKCollector topK
    ) {
        boolean stubLevel = searchLevel.getClass() != ServerLevel.class;
        boolean hasNonUuid = bucket.hasNonUuid();
        boolean reqAlive = cs.requiresAlive;
        Class<?> nonLivingCls = cs.knownNonLivingClass;
        topK.setUnorderedIndex(idx);

        Set<UUID> uuids = bucket.entityUuids();
        if (uuids != null && !uuids.isEmpty()) {
            boolean probedStub = !stubLevel;
            for (UUID uuid : uuids) {
                Entity e;
                if (!probedStub) {
                    try {
                        e = searchLevel.getEntity(uuid);
                    } catch (NullPointerException npe) {
                        topK.setUnorderedIndex(null);
                        return false;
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
                if ((!reqAlive || fastIsAlive(e, nonLivingCls)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    topK.offer(e);
                }
            }
        }
        if (hasNonUuid) {
            List<ServerPlayer> players = searchLevel.players();
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                String pName = p.getScoreboardName();
                if (!bucket.containsNonUuid(pName) && !bucket.containsEntityUuid(p.getUUID())) continue;
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(searchLevel, p, x, y, z, cs, sb, hoistedObjs)) {
                    topK.offer(p);
                }
            }
            if (idx != null) {
                Collection<Entity> customNames = idx.customScoreboardNameEntities();
                if (!customNames.isEmpty()) {
                    for (Entity e : customNames) {
                        if ((!reqAlive || fastIsAlive(e, nonLivingCls)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                            topK.offer(e);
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
                    if ((!reqAlive || fastIsAlive(e, nonLivingCls)) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                        topK.offer(e);
                    }
                }
            }
        }
        topK.setUnorderedIndex(null);
        return true;
    }

    private static void collectTopKDragonParts(
            ServerLevel searchLevel,
            EntityIndexAccess idx,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            TopKCollector topK
    ) {
        if (idx != null && idx.rawTypeBucket(EntityType.ENDER_DRAGON) == null) return;
        topK.setUnorderedIndex(null);
        //? if >=1.21.2 {
        Collection<? extends Entity> parts = safeDragonParts(searchLevel);
        if (parts == null || parts.isEmpty()) return;
        for (Entity part : parts) {
            if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
                topK.offer(part);
            }
        }
        //? } else {
        //if (idx != null) {
        //    Collection<Entity> dragons = idx.rawTypeBucket(EntityType.ENDER_DRAGON);
        //    if (dragons == null || dragons.isEmpty()) return;
        //    for (Entity d : dragons) {
        //        if (d instanceof EnderDragon ed) {
        //            for (Entity part : ed.getSubEntities()) {
        //                if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //                    topK.offer(part);
        //                }
        //            }
        //        }
        //    }
        //    return;
        //}
        //List<? extends EnderDragon> dragons;
        //try {
        //    dragons = searchLevel.getDragons();
        //} catch (NullPointerException npe) {
        //    if (searchLevel.getClass() != ServerLevel.class) return;
        //    throw npe;
        //}
        //for (int i = 0; i < dragons.size(); i++) {
        //    for (Entity part : dragons.get(i).getSubEntities()) {
        //        if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
        //            topK.offer(part);
        //        }
        //    }
        //}
        //? }
    }

    private static void collectTopKEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            TopKCollector topK
    ) {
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

        HolderBucketIndex holderBucket = null;
        int holderEst = Integer.MAX_VALUE;
        boolean holderIsTeam = false;
        if (cs.hasHolderReverseFilter) {
            int[] holderEstAndKind = new int[2];
            holderBucket = probeHolderReverseIndex(searchLevel, idx, cs, sb, hoistedObjs, holderEstAndKind);
            if (holderBucket == HolderBucketIndex.EMPTY) return;
            if (holderBucket != null) {
                holderEst = holderEstAndKind[0];
                holderIsTeam = holderEstAndKind[1] != 0;
            }
        }

        boolean handled = false;
        boolean spatialHandled = false;
        ServerLevelEntityIndex sIdx = (idx instanceof ServerLevelEntityIndex s) ? s : null;
        CompiledSelector.LevelBinding lb = (sIdx != null) ? cs.resolveLevelBinding(searchLevel, sIdx) : null;
        CompiledSelector.TagMaskCache hoistedTm = (lb != null) ? lb.tagMask
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final Class<?> nonLivingCls = cs.knownNonLivingClass;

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
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                                trackedCount, hasSpatial, sectionVolume, spanX, true, idx)
                                && tryDriveTopKFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, topK)) {
                            handled = true;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, reqTbs != null, trackedCount)
                                && trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            Entity[] arr;
                            int skipFlags;
                            if (bestTagBucket != null) {
                                arr = bestTagBucket.rawEntitiesArray();
                                skipFlags = tagDriveSkipFlags(cs);
                                topK.setUnorderedIndex(idx);
                            } else {
                                arr = te.array();
                                skipFlags = SKIP_POSITIVE_TYPE;
                                topK.setUnorderedIndex(null);
                            }
                            if (arr != null && arr.length > 0) {
                                if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                    collectTopKSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, topK);
                                } else {
                                    collectTopKFromGeneralArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, topK);
                                }
                            }
                            topK.setUnorderedIndex(null);
                        }
                    }
                } else {
                    Collection<Entity> rawBucket = idx.smallestCandidateBucket(positiveType, requiredTags, false);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, true, idx)
                                && tryDriveTopKFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, topK)) {
                            handled = true;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)
                                && trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            topK.setUnorderedIndex(!requiredTags.isEmpty() ? idx : null);
                            for (Entity e : rawBucket) {
                                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, SKIP_NONE)) {
                                    topK.offer(e);
                                }
                            }
                            topK.setUnorderedIndex(null);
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
                                trackedCount, hasSpatial, sectionVolume, spanX, true, idx)
                                && tryDriveTopKFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, topK)) {
                            handled = true;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)
                                && trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            if (useTagBucket) {
                                int skipFlags = tagDriveSkipFlags(cs);
                                topK.setUnorderedIndex(idx);
                                if (rawTagArr != null) {
                                    collectTopKFromGeneralArray(rawTagArr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, topK);
                                } else {
                                    for (Entity e : rawTagBucket) {
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            topK.offer(e);
                                        }
                                    }
                                }
                                topK.setUnorderedIndex(null);
                            } else {
                                int skipFlags = cs.positiveTypeTagsArr.length == 1 ? SKIP_POSITIVE_TYPE_TAGS : SKIP_NONE;
                                int nonEmpty = 0;
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb != null && !tb.isEmpty()) nonEmpty++;
                                }
                                topK.setUnorderedIndex(nonEmpty > 1 ? idx : null);
                                if (sIdx != null) {
                                    for (int i = 0; i < members.length; i++) {
                                        Entity[] arr = sIdx.rawTypeBucketArray(members[i]);
                                        if (arr == null || arr.length == 0) continue;
                                        collectTopKFromGeneralArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, topK);
                                    }
                                } else {
                                    for (int i = 0; i < members.length; i++) {
                                        Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                        if (tb == null || tb.isEmpty()) continue;
                                        for (Entity e : tb) {
                                            if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                topK.offer(e);
                                            }
                                        }
                                    }
                                }
                                topK.setUnorderedIndex(null);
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
                    } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                            trackedCount, hasSpatial, sectionVolume, spanX, true, idx)
                            && tryDriveTopKFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                            x, y, z, cs, sb, hoistedObjs, topK)) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, true, trackedCount)
                            && trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                        handled = true;
                        spatialHandled = true;
                    } else {
                        handled = true;
                        Entity[] arr = bestTb.rawEntitiesArray();
                        int skipFlags = tagDriveSkipFlags(cs);
                        topK.setUnorderedIndex(idx);
                        if (arr != null && arr.length > 0) {
                            if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                collectTopKSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, topK);
                            } else {
                                collectTopKFromGeneralArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, topK);
                            }
                        }
                        topK.setUnorderedIndex(null);
                    }
                } else {
                    Collection<Entity> rawBucket = idx.smallestTagBucket(requiredTags, false);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, true, idx)
                                && tryDriveTopKFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, topK)) {
                            handled = true;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, true, trackedCount)
                                && trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            int skipFlags = tagDriveSkipFlags(cs);
                            topK.setUnorderedIndex(idx);
                            for (Entity e : rawBucket) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                    topK.offer(e);
                                }
                            }
                            topK.setUnorderedIndex(null);
                        }
                    }
                }
            } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                    trackedCount, hasSpatial, sectionVolume, spanX, true, idx)
                    && tryDriveTopKFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                    x, y, z, cs, sb, hoistedObjs, topK)) {
                handled = true;
            } else if (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0) {
                EntityIndexAccess.TypeBucket[] buckets = idx.rawTypeBuckets();
                if (buckets != null) {
                    int nonExcludedCount = 0;
                    int nonExcludedTotal = 0;
                    for (int i = 0; i < buckets.length; i++) {
                        if (!cs.isTypeExcluded(buckets[i].type())) {
                            int sz = buckets[i].entities().size();
                            if (sz > 0) {
                                nonExcludedTotal += sz;
                                nonExcludedCount++;
                            }
                        }
                    }
                    if (nonExcludedTotal == 0) {
                        handled = true;
                    } else if (hasSpatial
                            && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)
                            && shouldPreferSpatialOverBucket(nonExcludedTotal, sectionVolume, spanX, false, trackedCount)
                            && trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                        handled = true;
                        spatialHandled = true;
                    } else {
                        handled = true;
                        topK.setUnorderedIndex(nonExcludedCount > 1 ? idx : null);
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    topK.offer(e);
                                }
                            }
                        }
                        topK.setUnorderedIndex(null);
                    }
                }
            }
        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                trackedCount, hasSpatial, sectionVolume, spanX, true, null)
                && tryDriveTopKFromHolderBucket(searchLevel, null, holderBucket, holderIsTeam,
                x, y, z, cs, sb, hoistedObjs, topK)) {
            handled = true;
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            if (trySpatialTopK(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, topK)) {
                handled = true;
                spatialHandled = true;
            }
        }

        if (!handled) {
            topK.setUnorderedIndex(null);
            for (Entity e : searchLevel.getAllEntities()) {
                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    topK.offer(e);
                }
            }
        }

        if (!spatialHandled && cs.canMatchDragonPart) {
            collectTopKDragonParts(searchLevel, idx, x, y, z, cs, sb, hoistedObjs, topK);
        }
    }

    private static long trackingOrderOrMax(EntityIndexAccess idx, Entity e) {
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
                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    out.add(e);
                    if (out.size() >= collectCap) return;
                }
                Iterator<Entity> rem = iters[0];
                while (rem.hasNext()) {
                    Entity next = rem.next();
                    if (fastIsAlive(next) && matchesFast(searchLevel, next, x, y, z, cs, sb, hoistedObjs)) {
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
            if (fastIsAlive(chosen) && matchesFast(searchLevel, chosen, x, y, z, cs, sb, hoistedObjs)) {
                out.add(chosen);
            }
        }
    }

    private static void recordUnorderedCollect(
            LazyEntityList out,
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

    private static void collectMatchingEntitiesInLevel(
            ServerLevel searchLevel,
            EntityType<?> positiveType,
            Set<String> requiredTags,
            double x, double y, double z,
            CompiledSelector cs,
            ServerScoreboard sb,
            Objective[] hoistedObjs,
            LazyEntityList out,
            int collectCap,
            boolean multiLevel
    ) {
        if (out.size() >= collectCap) return;
        int beforeSize = out.size();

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
        boolean isArbitrary = cs.plan.sort() == SelectorPlan.SelectorSort.ARBITRARY;
        boolean needTrackingOrder = cs.plan.sort() != SelectorPlan.SelectorSort.RANDOM;

        // P2-1: Probe [scores] & [team=X] reverse indexes ONLY when the selector has a holder reverse filter
        HolderBucketIndex holderBucket = null;
        int holderEst = Integer.MAX_VALUE;
        boolean holderIsTeam = false;
        if (cs.hasHolderReverseFilter) {
            int[] holderEstAndKind = new int[2];
            holderBucket = probeHolderReverseIndex(
                    searchLevel, idx, cs, sb, hoistedObjs, holderEstAndKind);
            if (holderBucket == HolderBucketIndex.EMPTY) {
                return;
            }
            if (holderBucket != null) {
                holderEst = holderEstAndKind[0];
                holderIsTeam = holderEstAndKind[1] != 0;
            }
        }

        boolean handled = false;
        boolean spatialHandled = false;
        boolean unorderedSource = false;
        ServerLevelEntityIndex sIdx = (idx instanceof ServerLevelEntityIndex s) ? s : null;
        CompiledSelector.LevelBinding lb = (sIdx != null) ? cs.resolveLevelBinding(searchLevel, sIdx) : null;
        CompiledSelector.TagMaskCache hoistedTm = (lb != null) ? lb.tagMask
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final Class<?> nonLivingCls = cs.knownNonLivingClass;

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
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)
                                && tryDriveCollectFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                            handled = true;
                            unorderedSource = !isArbitrary && needTrackingOrder;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, reqTbs != null, trackedCount)
                                && trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            Entity[] arr;
                            int skipFlags;
                            if (bestTagBucket != null) {
                                arr = isArbitrary ? bestTagBucket.orderedEntitiesArray(sIdx) : bestTagBucket.rawEntitiesArray();
                                skipFlags = tagDriveSkipFlags(cs);
                                if (!isArbitrary && needTrackingOrder) {
                                    unorderedSource = true;
                                }
                            } else {
                                arr = te.array();
                                skipFlags = SKIP_POSITIVE_TYPE;
                            }
                            if (arr != null && arr.length > 0) {
                                if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                    collectSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, out, collectCap);
                                    if (out.size() >= collectCap) {
                                        if (unorderedSource) recordUnorderedCollect(out, beforeSize, multiLevel, idx);
                                        return;
                                    }
                                } else {
                                    for (int i = 0; i < arr.length; i++) {
                                        Entity e = arr[i];
                                        if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            out.add(e);
                                            if (out.size() >= collectCap) {
                                                if (unorderedSource) recordUnorderedCollect(out, beforeSize, multiLevel, idx);
                                                return;
                                            }
                                        }
                                    }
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
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)
                                && tryDriveCollectFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                            handled = true;
                            unorderedSource = !isArbitrary && needTrackingOrder;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)
                                && trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            Collection<Entity> bucket = (isArbitrary && !directOrdered && !requiredTags.isEmpty())
                                    ? idx.smallestCandidateBucket(positiveType, requiredTags, true)
                                    : rawBucket;
                            if (bucket == null) bucket = rawBucket;
                            if (!isArbitrary && needTrackingOrder && !requiredTags.isEmpty()) {
                                unorderedSource = true;
                            }
                            for (Entity e : bucket) {
                                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, SKIP_NONE)) {
                                    out.add(e);
                                    if (out.size() >= collectCap) {
                                        if (unorderedSource) recordUnorderedCollect(out, beforeSize, multiLevel, idx);
                                        return;
                                    }
                                }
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
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)
                                && tryDriveCollectFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                            handled = true;
                            unorderedSource = !isArbitrary && needTrackingOrder;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)
                                && trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            if (useTagBucket) {
                                int skipFlags = tagDriveSkipFlags(cs);
                                if (!isArbitrary && needTrackingOrder) {
                                    unorderedSource = true;
                                }
                                if (rawTagArr != null) {
                                    Entity[] arr = isArbitrary ? idx.smallestTagBucketArray(requiredTags, true) : rawTagArr;
                                    if (arr == null) arr = rawTagArr;
                                    for (int i = 0; i < arr.length; i++) {
                                        Entity e = arr[i];
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            out.add(e);
                                            if (out.size() >= collectCap) return;
                                        }
                                    }
                                } else {
                                    Collection<Entity> tagBucket = isArbitrary
                                            ? idx.smallestTagBucket(requiredTags, true)
                                            : rawTagBucket;
                                    if (tagBucket == null) tagBucket = rawTagBucket;
                                    for (Entity e : tagBucket) {
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            out.add(e);
                                            if (out.size() >= collectCap) return;
                                        }
                                    }
                                }
                            } else {
                                int skipFlags = cs.positiveTypeTagsArr.length == 1 ? SKIP_POSITIVE_TYPE_TAGS : SKIP_NONE;
                                ArrayList<Collection<Entity>> nonEmpty = null;
                                Collection<Entity> firstBucket = null;
                                EntityType<?> firstMember = null;
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb == null || tb.isEmpty()) continue;
                                    if (firstBucket == null) {
                                        firstBucket = tb;
                                        firstMember = members[i];
                                    } else {
                                        if (nonEmpty == null) {
                                            nonEmpty = new ArrayList<>(members.length);
                                            nonEmpty.add(firstBucket);
                                        }
                                        nonEmpty.add(tb);
                                    }
                                }
                                if (nonEmpty == null) {
                                    if (firstBucket != null) {
                                        if (sIdx != null) {
                                            Entity[] arr = sIdx.rawTypeBucketArray(firstMember);
                                            if (arr != null) {
                                                for (int i = 0; i < arr.length; i++) {
                                                    Entity e = arr[i];
                                                    if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                        out.add(e);
                                                        if (out.size() >= collectCap) return;
                                                    }
                                                }
                                            }
                                        } else {
                                            for (Entity e : firstBucket) {
                                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    out.add(e);
                                                    if (out.size() >= collectCap) return;
                                                }
                                            }
                                        }
                                    }
                                } else if (isArbitrary) {
                                    mergeCollectTypeBucketsInOrder(
                                            searchLevel, idx, nonEmpty, x, y, z, cs, sb, hoistedObjs, out, collectCap);
                                } else {
                                    unorderedSource = needTrackingOrder;
                                    if (sIdx != null) {
                                        for (int i = 0; i < members.length; i++) {
                                            Entity[] arr = sIdx.rawTypeBucketArray(members[i]);
                                            if (arr == null || arr.length == 0) continue;
                                            for (int j = 0; j < arr.length; j++) {
                                                Entity e = arr[j];
                                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    out.add(e);
                                                    if (out.size() >= collectCap) break;
                                                }
                                            }
                                            if (out.size() >= collectCap) break;
                                        }
                                    } else {
                                        for (int i = 0, n = nonEmpty.size(); i < n; i++) {
                                            for (Entity e : nonEmpty.get(i)) {
                                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    out.add(e);
                                                    if (out.size() >= collectCap) break;
                                                }
                                            }
                                            if (out.size() >= collectCap) break;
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
                    } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                            trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)
                            && tryDriveCollectFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                            x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                        handled = true;
                        unorderedSource = !isArbitrary && needTrackingOrder;
                    } else if (hasSpatial
                            && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, true, trackedCount)
                            && trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                        handled = true;
                        spatialHandled = true;
                    } else {
                        handled = true;
                        Entity[] arr = isArbitrary ? bestTb.orderedEntitiesArray(sIdx) : bestTb.rawEntitiesArray();
                        if (!isArbitrary && needTrackingOrder) {
                            unorderedSource = true;
                        }
                        int skipFlags = tagDriveSkipFlags(cs);
                        if (arr != null && arr.length > 0) {
                            if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                collectSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, out, collectCap);
                                if (out.size() >= collectCap) {
                                    if (unorderedSource) recordUnorderedCollect(out, beforeSize, multiLevel, idx);
                                    return;
                                }
                            } else {
                                for (int i = 0; i < arr.length; i++) {
                                    Entity e = arr[i];
                                    if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                        out.add(e);
                                        if (out.size() >= collectCap) {
                                            if (unorderedSource) recordUnorderedCollect(out, beforeSize, multiLevel, idx);
                                            return;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    boolean directOrdered = isArbitrary && !hasSpatial && holderBucket == null;
                    Collection<Entity> rawBucket = idx.smallestTagBucket(requiredTags, directOrdered);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)
                                && tryDriveCollectFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                            handled = true;
                            unorderedSource = !isArbitrary && needTrackingOrder;
                        } else if (hasSpatial
                                && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, true, trackedCount)
                                && trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                            handled = true;
                            spatialHandled = true;
                        } else {
                            handled = true;
                            Collection<Entity> bucket = (isArbitrary && !directOrdered)
                                    ? idx.smallestTagBucket(requiredTags, true)
                                    : rawBucket;
                            if (bucket == null) bucket = rawBucket;
                            if (!isArbitrary && needTrackingOrder) {
                                unorderedSource = true;
                            }
                            int skipFlags = tagDriveSkipFlags(cs);
                            for (Entity e : bucket) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                    out.add(e);
                                    if (out.size() >= collectCap) return;
                                }
                            }
                        }
                    }
                }
            } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                    trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)
                    && tryDriveCollectFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                    x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
                handled = true;
                unorderedSource = !isArbitrary && needTrackingOrder;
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
                            && trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                        handled = true;
                        spatialHandled = true;
                    } else if (isArbitrary) {
                        if (nonExcludedCount <= 1) {
                            handled = true;
                            if (singleBucket != null) {
                                for (Entity e : singleBucket) {
                                    if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        out.add(e);
                                        if (out.size() >= collectCap) return;
                                    }
                                }
                            }
                        }
                    } else {
                        handled = true;
                        unorderedSource = needTrackingOrder && nonExcludedCount > 1;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    out.add(e);
                                    if (out.size() >= collectCap) break;
                                }
                            }
                            if (out.size() >= collectCap) break;
                        }
                    }
                } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                    handled = idx.forEachEntityExcludingTypes(
                            cs.typeExcludedPredicate,
                            needTrackingOrder,
                            e -> {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    out.add(e);
                                    if (out.size() >= collectCap) return false;
                                }
                                return true;
                            });
                }
            }
        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, null)
                && tryDriveCollectFromHolderBucket(searchLevel, null, holderBucket, holderIsTeam,
                x, y, z, cs, sb, hoistedObjs, out, collectCap)) {
            handled = true;
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            if (trySpatialCollect(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, out, collectCap)) {
                handled = true;
                spatialHandled = true;
            }
        }

        if (!handled) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    out.add(e);
                    if (out.size() >= collectCap) return;
                }
            }
        }

        if (!spatialHandled && out.size() < collectCap && cs.canMatchDragonPart) {
            collectMatchingDragonParts(searchLevel, idx, x, y, z, cs, sb, hoistedObjs, out, collectCap);
        }

        if (unorderedSource) {
            recordUnorderedCollect(out, beforeSize, multiLevel, idx);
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
            if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
        //                if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
        //        if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
            if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
        //                if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
        //        if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
            if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
        //                if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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
        //        if (fastIsAlive(part) && matchesFast(searchLevel, part, x, y, z, cs, sb, hoistedObjs)) {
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

        HolderBucketIndex holderBucket = null;
        int holderEst = Integer.MAX_VALUE;
        boolean holderIsTeam = false;
        if (cs.hasHolderReverseFilter) {
            int[] holderEstAndKind = new int[2];
            holderBucket = probeHolderReverseIndex(
                    searchLevel, idx, cs, sb, hoistedObjs, holderEstAndKind);
            if (holderBucket == HolderBucketIndex.EMPTY) {
                return 0;
            }
            if (holderBucket != null) {
                holderEst = holderEstAndKind[0];
                holderIsTeam = holderEstAndKind[1] != 0;
            }
        }

        int found = 0;
        boolean handled = false;
        boolean spatialHandled = false;
        ServerLevelEntityIndex sIdx = (idx instanceof ServerLevelEntityIndex s) ? s : null;
        CompiledSelector.LevelBinding lb = (sIdx != null) ? cs.resolveLevelBinding(searchLevel, sIdx) : null;
        CompiledSelector.TagMaskCache hoistedTm = (lb != null) ? lb.tagMask
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final Class<?> nonLivingCls = cs.knownNonLivingClass;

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
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                                trackedCount, hasSpatial, sectionVolume, spanX, false, idx)) {
                            int cnt = tryDriveCountFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, remainingCap);
                            if (cnt >= 0) {
                                found = cnt;
                                handled = true;
                                if (found >= remainingCap) return found;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, reqTbs != null, trackedCount)) {
                            int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
                            if (sp >= 0) {
                                return sp;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            Entity[] arr;
                            int skipFlags;
                            if (bestTagBucket != null) {
                                arr = bestTagBucket.rawEntitiesArray();
                                skipFlags = tagDriveSkipFlags(cs);
                            } else {
                                arr = te.array();
                                skipFlags = SKIP_POSITIVE_TYPE;
                            }
                            if (arr != null && arr.length > 0) {
                                if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                    found = countSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, remainingCap);
                                    if (found >= remainingCap) return found;
                                } else {
                                    for (int i = 0; i < arr.length; i++) {
                                        Entity e = arr[i];
                                        if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            if (++found >= remainingCap) return found;
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Collection<Entity> bucket = idx.smallestCandidateBucket(positiveType, requiredTags, false);
                    if (bucket != null) {
                        if (bucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, false, idx)) {
                            int cnt = tryDriveCountFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, remainingCap);
                            if (cnt >= 0) {
                                found = cnt;
                                handled = true;
                                if (found >= remainingCap) return found;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)) {
                            int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
                            if (sp >= 0) {
                                return sp;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            for (Entity e : bucket) {
                                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, SKIP_NONE)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                }
            } else if (cs.positiveTypeTagsArr.length > 0) {
                Entity[] tagArr = idx.smallestTagBucketArray(requiredTags, false);
                Collection<Entity> tagBucket = tagArr == null ? idx.smallestTagBucket(requiredTags, false) : null;
                if ((tagArr != null && tagArr.length == 0) || (tagBucket != null && tagBucket.isEmpty())) {
                    handled = true;
                } else {
                    EntityType<?>[] members = cs.resolvePrimaryTypeTagMembers();
                    int typeGroupTotal = idx.countTypeGroupEntities(members);
                    if (typeGroupTotal == 0) {
                        handled = true;
                    } else {
                        int tagSz = tagArr != null ? tagArr.length : (tagBucket != null ? tagBucket.size() : Integer.MAX_VALUE);
                        boolean useTagBucket = tagSz <= typeGroupTotal;
                        int effectiveSize = useTagBucket ? tagSz : typeGroupTotal;
                        if (shouldDriveFromHolderBucket(holderBucket, holderEst, effectiveSize,
                                trackedCount, hasSpatial, sectionVolume, spanX, false, idx)) {
                            int cnt = tryDriveCountFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, remainingCap);
                            if (cnt >= 0) {
                                found = cnt;
                                handled = true;
                                if (found >= remainingCap) return found;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)) {
                            int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
                            if (sp >= 0) {
                                return sp;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            if (useTagBucket) {
                                int skipFlags = tagDriveSkipFlags(cs);
                                if (tagArr != null) {
                                    for (int i = 0; i < tagArr.length; i++) {
                                        Entity e = tagArr[i];
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            if (++found >= remainingCap) return found;
                                        }
                                    }
                                } else {
                                    for (Entity e : tagBucket) {
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            if (++found >= remainingCap) return found;
                                        }
                                    }
                                }
                            } else {
                                int skipFlags = cs.positiveTypeTagsArr.length == 1 ? SKIP_POSITIVE_TYPE_TAGS : SKIP_NONE;
                                if (sIdx != null) {
                                    for (int i = 0; i < members.length; i++) {
                                        Entity[] arr = sIdx.rawTypeBucketArray(members[i]);
                                        if (arr == null || arr.length == 0) continue;
                                        for (int j = 0; j < arr.length; j++) {
                                            Entity e = arr[j];
                                            if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                if (++found >= remainingCap) return found;
                                            }
                                        }
                                    }
                                } else {
                                    for (int i = 0; i < members.length; i++) {
                                        Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                        if (tb == null) continue;
                                        for (Entity e : tb) {
                                            if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                if (++found >= remainingCap) return found;
                                            }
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
                    } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                            trackedCount, hasSpatial, sectionVolume, spanX, false, idx)) {
                        int cnt = tryDriveCountFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, remainingCap);
                        if (cnt >= 0) {
                            found = cnt;
                            handled = true;
                            if (found >= remainingCap) return found;
                        }
                    }
                    if (!handled && hasSpatial
                            && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, true, trackedCount)) {
                        int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
                        if (sp >= 0) {
                            return sp;
                        }
                    }
                    if (!handled) {
                        handled = true;
                        Entity[] arr = bestTb.rawEntitiesArray();
                        int skipFlags = tagDriveSkipFlags(cs);
                        if (arr != null && arr.length > 0) {
                            if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                found = countSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, remainingCap);
                                if (found >= remainingCap) return found;
                            } else {
                                for (int i = 0; i < arr.length; i++) {
                                    Entity e = arr[i];
                                    if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                        if (++found >= remainingCap) return found;
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Collection<Entity> bucket = idx.smallestTagBucket(requiredTags, false);
                    if (bucket != null) {
                        if (bucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, false, idx)) {
                            int cnt = tryDriveCountFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, remainingCap);
                            if (cnt >= 0) {
                                found = cnt;
                                handled = true;
                                if (found >= remainingCap) return found;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(bucket.size(), sectionVolume, spanX, true, trackedCount)) {
                            int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
                            if (sp >= 0) {
                                return sp;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            int skipFlags = tagDriveSkipFlags(cs);
                            for (Entity e : bucket) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                }
            } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                    trackedCount, hasSpatial, sectionVolume, spanX, false, idx)) {
                int cnt = tryDriveCountFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                        x, y, z, cs, sb, hoistedObjs, remainingCap);
                if (cnt >= 0) {
                    found = cnt;
                    handled = true;
                    if (found >= remainingCap) return found;
                }
            }
            if (!handled && positiveType == null && cs.positiveTypeTagsArr.length == 0
                    && requiredTags.isEmpty()
                    && (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0)) {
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
                        int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
                        if (sp >= 0) {
                            return sp;
                        }
                        handled = true;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    } else {
                        handled = true;
                        for (int i = 0; i < buckets.length; i++) {
                            if (cs.isTypeExcluded(buckets[i].type())) continue;
                            for (Entity e : buckets[i].entities()) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    if (++found >= remainingCap) return found;
                                }
                            }
                        }
                    }
                } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                    int counted = idx.countEntitiesExcludingTypes(
                            cs.typeExcludedPredicate,
                            e -> fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs),
                            remainingCap);
                    if (counted >= 0) {
                        handled = true;
                        found = counted;
                        if (found >= remainingCap) return found;
                    }
                }
            }
        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                trackedCount, hasSpatial, sectionVolume, spanX, false, null)) {
            int cnt = tryDriveCountFromHolderBucket(searchLevel, null, holderBucket, holderIsTeam,
                    x, y, z, cs, sb, hoistedObjs, remainingCap);
            if (cnt >= 0) {
                found = cnt;
                handled = true;
                if (found >= remainingCap) return found;
            }
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            int sp = trySpatialCount(searchLevel, sectionVolume, x, y, z, cs, sb, hoistedObjs, hoistedTm, idx, remainingCap);
            if (sp >= 0) {
                found = sp;
                handled = true;
                spatialHandled = true;
            }
        }

        if (!handled) {
            for (Entity e : searchLevel.getAllEntities()) {
                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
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
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
        switch (cs.plan.sort()) {
            case ARBITRARY -> {
                for (int i = 0; i < arr.length; i++) {
                    Entity e = arr[i];
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
        final Class<?> nonLivingCls = cs.knownNonLivingClass;
        switch (cs.plan.sort()) {
            case ARBITRARY -> {
                for (Entity e : source) {
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
        boolean isArbitrary = plan.sort() == SelectorPlan.SelectorSort.ARBITRARY;
        boolean needTrackingOrder = plan.sort() != SelectorPlan.SelectorSort.RANDOM;

        HolderBucketIndex holderBucket = null;
        int holderEst = Integer.MAX_VALUE;
        boolean holderIsTeam = false;
        if (cs.hasHolderReverseFilter) {
            int[] holderEstAndKind = new int[2];
            holderBucket = probeHolderReverseIndex(
                    searchLevel, idx, cs, sb, hoistedObjs, holderEstAndKind);
            if (holderBucket == HolderBucketIndex.EMPTY) {
                return sharedStream != null ? sharedStream.best : null;
            }
            if (holderBucket != null) {
                holderEst = holderEstAndKind[0];
                holderIsTeam = holderEstAndKind[1] != 0;
            }
        }

        SingleEntityStream stream = sharedStream;
        boolean handled = false;
        boolean spatialHandled = false;
        ServerLevelEntityIndex sIdx = (idx instanceof ServerLevelEntityIndex s) ? s : null;
        CompiledSelector.LevelBinding lb = (sIdx != null) ? cs.resolveLevelBinding(searchLevel, sIdx) : null;
        CompiledSelector.TagMaskCache hoistedTm = (lb != null) ? lb.tagMask
                : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
        final Class<?> nonLivingCls = cs.knownNonLivingClass;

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
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                            boolean ok = tryDriveSingleFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, stream);
                            stream.setUnorderedIndex(null);
                            if (ok) {
                                handled = true;
                                if (stream.done) return stream.best;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, reqTbs != null, trackedCount)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
                                handled = true;
                                spatialHandled = true;
                            }
                        }
                        if (!handled) {
                            Entity[] arr;
                            int skipFlags;
                            EntityIndexAccess tieBreakIdx = null;
                            if (bestTagBucket != null) {
                                arr = isArbitrary ? bestTagBucket.orderedEntitiesArray(sIdx) : bestTagBucket.rawEntitiesArray();
                                skipFlags = tagDriveSkipFlags(cs);
                                if (!isArbitrary && needTrackingOrder) tieBreakIdx = idx;
                            } else {
                                arr = te.array();
                                skipFlags = SKIP_POSITIVE_TYPE;
                            }
                            if (arr == null || arr.length == 0) {
                                handled = true;
                            } else if (canUseZeroAllocLocal && stream == null) {
                                if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                    return streamSingleSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, tieBreakIdx);
                                }
                                return streamSingleFromArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieBreakIdx);
                            } else {
                                if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                handled = true;
                                if (tieBreakIdx != null) stream.setUnorderedIndex(tieBreakIdx);
                                for (int i = 0; i < arr.length; i++) {
                                    Entity e = arr[i];
                                    if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                        if (stream.offer(e)) {
                                            if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                            return stream.best;
                                        }
                                    }
                                }
                                if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                            }
                        }
                    }
                } else {
                    boolean directOrdered = isArbitrary && !hasSpatial && holderBucket == null;
                    Collection<Entity> rawBucket = idx.smallestCandidateBucket(positiveType, requiredTags, directOrdered);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                            boolean ok = tryDriveSingleFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, stream);
                            stream.setUnorderedIndex(null);
                            if (ok) {
                                handled = true;
                                if (stream.done) return stream.best;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, !requiredTags.isEmpty(), trackedCount)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
                                handled = true;
                                spatialHandled = true;
                            }
                        }
                        if (!handled) {
                            Collection<Entity> bucket = (isArbitrary && !directOrdered && !requiredTags.isEmpty())
                                    ? idx.smallestCandidateBucket(positiveType, requiredTags, true)
                                    : rawBucket;
                            if (bucket == null) bucket = rawBucket;
                            EntityIndexAccess tieBreakIdx = (!isArbitrary && needTrackingOrder && !requiredTags.isEmpty()) ? idx : null;
                            if (canUseZeroAllocLocal && stream == null) {
                                return streamSingleFromIterable(bucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, SKIP_NONE, tieBreakIdx);
                            }
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            handled = true;
                            if (tieBreakIdx != null) stream.setUnorderedIndex(tieBreakIdx);
                            for (Entity e : bucket) {
                                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, SKIP_NONE)) {
                                    if (stream.offer(e)) {
                                        if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                        return stream.best;
                                    }
                                }
                            }
                            if (tieBreakIdx != null) stream.setUnorderedIndex(null);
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
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                            boolean ok = tryDriveSingleFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, stream);
                            stream.setUnorderedIndex(null);
                            if (ok) {
                                handled = true;
                                if (stream.done) return stream.best;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(effectiveSize, sectionVolume, spanX, useTagBucket, trackedCount)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
                                handled = true;
                                spatialHandled = true;
                            }
                        }
                        if (!handled) {
                            handled = true;
                            if (useTagBucket) {
                                int skipFlags = tagDriveSkipFlags(cs);
                                EntityIndexAccess tieBreakIdx = (!isArbitrary && needTrackingOrder) ? idx : null;
                                if (rawTagArr != null) {
                                    Entity[] arr = isArbitrary ? idx.smallestTagBucketArray(requiredTags, true) : rawTagArr;
                                    if (arr == null) arr = rawTagArr;
                                    if (canUseZeroAllocLocal && stream == null) {
                                        return streamSingleFromArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieBreakIdx);
                                    }
                                    if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                    if (tieBreakIdx != null) stream.setUnorderedIndex(tieBreakIdx);
                                    for (int i = 0; i < arr.length; i++) {
                                        Entity e = arr[i];
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            if (stream.offer(e)) {
                                                if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                                return stream.best;
                                            }
                                        }
                                    }
                                    if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                } else {
                                    Collection<Entity> tagBucket = isArbitrary
                                            ? idx.smallestTagBucket(requiredTags, true)
                                            : rawTagBucket;
                                    if (tagBucket == null) tagBucket = rawTagBucket;
                                    if (canUseZeroAllocLocal && stream == null) {
                                        return streamSingleFromIterable(tagBucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieBreakIdx);
                                    }
                                    if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                    if (tieBreakIdx != null) stream.setUnorderedIndex(tieBreakIdx);
                                    for (Entity e : tagBucket) {
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                            if (stream.offer(e)) {
                                                if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                                return stream.best;
                                            }
                                        }
                                    }
                                    if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                }
                            } else {
                                int skipFlags = cs.positiveTypeTagsArr.length == 1 ? SKIP_POSITIVE_TYPE_TAGS : SKIP_NONE;
                                int nonEmptyCount = 0;
                                Collection<Entity> singleBucket = null;
                                EntityType<?> singleMember = null;
                                for (int i = 0; i < members.length; i++) {
                                    Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                    if (tb != null && !tb.isEmpty()) {
                                        if (++nonEmptyCount == 1) {
                                            singleBucket = tb;
                                            singleMember = members[i];
                                        }
                                    }
                                }
                                if (nonEmptyCount == 1 && singleBucket != null) {
                                    if (sIdx != null) {
                                        Entity[] arr = sIdx.rawTypeBucketArray(singleMember);
                                        if (arr != null && arr.length > 0) {
                                            if (canUseZeroAllocLocal && stream == null) {
                                                return streamSingleFromArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, null);
                                            }
                                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                            for (int i = 0; i < arr.length; i++) {
                                                Entity e = arr[i];
                                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    if (stream.offer(e)) return stream.best;
                                                }
                                            }
                                        }
                                    } else {
                                        if (canUseZeroAllocLocal && stream == null) {
                                            return streamSingleFromIterable(singleBucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, null);
                                        }
                                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                        for (Entity e : singleBucket) {
                                            if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                if (stream.offer(e)) return stream.best;
                                            }
                                        }
                                    }
                                } else if (nonEmptyCount > 1) {
                                    if (isArbitrary) {
                                        Entity best = null;
                                        long bestSeq = Long.MAX_VALUE;
                                        for (int i = 0; i < members.length; i++) {
                                            Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                            if (tb == null || tb.isEmpty()) continue;
                                            for (Entity e : tb) {
                                                long seq = trackingOrderOrMax(idx, e);
                                                if (best != null && seq >= bestSeq) break;
                                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    if (best == null || seq < bestSeq) {
                                                        best = e;
                                                        bestSeq = seq;
                                                    }
                                                    break;
                                                }
                                            }
                                        }
                                        if (best != null) {
                                            if (canUseZeroAllocLocal && stream == null) return best;
                                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                            if (stream.offer(best)) return stream.best;
                                        }
                                    } else {
                                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                        if (needTrackingOrder) stream.setUnorderedIndex(idx);
                                        for (int i = 0; i < members.length; i++) {
                                            Collection<Entity> tb = idx.rawTypeBucket(members[i]);
                                            if (tb == null || tb.isEmpty()) continue;
                                            for (Entity e : tb) {
                                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                                    if (stream.offer(e)) {
                                                        stream.setUnorderedIndex(null);
                                                        return stream.best;
                                                    }
                                                }
                                            }
                                        }
                                        stream.setUnorderedIndex(null);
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
                    } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, bestSz,
                            trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                        boolean ok = tryDriveSingleFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                x, y, z, cs, sb, hoistedObjs, stream);
                        stream.setUnorderedIndex(null);
                        if (ok) {
                            handled = true;
                            if (stream.done) return stream.best;
                        }
                    }
                    if (!handled && hasSpatial
                            && shouldPreferSpatialOverBucket(bestSz, sectionVolume, spanX, true, trackedCount)) {
                        if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                        if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
                            handled = true;
                            spatialHandled = true;
                        }
                    }
                    if (!handled) {
                        Entity[] arr = isArbitrary ? bestTb.orderedEntitiesArray(sIdx) : bestTb.rawEntitiesArray();
                        int skipFlags = tagDriveSkipFlags(cs);
                        EntityIndexAccess tieBreakIdx = (!isArbitrary && needTrackingOrder) ? idx : null;
                        if (arr == null || arr.length == 0) {
                            handled = true;
                        } else if (canUseZeroAllocLocal && stream == null) {
                            if (canUseSimpleTagMaskLoop(cs, hoistedTm)) {
                                return streamSingleSimpleFromArray(arr, searchLevel, sIdx, x, y, z, cs, hoistedTm, skipFlags, tieBreakIdx);
                            }
                            return streamSingleFromArray(arr, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieBreakIdx);
                        } else {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            handled = true;
                            if (tieBreakIdx != null) stream.setUnorderedIndex(tieBreakIdx);
                            for (int i = 0; i < arr.length; i++) {
                                Entity e = arr[i];
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                    if (stream.offer(e)) {
                                        if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                        return stream.best;
                                    }
                                }
                            }
                            if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                        }
                    }
                } else {
                    boolean directOrdered = isArbitrary && !hasSpatial && holderBucket == null;
                    Collection<Entity> rawBucket = idx.smallestTagBucket(requiredTags, directOrdered);
                    if (rawBucket != null) {
                        if (rawBucket.isEmpty()) {
                            handled = true;
                        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, rawBucket.size(),
                                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                            boolean ok = tryDriveSingleFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                                    x, y, z, cs, sb, hoistedObjs, stream);
                            stream.setUnorderedIndex(null);
                            if (ok) {
                                handled = true;
                                if (stream.done) return stream.best;
                            }
                        }
                        if (!handled && hasSpatial
                                && shouldPreferSpatialOverBucket(rawBucket.size(), sectionVolume, spanX, true, trackedCount)) {
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
                                handled = true;
                                spatialHandled = true;
                            }
                        }
                        if (!handled) {
                            Collection<Entity> bucket = (isArbitrary && !directOrdered)
                                    ? idx.smallestTagBucket(requiredTags, true)
                                    : rawBucket;
                            if (bucket == null) bucket = rawBucket;
                            int skipFlags = tagDriveSkipFlags(cs);
                            EntityIndexAccess tieBreakIdx = (!isArbitrary && needTrackingOrder) ? idx : null;
                            if (canUseZeroAllocLocal && stream == null) {
                                return streamSingleFromIterable(bucket, searchLevel, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags, tieBreakIdx);
                            }
                            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                            handled = true;
                            if (tieBreakIdx != null) stream.setUnorderedIndex(tieBreakIdx);
                            for (Entity e : bucket) {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                                    if (stream.offer(e)) {
                                        if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                                        return stream.best;
                                    }
                                }
                            }
                            if (tieBreakIdx != null) stream.setUnorderedIndex(null);
                        }
                    }
                }
            } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                    trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, idx)) {
                if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                if (!isArbitrary && needTrackingOrder) stream.setUnorderedIndex(idx);
                boolean ok = tryDriveSingleFromHolderBucket(searchLevel, idx, holderBucket, holderIsTeam,
                        x, y, z, cs, sb, hoistedObjs, stream);
                stream.setUnorderedIndex(null);
                if (ok) {
                    handled = true;
                    if (stream.done) return stream.best;
                }
            }
            if (!handled && positiveType == null && cs.positiveTypeTagsArr.length == 0
                    && requiredTags.isEmpty()
                    && (cs.excludedTypesArr.length > 0 || cs.excludedTypeTagsArr.length > 0)) {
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
                        if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
                            handled = true;
                            spatialHandled = true;
                        }
                    }
                    if (!handled) {
                        if (isArbitrary) {
                            if (nonExcludedCount <= 1) {
                                handled = true;
                                if (singleBucket != null) {
                                    if (canUseZeroAllocLocal && stream == null) {
                                        return streamSingleFromIterable(singleBucket, searchLevel, x, y, z, cs, sb, hoistedObjs);
                                    }
                                    if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
                                    for (Entity e : singleBucket) {
                                        if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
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
                            if (needTrackingOrder && nonExcludedCount > 1) stream.setUnorderedIndex(idx);
                            for (int i = 0; i < buckets.length; i++) {
                                if (cs.isTypeExcluded(buckets[i].type())) continue;
                                for (Entity e : buckets[i].entities()) {
                                    if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                        if (stream.offer(e)) {
                                            stream.setUnorderedIndex(null);
                                            return stream.best;
                                        }
                                    }
                                }
                            }
                            stream.setUnorderedIndex(null);
                        }
                    }
                } else if (!hasSpatial || !shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
                    SingleEntityStream s = stream != null ? stream : new SingleEntityStream(plan.sort(), x, y, z, cs);
                    if (idx.forEachEntityExcludingTypes(
                            cs.typeExcludedPredicate,
                            needTrackingOrder,
                            e -> {
                                if (fastIsAlive(e) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                                    return !s.offer(e);
                                }
                                return true;
                            })) {
                        stream = s;
                        handled = true;
                    }
                }
            }
        } else if (shouldDriveFromHolderBucket(holderBucket, holderEst, Integer.MAX_VALUE,
                trackedCount, hasSpatial, sectionVolume, spanX, needTrackingOrder, null)) {
            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
            if (tryDriveSingleFromHolderBucket(searchLevel, null, holderBucket, holderIsTeam,
                    x, y, z, cs, sb, hoistedObjs, stream)) {
                handled = true;
                if (stream.done) return stream.best;
            }
        }

        if (!handled && hasSpatial && shouldUseSpatialWithoutPositiveBucket(cs, sectionVolume, spanX, trackedCount)) {
            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
            if (trySpatialStreamSingle(searchLevel, sectionVolume, cs, sb, hoistedObjs, hoistedTm, idx, stream)) {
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
                if (fastIsAlive(e, nonLivingCls) && matchesFast(searchLevel, e, x, y, z, cs, sb, hoistedObjs)) {
                    if (stream.offer(e)) return stream.best;
                }
            }
        }

        if (!spatialHandled && needsDragonParts) {
            if (stream == null) stream = new SingleEntityStream(plan.sort(), x, y, z, cs);
            stream.setUnorderedIndex(null);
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
                        if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) yield p;
                    }
                    yield null;
                }
                case NEAREST -> {
                    Entity best = null;
                    double bestDistSq = Double.POSITIVE_INFINITY;
                    for (int i = 0, n = players.size(); i < n; i++) {
                        ServerPlayer p = players.get(i);
                        if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
                        if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
                        if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
        SingleEntityStream stream = new SingleEntityStream(plan.sort(), ox, oy, oz, cs);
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
            if (gt == null || (cs.gamemodeAllowedMask & gamemodeBitForType(gt)) == 0) return false;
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
            double x, double y, double z,
            EntityIndexAccess unorderedIdx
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
                    selectTopKByDistance(matched, limit, x, y, z, nearest, unorderedIdx);
                } else {
                    sortAndTruncateByDistance(matched, limit, x, y, z, nearest, unorderedIdx);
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
            boolean nearest,
            EntityIndexAccess unorderedIdx
    ) {
        int size = matched.size();
        Entity[] topE = new Entity[k];
        double[] topD = new double[k];
        int filled = 0;
        if (unorderedIdx == null) {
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
        } else {
            // Lazy tie-breaking: allocate long[] and probe trackingOrder ONLY on rare exact distSq ties!
            long[] topO = null;
            for (int i = 0; i < size; i++) {
                Entity e = matched.get(i);
                double d = e.distanceToSqr(x, y, z);
                long eo = -1L;
                if (filled < k) {
                    int p = filled++;
                    while (p > 0) {
                        double prevD = topD[p - 1];
                        if (nearest ? (d < prevD) : (d > prevD)) {
                            topE[p] = topE[p - 1];
                            topD[p] = prevD;
                            if (topO != null) topO[p] = topO[p - 1];
                            p--;
                        } else if (d == prevD) {
                            if (topO == null) {
                                topO = new long[k];
                                Arrays.fill(topO, -1L);
                            }
                            if (eo < 0L) eo = trackingOrderOrMax(unorderedIdx, e);
                            long po = topO[p - 1];
                            if (po < 0L) {
                                po = trackingOrderOrMax(unorderedIdx, topE[p - 1]);
                                topO[p - 1] = po;
                            }
                            if (eo < po) {
                                topE[p] = topE[p - 1];
                                topD[p] = prevD;
                                topO[p] = po;
                                p--;
                            } else {
                                break;
                            }
                        } else {
                            break;
                        }
                    }
                    topE[p] = e;
                    topD[p] = d;
                    if (topO != null) topO[p] = eo;
                } else {
                    double lastD = topD[k - 1];
                    boolean better;
                    if (nearest ? (d < lastD) : (d > lastD)) {
                        better = true;
                    } else if (d == lastD) {
                        if (topO == null) {
                            topO = new long[k];
                            Arrays.fill(topO, -1L);
                        }
                        eo = trackingOrderOrMax(unorderedIdx, e);
                        long lastO = topO[k - 1];
                        if (lastO < 0L) {
                            lastO = trackingOrderOrMax(unorderedIdx, topE[k - 1]);
                            topO[k - 1] = lastO;
                        }
                        better = eo < lastO;
                    } else {
                        better = false;
                    }
                    if (better) {
                        int p = k - 1;
                        while (p > 0) {
                            double prevD = topD[p - 1];
                            if (nearest ? (d < prevD) : (d > prevD)) {
                                topE[p] = topE[p - 1];
                                topD[p] = prevD;
                                if (topO != null) topO[p] = topO[p - 1];
                                p--;
                            } else if (d == prevD) {
                                if (topO == null) {
                                    topO = new long[k];
                                    Arrays.fill(topO, -1L);
                                }
                                if (eo < 0L) eo = trackingOrderOrMax(unorderedIdx, e);
                                long po = topO[p - 1];
                                if (po < 0L) {
                                    po = trackingOrderOrMax(unorderedIdx, topE[p - 1]);
                                    topO[p - 1] = po;
                                }
                                if (eo < po) {
                                    topE[p] = topE[p - 1];
                                    topD[p] = prevD;
                                    topO[p] = po;
                                    p--;
                                } else {
                                    break;
                                }
                            } else {
                                break;
                            }
                        }
                        topE[p] = e;
                        topD[p] = d;
                        if (topO != null) topO[p] = eo;
                    }
                }
            }
        }
        for (int i = 0; i < k; i++) {
            matched.set(i, topE[i]);
        }
        if (size > k) {
            matched.subList(k, size).clear();
        }
    }

    private static void sortRangeByTrackingOrder(Entity[] es, int low, int high, EntityIndexAccess idx) {
        int len = high - low;
        if (len <= 1) return;
        long[] orders = new long[len];
        for (int i = 0; i < len; i++) {
            orders[i] = trackingOrderOrMax(idx, es[low + i]);
        }
        if (len <= 32) {
            for (int i = 1; i < len; i++) {
                Entity ke = es[low + i];
                long ko = orders[i];
                int j = i - 1;
                while (j >= 0 && ko < orders[j]) {
                    es[low + j + 1] = es[low + j];
                    orders[j + 1] = orders[j];
                    j--;
                }
                es[low + j + 1] = ke;
                orders[j + 1] = ko;
            }
            return;
        }
        Entity[] sub = Arrays.copyOfRange(es, low, high);
        Arrays.sort(sub, (a, b) -> Long.compare(trackingOrderOrMax(idx, a), trackingOrderOrMax(idx, b)));
        System.arraycopy(sub, 0, es, low, len);
    }

    private static void sortListRangeByTrackingOrder(ArrayList<Entity> list, int low, int high, EntityIndexAccess idx) {
        int len = high - low;
        if (len <= 1) return;
        long[] orders = new long[len];
        for (int i = 0; i < len; i++) {
            orders[i] = trackingOrderOrMax(idx, list.get(low + i));
        }
        for (int i = 1; i < len; i++) {
            Entity ke = list.get(low + i);
            long ko = orders[i];
            int j = i - 1;
            while (j >= 0 && ko < orders[j]) {
                list.set(low + j + 1, list.get(low + j));
                orders[j + 1] = orders[j];
                j--;
            }
            list.set(low + j + 1, ke);
            orders[j + 1] = ko;
        }
    }

    private static void sortAndTruncateByDistance(
            ArrayList<Entity> matched,
            int limit,
            double x, double y, double z,
            boolean nearest,
            EntityIndexAccess unorderedIdx
    ) {
        int size = matched.size();
        int keep = Math.min(limit, size);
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
            if (unorderedIdx != null) {
                int i = 0;
                while (i < keep) {
                    double d = dists[i];
                    int end = i + 1;
                    while (end < size && dists[end] == d) end++;
                    if (end - i > 1) {
                        sortListRangeByTrackingOrder(matched, i, end, unorderedIdx);
                    }
                    i = end;
                }
            }
            if (size > keep) {
                matched.subList(keep, size).clear();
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
        if (unorderedIdx != null) {
            int i = 0;
            while (i < keep) {
                double d = dists[i];
                int end = i + 1;
                while (end < size && dists[end] == d) end++;
                if (end - i > 1) {
                    sortRangeByTrackingOrder(es, i, end, unorderedIdx);
                }
                i = end;
            }
        }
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
        if (plan.base() == SelectorPlan.SelectorBase.SELF) {
            if (exec == null || (cs.worldLimited && exec.level() != level)) return false;
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = (needBoard && level != null) ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            return hoistedObjs != null && matchesFast(level, exec, ox, oy, oz, cs, sb, hoistedObjs);
        }
        if (plan.base() == SelectorPlan.SelectorBase.NAMED_ENTITY) {
            return findByNameOrUuid(level, plan.namedTarget()) != null;
        }
        if (cs.playersOnly) {
            List<ServerPlayer> players = (cs.worldLimited || level.getServer() == null)
                    ? level.players()
                    : level.getServer().getPlayerList().getPlayers();
            if (players.isEmpty()) return false;
            boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return false;
            boolean reqAlive = cs.requiresAlive;
            for (int i = 0, n = players.size(); i < n; i++) {
                ServerPlayer p = players.get(i);
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) return true;
            }
            return false;
        }
        boolean needBoard = cs.scoreFilterObjs.length > 0 || cs.hasTeamFilter;
        if (cs.worldLimited || level.getServer() == null) {
            ServerScoreboard sb = needBoard ? level.getScoreboard() : null;
            Objective[] hoistedObjs = resolveScoreObjectives(level, sb, cs);
            if (hoistedObjs == null) return false;
            return countMatchingEntitiesInLevel(
                    level, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, sb, hoistedObjs, 1) > 0;
        }
        ServerScoreboard baseSb = needBoard ? level.getScoreboard() : null;
        Objective[] baseObjs = resolveScoreObjectives(level, baseSb, cs);
        for (ServerLevel searchLevel : level.getServer().getAllLevels()) {
            ServerScoreboard curSb = needBoard ? searchLevel.getScoreboard() : null;
            Objective[] curObjs = (curSb == baseSb) ? baseObjs : resolveScoreObjectives(searchLevel, curSb, cs);
            if (curObjs == null) continue;
            if (countMatchingEntitiesInLevel(
                    searchLevel, cs.positiveType, plan.requiredTags(), ox, oy, oz, cs, curSb, curObjs, 1) > 0) {
                return true;
            }
        }
        return false;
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
                if ((!reqAlive || fastIsAlive(p)) && matchesFast(level, p, ox, oy, oz, cs, sb, hoistedObjs)) {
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
