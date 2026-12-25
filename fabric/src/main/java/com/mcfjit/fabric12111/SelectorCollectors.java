package com.mcfjit.fabric12111;

import com.mcfjit.ir.model.SelectorPlan;
import com.mcfjit.turbo.api.EntityIndexAccess;
import net.minecraft.server.ServerScoreboard;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.scores.Objective;
import org.jetbrains.annotations.Nullable;

import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Predicate;

/**
 * Package-private zero-allocation / bounded-allocation collectors and distance finalizers
 * extracted from {@link SelectorRuntimeOps} ({@link LazyEntityList}, {@link TopKCollector},
 * {@link SpatialTopKCollector}, {@link SpatialMatchPredicate}, {@link SpatialCountCollector},
 * {@link SingleEntityStream}).
 */
final class SelectorCollectors {

    private SelectorCollectors() {}

    /**
     * Lazy-allocating match accumulator: avoids allocating an {@link ArrayList} for 0-match
     * and 1-match selections while presenting a standard {@link List} view to spatial queries.
     */
    static final class LazyEntityList extends AbstractList<Entity> {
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
                        SelectorRuntimeOps.trackingOrderOrMax(idx, a),
                        SelectorRuntimeOps.trackingOrderOrMax(idx, b)));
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
    static final class TopKCollector {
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
                o = SelectorRuntimeOps.trackingOrderOrMax(uIdx, ents[idx]);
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
                        eo = SelectorRuntimeOps.trackingOrderOrMax(uIdx, e);
                        if (eo >= getOrResolveOrder(k - 1, uIdx)) return false;
                    }
                } else {
                    if (d < worstD) return false;
                    if (d == worstD) {
                        if (uIdx == null) return false;
                        if (multiLevel && levelOrd != levelOrds[k - 1]) return false;
                        eo = SelectorRuntimeOps.trackingOrderOrMax(uIdx, e);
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
                        if (eo < 0L) eo = SelectorRuntimeOps.trackingOrderOrMax(uIdx, e);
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
                    if (eo < 0L) eo = SelectorRuntimeOps.trackingOrderOrMax(uIdx, e);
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

    static final class SpatialTopKCollector extends AbstractList<Entity> implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final SelectorRuntimeOps.CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        private final SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm;
        private final int skipFlags;
        private final TopKCollector topK;
        boolean predInvoked;

        SpatialTopKCollector(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                SelectorRuntimeOps.CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs,
                @Nullable SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm,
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
            this.skipFlags = cs.positiveType != null ? SelectorRuntimeOps.SKIP_POSITIVE_TYPE : SelectorRuntimeOps.SKIP_NONE;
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
                if (e.isAlive()
                        && SelectorRuntimeOps.matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
                    topK.offerWithDist(e, d);
                }
                return false;
            }
            if (e.isAlive()
                    && SelectorRuntimeOps.matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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

    static final class SpatialMatchPredicate implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final SelectorRuntimeOps.CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        private final SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm;
        private final int skipFlags;
        boolean predInvoked;

        SpatialMatchPredicate(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                SelectorRuntimeOps.CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs,
                @Nullable SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm
        ) {
            this.searchLevel = searchLevel;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.sb = sb;
            this.hoistedObjs = hoistedObjs;
            this.hoistedTm = hoistedTm != null ? hoistedTm : (cs.hasTagFilters ? cs.resolveTagMask(searchLevel) : null);
            this.skipFlags = cs.positiveType != null ? SelectorRuntimeOps.SKIP_POSITIVE_TYPE : SelectorRuntimeOps.SKIP_NONE;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            return e.isAlive()
                    && SelectorRuntimeOps.matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags);
        }
    }

    /**
     * Zero-{@link ArrayList} spatial counting collector: signals {@code ABORT} to
     * {@link ServerLevel#getEntities} the instant {@code count >= cap}.
     */
    static final class SpatialCountCollector extends AbstractList<Entity> implements Predicate<Entity> {
        private final ServerLevel searchLevel;
        private final double ox, oy, oz;
        private final SelectorRuntimeOps.CompiledSelector cs;
        private final ServerScoreboard sb;
        private final Objective[] hoistedObjs;
        private final SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm;
        private final int skipFlags;
        private final int cap;
        int count;
        boolean aborted;
        boolean predInvoked;

        SpatialCountCollector(
                ServerLevel searchLevel,
                double ox, double oy, double oz,
                SelectorRuntimeOps.CompiledSelector cs,
                ServerScoreboard sb,
                Objective[] hoistedObjs,
                @Nullable SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm,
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
            this.skipFlags = cs.positiveType != null ? SelectorRuntimeOps.SKIP_POSITIVE_TYPE : SelectorRuntimeOps.SKIP_NONE;
            this.cap = cap;
        }

        @Override
        public boolean test(Entity e) {
            predInvoked = true;
            if (e.isAlive()
                    && SelectorRuntimeOps.matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, skipFlags)) {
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
    static final class SingleEntityStream extends AbstractList<Entity> implements Predicate<Entity> {
        final SelectorPlan.SelectorSort sort;
        final double ox, oy, oz;
        private final SelectorRuntimeOps.CompiledSelector cs;
        private ServerLevel searchLevel;
        private ServerScoreboard sb;
        private Objective[] hoistedObjs;
        private SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm;
        private final int spatialSkipFlags;
        private EntityIndexAccess unorderedIdx;
        private int levelOrd;
        private int bestLevelOrd;
        private long bestTrackingSeq = -1L;
        Entity best;
        double bestDistSq;
        int seen;
        boolean done;
        boolean predInvoked;

        SingleEntityStream(
                SelectorPlan.SelectorSort sort,
                double ox, double oy, double oz,
                SelectorRuntimeOps.CompiledSelector cs
        ) {
            this.sort = sort;
            this.ox = ox;
            this.oy = oy;
            this.oz = oz;
            this.cs = cs;
            this.spatialSkipFlags = cs.positiveType != null ? SelectorRuntimeOps.SKIP_POSITIVE_TYPE : SelectorRuntimeOps.SKIP_NONE;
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
                @Nullable SelectorRuntimeOps.CompiledSelector.TagMaskCache hoistedTm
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
                    bestTrackingSeq = SelectorRuntimeOps.trackingOrderOrMax(uIdx, best);
                }
                long seq = SelectorRuntimeOps.trackingOrderOrMax(uIdx, e);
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
                    bestTrackingSeq = SelectorRuntimeOps.trackingOrderOrMax(uIdx, best);
                }
                long seq = SelectorRuntimeOps.trackingOrderOrMax(uIdx, e);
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
            if (e.isAlive()
                    && SelectorRuntimeOps.matchesFast(searchLevel, e, ox, oy, oz, cs, sb, hoistedObjs, hoistedTm, spatialSkipFlags)) {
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

    // ---- Distance/random/arbitrary list finalization helpers ----

    static List<Entity> finalizeSelection(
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
                            if (eo < 0L) eo = SelectorRuntimeOps.trackingOrderOrMax(unorderedIdx, e);
                            long po = topO[p - 1];
                            if (po < 0L) {
                                po = SelectorRuntimeOps.trackingOrderOrMax(unorderedIdx, topE[p - 1]);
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
                        eo = SelectorRuntimeOps.trackingOrderOrMax(unorderedIdx, e);
                        long lastO = topO[k - 1];
                        if (lastO < 0L) {
                            lastO = SelectorRuntimeOps.trackingOrderOrMax(unorderedIdx, topE[k - 1]);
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
                                if (eo < 0L) eo = SelectorRuntimeOps.trackingOrderOrMax(unorderedIdx, e);
                                long po = topO[p - 1];
                                if (po < 0L) {
                                    po = SelectorRuntimeOps.trackingOrderOrMax(unorderedIdx, topE[p - 1]);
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
            orders[i] = SelectorRuntimeOps.trackingOrderOrMax(idx, es[low + i]);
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
        Arrays.sort(sub, (a, b) -> Long.compare(
                SelectorRuntimeOps.trackingOrderOrMax(idx, a),
                SelectorRuntimeOps.trackingOrderOrMax(idx, b)));
        System.arraycopy(sub, 0, es, low, len);
    }

    private static void sortListRangeByTrackingOrder(ArrayList<Entity> list, int low, int high, EntityIndexAccess idx) {
        int len = high - low;
        if (len <= 1) return;
        long[] orders = new long[len];
        for (int i = 0; i < len; i++) {
            orders[i] = SelectorRuntimeOps.trackingOrderOrMax(idx, list.get(low + i));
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
}
