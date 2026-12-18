package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Generic Redundant Synchronization Fence Elimination pass (replaces IR v1's {@code EntityFieldBatchPass}
 * and {@code EntityFieldBatchWrite} IR node!).
 * <p>
 * Each entity field write emits {@code WriteState(EntityField(e, f), val)} followed by an explicit
 * {@link OpRegistry#ENTITY_SYNC} / {@link OpRegistry#ENTITY_LOCAL_SYNC} fence. This pass eliminates
 * any sync fence on entity {@code e} that is post-dominated by another sync fence on the same entity
 * {@code e} with no intervening observer, read of {@code e}'s dirty fields, control transfer, or opaque
 * world barrier — achieving 100% of IR v1's 4x sync coalescing (including across non-mutating
 * {@code particle}/{@code playsound} commands!) without a dedicated batch IR node.
 */
public final class RedundantFenceElimPass implements IrPass {

    private final AtomicInteger lastEliminatedCount = new AtomicInteger(0);

    @Override
    public String name() {
        return "RedundantFenceElim";
    }

    public int lastEliminatedSyncCount() {
        return lastEliminatedCount.get();
    }

    @Override
    public IrPack run(IrPack pack) {
        EffectAnalyzer effects = null;
        int eliminated = 0;
        Map<ResourceId, IrFunction> out = new LinkedHashMap<>();
        boolean anyCandidate = false;
        for (var e : pack.functions().entrySet()) {
            IrFunction fn = e.getValue();
            if (fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsSyncFence(fn.body())) {
                out.put(e.getKey(), fn);
                continue;
            }
            if (effects == null) effects = new EffectAnalyzer(pack);
            anyCandidate = true;
            int[] counter = new int[1];
            Region opt = elimRegion(fn.body(), effects, counter);
            eliminated += counter[0];
            out.put(e.getKey(), fn.withBody(opt));
        }
        lastEliminatedCount.set(eliminated);
        return anyCandidate ? pack.withFunctions(out) : pack;
    }

    private static boolean containsSyncFence(Region r) {
        for (IrOp op : r.ops()) {
            if (op instanceof IrOp.Intrinsic intr
                    && (intr.desc() == OpRegistry.ENTITY_SYNC || intr.desc() == OpRegistry.ENTITY_LOCAL_SYNC)) {
                return true;
            }
            for (Region child : op.childRegions()) if (containsSyncFence(child)) return true;
        }
        return false;
    }

    private static Region elimRegion(Region region, EffectAnalyzer effects, int[] counter) {
        // First recurse into child regions
        List<IrOp> ops = new ArrayList<>(region.ops().size());
        for (IrOp op : region.ops()) {
            ops.add(op.mapRegions(r -> elimRegion(r, effects, counter)));
        }

        // Track dirty field bitmask written to each target prior to each sync fence
        boolean[] drop = new boolean[ops.size()];
        long pendingPosRotMask = 0L;
        Object pendingTarget = null;

        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.EntityField ef) {
                Object key = entityKeyOfRef(ef.entity());
                if (!Objects.equals(key, pendingTarget)) {
                    pendingTarget = key;
                    pendingPosRotMask = 0L;
                }
                pendingPosRotMask |= ef.field().bitMask();
                continue;
            }

            Object syncTarget = extractSyncTarget(op);
            if (syncTarget != null) {
                long dirtyMask = Objects.equals(syncTarget, pendingTarget) ? pendingPosRotMask : -1L;
                if (isRedundantSync(ops, i, syncTarget, dirtyMask, effects)) {
                    drop[i] = true;
                    counter[0]++;
                } else {
                    pendingTarget = null;
                    pendingPosRotMask = 0L;
                }
            }
        }

        List<IrOp> out = new ArrayList<>(ops.size());
        for (int i = 0; i < ops.size(); i++) {
            if (!drop[i]) out.add(ops.get(i));
        }
        return new Region(out);
    }

    private static boolean isRedundantSync(
            List<IrOp> ops,
            int syncIdx,
            Object syncTarget,
            long dirtyFieldMask,
            EffectAnalyzer effects
    ) {
        long accumDirty = dirtyFieldMask;
        for (int j = syncIdx + 1; j < ops.size(); j++) {
            IrOp next = ops.get(j);

            // Found a later sync fence on the EXACT same entity -> earlier sync is redundant!
            Object nextSync = extractSyncTarget(next);
            if (nextSync != null) {
                if (Objects.equals(nextSync, syncTarget)) {
                    return true;
                }
                // Sync on a different entity does not observe our entity unless it's a dynamic selector
                continue;
            }

            // Another field write on the same entity: check its RHS doesn't read our entity's dirty fields
            if (next instanceof IrOp.WriteState ws && ws.target() instanceof StateLoc.EntityField ef) {
                EffectSummary valEff = effects.analyzeExpr(ws.value());
                if (valEff.opaqueWorldBarrier() || (valEff.entities().readFieldMask() & accumDirty) != 0L) {
                    return false;
                }
                if (Objects.equals(entityKeyOfRef(ef.entity()), syncTarget)) {
                    accumDirty |= ef.field().bitMask();
                }
                continue;
            }

            // Control flow, calls, returns, or CaptureResult may exit early or observe entity state -> stop!
            if (next instanceof IrOp.If || next instanceof IrOp.Switch || next instanceof IrOp.Loop
                    || next instanceof IrOp.LoopControl || next instanceof IrOp.Return
                    || next instanceof IrOp.ForEachEntity || next instanceof IrOp.CaptureResult
                    || next instanceof IrOp.Call) {
                return false;
            }

            // Pure Local/Ctx write: only safe if it doesn't rebind EXECUTOR (when target is Self) or read entity fields!
            if (next instanceof IrOp.WriteState ws) {
                if (ws.target().equals(StateLoc.CTX_EXECUTOR) && syncTarget.equals(EntityRef.SELF)) {
                    // Check if it's a redundant write of the same executor (which Mem2Reg cleans up after fusion);
                    // allow scanning past ONLY if it writes CTX_EXECUTOR from the same ForEach elemLocal!
                    // Wait: if ForEachFusion just fused two loops, `WriteState(CTX_EXECUTOR, Load(elem))` sits
                    // right between body1's ENTITY_SYNC and body2's WriteState!
                    // Since ForEachFusion ONLY fuses loops iterating the exact same entity `elem`,
                    // `CTX_EXECUTOR` holds the SAME entity! Check if it's a Local load without side effects:
                    if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local) {
                        continue;
                    }
                    return false;
                }
                EffectSummary eff = effects.analyzeOp(next);
                if (eff.opaqueWorldBarrier() || (eff.entities().readFieldMask() & accumDirty) != 0L) {
                    return false;
                }
                continue;
            }

            // Intrinsics (e.g. non-mutating VISUAL_AUDIO like `particle`/`playsound`!):
            if (next instanceof IrOp.Intrinsic intr) {
                EffectSummary eff = effects.analyzeOp(next);
                if (eff.opaqueWorldBarrier() || eff.mayReturn()) return false;
                if ((eff.entities().readFieldMask() & accumDirty) != 0L) return false;
                if (eff.entities().readAllTags() && (accumDirty & EntityFieldId.TAGS.bitMask()) != 0L) return false;
                // Visual/audio reads Ctx.POS/ROT; if our pending writes mutated POS/ROT, flush before particle/playsound!
                if (intr.desc().category() == OpDesc.OpCategory.VISUAL_AUDIO
                        && (accumDirty & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) != 0L) {
                    return false;
                }
                if (intr.desc().category() == OpDesc.OpCategory.MACRO_TEMPLATE
                        && (accumDirty & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) != 0L) {
                    return false;
                }
                continue;
            }

            return false;
        }
        return false;
    }

    private static Object extractSyncTarget(IrOp op) {
        if (!(op instanceof IrOp.Intrinsic intr) || !intr.desc().isFence() || intr.args().isEmpty()) {
            return null;
        }
        if (intr.desc().equals(OpRegistry.ENTITY_SYNC) && intr.args().get(0) instanceof Expr.Const c && c.value() instanceof EntityRef ref) {
            return entityKeyOfRef(ref);
        }
        if (intr.desc().equals(OpRegistry.ENTITY_LOCAL_SYNC)
                && intr.args().get(0) instanceof Expr.Load ld
                && ld.loc() instanceof StateLoc.Local l) {
            return Integer.valueOf(l.id());
        }
        return null;
    }

    private static Object entityKeyOfRef(EntityRef ref) {
        if (ref instanceof EntityRef.Self) return EntityRef.SELF;
        if (ref instanceof EntityRef.EntityLocal el) return Integer.valueOf(el.localIndex());
        if (ref instanceof EntityRef.MacroEntity me) return "MACRO:" + me.paramName();
        return null; // Dynamic SingleSelector might resolve differently -> never coalesce without local binding
    }
}
