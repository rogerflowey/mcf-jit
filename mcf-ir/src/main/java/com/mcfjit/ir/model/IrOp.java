package com.mcfjit.ir.model;

import com.mcfjit.ir.analysis.EffectSummary;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Layer 1 {@code SemanticIR} instruction set — 100% MC-version-independent.
 */
public sealed interface IrOp permits
        IrOp.CtxScope,
        IrOp.ForkScope,
        IrOp.GuardScope,
        IrOp.StoreScope,
        IrOp.TailLoop,
        IrOp.ScoreSwitch,
        IrOp.ScoreOp,
        IrOp.StorageOp,
        IrOp.EntityFieldRead,
        IrOp.EntityFieldWrite,
        IrOp.EntityFieldBatchWrite,
        IrOp.BlockQuery,
        IrOp.PredicateEval,
        IrOp.TeleportOp,
        IrOp.TagOp,
        IrOp.CallDirect,
        IrOp.CallTag,
        IrOp.CallParamMacro,
        IrOp.CallDynamicMacro,
        IrOp.ReturnOp,
        IrOp.VisualAudioCmd,
        IrOp.MacroOpaqueLine,
        IrOp.OpaqueCmd {

    int sourceLine();

    record CtxScope(CtxDelta delta, Region body, int sourceLine) implements IrOp {
        public CtxScope(CtxDelta delta, Region body) { this(delta, body, 0); }
        public CtxScope {
            Objects.requireNonNull(delta, "delta");
            Objects.requireNonNull(body, "body");
        }
    }

    record ForkScope(
            SelectorPlan selector,
            boolean atEntity,
            boolean snapshotRequired,
            EntityRelation onRelation,
            Region body,
            int sourceLine
    ) implements IrOp {
        public ForkScope(SelectorPlan selector, boolean atEntity, boolean snapshotRequired, Region body, int sourceLine) {
            this(selector, atEntity, snapshotRequired, null, body, sourceLine);
        }
        public ForkScope(SelectorPlan selector, boolean atEntity, boolean snapshotRequired, Region body) {
            this(selector, atEntity, snapshotRequired, null, body, 0);
        }
        public ForkScope {
            Objects.requireNonNull(selector, "selector");
            Objects.requireNonNull(body, "body");
        }
    }

    record GuardScope(CondExpr cond, boolean negated, Region thenBody, Region elseBody, int sourceLine) implements IrOp {
        public GuardScope(CondExpr cond, boolean negated, Region thenBody, Region elseBody) {
            this(cond, negated, thenBody, elseBody, 0);
        }
        public GuardScope {
            Objects.requireNonNull(cond, "cond");
            Objects.requireNonNull(thenBody, "thenBody");
            elseBody = elseBody == null ? Region.EMPTY : elseBody;
        }
    }

    /**
     * Exact MC 1.20.3+ lexical {@code execute store} scope:
     * {@code if ... store ...} nests {@code StoreScope} INSIDE {@code GuardScope};
     * {@code store ... if ...} nests {@code GuardScope} INSIDE {@code StoreScope}.
     */
    record StoreScope(StoreMode mode, StoreTarget target, Region body, int sourceLine) implements IrOp {
        public StoreScope(StoreMode mode, StoreTarget target, Region body) {
            this(mode, target, body, 0);
        }
        public StoreScope {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(body, "body");
        }
    }

    /**
     * Structured tail-recursion loop produced by {@code TailRecursionToLoopPass}.
     * Executes {@code body}, then evaluates {@code continueCond}; if true, applies {@code stepDelta}
     * (with hoisted local step vector when rotation is invariant!) and loops.
     * {@code propagateReturn} is {@code true} iff the tail call was {@code return run function self}
     * (MC 1.20.3+: plain {@code function self} only returns from the outer function on iteration 0).
     */
    record TailLoop(CondExpr continueCond, CtxDelta stepDelta, int blockQuotaWeight, Region body, boolean propagateReturn, int sourceLine) implements IrOp {
        public TailLoop(CondExpr continueCond, CtxDelta stepDelta, int blockQuotaWeight, Region body, int sourceLine) {
            this(continueCond, stepDelta, blockQuotaWeight, body, false, sourceLine);
        }
        public TailLoop(CondExpr continueCond, CtxDelta stepDelta, int blockQuotaWeight, Region body) {
            this(continueCond, stepDelta, blockQuotaWeight, body, false, 0);
        }
        public TailLoop {
            Objects.requireNonNull(continueCond, "continueCond");
            Objects.requireNonNull(stepDelta, "stepDelta");
            Objects.requireNonNull(body, "body");
            if (blockQuotaWeight < 1) blockQuotaWeight = 1;
        }
    }

    record SwitchCase(int key, Region body) {
        public SwitchCase { Objects.requireNonNull(body, "body"); }
    }

    /**
     * {@code O(1)} / {@code O(log N)} integer score dispatch produced by {@code ScoreSwitchPass},
     * lowering to JVM {@code TABLESWITCH} (dense) or {@code LOOKUPSWITCH} (sparse).
     * Cases are sorted by ascending {@link SwitchCase#key()}.
     */
    record ScoreSwitch(
            ScoreSlot slot,
            List<SwitchCase> cases,
            Region defaultBody,
            int sourceLine
    ) implements IrOp {
        public ScoreSwitch {
            Objects.requireNonNull(slot, "slot");
            cases = List.copyOf(Objects.requireNonNull(cases, "cases"));
            defaultBody = defaultBody == null ? Region.EMPTY : defaultBody;
        }
    }

    record ScoreOp(ScoreSlot dst, ScoreArithKind op, ScoreOperand rhs, int sourceLine) implements IrOp {
        public ScoreOp {
            Objects.requireNonNull(dst, "dst");
            Objects.requireNonNull(op, "op");
            rhs = rhs == null ? ScoreOperand.NONE : rhs;
        }
    }

    record StorageOp(ResourceId ns, CompiledPath path, StorageOpKind op, NbtValueExpr value, double scale, int sourceLine) implements IrOp {
        public StorageOp(ResourceId ns, CompiledPath path, StorageOpKind op, NbtValueExpr value, int sourceLine) {
            this(ns, path, op, value, 1.0, sourceLine);
        }
        public StorageOp {
            Objects.requireNonNull(ns, "ns");
            Objects.requireNonNull(path, "path");
            Objects.requireNonNull(op, "op");
            value = value == null ? NbtValueExpr.NONE : value;
        }
    }

    record EntityFieldRead(EntityRef target, EntityFieldId field, int dstLocal, double scale, int sourceLine) implements IrOp {
        public EntityFieldRead(EntityRef target, EntityFieldId field, int dstLocal, int sourceLine) {
            this(target, field, dstLocal, 1.0, sourceLine);
        }
        public EntityFieldRead {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(field, "field");
        }
    }

    record EntityFieldWrite(EntityRef target, EntityFieldId field, ValueExpr value, int sourceLine) implements IrOp {
        public EntityFieldWrite {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(field, "field");
            Objects.requireNonNull(value, "value");
        }
    }

    record EntityFieldBatchWrite(EntityRef target, List<FieldWriteEntry> writes, int sourceLine) implements IrOp {
        public EntityFieldBatchWrite {
            Objects.requireNonNull(target, "target");
            writes = List.copyOf(Objects.requireNonNull(writes, "writes"));
        }
    }

    record BlockQuery(CoordExpr pos, BlockMatcher matcher, int dstLocal, int sourceLine) implements IrOp {
        public BlockQuery {
            Objects.requireNonNull(pos, "pos");
            Objects.requireNonNull(matcher, "matcher");
        }
    }

    record PredicateEval(PredExpr pred, int dstLocal, int sourceLine) implements IrOp {
        public PredicateEval {
            Objects.requireNonNull(pred, "pred");
        }
    }

    record TeleportOp(EntityRef target, CoordExpr pos, RotExpr rot, int sourceLine) implements IrOp {
        public TeleportOp {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(pos, "pos");
        }
    }

    record TagOp(EntityRef target, String tag, boolean add, int sourceLine) implements IrOp {
        public TagOp {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(tag, "tag");
        }
    }

    record CallDirect(ResourceId target, int callSiteId, int sourceLine) implements IrOp {
        public CallDirect { Objects.requireNonNull(target, "target"); }
    }

    record CallTag(ResourceId tagId, int callSiteId, int sourceLine) implements IrOp {
        public CallTag { Objects.requireNonNull(tagId, "tagId"); }
    }

    record CallParamMacro(
            ResourceId target,
            Map<String, ValueExpr> boundArgs,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            int callSiteId,
            int sourceLine
    ) implements IrOp {
        public CallParamMacro(
                ResourceId target,
                Map<String, ValueExpr> boundArgs,
                ResourceId argStorageNs,
                CompiledPath argStoragePath,
                int callSiteId,
                int sourceLine
        ) {
            this(target, boundArgs, argStorageNs, argStoragePath, null, null, callSiteId, sourceLine);
        }
        public CallParamMacro {
            Objects.requireNonNull(target, "target");
            boundArgs = boundArgs == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(boundArgs));
        }
    }

    record CallDynamicMacro(
            ResourceId target,
            ResourceId argStorageNs,
            CompiledPath argStoragePath,
            EntityRef argEntityTarget,
            CompiledPath argEntityPath,
            Map<String, ValueExpr> inlineArgs,
            int callSiteId,
            int sourceLine
    ) implements IrOp {
        public CallDynamicMacro(ResourceId target, ResourceId argStorageNs, CompiledPath argStoragePath, Map<String, ValueExpr> inlineArgs, int callSiteId, int sourceLine) {
            this(target, argStorageNs, argStoragePath, null, null, inlineArgs, callSiteId, sourceLine);
        }
        public CallDynamicMacro(ResourceId target, ResourceId argStorageNs, CompiledPath argStoragePath, int callSiteId, int sourceLine) {
            this(target, argStorageNs, argStoragePath, null, null, Map.of(), callSiteId, sourceLine);
        }
        public CallDynamicMacro {
            Objects.requireNonNull(target, "target");
            inlineArgs = inlineArgs == null ? Map.of() : Collections.unmodifiableMap(new LinkedHashMap<>(inlineArgs));
        }
    }

    record ReturnOp(ValueExpr value, boolean isFail, boolean isRunWrapper, Region runBody, int sourceLine) implements IrOp {
        public ReturnOp(ValueExpr value, boolean isFail, boolean isRunWrapper, int sourceLine) {
            this(value, isFail, isRunWrapper, Region.EMPTY, sourceLine);
        }
        public ReturnOp {
            runBody = runBody == null ? Region.EMPTY : runBody;
        }
    }

    /**
     * Non-mutating client visual/audio command ({@code particle}, {@code playsound}, {@code tellraw}, {@code title})
     * with {@link EffectSummary#AUDIO_VISUAL_ONLY} ({@code opaqueWorldBarrier = false}).
     */
    record VisualAudioCmd(VisualAudioKind kind, int actionConstId, String rawText, int sourceLine) implements IrOp {
        public VisualAudioCmd {
            Objects.requireNonNull(kind, "kind");
            Objects.requireNonNull(rawText, "rawText");
        }
    }

    /**
     * Per-line hybrid macro fallback inside a {@link FunctionKind#STRUCTURED_MACRO}:
     * allows recognized {@code $} lines and non-macro lines to compile to native parameterized JVM bytecode
     * while ONLY unrecognized/polymorphic {@code $} lines use runtime template substitution + LRU cache.
     */
    record MacroOpaqueLine(
            int templateConstId,
            String rawTemplate,
            List<String> paramNames,
            int sourceLine,
            EffectSummary conservativeEffects
    ) implements IrOp {
        public MacroOpaqueLine(String rawTemplate, List<String> paramNames, int sourceLine, EffectSummary conservativeEffects) {
            this(-1, rawTemplate, paramNames, sourceLine, conservativeEffects);
        }
        public MacroOpaqueLine {
            Objects.requireNonNull(rawTemplate, "rawTemplate");
            paramNames = List.copyOf(paramNames == null ? List.of() : paramNames);
            conservativeEffects = conservativeEffects == null ? EffectSummary.OPAQUE_BARRIER : conservativeEffects;
        }
    }

    record OpaqueCmd(int actionConstId, String rawText, int sourceLine, EffectSummary conservativeEffects) implements IrOp {
        public OpaqueCmd {
            Objects.requireNonNull(rawText, "rawText");
            conservativeEffects = conservativeEffects == null ? EffectSummary.OPAQUE_BARRIER : conservativeEffects;
        }
    }
}
