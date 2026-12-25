package com.mcfjit.jit.codegen;

import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.ShadowSpillPolicy;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.lower.opt.NaturalLoops;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.objectweb.asm.Opcodes.*;

/**
 * Generic Layer-2 CFG Region Outliner (ADR-5 &amp; ADR-8).
 * <p>
 * Splits ANY oversized {@link LoweredFunction} (giant {@code ForEachEntity}, giant {@code If},
 * giant {@code SwitchCase}, giant {@code Loop} with live locals, or giant straight-line block)
 * AND any oversized standalone predicate {@link Expr} into connected bytecode regions strictly
 * below {@code splitBudgetBytes} (&ll; HotSpot C2 {@code HugeMethodLimit = 8 KB} &ll; JVM 64 KB):
 * <ol>
 *   <li>Chunks oversized individual {@link BasicBlock}s into chained blocks while preserving atomic groups</li>
 *   <li>Computes {@link NaturalLoops} via {@link CfgGraph} &amp; {@link DominatorTree} so fitting natural loops
 *       stay atomic inside a single region and oversized loops cut at minimum nesting depth</li>
 *   <li>Runs exact backward CFG liveness analysis over all mutable state variables (5D Ctx,
 *       promoted scoreboard registers + masks, IR locals, ctx-save slots, fork-loop iterators,
 *       loop iteration flags, and lastResult/lastSuccess)</li>
 *   <li>Compacts each region's {@code LocalLayout} to ONLY variables read or written in that region,
 *       eliminating {@code O(R * V_total)} zero-init prologue explosion</li>
 *   <li>Uses a zero-boxing {@code long[] primSpill} + {@code Object[] refSpill} carrier pair (allocating
 *       each array only when non-empty) and probes bisection sizes with {@code ClassWriter(0)} before
 *       running {@code COMPUTE_FRAMES} once on the accepted final classfile</li>
 * </ol>
 */
final class CfgMethodOutliner {

    static final int MAX_SWITCH_KEYS = 256;

    private static final int PRED_TRUE_EXIT = -1;
    private static final int PRED_FALSE_EXIT = -2;

    record MethodNaming(String regionPrefix, String dispPrefix, String flushName) {
        static final MethodNaming DEFAULT = new MethodNaming("region$", "disp$", "flush$promoted");

        static MethodNaming forClusterMember(String memberEntryName) {
            return new MethodNaming(memberEntryName + "$r", memberEntryName + "$disp$", memberEntryName + "$flush");
        }
    }

    /** Pre-planned CFG region split for an oversized cluster member emitted into a shared HiddenClass. */
    record OutlinedMemberPlan(
            LoweredFunction lf,
            Map<Integer, int[]> nonPropMap,
            int[][] succs,
            StateUniverse universe,
            LivenessResult liveness,
            List<List<Integer>> regions,
            MethodNaming naming,
            boolean degenerateSingle
    ) {}

    private CfgMethodOutliner() {}

    // =========================================================================
    // 1. Generic Layer-2 LoweredFunction CFG Region Outlining
    // =========================================================================

    static McfBytecodeCompiler.CompiledArtifact compileOutlinedFunction(
            McfBytecodeCompiler compiler,
            LoweredFunction originalLf,
            CallSiteResolver resolver,
            String className,
            String entryName,
            boolean isMacro,
            int splitBudgetBytes,
            Map<Integer, int[]> nonPropLoopByBlock
    ) {
        return compileOutlinedFunction(
                compiler, originalLf, resolver, className, entryName, isMacro,
                splitBudgetBytes, nonPropLoopByBlock, null);
    }

    static McfBytecodeCompiler.CompiledArtifact compileOutlinedFunction(
            McfBytecodeCompiler compiler,
            LoweredFunction originalLf,
            CallSiteResolver resolver,
            String className,
            String entryName,
            boolean isMacro,
            int splitBudgetBytes,
            Map<Integer, int[]> nonPropLoopByBlock,
            FusedMacroPrologueSpec prologueSpec
    ) {
        RuntimeAbiSpec abi = compiler.abi();
        String entryDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();

        // Step 1: Split oversized SwitchInst (>256 keys, scaled to splitBudgetBytes) into a binary
        // CFG decision tree, then normalize/chunk oversized individual BasicBlocks into chained blocks
        int initialMaxSwitchKeys = Math.min(MAX_SWITCH_KEYS, Math.max(16, (splitBudgetBytes - 200) / 12));
        ChunkedCfg switched = splitOversizedSwitches(originalLf, nonPropLoopByBlock, initialMaxSwitchKeys);
        int initialMaxBlockEst = Math.max(220, splitBudgetBytes / 3);
        ChunkedCfg chunked = chunkOversizedBlocks(switched.lf, switched.nonPropByBlock, initialMaxBlockEst);

        for (int attempt = 0; attempt < 32; attempt++) {
            LoweredFunction lf = chunked.lf;
            Map<Integer, int[]> nonPropMap = chunked.nonPropByBlock;
            int blockCount = lf.blocks().size();
            int exitId = lf.exitBlockId();

            // Step 2: Build CFG edges, RPO ordering of reachable non-exit blocks, and NaturalLoops
            int[][] succs = buildSuccessors(lf, nonPropMap);
            List<Integer> rpoNonExit = computeRpoNonExit(blockCount, exitId, succs);

            if (rpoNonExit.isEmpty()) {
                // Degenerate empty function -> emit directly
                return emitSingleFallback(compiler, lf, resolver, className, entryName, entryDesc,
                        isMacro, nonPropMap, prologueSpec);
            }

            CfgGraph cfg = CfgGraph.build(lf);
            DominatorTree dom = DominatorTree.compute(cfg);
            NaturalLoops naturalLoops = NaturalLoops.compute(cfg, dom);

            // Step 3: Exact backward CFG liveness analysis (no dead exception-handler penalties)
            StateUniverse universe = new StateUniverse(lf);
            LivenessResult liveness = analyzeLiveness(lf, universe, succs, nonPropMap);

            // Step 4: Loop-aware initial region partitioning
            List<List<Integer>> regions = partitionRpoBlocksLoopAware(rpoNonExit, lf, naturalLoops, splitBudgetBytes);

            // Inner refinement loop: probe sizes cheaply with ClassWriter(0), bisect oversized regions
            // with loop-aware cut points, and run SafeClassWriter(COMPUTE_FRAMES) ONCE on the accepted final class!
            List<Integer> blocksToSplit = new ArrayList<>();
            boolean useIndexedConstPool = false;

            for (int refine = 0; refine < 64; refine++) {
                try {
                    EmitResult probe = tryEmitOutlinedClass(
                            compiler, lf, nonPropMap, resolver, className, entryName, entryDesc,
                            isMacro, succs, universe, liveness, regions, splitBudgetBytes,
                            /* computeFrames */ false, useIndexedConstPool, prologueSpec);

                    if (!useIndexedConstPool
                            && probe.pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                        useIndexedConstPool = true;
                        continue;
                    }

                    boolean bisectedAny = false;
                    blocksToSplit.clear();
                    for (int r = regions.size() - 1; r >= 0; r--) {
                        int sz = probe.sizes.getOrDefault("region$" + r, 0);
                        if (sz <= splitBudgetBytes) continue;
                        List<Integer> bigReg = regions.get(r);
                        if (bigReg.size() > 1) {
                            int splitIdx = chooseLoopAwareSplitIndex(bigReg, naturalLoops);
                            regions.set(r, new ArrayList<>(bigReg.subList(0, splitIdx)));
                            regions.add(r + 1, new ArrayList<>(bigReg.subList(splitIdx, bigReg.size())));
                            bisectedAny = true;
                        } else {
                            int soleBlock = bigReg.get(0);
                            if (canSplitBlock(lf.blocks().get(soleBlock))) {
                                blocksToSplit.add(soleBlock);
                            }
                            // Indivisible 1-instruction block cannot split further: ignore and keep splitting other regions!
                        }
                    }

                    if (bisectedAny) {
                        continue;
                    }
                    if (!blocksToSplit.isEmpty()) {
                        break;
                    }

                    EmitResult finalRes = tryEmitOutlinedClass(
                            compiler, lf, nonPropMap, resolver, className, entryName, entryDesc,
                            isMacro, succs, universe, liveness, regions, splitBudgetBytes,
                            /* computeFrames */ true, useIndexedConstPool, prologueSpec);
                    return new McfBytecodeCompiler.CompiledArtifact(
                            originalLf.id(), className, entryName, isMacro,
                            finalRes.bytes, finalRes.pool, originalLf, finalRes.sizes.size(), finalRes.sizes);
                } catch (MethodTooLargeException tooLarge) {
                    boolean bisectedAny = false;
                    blocksToSplit.clear();
                    int targetRegion = parseRegionIndex(tooLarge.getMethodName(), regions.size());
                    if (targetRegion >= 0) {
                        List<Integer> reg = regions.get(targetRegion);
                        if (reg.size() > 1) {
                            int splitIdx = chooseLoopAwareSplitIndex(reg, naturalLoops);
                            regions.set(targetRegion, new ArrayList<>(reg.subList(0, splitIdx)));
                            regions.add(targetRegion + 1, new ArrayList<>(reg.subList(splitIdx, reg.size())));
                            bisectedAny = true;
                        } else if (canSplitBlock(lf.blocks().get(reg.get(0)))) {
                            blocksToSplit.add(reg.get(0));
                        }
                    }
                    if (!bisectedAny && blocksToSplit.isEmpty()) {
                        for (int r = regions.size() - 1; r >= 0; r--) {
                            List<Integer> reg = regions.get(r);
                            if (reg.size() > 1) {
                                int splitIdx = chooseLoopAwareSplitIndex(reg, naturalLoops);
                                regions.set(r, new ArrayList<>(reg.subList(0, splitIdx)));
                                regions.add(r + 1, new ArrayList<>(reg.subList(splitIdx, reg.size())));
                                bisectedAny = true;
                            } else if (canSplitBlock(lf.blocks().get(reg.get(0)))) {
                                blocksToSplit.add(reg.get(0));
                            }
                        }
                    }
                    if (bisectedAny) continue;
                    if (!blocksToSplit.isEmpty()) break;
                    throw tooLarge;
                }
            }

            if (!blocksToSplit.isEmpty()) {
                chunked = splitBlocksInHalf(chunked, blocksToSplit);
            } else {
                break;
            }
        }
        throw new IllegalStateException("CfgMethodOutliner failed to outline " + originalLf.id()
                + " within split budget " + splitBudgetBytes);
    }

    /**
     * Plans a CFG region split for an oversized cluster member {@code entryName} (e.g. {@code fn$2})
     * using lightweight {@code ClassWriter(0)} size probes with collision-free helper names
     * ({@code fn$2$r0}, {@code fn$2$disp$0}, {@code fn$2$flush}).
     */
    static OutlinedMemberPlan planOutlinedMember(
            McfBytecodeCompiler compiler,
            LoweredFunction originalLf,
            CallSiteResolver resolver,
            String className,
            String entryName,
            int splitBudgetBytes,
            Map<Integer, int[]> nonPropLoopByBlock,
            Map<ResourceId, String> intraClusterTargets
    ) {
        RuntimeAbiSpec abi = compiler.abi();
        String entryDesc = abi.plainMethodDesc();
        MethodNaming naming = MethodNaming.forClusterMember(entryName);

        int initialMaxSwitchKeys = Math.min(MAX_SWITCH_KEYS, Math.max(16, (splitBudgetBytes - 200) / 12));
        ChunkedCfg switched = splitOversizedSwitches(originalLf, nonPropLoopByBlock, initialMaxSwitchKeys);
        int initialMaxBlockEst = Math.max(220, splitBudgetBytes / 3);
        ChunkedCfg chunked = chunkOversizedBlocks(switched.lf, switched.nonPropByBlock, initialMaxBlockEst);

        for (int attempt = 0; attempt < 32; attempt++) {
            LoweredFunction lf = chunked.lf;
            Map<Integer, int[]> nonPropMap = chunked.nonPropByBlock;
            int blockCount = lf.blocks().size();
            int exitId = lf.exitBlockId();

            int[][] succs = buildSuccessors(lf, nonPropMap);
            List<Integer> rpoNonExit = computeRpoNonExit(blockCount, exitId, succs);
            if (rpoNonExit.isEmpty()) {
                return new OutlinedMemberPlan(lf, nonPropMap, succs, null, null, List.of(), naming, true);
            }

            CfgGraph cfg = CfgGraph.build(lf);
            DominatorTree dom = DominatorTree.compute(cfg);
            NaturalLoops naturalLoops = NaturalLoops.compute(cfg, dom);

            StateUniverse universe = new StateUniverse(lf);
            LivenessResult liveness = analyzeLiveness(lf, universe, succs, nonPropMap);
            List<List<Integer>> regions = partitionRpoBlocksLoopAware(rpoNonExit, lf, naturalLoops, splitBudgetBytes);
            List<Integer> blocksToSplit = new ArrayList<>();

            for (int refine = 0; refine < 64; refine++) {
                try {
                    EmitResult probe = tryEmitOutlinedClass(
                            compiler, lf, nonPropMap, resolver, className, entryName, entryDesc,
                            false, succs, universe, liveness, regions, splitBudgetBytes,
                            /* computeFrames */ false, false, null, naming, intraClusterTargets, true);

                    boolean bisectedAny = false;
                    blocksToSplit.clear();
                    for (int r = regions.size() - 1; r >= 0; r--) {
                        int sz = probe.sizes.getOrDefault(naming.regionPrefix() + r, 0);
                        if (sz <= splitBudgetBytes) continue;
                        List<Integer> bigReg = regions.get(r);
                        if (bigReg.size() > 1) {
                            int splitIdx = chooseLoopAwareSplitIndex(bigReg, naturalLoops);
                            regions.set(r, new ArrayList<>(bigReg.subList(0, splitIdx)));
                            regions.add(r + 1, new ArrayList<>(bigReg.subList(splitIdx, bigReg.size())));
                            bisectedAny = true;
                        } else {
                            int soleBlock = bigReg.get(0);
                            if (canSplitBlock(lf.blocks().get(soleBlock))) {
                                blocksToSplit.add(soleBlock);
                            }
                        }
                    }

                    if (bisectedAny) continue;
                    if (!blocksToSplit.isEmpty()) break;

                    return new OutlinedMemberPlan(lf, nonPropMap, succs, universe, liveness, regions, naming, false);
                } catch (MethodTooLargeException tooLarge) {
                    boolean bisectedAny = false;
                    blocksToSplit.clear();
                    int targetRegion = parseRegionIndex(tooLarge.getMethodName(), naming.regionPrefix(), regions.size());
                    if (targetRegion >= 0) {
                        List<Integer> reg = regions.get(targetRegion);
                        if (reg.size() > 1) {
                            int splitIdx = chooseLoopAwareSplitIndex(reg, naturalLoops);
                            regions.set(targetRegion, new ArrayList<>(reg.subList(0, splitIdx)));
                            regions.add(targetRegion + 1, new ArrayList<>(reg.subList(splitIdx, reg.size())));
                            bisectedAny = true;
                        } else if (canSplitBlock(lf.blocks().get(reg.get(0)))) {
                            blocksToSplit.add(reg.get(0));
                        }
                    }
                    if (!bisectedAny && blocksToSplit.isEmpty()) {
                        for (int r = regions.size() - 1; r >= 0; r--) {
                            List<Integer> reg = regions.get(r);
                            if (reg.size() > 1) {
                                int splitIdx = chooseLoopAwareSplitIndex(reg, naturalLoops);
                                regions.set(r, new ArrayList<>(reg.subList(0, splitIdx)));
                                regions.add(r + 1, new ArrayList<>(reg.subList(splitIdx, reg.size())));
                                bisectedAny = true;
                            } else if (canSplitBlock(lf.blocks().get(reg.get(0)))) {
                                blocksToSplit.add(reg.get(0));
                            }
                        }
                    }
                    if (bisectedAny) continue;
                    if (!blocksToSplit.isEmpty()) break;
                    throw tooLarge;
                }
            }

            if (!blocksToSplit.isEmpty()) {
                chunked = splitBlocksInHalf(chunked, blocksToSplit);
            } else {
                break;
            }
        }
        throw new IllegalStateException("CfgMethodOutliner failed to outline cluster member " + originalLf.id()
                + " within split budget " + splitBudgetBytes);
    }

    /** Emits a pre-planned outlined cluster member directly into a shared cluster {@link ClassWriter}. */
    static void emitPlannedMemberIntoClass(
            ClassWriter cw,
            McfBytecodeCompiler compiler,
            OutlinedMemberPlan plan,
            CallSiteResolver resolver,
            ConstPool.Builder pool,
            ClassEmitState classState,
            String entryName,
            int splitBudgetBytes,
            Map<ResourceId, String> intraClusterTargets
    ) {
        String entryDesc = compiler.abi().plainMethodDesc();
        if (plan.degenerateSingle()) {
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, entryName, entryDesc, false,
                    plan.lf(), pool, resolver, -1, -1, false, plan.nonPropMap(), classState,
                    0, null, false, null, false, intraClusterTargets);
            return;
        }
        emitOutlinedMethodsIntoClass(
                cw, compiler, plan.lf(), plan.nonPropMap(), resolver, pool, classState,
                classState.className, entryName, entryDesc, false,
                plan.succs(), plan.universe(), plan.liveness(), plan.regions(),
                splitBudgetBytes, false, true, plan.naming(), intraClusterTargets);
    }

    private static int parseRegionIndex(String methodName, int regionCount) {
        return parseRegionIndex(methodName, MethodNaming.DEFAULT.regionPrefix(), regionCount);
    }

    private static int parseRegionIndex(String methodName, String regionPrefix, int regionCount) {
        if (methodName == null || !methodName.startsWith(regionPrefix)) return -1;
        try {
            int idx = Integer.parseInt(methodName.substring(regionPrefix.length()));
            return (idx >= 0 && idx < regionCount) ? idx : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private record EmitResult(byte[] bytes, ConstPool pool, Map<String, Integer> sizes) {}

    private static McfBytecodeCompiler.CompiledArtifact emitSingleFallback(
            McfBytecodeCompiler compiler,
            LoweredFunction lf,
            CallSiteResolver resolver,
            String className,
            String entryName,
            String entryDesc,
            boolean isMacro,
            Map<Integer, int[]> nonPropMap,
            FusedMacroPrologueSpec prologueSpec
    ) {
        ConstPool.Builder pool = ConstPool.builder();
        ClassEmitState classState = new ClassEmitState(className, false);
        ClassWriter cw = prologueSpec != null
                ? new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, prologueSpec.frameClassLoader())
                : new SafeClassWriter();
        String[] ifaces = prologueSpec != null
                ? new String[]{prologueSpec.interfaceInternalName()}
                : McfBytecodeCompiler.entryInterfaces(isMacro);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", ifaces);
        cw.visitSource(lf.sourceFile(), null);
        if (prologueSpec != null) {
            prologueSpec.emitFieldsAndCtor(cw, className);
            compiler.emitFusedBoxedTryExecuteMethod(cw, className, entryName, entryDesc, prologueSpec, pool, classState);
        }
        int entryAccess = prologueSpec != null ? (ACC_PRIVATE | ACC_STATIC) : (ACC_PUBLIC | ACC_STATIC);
        boolean writeBackLastResult = prologueSpec != null && prologueSpec.writeBackLastResultToState();
        compiler.emitLoweredMethod(cw, entryAccess, entryName, entryDesc, isMacro,
                lf, pool, resolver, -1, -1, false, nonPropMap, classState, 0, null,
                false, null, writeBackLastResult);
        if (prologueSpec == null) {
            McfBytecodeCompiler.emitEntryBridges(cw, className, entryName, entryDesc, isMacro, compiler.abi());
        }
        compiler.emitPendingClassHelpers(cw, classState);
        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new McfBytecodeCompiler.CompiledArtifact(
                lf.id(), className, entryName, isMacro, bytes, pool.build(), lf, sizes.size(), sizes);
    }

    private static EmitResult tryEmitOutlinedClass(
            McfBytecodeCompiler compiler,
            LoweredFunction lf,
            Map<Integer, int[]> nonPropMap,
            CallSiteResolver resolver,
            String className,
            String entryName,
            String entryDesc,
            boolean isMacro,
            int[][] succs,
            StateUniverse u,
            LivenessResult liveness,
            List<List<Integer>> regions,
            int splitBudgetBytes,
            boolean computeFrames,
            boolean useIndexedConstPool,
            FusedMacroPrologueSpec prologueSpec
    ) {
        return tryEmitOutlinedClass(
                compiler, lf, nonPropMap, resolver, className, entryName, entryDesc,
                isMacro, succs, u, liveness, regions, splitBudgetBytes,
                computeFrames, useIndexedConstPool, prologueSpec,
                MethodNaming.DEFAULT, null, prologueSpec != null);
    }

    private static EmitResult tryEmitOutlinedClass(
            McfBytecodeCompiler compiler,
            LoweredFunction lf,
            Map<Integer, int[]> nonPropMap,
            CallSiteResolver resolver,
            String className,
            String entryName,
            String entryDesc,
            boolean isMacro,
            int[][] succs,
            StateUniverse u,
            LivenessResult liveness,
            List<List<Integer>> regions,
            int splitBudgetBytes,
            boolean computeFrames,
            boolean useIndexedConstPool,
            FusedMacroPrologueSpec prologueSpec,
            MethodNaming naming,
            Map<ResourceId, String> intraClusterTargets,
            boolean privateEntry
    ) {
        boolean writeBackLastResult = prologueSpec != null && prologueSpec.writeBackLastResultToState();
        ConstPool.Builder pool = ConstPool.builder();
        ClassEmitState classState = new ClassEmitState(className, useIndexedConstPool);

        ClassLoader frameLoader = prologueSpec != null ? prologueSpec.frameClassLoader() : null;
        ClassWriter cw = computeFrames
                ? new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, frameLoader)
                : new SafeClassWriter(0, frameLoader);
        String[] ifaces = prologueSpec != null
                ? new String[]{prologueSpec.interfaceInternalName()}
                : McfBytecodeCompiler.entryInterfaces(isMacro);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", ifaces);
        cw.visitSource(lf.sourceFile(), null);
        if (prologueSpec != null) {
            prologueSpec.emitFieldsAndCtor(cw, className);
            compiler.emitFusedBoxedTryExecuteMethod(cw, className, entryName, entryDesc, prologueSpec, pool, classState);
        }

        emitOutlinedMethodsIntoClass(
                cw, compiler, lf, nonPropMap, resolver, pool, classState,
                className, entryName, entryDesc, isMacro,
                succs, u, liveness, regions, splitBudgetBytes,
                writeBackLastResult, privateEntry, naming, intraClusterTargets);

        if (prologueSpec == null && !privateEntry) {
            McfBytecodeCompiler.emitEntryBridges(cw, className, entryName, entryDesc, isMacro, compiler.abi());
        }
        compiler.emitPendingClassHelpers(cw, classState);
        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new EmitResult(bytes, pool.build(), sizes);
    }

    private static void emitOutlinedMethodsIntoClass(
            ClassWriter cw,
            McfBytecodeCompiler compiler,
            LoweredFunction lf,
            Map<Integer, int[]> nonPropMap,
            CallSiteResolver resolver,
            ConstPool.Builder pool,
            ClassEmitState classState,
            String className,
            String entryName,
            String entryDesc,
            boolean isMacro,
            int[][] succs,
            StateUniverse u,
            LivenessResult liveness,
            List<List<Integer>> regions,
            int splitBudgetBytes,
            boolean writeBackLastResult,
            boolean privateEntry,
            MethodNaming naming,
            Map<ResourceId, String> intraClusterTargets
    ) {
        int blockCount = lf.blocks().size();

        int[] blockToRegion = new int[blockCount];
        Arrays.fill(blockToRegion, -1);
        for (int r = 0; r < regions.size(); r++) {
            for (int b : regions.get(r)) {
                blockToRegion[b] = r;
            }
        }

        // Compute per-region reads, mayDefs, exact used-var set, external entry blocks, and spill set
        List<List<Integer>> regionEntries = new ArrayList<>(regions.size());
        List<BitSet> regionMayDefs = new ArrayList<>(regions.size());
        List<BitSet> regionUsedVarsList = new ArrayList<>(regions.size());
        List<BitSet> regionLiveIns = new ArrayList<>(regions.size());
        BitSet allMayDef = new BitSet(u.numVars);
        for (int r = 0; r < regions.size(); r++) {
            BitSet md = new BitSet(u.numVars);
            BitSet used = new BitSet(u.numVars);
            for (int b : regions.get(r)) {
                md.or(liveness.mayDef[b]);
                used.or(liveness.allReads[b]);
                used.or(liveness.mayDef[b]);
            }
            regionMayDefs.add(md);
            regionUsedVarsList.add(used);
            allMayDef.or(md);
            regionEntries.add(new ArrayList<>());
            regionLiveIns.add(new BitSet(u.numVars));
        }

        // Collect all external entry blocks for each region and cross-region live mutated variables
        List<Set<Integer>> entrySets = new ArrayList<>(regions.size());
        for (int r = 0; r < regions.size(); r++) entrySets.add(new LinkedHashSet<>());
        if (blockToRegion[0] >= 0) {
            entrySets.get(blockToRegion[0]).add(0);
        }
        BitSet spillSet = new BitSet(u.numVars);
        for (int r = 0; r < regions.size(); r++) {
            for (int b : regions.get(r)) {
                for (int s : succs[b]) {
                    int targetReg = (s >= 0 && s < blockCount) ? blockToRegion[s] : -1;
                    if (targetReg != r) {
                        if (targetReg >= 0) {
                            entrySets.get(targetReg).add(s);
                        }
                        // Any variable live-in at s that is mutated somewhere must be spilled
                        BitSet crossing = (BitSet) liveness.liveIn[s].clone();
                        crossing.and(allMayDef);
                        spillSet.or(crossing);
                    }
                }
            }
        }
        // Guarantee dirtyMask + presentMask + every mutated promoted slot lives in primSpill so exitBlock flushes cleanly
        boolean hasPromoted = !lf.promotedSlots().isEmpty();
        if (hasPromoted && allMayDef.get(u.dirtyMaskVar)) {
            spillSet.set(u.dirtyMaskVar);
            spillSet.set(u.presentMaskVar);
            for (int p = 0; p < lf.promotedSlots().size(); p++) {
                if (allMayDef.get(u.promotedVar(p))) {
                    spillSet.set(u.promotedVar(p));
                }
            }
        }
        if (writeBackLastResult) {
            if (allMayDef.get(u.lastSuccess)) spillSet.set(u.lastSuccess);
            if (allMayDef.get(u.lastResult)) spillSet.set(u.lastResult);
        }

        for (int r = 0; r < regions.size(); r++) {
            List<Integer> entries = new ArrayList<>(entrySets.get(r));
            Collections.sort(entries);
            regionEntries.set(r, entries);
            BitSet li = new BitSet(u.numVars);
            for (int e : entries) {
                li.or(liveness.liveIn[e]);
            }
            if (writeBackLastResult) {
                if (spillSet.get(u.lastSuccess) && regionUsedVarsList.get(r).get(u.lastSuccess)) {
                    li.set(u.lastSuccess);
                }
                if (spillSet.get(u.lastResult) && regionUsedVarsList.get(r).get(u.lastResult)) {
                    li.set(u.lastResult);
                }
            }
            // Only unpack live-in spilled variables actually read or written in region$r;
            // pass-through live variables remain untouched in primSpill/refSpill without local slots!
            li.and(spillSet);
            li.and(regionUsedVarsList.get(r));
            regionLiveIns.set(r, li);
        }

        // Partition spilled variables into zero-boxing long[] primSpill and Object[] refSpill
        int[] varToPrimSpillIdx = new int[u.numVars];
        int[] varToRefSpillIdx = new int[u.numVars];
        Arrays.fill(varToPrimSpillIdx, -1);
        Arrays.fill(varToRefSpillIdx, -1);
        List<Integer> primSpillVars = new ArrayList<>();
        List<Integer> refSpillVars = new ArrayList<>();
        for (int v = spillSet.nextSetBit(0); v >= 0; v = spillSet.nextSetBit(v + 1)) {
            if (u.vars.get(v).jvmKind == JvmKind.OBJECT) {
                varToRefSpillIdx[v] = refSpillVars.size();
                refSpillVars.add(v);
            } else {
                varToPrimSpillIdx[v] = primSpillVars.size();
                primSpillVars.add(v);
            }
        }
        int primSpillCount = primSpillVars.size();
        int refSpillCount = refSpillVars.size();

        // Region helper descriptor: (standard params..., [long[] primSpill,] [Object[] refSpill,] int entryBlock) -> int
        String paramPrefix = entryDesc.substring(0, entryDesc.length() - 2); // strip ")V"
        StringBuilder descSb = new StringBuilder(paramPrefix);
        if (primSpillCount > 0) descSb.append("[J");
        if (refSpillCount > 0) descSb.append("[Ljava/lang/Object;");
        descSb.append("I)I");
        String regionDesc = descSb.toString();

        int paramNamesConstId = pool.add(lf.params().stream().map(MacroParamSchema::name).toList());

        // Emit each region helper method with compacted region-local LocalLayout
        for (int r = 0; r < regions.size(); r++) {
            emitRegionMethod(
                    cw, compiler, lf, nonPropMap, resolver, pool, paramNamesConstId, classState,
                    naming.regionPrefix() + r, regionDesc, isMacro,
                    regions.get(r), regionEntries.get(r), regionLiveIns.get(r),
                    regionMayDefs.get(r), regionUsedVarsList.get(r),
                    succs, blockToRegion, r, u, liveness,
                    varToPrimSpillIdx, varToRefSpillIdx, primSpillCount, refSpillCount,
                    writeBackLastResult, intraClusterTargets);
        }

        // Emit entry dispatcher (with hierarchical sub-dispatchers & zero-boxing promoted-slot flush helper)
        emitOutlinedDispatcher(
                cw, compiler, lf, pool, classState, className, entryName, entryDesc, regionDesc, isMacro,
                regions, regionEntries, u, varToPrimSpillIdx, varToRefSpillIdx,
                primSpillVars, refSpillVars, splitBudgetBytes, writeBackLastResult, privateEntry, naming);
    }

    private static McfBytecodeCompiler.LocalLayout buildRegionLocalLayout(
            boolean isMacro, LoweredFunction lf, int layoutExtraSlots, StateUniverse u, BitSet regionUsedVars
    ) {
        boolean needLastSuccess = regionUsedVars.get(u.lastSuccess);
        boolean needLastResult = regionUsedVars.get(u.lastResult);
        boolean needDirtyMask = regionUsedVars.get(u.dirtyMaskVar);
        boolean needPresentMask = regionUsedVars.get(u.presentMaskVar);
        boolean[] needPromoted = new boolean[lf.promotedSlots().size()];
        for (int p = 0; p < needPromoted.length; p++) {
            needPromoted[p] = regionUsedVars.get(u.promotedVar(p));
        }
        Set<Integer> needIrLocals = new HashSet<>();
        for (var e : u.irLocalToVar.entrySet()) {
            if (regionUsedVars.get(e.getValue())) {
                needIrLocals.add(e.getKey());
            }
        }
        boolean[] needCtxSave = new boolean[lf.ctxSaveSlotCount()];
        for (int s = 0; s < needCtxSave.length; s++) {
            for (int f = 0; f < 8; f++) {
                if (regionUsedVars.get(u.ctxSaveVar(s, f))) {
                    needCtxSave[s] = true;
                    break;
                }
            }
        }
        boolean[] needFork = new boolean[lf.forkLoopCount()];
        for (int f = 0; f < needFork.length; f++) {
            if (regionUsedVars.get(u.forkListVar(f))
                    || regionUsedVars.get(u.forkIdxVar(f))
                    || regionUsedVars.get(u.forkSizeVar(f))) {
                needFork[f] = true;
            }
        }
        boolean[] needLoopFlag = new boolean[lf.loopCount()];
        for (int l = 0; l < needLoopFlag.length; l++) {
            needLoopFlag[l] = regionUsedVars.get(u.loopFlagVar(l));
        }
        return McfBytecodeCompiler.LocalLayout.compactedForRegion(
                isMacro, lf, layoutExtraSlots,
                needLastSuccess, needLastResult, needDirtyMask, needPresentMask,
                needPromoted, needIrLocals, needCtxSave, needFork, needLoopFlag);
    }

    private static void emitRegionMethod(
            ClassWriter cw,
            McfBytecodeCompiler compiler,
            LoweredFunction lf,
            Map<Integer, int[]> nonPropMap,
            CallSiteResolver resolver,
            ConstPool.Builder pool,
            int paramNamesConstId,
            ClassEmitState classState,
            String methodName,
            String regionDesc,
            boolean isMacro,
            List<Integer> regionBlocks,
            List<Integer> entryBlocks,
            BitSet liveInSpilled,
            BitSet regionMayDef,
            BitSet regionUsedVars,
            int[][] succs,
            int[] blockToRegion,
            int regionIdx,
            StateUniverse u,
            LivenessResult liveness,
            int[] varToPrimSpillIdx,
            int[] varToRefSpillIdx,
            int primSpillCount,
            int refSpillCount,
            boolean writeBackLastResult,
            Map<ResourceId, String> intraClusterTargets
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, methodName, regionDesc, null, null);
        mv.visitCode();

        int extraSlot = isMacro ? (McfBytecodeCompiler.L_MACRO + 1) : (McfBytecodeCompiler.L_FLAGS + 1);
        int primSpillLocal = primSpillCount > 0 ? extraSlot++ : -1;
        int refSpillLocal = refSpillCount > 0 ? extraSlot++ : -1;
        int entryBlockLocal = extraSlot++;
        int layoutExtraSlots = (primSpillCount > 0 ? 1 : 0) + (refSpillCount > 0 ? 1 : 0) + 1;

        McfBytecodeCompiler.LocalLayout layout = buildRegionLocalLayout(isMacro, lf, layoutExtraSlots, u, regionUsedVars);

        // Zero-initialize ONLY the compacted region-local slots for deterministic COMPUTE_FRAMES stackmaps
        compiler.emitLocalZeroInits(mv, lf, layout, -1);

        // Unpack live-in spilled variables actually used in this region into native unboxed JVM local registers
        if (primSpillCount > 0 || refSpillCount > 0) {
            for (int v = liveInSpilled.nextSetBit(0); v >= 0; v = liveInSpilled.nextSetBit(v + 1)) {
                emitUnpackVar(mv, compiler.abi(), u, layout, primSpillLocal, refSpillLocal,
                        v, varToPrimSpillIdx[v], varToRefSpillIdx[v]);
            }
        }

        // Collect all external target block IDs referenced by instructions in this region
        Set<Integer> externalTargets = new LinkedHashSet<>();
        for (int b : regionBlocks) {
            for (int s : succs[b]) {
                if (s >= 0 && s < blockToRegion.length && blockToRegion[s] != regionIdx) {
                    externalTargets.add(s);
                }
            }
        }

        Label[] blockLabels = new Label[lf.blocks().size()];
        for (int b : regionBlocks) blockLabels[b] = new Label();
        for (int ext : externalTargets) blockLabels[ext] = new Label();

        // Entry dispatch to the right block in this region (ZERO try/catch wrappers for C2 register-alloc cleanliness)
        if (entryBlocks.size() == 1) {
            int onlyEntry = entryBlocks.get(0);
            if (onlyEntry != regionBlocks.get(0)) {
                mv.visitJumpInsn(GOTO, blockLabels[onlyEntry]);
            }
        } else if (entryBlocks.size() > 1) {
            int[] keys = new int[entryBlocks.size()];
            Label[] lbls = new Label[entryBlocks.size()];
            for (int i = 0; i < entryBlocks.size(); i++) {
                keys[i] = entryBlocks.get(i);
                lbls[i] = blockLabels[keys[i]];
            }
            mv.visitVarInsn(ILOAD, entryBlockLocal);
            mv.visitLookupSwitchInsn(lbls[0], keys, lbls);
        }

        McfBytecodeCompiler.MethodEmitCtx emitCtx = new McfBytecodeCompiler.MethodEmitCtx(
                mv, compiler.abi(), lf, layout, pool, resolver, blockLabels, isMacro,
                paramNamesConstId, -1, false, nonPropMap, classState, intraClusterTargets);

        int[] lastEmittedLine = new int[]{-1};
        for (int bi = 0; bi < regionBlocks.size(); bi++) {
            int blockId = regionBlocks.get(bi);
            int nextBlockId = (bi + 1 < regionBlocks.size()) ? regionBlocks.get(bi + 1) : -1;
            mv.visitLabel(blockLabels[blockId]);
            compiler.emitBlockInstructions(emitCtx, lf.blocks().get(blockId), nextBlockId, lastEmittedLine);
        }

        // Emit per-external-target exit stubs: pack modified live-out vars into primSpill/refSpill, then IRETURN targetBlockId!
        for (int ext : externalTargets) {
            mv.visitLabel(blockLabels[ext]);
            if (primSpillCount > 0 || refSpillCount > 0) {
                BitSet toPack = (BitSet) liveness.liveIn[ext].clone();
                if (ext == lf.exitBlockId() && !lf.promotedSlots().isEmpty()) {
                    toPack.set(u.dirtyMaskVar);
                    toPack.set(u.presentMaskVar);
                    for (int p = 0; p < lf.promotedSlots().size(); p++) {
                        toPack.set(u.promotedVar(p));
                    }
                }
                if (writeBackLastResult) {
                    toPack.set(u.lastSuccess);
                    toPack.set(u.lastResult);
                }
                toPack.and(regionMayDef);
                for (int v = toPack.nextSetBit(0); v >= 0; v = toPack.nextSetBit(v + 1)) {
                    int pIdx = varToPrimSpillIdx[v];
                    int rIdx = varToRefSpillIdx[v];
                    if (pIdx >= 0 || rIdx >= 0) {
                        emitPackVar(mv, u, layout, primSpillLocal, refSpillLocal, v, pIdx, rIdx);
                    }
                }
            }
            ExprBytecodeEmitter.pushInt(mv, ext);
            mv.visitInsn(IRETURN);
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitOutlinedDispatcher(
            ClassWriter cw,
            McfBytecodeCompiler compiler,
            LoweredFunction lf,
            ConstPool.Builder pool,
            ClassEmitState classState,
            String className,
            String entryName,
            String entryDesc,
            String regionDesc,
            boolean isMacro,
            List<List<Integer>> regions,
            List<List<Integer>> regionEntries,
            StateUniverse u,
            int[] varToPrimSpillIdx,
            int[] varToRefSpillIdx,
            List<Integer> primSpillVars,
            List<Integer> refSpillVars,
            int splitBudgetBytes,
            boolean writeBackLastResult,
            boolean privateEntry,
            MethodNaming naming
    ) {
        RuntimeAbiSpec abi = compiler.abi();
        int exitId = lf.exitBlockId();
        int primSpillCount = primSpillVars.size();
        int refSpillCount = refSpillVars.size();

        // Flatten sorted (entryBlockId -> regionIdx) dispatch table
        List<int[]> dispatchPairs = new ArrayList<>();
        for (int r = 0; r < regions.size(); r++) {
            for (int entryBlock : regionEntries.get(r)) {
                dispatchPairs.add(new int[]{entryBlock, r});
            }
        }
        dispatchPairs.sort((a, b) -> Integer.compare(a[0], b[0]));

        boolean needsExitFlush = !lf.promotedSlots().isEmpty() && primSpillCount > 0
                && varToPrimSpillIdx[u.dirtyMaskVar] >= 0;
        String flushHelperDesc = "(" + abi.levelDesc() + "[J)V";
        if (needsExitFlush) {
            emitPromotedFlushHelper(cw, abi, lf, pool, classState, u, naming.flushName(), flushHelperDesc, varToPrimSpillIdx);
        }

        // Dynamically scale max inline switch cases to splitBudgetBytes so even the dispatcher stays <= splitBudgetBytes!
        int maxCasesPerDispatcher = Math.max(8, Math.min(80, (splitBudgetBytes - 260) / 38));
        List<int[]> subRanges = new ArrayList<>();
        List<String> subNames = new ArrayList<>();
        if (dispatchPairs.size() > maxCasesPerDispatcher) {
            int subIdx = 0;
            for (int i = 0; i < dispatchPairs.size(); i += maxCasesPerDispatcher) {
                int end = Math.min(dispatchPairs.size(), i + maxCasesPerDispatcher);
                List<int[]> slice = dispatchPairs.subList(i, end);
                String subName = naming.dispPrefix() + (subIdx++);
                emitSubDispatcher(cw, className, subName, naming.regionPrefix(), regionDesc, isMacro,
                        primSpillCount > 0, refSpillCount > 0, exitId, slice);
                subNames.add(subName);
                subRanges.add(new int[]{slice.get(0)[0], slice.get(slice.size() - 1)[0]});
            }
        }

        int entryAccess = (privateEntry ? ACC_PRIVATE : ACC_PUBLIC) | ACC_STATIC;
        MethodVisitor mv = cw.visitMethod(entryAccess, entryName, entryDesc, null, null);
        mv.visitCode();

        int nextLocal = isMacro ? (McfBytecodeCompiler.L_MACRO + 1) : (McfBytecodeCompiler.L_FLAGS + 1);
        int primSpillLocal = primSpillCount > 0 ? nextLocal++ : -1;
        int refSpillLocal = refSpillCount > 0 ? nextLocal++ : -1;
        int nextBlockLocal = nextLocal++;

        // Allocate zero-boxing spill arrays ONLY if non-empty; initialize ONLY spilled entry Ctx slots!
        // (Non-Ctx primitives default to 0L == 0/0L/0.0f/0.0d and non-Ctx refs default to null.)
        if (primSpillCount > 0) {
            ExprBytecodeEmitter.pushInt(mv, primSpillCount);
            mv.visitIntInsn(NEWARRAY, T_LONG);
            mv.visitVarInsn(ASTORE, primSpillLocal);
            for (int idx = 0; idx < primSpillVars.size(); idx++) {
                emitInitEntryCtxPrimSpill(mv, u, primSpillLocal, primSpillVars.get(idx), idx);
            }
        }
        if (refSpillCount > 0) {
            ExprBytecodeEmitter.pushInt(mv, refSpillCount);
            mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
            mv.visitVarInsn(ASTORE, refSpillLocal);
            for (int idx = 0; idx < refSpillVars.size(); idx++) {
                emitInitEntryCtxRefSpill(mv, u, refSpillLocal, refSpillVars.get(idx), idx);
            }
        }

        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, nextBlockLocal);

        Label loopHead = new Label();
        Label exitLbl = new Label();

        mv.visitLabel(loopHead);
        mv.visitVarInsn(ILOAD, nextBlockLocal);
        ExprBytecodeEmitter.pushInt(mv, exitId);
        mv.visitJumpInsn(IF_ICMPEQ, exitLbl);

        if (subNames.isEmpty()) {
            emitInlineDispatchSwitch(mv, className, naming.regionPrefix(), regionDesc, isMacro,
                    primSpillLocal, refSpillLocal, nextBlockLocal, exitLbl, dispatchPairs);
        } else {
            emitBinarySubDispatch(mv, className, regionDesc, isMacro,
                    primSpillLocal, refSpillLocal, nextBlockLocal,
                    subNames, subRanges, 0, subNames.size() - 1, exitLbl);
        }
        mv.visitJumpInsn(GOTO, loopHead);

        // Normal exit: flush all dirty promoted slots from primSpill via shared helper!
        mv.visitLabel(exitLbl);
        if (needsExitFlush) {
            mv.visitVarInsn(ALOAD, McfBytecodeCompiler.L_LEVEL);
            mv.visitVarInsn(ALOAD, primSpillLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, naming.flushName(), flushHelperDesc, false);
        }
        if (writeBackLastResult) {
            String st = abi.execStateInternalName();
            int lsIdx = varToPrimSpillIdx[u.lastSuccess];
            int lrIdx = varToPrimSpillIdx[u.lastResult];
            mv.visitVarInsn(ALOAD, McfBytecodeCompiler.L_STATE);
            if (lsIdx >= 0 && primSpillLocal >= 0) {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, lsIdx);
                mv.visitInsn(LALOAD);
                mv.visitInsn(L2I);
                Label nz = new Label(), done = new Label();
                mv.visitJumpInsn(IFNE, nz);
                mv.visitInsn(ICONST_0);
                mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(nz);
                mv.visitInsn(ICONST_1);
                mv.visitLabel(done);
            } else {
                mv.visitInsn(ICONST_0);
            }
            mv.visitFieldInsn(PUTFIELD, st, "lastSuccess", "Z");
            mv.visitVarInsn(ALOAD, McfBytecodeCompiler.L_STATE);
            if (lrIdx >= 0 && primSpillLocal >= 0) {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, lrIdx);
                mv.visitInsn(LALOAD);
                mv.visitInsn(L2I);
            } else {
                mv.visitInsn(ICONST_0);
            }
            mv.visitFieldInsn(PUTFIELD, st, "lastResult", "I");
        }
        mv.visitInsn(RETURN);

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitPromotedFlushHelper(
            ClassWriter cw, RuntimeAbiSpec abi, LoweredFunction lf, ConstPool.Builder pool,
            ClassEmitState classState, StateUniverse u, String flushMethodName, String flushHelperDesc, int[] varToPrimSpillIdx
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, flushMethodName, flushHelperDesc, null, null);
        mv.visitCode();
        // local 0 = Level, local 1 = long[] primSpill, local 2..3 = long dirtyMask, local 4..5 = long presentMask
        int dmIdx = varToPrimSpillIdx[u.dirtyMaskVar];
        int pmIdx = McfBytecodeCompiler.hasDeferredPromotedReset(lf) ? varToPrimSpillIdx[u.presentMaskVar] : -1;
        mv.visitVarInsn(ALOAD, 1);
        ExprBytecodeEmitter.pushInt(mv, dmIdx);
        mv.visitInsn(LALOAD);
        mv.visitVarInsn(LSTORE, 2);

        Label allClean = new Label();
        mv.visitVarInsn(LLOAD, 2);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, allClean);

        if (pmIdx >= 0) {
            mv.visitVarInsn(ALOAD, 1);
            ExprBytecodeEmitter.pushInt(mv, pmIdx);
            mv.visitInsn(LALOAD);
            mv.visitVarInsn(LSTORE, 4);
        }

        for (int p = 0; p < lf.promotedSlots().size(); p++) {
            int pIdx = varToPrimSpillIdx[u.promotedVar(p)];
            if (pIdx < 0) continue;
            var ps = lf.promotedSlots().get(p);
            long bit = 1L << p;
            Label skip = new Label();
            mv.visitVarInsn(LLOAD, 2);
            mv.visitLdcInsn(bit);
            mv.visitInsn(LAND);
            mv.visitInsn(LCONST_0);
            mv.visitInsn(LCMP);
            mv.visitJumpInsn(IFEQ, skip);

            if (pmIdx >= 0) {
                Label doReset = new Label();
                mv.visitVarInsn(LLOAD, 4);
                mv.visitLdcInsn(bit);
                mv.visitInsn(LAND);
                mv.visitInsn(LCONST_0);
                mv.visitInsn(LCMP);
                mv.visitJumpInsn(IFEQ, doReset);

                mv.visitVarInsn(ALOAD, 0);
                ExprBytecodeEmitter.emitNamedScoreRef(mv, pool, classState, ps.holderName(), ps.objective());
                mv.visitVarInsn(ALOAD, 1);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitInsn(LALOAD);
                mv.visitInsn(L2I);
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE_SLOT);
                mv.visitJumpInsn(GOTO, skip);

                mv.visitLabel(doReset);
                mv.visitVarInsn(ALOAD, 0);
                ExprBytecodeEmitter.emitNamedScoreRef(mv, pool, classState, ps.holderName(), ps.objective());
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.RESET_NAMED_SCORE_SLOT);
                mv.visitInsn(POP);
            } else {
                mv.visitVarInsn(ALOAD, 0);
                ExprBytecodeEmitter.emitNamedScoreRef(mv, pool, classState, ps.holderName(), ps.objective());
                mv.visitVarInsn(ALOAD, 1);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitInsn(LALOAD);
                mv.visitInsn(L2I);
                RuntimeBridgeContract.emitCall(mv, abi, RuntimeBridgeContract.SET_NAMED_SCORE_SLOT);
            }

            mv.visitLabel(skip);
        }
        mv.visitLabel(allClean);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitSubDispatcher(
            ClassWriter cw, String className, String subName, String regionPrefix, String regionDesc,
            boolean isMacro, boolean hasPrimSpill, boolean hasRefSpill, int exitId, List<int[]> slice
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, subName, regionDesc, null, null);
        mv.visitCode();
        int extraSlot = isMacro ? (McfBytecodeCompiler.L_MACRO + 1) : (McfBytecodeCompiler.L_FLAGS + 1);
        int primSpillLocal = hasPrimSpill ? extraSlot++ : -1;
        int refSpillLocal = hasRefSpill ? extraSlot++ : -1;
        int blockLocal = extraSlot;

        Label defLbl = new Label();
        int[] keys = new int[slice.size()];
        Label[] lbls = new Label[slice.size()];
        for (int i = 0; i < slice.size(); i++) {
            keys[i] = slice.get(i)[0];
            lbls[i] = new Label();
        }
        mv.visitVarInsn(ILOAD, blockLocal);
        mv.visitLookupSwitchInsn(defLbl, keys, lbls);
        for (int i = 0; i < slice.size(); i++) {
            mv.visitLabel(lbls[i]);
            pushRegionArgs(mv, isMacro, primSpillLocal, refSpillLocal, blockLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, regionPrefix + slice.get(i)[1], regionDesc, false);
            mv.visitInsn(IRETURN);
        }
        mv.visitLabel(defLbl);
        ExprBytecodeEmitter.pushInt(mv, exitId);
        mv.visitInsn(IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitInlineDispatchSwitch(
            MethodVisitor mv, String className, String regionPrefix, String regionDesc, boolean isMacro,
            int primSpillLocal, int refSpillLocal, int nextBlockLocal, Label exitLbl, List<int[]> dispatchPairs
    ) {
        int[] keys = new int[dispatchPairs.size()];
        Label[] lbls = new Label[dispatchPairs.size()];
        for (int i = 0; i < dispatchPairs.size(); i++) {
            keys[i] = dispatchPairs.get(i)[0];
            lbls[i] = new Label();
        }
        Label afterSwitch = new Label();
        mv.visitVarInsn(ILOAD, nextBlockLocal);
        mv.visitLookupSwitchInsn(exitLbl, keys, lbls);
        for (int i = 0; i < dispatchPairs.size(); i++) {
            mv.visitLabel(lbls[i]);
            pushRegionArgs(mv, isMacro, primSpillLocal, refSpillLocal, nextBlockLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, regionPrefix + dispatchPairs.get(i)[1], regionDesc, false);
            mv.visitVarInsn(ISTORE, nextBlockLocal);
            mv.visitJumpInsn(GOTO, afterSwitch);
        }
        mv.visitLabel(afterSwitch);
    }

    private static void emitBinarySubDispatch(
            MethodVisitor mv, String className, String regionDesc, boolean isMacro,
            int primSpillLocal, int refSpillLocal, int nextBlockLocal,
            List<String> subNames, List<int[]> subRanges,
            int lo, int hi, Label exitLbl
    ) {
        if (lo > hi) {
            mv.visitJumpInsn(GOTO, exitLbl);
            return;
        }
        if (lo == hi) {
            pushRegionArgs(mv, isMacro, primSpillLocal, refSpillLocal, nextBlockLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, subNames.get(lo), regionDesc, false);
            mv.visitVarInsn(ISTORE, nextBlockLocal);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int splitKey = subRanges.get(mid)[1];
        Label rightLbl = new Label();
        Label doneLbl = new Label();
        mv.visitVarInsn(ILOAD, nextBlockLocal);
        ExprBytecodeEmitter.pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinarySubDispatch(mv, className, regionDesc, isMacro, primSpillLocal, refSpillLocal, nextBlockLocal,
                subNames, subRanges, lo, mid, exitLbl);
        mv.visitJumpInsn(GOTO, doneLbl);
        mv.visitLabel(rightLbl);
        emitBinarySubDispatch(mv, className, regionDesc, isMacro, primSpillLocal, refSpillLocal, nextBlockLocal,
                subNames, subRanges, mid + 1, hi, exitLbl);
        mv.visitLabel(doneLbl);
    }

    private static void pushRegionArgs(
            MethodVisitor mv, boolean isMacro, int primSpillLocal, int refSpillLocal, int blockLocal
    ) {
        McfBytecodeCompiler.pushMethodParams(mv, isMacro);
        if (primSpillLocal >= 0) mv.visitVarInsn(ALOAD, primSpillLocal);
        if (refSpillLocal >= 0) mv.visitVarInsn(ALOAD, refSpillLocal);
        mv.visitVarInsn(ILOAD, blockLocal);
    }

    // ---- Zero-Boxing Spill Slot Init / Pack / Unpack ----

    private static void emitInitEntryCtxPrimSpill(
            MethodVisitor mv, StateUniverse u, int primSpillLocal, int v, int pIdx
    ) {
        VarDesc vd = u.vars.get(v);
        switch (vd.kind) {
            case CTX_X -> {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitVarInsn(DLOAD, McfBytecodeCompiler.L_X);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false);
                mv.visitInsn(LASTORE);
            }
            case CTX_Y -> {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitVarInsn(DLOAD, McfBytecodeCompiler.L_Y);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false);
                mv.visitInsn(LASTORE);
            }
            case CTX_Z -> {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitVarInsn(DLOAD, McfBytecodeCompiler.L_Z);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false);
                mv.visitInsn(LASTORE);
            }
            case CTX_YAW -> {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitVarInsn(FLOAD, McfBytecodeCompiler.L_YAW);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false);
                mv.visitInsn(I2L);
                mv.visitInsn(LASTORE);
            }
            case CTX_PITCH -> {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitVarInsn(FLOAD, McfBytecodeCompiler.L_PITCH);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false);
                mv.visitInsn(I2L);
                mv.visitInsn(LASTORE);
            }
            case CTX_FLAGS -> {
                mv.visitVarInsn(ALOAD, primSpillLocal);
                ExprBytecodeEmitter.pushInt(mv, pIdx);
                mv.visitVarInsn(ILOAD, McfBytecodeCompiler.L_FLAGS);
                mv.visitInsn(I2L);
                mv.visitInsn(LASTORE);
            }
            default -> {
                // Non-Ctx primitive spill slots are already zero-initialized to 0L (0 / 0L / 0.0f / 0.0d)
            }
        }
    }

    private static void emitInitEntryCtxRefSpill(
            MethodVisitor mv, StateUniverse u, int refSpillLocal, int v, int rIdx
    ) {
        VarDesc vd = u.vars.get(v);
        if (vd.kind == VarKind.CTX_EXEC) {
            mv.visitVarInsn(ALOAD, refSpillLocal);
            ExprBytecodeEmitter.pushInt(mv, rIdx);
            mv.visitVarInsn(ALOAD, McfBytecodeCompiler.L_EXECUTOR);
            mv.visitInsn(AASTORE);
        } else if (vd.kind == VarKind.CTX_DIM) {
            mv.visitVarInsn(ALOAD, refSpillLocal);
            ExprBytecodeEmitter.pushInt(mv, rIdx);
            mv.visitVarInsn(ALOAD, McfBytecodeCompiler.L_LEVEL);
            mv.visitInsn(AASTORE);
        }
    }

    private static void emitPackVar(
            MethodVisitor mv, StateUniverse u, McfBytecodeCompiler.LocalLayout layout,
            int primSpillLocal, int refSpillLocal, int v, int primIdx, int refIdx
    ) {
        VarDesc vd = u.vars.get(v);
        int jvmSlot = resolveJvmSlot(u, layout, vd);
        if (vd.jvmKind == JvmKind.OBJECT) {
            mv.visitVarInsn(ALOAD, refSpillLocal);
            ExprBytecodeEmitter.pushInt(mv, refIdx);
            mv.visitVarInsn(ALOAD, jvmSlot);
            mv.visitInsn(AASTORE);
            return;
        }
        mv.visitVarInsn(ALOAD, primSpillLocal);
        ExprBytecodeEmitter.pushInt(mv, primIdx);
        switch (vd.jvmKind) {
            case INT -> { mv.visitVarInsn(ILOAD, jvmSlot); mv.visitInsn(I2L); }
            case LONG -> mv.visitVarInsn(LLOAD, jvmSlot);
            case DOUBLE -> {
                mv.visitVarInsn(DLOAD, jvmSlot);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "doubleToRawLongBits", "(D)J", false);
            }
            case FLOAT -> {
                mv.visitVarInsn(FLOAD, jvmSlot);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "floatToRawIntBits", "(F)I", false);
                mv.visitInsn(I2L);
            }
            default -> throw new AssertionError("Unexpected JvmKind: " + vd.jvmKind);
        }
        mv.visitInsn(LASTORE);
    }

    private static void emitUnpackVar(
            MethodVisitor mv, RuntimeAbiSpec abi, StateUniverse u, McfBytecodeCompiler.LocalLayout layout,
            int primSpillLocal, int refSpillLocal, int v, int primIdx, int refIdx
    ) {
        VarDesc vd = u.vars.get(v);
        int jvmSlot = resolveJvmSlot(u, layout, vd);
        if (vd.jvmKind == JvmKind.OBJECT) {
            mv.visitVarInsn(ALOAD, refSpillLocal);
            ExprBytecodeEmitter.pushInt(mv, refIdx);
            mv.visitInsn(AALOAD);
            String cast = vd.refInternalName(abi);
            if (cast != null && !"java/lang/Object".equals(cast)) {
                mv.visitTypeInsn(CHECKCAST, cast);
            }
            mv.visitVarInsn(ASTORE, jvmSlot);
            return;
        }
        mv.visitVarInsn(ALOAD, primSpillLocal);
        ExprBytecodeEmitter.pushInt(mv, primIdx);
        mv.visitInsn(LALOAD);
        switch (vd.jvmKind) {
            case INT -> { mv.visitInsn(L2I); mv.visitVarInsn(ISTORE, jvmSlot); }
            case LONG -> mv.visitVarInsn(LSTORE, jvmSlot);
            case DOUBLE -> {
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "longBitsToDouble", "(J)D", false);
                mv.visitVarInsn(DSTORE, jvmSlot);
            }
            case FLOAT -> {
                mv.visitInsn(L2I);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Float", "intBitsToFloat", "(I)F", false);
                mv.visitVarInsn(FSTORE, jvmSlot);
            }
            default -> throw new AssertionError("Unexpected JvmKind: " + vd.jvmKind);
        }
    }

    private static int resolveJvmSlot(StateUniverse u, McfBytecodeCompiler.LocalLayout layout, VarDesc vd) {
        return switch (vd.kind) {
            case CTX_EXEC -> McfBytecodeCompiler.L_EXECUTOR;
            case CTX_X -> McfBytecodeCompiler.L_X;
            case CTX_Y -> McfBytecodeCompiler.L_Y;
            case CTX_Z -> McfBytecodeCompiler.L_Z;
            case CTX_YAW -> McfBytecodeCompiler.L_YAW;
            case CTX_PITCH -> McfBytecodeCompiler.L_PITCH;
            case CTX_FLAGS -> McfBytecodeCompiler.L_FLAGS;
            case CTX_DIM -> McfBytecodeCompiler.L_LEVEL;
            case LAST_SUCCESS -> layout.lastSuccess;
            case LAST_RESULT -> layout.lastResult;
            case DIRTY_MASK -> layout.dirtyMask;
            case PRESENT_MASK -> layout.presentMask;
            case PROMOTED -> layout.promotedSlot(vd.index);
            case IR_LOCAL -> layout.irLocals.get(vd.index).jvmSlot();
            case CTX_SAVE -> layout.ctxSaveBase(vd.index) + vd.subOffset;
            case FORK_LIST -> layout.forkLoopBase(vd.index);
            case FORK_IDX -> layout.forkLoopBase(vd.index) + 1;
            case FORK_SIZE -> layout.forkLoopBase(vd.index) + 2;
            case LOOP_FLAG -> layout.loopIterFlag(vd.index);
        };
    }

    // ---- State Variable Universe & Exact Backward Liveness ----

    private enum VarKind {
        CTX_EXEC, CTX_X, CTX_Y, CTX_Z, CTX_YAW, CTX_PITCH, CTX_FLAGS, CTX_DIM,
        LAST_SUCCESS, LAST_RESULT, DIRTY_MASK, PRESENT_MASK,
        PROMOTED, IR_LOCAL, CTX_SAVE, FORK_LIST, FORK_IDX, FORK_SIZE, LOOP_FLAG
    }

    private enum JvmKind { INT, LONG, DOUBLE, FLOAT, OBJECT }

    private record VarDesc(VarKind kind, int index, int subOffset, JvmKind jvmKind, ValueType irType) {
        String refInternalName(RuntimeAbiSpec abi) {
            return switch (kind) {
                case CTX_EXEC -> abi.entityInternalName();
                case CTX_DIM -> abi.levelInternalName();
                case FORK_LIST -> "java/util/List";
                case CTX_SAVE -> subOffset == 0 ? abi.entityInternalName()
                        : (subOffset == 10 ? abi.levelInternalName() : "java/lang/Object");
                case IR_LOCAL -> {
                    if (irType == ValueType.ENTITY) yield abi.entityInternalName();
                    if (irType == ValueType.LEVEL) yield abi.levelInternalName();
                    if (irType == ValueType.STRING) yield "java/lang/String";
                    yield "java/lang/Object";
                }
                default -> "java/lang/Object";
            };
        }
    }

    private static final class StateUniverse {
        final List<VarDesc> vars = new ArrayList<>();
        final int ctxExec = 0, ctxX = 1, ctxY = 2, ctxZ = 3, ctxYaw = 4, ctxPitch = 5, ctxFlags = 6, ctxDim = 7;
        final int lastSuccess = 8, lastResult = 9, dirtyMaskVar = 10, presentMaskVar = 11;
        final int promotedStart;
        final Map<Integer, Integer> irLocalToVar = new HashMap<>();
        final int ctxSaveStart;
        final int forkStart;
        final int loopFlagStart;
        final int numVars;
        final LoweredFunction lf;

        StateUniverse(LoweredFunction lf) {
            this.lf = lf;
            vars.add(new VarDesc(VarKind.CTX_EXEC, 0, 0, JvmKind.OBJECT, ValueType.ENTITY));
            vars.add(new VarDesc(VarKind.CTX_X, 0, 0, JvmKind.DOUBLE, ValueType.DOUBLE));
            vars.add(new VarDesc(VarKind.CTX_Y, 0, 0, JvmKind.DOUBLE, ValueType.DOUBLE));
            vars.add(new VarDesc(VarKind.CTX_Z, 0, 0, JvmKind.DOUBLE, ValueType.DOUBLE));
            vars.add(new VarDesc(VarKind.CTX_YAW, 0, 0, JvmKind.FLOAT, ValueType.FLOAT));
            vars.add(new VarDesc(VarKind.CTX_PITCH, 0, 0, JvmKind.FLOAT, ValueType.FLOAT));
            vars.add(new VarDesc(VarKind.CTX_FLAGS, 0, 0, JvmKind.INT, ValueType.INT));
            vars.add(new VarDesc(VarKind.CTX_DIM, 0, 0, JvmKind.OBJECT, ValueType.LEVEL));
            vars.add(new VarDesc(VarKind.LAST_SUCCESS, 0, 0, JvmKind.INT, ValueType.INT));
            vars.add(new VarDesc(VarKind.LAST_RESULT, 0, 0, JvmKind.INT, ValueType.INT));
            vars.add(new VarDesc(VarKind.DIRTY_MASK, 0, 0, JvmKind.LONG, ValueType.OBJECT));
            vars.add(new VarDesc(VarKind.PRESENT_MASK, 0, 0, JvmKind.LONG, ValueType.OBJECT));

            this.promotedStart = vars.size();
            for (int i = 0; i < lf.promotedSlots().size(); i++) {
                vars.add(new VarDesc(VarKind.PROMOTED, i, 0, JvmKind.INT, ValueType.INT));
            }
            for (var e : lf.localTypes().entrySet()) {
                ValueType vt = e.getValue();
                JvmKind jk = switch (vt) {
                    case INT, BOOL -> JvmKind.INT;
                    case DOUBLE -> JvmKind.DOUBLE;
                    case FLOAT -> JvmKind.FLOAT;
                    default -> JvmKind.OBJECT;
                };
                irLocalToVar.put(e.getKey(), vars.size());
                vars.add(new VarDesc(VarKind.IR_LOCAL, e.getKey(), 0, jk, vt));
            }
            this.ctxSaveStart = vars.size();
            for (int s = 0; s < lf.ctxSaveSlotCount(); s++) {
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 0, JvmKind.OBJECT, ValueType.ENTITY));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 1, JvmKind.DOUBLE, ValueType.DOUBLE));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 3, JvmKind.DOUBLE, ValueType.DOUBLE));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 5, JvmKind.DOUBLE, ValueType.DOUBLE));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 7, JvmKind.FLOAT, ValueType.FLOAT));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 8, JvmKind.FLOAT, ValueType.FLOAT));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 9, JvmKind.INT, ValueType.INT));
                vars.add(new VarDesc(VarKind.CTX_SAVE, s, 10, JvmKind.OBJECT, ValueType.LEVEL));
            }
            this.forkStart = vars.size();
            for (int f = 0; f < lf.forkLoopCount(); f++) {
                vars.add(new VarDesc(VarKind.FORK_LIST, f, 0, JvmKind.OBJECT, ValueType.OBJECT));
                vars.add(new VarDesc(VarKind.FORK_IDX, f, 0, JvmKind.INT, ValueType.INT));
                vars.add(new VarDesc(VarKind.FORK_SIZE, f, 0, JvmKind.INT, ValueType.INT));
            }
            this.loopFlagStart = vars.size();
            for (int l = 0; l < lf.loopCount(); l++) {
                vars.add(new VarDesc(VarKind.LOOP_FLAG, l, 0, JvmKind.INT, ValueType.INT));
            }
            this.numVars = vars.size();
        }

        int promotedVar(int idx) { return promotedStart + idx; }
        int ctxSaveVar(int slot, int fieldIdx0to7) { return ctxSaveStart + slot * 8 + fieldIdx0to7; }
        int forkListVar(int loopId) { return forkStart + loopId * 3; }
        int forkIdxVar(int loopId) { return forkStart + loopId * 3 + 1; }
        int forkSizeVar(int loopId) { return forkStart + loopId * 3 + 2; }
        int loopFlagVar(int loopId) { return loopFlagStart + loopId; }
        int irLocalVar(int irLocalId) { return irLocalToVar.getOrDefault(irLocalId, -1); }
    }

    private record LivenessResult(BitSet[] liveIn, BitSet[] allReads, BitSet[] mayDef) {}

    private static LivenessResult analyzeLiveness(
            LoweredFunction lf, StateUniverse u, int[][] succs, Map<Integer, int[]> nonPropMap
    ) {
        int n = lf.blocks().size();
        BitSet[] use = new BitSet[n];
        BitSet[] allReads = new BitSet[n];
        BitSet[] mustDef = new BitSet[n];
        BitSet[] mayDef = new BitSet[n];
        BitSet[] liveIn = new BitSet[n];
        boolean hasPromoted = !lf.promotedSlots().isEmpty();
        int exitId = lf.exitBlockId();

        for (int b = 0; b < n; b++) {
            use[b] = new BitSet(u.numVars);
            allReads[b] = new BitSet(u.numVars);
            mustDef[b] = new BitSet(u.numVars);
            mayDef[b] = new BitSet(u.numVars);
            liveIn[b] = new BitSet(u.numVars);

            boolean seenEarlyExit = false;
            List<LoweredInst> blockInsts = lf.blocks().get(b).instructions();
            boolean[] shadowSlots = hasPromoted ? ShadowSpillPolicy.markShadowSpillSlotInsts(blockInsts) : null;
            for (int j = 0; j < blockInsts.size(); j++) {
                LoweredInst inst = blockInsts.get(j);
                boolean isShadow = shadowSlots != null && shadowSlots[j];
                BitSet r = new BitSet(u.numVars);
                BitSet w = new BitSet(u.numVars);
                collectInstReadWrite(inst, b, nonPropMap, u, r, w, isShadow);

                allReads[b].or(r);

                // Upward-exposed uses: any read not killed by an earlier guaranteed def in this block
                r.andNot(mustDef[b]);
                use[b].or(r);

                mayDef[b].or(w);
                if (!seenEarlyExit && !(isShadow && inst instanceof LoweredInst.SlotLoad)) {
                    mustDef[b].or(w);
                }
                if (inst instanceof LoweredInst.QuotaCheck
                        || (inst instanceof LoweredInst.CallInst ci && ci.bailoutBlockId() >= 0)
                        || (inst instanceof LoweredInst.IntrinsicInst ii
                        && !ii.explicitReturnCheck()
                        && McfBytecodeCompiler.mayTriggerOpaqueReturn(ii))) {
                    seenEarlyExit = true;
                }
            }

            // Guarantee dirtyMask, presentMask, and promoted slots stay live across all normal, return,
            // and quota-bail paths reaching exitId so flush$promoted always flushes exact values & resets.
            if (b == exitId && hasPromoted) {
                use[b].set(u.dirtyMaskVar);
                use[b].set(u.presentMaskVar);
                for (int p = 0; p < lf.promotedSlots().size(); p++) {
                    use[b].set(u.promotedVar(p));
                }
            }
        }

        boolean changed = true;
        while (changed) {
            changed = false;
            for (int b = n - 1; b >= 0; b--) {
                BitSet out = new BitSet(u.numVars);
                for (int s : succs[b]) {
                    if (s >= 0 && s < n) out.or(liveIn[s]);
                }
                BitSet in = (BitSet) out.clone();
                in.andNot(mustDef[b]);
                in.or(use[b]);
                if (!in.equals(liveIn[b])) {
                    liveIn[b] = in;
                    changed = true;
                }
            }
        }
        return new LivenessResult(liveIn, allReads, mayDef);
    }

    private static void collectInstReadWrite(
            LoweredInst inst, int blockId, Map<Integer, int[]> nonPropMap, StateUniverse u, BitSet r, BitSet w,
            boolean isShadowSlotInst
    ) {
        if (inst instanceof LoweredInst.SlotLoad sl) {
            r.set(u.ctxDim);
            r.set(u.dirtyMaskVar); r.set(u.presentMaskVar);
            if (isShadowSlotInst) {
                // Conditional reload: on fast path SlotLoad is skipped, so pre-barrier value stays live!
                r.set(u.promotedVar(sl.promotedIdx()));
            }
            w.set(u.dirtyMaskVar); w.set(u.presentMaskVar); w.set(u.promotedVar(sl.promotedIdx()));
        } else if (inst instanceof LoweredInst.SlotFlush sf) {
            r.set(u.ctxDim);
            r.set(u.dirtyMaskVar); r.set(u.presentMaskVar); r.set(u.promotedVar(sf.promotedIdx()));
            w.set(u.dirtyMaskVar);
        } else if (inst instanceof LoweredInst.CtxSave cs) {
            markCtxMask(cs.mask(), u, r, cs.saveSlot(), w, true);
        } else if (inst instanceof LoweredInst.CtxRestore cr) {
            markCtxMask(cr.mask(), u, w, cr.saveSlot(), r, false);
        } else if (inst instanceof LoweredInst.CtxMaterialize) {
            markAllCtx(u, r);
        } else if (inst instanceof LoweredInst.WriteStateInst ws) {
            collectExprReads(ws.value(), u, r);
            StateLoc target = ws.target();
            if (target instanceof StateLoc.Local l) {
                int v = u.irLocalVar(l.id());
                if (v >= 0) w.set(v);
            } else if (target instanceof StateLoc.Ctx c) {
                switch (c.slot()) {
                    case EXECUTOR -> w.set(u.ctxExec);
                    case X -> w.set(u.ctxX);
                    case Y -> w.set(u.ctxY);
                    case Z -> w.set(u.ctxZ);
                    case YAW -> w.set(u.ctxYaw);
                    case PITCH -> w.set(u.ctxPitch);
                    case DIM -> w.set(u.ctxDim);
                    case ANCHOR, FLAGS -> { r.set(u.ctxFlags); w.set(u.ctxFlags); }
                }
            } else if (target instanceof StateLoc.Score sc) {
                if (ws.targetPromotedIdx() >= 0) {
                    r.set(u.presentMaskVar); r.set(u.dirtyMaskVar);
                    w.set(u.promotedVar(ws.targetPromotedIdx()));
                    w.set(u.presentMaskVar); w.set(u.dirtyMaskVar);
                } else {
                    r.set(u.ctxDim);
                    if (sc.slot().holder() instanceof ScoreHolder.SelfEntity) {
                        r.set(u.ctxExec);
                    } else if (sc.slot().holder() instanceof ScoreHolder.Selected
                            || sc.slot().holder() instanceof ScoreHolder.MacroHolder) {
                        r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
                    }
                }
            } else if (target instanceof StateLoc.EntityField ef) {
                collectEntityRefReads(ef.entity(), u, r);
                if (!(ef.entity() instanceof EntityRef.Self || ef.entity() instanceof EntityRef.EntityLocal)) {
                    r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
                } else {
                    r.set(u.ctxDim);
                }
            } else if (target instanceof StateLoc.EntityTag et) {
                collectEntityRefReads(et.entity(), u, r);
                r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
            } else {
                r.set(u.ctxDim);
            }
            if (ws.captureResult()) {
                w.set(u.lastSuccess); w.set(u.lastResult);
            }
        } else if (inst instanceof LoweredInst.IntrinsicInst ii) {
            OpDesc desc = ii.desc();
            if (desc.needsLevel()) r.set(u.ctxDim);
            if (desc.needsExecutor()) r.set(u.ctxExec);
            if (desc.needsPos()) { r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ); }
            if (desc == OpRegistry.PREDICATE_EVAL || desc == OpRegistry.PREDICATE_EVAL_INLINE || "pred.residual_condition".equals(desc.name())) {
                r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ); r.set(u.ctxDim);
            }
            if (desc == OpRegistry.ANNOTATED_OPAQUE_CMD
                    || desc == OpRegistry.OPAQUE_ACTION
                    || desc == OpRegistry.MACRO_TEMPLATE_LINE
                    || (desc.category() == OpDesc.OpCategory.VISUAL_AUDIO
                    && "invokeVisualAudio".equals(desc.abiMethodName()))) {
                r.set(u.ctxDim);
            }
            if (McfBytecodeCompiler.mayTriggerOpaqueReturn(ii) && !ii.explicitReturnCheck()) {
                int[] np = nonPropMap != null ? nonPropMap.get(blockId) : null;
                if (np != null && np[0] >= 0) {
                    r.set(u.loopFlagVar(np[0]));
                }
            }
            for (Expr a : ii.args()) collectExprReads(a, u, r);
            String name = desc.name();
            if (name.equals("score.get") || name.equals("score.reset") || name.equals("score.enable")
                    || name.equals("score.div") || name.equals("score.mod") || name.equals("score.swap")
                    || name.equals("score.ensure_present")) {
                r.set(u.ctxDim);
                ScoreSlot slot = (ScoreSlot) ((Expr.Const) ii.args().get(0)).value();
                int pIdx = u.lf.promotedIndexOf(slot);
                if (slot.holder() instanceof ScoreHolder.SelfEntity) r.set(u.ctxExec);
                else if (slot.holder() instanceof ScoreHolder.Selected || slot.holder() instanceof ScoreHolder.MacroHolder) {
                    r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
                }
                if (pIdx >= 0) {
                    r.set(u.promotedVar(pIdx)); r.set(u.presentMaskVar); r.set(u.dirtyMaskVar);
                    if (!name.equals("score.get") && !name.equals("score.enable")) {
                        w.set(u.promotedVar(pIdx)); w.set(u.presentMaskVar); w.set(u.dirtyMaskVar);
                    }
                }
                if (name.equals("score.swap") && ii.args().size() >= 2) {
                    ScoreSlot slotB = (ScoreSlot) ((Expr.Const) ii.args().get(1)).value();
                    int pIdxB = u.lf.promotedIndexOf(slotB);
                    if (slotB.holder() instanceof ScoreHolder.SelfEntity) r.set(u.ctxExec);
                    else if (slotB.holder() instanceof ScoreHolder.Selected || slotB.holder() instanceof ScoreHolder.MacroHolder) {
                        r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
                    }
                    if (pIdxB >= 0) {
                        r.set(u.promotedVar(pIdxB)); r.set(u.presentMaskVar); r.set(u.dirtyMaskVar);
                        w.set(u.promotedVar(pIdxB)); w.set(u.presentMaskVar); w.set(u.dirtyMaskVar);
                    }
                }
            }
            if (ii.dstLocal() >= 0) {
                int v = u.irLocalVar(ii.dstLocal());
                if (v >= 0) w.set(v);
            }
            if (ii.captureResult()) {
                w.set(u.lastSuccess); w.set(u.lastResult);
            }
        } else if (inst instanceof LoweredInst.StoreCommit sc) {
            r.set(sc.mode() == StoreMode.SUCCESS || sc.mode() == StoreMode.COUNT_SUCCESS ? u.lastSuccess : u.lastResult);
            if (sc.sink() instanceof StateLoc.EntityField ef && ef.entity() instanceof EntityRef.EntityLocal el) {
                int v = u.irLocalVar(el.localIndex());
                if (v >= 0) r.set(v);
            } else if (sc.sink() instanceof StateLoc.EntityPath ep && ep.entity() instanceof EntityRef.EntityLocal el) {
                int v = u.irLocalVar(el.localIndex());
                if (v >= 0) r.set(v);
            }
            if (sc.promotedIdx() >= 0) {
                r.set(u.presentMaskVar); r.set(u.dirtyMaskVar);
                w.set(u.promotedVar(sc.promotedIdx())); w.set(u.presentMaskVar); w.set(u.dirtyMaskVar);
            } else if (sc.boundCtxSaveSlot() >= 0) {
                int s = sc.boundCtxSaveSlot();
                r.set(u.ctxSaveVar(s, 0)); r.set(u.ctxSaveVar(s, 1));
                r.set(u.ctxSaveVar(s, 2)); r.set(u.ctxSaveVar(s, 3));
                r.set(u.ctxSaveVar(s, 7));
            } else {
                r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
            }
        } else if (inst instanceof LoweredInst.SetLastResult) {
            w.set(u.lastSuccess); w.set(u.lastResult);
        } else if (inst instanceof LoweredInst.ReadLastResult rlr) {
            if (rlr.dstSuccessLocal() >= 0) {
                r.set(u.lastSuccess);
                int v = u.irLocalVar(rlr.dstSuccessLocal());
                if (v >= 0) w.set(v);
            }
            if (rlr.dstResultLocal() >= 0) {
                r.set(u.lastResult);
                int v = u.irLocalVar(rlr.dstResultLocal());
                if (v >= 0) w.set(v);
            }
        } else if (inst instanceof LoweredInst.WriteLastResult wlr) {
            collectExprReads(wlr.success(), u, r);
            collectExprReads(wlr.result(), u, r);
            w.set(u.lastSuccess); w.set(u.lastResult);
        } else if (inst instanceof LoweredInst.CondBranch cb) {
            collectExprReads(cb.cond(), u, r);
            if (cb.writeCountToLastResult()) {
                w.set(u.lastSuccess); w.set(u.lastResult);
            }
        } else if (inst instanceof LoweredInst.SwitchInst sw) {
            collectExprReads(sw.scrutinee(), u, r);
        } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
            r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
            w.set(u.forkListVar(flb.loopId()));
            w.set(u.forkIdxVar(flb.loopId()));
            w.set(u.forkSizeVar(flb.loopId()));
            int ev = u.irLocalVar(flb.elemLocal());
            if (ev >= 0) w.set(ev);
        } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
            r.set(u.forkListVar(fln.loopId()));
            r.set(u.forkIdxVar(fln.loopId()));
            r.set(u.forkSizeVar(fln.loopId()));
            w.set(u.forkIdxVar(fln.loopId()));
            int ev = u.irLocalVar(fln.elemLocal());
            if (ev >= 0) w.set(ev);
        } else if (inst instanceof LoweredInst.LoopMarkIter lm) {
            w.set(u.loopFlagVar(lm.loopId()));
        } else if (inst instanceof LoweredInst.CallInst ci) {
            markAllCtx(u, r);
            for (Expr a : ci.args()) collectExprReads(a, u, r);
            if (ci.target() instanceof Callee.ParamMacro pm && pm.argEntityTarget() != null) {
                collectEntityRefReads(pm.argEntityTarget(), u, r);
            } else if (ci.target() instanceof Callee.DynamicMacro dm && dm.argEntityTarget() != null) {
                collectEntityRefReads(dm.argEntityTarget(), u, r);
            } else if (ci.target() instanceof Callee.TagMacro tm && tm.argEntityTarget() != null) {
                collectEntityRefReads(tm.argEntityTarget(), u, r);
            } else if (ci.target() instanceof Callee.DynamicTarget dt && dt.argEntityTarget() != null) {
                collectEntityRefReads(dt.argEntityTarget(), u, r);
            }
        } else if (inst instanceof LoweredInst.BranchIfCalleeReturned br) {
            if (br.copyToLastResult()) {
                r.set(u.lastSuccess); r.set(u.lastResult);
                w.set(u.lastSuccess); w.set(u.lastResult);
            }
        } else if (inst instanceof LoweredInst.ReturnInst ri) {
            if (ri.fromLastResult()) { r.set(u.lastSuccess); r.set(u.lastResult); }
            if (ri.value() != null) collectExprReads(ri.value(), u, r);
            if (ri.nonPropLoopId() >= 0) r.set(u.loopFlagVar(ri.nonPropLoopId()));
        }
    }

    private static void markAllCtx(StateUniverse u, BitSet set) {
        set.set(u.ctxExec); set.set(u.ctxX); set.set(u.ctxY); set.set(u.ctxZ);
        set.set(u.ctxYaw); set.set(u.ctxPitch); set.set(u.ctxFlags); set.set(u.ctxDim);
    }

    private static void markCtxMask(int mask, StateUniverse u, BitSet ctxTarget, int saveSlot, BitSet saveTarget, boolean save) {
        if ((mask & StateLoc.CTX_EXECUTOR_MASK) != 0) {
            ctxTarget.set(u.ctxExec); saveTarget.set(u.ctxSaveVar(saveSlot, 0));
        }
        if ((mask & StateLoc.CTX_POS_MASK) != 0) {
            ctxTarget.set(u.ctxX); ctxTarget.set(u.ctxY); ctxTarget.set(u.ctxZ);
            saveTarget.set(u.ctxSaveVar(saveSlot, 1));
            saveTarget.set(u.ctxSaveVar(saveSlot, 2));
            saveTarget.set(u.ctxSaveVar(saveSlot, 3));
        }
        if ((mask & StateLoc.CTX_ROT_MASK) != 0) {
            ctxTarget.set(u.ctxYaw); ctxTarget.set(u.ctxPitch);
            saveTarget.set(u.ctxSaveVar(saveSlot, 4));
            saveTarget.set(u.ctxSaveVar(saveSlot, 5));
        }
        if ((mask & StateLoc.CTX_ANCHOR_MASK) != 0) {
            ctxTarget.set(u.ctxFlags); saveTarget.set(u.ctxSaveVar(saveSlot, 6));
        }
        if ((mask & StateLoc.CTX_DIM_MASK) != 0) {
            ctxTarget.set(u.ctxDim); saveTarget.set(u.ctxSaveVar(saveSlot, 7));
        }
    }

    private static void collectEntityRefReads(EntityRef ref, StateUniverse u, BitSet r) {
        if (ref instanceof EntityRef.Self) {
            r.set(u.ctxExec);
        } else if (ref instanceof EntityRef.EntityLocal el) {
            int v = u.irLocalVar(el.localIndex());
            if (v >= 0) r.set(v);
        } else if (ref instanceof EntityRef.SingleSelector || ref instanceof EntityRef.MacroEntity) {
            r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
        }
    }

    private static void collectExprReads(Expr expr, StateUniverse u, BitSet r) {
        if (expr == null) return;
        if (expr instanceof Expr.Load ld) {
            collectLocReads(ld.loc(), u, r, false);
        } else if (expr instanceof Expr.HasState hs) {
            collectLocReads(hs.loc(), u, r, true);
        } else if (expr instanceof Expr.Const con) {
            if (con.value() instanceof EntityRef ref) collectEntityRefReads(ref, u, r);
            else if (con.value() instanceof Expr embedded) collectExprReads(embedded, u, r);
            else if (con.value() instanceof NbtValueExpr nbt) collectNbtExprReads(nbt, u, r);
        } else if (expr instanceof Expr.Unary un) {
            collectExprReads(un.operand(), u, r);
        } else if (expr instanceof Expr.Binary b) {
            collectExprReads(b.lhs(), u, r); collectExprReads(b.rhs(), u, r);
        } else if (expr instanceof Expr.InRange ir) {
            collectExprReads(ir.value(), u, r);
        } else if (expr instanceof Expr.LocalDir ld) {
            collectExprReads(ld.yaw(), u, r); collectExprReads(ld.pitch(), u, r);
            collectExprReads(ld.lx(), u, r); collectExprReads(ld.ly(), u, r); collectExprReads(ld.lz(), u, r);
        } else if (expr instanceof Expr.Vec3 v) {
            collectExprReads(v.x(), u, r); collectExprReads(v.y(), u, r); collectExprReads(v.z(), u, r);
        } else if (expr instanceof Expr.NbtTemplate nt) {
            r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
            collectNbtExprReads(nt.template(), u, r);
        } else if (expr instanceof Expr.Query q) {
            OpDesc d = q.desc();
            if (d.needsLevel()) r.set(u.ctxDim);
            if (d.needsExecutor()) r.set(u.ctxExec);
            if (d.needsPos()) { r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ); }
            if (d == OpRegistry.PREDICATE_EVAL || d == OpRegistry.PREDICATE_EVAL_INLINE || "pred.residual_condition".equals(d.name())) {
                r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ); r.set(u.ctxDim);
            }
            for (Expr a : q.args()) collectExprReads(a, u, r);
        }
    }

    private static void collectNbtExprReads(NbtValueExpr nbt, StateUniverse u, BitSet r) {
        if (nbt == null) return;
        if (nbt instanceof NbtValueExpr.FromEntity fe) {
            collectEntityRefReads(fe.target(), u, r);
        } else if (nbt instanceof NbtValueExpr.FromBlock) {
            r.set(u.ctxDim); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
        } else if (nbt instanceof NbtValueExpr.FromStorage) {
            r.set(u.ctxDim);
        } else if (nbt instanceof NbtValueExpr.StringSlice ss) {
            collectNbtExprReads(ss.source(), u, r);
            collectExprReads(ss.start(), u, r);
            collectExprReads(ss.end(), u, r);
        } else if (nbt instanceof NbtValueExpr.MacroTemplateCompound c) {
            for (NbtValueExpr v : c.entries().values()) collectNbtExprReads(v, u, r);
        } else if (nbt instanceof NbtValueExpr.MacroTemplateList l) {
            for (NbtValueExpr v : l.elements()) collectNbtExprReads(v, u, r);
        }
    }

    private static void collectLocReads(StateLoc loc, StateUniverse u, BitSet r, boolean isHasCheck) {
        if (loc instanceof StateLoc.Local l) {
            int v = u.irLocalVar(l.id());
            if (v >= 0) r.set(v);
        } else if (loc instanceof StateLoc.Ctx c) {
            switch (c.slot()) {
                case EXECUTOR -> r.set(u.ctxExec);
                case X -> r.set(u.ctxX);
                case Y -> r.set(u.ctxY);
                case Z -> r.set(u.ctxZ);
                case YAW -> r.set(u.ctxYaw);
                case PITCH -> r.set(u.ctxPitch);
                case DIM -> r.set(u.ctxDim);
                case ANCHOR, FLAGS -> r.set(u.ctxFlags);
            }
        } else if (loc instanceof StateLoc.Score sc) {
            int pIdx = u.lf.promotedIndexOf(sc.slot());
            if (pIdx >= 0) {
                if (isHasCheck) r.set(u.presentMaskVar);
                else r.set(u.promotedVar(pIdx));
            } else {
                r.set(u.ctxDim);
                if (sc.slot().holder() instanceof ScoreHolder.SelfEntity) {
                    r.set(u.ctxExec);
                } else if (sc.slot().holder() instanceof ScoreHolder.Selected
                        || sc.slot().holder() instanceof ScoreHolder.MacroHolder) {
                    r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
                }
            }
        } else if (loc instanceof StateLoc.EntityField ef) {
            collectEntityRefReads(ef.entity(), u, r);
            if (ef.field() != EntityFieldId.POS_X && ef.field() != EntityFieldId.POS_Y
                    && ef.field() != EntityFieldId.POS_Z && ef.field() != EntityFieldId.ROT_YAW
                    && ef.field() != EntityFieldId.ROT_PITCH) {
                r.set(u.ctxDim);
            }
        } else if (loc instanceof StateLoc.EntityPath ep) {
            collectEntityRefReads(ep.entity(), u, r);
            r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
        } else if (loc instanceof StateLoc.EntityTag et) {
            collectEntityRefReads(et.entity(), u, r);
            r.set(u.ctxDim); r.set(u.ctxExec); r.set(u.ctxX); r.set(u.ctxY); r.set(u.ctxZ);
        } else {
            r.set(u.ctxDim);
        }
    }

    // ---- BasicBlock Chunking, Binary Switch Splitting & CFG Traversal ----

    private record ChunkedCfg(LoweredFunction lf, Map<Integer, int[]> nonPropByBlock) {}

    /**
     * Splits any {@link LoweredInst.SwitchInst} with more than {@code maxSwitchKeys} cases into a
     * balanced binary {@link LoweredInst.CondBranch} decision tree of {@link BasicBlock}s whose leaf
     * switches each have {@code <= maxSwitchKeys} entries. Evaluates the scrutinee expression ONCE
     * into an {@code INT} IR local so side effects and score reads are preserved identically while
     * keeping every generated switch method strictly below {@code splitBudgetBytes} &lt; C2 HugeMethodLimit.
     */
    private static ChunkedCfg splitOversizedSwitches(
            LoweredFunction lf, Map<Integer, int[]> nonPropByBlock, int maxSwitchKeys
    ) {
        int cap = Math.max(2, maxSwitchKeys);
        List<BasicBlock> blocks = lf.blocks();
        boolean anyOversized = false;
        for (int b = 0; b < blocks.size(); b++) {
            if (b == lf.exitBlockId()) continue;
            List<LoweredInst> insts = blocks.get(b).instructions();
            if (!insts.isEmpty() && insts.get(insts.size() - 1) instanceof LoweredInst.SwitchInst sw
                    && sw.keys().length > cap) {
                anyOversized = true;
                break;
            }
        }
        if (!anyOversized) return new ChunkedCfg(lf, nonPropByBlock);

        List<BasicBlock> outBlocks = new ArrayList<>(blocks);
        Map<Integer, int[]> outNonProp = new HashMap<>(nonPropByBlock);
        Map<Integer, ValueType> localTypes = new LinkedHashMap<>(lf.localTypes());
        int[] nextLocalId = { nextFreeLocalId(localTypes) };

        int origCount = outBlocks.size();
        for (int b = 0; b < origCount; b++) {
            if (b == lf.exitBlockId()) continue;
            BasicBlock blk = outBlocks.get(b);
            List<LoweredInst> insts = blk.instructions();
            if (insts.isEmpty()) continue;
            LoweredInst last = insts.get(insts.size() - 1);
            if (!(last instanceof LoweredInst.SwitchInst sw) || sw.keys().length <= cap) continue;
            rewriteOversizedSwitchBlock(b, blk, sw, cap, localTypes, nextLocalId, outBlocks, outNonProp);
        }

        LoweredFunction rebuilt = new LoweredFunction(
                lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), localTypes, lf.ctxSaveSlotCount(),
                lf.forkLoopCount(), lf.loopCount(), lf.liveInCtxMask(),
                lf.exitBlockId(), outBlocks, lf.rawTemplateLines(), lf.containsOpaqueBarrier());
        return new ChunkedCfg(rebuilt, outNonProp);
    }

    private static int nextFreeLocalId(Map<Integer, ValueType> localTypes) {
        int maxId = -1;
        for (int id : localTypes.keySet()) {
            if (id > maxId) maxId = id;
        }
        return maxId + 1;
    }

    private static void rewriteOversizedSwitchBlock(
            int blockId,
            BasicBlock blk,
            LoweredInst.SwitchInst sw,
            int maxLeafKeys,
            Map<Integer, ValueType> localTypes,
            int[] nextLocalId,
            List<BasicBlock> outBlocks,
            Map<Integer, int[]> outNonProp
    ) {
        int[] keys = sw.keys();
        int[] targets = sw.targetBlockIds();
        boolean sorted = true;
        for (int i = 1; i < keys.length; i++) {
            if (keys[i - 1] >= keys[i]) {
                sorted = false;
                break;
            }
        }
        if (!sorted) {
            final int[] unsortedKeys = keys;
            Integer[] order = new Integer[unsortedKeys.length];
            for (int i = 0; i < unsortedKeys.length; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Integer.compare(unsortedKeys[a], unsortedKeys[b]));
            int[] sk = new int[unsortedKeys.length];
            int[] st = new int[targets.length];
            for (int i = 0; i < unsortedKeys.length; i++) {
                sk[i] = unsortedKeys[order[i]];
                st[i] = targets[order[i]];
            }
            keys = sk;
            targets = st;
        }

        List<LoweredInst> prefix = new ArrayList<>(blk.instructions().subList(0, blk.instructions().size() - 1));
        Expr scrutLoad;
        if (sw.scrutinee() instanceof Expr.Load ld
                && ld.loc() instanceof StateLoc.Local loc
                && loc.type() == ValueType.INT
                && localTypes.containsKey(loc.id())) {
            scrutLoad = ld;
        } else {
            int localId = nextLocalId[0]++;
            localTypes.put(localId, ValueType.INT);
            StateLoc.Local scrutLoc = new StateLoc.Local(localId, ValueType.INT);
            prefix.add(new LoweredInst.WriteStateInst(scrutLoc, sw.scrutinee(), -1, false, sw.sourceLine()));
            scrutLoad = new Expr.Load(scrutLoc, ValueType.INT);
        }

        int[] inheritedNonProp = outNonProp.get(blockId);
        buildSwitchBinaryTree(
                blockId, prefix, scrutLoad, keys, targets, 0, keys.length,
                sw.defaultBlockId(), sw.sourceLine(), maxLeafKeys, inheritedNonProp, outBlocks, outNonProp);
    }

    private static void buildSwitchBinaryTree(
            int blockId,
            List<LoweredInst> prefixInsts,
            Expr scrutLoad,
            int[] keys,
            int[] targets,
            int lo,
            int hi,
            int defaultBlockId,
            int sourceLine,
            int maxLeafKeys,
            int[] inheritedNonProp,
            List<BasicBlock> outBlocks,
            Map<Integer, int[]> outNonProp
    ) {
        if (hi - lo <= maxLeafKeys) {
            prefixInsts.add(new LoweredInst.SwitchInst(
                    scrutLoad,
                    Arrays.copyOfRange(keys, lo, hi),
                    Arrays.copyOfRange(targets, lo, hi),
                    defaultBlockId,
                    sourceLine));
            outBlocks.set(blockId, new BasicBlock(blockId, prefixInsts));
            return;
        }
        int mid = lo + ((hi - lo) >>> 1);
        int pivot = keys[mid];
        int leftId = outBlocks.size();
        outBlocks.add(null);
        int rightId = outBlocks.size();
        outBlocks.add(null);
        if (inheritedNonProp != null) {
            outNonProp.put(leftId, inheritedNonProp);
            outNonProp.put(rightId, inheritedNonProp);
        }
        Expr cond = new Expr.Binary(Expr.BinaryOp.LT, scrutLoad, Expr.Const.ofInt(pivot), ValueType.BOOL);
        prefixInsts.add(new LoweredInst.CondBranch(cond, leftId, rightId, false, sourceLine));
        outBlocks.set(blockId, new BasicBlock(blockId, prefixInsts));

        buildSwitchBinaryTree(leftId, new ArrayList<>(1), scrutLoad, keys, targets, lo, mid,
                defaultBlockId, sourceLine, maxLeafKeys, inheritedNonProp, outBlocks, outNonProp);
        buildSwitchBinaryTree(rightId, new ArrayList<>(1), scrutLoad, keys, targets, mid, hi,
                defaultBlockId, sourceLine, maxLeafKeys, inheritedNonProp, outBlocks, outNonProp);
    }

    private static ChunkedCfg chunkOversizedBlocks(
            LoweredFunction lf, Map<Integer, int[]> nonPropByBlock, int maxBlockEst
    ) {
        List<BasicBlock> outBlocks = new ArrayList<>(lf.blocks());
        Map<Integer, int[]> outNonProp = new HashMap<>(nonPropByBlock);
        int origCount = outBlocks.size();
        boolean changed = false;

        for (int b = 0; b < origCount; b++) {
            if (b == lf.exitBlockId()) continue;
            BasicBlock blk = outBlocks.get(b);
            List<int[]> groups = atomicInstGroups(blk.instructions());
            if (groups.size() <= 1) continue;
            int totalEst = estimateBlockBytes(blk);
            if (totalEst <= maxBlockEst) continue;

            changed = true;
            List<List<LoweredInst>> pieces = new ArrayList<>();
            List<LoweredInst> cur = new ArrayList<>();
            int curEst = 0;
            for (int[] grp : groups) {
                int gEst = 0;
                for (int i = grp[0]; i < grp[1]; i++) gEst += estimateInstBytes(blk.instructions().get(i));
                if (!cur.isEmpty() && curEst + gEst > maxBlockEst) {
                    pieces.add(cur);
                    cur = new ArrayList<>();
                    curEst = 0;
                }
                for (int i = grp[0]; i < grp[1]; i++) cur.add(blk.instructions().get(i));
                curEst += gEst;
            }
            if (!cur.isEmpty()) pieces.add(cur);
            if (pieces.size() <= 1) continue;

            int[] inheritedNonProp = outNonProp.get(b);
            int[] ids = new int[pieces.size()];
            ids[0] = b;
            for (int p = 1; p < pieces.size(); p++) {
                ids[p] = outBlocks.size();
                outBlocks.add(null);
                if (inheritedNonProp != null) outNonProp.put(ids[p], inheritedNonProp);
            }
            for (int p = 0; p < pieces.size(); p++) {
                List<LoweredInst> insts = pieces.get(p);
                if (p + 1 < pieces.size()) {
                    int line = insts.isEmpty() ? 0 : insts.get(insts.size() - 1).sourceLine();
                    insts.add(new LoweredInst.Jump(ids[p + 1], line));
                }
                outBlocks.set(ids[p], new BasicBlock(ids[p], insts));
            }
        }

        if (!changed) return new ChunkedCfg(lf, outNonProp);
        LoweredFunction rebuilt = new LoweredFunction(
                lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), lf.localTypes(), lf.ctxSaveSlotCount(),
                lf.forkLoopCount(), lf.loopCount(), lf.liveInCtxMask(),
                lf.exitBlockId(), outBlocks, lf.rawTemplateLines(), lf.containsOpaqueBarrier());
        return new ChunkedCfg(rebuilt, outNonProp);
    }

    private static boolean canSplitBlock(BasicBlock blk) {
        List<LoweredInst> insts = blk.instructions();
        List<int[]> groups = atomicInstGroups(insts);
        if (groups.size() < 2) {
            return insts.size() == 1
                    && insts.get(0) instanceof LoweredInst.SwitchInst sw
                    && sw.keys().length > 2;
        }
        // Splitting [singleGroup, Jump(target)] produces [singleGroup, Jump(cont)] + [Jump(target)],
        // making zero bytecode reduction and spinning the outer split loop indefinitely!
        if (groups.size() == 2) {
            int[] tail = groups.get(1);
            if (tail[1] - tail[0] == 1 && insts.get(tail[0]) instanceof LoweredInst.Jump) {
                return false;
            }
        }
        return true;
    }

    private static ChunkedCfg splitBlocksInHalf(ChunkedCfg chunked, List<Integer> blockIds) {
        LoweredFunction lf = chunked.lf;
        List<BasicBlock> blocks = new ArrayList<>(lf.blocks());
        Map<Integer, int[]> nonProp = new HashMap<>(chunked.nonPropByBlock);
        Map<Integer, ValueType> localTypes = new LinkedHashMap<>(lf.localTypes());
        int[] nextLocalId = { nextFreeLocalId(localTypes) };
        boolean changed = false;

        for (int blockId : blockIds) {
            BasicBlock blk = blocks.get(blockId);
            List<LoweredInst> insts = blk.instructions();
            List<int[]> groups = atomicInstGroups(insts);
            if (groups.size() < 2) {
                if (insts.size() == 1 && insts.get(0) instanceof LoweredInst.SwitchInst sw
                        && sw.keys().length > 2) {
                    int halfCap = Math.max(2, sw.keys().length >>> 1);
                    rewriteOversizedSwitchBlock(blockId, blk, sw, halfCap, localTypes, nextLocalId, blocks, nonProp);
                    changed = true;
                }
                continue;
            }

            int midGroup = groups.size() >>> 1;
            int splitIdx = groups.get(midGroup)[0];
            int contId = blocks.size();

            List<LoweredInst> firstHalf = new ArrayList<>(insts.subList(0, splitIdx));
            int line = firstHalf.isEmpty() ? 0 : firstHalf.get(firstHalf.size() - 1).sourceLine();
            firstHalf.add(new LoweredInst.Jump(contId, line));
            List<LoweredInst> secondHalf = new ArrayList<>(insts.subList(splitIdx, insts.size()));

            blocks.set(blockId, new BasicBlock(blockId, firstHalf));
            blocks.add(new BasicBlock(contId, secondHalf));
            if (nonProp.containsKey(blockId)) {
                nonProp.put(contId, nonProp.get(blockId));
            }
            changed = true;
        }
        if (!changed) return chunked;

        LoweredFunction rebuilt = new LoweredFunction(
                lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), localTypes, lf.ctxSaveSlotCount(),
                lf.forkLoopCount(), lf.loopCount(), lf.liveInCtxMask(),
                lf.exitBlockId(), blocks, lf.rawTemplateLines(), lf.containsOpaqueBarrier());
        return new ChunkedCfg(rebuilt, nonProp);
    }

    /**
     * Groups instructions into atomic spans so we never split inside a Stage 3B Shadow Spill Frame
     * window ({@code [SlotFlush*] -> [CtxMaterialize?] -> barrierInst -> [SlotLoad*]}) or between an
     * {@code OPAQUE_ACTION}/{@code MACRO_TEMPLATE_LINE} and its trailing {@code SlotLoad*}/{@code StoreCommit*}.
     */
    private static List<int[]> atomicInstGroups(List<LoweredInst> insts) {
        List<int[]> groups = new ArrayList<>();
        int i = 0;
        int n = insts.size();
        while (i < n) {
            ShadowSpillPolicy.BarrierWindow w = ShadowSpillPolicy.matchWindowAt(insts, i);
            if (w != null) {
                int end = w.endExclusive();
                if (insts.get(w.barrierIdx()) instanceof LoweredInst.IntrinsicInst ii
                        && McfBytecodeCompiler.mayTriggerOpaqueReturn(ii)) {
                    while (end < n && insts.get(end) instanceof LoweredInst.StoreCommit) {
                        end++;
                    }
                    if (ii.explicitReturnCheck() && end < n
                            && insts.get(end) instanceof LoweredInst.BranchIfCalleeReturned) {
                        end++;
                    }
                }
                groups.add(new int[]{w.startIdx(), end});
                i = end;
                continue;
            }
            int start = i;
            LoweredInst inst = insts.get(i++);
            if (inst instanceof LoweredInst.IntrinsicInst ii
                    && McfBytecodeCompiler.mayTriggerOpaqueReturn(ii)) {
                while (i < n && (insts.get(i) instanceof LoweredInst.SlotLoad
                        || insts.get(i) instanceof LoweredInst.StoreCommit)) {
                    i++;
                }
                if (ii.explicitReturnCheck() && i < n
                        && insts.get(i) instanceof LoweredInst.BranchIfCalleeReturned) {
                    i++;
                }
            }
            groups.add(new int[]{start, i});
        }
        return groups;
    }

    private static int[][] buildSuccessors(LoweredFunction lf, Map<Integer, int[]> nonPropMap) {
        int n = lf.blocks().size();
        int[][] succs = new int[n][];
        for (int b = 0; b < n; b++) {
            LinkedHashSet<Integer> set = new LinkedHashSet<>();
            for (LoweredInst inst : lf.blocks().get(b).instructions()) {
                if (inst instanceof LoweredInst.QuotaCheck qc) {
                    set.add(qc.bailoutBlockId());
                } else if (inst instanceof LoweredInst.CallInst ci) {
                    if (ci.bailoutBlockId() >= 0) set.add(ci.bailoutBlockId());
                } else if (inst instanceof LoweredInst.CondBranch cb) {
                    set.add(cb.trueBlockId());
                    set.add(cb.falseBlockId());
                } else if (inst instanceof LoweredInst.SwitchInst sw) {
                    set.add(sw.defaultBlockId());
                    for (int t : sw.targetBlockIds()) set.add(t);
                } else if (inst instanceof LoweredInst.Jump j) {
                    set.add(j.targetBlockId());
                } else if (inst instanceof LoweredInst.ForkLoopBegin flb) {
                    set.add(flb.bodyBlockId());
                    set.add(flb.emptyBlockId());
                    set.add(flb.exitBlockId());
                } else if (inst instanceof LoweredInst.ForkLoopNext fln) {
                    set.add(fln.bodyBlockId());
                    set.add(fln.exitBlockId());
                } else if (inst instanceof LoweredInst.BranchIfCalleeReturned br) {
                    set.add(br.returnedBlockId());
                    set.add(br.noReturnBlockId());
                } else if (inst instanceof LoweredInst.ReturnInst ri) {
                    set.add(ri.exitBlockId());
                    if (ri.nonPropLoopId() >= 0) set.add(ri.nonPropLoopExitBlockId());
                } else if (inst instanceof LoweredInst.IntrinsicInst ii
                        && !ii.explicitReturnCheck()
                        && McfBytecodeCompiler.mayTriggerOpaqueReturn(ii)) {
                    set.add(lf.exitBlockId());
                    int[] np = nonPropMap.get(b);
                    if (np != null) set.add(np[1]);
                }
            }
            int[] arr = new int[set.size()];
            int idx = 0;
            for (int t : set) arr[idx++] = t;
            succs[b] = arr;
        }
        return succs;
    }

    private static List<Integer> computeRpoNonExit(int blockCount, int exitId, int[][] succs) {
        boolean[] visited = new boolean[blockCount];
        List<Integer> postOrder = new ArrayList<>(blockCount);
        // Iterative DFS to avoid JVM stack overflow on deep CFGs!
        Deque<int[]> stack = new ArrayDeque<>();
        visited[0] = true;
        stack.push(new int[]{0, 0});
        while (!stack.isEmpty()) {
            int[] top = stack.peek();
            int b = top[0];
            int idx = top[1];
            int[] s = succs[b];
            if (idx < s.length) {
                top[1] = idx + 1;
                int next = s[idx];
                if (next >= 0 && next < blockCount && !visited[next]) {
                    visited[next] = true;
                    stack.push(new int[]{next, 0});
                }
            } else {
                stack.pop();
                if (b != exitId) postOrder.add(b);
            }
        }
        Collections.reverse(postOrder);
        return postOrder;
    }

    private record PartitionUnit(List<Integer> blocks, int est, int outerDepth, boolean isAtomicLoop) {}

    /**
     * Loop-aware RPO region partitioning:
     * <ul>
     *   <li>Keeps any natural loop whose estimated bytecode size is {@code <= 0.85 * splitBudgetBytes}
     *       atomic inside a single region (eliminating cross-region dispatcher hops on hot back-edges)</li>
     *   <li>When an oversized outer loop exceeds budget, keeps fitting inner loops atomic and prefers
     *       cutting at minimum loop nesting depth</li>
     * </ul>
     */
    private static List<List<Integer>> partitionRpoBlocksLoopAware(
            List<Integer> rpoNonExit,
            LoweredFunction lf,
            NaturalLoops naturalLoops,
            int splitBudgetBytes
    ) {
        int targetRegionEst = Math.max(250, (int) (splitBudgetBytes * 0.50));
        int atomicLoopMaxEst = Math.max(250, (int) (splitBudgetBytes * 0.85));
        int blockCount = lf.blocks().size();
        int exitId = lf.exitBlockId();

        int[] blockEst = new int[blockCount];
        for (int b : rpoNonExit) {
            blockEst[b] = estimateBlockBytes(lf.blocks().get(b));
        }

        // Precompute each natural loop's estimated size and map every block to its outermost fitting atomic loop
        NaturalLoops.NaturalLoop[] atomicLoopOf = new NaturalLoops.NaturalLoop[blockCount];
        if (!naturalLoops.isEmpty()) {
            Map<NaturalLoops.NaturalLoop, Integer> loopEst = new HashMap<>(naturalLoops.loops().size() * 2);
            for (NaturalLoops.NaturalLoop loop : naturalLoops.loops()) {
                int sum = 0;
                for (int b : loop.bodyBlocks()) {
                    if (b != exitId && b >= 0 && b < blockCount) {
                        sum += blockEst[b];
                    }
                }
                loopEst.put(loop, sum);
            }
            for (int b : rpoNonExit) {
                NaturalLoops.NaturalLoop cur = naturalLoops.innermostLoopOf(b);
                NaturalLoops.NaturalLoop bestAtomic = null;
                while (cur != null) {
                    if (loopEst.getOrDefault(cur, Integer.MAX_VALUE) <= atomicLoopMaxEst) {
                        bestAtomic = cur;
                    }
                    cur = cur.parent();
                }
                atomicLoopOf[b] = bestAtomic;
            }
        }

        // Pre-group blocks of each atomic loop in RPO order in O(N)
        Map<NaturalLoops.NaturalLoop, List<Integer>> atomicLoopBlocks = new HashMap<>();
        for (int b : rpoNonExit) {
            NaturalLoops.NaturalLoop al = atomicLoopOf[b];
            if (al != null) {
                atomicLoopBlocks.computeIfAbsent(al, k -> new ArrayList<>()).add(b);
            }
        }

        // Build linear sequence of atomic PartitionUnits preserving RPO order
        List<PartitionUnit> units = new ArrayList<>(rpoNonExit.size());
        Set<NaturalLoops.NaturalLoop> emittedLoops = new HashSet<>();
        for (int b : rpoNonExit) {
            NaturalLoops.NaturalLoop al = atomicLoopOf[b];
            if (al != null) {
                if (emittedLoops.add(al)) {
                    List<Integer> lbs = atomicLoopBlocks.get(al);
                    int sum = 0;
                    for (int x : lbs) sum += blockEst[x];
                    int outerDepth = Math.max(0, al.depth() - 1);
                    units.add(new PartitionUnit(lbs, sum, outerDepth, true));
                }
            } else {
                units.add(new PartitionUnit(List.of(b), blockEst[b], naturalLoops.loopDepthOf(b), false));
            }
        }

        // Pack PartitionUnits greedily into regions, respecting atomic loops & minimum-depth cut boundaries
        List<List<Integer>> regions = new ArrayList<>();
        List<PartitionUnit> curUnits = new ArrayList<>();
        int curEst = 0;
        for (PartitionUnit unit : units) {
            if (!curUnits.isEmpty() && curEst + unit.est > targetRegionEst) {
                if (unit.isAtomicLoop) {
                    // Flush prior blocks so the atomic loop starts fresh with full headroom below splitBudgetBytes
                    regions.add(flattenUnits(curUnits, 0, curUnits.size()));
                    curUnits.clear();
                    curEst = 0;
                } else if (unit.outerDepth > 0) {
                    // Inside an oversized loop: prefer cutting at minimum loop nesting depth in the second half of curUnits
                    int halfEst = curEst >>> 1;
                    int accEst = 0;
                    int bestCut = curUnits.size();
                    int bestDepth = unit.outerDepth;
                    for (int i = 0; i < curUnits.size(); i++) {
                        accEst += curUnits.get(i).est;
                        if (accEst >= halfEst && i + 1 < curUnits.size()) {
                            int boundaryDepth = Math.min(curUnits.get(i).outerDepth, curUnits.get(i + 1).outerDepth);
                            if (boundaryDepth < bestDepth) {
                                bestDepth = boundaryDepth;
                                bestCut = i + 1;
                            }
                        }
                    }
                    regions.add(flattenUnits(curUnits, 0, bestCut));
                    if (bestCut < curUnits.size()) {
                        List<PartitionUnit> tail = new ArrayList<>(curUnits.subList(bestCut, curUnits.size()));
                        curUnits = tail;
                        curEst = 0;
                        for (PartitionUnit tu : curUnits) curEst += tu.est;
                    } else {
                        curUnits.clear();
                        curEst = 0;
                    }
                } else {
                    regions.add(flattenUnits(curUnits, 0, curUnits.size()));
                    curUnits.clear();
                    curEst = 0;
                }
            }
            curUnits.add(unit);
            curEst += unit.est;
            if (unit.isAtomicLoop && curEst >= targetRegionEst) {
                regions.add(flattenUnits(curUnits, 0, curUnits.size()));
                curUnits.clear();
                curEst = 0;
            }
        }
        if (!curUnits.isEmpty()) {
            regions.add(flattenUnits(curUnits, 0, curUnits.size()));
        }
        return regions;
    }

    private static List<Integer> flattenUnits(List<PartitionUnit> units, int from, int to) {
        int total = 0;
        for (int i = from; i < to; i++) total += units.get(i).blocks.size();
        List<Integer> out = new ArrayList<>(total);
        for (int i = from; i < to; i++) out.addAll(units.get(i).blocks);
        return out;
    }

    /**
     * Chooses a bisection split index {@code cut} in {@code [1, region.size() - 1]} that minimizes
     * the maximum nesting depth of any natural loop split across the cut (0 = cuts outside all loops,
     * never splitting a hot inner loop when an outer or non-loop boundary is available), breaking ties
     * by proximity to the midpoint.
     */
    private static int chooseLoopAwareSplitIndex(List<Integer> region, NaturalLoops naturalLoops) {
        int m = region.size();
        int mid = m >>> 1;
        if (m <= 2 || naturalLoops.isEmpty()) {
            return mid;
        }
        int[] spanDepth = new int[m]; // spanDepth[cut] = max loop depth spanning across cut (1..m-1)
        Map<Integer, Integer> posInReg = new HashMap<>(m * 2);
        for (int i = 0; i < m; i++) {
            posInReg.put(region.get(i), i);
        }
        for (NaturalLoops.NaturalLoop loop : naturalLoops.loops()) {
            int first = Integer.MAX_VALUE;
            int last = -1;
            for (int b : loop.bodyBlocks()) {
                Integer p = posInReg.get(b);
                if (p != null) {
                    if (p < first) first = p;
                    if (p > last) last = p;
                }
            }
            if (first < last) {
                int d = loop.depth();
                for (int cut = first + 1; cut <= last; cut++) {
                    if (d > spanDepth[cut]) {
                        spanDepth[cut] = d;
                    }
                }
            }
        }
        int bestCut = mid;
        int bestDepth = spanDepth[mid];
        int bestDist = 0;
        for (int cut = 1; cut < m; cut++) {
            int d = spanDepth[cut];
            int dist = Math.abs(cut - mid);
            if (d < bestDepth || (d == bestDepth && dist < bestDist)) {
                bestDepth = d;
                bestDist = dist;
                bestCut = cut;
            }
        }
        return bestCut;
    }

    private static int estimateBlockBytes(BasicBlock blk) {
        int sum = 8;
        for (LoweredInst inst : blk.instructions()) {
            sum += estimateInstBytes(inst);
        }
        return sum;
    }

    private static int estimateInstBytes(LoweredInst inst) {
        if (inst instanceof LoweredInst.SlotLoad) return 32;
        if (inst instanceof LoweredInst.SlotFlush) return 32;
        if (inst instanceof LoweredInst.CtxSave || inst instanceof LoweredInst.CtxRestore) return 32;
        if (inst instanceof LoweredInst.CtxMaterialize) return 54;
        if (inst instanceof LoweredInst.QuotaCheck) return 24;
        if (inst instanceof LoweredInst.WriteStateInst ws) return 34 + estimateExprBytes(ws.value());
        if (inst instanceof LoweredInst.IntrinsicInst ii) {
            int argBytes = 0;
            for (Expr a : ii.args()) argBytes += estimateExprBytes(a);
            return 64 + argBytes;
        }
        if (inst instanceof LoweredInst.StoreCommit) return 42;
        if (inst instanceof LoweredInst.WriteLastResult wlr) {
            return 16 + estimateExprBytes(wlr.success()) + estimateExprBytes(wlr.result());
        }
        if (inst instanceof LoweredInst.CondBranch cb) return 32 + estimateExprBytes(cb.cond());
        if (inst instanceof LoweredInst.SwitchInst sw) return 32 + sw.keys().length * 10 + estimateExprBytes(sw.scrutinee());
        if (inst instanceof LoweredInst.ForkLoopBegin) return 76;
        if (inst instanceof LoweredInst.ForkLoopNext) return 58;
        if (inst instanceof LoweredInst.CallInst ci) return 84 + ci.args().size() * 24;
        if (inst instanceof LoweredInst.ReturnInst ri) return 34 + estimateExprBytes(ri.value());
        return 16;
    }

    private static int estimateExprBytes(Expr expr) {
        if (expr == null) return 0;
        if (expr instanceof Expr.Const) return 4;
        if (expr instanceof Expr.Load) return 14;
        if (expr instanceof Expr.HasState) return 22;
        if (expr instanceof Expr.MacroArg) return 12;
        if (expr instanceof Expr.Unary u) return 8 + estimateExprBytes(u.operand());
        if (expr instanceof Expr.Binary b) return 10 + estimateExprBytes(b.lhs()) + estimateExprBytes(b.rhs());
        if (expr instanceof Expr.InRange ir) return 20 + estimateExprBytes(ir.value());
        if (expr instanceof Expr.LocalDir ld) {
            return 56 + estimateExprBytes(ld.yaw()) + estimateExprBytes(ld.pitch())
                    + estimateExprBytes(ld.lx()) + estimateExprBytes(ld.ly()) + estimateExprBytes(ld.lz());
        }
        if (expr instanceof Expr.Query q) {
            int s = 26;
            for (Expr a : q.args()) s += estimateExprBytes(a);
            return s;
        }
        return 12;
    }

    // =========================================================================
    // 2. Standalone Oversized Predicate CFG Region Outlining (ADR-8, ZERO Spill!)
    // =========================================================================

    private record PredBlock(int id, Expr leaf, int trueTarget, int falseTarget) {}

    static PredicateBytecodeCompiler.CompiledPredicateArtifact compileOutlinedPredicate(
            RuntimeAbiSpec abi,
            String debugName,
            String className,
            String predicateDesc,
            Expr predicateExpr,
            int splitBudgetBytes,
            Function<String, Object> residualLeafDecoder
    ) {
        // Lower AND / OR / NOT boolean tree into flat short-circuiting CFG of PredBlocks
        List<PredBlock> blocks = new ArrayList<>();
        int entryBlockId = lowerPredicateToCfg(predicateExpr, PRED_TRUE_EXIT, PRED_FALSE_EXIT, blocks);

        if (entryBlockId < 0 || blocks.isEmpty()) {
            // Trivial constant predicate
            ConstPool.Builder pool = ConstPool.builder();
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            cw.visitSource("predicate/" + debugName, null);
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "test", predicateDesc, null, null);
            mv.visitCode();
            mv.visitInsn(entryBlockId == PRED_TRUE_EXIT ? ICONST_1 : ICONST_0);
            mv.visitInsn(IRETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            return new PredicateBytecodeCompiler.CompiledPredicateArtifact(
                    debugName, className, "test", bytes, pool.build(),
                    HiddenClassLoader.measureMethodBytecodeSizes(bytes));
        }

        // Compute RPO order from entryBlockId
        List<Integer> rpo = computePredRpo(blocks, entryBlockId);
        int targetRegionEst = Math.max(250, (int) (splitBudgetBytes * 0.55));
        List<List<Integer>> regions = new ArrayList<>();
        List<Integer> cur = new ArrayList<>();
        int curEst = 0;
        for (int b : rpo) {
            int est = 16 + estimateExprBytes(blocks.get(b).leaf());
            if (!cur.isEmpty() && curEst + est > targetRegionEst) {
                regions.add(cur);
                cur = new ArrayList<>();
                curEst = 0;
            }
            cur.add(b);
            curEst += est;
        }
        if (!cur.isEmpty()) regions.add(cur);

        String regionDesc = predicateDesc.substring(0, predicateDesc.length() - 2) + "I)I";
        boolean useIndexedConstPool = false;

        for (int refine = 0; refine < 64; refine++) {
            try {
                EmitResult probe = emitOutlinedPredicateClass(
                        abi, debugName, className, predicateDesc, regionDesc,
                        blocks, entryBlockId, regions, residualLeafDecoder, splitBudgetBytes,
                        /* computeFrames */ false, useIndexedConstPool);

                if (!useIndexedConstPool
                        && probe.pool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                    useIndexedConstPool = true;
                    continue;
                }

                boolean bisectedAny = false;
                for (int r = regions.size() - 1; r >= 0; r--) {
                    int sz = probe.sizes.getOrDefault("pred$r" + r, 0);
                    List<Integer> reg = regions.get(r);
                    if (sz > splitBudgetBytes && reg.size() > 1) {
                        int mid = reg.size() >>> 1;
                        regions.set(r, new ArrayList<>(reg.subList(0, mid)));
                        regions.add(r + 1, new ArrayList<>(reg.subList(mid, reg.size())));
                        bisectedAny = true;
                    }
                }
                if (!bisectedAny) {
                    EmitResult finalRes = emitOutlinedPredicateClass(
                            abi, debugName, className, predicateDesc, regionDesc,
                            blocks, entryBlockId, regions, residualLeafDecoder, splitBudgetBytes,
                            /* computeFrames */ true, useIndexedConstPool);
                    return new PredicateBytecodeCompiler.CompiledPredicateArtifact(
                            debugName, className, "test", finalRes.bytes, finalRes.pool, finalRes.sizes);
                }
            } catch (MethodTooLargeException tooLarge) {
                boolean bisected = false;
                for (int r = regions.size() - 1; r >= 0; r--) {
                    List<Integer> reg = regions.get(r);
                    if (reg.size() > 1) {
                        int mid = reg.size() >>> 1;
                        regions.set(r, new ArrayList<>(reg.subList(0, mid)));
                        regions.add(r + 1, new ArrayList<>(reg.subList(mid, reg.size())));
                        bisected = true;
                    }
                }
                if (!bisected) throw tooLarge;
            }
        }
        throw new IllegalStateException("CfgMethodOutliner failed to outline predicate " + debugName);
    }

    private record PredLowerFrame(Expr lhs, int altTarget, boolean isAnd) {}

    private static int lowerPredicateToCfg(Expr expr, int onTrue, int onFalse, List<PredBlock> blocks) {
        Deque<PredLowerFrame> stack = new ArrayDeque<>();
        Expr curExpr = expr;
        int curTrue = onTrue;
        int curFalse = onFalse;

        while (true) {
            // Tail-strip NOT and descend right-hand side of AND/OR iteratively (zero JVM stack recursion!)
            int result;
            while (true) {
                if (curExpr instanceof Expr.Const con) {
                    result = con.asBool() ? curTrue : curFalse;
                    break;
                }
                if (curExpr instanceof Expr.Unary u && u.op() == Expr.UnaryOp.NOT) {
                    int tmp = curTrue;
                    curTrue = curFalse;
                    curFalse = tmp;
                    curExpr = u.operand();
                    continue;
                }
                if (curExpr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.AND) {
                    stack.push(new PredLowerFrame(b.lhs(), curFalse, true));
                    curExpr = b.rhs();
                    continue;
                }
                if (curExpr instanceof Expr.Binary b && b.op() == Expr.BinaryOp.OR) {
                    stack.push(new PredLowerFrame(b.lhs(), curTrue, false));
                    curExpr = b.rhs();
                    continue;
                }
                result = blocks.size();
                blocks.add(new PredBlock(result, curExpr, curTrue, curFalse));
                break;
            }
            if (stack.isEmpty()) {
                return result;
            }
            PredLowerFrame frame = stack.pop();
            curExpr = frame.lhs();
            if (frame.isAnd()) {
                curTrue = result;
                curFalse = frame.altTarget();
            } else {
                curTrue = frame.altTarget();
                curFalse = result;
            }
        }
    }

    private static List<Integer> computePredRpo(List<PredBlock> blocks, int entryId) {
        boolean[] vis = new boolean[blocks.size()];
        List<Integer> post = new ArrayList<>(blocks.size());
        Deque<int[]> stack = new ArrayDeque<>();
        vis[entryId] = true;
        stack.push(new int[]{entryId, 0});
        while (!stack.isEmpty()) {
            int[] top = stack.peek();
            int b = top[0];
            int step = top[1];
            PredBlock pb = blocks.get(b);
            if (step == 0) {
                top[1] = 1;
                if (pb.trueTarget() >= 0 && !vis[pb.trueTarget()]) {
                    vis[pb.trueTarget()] = true;
                    stack.push(new int[]{pb.trueTarget(), 0});
                }
            } else if (step == 1) {
                top[1] = 2;
                if (pb.falseTarget() >= 0 && !vis[pb.falseTarget()]) {
                    vis[pb.falseTarget()] = true;
                    stack.push(new int[]{pb.falseTarget(), 0});
                }
            } else {
                stack.pop();
                post.add(b);
            }
        }
        Collections.reverse(post);
        return post;
    }

    private static EmitResult emitOutlinedPredicateClass(
            RuntimeAbiSpec abi,
            String debugName,
            String className,
            String predicateDesc,
            String regionDesc,
            List<PredBlock> blocks,
            int entryBlockId,
            List<List<Integer>> regions,
            Function<String, Object> residualLeafDecoder,
            int splitBudgetBytes,
            boolean computeFrames,
            boolean useIndexedConstPool
    ) {
        int[] blockToRegion = new int[blocks.size()];
        Arrays.fill(blockToRegion, -1);
        for (int r = 0; r < regions.size(); r++) {
            for (int b : regions.get(r)) blockToRegion[b] = r;
        }

        List<Set<Integer>> entrySets = new ArrayList<>(regions.size());
        for (int r = 0; r < regions.size(); r++) entrySets.add(new LinkedHashSet<>());
        entrySets.get(blockToRegion[entryBlockId]).add(entryBlockId);
        for (int r = 0; r < regions.size(); r++) {
            for (int b : regions.get(r)) {
                PredBlock pb = blocks.get(b);
                if (pb.trueTarget() >= 0 && blockToRegion[pb.trueTarget()] != r) {
                    entrySets.get(blockToRegion[pb.trueTarget()]).add(pb.trueTarget());
                }
                if (pb.falseTarget() >= 0 && blockToRegion[pb.falseTarget()] != r) {
                    entrySets.get(blockToRegion[pb.falseTarget()]).add(pb.falseTarget());
                }
            }
        }

        ConstPool.Builder pool = ConstPool.builder();
        ClassEmitState classState = new ClassEmitState(className, useIndexedConstPool);
        ClassWriter cw = computeFrames ? new SafeClassWriter() : new SafeClassWriter(0);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource("predicate/" + debugName, null);

        List<int[]> dispatchPairs = new ArrayList<>();
        for (int r = 0; r < regions.size(); r++) {
            List<Integer> entries = new ArrayList<>(entrySets.get(r));
            Collections.sort(entries);
            for (int e : entries) dispatchPairs.add(new int[]{e, r});

            emitPredicateRegionHelper(cw, abi, pool, classState, "pred$r" + r, regionDesc,
                    blocks, regions.get(r), entries, blockToRegion, r, residualLeafDecoder);
        }
        dispatchPairs.sort((a, b) -> Integer.compare(a[0], b[0]));

        // Hierarchical sub-dispatchers scaled to splitBudgetBytes
        int maxPredCases = Math.max(8, Math.min(80, (splitBudgetBytes - 200) / 30));
        List<String> subNames = new ArrayList<>();
        List<int[]> subRanges = new ArrayList<>();
        if (dispatchPairs.size() > maxPredCases) {
            int subIdx = 0;
            for (int i = 0; i < dispatchPairs.size(); i += maxPredCases) {
                int end = Math.min(dispatchPairs.size(), i + maxPredCases);
                List<int[]> slice = dispatchPairs.subList(i, end);
                String subName = "pred$d" + (subIdx++);
                emitPredSubDispatcher(cw, className, subName, regionDesc, slice);
                subNames.add(subName);
                subRanges.add(new int[]{slice.get(0)[0], slice.get(slice.size() - 1)[0]});
            }
        }

        // Emit entry test(...)Z dispatcher loop (ZERO allocations!)
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "test", predicateDesc, null, null);
        mv.visitCode();
        final int blockLocal = 9;
        ExprBytecodeEmitter.pushInt(mv, entryBlockId);
        mv.visitVarInsn(ISTORE, blockLocal);

        Label loopHead = new Label();
        Label doneLbl = new Label();
        Label retTrue = new Label();

        mv.visitLabel(loopHead);
        mv.visitVarInsn(ILOAD, blockLocal);
        mv.visitJumpInsn(IFLT, doneLbl);

        if (subNames.isEmpty()) {
            int[] keys = new int[dispatchPairs.size()];
            Label[] lbls = new Label[dispatchPairs.size()];
            for (int i = 0; i < dispatchPairs.size(); i++) {
                keys[i] = dispatchPairs.get(i)[0];
                lbls[i] = new Label();
            }
            mv.visitVarInsn(ILOAD, blockLocal);
            mv.visitLookupSwitchInsn(doneLbl, keys, lbls);
            for (int i = 0; i < dispatchPairs.size(); i++) {
                mv.visitLabel(lbls[i]);
                pushPredRegionArgs(mv, blockLocal);
                mv.visitMethodInsn(INVOKESTATIC, className, "pred$r" + dispatchPairs.get(i)[1], regionDesc, false);
                mv.visitVarInsn(ISTORE, blockLocal);
                mv.visitJumpInsn(GOTO, loopHead);
            }
        } else {
            emitPredBinarySubDispatch(mv, className, regionDesc, blockLocal,
                    subNames, subRanges, 0, subNames.size() - 1, doneLbl);
            mv.visitJumpInsn(GOTO, loopHead);
        }

        mv.visitLabel(doneLbl);
        mv.visitVarInsn(ILOAD, blockLocal);
        ExprBytecodeEmitter.pushInt(mv, PRED_TRUE_EXIT);
        mv.visitJumpInsn(IF_ICMPEQ, retTrue);
        mv.visitInsn(ICONST_0);
        mv.visitInsn(IRETURN);
        mv.visitLabel(retTrue);
        mv.visitInsn(ICONST_1);
        mv.visitInsn(IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        return new EmitResult(bytes, pool.build(), HiddenClassLoader.measureMethodBytecodeSizes(bytes));
    }

    private static void emitPredicateRegionHelper(
            ClassWriter cw, RuntimeAbiSpec abi, ConstPool.Builder pool, ClassEmitState classState,
            String methodName, String regionDesc,
            List<PredBlock> blocks, List<Integer> regionBlocks, List<Integer> entries,
            int[] blockToRegion, int regionIdx, Function<String, Object> residualLeafDecoder
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, methodName, regionDesc, null, null);
        mv.visitCode();
        final int entryBlockLocal = 9;
        final int scratchIntLocal = 10;
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, scratchIntLocal);

        Map<Integer, Label> internalLabels = new HashMap<>();
        Map<Integer, Label> externalLabels = new LinkedHashMap<>();
        for (int b : regionBlocks) internalLabels.put(b, new Label());
        for (int b : regionBlocks) {
            PredBlock pb = blocks.get(b);
            if (pb.trueTarget() < 0 || blockToRegion[pb.trueTarget()] != regionIdx) {
                externalLabels.computeIfAbsent(pb.trueTarget(), k -> new Label());
            }
            if (pb.falseTarget() < 0 || blockToRegion[pb.falseTarget()] != regionIdx) {
                externalLabels.computeIfAbsent(pb.falseTarget(), k -> new Label());
            }
        }

        if (entries.size() == 1) {
            if (entries.get(0) != regionBlocks.get(0)) {
                mv.visitJumpInsn(GOTO, internalLabels.get(entries.get(0)));
            }
        } else if (entries.size() > 1) {
            int[] keys = new int[entries.size()];
            Label[] lbls = new Label[entries.size()];
            for (int i = 0; i < entries.size(); i++) {
                keys[i] = entries.get(i);
                lbls[i] = internalLabels.get(keys[i]);
            }
            mv.visitVarInsn(ILOAD, entryBlockLocal);
            mv.visitLookupSwitchInsn(lbls[0], keys, lbls);
        }

        EmitTargetContext ctx = PredicateBytecodeCompiler.predicateEmitContext(
                mv, abi, pool, scratchIntLocal, residualLeafDecoder, classState);

        for (int b : regionBlocks) {
            PredBlock pb = blocks.get(b);
            mv.visitLabel(internalLabels.get(b));
            Label tLbl = internalLabels.containsKey(pb.trueTarget())
                    ? internalLabels.get(pb.trueTarget())
                    : externalLabels.get(pb.trueTarget());
            Label fLbl = internalLabels.containsKey(pb.falseTarget())
                    ? internalLabels.get(pb.falseTarget())
                    : externalLabels.get(pb.falseTarget());
            ExprBytecodeEmitter.emitBranchOnExpr(ctx, pb.leaf(), tLbl, fLbl);
        }

        for (var e : externalLabels.entrySet()) {
            mv.visitLabel(e.getValue());
            ExprBytecodeEmitter.pushInt(mv, e.getKey());
            mv.visitInsn(IRETURN);
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitPredSubDispatcher(
            ClassWriter cw, String className, String subName, String regionDesc, List<int[]> slice
    ) {
        MethodVisitor mv = cw.visitMethod(ACC_PRIVATE | ACC_STATIC, subName, regionDesc, null, null);
        mv.visitCode();
        final int blockLocal = 9;
        Label defLbl = new Label();
        int[] keys = new int[slice.size()];
        Label[] lbls = new Label[slice.size()];
        for (int i = 0; i < slice.size(); i++) {
            keys[i] = slice.get(i)[0];
            lbls[i] = new Label();
        }
        mv.visitVarInsn(ILOAD, blockLocal);
        mv.visitLookupSwitchInsn(defLbl, keys, lbls);
        for (int i = 0; i < slice.size(); i++) {
            mv.visitLabel(lbls[i]);
            pushPredRegionArgs(mv, blockLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, "pred$r" + slice.get(i)[1], regionDesc, false);
            mv.visitInsn(IRETURN);
        }
        mv.visitLabel(defLbl);
        ExprBytecodeEmitter.pushInt(mv, PRED_FALSE_EXIT);
        mv.visitInsn(IRETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static void emitPredBinarySubDispatch(
            MethodVisitor mv, String className, String regionDesc, int blockLocal,
            List<String> subNames, List<int[]> subRanges, int lo, int hi, Label doneLbl
    ) {
        if (lo > hi) {
            mv.visitJumpInsn(GOTO, doneLbl);
            return;
        }
        if (lo == hi) {
            pushPredRegionArgs(mv, blockLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, subNames.get(lo), regionDesc, false);
            mv.visitVarInsn(ISTORE, blockLocal);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int splitKey = subRanges.get(mid)[1];
        Label rightLbl = new Label();
        Label afterLbl = new Label();
        mv.visitVarInsn(ILOAD, blockLocal);
        ExprBytecodeEmitter.pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitPredBinarySubDispatch(mv, className, regionDesc, blockLocal, subNames, subRanges, lo, mid, doneLbl);
        mv.visitJumpInsn(GOTO, afterLbl);
        mv.visitLabel(rightLbl);
        emitPredBinarySubDispatch(mv, className, regionDesc, blockLocal, subNames, subRanges, mid + 1, hi, doneLbl);
        mv.visitLabel(afterLbl);
    }

    private static void pushPredRegionArgs(MethodVisitor mv, int blockLocal) {
        mv.visitVarInsn(ALOAD, 0);
        mv.visitVarInsn(ALOAD, 1);
        mv.visitVarInsn(ALOAD, 2);
        mv.visitVarInsn(DLOAD, 3);
        mv.visitVarInsn(DLOAD, 5);
        mv.visitVarInsn(DLOAD, 7);
        mv.visitVarInsn(ILOAD, blockLocal);
    }
}
