package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.ExprFolder;
import com.mcfjit.ir.analysis.RegionFlowUtils;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgSsaOptimizer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.Mem2RegAndDsePass;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.mcfjit.jit.codegen.McfBytecodeCompiler.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Legacy Layer-1 structured AST splitters (oversized {@code Switch} binary range dispatch,
 * oversized {@code Loop} step partitioning, and straight-line replayable chunk splitting)
 * extracted out of {@link McfBytecodeCompiler} to keep the core bytecode emitter focused and
 * cleanly separated from the primary Layer-2 {@link CfgMethodOutliner}.
 */
final class LegacyIrSplitter {

    private final McfBytecodeCompiler compiler;
    private final RuntimeAbiSpec abi;
    private final int splitBudgetBytes;

    LegacyIrSplitter(McfBytecodeCompiler compiler) {
        this.compiler = compiler;
        this.abi = compiler.abi();
        this.splitBudgetBytes = compiler.splitBudgetBytes();
    }

    record SwitchWrapper(Expr guard, boolean guardCountsQuota, IrOp.Switch sw, int guardLine) {}

    static SwitchWrapper extractSwitchWrapper(IrOp root) {
        if (root instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
            return new SwitchWrapper(null, false, sw, sw.sourceLine());
        }
        if (root instanceof IrOp.If g && g.elseBody().isEmpty() && g.thenBody().ops().size() == 1) {
            IrOp inner = g.thenBody().ops().get(0);
            if (inner instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                return new SwitchWrapper(g.cond(), g.countsQuota(), sw, g.sourceLine());
            }
            if (inner instanceof IrOp.If g2 && g2.elseBody().isEmpty() && g2.thenBody().ops().size() == 1
                    && !g2.countsQuota()
                    && g2.thenBody().ops().get(0) instanceof IrOp.Switch sw && sw.cases().size() >= 2) {
                Expr combinedGuard = Expr.and(g.cond(), g2.cond());
                return new SwitchWrapper(combinedGuard, g.countsQuota(), sw, g.sourceLine());
            }
        }
        return null;
    }

    // ---- Generic Oversized Switch Range-Partitioned Binary Dispatch ----

    CompiledArtifact compileSplitSwitch(
            IrFunction fn,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        return compileSplitSwitch(fn, List.of(), swWrap, pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
    }

    private CompiledArtifact compileSplitSwitch(
            IrFunction fn,
            List<IrOp> prologueOps,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        boolean startIndexed = swWrap.sw().cases().size() > 1024;
        for (int pass = 0; pass < 2; pass++) {
            boolean indexed = startIndexed || pass == 1;
            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    McfBytecodeCompiler.entryInterfaces(isMacro));
            cw.visitSource(fn.sourceFile(), null);

            emitSplitSwitchIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "chunk$sw$",
                    methodDesc, isMacro, fn, prologueOps, swWrap, pack, lowerer, effects, liveness, snapshots,
                    resolver, sharedPool, classState);
            McfBytecodeCompiler.emitEntryBridges(cw, className, entryName, methodDesc, isMacro, compiler.abi());
            compiler.emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            if (!indexed && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private void emitSplitSwitchIntoClass(
            ClassWriter cw,
            int access,
            String className,
            String methodName,
            String helperPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            List<IrOp> prologueOps,
            SwitchWrapper swWrap,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool,
            ClassEmitState classState
    ) {
        IrOp.Switch sw = swWrap.sw();
        List<IrOp.SwitchCase> sortedCases = new ArrayList<>(sw.cases());
        sortedCases.sort(Comparator.comparingInt(IrOp.SwitchCase::key));

        int maxLoc = findMaxLocalIdOp(sw);
        for (IrOp p : prologueOps) maxLoc = Math.max(maxLoc, findMaxLocalIdOp(p));
        int scrutParamLocalId = maxLoc + 1;
        int matchedFlagLocalId = maxLoc + 2;

        List<List<IrOp.SwitchCase>> buckets = new ArrayList<>();
        int initSize = Math.max(1, Math.min(48, sortedCases.size() / 2));
        for (int i = 0; i < sortedCases.size(); i += initSize) {
            buckets.add(sortedCases.subList(i, Math.min(sortedCases.size(), i + initSize)));
        }

        String bucketDesc = methodDesc.substring(0, methodDesc.length() - 2) + "I)Z";
        AnalysisManager syntheticAm = new AnalysisManager();
        List<LoweredFunction> loweredBuckets = new ArrayList<>();
        List<Set<Integer>> bucketNonPropIds = new ArrayList<>();
        List<int[]> bucketRanges = new ArrayList<>();
        for (int b = 0; b < buckets.size(); b++) {
            List<IrOp.SwitchCase> slice = buckets.get(b);
            LoweredFunction lf = lowerSwitchBucket(fn, prologueOps, sw.sourceLine(), slice,
                    scrutParamLocalId, matchedFlagLocalId, pack, lowerer, effects, liveness, snapshots, syntheticAm);
            if (slice.size() > 1) {
                boolean oversized;
                try {
                    int sz = probeHelperBytecodeSize(bucketDesc, isMacro, lf, resolver,
                            scrutParamLocalId, matchedFlagLocalId, classState.useIndexedConstPool);
                    oversized = sz > splitBudgetBytes;
                } catch (MethodTooLargeException tooLarge) {
                    oversized = true;
                }
                if (oversized) {
                    int mid = slice.size() / 2;
                    buckets.set(b, slice.subList(0, mid));
                    buckets.add(b + 1, slice.subList(mid, slice.size()));
                    b--;
                    continue;
                }
            }
            loweredBuckets.add(lf);
            IrOp.Switch sliceSw = new IrOp.Switch(Expr.ZERO_INT, slice, Region.EMPTY, sw.sourceLine());
            bucketNonPropIds.add(collectNonPropLoopIds(Region.of(sliceSw)));
            bucketRanges.add(new int[]{slice.get(0).key(), slice.get(slice.size() - 1).key()});
        }

        List<String> bucketNames = new ArrayList<>(loweredBuckets.size());
        for (int i = 0; i < loweredBuckets.size(); i++) {
            String name = helperPrefix + i;
            LoweredFunction blf = loweredBuckets.get(i);
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, name, bucketDesc, isMacro, blf,
                    sharedPool, resolver, scrutParamLocalId, matchedFlagLocalId, false,
                    computeNonPropLoopsFromLowered(blf, bucketNonPropIds.get(i)), classState);
            bucketNames.add(name);
        }

        String defaultMethodName = null;
        if (!sw.defaultBody().isEmpty()) {
            defaultMethodName = helperPrefix + "default";
            List<IrOp> defOps = new ArrayList<>(prologueOps.size() + sw.defaultBody().ops().size());
            defOps.addAll(prologueOps);
            defOps.addAll(sw.defaultBody().ops());
            Region defRegion = new Region(defOps);
            LoweredFunction defLf = lowerer.lower(fn.withBody(defRegion), pack, effects, liveness, snapshots);
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, defaultMethodName, methodDesc, isMacro, defLf,
                    sharedPool, resolver, -1, -1, false,
                    computeNonPropLoopsFromLowered(defLf, collectNonPropLoopIds(defRegion)), classState);
        }

        Map<Integer, ValueType> dispLocals = new LinkedHashMap<>();
        boolean prologueModifiesCtx = false;
        for (IrOp p : prologueOps) {
            if (p instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Local l) dispLocals.put(l.id(), l.type());
                else if (ws.target() instanceof StateLoc.Ctx) prologueModifiesCtx = true;
            }
        }
        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), dispLocals, prologueModifiesCtx ? 1 : 0, 0, 0, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        LocalLayout layout = new LocalLayout(isMacro, dummyLf, -1, 0);
        int paramNamesCid = sharedPool.add(fn.params().stream().map(MacroParamSchema::name).toList());
        Label exitLbl = new Label();
        Label defaultLbl = defaultMethodName != null ? new Label() : exitLbl;
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, abi, dummyLf, layout, sharedPool, resolver,
                new Label[]{exitLbl}, isMacro, paramNamesCid, -1, false, Map.of(), classState);

        for (var e : layout.irLocals.entrySet()) {
            EmitTargetContext.LocalSlot info = e.getValue();
            switch (info.type()) {
                case INT, BOOL -> { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, info.jvmSlot()); }
                case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, info.jvmSlot()); }
                case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, info.jvmSlot()); }
                default -> { mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, info.jvmSlot()); }
            }
        }
        if (prologueModifiesCtx) {
            compiler.emitCtxSave(emitCtx, 0, StateLoc.CTX_ALL_MASK);
        }
        for (IrOp p : prologueOps) {
            if (p instanceof IrOp.WriteState ws) {
                compiler.emitWriteState(emitCtx, new LoweredInst.WriteStateInst(ws.target(), ws.value(), -1, false, ws.sourceLine()));
            }
        }

        if (swWrap.guard() != null) {
            if (lowerer.isStrictQuota() && swWrap.guardCountsQuota()) {
                compiler.emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, swWrap.guardLine()));
            }
            Label passLbl = new Label();
            ExprBytecodeEmitter.emitBranchOnExpr(emitCtx, swWrap.guard(), passLbl, exitLbl);
            mv.visitLabel(passLbl);
        }

        if (lowerer.isStrictQuota()) {
            compiler.emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(1, 0, true, false, sw.sourceLine()));
        }

        int valLocal = layout.scratchInt0;
        ExprBytecodeEmitter.emitExprAsInt(emitCtx, sw.scrutinee());
        mv.visitVarInsn(ISTORE, valLocal);

        if (prologueModifiesCtx) {
            compiler.emitCtxRestore(emitCtx, 0, StateLoc.CTX_ALL_MASK);
        }

        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges,
                0, bucketNames.size() - 1, defaultLbl, exitLbl);

        if (defaultMethodName != null) {
            mv.visitLabel(defaultLbl);
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, defaultMethodName, methodDesc, false);
        }

        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private static LoweredFunction lowerWithoutLayer2Opt(
            SemanticToCfgLowerer lowerer,
            IrFunction subFn,
            IrPack pack,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            AnalysisManager am
    ) {
        if (pack != null) {
            return lowerer.lowerOptimized(subFn, pack, am, CfgSsaOptimizer.Options.none());
        }
        return new SemanticToCfgLowerer(true, true, false, lowerer.isStrictQuota())
                .lower(subFn, null, effects, liveness, snapshots);
    }

    private LoweredFunction lowerSwitchBucket(
            IrFunction fn,
            List<IrOp> prologueOps,
            int sourceLine,
            List<IrOp.SwitchCase> slice,
            int scrutParamLocalId,
            int matchedFlagLocalId,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            AnalysisManager syntheticAm
    ) {
        StateLoc.Local scrutLoc = new StateLoc.Local(scrutParamLocalId, ValueType.INT);
        StateLoc.Local matchedLoc = new StateLoc.Local(matchedFlagLocalId, ValueType.BOOL);
        IrOp setMatched = new IrOp.WriteState(matchedLoc, Expr.TRUE, false, sourceLine);
        IrOp setUnmatched = new IrOp.WriteState(matchedLoc, Expr.FALSE, false, sourceLine);
        IrOp.Switch subSw = new IrOp.Switch(new Expr.Load(scrutLoc, ValueType.INT), slice, Region.of(setUnmatched), sourceLine);
        List<IrOp> bodyOps = new ArrayList<>(prologueOps.size() + 2);
        bodyOps.addAll(prologueOps);
        bodyOps.add(setMatched);
        bodyOps.add(subSw);
        // Disable Layer-2 DSE so synthetic matchedLoc writes (read only by ExitInst via returnIntIrLocal) are never deleted!
        LoweredFunction lf = lowerWithoutLayer2Opt(
                lowerer, fn.withBody(new Region(bodyOps)), pack, effects, liveness, snapshots, syntheticAm);
        return stripEntrySwitchQuota(lf);
    }

    private static LoweredFunction stripEntrySwitchQuota(LoweredFunction lf) {
        List<BasicBlock> blocks = lf.blocks();
        if (blocks.isEmpty()) return lf;
        BasicBlock entry = blocks.get(0);
        List<LoweredInst> insts = entry.instructions();
        int swIdx = -1;
        for (int i = insts.size() - 1; i >= 0; i--) {
            if (insts.get(i) instanceof LoweredInst.SwitchInst) {
                swIdx = i;
                break;
            }
        }
        if (swIdx <= 0 || !(insts.get(swIdx - 1) instanceof LoweredInst.QuotaCheck)) {
            return lf;
        }
        List<LoweredInst> trimmed = new ArrayList<>(insts.size() - 1);
        for (int i = 0; i < insts.size(); i++) {
            if (i != swIdx - 1) trimmed.add(insts.get(i));
        }
        List<BasicBlock> newBlocks = new ArrayList<>(blocks);
        newBlocks.set(0, new BasicBlock(entry.id(), trimmed));
        return new LoweredFunction(lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), lf.localTypes(), lf.ctxSaveSlotCount(), lf.forkLoopCount(),
                lf.loopCount(), lf.liveInCtxMask(), lf.exitBlockId(), newBlocks,
                lf.rawTemplateLines(), lf.containsOpaqueBarrier());
    }

    private int probeHelperBytecodeSize(
            String desc, boolean isMacro, LoweredFunction lf, CallSiteResolver resolver,
            int extraIntParamIrLocal, int returnIntIrLocal, boolean useIndexedConstPool
    ) {
        ConstPool.Builder pool = ConstPool.builder();
        String probeClassName = "com/mcfjit/jit/gen/Probe$Tmp";
        ClassEmitState classState = new ClassEmitState(probeClassName, useIndexedConstPool);
        ClassWriter cw = new SafeClassWriter(0);
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, probeClassName, null, "java/lang/Object", null);
        compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, "probe", desc, isMacro, lf, pool, resolver,
                extraIntParamIrLocal, returnIntIrLocal, false, Map.of(), classState);
        compiler.emitPendingClassHelpers(cw, classState);
        cw.visitEnd();
        return HiddenClassLoader.measureMethodBytecodeSizes(cw.toByteArray()).getOrDefault("probe", 0);
    }

    private static void emitBinaryBucketDispatch(
            MethodVisitor mv, String className, String bucketDesc, boolean isMacro, int valLocal,
            List<String> bucketNames, List<int[]> bucketRanges, int lo, int hi, Label defaultLbl, Label exitLbl
    ) {
        if (lo > hi) {
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }
        if (lo == hi) {
            int[] range = bucketRanges.get(lo);
            mv.visitVarInsn(ILOAD, valLocal);
            ExprBytecodeEmitter.pushInt(mv, range[0]);
            mv.visitJumpInsn(IF_ICMPLT, defaultLbl);
            mv.visitVarInsn(ILOAD, valLocal);
            ExprBytecodeEmitter.pushInt(mv, range[1]);
            mv.visitJumpInsn(IF_ICMPGT, defaultLbl);
            pushMethodParams(mv, isMacro);
            mv.visitVarInsn(ILOAD, valLocal);
            mv.visitMethodInsn(INVOKESTATIC, className, bucketNames.get(lo), bucketDesc, false);
            mv.visitJumpInsn(IFNE, exitLbl);
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int splitKey = bucketRanges.get(mid)[1];
        Label rightLbl = new Label();
        mv.visitVarInsn(ILOAD, valLocal);
        ExprBytecodeEmitter.pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges, lo, mid, defaultLbl, exitLbl);
        mv.visitLabel(rightLbl);
        emitBinaryBucketDispatch(mv, className, bucketDesc, isMacro, valLocal, bucketNames, bucketRanges, mid + 1, hi, defaultLbl, exitLbl);
    }

    // ---- Oversized Loop Body Splitting ----

    private record LoopStep(boolean isCtrlStep, List<IrOp> ops, boolean modifiesCtx) {}

    CompiledArtifact tryCompileSplitLoop(
            IrFunction fn,
            IrOp.Loop loop,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        List<IrOp> bodyOps = loop.body().ops();
        if (bodyOps.size() < 2) return null;
        List<LoopStep> steps = partitionLoopBody(bodyOps);
        if (steps == null || steps.size() < 2) return null;

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        for (boolean indexed : new boolean[]{false, true}) {
            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, indexed);
            ClassWriter cw = new SafeClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    McfBytecodeCompiler.entryInterfaces(isMacro));
            cw.visitSource(fn.sourceFile(), null);

            emitSplitLoopIntoClass(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, "loop$",
                    methodDesc, isMacro, fn, loop, steps, pack, lowerer, effects, liveness, snapshots,
                    resolver, sharedPool, classState);
            McfBytecodeCompiler.emitEntryBridges(cw, className, entryName, methodDesc, isMacro, compiler.abi());
            compiler.emitPendingClassHelpers(cw, classState);

            cw.visitEnd();
            if (!indexed && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                continue;
            }
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
        }
        throw new AssertionError("Unreachable");
    }

    private static List<LoopStep> partitionLoopBody(List<IrOp> bodyOps) {
        int n = bodyOps.size();
        // O(total AST) local data-dependency check:
        // Every split loop helper (`loop$seg$*` / `loop$ctrl$*`) initializes all IR locals to 0/null at entry,
        // so reject splitting if ANY op free-uses a local without defining it first inside that op
        // (covers cross-op dependencies, same-op loop-carried locals like `L0 = L0 + 1`, and read-only pre-loop locals).
        Set<Integer> scratch = new HashSet<>();
        for (int i = 0; i < n; i++) {
            scratch.clear();
            collectOpFreeUsedLocals(bodyOps.get(i), scratch);
            if (!scratch.isEmpty()) {
                return null;
            }
        }

        List<LoopStep> steps = new ArrayList<>();
        List<IrOp> curRun = new ArrayList<>();
        int curRunCtxMask = 0;
        for (IrOp op : bodyOps) {
            boolean hasCtrl = opContainsLoopControl(op);
            int modCtx = opMayModifyOutgoingCtxMask(op);
            if (hasCtrl) {
                if (!curRun.isEmpty()) {
                    steps.add(new LoopStep(false, List.copyOf(curRun), curRunCtxMask != 0));
                    curRun.clear();
                    curRunCtxMask = 0;
                }
                steps.add(new LoopStep(true, List.of(op), modCtx != 0 || opWritesAnyCtx(op)));
            } else {
                curRun.add(op);
                curRunCtxMask |= modCtx;
            }
        }
        if (!curRun.isEmpty()) {
            steps.add(new LoopStep(false, List.copyOf(curRun), curRunCtxMask != 0));
        }
        return steps;
    }

    private static boolean opContainsLoopControl(IrOp op) {
        if (op instanceof IrOp.LoopControl) return true;
        if (op instanceof IrOp.Loop) return false;
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) {
                if (opContainsLoopControl(c)) return true;
            }
        }
        return false;
    }

    private static boolean opWritesAnyCtx(IrOp op) {
        if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx) return true;
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) if (opWritesAnyCtx(c)) return true;
        }
        return false;
    }

    private void emitSplitLoopIntoClass(
            ClassWriter cw,
            int access,
            String className,
            String methodName,
            String helperPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            IrOp.Loop loop,
            List<LoopStep> steps,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool,
            ClassEmitState classState
    ) {
        String intRetDesc = methodDesc.substring(0, methodDesc.length() - 1) + "I";
        record EmittedStep(boolean isCtrl, List<String> chunkNames, boolean reloadCtx) {}
        List<EmittedStep> emitted = new ArrayList<>(steps.size());
        AnalysisManager syntheticAm = new AnalysisManager();
        int seq = 0;

        for (LoopStep step : steps) {
            if (!step.isCtrlStep()) {
                List<String> chunkNames = emitStraightLineChunksIntoClass(
                        cw, className, helperPrefix + "seg$" + (seq++) + "$",
                        methodDesc, isMacro, fn, step.ops(), step.modifiesCtx(),
                        pack, lowerer, effects, liveness, snapshots, resolver, sharedPool, classState);
                emitted.add(new EmittedStep(false, chunkNames, step.modifiesCtx()));
            } else {
                IrOp ctrlOp = step.ops().get(0);
                int ctrlLocalId = findMaxLocalIdOp(ctrlOp) + 1;
                StateLoc.Local ctrlLoc = new StateLoc.Local(ctrlLocalId, ValueType.INT);
                IrOp rewritten = rewriteLoopControlsToCode(ctrlOp, ctrlLoc);
                IrOp.Loop wrapperLoop = new IrOp.Loop(
                        Region.of(rewritten, new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, ctrlOp.sourceLine())),
                        1, true, ctrlOp.sourceLine());
                Region ctrlRegion = Region.of(
                        new IrOp.WriteState(ctrlLoc, Expr.ZERO_INT, false, ctrlOp.sourceLine()),
                        wrapperLoop);
                // Disable Layer-2 DSE/LICM so synthetic ctrlLoc writes and trailing Ctx writes (materialized on ExitInst) are never deleted!
                LoweredFunction ctrlLf = stripSyntheticLoopQuota(
                        lowerWithoutLayer2Opt(lowerer, fn.withBody(ctrlRegion), pack, effects, liveness, snapshots, syntheticAm));
                String ctrlName = helperPrefix + "ctrl$" + (seq++);
                compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, ctrlName, intRetDesc, isMacro, ctrlLf,
                        sharedPool, resolver, -1, ctrlLocalId, step.modifiesCtx(),
                        computeNonPropLoopsFromLowered(ctrlLf, collectNonPropLoopIds(ctrlRegion)), classState);
                emitted.add(new EmittedStep(true, List.of(ctrlName), step.modifiesCtx()));
            }
        }

        LoweredFunction dummyLf = new LoweredFunction(fn.id(), fn.kind(), fn.params(), fn.sourceFile(),
                List.of(), Map.of(), 0, 0, 1, StateLoc.CTX_ALL_MASK, 0, List.of(), List.of(), false);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        LocalLayout layout = new LocalLayout(isMacro, dummyLf, -1, 0);
        int iterFlagSlot = layout.loopIterFlag(0);
        int ctrlTmpSlot = layout.scratchInt0;
        String st = abi.execStateInternalName();

        Label headerLbl = new Label();
        Label afterLoopLbl = new Label();
        Label exitLbl = new Label();
        MethodEmitCtx emitCtx = new MethodEmitCtx(mv, abi, dummyLf, layout, sharedPool, resolver,
                new Label[]{exitLbl}, isMacro, 0, -1, false, Map.of(), classState);

        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, iterFlagSlot);

        mv.visitLabel(headerLbl);
        compiler.emitQuotaCheck(emitCtx, new LoweredInst.QuotaCheck(loop.quotaWeight(), 0, false, false, loop.sourceLine()));

        for (EmittedStep es : emitted) {
            if (!es.isCtrl()) {
                for (String cname : es.chunkNames()) {
                    pushMethodParams(mv, isMacro);
                    mv.visitMethodInsn(INVOKESTATIC, className, cname, methodDesc, false);
                    if (es.reloadCtx()) emitReloadCtxFromMaterialized(mv);
                    emitCheckLoopReturnAndQuota(mv, st, loop.propagateReturn(), iterFlagSlot, afterLoopLbl, exitLbl);
                }
            } else {
                pushMethodParams(mv, isMacro);
                mv.visitMethodInsn(INVOKESTATIC, className, es.chunkNames().get(0), intRetDesc, false);
                mv.visitVarInsn(ISTORE, ctrlTmpSlot);
                if (es.reloadCtx()) emitReloadCtxFromMaterialized(mv);
                emitCheckLoopReturnAndQuota(mv, st, loop.propagateReturn(), iterFlagSlot, afterLoopLbl, exitLbl);
                Label notContinue = new Label();
                mv.visitVarInsn(ILOAD, ctrlTmpSlot);
                mv.visitInsn(ICONST_1);
                mv.visitJumpInsn(IF_ICMPNE, notContinue);
                mv.visitInsn(ICONST_1);
                mv.visitVarInsn(ISTORE, iterFlagSlot);
                mv.visitJumpInsn(GOTO, headerLbl);
                mv.visitLabel(notContinue);
                mv.visitVarInsn(ILOAD, ctrlTmpSlot);
                mv.visitInsn(ICONST_2);
                mv.visitJumpInsn(IF_ICMPEQ, afterLoopLbl);
            }
        }
        mv.visitJumpInsn(GOTO, afterLoopLbl);

        mv.visitLabel(afterLoopLbl);
        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private List<String> emitStraightLineChunksIntoClass(
            ClassWriter cw,
            String className,
            String chunkPrefix,
            String methodDesc,
            boolean isMacro,
            IrFunction fn,
            List<IrOp> ops,
            boolean materializeOnExit,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            ConstPool.Builder sharedPool,
            ClassEmitState classState
    ) {
        int chunkOpsCount = Math.max(1, Math.min(80, Math.max(1, splitBudgetBytes / 60)));
        List<int[]> spans = new ArrayList<>();
        for (int i = 0; i < ops.size(); i += chunkOpsCount) {
            spans.add(new int[]{i, Math.min(ops.size(), i + chunkOpsCount)});
        }
        List<String> names = new ArrayList<>();
        AnalysisManager syntheticAm = materializeOnExit ? new AnalysisManager() : null;
        int idx = 0;
        for (int s = 0; s < spans.size(); s++) {
            int lo = spans.get(s)[0], hi = spans.get(s)[1];
            List<IrOp> slice = ops.subList(lo, hi);
            // When materializeOnExit=true, disable Layer-2 DSE so trailing StateLoc.Ctx writes (materialized at ExitInst) are preserved!
            LoweredFunction lf = materializeOnExit
                    ? lowerWithoutLayer2Opt(lowerer, fn.withBody(new Region(slice)), pack, effects, liveness, snapshots, syntheticAm)
                    : lowerer.lower(fn.withBody(new Region(slice)), pack, effects, liveness, snapshots);
            if (hi - lo > 1) {
                boolean oversized;
                try {
                    int sz = probeHelperBytecodeSize(methodDesc, isMacro, lf, resolver, -1, -1, classState.useIndexedConstPool);
                    oversized = sz > splitBudgetBytes;
                } catch (MethodTooLargeException tooLarge) {
                    oversized = true;
                }
                if (oversized) {
                    int mid = (lo + hi) >>> 1;
                    spans.set(s, new int[]{lo, mid});
                    spans.add(s + 1, new int[]{mid, hi});
                    s--;
                    continue;
                }
            }
            String name = chunkPrefix + (idx++);
            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, name, methodDesc, isMacro, lf,
                    sharedPool, resolver, -1, -1, materializeOnExit,
                    computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(new Region(slice))), classState);
            names.add(name);
        }
        int maxFanout = 80;
        int lvl = 0;
        while (names.size() > maxFanout && !materializeOnExit) {
            List<String> nextLevel = new ArrayList<>();
            for (int start = 0; start < names.size(); start += maxFanout) {
                int end = Math.min(names.size(), start + maxFanout);
                String groupName = chunkPrefix + "g" + lvl + "$" + (start / maxFanout);
                emitDispatcherMethod(cw, ACC_PRIVATE | ACC_STATIC, className, groupName, methodDesc, isMacro,
                        names.subList(start, end));
                nextLevel.add(groupName);
            }
            names = nextLevel;
            lvl++;
        }
        return names;
    }

    private static IrOp rewriteLoopControlsToCode(IrOp op, StateLoc.Local ctrlLoc) {
        if (op instanceof IrOp.Loop) return op;
        if (op instanceof IrOp.LoopControl lc) {
            int code = lc.kind() == IrOp.ControlKind.CONTINUE ? 1 : 2;
            return new IrOp.If(Expr.TRUE, Region.of(
                    new IrOp.WriteState(ctrlLoc, Expr.Const.ofInt(code), false, lc.sourceLine()),
                    new IrOp.LoopControl(IrOp.ControlKind.BREAK, lc.countsQuota(), lc.sourceLine())
            ), Region.EMPTY, false, lc.sourceLine());
        }
        return op.mapRegions(r -> {
            List<IrOp> out = new ArrayList<>(r.ops().size());
            for (IrOp child : r.ops()) out.add(rewriteLoopControlsToCode(child, ctrlLoc));
            return new Region(out);
        });
    }

    private void emitReloadCtxFromMaterialized(MethodVisitor mv) {
        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matX", "D"); mv.visitVarInsn(DSTORE, L_X);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matY", "D"); mv.visitVarInsn(DSTORE, L_Y);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matZ", "D"); mv.visitVarInsn(DSTORE, L_Z);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matYaw", "F"); mv.visitVarInsn(FSTORE, L_YAW);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matPitch", "F"); mv.visitVarInsn(FSTORE, L_PITCH);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matExecutor", "Ljava/lang/Object;");
        if (!abi.entityInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
        }
        mv.visitVarInsn(ASTORE, L_EXECUTOR);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matAnchor", "I"); mv.visitVarInsn(ISTORE, L_FLAGS);
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitFieldInsn(GETFIELD, st, "matLevel", "Ljava/lang/Object;");
        if (!abi.levelInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, abi.levelInternalName());
        }
        mv.visitVarInsn(ASTORE, L_LEVEL);
    }

    private static void emitCheckLoopReturnAndQuota(
            MethodVisitor mv, String st, boolean propagateReturn, int iterFlagSlot, Label afterLoopLbl, Label exitLbl
    ) {
        Label notReturned = new Label();
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
        mv.visitJumpInsn(IFEQ, notReturned);
        if (propagateReturn) {
            mv.visitJumpInsn(GOTO, exitLbl);
        } else {
            mv.visitVarInsn(ILOAD, iterFlagSlot);
            mv.visitJumpInsn(IFEQ, exitLbl);
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(GOTO, afterLoopLbl);
        }
        mv.visitLabel(notReturned);
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, exitLbl);
    }

    // ---- Live-Local-Safe Straight-Line Method Splitting ----

    private record SplitPlan(
            List<int[]> unitRanges,
            Map<Integer, Map<StateLoc, Expr>> symAtBoundary,
            Map<Integer, ValueType> localDefTypes,
            int maxLocalId
    ) {}

    private static final StateLoc.CtxSlot[] TRACKED_CTX_SLOTS = {
            StateLoc.CtxSlot.EXECUTOR, StateLoc.CtxSlot.X, StateLoc.CtxSlot.Y, StateLoc.CtxSlot.Z,
            StateLoc.CtxSlot.YAW, StateLoc.CtxSlot.PITCH, StateLoc.CtxSlot.DIM, StateLoc.CtxSlot.ANCHOR
    };

    @SuppressWarnings("unchecked")
    private static SplitPlan buildReplayableSplitPlan(List<IrOp> allOps, ContextLivenessAnalysis liveness) {
        int n = allOps.size();
        if (!hasAnyLocalOrCtx(allOps)) {
            List<int[]> trivialUnits = new ArrayList<>(n);
            for (int i = 0; i < n; i++) trivialUnits.add(new int[]{i, i + 1});
            return new SplitPlan(trivialUnits, null, Map.of(), 0);
        }

        Set<Integer>[] liveLocalsAt = new Set[n + 1];
        int[] liveCtxAt = new int[n + 1];
        liveLocalsAt[n] = Set.of();
        liveCtxAt[n] = 0;
        Set<Integer> scratchUsed = new HashSet<>(8);
        for (int i = n - 1; i >= 0; i--) {
            IrOp op = allOps.get(i);
            Set<Integer> prev = liveLocalsAt[i + 1];
            int killed = -1;
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                killed = l.id();
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                killed = intr.dstLocal();
            }
            scratchUsed.clear();
            collectOpFreeUsedLocals(op, scratchUsed);
            if (scratchUsed.isEmpty() && (killed < 0 || !prev.contains(killed))) {
                liveLocalsAt[i] = prev;
            } else {
                Set<Integer> liveL = new HashSet<>(prev.size() + scratchUsed.size() + 2);
                liveL.addAll(prev);
                if (killed >= 0) liveL.remove(killed);
                liveL.addAll(scratchUsed);
                liveLocalsAt[i] = liveL.isEmpty() ? Set.of() : liveL;
            }
            liveCtxAt[i] = liveness.transferOpFine(op, liveCtxAt[i + 1]);
        }

        Map<StateLoc, Expr> sym = new HashMap<>(16);
        for (StateLoc.CtxSlot s : TRACKED_CTX_SLOTS) {
            StateLoc.Ctx c = new StateLoc.Ctx(s);
            sym.put(c, new Expr.Load(c, s.valueType()));
        }
        Map<Integer, ValueType> localDefTypes = new HashMap<>();
        int maxLocalId = 0;

        List<int[]> unitRanges = new ArrayList<>();
        Map<Integer, Map<StateLoc, Expr>> symAtBoundary = new HashMap<>();
        Map<StateLoc, Expr> lastSavedSym = Map.of();
        int start = 0;

        for (int i = 0; i < n; i++) {
            IrOp op = allOps.get(i);
            maxLocalId = Math.max(maxLocalId, findMaxLocalIdOp(op));
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.Local l) {
                    localDefTypes.put(l.id(), l.type());
                    Expr folded = ExprFolder.foldExpr(substSymExpr(ws.value(), sym));
                    if (folded != null && replayExprCost(folded, 0) <= 16) sym.put(l, folded);
                    else sym.remove(l);
                } else if (ws.target() instanceof StateLoc.Ctx c) {
                    StateLoc.Ctx key = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CTX_ANCHOR : c;
                    Expr folded = ExprFolder.foldExpr(substSymExpr(ws.value(), sym));
                    if (folded != null && replayExprCost(folded, 0) <= 16) sym.put(key, folded);
                    else sym.remove(key);
                }
            } else if (op instanceof IrOp.Intrinsic intr) {
                if (intr.dstLocal() >= 0) {
                    localDefTypes.put(intr.dstLocal(), intr.desc().returnType());
                    sym.remove(new StateLoc.Local(intr.dstLocal(), intr.desc().returnType()));
                }
            } else if (op instanceof IrOp.ForEachEntity f) {
                Set<Integer> writtenLocals = new HashSet<>();
                collectAllWrittenLocals(f.body(), writtenLocals);
                if (!writtenLocals.isEmpty()) {
                    sym.entrySet().removeIf(e -> e.getKey() instanceof StateLoc.Local l && writtenLocals.contains(l.id()));
                }
            } else {
                Set<Integer> writtenLocals = new HashSet<>();
                int[] writtenFineCtx = new int[1];
                collectAllWrittenState(op, writtenLocals, writtenFineCtx);
                int invalidateCtx = opMayModifyOutgoingCtxMask(op);
                if (!writtenLocals.isEmpty() || invalidateCtx != 0) {
                    sym.entrySet().removeIf(e -> {
                        if (e.getKey() instanceof StateLoc.Local l) return writtenLocals.contains(l.id());
                        if (e.getKey() instanceof StateLoc.Ctx c) {
                            return (ContextLivenessAnalysis.slotBit(c.slot()) & invalidateCtx) != 0;
                        }
                        return false;
                    });
                }
            }

            int boundary = i + 1;
            Set<Integer> nextLive = liveLocalsAt[boundary];
            if (nextLive.isEmpty()) {
                sym.keySet().removeIf(k -> k instanceof StateLoc.Local);
            } else {
                sym.keySet().removeIf(k -> k instanceof StateLoc.Local l && !nextLive.contains(l.id()));
            }

            if (boundary < n) {
                boolean canSplit = true;
                for (int lid : nextLive) {
                    ValueType vt = localDefTypes.get(lid);
                    if (vt == null || !sym.containsKey(new StateLoc.Local(lid, vt))) {
                        canSplit = false;
                        break;
                    }
                }
                if (canSplit) {
                    int liveC = liveCtxAt[boundary];
                    for (StateLoc.CtxSlot s : TRACKED_CTX_SLOTS) {
                        if ((liveC & ContextLivenessAnalysis.slotBit(s)) != 0
                                && !sym.containsKey(new StateLoc.Ctx(s))) {
                            canSplit = false;
                            break;
                        }
                    }
                }
                if (canSplit) {
                    unitRanges.add(new int[]{start, boundary});
                    start = boundary;
                    if (!sym.equals(lastSavedSym)) {
                        lastSavedSym = Map.copyOf(sym);
                    }
                    symAtBoundary.put(boundary, lastSavedSym);
                }
            }
        }
        unitRanges.add(new int[]{start, n});
        return new SplitPlan(unitRanges, symAtBoundary, localDefTypes, maxLocalId);
    }

    private static List<IrOp> materializeChunkWithPrologue(
            List<IrOp> allOps, int startIdx, int endIdx, SplitPlan plan, ContextLivenessAnalysis liveness
    ) {
        List<IrOp> slice = allOps.subList(startIdx, endIdx);
        if (startIdx == 0 || plan.symAtBoundary() == null) {
            return slice;
        }
        Map<StateLoc, Expr> sym = plan.symAtBoundary().get(startIdx);
        if (sym == null) {
            return slice;
        }

        Set<Integer> chunkFreeLocals = new LinkedHashSet<>();
        for (int i = endIdx - 1; i >= startIdx; i--) {
            IrOp op = allOps.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                chunkFreeLocals.remove(l.id());
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                chunkFreeLocals.remove(intr.dstLocal());
            }
            collectOpFreeUsedLocals(op, chunkFreeLocals);
        }
        int chunkLiveCtx = liveness.fineLiveInRegion(new Region(slice), 0);

        List<StateLoc.Local> neededLocals = new ArrayList<>();
        for (int lid : chunkFreeLocals) {
            ValueType vt = plan.localDefTypes().get(lid);
            if (vt != null && sym.containsKey(new StateLoc.Local(lid, vt))) {
                neededLocals.add(new StateLoc.Local(lid, vt));
            }
        }
        List<StateLoc.Ctx> neededCtx = new ArrayList<>();
        for (StateLoc.CtxSlot s : TRACKED_CTX_SLOTS) {
            if ((chunkLiveCtx & ContextLivenessAnalysis.slotBit(s)) != 0) {
                StateLoc.Ctx c = new StateLoc.Ctx(s);
                Expr e = sym.get(c);
                if (e != null && !e.equals(new Expr.Load(c, s.valueType()))) {
                    neededCtx.add(c);
                }
            }
        }
        if (neededLocals.isEmpty() && neededCtx.isEmpty()) {
            return slice;
        }

        Set<StateLoc.Ctx> ctxWrites = new LinkedHashSet<>(neededCtx);
        Set<StateLoc.Ctx> clobberedReads = new LinkedHashSet<>();
        for (StateLoc.Local l : neededLocals) collectExprCtxReads(sym.get(l), ctxWrites, clobberedReads);
        for (StateLoc.Ctx c : neededCtx) collectExprCtxReads(sym.get(c), ctxWrites, clobberedReads);

        List<IrOp> out = new ArrayList<>(clobberedReads.size() + neededLocals.size() + neededCtx.size() + slice.size());
        Map<StateLoc, Expr> tmpMap = new HashMap<>();
        int nextTmp = plan.maxLocalId() + 1;
        for (StateLoc.Ctx c : clobberedReads) {
            StateLoc.Local tmp = new StateLoc.Local(nextTmp++, c.slot().valueType());
            out.add(new IrOp.WriteState(tmp, new Expr.Load(c, c.slot().valueType()), false, 0));
            tmpMap.put(c, new Expr.Load(tmp, tmp.type()));
        }
        for (StateLoc.Local l : neededLocals) {
            Expr rhs = tmpMap.isEmpty() ? sym.get(l) : substPartialExpr(sym.get(l), tmpMap);
            out.add(new IrOp.WriteState(l, rhs, false, 0));
        }
        for (StateLoc.Ctx c : neededCtx) {
            Expr rhs = tmpMap.isEmpty() ? sym.get(c) : substPartialExpr(sym.get(c), tmpMap);
            out.add(new IrOp.WriteState(c, rhs, false, 0));
        }
        out.addAll(slice);
        return out;
    }

    private static Expr substPartialExpr(Expr expr, Map<StateLoc, Expr> partial) {
        if (expr == null) return null;
        if (expr instanceof Expr.Load ld) {
            StateLoc key = (ld.loc() instanceof StateLoc.Ctx c && c.slot() == StateLoc.CtxSlot.FLAGS)
                    ? StateLoc.CTX_ANCHOR : ld.loc();
            Expr rep = partial.get(key);
            return rep != null ? rep : expr;
        }
        return expr.mapChildren(child -> substPartialExpr(child, partial));
    }

    private static Expr substSymExpr(Expr expr, Map<StateLoc, Expr> sym) {
        if (expr == null) return null;
        if (expr instanceof Expr.Load ld) {
            StateLoc key = (ld.loc() instanceof StateLoc.Ctx c && c.slot() == StateLoc.CtxSlot.FLAGS)
                    ? StateLoc.CTX_ANCHOR : ld.loc();
            return sym.get(key);
        }
        if (expr instanceof Expr.Const || expr instanceof Expr.MacroArg) return expr;
        if (expr instanceof Expr.Unary u) {
            Expr s = substSymExpr(u.operand(), sym);
            return s == null ? null : new Expr.Unary(u.op(), s, u.factor(), u.type());
        }
        if (expr instanceof Expr.Binary b) {
            Expr sl = substSymExpr(b.lhs(), sym);
            Expr sr = substSymExpr(b.rhs(), sym);
            return (sl == null || sr == null) ? null : new Expr.Binary(b.op(), sl, sr, b.type());
        }
        if (expr instanceof Expr.LocalDir ld) {
            Expr y = substSymExpr(ld.yaw(), sym), p = substSymExpr(ld.pitch(), sym);
            Expr lx = substSymExpr(ld.lx(), sym), ly = substSymExpr(ld.ly(), sym), lz = substSymExpr(ld.lz(), sym);
            return (y == null || p == null || lx == null || ly == null || lz == null)
                    ? null : new Expr.LocalDir(ld.axis(), y, p, lx, ly, lz);
        }
        return null;
    }

    private static int replayExprCost(Expr expr, int acc) {
        if (expr == null || acc > 16) return 100;
        if (expr instanceof Expr.Const || expr instanceof Expr.MacroArg) return acc + 1;
        if (expr instanceof Expr.Load ld) return ld.loc() instanceof StateLoc.Ctx ? acc + 1 : 100;
        if (expr instanceof Expr.Unary u) return replayExprCost(u.operand(), acc + 1);
        if (expr instanceof Expr.Binary b) return replayExprCost(b.rhs(), replayExprCost(b.lhs(), acc + 1));
        if (expr instanceof Expr.LocalDir ld) {
            return replayExprCost(ld.lz(), replayExprCost(ld.ly(),
                    replayExprCost(ld.lx(), replayExprCost(ld.pitch(), replayExprCost(ld.yaw(), acc + 1)))));
        }
        return 100;
    }

    private static void collectExprCtxReads(Expr expr, Set<StateLoc.Ctx> filter, Set<StateLoc.Ctx> out) {
        if (expr == null) return;
        if (expr instanceof Expr.Load ld) {
            if (ld.loc() instanceof StateLoc.Ctx c) {
                StateLoc.Ctx key = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CTX_ANCHOR : c;
                if (filter.contains(key)) out.add(key);
            }
        } else if (expr instanceof Expr.Unary u) {
            collectExprCtxReads(u.operand(), filter, out);
        } else if (expr instanceof Expr.Binary b) {
            collectExprCtxReads(b.lhs(), filter, out); collectExprCtxReads(b.rhs(), filter, out);
        } else if (expr instanceof Expr.LocalDir ld) {
            collectExprCtxReads(ld.yaw(), filter, out); collectExprCtxReads(ld.pitch(), filter, out);
            collectExprCtxReads(ld.lx(), filter, out); collectExprCtxReads(ld.ly(), filter, out);
            collectExprCtxReads(ld.lz(), filter, out);
        }
    }

    private static boolean hasAnyLocalOrCtx(List<IrOp> ops) {
        Set<Integer> scratch = new HashSet<>(4);
        for (IrOp op : ops) {
            if (opHasLocalOrCtx(op, scratch)) return true;
        }
        return false;
    }

    private static boolean opHasLocalOrCtx(IrOp op, Set<Integer> scratch) {
        if (op instanceof IrOp.WriteState ws) {
            if (ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx) return true;
        } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
            return true;
        }
        scratch.clear();
        collectOpFreeUsedLocals(op, scratch);
        if (!scratch.isEmpty()) return true;
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) {
                if (opHasLocalOrCtx(c, scratch)) return true;
            }
        }
        return false;
    }

    private static int opMayModifyOutgoingCtxMask(IrOp op) {
        if (op instanceof IrOp.WriteState ws) {
            return (ws.target() instanceof StateLoc.Ctx c) ? ContextLivenessAnalysis.slotBit(c.slot()) : 0;
        }
        if (op instanceof IrOp.If g) {
            return regionMayModifyOutgoingCtxMask(g.thenBody()) | regionMayModifyOutgoingCtxMask(g.elseBody());
        }
        if (op instanceof IrOp.Switch sw) {
            int mask = regionMayModifyOutgoingCtxMask(sw.defaultBody());
            for (IrOp.SwitchCase sc : sw.cases()) {
                mask |= regionMayModifyOutgoingCtxMask(sc.body());
            }
            return mask;
        }
        if (op instanceof IrOp.CaptureResult cr) return regionMayModifyOutgoingCtxMask(cr.body());
        if (op instanceof IrOp.Loop l) {
            int[] fineCtx = new int[1];
            collectAllWrittenState(l, new HashSet<>(), fineCtx);
            return fineCtx[0];
        }
        return 0;
    }

    private static int regionMayModifyOutgoingCtxMask(Region r) {
        if (r.isEmpty() || RegionFlowUtils.regionAlwaysTerminates(r)) return 0;
        int modifiedMask = 0;
        Map<StateLoc.CtxSlot, Integer> savedEntryLocal = null;
        for (IrOp op : r.ops()) {
            if (RegionFlowUtils.alwaysTerminates(op)) return 0;
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) {
                if (savedEntryLocal != null) {
                    int lid = l.id();
                    savedEntryLocal.values().removeIf(v -> v == lid);
                }
                if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Ctx c) {
                    StateLoc.CtxSlot slot = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CtxSlot.ANCHOR : c.slot();
                    if ((modifiedMask & ContextLivenessAnalysis.slotBit(slot)) == 0) {
                        if (savedEntryLocal == null) savedEntryLocal = new HashMap<>(4);
                        savedEntryLocal.putIfAbsent(slot, l.id());
                    }
                }
                continue;
            }
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Ctx c) {
                StateLoc.CtxSlot slot = c.slot() == StateLoc.CtxSlot.FLAGS ? StateLoc.CtxSlot.ANCHOR : c.slot();
                int bit = ContextLivenessAnalysis.slotBit(slot);
                if (savedEntryLocal != null
                        && ws.value() instanceof Expr.Load ld
                        && ld.loc() instanceof StateLoc.Local l
                        && Integer.valueOf(l.id()).equals(savedEntryLocal.get(slot))) {
                    modifiedMask &= ~bit;
                } else {
                    modifiedMask |= bit;
                }
                continue;
            }
            if (savedEntryLocal != null && !savedEntryLocal.isEmpty()) {
                Set<Integer> writtenLocals = new HashSet<>();
                collectAllWrittenState(op, writtenLocals, new int[1]);
                if (!writtenLocals.isEmpty()) {
                    savedEntryLocal.values().removeIf(writtenLocals::contains);
                }
            }
            modifiedMask |= opMayModifyOutgoingCtxMask(op);
        }
        return modifiedMask;
    }

    private static void collectAllWrittenLocals(Region r, Set<Integer> out) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) out.add(l.id());
            if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) out.add(intr.dstLocal());
            if (op instanceof IrOp.ForEachEntity f) out.add(f.elemLocal());
            for (Region child : op.childRegions()) collectAllWrittenLocals(child, out);
        }
    }

    private static void collectAllWrittenState(IrOp op, Set<Integer> locals, int[] fineCtx) {
        if (op instanceof IrOp.WriteState ws) {
            if (ws.target() instanceof StateLoc.Local l) locals.add(l.id());
            else if (ws.target() instanceof StateLoc.Ctx c) fineCtx[0] |= ContextLivenessAnalysis.slotBit(c.slot());
        } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
            locals.add(intr.dstLocal());
        } else if (op instanceof IrOp.ForEachEntity f) {
            locals.add(f.elemLocal());
            collectAllWrittenLocals(f.body(), locals);
            return;
        }
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) collectAllWrittenState(c, locals, fineCtx);
        }
    }

    private static int findMaxLocalIdOp(IrOp op) {
        int max = 0;
        if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) max = Math.max(max, l.id());
        if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) max = Math.max(max, intr.dstLocal());
        if (op instanceof IrOp.ForEachEntity f) max = Math.max(max, f.elemLocal());
        for (Region child : op.childRegions()) {
            for (IrOp c : child.ops()) max = Math.max(max, findMaxLocalIdOp(c));
        }
        return max;
    }

    private static void collectOpFreeUsedLocals(IrOp op, Set<Integer> out) {
        if (op instanceof IrOp.ForEachEntity f) {
            Set<Integer> bodyFree = new HashSet<>();
            collectRegionFreeUsedLocals(f.body(), bodyFree);
            bodyFree.remove(f.elemLocal());
            out.addAll(bodyFree);
        } else if (op instanceof IrOp.If g) {
            collectExprLocals(g.cond(), out);
            collectRegionFreeUsedLocals(g.thenBody(), out);
            collectRegionFreeUsedLocals(g.elseBody(), out);
        } else if (op instanceof IrOp.Switch sw) {
            collectExprLocals(sw.scrutinee(), out);
            for (IrOp.SwitchCase sc : sw.cases()) collectRegionFreeUsedLocals(sc.body(), out);
            collectRegionFreeUsedLocals(sw.defaultBody(), out);
        } else if (op instanceof IrOp.Loop l) {
            collectRegionFreeUsedLocals(l.body(), out);
        } else if (op instanceof IrOp.Return r) {
            if (r.value() != null) collectExprLocals(r.value(), out);
            if (r.isRunWrapper()) collectRegionFreeUsedLocals(r.runBody(), out);
        } else if (op instanceof IrOp.CaptureResult cr) {
            collectLocLocals(cr.sink(), out);
            collectRegionFreeUsedLocals(cr.body(), out);
        } else if (op instanceof IrOp.WriteState ws) {
            collectLocLocals(ws.target(), out); collectExprLocals(ws.value(), out);
        } else if (op instanceof IrOp.Call c) {
            for (Expr a : c.args()) collectExprLocals(a, out);
        } else if (op instanceof IrOp.Intrinsic intr) {
            for (Expr a : intr.args()) collectExprLocals(a, out);
        }
    }

    private static void collectRegionFreeUsedLocals(Region r, Set<Integer> out) {
        Set<Integer> live = new HashSet<>();
        List<IrOp> ops = r.ops();
        int effectiveLen = ops.size();
        for (int i = 0; i < ops.size(); i++) {
            if (RegionFlowUtils.alwaysTerminates(ops.get(i))) {
                effectiveLen = i + 1;
                break;
            }
        }
        for (int i = effectiveLen - 1; i >= 0; i--) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.Local l) live.remove(l.id());
            else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) live.remove(intr.dstLocal());
            collectOpFreeUsedLocals(op, live);
        }
        out.addAll(live);
    }

    private static List<IrOp> truncateAtTopLevelTerminator(List<IrOp> ops) {
        for (int i = 0; i < ops.size(); i++) {
            if (RegionFlowUtils.alwaysTerminates(ops.get(i))) {
                return (i + 1 < ops.size()) ? ops.subList(0, i + 1) : ops;
            }
        }
        return ops;
    }

    /**
     * Strips the synthetic fast-mode batched {@link LoweredInst.QuotaCheck} from the real loop
     * header block (found via the entry block's {@link LoweredInst.LoopMarkIter} + {@link LoweredInst.Jump},
     * NOT the exit block {@code blocks.get(1)}!).
     */
    static LoweredFunction stripSyntheticLoopQuota(LoweredFunction lf) {
        List<BasicBlock> blocks = lf.blocks();
        if (blocks.isEmpty()) return lf;

        // Locate the true loop header block jumped to after LoopMarkIter(0, true) in entry block 0
        int hdrBlockId = -1;
        List<LoweredInst> entryInsts = blocks.get(0).instructions();
        for (int i = 0; i + 1 < entryInsts.size(); i++) {
            if (entryInsts.get(i) instanceof LoweredInst.LoopMarkIter lm && lm.isFirstIter()
                    && entryInsts.get(i + 1) instanceof LoweredInst.Jump j) {
                hdrBlockId = j.targetBlockId();
                break;
            }
        }
        if (hdrBlockId < 0 || hdrBlockId >= blocks.size() || hdrBlockId == lf.exitBlockId()) {
            return lf;
        }
        BasicBlock hdr = blocks.get(hdrBlockId);
        List<LoweredInst> insts = hdr.instructions();
        if (insts.isEmpty() || !(insts.get(0) instanceof LoweredInst.QuotaCheck qc) || qc.strictOnly()) {
            return lf;
        }
        List<BasicBlock> newBlocks = new ArrayList<>(blocks);
        newBlocks.set(hdrBlockId, new BasicBlock(hdr.id(), insts.subList(1, insts.size())));
        return new LoweredFunction(lf.id(), lf.kind(), lf.params(), lf.sourceFile(),
                lf.promotedSlots(), lf.localTypes(), lf.ctxSaveSlotCount(), lf.forkLoopCount(),
                lf.loopCount(), lf.liveInCtxMask(), lf.exitBlockId(), newBlocks,
                lf.rawTemplateLines(), lf.containsOpaqueBarrier());
    }

    private record TrailingSwitch(List<IrOp> prologue, SwitchWrapper swWrap) {}

    private static TrailingSwitch extractTrailingSwitchUnit(List<IrOp> ops) {
        if (ops.isEmpty()) return null;
        SwitchWrapper swWrap = extractSwitchWrapper(ops.get(ops.size() - 1));
        if (swWrap == null) return null;
        List<IrOp> prologue = ops.subList(0, ops.size() - 1);
        for (IrOp p : prologue) {
            if (!(p instanceof IrOp.WriteState ws)
                    || !(ws.target() instanceof StateLoc.Local || ws.target() instanceof StateLoc.Ctx)) {
                return null;
            }
            if (replayExprCost(ws.value(), 0) >= 100) {
                return null;
            }
        }
        return new TrailingSwitch(prologue, swWrap);
    }

    private static boolean canSpecialSplitUnit(List<IrOp> chunkOps) {
        if (extractTrailingSwitchUnit(chunkOps) != null) return true;
        if (chunkOps.size() == 1 && chunkOps.get(0) instanceof IrOp.Loop loop) {
            List<LoopStep> steps = partitionLoopBody(loop.body().ops());
            return steps != null && steps.size() >= 2;
        }
        return false;
    }

    CompiledArtifact compileSplitFunction(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            SelectorAliasAnalysis.SnapshotAnalysis snapshots,
            CallSiteResolver resolver,
            LoweredFunction fullLowered,
            int estimatedTotalSize,
            Set<Integer> nonPropLoopIds
    ) {
        List<IrOp> allOps = truncateAtTopLevelTerminator(fn.body().ops());
        // Run whole-function Layer-1 Mem2Reg+DSE uniformly ONCE before splitting any oversized function
        // into chunks so cross-chunk score propagation & dead-store elimination fire before outlining barriers.
        if (pack != null && !allOps.isEmpty()) {
            var preSplitAm = new com.mcfjit.ir.analysis.AnalysisManager()
                    .prepopulate(pack, effects, liveness);
            IrPack preSplitPack = new com.mcfjit.ir.pass.Mem2RegAndDsePass(lowerer.isStrictQuota())
                    .runOnFunction(pack, fn.id(), preSplitAm);
            IrFunction preSplitFn = preSplitPack.function(fn.id());
            if (preSplitFn != null && preSplitFn != fn) {
                fn = preSplitFn;
                pack = preSplitPack;
                allOps = truncateAtTopLevelTerminator(fn.body().ops());
                effects = preSplitAm.effects(pack);
                liveness = preSplitAm.contextLiveness(pack);
                snapshots = preSplitAm.snapshots(pack);
                fullLowered = null;
                nonPropLoopIds = collectNonPropLoopIds(fn.body());
            }
        }
        SplitPlan plan = buildReplayableSplitPlan(allOps, liveness);
        List<int[]> units = plan.unitRanges();

        if (units.size() <= 1) {
            TrailingSwitch ts = extractTrailingSwitchUnit(allOps);
            if (ts != null) {
                try {
                    CompiledArtifact swArt = compileSplitSwitch(fn, ts.prologue(), ts.swWrap(), pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
                    if (compiler.allMethodsWithinBudget(swArt)) return swArt;
                } catch (MethodTooLargeException ignored) {}
            }
            if (allOps.size() == 1 && allOps.get(0) instanceof IrOp.Loop loop) {
                try {
                    CompiledArtifact splitLoop = tryCompileSplitLoop(fn, loop, pack, lowerer, effects, liveness, snapshots, resolver, fullLowered);
                    if (splitLoop != null && compiler.allMethodsWithinBudget(splitLoop)) return splitLoop;
                } catch (MethodTooLargeException ignored) {}
            }
            LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
            return compiler.compileLoweredWithNonProp(lf, resolver, computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
        }

        int targetChunks = Math.max(2, (int) Math.ceil((double) estimatedTotalSize / (splitBudgetBytes * 0.62)));
        int unitsPerChunk = Math.max(1, (int) Math.ceil((double) units.size() / targetChunks));

        List<int[]> chunkUnitSpans = new ArrayList<>();
        for (int i = 0; i < units.size(); i += unitsPerChunk) {
            chunkUnitSpans.add(new int[]{i, Math.min(units.size(), i + unitsPerChunk)});
        }

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        List<LoweredFunction> loweredChunks = new ArrayList<>(chunkUnitSpans.size());
        List<Boolean> specialSplit = new ArrayList<>(chunkUnitSpans.size());
        for (int c = 0; c < chunkUnitSpans.size(); c++) {
            loweredChunks.add(null);
            specialSplit.add(false);
        }

        boolean useIndexedConstPool = false;
        boolean finalPass = false;
        for (int attempt = 0; attempt < 20; attempt++) {
            for (int c = 0; c < chunkUnitSpans.size(); c++) {
                if (!specialSplit.get(c) && loweredChunks.get(c) == null) {
                    int uStart = chunkUnitSpans.get(c)[0];
                    int uEnd = chunkUnitSpans.get(c)[1];
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    IrFunction subFn = fn.withBody(new Region(chunkOps));
                    loweredChunks.set(c, lowerer.lower(subFn, pack, effects, liveness, snapshots));
                }
            }

            ConstPool.Builder sharedPool = ConstPool.builder();
            ClassEmitState classState = new ClassEmitState(className, useIndexedConstPool);
            ClassWriter cw = finalPass ? new SafeClassWriter() : new SafeClassWriter(0);
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    McfBytecodeCompiler.entryInterfaces(isMacro));
            cw.visitSource(fn.sourceFile(), null);

            List<String> currentLevelNames = new ArrayList<>(chunkUnitSpans.size());
            int oversizedIdx = -1;
            for (int i = 0; i < chunkUnitSpans.size(); i++) {
                String chunkName = "chunk$" + i;
                if (specialSplit.get(i)) {
                    try {
                        int uStart = chunkUnitSpans.get(i)[0];
                        int uEnd = chunkUnitSpans.get(i)[1];
                        int opStart = units.get(uStart)[0];
                        int opEnd = units.get(uEnd - 1)[1];
                        List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                        TrailingSwitch ts = extractTrailingSwitchUnit(chunkOps);
                        if (ts != null) {
                            emitSplitSwitchIntoClass(cw, ACC_PRIVATE | ACC_STATIC, className, chunkName, chunkName + "$sw$",
                                    methodDesc, isMacro, fn, ts.prologue(), ts.swWrap(), pack, lowerer, effects, liveness, snapshots,
                                    resolver, sharedPool, classState);
                        } else if (chunkOps.size() == 1 && chunkOps.get(0) instanceof IrOp.Loop loop) {
                            List<LoopStep> steps = partitionLoopBody(loop.body().ops());
                            if (steps != null && steps.size() >= 2) {
                                emitSplitLoopIntoClass(cw, ACC_PRIVATE | ACC_STATIC, className, chunkName, chunkName + "$loop$",
                                        methodDesc, isMacro, fn, loop, steps, pack, lowerer, effects, liveness, snapshots,
                                        resolver, sharedPool, classState);
                            } else {
                                LoweredFunction lf = loweredChunks.get(i) != null
                                        ? loweredChunks.get(i)
                                        : lowerer.lower(fn.withBody(new Region(chunkOps)), pack, effects, liveness, snapshots);
                                compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, chunkName, methodDesc, isMacro, lf,
                                        sharedPool, resolver, -1, -1, false,
                                        computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(new Region(chunkOps))), classState);
                            }
                        } else {
                            LoweredFunction lf = loweredChunks.get(i) != null
                                    ? loweredChunks.get(i)
                                    : lowerer.lower(fn.withBody(new Region(chunkOps)), pack, effects, liveness, snapshots);
                            compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, chunkName, methodDesc, isMacro, lf,
                                    sharedPool, resolver, -1, -1, false,
                                    computeNonPropLoopsFromLowered(lf, collectNonPropLoopIds(new Region(chunkOps))), classState);
                        }
                    } catch (MethodTooLargeException tooLarge) {
                        LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
                        return CfgMethodOutliner.compileOutlinedFunction(
                                compiler, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                                computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
                    }
                    currentLevelNames.add(chunkName);
                    continue;
                }
                try {
                    LoweredFunction chunkLf = loweredChunks.get(i);
                    int uStart = chunkUnitSpans.get(i)[0], uEnd = chunkUnitSpans.get(i)[1];
                    List<IrOp> chunkOps = allOps.subList(units.get(uStart)[0], units.get(uEnd - 1)[1]);
                    compiler.emitLoweredMethod(cw, ACC_PRIVATE | ACC_STATIC, chunkName, methodDesc, isMacro, chunkLf,
                            sharedPool, resolver, -1, -1, false,
                            computeNonPropLoopsFromLowered(chunkLf, collectNonPropLoopIds(new Region(chunkOps))), classState);
                } catch (MethodTooLargeException tooLarge) {
                    oversizedIdx = i;
                    break;
                }
                currentLevelNames.add(chunkName);
            }

            if (oversizedIdx >= 0) {
                finalPass = false;
                int uStart = chunkUnitSpans.get(oversizedIdx)[0];
                int uEnd = chunkUnitSpans.get(oversizedIdx)[1];
                if (uEnd - uStart > 1) {
                    int uMid = (uStart + uEnd) >>> 1;
                    chunkUnitSpans.set(oversizedIdx, new int[]{uStart, uMid});
                    chunkUnitSpans.add(oversizedIdx + 1, new int[]{uMid, uEnd});
                    loweredChunks.set(oversizedIdx, null);
                    loweredChunks.add(oversizedIdx + 1, null);
                    specialSplit.set(oversizedIdx, false);
                    specialSplit.add(oversizedIdx + 1, false);
                    continue;
                } else if (!specialSplit.get(oversizedIdx)) {
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    if (canSpecialSplitUnit(chunkOps)) {
                        specialSplit.set(oversizedIdx, true);
                        continue;
                    }
                }
                // Single unit exceeds JVM 64KB and cannot special-split -> fall back to generic CFG Region Outliner!
                LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
                return CfgMethodOutliner.compileOutlinedFunction(
                        compiler, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                        computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
            }

            int maxFanout = 80;
            int levelIdx = 0;
            while (currentLevelNames.size() > maxFanout) {
                List<String> nextLevel = new ArrayList<>();
                for (int start = 0; start < currentLevelNames.size(); start += maxFanout) {
                    int end = Math.min(currentLevelNames.size(), start + maxFanout);
                    String groupName = "group$" + levelIdx + "$" + (start / maxFanout);
                    emitDispatcherMethod(cw, ACC_PRIVATE | ACC_STATIC, className, groupName, methodDesc, isMacro,
                            currentLevelNames.subList(start, end));
                    nextLevel.add(groupName);
                }
                currentLevelNames = nextLevel;
                levelIdx++;
            }

            emitDispatcherMethod(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, methodDesc, isMacro, currentLevelNames);
            McfBytecodeCompiler.emitEntryBridges(cw, className, entryName, methodDesc, isMacro, compiler.abi());
            compiler.emitPendingClassHelpers(cw, classState);
            cw.visitEnd();

            byte[] bytes;
            try {
                bytes = cw.toByteArray();
            } catch (MethodTooLargeException tooLarge) {
                finalPass = false;
                boolean splitAny = false;
                for (int c = chunkUnitSpans.size() - 1; c >= 0; c--) {
                    int uStart = chunkUnitSpans.get(c)[0], uEnd = chunkUnitSpans.get(c)[1];
                    if (uEnd - uStart > 1) {
                        int uMid = (uStart + uEnd) >>> 1;
                        chunkUnitSpans.set(c, new int[]{uStart, uMid});
                        chunkUnitSpans.add(c + 1, new int[]{uMid, uEnd});
                        loweredChunks.set(c, null);
                        loweredChunks.add(c + 1, null);
                        specialSplit.set(c, false);
                        specialSplit.add(c + 1, false);
                        splitAny = true;
                    } else if (!specialSplit.get(c)) {
                        int opStart = units.get(uStart)[0];
                        int opEnd = units.get(uEnd - 1)[1];
                        List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                        if (canSpecialSplitUnit(chunkOps)) {
                            specialSplit.set(c, true);
                            splitAny = true;
                        }
                    }
                }
                if (splitAny) continue;
                LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
                return CfgMethodOutliner.compileOutlinedFunction(
                        compiler, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                        computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
            }

            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            if (!finalPass && !useIndexedConstPool
                    && sharedPool.size() > ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                useIndexedConstPool = true;
                continue;
            }
            if (finalPass) {
                return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
            }
            boolean splitAny = false;
            for (int c = chunkUnitSpans.size() - 1; c >= 0; c--) {
                if (specialSplit.get(c)) continue;
                int sz = sizes.getOrDefault("chunk$" + c, 0);
                int uStart = chunkUnitSpans.get(c)[0], uEnd = chunkUnitSpans.get(c)[1];
                if (sz > splitBudgetBytes && uEnd - uStart > 1) {
                    int pieces = Math.max(2, (int) Math.ceil((double) sz / (splitBudgetBytes * 0.65)));
                    int step = Math.max(1, (uEnd - uStart) / pieces);
                    chunkUnitSpans.remove(c);
                    loweredChunks.remove(c);
                    specialSplit.remove(c);
                    int ins = c;
                    for (int u = uStart; u < uEnd; u += step) {
                        chunkUnitSpans.add(ins, new int[]{u, Math.min(uEnd, u + step)});
                        loweredChunks.add(ins, null);
                        specialSplit.add(ins, false);
                        ins++;
                    }
                    splitAny = true;
                } else if (sz > splitBudgetBytes) {
                    int opStart = units.get(uStart)[0];
                    int opEnd = units.get(uEnd - 1)[1];
                    List<IrOp> chunkOps = materializeChunkWithPrologue(allOps, opStart, opEnd, plan, liveness);
                    if (canSpecialSplitUnit(chunkOps)) {
                        specialSplit.set(c, true);
                        splitAny = true;
                    }
                }
            }
            if (!splitAny) {
                finalPass = true;
            }
        }
        LoweredFunction lf = fullLowered != null ? fullLowered : lowerer.lower(fn, pack, effects, liveness, snapshots);
        return CfgMethodOutliner.compileOutlinedFunction(
                compiler, lf, resolver, className, entryName, isMacro, splitBudgetBytes,
                computeNonPropLoopsFromLowered(lf, nonPropLoopIds));
    }

    private void emitDispatcherMethod(
            ClassWriter cw, int access, String className, String methodName,
            String methodDesc, boolean isMacro, List<String> targets
    ) {
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        Label exitLbl = new Label();
        for (int i = 0; i < targets.size(); i++) {
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, targets.get(i), methodDesc, false);
            if (i + 1 < targets.size()) {
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "hasReturned", "Z");
                mv.visitJumpInsn(IFNE, exitLbl);
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingQuota", "I");
                mv.visitJumpInsn(IFLE, exitLbl);
            }
        }
        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

}
