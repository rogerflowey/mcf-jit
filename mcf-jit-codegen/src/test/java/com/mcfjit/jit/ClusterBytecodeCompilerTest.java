package com.mcfjit.jit;

import com.mcfjit.ir.analysis.ContextLivenessAnalysis;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.interp.MockEntity;
import com.mcfjit.ir.interp.MockWorld;
import com.mcfjit.ir.interp.VanillaReferenceInterpreter;
import com.mcfjit.ir.lower.SemanticToCfgLowerer;
import com.mcfjit.ir.model.*;
import com.mcfjit.ir.parser.McFunctionParser;
import com.mcfjit.ir.pass.ClusterPlanner;
import com.mcfjit.ir.pass.IrPassPipeline;
import com.mcfjit.jit.abi.CompiledPlainEntry;
import com.mcfjit.jit.abi.JitExecState;
import com.mcfjit.jit.abi.MockRuntimeOps;
import com.mcfjit.jit.abi.PlainCallSlot;
import com.mcfjit.jit.codegen.CallSiteResolver;
import com.mcfjit.jit.codegen.ClusterBytecodeCompiler;
import com.mcfjit.jit.codegen.ExprBytecodeEmitter;
import com.mcfjit.jit.codegen.HiddenClassLoader;
import org.junit.jupiter.api.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Handle;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.MutableCallSite;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Verifies {@link ClusterBytecodeCompiler}:
 * <ul>
 *   <li>Single non-{@code STRONG} {@code GenCluster$...} HiddenClass implementing {@link CompiledPlainEntry}</li>
 *   <li>Direct intra-cluster {@code INVOKESTATIC fn$<j>} with ZERO {@code INVOKEDYNAMIC} for intra-cluster edges</li>
 *   <li>Single top-level {@code $runChecked} (delegated to by {@code invoke(...)})</li>
 *   <li>External {@code INDY} preserved for opaque-barrier / macro callees</li>
 *   <li>Collision-free {@code CfgMethodOutliner} prefixing when multiple cluster members exceed {@code splitBudgetBytes}</li>
 *   <li>Bit-exact Vanilla execution parity across returns, dirty {@code Ctx}, {@code ForEachEntity}, and stack trampoline</li>
 * </ul>
 */
class ClusterBytecodeCompilerTest {

    private record BytecodeAudit(
            String className,
            Set<String> methodNames,
            List<String> intraInvokestaticTargets,
            List<String> invokedynamicNames,
            int checkedMethodCount,
            boolean invokeCallsChecked
    ) {}

    private static BytecodeAudit auditClusterBytecode(byte[] bytecode) {
        String[] clsName = new String[1];
        Set<String> methods = new LinkedHashSet<>();
        List<String> intraStatic = new ArrayList<>();
        List<String> indyNames = new ArrayList<>();
        AtomicInteger checkedCount = new AtomicInteger();
        boolean[] invokeCallsChecked = new boolean[1];

        new ClassReader(bytecode).accept(new ClassVisitor(Opcodes.ASM9) {
            @Override
            public void visit(int version, int access, String name, String sig, String superName, String[] ifaces) {
                clsName[0] = name;
            }

            @Override
            public MethodVisitor visitMethod(int access, String name, String desc, String sig, String[] ex) {
                methods.add(name);
                if (HiddenClassLoader.CHECKED_ENTRY_NAME.equals(name)) {
                    checkedCount.incrementAndGet();
                }
                return new MethodVisitor(Opcodes.ASM9) {
                    @Override
                    public void visitMethodInsn(int opcode, String owner, String mName, String mDesc, boolean isItf) {
                        if (opcode == Opcodes.INVOKESTATIC && clsName[0].equals(owner)) {
                            if (mName.startsWith("fn$") && !mName.contains("$r") && !mName.contains("$disp$") && !mName.contains("$flush")) {
                                intraStatic.add(name + "->" + mName);
                            }
                            if ("invoke".equals(name) && HiddenClassLoader.CHECKED_ENTRY_NAME.equals(mName)) {
                                invokeCallsChecked[0] = true;
                            }
                        }
                    }

                    @Override
                    public void visitInvokeDynamicInsn(String mName, String mDesc, Handle bsm, Object... bsmArgs) {
                        indyNames.add(name + ":" + mName);
                    }
                };
            }
        }, 0);

        return new BytecodeAudit(clsName[0], methods, intraStatic, indyNames, checkedCount.get(), invokeCallsChecked[0]);
    }

    @Test
    void emitsInvokestaticZeroIntraIndySingleRunCheckedAndPreservesExternalIndy() throws Throwable {
        ResourceId rootId = ResourceId.parse("cc:root");
        ResourceId midId = ResourceId.parse("cc:mid");
        ResourceId leafId = ResourceId.parse("cc:leaf");
        ResourceId opaqueId = ResourceId.parse("cc:opaque_ext");

        IrPack base = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("cc:leaf", """
                        scoreboard players add #acc s 5
                        execute if score #acc s matches 10.. run return 42
                        """)
                .function("cc:mid", """
                        execute positioned ~3 ~0 ~0 run function cc:leaf
                        execute store result score #mid_r s run function cc:leaf
                        """)
                .function("cc:root", """
                        scoreboard players set #acc s 0
                        function cc:mid
                        function cc:opaque_ext
                        scoreboard players add #done s 1
                        """)
                .build();

        IrFunction opaqueExt = new IrFunction(opaqueId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION, List.of(Expr.Const.ofString("ext_cmd")), -1, 1)),
                ConstPool.EMPTY);
        IrPack pack = base.toBuilder().addFunction(opaqueExt).build();
        IrPack opt = new IrPassPipeline(IrPassPipeline.Options.structuralOnly().withFunctionInline(false)).run(pack);
        EffectAnalyzer ea = new EffectAnalyzer(opt);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(opt, ea);
        // Disable Layer-2 CFG inlining so root->mid->leaf stay explicit CallInsts for clustering!
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        ClusterPlanner planner = new ClusterPlanner();
        ClusterPlanner.ClusterPlan plan = planner.plan(rootId, opt, lowerer, ea, cla, ClusterPlanner.MemberEligibility.ALLOW_ALL);
        assertNotNull(plan);
        assertEquals(List.of(rootId, midId, leafId), plan.members(),
                "opaque_ext must stay outside cluster");

        AtomicInteger extCalls = new AtomicInteger();
        MutableCallSite extCs = new MutableCallSite(MockRuntimeOps.abiSpec().plainMethodType());
        extCs.setTarget(MethodHandles.lookup().findStatic(
                ClusterBytecodeCompilerTest.class, "recordExternalCall",
                MockRuntimeOps.abiSpec().plainMethodType().insertParameterTypes(0, AtomicInteger.class))
                .bindTo(extCalls));

        List<ResourceId> resolvedExternalTargets = new ArrayList<>();
        CallSiteResolver resolver = new CallSiteResolver() {
            @Override
            public MutableCallSite resolveDirectCallSite(ResourceId target) {
                resolvedExternalTargets.add(target);
                return extCs;
            }
            @Override
            public MutableCallSite resolveTagCallSite(ResourceId tagId) {
                throw new AssertionError("Unexpected tag resolve: " + tagId);
            }
            @Override
            public MutableCallSite resolveMacroCallSite(ResourceId target) {
                throw new AssertionError("Unexpected macro resolve: " + target);
            }
        };

        ClusterBytecodeCompiler clusterCompiler = new ClusterBytecodeCompiler(MockRuntimeOps.abiSpec());
        ClusterBytecodeCompiler.CompiledClusterArtifact art = clusterCompiler.compileCluster(plan, resolver);
        assertNotNull(art);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        BytecodeAudit audit = auditClusterBytecode(art.bytecode());
        assertTrue(audit.className().contains("GenCluster$cc$root$"), "Class name must use GenCluster$ prefix");
        assertEquals(1, audit.checkedMethodCount(), "Exactly ONE top-level $runChecked method");
        assertTrue(audit.invokeCallsChecked(), "CompiledPlainEntry.invoke must delegate to $runChecked");
        assertTrue(audit.intraInvokestaticTargets().contains("fn$0->fn$1"), "root -> mid must use INVOKESTATIC");
        assertTrue(audit.intraInvokestaticTargets().contains("fn$1->fn$2"), "mid -> leaf must use INVOKESTATIC");
        assertEquals(List.of("fn$0:call_opaque_ext"), audit.invokedynamicNames(),
                "ONLY external opaque_ext edge may emit INVOKEDYNAMIC; zero INDY for intra-cluster edges");
        assertEquals(List.of(opaqueId), resolvedExternalTargets,
                "Resolver must NEVER be queried for intra-cluster targets");
        assertTrue(art.constPool().size() <= ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD);

        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), MockRuntimeOps.abiSpec().plainMethodType());
        assertNotNull(loaded.plainEntry());
        assertNotNull(loaded.checkedEntryHandle());
        assertTrue(CompiledPlainEntry.class.isAssignableFrom(loaded.hiddenClass()));

        MockWorld world = new MockWorld();
        MockEntity player = world.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st = new JitExecState();
        st.remainingQuota = 65536;
        loaded.plainEntry().invoke(st, world, player, 0, 64, 0, 0f, 0f, 0);

        assertEquals(10, world.getScore("#acc", "s"));
        assertEquals(42, world.getScore("#mid_r", "s"));
        assertEquals(1, world.getScore("#done", "s"));
        assertEquals(1, extCalls.get());
    }

    public static void recordExternalCall(
            AtomicInteger counter, JitExecState st, MockWorld w, MockEntity e,
            double x, double y, double z, float yaw, float pitch, int flags
    ) {
        counter.incrementAndGet();
    }

    @Test
    void outlinesMultipleOversizedClusterMembersWithoutMethodNameCollisionsAndMatchesVanilla() throws Throwable {
        StringBuilder aBody = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            aBody.append("scoreboard players add #a s ").append((i % 5) + 1).append('\n');
        }
        aBody.append("function cco:b\n");
        StringBuilder bBody = new StringBuilder();
        for (int i = 0; i < 40; i++) {
            bBody.append("scoreboard players add #b s ").append((i % 3) + 1).append('\n');
        }
        bBody.append("return 77\n");

        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("cco:a", aBody.toString())
                .function("cco:b", bBody.toString())
                .function("cco:root", """
                        scoreboard players set #a s 0
                        scoreboard players set #b s 0
                        execute store result score #ret s run function cco:a
                        function cco:b
                        """)
                .build();

        ResourceId rootId = ResourceId.parse("cco:root");
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        ClusterPlanner.ClusterPlan plan = new ClusterPlanner()
                .plan(rootId, pack, lowerer, ea, cla, ClusterPlanner.MemberEligibility.ALLOW_ALL);
        assertNotNull(plan);
        assertEquals(3, plan.size());

        // Force tiny splitBudgetBytes = 400 so BOTH fn$1 (cco:a) AND fn$2 (cco:b) outline inside the SAME cluster class!
        ClusterBytecodeCompiler clusterCompiler = new ClusterBytecodeCompiler(MockRuntimeOps.abiSpec(), 400);
        CallSiteResolver failIfCalled = new CallSiteResolver() {
            @Override public MutableCallSite resolveDirectCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveTagCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId t) { throw new AssertionError(t); }
        };
        ClusterBytecodeCompiler.CompiledClusterArtifact art = clusterCompiler.compileCluster(plan, failIfCalled);
        assertNotNull(art);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        BytecodeAudit audit = auditClusterBytecode(art.bytecode());
        assertTrue(audit.methodNames().stream().anyMatch(m -> m.startsWith("fn$1$r")),
                "Oversized member fn$1 must outline with fn$1$r* prefix");
        assertTrue(audit.methodNames().stream().anyMatch(m -> m.startsWith("fn$2$r")),
                "Oversized member fn$2 must outline with fn$2$r* prefix");
        assertTrue(audit.invokedynamicNames().isEmpty(), "Zero INDY in fully-clustered call graph");

        // Verify execution matches VanillaReferenceInterpreter bit-for-bit!
        MockWorld refWorld = new MockWorld();
        MockEntity refP = refWorld.spawnEntity("minecraft:player", "P", 0, 64, 0);
        MockWorld jitWorld = refWorld.deepCopy();

        VanillaReferenceInterpreter.ExecResult refRes = new VanillaReferenceInterpreter(pack).execute(
                rootId, refWorld, refP, 0, 64, 0, 0, 0, VanillaReferenceInterpreter.ExecConfig.VANILLA_DEFAULT);

        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), MockRuntimeOps.abiSpec().plainMethodType());
        JitExecState st = new JitExecState();
        st.remainingQuota = 65536;
        loaded.plainEntry().invoke(st, jitWorld, jitWorld.allEntities().get(0), 0, 64, 0, 0f, 0f, 0);

        refWorld.assertEquivalentTo(jitWorld);
        assertEquals(refRes.hasReturned(), st.hasReturned);
        if (refRes.hasReturned()) {
            assertEquals(refRes.returnValue(), st.returnValue);
        }
    }

    @Test
    void selfRecursiveClusterEliminatesIndyAndPreservesSafeStackDepthTrampoline() throws Throwable {
        // Non-tail recursion (work after recursive call) so TailRecToLoopPass keeps CallInst(self)
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ccr:rec", """
                        execute if score #n s matches ..0 run return 0
                        scoreboard players remove #n s 1
                        function ccr:rec
                        scoreboard players add #post s 1
                        """)
                .build();

        ResourceId recId = ResourceId.parse("ccr:rec");
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);

        ClusterPlanner.ClusterPlan plan = new ClusterPlanner()
                .plan(recId, pack, lowerer, ea, cla, ClusterPlanner.MemberEligibility.ALLOW_ALL);
        assertNotNull(plan);
        assertEquals(List.of(recId), plan.members());

        CallSiteResolver failIfCalled = new CallSiteResolver() {
            @Override public MutableCallSite resolveDirectCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveTagCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId t) { throw new AssertionError(t); }
        };
        ClusterBytecodeCompiler.CompiledClusterArtifact art =
                new ClusterBytecodeCompiler(MockRuntimeOps.abiSpec()).compileCluster(plan, failIfCalled);
        assertNotNull(art);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        BytecodeAudit audit = auditClusterBytecode(art.bytecode());
        assertTrue(audit.intraInvokestaticTargets().contains("fn$0->fn$0"));
        assertTrue(audit.invokedynamicNames().isEmpty());

        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), MockRuntimeOps.abiSpec().plainMethodType());

        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        w.setScore("#n", "s", 12);
        w.setScore("#post", "s", 0);
        JitExecState st = new JitExecState();
        st.remainingQuota = 65536;
        loaded.plainEntry().invoke(st, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(0, w.getScore("#n", "s"));
        assertEquals(12, w.getScore("#post", "s"));
        assertEquals(0, st.callDepth, "callDepth must unwind cleanly to 0");
    }

    @Test
    void externalPlainEdgeWithPlainCallSlotEmitsZeroInvokedynamicAndSupportsMonomorphicSwapAndDepthFallback() throws Throwable {
        ResourceId rootId = ResourceId.parse("cps:root");
        ResourceId midId = ResourceId.parse("cps:mid");
        ResourceId opaqueId = ResourceId.parse("cps:opaque_ext");

        IrPack base = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("cps:mid", "scoreboard players add #acc s 5\n")
                .function("cps:root", """
                        function cps:mid
                        function cps:opaque_ext
                        """)
                .build();
        IrFunction opaqueExt = new IrFunction(opaqueId, FunctionKind.PLAIN, List.of(),
                Region.of(new IrOp.Intrinsic(OpRegistry.OPAQUE_ACTION, List.of(Expr.Const.ofString("ext_cmd")), -1, 1)),
                ConstPool.EMPTY);
        IrPack pack = base.toBuilder().addFunction(opaqueExt).build();

        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);
        ClusterPlanner.ClusterPlan plan = new ClusterPlanner()
                .plan(rootId, pack, lowerer, ea, cla, ClusterPlanner.MemberEligibility.ALLOW_ALL);
        assertNotNull(plan);
        assertEquals(List.of(rootId, midId), plan.members());

        AtomicInteger slowCalls = new AtomicInteger();
        AtomicInteger tier1Calls = new AtomicInteger();
        AtomicInteger tier2Calls = new AtomicInteger();
        PlainCallSlot extSlot = new PlainCallSlot((st, l, e, x, y, z, yaw, pitch, fl) -> slowCalls.incrementAndGet());

        CallSiteResolver slotResolver = new CallSiteResolver() {
            @Override public boolean supportsPlainCallSlots() { return true; }
            @Override public PlainCallSlot resolvePlainCallSlot(ResourceId target) {
                assertEquals(opaqueId, target);
                return extSlot;
            }
            @Override public MutableCallSite resolveDirectCallSite(ResourceId t) {
                throw new AssertionError("Direct MutableCallSite must NOT be resolved when PlainCallSlot is supported");
            }
            @Override public MutableCallSite resolveTagCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId t) { throw new AssertionError(t); }
        };

        ClusterBytecodeCompiler.CompiledClusterArtifact art =
                new ClusterBytecodeCompiler(MockRuntimeOps.abiSpec()).compileCluster(plan, slotResolver);
        assertNotNull(art);
        HiddenClassLoader.verifyBytecode(art.bytecode());

        BytecodeAudit audit = auditClusterBytecode(art.bytecode());
        assertTrue(audit.invokedynamicNames().isEmpty(),
                "Cluster with PlainCallSlot resolver must emit ZERO INVOKEDYNAMIC even for external plain edges!");
        assertTrue(audit.methodNames().contains("call$plainSlow"),
                "External PlainCallSlot call must emit shared call$plainSlow helper");
        assertTrue(audit.intraInvokestaticTargets().contains("fn$0->fn$1"));

        HiddenClassLoader.LoadedClass loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), MockRuntimeOps.abiSpec().plainMethodType());

        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);

        // 1. activeEntry == null -> dispatches via slowPath
        JitExecState st1 = new JitExecState();
        loaded.plainEntry().invoke(st1, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(1, slowCalls.get());
        assertEquals(0, tier1Calls.get());
        assertEquals(0, st1.callDepth);

        // 2. Arm activeEntry with Tier-1 entry -> monomorphic direct INVOKEINTERFACE, ZERO slowPath hits!
        extSlot.activeEntry = (st, l, e, x, y, z, yaw, pitch, fl) -> tier1Calls.incrementAndGet();
        loaded.plainEntry().invoke(st1, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(1, slowCalls.get());
        assertEquals(1, tier1Calls.get());
        assertEquals(0, st1.callDepth);

        // 3. Hot-swap activeEntry to Tier-2 entry -> immediate swap without recompiling caller!
        extSlot.activeEntry = (st, l, e, x, y, z, yaw, pitch, fl) -> tier2Calls.incrementAndGet();
        loaded.plainEntry().invoke(st1, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(1, slowCalls.get());
        assertEquals(1, tier1Calls.get());
        assertEquals(1, tier2Calls.get());

        // 4. Depth-limit fallback (safeStackDepth = 0): both activeEntry!=null and activeEntry==null hit heap queue!
        AtomicInteger heapQueueHits = new AtomicInteger();
        JitExecState stDepth = new JitExecState();
        stDepth.safeStackDepth = 0;
        stDepth.executionContext = (MockRuntimeOps.HeapQueueHandler)
                (st, target, l, e, x, y, z, yaw, pitch, fl, args) -> heapQueueHits.incrementAndGet();
        loaded.plainEntry().invoke(stDepth, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(2, heapQueueHits.get(), "Both intra-cluster fn$1 and external PlainCallSlot must hit heap-queue fallback");
        assertEquals(1, tier2Calls.get(), "Direct entry must NOT execute when enterCall() returns false");

        extSlot.activeEntry = null;
        loaded.plainEntry().invoke(stDepth, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(4, heapQueueHits.get(), "Unarmed PlainCallSlot with safeStackDepth=0 must also hit heap-queue fallback");
        assertEquals(1, slowCalls.get(), "slowPath must NOT execute when enterCall() returns false");
    }

    @Test
    void outlinedStandaloneFunctionUsesPlainCallSlotWithZeroInvokedynamic() throws Throwable {
        StringBuilder src = new StringBuilder();
        for (int i = 0; i < 35; i++) {
            src.append("scoreboard players add #p s 1\n");
        }
        src.append("function ops_out:leaf\n");
        IrPack pack = new McFunctionParser.PackSourceBuilder()
                .dummyObjective("s")
                .function("ops_out:leaf", "scoreboard players add #leaf s 10\n")
                .function("ops_out:caller", src.toString())
                .build();

        ResourceId callerId = ResourceId.parse("ops_out:caller");
        EffectAnalyzer ea = new EffectAnalyzer(pack);
        ContextLivenessAnalysis cla = new ContextLivenessAnalysis(pack, ea);
        SemanticToCfgLowerer lowerer = new SemanticToCfgLowerer(true, true, true, false, false, false);
        var lf = lowerer.lower(pack.function(callerId), pack, ea, cla);

        AtomicInteger activeHits = new AtomicInteger();
        PlainCallSlot leafSlot = new PlainCallSlot(
                (st, l, e, x, y, z, yaw, pitch, fl) -> activeHits.incrementAndGet(),
                (st, l, e, x, y, z, yaw, pitch, fl) -> { throw new AssertionError("Should hit armed activeEntry"); });

        CallSiteResolver resolver = new CallSiteResolver() {
            @Override public boolean supportsPlainCallSlots() { return true; }
            @Override public PlainCallSlot resolvePlainCallSlot(ResourceId target) { return leafSlot; }
            @Override public MutableCallSite resolveDirectCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveTagCallSite(ResourceId t) { throw new AssertionError(t); }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId t) { throw new AssertionError(t); }
        };

        var art = new com.mcfjit.jit.codegen.McfBytecodeCompiler(MockRuntimeOps.abiSpec(), 400)
                .compileOutlined(lf, resolver);
        HiddenClassLoader.verifyBytecode(art.bytecode());
        BytecodeAudit audit = auditClusterBytecode(art.bytecode());
        assertTrue(audit.invokedynamicNames().isEmpty(),
                "Outlined standalone function calling plain target must emit ZERO INVOKEDYNAMIC");
        assertTrue(audit.methodNames().contains("call$plainSlow"));

        var loaded = HiddenClassLoader.defineHidden(
                art.bytecode(), art.constPool(), art.entryMethodName(), MockRuntimeOps.abiSpec().plainMethodType());
        MockWorld w = new MockWorld();
        MockEntity p = w.spawnEntity("minecraft:player", "P", 0, 64, 0);
        JitExecState st = new JitExecState();
        loaded.plainEntry().invoke(st, w, p, 0, 64, 0, 0f, 0f, 0);
        assertEquals(35, w.getScore("#p", "s"));
        assertEquals(1, activeHits.get());
        assertEquals(0, st.callDepth);
    }
}
