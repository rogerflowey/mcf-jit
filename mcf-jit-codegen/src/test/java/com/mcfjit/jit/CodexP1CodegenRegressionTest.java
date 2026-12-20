package com.mcfjit.jit;

import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.BridgeDomain;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.abi.RuntimeBridgeContract;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Targeted regression tests for verified Codex P1 codegen defects:
 * <ul>
 *   <li>A-P1-05: {@code STORAGE_DATA_COUNT} / {@code ENTITY_DATA_COUNT} bridge domains, mock ops, and un-clamped exact counts</li>
 *   <li>A-P1-08: {@code ScoreHolder.Selected} reads via {@code HAS_SELECTED_SCORE}/{@code GET_SELECTED_SCORE} (never aliasing {@code @s}) and {@code MacroHolder} fail-fast</li>
 *   <li>A-P1-09: Exception-time promoted-slot flushing for throwing {@code ReturnInst} ({@code FLOOR_DIV}/{@code FLOOR_MOD} by zero and throwing queries) in direct &amp; outlined codegen</li>
 * </ul>
 */
class CodexP1CodegenRegressionTest {

    /** Custom bridge for A-P1-09 throwing query inside {@code ReturnInst}. */
    public static final class ThrowingReturnQueryBridge {
        public static int throwingIntQuery(JitExecState state, MockWorld level) {
            throw new IllegalStateException("return query boom");
        }
    }

    // ---- A-P1-05: STORAGE_DATA_COUNT & ENTITY_DATA_COUNT codegen ----

    @Test
    void aP1_05_storageAndEntityDataCountBridgeContractAndExactCountsMatchVanilla() throws Throwable {
        // 1. Bridge domain mapping and full reflective ABI verification
        assertEquals(BridgeDomain.NBT, RuntimeBridgeContract.domainForOp(OpRegistry.STORAGE_DATA_COUNT));
        assertEquals(BridgeDomain.ENTITY, RuntimeBridgeContract.domainForOp(OpRegistry.ENTITY_DATA_COUNT));
        assertDoesNotThrow(() -> RuntimeAbiSpec.forMock().verifyImplementation(MockRuntimeOps.class));

        ResourceId ns = ResourceId.parse("test:data");
        CompiledPath valuesAll = CompiledPath.parse("values[]");
        CompiledPath missingAll = CompiledPath.parse("missing[]");
        CompiledPath invAll = CompiledPath.parse("items[]");
        CompiledPath tagsAll = CompiledPath.parse("Tags[]");

        ScoreSlot sStorageCount = ScoreSlot.dummyNamed("#n", "out");
        ScoreSlot sStorageMiss = ScoreSlot.dummyNamed("#miss", "out");
        ScoreSlot sEntitySelfCount = ScoreSlot.dummyNamed("#ent_n", "out");
        ScoreSlot sEntitySelTags = ScoreSlot.dummyNamed("#ent_tags", "out");
        ScoreSlot sEntityMiss = ScoreSlot.dummyNamed("#ent_miss", "out");
        ScoreSlot sBranchHit = ScoreSlot.dummyNamed("#br_hit", "out");
        ScoreSlot sBranchMiss = ScoreSlot.dummyNamed("#br_miss", "out");
        ScoreSlot sEntBranchHit = ScoreSlot.dummyNamed("#ent_br_hit", "out");

        EntityRef nearestPlayerRef = EntityRef.fromSelector(SelectorPlan.parse("@p"));

        IrFunction fn = new IrFunction(
                ResourceId.parse("codex:a_p1_05_data_count"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        // Terminal: execute store result score #n out run execute if data storage test:data values[]
                        captureTerminalQuery(sStorageCount, OpRegistry.STORAGE_DATA_COUNT, ns, valuesAll, 1),
                        captureTerminalQuery(sStorageMiss, OpRegistry.STORAGE_DATA_COUNT, ns, missingAll, 2),
                        // Terminal: execute store result score #ent_n out run execute if data entity @s items[]
                        captureTerminalQuery(sEntitySelfCount, OpRegistry.ENTITY_DATA_COUNT, EntityRef.SELF, invAll, 3),
                        captureTerminalQuery(sEntitySelTags, OpRegistry.ENTITY_DATA_COUNT, nearestPlayerRef, tagsAll, 4),
                        captureTerminalQuery(sEntityMiss, OpRegistry.ENTITY_DATA_COUNT, EntityRef.SELF, missingAll, 5),
                        // Non-terminal branching on STORAGE_DATA_COUNT / ENTITY_DATA_COUNT (emitBranchOnExpr)
                        new IrOp.If(
                                new Expr.Query(OpRegistry.STORAGE_DATA_COUNT, List.of(Expr.Const.ofObj(ns), Expr.Const.ofObj(valuesAll))),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(sBranchHit), Expr.Const.ofInt(1), false, 6)),
                                Region.EMPTY,
                                false, 6),
                        new IrOp.If(
                                new Expr.Query(OpRegistry.STORAGE_DATA_COUNT, List.of(Expr.Const.ofObj(ns), Expr.Const.ofObj(missingAll))),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(sBranchMiss), Expr.Const.ofInt(1), false, 7)),
                                Region.EMPTY,
                                false, 7),
                        new IrOp.If(
                                new Expr.Query(OpRegistry.ENTITY_DATA_COUNT, List.of(Expr.Const.ofObj(EntityRef.SELF), Expr.Const.ofObj(invAll))),
                                Region.of(new IrOp.WriteState(new StateLoc.Score(sEntBranchHit), Expr.Const.ofInt(1), false, 8)),
                                Region.EMPTY,
                                false, 8)
                ),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("out").addFunction(fn).build();
        IrVerifier.assertValid(pack);

        // Reference execution via VanillaReferenceInterpreter
        MockWorld refWorld = new MockWorld();
        MockEntity refExec = setupDataCountWorld(refWorld, ns);
        new VanillaReferenceInterpreter(pack).execute(
                fn.id(), refWorld, refExec, 0, 64, 0, 0f, 0f,
                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        assertEquals(3, refWorld.getScore("#n", "out"), "Reference interpreter must return exact storage count 3");
        assertEquals(3, refWorld.getScore("#ent_n", "out"), "Reference interpreter must return exact entity count 3");

        // Direct JIT execution via TieredJitEngine (with full optimization pipeline including CfgGvnCse)
        MockWorld jitWorld = new MockWorld();
        MockEntity jitExec = setupDataCountWorld(jitWorld, ns);
        try (TieredJitEngine engine = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(fn.id());
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(fn.id()).bytecode());
            engine.execute(fn.id(), new JitExecState(), jitWorld, jitExec, 0, 64, 0, 0f, 0f);
        }

        assertEquals(3, jitWorld.getScore("#n", "out"), "JIT must preserve exact storage match count 3 (not clamp to 1)");
        assertEquals(0, jitWorld.getScore("#miss", "out"));
        assertEquals(3, jitWorld.getScore("#ent_n", "out"), "JIT must preserve exact entity match count 3 (not clamp to 1)");
        assertEquals(2, jitWorld.getScore("#ent_tags", "out"));
        assertEquals(0, jitWorld.getScore("#ent_miss", "out"));
        assertEquals(1, jitWorld.getScore("#br_hit", "out"));
        assertEquals(0, jitWorld.getScore("#br_miss", "out"));
        assertEquals(1, jitWorld.getScore("#ent_br_hit", "out"));
        refWorld.assertEquivalentTo(jitWorld);

        // Outlined compilation verification as well
        LoweredFunction lowered = new SemanticToCfgLowerer(true, true, true).lower(fn, pack);
        McfBytecodeCompiler.CompiledArtifact outlined = new McfBytecodeCompiler(RuntimeAbiSpec.forMock(), 350)
                .compileOutlined(lowered, null);
        HiddenClassLoader.verifyBytecode(outlined.bytecode());
        MethodHandle outlinedMh = HiddenClassLoader.defineHidden(
                outlined.bytecode(), outlined.constPool(), outlined.entryMethodName(),
                RuntimeAbiSpec.forMock().plainMethodType()).entryHandle();

        MockWorld outWorld = new MockWorld();
        MockEntity outExec = setupDataCountWorld(outWorld, ns);
        outlinedMh.invoke(new JitExecState(), outWorld, outExec, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld");
        refWorld.assertEquivalentTo(outWorld);

        // Multi-entity selector on entityDataCount must return 0 (single-entity Vanilla rule)
        MockWorld dupWorld = new MockWorld();
        MockEntity d1 = dupWorld.spawnEntity("minecraft:armor_stand", "d1", 1, 64, 0, "dup");
        MockEntity d2 = dupWorld.spawnEntity("minecraft:armor_stand", "d2", 2, 64, 0, "dup");
        d1.customData().put("items", NbtValue.parseSnbt("[1,2,3]"));
        d2.customData().put("items", NbtValue.parseSnbt("[1,2,3]"));
        EntityRef multiRef = EntityRef.fromSelector(SelectorPlan.parse("@e[tag=dup]"));
        assertEquals(0, MockRuntimeOps.entityDataCount(dupWorld, null, 0, 64, 0, multiRef, invAll),
                "Multi-entity selector matching 2 entities must return 0 for entityDataCount");
    }

    private static MockEntity setupDataCountWorld(MockWorld world, ResourceId ns) {
        NbtValue.NbtCompound root = world.getOrCreateStorage(ns);
        root.put("values", NbtValue.parseSnbt("[1,2,3]"));
        MockEntity exec = world.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
        exec.customData().put("items", NbtValue.parseSnbt("[10,20,30]"));
        world.spawnEntity("minecraft:player", "Hero", 2, 64, 0, "alpha", "beta");
        return exec;
    }

    private static IrOp captureTerminalQuery(ScoreSlot sink, OpDesc queryDesc, Object arg0, Object arg1, int line) {
        return new IrOp.CaptureResult(
                StoreMode.RESULT,
                new StateLoc.Score(sink),
                NumericType.INT,
                1.0,
                Region.of(new IrOp.If(
                        new Expr.Query(queryDesc, List.of(Expr.Const.ofObj(arg0), Expr.Const.ofObj(arg1))),
                        Region.EMPTY,
                        Region.EMPTY,
                        true,
                        line)),
                line);
    }

    // ---- A-P1-08: ScoreHolder.Selected reads @p (not @s) & enforces single-holder rule ----

    @Test
    void aP1_08_selectedScoreHolderReadsNearestPlayerNotExecutorAndEnforcesSingleHolder() throws Throwable {
        // 1. Contract verification for HAS_SELECTED_SCORE / GET_SELECTED_SCORE
        assertEquals(BridgeDomain.SCORE, RuntimeBridgeContract.HAS_SELECTED_SCORE.domain());
        assertEquals(BridgeDomain.SCORE, RuntimeBridgeContract.GET_SELECTED_SCORE.domain());
        assertDoesNotThrow(() -> RuntimeAbiSpec.forMock().verifyImplementation(MockRuntimeOps.class));

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("points")
                .dummyObjective("out")
                .function("codex:if_selected_p", """
                        execute if score @p points matches 7 run scoreboard players set #hit out 1
                        execute if score @p points = #seven points run scoreboard players set #cmp_hit out 1
                        """)
                .function("codex:if_selected_dup", """
                        execute if score @e[tag=dup] points matches 7 run scoreboard players set #dup_hit out 1
                        """)
                .build();

        ResourceId fnP = ResourceId.parse("codex:if_selected_p");
        ResourceId fnDup = ResourceId.parse("codex:if_selected_dup");

        try (TieredJitEngine engine = new TieredJitEngine(pack, RuntimeAbiSpec.forMock(),
                IrPassPipeline.allEnabled(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            engine.compileNow(fnP);
            engine.compileNow(fnDup);
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(fnP).bytecode());
            HiddenClassLoader.verifyBytecode(engine.compiledArtifact(fnDup).bytecode());

            // Case A: @p has points=7, @s has points=0 -> MUST match (#hit=1, #cmp_hit=1)
            MockWorld refA = new MockWorld();
            MockEntity refExecA = setupSelectedScoreWorld(refA, 0, 7, 99);
            new VanillaReferenceInterpreter(pack).execute(
                    fnP, refA, refExecA, 0, 64, 0, 0f, 0f,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld jitA = new MockWorld();
            MockEntity jitExecA = setupSelectedScoreWorld(jitA, 0, 7, 99);
            engine.execute(fnP, new JitExecState(), jitA, jitExecA, 0, 64, 0, 0f, 0f);

            assertEquals(1, jitA.getScore("#hit", "out"), "@p points=7 must match even when @s points=0");
            assertEquals(1, jitA.getScore("#cmp_hit", "out"), "@p points = #seven must match");
            refA.assertEquivalentTo(jitA);

            // Case B (inverse): @p has points=0, @s has points=7 -> MUST NOT match (proves @p does not alias @s!)
            MockWorld refB = new MockWorld();
            MockEntity refExecB = setupSelectedScoreWorld(refB, 7, 0, 7);
            new VanillaReferenceInterpreter(pack).execute(
                    fnP, refB, refExecB, 0, 64, 0, 0f, 0f,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld jitB = new MockWorld();
            MockEntity jitExecB = setupSelectedScoreWorld(jitB, 7, 0, 7);
            engine.execute(fnP, new JitExecState(), jitB, jitExecB, 0, 64, 0, 0f, 0f);

            assertEquals(0, jitB.getScore("#hit", "out"), "@p points=0 must NOT match even when @s points=7");
            assertEquals(0, jitB.getScore("#cmp_hit", "out"));
            refB.assertEquivalentTo(jitB);

            // Case C: 0 entities matching @e[tag=dup] -> MUST NOT match (matches VanillaReferenceInterpreter)
            MockWorld ref0 = new MockWorld();
            MockEntity refExec0 = ref0.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
            ref0.setScore("Exec", "points", 7);
            new VanillaReferenceInterpreter(pack).execute(
                    fnDup, ref0, refExec0, 0, 64, 0, 0f, 0f,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld jit0 = new MockWorld();
            MockEntity jitExec0 = jit0.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
            jit0.setScore("Exec", "points", 7);
            engine.execute(fnDup, new JitExecState(), jit0, jitExec0, 0, 64, 0, 0f, 0f);

            assertEquals(0, jit0.getScore("#dup_hit", "out"), "0 entities matching @e[tag=dup] must NOT match");
            ref0.assertEquivalentTo(jit0);

            // Case D: 1 entity matching @e[tag=dup] with points=7 -> MUST match (matches VanillaReferenceInterpreter)
            MockWorld ref1 = new MockWorld();
            MockEntity refExec1 = ref1.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
            ref1.spawnEntity("minecraft:armor_stand", "Solo", 1, 64, 0, "dup");
            ref1.setScore("Solo", "points", 7);
            new VanillaReferenceInterpreter(pack).execute(
                    fnDup, ref1, refExec1, 0, 64, 0, 0f, 0f,
                    VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

            MockWorld jit1 = new MockWorld();
            MockEntity jitExec1 = jit1.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
            jit1.spawnEntity("minecraft:armor_stand", "Solo", 1, 64, 0, "dup");
            jit1.setScore("Solo", "points", 7);
            engine.execute(fnDup, new JitExecState(), jit1, jitExec1, 0, 64, 0, 0f, 0f);

            assertEquals(1, jit1.getScore("#dup_hit", "out"), "Exactly 1 entity matching @e[tag=dup] with points=7 must match");
            ref1.assertEquivalentTo(jit1);

            // Case E: 2 entities matching @e[tag=dup] (both points=7) -> MUST NOT match (Vanilla single-holder rule!)
            MockWorld jit2 = new MockWorld();
            MockEntity jitExec2 = jit2.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
            jit2.spawnEntity("minecraft:armor_stand", "Dup1", 1, 64, 0, "dup");
            jit2.spawnEntity("minecraft:armor_stand", "Dup2", 2, 64, 0, "dup");
            jit2.setScore("Dup1", "points", 7);
            jit2.setScore("Dup2", "points", 7);
            engine.execute(fnDup, new JitExecState(), jit2, jitExec2, 0, 64, 0, 0f, 0f);

            assertEquals(0, jit2.getScore("#dup_hit", "out"),
                    "2 entities matching @e[tag=dup] must NOT match (Vanilla single-holder rule)");
        }

        // 2. Outlined codegen with positioned context change + ScoreHolder.Selected
        IrPack outlinedPack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("points")
                .dummyObjective("out")
                .function("codex:outlined_selected", """
                        execute positioned 50 64 0 if score @p points matches 99 run scoreboard players set #far_hit out 1
                        """)
                .build();
        ResourceId fnOut = ResourceId.parse("codex:outlined_selected");
        LoweredFunction lfOut = new SemanticToCfgLowerer(true, true, true).lower(outlinedPack.function(fnOut), outlinedPack);
        McfBytecodeCompiler.CompiledArtifact outArt = new McfBytecodeCompiler(RuntimeAbiSpec.forMock(), 300)
                .compileOutlined(lfOut, null);
        HiddenClassLoader.verifyBytecode(outArt.bytecode());
        MethodHandle outMh = HiddenClassLoader.defineHidden(
                outArt.bytecode(), outArt.constPool(), outArt.entryMethodName(),
                RuntimeAbiSpec.forMock().plainMethodType()).entryHandle();

        MockWorld outW = new MockWorld();
        MockEntity outExec = setupSelectedScoreWorld(outW, 0, 7, 99);
        outMh.invoke(new JitExecState(), outW, outExec, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld");
        assertEquals(1, outW.getScore("#far_hit", "out"),
                "Outlined region with positioned + @p score read must pass updated x/y/z/executor to hasSelectedScore/getSelectedScore");

        // 3. MacroHolder must fail-fast if it ever reaches direct scalar score read (never silently alias @s!)
        ScoreSlot macroSlot = new ScoreSlot(new ScoreHolder.MacroHolder("who"), "points", false);
        IrFunction badMacroHasFn = new IrFunction(
                ResourceId.parse("codex:macro_scalar_has"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("who", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.If(
                        Expr.scoreMatches(macroSlot, ScoreRange.exact(7)),
                        Region.of(new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#bad", "out")), Expr.Const.ofInt(1), false, 1)),
                        Region.EMPTY,
                        false, 1)),
                ConstPool.EMPTY);
        IrFunction badMacroReadFn = new IrFunction(
                ResourceId.parse("codex:macro_scalar_read"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("who", MacroParamSchema.MacroParamType.STRING)),
                Region.of(new IrOp.WriteState(
                        new StateLoc.Score(ScoreSlot.dummyNamed("#bad", "out")),
                        new Expr.Load(new StateLoc.Score(macroSlot), ValueType.INT),
                        false, 1)),
                ConstPool.EMPTY);
        IrPack badPack = IrPack.builder()
                .dummyObjective("points")
                .dummyObjective("out")
                .addFunction(badMacroHasFn)
                .addFunction(badMacroReadFn)
                .build();
        LoweredFunction badHasLf = new SemanticToCfgLowerer(false).lower(badMacroHasFn, badPack);
        LoweredFunction badReadLf = new SemanticToCfgLowerer(false).lower(badMacroReadFn, badPack);
        assertThrows(UnsupportedOperationException.class,
                () -> new McfBytecodeCompiler(RuntimeAbiSpec.forMock()).compileLowered(badHasLf, null),
                "MacroHolder reaching direct emitHasScoreSlot must throw UnsupportedOperationException");
        assertThrows(UnsupportedOperationException.class,
                () -> new McfBytecodeCompiler(RuntimeAbiSpec.forMock()).compileLowered(badReadLf, null),
                "MacroHolder reaching direct emitReadScoreSlot must throw UnsupportedOperationException");
    }

    private static MockEntity setupSelectedScoreWorld(MockWorld world, int execPts, int nearPts, int farPts) {
        MockEntity exec = world.spawnEntity("minecraft:armor_stand", "Exec", 0, 64, 0);
        world.spawnEntity("minecraft:player", "NearPlayer", 2, 64, 0);
        world.spawnEntity("minecraft:player", "FarPlayer", 50, 64, 0);
        world.setScore("Exec", "points", execPts);
        world.setScore("NearPlayer", "points", nearPts);
        world.setScore("FarPlayer", "points", farPts);
        world.setScore("#seven", "points", 7);
        return exec;
    }

    // ---- A-P1-09: Throwing ReturnInst (div/mod by zero & throwing query) flushes promoted scores ----

    @Test
    void aP1_09_throwingDivAndModReturnInstFlushPromotedScoresInDirectAndOutlinedCodegen() throws Throwable {
        RuntimeAbiSpec abi = RuntimeAbiSpec.forMock();
        StateLoc.Score pLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#p", "s"));
        StateLoc.Score zeroLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#zero", "s"));

        // 1. Both #p and #zero are promoted (ZERO external calls in ReturnInst — ONLY FLOOR_DIV by promoted #zero!)
        IrFunction divFn = new IrFunction(
                ResourceId.parse("codex:ret_div_zero"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(pLoc, Expr.Const.ofInt(40), false, 1),
                        new IrOp.WriteState(pLoc, new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(pLoc, ValueType.INT), Expr.Const.ofInt(2), ValueType.INT), false, 2),
                        new IrOp.WriteState(zeroLoc, Expr.Const.ofInt(0), false, 3),
                        new IrOp.WriteState(zeroLoc, new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(zeroLoc, ValueType.INT), Expr.Const.ofInt(0), ValueType.INT), false, 4),
                        new IrOp.Return(
                                new Expr.Binary(Expr.BinaryOp.FLOOR_DIV,
                                        Expr.Const.ofInt(1),
                                        new Expr.Load(zeroLoc, ValueType.INT),
                                        ValueType.INT),
                                false, false, 5)
                ),
                ConstPool.EMPTY);

        // 2. Constant-zero FLOOR_MOD in ReturnInst after writing promoted #p
        IrFunction modConstZeroFn = new IrFunction(
                ResourceId.parse("codex:ret_mod_const_zero"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(pLoc, Expr.Const.ofInt(50), false, 1),
                        new IrOp.WriteState(pLoc, new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(pLoc, ValueType.INT), Expr.Const.ofInt(5), ValueType.INT), false, 2),
                        new IrOp.Return(
                                new Expr.Binary(Expr.BinaryOp.FLOOR_MOD,
                                        Expr.Const.ofInt(7),
                                        Expr.Const.ofInt(0),
                                        ValueType.INT),
                                false, false, 3)
                ),
                ConstPool.EMPTY);

        // 3. Multi-region outlined function: promoted #p written in an earlier region, throwing ReturnInst in a later region
        List<IrOp> multiOps = new ArrayList<>();
        multiOps.add(new IrOp.WriteState(pLoc, Expr.Const.ofInt(70), false, 1));
        multiOps.add(new IrOp.WriteState(pLoc, new Expr.Binary(Expr.BinaryOp.ADD,
                new Expr.Load(pLoc, ValueType.INT), Expr.Const.ofInt(7), ValueType.INT), false, 2));
        for (int i = 0; i < 40; i++) {
            StateLoc.Score pad = new StateLoc.Score(ScoreSlot.dummyNamed("#pad" + i, "s"));
            multiOps.add(new IrOp.WriteState(pad, Expr.Const.ofInt(i), false, i + 3));
        }
        multiOps.add(new IrOp.Return(
                new Expr.Binary(Expr.BinaryOp.FLOOR_DIV,
                        Expr.Const.ofInt(1),
                        new Expr.Load(zeroLoc, ValueType.INT),
                        ValueType.INT),
                false, false, 60));
        IrFunction multiRegionFn = new IrFunction(
                ResourceId.parse("codex:ret_div_zero_multi_region"),
                FunctionKind.PLAIN,
                List.of(),
                new Region(multiOps),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(divFn)
                .addFunction(modConstZeroFn)
                .addFunction(multiRegionFn)
                .build();

        // Check divFn (direct + outlined)
        LoweredFunction divLf = new SemanticToCfgLowerer(true).lower(divFn, pack);
        assertTrue(divLf.promotedIndexOf(pLoc.slot()) >= 0, "#p must be promoted to a register");
        assertTrue(divLf.promotedIndexOf(zeroLoc.slot()) >= 0, "#zero must be promoted to a register");

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(abi);
        for (McfBytecodeCompiler.CompiledArtifact art : List.of(
                compiler.compileLowered(divLf, null),
                compiler.compileOutlined(divLf, null))) {
            HiddenClassLoader.verifyBytecode(art.bytecode());
            MethodHandle mh = HiddenClassLoader.defineHidden(
                    art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();

            MockWorld w = new MockWorld();
            w.setScore("#p", "s", 0);
            w.setScore("#zero", "s", 0);
            JitExecState st = new JitExecState();
            assertThrows(ArithmeticException.class,
                    () -> mh.invoke(st, w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld"));
            assertEquals(42, w.getScore("#p", "s"),
                    "Promoted score #p=42 MUST be flushed to MockWorld before ReturnInst div-by-zero propagates");
            assertFalse(st.hasReturned, "Throwing ReturnInst must not leave state.hasReturned=true");
        }

        // Check modConstZeroFn (direct + outlined)
        LoweredFunction modLf = new SemanticToCfgLowerer(true).lower(modConstZeroFn, pack);
        assertTrue(modLf.promotedIndexOf(pLoc.slot()) >= 0, "#p must be promoted to a register");
        for (McfBytecodeCompiler.CompiledArtifact art : List.of(
                compiler.compileLowered(modLf, null),
                compiler.compileOutlined(modLf, null))) {
            HiddenClassLoader.verifyBytecode(art.bytecode());
            MethodHandle mh = HiddenClassLoader.defineHidden(
                    art.bytecode(), art.constPool(), art.entryMethodName(), abi.plainMethodType()).entryHandle();

            MockWorld w = new MockWorld();
            w.setScore("#p", "s", 0);
            assertThrows(ArithmeticException.class,
                    () -> mh.invoke(new JitExecState(), w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld"));
            assertEquals(55, w.getScore("#p", "s"),
                    "Promoted score #p=55 MUST be flushed before ReturnInst mod-by-const-zero propagates");
        }

        // Check multi-region outlined function with small split budget so #p write and ReturnInst span different regions
        LoweredFunction multiLf = new SemanticToCfgLowerer(true).lower(multiRegionFn, pack);
        assertTrue(multiLf.promotedIndexOf(pLoc.slot()) >= 0, "#p must be promoted in multi-region function");
        McfBytecodeCompiler.CompiledArtifact multiArt = new McfBytecodeCompiler(abi, 450).compileOutlined(multiLf, null);
        assertTrue(multiArt.methodCount() >= 3, "Multi-region function should split into multiple region methods");
        HiddenClassLoader.verifyBytecode(multiArt.bytecode());
        MethodHandle multiMh = HiddenClassLoader.defineHidden(
                multiArt.bytecode(), multiArt.constPool(), multiArt.entryMethodName(), abi.plainMethodType()).entryHandle();

        MockWorld mw = new MockWorld();
        mw.setScore("#p", "s", 0);
        mw.setScore("#zero", "s", 0);
        assertThrows(ArithmeticException.class,
                () -> multiMh.invoke(new JitExecState(), mw, null, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld"));
        assertEquals(77, mw.getScore("#p", "s"),
                "Promoted score #p=77 written in earlier region MUST flush when later region's ReturnInst throws");
    }

    @Test
    void aP1_09_throwingQueryInReturnInstFlushesPromotedScoresInDirectAndOutlinedCodegen() throws Throwable {
        OpDesc throwingQueryOp = OpDesc.builder("test.throwing_ret_query", "throwingIntQuery")
                .category(OpDesc.OpCategory.QUERY)
                .returnType(ValueType.INT)
                .needsState(true).needsLevel(true)
                .countsQuota(false).producesResult(false)
                .effect(EffectSummary.PURE)
                .build();

        RuntimeAbiSpec throwAbi = new RuntimeAbiSpec(
                Type.getInternalName(ThrowingReturnQueryBridge.class),
                Type.getInternalName(JitExecState.class),
                Type.getInternalName(MockWorld.class),
                Type.getInternalName(MockEntity.class),
                Type.getInternalName(NbtValue.class),
                MockWorld.class,
                MockEntity.class
        ).withDomainOwnerClasses(Map.of(
                BridgeDomain.SCORE, MockRuntimeOps.class,
                BridgeDomain.SELECTOR, MockRuntimeOps.class,
                BridgeDomain.ENTITY, MockRuntimeOps.class,
                BridgeDomain.BLOCK, MockRuntimeOps.class,
                BridgeDomain.NBT, MockRuntimeOps.class,
                BridgeDomain.COMMAND, MockRuntimeOps.class,
                BridgeDomain.PREDICATE, MockRuntimeOps.class
        ));

        StateLoc.Score pLoc = new StateLoc.Score(ScoreSlot.dummyNamed("#p", "s"));
        IrFunction fn = new IrFunction(
                ResourceId.parse("codex:ret_query_throw"),
                FunctionKind.PLAIN,
                List.of(),
                Region.of(
                        new IrOp.WriteState(pLoc, Expr.Const.ofInt(100), false, 1),
                        new IrOp.WriteState(pLoc, new Expr.Binary(Expr.BinaryOp.ADD,
                                new Expr.Load(pLoc, ValueType.INT), Expr.Const.ofInt(23), ValueType.INT), false, 2),
                        new IrOp.Return(new Expr.Query(throwingQueryOp, List.of()), false, false, 3)
                ),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();
        LoweredFunction lowered = new SemanticToCfgLowerer(true).lower(fn, pack);
        assertEquals(1, lowered.promotedSlots().size(), "#p must be promoted to a register");

        McfBytecodeCompiler compiler = new McfBytecodeCompiler(throwAbi);
        for (McfBytecodeCompiler.CompiledArtifact art : List.of(
                compiler.compileLowered(lowered, null),
                compiler.compileOutlined(lowered, null))) {
            HiddenClassLoader.verifyBytecode(art.bytecode());
            MethodHandle mh = HiddenClassLoader.defineHidden(
                    art.bytecode(), art.constPool(), art.entryMethodName(), throwAbi.plainMethodType()).entryHandle();

            MockWorld w = new MockWorld();
            w.setScore("#p", "s", 0);
            JitExecState st = new JitExecState();
            IllegalStateException ex = assertThrows(IllegalStateException.class,
                    () -> mh.invoke(st, w, null, 0.0, 64.0, 0.0, 0f, 0f, 0, "minecraft:overworld"));
            assertEquals("return query boom", ex.getMessage());
            assertEquals(123, w.getScore("#p", "s"),
                    "Promoted score #p=123 MUST be flushed when ReturnInst query throws");
            assertFalse(st.hasReturned, "Throwing ReturnInst query must not leave state.hasReturned=true");
        }
    }
}
