package com.mcfjit.jit.codegen;

import com.mcfjit.ir.lower.LoweredFunction;
import com.mcfjit.ir.lower.NonPropLoopAnalyzer;
import com.mcfjit.ir.model.ConstPool;
import com.mcfjit.ir.model.ResourceId;
import com.mcfjit.ir.pass.ClusterPlanner;
import com.mcfjit.jit.abi.PlainCallSlot;
import com.mcfjit.jit.abi.RuntimeAbiSpec;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.MethodTooLargeException;

import java.lang.invoke.MutableCallSite;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles a {@link ClusterPlanner.ClusterPlan} of static {@code PLAIN} functions into ONE
 * unloadable non-{@code STRONG} HiddenClass ({@code GenCluster$<root>$<seq>}) implementing
 * {@link com.mcfjit.jit.abi.CompiledPlainEntry}.
 * <p>
 * Key properties:
 * <ul>
 *   <li>Every member {@code i = 0..m-1} is emitted as {@code private static void fn$<i>(...)}
 *       with the standard 9-argument {@code plainMethodDesc()} ABI.</li>
 *   <li>Every intra-cluster {@code Callee.Direct} call emits direct {@code INVOKESTATIC <cluster>.fn$<j>(...)V}
 *       with exact {@code enterCall}/{@code exitCall}/{@code call$fb}, {@code QuotaCheck},
 *       {@code hasReturned}, and {@code SlotFlush}/{@code SlotLoad} semantics — ZERO {@code INVOKEDYNAMIC},
 *       ZERO {@code MutableCallSite}, ZERO {@code SwitchPoint}, ZERO {@code LambdaForm}, and
 *       ZERO per-edge {@code $runChecked}, even in HotSpot C1 Tier-3!</li>
 *   <li>Oversized members exceeding {@code splitBudgetBytes} are outlined cleanly inside the SAME
 *       cluster HiddenClass via {@link CfgMethodOutliner} using per-member prefixes
 *       ({@code fn$<i>$r0}, {@code fn$<i>$disp$0}, {@code fn$<i>$flush}) with zero name collisions.</li>
 *   <li>Only root {@code fn$0} is wrapped in {@code $runChecked} (and {@code invoke(...)} delegates
 *       directly to {@code $runChecked} for safe fault demote).</li>
 *   <li>Preserves {@code @Stable ConstantDynamic} by ensuring merged {@link ConstPool} never exceeds
 *       {@link ExprBytecodeEmitter#INDEXED_CONST_POOL_THRESHOLD} (trimming tail members if needed).</li>
 * </ul>
 */
public final class ClusterBytecodeCompiler {

    private static final AtomicInteger CLUSTER_SEQ = new AtomicInteger(1);

    private final McfBytecodeCompiler compiler;

    public record CompiledClusterArtifact(
            ResourceId rootId,
            List<ResourceId> members,
            String classInternalName,
            String entryMethodName,
            byte[] bytecode,
            ConstPool constPool,
            int methodCount,
            Map<String, Integer> methodBytecodeSizes
    ) {}

    public ClusterBytecodeCompiler(RuntimeAbiSpec abi) {
        this(new McfBytecodeCompiler(abi, McfBytecodeCompiler.DEFAULT_SPLIT_BUDGET_BYTES));
    }

    public ClusterBytecodeCompiler(RuntimeAbiSpec abi, int splitBudgetBytes) {
        this(new McfBytecodeCompiler(abi, splitBudgetBytes));
    }

    public ClusterBytecodeCompiler(McfBytecodeCompiler compiler) {
        this.compiler = Objects.requireNonNull(compiler, "compiler");
    }

    public RuntimeAbiSpec abi() {
        return compiler.abi();
    }

    public int splitBudgetBytes() {
        return compiler.splitBudgetBytes();
    }

    /**
     * Compiles {@code plan} into a single unloadable cluster HiddenClass.
     * Returns {@code null} if the cluster cannot stay below {@code INDEXED_CONST_POOL_THRESHOLD}
     * with at least one intra-cluster call edge.
     */
    public CompiledClusterArtifact compileCluster(
            ClusterPlanner.ClusterPlan plan,
            CallSiteResolver resolver
    ) {
        return compileCluster(plan, resolver, Map.of());
    }

    /**
     * Compiles {@code plan} with optional per-member non-propagating loop IDs (discovered from IR).
     */
    public CompiledClusterArtifact compileCluster(
            ClusterPlanner.ClusterPlan plan,
            CallSiteResolver resolver,
            Map<ResourceId, Set<Integer>> nonPropLoopIdsByMember
    ) {
        Objects.requireNonNull(plan, "plan");
        Objects.requireNonNull(resolver, "resolver");

        List<ResourceId> members = plan.members();
        List<LoweredFunction> loweredMembers = plan.loweredMembers();
        int activeCount = members.size();

        // Trim tail members if actual merged ConstPool ever exceeds INDEXED_CONST_POOL_THRESHOLD
        // so @Stable ConstantDynamic is NEVER degraded!
        while (activeCount >= 1) {
            List<ResourceId> activeMembers = (activeCount == members.size())
                    ? members : members.subList(0, activeCount);
            List<LoweredFunction> activeLowered = (activeCount == loweredMembers.size())
                    ? loweredMembers : loweredMembers.subList(0, activeCount);

            CompiledClusterArtifact art = tryEmitCluster(
                    plan.rootId(), activeMembers, activeLowered, resolver, nonPropLoopIdsByMember);
            if (art == null) {
                return null;
            }
            if (art.constPool().size() <= ExprBytecodeEmitter.INDEXED_CONST_POOL_THRESHOLD) {
                return art;
            }
            if (activeCount <= 1) {
                return null;
            }
            // Drop the last quarter (at least 1 member) and retry cleanly
            int drop = Math.max(1, activeCount / 4);
            activeCount = Math.max(1, activeCount - drop);
        }
        return null;
    }

    private CompiledClusterArtifact tryEmitCluster(
            ResourceId rootId,
            List<ResourceId> members,
            List<LoweredFunction> loweredMembers,
            CallSiteResolver resolver,
            Map<ResourceId, Set<Integer>> nonPropLoopIdsByMember
    ) {
        int m = members.size();
        Map<ResourceId, String> intraTargets = new LinkedHashMap<>(m * 2);
        for (int i = 0; i < m; i++) {
            intraTargets.put(members.get(i), "fn$" + i);
        }

        // Ensure at least one intra-cluster edge still exists after any tail trimming
        boolean hasIntraEdge = false;
        outer:
        for (LoweredFunction lf : loweredMembers) {
            for (var bb : lf.blocks()) {
                for (var inst : bb.instructions()) {
                    if (inst instanceof com.mcfjit.ir.lower.LoweredInst.CallInst ci
                            && ci.target() instanceof com.mcfjit.ir.model.Callee.Direct d
                            && intraTargets.containsKey(d.target())) {
                        hasIntraEdge = true;
                        break outer;
                    }
                }
            }
        }
        if (!hasIntraEdge) {
            return null;
        }

        RuntimeAbiSpec abi = compiler.abi();
        String plainDesc = abi.plainMethodDesc();
        int budget = compiler.splitBudgetBytes();
        String className = makeClusterClassName(rootId);
        CallSiteResolver probeResolver = probeResolver(abi, resolver);

        @SuppressWarnings("unchecked")
        Map<Integer, int[]>[] nonPropMaps = new Map[m];
        CfgMethodOutliner.OutlinedMemberPlan[] outlinedPlans = new CfgMethodOutliner.OutlinedMemberPlan[m];

        // Phase 1: Lightweight ClassWriter(0) probe per member to detect oversized members and
        // pre-plan collision-free CFG region outlining before emitting the final COMPUTE_FRAMES class.
        for (int i = 0; i < m; i++) {
            ResourceId mid = members.get(i);
            LoweredFunction lf = loweredMembers.get(i);
            Set<Integer> knownNonProp = nonPropLoopIdsByMember != null
                    ? nonPropLoopIdsByMember.getOrDefault(mid, Set.of())
                    : Set.of();
            Map<Integer, int[]> nonPropMap = NonPropLoopAnalyzer.computeNonPropLoopsFromLowered(lf, knownNonProp);
            nonPropMaps[i] = nonPropMap;

            String entryName = "fn$" + i;
            if (!fitsInSingleMethod(className, entryName, plainDesc, lf, nonPropMap, probeResolver, intraTargets, budget)) {
                outlinedPlans[i] = CfgMethodOutliner.planOutlinedMember(
                        compiler, lf, probeResolver, className, entryName, budget, nonPropMap, intraTargets);
            }
        }

        // Phase 2: Emit all members into ONE SafeClassWriter(COMPUTE_FRAMES) with ONE shared ConstPool!
        ConstPool.Builder pool = ConstPool.builder();
        ClassEmitState classState = new ClassEmitState(className, false);
        ClassWriter cw = new SafeClassWriter();
        cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object",
                McfBytecodeCompiler.entryInterfaces(false));
        cw.visitSource(loweredMembers.get(0).sourceFile(), null);

        for (int i = 0; i < m; i++) {
            String entryName = "fn$" + i;
            if (outlinedPlans[i] != null) {
                CfgMethodOutliner.emitPlannedMemberIntoClass(
                        cw, compiler, outlinedPlans[i], resolver, pool, classState, entryName, budget, intraTargets);
            } else {
                compiler.emitLoweredMethod(
                        cw, ACC_PRIVATE | ACC_STATIC, entryName, plainDesc, false,
                        loweredMembers.get(i), pool, resolver, -1, -1, false,
                        nonPropMaps[i], classState, 0, null, false, null, false, intraTargets);
            }
        }

        // Single top-level $runChecked wrapping fn$0, and CompiledPlainEntry.invoke delegating to $runChecked!
        McfBytecodeCompiler.emitEntryBridges(cw, className, "fn$0", plainDesc, false, abi, true);
        compiler.emitPendingClassHelpers(cw, classState);
        cw.visitEnd();

        byte[] bytes = cw.toByteArray();
        Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
        return new CompiledClusterArtifact(
                rootId,
                List.copyOf(members),
                className,
                "fn$0",
                bytes,
                pool.build(),
                sizes.size(),
                sizes
        );
    }

    private boolean fitsInSingleMethod(
            String className,
            String entryName,
            String plainDesc,
            LoweredFunction lf,
            Map<Integer, int[]> nonPropMap,
            CallSiteResolver resolver,
            Map<ResourceId, String> intraTargets,
            int splitBudgetBytes
    ) {
        try {
            ConstPool.Builder probePool = ConstPool.builder();
            ClassEmitState probeState = new ClassEmitState(className, false);
            ClassWriter cw = new SafeClassWriter(0, null);
            cw.visit(V21, ACC_PUBLIC | ACC_FINAL | ACC_SUPER, className, null, "java/lang/Object", null);
            compiler.emitLoweredMethod(
                    cw, ACC_PRIVATE | ACC_STATIC, entryName, plainDesc, false,
                    lf, probePool, resolver, -1, -1, false,
                    nonPropMap, probeState, 0, null, false, null, false, intraTargets);
            cw.visitEnd();
            byte[] bytes = cw.toByteArray();
            Map<String, Integer> sizes = HiddenClassLoader.measureMethodBytecodeSizes(bytes);
            return sizes.getOrDefault(entryName, 0) <= splitBudgetBytes;
        } catch (MethodTooLargeException tooLarge) {
            return false;
        }
    }

    private static CallSiteResolver probeResolver(RuntimeAbiSpec abi, CallSiteResolver realResolver) {
        MutableCallSite plainCs = new MutableCallSite(abi.plainMethodType());
        MutableCallSite macroCs = new MutableCallSite(abi.macroMethodType());
        boolean usePlainSlots = realResolver != null && realResolver.supportsPlainCallSlots();
        PlainCallSlot dummySlot = usePlainSlots
                ? new PlainCallSlot((st, l, e, x, y, z, yaw, pitch, fl) -> {})
                : null;
        return new CallSiteResolver() {
            @Override public MutableCallSite resolveDirectCallSite(ResourceId target) { return plainCs; }
            @Override public MutableCallSite resolveTagCallSite(ResourceId tagId) { return plainCs; }
            @Override public MutableCallSite resolveMacroCallSite(ResourceId target) { return macroCs; }
            @Override public boolean supportsPlainCallSlots() { return usePlainSlots; }
            @Override public PlainCallSlot resolvePlainCallSlot(ResourceId target) { return dummySlot; }
        };
    }

    static String makeClusterClassName(ResourceId rootId) {
        return HiddenClassLoader.GENERATED_PACKAGE_PREFIX
                + "GenCluster$" + McfBytecodeCompiler.sanitizeName(rootId.namespace())
                + "$" + McfBytecodeCompiler.sanitizeName(rootId.path())
                + "$" + CLUSTER_SEQ.getAndIncrement();
    }
}
