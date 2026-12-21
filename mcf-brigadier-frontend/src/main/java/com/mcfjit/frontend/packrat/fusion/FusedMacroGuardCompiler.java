package com.mcfjit.frontend.packrat.fusion;

import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer;
import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineRuntimeHelper;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.NbtValue;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.objectweb.asm.Opcodes.*;

/**
 * OW2 ASM Java 21 ({@code V21}) compiler generating unloadable non-{@code STRONG} hidden classes
 * implementing {@link FusedMacroGuard} (Phase-1 standalone guard + hole extractor) and
 * {@link FusedMacroInvoker} (direct Phase-1 → {@code condy MethodHandle.invokeExact} → Phase-2
 * Orthogonal IR v2 bytecode fusion).
 * <p>
 * Supports BOTH single-line stabilized macros AND multi-line atomic macro functions where ALL
 * lines' guards &amp; holes are hoisted into Phase 1 before executing a single IR instruction
 * (preserving 100% Vanilla atomic failure semantics with zero rollback overhead).
 */
public final class FusedMacroGuardCompiler {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final AtomicLong CLASS_SEQ = new AtomicLong(0);
    private static final String GENERATED_CLASS_PREFIX = "com/mcfjit/frontend/packrat/fusion/GeneratedFusedMacro$";

    private static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    private static final String GUARD_IFACE = Type.getInternalName(FusedMacroGuard.class);
    private static final String INVOKER_IFACE = Type.getInternalName(FusedMacroInvoker.class);
    private static final String HELPER_INTERNAL = Type.getInternalName(FusedMacroRuntimeHelper.class);
    private static final String SPINE_HELPER_INTERNAL = Type.getInternalName(SpineRuntimeHelper.class);

    private static final String STATE_DESC = Type.getDescriptor(IncrementalParseState.class);
    private static final String TRACKED_INPUT_DESC = Type.getDescriptor(TrackedInput.class);
    private static final String CMD_INPUT_INTERNAL = Type.getInternalName(CommandTrackedInput.class);
    private static final String CMD_INPUT_DESC = Type.getDescriptor(CommandTrackedInput.class);
    private static final String UNPACKER_DESC = Type.getDescriptor(McArgUnpacker.class);
    private static final String EDIT_BUILDER_DESC = Type.getDescriptor(TemplateEditBuilder.class);
    private static final String EXP_RESULT_INTERNAL = Type.getInternalName(TemplateEditBuilder.ExpansionResult.class);
    private static final String EXP_RESULT_DESC = Type.getDescriptor(TemplateEditBuilder.ExpansionResult.class);
    private static final String CMD_NODE_DESC = Type.getDescriptor(CommandNode.class);
    private static final String ARG_NODE_DESC = Type.getDescriptor(ArgumentCommandNode.class);
    private static final String NAMED_RULE_DESC = Type.getDescriptor(NamedRule.class);
    private static final String HOLE_SPEC_DESC = Type.getDescriptor(SpineHoleSpec.class);
    private static final String LOCAL_SPAN_DESC = Type.getDescriptor(LocalSpanSpec.class);
    private static final String LOCAL_CACHE_INTERNAL = Type.getInternalName(LocalSpanSpec.LocalHoleCache.class);
    private static final String LOCAL_CACHE_ARRAY_DESC = "[" + Type.getDescriptor(LocalSpanSpec.LocalHoleCache.class);
    private static final String SPINE_NODE_DESC = Type.getDescriptor(SpineIr.SpineNode.class);
    private static final String SPACE_CAP_DESC = Type.getDescriptor(FirstCharSpaceAnalyzer.SpaceMatchCapability.class);
    private static final String MAP_DESC = Type.getDescriptor(Map.class);
    private static final String MH_INTERNAL = "java/lang/invoke/MethodHandle";
    private static final String MH_DESC = "Ljava/lang/invoke/MethodHandle;";
    private static final String NBT_VAL_DESC = Type.getDescriptor(NbtValue.class);
    private static final String STRING_DESC = "Ljava/lang/String;";
    private static final String OBJ_DESC = "Ljava/lang/Object;";
    private static final String OBJ_ARRAY_DESC = "[Ljava/lang/Object;";

    private static final String GUARD_METHOD_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;[Ljava/lang/Object;"
                    + STATE_DESC + ")Z";

    private static final String INVOKER_METHOD_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;"
                    + STATE_DESC
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI)Z";

    private static final String PHASE2_INVOKE_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI[Ljava/lang/Object;)V";

    /** One line's input specification to {@link FusedMacroGuardCompiler}. */
    public record LineSpec(
            StringTemplateParser.ParsedTemplate template,
            SpineGuardSpec.LineGuardPlan guardPlan,
            int[] templateVarToCallerSlot
    ) {
        public LineSpec {
            Objects.requireNonNull(template, "template");
            Objects.requireNonNull(guardPlan, "guardPlan");
            templateVarToCallerSlot = Objects.requireNonNull(templateVarToCallerSlot, "templateVarToCallerSlot").clone();
            if (templateVarToCallerSlot.length != template.variables().size()) {
                throw new IllegalArgumentException(
                        "templateVarToCallerSlot.length (" + templateVarToCallerSlot.length
                                + ") != template.variables().size() (" + template.variables().size() + ")");
            }
        }

        /** Identity slot mapping where {@code rawMacroArgs} is already aligned with {@code template.variables()}. */
        public static LineSpec identity(
                StringTemplateParser.ParsedTemplate template,
                SpineGuardSpec.LineGuardPlan guardPlan
        ) {
            int n = template.variables().size();
            int[] map = new int[n];
            for (int i = 0; i < n; i++) {
                map[i] = i;
            }
            return new LineSpec(template, guardPlan, map);
        }

        /** Builds a slot mapping against caller's {@code fnParamNames}; returns {@code null} if any variable is missing. */
        public static LineSpec mappedToParams(
                StringTemplateParser.ParsedTemplate template,
                SpineGuardSpec.LineGuardPlan guardPlan,
                List<String> fnParamNames
        ) {
            List<String> vars = template.variables();
            int[] map = new int[vars.size()];
            for (int i = 0; i < vars.size(); i++) {
                int idx = fnParamNames.indexOf(vars.get(i));
                if (idx < 0) {
                    return null;
                }
                map[i] = idx;
            }
            return new LineSpec(template, guardPlan, map);
        }
    }

    /** Compiled standalone Phase-1 guard artifact exposing raw bytecode for verification tests. */
    public record CompiledGuardArtifact<S>(
            FusedMacroGuard<S> guard,
            byte[] bytecode,
            int totalHoles,
            boolean allLinesZeroStringify
    ) {
    }

    /** Compiled fused Phase-1 + Phase-2 invoker artifact exposing raw bytecode for verification tests. */
    public record CompiledInvokerArtifact<S>(
            FusedMacroInvoker<S> invoker,
            byte[] bytecode,
            int totalHoles,
            boolean allLinesZeroStringify
    ) {
    }

    private FusedMacroGuardCompiler() {
    }

    /** Compiles a standalone Phase-1 {@link FusedMacroGuard} for a single line. */
    public static <S> CompiledGuardArtifact<S> compileGuard(
            LineSpec line,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileMultiLineGuard(List.of(line), unpacker, maxRedirectDepth);
    }

    /** Compiles an atomic multi-line Phase-1 {@link FusedMacroGuard} hoisting all lines' guards together. */
    public static <S> CompiledGuardArtifact<S> compileMultiLineGuard(
            List<LineSpec> lines,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        Objects.requireNonNull(lines, "lines");
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("lines must not be empty");
        }
        String className = GENERATED_CLASS_PREFIX + "Guard$" + CLASS_SEQ.incrementAndGet();
        Emitter emitter = new Emitter(className, lines, unpacker, maxRedirectDepth, null);
        byte[] bytecode = emitter.emitGuardClass();
        List<Object> classData = List.copyOf(emitter.constants);
        try {
            MethodHandles.Lookup hl = LOOKUP.defineHiddenClassWithClassData(bytecode, classData, false);
            Class<?> cls = hl.lookupClass();
            MethodHandle ctor = hl.findConstructor(cls, MethodType.methodType(void.class));
            @SuppressWarnings("unchecked")
            FusedMacroGuard<S> guard = (FusedMacroGuard<S>) ctor.invoke();
            return new CompiledGuardArtifact<>(guard, bytecode, emitter.totalHoles, emitter.allZeroStringify);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden FusedMacroGuard class " + className, t);
        }
    }

    /** Compiles a fused single-line Phase-1 → Phase-2 {@link FusedMacroInvoker}. */
    public static <S> CompiledInvokerArtifact<S> compileInvoker(
            LineSpec line,
            MethodHandle phase2Handle,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return compileMultiLineInvoker(List.of(line), phase2Handle, unpacker, maxRedirectDepth);
    }

    /**
     * Compiles a fused atomic multi-line Phase-1 → Phase-2 {@link FusedMacroInvoker}.
     * {@code phase2Handle} is automatically adapted to {@link FusedMacroInvoker#PHASE2_METHOD_TYPE}
     * and loaded via {@code ConstantDynamic} so HotSpot C2 inlines Phase 1 and Phase 2 together.
     */
    public static <S> CompiledInvokerArtifact<S> compileMultiLineInvoker(
            List<LineSpec> lines,
            MethodHandle phase2Handle,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        Objects.requireNonNull(lines, "lines");
        Objects.requireNonNull(phase2Handle, "phase2Handle");
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("lines must not be empty");
        }
        MethodHandle adapted = phase2Handle.type().equals(FusedMacroInvoker.PHASE2_METHOD_TYPE)
                ? phase2Handle
                : phase2Handle.asType(FusedMacroInvoker.PHASE2_METHOD_TYPE);

        String className = GENERATED_CLASS_PREFIX + "Invoker$" + CLASS_SEQ.incrementAndGet();
        Emitter emitter = new Emitter(className, lines, unpacker, maxRedirectDepth, adapted);
        byte[] bytecode = emitter.emitInvokerClass();
        List<Object> classData = List.copyOf(emitter.constants);
        try {
            MethodHandles.Lookup hl = LOOKUP.defineHiddenClassWithClassData(bytecode, classData, false);
            Class<?> cls = hl.lookupClass();
            MethodHandle ctor = hl.findConstructor(cls, MethodType.methodType(void.class));
            @SuppressWarnings("unchecked")
            FusedMacroInvoker<S> invoker = (FusedMacroInvoker<S>) ctor.invoke();
            return new CompiledInvokerArtifact<>(invoker, bytecode, emitter.totalHoles, emitter.allZeroStringify);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden FusedMacroInvoker class " + className, t);
        }
    }

    // =========================================================================
    // OW2 ASM Bytecode Emitter
    // =========================================================================

    private static final class Emitter {

        private final String className;
        private final List<LineSpec> lines;
        private final McArgUnpacker unpacker;
        private final int maxRedirectDepth;
        private final MethodHandle phase2Handle;
        private final int totalHoles;
        private final boolean allZeroStringify;
        private final int localCacheCount;
        private int nextLocalCacheIdx = 0;

        private final List<Object> constants = new ArrayList<>();
        private final IdentityHashMap<Object, Integer> constantIds = new IdentityHashMap<>();
        private int nextLocal;
        private boolean deoptReferenced;

        Emitter(
                String className,
                List<LineSpec> lines,
                McArgUnpacker unpacker,
                int maxRedirectDepth,
                MethodHandle phase2Handle
        ) {
            this.className = className;
            this.lines = lines;
            this.unpacker = unpacker;
            this.maxRedirectDepth = maxRedirectDepth;
            this.phase2Handle = phase2Handle;
            int holes = 0;
            int cacheSlots = 0;
            boolean allZero = true;
            for (LineSpec line : lines) {
                boolean lineZero = line.guardPlan().supportsZeroStringifyFastPath();
                if (!lineZero) {
                    allZero = false;
                }
                for (SpineHoleSpec h : line.guardPlan().holes()) {
                    holes = Math.max(holes, h.holeIndex() + 1);
                    if (lineZero && h.needsLocalCacheSlot()) {
                        cacheSlots++;
                    }
                }
            }
            this.totalHoles = holes;
            this.allZeroStringify = allZero;
            this.localCacheCount = cacheSlots;
        }

        byte[] emitGuardClass() {
            ClassWriter cw = new SafeFusedClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    new String[]{GUARD_IFACE});
            emitIsolatedCacheField(cw);
            emitCtor(cw);

            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "validateAndExtract", GUARD_METHOD_DESC, null, null);
            mv.visitCode();
            nextLocal = 6; // 0=this, 1=source, 2=permKey, 3=rawMacroArgs, 4=holeValuesOut, 5=state
            deoptReferenced = false;
            Label deoptLabel = new Label();

            emitAllLinesPhase1(mv, 1, 2, 3, 4, 5, deoptLabel);

            mv.visitInsn(ICONST_1);
            mv.visitInsn(IRETURN);
            if (deoptReferenced) {
                mv.visitLabel(deoptLabel);
                mv.visitInsn(ICONST_0);
                mv.visitInsn(IRETURN);
            }
            mv.visitMaxs(0, 0);
            mv.visitEnd();

            cw.visitEnd();
            return cw.toByteArray();
        }

        byte[] emitInvokerClass() {
            ClassWriter cw = new SafeFusedClassWriter();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                    new String[]{INVOKER_IFACE});
            emitIsolatedCacheField(cw);
            emitCtor(cw);

            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "tryExecute", INVOKER_METHOD_DESC, null, null);
            mv.visitCode();
            // 0=this, 1=source, 2=permKey, 3=rawMacroArgs, 4=state,
            // 5=execState, 6=level, 7=executor, 8..9=x, 10..11=y, 12..13=z, 14=yaw, 15=pitch, 16=ctxFlags
            nextLocal = 17;
            deoptReferenced = false;
            Label deoptLabel = new Label();

            int holeArgsLocal = allocLocal();
            if (totalHoles == 0) {
                mv.visitFieldInsn(GETSTATIC, HELPER_INTERNAL, "EMPTY_OBJECT_ARRAY", OBJ_ARRAY_DESC);
            } else {
                emitIntConst(mv, totalHoles);
                mv.visitTypeInsn(ANEWARRAY, "java/lang/Object");
            }
            mv.visitVarInsn(ASTORE, holeArgsLocal);

            emitAllLinesPhase1(mv, 1, 2, 3, holeArgsLocal, 4, deoptLabel);

            // Direct Phase-1 -> Phase-2 C2-inlined call via condy MethodHandle.invokeExact!
            emitLoadConst(mv, phase2Handle, MH_DESC);
            mv.visitVarInsn(ALOAD, 5);   // execState
            mv.visitVarInsn(ALOAD, 6);   // level
            mv.visitVarInsn(ALOAD, 7);   // executor
            mv.visitVarInsn(DLOAD, 8);   // x
            mv.visitVarInsn(DLOAD, 10);  // y
            mv.visitVarInsn(DLOAD, 12);  // z
            mv.visitVarInsn(FLOAD, 14);  // yaw
            mv.visitVarInsn(FLOAD, 15);  // pitch
            mv.visitVarInsn(ILOAD, 16);  // ctxFlags
            mv.visitVarInsn(ALOAD, holeArgsLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, MH_INTERNAL, "invokeExact", PHASE2_INVOKE_DESC, false);

            mv.visitInsn(ICONST_1);
            mv.visitInsn(IRETURN);

            if (deoptReferenced) {
                mv.visitLabel(deoptLabel);
                mv.visitInsn(ICONST_0);
                mv.visitInsn(IRETURN);
            }
            mv.visitMaxs(0, 0);
            mv.visitEnd();

            cw.visitEnd();
            return cw.toByteArray();
        }

        private void emitIsolatedCacheField(ClassWriter cw) {
            if (localCacheCount > 0) {
                cw.visitField(ACC_PRIVATE | ACC_FINAL, "localCaches", LOCAL_CACHE_ARRAY_DESC, null, null)
                        .visitEnd();
            }
        }

        private void emitCtor(ClassWriter cw) {
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            if (localCacheCount > 0) {
                mv.visitVarInsn(ALOAD, 0);
                emitIntConst(mv, localCacheCount);
                mv.visitTypeInsn(ANEWARRAY, LOCAL_CACHE_INTERNAL);
                mv.visitFieldInsn(PUTFIELD, className, "localCaches", LOCAL_CACHE_ARRAY_DESC);
            }
            mv.visitInsn(RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }

        private void emitAllLinesPhase1(
                MethodVisitor mv,
                int localSource,
                int localPermKey,
                int localRawArgs,
                int localHoleOut,
                int localState,
                Label deoptLabel
        ) {
            // Compute max caller slot needed across all lines for a single upfront bounds check
            int maxSlot = -1;
            for (LineSpec line : lines) {
                for (int slot : line.templateVarToCallerSlot()) {
                    if (slot > maxSlot) maxSlot = slot;
                }
            }
            if (maxSlot >= 0) {
                mv.visitVarInsn(ALOAD, localRawArgs);
                emitJump(mv, IFNULL, deoptLabel);
                mv.visitVarInsn(ALOAD, localRawArgs);
                mv.visitInsn(ARRAYLENGTH);
                emitIntConst(mv, maxSlot + 1);
                emitJump(mv, IF_ICMPLT, deoptLabel);
            }

            for (LineSpec line : lines) {
                if (line.guardPlan().supportsZeroStringifyFastPath()) {
                    emitLineMode1ZeroStringify(mv, line, localSource, localPermKey, localRawArgs, localHoleOut, localState, deoptLabel);
                } else {
                    emitLineMode2Anchored(mv, line, localSource, localPermKey, localRawArgs, localHoleOut, localState, deoptLabel);
                }
            }
        }

        // ---- Mode 1: Ultra-Fast Zero-Stringify Guard + Direct Unboxing ----

        private void emitLineMode1ZeroStringify(
                MethodVisitor mv,
                LineSpec line,
                int localSource,
                int localPermKey,
                int localRawArgs,
                int localHoleOut,
                int localState,
                Label deoptLabel
        ) {
            SpineGuardSpec.LineGuardPlan gp = line.guardPlan();
            int[] varToSlot = line.templateVarToCallerSlot();

            // 1. Vanilla soundness: EVERY variable referenced by this template line MUST be non-null!
            boolean[] checkedSlots = new boolean[Math.max(1, maxOf(varToSlot) + 1)];
            for (int slot : varToSlot) {
                if (!checkedSlots[slot]) {
                    checkedSlots[slot] = true;
                    mv.visitVarInsn(ALOAD, localRawArgs);
                    emitIntConst(mv, slot);
                    mv.visitInsn(AALOAD);
                    emitJump(mv, IFNULL, deoptLabel);
                }
            }

            // 2. Pre-coalesce Mode-1 negative-rule first-char guards sharing (directVarIndex, emptyNextChar)
            Map<Long, char[]> mergedNegFirstChars = new LinkedHashMap<>();
            for (SpineGuardSpec.Guard g : gp.guards()) {
                if (g instanceof SpineGuardSpec.NegativeRuleGuardEntry nge && nge.supportsDirectFirstCharCheck()) {
                    long key = packVarBoundaryKey(nge.directVarIndex(), nge.emptyNextChar());
                    char[] prev = mergedNegFirstChars.get(key);
                    char[] next = nge.directFirstChars();
                    mergedNegFirstChars.put(key, prev == null ? next : unionCharsSorted(prev, next));
                }
            }
            Set<Long> emittedNotWhitespace = new HashSet<>();

            // 3. Emit all hoisted Phase-1 guards directly over rawMacroArgs[] & source (no full-line expansion!)
            for (SpineGuardSpec.Guard g : gp.guards()) {
                if (g instanceof SpineGuardSpec.NodePermissionGuard pg) {
                    mv.visitVarInsn(ALOAD, localSource);
                    emitLoadConst(mv, pg.node(), CMD_NODE_DESC);
                    mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "canUse",
                            "(" + OBJ_DESC + CMD_NODE_DESC + ")Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.EarlierUnusableArgGuard eug) {
                    mv.visitVarInsn(ALOAD, localSource);
                    emitLoadConst(mv, eug.node(), CMD_NODE_DESC);
                    mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "canUse",
                            "(" + OBJ_DESC + CMD_NODE_DESC + ")Z", false);
                    emitJump(mv, IFNE, deoptLabel);
                } else if (g instanceof SpineGuardSpec.EmptyVarsGuard evg) {
                    for (int v : evg.varIndices()) {
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitIntConst(mv, varToSlot[v]);
                        mv.visitInsn(AALOAD);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "isEmptyMacroArg",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")Z", false);
                        emitJump(mv, IFEQ, deoptLabel);
                    }
                } else if (g instanceof SpineGuardSpec.LiteralWordGuard lwg) {
                    if (lwg.supportsDirectCheck()) {
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitIntConst(mv, varToSlot[lwg.exactVarIndex()]);
                        mv.visitInsn(AALOAD);
                        mv.visitLdcInsn(lwg.expectedLiteral());
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "matchesExactLiteralArg",
                                "(" + OBJ_DESC + STRING_DESC + UNPACKER_DESC + ")Z", false);
                    } else if (lwg.localSpan() != null) {
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitLoadConst(mv, varToSlot, "[I");
                        emitLoadConst(mv, lwg.localSpan(), LOCAL_SPAN_DESC);
                        mv.visitLdcInsn(lwg.expectedLiteral());
                        mv.visitVarInsn(ALOAD, localState);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "matchesLocalSpanExact",
                                "(" + OBJ_ARRAY_DESC + "[I" + LOCAL_SPAN_DESC + STRING_DESC
                                        + STATE_DESC + UNPACKER_DESC + ")Z", false);
                    } else {
                        throw new IllegalStateException("Non-local LiteralWordGuard in Mode-1: " + lwg);
                    }
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.SiblingLiteralExclusionGuard sleg) {
                    if (sleg.supportsDirectCheck()) {
                        boolean anyDigitOrMinus = anyLiteralStartsWithDigitOrMinus(sleg.literalBranches().keySet());
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitIntConst(mv, varToSlot[sleg.exactVarIndex()]);
                        mv.visitInsn(AALOAD);
                        if (sleg.literalBranches().size() == 1) {
                            String only = sleg.literalBranches().keySet().iterator().next();
                            mv.visitLdcInsn(only);
                            emitIntConst(mv, anyDigitOrMinus ? 1 : 0);
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "matchesSingleSiblingLiteralArg",
                                    "(" + OBJ_DESC + STRING_DESC + "Z" + UNPACKER_DESC + ")Z", false);
                        } else {
                            emitLoadConst(mv, sleg.literalBranches(), MAP_DESC);
                            emitIntConst(mv, anyDigitOrMinus ? 1 : 0);
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "matchesAnySiblingLiteralArg",
                                    "(" + OBJ_DESC + MAP_DESC + "Z" + UNPACKER_DESC + ")Z", false);
                        }
                    } else if (sleg.localSpan() != null) {
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitLoadConst(mv, varToSlot, "[I");
                        emitLoadConst(mv, sleg.localSpan(), LOCAL_SPAN_DESC);
                        emitLoadConst(mv, sleg.literalBranches(), MAP_DESC);
                        if (sleg.literalBranches().size() == 1) {
                            mv.visitLdcInsn(sleg.literalBranches().keySet().iterator().next());
                        } else {
                            mv.visitInsn(ACONST_NULL);
                        }
                        mv.visitVarInsn(ALOAD, localState);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "matchesSiblingLiteralLocalSpan",
                                "(" + OBJ_ARRAY_DESC + "[I" + LOCAL_SPAN_DESC + MAP_DESC + STRING_DESC
                                        + STATE_DESC + UNPACKER_DESC + ")Z", false);
                    } else {
                        throw new IllegalStateException("Non-local SiblingLiteralExclusionGuard in Mode-1: " + sleg);
                    }
                    emitJump(mv, IFNE, deoptLabel);
                } else if (g instanceof SpineGuardSpec.NegativeRuleGuardEntry nge) {
                    if (nge.supportsDirectFirstCharCheck()) {
                        long key = packVarBoundaryKey(nge.directVarIndex(), nge.emptyNextChar());
                        char[] merged = mergedNegFirstChars.remove(key);
                        if (merged != null) {
                            mv.visitVarInsn(ALOAD, localRawArgs);
                            emitIntConst(mv, varToSlot[nge.directVarIndex()]);
                            mv.visitInsn(AALOAD);
                            emitLoadConst(mv, merged, "[C");
                            emitIntConst(mv, nge.emptyNextChar());
                            emitIntConst(mv, containsDigitOrMinus(merged) ? 1 : 0);
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "firstCharNotIn",
                                    "(" + OBJ_DESC + "[CIZ" + UNPACKER_DESC + ")Z", false);
                            emitJump(mv, IFEQ, deoptLabel);
                        }
                    } else if (nge.localSpan() != null) {
                        char[] fc = FirstCharSpaceAnalyzer.possibleFirstChars(nge.guard().rule());
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitLoadConst(mv, varToSlot, "[I");
                        emitLoadConst(mv, nge.localSpan(), LOCAL_SPAN_DESC);
                        emitLoadConst(mv, nge.guard().rule(), NAMED_RULE_DESC);
                        if (fc == null) {
                            mv.visitInsn(ACONST_NULL);
                        } else {
                            emitLoadConst(mv, fc, "[C");
                        }
                        mv.visitVarInsn(ALOAD, localSource);
                        mv.visitVarInsn(ALOAD, localPermKey);
                        emitIntConst(mv, maxRedirectDepth);
                        mv.visitVarInsn(ALOAD, localState);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "verifyNegativeRuleLocalSpan",
                                "(" + OBJ_ARRAY_DESC + "[I" + LOCAL_SPAN_DESC + NAMED_RULE_DESC + "[C"
                                        + OBJ_DESC + OBJ_DESC + "I" + STATE_DESC + UNPACKER_DESC + ")Z", false);
                        emitJump(mv, IFEQ, deoptLabel);
                    } else {
                        throw new IllegalStateException("Non-local NegativeRuleGuardEntry in Mode-1: " + nge);
                    }
                } else if (g instanceof SpineGuardSpec.StaticSliceGuardEntry sge) {
                    if (sge.supportsDirectNotWhitespaceCheck()) {
                        long key = packVarBoundaryKey(sge.directVarIndex(), sge.emptyNextChar());
                        if (emittedNotWhitespace.add(key)) {
                            mv.visitVarInsn(ALOAD, localRawArgs);
                            emitIntConst(mv, varToSlot[sge.directVarIndex()]);
                            mv.visitInsn(AALOAD);
                            emitIntConst(mv, sge.emptyNextChar());
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "firstCharNotWhitespace",
                                    "(" + OBJ_DESC + "I" + UNPACKER_DESC + ")Z", false);
                            emitJump(mv, IFEQ, deoptLabel);
                        }
                    } else if (sge.localSpan() != null) {
                        mv.visitVarInsn(ALOAD, localRawArgs);
                        emitLoadConst(mv, varToSlot, "[I");
                        emitLoadConst(mv, sge.localSpan(), LOCAL_SPAN_DESC);
                        if (sge.guard().expectedSlice() != null) {
                            mv.visitLdcInsn(sge.guard().expectedSlice());
                        } else {
                            mv.visitInsn(ACONST_NULL);
                        }
                        emitIntConst(mv, sge.guard().requireNotWhitespace() ? 1 : 0);
                        mv.visitVarInsn(ALOAD, localState);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "matchesStaticSliceLocalSpan",
                                "(" + OBJ_ARRAY_DESC + "[I" + LOCAL_SPAN_DESC + STRING_DESC + "Z"
                                        + STATE_DESC + UNPACKER_DESC + ")Z", false);
                        emitJump(mv, IFEQ, deoptLabel);
                    } else {
                        throw new IllegalStateException("Non-local StaticSliceGuardEntry in Mode-1: " + sge);
                    }
                } else {
                    throw new IllegalStateException("Unsupported guard in Mode-1 zero-stringify emitter: " + g);
                }
            }

            // 4. Directly unbox OR localized-span parse every dynamic hole into holeOut[hole.holeIndex()]
            for (SpineHoleSpec hole : gp.holes()) {
                emitNoFullLineHoleExtraction(
                        mv, hole, varToSlot, localRawArgs, localSource, localPermKey, localState);
                int valLoc = allocLocal();
                mv.visitVarInsn(ASTORE, valLoc);
                mv.visitVarInsn(ALOAD, valLoc);
                emitJump(mv, IFNULL, deoptLabel);
                mv.visitVarInsn(ALOAD, localHoleOut);
                emitIntConst(mv, hole.holeIndex());
                mv.visitVarInsn(ALOAD, valLoc);
                mv.visitInsn(AASTORE);
            }
        }

        private void emitNoFullLineHoleExtraction(
                MethodVisitor mv,
                SpineHoleSpec hole,
                int[] varToSlot,
                int localRawArgs,
                int localSource,
                int localPermKey,
                int localState
        ) {
            if (hole.usesDirectScalarUnbox()) {
                int callerSlot = varToSlot[hole.exactVarIndex()];
                mv.visitVarInsn(ALOAD, localRawArgs);
                emitIntConst(mv, callerSlot);
                mv.visitInsn(AALOAD);
                switch (hole.kind()) {
                    case INT -> {
                        emitIntConst(mv, (int) hole.minIntOrLong());
                        emitIntConst(mv, (int) hole.maxIntOrLong());
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractIntHole",
                                "(" + OBJ_DESC + "II" + UNPACKER_DESC + ")Ljava/lang/Integer;", false);
                    }
                    case LONG -> {
                        mv.visitLdcInsn(hole.minIntOrLong());
                        mv.visitLdcInsn(hole.maxIntOrLong());
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractLongHole",
                                "(" + OBJ_DESC + "JJ" + UNPACKER_DESC + ")Ljava/lang/Long;", false);
                    }
                    case DOUBLE -> {
                        mv.visitLdcInsn(hole.minDouble());
                        mv.visitLdcInsn(hole.maxDouble());
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractDoubleHole",
                                "(" + OBJ_DESC + "DD" + UNPACKER_DESC + ")Ljava/lang/Double;", false);
                    }
                    case FLOAT -> {
                        mv.visitLdcInsn((float) hole.minDouble());
                        mv.visitLdcInsn((float) hole.maxDouble());
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractFloatHole",
                                "(" + OBJ_DESC + "FF" + UNPACKER_DESC + ")Ljava/lang/Float;", false);
                    }
                    case BOOL -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractBoolHole",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")Ljava/lang/Boolean;", false);
                    }
                    case SINGLE_WORD, QUOTABLE_STRING -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractWordHole",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                    }
                    case COORD_AXIS -> {
                        emitIntConst(mv, hole.staticPrefixChar());
                        emitIntConst(mv, hole.expectedRelative() ? 1 : 0);
                        emitIntConst(mv, hole.expectedLocal() ? 1 : 0);
                        emitIntConst(mv, hole.centerCorrect() ? 1 : 0);
                        emitIntConst(mv, hole.intCoords() ? 1 : 0);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractCoordAxisHole",
                                "(" + OBJ_DESC + "CZZZZ" + UNPACKER_DESC + ")Ljava/lang/Double;", false);
                    }
                    case ROT_AXIS -> {
                        emitIntConst(mv, hole.staticPrefixChar());
                        emitIntConst(mv, hole.expectedRelative() ? 1 : 0);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractRotAxisHole",
                                "(" + OBJ_DESC + "CZ" + UNPACKER_DESC + ")Ljava/lang/Float;", false);
                    }
                    case NBT_NUMBER -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractNbtNumberHole",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")" + NBT_VAL_DESC, false);
                    }
                    default -> throw new IllegalStateException("Unexpected direct scalar kind: " + hole.kind());
                }
                return;
            }

            if (hole.hasExactVarSlot()
                    && (hole.kind() == SpineHoleSpec.HoleKind.NBT_VALUE
                            || hole.kind() == SpineHoleSpec.HoleKind.NBT_COMPOUND)) {
                int callerSlot = varToSlot[hole.exactVarIndex()];
                int cacheIdx = hole.needsLocalCacheSlot() ? nextLocalCacheIdx++ : -1;
                mv.visitVarInsn(ALOAD, localRawArgs);
                emitIntConst(mv, callerSlot);
                mv.visitInsn(AALOAD);
                emitIntConst(mv, hole.kind() == SpineHoleSpec.HoleKind.NBT_COMPOUND ? 1 : 0);
                emitLoadConst(mv, hole, HOLE_SPEC_DESC);
                mv.visitVarInsn(ALOAD, localRawArgs);
                emitLoadConst(mv, varToSlot, "[I");
                mv.visitVarInsn(ALOAD, localSource);
                mv.visitVarInsn(ALOAD, localPermKey);
                emitIntConst(mv, maxRedirectDepth);
                mv.visitVarInsn(ALOAD, localState);
                emitLoadUnpacker(mv);
                if (cacheIdx >= 0) {
                    mv.visitVarInsn(ALOAD, 0);
                    mv.visitFieldInsn(GETFIELD, className, "localCaches", LOCAL_CACHE_ARRAY_DESC);
                    emitIntConst(mv, cacheIdx);
                } else {
                    mv.visitInsn(ACONST_NULL);
                    mv.visitInsn(ICONST_0);
                }
                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractNbtValueHole",
                        "(" + OBJ_DESC + "Z" + HOLE_SPEC_DESC + OBJ_ARRAY_DESC + "[I"
                                + OBJ_DESC + OBJ_DESC + "I" + STATE_DESC + UNPACKER_DESC
                                + LOCAL_CACHE_ARRAY_DESC + "I)" + OBJ_DESC,
                        false);
                return;
            }

            if (hole.localSpan() != null) {
                int cacheIdx = nextLocalCacheIdx++;
                mv.visitVarInsn(ALOAD, localRawArgs);
                emitLoadConst(mv, varToSlot, "[I");
                emitLoadConst(mv, hole, HOLE_SPEC_DESC);
                mv.visitVarInsn(ALOAD, localSource);
                mv.visitVarInsn(ALOAD, localPermKey);
                emitIntConst(mv, maxRedirectDepth);
                mv.visitVarInsn(ALOAD, localState);
                emitLoadUnpacker(mv);
                mv.visitVarInsn(ALOAD, 0);
                mv.visitFieldInsn(GETFIELD, className, "localCaches", LOCAL_CACHE_ARRAY_DESC);
                emitIntConst(mv, cacheIdx);
                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractLocalSpanHole",
                        "(" + OBJ_ARRAY_DESC + "[I" + HOLE_SPEC_DESC + OBJ_DESC + OBJ_DESC + "I"
                                + STATE_DESC + UNPACKER_DESC + LOCAL_CACHE_ARRAY_DESC + "I)" + OBJ_DESC,
                        false);
                return;
            }

            throw new IllegalStateException("Unsupported hole in no-full-line emitter: " + hole.kind());
        }

        // ---- Mode 2: Universal Anchored Guard + Localized Packrat Hole Parsing ----

        private void emitLineMode2Anchored(
                MethodVisitor mv,
                LineSpec line,
                int localSource,
                int localPermKey,
                int localRawArgs,
                int localHoleOut,
                int localState,
                Label deoptLabel
        ) {
            SpineGuardSpec.LineGuardPlan gp = line.guardPlan();
            TemplateEditBuilder editBuilder = new TemplateEditBuilder(line.template());

            // 1. Expand template cleanly (returns null if any variable is missing)
            int expLocal = allocLocal();
            emitLoadConst(mv, editBuilder, EDIT_BUILDER_DESC);
            mv.visitVarInsn(ALOAD, localRawArgs);
            emitLoadConst(mv, line.templateVarToCallerSlot(), "[I");
            emitLoadUnpacker(mv);
            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "expandTemplate",
                    "(" + EDIT_BUILDER_DESC + OBJ_ARRAY_DESC + "[I" + UNPACKER_DESC + ")" + EXP_RESULT_DESC, false);
            mv.visitVarInsn(ASTORE, expLocal);
            mv.visitVarInsn(ALOAD, expLocal);
            emitJump(mv, IFNULL, deoptLabel);

            int segStartsLocal = allocLocal();
            mv.visitVarInsn(ALOAD, expLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, EXP_RESULT_INTERNAL, "segStarts", "()[I", false);
            mv.visitVarInsn(ASTORE, segStartsLocal);

            int varStartsLocal = allocLocal();
            mv.visitVarInsn(ALOAD, expLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, EXP_RESULT_INTERNAL, "varStarts", "()[I", false);
            mv.visitVarInsn(ASTORE, varStartsLocal);

            int varEndsLocal = allocLocal();
            mv.visitVarInsn(ALOAD, expLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, EXP_RESULT_INTERNAL, "varEnds", "()[I", false);
            mv.visitVarInsn(ASTORE, varEndsLocal);

            int textLocal = allocLocal();
            mv.visitVarInsn(ALOAD, expLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, EXP_RESULT_INTERNAL, "expandedText", "()" + STRING_DESC, false);
            mv.visitVarInsn(ASTORE, textLocal);

            int rawLenLocal = allocLocal();
            mv.visitVarInsn(ALOAD, textLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/String", "length", "()I", false);
            mv.visitVarInsn(ISTORE, rawLenLocal);

            int cmdInputLocal = allocLocal();
            mv.visitVarInsn(ALOAD, textLocal);
            mv.visitVarInsn(ALOAD, localSource);
            mv.visitVarInsn(ALOAD, localPermKey);
            emitIntConst(mv, maxRedirectDepth);
            mv.visitVarInsn(ALOAD, localState);
            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "initAnchoredInput",
                    "(" + STRING_DESC + OBJ_DESC + OBJ_DESC + "I" + STATE_DESC + ")" + CMD_INPUT_DESC, false);
            mv.visitVarInsn(ASTORE, cmdInputLocal);

            // 2. Check full consumption if required
            if (gp.requireFullConsumption() && gp.finalEndAnchor() != null) {
                emitResolveAnchor(mv, gp.finalEndAnchor(), segStartsLocal, rawLenLocal);
                mv.visitVarInsn(ILOAD, rawLenLocal);
                emitJump(mv, IF_ICMPNE, deoptLabel);
            }

            // 3. Emit EVERY hoisted Phase-1 guard
            for (SpineGuardSpec.Guard g : gp.guards()) {
                if (g instanceof SpineGuardSpec.EmptyVarsGuard evg) {
                    for (int v : evg.varIndices()) {
                        mv.visitVarInsn(ALOAD, varStartsLocal);
                        emitIntConst(mv, v);
                        mv.visitInsn(IALOAD);
                        mv.visitVarInsn(ALOAD, varEndsLocal);
                        emitIntConst(mv, v);
                        mv.visitInsn(IALOAD);
                        emitJump(mv, IF_ICMPNE, deoptLabel);
                    }
                } else if (g instanceof SpineGuardSpec.NodePermissionGuard pg) {
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitLoadConst(mv, pg.node(), CMD_NODE_DESC);
                    mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "canUse",
                            "(" + CMD_NODE_DESC + ")Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.EarlierUnusableArgGuard eug) {
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitLoadConst(mv, eug.node(), CMD_NODE_DESC);
                    mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "canUse",
                            "(" + CMD_NODE_DESC + ")Z", false);
                    emitJump(mv, IFNE, deoptLabel);
                } else if (g instanceof SpineGuardSpec.LiteralWordGuard lwg) {
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitResolveAnchor(mv, lwg.startAnchor(), segStartsLocal, rawLenLocal);
                    emitResolveAnchor(mv, lwg.endAnchor(), segStartsLocal, rawLenLocal);
                    mv.visitLdcInsn(lwg.expectedLiteral());
                    mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "matchesWordExact",
                            "(" + TRACKED_INPUT_DESC + "II" + STRING_DESC + ")Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.StaticSliceGuardEntry sge) {
                    SpineIr.StaticSliceGuard sg = sge.guard();
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitResolveAnchor(mv, sg.startAnchor(), segStartsLocal, rawLenLocal);
                    if (sg.requireNotWhitespace()) {
                        mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "isNotWhitespaceAt",
                                "(" + TRACKED_INPUT_DESC + "I)Z", false);
                    } else {
                        mv.visitLdcInsn(sg.expectedSlice());
                        mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "matchesStaticSlice",
                                "(" + TRACKED_INPUT_DESC + "I" + STRING_DESC + ")Z", false);
                    }
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.NegativeRuleGuardEntry nge) {
                    SpineIr.NegativeRuleGuard ng = nge.guard();
                    char[] firstChars = FirstCharSpaceAnalyzer.possibleFirstChars(ng.rule());
                    mv.visitVarInsn(ALOAD, localState);
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitLoadConst(mv, ng.rule(), NAMED_RULE_DESC);
                    emitResolveAnchor(mv, ng.startAnchor(), segStartsLocal, rawLenLocal);
                    if (firstChars == null) {
                        mv.visitInsn(ACONST_NULL);
                    } else {
                        emitLoadConst(mv, firstChars, "[C");
                    }
                    mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "verifyRuleFailsFast",
                            "(" + STATE_DESC + TRACKED_INPUT_DESC + NAMED_RULE_DESC + "I[C)Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.SiblingLiteralExclusionGuard sleg) {
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitResolveAnchor(mv, sleg.startAnchor(), segStartsLocal, rawLenLocal);
                    if (sleg.literalBranches().size() == 1) {
                        mv.visitLdcInsn(sleg.literalBranches().keySet().iterator().next());
                        mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "matchesSingleLiteralWord",
                                "(" + TRACKED_INPUT_DESC + "I" + STRING_DESC + ")Z", false);
                    } else {
                        emitLoadConst(mv, sleg.literalBranches(), MAP_DESC);
                        mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "matchesAnyLiteralWord",
                                "(" + TRACKED_INPUT_DESC + "I" + MAP_DESC + ")Z", false);
                    }
                    emitJump(mv, IFNE, deoptLabel);
                } else if (g instanceof SpineGuardSpec.EarlierUsableArgGuard euag) {
                    SpineIr.EarlierArgGuard eg = euag.guard();
                    mv.visitVarInsn(ALOAD, localState);
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitLoadConst(mv, eg.node(), ARG_NODE_DESC);
                    emitLoadConst(mv, eg.argRule(), NAMED_RULE_DESC);
                    if (eg.nextRule() == null) {
                        mv.visitInsn(ACONST_NULL);
                    } else {
                        emitLoadConst(mv, eg.nextRule(), NAMED_RULE_DESC);
                    }
                    emitIntConst(mv, eg.isRedirect() ? 1 : 0);
                    emitResolveAnchor(mv, euag.startAnchor(), segStartsLocal, rawLenLocal);
                    if (euag.argEndAnchor() != null) {
                        emitResolveAnchor(mv, euag.argEndAnchor(), segStartsLocal, rawLenLocal);
                    } else {
                        mv.visitInsn(ICONST_M1);
                    }
                    emitLoadConst(mv, eg.spaceCap(), SPACE_CAP_DESC);
                    emitIntConst(mv, eg.onlyNeedsCheckIfReachesEof() ? 1 : 0);
                    mv.visitMethodInsn(INVOKESTATIC, SPINE_HELPER_INTERNAL, "earlierArgBranchSucceeds",
                            "(" + STATE_DESC + CMD_INPUT_DESC + ARG_NODE_DESC + NAMED_RULE_DESC + NAMED_RULE_DESC
                                    + "ZII" + SPACE_CAP_DESC + "Z)Z", false);
                    emitJump(mv, IFNE, deoptLabel);
                } else if (g instanceof SpineGuardSpec.DynamicIgnoredNodeGuard ding) {
                    mv.visitVarInsn(ALOAD, localState);
                    mv.visitVarInsn(ALOAD, cmdInputLocal);
                    emitLoadConst(mv, ding.ignoredNode(), SPINE_NODE_DESC);
                    mv.visitVarInsn(ALOAD, segStartsLocal);
                    mv.visitVarInsn(ALOAD, varStartsLocal);
                    mv.visitVarInsn(ALOAD, varEndsLocal);
                    mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "evalSpineNodeAnchored",
                            "(" + STATE_DESC + CMD_INPUT_DESC + SPINE_NODE_DESC + "[I[I[I)" + OBJ_DESC, false);
                    emitJump(mv, IFNULL, deoptLabel);
                }
            }

            // 4. Evaluate every anchored dynamic hole into holeOut[hole.holeIndex()]
            for (SpineHoleSpec hole : gp.holes()) {
                mv.visitVarInsn(ALOAD, localState);
                mv.visitVarInsn(ALOAD, cmdInputLocal);
                emitLoadConst(mv, hole, HOLE_SPEC_DESC);
                mv.visitVarInsn(ALOAD, segStartsLocal);
                mv.visitVarInsn(ALOAD, varStartsLocal);
                mv.visitVarInsn(ALOAD, varEndsLocal);
                emitLoadUnpacker(mv);
                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "evalAnchoredHole",
                        "(" + STATE_DESC + CMD_INPUT_DESC + HOLE_SPEC_DESC + "[I[I[I" + UNPACKER_DESC + ")" + OBJ_DESC,
                        false);
                int valLoc = allocLocal();
                mv.visitVarInsn(ASTORE, valLoc);
                mv.visitVarInsn(ALOAD, valLoc);
                emitJump(mv, IFNULL, deoptLabel);
                mv.visitVarInsn(ALOAD, localHoleOut);
                emitIntConst(mv, hole.holeIndex());
                mv.visitVarInsn(ALOAD, valLoc);
                mv.visitInsn(AASTORE);
            }
        }

        // ---- ASM Helpers ----

        private void emitResolveAnchor(MethodVisitor mv, PosAnchor anchor, int segStartsLocal, int rawLenLocal) {
            if (anchor.isEofPlusOne()) {
                mv.visitVarInsn(ILOAD, rawLenLocal);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IADD);
                return;
            }
            mv.visitVarInsn(ALOAD, segStartsLocal);
            emitIntConst(mv, anchor.segIdx());
            mv.visitInsn(IALOAD);
            if (anchor.localOffset() != 0) {
                emitIntConst(mv, anchor.localOffset());
                mv.visitInsn(IADD);
            }
        }

        private void emitLoadUnpacker(MethodVisitor mv) {
            if (unpacker == null) {
                mv.visitInsn(ACONST_NULL);
            } else {
                emitLoadConst(mv, unpacker, UNPACKER_DESC);
            }
        }

        private void emitLoadConst(MethodVisitor mv, Object value, String descriptor) {
            Integer existing = constantIds.get(value);
            int idx;
            if (existing != null) {
                idx = existing;
            } else {
                idx = constants.size();
                constants.add(value);
                constantIds.put(value, idx);
            }
            mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, idx));
        }

        private void emitJump(MethodVisitor mv, int opcode, Label deoptLabel) {
            deoptReferenced = true;
            mv.visitJumpInsn(opcode, deoptLabel);
        }

        private int allocLocal() {
            return nextLocal++;
        }

        private static void emitIntConst(MethodVisitor mv, int v) {
            if (v >= -1 && v <= 5) {
                mv.visitInsn(ICONST_0 + v);
            } else if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
                mv.visitIntInsn(BIPUSH, v);
            } else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
                mv.visitIntInsn(SIPUSH, v);
            } else {
                mv.visitLdcInsn(v);
            }
        }

        private static long packVarBoundaryKey(int varIdx, int emptyNextChar) {
            return (((long) varIdx) << 32) | (emptyNextChar & 0xFFFFFFFFL);
        }

        private static char[] unionCharsSorted(char[] a, char[] b) {
            char[] combined = new char[a.length + b.length];
            System.arraycopy(a, 0, combined, 0, a.length);
            System.arraycopy(b, 0, combined, a.length, b.length);
            Arrays.sort(combined);
            int unique = 0;
            for (int i = 0; i < combined.length; i++) {
                if (i == 0 || combined[i] != combined[i - 1]) {
                    combined[unique++] = combined[i];
                }
            }
            return unique == combined.length ? combined : Arrays.copyOf(combined, unique);
        }

        private static boolean containsDigitOrMinus(char[] chars) {
            for (int i = 0; i < chars.length; i++) {
                char c = chars[i];
                if (c == '-' || (c >= '0' && c <= '9')) {
                    return true;
                }
            }
            return false;
        }

        private static boolean anyLiteralStartsWithDigitOrMinus(Set<String> keys) {
            for (String k : keys) {
                if (!k.isEmpty()) {
                    char c = k.charAt(0);
                    if (c == '-' || (c >= '0' && c <= '9')) {
                        return true;
                    }
                }
            }
            return false;
        }

        private static int maxOf(int[] arr) {
            int m = -1;
            for (int v : arr) {
                if (v > m) m = v;
            }
            return m;
        }
    }

    private static final class SafeFusedClassWriter extends ClassWriter {
        SafeFusedClassWriter() {
            super(ClassWriter.COMPUTE_FRAMES);
        }

        @Override
        protected ClassLoader getClassLoader() {
            return FusedMacroGuardCompiler.class.getClassLoader();
        }
    }
}
