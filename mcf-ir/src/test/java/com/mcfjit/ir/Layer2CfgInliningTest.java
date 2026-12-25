package com.mcfjit.ir;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.lower.BasicBlock;
import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.LoweredInst;
import com.mcfjit.ir.lower.PromotedSlotAnalyzer;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.verify.IrVerifier;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies Layer-2 lowering-time CFG inlining, unified promoted slot analysis,
 * multi-target {@code #tag} devirtualization, {@code CALL_FUNCTION_PRED} lowering,
 * pure {@code STRUCTURED_MACRO} inlining, and soundness guards.
 */
class Layer2CfgInliningTest {

    private static List<LoweredInst> allInsts(LoweredFunction lf) {
        List<LoweredInst> out = new ArrayList<>();
        for (BasicBlock bb : lf.blocks()) {
            out.addAll(bb.instructions());
        }
        return out;
    }

    @Test
    void unifiedPromotedSlotsAndDirectInliningAcrossCaptureReturnRunAndDirtyCtx() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2:helper", """
                        execute positioned ~5 ~0 ~0 run scoreboard players add #acc s 10
                        execute if score #acc s matches 20.. run return 77
                        """)
                .function("l2:caller", """
                        scoreboard players set #acc s 10
                        execute store result score #out s run function l2:helper
                        scoreboard players add #acc s 1
                        """)
                .build();

        ResourceId callerId = ResourceId.parse("l2:caller");
        IrFunction caller = pack.function(callerId);

        // Unified PromotedSlotAnalyzer promotes #acc across caller + inlined helper (weight >= 3)
        List<ScoreSlot> promoted = PromotedSlotAnalyzer.analyzePromotableSlots(caller, pack, true);
        assertTrue(promoted.contains(ScoreSlot.dummyNamed("#acc", "s")),
                "Unified PromotedSlotAnalyzer must promote #acc shared across caller and inlined helper");

        // With Layer-2 CFG inlining enabled + Layer-2 SSA opt: zero CallInst remains and CFG verifies cleanly!
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        LoweredFunction lf = lowerer.lower(caller, pack);
        IrVerifier.assertValid(lf);

        List<LoweredInst> insts = allInsts(lf);
        assertTrue(insts.stream().noneMatch(i -> i instanceof LoweredInst.CallInst),
                "Helper with dirty Ctx + CaptureResult + conditional Return must inline with zero CallInst");
        assertTrue(lf.promotedSlots().stream().anyMatch(p -> p.slot().equals(ScoreSlot.dummyNamed("#acc", "s"))),
                "#acc must stay promoted across the inlined callee without call boundary flush/load");

        // strictQuota == true MUST disable Layer-2 CFG inlining (preserves CallInst)
        LoweredFunction strictLf = lowerer.withStrictQuota(true).lower(caller, pack);
        IrVerifier.assertValid(strictLf);
        assertTrue(allInsts(strictLf).stream().anyMatch(i -> i instanceof LoweredInst.CallInst),
                "strictQuota=true must keep CallInst and disable Layer-2 CFG inlining");
    }

    @Test
    void unifiedPromotedSlotAnalyzerRespectsInlinedCalleeEntityAliasing() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2:alias_callee", """
                        scoreboard players add @s s 1
                        """)
                .function("l2:alias_caller", """
                        scoreboard players set Alice s 1
                        scoreboard players add Alice s 2
                        function l2:alias_callee
                        scoreboard players add Alice s 3
                        """)
                .build();

        IrFunction caller = pack.function(ResourceId.parse("l2:alias_caller"));
        List<ScoreSlot> withoutInline = PromotedSlotAnalyzer.analyzePromotableSlots(caller, pack, false);
        assertTrue(withoutInline.contains(ScoreSlot.dummyNamed("Alice", "s")));

        List<ScoreSlot> withInline = PromotedSlotAnalyzer.analyzePromotableSlots(caller, pack, true);
        assertFalse(withInline.contains(ScoreSlot.dummyNamed("Alice", "s")),
                "Inlined callee touching @s on objective s must block promoting player-nameable Alice");
    }

    @Test
    void multiTargetTagAndFunctionPredicateLowerDirectlyIntoCfg() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2:t1", """
                        scoreboard players add #v s 1
                        return 10
                        """)
                .function("l2:t2", """
                        scoreboard players add #v s 2
                        """)
                .function("l2:t3", """
                        scoreboard players add #v s 4
                        return 20
                        """)
                .functionTag("l2:all", "l2:t1", "l2:t2", "l2:t3")
                .function("l2:driver", """
                        execute store result score #sum s run function #l2:all
                        execute if function #l2:all run scoreboard players set #matched s 1
                        """)
                .build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        LoweredFunction lf = lowerer.lower(pack.function(ResourceId.parse("l2:driver")), pack);
        IrVerifier.assertValid(lf);

        List<LoweredInst> insts = allInsts(lf);
        assertTrue(insts.stream().noneMatch(i -> i instanceof LoweredInst.CallInst),
                "Multi-target plain #tag and execute if function #tag must inline completely");
        assertTrue(insts.stream().noneMatch(i -> i instanceof LoweredInst.IntrinsicInst ii
                        && ii.desc() == OpRegistry.CALL_FUNCTION_PRED),
                "execute if function #tag must lower directly without CALL_FUNCTION_PRED opaque barrier");
    }

    @Test
    void pureStructuredMacroInlinesAndConstantFoldsWhileStorageMacroStaysCallInst() {
        ResourceId macroId = ResourceId.parse("l2:add_macro");
        ResourceId callerInlineId = ResourceId.parse("l2:caller_inline");
        ResourceId callerStorageId = ResourceId.parse("l2:caller_storage");

        IrFunction pureMacro = new IrFunction(
                macroId,
                FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("delta", MacroParamSchema.MacroParamType.INT)),
                Region.of(
                        new IrOp.WriteState(
                                new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")),
                                new Expr.Binary(
                                        Expr.BinaryOp.ADD,
                                        new Expr.Load(new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), ValueType.INT),
                                        new Expr.MacroArg("delta", ValueType.INT),
                                        ValueType.INT),
                                true, 1),
                        new IrOp.Return(new Expr.MacroArg("delta", ValueType.INT), false, false, Region.EMPTY, 2)
                ),
                ConstPool.EMPTY
        );

        IrFunction callerInline = new IrFunction(
                callerInlineId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), Expr.Const.ofInt(5), true, 1),
                        new IrOp.Call(
                                new Callee.ParamMacro(macroId, List.of("delta"), null, null, null, null),
                                List.of(Expr.Const.ofInt(7)), 0, 2)
                ),
                ConstPool.EMPTY
        );

        IrFunction callerStorage = new IrFunction(
                callerStorageId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(
                                new Callee.ParamMacro(macroId, List.of(), ResourceId.parse("l2:data"),
                                        CompiledPath.parse("args"), null, null),
                                List.of(), 0, 1)
                ),
                ConstPool.EMPTY
        );

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(pureMacro)
                .addFunction(callerInline)
                .addFunction(callerStorage)
                .build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);

        LoweredFunction inlinedLf = lowerer.lower(callerInline, pack);
        IrVerifier.assertValid(inlinedLf);
        assertTrue(allInsts(inlinedLf).stream().noneMatch(i -> i instanceof LoweredInst.CallInst),
                "Pure inline-arg STRUCTURED_MACRO must inline directly into Layer-2 CFG");

        LoweredFunction storageLf = lowerer.lower(callerStorage, pack);
        IrVerifier.assertValid(storageLf);
        assertTrue(allInsts(storageLf).stream().anyMatch(i -> i instanceof LoweredInst.CallInst),
                "Storage-sourced ParamMacro must NOT inline and must remain CallInst");
    }

    @Test
    void nonBarrierVanillaCmdInlinesWithExplicitReturnCheckWhileOpaqueBarrierStaysIsolated() {
        ResourceId safeCalleeId = ResourceId.parse("l2:safe_cmd");
        ResourceId opaqueCalleeId = ResourceId.parse("l2:opaque_cmd");
        ResourceId callerId = ResourceId.parse("l2:caller_cmds");

        OpDesc nonBarrierCmd = OpDesc.builder("test.safe_vanilla_cmd", "invokeVanillaAction")
                .category(OpDesc.OpCategory.ACTION)
                .returnType(ValueType.VOID)
                .argKinds(OpDesc.ArgKind.CONST_OBJ)
                .needsState(true).needsLevel(true)
                .effect(EffectSummary.PURE)
                .build();
        // Use real VANILLA_ACTION_CMD with non-opaque derived effect via custom safe payload?
        // OpRegistry.VANILLA_ACTION_CMD checks payload -> fallback OPAQUE_BARRIER when payload isn't EffectfulPayload;
        // verify both: an opaque callee (OPAQUE_ACTION) is NOT inlined, while non-barrier callee IS inlined!
        IrFunction safeCallee = new IrFunction(
                safeCalleeId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Intrinsic(nonBarrierCmd, List.of(Expr.Const.ofString("noop")), -1, 1),
                        new IrOp.Return(Expr.Const.ofInt(3), false, false, Region.EMPTY, 2)
                ),
                ConstPool.EMPTY
        );
        IrFunction opaqueCallee = new IrFunction(
                opaqueCalleeId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION, List.of(Expr.Const.ofString("unknown_mod_cmd")), -1, 1)),
                ConstPool.EMPTY
        );
        IrFunction caller = new IrFunction(
                callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.Call(new Callee.Direct(safeCalleeId), List.of(), 0, 1),
                        new IrOp.Call(new Callee.Direct(opaqueCalleeId), List.of(), 1, 2)
                ),
                ConstPool.EMPTY
        );

        IrPack pack = IrPack.builder()
                .addFunction(safeCallee)
                .addFunction(opaqueCallee)
                .addFunction(caller)
                .build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        LoweredFunction lf = lowerer.lower(caller, pack);
        IrVerifier.assertValid(lf);

        List<LoweredInst.CallInst> calls = allInsts(lf).stream()
                .filter(i -> i instanceof LoweredInst.CallInst)
                .map(i -> (LoweredInst.CallInst) i)
                .toList();
        assertEquals(1, calls.size(), "Safe callee must inline while direct OPAQUE_ACTION callee stays isolated");
        assertEquals(new Callee.Direct(opaqueCalleeId), calls.get(0).target());
    }

    @Test
    void calleeMaySetReturnDistinguishesPureReturningTagMacroAndMissingTargets() {
        ResourceId pureId = ResourceId.parse("l2r:pure");
        ResourceId retId = ResourceId.parse("l2r:ret");
        ResourceId opaqueId = ResourceId.parse("l2r:opaque");
        ResourceId macroId = ResourceId.parse("l2r:macro");
        ResourceId missingId = ResourceId.parse("l2r:missing");
        ResourceId callerId = ResourceId.parse("l2r:caller");

        IrFunction pureFn = new IrFunction(pureId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.WriteState(
                        new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), Expr.Const.ofInt(1), true, 1)),
                ConstPool.EMPTY);
        IrFunction retFn = new IrFunction(retId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Return(Expr.Const.ofInt(5), false, false, Region.EMPTY, 1)),
                ConstPool.EMPTY);
        IrFunction opaqueFn = new IrFunction(opaqueId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION, List.of(Expr.Const.ofString("modcmd")), -1, 1)),
                ConstPool.EMPTY);
        IrFunction macroFn = new IrFunction(macroId, FunctionKind.STRUCTURED_MACRO,
                List.of(new MacroParamSchema("a", MacroParamSchema.MacroParamType.INT)),
                Region.of(new IrOp.WriteState(
                        new StateLoc.Score(ScoreSlot.dummyNamed("#x", "s")), new Expr.MacroArg("a", ValueType.INT), true, 1)),
                ConstPool.EMPTY);
        IrFunction callerFn = new IrFunction(callerId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(ScoreSlot.dummyNamed("#r", "s")),
                                NumericType.INT, 1.0,
                                Region.of(new IrOp.Call(new Callee.Direct(pureId), List.of(), 0, 1)), 1),
                        new IrOp.CaptureResult(StoreMode.RESULT, new StateLoc.Score(ScoreSlot.dummyNamed("#r2", "s")),
                                NumericType.INT, 1.0,
                                Region.of(new IrOp.Call(new Callee.Direct(retId), List.of(), 1, 2)), 2)
                ),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder()
                .dummyObjective("s")
                .addFunction(pureFn)
                .addFunction(retFn)
                .addFunction(opaqueFn)
                .addFunction(macroFn)
                .addFunction(callerFn)
                .addFunctionTag(ResourceId.parse("l2r:pure_tag"), List.of(pureId))
                .addFunctionTag(ResourceId.parse("l2r:mixed_tag"), List.of(pureId, retId))
                .build();

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        assertFalse(ea.calleeMaySetReturn(pureId), "Pure PLAIN callee without Return must report false");
        assertTrue(ea.calleeMaySetReturn(retId), "PLAIN callee with Return must report true");
        assertTrue(ea.calleeMaySetReturn(opaqueId), "PLAIN callee with OPAQUE_ACTION must report true");
        assertTrue(ea.calleeMaySetReturn(macroId), "Macro callee must fail closed (instantiation failure sets hasReturned)");
        assertTrue(ea.calleeMaySetReturn(missingId), "Missing callee must fail closed");
        assertFalse(ea.calleeMaySetReturn(new Callee.Tag(ResourceId.parse("l2r:pure_tag"))));
        assertTrue(ea.calleeMaySetReturn(new Callee.Tag(ResourceId.parse("l2r:mixed_tag"))));
        assertTrue(ea.calleeMaySetReturn(new Callee.Tag(ResourceId.parse("l2r:unknown_tag"))));
        assertTrue(ea.calleeMaySetReturn(new Callee.ParamMacro(macroId, List.of("a"), null, null, null, null)));

        // Lower without CFG inlining so both CallInsts remain visible: pureId gets calleeMayReturn=false & zero BranchIfCalleeReturned!
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);
        LoweredFunction lf = lowerer.lower(callerFn, pack);
        IrVerifier.assertValid(lf);
        List<LoweredInst> insts = allInsts(lf);
        List<LoweredInst.CallInst> calls = insts.stream()
                .filter(i -> i instanceof LoweredInst.CallInst)
                .map(i -> (LoweredInst.CallInst) i)
                .toList();
        assertEquals(2, calls.size());
        assertFalse(calls.get(0).calleeMayReturn(), "Pure callee CallInst must have calleeMayReturn=false");
        assertFalse(calls.get(0).captureResult(), "Pure callee CallInst must clear captureResult");
        assertTrue(calls.get(1).calleeMayReturn(), "Returning callee CallInst must have calleeMayReturn=true");
        assertEquals(1L, insts.stream().filter(i -> i instanceof LoweredInst.BranchIfCalleeReturned).count(),
                "Only the returning callee may emit BranchIfCalleeReturned");
    }

    @Test
    void bytecodeBudgetDrivenInliningInlines100OpSingleSiteAndLoopHotAndCapsOversizedCaller() {
        // 100 scoreboard sets (~2,800 B est < MAX_SINGLE_SITE_CALLEE_BYTES=3,000 B; previously > 96-op cap!)
        StringBuilder singleSiteSrc = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            singleSiteSrc.append("scoreboard players set #acc s ").append(i).append('\n');
        }
        // 80 scoreboard sets (~2,240 B est < MAX_LOOP_SINGLE_CALLER_BYTES=2,400 B; previously > 64-op loop cap!)
        StringBuilder loopHelperSrc = new StringBuilder();
        for (int i = 0; i < 80; i++) {
            loopHelperSrc.append("scoreboard players set #lacc s ").append(i).append('\n');
        }
        StringBuilder giantCallerSrc = new StringBuilder();
        for (int i = 0; i < 220; i++) {
            giantCallerSrc.append("scoreboard players add #g").append(i % 20).append(" s 1\n");
        }
        giantCallerSrc.append("function l2b:medium_helper\n");

        StringBuilder medSrc = new StringBuilder();
        for (int i = 0; i < 45; i++) {
            medSrc.append("scoreboard players add #m s 1\n");
        }

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2b:single_100", singleSiteSrc.toString())
                .function("l2b:single_caller", """
                        scoreboard players set #acc s 0
                        function l2b:single_100
                        scoreboard players add #acc s 1
                        """)
                .function("l2b:loop_80", loopHelperSrc.toString())
                .function("l2b:loop_caller", """
                        scoreboard players set #lacc s 0
                        execute as @e[tag=t] run function l2b:loop_80
                        """)
                .function("l2b:medium_helper", medSrc.toString())
                .function("l2b:giant_caller", giantCallerSrc.toString())
                .build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);

        // 1. 100-op single-site helper (previously > 96-op cap) now inlines under byte budget!
        LoweredFunction singleLf = lowerer.lower(pack.function(ResourceId.parse("l2b:single_caller")), pack);
        IrVerifier.assertValid(singleLf);
        assertTrue(allInsts(singleLf).stream().noneMatch(i -> i instanceof LoweredInst.CallInst),
                "100-op single-site helper (~2.8KB) must inline cleanly under bytecode budget");
        assertTrue(singleLf.promotedSlots().stream().anyMatch(p -> p.slot().equals(ScoreSlot.dummyNamed("#acc", "s"))),
                "PromotedSlotAnalyzer must stay aligned with bytecode-budget Layer-2 inlining");

        // 2. 80-op single-caller helper inside ForEachEntity (previously > 64-op cap) now inlines under byte budget!
        LoweredFunction loopLf = lowerer.lower(pack.function(ResourceId.parse("l2b:loop_caller")), pack);
        IrVerifier.assertValid(loopLf);
        assertTrue(allInsts(loopLf).stream().noneMatch(i -> i instanceof LoweredInst.CallInst),
                "80-op single-caller helper inside ForEachEntity (~2.2KB) must inline cleanly under bytecode budget");
        assertTrue(loopLf.promotedSlots().stream().anyMatch(p -> p.slot().equals(ScoreSlot.dummyNamed("#lacc", "s"))));

        // 3. Oversized caller (> 4500 B est) refuses to inline 45-op callee to avoid bloating past split budget!
        LoweredFunction giantLf = lowerer.lower(pack.function(ResourceId.parse("l2b:giant_caller")), pack);
        IrVerifier.assertValid(giantLf);
        assertTrue(allInsts(giantLf).stream().anyMatch(i -> i instanceof LoweredInst.CallInst),
                "Oversized caller (> MAX_COMBINED_INLINE_BYTES) must refuse medium callee inline");
    }

    @Test
    void forEachEntityGuardHoistingHandlesPureInlinedConditionalReturnAndEscapeCases() {
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2f:pure_step", """
                        scoreboard players add @s s 1
                        """)
                .function("l2f:ret_step", """
                        execute if score @s s matches 5 run return 1
                        scoreboard players add @s s 1
                        """)
                .function("l2f:pure_loop", """
                        execute as @e[tag=a] run scoreboard players add @s s 1
                        """)
                .function("l2f:inlined_call_loop", """
                        execute as @e[tag=a] at @s run function l2f:pure_step
                        """)
                .function("l2f:cond_call_loop", """
                        execute as @e[tag=a] if score #flag s matches 1 run function l2f:pure_step
                        """)
                .function("l2f:ret_call_loop", """
                        execute as @e[tag=a] run function l2f:ret_step
                        """)
                .function("l2f:nested_loop", """
                        execute as @e[tag=a] as @e[tag=b] run scoreboard players add @s s 1
                        """)
                .build();

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);

        // 1. Pure body -> hoistedQuotaPerIter == 0, batchedGuards == true, skipReturnCheck == true
        LoweredFunction pureLf = lowerer.lower(pack.function(ResourceId.parse("l2f:pure_loop")), pack);
        IrVerifier.assertValid(pureLf);
        LoweredInst.ForkLoopBegin pureBegin = allInsts(pureLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopBegin).map(i -> (LoweredInst.ForkLoopBegin) i).findFirst().orElseThrow();
        LoweredInst.ForkLoopNext pureNext = allInsts(pureLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopNext).map(i -> (LoweredInst.ForkLoopNext) i).findFirst().orElseThrow();
        assertEquals(0, pureBegin.hoistedQuotaPerIter());
        assertTrue(pureNext.batchedGuards());
        assertTrue(pureNext.skipReturnCheck());

        // 2. Leading inlined call (after pure at @s Ctx writes) -> hoistedQuotaPerIter == 1, inner QuotaCheck removed!
        LoweredFunction inlLf = lowerer.lower(pack.function(ResourceId.parse("l2f:inlined_call_loop")), pack);
        IrVerifier.assertValid(inlLf);
        LoweredInst.ForkLoopBegin inlBegin = allInsts(inlLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopBegin).map(i -> (LoweredInst.ForkLoopBegin) i).findFirst().orElseThrow();
        LoweredInst.ForkLoopNext inlNext = allInsts(inlLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopNext).map(i -> (LoweredInst.ForkLoopNext) i).findFirst().orElseThrow();
        assertEquals(1, inlBegin.hoistedQuotaPerIter(), "Single leading inlined QuotaCheck(1) must hoist to ForkLoopBegin");
        assertTrue(inlNext.batchedGuards());
        assertTrue(inlNext.skipReturnCheck());
        assertTrue(allInsts(inlLf).stream().noneMatch(i -> i instanceof LoweredInst.QuotaCheck),
                "Hoisted QuotaCheck(1) must be removed from ForEachEntity loop body");

        // 3. Conditional call inside If -> MUST NOT hoist quota (would overcharge!), but skipReturnCheck == true!
        LoweredFunction condLf = lowerer.lower(pack.function(ResourceId.parse("l2f:cond_call_loop")), pack);
        IrVerifier.assertValid(condLf);
        LoweredInst.ForkLoopBegin condBegin = allInsts(condLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopBegin).map(i -> (LoweredInst.ForkLoopBegin) i).findFirst().orElseThrow();
        LoweredInst.ForkLoopNext condNext = allInsts(condLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopNext).map(i -> (LoweredInst.ForkLoopNext) i).findFirst().orElseThrow();
        assertEquals(-1, condBegin.hoistedQuotaPerIter(), "Conditional QuotaCheck must NOT hoist");
        assertFalse(condNext.batchedGuards());
        assertTrue(condNext.skipReturnCheck());

        // 4. Returning body -> MUST NOT hoist and skipReturnCheck MUST be false (return in inlined body handled via jump,
        //    verify with non-inlined returning call as well!)
        LoweredFunction retLf = new SemanticToCfgLowerer(true, true, true, false, false, false)
                .lower(pack.function(ResourceId.parse("l2f:ret_call_loop")), pack);
        IrVerifier.assertValid(retLf);
        LoweredInst.ForkLoopBegin retBegin = allInsts(retLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopBegin).map(i -> (LoweredInst.ForkLoopBegin) i).findFirst().orElseThrow();
        LoweredInst.ForkLoopNext retNext = allInsts(retLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopNext).map(i -> (LoweredInst.ForkLoopNext) i).findFirst().orElseThrow();
        assertEquals(-1, retBegin.hoistedQuotaPerIter());
        assertFalse(retNext.batchedGuards());
        assertFalse(retNext.skipReturnCheck(), "Call to returning callee must keep ForkLoopNext return check");

        // 5. Nested ForEachEntity -> outer loop MUST NOT batch forks/quota!
        LoweredFunction nestedLf = lowerer.lower(pack.function(ResourceId.parse("l2f:nested_loop")), pack);
        IrVerifier.assertValid(nestedLf);
        List<LoweredInst.ForkLoopBegin> begins = allInsts(nestedLf).stream()
                .filter(i -> i instanceof LoweredInst.ForkLoopBegin).map(i -> (LoweredInst.ForkLoopBegin) i).toList();
        assertEquals(2, begins.size());
        assertEquals(-1, begins.get(0).hoistedQuotaPerIter(), "Outer nested ForEachEntity must NOT batch remainingForks");
        assertEquals(0, begins.get(1).hoistedQuotaPerIter(), "Inner leaf ForEachEntity may still batch remainingForks");
    }

    @Test
    void tailRecLoopCallingPureScoreboardHelperFoldsQuotaAndInlinesWithoutTrampolineBlocks() {
        IrPack raw = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("l2loop:helper", """
                        scoreboard players add #a s 1
                        scoreboard players add #b s 2
                        scoreboard players operation #acc s += #a s
                        scoreboard players operation #acc s += #b s
                        scoreboard players add #c s 3
                        scoreboard players operation #acc s += #c s
                        scoreboard players remove #c s 1
                        scoreboard players operation #acc s += #c s
                        """)
                .function("l2loop:loop", """
                        function l2loop:helper
                        scoreboard players remove #i s 1
                        execute if score #i s matches 1.. run function l2loop:loop
                        """)
                .build();

        IrPack opt = com.mcfjit.ir.pass.IrPassPipeline.structuralOnly().run(raw);
        IrFunction loopFn = opt.function(ResourceId.parse("l2loop:loop"));
        assertNotNull(loopFn);

        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, true);
        LoweredFunction lf = lowerer.lower(loopFn, opt);
        IrVerifier.assertValid(lf);

        List<LoweredInst> insts = allInsts(lf);
        assertTrue(insts.stream().noneMatch(i -> i instanceof LoweredInst.CallInst),
                "Tail-rec loop must inline pure 8-op scoreboard helper via Layer-2 CFG inlining");
        long quotaCount = insts.stream().filter(i -> i instanceof LoweredInst.QuotaCheck).count();
        assertEquals(1L, quotaCount,
                "Inlined helper inside loop header must fold into the single loop-header QuotaCheck, got: " + quotaCount);
        LoweredInst.QuotaCheck headerQc = insts.stream()
                .filter(i -> i instanceof LoweredInst.QuotaCheck)
                .map(i -> (LoweredInst.QuotaCheck) i).findFirst().orElseThrow();
        assertTrue(headerQc.weight() >= 10,
                "Folded loop-header QuotaCheck weight must include helper ops, got: " + headerQc.weight());

        // PromotedSlotAnalyzer must promote all 5 shared scoreboard slots (#i, #a, #b, #c, #acc)
        assertTrue(lf.promotedSlots().stream().anyMatch(p -> p.holderName().equals("#acc")),
                "#acc from inlined loop helper must be promoted");
        assertTrue(lf.promotedSlots().stream().anyMatch(p -> p.holderName().equals("#i")),
                "#i loop counter must be promoted");

        // The loop header block itself must contain the single folded QuotaCheck, all inlined helper writes,
        // the loop counter decrement, and the CondBranch directly in ONE straight-line basic block!
        BasicBlock headerBlock = lf.blocks().stream()
                .filter(b -> b.instructions().stream().anyMatch(i -> i instanceof LoweredInst.QuotaCheck))
                .findFirst().orElseThrow();
        long headerScoreWrites = headerBlock.instructions().stream()
                .filter(i -> i instanceof LoweredInst.WriteStateInst ws && ws.target() instanceof StateLoc.Score)
                .count();
        assertTrue(headerScoreWrites >= 8,
                "All inlined helper writes + counter update must stay directly inside loop header block, got: " + headerScoreWrites);
        assertInstanceOf(LoweredInst.CondBranch.class,
                headerBlock.instructions().get(headerBlock.instructions().size() - 1),
                "Loop header must flow directly into CondBranch without intermediate inlining trampoline blocks");
    }
}
