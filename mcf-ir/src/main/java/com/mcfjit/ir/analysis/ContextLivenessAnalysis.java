package com.mcfjit.ir.analysis;

import com.mcfjit.ir.model.*;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 5D backward context liveness analysis ({@code executor, pos, rot, dim, anchor})
 * across regions and the interprocedural call graph.
 */
public final class ContextLivenessAnalysis {

    private final Map<ResourceId, Integer> liveInByFunction;
    private final EffectAnalyzer effects;

    public ContextLivenessAnalysis(IrPack pack, EffectAnalyzer effects) {
        this.effects = effects;
        this.liveInByFunction = computeLiveIn(pack, effects);
    }

    public int liveInMask(ResourceId fnId) {
        return liveInByFunction.getOrDefault(fnId, CtxDelta.CTX_ALL);
    }

    public Map<ResourceId, Integer> allLiveInMasks() {
        return Collections.unmodifiableMap(liveInByFunction);
    }

    /**
     * Computes which 5D context bits are read inside {@code region} before being overwritten.
     */
    public int liveInRegion(Region region) {
        return computeRegionLiveIn(region, liveInByFunction, effects);
    }

    private static Map<ResourceId, Integer> computeLiveIn(IrPack pack, EffectAnalyzer effects) {
        Map<ResourceId, Integer> live = new LinkedHashMap<>();
        for (ResourceId id : pack.functions().keySet()) {
            live.put(id, 0);
        }
        boolean changed = true;
        int iter = 0;
        while (changed && iter++ < 64) {
            changed = false;
            for (IrFunction fn : pack.functions().values()) {
                int mask = fn.kind() == FunctionKind.DYNAMIC_MACRO
                        ? CtxDelta.CTX_ALL
                        : computeRegionLiveIn(fn.body(), live, effects);
                if (mask != live.get(fn.id())) {
                    live.put(fn.id(), mask);
                    changed = true;
                }
            }
        }
        return live;
    }

    private static int computeRegionLiveIn(Region region, Map<ResourceId, Integer> fnLive, EffectAnalyzer effects) {
        int live = 0;
        // Backward pass over statements (note: scopes restore ctx on exit, so statements don't kill
        // outer ctx for subsequent statements unless TailLoop mutates ctx in place)
        for (int i = region.ops().size() - 1; i >= 0; i--) {
            IrOp op = region.ops().get(i);
            live = transferOp(op, live, fnLive, effects);
        }
        return live;
    }

    private static int transferOp(IrOp op, int liveAfter, Map<ResourceId, Integer> fnLive, EffectAnalyzer effects) {
        return switch (op) {
            case IrOp.CtxScope c -> {
                int bodyLive = computeRegionLiveIn(c.body(), fnLive, effects);
                int needFromOuter = (bodyLive & ~c.delta().writtenCtxMask()) | c.delta().readCtxMask();
                yield liveAfter | needFromOuter;
            }
            case IrOp.ForkScope f -> {
                int bodyLive = computeRegionLiveIn(f.body(), fnLive, effects);
                int overridden = CtxDelta.CTX_EXECUTOR | (f.atEntity() ? (CtxDelta.CTX_POS | CtxDelta.CTX_ROT | CtxDelta.CTX_DIM) : 0);
                int selNeed = f.onRelation() != null
                        ? CtxDelta.CTX_EXECUTOR
                        : EffectAnalyzer.selectorReadEffect(f.selector()).ctxReadMask();
                yield liveAfter | selNeed | (bodyLive & ~overridden);
            }
            case IrOp.ScoreSwitch sw -> {
                int acc = liveAfter | effects.analyzeOp(sw).ctxReadMask();
                for (IrOp.SwitchCase sc : sw.cases()) acc |= computeRegionLiveIn(sc.body(), fnLive, effects);
                acc |= computeRegionLiveIn(sw.defaultBody(), fnLive, effects);
                yield acc;
            }
            case IrOp.VisualAudioCmd ignored -> liveAfter | EffectSummary.AUDIO_VISUAL_ONLY.ctxReadMask();
            case IrOp.MacroOpaqueLine m -> liveAfter | m.conservativeEffects().ctxReadMask();
            case IrOp.GuardScope g -> {
                int condNeed = effects.analyzeCond(g.cond()).ctxReadMask();
                int thenNeed = computeRegionLiveIn(g.thenBody(), fnLive, effects);
                int elseNeed = computeRegionLiveIn(g.elseBody(), fnLive, effects);
                yield liveAfter | condNeed | thenNeed | elseNeed;
            }
            case IrOp.StoreScope s -> {
                int bodyNeed = computeRegionLiveIn(s.body(), fnLive, effects);
                int opNeed = effects.analyzeOp(s).ctxReadMask();
                yield liveAfter | bodyNeed | opNeed;
            }
            case IrOp.TailLoop t -> {
                int bodyNeed = computeRegionLiveIn(t.body(), fnLive, effects);
                int condNeed = effects.analyzeCond(t.continueCond()).ctxReadMask();
                int stepNeed = t.stepDelta().readCtxMask();
                yield liveAfter | bodyNeed | condNeed | stepNeed;
            }
            case IrOp.CallDirect c -> liveAfter | fnLive.getOrDefault(c.target(), CtxDelta.CTX_ALL);
            case IrOp.CallParamMacro cm -> liveAfter | fnLive.getOrDefault(cm.target(), CtxDelta.CTX_ALL);
            case IrOp.CallDynamicMacro ignored -> CtxDelta.CTX_ALL;
            case IrOp.OpaqueCmd o -> liveAfter | o.conservativeEffects().ctxReadMask();
            default -> liveAfter | effects.analyzeOp(op).ctxReadMask();
        };
    }
}
