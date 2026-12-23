package com.mcfjit.jit;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.lower.opt.CfgGraph;
import com.mcfjit.ir.lower.opt.CfgGvnCsePass;
import com.mcfjit.ir.lower.opt.CfgLicmPass;
import com.mcfjit.ir.lower.opt.DominatorTree;
import com.mcfjit.ir.lower.opt.LocalSsaForm;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2C (Fundamental Fix #2 + P0-4) end-to-end codegen &amp; execution regression tests:
 * <ol>
 *   <li>P0-2: Eliminated {@code WriteState(EntityField)} and {@code CallInst} AST-interpreter dual-track —
 *       {@link CfgGvnCsePass} CSE of {@code Expr.Load(Storage)} / {@code Expr.Vec3} into {@code StateLoc.Local}
 *       and {@link CfgLicmPass} hoisting into {@code StateLoc.Local} compile directly to JVM bytecode and write
 *       exact real values (never {@code 0}!), with ZERO raw {@link Expr} AST entries in {@link ConstPool}.</li>
 *   <li>P1-10: {@code execute store success/result ... run data modify/merge entity} accurately reflects
 *       {@code 0} on Player, {@code 0} on null {@code @s}, {@code 0} on unchanged field, {@code 0} on missing
 *       storage source, and {@code 1} on actual modification (including multi-field {@code data merge entity}
 *       single-{@code StoreCommit} semantics).</li>
 *   <li>P0-4: {@code $tp $(target) x y z [yaw pitch]} resolves macro {@code $(target)} (single entity name,
 *       {@code @s}, or multi-entity selector) and teleports ALL matched entities.</li>
 * </ol>
 */
final class Wave2CEntityFieldAndTeleportTest {

    private static void assertNoExprAstInConstPool(McfBytecodeCompiler.CompiledArtifact artifact) {
        Object[] entries = artifact.constPool().toArray();
        for (int i = 0; i < entries.length; i++) {
            Object e = entries[i];
            assertFalse(e instanceof Expr,
                    "ConstPool[" + i + "] must NEVER hold an unevaluated Expr AST node: " + e);
        }
    }

    private static boolean hasEntityFieldWritingFromLocal(LoweredFunction fn) {
        for (BasicBlock bb : fn.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.WriteStateInst ws
                        && ws.target() instanceof StateLoc.EntityField
                        && ws.value() instanceof Expr.Load ld
                        && ld.loc() instanceof StateLoc.Local) {
                    return true;
                }
            }
        }
        return false;
    }

    // =========================================================================
    // 1. P0-2: CSE'd consecutive storage reads & Vec3 for scalar & composite fields
    // =========================================================================

    @Test
    void p0_2_cseConsecutiveStorageAndVec3EntityFieldWritesProduceExactValues() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .function("w2c:cse_storage_scalar", """
                        data modify entity @s NoGravity set from storage w2c:cfg flag
                        data modify entity @s Silent set from storage w2c:cfg flag
                        data modify entity @s Glowing set from storage w2c:cfg flag
                        """)
                .function("w2c:cse_storage_composite", """
                        data modify entity @s Pos set from storage w2c:cfg vec
                        data modify entity @s Motion set from storage w2c:cfg vec
                        """)
                .function("w2c:cse_vec3_macro", """
                        $data modify entity @s Pos set value [$(x),$(y),$(z)]
                        $data modify entity @s Motion set value [$(x),$(y),$(z)]
                        """)
                .build();

        ResourceId scalarId = ResourceId.parse("w2c:cse_storage_scalar");
        ResourceId compId = ResourceId.parse("w2c:cse_storage_composite");
        ResourceId vec3Id = ResourceId.parse("w2c:cse_vec3_macro");

        // Verify CfgGvnCsePass genuinely CSE'd Expr.Load(Storage) and Expr.Vec3 into StateLoc.Local!
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);
        LoweredFunction lowScalar = lowerer.lower(pack.function(scalarId), pack);
        LoweredFunction lowComp = lowerer.lower(pack.function(compId), pack);
        LoweredFunction lowVec3 = lowerer.lower(pack.function(vec3Id), pack);
        assertTrue(hasEntityFieldWritingFromLocal(lowScalar),
                "CfgGvnCsePass must CSE duplicate Expr.Load(Storage) into StateLoc.Local for scalar EntityField writes");
        assertTrue(hasEntityFieldWritingFromLocal(lowComp),
                "CfgGvnCsePass must CSE duplicate Expr.Load(Storage) into StateLoc.Local for composite EntityField writes");
        assertTrue(hasEntityFieldWritingFromLocal(lowVec3),
                "CfgGvnCsePass must CSE duplicate Expr.Vec3 into StateLoc.Local");

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            for (ResourceId id : List.of(scalarId, compId, vec3Id)) {
                jit.compileNow(id);
                McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(id);
                HiddenClassLoader.verifyBytecode(art.bytecode());
                assertNoExprAstInConstPool(art);
            }

            // 1a. Scalar storage = 1b -> NoGravity, Silent, Glowing all become true (never 0!)
            MockWorld refW = new MockWorld();
            MockEntity refStand = refW.spawnEntity("minecraft:armor_stand", "S", 0, 64, 0);
            refW.setStoragePath(ResourceId.parse("w2c:cfg"), CompiledPath.parse("flag"), NbtValue.NbtByte.of(true));
            MockWorld jitW = refW.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(scalarId, refW, refStand, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.execute(scalarId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
            refW.assertEquivalentTo(jitW);
            MockEntity jitStand = jitW.allEntities().get(0);
            assertTrue(jitStand.noGravity());
            assertTrue(jitStand.silent());
            assertTrue(jitStand.glowing());

            // 1b. Scalar storage = 0b -> all become false
            refW.setStoragePath(ResourceId.parse("w2c:cfg"), CompiledPath.parse("flag"), NbtValue.NbtByte.of(false));
            jitW.setStoragePath(ResourceId.parse("w2c:cfg"), CompiledPath.parse("flag"), NbtValue.NbtByte.of(false));
            new VanillaReferenceInterpreter(pack).execute(scalarId, refW, refStand, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.execute(scalarId, new JitExecState(), jitW, jitStand, 0, 64, 0, 0, 0);
            refW.assertEquivalentTo(jitW);
            assertFalse(jitStand.noGravity());
            assertFalse(jitStand.silent());
            assertFalse(jitStand.glowing());

            // 1c. Missing storage key -> entity fields stay untouched (never overwritten with 0!)
            MockWorld refMiss = new MockWorld();
            MockEntity rm = refMiss.spawnEntity("minecraft:armor_stand", "M", 0, 64, 0);
            rm.setNoGravity(true);
            rm.setSilent(true);
            rm.setGlowing(true);
            MockWorld jitMiss = refMiss.deepCopy();
            new VanillaReferenceInterpreter(pack).execute(scalarId, refMiss, rm, 0, 64, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.execute(scalarId, new JitExecState(), jitMiss, jitMiss.allEntities().get(0), 0, 64, 0, 0, 0);
            refMiss.assertEquivalentTo(jitMiss);
            assertTrue(jitMiss.allEntities().get(0).noGravity());
            assertTrue(jitMiss.allEntities().get(0).silent());
            assertTrue(jitMiss.allEntities().get(0).glowing());

            // 1d. Composite storage list [3.5, 72.25, -9.5] -> Pos and Motion both exact!
            NbtValue.NbtList vecList = new NbtValue.NbtList(List.of(
                    new NbtValue.NbtDouble(3.5), new NbtValue.NbtDouble(72.25), new NbtValue.NbtDouble(-9.5)));
            MockWorld refC = new MockWorld();
            MockEntity rc = refC.spawnEntity("minecraft:armor_stand", "C", 0, 0, 0);
            refC.setStoragePath(ResourceId.parse("w2c:cfg"), CompiledPath.parse("vec"), vecList);
            MockWorld jitC = refC.deepCopy();
            new VanillaReferenceInterpreter(pack).execute(compId, refC, rc, 0, 0, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.execute(compId, new JitExecState(), jitC, jitC.allEntities().get(0), 0, 0, 0, 0, 0);
            refC.assertEquivalentTo(jitC);
            MockEntity jc = jitC.allEntities().get(0);
            assertEquals(3.5, jc.x(), 1e-9);
            assertEquals(72.25, jc.y(), 1e-9);
            assertEquals(-9.5, jc.z(), 1e-9);
            assertEquals(3.5, jc.mx(), 1e-9);
            assertEquals(72.25, jc.my(), 1e-9);
            assertEquals(-9.5, jc.mz(), 1e-9);

            // 1e. CSE'd Expr.Vec3 macro -> Pos & Motion both set to [12.5, 80.0, -4.25]!
            MockWorld refV = new MockWorld();
            MockEntity rv = refV.spawnEntity("minecraft:armor_stand", "V", 0, 0, 0);
            MockWorld jitV = refV.deepCopy();
            Map<String, Object> vArgs = Map.of("x", 12.5, "y", 80.0, "z", -4.25);
            new VanillaReferenceInterpreter(pack).execute(vec3Id, refV, rv, 0, 0, 0, 0, 0,
                    AnchorKind.FEET, vArgs, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.executeMacro(vec3Id, new JitExecState(), jitV, jitV.allEntities().get(0), 0, 0, 0, 0, 0,
                    new Object[]{12.5, 80.0, -4.25});
            refV.assertEquivalentTo(jitV);
            MockEntity jv = jitV.allEntities().get(0);
            assertEquals(12.5, jv.x(), 1e-9);
            assertEquals(80.0, jv.y(), 1e-9);
            assertEquals(-4.25, jv.z(), 1e-9);
            assertEquals(12.5, jv.mx(), 1e-9);
            assertEquals(80.0, jv.my(), 1e-9);
            assertEquals(-4.25, jv.mz(), 1e-9);
        }
    }

    // =========================================================================
    // 2. P0-2: LICM-hoisted expressions in WriteState(EntityField) AND CallInst.args()
    // =========================================================================

    @Test
    void p0_2_licmHoistedEntityFieldWriteAndCallInstArgsExecuteExactly() {
        ScoreSlot aSlot = ScoreSlot.dummyNamed("#a", "s");
        ScoreSlot bSlot = ScoreSlot.dummyNamed("#b", "s");
        ScoreSlot iSlot = ScoreSlot.dummyNamed("#i", "s");
        ScoreSlot outSlot = ScoreSlot.dummyNamed("#sum", "s");
        StateLoc.Score aLoc = new StateLoc.Score(aSlot);
        StateLoc.Score bLoc = new StateLoc.Score(bSlot);
        StateLoc.Score iLoc = new StateLoc.Score(iSlot);
        StateLoc.Score outLoc = new StateLoc.Score(outSlot);

        ResourceId calleeId = ResourceId.parse("w2c:add_macro");
        IrFunction calleeFn = new IrFunction(
                calleeId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("val", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        new IrOp.WriteState(outLoc,
                                Expr.add(new Expr.Load(outLoc, ValueType.INT),
                                        new Expr.MacroArg("val", ValueType.INT), ValueType.INT),
                                true, 1)
                ),
                ConstPool.EMPTY
        );

        // Case 2A: Pure-loop promoted-score invariant `(#a + #b) * 2` hoisted into WriteState(EntityField(SELF, POS_X))
        Expr scoreInvExpr = Expr.mul(
                Expr.add(new Expr.Load(aLoc, ValueType.INT), new Expr.Load(bLoc, ValueType.INT), ValueType.INT),
                Expr.Const.ofInt(2),
                ValueType.INT);
        StateLoc.EntityField selfPosX = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_X);
        ResourceId efOnlyId = ResourceId.parse("w2c:licm_ef");
        IrFunction efOnlyFn = new IrFunction(
                efOnlyId,
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.Loop(Region.of(
                                new IrOp.If(new Expr.Binary(Expr.BinaryOp.GE,
                                        new Expr.Load(iLoc, ValueType.INT), Expr.Const.ofInt(4), ValueType.BOOL),
                                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 1)),
                                        Region.EMPTY, false, 1),
                                new IrOp.WriteState(selfPosX, scoreInvExpr, true, 2),
                                new IrOp.WriteState(iLoc,
                                        Expr.add(new Expr.Load(iLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT),
                                        true, 3),
                                new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 4)
                        ), 1, false, 1)
                ),
                ConstPool.EMPTY
        );

        // Case 2B: Loop with BOTH WriteState(EntityField) AND Call(ParamMacro) sharing invariant `(ctx.x + 5.0) * 2.0`:
        // CfgLicmPass hoists the Ctx(X)-derived expression into StateLoc.Local even across CallInst!
        Expr ctxInvExpr = Expr.mul(
                Expr.add(new Expr.Load(StateLoc.CTX_X, ValueType.DOUBLE),
                        Expr.Const.ofDouble(5.0), ValueType.DOUBLE),
                Expr.Const.ofDouble(2.0),
                ValueType.DOUBLE);
        StateLoc.EntityField selfPosZ = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.POS_Z);
        ResourceId mainId = ResourceId.parse("w2c:licm_main");
        IrFunction mainFn = new IrFunction(
                mainId,
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.Loop(Region.of(
                                new IrOp.If(new Expr.Binary(Expr.BinaryOp.GE,
                                        new Expr.Load(iLoc, ValueType.INT), Expr.Const.ofInt(4), ValueType.BOOL),
                                        Region.of(new IrOp.LoopControl(IrOp.ControlKind.BREAK, false, 1)),
                                        Region.EMPTY, false, 1),
                                new IrOp.WriteState(selfPosZ, ctxInvExpr, true, 2),
                                new IrOp.Call(
                                        new Callee.ParamMacro(calleeId, List.of("val"), null, null, null, null),
                                        List.of(ctxInvExpr), 1, 3),
                                new IrOp.WriteState(iLoc,
                                        Expr.add(new Expr.Load(iLoc, ValueType.INT), Expr.ONE_INT, ValueType.INT),
                                        true, 4),
                                new IrOp.LoopControl(IrOp.ControlKind.CONTINUE, false, 5)
                        ), 1, false, 1)
                ),
                ConstPool.EMPTY
        );

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(calleeFn)
                .addFunction(efOnlyFn)
                .addFunction(mainFn)
                .build();

        // Confirm CfgLicmPass hoists BOTH invariant expressions into StateLoc.Local!
        LoweredFunction preLicmEf = new SemanticToCfgLowerer(true, true, false).lower(efOnlyFn, pack);
        CfgLicmPass.LicmResult licmEfRes = CfgLicmPass.run(preLicmEf, pack, new EffectAnalyzer(pack));
        assertTrue(licmEfRes.hoistedCount() > 0, "CfgLicmPass must hoist invariant (#a+#b)*2 out of efOnly loop");
        assertTrue(hasEntityFieldWritingFromLocal(licmEfRes.function()),
                "CfgLicmPass must rewrite WriteState(EntityField) operand to Expr.Load(StateLoc.Local)");

        LoweredFunction preLicmCall = new SemanticToCfgLowerer(true, true, false).lower(mainFn, pack);
        CfgLicmPass.LicmResult licmCallRes = CfgLicmPass.run(preLicmCall, pack, new EffectAnalyzer(pack));
        assertTrue(licmCallRes.hoistedCount() > 0, "CfgLicmPass must hoist invariant (ctx.x+5)*2 across CallInst");
        assertTrue(hasEntityFieldWritingFromLocal(licmCallRes.function()),
                "CfgLicmPass must rewrite WriteState(EntityField) operand to Expr.Load(StateLoc.Local) in Call loop");
        boolean callReadsLocal = false;
        for (BasicBlock bb : licmCallRes.function().blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                if (inst instanceof LoweredInst.CallInst ci
                        && ci.args().stream().anyMatch(a -> a instanceof Expr.Load l && l.loc() instanceof StateLoc.Local)) {
                    callReadsLocal = true;
                }
            }
        }
        assertTrue(callReadsLocal, "CfgLicmPass must rewrite CallInst arg to Expr.Load(StateLoc.Local)");

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.structuralOnly(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(calleeId);
            jit.compileNow(efOnlyId);
            jit.compileNow(mainId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(efOnlyId).bytecode());
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(mainId).bytecode());
            assertNoExprAstInConstPool(jit.compiledArtifact(efOnlyId));
            assertNoExprAstInConstPool(jit.compiledArtifact(mainId));

            // Execute efOnlyFn: (#a=10 + #b=5) * 2 = 30.0
            {
                MockWorld refW = new MockWorld();
                MockEntity refStand = refW.spawnEntity("minecraft:armor_stand", "S", 0, 64, 0);
                refW.setScore("#a", "s", 10);
                refW.setScore("#b", "s", 5);
                refW.setScore("#i", "s", 0);
                MockWorld jitW = refW.deepCopy();

                new VanillaReferenceInterpreter(pack).execute(efOnlyId, refW, refStand, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(efOnlyId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);

                refW.assertEquivalentTo(jitW);
                assertEquals(30.0, jitW.allEntities().get(0).x(), 1e-9, "(10+5)*2 = 30.0 (never 0!)");
            }

            // Execute mainFn with ctx.x = 10.0 -> (10 + 5) * 2 = 30.0 -> Pos.z = 30.0 and #sum = 4 * 30 = 120
            {
                MockWorld refW = new MockWorld();
                MockEntity refStand = refW.spawnEntity("minecraft:armor_stand", "S", 10, 64, 0);
                refW.setScore("#i", "s", 0);
                refW.setScore("#sum", "s", 0);
                MockWorld jitW = refW.deepCopy();

                new VanillaReferenceInterpreter(pack).execute(mainId, refW, refStand, 10, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(mainId, new JitExecState(), jitW, jitW.allEntities().get(0), 10, 64, 0, 0, 0);

                refW.assertEquivalentTo(jitW);
                assertEquals(30.0, jitW.allEntities().get(0).z(), 1e-9, "(10+5)*2 = 30.0 (never 0!)");
                assertEquals(120, jitW.getScore("#sum", "s"), "4 iterations * 30 = 120 (never 0!)");
            }
        }
    }

    // =========================================================================
    // 3. P0-2: Outlined CFG regions with Storage / NbtTemplate / Vec3 / Promoted Score
    // =========================================================================

    @Test
    void p0_2_outlinedRegionEntityFieldWritesFromStorageTemplateAndPromotedScore() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("w2c:outlined_ef", """
                        scoreboard players set #x s 1
                        scoreboard players add #x s 1
                        scoreboard players add #x s 1
                        scoreboard players add #x s 1
                        scoreboard players add #x s 1
                        scoreboard players add #x s 1
                        data modify entity @s NoGravity set from storage w2c:cfg flag
                        data modify entity @s Silent set from storage w2c:cfg flag
                        data modify entity @s Rotation set from entity @e[tag=src,limit=1] Rotation
                        data modify entity @s Pos set from storage w2c:cfg vec
                        data modify entity @s Motion set from storage w2c:cfg vec
                        data modify entity @s Air set value 150
                        data modify entity @s Glowing set value 1b
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("w2c:outlined_ef");
        // Force aggressive CFG outlining with tiny splitBudgetBytes!
        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, 320, 1, true)) {
            jit.compileNow(fnId);
            McfBytecodeCompiler.CompiledArtifact art = jit.compiledArtifact(fnId);
            HiddenClassLoader.verifyBytecode(art.bytecode());
            assertNoExprAstInConstPool(art);

            MockWorld refW = new MockWorld();
            MockEntity self = refW.spawnEntity("minecraft:armor_stand", "Self", 0, 0, 0);
            MockEntity src = refW.spawnEntity("minecraft:armor_stand", "Src", 1, 2, 3, "src");
            src.setRot(135.0f, -22.5f);
            refW.setStoragePath(ResourceId.parse("w2c:cfg"), CompiledPath.parse("flag"), NbtValue.NbtByte.of(true));
            refW.setStoragePath(ResourceId.parse("w2c:cfg"), CompiledPath.parse("vec"), new NbtValue.NbtList(List.of(
                    new NbtValue.NbtDouble(4.0), new NbtValue.NbtDouble(65.0), new NbtValue.NbtDouble(-8.0))));
            MockWorld jitW = refW.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(fnId, refW, self, 0, 0, 0, 0, 0,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.execute(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 0, 0, 0, 0);

            refW.assertEquivalentTo(jitW);
            MockEntity jSelf = jitW.allEntities().get(0);
            assertTrue(jSelf.noGravity());
            assertTrue(jSelf.silent());
            assertTrue(jSelf.glowing());
            assertEquals(150, jSelf.air());
            assertEquals(135.0f, jSelf.yaw(), 1e-6f);
            assertEquals(-22.5f, jSelf.pitch(), 1e-6f);
            assertEquals(4.0, jSelf.x(), 1e-9);
            assertEquals(-8.0, jSelf.mz(), 1e-9);
        }
    }

    // =========================================================================
    // 4. P1-10: execute store success/result on WriteState(EntityField) & multi-field merge
    // =========================================================================

    @Test
    void p1_10_executeStoreOnEntityFieldReturnsExactZeroOrOneForAllCases() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("r")
                .function("w2c:store_scalar_set", """
                        execute store success score #suc r store result score #res r run data modify entity @s NoGravity set value 1b
                        """)
                .function("w2c:store_storage_set", """
                        execute store success score #suc r store result score #res r run data modify entity @s NoGravity set from storage w2c:cfg flag
                        """)
                .function("w2c:store_multi_merge", """
                        execute store success score #suc r store result score #res r run data merge entity @s {NoGravity:1b,Silent:1b}
                        """)
                .build();

        ResourceId scalarSetId = ResourceId.parse("w2c:store_scalar_set");
        ResourceId storageSetId = ResourceId.parse("w2c:store_storage_set");
        ResourceId multiMergeId = ResourceId.parse("w2c:store_multi_merge");

        // Verify SemanticToCfgLowerer did NOT emit a bogus SetLastResult(true, 1) for WriteState(EntityField)!
        LoweredFunction lowScalar = new SemanticToCfgLowerer(false, true, true).lower(pack.function(scalarSetId), pack);
        for (BasicBlock bb : lowScalar.blocks()) {
            for (LoweredInst inst : bb.instructions()) {
                assertFalse(inst instanceof LoweredInst.SetLastResult slr && slr.success() && slr.result() == 1,
                        "SemanticToCfgLowerer must NOT emit unconditional SetLastResult(true, 1) for EntityField!");
            }
        }

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            for (ResourceId id : List.of(scalarSetId, storageSetId, multiMergeId)) {
                jit.compileNow(id);
                HiddenClassLoader.verifyBytecode(jit.compiledArtifact(id).bytecode());
                assertNoExprAstInConstPool(jit.compiledArtifact(id));
            }

            // Case A: Player target -> 0 (not modified!)
            {
                MockWorld refW = new MockWorld();
                MockEntity player = refW.spawnEntity("minecraft:player", "Steve", 0, 64, 0);
                MockWorld jitW = refW.deepCopy();
                new VanillaReferenceInterpreter(pack).execute(scalarSetId, refW, player, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(scalarSetId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(0, jitW.getScore("#suc", "r"));
                assertEquals(0, jitW.getScore("#res", "r"));
                assertFalse(jitW.allEntities().get(0).noGravity());
            }

            // Case B: null @s -> 0
            {
                MockWorld refW = new MockWorld();
                MockWorld jitW = refW.deepCopy();
                new VanillaReferenceInterpreter(pack).execute(scalarSetId, refW, null, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(scalarSetId, new JitExecState(), jitW, null, 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(0, jitW.getScore("#suc", "r"));
                assertEquals(0, jitW.getScore("#res", "r"));
            }

            // Case C: First modification (false -> true) returns 1; second identical write (true -> true) returns 0!
            {
                MockWorld refW = new MockWorld();
                MockEntity stand = refW.spawnEntity("minecraft:armor_stand", "S", 0, 64, 0);
                MockWorld jitW = refW.deepCopy();

                new VanillaReferenceInterpreter(pack).execute(scalarSetId, refW, stand, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(scalarSetId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(1, jitW.getScore("#suc", "r"));
                assertEquals(1, jitW.getScore("#res", "r"));
                assertTrue(jitW.allEntities().get(0).noGravity());

                // Second call: already true -> unchanged -> 0!
                new VanillaReferenceInterpreter(pack).execute(scalarSetId, refW, stand, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(scalarSetId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(0, jitW.getScore("#suc", "r"));
                assertEquals(0, jitW.getScore("#res", "r"));
            }

            // Case D: Missing storage source -> 0 and leaves field untouched!
            {
                MockWorld refW = new MockWorld();
                MockEntity stand = refW.spawnEntity("minecraft:armor_stand", "S", 0, 64, 0);
                stand.setNoGravity(true);
                MockWorld jitW = refW.deepCopy();
                new VanillaReferenceInterpreter(pack).execute(storageSetId, refW, stand, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(storageSetId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(0, jitW.getScore("#suc", "r"));
                assertEquals(0, jitW.getScore("#res", "r"));
                assertTrue(jitW.allEntities().get(0).noGravity(), "Missing storage key must NOT overwrite existing field");
            }

            // Case E: Multi-field `data merge entity @s {NoGravity:1b, Silent:1b}` inside `execute store`:
            // When Silent is already true and NoGravity changes false->true, must commit 1 (NOT 0 from second field!).
            {
                MockWorld refW = new MockWorld();
                MockEntity stand = refW.spawnEntity("minecraft:armor_stand", "S", 0, 64, 0);
                stand.setNoGravity(false);
                stand.setSilent(true);
                MockWorld jitW = refW.deepCopy();

                new VanillaReferenceInterpreter(pack).execute(multiMergeId, refW, stand, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(multiMergeId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(1, jitW.getScore("#suc", "r"));
                assertEquals(1, jitW.getScore("#res", "r"));

                // Run again when BOTH are already 1b -> unchanged -> 0!
                new VanillaReferenceInterpreter(pack).execute(multiMergeId, refW, stand, 0, 64, 0, 0, 0,
                        VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                jit.execute(multiMergeId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0);
                refW.assertEquivalentTo(jitW);
                assertEquals(0, jitW.getScore("#suc", "r"));
                assertEquals(0, jitW.getScore("#res", "r"));
            }
        }
    }

    // =========================================================================
    // 5. P0-4: $tp $(target) <x> <y> <z> resolves single & multi-entity macro selectors
    // =========================================================================

    @Test
    void p0_4_macroTeleportResolvesSingleAndMultiEntitySelectorsAndMatchesVanilla() {
        assertTrue(OpRegistry.ENTITY_TELEPORT.needsMacroContext(),
                "OpRegistry.ENTITY_TELEPORT must declare needsMacroContext=true");

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("r")
                .function("w2c:macro_tp", """
                        $execute store success score #suc r store result score #res r run tp $(target) 10 70 20
                        """)
                .build();

        ResourceId fnId = ResourceId.parse("w2c:macro_tp");
        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(fnId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

            // 5a. Multi-entity selector `{target: "@e[tag=mob]"}` teleports ALL 3 matching mobs!
            MockWorld refW = new MockWorld();
            MockEntity exec = refW.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
            refW.spawnEntity("minecraft:zombie", "MobA", 1, 64, 1, "mob");
            refW.spawnEntity("minecraft:zombie", "MobB", 2, 64, 2, "mob");
            refW.spawnEntity("minecraft:zombie", "MobC", 3, 64, 3, "mob");
            refW.spawnEntity("minecraft:zombie", "Other", 99, 64, 99, "keep");
            MockWorld jitW = refW.deepCopy();

            new VanillaReferenceInterpreter(pack).execute(fnId, refW, exec, 0, 64, 0, 0, 0,
                    AnchorKind.FEET, Map.of("target", "@e[tag=mob]"), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.executeMacro(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0,
                    new Object[]{"@e[tag=mob]"});
            refW.assertEquivalentTo(jitW);
            assertEquals(1, jitW.getScore("#suc", "r"));
            assertEquals(3, jitW.getScore("#res", "r"));
            for (int i = 1; i <= 3; i++) {
                assertEquals(10.0, jitW.allEntities().get(i).x(), 1e-9);
                assertEquals(70.0, jitW.allEntities().get(i).y(), 1e-9);
                assertEquals(20.0, jitW.allEntities().get(i).z(), 1e-9);
            }
            assertEquals(99.0, jitW.allEntities().get(4).x(), 1e-9, "Untagged entity must NOT move");

            // 5b. `{target: "@s"}` teleports executor!
            new VanillaReferenceInterpreter(pack).execute(fnId, refW, exec, 0, 64, 0, 0, 0,
                    AnchorKind.FEET, Map.of("target", "@s"), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.executeMacro(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0,
                    new Object[]{"@s"});
            refW.assertEquivalentTo(jitW);
            assertEquals(1, jitW.getScore("#suc", "r"));
            assertEquals(1, jitW.getScore("#res", "r"));
            assertEquals(10.0, jitW.allEntities().get(0).x(), 1e-9);

            // 5c. `{target: "Other"}` teleports named entity!
            new VanillaReferenceInterpreter(pack).execute(fnId, refW, exec, 0, 64, 0, 0, 0,
                    AnchorKind.FEET, Map.of("target", "Other"), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.executeMacro(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0,
                    new Object[]{"Other"});
            refW.assertEquivalentTo(jitW);
            assertEquals(1, jitW.getScore("#suc", "r"));
            assertEquals(1, jitW.getScore("#res", "r"));
            assertEquals(10.0, jitW.allEntities().get(4).x(), 1e-9);

            // 5d. `{target: "@e[tag=nobody]"}` fails cleanly with 0!
            new VanillaReferenceInterpreter(pack).execute(fnId, refW, exec, 0, 64, 0, 0, 0,
                    AnchorKind.FEET, Map.of("target", "@e[tag=nobody]"), VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
            jit.executeMacro(fnId, new JitExecState(), jitW, jitW.allEntities().get(0), 0, 64, 0, 0, 0,
                    new Object[]{"@e[tag=nobody]"});
            refW.assertEquivalentTo(jitW);
            assertEquals(0, jitW.getScore("#suc", "r"));
            assertEquals(0, jitW.getScore("#res", "r"));
        }
    }
}
