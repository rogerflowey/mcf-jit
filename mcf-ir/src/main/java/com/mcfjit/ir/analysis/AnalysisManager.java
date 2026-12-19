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
        volatile CallGraph callGraph;
        volatile EffectAnalyzer effects;
        volatile ContextLivenessAnalysis contextLiveness;
        volatile SelectorAliasAnalysis.SnapshotAnalysis snapshots;
    }

    private static final class FunctionEntry {
        volatile CfgGraph cfg;
        volatile DominatorTree dominatorTree;
        volatile DominatorTree postDominatorTree;
        volatile NaturalLoops naturalLoops;
        volatile LocalSsaForm ssaForm;
    }

    private final Object packLock = new Object();
    private final Object fnLock = new Object();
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

    /**
     * Pre-populates cached pack-level analyses computed by a caller so downstream lowering/optimization
     * reuses them in O(1) without recomputing full-pack fixed-point analyses.
     */
    public AnalysisManager prepopulate(
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis contextLiveness
    ) {
        Objects.requireNonNull(pack, "pack");
        PackEntry entry = packEntry(pack);
        synchronized (entry) {
            if (effects != null && entry.effects == null) {
                entry.effects = effects;
            }
            if (contextLiveness != null && entry.contextLiveness == null) {
                entry.contextLiveness = contextLiveness;
            }
        }
        return this;
    }

    private PackEntry packEntry(IrPack pack) {
        Objects.requireNonNull(pack, "pack");
        synchronized (packLock) {
            return packCache.computeIfAbsent(new IdentityKey<>(pack), k -> new PackEntry());
        }
    }

    private FunctionEntry fnEntry(LoweredFunction fn) {
        Objects.requireNonNull(fn, "fn");
        synchronized (fnLock) {
            return fnCache.computeIfAbsent(new IdentityKey<>(fn), k -> new FunctionEntry());
        }
    }

    // ---- Layer-1 IrPack Analyses ----

    public CallGraph callGraph(IrPack pack) {
        PackEntry entry = packEntry(pack);
        CallGraph cached = entry.callGraph;
        if (cached != null) return cached;
        synchronized (entry) {
            if (entry.callGraph == null) {
                entry.callGraph = CallGraph.build(pack);
            }
            return entry.callGraph;
        }
    }

    public EffectAnalyzer effects(IrPack pack) {
        PackEntry entry = packEntry(pack);
        EffectAnalyzer cached = entry.effects;
        if (cached != null) return cached;
        synchronized (entry) {
            if (entry.effects == null) {
                entry.effects = new EffectAnalyzer(pack);
            }
            return entry.effects;
        }
    }

    public ContextLivenessAnalysis contextLiveness(IrPack pack) {
        PackEntry entry = packEntry(pack);
        ContextLivenessAnalysis cached = entry.contextLiveness;
        if (cached != null) return cached;
        EffectAnalyzer ea = effects(pack);
        synchronized (entry) {
            if (entry.contextLiveness == null) {
                entry.contextLiveness = new ContextLivenessAnalysis(pack, ea);
            }
            return entry.contextLiveness;
        }
    }

    public SelectorAliasAnalysis.SnapshotAnalysis snapshots(IrPack pack) {
        PackEntry entry = packEntry(pack);
        SelectorAliasAnalysis.SnapshotAnalysis cached = entry.snapshots;
        if (cached != null) return cached;
        EffectAnalyzer ea = effects(pack);
        synchronized (entry) {
            if (entry.snapshots == null) {
                entry.snapshots = SelectorAliasAnalysis.analyzeSnapshots(pack, ea);
            }
            return entry.snapshots;
        }
    }

    // ---- Layer-2 LoweredFunction CFG/SSA Analyses ----

    public CfgGraph cfg(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        CfgGraph cached = entry.cfg;
        if (cached != null) return cached;
        synchronized (entry) {
            if (entry.cfg == null) {
                entry.cfg = CfgGraph.build(fn);
            }
            return entry.cfg;
        }
    }

    public DominatorTree dominatorTree(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        DominatorTree cached = entry.dominatorTree;
        if (cached != null) return cached;
        CfgGraph cfg = cfg(fn);
        synchronized (entry) {
            if (entry.dominatorTree == null) {
                entry.dominatorTree = DominatorTree.compute(cfg);
            }
            return entry.dominatorTree;
        }
    }

    public DominatorTree postDominatorTree(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        DominatorTree cached = entry.postDominatorTree;
        if (cached != null) return cached;
        CfgGraph cfg = cfg(fn);
        synchronized (entry) {
            if (entry.postDominatorTree == null) {
                entry.postDominatorTree = DominatorTree.computePostDominators(cfg);
            }
            return entry.postDominatorTree;
        }
    }

    public NaturalLoops naturalLoops(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        NaturalLoops cached = entry.naturalLoops;
        if (cached != null) return cached;
        CfgGraph cfg = cfg(fn);
        DominatorTree dom = dominatorTree(fn);
        synchronized (entry) {
            if (entry.naturalLoops == null) {
                entry.naturalLoops = NaturalLoops.compute(cfg, dom);
            }
            return entry.naturalLoops;
        }
    }

    public LocalSsaForm ssaForm(LoweredFunction fn) {
        FunctionEntry entry = fnEntry(fn);
        LocalSsaForm cached = entry.ssaForm;
        if (cached != null) return cached;
        CfgGraph cfg = cfg(fn);
        DominatorTree dom = dominatorTree(fn);
        synchronized (entry) {
            if (entry.ssaForm == null) {
                entry.ssaForm = LocalSsaForm.build(fn, cfg, dom);
            }
            return entry.ssaForm;
        }
    }

    // ---- Cache Lifecycle ----

    public void invalidate(IrPack pack) {
        if (pack != null) {
            synchronized (packLock) {
                packCache.remove(new IdentityKey<>(pack));
            }
        }
    }

    public void invalidate(LoweredFunction fn) {
        if (fn != null) {
            synchronized (fnLock) {
                fnCache.remove(new IdentityKey<>(fn));
            }
        }
    }

    public void clear() {
        synchronized (packLock) {
            packCache.clear();
        }
        synchronized (fnLock) {
            fnCache.clear();
        }
    }

    public int cachedPackCount() {
        synchronized (packLock) {
            return packCache.size();
        }
    }

    public int cachedFunctionCount() {
        synchronized (fnLock) {
            return fnCache.size();
        }
    }
}
