package com.mcfjit.ir.pass;

import com.mcfjit.ir.analysis.AnalysisManager;
import com.mcfjit.ir.analysis.EffectAnalyzer;
import com.mcfjit.ir.analysis.EffectSummary;
import com.mcfjit.ir.analysis.EntityEffect;
import com.mcfjit.ir.model.*;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Stateless Redundant Synchronization Fence Elimination pass (replaces IR v1's {@code EntityFieldBatchPass}
 * and {@code EntityFieldBatchWrite} IR node!).
 * <p>
 * Delegates observer/fence-blocking legality exclusively to {@link EffectSummary#blocksFence(EntityEffect)}.
 */
public final class RedundantFenceElimPass implements IrPass {

    public record FenceElimResult(IrPack pack, int eliminatedSyncs) {}

    @Override
    public String name() {
        return "RedundantFenceElim";
    }

    @Override
    public IrPack run(IrPack pack) {
        return runWithStats(pack, null).pack();
    }

    @Override
    public IrPack run(IrPack pack, AnalysisManager analyses) {
        return runWithStats(pack, analyses).pack();
    }

    @Override
    public IrPack runOnFunction(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        return runWithStats(pack, targetId, analyses).pack();
    }

    public FenceElimResult runWithStats(IrPack pack, AnalysisManager analyses) {
        return runWithStats(pack, null, analyses);
    }

    public FenceElimResult runWithStats(IrPack pack, ResourceId targetId, AnalysisManager analyses) {
        if (targetId != null) {
            IrFunction fn = pack.function(targetId);
            if (fn == null || fn.kind() == FunctionKind.DYNAMIC_MACRO || !containsSyncFence(fn.body())) {
                return new FenceElimResult(pack, 0);
            }
            EffectAnalyzer effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            int[] counter = new int[1];
            Region opt = elimRegion(fn.body(), effects, counter);
            if (counter[0] <= 0) return new FenceElimResult(pack, 0);
            Map<ResourceId, IrFunction> out = new LinkedHashMap<>(pack.functions());
            out.put(targetId, fn.withBody(opt));
            return new FenceElimResult(pack.withFunctions(out), counter[0]);
        }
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
            if (effects == null) {
                effects = analyses != null ? analyses.effects(pack) : new EffectAnalyzer(pack);
            }
            anyCandidate = true;
            int[] counter = new int[1];
            Region opt = elimRegion(fn.body(), effects, counter);
            eliminated += counter[0];
            out.put(e.getKey(), fn.withBody(opt));
        }
        return new FenceElimResult(anyCandidate && eliminated > 0 ? pack.withFunctions(out) : pack, eliminated);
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

        // Track per-target dirty field bitmasks prior to each sync fence (aligned with CfgFenceElimPass)
        boolean[] drop = new boolean[ops.size()];
        Map<Object, Long> dirtyMasks = new HashMap<>();
        long wildcardDirtyMask = 0L;
        boolean anyUnsyncedWrite = false;
        // Track which unmodified Local (if any) currently aliases CTX_EXECUTOR, so redundant
        // `WriteState(CTX_EXECUTOR, Load(elemLocal))` left by ForEachFusion still allows coalescing
        // while true CTX_EXECUTOR rebindings to a different/mutated local strictly block elimination!
        Integer currentSelfLocal = null;

        for (int i = 0; i < ops.size(); i++) {
            IrOp op = ops.get(i);
            if (op instanceof IrOp.WriteState ws) {
                if (ws.target() instanceof StateLoc.EntityField ef) {
                    Object key = entityKeyOfRef(ef.entity());
                    long bits = ef.field().bitMask();
                    anyUnsyncedWrite = true;
                    if (key != null) {
                        dirtyMasks.put(key, dirtyMasks.getOrDefault(key, wildcardDirtyMask) | bits);
                    } else {
                        wildcardDirtyMask |= bits;
                        dirtyMasks.replaceAll((k, v) -> v | bits);
                    }
                    continue;
                } else if (ws.target() instanceof StateLoc.EntityPath ep) {
                    Object key = entityKeyOfRef(ep.entity());
                    anyUnsyncedWrite = true;
                    if (key != null) {
                        dirtyMasks.put(key, -1L);
                    } else {
                        wildcardDirtyMask = -1L;
                        dirtyMasks.replaceAll((k, v) -> -1L);
                    }
                    continue;
                } else if (ws.target() instanceof StateLoc.EntityTag et) {
                    Object key = entityKeyOfRef(et.entity());
                    long bits = EntityFieldId.TAGS.bitMask();
                    anyUnsyncedWrite = true;
                    if (key != null) {
                        dirtyMasks.put(key, dirtyMasks.getOrDefault(key, wildcardDirtyMask) | bits);
                    } else {
                        wildcardDirtyMask |= bits;
                        dirtyMasks.replaceAll((k, v) -> v | bits);
                    }
                    continue;
                } else if (ws.target().equals(StateLoc.CTX_EXECUTOR)) {
                    Integer nextSelfLocal = (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l)
                            ? Integer.valueOf(l.id()) : null;
                    boolean sameSelf = (ws.value() instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR))
                            || (nextSelfLocal != null && nextSelfLocal.equals(currentSelfLocal));
                    if (!sameSelf) {
                        dirtyMasks.put(EntityRef.SELF, anyUnsyncedWrite ? -1L : wildcardDirtyMask);
                        currentSelfLocal = nextSelfLocal;
                    }
                    continue;
                } else if (ws.target() instanceof StateLoc.Local l) {
                    dirtyMasks.put(Integer.valueOf(l.id()), anyUnsyncedWrite ? -1L : wildcardDirtyMask);
                    if (currentSelfLocal != null && currentSelfLocal.intValue() == l.id()) {
                        currentSelfLocal = null;
                    }
                    continue;
                }
            } else if (op instanceof IrOp.Intrinsic intr && intr.dstLocal() >= 0) {
                dirtyMasks.put(Integer.valueOf(intr.dstLocal()), anyUnsyncedWrite ? -1L : wildcardDirtyMask);
                if (currentSelfLocal != null && currentSelfLocal.intValue() == intr.dstLocal()) {
                    currentSelfLocal = null;
                }
            } else if (!(op instanceof IrOp.Intrinsic)) {
                // Control-flow / calls / loops may mutate arbitrary entity fields without an inline sync
                anyUnsyncedWrite = true;
                wildcardDirtyMask = -1L;
                dirtyMasks.replaceAll((k, v) -> -1L);
                currentSelfLocal = null;
            }

            Object syncTarget = extractSyncTarget(op);
            if (syncTarget != null) {
                long dirtyMask = dirtyMasks.containsKey(syncTarget) ? dirtyMasks.get(syncTarget) : -1L;
                EntityEffect dirty = EntityEffect.writeFields(-1L, dirtyMask, !EntityRef.SELF.equals(syncTarget));
                if (isRedundantSync(ops, i, syncTarget, dirty, currentSelfLocal, effects)) {
                    drop[i] = true;
                    counter[0]++;
                } else {
                    dirtyMasks.put(syncTarget, 0L);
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
            EntityEffect initialDirty,
            Integer initialSelfLocal,
            EffectAnalyzer effects
    ) {
        EntityEffect accumDirty = initialDirty;
        Integer curSelfLocal = initialSelfLocal;
        for (int j = syncIdx + 1; j < ops.size(); j++) {
            IrOp next = ops.get(j);

            // Found a later sync fence on the EXACT same entity -> earlier sync is redundant!
            Object nextSync = extractSyncTarget(next);
            if (nextSync != null) {
                if (Objects.equals(nextSync, syncTarget)) {
                    return true;
                }
                continue;
            }

            switch (next) {
                case IrOp.If ignored -> { return false; }
                case IrOp.Switch ignored -> { return false; }
                case IrOp.Loop ignored -> { return false; }
                case IrOp.LoopControl ignored -> { return false; }
                case IrOp.Return ignored -> { return false; }
                case IrOp.ForEachEntity ignored -> { return false; }
                case IrOp.CaptureResult ignored -> { return false; }
                case IrOp.Call ignored -> { return false; }
                case IrOp.WriteState ws -> {
                    if (ws.target() instanceof StateLoc.EntityField ef) {
                        // Check BOTH value AND target resolution effects (aligned with CfgFenceElimPass)
                        if (effects.analyzeOp(ws).blocksFence(accumDirty)) return false;
                        Object key = entityKeyOfRef(ef.entity());
                        if (key == null || Objects.equals(key, syncTarget)) {
                            accumDirty = accumDirty.merge(EntityEffect.writeFields(
                                    -1L, ef.field().bitMask(), !EntityRef.SELF.equals(syncTarget)));
                        }
                        break;
                    }
                    if (ws.target().equals(StateLoc.CTX_EXECUTOR) && syncTarget.equals(EntityRef.SELF)) {
                        // Rebinding CTX_EXECUTOR changes @s unless it is a pure no-op self-copy or
                        // rewrites the EXACT same unmodified local that CTX_EXECUTOR already holds!
                        if (ws.value() instanceof Expr.Load ld && ld.loc().equals(StateLoc.CTX_EXECUTOR)) {
                            break;
                        }
                        if (ws.value() instanceof Expr.Load ld && ld.loc() instanceof StateLoc.Local l
                                && curSelfLocal != null && curSelfLocal.intValue() == l.id()) {
                            break;
                        }
                        return false;
                    }
                    if (ws.target() instanceof StateLoc.Local l) {
                        if (Integer.valueOf(l.id()).equals(syncTarget)) {
                            return false;
                        }
                        if (curSelfLocal != null && curSelfLocal.intValue() == l.id()) {
                            curSelfLocal = null;
                        }
                    }
                    if (effects.analyzeOp(ws).blocksFence(accumDirty)) return false;
                }
                case IrOp.Intrinsic intr -> {
                    if (intr.dstLocal() >= 0) {
                        if (Integer.valueOf(intr.dstLocal()).equals(syncTarget)) return false;
                        if (curSelfLocal != null && curSelfLocal.intValue() == intr.dstLocal()) {
                            curSelfLocal = null;
                        }
                    }
                    EffectSummary eff = effects.analyzeOp(intr);
                    if (eff.blocksFence(accumDirty)) return false;
                    if (intr.desc().category() == OpDesc.OpCategory.MACRO_TEMPLATE
                            && (accumDirty.writeFieldMask() & (EntityFieldId.ALL_POS_MASK | EntityFieldId.ALL_ROT_MASK)) != 0L) {
                        return false;
                    }
                }
            }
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
        return switch (ref) {
            case EntityRef.Self ignored -> EntityRef.SELF;
            case EntityRef.EntityLocal el -> Integer.valueOf(el.localIndex());
            case EntityRef.MacroEntity ignored -> null;
            case EntityRef.SingleSelector ignored -> null;
        };
    }
}
