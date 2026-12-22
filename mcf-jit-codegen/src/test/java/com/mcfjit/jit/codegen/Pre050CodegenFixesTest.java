package com.mcfjit.jit.codegen;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.PromotedSlot;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.ShadowSpillMeta;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;
import org.objectweb.asm.Type;

import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.objectweb.asm.Opcodes.*;

/**
 * Targeted unit tests for pre-0.5.0 stabilization fixes in {@code :mcf-jit-codegen}:
 * <ul>
 *   <li><b>P1-B1</b>: Unboxed Tier-4 macro stringification rejects {@code OBJECT}/{@code DOUBLE}/
 *       {@code FLOAT}/{@code BOOL} holes (including {@code ArgKind.STRING}, {@code Expr.Const(Expr|NbtValueExpr)},
 *       and {@code NbtValueExpr.StringSlice}), plus defense-in-depth in
 *       {@link ExprBytecodeEmitter#emitExprAsString} routing through {@code macroArgAsString}</li>
 *   <li><b>P1-B6</b>: {@link CfgMethodOutliner} and {@link McfBytecodeCompiler} traverse IR locals inside
 *       {@code Expr.Const(Expr)}, {@code Expr.Const(NbtValueExpr)}, and {@code NbtValueExpr.StringSlice}</li>
 *   <li><b>P2-3</b>: {@link MockRuntimeOps} {@code drainStateFrames} {@code savedDepth == 1} fast path and
 *       clean multi-frame drain</li>
 *   <li><b>Stage 3 P2-2</b>: {@link JitExecState} flat block cache fields ({@code cachedBlockChunk},
 *       {@code cachedBlockChunkSection}, {@code cachedBlockUnloadEpoch}) cleared on
 *       {@code invalidateBlockCache}/{@code reset}/{@code scrub}/{@code releaseAll} and preserved on
 *       {@code scrubPredicateKeepingBlockCache}</li>
 *   <li><b>P3</b>: Outlined fused macro emits {@code runMacro} as {@code ACC_PRIVATE | ACC_STATIC}</li>
 * </ul>
 */
class Pre050CodegenFixesTest {

    @FunctionalInterface
    public interface TestInvoker {
        boolean tryExecute(
                Object source,
                Object permKey,
                Object[] rawArgs,
                Object parseState,
                Object execState,
                Object level,
                Object executor,
                double x, double y, double z,
                float yaw, float pitch,
                int ctxFlags
        );
    }

    private static final String INVOKER_INTERNAL = Type.getInternalName(TestInvoker.class);
    private static final String INVOKER_DESC =
            "(Ljava/lang/Object;Ljava/lang/Object;[Ljava/lang/Object;Ljava/lang/Object;"
                    + "Ljava/lang/Object;Ljava/lang/Object;Ljava/lang/Object;DDDFFI)Z";

    private static final CallSiteResolver NOOP_RESOLVER = new CallSiteResolver() {
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return new MutableCallSite(RuntimeAbiSpec.forMock().plainMethodType()); }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return new MutableCallSite(RuntimeAbiSpec.forMock().plainMethodType()); }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return new MutableCallSite(RuntimeAbiSpec.forMock().macroMethodType()); }
    };

    private static FusedMacroPrologueSpec makePrologue(ValueType... holeTypes) {
        return new FusedMacroPrologueSpec() {
            @Override public String interfaceInternalName() { return INVOKER_INTERNAL; }
            @Override public String entryMethodName() { return "tryExecute"; }
            @Override public String entryMethodDesc() { return INVOKER_DESC; }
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
            @Override public int holeCount() { return holeTypes.length; }
            @Override public ValueType holeStorageType(int holeIndex) { return holeTypes[holeIndex]; }
            @Override public ClassLoader frameClassLoader() { return TestInvoker.class.getClassLoader(); }

            @Override
            public void emitFieldsAndCtor(ClassWriter cw, String genClass) {
                MethodVisitor mv = cw.visitMethod(ACC_PUBLIC, "<init>", "()V", null, null);
                mv.visitCode();
                mv.visitVarInsn(ALOAD, 0);
                mv.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
                mv.visitInsn(RETURN);
                mv.visitMaxs(0, 0);
                mv.visitEnd();
            }

            @Override
            public boolean emitPhase1Body(
                    MethodVisitor mv, String genClass, ConstEmitter constEmitter,
                    ValueType[] targetTypes, int[] targetLocals, int boxedHoleArrayLocal,
                    int nextFreeLocal, Label deoptLabel
            ) {
                for (int k = 0; k < holeTypes.length; k++) {
                    mv.visitVarInsn(ALOAD, 3);
                    ExprBytecodeEmitter.pushInt(mv, k);
                    mv.visitInsn(AALOAD);
                    if (targetTypes != null && targetLocals != null) {
                        switch (targetTypes[k]) {
                            case INT -> {
                                mv.visitTypeInsn(CHECKCAST, "java/lang/Integer");
                                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Integer", "intValue", "()I", false);
                                mv.visitVarInsn(ISTORE, targetLocals[k]);
                            }
                            case BOOL -> {
                                mv.visitTypeInsn(CHECKCAST, "java/lang/Boolean");
                                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Boolean", "booleanValue", "()Z", false);
                                mv.visitVarInsn(ISTORE, targetLocals[k]);
                            }
                            case DOUBLE -> {
                                mv.visitTypeInsn(CHECKCAST, "java/lang/Double");
                                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Double", "doubleValue", "()D", false);
                                mv.visitVarInsn(DSTORE, targetLocals[k]);
                            }
                            case FLOAT -> {
                                mv.visitTypeInsn(CHECKCAST, "java/lang/Float");
                                mv.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Float", "floatValue", "()F", false);
                                mv.visitVarInsn(FSTORE, targetLocals[k]);
                            }
                            case STRING -> {
                                mv.visitTypeInsn(CHECKCAST, "java/lang/String");
                                mv.visitVarInsn(ASTORE, targetLocals[k]);
                            }
                            default -> mv.visitVarInsn(ASTORE, targetLocals[k]);
                        }
                    } else {
                        int tmp = nextFreeLocal;
                        mv.visitVarInsn(ASTORE, tmp);
                        mv.visitVarInsn(ALOAD, boxedHoleArrayLocal);
                        ExprBytecodeEmitter.pushInt(mv, k);
                        mv.visitVarInsn(ALOAD, tmp);
                        mv.visitInsn(AASTORE);
                    }
                }
                return false;
            }
        };
    }

    // ---- P1-B1: Unboxed Tier-4 macro stringification parity ----

    @Test
    void p1_b1_unboxedMacroRejectsObjectDoubleFloatBoolStringificationAndKeepsStringIntUnboxed() {
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true);

        // OBJECT, DOUBLE, FLOAT, BOOL holes used as ArgKind.STRING / ValueType.STRING MUST fall back to boxed mode!
        for (ValueType storageType : List.of(ValueType.OBJECT, ValueType.DOUBLE, ValueType.FLOAT, ValueType.BOOL)) {
            ResourceId fnId = ResourceId.of("p1b1", "str_" + storageType.name().toLowerCase());
            // Pass MacroArg into OpRegistry.SCORE_RESOLVE_OBJECTIVE (ArgKind.STRING)
            IrOp op = new IrOp.Intrinsic(OpRegistry.SCORE_RESOLVE_OBJECTIVE,
                    List.of(new Expr.MacroArg("__hole_0", ValueType.STRING)), 0, 1);
            IrFunction fn = new IrFunction(fnId, FunctionKind.STRUCTURED_MACRO,
                    List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                    Region.of(op), ConstPool.EMPTY, "p1b1/str", List.of());
            IrPack pack = IrPassPipeline.structuralOnly().run(IrPack.builder().addFunction(fn).build());
            EffectAnalyzer ea = new EffectAnalyzer(pack);
            ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);

            McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                    pack.function(fnId), pack, lowerer, ea, cla, NOOP_RESOLVER, makePrologue(storageType));
            assertFalse(art.unboxedHoles(),
                    "Storage type " + storageType + " used as STRING MUST reject unboxed mode to preserve Vanilla stringify!");
            HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());
        }

        // STRING and INT holes used as STRING remain unboxed!
        for (ValueType storageType : List.of(ValueType.STRING, ValueType.INT)) {
            ResourceId fnId = ResourceId.of("p1b1", "ok_" + storageType.name().toLowerCase());
            IrOp op = new IrOp.Intrinsic(OpRegistry.SCORE_RESOLVE_OBJECTIVE,
                    List.of(new Expr.MacroArg("__hole_0", ValueType.STRING)), 0, 1);
            IrFunction fn = new IrFunction(fnId, FunctionKind.STRUCTURED_MACRO,
                    List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                    Region.of(op), ConstPool.EMPTY, "p1b1/ok", List.of());
            IrPack pack = IrPassPipeline.structuralOnly().run(IrPack.builder().addFunction(fn).build());
            EffectAnalyzer ea = new EffectAnalyzer(pack);
            ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);

            McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                    pack.function(fnId), pack, lowerer, ea, cla, NOOP_RESOLVER, makePrologue(storageType));
            assertTrue(art.unboxedHoles(),
                    "Storage type " + storageType + " used as STRING should remain in fast unboxed mode!");
            HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());
        }

        // Incompatible MacroArg nested inside Expr.Const(Expr) and NbtValueExpr.StringSlice MUST also reject unboxed!
        ResourceId nestedId = ResourceId.of("p1b1", "nested_slice");
        NbtValueExpr slice = new NbtValueExpr.StringSlice(
                new NbtValueExpr.Literal(new NbtValue.NbtString("abcdef")),
                new Expr.MacroArg("__hole_0", ValueType.INT),
                Expr.Const.ofInt(3));
        IrOp nestedOp = new IrOp.WriteState(
                new StateLoc.Storage(ResourceId.of("p1b1", "st"), CompiledPath.parse("sub")),
                new Expr.NbtTemplate(slice), true, 1);
        IrFunction nestedFn = new IrFunction(nestedId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                Region.of(nestedOp), ConstPool.EMPTY, "p1b1/nested_slice", List.of());
        IrPack nestedPack = IrPassPipeline.structuralOnly().run(IrPack.builder().addFunction(nestedFn).build());
        EffectAnalyzer nestedEa = new EffectAnalyzer(nestedPack);
        ContextLivenessAnalysis nestedCla = new ContextLivenessAnalysis(nestedPack, nestedEa);
        McfBytecodeCompiler.CompiledFusedArtifact nestedArt = compiler.compileFusedMacro(
                nestedPack.function(nestedId), nestedPack, lowerer, nestedEa, nestedCla, NOOP_RESOLVER,
                makePrologue(ValueType.OBJECT));
        assertFalse(nestedArt.unboxedHoles(),
                "Incompatible INT MacroArg nested inside NbtValueExpr.StringSlice MUST reject unboxed mode!");

        // Incompatible STRING MacroArg wrapped inside Expr.Const(Expr) (e.g. SCORE_OP_COMPLEX) MUST also reject unboxed!
        ResourceId constExprId = ResourceId.of("p1b1", "const_embedded_expr");
        IrOp constExprOp = new IrOp.Intrinsic(OpRegistry.SCORE_OP_COMPLEX,
                List.of(Expr.Const.ofObj(ScoreSlot.dummyNamed("#x", "pts")),
                        Expr.Const.ofInt(ScoreArithKind.SET.ordinal()),
                        Expr.Const.ofObj(new Expr.MacroArg("__hole_0", ValueType.STRING))),
                -1, 1);
        IrFunction constExprFn = new IrFunction(constExprId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.STRING)),
                Region.of(constExprOp), ConstPool.EMPTY, "p1b1/const_embedded_expr", List.of());
        IrPack constExprPack = IrPassPipeline.structuralOnly().run(IrPack.builder().dummyObjective("pts").addFunction(constExprFn).build());
        EffectAnalyzer constExprEa = new EffectAnalyzer(constExprPack);
        ContextLivenessAnalysis constExprCla = new ContextLivenessAnalysis(constExprPack, constExprEa);
        McfBytecodeCompiler.CompiledFusedArtifact constExprArt = compiler.compileFusedMacro(
                constExprPack.function(constExprId), constExprPack, lowerer, constExprEa, constExprCla, NOOP_RESOLVER,
                makePrologue(ValueType.DOUBLE));
        assertFalse(constExprArt.unboxedHoles(),
                "Incompatible DOUBLE->STRING MacroArg nested inside Expr.Const(Expr) MUST reject unboxed mode!");
    }

    @Test
    void p1_b1_emitExprAsStringDefenseInDepthRoutesNonStringIntThroughMacroArgAsString() {
        for (ValueType unboxedType : List.of(ValueType.OBJECT, ValueType.DOUBLE, ValueType.FLOAT, ValueType.BOOL)) {
            ClassWriter cw = new SafeClassWriter();
            String clsName = HiddenClassLoader.GENERATED_PACKAGE_PREFIX + "StrDef$" + unboxedType.name();
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, clsName, null, "java/lang/Object", null);
            String desc = switch (unboxedType) {
                case DOUBLE -> "(D)Ljava/lang/String;";
                case FLOAT -> "(F)Ljava/lang/String;";
                case BOOL -> "(Z)Ljava/lang/String;";
                default -> "(Ljava/lang/Object;)Ljava/lang/String;";
            };
            MethodVisitor mv = cw.visitMethod(ACC_PUBLIC | ACC_STATIC, "conv", desc, null, null);
            mv.visitCode();

            ConstPool.Builder pool = ConstPool.builder();
            EmitTargetContext ctx = new EmitTargetContext() {
                @Override public MethodVisitor mv() { return mv; }
                @Override public RuntimeAbiSpec abi() { return RuntimeAbiSpec.forMock(); }
                @Override public ConstPool.Builder pool() { return pool; }
                @Override public int stateSlot() { return -1; }
                @Override public int levelSlot() { return -1; }
                @Override public int executorSlot() { return -1; }
                @Override public int xSlot() { return -1; }
                @Override public int ySlot() { return -1; }
                @Override public int zSlot() { return -1; }
                @Override public int yawSlot() { return -1; }
                @Override public int pitchSlot() { return -1; }
                @Override public int flagsSlot() { return -1; }
                @Override public int macroArgsSlot() { return -1; }
                @Override public int scratchIntSlot() { return -1; }
                @Override public int paramNamesConstId() { return -1; }
                @Override public int paramIndex(String paramName) { return "p".equals(paramName) ? 0 : -1; }
                @Override public LocalSlot unboxedMacroArg(int paramIndex) { return new LocalSlot(0, unboxedType); }
                @Override public int promotedIndexOf(ScoreSlot slot) { return -1; }
                @Override public int promotedLocalSlot(int promotedIdx) { return -1; }
                @Override public int presentMaskSlot() { return -1; }
                @Override public LocalSlot irLocal(int irLocalId) { return null; }
            };

            ExprBytecodeEmitter.emitExprAsString(ctx, new Expr.MacroArg("p", ValueType.STRING));
            mv.visitInsn(ARETURN);
            mv.visitMaxs(0, 0);
            mv.visitEnd();
            cw.visitEnd();

            byte[] bytes = cw.toByteArray();
            HiddenClassLoader.verifyBytecode(bytes);

            AtomicInteger macroArgAsStringCalls = new AtomicInteger();
            AtomicInteger rawJavaStringifyCalls = new AtomicInteger();
            new ClassReader(bytes).accept(new ClassVisitor(Opcodes.ASM9) {
                @Override
                public MethodVisitor visitMethod(int access, String name, String d, String sig, String[] ex) {
                    return new MethodVisitor(Opcodes.ASM9) {
                        @Override
                        public void visitMethodInsn(int op, String owner, String mName, String mDesc, boolean itf) {
                            if ("macroArgAsString".equals(mName)) {
                                macroArgAsStringCalls.incrementAndGet();
                            }
                            if (("java/lang/Double".equals(owner) || "java/lang/Float".equals(owner)
                                    || "java/lang/Boolean".equals(owner)) && "toString".equals(mName)) {
                                rawJavaStringifyCalls.incrementAndGet();
                            }
                            if ("java/lang/String".equals(owner) && "valueOf".equals(mName)) {
                                rawJavaStringifyCalls.incrementAndGet();
                            }
                        }
                    };
                }
            }, 0);

            assertEquals(1, macroArgAsStringCalls.get(),
                    "emitExprAsString for unboxed " + unboxedType + " MUST route through macroArgAsString!");
            assertEquals(0, rawJavaStringifyCalls.get(),
                    "emitExprAsString for unboxed " + unboxedType + " MUST NOT emit raw Java toString/valueOf!");
        }
    }

    // ---- P1-B6: CfgMethodOutliner & McfBytecodeCompiler traverse Expr.Const(Expr|NbtValueExpr) & StringSlice ----

    @Test
    void p1_b6_outlinerAndCompilerSpillLocalsInsideConstExprAndStringSlice() {
        ResourceId fnId = ResourceId.of("p1b6", "outlined_nested_locals");
        StateLoc.Local startLocal = new StateLoc.Local(0, ValueType.INT);
        StateLoc.Local endLocal = new StateLoc.Local(1, ValueType.INT);
        StateLoc.Local valLocal = new StateLoc.Local(2, ValueType.INT);

        List<IrOp> ops = new ArrayList<>();
        // Region 0: define locals 0, 1, 2
        ops.add(new IrOp.WriteState(startLocal, Expr.Const.ofInt(1), false, 1));
        ops.add(new IrOp.WriteState(endLocal, Expr.Const.ofInt(4), false, 2));
        ops.add(new IrOp.WriteState(valLocal, Expr.Const.ofInt(55), false, 3));

        // Add a non-trivial CFG branch so McfBytecodeCompiler routes through CfgMethodOutliner (region$*)
        // instead of straight-line chunk splitting (chunk$*), pushing reads into a separate outlined region!
        ScoreSlot branchSlot = ScoreSlot.dummyNamed("#flag", "pts");
        Expr branchCond = new Expr.Binary(Expr.BinaryOp.GT,
                new Expr.Load(new StateLoc.Score(branchSlot), ValueType.INT),
                Expr.Const.ofInt(0),
                ValueType.BOOL);
        for (int i = 0; i < 15; i++) {
            ScoreSlot s = ScoreSlot.dummyNamed("#pad" + i, "pts");
            IrOp inc = new IrOp.WriteState(new StateLoc.Score(s),
                    Expr.add(new Expr.Load(new StateLoc.Score(s), ValueType.INT), Expr.Const.ofInt(1), ValueType.INT),
                    false, 4 + i);
            ops.add(new IrOp.If(branchCond, Region.of(inc), Region.EMPTY, false, 4 + i));
        }

        // Later region: read startLocal & endLocal ONLY via Expr.Const(NbtValueExpr.StringSlice) inside STORAGE_ACCESS,
        // and read valLocal ONLY via Expr.Const(Expr.Load(valLocal)) inside SCORE_OP_COMPLEX!
        NbtValueExpr sliceExpr = new NbtValueExpr.StringSlice(
                new NbtValueExpr.Literal(new NbtValue.NbtString("abcdef")),
                new Expr.Load(startLocal, ValueType.INT),
                new Expr.Load(endLocal, ValueType.INT));
        ops.add(new IrOp.Intrinsic(OpRegistry.STORAGE_ACCESS,
                List.of(Expr.Const.ofObj(ResourceId.of("p1b6", "st")),
                        Expr.Const.ofObj(CompiledPath.parse("out")),
                        Expr.Const.ofInt(StorageOpKind.SET.ordinal()),
                        Expr.Const.ofObj(sliceExpr),
                        Expr.Const.ofDouble(1.0)),
                -1, 40));

        ops.add(new IrOp.Intrinsic(OpRegistry.SCORE_OP_COMPLEX,
                List.of(Expr.Const.ofObj(ScoreSlot.dummyNamed("#res", "pts")),
                        Expr.Const.ofInt(ScoreArithKind.SET.ordinal()),
                        Expr.Const.ofObj(new Expr.Load(valLocal, ValueType.INT))),
                -1, 41));

        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(), new Region(ops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("pts").addFunction(fn).build();
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(false, false, false);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock(), 350);
        // 1. Verify chunk-splitting path (McfBytecodeCompiler.collectExprLocals) compiles cleanly & passes JVM verifier
        McfBytecodeCompiler.CompiledArtifact chunked = compiler.compileFunction(
                fn, pack, lowerer, ea, cla, NOOP_RESOLVER);
        HiddenClassLoader.verifyBytecode(chunked.bytecode());

        // 2. Verify CfgMethodOutliner path (CfgMethodOutliner.collectExprReads) spills cross-region int locals into [J
        var lowered = lowerer.lower(fn, pack);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileOutlined(lowered, NOOP_RESOLVER);

        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("region$")),
                "Test requires CfgMethodOutliner outlining, got methods: " + art.methodBytecodeSizes().keySet());
        HiddenClassLoader.verifyBytecode(art.bytecode());

        // Verify cross-region primSpill ([J) was emitted for the 3 int locals read ONLY inside
        // Expr.Const(NbtValueExpr.StringSlice) and Expr.Const(Expr.Load)!
        String[] region0Desc = new String[1];
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ("region$0".equals(name)) {
                    region0Desc[0] = desc;
                }
                return null;
            }
        }, 0);
        assertNotNull(region0Desc[0], "Expected region$0 method");
        assertTrue(region0Desc[0].contains("[J"),
                "CfgMethodOutliner MUST spill cross-region int locals read inside Expr.Const(Expr|StringSlice) into primSpill [J]: "
                        + region0Desc[0]);
    }

    // ---- P2-3: MockRuntimeOps.drainStateFrames savedDepth == 1 fast path & clean multi-frame drain ----

    @Test
    void p2_3_mockRuntimeOpsDrainStateFramesSingleAndMultiFrameSemantics() {
        PromotedSlot ps0 = new PromotedSlot(0, ScoreSlot.dummyNamed("#a", "obj"), "#a", "obj");
        PromotedSlot ps1 = new PromotedSlot(1, ScoreSlot.dummyNamed("#b", "obj"), "#b", "obj");
        ShadowSpillMeta meta0 = ShadowSpillMeta.create(List.of(ps0, ps1), 0b01L, 0b01L);
        ShadowSpillMeta meta1 = ShadowSpillMeta.create(List.of(ps0, ps1), 0b11L, 0b11L);

        // 1. savedDepth == 1, dirty == 0L (reload-only frame)
        MockWorld w1 = new MockWorld();
        w1.setScore("#a", "obj", 10);
        JitExecState st1 = new JitExecState();
        int base1 = MockRuntimeOps.beginShadowSpill(st1, w1, meta0, 0L, 0b01L);
        assertEquals(-1, base1);
        assertEquals(1, st1.spillDepth);
        MockRuntimeOps.drainPendingSpills(w1);
        assertEquals(0, st1.spillDepth);
        assertNull(w1.getActiveSpillState());
        assertEquals(10, w1.getScore("#a", "obj"));

        // 2. savedDepth == 1, dirty != 0L, present == 0L (reset-only frame)
        MockWorld w2 = new MockWorld();
        w2.setScore("#a", "obj", 99);
        JitExecState st2 = new JitExecState();
        int base2 = MockRuntimeOps.beginShadowSpill(st2, w2, meta0, 0b01L, 0L);
        assertEquals(0, base2);
        MockRuntimeOps.drainPendingSpills(w2);
        assertEquals(0, st2.spillDepth);
        assertFalse(w2.hasScore("#a", "obj"), "Reset-only single-frame drain MUST reset score");

        // 3. savedDepth == 1, dirty != 0L, present != 0L (flushes exact value)
        MockWorld w3 = new MockWorld();
        JitExecState st3 = new JitExecState();
        int base3 = MockRuntimeOps.beginShadowSpill(st3, w3, meta0, 0b01L, 0b01L);
        assertEquals(0, base3);
        st3.spillVals[0] = 1234;
        MockRuntimeOps.drainPendingSpills(w3);
        assertEquals(0, st3.spillDepth);
        assertEquals(1234, w3.getScore("#a", "obj"));

        // 4. savedDepth == 2, all clean frames (dirty == 0L on both -> zero-alloc skip)
        MockWorld w4 = new MockWorld();
        w4.setScore("#a", "obj", 5);
        JitExecState st4 = new JitExecState();
        assertEquals(-1, MockRuntimeOps.beginShadowSpill(st4, w4, meta0, 0L, 0b01L));
        assertEquals(-1, MockRuntimeOps.beginShadowSpill(st4, w4, meta1, 0L, 0b11L));
        assertEquals(2, st4.spillDepth);
        MockRuntimeOps.drainPendingSpills(w4);
        assertEquals(0, st4.spillDepth);
        assertNull(st4.spillSlotsMeta[0]);
        assertNull(st4.spillSlotsMeta[1]);
        assertEquals(5, w4.getScore("#a", "obj"));

        // 5. savedDepth == 2, outer-to-inner WAW flush ordering (inner frame overwrites outer!)
        MockWorld w5 = new MockWorld();
        JitExecState st5 = new JitExecState();
        int bOuter = MockRuntimeOps.beginShadowSpill(st5, w5, meta0, 0b01L, 0b01L);
        st5.spillVals[bOuter] = 100;
        int bInner = MockRuntimeOps.beginShadowSpill(st5, w5, meta1, 0b11L, 0b11L);
        st5.spillVals[bInner] = 200;
        st5.spillVals[bInner + 1] = 300;
        assertEquals(2, st5.spillDepth);
        MockRuntimeOps.drainPendingSpills(w5);
        assertEquals(0, st5.spillDepth);
        assertEquals(200, w5.getScore("#a", "obj"), "Outer-to-inner WAW order must leave inner value 200");
        assertEquals(300, w5.getScore("#b", "obj"));
    }

    // ---- Stage 3 P2-2: JitExecState flat block cache fields ----

    @Test
    void stage3_p2_2_jitExecStateFlatBlockCacheFieldsLifecycle() {
        JitExecState st = new JitExecState();
        Object fakeChunk = new Object();
        Object fakeSection = new Object();

        st.cachedBlockChunk = fakeChunk;
        st.cachedBlockChunkSection = fakeSection;
        st.cachedBlockUnloadEpoch = 42L;

        // scrubPredicateKeepingBlockCache MUST preserve flat block cache fields across entities in same tick
        st.scrubPredicateKeepingBlockCache();
        assertSame(fakeChunk, st.cachedBlockChunk);
        assertSame(fakeSection, st.cachedBlockChunkSection);
        assertEquals(42L, st.cachedBlockUnloadEpoch);

        // invalidateBlockCache MUST clear all 3 flat fields
        st.invalidateBlockCache();
        assertNull(st.cachedBlockChunk);
        assertNull(st.cachedBlockChunkSection);
        assertEquals(0L, st.cachedBlockUnloadEpoch);

        // scrub() MUST clear all 3 flat fields
        st.cachedBlockChunk = fakeChunk;
        st.cachedBlockChunkSection = fakeSection;
        st.cachedBlockUnloadEpoch = 99L;
        st.scrub();
        assertNull(st.cachedBlockChunk);
        assertNull(st.cachedBlockChunkSection);
        assertEquals(0L, st.cachedBlockUnloadEpoch);

        // reset() MUST clear all 3 flat fields
        st.cachedBlockChunk = fakeChunk;
        st.cachedBlockChunkSection = fakeSection;
        st.cachedBlockUnloadEpoch = 7L;
        st.reset(65536, 65536, false);
        assertNull(st.cachedBlockChunk);
        assertNull(st.cachedBlockChunkSection);
        assertEquals(0L, st.cachedBlockUnloadEpoch);
    }

    // ---- P3: Outlined fused macro emits runMacro as ACC_PRIVATE | ACC_STATIC ----

    @Test
    void p3_outlinedFusedMacroEmitsRunMacroAsPrivateStatic() {
        ResourceId fnId = ResourceId.of("p3", "outlined_private_runmacro");
        List<IrOp> ops = new ArrayList<>();
        for (int i = 0; i < 40; i++) {
            ScoreSlot s = ScoreSlot.dummyNamed("#c" + i, "pts");
            ops.add(new IrOp.WriteState(
                    new StateLoc.Score(s),
                    Expr.add(new Expr.Load(new StateLoc.Score(s), ValueType.INT),
                            new Expr.MacroArg("__hole_0", ValueType.INT), ValueType.INT),
                    false, i + 1));
        }
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("__hole_0", MacroParamSchema.MacroParamType.INT)),
                new Region(ops), ConstPool.EMPTY, "p3/outlined_private_runmacro", List.of());
        IrPack pack = IrPassPipeline.structuralOnly().run(
                IrPack.builder().dummyObjective("pts").addFunction(fn).build());
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true);

        // Tight budget=400 forces CfgMethodOutliner with prologueSpec != null!
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock(), 400);
        McfBytecodeCompiler.CompiledFusedArtifact art = compiler.compileFusedMacro(
                pack.function(fnId), pack, lowerer, ea, cla, NOOP_RESOLVER,
                makePrologue(ValueType.OBJECT)); // OBJECT hole forces boxed -> outlined path

        assertTrue(art.methodBytecodeSizes().keySet().stream().anyMatch(m -> m.startsWith("region$")),
                "Expected CfgMethodOutliner regions");
        HiddenClassLoader.verifyBytecode(art.bytecode(), TestInvoker.class.getClassLoader());

        AtomicInteger runMacroAccess = new AtomicInteger(-1);
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if ("runMacro".equals(name)) {
                    runMacroAccess.set(access);
                }
                return null;
            }
        }, 0);

        int acc = runMacroAccess.get();
        assertTrue(acc >= 0, "Expected runMacro method in outlined fused HiddenClass");
        assertEquals(ACC_PRIVATE | ACC_STATIC, acc & (ACC_PUBLIC | ACC_PROTECTED | ACC_PRIVATE | ACC_STATIC),
                "Outlined fused runMacro MUST be ACC_PRIVATE | ACC_STATIC when prologueSpec != null!");
    }
}
