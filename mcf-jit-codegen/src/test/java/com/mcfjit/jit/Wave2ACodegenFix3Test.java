package com.mcfjit.jit;

import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Wave 2A (Fundamental Fix #3) codegen regression tests:
 * <ol>
 *   <li>Pre-split {@code Mem2RegAndDsePass} in {@code McfBytecodeCompiler.compileSplitFunction}
 *       passes {@code lowerer.isStrictQuota()}, preserving {@code countsQuota == true} writes
 *       across quota bailouts (P0-5 / Lead B).</li>
 *   <li>{@code WriteState(EntityField, Expr.Load(promotedScore))} flushes the promoted score
 *       before calling runtime {@code evalExpr}, observing the newly written value.</li>
 * </ol>
 */
class Wave2ACodegenFix3Test {

    @Test
    void preSplitDseHonorsStrictQuotaAndMatchesVanillaOnMidFunctionBailout() {
        ScoreSlot phaseSlot = ScoreSlot.dummyNamed("#phase", "q");
        List<IrOp> ops = new ArrayList<>();
        // Op 0: #phase = 1 (will be overwritten at Op 66!)
        ops.add(new IrOp.WriteState(new StateLoc.Score(phaseSlot), Expr.Const.ofInt(1), true, 1));
        // Ops 1..65: 65 distinct countsQuota=true commands (> 64 threshold triggering pre-split DSE!)
        for (int i = 1; i <= 65; i++) {
            ScoreSlot step = ScoreSlot.dummyNamed("#step" + i, "q");
            ops.add(new IrOp.WriteState(new StateLoc.Score(step), Expr.Const.ofInt(i * 10), true, i + 1));
        }
        // Op 66: overwrite #phase = 99
        ops.add(new IrOp.WriteState(new StateLoc.Score(phaseSlot), Expr.Const.ofInt(99), true, 67));

        ResourceId fnId = ResourceId.parse("w2a:big_strict_quota");
        IrFunction fn = new IrFunction(fnId, FunctionKind.PLAIN, List.of(), new Region(ops), ConstPool.EMPTY);
        IrPack pack = IrPack.builder().dummyObjective("q").addFunction(fn).build();

        // Force small splitBudgetBytes so compileSplitFunction runs pre-split Mem2RegAndDsePass!
        try (TieredJitEngine jit = new TieredJitEngine(
                pack, MockRuntimeOps.abiSpec(), IrPassPipeline.structuralOnly(), true,
                600, 1, true, TieredJitEngine.DEFAULT_ASYNC_COMPILE_OP_THRESHOLD, true)) {
            jit.compileNow(fnId);
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

            for (int quota : new int[]{1, 3, 5, 40, 70}) {
                MockWorld refWorld = new MockWorld();
                MockEntity refExec = refWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
                MockWorld jitWorld = refWorld.deepCopy();
                MockEntity jitExec = jitWorld.allEntities().get(0);

                new VanillaReferenceInterpreter(pack).execute(
                        fnId, refWorld, refExec, 0, 64, 0, 0, 0,
                        new VanillaReferenceInterpreter.ExecConfig(quota, 65536));

                JitExecState st = new JitExecState();
                st.reset(quota, 65536, true);
                jit.execute(fnId, st, jitWorld, jitExec, 0, 64, 0, 0, 0);

                refWorld.assertEquivalentTo(jitWorld);
                if (quota == 3) {
                    assertEquals(1, jitWorld.getScore("#phase", "q"),
                            "Op 0 (#phase=1) MUST survive pre-split DSE under strictQuota=true");
                    assertEquals(20, jitWorld.getScore("#step2", "q"));
                    assertFalse(jitWorld.hasScore("#step3", "q"),
                            "Op 3 MUST NOT execute when quota=3 (zero quota drift!)");
                }
            }
        }
    }

    @Test
    void writeEntityFieldReadsFreshlyUpdatedPromotedScoreAfterSlotFlush() {
        ScoreSlot hpSlot = ScoreSlot.dummyNamed("#hp", "s");
        StateLoc.Score hpLoc = new StateLoc.Score(hpSlot);
        StateLoc.EntityField selfHealth = new StateLoc.EntityField(EntityRef.SELF, EntityFieldId.HEALTH);

        ResourceId fnId = ResourceId.parse("w2a:ef_reads_promoted");
        IrFunction fn = new IrFunction(
                fnId, FunctionKind.PLAIN, List.of(),
                Region.of(
                        new IrOp.WriteState(hpLoc, Expr.Const.ofInt(10), true, 1),
                        new IrOp.WriteState(hpLoc, Expr.add(new Expr.Load(hpLoc, ValueType.INT), Expr.Const.ofInt(7), ValueType.INT), true, 2),
                        new IrOp.WriteState(selfHealth, new Expr.Load(hpLoc, ValueType.INT), true, 3)
                ),
                ConstPool.EMPTY
        );
        IrPack pack = IrPack.builder().dummyObjective("s").addFunction(fn).build();

        try (TieredJitEngine jit = new TieredJitEngine(pack, MockRuntimeOps.abiSpec(),
                IrPassPipeline.structuralOnly(), true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true)) {
            jit.compileNow(fnId);
            assertEquals(1, jit.compiledArtifact(fnId).lowered().promotedSlots().size(),
                    "#hp must actually be promoted into a JVM local register for this flush test");
            HiddenClassLoader.verifyBytecode(jit.compiledArtifact(fnId).bytecode());

            MockWorld world = new MockWorld();
            MockEntity mob = world.spawnEntity("minecraft:zombie", "Z", 0, 64, 0);
            world.setScore("#hp", "s", 1);

            JitExecState st = new JitExecState();
            st.reset(65536, 65536, false);
            jit.execute(fnId, st, world, mob, 0, 64, 0, 0, 0);

            assertEquals(17, world.getScore("#hp", "s"));
            assertEquals(17.0, mob.readFieldNumeric(EntityFieldId.HEALTH), 1e-6,
                    "WriteState(EntityField) runtime evalExpr MUST observe flushed promoted score 17, not stale 1!");
        }
    }
}
