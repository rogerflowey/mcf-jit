package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodTooLargeException;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles Layer-2 {@link LoweredFunction}s into Java 21 JVM bytecode via OW2 ASM.
 * <p>
 * Highlights:
 * <ul>
 *   <li>ZERO {@code net.minecraft.*} references — emits {@code INVOKESTATIC} strictly against {@link RuntimeAbiSpec}</li>
 *   <li>Accesses {@link ConstPool} constants via {@code ConstantDynamic} ({@code MethodHandles.classDataAt})</li>
 *   <li>Routes inter-function, {@code #tag}, and macro calls through {@code INVOKEDYNAMIC} linked to
 *       {@link MutableCallSite} + {@link java.lang.invoke.SwitchPoint}</li>
 *   <li>Scalarizes 5D context into JVM locals ({@code x, y, z, yaw, pitch, executor, level, ctxFlags, dim})</li>
 *   <li>Promotes {@code dummy} scoreboard slots to JVM local {@code int}s with 64-bit {@code presentMask}/{@code dirtyMask}</li>
 *   <li>Hoists rotation-invariant {@code Math.sin}/{@code Math.cos} local step vectors outside {@code TailLoop}</li>
 *   <li>Automatically splits oversized functions into helper methods (&lt; {@code splitBudgetBytes}, default 5500)
 *       to stay well below HotSpot C2's {@code HugeMethodLimit = 8000}</li>
 *   <li>Emits {@code visitSource} and {@code visitLineNumber} debug metadata mapping back to {@code .mcfunction} lines</li>
 * </ul>
 */
public final class McfBytecodeCompiler {

    public static final int DEFAULT_SPLIT_BUDGET_BYTES = 5500;

    private static final AtomicInteger CLASS_SEQ = new AtomicInteger(1);

    private static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    private static final Handle CALLSITE_BSM = new Handle(
            H_INVOKESTATIC,
            Type.getInternalName(CallSiteBootstrap.class),
            "linkCallSite",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/invoke/MethodType;I)Ljava/lang/invoke/CallSite;",
            false
    );

    // Fixed parameter local slots
    private static final int L_STATE    = 0;
    private static final int L_LEVEL    = 1;
    private static final int L_EXECUTOR = 2;
    private static final int L_X        = 3; // double (3, 4)
    private static final int L_Y        = 5; // double (5, 6)
    private static final int L_Z        = 7; // double (7, 8)
    private static final int L_YAW      = 9; // float
    private static final int L_PITCH    = 10; // float
    private static final int L_FLAGS    = 11; // int
    private static final int L_DIM      = 12; // String
    private static final int L_MACRO    = 13; // Object[] (only present for STRUCTURED_MACRO)

    public record CompiledArtifact(
            ResourceId functionId,
            String classInternalName,
            String entryMethodName,
            boolean isMacro,
            byte[] bytecode,
            ConstPool constPool,
            LoweredFunction lowered,
            int methodCount,
            Map<String, Integer> methodBytecodeSizes
    ) {}

    private final RuntimeAbiSpec abi;
    private final int splitBudgetBytes;

    public McfBytecodeCompiler(RuntimeAbiSpec abi) {
        this(abi, DEFAULT_SPLIT_BUDGET_BYTES);
    }

    public McfBytecodeCompiler(RuntimeAbiSpec abi, int splitBudgetBytes) {
        this.abi = abi;
        this.splitBudgetBytes = Math.max(400, splitBudgetBytes);
    }

    public RuntimeAbiSpec abi() {
        return abi;
    }

    public int splitBudgetBytes() {
        return splitBudgetBytes;
    }

    /**
     * Compiles a pre-lowered single-method {@link LoweredFunction} into JVM bytecode.
     */
    public CompiledArtifact compileLowered(LoweredFunction lowered, CallSiteResolver resolver) {
        boolean isMacro = lowered.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(lowered.id());

        ConstPool.Builder pool = lowered.constPool().toBuilder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(lowered.sourceFile(), null);

        emitLoweredMethod(cw, entryName, methodDesc, isMacro, lowered, pool, resolver);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(lowered.id(), className, entryName, isMacro, bytes, pool.build(), lowered, sizes.size(), sizes);
    }

    /**
     * Lowers and compiles an {@link IrFunction}, automatically splitting oversized straight-line
     * functions into helper methods ({@code chunk$0}, {@code chunk$1}, ...) so every generated
     * method stays below {@link #splitBudgetBytes} (well under HotSpot C2's 8000-byte HugeMethodLimit).
     */
    public CompiledArtifact compileFunction(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            CallSiteResolver resolver
    ) {
        LoweredFunction full = lowerer.lower(fn, pack, effects, liveness);
        // Heuristic pre-split for very large functions (or fallback on MethodTooLargeException)
        if (fn.body().ops().size() >= 2) {
            if (fn.body().ops().size() > 160) {
                int estBytes = fn.body().ops().size() * 80;
                return compileSplitFunction(fn, pack, lowerer, effects, liveness, resolver, full, estBytes);
            }
            try {
                CompiledArtifact single = compileLowered(full, resolver);
                int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
                if (entrySize <= splitBudgetBytes) {
                    return single;
                }
                return compileSplitFunction(fn, pack, lowerer, effects, liveness, resolver, full, entrySize);
            } catch (MethodTooLargeException tooLarge) {
                return compileSplitFunction(fn, pack, lowerer, effects, liveness, resolver, full,
                        Math.max(tooLarge.getCodeSize(), fn.body().ops().size() * 120));
            }
        }
        // Single-op function (e.g., giant ScoreSwitch or guarded ScoreSwitch): try single method first,
        // and range-split ScoreSwitch into bucketed TABLESWITCH/LOOKUPSWITCH helpers if oversized!
        try {
            CompiledArtifact single = compileLowered(full, resolver);
            int entrySize = single.methodBytecodeSizes().getOrDefault(single.entryMethodName(), 0);
            if (entrySize <= splitBudgetBytes) {
                return single;
            }
        } catch (MethodTooLargeException ignored) {
            // Fall through to switch splitting
        }
        if (fn.body().ops().size() == 1 && fn.body().ops().get(0) instanceof IrOp.ScoreSwitch sw && sw.cases().size() >= 2) {
            return compileSplitScoreSwitch(fn, sw, pack, lowerer, effects, liveness, resolver, full);
        }
        if (fn.body().ops().size() == 1 && fn.body().ops().get(0) instanceof IrOp.GuardScope g
                && g.elseBody().isEmpty() && g.thenBody().ops().size() == 1
                && g.thenBody().ops().get(0) instanceof IrOp.ScoreSwitch sw && sw.cases().size() >= 2) {
            // Unwrap guarded switch into a range-split switch guarded once at top level
            List<IrOp> expanded = expandScoreSwitchToGuardedBuckets(sw, 40);
            IrFunction rewritten = fn.withBody(new Region(List.of(
                    new IrOp.GuardScope(g.cond(), g.negated(), new Region(expanded), Region.EMPTY, g.sourceLine()))));
            // Wrap each bucket with guard and delegate to split function
            List<IrOp> guardedBuckets = new ArrayList<>(expanded.size());
            for (IrOp b : expanded) {
                guardedBuckets.add(new IrOp.GuardScope(g.cond(), g.negated(), Region.of(b), Region.EMPTY, g.sourceLine()));
            }
            return compileSplitFunction(fn.withBody(new Region(guardedBuckets)), pack, lowerer, effects, liveness, resolver, full, sw.cases().size() * 90);
        }
        return compileLowered(full, resolver);
    }

    /**
     * Splits an oversized {@link IrOp.ScoreSwitch} into range-partitioned sub-switches,
     * each compiled as a private static helper with a native JVM {@code TABLESWITCH}/{@code LOOKUPSWITCH}
     * strictly below {@link #splitBudgetBytes}, dispatched by a binary range search in the entry method.
     */
    private CompiledArtifact compileSplitScoreSwitch(
            IrFunction fn,
            IrOp.ScoreSwitch sw,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            CallSiteResolver resolver,
            LoweredFunction fullLowered
    ) {
        List<List<IrOp.SwitchCase>> buckets = new ArrayList<>();
        int initSize = Math.max(1, Math.min(48, sw.cases().size() / 2));
        for (int i = 0; i < sw.cases().size(); i += initSize) {
            buckets.add(sw.cases().subList(i, Math.min(sw.cases().size(), i + initSize)));
        }

        List<LoweredFunction> loweredBuckets = new ArrayList<>();
        List<int[]> bucketRanges = new ArrayList<>();
        for (int b = 0; b < buckets.size(); b++) {
            List<IrOp.SwitchCase> slice = buckets.get(b);
            IrOp.ScoreSwitch subSw = new IrOp.ScoreSwitch(sw.slot(), slice, Region.EMPTY, sw.sourceLine());
            LoweredFunction lf = lowerer.lower(fn.withBody(Region.of(subSw)), pack, effects, liveness);
            if (slice.size() > 1) {
                boolean oversized;
                try {
                    CompiledArtifact probe = compileLowered(lf, resolver);
                    int sz = probe.methodBytecodeSizes().getOrDefault(probe.entryMethodName(), 0);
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
            bucketRanges.add(new int[]{slice.get(0).key(), slice.get(slice.size() - 1).key()});
        }

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        ConstPool.Builder sharedPool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(fn.sourceFile(), null);

        List<String> bucketNames = new ArrayList<>(loweredBuckets.size());
        for (int i = 0; i < loweredBuckets.size(); i++) {
            String name = "chunk$sw$" + i;
            LoweredFunction remapped = remapConstPool(loweredBuckets.get(i), sharedPool);
            emitLoweredMethod(cw, name, methodDesc, isMacro, remapped, sharedPool, resolver);
            bucketNames.add(name);
        }

        // Emit entry method: load score once, binary-search bucket ranges, invoke matching TABLESWITCH/LOOKUPSWITCH chunk!
        MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, entryName, methodDesc, null, null);
        mv.visitCode();
        int valLocal = isMacro ? (L_MACRO + 1) : (L_DIM + 1);
        Label exitLbl = new Label();

        boolean isSelf = sw.slot().holder() instanceof ScoreHolder.SelfEntity;
        int objCid = sharedPool.add(sw.slot().objective());
        int holdCid = isSelf ? -1 : sharedPool.add(((ScoreHolder.Named) sw.slot().holder()).name());

        mv.visitVarInsn(ALOAD, L_LEVEL);
        if (isSelf) {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(mv, objCid, "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)Z", false);
        } else {
            emitConstDynamic(mv, holdCid, "Ljava/lang/String;");
            emitConstDynamic(mv, objCid, "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z", false);
        }
        mv.visitJumpInsn(IFEQ, exitLbl);

        mv.visitVarInsn(ALOAD, L_LEVEL);
        if (isSelf) {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(mv, objCid, "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
        } else {
            emitConstDynamic(mv, holdCid, "Ljava/lang/String;");
            emitConstDynamic(mv, objCid, "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
        }
        mv.visitVarInsn(ISTORE, valLocal);

        emitBinaryBucketDispatch(mv, className, methodDesc, isMacro, valLocal, bucketNames, bucketRanges, 0, bucketNames.size() - 1, exitLbl);

        mv.visitLabel(exitLbl);
        mv.visitInsn(RETURN);
        mv.visitMaxs(0, 0);
        mv.visitEnd();

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
    }

    private static void emitBinaryBucketDispatch(
            MethodVisitor mv,
            String className,
            String methodDesc,
            boolean isMacro,
            int valLocal,
            List<String> bucketNames,
            List<int[]> bucketRanges,
            int lo,
            int hi,
            Label exitLbl
    ) {
        if (lo > hi) {
            mv.visitJumpInsn(GOTO, exitLbl);
            return;
        }
        if (lo == hi) {
            int[] range = bucketRanges.get(lo);
            mv.visitVarInsn(ILOAD, valLocal);
            pushInt(mv, range[0]);
            mv.visitJumpInsn(IF_ICMPLT, exitLbl);
            mv.visitVarInsn(ILOAD, valLocal);
            pushInt(mv, range[1]);
            mv.visitJumpInsn(IF_ICMPGT, exitLbl);
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, bucketNames.get(lo), methodDesc, false);
            mv.visitJumpInsn(GOTO, exitLbl);
            return;
        }
        int mid = (lo + hi) >>> 1;
        int splitKey = bucketRanges.get(mid)[1];
        Label rightLbl = new Label();
        mv.visitVarInsn(ILOAD, valLocal);
        pushInt(mv, splitKey);
        mv.visitJumpInsn(IF_ICMPGT, rightLbl);
        emitBinaryBucketDispatch(mv, className, methodDesc, isMacro, valLocal, bucketNames, bucketRanges, lo, mid, exitLbl);
        mv.visitLabel(rightLbl);
        emitBinaryBucketDispatch(mv, className, methodDesc, isMacro, valLocal, bucketNames, bucketRanges, mid + 1, hi, exitLbl);
    }

    private static List<IrOp> expandScoreSwitchToGuardedBuckets(IrOp.ScoreSwitch sw, int maxPerBucket) {
        List<IrOp> out = new ArrayList<>();
        List<IrOp.SwitchCase> cases = sw.cases();
        for (int i = 0; i < cases.size(); i += maxPerBucket) {
            List<IrOp.SwitchCase> sub = cases.subList(i, Math.min(cases.size(), i + maxPerBucket));
            ScoreRange range = ScoreRange.between(sub.get(0).key(), sub.get(sub.size() - 1).key());
            IrOp subSw = new IrOp.ScoreSwitch(sw.slot(), sub, Region.EMPTY, sw.sourceLine());
            out.add(new IrOp.GuardScope(new CondExpr.ScoreMatches(sw.slot(), range), false, Region.of(subSw), Region.EMPTY, sw.sourceLine()));
        }
        return out;
    }

    private CompiledArtifact compileSplitFunction(
            IrFunction fn,
            IrPack pack,
            SemanticToCfgLowerer lowerer,
            EffectAnalyzer effects,
            ContextLivenessAnalysis liveness,
            CallSiteResolver resolver,
            LoweredFunction fullLowered,
            int estimatedTotalSize
    ) {
        // Expand any large ScoreSwitch ops into range-guarded sub-switches before chunking so no single op overflows 5500B
        List<IrOp> allOps = new ArrayList<>(fn.body().ops().size());
        for (IrOp op : fn.body().ops()) {
            if (op instanceof IrOp.ScoreSwitch sw && sw.cases().size() > 40) {
                allOps.addAll(expandScoreSwitchToGuardedBuckets(sw, 40));
            } else {
                allOps.add(op);
            }
        }
        int targetChunks = Math.max(2, (int) Math.ceil((double) estimatedTotalSize / (splitBudgetBytes * 0.65)));
        int opsPerChunk = Math.max(1, (int) Math.ceil((double) allOps.size() / targetChunks));

        // Build chunks, adaptively halving any single chunk that still exceeds budget or >64KB
        List<List<IrOp>> chunks = new ArrayList<>();
        for (int i = 0; i < allOps.size(); i += opsPerChunk) {
            chunks.add(allOps.subList(i, Math.min(allOps.size(), i + opsPerChunk)));
        }

        List<LoweredFunction> loweredChunks = new ArrayList<>();
        for (int c = 0; c < chunks.size(); c++) {
            List<IrOp> slice = chunks.get(c);
            IrFunction subFn = fn.withBody(new Region(slice));
            LoweredFunction lf = lowerer.lower(subFn, pack, effects, liveness);
            if (slice.size() > 1) {
                boolean oversized;
                try {
                    CompiledArtifact probe = compileLowered(lf, resolver);
                    int sz = probe.methodBytecodeSizes().getOrDefault(probe.entryMethodName(), 0);
                    oversized = sz > splitBudgetBytes;
                } catch (MethodTooLargeException tooLarge) {
                    oversized = true;
                }
                if (oversized) {
                    int mid = slice.size() / 2;
                    chunks.set(c, slice.subList(0, mid));
                    chunks.add(c + 1, slice.subList(mid, slice.size()));
                    c--;
                    continue;
                }
            }
            loweredChunks.add(lf);
        }

        boolean isMacro = fn.kind() == FunctionKind.STRUCTURED_MACRO;
        String entryName = isMacro ? "runMacro" : "run";
        String methodDesc = isMacro ? abi.macroMethodDesc() : abi.plainMethodDesc();
        String className = makeClassName(fn.id());

        ConstPool.Builder sharedPool = ConstPool.builder();
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
        cw.visitSource(fn.sourceFile(), null);

        // Emit each leaf chunk as a private static helper sharing the class's ConstPool!
        List<String> currentLevelNames = new ArrayList<>(loweredChunks.size());
        for (int i = 0; i < loweredChunks.size(); i++) {
            String chunkName = "chunk$" + i;
            LoweredFunction chunk = loweredChunks.get(i);
            LoweredFunction remapped = remapConstPool(chunk, sharedPool);
            emitLoweredMethod(cw, chunkName, methodDesc, isMacro, remapped, sharedPool, resolver);
            currentLevelNames.add(chunkName);
        }

        // Hierarchical dispatcher tree so even 10,000+ command functions keep EVERY dispatcher method < splitBudgetBytes!
        int maxFanout = 80; // ~80 calls * ~35 bytes ≈ 2,800 bytes << 5,500 budget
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

        // Top-level public entry dispatcher
        emitDispatcherMethod(cw, ACC_PUBLIC | ACC_STATIC, className, entryName, methodDesc, isMacro, currentLevelNames);

        cw.visitEnd();
        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledArtifact(fn.id(), className, entryName, isMacro, bytes, sharedPool.build(), fullLowered, sizes.size(), sizes);
    }

    private void emitDispatcherMethod(
            ClassWriter cw,
            int access,
            String className,
            String methodName,
            String methodDesc,
            boolean isMacro,
            List<String> targets
    ) {
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();
        Label exitLbl = new Label();
        for (int i = 0; i < targets.size(); i++) {
            pushMethodParams(mv, isMacro);
            mv.visitMethodInsn(INVOKESTATIC, className, targets.get(i), methodDesc, false);
            if (i + 1 < targets.size()) {
                // if (state.hasReturned || state.remainingQuota <= 0) return;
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

    /**
     * Re-indexes all constant pool IDs of a chunk {@link LoweredFunction} into a shared {@link ConstPool.Builder}.
     */
    private static LoweredFunction remapConstPool(LoweredFunction lf, ConstPool.Builder sharedPool) {
        ConstPool src = lf.constPool();
        int[] map = new int[src.size()];
        for (int i = 0; i < src.size(); i++) {
            map[i] = sharedPool.add(src.get(i));
        }
        List<PromotedSlot> remappedPromoted = new ArrayList<>(lf.promotedSlots().size());
        for (PromotedSlot p : lf.promotedSlots()) {
            remappedPromoted.add(new PromotedSlot(
                    p.promotedIdx(), p.slot(), p.holderName(), p.objective(),
                    map[p.holderConstId()], map[p.objectiveConstId()]));
        }
        List<BasicBlock> remappedBlocks = new ArrayList<>(lf.blocks().size());
        for (BasicBlock bb : lf.blocks()) {
            List<LoweredInst> insts = new ArrayList<>(bb.instructions().size());
            for (LoweredInst inst : bb.instructions()) {
                insts.add(remapInst(inst, map));
            }
            remappedBlocks.add(new BasicBlock(bb.id(), insts));
        }
        return new LoweredFunction(
                lf.id(), lf.kind(), lf.params(), ConstPool.EMPTY, lf.sourceFile(),
                remappedPromoted, lf.tempLocalCount(), lf.ctxSaveSlotCount(),
                lf.forkLoopCount(), lf.tailLoopCount(), lf.liveInCtxMask(),
                lf.exitBlockId(), remappedBlocks, lf.rawTemplateLines(), lf.containsOpaqueBarrier());
    }

    private static int r(int[] map, int id) {
        return id < 0 ? -1 : map[id];
    }

    private static LoweredInst remapInst(LoweredInst inst, int[] m) {
        return switch (inst) {
            case LoweredInst.CtxApplyDelta c -> new LoweredInst.CtxApplyDelta(c.delta(), r(m, c.deltaConstId()), c.sourceLine());
            case LoweredInst.ScoreArith s -> new LoweredInst.ScoreArith(
                    s.dst(), s.dstPromotedIdx(), s.op(), s.rhs(), s.rhsPromotedIdx(),
                    r(m, s.dstObjConstId()), r(m, s.dstHolderConstId()),
                    r(m, s.rhsObjConstId()), r(m, s.rhsHolderConstId()),
                    r(m, s.opDescConstId()), s.captureResult(), s.sourceLine());
            case LoweredInst.StorageAccess s -> new LoweredInst.StorageAccess(
                    s.ns(), r(m, s.nsConstId()), s.path(), r(m, s.pathConstId()),
                    s.op(), s.value(), r(m, s.valueConstId()), s.scale(), s.captureResult(), s.sourceLine());
            case LoweredInst.EntityRead e -> new LoweredInst.EntityRead(
                    e.target(), r(m, e.targetConstId()), e.field(), r(m, e.fieldConstId()),
                    e.dstLocal(), e.scale(), e.captureResult(), e.sourceLine());
            case LoweredInst.EntityWrite e -> new LoweredInst.EntityWrite(
                    e.target(), r(m, e.targetConstId()), e.field(), r(m, e.fieldConstId()),
                    e.value(), r(m, e.valueConstId()), e.sourceLine());
            case LoweredInst.EntityBatchWrite e -> new LoweredInst.EntityBatchWrite(
                    e.target(), r(m, e.targetConstId()), e.writes(), r(m, e.writesConstId()), e.sourceLine());
            case LoweredInst.TeleportInst t -> new LoweredInst.TeleportInst(
                    t.target(), r(m, t.targetConstId()), t.pos(), t.rot(),
                    r(m, t.posConstId()), r(m, t.rotConstId()), t.captureResult(), t.sourceLine());
            case LoweredInst.TagInst t -> new LoweredInst.TagInst(
                    t.target(), r(m, t.targetConstId()), t.tag(), r(m, t.tagConstId()),
                    t.add(), t.captureResult(), t.sourceLine());
            case LoweredInst.BlockCheck b -> new LoweredInst.BlockCheck(
                    b.pos(), b.matcher(), r(m, b.posConstId()), r(m, b.matcherConstId()), b.dstLocal(), b.sourceLine());
            case LoweredInst.PredCheck p -> new LoweredInst.PredCheck(
                    p.pred(), r(m, p.predConstId()), p.dstLocal(), p.sourceLine());
            case LoweredInst.StoreCommit s -> new LoweredInst.StoreCommit(
                    s.mode(), s.target(), s.promotedIdx(), r(m, s.targetConstId()), s.sourceLine());
            case LoweredInst.CondBranch c -> new LoweredInst.CondBranch(
                    c.cond(), r(m, c.condConstId()), c.negated(), c.trueBlockId(), c.falseBlockId(),
                    c.writeCountToLastResult(), c.sourceLine());
            case LoweredInst.ScoreSwitchInst sw -> new LoweredInst.ScoreSwitchInst(
                    sw.slot(), sw.promotedIdx(), r(m, sw.holderConstId()), r(m, sw.objConstId()),
                    sw.keys(), sw.targetBlockIds(), sw.defaultBlockId(), sw.sourceLine());
            case LoweredInst.ForkLoopBegin f -> new LoweredInst.ForkLoopBegin(
                    f.loopId(), f.selector(), r(m, f.selectorConstId()), f.atEntity(), f.snapshotRequired(),
                    f.onRelation(), r(m, f.relationConstId()),
                    f.bodyBlockId(), f.emptyBlockId(), f.exitBlockId(), f.sourceLine());
            case LoweredInst.TailLoopBegin t -> new LoweredInst.TailLoopBegin(
                    t.loopId(), t.stepDelta(), r(m, t.stepDeltaConstId()), t.hoistLocalStep(),
                    t.blockQuotaWeight(), t.bodyBlockId(), t.exitBlockId(), t.sourceLine());
            case LoweredInst.TailLoopStep t -> new LoweredInst.TailLoopStep(
                    t.loopId(), t.stepDelta(), r(m, t.stepDeltaConstId()), t.hoistLocalStep(),
                    t.blockQuotaWeight(), t.bodyBlockId(), t.exitBlockId(), t.sourceLine());
            case LoweredInst.DirectCall d -> new LoweredInst.DirectCall(
                    d.target(), d.callSiteId(), r(m, d.targetConstId()), d.captureResult(), d.bailoutBlockId(), d.sourceLine());
            case LoweredInst.TagCall t -> new LoweredInst.TagCall(
                    t.tagId(), t.callSiteId(), r(m, t.tagConstId()), t.captureResult(), t.bailoutBlockId(), t.sourceLine());
            case LoweredInst.ParamMacroInvoke p -> new LoweredInst.ParamMacroInvoke(
                    p.target(), p.boundArgs(), p.argStorageNs(), p.argStoragePath(),
                    p.argEntityTarget(), p.argEntityPath(),
                    r(m, p.descConstId()), r(m, p.staticArgsConstId()), p.callSiteId(), p.captureResult(), p.bailoutBlockId(), p.sourceLine());
            case LoweredInst.DynamicMacroInvoke d -> new LoweredInst.DynamicMacroInvoke(
                    d.target(), d.argStorageNs(), d.argStoragePath(), d.argEntityTarget(), d.argEntityPath(), d.inlineArgs(),
                    r(m, d.descConstId()), d.callSiteId(), d.captureResult(), d.bailoutBlockId(), d.sourceLine());
            case LoweredInst.VisualAudioInvoke va -> new LoweredInst.VisualAudioInvoke(
                    va.kind(), r(m, va.actionConstId()), va.rawText(), va.captureResult(), va.sourceLine());
            case LoweredInst.MacroOpaqueInvoke mo -> new LoweredInst.MacroOpaqueInvoke(
                    r(m, mo.templateConstId()), mo.rawTemplate(), r(m, mo.paramNamesConstId()),
                    mo.isBarrier(), mo.captureResult(), mo.sourceLine());
            case LoweredInst.OpaqueInvoke o -> new LoweredInst.OpaqueInvoke(
                    r(m, o.actionConstId()), o.rawText(), o.captureResult(), o.sourceLine());
            case LoweredInst.ReturnInst ri -> new LoweredInst.ReturnInst(
                    ri.value(), r(m, ri.valueConstId()), ri.isFail(), ri.fromLastResult(), ri.nonPropTailLoopId(), ri.exitBlockId(), ri.sourceLine());
            default -> inst;
        };
    }

    // ---- Core Method Bytecode Emission ----

    private void emitLoweredMethod(
            ClassWriter cw,
            String methodName,
            String methodDesc,
            boolean isMacro,
            LoweredFunction lf,
            ConstPool.Builder pool,
            CallSiteResolver resolver
    ) {
        int access = methodName.startsWith("chunk$") ? (ACC_PRIVATE | ACC_STATIC) : (ACC_PUBLIC | ACC_STATIC);
        MethodVisitor mv = cw.visitMethod(access, methodName, methodDesc, null, null);
        mv.visitCode();

        LocalLayout layout = new LocalLayout(isMacro, lf);
        List<String> paramNames = lf.params().stream().map(MacroParamSchema::name).toList();
        int paramNamesConstId = pool.add(paramNames);

        // Initialize core tracking locals cleanly at method entry so every merge point has valid frame types
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, layout.lastSuccess);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, layout.lastResult);
        mv.visitInsn(LCONST_0);
        mv.visitVarInsn(LSTORE, layout.dirtyMask);
        mv.visitInsn(LCONST_0);
        mv.visitVarInsn(LSTORE, layout.presentMask);
        for (int i = 0; i < lf.promotedSlots().size(); i++) {
            mv.visitInsn(ICONST_0);
            mv.visitVarInsn(ISTORE, layout.promotedSlot(i));
        }

        // Pre-allocate labels for every basic block
        Label[] blockLabels = new Label[lf.blocks().size()];
        for (int i = 0; i < blockLabels.length; i++) {
            blockLabels[i] = new Label();
        }

        MethodEmitCtx ctx = new MethodEmitCtx(mv, lf, layout, pool, resolver, blockLabels, isMacro, paramNamesConstId);
        int lastEmittedLine = -1;

        for (BasicBlock block : lf.blocks()) {
            mv.visitLabel(blockLabels[block.id()]);
            for (LoweredInst inst : block.instructions()) {
                if (inst.sourceLine() > 0 && inst.sourceLine() != lastEmittedLine) {
                    Label lineLbl = new Label();
                    mv.visitLabel(lineLbl);
                    mv.visitLineNumber(inst.sourceLine(), lineLbl);
                    lastEmittedLine = inst.sourceLine();
                }
                emitInst(ctx, inst);
            }
        }

        mv.visitMaxs(0, 0);
        mv.visitEnd();
    }

    private void emitInst(MethodEmitCtx c, LoweredInst inst) {
        MethodVisitor mv = c.mv;
        switch (inst) {
            case LoweredInst.SlotLoad sl -> emitSlotLoad(c, sl.promotedIdx());
            case LoweredInst.SlotFlush sf -> emitSlotFlush(c, sf.promotedIdx());
            case LoweredInst.CtxSave cs -> emitCtxSave(c, cs.saveSlot(), cs.mask());
            case LoweredInst.CtxRestore cr -> emitCtxRestore(c, cr.saveSlot(), cr.mask());
            case LoweredInst.CtxApplyDelta ca -> emitCtxApplyDelta(c, ca.delta());
            case LoweredInst.CtxMaterialize cm -> emitCtxMaterialize(c);
            case LoweredInst.QuotaCheck qc -> emitQuotaCheck(c, qc);
            case LoweredInst.ScoreArith sa -> emitScoreArith(c, sa);
            case LoweredInst.StorageAccess st -> emitStorageAccess(c, st);
            case LoweredInst.EntityRead er -> emitEntityRead(c, er);
            case LoweredInst.EntityWrite ew -> emitEntityWrite(c, ew);
            case LoweredInst.EntityBatchWrite bw -> emitEntityBatchWrite(c, bw);
            case LoweredInst.TeleportInst tp -> emitTeleport(c, tp);
            case LoweredInst.TagInst tag -> emitTag(c, tag);
            case LoweredInst.BlockCheck bc -> emitBlockCheck(c, bc);
            case LoweredInst.PredCheck pc -> emitPredCheck(c, pc);
            case LoweredInst.StoreCommit sc -> emitStoreCommit(c, sc);
            case LoweredInst.SetLastResult slr -> {
                pushInt(mv, slr.success() ? 1 : 0);
                mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                pushInt(mv, slr.result());
                mv.visitVarInsn(ISTORE, c.layout.lastResult);
            }
            case LoweredInst.CondBranch cb -> emitCondBranch(c, cb);
            case LoweredInst.ScoreSwitchInst sw -> emitScoreSwitchInst(c, sw);
            case LoweredInst.Jump j -> mv.visitJumpInsn(GOTO, c.blockLabels[j.targetBlockId()]);
            case LoweredInst.ForkLoopBegin flb -> emitForkLoopBegin(c, flb);
            case LoweredInst.ForkLoopNext fln -> emitForkLoopNext(c, fln);
            case LoweredInst.TailLoopBegin tlb -> emitTailLoopBegin(c, tlb);
            case LoweredInst.TailLoopStep tls -> emitTailLoopStep(c, tls);
            case LoweredInst.DirectCall dc -> emitDirectCall(c, dc);
            case LoweredInst.TagCall tc -> emitTagCall(c, tc);
            case LoweredInst.ParamMacroInvoke pm -> emitParamMacroInvoke(c, pm);
            case LoweredInst.DynamicMacroInvoke dm -> emitDynamicMacroInvoke(c, dm);
            case LoweredInst.VisualAudioInvoke va -> emitVisualAudioInvoke(c, va);
            case LoweredInst.MacroOpaqueInvoke mo -> emitMacroOpaqueInvoke(c, mo);
            case LoweredInst.OpaqueInvoke oi -> emitOpaqueInvoke(c, oi);
            case LoweredInst.BranchIfCalleeReturned br -> emitBranchIfCalleeReturned(c, br);
            case LoweredInst.ReturnInst ri -> emitReturnInst(c, ri);
            case LoweredInst.ExitInst ei -> mv.visitInsn(RETURN);
        }
    }

    // ---- SlotLoad / SlotFlush (64-bit presentMask + dirtyMask) ----

    private void emitSlotLoad(MethodEmitCtx c, int idx) {
        MethodVisitor mv = c.mv;
        PromotedSlot ps = c.lf.promotedSlots().get(idx);
        long bit = 1L << idx;
        Label notPresent = new Label();
        Label done = new Label();

        // Clear dirty bit
        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(~bit);
        mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.dirtyMask);

        // if (RuntimeOps.hasNamedScore(level, holder, obj))
        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, ps.holderConstId(), "Ljava/lang/String;");
        emitConstDynamic(mv, ps.objectiveConstId(), "Ljava/lang/String;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasNamedScore",
                "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z", false);
        mv.visitJumpInsn(IFEQ, notPresent);

        // presentMask |= bit; slot = getNamedScore(...)
        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        mv.visitLdcInsn(bit);
        mv.visitInsn(LOR);
        mv.visitVarInsn(LSTORE, c.layout.presentMask);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, ps.holderConstId(), "Ljava/lang/String;");
        emitConstDynamic(mv, ps.objectiveConstId(), "Ljava/lang/String;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getNamedScore",
                "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(idx));
        mv.visitJumpInsn(GOTO, done);

        mv.visitLabel(notPresent);
        mv.visitVarInsn(LLOAD, c.layout.presentMask);
        mv.visitLdcInsn(~bit);
        mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.presentMask);
        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(idx));

        mv.visitLabel(done);
    }

    private void emitSlotFlush(MethodEmitCtx c, int idx) {
        MethodVisitor mv = c.mv;
        PromotedSlot ps = c.lf.promotedSlots().get(idx);
        long bit = 1L << idx;
        Label skip = new Label();

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(bit);
        mv.visitInsn(LAND);
        mv.visitInsn(LCONST_0);
        mv.visitInsn(LCMP);
        mv.visitJumpInsn(IFEQ, skip);

        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, ps.holderConstId(), "Ljava/lang/String;");
        emitConstDynamic(mv, ps.objectiveConstId(), "Ljava/lang/String;");
        mv.visitVarInsn(ILOAD, c.layout.promotedSlot(idx));
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setNamedScore",
                "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)V", false);

        mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        mv.visitLdcInsn(~bit);
        mv.visitInsn(LAND);
        mv.visitVarInsn(LSTORE, c.layout.dirtyMask);

        mv.visitLabel(skip);
    }

    private void emitMarkPromotedWritten(MethodEmitCtx c, int idx) {
        long bit = 1L << idx;
        c.mv.visitVarInsn(LLOAD, c.layout.presentMask);
        c.mv.visitLdcInsn(bit);
        c.mv.visitInsn(LOR);
        c.mv.visitVarInsn(LSTORE, c.layout.presentMask);

        c.mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
        c.mv.visitLdcInsn(bit);
        c.mv.visitInsn(LOR);
        c.mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
    }

    // ---- Context Save / Restore / ApplyDelta / Materialize ----

    private void emitCtxSave(MethodEmitCtx c, int saveSlot, int mask) {
        MethodVisitor mv = c.mv;
        int base = c.layout.ctxSaveBase(saveSlot);
        if ((mask & CtxDelta.CTX_EXECUTOR) != 0) {
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(ASTORE, base);
        }
        if ((mask & CtxDelta.CTX_POS) != 0) {
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DSTORE, base + 1);
            mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DSTORE, base + 3);
            mv.visitVarInsn(DLOAD, L_Z); mv.visitVarInsn(DSTORE, base + 5);
        }
        if ((mask & CtxDelta.CTX_ROT) != 0) {
            mv.visitVarInsn(FLOAD, L_YAW); mv.visitVarInsn(FSTORE, base + 7);
            mv.visitVarInsn(FLOAD, L_PITCH); mv.visitVarInsn(FSTORE, base + 8);
        }
        if ((mask & CtxDelta.CTX_ANCHOR) != 0) {
            mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitVarInsn(ISTORE, base + 9);
        }
        if ((mask & CtxDelta.CTX_DIM) != 0) {
            mv.visitVarInsn(ALOAD, L_DIM); mv.visitVarInsn(ASTORE, base + 10);
        }
    }

    private void emitCtxRestore(MethodEmitCtx c, int saveSlot, int mask) {
        MethodVisitor mv = c.mv;
        int base = c.layout.ctxSaveBase(saveSlot);
        if ((mask & CtxDelta.CTX_EXECUTOR) != 0) {
            mv.visitVarInsn(ALOAD, base);
            mv.visitVarInsn(ASTORE, L_EXECUTOR);
        }
        if ((mask & CtxDelta.CTX_POS) != 0) {
            mv.visitVarInsn(DLOAD, base + 1); mv.visitVarInsn(DSTORE, L_X);
            mv.visitVarInsn(DLOAD, base + 3); mv.visitVarInsn(DSTORE, L_Y);
            mv.visitVarInsn(DLOAD, base + 5); mv.visitVarInsn(DSTORE, L_Z);
        }
        if ((mask & CtxDelta.CTX_ROT) != 0) {
            mv.visitVarInsn(FLOAD, base + 7); mv.visitVarInsn(FSTORE, L_YAW);
            mv.visitVarInsn(FLOAD, base + 8); mv.visitVarInsn(FSTORE, L_PITCH);
        }
        if ((mask & CtxDelta.CTX_ANCHOR) != 0) {
            mv.visitVarInsn(ILOAD, base + 9); mv.visitVarInsn(ISTORE, L_FLAGS);
        }
        if ((mask & CtxDelta.CTX_DIM) != 0) {
            mv.visitVarInsn(ALOAD, base + 10); mv.visitVarInsn(ASTORE, L_DIM);
        }
    }

    private void emitCtxApplyDelta(MethodEmitCtx c, CtxDelta d) {
        MethodVisitor mv = c.mv;
        if (d.executorOverride() != null) {
            emitResolveEntityOntoStack(c, d.executorOverride());
            mv.visitVarInsn(ASTORE, L_EXECUTOR);
        }
        if (d.atEntity() != null) {
            emitResolveEntityOntoStack(c, d.atEntity());
            mv.visitVarInsn(ASTORE, c.layout.scratchRef0);
            Label skipNull = new Label();
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitJumpInsn(IFNULL, skipNull);
            emitLoadPosRotFromEntityLocal(c, c.layout.scratchRef0);
            mv.visitLabel(skipNull);
        }
        if (d.anchored() != null) {
            // Cleanly replace bit 0: (flags & ~1) | anchorBit
            mv.visitVarInsn(ILOAD, L_FLAGS);
            pushInt(mv, ~1);
            mv.visitInsn(IAND);
            if (d.anchored() == CtxDelta.AnchorKind.EYES) {
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IOR);
            }
            mv.visitVarInsn(ISTORE, L_FLAGS);
        }
        if (d.dimension() != null) {
            int dimCid = c.pool.add(d.dimension().toString());
            emitConstDynamic(mv, dimCid, "Ljava/lang/String;");
            mv.visitVarInsn(ASTORE, L_DIM);
        }
        if (d.rotatedAs() != null) {
            emitResolveEntityOntoStack(c, d.rotatedAs());
            mv.visitVarInsn(ASTORE, c.layout.scratchRef0);
            Label skipNull = new Label();
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitJumpInsn(IFNULL, skipNull);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityYaw", "(" + abi.entityDesc() + ")F", false);
            mv.visitVarInsn(FSTORE, L_YAW);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityPitch", "(" + abi.entityDesc() + ")F", false);
            mv.visitVarInsn(FSTORE, L_PITCH);
            mv.visitLabel(skipNull);
        }
        if (d.rotated() != null) {
            emitEvalRotToScratch(c, d.rotated());
            mv.visitVarInsn(FLOAD, c.layout.scratchFlt0); mv.visitVarInsn(FSTORE, L_YAW);
            mv.visitVarInsn(FLOAD, c.layout.scratchFlt1); mv.visitVarInsn(FSTORE, L_PITCH);
        }
        if (d.positionedAs() != null) {
            emitResolveEntityOntoStack(c, d.positionedAs());
            mv.visitVarInsn(ASTORE, c.layout.scratchRef0);
            Label skipNull = new Label();
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitJumpInsn(IFNULL, skipNull);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityX", "(" + abi.entityDesc() + ")D", false);
            mv.visitVarInsn(DSTORE, L_X);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityY", "(" + abi.entityDesc() + ")D", false);
            mv.visitVarInsn(DSTORE, L_Y);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityZ", "(" + abi.entityDesc() + ")D", false);
            mv.visitVarInsn(DSTORE, L_Z);
            mv.visitLabel(skipNull);
        }
        if (d.positioned() != null) {
            emitEvalCoordToScratch(c, d.positioned());
            mv.visitVarInsn(DLOAD, c.layout.scratchDbl0); mv.visitVarInsn(DSTORE, L_X);
            mv.visitVarInsn(DLOAD, c.layout.scratchDbl1); mv.visitVarInsn(DSTORE, L_Y);
            mv.visitVarInsn(DLOAD, c.layout.scratchDbl2); mv.visitVarInsn(DSTORE, L_Z);
        }
        if (d.alignMask() != 0) {
            if ((d.alignMask() & CtxDelta.ALIGN_X) != 0) {
                mv.visitVarInsn(DLOAD, L_X);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floor", "(D)D", false);
                mv.visitVarInsn(DSTORE, L_X);
            }
            if ((d.alignMask() & CtxDelta.ALIGN_Y) != 0) {
                mv.visitVarInsn(DLOAD, L_Y);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floor", "(D)D", false);
                mv.visitVarInsn(DSTORE, L_Y);
            }
            if ((d.alignMask() & CtxDelta.ALIGN_Z) != 0) {
                mv.visitVarInsn(DLOAD, L_Z);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "floor", "(D)D", false);
                mv.visitVarInsn(DSTORE, L_Z);
            }
        }
    }

    private void emitCtxMaterialize(MethodEmitCtx c) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(DLOAD, L_X); mv.visitFieldInsn(PUTFIELD, st, "matX", "D");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(DLOAD, L_Y); mv.visitFieldInsn(PUTFIELD, st, "matY", "D");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(DLOAD, L_Z); mv.visitFieldInsn(PUTFIELD, st, "matZ", "D");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(FLOAD, L_YAW); mv.visitFieldInsn(PUTFIELD, st, "matYaw", "F");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(FLOAD, L_PITCH); mv.visitFieldInsn(PUTFIELD, st, "matPitch", "F");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ALOAD, L_EXECUTOR); mv.visitFieldInsn(PUTFIELD, st, "matExecutor", "Ljava/lang/Object;");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ALOAD, L_LEVEL); mv.visitFieldInsn(PUTFIELD, st, "matLevel", "Ljava/lang/Object;");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ILOAD, L_FLAGS); mv.visitInsn(ICONST_1); mv.visitInsn(IAND); mv.visitFieldInsn(PUTFIELD, st, "matAnchor", "I");
        mv.visitVarInsn(ALOAD, L_STATE); mv.visitVarInsn(ALOAD, L_DIM); mv.visitFieldInsn(PUTFIELD, st, "matDimension", "Ljava/lang/String;");
    }

    private void emitQuotaCheck(MethodEmitCtx c, LoweredInst.QuotaCheck qc) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        Label skip = new Label();

        if (!qc.unconditional()) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitFieldInsn(GETFIELD, st, "strictQuota", "Z");
            if (qc.strictOnly()) {
                // Only check if strictQuota == true
                mv.visitJumpInsn(IFEQ, skip);
            } else {
                // Batched check: only check if strictQuota == false
                mv.visitJumpInsn(IFNE, skip);
            }
        }

        // if (state.remainingQuota <= 0) goto bailout; state.remainingQuota -= weight;
        // Wait: match VanillaReferenceInterpreter exact semantics:
        // consumeQuota checks `if (remainingQuota <= 0) return false; remainingQuota--; return true;`
        // So if remainingQuota < weight (or <= 0 before decrement), bail out!
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[qc.bailoutBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        pushInt(mv, qc.weight());
        mv.visitInsn(ISUB);
        mv.visitFieldInsn(PUTFIELD, st, "remainingQuota", "I");

        mv.visitLabel(skip);
    }

    // ---- ScoreArith ----

    private void emitScoreArith(MethodEmitCtx c, LoweredInst.ScoreArith sa) {
        MethodVisitor mv = c.mv;
        // Complex holder (@e[...] or MacroHolder) -> delegate to bridge fallback
        boolean complexDst = sa.dst().holder() instanceof ScoreHolder.Selected || sa.dst().holder() instanceof ScoreHolder.MacroHolder;
        boolean complexRhs = sa.rhs() instanceof ScoreOperand.SlotRef sr
                && (sr.slot().holder() instanceof ScoreHolder.Selected || sr.slot().holder() instanceof ScoreHolder.MacroHolder);
        if (complexDst || complexRhs) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X);
            mv.visitVarInsn(DLOAD, L_Y);
            mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(mv, sa.opDescConstId(), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c);
            emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "scoreOpComplex",
                    "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                            + "DDDLjava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
            if (sa.captureResult()) emitCopyStateLastResultToLocals(c);
            return;
        }

        // Fast path: promoted JVM local int (ZERO HashMap calls!)
        if (sa.dstPromotedIdx() >= 0) {
            int slotLocal = c.layout.promotedSlot(sa.dstPromotedIdx());
            switch (sa.op()) {
                case GET -> {
                    if (sa.captureResult()) {
                        long bit = 1L << sa.dstPromotedIdx();
                        Label unset = new Label();
                        Label done = new Label();
                        mv.visitVarInsn(LLOAD, c.layout.presentMask);
                        mv.visitLdcInsn(bit);
                        mv.visitInsn(LAND);
                        mv.visitInsn(LCONST_0);
                        mv.visitInsn(LCMP);
                        mv.visitJumpInsn(IFEQ, unset);
                        mv.visitInsn(ICONST_1);
                        mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal);
                        mv.visitVarInsn(ISTORE, c.layout.lastResult);
                        mv.visitJumpInsn(GOTO, done);
                        mv.visitLabel(unset);
                        mv.visitInsn(ICONST_0);
                        mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitInsn(ICONST_0);
                        mv.visitVarInsn(ISTORE, c.layout.lastResult);
                        mv.visitLabel(done);
                    }
                }
                case ENABLE -> {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitConstDynamic(mv, sa.dstHolderConstId(), "Ljava/lang/String;");
                    emitConstDynamic(mv, sa.dstObjConstId(), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "enableNamedTrigger",
                            "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
                    if (sa.captureResult()) {
                        mv.visitVarInsn(ISTORE, c.layout.lastResult);
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    } else {
                        mv.visitInsn(POP);
                    }
                }
                case RESET -> {
                    long bit = 1L << sa.dstPromotedIdx();
                    mv.visitVarInsn(LLOAD, c.layout.presentMask);
                    mv.visitLdcInsn(~bit);
                    mv.visitInsn(LAND);
                    mv.visitVarInsn(LSTORE, c.layout.presentMask);
                    mv.visitVarInsn(LLOAD, c.layout.dirtyMask);
                    mv.visitLdcInsn(~bit);
                    mv.visitInsn(LAND);
                    mv.visitVarInsn(LSTORE, c.layout.dirtyMask);
                    mv.visitInsn(ICONST_0);
                    mv.visitVarInsn(ISTORE, slotLocal);
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitConstDynamic(mv, sa.dstHolderConstId(), "Ljava/lang/String;");
                    emitConstDynamic(mv, sa.dstObjConstId(), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resetNamedScore",
                            "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
                    if (sa.captureResult()) {
                        mv.visitVarInsn(ISTORE, c.layout.lastResult);
                        mv.visitInsn(ICONST_1);
                        mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    } else {
                        mv.visitInsn(POP);
                    }
                }
                case SET, ASSIGN -> {
                    emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                    mv.visitVarInsn(ISTORE, slotLocal);
                    emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
                case ADD -> {
                    if (sa.rhs() instanceof ScoreOperand.ConstInt ci && ci.value() >= Short.MIN_VALUE && ci.value() <= Short.MAX_VALUE) {
                        mv.visitIincInsn(slotLocal, ci.value());
                    } else {
                        mv.visitVarInsn(ILOAD, slotLocal);
                        emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                        mv.visitInsn(IADD);
                        mv.visitVarInsn(ISTORE, slotLocal);
                    }
                    emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
                case SUB -> {
                    if (sa.rhs() instanceof ScoreOperand.ConstInt ci && (-ci.value()) >= Short.MIN_VALUE && (-ci.value()) <= Short.MAX_VALUE) {
                        mv.visitIincInsn(slotLocal, -ci.value());
                    } else {
                        mv.visitVarInsn(ILOAD, slotLocal);
                        emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                        mv.visitInsn(ISUB);
                        mv.visitVarInsn(ISTORE, slotLocal);
                    }
                    emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
                case MUL -> {
                    mv.visitVarInsn(ILOAD, slotLocal);
                    emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                    mv.visitInsn(IMUL);
                    mv.visitVarInsn(ISTORE, slotLocal);
                    emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
                case DIV, MOD -> {
                    emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                    Label zeroLbl = new Label();
                    Label doneLbl = new Label();
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    mv.visitJumpInsn(IFEQ, zeroLbl);
                    mv.visitVarInsn(ILOAD, slotLocal);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math",
                            sa.op() == ScoreArithKind.DIV ? "floorDiv" : "floorMod", "(II)I", false);
                    mv.visitVarInsn(ISTORE, slotLocal);
                    emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                    mv.visitJumpInsn(GOTO, doneLbl);
                    mv.visitLabel(zeroLbl);
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                    mv.visitLabel(doneLbl);
                }
                case MIN, MAX -> {
                    mv.visitVarInsn(ILOAD, slotLocal);
                    emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                    mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math",
                            sa.op() == ScoreArithKind.MIN ? "min" : "max", "(II)I", false);
                    mv.visitVarInsn(ISTORE, slotLocal);
                    emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
                case SWAP -> {
                    if (sa.rhs() instanceof ScoreOperand.SlotRef sr) {
                        mv.visitVarInsn(ILOAD, slotLocal);
                        mv.visitVarInsn(ISTORE, c.layout.scratchInt0); // oldA
                        emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                        mv.visitVarInsn(ISTORE, slotLocal);
                        emitMarkPromotedWritten(c, sa.dstPromotedIdx());
                        if (sa.rhsPromotedIdx() >= 0) {
                            mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                            mv.visitVarInsn(ISTORE, c.layout.promotedSlot(sa.rhsPromotedIdx()));
                            emitMarkPromotedWritten(c, sa.rhsPromotedIdx());
                        } else {
                            emitWriteNonPromotedScore(c, sr.slot(), sa.rhsHolderConstId(), sa.rhsObjConstId(), c.layout.scratchInt0);
                        }
                        if (sa.captureResult()) {
                            mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                            mv.visitVarInsn(ILOAD, slotLocal); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                        }
                    }
                }
            }
            return;
        }

        // Unpromoted Named or SelfEntity slot (e.g., CRITERION objective or @s) -> direct RuntimeOps calls!
        boolean isSelf = sa.dst().holder() instanceof ScoreHolder.SelfEntity;
        switch (sa.op()) {
            case GET -> {
                Label unset = new Label();
                Label done = new Label();
                emitHasNonPromotedScore(c, isSelf, sa.dstHolderConstId(), sa.dstObjConstId());
                mv.visitJumpInsn(IFEQ, unset);
                emitReadNonPromotedScore(c, isSelf, sa.dstHolderConstId(), sa.dstObjConstId());
                mv.visitVarInsn(ISTORE, c.layout.lastResult);
                mv.visitInsn(ICONST_1);
                mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(unset);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                mv.visitLabel(done);
            }
            case ENABLE -> {
                if (isSelf) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    emitConstDynamic(mv, sa.dstObjConstId(), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "enableEntityTrigger",
                            "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
                } else {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitConstDynamic(mv, sa.dstHolderConstId(), "Ljava/lang/String;");
                    emitConstDynamic(mv, sa.dstObjConstId(), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "enableNamedTrigger",
                            "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
                }
                if (sa.captureResult()) {
                    mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                } else {
                    mv.visitInsn(POP);
                }
            }
            case RESET -> {
                if (isSelf) {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    mv.visitVarInsn(ALOAD, L_EXECUTOR);
                    emitConstDynamic(mv, sa.dstObjConstId(), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resetEntityScore",
                            "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
                } else {
                    mv.visitVarInsn(ALOAD, L_LEVEL);
                    emitConstDynamic(mv, sa.dstHolderConstId(), "Ljava/lang/String;");
                    emitConstDynamic(mv, sa.dstObjConstId(), "Ljava/lang/String;");
                    mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resetNamedScore",
                            "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
                }
                if (sa.captureResult()) {
                    mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                } else {
                    mv.visitInsn(POP);
                }
            }
            case SET, ASSIGN -> {
                emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                emitWriteNonPromotedScore(c, sa.dst(), sa.dstHolderConstId(), sa.dstObjConstId(), c.layout.scratchInt0);
                if (sa.captureResult()) {
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
            }
            case ADD, SUB, MUL, MIN, MAX -> {
                emitReadNonPromotedScore(c, isSelf, sa.dstHolderConstId(), sa.dstObjConstId());
                emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                switch (sa.op()) {
                    case ADD -> mv.visitInsn(IADD);
                    case SUB -> mv.visitInsn(ISUB);
                    case MUL -> mv.visitInsn(IMUL);
                    case MIN -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "min", "(II)I", false);
                    case MAX -> mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "max", "(II)I", false);
                    default -> {}
                }
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                emitWriteNonPromotedScore(c, sa.dst(), sa.dstHolderConstId(), sa.dstObjConstId(), c.layout.scratchInt0);
                if (sa.captureResult()) {
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
            }
            case DIV, MOD -> {
                emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                mv.visitVarInsn(ISTORE, c.layout.scratchInt1);
                Label zero = new Label();
                Label done = new Label();
                mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                mv.visitJumpInsn(IFEQ, zero);
                emitReadNonPromotedScore(c, isSelf, sa.dstHolderConstId(), sa.dstObjConstId());
                mv.visitVarInsn(ILOAD, c.layout.scratchInt1);
                mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math",
                        sa.op() == ScoreArithKind.DIV ? "floorDiv" : "floorMod", "(II)I", false);
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                emitWriteNonPromotedScore(c, sa.dst(), sa.dstHolderConstId(), sa.dstObjConstId(), c.layout.scratchInt0);
                if (sa.captureResult()) {
                    mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitJumpInsn(GOTO, done);
                mv.visitLabel(zero);
                if (sa.captureResult()) {
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                    mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                }
                mv.visitLabel(done);
            }
            case SWAP -> {
                if (sa.rhs() instanceof ScoreOperand.SlotRef sr) {
                    emitReadNonPromotedScore(c, isSelf, sa.dstHolderConstId(), sa.dstObjConstId());
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                    emitScoreOperandOntoStack(c, sa.rhs(), sa.rhsPromotedIdx(), sa.rhsHolderConstId(), sa.rhsObjConstId());
                    mv.visitVarInsn(ISTORE, c.layout.scratchInt1);
                    emitWriteNonPromotedScore(c, sa.dst(), sa.dstHolderConstId(), sa.dstObjConstId(), c.layout.scratchInt1);
                    if (sa.rhsPromotedIdx() >= 0) {
                        mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                        mv.visitVarInsn(ISTORE, c.layout.promotedSlot(sa.rhsPromotedIdx()));
                        emitMarkPromotedWritten(c, sa.rhsPromotedIdx());
                    } else {
                        emitWriteNonPromotedScore(c, sr.slot(), sa.rhsHolderConstId(), sa.rhsObjConstId(), c.layout.scratchInt0);
                    }
                    if (sa.captureResult()) {
                        mv.visitInsn(ICONST_1); mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                        mv.visitVarInsn(ILOAD, c.layout.scratchInt1); mv.visitVarInsn(ISTORE, c.layout.lastResult);
                    }
                }
            }
        }
    }

    private void emitHasNonPromotedScore(MethodEmitCtx c, boolean isSelf, int holderCid, int objCid) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (isSelf) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(c.mv, objCid, "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)Z", false);
        } else {
            emitConstDynamic(c.mv, holderCid, "Ljava/lang/String;");
            emitConstDynamic(c.mv, objCid, "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "hasNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)Z", false);
        }
    }

    private void emitReadNonPromotedScore(MethodEmitCtx c, boolean isSelf, int holderCid, int objCid) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (isSelf) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(c.mv, objCid, "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;)I", false);
        } else {
            emitConstDynamic(c.mv, holderCid, "Ljava/lang/String;");
            emitConstDynamic(c.mv, objCid, "Ljava/lang/String;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;)I", false);
        }
    }

    private void emitWriteNonPromotedScore(MethodEmitCtx c, ScoreSlot slot, int holderCid, int objCid, int valueLocal) {
        c.mv.visitVarInsn(ALOAD, L_LEVEL);
        if (slot.holder() instanceof ScoreHolder.SelfEntity) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(c.mv, objCid, "Ljava/lang/String;");
            c.mv.visitVarInsn(ILOAD, valueLocal);
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setEntityScore",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/String;I)V", false);
        } else {
            emitConstDynamic(c.mv, holderCid, "Ljava/lang/String;");
            emitConstDynamic(c.mv, objCid, "Ljava/lang/String;");
            c.mv.visitVarInsn(ILOAD, valueLocal);
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "setNamedScore",
                    "(" + abi.levelDesc() + "Ljava/lang/String;Ljava/lang/String;I)V", false);
        }
    }

    private void emitScoreOperandOntoStack(MethodEmitCtx c, ScoreOperand rhs, int rhsProm, int rhsHoldCid, int rhsObjCid) {
        switch (rhs) {
            case ScoreOperand.ConstInt ci -> pushInt(c.mv, ci.value());
            case ScoreOperand.MacroParam mp -> {
                emitMacroArgsOrNull(c);
                pushInt(c.mv, c.lf.paramIndex(mp.paramName()));
                c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsInt", "([Ljava/lang/Object;I)I", false);
            }
            case ScoreOperand.SlotRef sr -> {
                if (rhsProm >= 0) {
                    c.mv.visitVarInsn(ILOAD, c.layout.promotedSlot(rhsProm));
                } else {
                    boolean self = sr.slot().holder() instanceof ScoreHolder.SelfEntity;
                    emitReadNonPromotedScore(c, self, rhsHoldCid, rhsObjCid);
                }
            }
            case ScoreOperand.None ignored -> c.mv.visitInsn(ICONST_0);
        }
    }

    // ---- Storage / Entity / Teleport / Tag / Block / Pred / StoreCommit ----

    private void emitStorageAccess(MethodEmitCtx c, LoweredInst.StorageAccess st) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, st.nsConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, st.pathConstId(), "Ljava/lang/Object;");
        pushInt(mv, st.op().ordinal());
        emitConstDynamic(mv, st.valueConstId(), "Ljava/lang/Object;");
        mv.visitLdcInsn(st.scale());
        emitMacroArgsOrNull(c);
        emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "storageAccess",
                "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                        + "DDDLjava/lang/Object;Ljava/lang/Object;ILjava/lang/Object;D[Ljava/lang/Object;Ljava/lang/Object;)V", false);
        if (st.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitEntityRead(MethodEmitCtx c, LoweredInst.EntityRead er) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, er.targetConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, er.fieldConstId(), "Ljava/lang/Object;");
        mv.visitLdcInsn(er.scale());
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "readEntityField",
                "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                        + "DDDLjava/lang/Object;Ljava/lang/Object;D)I", false);
        mv.visitVarInsn(ISTORE, c.layout.tempLocal(er.dstLocal()));
        if (er.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitEntityWrite(MethodEmitCtx c, LoweredInst.EntityWrite ew) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, ew.targetConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, ew.fieldConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, ew.valueConstId(), "Ljava/lang/Object;");
        emitMacroArgsOrNull(c);
        emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "writeEntityField",
                "(" + abi.levelDesc() + abi.entityDesc()
                        + "DDDLjava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
    }

    private void emitEntityBatchWrite(MethodEmitCtx c, LoweredInst.EntityBatchWrite bw) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, bw.targetConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, bw.writesConstId(), "Ljava/lang/Object;");
        emitMacroArgsOrNull(c);
        emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "batchWriteEntityFields",
                "(" + abi.levelDesc() + abi.entityDesc()
                        + "DDDLjava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
    }

    private void emitTeleport(MethodEmitCtx c, LoweredInst.TeleportInst tp) {
        MethodVisitor mv = c.mv;
        emitEvalCoordToScratch(c, tp.pos());
        boolean hasRot = tp.rot() != null;
        if (hasRot) {
            emitEvalRotToScratch(c, tp.rot());
        }
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, tp.targetConstId(), "Ljava/lang/Object;");
        mv.visitVarInsn(DLOAD, c.layout.scratchDbl0);
        mv.visitVarInsn(DLOAD, c.layout.scratchDbl1);
        mv.visitVarInsn(DLOAD, c.layout.scratchDbl2);
        if (hasRot) {
            mv.visitVarInsn(FLOAD, c.layout.scratchFlt0);
            mv.visitVarInsn(FLOAD, c.layout.scratchFlt1);
            mv.visitInsn(ICONST_1);
        } else {
            mv.visitInsn(FCONST_0);
            mv.visitInsn(FCONST_0);
            mv.visitInsn(ICONST_0);
        }
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "teleportEntity",
                "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                        + "DDDLjava/lang/Object;DDDFFZ)V", false);
        if (tp.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitTag(MethodEmitCtx c, LoweredInst.TagInst tag) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, tag.targetConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, tag.tagConstId(), "Ljava/lang/String;");
        mv.visitInsn(tag.add() ? ICONST_1 : ICONST_0);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "modifyTag",
                "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc()
                        + "DDDLjava/lang/Object;Ljava/lang/String;Z)V", false);
        if (tag.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitBlockCheck(MethodEmitCtx c, LoweredInst.BlockCheck bc) {
        MethodVisitor mv = c.mv;
        emitEvalCoordToScratch(c, bc.pos());
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(DLOAD, c.layout.scratchDbl0);
        mv.visitVarInsn(DLOAD, c.layout.scratchDbl1);
        mv.visitVarInsn(DLOAD, c.layout.scratchDbl2);
        emitConstDynamic(mv, bc.matcherConstId(), "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "checkBlock",
                "(" + abi.levelDesc() + "DDDLjava/lang/Object;)Z", false);
        mv.visitVarInsn(ISTORE, c.layout.tempLocal(bc.dstLocal()));
    }

    private void emitPredCheck(MethodEmitCtx c, LoweredInst.PredCheck pc) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, pc.predConstId(), "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "evalPredicate",
                "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)Z", false);
        mv.visitVarInsn(ISTORE, c.layout.tempLocal(pc.dstLocal()));
    }

    private void emitStoreCommit(MethodEmitCtx c, LoweredInst.StoreCommit sc) {
        MethodVisitor mv = c.mv;
        int valLocal = sc.mode() == StoreMode.SUCCESS ? c.layout.lastSuccess : c.layout.lastResult;
        if (sc.promotedIdx() >= 0) {
            mv.visitVarInsn(ILOAD, valLocal);
            mv.visitVarInsn(ISTORE, c.layout.promotedSlot(sc.promotedIdx()));
            emitMarkPromotedWritten(c, sc.promotedIdx());
            return;
        }
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        emitConstDynamic(mv, sc.targetConstId(), "Ljava/lang/Object;");
        mv.visitVarInsn(ILOAD, valLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "commitStoreTarget",
                "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;I)V", false);
    }

    // ---- Inline Condition Branching ----

    private void emitCondBranch(MethodEmitCtx c, LoweredInst.CondBranch cb) {
        Label trueLbl = c.blockLabels[cb.trueBlockId()];
        Label falseLbl = c.blockLabels[cb.falseBlockId()];
        if (cb.writeCountToLastResult()) {
            // Terminal `execute if/unless <cond>` without `run`: capture exact match count (e.g. entity count!)
            emitCondCountOntoStack(c, cb.cond());
            c.mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
            if (cb.negated()) {
                c.mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                c.mv.visitJumpInsn(IFNE, falseLbl);
                c.mv.visitInsn(ICONST_1); c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                c.mv.visitInsn(ICONST_1); c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
                c.mv.visitJumpInsn(GOTO, trueLbl);
            } else {
                c.mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                c.mv.visitJumpInsn(IFLE, falseLbl);
                c.mv.visitInsn(ICONST_1); c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
                c.mv.visitVarInsn(ILOAD, c.layout.scratchInt0); c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
                c.mv.visitJumpInsn(GOTO, trueLbl);
            }
            return;
        }
        emitBranchOnCond(c, cb.cond(), cb.negated(), trueLbl, falseLbl);
    }

    private void emitBranchOnCond(MethodEmitCtx c, CondExpr cond, boolean negated, Label trueLbl, Label falseLbl) {
        MethodVisitor mv = c.mv;
        Label onTrue = negated ? falseLbl : trueLbl;
        Label onFalse = negated ? trueLbl : falseLbl;

        switch (cond) {
            case CondExpr.AlwaysTrue ignored -> mv.visitJumpInsn(GOTO, onTrue);
            case CondExpr.AlwaysFalse ignored -> mv.visitJumpInsn(GOTO, onFalse);
            case CondExpr.Not n -> emitBranchOnCond(c, n.inner(), !negated, trueLbl, falseLbl);
            case CondExpr.And a -> {
                for (int i = 0; i < a.terms().size(); i++) {
                    Label nextTerm = (i + 1 < a.terms().size()) ? new Label() : onTrue;
                    emitBranchOnCond(c, a.terms().get(i), false, nextTerm, onFalse);
                    if (i + 1 < a.terms().size()) mv.visitLabel(nextTerm);
                }
            }
            case CondExpr.Or o -> {
                for (int i = 0; i < o.terms().size(); i++) {
                    Label nextTerm = (i + 1 < o.terms().size()) ? new Label() : onFalse;
                    emitBranchOnCond(c, o.terms().get(i), false, onTrue, nextTerm);
                    if (i + 1 < o.terms().size()) mv.visitLabel(nextTerm);
                }
            }
            case CondExpr.ScoreMatches sm -> {
                int pIdx = c.lf.promotedIndexOf(sm.slot());
                if (pIdx >= 0) {
                    // Check presentMask bit -> ZERO HashMap call!
                    mv.visitVarInsn(LLOAD, c.layout.presentMask);
                    mv.visitLdcInsn(1L << pIdx);
                    mv.visitInsn(LAND);
                    mv.visitInsn(LCONST_0);
                    mv.visitInsn(LCMP);
                    mv.visitJumpInsn(IFEQ, onFalse);
                    mv.visitVarInsn(ILOAD, c.layout.promotedSlot(pIdx));
                } else {
                    emitHasScoreSlot(c, sm.slot());
                    mv.visitJumpInsn(IFEQ, onFalse);
                    emitReadScoreSlot(c, sm.slot());
                }
                mv.visitVarInsn(ISTORE, c.layout.scratchInt0);
                if (sm.range().min() != null) {
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    pushInt(mv, sm.range().min());
                    mv.visitJumpInsn(IF_ICMPLT, onFalse);
                }
                if (sm.range().max() != null) {
                    mv.visitVarInsn(ILOAD, c.layout.scratchInt0);
                    pushInt(mv, sm.range().max());
                    mv.visitJumpInsn(IF_ICMPGT, onFalse);
                }
                mv.visitJumpInsn(GOTO, onTrue);
            }
            case CondExpr.ScoreCompare sc -> {
                int lp = c.lf.promotedIndexOf(sc.lhs());
                int rp = c.lf.promotedIndexOf(sc.rhs());
                if (lp >= 0) {
                    mv.visitVarInsn(LLOAD, c.layout.presentMask);
                    mv.visitLdcInsn(1L << lp);
                    mv.visitInsn(LAND);
                    mv.visitInsn(LCONST_0);
                    mv.visitInsn(LCMP);
                    mv.visitJumpInsn(IFEQ, onFalse);
                } else {
                    emitHasScoreSlot(c, sc.lhs());
                    mv.visitJumpInsn(IFEQ, onFalse);
                }
                if (rp >= 0) {
                    mv.visitVarInsn(LLOAD, c.layout.presentMask);
                    mv.visitLdcInsn(1L << rp);
                    mv.visitInsn(LAND);
                    mv.visitInsn(LCONST_0);
                    mv.visitInsn(LCMP);
                    mv.visitJumpInsn(IFEQ, onFalse);
                } else {
                    emitHasScoreSlot(c, sc.rhs());
                    mv.visitJumpInsn(IFEQ, onFalse);
                }
                if (lp >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(lp));
                else emitReadScoreSlot(c, sc.lhs());
                if (rp >= 0) mv.visitVarInsn(ILOAD, c.layout.promotedSlot(rp));
                else emitReadScoreSlot(c, sc.rhs());
                int branchOp = switch (sc.op()) {
                    case LT -> IF_ICMPLT;
                    case LE -> IF_ICMPLE;
                    case EQ -> IF_ICMPEQ;
                    case GE -> IF_ICMPGE;
                    case GT -> IF_ICMPGT;
                };
                mv.visitJumpInsn(branchOp, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.BlockMatches bm -> {
                emitEvalCoordToScratch(c, bm.pos());
                int mCid = c.pool.add(bm.matcher());
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(DLOAD, c.layout.scratchDbl0);
                mv.visitVarInsn(DLOAD, c.layout.scratchDbl1);
                mv.visitVarInsn(DLOAD, c.layout.scratchDbl2);
                emitConstDynamic(mv, mCid, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "checkBlock",
                        "(" + abi.levelDesc() + "DDDLjava/lang/Object;)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.EntityExists ee -> {
                int sCid = c.pool.add(ee.selector());
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X);
                mv.visitVarInsn(DLOAD, L_Y);
                mv.visitVarInsn(DLOAD, L_Z);
                emitConstDynamic(mv, sCid, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "countEntities",
                        "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)I", false);
                mv.visitJumpInsn(IFGT, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.StorageExists se -> {
                int nsCid = c.pool.add(se.ns());
                int pCid = c.pool.add(se.path());
                mv.visitVarInsn(ALOAD, L_LEVEL);
                emitConstDynamic(mv, nsCid, "Ljava/lang/Object;");
                emitConstDynamic(mv, pCid, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "storageExists",
                        "(" + abi.levelDesc() + "Ljava/lang/Object;Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.EntityDataExists ede -> {
                int tCid = c.pool.add(ede.target());
                int pCid = c.pool.add(ede.path());
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X);
                mv.visitVarInsn(DLOAD, L_Y);
                mv.visitVarInsn(DLOAD, L_Z);
                emitConstDynamic(mv, tCid, "Ljava/lang/Object;");
                emitConstDynamic(mv, pCid, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "entityDataExists",
                        "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.PredicateRef pr -> {
                int prCid = c.pool.add(pr.predicateId());
                mv.visitVarInsn(ALOAD, L_STATE);
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(ALOAD, L_EXECUTOR);
                mv.visitVarInsn(DLOAD, L_X);
                mv.visitVarInsn(DLOAD, L_Y);
                mv.visitVarInsn(DLOAD, L_Z);
                emitConstDynamic(mv, prCid, "Ljava/lang/Object;");
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "evalPredicateById",
                        "(" + abi.execStateDesc() + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.ItemsMatch im -> {
                emitItemsMatchCount(c, im);
                mv.visitJumpInsn(IFGT, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.Loaded ld -> {
                emitEvalCoordToScratch(c, ld.pos());
                mv.visitVarInsn(ALOAD, L_LEVEL);
                mv.visitVarInsn(DLOAD, c.layout.scratchDbl0);
                mv.visitVarInsn(DLOAD, c.layout.scratchDbl1);
                mv.visitVarInsn(DLOAD, c.layout.scratchDbl2);
                mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "isChunkLoaded",
                        "(" + abi.levelDesc() + "DDD)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
            case CondExpr.InDimension dim -> {
                int dimCid = c.pool.add(dim.dimension().toString());
                emitConstDynamic(mv, dimCid, "Ljava/lang/String;");
                mv.visitVarInsn(ALOAD, L_DIM);
                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "equals", "(Ljava/lang/Object;)Z", false);
                mv.visitJumpInsn(IFNE, onTrue);
                mv.visitJumpInsn(GOTO, onFalse);
            }
        }
    }

    private void emitItemsMatchCount(MethodEmitCtx c, CondExpr.ItemsMatch im) {
        MethodVisitor mv = c.mv;
        int slotCid = c.pool.add(im.slotSpec());
        int predCid = c.pool.add(im.itemPredicate());
        if (im.isBlock()) {
            emitEvalCoordToScratch(c, im.blockPos());
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(DLOAD, c.layout.scratchDbl0);
            mv.visitVarInsn(DLOAD, c.layout.scratchDbl1);
            mv.visitVarInsn(DLOAD, c.layout.scratchDbl2);
            emitConstDynamic(mv, slotCid, "Ljava/lang/String;");
            emitConstDynamic(mv, predCid, "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "checkBlockItems",
                    "(" + abi.levelDesc() + "DDDLjava/lang/String;Ljava/lang/String;)I", false);
        } else {
            int targetCid = c.pool.add(im.entityTarget());
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X);
            mv.visitVarInsn(DLOAD, L_Y);
            mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(mv, targetCid, "Ljava/lang/Object;");
            emitConstDynamic(mv, slotCid, "Ljava/lang/String;");
            emitConstDynamic(mv, predCid, "Ljava/lang/String;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "checkEntityItems",
                    "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Ljava/lang/String;Ljava/lang/String;)I", false);
        }
    }

    /**
     * Emits an O(1) JVM {@code TABLESWITCH} (when dense: {@code max - min + 1 <= cases * 2 && <= 4096})
     * or O(log N) {@code LOOKUPSWITCH} (when sparse) for {@link LoweredInst.ScoreSwitchInst}.
     * Promoted dummy score slots read directly from JVM local {@code int} with {@code presentMask} guard!
     */
    private void emitScoreSwitchInst(MethodEmitCtx c, LoweredInst.ScoreSwitchInst sw) {
        MethodVisitor mv = c.mv;
        Label defaultLbl = c.blockLabels[sw.defaultBlockId()];
        int[] keys = sw.keys();
        if (keys.length == 0) {
            mv.visitJumpInsn(GOTO, defaultLbl);
            return;
        }

        // Load score value onto stack; if unset -> jump straight to defaultLbl!
        if (sw.promotedIdx() >= 0) {
            mv.visitVarInsn(LLOAD, c.layout.presentMask);
            mv.visitLdcInsn(1L << sw.promotedIdx());
            mv.visitInsn(LAND);
            mv.visitInsn(LCONST_0);
            mv.visitInsn(LCMP);
            mv.visitJumpInsn(IFEQ, defaultLbl);
            mv.visitVarInsn(ILOAD, c.layout.promotedSlot(sw.promotedIdx()));
        } else {
            boolean isSelf = sw.slot().holder() instanceof ScoreHolder.SelfEntity;
            emitHasNonPromotedScore(c, isSelf, sw.holderConstId(), sw.objConstId());
            mv.visitJumpInsn(IFEQ, defaultLbl);
            emitReadNonPromotedScore(c, isSelf, sw.holderConstId(), sw.objConstId());
        }

        Label[] caseLbls = new Label[keys.length];
        for (int i = 0; i < keys.length; i++) {
            caseLbls[i] = c.blockLabels[sw.targetBlockIds()[i]];
        }

        int min = keys[0];
        int max = keys[keys.length - 1];
        long span = (long) max - (long) min + 1L;
        if (span > 0 && span <= (long) keys.length * 2L && span <= 4096L) {
            // Dense integer dispatch -> O(1) JVM TABLESWITCH!
            Label[] table = new Label[(int) span];
            java.util.Arrays.fill(table, defaultLbl);
            for (int i = 0; i < keys.length; i++) {
                table[keys[i] - min] = caseLbls[i];
            }
            mv.visitTableSwitchInsn(min, max, defaultLbl, table);
        } else {
            // Sparse integer dispatch -> O(log N) JVM LOOKUPSWITCH!
            mv.visitLookupSwitchInsn(defaultLbl, keys, caseLbls);
        }
    }

    private void emitCondCountOntoStack(MethodEmitCtx c, CondExpr cond) {
        if (cond instanceof CondExpr.ItemsMatch im) {
            emitItemsMatchCount(c, im);
            return;
        }
        if (cond instanceof CondExpr.EntityExists ee) {
            int sCid = c.pool.add(ee.selector());
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            c.mv.visitVarInsn(DLOAD, L_X);
            c.mv.visitVarInsn(DLOAD, L_Y);
            c.mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(c.mv, sCid, "Ljava/lang/Object;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "countEntities",
                    "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)I", false);
            return;
        }
        Label t = new Label();
        Label f = new Label();
        Label done = new Label();
        emitBranchOnCond(c, cond, false, t, f);
        c.mv.visitLabel(t);
        c.mv.visitInsn(ICONST_1);
        c.mv.visitJumpInsn(GOTO, done);
        c.mv.visitLabel(f);
        c.mv.visitInsn(ICONST_0);
        c.mv.visitLabel(done);
    }

    private void emitHasScoreSlot(MethodEmitCtx c, ScoreSlot slot) {
        int objCid = c.pool.add(slot.objective());
        if (slot.holder() instanceof ScoreHolder.Named n) {
            int hCid = c.pool.add(n.name());
            emitHasNonPromotedScore(c, false, hCid, objCid);
        } else {
            emitHasNonPromotedScore(c, true, -1, objCid);
        }
    }

    private void emitReadScoreSlot(MethodEmitCtx c, ScoreSlot slot) {
        int objCid = c.pool.add(slot.objective());
        if (slot.holder() instanceof ScoreHolder.Named n) {
            int hCid = c.pool.add(n.name());
            emitReadNonPromotedScore(c, false, hCid, objCid);
        } else {
            emitReadNonPromotedScore(c, true, -1, objCid);
        }
    }

    // ---- ForkScope Loops ----

    private void emitForkLoopBegin(MethodEmitCtx c, LoweredInst.ForkLoopBegin flb) {
        MethodVisitor mv = c.mv;
        int base = c.layout.forkLoopBase(flb.loopId());
        int listSlot = base;
        int idxSlot = base + 1;
        int sizeSlot = base + 2;

        // List list = (onRelation != null) ? resolveEntityRelation(...) : selectEntities(...)
        if (flb.onRelation() != null) {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            emitConstDynamic(mv, flb.relationConstId(), "Ljava/lang/Object;");
            mv.visitInsn(flb.snapshotRequired() ? ICONST_1 : ICONST_0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "resolveEntityRelation",
                    "(" + abi.levelDesc() + abi.entityDesc() + "Ljava/lang/Object;Z)Ljava/util/List;", false);
        } else {
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X);
            mv.visitVarInsn(DLOAD, L_Y);
            mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(mv, flb.selectorConstId(), "Ljava/lang/Object;");
            mv.visitInsn(flb.snapshotRequired() ? ICONST_1 : ICONST_0);
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "selectEntities",
                    "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;Z)Ljava/util/List;", false);
        }
        mv.visitInsn(DUP);
        mv.visitVarInsn(ASTORE, listSlot);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "size", "()I", true);
        mv.visitInsn(DUP);
        mv.visitVarInsn(ISTORE, sizeSlot);
        mv.visitJumpInsn(IFEQ, c.blockLabels[flb.emptyBlockId()]);

        // Check remainingForks > 0
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingForks", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[flb.exitBlockId()]);

        mv.visitInsn(ICONST_0);
        mv.visitVarInsn(ISTORE, idxSlot);
        emitLoadForkIterationEntity(c, listSlot, idxSlot, flb.atEntity());
        mv.visitJumpInsn(GOTO, c.blockLabels[flb.bodyBlockId()]);
    }

    private void emitForkLoopNext(MethodEmitCtx c, LoweredInst.ForkLoopNext fln) {
        MethodVisitor mv = c.mv;
        int base = c.layout.forkLoopBase(fln.loopId());
        int listSlot = base;
        int idxSlot = base + 1;
        int sizeSlot = base + 2;
        String st = abi.execStateInternalName();

        // Exit if returned, out of quota, or out of forks
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
        mv.visitJumpInsn(IFNE, c.blockLabels[fln.exitBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingQuota", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[fln.exitBlockId()]);

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "remainingForks", "I");
        mv.visitJumpInsn(IFLE, c.blockLabels[fln.exitBlockId()]);

        mv.visitIincInsn(idxSlot, 1);
        mv.visitVarInsn(ILOAD, idxSlot);
        mv.visitVarInsn(ILOAD, sizeSlot);
        mv.visitJumpInsn(IF_ICMPGE, c.blockLabels[fln.exitBlockId()]);

        emitLoadForkIterationEntity(c, listSlot, idxSlot, fln.atEntity());
        mv.visitJumpInsn(GOTO, c.blockLabels[fln.bodyBlockId()]);
    }

    private void emitLoadForkIterationEntity(MethodEmitCtx c, int listSlot, int idxSlot, boolean atEntity) {
        MethodVisitor mv = c.mv;
        // state.remainingForks--
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitInsn(DUP);
        mv.visitFieldInsn(GETFIELD, abi.execStateInternalName(), "remainingForks", "I");
        mv.visitInsn(ICONST_1);
        mv.visitInsn(ISUB);
        mv.visitFieldInsn(PUTFIELD, abi.execStateInternalName(), "remainingForks", "I");

        // executor = (Entity) list.get(idx)
        mv.visitVarInsn(ALOAD, listSlot);
        mv.visitVarInsn(ILOAD, idxSlot);
        mv.visitMethodInsn(INVOKEINTERFACE, "java/util/List", "get", "(I)Ljava/lang/Object;", true);
        if (!abi.entityInternalName().equals("java/lang/Object")) {
            mv.visitTypeInsn(CHECKCAST, abi.entityInternalName());
        }
        mv.visitVarInsn(ASTORE, L_EXECUTOR);
        if (atEntity) {
            emitLoadPosRotFromEntityLocal(c, L_EXECUTOR);
        }
    }

    private void emitLoadPosRotFromEntityLocal(MethodEmitCtx c, int entityLocal) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, entityLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityX", "(" + abi.entityDesc() + ")D", false);
        mv.visitVarInsn(DSTORE, L_X);
        mv.visitVarInsn(ALOAD, entityLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityY", "(" + abi.entityDesc() + ")D", false);
        mv.visitVarInsn(DSTORE, L_Y);
        mv.visitVarInsn(ALOAD, entityLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityZ", "(" + abi.entityDesc() + ")D", false);
        mv.visitVarInsn(DSTORE, L_Z);
        mv.visitVarInsn(ALOAD, entityLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityYaw", "(" + abi.entityDesc() + ")F", false);
        mv.visitVarInsn(FSTORE, L_YAW);
        mv.visitVarInsn(ALOAD, entityLocal);
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "getEntityPitch", "(" + abi.entityDesc() + ")F", false);
        mv.visitVarInsn(FSTORE, L_PITCH);
    }

    // ---- TailLoop with Hoisted Invariant sin/cos Forward Step Vector ----

    private void emitTailLoopBegin(MethodEmitCtx c, LoweredInst.TailLoopBegin tlb) {
        int base = c.layout.tailLoopBase(tlb.loopId());
        // Initialize recursive-iteration flag to 0 (iteration 0 is the outer function invocation)
        c.mv.visitInsn(ICONST_0);
        c.mv.visitVarInsn(ISTORE, base + 6);
        if (tlb.hoistLocalStep()) {
            // Compute (dx, dy, dz) ONCE before entering the loop using pure JVM Math.sin/Math.cos intrinsics!
            CoordExpr pos = tlb.stepDelta().positioned();
            emitComputeLocalStepInline(c, pos.x().value(), pos.y().value(), pos.z().value(), base, base + 2, base + 4);
        }
        c.mv.visitJumpInsn(GOTO, c.blockLabels[tlb.bodyBlockId()]);
    }

    private void emitTailLoopStep(MethodEmitCtx c, LoweredInst.TailLoopStep tls) {
        MethodVisitor mv = c.mv;
        int base = c.layout.tailLoopBase(tls.loopId());
        // Mark that subsequent iterations represent recursive self-calls (iter > 0)
        mv.visitInsn(ICONST_1);
        mv.visitVarInsn(ISTORE, base + 6);

        if (tls.hoistLocalStep()) {
            // 3 pure scalar DADD instructions — ZERO trig inside the hot raycast loop!
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, base);     mv.visitInsn(DADD); mv.visitVarInsn(DSTORE, L_X);
            mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, base + 2); mv.visitInsn(DADD); mv.visitVarInsn(DSTORE, L_Y);
            mv.visitVarInsn(DLOAD, L_Z); mv.visitVarInsn(DLOAD, base + 4); mv.visitInsn(DADD); mv.visitVarInsn(DSTORE, L_Z);
        } else if (!tls.stepDelta().isNoOp()) {
            emitCtxApplyDelta(c, tls.stepDelta());
        }
        mv.visitJumpInsn(GOTO, c.blockLabels[tls.bodyBlockId()]);
    }

    /**
     * Emits exact Minecraft local-coordinate delta math matching {@link CoordExpr#computeLocalDelta}
     * bit-for-bit using pure {@code java/lang/Math.cos}/{@code sin} intrinsics (zero heap allocation!).
     */
    private void emitComputeLocalStepInline(
            MethodEmitCtx c,
            double lx, double ly, double lz,
            int dstDx, int dstDy, int dstDz
    ) {
        MethodVisitor mv = c.mv;
        double deg2rad = Math.PI / 180.0;

        // Fast exact formula when lx == 0 && ly == 0 (standard forward raycast `^ ^ ^d`)!
        if (lx == 0.0 && ly == 0.0) {
            // float f = (float) Math.cos((yaw + 90.0f) * deg2rad);
            mv.visitVarInsn(FLOAD, L_YAW);
            mv.visitLdcInsn(90.0f);
            mv.visitInsn(FADD);
            mv.visitInsn(F2D);
            mv.visitLdcInsn(deg2rad);
            mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "cos", "(D)D", false);
            mv.visitInsn(D2F);
            mv.visitVarInsn(FSTORE, c.layout.scratchFlt0); // f

            // float g = (float) Math.sin((yaw + 90.0f) * deg2rad);
            mv.visitVarInsn(FLOAD, L_YAW);
            mv.visitLdcInsn(90.0f);
            mv.visitInsn(FADD);
            mv.visitInsn(F2D);
            mv.visitLdcInsn(deg2rad);
            mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "sin", "(D)D", false);
            mv.visitInsn(D2F);
            mv.visitVarInsn(FSTORE, c.layout.scratchFlt1); // g

            // float h = (float) Math.cos(-pitch * deg2rad);
            mv.visitVarInsn(FLOAD, L_PITCH);
            mv.visitInsn(FNEG);
            mv.visitInsn(F2D);
            mv.visitLdcInsn(deg2rad);
            mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "cos", "(D)D", false);
            mv.visitInsn(D2F);
            // keep h in scratchDbl0 as double? Wait: f * h in CoordExpr.computeLocalDelta is FLOAT * FLOAT -> F2D!
            // Let's match exact float arithmetic: (double)(f * h) * lz!
            mv.visitInsn(DUP); // [h, h]
            mv.visitVarInsn(FLOAD, c.layout.scratchFlt0); // [h, h, f]
            mv.visitInsn(FMUL); // [h, f*h]
            mv.visitInsn(F2D);
            mv.visitLdcInsn(lz);
            mv.visitInsn(DMUL);
            mv.visitVarInsn(DSTORE, dstDx); // dx = ((double)(f * h)) * lz

            mv.visitVarInsn(FLOAD, c.layout.scratchFlt1); // [h, g]
            mv.visitInsn(FMUL); // [g*h]
            mv.visitInsn(F2D);
            mv.visitLdcInsn(lz);
            mv.visitInsn(DMUL);
            mv.visitVarInsn(DSTORE, dstDz); // dz = ((double)(g * h)) * lz

            // float i = (float) Math.sin(-pitch * deg2rad); dy = ((double) i) * lz
            mv.visitVarInsn(FLOAD, L_PITCH);
            mv.visitInsn(FNEG);
            mv.visitInsn(F2D);
            mv.visitLdcInsn(deg2rad);
            mv.visitInsn(DMUL);
            mv.visitMethodInsn(INVOKESTATIC, "java/lang/Math", "sin", "(D)D", false);
            mv.visitInsn(D2F);
            mv.visitInsn(F2D);
            mv.visitLdcInsn(lz);
            mv.visitInsn(DMUL);
            mv.visitVarInsn(DSTORE, dstDy);
            return;
        }

        // General ^lx ^ly ^lz using CoordExpr.computeLocalDelta (pure math in :mcf-ir, zero MC deps)
        mv.visitVarInsn(FLOAD, L_YAW);
        mv.visitVarInsn(FLOAD, L_PITCH);
        mv.visitLdcInsn(lx);
        mv.visitLdcInsn(ly);
        mv.visitLdcInsn(lz);
        mv.visitMethodInsn(INVOKESTATIC, Type.getInternalName(CoordExpr.class), "computeLocalDelta", "(FFDDD)[D", false);
        mv.visitInsn(DUP); mv.visitInsn(ICONST_0); mv.visitInsn(DALOAD); mv.visitVarInsn(DSTORE, dstDx);
        mv.visitInsn(DUP); mv.visitInsn(ICONST_1); mv.visitInsn(DALOAD); mv.visitVarInsn(DSTORE, dstDy);
        mv.visitInsn(ICONST_2); mv.visitInsn(DALOAD); mv.visitVarInsn(DSTORE, dstDz);
    }

    // ---- Inter-Function / #Tag / Macro Calls via INVOKEDYNAMIC (MutableCallSite + SwitchPoint) ----

    private void emitDirectCall(MethodEmitCtx c, LoweredInst.DirectCall dc) {
        emitClearStateReturn(c);
        MutableCallSite mcs = c.resolver.resolveDirectCallSite(dc.target());
        int csConstId = c.pool.addUnique(mcs);
        pushMethodParams(c.mv, false);
        c.mv.visitInvokeDynamicInsn("call_" + sanitizeName(dc.target().path()), abi.plainMethodDesc(), CALLSITE_BSM, csConstId);
        if (!dc.captureResult()) {
            emitClearStateReturn(c);
        }
    }

    private void emitTagCall(MethodEmitCtx c, LoweredInst.TagCall tc) {
        emitClearStateReturn(c);
        MutableCallSite mcs = c.resolver.resolveTagCallSite(tc.tagId());
        int csConstId = c.pool.addUnique(mcs);
        pushMethodParams(c.mv, false);
        c.mv.visitInvokeDynamicInsn("tag_" + sanitizeName(tc.tagId().path()), abi.plainMethodDesc(), CALLSITE_BSM, csConstId);
        if (!tc.captureResult()) {
            emitClearStateReturn(c);
        }
    }

    private void emitParamMacroInvoke(MethodEmitCtx c, LoweredInst.ParamMacroInvoke pm) {
        MethodVisitor mv = c.mv;
        emitClearStateReturn(c);

        MutableCallSite mcs = c.resolver.resolveMacroCallSite(pm.target());
        int csConstId = c.pool.addUnique(mcs);

        if (pm.staticArgsConstId() >= 0) {
            // Static inline-compound monomorphization fast path:
            // ZERO runtime CompoundTag parsing, ZERO Object[] allocation — single ConstantDynamic load!
            pushMethodParams(mv, false);
            emitConstDynamic(mv, pm.staticArgsConstId(), "[Ljava/lang/Object;");
            mv.visitInvokeDynamicInsn("macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), CALLSITE_BSM, csConstId);
        } else {
            // Dynamic storage / entity / score / outer-macro arg extraction
            mv.visitVarInsn(ALOAD, L_LEVEL);
            mv.visitVarInsn(ALOAD, L_EXECUTOR);
            mv.visitVarInsn(DLOAD, L_X);
            mv.visitVarInsn(DLOAD, L_Y);
            mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(mv, pm.descConstId(), "Ljava/lang/Object;");
            emitMacroArgsOrNull(c);
            emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
            mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "extractMacroArgs",
                    "(" + abi.levelDesc() + abi.entityDesc()
                            + "DDDLjava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)[Ljava/lang/Object;", false);
            mv.visitVarInsn(ASTORE, c.layout.scratchRef0);

            pushMethodParams(mv, false);
            mv.visitVarInsn(ALOAD, c.layout.scratchRef0);
            mv.visitTypeInsn(CHECKCAST, "[Ljava/lang/Object;");
            mv.visitInvokeDynamicInsn("macro_" + sanitizeName(pm.target().path()), abi.macroMethodDesc(), CALLSITE_BSM, csConstId);
        }
        if (!pm.captureResult()) {
            emitClearStateReturn(c);
        }
    }

    private void emitDynamicMacroInvoke(MethodEmitCtx c, LoweredInst.DynamicMacroInvoke dm) {
        MethodVisitor mv = c.mv;
        emitClearStateReturn(c);
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, dm.descConstId(), "Ljava/lang/Object;");
        emitMacroArgsOrNull(c);
        emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeDynamicMacro",
                "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
        if (!dm.captureResult()) {
            emitClearStateReturn(c);
        }
    }

    private void emitVisualAudioInvoke(MethodEmitCtx c, LoweredInst.VisualAudioInvoke va) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        pushInt(mv, va.kind().ordinal());
        emitConstDynamic(mv, va.actionConstId(), "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeVisualAudio",
                "(" + abi.execStateDesc() + abi.levelDesc() + "ILjava/lang/Object;)V", false);
        if (va.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitMacroOpaqueInvoke(MethodEmitCtx c, LoweredInst.MacroOpaqueInvoke mo) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, mo.templateConstId(), "Ljava/lang/Object;");
        emitConstDynamic(mv, mo.paramNamesConstId(), "Ljava/lang/Object;");
        emitMacroArgsOrNull(c);
        emitConstDynamic(mv, c.paramNamesConstId, "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeMacroTemplateLine",
                "(" + abi.execStateDesc() + abi.levelDesc()
                        + "Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;)V", false);
        if (mo.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitOpaqueInvoke(MethodEmitCtx c, LoweredInst.OpaqueInvoke oi) {
        MethodVisitor mv = c.mv;
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        emitConstDynamic(mv, oi.actionConstId(), "Ljava/lang/Object;");
        mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "invokeOpaque",
                "(" + abi.execStateDesc() + abi.levelDesc() + "Ljava/lang/Object;)V", false);
        if (oi.captureResult()) emitCopyStateLastResultToLocals(c);
    }

    private void emitBranchIfCalleeReturned(MethodEmitCtx c, LoweredInst.BranchIfCalleeReturned br) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "hasReturned", "Z");
        mv.visitJumpInsn(IFEQ, c.blockLabels[br.noReturnBlockId()]);

        // Callee returned! Capture (returnSuccess, returnValue) into (lastSuccess, lastResult) and clear hasReturned.
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "returnSuccess", "Z");
        mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitFieldInsn(GETFIELD, st, "returnValue", "I");
        mv.visitVarInsn(ISTORE, c.layout.lastResult);
        emitClearStateReturn(c);
        mv.visitJumpInsn(GOTO, c.blockLabels[br.returnedBlockId()]);
    }

    private void emitReturnInst(MethodEmitCtx c, LoweredInst.ReturnInst ri) {
        MethodVisitor mv = c.mv;
        String st = abi.execStateInternalName();

        // Exact MC 1.20.3+ semantics for non-propagating tail recursion (`function self` without `return run`):
        // If iterFlag != 0 (we are in a recursive self-call iteration), `/return` exits the loop
        // WITHOUT propagating return state to the outer caller!
        if (ri.nonPropTailLoopId() >= 0) {
            int iterFlagSlot = c.layout.tailLoopBase(ri.nonPropTailLoopId()) + 6;
            Label doOuterReturn = new Label();
            mv.visitVarInsn(ILOAD, iterFlagSlot);
            mv.visitJumpInsn(IFEQ, doOuterReturn);
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
            mv.visitJumpInsn(GOTO, c.blockLabels[ri.exitBlockId()]);
            mv.visitLabel(doOuterReturn);
        }

        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitInsn(ICONST_1);
        mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");

        if (ri.fromLastResult()) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ILOAD, c.layout.lastSuccess);
            mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitVarInsn(ILOAD, c.layout.lastResult);
            mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        } else if (ri.isFail()) {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_0);
            mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        } else {
            mv.visitVarInsn(ALOAD, L_STATE);
            mv.visitInsn(ICONST_1);
            mv.visitFieldInsn(PUTFIELD, st, "returnSuccess", "Z");
            mv.visitVarInsn(ALOAD, L_STATE);
            emitValueExprAsInt(c, ri.value());
            mv.visitFieldInsn(PUTFIELD, st, "returnValue", "I");
        }
        mv.visitJumpInsn(GOTO, c.blockLabels[ri.exitBlockId()]);
    }

    // ---- Expression & Utility Emitters ----

    private void emitEvalCoordToScratch(MethodEmitCtx c, CoordExpr coord) {
        MethodVisitor mv = c.mv;
        if (coord.isPureLocal()) {
            // Compute local step inline (supports both constant and macro ^$(x) ^$(y) ^$(z))
            if (!coord.usesMacro()) {
                emitComputeLocalStepInline(c, coord.x().value(), coord.y().value(), coord.z().value(),
                        c.layout.scratchDbl0, c.layout.scratchDbl1, c.layout.scratchDbl2);
            } else {
                mv.visitVarInsn(FLOAD, L_YAW);
                mv.visitVarInsn(FLOAD, L_PITCH);
                emitCoordComponentVal(c, coord.x());
                emitCoordComponentVal(c, coord.y());
                emitCoordComponentVal(c, coord.z());
                mv.visitMethodInsn(INVOKESTATIC, Type.getInternalName(CoordExpr.class), "computeLocalDelta", "(FFDDD)[D", false);
                mv.visitInsn(DUP); mv.visitInsn(ICONST_0); mv.visitInsn(DALOAD); mv.visitVarInsn(DSTORE, c.layout.scratchDbl0);
                mv.visitInsn(DUP); mv.visitInsn(ICONST_1); mv.visitInsn(DALOAD); mv.visitVarInsn(DSTORE, c.layout.scratchDbl1);
                mv.visitInsn(ICONST_2); mv.visitInsn(DALOAD); mv.visitVarInsn(DSTORE, c.layout.scratchDbl2);
            }
            mv.visitVarInsn(DLOAD, L_X); mv.visitVarInsn(DLOAD, c.layout.scratchDbl0); mv.visitInsn(DADD); mv.visitVarInsn(DSTORE, c.layout.scratchDbl0);
            mv.visitVarInsn(DLOAD, L_Y); mv.visitVarInsn(DLOAD, c.layout.scratchDbl1); mv.visitInsn(DADD); mv.visitVarInsn(DSTORE, c.layout.scratchDbl1);
            mv.visitVarInsn(DLOAD, L_Z); mv.visitVarInsn(DLOAD, c.layout.scratchDbl2); mv.visitInsn(DADD); mv.visitVarInsn(DSTORE, c.layout.scratchDbl2);
            return;
        }
        emitSingleCoordAxis(c, coord.x(), L_X, c.layout.scratchDbl0);
        emitSingleCoordAxis(c, coord.y(), L_Y, c.layout.scratchDbl1);
        emitSingleCoordAxis(c, coord.z(), L_Z, c.layout.scratchDbl2);
    }

    private void emitSingleCoordAxis(MethodEmitCtx c, CoordExpr.CoordComponent comp, int ctxLocal, int dstLocal) {
        MethodVisitor mv = c.mv;
        if (comp.kind() == CoordExpr.CoordKind.RELATIVE) {
            mv.visitVarInsn(DLOAD, ctxLocal);
            if (comp.isMacro() || comp.value() != 0.0) {
                emitCoordComponentVal(c, comp);
                mv.visitInsn(DADD);
            }
            mv.visitVarInsn(DSTORE, dstLocal);
        } else {
            emitCoordComponentVal(c, comp);
            mv.visitVarInsn(DSTORE, dstLocal);
        }
    }

    private void emitCoordComponentVal(MethodEmitCtx c, CoordExpr.CoordComponent comp) {
        if (comp.isMacro()) {
            emitMacroArgsOrNull(c);
            pushInt(c.mv, c.lf.paramIndex(comp.macroParam()));
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsDouble", "([Ljava/lang/Object;I)D", false);
        } else {
            c.mv.visitLdcInsn(comp.value());
        }
    }

    private void emitEvalRotToScratch(MethodEmitCtx c, RotExpr rot) {
        emitSingleRotAxis(c, rot.yaw(), L_YAW, c.layout.scratchFlt0);
        emitSingleRotAxis(c, rot.pitch(), L_PITCH, c.layout.scratchFlt1);
    }

    private void emitSingleRotAxis(MethodEmitCtx c, RotExpr.RotComponent comp, int ctxLocal, int dstLocal) {
        MethodVisitor mv = c.mv;
        if (comp.relative()) {
            mv.visitVarInsn(FLOAD, ctxLocal);
            if (comp.isMacro() || comp.value() != 0.0f) {
                emitRotComponentVal(c, comp);
                mv.visitInsn(FADD);
            }
            mv.visitVarInsn(FSTORE, dstLocal);
        } else {
            emitRotComponentVal(c, comp);
            mv.visitVarInsn(FSTORE, dstLocal);
        }
    }

    private void emitRotComponentVal(MethodEmitCtx c, RotExpr.RotComponent comp) {
        if (comp.isMacro()) {
            emitMacroArgsOrNull(c);
            pushInt(c.mv, c.lf.paramIndex(comp.macroParam()));
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsFloat", "([Ljava/lang/Object;I)F", false);
        } else {
            c.mv.visitLdcInsn(comp.value());
        }
    }

    private void emitValueExprAsInt(MethodEmitCtx c, ValueExpr val) {
        if (val == null) { c.mv.visitInsn(ICONST_0); return; }
        switch (val) {
            case ValueExpr.IntConst ic -> pushInt(c.mv, ic.value());
            case ValueExpr.DoubleConst dc -> pushInt(c.mv, (int) dc.value());
            case ValueExpr.BoolConst bc -> c.mv.visitInsn(bc.value() ? ICONST_1 : ICONST_0);
            case ValueExpr.MacroParamRef mp -> {
                emitMacroArgsOrNull(c);
                pushInt(c.mv, c.lf.paramIndex(mp.paramName()));
                c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "macroArgAsInt", "([Ljava/lang/Object;I)I", false);
            }
            case ValueExpr.ScoreVal sv -> {
                int p = c.lf.promotedIndexOf(sv.slot());
                if (p >= 0) c.mv.visitVarInsn(ILOAD, c.layout.promotedSlot(p));
                else emitReadScoreSlot(c, sv.slot());
            }
            default -> c.mv.visitInsn(ICONST_0);
        }
    }

    private void emitResolveEntityOntoStack(MethodEmitCtx c, EntityRef ref) {
        if (ref instanceof EntityRef.Self || ref instanceof EntityRef.EntityLocal) {
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
        } else if (ref instanceof EntityRef.SingleSelector ss) {
            int sCid = c.pool.add(ss.selector());
            c.mv.visitVarInsn(ALOAD, L_LEVEL);
            c.mv.visitVarInsn(ALOAD, L_EXECUTOR);
            c.mv.visitVarInsn(DLOAD, L_X);
            c.mv.visitVarInsn(DLOAD, L_Y);
            c.mv.visitVarInsn(DLOAD, L_Z);
            emitConstDynamic(c.mv, sCid, "Ljava/lang/Object;");
            c.mv.visitMethodInsn(INVOKESTATIC, abi.runtimeOpsOwner(), "selectSingleEntity",
                    "(" + abi.levelDesc() + abi.entityDesc() + "DDDLjava/lang/Object;)" + abi.entityDesc(), false);
        }
    }

    private void emitClearStateReturn(MethodEmitCtx c) {
        String st = abi.execStateInternalName();
        c.mv.visitVarInsn(ALOAD, L_STATE);
        c.mv.visitInsn(ICONST_0);
        c.mv.visitFieldInsn(PUTFIELD, st, "hasReturned", "Z");
    }

    private void emitCopyStateLastResultToLocals(MethodEmitCtx c) {
        String st = abi.execStateInternalName();
        c.mv.visitVarInsn(ALOAD, L_STATE);
        c.mv.visitFieldInsn(GETFIELD, st, "lastSuccess", "Z");
        c.mv.visitVarInsn(ISTORE, c.layout.lastSuccess);
        c.mv.visitVarInsn(ALOAD, L_STATE);
        c.mv.visitFieldInsn(GETFIELD, st, "lastResult", "I");
        c.mv.visitVarInsn(ISTORE, c.layout.lastResult);
    }

    private void emitMacroArgsOrNull(MethodEmitCtx c) {
        if (c.isMacro) c.mv.visitVarInsn(ALOAD, L_MACRO);
        else c.mv.visitInsn(ACONST_NULL);
    }

    private static void emitConstDynamic(MethodVisitor mv, int constId, String descriptor) {
        mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, constId));
    }

    private static void pushMethodParams(MethodVisitor mv, boolean includeMacroArgs) {
        mv.visitVarInsn(ALOAD, L_STATE);
        mv.visitVarInsn(ALOAD, L_LEVEL);
        mv.visitVarInsn(ALOAD, L_EXECUTOR);
        mv.visitVarInsn(DLOAD, L_X);
        mv.visitVarInsn(DLOAD, L_Y);
        mv.visitVarInsn(DLOAD, L_Z);
        mv.visitVarInsn(FLOAD, L_YAW);
        mv.visitVarInsn(FLOAD, L_PITCH);
        mv.visitVarInsn(ILOAD, L_FLAGS);
        mv.visitVarInsn(ALOAD, L_DIM);
        if (includeMacroArgs) {
            mv.visitVarInsn(ALOAD, L_MACRO);
        }
    }

    private static void pushInt(MethodVisitor mv, int v) {
        if (v >= -1 && v <= 5) mv.visitInsn(ICONST_0 + v);
        else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) mv.visitIntInsn(BIPUSH, v);
        else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) mv.visitIntInsn(SIPUSH, v);
        else mv.visitLdcInsn(v);
    }

    private static String makeClassName(ResourceId id) {
        return HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "Gen$" + sanitizeName(id.namespace()) + "$" + sanitizeName(id.path())
                + "$" + CLASS_SEQ.getAndIncrement();
    }

    private static String sanitizeName(String s) {
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            sb.append(Character.isJavaIdentifierPart(ch) ? ch : '_');
        }
        return sb.toString();
    }

    private static final class MethodEmitCtx {
        final MethodVisitor mv;
        final LoweredFunction lf;
        final LocalLayout layout;
        final ConstPool.Builder pool;
        final CallSiteResolver resolver;
        final Label[] blockLabels;
        final boolean isMacro;
        final int paramNamesConstId;

        MethodEmitCtx(
                MethodVisitor mv,
                LoweredFunction lf,
                LocalLayout layout,
                ConstPool.Builder pool,
                CallSiteResolver resolver,
                Label[] blockLabels,
                boolean isMacro,
                int paramNamesConstId
        ) {
            this.mv = mv;
            this.lf = lf;
            this.layout = layout;
            this.pool = pool;
            this.resolver = resolver;
            this.blockLabels = blockLabels;
            this.isMacro = isMacro;
            this.paramNamesConstId = paramNamesConstId;
        }
    }

    private static final class LocalLayout {
        final int lastSuccess;
        final int lastResult;
        final int dirtyMask;   // long (2 slots)
        final int presentMask; // long (2 slots)
        final int promotedBase;
        final int tempBase;
        final int ctxSaveStart;
        final int forkStart;
        final int tailStart;
        final int scratchInt0;
        final int scratchInt1;
        final int scratchDbl0; // 2 slots
        final int scratchDbl1; // 2 slots
        final int scratchDbl2; // 2 slots
        final int scratchFlt0;
        final int scratchFlt1;
        final int scratchRef0;

        LocalLayout(boolean isMacro, LoweredFunction lf) {
            int next = isMacro ? (L_MACRO + 1) : (L_DIM + 1);
            this.lastSuccess = next++;
            this.lastResult = next++;
            this.dirtyMask = next; next += 2;
            this.presentMask = next; next += 2;
            this.promotedBase = next; next += lf.promotedSlots().size();
            this.tempBase = next; next += lf.tempLocalCount();
            this.ctxSaveStart = next; next += lf.ctxSaveSlotCount() * 11;
            this.forkStart = next; next += lf.forkLoopCount() * 3;
            this.tailStart = next; next += lf.tailLoopCount() * 7;
            this.scratchInt0 = next++;
            this.scratchInt1 = next++;
            this.scratchDbl0 = next; next += 2;
            this.scratchDbl1 = next; next += 2;
            this.scratchDbl2 = next; next += 2;
            this.scratchFlt0 = next++;
            this.scratchFlt1 = next++;
            this.scratchRef0 = next++;
        }

        int promotedSlot(int idx) { return promotedBase + idx; }
        int tempLocal(int idx) { return tempBase + idx; }
        int ctxSaveBase(int saveSlot) { return ctxSaveStart + saveSlot * 11; }
        int forkLoopBase(int loopId) { return forkStart + loopId * 3; }
        int tailLoopBase(int loopId) { return tailStart + loopId * 7; }
    }

    /**
     * ClassWriter with safe {@code getCommonSuperClass} fallback so adapters targeting
     * external MC runtime types compile cleanly without forcing class loading.
     */
    private static final class SafeClassWriter extends ClassWriter {
        SafeClassWriter() {
            super(COMPUTE_FRAMES);
        }

        @Override
        protected String getCommonSuperClass(String type1, String type2) {
            try {
                return super.getCommonSuperClass(type1, type2);
            } catch (RuntimeException ex) {
                return "java/lang/Object";
            }
        }
    }
}
