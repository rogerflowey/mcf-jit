package com.mcfjit.jit.codegen;

import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.model.ScoreSlot;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/**
 * Per-method bytecode emission context and JVM local-variable slot layout shared between
 * {@link McfBytecodeCompiler}, {@link CfgMethodOutliner}, and {@link ExprBytecodeEmitter}.
 */
final class MethodEmitCtx implements EmitTargetContext {
    final MethodVisitor mv;
    final RuntimeAbiSpec abi;
    final LoweredFunction lf;
    final LocalLayout layout;
    final ConstPool.Builder pool;
    final CallSiteResolver resolver;
    final Label[] blockLabels;
    final boolean isMacro;
    final int paramNamesConstId;
    final int returnIntIrLocal;
    final boolean materializeCtxOnExit;
    final Map<Integer, int[]> nonPropLoopByBlock;
    final ClassEmitState classState;
    final EmitTargetContext.LocalSlot[] unboxedMacroArgs;
    final boolean needsLazyMacroArray;
    final String boxHelperDesc;
    final boolean writeBackLastResultOnExit;
    final boolean hasDeferredPromotedReset;
    final Map<ResourceId, String> intraClusterTargets;

    MethodEmitCtx(MethodVisitor mv, RuntimeAbiSpec abi, LoweredFunction lf, LocalLayout layout,
                  ConstPool.Builder pool, CallSiteResolver resolver, Label[] blockLabels,
                  boolean isMacro, int paramNamesConstId, int returnIntIrLocal,
                  boolean materializeCtxOnExit, Map<Integer, int[]> nonPropLoopByBlock,
                  ClassEmitState classState) {
        this(mv, abi, lf, layout, pool, resolver, blockLabels, isMacro, paramNamesConstId,
                returnIntIrLocal, materializeCtxOnExit, nonPropLoopByBlock, classState, null, false, null, false, null);
    }

    MethodEmitCtx(MethodVisitor mv, RuntimeAbiSpec abi, LoweredFunction lf, LocalLayout layout,
                  ConstPool.Builder pool, CallSiteResolver resolver, Label[] blockLabels,
                  boolean isMacro, int paramNamesConstId, int returnIntIrLocal,
                  boolean materializeCtxOnExit, Map<Integer, int[]> nonPropLoopByBlock,
                  ClassEmitState classState, Map<ResourceId, String> intraClusterTargets) {
        this(mv, abi, lf, layout, pool, resolver, blockLabels, isMacro, paramNamesConstId,
                returnIntIrLocal, materializeCtxOnExit, nonPropLoopByBlock, classState, null, false, null, false,
                intraClusterTargets);
    }

    MethodEmitCtx(MethodVisitor mv, RuntimeAbiSpec abi, LoweredFunction lf, LocalLayout layout,
                  ConstPool.Builder pool, CallSiteResolver resolver, Label[] blockLabels,
                  boolean isMacro, int paramNamesConstId, int returnIntIrLocal,
                  boolean materializeCtxOnExit, Map<Integer, int[]> nonPropLoopByBlock,
                  ClassEmitState classState, EmitTargetContext.LocalSlot[] unboxedMacroArgs,
                  boolean needsLazyMacroArray, String boxHelperDesc, boolean writeBackLastResultOnExit) {
        this(mv, abi, lf, layout, pool, resolver, blockLabels, isMacro, paramNamesConstId,
                returnIntIrLocal, materializeCtxOnExit, nonPropLoopByBlock, classState, unboxedMacroArgs,
                needsLazyMacroArray, boxHelperDesc, writeBackLastResultOnExit, null);
    }

    MethodEmitCtx(MethodVisitor mv, RuntimeAbiSpec abi, LoweredFunction lf, LocalLayout layout,
                  ConstPool.Builder pool, CallSiteResolver resolver, Label[] blockLabels,
                  boolean isMacro, int paramNamesConstId, int returnIntIrLocal,
                  boolean materializeCtxOnExit, Map<Integer, int[]> nonPropLoopByBlock,
                  ClassEmitState classState, EmitTargetContext.LocalSlot[] unboxedMacroArgs,
                  boolean needsLazyMacroArray, String boxHelperDesc, boolean writeBackLastResultOnExit,
                  Map<ResourceId, String> intraClusterTargets) {
        this.mv = mv; this.abi = abi; this.lf = lf; this.layout = layout;
        this.pool = pool; this.resolver = resolver; this.blockLabels = blockLabels;
        this.isMacro = isMacro; this.paramNamesConstId = paramNamesConstId;
        this.returnIntIrLocal = returnIntIrLocal;
        this.materializeCtxOnExit = materializeCtxOnExit;
        this.nonPropLoopByBlock = nonPropLoopByBlock;
        this.classState = classState;
        this.unboxedMacroArgs = unboxedMacroArgs;
        this.needsLazyMacroArray = needsLazyMacroArray;
        this.boxHelperDesc = boxHelperDesc;
        this.writeBackLastResultOnExit = writeBackLastResultOnExit;
        this.hasDeferredPromotedReset = McfBytecodeCompiler.hasDeferredPromotedReset(lf);
        this.intraClusterTargets = intraClusterTargets;
    }

    String resolveIntraClusterMethod(ResourceId target) {
        return intraClusterTargets != null ? intraClusterTargets.get(target) : null;
    }

    @Override public MethodVisitor mv() { return mv; }
    @Override public RuntimeAbiSpec abi() { return abi; }
    @Override public ConstPool.Builder pool() { return pool; }
    @Override public int stateSlot() { return McfBytecodeCompiler.L_STATE; }
    @Override public int levelSlot() { return McfBytecodeCompiler.L_LEVEL; }
    @Override public int executorSlot() { return McfBytecodeCompiler.L_EXECUTOR; }
    @Override public int xSlot() { return McfBytecodeCompiler.L_X; }
    @Override public int ySlot() { return McfBytecodeCompiler.L_Y; }
    @Override public int zSlot() { return McfBytecodeCompiler.L_Z; }
    @Override public int yawSlot() { return McfBytecodeCompiler.L_YAW; }
    @Override public int pitchSlot() { return McfBytecodeCompiler.L_PITCH; }
    @Override public int flagsSlot() { return McfBytecodeCompiler.L_FLAGS; }
    @Override public int macroArgsSlot() { return isMacro ? McfBytecodeCompiler.L_MACRO : -1; }

    @Override
    public void emitLoadMacroArgsOrNull(boolean needed) {
        if (isMacro) {
            mv.visitVarInsn(ALOAD, McfBytecodeCompiler.L_MACRO);
            return;
        }
        if (!needed || !needsLazyMacroArray) {
            mv.visitInsn(ACONST_NULL);
            return;
        }
        if (unboxedMacroArgs == null || unboxedMacroArgs.length == 0) {
            ExprBytecodeEmitter.emitConst(
                    this, pool.addUnique(FusedMacroBytecodeCompiler.EMPTY_HOLE_ARRAY), "[Ljava/lang/Object;");
            return;
        }
        int lazySlot = layout.lazyMacroArgsSlot;
        if (lazySlot < 0 || boxHelperDesc == null) {
            mv.visitInsn(ACONST_NULL);
            return;
        }
        Label haveArr = new Label();
        mv.visitVarInsn(ALOAD, lazySlot);
        mv.visitJumpInsn(IFNONNULL, haveArr);
        for (EmitTargetContext.LocalSlot hs : unboxedMacroArgs) {
            switch (hs.type()) {
                case INT, BOOL -> mv.visitVarInsn(ILOAD, hs.jvmSlot());
                case DOUBLE -> mv.visitVarInsn(DLOAD, hs.jvmSlot());
                case FLOAT -> mv.visitVarInsn(FLOAD, hs.jvmSlot());
                default -> mv.visitVarInsn(ALOAD, hs.jvmSlot());
            }
        }
        mv.visitMethodInsn(INVOKESTATIC, classState.className, "$boxMacroArgs", boxHelperDesc, false);
        mv.visitVarInsn(ASTORE, lazySlot);
        mv.visitLabel(haveArr);
        mv.visitVarInsn(ALOAD, lazySlot);
    }

    @Override public int scratchIntSlot() { return layout.scratchInt0; }
    @Override public int paramNamesConstId() { return paramNamesConstId; }
    @Override public int paramIndex(String paramName) { return lf.paramIndex(paramName); }
    @Override public LocalSlot unboxedMacroArg(int paramIndex) {
        return (unboxedMacroArgs != null && paramIndex >= 0 && paramIndex < unboxedMacroArgs.length)
                ? unboxedMacroArgs[paramIndex] : null;
    }
    @Override public int promotedIndexOf(ScoreSlot slot) { return lf.promotedIndexOf(slot); }
    @Override public int promotedLocalSlot(int promotedIdx) { return layout.promotedSlot(promotedIdx); }
    @Override public int presentMaskSlot() { return layout.presentMask; }
    @Override public LocalSlot irLocal(int irLocalId) { return layout.irLocals.get(irLocalId); }
    @Override public boolean useIndexedConstPool() { return classState != null && classState.useIndexedConstPool; }
    @Override public boolean allowDirectLdcString(String s) { return classState == null || classState.allowDirectLdcString(s); }

    static final class LocalLayout {
        final int lastSuccess;
        final int lastResult;
        final int dirtyMask;
        final int presentMask;
        final int[] promotedSlots;
        final Map<Integer, EmitTargetContext.LocalSlot> irLocals = new LinkedHashMap<>();
        final int[] ctxSaveBases;
        final int[] forkBases;
        final int[] loopFlags;
        final int scratchInt0;
        final int scratchInt1;
        final int scratchRef0;
        final int lazyMacroArgsSlot;

        LocalLayout(boolean isMacro, LoweredFunction lf, int extraIntParamIrLocal, int reservedExtraParamSlots) {
            this(isMacro, lf, extraIntParamIrLocal, reservedExtraParamSlots, false);
        }

        LocalLayout(boolean isMacro, LoweredFunction lf, int extraIntParamIrLocal, int reservedExtraParamSlots, boolean allocLazyMacroArgsSlot) {
            int next = (isMacro ? (McfBytecodeCompiler.L_MACRO + 1) : (McfBytecodeCompiler.L_FLAGS + 1)) + reservedExtraParamSlots;
            if (extraIntParamIrLocal >= 0) {
                irLocals.put(extraIntParamIrLocal, new EmitTargetContext.LocalSlot(next, ValueType.INT));
                next++;
            }
            this.lastSuccess = next++;
            this.lastResult = next++;
            this.dirtyMask = next; next += 2;
            this.presentMask = next; next += 2;

            int pCount = lf.promotedSlots().size();
            this.promotedSlots = new int[pCount];
            for (int i = 0; i < pCount; i++) {
                this.promotedSlots[i] = next++;
            }
            for (var e : lf.localTypes().entrySet()) {
                if (e.getKey() == extraIntParamIrLocal) continue;
                ValueType vt = e.getValue();
                irLocals.put(e.getKey(), new EmitTargetContext.LocalSlot(next, vt));
                next += vt.isWideJvmSlot() ? 2 : 1;
            }
            int csCount = lf.ctxSaveSlotCount();
            this.ctxSaveBases = new int[csCount];
            for (int s = 0; s < csCount; s++) {
                this.ctxSaveBases[s] = next;
                next += 11;
            }
            int fCount = lf.forkLoopCount();
            this.forkBases = new int[fCount];
            for (int f = 0; f < fCount; f++) {
                this.forkBases[f] = next;
                next += 3;
            }
            int lCount = lf.loopCount();
            this.loopFlags = new int[lCount];
            for (int l = 0; l < lCount; l++) {
                this.loopFlags[l] = next++;
            }
            this.scratchInt0 = next++;
            this.scratchInt1 = next++;
            this.scratchRef0 = next++;
            this.lazyMacroArgsSlot = allocLazyMacroArgsSlot ? next++ : -1;
        }

        /**
         * Builds a compacted region-local {@link LocalLayout} allocating dense JVM local indices
         * ONLY for the variables actually read or written inside a single outlined CFG region.
         */
        static LocalLayout compactedForRegion(
                boolean isMacro,
                LoweredFunction lf,
                int reservedExtraParamSlots,
                boolean needLastSuccess,
                boolean needLastResult,
                boolean needDirtyMask,
                boolean needPresentMask,
                boolean[] needPromoted,
                Set<Integer> needIrLocals,
                boolean[] needCtxSave,
                boolean[] needFork,
                boolean[] needLoopFlag
        ) {
            return new LocalLayout(isMacro, lf, reservedExtraParamSlots,
                    needLastSuccess, needLastResult, needDirtyMask, needPresentMask,
                    needPromoted, needIrLocals, needCtxSave, needFork, needLoopFlag);
        }

        private LocalLayout(
                boolean isMacro,
                LoweredFunction lf,
                int reservedExtraParamSlots,
                boolean needLastSuccess,
                boolean needLastResult,
                boolean needDirtyMask,
                boolean needPresentMask,
                boolean[] needPromoted,
                Set<Integer> needIrLocals,
                boolean[] needCtxSave,
                boolean[] needFork,
                boolean[] needLoopFlag
        ) {
            int next = (isMacro ? (McfBytecodeCompiler.L_MACRO + 1) : (McfBytecodeCompiler.L_FLAGS + 1)) + reservedExtraParamSlots;
            this.lastSuccess = needLastSuccess ? next++ : -1;
            this.lastResult = needLastResult ? next++ : -1;
            if (needDirtyMask) { this.dirtyMask = next; next += 2; } else { this.dirtyMask = -1; }
            if (needPresentMask) { this.presentMask = next; next += 2; } else { this.presentMask = -1; }

            int pCount = lf.promotedSlots().size();
            this.promotedSlots = new int[pCount];
            for (int i = 0; i < pCount; i++) {
                this.promotedSlots[i] = (i < needPromoted.length && needPromoted[i]) ? next++ : -1;
            }
            for (var e : lf.localTypes().entrySet()) {
                if (!needIrLocals.contains(e.getKey())) continue;
                ValueType vt = e.getValue();
                irLocals.put(e.getKey(), new EmitTargetContext.LocalSlot(next, vt));
                next += vt.isWideJvmSlot() ? 2 : 1;
            }
            int csCount = lf.ctxSaveSlotCount();
            this.ctxSaveBases = new int[csCount];
            for (int s = 0; s < csCount; s++) {
                if (s < needCtxSave.length && needCtxSave[s]) {
                    this.ctxSaveBases[s] = next;
                    next += 11;
                } else {
                    this.ctxSaveBases[s] = -1;
                }
            }
            int fCount = lf.forkLoopCount();
            this.forkBases = new int[fCount];
            for (int f = 0; f < fCount; f++) {
                if (f < needFork.length && needFork[f]) {
                    this.forkBases[f] = next;
                    next += 3;
                } else {
                    this.forkBases[f] = -1;
                }
            }
            int lCount = lf.loopCount();
            this.loopFlags = new int[lCount];
            for (int l = 0; l < lCount; l++) {
                this.loopFlags[l] = (l < needLoopFlag.length && needLoopFlag[l]) ? next++ : -1;
            }
            this.scratchInt0 = next++;
            this.scratchInt1 = next++;
            this.scratchRef0 = next++;
            this.lazyMacroArgsSlot = -1;
        }

        int promotedSlot(int idx) {
            int slot = promotedSlots[idx];
            if (slot < 0) throw new IllegalStateException("Unallocated region-local promoted slot: " + idx);
            return slot;
        }

        int ctxSaveBase(int saveSlot) {
            int base = ctxSaveBases[saveSlot];
            if (base < 0) throw new IllegalStateException("Unallocated region-local ctxSave slot: " + saveSlot);
            return base;
        }

        int forkLoopBase(int loopId) {
            int base = forkBases[loopId];
            if (base < 0) throw new IllegalStateException("Unallocated region-local forkLoop: " + loopId);
            return base;
        }

        int loopIterFlag(int loopId) {
            int slot = loopFlags[loopId];
            if (slot < 0) throw new IllegalStateException("Unallocated region-local loopFlag: " + loopId);
            return slot;
        }
    }
}
