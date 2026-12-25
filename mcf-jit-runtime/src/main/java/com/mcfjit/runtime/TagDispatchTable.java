package com.mcfjit.runtime;

import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.jit.abi.JitExecState;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Package-private collaborator owning {@code #tag} {@link MutableCallSite} registration,
 * generation-scoped member dispatch caching/invalidation, and runtime tag dispatch for
 * {@link TieredCallSiteRuntime}.
 */
final class TagDispatchTable<L, E> {

    private record TagDispatchEntry(ResourceId id, TieredCallSiteRuntime.FunctionSlot slot) {}

    private record TagDispatchCache(long generationId, TagDispatchEntry[] entries) {}

    private static final MethodHandle MH_TAG_DISPATCH;

    static {
        try {
            MH_TAG_DISPATCH = MethodHandles.lookup().findVirtual(
                    TagDispatchTable.class, "tagDispatch",
                    MethodType.methodType(void.class, ResourceId.class,
                            JitExecState.class, Object.class, Object.class,
                            double.class, double.class, double.class,
                            float.class, float.class, int.class));
        } catch (ReflectiveOperationException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    private final TieredCallSiteRuntime<L, E> runtime;
    private final Map<ResourceId, MutableCallSite> tagCallSites = new ConcurrentHashMap<>();
    private final Map<ResourceId, TagDispatchCache> tagDispatchCaches = new ConcurrentHashMap<>();

    TagDispatchTable(TieredCallSiteRuntime<L, E> runtime) {
        this.runtime = runtime;
    }

    int callSiteCount() {
        return tagCallSites.size();
    }

    MutableCallSite resolveTagCallSite(ResourceId tagId) {
        if (runtime.closed) {
            return ephemeralTagCallSite(tagId);
        }
        MutableCallSite existing = tagCallSites.get(tagId);
        if (existing != null) return existing;
        synchronized (runtime.installLock) {
            if (runtime.closed) {
                return ephemeralTagCallSite(tagId);
            }
            existing = tagCallSites.get(tagId);
            if (existing != null) return existing;
            MutableCallSite mcs = new MutableCallSite(runtime.abi.plainMethodType());
            mcs.setTarget(boundTagHandle(tagId));
            tagCallSites.put(tagId, mcs);
            return mcs;
        }
    }

    MutableCallSite resolveTagCallSiteForGeneration(
            ResourceId tagId,
            TieredCallSiteRuntime.CompilationGeneration<L, E> gen
    ) {
        if (runtime.closed || runtime.activeGeneration.generationId() != gen.generationId()
                || gen.isInvalidated()) {
            return ephemeralTagCallSite(tagId);
        }
        MutableCallSite existing = tagCallSites.get(tagId);
        if (existing != null) return existing;
        synchronized (runtime.installLock) {
            if (runtime.closed || runtime.activeGeneration.generationId() != gen.generationId()
                    || gen.isInvalidated()) {
                return ephemeralTagCallSite(tagId);
            }
            existing = tagCallSites.get(tagId);
            if (existing != null) return existing;
            MutableCallSite mcs = new MutableCallSite(runtime.abi.plainMethodType());
            mcs.setTarget(boundTagHandle(tagId));
            tagCallSites.put(tagId, mcs);
            return mcs;
        }
    }

    void resetUnderLock(LazyFunctionProvider provider, boolean pruneMissing, List<MutableCallSite> toSync) {
        tagDispatchCaches.clear();
        if (pruneMissing) {
            var tagIt = tagCallSites.entrySet().iterator();
            while (tagIt.hasNext()) {
                var e = tagIt.next();
                if (provider.resolveTagTargets(e.getKey()).isEmpty()) {
                    e.getValue().setTarget(boundTagHandle(e.getKey()));
                    toSync.add(e.getValue());
                    tagIt.remove();
                }
            }
        }
    }

    void resetAndClearOnCloseUnderLock(List<MutableCallSite> toSync) {
        for (var entry : tagCallSites.entrySet()) {
            entry.getValue().setTarget(boundTagHandle(entry.getKey()));
            toSync.add(entry.getValue());
        }
    }

    void clearMapsUnderLock() {
        tagCallSites.clear();
        tagDispatchCaches.clear();
    }

    private MutableCallSite ephemeralTagCallSite(ResourceId tagId) {
        MutableCallSite mcs = new MutableCallSite(runtime.abi.plainMethodType());
        mcs.setTarget(boundTagHandle(tagId));
        return mcs;
    }

    private MethodHandle boundTagHandle(ResourceId tagId) {
        return MH_TAG_DISPATCH.bindTo(this).bindTo(tagId).asType(runtime.abi.plainMethodType());
    }

    private TagDispatchCache getOrBuildTagDispatchCache(
            ResourceId tagId,
            TieredCallSiteRuntime.CompilationGeneration<L, E> gen
    ) {
        long genId = gen.generationId();
        TagDispatchCache cached = tagDispatchCaches.get(tagId);
        if (cached != null && cached.generationId() == genId) {
            return cached;
        }
        List<ResourceId> targets = gen.provider().resolveTagTargets(tagId);
        List<TagDispatchEntry> list = new ArrayList<>(targets.size());
        for (int i = 0; i < targets.size(); i++) {
            ResourceId targetId = targets.get(i);
            if (!gen.provider().functionExists(targetId)) continue;
            TieredCallSiteRuntime.FunctionSlot targetSlot =
                    runtime.getOrCreateSlotForGeneration(targetId, false, gen);
            if (targetSlot != null) {
                list.add(new TagDispatchEntry(targetId, targetSlot));
            }
        }
        TagDispatchCache built = new TagDispatchCache(genId, list.toArray(new TagDispatchEntry[0]));
        synchronized (runtime.installLock) {
            if (!runtime.closed && runtime.activeGeneration.generationId() == genId) {
                tagDispatchCaches.put(tagId, built);
            }
        }
        return built;
    }

    @SuppressWarnings("unchecked")
    private void tagDispatch(
            ResourceId tagId,
            JitExecState state,
            Object levelObj,
            Object execObj,
            double x, double y, double z,
            float yaw, float pitch,
            int ctxFlags
    ) throws Throwable {
        if (runtime.closed) return;
        boolean shortCircuitReturn = state.returnRunTagCall;
        state.returnRunTagCall = false;
        TieredCallSiteRuntime.CompilationGeneration<L, E> gen = runtime.activeGeneration;
        TagDispatchCache cache = getOrBuildTagDispatchCache(tagId, gen);
        TagDispatchEntry[] entries = cache.entries();
        boolean anyReturned = false;
        boolean anySuccess = false;
        int sumValue = 0;
        for (int i = 0; i < entries.length; i++) {
            if (state.remainingQuota <= 0 || runtime.closed) break;
            TagDispatchEntry entry = entries[i];
            state.hasReturned = false;
            state.returnSuccess = false;
            state.returnValue = 0;
            if (!runtime.enabled) {
                runtime.activeGeneration.fallbackInvoker().invoke(
                        entry.id(), false, state, (L) levelObj, (E) execObj,
                        x, y, z, yaw, pitch, ctxFlags, null);
            } else {
                TieredCallSiteRuntime.FunctionSlot targetSlot = entry.slot();
                TieredCallSiteRuntime.CompiledSlotState cs = targetSlot.compiledState;
                TieredCallSiteRuntime.Tier cur = targetSlot.tier.get();
                TieredCallSiteRuntime.CompilationGeneration<L, E> curGen = runtime.activeGeneration;
                if (cs != null
                        && (cur == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                                || cur == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED)
                        && cs.generationId() == curGen.generationId()
                        && !curGen.isInvalidated()
                        && !runtime.hasObjectiveChangedSince(cs)) {
                    if (cur == TieredCallSiteRuntime.Tier.TIER_1_COMPILED) {
                        runtime.clusterCoordinator.maybeScheduleTier2Cluster(targetSlot, curGen, cs, state);
                    }
                    runtime.invokeCalleeCompiled(targetSlot, curGen.generationId(), cs, state, levelObj, execObj,
                            x, y, z, yaw, pitch, ctxFlags, null);
                } else {
                    runtime.plainTrampoline(entry.id(), state, levelObj, execObj, x, y, z, yaw, pitch, ctxFlags);
                }
            }
            if (state.hasReturned) {
                if (shortCircuitReturn) {
                    // Vanilla FunctionCommand.queueFunctionsAsReturn: first returning tag member
                    // immediately discards remaining tag members and returns its value!
                    return;
                }
                anyReturned = true;
                anySuccess |= state.returnSuccess;
                sumValue += state.returnValue;
            }
            state.hasReturned = false;
        }
        if (anyReturned) {
            state.hasReturned = true;
            state.returnSuccess = anySuccess;
            state.returnValue = sumValue;
        }
    }
}
