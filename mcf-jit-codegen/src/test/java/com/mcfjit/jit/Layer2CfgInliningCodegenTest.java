package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end bytecode generation, ASM verification, {@code CfgMethodOutliner}, and Vanilla parity
 * tests for Layer-2 lowering-time CFG inlining, {@code ReadLastResult}/{@code WriteLastResult},
 * explicit {@code BranchIfCalleeReturned}, multi-target {@code #tag}, {@code execute if function},
 * and pure {@code STRUCTURED_MACRO} inlining.
 */
class Layer2CfgInliningCodegenTest {

    private static final CallSiteResolver FAIL_IF_CALLED_RESOLVER = new CallSiteResolver() {
        @Override
        public MutableCallSite resolveDirectCallSite(ResourceId target) {
            throw new AssertionError("Unexpected non-inlined CallSite lookup for " + target);
        }

        @Override
        public MutableCallSite resolveTagCallSite(ResourceId tagId) {
            throw new AssertionError("Unexpected non-inlined Tag CallSite lookup for #" + tagId);
        }

        @Override
        public MutableCallSite resolveMacroCallSite(ResourceId target) {
            throw new AssertionError("Unexpected non-inlined Macro CallSite lookup for " + target);
        }
    };

    private static McfBytecodeCompiler.CompiledArtifact compileWithCfgInlining(
            IrPack pack, ResourceId fnId, int splitBudgetBytes, CallSiteResolver resolver
    ) {
        IrPack opt = IrPassPipeline.structuralOnly().run(pack);
        IrFunction fn = opt.function(fnId);
        assertNotNull(fn);
        EffectAnalyzer ea = new EffectAnalyzer(opt);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(opt, ea);
        SelectorAliasAnalysis.SnapshotAnalysis snaps = SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        LoweredFunction lf = lowerer.lower(fn, opt, ea, cla, snaps);
        IrVerifier.assertValid(lf);

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec(), splitBudgetBytes);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                fn, opt, lowerer, ea, cla, snaps, resolver);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        return art;
    }

    private static void invokePlain(
            McfBytecodeCompiler.CompiledArtifact art,
            JitExecState state,
            MockWorld world,
            MockEntity exec,
            double x, double y, double z
    ) throws Throwable {
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), MockRuntimeOps.abiSpec().plainMethodType());
        MethodHandle mh = loaded.entryHandle();
        mh.invokeExact(state, world, exec, x, y, z, 0f, 0f, 0);
    }

    @Test
    void inlinedCaptureResultReturnRunForkFallthroughAndDirtyCtxMatchVanilla() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2c:ret_or_fall", """
                        execute positioned ~10 ~0 ~0 as @e[tag=hit] run return 42
                        execute store result score #inner_tmp s run scoreboard players set #inner_flag s 99
                        """)
                .function("l2c:ret_fail", """
                        scoreboard players add #fail_calls s 1
                        return fail
                        """)
                .function("l2c:ret_val", """
                        scoreboard players add #val_calls s 1
                        return 17
                        """)
                .function("l2c:driver", """
                        scoreboard players set #out_ret s 555
                        scoreboard players set #out_succ s 555
                        scoreboard players set #out_fall s 555
                        scoreboard players set #out_fail s 555
                        scoreboard players set #out_fail_succ s 555

                        # 1. Callee returns 42 inside ForEachEntity + dirty positioned Ctx; caller must stay at x=0
                        execute store result score #out_ret s store success score #out_succ s run function l2c:ret_or_fall
                        execute store result score #caller_x s run data get entity @s Pos[0]

                        # 2. Callee returns fail -> commits (0, 0)
                        execute store result score #out_fail s store success score #out_fail_succ s run function l2c:ret_fail

                        # 3. Callee inside return run across 2 entities: entity 1 returns 17, entity 2 falls through -> must preserve (true, 17)!
                        return run execute as @e[tag=iter] run function l2c:per_entity
                        """)
                .function("l2c:per_entity", """
                        execute if entity @s[tag=do_ret] run return 17
                        execute store result score #noise s run scoreboard players set #noise_src s 888
                        """)
                .build();

        ResourceId driverId = ResourceId.parse("l2c:driver");

        // Test both regular compilation AND forced CfgMethodOutliner (splitBudgetBytes = 250)!
        for (int budget : new int[]{McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 250}) {
            McfBytecodeCompiler.CompiledArtifact art =
                    compileWithCfgInlining(pack, driverId, budget, FAIL_IF_CALLED_RESOLVER);

            MockWorld interpWorld = new MockWorld();
            MockEntity p = interpWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
            MockEntity hitEnt = interpWorld.spawnEntity("minecraft:armor_stand", "H", 5, 64, 0);
            interpWorld.addEntityTag(hitEnt, "hit");
            MockEntity e1 = interpWorld.spawnEntity("minecraft:armor_stand", "E1", 1, 64, 0);
            interpWorld.addEntityTag(e1, "iter");
            interpWorld.addEntityTag(e1, "do_ret");
            MockEntity e2 = interpWorld.spawnEntity("minecraft:armor_stand", "E2", 2, 64, 0);
            interpWorld.addEntityTag(e2, "iter");

            MockWorld jitWorld = interpWorld.deepCopy();

            VanillaReferenceInterpreter.ExecResult refRes = new VanillaReferenceInterpreter(pack).execute(
                    driverId, interpWorld, interpWorld.allEntities().get(0), 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            JitExecState st = new JitExecState();
            st.remainingQuota = 65536;
            invokePlain(art, st, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0);

            interpWorld.assertEquivalentTo(jitWorld);
            assertEquals(refRes.hasReturned(), st.hasReturned, "budget=" + budget);
            assertEquals(refRes.returnSuccess(), st.returnSuccess, "budget=" + budget);
            assertEquals(refRes.returnValue(), st.returnValue, "budget=" + budget);
            assertEquals(42, jitWorld.getScore("#out_ret", "s"));
            assertEquals(1, jitWorld.getScore("#out_succ", "s"));
            assertEquals(0, jitWorld.getScore("#out_fail", "s"));
            assertEquals(0, jitWorld.getScore("#out_fail_succ", "s"));
            assertTrue(st.hasReturned && st.returnSuccess && st.returnValue == 17,
                    "Fallthrough on entity 2 must preserve entity 1's return value (17) under return run!");
        }
    }

    @Test
    void multiTargetTagNormalAggregationReturnRunShortCircuitAndFunctionPredMatchVanilla() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2t:m1", """
                        scoreboard players add #runs s 1
                        execute if score #m1_ret s matches 1 run return 10
                        execute if score #m1_ret s matches 2 run return 0
                        """)
                .function("l2t:m2", """
                        scoreboard players add #runs s 10
                        """)
                .function("l2t:m3", """
                        scoreboard players add #runs s 100
                        return 25
                        """)
                .functionTag("l2t:grp", "l2t:m1", "l2t:m2", "l2t:m3")
                .function("l2t:driver_normal", """
                        scoreboard players set #runs s 0
                        scoreboard players set #sum s 999
                        scoreboard players set #succ s 999
                        execute store result score #sum s store success score #succ s run function #l2t:grp
                        """)
                .function("l2t:driver_retrun", """
                        scoreboard players set #runs s 0
                        return run function #l2t:grp
                        """)
                .function("l2t:driver_pred", """
                        scoreboard players set #runs s 0
                        scoreboard players set #matched s 0
                        scoreboard players set #not_matched s 0
                        execute if function #l2t:grp run scoreboard players set #matched s 1
                        scoreboard players set #runs2 s 0
                        execute unless function #l2t:grp run scoreboard players set #not_matched s 1
                        """)
                .build();

        for (int budget : new int[]{McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 250}) {
            McfBytecodeCompiler.CompiledArtifact normalArt =
                    compileWithCfgInlining(pack, ResourceId.parse("l2t:driver_normal"), budget, FAIL_IF_CALLED_RESOLVER);
            McfBytecodeCompiler.CompiledArtifact retrunArt =
                    compileWithCfgInlining(pack, ResourceId.parse("l2t:driver_retrun"), budget, FAIL_IF_CALLED_RESOLVER);
            McfBytecodeCompiler.CompiledArtifact predArt =
                    compileWithCfgInlining(pack, ResourceId.parse("l2t:driver_pred"), budget, FAIL_IF_CALLED_RESOLVER);

            for (int mode : new int[]{0, 1, 2}) {
                // 1. Normal mode: all 3 members run, returning members sum (0->25, 1->35, 2->25)
                MockWorld w1 = new MockWorld();
                w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
                w1.setScore("#m1_ret", "s", mode);
                JitExecState st1 = new JitExecState();
                st1.remainingQuota = 65536;
                invokePlain(normalArt, st1, w1, w1.allEntities().get(0), 0, 64, 0);
                assertEquals(111, w1.getScore("#runs", "s"), "All 3 tag members must execute in normal mode");
                assertEquals(mode == 1 ? 35 : 25, w1.getScore("#sum", "s"), "Tag sum must match Vanilla for mode=" + mode);
                assertEquals(1, w1.getScore("#succ", "s"));

                // 2. return run mode: short-circuits on first returning member!
                MockWorld w2 = new MockWorld();
                w2.spawnEntity("minecraft:player", "P", 0, 64, 0);
                w2.setScore("#m1_ret", "s", mode);
                JitExecState st2 = new JitExecState();
                st2.remainingQuota = 65536;
                invokePlain(retrunArt, st2, w2, w2.allEntities().get(0), 0, 64, 0);
                assertTrue(st2.hasReturned && st2.returnSuccess);
                if (mode == 1) {
                    assertEquals(1, w2.getScore("#runs", "s"), "return run must short-circuit after m1 returns 10");
                    assertEquals(10, st2.returnValue);
                } else if (mode == 2) {
                    assertEquals(1, w2.getScore("#runs", "s"), "return run must short-circuit after m1 returns 0");
                    assertEquals(0, st2.returnValue);
                } else {
                    assertEquals(111, w2.getScore("#runs", "s"), "All 3 run when only m3 returns");
                    assertEquals(25, st2.returnValue);
                }

                // 3. execute if/unless function #tag: short-circuits on first returning member, matches iff returnValue != 0!
                MockWorld w3 = new MockWorld();
                w3.spawnEntity("minecraft:player", "P", 0, 64, 0);
                w3.setScore("#m1_ret", "s", mode);
                JitExecState st3 = new JitExecState();
                st3.remainingQuota = 65536;
                invokePlain(predArt, st3, w3, w3.allEntities().get(0), 0, 64, 0);
                boolean expectMatch = (mode != 2); // mode=2: m1 returns 0 -> short-circuits as FALSE!
                assertEquals(expectMatch ? 1 : 0, w3.getScore("#matched", "s"), "budget=" + budget + ", mode=" + mode);
                assertEquals(expectMatch ? 0 : 1, w3.getScore("#not_matched", "s"), "budget=" + budget + ", mode=" + mode);
                assertEquals(mode == 0 ? 222 : 2, w3.getScore("#runs", "s"),
                        "execute if/unless function #tag must short-circuit on m1 when m1 returns (even 0)!");
            }
        }
    }

    @Test
    void pureStructuredMacroInlinesWithConstantAndDynamicArgs() throws Throwable {
        ResourceId macroId = ResourceId.parse("l2m:scale_add");
        ResourceId callerId = ResourceId.parse("l2m:caller");

        IrFunction macroFn = new IrFunction(
                macroId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("a", MacroParamSchema.MacroParamType.INT),
                        new MacroParamSchema("b", MacroParamSchema.MacroParamType.INT)
                ),
                Region.of(
                        new IrOp.WriteState(
                                new StateLoc.Score(ScoreSlot.dummyNamed("#acc", "s")),
                                new Expr.Binary(
                                        Expr.BinaryOp.ADD,
                                        new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#acc", "s")), ValueType.INT),
                                        new Expr.Binary(
                                                Expr.BinaryOp.MUL,
                                                new Expr.MacroArg("a", ValueType.INT),
                                                new Expr.MacroArg("b", ValueType.INT),
                                                ValueType.INT),
                                        ValueType.INT),
                                true, 1),
                        new IrOp.Return(new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#acc", "s")), ValueType.INT),
                                false, false, Region.EMPTY, 2)
                ),
                ConstPool.EMPTY
        );

        IrFunction callerFn = new IrFunction(
                callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#acc", "s")), Expr.Const.ofInt(1), true, 1),
                        new IrOp.CaptureResult(
                                StoreMode.RESULT,
                                new StateLoc.Score(ScoreSlot.dummyNamed("#r1", "s")),
                                NumericType.INT, 1.0,
                                Region.of(new IrOp.Call(
                                        new Callee.ParamMacro(macroId, List.of("a", "b"), null, null, null, null),
                                        List.of(Expr.Const.ofInt(3), Expr.Const.ofInt(4)), 0, 2)),
                                2),
                        new IrOp.CaptureResult(
                                StoreMode.RESULT,
                                new StateLoc.Score(ScoreSlot.dummyNamed("#r2", "s")),
                                NumericType.INT, 1.0,
                                Region.of(new IrOp.Call(
                                        new Callee.ParamMacro(macroId, List.of("a", "b"), null, null, null, null),
                                        List.of(
                                                new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#dyn", "s")), ValueType.INT),
                                                Expr.Const.ofInt(10)),
                                        1, 3)),
                                3)
                ),
                ConstPool.EMPTY
        );

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(macroFn)
                .addFunction(callerFn)
                .build();

        McfBytecodeCompiler.CompiledArtifact art =
                compileWithCfgInlining(pack, callerId, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, FAIL_IF_CALLED_RESOLVER);

        MockWorld world = new MockWorld();
        world.spawnEntity("minecraft:player", "P", 0, 64, 0);
        world.setScore("#dyn", "s", 5);
        JitExecState st = new JitExecState();
        st.remainingQuota = 65536;
        invokePlain(art, st, world, world.allEntities().get(0), 0, 64, 0);

        assertEquals(13, world.getScore("#r1", "s"), "1 + 3*4 = 13");
        assertEquals(63, world.getScore("#r2", "s"), "13 + 5*10 = 63");
        assertEquals(63, world.getScore("#acc", "s"));
    }

    @Test
    void explicitReturnCheckIntrinsicAndReadWriteLastResultWorkUnderDirectAndOutlinedCodegen() throws Throwable {
        // Directly test a synthetic LoweredFunction containing IntrinsicInst(VANILLA_ACTION_CMD, explicitReturnCheck=true)
        // followed by BranchIfCalleeReturned -> ReadLastResult -> WriteLastResult -> StoreCommit!
        ResourceId fnId = ResourceId.parse("l2e:explicit_ret");
        ScoreSlot outSlot = ScoreSlot.dummyNamed("#captured", "s");
        ScoreSlot afterSlot = ScoreSlot.dummyNamed("#after", "s");

        java.util.function.BiConsumer<JitExecState, MockWorld> return23Action = (st, w) -> {
            st.hasReturned = true;
            st.returnSuccess = true;
            st.returnValue = 23;
        };

        // Block 0: run VANILLA_ACTION_CMD with explicitReturnCheck=true; BranchIfCalleeReturned(B1, B2)
        // Block 1 (returned): ReadLastResult(L0, L1); WriteLastResult(L0, L1 + 100); StoreCommit(#captured); Jump(B3)
        // Block 2 (noReturn): WriteState(#captured = 0); Jump(B3)
        // Block 3 (merge): WriteState(#after = 1); Jump(B4)
        // Block 4 (exit): ExitInst
        BasicBlock b0 = new BasicBlock(0, List.of(
                new LoweredInst.IntrinsicInst(
                        OpRegistry.VANILLA_ACTION_CMD,
                        List.of(Expr.Const.ofObj(return23Action), Expr.FALSE),
                        -1, false, 1, false, true),
                new LoweredInst.BranchIfCalleeReturned(1, 2, true, true, 1)
        ));
        BasicBlock b1 = new BasicBlock(1, List.of(
                new LoweredInst.ReadLastResult(0, 1, 2),
                new LoweredInst.WriteLastResult(
                        new Expr.Load(new StateLoc.Local(0, ValueType.BOOL), ValueType.BOOL),
                        new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(new StateLoc.Local(1, ValueType.INT), ValueType.INT),
                                Expr.Const.ofInt(100), ValueType.INT),
                        2),
                new LoweredInst.StoreCommit(StoreMode.RESULT, new StateLoc.Score(outSlot), NumericType.INT, 1.0, -1, 2),
                new LoweredInst.Jump(3, 2)
        ));
        BasicBlock b2 = new BasicBlock(2, List.of(
                new LoweredInst.WriteStateInst(new StateLoc.Score(outSlot), Expr.ZERO_INT, -1, false, 3),
                new LoweredInst.Jump(3, 3)
        ));
        BasicBlock b3 = new BasicBlock(3, List.of(
                new LoweredInst.WriteStateInst(new StateLoc.Score(afterSlot), Expr.ONE_INT, -1, false, 4),
                new LoweredInst.Jump(4, 4)
        ));
        BasicBlock b4 = new BasicBlock(4, List.of(new LoweredInst.ExitInst(5)));

        LoweredFunction lf = new LoweredFunction(
                fnId, FunctionKind.PLAIN, List.of(), "explicit_ret.mcfunction",
                List.of(), java.util.Map.of(0, ValueType.BOOL, 1, ValueType.INT),
                0, 0, 0, StateLoc.CTX_ALL_MASK, 4,
                List.of(b0, b1, b2, b3, b4), List.of(), false
        );
        IrVerifier.assertValid(lf);

        for (int budget : new int[]{McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 120}) {
            McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec(), budget);
            McfBytecodeCompiler.CompiledArtifact art = compiler.compileLowered(lf, FAIL_IF_CALLED_RESOLVER);
            HiddenClassLoader.verifyBytecode(art.bytecode());

            MockWorld world = new MockWorld();
            world.spawnEntity("minecraft:player", "P", 0, 64, 0);

            JitExecState st = new JitExecState();
            st.remainingQuota = 1000;
            invokePlain(art, st, world, world.allEntities().get(0), 0, 64, 0);

            assertFalse(st.hasReturned, "BranchIfCalleeReturned must clear state.hasReturned (budget=" + budget + ")");
            assertEquals(123, world.getScore("#captured", "s"), "budget=" + budget);
            assertEquals(1, world.getScore("#after", "s"), "Caller must continue after trapped callee return (budget=" + budget + ")");
        }
    }

    @Test
    void nonReturningPlainCallElidesHasReturnedPutfieldInBytecode() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2e:pure_leaf", "scoreboard players add #c s 1\n")
                .function("l2e:ret_leaf", "scoreboard players add #c s 1\nreturn 7\n")
                .function("l2e:call_pure", "function l2e:pure_leaf\n")
                .function("l2e:call_ret", "function l2e:ret_leaf\n")
                .build();

        CallSiteResolver noopResolver = new CallSiteResolver() {
            final MutableCallSite cs = new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType());
            {
                cs.setTarget(MethodHandles.empty(MockRuntimeOps.abiSpec().plainMethodType()));
            }
            @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return cs; }
            @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return cs; }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return cs; }
        };

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        // Disable CFG inlining so CallInst actually emits INVOKEDYNAMIC
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec());

        McfBytecodeCompiler.CompiledArtifact pureArt = compiler.compileFunction(
                pack.function(ResourceId.parse("l2e:call_pure")), pack, lowerer, ea, cla, noopResolver);
        McfBytecodeCompiler.CompiledArtifact retArt = compiler.compileFunction(
                pack.function(ResourceId.parse("l2e:call_ret")), pack, lowerer, ea, cla, noopResolver);
        HiddenClassLoader.verifyBytecode(pureArt.bytecode());
        HiddenClassLoader.verifyBytecode(retArt.bytecode());

        assertEquals(0, countHasReturnedPutfields(pureArt.bytecode()),
                "Non-returning plain callee must emit ZERO PUTFIELD JitExecState.hasReturned instructions");
        assertTrue(countHasReturnedPutfields(retArt.bytecode()) >= 2,
                "Returning plain callee must keep pre/post PUTFIELD JitExecState.hasReturned clears");
    }

    private static int countHasReturnedPutfields(byte[] bytecode) {
        AtomicInteger count = new AtomicInteger();
        new ClassReader(bytecode).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if (!"run".equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
                        if (opcode == Opcodes.PUTFIELD && "hasReturned".equals(fieldName)) {
                            count.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);
        return count.get();
    }

    @Test
    void hoistedForEachEntityGuardsMatchExactForkAndQuotaExhaustionIncludingOutlinedMode() throws Throwable {
        // > 48 ops so Layer-1 FunctionInlinePass leaves it for Layer-2 CFG inlining
        // (which emits the leading QuotaCheck(1) that ForEachEntity guard hoisting lifts to ForkLoopBegin)!
        StringBuilder stepSrc = new StringBuilder();
        stepSrc.append("scoreboard players add #count s 1\n");
        stepSrc.append("scoreboard players add @s s 10\n");
        for (int i = 0; i < 52; i++) {
            stepSrc.append("scoreboard players set #pad s ").append(i).append('\n');
        }
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2h:step", stepSrc.toString())
                .function("l2h:hoist_k0", """
                        execute as @e[tag=mob] run scoreboard players add #count s 1
                        """)
                .function("l2h:hoist_k1", """
                        execute as @e[tag=mob] at @s run function l2h:step
                        """)
                .build();

        for (int budget : new int[]{McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 220}) {
            McfBytecodeCompiler.CompiledArtifact k0Art =
                    compileWithCfgInlining(pack, ResourceId.parse("l2h:hoist_k0"), budget, FAIL_IF_CALLED_RESOLVER);
            McfBytecodeCompiler.CompiledArtifact k1Art =
                    compileWithCfgInlining(pack, ResourceId.parse("l2h:hoist_k1"), budget, FAIL_IF_CALLED_RESOLVER);

            // Prove k0Art actually hoisted K=0 and k1Art actually hoisted K=1!
            LoweredInst.ForkLoopBegin k0Begin = k0Art.lowered().blocks().stream()
                    .flatMap(b -> b.instructions().stream())
                    .filter(i -> i instanceof LoweredInst.ForkLoopBegin)
                    .map(i -> (LoweredInst.ForkLoopBegin) i).findFirst().orElseThrow();
            LoweredInst.ForkLoopBegin k1Begin = k1Art.lowered().blocks().stream()
                    .flatMap(b -> b.instructions().stream())
                    .filter(i -> i instanceof LoweredInst.ForkLoopBegin)
                    .map(i -> (LoweredInst.ForkLoopBegin) i).findFirst().orElseThrow();
            assertEquals(0, k0Begin.hoistedQuotaPerIter(), "k0Art must hoist K=0");
            assertEquals(1, k1Begin.hoistedQuotaPerIter(), "k1Art must hoist K=1 from Layer-2 inlined call");

            // Cases: (entityCount, initQuota, initForks, expectedK0Runs, expectedK1Runs)
            int[][] cases = {
                    {0, 100, 100, 0, 0},
                    {10, 100, 100, 10, 10},
                    {10, 100, 4, 4, 4},   // Fork-limited
                    {10, 3, 100, 10, 3},  // Quota-limited for K=1, unaffected for K=0 (non-strict)
                    {10, 0, 100, 0, 0},   // Zero quota stops immediately
                    {10, 100, 0, 0, 0},   // Zero forks stops immediately
            };

            for (int[] tc : cases) {
                int ents = tc[0], initQ = tc[1], initF = tc[2], expK0 = tc[3], expK1 = tc[4];

                // K = 0
                MockWorld w0 = new MockWorld();
                MockEntity p0 = w0.spawnEntity("minecraft:player", "P", 0, 64, 0);
                for (int i = 0; i < ents; i++) {
                    MockEntity m = w0.spawnEntity("minecraft:zombie", "M" + i, i, 64, 0);
                    w0.addEntityTag(m, "mob");
                }
                JitExecState st0 = new JitExecState();
                st0.reset(initQ, initF, false);
                invokePlain(k0Art, st0, w0, p0, 0, 64, 0);
                assertEquals(expK0, w0.getScore("#count", "s"),
                        "K=0 count mismatch for ents=" + ents + " q=" + initQ + " f=" + initF + " budget=" + budget);
                assertEquals(initF - expK0, st0.remainingForks, "K=0 remainingForks exact");
                assertEquals(initQ, st0.remainingQuota, "K=0 remainingQuota untouched");

                // K = 1
                MockWorld w1 = new MockWorld();
                MockEntity p1 = w1.spawnEntity("minecraft:player", "P", 0, 64, 0);
                for (int i = 0; i < ents; i++) {
                    MockEntity m = w1.spawnEntity("minecraft:zombie", "M" + i, i, 64, 0);
                    w1.addEntityTag(m, "mob");
                }
                JitExecState st1 = new JitExecState();
                st1.reset(initQ, initF, false);
                invokePlain(k1Art, st1, w1, p1, 0, 64, 0);
                assertEquals(expK1, w1.getScore("#count", "s"),
                        "K=1 count mismatch for ents=" + ents + " q=" + initQ + " f=" + initF + " budget=" + budget);
                assertEquals(initF - expK1, st1.remainingForks, "K=1 remainingForks exact");
                assertEquals(initQ - expK1, st1.remainingQuota, "K=1 remainingQuota exact");
            }
        }
    }

    @Test
    void jitExecStateResetForNextBatchMemberPreservesPooledViewsAndResetsQuotas() {
        JitExecState st = new JitExecState();
        AtomicInteger resets = new AtomicInteger();
        JitExecState.ResettableCallback view = resets::incrementAndGet;
        Object host = new Object();
        st.runtimeHost = host;
        st.mutableCssView = view;
        st.reusableResultCallback = view;
        st.remainingQuota = 12;
        st.remainingForks = 3;
        st.callDepth = 7;
        st.hasReturned = true;
        st.returnSuccess = true;
        st.returnValue = 99;
        st.baseSource = new Object();

        Object nextBase = new Object();
        st.resetForNextBatchMember(65536, 4096, nextBase);

        assertSame(host, st.runtimeHost, "runtimeHost must stay attached across batch members");
        assertSame(view, st.mutableCssView, "Resettable mutableCssView must stay warm across batch members");
        assertSame(nextBase, st.baseSource);
        assertEquals(65536, st.remainingQuota);
        assertEquals(4096, st.remainingForks);
        assertEquals(4096, st.forkLimit);
        assertEquals(0, st.callDepth);
        assertFalse(st.hasReturned);
        assertFalse(st.returnSuccess);
        assertEquals(0, st.returnValue);
        assertEquals(2, resets.get(), "Resettable views/callbacks must be scrubbed in place between batch members");
    }

    @Test
    void tailRecLoopWithInlinedHelperMatchesVanillaOver2000IterationsWithSingleHeaderQuotaCheck() throws Throwable {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("t2loop:helper", """
                        scoreboard players add #a s 1
                        scoreboard players add #b s 2
                        scoreboard players operation #acc s += #a s
                        scoreboard players operation #acc s += #b s
                        scoreboard players add #c s 3
                        scoreboard players operation #acc s += #c s
                        scoreboard players remove #c s 1
                        scoreboard players operation #acc s += #c s
                        """)
                .function("t2loop:loop", """
                        function t2loop:helper
                        scoreboard players remove #i s 1
                        execute if score #i s matches 1.. run function t2loop:loop
                        """)
                .build();

        ResourceId loopId = ResourceId.parse("t2loop:loop");
        McfBytecodeCompiler.CompiledArtifact art = compileWithCfgInlining(
                pack, loopId, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, FAIL_IF_CALLED_RESOLVER);

        // Verify single GETFIELD remainingQuota in run() (loop-header QuotaCheck only!)
        AtomicInteger quotaReads = new AtomicInteger();
        new ClassReader(art.bytecode()).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                if (!"run".equals(name)) return null;
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitFieldInsn(int opcode, String owner, String fieldName, String fieldDesc) {
                        if (opcode == Opcodes.GETFIELD && "remainingQuota".equals(fieldName)) {
                            quotaReads.incrementAndGet();
                        }
                    }
                };
            }
        }, 0);
        assertEquals(1, quotaReads.get(),
                "2000-iter tail-rec loop calling pure helper must emit exactly 1 remainingQuota check (folded header)");

        // 1. Differential parity against VanillaReferenceInterpreter over 200 iterations (safe JVM stack depth for interpreter)
        MockWorld refWorld = new MockWorld();
        refWorld.setScore("#i", "s", 200);
        refWorld.setScore("#a", "s", 0);
        refWorld.setScore("#b", "s", 0);
        refWorld.setScore("#c", "s", 0);
        refWorld.setScore("#acc", "s", 0);
        MockEntity pRef = refWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld jitWorld = refWorld.deepCopy();

        new VanillaReferenceInterpreter(pack).execute(
                loopId, refWorld, pRef, 0, 64, 0, 0, 0,
                new VanillaReferenceInterpreter.ExecConfig(65536, 65536));

        JitExecState st = new JitExecState();
        st.remainingQuota = 65536;
        invokePlain(art, st, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0);

        refWorld.assertEquivalentTo(jitWorld);
        assertEquals(refWorld.getScore("#acc", "s"), jitWorld.getScore("#acc", "s"));
        assertEquals(0, jitWorld.getScore("#i", "s"));

        // 2. Full 2,000-iteration execution on compiled flat JVM loop (0 recursion, exact closed-form result)
        MockWorld w2k = new MockWorld();
        w2k.setScore("#i", "s", 2000);
        w2k.setScore("#a", "s", 0);
        w2k.setScore("#b", "s", 0);
        w2k.setScore("#c", "s", 0);
        w2k.setScore("#acc", "s", 0);
        MockEntity p2k = w2k.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st2k = new JitExecState();
        st2k.remainingQuota = 65536;
        invokePlain(art, st2k, w2k, p2k, 0, 64, 0);

        int expA = 0, expB = 0, expC = 0, expAcc = 0;
        for (int k = 0; k < 2000; k++) {
            expA += 1;
            expB += 2;
            expAcc += expA;
            expAcc += expB;
            expC += 3;
            expAcc += expC;
            expC -= 1;
            expAcc += expC;
        }
        assertEquals(0, w2k.getScore("#i", "s"));
        assertEquals(expA, w2k.getScore("#a", "s"));
        assertEquals(expB, w2k.getScore("#b", "s"));
        assertEquals(expC, w2k.getScore("#c", "s"));
        assertEquals(expAcc, w2k.getScore("#acc", "s"));
    }
}
