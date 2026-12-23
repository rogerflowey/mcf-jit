package com.mcfjit.jit.macro;

import com.mcfjit.frontend.ArgSpanKind;
import com.mcfjit.frontend.McArgUnpacker;
import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.fusion.FusedMacroInvoker;
import com.mcfjit.frontend.packrat.fusion.FusedMacroRuntimeHelper;
import com.mcfjit.frontend.packrat.fusion.LocalSpanSpec;
import com.mcfjit.frontend.packrat.fusion.SpineGuardSpec;
import com.mcfjit.frontend.packrat.fusion.SpineHoleSpec;
import com.mcfjit.frontend.packrat.jit.FirstCharSpaceAnalyzer;
import com.mcfjit.frontend.packrat.jit.PosAnchor;
import com.mcfjit.frontend.packrat.jit.SpineIr;
import com.mcfjit.frontend.packrat.jit.SpineRuntimeHelper;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mcfjit.frontend.template.StringTemplateParser;
import com.mcfjit.ir.model.NbtValue;
import com.mcfjit.ir.model.ValueType;
import com.mcfjit.jit.codegen.FusedMacroPrologueSpec;
import com.mcfjit.jit.codegen.SafeClassWriter;
import com.mojang.brigadier.arguments.ArgumentType;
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
    private static final String GENERATED_CLASS_PREFIX = "com/mcfjit/jit/macro/GeneratedFusedMacro$";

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
    private static final String EARLIER_ARG_GUARD_DESC = Type.getDescriptor(SpineIr.EarlierArgGuard.class);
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

    /**
     * Wave R3 reusable single-class Phase-1 prologue emitter implementing {@link FusedMacroPrologueSpec}
     * directly so Phase 1 (guards + unboxed/boxed hole extraction) and Phase 2 (Orthogonal IR v2 CFG
     * bytecode) live in ONE single unloadable HiddenClass implementing {@link FusedMacroInvoker}.
     */
    public static final class Phase1Emitter implements FusedMacroPrologueSpec {
        private final List<LineSpec> lines;
        private final McArgUnpacker unpacker;
        private final int maxRedirectDepth;
        private final boolean writeBackLastResultToState;
        private final int totalHoles;
        private final boolean allZeroStringify;
        private final ValueType[] holeStorageTypes;

        Phase1Emitter(
                List<LineSpec> lines,
                McArgUnpacker unpacker,
                int maxRedirectDepth,
                boolean writeBackLastResultToState
        ) {
            this.lines = List.copyOf(lines);
            this.unpacker = unpacker;
            this.maxRedirectDepth = maxRedirectDepth;
            this.writeBackLastResultToState = writeBackLastResultToState;
            int holes = 0;
            boolean allZero = true;
            for (LineSpec line : this.lines) {
                if (!line.guardPlan().supportsZeroStringifyFastPath()) {
                    allZero = false;
                }
                for (SpineHoleSpec h : line.guardPlan().holes()) {
                    holes = Math.max(holes, h.holeIndex() + 1);
                }
            }
            this.totalHoles = holes;
            this.allZeroStringify = allZero;
            this.holeStorageTypes = new ValueType[holes];
            Arrays.fill(this.holeStorageTypes, ValueType.OBJECT);
            for (LineSpec line : this.lines) {
                for (SpineHoleSpec h : line.guardPlan().holes()) {
                    this.holeStorageTypes[h.holeIndex()] = storageTypeFor(h.kind());
                }
            }
        }

        @Override public String interfaceInternalName() { return INVOKER_IFACE; }
        @Override public String entryMethodName() { return "tryExecute"; }
        @Override public String entryMethodDesc() { return INVOKER_METHOD_DESC; }
        @Override public int execStateLocal() { return 5; }
        @Override public int levelLocal() { return 6; }
        @Override public int executorLocal() { return 7; }
        @Override public int xLocal() { return 8; }
        @Override public int yLocal() { return 10; }
        @Override public int zLocal() { return 12; }
        @Override public int yawLocal() { return 14; }
        @Override public int pitchLocal() { return 15; }
        @Override public int flagsLocal() { return 16; }
        @Override public int firstFreeLocal() { return 17; }
        @Override public int holeCount() { return totalHoles; }
        public boolean allLinesZeroStringify() { return allZeroStringify; }
        @Override public ValueType holeStorageType(int holeIndex) { return holeStorageTypes[holeIndex]; }
        @Override public ClassLoader frameClassLoader() { return FusedMacroInvoker.class.getClassLoader(); }
        @Override public boolean writeBackLastResultToState() { return writeBackLastResultToState; }

        @Override
        public void emitFieldsAndCtor(ClassWriter cw, String generatedClassInternalName) {
            Emitter e = new Emitter(generatedClassInternalName, lines, unpacker, maxRedirectDepth, null, null);
            e.emitIsolatedCacheField(cw);
            e.emitCtor(cw);
        }

        @Override
        public boolean emitPhase1Body(
                MethodVisitor mv,
                String generatedClassInternalName,
                FusedMacroPrologueSpec.ConstEmitter constEmitter,
                ValueType[] holeTargetTypes,
                int[] holeTargetLocals,
                int boxedHoleArrayLocal,
                int nextFreeLocal,
                Label deoptLabel
        ) {
            Emitter e = new Emitter(generatedClassInternalName, lines, unpacker, maxRedirectDepth, null, constEmitter);
            return e.emitEmbeddedTryExecuteBody(
                    mv, holeTargetTypes, holeTargetLocals, boxedHoleArrayLocal, nextFreeLocal, deoptLabel);
        }

        private static ValueType storageTypeFor(SpineHoleSpec.HoleKind kind) {
            return switch (kind) {
                case INT -> ValueType.INT;
                case BOOL -> ValueType.BOOL;
                case DOUBLE, COORD_AXIS -> ValueType.DOUBLE;
                case FLOAT, ROT_AXIS -> ValueType.FLOAT;
                case SINGLE_WORD, QUOTABLE_STRING, GREEDY_STRING,
                     ENTITY_TARGET_TEXT, SCORE_HOLDER_TEXT,
                     RESOURCE_NAMESPACE, RESOURCE_PATH, NBT_PATH_KEY, QUOTED_NBT_PATH_KEY -> ValueType.STRING;
                case LONG, NBT_NUMBER, NBT_VALUE, NBT_COMPOUND, SNBT_QUOTED_STRING, PARSED_VALUE -> ValueType.OBJECT;
            };
        }
    }

    /** Prepares a reusable Wave R3 {@link Phase1Emitter} for single-class fusion with {@code McfBytecodeCompiler}. */
    public static Phase1Emitter preparePhase1Emitter(
            List<LineSpec> lines,
            McArgUnpacker unpacker,
            int maxRedirectDepth
    ) {
        return preparePhase1Emitter(lines, unpacker, maxRedirectDepth, false);
    }

    /** Prepares a reusable Wave R3 {@link Phase1Emitter} implementing {@link FusedMacroPrologueSpec}. */
    public static Phase1Emitter preparePhase1Emitter(
            List<LineSpec> lines,
            McArgUnpacker unpacker,
            int maxRedirectDepth,
            boolean writeBackLastResultToState
    ) {
        Objects.requireNonNull(lines, "lines");
        if (lines.isEmpty()) {
            throw new IllegalArgumentException("lines must not be empty");
        }
        return new Phase1Emitter(lines, unpacker, maxRedirectDepth, writeBackLastResultToState);
    }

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
        Emitter emitter = new Emitter(className, lines, unpacker, maxRedirectDepth, null, null);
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
        Emitter emitter = new Emitter(className, lines, unpacker, maxRedirectDepth, adapted, null);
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
    // Phase-1 Cross-Line Hole Dedup Key
    // =========================================================================

    /**
     * Canonical deduplication key for immutable Phase-1 Mode-1 holes sharing identical caller
     * input slot(s), validation rules, bounds/flags, and (for {@link LocalSpanSpec} holes)
     * exact rule/ArgumentType identity and local span affixes.
     */
    private static final class HoleDedupKey {
        private final SpineHoleSpec.HoleKind kind;
        private final boolean usesDirectScalarUnbox;
        private final boolean usesDirectAffixUnbox;
        private final int callerSlotIdx;
        private final int[] localSpanCallerSlots;
        private final String[] localSpanPieces;
        private final String localSpanSuffix;
        private final boolean suffixEndsAtEof;
        private final boolean directFastPath;
        private final boolean directAllowUuid;
        private final char staticPrefixChar;
        private final boolean expectedRelative;
        private final boolean expectedLocal;
        private final boolean centerCorrect;
        private final boolean intCoords;
        private final long minIntOrLong;
        private final long maxIntOrLong;
        private final long minDoubleBits;
        private final long maxDoubleBits;
        private final Object ruleIdentity;
        private final ArgumentType<?> argTypeIdentity;
        private final int hash;

        HoleDedupKey(
                SpineHoleSpec.HoleKind kind,
                boolean usesDirectScalarUnbox,
                boolean usesDirectAffixUnbox,
                int callerSlotIdx,
                int[] localSpanCallerSlots,
                String[] localSpanPieces,
                String localSpanSuffix,
                boolean suffixEndsAtEof,
                boolean directFastPath,
                boolean directAllowUuid,
                char staticPrefixChar,
                boolean expectedRelative,
                boolean expectedLocal,
                boolean centerCorrect,
                boolean intCoords,
                long minIntOrLong,
                long maxIntOrLong,
                double minDouble,
                double maxDouble,
                Object ruleIdentity,
                ArgumentType<?> argTypeIdentity
        ) {
            this.kind = kind;
            this.usesDirectScalarUnbox = usesDirectScalarUnbox;
            this.usesDirectAffixUnbox = usesDirectAffixUnbox;
            this.callerSlotIdx = callerSlotIdx;
            this.localSpanCallerSlots = localSpanCallerSlots;
            this.localSpanPieces = localSpanPieces;
            this.localSpanSuffix = localSpanSuffix;
            this.suffixEndsAtEof = suffixEndsAtEof;
            this.directFastPath = directFastPath;
            this.directAllowUuid = directAllowUuid;
            this.staticPrefixChar = staticPrefixChar;
            this.expectedRelative = expectedRelative;
            this.expectedLocal = expectedLocal;
            this.centerCorrect = centerCorrect;
            this.intCoords = intCoords;
            this.minIntOrLong = minIntOrLong;
            this.maxIntOrLong = maxIntOrLong;
            this.minDoubleBits = Double.doubleToLongBits(minDouble);
            this.maxDoubleBits = Double.doubleToLongBits(maxDouble);
            this.ruleIdentity = ruleIdentity;
            this.argTypeIdentity = argTypeIdentity;

            int h = Objects.hash(
                    kind, usesDirectScalarUnbox, usesDirectAffixUnbox, callerSlotIdx,
                    localSpanSuffix, suffixEndsAtEof, directFastPath, directAllowUuid,
                    staticPrefixChar, expectedRelative, expectedLocal, centerCorrect, intCoords,
                    minIntOrLong, maxIntOrLong, minDoubleBits, maxDoubleBits,
                    System.identityHashCode(ruleIdentity), System.identityHashCode(argTypeIdentity)
            );
            h = 31 * h + Arrays.hashCode(localSpanCallerSlots);
            h = 31 * h + Arrays.hashCode(localSpanPieces);
            this.hash = h;
        }

        @Override
        public int hashCode() {
            return hash;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof HoleDedupKey other)) return false;
            return hash == other.hash
                    && kind == other.kind
                    && usesDirectScalarUnbox == other.usesDirectScalarUnbox
                    && usesDirectAffixUnbox == other.usesDirectAffixUnbox
                    && callerSlotIdx == other.callerSlotIdx
                    && suffixEndsAtEof == other.suffixEndsAtEof
                    && directFastPath == other.directFastPath
                    && directAllowUuid == other.directAllowUuid
                    && staticPrefixChar == other.staticPrefixChar
                    && expectedRelative == other.expectedRelative
                    && expectedLocal == other.expectedLocal
                    && centerCorrect == other.centerCorrect
                    && intCoords == other.intCoords
                    && minIntOrLong == other.minIntOrLong
                    && maxIntOrLong == other.maxIntOrLong
                    && minDoubleBits == other.minDoubleBits
                    && maxDoubleBits == other.maxDoubleBits
                    && ruleIdentity == other.ruleIdentity
                    && argTypeIdentity == other.argTypeIdentity
                    && Objects.equals(localSpanSuffix, other.localSpanSuffix)
                    && Arrays.equals(localSpanCallerSlots, other.localSpanCallerSlots)
                    && Arrays.equals(localSpanPieces, other.localSpanPieces);
        }
    }

    private record CanonicalHoleLoc(int holeIndex, ValueType targetType, int localSlot) {}

    private static HoleDedupKey tryBuildHoleDedupKey(
            SpineHoleSpec hole,
            int[] varToSlot,
            McArgUnpacker unpacker
    ) {
        if (hole == null || varToSlot == null) {
            return null;
        }
        SpineHoleSpec.HoleKind kind = hole.kind();
        // NEVER deduplicate potentially mutable NBT values/compounds across lines!
        if (kind == SpineHoleSpec.HoleKind.NBT_VALUE || kind == SpineHoleSpec.HoleKind.NBT_COMPOUND) {
            return null;
        }

        if (hole.usesDirectScalarUnbox()) {
            int varIdx = hole.exactVarIndex();
            if (varIdx < 0 || varIdx >= varToSlot.length) {
                return null;
            }
            int callerSlot = varToSlot[varIdx];
            if (callerSlot < 0) {
                return null;
            }
            return new HoleDedupKey(
                    kind, true, false, callerSlot,
                    null, null, null, false,
                    hole.directFastPath(), hole.directAllowUuid(), hole.staticPrefixChar(),
                    hole.expectedRelative(), hole.expectedLocal(), hole.centerCorrect(), hole.intCoords(),
                    hole.minIntOrLong(), hole.maxIntOrLong(), hole.minDouble(), hole.maxDouble(),
                    null, null
            );
        }

        if (hole.usesDirectAffixUnbox()) {
            LocalSpanSpec ls = hole.localSpan();
            if (ls == null || ls.varCount() != 1) {
                return null;
            }
            int varIdx = ls.varIndicesRaw()[0];
            if (varIdx < 0 || varIdx >= varToSlot.length) {
                return null;
            }
            int callerSlot = varToSlot[varIdx];
            if (callerSlot < 0) {
                return null;
            }
            String[] pieces = ls.staticPiecesRaw();
            return new HoleDedupKey(
                    kind, false, true, callerSlot,
                    null, pieces, null, false,
                    hole.directFastPath(), hole.directAllowUuid(), hole.staticPrefixChar(),
                    hole.expectedRelative(), hole.expectedLocal(), hole.centerCorrect(), hole.intCoords(),
                    hole.minIntOrLong(), hole.maxIntOrLong(), hole.minDouble(), hole.maxDouble(),
                    null, null
            );
        }

        LocalSpanSpec ls = hole.localSpan();
        if (ls == null) {
            return null;
        }
        SpineIr.SpineNode srcNode = hole.sourceNode();
        Object ruleIdentity;
        ArgumentType<?> argTypeIdentity = null;
        if (srcNode instanceof SpineIr.HoleLeaf hl) {
            ruleIdentity = hl.rule();
            if (hl.rule().value() instanceof OpaqueArgumentRule<?> oar) {
                argTypeIdentity = oar.argumentType();
            }
        } else if (srcNode instanceof SpineIr.WrappedActionNode wa) {
            ruleIdentity = wa.rule();
        } else {
            return null;
        }

        // For PARSED_VALUE, only deduplicate when backed by a known-immutable Vanilla ArgumentType
        // (never UNKNOWN/modded types or mutable COMPOUND_OR_NBT!).
        if (kind == SpineHoleSpec.HoleKind.PARSED_VALUE) {
            if (argTypeIdentity == null || unpacker == null) {
                return null;
            }
            ArgSpanKind spanKind = unpacker.classifyArgumentType(argTypeIdentity);
            if (spanKind == ArgSpanKind.UNKNOWN || spanKind == ArgSpanKind.COMPOUND_OR_NBT) {
                return null;
            }
        }

        int[] varIndices = ls.varIndicesRaw();
        int[] callerSlots = new int[varIndices.length];
        for (int i = 0; i < varIndices.length; i++) {
            int vi = varIndices[i];
            if (vi < 0 || vi >= varToSlot.length || varToSlot[vi] < 0) {
                return null;
            }
            callerSlots[i] = varToSlot[vi];
        }
        return new HoleDedupKey(
                kind, false, false, callerSlots.length == 1 ? callerSlots[0] : -1,
                callerSlots, ls.staticPiecesRaw(), ls.staticSuffix(), ls.suffixEndsAtEof(),
                hole.directFastPath(), hole.directAllowUuid(), hole.staticPrefixChar(),
                hole.expectedRelative(), hole.expectedLocal(), hole.centerCorrect(), hole.intCoords(),
                hole.minIntOrLong(), hole.maxIntOrLong(), hole.minDouble(), hole.maxDouble(),
                ruleIdentity, argTypeIdentity
        );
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
        private final FusedMacroPrologueSpec.ConstEmitter externalConstLoader;
        private final int totalHoles;
        private final boolean allZeroStringify;
        private final int localCacheCount;
        private int nextLocalCacheIdx = 0;

        private final List<Object> constants = new ArrayList<>();
        private final IdentityHashMap<Object, Integer> constantIds = new IdentityHashMap<>();
        private int nextLocal;
        private boolean deoptReferenced;
        private ValueType[] unboxedHoleTypes;
        private int[] unboxedHoleLocals;
        private boolean[] unboxedHoleWritten;

        Emitter(
                String className,
                List<LineSpec> lines,
                McArgUnpacker unpacker,
                int maxRedirectDepth,
                MethodHandle phase2Handle,
                FusedMacroPrologueSpec.ConstEmitter externalConstLoader
        ) {
            this.className = className;
            this.lines = lines;
            this.unpacker = unpacker;
            this.maxRedirectDepth = maxRedirectDepth;
            this.phase2Handle = phase2Handle;
            this.externalConstLoader = externalConstLoader;
            int holes = 0;
            int cacheSlots = 0;
            boolean allZero = true;
            Set<HoleDedupKey> seenDedupCacheKeys = new HashSet<>();
            for (LineSpec line : lines) {
                boolean lineZero = line.guardPlan().supportsZeroStringifyFastPath();
                if (!lineZero) {
                    allZero = false;
                }
                int[] varToSlot = line.templateVarToCallerSlot();
                for (SpineHoleSpec h : line.guardPlan().holes()) {
                    holes = Math.max(holes, h.holeIndex() + 1);
                    if (lineZero && h.needsLocalCacheSlot()) {
                        HoleDedupKey dk = tryBuildHoleDedupKey(h, varToSlot, unpacker);
                        if (dk == null || seenDedupCacheKeys.add(dk)) {
                            cacheSlots++;
                        }
                    }
                }
            }
            this.totalHoles = holes;
            this.allZeroStringify = allZero;
            this.localCacheCount = cacheSlots;
        }

        byte[] emitGuardClass() {
            ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, FusedMacroGuardCompiler.class.getClassLoader());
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
            ClassWriter cw = new SafeClassWriter(ClassWriter.COMPUTE_FRAMES, FusedMacroGuardCompiler.class.getClassLoader());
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

        boolean emitEmbeddedTryExecuteBody(
                MethodVisitor mv,
                ValueType[] holeTargetTypes,
                int[] holeTargetLocals,
                int boxedHoleArrayLocal,
                int nextFreeLocal,
                Label deoptLabel
        ) {
            this.nextLocal = nextFreeLocal;
            this.deoptReferenced = false;
            this.unboxedHoleTypes = holeTargetTypes;
            this.unboxedHoleLocals = holeTargetLocals;
            this.unboxedHoleWritten = (holeTargetTypes != null) ? new boolean[holeTargetTypes.length] : null;

            // 0=this, 1=source, 2=permKey, 3=rawMacroArgs, 4=state
            emitAllLinesPhase1(mv, 1, 2, 3, boxedHoleArrayLocal, 4, deoptLabel);

            // Guarantee verifier-initialized locals even if a synthetic test leaves a hole-index gap
            if (unboxedHoleTypes != null && unboxedHoleLocals != null && unboxedHoleWritten != null) {
                for (int k = 0; k < unboxedHoleTypes.length; k++) {
                    if (!unboxedHoleWritten[k]) {
                        switch (unboxedHoleTypes[k]) {
                            case INT, BOOL -> { mv.visitInsn(ICONST_0); mv.visitVarInsn(ISTORE, unboxedHoleLocals[k]); }
                            case DOUBLE -> { mv.visitInsn(DCONST_0); mv.visitVarInsn(DSTORE, unboxedHoleLocals[k]); }
                            case FLOAT -> { mv.visitInsn(FCONST_0); mv.visitVarInsn(FSTORE, unboxedHoleLocals[k]); }
                            default -> { mv.visitInsn(ACONST_NULL); mv.visitVarInsn(ASTORE, unboxedHoleLocals[k]); }
                        }
                    }
                }
            }
            return deoptReferenced;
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

            boolean[] checkedNullCallerSlots = new boolean[Math.max(1, maxSlot + 1)];
            Map<HoleDedupKey, CanonicalHoleLoc> emittedHoles = new LinkedHashMap<>();

            for (LineSpec line : lines) {
                if (line.guardPlan().supportsZeroStringifyFastPath()) {
                    emitLineMode1ZeroStringify(
                            mv, line, localSource, localPermKey, localRawArgs, localHoleOut, localState,
                            checkedNullCallerSlots, emittedHoles, deoptLabel);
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
                boolean[] checkedNullCallerSlots,
                Map<HoleDedupKey, CanonicalHoleLoc> emittedHoles,
                Label deoptLabel
        ) {
            SpineGuardSpec.LineGuardPlan gp = line.guardPlan();
            int[] varToSlot = line.templateVarToCallerSlot();

            // 1. Vanilla soundness: EVERY variable referenced by this template line MUST be non-null!
            //    Deduplicated across all Mode-1 lines (rawMacroArgs[] is immutable during Phase 1).
            for (int slot : varToSlot) {
                if (!checkedNullCallerSlots[slot]) {
                    checkedNullCallerSlots[slot] = true;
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
                } else if (g instanceof SpineGuardSpec.EarlierUsableArgGuard euag) {
                    if (euag.localSpan() == null) {
                        throw new IllegalStateException("Non-local EarlierUsableArgGuard in Mode-1: " + euag);
                    }
                    mv.visitVarInsn(ALOAD, localRawArgs);
                    emitLoadConst(mv, varToSlot, "[I");
                    emitLoadConst(mv, euag.localSpan(), LOCAL_SPAN_DESC);
                    emitLoadConst(mv, euag.guard(), EARLIER_ARG_GUARD_DESC);
                    mv.visitVarInsn(ALOAD, localSource);
                    mv.visitVarInsn(ALOAD, localPermKey);
                    emitIntConst(mv, maxRedirectDepth);
                    mv.visitVarInsn(ALOAD, localState);
                    emitLoadUnpacker(mv);
                    mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "verifyEarlierUsableArgLocalSpan",
                            "(" + OBJ_ARRAY_DESC + "[I" + LOCAL_SPAN_DESC + EARLIER_ARG_GUARD_DESC
                                    + OBJ_DESC + OBJ_DESC + "I" + STATE_DESC + UNPACKER_DESC + ")Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.DynamicIgnoredNodeGuard ding) {
                    if (ding.localSpan() == null) {
                        throw new IllegalStateException("Non-local DynamicIgnoredNodeGuard in Mode-1: " + ding);
                    }
                    mv.visitVarInsn(ALOAD, localRawArgs);
                    emitLoadConst(mv, varToSlot, "[I");
                    emitLoadConst(mv, ding.localSpan(), LOCAL_SPAN_DESC);
                    emitLoadConst(mv, ding.ignoredNode(), SPINE_NODE_DESC);
                    mv.visitVarInsn(ALOAD, localSource);
                    mv.visitVarInsn(ALOAD, localPermKey);
                    emitIntConst(mv, maxRedirectDepth);
                    mv.visitVarInsn(ALOAD, localState);
                    emitLoadUnpacker(mv);
                    mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "verifyDynamicIgnoredNodeLocalSpan",
                            "(" + OBJ_ARRAY_DESC + "[I" + LOCAL_SPAN_DESC + SPINE_NODE_DESC
                                    + OBJ_DESC + OBJ_DESC + "I" + STATE_DESC + UNPACKER_DESC + ")Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                } else if (g instanceof SpineGuardSpec.RangeOrderGuard) {
                    // Checked immediately after hole extraction below.
                } else {
                    throw new IllegalStateException("Unsupported guard in Mode-1 zero-stringify emitter: " + g);
                }
            }

            // 4. Directly unbox OR localized-span parse every dynamic hole into unboxed local OR holeOut[]
            //    Phase-1 Cross-Line Hole Dedup: reuse previously validated immutable holes via a single local copy!
            for (SpineHoleSpec hole : gp.holes()) {
                HoleDedupKey dedupKey = tryBuildHoleDedupKey(hole, varToSlot, unpacker);
                CanonicalHoleLoc canonical = (dedupKey != null) ? emittedHoles.get(dedupKey) : null;
                if (unboxedHoleTypes != null && unboxedHoleLocals != null) {
                    int hIdx = hole.holeIndex();
                    ValueType targetType = unboxedHoleTypes[hIdx];
                    int targetLocal = unboxedHoleLocals[hIdx];
                    if (canonical != null && canonical.targetType() == targetType) {
                        unboxedHoleWritten[hIdx] = true;
                        if (targetLocal != canonical.localSlot()) {
                            switch (targetType) {
                                case INT, BOOL -> {
                                    mv.visitVarInsn(ILOAD, canonical.localSlot());
                                    mv.visitVarInsn(ISTORE, targetLocal);
                                }
                                case DOUBLE -> {
                                    mv.visitVarInsn(DLOAD, canonical.localSlot());
                                    mv.visitVarInsn(DSTORE, targetLocal);
                                }
                                case FLOAT -> {
                                    mv.visitVarInsn(FLOAD, canonical.localSlot());
                                    mv.visitVarInsn(FSTORE, targetLocal);
                                }
                                default -> {
                                    mv.visitVarInsn(ALOAD, canonical.localSlot());
                                    mv.visitVarInsn(ASTORE, targetLocal);
                                }
                            }
                        }
                    } else {
                        emitNoFullLineHoleIntoUnboxedLocal(
                                mv, hole, varToSlot, localRawArgs, localSource, localPermKey, localState, deoptLabel);
                        if (dedupKey != null && canonical == null) {
                            emittedHoles.put(dedupKey, new CanonicalHoleLoc(hIdx, targetType, targetLocal));
                        }
                    }
                } else {
                    if (canonical != null) {
                        mv.visitVarInsn(ALOAD, localHoleOut);
                        emitIntConst(mv, hole.holeIndex());
                        mv.visitVarInsn(ALOAD, localHoleOut);
                        emitIntConst(mv, canonical.holeIndex());
                        mv.visitInsn(AALOAD);
                        mv.visitInsn(AASTORE);
                    } else {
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
                        if (dedupKey != null) {
                            emittedHoles.put(dedupKey, new CanonicalHoleLoc(hole.holeIndex(), null, -1));
                        }
                    }
                }
            }

            // 5. Post-hole range-order guards (e.g. `$(lo)..$(hi)` requiring `lo <= hi`)
            emitPostHoleRangeOrderGuards(mv, gp.guards(), localHoleOut, deoptLabel);
        }

        private void emitNoFullLineHoleIntoUnboxedLocal(
                MethodVisitor mv,
                SpineHoleSpec hole,
                int[] varToSlot,
                int localRawArgs,
                int localSource,
                int localPermKey,
                int localState,
                Label deoptLabel
        ) {
            int hIdx = hole.holeIndex();
            ValueType targetType = unboxedHoleTypes[hIdx];
            int targetLocal = unboxedHoleLocals[hIdx];
            unboxedHoleWritten[hIdx] = true;

            if (hole.usesDirectScalarUnbox()) {
                int callerSlot = varToSlot[hole.exactVarIndex()];
                mv.visitVarInsn(ALOAD, localRawArgs);
                emitIntConst(mv, callerSlot);
                mv.visitInsn(AALOAD);
                switch (hole.kind()) {
                    case INT -> {
                        if (targetType == ValueType.INT) {
                            emitIntConst(mv, (int) hole.minIntOrLong());
                            emitIntConst(mv, (int) hole.maxIntOrLong());
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractIntHoleUnboxed",
                                    "(" + OBJ_DESC + "II" + UNPACKER_DESC + ")J", false);
                            int packedLocal = allocWideLocal();
                            mv.visitVarInsn(LSTORE, packedLocal);
                            mv.visitVarInsn(LLOAD, packedLocal);
                            mv.visitInsn(LCONST_0);
                            mv.visitInsn(LCMP);
                            emitJump(mv, IFLT, deoptLabel);
                            mv.visitVarInsn(LLOAD, packedLocal);
                            mv.visitInsn(L2I);
                            mv.visitVarInsn(ISTORE, targetLocal);
                            return;
                        }
                    }
                    case BOOL -> {
                        if (targetType == ValueType.BOOL) {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractBoolHoleUnboxed",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")I", false);
                            mv.visitVarInsn(ISTORE, targetLocal);
                            mv.visitVarInsn(ILOAD, targetLocal);
                            emitJump(mv, IFLT, deoptLabel);
                            return;
                        }
                    }
                    case DOUBLE -> {
                        if (targetType == ValueType.DOUBLE) {
                            mv.visitLdcInsn(hole.minDouble());
                            mv.visitLdcInsn(hole.maxDouble());
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractDoubleHoleUnboxed",
                                    "(" + OBJ_DESC + "DD" + UNPACKER_DESC + ")D", false);
                            mv.visitVarInsn(DSTORE, targetLocal);
                            mv.visitVarInsn(DLOAD, targetLocal);
                            mv.visitVarInsn(DLOAD, targetLocal);
                            mv.visitInsn(DCMPL);
                            emitJump(mv, IFNE, deoptLabel);
                            return;
                        }
                    }
                    case FLOAT -> {
                        if (targetType == ValueType.FLOAT) {
                            mv.visitLdcInsn((float) hole.minDouble());
                            mv.visitLdcInsn((float) hole.maxDouble());
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractFloatHoleUnboxed",
                                    "(" + OBJ_DESC + "FF" + UNPACKER_DESC + ")F", false);
                            mv.visitVarInsn(FSTORE, targetLocal);
                            mv.visitVarInsn(FLOAD, targetLocal);
                            mv.visitVarInsn(FLOAD, targetLocal);
                            mv.visitInsn(FCMPL);
                            emitJump(mv, IFNE, deoptLabel);
                            return;
                        }
                    }
                    case COORD_AXIS -> {
                        if (targetType == ValueType.DOUBLE) {
                            emitIntConst(mv, hole.staticPrefixChar());
                            emitIntConst(mv, hole.expectedRelative() ? 1 : 0);
                            emitIntConst(mv, hole.expectedLocal() ? 1 : 0);
                            emitIntConst(mv, hole.centerCorrect() ? 1 : 0);
                            emitIntConst(mv, hole.intCoords() ? 1 : 0);
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractCoordAxisHoleUnboxed",
                                    "(" + OBJ_DESC + "CZZZZ" + UNPACKER_DESC + ")D", false);
                            mv.visitVarInsn(DSTORE, targetLocal);
                            mv.visitVarInsn(DLOAD, targetLocal);
                            mv.visitVarInsn(DLOAD, targetLocal);
                            mv.visitInsn(DCMPL);
                            emitJump(mv, IFNE, deoptLabel);
                            return;
                        }
                    }
                    case ROT_AXIS -> {
                        if (targetType == ValueType.FLOAT) {
                            emitIntConst(mv, hole.staticPrefixChar());
                            emitIntConst(mv, hole.expectedRelative() ? 1 : 0);
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractRotAxisHoleUnboxed",
                                    "(" + OBJ_DESC + "CZ" + UNPACKER_DESC + ")F", false);
                            mv.visitVarInsn(FSTORE, targetLocal);
                            mv.visitVarInsn(FLOAD, targetLocal);
                            mv.visitVarInsn(FLOAD, targetLocal);
                            mv.visitInsn(FCMPL);
                            emitJump(mv, IFNE, deoptLabel);
                            return;
                        }
                    }
                    case SINGLE_WORD, QUOTABLE_STRING -> {
                        if (targetType == ValueType.STRING) {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractWordHole",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    case RESOURCE_NAMESPACE -> {
                        if (targetType == ValueType.STRING) {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractResourceNamespaceHole",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    case RESOURCE_PATH -> {
                        if (targetType == ValueType.STRING) {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractResourcePathHole",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    case NBT_PATH_KEY -> {
                        if (targetType == ValueType.STRING) {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractNbtPathKeyHole",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    case ENTITY_TARGET_TEXT -> {
                        if (targetType == ValueType.STRING) {
                            emitIntConst(mv, hole.directAllowUuid() ? 1 : 0);
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractEntityTargetTextUnboxed",
                                    "(" + OBJ_DESC + "Z" + UNPACKER_DESC + ")" + STRING_DESC, false);
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    case SCORE_HOLDER_TEXT -> {
                        if (targetType == ValueType.STRING) {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractScoreHolderTextUnboxed",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    case NBT_NUMBER -> {
                        if (targetType == ValueType.OBJECT) {
                            if (hole.staticPrefixChar() == '\0') {
                                emitLoadUnpacker(mv);
                                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractNbtNumberHole",
                                        "(" + OBJ_DESC + UNPACKER_DESC + ")" + NBT_VAL_DESC, false);
                            } else {
                                emitIntConst(mv, hole.staticPrefixChar());
                                emitLoadUnpacker(mv);
                                mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractSuffixedNbtNumberHole",
                                        "(" + OBJ_DESC + "C" + UNPACKER_DESC + ")" + NBT_VAL_DESC, false);
                            }
                            mv.visitVarInsn(ASTORE, targetLocal);
                            mv.visitVarInsn(ALOAD, targetLocal);
                            emitJump(mv, IFNULL, deoptLabel);
                            return;
                        }
                    }
                    default -> {
                    }
                }
                // Unhandled kind or target-type mismatch: pop raw arg and fall through to boxed extractor
                mv.visitInsn(POP);
            }

            if (hole.usesDirectAffixUnbox()
                    && (targetType == ValueType.STRING
                            || (hole.kind() == SpineHoleSpec.HoleKind.SNBT_QUOTED_STRING && targetType == ValueType.OBJECT))) {
                emitDirectAffixHoleExtraction(mv, hole, varToSlot, localRawArgs);
                mv.visitVarInsn(ASTORE, targetLocal);
                mv.visitVarInsn(ALOAD, targetLocal);
                emitJump(mv, IFNULL, deoptLabel);
                return;
            }

            emitNoFullLineHoleExtraction(
                    mv, hole, varToSlot, localRawArgs, localSource, localPermKey, localState);
            emitStoreExtractedObjectIntoUnboxedLocal(mv, targetType, targetLocal, deoptLabel);
        }

        private void emitDirectAffixHoleExtraction(
                MethodVisitor mv,
                SpineHoleSpec hole,
                int[] varToSlot,
                int localRawArgs
        ) {
            LocalSpanSpec spec = hole.localSpan();
            int callerSlot = varToSlot[spec.varIndicesRaw()[0]];
            String[] pieces = spec.staticPiecesRaw();
            String prefix;
            String suffix;
            String helperName;
            String retDesc;
            if (hole.kind() == SpineHoleSpec.HoleKind.SNBT_QUOTED_STRING) {
                prefix = pieces[0].substring(1);
                suffix = pieces[1].substring(0, pieces[1].length() - 1);
                helperName = "extractSnbtQuotedStringSpanUnboxed";
                retDesc = NBT_VAL_DESC;
            } else if (hole.kind() == SpineHoleSpec.HoleKind.QUOTED_NBT_PATH_KEY) {
                prefix = pieces[0].substring(1);
                suffix = pieces[1].substring(0, pieces[1].length() - 1);
                helperName = "extractQuotedNbtKeySpanUnboxed";
                retDesc = STRING_DESC;
            } else {
                prefix = pieces[0];
                suffix = pieces[1];
                helperName = switch (hole.kind()) {
                    case RESOURCE_PATH -> "extractResourcePathSpanUnboxed";
                    case RESOURCE_NAMESPACE -> "extractResourceNamespaceSpanUnboxed";
                    case NBT_PATH_KEY -> "extractNbtPathKeySpanUnboxed";
                    default -> throw new IllegalStateException("Unexpected direct affix kind: " + hole.kind());
                };
                retDesc = STRING_DESC;
            }
            mv.visitVarInsn(ALOAD, localRawArgs);
            emitIntConst(mv, callerSlot);
            mv.visitInsn(AALOAD);
            mv.visitLdcInsn(prefix);
            mv.visitLdcInsn(suffix);
            emitLoadUnpacker(mv);
            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, helperName,
                    "(" + OBJ_DESC + STRING_DESC + STRING_DESC + UNPACKER_DESC + ")" + retDesc, false);
        }

        private void emitStoreExtractedObjectIntoUnboxedLocal(
                MethodVisitor mv,
                ValueType targetType,
                int targetLocal,
                Label deoptLabel
        ) {
            int valLoc = allocLocal();
            mv.visitVarInsn(ASTORE, valLoc);
            mv.visitVarInsn(ALOAD, valLoc);
            emitJump(mv, IFNULL, deoptLabel);
            switch (targetType) {
                case INT -> {
                    mv.visitVarInsn(ALOAD, valLoc);
                    mv.visitTypeInsn(CHECKCAST, "java/lang/Number");
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "intValue", "()I", false);
                    mv.visitVarInsn(ISTORE, targetLocal);
                }
                case BOOL -> {
                    mv.visitVarInsn(ALOAD, valLoc);
                    mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean");
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
                    mv.visitVarInsn(ISTORE, targetLocal);
                }
                case DOUBLE -> {
                    mv.visitVarInsn(ALOAD, valLoc);
                    mv.visitTypeInsn(CHECKCAST, "java/lang/Number");
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "doubleValue", "()D", false);
                    mv.visitVarInsn(DSTORE, targetLocal);
                }
                case FLOAT -> {
                    mv.visitVarInsn(ALOAD, valLoc);
                    mv.visitTypeInsn(CHECKCAST, "java/lang/Number");
                    mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", "floatValue", "()F", false);
                    mv.visitVarInsn(FSTORE, targetLocal);
                }
                case STRING -> {
                    mv.visitVarInsn(ALOAD, valLoc);
                    mv.visitTypeInsn(CHECKCAST, "java/lang/String");
                    mv.visitVarInsn(ASTORE, targetLocal);
                }
                default -> {
                    mv.visitVarInsn(ALOAD, valLoc);
                    mv.visitVarInsn(ASTORE, targetLocal);
                }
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
                    case RESOURCE_NAMESPACE -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractResourceNamespaceHole",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                    }
                    case RESOURCE_PATH -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractResourcePathHole",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                    }
                    case NBT_PATH_KEY -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractNbtPathKeyHole",
                                "(" + OBJ_DESC + UNPACKER_DESC + ")" + STRING_DESC, false);
                    }
                    case ENTITY_TARGET_TEXT -> {
                        emitIntConst(mv, hole.directAllowUuid() ? 1 : 0);
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractEntityTargetTextUnboxed",
                                "(" + OBJ_DESC + "Z" + UNPACKER_DESC + ")" + STRING_DESC, false);
                    }
                    case SCORE_HOLDER_TEXT -> {
                        emitLoadUnpacker(mv);
                        mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractScoreHolderTextUnboxed",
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
                        if (hole.staticPrefixChar() == '\0') {
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractNbtNumberHole",
                                    "(" + OBJ_DESC + UNPACKER_DESC + ")" + NBT_VAL_DESC, false);
                        } else {
                            emitIntConst(mv, hole.staticPrefixChar());
                            emitLoadUnpacker(mv);
                            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "extractSuffixedNbtNumberHole",
                                    "(" + OBJ_DESC + "C" + UNPACKER_DESC + ")" + NBT_VAL_DESC, false);
                        }
                    }
                    default -> throw new IllegalStateException("Unexpected direct scalar kind: " + hole.kind());
                }
                return;
            }

            if (hole.usesDirectAffixUnbox()) {
                emitDirectAffixHoleExtraction(mv, hole, varToSlot, localRawArgs);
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
            mv.visitVarInsn(ALOAD, localState);
            emitLoadUnpacker(mv);
            mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "expandTemplate",
                    "(" + EDIT_BUILDER_DESC + OBJ_ARRAY_DESC + "[I" + STATE_DESC + UNPACKER_DESC + ")" + EXP_RESULT_DESC, false);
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

            // 4. Evaluate every anchored dynamic hole into unboxed local OR holeOut[hole.holeIndex()]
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
                if (unboxedHoleTypes != null && unboxedHoleLocals != null) {
                    int hIdx = hole.holeIndex();
                    unboxedHoleWritten[hIdx] = true;
                    emitStoreExtractedObjectIntoUnboxedLocal(mv, unboxedHoleTypes[hIdx], unboxedHoleLocals[hIdx], deoptLabel);
                } else {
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

            // 5. Post-hole range-order guards (e.g. `$(lo)..$(hi)` requiring `lo <= hi`)
            emitPostHoleRangeOrderGuards(mv, gp.guards(), localHoleOut, deoptLabel);
        }

        private void emitPostHoleRangeOrderGuards(
                MethodVisitor mv,
                List<SpineGuardSpec.Guard> guards,
                int localHoleOut,
                Label deoptLabel
        ) {
            for (SpineGuardSpec.Guard g : guards) {
                if (!(g instanceof SpineGuardSpec.RangeOrderGuard rog)) {
                    continue;
                }
                if (unboxedHoleTypes != null && unboxedHoleLocals != null) {
                    int loSlot = unboxedHoleLocals[rog.minHoleIndex()];
                    int hiSlot = unboxedHoleLocals[rog.maxHoleIndex()];
                    if (rog.isDouble()) {
                        mv.visitVarInsn(DLOAD, loSlot);
                        mv.visitVarInsn(DLOAD, hiSlot);
                        mv.visitInsn(DCMPG);
                        emitJump(mv, IFGT, deoptLabel);
                    } else {
                        mv.visitVarInsn(ILOAD, loSlot);
                        mv.visitVarInsn(ILOAD, hiSlot);
                        emitJump(mv, IF_ICMPGT, deoptLabel);
                    }
                } else {
                    mv.visitVarInsn(ALOAD, localHoleOut);
                    emitIntConst(mv, rog.minHoleIndex());
                    mv.visitInsn(AALOAD);
                    mv.visitVarInsn(ALOAD, localHoleOut);
                    emitIntConst(mv, rog.maxHoleIndex());
                    mv.visitInsn(AALOAD);
                    emitIntConst(mv, rog.isDouble() ? 1 : 0);
                    mv.visitMethodInsn(INVOKESTATIC, HELPER_INTERNAL, "isValidRangeOrder",
                            "(" + OBJ_DESC + OBJ_DESC + "Z)Z", false);
                    emitJump(mv, IFEQ, deoptLabel);
                }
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
            if (externalConstLoader != null) {
                externalConstLoader.emitConst(mv, value, descriptor);
                return;
            }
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

        private int allocWideLocal() {
            int slot = nextLocal;
            nextLocal += 2;
            return slot;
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
}
