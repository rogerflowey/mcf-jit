package com.mcfjit.frontend.packrat.jit;

import com.mcfjit.frontend.packrat.brigadier.CommandTrackedInput;
import com.mcfjit.frontend.packrat.brigadier.OpaqueArgumentRule;
import com.mcfjit.frontend.packrat.brigadier.ParsedChainResult;
import com.mcfjit.frontend.packrat.core.Atom;
import com.mcfjit.frontend.packrat.core.DerivationNode;
import com.mcfjit.frontend.packrat.core.Grammar;
import com.mcfjit.frontend.packrat.core.IncrementalParseState;
import com.mcfjit.frontend.packrat.core.MemoEntry;
import com.mcfjit.frontend.packrat.core.MemoTable;
import com.mcfjit.frontend.packrat.core.NamedRule;
import com.mcfjit.frontend.packrat.core.Rule;
import com.mcfjit.frontend.packrat.core.Scope;
import com.mcfjit.frontend.packrat.core.TrackedInput;
import com.mcfjit.frontend.packrat.jit.SpineIr.BrigadierArgStep;
import com.mcfjit.frontend.packrat.jit.SpineIr.BrigadierLiteralStep;
import com.mcfjit.frontend.packrat.jit.SpineIr.EarlierArgGuard;
import com.mcfjit.frontend.packrat.jit.SpineIr.FixedListBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.FrozenConst;
import com.mcfjit.frontend.packrat.jit.SpineIr.HoleLeaf;
import com.mcfjit.frontend.packrat.jit.SpineIr.MarkerBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.NegativeRuleGuard;
import com.mcfjit.frontend.packrat.jit.SpineIr.ScopeBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.SingleBinding;
import com.mcfjit.frontend.packrat.jit.SpineIr.SpineNode;
import com.mcfjit.frontend.packrat.jit.SpineIr.SpinePlan;
import com.mcfjit.frontend.packrat.jit.SpineIr.StaticSliceGuard;
import com.mcfjit.frontend.packrat.jit.SpineIr.WrappedActionNode;
import com.mcfjit.frontend.packrat.macro.CompiledSpineExecutor;
import com.mcfjit.frontend.packrat.macro.SpineCompiler;
import com.mcfjit.frontend.packrat.macro.TemplateEditBuilder;
import com.mojang.brigadier.tree.ArgumentCommandNode;
import com.mojang.brigadier.tree.CommandNode;
import com.mojang.brigadier.tree.LiteralCommandNode;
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
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.objectweb.asm.Opcodes.*;

/**
 * Universal, grammar-agnostic OW2 ASM bytecode compiler translating any stabilized Packrat
 * {@link DerivationNode} spine into an unloadable non-{@code STRONG} Java 21 {@code HiddenClass}
 * implementing {@link CompiledSpineExecutor}.
 * <p>
 * Key properties:
 * <ul>
 *   <li><b>100% grammar-agnostic</b>: zero per-command or per-argument hardcoding.</li>
 *   <li><b>Zero MemoTable overhead</b>: straight-line bytecode with {@code ConstantDynamic}
 *       ({@code MethodHandles.classDataAt}) runtime constants, O(1) {@code FixedListBinding} array
 *       cloning, and 1-cycle {@link FirstCharSpaceAnalyzer} guards.</li>
 *   <li><b>Unloadable hidden classes</b>: defined via
 *       {@link MethodHandles.Lookup#defineHiddenClassWithClassData} without
 *       {@code ClassOption.STRONG}, guaranteeing GC reclamation on reload/eviction.</li>
 *   <li><b>100% sound zero-alloc deopt</b>: returning {@code null} on any guard mismatch falls
 *       back cleanly to Tier 2 Frontier Packrat.</li>
 * </ul>
 *
 * @param <S> tracked input stream type
 * @param <T> root parsed value type
 */
public final class AsmSpineCompiler<S extends TrackedInput, T> implements SpineCompiler<S, T> {

    private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();
    private static final AtomicLong CLASS_SEQ = new AtomicLong(0);
    private static final String GENERATED_CLASS_PREFIX = "com/mcfjit/frontend/packrat/jit/GeneratedSpine$";

    private static final Handle CLASS_DATA_AT_BSM = new Handle(
            H_INVOKESTATIC,
            "java/lang/invoke/MethodHandles",
            "classDataAt",
            "(Ljava/lang/invoke/MethodHandles$Lookup;Ljava/lang/String;Ljava/lang/Class;I)Ljava/lang/Object;",
            false
    );

    private static final String EXECUTOR_IFACE = Type.getInternalName(CompiledSpineExecutor.class);
    private static final String EXECUTE_DESC =
            "("
                    + Type.getDescriptor(TrackedInput.class)
                    + "[I[I[I"
                    + Type.getDescriptor(IncrementalParseState.class)
                    + ")Ljava/lang/Object;";

    private static final String TRACKED_INPUT_INTERNAL = Type.getInternalName(TrackedInput.class);
    private static final String TRACKED_INPUT_DESC = Type.getDescriptor(TrackedInput.class);
    private static final String CMD_INPUT_INTERNAL = Type.getInternalName(CommandTrackedInput.class);
    private static final String CMD_INPUT_DESC = Type.getDescriptor(CommandTrackedInput.class);
    private static final String STATE_INTERNAL = Type.getInternalName(IncrementalParseState.class);
    private static final String STATE_DESC = Type.getDescriptor(IncrementalParseState.class);
    private static final String SCOPE_INTERNAL = Type.getInternalName(Scope.class);
    private static final String SCOPE_DESC = Type.getDescriptor(Scope.class);
    private static final String NAMED_RULE_DESC = Type.getDescriptor(NamedRule.class);
    private static final String ATOM_DESC = Type.getDescriptor(Atom.class);
    private static final String SIMPLE_ACTION_DESC = Type.getDescriptor(Rule.SimpleRuleAction.class);
    private static final String SLICE_ACTION_DESC = Type.getDescriptor(Rule.SliceRuleAction.class);
    private static final String RULE_ACTION_DESC = Type.getDescriptor(Rule.RuleAction.class);
    private static final String PARSED_CHAIN_INTERNAL = Type.getInternalName(ParsedChainResult.class);
    private static final String PARSED_CHAIN_DESC = Type.getDescriptor(ParsedChainResult.class);
    private static final String REL_NODE_INTERNAL =
            Type.getInternalName(com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode.class);
    private static final String REL_NODE_DESC =
            Type.getDescriptor(com.mcfjit.frontend.packrat.brigadier.RelativeParsedNode.class);
    private static final String REL_ARG_INTERNAL =
            Type.getInternalName(com.mcfjit.frontend.packrat.brigadier.RelativeParsedArg.class);
    private static final String REL_ARG_DESC =
            Type.getDescriptor(com.mcfjit.frontend.packrat.brigadier.RelativeParsedArg.class);
    private static final String CMD_NODE_DESC = Type.getDescriptor(CommandNode.class);
    private static final String LIT_NODE_DESC = Type.getDescriptor(LiteralCommandNode.class);
    private static final String ARG_NODE_DESC = Type.getDescriptor(ArgumentCommandNode.class);
    private static final String SPACE_CAP_DESC =
            Type.getDescriptor(FirstCharSpaceAnalyzer.SpaceMatchCapability.class);
    private static final String HELPER_INTERNAL = Type.getInternalName(SpineRuntimeHelper.class);
    private static final String HOLE_CACHE_DESC = Type.getDescriptor(SpineRuntimeHelper.HoleSliceCache.class);
    private static final String MAP_DESC = Type.getDescriptor(Map.class);
    private static final String LIST_DESC = Type.getDescriptor(List.class);
    private static final String OBJ_DESC = "Ljava/lang/Object;";
    private static final String OBJ_ARRAY_DESC = "[Ljava/lang/Object;";
    private static final String STRING_INTERNAL = "java/lang/String";
    private static final String STRING_DESC = "Ljava/lang/String;";

    private final int maxSpineNodes;
    private final int maxGlobalCompiledSpines;
    private final AtomicInteger compiledSpineCount;

    public AsmSpineCompiler() {
        this(SpineIrBuilder.DEFAULT_MAX_SPINE_NODES, 0, null);
    }

    public AsmSpineCompiler(int maxSpineNodes) {
        this(maxSpineNodes, 0, null);
    }

    /**
     * Creates a compiler capped at {@code maxGlobalCompiledSpines} total hidden classes (when
     * {@code > 0}), tracked atomically via {@code sharedCounter} (or an internal counter if null).
     */
    public AsmSpineCompiler(int maxSpineNodes, int maxGlobalCompiledSpines, AtomicInteger sharedCounter) {
        if (maxSpineNodes <= 0) {
            throw new IllegalArgumentException("maxSpineNodes must be >= 1, got " + maxSpineNodes);
        }
        this.maxSpineNodes = maxSpineNodes;
        this.maxGlobalCompiledSpines = Math.max(0, maxGlobalCompiledSpines);
        this.compiledSpineCount = sharedCounter != null ? sharedCounter : new AtomicInteger(0);
    }

    public int compiledSpineCount() {
        return compiledSpineCount.get();
    }

    public int maxGlobalCompiledSpines() {
        return maxGlobalCompiledSpines;
    }

    private boolean tryReserveCompilationSlot() {
        if (maxGlobalCompiledSpines <= 0) {
            compiledSpineCount.incrementAndGet();
            return true;
        }
        while (true) {
            int cur = compiledSpineCount.get();
            if (cur >= maxGlobalCompiledSpines) {
                return false;
            }
            if (compiledSpineCount.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /** Full compilation result exposing raw classfile bytes for bytecode verification tests. */
    public record CompiledArtifact<S extends TrackedInput, T>(
            CompiledSpineExecutor<S, T> executor,
            byte[] bytecode,
            int constantCount,
            SpinePlan plan
    ) {
    }

    @Override
    public CompiledSpineExecutor<S, T> compile(
            Grammar<S, T> grammar,
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    ) {
        CompiledArtifact<S, T> artifact = compileWithArtifact(grammar, trace, memoTable, expansion);
        return artifact != null ? artifact.executor() : null;
    }

    /**
     * Compiles the stabilized spine into an unloadable Java 21 hidden class and returns the
     * instantiated {@link CompiledSpineExecutor} alongside its raw bytecode and {@link SpinePlan},
     * or {@code null} if the spine is ineligible.
     */
    public CompiledArtifact<S, T> compileWithArtifact(
            Grammar<S, T> grammar,
            DerivationNode trace,
            MemoTable memoTable,
            TemplateEditBuilder.ExpansionResult expansion
    ) {
        Objects.requireNonNull(grammar, "grammar");
        Objects.requireNonNull(memoTable, "memoTable");
        Objects.requireNonNull(expansion, "expansion");

        if (maxGlobalCompiledSpines > 0 && compiledSpineCount.get() >= maxGlobalCompiledSpines) {
            return null;
        }

        SpinePlan plan = SpineIrBuilder.build(grammar, trace, memoTable, expansion, maxSpineNodes);
        if (plan == null) {
            return null;
        }
        if (!tryReserveCompilationSlot()) {
            return null;
        }

        String internalName = GENERATED_CLASS_PREFIX + CLASS_SEQ.incrementAndGet();
        Emitter emitter = new Emitter(internalName, plan, memoTable, expansion);
        byte[] bytecode = emitter.emitClass();
        List<Object> classData = List.copyOf(emitter.constants);

        try {
            // Explicitly omit ClassOption.STRONG so retired hidden classes unload cleanly on GC!
            MethodHandles.Lookup hiddenLookup = LOOKUP.defineHiddenClassWithClassData(bytecode, classData, false);
            Class<?> hiddenClass = hiddenLookup.lookupClass();
            MethodHandle ctor = hiddenLookup.findConstructor(hiddenClass, MethodType.methodType(void.class));
            @SuppressWarnings("unchecked")
            CompiledSpineExecutor<S, T> executor = (CompiledSpineExecutor<S, T>) ctor.invoke();
            return new CompiledArtifact<>(executor, bytecode, classData.size(), plan);
        } catch (VirtualMachineError vme) {
            throw vme;
        } catch (Throwable t) {
            throw new IllegalStateException("Failed to define hidden ASM spine class " + internalName, t);
        }
    }

    // =========================================================================
    // Bytecode Emitter
    // =========================================================================

    private static final class Emitter {

        private static final int LOCAL_THIS = 0;
        private static final int LOCAL_INPUT = 1;
        private static final int LOCAL_SEG_STARTS = 2;
        private static final int LOCAL_VAR_STARTS = 3;
        private static final int LOCAL_VAR_ENDS = 4;
        private static final int LOCAL_STATE = 5;
        private static final int LOCAL_RAW_LEN = 6;
        private static final int LOCAL_RAW_TEXT = 7;

        private record CachedOpaqueHole(
                String fieldName,
                SpineRuntimeHelper.HoleSliceCache initialCache
        ) {
        }

        private final String className;
        private final SpinePlan plan;
        private final MemoTable memoTable;
        private final TemplateEditBuilder.ExpansionResult expansion;

        private final List<Object> constants = new ArrayList<>();
        private final IdentityHashMap<Object, Integer> constantIds = new IdentityHashMap<>();
        private final IdentityHashMap<HoleLeaf, CachedOpaqueHole> opaqueHoleCaches = new IdentityHashMap<>();

        private boolean hasBrigadierNodes;
        private int localCmdInput = -1;
        private int nextLocal;
        private boolean deoptReferenced;

        Emitter(
                String className,
                SpinePlan plan,
                MemoTable memoTable,
                TemplateEditBuilder.ExpansionResult expansion
        ) {
            this.className = className;
            this.plan = plan;
            this.memoTable = memoTable;
            this.expansion = expansion;
        }

        byte[] emitClass() {
            prescan(plan.root());

            ClassWriter cw = new ClassWriter(ClassWriter.COMPUTE_FRAMES) {
                @Override
                protected ClassLoader getClassLoader() {
                    return AsmSpineCompiler.class.getClassLoader();
                }
            };

            cw.visit(
                    V21,
                    ACC_PUBLIC | ACC_FINAL | ACC_SUPER,
                    className,
                    null,
                    "java/lang/Object",
                    new String[]{EXECUTOR_IFACE}
            );

            for (CachedOpaqueHole cached : opaqueHoleCaches.values()) {
                cw.visitField(ACC_PRIVATE, cached.fieldName(), HOLE_CACHE_DESC, null, null).visitEnd();
            }

            emitConstructor(cw);
            emitExecuteMethod(cw);

            cw.visitEnd();
            return cw.toByteArray();
        }

        private void prescan(SpineNode node) {
            if (node == null) {
                return;
            }
            switch (node) {
                case FrozenConst ignored -> {
                }
                case HoleLeaf hl -> {
                    if (hl.startAnchor() != null
                            && hl.endAnchor() != null
                            && hl.maxLookaheadAnchor() != null
                            && hl.rule().value() instanceof OpaqueArgumentRule<?>) {
                        String fieldName = "cache$" + opaqueHoleCaches.size();
                        SpineRuntimeHelper.HoleSliceCache initCache = buildInitialHoleCache(hl);
                        opaqueHoleCaches.put(hl, new CachedOpaqueHole(fieldName, initCache));
                    }
                }
                case WrappedActionNode wa -> {
                    for (SpineNode ign : wa.ignoredChildren()) {
                        prescan(ign);
                    }
                    for (ScopeBinding b : wa.bindings()) {
                        if (b instanceof SingleBinding sb) {
                            prescan(sb.valueNode());
                        } else if (b instanceof FixedListBinding flb) {
                            for (SpineNode dn : flb.dynamicElementNodes()) {
                                prescan(dn);
                            }
                        }
                    }
                }
                case BrigadierLiteralStep bl -> {
                    hasBrigadierNodes = true;
                    prescan(bl.nextNode());
                }
                case BrigadierArgStep ba -> {
                    hasBrigadierNodes = true;
                    prescan(ba.argValueNode());
                    prescan(ba.nextNode());
                }
            }
        }

        private SpineRuntimeHelper.HoleSliceCache buildInitialHoleCache(HoleLeaf hl) {
            int rawLen = expansion.expandedText().length();
            int s = hl.startAnchor().resolve(expansion.segStarts(), rawLen);
            int e = hl.endAnchor().resolve(expansion.segStarts(), rawLen);
            if (s < 0 || e < s || e > rawLen) {
                return null;
            }
            MemoEntry entry = memoTable.get(s, hl.rule().ruleId());
            if (entry != null && entry.succeeded() && entry.pure() && entry.consumedLength() == e - s) {
                return new SpineRuntimeHelper.HoleSliceCache(
                        expansion.expandedText().substring(s, e),
                        entry.value()
                );
            }
            return null;
        }

        private void emitConstructor(ClassWriter cw) {
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
            mv.visitCode();
            mv.visitVarInsn(ALOAD, 0);
            mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
            for (CachedOpaqueHole cached : opaqueHoleCaches.values()) {
                if (cached.initialCache() != null) {
                    mv.visitVarInsn(ALOAD, 0);
                    emitLoadConst(mv, cached.initialCache(), HOLE_CACHE_DESC);
                    mv.visitFieldInsn(PUTFIELD, className, cached.fieldName(), HOLE_CACHE_DESC);
                }
            }
            mv.visitInsn(RETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }

        private void emitExecuteMethod(ClassWriter cw) {
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "execute", EXECUTE_DESC, null, null);
            mv.visitCode();

            // Cache rawLen and rawText in local slots once at method entry
            mv.visitVarInsn(ALOAD, LOCAL_INPUT);
            mv.visitMethodInsn(INVOKEINTERFACE, TRACKED_INPUT_INTERNAL, "rawLength", "()I", true);
            mv.visitVarInsn(ISTORE, LOCAL_RAW_LEN);

            mv.visitVarInsn(ALOAD, LOCAL_INPUT);
            mv.visitMethodInsn(INVOKEINTERFACE, TRACKED_INPUT_INTERNAL, "rawText", "()" + STRING_DESC, true);
            mv.visitVarInsn(ASTORE, LOCAL_RAW_TEXT);

            if (hasBrigadierNodes) {
                localCmdInput = 8;
                nextLocal = 9;
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                mv.visitTypeInsn(CHECKCAST, CMD_INPUT_INTERNAL);
                mv.visitVarInsn(ASTORE, localCmdInput);
            } else {
                nextLocal = 8;
            }

            Label deoptLabel = new Label();

            // For non-Brigadier full-consumption plans, verify root endAnchor == rawLen up front!
            if (plan.requireFullConsumption()) {
                PosAnchor rootEnd = nonBrigadierEndAnchor(plan.root());
                if (rootEnd != null) {
                    emitResolveAnchor(mv, rootEnd);
                    mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                    emitJump(mv, IF_ICMPNE, deoptLabel);
                }
            }

            emitNode(mv, plan.root(), -1, deoptLabel);
            mv.visitInsn(ARETURN);

            if (deoptReferenced) {
                mv.visitLabel(deoptLabel);
                mv.visitInsn(ACONST_NULL);
                mv.visitInsn(ARETURN);
            }

            mv.visitMaxs(0, 0);
            mv.visitEnd();
        }

        private void emitNode(MethodVisitor mv, SpineNode node, int dynamicCurPosLocal, Label deoptLabel) {
            if (node instanceof BrigadierLiteralStep || node instanceof BrigadierArgStep) {
                List<SpineNode> stageChain = collectCoalescableStageChain(node);
                if (stageChain != null) {
                    emitCoalescedBrigadierStage(mv, stageChain, dynamicCurPosLocal, deoptLabel);
                    return;
                }
            }
            switch (node) {
                case FrozenConst fc -> emitFrozenConst(mv, fc, dynamicCurPosLocal, deoptLabel);
                case HoleLeaf hl -> emitHoleLeaf(mv, hl, dynamicCurPosLocal, deoptLabel);
                case WrappedActionNode wa -> emitWrappedAction(mv, wa, dynamicCurPosLocal, deoptLabel);
                case BrigadierLiteralStep bl -> emitBrigadierLiteral(mv, bl, dynamicCurPosLocal, deoptLabel);
                case BrigadierArgStep ba -> emitBrigadierArg(mv, ba, dynamicCurPosLocal, deoptLabel);
            }
        }

        /**
         * Collects a contiguous chain of {@code >= 2} non-redirect Brigadier steps ending in either
         * a terminal leaf ({@code nextNode == null}) or a redirect step ({@code isRedirect}), so
         * the entire Brigadier stage can be allocated in a single O(m) {@link RelativeStage}
         * without intermediate {@code prependToHead} list copying.
         */
        private static List<SpineNode> collectCoalescableStageChain(SpineNode start) {
            List<SpineNode> chain = new ArrayList<>(4);
            SpineNode cur = start;
            while (true) {
                if (cur instanceof BrigadierLiteralStep bl) {
                    chain.add(bl);
                    if (bl.nextNode() == null || bl.isRedirect()) {
                        return chain.size() >= 2 ? chain : null;
                    }
                    cur = bl.nextNode();
                } else if (cur instanceof BrigadierArgStep ba) {
                    chain.add(ba);
                    if (ba.nextNode() == null || ba.isRedirect()) {
                        return chain.size() >= 2 ? chain : null;
                    }
                    cur = ba.nextNode();
                } else {
                    return null;
                }
            }
        }

        private void emitCoalescedBrigadierStage(
                MethodVisitor mv,
                List<SpineNode> chain,
                int initialDynamicCurPosLocal,
                Label deoptLabel
        ) {
            int m = chain.size();
            int[] startLocals = new int[m];
            int[] endLocals = new int[m];
            int[] argValLocals = new int[m];
            int argCount = 0;

            int curDynLocal = initialDynamicCurPosLocal;
            for (int i = 0; i < m; i++) {
                SpineNode step = chain.get(i);
                boolean isLast = (i == m - 1);
                if (step instanceof BrigadierLiteralStep bl) {
                    emitMustBeEmptyVars(mv, bl.mustBeEmptyVars(), deoptLabel);
                    int sLoc;
                    if (bl.startAnchor() != null) {
                        sLoc = allocLocal();
                        emitResolveAnchor(mv, bl.startAnchor());
                        mv.visitVarInsn(ISTORE, sLoc);
                        if (curDynLocal >= 0) {
                            mv.visitVarInsn(ILOAD, curDynLocal);
                            mv.visitVarInsn(ILOAD, sLoc);
                            emitJump(mv, IF_ICMPNE, deoptLabel);
                        }
                    } else {
                        sLoc = curDynLocal;
                    }
                    int litLen = bl.expectedLiteral().length();
                    int eLoc = allocLocal();
                    if (bl.endAnchor() != null) {
                        emitResolveAnchor(mv, bl.endAnchor());
                        mv.visitVarInsn(ISTORE, eLoc);
                    } else {
                        mv.visitVarInsn(ILOAD, sLoc);
                        emitIntConst(mv, litLen);
                        mv.visitInsn(IADD);
                        mv.visitVarInsn(ISTORE, eLoc);
                    }
                    if (bl.literalTouchesVar()) {
                        mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                        mv.visitVarInsn(ILOAD, sLoc);
                        mv.visitVarInsn(ILOAD, eLoc);
                        mv.visitLdcInsn(bl.expectedLiteral());
                        mv.visitMethodInsn(
                                INVOKESTATIC,
                                HELPER_INTERNAL,
                                "matchesWordExact",
                                "(" + TRACKED_INPUT_DESC + "II" + STRING_DESC + ")Z",
                                false
                        );
                        emitJump(mv, IFEQ, deoptLabel);
                    }
                    mv.visitVarInsn(ALOAD, localCmdInput);
                    emitLoadConst(mv, bl.litNode(), CMD_NODE_DESC);
                    mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "canUse", "(" + CMD_NODE_DESC + ")Z", false);
                    emitJump(mv, IFEQ, deoptLabel);

                    startLocals[i] = sLoc;
                    endLocals[i] = eLoc;
                    argValLocals[i] = -1;

                    if (!isLast || bl.nextNode() != null) {
                        emitCheckSpaceAndNonEmptyTail(mv, eLoc, deoptLabel);
                        if (bl.endAnchor() == null) {
                            curDynLocal = allocLocal();
                            mv.visitVarInsn(ILOAD, eLoc);
                            mv.visitInsn(ICONST_1);
                            mv.visitInsn(IADD);
                            mv.visitVarInsn(ISTORE, curDynLocal);
                        } else {
                            curDynLocal = -1;
                        }
                    } else {
                        mv.visitVarInsn(ILOAD, eLoc);
                        mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                        emitJump(mv, IF_ICMPNE, deoptLabel);
                    }
                } else {
                    BrigadierArgStep ba = (BrigadierArgStep) step;
                    argCount++;
                    emitMustBeEmptyVars(mv, ba.mustBeEmptyVars(), deoptLabel);
                    int sLoc;
                    if (ba.startAnchor() != null) {
                        sLoc = allocLocal();
                        emitResolveAnchor(mv, ba.startAnchor());
                        mv.visitVarInsn(ISTORE, sLoc);
                        if (curDynLocal >= 0) {
                            mv.visitVarInsn(ILOAD, curDynLocal);
                            mv.visitVarInsn(ILOAD, sLoc);
                            emitJump(mv, IF_ICMPNE, deoptLabel);
                        }
                    } else {
                        sLoc = curDynLocal;
                    }
                    int eLoc = allocLocal();
                    if (ba.argEndAnchor() != null) {
                        emitResolveAnchor(mv, ba.argEndAnchor());
                        mv.visitVarInsn(ISTORE, eLoc);
                    }

                    emitBrigadierArgGuards(mv, ba, sLoc, eLoc, deoptLabel);

                    int valLoc = allocLocal();
                    if (ba.startAnchor() != null && ba.argEndAnchor() != null) {
                        emitNode(mv, ba.argValueNode(), -1, deoptLabel);
                        mv.visitVarInsn(ASTORE, valLoc);
                    } else {
                        HoleLeaf dynLeaf = (HoleLeaf) ba.argValueNode();
                        mv.visitVarInsn(ALOAD, LOCAL_STATE);
                        mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                        emitLoadConst(mv, dynLeaf.rule(), NAMED_RULE_DESC);
                        mv.visitVarInsn(ILOAD, sLoc);
                        mv.visitMethodInsn(
                                INVOKESTATIC,
                                HELPER_INTERNAL,
                                "invokeDynamicArgRule",
                                "(" + STATE_DESC + TRACKED_INPUT_DESC + NAMED_RULE_DESC + "I)" + OBJ_DESC,
                                false
                        );
                        mv.visitVarInsn(ASTORE, valLoc);
                        mv.visitVarInsn(ALOAD, valLoc);
                        emitJump(mv, IFNULL, deoptLabel);

                        int actualEndLocal = allocLocal();
                        mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                        mv.visitMethodInsn(INVOKEINTERFACE, TRACKED_INPUT_INTERNAL, "cursor", "()I", true);
                        mv.visitVarInsn(ISTORE, actualEndLocal);
                        if (ba.argEndAnchor() != null) {
                            mv.visitVarInsn(ILOAD, actualEndLocal);
                            mv.visitVarInsn(ILOAD, eLoc);
                            emitJump(mv, IF_ICMPNE, deoptLabel);
                        } else {
                            mv.visitVarInsn(ILOAD, actualEndLocal);
                            mv.visitVarInsn(ISTORE, eLoc);
                        }
                    }

                    mv.visitVarInsn(ILOAD, eLoc);
                    mv.visitVarInsn(ILOAD, sLoc);
                    emitJump(mv, IF_ICMPLT, deoptLabel);

                    startLocals[i] = sLoc;
                    endLocals[i] = eLoc;
                    argValLocals[i] = valLoc;

                    if (!isLast || ba.nextNode() != null) {
                        emitCheckSpaceAndNonEmptyTail(mv, eLoc, deoptLabel);
                        if (ba.argEndAnchor() == null) {
                            curDynLocal = allocLocal();
                            mv.visitVarInsn(ILOAD, eLoc);
                            mv.visitInsn(ICONST_1);
                            mv.visitInsn(IADD);
                            mv.visitVarInsn(ISTORE, curDynLocal);
                        } else {
                            curDynLocal = -1;
                        }
                    } else {
                        mv.visitVarInsn(ILOAD, eLoc);
                        mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                        emitJump(mv, IF_ICMPNE, deoptLabel);
                    }
                }
            }

            // If last step is a redirect with a non-null tail, evaluate its redirected tail BEFORE assembling stage arrays!
            SpineNode lastStep = chain.get(m - 1);
            boolean endsInRedirect = (lastStep instanceof BrigadierLiteralStep bl && bl.isRedirect() && bl.nextNode() != null)
                    || (lastStep instanceof BrigadierArgStep ba && ba.isRedirect() && ba.nextNode() != null);
            int tailLocal = -1;
            if (endsInRedirect) {
                SpineNode redirectTarget = (lastStep instanceof BrigadierLiteralStep bl)
                        ? bl.nextNode()
                        : ((BrigadierArgStep) lastStep).nextNode();
                tailLocal = emitRedirectedSubNode(mv, redirectTarget, curDynLocal, deoptLabel);
            }

            // Build flat RelativeParsedNode[m] and RelativeParsedArg[argCount] in ONE pass!
            int stageStartLocal = startLocals[0];
            int nodesArrLocal = allocLocal();
            emitIntConst(mv, m);
            mv.visitTypeInsn(ANEWARRAY, REL_NODE_INTERNAL);
            mv.visitVarInsn(ASTORE, nodesArrLocal);

            int argsArrLocal = allocLocal();
            emitIntConst(mv, argCount);
            mv.visitTypeInsn(ANEWARRAY, REL_ARG_INTERNAL);
            mv.visitVarInsn(ASTORE, argsArrLocal);

            int argIdx = 0;
            for (int i = 0; i < m; i++) {
                SpineNode step = chain.get(i);
                CommandNode<?> matchedNode = (step instanceof BrigadierLiteralStep bl)
                        ? bl.litNode()
                        : ((BrigadierArgStep) step).argNode();

                int rStart = allocLocal();
                if (i == 0) {
                    mv.visitInsn(ICONST_0);
                } else {
                    mv.visitVarInsn(ILOAD, startLocals[i]);
                    mv.visitVarInsn(ILOAD, stageStartLocal);
                    mv.visitInsn(ISUB);
                }
                mv.visitVarInsn(ISTORE, rStart);

                int rEnd = allocLocal();
                mv.visitVarInsn(ILOAD, endLocals[i]);
                mv.visitVarInsn(ILOAD, stageStartLocal);
                mv.visitInsn(ISUB);
                mv.visitVarInsn(ISTORE, rEnd);

                mv.visitVarInsn(ALOAD, nodesArrLocal);
                emitIntConst(mv, i);
                emitLoadConst(mv, matchedNode, CMD_NODE_DESC);
                mv.visitVarInsn(ILOAD, rStart);
                mv.visitVarInsn(ILOAD, rEnd);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "makeRelNode",
                        "(" + CMD_NODE_DESC + "II)" + REL_NODE_DESC,
                        false
                );
                mv.visitInsn(AASTORE);

                if (step instanceof BrigadierArgStep ba) {
                    mv.visitVarInsn(ALOAD, argsArrLocal);
                    emitIntConst(mv, argIdx++);
                    mv.visitLdcInsn(ba.argNode().getName());
                    mv.visitVarInsn(ILOAD, rStart);
                    mv.visitVarInsn(ILOAD, rEnd);
                    mv.visitVarInsn(ALOAD, argValLocals[i]);
                    mv.visitMethodInsn(
                            INVOKESTATIC,
                            HELPER_INTERNAL,
                            "makeRelArg",
                            "(" + STRING_DESC + "II" + OBJ_DESC + ")" + REL_ARG_DESC,
                            false
                    );
                    mv.visitInsn(AASTORE);
                }
            }

            SpineNode firstStep = chain.getFirst();
            CommandNode<?> rootNode = (firstStep instanceof BrigadierLiteralStep bl)
                    ? bl.nodeRule().parentNode()
                    : ((BrigadierArgStep) firstStep).nodeRule().parentNode();
            CommandNode<?> lastCmdNode = (lastStep instanceof BrigadierLiteralStep bl)
                    ? bl.litNode()
                    : ((BrigadierArgStep) lastStep).argNode();

            int stageRelLenLocal = allocLocal();
            mv.visitVarInsn(ILOAD, endLocals[m - 1]);
            mv.visitVarInsn(ILOAD, stageStartLocal);
            mv.visitInsn(ISUB);
            mv.visitVarInsn(ISTORE, stageRelLenLocal);

            emitLoadConst(mv, rootNode, CMD_NODE_DESC);
            emitLoadConst(mv, lastCmdNode, CMD_NODE_DESC);
            mv.visitVarInsn(ALOAD, nodesArrLocal);
            mv.visitVarInsn(ALOAD, argsArrLocal);
            mv.visitVarInsn(ILOAD, stageRelLenLocal);
            if (endsInRedirect) {
                mv.visitVarInsn(ALOAD, tailLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "buildCoalescedRedirectStage",
                        "(" + CMD_NODE_DESC + CMD_NODE_DESC + "[" + REL_NODE_DESC + "[" + REL_ARG_DESC + "I"
                                + PARSED_CHAIN_DESC + ")" + PARSED_CHAIN_DESC,
                        false
                );
            } else {
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "buildCoalescedLeafStage",
                        "(" + CMD_NODE_DESC + CMD_NODE_DESC + "[" + REL_NODE_DESC + "[" + REL_ARG_DESC + "I)"
                                + PARSED_CHAIN_DESC,
                        false
                );
                int resLocal = allocLocal();
                mv.visitVarInsn(ASTORE, resLocal);
                mv.visitVarInsn(ALOAD, resLocal);
                emitJump(mv, IFNULL, deoptLabel);
                mv.visitVarInsn(ALOAD, resLocal);
            }
        }

        private void emitBrigadierArgGuards(
                MethodVisitor mv,
                BrigadierArgStep ba,
                int startLocal,
                int argEndLocal,
                Label deoptLabel
        ) {
            // 1. Exact Brigadier literal precedence guard when sibling literals exist
            Map<String, ?> litBranches = ba.nodeRule().literalBranches();
            if (ba.tokenTouchesVar() && !litBranches.isEmpty()) {
                if (litBranches.size() == 1) {
                    String onlyKey = litBranches.keySet().iterator().next();
                    mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                    mv.visitVarInsn(ILOAD, startLocal);
                    mv.visitLdcInsn(onlyKey);
                    mv.visitMethodInsn(
                            INVOKESTATIC,
                            HELPER_INTERNAL,
                            "matchesSingleLiteralWord",
                            "(" + TRACKED_INPUT_DESC + "I" + STRING_DESC + ")Z",
                            false
                    );
                    emitJump(mv, IFNE, deoptLabel);
                } else {
                    mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                    mv.visitVarInsn(ILOAD, startLocal);
                    emitLoadConst(mv, litBranches, MAP_DESC);
                    mv.visitMethodInsn(
                            INVOKESTATIC,
                            HELPER_INTERNAL,
                            "matchesAnyLiteralWord",
                            "(" + TRACKED_INPUT_DESC + "I" + MAP_DESC + ")Z",
                            false
                    );
                    emitJump(mv, IFNE, deoptLabel);
                }
            }

            // 2. Verify earlier unusable sibling ArgumentCommandNodes are STILL unusable
            for (ArgumentCommandNode<?, ?> unusable : ba.earlierUnusableNodes()) {
                mv.visitVarInsn(ALOAD, localCmdInput);
                emitLoadConst(mv, unusable, CMD_NODE_DESC);
                mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "canUse", "(" + CMD_NODE_DESC + ")Z", false);
                emitJump(mv, IFNE, deoptLabel);
            }

            // 3. Verify earlier usable sibling ArgumentCommandNodes still fail to shadow
            for (EarlierArgGuard g : ba.earlierUsableGuards()) {
                if (g.onlyNeedsCheckIfReachesEof()
                        && g.spaceCap() instanceof FirstCharSpaceAnalyzer.NeverContainsSpace) {
                    continue;
                }
                Label skipEarlierGuard = null;
                if (g.onlyNeedsCheckIfReachesEof()
                        && g.spaceCap() instanceof FirstCharSpaceAnalyzer.OnlyIfFirstCharIn only) {
                    char[] cs = only.rawChars();
                    if (cs.length == 1) {
                        skipEarlierGuard = new Label();
                        Label callGuard = new Label();
                        mv.visitVarInsn(ILOAD, startLocal);
                        mv.visitJumpInsn(IFLT, callGuard);
                        mv.visitVarInsn(ILOAD, startLocal);
                        mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                        mv.visitJumpInsn(IF_ICMPGE, callGuard);
                        mv.visitVarInsn(ALOAD, LOCAL_RAW_TEXT);
                        mv.visitVarInsn(ILOAD, startLocal);
                        mv.visitMethodInsn(INVOKEVIRTUAL, STRING_INTERNAL, "charAt", "(I)C", false);
                        emitIntConst(mv, cs[0]);
                        mv.visitJumpInsn(IF_ICMPNE, skipEarlierGuard);
                        mv.visitLabel(callGuard);
                    }
                }

                mv.visitVarInsn(ALOAD, LOCAL_STATE);
                mv.visitVarInsn(ALOAD, localCmdInput);
                emitLoadConst(mv, g.node(), ARG_NODE_DESC);
                emitLoadConst(mv, g.argRule(), NAMED_RULE_DESC);
                if (g.nextRule() == null) {
                    mv.visitInsn(ACONST_NULL);
                } else {
                    emitLoadConst(mv, g.nextRule(), NAMED_RULE_DESC);
                }
                emitIntConst(mv, g.isRedirect() ? 1 : 0);
                mv.visitVarInsn(ILOAD, startLocal);
                if (ba.argEndAnchor() != null) {
                    mv.visitVarInsn(ILOAD, argEndLocal);
                } else {
                    mv.visitInsn(ICONST_M1);
                }
                emitLoadConst(mv, g.spaceCap(), SPACE_CAP_DESC);
                emitIntConst(mv, g.onlyNeedsCheckIfReachesEof() ? 1 : 0);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "earlierArgBranchSucceeds",
                        "(" + STATE_DESC + CMD_INPUT_DESC + ARG_NODE_DESC + NAMED_RULE_DESC + NAMED_RULE_DESC
                                + "ZII" + SPACE_CAP_DESC + "Z)Z",
                        false
                );
                emitJump(mv, IFNE, deoptLabel);

                if (skipEarlierGuard != null) {
                    mv.visitLabel(skipEarlierGuard);
                }
            }

            // 4. Permission check on chosen argument node
            mv.visitVarInsn(ALOAD, localCmdInput);
            emitLoadConst(mv, ba.argNode(), CMD_NODE_DESC);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "canUse", "(" + CMD_NODE_DESC + ")Z", false);
            emitJump(mv, IFEQ, deoptLabel);
        }

        private void emitFrozenConst(
                MethodVisitor mv,
                FrozenConst fc,
                int dynamicCurPosLocal,
                Label deoptLabel
        ) {
            if (dynamicCurPosLocal >= 0) {
                mv.visitVarInsn(ILOAD, dynamicCurPosLocal);
                emitResolveAnchor(mv, fc.startAnchor());
                emitJump(mv, IF_ICMPNE, deoptLabel);
            }
            emitLoadConst(mv, fc.value(), OBJ_DESC);
        }

        private void emitHoleLeaf(
                MethodVisitor mv,
                HoleLeaf hl,
                int dynamicCurPosLocal,
                Label deoptLabel
        ) {
            emitMustBeEmptyVars(mv, hl.mustBeEmptyVars(), deoptLabel);

            int startLocal = allocLocal();
            emitResolveAnchor(mv, hl.startAnchor());
            mv.visitVarInsn(ISTORE, startLocal);
            if (dynamicCurPosLocal >= 0) {
                mv.visitVarInsn(ILOAD, dynamicCurPosLocal);
                mv.visitVarInsn(ILOAD, startLocal);
                emitJump(mv, IF_ICMPNE, deoptLabel);
            }

            int endLocal = allocLocal();
            emitResolveAnchor(mv, hl.endAnchor());
            mv.visitVarInsn(ISTORE, endLocal);

            int maxExLocal = allocLocal();
            emitResolveAnchor(mv, hl.maxLookaheadAnchor());
            mv.visitVarInsn(ISTORE, maxExLocal);

            int resLocal = allocLocal();
            CachedOpaqueHole cached = opaqueHoleCaches.get(hl);
            if (cached != null) {
                Label cacheHit = new Label();
                mv.visitVarInsn(ALOAD, LOCAL_THIS);
                mv.visitFieldInsn(GETFIELD, className, cached.fieldName(), HOLE_CACHE_DESC);
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                mv.visitVarInsn(ILOAD, startLocal);
                mv.visitVarInsn(ILOAD, endLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "lookupHoleSliceCache",
                        "(" + HOLE_CACHE_DESC + TRACKED_INPUT_DESC + "II)" + OBJ_DESC,
                        false
                );
                mv.visitVarInsn(ASTORE, resLocal);
                mv.visitVarInsn(ALOAD, resLocal);
                mv.visitJumpInsn(IFNONNULL, cacheHit);

                // Cache miss: invoke leaf rule unmemoized, deopt if null, update cache on success
                mv.visitVarInsn(ALOAD, LOCAL_STATE);
                emitLoadConst(mv, hl.rule(), NAMED_RULE_DESC);
                mv.visitVarInsn(ILOAD, startLocal);
                mv.visitVarInsn(ILOAD, endLocal);
                mv.visitVarInsn(ILOAD, maxExLocal);
                mv.visitMethodInsn(
                        INVOKEVIRTUAL,
                        STATE_INTERNAL,
                        "invokeLeafRuleUnmemoized",
                        "(" + NAMED_RULE_DESC + "III)" + OBJ_DESC,
                        false
                );
                mv.visitVarInsn(ASTORE, resLocal);
                mv.visitVarInsn(ALOAD, resLocal);
                emitJump(mv, IFNULL, deoptLabel);

                mv.visitVarInsn(ALOAD, LOCAL_THIS);
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                mv.visitVarInsn(ILOAD, startLocal);
                mv.visitVarInsn(ILOAD, endLocal);
                mv.visitVarInsn(ALOAD, resLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "createHoleSliceCache",
                        "(" + TRACKED_INPUT_DESC + "II" + OBJ_DESC + ")" + HOLE_CACHE_DESC,
                        false
                );
                mv.visitFieldInsn(PUTFIELD, className, cached.fieldName(), HOLE_CACHE_DESC);

                mv.visitLabel(cacheHit);
                mv.visitVarInsn(ALOAD, resLocal);
                return;
            }

            mv.visitVarInsn(ALOAD, LOCAL_STATE);
            emitLoadConst(mv, hl.rule(), NAMED_RULE_DESC);
            mv.visitVarInsn(ILOAD, startLocal);
            mv.visitVarInsn(ILOAD, endLocal);
            mv.visitVarInsn(ILOAD, maxExLocal);
            mv.visitMethodInsn(
                    INVOKEVIRTUAL,
                    STATE_INTERNAL,
                    "invokeLeafRuleUnmemoized",
                    "(" + NAMED_RULE_DESC + "III)" + OBJ_DESC,
                    false
            );
            mv.visitVarInsn(ASTORE, resLocal);
            mv.visitVarInsn(ALOAD, resLocal);
            emitJump(mv, IFNULL, deoptLabel);
            mv.visitVarInsn(ALOAD, resLocal);
        }

        private void emitWrappedAction(
                MethodVisitor mv,
                WrappedActionNode wa,
                int dynamicCurPosLocal,
                Label deoptLabel
        ) {
            if (dynamicCurPosLocal >= 0) {
                mv.visitVarInsn(ILOAD, dynamicCurPosLocal);
                emitResolveAnchor(mv, wa.startAnchor());
                emitJump(mv, IF_ICMPNE, deoptLabel);
            }

            emitMustBeEmptyVars(mv, wa.mustBeEmptyVars(), deoptLabel);

            // 1. Pre-guards (failed earlier PEG alternatives)
            for (NegativeRuleGuard guard : wa.preGuards()) {
                char[] firstChars = FirstCharSpaceAnalyzer.possibleFirstChars(guard.rule());
                if (firstChars != null && firstChars.length == 1) {
                    // Inline 1-char fast-skip directly in bytecode (0 helper calls on mismatch!)
                    int gPosLocal = allocLocal();
                    emitResolveAnchor(mv, guard.startAnchor());
                    mv.visitVarInsn(ISTORE, gPosLocal);
                    mv.visitVarInsn(ILOAD, gPosLocal);
                    emitJump(mv, IFLT, deoptLabel);
                    mv.visitVarInsn(ILOAD, gPosLocal);
                    mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                    emitJump(mv, IF_ICMPGT, deoptLabel);

                    Label skipGuard = new Label();
                    mv.visitVarInsn(ILOAD, gPosLocal);
                    mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                    mv.visitJumpInsn(IF_ICMPEQ, skipGuard);

                    mv.visitVarInsn(ALOAD, LOCAL_RAW_TEXT);
                    mv.visitVarInsn(ILOAD, gPosLocal);
                    mv.visitMethodInsn(INVOKEVIRTUAL, STRING_INTERNAL, "charAt", "(I)C", false);
                    emitIntConst(mv, firstChars[0]);
                    mv.visitJumpInsn(IF_ICMPNE, skipGuard);

                    mv.visitVarInsn(ALOAD, LOCAL_STATE);
                    emitLoadConst(mv, guard.rule(), NAMED_RULE_DESC);
                    mv.visitVarInsn(ILOAD, gPosLocal);
                    mv.visitMethodInsn(
                            INVOKEVIRTUAL,
                            STATE_INTERNAL,
                            "verifyRuleFailsAt",
                            "(" + NAMED_RULE_DESC + "I)Z",
                            false
                    );
                    emitJump(mv, IFEQ, deoptLabel);
                    mv.visitLabel(skipGuard);
                } else if (firstChars != null) {
                    mv.visitVarInsn(ALOAD, LOCAL_STATE);
                    mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                    emitLoadConst(mv, guard.rule(), NAMED_RULE_DESC);
                    emitResolveAnchor(mv, guard.startAnchor());
                    emitLoadConst(mv, firstChars, "[C");
                    mv.visitMethodInsn(
                            INVOKESTATIC,
                            HELPER_INTERNAL,
                            "verifyRuleFailsFast",
                            "(" + STATE_DESC + TRACKED_INPUT_DESC + NAMED_RULE_DESC + "I[C)Z",
                            false
                    );
                    emitJump(mv, IFEQ, deoptLabel);
                } else {
                    mv.visitVarInsn(ALOAD, LOCAL_STATE);
                    emitLoadConst(mv, guard.rule(), NAMED_RULE_DESC);
                    emitResolveAnchor(mv, guard.startAnchor());
                    mv.visitMethodInsn(
                            INVOKEVIRTUAL,
                            STATE_INTERNAL,
                            "verifyRuleFailsAt",
                            "(" + NAMED_RULE_DESC + "I)Z",
                            false
                    );
                    emitJump(mv, IFEQ, deoptLabel);
                }
            }

            // 2. Static slice & non-whitespace guards
            for (StaticSliceGuard sg : wa.staticGuards()) {
                if (sg.requireNotWhitespace()) {
                    mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                    emitResolveAnchor(mv, sg.startAnchor());
                    mv.visitMethodInsn(
                            INVOKESTATIC,
                            HELPER_INTERNAL,
                            "isNotWhitespaceAt",
                            "(" + TRACKED_INPUT_DESC + "I)Z",
                            false
                    );
                    emitJump(mv, IFEQ, deoptLabel);
                } else {
                    mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                    emitResolveAnchor(mv, sg.startAnchor());
                    mv.visitLdcInsn(sg.expectedSlice());
                    mv.visitMethodInsn(
                            INVOKESTATIC,
                            HELPER_INTERNAL,
                            "matchesStaticSlice",
                            "(" + TRACKED_INPUT_DESC + "I" + STRING_DESC + ")Z",
                            false
                    );
                    emitJump(mv, IFEQ, deoptLabel);
                }
            }

            // 3. Ignored children (evaluated for side-effect-free validation before Scope push)
            for (SpineNode ign : wa.ignoredChildren()) {
                emitNode(mv, ign, -1, deoptLabel);
                mv.visitInsn(POP);
            }

            // 4. Evaluate ALL dynamic binding values into local slots BEFORE Scope.pushFrame()
            //    so any deopt inside a child leaves zero leaked Scope frames!
            List<ScopeBinding> bindings = wa.bindings();
            int bindingCount = bindings.size();
            int[][] evaluatedLocals = new int[bindingCount][];
            for (int i = 0; i < bindingCount; i++) {
                ScopeBinding b = bindings.get(i);
                if (b instanceof SingleBinding sb) {
                    emitNode(mv, sb.valueNode(), -1, deoptLabel);
                    int loc = allocLocal();
                    mv.visitVarInsn(ASTORE, loc);
                    evaluatedLocals[i] = new int[]{loc};
                } else if (b instanceof FixedListBinding flb) {
                    List<SpineNode> dynNodes = flb.dynamicElementNodes();
                    int[] locs = new int[dynNodes.size()];
                    for (int j = 0; j < dynNodes.size(); j++) {
                        emitNode(mv, dynNodes.get(j), -1, deoptLabel);
                        int loc = allocLocal();
                        mv.visitVarInsn(ASTORE, loc);
                        locs[j] = loc;
                    }
                    evaluatedLocals[i] = locs;
                }
            }

            // 5. Push Scope frame, bind all values, invoke action (helper pops frame in finally!)
            int scopeLocal = allocLocal();
            mv.visitVarInsn(ALOAD, LOCAL_STATE);
            mv.visitMethodInsn(INVOKEVIRTUAL, STATE_INTERNAL, "scope", "()" + SCOPE_DESC, false);
            mv.visitVarInsn(ASTORE, scopeLocal);

            mv.visitVarInsn(ALOAD, scopeLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, SCOPE_INTERNAL, "pushFrame", "()V", false);

            for (int i = 0; i < bindingCount; i++) {
                ScopeBinding b = bindings.get(i);
                if (b instanceof SingleBinding sb) {
                    mv.visitVarInsn(ALOAD, scopeLocal);
                    emitLoadConst(mv, sb.atom(), ATOM_DESC);
                    mv.visitVarInsn(ALOAD, evaluatedLocals[i][0]);
                    mv.visitMethodInsn(
                            INVOKEVIRTUAL, SCOPE_INTERNAL, "put", "(" + ATOM_DESC + OBJ_DESC + ")V", false);
                } else if (b instanceof MarkerBinding mb) {
                    mv.visitVarInsn(ALOAD, scopeLocal);
                    emitLoadConst(mv, mb.atom(), ATOM_DESC);
                    if (mb.constantValue() == null) {
                        mv.visitInsn(ACONST_NULL);
                    } else {
                        emitLoadConst(mv, mb.constantValue(), OBJ_DESC);
                    }
                    mv.visitMethodInsn(
                            INVOKEVIRTUAL, SCOPE_INTERNAL, "put", "(" + ATOM_DESC + OBJ_DESC + ")V", false);
                } else if (b instanceof FixedListBinding flb) {
                    int[] dynIndices = flb.dynamicSlotIndices();
                    int[] dynLocals = evaluatedLocals[i];
                    mv.visitVarInsn(ALOAD, scopeLocal);
                    emitLoadConst(mv, flb.listAtom(), ATOM_DESC);

                    if (dynIndices.length == 1) {
                        emitLoadConst(mv, flb.frozenTemplateArray(), OBJ_ARRAY_DESC);
                        emitIntConst(mv, dynIndices[0]);
                        mv.visitVarInsn(ALOAD, dynLocals[0]);
                        mv.visitMethodInsn(
                                INVOKESTATIC,
                                HELPER_INTERNAL,
                                "asFixedList1",
                                "(" + OBJ_ARRAY_DESC + "I" + OBJ_DESC + ")" + LIST_DESC,
                                false
                        );
                    } else if (dynIndices.length == 2) {
                        emitLoadConst(mv, flb.frozenTemplateArray(), OBJ_ARRAY_DESC);
                        emitIntConst(mv, dynIndices[0]);
                        mv.visitVarInsn(ALOAD, dynLocals[0]);
                        emitIntConst(mv, dynIndices[1]);
                        mv.visitVarInsn(ALOAD, dynLocals[1]);
                        mv.visitMethodInsn(
                                INVOKESTATIC,
                                HELPER_INTERNAL,
                                "asFixedList2",
                                "(" + OBJ_ARRAY_DESC + "I" + OBJ_DESC + "I" + OBJ_DESC + ")" + LIST_DESC,
                                false
                        );
                    } else {
                        int arrLocal = allocLocal();
                        emitLoadConst(mv, flb.frozenTemplateArray(), OBJ_ARRAY_DESC);
                        mv.visitMethodInsn(INVOKEVIRTUAL, OBJ_ARRAY_DESC, "clone", "()" + OBJ_DESC, false);
                        mv.visitTypeInsn(CHECKCAST, OBJ_ARRAY_DESC);
                        mv.visitVarInsn(ASTORE, arrLocal);
                        for (int j = 0; j < dynIndices.length; j++) {
                            mv.visitVarInsn(ALOAD, arrLocal);
                            emitIntConst(mv, dynIndices[j]);
                            mv.visitVarInsn(ALOAD, dynLocals[j]);
                            mv.visitInsn(AASTORE);
                        }
                        mv.visitVarInsn(ALOAD, arrLocal);
                        mv.visitMethodInsn(
                                INVOKESTATIC, HELPER_INTERNAL, "asList", "(" + OBJ_ARRAY_DESC + ")" + LIST_DESC, false);
                    }

                    mv.visitMethodInsn(
                            INVOKEVIRTUAL, SCOPE_INTERNAL, "put", "(" + ATOM_DESC + OBJ_DESC + ")V", false);
                }
            }

            Rule.RuleAction<?, ?> action = wa.rule().action();
            if (wa.isSimpleAction() && action instanceof Rule.SimpleRuleAction<?, ?> simpleAct) {
                emitLoadConst(mv, simpleAct, SIMPLE_ACTION_DESC);
                mv.visitVarInsn(ALOAD, scopeLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "invokeSimpleAction",
                        "(" + SIMPLE_ACTION_DESC + SCOPE_DESC + ")" + OBJ_DESC,
                        false
                );
            } else if (action instanceof Rule.SliceRuleAction<?, ?> sliceAct) {
                emitLoadConst(mv, sliceAct, SLICE_ACTION_DESC);
                mv.visitVarInsn(ALOAD, scopeLocal);
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                emitResolveAnchor(mv, wa.startAnchor());
                emitResolveAnchor(mv, wa.endAnchor());
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "invokeSliceAction",
                        "(" + SLICE_ACTION_DESC + SCOPE_DESC + TRACKED_INPUT_DESC + "II)" + OBJ_DESC,
                        false
                );
            } else {
                emitLoadConst(mv, action, RULE_ACTION_DESC);
                mv.visitVarInsn(ALOAD, LOCAL_STATE);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "invokeRuleAction",
                        "(" + RULE_ACTION_DESC + STATE_DESC + ")" + OBJ_DESC,
                        false
                );
            }

            int resLocal = allocLocal();
            mv.visitVarInsn(ASTORE, resLocal);
            mv.visitVarInsn(ALOAD, resLocal);
            emitJump(mv, IFNULL, deoptLabel);
            mv.visitVarInsn(ALOAD, resLocal);
        }

        private void emitBrigadierLiteral(
                MethodVisitor mv,
                BrigadierLiteralStep bl,
                int dynamicCurPosLocal,
                Label deoptLabel
        ) {
            emitMustBeEmptyVars(mv, bl.mustBeEmptyVars(), deoptLabel);

            int startLocal;
            if (bl.startAnchor() != null) {
                startLocal = allocLocal();
                emitResolveAnchor(mv, bl.startAnchor());
                mv.visitVarInsn(ISTORE, startLocal);
                if (dynamicCurPosLocal >= 0) {
                    mv.visitVarInsn(ILOAD, dynamicCurPosLocal);
                    mv.visitVarInsn(ILOAD, startLocal);
                    emitJump(mv, IF_ICMPNE, deoptLabel);
                }
            } else {
                startLocal = dynamicCurPosLocal;
            }

            int litLen = bl.expectedLiteral().length();
            int endLocal = allocLocal();
            if (bl.endAnchor() != null) {
                emitResolveAnchor(mv, bl.endAnchor());
                mv.visitVarInsn(ISTORE, endLocal);
            } else {
                mv.visitVarInsn(ILOAD, startLocal);
                emitIntConst(mv, litLen);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, endLocal);
            }

            if (bl.literalTouchesVar()) {
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                mv.visitVarInsn(ILOAD, startLocal);
                mv.visitVarInsn(ILOAD, endLocal);
                mv.visitLdcInsn(bl.expectedLiteral());
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "matchesWordExact",
                        "(" + TRACKED_INPUT_DESC + "II" + STRING_DESC + ")Z",
                        false
                );
                emitJump(mv, IFEQ, deoptLabel);
            }

            // Permission check on literal node
            mv.visitVarInsn(ALOAD, localCmdInput);
            emitLoadConst(mv, bl.litNode(), CMD_NODE_DESC);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "canUse", "(" + CMD_NODE_DESC + ")Z", false);
            emitJump(mv, IFEQ, deoptLabel);

            if (bl.nextNode() == null) {
                // Terminal literal: verify exact EOF and return frozen leaf ParsedChainResult
                mv.visitVarInsn(ILOAD, endLocal);
                mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                emitJump(mv, IF_ICMPNE, deoptLabel);
                emitLoadConst(mv, bl.frozenLeafResultOrNull(), OBJ_DESC);
                return;
            }

            // Non-terminal literal: require ' ' separator followed by >= 1 character
            emitCheckSpaceAndNonEmptyTail(mv, endLocal, deoptLabel);

            int nextStartLocal = -1;
            if (bl.endAnchor() == null) {
                nextStartLocal = allocLocal();
                mv.visitVarInsn(ILOAD, endLocal);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, nextStartLocal);
            }

            if (bl.isRedirect()) {
                int tailLocal = emitRedirectedSubNode(mv, bl.nextNode(), nextStartLocal, deoptLabel);
                emitLoadConst(mv, bl.nodeRule().parentNode(), CMD_NODE_DESC);
                emitLoadConst(mv, bl.litNode(), LIT_NODE_DESC);
                emitIntConst(mv, litLen);
                mv.visitVarInsn(ALOAD, tailLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "buildRedirectLiteralStage",
                        "(" + CMD_NODE_DESC + LIT_NODE_DESC + "I" + PARSED_CHAIN_DESC + ")" + PARSED_CHAIN_DESC,
                        false
                );
            } else {
                emitNode(mv, bl.nextNode(), nextStartLocal, deoptLabel);
                mv.visitTypeInsn(CHECKCAST, PARSED_CHAIN_INTERNAL);
                int subLocal = allocLocal();
                mv.visitVarInsn(ASTORE, subLocal);

                emitLoadConst(mv, bl.nodeRule().parentNode(), CMD_NODE_DESC);
                emitLoadConst(mv, bl.litNode(), LIT_NODE_DESC);
                emitIntConst(mv, litLen);
                mv.visitVarInsn(ALOAD, subLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "prependLiteralStage",
                        "(" + CMD_NODE_DESC + LIT_NODE_DESC + "I" + PARSED_CHAIN_DESC + ")" + PARSED_CHAIN_DESC,
                        false
                );
            }
        }

        private void emitBrigadierArg(
                MethodVisitor mv,
                BrigadierArgStep ba,
                int dynamicCurPosLocal,
                Label deoptLabel
        ) {
            emitMustBeEmptyVars(mv, ba.mustBeEmptyVars(), deoptLabel);

            int startLocal;
            if (ba.startAnchor() != null) {
                startLocal = allocLocal();
                emitResolveAnchor(mv, ba.startAnchor());
                mv.visitVarInsn(ISTORE, startLocal);
                if (dynamicCurPosLocal >= 0) {
                    mv.visitVarInsn(ILOAD, dynamicCurPosLocal);
                    mv.visitVarInsn(ILOAD, startLocal);
                    emitJump(mv, IF_ICMPNE, deoptLabel);
                }
            } else {
                startLocal = dynamicCurPosLocal;
            }

            int argEndLocal = allocLocal();
            if (ba.argEndAnchor() != null) {
                emitResolveAnchor(mv, ba.argEndAnchor());
                mv.visitVarInsn(ISTORE, argEndLocal);
            }

            emitBrigadierArgGuards(mv, ba, startLocal, argEndLocal, deoptLabel);

            // 5. Evaluate argument value (anchored IR subtree OR dynamic mid-variable cursor arg)
            int argValLocal = allocLocal();
            if (ba.startAnchor() != null && ba.argEndAnchor() != null) {
                emitNode(mv, ba.argValueNode(), -1, deoptLabel);
                mv.visitVarInsn(ASTORE, argValLocal);
            } else {
                HoleLeaf dynLeaf = (HoleLeaf) ba.argValueNode();
                mv.visitVarInsn(ALOAD, LOCAL_STATE);
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                emitLoadConst(mv, dynLeaf.rule(), NAMED_RULE_DESC);
                mv.visitVarInsn(ILOAD, startLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "invokeDynamicArgRule",
                        "(" + STATE_DESC + TRACKED_INPUT_DESC + NAMED_RULE_DESC + "I)" + OBJ_DESC,
                        false
                );
                mv.visitVarInsn(ASTORE, argValLocal);
                mv.visitVarInsn(ALOAD, argValLocal);
                emitJump(mv, IFNULL, deoptLabel);

                int actualEndLocal = allocLocal();
                mv.visitVarInsn(ALOAD, LOCAL_INPUT);
                mv.visitMethodInsn(INVOKEINTERFACE, TRACKED_INPUT_INTERNAL, "cursor", "()I", true);
                mv.visitVarInsn(ISTORE, actualEndLocal);

                if (ba.argEndAnchor() != null) {
                    mv.visitVarInsn(ILOAD, actualEndLocal);
                    mv.visitVarInsn(ILOAD, argEndLocal);
                    emitJump(mv, IF_ICMPNE, deoptLabel);
                } else {
                    mv.visitVarInsn(ILOAD, actualEndLocal);
                    mv.visitVarInsn(ISTORE, argEndLocal);
                }
            }

            int relEndLocal = allocLocal();
            mv.visitVarInsn(ILOAD, argEndLocal);
            mv.visitVarInsn(ILOAD, startLocal);
            mv.visitInsn(ISUB);
            mv.visitVarInsn(ISTORE, relEndLocal);
            mv.visitVarInsn(ILOAD, relEndLocal);
            emitJump(mv, IFLT, deoptLabel);

            // 6. Terminal vs Continuation / Redirect stage assembly
            if (ba.nextNode() == null) {
                mv.visitVarInsn(ILOAD, argEndLocal);
                mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                emitJump(mv, IF_ICMPNE, deoptLabel);

                emitLoadConst(mv, ba.nodeRule().parentNode(), CMD_NODE_DESC);
                emitLoadConst(mv, ba.argNode(), ARG_NODE_DESC);
                mv.visitVarInsn(ILOAD, relEndLocal);
                mv.visitVarInsn(ALOAD, argValLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "buildLeafArgStage",
                        "(" + CMD_NODE_DESC + ARG_NODE_DESC + "I" + OBJ_DESC + ")" + PARSED_CHAIN_DESC,
                        false
                );
                int resLocal = allocLocal();
                mv.visitVarInsn(ASTORE, resLocal);
                mv.visitVarInsn(ALOAD, resLocal);
                emitJump(mv, IFNULL, deoptLabel);
                mv.visitVarInsn(ALOAD, resLocal);
                return;
            }

            emitCheckSpaceAndNonEmptyTail(mv, argEndLocal, deoptLabel);

            int nextStartLocal = -1;
            if (ba.argEndAnchor() == null) {
                nextStartLocal = allocLocal();
                mv.visitVarInsn(ILOAD, argEndLocal);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IADD);
                mv.visitVarInsn(ISTORE, nextStartLocal);
            }

            if (ba.isRedirect()) {
                int tailLocal = emitRedirectedSubNode(mv, ba.nextNode(), nextStartLocal, deoptLabel);
                emitLoadConst(mv, ba.nodeRule().parentNode(), CMD_NODE_DESC);
                emitLoadConst(mv, ba.argNode(), ARG_NODE_DESC);
                mv.visitVarInsn(ILOAD, relEndLocal);
                mv.visitVarInsn(ALOAD, argValLocal);
                mv.visitVarInsn(ALOAD, tailLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "buildRedirectArgStage",
                        "(" + CMD_NODE_DESC + ARG_NODE_DESC + "I" + OBJ_DESC + PARSED_CHAIN_DESC + ")"
                                + PARSED_CHAIN_DESC,
                        false
                );
            } else {
                emitNode(mv, ba.nextNode(), nextStartLocal, deoptLabel);
                mv.visitTypeInsn(CHECKCAST, PARSED_CHAIN_INTERNAL);
                int subLocal = allocLocal();
                mv.visitVarInsn(ASTORE, subLocal);

                emitLoadConst(mv, ba.nodeRule().parentNode(), CMD_NODE_DESC);
                emitLoadConst(mv, ba.argNode(), ARG_NODE_DESC);
                mv.visitVarInsn(ILOAD, relEndLocal);
                mv.visitVarInsn(ALOAD, argValLocal);
                mv.visitVarInsn(ALOAD, subLocal);
                mv.visitMethodInsn(
                        INVOKESTATIC,
                        HELPER_INTERNAL,
                        "prependArgStage",
                        "(" + CMD_NODE_DESC + ARG_NODE_DESC + "I" + OBJ_DESC + PARSED_CHAIN_DESC + ")"
                                + PARSED_CHAIN_DESC,
                        false
                );
            }
        }

        /**
         * Emits balanced {@code enterRedirect() / nextNode / depthCheck / exitRedirect()} with
         * zero try-catch tables and guaranteed {@code exitRedirect()} on both normal and deopt paths.
         */
        private int emitRedirectedSubNode(
                MethodVisitor mv,
                SpineNode nextNode,
                int nextStartLocal,
                Label outerDeoptLabel
        ) {
            mv.visitVarInsn(ALOAD, localCmdInput);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "enterRedirect", "()Z", false);
            emitJump(mv, IFEQ, outerDeoptLabel);

            Label redirDeopt = new Label();
            Label redirOk = new Label();
            int tailLocal = allocLocal();

            emitNode(mv, nextNode, nextStartLocal, redirDeopt);
            mv.visitTypeInsn(CHECKCAST, PARSED_CHAIN_INTERNAL);
            mv.visitVarInsn(ASTORE, tailLocal);

            // Verify currentRedirectDepth + tail.redirectCount() <= maxRedirectDepth
            mv.visitVarInsn(ALOAD, localCmdInput);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "currentRedirectDepth", "()I", false);
            mv.visitVarInsn(ALOAD, tailLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, PARSED_CHAIN_INTERNAL, "redirectCount", "()I", false);
            mv.visitInsn(IADD);
            mv.visitVarInsn(ALOAD, localCmdInput);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "maxRedirectDepth", "()I", false);
            mv.visitJumpInsn(IF_ICMPGT, redirDeopt);

            mv.visitVarInsn(ALOAD, localCmdInput);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "exitRedirect", "()V", false);
            mv.visitJumpInsn(GOTO, redirOk);

            mv.visitLabel(redirDeopt);
            mv.visitVarInsn(ALOAD, localCmdInput);
            mv.visitMethodInsn(INVOKEVIRTUAL, CMD_INPUT_INTERNAL, "exitRedirect", "()V", false);
            emitJump(mv, GOTO, outerDeoptLabel);

            mv.visitLabel(redirOk);
            return tailLocal;
        }

        private void emitCheckSpaceAndNonEmptyTail(MethodVisitor mv, int posLocal, Label deoptLabel) {
            // Require pos + 1 < rawLen && rawText.charAt(pos) == ' '
            mv.visitVarInsn(ILOAD, posLocal);
            mv.visitInsn(ICONST_1);
            mv.visitInsn(IADD);
            mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
            emitJump(mv, IF_ICMPGE, deoptLabel);

            mv.visitVarInsn(ALOAD, LOCAL_RAW_TEXT);
            mv.visitVarInsn(ILOAD, posLocal);
            mv.visitMethodInsn(INVOKEVIRTUAL, STRING_INTERNAL, "charAt", "(I)C", false);
            mv.visitIntInsn(BIPUSH, ' ');
            emitJump(mv, IF_ICMPNE, deoptLabel);
        }

        private void emitMustBeEmptyVars(MethodVisitor mv, int[] mustBeEmptyVars, Label deoptLabel) {
            for (int v : mustBeEmptyVars) {
                mv.visitVarInsn(ALOAD, LOCAL_VAR_STARTS);
                emitIntConst(mv, v);
                mv.visitInsn(IALOAD);
                mv.visitVarInsn(ALOAD, LOCAL_VAR_ENDS);
                emitIntConst(mv, v);
                mv.visitInsn(IALOAD);
                emitJump(mv, IF_ICMPNE, deoptLabel);
            }
        }

        private void emitResolveAnchor(MethodVisitor mv, PosAnchor anchor) {
            if (anchor.isEofPlusOne()) {
                mv.visitVarInsn(ILOAD, LOCAL_RAW_LEN);
                mv.visitInsn(ICONST_1);
                mv.visitInsn(IADD);
                return;
            }
            mv.visitVarInsn(ALOAD, LOCAL_SEG_STARTS);
            emitIntConst(mv, anchor.segIdx());
            mv.visitInsn(IALOAD);
            if (anchor.localOffset() != 0) {
                emitIntConst(mv, anchor.localOffset());
                mv.visitInsn(IADD);
            }
        }

        private void emitLoadConst(MethodVisitor mv, Object value, String descriptor) {
            Objects.requireNonNull(value, "classData constant must be non-null");
            Integer idx = constantIds.get(value);
            if (idx == null) {
                idx = constants.size();
                constants.add(value);
                constantIds.put(value, idx);
            }
            mv.visitLdcInsn(new ConstantDynamic("_", descriptor, CLASS_DATA_AT_BSM, idx));
        }

        private void emitJump(MethodVisitor mv, int opcode, Label target) {
            mv.visitJumpInsn(opcode, target);
            deoptReferenced = true;
        }

        private int allocLocal() {
            return nextLocal++;
        }

        private static PosAnchor nonBrigadierEndAnchor(SpineNode root) {
            return switch (root) {
                case FrozenConst fc -> fc.endAnchor();
                case HoleLeaf hl -> hl.endAnchor();
                case WrappedActionNode wa -> wa.endAnchor();
                case BrigadierLiteralStep ignored -> null;
                case BrigadierArgStep ignored -> null;
            };
        }

        private static void emitIntConst(MethodVisitor mv, int v) {
            switch (v) {
                case -1 -> mv.visitInsn(ICONST_M1);
                case 0 -> mv.visitInsn(ICONST_0);
                case 1 -> mv.visitInsn(ICONST_1);
                case 2 -> mv.visitInsn(ICONST_2);
                case 3 -> mv.visitInsn(ICONST_3);
                case 4 -> mv.visitInsn(ICONST_4);
                case 5 -> mv.visitInsn(ICONST_5);
                default -> {
                    if (v >= Byte.MIN_VALUE && v <= Byte.MAX_VALUE) {
                        mv.visitIntInsn(BIPUSH, v);
                    } else if (v >= Short.MIN_VALUE && v <= Short.MAX_VALUE) {
                        mv.visitIntInsn(SIPUSH, v);
                    } else {
                        mv.visitLdcInsn(v);
                    }
                }
            }
        }
    }
}
