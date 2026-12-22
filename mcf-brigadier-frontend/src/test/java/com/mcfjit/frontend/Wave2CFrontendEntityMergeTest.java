package com.mcfjit.frontend;

import com.mcfjit.frontend.lift.BrigadierToIrLifter;
import com.mcfjit.frontend.lift.BrigadierToIrLifter.LiftOptions;
import com.mcfjit.frontend.packrat.BrigadierIncrementalMacroEngine;
import com.mcfjit.frontend.packrat.TestPackratArgumentBindings;
import com.mcfjit.frontend.packrat.fusion.SpineStageExtractor.ExtractedSpine;
import com.mcfjit.ir.model.*;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2C frontend regression tests for P1-10 ({@code data merge entity} inside {@code execute store} /
 * {@code return run}) and P0-4 ({@code $tp $(target)} macro entity lifting).
 */
final class Wave2CFrontendEntityMergeTest {

    private TestBrigadierFixture fx;
    private BrigadierToIrLifter lifter;

    @BeforeEach
    void setUp() {
        fx = new TestBrigadierFixture();
        lifter = new BrigadierToIrLifter();
    }

    @Test
    void p1_10_multiFieldEntityMergeDecomposesNormallyButStaysSingleAtomicMergeInsideExecuteStoreOrReturnRun()
            throws CommandSyntaxException {
        // 1. Plain multi-field merge (NOT inside execute store): decomposes into fast WriteState(EntityField) ops!
        String plainCmd = "data merge entity @s {NoGravity:1b,Silent:1b}";
        Region plainReg = lifter.liftPlainCommand(fx.parsePlain(plainCmd), null, plainCmd,
                1, fx.unpacker, LiftOptions.DEFAULT);
        long plainWrites = plainReg.ops().stream()
                .filter(op -> op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.EntityField)
                .count();
        assertEquals(2, plainWrites,
                "Plain multi-field data merge entity must decompose into 2 fast WriteState(EntityField) ops");

        // 2. Inside `execute store`: multi-field merge MUST remain a single OpRegistry.ENTITY_DATA_MODIFY(MERGE)!
        String storeCmd = "execute store success score #r obj run data merge entity @s {NoGravity:1b,Silent:1b}";
        Region storeReg = lifter.liftPlainCommand(fx.parsePlain(storeCmd), null, storeCmd,
                2, fx.unpacker, LiftOptions.DEFAULT);
        assertEquals(1, storeReg.ops().size());
        IrOp.CaptureResult cr = assertInstanceOf(IrOp.CaptureResult.class, storeReg.ops().get(0));
        assertEquals(1, cr.body().ops().size(),
                "Multi-field data merge entity inside execute store must emit a SINGLE atomic op (one StoreCommit)");
        IrOp.Intrinsic mergeIntr = assertInstanceOf(IrOp.Intrinsic.class, cr.body().ops().get(0));
        assertEquals(OpRegistry.ENTITY_DATA_MODIFY, mergeIntr.desc());

        // 3. Inside `return run`: multi-field merge MUST also remain a single OpRegistry.ENTITY_DATA_MODIFY(MERGE)!
        String retCmd = "return run data merge entity @s {NoGravity:1b,Silent:1b}";
        Region retReg = lifter.liftPlainCommand(fx.parsePlain(retCmd), null, retCmd,
                3, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.Return ret = assertInstanceOf(IrOp.Return.class, retReg.ops().get(0));
        assertEquals(1, ret.runBody().ops().size());
        IrOp.Intrinsic retMerge = assertInstanceOf(IrOp.Intrinsic.class, ret.runBody().ops().get(0));
        assertEquals(OpRegistry.ENTITY_DATA_MODIFY, retMerge.desc());

        // 4. Single-field `data modify entity @s NoGravity set value 1b` inside `execute store`
        //    STILL lifts to fast WriteState(EntityField) (which now returns accurate boolean changed)!
        String singleCmd = "execute store success score #r obj run data modify entity @s NoGravity set value 1b";
        Region singleReg = lifter.liftPlainCommand(fx.parsePlain(singleCmd), null, singleCmd,
                4, fx.unpacker, LiftOptions.DEFAULT);
        IrOp.CaptureResult singleCr = assertInstanceOf(IrOp.CaptureResult.class, singleReg.ops().get(0));
        IrOp.WriteState singleWs = assertInstanceOf(IrOp.WriteState.class, singleCr.body().ops().get(0));
        assertEquals(new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.NO_GRAVITY), singleWs.target());
    }

    @Test
    void p0_4_macroTeleportLiftsToEntityTeleportWithMacroContextEnabled() {
        assertTrue(OpRegistry.ENTITY_TELEPORT.needsMacroContext(),
                "OpRegistry.ENTITY_TELEPORT must declare needsMacroContext(true)");

        TestBrigadierFixture.TestSource src = new TestBrigadierFixture.TestSource("compile", new java.util.ArrayList<>());
        BrigadierIncrementalMacroEngine<TestBrigadierFixture.TestSource> engine = BrigadierIncrementalMacroEngine.create(
                fx.dispatcher, TestPackratArgumentBindings.createFixtureRegistry(fx), fx.unpacker);
        ExtractedSpine<TestBrigadierFixture.TestSource> extracted = TestPackratArgumentBindings.extractSampleSpine(
                engine, "tp $(target) 10 70 20", Map.of("target", "@s"), src, 0);
        BrigadierToIrLifter.LiftedSpineIr lifted = lifter.liftExtractedSpine(
                ResourceId.of("wave2c", "tp_macro"), extracted, 1, fx.unpacker, LiftOptions.DEFAULT);
        assertNotNull(lifted);
        Region reg = lifted.irFunction().body();
        assertEquals(1, reg.ops().size());
        IrOp.Intrinsic tp = assertInstanceOf(IrOp.Intrinsic.class, reg.ops().get(0));
        assertEquals(OpRegistry.ENTITY_TELEPORT, tp.desc());
        Expr.Const targetArg = assertInstanceOf(Expr.Const.class, tp.args().get(0));
        assertEquals(new EntityRef.MacroEntity("__hole_0"), targetArg.value());
    }
}
