package com.mcfjit.runtime;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.NonPropLoopAnalyzer;
import com.mcfjit.ir.model.Callee;
import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.FunctionKind;
import com.mcfjit.ir.model.IrFunction;
import com.mcfjit.ir.model.IrOp;
import com.mcfjit.ir.model.IrPack;
import com.mcfjit.ir.model.IrTraversal;
import com.mcfjit.ir.model.ObjectiveKind;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.pass.ClusterPlanner;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.CompiledPlainEntry;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.codegen.ClusterBytecodeCompiler;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MutableCallSite;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Package-private coordinator owning Tier-2 Call-Cluster planning, profile-guided promotion,
 * compilation, installation, and safe fault demotion for {@link TieredCallSiteRuntime}.
 */
final class ClusterPromotionCoordinator<L, E> {

    private final TieredCallSiteRuntime<L, E> runtime;
    private final ClusterPlanner clusterPlanner = new ClusterPlanner();
    private final ClusterBytecodeCompiler clusterCompiler;
    private final AtomicInteger tier2ClusterCompiledCount = new AtomicInteger(0);
    private final AtomicInteger tier2ClusterDemoteCount = new AtomicInteger(0);
    private volatile int tier2ClusterThreshold;

    ClusterPromotionCoordinator(
            TieredCallSiteRuntime<L, E> runtime,
            McfBytecodeCompiler compiler,
            int tier2ClusterThreshold
    ) {
        this.runtime = runtime;
        this.clusterCompiler = new ClusterBytecodeCompiler(compiler);
        this.tier2ClusterThreshold = tier2ClusterThreshold;
    }

    static int defaultThreshold() {
        String prop = System.getProperty(TieredCallSiteRuntime.TIER2_CLUSTER_THRESHOLD_SYS_PROP);
        if (prop != null && !prop.isBlank()) {
            try {
                return Integer.parseInt(prop.trim());
            } catch (NumberFormatException ignored) {
                // Fall back to default
            }
        }
        return TieredCallSiteRuntime.DEFAULT_TIER2_CLUSTER_THRESHOLD;
    }

    int threshold() { return tier2ClusterThreshold; }
    void setThreshold(int threshold) { this.tier2ClusterThreshold = threshold; }
    int compiledCount() { return tier2ClusterCompiledCount.get(); }
    int demoteCount() { return tier2ClusterDemoteCount.get(); }

    boolean isClusterSlot(ResourceId id) {
        if (id == null || runtime.closed) return false;
        TieredCallSiteRuntime.FunctionSlot slot = runtime.plainSlots.get(id);
        if (slot == null) return false;
        TieredCallSiteRuntime.CompiledSlotState cs = slot.compiledState;
        return cs != null && cs.isCluster()
                && cs.generationId() == runtime.activeGeneration.generationId()
                && !runtime.activeGeneration.isInvalidated();
    }

    int plainWarmupSampleTarget() {
        int threshold = this.tier2ClusterThreshold;
        return (threshold > 0 && !runtime.config.strictQuota()) ? threshold : 0;
    }

    boolean shouldDeferArmingPlainSlot(
            TieredCallSiteRuntime.FunctionSlot slot,
            long genId,
            TieredCallSiteRuntime.CompiledSlotState cs,
            TieredCallSiteRuntime.Tier targetTier
    ) {
        if (!runtime.enabled || runtime.closed || cs == null || cs.plainEntry() == null) {
            return false;
        }
        if (cs.isCluster() || targetTier == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
            return false;
        }
        int target = plainWarmupSampleTarget();
        if (target <= 0) {
            return false;
        }
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId) {
            return false;
        }
        return slot.hasNonInlinedStaticCalls || slot.invocations.get() < target;
    }

    void armPlainSlotIfCurrent(
            TieredCallSiteRuntime.FunctionSlot slot,
            TieredCallSiteRuntime.CompilationGeneration<L, E> gen,
            TieredCallSiteRuntime.CompiledSlotState expectedState
    ) {
        CompiledPlainEntry entry = expectedState.plainEntry();
        if (entry == null || slot.plainCallSlot == null) return;
        synchronized (runtime.installLock) {
            if (!runtime.closed && runtime.enabled
                    && runtime.activeGeneration.generationId() == gen.generationId()
                    && !gen.isInvalidated()
                    && runtime.plainSlots.get(slot.id) == slot
                    && slot.compiledState == expectedState
                    && !runtime.hasObjectiveChangedSince(
                            expectedState.assumedDummyObjectives(), expectedState.objSnapStamp())) {
                TieredCallSiteRuntime.Tier cur = slot.tier.get();
                if (cur == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                        || cur == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
                    slot.plainCallSlot.activeEntry = entry;
                }
            }
        }
    }

    void recordCompiledPlainWarmupHit(
            TieredCallSiteRuntime.FunctionSlot slot,
            TieredCallSiteRuntime.CompilationGeneration<L, E> gen,
            TieredCallSiteRuntime.CompiledSlotState cs,
            JitExecState state
    ) {
        int target = plainWarmupSampleTarget();
        if (target <= 0 || cs.isCluster() || slot.tier.get() == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED) {
            armPlainSlotIfCurrent(slot, gen, cs);
            return;
        }
        long genId = gen.generationId();
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId) {
            armPlainSlotIfCurrent(slot, gen, cs);
            return;
        }
        long calls = slot.invocations.incrementAndGet();
        if (calls >= target) {
            armPlainSlotIfCurrent(slot, gen, cs);
            if (slot.hasNonInlinedStaticCalls && (state == null || !state.strictQuota)) {
                submitAsyncClusterCompile(slot, gen);
            }
        }
    }

    void maybeScheduleTier2Cluster(
            TieredCallSiteRuntime.FunctionSlot slot,
            TieredCallSiteRuntime.CompilationGeneration<L, E> gen,
            TieredCallSiteRuntime.CompiledSlotState cs,
            JitExecState state
    ) {
        int threshold = this.tier2ClusterThreshold;
        if (threshold <= 0
                || runtime.config.strictQuota()
                || (state != null && state.strictQuota)) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                armPlainSlotIfCurrent(slot, gen, cs);
            }
            return;
        }
        if (!slot.hasNonInlinedStaticCalls) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                recordCompiledPlainWarmupHit(slot, gen, cs, state);
            }
            return;
        }
        long genId = gen.generationId();
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                armPlainSlotIfCurrent(slot, gen, cs);
            }
            return;
        }
        long calls = slot.invocations.incrementAndGet();
        if (calls >= threshold) {
            if (slot.plainCallSlot != null && slot.plainCallSlot.activeEntry == null) {
                armPlainSlotIfCurrent(slot, gen, cs);
            }
            submitAsyncClusterCompile(slot, gen);
        }
    }

    boolean requestAsyncClusterCompile(ResourceId fnId) {
        if (!runtime.enabled || runtime.closed || fnId == null
                || runtime.config.strictQuota() || tier2ClusterThreshold <= 0) {
            return false;
        }
        TieredCallSiteRuntime.CompilationGeneration<L, E> gen = runtime.activeGeneration;
        if (gen.isInvalidated()) {
            return false;
        }
        TieredCallSiteRuntime.FunctionSlot slot = runtime.getOrCreateSlotForGeneration(fnId, false, gen);
        if (slot == null) {
            return false;
        }
        return submitAsyncClusterCompile(slot, gen);
    }

    boolean submitAsyncClusterCompile(
            TieredCallSiteRuntime.FunctionSlot slot,
            TieredCallSiteRuntime.CompilationGeneration<L, E> submittedGen
    ) {
        if (runtime.closed || runtime.config.strictQuota() || slot.isMacro) {
            return false;
        }
        long genId = submittedGen.generationId();
        if (slot.clusterRequestedGen == genId || slot.clusterBlockedGen == genId
                || slot.failedGeneration == genId) {
            return false;
        }
        // Snapshot objective kinds STRICTLY on the calling/server thread before queuing async work!
        long objSnapStamp = runtime.objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = submittedGen.provider().snapshotObjectiveKinds();

        synchronized (runtime.installLock) {
            if (runtime.closed || runtime.activeGeneration.generationId() != genId
                    || submittedGen.isInvalidated()
                    || runtime.plainSlots.get(slot.id) != slot
                    || slot.failedGeneration == genId
                    || slot.clusterRequestedGen == genId
                    || slot.clusterBlockedGen == genId
                    || slot.tier.get() == TieredCallSiteRuntime.Tier.FAILED_FALLBACK) {
                return false;
            }
            TieredCallSiteRuntime.CompiledSlotState cs = slot.compiledState;
            if (cs != null && cs.isCluster() && cs.generationId() == genId) {
                slot.clusterRequestedGen = genId;
                return false;
            }
            slot.clusterRequestedGen = genId;
        }

        ThreadPoolExecutor exec = runtime.getOrCreateCompilerExecutor();
        if (exec == null || runtime.closed) {
            synchronized (runtime.installLock) {
                if (runtime.activeGeneration.generationId() == genId && slot.clusterRequestedGen == genId) {
                    slot.clusterRequestedGen = -1L;
                }
            }
            return false;
        }

        runtime.pendingAsyncCompiles.incrementAndGet();
        try {
            exec.execute(new TieredCallSiteRuntime.CompileTask(genId, slot.id, () -> {
                try {
                    if (runtime.closed || runtime.activeGeneration.generationId() != genId
                            || submittedGen.isInvalidated()
                            || slot.clusterBlockedGen == genId) {
                        runtime.asyncCompilesDiscarded.incrementAndGet();
                        runtime.listener.onCompileDiscarded(slot.id, genId, "cluster_superseded_before_start");
                        return;
                    }
                    compileClusterAndInstall(slot, submittedGen, objKinds, objSnapStamp, true);
                } finally {
                    runtime.finishPendingAsync();
                }
            }));
            return true;
        } catch (RejectedExecutionException rejected) {
            synchronized (runtime.installLock) {
                if (runtime.activeGeneration.generationId() == genId && slot.clusterRequestedGen == genId) {
                    slot.clusterRequestedGen = -1L;
                }
            }
            runtime.finishPendingAsync();
            return false;
        }
    }

    HiddenClassLoader.LoadedClass compileClusterNow(ResourceId fnId) {
        Objects.requireNonNull(fnId, "fnId");
        if (runtime.closed) {
            throw new IllegalStateException("TieredCallSiteRuntime is closed");
        }
        if (runtime.config.strictQuota()) {
            return null;
        }
        TieredCallSiteRuntime.CompilationGeneration<L, E> gen = runtime.activeGeneration;
        if (gen.isInvalidated()) {
            return null;
        }
        TieredCallSiteRuntime.FunctionSlot slot = runtime.getOrCreateSlotForGeneration(fnId, false, gen);
        if (slot == null) {
            return null;
        }
        long genId = gen.generationId();
        synchronized (runtime.installLock) {
            if (runtime.closed || runtime.activeGeneration.generationId() != genId
                    || gen.isInvalidated()
                    || slot.failedGeneration == genId
                    || slot.clusterBlockedGen == genId
                    || slot.tier.get() == TieredCallSiteRuntime.Tier.FAILED_FALLBACK) {
                return null;
            }
            TieredCallSiteRuntime.CompiledSlotState existing = slot.compiledState;
            if (existing != null && existing.isCluster() && existing.generationId() == genId
                    && !runtime.hasObjectiveChangedSince(
                            existing.assumedDummyObjectives(), existing.objSnapStamp())) {
                return existing.loadedClass();
            }
            slot.clusterRequestedGen = genId;
        }
        long objSnapStamp = runtime.objectiveChangeSeq.get();
        Map<String, ObjectiveKind> objKinds = gen.provider().snapshotObjectiveKinds();
        TieredCallSiteRuntime.CompiledSlotState installed =
                compileClusterAndInstall(slot, gen, objKinds, objSnapStamp, false);
        return installed != null ? installed.loadedClass() : null;
    }

    private TieredCallSiteRuntime.CompiledSlotState compileClusterAndInstall(
            TieredCallSiteRuntime.FunctionSlot slot,
            TieredCallSiteRuntime.CompilationGeneration<L, E> gen,
            Map<String, ObjectiveKind> objKinds,
            long objSnapStamp,
            boolean isAsync
    ) {
        long genId = gen.generationId();
        long t0 = System.nanoTime();
        try {
            if (runtime.closed || runtime.config.strictQuota() || runtime.activeGeneration.generationId() != genId
                    || gen.isInvalidated()
                    || slot.failedGeneration == genId || slot.clusterBlockedGen == genId) {
                return null;
            }
            Optional<IrPack> rawPackOpt = gen.provider().loadClosurePack(slot.id, false, objKinds);
            if (rawPackOpt.isEmpty()) {
                slot.clusterBlockedGen = genId;
                return null;
            }
            IrPack rawPack = rawPackOpt.get();
            if (rawPack.functions().isEmpty()) {
                slot.clusterBlockedGen = genId;
                return null;
            }

            boolean verifyIr = runtime.config.verifyIrOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled();
            AnalysisManager sharedAnalyses = new AnalysisManager();
            Map<ResourceId, Set<Integer>> nonPropLoopsByMember = new HashMap<>();
            Map<ResourceId, IrPack> memberRawPacks = new HashMap<>();

            ClusterPlanner.MemberEligibility eligibility = new ClusterPlanner.MemberEligibility() {
                @Override
                public boolean isEligible(ResourceId id) {
                    if (runtime.closed || runtime.activeGeneration.generationId() != genId) return false;
                    TieredCallSiteRuntime.FunctionSlot s = runtime.plainSlots.get(id);
                    return s == null || (s.failedGeneration != genId
                            && s.tier.get() != TieredCallSiteRuntime.Tier.FAILED_FALLBACK);
                }

                @Override
                public long invocationCount(ResourceId id) {
                    TieredCallSiteRuntime.FunctionSlot s = runtime.plainSlots.get(id);
                    return s != null ? s.invocations() : 0L;
                }
            };

            ClusterPlanner.ClusterPlan plan = clusterPlanner.plan(slot.id, rawPack, memberId -> {
                if (runtime.closed || runtime.activeGeneration.generationId() != genId
                        || gen.isInvalidated()) {
                    return null;
                }
                try {
                    IrPack memberRawPack = (memberId.equals(slot.id)
                            || packHasCompleteDirectNeighborhood(rawPack, memberId))
                            ? rawPack
                            : gen.provider().loadClosurePack(memberId, false, objKinds).orElse(rawPack);
                    memberRawPacks.put(memberId, memberRawPack);
                    IrPack optPack = verifyIr
                            ? runtime.pipeline.runWithStats(memberRawPack, memberId, sharedAnalyses, true).pack()
                            : runtime.pipeline.runForFunction(memberRawPack, memberId, sharedAnalyses);
                    IrFunction optFn = optPack.function(memberId);
                    if (optFn == null || optFn.kind() != FunctionKind.PLAIN) {
                        return null;
                    }
                    EffectAnalyzer effects = sharedAnalyses.effects(optPack);
                    ContextLivenessAnalysis liveness = sharedAnalyses.contextLiveness(optPack);
                    SelectorAliasAnalysis.SnapshotAnalysis snapshots =
                            SelectorAliasAnalysis.analyzeFunctionSnapshots(optFn, effects);
                    LoweredFunction lf = runtime.lowerer.lower(optFn, optPack, effects, liveness, snapshots);
                    if (verifyIr && lf != null) {
                        IrVerifier.assertValid(lf);
                    }
                    if (lf != null) {
                        nonPropLoopsByMember.put(memberId, NonPropLoopAnalyzer.collectNonPropLoopIds(optFn.body()));
                    }
                    return lf;
                } catch (VirtualMachineError vme) {
                    throw vme;
                } catch (Throwable t) {
                    if (TieredCallSiteRuntime.isVerifyFailFastError(t)) {
                        if (t instanceof RuntimeException re) throw re;
                        if (t instanceof Error err) throw err;
                    }
                    return null;
                }
            }, eligibility);

            if (plan == null) {
                slot.clusterBlockedGen = genId;
                return null;
            }

            Set<String> assumedDummies = new LinkedHashSet<>();
            for (int i = 0; i < plan.size(); i++) {
                ResourceId mid = plan.members().get(i);
                IrPack mPack = memberRawPacks.getOrDefault(mid, rawPack);
                ClusterPlanner.collectAssumedDummyObjectives(plan.loweredMembers().get(i), mPack, assumedDummies);
            }
            Set<String> immutableAssumed = assumedDummies.isEmpty() ? Set.of() : Set.copyOf(assumedDummies);
            if (runtime.hasObjectiveChangedSince(immutableAssumed, objSnapStamp)) {
                if (isAsync) {
                    runtime.asyncCompilesDiscarded.incrementAndGet();
                    runtime.listener.onCompileDiscarded(slot.id, genId, "cluster_objective_changed");
                }
                return null;
            }

            ClusterBytecodeCompiler.CompiledClusterArtifact artifact = clusterCompiler.compileCluster(
                    plan, runtime.resolverForGeneration(gen), nonPropLoopsByMember);
            if (artifact == null) {
                slot.clusterBlockedGen = genId;
                return null;
            }

            if (runtime.config.verifyBytecodeOnCompile() || HiddenClassLoader.isGlobalVerifyEnabled()) {
                HiddenClassLoader.verifyBytecode(artifact.bytecode(), runtime.abi.levelClass().getClassLoader());
            }

            if (runtime.closed || runtime.activeGeneration.generationId() != genId
                    || gen.isInvalidated()
                    || slot.clusterBlockedGen == genId) {
                if (isAsync) {
                    runtime.asyncCompilesDiscarded.incrementAndGet();
                    runtime.listener.onCompileDiscarded(slot.id, genId, "cluster_superseded_after_codegen");
                }
                return null;
            }

            ConstPool linkedCp = artifact.constPool().map(runtime.config.constPoolLinker());
            HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                    artifact.bytecode(), linkedCp, artifact.entryMethodName(), runtime.abi.plainMethodType());
            MethodHandle erasedHandle = loaded.entryHandle().asType(TieredCallSiteRuntime.ERASED_PLAIN_MT);

            synchronized (runtime.installLock) {
                if (runtime.closed || runtime.activeGeneration.generationId() != genId
                        || gen.isInvalidated()
                        || runtime.plainSlots.get(slot.id) != slot
                        || slot.failedGeneration == genId
                        || slot.clusterBlockedGen == genId
                        || slot.tier.get() == TieredCallSiteRuntime.Tier.FAILED_FALLBACK) {
                    if (isAsync) {
                        runtime.asyncCompilesDiscarded.incrementAndGet();
                        runtime.listener.onCompileDiscarded(slot.id, genId, "cluster_superseded_before_install");
                    }
                    return null;
                }
                if (runtime.hasObjectiveChangedSince(immutableAssumed, objSnapStamp)) {
                    if (isAsync) {
                        runtime.asyncCompilesDiscarded.incrementAndGet();
                        runtime.listener.onCompileDiscarded(slot.id, genId, "cluster_objective_changed_before_install");
                    }
                    return null;
                }
                TieredCallSiteRuntime.CompiledSlotState existing = slot.compiledState;
                TieredCallSiteRuntime.Tier cur = slot.tier.get();
                boolean existingValid = existing != null
                        && existing.generationId() == genId
                        && !runtime.hasObjectiveChangedSince(
                                existing.assumedDummyObjectives(), existing.objSnapStamp());
                boolean wasAlreadyCompiled = existingValid
                        && (cur == TieredCallSiteRuntime.Tier.TIER_1_COMPILED
                                || cur == TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED);
                TieredCallSiteRuntime.CompiledSlotState tier1Backup =
                        (existingValid && !existing.isCluster()) ? existing : null;

                loaded.bindFaultToken(new TieredCallSiteRuntime.FaultToken(slot, genId, true));
                TieredCallSiteRuntime.CompiledSlotState clusterState = new TieredCallSiteRuntime.CompiledSlotState(
                        genId, objSnapStamp, loaded, java.util.List.of(), erasedHandle,
                        immutableAssumed, true, tier1Backup);

                slot.activeCompileToken = runtime.compileTokenSeq.incrementAndGet();
                slot.compiledState = clusterState;
                slot.tier.set(TieredCallSiteRuntime.Tier.TIER_2_SPECIALIZED);
                slot.plainCallSlot.activeEntry = runtime.enabled ? clusterState.plainEntry() : null;
                MutableCallSite mcs = slot.callSite;
                if (mcs != null) {
                    MethodHandle targetHandle = runtime.enabled
                            ? runtime.buildPlainCallSiteTarget(slot, genId, loaded)
                            : runtime.boundPlainTrampoline(slot.id);
                    mcs.setTarget(targetHandle);
                    MutableCallSite.syncAll(new MutableCallSite[]{mcs});
                }
                runtime.installLock.notifyAll();

                long elapsed = System.nanoTime() - t0;
                if (!wasAlreadyCompiled) {
                    runtime.compiledCount.incrementAndGet();
                }
                runtime.tier2HotSwapCount.incrementAndGet();
                tier2ClusterCompiledCount.incrementAndGet();
                runtime.totalCompileNanos.addAndGet(elapsed);
                if (isAsync) {
                    runtime.asyncCompilesCompleted.incrementAndGet();
                }
                runtime.listener.onCompileSucceeded(slot.id, genId, isAsync, elapsed,
                        loaded.bytecodeSize(), artifact.methodCount());
                return clusterState;
            }
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            if (TieredCallSiteRuntime.isVerifyFailFastError(t)) {
                if (t instanceof RuntimeException re) throw re;
                if (t instanceof Error err) throw err;
            }
            // Cluster compile failure NEVER blacklists the Tier-1 root slot!
            slot.clusterBlockedGen = genId;
            return null;
        }
    }

    /**
     * Safely demotes a faulting Tier-2 Call-Cluster root slot WITHOUT blacklisting the root:
     * marks {@code slot.clusterBlockedGen = expectedGenId} and atomically restores its per-function
     * Tier-1 target (or {@link TieredCallSiteRuntime.Tier#TIER_0_FALLBACK} for clean Tier-1 recompile)
     * so on the next tick per-function {@code $runChecked} isolates and blacklists ONLY the actual faulting leaf!
     */
    void demoteFailedCluster(TieredCallSiteRuntime.FunctionSlot slot, long expectedGenId) {
        if (slot == null || runtime.closed) return;
        synchronized (runtime.installLock) {
            if (runtime.closed || runtime.activeGeneration.generationId() != expectedGenId) {
                return;
            }
            slot.clusterBlockedGen = expectedGenId;
            slot.clusterRequestedGen = expectedGenId;
            TieredCallSiteRuntime.CompiledSlotState curState = slot.compiledState;
            if (curState == null || !curState.isCluster() || curState.generationId() != expectedGenId) {
                return;
            }
            slot.activeCompileToken = runtime.compileTokenSeq.incrementAndGet();
            TieredCallSiteRuntime.CompiledSlotState backup = curState.tier1Backup();
            MutableCallSite mcs = slot.callSite;
            if (backup != null
                    && backup.generationId() == expectedGenId
                    && !runtime.activeGeneration.isInvalidated()
                    && !runtime.hasObjectiveChangedSince(
                            backup.assumedDummyObjectives(), backup.objSnapStamp())) {
                backup.loadedClass().bindFaultToken(new TieredCallSiteRuntime.FaultToken(slot, expectedGenId, false));
                slot.compiledState = backup;
                slot.tier.set(TieredCallSiteRuntime.Tier.TIER_1_COMPILED);
                slot.plainCallSlot.activeEntry = runtime.enabled ? backup.plainEntry() : null;
                if (mcs != null) {
                    MethodHandle tier1Target = runtime.enabled
                            ? runtime.buildPlainCallSiteTarget(slot, expectedGenId, backup.loadedClass())
                            : runtime.boundPlainTrampoline(slot.id);
                    mcs.setTarget(tier1Target);
                    MutableCallSite.syncAll(new MutableCallSite[]{mcs});
                }
            } else {
                slot.compiledState = null;
                slot.plainCallSlot.activeEntry = null;
                slot.failedGeneration = -1L;
                slot.compilingGeneration = -1L;
                slot.tier.set(TieredCallSiteRuntime.Tier.TIER_0_FALLBACK);
                slot.invocations.set(0);
                if (mcs != null) {
                    mcs.setTarget(runtime.boundPlainTrampoline(slot.id));
                    MutableCallSite.syncAll(new MutableCallSite[]{mcs});
                }
                runtime.compiledCount.updateAndGet(c -> Math.max(0, c - 1));
            }
            tier2ClusterDemoteCount.incrementAndGet();
            runtime.installLock.notifyAll();
        }
    }

    /**
     * Checks whether {@code pack} already contains every direct function and tag target referenced by
     * {@code fnId}. When a root-centered closure pack was truncated before a depth-2+ member's direct
     * callees, non-root compilation loads a member-centered closure pack instead so schema resolution,
     * tag devirtualization, and effect analysis match standalone Tier-1 exactly.
     */
    private static boolean packHasCompleteDirectNeighborhood(IrPack pack, ResourceId fnId) {
        if (pack == null || fnId == null) {
            return false;
        }
        IrFunction fn = pack.function(fnId);
        if (fn == null) {
            return false;
        }
        boolean[] complete = new boolean[]{true};
        IrTraversal.forEachOp(fn.body(), op -> {
            if (!complete[0]) return;
            if (op instanceof IrOp.Call call) {
                switch (call.target()) {
                    case Callee.Direct d -> {
                        if (pack.function(d.target()) == null) complete[0] = false;
                    }
                    case Callee.ParamMacro pm -> {
                        if (pack.function(pm.target()) == null) complete[0] = false;
                    }
                    case Callee.DynamicMacro dm -> {
                        if (pack.function(dm.target()) == null) complete[0] = false;
                    }
                    case Callee.Tag t -> {
                        if (!pack.isTagKnown(t.tagId())) {
                            complete[0] = false;
                        } else {
                            for (ResourceId tid : pack.tagTargets(t.tagId())) {
                                if (pack.function(tid) == null) {
                                    complete[0] = false;
                                    break;
                                }
                            }
                        }
                    }
                    case Callee.TagMacro tm -> {
                        if (!pack.isTagKnown(tm.tagId())) {
                            complete[0] = false;
                        } else {
                            for (ResourceId tid : pack.tagTargets(tm.tagId())) {
                                if (pack.function(tid) == null) {
                                    complete[0] = false;
                                    break;
                                }
                            }
                        }
                    }
                    case Callee.DynamicTarget ignored -> {}
                }
            }
        });
        return complete[0];
    }
}
