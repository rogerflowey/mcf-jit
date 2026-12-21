package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Codegen &amp; ABI tests for Layer-2 {@link Callee.DynamicTarget} and Cleanup #2
 * (unconditional pre-split {@code Mem2RegAndDsePass} in {@code compileSplitFunction}).
 */
class ParametricMacroCodegenTest {

    @Test
    void dynamicTargetCompilesAndDispatches150UniqueTargetsWithInjectionGuard() throws Throwable {
        RuntimeAbiSpec abi = RuntimeAbiSpec.forMock();
        assertDoesNotThrow(() -> abi.verifyImplementation(MockRuntimeOps.class));

        Map<ResourceId, IrFunction> fns = new LinkedHashMap<>();
        ScoreSlot outSlot = new ScoreSlot(new ScoreHolder.Named("#out"), "res", true);

        // Register 150 distinct target functions (far exceeding the old 32-entry cache!)
        for (int i = 0; i < 150; i++) {
            ResourceId tid = ResourceId.parse("mypack:frames/frame_" + i);
            int expected = i * 7 + 3;
            IrFunction targetFn = new IrFunction(
                    tid,
                    FunctionKind.PLAIN,
                    List.of(),
                    new Region(List.of(
                            new IrOp.WriteState(new StateLoc.Score(outSlot), new Expr.Const(expected, ValueType.INT), true, 1),
                            new IrOp.Return(new Expr.Const(expected, ValueType.INT), false, false, 2)
                    )),
                    null
            );
            fns.put(tid, targetFn);
        }

        ResourceIdTemplate tpl = ResourceIdTemplate.tryParse("mypack:frames/$(frame)");
        assertNotNull(tpl);
        Callee.DynamicTarget callee = new Callee.DynamicTarget(
                tpl, List.of(), null, null, null, null, null, null, "function mypack:frames/$(frame)");

        ResourceId callerId = ResourceId.parse("mypack:dispatch");
        IrFunction caller = new IrFunction(
                callerId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("frame", MacroParamSchema.MacroParamType.STRING)),
                new Region(List.of(
                        new IrOp.CaptureResult(
                                StoreMode.RESULT,
                                new StateLoc.Score(new ScoreSlot(new ScoreHolder.Named("#ret"), "res", true)),
                                NumericType.INT, 1.0,
                                new Region(List.of(new IrOp.Call(callee, List.of(), 0, 1))),
                                1)
                )),
                null
        );
        fns.put(callerId, caller);

        IrPack pack = new IrPack(fns, Map.of(), Map.of(), Map.of("res", ObjectiveKind.DUMMY));

        try (TieredJitEngine engine = new TieredJitEngine(
                pack, abi, IrPassPipeline.allEnabled(), true,
                McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(callerId);
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(callerId).bytecode());

            MockWorld world = new MockWorld();
            for (int i = 0; i < 150; i++) {
                JitExecState state = new JitExecState();
                state.reset(1000, 1000, false);
                state.runtimeHost = engine;
                engine.executeMacro(callerId, state, world, null, 0, 64, 0, 0f, 0f, new Object[]{"frame_" + i});
                int expected = i * 7 + 3;
                assertEquals(expected, world.getScore("#out", "res"), "Target frame_" + i + " must execute");
                assertEquals(expected, world.getScore("#ret", "res"), "Captured return for frame_" + i);
            }

            // Strict injection guard: verify resolveStrictTarget fails closed for spaces/newlines/extra args
            // and runtime execution does NOT invoke frame_0 on malformed/newline payloads!
            for (String injected : List.of("frame_0 with storage demo:s x", "frame_0\nsay pwn", "frame_0 extra")) {
                assertNull(tpl.resolveStrictTarget(new Object[]{injected}, new int[]{0}, List.of("frame"), String::valueOf),
                        "Strict target resolver must fail closed on: " + injected);
            }
            world.setScore("#out", "res", -999);
            for (String badCmd : List.of("frame_0\nsay pwn", "frame_0 extra")) {
                JitExecState state = new JitExecState();
                state.reset(1000, 1000, false);
                state.runtimeHost = engine;
                engine.executeMacro(callerId, state, world, null, 0, 64, 0, 0f, 0f, new Object[]{badCmd});
                assertEquals(-999, world.getScore("#out", "res"),
                        "Injected target must NOT execute frame_0: " + badCmd);
            }
        }
    }

    @Test
    void cleanup2_compileSplitFunctionRunsPreSplitMem2RegAndDseEvenUnder64Ops() throws Throwable {
        RuntimeAbiSpec abi = RuntimeAbiSpec.forMock();

        ScoreSlot a = new ScoreSlot(new ScoreHolder.Named("#a"), "obj", true);
        ScoreSlot b = new ScoreSlot(new ScoreHolder.Named("#b"), "obj", true);
        List<IrOp> ops = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            ops.add(new IrOp.WriteState(new StateLoc.Score(a), new Expr.Const(i, ValueType.INT), true, i + 1));
            ops.add(new IrOp.WriteState(new StateLoc.Score(b), new Expr.Load(new StateLoc.Score(a), ValueType.INT), true, i + 11));
        }
        ops.add(new IrOp.WriteState(
                new StateLoc.Score(b),
                new Expr.Binary(Expr.BinaryOp.ADD, new Expr.Load(new StateLoc.Score(b), ValueType.INT),
                        new Expr.Const(100, ValueType.INT), ValueType.INT),
                true, 21));
        ops.add(new IrOp.Return(new Expr.Load(new StateLoc.Score(b), ValueType.INT), false, false, 22));
        assertTrue(ops.size() <= 64);

        IrFunction fn = new IrFunction(
                ResourceId.parse("test:small_split"),
                FunctionKind.PLAIN,
                List.of(),
                new Region(ops),
                null
        );
        IrPack pack = new IrPack(Map.of(fn.id(), fn), Map.of(), Map.of(), Map.of("obj", ObjectiveKind.DUMMY));

        // Tiny split budget forces compileSplitFunction to execute on this <= 64 op function!
        McfBytecodeCompiler splitCompiler = new McfBytecodeCompiler(abi, 64);
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        McfBytecodeCompiler.CompiledArtifact art = splitCompiler.compileFunction(
                fn, pack, new SemanticToCfgLowerer(), effects, liveness,
                SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects), null);

        HiddenClassLoader.verifyBytecode(art.bytecode());
        MethodHandle mh = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();

        MockWorld world = new MockWorld();
        JitExecState state = new JitExecState();
        state.reset(1000, 1000, false);
        mh.invoke(state, world, null, 0.0, 64.0, 0.0, 0f, 0f, 0);

        assertTrue(state.hasReturned);
        assertEquals(109, state.returnValue);
        assertEquals(9, world.getScore("#a", "obj"));
        assertEquals(109, world.getScore("#b", "obj"));
    }
}
