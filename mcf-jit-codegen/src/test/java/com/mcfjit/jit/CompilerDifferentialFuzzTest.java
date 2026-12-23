package com.mcfjit.jit;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.SelectorAliasAnalysis;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.parser.PredicateLowerer;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.ir.verify.IrVerifier;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import com.mcfjit.jit.codegen.McfBytecodeCompiler;
import com.mcfjit.jit.codegen.PredicateBytecodeCompiler;
import com.mcfjit.jit.codegen.TieredJitEngine;
import org.junit.jupiter.api.Test;

import java.lang.invoke.MutableCallSite;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Randomized 4-way differential fuzzer for the full Orthogonal IR v2 compiler stack:
 * <ol>
 *   <li>Raw IR executed on {@link VanillaReferenceInterpreter}</li>
 *   <li>Layer-1 {@link IrPassPipeline#allEnabled()} verified after EVERY pass via {@link IrVerifier}</li>
 *   <li>Layer-2 {@code structuralOnly} + CFG/SSA/GVN/CSE/DSE/LICM/ShadowSpill JIT bytecode
 *       verified via {@link IrVerifier#assertValid} and ASM {@code CheckClassAdapter}</li>
 *   <li>Layer-2 {@code allEnabled} + aggressive {@link com.mcfjit.jit.codegen.CfgMethodOutliner}
 *       ({@code splitBudgetBytes = 500}) stress-outlined JIT bytecode</li>
 * </ol>
 * Also includes a 200-iteration randomized JSON Predicate differential fuzzer and a built-in
 * line-level delta shrinker so any discovered failure prints a minimal reproducer + seed.
 */
class CompilerDifferentialFuzzTest {

    private static final McFunctionParser PARSER = new McFunctionParser();

    private static final CallSiteResolver DUMMY_RESOLVER = new CallSiteResolver() {
        private final MutableCallSite plainSite = new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType());
        private final MutableCallSite macroSite = new MutableCallSite(MockRuntimeOps.abiSpec().macroMethodType());
        @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return plainSite; }
        @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return plainSite; }
        @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return macroSite; }
    };

    private static final String[] HOLDERS = {"#a", "#b", "#c", "#r", "@s"};
    private static final String[] DUMMY_OBJS = {"s", "t"};
    private static final String[] ALL_OBJS = {"s", "t", "crit"};
    private static final String[] TAGS = {"t1", "t2"};
    private static final String[] ARITH_OPS = {"+=", "-=", "*=", "/=", "%=", "<", ">", "=", "><"};
    private static final String[] CMP_OPS = {"=", "<", "<=", ">", ">="};
    private static final String[] STORAGE_KEYS = {"k1", "k2", "nested.v"};

    private record FuzzProgram(
            Map<String, List<String>> functions,
            List<String> tagTargets
    ) {
        IrPack parsePack() {
            McFunctionParser.PackSourceBuilder b = new McFunctionParser.PackSourceBuilder()
                    .dummyObjective("s")
                    .dummyObjective("t")
                    .objectiveKind("crit", ObjectiveKind.CRITERION);
            for (var e : functions.entrySet()) {
                b.function(e.getKey(), String.join("\n", e.getValue()));
            }
            if (!tagTargets.isEmpty()) {
                b.functionTag("fuzz:tag_fn", tagTargets.toArray(String[]::new));
            }
            return b.build();
        }

        String dump() {
            StringBuilder sb = new StringBuilder();
            for (var e : functions.entrySet()) {
                sb.append("=== ").append(e.getKey()).append(" ===\n");
                for (int i = 0; i < e.getValue().size(); i++) {
                    sb.append(String.format("%2d: %s%n", i + 1, e.getValue().get(i)));
                }
            }
            if (!tagTargets.isEmpty()) {
                sb.append("=== #fuzz:tag_fn === ").append(tagTargets).append('\n');
            }
            return sb.toString();
        }
    }

    @Test
    void fourWayDifferentialFuzz220RandomizedPacksWithShadowSpillAndStressOutlining() {
        final long masterSeed = 0x51A7_F022_0500L;
        Random master = new Random(masterSeed);
        int iterations = 220;

        for (int iter = 0; iter < iterations; iter++) {
            long caseSeed = master.nextLong();
            Random rng = new Random(caseSeed);
            FuzzProgram prog = generateProgram(rng, iter);
            MockWorld template = buildInitialWorld(new Random(caseSeed ^ 0x9E3779B97F4A7C15L));

            try {
                verifyFourWayEquivalence(prog, template, caseSeed);
            } catch (Throwable failure) {
                FuzzProgram shrunk = shrinkProgram(prog, template, caseSeed);
                fail("4-way compiler differential fuzz FAILED at iter=" + iter
                        + " seed=0x" + Long.toHexString(caseSeed)
                        + "\nReason: " + failure
                        + "\n--- Minimal Reproducer ---\n" + shrunk.dump(), failure);
            }
        }
    }

    @Test
    void regressionNonTerminalIfInsideCaptureNeverCollapsesToTerminalGuardAfterDse() {
        // Discovered by 4-way fuzzer (iter=106): dead WriteState(CTX_ANCHOR) inside CaptureResult->If
        // must NOT be DSE'd into If(EMPTY, EMPTY), which would spuriously trigger execute-if result write!
        FuzzProgram prog = new FuzzProgram(
                Map.of("fuzz:main", List.of(
                        "execute store success storage fuzz:st k1 int 1 if block ~ ~ ~ minecraft:stone anchored feet")),
                List.of());
        MockWorld w = buildInitialWorld(new Random(0x159946dc75db51b1L));
        w.setBlock(0, 64, 0, "minecraft:stone");
        verifyFourWayEquivalence(prog, w, 0x159946dc75db51b1L);
    }

    @Test
    void regressionCfgMethodOutlinerDoesNotSpinOnSingleAtomicGroupFollowedByJump() {
        // Discovered by 4-way fuzzer (iter=75): [ShadowSpillWindow, Jump] must not infinitely split!
        FuzzProgram prog = new FuzzProgram(
                Map.of("fuzz:main", List.of(
                        "scoreboard players remove #a s 14",
                        "modcmd:cb_noop",
                        "execute if score #b t matches -4..6 if score #b s = #a crit as @e[tag=t1,limit=2,sort=nearest] run data modify storage fuzz:st nested.v set value 4",
                        "execute unless score #b t > #a s positioned ^ ^ ^1 as @s run scoreboard players reset #a t",
                        "execute positioned ^ ^ ^1 run scoreboard players add #b s 3")),
                List.of());
        MockWorld w = buildInitialWorld(new Random(0x8283f1e3d963ad2L));
        verifyFourWayEquivalence(prog, w, 0x8283f1e3d963ad2L);
    }

    @Test
    void randomizedJsonPredicateDifferentialFuzz200IterationsNormalAndOutlined() throws Throwable {
        Random rng = new Random(0xBEEF_98ED_2026L);
        PredicateBytecodeCompiler normalCompiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec());
        PredicateBytecodeCompiler stressCompiler = new PredicateBytecodeCompiler(MockRuntimeOps.abiSpec(), 400);

        for (int iter = 0; iter < 200; iter++) {
            Map<String, String> refTable = new LinkedHashMap<>();
            // Include a mix of valid referenced predicates AND an occasional cyclic reference!
            refTable.put("fuzz:leaf_rain", "{\"condition\":\"minecraft:weather_check\",\"raining\":true}");
            refTable.put("fuzz:leaf_score",
                    "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{\"s\":{\"min\":-5,\"max\":20}}}");
            refTable.put("fuzz:cyc_a",
                    "{\"condition\":\"minecraft:reference\",\"name\":\"fuzz:cyc_b\"}");
            refTable.put("fuzz:cyc_b",
                    "{\"condition\":\"minecraft:reference\",\"name\":\"fuzz:cyc_a\"}");

            String json = generateRandomPredicateJson(rng, 0);
            Map<String, ObjectiveKind> objKinds = Map.of("s", ObjectiveKind.DUMMY, "t", ObjectiveKind.DUMMY, "crit", ObjectiveKind.CRITERION);

            PredicateSpecs.LowerResult lr = PredicateLowerer.lowerInline(
                    json,
                    refTable::get,
                    objKinds,
                    PredicateSpecs.ContextMode.COMMAND);

            // Compile with BOTH normal and aggressive-outliner budgets and verify every classfile via CheckClassAdapter!
            PredicateBytecodeCompiler.CompiledPredicateArtifact normalArt = normalCompiler.compile("fuzz_n_" + iter, lr.expr());
            HiddenClassLoader.verifyBytecode(normalArt.bytecode());
            HiddenClassLoader.LoadedClass normalLoaded = HiddenClassLoader.defineHidden(
                    normalArt.bytecode(), normalArt.constPool(), normalArt.entryMethodName(), normalCompiler.predicateMethodType());

            PredicateBytecodeCompiler.CompiledPredicateArtifact stressArt = stressCompiler.compile("fuzz_s_" + iter, lr.expr());
            HiddenClassLoader.verifyBytecode(stressArt.bytecode());
            HiddenClassLoader.LoadedClass stressLoaded = HiddenClassLoader.defineHidden(
                    stressArt.bytecode(), stressArt.constPool(), stressArt.entryMethodName(), stressCompiler.predicateMethodType());

            // Wrap into a tiny function so VanillaReferenceInterpreter acts as semantic oracle
            ResourceId fnId = ResourceId.of("fuzz", "pred_" + iter);
            IrFunction irFn = new IrFunction(
                    fnId, FunctionKind.PLAIN, List.of(),
                    new Region(List.of(
                            new IrOp.If(
                                    lr.expr(),
                                    new Region(List.of(new IrOp.Return(new Expr.Const(1, ValueType.INT), false, false, 1))),
                                    new Region(List.of(new IrOp.Return(new Expr.Const(0, ValueType.INT), true, false, 1))),
                                    1)
                    )),
                    ConstPool.EMPTY);
            IrVerifier.assertValid(irFn);
            IrPack pack = IrPack.builder().dummyObjective("s").dummyObjective("t").addFunction(irFn).build();

            // Test across 4 varied world/entity/dimension states
            for (int trial = 0; trial < 4; trial++) {
                MockWorld w = buildPredicateWorld(rng);
                MockEntity exec = (trial == 3) ? null : w.allEntities().get(trial % w.allEntities().size());
                MockWorld evalDim = (trial % 2 == 0) ? w : w.inDimension("minecraft:the_nether");
                double px = rng.nextInt(5) - 2;
                double py = 64.0 + rng.nextInt(3);
                double pz = rng.nextInt(5) - 2;

                VanillaReferenceInterpreter.ExecResult expected = new VanillaReferenceInterpreter(pack)
                        .execute(fnId, evalDim, exec, px, py, pz, 0f, 0f,
                                VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);
                boolean expectedBool = expected.returnValue() == 1;

                JitExecState st1 = new JitExecState();
                boolean actualNormal = (boolean) normalLoaded.entryHandle().invoke(st1, evalDim, exec, px, py, pz);
                JitExecState st2 = new JitExecState();
                boolean actualStress = (boolean) stressLoaded.entryHandle().invoke(st2, evalDim, exec, px, py, pz);

                assertEquals(expectedBool, actualNormal,
                        "Predicate normal JIT mismatch iter=" + iter + " trial=" + trial + " json=" + json);
                assertEquals(expectedBool, actualStress,
                        "Predicate outlined JIT mismatch iter=" + iter + " trial=" + trial + " json=" + json);
            }
        }
    }

    // =========================================================================
    // 4-Way Oracle & Delta Shrinker
    // =========================================================================

    private static void verifyFourWayEquivalence(FuzzProgram prog, MockWorld templateWorld, long seed) {
        IrPack rawPack = prog.parsePack();
        IrVerifier.assertValid(rawPack);

        // Layer-1 allEnabled verified after EVERY pass
        IrPack optAllPack = IrPassPipeline.allEnabled().runVerified(rawPack).pack();
        // Layer-1 structuralOnly verified after EVERY pass
        IrPack optStructPack = IrPassPipeline.structuralOnly().runVerified(rawPack).pack();

        // Verify Layer-2 LoweredFunction CFG/SSA + CheckClassAdapter on every function in BOTH modes
        verifyAllCompiledArtifacts(optStructPack, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES);
        verifyAllCompiledArtifacts(optAllPack, 500);

        ResourceId entryId = ResourceId.parse("fuzz:main");
        VanillaReferenceInterpreter.ExecConfig cfg = new VanillaReferenceInterpreter.ExecConfig(4096, 4096);

        // Oracle 1: Raw IR Reference Interpreter
        MockWorld wRaw = templateWorld.deepCopy();
        installCallbackMutatingOpaqueHandler(wRaw, seed);
        MockEntity eRaw = wRaw.allEntities().get(0);
        VanillaReferenceInterpreter.ExecResult resRaw = new VanillaReferenceInterpreter(rawPack)
                .execute(entryId, wRaw, eRaw, 0.5, 64.0, 0.5, 15.0f, -10.0f, cfg);

        // Oracle 2: Layer-1 Opt IR Reference Interpreter
        MockWorld wOpt = templateWorld.deepCopy();
        installCallbackMutatingOpaqueHandler(wOpt, seed);
        MockEntity eOpt = wOpt.allEntities().get(0);
        VanillaReferenceInterpreter.ExecResult resOpt = new VanillaReferenceInterpreter(optAllPack)
                .execute(entryId, wOpt, eOpt, 0.5, 64.0, 0.5, 15.0f, -10.0f, cfg);

        wRaw.assertEquivalentTo(wOpt);
        assertEquals(resRaw.hasReturned(), resOpt.hasReturned(), "Layer-1 opt hasReturned mismatch");
        assertEquals(resRaw.returnSuccess(), resOpt.returnSuccess(), "Layer-1 opt returnSuccess mismatch");
        assertEquals(resRaw.returnValue(), resOpt.returnValue(), "Layer-1 opt returnValue mismatch");

        // Oracle 3: Layer-2 structuralOnly + CfgSsaOptimizer + Shadow Spill + Normal Budget JIT
        MockWorld wJitNormal = templateWorld.deepCopy();
        installCallbackMutatingOpaqueHandler(wJitNormal, seed);
        MockEntity eJitNormal = wJitNormal.allEntities().get(0);
        try (TieredJitEngine jitNormal = new TieredJitEngine(
                rawPack, MockRuntimeOps.abiSpec(), IrPassPipeline.structuralOnly(),
                true, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES, 1, true, 100_000, false, true)) {
            jitNormal.compileNow(entryId);
            JitExecState st = new JitExecState();
            st.reset(cfg.maxCommandChainLength(), cfg.maxCommandForkCount(), false);
            jitNormal.execute(entryId, st, wJitNormal, eJitNormal, 0.5, 64.0, 0.5, 15.0f, -10.0f);

            assertEquals(0, st.spillDepth, "Normal JIT leaked spillDepth!");
            assertNull(wJitNormal.getActiveSpillState(), "Normal JIT leaked activeSpillState!");
            wRaw.assertEquivalentTo(wJitNormal);
            assertEquals(resRaw.hasReturned(), st.hasReturned, "Normal JIT hasReturned mismatch");
            if (resRaw.hasReturned()) {
                assertEquals(resRaw.returnSuccess(), st.returnSuccess, "Normal JIT returnSuccess mismatch");
                assertEquals(resRaw.returnValue(), st.returnValue, "Normal JIT returnValue mismatch");
            }
        }

        // Oracle 4: Layer-2 allEnabled + CfgSsaOptimizer + Aggressive Outliner (splitBudgetBytes = 500) JIT
        MockWorld wJitStress = templateWorld.deepCopy();
        installCallbackMutatingOpaqueHandler(wJitStress, seed);
        MockEntity eJitStress = wJitStress.allEntities().get(0);
        try (TieredJitEngine jitStress = new TieredJitEngine(
                rawPack, MockRuntimeOps.abiSpec(), IrPassPipeline.allEnabled(),
                true, 500, 1, true, 100_000, false, true)) {
            jitStress.compileNow(entryId);
            JitExecState st = new JitExecState();
            st.reset(cfg.maxCommandChainLength(), cfg.maxCommandForkCount(), false);
            jitStress.execute(entryId, st, wJitStress, eJitStress, 0.5, 64.0, 0.5, 15.0f, -10.0f);

            assertEquals(0, st.spillDepth, "Stress-outlined JIT leaked spillDepth!");
            assertNull(wJitStress.getActiveSpillState(), "Stress-outlined JIT leaked activeSpillState!");
            wRaw.assertEquivalentTo(wJitStress);
            assertEquals(resRaw.hasReturned(), st.hasReturned, "Stress-outlined JIT hasReturned mismatch");
            if (resRaw.hasReturned()) {
                assertEquals(resRaw.returnSuccess(), st.returnSuccess, "Stress-outlined JIT returnSuccess mismatch");
                assertEquals(resRaw.returnValue(), st.returnValue, "Stress-outlined JIT returnValue mismatch");
            }
        }
    }

    private static void verifyAllCompiledArtifacts(IrPack optPack, int splitBudgetBytes) {
        AnalysisManager am = new AnalysisManager();
        EffectAnalyzer effects = am.effects(optPack);
        ContextLivenessAnalysis liveness = am.contextLiveness(optPack);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true);
        McfBytecodeCompiler compiler = new McfBytecodeCompiler(MockRuntimeOps.abiSpec(), splitBudgetBytes);

        for (IrFunction fn : optPack.functions().values()) {
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO) continue;
            SelectorAliasAnalysis.SnapshotAnalysis snaps =
                    SelectorAliasAnalysis.analyzeFunctionSnapshots(fn, effects);
            McfBytecodeCompiler.CompiledArtifact art =
                    compiler.compileFunction(fn, optPack, lowerer, effects, liveness, snaps, DUMMY_RESOLVER);
            if (art.lowered() != null) {
                IrVerifier.assertValid(art.lowered());
            }
            HiddenClassLoader.verifyBytecode(art.bytecode());
        }
    }

    private static FuzzProgram shrinkProgram(FuzzProgram failing, MockWorld templateWorld, long seed) {
        Map<String, List<String>> curFns = new LinkedHashMap<>();
        for (var e : failing.functions().entrySet()) {
            curFns.put(e.getKey(), new ArrayList<>(e.getValue()));
        }
        List<String> curTag = new ArrayList<>(failing.tagTargets());

        boolean progress = true;
        int attempts = 0;
        while (progress && attempts < 200) {
            progress = false;
            for (String fnName : new ArrayList<>(curFns.keySet())) {
                List<String> lines = curFns.get(fnName);
                for (int i = lines.size() - 1; i >= 0 && attempts < 200; i--) {
                    if (fnName.equals("fuzz:main") && lines.size() <= 1) continue;
                    List<String> candidateLines = new ArrayList<>(lines);
                    candidateLines.remove(i);
                    Map<String, List<String>> candMap = new LinkedHashMap<>(curFns);
                    candMap.put(fnName, candidateLines);
                    FuzzProgram cand = new FuzzProgram(candMap, curTag);
                    attempts++;
                    if (stillFails(cand, templateWorld, seed)) {
                        curFns = candMap;
                        lines = candidateLines;
                        progress = true;
                    }
                }
            }
        }
        return new FuzzProgram(curFns, curTag);
    }

    private static boolean stillFails(FuzzProgram prog, MockWorld templateWorld, long seed) {
        try {
            verifyFourWayEquivalence(prog, templateWorld, seed);
            return false;
        } catch (Throwable ignored) {
            return true;
        }
    }

    // =========================================================================
    // Randomized World & Program Generators
    // =========================================================================

    private static MockWorld buildInitialWorld(Random rng) {
        MockWorld w = new MockWorld();
        w.markCriterionObjective("crit");
        MockEntity p1 = w.spawnEntity("minecraft:player", "Steve", 0.5, 64.0, 0.5, "t1");
        MockEntity m1 = w.spawnEntity("minecraft:marker", "M1", 2.0, 64.0, 0.0, "t1");
        MockEntity m2 = w.spawnEntity("minecraft:armor_stand", "A1", -2.0, 64.0, 1.0, "t2");
        MockEntity m3 = w.spawnEntity("minecraft:pig", "P1", 1.0, 64.0, -2.0, "t1", "t2");
        p1.setRot(15.0f, -10.0f);
        m1.setRot(90.0f, 0.0f);
        m2.setRot(-45.0f, 30.0f);
        m3.setRot(180.0f, 5.0f);

        for (String h : new String[]{"#a", "#b", "#c", "#r", "Steve", "M1", "A1", "P1"}) {
            for (String obj : ALL_OBJS) {
                if (rng.nextInt(4) != 0) {
                    w.setScore(h, obj, rng.nextInt(25) - 10);
                }
            }
        }
        for (int x = -3; x <= 3; x++) {
            for (int z = -3; z <= 3; z++) {
                w.setBlock(x, 64, z, rng.nextBoolean() ? "minecraft:stone" : "minecraft:air");
                w.setBlock(x, 63, z, "minecraft:stone");
            }
        }
        w.setStoragePath(ResourceId.parse("fuzz:st"), CompiledPath.parse("k1"), new NbtValue.NbtInt(rng.nextInt(10)));
        w.setStoragePath(ResourceId.parse("fuzz:st"), CompiledPath.parse("nested.v"), new NbtValue.NbtInt(rng.nextInt(10) - 5));
        return w;
    }

    private static void installCallbackMutatingOpaqueHandler(MockWorld w, long seed) {
        // Deterministically reads AND sometimes mutates scores when an opaque command fires,
        // thoroughly testing Shadow Spill Frame drain + callbackSeq optimistic reload!
        w.setOpaqueHandler((world, rec) -> {
            String raw = rec.rawText();
            if (raw.contains("cb_read")) {
                int a = world.getScore("#a", "s");
                int b = world.getScore("#b", "s");
                return new int[]{1, a + b};
            }
            if (raw.contains("cb_write")) {
                int cur = world.getScore("#a", "s");
                world.setScore("#a", "s", cur + 7);
                world.setScore("#b", "t", (int) (seed & 0xF));
                return new int[]{1, cur + 7};
            }
            if (raw.contains("cb_reset")) {
                world.resetScore("#c", "s");
                return new int[]{1, 1};
            }
            return new int[]{raw.contains("cb_fail") ? 0 : 1, raw.contains("cb_fail") ? 0 : 3};
        });
    }

    private static FuzzProgram generateProgram(Random rng, int iter) {
        Map<String, List<String>> fns = new LinkedHashMap<>();

        // Sub-functions (for call graph, inlining, Shadow Spill across calls, return propagation)
        List<String> sub1 = new ArrayList<>();
        int sub1Len = 3 + rng.nextInt(5);
        for (int i = 0; i < sub1Len; i++) {
            sub1.add(generateStatement(rng, false, false));
        }
        if (rng.nextInt(3) == 0) {
            sub1.add(rng.nextBoolean() ? "return " + (rng.nextInt(21) - 10) : "return fail");
        }
        fns.put("fuzz:sub1", sub1);

        List<String> sub2 = new ArrayList<>();
        int sub2Len = 2 + rng.nextInt(4);
        for (int i = 0; i < sub2Len; i++) {
            sub2.add(generateStatement(rng, false, false));
        }
        fns.put("fuzz:sub2", sub2);

        // Optional bounded tail-recursive loop function (exercises TailRecToLoop + LICM + CfgLicm!)
        boolean includeLoop = (iter % 3 == 0);
        if (includeLoop) {
            List<String> loopFn = new ArrayList<>();
            loopFn.add("scoreboard players remove #i s 1");
            loopFn.add("scoreboard players operation #a s += #b s");
            if (rng.nextBoolean()) {
                loopFn.add("modcmd:cb_noop");
            } else {
                loopFn.add("modcmd:cb_read");
            }
            loopFn.add("execute if score #i s matches 1.. run function fuzz:loop_rec");
            fns.put("fuzz:loop_rec", loopFn);
        }

        // Main entry function
        List<String> main = new ArrayList<>();
        if (includeLoop) {
            main.add("scoreboard players set #i s " + (2 + rng.nextInt(5)));
            main.add("function fuzz:loop_rec");
        }
        // Optional switch-formation pattern
        if (iter % 4 == 1) {
            int cases = 4 + rng.nextInt(3);
            for (int c = 0; c < cases; c++) {
                main.add("execute if score #a s matches " + c + " run scoreboard players add #r s " + (c * 3 + 1));
            }
        }
        int mainLen = 8 + rng.nextInt(14);
        for (int i = 0; i < mainLen; i++) {
            main.add(generateStatement(rng, true, true));
        }
        if (rng.nextInt(4) == 0) {
            main.add("return run " + generateLeafCommand(rng, true));
        }
        fns.put("fuzz:main", main);

        List<String> tagTargets = rng.nextBoolean()
                ? List.of("fuzz:sub1")
                : List.of("fuzz:sub1", "fuzz:sub2");
        return new FuzzProgram(fns, tagTargets);
    }

    private static String generateStatement(Random rng, boolean allowCalls, boolean allowReturn) {
        int roll = rng.nextInt(100);
        if (roll < 38) {
            return generateLeafCommand(rng, allowCalls);
        }
        if (allowReturn && roll < 44) {
            return switch (rng.nextInt(3)) {
                case 0 -> "return " + (rng.nextInt(41) - 20);
                case 1 -> "return fail";
                default -> "return run " + generateLeafCommand(rng, allowCalls);
            };
        }
        // Build an execute chain of depth 1..3
        StringBuilder ex = new StringBuilder("execute");
        int chainLen = 1 + rng.nextInt(3);
        for (int c = 0; c < chainLen; c++) {
            ex.append(' ').append(generateExecuteClause(rng));
        }
        if (rng.nextInt(6) == 0) {
            // Bare conditional execute without `run` (valid MC requires ending with if/unless!)
            ex.append(' ').append(generateConditionalClause(rng));
            return ex.toString();
        }
        ex.append(" run ");
        if (allowReturn && rng.nextInt(7) == 0) {
            ex.append(rng.nextBoolean() ? "return " + (rng.nextInt(15) - 5) : "return fail");
        } else {
            ex.append(generateLeafCommand(rng, allowCalls));
        }
        return ex.toString();
    }

    private static String generateConditionalClause(Random rng) {
        return switch (rng.nextInt(4)) {
            case 0 -> (rng.nextBoolean() ? "if" : "unless") + " score " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS)
                    + " matches " + randomScoreRange(rng);
            case 1 -> (rng.nextBoolean() ? "if" : "unless") + " score " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS)
                    + " " + pick(rng, CMP_OPS) + " " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS);
            case 2 -> (rng.nextBoolean() ? "if" : "unless") + " entity " + randomSelector(rng);
            default -> (rng.nextBoolean() ? "if" : "unless") + " block ~ ~ ~ "
                    + (rng.nextBoolean() ? "minecraft:stone" : "minecraft:air");
        };
    }

    private static String generateExecuteClause(Random rng) {
        return switch (rng.nextInt(13)) {
            case 0 -> "as " + randomSelector(rng);
            case 1 -> "at @s";
            case 2 -> "positioned ~" + (rng.nextInt(3) - 1) + " ~ ~" + (rng.nextInt(3) - 1);
            case 3 -> "positioned ^ ^ ^" + (rng.nextInt(3) - 1);
            case 4 -> "rotated ~" + (rng.nextInt(5) * 15 - 30) + " ~" + (rng.nextInt(3) * 10 - 10);
            case 5 -> "anchored " + (rng.nextBoolean() ? "eyes" : "feet");
            case 6 -> "align " + (rng.nextBoolean() ? "xyz" : "xz");
            case 7 -> (rng.nextBoolean() ? "if" : "unless") + " score " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS)
                    + " matches " + randomScoreRange(rng);
            case 8 -> (rng.nextBoolean() ? "if" : "unless") + " score " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS)
                    + " " + pick(rng, CMP_OPS) + " " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS);
            case 9 -> (rng.nextBoolean() ? "if" : "unless") + " entity " + randomSelector(rng);
            case 10 -> (rng.nextBoolean() ? "if" : "unless") + " block ~ ~ ~ "
                    + (rng.nextBoolean() ? "minecraft:stone" : "minecraft:air");
            case 11 -> "store " + (rng.nextBoolean() ? "result" : "success")
                    + " score " + pick(rng, HOLDERS) + " " + pick(rng, DUMMY_OBJS);
            default -> "store " + (rng.nextBoolean() ? "result" : "success")
                    + " storage fuzz:st " + pick(rng, STORAGE_KEYS) + " int 1";
        };
    }

    private static String generateLeafCommand(Random rng, boolean allowCalls) {
        int roll = rng.nextInt(allowCalls ? 14 : 11);
        return switch (roll) {
            case 0 -> "scoreboard players set " + pick(rng, HOLDERS) + " " + pick(rng, DUMMY_OBJS)
                    + " " + (rng.nextInt(31) - 15);
            case 1 -> "scoreboard players add " + pick(rng, HOLDERS) + " " + pick(rng, DUMMY_OBJS)
                    + " " + (rng.nextInt(15) + 1);
            case 2 -> "scoreboard players remove " + pick(rng, HOLDERS) + " " + pick(rng, DUMMY_OBJS)
                    + " " + (rng.nextInt(15) + 1);
            case 3 -> "scoreboard players reset " + pick(rng, HOLDERS) + " " + pick(rng, DUMMY_OBJS);
            case 4 -> "scoreboard players operation " + pick(rng, HOLDERS) + " " + pick(rng, DUMMY_OBJS)
                    + " " + pick(rng, ARITH_OPS) + " " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS);
            case 5 -> "scoreboard players get " + pick(rng, HOLDERS) + " " + pick(rng, ALL_OBJS);
            case 6 -> "tag @s " + (rng.nextBoolean() ? "add " : "remove ") + pick(rng, TAGS);
            case 7 -> "data modify storage fuzz:st " + pick(rng, STORAGE_KEYS)
                    + " set value " + (rng.nextInt(25) - 10);
            case 8 -> "data get storage fuzz:st " + pick(rng, STORAGE_KEYS);
            case 9 -> "data modify entity @s " + (rng.nextBoolean() ? "NoGravity" : "Invulnerable")
                    + " set value " + (rng.nextBoolean() ? "1b" : "0b");
            case 10 -> switch (rng.nextInt(5)) {
                case 0 -> "modcmd:cb_read";
                case 1 -> "modcmd:cb_write";
                case 2 -> "modcmd:cb_reset";
                case 3 -> "modcmd:cb_fail";
                default -> "modcmd:cb_noop";
            };
            case 11 -> "function fuzz:sub1";
            case 12 -> "function fuzz:sub2";
            default -> "function #fuzz:tag_fn";
        };
    }

    private static String randomSelector(Random rng) {
        return switch (rng.nextInt(7)) {
            case 0 -> "@s";
            case 1 -> "@e[tag=t1]";
            case 2 -> "@e[tag=t2]";
            case 3 -> "@e[type=minecraft:marker]";
            case 4 -> "@e[tag=t1,limit=2,sort=nearest]";
            case 5 -> "@e[tag=!t2]";
            default -> "@e[scores={s=-5..15}]";
        };
    }

    private static String randomScoreRange(Random rng) {
        return switch (rng.nextInt(4)) {
            case 0 -> String.valueOf(rng.nextInt(15) - 5);
            case 1 -> (rng.nextInt(10) - 5) + "..";
            case 2 -> ".." + (rng.nextInt(15) - 5);
            default -> {
                int lo = rng.nextInt(10) - 5;
                int hi = lo + rng.nextInt(12);
                yield lo + ".." + hi;
            }
        };
    }

    private static String generateRandomPredicateJson(Random rng, int depth) {
        if (depth >= 2 || rng.nextInt(3) == 0) {
            return switch (rng.nextInt(9)) {
                case 0 -> "{\"condition\":\"minecraft:weather_check\",\"raining\":" + rng.nextBoolean() + "}";
                case 1 -> "{\"condition\":\"minecraft:weather_check\",\"thundering\":" + rng.nextBoolean() + "}";
                case 2 -> "{\"condition\":\"minecraft:time_check\",\"value\":{\"min\":0,\"max\":" + (500 + rng.nextInt(2000)) + "},\"period\":24000}";
                case 3 -> "{\"condition\":\"minecraft:entity_scores\",\"entity\":\"this\",\"scores\":{\"s\":{\"min\":"
                        + (rng.nextInt(10) - 5) + ",\"max\":" + (5 + rng.nextInt(20)) + "}}}";
                case 4 -> "{\"condition\":\"minecraft:value_check\",\"value\":{\"type\":\"minecraft:score\",\"target\":{\"type\":\"minecraft:fixed\",\"name\":\"#a\"},\"score\":\"s\",\"scale\":"
                        + (rng.nextBoolean() ? "1.0" : "0.5") + "},\"range\":{\"min\":-10,\"max\":16777216}}";
                case 5 -> "{\"condition\":\"minecraft:location_check\",\"offsetX\":" + (rng.nextInt(3) - 1)
                        + ",\"offsetY\":0,\"offsetZ\":" + (rng.nextInt(3) - 1)
                        + ",\"predicate\":{\"block\":{\"blocks\":\"minecraft:stone\"},\"can_see_sky\":" + rng.nextBoolean() + "}}";
                case 6 -> "{\"condition\":\"minecraft:entity_properties\",\"entity\":\"this\",\"predicate\":{\"flags\":{\"is_sneaking\":"
                        + rng.nextBoolean() + "},\"location\":{\"dimension\":\""
                        + (rng.nextBoolean() ? "minecraft:overworld" : "minecraft:the_nether") + "\"}}}";
                case 7 -> "{\"condition\":\"minecraft:reference\",\"name\":\""
                        + (rng.nextBoolean() ? "fuzz:leaf_rain" : "fuzz:leaf_score") + "\"}";
                default -> "{\"condition\":\"minecraft:reference\",\"name\":\"fuzz:cyc_a\"}";
            };
        }
        int kind = rng.nextInt(3);
        if (kind == 0) {
            return "{\"condition\":\"minecraft:inverted\",\"term\":" + generateRandomPredicateJson(rng, depth + 1) + "}";
        }
        String cond = (kind == 1) ? "minecraft:all_of" : "minecraft:any_of";
        int n = 2 + rng.nextInt(3);
        StringBuilder sb = new StringBuilder("{\"condition\":\"").append(cond).append("\",\"terms\":[");
        for (int i = 0; i < n; i++) {
            if (i > 0) sb.append(',');
            sb.append(generateRandomPredicateJson(rng, depth + 1));
        }
        return sb.append("]}").toString();
    }

    private static MockWorld buildPredicateWorld(Random rng) {
        MockWorld w = new MockWorld();
        w.setRaining(rng.nextBoolean());
        w.setThundering(rng.nextBoolean());
        w.setDayTime(rng.nextInt(24000));
        MockEntity p1 = w.spawnEntity("minecraft:player", "P1", 0.0, 64.0, 0.0, "t1");
        p1.setSneaking(rng.nextBoolean());
        MockEntity z1 = w.spawnEntity("minecraft:zombie", "Z1", 1.0, 64.0, 1.0);
        z1.setSneaking(rng.nextBoolean());
        w.setScore("P1", "s", rng.nextInt(30) - 10);
        w.setScore("Z1", "s", rng.nextInt(30) - 10);
        // Include float-rounding edge value 2^24 + 1 = 16777217!
        w.setScore("#a", "s", rng.nextInt(4) == 0 ? 16_777_217 : (rng.nextInt(30) - 10));
        for (int x = -4; x <= 4; x++) {
            for (int y = 63; y <= 67; y++) {
                for (int z = -4; z <= 4; z++) {
                    boolean stone = rng.nextBoolean();
                    w.setBlock(x, y, z, stone ? "minecraft:stone" : "minecraft:air");
                    w.setCanSeeSky(x, y, z, rng.nextBoolean());
                    w.inDimension("minecraft:the_nether").setBlock(x, y, z, stone ? "minecraft:air" : "minecraft:stone");
                    w.inDimension("minecraft:the_nether").setCanSeeSky(x, y, z, false);
                }
            }
        }
        return w;
    }

    private static <T> T pick(Random rng, T[] arr) {
        return arr[rng.nextInt(arr.length)];
    }

    @Test
    void adversarialArithmeticOverflowDivModAndSwapAlias4WayParity() {
        List<String> lines = List.of(
                "scoreboard players set #min s -2147483648",
                "scoreboard players set #max s 2147483647",
                "scoreboard players set #neg1 s -1",
                "scoreboard players set #zero s 0",
                "scoreboard players set #neg7 s -7",
                "scoreboard players set #pos3 s 3",
                "scoreboard players set #neg3 s -3",
                // Overflow wrap-around
                "scoreboard players operation #max s += #pos3 s",
                "scoreboard players operation #min s -= #pos3 s",
                // Integer.MIN_VALUE / -1 and % -1 (Java & Vanilla floorDiv/floorMod trap!)
                "scoreboard players set #d1 s -2147483648",
                "scoreboard players operation #d1 s /= #neg1 s",
                "scoreboard players set #m1 s -2147483648",
                "scoreboard players operation #m1 s %= #neg1 s",
                // Floor division & floor modulo with negative dividend/divisor
                "scoreboard players set #fd1 s -7",
                "scoreboard players operation #fd1 s /= #pos3 s",
                "scoreboard players set #fm1 s -7",
                "scoreboard players operation #fm1 s %= #pos3 s",
                "scoreboard players set #fd2 s 7",
                "scoreboard players operation #fd2 s /= #neg3 s",
                "scoreboard players set #fm2 s 7",
                "scoreboard players operation #fm2 s %= #neg3 s",
                // Division / modulo by zero under execute store result & success
                "execute store result score #div0_r s store success score #div0_s s run scoreboard players operation #fd1 s /= #zero s",
                "execute store result score #mod0_r s store success score #mod0_s s run scoreboard players operation #fm1 s %= #zero s",
                // Self-aliasing swap & unset-holder operations
                "scoreboard players set #sw s 42",
                "scoreboard players operation #sw s >< #sw s",
                "scoreboard players reset #unset1 s",
                "scoreboard players reset #unset2 s",
                "scoreboard players operation #unset1 s < #sw s",
                "scoreboard players operation #unset2 s > #neg7 s",
                "scoreboard players operation #sw s >< #unset1 s",
                // ShadowSpill callback interleaving right after overflow
                "modcmd:cb_read",
                "modcmd:cb_write",
                "scoreboard players operation #d1 s += #a s"
        );
        Map<String, List<String>> pack = new LinkedHashMap<>();
        pack.put("fuzz:main", lines);
        pack.put("fuzz:sub1", List.of("scoreboard players add #a s 1"));
        pack.put("fuzz:sub2", List.of("return 0"));
        MockWorld w = buildInitialWorld(new Random(9999L));
        verifyFourWayEquivalence(new FuzzProgram(pack, List.of()), w, 9999L);
    }
}
