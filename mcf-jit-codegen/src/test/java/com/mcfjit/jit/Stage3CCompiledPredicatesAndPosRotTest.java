package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MethodHandle;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Stage 3C codegen + execution tests for {@code :mcf-jit-codegen}:
 * <ul>
 *   <li>{@link JitExecState#reusableLootCtxPool} scrub / reset / releaseAll lifecycle with {@link JitExecState.ResettableCallback}.</li>
 *   <li>Compiled bytecode verification &amp; execution of all Bucket-A native predicates via {@link PredicateBytecodeCompiler}.</li>
 *   <li>Compiled bytecode verification &amp; execution of dynamic {@code EVAL_PARSED_POS}/{@code EVAL_PARSED_ROT}
 *       with exact anchor-reset and rotation preservation via {@link McfBytecodeCompiler}.</li>
 * </ul>
 */
class Stage3CCompiledPredicatesAndPosRotTest {

    @Test
    void jitExecStateScrubsAndReleasesReusableLootCtxPool() {
        JitExecState state = new JitExecState();
        AtomicInteger resets = new AtomicInteger();
        JitExecState.ResettableCallback pool = resets::incrementAndGet;
        state.reusableLootCtxPool = pool;

        state.reset(100, 100, false);
        assertEquals(1, resets.get());
        assertSame(pool, state.reusableLootCtxPool, "ResettableCallback pool wrapper stays attached across reset");

        state.scrub();
        assertEquals(2, resets.get());
        assertSame(pool, state.reusableLootCtxPool);

        state.scrubPredicateKeepingBlockCache();
        assertEquals(3, resets.get());
        assertSame(pool, state.reusableLootCtxPool);

        state.releaseAll();
        assertEquals(4, resets.get());
        assertNull(state.reusableLootCtxPool, "releaseAll() MUST drop reusableLootCtxPool");

        // Non-ResettableCallback objects are nulled immediately on scrub()
        state.reusableLootCtxPool = new Object();
        state.scrub();
        assertNull(state.reusableLootCtxPool);
    }

    @Test
    void compiledBucketAPredicatesPassBytecodeVerificationAndExecuteAccurately() throws Throwable {
        PredicateBytecodeCompiler compiler = new PredicateBytecodeCompiler(RuntimeAbiSpec.forMock());

        String complexJson = """
                {
                  "condition": "minecraft:all_of",
                  "terms": [
                    {
                      "condition": "minecraft:entity_properties",
                      "entity": "this",
                      "predicate": {
                        "team": "guards",
                        "periodic_tick": 5,
                        "vehicle": {},
                        "passenger": {},
                        "targeted_entity": {},
                        "stepping_on": {
                          "block": { "blocks": "minecraft:gold_block" },
                          "fluid": { "fluids": "minecraft:water", "state": { "falling": "false" } }
                        }
                      }
                    }
                  ]
                }
                """;
        PredicateLowerer.LowerResult lr = PredicateLowerer.lowerInline(complexJson);
        assertTrue(lr.fullyNative());

        PredicateBytecodeCompiler.CompiledPredicateArtifact art = compiler.compile("stage3c_bucket_a", lr.expr());
        assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()));
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), compiler.predicateMethodType());
        MethodHandle mh = loaded.entryHandle();

        MockWorld world = new MockWorld();
        world.setBlock(3, 63, 3, "minecraft:gold_block");
        world.setFluid(3, 63, 3, "minecraft:water", Map.of("falling", "false"));
        MockEntity horse = world.spawnEntity("minecraft:horse", "h", 3.5, 64.0, 3.5);
        MockEntity rider = world.spawnEntity("minecraft:skeleton", "r", 3.5, 64.0, 3.5);
        MockEntity enemy = world.spawnEntity("minecraft:player", "p", 10.0, 64.0, 10.0);
        MockEntity guard = world.spawnEntity("minecraft:zombie", "g", 3.5, 64.0, 3.5);
        guard.setTeam("guards");
        guard.setTickCount(25);
        guard.setOnGround(true);
        guard.setVehicle(horse);
        guard.addPassenger(rider);
        guard.setTarget(enemy);

        JitExecState st = new JitExecState();
        assertTrue((boolean) mh.invoke(st, world, guard, 0.0, 0.0, 0.0));

        // Fail each single condition individually
        guard.setTeam("other");
        assertFalse((boolean) mh.invoke(st, world, guard, 0.0, 0.0, 0.0));
        guard.setTeam("guards");

        guard.setOnGround(false);
        assertFalse((boolean) mh.invoke(st, world, guard, 0.0, 0.0, 0.0));
        guard.setOnGround(true);

        guard.setTickCount(26);
        assertFalse((boolean) mh.invoke(st, world, guard, 0.0, 0.0, 0.0));
        guard.setTickCount(25);

        world.setFluid(3, 63, 3, "minecraft:water", Map.of("falling", "true"));
        assertFalse((boolean) mh.invoke(st, world, guard, 0.0, 0.0, 0.0));
        world.setFluid(3, 63, 3, "minecraft:water", Map.of("falling", "false"));
        assertTrue((boolean) mh.invoke(st, world, guard, 0.0, 0.0, 0.0));
    }

    @Test
    void compiledDynamicPositionedAndRotatedVerifyAndExecuteWithAnchorResetParity() throws Throwable {
        StateLoc.Local vecLoc = new StateLoc.Local(0, ValueType.OBJECT);
        Expr vecLoad = new Expr.Load(vecLoc, ValueType.OBJECT);
        StateLoc.Local rotLoc = new StateLoc.Local(1, ValueType.OBJECT);
        Expr rotLoad = new Expr.Load(rotLoc, ValueType.OBJECT);

        IrFunction fn = new IrFunction(
                ResourceId.parse("stage3c:dyn_pos_rot"),
                FunctionKind.STRUCTURED_MACRO,
                List.of(
                        new MacroParamSchema("pos", MacroParamSchema.MacroParamType.ANY),
                        new MacroParamSchema("rot", MacroParamSchema.MacroParamType.ANY)),
                Region.of(
                        new IrOp.WriteState(StateLoc.CTX_ANCHOR, Expr.Const.ofInt(AnchorKind.EYES.flagBit()), false, 1),
                        new IrOp.WriteState(vecLoc, new Expr.Query(OpRegistry.EVAL_PARSED_POS, List.of(
                                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                                new Expr.Load(StateLoc.CTX_ANCHOR, ValueType.INT),
                                new Expr.MacroArg("pos", ValueType.OBJECT))), false, 2),
                        new IrOp.If(
                                new Expr.Unary(Expr.UnaryOp.NOT_NULL, vecLoad, ValueType.BOOL),
                                Region.of(
                                        new IrOp.WriteState(StateLoc.CTX_X, new Expr.Query(OpRegistry.VEC3_X, List.of(vecLoad)), false, 3),
                                        new IrOp.WriteState(StateLoc.CTX_Y, new Expr.Query(OpRegistry.VEC3_Y, List.of(vecLoad)), false, 4),
                                        new IrOp.WriteState(StateLoc.CTX_Z, new Expr.Query(OpRegistry.VEC3_Z, List.of(vecLoad)), false, 5),
                                        new IrOp.WriteState(StateLoc.CTX_ANCHOR, Expr.Const.ofInt(AnchorKind.FEET.flagBit()), false, 6),
                                        new IrOp.WriteState(rotLoc, new Expr.Query(OpRegistry.EVAL_PARSED_ROT, List.of(
                                                new Expr.Load(StateLoc.CTX_YAW, ValueType.FLOAT),
                                                new Expr.Load(StateLoc.CTX_PITCH, ValueType.FLOAT),
                                                new Expr.MacroArg("rot", ValueType.OBJECT))), false, 7),
                                        new IrOp.If(
                                                new Expr.Unary(Expr.UnaryOp.NOT_NULL, rotLoad, ValueType.BOOL),
                                                Region.of(
                                                        new IrOp.WriteState(StateLoc.CTX_YAW, new Expr.Query(OpRegistry.ROT_YAW, List.of(rotLoad)), false, 8),
                                                        new IrOp.WriteState(StateLoc.CTX_PITCH, new Expr.Query(OpRegistry.ROT_PITCH, List.of(rotLoad)), false, 9),
                                                        new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION,
                                                                List.of(Expr.Const.ofObj("done"), Expr.Const.ofObj(EffectSummary.OPAQUE_BARRIER)), -1, 10)
                                                ),
                                                Region.EMPTY, false, 7)
                                ),
                                Region.EMPTY, false, 2)
                ),
                ConstPool.EMPTY);

        IrPack pack = IrPack.builder().addFunction(fn).build();
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(RuntimeAbiSpec.forMock());
        EffectAnalyzer effects = new EffectAnalyzer(pack);
        ContextLivenessAnalysis liveness = new ContextLivenessAnalysis(pack, effects);
        McfBytecodeCompiler.CompiledArtifact art = compiler.compileFunction(
                fn, pack, new SemanticToCfgLowerer(), effects, liveness, null);
        assertDoesNotThrow(() -> HiddenClassLoader.verifyBytecode(art.bytecode()));
        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), compiler.abi().macroMethodType());

        MockWorld world = new MockWorld();
        MockEntity exec = world.spawnEntity("minecraft:player", "alex", 1.0, 64.0, 2.0);
        exec.setEyeHeight(1.62);
        JitExecState st = new JitExecState();
        st.reset(1000, 1000, false);

        loaded.entryHandle().invoke(st, world, exec, 1.0, 64.0, 2.0, 0.0f, 0.0f, AnchorKind.FEET.flagBit(),
                new Object[]{"^ ^ ^4", "~180 25"});

        assertEquals(1, world.opaqueLog().size());
        MockWorld.OpaqueRecord rec = world.opaqueLog().get(0);
        assertEquals(1.0, rec.x(), 1e-6);
        assertEquals(65.62, rec.y(), 1e-6);
        assertEquals(6.0, rec.z(), 1e-6);
        assertEquals(AnchorKind.FEET, rec.anchor());
        assertEquals(180.0f, rec.yaw(), 1e-5f);
        assertEquals(25.0f, rec.pitch(), 1e-5f);
    }
}
