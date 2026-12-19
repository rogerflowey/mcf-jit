package com.mcfjit.ir.analysis;

import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.lower.opt.LocalSsaForm;
import com.mcfjit.ir.lower.opt.NaturalLoops;
import com.mcfjit.ir.model.IrPack;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * Shared, thread-safe, bounded, identity-keyed analysis cache for Orthogonal IR v2 passes and lowerers (ADR-5).
 * <p>
 * Lazily computes and caches:
 * <ul>
 *   <li>Layer-1 per-{@link IrPack} analyses: {@link CallGraph}, {@link EffectAnalyzer},
 *       {@link ContextLivenessAnalysis}, {@link SelectorAliasAnalysis.SnapshotAnalysis}</li>
 *   <li>Layer-2 per-{@link LoweredFunction} analyses: {@link CfgGraph}, forward {@link DominatorTree},
 *       post-dominator {@link DominatorTree}, {@link NaturalLoops}, {@link LocalSsaForm}</li>
 * </ul>
 * Because {@link IrPack} and {@link LoweredFunction} are immutable, identity-keyed caching automatically
 * invalidates stale results whenever a pass produces a transformed IR object while reusing cached results
 * across read-only passes and no-op passes!
 */
public final class AnalysisManager {

    private static final int DEFAULT_MAX_PACKS = 64;
    private static final int DEFAULT_MAX_FUNCTIONS = 256;

    private static final class IdentityKey<T> {
        final T ref;
        final int hash;

        IdentityKey(T ref) {
            this.ref = Objects.requireNonNull(ref, "ref");
            this.hash = System.identityHashCode(ref);
        }

        @Override
        public boolean equals(Object o) {
            return (o instanceof IdentityKey<?> other) && this.ref == other.ref;
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }

    private static final class PackEntry {
        CallGraph callGraph;
        EffectAnalyzer effects;
        ContextLivenessAnalysis contextLiveness;
        SelectorAliasAnalysis.SnapshotAnalysis snapshots;
    }

    private static final class FunctionEntry {
        CfgGraph cfg;
        DominatorTree dominatorTree;
        DominatorTree postDominatorTree;
        NaturalLoops naturalLoops;
        LocalSsaForm ssaForm;
    }

    private final Map<IdentityKey<IrPack>, PackEntry> packCache;
    private final Map<IdentityKey<LoweredFunction>, FunctionEntry> fnCache;

    public AnalysisManager() {
        this(DEFAULT_MAX_PACKS, DEFAULT_MAX_FUNCTIONS);
    }

    public AnalysisManager(int maxCachedPacks, int maxCachedFunctions) {
        int packCap = Math.max(1, maxCachedPacks);
        int fnCap = Math.max(1, maxCachedFunctions);
        this.packCache = new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<IdentityKey<IrPack>, PackEntry> eldest) {
                return size() > packCap;
            }
        };
        this.fnCache = new LinkedHashMap<>(32, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<IdentityKey<LoweredFunction>, FunctionEntry> eldest) {
                return size() > fnCap;
            }
        };
    }

    public static AnalysisManager forPack(IrPack pack) {
        AnalysisManager am = new AnalysisManager();
        am.packEntry(pack);
        return am;
    }

    private synchronized PackEntry packEntry(IrPack pack) {
        Objects.requireNonNull(pack, "pack");
        return packCache.computeIfAbsent(new IdentityKey<>(pack), k -> new PackEntry());
    }

    private synchronized FunctionEntry fnEntry(LoweredFunction fn) {
        Objects.requireNonNull(fn, "fn");
        return fnCache.computeIfAbsent(new IdentityKey<>(fn), k -> new FunctionEntry());
    }

    // ---- Layer-1 IrPack Analyses ----

    public synchronized CallGraph callGraph(IrPack pack) {
        PackEntry entry = packEntry(pack);
        if (entry.callGraph == null) {
            entry.callGraph = CallGraph.build(pack);
        }
        return entry.callGraph;
    }

    public synchronized EffectAnalyzer effects(IrPack pack) {
        PackEntry entry = packEntry(pack);
        if (entry.effects == null) {
            entry.effects = new EffectAnalyzer(pack);
        }
        return entry.effects;
    }

    public synchronized ContextLivenessAnalysis contextLiveness(IrPack pack) {
        PackEntry entry = packEntry(pack);
        if (entry.contextLiveness == null) {
            entry.contextLiveness = new ContextLivenessAnalysis(pack, effects(pack));
        }
        return entry.contextLiveness;
    }

    public synchronized SelectorAliasAnalysis.SnapshotAnalysis snapshots(IrPack pack) {
        PackEntry entry = packEntry(pack);
        if (entry.snapshots == null) {
            entry.snapshots = SelectorAliasAnalysis.analyzeSnapshots(pack, effects(pack));
        }
        return entry.snapshots;
    }

    // ---- Layer-2 LoweredFunction CFG/SSA Analyses ----

    public synchronized CfgGraph cfg(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        if (entry.cfg == null) {
            entry.cfg = CfgGraph.build(fn);
        }
        return entry.cfg;
    }

    public synchronized DominatorTree dominatorTree(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        if (entry.dominatorTree == null) {
            entry.dominatorTree = DominatorTree.compute(cfg(fn));
        }
        return entry.dominatorTree;
    }

    public synchronized DominatorTree postDominatorTree(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        if (entry.postDominatorTree == null) {
            entry.postDominatorTree = DominatorTree.computePostDominators(cfg(fn));
        }
        return entry.postDominatorTree;
    }

    public synchronized NaturalLoops naturalLoops(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        if (entry.naturalLoops == null) {
            entry.naturalLoops = NaturalLoops.compute(cfg(fn), dominatorTree(fn));
        }
        return entry.naturalLoops;
    }

    public synchronized LocalSsaForm ssaForm(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        if (entry.ssaForm == null) {
            entry.ssaForm = LocalSsaForm.build(fn, cfg(fn), dominatorTree(fn));
        }
        return entry.ssaForm;
    }

    // ---- Cache Lifecycle ----

    public synchronized void invalidate(IrPack pack) {
        if (pack != null) packCache.remove(new IdentityKey<>(pack));
    }

    public synchronized void invalidate(LoweredFunction fn) {
        if (fn != null) fnCache.remove(new IdentityKey<>(fn));
    }

    public synchronized void clear() {
        packCache.clear();
        fnCache.clear();
    }

    public synchronized int cachedPackCount() {
        return packCache.size();
    }

    public synchronized int cachedFunctionCount() {
        return fnCache.size();
    }
}
