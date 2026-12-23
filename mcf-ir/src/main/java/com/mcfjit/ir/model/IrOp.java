package com.mcfjit.ir.model;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.UnaryOperator;

/**
 * Orthogonal Minimal Core IR v2 instruction set — **10 fixed structural ops** that NEVER grow
 * when adding new Minecraft commands (100% MC-version-independent).
 * <ul>
 *   <li><b>Generic Control Flow (5)</b>: {@link If}, {@link Switch}, {@link Loop}, {@link LoopControl}, {@link Return}
 *       (with {@link Region} as the immutable statement sequence container)</li>
 *   <li><b>Irreducible MC Domain Scopes (2)</b>: {@link ForEachEntity}, {@link CaptureResult}</li>
 *   <li><b>Unified State, Calls &amp; Declarative Intrinsics (3)</b>: {@link WriteState}, {@link Call}, {@link Intrinsic}</li>
 * </ul>
 */
public sealed interface IrOp permits
        IrOp.If,
        IrOp.Switch,
        IrOp.Loop,
        IrOp.LoopControl,
        IrOp.Return,
        IrOp.ForEachEntity,
        IrOp.CaptureResult,
        IrOp.WriteState,
        IrOp.Call,
        IrOp.Intrinsic {

    int sourceLine();

    // ---- 1-5: Generic Control Flow ----

    /**
     * Generic conditional branch.
     * When {@code thenBody} and {@code elseBody} are both empty, represents a terminal
     * {@code execute if/unless <cond>} whose match count is observable by an enclosing {@link CaptureResult}.
     */
    record If(
            Expr cond,
            Region thenBody,
            Region elseBody,
            boolean countsQuota,
            int sourceLine
    ) implements IrOp {
        public If(Expr cond, Region thenBody, Region elseBody, int sourceLine) {
            this(cond, thenBody, elseBody, true, sourceLine);
        }
        public If {
            Objects.requireNonNull(cond, "cond");
            Objects.requireNonNull(thenBody, "thenBody");
            elseBody = elseBody == null ? Region.EMPTY : elseBody;
        }
    }

    record SwitchCase(int key, Region body) {
        public SwitchCase { Objects.requireNonNull(body, "body"); }
    }

    /**
     * Generic {@code O(1)} / {@code O(log N)} integer multi-way jump over ANY integer {@link Expr}
     * {@code scrutinee} (scoreboards, locals, macro args, arithmetic), lowering to JVM
     * {@code TABLESWITCH} (dense) or {@code LOOKUPSWITCH} (sparse).
     * Cases are sorted by ascending {@link SwitchCase#key()}.
     */
    record Switch(
            Expr scrutinee,
            List<SwitchCase> cases,
            Region defaultBody,
            int sourceLine
    ) implements IrOp {
        public Switch {
            Objects.requireNonNull(scrutinee, "scrutinee");
            cases = List.copyOf(Objects.requireNonNull(cases, "cases"));
            defaultBody = defaultBody == null ? Region.EMPTY : defaultBody;
        }
    }

    /**
     * Generic structured loop (handles self-tail-recursion, raycast loops, score loops, etc.).
     * Contains ZERO raycast-specific step/trig fields: rotation-invariant local step vectors are
     * automatically hoisted outside {@link Loop} by generic {@code LicmPass}!
     */
    record Loop(
            Region body,
            int quotaWeight,
            boolean propagateReturn,
            int sourceLine
    ) implements IrOp {
        public Loop(Region body, int sourceLine) {
            this(body, 1, true, sourceLine);
        }
        public Loop {
            Objects.requireNonNull(body, "body");
            if (quotaWeight < 1) quotaWeight = 1;
        }
    }

    enum ControlKind {
        CONTINUE,
        BREAK
    }

    /** Structured loop transfer ({@code CONTINUE} or {@code BREAK}). */
    record LoopControl(ControlKind kind, boolean countsQuota, int sourceLine) implements IrOp {
        public LoopControl(ControlKind kind, int sourceLine) {
            this(kind, false, sourceLine);
        }
        public LoopControl {
            Objects.requireNonNull(kind, "kind");
        }
    }

    /** Function return: {@code return <value>}, {@code return fail}, or {@code return run <body...>}. */
    record Return(
            Expr value,
            boolean isFail,
            boolean isRunWrapper,
            Region runBody,
            int sourceLine
    ) implements IrOp {
        public Return(Expr value, boolean isFail, boolean isRunWrapper, int sourceLine) {
            this(value, isFail, isRunWrapper, Region.EMPTY, sourceLine);
        }
        public Return {
            runBody = runBody == null ? Region.EMPTY : runBody;
        }
    }

    // ---- 6-7: Irreducible Minecraft Domain Scopes ----

    /**
     * Clean 1-to-N Minecraft entity fork scope ({@code execute as}, {@code execute at @e[...]}, {@code execute on}).
     * <p>
     * Binds each matched entity to {@code StateLoc.Local(elemLocal, ValueType.ENTITY)} inside {@code body}.
     * Contains ZERO analysis-mutated flags ({@code atEntity} is ordinary {@link WriteState} of {@code Ctx.*}
     * pruned by generic DSE; {@code snapshotRequired} is computed purely as an external metadata map by
     * {@code SelectorAliasAnalysis}!).
     */
    record ForEachEntity(
            SelectorPlan selector,
            EntityRelation relation,
            int elemLocal,
            Region body,
            int sourceLine
    ) implements IrOp {
        public ForEachEntity {
            Objects.requireNonNull(selector, "selector");
            Objects.requireNonNull(body, "body");
        }
    }

    /**
     * Exact MC 1.20.3+ lexical {@code execute store} callback boundary:
     * {@code if ... store ...} nests {@link CaptureResult} INSIDE {@link If};
     * {@code store ... if ...} nests {@link If} INSIDE {@link CaptureResult}.
     */
    record CaptureResult(
            StoreMode mode,
            StateLoc sink,
            NumericType numericType,
            double scale,
            Region body,
            int sourceLine
    ) implements IrOp {
        public CaptureResult(StoreMode mode, StateLoc sink, Region body, int sourceLine) {
            this(mode, sink, NumericType.INT, 1.0, body, sourceLine);
        }
        public CaptureResult {
            Objects.requireNonNull(mode, "mode");
            Objects.requireNonNull(sink, "sink");
            numericType = numericType == null ? NumericType.INT : numericType;
            Objects.requireNonNull(body, "body");
        }
    }

    // ---- 8-10: Unified State, Calls & Declarative Intrinsics ----

    /**
     * Unified state write targeting ANY {@link StateLoc} (Local, 5D Ctx, Score, Storage, EntityField, EntityTag).
     * Reading state into a local is simply {@code WriteState(Local(dst, type), Expr.Load(src), false, line)}.
     * When {@code ensurePresentSrc} is non-null (from {@code scoreboard players operation dst <op> src}),
     * matches Vanilla's {@code getOrCreatePlayerScore(src)} by materializing {@code src = 0} if absent.
     */
    record WriteState(
            StateLoc target,
            Expr value,
            boolean countsQuota,
            int sourceLine,
            ScoreSlot ensurePresentSrc
    ) implements IrOp {
        public WriteState(StateLoc target, Expr value, boolean countsQuota, int sourceLine) {
            this(target, value, countsQuota, sourceLine, null);
        }

        public WriteState {
            Objects.requireNonNull(target, "target");
            Objects.requireNonNull(value, "value");
        }
    }

    /** Unified function call ({@link Callee.Direct}, {@link Callee.Tag}, {@link Callee.ParamMacro}, {@link Callee.DynamicMacro}). */
    record Call(
            Callee target,
            List<Expr> args,
            int callSiteId,
            int sourceLine
    ) implements IrOp {
        public Call {
            Objects.requireNonNull(target, "target");
            args = List.copyOf(args == null ? List.of() : args);
        }
    }

    /**
     * Declarative table-driven intrinsic backed by {@link OpRegistry}.
     * {@code dstLocal >= 0} binds a non-void return value to {@code StateLoc.Local(dstLocal, desc.returnType())}.
     */
    record Intrinsic(
            OpDesc desc,
            List<Expr> args,
            int dstLocal,
            int sourceLine
    ) implements IrOp {
        public Intrinsic(OpDesc desc, List<Expr> args, int sourceLine) {
            this(desc, args, -1, sourceLine);
        }
        public Intrinsic {
            Objects.requireNonNull(desc, "desc");
            args = List.copyOf(args == null ? List.of() : args);
        }
    }

    // ---- Universal Structural Helpers (Eliminates Per-Pass Traversal Boilerplate!) ----

    /** Convenience factory for reading a {@link StateLoc} into a {@link StateLoc.Local}. */
    static WriteState readState(StateLoc src, int dstLocal, ValueType type, int sourceLine) {
        return new WriteState(new StateLoc.Local(dstLocal, type), new Expr.Load(src, type), false, sourceLine);
    }

    /** Returns all immediately nested child {@link Region}s of this instruction. */
    default List<Region> childRegions() {
        return switch (this) {
            case If g -> g.elseBody().isEmpty() ? List.of(g.thenBody()) : List.of(g.thenBody(), g.elseBody());
            case Switch sw -> {
                List<Region> out = new ArrayList<>(sw.cases().size() + 1);
                for (SwitchCase sc : sw.cases()) out.add(sc.body());
                if (!sw.defaultBody().isEmpty()) out.add(sw.defaultBody());
                yield out;
            }
            case Loop l -> List.of(l.body());
            case ForEachEntity f -> List.of(f.body());
            case CaptureResult c -> List.of(c.body());
            case Return r -> r.isRunWrapper() ? List.of(r.runBody()) : List.of();
            case LoopControl ignored -> List.of();
            case WriteState ignored -> List.of();
            case Call ignored -> List.of();
            case Intrinsic ignored -> List.of();
        };
    }

    /** Rebuilds this instruction after applying {@code fn} to every immediately nested {@link Region}. */
    default IrOp mapRegions(UnaryOperator<Region> fn) {
        return switch (this) {
            case If g -> {
                Region nt = fn.apply(g.thenBody());
                Region ne = g.elseBody().isEmpty() ? g.elseBody() : fn.apply(g.elseBody());
                yield (nt == g.thenBody() && ne == g.elseBody()) ? g : new If(g.cond(), nt, ne, g.countsQuota(), g.sourceLine());
            }
            case Switch sw -> {
                boolean changed = false;
                List<SwitchCase> ncases = new ArrayList<>(sw.cases().size());
                for (SwitchCase sc : sw.cases()) {
                    Region nb = fn.apply(sc.body());
                    if (nb != sc.body()) changed = true;
                    ncases.add(nb == sc.body() ? sc : new SwitchCase(sc.key(), nb));
                }
                Region nd = sw.defaultBody().isEmpty() ? sw.defaultBody() : fn.apply(sw.defaultBody());
                if (nd != sw.defaultBody()) changed = true;
                yield changed ? new Switch(sw.scrutinee(), ncases, nd, sw.sourceLine()) : sw;
            }
            case Loop l -> {
                Region nb = fn.apply(l.body());
                yield nb == l.body() ? l : new Loop(nb, l.quotaWeight(), l.propagateReturn(), l.sourceLine());
            }
            case ForEachEntity f -> {
                Region nb = fn.apply(f.body());
                yield nb == f.body() ? f : new ForEachEntity(f.selector(), f.relation(), f.elemLocal(), nb, f.sourceLine());
            }
            case CaptureResult c -> {
                Region nb = fn.apply(c.body());
                yield nb == c.body() ? c : new CaptureResult(c.mode(), c.sink(), c.numericType(), c.scale(), nb, c.sourceLine());
            }
            case Return r -> {
                if (!r.isRunWrapper()) yield r;
                Region nb = fn.apply(r.runBody());
                yield nb == r.runBody() ? r : new Return(r.value(), r.isFail(), true, nb, r.sourceLine());
            }
            case LoopControl ignored -> this;
            case WriteState ignored -> this;
            case Call ignored -> this;
            case Intrinsic ignored -> this;
        };
    }
}
