package com.mcfjit.fabric12111;

//? if >=1.21.2 {
import com.mcfjit.fabric12111.mixin.InvokerContextMap;
import net.minecraft.util.context.ContextKey;
import net.minecraft.util.context.ContextMap;
//? } else {
//import net.minecraft.world.level.storage.loot.parameters.LootContextParam;
//? }
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.turbo.advancement.PositionPredicateAccess;
import com.mcfjit.turbo.mixin.AccessorCompositeLootItemCondition;
import net.minecraft.advancements.criterion.LocationPredicate;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.storage.loot.LootContext;
import net.minecraft.world.level.storage.loot.LootParams;
import net.minecraft.world.level.storage.loot.functions.LootItemFunction;
import net.minecraft.world.level.storage.loot.parameters.LootContextParamSets;
import net.minecraft.world.level.storage.loot.parameters.LootContextParams;
import net.minecraft.world.level.storage.loot.predicates.AllOfCondition;
import net.minecraft.world.level.storage.loot.predicates.AnyOfCondition;
import net.minecraft.world.level.storage.loot.predicates.CompositeLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.InvertedLootItemCondition;
import net.minecraft.world.level.storage.loot.predicates.LocationCheck;
import net.minecraft.world.level.storage.loot.predicates.LootItemCondition;
import net.minecraft.world.phys.Vec3;
import org.jetbrains.annotations.Nullable;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;
import java.util.Optional;
import java.util.Set;

/**
 * Depth-pooled zero-allocation {@link LootContext} accelerator for residual Vanilla &amp; modded
 * {@link LootItemCondition} evaluations (Stage 3C.1).
 * <p>
 * Architecture invariants:
 * <ul>
 *   <li>Pools up to {@link #MAX_POOL_DEPTH} (8) nesting frames on {@link JitExecState#reusableLootCtxPool}
 *       with automatic fresh {@link LootContext} fallback for depth {@code >= 8}, guaranteeing nested
 *       or reentrant evaluations NEVER corrupt an outer frame's {@code (level, entity, origin, visitedElements)}.</li>
 *   <li>Backs {@code ContextMap} (MC {@code >=1.21.2}) / {@code LootParams} (MC {@code 1.21.1}) directly with
 *       a tiny 2-slot identity-keyed {@link TwoSlotParamMap} ({@code ORIGIN} + optional {@code THIS_ENTITY})
 *       with zero {@code HashMap}, {@code LootParams.Builder}, or {@code LootContext.Builder} allocation on hit.</li>
 *   <li>NEVER mutates {@link Vec3} fields: caches {@code cachedOrigin} by exact IEEE-754 bit pattern and
 *       allocates a fresh immutable {@code new Vec3(x, y, z)} whenever coordinates change.</li>
 *   <li>Rebuilds {@code LootParams}/{@code LootContext} automatically whenever {@code level} changes across
 *       dimensions OR {@code server.reloadableRegistries().lookup()} changes on {@code /reload}.</li>
 *   <li>Preserves exact Vanilla cycle detection via {@code pushVisitedElement}/{@code popVisitedElement} in
 *       {@code finally} when {@code trackVisited == true}, invalidating the slot if an exception is thrown.</li>
 *   <li>Always clears {@code thisEntity = null} on exit and clears all {@code ServerLevel}/{@code Entity}/
 *       {@code LootContext}/{@code Vec3} references in {@link #resetForPool()} (ADR-7).</li>
 * </ul>
 */
final class ReusableCommandLootContext implements JitExecState.ResettableCallback {

    static final int MAX_POOL_DEPTH = 8;

    @Nullable
    private static final Field REFLECTIVE_COMPOSITE_TERMS_FIELD = findCompositeTermsField();

    @Nullable
    private static Field findCompositeTermsField() {
        try {
            Field f = CompositeLootItemCondition.class.getDeclaredField("terms");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    @Nullable
    static List<LootItemCondition> getCompositeTerms(CompositeLootItemCondition comp) {
        if (comp instanceof AccessorCompositeLootItemCondition acc) {
            return acc.dpturbo$getTerms();
        }
        Field f = REFLECTIVE_COMPOSITE_TERMS_FIELD;
        if (f != null) {
            try {
                Object val = f.get(comp);
                if (val instanceof List<?> list) {
                    return (List<LootItemCondition>) list;
                }
            } catch (IllegalAccessException ignored) {
                return null;
            }
        }
        return null;
    }

    static boolean evalLocationCheckDirect(
            LocationCheck loc,
            ServerLevel level,
            double ox, double oy, double oz
    ) {
        if (level == null) return false;
        Optional<LocationPredicate> predOpt = loc.predicate();
        if (predOpt.isEmpty()) {
            return true;
        }
        LocationPredicate lp = predOpt.get();
        var off = loc.offset();
        double lx = ox + off.getX();
        double ly = oy + off.getY();
        double lz = oz + off.getZ();
        var dimOpt = lp.dimension();
        if (dimOpt.isPresent() && dimOpt.get() != level.dimension()) {
            return false;
        }
        var posOpt = lp.position();
        boolean posChecked = false;
        if (posOpt.isPresent()) {
            Object pp = posOpt.get();
            if (pp instanceof PositionPredicateAccess ppa) {
                if (!ppa.dpturbo$x().matches(lx)
                        || !ppa.dpturbo$y().matches(ly)
                        || !ppa.dpturbo$z().matches(lz)) {
                    return false;
                }
                posChecked = true;
            }
        } else {
            posChecked = true;
        }
        if (posChecked) {
            //? if >=1.20.5 {
            if (lp.biomes().isEmpty()
                    && lp.structures().isEmpty()
                    && lp.smokey().isEmpty()
                    && lp.light().isEmpty()
                    && lp.block().isEmpty()
                    && lp.fluid().isEmpty()
                    && lp.canSeeSky().isEmpty()) {
                return true;
            }
            //? } else {
            //if (lp.biome().isEmpty()
            //        && lp.structure().isEmpty()
            //        && lp.smokey().isEmpty()
            //        && lp.light().isEmpty()
            //        && lp.block().isEmpty()
            //        && lp.fluid().isEmpty()) {
            //    return true;
            //}
            //? }
        }
        return lp.matches(level, lx, ly, lz);
    }

    /**
     * Direct short-circuit evaluator for composite ({@link AllOfCondition}, {@link AnyOfCondition}),
     * negated ({@link InvertedLootItemCondition}), and {@link LocationCheck} conditions, bypassing
     * Mojang {@code Util.allOf}/{@code Util.anyOf} lambda indirection and redundant {@code ContextMap}
     * / {@code BlockPos} lookups while preserving exact Vanilla semantics.
     */
    static boolean evalConditionDirect(
            LootItemCondition cond,
            LootContext ctx,
            ServerLevel level,
            double ox, double oy, double oz
    ) {
        if (cond instanceof AllOfCondition all) {
            List<LootItemCondition> terms = getCompositeTerms(all);
            if (terms != null) {
                for (int i = 0, n = terms.size(); i < n; i++) {
                    if (!evalConditionDirect(terms.get(i), ctx, level, ox, oy, oz)) {
                        return false;
                    }
                }
                return true;
            }
            return all.test(ctx);
        }
        if (cond instanceof AnyOfCondition any) {
            List<LootItemCondition> terms = getCompositeTerms(any);
            if (terms != null) {
                for (int i = 0, n = terms.size(); i < n; i++) {
                    if (evalConditionDirect(terms.get(i), ctx, level, ox, oy, oz)) {
                        return true;
                    }
                }
                return false;
            }
            return any.test(ctx);
        }
        if (cond instanceof InvertedLootItemCondition inv) {
            return !evalConditionDirect(inv.term(), ctx, level, ox, oy, oz);
        }
        if (cond instanceof LocationCheck loc) {
            return evalLocationCheckDirect(loc, level, ox, oy, oz);
        }
        return cond.test(ctx);
    }

    //? if >=1.21.2 {
    @Nullable
    private static final Constructor<ContextMap> REFLECTIVE_CONTEXT_MAP_CTOR = findContextMapCtor();

    @Nullable
    private static Constructor<ContextMap> findContextMapCtor() {
        try {
            Constructor<ContextMap> c = ContextMap.class.getDeclaredConstructor(Map.class);
            c.setAccessible(true);
            return c;
        } catch (ReflectiveOperationException ex) {
            return null;
        }
    }

    @Nullable
    private static ContextMap createContextMap(TwoSlotParamMap map) {
        try {
            return InvokerContextMap.mcfjit$create(map);
        } catch (AssertionError | LinkageError ignored) {
            Constructor<ContextMap> ctor = REFLECTIVE_CONTEXT_MAP_CTOR;
            if (ctor != null) {
                try {
                    return ctor.newInstance(map);
                } catch (ReflectiveOperationException ignored2) {
                    return null;
                }
            }
            return null;
        }
    }
    //? }

    /**
     * Minimal 2-slot mutable backing map for {@link LootContextParams#ORIGIN} and optional
     * {@link LootContextParams#THIS_ENTITY} matching exact Vanilla {@code withOptionalParameter}
     * absence semantics when {@code thisEntity == null}.
     */
    //? if >=1.21.2 {
    private static final class TwoSlotParamMap extends AbstractMap<ContextKey<?>, Object> {
        private static final ContextKey<?> ORIGIN_KEY = LootContextParams.ORIGIN;
        private static final ContextKey<?> THIS_ENTITY_KEY = LootContextParams.THIS_ENTITY;
    //? } else {
    //private static final class TwoSlotParamMap extends AbstractMap<LootContextParam<?>, Object> {
    //    private static final LootContextParam<?> ORIGIN_KEY = LootContextParams.ORIGIN;
    //    private static final LootContextParam<?> THIS_ENTITY_KEY = LootContextParams.THIS_ENTITY;
    //? }
        @Nullable Vec3 origin;
        @Nullable Entity thisEntity;

        @Override
        public boolean containsKey(Object key) {
            if (key == ORIGIN_KEY) return this.origin != null;
            if (key == THIS_ENTITY_KEY) return this.thisEntity != null;
            return false;
        }

        @Override
        public Object get(Object key) {
            if (key == ORIGIN_KEY) return this.origin;
            if (key == THIS_ENTITY_KEY) return this.thisEntity;
            return null;
        }

        @Override
        public Object getOrDefault(Object key, Object defaultValue) {
            if (key == ORIGIN_KEY) return this.origin != null ? this.origin : defaultValue;
            if (key == THIS_ENTITY_KEY) return this.thisEntity != null ? this.thisEntity : defaultValue;
            return defaultValue;
        }

        @Override
        public int size() {
            return (this.origin != null ? 1 : 0) + (this.thisEntity != null ? 1 : 0);
        }

        @Override
        public boolean isEmpty() {
            return this.origin == null && this.thisEntity == null;
        }

        //? if >=1.21.2 {
        @Override
        public Set<Entry<ContextKey<?>, Object>> entrySet() {
            return new AbstractSet<>() {
                @Override
                public Iterator<Entry<ContextKey<?>, Object>> iterator() {
                    final Vec3 o = TwoSlotParamMap.this.origin;
                    final Entity e = TwoSlotParamMap.this.thisEntity;
                    return new Iterator<>() {
                        int idx = 0;

                        @Override
                        public boolean hasNext() {
                            if (idx == 0) return o != null || e != null;
                            if (idx == 1) return o != null && e != null;
                            return false;
                        }

                        @Override
                        public Entry<ContextKey<?>, Object> next() {
                            if (idx == 0) {
                                if (o != null) {
                                    idx = 1;
                                    return Map.entry(ORIGIN_KEY, o);
                                }
                                if (e != null) {
                                    idx = 2;
                                    return Map.entry(THIS_ENTITY_KEY, e);
                                }
                            } else if (idx == 1 && o != null && e != null) {
                                idx = 2;
                                return Map.entry(THIS_ENTITY_KEY, e);
                            }
                            throw new NoSuchElementException();
                        }
                    };
                }

                @Override
                public int size() {
                    return TwoSlotParamMap.this.size();
                }
            };
        }
        //? } else {
        //@Override
        //public Set<Entry<LootContextParam<?>, Object>> entrySet() {
        //    return new AbstractSet<>() {
        //        @Override
        //        public Iterator<Entry<LootContextParam<?>, Object>> iterator() {
        //            final Vec3 o = TwoSlotParamMap.this.origin;
        //            final Entity e = TwoSlotParamMap.this.thisEntity;
        //            return new Iterator<>() {
        //                int idx = 0;
        //
        //                @Override
        //                public boolean hasNext() {
        //                    if (idx == 0) return o != null || e != null;
        //                    if (idx == 1) return o != null && e != null;
        //                    return false;
        //                }
        //
        //                @Override
        //                public Entry<LootContextParam<?>, Object> next() {
        //                    if (idx == 0) {
        //                        if (o != null) {
        //                            idx = 1;
        //                            return Map.entry(ORIGIN_KEY, o);
        //                        }
        //                        if (e != null) {
        //                            idx = 2;
        //                            return Map.entry(THIS_ENTITY_KEY, e);
        //                        }
        //                    } else if (idx == 1 && o != null && e != null) {
        //                        idx = 2;
        //                        return Map.entry(THIS_ENTITY_KEY, e);
        //                    }
        //                    throw new NoSuchElementException();
        //                }
        //            };
        //        }
        //
        //        @Override
        //        public int size() {
        //            return TwoSlotParamMap.this.size();
        //        }
        //    };
        //}
        //? }
    }

    private static final class FrameSlot {
        final TwoSlotParamMap map = new TwoSlotParamMap();
        //? if >=1.21.2 {
        @Nullable ContextMap contextMap;
        //? }
        @Nullable ServerLevel cachedLevel;
        @Nullable Object cachedResolver;
        @Nullable LootParams cachedParams;
        @Nullable LootContext cachedCtx;

        double cachedX = Double.NaN;
        double cachedY = Double.NaN;
        double cachedZ = Double.NaN;
        @Nullable Vec3 cachedOrigin;

        long contextBuilds;
        long contextHits;

        boolean eval(
                ServerLevel level,
                @Nullable Entity exec,
                double x, double y, double z,
                LootItemCondition cond,
                boolean trackVisited
        ) {
            Vec3 origin = this.cachedOrigin;
            if (origin == null
                    || Double.doubleToRawLongBits(this.cachedX) != Double.doubleToRawLongBits(x)
                    || Double.doubleToRawLongBits(this.cachedY) != Double.doubleToRawLongBits(y)
                    || Double.doubleToRawLongBits(this.cachedZ) != Double.doubleToRawLongBits(z)) {
                origin = new Vec3(x, y, z);
                this.cachedOrigin = origin;
                this.cachedX = x;
                this.cachedY = y;
                this.cachedZ = z;
            }
            this.map.origin = origin;
            this.map.thisEntity = exec;

            MinecraftServer srv = level.getServer();
            // Cache key on ReloadableServerRegistries.Holder / LootDataManager (replaced per /reload across all MC versions;
            // on MC 1.21.1 Holder.lookup() allocates a fresh HolderGetter.Provider wrapper on every call!).
            //? if >=1.20.5 {
            Object resolver = srv != null ? srv.reloadableRegistries() : null;
            //? } else {
            //Object resolver = srv != null ? srv.getLootData() : null;
            //? }

            LootContext ctx = this.cachedCtx;
            if (ctx == null || this.cachedLevel != level || this.cachedResolver != resolver) {
                //? if >=1.21.2 {
                ContextMap cm = this.contextMap;
                if (cm == null) {
                    cm = createContextMap(this.map);
                    if (cm == null) {
                        this.map.thisEntity = null;
                        return evalFresh(level, exec, x, y, z, cond, trackVisited);
                    }
                    this.contextMap = cm;
                }
                LootParams params = new LootParams(level, cm, Map.of(), 0.0f);
                //? } else {
                //LootParams params = new LootParams(level, this.map, Map.of(), 0.0f);
                //? }
                ctx = new LootContext.Builder(params).create(Optional.empty());
                this.cachedParams = params;
                this.cachedCtx = ctx;
                this.cachedLevel = level;
                this.cachedResolver = resolver;
                this.contextBuilds++;
            } else {
                this.contextHits++;
            }

            boolean threw = true;
            try {
                boolean result;
                if (trackVisited) {
                    LootContext.VisitedEntry<?> entry = LootContext.createVisitedEntry(cond);
                    if (!ctx.pushVisitedElement(entry)) {
                        threw = false;
                        return false;
                    }
                    try {
                        result = evalConditionDirect(cond, ctx, level, x, y, z);
                    } finally {
                        ctx.popVisitedElement(entry);
                    }
                } else {
                    result = evalConditionDirect(cond, ctx, level, x, y, z);
                }
                threw = false;
                return result;
            } finally {
                this.map.thisEntity = null;
                if (threw) {
                    invalidateContext();
                }
            }
        }

        ItemStack applyModifier(
                ServerLevel level,
                @Nullable Entity exec,
                double x, double y, double z,
                LootItemFunction modifier,
                ItemStack stack
        ) {
            Vec3 origin = this.cachedOrigin;
            if (origin == null
                    || Double.doubleToRawLongBits(this.cachedX) != Double.doubleToRawLongBits(x)
                    || Double.doubleToRawLongBits(this.cachedY) != Double.doubleToRawLongBits(y)
                    || Double.doubleToRawLongBits(this.cachedZ) != Double.doubleToRawLongBits(z)) {
                origin = new Vec3(x, y, z);
                this.cachedOrigin = origin;
                this.cachedX = x;
                this.cachedY = y;
                this.cachedZ = z;
            }
            this.map.origin = origin;
            this.map.thisEntity = exec;

            MinecraftServer srv = level.getServer();
            //? if >=1.20.5 {
            Object resolver = srv != null ? srv.reloadableRegistries() : null;
            //? } else {
            //Object resolver = srv != null ? srv.getLootData() : null;
            //? }

            LootContext ctx = this.cachedCtx;
            if (ctx == null || this.cachedLevel != level || this.cachedResolver != resolver) {
                //? if >=1.21.2 {
                ContextMap cm = this.contextMap;
                if (cm == null) {
                    cm = createContextMap(this.map);
                    if (cm == null) {
                        this.map.thisEntity = null;
                        return applyModifierFresh(level, exec, x, y, z, modifier, stack);
                    }
                    this.contextMap = cm;
                }
                LootParams params = new LootParams(level, cm, Map.of(), 0.0f);
                //? } else {
                //LootParams params = new LootParams(level, this.map, Map.of(), 0.0f);
                //? }
                ctx = new LootContext.Builder(params).create(Optional.empty());
                this.cachedParams = params;
                this.cachedCtx = ctx;
                this.cachedLevel = level;
                this.cachedResolver = resolver;
                this.contextBuilds++;
            } else {
                this.contextHits++;
            }

            boolean threw = true;
            try {
                LootContext.VisitedEntry<?> entry = LootContext.createVisitedEntry(modifier);
                boolean pushed = ctx.pushVisitedElement(entry);
                ItemStack result;
                try {
                    result = modifier.apply(stack, ctx);
                } finally {
                    if (pushed) {
                        ctx.popVisitedElement(entry);
                    }
                }
                //? if >=1.20.5 {
                result.limitSize(result.getMaxStackSize());
                //? }
                threw = false;
                return result;
            } finally {
                this.map.thisEntity = null;
                if (threw) {
                    invalidateContext();
                }
            }
        }

        void invalidateContext() {
            this.cachedLevel = null;
            this.cachedResolver = null;
            this.cachedParams = null;
            this.cachedCtx = null;
        }

        void scrubAll() {
            invalidateContext();
            this.map.origin = null;
            this.map.thisEntity = null;
            this.cachedOrigin = null;
            this.cachedX = Double.NaN;
            this.cachedY = Double.NaN;
            this.cachedZ = Double.NaN;
        }
    }

    private final FrameSlot[] slots = new FrameSlot[MAX_POOL_DEPTH];
    private int depth;
    private long freshFallbacks;

    static ReusableCommandLootContext forState(JitExecState state) {
        if (state.reusableLootCtxPool instanceof ReusableCommandLootContext existing) {
            return existing;
        }
        ReusableCommandLootContext created = new ReusableCommandLootContext();
        state.reusableLootCtxPool = created;
        return created;
    }

    boolean eval(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            LootItemCondition cond,
            boolean trackVisited
    ) {
        int d = this.depth;
        if (d >= MAX_POOL_DEPTH) {
            this.freshFallbacks++;
            return evalFresh(level, exec, x, y, z, cond, trackVisited);
        }
        FrameSlot slot = this.slots[d];
        if (slot == null) {
            slot = new FrameSlot();
            this.slots[d] = slot;
        }
        this.depth = d + 1;
        try {
            return slot.eval(level, exec, x, y, z, cond, trackVisited);
        } finally {
            this.depth = d;
        }
    }

    ItemStack applyModifier(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            LootItemFunction modifier,
            ItemStack stack
    ) {
        int d = this.depth;
        if (d >= MAX_POOL_DEPTH) {
            this.freshFallbacks++;
            return applyModifierFresh(level, exec, x, y, z, modifier, stack);
        }
        FrameSlot slot = this.slots[d];
        if (slot == null) {
            slot = new FrameSlot();
            this.slots[d] = slot;
        }
        this.depth = d + 1;
        try {
            return slot.applyModifier(level, exec, x, y, z, modifier, stack);
        } finally {
            this.depth = d;
        }
    }

    static ItemStack applyModifier(
            @Nullable JitExecState state,
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            LootItemFunction modifier,
            ItemStack stack
    ) {
        if (state != null) {
            return forState(state).applyModifier(level, exec, x, y, z, modifier, stack);
        }
        return applyModifierFresh(level, exec, x, y, z, modifier, stack);
    }

    private static LootParams buildDirectCommandLootParams(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z
    ) {
        TwoSlotParamMap map = new TwoSlotParamMap();
        map.origin = new Vec3(x, y, z);
        map.thisEntity = exec;
        //? if >=1.21.2 {
        ContextMap cm = createContextMap(map);
        if (cm != null) {
            return new LootParams(level, cm, Map.of(), 0.0f);
        }
        return new LootParams.Builder(level)
                .withParameter(LootContextParams.ORIGIN, map.origin)
                .withOptionalParameter(LootContextParams.THIS_ENTITY, exec)
                .create(LootContextParamSets.COMMAND);
        //? } else {
        //return new LootParams(level, map, Map.of(), 0.0f);
        //? }
    }

    static boolean evalFresh(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            LootItemCondition cond,
            boolean trackVisited
    ) {
        if (!trackVisited && cond instanceof LocationCheck loc) {
            return evalLocationCheckDirect(loc, level, x, y, z);
        }
        LootParams params = buildDirectCommandLootParams(level, exec, x, y, z);
        LootContext ctx = new LootContext.Builder(params).create(Optional.empty());
        if (trackVisited) {
            LootContext.VisitedEntry<?> entry = LootContext.createVisitedEntry(cond);
            if (!ctx.pushVisitedElement(entry)) {
                return false;
            }
            try {
                return evalConditionDirect(cond, ctx, level, x, y, z);
            } finally {
                ctx.popVisitedElement(entry);
            }
        }
        return evalConditionDirect(cond, ctx, level, x, y, z);
    }

    static ItemStack applyModifierFresh(
            ServerLevel level,
            @Nullable Entity exec,
            double x, double y, double z,
            LootItemFunction modifier,
            ItemStack stack
    ) {
        LootParams params = buildDirectCommandLootParams(level, exec, x, y, z);
        LootContext ctx = new LootContext.Builder(params).create(Optional.empty());
        LootContext.VisitedEntry<?> entry = LootContext.createVisitedEntry(modifier);
        boolean pushed = ctx.pushVisitedElement(entry);
        ItemStack result;
        try {
            result = modifier.apply(stack, ctx);
        } finally {
            if (pushed) {
                ctx.popVisitedElement(entry);
            }
        }
        //? if >=1.20.5 {
        result.limitSize(result.getMaxStackSize());
        //? }
        return result;
    }

    @Override
    public void resetForPool() {
        for (int i = 0; i < MAX_POOL_DEPTH; i++) {
            FrameSlot s = this.slots[i];
            if (s != null) {
                s.scrubAll();
            }
        }
        this.depth = 0;
    }

    // ---- Package-private diagnostics for unit tests ----

    int currentDepth() {
        return this.depth;
    }

    long totalContextBuilds() {
        long sum = 0L;
        for (FrameSlot s : this.slots) {
            if (s != null) sum += s.contextBuilds;
        }
        return sum;
    }

    long totalContextHits() {
        long sum = 0L;
        for (FrameSlot s : this.slots) {
            if (s != null) sum += s.contextHits;
        }
        return sum;
    }

    long freshFallbacks() {
        return this.freshFallbacks;
    }

    boolean hasAnyRetainedRefs() {
        for (FrameSlot s : this.slots) {
            if (s != null && (s.cachedLevel != null || s.cachedResolver != null
                    || s.cachedParams != null || s.cachedCtx != null
                    || s.cachedOrigin != null || s.map.origin != null || s.map.thisEntity != null)) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    LootContext cachedContextAt(int slotIndex) {
        if (slotIndex < 0 || slotIndex >= MAX_POOL_DEPTH) return null;
        FrameSlot s = this.slots[slotIndex];
        return s != null ? s.cachedCtx : null;
    }
}
